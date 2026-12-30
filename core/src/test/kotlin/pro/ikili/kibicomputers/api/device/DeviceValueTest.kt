package pro.ikili.kibicomputers.api.device

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.device.BadArgumentsException
import pro.ikili.kibicomputers.core.device.DeviceLimits

/** デバイスの値（#65・#1293）: 値と種類、取り出し、写し、配列と表 */
class DeviceValueTest {
    @Test
    fun `値はそれぞれの種類になり、同じ種類の取り出しだけが通る`() {
        val values = listOf(
            DeviceValue.none() to DeviceValue.Type.NONE,
            DeviceValue.of(-3L) to DeviceValue.Type.INTEGER,
            DeviceValue.of(2.5) to DeviceValue.Type.FLOAT,
            DeviceValue.of(true) to DeviceValue.Type.BOOLEAN,
            DeviceValue.of("hé") to DeviceValue.Type.TEXT,
            DeviceValue.of(byteArrayOf(1, 2)) to DeviceValue.Type.BYTES,
            DeviceValue.of(listOf(DeviceValue.of(1))) to DeviceValue.Type.ARRAY,
            table("a" to DeviceValue.of(1)) to DeviceValue.Type.TABLE,
        )
        for ((v, t) in values) assertEquals(t, v.type, "$v")
        assertEquals(DeviceValue.Type.entries.toSet(), values.map { it.second }.toSet())
        assertEquals(-3L, DeviceValue.of(-3L).asLong())
        assertEquals(2.5, DeviceValue.of(2.5).asDouble())
        assertTrue(DeviceValue.of(true).asBoolean())
        assertEquals("hé", DeviceValue.of("hé").asText())
        assertArrayEquals(byteArrayOf(1, 2), DeviceValue.of(byteArrayOf(1, 2)).asBytes())
        // 種類が違えば投げる（整数を浮動小数としては読まない）
        assertThrows<IllegalStateException> { DeviceValue.of(1L).asDouble() }
        assertThrows<IllegalStateException> { DeviceValue.of(1.0).asLong() }
        assertThrows<IllegalStateException> { DeviceValue.none().asText() }
        assertThrows<IllegalStateException> { DeviceValue.of("x").asBytes() }
        assertThrows<IllegalStateException> { DeviceValue.of(byteArrayOf()).asBoolean() }
        assertThrows<IllegalStateException> { DeviceValue.of("x").asList() }
        assertThrows<IllegalStateException> { DeviceValue.none().asTable() }
        assertThrows<IllegalStateException> { table("a" to DeviceValue.of(1)).asList() }
    }

    private fun table(vararg entries: Pair<Any, DeviceValue>): DeviceValue {
        val b = DeviceTable.builder()
        for ((k, v) in entries) if (k is String) b.put(k, v) else b.put((k as Number).toLong(), v)
        return DeviceValue.of(b.build())
    }

    private fun ints(vararg v: Long) = DeviceValue.of(v.map { DeviceValue.of(it) })

    @Test
    fun `配列は写しを持ち、変えられない並びで読め、nullの要素を断る`() {
        val source = arrayListOf(DeviceValue.of(1), DeviceValue.of("a"))
        val array = DeviceValue.of(source)
        source[0] = DeviceValue.of(9)
        source.clear()
        assertEquals(listOf(DeviceValue.of(1), DeviceValue.of("a")), array.asList())
        assertThrows<UnsupportedOperationException> { (array.asList() as MutableList<DeviceValue>)[0] = DeviceValue.none() }
        @Suppress("UNCHECKED_CAST")
        assertThrows<NullPointerException> { DeviceValue.of(listOf(DeviceValue.of(1), null) as List<DeviceValue>) }
    }

    @Test
    fun `キーが1からnの表と空の表は配列と同じ値で、どちらも表として読める`() {
        assertEquals(ints(10, 20), table(2 to DeviceValue.of(20), 1 to DeviceValue.of(10)))
        assertEquals(DeviceValue.Type.ARRAY, table(1 to DeviceValue.of(10)).type)
        assertEquals(DeviceValue.of(emptyList()), table())
        assertEquals(DeviceValue.of(emptyList()).hashCode(), table().hashCode())
        for (keys in listOf(listOf(1, 3), listOf(0, 1), listOf(2, 3), listOf(-1, 1))) {
            assertEquals(DeviceValue.Type.TABLE, table(*keys.map { it to DeviceValue.none() }.toTypedArray()).type, "$keys")
        }
        assertEquals(DeviceValue.Type.TABLE, table(1 to DeviceValue.none(), "a" to DeviceValue.none()).type)
        // 配列は、キーが 1..n の表に見える
        val t = ints(10, 20).asTable()
        assertEquals(2, t.size())
        assertEquals(listOf(DeviceValue.none(), DeviceValue.of(10), DeviceValue.of(20), DeviceValue.none()), (0L..3L).map { t.get(it) })
        assertEquals(DeviceValue.none(), t.get("1"))
        assertEquals(listOf(DeviceValue.of(1), DeviceValue.of(2)), t.keys())
        assertEquals(ints(10, 20), DeviceValue.of(t))
    }

