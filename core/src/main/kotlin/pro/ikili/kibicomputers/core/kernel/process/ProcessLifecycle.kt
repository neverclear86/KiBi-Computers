package pro.ikili.kibicomputers.core.kernel.process

import pro.ikili.kibicomputers.core.kernel.Machine
import pro.ikili.kibicomputers.core.kernel.wait.WaitCondition
import pro.ikili.kibicomputers.core.kernel.wait.WaitKey
import pro.ikili.kibicomputers.core.runtime.HostWork

/**
 * プロセス1つの写し（`ProcessContext.listProcesses`。#452、ADR 0452）。カーネルロックの中で作り、外では変わらない。
 *
 * @property exit 終わり方（終わっていれば。[state] が終わりの状態のときだけ `null` でない）
 * @property args argv（[Process.args] と同じ不変のリスト。切り詰めは ABI に依らない層 `KibiProcess.list` が行う）
 * @property groupId プロセスグループの番号（#1277）
 */
internal data class ProcessListing(
    val pid: Int,
    val parentPid: Int,
    val state: ProcessState,
    val exit: ExitStatus?,
    val args: List<String>,
    val groupId: Int,
)

/**
 * プロセスの終わりの記録・刈り取り・親が終わったときの子の扱い・シグナルの判定（#46、ADR 0046）。マシンに1つ。
 *
 * どれもカーネルロックの中で呼ぶ。表から外す・スレッドを止めるといった、マシンの実行時の部分に触る操作は
 * [Machine.reapLocked]・[Machine.killRuntimeLocked] に任せる。
 */
internal class ProcessLifecycle(private val machine: Machine) {
    private val kernel get() = machine.kernel

    private fun objectOf(process: Process): ProcessObject? =
        if (process.objectId == 0) null else kernel.objects[process.objectId] as? ProcessObject

    /** 終わりの記録・刈り取りの後片付け（カーネルの状態の側。保存の写しと同じ手順。#81） */
    private val bookkeeping by lazy { ExitBookkeeping(kernel, machine.wakeSink) { machine.reapLocked(it) } }

    /**
     * [rt] が終わった（`ProcessRunner.finishLocked` から。状態・終了コードは入れてある）。
     * 終わりを記録して待ち手を起こし、親へ知らせ、子を付け替える（刈り取られていない子のゾンビは刈り取る）
     */
    fun onFinishedLocked(rt: ProcessRuntime) {
        val process = rt.process
        process.termSignal = if (process.state == ProcessState.KILLED) rt.killSignal else null
        bookkeeping.recordExit(process)
    }

    /** 刈り取りの後片付けのうち、カーネルの状態の側（親の数え、`ProcessObject` の参照）。[Machine.reapLocked] から呼ぶ */
    fun onReapedLocked(process: Process) = bookkeeping.onReaped(process)

    /** [parentPid] の子のうち [selector] に当たるものを1つ刈り取る（待たない） */
    fun tryReapLocked(parentPid: Int, selector: ChildSelector): ReapResult {
        val target: Process = when (selector) {
            is ChildSelector.Pid -> {
                val child = kernel.processes[selector.pid]
                if (child == null || selector.pid == parentPid || child.parentPid != parentPid) return ReapResult.NoChild
                if (!child.state.isTerminal) return ReapResult.Running
                child
            }
            ChildSelector.Any -> {
                val children = kernel.processes.childrenOf(parentPid)
                if (children.isEmpty()) return ReapResult.NoChild
                children.firstNotNullOfOrNull { pid -> kernel.processes[pid]?.takeIf { it.state.isTerminal } } ?: return ReapResult.Running
            }
        }
        val status = objectOf(target)?.status ?: statusOf(target)
        machine.reapLocked(target.pid)
        return ReapResult.Reaped(status)
    }

    private fun statusOf(process: Process): ExitStatus = bookkeeping.statusOf(process)

