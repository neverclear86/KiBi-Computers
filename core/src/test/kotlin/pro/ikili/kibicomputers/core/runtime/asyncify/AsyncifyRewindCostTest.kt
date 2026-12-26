package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.WasmAsync
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.fuel.FuelCosts
import pro.ikili.kibicomputers.core.runtime.fuel.TypeComparePlan
import pro.ikili.kibicomputers.core.runtime.fuel.typeCompareFuel
import pro.ikili.kibicomputers.core.runtime.validation.TypeCosts
import pro.ikili.kibicomputers.core.runtime.validation.TypeShape
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.engine.endive.wasm.Parser
import java.io.ByteArrayInputStream

/**
 * 待機点への変換が巻き直しの入口で足す `ref.cast` の比べの燃料（#1155）。関数ごとの定数を、巻き戻しの出口で `kibi.async_rewind_cost` に渡す。
 *
 * 実行で確かめたこと（#1155。手元、Endive 1.2.0）: 別々の rec グループに同じ形の struct の双子 %a・%b（フィールド 10,000）を置き、
 * 宣言の型が `(ref null %a)` のローカル 100 個に %b の値を入れて待つ関数は、巻き直し 1 回が約 2.7 ms（コンパイルあり・インタプリタだけとも）。
 * 同じ %a の値なら約 0.05 ms（コンパイルあり）。比べ（`heapTypeSubtype` → `canonicallyEquivalent`）がローカルごとに cmp 段まで走る。
 * 動かすものは、コンパイルありとインタプリタだけの両方で確かめる
 */
class AsyncifyRewindCostTest {
    private val runtimes = listOf("コンパイルあり" to EndiveRuntime(), "インタプリタだけ" to EndiveRuntime(compile = false))

    private fun wat(text: String): ByteArray = WitTool.wat(text.trimIndent().replace('%', '$'))

    private fun parse(wasm: ByteArray) = Parser.builder().withValidation(false).build().parse { ByteArrayInputStream(wasm) }

    private fun importNames(wasm: ByteArray): List<String> {
        val imports = parse(wasm).importSection()
        return (0 until imports.importCount()).map { "${imports.getImport(it).module()}.${imports.getImport(it).name()}" }
    }

    /**
     * 別々の rec グループに同じ形の型の双子（struct %a・%b はフィールド [n] 個、関数の型 %fa・%fb は引数がそれぞれ `(ref null %a)`・`(ref null %b)`）を置く。
     * `run` は、宣言の型が `(ref null %a)` のローカル [k] 個に %b の値を、`(ref null %fa)` のローカルに型 %fb の関数を入れ、`w.wait` を [times] 回呼ぶ
     * （呼ぶたびにローカルを読む）。結果はローカルの null でない数（[k] + 1）。[abstract] なら、ローカルの型を抽象の `structref`・`funcref` にする。
     * [differ] なら、%b の最初のフィールドだけを i64 にし（形は同じで、構造で等しくなりえない）、ローカルには %a の値と型 %fa の関数を入れる
     */
    private fun twins(n: Int, k: Int, abstract: Boolean = false, differ: Boolean = false): ByteArray {
        val fields = "(field i32) ".repeat(n)
        val bFields = if (differ) "(field i64) " + "(field i32) ".repeat(n - 1) else fields
        val value = if (differ) "%a" else "%b"
        val gType = if (differ) "%fa" else "%fb"
        val st = if (abstract) "structref" else "(ref null %a)"
        val ft = if (abstract) "funcref" else "(ref null %fa)"
        val locals = (0 until k).joinToString(" ") { "(local %v$it $st)" }
        val sets = (0 until k).joinToString(" ") { "(local.set %v$it (struct.new_default $value))" }
        val count = (0 until k).joinToString(" ") { "(local.set %n (i32.add (local.get %n) (i32.eqz (ref.is_null (local.get %v$it)))))" }
        return wat(
            """
            (module
              (rec (type %a (struct $fields)) (type %fa (func (param (ref null %a)))))
              (rec (type %b (struct $bFields)) (type %fb (func (param (ref null %b)))))
              (import "w" "wait" (func %wait (result i32)))
              (elem declare func %g)
              (func %g (type $gType))
              (func (export "run") (param %times i32) (result i32) $locals (local %f $ft) (local %n i32)
                $sets
                (local.set %f (ref.func %g))
                (loop %l
                  (drop (call %wait))
                  (local.set %n (i32.const 0))
                  $count
                  (local.set %n (i32.add (local.get %n) (i32.eqz (ref.is_null (local.get %f)))))
                  (br_if %l (local.tee %times (i32.sub (local.get %times) (i32.const 1)))))
                (local.get %n)))
            """,
        )
    }

