package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.InterpreterReason
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmModule
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import run.endive.compiler.InterpreterFallback
import run.endive.compiler.MachineFactoryCompiler
import run.endive.runtime.CompiledModule
import run.endive.runtime.Instance
import run.endive.wasm.Parser

/**
 * 引数の多い関数の型（#1139）。Endive 1.2.0 のコンパイラは、引数のスロットの合計が 253 を超える型の `call_indirect`（`VerifyError`）・
 * `call_ref`（誤ってトラップする）と、252・253 の型（モジュールのクラスを作れない）を正しく扱えないので、KiBi はコンパイルの前に避ける
 * （`EndiveRuntime.manyParameterFunctions`）
 */
class ManyParametersTest {
    /**
     * 関数の型 `$w`（[params] の引数、i32 の戻り値）と、その型の関数 `$g`（0 番。表の 0 番に置く。最初と最後の引数の和を返す）を持つモジュール。
     * [body] は、ほかの関数と export（`$g` の後に並ぶ）。[prefix] はモジュールの先頭に足すもの（tag など）
     */
    private fun module(params: List<String>, body: String, prefix: String = ""): ByteArray {
        fun asI32(j: Int) = when (params[j]) {
            "i64" -> "(i32.wrap_i64 (local.get $j))"
            "f32" -> "(i32.trunc_f32_s (local.get $j))"
            "f64" -> "(i32.trunc_f64_s (local.get $j))"
            else -> "(local.get $j)"
        }
        return WitTool.wat(
            """
            (module
              $prefix
              (type ${'$'}w (func (param ${params.joinToString(" ")}) (result i32)))
              (table 1 funcref)
              (elem (i32.const 0) func ${'$'}g)
              (elem declare func ${'$'}g)
              (func ${'$'}g (type ${'$'}w) (i32.add ${asI32(0)} ${asI32(params.size - 1)}))
              $body)
            """.trimIndent(),
        )
    }

    /** [params] の型の引数（j 番目は j + 1） */
    private fun args(params: List<String>): String = params.withIndex().joinToString(" ") { (j, t) -> "($t.const ${j + 1})" }

    /** 受け取った引数をそのまま渡す（`local.get`） */
    private fun forward(params: List<String>): String = params.indices.joinToString(" ") { "(local.get $it)" }

    /**
     * `$fwd`（1 番。型 `$w`）が [call]（`call_indirect` か `call_ref`）で `$g` を呼び、`run`（2 番）が `$fwd` を直接呼ぶ。
     * 呼ぶ側の関数（`$fwd`）も引数が多いので、コンパイルした `run` → インタプリタの `$fwd` → コンパイルした `$g` と行き来する
     */
    private fun calls(params: List<String>, call: String = CALL_INDIRECT, prefix: String = ""): ByteArray {
        val target = if (call == CALL_REF) "(ref.func ${'$'}g)" else "(i32.const 0)"
        return module(
            params,
            """
            (func ${'$'}fwd (type ${'$'}w) ($call ${forward(params)} $target))
            (func (export "run") (result i32) (call ${'$'}fwd ${args(params)}))
            """,
            prefix,
        )
    }

    private fun i32s(n: Int) = List(n) { "i32" }

    private fun i64s(n: Int) = List(n) { "i64" }

    private fun run(module: WasmModule): Long = module.instantiate(WasmInstanceConfig.EMPTY).use { it.call("run")[0] }

    private fun endiveCompile(bytes: ByteArray): CompiledModule =
        MachineFactoryCompiler.builder(Parser.parse(bytes)).withInterpreterFallback(InterpreterFallback.FAIL).compileModule()

    /** [module] がインタプリタで動くコードを持ち、その理由と数が合う（#931） */
    private fun assertUse(module: WasmModule, reasons: Set<InterpreterReason>, wholeModules: Int, functions: Int) {
        val use = checkNotNull(module.interpreterUse) { "インタプリタで動くコードを持つはず" }
        assertEquals(reasons, use.reasons)
        assertEquals(wholeModules, use.wholeModules)
        assertEquals(functions, use.functions)
    }

