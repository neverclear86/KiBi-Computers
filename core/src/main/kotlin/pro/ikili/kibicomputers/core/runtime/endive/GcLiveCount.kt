package pro.ikili.kibicomputers.core.runtime.endive

import pro.ikili.kibicomputers.core.runtime.fuel.GcCosts
import pro.ikili.kibicomputers.engine.endive.runtime.Instance
import pro.ikili.kibicomputers.engine.endive.runtime.WasmArray
import pro.ikili.kibicomputers.engine.endive.runtime.WasmExternRef
import pro.ikili.kibicomputers.engine.endive.runtime.WasmI31Ref
import pro.ikili.kibicomputers.engine.endive.runtime.WasmStruct

/**
 * インスタンスのグローバルとテーブルから辿れる GC のオブジェクト（struct・array）の大きさを数える（#1002。ADR 0048 の「GC のオブジェクト」）。
 *
 * 待機点型のプロセスが待ち点にいる（WASM のスタックが空の）ときだけ使う。そのとき GC のオブジェクトの根は、グローバルとテーブルと、
 * 巻き戻しで退避した参照（#1059。ローカルとオペランドスタックにあったもの。ADR 0329 の「追記（#1059）」）になる。要素セグメントは式を持つだけで、
 * 評価したオブジェクトは持たない（使うたびに評価し直す）。
 *
 * 大きさは確保のときと同じ見積もり（[GcCosts.Layout]）で数える。実物の大きさ（参照でない要素の配列が `Object[]` を持たないなど）では数えない。
 * 下げた後の `array.copy` が `Object[]` を後から作り、数えていないヒープが増えるため。i31ref は、確保のときと同じく入れる先の型で数える
 * （struct のフィールド・配列の要素の分は [GcCosts.Layout] に入っている。テーブルの分はテーブルの勘定）。グローバルにある i31ref だけは、
 * 定数式の `ref.i31` と同じく 1 つ [GcCosts.I31_BYTES] で数える。
 *
 * 再帰でなく明示のスタックで辿り（長いリストで JVM のスタックを使い切らない）、循環と共有は同一性の集合で 1 回だけ数える。
 * 作業の列は塊をつないだスタック（[ChunkedStack]）で、大きくするときに全部を写さない（配列の走査は取り出しより先なので、幅の広い配列では
 * 走査が終わるまで列が配列の長さまで伸びる。写しの手間は区切りの手間に入らないため。#1122）。
 * 知らない参照（exnref の `WasmException`、ホストのオブジェクトなど）に当たったら、数えずにやめる（数え落として勘定を下げすぎない）。
 * 辿る手間（オブジェクト 1 つで [OBJECT_WORK]、参照のスロット 1 つで 1、グローバル 1 つで 1、根のテーブルは null でないスロット 1 つで 1 と
 * [NULL_SLOTS_PER_WORK] スロットで 1 の走査の分）が [maxWork] を超えたら、やめる（数えていないものが混ざっても必ず終わる）。null のスロットも
 * 走査の分に数える（ほぼ空の大きなテーブルを燃料 0 で走らせない）。グローバルは値の有無にかかわらず 1 つ 1 で数える（null の参照・参照でない
 * グローバルも回る手間はかかる。#1073）。グローバルの分とテーブルの走査の分は、辿る前にまとめて引く（上限を超えるなら 1 つも回らない）
 *
 * **区切って続けられる**（#1095。ADR 0048 の「追記（#1095）」）: [advance] は、進んだ手間（[progress]）が渡した分だけ増えたら止まり、
 * 続きを次の [advance] で辿る。区切りの間の状態（訪れたものの集合・作業の列・途中まで見た配列・struct・テーブルの位置）はこのオブジェクトが持つ。
 * 区切りの間に WASM を動かしてはいけない（まだ見ていないものへの参照を見終わったものへ移されると、数え落として勘定を下げすぎる）。
 * 上限（[maxWork]）は区切っても全体の合計で効かせ、先にまとめて引く分（グローバル・テーブルの走査・オブジェクトのスロット）は、
 * 引くのは最初の 1 回、走査は区切りをまたいでよい（まだ走査していない分は [progress] に入れない）。
 * 1 つの区切りの手間は、渡した分と、オブジェクト 1 つの [OBJECT_WORK]・根 1 つの分の和までしか超えない（大きな配列・struct・テーブルも途中で止まる）。
 * 作業の列から取り出したものが、もう訪れたもの（同じオブジェクトを指す参照）や `extern.convert_any` の包みのときも、取り出し 1 回で 1 の手間に数える
 * （[revisits]。数えないと、同じオブジェクトを指す参照を大量に持つ配列の取り出しが、1 つの区切りの中で全部終わってしまう）。
 * これは上限（[maxWork]）には入れない（上限は、確保した量から見積もった、辿るスロットとオブジェクトの手間の見積もり）。燃料の課金と区切りには入る
 */
