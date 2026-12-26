package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.InterpreterReason
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmModule
import pro.ikili.kibicomputers.core.runtime.asyncify.Expected
import pro.ikili.kibicomputers.core.runtime.asyncify.RunForm
import pro.ikili.kibicomputers.core.runtime.asyncify.ScriptCommand
import pro.ikili.kibicomputers.core.runtime.asyncify.ScriptValue
import pro.ikili.kibicomputers.core.runtime.asyncify.TransformComparator
import pro.ikili.kibicomputers.core.runtime.asyncify.WasmScript
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool

/**
 * 引数・戻り値の多い関数の型（#1139）。Endive は、引数のスロットの合計（i64・f64 は 2、ほかは 1）が 251 を超える型の引数を、配列に詰めて渡す。
 * 1.2.0 はこの形の `call_indirect`・`call_ref` とオブジェクトの参照の引数を誤り、KiBi はコンパイルを避けていた。1.3.1 で直ったので避けるのをやめ、
 * 境目の前後と、どの呼び方でも、全部の関数をコンパイルして正しい値になることを留める。
 * 戻り値のスロットの合計が 255 を超える型も、1.2.0 ではコンパイルに失敗して全体がインタプリタに落ちていて、1.3.1 で初めてコンパイルされる
 */
class ManyParametersTest {
    private fun wat(source: String): ByteArray = WitTool.wat(source.trimIndent().replace('%', '$'))

    private fun i32s(n: Int) = List(n) { "i32" }

    private fun i64s(n: Int) = List(n) { "i64" }

    /** 配列に詰めるかどうかの境目（251 スロット）の前後と、ずっと多いもの */
    private val shapes: List<List<String>> = listOf(
        i32s(251), i32s(252), i32s(253), i32s(254), i32s(300), i32s(1_000),
        i64s(125) + "i32", i64s(126), i64s(126) + "i32", i64s(127), List(127) { "f64" },
        List(300) { listOf("i32", "i64", "f32", "f64")[it % 4] },
    )

    /** [params] の型の引数（j 番目は j + 1） */
    private fun args(params: List<String>): String = params.withIndex().joinToString(" ") { (j, t) -> "($t.const ${j + 1})" }

    /** 受け取った引数をそのまま渡す（`local.get`） */
    private fun forward(params: List<String>): String = params.indices.joinToString(" ") { "(local.get $it)" }

    /** [call] で `%g`（0 番。表の 0 番にもある）を、引数 [args] で呼ぶ */
    private fun invoke(call: String, args: String): String = when (call) {
        CALL, RETURN_CALL -> "($call %g $args)"
        CALL_REF, RETURN_CALL_REF -> "($call $args (ref.func %g))"
        else -> "($call $args (i32.const 0))"
    }

    /**
     * 型 `%w`（[params] の引数、i32 の戻り値）の関数 3 つ: `%g`（0 番。引数の並びの重みつきの和。1 つでもずれれば変わる）、
     * `%fwd`（1 番。受け取った引数を [call] で `%g` に渡す）、`run`（2 番。`%fwd` を [args] で直接呼ぶ）。[body] はその後に並ぶ
     */
    private fun calls(params: List<String>, call: String, prefix: String = "", run: String = "(call %fwd ${args(params)})", body: String = ""): ByteArray {
        val sum = params.withIndex().joinToString(" ") { (j, t) ->
            val value = when (t) {
                "i64" -> "(i32.wrap_i64 (local.get $j))"
                "f32", "f64" -> "(i32.trunc_${t}_s (local.get $j))"
                else -> "(local.get $j)"
            }
            "(local.set %acc (i32.add (i32.mul (local.get %acc) (i32.const 31)) $value))"
        }
        return wat(
            """
            (module
              $prefix
              (type %w (func (param ${params.joinToString(" ")}) (result i32)))
              (table 1 funcref)
              (elem (i32.const 0) func %g)
              (elem declare func %g)
              (func %g (type %w) (local %acc i32) $sum (local.get %acc))
              (func %fwd (type %w) ${invoke(call, forward(params))})
              (func (export "run") (result i32) $run)
              $body)
            """,
        )
    }

    /** `%g` が [args] を受け取ったときの値 */
    private fun expected(params: List<String>): Int = params.indices.fold(0) { acc, j -> acc * 31 + j + 1 }

    private fun result(module: WasmModule, name: String = "run"): Int = module.instantiate(WasmInstanceConfig.EMPTY).use { it.call(name)[0].toInt() }

