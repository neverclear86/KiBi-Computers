package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.runtime.FakeModule
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentHost
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentProgram
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.core.runtime.WasmLinkException
import java.time.Duration
import kotlin.concurrent.withLock
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 使われている間のプログラムが持ち続けるヒープの重さ（`Program.heapWeight`。命令の列と元のバイト列）の、サーバー全体の上限（#1164・#1267）:
 * 最初のインスタンスを作る前に数え、上限を超える子はメモリ不足で `CRASHED` にする。同じプログラムは 1 回だけ数え、
 * プロセスがマシンの表から外れる（刈り取り・close）まで返さない（ゾンビも命令の列を持ち続けるので）。
 * 見積もりはダミーのモジュールで決めた値にし、ヒープ・時間は測らない
 */
class RetainedCodeLimitTest {
    private val limit = Duration.ofSeconds(60)

    private var serial = 0

    /** 重さ（命令の列 ＋ 元のバイト列）が [weight] の、燃料を計測しないダミーのプログラム（呼ぶたびに別のバイト列にする） */
    private fun Harness.heavy(weight: Long, define: FakeModule.Builder.() -> Unit = {}): Program {
        val bytes = "heavy-%04d".format(serial++).toByteArray()
        runtime.define(bytes, FakeModule.builder().apply(define).retainedCodeBytes(weight - bytes.size).build())
        return Program.load(runtime, bytes).also { check(it.heapWeight == weight) }
    }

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
            h.scheduler.hooks.retainedCodeOwnerLimit = Long.MAX_VALUE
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
            assertTrue(a.rt(refused).lastError!!.message!!.contains("サーバー全体の上限"), "${a.rt(refused).lastError}")
            assertEquals("cannot instantiate module (out of memory, program memory limit reached)", a.rt(refused).crashReason)
            assertEquals(2_000L, h.scheduler.retainedCodeBytesNow, "断った子は数えない")
            assertEquals(1L, h.scheduler.retainedCodeRefusalCount)
            assertEquals(2_000L, h.scheduler.takeRetainedCodeMaxBytes())
            // 断った子のゾンビは、数えていない命令の列を生かし続けない（数えたゾンビは、返すまで持つ）
            assertThrows<IllegalStateException> { a.rt(refused).program }
            assertThrows<IllegalStateException> { a.rt(refused).driver }
            assertEquals(1_000L, a.rt(first).program.heapWeight)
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
            assertState(ProcessState.CRASHED, m, h.run(m, h.heavy(20)))
            m.close()
        }
    }

    @Test
    fun `killやstopで終わったプロセスもゾンビの間は数え、刈り取り・closeで返す`() = timeout(limit) {
        Harness().use { h ->
            val m = h.machine()
            fun spin(weight: Long) = h.heavy(weight) {
                fuelMetered().export("run", VOID) { ctx, _ ->
                    while (true) ctx.step(1)
                    @Suppress("UNREACHABLE_CODE")
                    LongArray(0)
                }
            }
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
    fun `同梱のWASMは、命令の列を持っていても重さが0で、勘定が埋まっていても勘定に触らずに動く`() = timeout(limit) {
        Harness().use { h ->
            h.scheduler.hooks.retainedCodeLimit = 1
            val filler = Any()
            assertTrue(h.budget.tryAcquire(filler, 1_000))
            val m = h.machine()
            // 混んでいると、同梱のものも全体インタプリタに落ちて命令の列を持ちうる
            val lua = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")) { "lua.wasm がない" }.use { it.readBytes() }
            h.runtime.define(lua, FakeModule.builder().retainedCodeBytes(500).build())
            val bundled = Program.load(h.runtime, lua)
            assertEquals(500L, bundled.retainedCodeBytes)
            assertEquals(0L, bundled.heapWeight)
            repeat(3) { assertState(ProcessState.EXITED, m, h.run(m, bundled)) }
            assertEquals(1, h.budget.programsNow)
            assertEquals(0L, h.scheduler.retainedCodeRefusalCount)
            // 命令の列がなくても、同梱でないものは元のバイト列の分を数える
            assertState(ProcessState.CRASHED, m, h.run(m, h.program(FakeModule.builder().build())))
            assertEquals(1L, h.scheduler.retainedCodeRefusalCount)
            h.budget.release(filler)
            m.close()
        }
    }

    @Test
    fun `1台あたりの上限を超えるプログラムは、ほかの台が数えていても断り、ほかの台は動かせる`() = timeout(limit) {
        Harness().use { h ->
            h.scheduler.hooks.retainedCodeLimit = 10_000
            h.scheduler.hooks.retainedCodeOwnerLimit = 1_500
            val a = h.machine()
            val b = h.machine()
            val shared = h.heavy(1_000)
            assertState(ProcessState.EXITED, b, h.run(b, shared))
            assertState(ProcessState.EXITED, a, h.run(a, h.heavy(1_000)))
            // a の合計 1,000 に新しい 1,000 は足せない（全体は 10,000 まで空いている）
            val refused = h.run(a, h.heavy(1_000))
            assertState(ProcessState.CRASHED, a, refused)
            assertEquals("cannot instantiate module (out of memory, program memory limit reached)", a.rt(refused).crashReason)
            assertTrue(a.rt(refused).lastError!!.message!!.contains("1 台あたりの上限"), a.rt(refused).lastError.toString())
            assertEquals(1L, h.scheduler.retainedCodeRefusalCount)
            assertEquals(1L, h.budget.ownerRefusalCount)
            assertEquals(2_000L, h.scheduler.retainedCodeBytesNow, "断った分は数えない")
            // b が数えているものでも、a の合計が上限を超えるなら断る（通るかどうかが数える順に左右されないように）
            assertState(ProcessState.CRASHED, a, h.run(a, shared))
            assertEquals(2L, h.budget.ownerRefusalCount)
            assertEquals(2_000L, h.scheduler.retainedCodeBytesNow)
            assertEquals(1_000L, h.budget.bytesOf(a))
            // ほかの台は、a が上限まで使っていても新しいものを動かせる
            val c = h.machine()
            assertState(ProcessState.EXITED, c, h.run(c, h.heavy(1_000)))
            assertEquals(3_000L, h.scheduler.retainedCodeBytesNow)
            a.close()
            assertEquals(0L, h.budget.bytesOf(a))
            b.close()
            c.close()
            assertEquals(0L, h.scheduler.retainedCodeBytesNow)
        }
    }

    @Test
    fun `次の起動で表を空にするとき、ゾンビの分の勘定を返す`() = timeout(limit) {
        Harness().use { h ->
            val m = h.machine()
            assertState(ProcessState.EXITED, m, h.run(m, h.heavy(1_000)))
            assertEquals(1_000L, h.scheduler.retainedCodeBytesNow)
            assertTrue(m.beginBoot())
            assertEquals(0L, h.scheduler.retainedCodeBytesNow, "次の起動で返る")
            assertEquals(0, h.budget.programsNow)
            m.close()
            assertEquals(0L, h.scheduler.retainedCodeBytesNow)
        }
    }

    /** 命令の列を持つコンポーネント（`(drop (i32.const 1))` を [drops] 組。SIMD のローカルでインタプリタに回る） */
    private fun heavyComponent(drops: Int): Program {
        val text = """
            (component
              (core module
                (func (export "s") (result i32) (local v128)
                  ${"(drop (i32.const 1)) ".repeat(drops)}
                  (i32.const 7)))
              (core instance (instantiate 0)))
        """.trimIndent()
        return Program.component(ComponentProgram.load(EndiveRuntime(), WitTool.wat(text), ComponentHost.NONE, metered = true))
    }

    @Test
    fun `コンポーネントのプロセスも命令の列を数え、上限を超えれば断り、刈り取りで返す`() = timeout(limit) {
        Harness().use { h ->
            val first = heavyComponent(1_000)
            val second = heavyComponent(1_001)
            val bytes = first.retainedCodeBytes
            assertTrue(bytes > 0 && second.retainedCodeBytes > bytes, "$bytes ${second.retainedCodeBytes}")
            h.scheduler.hooks.retainedCodeLimit = bytes + 1
            h.scheduler.hooks.retainedCodeOwnerLimit = Long.MAX_VALUE
            val m = h.machine()
            fun runComponent(program: Program): Int {
                val pid = m.spawnTest(program, exitDriver())
                h.awaitTerminal(m, pid)
                return pid
            }
            val ok = runComponent(first)
            assertState(ProcessState.EXITED, m, ok)
            assertEquals(bytes, h.scheduler.retainedCodeBytesNow)
            val refused = runComponent(second)
            assertState(ProcessState.CRASHED, m, refused)
            assertEquals("cannot instantiate module (out of memory, program memory limit reached)", m.rt(refused).crashReason)
            assertEquals(bytes, h.scheduler.retainedCodeBytesNow, "断った子は数えない")
            assertEquals(1L, h.scheduler.retainedCodeRefusalCount)
            assertThrows<IllegalStateException> { m.rt(refused).program }
            m.lock.withLock { m.reapLocked(ok) }
            assertEquals(0L, h.scheduler.retainedCodeBytesNow)
            m.close()
        }
    }
}
