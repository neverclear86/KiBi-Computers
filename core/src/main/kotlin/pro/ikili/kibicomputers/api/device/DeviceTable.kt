package pro.ikili.kibicomputers.api.device

import java.util.Collections

/**
 * デバイスの値の表（キーと値の組の集まり。#1293）。値は変わらない。作るときは [builder]、値にするときは [DeviceValue.of]、
 * 値から取り出すときは [DeviceValue.asTable] か [DeviceArguments.getTable]。
 *
 * キーは文字列か整数。整数の `1` と文字列の `"1"` は別のキー。組の順番に意味はない。キーが整数の `1`〜`n` の表は、`n` 個の配列と
 * 同じ値で（空の表は空の配列と同じ）、配列もこの型で読める。
 *
 * 文字列のキーに、対になっていないサロゲートがあれば `?` にそろえる（[Builder.put]・[get] のどちらも）。そろえて同じになるキーは同じキー。
 *
 * ```java
 * DeviceTable slot = DeviceTable.builder()
 *     .put("name", DeviceValue.of("minecraft:stone"))
 *     .put("count", DeviceValue.of(64))
 *     .build();
 * ```
 */
public class DeviceTable private constructor(
    /** 配列か表の値。この型は包むだけで、値の木の中には入らない（1台のメモリの見積もりに数えないため） */
    private val value: DeviceValue,
) {
    /** 組の数 */
    public fun size(): Int = value.childCount()

    /**
     * 文字列のキー [key] の値。なければ [DeviceValue.none]（値が `none` の組と、組がないことは区別しない）。
     * [key] は [Builder.put] と同じ形にそろえてから探す
     */
    public fun get(key: String): DeviceValue {
        if (value.type != DeviceValue.Type.TABLE) return DeviceValue.none()
        return find(DeviceValue.of(wellFormedText(key)))
    }

    /** 整数のキー [key] の値。なければ [DeviceValue.none]（値が `none` の組と、組がないことは区別しない） */
    public fun get(key: Long): DeviceValue {
        if (value.type == DeviceValue.Type.TABLE) return find(DeviceValue.of(key))
        val elements = value.elementsUnsafe()
        return if (key in 1L..elements.size.toLong()) elements[(key - 1).toInt()] else DeviceValue.none()
    }

    /** キーの並び（どれも [DeviceValue.Type.TEXT] か [DeviceValue.Type.INTEGER]。変えられない）。順番は約束しない */
    public fun keys(): List<DeviceValue> {
        val keys = if (value.type == DeviceValue.Type.TABLE) {
            value.keysUnsafe()
        } else {
            Array(value.childCount()) { DeviceValue.of(it + 1L) }
        }
        return Collections.unmodifiableList(keys.asList())
    }

    private fun find(key: DeviceValue): DeviceValue {
        val i = value.keysUnsafe().binarySearch(key, KEY_ORDER)
        return if (i >= 0) value.elementsUnsafe()[i] else DeviceValue.none()
    }

    /** 中の値（内部用） */
    @JvmSynthetic
    internal fun toValue(): DeviceValue = value

    override fun equals(other: Any?): Boolean = other is DeviceTable && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = "DeviceTable(${size()})"

    /** [DeviceTable] を作る。どのスレッドからも使えるが、同時には使わない */
    public class Builder internal constructor() {
        private val keys = ArrayList<DeviceValue>()
        private val values = ArrayList<DeviceValue>()

        /** 文字列のキー [key] の値を [value] にする。同じキーは後のもので置き換える。対になっていないサロゲートは `?` にそろえる */
        public fun put(key: String, value: DeviceValue): Builder = add(DeviceValue.of(wellFormedText(key)), value)

        /** 整数のキー [key] の値を [value] にする。同じキーは後のもので置き換える */
        public fun put(key: Long, value: DeviceValue): Builder = add(DeviceValue.of(key), value)

        private fun add(key: DeviceValue, value: DeviceValue): Builder {
            keys += key
            values += value
            return this
        }

        /** 今までに入れた組の表を作る。この後に足しても、作った表は変わらない */
        public fun build(): DeviceTable = DeviceTable(checkNotNull(tableValue(keys.toTypedArray(), values.toTypedArray(), replace = true)))
    }

    public companion object {
        /** 整数のキー（小さい順）→ 文字列のキー（UTF-16 の順） */
        private val KEY_ORDER: Comparator<DeviceValue> = Comparator { a, b ->
            val aInteger = a.type == DeviceValue.Type.INTEGER
            val bInteger = b.type == DeviceValue.Type.INTEGER
            when {
                aInteger && bInteger -> a.asLong().compareTo(b.asLong())
                aInteger != bInteger -> if (aInteger) -1 else 1
                else -> a.asText().compareTo(b.asText())
            }
        }

        /** 空の表から始める [Builder] */
        @JvmStatic
        public fun builder(): Builder = Builder()

        /** 配列か表の値 [value] を包む（内部用） */
        @JvmSynthetic
        internal fun wrap(value: DeviceValue): DeviceTable = DeviceTable(value)

        /**
         * [keys]（どれも整数か、[wellFormedText] にそろえた文字列）と [values] の組の値（内部用。渡した配列は後で変えない）。
         * 組は [KEY_ORDER] に並べて持ち、キーが 1..n なら配列にする。同じキーが 2 回あれば、[replace] なら後のものを残し、
         * そうでなければ `null`
         */
        @JvmSynthetic
        internal fun tableValue(keys: Array<DeviceValue>, values: Array<DeviceValue>, replace: Boolean): DeviceValue? {
            var sortedKeys = keys
            var sortedValues = values
            if (!(1 until keys.size).all { KEY_ORDER.compare(keys[it - 1], keys[it]) < 0 }) {
                // 同じキーは入れた順に並ぶ（安定な並べ替え）ので、後のものが最後に来る
                val order = keys.indices.sortedWith { a, b -> KEY_ORDER.compare(keys[a], keys[b]) }
                val kept = order.filterIndexed { i, at -> i + 1 == order.size || KEY_ORDER.compare(keys[at], keys[order[i + 1]]) != 0 }
                if (!replace && kept.size != keys.size) return null
                sortedKeys = Array(kept.size) { keys[kept[it]] }
                sortedValues = Array(kept.size) { values[kept[it]] }
            }
            // 並べ替えてあるので、端を見れば 1..n と分かる
            val n = sortedKeys.size
            val last = sortedKeys.lastOrNull()
            val array = last == null ||
                last.type == DeviceValue.Type.INTEGER && last.asLong() == n.toLong() && sortedKeys[0].asLong() == 1L
            return if (array) DeviceValue.arrayUnsafe(sortedValues) else DeviceValue.tableUnsafe(sortedKeys, sortedValues)
        }
    }
}

/**
 * [s] を UTF-8 で往復した形（対になっていないサロゲートを `?` にしたもの。#1293）。なければ [s] をそのまま返す。
 * 保存とバイト数の計算（`DeviceLimits.utf8Length`）が `?` の 1 バイトなので、それにそろえる
 */
@JvmSynthetic
internal fun wellFormedText(s: String): String {
    var out: StringBuilder? = null
    var i = 0
    while (i < s.length) {
        if (Character.isSurrogate(s[i])) {
            if (Character.isHighSurrogate(s[i]) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) {
                i++
            } else {
                val b = out ?: StringBuilder(s).also { out = it }
                b.setCharAt(i, '?')
            }
        }
        i++
    }
    return out?.toString() ?: s
}