    /** [bytes] の全部の関数をコンパイルする */
    private fun compiled(bytes: ByteArray, what: String): WasmModule = EndiveRuntime().load(bytes).also {
        assertTrue(isCompiled(it), what)
        assertNull(it.interpreterUse, what)
    }

    @Test
    fun `引数の数が境目の前後でも、どの呼び方でも、全部コンパイルして正しい値になる`() {
        for (params in shapes) {
            for (call in ALL_CALLS) {
                val what = "$call ${params.size} 個の ${params[0]}"
                val bytes = calls(params, call)
                assertEquals(expected(params), result(compiled(bytes, what)), what)
                assertEquals(expected(params), result(EndiveRuntime(compile = false).load(bytes)), what)
            }
        }
    }

    @Test
    fun `引数の多い型があるだけのモジュールもコンパイルできる`() {
        for (params in shapes) {
            val bytes = wat("(module (type (func (param ${params.joinToString(" ")}))) (func (export \"run\") (result i32) (i32.const 5)))")
            assertEquals(5, result(compiled(bytes, "${params.size}")))
        }
    }

    @Test
    fun `例外処理を使うモジュールでも、全部コンパイルして正しい値になる`() {
        for (params in listOf(i32s(252), i32s(254), i64s(127))) {
            for (call in ALL_CALLS) {
                val run = "(block %h (return (try_table (result i32) (catch_all %h) (call %fwd ${args(params)})))) (i32.const -1)"
                val bytes = calls(params, call, prefix = "(tag %t)", run = run)
                assertEquals(expected(params), result(compiled(bytes, call)), "$call ${params.size}")
            }
        }
    }

    @Test
    fun `燃料の計測コードを挿入しても、使う燃料と結果はインタプリタと同じ`() {
        for (params in listOf(i32s(253), i32s(300))) {
            for (call in ALL_CALLS) {
                val bytes = FuelInjector.inject(calls(params, call)).bytes
                fun used(m: WasmModule): Pair<Int, Long> {
                    val config = WasmInstanceConfig.builder().fuel(1_000_000_000, null).build()
                    return m.instantiate(config).use { i -> i.call("run")[0].toInt() to (config.initialFuel - i.fuel) }
                }
                val reference = used(EndiveRuntime(compile = false).load(bytes))
                assertEquals(expected(params), reference.first)
                assertTrue(reference.second > 0)
                assertEquals(reference, used(compiled(bytes, call)), "$call ${params.size}")
            }
        }
    }

    @Test
    fun `待機点に変換して燃料切れで巻き戻しても、値が変わらない`() {
        for (call in listOf(CALL_INDIRECT, CALL_REF)) {
            val params = i32s(300)
            assertTransformedForms(call, calls(params, call), listOf("run"), expected(params))
        }
    }

    /** [exports] の戻り値が [want] になることを、燃料の計測と待機点への変換の後の形（燃料切れの巻き戻しを含む）で確かめる */
    private fun assertTransformedForms(name: String, bytes: ByteArray, exports: List<String>, want: Int) {
        val value = ScriptValue.Num("i32", want.toLong() and 0xFFFFFFFFL)
        val actions = exports.map { ScriptCommand.Action("call $it", it, emptyList(), Expected.Returns(listOf(value))) }
        val report = TransformComparator(WasmScript(name, listOf(ScriptCommand.Module("module", bytes)) + actions), RunForm.ALL).compare()
        assertEquals(emptyMap<String, String>(), report.failures, name)
        assertTrue(report.stats.fuelUnwinds > 0, "$name ${report.stats}")
        assertEquals(report.stats.modules, report.stats.stage1, "$name ${report.stats}")
        assertEquals(report.stats.compileTried, report.stats.compiled, "$name ${report.stats}")
    }

