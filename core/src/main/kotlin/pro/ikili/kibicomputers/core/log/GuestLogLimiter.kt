package pro.ikili.kibicomputers.core.log

import pro.ikili.kibicomputers.core.machine.isFatal
import java.util.EnumMap

/**
 * ゲスト（WASM のプロセス）の操作がきっかけで出るサーバーのログを間引く（#1198、ADR 1198。形は `DeviceFailureLog` にそろえる）。
 * スケジューラに1つ。
 *
 * - 詳しい行は、1台（[Source]）・1種類（[Kind]）につき [Kind.perSource] 回まで（ほとんどは1回）。サーバー全体でも、種類ごとに [windowTicks]
 *   tick の間に [detailLimit] 行まで（枠を種類で分けないと、ゲストが作りだけで出せる INFO が使い切った間は、不具合の手がかりの ERROR が出ない）
 * - それを超えた分は数えるだけにし、最初に数えてから [windowTicks] tick が過ぎたら、サーバー全体で1行の要約に出して数え直す（[tick]）。
 *   スケジューラを閉じるときは、間を待たずに残りを出す（[flushPending]）
 * - サーバー全体の上限で詳しい行を出せなかった台は、次に同じことが起きたときに出せる
 * - 種類は決まった数しかなく、ゲストが変えられる値（ハッシュ・パス・理由）は見分けに使わない
 * - 本文は [oneLine] で1行にし、後ろの決まった文まで含めて [MAX_MESSAGE_CHARS] 文字に収める。例外を付けるときは、例外の1行と
 *   スタックの上の [MAX_STACK_FRAMES] 個までにする（原因の連なりは付けない）
 *
 * どのスレッドから呼んでもよい。ログを書くのは内部のロックの外。ログはファイルに書き終わるまで戻らないことがあるので、
 * カーネルロックの中からは呼ばない。ログに出す処理は投げない（JVM の致命的なエラーだけ投げ直す）
 */
