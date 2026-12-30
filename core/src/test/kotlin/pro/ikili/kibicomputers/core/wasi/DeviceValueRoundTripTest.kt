package pro.ikili.kibicomputers.core.wasi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.api.device.DeviceTable
import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.core.device.CallResult
import pro.ikili.kibicomputers.core.device.DeviceLimits
import pro.ikili.kibicomputers.core.device.DeviceValueCodec
import pro.ikili.kibicomputers.core.device.PendingDeviceCall
import pro.ikili.kibicomputers.core.kernel.event.EventBatch
import pro.ikili.kibicomputers.core.kernel.event.EventFilter
import pro.ikili.kibicomputers.core.kernel.event.EventLimits
import pro.ikili.kibicomputers.core.kernel.event.EventQueue
import pro.ikili.kibicomputers.core.kernel.event.KernelEvent
import pro.ikili.kibicomputers.core.kernel.obj.KernelObject
import pro.ikili.kibicomputers.core.kernel.wait.NoopWakeSink
import pro.ikili.kibicomputers.core.persist.snapshot.KernelObjectCodec
import pro.ikili.kibicomputers.core.persist.snapshot.SnapshotReader
import pro.ikili.kibicomputers.core.persist.snapshot.SnapshotWriter
import pro.ikili.kibicomputers.core.runtime.FakeMemory
import pro.ikili.kibicomputers.core.runtime.HostWork
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonValue
import pro.ikili.kibicomputers.core.wasi.p1.P1Canonical
import pro.ikili.kibicomputers.core.wasi.p2.KibiP2
import pro.ikili.kibicomputers.core.wasi.p2.KibiP2Device
import kotlin.random.Random

/**
 * 値の木を機械で作り、変換と保存の往復で同じ木になることを確かめる検査器（#1293。原則 13）。
 *
 * 通る道は、p1・p2 への書き出し（結果・イベント）→ 引数の読み取り、引数の読み取り（配列を 1..n の表の形にし、組を入れ替えた並び）、
 * 保存 → 読み戻し。どの道でも、対になっていないサロゲートを `?` にした同じ木になる。
 */
class DeviceValueRoundTripTest {
    /** 作った入力のうち、何が何回出たか。下限に届かない形は、検査していないのと同じ */
    private val seen = HashMap<String, Int>()

    private fun count(feature: String) {
        seen.merge(feature, 1, Int::plus)
    }

    // ---- 値の木を作る ----

    private inner class Generator(private val random: Random) {
        private var budget = 0

        /** 値の並び 1 つ。3 回に 1 回はイベントに載る大きさにする。先頭の値は、決めた段まで掘る */
        fun values(): List<DeviceValue> {
            budget = if (random.nextInt(3) == 0) 20 else 150
            val depth = random.nextInt(0, DeviceLimits.MAX_DEPTH + 1)
            return List(random.nextInt(1, 6)) { value(0, if (it == 0) depth else 0) }
        }

        /** [level] は外側の段の数、[want] はここから下に掘る段の数 */
        private fun value(level: Int, want: Int): DeviceValue {
            budget--
            val mayNest = level < DeviceLimits.MAX_DEPTH && budget > 0
            return if (mayNest && (want > 0 || random.nextInt(6) == 0)) container(level, want) else scalar()
        }

        private fun container(level: Int, want: Int): DeviceValue {
            val n = if (want > 0) random.nextInt(1, 4) else random.nextInt(0, 4)
            fun child(i: Int) = value(level + 1, if (i == 0) maxOf(want - 1, 0) else 0)
            if (random.nextBoolean()) return DeviceValue.of(List(n) { child(it) })
            val table = DeviceTable.builder()
            repeat(n) { i ->
                if (random.nextBoolean()) table.put(random.nextLong(-1, 4), child(i)) else table.put(text(), child(i))
            }
            return DeviceValue.of(table.build())
        }

        private fun scalar(): DeviceValue = when (random.nextInt(6)) {
            0 -> DeviceValue.none()
            1 -> DeviceValue.of(listOf(0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, random.nextLong()).random(random))
            2 -> DeviceValue.of(listOf(0.0, -0.0, Double.NaN, Double.POSITIVE_INFINITY, random.nextDouble()).random(random))
            3 -> DeviceValue.of(random.nextBoolean())
            4 -> DeviceValue.of(text())
            else -> DeviceValue.of(random.nextBytes(random.nextInt(0, 5)))
        }

        private fun text(): String =
            listOf("", "a", "b", "name", "石é", "\uD83D\uDE00", "\uD800", "x\uDC00y", "\uD801\uD801", "?").random(random)
    }

