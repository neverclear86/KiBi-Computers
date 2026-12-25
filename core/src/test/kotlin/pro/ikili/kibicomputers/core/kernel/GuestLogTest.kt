package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.ProcessDriverFactory
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.log.GuestLogLimiter
import pro.ikili.kibicomputers.core.log.LogRecorder
import pro.ikili.kibicomputers.core.machine.MachineErrorListener
import pro.ikili.kibicomputers.core.machine.MachineManager
import pro.ikili.kibicomputers.core.machine.MachineReleaseReason
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.ModuleStore
import java.io.IOException
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** ゲストの操作がきっかけのログが、マシンを通しても上限で止まる（#1198、ADR 1198） */
class GuestLogTest {
    private val limit = Duration.ofSeconds(60)

    @Test
    fun `保存できないプロセスがいくつあっても、何度保存しても1行で、カーネルロックの外で出し、残りは要約に数える`() = timeout(limit) {
        lateinit var machine: Machine
        val underLock = AtomicInteger()
        LogRecorder.capture("kibicomputers.guest") { if (machine.lock.isHeldByCurrentThread) underLock.incrementAndGet() }.use { log ->
            Harness().use { h ->
                val m = h.machine()
                machine = m
                val gate = Gate(m)
                // 中身を取る前に保存できないと分かるもの 5 個と、取ろうとして取れないもの 1 個
                val pids = List(6) { i ->
                    val driver = gated(gate, kind = ProcessKind.WAIT_POINT)
                    if (i < 5) driver.blocker = "start 関数がある" else driver.abiPayload = null
                    m.spawnTest(h.program(emptyModule()), driver)
                }
                h.tickUntilTrue { pids.all { m.stateOf(it) == ProcessState.WAITING_EVENT } }
                repeat(20) { assertEquals(pids, m.captureCopy(CapturePolicy.KILL_TRANSIENT)!!.killedPids.sorted()) }
                val line = log.messages().single()
                assertTrue(line.startsWith("マシン ${m.id} のプロセス 6 個は保存できない"), line)
                assertTrue(line.contains("pid ${pids[0]}（start 関数がある）"), line)
                assertTrue(line.contains("ほか 2 個"), line)
                repeat(GuestLogLimiter.WINDOW_TICKS.toInt() + 1) { h.scheduler.tick() }
                val lines = log.messages()
                assertEquals(2, lines.size, "$lines")
                assertTrue(lines[1].contains("${GuestLogLimiter.Kind.UNSAVEABLE_PROCESS.label} 19 回"), lines[1])
                assertEquals(0, underLock.get(), "カーネルロックの中でログを出した")
                gate.open()
                m.stop()
            }
        }
    }

    @Test
    fun `状態の取り出しの例外は、同じ台が保存できないプロセスの行を出した後でも出る`() = timeout(limit) {
        LogRecorder.capture("kibicomputers.guest").use { log ->
            Harness().use { h ->
                val m = h.machine()
                val gate = Gate(m)
                val drivers = List(2) { gated(gate, kind = ProcessKind.WAIT_POINT) }
                drivers[0].blocker = "start 関数がある"
                val pids = drivers.map { m.spawnTest(h.program(emptyModule()), it) }
                h.tickUntilTrue { pids.all { m.stateOf(it) == ProcessState.WAITING_EVENT } }
                m.captureCopy(CapturePolicy.KILL_TRANSIENT)
                assertEquals(1, log.messages().size, "${log.messages()}")
                drivers[1].abiFailure = IllegalStateException("取り出しが壊れた")
                repeat(3) { assertEquals(pids, m.captureCopy(CapturePolicy.KILL_TRANSIENT)!!.killedPids.sorted()) }
                val line = log.messages().drop(1).single()
                assertTrue(line.contains("pid ${pids[1]} の状態を取り出せない"), line)
                assertTrue(line.contains("java.lang.IllegalStateException: 取り出しが壊れた"), line)
                val thrown = log.records().last().thrown
                assertTrue(thrown.stackTrace.size <= GuestLogLimiter.MAX_STACK_FRAMES, "${thrown.stackTrace.size}")
                gate.open()
                m.stop()
            }
        }
    }

