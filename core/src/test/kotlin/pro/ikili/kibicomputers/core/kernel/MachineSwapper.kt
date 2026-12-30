package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.persist.FullSaveRule
import pro.ikili.kibicomputers.core.persist.MachineIdIndex
import pro.ikili.kibicomputers.core.persist.MachineIdentity
import pro.ikili.kibicomputers.core.persist.MachineOwner
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.QuiesceHandle
import pro.ikili.kibicomputers.core.persist.RestoreListener
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.RestoreRequest
import pro.ikili.kibicomputers.core.persist.RestoreSource
import pro.ikili.kibicomputers.core.persist.SaveReadiness
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.TreeMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/**
 * 台を入れ替える位置（#1286）。位置は、WASM の step の番号で決める（壁時計や tick では決めない）。
 *
 * プロセス間の step の順はスレッドに左右されるので、同じ種でも止まる場所はぴったり同じにはならない。実際の位置は [SwapReport] に残す
 *
 * @param interval 次に止めるまでの step の数の範囲。戻すたびにシェルが描き直しの step を使うので、短すぎると進まない
 * @param maxSwaps 入れ替える回数の上限（かかる時間を抑える）
 * @param afterKill プロセスが kill で終わった直後（親が知る前）にも止める
 * @param throughHostWaits ホスト側の処理（子のプログラムの読み込み）を待つ位置でだけ入れ替え、状態の突き合わせはしない。写しはその待ちを
 *   外して「戻したら起こす」に変えるので、表は正しく違う。偽なら、その位置は見送る
 * @param dropStepEnds step の終わりの知らせを捨てる（知らせるスレッドが、台本が終わるまで遅れたときと同じ）。止めるのは次の step の始まりだけになる
 * @param sabotage わざと壊す（検査が落ちることの確かめ）。TTY に出力が残っている位置でだけ入れ替える
 */
internal class SwapPlan(
    val seed: Long,
    val interval: IntRange,
    val maxSwaps: Int = 8,
    val afterKill: Boolean = false,
    val throughHostWaits: Boolean = false,
    val dropStepEnds: Boolean = false,
    val sabotage: Sabotage? = null,
) {
    enum class Sabotage {
        /** 閉じた台を画面から切らない（残った出力が二重に出る） */
        KEEP_OLD_SCREEN,

        /** TTY に残った出力を、写す前に捨てる（欠ける） */
        DROP_PENDING_OUTPUT,
    }

    init {
        require(interval.first >= 3 && !interval.isEmpty()) { "間隔が短すぎる: $interval" }
    }

    override fun toString(): String =
        "SwapPlan(seed=$seed, interval=$interval, maxSwaps=$maxSwaps, afterKill=$afterKill, throughHostWaits=$throughHostWaits, dropStepEnds=$dropStepEnds, sabotage=$sabotage)"
}

/** 入れ替えの記録。[guard] の中で落ちたら、記録と世代のファイルを [root] に写す（CI は `core/build/machine-swap/` を artifact に載せる） */
internal class SwapReport(
    private val name: String,
    private val storeDir: Path,
    private val root: Path = Paths.get(System.getProperty(DIR_PROPERTY) ?: DEFAULT_DIR),
) {
    private val lines = CopyOnWriteArrayList<String>()

    fun line(text: String) {
        lines += text
    }

    override fun toString(): String = lines.joinToString("\n")

    /** 時間切れで本体のスレッドが捨てられても残せるように、`bodyTimeout` の外で呼ぶ。`@TempDir` が消える前に写す */
    fun <T> guard(block: () -> T): T = try {
        block()
    } catch (t: Throwable) {
        withInterruptCleared {
            try {
                val dir = root.resolve(name)
                dir.toFile().deleteRecursively()
                Files.createDirectories(dir)
                Files.write(dir.resolve("report.txt"), "$this\n\n${t.stackTraceToString()}".toByteArray())
                if (Files.exists(storeDir)) storeDir.toFile().copyRecursively(dir.resolve("machines").toFile(), overwrite = true)
                println("入れ替えの記録: ${dir.toAbsolutePath()}")
            } catch (e: Exception) {
                t.addSuppressed(e)
            }
        }
        throw t
    }

    companion object {
        const val DIR_PROPERTY = "kibi.test.machineSwapDir"
        private const val DEFAULT_DIR = "build/machine-swap/other"
    }
}

