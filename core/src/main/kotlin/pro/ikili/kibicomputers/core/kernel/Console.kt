package pro.ikili.kibicomputers.core.kernel

import pro.ikili.kibicomputers.core.kernel.process.ProcessRuntime
import pro.ikili.kibicomputers.core.kernel.tty.Tty
import pro.ikili.kibicomputers.core.kernel.tty.TtyBytes
import pro.ikili.kibicomputers.core.machine.isFatal
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * コンソールの出力を書く先（表示デバイス。#355、[Console.sink]）。
 * ロックの順は「[lock] → カーネルロック」。カーネルロックを持ったまま [lock] を取らない
 */
internal interface ConsoleSink {
    /** 書く先の状態を守るロック */
    val lock: ReentrantLock

    /** 最後の [write]・[writeLastLine] で触ったセルの数（燃料と tick の上限で数える重さ） */
    val cost: Long

    /**
     * [lock] を持って呼ぶ。[bytes]（TTY を通ったバイト列）を端末として書く。[cost] が [budget]（正）に届いたら読むのを止める
     * （超えてよいのは 1 操作の分まで。少なくとも 1 バイトは読む）。読んだバイト数を返す
     */
    fun write(bytes: ByteArray, budget: Long): Int

    /** [lock] を持って呼ぶ。前の出力が途中で切れていても読めるように、新しい行に [line] を書く */
    fun writeLastLine(line: ByteArray)
}

/**
 * マシン 1 台のコンソール（#1296、ADR 1296）。端末に書く道をここに集める。
 *
 * - **列は 1 本**: プロセスの出力・エコー・カーネルの文言は、どれも書いた時にカーネルロックの中で TTY（[Tty]）の出力に積む。
 *   順はその列だけで決まる。TTY がない間の文言は [early] に置き、TTY ができたら先頭に入れる
 * - **排出は 1 つ**（[drain]）: 書く先のロックを持って、出力を覗き、上限まで書き、読んだ分だけ除く。先頭から除いてよいのは、
 *   書く先があれば、そのロックを持つ者だけ
 *   - プロセス（[pumpFromProcess]）: 空になるまで、[CELLS_PER_TICK] ごとにロックを放して回し、触った数の燃料を払う
 *   - メインスレッド（[drainOnTick]）: 予約がなく、ロックが待たずに取れたときだけ、1 tick の上限（[cellsPerTick]）まで書く
 * - **待ってロックを取るメインスレッドの道**は、書く先を替えるとき（[retarget]・[abandon]）と止まるとき（[finish]）だけ
 * - 画面がないときは、接続層が受け取るなら（[MachineHost.receivesConsoleOutput]）渡し、そうでなければその場で捨てる
 *
 * 不変条件: 列に出力があれば、次に見る印（[markDirty]）が積まれている（復元の知らせを配るまでの [held] の間を除く）。
 */
internal class Console(private val machine: Machine) {
    private val lock: ReentrantLock get() = machine.lock

    /** 書く先（最初につないだ画面の表示デバイス）。替えるのはメインスレッドで、前の書く先のロックを持って行う */
    @Volatile
    var sink: ConsoleSink? = null
        private set

    /** TTY がない間の文言（CR LF にしてある。カーネルロック） */
    private val early = TtyBytes(Tty.KERNEL_SLACK_BYTES)

    /** 列に出力があるかもしれず、通知の列に印を積んである */
    private val dirty = AtomicBoolean(false)

    /** この tick に列を見送った・書ききれなかったので、配り終えたら次の tick の印を積む（メインスレッド） */
    private var remark = false

    /** 復元を受け付けてから、結果を受け手に知らせるまで（受け手が画面をつなぐ）。その間は配らない。書くのはカーネルロックの中 */
    @Volatile
    private var held = false

    /** 止まった理由の行（CRASHED。カーネルロック）。立ったら、プロセスは続きを書かず、文言も受け付けない */
    private var lastLine: ByteArray? = null

    /** [finish] で理由を書いた。後の出力は捨てる（メインスレッド） */
    private var finished = false

