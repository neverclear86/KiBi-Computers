package pro.ikili.kibicomputers.core.runtime.validation

import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.engine.endive.wasm.types.CompType
import pro.ikili.kibicomputers.engine.endive.wasm.types.TypeSection
import pro.ikili.kibicomputers.engine.endive.wasm.types.ValType

/**
 * 型の表の、サブタイプの比べの手間に関わる形（#1038）。自前の読み手（[ModulePrescan] の型のセクション）と、Endive が読んだ型の表の
 * 両方から同じ形で作り、同じ [TypeCosts.compute] に通す（2 つの読み方が食い違っても、どちらの表にも上限が効くように）。
 *
 * 型（平らな番号。rec グループの中の型を 1 つずつ数えた番号）ごとに、形（関数・struct・array）、親の型の番号、要素（関数なら引数と戻り値、
 * struct ならフィールド、array なら要素。参照の型が具体的な型を指せばその番号、ほかは -1）を持つ。
 */
internal class TypeShape {
    var count: Int = 0
        private set
    private var kind = ByteArray(16)
    private var superOf = IntArray(16)
    private var group = IntArray(16)
    private var elemStart = IntArray(17)
    private var paramCount = IntArray(16)
    private var elems = IntArray(16)
    private var elemCount = 0
    private var groupBase = IntArray(8)
    private var groups = 0

    /**
     * 構造の確認が断る形（親が 2 つ以上・形の分からない型・自分より前にない親）があるか（[of] の `strict` が false のときだけ true になりうる）。
     * この形では、ここでの数え方（先頭の親だけ・要素のない struct）と [TypeClasses] の読み方が食い違うので、両方を合わせた細かい数え方
     * （成功の上界・字句。#1160）をやめ、[TypeCosts] の `cmp` だけを使う
     */
    var irregular: Boolean = false
        private set

    /** rec グループを 1 つ始める */
    fun beginGroup() {
        if (groups + 1 >= groupBase.size) groupBase = groupBase.copyOf(groupBase.size * 2)
        groupBase[groups] = count
        groups++
        groupBase[groups] = count
    }

    /** 型を 1 つ始める。[superIdx] は親の型の番号（なければ -1） */
    fun beginType(k: Int, superIdx: Long) {
        if (count + 1 >= kind.size) {
            val n = kind.size * 2
            kind = kind.copyOf(n)
            superOf = superOf.copyOf(n)
            group = group.copyOf(n)
            paramCount = paramCount.copyOf(n)
            elemStart = elemStart.copyOf(n + 1)
        }
        kind[count] = k.toByte()
        // 番号が Int に収まらない親は、どの型よりも後ろ（compute が断る）
        superOf[count] = if (superIdx < 0) -1 else superIdx.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (superIdx >= count) irregular = true
        group[count] = groups - 1
        elemStart[count] = elemCount
        paramCount[count] = 0
        count++
        elemStart[count] = elemCount
        groupBase[groups] = count
    }

    /** 今の型に要素を 1 つ足す（[heapType] は具体的な型の番号か -1） */
    fun addElem(heapType: Int) {
        if (elemCount == elems.size) elems = elems.copyOf(elems.size * 2)
        elems[elemCount++] = heapType
        elemStart[count] = elemCount
    }

    /** 今の関数の型の、ここまでの要素を引数とする（後ろは戻り値） */
    fun markParams() {
        paramCount[count - 1] = elemCount - elemStart[count - 1]
    }

    /** 自前の読み手で、平らな番号 [t] の型の要素の数 */
    fun elemsOf(t: Int): Int = elemStart[t + 1] - elemStart[t]

    internal fun kindOf(t: Int): Int = kind[t].toInt()
    internal fun superOf(t: Int): Int = superOf[t]
    internal fun groupOf(t: Int): Int = group[t]
    internal fun groupCount(): Int = groups
    internal fun groupBase(g: Int): Int = groupBase[g]
    internal fun groupSize(g: Int): Int = groupBase[g + 1] - groupBase[g]
    internal fun elem(t: Int, i: Int): Int = elems[elemStart[t] + i]
    internal fun params(t: Int): Int = paramCount[t]

