package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.endive.interpretedFunctions
import pro.ikili.kibicomputers.core.runtime.endive.isCompiled
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool

/**
 * 間接呼び出しを止まりうるとみなす型の照合（#937・#1305）。Endive の `call_indirect` は、同じインスタンスの関数なら構造で等しい型を、
 * ほかのインスタンスの関数なら構造の部分型（参照の位置は同じ階層）を受け付ける。宣言した部分型（`sub` の親）は読み込みで断る（#1272）
 */
class AsyncifySubtypeTest {
    /**
     * 変換した [wasm] を、本番の既定のランタイムコンパイラ（`call_indirect` は `Compiler.compileCallIndirect` の照合）と、
     * インタプリタ（`call_indirect` は別の実装）の両方で動かし（[runWithWait]）、どちらも [expected] になること
     */
    private fun assertRunsOnBoth(wasm: ByteArray, expected: Long) {
        for (debug in AsyncifyDebug.entries) {
            assertEquals(expected, runWithWait(wasm, debug, compile = true), "$debug コンパイルあり")
            assertEquals(expected, runWithWait(wasm, debug, compile = false), "$debug インタプリタだけ")
        }
    }

    /**
     * `w.wait`（`() -> i32`。1 回目は巻き戻し、巻き直しと 2 回目からは 41 を返す）を付けて、変換した `run` を呼び、巻き直して結果を返す。
     * 変換の出力は `wasm-tools validate` に通ること。[compile] なら、どの関数もインタプリタに回っていない（全部コンパイルした）ことも確かめる
     */
    private fun runWithWait(wasm: ByteArray, debug: AsyncifyDebug, compile: Boolean): Long {
        val bytes = Asyncify.transform(wasm, setOf("w.wait"), debug = debug).bytes
        assertNull(WitTool.validate(bytes))
        val module = (if (compile) EndiveRuntime() else EndiveRuntime(compile = false)).load(bytes)
        if (compile) {
            assertTrue(isCompiled(module), "コンパイルできずにインタプリタに回った")
            assertEquals(emptySet<Int>(), interpretedFunctions(module))
        }
        val stack = SaveStack(acceptRefs = false)
        var unwound = false
        val config = WasmInstanceConfig.builder()
            .waitImport(stack, unwind = { !unwound.also { unwound = true } }) { 41 }
            .asyncStack(stack)
            .build()
        return module.instantiate(config).use { instance ->
            instance.callRewinding("run")[0].also { assertTrue(unwound && stack.isEmpty) }
        }
    }

    private fun exports(wasm: ByteArray, waits: Set<String>, external: Set<Asyncify.Signature> = emptySet()): Set<String> =
        Asyncify.prepare(wasm).analyze(waits, external).suspendableExports

    /**
     * `${'$'}t2` は `${'$'}t` と同じ形の別の番号の型。Endive は構造で比べるので、`call_indirect (type ${'$'}t2)` も `${'$'}f` を呼ぶ。`run` は呼ぶ前にグローバルを
     * 増やすので、`run` を書き換えないと、巻き直しでもう 1 回増やして結果がずれる
     */
    @Test
    fun `構造で等しい別の番号の型のcall_indirectも、止まりうるとみなして巻き戻せる`() {
        val wasm = WitTool.wat(
            """
            (module
              (rec (type ${'$'}t (func (param funcref) (result i32))) (type (func)))
              (rec (type ${'$'}t2 (func (param funcref) (result i32))) (type (func)))
              (import "w" "wait" (func ${'$'}wait (result i32)))
              (global ${'$'}g (mut i32) (i32.const 0))
              (table 1 funcref)
              (elem (i32.const 0) ${'$'}f)
              (func ${'$'}f (type ${'$'}t)
                (i32.add (call ${'$'}wait) (i32.const 1)))
              (func (export "run") (result i32)
                (global.set ${'$'}g (i32.add (global.get ${'$'}g) (i32.const 100)))
                (i32.add
                  (call_indirect (type ${'$'}t2) (ref.null func) (i32.const 0))
                  (global.get ${'$'}g))))
            """.trimIndent(),
        )
        assertEquals(setOf("run"), exports(wasm, setOf("w.wait")))
        assertRunsOnBoth(wasm, 142L)
    }

    @Test
    fun `止まりうる関数の型のreturn_call_indirectは、止まりうる関数への末尾呼び出しとして断る`() {
        val wasm = WitTool.wat(
            """
            (module
              (import "w" "wait" (func ${'$'}wait (result i32)))
              (table 1 funcref)
              (elem (i32.const 0) ${'$'}f)
              (func ${'$'}f (result i32) (call ${'$'}wait))
              (func (export "run") (result i32) (return_call_indirect (result i32) (i32.const 0))))
            """.trimIndent(),
        )
        val message = assertThrows<AsyncifyUnsupported> { Asyncify.transform(wasm, setOf("w.wait")) }.message.orEmpty()
        assertTrue("止まりうる関数への末尾呼び出し" in message && "RETURN_CALL_INDIRECT" in message, message)
    }