    /**
     * マシンの全プロセスの写し（`kibi:process` の `list-processes`。#452、ADR 0452）。表の今の並び（割り当ての順）のまま返す。
     * 終わったもの（ゾンビ・親なしのゾンビ）も入れ、終わり方は [tryReapLocked] と同じ作り方で付ける。
     * 写すのは数値と不変の参照（`args`）だけで、[Process] 自体は外へ出さない
     */
    fun listProcessesLocked(): List<ProcessListing> = kernel.processes.all().map { p ->
        ProcessListing(
            pid = p.pid,
            parentPid = p.parentPid,
            state = p.state,
            exit = if (p.state.isTerminal) objectOf(p)?.status ?: statusOf(p) else null,
            args = p.args,
            groupId = p.groupId,
        )
    }

    /** [parentPid] が [selector] の子の終わりを待つための key。待つ子がいなければ空 */
    fun childExitKeysLocked(parentPid: Int, selector: ChildSelector): List<WaitKey> = when (selector) {
        is ChildSelector.Pid -> {
            val child = kernel.processes[selector.pid]
            if (child == null || selector.pid == parentPid || child.parentPid != parentPid || child.objectId == 0) {
                emptyList()
            } else {
                listOf(WaitKey(child.objectId, WaitCondition.EXITED))
            }
        }
        ChildSelector.Any -> {
            val self = kernel.processes[parentPid]
            if (self == null || self.objectId == 0 || kernel.processes.childCount(parentPid) == 0) {
                emptyList()
            } else {
                listOf(WaitKey(self.objectId, WaitCondition.CHILD_EXITED))
            }
        }
    }

    // ---- 子のハンドル（`kibi:process` の resource `process`。#74、ADR 0074） ----

    /**
     * 子のハンドル [obj] が指すプロセスの、表の今の記録。pid が使い回された別のプロセス（`objectId` が違う）や、
     * 刈り取られて表にないなら `null`
     */
    private fun currentOf(obj: ProcessObject): Process? = kernel.processes[obj.pid]?.takeIf { it.objectId == obj.id }

    /**
     * [holder] がハンドル [obj] で読む終わり方（待たない。終わっていなければ `null`）。終わっていて、[holder] がその子の親なら刈り取る
     * （ハンドルが参照を持つので、刈り取った後も同じ値を返し続ける）。pid が使い回された別のプロセスは刈り取らない
     */
    fun processHandleStatusLocked(holder: Process, obj: ProcessObject): ExitStatus? {
        val status = obj.status ?: return null
        val child = currentOf(obj)
        if (child != null && child.state.isTerminal && holder.pid != 0 && child.parentPid == holder.pid) machine.reapLocked(child.pid)
        return status
    }

    /**
     * ハンドル [obj] のプロセスに [signal] を送る（待たない）。刈り取られた・pid が使い回された（`objectId` が違う）なら送らずに
     * [KillResult.ALREADY_EXITED]。ほかは（[payer] も）[killLocked] と同じ
     */
    fun killProcessHandleLocked(obj: ProcessObject, signal: KillSignal, payer: HostWork?): KillResult {
        currentOf(obj) ?: return KillResult.ALREADY_EXITED
        return killLocked(obj.pid, signal, payer)
    }

    /**
     * [holder] の fd 表から子のハンドル [obj] を1つ外した（`FdTable` の `close`・`dup2`・`renumber`、p2 の `[resource-drop]process`。
     * `WakeSink.processHandleClosed`）。[holder] がその子の親で、fd 表にもホストの resource の表（p2。#685）にも [obj] を指すハンドルが
     * もうなければ（最後のハンドル）、子を付け替える:
     * 終わっていれば刈り取り、動いていれば親なし（`parentPid = 0`）にする（親なしのまま終われば、親のないゾンビとして古い順に刈り取られる）。
     * pid が使い回された別のプロセス（`objectId` が違う）・親でない持ち主が閉じたときは何もしない
     */
    fun onProcessHandleClosedLocked(holder: Process, obj: ProcessObject) {
        val child = currentOf(obj) ?: return
        if (holder.pid == 0 || child.parentPid != holder.pid) return
        if (holder.handles.entries().values.any { it.objectId == obj.id }) return
        // p2 の `process` のハンドル（ホストの resource の表。#685）も、まだ持っているハンドルとして数える
        machine.payHostResourceVisitLocked(holder)
        if (holder.hostResources.any { it.objectId == obj.id }) return
        if (child.state.isTerminal) machine.reapLocked(child.pid) else kernel.processes.changeParent(child, 0)
    }