    @Test
    fun `オブジェクトの参照の引数は、数が多くても null にならずに届く`() {
        // 先頭に externref、i32 を並べ、後ろに structref と i64。%S のフィールドの値で、届いた参照を見分ける
        for (numbers in REFERENCE_SHAPES) {
            for (call in ALL_CALLS) {
                val args = "(extern.convert_any (struct.new %S (i32.const 3))) " + (1..numbers).joinToString(" ") { "(i32.const $it)" } +
                    " (struct.new %S (i32.const 7)) (i64.const 9)"
                val bytes = wat(
                    """
                    (module
                      (type %S (struct (field i32)))
                      (type %w (func (param externref ${i32s(numbers).joinToString(" ")} structref i64) (result i32)))
                      (table 1 funcref)
                      (elem (i32.const 0) func %g)
                      (elem declare func %g)
                      (func %g (type %w)
                        (i32.add
                          (i32.mul (i32.const 1000000) (struct.get %S 0 (ref.cast (ref %S) (any.convert_extern (local.get 0)))))
                          (i32.add
                            (i32.mul (i32.const 10000) (struct.get %S 0 (ref.cast (ref %S) (local.get ${numbers + 1}))))
                            (i32.add (i32.mul (i32.const 10) (local.get $numbers)) (i32.wrap_i64 (local.get ${numbers + 2}))))))
                      (func (export "run") (result i32) ${invoke(call, args)}))
                    """,
                )
                val want = 3_070_000 + 10 * numbers + 9
                assertEquals(want, result(compiled(bytes, "$call $numbers")), "$call $numbers")
                assertEquals(want, result(EndiveRuntime(compile = false).load(bytes)), "$call $numbers")
            }
        }
    }

    /**
     * 引数が exnref・i32 を [numbers] 個・exnref・i64 の `%g` を、[call] で呼ぶ `run`。`%g` は受け取った 2 つの例外を投げ直して、
     * 運んでいる値（3 と 7）で見分ける
     */
    private fun exnParams(numbers: Int, call: String): ByteArray {
        val args = "(call %make (i32.const 3)) " + (1..numbers).joinToString(" ") { "(i32.const $it)" } +
            " (call %make (i32.const 7)) (i64.const 9)"
        return wat(
            """
            (module
              (tag %t (param i32))
              (type %w (func (param exnref ${i32s(numbers).joinToString(" ")} exnref i64) (result i32)))
              (table 1 funcref)
              (elem (i32.const 0) func %g)
              (elem declare func %g)
              (func %g (type %w)
                (i32.add
                  (i32.mul (i32.const 1000000) (call %value (local.get 0)))
                  (i32.add
                    (i32.mul (i32.const 10000) (call %value (local.get ${numbers + 1})))
                    (i32.add (i32.mul (i32.const 10) (local.get $numbers)) (i32.wrap_i64 (local.get ${numbers + 2}))))))
              (func (export "run") (result i32) ${invoke(call, args)})
              (func %make (param i32) (result exnref)
                (block %h (result exnref)
                  (try_table (catch_all_ref %h) (throw %t (local.get 0)))
                  (unreachable)))
              (func %value (param exnref) (result i32)
                (block %h (result i32)
                  (try_table (result i32) (catch %t %h) (throw_ref (local.get 0))))))
            """,
        )
    }

    @Test
    fun `例外の参照の引数は、数が多くても投げ直せる値のまま届く`() {
        for (numbers in REFERENCE_SHAPES) {
            for (call in ALL_CALLS) {
                val bytes = exnParams(numbers, call)
                val want = 3_070_000 + 10 * numbers + 9
                assertEquals(want, result(compiled(bytes, "$call $numbers")), "$call $numbers")
                assertEquals(want, result(EndiveRuntime(compile = false).load(bytes)), "$call $numbers")
            }
        }
        for (call in listOf(CALL, CALL_INDIRECT, CALL_REF)) {
            assertTransformedForms("exnref $call", exnParams(300, call), listOf("run"), 3_070_000 + 10 * 300 + 9)
        }
    }

    /**
     * 戻り値の型が [type] × [n] 個の関数の、返し方と呼び方（[RESULT_CALLS]）ごとに 1 つずつの export。どれも受け取った戻り値を重みつきの和にして返す。
     * [tailCalls] なら、末尾呼び出し（[TAIL_RESULT_CALLS]）の分も足す
     */
    private fun manyResults(type: String, n: Int, tailCalls: Boolean): ByteArray {
        val results = "(result ${List(n) { type }.joinToString(" ")})"
        val values = (1..n).joinToString(" ") { "($type.const $it)" }
        // 積まれた n 個を、上から順に重みつきで 1 つにまとめる。1 つでも抜けるかずれるかすれば値が変わる
        val fold = "($type.const 31) ($type.mul) ($type.add) ".repeat(n - 1) + if (type == "i64") "(i32.wrap_i64)" else ""
        val calls = if (tailCalls) RESULT_CALLS + TAIL_RESULT_CALLS else RESULT_CALLS
        val callers = calls.entries.joinToString("\n") { (name, call) -> "(func (export \"$name\") (result i32) $call $fold)" }
        val tails = if (!tailCalls) {
            ""
        } else {
            """
            (func %tail (type %r) (return_call %end))
            (func %tail_indirect (type %r) (return_call_indirect (type %r) (i32.const 0)))
            (func %tail_ref (type %r) (return_call_ref %r (ref.func %end)))
            """
        }
        return wat(
            """
            (module
              (type %r (func $results))
              (table 1 funcref)
              (elem (i32.const 0) func %end)
              (elem declare func %end)
              (func %end (type %r) $values)
              (func %ret (type %r) $values (return))
              (func %pass (type %r) (call %end))
              $tails
              $callers)
            """,
        )
    }

