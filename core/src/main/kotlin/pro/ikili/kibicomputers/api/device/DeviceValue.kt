package pro.ikili.kibicomputers.api.device

import pro.ikili.kibicomputers.core.device.DeviceLimits
import java.util.Collections

/**
 * デバイスの呼び出しの引数・結果、イベントの値（#65、ADR 0065）。種類は [Type]。値は変わらない。
 *
 * WIT の `kibi:kernel/types` の `value` と同じ種類を持ち、配列と表（#1293）は木の形で見せる。作るときは [of] か [none]、
 * 読むときは [type] を見てから `as*` で取り出す。
 *
 * キーが整数の `1`〜`n` の表は、`n` 個の配列と同じ値で、いつも [Type.ARRAY] になる（空の表は空の配列）。
 *
 * 呼び出しとイベントに載せられる大きさには上限がある（仮の値）。数は配列・表そのものと表のキーも 1 個ずつ数え、入れ子は、
 * 引数・結果・イベントの値の並びの直下にある配列・表を 1 段目と数えて 8 段まで。
 *
 * - 呼び出しの引数と結果は、それぞれ 1,024 個・文字列とバイト列の合計 64 KiB まで。結果が超えると、プロセスには
 *   `failed(message)` として届く（メソッドはもう実行している）
 * - イベントは 32 個・合計 4 KiB まで（[DeviceContext.postEvent]）
 *
 * 超える値も作れる。断るのは、返すときと送るとき。
 *
 * ```java
 * switch (value.getType()) {
 *     case INTEGER: return value.asLong();
 *     case TEXT: return value.asText().length();
 *     default: return 0; // 種類は増えうるので、default を必ず書く
 * }
 * ```
 */
public sealed class DeviceValue {
    /** 値の種類。WIT の `value` の case と同じ名前。種類は増えうるので、`switch` には必ず `default` を書く */
    public enum class Type {
        /** 値なし（[none]） */
        NONE,

        /** 64 ビットの符号付き整数 */
        INTEGER,

        /** 64 ビットの浮動小数 */
        FLOAT,

        /** 真偽 */
        BOOLEAN,

        /** 文字列 */
        TEXT,

        /** バイト列 */
        BYTES,

        /** 配列。キーが整数の `1`〜`n` の表と、空の表もこれになる */
        ARRAY,

        /** 表（[DeviceTable]）。キーは文字列か整数 */
        TABLE,
    }

    /** 値の種類 */
    public abstract val type: Type

    /**
     * 整数の値
     *
     * @throws IllegalStateException [Type.INTEGER] でない
     */
    public fun asLong(): Long = (this as? IntegerValue)?.value ?: wrongType(Type.INTEGER)

    /**
     * 浮動小数の値（整数は受けない。整数も受けるときは [DeviceArguments.getDouble]）
     *
     * @throws IllegalStateException [Type.FLOAT] でない
     */
    public fun asDouble(): Double = (this as? FloatValue)?.value ?: wrongType(Type.FLOAT)

    /**
     * 真偽の値
     *
     * @throws IllegalStateException [Type.BOOLEAN] でない
     */
    public fun asBoolean(): Boolean = (this as? BooleanValue)?.value ?: wrongType(Type.BOOLEAN)

    /**
     * 文字列の値
     *
     * @throws IllegalStateException [Type.TEXT] でない
     */
    public fun asText(): String = (this as? TextValue)?.value ?: wrongType(Type.TEXT)

    /**
     * バイト列の値の写し（変えても値は変わらない）
     *
     * @throws IllegalStateException [Type.BYTES] でない
     */
    public fun asBytes(): ByteArray = (this as? BytesValue)?.data?.copyOf() ?: wrongType(Type.BYTES)

    /**
     * 配列の要素の並び（変えられない）
     *
     * @throws IllegalStateException [Type.ARRAY] でない
     */
    public fun asList(): List<DeviceValue> =
        Collections.unmodifiableList(((this as? ArrayValue)?.elements ?: wrongType(Type.ARRAY)).asList())

    /**
     * 表。配列も受ける（キーが整数の `1`〜`n` の表として見せる）
     *
     * @throws IllegalStateException [Type.TABLE] でも [Type.ARRAY] でもない
     */
    public fun asTable(): DeviceTable = if (this is ContainerValue) DeviceTable.wrap(this) else wrongType(Type.TABLE)

