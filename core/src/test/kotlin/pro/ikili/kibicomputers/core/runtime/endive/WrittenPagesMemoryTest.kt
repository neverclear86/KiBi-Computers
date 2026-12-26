package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.runtime.TestModules
import pro.ikili.kibicomputers.core.runtime.TestWasiP1
import pro.ikili.kibicomputers.core.runtime.WasmBinary
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmLinkException
import pro.ikili.kibicomputers.core.runtime.WasmMemory
import pro.ikili.kibicomputers.core.runtime.WasmMemoryAccessException
import pro.ikili.kibicomputers.core.runtime.WasmTableBudget
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmTrapKind
import pro.ikili.kibicomputers.engine.endive.runtime.ByteBufferMemory
import pro.ikili.kibicomputers.engine.endive.runtime.Instance
import pro.ikili.kibicomputers.engine.endive.runtime.WasmRuntimeException
import pro.ikili.kibicomputers.engine.endive.wasm.Parser
import pro.ikili.kibicomputers.engine.endive.wasm.UninstantiableException
import pro.ikili.kibicomputers.engine.endive.wasm.types.ActiveDataSegment
import pro.ikili.kibicomputers.engine.endive.wasm.types.DataSegment
import pro.ikili.kibicomputers.engine.endive.wasm.types.Instruction
import pro.ikili.kibicomputers.engine.endive.wasm.types.MemoryLimits
import pro.ikili.kibicomputers.engine.endive.wasm.types.OpCode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ReadOnlyBufferException
import java.util.function.IntFunction
import java.util.function.Supplier
import kotlin.random.Random

/** 初めて書き込んだ 4 KiB の区画の数で RAM を数える線形メモリ（#407） */
class WrittenPagesMemoryTest {
    private val page = WasmMemory.PAGE_SIZE
    private val chunk = WrittenPagesMemory.CHUNK_SIZE

    /** 1 ページの区画の表（#753） */
    private val table = WrittenPagesMemory.TABLE_BYTES_PER_PAGE

    /** 上限 [limitBytes] のバイト数の勘定 */
    private class Budget(val limitBytes: Long) : WasmTableBudget {
        override val instanceOverheadBytes = java.util.concurrent.atomic.AtomicLong()
        var used = 0L

        override fun tryReserveBytes(bytes: Long): Boolean = tryReserveBytes(bytes, 0)

        override fun tryReserveBytes(bytes: Long, keepBytes: Long): Boolean {
            if (keepBytes < 0 || keepBytes > limitBytes || used + bytes > limitBytes - keepBytes) return false
            used += bytes
            return true
        }

        override fun releaseBytes(bytes: Long) {
            // 本物（ProcessMemory.releaseBytes）と同じ約束: 返せるのは正のバイト数だけ。0 を返すと IllegalArgumentException（#946）
            require(bytes > 0) { "バイト数は正: $bytes" }
            used -= bytes
            check(used >= 0)
        }
    }

    @Test
    fun `初めて書いた4KiBだけを数え、読むだけなら数えない`() {
        val budget = Budget(Long.MAX_VALUE)
        val m = WrittenPagesMemory(MemoryLimits(2, 4), budget)
        assertEquals(0, m.readInt(page + 100))
        assertEquals(0L, m.readLong(chunk - 4)) // 4 KiB をまたぐ
        assertArrayEquals(ByteArray(chunk + 10), m.readBytes(chunk - 5, chunk + 10))
        assertEquals(0, m.writtenChunks)

        m.writeI32(8, 0x12345678)
        m.writeI32(16, 1) // 同じ 4 KiB
        assertEquals(1, m.writtenChunks)
        assertEquals(0x12345678, m.readInt(8))
        // 4 KiB をまたぐ書き込みは両方を数える
        m.writeLong(3 * chunk - 4, -1L)
        assertEquals(3, m.writtenChunks)
        assertEquals(-1L, m.readLong(3 * chunk - 4))
        assertEquals(3L * chunk + 2 * table, budget.used)
    }

    @Test
    fun `ゼロだけの書き込みとゼロのfillとゼロのcopyは数えない`() {
        val m = WrittenPagesMemory(MemoryLimits(1, 1), Budget(Long.MAX_VALUE))
        m.write(10, ByteArray(page - 10))
        m.fill(0, 0, page)
        m.zero()
        m.copy(chunk, 0, chunk)
        assertEquals(0, m.writtenChunks)
        m.fill(7, chunk - 1, chunk + 1)
        assertEquals(2, m.writtenChunks)
        // ゼロのページから写すと、写し先はゼロになる
        m.copy(chunk - 1, 5 * chunk, 2)
        assertEquals(0.toByte(), m.read(chunk - 1))
        assertEquals(0.toByte(), m.read(chunk))
        assertEquals(2, m.writtenChunks)
    }

    @Test
    fun `上限を超える書き込みはRamExhaustedになり、数は上限を超えない`() {
        val budget = Budget(2L * chunk + table)
        val m = WrittenPagesMemory(MemoryLimits(1, 1), budget)
        m.writeByte(0, 1)
        m.writeByte(chunk, 1)
        val e = assertThrows<RamExhausted> { m.writeByte(2 * chunk, 1) }
        assertTrue("out of memory" in e.message!!, e.message)
        assertThrows<RamExhausted> { m.fill(3, 3 * chunk, 3 * chunk + 1) }
        assertEquals(2, m.writtenChunks)
        assertEquals(2L * chunk + table, budget.used)
        // 数えたページへの書き込みはできる
        m.writeLong(chunk + 8, 5)
        assertEquals(5L, m.readLong(chunk + 8))
    }