    /** 捨てたカーネルの文言と、端末が例外を投げて飛ばした出力のバイト数（数え口） */
    val droppedBytes = AtomicLong()

    /** 1 tick にメインスレッドで処理するセルの数の上限（#357。テストで変える） */
    var cellsPerTick: Long = CELLS_PER_TICK

    // 今の tick に、メインスレッドがまだ書いてよいセルの数（書く先が替わっても分け合う）
    private var budgetTick = Long.MIN_VALUE
    private var budgetLeft = 0L

    /** 今の tick にメインスレッドが書いたセルの数（テスト用） */
    val cellsUsedThisTick: Long get() = if (machine.scheduler.now == budgetTick) cellsPerTick - budgetLeft else 0

    /** 配っていない出力のバイト数（テスト用） */
    val pendingBytes: Int get() = lock.withLock { pendingLocked() }

    // ---- 列 ----

    private fun ttyLocked(): Tty? = machine.kernel.consoleTtyId.let { if (it == 0) null else machine.kernel.objects[it] as? Tty }

    private fun pendingLocked(): Int = ttyLocked()?.outputAvailable ?: early.length

    private fun peekLocked(max: Int): ByteArray = ttyLocked()?.peekOutput(max) ?: early.peek(max)

    private fun consumeLocked(n: Int) {
        val tty = ttyLocked()
        if (tty != null) tty.consumeOutput(n, machine.wakeSink) else early.skip(n)
    }

    /** 列を空にする（書き手を起こす） */
    private fun discardLocked() = consumeLocked(pendingLocked())