    /** [v] がゲストに届くはずの形（対になっていないサロゲートは `?`）。本体の変換を使わずに作る */
    private fun expected(v: DeviceValue): DeviceValue = when (v.type) {
        DeviceValue.Type.TEXT -> DeviceValue.of(String(v.asText().toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        DeviceValue.Type.ARRAY -> DeviceValue.of(v.asList().map(::expected))
        DeviceValue.Type.TABLE -> {
            val from = v.asTable()
            val to = DeviceTable.builder()
            for (k in from.keys()) {
                if (k.type == DeviceValue.Type.TEXT) {
                    to.put(k.asText(), expected(from.get(k.asText())))
                } else {
                    to.put(k.asLong(), expected(from.get(k.asLong())))
                }
            }
            DeviceValue.of(to.build())
        }
        else -> v
    }

    private fun countShapes(v: DeviceValue, place: String, level: Int) {
        count(v.type.name)
        if (v.type == DeviceValue.Type.NONE) count("${place}の none")
        if (v.type == DeviceValue.Type.TEXT) {
            val text = v.asText()
            if (text != expected(v).asText()) count("対になっていないサロゲート")
            if ("\uD83D\uDE00" in text) count("サロゲートの対")
        }
        if (v.type == DeviceValue.Type.ARRAY) {
            if (v.asList().isEmpty()) count("空の配列")
            if (level + 1 == DeviceLimits.MAX_DEPTH) count("段の上限")
            v.asList().forEach { countShapes(it, "配列", level + 1) }
        }
        if (v.type == DeviceValue.Type.TABLE) {
            val table = v.asTable()
            val types = table.keys().map { it.type }.toSet()
            if (DeviceValue.Type.INTEGER in types) count("整数のキーの表")
            if (types.size == 2) count("整数と文字列のキーが混じる表")
            if (level + 1 == DeviceLimits.MAX_DEPTH) count("段の上限")
            for (k in table.keys()) {
                countShapes(if (k.type == DeviceValue.Type.TEXT) table.get(k.asText()) else table.get(k.asLong()), "表", level + 1)
            }
        }
    }

    // ---- 引数の並びを作る ----

    /** 平らな並びの 1 個。[number] は整数・浮動小数のビット・真偽・見出しの数 */
    private class Flat(val tag: Int, val number: Long = 0, val bytes: ByteArray = ByteArray(0))

    /** 引数の並びの書き方。検査が見つけることを確かめるために、わざと壊せる */
    private inner class Encoder(
        private val random: Random,
        private val dropNone: Boolean = false,
        private val firstKey: Long = 1,
        private val utf8: (String) -> ByteArray = { it.toByteArray(Charsets.UTF_8) },
    ) {
        fun encode(values: List<DeviceValue>): List<Flat> = ArrayList<Flat>().also { out -> values.forEach { add(out, it) } }

        private fun add(out: MutableList<Flat>, v: DeviceValue) {
            when (v.type) {
                DeviceValue.Type.NONE -> out += Flat(DeviceValueCodec.NONE)
                DeviceValue.Type.INTEGER -> out += Flat(DeviceValueCodec.INTEGER, v.asLong())
                DeviceValue.Type.FLOAT -> out += Flat(DeviceValueCodec.FLOAT, v.asDouble().toRawBits())
                DeviceValue.Type.BOOLEAN -> out += Flat(DeviceValueCodec.BOOLEAN, if (v.asBoolean()) 1 else 0)
                DeviceValue.Type.TEXT -> out += Flat(DeviceValueCodec.TEXT, bytes = utf8(v.asText()))
                DeviceValue.Type.BYTES -> out += Flat(DeviceValueCodec.BYTES, bytes = v.asBytes())
                DeviceValue.Type.ARRAY -> {
                    val items = v.asList().filterNot { dropNone && it.type == DeviceValue.Type.NONE }
                    if (random.nextBoolean()) {
                        count("配列の形で渡した配列")
                        out += Flat(DeviceValueCodec.ARRAY, items.size.toLong())
                        items.forEach { add(out, it) }
                    } else {
                        if (items.size > 1) count("表の形で、組を入れ替えて渡した配列")
                        out += Flat(DeviceValueCodec.TABLE, items.size.toLong())
                        for (i in items.indices.shuffled(random)) {
                            out += Flat(DeviceValueCodec.INTEGER, i + firstKey)
                            add(out, items[i])
                        }
                    }
                }
                DeviceValue.Type.TABLE -> {
                    val table = v.asTable()
                    val pairs = table.keys()
                        .map { it to if (it.type == DeviceValue.Type.TEXT) table.get(it.asText()) else table.get(it.asLong()) }
                        .filterNot { (_, value) -> dropNone && value.type == DeviceValue.Type.NONE }
                    out += Flat(DeviceValueCodec.TABLE, pairs.size.toLong())
                    for ((k, value) in pairs.shuffled(random)) {
                        add(out, k)
                        add(out, value)
                    }
                }
            }
        }
    }

    private fun p1Lift(flat: List<Flat>): List<DeviceValue> {
        val m = FakeMemory(4)
        var content = 0x10000
        for ((i, f) in flat.withIndex()) {
            val at = 0x200 + i * P1Canonical.VALUE_SIZE
            m.writeU8(at, f.tag)
            when (f.tag) {
                DeviceValueCodec.TEXT, DeviceValueCodec.BYTES -> {
                    m.write(content, f.bytes)
                    m.writeI32(at + 8, content)
                    m.writeI32(at + 12, f.bytes.size)
                    content += f.bytes.size
                }
                DeviceValueCodec.ARRAY, DeviceValueCodec.TABLE -> m.writeI32(at + 8, f.number.toInt())
                DeviceValueCodec.BOOLEAN -> m.writeU8(at + 8, f.number.toInt())
                else -> m.writeI64(at + 8, f.number)
            }
        }
        return P1Canonical.liftDeviceValues(HostWork(), m, 0x200, flat.size)
    }

    private fun p2Lift(flat: List<Flat>): List<DeviceValue> = KibiP2Device.liftValues(
        flat.map { f ->
            val payload = when (f.tag) {
                DeviceValueCodec.NONE -> null
                DeviceValueCodec.INTEGER -> CanonValue.I64(f.number)
                DeviceValueCodec.FLOAT -> CanonValue.F64(Double.fromBits(f.number))
                DeviceValueCodec.BOOLEAN -> CanonValue.Bool(f.number != 0L)
                DeviceValueCodec.TEXT -> CanonValue.str(String(f.bytes, Charsets.UTF_8))
                DeviceValueCodec.BYTES -> CanonValue.Bytes(f.bytes)
                else -> CanonValue.I32(f.number.toInt())
            }
            CanonValue.Case(f.tag, payload)
        },
    )

    // ---- 書き出しと保存 ----

    /** [lower] で p1 のメモリに書き、[at] が指す（ptr, len）の並びを引数として読み戻す */
    private fun p1Written(lower: (FakeMemory, P1Canonical.Realloc) -> Unit, at: (FakeMemory) -> Int): List<DeviceValue> {
        val m = FakeMemory(4)
        var next = 0x1000
        val realloc = P1Canonical.Realloc { align, size ->
            next = (next + align - 1) / align * align
            next.also { next += size }
        }
        lower(m, realloc)
        val pair = at(m)
        return P1Canonical.liftDeviceValues(HostWork(), m, m.readI32(pair), m.readI32(pair + 4))
    }

    private fun p1Result(values: List<DeviceValue>): List<DeviceValue> =
        p1Written({ m, realloc -> P1Canonical.lowerCallResult(m, realloc, 0x100, CallResult.Values(values)) }, { 0x104 })

    private fun p1Event(values: List<DeviceValue>): List<DeviceValue> = p1Written(
        { m, realloc -> P1Canonical.lowerBatchResult(m, realloc, 0x100, EventBatch(listOf(KernelEvent("e", "", values)), 0), 0) },
        { m -> m.readI32(0x108) + 16 },
    )

    private fun p2Result(values: List<DeviceValue>): List<DeviceValue> =
        KibiP2Device.liftValues((KibiP2.values(values) as CanonValue.Items).items)

    private fun restored(obj: KernelObject): KernelObject {
        val bytes = SnapshotWriter(64).also { KernelObjectCodec.write(it, obj, null) }.toByteArray()
        return KernelObjectCodec.read(KernelObjectCodec.kindOf(obj), SnapshotReader(bytes)).obj
    }

    private fun savedResult(values: List<DeviceValue>): List<DeviceValue> {
        val call = restored(PendingDeviceCall(PendingDeviceCall.State.Done(CallResult.Values(values)))) as PendingDeviceCall
        return ((call.snapshot() as PendingDeviceCall.Snapshot.Done).result as CallResult.Values).values
    }

    private fun savedArgs(values: List<DeviceValue>): List<DeviceValue> {
        val call = restored(PendingDeviceCall(PendingDeviceCall.State.Queued("addr", "m", values))) as PendingDeviceCall
        return (call.snapshot() as PendingDeviceCall.Snapshot.Queued).args
    }

    private fun savedEvent(values: List<DeviceValue>): List<DeviceValue> {
        val queue = EventQueue(EventFilter.ALL, 2).also { it.offer(KernelEvent("e", "", values), NoopWakeSink) }
        return (restored(queue) as EventQueue).pendingEvents().single().values
    }

    private fun fitsEvent(values: List<DeviceValue>) = DeviceLimits.fits(values, EventLimits.MAX_VALUES, EventLimits.MAX_PAYLOAD_BYTES)

    // ---- 検査 ----

    /** [path] を通した値が、届くはずの形と違う最初の入力の番号（なければ `null`）。断られた・投げたのも違いに数える */
    private fun firstMismatch(cases: List<List<DeviceValue>>, path: (List<DeviceValue>) -> List<DeviceValue>): Int? =
        cases.indices.firstOrNull { i ->
            runCatching { path(cases[i]) }.getOrNull() != cases[i].map(::expected)
        }

    private fun cases(): List<List<DeviceValue>> {
        val generator = Generator(Random(SEED))
        return List(CASES) { generator.values() }
    }

    @Test
    fun `機械で作った値の木は、p1・p2の書き出しと読み取り、保存と読み戻しで同じ木になる`() {
        val cases = cases()
        for (values in cases) {
            values.forEach { countShapes(it, "直下", 0) }
            if (fitsEvent(values)) count("イベントに載る並び")
        }
        val random = Random(SEED + 1)
        val paths: List<Pair<String, (List<DeviceValue>) -> List<DeviceValue>>> = listOf(
            "p1 の結果" to ::p1Result,
            "p2 の結果" to ::p2Result,
            "p1 の引数" to { v -> p1Lift(Encoder(random).encode(v.map(::expected))) },
            "p2 の引数" to { v -> p2Lift(Encoder(random).encode(v.map(::expected))) },
            "保存した結果" to ::savedResult,
            "保存した引数" to ::savedArgs,
        )
        for ((name, path) in paths) assertEquals(null, firstMismatch(cases, path), "$name（種 $SEED）")
        val events = cases.filter(::fitsEvent)
        assertEquals(null, firstMismatch(events, ::p1Event), "p1 のイベント（種 $SEED）")
        assertEquals(null, firstMismatch(events, ::savedEvent), "保存したイベント（種 $SEED）")

        val features = DeviceValue.Type.entries.map { it.name } + listOf(
            "直下の none", "配列の none", "表の none", "対になっていないサロゲート", "サロゲートの対", "空の配列", "段の上限",
            "整数のキーの表", "整数と文字列のキーが混じる表", "イベントに載る並び", "配列の形で渡した配列", "表の形で、組を入れ替えて渡した配列",
        )
        for (feature in features) assertTrue((seen[feature] ?: 0) >= FLOOR, "$feature が ${seen[feature] ?: 0} 回しか出ない（$seen）")
    }

    @Test
    fun `わざと壊した書き方は、検査が見つける`() {
        val cases = cases()
        fun args(encoder: Encoder, values: List<DeviceValue>) = p1Lift(encoder.encode(values))
        val random = Random(SEED + 1)
        val broken: List<Pair<String, (List<DeviceValue>) -> List<DeviceValue>>> = listOf(
            "none を抜く" to { v -> args(Encoder(random, dropNone = true), v.map(::expected)) },
            "表の形にした配列のキーを 0 から振る" to { v -> args(Encoder(random, firstKey = 0), v.map(::expected)) },
            // 前の書き方。`?` にそろえずに、対になっていないサロゲートを U+FFFD で書く
            "サロゲートを U+FFFD で書く" to { v -> args(Encoder(random, utf8 = WasiUtf8::encode), v) },
        )
        for ((name, path) in broken) assertTrue(firstMismatch(cases, path) != null, "$name を見つけられない")
    }

    private companion object {
        const val SEED = 1293
        const val CASES = 600

        /** どの形も、少なくともこの回数は出る */
        const val FLOOR = 20
    }
}
