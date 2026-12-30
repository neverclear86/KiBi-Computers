package pro.ikili.kibicomputers.core.kernel.process

/**
 * pid → [Process] の表（保存の対象）。pid は 1 から割り当て、使い終わった番号はすぐには使い回さない。
 *
 * 終わったプロセス（ゾンビ）も、刈り取るまで表に残る（#46、ADR 0046）。上限 [limit] は、終わっていないプロセスと、
 * 親のいるゾンビの合計に掛ける（[limitedCount]）。親のないゾンビは誰も刈り取らないので、[orphanZombies] に終わった順に並べ、
 * 表が大きくなったらカーネルが古い順に刈り取る。
 *
 * プロセスグループ（[Process.groupId]。#1277）ごとの人数の索引を持つ。端末の判定（`KernelState.mayUseTerminal`）は 1 回の `poll` で
 * 購読の数だけ呼ばれるので、表を走査せずに答える。
 *
 * 終わっていない数・上限に数える数・親ごとの子も索引で持つ（#1427）。プロセスを止める・起こすたびに要るので、走査すると、表の大きい台では
 * 基本料金に見合わない。どの索引も [table] から作り直せる値で、保存しない。表に入れたプロセスの終わりと親は、[finish]・[changeParent] だけで変える。
 */
internal class ProcessTable(val limit: Int) {
    private val table = LinkedHashMap<Int, Process>()

    /** 親のないゾンビの pid（終わった順。表から作り直せる） */
    private val orphans = LinkedHashSet<Int>()

    /**
     * グループの番号 → 表にいる人数（ゾンビを含む。0 になったら消す）。[table] から作り直せる値で、保存しない。
     * 合わせるのは [add]・[remove]・[changeGroup]・[reset]・[restore]・[copyForSnapshot] だけ
     */
    private val groupSizes = HashMap<Int, Int>()

    /** 終わっていないプロセスの数。合わせるのは [countIn]・[countOut] だけ */
    private var live = 0

    /** 上限に数えるプロセスの数。合わせるのは [countIn]・[countOut] だけ */
    private var limited = 0

    /** 親の pid → 子の pid（割り当ての順。ゾンビを含む。いなくなったら消す）。親なし（0）は入れない。合わせるのは [linkChild]・[unlinkChild] だけ */
    private val children = HashMap<Int, LinkedHashSet<Int>>()

    /** 表の項目を順に見る操作が触った項目の数（テスト用の数え口。#1268・#1277。保存しない） */
    var visited: Long = 0
        private set

    /** 次に割り当てる pid */
    var nextPid: Int = 1
        private set

    operator fun get(pid: Int): Process? = table[pid]

    operator fun contains(pid: Int): Boolean = table.containsKey(pid)

    /** 表にあるプロセスの数（ゾンビを含む） */
    val size: Int get() = table.size

    /** 表にあるすべてのプロセス（pid の割り当ての順） */
    fun all(): Collection<Process> {
        visited += table.size
        return table.values
    }

    /**
     * 親が [pid] のプロセスの pid の写し（割り当ての順。ゾンビを含む）。回す間に表が変わってもよい。見るのは子だけ。
     * 親なし（0）の一覧は持たないので、[pid] が 0 なら空
     */
    fun childrenOf(pid: Int): List<Int> {
        val pids = children[pid] ?: return emptyList()
        visited += pids.size
        return pids.toList()
    }

    /** 親が [pid] のプロセスの数（ゾンビを含む。[pid] が 0 なら 0）。索引を引くだけ */
    fun childCount(pid: Int): Int = children[pid]?.size ?: 0

    /** 終わっていないプロセスの数。索引を引くだけ */
    fun liveCount(): Int = live

    /** 上限に数えるプロセスの数（終わっていないプロセス＋親のいるゾンビ）。索引を引くだけ */
    fun limitedCount(): Int = limited

    /**
     * [process] を終わりの状態 [state] にする。表にいないもの（作る途中で外したものなど）は、状態を変えるだけ。
     * プロセスの終わりの途中で呼ぶので、投げない
     */
    fun finish(process: Process, state: ProcessState) {
        val listed = table[process.pid] === process
        if (listed) countOut(process)
        process.state = state
        if (listed) countIn(process)
    }

    /**
     * [process] の親を [parentPid] にする（0 で親なし）。表にいないものは、親を変えるだけ。プロセスの終わりの途中で呼ぶので、投げない。
     * 0 でない親へ移すと、その親の子の最後に並ぶ（割り当ての順にならない）。本体が移すのは 0 へだけ
     */
    fun changeParent(process: Process, parentPid: Int) {
        val listed = table[process.pid] === process
        if (listed) {
            countOut(process)
            unlinkChild(process)
        }
        process.parentPid = parentPid
        if (listed) {
            countIn(process)
            linkChild(process)
        }
    }

    private fun countIn(process: Process) = count(process, 1)

    private fun countOut(process: Process) = count(process, -1)

    private fun count(process: Process, by: Int) {
        if (!process.state.isTerminal) live += by
        if (!process.state.isTerminal || process.parentPid != 0) limited += by
    }

    private fun linkChild(process: Process) {
        if (process.parentPid != 0) children.getOrPut(process.parentPid) { LinkedHashSet() }.add(process.pid)
    }

    private fun unlinkChild(process: Process) {
        val siblings = children[process.parentPid] ?: return
        siblings.remove(process.pid)
        if (siblings.isEmpty()) children.remove(process.parentPid)
    }

