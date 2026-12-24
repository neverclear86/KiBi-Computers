package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool

/** WasmGC・型付き関数参照を使うモジュールを、使う場所ごとに断ることと、断らない形（#1272。[GcProposals]） */
class GcProposalsTest {
    /** `%` を `$` にした WAT の module の中身 [fields] を WASM にする */
    private fun module(fields: String): ByteArray = WitTool.wat("(module $fields)".replace('%', '$'))

    private fun assertRejected(fields: String, use: String) {
        val e = assertThrows<WasmLoadException>(fields) { ModulePrescan.check(module(fields), ModuleLimits.DEFAULT, null) }
        assertEquals("WasmGC・型付き関数参照には対応していない: $use", e.message, fields)
    }

    @Test
    fun `型のセクションのstruct・array・親のある型・具体的な型への参照を断る`() {
        assertRejected("(type (struct))", "型 0 が struct")
        assertRejected("(type (func)) (type (array (mut i8)))", "型 1 が array")
        assertRejected("(rec (type (func)) (type (struct (field i32))))", "型 1 が struct")
        assertRejected("(type %a (sub (func))) (type (sub %a (func)))", "型 1 が親の型を持つ")
        assertRejected("(type %a (func)) (type (func (param (ref %a))))", "型 1 の関数の型: 型 0 への参照")
        assertRejected("(type %a (func)) (type (func (result (ref null %a))))", "型 1 の関数の型: 型 0 への参照")
        assertRejected("(rec (type %a (func (param (ref null %a)))))", "型 0 の関数の型: 型 0 への参照")
    }

    @Test
    fun `structの型は、フィールドの数が上限を超えていても、対応していないという理由で断る`() {
        val limits = ModuleLimits(maxStructFields = 1)
        val e = assertThrows<WasmLoadException> { ModulePrescan.check(module("(type (struct (field i32) (field i32)))"), limits, null) }
        assertEquals("WasmGC・型付き関数参照には対応していない: 型 0 が struct", e.message)
    }

    @Test
    fun `型のセクションのほかの、どの場所にある具体的な型への参照も断る`() {
        val type = "(type %t (func))"
        val ref = "型 0 への参照"
        for ((fields, place) in listOf(
            "(import \"a\" \"g\" (global (ref null %t)))" to "import 0",
            "(import \"a\" \"t\" (table 1 (ref null %t)))" to "import 0",
            "(table 1 (ref null %t))" to "テーブル 0",
            "(global (ref null %t) (ref.null %t))" to "グローバル 0",
            "(global funcref (ref.null %t))" to "グローバル 0",
            "(elem (ref null %t))" to "要素のセグメント 0",
            "(elem funcref (item (ref.null %t)))" to "要素のセグメント 0",
            "(func (local (ref null %t)))" to "関数の本体 0",
            "(func (drop (ref.null %t)))" to "関数の本体 0",
            "(func (drop (block (result (ref null %t)) (unreachable))))" to "関数の本体 0",
            "(func (drop (select (result (ref null %t)) (unreachable) (unreachable) (i32.const 0))))" to "関数の本体 0",
            // 届かない場所も見る
            "(func (unreachable) (drop (ref.null %t)))" to "関数の本体 0",
        )) {
            assertRejected("$type $fields", "$place: $ref")
        }
    }

