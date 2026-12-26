package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.runtime.WasmInstance
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmLinkException
import pro.ikili.kibicomputers.core.runtime.WasmMemory
import pro.ikili.kibicomputers.core.runtime.WasmMemoryBudget
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmTrapKind
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.engine.endive.runtime.ByteBufferMemory
import pro.ikili.kibicomputers.engine.endive.runtime.Memory
import pro.ikili.kibicomputers.engine.endive.wasm.types.MemoryLimits
import java.lang.reflect.Method

/**
 * メモリを import したインスタンスがいても、`memory.init` と `data.drop` がそれぞれのインスタンスのセグメントに効くこと（#1346）。
 *
 * コンパイルありとインタプリタだけ、メモリの作り方 3 通り（書いた区画で数える・ページで数える・数えない）のすべてで確かめる
 */
class ImportedMemoryTest {
    private val runtimes = listOf("コンパイルあり" to EndiveRuntime(), "インタプリタだけ" to EndiveRuntime(compile = false))

    private val pageBudget = object : WasmMemoryBudget {
        override fun tryReserve(pages: Int): Boolean = true
        override fun release(pages: Int) = Unit
    }

    private val written: (WasmInstanceConfig.Builder) -> Unit = { it.writtenMemoryLimit(8, null) }
    private val memories: List<Pair<String, (WasmInstanceConfig.Builder) -> Unit>> = listOf(
        "書いた区画で数える" to written,
        "ページで数える" to { it.memoryLimit(8, pageBudget) },
        "数えない" to { },
    )

    /** パッシブなセグメント [passive] を 0 番に持つモジュール。メモリは [imports] なら import し、どちらでも `mem` として export する */
    private fun module(imports: Boolean, passive: String, active: String = "", start: String = ""): ByteArray = WitTool.wat(
        """
        (module
          ${if (imports) "(import \"a\" \"mem\" (memory 1)) (export \"mem\" (memory 0))" else "(memory (export \"mem\") 1 4)"}
          (data %d "$passive")
          $active
          $start
          (func (export "init") (param i32 i32 i32) (memory.init %d (local.get 0) (local.get 1) (local.get 2)))
          (func (export "drop") (data.drop %d))
          (func (export "grow") (param i32) (result i32) (memory.grow (local.get 0)))
          (func (export "copy") (param i32 i32 i32) (memory.copy (local.get 0) (local.get 1) (local.get 2))))
        """.replace('%', '$'),
    )

    /** 1 つの動かし方で、モジュールを作る */
    private class Maker(private val runtime: EndiveRuntime, private val memory: (WasmInstanceConfig.Builder) -> Unit) : AutoCloseable {
        private val made = ArrayList<WasmInstance>()

        /** [owner] があれば、その `mem` を import して作る */
        fun make(wasm: ByteArray, owner: WasmInstance? = null): WasmInstance {
            val module = runtime.load(wasm)
            assertNull(module.interpreterUse)
            val config = WasmInstanceConfig.builder().also(memory)
            if (owner != null) config.importExtern("a", "mem", checkNotNull(owner.extern("mem")))
            return module.instantiate(config.build()).also { made += it }
        }

        override fun close() = made.asReversed().forEach { it.close() }
    }

    private fun forEach(kinds: List<Pair<String, (WasmInstanceConfig.Builder) -> Unit>> = memories, block: Maker.(String) -> Unit) {
        for ((rtName, rt) in runtimes) for ((memName, memory) in kinds) Maker(rt, memory).use { it.block("$rtName・$memName") }
    }

    private fun mem(instance: WasmInstance): WasmMemory = checkNotNull(instance.exportedMemory("mem"))

    private fun text(instance: WasmInstance, address: Int, length: Int): String = String(mem(instance).read(address, length), Charsets.ISO_8859_1)

    @Test
    fun `importしたインスタンスにデータがなくても、大きさが違っても同じでも、それぞれ自分のデータを読む`() = forEach { label ->
        val a = make(module(false, "AAAA"))
        make(WitTool.wat("(module (import \"a\" \"mem\" (memory 1)))"), a)
        val short = make(module(true, "b"), a)
        val same = make(module(true, "CCCC"), a)
        a.call("init", 0, 0, 4)
        short.call("init", 4, 0, 1)
        same.call("init", 5, 0, 4)
        a.call("init", 9, 1, 3)
        assertEquals("AAAAbCCCCAAA", text(a, 0, 12), label)
        assertEquals("AAAAbCCCCAAA", text(same, 0, 12), label)
    }

