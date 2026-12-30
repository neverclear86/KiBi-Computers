package pro.ikili.kibicomputers.core.device

import pro.ikili.kibicomputers.api.device.DeviceTable
import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.api.device.wellFormedText
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.kernel.vfs.fsError

/**
 * WIT の `list<value>`（配列・表の見出しと中身を平らに並べたもの）と、[DeviceValue] の木の間の変換と検査（#1293、ADR 1293）。
 * p1（線形メモリ）と p2（`CanonValue`）の両方が使い、同じ入力に同じ誤りを返す。
 */
internal object DeviceValueCodec {
    // `kibi:kernel/types` の value の判別子（宣言の順）
    const val NONE: Int = 0
    const val INTEGER: Int = 1
    const val FLOAT: Int = 2
    const val BOOLEAN: Int = 3
    const val TEXT: Int = 4
    const val BYTES: Int = 5
    const val ARRAY: Int = 6
    const val TABLE: Int = 7

    /** ゲストが渡した平らな並び。どの関数も [index] は `0 until size` */
    interface Source {
        /** 並びの長さ（見出しも数える） */
        val size: Int

        /** 判別子 */
        fun tag(index: Int): Int

        /** 見出し（[ARRAY]・[TABLE]）の数（u32） */
        fun count(index: Int): Long

        /** [TEXT]・[BYTES] の中身のバイト数（u32） */
        fun length(index: Int): Long

        /** 中身のバイト数の合計が決まり、上限に収まると分かった（中身を読む前に 1 回だけ呼ぶ） */
        fun onPayload(bytes: Long)

        /** 見出しでない値を読む。読めなければ [FsException] */
        fun read(index: Int): DeviceValue
    }

    /**
     * 引数の並び [source] を読む。個数が [DeviceLimits.MAX_VALUES] 以下であることは、呼ぶ側が先に確かめる。確かめる順は:
     * 判別子（知らなければ `INVAL`）と中身のバイト数の合計（`TOOBIG`）→ 見出しの数（残りに足りなければ `INVAL`）・段（`TOOBIG`）・
     * 表のキーの種類（`INVAL`）→ 各値の中身（[Source.read]）→ 表のキーの重複（`INVAL`）
     */
    @Throws(FsException::class)
    fun lift(source: Source): List<DeviceValue> {
        var payload = 0L
        for (i in 0 until source.size) {
            when (val tag = source.tag(i)) {
                TEXT, BYTES -> payload += source.length(i)
                NONE, INTEGER, FLOAT, BOOLEAN, ARRAY, TABLE -> {}
                else -> fsError(Errno.INVAL, "value の判別子が不正（$tag）")
            }
        }
        if (payload > DeviceLimits.MAX_PAYLOAD_BYTES) {
            fsError(Errno.TOOBIG, "text・bytes の合計は ${DeviceLimits.MAX_PAYLOAD_BYTES} バイトまで（$payload）")
        }
        var next = 0
        while (next < source.size) next = checkShape(source, next, 0)
        source.onPayload(payload)
        return Reader(source).readAll()
    }

    /** [index] の値の形を確かめ、その次の値の位置を返す。[depth] は外側の段の数。段の上限を先に見るので、深い入力でも再帰は浅い */
    private fun checkShape(source: Source, index: Int, depth: Int): Int {
        val tag = source.tag(index)
        if (tag != ARRAY && tag != TABLE) return index + 1
        if (depth >= DeviceLimits.MAX_DEPTH) fsError(Errno.TOOBIG, "入れ子は ${DeviceLimits.MAX_DEPTH} 段まで")
        // 表の n は組の数なので、値は 2n 個（u32 のままだと桁があふれる）
        val children = source.count(index) * if (tag == TABLE) 2 else 1
        if (children > source.size - index - 1) fsError(Errno.INVAL, "見出しの数に、続く値が足りない（$children）")
        var next = index + 1
        for (k in 0 until children.toInt()) {
            if (next >= source.size) fsError(Errno.INVAL, "見出しの数に、続く値が足りない")
            if (tag == TABLE && k % 2 == 0) {
                val key = source.tag(next)
                if (key != TEXT && key != INTEGER) fsError(Errno.INVAL, "表のキーが text でも integer でもない（判別子 $key）")
            }
            next = checkShape(source, next, depth + 1)
        }
        return next
    }

    /** 形を確かめた並びを木にする */
    private class Reader(private val source: Source) {
        private var next = 0
        private var duplicate = false

        fun readAll(): List<DeviceValue> {
            val out = ArrayList<DeviceValue>()
            while (next < source.size) out += read()
            // 中身の誤りを先に返すため、キーの重複は全部読んでから断る
            if (duplicate) fsError(Errno.INVAL, "同じ表に同じキーが 2 回ある")
            return out
        }

        private fun read(): DeviceValue {
            val i = next++
            return when (source.tag(i)) {
                ARRAY -> DeviceValue.arrayUnsafe(Array(source.count(i).toInt()) { read() })
                TABLE -> {
                    val n = source.count(i).toInt()
                    val keys = Array(n) { DeviceValue.none() }
                    val values = keys.copyOf()
                    for (k in 0 until n) {
                        keys[k] = read()
                        values[k] = read()
                    }
                    DeviceTable.tableValue(keys, values, replace = false) ?: DeviceValue.none().also { duplicate = true }
                }
                else -> source.read(i)
            }
        }
    }

    /**
     * 値の並びを、ゲストに渡す平らな並びにする。配列・表は見出しとして 1 個（中身は後に続く。数は [DeviceValue.childCount]）。
     * text は、数えたバイト数と書くバイト数がそろうように、[wellFormedText] の形にする。[values] は上限を確かめたもの
     */
    fun flatten(values: List<DeviceValue>): List<DeviceValue> {
        val out = ArrayList<DeviceValue>(values.size)
        for (v in values) flattenInto(out, v)
        return out
    }

    private fun flattenInto(out: MutableList<DeviceValue>, v: DeviceValue) {
        when (v.type) {
            DeviceValue.Type.TEXT -> {
                val text = v.asText()
                val sent = wellFormedText(text)
                out += if (sent === text) v else DeviceValue.of(sent)
            }
            DeviceValue.Type.ARRAY -> {
                out += v
                for (e in v.elementsUnsafe()) flattenInto(out, e)
            }
            DeviceValue.Type.TABLE -> {
                out += v
                val keys = v.keysUnsafe()
                val elements = v.elementsUnsafe()
                for (i in keys.indices) {
                    flattenInto(out, keys[i])
                    flattenInto(out, elements[i])
                }
            }
            else -> out += v
        }
    }
}
