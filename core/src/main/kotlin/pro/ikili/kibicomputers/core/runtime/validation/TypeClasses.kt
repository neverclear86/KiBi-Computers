package pro.ikili.kibicomputers.core.runtime.validation

import pro.ikili.kibicomputers.engine.endive.wasm.types.FieldType
import pro.ikili.kibicomputers.engine.endive.wasm.types.SubType
import pro.ikili.kibicomputers.engine.endive.wasm.types.TypeSection
import pro.ikili.kibicomputers.engine.endive.wasm.types.ValType

/**
 * Endive が読んだ型の表で、構造で等しい（Endive の `TypeSection.canonicallyEquivalent` が true を返しうる）別の型を持たない型を見分ける（#1118）。
 *
 * Endive 1.2.0 の `crossModuleCanonicallyEquivalent` は、2 つの型の rec グループの大きさとグループの中の位置が同じときだけ、位置ごとに
 * isFinal・親の数・親の参照・種類（関数・struct・array）・要素の数・要素（値の型の opcode、参照なら参照先。フィールドなら可変か・packed）を比べる。
 * 参照先は、抽象の型どうしは code が等しいか、グループの中は相対の位置が等しいか、グループの外は参照先どうしを同じ比べで再帰に比べる。
 * そこで、グループごとに、比べる情報をそのまま（グループの外への参照は、参照先の型の同値類の代表に替えて）64 ビットのハッシュにまとめ、
 * グループの順（外への参照は前のグループを指す）に作る。Endive が等しいとみなす 2 つのグループは必ず同じハッシュになる（比べる情報だけを
 * 入れ、Endive が比べない情報は入れない）。ハッシュがぶつかれば等しいかもしれないと数える（少なく見積もる向きにはならない）。
 *
 * 型 t の同値類は「t のグループのハッシュ・グループの中の位置」で、その代表は同じハッシュの最初のグループの同じ位置の型。
 */
internal object TypeClasses {
    /**
     * 型（平らな番号）ごとに、構造で等しい別の型がなければ `true`。グループの外の後ろ・範囲の外を指す参照（Endive の `validateTypes` が断る）
     * が 1 つでもあれば、同値類を作れないので `null`（呼び出し側は、どの型も等しい別の型がありうるものとして数える）
     */
    fun uniqueTypes(types: TypeSection): BooleanArray? {
        val c = classes(types) ?: return null
        val unique = BooleanArray(c.rep.size)
        for (g in c.shared.indices) {
            if (c.shared[g]) continue
            for (t in c.groupBase[g] until c.groupBase[g + 1]) unique[t] = true
        }
        return unique
    }

    /**
     * 型（平らな番号）ごとの同値類の代表（平らな番号。構造で等しい型どうしは同じ代表になる。ハッシュがぶつかった型も同じになる）。
     * 作れないときは [uniqueTypes] と同じく `null`（#1140）
     */
    fun representatives(types: TypeSection, sink: TokenSink? = null): IntArray? = classes(types, sink)?.rep

    /**
     * Endive の `crossModuleCanonicallyEquivalent` が比べる順の「字句」を受け取る（#1140）。グループごとに [group] を呼び、その中の字句
     * （型ごとの「isFinal と親の数」、親の参照 1 つずつ、「種類と要素の数」、要素 1 つずつ。位置 0 の型の「isFinal と親の数」と
     * 「種類と要素の数」は渡さない（O(1) の分として呼び出し側が数える））ごとに、その字句の手前までのハッシュ
     * （グループの大きさから始まる。ハッシュが同じ 2 つのグループは、そこまでの比べが全部一致しうる）と、字句がグループの外を指す参照なら
     * その番号（ほかは -1。外への参照は再帰で比べる）を [token] に渡す
     */
    interface TokenSink {
        fun group(g: Int)
        fun token(prefix: Long, outside: Int)
    }

    private class Classes(val rep: IntArray, val groupBase: IntArray, val shared: BooleanArray)

    private fun classes(types: TypeSection, sink: TokenSink? = null): Classes? {
        val n = types.subTypeCount()
        val groups = types.typeCount()
        // 型ごとの同値類の代表（平らな番号）
        val rep = IntArray(n)
        val groupBase = IntArray(groups + 1)
        // グループのハッシュ → そのハッシュの最初のグループ
        val first = HashMap<Long, Int>()
        val shared = BooleanArray(groups)
        var base = 0
        for (g in 0 until groups) {
            val subTypes = types.getRecType(g).subTypes()
            val size = subTypes.size
            groupBase[g] = base
            var h = mix(0L, size.toLong())
            sink?.group(g)
            for ((pos, st) in subTypes.withIndex()) {
                h = hashSubType(h, st, base, size, rep, base + pos, sink) ?: return null
            }
            val f = first.putIfAbsent(h, g)
            if (f != null) {
                shared[g] = true
                shared[f] = true
            }
            for (pos in 0 until size) rep[base + pos] = groupBase[f ?: g] + pos
            base += size
        }
        groupBase[groups] = base
        return Classes(rep, groupBase, shared)
    }