/**
 * 動いている台を、途中で止めて保存し、閉じ、新しい台に戻して入れ替える（#1286）。中で何が動いているかは知らない。
 *
 * 1 回の入れ替え: quiesce → 待つものがなくなるまで待つ → 写し → 古い台を画面から切る → 置き場へ書く → 閉じる → 新しい台へ戻す →
 * 保存した台と戻した台の状態の突き合わせ（[SavedStateComparison]）。書く世代は、
 * 「全体を書いて続ける → 差分を書いて入れ替える → 全体を書いて入れ替える」を繰り返す（戻した直後のプロセスには差分の基準がないので、
 * 差分は、同じ台で全体を書いた後にだけ試せる）。必ず入れ替える止め（kill・入力の直後）が「全体を書いて続ける」の番に来たら、
 * 止めたまま続けて差分を書いて入れ替える。このため、入れ替えはどの止め方でも差分・全体が交互になる。
 *
 * 使う側は、[start] の後にプロセスを動かし、`tick()` を回すのと同じスレッドで、その前に [poll] を呼び、返った台を使う。
 * 写してから切るまでの間に `tick()` が挟まらないので、写しに入った出力を古い台が画面に出すことはない。
 * [KernelTestHooks] の `beforeStepStart`・`afterUnregister`・`afterFinishLocked` と、復元の間のフック（[SavedStateComparison.restoring]）を使う
 */
