package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import pro.ikili.kibicomputers.core.kernel.process.KernelLinkEnv
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.runtime.HostCost
import pro.ikili.kibicomputers.core.runtime.WasmHostFunction
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonType
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentCall
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentHost
import pro.ikili.kibicomputers.core.runtime.component.link.HostFunction
import pro.ikili.kibicomputers.core.runtime.component.link.HostWait
import pro.ikili.kibicomputers.core.runtime.component.link.LinkEnv
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting.call
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * コンポーネントの lift・lower の燃料（#1371）: どの抜け方でも、写した分をちょうど 1 回払う。
 *
 * 例外で抜けると、手持ちの残りは返さず、払う分はそのまま借りにして返す。使った燃料の合計（`fuelConsumedTotal`）は「受け取った手持ち +
 * lift・lower の分」になるので、バイト数だけを変えた 2 回の差で比べる
 */
@Timeout(10, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
class ComponentLiftFuelTest {
    private val limit = Duration.ofSeconds(60)
    private val d = "$"

    private class HostExit : RuntimeException("exit")

    /**
     * `run` の本体が [run]、B の `f`（list を受けるだけ）の本体が [callee]、`echo` の結果を受ける realloc の本体が [realloc] のコンポーネント。
     * main の線形メモリは 0 で埋まっていて、2 MiB の所から後ろは印を置くのに使ってよい
     */
    private fun component(run: String, callee: String = "", realloc: String = "(i32.const 2097152)") = """
        (component
          (import "test:host/x" (instance ${d}h
            (export "take" (func (param "v" (list u8))))
            (export "names" (func (param "v" (list string))))
            (export "echo" (func (param "v" (list u8)) (result (list u8))))
            (export "heavy" (func))))
          (alias export ${d}h "heavy" (func ${d}heavy))
          (component ${d}B
            (import "heavy" (func ${d}heavy))
            (core func ${d}heavy_l (canon lower (func ${d}heavy)))
            (core instance ${d}hi (export "heavy" (func ${d}heavy_l)))
            (core module ${d}m
              (import "h" "heavy" (func ${d}heavy))
              (memory (export "mem") 40)
              (func (export "realloc") (param i32 i32 i32 i32) (result i32) (i32.const 0))
              (func (export "f") (param i32 i32) (local ${d}n i32) $callee))
            (core instance ${d}i (instantiate ${d}m (with "h" (instance ${d}hi))))
            (func (export "f") (param "v" (list u8)) (canon lift (core func ${d}i "f") (memory ${d}i "mem") (realloc (func ${d}i "realloc")))))
          (instance ${d}b (instantiate ${d}B (with "heavy" (func ${d}heavy))))
          (core module ${d}libc (memory (export "mem") 60)
            (func (export "realloc") (param i32 i32 i32 i32) (result i32) $realloc))
          (core instance ${d}lc (instantiate ${d}libc))
          (core func ${d}take_l (canon lower (func ${d}h "take") (memory ${d}lc "mem")))
          (core func ${d}names_l (canon lower (func ${d}h "names") (memory ${d}lc "mem")))
          (core func ${d}echo_l (canon lower (func ${d}h "echo") (memory ${d}lc "mem") (realloc (func ${d}lc "realloc"))))
          (core func ${d}f_l (canon lower (func ${d}b "f") (memory ${d}lc "mem")))
          (core instance ${d}hi (export "take" (func ${d}take_l)) (export "names" (func ${d}names_l)) (export "echo" (func ${d}echo_l)) (export "f" (func ${d}f_l)))
          (core module ${d}main
            (import "lc" "mem" (memory 1))
            (import "h" "take" (func ${d}take (param i32 i32)))
            (import "h" "names" (func ${d}names (param i32 i32)))
            (import "h" "echo" (func ${d}echo (param i32 i32 i32)))
            (import "h" "f" (func ${d}f (param i32 i32)))
            (func (export "run") $run))
          (core instance ${d}m (instantiate ${d}main (with "lc" (instance ${d}lc)) (with "h" (instance ${d}hi))))
          (func (export "run") (canon lift (core func ${d}m "run"))))
    """

    private fun host(wait: HostWait = HostWait.NONE, take: (ComponentCall) -> Unit) = ComponentHost.of(
        LinkTesting.host(
            "test:host/x",
            "take" to HostFunction(LinkTesting.fn(listOf(LIST_U8), null), HostCost.CALL, wait) { call, _ ->
                take(call)
                null
            },
            "names" to HostFunction(LinkTesting.fn(listOf(CanonType.ListOf(CanonType.Str)), null), HostCost.CALL) { _, _ -> null },
            "echo" to HostFunction(LinkTesting.fn(listOf(LIST_U8), LIST_U8), HostCost.CALL) { _, args -> args[0] },
            "heavy" to HostFunction(LinkTesting.fn(emptyList(), null), HostCost.fixed(HEAVY)) { _, _ -> null },
        ),
    )

    /** [text] の `run` を 1 回呼んで終わるまで進め、使った燃料の合計を返す。[expected] は終わり方、[error] は最後の例外の文の一部 */
    private fun consumed(
        text: String,
        expected: ProcessState = ProcessState.CRASHED,
        error: String? = null,
        take: (ProcessContext) -> Unit = {},
    ): Long = timeout(limit) {
        Harness().use { h ->
            val m = h.machine(fuelPerTick = PER_TICK, memoryBytes = 32L shl 20)
            val left = AtomicLong(-1)
            val rt = m.spawnRt(
                Program.component(LinkTesting.load(text, host { take((it.env as KernelLinkEnv).ctx) }, metered = true)),
                TestDriver(ProcessKind.BLOCKING) { ctx ->
                    try {
                        ctx.component.call("run")
                    } catch (_: HostExit) {
                        // `wasi:cli/exit` と同じく、例外で抜けて正常に終わる
                    } finally {
                        left.set(ctx.hostWork.take())
                    }
                    StepResult.Exit(0)
                },
            )
            eventually(30_000, "終わらない") {
                h.scheduler.tick()
                rt.process.state.isTerminal
            }
            assertEquals(expected, rt.process.state, "${rt.lastError}")
            if (error != null) assertTrue(error in "${rt.lastError}", "${rt.lastError}")
            assertEquals(0, left.get(), "払っていない燃料が残った")
            h.scheduler.fuelConsumedTotal
        }
    }

    private fun call(name: String, bytes: Int) = "(call ${d}$name (i32.const 0) (i32.const $bytes))"

    /** [fuel]（バイト数 → 使った燃料）が、増やしたバイト数の分を、ちょうど [copies] 回だけ含む */
    private fun assertPaid(copies: Int, what: String, fuel: (Int) -> Long) =
        assertEquals(copies * (SIZE / 2 / 8L), fuel(SIZE) - fuel(SIZE / 2), what)

    @Test
    fun `ホストの関数がトラップ・exit で抜けても、lift した引数の分を正常なときと同じだけ払う`() {
        val run = { n: Int -> component(call("take", n)) }
        assertPaid(1, "正常") { consumed(run(it), ProcessState.EXITED) }
        assertPaid(1, "トラップ") { consumed(run(it), error = "本体の失敗") { throw IllegalStateException("本体の失敗") } }
        assertPaid(1, "exit") { consumed(run(it), ProcessState.EXITED) { throw HostExit() } }
    }

    @Test
    fun `本体がその場で引いた燃料も、その後にトラップしたら払う`() {
        val text = component(call("take", SIZE))
        val trap = consumed(text) { throw IllegalStateException("本体の失敗") }
        val charged = consumed(text) {
            it.chargeFuel(100_000)
            throw IllegalStateException("本体の失敗")
        }
        // その場で引いた分は、手持ちで足りる分だけ、捨てる手持ちに含まれる
        assertTrue(charged - trap in 100_000 - PER_TICK..100_000, "差: ${charged - trap}")
    }

    @Test
    fun `lift の途中でトラップしても、それまでに読んだ分を払う`() {
        // 2 つ目の文字列が線形メモリの外を指す
        assertPaid(1, "names") {
            consumed(
                component(
                    "(i32.store (i32.const 2097156) (i32.const $it)) (i32.store (i32.const 2097160) (i32.const -16)) " +
                        "(i32.store (i32.const 2097164) (i32.const 16)) (call ${d}names (i32.const 2097152) (i32.const 2))",
                ),
            )
        }
    }

    @Test
    fun `結果を lower する途中の realloc がトラップしても、引数と結果の分を払う`() {
        val run = { n: Int -> "(call ${d}echo (i32.const 0) (i32.const $n) (i32.const 2097152))" }
        assertPaid(2, "正常") { consumed(component(run(it)), ProcessState.EXITED) }
        // 結果の分は、写す前（realloc の前）に数える
        assertPaid(2, "realloc がトラップ") { consumed(component(run(it), realloc = "unreachable")) }
    }

    @Test
    fun `ゲストからゲストへの呼び出しの callee がトラップしても、呼び手の lift と callee への lower の分を払う`() {
        assertPaid(2, "正常") { consumed(component(call("f", it)), ProcessState.EXITED) }
        assertPaid(2, "すぐにトラップ") { consumed(component(call("f", it), callee = "unreachable")) }
        // callee のホストの関数の出口が、外の呼び出しの基本料金まで先に払う
        assertPaid(2, "ホストの関数を呼んでからトラップ") { consumed(component(call("f", it), callee = "(call ${d}heavy) unreachable")) }
    }

    @Test
    fun `callee が借りを燃料切れの処理で返した後にトラップしても、返した分を二度は引かない`() {
        // loop の先頭の確かめで借りを返してから、呼び出しを挟まずに（グローバルが書き直されないまま）落ちる
        val callee = "(call ${d}heavy) (local.set ${d}n (i32.const 2)) " +
            "(loop ${d}l (br_if ${d}l (local.tee ${d}n (i32.sub (local.get ${d}n) (i32.const 1))))) unreachable"
        val used = consumed(component(call("f", SIZE), callee))
        // 返した後の手持ちの残り（1 tick の燃料まで）は、例外で抜けると返さない
        val expected = HEAVY + 2 * (SIZE / 8L)
        assertTrue(used in expected..expected + 2 * PER_TICK, "使った燃料: $used（見込み $expected）")
    }

    @Test
    fun `callee が手持ちを使い切った後にトラップしても、使った分を lift・lower の分に充てない`() {
        // 正の手持ちを入口で読み、loop で使い切って次のスライスを受け取る。呼び出しを挟まないので、グローバルは入口の正の値のまま落ちる
        val loop = { n: Int, end: String ->
            "(local.set ${d}n (i32.const $n)) " +
                "(loop ${d}l (br_if ${d}l (local.tee ${d}n (i32.sub (local.get ${d}n) (i32.const 1))))) $end"
        }
        // 落ちるのが最後のスライスのどこになるかは回数で変わるので、ずらして 3 通り
        for (n in listOf(10_000, 10_600, 11_200)) {
            val returned = consumed(component(call("f", SIZE), loop(n, "")), ProcessState.EXITED)
            val trapped = consumed(component(call("f", SIZE), loop(n, "unreachable")))
            // 落ちる方は戻った後の数命令を動かさない（[FEW]）。多くなるのは、捨てる手持ちの分まで
            assertTrue(trapped in returned - FEW..returned + PER_TICK, "n=$n: 落ちた $trapped、戻った $returned")
        }
    }

    @Test
    fun `本体の中で止められたら、lift の分も払わない`() {
        val used = consumed(component(call("take", SIZE)), ProcessState.KILLED) {
            it.kill(it.pid, KillSignal.TERMINATE)
            throw ProcessKilledException()
        }
        assertTrue(used <= PER_TICK, "使った燃料: $used")
    }

    /** 足した燃料と、包みの出口で払った燃料を数える場所 */
    private class PayingEnv : LinkEnv {
        var pending = 0L
        val paid = ArrayList<Long>()

        override fun addWork(fuel: Long) {
            pending += fuel
        }

        override fun <T> payWork(block: () -> T): T = try {
            block()
        } finally {
            if (pending > 0) paid += pending
            pending = 0
        }

        override fun wrapHost(cost: HostCost, function: WasmHostFunction) =
            WasmHostFunction { caller, args -> payWork { function.call(caller, args) } }
    }

    @Test
    fun `巻き戻しと巻き直しでは、lift を実行するごとにちょうど1回払い、戻るときには払い終えている`() {
        val waits = 3
        var calls = 0
        val p = LinkTesting.load(component(call("take", SIZE)), host(HostWait.UNWIND) { if (calls++ < waits) it.component.requestUnwind() })
        assertTrue(p.waitPoints, "変換していない: ${p.waitPointRejection}")
        val env = PayingEnv()
        LinkTesting.instantiate(p, env).use { c ->
            repeat(waits) {
                c.call("run")
                assertTrue(c.unwound, "巻き戻していない")
                assertEquals(it + 1, env.paid.size)
                assertEquals(0, env.pending)
                c.beginRewind()
            }
            c.call("run")
            assertEquals(waits + 1, calls)
            // 値 1 つ（list）と、バイト数
            assertEquals(List(waits + 1) { 1 + SIZE / 8L }, env.paid)
            assertEquals(0, env.pending)
        }
    }

    private companion object {
        const val PER_TICK = 10_000L

        /** 呼び出しから戻った後に動く、数命令の燃料の上限 */
        const val FEW = 100L

        /** 渡す list のバイト数の大きい方（小さい方は半分）。どちらの燃料も [PER_TICK] より十分に大きい */
        const val SIZE = 1 shl 20

        /** `heavy` の費用（基本料金を除く） */
        const val HEAVY = 2_000_000L

        val LIST_U8 = CanonType.ListOf(CanonType.U8)
    }
}