    /** 型 [st]（平らな番号 [self]。グループは [base] から [size] 個）を [h] に足す。外への参照を作れなければ `null` */
    private fun hashSubType(h0: Long, st: SubType, base: Int, size: Int, rep: IntArray, self: Int, sink: TokenSink? = null): Long? {
        // 位置 0 の「isFinal と親の数」と「種類と要素の数」は、大きさと位置の確かめと合わせた O(1) の分として、呼び出し側が数える
        val first = self == base
        if (!first) sink?.token(h0, -1)
        var h = mix(h0, if (st.isFinal) 1L else 2L)
        val supers = st.typeIdx()
        h = mix(h, supers.size.toLong())
        for (s in supers) {
            sink?.token(h, outside(s, base))
            h = mix(h, ref(s, base, size, rep) ?: return null)
        }
        if (!first) sink?.token(h, -1)
        val comp = st.compType()
        val func = comp?.funcType()
        val struct = comp?.structType()
        val array = comp?.arrayType()
        when {
            func != null -> {
                h = mix(mix(mix(h, KIND_FUNC), func.params().size.toLong()), func.returns().size.toLong())
                for (v in func.params()) {
                    sink?.token(h, outside(v, base))
                    h = valType(h, v, base, size, rep) ?: return null
                }
                for (v in func.returns()) {
                    sink?.token(h, outside(v, base))
                    h = valType(h, v, base, size, rep) ?: return null
                }
            }
            struct != null -> {
                val fields = struct.fieldTypes()
                h = mix(mix(h, KIND_STRUCT), fields.size.toLong())
                for (f in fields) {
                    sink?.token(h, if (f.storageType().packedType() != null) -1 else outside(f.storageType().valType(), base))
                    h = field(h, f, base, size, rep) ?: return null
                }
            }
            array != null -> {
                h = mix(h, KIND_ARRAY)
                val f = array.fieldType()
                sink?.token(h, if (f.storageType().packedType() != null) -1 else outside(f.storageType().valType(), base))
                h = field(h, f, base, size, rep) ?: return null
            }
            // 形の分からない型は、Endive の比べがいつも false を返す（同じ番号どうしのほかは等しくない）ので、自分の番号を入れて分ける
            else -> h = mix(mix(h, KIND_UNKNOWN), self.toLong())
        }
        return h
    }

    private fun field(h: Long, f: FieldType, base: Int, size: Int, rep: IntArray): Long? {
        val st = f.storageType()
        val m = mix(h, f.mut().ordinal.toLong())
        // 片方でも packed なら、Endive は packed の種類だけを比べる
        val packed = st.packedType()
        return if (packed != null) mix(m, PACKED + packed.ordinal) else valType(mix(m, VALUE), st.valType(), base, size, rep)
    }

    private fun valType(h: Long, v: ValType, base: Int, size: Int, rep: IntArray): Long? {
        val m = mix(h, v.opcode().toLong())
        if (!v.isReference()) return m
        return mix(m, ref(v.typeIdx(), base, size, rep) ?: return null)
    }

    /** 値の型 [v] がグループ（[base] から）の前の型を指す参照なら、その番号。ほかは -1 */
    private fun outside(v: ValType?, base: Int): Int = if (v != null && v.isReference()) outside(v.typeIdx(), base) else -1

    private fun outside(idx: Int, base: Int): Int = if (idx in 0 until base) idx else -1

    /** 参照先 [idx] を、Endive の `refIdxCanonicallyEquals` が等しいとみなすものどうしで同じ値にする。後ろ・範囲の外は `null` */
    private fun ref(idx: Int, base: Int, size: Int, rep: IntArray): Long? = when {
        idx < 0 -> ABSTRACT + idx // 抽象の型の code（負）
        idx >= base + size || idx >= rep.size -> null
        idx >= base -> INSIDE + (idx - base)
        else -> OUTSIDE + rep[idx]
    }

    /** 64 ビットのハッシュ [h] に [v] を混ぜる */
    fun mix(h: Long, v: Long): Long {
        var x = (h xor v) * -0x40a7b892e31b1a47L
        x = x xor (x ushr 29)
        return x * -0x61c8864680b583ebL
    }

    private const val KIND_FUNC = 0x100L
    private const val KIND_STRUCT = 0x200L
    private const val KIND_ARRAY = 0x300L
    private const val KIND_UNKNOWN = 0x400L
    private const val VALUE = 0x500L
    private const val PACKED = 0x600L
    private const val ABSTRACT = 0x1_0000_0000L
    private const val INSIDE = 0x2_0000_0000L
    private const val OUTSIDE = 0x3_0000_0000L
}