    /** バイト列の中身を写さずに渡す（内部用。変えない） */
    @JvmSynthetic
    internal fun bytesUnsafe(): ByteArray = (this as BytesValue).data

    /** 配列の要素、または表の値（キーの順）を写さずに渡す（内部用。変えない） */
    @JvmSynthetic
    internal fun elementsUnsafe(): Array<DeviceValue> = (this as ContainerValue).elements

    /** 表のキーを写さずに渡す（内部用。変えない。並びは `DeviceTable` が決める） */
    @JvmSynthetic
    internal fun keysUnsafe(): Array<DeviceValue> = (this as TableValue).keys

    /** 直下の数。配列は要素の数、表は組の数（内部用） */
    @JvmSynthetic
    internal fun childCount(): Int = (this as ContainerValue).elements.size

    /** 自分を含めた値の数（見出し・キーも 1 個ずつ。`Int` の最大で止まる。内部用） */
    @JvmSynthetic
    internal fun totalValues(): Int = (this as? ContainerValue)?.total ?: 1

    /** 入れ子の段（配列・表でなければ 0、中が空か、中に配列・表がなければ 1。内部用） */
    @JvmSynthetic
    internal fun depth(): Int = (this as? ContainerValue)?.depth ?: 0

    /** 文字列（UTF-8）とバイト列の中身の合計のバイト数。配列・表では、呼び出しの上限を超えたら、それ以上は数えない（内部用） */
    @JvmSynthetic
    internal fun payloadBytes(): Long = when (this) {
        is TextValue -> DeviceLimits.utf8Length(value)
        is BytesValue -> data.size.toLong()
        is ContainerValue -> payload.toLong()
        else -> 0L
    }

    private fun wrongType(expected: Type): Nothing = throw IllegalStateException("値の種類が $type で、$expected でない")

    private object NoneValue : DeviceValue() {
        override val type: Type get() = Type.NONE

        override fun toString(): String = "none"
    }

    private class IntegerValue(val value: Long) : DeviceValue() {
        override val type: Type get() = Type.INTEGER

        override fun equals(other: Any?): Boolean = other is IntegerValue && other.value == value

        override fun hashCode(): Int = value.hashCode()

        override fun toString(): String = "integer($value)"
    }

    private class FloatValue(val value: Double) : DeviceValue() {
        override val type: Type get() = Type.FLOAT

        // Double の equals と同じ（NaN 同士は等しい、0.0 と -0.0 は違う）
        override fun equals(other: Any?): Boolean = other is FloatValue && other.value.equals(value)

        override fun hashCode(): Int = value.hashCode()

        override fun toString(): String = "float($value)"
    }

    private class BooleanValue(val value: Boolean) : DeviceValue() {
        override val type: Type get() = Type.BOOLEAN

        override fun equals(other: Any?): Boolean = other is BooleanValue && other.value == value

        override fun hashCode(): Int = value.hashCode()

        override fun toString(): String = "boolean($value)"
    }

    private class TextValue(val value: String) : DeviceValue() {
        override val type: Type get() = Type.TEXT

        override fun equals(other: Any?): Boolean = other is TextValue && other.value == value

        override fun hashCode(): Int = value.hashCode()

        override fun toString(): String = "text(${value.length} chars)"
    }

    private class BytesValue(val data: ByteArray) : DeviceValue() {
        override val type: Type get() = Type.BYTES

        override fun equals(other: Any?): Boolean = other is BytesValue && other.data.contentEquals(data)

        override fun hashCode(): Int = data.contentHashCode()

        override fun toString(): String = "bytes(${data.size})"
    }

    /**
     * 配列か表。総数・段・中身のバイト数は、作るときに子の分を飽和加算で足して持つ（同じ値を何度も入れ子にして大きくした木も、
     * たどらずに断れる）。欄を変えたら `DeviceLimits.VALUE_FOOTPRINT_BYTES` を求め直す
     */
    private sealed class ContainerValue(val elements: Array<DeviceValue>, keys: Array<DeviceValue>) : DeviceValue() {
        val total: Int
        val depth: Int
        val payload: Int