internal class GuestLogLimiter(
    private val windowTicks: Long = WINDOW_TICKS,
    private val detailLimit: Int = DETAIL_LIMIT,
    private val log: System.Logger = LOG,
) {
    /** ログの種類（[label] は要約に出す名前、[level] は詳しい行のレベル、[perSource] は1台で出す詳しい行の数） */
    enum class Kind(val label: String, val level: System.Logger.Level, val perSource: Int = 1) {
        /** 保存の写しの中で、保存できないプロセスを止めた */
        UNSAVEABLE_PROCESS("保存できないプロセスのある保存", System.Logger.Level.WARNING),

        /**
         * 保存の写しの中で、状態の取り出しが例外を投げた。カーネルやドライバーの不具合でありうるので、ゲストの作りで決まる
         * [UNSAVEABLE_PROCESS] とは分ける（分けないと、先にそちらを出した台では例外がどこにも出ない）
         */
        CAPTURE_FAILED("状態の取り出しの失敗", System.Logger.Level.WARNING),

        /** 燃料切れを待ち点にできないプログラムを読み込んだ。どのプログラムかを知らせるので、1台で [FUEL_YIELD_PROGRAMS] 個まで出す */
        FUEL_YIELD_REJECTED("燃料切れを待ち点にできないプログラム", System.Logger.Level.INFO, FUEL_YIELD_PROGRAMS),

        /** プロセスのスレッドが、カーネルのロックか待ち手を残した */
        LOCK_LEAK("カーネルのロックの取り残し", System.Logger.Level.ERROR),

        /** ディスクを自動マウントできない */
        AUTO_MOUNT("自動マウントの失敗", System.Logger.Level.WARNING),

        /** init を動かせない・作れない。内部の診断の文は画面に書かないので、ここで残す（#1387） */
        BOOT_FAILED("起動の失敗", System.Logger.Level.WARNING),
    }

    /** ログの出どころの台（[machineId]）。`Machine` が1つ持つ（台の Map を持たないので、台が消えれば一緒に消える） */
    class Source(val machineId: Long) {
        /** 種類（[Kind] の ordinal）ごとの、詳しい行をもう出した数。[GuestLogLimiter] の内部のロックの中で触る */
        internal val detailed = IntArray(Kind.entries.size)
    }

    /** 下の数を守る。末端のロックで、中ではログを出さず、ほかのロックも取らない */
    private val monitor = Any()

    /** 今の間の始まりの tick（[NONE] = まだない）と、その間に出した詳しい行の数（[Kind] の ordinal ごと） */
    private var windowStart = NONE
    private val details = IntArray(Kind.entries.size)

    /** 前の要約から数えた、出さなかった数（種類ごと・台ごと） */
    private var omittedByKind = EnumMap<Kind, Long>(Kind::class.java)
    private var omittedByMachine = HashMap<Long, Long>()

    /** まだ要約に出していない数の、最初の tick（[NONE] = ない）。書くのは [monitor] の中、[tick] はロックなしで読む */
    @Volatile
    private var pendingSince = NONE

    /**
     * [source] の台で [kind] のことが起きた（[now] は今の tick の番号）。[message] は、詳しい行を出すときだけロックの外で作る。
     * 詳しい行を出すことにしたら `true`、数えただけなら `false`
     */
    fun report(source: Source, kind: Kind, now: Long, thrown: Throwable? = null, message: () -> String): Boolean {
        val left = claimDetail(source, kind, now)
        if (left < 0) return false
        quietly {
            val suffix = if (left == 0) LAST_DETAIL else ""
            val text = oneLine(message(), MAX_MESSAGE_CHARS - suffix.length) + suffix
            if (thrown == null) log.log(kind.level, text) else log.log(kind.level, text, shortened(thrown))
        }
        return true
    }

    /** 詳しい行を出してよければ、この台があと何回出せるか（0 以上）。だめなら数えて -1 */
    private fun claimDetail(source: Source, kind: Kind, now: Long): Int = synchronized(monitor) {
        if (source.detailed[kind.ordinal] < kind.perSource) {
            if (windowStart == NONE || now - windowStart >= windowTicks) {
                windowStart = now
                details.fill(0)
            }
            if (details[kind.ordinal] < detailLimit) {
                details[kind.ordinal]++
                return@synchronized kind.perSource - ++source.detailed[kind.ordinal]
            }
        }
        omittedByKind.merge(kind, 1L, Long::plus)
        omittedByMachine.merge(source.machineId, 1L, Long::plus)
        if (pendingSince == NONE) pendingSince = now
        -1
    }

    /** ログに付ける [t] の写し。例外の1行（[oneLine]）と、スタックの上の [MAX_STACK_FRAMES] 個だけを持つ */
    private fun shortened(t: Throwable): Throwable = RuntimeException(oneLine(t.toString())).also {
        it.stackTrace = t.stackTrace.take(MAX_STACK_FRAMES).toTypedArray()
    }

    /** 要約を出す時が来ていたら出す（`MachineScheduler.tick()` の頭で呼ぶ。来ていなければ volatile を1回読むだけ） */
    fun tick(now: Long) {
        val since = pendingSince
        if (since == NONE || now - since < windowTicks) return
        flushPending()
    }

    /** まだ要約に出していない数を、間を待たずに出す（`MachineScheduler.close()` から呼ぶ）。なければ何も出さない */
    fun flushPending() {
        val byKind: Map<Kind, Long>
        val byMachine: Map<Long, Long>
        synchronized(monitor) {
            if (pendingSince == NONE) return
            byKind = omittedByKind
            byMachine = omittedByMachine
            omittedByKind = EnumMap(Kind::class.java)
            omittedByMachine = HashMap()
            pendingSince = NONE
        }
        quietly {
            val kinds = byKind.entries.joinToString("、") { (kind, n) -> "${kind.label} $n 回" }
            val top = byMachine.entries.sortedWith(compareByDescending<Map.Entry<Long, Long>> { it.value }.thenBy { it.key }).take(TOP_MACHINES)
            val machines = top.joinToString("、") { (id, n) -> "マシン $id が $n 回" }
            val level = if (byKind.keys.all { it.level == System.Logger.Level.INFO }) System.Logger.Level.INFO else System.Logger.Level.WARNING
            log.log(
                level,
                "ゲストの操作で起きた記録: 前の要約から、省いた記録が ${byKind.values.sum()} 回あった（${byMachine.size} 台）。" +
                    "内訳: $kinds。多い台: $machines",
            )
        }
    }

    private inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            if (isFatal(e)) throw e
        }
    }

    companion object {
        private val LOG: System.Logger = System.getLogger("kibicomputers.guest")

        /** 詳しい行の上限を数える間と、要約の間（1分 = 1,200 tick。運用の値。`DeviceFailureLog` と同じ） */
        const val WINDOW_TICKS: Long = 1200

        /** 1つの間にサーバー全体で出す、1種類の詳しい行の数（運用の値） */
        const val DETAIL_LIMIT: Int = 64

        /** 詳しい行の本文の長さの上限（文字） */
        const val MAX_MESSAGE_CHARS: Int = 500

        /** 詳しい行に付ける例外の、スタックのフレームの数の上限（運用の値） */
        const val MAX_STACK_FRAMES: Int = 16

        /** 1台で詳しい行を出す、燃料切れを待ち点にできないプログラムの数（運用の値） */
        const val FUEL_YIELD_PROGRAMS: Int = 4

        /** この台がこの種類の詳しい行を出し切ったときに、本文の後ろに付ける文 */
        private const val LAST_DETAIL = "（この台の同じ種類の記録は、この後は数だけを要約に出す）"

        /** 要約に並べる台の数 */
        const val TOP_MACHINES: Int = 5

        private const val NONE = Long.MIN_VALUE

        /**
         * [text] を [max] 文字までにし（切ったら最後の1文字を `…` にする）、制御文字と改行（U+2028・U+2029 も）を `?` にする。
         * 理由にはゲストが決めた export の名前などが入るので、改行や巨大な名前で行数・長さの上限を破らせない
         */
        fun oneLine(text: String, max: Int = MAX_MESSAGE_CHARS): String {
            val cut = text.length > max
            val shown = text.take(if (cut) max - 1 else max)
                .map { if (it.isISOControl() || it == '\u2028' || it == '\u2029') '?' else it }.joinToString("")
            return if (cut) "$shown…" else shown
        }
    }
}
