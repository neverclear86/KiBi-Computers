package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import pro.ikili.kibicomputers.core.device.KEYBOARD_ADDRESS
import pro.ikili.kibicomputers.core.device.KeyboardDevice
import pro.ikili.kibicomputers.core.device.lines
import pro.ikili.kibicomputers.core.display.DisplayDevice
import pro.ikili.kibicomputers.core.display.ScreenTier
import pro.ikili.kibicomputers.core.input.Key
import pro.ikili.kibicomputers.core.input.KeyEvents
import pro.ikili.kibicomputers.core.input.KeyModifiers
import pro.ikili.kibicomputers.core.input.KeyboardEvent
import pro.ikili.kibicomputers.core.kernel.event.EventFilter
import pro.ikili.kibicomputers.core.kernel.event.EventQueue
import pro.ikili.kibicomputers.core.kernel.io.WriteResult
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessRuntime
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** コンソールの排出（#1296）: 書き手の塊・メインスレッドが待たないこと・CRASHED との重なり */
@Timeout(10, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
internal class ConsoleTest {
    private val limit = Duration.ofSeconds(120)

    /** 本物の端末に書き、ロックの取り方と、1 度のロックで書いたセルを数える書く先 */
    private class CountingSink(val display: DisplayDevice) : ConsoleSink by display.consoleSink {
        private val main = Thread.currentThread()
        private var held = 0L

        /** メインスレッドが待ってロックを取った回数 */
        val mainWaits = AtomicInteger()

        /** 1 度のロックで書いたセルの最大と、書き手がロックを取り直した回数 */
        @Volatile
        var maxHeld = 0L
        val chunks = AtomicInteger()

        /** 書き手のスレッドが書いたセルの合計 */
        val writtenByProcess = AtomicLong()

        /** 書き手のスレッドが端末に書いた後（ロックを持ったまま）に呼ぶ */
        @Volatile
        var afterProcessWrite: (() -> Unit)? = null

        override val lock = object : ReentrantLock(true) {
            override fun lock() {
                if (Thread.currentThread() === main) mainWaits.incrementAndGet() else chunks.incrementAndGet()
                super.lock()
            }

            override fun unlock() {
                held = 0
                super.unlock()
            }
        }

        override fun write(bytes: ByteArray, budget: Long): Int {
            val n = display.consoleSink.write(bytes, budget)
            held += cost
            maxHeld = maxOf(maxHeld, held)
            if (Thread.currentThread() !== main) {
                writtenByProcess.addAndGet(cost)
                afterProcessWrite?.invoke()
            }
            return n
        }
    }

    private fun ProcessContext.print(m: Machine, bytes: ByteArray) {
        val r = withKernelLock {
            m.consoleTtyLocked().write(bytes, 0, bytes.size, wakeSink).also { reserveConsoleFlushLocked() }
        }
        assertEquals(WriteResult.Bytes(bytes.size), r)
        flushConsole()
    }

    private fun Machine.spawnWriter(h: Harness, bytes: ByteArray): ProcessRuntime =
        spawnRt(
            h.program(hostCallModule()),
            runDriver(ProcessKind.BLOCKING) { ctx, b -> b.host(ctx) { c, _, _ -> c.print(this, bytes).let { LongArray(0) } } },
        )

    @ParameterizedTest
    @ValueSource(strings = ["y\n", "\u001bc", "\u001b[2J"])
    fun `書き手は塊ごとにロックを放し、その間のtickとキー入力はロックを待たない`(unit: String) = timeout(limit) {
        Harness().use { h ->
            val m = h.machine(fuelPerTick = 1_000_000_000)
            val sink = CountingSink(DisplayDevice.forTier(ScreenTier.PIXEL))
            m.console.retarget(sink)
            val keyboard = KeyboardDevice().also { m.devices.attach(KEYBOARD_ADDRESS, it) }
            // 書いている最中（ロックを持ったまま）に tick と入力が済むまで、書き手を止める。最初の 5 塊で行う
            val rounds = 5
            val inside = List(rounds) { CountDownLatch(1) }
            val done = List(rounds) { CountDownLatch(1) }
            var round = 0
            sink.afterProcessWrite = {
                if (round < rounds) {
                    inside[round].countDown()
                    done[round].awaitKeepingInterrupt()
                    round++
                }
            }
            // LF は CR LF になる。できあがりが TTY の上限に収まる量
            val count = m.config.consoleOutputBytes / (unit.length + unit.count { it == '\n' })
            val rt = m.spawnWriter(h, unit.repeat(count).toByteArray())
            for (i in 0 until rounds) {
                eventually(30_000, "書き手が書かない") {
                    // 止まるまでは tick で進める（燃料を配る）
                    if (inside[i].count > 0 && i == 0) h.scheduler.tick()
                    inside[i].count == 0L
                }
                assertTrue(sink.lock.isLocked)
                keyboard.input(KeyboardEvent.Text("k"))
                h.scheduler.tick()
                assertEquals(0, m.console.cellsUsedThisTick, "書いている間、メインスレッドは書かない")
                done[i].countDown()
            }
            eventually(60_000, "書き終わらない: ${rt.process.state}") {
                h.scheduler.tick()
                rt.process.state.isTerminal && m.console.pendingBytes == 0
            }
            assertEquals(ProcessState.EXITED, rt.process.state, "${rt.lastError}")
            assertEquals(0, sink.mainWaits.get(), "メインスレッドがロックを待った回数")
            val operation = sink.display.text.width.toLong() * sink.display.text.height + sink.display.text.width
            assertTrue(sink.maxHeld <= Console.CELLS_PER_TICK + operation, "1 度のロックで ${sink.maxHeld} セル")
            assertTrue(sink.chunks.get() > 1, "塊に分けていない")
            val written = sink.writtenByProcess.get()
            assertTrue(h.scheduler.fuelConsumedTotal >= written, "書いた $written セルの分を払っていない: ${h.scheduler.fuelConsumedTotal}")
            assertEquals(0, m.lock.withLock { m.console.reserved })
        }
    }

    @Test
    fun `書き手がいて見送るtickは、カーネルロックも待たない`() = timeout(limit) {
        Harness().use { h ->
            val m = h.machine(fuelPerTick = 1_000_000_000)
            val sink = CountingSink(DisplayDevice.forTier(ScreenTier.PIXEL))
            m.console.retarget(sink)
            val inside = CountDownLatch(1)
            val done = CountDownLatch(1)
            sink.afterProcessWrite = {
                inside.countDown()
                done.awaitKeepingInterrupt()
            }
            val rt = m.spawnWriter(h, "y\n".toByteArray())
            eventually(30_000, "書き手が書かない") {
                if (inside.count > 0) h.scheduler.tick()
                inside.count == 0L
            }
            // 書き手が取り直しているカーネルロックの代わりに、別のスレッドが持ったままにする。待つなら戻らない（出力し続ける台の数だけ tick が延びる）
            val holding = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holder = Thread {
                m.lock.withLock {
                    holding.countDown()
                    release.awaitKeepingInterrupt()
                }
            }
            holder.isDaemon = true
            holder.start()
            try {
                holding.awaitOrFail("カーネルロックを持てない")
                m.console.drainOnTick()
            } finally {
                release.countDown()
                holder.joinOrFail("カーネルロックを放さない")
                done.countDown()
            }
            eventually(30_000, "書き終わらない") {
                h.scheduler.tick()
                rt.process.state.isTerminal && m.console.pendingBytes == 0
            }
            assertEquals(ProcessState.EXITED, rt.process.state, "${rt.lastError}")
        }
    }

    @Test
    fun `書き手が塊の途中にいる間にCRASHEDになっても、理由が最後に出る`() = timeout(limit) {
        Harness().use { h ->
            val m = h.machine(fuelPerTick = 1_000_000_000)
            val sink = CountingSink(DisplayDevice.forTier(ScreenTier.PIXEL))
            m.console.retarget(sink)
            val inside = CountDownLatch(1)
            sink.afterProcessWrite = {
                if (inside.count > 0) {
                    inside.countDown()
                    // メインスレッドが理由を書こうとしてロックを待つまで、書いている途中のままにする
                    while (!sink.lock.hasQueuedThreads()) Thread.onSpinWait()
                }
            }
            val rt = m.spawnWriter(h, "y\n".repeat(5_000).toByteArray())
            eventually(30_000, "書き手が書かない") {
                if (inside.count > 0) h.scheduler.tick()
                inside.count == 0L
            }
            m.lock.withLock { m.inconsistencyLocked("テスト") }
            h.scheduler.tick()
            assertEquals(1, sink.mainWaits.get())
            eventually(30_000, "書き手が終わらない") {
                h.scheduler.tick()
                rt.process.state.isTerminal
            }
            repeat(3) { h.scheduler.tick() }
            assertEquals(Machine.CRASH_NOTICE, sink.display.lines().last { it.isNotEmpty() })
            assertEquals(0, m.console.pendingBytes)
            assertEquals(MachineState.CRASHED, m.state)
        }
    }

    @Test
    fun `キーはTTYに入れた後に、同じカーネルロックの中でイベントを出す。バイト列が空のキーもイベントを出す`() = timeout(limit) {
        Harness().use { h ->
            val m = h.machine()
            val keyboard = KeyboardDevice().also { m.devices.attach(KEYBOARD_ADDRESS, it) }
            val queue = m.lock.withLock {
                EventQueue(EventFilter.ALL, 64).also {
                    m.kernel.objects.add(it)
                    m.kernel.events.subscribe(it, m.kernel.objects)
                }
            }
            // Ctrl+C を TTY が処理した時（カーネルロックの中）には、まだイベントを出していない
            var sizeAtSignal = -1
            m.ttySignalHandler = TtySignalHandler { _, _, _ -> sizeAtSignal = queue.size }
            assertEquals(1, keyboard.input(KeyboardEvent.KeyDown(Key.C, KeyModifiers.CONTROL, false)))
            assertEquals(0, sizeAtSignal, "TTY に入れるより先にイベントを出した")
            assertEquals(0, keyboard.input(KeyboardEvent.KeyUp(Key.C, KeyModifiers.CONTROL)))
            assertEquals(listOf(KeyEvents.PRESSED, KeyEvents.RELEASED), m.lock.withLock { queue.take(10) }.events.map { it.type })
        }
    }
}