    /** [manyResults] の戻り値の和 */
    private fun foldedResults(n: Int): Int = (n - 1 downTo 1).fold(n) { acc, j -> j + acc * 31 }

    @Test
    fun `戻り値のスロットが255を超える型も、全部コンパイルして正しい値になる`() {
        val shapes = listOf("i32" to 255, "i32" to 256, "i32" to 257, "i32" to 300, "i32" to 1_000, "i64" to 127, "i64" to 128, "i64" to 129, "i64" to 500)
        for ((type, n) in shapes) {
            val bytes = manyResults(type, n, tailCalls = true)
            for (module in listOf(compiled(bytes, "$type $n"), EndiveRuntime(compile = false).load(bytes))) {
                for (name in RESULT_CALLS.keys + TAIL_RESULT_CALLS.keys) assertEquals(foldedResults(n), result(module, name), "$name $type $n")
            }
        }
        // 待機点への変換は、止まりうる関数への末尾呼び出しに対応していないので、末尾呼び出しのない形で確かめる
        for ((type, n) in listOf("i32" to 300, "i64" to 129)) {
            assertTransformedForms("$type $n", manyResults(type, n, tailCalls = false), RESULT_CALLS.keys.toList(), foldedResults(n))
        }
    }

    @Test
    fun `インタプリタに回す関数との間でも、多い引数を正しく渡す`() {
        for (params in listOf(i32s(252), i32s(254), i64s(127))) {
            for (call in listOf(CALL_INDIRECT, CALL_REF, CALL)) {
                // SIMD を使う関数（3・4 番）はインタプリタで動く。from は多い引数でコンパイルした %fwd を呼び、%back は多い引数をコンパイルした to から受け取る
                val module = EndiveRuntime().load(
                    calls(
                        params, call,
                        body = """
                        (func (export "from") (result i32) (local v128) (call %fwd ${args(params)}))
                        (func %back (type %w) (local v128) ${invoke(call, forward(params))})
                        (func (export "to") (result i32) (call %back ${args(params)}))
                        """,
                    ),
                )
                assertEquals(setOf(3, 4), interpretedFunctions(module))
                assertEquals(setOf(InterpreterReason.SIMD_FUNCTIONS), module.interpreterUse?.reasons)
                for (name in listOf("run", "from", "to")) assertEquals(expected(params), result(module, name), "$name $call ${params.size}")
            }
        }
    }

    private companion object {
        const val CALL = "call"
        const val CALL_INDIRECT = "call_indirect (type %w)"
        const val CALL_REF = "call_ref %w"
        const val RETURN_CALL = "return_call"
        const val RETURN_CALL_INDIRECT = "return_call_indirect (type %w)"
        const val RETURN_CALL_REF = "return_call_ref %w"
        val ALL_CALLS = listOf(CALL, CALL_INDIRECT, CALL_REF, RETURN_CALL, RETURN_CALL_INDIRECT, RETURN_CALL_REF)

        /** 参照の引数のテストの、i32 の引数の数。参照と i64 を足したスロットの合計が、配列に詰める境目の前後になる */
        val REFERENCE_SHAPES = listOf(247, 248, 249, 250, 251, 300)

        /** 戻り値の多い関数の、返し方・呼び方（export の名前 → 戻り値をスタックに積む命令） */
        val RESULT_CALLS = mapOf(
            "end" to "(call %end)",
            "return" to "(call %ret)",
            "pass" to "(call %pass)",
            "call_indirect" to "(call_indirect (type %r) (i32.const 0))",
            "call_ref" to "(call_ref %r (ref.func %end))",
        )

        /** [RESULT_CALLS] の、末尾呼び出しで戻り値を返すもの */
        val TAIL_RESULT_CALLS = mapOf(
            "return_call" to "(call %tail)",
            "return_call_indirect" to "(call %tail_indirect)",
            "return_call_ref" to "(call %tail_ref)",
        )
    }
}