    @Test
    fun `表は順番によらず等しく、整数の1と文字列の1は別のキーで、同じキーは後のものになる`() {
        val a = table("x" to DeviceValue.of(1), "y" to DeviceValue.of(2), 7 to DeviceValue.of(3))
        val b = table(7 to DeviceValue.of(3), "y" to DeviceValue.of(2), "x" to DeviceValue.of(1))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertEquals(a.asTable(), b.asTable())
        assertNotEquals(a, table("x" to DeviceValue.of(1), "y" to DeviceValue.of(2), 7 to DeviceValue.of(4)))
        val both = table(1 to DeviceValue.of("int"), "1" to DeviceValue.of("text")).asTable()
        assertEquals("int", both.get(1).asText())
        assertEquals("text", both.get("1").asText())
        val replaced = table("b" to DeviceValue.of(0), "a" to DeviceValue.of(1), "b" to DeviceValue.of(2), "a" to DeviceValue.of(3)).asTable()
        assertEquals(2, replaced.size())
        assertEquals(listOf(3L, 2L), listOf(replaced.get("a").asLong(), replaced.get("b").asLong()))
        // 作った後に足しても、作った表は変わらない
        val builder = DeviceTable.builder().put("a", DeviceValue.of(1))
        val first = builder.build()
        assertEquals(2, builder.put("b", DeviceValue.of(2)).build().size())
        assertEquals(1, first.size())
        assertThrows<UnsupportedOperationException> { (first.keys() as MutableList<DeviceValue>)[0] = DeviceValue.none() }
    }

    @Test
    fun `対になっていないサロゲートのキーはハテナにそろい、正しい対は変わらない`() {
        val t = DeviceTable.builder().put("\uD800", DeviceValue.of(1)).put("\uD801", DeviceValue.of(2)).put("?", DeviceValue.of(3)).build()
        assertEquals(1, t.size())
        for (key in listOf("\uD800", "\uD801", "\uDC00", "?")) assertEquals(DeviceValue.of(3), t.get(key))
        assertEquals(listOf(DeviceValue.of("?")), t.keys())
        val emoji = "\uD83D\uDE00"
        val pair = DeviceTable.builder().put(emoji, DeviceValue.of(1)).put("a\uDC00\uD83D\uDE00\uD83D", DeviceValue.of(2)).build()
        assertEquals(setOf(DeviceValue.of(emoji), DeviceValue.of("a?\uD83D\uDE00?")), pair.keys().toSet())
        // 値の text は、渡した文字列のまま
        assertEquals("\uD800", DeviceValue.of("\uD800").asText())
        val plain = "plain\uD83D\uDE00"
        assertSame(plain, wellFormedText(plain))
    }

    @Test
    fun `総数と段と中身は作るときに飽和して数え、同じ値の深い入れ子でもたどらない`() {
        val huge = (1..40).fold(DeviceValue.of("xx")) { v, _ -> DeviceValue.of(listOf(v, v, v, v)) }
        assertEquals(Int.MAX_VALUE, huge.totalValues())
        assertEquals(40, huge.depth())
        assertTrue(huge.payloadBytes() > DeviceLimits.MAX_PAYLOAD_BYTES)
        assertFalse(DeviceLimits.fits(listOf(huge)))
        assertEquals("array(4)", huge.toString())
        assertEquals(huge.hashCode(), huge.hashCode())
        val t = table("ab" to DeviceValue.of("c"), 5 to ints(1, 2))
        assertEquals(1 + 2 + 1 + 3, t.totalValues())
        assertEquals(2, t.depth())
        assertEquals(3L, t.payloadBytes())
        assertEquals("table(2)", t.toString())
    }

    @Test
    fun `引数のgetListは配列だけを、getTableは両方を受ける`() {
        val sparse = table(1 to DeviceValue.of(1), 3 to DeviceValue.of(3))
        val args = DeviceArguments(listOf(ints(1, 2), sparse, DeviceValue.of(1)))
        assertEquals(3, args.size())
        assertEquals(listOf(DeviceValue.of(1), DeviceValue.of(2)), args.getList(0))
        assertThrows<UnsupportedOperationException> { (args.getList(0) as MutableList<DeviceValue>).clear() }
        assertEquals(2L, args.getTable(0).get(2).asLong())
        assertEquals(3L, args.getTable(1).get(3).asLong())
        assertEquals("argument #2: array expected, got table", assertThrows<BadArgumentsException> { args.getList(1) }.message)
        assertEquals("argument #3: table expected, got integer", assertThrows<BadArgumentsException> { args.getTable(2) }.message)
        assertEquals("argument #4: table expected, got nothing", assertThrows<BadArgumentsException> { args.getTable(3) }.message)
    }

