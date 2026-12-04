package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.runtime.FakeModule
import pro.ikili.kibicomputers.core.runtime.WasmLinkException
import java.time.Duration
import kotlin.concurrent.withLock
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 使われている間のプログラムが持ち続ける命令の列（`Program.retainedCodeBytes`）の、サーバー全体の上限（#1164。ADR 0048 の「追記（#1164）」）:
 * 最初のインスタンスを作る前に数え、上限を超える子はメモリ不足で `CRASHED` にする。同じプログラムは 1 回だけ数え、
 * プロセスがマシンの表から外れる（刈り取り・close）まで返さない（ゾンビも命令の列を持ち続けるので）。
 * 見積もりはダミーのモジュールで決めた値にし、ヒープ・時間は測らない
 */
class RetainedCodeLimitTest {
    private val limit = Duration.ofSeconds(60)

    /** 命令の列を [bytes] バイト持つ、燃料を計測しないダミーのプログラム（[Harness.program] は呼ぶたびに別のバイト列にする） */
    private fun Harness.heavy(bytes: Long): Program = program(FakeModule.builder().retainedCodeBytes(bytes).build())

    /** すぐ終わるドライバー（親なしで作るので、終わったプロセスはゾンビとして表に残る） */
    private fun exitDriver() = TestDriver(ProcessKind.BLOCKING) { StepResult.Exit(0) }

    private fun Harness.awaitTerminal(m: Machine, pid: Int) = eventually(30_000, "pid $pid が終わらない") {
        scheduler.tick()
        m.stateOf(pid).isTerminal
    }

    private fun Harness.run(m: Machine, program: Program): Int {
        val pid = m.spawnTest(program, exitDriver(), unmetered = true)
        awaitTerminal(m, pid)
        return pid
    }

    private val Harness.budget get() = scheduler.retainedCode

    @Test
    fun `別々の重いプログラムを多数の台で動かすと、上限を超える子はメモリ不足でCRASHEDになり、合計は上限に収まる`() = timeout(limit) {
        Harness().use { h ->
            h.scheduler.hooks.retainedCodeLimit = 2_500
            val a = h.machine()
            val b = h.machine()
            val first = h.run(a, h.heavy(1_000))
            assertState(ProcessState.EXITED, a, first)
            assertState(ProcessState.EXITED, b, h.run(b, h.heavy(1_000)))
            assertEquals(2_000L, h.scheduler.retainedCodeBytesNow)
            // 3 つめは収まらない。ゾンビ（刈り取っていない終わったプロセス）も命令の列を持ち続けるので、終わっても勘定は空かない
            val refused = h.run(a, h.heavy(1_000))
            assertState(ProcessState.CRASHED, a, refused)
            assertTrue(a.rt(refused).lastError is WasmLinkException, "${a.rt(refused).lastError}")
            assertEquals("cannot instantiate module (out of memory, interpreter code limit reached)", a.rt(refused).crashReason)
            assertEquals(2_000L, h.scheduler.retainedCodeBytesNow, "断った子は数えない")
            assertEquals(1L, h.scheduler.retainedCodeRefusalCount)
            assertEquals(2_000L, h.scheduler.takeRetainedCodeMaxBytes())
            // 刈り取ると返り、次の子は作れる
            a.lock.withLock { a.reapLocked(first) }
            assertEquals(1_000L, h.scheduler.retainedCodeBytesNow)
            assertState(ProcessState.EXITED, a, h.run(a, h.heavy(1_000)))
            assertEquals(2_000L, h.scheduler.retainedCodeBytesNow)
            a.close()
            b.close()
            assertEquals(0L, h.scheduler.retainedCodeBytesNow, "close で表に残ったゾンビの分も返る")
            assertEquals(0, h.budget.programsNow)
        }
    }

    @Test
    fun `同じ重いプログラムを多数の台・プロセスで動かしても、1回分しか数えない`() = timeout(limit) {
        Harness().use { h ->
            h.scheduler.hooks.retainedCodeLimit = 1_500
            val program = h.heavy(1_000)
            val machines = List(4) { h.machine() }
            for (m in machines) repeat(2) { assertState(ProcessState.EXITED, m, h.run(m, program)) }
            assertEquals(1_000L, h.scheduler.retainedCodeBytesNow)
            assertEquals(1, h.budget.programsNow)
            assertEquals(0L, h.scheduler.retainedCodeRefusalCount)
            // 最後の台が表から外すまで返らない
            machines.dropLast(1).forEach { it.close() }
            assertEquals(1_000L, h.scheduler.retainedCodeBytesNow)
            machines.last().close()
            assertEquals(0L, h.scheduler.retainedCodeBytesNow)
        }
    }

    @Test
    fun `勘定が空なら、上限より大きいプログラムも1つは動く`() = timeout(limit) {
        Harness().use { h ->
            h.scheduler.hooks.retainedCodeLimit = 10
            val m = h.machine()
            assertState(ProcessState.EXITED, m, h.run(m, h.heavy(1_000)))
            assertEquals(1_000L, h.scheduler.retainedCodeBytesNow)
            assertState(ProcessState.CRASHED, m, h.run(m, h.heavy(1)))
            m.close()
        }
    }

    @Test
    fun `killやstopで終わったプロセスもゾンビの間は数え、刈り取り・closeで返す`() = timeout(limit) {
        Harness().use { h ->
            val m = h.machine()
            fun spin(bytes: Long) = h.program(
                FakeModule.builder().fuelMetered().retainedCodeBytes(bytes).export("run", VOID) { ctx, _ ->
                    while (true) ctx.step(1)
                    @Suppress("UNREACHABLE_CODE")
                    LongArray(0)
                }.build(),
            )
            val killed = m.spawnTest(spin(700), runDriver())
            val stopped = m.spawnTest(spin(300), runDriver())
            eventually(30_000, "2 つとも数えられない") {
                h.scheduler.tick()
                h.scheduler.retainedCodeBytesNow == 1_000L
            }
            m.lock.withLock { m.killLocked(killed, KillSignal.KILL) }
            h.awaitTerminal(m, killed)
            assertEquals(1_000L, h.scheduler.retainedCodeBytesNow, "ゾンビの間は返さない")
            m.lock.withLock { m.reapLocked(killed) }
            assertEquals(300L, h.scheduler.retainedCodeBytesNow)
            m.stop()
            h.awaitTerminal(m, stopped)
            m.awaitTerminationOrFail()
            assertEquals(300L, h.scheduler.retainedCodeBytesNow, "止めた台のゾンビも命令の列を持つ")
            m.close()
            assertEquals(0L, h.scheduler.retainedCodeBytesNow)
        }
    }

    @Test
    fun `命令の列を持たないプログラムは、勘定が埋まっていても勘定に触らずに動く`() = timeout(limit) {
        Harness().use { h ->
            h.scheduler.hooks.retainedCodeLimit = 1
            val filler = Any()
            assertTrue(h.budget.tryAcquire(filler, 1_000))
            val m = h.machine()
            repeat(3) { assertState(ProcessState.EXITED, m, h.run(m, h.program(FakeModule.builder().build()))) }
            assertEquals(1, h.budget.programsNow)
            assertEquals(0L, h.scheduler.retainedCodeRefusalCount)
            h.budget.release(filler)
            m.close()
        }
    }
}
