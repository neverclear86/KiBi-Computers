package pro.ikili.kibicomputers.core.wasi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.api.device.DeviceTable
import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.core.device.CallResult
import pro.ikili.kibicomputers.core.device.DeviceLimits
import pro.ikili.kibicomputers.core.device.DeviceValueCodec
import pro.ikili.kibicomputers.core.kernel.event.EventBatch
import pro.ikili.kibicomputers.core.kernel.event.KernelEvent
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.runtime.FakeMemory
import pro.ikili.kibicomputers.core.runtime.HostWork
import pro.ikili.kibicomputers.core.runtime.WasmMemory
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonValue
import pro.ikili.kibicomputers.core.wasi.p1.P1Canonical
import pro.ikili.kibicomputers.core.wasi.p2.KibiP2
import pro.ikili.kibicomputers.core.wasi.p2.KibiP2Device

/** 平らな `list<value>` の読み書き（#1293）。同じ入力を p1（線形メモリ）と p2（`CanonValue`）に渡し、同じ値か同じ誤りになることを確かめる */
class DeviceValueLiftTest {
    /** 平らな並びの 1 個。[number] は整数か見出しの数、[text] は text・bytes の中身 */
    private class Flat(val tag: Int, val number: Long = 0, val text: String = "")

    private val none = Flat(DeviceValueCodec.NONE)
    private fun int(v: Long) = Flat(DeviceValueCodec.INTEGER, v)
    private fun text(s: String) = Flat(DeviceValueCodec.TEXT, text = s)
    private fun array(n: Long) = Flat(DeviceValueCodec.ARRAY, n)
    private fun table(n: Long) = Flat(DeviceValueCodec.TABLE, n)

    /** 値の並びか、断った errno */
    private fun outcome(block: () -> List<DeviceValue>): Any = try {
        block()
    } catch (e: FsException) {
        e.errno
    }

    private fun p1(flat: List<Flat>): Any = outcome {
        val m = FakeMemory(4)
        var content = 0x10000
        for ((i, f) in flat.withIndex()) {
            val at = 0x200 + i * P1Canonical.VALUE_SIZE
            m.writeU8(at, f.tag)
            when (f.tag) {
                DeviceValueCodec.TEXT, DeviceValueCodec.BYTES -> {
                    val bytes = f.text.toByteArray()
                    m.write(content, bytes)
                    m.writeI32(at + 8, content)
                    m.writeI32(at + 12, bytes.size)
                    content += bytes.size
                }
                DeviceValueCodec.ARRAY, DeviceValueCodec.TABLE -> m.writeI32(at + 8, f.number.toInt())
                DeviceValueCodec.BOOLEAN -> m.writeU8(at + 8, f.number.toInt())
                else -> m.writeI64(at + 8, f.number)
            }
        }
        P1Canonical.liftDeviceValues(HostWork(), m, 0x200, flat.size)
    }

    private fun p2(flat: List<Flat>): Any = outcome {
        KibiP2Device.liftValues(
            flat.map { f ->
                val payload = when (f.tag) {
                    DeviceValueCodec.NONE -> null
                    DeviceValueCodec.INTEGER -> CanonValue.I64(f.number)
                    DeviceValueCodec.FLOAT -> CanonValue.F64(Double.fromBits(f.number))
                    DeviceValueCodec.BOOLEAN -> CanonValue.Bool(f.number != 0L)
                    DeviceValueCodec.TEXT -> CanonValue.str(f.text)
                    DeviceValueCodec.BYTES -> CanonValue.Bytes(f.text.toByteArray())
                    else -> CanonValue.I32(f.number.toInt())
                }
                CanonValue.Case(f.tag, payload)
            },
        )
    }

    private fun check(name: String, expected: Any, vararg flat: Flat) {
        assertEquals(expected, p1(flat.toList()), "p1: $name")
        assertEquals(expected, p2(flat.toList()), "p2: $name")
    }

    private fun arr(vararg v: DeviceValue) = DeviceValue.of(v.toList())

    @Test
    fun `見出しと中身の並びを木にする`() {
        val i = { v: Long -> DeviceValue.of(v) }
        check("入れ子の配列", listOf(arr(arr(i(1), i(2)), i(3)), i(4)), array(2), array(2), int(1), int(2), int(3), int(4))
        val slot = DeviceTable.builder().put("name", DeviceValue.of("stone")).put("count", i(64)).build()
        check("表", listOf(DeviceValue.of(slot)), table(2), text("name"), text("stone"), text("count"), int(64))
        check("空の配列と空の表は同じ", listOf(arr(), arr()), array(0), table(0))
        check("1..n の表は配列と同じ", listOf(arr(i(10), i(20))), table(2), int(2), int(20), int(1), int(10))
        val mixed = DeviceTable.builder().put(1, i(5)).put("1", i(6)).build()
        check("1 と \"1\" は別のキー", listOf(DeviceValue.of(mixed)), table(2), text("1"), int(6), int(1), int(5))
        check("none の要素と組", listOf(arr(DeviceValue.none()), DeviceValue.of(DeviceTable.builder().put("a", DeviceValue.none()).build())), array(1), none, table(1), text("a"), none)
    }

