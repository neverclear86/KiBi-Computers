package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.io.WriteResult
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.tty.Tty
import java.nio.file.Paths
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** カーネルと接続層の境界（#44）: 環境、通知（状態・コンソール・接続層への処理）、メインスレッドでのホスト呼び出し */
class HostBoundaryTest {
    private val limit = Duration.ofSeconds(30)

    /** 通知を起きた順に文字列で記録する */
    private class RecordingHost : MachineHost {
        val log: MutableList<String> = CopyOnWriteArrayList()
        val threads: MutableSet<Thread> = ConcurrentHashMap.newKeySet()
        val console = java.io.ByteArrayOutputStream()

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) {
            threads += Thread.currentThread()
            log += "state:$state"
        }

        override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
            threads += Thread.currentThread()
            log += "console:${String(bytes)}"
            synchronized(console) { console.write(bytes, 0, bytes.size) }
        }
    }

    /** tick を呼ばずに動けるよう、マシンに燃料を入れておく */
    private fun Machine.giveFuel() = lock.withLockValue { kernel.fuel = config.fuelPerTick }

    private fun Harness.tickUntil(message: String = "条件がそろわない", condition: () -> Boolean) = eventually(10_000, message) {
        scheduler.tick()
        Thread.sleep(1)
        condition()
    }

    @Test
    fun `環境はプロセスから見え、既定はDEFAULT`() = timeout(limit) {
        Harness().use { h ->
            assertSame(MachineEnvironment.DEFAULT, h.machine().environment)
            val clock = object : MachineClock {
                override fun realtimeNanos(): Long = 1
                override fun monotonicNanos(): Long = 2
                override fun worldTicks(): Long = 3
            }
            val env = MachineEnvironment.builder()
                .clock(clock)
                .entropy { it.fill(7) }
                .disks(DiskSnapshot.of(mapOf("a" to ResolvedDisk(Paths.get("disk-a"), 1024, 16))))
                .storageDirectory(Paths.get("save"))
                .build()
            val m = h.machine(environment = env)
            val seen = AtomicReference<MachineEnvironment>()
            val pid = m.spawnTest(h.program(hostCallModule()), runDriver(configure = { ctx, b -> b.host(ctx) { c, _, _ -> seen.set(c.environment); LongArray(0) } }))
            h.tickUntil { m.stateOf(pid) == ProcessState.EXITED }
            assertSame(env, seen.get())
            assertEquals(3, env.clock.worldTicks())
            assertEquals(Paths.get("disk-a"), env.disks.resolve("a")?.directory)
            assertEquals(null, env.disks.resolve("b"))
            assertEquals(Paths.get("save"), env.storageDirectory)
            val bytes = ByteArray(4).also { env.entropy.fill(it) }
            assertArrayEquals(byteArrayOf(7, 7, 7, 7), bytes)
        }
    }

    @Test
    fun `既定の時計と乱数`() {
        val clock = MachineClock.SYSTEM
        val wall = System.currentTimeMillis() * 1_000_000
        assertTrue(Math.abs(clock.realtimeNanos() - wall) < 60_000_000_000L)
        val a = clock.monotonicNanos()
        assertTrue(clock.monotonicNanos() >= a)
        assertEquals(0, clock.worldTicks())
        val bytes = ByteArray(32)
        EntropySource.SECURE.fill(bytes)
        assertTrue(bytes.any { it != 0.toByte() })
        assertEquals(null, DiskResolver.NONE.resolve("x"))
        assertEquals(null, MachineEnvironment.DEFAULT.storageDirectory)
    }

    @Test
    fun `コンソールと積んだ処理はtickの中でメインスレッドから配られ、コンソールは1本の列として書いた順にまとまる`() = timeout(limit) {
        Harness().use { h ->
            val host = RecordingHost()
            val m = h.machine(host = host)
            m.giveFuel()
            val pid = m.spawnTest(
                h.program(hostCallModule()),
                runDriver(configure = { ctx, b ->
                    b.host(ctx) { c, _, _ ->
                        c.writeConsole("he".toByteArray())
                        c.writeConsole("xllox".toByteArray(), 1, 3)
                        m.postHostCallback { host.threads += Thread.currentThread(); host.log += "callback:1" }
                        c.writeConsole("!".toByteArray())
                        m.postHostCallback { host.threads += Thread.currentThread(); host.log += "callback:2" }
                        LongArray(0)
                    }
                }),
            )
            eventually { m.stateOf(pid) == ProcessState.EXITED }
            // tick を呼ぶまで何も配られない
            assertTrue(host.log.isEmpty(), host.log.toString())
            h.scheduler.tick()
            assertEquals(
                listOf(
                    "state:RUNNING",
                    "console:hello!",
                    "callback:1",
                    "callback:2",
                    "state:STOPPED",
                ),
                host.log.toList(),
            )
            assertEquals(setOf(Thread.currentThread()), host.threads.toSet())
        }
    }

    @Test
    fun `カーネルのメッセージもLFをCR LFにして配る`() = timeout(limit) {
        Harness().use { h ->
            val host = RecordingHost()
            val m = h.machine(host = host)
            assertTrue(m.writeConsole("xa\nb\n".toByteArray(), 1, 4))
            h.scheduler.tick()
            assertEquals("a\r\nb\r\n", synchronized(host.console) { host.console.toString(Charsets.UTF_8) })
        }
    }

    @Test
    fun `TTYの出力とカーネルのメッセージは同じtickでも書いた順に配る`() = timeout(limit) {
        Harness().use { h ->
            val host = RecordingHost()
            val m = h.machine(host = host)
            fun ttyWrite(text: String) {
                val bytes = text.toByteArray()
                m.lock.withLockValue { m.consoleTtyLocked().write(bytes, 0, bytes.size, m.wakeSink) }
            }
            // 起動のログ → init の出力 → init の終了のメッセージ、の順
            assertTrue(m.writeConsole("boot\n".toByteArray()))
            ttyWrite("bye\n")
            assertTrue(m.writeConsole("exit\n".toByteArray()))
            h.scheduler.tick()
            assertEquals("boot\r\nbye\r\nexit\r\n", synchronized(host.console) { host.console.toString(Charsets.UTF_8) })
            // 配った後の出力も、新しい印で次の tick に配る
            ttyWrite("more\n")
            h.scheduler.tick()
            assertEquals("boot\r\nbye\r\nexit\r\nmore\r\n", synchronized(host.console) { host.console.toString(Charsets.UTF_8) })
        }
    }

    @Test
    fun `TTYができる前のカーネルの文言は控えに入り、入りきらない行は丸ごと捨て、TTYができたら先頭に出る`() = timeout(limit) {
        Harness().use { h ->
            val host = RecordingHost()
            val m = h.machine(host = host)
            fun text() = synchronized(host.console) { host.console.toString(Charsets.UTF_8) }
            val line = "a".repeat(Tty.KERNEL_SLACK_BYTES - 12)
            assertTrue(m.writeConsole("$line\n".toByteArray()))
            assertFalse(m.writeConsole("too long line\n".toByteArray()))
            assertEquals(15, m.console.droppedBytes.get())
            assertTrue(m.writeConsole("fits\n".toByteArray()))
            m.lock.withLockValue { m.consoleTtyLocked().write("tty".toByteArray(), 0, 3, m.wakeSink) }
            h.scheduler.tick()
            assertEquals("$line\r\nfits\r\ntty", text())
            // 配った後はまた積める
            assertTrue(m.writeConsole("$line\n".toByteArray()))
        }
    }

    @Test
    fun `受け取らない接続層で画面がなければ、その場で捨て、書き手は次のtickを待たない`() = timeout(limit) {
        Harness().use { h ->
            val delivered = AtomicInteger()
            val m = h.machine(
                host = object : MachineHost {
                    override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

                    override fun receivesConsoleOutput(): Boolean = false

                    override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
                        delivered.incrementAndGet()
                    }
                },
            )
            m.giveFuel()
            val payload = ByteArray(m.config.consoleOutputBytes)
            val written = AtomicReference<Int>()
            val pid = m.spawnTest(
                h.program(hostCallModule()),
                runDriver(configure = { ctx, b ->
                    b.host(ctx) { c, _, _ ->
                        // 1 回で TTY がいっぱいになる量を、tick を挟まずに 5 回書ける
                        var total = 0
                        repeat(5) {
                            val r = c.withKernelLock {
                                m.consoleTtyLocked().write(payload, 0, payload.size, c.wakeSink).also { c.reserveConsoleFlushLocked() }
                            }
                            total += (r as WriteResult.Bytes).count
                            c.flushConsole()
                        }
                        written.set(total)
                        LongArray(0)
                    }
                }),
            )
            eventually { m.stateOf(pid) == ProcessState.EXITED }
            assertEquals(5 * payload.size, written.get())
            m.writeConsoleLine("kibi: nobody reads this")
            h.scheduler.tick()
            assertEquals(0, m.console.pendingBytes)
            assertEquals(0, delivered.get())
        }
    }

    @Test
    fun `接続層の例外は後の通知とほかのマシンに伝わらない`() = timeout(limit) {
        Harness().use { h ->
            val log = CopyOnWriteArrayList<String>()
            val bad = h.machine(host = object : MachineHost {
                override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) {
                    log += "bad-state"
                }

                override fun onConsoleOutput(machine: Machine, bytes: ByteArray): Unit = throw IllegalStateException("接続層のバグ")
            })
            val good = h.machine(host = object : MachineHost {
                override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

                override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
                    log += "good-console"
                }
            })
            bad.writeConsole("x".toByteArray())
            bad.postHostCallback { throw IllegalStateException("接続層のバグ") }
            bad.postHostCallback { log += "bad-callback" }
            good.writeConsole("y".toByteArray())
            h.scheduler.tick()
            assertEquals(listOf("bad-callback", "good-console"), log.toList())
        }
    }

    @Test
    fun `ホスト呼び出しはtickの中でメインスレッドで実行され、結果と例外がプロセスに返る`() = timeout(limit) {
        Harness().use { h ->
            val m = h.machine()
            val ranOn = AtomicReference<Thread>()
            val result = AtomicReference<Any>()
            val pid = m.spawnTest(
                h.program(hostCallModule()),
                runDriver(configure = { ctx, b ->
                    b.host(ctx) { c, _, _ ->
                        val v = c.callOnMainThread { ranOn.set(Thread.currentThread()); 42 }
                        val e = runCatching { c.callOnMainThread<Int> { throw IllegalArgumentException("ワールドで失敗") } }.exceptionOrNull()
                        result.set(listOf(v, e?.javaClass, e?.message))
                        LongArray(0)
                    }
                }),
            )
            h.tickUntil { m.stateOf(pid) == ProcessState.EXITED }
            assertSame(Thread.currentThread(), ranOn.get())
            assertEquals(listOf(42, IllegalArgumentException::class.java, "ワールドで失敗"), result.get())
            assertEquals(0, m.pendingHostCalls)
        }
    }

    @Test
    fun `1 tickに実行するホスト呼び出しは上限まで、残りは出した順に次のtickへ`() = timeout(limit) {
        Harness().use { h ->
            val m = h.machine(maxHostCallsPerTick = 2)
            val order = CopyOnWriteArrayList<Int>()
            val futures = (1..5).map { i -> m.submitHostCall(0) { order += i; i * 10 } }
            assertEquals(5, m.pendingHostCalls)
            h.scheduler.tick()
            assertEquals(listOf(1, 2), order.toList())
            h.scheduler.tick()
            assertEquals(listOf(1, 2, 3, 4), order.toList())
            h.scheduler.tick()
            assertEquals(listOf(1, 2, 3, 4, 5), order.toList())
            assertEquals(listOf(10, 20, 30, 40, 50), futures.map { it.get() })
            // 空になったマシンは次の tick で見ない
            val before = h.scheduler.tickVisitedMachines.get()
            h.scheduler.tick()
            assertEquals(before, h.scheduler.tickVisitedMachines.get())
            // 空になった後にまた出せる
            val again = m.submitHostCall(0) { "again" }
            h.scheduler.tick()
            assertEquals("again", again.get())
        }
    }

    @Test
    fun `マシンを止めると実行していないホスト呼び出しは実行せずに終え、止めている途中は受け付けない`() = timeout(limit) {
        Harness().use { h ->
            val m = h.machine()
            val waiting = m.spawnTest(h.program(spinForever()), runDriver())
            eventually { m.state == MachineState.RUNNING }
            // stop() の割り込みの前のフックは、スレッドが登録されたプロセスにだけ呼ばれる。登録を待ってから止める
            eventually { m.rt(waiting).thread != null }
            var ran = false
            val pending = m.submitHostCall(0) { ran = true }
            // STOPPING の間に出された呼び出し（stop() の中のフックで、同じスレッドから出す）
            val during = AtomicReference<java.util.concurrent.CompletableFuture<Unit>>()
            h.scheduler.hooks.stopBeforeInterrupt = { machine, _ -> during.compareAndSet(null, machine.submitHostCall(0) { ran = true }) }
            m.stop()
            for (f in listOf(pending, during.get())) {
                val e = runCatching { f.get() }.exceptionOrNull()
                assertTrue(e is ExecutionException && e.cause is ProcessKilledException, e.toString())
            }
            h.scheduler.tick()
            assertFalse(ran)
            m.awaitTerminationOrFail()
            assertEquals(ProcessState.KILLED, m.stateOf(waiting))
        }
    }

    @Test
    fun `ホスト呼び出しを待っているプロセスはstopでKILLEDになる`() = timeout(limit) {
        Harness().use { h ->
            val m = h.machine()
            m.giveFuel()
            val pid = m.spawnTest(
                h.program(hostCallModule()),
                runDriver(configure = { ctx, b -> b.host(ctx) { c, _, _ -> c.callOnMainThread { Unit }; LongArray(0) } }),
            )
            eventually { m.stateOf(pid) == ProcessState.WAITING_HOST }
            m.stop()
            m.awaitTerminationOrFail()
            assertEquals(ProcessState.KILLED, m.stateOf(pid))
            assertEquals(0, m.pendingHostCalls)
            eventuallyEquals(h.scheduler.config.maxConcurrentMachines) { h.scheduler.permits.availablePermits() }
        }
    }
}
