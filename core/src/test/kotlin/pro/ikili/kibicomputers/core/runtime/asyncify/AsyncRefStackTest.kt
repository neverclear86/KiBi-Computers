package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.process.AsyncStack
import pro.ikili.kibicomputers.core.kernel.process.AsyncStackOverflowException
import pro.ikili.kibicomputers.core.runtime.WasmAsyncStack
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool

/**
 * 参照の退避（#1059。ADR 0329 の「追記（#1059）」）の入口: 読み込みの確かめ、予約した名前、退避先（[AsyncStack]・コンポーネントの退避先）の参照の並び
 */
class AsyncRefStackTest {
    /** 待機点への変換の import・export と、[refImports] を持つモジュール（関数は何もしない） */
    private fun module(refImports: String): ByteArray = WitTool.wat(
        """
        (module
          (import "kibi" "async_push" (func (param i64)))
          (import "kibi" "async_pop" (func (result i64)))
          $refImports
          (global (export "kibi_async_state") (mut i32) (i32.const 0))
          (func (export "f")))
        """.trimIndent(),
    )

    private val pushRef = """(import "kibi" "async_push_ref" (func (param anyref)))"""
    private val popRef = """(import "kibi" "async_pop_ref" (func (result anyref)))"""

    @Test
    fun `参照の退避のimportは、組で型が合うときだけ読み込める`() {
        assertTrue(EndiveRuntime().load(module("$pushRef $popRef")).isAsyncified)
        // 片方だけ
        assertThrows<WasmLoadException> { EndiveRuntime().load(module(pushRef)) }
        assertThrows<WasmLoadException> { EndiveRuntime().load(module(popRef)) }
        // 型が違う
        assertThrows<WasmLoadException> {
            EndiveRuntime().load(module("""(import "kibi" "async_push_ref" (func (param i32))) $popRef"""))
        }
        assertThrows<WasmLoadException> {
            EndiveRuntime().load(module("""$pushRef (import "kibi" "async_pop_ref" (func (result i32)))"""))
        }
        assertThrows<WasmLoadException> {
            EndiveRuntime().load(module("""$pushRef (import "kibi" "async_pop_ref" (func (result anyref anyref)))"""))
        }
    }

    @Test
    fun `参照の退避のimportは、待機点に変換していないモジュールは持てない`() {
        val plain = WitTool.wat("(module $pushRef $popRef (func (export \"f\")))")
        assertThrows<WasmLoadException> { EndiveRuntime().load(plain) }
    }

    @Test
    fun `参照の退避のimportの名前は予約で、変換の入力が使っていたら断る`() {
        for (imp in listOf(pushRef, popRef)) {
            val wasm = WitTool.wat("(module $imp (func (export \"f\")))")
            assertThrows<WasmLoadException>(imp) { Asyncify.transform(wasm, emptySet()) }
        }
    }

    @Test
    fun `AsyncStackの参照の並びは、上限・取り出し・空にする・保存の写しを守る`() {
        val s = AsyncStack()
        s.push(1)
        s.pushRef("a")
        s.pushRef("b")
        // 値と参照の数が size に入る（巻き戻しの費用と空かどうか）
        assertEquals(3, s.size)
        assertEquals(2, s.heldRefs)
        assertEquals(listOf<Any?>("a", "b"), s.refRoots().toList())
        // 保存の写しは、参照そのものを写さず（オブジェクトを生かさない）、数だけを写す
        val copy = s.copyForSnapshot()
        assertEquals(2, copy.heldRefs)
        assertEquals(3, copy.size)
        assertTrue(copy.refRoots().all { it == null })
        // 後入れ先出し
        assertEquals("b", s.popRef())
        assertEquals(1, s.heldRefs)
        // 空にすると、参照も放す（kill）
        s.clear()
        assertTrue(s.isEmpty)
        assertEquals(0, s.heldRefs)
        assertEquals(0, s.refRoots().size)
        assertThrows<IllegalStateException> { s.popRef() }

        // 上限（値とは別に数える）
        val full = AsyncStack()
        repeat(AsyncStack.MAX_VALUES) { full.pushRef(it) }
        assertThrows<AsyncStackOverflowException> { full.pushRef(0) }
        assertEquals(AsyncStack.MAX_VALUES, full.heldRefs)
        // 値の並びは参照の数に数えない
        full.push(1)
    }

    @Test
    fun `コンポーネントの退避先を渡されなかったときの内部のスタックも、参照を後入れ先出しで積み、根にする`() {
        val cls = Class.forName("pro.ikili.kibicomputers.core.runtime.component.link.LinkedComponent\$LocalStack")
        val ctor = cls.getDeclaredConstructor().apply { isAccessible = true }
        val stack = ctor.newInstance() as WasmAsyncStack
        val a = Any()
        val b = Any()
        stack.pushRef(a)
        stack.pushRef(b)
        assertEquals(2, stack.refRoots().size)
        assertSame(b, stack.popRef())
        assertSame(a, stack.popRef())
        assertEquals(0, stack.refRoots().size)
        stack.push(7)
        assertEquals(7L, stack.pop())
    }
}