    @Test
    fun `バイト列は作るときと取り出すときに写す`() {
        val raw = byteArrayOf(1, 2, 3)
        val v = DeviceValue.of(raw)
        raw[0] = 9
        assertArrayEquals(byteArrayOf(1, 2, 3), v.asBytes())
        v.asBytes()[1] = 9
        assertArrayEquals(byteArrayOf(1, 2, 3), v.asBytes())
    }

    @Test
    fun `等しさは種類と中身で比べる`() {
        assertEquals(DeviceValue.of(1L), DeviceValue.of(1L))
        assertNotEquals(DeviceValue.of(1L), DeviceValue.of(1.0))
        assertEquals(DeviceValue.of(byteArrayOf(1)), DeviceValue.of(byteArrayOf(1)))
        assertEquals(DeviceValue.of(byteArrayOf(1)).hashCode(), DeviceValue.of(byteArrayOf(1)).hashCode())
        assertEquals(DeviceValue.of(Double.NaN), DeviceValue.of(Double.NaN))
        assertNotEquals(DeviceValue.of(0.0), DeviceValue.of(-0.0))
        assertEquals(DeviceValue.none(), DeviceValue.none())
        assertFalse(DeviceValue.of("a") == DeviceValue.of(byteArrayOf('a'.code.toByte())))
    }
}

/** 引数の並び（#65）: 範囲外、取り出しの失敗 */
class DeviceArgumentsTest {
    private val args = DeviceArguments(
        listOf(DeviceValue.of(7L), DeviceValue.of(1.5), DeviceValue.of(false), DeviceValue.of("t"), DeviceValue.of(byteArrayOf(4)), DeviceValue.none()),
    )

    @Test
    fun `取り出しは種類が合えば値を返す`() {
        assertEquals(6, args.size())
        assertEquals(7L, args.getLong(0))
        assertEquals(1.5, args.getDouble(1))
        assertFalse(args.getBoolean(2))
        assertEquals("t", args.getText(3))
        assertArrayEquals(byteArrayOf(4), args.getBytes(4))
        assertTrue(args.isNone(5))
    }

    @Test
    fun `getDoubleは整数も受ける`() {
        assertEquals(7.0, args.getDouble(0))
        assertThrows<DeviceException> { args.getDouble(3) }
    }

    @Test
    fun `範囲外はnoneで、isNoneはtrue、取り出しは引数の誤りを投げる`() {
        assertEquals(DeviceValue.none(), args.get(6))
        assertEquals(DeviceValue.none(), args.get(-1))
        assertTrue(args.isNone(100))
        val e = assertThrows<DeviceException> { args.getLong(6) }
        assertTrue(e is BadArgumentsException, "カーネルが bad-arguments に変える型")
        assertEquals("argument #7: integer expected, got nothing", e.message)
        val wrong = assertThrows<DeviceException> { args.getText(0) }
        assertEquals("argument #1: text expected, got integer", wrong.message)
        assertFalse(args.isNone(0))
    }
}

/** メソッドの表（#65）: 名前の規則、重複、登録した順 */
class DeviceMethodsTest {
    private val handler = DeviceMethodHandler { _, _ -> emptyArray() }

    @Test
    fun `名前は登録した順で、メインスレッドと直接を区別して持つ`() {
        val m = DeviceMethods.builder().mainThread("b", handler).direct("a-1_x", handler).build()
        assertEquals(listOf("b", "a-1_x"), m.names)
        assertTrue(m.find("b")!!.mainThread)
        assertFalse(m.find("a-1_x")!!.mainThread)
        assertEquals(null, m.find("c"))
        assertTrue(DeviceMethods.empty().names.isEmpty())
        assertTrue(DeviceMethods.builder().build().names.isEmpty())
    }

    @Test
    fun `名前の重複と規則に合わない名前は拒む`() {
        val b = DeviceMethods.builder().direct("x", handler)
        assertThrows<IllegalArgumentException> { b.mainThread("x", handler) }
        for (bad in listOf("", "X", "1a", "-a", "a b", "a.b", "a:b", "ä", "a".repeat(65))) {
            assertThrows<IllegalArgumentException>(bad) { DeviceMethods.builder().direct(bad, handler) }
        }
        DeviceMethods.builder().direct("a".repeat(64), handler).build()
    }
}