    /** グループ [group] に、表にいるプロセス（ゾンビを含む）が 1 つでも入っているか。索引を引くだけで、表は走査しない */
    fun hasGroup(group: Int): Boolean = group in groupSizes

    /**
     * グループ [group] にいるプロセスの pid の写し（割り当ての順。ゾンビを含む）。殺す間に表が変わってもよい。
     * 誰もいなければ、表を走査せずに空を返す
     */
    fun membersOf(group: Int): List<Int> = if (hasGroup(group)) all().filter { it.groupId == group }.map { it.pid } else emptyList()

    /** 表にいる [process] をグループ [group] に移す */
    fun changeGroup(process: Process, group: Int) {
        require(table[process.pid] === process) { "pid ${process.pid} は表にない" }
        leaveGroup(process.groupId)
        process.groupId = group
        joinGroup(group)
    }

    private fun joinGroup(group: Int) {
        groupSizes[group] = (groupSizes[group] ?: 0) + 1
    }

    private fun leaveGroup(group: Int) {
        val left = groupSizes.getValue(group) - 1
        if (left == 0) groupSizes.remove(group) else groupSizes[group] = left
    }

    /** 親のないゾンビの pid（終わった順） */
    val orphanZombies: Collection<Int> get() = orphans

    /** [pid]（親のないゾンビ）を、親のないゾンビの並びの最後に足す */
    fun addOrphanZombie(pid: Int) {
        orphans.add(pid)
    }

    /**
     * テスト専用。本体のコードから呼ばない。次に割り当てる pid を [pid] にする（pid の使い回しを作るため。#74）。
     * [pid] が使われていれば、[allocatePid] はそれを飛ばして次へ進む。範囲外（1 未満）なら [IllegalArgumentException]
     */
    internal fun setNextPidForTest(pid: Int) {
        require(pid in 1..Int.MAX_VALUE) { "pid は 1 以上（$pid）" }
        nextPid = pid
    }

    /** 空いている pid を割り当てる。使用中のグループの番号も飛ばす（先頭が先に終わったグループと、新しいプロセスを混ぜない。#1277） */
    fun allocatePid(): Int {
        while (true) {
            val pid = nextPid
            nextPid = if (nextPid == Int.MAX_VALUE) 1 else nextPid + 1
            if (pid !in table && !hasGroup(pid)) return pid
        }
    }

    fun add(process: Process) {
        require(process.pid !in table) { "pid ${process.pid} は使われている" }
        table[process.pid] = process
        joinGroup(process.groupId)
        countIn(process)
        linkChild(process)
    }

    /** 表から外す（刈り取りと、spawn の巻き戻し。終わっていないものも外せる。`ProcessObject` の後片付けは呼び出し側） */
    fun remove(pid: Int): Process? {
        orphans.remove(pid)
        val process = table.remove(pid) ?: return null
        leaveGroup(process.groupId)
        countOut(process)
        unlinkChild(process)
        return process
    }

    /** プロセスごとに写した別の表（保存の写し。`nextPid`・親のないゾンビの並びも写す。#81） */
    fun copyForSnapshot(): ProcessTable = ProcessTable(limit).also { copy ->
        for (process in table.values) copy.table[process.pid] = process.copyForSnapshot()
        copy.groupSizes.putAll(groupSizes)
        copy.live = live
        copy.limited = limited
        // 集合は共有しない（写しの中で殺しても、元の索引を変えない）
        for ((parent, pids) in children) copy.children[parent] = LinkedHashSet<Int>().also { it.addAll(pids) }
        copy.orphans.addAll(orphans)
        copy.nextPid = nextPid
    }

    /** 保存データから読んだ値を入れる（#82・#85。空の表に）。入れる前にすべて確かめ（[validateRestore]）、確かめに落ちたら表を変えない */
    fun restore(processes: Collection<Process>, orphans: Collection<Int>, nextPid: Int) {
        check(table.isEmpty()) { "空の表にだけ戻す" }
        validateRestore(processes, orphans, nextPid)
        for (p in processes) add(p)
        this.orphans.addAll(orphans)
        this.nextPid = nextPid
    }

    companion object {
        /** 表の項目を順に見る操作の、1 件ごとの燃料（仮の値。確定は #251。`HostResourceTable.VISIT_FUEL` と同じ） */
        const val VISIT_FUEL: Long = 1

        /**
         * [restore] に渡せるか確かめる（#85。表は変えない）: pid が重ならない、親のないゾンビが表にあって終わっていて親が 0、次の pid が 1 以上。
         * 合わなければ [IllegalArgumentException]
         */
        fun validateRestore(processes: Collection<Process>, orphans: Collection<Int>, nextPid: Int) {
            val byPid = HashMap<Int, Process>()
            for (p in processes) require(byPid.put(p.pid, p) == null) { "pid ${p.pid} は使われている" }
            for (pid in orphans) {
                val p = byPid[pid]
                require(p != null && p.state.isTerminal && p.parentPid == 0) { "親のないゾンビでない pid $pid" }
            }
            require(nextPid >= 1) { "次の pid は 1 以上" }
        }
    }

    /** 終わったプロセス（ゾンビ）をすべて外し、pid を 1 から振り直す（起動のとき。#49）。終わっていないプロセスがあれば [IllegalStateException] */
    fun reset() {
        check(liveCount() == 0) { "終わっていないプロセスがある" }
        table.clear()
        groupSizes.clear()
        limited = 0
        children.clear()
        orphans.clear()
        nextPid = 1
    }
}
