package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.runtime.WasmAsyncStack
import pro.ikili.kibicomputers.core.runtime.WasmFunctionType
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmValueType
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool

/**
 * `call_indirect` を、型だけでなく参照が取られうる関数で絞る解析（#338。ADR 0329 の「#338 での改善」）。
 * 型が同じ止まりうる関数があっても、その関数が要素セグメント・`ref.func`・export のどれにも出なければ、間接呼び出しからは呼ばれない
 */
class AsyncifyIndirectTest {
    private fun exports(wasm: ByteArray): Set<String> = Asyncify.prepare(wasm).analyze(setOf("w.wait"), emptySet()).suspendableExports

    /**
     * 止まりうる関数 `$f`（`() -> i32`）と、同じ型の止まらない `$g` を持つモジュール。`run` は `call_indirect (type $v_i)` で表の 0 番を呼ぶ。
     * [refs] は `$f` の参照を取る（かもしれない）ものの宣言。[tables] は表の宣言（`run` は 0 番の表を呼ぶ）
     */
    private fun module(
        refs: String,
        table: String = "(elem (i32.const 0) \$g)",
        call: String = "(call_indirect (type \$v_i) (i32.const 0))",
        tables: String = "(table 2 funcref)",
    ) = WitTool.wat(
        """
        (module
          (type ${'$'}v_i (func (result i32)))
          (import "w" "wait" (func ${'$'}wait (result i32)))
          $tables
          $table
          $refs
          (func ${'$'}f (type ${'$'}v_i) (call ${'$'}wait))
          (func ${'$'}g (type ${'$'}v_i) (i32.const 7))
          (func (export "run") (result i32)
            $call))
        """.trimIndent(),
    )

    /** セクション [id] の中身（なければ `null`） */
    private fun section(wasm: ByteArray, id: Int): ByteArray? {
        var pos = 8
        while (pos < wasm.size) {
            val sid = wasm[pos++].toInt()
            var size = 0
            var shift = 0
            do {
                val b = wasm[pos++].toInt() and 0xFF
                size = size or ((b and 0x7F) shl shift)
                shift += 7
            } while (b and 0x80 != 0)
            if (sid == id) return wasm.copyOfRange(pos, pos + size)
            pos += size
        }
        return null
    }

    /** 要素セクションの最初の要素セグメントの flag（要素セグメントが 1 つだけのモジュールで、その形を確かめる） */
    private fun firstElemFlag(wasm: ByteArray): Int {
        var pos = 8
        while (pos < wasm.size) {
            val id = wasm[pos++].toInt()
            var size = 0
            var shift = 0
            do {
                val b = wasm[pos++].toInt() and 0xFF
                size = size or ((b and 0x7F) shl shift)
                shift += 7
            } while (b and 0x80 != 0)
            // 要素の数（1 バイトの LEB）の次が、最初のセグメントの flag
            if (id == 9) return wasm[pos + 1].toInt()
            pos += size
        }
        throw AssertionError("要素セクションがない")
    }

    @Test
    fun `型が同じでも、参照の取られない止まりうる関数があるだけでは、call_indirectは止まりうるとみなさない`() {
        val wasm = module("")
        assertEquals(IndirectNarrowing.NARROWED, Asyncify.indirectNarrowing(wasm))
        assertEquals(emptySet<String>(), exports(wasm))
        // 変換するのは $f だけ（run は番号の付け替えだけ）
        assertEquals(1, Asyncify.transform(wasm, setOf("w.wait")).instrumented)
        // 前の解析（型だけ）では run も変換していた
        assertEquals(2, Asyncify.transform(wasm, setOf("w.wait"), typeOnlyIndirect = true).instrumented)
        // コンポーネントの全体の不動点に渡す型（Analysis.suspendTypes）は、今までどおり止まりうる関数すべての型（参照の取られない $f も含む）
        val types = Asyncify.prepare(wasm).analyze(setOf("w.wait"), emptySet()).suspendTypes
        assertTrue(Asyncify.Signature(emptyList(), listOf(0x7F)) in types, types.toString())
        // 変換したものを動かすと、表の $g を呼ぶ
        assertEquals(7L, run(Asyncify.transform(wasm, setOf("w.wait")).bytes))
    }

