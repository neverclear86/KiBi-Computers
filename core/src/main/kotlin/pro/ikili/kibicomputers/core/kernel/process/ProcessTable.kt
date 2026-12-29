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

    /** 表の全項目を見る操作が触った項目の数（テスト用の数え口。#1268・#1277。保存しない） */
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

    /** 親が [pid] のプロセスの pid（割り当ての順。ゾンビを含む） */
    fun childrenOf(pid: Int): List<Int> = all().filter { it.parentPid == pid }.map { it.pid }

    /** 終わっていないプロセスの数 */
    fun liveCount(): Int = all().count { !it.state.isTerminal }

    /** 上限に数えるプロセスの数（終わっていないプロセス＋親のいるゾンビ） */
    fun limitedCount(): Int = all().count { !it.state.isTerminal || it.parentPid != 0 }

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
    }

    /** 表から外す（刈り取り。`ProcessObject` の後片付けは呼び出し側） */
    fun remove(pid: Int): Process? {
        orphans.remove(pid)
        return table.remove(pid)?.also { leaveGroup(it.groupId) }
    }

    /** プロセスごとに写した別の表（保存の写し。`nextPid`・親のないゾンビの並びも写す。#81） */
    fun copyForSnapshot(): ProcessTable = ProcessTable(limit).also { copy ->
        for (process in table.values) copy.table[process.pid] = process.copyForSnapshot()
        copy.groupSizes.putAll(groupSizes)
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
        /** 表の全項目を見る操作の、1 件ごとの燃料（仮の値。確定は #251。`HostResourceTable.VISIT_FUEL` と同じ） */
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
        orphans.clear()
        nextPid = 1
    }
}