internal class MachineSwapper(
    private val h: Harness,
    dir: Path,
    private val plan: SwapPlan,
    private val report: SwapReport,
    private val screen: MachineHost,
    private val newMachine: (MachineHost) -> Machine,
) {
    private enum class Save { FULL_AND_CONTINUE, DELTA_AND_SWAP, FULL_AND_SWAP }

    /** 1 台分の画面への口。切った後の出力は捨てる（配るのも切るのも `tick()` のスレッド） */
    private inner class Relay : MachineHost {
        var connected = true

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

        override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
            if (connected) screen.onConsoleOutput(machine, bytes)
        }
    }

    /**
     * 止めた台と、その理由。[mustSwap] なら、続けずに必ず入れ替える。[killed] は、プロセスが kill で終わった直後。
     * [input] は、入力（Ctrl+C を含む）を渡した直後
     */
    private class Stop(val handle: QuiesceHandle, val reason: String, val mustSwap: Boolean, val killed: Boolean = false, val input: Boolean = false)

    /** 書いた世代と、その元の台の表 */
    private class Saved(val identity: MachineIdentity, val states: SavedStateComparison)

    private val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = h.moduleStore)
    private val owner = MachineOwner("minecraft:overworld", 0, 64, 0)
    private val random = Random(plan.seed)
    private val postponed = TreeMap<String, Int>()
    private var identity: MachineIdentity? = null
    private var nextSave = Save.FULL_AND_CONTINUE
    private var relay = Relay()

    /** 今の台 */
    @Volatile
    var machine: Machine = newMachine(relay)
        private set

    // ここから 4 つは、フック（プロセスのスレッド）とテストのスレッドが、このオブジェクトのモニターの中で読み書きする
    private var counting = false
    private var steps = 0L
    private var target = 0L
    private var stop: Stop? = null

    /** 差分の世代から入れ替えた回数 */
    var deltaSwaps = 0
        private set

    /** 全体の世代から入れ替えた回数 */
    var fullSwaps = 0
        private set

    /** kill で終わった直後に入れ替えた回数 */
    var killSwaps = 0
        private set

    /** 入力（Ctrl+C を含む）を渡した直後に入れ替えた回数。見送った分は、直後でなくなるので数えない */
    var inputSwaps = 0
        private set

    /** 復元の知らせ（`restored`）を受けるキューがあった入れ替えの回数（会話的なシェルが行を描き直す） */
    var redraws = 0
        private set

    val swaps: Int get() = deltaSwaps + fullSwaps

    fun start() {
        report.line(plan.toString())
        h.scheduler.hooks.beforeStepStart = { m, pid -> stepStarting(m, pid) }
        if (!plan.dropStepEnds) h.scheduler.hooks.afterUnregister = { m, pid -> stepEnded(m, pid) }
        if (plan.afterKill) {
            // カーネルロックの中。止める印を立てるだけで、待たない
            h.scheduler.hooks.afterFinishLocked = { m, rt -> if (rt.process.state == ProcessState.KILLED) stopAt(m, "kill の直後（pid ${rt.pid}）", killed = true) }
        }
        synchronized(this) {
            counting = true
            target = nextInterval().toLong()
        }
    }

    /** 終わり。これより後は数えない */
    fun finish() {
        val last = synchronized(this) {
            counting = false
            stop.also { stop = null }
        }
        last?.handle?.close()
        report.line("終わり: step $steps、差分から $deltaSwaps 回・全体から $fullSwaps 回、見送り $postponed")
    }

    private fun nextInterval(): Int = random.nextInt(plan.interval.first, plan.interval.last + 1)

    /**
     * step の始まり（CPU を持って、WASM を動かす前。カーネルロックの外）。ここで数える: 1 台で CPU を持つのは 1 プロセスなので、
     * このフックが遅れれば台も進まない。止める番号まで数えたのに [stepEnded] がまだ止めていなければ、ここで止める
     * （この step は WASM を動かさずに終わる）。[stepEnded] だけだと、そのスレッドが遅れる間に台本が終わりうる。
     * 止めている間・復元の間の、WASM が進まない空の step は数えない
     */
    @Synchronized
    private fun stepStarting(m: Machine, pid: Int) {
        if (!stopIfDue(m) { "step $steps の後（次の pid $pid の前）" }) steps++
    }

    /** step の終わり（カーネルロックの外）。次の step を待たずに止める（入力や読み込みを待つ位置でも止まるように） */
    @Synchronized
    private fun stepEnded(m: Machine, pid: Int) {
        stopIfDue(m) { "step $steps（pid $pid）の後" }
    }

    /** 止める番号まで数えていれば止める。数えない間（止まっているときを含む）か、止めたら `true` */
    private inline fun stopIfDue(m: Machine, reason: () -> String): Boolean {
        if (!counting || m !== machine || m.isQuiesced) return true
        if (steps < target || swaps >= plan.maxSwaps) return false
        stop = Stop(m.quiesce(), reason(), mustSwap = false)
        return true
    }

    @Synchronized
    private fun stopAt(m: Machine, reason: String, killed: Boolean = false, input: Boolean = false) {
        if (!counting || m !== machine) return
        val pending = stop
        // step の番号で止めた直後（step のフックはカーネルロックを取らないので、呼ぶ側の確かめの後でも止まりうる）なら、
        // その止めを、必ず入れ替える止めに変える。止めがないのに止まっているのは復元の間
        if (pending == null && m.isQuiesced) return
        stop = Stop(pending?.handle ?: m.quiesce(), reason, mustSwap = true, killed || pending?.killed == true, input || pending?.input == true)
    }

    /** 今の台を止めて、次の [poll] で必ず入れ替える。この後に渡した入力で起きたプロセスは、入れ替えるまで 1 歩も進まない */
    fun stopNow(reason: String) = stopAt(machine, reason, input = true)

    private fun resume(stop: Stop, stepsToNext: Int) {
        synchronized(this) {
            this.stop = null
            target = steps + stepsToNext
        }
        // カーネルロックを取るので、モニターの外で呼ぶ（フックは、カーネルロックの中でモニターを取る）
        stop.handle.close()
    }

    /** 止める位置に来ていれば、保存して入れ替える。今の台を返す */
    fun poll(): Machine {
        val stop = synchronized(this) { stop } ?: return machine
        val m = machine
        var save = nextSave
        var saved = write(m, stop, save) ?: return m
        if (save == Save.FULL_AND_CONTINUE) {
            if (!stop.mustSwap) {
                resume(stop, nextInterval())
                return m
            }
            // 今書いた全体を基準に、止めたまま差分を書いて入れ替える（この止めで差分の世代から戻す）
            save = Save.DELTA_AND_SWAP
            saved = write(m, stop, save) ?: return m
        }
        m.close()
        eventually(60_000, "閉じた台のスレッドが終わらない") { m.awaitTermination(1_000) }
        relay = Relay()
        val restored = newMachine(relay)
        synchronized(this) {
            // 戻し終わるまでは、復元の quiesce で step が進まない
            machine = restored
            this.stop = null
            target = steps + nextInterval()
            if (save == Save.DELTA_AND_SWAP) deltaSwaps++ else fullSwaps++
        }
        if (plan.throughHostWaits) restore(restored, saved.identity) else saved.states.restoring(h, saved.identity) { restore(restored, saved.identity) }
        if (stop.killed) killSwaps++
        if (stop.input) inputSwaps++
        if (restored.restoredEventQueues > 0) redraws++
        return restored
    }

    /**
     * 止めている [m] の写しを [save] の形で置き場へ書き、書いたものを返す。入れ替える形なら、古い台を画面から切る。
     * この位置では写せないときは、続けて次の step で取り直すことにして `null`
     */
    private fun write(m: Machine, stop: Stop, save: Save): Saved? {
        val swapping = save != Save.FULL_AND_CONTINUE
        val base = if (save == Save.DELTA_AND_SWAP) checkNotNull(store.deltaBaseFor(identity!!, owner)) { "全体を書いた後なのに基準がない" } else null
        // 比べる表は、1 回ごとに捨てる（全プロセスのメモリの写しを持つので）
        val states = SavedStateComparison()
        var postpone: String? = null
        var captured: SavedStateComparison.Captured? = null
        var processes = ""
        eventuallyDescribe(60_000, { "止まらない: ${stop.reason}、${m.describeProcesses()}\n$report" }) {
            m.lock.withLockValue {
                postpone = postponeReasonLocked(m)
                if (postpone == null) {
                    processes = m.describeProcesses()
                    captured = states.capture(m, base, FullSaveRule(1.0)) { if (plan.sabotage == SwapPlan.Sabotage.DROP_PENDING_OUTPUT) m.consoleTtyLocked().let { it.consumeOutput(it.outputAvailable, m.wakeSink) } }
                }
            }
            postpone != null || captured != null
        }
        postpone?.let {
            postponed.merge(it, 1, Int::plus)
            resume(stop, stepsToNext = 1)
            return null
        }
        val copy = captured!!
        if (swapping && plan.sabotage != SwapPlan.Sabotage.KEEP_OLD_SCREEN) relay.connected = false
        val written = store.write(identity ?: store.assignNewId(owner)!!, owner, copy.source)
        states.written(written.identity, copy)
        identity = written.identity
        report.line("${stop.reason}: $save、世代 ${written.identity.generation}、$processes")
        assertEquals(save == Save.DELTA_AND_SWAP, written.delta, "差分の世代か")
        nextSave = when (save) {
            Save.FULL_AND_CONTINUE -> Save.DELTA_AND_SWAP
            Save.DELTA_AND_SWAP -> Save.FULL_AND_SWAP
            Save.FULL_AND_SWAP -> Save.FULL_AND_CONTINUE
        }
        return Saved(written.identity, states)
    }

    /**
     * この位置では入れ替えずに、続けて次の step で取り直す理由。なければ `null`（まだ動いている step があるだけなら、待てば写せる）。
     * カーネルロックの中で呼ぶ
     */
    private fun postponeReasonLocked(m: Machine): String? {
        if (m.kernel.initPid == 0) return "init が終わった"
        val live = m.kernel.processes.all().filter { !it.state.isTerminal }
        // 葉の関数で燃料が尽きると、スレッドを持ったまま燃料を待つ。止めている間は燃料が来ないので、待っても写せない
        if (live.any { it.state == ProcessState.WAITING_FUEL }) return "スレッドを持って燃料を待つ"
        val readiness = m.saveReadiness()
        if (readiness == SaveReadiness.TRANSIENT) return null
        assertEquals(SaveReadiness.READY, readiness, "保存できないプロセスがいる")
        val hostWaits = live.any { m.runtime(it.pid)!!.hostWaits.isNotEmpty() }
        return when {
            hostWaits != plan.throughHostWaits -> if (hostWaits) "ホスト側の処理を待つ" else "ホスト側の処理を待っていない"
            plan.sabotage != null && m.consoleTtyLocked().outputAvailable == 0 -> "出力が残っていない"
            else -> null
        }
    }

    private fun restore(m: Machine, identity: MachineIdentity) {
        val outcomes = CopyOnWriteArrayList<String>()
        val listener = RestoreListener { _, outcome, cause -> outcomes += if (cause == null) "$outcome" else "$outcome（$cause）" }
        val bootConfig = BootConfig.builder().addBootDisk("none").build()
        assertTrue(m.restore(RestoreRequest(RestoreSource(store, identity.id, identity.generation), bootConfig, listener)))
        eventually(60_000, "復元が終わらない") {
            h.scheduler.tick()
            Thread.sleep(1)
            outcomes.isNotEmpty()
        }
        assertEquals(listOf("${RestoreOutcome.RESTORED}"), outcomes.toList())
    }
}