    @Test
    fun `data_dropは、落としたインスタンスのセグメントにだけ効く`() = forEach { label ->
        val a = make(module(false, "AAAA"))
        val b = make(module(true, "BBBB"), a)
        val c = make(module(true, "CCCC"), a)
        fun assertDropped(instance: WasmInstance) {
            // 落としたセグメントは長さ 0 の扱い
            instance.call("init", 0, 0, 0)
            val e = assertThrows<WasmTrapException>(label) { instance.call("init", 0, 0, 1) }
            assertEquals(WasmTrapKind.MEMORY_OUT_OF_BOUNDS, e.kind, label)
        }
        b.call("drop")
        assertDropped(b)
        a.call("init", 0, 0, 4)
        c.call("init", 4, 0, 4)
        a.call("drop")
        assertDropped(a)
        c.call("init", 8, 0, 4)
        assertEquals("AAAACCCCCCCC", text(a, 0, 12), label)
    }

    @Test
    fun `exportし直したメモリをimportしても、start関数の中でも、自分のデータを読む`() = forEach { label ->
        val a = make(module(false, "AAAA"))
        val b = make(module(true, "BBBB"), a)
        val c = make(module(true, "CCCC", start = "(func %s (memory.init %d (i32.const 0) (i32.const 0) (i32.const 4))) (start %s)"), b)
        assertEquals("CCCC", text(a, 0, 4), label)
        b.call("init", 4, 0, 4)
        a.call("init", 8, 0, 4)
        c.call("init", 12, 0, 4)
        assertEquals("CCCCBBBBAAAACCCC", text(c, 0, 16), label)
    }

    @Test
    fun `importした側の能動セグメントとgrowとcopyは、元のメモリに効く`() = forEach { label ->
        val a = make(module(false, "AAAA", active = "(data (i32.const 0) \"xy\")"))
        val b = make(module(true, "BBBB", active = "(data (i32.const 2) \"zw\")"), a)
        assertEquals("xyzw", text(a, 0, 4), label)
        assertArrayEquals(longArrayOf(1), b.call("grow", 1), label)
        assertEquals(2, mem(a).pages, label)
        // 重なる写しと、増やしたページへの写し
        b.call("copy", 1, 0, 4)
        b.call("copy", 65536, 0, 5)
        assertEquals("xxyzw", text(a, 65536, 5), label)
        val outside = module(true, "D", active = "(data (i32.const 131071) \"zw\")")
        assertThrows<WasmLinkException>(label) { make(outside, a) }
        a.call("init", 0, 0, 4)
        assertEquals("AAAAw", text(a, 0, 5), label)
    }

    @Test
    fun `importした側のexportからも、元のメモリの区画の数が見え、commitが数える`() = forEach(listOf("書いた区画で数える" to written)) { label ->
        val a = make(module(false, "AAAA", active = "(data (i32.const 0) \"x\")"))
        val b = make(module(true, "BBBB", active = "(data (i32.const 1) \"y\") (data (i32.const 4096) \"z\")"), a)
        assertNull(b.memory, "自分で定義したメモリだけ")
        for (m in listOf(a, b).map(::mem)) assertEquals(2 to 0, romChunks(m) to writtenChunks(m), label)
        assertTrue(mem(b).commit(0, 3 * 4096, 0))
        for (m in listOf(a, b).map(::mem)) assertEquals(0 to 3, romChunks(m) to writtenChunks(m), label)
        b.call("init", 3 * 4096, 0, 4)
        for (m in listOf(a, b).map(::mem)) assertEquals(0 to 4, romChunks(m) to writtenChunks(m), label)
    }

    @Test
    fun `どの包みも、元のメモリが上書きしているdefaultメソッドを、すべて上書きしている`() {
        // Kotlin の by は Java の default メソッドを渡さない。Endive を上げて増えたら、ここで落ちる
        fun signatures(methods: List<Method>) = methods.mapTo(HashSet()) { m -> "${m.name}(${m.parameterTypes.joinToString { it.name }})" }
        val defaults = signatures(Memory::class.java.methods.filter { it.isDefault })
        val overridden = listOf(WrittenPagesMemory::class.java, LazyMemory::class.java, ByteBufferMemory::class.java)
            .flatMapTo(HashSet()) { signatures(it.declaredMethods.toList()) } intersect defaults
        assertTrue(overridden.any { it.startsWith("copy(") }, "$overridden")
        // ページで数える包み（private なので、作ったものから型を取る）
        val config = WasmInstanceConfig.builder().memoryLimit(8, pageBudget).build()
        val budgeted = createMemory(MemoryLimits(1, 8), config, ArrayList()).javaClass
        assertEquals("BudgetedMemory", budgeted.simpleName)
        for (wrapper in listOf(ImportedMemory::class.java, budgeted)) {
            assertEquals(emptySet<String>(), overridden - signatures(wrapper.declaredMethods.toList()), wrapper.simpleName)
        }
    }
}
