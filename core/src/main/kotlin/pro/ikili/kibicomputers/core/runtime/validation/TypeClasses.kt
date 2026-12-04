package pro.ikili.kibicomputers.core.runtime.validation

import run.endive.wasm.types.FieldType
import run.endive.wasm.types.SubType
import run.endive.wasm.types.TypeSection
import run.endive.wasm.types.ValType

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
            for ((pos, st) in subTypes.withIndex()) {
                h = hashSubType(h, st, base, size, rep, base + pos) ?: return null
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
        val unique = BooleanArray(n)
        for (g in 0 until groups) {
            if (shared[g]) continue
            for (t in groupBase[g] until groupBase[g + 1]) unique[t] = true
        }
        return unique
    }

    /** 型 [st]（平らな番号 [self]。グループは [base] から [size] 個）を [h] に足す。外への参照を作れなければ `null` */
    private fun hashSubType(h0: Long, st: SubType, base: Int, size: Int, rep: IntArray, self: Int): Long? {
        var h = mix(h0, if (st.isFinal) 1L else 2L)
        val supers = st.typeIdx()
        h = mix(h, supers.size.toLong())
        for (s in supers) h = mix(h, ref(s, base, size, rep) ?: return null)
        val comp = st.compType()
        val func = comp?.funcType()
        val struct = comp?.structType()
        val array = comp?.arrayType()
        when {
            func != null -> {
                h = mix(mix(mix(h, KIND_FUNC), func.params().size.toLong()), func.returns().size.toLong())
                for (v in func.params()) h = valType(h, v, base, size, rep) ?: return null
                for (v in func.returns()) h = valType(h, v, base, size, rep) ?: return null
            }
            struct != null -> {
                val fields = struct.fieldTypes()
                h = mix(mix(h, KIND_STRUCT), fields.size.toLong())
                for (f in fields) h = field(h, f, base, size, rep) ?: return null
            }
            array != null -> h = field(mix(h, KIND_ARRAY), array.fieldType(), base, size, rep) ?: return null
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

    /** 参照先 [idx] を、Endive の `refIdxCanonicallyEquals` が等しいとみなすものどうしで同じ値にする。後ろ・範囲の外は `null` */
    private fun ref(idx: Int, base: Int, size: Int, rep: IntArray): Long? = when {
        idx < 0 -> ABSTRACT + idx // 抽象の型の code（負）
        idx >= base + size || idx >= rep.size -> null
        idx >= base -> INSIDE + (idx - base)
        else -> OUTSIDE + rep[idx]
    }

    /** 64 ビットのハッシュ [h] に [v] を混ぜる */
    private fun mix(h: Long, v: Long): Long {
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