        /** 求めた後の [hashCode]（0 = まだ）。どのスレッドが求めても同じ値になる */
        private var hash: Int = 0

        init {
            var total = 1L
            var depth = 0
            var payload = 0L
            for (group in arrayOf(keys, elements)) {
                for (v in group) {
                    total += v.totalValues()
                    depth = maxOf(depth, v.depth())
                    if (payload <= DeviceLimits.MAX_PAYLOAD_BYTES) payload += v.payloadBytes()
                }
            }
            this.total = total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            this.depth = depth + 1
            this.payload = payload.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        protected fun sameShape(other: ContainerValue): Boolean =
            total == other.total && depth == other.depth && payload == other.payload

        protected abstract fun contentHash(): Int

        final override fun hashCode(): Int {
            if (hash == 0) hash = contentHash()
            return hash
        }
    }

    private class ArrayValue(elements: Array<DeviceValue>) : ContainerValue(elements, NO_VALUES) {
        override val type: Type get() = Type.ARRAY

        override fun equals(other: Any?): Boolean =
            this === other || other is ArrayValue && sameShape(other) && elements.contentEquals(other.elements)

        override fun contentHash(): Int = elements.contentHashCode()

        override fun toString(): String = "array(${elements.size})"
    }

    private class TableValue(val keys: Array<DeviceValue>, values: Array<DeviceValue>) : ContainerValue(values, keys) {
        override val type: Type get() = Type.TABLE

        override fun equals(other: Any?): Boolean =
            this === other || other is TableValue && sameShape(other) && keys.contentEquals(other.keys) && elements.contentEquals(other.elements)

        override fun contentHash(): Int = keys.contentHashCode() * 31 + elements.contentHashCode()

        override fun toString(): String = "table(${keys.size})"
    }

    public companion object {
        // 空の配列はどれもこれを持つ
        private val NO_VALUES: Array<DeviceValue> = emptyArray()
        private val EMPTY_ARRAY: DeviceValue = ArrayValue(NO_VALUES)
        private val TRUE: DeviceValue = BooleanValue(true)
        private val FALSE: DeviceValue = BooleanValue(false)

        /** 値なし */
        @JvmStatic
        public fun none(): DeviceValue = NoneValue

        /** 整数の値 */
        @JvmStatic
        public fun of(value: Long): DeviceValue = IntegerValue(value)

        /** 浮動小数の値 */
        @JvmStatic
        public fun of(value: Double): DeviceValue = FloatValue(value)

        /** 真偽の値 */
        @JvmStatic
        public fun of(value: Boolean): DeviceValue = if (value) TRUE else FALSE

        /** 文字列の値 */
        @JvmStatic
        public fun of(value: String): DeviceValue = TextValue(value)

        /** バイト列の値。[value] は写して持つ（後で変えても値は変わらない） */
        @JvmStatic
        public fun of(value: ByteArray): DeviceValue = BytesValue(value.copyOf())

        /**
         * 配列の値。[values] は写して持つ（後で変えても値は変わらない）。[none] の要素は、Lua では穴（`nil`）になる
         *
         * @throws NullPointerException [values] に `null` がある
         */
        @JvmStatic
        public fun of(values: List<DeviceValue>): DeviceValue {
            val copy = values.toTypedArray()
            for (v in copy) java.util.Objects.requireNonNull<DeviceValue>(v, "配列の要素が null")
            return arrayUnsafe(copy)
        }

        /** 表の値。キーが整数の `1`〜`n` の表と空の表は [Type.ARRAY] になる */
        @JvmStatic
        public fun of(table: DeviceTable): DeviceValue = table.toValue()

        /** [elements] をそのまま持つ配列の値（内部用。渡した後に変えない） */
        @JvmSynthetic
        internal fun arrayUnsafe(elements: Array<DeviceValue>): DeviceValue = if (elements.isEmpty()) EMPTY_ARRAY else ArrayValue(elements)

        /** 並べ替えたキー [keys] と値 [values] をそのまま持つ表の値（内部用。`DeviceTable.tableValue` だけが作る） */
        @JvmSynthetic
        internal fun tableUnsafe(keys: Array<DeviceValue>, values: Array<DeviceValue>): DeviceValue = TableValue(keys, values)
    }
}
