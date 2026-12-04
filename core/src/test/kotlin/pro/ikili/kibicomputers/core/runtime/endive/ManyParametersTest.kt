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
 * `call_ref`（誤ってトラップする）と、252・253 の型（モジュールのクラスを作れない）、253 を超える型のオブジェクトの参照の引数（null になる）を
 * 正しく扱えないので、KiBi はコンパイルの前に避ける（`EndiveRuntime.manyParameterFunctions`）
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
    fun `直接の call・末尾呼び出しは、引数が数値だけなら、多くてもコンパイルしたコードで動く`() {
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

    /**
     * 型 `$w`（i32 を [numbers] 個と、[last]（オブジェクトの参照）の引数、i32 の戻り値）の `$g`（0 番。`ref.is_null` を返す）を、[call] で呼ぶ
     * `run`。最後の引数は `struct.new`（null でない値）。[call] は [CALL_INDIRECT]・[CALL_REF]・[DIRECT]・[RETURN_CALL]・[RETURN_CALL_INDIRECT]・[RETURN_CALL_REF]
     */
    private fun objectRefModule(numbers: Int, call: String, last: String = "structref"): ByteArray {
        val args = (0 until numbers).joinToString(" ") { "(i32.const $it)" } + " (struct.new \$" + "S)"
        val target = when (call) {
            DIRECT, RETURN_CALL -> "\$" + "g"
            CALL_REF, RETURN_CALL_REF -> "(ref.func \$" + "g)"
            else -> "(i32.const 0)"
        }
        return WitTool.wat(
            """
            (module
              (type ${'$'}S (struct))
              (type ${'$'}w (func (param ${i32s(numbers).joinToString(" ")} $last) (result i32)))
              (table 1 funcref)
              (elem (i32.const 0) func ${'$'}g)
              (elem declare func ${'$'}g)
              (func ${'$'}g (type ${'$'}w) (ref.is_null (local.get $numbers)))
              (func (export "run") (result i32)
                ${if (call == DIRECT || call == RETURN_CALL) "($call $target $args)" else "($call $args $target)"}))
            """.trimIndent(),
        )
    }

    @Test
    fun `253 スロットを超える型にオブジェクトの参照の引数があれば、どの呼び出しでもモジュール全体をインタプリタで動かす`() {
        // コンパイルしたコードは、引数を long[] で受けるときにオブジェクトの参照を展開せず null を渡す（呼ぶ側だけを回しても、呼ばれる側が壊れる）。
        // インタプリタは struct.new の値を受け取るので ref.is_null は 0（コンパイルした場合は 1 になる）
        val calls = listOf(CALL_INDIRECT, CALL_REF, DIRECT, RETURN_CALL, RETURN_CALL_INDIRECT, RETURN_CALL_REF)
        for (numbers in listOf(253, 300)) {
            for (call in calls) {
                val bytes = objectRefModule(numbers, call)
                assertNull(EndiveRuntime.manyParameterFunctions(Parser.parse(bytes)), "$call $numbers")
                val before = EndiveRuntime.FALLBACK_LOG.count(InterpreterReason.MANY_PARAMETERS)
                val module = EndiveRuntime().load(bytes)
                assertFalse(isCompiled(module), "$call $numbers")
                assertUse(module, setOf(InterpreterReason.MANY_PARAMETERS), wholeModules = 1, functions = 0)
                assertEquals(before + 1, EndiveRuntime.FALLBACK_LOG.count(InterpreterReason.MANY_PARAMETERS))
                assertEquals(0L, run(module), "$call $numbers")
                assertEquals(0L, run(EndiveRuntime(compile = false).load(bytes)), "$call $numbers")
            }
        }
    }

    @Test
    fun `externref の引数でも、253 スロットを超える型ならモジュール全体を避ける`() {
        val bytes = WitTool.wat("(module (type (func (param ${i32s(253).joinToString(" ")} externref))) (func (export \"run\") (result i32) (i32.const 5)))")
        assertNull(EndiveRuntime.manyParameterFunctions(Parser.parse(bytes)))
        val module = EndiveRuntime().load(bytes)
        assertFalse(isCompiled(module))
        assertUse(module, setOf(InterpreterReason.MANY_PARAMETERS), wholeModules = 1, functions = 0)
        assertEquals(5L, run(module))
    }

    @Test
    fun `オブジェクトの参照の引数があっても、253 スロット以下の型はコンパイルしたコードで動く`() {
        // 250 個の i32 と structref は 251 スロット。long[] に詰めない形は、参照をそのまま渡すので正しい
        for (call in listOf(CALL_INDIRECT, CALL_REF, DIRECT)) {
            val bytes = objectRefModule(250, call)
            assertEquals(emptySet<Int>(), EndiveRuntime.manyParameterFunctions(Parser.parse(bytes)), call)
            val module = EndiveRuntime().load(bytes)
            assertTrue(isCompiled(module), call)
            assertNull(module.interpreterUse, call)
            assertEquals(0L, run(module), call)
        }
    }

    @Test
    fun `引数の多い call_indirect を含む関数と大きすぎる関数があれば、両方の理由で数え、引数の多い関数はやり直しの候補にしない`() {
        val params = i32s(254)
        val big = StringBuilder()
        repeat(30_000) { big.append("(local.set 0 (i32.add (local.get 0) (i32.const 100003)))\n") }
        val bytes = module(
            params,
            """
            (func ${'$'}fwd (type ${'$'}w) (call_indirect (type ${'$'}w) ${forward(params)} (i32.const 0)))
            (func (export "big") (result i32) (local i32) $big (local.get 0))
            (func (export "run") (result i32) (call ${'$'}fwd ${args(params)}))
            """,
        )
        // $g が 0、$fwd が 1、big が 2。時計は止めておく（負荷しだいで時間の上限に掛からないように）
        val module = EndiveRuntime(true) { 0L }.load(bytes)
        assertTrue(isCompiled(module))
        assertEquals(setOf(1, 2), interpretedFunctions(module))
        assertUse(module, setOf(InterpreterReason.TOO_LARGE_FUNCTIONS, InterpreterReason.MANY_PARAMETERS), wholeModules = 0, functions = 2)
        val reference = EndiveRuntime(compile = false).load(bytes)
        fun results(m: WasmModule) = m.instantiate(WasmInstanceConfig.EMPTY).use { i -> listOf(i.call("run")[0], i.call("big")[0]) }
        assertEquals(255L, results(module)[0])
        assertEquals(results(reference), results(module))
    }

    /** Endive の FAIL の分岐と同じ形（ASM の例外を原因に持つ） */
    private fun tooLarge(method: String): RuntimeException =
        run.endive.wasm.WasmEngineException("too large", org.objectweb.asm.MethodTooLargeException("Machine", method, "()I", 70_000))

    @Test
    fun `preset の関数は、やり直しで特定した関数にも候補にもならず、preset だけなら理由を持たない`() {
        val calls = ArrayList<Set<Int>>()
        // preset の 1 番が大きすぎるとされても、もう回しているので特定には使わず、候補（大きい順）の次の 4 番を足す。11 番は特定できる
        val result = EndiveRuntime.compileWithFallback(emptySet(), true, 0..20, { listOf(1, 4) }, preset = setOf(1)) { set ->
            calls += set
            when {
                1 !in set -> throw IllegalStateException("preset が入っていない")
                4 !in set -> throw tooLarge("func_1")
                11 !in set -> throw tooLarge("func_11")
                else -> "ok"
            }
        }!!
        assertEquals(listOf(setOf(1), setOf(1, 4), setOf(1, 4, 11)), calls)
        assertEquals(setOf(1, 4, 11), result.interpreted)
        assertEquals(InterpreterReason.TOO_LARGE_FUNCTIONS, result.reason)
        // preset だけなら、やり直しも SIMD もないので理由はない（呼んだ側が MANY_PARAMETERS を足す）
        val only = EndiveRuntime.compileWithFallback(emptySet(), true, 0..20, { emptyList() }, preset = setOf(1, 2)) { "ok" }!!
        assertEquals(setOf(1, 2), only.interpreted)
        assertNull(only.reason)
    }

    private companion object {
        const val CALL_INDIRECT = "call_indirect (type \$w)"
        const val CALL_REF = "call_ref \$w"
        const val DIRECT = "call"
        const val RETURN_CALL = "return_call"
        const val RETURN_CALL_INDIRECT = "return_call_indirect (type \$w)"
        const val RETURN_CALL_REF = "return_call_ref \$w"
    }
}