    /**
     * カーネルの文言を列に積む（LF は CR LF にする）。どのスレッドから呼んでもよい。待たない。
     * 入りきらなければ全部を捨てて数え、`false`
     */
    fun writeKernel(bytes: ByteArray, offset: Int, length: Int): Boolean {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) { "範囲が配列の外" }
        if (length == 0) return true
        val text = nlToCrNl(bytes, offset, length)
        return lock.withLock {
            val tty = ttyLocked()
            val accepted = when {
                lastLine != null -> false
                tty != null -> tty.writeKernel(text, machine.wakeSink)
                early.length + text.size > Tty.KERNEL_SLACK_BYTES -> false
                else -> {
                    early.addAll(text)
                    markDirty()
                    true
                }
            }
            if (!accepted) droppedBytes.addAndGet(text.size.toLong())
            accepted
        }
    }

    /** TTY ができた・戻した直後に、[early] を先頭に入れる（カーネルロックの中） */
    fun adoptEarlyLocked() {
        val tty = ttyLocked() ?: return
        if (early.length == 0) return
        if (!tty.prependKernel(early.toByteArray())) droppedBytes.addAndGet(early.length.toLong())
        early.clear()
    }

    /** 復元を受け付けた: 結果を知らせるまで配らない（カーネルロックの中） */
    fun holdLocked() {
        held = true
    }

    /** 復元の結果を受け手に知らせた（画面がつながった）: 溜めた出力を配り始める */
    fun release(): Unit = lock.withLock {
        held = false
        if (pendingLocked() > 0) markDirty()
    }

    /** 列に出力がある印を、通知の列に積む（もう積んであれば何もしない） */
    fun markDirty() {
        if (dirty.compareAndSet(false, true)) machine.postConsoleMark()
    }

    // ---- 予約（#419・#890） ----

    /**
     * コンソールの TTY に書いて、まだ [pumpFromProcess] で書き終えていないプロセスの数（#419。カーネルロック）。
     * 0 より大きい間は、メインスレッドは列に触らない（その出力は、書いたプロセスが燃料で払って書く）。
     * 予約の持ち主はプロセスで（[ProcessRuntime.consolePumpReserved]。1 つのプロセスが数えるのは 1 つまで）、[pumpFromProcess] か
     * プロセスの終わり（`ProcessRunner.finishLocked`）の早い方で戻る（#890。スタックが尽きて [pumpFromProcess] に届かなくても残らない）。
     * 書くのはカーネルロックの中。メインスレッドは、見送るかを決めるためにロックなしでも読む（[drainOnTick]）
     */
    @Volatile
    var reserved = 0
        private set

    /**
     * コンソールの TTY に書いたプロセス [rt] が、この後に [pumpFromProcess] で書くと予約する（#419）。
     * TTY に書いたのと同じカーネルロックの中で呼ぶ。もう予約していれば何もしない（#890）。
     * 中では印と数のフィールドだけを読み書きし、ほかの関数を呼ばない（スタックが尽きうるのは、この関数の入口だけにする）
     */
    fun reserveLocked(rt: ProcessRuntime) {
        if (!rt.consolePumpReserved) {
            rt.consolePumpReserved = true
            reserved++
        }
    }

    /** プロセス [rt] の予約を消す（カーネルロックの中）。予約していなければ何もしない。[reserveLocked] と同じく、フィールドだけを読み書きする */
    fun unreserveLocked(rt: ProcessRuntime) {
        if (rt.consolePumpReserved) {
            rt.consolePumpReserved = false
            reserved--
        }
    }

    // ---- 排出 ----

    /**
     * 列の出力を、触ったセルが [budget] に届くまで [s] に書く（[s] のロックを持って呼ぶ）。触ったセルの数を返す。
     * [writer] が書き手のプロセス（`null` ならメインスレッド）。[ignoreReservation] なら、予約があっても書く（止まるとき・書く先を替えるとき）。
     *
     * 端末が例外を投げたら、プロセスの道ではそのまま投げる（除いていないので、残りはメインスレッドが書く。途中まで書いた分は重なりうる）。
     * メインスレッドの道では、同じ所で毎 tick 投げ続けないように、渡した塊を捨てて数え、この tick は止める
     */
    private fun drain(s: ConsoleSink, budget: Long, writer: ProcessRuntime? = null, ignoreReservation: Boolean = false): Long {
        var used = 0L
        var read = 0
        while (true) {
            val chunk = lock.withLock {
                consumeLocked(read)
                nextLocked(s, used < budget, writer, ignoreReservation)
            } ?: return used
            read = try {
                s.write(chunk, budget - used).also { used += s.cost }
            } catch (t: Throwable) {
                if (writer != null || isFatal(t)) throw t
                machine.reportHostFailure(Machine.HostFailureKind.SCREEN_WRITE, t)
                droppedBytes.addAndGet(chunk.size.toLong())
                used = budget
                chunk.size
            }
        }
    }

    /**
     * 次に書く塊の写し。書かないなら `null`。プロセスが書き終えた（空になった・続けられない）なら、それを確かめたのと同じ
     * カーネルロックの中で予約を消す（間に、メインスレッドがプロセスの出力を取らないように。#419）
     */
    private fun nextLocked(s: ConsoleSink, more: Boolean, writer: ProcessRuntime?, ignoreReservation: Boolean): ByteArray? {
        val empty = pendingLocked() == 0
        if (writer != null) {
            if (empty || sink !== s || writer.killed || lastLine != null) {
                unreserveLocked(writer)
                return null
            }
        } else {
            remark = !empty
            if (empty || reserved > 0 && !ignoreReservation) return null
        }
        return if (more) peekLocked(PEEK_BYTES) else null
    }

    /**
     * コンソールの TTY に書いて予約したプロセス [rt] が、自分のスレッドで列を空になるまで書く（`ProcessContext.flushConsole`。#355）。
     * 塊ごとにロックを放し、触ったセルの数を [pay] に渡す（途中で止められても、書いた分は払っている）。
     * カーネルロックを持っている（ロックの順）なら、書かずに予約だけ消し、メインスレッドに任せる。
     *
     * 予約をここで消すのは、例外でない道だけ（#890）。途中でスタックが尽きた（表示デバイスのロック・カーネルロックを取る途中など）ときは、
     * 同じ深さの `finally` で取り戻そうとはせず（また溢れる。ADR 0043）、プロセスの終わり（`ProcessRunner.finishLocked`。スタックが
     * 空いた浅いところ）が戻す。予約してからここに入るまでの間で尽きたときも同じ
     */
    inline fun pumpFromProcess(rt: ProcessRuntime, pay: (cells: Long) -> Unit) {
        do {
            val cells = pumpChunk(rt)
            if (cells > 0) pay(cells)
        } while (rt.consolePumpReserved)
    }

    /** [pumpFromProcess] の 1 塊。触ったセルの数を返す（書かなければ 0） */
    fun pumpChunk(rt: ProcessRuntime): Long {
        val s = sink
        val kernelLocked = lock.isHeldByCurrentThread
        if (s == null || kernelLocked) {
            // 接続層は、カーネルロックを持たずに呼ぶ。持っている（ロックの順）なら、捨てるかもメインスレッドに任せる
            val discard = !kernelLocked && !hostReceives(onProcessThread = true)
            lock.withLock {
                // 画面がなく、受け取る者もいない: 次の tick を待たせずに、その場で捨てる
                if (discard && sink == null) discardLocked()
                unreserveLocked(rt)
            }
            return 0
        }
        s.lock.lock()
        try {
            return drain(s, CELLS_PER_TICK, rt)
        } finally {
            s.lock.unlock()
        }
    }

    /** 今の tick に、まだ書いてよいセルの数 */
    private fun budget(): Long {
        val tick = machine.scheduler.now
        if (tick != budgetTick) {
            budgetTick = tick
            budgetLeft = cellsPerTick
        }
        return budgetLeft
    }

    /** メインスレッドの上限の残りまで [s] に書く（[s] のロックを持って呼ぶ） */
    private fun drainWithinBudget(s: ConsoleSink, ignoreReservation: Boolean) {
        val left = budget()
        if (left > 0) budgetLeft = left - drain(s, left, ignoreReservation = ignoreReservation)
    }

    /**
     * 通知の列の印を見た（メインスレッド）。書く先のロックを待たない。残ったら、配り終えたところで次の tick の印を積む（[remarkAfterTick]）。
     *
     * 書き手がいて見送る tick では、カーネルロックも取らない: 書き手はそのロックを細かく取り直しているので、出力し続ける台の数だけ
     * 奪い合うと tick が延びる（#351）。残りがあるかは見ずに、次の tick に見直す
     */
    fun drainOnTick() {
        dirty.set(false)
        val s = sink
        when {
            // 配り始めるときに [release] が印を積む
            held -> Unit
            finished -> lock.withLock { discardLocked() }
            s == null -> deliverToHost(EMPTY)
            reserved > 0 || budget() <= 0 || !s.lock.tryLock() -> remark = true
            else -> try {
                drainWithinBudget(s, ignoreReservation = false)
            } finally {
                s.lock.unlock()
            }
        }
    }

    /** 1 回の通知を配り終えた: 残りがあれば次の tick の印を積む（この tick の中では見直さない） */
    fun remarkAfterTick() {
        if (!remark) return
        remark = false
        markDirty()
    }

    /**
     * 接続層が、画面のない台の出力を受け取るか。接続層が例外を投げたら、ログに出して、受け取らないとして扱う（ADR 0044）。
     * プロセスのスレッドで尽きたスタックは、ゲストの呼び出しの深さによるので、そのまま投げる（ADR 0043）
     */
    private fun hostReceives(onProcessThread: Boolean): Boolean = try {
        machine.host.receivesConsoleOutput()
    } catch (t: Throwable) {
        if (isFatal(t) || onProcessThread && t is StackOverflowError) throw t
        machine.reportHostFailure(Machine.HostFailureKind.CONSOLE_OUTPUT, t)
        false
    }

    /** 画面がない: 列の全部と [tail] を接続層に渡す（受け取らないなら捨てる） */
    private fun deliverToHost(tail: ByteArray) {
        val receives = hostReceives(onProcessThread = false)
        val output = lock.withLock { (if (receives) peekLocked(Int.MAX_VALUE) else EMPTY).also { discardLocked() } }
        if (!receives) return
        val bytes = if (tail.isEmpty()) output else output + tail
        if (bytes.isEmpty()) return
        machine.safely(Machine.HostFailureKind.CONSOLE_OUTPUT) { machine.host.onConsoleOutput(machine, bytes) }
    }

    // ---- 書く先・止まるとき（メインスレッド。ここだけは書く先のロックを待つ。待つのは長くて 1 塊） ----

    /**
     * 書く先を [next] に替える。前の書く先には、この tick の上限の残りまで書く（電源を切ったときなど、もう書く tick がないため。#381）。
     * 残りは列に置いたままなので、[next] があればそこへ出る
     */
    fun retarget(next: ConsoleSink?) {
        val old = sink
        if (old === next) return
        if (old == null) {
            sink = next
        } else {
            old.lock.withLock {
                if (!finished) drainWithinBudget(old, ignoreReservation = true)
                sink = next
            }
        }
        lock.withLock { if (!held && pendingLocked() > 0) markDirty() }
    }

    /** [s] が書く先なら、もう何も書かずに外す（画面のブロックがなくなったとき。#397） */
    fun abandon(s: ConsoleSink) {
        if (sink === s) s.lock.withLock { sink = null }
    }

    /** CRASHED になった: 理由の行を決め、ここから後の書き込みを止める（カーネルロックの中） */
    fun closeLocked(reason: String) {
        if (lastLine != null) return
        lastLine = "$reason\r\n".toByteArray(Charsets.UTF_8)
    }

    /**
     * CRASHED の台の出力を終える（メインスレッド。1 台に 1 回）。残りをこの tick の上限まで書いて余りを捨て、最後に理由の行だけを
     * 上限の外で書く。CRASHED を知らせる前（ケースがマシンを外して画面がつながらなくなる前）に呼ぶ
     */
    fun finish() {
        val reason = lock.withLock { lastLine } ?: return
        if (finished) return
        finished = true
        val s = sink ?: return deliverToHost(reason)
        machine.safely(Machine.HostFailureKind.SCREEN_WRITE) {
            s.lock.withLock {
                drainWithinBudget(s, ignoreReservation = true)
                lock.withLock { discardLocked() }
                s.writeLastLine(reason)
            }
        }
    }

    // ---- 入力 ----

    /**
     * 入力 [bytes] を TTY に渡し、同じカーネルロックの区間で [then]（キーのイベントを出す。#326）を呼ぶ。入力の入口はここだけ。
     * 中身は [Machine.offerConsoleInput]
     */
    fun input(bytes: ByteArray, offset: Int, length: Int, splittable: Boolean, then: (() -> Unit)?): Int = lock.withLock {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) { "範囲が配列の外" }
        // 復元の途中は受け付けない（表を空のまま保つ。#85）
        val accepted = if (length == 0 || machine.isRestoringLocked) {
            0
        } else {
            val tty = machine.consoleTtyLocked()
            val r = tty.input(bytes, offset, length, machine.wakeSink, splittable)
            if (r.signals.isNotEmpty()) {
                val handler = machine.ttySignalHandler
                for (signal in r.signals.distinct()) handler.onSignal(machine, signal, tty.foregroundGroup)
            }
            length - r.dropped
        }
        then?.invoke()
        accepted
    }

    companion object {
        /**
         * 1 度のロックで処理するセルの数と、1 tick にメインスレッドで処理するセルの数の上限（仮の値。確定は #251）。いちばん大きい画面
         * （160x50）の全体を 8 回書き換えられる
         */
        const val CELLS_PER_TICK: Long = 160L * 50 * 8

        /** 1 度に覗く量（バイト）。少ないバイトで上限に届く出力（画面の消去など）で、残りの全部を何度も写さない */
        private const val PEEK_BYTES = 4096

        private val EMPTY = ByteArray(0)

        private const val CR: Byte = 0x0D
        private const val LF: Byte = 0x0A

        /** [bytes] の範囲を写し、LF を CR LF にする（ONLCR と同じ） */
        private fun nlToCrNl(bytes: ByteArray, offset: Int, length: Int): ByteArray {
            val lf = (offset until offset + length).count { bytes[it] == LF }
            val out = ByteArray(length + lf)
            var j = 0
            for (i in offset until offset + length) {
                if (bytes[i] == LF) out[j++] = CR
                out[j++] = bytes[i]
            }
            return out
        }
    }
}