    /**
     * [pid] に [signal] を送る（待たない）。init には送れない。
     *
     * [payer] があれば、止める前に、相手の子の数の燃料を足す（#1427）: 後始末が子を 1 人ずつ付け替えるか刈り取る（[ExitBookkeeping.recordExit]）。
     * 止めないとき（無視・もう終わっているなど）は足さない
     */
    fun killLocked(pid: Int, signal: KillSignal, payer: HostWork?): KillResult {
        val process = kernel.processes[pid] ?: return KillResult.NOT_FOUND
        if (process.state.isTerminal) return KillResult.ALREADY_EXITED
        if (machine.isInitLocked(pid)) return KillResult.NOT_PERMITTED
        if (signal.ignorable && signal in process.ignoredSignals) return KillResult.IGNORED
        val rt = machine.runtimes[pid] ?: return KillResult.NOT_FOUND
        payer?.add(kernel.processes.childCount(pid) * ProcessTable.VISIT_FUEL)
        machine.killRuntimeLocked(rt, signal)
        return KillResult.DELIVERED
    }

    // ---- プロセスグループ（#1277） ----

    /**
     * グループ [group] の全員に [signal] を送る（待たない。`kill-group` と、端末の Ctrl+C・Ctrl+\）。init は飛ばす。
     *
     * - 誰も入っていない番号は [KillResult.NOT_FOUND]、init しかいなければ [KillResult.NOT_PERMITTED]
     * - 1 人でも止めれば [KillResult.DELIVERED]。全員が無視・ゾンビなら [KillResult.IGNORED]（どちらも成功）
     *
     * 呼び手は 1 回のカーネルロックで呼ぶ（途中で放すと、子の終わりで起きた親が次の子を起こす）。スレッドのない待機点型はその場で終わり、
     * 子の刈り取りで表が変わるので、先に写した一覧へ送る。
     *
     * [payer] があれば、見る前に燃料を足す: 一覧を作る分（表の件数）と、止める 1 人ごとの子の数（[killLocked]。1 人の子を見るのは 1 回なので、
     * 合わせても表の件数まで）。端末からのシグナルはプレイヤーの操作なので、払う者はいない
     */
    fun killGroupLocked(group: Int, signal: KillSignal, payer: HostWork?): KillResult {
        val table = kernel.processes
        if (!table.hasGroup(group)) return KillResult.NOT_FOUND
        payer?.add(table.size * ProcessTable.VISIT_FUEL)
        val members = table.membersOf(group)
        if (members.all(machine::isInitLocked)) return KillResult.NOT_PERMITTED
        val targets = members.filter { pid ->
            val p = table[pid]
            p != null && !p.state.isTerminal && !machine.isInitLocked(pid) && !(signal.ignorable && signal in p.ignoredSignals)
        }
        for (pid in targets) killLocked(pid, signal, payer)
        return if (targets.isEmpty()) KillResult.IGNORED else KillResult.DELIVERED
    }

    /** [process] を、自分を先頭とする新しいグループに移す。もう先頭なら何も変えない。グループの番号を返す */
    fun newGroupLocked(process: Process): Int {
        if (process.groupId != process.pid) {
            kernel.processes.changeGroup(process, process.pid)
            kernel.wakeForegroundReaders(process.pid, machine.wakeSink)
        }
        return process.groupId
    }
}