    @Test
    fun `commitRangeはゼロの区画だけを数え、ROMの区画は中身を残して書き換えた区画に移す`() {
        val module = EndiveRuntime().load(TestModules.MEMORY)
        val budget = Budget(Long.MAX_VALUE)
        val config = WasmInstanceConfig.builder()
            .hostFunction("env", "print", module.imports.single().functionType!!) { _, _ -> LongArray(0) }
            .writtenMemoryLimit(4, budget)
            .build()
        module.instantiate(config).use { instance ->
            val memory = instance.memory!!
            assertEquals(1, romChunks(memory))
            assertEquals(chunk + table, budget.used)
            // ROM の区画だけなら、新しく数える区画がないので keep を見ない
            assertTrue(memory.commit(0, chunk, -1L))
            assertEquals(0, romChunks(memory))
            assertEquals(1, writtenChunks(memory))
            assertEquals(chunk + table, budget.used)
            // もう数えた区画（0 番）とゼロの区画（1 番）
            assertTrue(memory.commit(0, 2 * chunk, 0))
            assertEquals(2, writtenChunks(memory))
            assertEquals(2L * chunk + table, budget.used)
            assertEquals("hello", String(memory.read(16, 5)))
            // 数えた区画は数え直さず、書いても数えない
            assertTrue(memory.commit(0, 2 * chunk, Long.MAX_VALUE))
            memory.writeU8(16, 'j'.code)
            memory.writeU8(chunk + 1, 1)
            assertEquals(2, writtenChunks(memory))
            assertEquals("jello", String(memory.read(16, 5)))
            // 4 KiB の境目をまたぐ範囲は、かかる区画をすべて数える
            assertTrue(memory.commit(3 * chunk - 1, 2, 0))
            assertEquals(4, writtenChunks(memory))
            // len = 0 は、大きさちょうどまでなら範囲内
            assertTrue(memory.commit(page, 0, 0))
            assertThrows<WasmMemoryAccessException> { memory.commit(page + 1, 0, 0) }
            assertThrows<WasmMemoryAccessException> { memory.commit(page - 4, 8, 0) }
            // 符号なしで計算する（負のアドレスは 2^31 以上）
            assertThrows<WasmMemoryAccessException> { memory.commit(-chunk, 2 * chunk, 0) }
            assertEquals(4, writtenChunks(memory))
        }
        assertEquals(0L, budget.used)
    }

    @Test
    fun `commitRangeは残りがkeep未満になるなら何も数えず、区画は後の書き込みで普通に数える`() {
        val budget = Budget(4L * chunk + table)
        val m = WrittenPagesMemory(MemoryLimits(1, 1), budget)
        m.writeByte(0, 1)
        // 残りは 3 区画。2 区画を数えると残り 1 区画
        assertFalse(m.commitRange(chunk, 2 * chunk, 2L * chunk))
        assertEquals(1, m.writtenChunks)
        assertEquals(chunk + table, budget.used)
        // 2^63 以上の keep（負の値）は、どの上限より大きい
        assertFalse(m.commitRange(chunk, 1, -1L))
        // 新しく数える区画がなければ keep を見ない
        assertTrue(m.commitRange(0, chunk, -1L))
        // 断った区画は読み取り専用のまま。書けば普通に数える
        m.writeByte(chunk, 1)
        assertEquals(2, m.writtenChunks)
        assertTrue(m.commitRange(2 * chunk, 2 * chunk, 0))
        assertEquals(4, m.writtenChunks)
        // 上限ちょうどまで数えた区画への書き込みはトラップしない
        m.fill(7, 0, 4 * chunk)
        assertEquals(4L * chunk + table, budget.used)
        assertFalse(m.commitRange(4 * chunk, 1, 0))
        assertThrows<RamExhausted> { m.writeByte(4 * chunk, 1) }
    }

    @Test
    fun `閉じた後のcommitRangeは数えずに確保だけする`() {
        val budget = Budget(Long.MAX_VALUE)
        val m = WrittenPagesMemory(MemoryLimits(1, 1), budget)
        m.releaseAll()
        assertTrue(m.commitRange(0, page, -1L))
        assertEquals(0, m.writtenChunks)
        assertEquals(0L, budget.used)
        val unbudgeted = WrittenPagesMemory(MemoryLimits(1, 1), null)
        assertTrue(unbudgeted.commitRange(0, chunk, -1L))
        assertEquals(1, unbudgeted.writtenChunks)
    }

    @Test
    fun `書き直しても数は減らず、閉じるとまとめて返す`() {
        val budget = Budget(Long.MAX_VALUE)
        val m = WrittenPagesMemory(MemoryLimits(1, 1), budget)
        for (i in 0 until 4) m.writeByte(i * chunk, 1)
        // 「解放」してゼロに戻しても、数は最高値のまま
        m.fill(0, 0, page)
        assertEquals(4, m.writtenChunks)
        assertEquals(4L * chunk + table, budget.used)
        m.releaseAll()
        m.releaseAll()
        assertEquals(0L, budget.used)
        // 閉じた後は数えない
        m.writeByte(10 * chunk, 1)
        assertEquals(0L, budget.used)
    }

    @Test
    fun `growは増やした大きさを数えず両端の4KiBだけを数え、範囲外はEndiveと同じエラー`() {
        val budget = Budget(Long.MAX_VALUE)
        val m = WrittenPagesMemory(MemoryLimits(1, 3), budget)
        assertThrows<WasmRuntimeException> { m.readInt(page) }.also { assertTrue("out of bounds memory" in it.message!!, it.message) }
        assertThrows<WasmRuntimeException> { m.writeByte(page, 1) }
        assertThrows<WasmRuntimeException> { m.writeI32(-4, 1) }
        assertThrows<WasmRuntimeException> { m.readBytes(page - 1, 2) }
        assertThrows<WasmRuntimeException> { m.copy(0, page - 1, 2) }
        assertEquals(1, m.grow(2))
        assertEquals(3, m.pages())
        assertEquals(-1, m.grow(1))
        // 増やした所の最初と最後の 4 KiB（アロケーターが管理の情報を書く所）だけを先に数える（区画の表は 3 ページ分。#753）
        assertEquals(2L * chunk + 3 * table, budget.used)
        m.writeByte(3 * page - 1, 5)
        m.writeByte(page, 5)
        assertEquals(5.toByte(), m.read(3 * page - 1))
        assertEquals(2, m.writtenChunks)
        m.writeByte(2 * page, 5)
        assertEquals(3, m.writtenChunks)
        assertThrows<WasmRuntimeException> { m.readShort(3 * page - 1) }
    }

    @Test
    fun `両端の4KiBを数えられなければgrowは失敗し、断ったことを知らせる`() {
        val budget = Budget(chunk + table)
        var refused = 0
        val m = WrittenPagesMemory(MemoryLimits(1, 4), budget) { refused++ }
        assertEquals(-1, m.grow(1))
        assertEquals(1, m.pages())
        assertEquals(table, budget.used)
        assertEquals(1, refused)
        // アドレス空間の上限で断ったときは、RAM のせいではないので知らせない
        val wide = WrittenPagesMemory(MemoryLimits(1, 2), Budget(Long.MAX_VALUE)) { refused++ }
        assertEquals(-1, wide.grow(2))
        assertEquals(1, refused)
    }