    @Test
    fun `Endive 1_2_0 は、引数の多い型の call_indirect・call_ref と、252・253 スロットの型を正しく扱えない`() {
        // KiBi の避け方の前提を固定する。Endive が直ってこのテストが落ちたら、manyParameterFunctions を外す（か閾値を直す）
        for (params in listOf(i32s(254), i64s(127), i32s(1000))) {
            val failure = runCatching { endiveCompile(calls(params)) }.exceptionOrNull()
            assertTrue(generateSequence(failure) { it.cause }.any { it is VerifyError }, "${params.size} 個の ${params[0]}: $failure")
        }
        // call_ref はコンパイルに通るが、動かすと誤って失敗する（インタプリタなら 255 を返す。KiBi の設定では型の照合のトラップ、
        // 素の Instance では「call stack exhausted」になった）
        val callRef = runCatching { Instance.builder(endiveCompile(calls(i32s(254), CALL_REF))).build().export("run").apply()[0] }
        assertTrue(callRef.isFailure, "$callRef")
        // 252・253 スロットの型は、使わなくても、あるだけでコンパイルできない
        for (params in listOf(i32s(252), i32s(253), i64s(126), i64s(126) + "i32")) {
            val bytes = WitTool.wat("(module (type (func (param ${params.joinToString(" ")}))) (func (export \"run\") (result i32) (i32.const 5)))")
            val failure = runCatching { endiveCompile(bytes) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException, "${params.size} 個: $failure")
        }
        // 251 スロットの型は、call_indirect・call_ref でもそのままコンパイルでき、正しく動く
        for (call in listOf(CALL_INDIRECT, CALL_REF)) {
            for (params in listOf(i32s(251), i64s(125) + "i32")) {
                assertEquals(1L + params.size, Instance.builder(endiveCompile(calls(params, call))).build().export("run").apply()[0])
            }
        }
    }

    @Test
    fun `引数のスロットは i64・f64 を 2 つ、ほかを 1 つと数える`() {
        fun find(bytes: ByteArray) = EndiveRuntime.manyParameterFunctions(Parser.parse(bytes))
        for (call in listOf(CALL_INDIRECT, CALL_REF)) {
            assertEquals(emptySet<Int>(), find(calls(i32s(251), call)))
            assertEquals(null, find(calls(i32s(252), call)))
            assertEquals(null, find(calls(i32s(253), call)))
            assertEquals(setOf(1), find(calls(i32s(254), call)))
            assertEquals(emptySet<Int>(), find(calls(i64s(125) + "i32", call)))
            assertEquals(null, find(calls(i64s(126), call)))
            assertEquals(null, find(calls(List(126) { "f64" } + "f32", call)))
            assertEquals(setOf(1), find(calls(i64s(127), call)))
            assertEquals(setOf(1), find(calls(List(127) { "f64" }, call)))
            assertEquals(setOf(1), find(calls(i32s(127) + List(64) { "f64" }, call)))
        }
    }

    @Test
    fun `引数の多い call_indirect・call_ref を含む関数だけをインタプリタで動かし、結果はインタプリタと同じ`() {
        for (call in listOf(CALL_INDIRECT, CALL_REF)) {
            for (params in listOf(i32s(254), i64s(127), i32s(1000))) {
                val bytes = calls(params, call)
                val before = EndiveRuntime.FALLBACK_LOG.count(InterpreterReason.MANY_PARAMETERS)
                val module = EndiveRuntime().load(bytes)
                assertTrue(isCompiled(module))
                // 呼ばれる側（$g）と、引数の多い関数を直接呼ぶ側（run）はコンパイルしたまま
                assertEquals(setOf(1), interpretedFunctions(module))
                assertUse(module, setOf(InterpreterReason.MANY_PARAMETERS), wholeModules = 0, functions = 1)
                assertEquals(before + 1, EndiveRuntime.FALLBACK_LOG.count(InterpreterReason.MANY_PARAMETERS))
                assertEquals(1L + params.size, run(module), "$call ${params.size}")
                assertEquals(run(EndiveRuntime(compile = false).load(bytes)), run(module))
            }
        }
    }

    @Test
    fun `252・253 スロットの型があれば、やり直さずにモジュール全体をインタプリタで動かす`() {
        for (params in listOf(i32s(252), i32s(253), i64s(126))) {
            val before = EndiveRuntime.FALLBACK_LOG.count(InterpreterReason.MANY_PARAMETERS)
            val wholeBefore = EndiveRuntime.FALLBACK_LOG.count(InterpreterReason.WHOLE_MODULE)
            val module = EndiveRuntime().load(calls(params))
            assertFalse(isCompiled(module))
            assertUse(module, setOf(InterpreterReason.MANY_PARAMETERS), wholeModules = 1, functions = 0)
            assertEquals(before + 1, EndiveRuntime.FALLBACK_LOG.count(InterpreterReason.MANY_PARAMETERS))
            // コンパイルに入らない（失敗して諦めた、ではない）
            assertEquals(wholeBefore, EndiveRuntime.FALLBACK_LOG.count(InterpreterReason.WHOLE_MODULE))
            assertEquals(1L + params.size, run(module))
        }
    }