    companion object {
        const val FUNC: Int = 0
        const val STRUCT: Int = 1
        const val ARRAY: Int = 2

        /** 値の型 [v] が具体的な型を指す参照なら、その番号。ほかは -1 */
        fun heapOf(v: ValType?): Int = if (v != null && v.isReference() && v.typeIdx() >= 0) v.typeIdx() else -1

        /**
         * Endive が読んだ型の表 [types] から作る。[strict] でなければ（燃料の挿入。#1114）、親が 2 つ以上の型は先頭の親だけを数え、
         * 形の分からない型は要素のない struct と数える（断らない）
         */
        fun of(types: TypeSection, strict: Boolean = true): TypeShape {
            val shape = TypeShape()
            for (g in 0 until types.typeCount()) {
                shape.beginGroup()
                for (st in types.getRecType(g).subTypes()) {
                    val supers = st.typeIdx()
                    // 親が 2 つ以上は自前の読み手が断る。Endive の表でも同じに断る
                    if (supers.size > 1 && strict) fail("型 ${shape.count} の親の型の数 ${supers.size} が上限 1 を超える（仕様では親は 1 つまで）")
                    val superIdx = if (supers.isEmpty()) -1L else supers[0].toLong() and 0xFFFF_FFFFL
                    if (supers.size > 1) shape.irregular = true
                    // 合成の型を持たない SubType（Endive の builder で作れる）も「形の分からない型」に入れる
                    val comp: CompType? = st.compType()
                    val func = comp?.funcType()
                    val struct = comp?.structType()
                    val array = comp?.arrayType()
                    when {
                        func != null -> {
                            shape.beginType(FUNC, superIdx)
                            for (p in func.params()) shape.addElem(heapOf(p))
                            shape.markParams()
                            for (r in func.returns()) shape.addElem(heapOf(r))
                        }
                        struct != null -> {
                            shape.beginType(STRUCT, superIdx)
                            for (f in struct.fieldTypes()) shape.addElem(heapOf(f.storageType().valType()))
                        }
                        array != null -> {
                            shape.beginType(ARRAY, superIdx)
                            shape.addElem(heapOf(array.fieldType().storageType().valType()))
                        }
                        strict -> fail("型 ${shape.count} の形が分からない")
                        else -> {
                            shape.irregular = true
                            shape.beginType(STRUCT, superIdx)
                        }
                    }
                }
            }
            return shape
        }
    }
}

/**
 * 型の表から作る、Endive の検証の値 1 つの手間の重み（#1038）。
 *
 * Endive 1.2.0 の検証は、オペランドを 1 つ確かめるたびに `ValType.matches` を呼ぶ。期待する型が具体的な型で、実際の型と番号が違えば、
 * `ValType.heapTypeSubtype` が実際の型の親の鎖を再帰で 1 段ずつたどり、段ごとに `TypeSection.canonicallyEquivalent` を呼ぶ。後者は、
 * 2 つの rec グループの大きさと中の位置が違えばすぐ false を返すが、同じなら 位置 0 から順に 1 つずつ構造で比べ（グループの外への参照は
 * 結果を覚えずに再帰で比べ直す。指数の手間になりうる）、最初に食い違った位置で止まる。食い違うまでの位置は、外への参照の再帰も全部たどる。そこで、期待する型 e の比べ 1 回の手間の上界を
 *
 * - `cmp(e) = 鎖の深さの最大 + （e のグループに相手のグループがあれば）(鎖の深さの最大 + 1) × eff(e のグループ)`
 * - `eff(G) = 相手と形が一致する先頭の位置の型の大きさ（要素・親・型そのもの）の合計 + 食い違う位置の親の参照 + Σ（それらの外への参照 r について、r のグループに相手がいれば eff(r のグループ)）`
 *
 * で見積もる（相手は、大きさが同じ別のグループ。位置ごとの形（種類・要素の数・親の有無）が先頭から一番長く一致する相手で数える。
 * 位置 0 で食い違い、位置 0 に親もないグループの比べは O(1) で終わる）。ここで次を断る（どれも、どのモジュールにも当てる）。
 *
 * - 親の型の番号が自分より前にない（WebAssembly の仕様（GC）どおり。Endive 1.2.0 は同じ rec グループの前向きの参照・自分自身も受け付け、
 *   循環した親で `heapTypeSubtype` が止まらなくなる）
 * - 親の鎖の深さ（[ModuleLimits.maxSubtypeDepth]）
 * - 比べ 1 回の手間（[ModuleLimits.maxTypeComparisonWork]）と、比べの再帰の深さ（[ModuleLimits.maxTypeComparisonDepth]。Endive の再帰は
 *   スタックを使うので、スレッドのスタックの大きさで結果が変わらないよう、数えた深さで断る）
 *
 * 自前の計算は再帰で書かず、平らな番号順・グループ順のループで作る（グループの外への参照は、正しいモジュールなら前のグループを指す。
 * 後ろへの参照は Endive が `validateTypes` で断るので、重さ 1 と数える）。値は上限 + 1 で飽和させる。
 */
