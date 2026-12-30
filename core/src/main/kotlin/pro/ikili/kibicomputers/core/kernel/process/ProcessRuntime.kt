package pro.ikili.kibicomputers.core.kernel.process

import pro.ikili.kibicomputers.core.kernel.Machine
import pro.ikili.kibicomputers.core.kernel.MemoryRefusal
import pro.ikili.kibicomputers.core.kernel.ProcessMemory
import pro.ikili.kibicomputers.core.kernel.sched.FairShareGroup
import pro.ikili.kibicomputers.core.kernel.wait.WaitSet
import pro.ikili.kibicomputers.core.runtime.HostWork
import pro.ikili.kibicomputers.core.runtime.WasmFuelHandler
import pro.ikili.kibicomputers.core.runtime.WasmInstance
import pro.ikili.kibicomputers.core.runtime.component.link.LinkedComponent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.Condition

/**
 * プロセスの実行時だけのもの（保存しない）。
 *
 * 特に書かないものはカーネルロックの中で読み書きする。`holdsCpu`・`holdsPermit` はプロセスのスレッドだけが読み書きする。
 */
internal class ProcessRuntime(
    val machine: Machine,
    val process: Process,
    program: Program,
    driver: ProcessDriver,
) {
    @Volatile
    private var programRef: Program? = program

    @Volatile
    private var driverRef: ProcessDriver? = driver

    /** 動かす実行ファイル。[dropCode] の後（終わったプロセス）は読めない */
    val program: Program get() = checkNotNull(programRef) { "命令の列を手放した後のプロセスの program を読んだ（pid ${process.pid}）" }

    /** プロセスのドライバー。[dropCode] の後（終わったプロセス）は読めない */
    val driver: ProcessDriver get() = checkNotNull(driverRef) { "命令の列を手放した後のプロセスの driver を読んだ（pid ${process.pid}）" }

    /**
     * 勘定に数えていない（[retainedCodeCharged] が立っていない）[Program]（[Program.heapWeight] が正。同梱の WASM のほかはすべて）を持ったまま、
     * 終わったプロセス（断られた子、最初のインスタンスを作る前に kill された子）が、ゾンビとして表に残る間、命令の列と元のバイト列を生かし続けないよう、
     * [program] とドライバー（これも同じモジュールを持つ）への参照を切る（#1164）。終わった後のプロセスは、どちらも読まない。
     * 勘定に数えているものは、返すまで持ち続けるのでこれを呼ばない。カーネルロックの中、終わりの片付けの最後で呼ぶ
     */
    fun dropCode() {
        programRef = null
        driverRef = null
    }

    val pid: Int get() = process.pid

    /** 今このプロセスを動かしているスレッド（専用スレッド、または step を動かしているワーカー）。カーネルロックの中で書く */
    @Volatile
    var thread: Thread? = null

    /** ブロッキング型の専用スレッド（終わるのを待つため） */
    var dedicatedThread: Thread? = null

    /** 停止の印 */
    @Volatile
    var killed: Boolean = false

    /** 止めたシグナル（`stop()` で止めたなら `null`。最初のものを残す。カーネルロックの中で書く。#46） */
    var killSignal: KillSignal? = null

    /**
     * 止まりうる関数でない関数の中で燃料が切れ、前借りして巻き戻せるところを探している（プロセスのスレッドだけが読み書きする。#477）。
     * 下ろすと、前借りの速い道の控え（[fuelOverdraftInstance]）も消す（#887。古い控えで速い道を通らないため）
     */
    var fuelOverdraft: Boolean = false
        set(value) {
            field = value
            if (!value) fuelOverdraftInstance = null
        }

    /**
     * 前借りの間の速い道（#887）の控え: 前借りを決めたとき（カーネルロックの中で照合した）インスタンス。燃料切れの処理を呼んだインスタンスが
     * これと同じときだけ、ロックを取らずに負の残りを返す。[fuelOverdraft] が真の間だけ意味がある。実行時だけ（保存しない）。
     * プロセスのスレッドだけが読み書きする
     */
    var fuelOverdraftInstance: WasmInstance? = null

    /**
     * 前借りの間の速い道（#887）を通れる残りの下限（この値より大きい間だけ）。届いたら、遅い道（カーネルロックの中の確かめ・その場で足すのを試す）を
     * 1 回通って置き直す。[FUEL_OVERDRAFT_LIMIT] より小さくしない。[fuelOverdraft] が真の間だけ意味がある。プロセスのスレッドだけが読み書きする
     */
    var fuelOverdraftRecheckAt: Long = 0

    /** 前借りの間に遅い道（カーネルロックの中の確かめ）で前借りを続けると決めた回数（#887。テスト・計測用。プロセスのスレッドだけが読み書きする） */
    var fuelOverdraftSlowChecks: Long = 0

    /**
     * 前借りの間の燃料切れの処理が、スタックの確かめもカーネルロックも通らずに負の残りを返してよいか（速い道。#887）。プロセスのスレッドだけが呼ぶ。
     * 前借りの最中（[fuelOverdraft]）で、呼んだインスタンスが控え（[fuelOverdraftInstance]）と同じ、次に遅い道を通る残り（[fuelOverdraftRecheckAt]）に
     * 届いておらず、kill されておらず、作っている途中でなく、ホストの関数の中からのゲストの呼び出しでもないときだけ真
     */
    fun canSkipOverdraftCheck(instance: WasmInstance, remaining: Long): Boolean =
        fuelOverdraft && remaining > fuelOverdraftRecheckAt && instance === fuelOverdraftInstance &&
            !killed && loading == null && guestCallDepth == 0

    /** マシンの CPU を持っている（プロセスのスレッドだけが読み書きする） */
    var holdsCpu: Boolean = false

    /** サーバー全体のセマフォの許可を持っている（プロセスのスレッドだけが読み書きする） */
    var holdsPermit: Boolean = false

    /** 持っている許可を借りた公平の組（[holdsPermit] のときだけ意味がある。返すときはこの組へ。#738。プロセスのスレッドだけが読み書きする） */
    var permitGroup: FairShareGroup = FairShareGroup.NONE

    /**
     * スレッドを持つ待ちの枠（#1266）を取った公平の組。`null` なら持っていない。待っている間に持ち主が変わっても、取った組へ返す。
     * カーネルロックの中で読み書きする
     */
    var threadHoldGroup: FairShareGroup? = null

    /**
     * コンソールの TTY に書いて、まだ `Machine.pumpConsole` で書いていない（`Machine.consolePumpsReserved` に 1 つ数えている。#419・#890）。
     * カーネルロックの中で読み書きする。`Machine.reserveConsolePumpLocked` が立て、`Machine.releaseConsolePumpLocked`（`pumpConsole` と
     * プロセスの終わりの [ProcessRunner.finishLocked]）が下ろす。数との間に呼び出しを挟まないよう、setter を通さないフィールドにする
     */
    @JvmField
    var consolePumpReserved: Boolean = false

    /** スケジューラの「実行中」の数えに入っている。カーネルロックの中で読み書きする */
    var active: Boolean = false

    /** WASM のスタックがある（step の途中、専用スレッドが動いている間）。待機点かの判定に使う */
    var stackActive: Boolean = false

    /**
     * 線形メモリの使用量（#39。すべてのインスタンスの合計。インスタンスを閉じると減る）。
     * コンポーネントの core インスタンスの固定費（#270。[coreInstanceOverheadBytes]）もここに含む。
     * 固定費はインスタンスを閉じても減らず、プロセスの終わり（`finishLocked`）にまとめて返す
     */
    val memory: ProcessMemory = machine.memoryAccount.process(machine.config.maxProcessMemoryPages)

    /**
     * 線形メモリの基準（#83。差分の世代で、変わった区画だけを書けるか）。カーネルロックの中で読み書きする。
     * インスタンスと組で持つので、インスタンスを作り直したら（exec・戻し）基準はないものとして扱われる
     */
    var memoryBase: MemoryBase = MemoryBase.None

    /** 作ったインスタンス（作った順） */
    val instances: ProcessInstances = ProcessInstances()

    /** 最初に作ったインスタンス */
    var firstInstance: WasmInstance? = null

    /** 手持ちを持つインスタンス */
    var fuelHolder: WasmInstance? = null

    /** 作っている途中の記録 */
    var loading: LoadingFrame? = null

    /**
     * インスタンス化したコンポーネント（#263。[Program.component] のプロセスだけ。作り終えるまで `null`）。
     * プロセスのスレッドだけが使う（中の core インスタンスは [instances] にも入れてある）
     */
    var component: LinkedComponent? = null

    /**
     * コンポーネントの core インスタンスの固定費として RAM（[memory]）に数えたバイト数（#270。[CORE_INSTANCE_OVERHEAD_BYTES] × 作り始めた数）。
     * カーネルロックの中で読み書きし、プロセスの終わり（`finishLocked`）にまとめて返して 0 にする
     */
    var coreInstanceOverheadBytes: Long = 0

    /**
     * コンポーネントの間で渡す一時的な値の分として RAM（[memory]）に予約している量（#1269。`LinkEnv.tryHold`）。プロセスのスレッドだけが変え、
     * 呼び出しが終わるたびに返す。`finishLocked` が読むのは、そのスレッドの WASM のスタックがなくなった後
     */
    var canonHoldBytes: Long = 0

    /** 今の待ち */
    var waitSet: WaitSet? = null

    /**
     * 区切って続けている GC の数え直し（#1095。ADR 0048 の「追記（#1095）」）。立っている間の step は、WASM を動かさずに続きを辿る。
     * カーネルロックの中で読み書きする（中身を辿るのはプロセスのスレッドだけ）。保存しない（戻したプロセスは 0 から数える）
     */
    var gcRecount: PendingGcRecount? = null

    /**
     * 終わりを待っているホスト側の処理（#358。[HostCompletion] のオブジェクトID → 処理）。閉じていないものは、プロセスの終わりで閉じる。
     * カーネルロックの中で読み書きする
     */
    val hostWaits: HashMap<Int, PendingHostWait> = HashMap()

    /** step の途中に起こされた（スレッドが外れたら CPU の待ち行列に入れる） */
    var pendingSchedule: Boolean = false

    /**
     * 保存から戻した直後の起こし（#85、ADR 0085。保存データの `wakeOnRestore`）。立っている間の最初の step は、[waitSet] があれば
     * そろった key（空でもよい）で、なければ空の並びで `resume` する（揃っていなくても待ち直さない・燃料切れの巻き直しにしない）。
     * 燃料がなく step に入れなければ立てたまま残す。カーネルロックの中で読み書きする。実行時だけ（保存は `wakeOnRestore` に写す）
     */
    var restoreWake: Boolean = false

    /**
     * 燃料待ち（・quiesce の解除待ち）から起こされた。燃料待ちの列に入れるときに下ろす。立ったまま列に残っているものは、CPU の待ち行列へ
     * 入れ終えた後の例外で列から外しそこねたもの（[Machine.wakeFuelWaitersLocked] が、起こし直さずに外す。#1327）。カーネルロックの中で読み書きする
     */
    var fuelReady: Boolean = false

    /** 燃料待ちの列に、スレッドを持たない待ち手として入っている */
    var fuelWaitThreadless: Boolean = false

    /**
     * 燃料待ちの列で、CPU の待ち行列にいたプロセスの後ろに回る（スライスを使い切って巻き戻した待機点型と、その tick の最後のスライスを使い切った後に
     * CPU を取り直して燃料がなかったスレッドを持つ待ち手。#47、#742、ADR 0047）。
     * カーネルロックの中で読み書きする
     */
    var fuelWaitBehindCpu: Boolean = false

    /**
     * スライスを使い切って譲ったスレッドを持つ待ち手が、CPU を返す前に燃料待ちの列へ並んでいる間（#1085。ProcessRunner の `onFuelExhausted`）。
     * 燃料がなくて待っているのではないので、並んだ時点では `WAITING_FUEL` にも `fuelBlockingWaits` にも入れないが、起こす側が燃料がなくて
     * 起こせなかったときは、次の tick の補充までスレッドを持ったまま燃料を待つので、そこで数える（[Machine.wakeFuelWaitersLocked]）。
     * カーネルロックの中で読み書きする
     */
    var fuelQueuedYield: Boolean = false

    /** [fuelQueuedYield] の待ちを、燃料待ちとして数え済み（`WAITING_FUEL` にして `fuelBlockingWaits` に足した）。カーネルロックの中で読み書きする */
    var fuelQueuedYieldCounted: Boolean = false

    /**
     * 燃料切れで巻き戻すよう頼んだ（#339）。step の中でだけ立つ（ドライバーが [ProcessContext.takeFuelUnwind] で消す）。
     * プロセスのスレッドだけが読み書きする
     */
    var fuelUnwound: Boolean = false

    /** [fuelUnwound] を立てたときの燃料の残り（負。行き過ぎた分）。マシンの燃料に書き戻す */
    var fuelUnwindRemaining: Long = 0

    /**
     * 巻き戻しで退避したフレームが知らせた、次の巻き直しの型の比べの燃料の和（#1155。`WasmAsyncStack.rewindCost`）。WASM を動かしている
     * スレッドだけが読み書きする（フレームごとにカーネルロックを取らない）。待ち点に着いたとき（`ProcessRunner.takeRewindCost`）に取り出して 0 に
     * 戻し、マシンの燃料から借りとして引く。保存の対象ではない（巻き戻すたびに、巻き直しの前に引き終える）
     */
    var rewindCompareCost: Long = 0

    /**
     * 巻き戻しで退避したフレームの、次の巻き直しで止まった待ち点まで通る燃料の和（#1279。`WasmAsyncStack.pushSite`）。扱いは [rewindCompareCost] と同じ。
     * フレーム 1 つにつき必ず正の値を足すので、0 なら「前に引いてから巻き戻していない」
     */
    var rewindSiteCost: Long = 0

    /**
     * 退避の配列（[Process.asyncStack]）が `AsyncStack.UNCOUNTED_CAPACITY` より伸びた分として RAM（[memory]）に数えたバイト数（#1279）。WASM を動かしているスレッドが
     * 足し、[releaseAsyncStackBytes] が返す
     */
    private var asyncStackBytes: Long = 0

    /** 退避の配列が伸びる分 [bytes] を RAM に数える。断られたら何も数えずに `false` */
    fun reserveAsyncStackBytes(bytes: Long): Boolean {
        if (!memory.tryReserveBytes(bytes)) return false
        asyncStackBytes += bytes
        return true
    }

    /** [reserveAsyncStackBytes] で数えた分を返す（プロセスの終わりと、表に入れずに捨てる復元）。何度呼んでも 1 回だけ返す */
    fun releaseAsyncStackBytes() {
        val bytes = asyncStackBytes
        asyncStackBytes = 0
        if (bytes > 0) memory.releaseBytes(bytes)
    }

    /**
     * [fuelUnwound] を立てたとき、マシンの燃料がまだ残っていた（燃料切れでなく、譲るための巻き戻し）。数え口を分けるだけ（#47）。
     * 巻き戻しの費用を引いた後に 0 以下になったら、燃料切れとして数える（[fuelUnwound] の後始末のところで決める）
     */
    var fuelUnwindYield: Boolean = false

    /**
     * このプロセスが燃料のスライスを受け取った回数（燃料待ち・CPU の列から取ったものと、その場で足したもの。#740）。実行時だけの数え口で、保存しない。
     * カーネルロックの中で書く。接続層の負荷試験が、同じ台の中で計算し続けるプロセスが全部進んでいるか（1本だけが回り続けていないか）を見るために読む
     */
    var fuelGrants: Long = 0

    /** 燃料待ちからの巻き直しの途中（#339）。止まった燃料切れの呼び出しに着いたら消す。プロセスのスレッドだけが読み書きする */
    var rewindingForFuel: Boolean = false

    /**
     * ホスト関数の中からゲストの export を呼んでいる深さ（#73。[ProcessContext.callGuest]）。0 より大きい間の燃料切れは巻き戻さない。
     * 実行時だけ（保存しない）。プロセスのスレッドだけが読み書きする
     */
    var guestCallDepth: Int = 0

    /** ホスト関数の途中で足した、まだ払っていない燃料（#1268。払うのは `ProcessRunner.payingHostWork`）。プロセスのスレッドだけが読み書きする */
    val hostWork: HostWork = HostWork()

    /** p2 のディレクトリの一覧の先読み（[ProcessContext.directoryReadAhead]）。終わったら捨てる。ほかはプロセスのスレッドだけが読み書きする */
    var directoryReadAhead: DirectoryReadAhead? = null

    /** 燃料待ちの条件変数（カーネルロックの） */
    val fuelCondition: Condition = machine.lock.newCondition()

    /** 最後に出た例外（テスト・ログ用） */
    @Volatile
    var lastError: Throwable? = null

    /** 例外で `CRASHED` になったときの理由（コンソールに出す短い英語。#41）。カーネルロックの中で書く */
    var crashReason: String? = null

    /**
     * `memory.grow` を RAM の上限で最後に断った段（#407・#48）。断っていなければ `null`。この後にプロセスが異常終了したら、メモリ不足が原因だったと表示する。
     * 断った直後に [ProcessMemory.lastRefusal] を写す（後の別の確保で上書きされても、grow を断った段を出せるように）。
     * プロセスのスレッドが、ロックを持たずに書く
     */
    @Volatile
    var memoryGrowRefusal: MemoryRefusal? = null

    /**
     * `kibi:computer/memory` の `commit` を RAM の上限で最後に断った段（#408・#48。範囲外で断ったときは書かない）。[memoryGrowRefusal] と同じく、
     * この後にプロセスが異常終了したら、メモリ不足が原因だったと表示する。プロセスのスレッドが、ロックを持たずに書く
     */
    @Volatile
    var memoryCommitRefusal: MemoryRefusal? = null

    /**
     * 最後に作ろうとした core インスタンス（[ProcessContext.instantiate]、最初のインスタンス、コンポーネントの core インスタンスのそれぞれ）が、RAM の上限で確保を断られて作れなかった（#48）。
     * この後にプロセスが [pro.ikili.kibicomputers.core.runtime.WasmLinkException] で異常終了したら、メモリ不足と表示する。
     * 次に作るときに下ろす。プロセスのスレッドが、ロックを持たずに書く
     */
    @Volatile
    var instantiateRefusedMemory: Boolean = false

    /**
     * [program] のヒープの重さ（[Program.heapWeight]）を、サーバー全体の勘定（`MachineScheduler.retainedCode`）に数えている（#1164）。
     * 最初のインスタンスを作る前に立て、プロセスがゾンビを含めてマシンの表（`Machine.runtimes`）から外れるとき（刈り取り・次の起動・
     * マシンの close）か、表に入らずに捨てる復元のとき（`PreparedRestore.discard`）に、`compareAndSet` で 1 回だけ下ろして返す
     * （勘定に数えたゾンビは [program] を持ち続けるので、終わったときには返さない。数えていない重いものは終わりで [dropCode] が参照を切る）
     */
    val retainedCodeCharged: AtomicBoolean = AtomicBoolean()

    /**
     * 最初のインスタンスを作る前に、使用中のプログラムの上限（#1164）で断られた（init と復元は断らない。#1267）。この後の [pro.ikili.kibicomputers.core.runtime.WasmLinkException] の
     * 異常終了は、どの上限に当たったかを書いたメモリ不足にする
     */
    @Volatile
    var retainedCodeRefused: Boolean = false

    /**
     * ホスト関数の支払いで手持ちが負になった分（0 以下。#1268）。手持ちをマシンに返したら 0。例外で抜けるときに返し（`ProcessRunner.returnDebtLocked`）、
     * 前借りの上限に届いていれば、次のホスト関数の入口が燃料を待つ（`ProcessRunner.awaitHostDebt`）。プロセスのスレッドだけが触る。
     * 保存しない（復元した手持ちは 0）
     */
    var hostDebt: Long = 0

    /** このプロセスの燃料切れの処理（カーネルが作る） */
    lateinit var fuelHandler: WasmFuelHandler

    /** このプロセスの [ProcessContext] */
    lateinit var context: ProcessContext

    /** 今の holder（作っている途中なら仮の holder、そうでなければ [fuelHolder]） */
    val currentHolder: WasmInstance?
        get() {
            val frame = loading ?: return fuelHolder
            return frame.provisional
        }
}
