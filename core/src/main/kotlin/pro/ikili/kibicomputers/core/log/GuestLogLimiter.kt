package pro.ikili.kibicomputers.core.log

import pro.ikili.kibicomputers.core.machine.isFatal
import java.util.EnumMap

/**
 * ゲスト（WASM のプロセス）の操作がきっかけで出るサーバーのログを間引く（#1198、ADR 1198。形は `DeviceFailureLog` にそろえる）。
 * スケジューラに1つ。
 *
 * - 詳しい行は、1台（[Source]）・1種類（[Kind]）につき1回だけ。サーバー全体でも [windowTicks] tick の間に [detailLimit] 行まで
 * - それを超えた分は数えるだけにし、最初に数えてから [windowTicks] tick が過ぎたら、サーバー全体で1行の要約に出して数え直す（[tick]）。
 *   スケジューラを閉じるときは、間を待たずに残りを出す（[flushPending]）
 * - サーバー全体の上限で詳しい行を出せなかった台は、次に同じことが起きたときに出せる
 * - 種類は決まった数しかなく、ゲストが変えられる値（ハッシュ・パス・理由）は見分けに使わない。本文は [oneLine] で1行・決まった長さに収める
 *
 * どのスレッドから呼んでもよい。ログを書くのは内部のロックの外。ログはファイルに書き終わるまで戻らないことがあるので、
 * カーネルロックの中からは呼ばない。ログに出す処理は投げない（JVM の致命的なエラーだけ投げ直す）
 */
internal class GuestLogLimiter(
    private val windowTicks: Long = WINDOW_TICKS,
    private val detailLimit: Int = DETAIL_LIMIT,
    private val log: System.Logger = LOG,
) {
    /** ログの種類（[label] は要約に出す名前、[level] は詳しい行のレベル） */
    enum class Kind(val label: String, val level: System.Logger.Level) {
        /** 保存の写しの中で、保存できないプロセスを止めた */
        UNSAVEABLE_PROCESS("保存できないプロセスのある保存", System.Logger.Level.WARNING),

        /** 燃料切れを待ち点にできないプログラムを読み込んだ */
        FUEL_YIELD_REJECTED("燃料切れを待ち点にできないプログラム", System.Logger.Level.INFO),

        /** 実行ファイルをモジュールの置き場に書けない */
        MODULE_STORE("モジュールの置き場への書き込みの失敗", System.Logger.Level.WARNING),

        /** プロセスのスレッドが、カーネルのロックか待ち手を残した */
        LOCK_LEAK("カーネルのロックの取り残し", System.Logger.Level.ERROR),

        /** ディスクを自動マウントできない */
        AUTO_MOUNT("自動マウントの失敗", System.Logger.Level.WARNING),
    }

    /** ログの出どころの台（[machineId]）。`Machine` が1つ持つ（台の Map を持たないので、台が消えれば一緒に消える） */
    class Source(val machineId: Long) {
        /** 詳しい行をもう出した種類（[Kind] の ordinal のビット）。[GuestLogLimiter] の内部のロックの中で触る */
        internal var detailed = 0
    }

    /** 下の数を守る。末端のロックで、中ではログを出さず、ほかのロックも取らない */
    private val monitor = Any()

    /** 今の間の始まりの tick（[NONE] = まだない）と、その間に出した詳しい行の数 */
    private var windowStart = NONE
    private var details = 0

    /** 前の要約から数えた、出さなかった数（種類ごと・台ごと） */
    private var omittedByKind = EnumMap<Kind, Long>(Kind::class.java)
    private var omittedByMachine = HashMap<Long, Long>()

    /** まだ要約に出していない数の、最初の tick（[NONE] = ない）。書くのは [monitor] の中、[tick] はロックなしで読む */
    @Volatile
    private var pendingSince = NONE

    /** [source] の台で [kind] のことが起きた（[now] は今の tick の番号）。[message] は、詳しい行を出すときだけロックの外で作る */
    fun report(source: Source, kind: Kind, now: Long, thrown: Throwable? = null, message: () -> String) {
        if (!claimDetail(source, kind, now)) return
        quietly {
            val text = oneLine(message()) + "（この台の同じ種類の記録は、この後は数だけを要約に出す）"
            if (thrown == null) log.log(kind.level, text) else log.log(kind.level, text, thrown)
        }
    }

    /** 詳しい行を出してよければ `true`。だめなら数える */
    private fun claimDetail(source: Source, kind: Kind, now: Long): Boolean = synchronized(monitor) {
        val bit = 1 shl kind.ordinal
        if (source.detailed and bit == 0) {
            if (windowStart == NONE || now - windowStart >= windowTicks) {
                windowStart = now
                details = 0
            }
            if (details < detailLimit) {
                details++
                source.detailed = source.detailed or bit
                return@synchronized true
            }
        }
        omittedByKind.merge(kind, 1L, Long::plus)
        omittedByMachine.merge(source.machineId, 1L, Long::plus)
        if (pendingSince == NONE) pendingSince = now
        false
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

        /** 1つの間にサーバー全体で出す詳しい行の数（運用の値） */
        const val DETAIL_LIMIT: Int = 64

        /** 詳しい行の本文の長さの上限（文字） */
        const val MAX_MESSAGE_CHARS: Int = 500

        /** 要約に並べる台の数 */
        const val TOP_MACHINES: Int = 5

        private const val NONE = Long.MIN_VALUE

        /**
         * [text] を [MAX_MESSAGE_CHARS] 文字で切り、制御文字と改行（U+2028・U+2029 も）を `?` にする。
         * 理由にはゲストが決めた export の名前などが入るので、改行や巨大な名前で行数・長さの上限を破らせない
         */
        fun oneLine(text: String): String {
            val shown = text.take(MAX_MESSAGE_CHARS).map { if (it.isISOControl() || it == '\u2028' || it == '\u2029') '?' else it }.joinToString("")
            return if (text.length > MAX_MESSAGE_CHARS) "$shown…" else shown
        }
    }
}
