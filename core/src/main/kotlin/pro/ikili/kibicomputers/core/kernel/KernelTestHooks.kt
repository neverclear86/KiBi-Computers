package pro.ikili.kibicomputers.core.kernel

import pro.ikili.kibicomputers.core.kernel.boot.BootVolumeOpener
import pro.ikili.kibicomputers.core.kernel.process.Process
import pro.ikili.kibicomputers.core.kernel.process.ProcessRuntime

/**
 * テスト用の内部のフック。競合の順番をテストで作るために、決まった場所で止められる。既定は何もしない。
 *
 * 多くは `(マシン, pid)` を受け取る（[beforeInitExec] などはマシンだけ、[atSpawnStage] は段（[SpawnStage]）だけ、[afterReapLocked] は
 * 刈り取ったプロセスの記録）。
 * [afterReapLocked]・[afterFinishLocked]・[stopBeforeInterrupt]・[duringRestoreInstall]・[afterRestoreAdopt]・[duringInitSpawn]・[duringSpawn]・[atSpawnStage]・[duringRebootPost]・
 * [duringFuelWake] はカーネルロックの中、ほかはロックの外で呼ぶ（それぞれの KDoc を見る）。ロックの中のフックで、カーネルロックを要る別のスレッドを待つとデッドロックする。
 */
internal class KernelTestHooks {
    /** step（専用スレッド）の終わりの、登録を外す前（WASM は終わっている） */
    @Volatile
    var beforeUnregister: ((Machine, Int) -> Unit)? = null

    /** step（専用スレッド）の終わりの、登録を外して割り込みの印を消した後・プールへ返る前 */
    @Volatile
    var afterUnregister: ((Machine, Int) -> Unit)? = null

    /**
     * プロセスを終えた（`finishLocked`。`exit`・`exceptionExit`）後・CPU と許可を返す前（ロックの外。プロセスのスレッド）。
     * 終わったプロセスが CPU の持ち主のままの間を広げられる（#828。`recoverLeaks` が、次の step のその間を漏れと見誤らないことの確かめ）
     */
    @Volatile
    var afterFinish: ((Machine, Int) -> Unit)? = null

    /**
     * `finishLocked` がプロセスを実際に終わりにし、片付けをみな（最後の `checkAllDoneLocked` まで）終えた直後（カーネルロックの中。
     * `finishLocked` と同じロックの区間。#1099）。1 プロセスにつき 1 回だけ呼ぶ（もう終わっていて何もしなかった回では呼ばない）。
     * 呼ぶのは `finishLocked` を呼んだスレッド（プロセスのスレッドのほか、kill を出した側や register・unregister のこともある）。
     * 片付けの後に別の道がロックの外で返すのではなく、`finishLocked` が 1 回で返したことを、勘定をここで記録して確かめるのに使う。
     * 例外を投げない（投げると、呼び出し元の後の片付け（CPU と許可を返すなど）が飛ぶ）。待たない（ロックを持っているので、
     * カーネルロックを要る別のスレッドを待つとデッドロックする）。割り込みで投げる・すぐ戻る操作をしない（`finishLocked` の KDoc の決まり）
     */
    @Volatile
    var afterFinishLocked: ((Machine, ProcessRuntime) -> Unit)? = null

    /** 待機点型の step を始める前（起こされて CPU を受け取った後、`readyKeys` を求める前） */
    @Volatile
    var beforeStepStart: ((Machine, Int) -> Unit)? = null

    /** 待機点型の step で許可を取った後、2回目の `readyKeys` を求める前 */
    @Volatile
    var afterStepPermit: ((Machine, Int) -> Unit)? = null

    /** 待機点型の step で、燃料切れで `_start` まで巻き戻した後・燃料待ちの列に入れる前（#396） */
    @Volatile
    var beforeFuelUnwound: ((Machine, Int) -> Unit)? = null

    /**
     * 待機点型の step で、入出力の待ち（`StepResult.Wait`）の待ちを登録する直前（カーネルロックの外。プロセスのスレッド。#1155）。
     * ここで少し待つと、判定の時点ではそろっていなかった条件（短い時計）が、登録の時点でそろっている道を作れる
     */
    @Volatile
    var beforeWaitRegister: ((Machine, Int) -> Unit)? = null