    @Test
    fun `GCの型の宣言がなくても、GC・型付き関数参照の命令と抽象のGCの参照を断る`() {
        for ((body, op) in listOf(
            "(drop (ref.i31 (i32.const 1)))" to "REF_I31",
            "(call_ref %t (unreachable))" to "CALL_REF",
            "(return_call_ref %t (unreachable))" to "RETURN_CALL_REF",
            "(drop (ref.as_non_null (unreachable)))" to "REF_AS_NON_NULL",
            "(drop (ref.eq (unreachable) (unreachable)))" to "REF_EQ",
            "(block (br_on_null 0 (unreachable)) (drop))" to "BR_ON_NULL",
            "(drop (block (result funcref) (br_on_non_null 0 (unreachable)) (unreachable)))" to "BR_ON_NON_NULL",
            "(drop (ref.test (ref func) (unreachable)))" to "REF_TEST",
            "(drop (any.convert_extern (unreachable)))" to "ANY_CONVERT_EXTERN",
        )) {
            assertRejected("(type %t (func)) (func (type %t) $body)", "関数の本体 0: 命令 $op")
        }
        for (type in listOf("anyref", "eqref", "i31ref", "structref", "arrayref", "nullref", "(ref any)", "(ref i31)")) {
            val e = assertThrows<WasmLoadException>(type) { ModulePrescan.check(module("(func (param $type))"), ModuleLimits.DEFAULT, null) }
            assertTrue(e.message!!.startsWith("WasmGC・型付き関数参照には対応していない: 型 0 の関数の型: GC の参照の型 "), "$type: ${e.message}")
        }
        for (heap in listOf("any", "eq", "i31", "struct", "array", "none")) {
            assertRejected("(func (drop (ref.null $heap)))", "関数の本体 0: GC のヒープの型の ref.null")
        }
    }

    @Test
    fun `func・extern・exnの系統でも、nullを許さない参照型は、書かれた場所のどこでも断る`() {
        val prefix = "WasmGC・型付き関数参照には対応していない: "
        fun assertNonNull(fields: String, place: String) {
            val e = assertThrows<WasmLoadException>(fields) { ModulePrescan.check(module(fields), ModuleLimits.DEFAULT, null) }
            assertTrue(e.message!!.startsWith("$prefix$place: null を許さない参照の型 "), "$fields: ${e.message}")
        }
        for (heap in listOf("func", "extern", "exn", "nofunc", "noextern", "noexn")) {
            assertNonNull("(func (param (ref $heap)))", "型 0 の関数の型")
        }
        for ((fields, place) in listOf(
            "(func (result (ref func)) (unreachable))" to "型 0 の関数の型",
            "(import \"a\" \"g\" (global (ref extern)))" to "import 0",
            "(import \"a\" \"t\" (table 1 (ref func)))" to "import 0",
            "(global (ref func) (ref.func %f)) (func %f)" to "グローバル 0",
            "(func (local (ref exn)))" to "関数の本体 0",
            "(func (drop (block (result (ref extern)) (unreachable))))" to "関数の本体 0",
            "(func (drop (select (result (ref func)) (unreachable) (unreachable) (i32.const 0))))" to "関数の本体 0",
        )) {
            assertNonNull(fields, place)
        }
    }

    @Test
    fun `関数の型だけのrecグループ・親が0個のsub・func、extern、exnの系統のnullを許す参照・多値・bulk_memoryは通す`() {
        for (fields in listOf(
            "(rec (type (func)) (type (func (param i32) (result i32 i64))))",
            "(type (sub (func)))",
            "(func (param funcref (ref null func) (ref null extern) externref exnref (ref null exn) nullfuncref nullexternref nullexnref))",
            // 要素のセグメントの型は null を許すかを見ない。関数の番号で並べる形は、parse の結果が (ref func) になる
            "(table 1 funcref) (func %f) (elem (i32.const 0) func %f) (elem func %f) (elem declare func %f) (elem (ref func) (ref.func %f))",
            // ref.func の結果の型は (ref %f の型) だが、書かれた型には出ない
            "(type %t (func)) (elem declare func %f) (func %f (type %t)) (func (local funcref) (local.set 0 (ref.func %f)))",
            "(table 1 externref) (global funcref (ref.null func)) (global externref (ref.null extern)) (func (drop (ref.null exn)))",
            "(func (result i32 i64) (block (result i32 i64) (i32.const 1) (i64.const 2)))",
            "(func (param funcref) (drop (select (result funcref) (local.get 0) (local.get 0) (i32.const 0))))",
            "(memory 1) (data %d \"a\") (func (memory.init %d (i32.const 0) (i32.const 0) (i32.const 1)) (memory.fill (i32.const 0) (i32.const 0) (i32.const 1)))",
            "(tag %e (param i32)) (func (drop (block %h (result i32) (try_table (catch %e %h) (throw %e (i32.const 1))) (i32.const 0))))",
        )) {
            assertDoesNotThrow(fields) { ModulePrescan.check(module(fields), ModuleLimits.DEFAULT, null) }
        }
    }
}
