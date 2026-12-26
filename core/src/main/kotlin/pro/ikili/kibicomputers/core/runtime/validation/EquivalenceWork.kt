package pro.ikili.kibicomputers.core.runtime.validation

import pro.ikili.kibicomputers.engine.endive.wasm.types.TypeSection

/**
 * 型の表の同値類（[TypeClasses.representatives]）と、rec グループごとの比べの字句（[TypeClasses.TokenSink]）から求める、別のグループとの
 * `canonicallyEquivalent` 1 回の手間の上界（#1140。#1160 で `CompileWork` から出し、燃料の挿入（`TypeComparePlan`）でも使う）。
 * グループ g の字句は [start] の g 番目から g + 1 番目の手前まで。
 *
 * 字句は [maxTokens] 個まで持ち、超えたら持たない（[usable] が false）。グループごとの手間は [maxSteps] で止める。燃料の挿入では、
 * どちらの値も、字句の順・ハッシュ（[TypeClasses.mix]）と同じく挿入の出力の一部になる（変えたら `Instrumentation.VERSION` を上げる）。
 * 自前の計算は再帰で書かず、並べ替えと二分探索で、字句の数 N に対して O(N log N) の手間と O(N) のヒープで求める。
 */
internal class EquivalenceWork(types: TypeSection, private val costs: TypeCosts, private val maxTokens: Int, private val maxSteps: Long) :
    TypeClasses.TokenSink {
    val start = IntArray(types.typeCount() + 1)
    var prefix = LongArray(64)
        private set
    var outside = IntArray(64)
        private set
    private var size = 0
    private var current = -1

    /** 字句が [maxTokens] 個を超えたので、字句を持たない（[start]・[prefix]・[outside] は使えない） */
    var overflow: Boolean = false
        private set

    /** 型ごとの同値類の代表（[TypeClasses.representatives]。作れなければ null） */
    val rep: IntArray? = TypeClasses.representatives(types, this)

    /** 字句を使った見積もりができるか（同値類を作れて、字句が上限に収まる） */
    val usable: Boolean get() = rep != null && !overflow

    /**
     * 字句ごとの「手前までのハッシュの順位と、外への参照の番号」の組（[exact]。順位は手前までのハッシュの異なる値を並べた中の位置）。
     * 手前までのハッシュが違う字句どうしは、組がいつも違う（ハッシュを混ぜた値で比べると、手前までのハッシュが違う字句とぶつかりうる）
     */
    private val exactKeys: LongArray?

    /**
     * グループごとの、別のグループとの `canonicallyEquivalent` 1 回の手間の上界（字句の単位。字句を作れなければ null）。字句 k を比べるのは、
     * 相手のグループと k の手前まで一致したとき（手前までのハッシュが同じ字句がほかにあるとき）だけなので、その 1 を足す。外への参照の
     * 字句は、相手の参照が同じ番号なら O(1) で、違えば参照先のグループの手間までかかるので、手前までのハッシュが同じで参照の番号が違う字句が
     * ほかにあるときだけ、参照先の手間を足す。参照先は前のグループなので、グループの順に 1 回で求まる。同じグループの中の重なりや
     * 手前までのハッシュのぶつかりは、多めに数えるだけ
     */
    private val recursion: LongArray?

    init {
        group(start.size - 1)
        if (!usable) {
            exactKeys = null
            recursion = null
        } else {
            val all = prefix.copyOf(size).also { it.sort() }
            // 手前までのハッシュの異なる値だけを並べたもの（順位を引く）
            val ranks = LongArray(size)
            var distinct = 0
            for (i in all.indices) if (i == 0 || all[i] != all[i - 1]) ranks[distinct++] = all[i]
            exactKeys = LongArray(size) { k -> (ranks.binarySearch(prefix[k], 0, distinct).toLong() shl 32) or (outside[k] + 1L) }
            val sortedExact = exactKeys.copyOf().also { it.sort() }
            recursion = LongArray(start.size - 1).also { r ->
                for (g in r.indices) {
                    var sum = 0L
                    for (k in start[g] until start[g + 1]) {
                        val same = count(all, prefix[k])
                        if (same < 2) continue
                        val ref = outside[k]
                        sum += 1 + if (ref >= 0 && count(sortedExact, exactKeys[k]) < same) refSteps(ref, r) else 0
                        if (sum >= maxSteps) {
                            sum = maxSteps
                            break
                        }
                    }
                    r[g] = sum
                }
            }
        }
    }

    /** 字句 [k] の、手前までのハッシュと外への参照の番号の組を表す値（参照でない字句は番号 -1 と数える。[usable] のときだけ） */
    fun exact(k: Int): Long = exactKeys!![k]

    /** 並べた [sorted] の中の [h] の数 */
    private fun count(sorted: LongArray, h: Long): Int = upper(sorted, h) - if (h == Long.MIN_VALUE) 0 else upper(sorted, h - 1)

    /** 並べた [sorted] の中で、[h] より大きい最初の位置 */
    private fun upper(sorted: LongArray, h: Long): Int {
        var lo = 0
        var hi = sorted.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (sorted[mid] <= h) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun refSteps(t: Int, r: LongArray?): Long {
        val eq = costs.equivalenceSteps(t)
        val g = costs.groupOf(t)
        return if (r == null || g !in r.indices) eq else minOf(eq, r[g])
    }

    /** 型 [t] と別の型との `canonicallyEquivalent` 1 回の、O(1) の分を除いた手間の上界 */
    fun equivalenceSteps(t: Int): Long = refSteps(t, recursion)

    /**
     * グループ [g] の型と別のグループの型との `canonicallyEquivalent` 1 回の、O(1) の分を除いた手間の上界（字句の単位。[TypeCosts] の
     * `eff` で抑えない、字句だけで数えた値）。字句を作れないか、[g] が範囲の外なら null
     */
    fun groupRecursion(g: Int): Long? = recursion?.getOrNull(g)

    override fun group(g: Int) {
        while (current < g) start[++current] = size
    }

    override fun token(prefix: Long, outside: Int) {
        if (overflow) return
        if (size >= maxTokens) {
            overflow = true
            return
        }
        if (size == this.prefix.size) {
            this.prefix = this.prefix.copyOf(size * 2)
            this.outside = this.outside.copyOf(size * 2)
        }
        this.prefix[size] = prefix
        this.outside[size] = outside
        size++
        start[current + 1] = size
    }
}