    @Test
    fun `参照が取られうる止まりうる関数は、要素セグメントのどの形・グローバル・exportでも、call_indirectを止まりうるとみなす`() {
        val forms = linkedMapOf(
            "能動の要素（関数の番号の並び）" to "(elem (i32.const 1) \$f)",
            "能動の要素（式）" to "(elem (i32.const 1) funcref (ref.func \$f))",
            "パッシブの要素（関数の番号の並び）" to "(elem func \$f)",
            "パッシブの要素（式）" to "(elem funcref (ref.func \$f))",
            "宣言の要素" to "(elem declare func \$f)",
            "グローバルの初期値" to "(global funcref (ref.func \$f))",
            "export" to "(export \"f\" (func \$f))",
        )
        for ((name, refs) in forms) {
            val wasm = module(refs)
            assertTrue("run" in exports(wasm), name)
            assertEquals(2, Asyncify.transform(wasm, setOf("w.wait")).instrumented, name)
        }
        // テーブルの番号を明示する能動の形（flag 2・6）と、式の宣言の形（flag 7）。`rewriteElements` を集める用途で使う経路
        val moreForms = linkedMapOf(
            2 to "(table \$t1 1 funcref) (elem (table \$t1) (i32.const 0) func \$f)",
            6 to "(table \$t1 1 funcref) (elem (table \$t1) (i32.const 0) funcref (ref.func \$f))",
            7 to "(elem declare funcref (ref.func \$f))",
        )
        for ((flag, refs) in moreForms) {
            // 要素セグメントがこの 1 つだけになるよう、$g を表に入れる要素は付けない（flag を確かめるため）
            val wasm = module(refs, table = "")
            assertEquals(flag, firstElemFlag(wasm), "要素セグメントの形が違う")
            assertTrue("run" in exports(wasm), "flag $flag")
            assertEquals(2, Asyncify.transform(wasm, setOf("w.wait")).instrumented, "flag $flag")
        }
        // 止まりうる import そのものを表に入れたときも
        val direct = module("", table = "(elem (i32.const 0) \$wait)")
        assertEquals(setOf("run"), exports(direct))
    }

    @Test
    fun `末尾の間接呼び出しは、参照の取られない止まりうる関数だけが同じ型なら変換でき、取られていれば断る`() {
        val call = "(return_call_indirect (type \$v_i) (i32.const 0))"
        val narrowed = module("", call = call)
        assertEquals(emptySet<String>(), exports(narrowed))
        // 変換するのは $f だけで、動かすと $g を呼ぶ
        val result = Asyncify.transform(narrowed, setOf("w.wait"))
        assertEquals(1, result.instrumented)
        assertEquals(7L, run(result.bytes))
        // 前の解析（型だけ）は、$f を呼びうるとみなして断る
        assertThrows<AsyncifyUnsupported> { Asyncify.transform(narrowed, setOf("w.wait"), typeOnlyIndirect = true) }
        assertThrows<AsyncifyUnsupported> { Asyncify.transform(module("(elem func \$f)", call = call), setOf("w.wait")) }
    }

    /** 初期値の式を持つテーブルは、式の `ref.func` を追わず、型だけで絞る前の判定に戻る（燃料の挿入は、この形を断る） */
    @Test
    fun `初期値の式を持つテーブルがあれば、型だけで判定する`() {
        val wasm = module("(table 1 funcref (ref.func \$f))")
        // 読めずに戻ったのではなく、初期値の式（0x40）を見つけて戻った
        assertEquals(IndirectNarrowing.TABLE_INIT_EXPR, Asyncify.indirectNarrowing(wasm))
        assertEquals(setOf("run"), exports(wasm))
    }

    /**
     * テーブルのセクションの読み（上限の LEB・長い書き方の要素型）を通る形でも、絞り込みが効く。
     * 読みを誤ると黙って型だけの判定に戻る（変換は正しいまま、絞り込みだけが無効になる）ので、形ごとに確かめる。
     * `bytes` は、テーブルのセクションにあるはずのバイトの並び（wat が思った形で書き出したか）
     */
    @Test
    fun `上限つき・複数のテーブルでも、参照の取られない止まりうる関数で絞る`() {
        val plainElem = "(elem (i32.const 0) \$g)"

        class Form(val tables: String, val elem: String, val bytes: List<Int>)
        val forms = linkedMapOf(
            // clang・wasm-ld がふつうに出す、上限つきの funcref（flag 1、min 2、max 2）
            "上限つきの funcref" to Form("(table 2 2 funcref)", plainElem, listOf(0x70, 0x01, 0x02, 0x02)),
            // 後ろに externref の表（上限が 2 バイトの LEB）が続く
            "複数のテーブル" to Form("(table 2 funcref) (table 1 300 externref)", plainElem, listOf(0x6F, 0x01, 0x01, 0xAC, 0x02)),
        )
        for ((name, form) in forms) {
            val wasm = module("", table = form.elem, tables = form.tables)
            val tableSection = section(wasm, 4)!!.map { it.toInt() and 0xFF }
            assertTrue(java.util.Collections.indexOfSubList(tableSection, form.bytes) >= 0, "$name: テーブルのセクションが $tableSection")
            assertEquals(IndirectNarrowing.NARROWED, Asyncify.indirectNarrowing(wasm), name)
            assertEquals(emptySet<String>(), exports(wasm), name)
            val result = Asyncify.transform(wasm, setOf("w.wait"))
            assertEquals(1, result.instrumented, name)
            assertEquals(7L, run(result.bytes), name)
            // 同じ形で $f の参照を取れば、止まりうる
            assertEquals(setOf("run"), exports(module("(elem declare func \$f)", table = form.elem, tables = form.tables)), name)
        }
    }