    @Test
    fun `ロックの取り残しが同じ台で繰り返しても1行で、残りは要約に数える`() = timeout(limit) {
        LogRecorder.capture("kibicomputers.guest").use { log ->
            Harness().use { h ->
                val m = h.machine(fuelPerTick = 1_000_000)
                // 許可の中のロックだけの取り残しはマシンを止めないので、同じ台で繰り返せる
                repeat(3) {
                    val leaker = TestDriver(ProcessKind.WAIT_POINT) { _ ->
                        innerLock(h.scheduler.permits).lock()
                        StepResult.Exit(0)
                    }
                    val pid = m.spawnTest(h.program(emptyModule()), leaker)
                    h.tickUntilTrue("プロセスが終わらない") { m.stateOf(pid).isTerminal }
                    innerLock(h.scheduler.permits).awaitAcquirable("中のロックが放されていない")
                }
                // ログは step のスレッドがロックを放した後に出すので、数がそろうまで要約を出しながら待つ
                val omitted = Regex("省いた記録が (\\d+) 回")
                fun counted() = log.messages().sumOf { line -> omitted.find(line)?.let { it.groupValues[1].toInt() } ?: 0 }
                eventually(10_000, "2 回が要約に数えられない: ${log.messages()}") {
                    h.scheduler.guestLogs.flushPending()
                    counted() == 2
                }
                val detail = log.messages().single { omitted.find(it) == null }
                assertTrue(detail.startsWith("マシン ${m.id} のプロセス "), detail)
                assertTrue(detail.contains("カーネルのロックか待ち手を残していた"), detail)
            }
        }
    }

    @Test
    fun `接続層がコンソールの通知で毎回違う例外を投げても、WARNINGは1台で1行で、MachineErrorListenerには渡さない`() = timeout(limit) {
        val errors = AtomicInteger()
        LogRecorder.capture("kibicomputers.machine").use { log ->
            Harness().use { h ->
                val manager = MachineManager<String>(h.scheduler, MachineErrorListener { _, _ -> errors.incrementAndGet() })
                val calls = AtomicInteger()
                val host = object : MachineHost {
                    override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

                    override fun onConsoleOutput(machine: Machine, bytes: ByteArray): Unit =
                        throw IllegalStateException("出力 ${calls.incrementAndGet()}")
                }
                val m = manager.attach("a", host, MachineConfig.DEFAULT)
                repeat(20) {
                    m.writeConsole("x\n".toByteArray())
                    h.scheduler.tick()
                }
                assertEquals(20, calls.get())
                val warnings = log.records().filter { it.level.intValue() >= Level.WARNING.intValue() }
                assertEquals(1, warnings.size, "${warnings.map { it.message }}")
                assertTrue(warnings.single().message.contains("コンソール出力の通知が例外を投げた"), warnings.single().message)
                assertEquals(0, errors.get())
                manager.release("a", MachineReleaseReason.REMOVED)
            }
        }
    }

    @Test
    fun `置き場に書けない実行ファイルを何度execしても1行で、execは失敗せず、スケジューラを閉じると残りの件数が出る`() = timeout(limit) {
        val full = object : ModuleStore {
            override fun put(sha256: ByteArray, bytes: ByteArray): Boolean = throw IOException("ディスクに空きがない")

            override fun contains(sha256: ByteArray): Boolean = false

            override fun get(sha256: ByteArray): ByteArray? = null
        }
        LogRecorder.capture("kibicomputers.guest").use { log ->
            Harness(moduleStore = full).use { h ->
                val m = h.machine()
                val bytes = "guest-log-module".toByteArray()
                h.runtime.define(bytes, emptyModule())
                m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
                val f = m.vfs.open(VfsPath.parse("/a"), OpenOptions(read = true, write = true, create = true, truncate = true))
                m.vfs.write(f, bytes, 0, bytes.size)
                val drivers = ProcessDriverFactory { TestDriver(ProcessKind.BLOCKING) { StepResult.Exit(0) } }
                repeat(10) {
                    val pid = m.exec("/a", drivers, SpawnOptions(allowUnmetered = true))
                    assertTrue(pid > 0)
                }
                val line = log.messages().single()
                assertTrue(line.contains("置き場に書けない"), line)
                assertTrue(line.contains("ディスクに空きがない"), line)
                assertFalse(line.contains('\n'), line)
            }
            val lines = log.messages()
            assertEquals(2, lines.size, "$lines")
            assertTrue(lines[1].contains("${GuestLogLimiter.Kind.MODULE_STORE.label} 9 回"), lines[1])
        }
    }
}
