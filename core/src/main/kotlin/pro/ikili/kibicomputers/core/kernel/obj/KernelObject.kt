package pro.ikili.kibicomputers.core.kernel.obj

import pro.ikili.kibicomputers.core.kernel.MachineLimits
import pro.ikili.kibicomputers.core.kernel.ResourceLimitException
import pro.ikili.kibicomputers.core.kernel.wait.WaitCondition
import pro.ikili.kibicomputers.core.kernel.wait.WakeSink

/**
 * カーネルオブジェクト（stream、ファイル、パイプ、タイマー、デバイス…）の基底。マシンの [ObjectTable] に置く。
 *
 * 保存の対象なので、実行時だけのもの（`Waiter`、`WaitRegistry`、`WakeSink`、スレッド、ロック）をフィールドに持たない。
 * ほかのオブジェクトは Kotlin の参照ではなくオブジェクトIDで指す。
 */
internal abstract class KernelObject {
    /** [ObjectTable] が割り当てる ID。表に入る前は 0 */
    var id: Int = 0
        internal set

    /** このオブジェクトのホストの費用（#1290）。保存する状態を増やさないよう、フィールドを持たない getter にする */
    abstract val footprint: HostFootprint

    /**
     * 1 台の合計（[ObjectTable.pathBytes]）に数える、このオブジェクトが持つパスの重さの見積もり（バイト。#1396）。
     * [footprint] と同じくフィールドを持たない getter にし、表に入れた後は変えない
     */
    open val pathBytes: Long get() = 0

    /** その条件を待てるか（待てなければ ABI 層はエラーにする） */
    open fun canWait(condition: WaitCondition): Boolean = false

    /** 今その条件がそろっているか */
    open fun isReady(condition: WaitCondition): Boolean = false

    /** 参照カウントが 0 になった。この後 [ObjectTable] が `sink.wakeObject(id)` を呼ぶ */
    open fun onLastClose(sink: WakeSink) {}

    /**
     * 参照カウントが 0 になり、表から外れた後に呼ばれる。このオブジェクトが持っているほかのオブジェクトの参照を
     * [objects] に返す（パイプの端が中身のストリームを持つなど。#59）
     */
    open fun releaseReferences(objects: ObjectTable, sink: WakeSink) {}

    /**
     * 保存の写しに入れる、このオブジェクトの写し（#81・#82、ADR 0081・0082）。写しの中の後始末（`onLastClose`・`releaseReferences`）が
     * 元を変えないよう、状態を写した新しいインスタンスを返す（`this` は返さない）。実行時だけの値（`OpenFile.retained` など）は写さない。
     * 新しい種類を足したら、`KernelObjectCodec` の種類の番号の表にも足す
     */
    abstract fun copyForSnapshot(): KernelObject
}

/**
 * オブジェクトID → [KernelObject] と参照カウントの表。カーネルロックの中で使う。
 *
 * ID は 1 から順に割り当てる（使い終わった ID はすぐには使い回さない）。表は最初に使うときに作る。
 */
internal class ObjectTable {
    /** @property pathBytes [KernelObject.pathBytes] の控え。返す量にも写しにもこれを使い、数え直さない（カーネルロックを長く持たないため） */
    private class Entry(val obj: KernelObject, val pathBytes: Long = obj.pathBytes) {
        var refCount: Int = 1

        /** [counts] の添字。外すときに求め直さないよう、入れるときに決める */
        val slot: Int = obj.footprint.quota.ordinal
    }

    private var entries: HashMap<Int, Entry>? = null

    /** [ObjectQuota] ごとの、表にある数（中身から数え直せるので保存しない。#1290） */
    private val counts = IntArray(ObjectQuota.entries.size)

    /** 表にあるオブジェクトが持つパスの重さの合計（バイト。[counts] と同じく保存せず、中身から数え直す。#1396） */
    var pathBytes: Long = 0
        private set

    /** 全項目を見る操作が触った項目の数の合計（テスト用の数え口。#1290） */
    var visited: Long = 0
        private set

    /** 次に割り当てる ID */
    var nextObjectId: Int = 1
        private set

    /** 表にあるオブジェクトの数 */
    val size: Int get() = entries?.size ?: 0

    /** [quota] に数えるオブジェクトの数 */
    fun count(quota: ObjectQuota): Int = counts[quota.ordinal]

    /** [quota] に、あと 1 つ足せるか */
    fun hasRoom(quota: ObjectQuota): Boolean = quota.perMachine == null || count(quota) < quota.perMachine

    /**
     * 重さ [bytes] のパスを、あと 1 つ持てるか（1 台の合計は [MachineLimits.OPEN_PATH_BYTES] まで。#1396）。
     * ゲストが開く所が、開く前に確かめる。[add] はパスの重さを数えるだけで断らない（起動・復元・子の preopen を止めないため）
     */
    fun hasPathRoom(bytes: Long): Boolean = pathBytes + bytes <= MachineLimits.OPEN_PATH_BYTES

