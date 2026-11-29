package pro.ikili.kibicomputers.core.runtime.endive

import pro.ikili.kibicomputers.core.runtime.fuel.GcCosts
import run.endive.runtime.Instance
import run.endive.runtime.WasmArray
import run.endive.runtime.WasmExternRef
import run.endive.runtime.WasmI31Ref
import run.endive.runtime.WasmStruct
import java.util.IdentityHashMap

/**
 * インスタンスのグローバルとテーブルから辿れる GC のオブジェクト（struct・array）の大きさを数える（#1002。ADR 0048 の「GC のオブジェクト」）。
 *
 * 待機点型のプロセスが待ち点にいる（WASM のスタックが空の）ときだけ呼ぶ。そのとき GC のオブジェクトの根は、グローバルとテーブルと、
 * 巻き戻しで退避した参照（#1059。ローカルとオペランドスタックにあったもの。ADR 0329 の「追記（#1059）」）になる。要素セグメントは式を持つだけで、
 * 評価したオブジェクトは持たない（使うたびに評価し直す）。
 *
 * 大きさは確保のときと同じ見積もり（[GcCosts.Layout]）で数える。実物の大きさ（参照でない要素の配列が `Object[]` を持たないなど）では数えない。
 * 下げた後の `array.copy` が `Object[]` を後から作り、数えていないヒープが増えるため。i31ref は、確保のときと同じく入れる先の型で数える
 * （struct のフィールド・配列の要素の分は [GcCosts.Layout] に入っている。テーブルの分はテーブルの勘定）。グローバルにある i31ref だけは、
 * 定数式の `ref.i31` と同じく 1 つ [GcCosts.I31_BYTES] で数える。
 *
 * 再帰でなく明示のスタックで辿り（長いリストで JVM のスタックを使い切らない）、循環と共有は同一性の集合で 1 回だけ数える。
 * 知らない参照（exnref の `WasmException`、ホストのオブジェクトなど）に当たったら、数えずにやめる（数え落として勘定を下げすぎない）。
 * 辿る手間（オブジェクト 1 つで [OBJECT_WORK]、参照のスロット 1 つで 1、グローバル 1 つで 1、根のテーブルは null でないスロット 1 つで 1 と
 * [NULL_SLOTS_PER_WORK] スロットで 1 の走査の分）が [maxWork] を超えたら、やめる（数えていないものが混ざっても必ず終わる）。null のスロットも
 * 走査の分に数える（ほぼ空の大きなテーブルを燃料 0 で走らせない）。グローバルは値の有無にかかわらず 1 つ 1 で数える（null の参照・参照でない
 * グローバルも回る手間はかかる。#1073）。グローバルの分とテーブルの走査の分は、辿る前にまとめて引く（上限を超えるなら 1 つも回らない）
 */
internal class GcLiveCount private constructor(private val layout: GcCosts.Layout, private val maxWork: Long) {
    private val seen: MutableMap<Any, Boolean> = IdentityHashMap()
    private val pending = ArrayDeque<Any>()

    /** 数えたバイト数 */
    private var live = 0L

    /** 辿った手間（燃料の課金に使う） */
    private var work = 0L

    /** 途中でやめた */
    private var aborted = false

    private fun charge(n: Long): Boolean {
        work += n
        if (work > maxWork) aborted = true
        return !aborted
    }

    /**
     * 根の値 [ref] を足す（グローバルの値なら [fromGlobal]）。グローバルの手間は [count] がまとめて先に引いているので、
     * [fromGlobal] のときは引かない（二重に数えない。#1073）
     */
    private fun root(ref: Any?, fromGlobal: Boolean) {
        if (ref == null || aborted) return
        if (!fromGlobal && !charge(1)) return
        if (ref is WasmI31Ref) {
            if (fromGlobal) live = GcCosts.saturatedAdd(live, GcCosts.I31_BYTES)
            return
        }
        pending.addLast(ref)
    }

    private fun drain() {
        while (!aborted) {
            val obj = pending.removeLastOrNull() ?: return
            when (obj) {
                is WasmI31Ref -> Unit
                // `extern.convert_any` が包んだもの: 包みは数えず（確保のときも数えない）、中身を辿る
                is WasmExternRef -> obj.objectValue()?.let { pending.addLast(it) }
                is WasmStruct -> visitStruct(obj)
                is WasmArray -> visitArray(obj)
                else -> aborted = true
            }
        }
    }

    private fun visitStruct(s: WasmStruct) {
        if (seen.put(s, true) != null) return
        val bytes = layout.structBytes(s.typeIdx())
        val n = s.fieldCount()
        if (bytes < 0 || !charge(OBJECT_WORK + n)) {
            aborted = true
            return
        }
        live = GcCosts.saturatedAdd(live, bytes)
        for (i in 0 until n) {
            val r = s.fieldRef(i) ?: continue
            if (r !is WasmI31Ref) pending.addLast(r)
        }
    }

    private fun visitArray(a: WasmArray) {
        if (seen.put(a, true) != null) return
        val bytes = layout.arrayBytes(a.typeIdx(), a.length())
        val refs = a.elementRefs()
        if (bytes < 0 || !charge(OBJECT_WORK + (refs?.size ?: 0))) {
            aborted = true
            return
        }
        live = GcCosts.saturatedAdd(live, bytes)
        if (refs == null) return
        for (r in refs) {
            if (r != null && r !is WasmI31Ref) pending.addLast(r)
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
         * [instance] のグローバルとテーブルと [roots]（巻き戻しで退避した参照。#1059）から辿れる GC のオブジェクトを数える。テーブルの import を持つモジュール（ほかのインスタンスの
         * オブジェクトを指しうる）は数えない（`null`）。[roots] の i31ref は数えない（ローカルにあった値で、入れる先の型がない）
         */
        fun count(instance: Instance, layout: GcCosts.Layout, maxWork: Long, roots: Array<Any?> = arrayOfNulls(0)): Result? {
            if (instance.imports().tableCount() > 0) return null
            val c = GcLiveCount(layout, maxWork)
            // グローバルは値の有無にかかわらず 1 つ 1 を、回る前にまとめて引く（#1073）
            val globals = instance.globalCount()
            if (!c.charge(globals.toLong())) return Result(null, c.work)
            for (r in roots) {
                c.root(r, fromGlobal = false)
                c.drain()
                if (c.aborted) return Result(null, c.work)
            }
            for (i in 0 until globals) {
                c.root(instance.global(i).getRefValue(), fromGlobal = true)
                c.drain()
                if (c.aborted) return Result(null, c.work)
            }
            for (t in 0 until instance.tableCount()) {
                val table = instance.table(t)
                if (!table.elementType().isObjectRef()) continue
                if (!c.charge(table.size().toLong() / NULL_SLOTS_PER_WORK)) return Result(null, c.work)
                for (j in 0 until table.size()) {
                    c.root(table.objRef(j), fromGlobal = false)
                    c.drain()
                    if (c.aborted) return Result(null, c.work)
                }
            }
            return Result(c.live, c.work)
        }
    }
}