    @Test
    fun `データセグメントの区画も1回だけ数え、書くと中身を写して使用量は変わらない`() {
        val module = EndiveRuntime().load(TestModules.MEMORY)
        val budget = Budget(Long.MAX_VALUE)
        val config = WasmInstanceConfig.builder()
            .hostFunction("env", "print", module.imports.single().functionType!!) { _, _ -> LongArray(0) }
            .writtenMemoryLimit(4, budget)
            .build()
        module.instantiate(config).use { instance ->
            val memory = instance.memory!!
            assertEquals(1, romChunks(memory))
            assertEquals(0, writtenChunks(memory))
            assertEquals(chunk + table, budget.used)
            assertEquals("hello", String(memory.read(16, 5)))
            memory.writeU8(100, 1)
            memory.writeU8(200, 2)
            assertEquals(1, writtenChunks(memory))
            assertEquals(0, romChunks(memory), "書き換えた区画へ移る")
            assertEquals("hello", String(memory.read(16, 5)))
            assertEquals(chunk + table, budget.used)
        }
        assertEquals(0L, budget.used)
    }

    @Test
    fun `重なるデータセグメントで後のものが書いた0が初期のメモリに残る`() {
        // 16 番地に "hello" を書いた後、18 番地から 3 バイトの 0 を書くセグメント（後のものが勝つ。#413）
        val bytes = WasmBinary().run {
            memory(1)
            data(16, "hello".toByteArray())
            data(18, ByteArray(3))
            build()
        }
        val module = EndiveRuntime().load(bytes)
        val config = WasmInstanceConfig.builder()
            .writtenMemoryLimit(4, Budget(Long.MAX_VALUE))
            .build()
        module.instantiate(config).use { instance ->
            val memory = instance.memory!!
            assertArrayEquals(byteArrayOf('h'.code.toByte(), 'e'.code.toByte(), 0, 0, 0), memory.read(16, 5))
            assertEquals(1, romChunks(memory))
            assertEquals(0, writtenChunks(memory))
        }
    }

    @Test
    fun `ROMのページから写しても中身が合う`() {
        val module = EndiveRuntime().load(TestModules.MEMORY)
        val config = WasmInstanceConfig.builder()
            .hostFunction("env", "print", module.imports.single().functionType!!) { _, _ -> LongArray(0) }
            .writtenMemoryLimit(4, Budget(Long.MAX_VALUE))
            .build()
        module.instantiate(config).use { instance ->
            val raw = instance.memory!!
            // 別の 4 KiB へ写す（写し元は ROM のまま）
            raw.write(chunk + 16, raw.read(16, 5))
            assertEquals("hello", String(raw.read(chunk + 16, 5)))
            assertEquals(1, writtenChunks(raw))
        }
    }

    @Test
    fun `同じ4KiBの中の重なる写しが合う`() {
        val m = WrittenPagesMemory(MemoryLimits(1, 1), Budget(Long.MAX_VALUE))
        m.write(10, "abcdef".toByteArray())
        m.copy(12, 10, 6)
        assertEquals("ababcdef", String(m.readBytes(10, 8)))
    }

    @Test
    fun `ランダムな読み書きがByteBufferMemoryと同じ結果になる`() {
        val rnd = Random(370)
        val pages = 2
        val m = WrittenPagesMemory(MemoryLimits(pages, pages), Budget(Long.MAX_VALUE))
        val ref = ByteBufferMemory(MemoryLimits(pages, pages))
        val size = pages * page
        fun addr(len: Int): Int = if (rnd.nextBoolean()) {
            (rnd.nextInt(1, size / chunk) * chunk + rnd.nextInt(-16, 16)).coerceIn(0, size - len)
        } else {
            rnd.nextInt(0, size - len + 1)
        }
        repeat(20_000) {
            when (rnd.nextInt(9)) {
                0 -> addr(1).let { a -> rnd.nextInt().toByte().let { v -> m.writeByte(a, v); ref.writeByte(a, v) } }
                1 -> addr(2).let { a -> rnd.nextInt().toShort().let { v -> m.writeShort(a, v); ref.writeShort(a, v) } }
                2 -> addr(4).let { a -> rnd.nextInt().let { v -> m.writeI32(a, v); ref.writeI32(a, v) } }
                3 -> addr(8).let { a -> rnd.nextLong().let { v -> m.writeLong(a, v); ref.writeLong(a, v) } }
                4 -> {
                    val len = rnd.nextInt(0, 300)
                    val a = addr(len)
                    val data = if (rnd.nextBoolean()) ByteArray(len) else rnd.nextBytes(len)
                    m.write(a, data)
                    ref.write(a, data)
                }
                5 -> {
                    val len = rnd.nextInt(0, 3 * chunk)
                    val a = addr(len)
                    val v = if (rnd.nextBoolean()) 0 else rnd.nextInt().toByte()
                    m.fill(v, a, a + len)
                    ref.fill(v, a, a + len)
                }
                6 -> {
                    val len = rnd.nextInt(0, 3 * chunk)
                    val src = addr(len)
                    val dest = if (rnd.nextBoolean()) (src + rnd.nextInt(-100, 100)).coerceIn(0, size - len) else addr(len)
                    m.copy(dest, src, len)
                    ref.copy(dest, src, len)
                }
                7 -> addr(8).let { a ->
                    assertEquals(ref.readLong(a), m.readLong(a))
                    assertEquals(ref.readInt(a), m.readInt(a))
                    assertEquals(ref.readShort(a), m.readShort(a))
                    assertEquals(ref.read(a), m.read(a))
                }
                else -> {
                    val len = rnd.nextInt(0, 500)
                    val a = addr(len)
                    assertArrayEquals(ref.readBytes(a, len), m.readBytes(a, len))
                }
            }
        }
        assertArrayEquals(ref.readBytes(0, size), m.readBytes(0, size))
    }

    @Test
    fun `ホストの書き込みが上限を超えたら、OUT_OF_MEMORYのトラップになる`() {
        val module = EndiveRuntime().load(TestModules.MEMORY)
        val config = WasmInstanceConfig.builder()
            .hostFunction("env", "print", module.imports.single().functionType!!) { _, _ -> LongArray(0) }
            .writtenMemoryLimit(4, Budget(chunk + table))
            .build()
        module.instantiate(config).use { instance ->
            val memory = instance.memory!!
            memory.writeI32(0, 1)
            val e = assertThrows<WasmTrapException> { memory.writeI32(chunk, 1) }
            assertEquals(WasmTrapKind.OUT_OF_MEMORY, e.kind)
        }
    }