    /**
     * 待ち点の GC の数え直し（#1002）で、インスタンスを辿る直前（カーネルロックの外。プロセスのスレッド）。例外を投げると、辿って出た例外として扱う。
     * ここで別のスレッドの kill と同じくインスタンスを閉じると、辿っている最中に閉じた場合を作れる
     */
    @Volatile
    var duringGcRecount: ((Machine, Int) -> Unit)? = null

    /** 待ち点の GC の数え直しの費用の差し替え（#1002。区切り 1 つで辿った手間 → 燃料（#1095）。`null` なら `gcRecountFuel`） */
    @Volatile
    var gcRecountFuel: ((Long) -> Long)? = null

    /** GC の数え直しの区切り 1 つの手間の上限の差し替え（#1095。`null` なら手持ちの燃料とスライスから決める） */
    @Volatile
    var gcRecountSliceWork: Long? = null

    /** GC の数え直しの途中の状態のヒープの、サーバー全体の上限の差し替え（#1095。バイト。`null` なら最大ヒープの 1/8） */
    @Volatile
    var gcRecountHeapLimit: Long? = null

    /** 使われている間のプログラムが持ち続けるヒープの、サーバー全体の上限の差し替え（#1164。バイト。`null` なら最大ヒープの 1/8） */
    @Volatile
    var retainedCodeLimit: Long? = null

    /** 使われている間のプログラムが持ち続けるヒープの、1 台あたりの上限の差し替え（#1164。バイト。`null` なら全体の上限（差し替えを含む）の 1/4） */
    @Volatile
    var retainedCodeOwnerLimit: Long? = null

    /** 読み込みを待つ実行ファイルのバイト数の、サーバー全体の上限の差し替え（#1267。`null` なら最大ヒープの 1/8） */
    @Volatile
    var pendingLoadBytesLimit: Long? = null

    /** 読み込みを待つ実行ファイルのバイト数の、1 台あたりの上限の差し替え（#1267。`null` なら 32 MiB） */
    @Volatile
    var pendingLoadBytesMachineLimit: Long? = null

    /** GC の数え直しの区切りを辿った後（カーネルロックの外。プロセスのスレッド。#1095。引数は、終わったか） */
    @Volatile
    var afterGcRecountSlice: ((Machine, Int, Boolean) -> Unit)? = null

    /**
     * 燃料待ちの待ち手 1 つを起こす途中（カーネルロックの中。起こす側のスレッド: ディスパッチャー、燃料を返したプロセス、外れた step、
     * quiesce の解除。#1327）。3 つ目の引数は、CPU の待ち行列へ入れ終えたか（`false` なら入れる前、`true` なら入れた後・燃料待ちの列から外す前）。
     * 例外を投げると、起こす途中のヒープ不足などを作れる（[Machine.wakeFuelWaitersLocked] が受け止める）
     */
    @Volatile
    var duringFuelWake: ((Machine, Int, Boolean) -> Unit)? = null

    /**
     * スレッドを持つプロセスが燃料待ちから起こされた後・CPU を取りに行く前（カーネルロックの外。プロセスのスレッド。#742）。
     * ここで止めると、起こされたスレッドが CPU の待ち行列に着くまでの間を広げられる
     */
    @Volatile
    var afterFuelWait: ((Machine, Int) -> Unit)? = null

    /**
     * スレッドを持つプロセスが燃料切れの処理（ProcessRunner の `onFuelExhausted`）で次の手持ちを受け取り、状態を戻した後
     * （カーネルロックの外。プロセスのスレッド。#1085）。待っている間に `WAITING_FUEL` にした状態が戻ったかを確かめるのに使う
     */
    @Volatile
    var afterFuelExhaustedGrant: ((Machine, Int) -> Unit)? = null

    /** プロセスがコンソールの TTY に書いた後・自分のスレッドで表示デバイスに書く前（#419。カーネルロックの外） */
    @Volatile
    var beforeConsoleFlush: ((Machine, Int) -> Unit)? = null

    /**
     * プロセスが電源の求め（`requestShutdown`・`requestReboot`。#306）を出す前（カーネルロックの外。プロセスのスレッド）。
     * ホスト関数の包みが止められていないことを確かめた後なので、ここで `stop()` を挟むと、確かめてから求めるまでの競合を作れる
     */
    @Volatile
    var beforePowerRequest: ((Machine, Int) -> Unit)? = null

    /**
     * `ProcessContext.beginDeviceInvoke`（#77）で、デバイスを引いた後・実行に回す前（カーネルロックの外。プロセスのスレッド）。
     * ここでデバイスを付け替えると、引いた後の付け替えを作れる（引き直さないことの確かめ。ADR 0066）
     */
    @Volatile
    var afterDeviceInvokeResolve: ((Machine, Int) -> Unit)? = null