    @Test
    fun `見出しの数の不足・桁あふれ・使えないキー・重複したキーはinvalid`() {
        check("足りない", Errno.INVAL, array(2), int(1))
        check("中の見出しが食って足りない", Errno.INVAL, array(2), array(1), int(1))
        check("組の値がない", Errno.INVAL, table(1), text("a"))
        check("u32 の最大", Errno.INVAL, array(0xffff_ffffL), int(1))
        check("2n が 0 にあふれる", Errno.INVAL, table(0x8000_0000L))
        check("2n が 2 にあふれる", Errno.INVAL, table(0x8000_0001L), text("a"), int(1))
        check("重複した text", Errno.INVAL, table(2), text("a"), int(1), text("a"), int(2))
        check("重複した integer", Errno.INVAL, table(2), int(7), int(1), int(7), int(2))
        check("入れ子の中の重複", Errno.INVAL, array(1), table(2), text("a"), int(1), text("a"), int(2))
        val badKeys = listOf(none, Flat(DeviceValueCodec.FLOAT), Flat(DeviceValueCodec.BOOLEAN, 1), Flat(DeviceValueCodec.BYTES, text = "a"), array(0), table(0))
        for (key in badKeys) check("キーの判別子 ${key.tag}", Errno.INVAL, table(1), key, int(1))
        check("知らない判別子", Errno.INVAL, int(1), Flat(DeviceValueCodec.TABLE + 1))
    }

    @Test
    fun `個数・段・中身の合計が上限を超えたらtoo-big`() {
        val full = DeviceLimits.MAX_VALUES - 1
        val items = Array(full) { int(1) }
        check("ちょうど 1,024 個", listOf(DeviceValue.of(List(full) { DeviceValue.of(1) })), array(full.toLong()), *items)
        check("1,025 個", Errno.TOOBIG, array(full + 1L), *items, int(1))
        fun nested(depth: Int) = Array(depth) { array(1) } + int(1)
        check("8 段", listOf((1..8).fold(DeviceValue.of(1)) { v, _ -> arr(v) }), *nested(DeviceLimits.MAX_DEPTH))
        check("9 段", Errno.TOOBIG, *nested(DeviceLimits.MAX_DEPTH + 1))
        check("中が空でも 1 段", Errno.TOOBIG, *Array(DeviceLimits.MAX_DEPTH) { array(1) }, array(0))
        val half = "x".repeat(DeviceLimits.MAX_PAYLOAD_BYTES / 2)
        check("中身がちょうど", listOf(arr(DeviceValue.of(half), DeviceValue.of(half))), array(2), text(half), text(half))
        check("キーの中身も数える", Errno.TOOBIG, table(1), text(half + "x"), text(half))
    }

    /** p1 の `list<value>` を読んで（判別子, 数か (ptr, len) の長さ, 中身）にする */
    private fun written(m: WasmMemory, ptr: Int, len: Int): List<String> = List(len) { i ->
        val at = ptr + i * P1Canonical.VALUE_SIZE
        when (val tag = m.readU8(at)) {
            DeviceValueCodec.TEXT -> "text:" + String(m.read(m.readI32(at + 8), m.readI32(at + 12)))
            DeviceValueCodec.ARRAY, DeviceValueCodec.TABLE -> "$tag:${m.readI32(at + 8)}"
            else -> "$tag:${m.readI64(at + 8)}"
        }
    }

    private fun written(values: CanonValue): List<String> = (values as CanonValue.Items).items.map { v ->
        val c = v as CanonValue.Case
        when (val p = c.payload) {
            is CanonValue.I32 -> "${c.index}:${p.value}"
            is CanonValue.I64 -> "${c.index}:${p.value}"
            null -> "${c.index}:0"
            else -> "text:" + (p as CanonValue.Str).value
        }
    }

    @Test
    fun `結果とイベントは同じ平らな並びで届き、対になっていないサロゲートは1バイトで、重複したキーを作らない`() {
        val table = DeviceTable.builder().put("\uD800", DeviceValue.of(1)).put("\uD801", DeviceValue.of("a\uDC00b")).put(9, arr(DeviceValue.none())).build()
        val values = listOf(DeviceValue.of(table), DeviceValue.of("\uD83D\uDE00\uD83D"))
        val expected = listOf("7:2", "1:9", "6:1", "0:0", "text:?", "text:a?b", "text:\uD83D\uDE00?")
        val m = FakeMemory(2)
        var next = 0x1000
        var contentBytes = 0
        val realloc = P1Canonical.Realloc { align, size ->
            if (align == 1) contentBytes += size
            next = (next + align - 1) / align * align
            next.also { next += size }
        }
        P1Canonical.lowerCallResult(m, realloc, 0x100, CallResult.Values(values))
        assertEquals(expected, written(m, m.readI32(0x104), m.readI32(0x108)))
        assertEquals(DeviceLimits.payloadBytes(values), contentBytes.toLong(), "数えたバイト数と、書いたバイト数")
        P1Canonical.lowerBatchResult(m, realloc, 0x100, EventBatch(listOf(KernelEvent("e", "", values)), 0), 0)
        val event = m.readI32(0x108)
        assertEquals(expected, written(m, m.readI32(event + 16), m.readI32(event + 20)))
        assertEquals(expected, written(KibiP2.values(values)))
    }
}