    /**
     * 並びが違えば、止まりうる関数の型と同じ数の参照を持っていても止まりうるとみなさない
     * （funcref と externref の入れ替え。出力も変わらない）
     */
    @Test
    fun `並びの違う型のcall_indirectは止まりうるとみなさない`() {
        val wasm = WitTool.wat(
            """
            (module
              (type ${'$'}a (func (param funcref externref) (result i32)))
              (type ${'$'}b (func (param externref funcref) (result i32)))
              (import "w" "wait" (func ${'$'}wait (result i32)))
              (table 1 funcref)
              (elem (i32.const 0) ${'$'}f)
              (func ${'$'}f (type ${'$'}a) (call ${'$'}wait))
              (func (export "run") (result i32)
                (call_indirect (type ${'$'}b) (ref.null extern) (ref.null func) (i32.const 0))))
            """.trimIndent(),
        )
        assertEquals(emptySet<String>(), exports(wasm, setOf("w.wait")))
        val r = Asyncify.transform(wasm, setOf("w.wait"))
        assertEquals(1, r.instrumented)
    }

    /** 外の型の照合を引く、`export "t"` の表への `call_indirect` を 1 つだけ持つモジュール。[args] は呼ぶ前に積む値 */
    private fun callerModule(params: String, results: String, args: String): ByteArray = WitTool.wat(
        """
        (module
          (type (func $params $results))
          (table (export "t") 1 funcref)
          (func (export "run") $results
            $args
            (call_indirect (type 0) (i32.const 0))))
        """.trimIndent(),
    )

    private fun sigs(params: List<Int>, results: List<Int>) = setOf(Asyncify.Signature(params, results))

    /**
     * 外の型（ほかのモジュールの止まりうる関数の型。#757）は、構造で合いうるなら当てる。参照の位置は同じ階層（func・extern・exn）なら合う
     */
    @Test
    fun `外の型は、参照の階層が同じなら構造で合いうるとみなす`() {
        // 階層ごとの、上位の型と null だけの型の番号
        val hierarchies = mapOf("func" to listOf(0x70, 0x73), "extern" to listOf(0x6F, 0x72), "exn" to listOf(0x69, 0x74))
        for ((heap, own) in hierarchies) {
            for (type in listOf(heap, "no$heap")) {
                val wasm = callerModule("(param (ref null $type))", "(result i32)", "(ref.null $type)")
                for (ref in hierarchies.values.flatten()) {
                    val expected = if (ref in own) setOf("run") else emptySet()
                    assertEquals(expected, exports(wasm, emptySet(), sigs(listOf(ref), listOf(0x7F))), "$type $ref")
                }
                // 数値の位置には合わない
                assertEquals(emptySet<String>(), exports(wasm, emptySet(), sigs(listOf(0x7F), listOf(0x7F))), type)
            }
        }
        val numeric = callerModule("(param i32)", "(result i32)", "(i32.const 1)")
        assertEquals(emptySet<String>(), exports(numeric, emptySet(), sigs(listOf(0x70), listOf(0x7F))))
    }

    /** 結果の位置も、引数と同じように階層で照合する（引数だけを見ていない）。exn の階層（exn・noexn）も同じ */
    @Test
    fun `外の型は、結果と exn の階層も階層で照合する`() {
        fun result(type: String) = WitTool.wat(
            """
            (module
              (type (func (result $type)))
              (table (export "t") 1 funcref)
              (func (export "run") (result $type)
                (call_indirect (type 0) (i32.const 0))))
            """.trimIndent(),
        )
        fun matches(wasm: ByteArray, r: Int) = exports(wasm, emptySet(), sigs(emptyList(), listOf(r)))
        // exn の階層は exn・noexn の 2 つで、ほかの階層には合わない
        val exnResult = result("exnref")
        for (r in listOf(0x69, 0x74)) assertEquals(setOf("run"), matches(exnResult, r), "exn $r")
        for (r in listOf(0x70, 0x6F, 0x7F)) assertEquals(emptySet<String>(), matches(exnResult, r), "exn $r")
        // extern・func の階層（noextern・nofunc を含む）
        for (r in listOf(0x6F, 0x72)) assertEquals(setOf("run"), matches(result("externref"), r), "extern $r")
        for (r in listOf(0x70, 0x73)) assertEquals(setOf("run"), matches(result("funcref"), r), "func $r")
        // 引数の位置の exn の階層
        val exnParam = callerModule("(param exnref)", "(result i32)", "(ref.null exn)")
        assertEquals(setOf("run"), exports(exnParam, emptySet(), sigs(listOf(0x74), listOf(0x7F))))
        assertEquals(emptySet<String>(), exports(exnParam, emptySet(), sigs(listOf(0x70), listOf(0x7F))))
    }

    /** 外の型と引数・結果の数が違えば、追える型でも合わない */
    @Test
    fun `外の型は、引数や結果の数や数値の位置が違えば合わない`() {
        val wasm = callerModule("(param funcref)", "(result i32)", "(ref.null func)")
        assertEquals(setOf("run"), exports(wasm, emptySet(), sigs(listOf(0x70), listOf(0x7F))))
        assertEquals(emptySet<String>(), exports(wasm, emptySet(), sigs(listOf(0x70, 0x70), listOf(0x7F))))
        assertEquals(emptySet<String>(), exports(wasm, emptySet(), sigs(emptyList(), listOf(0x7F))))
        assertEquals(emptySet<String>(), exports(wasm, emptySet(), sigs(listOf(0x70), emptyList())))
        assertEquals(emptySet<String>(), exports(wasm, emptySet(), sigs(listOf(0x70), listOf(0x7F, 0x7F))))
        assertEquals(emptySet<String>(), exports(wasm, emptySet(), sigs(listOf(0x70), listOf(0x7E))))
    }
}