    /** [wasm] の型 [types] の比べ 1 回の燃料の和（燃料の挿入と同じ式。#1114。段の数は字句で細かくしたもの。#1160） */
    private fun expectedFuel(wasm: ByteArray, vararg types: Int, times: Int = 1): Long {
        val plan = TypeComparePlan(parse(wasm))
        return types.sumOf { typeCompareFuel(plan.compareSteps(it)) } * times
    }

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

    @Test
    fun `同じ形の別グループの型のローカルを退避する関数は、巻き戻しのたびに比べの燃料の和を知らせ、巻き直した後も最後まで進む`() {
        val k = 8
        val wasm = twins(n = 500, k = k)
        // %a は型 0、%fa は型 1。ローカル k 個の %a と、1 個の %fa
        val perFrame = expectedFuel(wasm, *IntArray(k) { 0 }, 1)
        assertTrue(expectedFuel(wasm, 0) > 0 && expectedFuel(wasm, 1) > 0, "struct・関数の型のどちらも slack を超える")
        val r = Asyncify.transform(wasm, setOf("w.wait"))
        assertEquals(perFrame, r.maxRewindCost)
        assertTrue("${WasmAsync.IMPORT_MODULE}.${WasmAsync.REWIND_COST}" in importNames(r.bytes), "${importNames(r.bytes)}")
        // 決定的（ADR 0082）
        assertArrayEquals(r.bytes, Asyncify.transform(wasm, setOf("w.wait")).bytes)
        for ((name, rt) in runtimes) {
            val (result, unwinds, stack) = runUnwinding(rt, wasm, times = 5)
            assertEquals(k + 1L, result, name)
            assertEquals(5, unwinds, name)
            assertEquals(5, stack.rewindCalls, name)
            assertEquals(unwinds * perFrame, stack.rewindFuel, name)
            assertTrue(stack.values.isEmpty() && stack.refs.isEmpty(), name)
        }
    }

    @Test
    fun `形が同じでも構造で等しくなりえない相手だけなら、字句で細かくした段の数で数え、importを足さない（#1160）`() {
        val wasm = twins(n = 500, k = 4, differ = true)
        // 細かくする前の cmp（形だけで相手を見分ける）では、%a は slack を超えていた
        val cmp = TypeCosts.bounded(TypeShape.of(parse(wasm).typeSection(), strict = false), FuelCosts.TYPE_COMPARE_MAX_STEPS)
        assertTrue(typeCompareFuel(cmp.compareSteps(0)) > 0)
        assertEquals(0L, expectedFuel(wasm, 0))
        val r = Asyncify.transform(wasm, setOf("w.wait"))
        assertEquals(0L, r.maxRewindCost)
        assertFalse(importNames(r.bytes).any { it.endsWith(WasmAsync.REWIND_COST) }, "${importNames(r.bytes)}")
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

    @Test
    fun `燃料の挿入と変換を通した出力にも、比べの燃料のimportが入る`() {
        val wasm = twins(n = 500, k = 2)
        assertTrue("${WasmAsync.IMPORT_MODULE}.${WasmAsync.REWIND_COST}" in importNames(Instrumentation.apply(wasm, setOf("w.wait"))))
    }

    @Test
    fun `比べがslack以下の型と、抽象の型のローカルだけなら、importを足さない`() {
        for (wasm in listOf(twins(n = 2, k = 4), twins(n = 500, k = 4, abstract = true), twins(n = 500, k = 4, differ = true))) {
            val r = Asyncify.transform(wasm, setOf("w.wait"))
            assertEquals(0L, r.maxRewindCost)
            assertFalse(importNames(r.bytes).any { it.endsWith(WasmAsync.REWIND_COST) }, "${importNames(r.bytes)}")
            for ((name, rt) in runtimes) {
                val (result, _, stack) = runUnwinding(rt, wasm, times = 2)
                assertEquals(5L, result, name)
                assertEquals(0, stack.rewindCalls, name)
            }
        }
    }

    @Test
    fun `比べの燃料のimportは予約されていて、プログラムが自分で持つと断る`() {
        val wasm = wat(
            """
            (module
              (import "kibi" "async_rewind_cost" (func (param i64)))
              (import "w" "wait" (func %wait (result i32)))
              (func (export "run") (drop (call %wait))))
            """,
        )
        assertThrows<WasmLoadException> { Asyncify.transform(wasm, setOf("w.wait")) }
        // 変換していないモジュールは、ランタイムが読み込みで断る
        assertThrows<WasmLoadException> { EndiveRuntime(compile = false).load(wasm) }
    }
}