    /**
     * ID を割り当てて表に足す。参照カウントは 1。1 台の数の上限（[ObjectQuota.perMachine]）に届いていれば [ResourceLimitException]
     * （ゲストに errno を返す所は、何かを作る前に [hasRoom] で確かめる）
     */
    fun add(obj: KernelObject): Int {
        require(obj.id == 0) { "別の表に入っているオブジェクト" }
        val quota = obj.footprint.quota
        if (!hasRoom(quota)) throw ResourceLimitException("$quota の数が上限（${quota.perMachine}）")
        val map = entries ?: HashMap<Int, Entry>().also { entries = it }
        var id = nextObjectId
        while (id <= 0 || map.containsKey(id)) id = if (id == Int.MAX_VALUE || id <= 0) 1 else id + 1
        nextObjectId = if (id == Int.MAX_VALUE) 1 else id + 1
        obj.id = id
        val entry = Entry(obj)
        map[id] = entry
        counts[entry.slot]++
        pathBytes += entry.pathBytes
        return id
    }

    operator fun get(id: Int): KernelObject? = entries?.get(id)?.obj

    /** 表にあるオブジェクトをすべて渡す（ID の順は決めない。中で表を変えない） */
    fun forEachObject(action: (KernelObject) -> Unit) {
        visited += size
        entries?.values?.forEach { action(it.obj) }
    }

    /** 参照カウント（テスト用）。なければ 0 */
    fun refCount(id: Int): Int = entries?.get(id)?.refCount ?: 0

    /** 参照を1つ増やす（fd の複製など） */
    fun retain(id: Int) {
        val e = requireNotNull(entries?.get(id)) { "オブジェクト $id がない" }
        e.refCount++
    }

    /** 参照を1つ減らす。0 になったら `onLastClose` → `sink.wakeObject(id)` → 表から外す → `releaseReferences` */
    fun release(id: Int, sink: WakeSink) {
        val map = entries
        val e = requireNotNull(map?.get(id)) { "オブジェクト $id がない" }
        e.refCount--
        if (e.refCount > 0) return
        e.obj.onLastClose(sink)
        sink.wakeObject(id)
        map!!.remove(id)
        counts[e.slot]--
        pathBytes -= e.pathBytes
        e.obj.releaseReferences(this, sink)
    }

    /**
     * 保存の写しの表を作る（#81・#82、ADR 0081・0082）。全エントリの参照の数と [nextObjectId] を写し、実体はすべて
     * [KernelObject.copyForSnapshot] で写す（写しの中の後始末は、写した実体の側で起きる。元を変えない）
     */
    fun copyForSnapshot(): ObjectTable {
        val copy = ObjectTable()
        copy.nextObjectId = nextObjectId
        val map = HashMap<Int, Entry>()
        entries?.forEach { (id, e) ->
            val obj = e.obj.copyForSnapshot()
            check(obj !== e.obj && obj.id == 0) { "copyForSnapshot は新しい実体を返す（${e.obj::class.simpleName}）" }
            obj.id = id
            map[id] = Entry(obj, e.pathBytes).also { it.refCount = e.refCount }
        }
        copy.entries = map
        counts.copyInto(copy.counts)
        copy.pathBytes = pathBytes
        return copy
    }

    /**
     * 読んだ保存データから表を組み立てる（#82。戻すのは #85）。[objects] は ID → (実体, 参照の数)。実体の ID は 0 であること。
     * 数やパスの重さが上限を超えていても断らない（減るまで、新しく足すものだけを断る。#1290・#1396）
     */
    fun restoreFrom(nextObjectId: Int, objects: Map<Int, Pair<KernelObject, Int>>) {
        check(entries.isNullOrEmpty()) { "空の表にだけ戻す" }
        val map = HashMap<Int, Entry>()
        for ((id, pair) in objects) {
            val (obj, refs) = pair
            require(id > 0 && refs > 0 && obj.id == 0) { "オブジェクト $id の値が不正" }
            obj.id = id
            map[id] = Entry(obj).also { it.refCount = refs }
        }
        entries = map
        this.nextObjectId = nextObjectId
        recount()
    }

    /**
     * 読んだ保存データの表 [other]（`KernelSectionCodec.read` が組み立てたもの）の中身を、空のこの表に移す（#85。[other] は空になる）
     */
    fun restoreFrom(other: ObjectTable) {
        check(entries.isNullOrEmpty()) { "空の表にだけ戻す" }
        entries = other.entries
        nextObjectId = other.nextObjectId
        other.entries = null
        recount()
        other.recount()
    }

    private fun recount() {
        counts.fill(0)
        pathBytes = 0
        entries?.values?.forEach {
            counts[it.slot]++
            pathBytes += it.pathBytes
        }
    }

    /** ID → 参照の数を ID の順に渡す（保存の書き出し用） */
    fun forEachEntrySorted(action: (id: Int, obj: KernelObject, refCount: Int) -> Unit) {
        val map = entries ?: return
        for (id in map.keys.sorted()) {
            val e = map.getValue(id)
            action(id, e.obj, e.refCount)
        }
    }
}
