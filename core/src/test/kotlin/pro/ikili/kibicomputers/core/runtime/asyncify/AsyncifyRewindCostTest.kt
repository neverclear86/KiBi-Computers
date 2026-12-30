package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.fuel.FuelCosts
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool

/** 巻き戻したフレームが知らせる、次の巻き直しで止まった待ち点まで通る燃料（`async_push_site`。#1279） */
class AsyncifyRewindCostTest {
    private val runtimes = listOf("コンパイルあり" to EndiveRuntime(), "インタプリタだけ" to EndiveRuntime(compile = false))

    private fun wat(text: String): ByteArray = WitTool.wat(text.trimIndent().replace('%', '$'))

    /** 変換して `run` を動かし、`w.wait` のたびに巻き戻す。(結果, 巻き戻した回数, 退避先) を返す */
    private fun runUnwinding(runtime: EndiveRuntime, wasm: ByteArray, times: Int): Triple<Long, Int, SaveStack> {
        val transformed = Asyncify.transform(wasm, setOf("w.wait")).bytes
        assertNull(WitTool.validate(transformed), "変換の出力が検証に通らない")
        val stack = SaveStack()
        var unwinds = 0
        val config = WasmInstanceConfig.builder()
            .waitImport(stack, unwind = { unwinds++; true }) { 0 }
            .asyncStack(stack)
            .build()
        return runtime.load(transformed).instantiate(config).use { instance ->
            val result = instance.callRewinding("run", times.toLong())
            Triple(result[0], unwinds, stack)
        }
    }

    /** `w.wait` を 1 回だけ待つところで巻き戻して、(待ち点の番号, そのフレームの燃料) を返す。コンパイルありとインタプリタで同じ */
    private fun frameOf(body: String): Pair<Long, Long> {
        val wasm = wat(
            """
            (module
              (import "w" "wait" (func %wait (result i32)))
              (func (export "run") (param %times i32) (result i32)
                $body
                (call %wait)))
            """,
        )
        val frames = runtimes.map { (name, rt) ->
            val (_, unwinds, stack) = runUnwinding(rt, wasm, times = 1)
            assertEquals(1, unwinds, name)
            stack.sites.single()
        }
        assertEquals(frames[0], frames[1])
        return frames[0]
    }

    @Test
    fun `フレームごとに、止まった待ち点の番号と、関数の大きさで決まる単価の燃料を知らせる（#1279）`() {
        // 待ち点 1 つ。手前のラン 1 つは、待ち点の単価に含む
        assertEquals(0L to FuelCosts.ASYNC_SITE, frameOf("(nop)"))
        for ((skipped, price) in listOf(20 to FuelCosts.ASYNC_SITE, 400 to FuelCosts.ASYNC_SITE_HUGE)) {
            val (site, fuel) = frameOf("(block %s (br_if %s (local.get %times)) ${"(drop (call %wait)) ".repeat(skipped)})")
            assertEquals(skipped.toLong(), site)
            assertTrue(fuel >= (skipped + 1) * price, "$fuel")
        }
    }

    @Test
    fun `手前で通るランと構造が待ち点の数より多ければ、その数だけ燃料に数える（#1279）`() {
        /** 飛び越える入れ子の構造の底に待ち点を置き、その後ろで止まる。[run] は段ごとの構造の前の中身 */
        fun nested(levels: Int, run: String) = frameOf(
            "(block %s (br_if %s (local.get %times)) ${"(block $run ".repeat(levels)}(drop (call %wait))${")".repeat(levels)})",
        )
        for ((run, perLevel) in listOf("(nop)" to 2, "" to 1)) {
            val (site, fuel) = nested(10, run)
            val (deeper, deeperFuel) = nested(30, run)
            assertEquals(1L to 1L, site to deeper, "待ち点の数は変わらない")
            assertEquals(20 * perLevel * FuelCosts.ASYNC_SITE / FuelCosts.ASYNC_SITE_UNITS, deeperFuel - fuel, "段ごとのランと構造: '$run'")
        }
    }
}