    @Test
    fun `境界の 251 スロットの型は、コンパイルしたコードで動く`() {
        for (call in listOf(CALL_INDIRECT, CALL_REF)) {
            for (params in listOf(i32s(251), i64s(125) + "i32")) {
                val module = EndiveRuntime().load(calls(params, call))
                assertTrue(isCompiled(module))
                assertEquals(emptySet<Int>(), interpretedFunctions(module))
                assertNull(module.interpreterUse)
                assertEquals(1L + params.size, run(module))
            }
        }
    }

    @Test
    fun `燃料の計測コードを挿入しても、使う燃料と結果はインタプリタと同じ`() {
        for (call in listOf(CALL_INDIRECT, CALL_REF)) {
            val injected = FuelInjector.inject(calls(i32s(300), call))
            val module = EndiveRuntime().load(injected.bytes)
            assertTrue(isCompiled(module))
            assertEquals(setOf(1), interpretedFunctions(module).map(injected::originalFunc).toSet())
            fun used(m: WasmModule): Pair<Long, Long> {
                val config = WasmInstanceConfig.builder().fuel(1_000_000_000, null).build()
                return m.instantiate(config).use { i -> i.call("run")[0] to (config.initialFuel - i.fuel) }
            }
            val expected = used(EndiveRuntime(compile = false).load(injected.bytes))
            assertEquals(301L, expected.first)
            assertTrue(expected.second > 0)
            assertEquals(expected, used(module))
        }
    }

    @Test
    fun `直接の call・末尾呼び出しは、引数が多くてもコンパイルしたコードで動く`() {
        val params = i32s(300)
        val bodies = listOf(
            "(call ${'$'}g ${args(params)})",
            "(return_call ${'$'}g ${args(params)})",
            "(return_call_indirect (type ${'$'}w) ${args(params)} (i32.const 0))",
            "(return_call_ref ${'$'}w ${args(params)} (ref.func ${'$'}g))",
        )
        for (body in bodies) {
            val bytes = module(params, "(func (export \"run\") (result i32) $body)")
            assertEquals(emptySet<Int>(), EndiveRuntime.manyParameterFunctions(Parser.parse(bytes)), body.take(20))
            val module = EndiveRuntime().load(bytes)
            assertTrue(isCompiled(module), body.take(20))
            assertEquals(emptySet<Int>(), interpretedFunctions(module), body.take(20))
            assertNull(module.interpreterUse, body.take(20))
            assertEquals(301L, run(module), body.take(20))
        }
    }

    @Test
    fun `SIMDを使う関数もあれば、両方の理由で数える`() {
        val params = i32s(254)
        val bytes = module(
            params,
            """
            (func ${'$'}fwd (type ${'$'}w) (call_indirect (type ${'$'}w) ${forward(params)} (i32.const 0)))
            (func (export "seven") (result i32) (local v128) (i32.const 7))
            (func (export "run") (result i32) (call ${'$'}fwd ${args(params)}))
            """,
        )
        val module = EndiveRuntime().load(bytes)
        assertTrue(isCompiled(module))
        assertEquals(setOf(1, 2), interpretedFunctions(module))
        assertUse(module, setOf(InterpreterReason.SIMD_FUNCTIONS, InterpreterReason.MANY_PARAMETERS), wholeModules = 0, functions = 2)
        assertEquals(255L, run(module))
        assertEquals(7L, module.instantiate(WasmInstanceConfig.EMPTY).use { it.call("seven")[0] })
    }

    @Test
    fun `例外処理を使うモジュールでは、モジュール全体をインタプリタで動かし、その理由を残す`() {
        val bytes = calls(i32s(254), prefix = "(tag ${'$'}t)")
        val before = EndiveRuntime.FALLBACK_LOG.count(InterpreterReason.MANY_PARAMETERS)
        val module = EndiveRuntime().load(bytes)
        assertFalse(isCompiled(module))
        assertUse(module, setOf(InterpreterReason.MANY_PARAMETERS), wholeModules = 1, functions = 0)
        assertEquals(before + 1, EndiveRuntime.FALLBACK_LOG.count(InterpreterReason.MANY_PARAMETERS))
        assertEquals(255L, run(module))
    }

    private companion object {
        const val CALL_INDIRECT = "call_indirect (type \$w)"
        const val CALL_REF = "call_ref \$w"
    }
}