    @Test
    fun `Luaが書き換えた区画で数えるメモリで動き、上限を超えるとトラップになる`() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")) { "lua.wasm がない" }.use { it.readBytes() }
        val module = EndiveRuntime().load(bytes)
        val ok = TestWasiP1(listOf("lua", "-e", "local t = {} for i = 1, 1000 do t[i] = tostring(i) end print(#t)"))
        module.instantiate(ok.config(module) { writtenMemoryLimit(1024, Budget(Long.MAX_VALUE)) }).use { instance ->
            try {
                instance.call("_start")
            } catch (e: TestWasiP1.Exit) {
                assertEquals(0, e.code, ok.stderr.toString(Charsets.UTF_8))
            }
            assertEquals("1000\n", ok.stdout.toString(Charsets.UTF_8))
            val memory = instance.memory!!
            val written = writtenChunks(memory)
            assertTrue(written in 1 until memory.pages * (page / chunk), "書き換え $written")
        }
        // 初期データ（約 36 KiB。#1265）のほかに 64 KiB では足りない（lua.wasm はトラップで止まる。not enough memory で止まるのは #409）
        val small = TestWasiP1(listOf("lua", "-e", "local t = {} for i = 1, 100000 do t[i] = tostring(i) end"))
        module.instantiate(small.config(module) { writtenMemoryLimit(1024, Budget(96L * 1024)) }).use { instance ->
            val e = assertThrows<WasmTrapException> { instance.call("_start") }
            assertEquals(WasmTrapKind.OUT_OF_MEMORY, e.kind)
        }
    }

    // ---- 区画の表（#753） ----

    @Test
    fun `作るときに最初のページ数の区画の表を数え、閉じると返す`() {
        assertEquals(128L, table, "区画 16 個 × 参照 8 バイト（仮の値。確定は #251）")
        val budget = Budget(Long.MAX_VALUE)
        val m = WrittenPagesMemory(MemoryLimits(3, 8), budget)
        assertEquals(3 * table, budget.used)
        assertEquals(3 * table, m.tableBytes)
        // 区画の数には混ぜない
        assertEquals(0, m.writtenChunks)
        assertEquals(0L, m.countedBytes)
        m.writeByte(0, 1)
        assertEquals(chunk + 3 * table, budget.used)
        m.releaseAll()
        m.releaseAll()
        assertEquals(0L, budget.used)
        // 最初のページが 0 なら表も 0（数えない）
        val empty = Budget(0)
        WrittenPagesMemory(MemoryLimits(0, 1), empty).releaseAll()
        assertEquals(0L, empty.used)
    }

    @Test
    fun `最初の区画の表を数えられなければ、何も数えずにPageTableRefused`() {
        val budget = Budget(2 * table - 1)
        val e = assertThrows<PageTableRefused> { WrittenPagesMemory(MemoryLimits(2, 4), budget) }
        assertTrue("2 ページ" in e.message!!, e.message)
        assertEquals(0L, budget.used)
        // budget がなければ数えない
        assertEquals(0L, WrittenPagesMemory(MemoryLimits(2, 4), null).tableBytes)
    }

    /**
     * [block] が投げた [OutOfMemoryError] を返す。JUnit の assertThrows は OutOfMemoryError を回復できない例外として
     * 投げ直すので、自分で捕まえる（#946）
     */
    private fun catchOutOfMemory(block: () -> Unit): OutOfMemoryError {
        try {
            block()
        } catch (e: OutOfMemoryError) {
            return e
        }
        throw AssertionError("OutOfMemoryError が出なかった")
    }

    /** 区画の表の確保で [failure] を投げる口（#946）。呼ばれた大きさを [sizes] に残す */
    private class FailingTable(val failure: Throwable) : IntFunction<Array<ByteBuffer?>> {
        val sizes = ArrayList<Int>()

        override fun apply(value: Int): Array<ByteBuffer?> {
            sizes += value
            throw failure
        }
    }

    @Test
    fun `数えた後に区画の表の確保がOutOfMemoryErrorで落ちたら、数えた分を返して同じ例外を投げる`() {
        val budget = Budget(Long.MAX_VALUE)
        val failure = OutOfMemoryError("区画の表")
        val factory = FailingTable(failure)
        val e = catchOutOfMemory { WrittenPagesMemory(MemoryLimits(3, 8), budget, tableFactory = factory) }
        assertSame(failure, e, "包まずに投げ直す")
        assertEquals(listOf(3 * 16), factory.sizes, "最初のページ数 × 16 の表を作ろうとした")
        assertEquals(0L, budget.used)
    }

    @Test
    fun `数えた後に区画の表の確保がほかの例外で落ちても、数えた分を返す`() {
        val budget = Budget(Long.MAX_VALUE)
        val failure = IllegalStateException("差し込んだ失敗")
        val e = assertThrows<IllegalStateException> {
            WrittenPagesMemory(MemoryLimits(2, 4), budget, tableFactory = FailingTable(failure))
        }
        assertSame(failure, e)
        assertEquals(0L, budget.used)
    }

    @Test
    fun `数えていないとき（budgetがない・最初のページが0）は、表の確保の失敗で何も返さない`() {
        val noBudget = FailingTable(OutOfMemoryError())
        catchOutOfMemory { WrittenPagesMemory(MemoryLimits(2, 4), null, tableFactory = noBudget) }
        assertEquals(listOf(2 * 16), noBudget.sizes)
        // 最初のページが 0 なら数えないので、返しもしない（返すと Budget の releaseBytes の require(bytes > 0) が落ちて、
        // 元の OutOfMemoryError を隠す。本物の ProcessMemory.releaseBytes と同じ約束）
        val empty = Budget(Long.MAX_VALUE)
        catchOutOfMemory { WrittenPagesMemory(MemoryLimits(0, 1), empty, tableFactory = FailingTable(OutOfMemoryError())) }
        assertEquals(0L, empty.used)
    }

    @Test
    fun `表の確保の口を渡しても、断られたときは呼ばずにPageTableRefused`() {
        val budget = Budget(2 * table - 1)
        val factory = FailingTable(OutOfMemoryError())
        assertThrows<PageTableRefused> { WrittenPagesMemory(MemoryLimits(2, 4), budget, tableFactory = factory) }
        assertTrue(factory.sizes.isEmpty(), "断られたら表を作らない")
        assertEquals(0L, budget.used)
    }

    @Test
    fun `growは端の区画と表を1回で数え、表の分だけ足りなくても増やさずに知らせる`() {
        // 端の区画（2 つ）は入るが、増やす 2 ページの表の分が 1 バイト足りない
        val budget = Budget(table + 2L * chunk + 2 * table - 1)
        var refused = 0
        val m = WrittenPagesMemory(MemoryLimits(1, 4), budget) { refused++ }
        assertEquals(-1, m.grow(2))
        assertEquals(1, refused)
        assertEquals(1, m.pages())
        assertEquals(table, budget.used, "片方だけ数えた状態を残さない")
        assertEquals(0, m.writtenChunks)
        // 1 ページなら入る（端の区画 2 つと表 1 ページ）
        assertEquals(1, m.grow(1))
        assertEquals(2 * table + 2L * chunk, budget.used)
        assertEquals(2 * table, m.tableBytes)
        m.releaseAll()
        assertEquals(0L, budget.used)
    }

    @Test
    fun `閉じた後のgrowとrestorePagesは表を数えない`() {
        val budget = Budget(Long.MAX_VALUE)
        val m = WrittenPagesMemory(MemoryLimits(1, 4), budget)
        m.releaseAll()
        assertEquals(1, m.grow(1))
        assertTrue(m.restorePages(3))
        assertEquals(0L, budget.used)
    }

    @Test
    fun `restorePagesは増やしたページの表だけを数え、生きている間の勘定と戻した後の勘定が合う`() {
        val live = Budget(Long.MAX_VALUE)
        val m = WrittenPagesMemory(MemoryLimits(1, 8), live)
        assertEquals(1, m.grow(3))
        m.writeByte(2 * page, 1)
        val (indices, data) = m.writtenChunkSnapshot()

        val restoredBudget = Budget(Long.MAX_VALUE)
        val r = WrittenPagesMemory(MemoryLimits(1, 8), restoredBudget)
        assertTrue(r.restorePages(m.pages()))
        assertEquals(4 * table, restoredBudget.used, "端の区画は数えず、表だけを数える")
        for ((i, index) in indices.withIndex()) assertTrue(r.restoreChunk(index, data[i]))
        assertEquals(live.used, restoredBudget.used)
        assertEquals(m.tableBytes, r.tableBytes)
        assertEquals(m.writtenChunks, r.writtenChunks)

        // 表の分を断られたら false（何も数えない・大きさも変えない）
        val tight = Budget(table + 2 * table - 1)
        val t = WrittenPagesMemory(MemoryLimits(1, 8), tight)
        assertFalse(t.restorePages(3))
        assertEquals(1, t.pages())
        assertEquals(table, tight.used)
    }

    @Test
    fun `インスタンスを作るときに区画の表を数えられなければWasmLinkExceptionになり、何も残らない`() {
        val module = EndiveRuntime().load(TestModules.MEMORY)
        val budget = Budget(table - 1)
        val config = WasmInstanceConfig.builder()
            .hostFunction("env", "print", module.imports.single().functionType!!) { _, _ -> LongArray(0) }
            .writtenMemoryLimit(4, budget)
            .build()
        val e = assertThrows<WasmLinkException> { module.instantiate(config) }
        assertTrue("区画の表" in e.message!!, e.message)
        assertEquals(0L, budget.used)
    }

    /** [failAt] 回目（1 から）の呼び出しで [failure] を投げ、ほかは普通に作る口（#1015）。[calls] は呼ばれた回数 */
    private class FailAt(val failAt: Int, val failure: Throwable = OutOfMemoryError("差し込んだ失敗")) :
        IntFunction<Array<ByteBuffer?>>,
        Supplier<ByteBuffer> {
        var calls = 0

        private fun step() {
            calls++
            if (calls == failAt) throw failure
        }

        override fun apply(value: Int): Array<ByteBuffer?> {
            step()
            return arrayOfNulls(value)
        }

        override fun get(): ByteBuffer {
            step()
            return ByteBuffer.allocate(WrittenPagesMemory.CHUNK_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        }
    }

    @Test
    fun `growで数えた後に表の確保が落ちたら、数えた分を返して何も変えずに同じ例外を投げる`() {
        val budget = Budget(Long.MAX_VALUE)
        var refused = 0
        val tables = FailAt(2) // 1 回目は作るときの表、2 回目が grow の表
        val m = WrittenPagesMemory(MemoryLimits(1, 8), budget, tableFactory = tables) { refused++ }
        m.writeByte(0, 1)
        val before = budget.used
        val e = catchOutOfMemory { m.grow(2) }
        assertSame(tables.failure, e, "包まずに投げ直す")
        assertEquals(before, budget.used)
        assertEquals(1, m.pages())
        assertEquals(1, m.writtenChunks)
        assertEquals(table, m.tableBytes)
        assertEquals(0, refused, "断ったのではないので知らせない")
        assertEquals(1.toByte(), m.read(0))
        // 口が落ちなくなれば grow できる
        assertEquals(1, m.grow(2))
        assertEquals(3 * table + 3L * chunk, budget.used)
        m.releaseAll()
        assertEquals(0L, budget.used)
    }

    @Test
    fun `growで数えた後に端の区画の確保が落ちても、数えた分を返してページ数を変えない`() {
        for (failAt in 1..2) {
            val budget = Budget(Long.MAX_VALUE)
            val chunks = FailAt(failAt)
            val m = WrittenPagesMemory(MemoryLimits(1, 8), budget, chunkFactory = chunks)
            catchOutOfMemory { m.grow(1) }
            assertEquals(table, budget.used, "$failAt 個目")
            assertEquals(1, m.pages())
            assertEquals(0, m.writtenChunks)
            assertEquals(table, m.tableBytes)
            assertThrows<WasmRuntimeException> { m.read(2 * page - 1) }
            assertEquals(1, m.grow(1))
            assertEquals(2 * table + 2L * chunk, budget.used)
            assertEquals(m.writtenChunks, m.chunkCounts().first)
            m.releaseAll()
            assertEquals(0L, budget.used)
        }
    }

    @Test
    fun `parkWrittenの後のgrowでparkedの伸長が落ちても、数えた分を返して区画の数が合う`() {
        val budget = Budget(Long.MAX_VALUE)
        val tables = FailAt(3) // 作るときの表、grow の表、parked の伸長
        val m = WrittenPagesMemory(MemoryLimits(1, 8), budget, tableFactory = tables)
        m.writeByte(0, 1)
        m.parkWritten()
        val before = budget.used
        catchOutOfMemory { m.grow(1) }
        assertEquals(3, tables.calls)
        assertEquals(before, budget.used)
        assertEquals(1, m.pages())
        assertEquals(1 to 0, m.chunkCounts())
        assertEquals(1, m.writtenChunks)
        // parked の区画は数え直さずに戻る
        m.writeByte(1, 2)
        assertEquals(1 to 1, m.chunkCounts())
        assertEquals(before, budget.used)
        m.releaseAll()
        assertEquals(0L, budget.used)
    }

    @Test
    fun `初めて書いた区画の確保が落ちたら、数えた分を返して区画は元の読み取り専用のまま`() {
        val budget = Budget(Long.MAX_VALUE)
        val chunks = FailAt(1)
        val m = WrittenPagesMemory(MemoryLimits(1, 1), budget, chunkFactory = chunks)
        val e = catchOutOfMemory { m.writeI32(8, 0x12345678) }
        assertSame(chunks.failure, e)
        assertEquals(table, budget.used)
        assertEquals(0, m.writtenChunks)
        assertEquals(0, m.readInt(8))
        assertEquals(0 to 0, m.chunkCounts())
        // 次の書き込みは成功して 1 回だけ数える
        m.writeI32(8, 0x12345678)
        assertEquals(0x12345678, m.readInt(8))
        assertEquals(1, m.writtenChunks)
        assertEquals(table + chunk, budget.used)
        m.releaseAll()
        assertEquals(0L, budget.used)
    }

    @Test
    fun `ROMの区画に初めて書く区画の確保でスタックが尽きても、勘定は変わらず区画はROMのまま`() {
        // #1046・#1265: 確保（写しが始まる前）で StackOverflowError が入っても、ROM として数えた分だけが残る
        val budget = Budget(Long.MAX_VALUE)
        val failure = StackOverflowError("差し込んだ失敗")
        val chunks = FailAt(1, failure)
        val m = WrittenPagesMemory(MemoryLimits(1, 1), budget, chunkFactory = chunks)
        // データセグメント（16 番地に "hello"）で 0 番の区画を ROM にする。ROM の区画の確保は chunkFactory を通らない
        val segment = ActiveDataSegment(0, listOf(Instruction(0, OpCode.I32_CONST, longArrayOf(16))), "hello".toByteArray())
        m.initialize(emptyInstance(), arrayOf(segment))
        assertEquals(1, m.romChunks)
        assertEquals(0, chunks.calls)
        assertEquals(table + chunk, budget.used)
        val e = assertThrows<StackOverflowError> { m.writeByte(100, 1) }
        assertSame(failure, e)
        assertEquals(1, chunks.calls)
        // 区画は読み取り専用の ROM のまま中身が残る
        assertEquals(table + chunk, budget.used)
        assertEquals(1, m.romChunks)
        assertEquals(0, m.writtenChunks)
        assertEquals(0 to 0, m.chunkCounts())
        assertEquals("hello", String(m.readBytes(16, 5)))
        assertEquals(0, m.read(100).toInt())
        // 次の書き込みは成功し、ROM の中身を写して 1 回だけ数える
        m.writeByte(100, 1)
        m.writeByte(200, 2)
        assertEquals(1, m.writtenChunks)
        assertEquals(1 to 1, m.chunkCounts())
        assertEquals("hello", String(m.readBytes(16, 5)))
        assertEquals(1, m.read(100).toInt())
        assertEquals(table + chunk, budget.used)
        m.releaseAll()
        assertEquals(0L, budget.used)
    }

    @Test
    fun `ROMの区画に初めて書く写しが落ちても、勘定は変わらず区画はROMのまま`() {
        // #1046・#1265: 確保は成功し、写しで例外が出ても、ROM として数えた分だけが残る。
        // 確保した区画を読み取り専用にして返すと、写し先の array() が ReadOnlyBufferException を投げる（写しの前段で落ちる）
        val budget = Budget(Long.MAX_VALUE)
        var allocated = 0
        var readOnly = true
        val m = WrittenPagesMemory(
            MemoryLimits(1, 1),
            budget,
            chunkFactory = Supplier {
                allocated++
                val buffer = ByteBuffer.allocate(WrittenPagesMemory.CHUNK_SIZE).order(ByteOrder.LITTLE_ENDIAN)
                if (readOnly) buffer.asReadOnlyBuffer() else buffer
            },
        )
        val segment = ActiveDataSegment(0, listOf(Instruction(0, OpCode.I32_CONST, longArrayOf(16))), "hello".toByteArray())
        m.initialize(emptyInstance(), arrayOf(segment))
        assertEquals(1, m.romChunks)
        assertEquals(0, allocated)
        assertThrows<ReadOnlyBufferException> { m.writeByte(100, 1) }
        assertEquals(1, allocated, "確保までは進んだ（写しで落ちた）")
        assertEquals(table + chunk, budget.used)
        assertEquals(1, m.romChunks)
        assertEquals(0, m.writtenChunks)
        assertEquals(0 to 0, m.chunkCounts())
        assertEquals("hello", String(m.readBytes(16, 5)))
        // 次の書き込みは成功し、ROM の中身を写して 1 回だけ数える
        readOnly = false
        m.writeByte(100, 1)
        assertEquals(1, m.writtenChunks)
        assertEquals("hello", String(m.readBytes(16, 5)))
        assertEquals(table + chunk, budget.used)
        m.releaseAll()
        assertEquals(0L, budget.used)
    }

    /** [offset] 番地に [data] を書く能動データセグメント */
    private fun activeData(offset: Int, data: ByteArray): ActiveDataSegment =
        ActiveDataSegment(0, listOf(Instruction(0, OpCode.I32_CONST, longArrayOf(offset.toLong()))), data)

    @Test
    fun `import したメモリの同じ区画に2つ目のインスタンスがデータを置いても、1つ目のデータが残る`() {
        // #1265: Endive は、メモリを import したインスタンスごとに、渡した包み（#1346）の initialize を呼ぶ（データがなくても空の並びで呼ぶ）
        val budget = Budget(Long.MAX_VALUE)
        val m = WrittenPagesMemory(MemoryLimits(1, 1), budget)
        m.initialize(emptyInstance(), arrayOf(activeData(0, "A".toByteArray()), activeData(chunk, "C".toByteArray())))
        assertEquals(2, m.romChunks)
        ImportedMemory(m).initialize(emptyInstance(), arrayOf(activeData(16, "B".toByteArray()), activeData(2 * chunk, "D".toByteArray())))
        assertEquals(3, m.romChunks, "既にある区画は数え直さず、新しい区画だけを足す")
        ImportedMemory(m).initialize(emptyInstance(), emptyArray())
        assertEquals(3, m.romChunks, "データのないインスタンスで 0 に戻さない")
        for ((addr, c) in listOf(0 to 'A', 16 to 'B', chunk to 'C', 2 * chunk to 'D')) assertEquals(c, m.read(addr).toInt().toChar(), "番地 $addr")
        // 後のインスタンスの 0 は、前のインスタンスのデータを消す（後のものが勝つ。#413 と同じ）
        ImportedMemory(m).initialize(emptyInstance(), arrayOf(activeData(0, ByteArray(1))))
        assertEquals(0, m.read(0).toInt())
        assertEquals('B', m.read(16).toInt().toChar())
        assertEquals(0 to 0, m.chunkCounts(), "初期データの区画は、保存する区画（書き換えた区画）に入らない")
        assertEquals(table + 3L * chunk, budget.used, "同じ区画は 1 回だけ数える")
        m.releaseAll()
        assertEquals(0L, budget.used)
    }

    @Test
    fun `初期データを書く途中で断られるか範囲外なら、その回に数えた分だけを返し、ゼロとROMの区画は変わらない`() {
        // import したメモリの releaseAll は作り手が閉じるまで来ないので、initialize の中で返す。前からある区画の分は残す
        for (existing in listOf(false, true)) {
            val before = table + if (existing) chunk.toLong() else 0L
            // 0 番の区画（existing なら前からある）・1 番・2 番に書くデータ。3 番目の区画が入らない上限と、3 つ目が範囲外のデータ
            val refused = Budget(table + 2L * chunk)
            val outside = Budget(Long.MAX_VALUE)
            for ((budget, lastOffset) in listOf(refused to 2 * chunk, outside to page - 1)) {
                val m = WrittenPagesMemory(MemoryLimits(1, 1), budget)
                if (existing) m.initialize(emptyInstance(), arrayOf(activeData(0, "A".toByteArray())))
                assertEquals(before, budget.used)
                val target = if (existing) ImportedMemory(m) else m
                val segments = arrayOf<DataSegment>(
                    activeData(16, "B".toByteArray()),
                    activeData(chunk, "C".toByteArray()),
                    activeData(lastOffset, "DE".toByteArray()),
                )
                if (budget === refused) {
                    val e = assertThrows<MemoryLimitFailure> { target.initialize(emptyInstance(), segments) }
                    assertTrue("RAM が足りない" in e.message!!, e.message)
                } else {
                    assertThrows<UninstantiableException> { target.initialize(emptyInstance(), segments) }
                }
                assertEquals(before, budget.used)
                assertEquals(if (existing) 1 else 0, m.romChunks)
                assertEquals(if (existing) 'A'.code else 0, m.read(0).toInt())
                assertEquals(0, m.read(16).toInt())
                // その後の書き込みは、普通の書き込みとして数える
                m.writeByte(chunk, 1)
                assertEquals(1, m.writtenChunks)
                assertEquals(before + chunk, budget.used)
                m.releaseAll()
                assertEquals(0L, budget.used)
            }
        }
    }

    @Test
    fun `初期データを書く途中で落ちると、書き換えた区画に直に書いた前のセグメントの分は残る`() {
        // #1265・#1348: 書ける区画と parkWritten した区画には直に書く。捨てるのは、ゼロと ROM の区画に書いた分だけ
        for (parked in listOf(false, true)) {
            val budget = Budget(Long.MAX_VALUE)
            val m = WrittenPagesMemory(MemoryLimits(1, 1), budget)
            m.writeByte(0, 1)
            if (parked) m.parkWritten()
            val segments = arrayOf<DataSegment>(
                activeData(16, "B".toByteArray()),
                activeData(chunk, "C".toByteArray()),
                activeData(page - 1, "DE".toByteArray()),
            )
            assertThrows<UninstantiableException> { ImportedMemory(m).initialize(emptyInstance(), segments) }
            assertEquals('B', m.read(16).toInt().toChar(), "書き換えた区画（parked=$parked）")
            assertEquals(0, m.read(chunk).toInt(), "ゼロの区画")
            assertEquals(1 to 1, m.chunkCounts())
            assertEquals(table + chunk, budget.used)
            m.releaseAll()
            assertEquals(0L, budget.used)
        }
    }

    @Test
    fun `ゼロとROMの区画が混ざるcommitRangeが途中で落ちても、表と勘定が合う`() {
        // 0・2 番が ROM、1・3 番がゼロ。failAt 個目の確保で落とす
        for (failAt in 1..4) {
            val budget = Budget(Long.MAX_VALUE)
            val m = WrittenPagesMemory(MemoryLimits(1, 1), budget, chunkFactory = FailAt(failAt))
            m.initialize(emptyInstance(), arrayOf(activeData(0, "A".toByteArray()), activeData(2 * chunk, "C".toByteArray())))
            assertEquals(table + 2L * chunk, budget.used)
            catchOutOfMemory { m.commitRange(0, 4 * chunk, 0) }
            val installed = failAt - 1
            assertEquals(installed, m.writtenChunks, "$failAt 個目")
            assertEquals(2 - (installed + 1) / 2, m.romChunks, "$failAt 個目")
            assertEquals(installed to installed, m.chunkCounts())
            assertEquals(table + (m.romChunks + m.writtenChunks) * chunk, budget.used)
            // し直すと、ゼロの区画の残りだけを数える
            assertTrue(m.commitRange(0, 4 * chunk, 0))
            assertEquals(4, m.writtenChunks)
            assertEquals(0, m.romChunks)
            assertEquals(table + 4L * chunk, budget.used)
            assertEquals('A', m.read(0).toInt().toChar())
            assertEquals('C', m.read(2 * chunk).toInt().toChar())
            m.releaseAll()
            assertEquals(0L, budget.used)
        }
    }

    @Test
    fun `restoreChunkはROMの区画を数えずに引き継ぎ、ゼロの区画の確保が落ちたら数えた分を返す`() {
        val budget = Budget(table + 2L * chunk)
        val chunks = FailAt(1)
        val m = WrittenPagesMemory(MemoryLimits(1, 1), budget, chunkFactory = chunks)
        m.initialize(emptyInstance(), arrayOf(activeData(0, "A".toByteArray())))
        catchOutOfMemory { m.restoreChunk(1, ByteArray(chunk) { 7 }) }
        assertEquals(table + chunk, budget.used)
        assertEquals(0, m.writtenChunks)
        assertTrue(m.restoreChunk(0, ByteArray(chunk) { 5 }))
        assertEquals(table + chunk, budget.used)
        assertEquals(0 to 1, m.romChunks to m.writtenChunks)
        assertEquals(5, m.read(0).toInt())
        assertTrue(m.restoreChunk(1, ByteArray(chunk) { 7 }))
        assertFalse(m.restoreChunk(2, ByteArray(chunk) { 9 }), "上限")
        // 書き換えた区画（parkWritten したものも）は、中身だけが変わる
        m.parkWritten()
        assertTrue(m.restoreChunk(1, ByteArray(chunk) { 8 }))
        assertEquals(8, m.read(chunk).toInt())
        assertEquals(2 to 1, m.chunkCounts())
        assertEquals(table + 2L * chunk, budget.used)
        m.releaseAll()
        assertEquals(0L, budget.used)
    }

    /** データセグメントの定数式（i32.const）を評価するためだけの、何もないモジュールのインスタンス */
    private fun emptyInstance(): Instance =
        Instance.builder(Parser.parse(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00))).build()

    @Test
    fun `commitRangeの途中で区画の確保が落ちたら、入れた区画だけを数えに入れて残りを返す`() {
        val budget = Budget(Long.MAX_VALUE)
        val chunks = FailAt(3)
        val m = WrittenPagesMemory(MemoryLimits(1, 1), budget, chunkFactory = chunks)
        val e = catchOutOfMemory { m.commitRange(0, 5 * chunk, 0) }
        assertSame(chunks.failure, e)
        assertEquals(2, m.writtenChunks, "入れ終えた 2 区画")
        assertEquals(table + 2L * chunk, budget.used)
        assertEquals(m.writtenChunks to m.writtenChunks, m.chunkCounts())
        assertEquals(m.writtenChunks, m.writtenChunkSnapshot().first.size)
        // し直すと残りだけを数える
        assertTrue(m.commitRange(0, 5 * chunk, 0))
        assertEquals(5, m.writtenChunks)
        assertEquals(table + 5L * chunk, budget.used)
        m.releaseAll()
        assertEquals(0L, budget.used)
    }

    @Test
    fun `commitRangeの1個目の確保が落ちたら、全部返す`() {
        val budget = Budget(Long.MAX_VALUE)
        val failure = IllegalStateException("差し込んだ失敗")
        val m = WrittenPagesMemory(MemoryLimits(1, 1), budget, chunkFactory = FailAt(1, failure))
        val e = assertThrows<IllegalStateException> { m.commitRange(0, 3 * chunk, 0) }
        assertSame(failure, e, "OutOfMemoryError 以外も包まずに投げ直す")
        assertEquals(0, m.writtenChunks)
        assertEquals(table, budget.used)
        assertEquals(0 to 0, m.chunkCounts())
    }

    @Test
    fun `parkWrittenした区画が混ざるcommitRangeが途中で落ちても、数え直さずに整合する`() {
        val budget = Budget(Long.MAX_VALUE)
        val chunks = FailAt(3) // 1 回目は書き込み、2 回目は commitRange の 1 番の区画（0 番は parked から戻すだけ）
        val m = WrittenPagesMemory(MemoryLimits(1, 1), budget, chunkFactory = chunks)
        m.writeByte(0, 7)
        m.parkWritten()
        catchOutOfMemory { m.commitRange(0, 4 * chunk, 0) }
        assertEquals(2, m.writtenChunks, "parked の 0 番と、入れた 1 番")
        assertEquals(table + 2L * chunk, budget.used)
        assertEquals(2, m.chunkCounts().first)
        assertEquals(7.toByte(), m.read(0))
        m.releaseAll()
        assertEquals(0L, budget.used)
    }

    @Test
    fun `数えていないとき（budgetがない・閉じた後）は、確保の失敗で何も返さない`() {
        val noBudget = WrittenPagesMemory(MemoryLimits(1, 4), null, chunkFactory = FailAt(1))
        catchOutOfMemory { noBudget.grow(1) }
        assertEquals(1, noBudget.pages())
        assertEquals(0, noBudget.writtenChunks)

        val budget = Budget(Long.MAX_VALUE)
        val closed = WrittenPagesMemory(MemoryLimits(1, 4), budget, chunkFactory = FailAt(1))
        closed.releaseAll()
        catchOutOfMemory { closed.grow(1) }
        assertEquals(0L, budget.used)

        val closedWrite = WrittenPagesMemory(MemoryLimits(1, 4), budget, chunkFactory = FailAt(1))
        closedWrite.releaseAll()
        catchOutOfMemory { closedWrite.writeByte(0, 1) }
        assertEquals(0L, budget.used)

        val closedRange = WrittenPagesMemory(MemoryLimits(1, 4), budget, chunkFactory = FailAt(2))
        closedRange.releaseAll()
        catchOutOfMemory { closedRange.commitRange(0, 3 * chunk, 0) }
        assertEquals(0, closedRange.writtenChunks)
        assertEquals(0L, budget.used)
    }

    @Test
    fun `budgetがなく閉じていないとき、初めて書いた区画の確保が落ちても、表と数えた区画が合ったまま元の例外が出る`() {
        val chunks = FailAt(1)
        val m = WrittenPagesMemory(MemoryLimits(1, 1), null, chunkFactory = chunks)
        val e = catchOutOfMemory { m.writeI32(8, 0x12345678) }
        assertSame(chunks.failure, e, "null の budget に触らず、包まずに投げ直す")
        assertEquals(0, m.writtenChunks)
        assertEquals(0 to 0, m.chunkCounts())
        assertEquals(0, m.writtenChunkSnapshot().first.size)
        assertEquals(0, m.readInt(8))
        // 次の書き込みは成功して 1 回だけ数える
        m.writeI32(8, 0x12345678)
        assertEquals(0x12345678, m.readInt(8))
        assertEquals(1, m.writtenChunks)
        assertEquals(1 to 1, m.chunkCounts())
        m.releaseAll()
    }

    @Test
    fun `budgetがなく閉じていないとき、commitRangeの途中で確保が落ちたら、入れた区画だけを数えに入れて元の例外が出る`() {
        val chunks = FailAt(3)
        val m = WrittenPagesMemory(MemoryLimits(1, 1), null, chunkFactory = chunks)
        val e = catchOutOfMemory { m.commitRange(0, 5 * chunk, 0) }
        assertSame(chunks.failure, e, "null の budget に触らず、包まずに投げ直す")
        assertEquals(2, m.writtenChunks, "入れ終えた 2 区画")
        assertEquals(m.writtenChunks to m.writtenChunks, m.chunkCounts())
        assertEquals(m.writtenChunks, m.writtenChunkSnapshot().first.size)
        // し直すと残りだけを数える
        assertTrue(m.commitRange(0, 5 * chunk, 0))
        assertEquals(5, m.writtenChunks)
        assertEquals(5 to 5, m.chunkCounts())
        assertEquals(5, m.writtenChunkSnapshot().first.size)
        m.releaseAll()
    }
}
