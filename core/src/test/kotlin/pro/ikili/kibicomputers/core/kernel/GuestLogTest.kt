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
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.ModuleStore
import java.io.IOException
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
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
