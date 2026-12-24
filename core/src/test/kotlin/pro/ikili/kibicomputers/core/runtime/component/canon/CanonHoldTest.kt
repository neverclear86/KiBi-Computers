package pro.ikili.kibicomputers.core.runtime.component.canon

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.fail
import pro.ikili.kibicomputers.core.runtime.FakeMemory
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmTrapKind
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonStringEncoding.LATIN1_UTF16
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonStringEncoding.UTF16
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonStringEncoding.UTF8
import pro.ikili.kibicomputers.core.testing.HeapHistogram

/** lift した値の見積もりと予約（#1269）: 刻みと境目、断ったとき、見積もりが実測のヒープを下回らないこと */
class CanonHoldTest {
    /** 予約の口。[limit] まで予約できる */
    private class Account(private val limit: Long = Long.MAX_VALUE) {
        var used = 0L
        var calls = 0
        val hold = CanonHold(
            tryReserve = { bytes ->
                calls++
                (bytes <= limit - used).also { if (it) used += bytes }
            },
            release = { bytes ->
                calls++
                used -= bytes
            },
        )
    }

    private val kib = 1024L

    @Test
    fun `64 KiB の list に包む値を足しても勘定に触らず、超えたら 64 KiB を引いた残りを 64 KiB 刻みで予約する`() {
        val a = Account()
        a.hold.addHostValue(CanonValue.ok(CanonValue.Bytes(ByteArray(64 * 1024))))
        a.hold.releaseTo(0)
        assertEquals(0, a.calls)

        a.hold.addBytes(64 * kib + 4 * kib)
        assertEquals(0, a.calls)
        a.hold.addBytes(1)
        assertEquals(64 * kib, a.used)
        a.hold.addBytes(60 * kib - 1)
        assertEquals(1, a.calls, "刻みの中では勘定に触らない")
        a.hold.addBytes(1)
        assertEquals(128 * kib, a.used)
    }

    @Test
    fun `印まで戻すと、要らなくなった分だけ返す`() {
        val a = Account()
        a.hold.addBytes(200 * kib)
        val mark = a.hold.mark()
        val outer = a.used
        a.hold.addBytes(500 * kib)
        assertTrue(a.used > outer)
        a.hold.releaseTo(mark)
        assertEquals(outer, a.used)
        // 先に予約しただけで値を足していない分も返る
        a.hold.reserveAhead(10_000)
        assertTrue(a.used > outer)
        a.hold.releaseTo(mark)
        assertEquals(outer, a.used)
        a.hold.releaseTo(0)
        assertEquals(0L, a.used)
        assertEquals(0L, a.hold.reservedBytes)
    }

    @Test
    fun `予約できなければメモリ不足のトラップで、大きな配列を作る前に断る`() {
        val a = Account(limit = 128 * kib)
        val memory = FakeMemory(1)
        val cx = canonContext(memory, budget = CanonBudget(hold = a.hold))
        val e = assertThrows<WasmTrapException> { CanonAbi.loadList(cx, 0, 10_000, CanonType.U32) }
        assertEquals(WasmTrapKind.OUT_OF_MEMORY, e.kind)
        assertEquals(0L, cx.budget.usedValues, "要素を 1 つも作らないうちに断る")
        a.hold.releaseTo(0)
        assertEquals(0L, a.used)
    }

    @Test
    fun `lower は見積もりに足さず、燃料と予算に使う数は変わらない`() {
        val memory = FakeMemory(4)
        val a = Account()
        val withHold = canonContext(memory, budget = CanonBudget(hold = a.hold))
        val without = canonContext(memory)
        val type = CanonType.ListOf(CanonType.Str)
        for (cx in listOf(withHold, without)) {
            val v = CanonAbi.loadList(cx, 0x8000, 100, CanonType.Str)
            val held = a.hold.estimatedBytes
            CanonAbi.storeList(cx, v, type)
            assertEquals(held, a.hold.estimatedBytes)
        }
        assertNull(without.budget.hold)
        assertEquals(without.budget.usedBytes, withHold.budget.usedBytes)
        assertEquals(without.budget.usedValues, withHold.budget.usedValues)
    }

