package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import pro.ikili.kibicomputers.core.runtime.WasmBinary
import pro.ikili.kibicomputers.core.runtime.WasmFunctionType
import pro.ikili.kibicomputers.core.runtime.WasmHostFunction
import pro.ikili.kibicomputers.core.runtime.WasmInstance
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmLinkException
import pro.ikili.kibicomputers.core.runtime.WasmTableBudget
import pro.ikili.kibicomputers.engine.endive.wasm.Parser
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicLong

/** インスタンス 1 つの固定費（#1290。[InstanceOverhead]）の見積もりと、RAM の勘定 */
class InstanceOverheadTest {
    private val i32 = 0x7f

    /** [limit] バイトまでの勘定 */
    private class Budget(private val limit: Long) : WasmTableBudget {
        var used = 0L
        override val instanceOverheadBytes = AtomicLong()

        override fun tryReserveBytes(bytes: Long): Boolean = (used + bytes <= limit).also { if (it) used += bytes }

        override fun tryReserveBytes(bytes: Long, keepBytes: Long): Boolean = tryReserveBytes(bytes)

        override fun releaseBytes(bytes: Long) {
            used -= bytes
            check(used >= 0) { "返しすぎ" }
        }
    }

    private fun module(functions: Int = 1, globals: Int = 0, data: Int = 0, elements: Int = 0, imports: Int = 0): ByteArray = WasmBinary().apply {
        repeat(imports) { importFunc("m", "f", emptyList(), emptyList()) }
        repeat(functions) { func(emptyList(), listOf(i32), byteArrayOf(0x41, 1)) }
        repeat(globals) { mutableI64Global(1) }
        repeat(data) { passiveData(byteArrayOf(1)) }
        if (elements > 0) {
            table(1)
            repeat(elements) { elem(0, listOf(0)) }
        }
        memory(1)
    }.build()

    private fun config(budget: WasmTableBudget? = null): WasmInstanceConfig = WasmInstanceConfig.builder()
        .hostFunction("m", "f", WasmFunctionType.of(emptyList(), emptyList()), WasmHostFunction { _, _ -> LongArray(0) })
        .apply { if (budget != null) tableLimit(Int.MAX_VALUE, budget) }
        .build()

    private fun usedHeap(): Long {
        repeat(3) {
            System.gc()
            Thread.sleep(50)
        }
        return ManagementFactory.getMemoryMXBean().heapMemoryUsage.used
    }

    private fun bytesPerInstance(bytes: ByteArray): Long {
        val m = EndiveRuntime().load(bytes)
        m.instantiate(config())
        val keep = arrayOfNulls<WasmInstance>(INSTANCES)
        val before = usedHeap()
        for (i in keep.indices) keep[i] = m.instantiate(config())
        val used = usedHeap() - before
        keep.forEach { it!!.close() }
        return used / INSTANCES
    }

    // GC の後の JVM 全体のヒープの差を測るので、同じ JVM のほかのテストが残した確保や JIT で揺れる。いつもの実行では回さず、
    // 定数を決めるときと Endive を上げたときに、`-Pkibi.instanceOverheadMeasure=true` で回す
    @Test
    @EnabledIfSystemProperty(named = "kibi.instanceOverheadMeasure", matches = "true")
    fun `数に比例して増える分は、見積もりを超えない`() {
        val base = bytesPerInstance(module())
        val minimum = InstanceOverhead.estimate(Parser.parse(module()))
        for ((name, bytes) in mapOf(
            "関数" to module(functions = 50_000),
            "グローバル" to module(globals = 10_000),
            "データ" to module(data = 10_000),
            "要素" to module(elements = 10_000),
            "import" to module(imports = 10_000),
        )) {
            val measured = bytesPerInstance(bytes) - base
            val estimated = InstanceOverhead.estimate(Parser.parse(bytes)) - minimum
            println("#1290 インスタンスの固定費 $name: 測った増分 $measured、見積もり $estimated")
            // GC の後の差なので、わずかな揺れを許す
            assertTrue(measured <= estimated * 11 / 10, "$name: 測った増分 $measured > 見積もり $estimated")
        }
    }

    @Test
    fun `64KiBを超える分だけを数え、閉じるか作れなければ返す`() {
        val bytes = module(globals = 10_000)
        val estimated = InstanceOverhead.estimate(Parser.parse(bytes))
        val counted = estimated - InstanceOverhead.FREE_BYTES
        assertTrue(counted > 0)
        val m = EndiveRuntime().load(bytes)

        val budget = Budget(counted)
        val instance = m.instantiate(config(budget))
        assertEquals(counted, budget.used)
        // もう 1 つは入らない（作りかけの分は残らない）
        assertThrows<WasmLinkException> { m.instantiate(config(budget)) }
        assertEquals(counted, budget.used)
        instance.close()
        instance.close()
        assertEquals(0, budget.used)

        // 数えた後に import がなくて失敗しても返す
        val missing = WasmInstanceConfig.builder().tableLimit(Int.MAX_VALUE, budget).build()
        assertThrows<WasmLinkException> { EndiveRuntime().load(module(imports = 1, globals = 10_000)).instantiate(missing) }
        assertEquals(0, budget.used)
    }

    @Test
    fun `数えない64KiBは、同じ勘定のインスタンス全部で1回だけ`() {
        val bytes = module(globals = 100)
        val each = InstanceOverhead.estimate(Parser.parse(bytes))
        // 1 つずつは 64 KiB にずっと足りないが、合わせると超える
        assertTrue(each < InstanceOverhead.FREE_BYTES / 8)
        val count = (InstanceOverhead.FREE_BYTES / each).toInt() + 10
        fun counted(instances: Int): Long = (instances * each - InstanceOverhead.FREE_BYTES).coerceAtLeast(0)
        val m = EndiveRuntime().load(bytes)

        val budget = Budget(counted(count))
        val instances = List(count) { m.instantiate(config(budget)) }
        assertEquals(counted(count), budget.used)
        assertThrows<WasmLinkException> { m.instantiate(config(budget)) }
        assertEquals(count * each, budget.instanceOverheadBytes.get(), "断られた分は合計に残らない")
        // どれから閉じても、残っているインスタンスの分だけが数えられている
        for ((closed, instance) in instances.withIndex()) {
            instance.close()
            assertEquals(counted(count - closed - 1), budget.used)
        }
        assertEquals(0, budget.instanceOverheadBytes.get())

        // 勘定が別なら、それぞれに 64 KiB がある
        val other = Budget(0)
        m.instantiate(config(other)).close()
        assertEquals(0, other.used)
    }

    @Test
    fun `ふつうのプログラムは数えない`() {
        val lua = javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")!!.use { it.readBytes() }
        for (bytes in listOf(module(), lua)) assertTrue(InstanceOverhead.estimate(Parser.parse(bytes)) < InstanceOverhead.FREE_BYTES / 2)
    }

    private companion object {
        const val INSTANCES = 50
    }
}
