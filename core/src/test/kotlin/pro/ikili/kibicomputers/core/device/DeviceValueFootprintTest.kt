package pro.ikili.kibicomputers.core.device

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.api.device.DeviceTable
import pro.ikili.kibicomputers.api.device.DeviceValue
import java.lang.reflect.Modifier

/**
 * 値 1 個のホストのヒープの見積もり（[DeviceLimits.VALUE_FOOTPRINT_BYTES]。#1293）が、値の木の実際の構成に合うか。
 * クラスの欄の型（リフレクション）と配列の長さから、JVM の圧縮参照での大きさを数える（測らない）。`String` だけは決まった式で数える
 */
class DeviceValueFootprintTest {
    private val seen = HashSet<Class<*>>()

    private fun align(n: Long): Long = (n + 7) / 8 * 8

    private fun fieldBytes(type: Class<*>): Long = when (type) {
        java.lang.Long.TYPE, java.lang.Double.TYPE -> 8
        java.lang.Integer.TYPE, java.lang.Float.TYPE -> 4
        java.lang.Short.TYPE, Character.TYPE -> 2
        java.lang.Byte.TYPE, java.lang.Boolean.TYPE -> 1
        else -> 4 // 圧縮参照
    }

    private fun instanceFields(type: Class<*>) =
        generateSequence(type) { it.superclass }.flatMap { it.declaredFields.asSequence() }.filterNot { Modifier.isStatic(it.modifiers) }.toList()

    /** 8 バイトの欄は 8 バイトに揃うので、頭（12 バイト）の後ろに詰め物が入りうる */
    private fun objectBytes(type: Class<*>): Long {
        val sizes = instanceFields(type).map { fieldBytes(it.type) }
        val small = sizes.filter { it < 8 }.sum()
        val large = sizes.filter { it == 8L }.sum()
        return align(if (large == 0L) 12 + small else align(12 + small) + large)
    }

    /** [o] から届くものの大きさの合計（親の中の、[o] への参照は含まない） */
    private fun heapBytes(o: Any?): Long = when (o) {
        null -> 0
        is String -> 24 + align(16L + o.length) // Latin-1
        is ByteArray -> align(16L + o.size)
        is Array<*> -> {
            seen += o.javaClass
            align(16L + 4 * o.size) + o.sumOf { heapBytes(it) }
        }
        else -> {
            seen += o.javaClass
            objectBytes(o.javaClass) + instanceFields(o.javaClass).filterNot { it.type.isPrimitive }.sumOf {
                it.isAccessible = true
                heapBytes(it.get(o))
            }
        }
    }

    private val text get() = DeviceValue.of("x")

    private fun entry(key: String, value: DeviceValue) = DeviceValue.of(DeviceTable.builder().put(key, value).build())

    /** [shape] を並べ、残りを短い text で埋めた、総数がちょうど上限の並び */
    private fun fill(shape: () -> DeviceValue): List<DeviceValue> {
        val each = shape().totalValues()
        val shapes = List(DeviceLimits.MAX_VALUES / each) { shape() }
        return shapes + List(DeviceLimits.MAX_VALUES - shapes.size * each) { text }
    }

    @Test
    fun `どの形でも、値1個の平均は見積もりを超えず、いちばん重い形を切り上げると見積もりになる`() {
        val depth = DeviceLimits.MAX_DEPTH
        val shapes = mapOf<String, () -> DeviceValue>(
            "短い text" to { text },
            "整数" to { DeviceValue.of(1) },
            "組が 1 つの表" to { entry("k", text) },
            "組が 1 つの表の 8 段" to { (1..depth).fold(text) { v, _ -> entry("k", v) } },
            "要素が 1 つの配列の 8 段" to { (1..depth).fold(text) { v, _ -> DeviceValue.of(listOf(v)) } },
        )
        val average = shapes.mapValues { (name, shape) ->
            val values = fill(shape)
            assertEquals(DeviceLimits.MAX_VALUES.toLong(), DeviceLimits.totalValues(values), name)
            assertTrue(DeviceLimits.fits(values), name)
            // 親の並びの中の参照 4 バイトを足し、別に数える中身（1 バイトにつき 2 バイト）を引く
            val bytes = values.sumOf { heapBytes(it) + 4 } - 2 * DeviceLimits.payloadBytes(values)
            assertTrue(bytes <= DeviceLimits.MAX_VALUES * DeviceLimits.VALUE_FOOTPRINT_BYTES, "$name: $bytes")
            bytes.toDouble() / DeviceLimits.MAX_VALUES
        }
        val worst = average.values.max()
        assertEquals(DeviceLimits.VALUE_FOOTPRINT_BYTES, align(Math.ceil(worst).toLong()), "$average")
        // 包みは木の中に入らない
        assertFalse(seen.any { it == DeviceTable::class.java || List::class.java.isAssignableFrom(it) }, "$seen")
    }
}