    /**
     * [lift] で値を作り、[lower] が呼ぶ realloc のたびに、生きているオブジェクトの増分を測って見積もりと比べる
     * （realloc はゲストのコードで、戻らずに値を持たせ続けられる。変換した配列が残っていれば、ここで見積もりを超える）。
     * 測るのは JVM 全体の差なので、ほかのオブジェクトの増減（前のテストが残したスレッドやキャッシュ）も混ざる。外れたら測り直し、
     * [ATTEMPTS] 回とも外れたら落とす（見積もりの誤りは、測り直しても外れる）
     */
    private fun assertCovers(
        label: String,
        memory: FakeMemory,
        from: CanonStringEncoding = UTF8,
        to: CanonStringEncoding = UTF8,
        lift: (CanonContext) -> CanonValue,
        lower: (CanonContext, CanonValue) -> Unit,
    ) {
        val failures = ArrayList<String>()
        repeat(ATTEMPTS) {
            val (estimate, measured) = measure(memory, from, to, lift, lower)
            println("#1269 $label: 見積もり $estimate バイト、realloc ごとの実測 $measured")
            assertTrue(measured.isNotEmpty())
            // 上は実測が見積もりを超えた、下は測れていない
            if (measured.all { it <= estimate + NOISE && it >= estimate / 8 }) return
            failures += "見積もり $estimate、実測 $measured"
        }
        fail("$label: 実測が見積もりを超えたか、測れていない（$failures）")
    }

    /** 1 回分の見積もりと、realloc ごとの実測。値はここから返ると手放される */
    private fun measure(
        memory: FakeMemory,
        from: CanonStringEncoding,
        to: CanonStringEncoding,
        lift: (CanonContext) -> CanonValue,
        lower: (CanonContext, CanonValue) -> Unit,
    ): Pair<Long, List<Long>> {
        val a = Account()
        val before = HeapHistogram.liveBytes()
        val v = lift(CanonContext(memory, from, null, budget = CanonBudget(hold = a.hold)))
        val measured = ArrayList<Long>()
        val realloc = CanonRealloc { _, _, _, _ ->
            measured += HeapHistogram.liveBytes() - before
            DESTINATION
        }
        lower(CanonContext(memory, to, realloc), v)
        return a.hold.estimatedBytes to measured
    }

    @Test
    fun `見積もりは、realloc の間に生きている値の実測を下回らない（tuple と u32）`() {
        val memory = FakeMemory(PAGES)
        HeapHistogram.liveBytes() // 測る道具そのもののクラスを先に読んでおく
        var tuple: CanonType = CanonType.U8
        repeat(90) { tuple = CanonType.Tuple(listOf(tuple)) }
        for ((label, element, count) in listOf(Triple("tuple 90 段", tuple, 2_000), Triple("u32", CanonType.U32, 100_000))) {
            assertCovers(
                label,
                memory,
                lift = { CanonAbi.loadList(it, 0, count, element) },
                lower = { cx, v -> CanonAbi.storeList(cx, v, CanonType.ListOf(element)) },
            )
        }
    }

    @Test
    fun `見積もりは、realloc の間に生きている値の実測を下回らない（文字列のどの符号化の組でも）`() {
        val memory = FakeMemory(PAGES)
        HeapHistogram.liveBytes()
        val n = 512 * 1024
        // 最後の 1 文字だけが ASCII でない（latin1 に収まるもの・収まらないもの）。String は後のほうで 1 文字 2 バイトになる
        for (last in listOf("a", "é", "あ")) {
            val text = "a".repeat(n) + last
            for (from in CanonStringEncoding.entries) {
                val wide = from == UTF16 || (from == LATIN1_UTF16 && last == "あ")
                val bytes = text.toByteArray(if (from == UTF8) Charsets.UTF_8 else if (wide) Charsets.UTF_16LE else Charsets.ISO_8859_1)
                memory.write(0, bytes)
                val units = if (wide) bytes.size / 2 else bytes.size
                val tagged = if (from == LATIN1_UTF16 && wide) (units.toLong() or CanonLimits.UTF16_TAG).toInt() else units
                for (to in CanonStringEncoding.entries) {
                    assertCovers(
                        "$from → $to（最後が $last）",
                        memory,
                        from,
                        to,
                        lift = { CanonStrings.load(it, 0, tagged) },
                        lower = { cx, v -> CanonStrings.store(cx, v as CanonValue.Str) },
                    )
                }
            }
        }
    }

    private companion object {
        /** 線形メモリの大きさ。[DESTINATION] より前に元の値、後ろに写し先を置く */
        const val PAGES = 80

        /** realloc がいつも返す場所 */
        const val DESTINATION = 2 shl 20

        /** 測る道具とほかのスレッドの揺れ */
        const val NOISE = 128L * 1024

        /** 周りの揺れで外れたときに測り直す回数（最初の 1 回を含む） */
        const val ATTEMPTS = 3
    }
}