    /** `stop()` で、登録を確かめた後・割り込みを送る前（カーネルロックの中） */
    @Volatile
    var stopBeforeInterrupt: ((Machine, Int) -> Unit)? = null

    /** 起動ディスクを開く口の差し替え（`null` なら既定の [BootVolumeOpener.DEFAULT]） */
    @Volatile
    var bootVolumes: BootVolumeOpener? = null

    /** 起動の手順で、ディスクを探し終えて init を作る前（ロックの外。ワーカーのスレッド） */
    @Volatile
    var beforeInitExec: ((Machine) -> Unit)? = null

    /** 復元（#85）の前段を終えて、後段（カーネルロックの中）に入る前（ロックの外。起動用のスレッド） */
    @Volatile
    var beforeRestoreInstall: ((Machine) -> Unit)? = null

    /** 復元の後段の途中（カーネルロックの中。表を入れた後、実行時の部分を作る前）。例外を投げると後段の失敗になる */
    @Volatile
    var duringRestoreInstall: ((Machine) -> Unit)? = null

    /**
     * 復元の後段で、プロセス1つを `runtimes` に入れてインスタンスを渡した直後（カーネルロックの中。引数は pid）。
     * 例外を投げると、それ以降のプロセスが `runtimes` に入らないまま失敗する（採用済みと未採用が混ざる位置。#671）
     */
    @Volatile
    var afterRestoreAdopt: ((Machine, Int) -> Unit)? = null

    /**
     * 起動の init を作る区間の途中（カーネルロックの中。表に足して実行時の部分を作った後、`RUNNING` にする前。#625）。
     * ロックを取らずに読む口（[Machine.isRunningOrBooting]）が、この間も正しく見えるかを確かめるのに使う。
     * 例外を投げると、足した分が巻き戻される（#629）
     */
    @Volatile
    var duringInitSpawn: ((Machine) -> Unit)? = null

    /**
     * すべての spawn の途中（カーネルロックの中。表・オブジェクト・fd・実行時の部分・専用スレッドを確保した後、スレッドを動かす・
     * 待ち行列に積む前。init なら [duringInitSpawn] の後）。例外を投げると、足した分が巻き戻される（#629）
     */
    @Volatile
    var duringSpawn: ((Machine, Int) -> Unit)? = null

    /**
     * 終わったプロセスを刈り取った直後（`reapLocked`。カーネルロックの中。表から外した後）。刈り取った瞬間の状態（前景グループが
     * 空になっていないか、など。#1278）を、時間に頼らずに確かめるのに使う
     */
    @Volatile
    var afterReapLocked: ((Machine, Process) -> Unit)? = null

    /**
     * spawn が表に足す各段を終えるたびに呼ぶ（カーネルロックの中。段は [SpawnStage]）。例外を投げると、そこまでに足した分が巻き戻される（#629）。
     * 途中の段（fd が途中まで入った、親のハンドルを保持しただけ、など）での失敗を再現するのに使う
     */
    @Volatile
    var atSpawnStage: ((SpawnStage) -> Unit)? = null

    /**
     * 再起動の求めを通知の列に積む区間の途中（カーネルロックの中。通知の印を立てた後、求めの印を下ろす前。#626）。
     * ロックを取らずに読む口（[Machine.isRunningBootingOrRebooting]）が、この間も正しく見えるかを確かめるのに使う
     */
    @Volatile
    var duringRebootPost: ((Machine) -> Unit)? = null
}

/** spawn が表に足す段（[KernelTestHooks.atSpawnStage]）。段を終えた直後に呼ぶ */
internal enum class SpawnStage {
    /** 表（プロセスの表）に足した。オブジェクトはまだない */
    TABLE,

    /** プロセスのオブジェクトを足した（init なら initPid も） */
    OBJECT,

    /** 子の fd を1つ割り当てた（割り当てるたびに呼ぶ） */
    FD,

    /** 親に返すハンドルの参照を足した。fd にはまだ入れていない */
    HANDLE_RETAINED,

    /** 親に返すハンドルを親の fd 表に入れた */
    HANDLE,

    /** 実行時の部分を作った。まだ表（runtimes）に足していない */
    RUNTIME_INIT,

    /** 実行時の部分を表（runtimes）に足した */
    RUNTIME,
}