    /**
     * 閉じたテーブルへの `call_indirect` に外の型（#757）を当てるかは、外の関数の参照が入りうるか（`foreignFuncRefs`）で決まる。
     * 例外の値で funcref を運べる exnref と、保守的に externref も、入りうるとみなす（#338。参照の取られない止まりうる関数を外したので、
     * 同じ型の止まりうる関数がモジュールにあっても、外から入る参照はこちらで拾う）
     */
    @Test
    fun `funcrefを運べる参照型をimport・exportしていれば、閉じたテーブルにも外の型を当てる`() {
        val external = setOf(Asyncify.Signature(emptyList(), listOf(0x7F)))
        fun closed(extra: String) = WitTool.wat(
            """
            (module
              (type ${'$'}v_i (func (result i32)))
              (import "w" "wait" (func ${'$'}wait (result i32)))
              $extra
              (table 1 funcref)
              (func (export "run") (result i32) (call_indirect (type ${'$'}v_i) (i32.const 0))))
            """.trimIndent(),
        )
        fun exports(wasm: ByteArray) = Asyncify.prepare(wasm).analyze(setOf("w.wait"), external).suspendableExports
        // 何も入らない閉じたテーブル（参照の取られない止まりうる import $wait は同じ型だが、表には入らない）
        assertEquals(emptySet<String>(), exports(closed("")))
        for (t in listOf("exnref", "externref", "funcref")) {
            assertEquals(setOf("run"), exports(closed("(import \"x\" \"get\" (func (result $t)))")), "import の結果 $t")
            assertEquals(setOf("run"), exports(closed("(func (export \"set\") (param $t))")), "export の引数 $t")
            assertEquals(setOf("run"), exports(closed("(import \"x\" \"g\" (global $t))")), "import のグローバル $t")
        }
        // null だけの型は入りえない
        for (t in listOf("nullfuncref", "nullexternref", "nullexnref")) {
            assertEquals(emptySet<String>(), exports(closed("(func (export \"set\") (param $t))")), "export の引数 $t")
        }
    }

    /** 止まりうる関数の、参照が取られない呼び出しの鎖の先に、参照が取られる関数がある形。鎖の途中の型で絞らない（参照が取られるのは鎖の先頭） */
    @Test
    fun `参照の取られる関数が、参照の取られない止まりうる関数を呼ぶなら、その型のcall_indirectは止まりうる`() {
        val wasm = WitTool.wat(
            """
            (module
              (type ${'$'}v_i (func (result i32)))
              (type ${'$'}i_i (func (param i32) (result i32)))
              (import "w" "wait" (func ${'$'}wait (result i32)))
              (table 1 funcref)
              (elem (i32.const 0) ${'$'}h)
              (func ${'$'}f (type ${'$'}v_i) (call ${'$'}wait))
              (func ${'$'}h (type ${'$'}i_i) (call ${'$'}f))
              (func (export "a") (result i32) (call_indirect (type ${'$'}v_i) (i32.const 0)))
              ;; b は export するので参照が取られうる。型を a と分けておく（同じ () -> i32 だと、止まりうる b の型で a も止まりうる）
              (func (export "b") (type ${'$'}i_i) (call_indirect (type ${'$'}i_i) (local.get 0) (i32.const 0))))
            """.trimIndent(),
        )
        assertEquals(setOf("b"), exports(wasm))
    }

    /**
     * 呼び出しの鎖を、呼ばれる側ほど後ろに並べたモジュール（前の解析は、1 回の走査で 1 段ずつしか進まず、関数の数の回だけなめ直した）。
     * 作業リストの解析でも、答え（鎖のすべてが止まりうる）は同じ
     */
    @Test
    fun `逆順の長い呼び出しの鎖も、すべて止まりうる`() {
        val n = 200
        val funcs = (0 until n).joinToString("\n") { i ->
            val callee = if (i == n - 1) "\$wait" else "\$f${i + 1}"
            "  (func \$f$i (result i32) (call $callee))"
        }
        val wasm = WitTool.wat("(module\n  (import \"w\" \"wait\" (func \$wait (result i32)))\n$funcs\n  (export \"run\" (func \$f0)))")
        assertEquals(setOf("run"), exports(wasm))
        assertEquals(n, Asyncify.transform(wasm, setOf("w.wait")).instrumented)
        // 本体をなめる間、関数ごとに checkpoint を呼ぶ（時間の上限。#40）。解析と書き換えで、関数ごとに少なくとも 2 回
        var calls = 0
        Asyncify.transform(wasm, setOf("w.wait")) { calls++ }
        assertTrue(calls >= 2 * n, "checkpoint は $calls 回")
    }

    /** 変換した [bytes] の `run` を、巻き戻さずに呼ぶ（`w.wait` は呼ばれないはず） */
    private fun run(bytes: ByteArray): Long {
        assertNull(WitTool.validate(bytes))
        val noStack = object : WasmAsyncStack {
            override fun push(value: Long) = throw AssertionError("巻き戻さない")

            override fun pop(): Long = throw AssertionError("巻き戻さない")
        }
        val config = WasmInstanceConfig.builder()
            .hostFunction("w", "wait", WasmFunctionType.of(emptyList(), listOf(WasmValueType.I32))) { _, _ -> throw AssertionError("呼ばれない") }
            .asyncStack(noStack)
            .build()
        return EndiveRuntime().load(bytes).instantiate(config).use { it.call("run")[0] }
    }
}
