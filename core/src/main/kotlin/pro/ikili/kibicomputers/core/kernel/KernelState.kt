package pro.ikili.kibicomputers.core.kernel

import pro.ikili.kibicomputers.core.kernel.event.EventHub
import pro.ikili.kibicomputers.core.kernel.event.EventLimits
import pro.ikili.kibicomputers.core.kernel.obj.ObjectTable
import pro.ikili.kibicomputers.core.kernel.process.KernelStateView
import pro.ikili.kibicomputers.core.kernel.process.ProcessTable
import pro.ikili.kibicomputers.core.kernel.time.KernelClocks
import pro.ikili.kibicomputers.core.kernel.tty.Tty
import pro.ikili.kibicomputers.core.kernel.vfs.MountTable
import pro.ikili.kibicomputers.core.kernel.wait.WaitCondition
import pro.ikili.kibicomputers.core.kernel.wait.WaitKey
import pro.ikili.kibicomputers.core.kernel.wait.WaitSet
import pro.ikili.kibicomputers.core.kernel.wait.WakeSink

/**
 * マシン（コンピューター1台）のカーネルの状態。保存の対象（書き出す形は #82）。
 *
 * この下は番号・列挙・バイト列だけで、実行時だけのもの（`Waiter`、スレッド、`WasmInstance`、ロック、`MachineHost`）を参照しない。
 * オブジェクト同士・プロセスとオブジェクトの間は、番号（pid、オブジェクトID、ハンドル番号）で指す。
 * マシンのカーネルロックの中でだけ読み書きする。
 */
internal class KernelState(
    maxProcesses: Int,
    /** イベントキューの数の上限（`MachineConfig.maxEventQueues`。#719） */
    maxEventQueues: Int = EventLimits.MAX_QUEUES,
    /** 溜めるイベントの見積もりの合計の上限（`MachineConfig.maxPendingEventBytes`。#719） */
    maxPendingEventBytes: Int = EventLimits.MAX_PENDING_BYTES,
) : KernelStateView {
    /** pid → プロセス（と次に割り当てる pid） */
    override val processes: ProcessTable = ProcessTable(maxProcesses)

    /** オブジェクトID → カーネルオブジェクト（と次に割り当てる ID） */
    override val objects: ObjectTable = ObjectTable()

    /** イベントの種類 → イベントキューのオブジェクトID の索引（#63、ADR 0063） */
    val events: EventHub = EventHub(maxEventQueues, maxPendingEventBytes)

    /** VFS のマウントの表（ファイルシステムそのものは実行時だけ。`Machine.vfs` が持つ。ADR 0051） */
    val mounts: MountTable = MountTable()

    /** マシンの燃料の残り（`fuelPerTick` 以下。負なら行き過ぎた分）。燃料の正 */
    var fuel: Long = 0

    /**
     * コンソールの `Tty` のオブジェクトID（まだ作っていなければ 0）。カーネルが参照を1つ持ち、閉じない（#58・#60）。
     * 出力は tick ごとに接続層へ配る
     */
    var consoleTtyId: Int = 0

    /**
     * 今の起動の init の pid（0 = いない）。起動の手順が init を作ったときに入れ、init が終わったとき・次の起動の始めに 0 に戻す（#49・#365）。
     * 戻したマシンでも init を見分けられるよう、保存の対象に置く（init が終わったらマシンを止める、init にはシグナルを送れない）
     */
    var initPid: Int = 0

    /**
     * マシンの時計（単調時計・起動からの経過。#64、ADR 0064）。WASI の `MONOTONIC`（#69）はこの単調時計。
     * 中のずれは今の JVM の時計と tick の番号に対する値なので、保存（#81）は `KernelClocks.snapshot` を書き出す。
     * タイマーそのものはオブジェクト表の `Timer`。乱数は環境（`EntropySource`）から取るだけで、状態を持たない（#69）
     */
    val clocks: KernelClocks = KernelClocks()

    // ---- 端末は前景グループのもの（#1277。決まりは `docs/design/kibi-abi.md`） ----

    /**
     * プロセス [pid] が端末 [tty] から読む・モードを変えてよいか: 前景グループの者か、前景が空のとき。**この条件はここだけに書く。**
     * 前景のグループに表にいる者（ゾンビを含む）がいなければ空とみなす（終わるたびに TTY を書き換えない）。
     * 索引を引くだけで、表は走査しない（待たない `poll` を繰り返せるため）
     */
    fun mayUseTerminal(pid: Int, tty: Tty): Boolean {
        val group = tty.foregroundGroup
        return group == 0 || processes[pid]?.groupId == group || !processes.hasGroup(group)
    }

    /** 端末 [tty] の前景グループの番号（空なら 0。入れてあるグループに誰もいないときも 0） */
    fun foregroundOf(tty: Tty): Int = tty.foregroundGroup.let { if (it != 0 && processes.hasGroup(it)) it else 0 }

    /** 端末 [tty] の前景をグループ [group] にする（0 = 空にする）。変わったら、読み待ちを起こして判定し直させる */
    fun setForeground(tty: Tty, group: Int, sink: WakeSink) {
        if (tty.foregroundGroup == group) return
        tty.foregroundGroup = group
        // 空にするのは、読める者が増えるだけなので起こさない
        if (group != 0) sink.wake(WaitKey(tty.id, WaitCondition.READABLE))
    }

    /** 空だったグループ [group] に人が入った。その番号が前もって前景に入れてあれば、前景が空でなくなるので、読み待ちを起こして判定し直させる */
    fun wakeForegroundReaders(group: Int, sink: WakeSink) {
        val tty = objects[consoleTtyId] as? Tty ?: return
        if (tty.foregroundGroup == group) sink.wake(WaitKey(tty.id, WaitCondition.READABLE))
    }

    /**
     * プロセス [pid] の待ち [ws] の、そろっている key。前景を外れて端末を読めなくなったものも、そろったとする（続く読みが `IO` で返る）。
     * 状態で見るので、登録の直前に前景が変わっても、保存から戻した待ちでも取りこぼさない
     */
    fun readyKeys(ws: WaitSet, pid: Int): List<WaitKey> = ws.readyKeys(objects) { key, obj ->
        key.condition == WaitCondition.READABLE && obj is Tty && !mayUseTerminal(pid, obj)
    }
}