internal class TypeCosts private constructor(
    private val shape: TypeShape,
    /** 型ごとの比べの手間の上界（全部 0 なら null） */
    private val cmp: LongArray?,
    /** 鎖の深さの最大 */
    val maxDepth: Int,
    /**
     * 成功する比べの手間の上界（#1118・#1160。[compute]・[bounded] に同値類（`unique`）を渡したときの、[TypeShape.irregular] でない形だけ。
     * ほかは [cmp] と同じ）。検証の重み（[compareUnits]）と、コンパイルの見積もりの [successSteps] が読む
     */
    private val validationSteps: LongArray? = cmp,
    /** 型ごとの、`canonicallyEquivalent` 1 回の手間の上界（相手のグループがなければ 0。#1140） */
    private val equivalence: LongArray? = null,
) {
    /** 期待する型が具体的な型 [heapType]（ほかは -1 か範囲の外）の値 1 つを確かめる重み（単位の 1 は、値 1 つの確かめ） */
    fun weight(heapType: Int): Long = 1 + compareUnits(heapType)

    /**
     * Endive の検証での、具体的な型 [heapType] との比べ 1 回の重み（値 1 つの確かめを単位にしたもの。[COMPARE_STEPS_PER_UNIT] 段で 1）。
     * [compute]・[bounded] に同値類を渡したときは、構造で等しい別の型がない型を、成功する比べの上界（下にある鎖の長さ）で数える
     * （#1118・#1160）。ただし [TypeShape.irregular] の形（親が 2 つ以上・形の分からない型・自分より前にない親）は、同値類を渡しても
     * [compareSteps] と同じ（`cmp`）のまま
     */
    fun compareUnits(heapType: Int): Long {
        val c = validationSteps ?: return 0
        if (heapType < 0 || heapType >= c.size) return 0
        return (c[heapType] + COMPARE_STEPS_PER_UNIT - 1) / COMPARE_STEPS_PER_UNIT
    }

    /**
     * 期待する型が具体的な型 [heapType]（ほかは -1 か範囲の外で、0）のときの、比べ 1 回の手間の上界（段の数。`heapTypeSubtype` の 1 回、
     * `canonicallyEquivalent` の要素 1 つが 1 段）。失敗する比べも抑える。燃料の挿入（#1114。`TypeComparePlan` が、字句で細かくする元にする。#1160）が使う
     */
    fun compareSteps(heapType: Int): Long {
        val c = cmp ?: return 0
        if (heapType < 0 || heapType >= c.size) return 0
        return c[heapType]
    }

    /**
     * 期待する型が具体的な型 [heapType] のときの、成功する比べ 1 回の手間の上界（段の数。範囲の外は 0。#1160）。[compute]・[bounded] に
     * 同値類を渡したときは、構造で等しい別の型がない型を、下にある鎖の長さで数える（[compute] の説明）。同値類を渡さなかったとき、
     * [TypeShape.irregular] の形のときは [compareSteps] と同じ。
     * 失敗する比べは抑えないので、検証を通ったモジュールの比べ（コンパイルの見積もり。`CompileWork` の D）だけに使う
     */
    fun successSteps(heapType: Int): Long {
        val c = validationSteps ?: return 0
        if (heapType < 0 || heapType >= c.size) return 0
        return c[heapType]
    }

    /**
     * 期待する型が具体的な型 [heapType] のときの、`canonicallyEquivalent` 1 回（実際の型の親の鎖の 1 段ごとに呼ぶ）の手間の上界
     * （段の数。e のグループに相手のグループがなければ 0。ほかは 0）。[compareSteps] は、鎖の段の数を深さの最大で数えたもの。
     * 実際の型ごとの鎖の深さが分かるところ（`CompileWork` の関数の型の照合。#1140）で使う
     */
    fun equivalenceSteps(heapType: Int): Long {
        val c = equivalence ?: return 0
        if (heapType < 0 || heapType >= c.size) return 0
        return c[heapType]
    }

    /** 型 [t] の要素 [i] の比べの重み */
    fun elemCompareUnits(t: Int, i: Int): Long = compareUnits(shape.elem(t, i))

    /** 型の数 */
    val count: Int get() = shape.count

    /**
     * 型 [t] と `canonicallyEquivalent` で比べて O(1) で終わらない（親の参照や要素を比べる）かもしれない型どうしで同じになる値（#1140）。
     * Endive は、グループの大きさ・グループの中の位置が違えば、また位置 0 の親の数・種類・引数と戻り値（要素）の数が違えば、要素を比べずに
     * false を返す。位置 0 に親があれば、親の参照を種類より先に比べるので、種類と要素の数は入れない。値が違う型どうしの比べは O(1)
     * （ハッシュがぶつかれば、比べうるものとして数えるだけ）
     */
    fun equivalenceKey(t: Int): Long {
        if (t !in 0 until shape.count) return -1
        val g = shape.groupOf(t)
        val base = shape.groupBase(g)
        var h = mix(mix(1L, shape.groupSize(g).toLong()), (t - base).toLong())
        if (shape.superOf(base) != -1) return mix(h, 1L)
        h = mix(mix(h, 2L + shape.kindOf(base)), shape.elemsOf(base).toLong())
        return mix(h, shape.params(base).toLong())
    }

    private fun mix(h: Long, v: Long): Long = TypeClasses.mix(h, v)

    /** 型 [t] の rec グループの番号（範囲の外なら -1） */
    fun groupOf(t: Int): Int = if (t in 0 until shape.count) shape.groupOf(t) else -1

    /** 型 [t] の親の型の番号（ないか範囲の外なら -1。親が 2 つ以上の不正な形は先頭の親） */
    fun superOf(t: Int): Int = if (t in 0 until shape.count) shape.superOf(t) else -1

    fun isFunc(t: Int): Boolean = t in 0 until shape.count && shape.kindOf(t) == TypeShape.FUNC
    fun isStruct(t: Int): Boolean = t in 0 until shape.count && shape.kindOf(t) == TypeShape.STRUCT
    fun isArray(t: Int): Boolean = t in 0 until shape.count && shape.kindOf(t) == TypeShape.ARRAY
    fun elems(t: Int): Int = if (t in 0 until shape.count) shape.elemsOf(t) else 0

    /** 関数の型 [t] の引数の数（関数の型でなければ 0） */
    fun paramCount(t: Int): Int = if (isFunc(t)) shape.params(t) else 0

    /** 関数の型 [t] の戻り値の数（関数の型でなければ 0） */
    fun resultCount(t: Int): Int = if (isFunc(t)) shape.elemsOf(t) - shape.params(t) else 0

    /** 関数の型 [t] の引数を確かめる重み（関数の型でなければ 0） */
    fun paramWeight(t: Int): Long {
        if (!isFunc(t)) return 0
        var w = 0L
        for (i in 0 until shape.params(t)) w += weight(shape.elem(t, i))
        return w
    }

    /** 関数の型 [t] の戻り値を確かめる重み（関数の型でなければ 0） */
    fun resultWeight(t: Int): Long {
        if (!isFunc(t)) return 0
        var w = 0L
        for (i in shape.params(t) until shape.elemsOf(t)) w += weight(shape.elem(t, i))
        return w
    }

    /** 関数の型の、引数と戻り値の重みの合計の最大 */
    val maxSignatureWeight: Long

    /** 値 1 つの重みの最大（どの具体的な型を期待しても、これを超えない） */
    val maxValueWeight: Long

    init {
        var sig = 0L
        for (t in 0 until shape.count) if (shape.kindOf(t) == TypeShape.FUNC) sig = maxOf(sig, paramWeight(t) + resultWeight(t))
        maxSignatureWeight = sig
        var v = 1L
        if (cmp != null) for (t in cmp.indices) v = maxOf(v, weight(t))
        maxValueWeight = v
    }

    /**
     * 親のある型ごとに、Endive の `validateTypes` が親の要素と 1 つずつ比べる手間（比べの重みの分だけ。要素の数は型のセクションのバイト数に比例する）を
     * [each] に渡す。比べの重みは、期待する型で決まる。関数の型の引数は反変で比べる（`typeMatches(親の引数, 子の引数)`）ので、期待する型は
     * 子の引数の型。戻り値は共変なので親の戻り値の型。struct・array の要素は、可変だと両向きで比べうるので、親と子の大きい方で数える
     */
    fun forEachSubtypeCheck(each: (Long) -> Unit) {
        if (cmp == null) return
        for (t in 0 until shape.count) {
            val s = shape.superOf(t)
            if (s < 0 || s >= shape.count) continue
            var w = 0L
            val n = shape.elemsOf(s)
            val childN = if (t in 0 until shape.count) shape.elemsOf(t) else 0
            val params = if (shape.kindOf(s) == TypeShape.FUNC && shape.kindOf(t) == TypeShape.FUNC) minOf(shape.params(s), shape.params(t)) else 0
            val func = shape.kindOf(s) == TypeShape.FUNC
            for (i in 0 until n) {
                val parentUnits = compareUnits(shape.elem(s, i))
                w += when {
                    // 引数: 期待する型は子の引数（子の引数の数が足りない不正な形は、親の型で数える）
                    func && i < shape.params(s) -> if (i < params) compareUnits(shape.elem(t, i)) else parentUnits
                    func -> parentUnits
                    i < childN -> maxOf(parentUnits, compareUnits(shape.elem(t, i)))
                    else -> parentUnits
                }
            }
            each(w)
        }
    }

    companion object {
        /**
         * 比べの 1 段（`heapTypeSubtype` の 1 回、`canonicallyEquivalent` の要素 1 つ）を、値 1 つの確かめ（`popVal`）の何分の 1 と数えるか。
         * 比べの 1 段は割り当てをしない数十ナノ秒の処理で、オペランドが足りないときの `popVal`（例外を積む。約 1.3 µs・800 バイト）より軽い
         */
        const val COMPARE_STEPS_PER_UNIT: Long = 4

        private const val NONE = -1

        /**
         * [shape] から作り、上限（[limits]）を当てる。だめなら [WasmLoadException]。
         *
         * [unique]（[TypeClasses.uniqueTypes]。型ごとに、構造で等しい別の型がなければ `true`）を渡すと、検証の比べの重み（[compareUnits]）を
         * 成功する比べの上界で数える（#1118）。期待する型 e に等しい別の型がなければ、Endive の `heapTypeSubtype` が true を返すのは、
         * 番号が同じとき（`matchesRef` が比べずに返す）か、実際の型の親の鎖が e に届くとき（親を先にたどり、届けば `canonicallyEquivalent` を
         * 呼ばずに返す）だけなので、手間は e の下にある鎖の長さで済む。失敗する比べは、[ModulePrescan] の検証のなぞり（[ModulePrescan.check] は
         * この手間の確かめの後になぞる）が最初の 1 回で断り（手間は [ModuleLimits.maxTypeComparisonWork] まで）、なぞりを通ったモジュールの
         * Endive の検証では起きない。上限で断る守り（親の位置・鎖の深さ・比べ 1 回の手間と再帰の深さ）と、[compareSteps]
         * （燃料の `TypeComparePlan` が字句で細かくする元の上界。#1160 で、コンパイルの見積もりは [successSteps] を使うようになった）は変えない
         */
        @Throws(WasmLoadException::class)
        fun compute(shape: TypeShape, limits: ModuleLimits, unique: BooleanArray? = null): TypeCosts =
            build(shape, limits.maxSubtypeDepth, limits.maxTypeComparisonWork, limits.maxTypeComparisonDepth, strict = true, unique)

        /**
         * [shape] から、上限で断らずに作る（燃料の挿入。#1114）。挿入の出力がバイト列だけで決まるよう、[ModuleLimits] によらない
         * 決まった値 [maxSteps] で比べ 1 回の手間を止める（超えた型は [maxSteps]）。自分より前にない親は、ないものと数える
         * （構造の確認が断る形。上限なしの読み込みでも、ここは止まる）。[unique] を渡すと、[successSteps] を成功する比べの上界で数える
         * （#1160）。[TypeShape.irregular] の形（自分より前にない親・親が 2 つ以上・形の分からない型）では、[unique] を渡しても使わず
         * [successSteps] は [compareSteps] と同じ。[compareSteps] は変わらない
         */
        fun bounded(shape: TypeShape, maxSteps: Long, unique: BooleanArray? = null): TypeCosts =
            build(shape, Int.MAX_VALUE, maxSteps, Int.MAX_VALUE, strict = false, unique)

        private fun build(
            shape: TypeShape,
            maxSubtypeDepth: Int,
            maxWork: Long,
            maxNest: Int,
            strict: Boolean,
            unique: BooleanArray? = null,
        ): TypeCosts {
            val n = shape.count
            // 親の番号と鎖の深さ。親が自分より前にあることを確かめてから深さを足すので、ループ 1 回で出る
            var depth: IntArray? = null
            var maxDepth = 0
            for (t in 0 until n) {
                val s = shape.superOf(t)
                if (s == NONE) continue
                if (s >= t) {
                    if (strict) fail("型 $t の親の型 $s が自分より前にない（仕様では親は前の型）")
                    continue
                }
                val d = (depth ?: IntArray(n).also { depth = it })
                d[t] = d[s] + 1
                if (d[t] > maxSubtypeDepth) fail("型 $t のサブタイプの鎖の深さ ${d[t]} が上限 $maxSubtypeDepth を超える")
                if (d[t] > maxDepth) maxDepth = d[t]
            }
            val groups = shape.groupCount()
            // Endive の比べ（crossModuleCanonicallyEquivalent）は、グループの大きさが同じなら、位置 0 から順に 1 つずつ（親・種類・要素の数・要素の参照を）比べ、
            // 最初に食い違った位置で止まる。止まるまでの位置では、グループの外への参照の再帰も全部たどる（食い違いが形の外の違いでも、その前の位置は比べ終わっている）。
            // そこで、同じ大きさの別のグループ（相手）のうち、位置ごとの形（種類・要素の数・親の有無）が先頭から一番長く一致するものまでを、比べの手間として数える。
            // 形は 64 ビットのハッシュで比べ、ぶつかれば一致が長い側に倒れる。形に入れない違い（isFinal・可変か・値の型の種類など）は一致として数える（多く見積もる側）
            val ph = LongArray(n)
            val prefixCount = HashMap<Long, Int>()
            val sizeCount = HashMap<Int, Int>()
            for (g in 0 until groups) {
                val base = shape.groupBase(g)
                val size = shape.groupSize(g)
                sizeCount.merge(size, 1, Int::plus)
                var h = size.toLong() * -0x61c8864680b583ebL
                for (t in base until base + size) {
                    val v = (shape.kindOf(t).toLong() shl 40) or (shape.elemsOf(t).toLong() shl 1) or (if (shape.superOf(t) != NONE) 1L else 0L)
                    h = (h xor v) * -0x40a7b892e31b1a47L
                    h = h xor (h ushr 29)
                    ph[t] = h
                    prefixCount.merge(h, 1, Int::plus)
                }
            }
            // 相手と形が先頭から一致する位置の数（0 なら、位置 0 で食い違うか、相手がいない）
            val matched = IntArray(groups)
            // 比べが O(1) で終わらない相手がいるか: 位置 0 まで一致するか、位置 0 に親があり（親の参照の比べが食い違いの前に走る）、同じ大きさの別のグループがある
            val partnerOf = BooleanArray(groups)
            var anyPartner = false
            for (g in 0 until groups) {
                val base = shape.groupBase(g)
                val size = shape.groupSize(g)
                if ((sizeCount[size] ?: 0) < 2) continue
                var k = 0
                while (k < size && (prefixCount[ph[base + k]] ?: 0) >= 2) k++
                matched[g] = k
                if (k >= 1 || shape.superOf(base) != NONE) {
                    partnerOf[g] = true
                    anyPartner = true
                }
            }
            fun partner(g: Int) = partnerOf[g]
            if (maxDepth == 0 && !anyPartner) return TypeCosts(shape, null, 0)
            val cap = if (strict) maxWork + 1 else maxWork
            val eff = LongArray(groups)
            val nest = IntArray(groups)
            for (g in 0 until groups) {
                if (!partner(g)) continue
                val base = shape.groupBase(g)
                val end = base + shape.groupSize(g)
                var e = 0L
                var depthHere = 1
                for (t in base until end) {
                    val p = t - base
                    if (p > matched[g]) break
                    // 食い違う位置（p == matched[g]）は、親の参照の比べだけが先に走る。それより前の位置は、要素の参照も全部たどる
                    val full = p < matched[g]
                    e += if (full) 1L + shape.elemsOf(t) + (if (shape.superOf(t) != NONE) 1 else 0) else 1L
                    val s = shape.superOf(t)
                    val refs = if (full) shape.elemsOf(t) else 0
                    for (i in -1 until refs) {
                        val r = if (i < 0) s else shape.elem(t, i)
                        if (r < 0 || r >= base) continue // 抽象の型・グループの中・後ろへの参照は、要素として数えた 1 だけ
                        val rg = shape.groupOf(r)
                        if (!partner(rg)) continue
                        e += eff[rg]
                        if (nest[rg] + 1 > depthHere) depthHere = nest[rg] + 1
                    }
                    if (e >= cap) e = cap
                }
                eff[g] = e
                nest[g] = depthHere
            }
            val cmp = LongArray(n)
            val equivalence = LongArray(n)
            for (t in 0 until n) {
                val g = shape.groupOf(t)
                var c = maxDepth.toLong()
                if (partner(g)) {
                    if (nest[g] > maxNest) fail("型 $t との比べの再帰の深さ ${nest[g]} が上限 $maxNest を超える")
                    c += (maxDepth + 1L) * eff[g]
                    equivalence[t] = minOf(eff[g], maxWork)
                }
                if (c > maxWork) {
                    if (strict) fail("型 $t との比べ 1 回の手間 $c が上限 $maxWork を超える")
                    c = maxWork
                }
                cmp[t] = c
            }
            if (unique == null || unique.size != n || shape.irregular) return TypeCosts(shape, cmp, maxDepth, cmp, equivalence)
            // 型ごとの、下にある鎖の長さ（子は親より後ろなので、後ろから 1 回で出る）
            val below = LongArray(n)
            for (t in n - 1 downTo 0) {
                val s = shape.superOf(t)
                if (s in 0 until t && below[t] + 1 > below[s]) below[s] = below[t] + 1
            }
            // 等しい別の型がある型は今までどおり cmp（鎖の長さは鎖の深さの最大以下なので、cmp を超えない）
            for (t in 0 until n) if (!unique[t]) below[t] = cmp[t]
            return TypeCosts(shape, cmp, maxDepth, below, equivalence)
        }
    }
}

private fun fail(message: String): Nothing = throw WasmLoadException("WASM の構造が上限を超える、または壊れている: $message")