internal class GcLiveCount private constructor(
    private val instance: Instance,
    private val layout: GcCosts.Layout,
    private val maxWork: Long,
    private val roots: Array<Any?>,
) {
    private val seen = IdentitySet()
    private val pending = ChunkedStack()

    /** 数えたバイト数 */
    private var live = 0L

    /** 辿った手間（燃料の課金に使う。先にまとめて引いた分を含む） */
    private var work = 0L

    /**
     * 作業の列から取り出したが、新しく数えなかったもの（もう訪れたもの・`extern.convert_any` の包み）の数。1 つ 1 の手間で、
     * [progress]・[totalWork] には入るが、上限（[maxWork]）には入れない
     */
    private var revisits = 0L

    /** 先にまとめて引いたが、まだ走査していない手間（グローバル・テーブルの走査・途中まで見たオブジェクトのスロット） */
    private var deferred = 0L

    /** 途中でやめた */
    private var aborted = false

    /** 辿り終えた */
    private var finished = false

    /** 根の段（[Stage]）と、その中の位置 */
    private var stage = Stage.START
    private var index = 0

    /** 走査しているテーブルのスロット（[Stage.TABLES]。`-1` ならまだそのテーブルの走査の分を引いていない） */
    private var slot = -1

    /** 途中まで見た配列の要素（`null` なら配列を見ていない）と struct、次に見る位置と終わり */
    private var scanRefs: Array<Any?>? = null
    private var scanStruct: WasmStruct? = null
    private var scanAt = 0
    private var scanEnd = 0

    private enum class Stage { START, ROOTS, GLOBALS, TABLES, DONE }

    /** 進んだ手間（辿った手間から、先に引いてまだ走査していない分を除いたもの。区切りに使う） */
    val progress: Long get() = work - deferred + revisits

    /** 辿った手間（やめたときも、そこまでの分。先にまとめて引いた分を含む） */
    val totalWork: Long get() = GcCosts.saturatedAdd(work, revisits)

    /** 作業の列が作った塊の枠の数の合計（テストが、1 回の区切りで作る量が区切りの手間に比例することを確かめる。#1122） */
    val pendingAllocatedSlots: Long get() = pending.allocatedSlots

    /** 終わったか（辿り終えたか、やめた） */
    val done: Boolean get() = finished || aborted

    /** 終わった結果（終わる前は `null`）。やめたら [Result.liveBytes] が `null` */
    fun result(): Result? = when {
        aborted -> Result(null, totalWork)
        finished -> Result(live, totalWork)
        else -> null
    }

    /** 区切りの間の状態を捨てる（kill・閉じたとき。オブジェクトを生かし続けない）。以後は辿らない */
    fun discard() {
        seen.clear()
        pending.clear()
        scanRefs = null
        scanStruct = null
        aborted = true
    }

    private fun charge(n: Long): Boolean {
        work = GcCosts.saturatedAdd(work, n)
        if (work > maxWork) aborted = true
        return !aborted
    }

    /** 先にまとめて引く手間 [n]（走査するまで [progress] に入れない） */
    private fun chargeDeferred(n: Long): Boolean {
        if (!charge(n)) return false
        deferred += n
        return true
    }

    /** 根の値 [ref] を足す（グローバルの値なら [fromGlobal]。グローバルの手間は先に引いているので、ここでは引かない。#1073） */
    private fun root(ref: Any?, fromGlobal: Boolean) {
        if (ref == null || aborted) return
        if (!fromGlobal && !charge(1)) return
        if (ref is WasmI31Ref) {
            if (fromGlobal) live = GcCosts.saturatedAdd(live, GcCosts.I31_BYTES)
            return
        }
        pending.push(ref)
    }

    /**
     * 進んだ手間（[progress]）が [budget] だけ増えるまで辿る（1 以上。`Long.MAX_VALUE` なら終わるまで）。終わったら `true`。
     * 閉じたインスタンスを辿ると Endive の例外が出うる（呼んだ側が扱う）
     */
    fun advance(budget: Long): Boolean {
        val end = GcCosts.saturatedAdd(progress, maxOf(1L, budget))
        while (!done) {
            if (progress >= end) return false
            when {
                scanRefs != null || scanStruct != null -> scan(end)
                pending.isNotEmpty() -> visit(pending.pop())
                else -> nextRoot(end)
            }
        }
        return true
    }

    private fun visit(obj: Any) {
        when (obj) {
            is WasmI31Ref -> Unit
            // `extern.convert_any` が包んだもの: 包みは数えず（確保のときも数えない）、中身を辿る
            is WasmExternRef -> {
                revisits++
                obj.objectValue()?.let { pending.push(it) }
            }
            is WasmStruct -> visitStruct(obj)
            is WasmArray -> visitArray(obj)
            else -> aborted = true
        }
    }

    private fun visitStruct(s: WasmStruct) {
        if (!seen.add(s)) {
            revisits++
            return
        }
        val bytes = layout.structBytes(s.typeIdx())
        val n = s.fieldCount()
        if (bytes < 0 || !charge(OBJECT_WORK)) {
            aborted = true
            return
        }
        if (!chargeDeferred(n.toLong())) return
        live = GcCosts.saturatedAdd(live, bytes)
        if (n == 0) return
        scanStruct = s
        scanAt = 0
        scanEnd = n
    }

    private fun visitArray(a: WasmArray) {
        if (!seen.add(a)) {
            revisits++
            return
        }
        val bytes = layout.arrayBytes(a.typeIdx(), a.length())
        val refs = a.elementRefs()
        if (bytes < 0 || !charge(OBJECT_WORK)) {
            aborted = true
            return
        }
        if (!chargeDeferred((refs?.size ?: 0).toLong())) return
        live = GcCosts.saturatedAdd(live, bytes)
        if (refs == null || refs.isEmpty()) return
        scanRefs = refs
        scanAt = 0
        scanEnd = refs.size
    }

    /** 途中まで見た配列・struct のスロットを、[progress] が [end] に届くまで（か終わりまで）見る */
    private fun scan(end: Long) {
        val refs = scanRefs
        val s = scanStruct
        val stop = scanAt + minOf((end - progress).coerceAtLeast(1L), (scanEnd - scanAt).toLong()).toInt()
        for (i in scanAt until stop) {
            val r = if (refs != null) refs[i] else s!!.fieldRef(i)
            if (r != null && r !is WasmI31Ref) pending.push(r)
        }
        deferred -= (stop - scanAt).toLong()
        scanAt = stop
        if (scanAt >= scanEnd) {
            scanRefs = null
            scanStruct = null
        }
    }

    /** 次の根を 1 つ足す（テーブルは [progress] が [end] に届くまで走査する）。根がなくなったら終わる */
    private fun nextRoot(end: Long) {
        when (stage) {
            Stage.START -> {
                // グローバルは値の有無にかかわらず 1 つ 1 を、回る前にまとめて引く（#1073）
                if (!chargeDeferred(instance.globalCount().toLong())) return
                stage = Stage.ROOTS
                index = 0
            }
            Stage.ROOTS -> {
                if (index < roots.size) {
                    root(roots[index++], fromGlobal = false)
                } else {
                    stage = Stage.GLOBALS
                    index = 0
                }
            }
            Stage.GLOBALS -> {
                if (index < instance.globalCount()) {
                    deferred--
                    root(instance.global(index++).getRefValue(), fromGlobal = true)
                } else {
                    stage = Stage.TABLES
                    index = 0
                    slot = -1
                }
            }
            Stage.TABLES -> scanTable(end)
            Stage.DONE -> finished = true
        }
    }

    private fun scanTable(end: Long) {
        if (index >= instance.tableCount()) {
            stage = Stage.DONE
            finished = true
            return
        }
        val table = instance.table(index)
        if (!table.elementType().isObjectRef()) {
            index++
            return
        }
        val size = table.size()
        if (slot < 0) {
            // 走査の分（NULL_SLOTS_PER_WORK スロットで 1）は、走査する前にまとめて引く（上限を超えるなら 1 スロットも走査しない）
            if (!chargeDeferred(size.toLong() / NULL_SLOTS_PER_WORK)) return
            slot = 0
        }
        // 根を 1 つ足したら（作業の列が空でなくなったら）、先にそれを辿る（1 つずつ足して辿るのと同じ順）
        while (slot < size && progress < end && pending.isEmpty() && !aborted) {
            val j = slot++
            if (slot % NULL_SLOTS_PER_WORK.toInt() == 0) deferred--
            root(table.objRef(j), fromGlobal = false)
        }
        if (slot >= size) {
            index++
            slot = -1
        }
    }

    /**
     * 数えた結果。
     *
     * @property liveBytes 生きている量。途中でやめたら `null`（勘定を下げない）
     * @property work 辿った手間（やめたときも、そこまでの分）
     */
    class Result(val liveBytes: Long?, val work: Long)

    companion object {
        /** オブジェクト 1 つを辿る手間（参照のスロット 1 つが 1） */
        const val OBJECT_WORK: Long = 4

        /** テーブルのスロットを走査する手間（この数のスロットで 1。null のスロットも走査する） */
        const val NULL_SLOTS_PER_WORK: Long = 8

        /**
         * [instance] の根（グローバルとテーブルのスロット）だけで使いうる手間の最大。グローバルは 1 つ 1（null・参照でないものも。#1073）、
         * テーブルは null でないスロット 1 つで 1 で、テーブルの走査の分が加わる。
         * 根はオブジェクトの勘定（数えている量）に入っていない（テーブルはテーブルの勘定）ので、辿る手間の上限にはこれを足す
         */
        fun rootWork(instance: Instance): Long {
            var w = instance.globalCount().toLong()
            for (t in 0 until instance.tableCount()) {
                val table = instance.table(t)
                if (!table.elementType().isObjectRef()) continue
                val n = table.size().toLong()
                w = GcCosts.saturatedAdd(w, n + n / NULL_SLOTS_PER_WORK)
            }
            return w
        }

        /**
         * [instance] のグローバルとテーブルと [roots]（巻き戻しで退避した参照。#1059）から辿れる GC のオブジェクトを数え始める（#1095。
         * [advance] で区切って辿る）。テーブルの import を持つモジュール（ほかのインスタンスのオブジェクトを指しうる）は数えない（`null`）。
         * [roots] の i31ref は数えない（ローカルにあった値で、入れる先の型がない）。[roots] は始めたときの写しを渡す（区切りの間は変わらない）
         */
        fun start(instance: Instance, layout: GcCosts.Layout, maxWork: Long, roots: Array<Any?> = arrayOfNulls(0)): GcLiveCount? {
            if (instance.imports().tableCount() > 0) return null
            return GcLiveCount(instance, layout, maxWork, roots)
        }

        /** [start] して終わるまで辿る（区切らない） */
        fun count(instance: Instance, layout: GcCosts.Layout, maxWork: Long, roots: Array<Any?> = arrayOfNulls(0)): Result? {
            val c = start(instance, layout, maxWork, roots) ?: return null
            c.advance(Long.MAX_VALUE)
            return c.result()
        }
    }
}
