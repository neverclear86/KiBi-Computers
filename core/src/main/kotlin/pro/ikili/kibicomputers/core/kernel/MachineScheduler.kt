package pro.ikili.kibicomputers.core.kernel

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.core.device.DeviceFailureLog
import pro.ikili.kibicomputers.core.kernel.process.ProcessRuntime
import pro.ikili.kibicomputers.core.persist.DiskSpaceGuard
import pro.ikili.kibicomputers.core.persist.ModuleStore
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.PendingBytesLimits
import pro.ikili.kibicomputers.core.kernel.process.ProgramCache
import pro.ikili.kibicomputers.core.kernel.sched.Dispatcher
import pro.ikili.kibicomputers.core.kernel.sched.FairShareGroup
import pro.ikili.kibicomputers.core.kernel.sched.GcRecountHeapBudget
import pro.ikili.kibicomputers.core.kernel.sched.KernelThread
import pro.ikili.kibicomputers.core.kernel.sched.PermitPool
import pro.ikili.kibicomputers.core.kernel.sched.RetainedCodeBudget
import pro.ikili.kibicomputers.core.kernel.sched.ThreadHoldQuota
import pro.ikili.kibicomputers.core.kernel.sched.WorkerPool
import pro.ikili.kibicomputers.core.kernel.time.ExecutorTimerService
import pro.ikili.kibicomputers.core.kernel.time.TimerService
import pro.ikili.kibicomputers.core.runtime.InterpreterReason
import pro.ikili.kibicomputers.core.runtime.InterpreterUse
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.WasmRuntime
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentHost
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.validation.ModuleLimits
import java.util.Collections
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.locks.ReentrantLock

/**
 * コンピューター（[Machine]）を動かすスケジューラ。サーバーに1つ。接続層がサーバーの起動で作り、停止で [close] する（#43）。
 *
 * - 同時に WASM を実行するマシンの数は、公平な許可（[PermitPool]）で [SchedulerConfig.maxConcurrentMachines] までに抑える
 * - [tick] はメインスレッドから毎 tick 呼ぶ。tick の番号を進め、通知のあるマシンだけ [MachineHost] に配る。台数によらない
 * - 保存の前に [pauseAll] で全マシンを止める
 *
 * スレッド: [tick] はメインスレッドから呼ぶ。ほかはどのスレッドから呼んでもよい（[awaitTermination] はカーネルのスレッドから呼べない）。
 */
@ApiStatus.Internal
public class MachineScheduler private constructor(
    /** 設定 */
    public val config: SchedulerConfig,
    internal val options: SchedulerInternals,
) : AutoCloseable {
    /** [config] の設定でスケジューラを作る。ディスパッチャーのスレッドが動き始める */
    @JvmOverloads
    public constructor(config: SchedulerConfig = SchedulerConfig.DEFAULT) : this(config, SchedulerInternals())

    internal companion object {
        /** `KiBi-timer` のスタック（タイマーを鳴らすだけなので小さくてよい） */
        private const val TIMER_STACK_BYTES: Long = 1L * 1024 * 1024

        /** 接続層の例外の投げた場所を決めるスタックの段数（標準ライブラリのフレームは数えない。#674） */
        internal const val HOST_FAILURE_FRAMES = 3

        /** スタックトレースを出した、接続層の例外の場所を覚える数の上限（#674。仮の値） */
        internal const val HOST_FAILURE_TRACE_LIMIT = 64

        /** 1 台が読み込みを待たせられる実行ファイルのバイト数の上限（仮: 32 MiB。確定は #251。#1267） */
        internal const val MAX_PENDING_LOAD_BYTES_PER_MACHINE: Long = 32L * 1024 * 1024

        /** 内部の設定（テスト用の差し替え）を付けてスケジューラを作る。 */
        @JvmSynthetic
        internal fun create(config: SchedulerConfig, options: SchedulerInternals): MachineScheduler = MachineScheduler(config, options)
    }

    private val tickCounter = AtomicLong()
    private val machines = ConcurrentHashMap<Long, Machine>()
    private val nextMachineId = AtomicLong(1)
    private val notifyQueue = ConcurrentLinkedQueue<Machine>()
    private val hostCallQueue = ConcurrentLinkedQueue<Machine>()

    /**
     * 通知・ホスト呼び出しを待つマシンの、持ち越しの列（#356）。[tick] の頭で [notifyQueue]・[hostCallQueue] から移し、前から処理する。
     * 予算で打ち切ったときの残りが、次の tick に残る。保存はしない（実行時だけのもの）。
     * スレッド安全でないので、[carryOwner] を取った [tick] だけが触る（重なった [tick] は触らない）
     */
    private val notifyCarry = ArrayDeque<Machine>()
    private val hostCallCarry = ArrayDeque<Machine>()

    /**
     * 持ち越しの列を触っている [tick] がある間 `true`。[tick] が重なっても（テストがほかのスレッドから呼ぶ・配る中や呼び出しの中から呼ぶ）、
     * 列を触るのは1つだけにする。取り合いではなく compare-and-set なので待たない（マシンのロックとの順を気にしなくてよい）。
     * 取る・放すで、前の [tick] が列に書いたものが次の [tick] から見える
     */
    private val carryOwner = AtomicBoolean()

    /** スレッドを持つ待ちの枠（#1266。取り返しは `Machine.acquireThreadHoldLocked`・`releaseThreadHoldLocked` から） */
    internal val threadHolds = ThreadHoldQuota(
        groupLimit = config.maxBlockingProcessesPerGroup,
        totalLimit = config.maxBlockingProcesses,
        guarantee = config.guaranteedBlockingProcessesPerGroup,
    )

    /** 接続層の例外のスタックトレースを、もうログに出した場所（種類・例外のクラス・呼んだ側のスタック。#674） */
    private val hostFailureTraced: MutableSet<List<Any>> = ConcurrentHashMap.newKeySet()

    /** [claimHostFailureTrace] の結果（#674） */
    internal enum class HostFailureTrace {
        /** まだ記録になかった場所。今回スタックトレースを出す */
        NEW,

        /** 記録済みの場所（スタックトレースはもう出した） */
        KNOWN,

        /** 記録が [HOST_FAILURE_TRACE_LIMIT] 個に達していて、新しい場所を覚えられない（スタックトレースはどこにも出ていない） */
        LIMIT_REACHED,
    }

    /**
     * 接続層の例外 [t]（種類は `Machine` の `HostFailureKind` の ordinal [kind]）の投げた場所で、スタックトレースを出すのが
     * スケジューラ全体で最初なら [HostFailureTrace.NEW]（以後は [HostFailureTrace.KNOWN]。#674）。
     * 場所は、種類・例外のクラス・スタックの上から [HOST_FAILURE_FRAMES] 個で決める（標準ライブラリのフレームは数えない。[hostFailureSite]）。
     * 覚える場所は [HOST_FAILURE_TRACE_LIMIT] 個まで（超えたら、新しい場所は [HostFailureTrace.LIMIT_REACHED]）
     */
    internal fun claimHostFailureTrace(kind: Int, t: Throwable): HostFailureTrace {
        val site = hostFailureSite(kind, t, HOST_FAILURE_FRAMES)
        if (site in hostFailureTraced) return HostFailureTrace.KNOWN
        if (hostFailureTraced.size >= HOST_FAILURE_TRACE_LIMIT) return HostFailureTrace.LIMIT_REACHED
        return if (hostFailureTraced.add(site)) HostFailureTrace.NEW else HostFailureTrace.KNOWN
    }

    /** デバイスのメソッドの失敗（internal error）のログ。スケジューラ全体で間引く（#679） */
    internal val deviceFailureLog = DeviceFailureLog()

    /** 期限の tick に起こすマシン（[wakeAtTick]。今はゲストの再起動の待ちだけ。#635）。期限の早い順。[wakeLock] の中で触る */
    private val wakeQueue = PriorityQueue<TickWake>(compareBy<TickWake> { it.tick }.thenBy { it.seq })
    private val wakeLock = ReentrantLock()
    private var wakeSeq = 0L

    /** ブロッキング型の専用スレッド（終わるのを待つため） */
    internal val dedicatedThreads: MutableSet<Thread> = Collections.newSetFromMap(ConcurrentHashMap())

    internal val workers = WorkerPool(config.workerStackBytes, options.workerIdleMillis, options.executor)

    /**
     * 同時に WASM を実行するマシンの数の許可（公平の組の巡回、組の中は FIFO。#350・#738）。待機点型の step は、許可を受け取ってから
     * ワーカーに渡すので、許可を待つ間はスレッドを持たない
     */
    internal val permits = PermitPool(
        config.maxConcurrentMachines,
        workers,
        perGroupLimit = config.maxConcurrentMachinesPerGroup.let { if (it == 0) Int.MAX_VALUE else it },
    )

    /**
     * 起動の手順（`BootSequence`）と復元の前段（`MachineRestore`）を動かすスレッド `KiBi-boot-*`（#350。[SchedulerConfig.maxConcurrentMachines] 本まで、
     * 残りは待ち行列）。ホストの I/O・前の起動のスレッドを待って止まるので、ワーカーとは分ける。
     * モジュールのコンパイルは、スレッドを持たずに待ち、終わったら続きをここに積み直す（init は #358、復元は #577）。
     * 1,000 台を一度に起動しても、スレッドは台数分できない（メインスレッドが作るのも、この本数まで）
     */
    internal val bootExecutor: ThreadPoolExecutor = run {
        val counter = AtomicInteger()
        val n = config.maxConcurrentMachines
        ThreadPoolExecutor(n, n, options.workerIdleMillis, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) { r ->
            KernelThread("KiBi-boot-${counter.incrementAndGet()}", config.threadStackBytes, r)
        }.apply { allowCoreThreadTimeOut(true) }
    }
    internal val dispatcher = Dispatcher<Machine>(config.threadStackBytes) { machine -> machine.dispatchFuelWaiters() }

    internal val hooks = KernelTestHooks()

    /** ヒープの枠（#1290）。テストの差し替え（[hooks]）は、使うときに先に見る */
    internal val heapBudgets = HeapBudgets(Runtime.getRuntime().maxMemory(), config)

    /** 実行ファイルの読み込み（変換・挿入・パース・コンパイル）を行うスレッド（#37。[SchedulerConfig.compilerThreads] 本まで） */
    private val compilerExecutor = ProgramCache.compilerExecutor(config.compilerThreads, config.threadStackBytes)

    /** 読み込んだ実行ファイルの共有（#37。`Machine.exec` が使う） */
    internal val programs: ProgramCache = ProgramCache(
        config.programCacheEntries,
        config.programCacheBytes,
        compilerExecutor,
        failureTtlNanos = options.programFailureTtlNanos,
        maxPendingPerGroup = config.maxPendingLoadsPerGroup.let { if (it == 0) Int.MAX_VALUE else it },
        pendingBytesLimits = PendingBytesLimits(
            owner = { hooks.pendingLoadBytesMachineLimit ?: MAX_PENDING_LOAD_BYTES_PER_MACHINE },
            group = { if (config.ownerGroups) pendingLoadBytesLimit() / 2 else Long.MAX_VALUE },
            total = ::pendingLoadBytesLimit,
        ),
    )

    /**
     * 読み込みを待つ実行ファイルのバイト数の、サーバー全体の上限（#1267。仮: 最大ヒープの 1/8。確定は #251）。1 人の持ち主はその 1/2 まで。
     * テストは [KernelTestHooks.pendingLoadBytesLimit]・[KernelTestHooks.pendingLoadBytesMachineLimit] で差し替える
     */
    private fun pendingLoadBytesLimit(): Long = hooks.pendingLoadBytesLimit ?: heapBudgets.pendingLoadBytes

    /**
     * サーバー全体の RAM の勘定（#362。上限は [SchedulerConfig.totalMemoryBytes]）。各マシンの勘定（[Machine.memoryAccount]）の親。
     * 全体の残りが足りなければ、どのマシンでも `memory.grow`・`/tmp` への書き込み・プロセスの生成を断る
     */
    internal val memoryAccount: MemoryAccount = MemoryAccount(config.totalMemoryBytes)

    /** タイマーの期限を待つ口（#64、ADR 0064。既定はスレッド `KiBi-timer` 1本） */
    internal val timerService: TimerService = options.timers ?: ExecutorTimerService(TIMER_STACK_BYTES)

    /** 待機点保存が指すモジュールの置き場（#82） */
    internal val moduleStore: ModuleStore = options.moduleStore ?: config.moduleStore

    private val pauseLock = ReentrantLock()
    private val pauseCondition = pauseLock.newCondition()
    private var paused = false
    private var activeCount = 0

    @Volatile
    private var closed = false

    /** 許可を取った回数（数え口） */
    internal val permitAcquisitions = AtomicLong()

    /** [tick] が通知を配ったマシンの数の合計（数え口） */
    internal val tickVisitedMachines = AtomicLong()

    /** [tick] で、通知かホスト呼び出しを予算で打ち切った（まだ残りがあるのに止めた）tick の数（数え口。#356。配り切った・実行し切った tick は数えない） */
    internal val budgetCutTicks = AtomicLong()

    /** 予算で打ち切ったとき、手を付けずに次の tick へ持ち越したマシンの数の合計（数え口。#356。段ごとに数える） */
    internal val carriedMachines = AtomicLong()

    /** [tick] が、ほかの [tick] と重なったので、通知とホスト呼び出しを処理せずに返した数（数え口。#356） */
    internal val overlappedTicks = AtomicLong()

    /** [tick] で通知を配るのにかかった時間の合計（ナノ秒。数え口。#356） */
    internal val notifyNanos = AtomicLong()

    /** [tick] でホスト呼び出しを実行するのにかかった時間の合計（ナノ秒。数え口。#356） */
    internal val hostCallNanos = AtomicLong()

    /** [tick] で実行したホスト呼び出しの件数の合計（数え口。#356） */
    internal val hostCallsRun = AtomicLong()

    /** `stop()` が送った割り込みの数（数え口） */
    internal val interruptsSent = AtomicLong()

    /** 燃料切れで巻き戻し、スレッドを持たずに燃料を待った回数（数え口。#339） */
    internal val fuelUnwinds = AtomicLong()

    /**
     * 燃料切れで、スレッドを持ったまま燃料を待った回数（数え口。#339）。
     * スレッドを持ったまま譲った（[fuelYields]）後、CPU を取り直したらその tick の燃料が残っていなかった（か一時停止）ときと、
     * 燃料待ちの列に並んで起こせなかったとき（#1085）も、ここに数える（#47）
     */
    internal val fuelBlockingWaits = AtomicLong()

    /** 止まりうる関数でない関数の中の燃料切れで、前借りして先へ進めた回数（数え口。#477） */
    internal val fuelOverdrafts = AtomicLong()

    /**
     * スライスを使い切ったが、手持ちを渡した tick のうちで、CPU を待つプロセスもいないので、CPU と許可を返さずにその場で次のスライスを足した回数
     * （数え口。#47）。[fuelUnwinds]・[fuelBlockingWaits] には数えない
     */
    internal val fuelSliceRenewals = AtomicLong()

    /**
     * スライスを使い切り、マシンの燃料がまだ残っている（一時停止でない）のに CPU と許可を返した回数（数え口。#47）。
     * ほかのプロセスに譲ったときと、手持ちを渡した tick が進んだので許可を回したときの両方。
     * 巻き戻して返したものも、スレッドを持ったまま返したものも数える。巻き戻すものは、巻き戻しの費用を引いた後の燃料が正のときだけ数える。
     * 燃料が残っていない・一時停止のときは [fuelUnwinds]・[fuelBlockingWaits] に数え、ここには数えない。
     * 譲った後、CPU を取り直したら燃料が残っていなかったものは、ここと [fuelBlockingWaits] の両方に数える。
     * 譲って燃料待ちの列に並んだものが、起こす側に燃料がなくて起こせなかったときも、ここと [fuelBlockingWaits] の両方に数える（#1085）
     */
    internal val fuelYields = AtomicLong()

    /**
     * マシンの燃料から渡した手持ちのうち、使った量の合計（数え口。#740）。手持ちを渡したとき（`FuelAccount.take`）に渡した量を足し、
     * 返したとき（`FuelAccount.giveBack`）に残りを引く。前借りで残りが負なら、その分も使ったに入る。巻き戻しの費用（[fuelUnwindCost]）も含む。
     * 例外で抜けたときは書き戻さないので、そのときの手持ちは全部使ったに入る（まれなので許容する）
     */
    internal val fuelConsumed = AtomicLong()

    /**
     * 燃料切れで巻き戻したときに、マシンの燃料から引いた巻き戻し・巻き直しの費用（退避した値と、巻き直しで確かめる待ち点の分）の合計
     * （数え口。#740。[fuelConsumed] にも含む）
     */
    internal val fuelUnwindCost = AtomicLong()

    /**
     * [fuelUnwindCost] に数えない道で引いた、巻き戻し・巻き直しの費用の合計（数え口。#1279。[fuelConsumed] にも含む）: 入出力の待ちで巻き戻した分と、
     * 巻き戻しの途中か待ちを登録する前にプロセスが終わった（上限・kill。燃料切れの巻き戻しの途中も）分
     */
    internal val waitUnwindCost = AtomicLong()

    /**
     * 巻き戻すときに、マシンの燃料から引いた巻き直しの型の比べの燃料の合計（数え口。#1155。[fuelConsumed] にも含む）。燃料切れと入出力の待ちの
     * 両方の巻き戻しで数える。[fuelUnwindCost]・[waitUnwindCost] とは別に数える
     */
    internal val rewindCompareFuel = AtomicLong()

    /**
     * 入出力の待ちで条件が最初からそろっていたが、巻き戻し・巻き直しの費用を引いた後のマシンの燃料が 0 以下だったので、巻き直さずに
     * 燃料待ちの列へ並んだ回数（数え口。#1155）。燃料が正に戻ってから巻き直す（燃料切れの巻き戻しと同じ）
     */
    internal val rewindDebtParks = AtomicLong()

    /** 待ち点で GC のオブジェクトの勘定を生きている量で数え直した回数（数え口。#1002。下がらなかった・途中でやめたものも数える） */
    internal val gcRecounts = AtomicLong()

    /** 数え直しで辿った手間の合計（数え口。#1002。オブジェクト 1 つで 4、参照のスロット 1 つで 1） */
    internal val gcRecountWork = AtomicLong()

    /** 数え直しで RAM の勘定から返したバイト数の合計（数え口。#1002） */
    internal val gcRecountReleased = AtomicLong()

    /** 数え直しの費用としてマシンの燃料から引いた燃料の合計（数え口。#1002。[fuelConsumed] にも含む） */
    internal val gcRecountFuel = AtomicLong()

    /** 数え直しで、閉じていないインスタンスを辿って思いがけない例外が出た回数（数え口。#1002。0 でなければ数え直しの不具合） */
    internal val gcRecountFailures = AtomicLong()

    /** 数え直しで辿るのにかかった時間の合計（ナノ秒。数え口。#1063。数え直しが実際に走ったときだけ測る） */
    internal val gcRecountNanos = AtomicLong()

    /** 数え直し 1 回の時間の最大（ナノ秒。#1063。負荷試験が [takeGcRecountMaxNanos] で読んで 0 に戻す） */
    internal val gcRecountMaxNanos = AtomicLong()

    /** 数え直し 1 回の時間 [nanos] を数え口に足す（#1063） */
    internal fun noteGcRecountNanos(nanos: Long) {
        gcRecountNanos.addAndGet(nanos)
        if (nanos > gcRecountMaxNanos.get()) gcRecountMaxNanos.accumulateAndGet(nanos, ::maxOf)
    }

    /** [gcRecounts] の今の値（接続層の負荷試験が読む。#1063） */
    public val gcRecountCount: Long get() = gcRecounts.get()

    /** [gcRecountWork] の今の値（接続層の負荷試験が読む。#1063） */
    public val gcRecountWorkTotal: Long get() = gcRecountWork.get()

    /** [gcRecountReleased] の今の値（接続層の負荷試験が読む。#1063） */
    public val gcRecountReleasedTotal: Long get() = gcRecountReleased.get()

    /** [gcRecountFuel] の今の値（接続層の負荷試験が読む。#1063） */
    public val gcRecountFuelTotal: Long get() = gcRecountFuel.get()

    /** [gcRecountFailures] の今の値（接続層の負荷試験が読む。#1063） */
    public val gcRecountFailureCount: Long get() = gcRecountFailures.get()

    /** [gcRecountNanos] の今の値（接続層の負荷試験が読む。#1063） */
    public val gcRecountNanosTotal: Long get() = gcRecountNanos.get()

    /** 前に読んでからの、数え直し 1 回の時間の最大（ナノ秒）を読み、0 に戻す（接続層の負荷試験が測る区間の始めと終わりに読む。#1063） */
    public fun takeGcRecountMaxNanos(): Long = gcRecountMaxNanos.getAndSet(0)

    /**
     * 数え直しの途中の状態が持つヒープの、サーバー全体の上限（#1095）。既定は最大ヒープの 1/8（サーバー全体の RAM の勘定の 1/4。仮の値で、確定は #251）。
     * テストは [KernelTestHooks.gcRecountHeapLimit] で差し替える
     */
    internal val gcRecountHeap = GcRecountHeapBudget(limit = { hooks.gcRecountHeapLimit ?: heapBudgets.gcRecountBytes })

    /**
     * 使われている間のプログラムが持ち続けるヒープ（`Program.heapWeight`。インタプリタで動く関数の命令の列と、元のバイト列）の、サーバー全体の上限
     * （#1164・#1267）。init と復元は、数えるが断らない。
     * 既定は最大ヒープの 1/8（仮の値で、確定は #251）。プロセスの最初のインスタンスを作る前に数え、プロセスがマシンの表から外れるときに返す。
     * 1 台（持ち主）あたりの上限は、その 1/4（仮の値で、確定は #251）: 1 台が別々の重いプログラムでサーバー全体の枠を埋め、ほかの全台が
     * 重いプログラムを動かせなくなることを防ぐ。テストは [KernelTestHooks.retainedCodeLimit]・[KernelTestHooks.retainedCodeOwnerLimit] で差し替える
     */
    internal val retainedCode = RetainedCodeBudget(
        limit = ::retainedCodeLimit,
        ownerLimit = { hooks.retainedCodeOwnerLimit ?: (retainedCodeLimit() / 4) },
    )

    private fun retainedCodeLimit(): Long = hooks.retainedCodeLimit ?: heapBudgets.retainedCodeBytes

    /** [retainedCode] に今数えているバイト数（接続層の負荷試験が読む。#1164） */
    public val retainedCodeBytesNow: Long get() = retainedCode.bytesNow

    /** [retainedCode] の上限で、最初のインスタンスを作るのを断った回数の累計（接続層の負荷試験が読む。#1164） */
    public val retainedCodeRefusalCount: Long get() = retainedCode.refusalCount

    /** 前に読んでからの、[retainedCode] に数えたバイト数の最大を読み、今の値に戻す（接続層の負荷試験が読む。#1164） */
    public fun takeRetainedCodeMaxBytes(): Long = retainedCode.takeMaxBytes()

    /** 数え直しの区切りの数（数え口。#1095。区切らずに終わった数え直しは 1 つ） */
    internal val gcRecountSlices = AtomicLong()

    /** 数え直しを区切って、許可と CPU を返した回数（数え口。#1095。燃料切れの巻き戻し・譲り（[fuelUnwinds]・[fuelYields]）とは別に数える） */
    internal val gcRecountParks = AtomicLong()

    /** 途中の状態のヒープの上限（[gcRecountHeap]）に当たって、待ち点で数え直しをすぐには始められなかった回数（数え口。#1095。プロセスはその待ち点で、数えられるまで待つ。待ち点ごとに 1 回数え、試し直しは数えない） */
    internal val gcRecountDeferrals = AtomicLong()

    /** 数え直しの区切り 1 つの時間の最大（ナノ秒。#1095。許可を持って辿った時間。負荷試験が [takeGcRecountSliceMaxNanos] で読んで 0 に戻す） */
    internal val gcRecountSliceMaxNanos = AtomicLong()

    /** 数え直しの区切り 1 つの時間 [nanos] を数え口に足す（#1095） */
    internal fun noteGcRecountSliceNanos(nanos: Long) {
        if (nanos > gcRecountSliceMaxNanos.get()) gcRecountSliceMaxNanos.accumulateAndGet(nanos, ::maxOf)
    }

    /** [gcRecountSlices] の今の値（接続層の負荷試験が読む。#1095） */
    public val gcRecountSliceCount: Long get() = gcRecountSlices.get()

    /** [gcRecountParks] の今の値（接続層の負荷試験が読む。#1095） */
    public val gcRecountParkCount: Long get() = gcRecountParks.get()

    /** [gcRecountDeferrals] の今の値（接続層の負荷試験が読む。#1095） */
    public val gcRecountDeferralCount: Long get() = gcRecountDeferrals.get()

    /** 前に読んでからの、数え直しの区切り 1 つの時間の最大（ナノ秒）を読み、0 に戻す（接続層の負荷試験が読む。#1095） */
    public fun takeGcRecountSliceMaxNanos(): Long = gcRecountSliceMaxNanos.getAndSet(0)

    /** 前に読んでからの、途中の状態を同時に持った数え直しの数の最大を読み、今の数に戻す（接続層の負荷試験が読む。#1095） */
    public fun takeGcRecountWalksMax(): Int = gcRecountHeap.takeMaxWalks()

    /** 許可の列に並んでから受け取った回数の累計（並ばずに取れた分は数えない。接続層の負荷試験が読む。#1063） */
    public val permitQueuedGrantCount: Long get() = permits.queuedGrants

    /** 許可の列に並んで待った時間の合計（ナノ秒。接続層の負荷試験が読む。#1063） */
    public val permitWaitNanosTotal: Long get() = permits.queuedWaitNanos

    /** 前に読んでからの、許可の列で 1 回に待った時間の最大（ナノ秒）を読み、0 に戻す（接続層の負荷試験が読む。#1063） */
    public fun takePermitWaitMaxNanos(): Long = permits.takeMaxQueuedWaitNanos()

    /** 今、許可の列に並んでいる待ち手の数（中のロックを取るので、毎 tick は呼ばない。接続層の負荷試験が 10 tick ごとに読む。#1063） */
    public val permitWaitingNow: Int get() = permits.waiting

    /** サーバー全体の RAM の勘定の上限（バイト。接続層の負荷試験が、RAM を使い切る台の数を決めるのに読む。#1063） */
    public val memoryLimitBytes: Long get() = memoryAccount.limitBytes

    /** サーバー全体の RAM の勘定の、今数えている量（バイト。接続層の負荷試験が読む。#1063） */
    public val memoryUsedBytes: Long get() = memoryAccount.usedBytes

    /**
     * 負荷試験の段階の区切りで読む、燃料と許可の数え口の今の値（#740）。どれもサーバー全体の累計で、reset しない。
     * 値は1つずつ読むので、動いている間に読むと、互いに少しずれる（段階の区切りで差を取るぶんには問題にならない）
     */
    public val permitAcquisitionCount: Long get() = permitAcquisitions.get()

    /** [fuelSliceRenewals] の今の値（接続層の負荷試験が読む。#740） */
    public val fuelSliceRenewalCount: Long get() = fuelSliceRenewals.get()

    /** [fuelYields] の今の値（接続層の負荷試験が読む。#740） */
    public val fuelYieldCount: Long get() = fuelYields.get()

    /** [fuelConsumed] の今の値（接続層の負荷試験が読む。#740） */
    public val fuelConsumedTotal: Long get() = fuelConsumed.get()

    /** [fuelUnwindCost] の今の値（接続層の負荷試験が読む。#740） */
    public val fuelUnwindCostTotal: Long get() = fuelUnwindCost.get()

    /** [waitUnwindCost] の今の値（接続層の負荷試験が読む。#1279） */
    public val waitUnwindCostTotal: Long get() = waitUnwindCost.get()

    /** 実行ファイルを実際に読み込んだ回数（共有に当たった分は数えない。接続層の負荷試験が読む。#1203） */
    public val programLoadCount: Long get() = programs.loads.get()

    /** 実行ファイルの読み込みに使った、コンパイル用のスレッドの CPU 時間の合計（ナノ秒。接続層の負荷試験が読む。#1203） */
    public val programLoadCpuNanosTotal: Long get() = programs.loadCpuNanos.get()

    /** 実行ファイルの読み込みの経過時間の合計（ナノ秒。接続層の負荷試験が読む。#1203） */
    public val programLoadWallNanosTotal: Long get() = programs.loadWallNanos.get()

    /** 実行ファイルの 1 回の読み込みの CPU 時間の最大（ナノ秒。起動してからの最大。接続層の負荷試験が読む。#1203） */
    public val programLoadMaxCpuNanos: Long get() = programs.maxLoadCpuNanos.get()

    /** [fuelUnwinds] の今の値（接続層の負荷試験が読む。#821） */
    public val fuelUnwindCount: Long get() = fuelUnwinds.get()

    /** [fuelBlockingWaits] の今の値（接続層の負荷試験が読む。#821） */
    public val fuelBlockingWaitCount: Long get() = fuelBlockingWaits.get()

    /** スレッドを持つ待ちの枠を取れずにプロセスを終えた（ブロッキング型なら作るのを断った）回数の累計（接続層の負荷試験が読む。#1266） */
    public val threadHoldRefusalCount: Long get() = threadHolds.refusalCount

    /** 前に読んでからの、スレッドを持つ待ちの枠の本数の最大を読み、今の本数に戻す（数え口。#1266） */
    internal fun takeThreadHoldMax(): Int = threadHolds.takeMaxHeld()

    /** [fuelOverdrafts] の今の値（接続層の負荷試験が読む。#821） */
    public val fuelOverdraftCount: Long get() = fuelOverdrafts.get()

    /** [budgetCutTicks] の今の値（接続層の負荷試験が読む。#356） */
    public val budgetCutTickCount: Long get() = budgetCutTicks.get()

    /** [carriedMachines] の今の値（接続層の負荷試験が読む。#356） */
    public val carriedMachineCount: Long get() = carriedMachines.get()

    /** [notifyNanos] の今の値（接続層の負荷試験が読む。#356） */
    public val notifyNanosTotal: Long get() = notifyNanos.get()

    /** [hostCallNanos] の今の値（接続層の負荷試験が読む。#356） */
    public val hostCallNanosTotal: Long get() = hostCallNanos.get()

    /** [hostCallsRun] の今の値（接続層の負荷試験が読む。#356） */
    public val hostCallsRunTotal: Long get() = hostCallsRun.get()

    /**
     * インタプリタで動くコードを持つプログラムでプロセスを作った回数（#931。exec と復元。`Machine.noteProcessProgramLocked`）。
     * 理由ごと（[InterpreterReason] の順）。コンポーネントで理由が複数あれば、それぞれに数える。累計で、reset しない
     */
    private val interpretedProcesses = AtomicLongArray(InterpreterReason.entries.size)

    /** [interpretedProcesses] の、理由を問わない合計（1つのプロセスは1回） */
    private val interpretedProcessesAll = AtomicLong()

    internal fun countInterpretedProcess(use: InterpreterUse) {
        interpretedProcessesAll.incrementAndGet()
        for (r in InterpreterReason.entries) if (use.reasonBits and r.bit != 0) interpretedProcesses.incrementAndGet(r.ordinal)
    }

    /** [reason] でインタプリタに回したコードを持つプログラムで、プロセスを作った回数の累計（#931。運用者の口と負荷試験が読む。reset しない） */
    public fun interpretedProcessCount(reason: InterpreterReason): Long = interpretedProcesses.get(reason.ordinal)

    /** インタプリタで動くコードを持つプログラムで、プロセスを作った回数の累計（#931。理由を問わない） */
    public val interpretedProcessTotal: Long get() = interpretedProcessesAll.get()

    /** [mainThreadBudgetOverrideNanos] の値。負なら差し替えていない */
    @Volatile
    private var budgetOverrideNanos = -1L

    /**
     * メインスレッドの予算（[SchedulerConfig.mainThreadBudgetNanos]）の、実行中の差し替え（試験用。#356）。`null` なら設定の値を使う。
     * 接続層の負荷試験が、予算あり・予算なし（[Long.MAX_VALUE]）を同じサーバーで続けて測るために使う。本番のコードからは使わない。
     * 次の [tick] から効く（[tick] の頭で1回読む）。差し替えたら、試験の終わりに（失敗したときも）`null` に戻す
     *
     * @throws IllegalArgumentException 1 未満
     */
    public var mainThreadBudgetOverrideNanos: Long?
        get() = budgetOverrideNanos.takeIf { it >= 0 }
        set(value) {
            require(value == null || value >= 1) { "予算は 1 ナノ秒以上: $value" }
            budgetOverrideNanos = value ?: -1L
        }

    /** 今の tick に使うメインスレッドの予算（差し替えがあればそれ、なければ設定の値） */
    private fun currentBudgetNanos(): Long = budgetOverrideNanos.let { if (it >= 0) it else config.mainThreadBudgetNanos }

    init {
        dispatcher.start()
    }

    /** 今の tick の番号 */
    internal val now: Long get() = tickCounter.get()

    internal val isClosed: Boolean get() = closed

    /** 一時停止の印（カーネルロックの中から読む） */
    internal val isPaused: Boolean get() = pauseLock.withLockValue { paused }

    /** 全体の一時停止か、[machine] が止められている（`Machine.quiesce`。#81） */
    internal fun isPausedFor(machine: Machine): Boolean = machine.isQuiesced || isPaused

    /** 一時停止の数えに入っているプロセスの数（テスト用） */
    internal val activeProcesses: Int get() = pauseLock.withLockValue { activeCount }

    /** スレッドを持つ待ちの枠の、今の数（待機点型とブロッキング型の合計。#1266） */
    internal val blockingProcesses: Int get() = threadHolds.held

    /** 組 [group] の、スレッドを持つ待ちの枠の数（テスト用。#738・#1266） */
    internal fun blockingOf(group: FairShareGroup): Int = threadHolds.heldBy(group)

    /** スレッドを持つ待ちの枠を持っている組の数（テスト用。0 になった組は消える） */
    internal val blockingGroupCount: Int get() = threadHolds.groupCount

    /**
     * マシンを作る（まだ何も動かない。起動は #49）。
     *
     * @param host カーネルからの通知を受ける口
     * @param config マシンの設定
     * @param environment 時計・乱数・ディスク・保存先（#44）
     * @throws IllegalStateException [close] の後
     */
    @JvmOverloads
    public fun createMachine(
        host: MachineHost,
        config: MachineConfig,
        environment: MachineEnvironment = MachineEnvironment.DEFAULT,
    ): Machine {
        check(!closed) { "スケジューラは閉じている" }
        val machine = Machine.create(this, nextMachineId.getAndIncrement(), host, config, environment)
        machines[machine.id] = machine
        if (closed) {
            machines.remove(machine.id)
            throw IllegalStateException("スケジューラは閉じている")
        }
        return machine
    }

    /**
     * メインスレッドから毎 tick 呼ぶ。tick の番号を進めてディスパッチャーに知らせ、
     * 通知のあるマシンだけ [MachineHost] に配る。続けて、ホスト呼び出し（ワールド操作など）を待つマシンだけ、
     * その呼び出しをこのスレッドで実行する（1台あたり [MachineConfig.maxHostCallsPerTick] まで）。
     * 台数によらない（通知と呼び出しの数にだけ比例する）。期限の tick に起こすマシン（再起動の待ち。#635）は、
     * 期限が来たものだけ起こしてから通知を配る（期限が来ていなければ、列の先頭を見るだけ。予算の外）。
     *
     * 通知とホスト呼び出しには、サーバー全体の tick ごとの時間の予算（[SchedulerConfig.mainThreadBudgetNanos]。#356、ADR 0356）を置く。
     * 通知は予算の半分まで、ホスト呼び出しは tick の頭から予算いっぱいまで。予算が尽きたら、手を付けていないマシンは次の tick の先頭に、
     * 途中まで処理したマシンは次の tick の後ろに回す（巡回）。どちらの段も、毎 tick 少なくとも1台（ホスト呼び出しは1件）は進める。
     *
     * ほかの [tick] と重なったとき（ほかのスレッドから、または通知・ホスト呼び出しの中から呼んだとき）は、tick の番号を進め、
     * 期限の来たマシンを起こすところまでして、通知とホスト呼び出しは処理せずに返す（列に残り、後の tick で処理する。[overlappedTicks]）
     */
    public fun tick() {
        val now = tickCounter.incrementAndGet()
        dispatcher.signal()
        // 間引いたデバイスの失敗の要約（時が来ていなければ AtomicLong を1回読むだけ。#679）
        deviceFailureLog.tick(now)
        // 許可を持ったままワーカーに渡せなかった step を渡し直し、続いていれば要約を出す（取り残しがなければ volatile などを読むだけ。#870）
        permits.tick(now)
        val batch = ArrayList<Machine>()
        // マシンのロックの中で列のロックを取る（wakeAtTick）ので、列のロックを放してからマシンを呼ぶ
        wakeLock.withLockValue {
            while (true) {
                val head = wakeQueue.peek() ?: break
                if (head.tick > now) break
                wakeQueue.poll()
                batch += head.machine
            }
        }
        if (batch.isNotEmpty()) {
            tickVisitedMachines.addAndGet(batch.size.toLong())
            for (machine in batch) machine.wakeDeferredReboot()
            batch.clear()
        }
        // 持ち越しの列はスレッド安全でない。重なった tick は触らずに返す
        if (!carryOwner.compareAndSet(false, true)) {
            overlappedTicks.incrementAndGet()
            return
        }
        try {
            // 列から取り出すのは tick の頭の1回だけ（配る中で積み直したマシンは、次の tick に回る）
            while (true) notifyCarry.addLast(notifyQueue.poll() ?: break)
            val budget = TickBudget(options.nanoTime, currentBudgetNanos())
            var cut = false
            if (notifyCarry.isNotEmpty()) cut = deliverNotifications(budget)
            // 通知の中で出したホスト呼び出しも、この tick で実行する（取り出すのはこの1回だけ）
            while (true) hostCallCarry.addLast(hostCallQueue.poll() ?: break)
            if (hostCallCarry.isNotEmpty()) cut = runHostCalls(budget) || cut
            if (cut) budgetCutTicks.incrementAndGet()
        } finally {
            carryOwner.set(false)
        }
    }

    /**
     * 持ち越しの列の前から、通知を配る（マシンの単位。1台の途中では切らない）。台の間で、tick の頭から予算の半分を過ぎていたら止める
     * （1台目は必ず配る）。予算のために、配っていない台を残して止めたら `true`（配り切ったなら、時間が半分を超えても `false`）。配ったマシンは列から外れる（配る中で積み直したら、[notifyQueue] から次の tick へ）。
     * JVM の致命的なエラー（[Machine] の `safely` が投げ直す）で途中で抜けるときは、投げたマシンの残りを次の tick に回してから投げ直す
     * （まだ配っていないマシンは持ち越しの列に残る。`queuedForNotify` が立ったまま、列にも載っていない状態にしない。#674）
     */
    private fun deliverNotifications(budget: TickBudget): Boolean {
        val limit = budget.limitNanos / 2
        // 時計を読み始める（tick の頭）
        val start = budget.elapsed()
        var visited = 0L
        var cut = false
        try {
            while (true) {
                // 残りがあるときだけ「打ち切った」（配り切ったなら、時間が半分を超えていても数えない）
                if (visited > 0 && notifyCarry.isNotEmpty() && budget.elapsed() >= limit) {
                    cut = true
                    break
                }
                val machine = notifyCarry.removeFirstOrNull() ?: break
                visited++
                try {
                    machine.deliverNotifications()
                } catch (t: Throwable) {
                    machine.requestNotifyAfterAbort()
                    throw t
                }
            }
        } finally {
            tickVisitedMachines.addAndGet(visited)
            notifyNanos.addAndGet(budget.elapsed() - start)
        }
        if (cut) carriedMachines.addAndGet(notifyCarry.size.toLong())
        return cut
    }

    /**
     * 持ち越しの列の前から、マシンごとにホスト呼び出しを実行する。tick の頭から予算を過ぎたら止める（毎 tick 1件目は必ず実行する）。
     * 予算のために、実行していない呼び出しを残して止めたら `true`（最後の1件で予算を超えただけで、残りがなければ `false`）。
     * 手を付けていないマシンは持ち越しの列の前に残り、実行したうえでまだ残っているマシン
     * （1台の上限か予算に達した）は、この tick の終わりに列の後ろへ回す（この tick の中では2回処理しない）。
     * JVM の致命的なエラーで抜けるときも、実行していたマシンを列に戻す（`queuedForHostCalls` が立ったまま列にない状態にしない）
     */
    private fun runHostCalls(budget: TickBudget): Boolean {
        val start = budget.elapsed()
        val again = ArrayList<Machine>()
        var visited = 0L
        // 予算が尽きたとき、止めた台に実行していない呼び出しが残っている
        var leftover = false
        try {
            while (!budget.expired) {
                val machine = hostCallCarry.removeFirstOrNull() ?: break
                visited++
                // 投げたときも列に戻す（空なら、次に回ってきたときに印を下ろす）
                again += machine
                if (!machine.runHostCalls(budget)) again.removeAt(again.size - 1) else if (budget.expired) leftover = true
            }
        } finally {
            tickVisitedMachines.addAndGet(visited)
            hostCallNanos.addAndGet(budget.elapsed() - start)
            hostCallCarry.addAll(again)
        }
        if (!budget.expired) return false
        val untouched = hostCallCarry.size - again.size
        carriedMachines.addAndGet(untouched.toLong())
        return untouched > 0 || leftover
    }

    /**
     * 全マシンを一時停止する。実行中のプロセスがなくなったら返す。返した [PauseHandle] の `close()` で再開する。
     *
     * 止まるまでの上限は、実行中のプロセスが手持ちの燃料（最大でスライス `MachineConfig.fuelSlice`。#47）を使い切るまで。
     * 時間内に止まらなければ、一時停止を解いてから [TimeoutException] を投げる（燃料を計測しないプロセスが計算中なら必ずこれになる）。
     *
     * @throws IllegalStateException もう一時停止している
     */
    @Throws(TimeoutException::class, InterruptedException::class)
    public fun pauseAll(timeoutMillis: Long): PauseHandle {
        pauseLock.withLockValue {
            check(!paused) { "もう一時停止している" }
            paused = true
        }
        val handle = object : PauseHandle {
            private val done = AtomicBoolean(false)

            override fun close() {
                if (done.compareAndSet(false, true)) unpause()
            }
        }
        try {
            pauseLock.lockInterruptibly()
            try {
                var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtLeast(0))
                while (activeCount > 0) {
                    if (remaining <= 0) throw TimeoutException("${timeoutMillis} ms のうちに止まらなかった（実行中 $activeCount）")
                    remaining = pauseCondition.awaitNanos(remaining)
                }
            } finally {
                pauseLock.unlock()
            }
        } catch (t: Throwable) {
            handle.close()
            throw t
        }
        return handle
    }

    private fun unpause() {
        pauseLock.withLockValue { paused = false }
        dispatcher.signal()
    }

    /**
     * 全マシンの `stop()` を呼び、新しいマシンを断り、ディスパッチャーとワーカーを閉じる。待たずに返す。
     * 実行ファイルの読み込み（コンパイル）を待っている起動・プロセスも、読み込みの終わりを待たずに戻る（#344）
     */
    override fun close() {
        if (closed) return
        closed = true
        machines.values.forEach { it.stop() }
        wakeLock.withLockValue { wakeQueue.clear() }
        dispatcher.close()
        // 最後の要約の後に数えた、デバイスのメソッドの失敗の繰り返しを出す（#679）
        deviceFailureLog.flushPending()
        timerService.close()
        workers.shutdown()
        bootExecutor.shutdown()
        // 読み込みを待つ起動・プロセスを戻すため、捨てる読み込みの future も失敗させる（#344）
        programs.close()
        compilerExecutor.shutdownNow()
    }

    /**
     * プロセスのスレッド・ワーカー・ディスパッチャーがすべて終わるまで待つ。終わったら `true`。
     *
     * @throws IllegalStateException カーネルのスレッドから呼んだ（自分を待ってデッドロックするため）
     */
    @Throws(InterruptedException::class)
    public fun awaitTermination(timeoutMillis: Long): Boolean {
        check(!KernelThread.isCurrent()) { "カーネルのスレッドからは呼べない" }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtLeast(0))
        fun remainingMillis(): Long = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(0)
        // ConcurrentHashMap の values.toList() は、size を読んだ後に要素が減ると NoSuchElementException になる。toArray で写す
        for (machine in ArrayList(machines.values)) {
            if (!machine.awaitTermination(remainingMillis())) return false
        }
        for (t in ArrayList(dedicatedThreads)) {
            t.join(remainingMillis().coerceAtLeast(1))
            if (t.isAlive) return false
        }
        if (!closed) return false
        dispatcher.thread.join(remainingMillis().coerceAtLeast(1))
        if (dispatcher.thread.isAlive) return false
        if (!timerService.awaitTermination(remainingMillis())) return false
        if (!bootExecutor.awaitTermination(remainingMillis(), TimeUnit.MILLISECONDS)) return false
        return workers.awaitTermination(remainingMillis())
    }

    // ---- カーネルの内部 ----

    internal fun removeMachine(machine: Machine) {
        machines.remove(machine.id)
    }

    internal fun enqueueNotify(machine: Machine) {
        notifyQueue.add(machine)
    }

    internal fun enqueueHostCalls(machine: Machine) {
        hostCallQueue.add(machine)
    }

    /**
     * [machine] を tick [tick] に起こす（`Machine.wakeDeferredReboot` を、その tick の `tick()` の中、通知を配る前に呼ぶ。#635）。
     * どのスレッドから呼んでもよい（カーネルロックの中からも。この列のロックは末端）。取り消す口はない:
     * 起こされた側が、まだ待っているかを自分で確かめる
     */
    internal fun wakeAtTick(machine: Machine, tick: Long) {
        if (closed) return
        wakeLock.withLockValue { wakeQueue.add(TickWake(tick, wakeSeq++, machine)) }
    }

    /** 期限の tick に起こす列に入れたマシンの数（テスト用） */
    internal val pendingTickWakes: Int get() = wakeLock.withLockValue { wakeQueue.size }

    private class TickWake(val tick: Long, val seq: Long, val machine: Machine)

    /** 一時停止でなければ、[rt] を実行中に数えて `true`。カーネルロックの中から呼ぶ（このロックは末端） */
    internal fun tryActivate(rt: ProcessRuntime): Boolean = pauseLock.withLockValue {
        // 全体の一時停止と、マシン1台だけを止める印（Machine.quiesce。#81）
        if (paused || rt.machine.isQuiesced) return@withLockValue false
        if (!rt.active) {
            rt.active = true
            activeCount++
        }
        true
    }

    /** [rt] を実行中の数えから外す */
    internal fun deactivate(rt: ProcessRuntime) {
        if (!rt.active) return
        pauseLock.withLockValue {
            if (!rt.active) return@withLockValue
            rt.active = false
            activeCount--
            if (activeCount == 0) pauseCondition.signalAll()
        }
    }
}

/** テスト用の内部の設定 */
internal class SchedulerInternals(
    /** ワーカーのプールの代わりに使う Executor（テストで1本だけのワーカーにする） */
    val executor: ExecutorService? = null,
    /** 仕事のないワーカーが終わるまでの時間（仮に 30 秒） */
    val workerIdleMillis: Long = 30_000,
    /** 実行ファイル（`Machine.exec`）を読み込むランタイム（テストではダミーにする） */
    val runtime: WasmRuntime = EndiveRuntime(),
    /**
     * `Machine.exec` で読み込むときに燃料の計測コードを挿入する（#38）。ダミーのランタイムで、本物の WASM でないバイト列を使うテストでは `false`。
     * `false` の p1 は待機点型にならず `ProcessKind.BLOCKING` で動く（テスト専用。本番はいつも `true`。#1182）
     */
    val meterExecutables: Boolean = true,
    /**
     * `Machine.exec` で読み込むときに待機点への変換をかける（#329）。テストで、同じプログラムをブロッキングで動かして比べるときは `false`
     * （`ProcessKind.BLOCKING` になる道はこれと [meterExecutables] と直接の読み込みだけ。本番はいつも `true`。#1182）
     */
    val asyncifyExecutables: Boolean = true,
    /** `Machine.exec` で読み込む WASM の構造と時間の上限（#40）。`null` なら確かめない（本物の WASM でないバイト列を使うテスト） */
    val moduleLimits: ModuleLimits? = ModuleLimits.DEFAULT,
    /** タイマーの期限を待つ口（テストでは時計を手で進めるもの）。`null` なら [ExecutorTimerService] */
    val timers: TimerService? = null,
    /** モジュールの置き場（#82。テストのメモリ上のもの）。`null` なら [SchedulerConfig.moduleStore] */
    val moduleStore: ModuleStore? = null,
    /**
     * ゲストの再起動で起動し直すまでの待ちの、テストの差し替え（#635。短い値や [RebootBackoff.NONE] にする）。
     * `null` なら [SchedulerConfig.rebootBackoff]（コンフィグの値。#719）
     */
    val rebootBackoff: RebootBackoff? = null,
    /** tick ごとの予算（#356）と、復元の読み込みが混んでいる間の経過（#363）を測る時計（ナノ秒。テストで手で進めるものにする） */
    val nanoTime: () -> Long = System::nanoTime,
    /**
     * 実行ファイルの読み込み方の差し替え（#991。テストで、読み込んだ [Program] をスケジューラをまたいで使い回す）。
     * `null` なら [Program.loadExecutable]（本番はいつも `null`）
     */
    val programLoader: ProgramLoader? = null,
    /** 実行ファイルの読み込みの失敗を覚えておく時間（ナノ秒。[ProgramCache.failureTtlNanos]。テストで短くする） */
    val programFailureTtlNanos: Long = ProgramCache.DEFAULT_FAILURE_TTL_NANOS,
)

/**
 * 実行ファイルの読み込み方（#991。[SchedulerInternals.programLoader]）。引数は [Program.loadExecutable] と同じで、
 * 例外も包まずにそのまま投げる（[ProgramCache] と `Machine.loadedProgram` が型で見分けるため）
 */
internal fun interface ProgramLoader {
    @Throws(WasmLoadException::class, WasmTrapException::class)
    fun load(
        runtime: WasmRuntime,
        bytes: ByteArray,
        limits: ModuleLimits?,
        metered: Boolean,
        waitImports: Set<String>,
        host: ComponentHost,
    ): Program
}

/**
 * 1回の `tick()` の中の、メインスレッドの時間の予算（#356）。[limitNanos] は tick の頭からの上限。
 * 時計は最初に要るときに読み始める（通知もホスト呼び出しもない tick では読まない）。メインスレッドだけで使う
 */
internal class TickBudget(private val clock: () -> Long, val limitNanos: Long) {
    private var start = 0L
    private var started = false

    /** 予算を使い切った（[check] が見た）。いったん立ったら下ろさない */
    var expired: Boolean = false
        private set

    /** tick の頭（最初に読んだとき）からの経過時間 */
    fun elapsed(): Long {
        val t = clock()
        if (!started) {
            started = true
            start = t
        }
        return t - start
    }

    /** 1件を処理した後に呼ぶ。予算を使い切ったら `true`（以後 [expired]） */
    fun check(): Boolean {
        if (!expired && elapsed() >= limitNanos) expired = true
        return expired
    }
}

/** 一時停止の解除。`close()` で再開する（2回呼んでもよい）。 */
@ApiStatus.Internal
public fun interface PauseHandle : AutoCloseable {
    /** 一時停止を解く */
    override fun close()
}

/**
 * [MachineScheduler] の設定。[builder] で作る。値はどれも仮の値（確定は #251）。
 *
 * ```java
 * SchedulerConfig config = SchedulerConfig.builder().maxConcurrentMachines(2).build();
 * ```
 */
@ApiStatus.Internal
public class SchedulerConfig private constructor(builder: Builder) {
    /** 同時に WASM を実行するマシンの数の上限（仮: CPU のスレッド数の半分。最低 1） */
    public val maxConcurrentMachines: Int = builder.maxConcurrentMachines

    /**
     * ワーカー以外のカーネルのスレッド（起動の手順・実行ファイルのコンパイル・ディスパッチャー・ブロッキング型の専用スレッド）のスタックの大きさ
     * （仮: 16 MiB）。予約するだけで、使った分しかメモリを取らない。コンパイルは足りないとインタプリタに落ちるので、ワーカーと一緒には下げない
     */
    public val threadStackBytes: Long = builder.threadStackBytes

    /**
     * 待機点型のプロセスの step を動かすワーカーのスタックの大きさ（#1266。仮の値で、確定は #1309）。設定しなければ、[threadStackBytes] と
     * [DEFAULT_WORKER_STACK_BYTES] の小さい方。深い再帰の底で待つスレッドは使ったスタックを持ち続け、GC もそれを辿るので、必要量に合わせて小さくする。
     * 必要量の測定は `docs/design/resources.md` の「ワーカーのスタック」
     */
    public val workerStackBytes: Long = builder.workerStackBytes ?: minOf(threadStackBytes, DEFAULT_WORKER_STACK_BYTES)

    /**
     * サーバー全体の、スレッドを持つ待ちの枠（#1266、ADR 1182 の追記。仮: 256。確定は #251）。数えるものは
     * [MachineConfig.maxBlockingProcesses] と同じ。1 台・持ち主・全体の順に見る。全体が埋まっていても、持ち主ごとに
     * [guaranteedBlockingProcessesPerGroup] 本までは断らないので、合計はこれを超えることがある。コンフィグでは `scheduler.maxBusyThreads`
     */
    public val maxBlockingProcesses: Int = builder.maxBlockingProcesses

    /**
     * 1つの公平の組（持ち主。#738、ADR 0738）が同時に持てる、[maxConcurrentMachines] の許可の数（0 は上限なし。仮: 0）。
     * 組の間の公平は巡回で取るので、既定では上限を置かない（持ち主が1人のシングルプレイ・持ち主なしだけのワールドで、許可が空いたまま
     * 遅くならないように）
     */
    public val maxConcurrentMachinesPerGroup: Int = builder.maxConcurrentMachinesPerGroup

    /**
     * 1つの公平の組（持ち主）の、スレッドを持つ待ちの枠（0 は上限なし。仮: 64。#738・#1266）。
     * スレッドを長く持ち続けるものは巡回では公平にならないので、上限で分ける。コンフィグでは `scheduler.maxBusyThreadsPerOwner`
     */
    public val maxBlockingProcessesPerGroup: Int = builder.maxBlockingProcessesPerGroup

    /**
     * 全体の枠（[maxBlockingProcesses]）が埋まっていても断らない、1つの公平の組（持ち主）の本数（仮: 16。#1266）。
     * 少ない人数が全体を埋めても、ほかの人の計算が終わらされないようにする。1 台と持ち主の上限は、この中でも効く。
     * [maxBlockingProcesses] より大きければ、そこまで。コンフィグでは `scheduler.guaranteedBusyThreadsPerOwner`
     */
    public val guaranteedBlockingProcessesPerGroup: Int = builder.guaranteedBlockingProcessesPerGroup

    /**
     * 1つの公平の組（持ち主）の、読み込み中・待ち行列にある実行ファイルの読み込みの数の上限（0 は上限なし。仮: 64。#738）。
     * 超えたゲストの `exec` は `AGAIN`。init と復元の読み込みは、この上限では断らない（起動の失敗・冷えた起動にしない）
     */
    public val maxPendingLoadsPerGroup: Int = builder.maxPendingLoadsPerGroup

    /**
     * 公平の組（持ち主）を見分ける接続層か（#1267。コンフィグの項目ではない）。`false`（1.20.1。#897）なら全台が 1 つの組になるので、
     * コンフィグの項目のない組ごとの上限（読み込みを待つバイト数）を掛けない
     */
    public val ownerGroups: Boolean = builder.ownerGroups

    /**
     * 実行ファイルの読み込み（燃料の計測コードの挿入・パース・コンパイル）を行うスレッドの数（仮: 1。#37）。
     * 優先度を下げたスレッドで、仕事がなければ終わる
     */
    public val compilerThreads: Int = builder.compilerThreads

    /**
     * 読み込んだ実行ファイルのうち、どのマシンも使っていなくても残しておく数（仮: 32。#37）。
     * 使っているものは数によらず共有する。1 つで Metaspace を約 1.3 MB（lua.wasm）使う
     */
    public val programCacheEntries: Int = builder.programCacheEntries

    /**
     * [programCacheEntries] で残すものの、重さ（`Program.cacheWeight`）の合計の上限（仮: 32 MiB。#37）。
     * core モジュールの重さは読み込む前の WASM のバイト数。コンポーネントは、燃料の計測コードを挿入した後の中の core モジュールの
     * バイト数の合計 ＋ モジュール数 × 64 KiB ＋ 計画の項目数 × 256 の見積もり（#687）。どちらも、インタプリタで動く関数が持ち続ける
     * 命令の列の見積もり（`WasmModule.retainedCodeBytes`。#1129）を足す
     */
    public val programCacheBytes: Long = builder.programCacheBytes

    /**
     * サーバー全体の RAM の上限（バイト。#362）。全マシンの RAM の使用量（線形メモリ・テーブル・`/tmp` の中身）の合計の上限。
     * 超える `memory.grow` は -1、`/tmp` への書き込みは `ENOSPC`、最初のメモリを確保できないプロセスは作れない。
     * 仮: JVM のヒープの最大値（`Runtime.maxMemory()`）の半分（確定は #251）
     */
    public val totalMemoryBytes: Long = builder.totalMemoryBytes ?: defaultTotalMemoryBytes()

    /**
     * 待機点保存が指すモジュールの置き場（#82。ワールドごと。接続層が `FileModuleStore` を渡す）。
     * 既定は [ModuleStore.NONE]（置き場なし。プロセスは保存できない）
     */
    public val moduleStore: ModuleStore = builder.moduleStore

    /** ホストのディスクの空きの番人（#1285。ワールドごと。接続層が渡す）。足りない間は、ゲストのディスクの伸びを断る。既定は、空きを見ない */
    public val diskSpace: DiskSpaceGuard = builder.diskSpace

    /**
     * メインスレッドで行うカーネルの処理（通知の配布とホスト呼び出し）の、サーバー全体の tick ごとの時間の予算（ナノ秒。#356、ADR 0356）。
     * 通知は半分まで、ホスト呼び出しは通知の残りを含めて全部まで使う。超えた分は次の tick 以降に持ち越す（捨てない・断らない）。
     * 1件で超えることはある（呼び出しは途中で止められない）が、毎 tick 少なくとも1件は進める。
     * 仮: 5 ms（1 tick の 1 割。確定は #251）
     */
    public val mainThreadBudgetNanos: Long = builder.mainThreadBudgetNanos

    /**
     * サーバー全体（この JVM の中）で開いたままにできるホストのファイルの数（#52、#719。仮: 2,048）。
     * 1 台の数は [MachineConfig.hostFilesPerMachine]
     */
    public val hostFilesTotal: Int = builder.hostFilesTotal

    /** ゲストの再起動で起動し直すまでの待ち（#635、ADR 0635。#719 でコンフィグにした。仮: [RebootBackoff.DEFAULT]） */
    internal val rebootBackoff: RebootBackoff = builder.rebootBackoff

    /** [SchedulerConfig] を組み立てる。 */
    public class Builder internal constructor() {
        internal var maxConcurrentMachines: Int = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)
        internal var threadStackBytes: Long = 16L * 1024 * 1024
        internal var workerStackBytes: Long? = null
        internal var maxBlockingProcesses: Int = 256
        internal var maxConcurrentMachinesPerGroup: Int = 0
        internal var maxBlockingProcessesPerGroup: Int = 64
        internal var guaranteedBlockingProcessesPerGroup: Int = 16
        internal var maxPendingLoadsPerGroup: Int = 64
        internal var ownerGroups: Boolean = true
        internal var compilerThreads: Int = 1
        internal var programCacheEntries: Int = 32
        internal var programCacheBytes: Long = 32L * 1024 * 1024
        internal var totalMemoryBytes: Long? = null
        internal var moduleStore: ModuleStore = ModuleStore.NONE
        internal var diskSpace: DiskSpaceGuard = DiskSpaceGuard.UNLIMITED
        internal var mainThreadBudgetNanos: Long = DEFAULT_MAIN_THREAD_BUDGET_NANOS
        internal var hostFilesTotal: Int = DEFAULT_HOST_FILES_TOTAL
        internal var rebootBackoff: RebootBackoff = RebootBackoff.DEFAULT

        /** 同時に WASM を実行するマシンの数の上限（1 以上） */
        public fun maxConcurrentMachines(value: Int): Builder = apply {
            require(value >= 1) { "maxConcurrentMachines は 1 以上" }
            maxConcurrentMachines = value
        }

        /** ワーカー以外のスレッドのスタックの大きさ（バイト。1 以上） */
        public fun threadStackBytes(value: Long): Builder = apply {
            require(value >= 1) { "threadStackBytes は 1 以上" }
            threadStackBytes = value
        }

        /** ワーカーのスタックの大きさ（バイト。1 以上。#1266） */
        public fun workerStackBytes(value: Long): Builder = apply {
            require(value >= 1) { "workerStackBytes は 1 以上" }
            workerStackBytes = value
        }

        /** サーバー全体の、スレッドを持つ待ちの枠（0 以上。#1266） */
        public fun maxBlockingProcesses(value: Int): Builder = apply {
            require(value >= 0) { "maxBlockingProcesses は 0 以上" }
            maxBlockingProcesses = value
        }

        /** 1つの公平の組が同時に持てる許可の数（0 以上。0 は上限なし。#738） */
        public fun maxConcurrentMachinesPerGroup(value: Int): Builder = apply {
            require(value >= 0) { "maxConcurrentMachinesPerGroup は 0 以上" }
            maxConcurrentMachinesPerGroup = value
        }

        /** 1つの公平の組の、スレッドを持つ待ちの枠（0 以上。0 は上限なし。#738・#1266） */
        public fun maxBlockingProcessesPerGroup(value: Int): Builder = apply {
            require(value >= 0) { "maxBlockingProcessesPerGroup は 0 以上" }
            maxBlockingProcessesPerGroup = value
        }

        /** 全体の枠が埋まっていても断らない、1つの公平の組の本数（0 以上。#1266） */
        public fun guaranteedBlockingProcessesPerGroup(value: Int): Builder = apply {
            require(value >= 0) { "guaranteedBlockingProcessesPerGroup は 0 以上" }
            guaranteedBlockingProcessesPerGroup = value
        }

        /** 1つの公平の組の、読み込み中・待ち行列にある読み込みの数の上限（0 以上。0 は上限なし。#738） */
        public fun maxPendingLoadsPerGroup(value: Int): Builder = apply {
            require(value >= 0) { "maxPendingLoadsPerGroup は 0 以上" }
            maxPendingLoadsPerGroup = value
        }

        /** 公平の組（持ち主）を見分ける接続層か（#1267） */
        public fun ownerGroups(value: Boolean): Builder = apply {
            ownerGroups = value
        }

        /** 実行ファイルを読み込むスレッドの数（1 以上） */
        public fun compilerThreads(value: Int): Builder = apply {
            require(value >= 1) { "compilerThreads は 1 以上" }
            compilerThreads = value
        }

        /** 使われていなくても残す、読み込んだ実行ファイルの数（1 以上） */
        public fun programCacheEntries(value: Int): Builder = apply {
            require(value >= 1) { "programCacheEntries は 1 以上" }
            programCacheEntries = value
        }

        /**
         * 使われていなくても残す、読み込んだ実行ファイルの重さの合計（1 以上）。core モジュールは読み込む前のバイト数、
         * コンポーネントは中の core モジュールの大きさと数、計画の大きさからの見積もり。どちらも、インタプリタで動く関数が持ち続ける
         * 命令の列の見積もりを足す（`Program.cacheWeight`。#1129）
         */
        public fun programCacheBytes(value: Long): Builder = apply {
            require(value >= 1) { "programCacheBytes は 1 以上" }
            programCacheBytes = value
        }

        /** サーバー全体の RAM の上限（バイト。0 以上）。設定しなければ JVM のヒープの最大値の半分 */
        public fun totalMemoryBytes(value: Long): Builder = apply {
            require(value >= 0) { "totalMemoryBytes は 0 以上" }
            totalMemoryBytes = value
        }

        /** 待機点保存が指すモジュールの置き場（#82） */
        public fun moduleStore(value: ModuleStore): Builder = apply { moduleStore = value }

        /** ホストのディスクの空きの番人（#1285） */
        public fun diskSpace(value: DiskSpaceGuard): Builder = apply { diskSpace = value }

        /** メインスレッドの tick ごとの時間の予算（ナノ秒。1 以上。`Long.MAX_VALUE` で実質なし。#356） */
        public fun mainThreadBudgetNanos(value: Long): Builder = apply {
            require(value >= 1) { "mainThreadBudgetNanos は 1 以上" }
            mainThreadBudgetNanos = value
        }

        /** サーバー全体で開いたままにできるホストのファイルの数（1 以上。#719） */
        public fun hostFilesTotal(value: Int): Builder = apply {
            require(value >= 1) { "hostFilesTotal は 1 以上" }
            hostFilesTotal = value
        }

        /** ゲストの再起動で起動し直すまでの待ち（#635、#719） */
        internal fun rebootBackoff(value: RebootBackoff): Builder = apply { rebootBackoff = value }

        /** 設定を作る。 */
        public fun build(): SchedulerConfig = SchedulerConfig(this)
    }

    public companion object {
        /** [hostFilesTotal] の既定（仮: 2,048。#52） */
        public const val DEFAULT_HOST_FILES_TOTAL: Int = MachineLimits.HOST_FILES_TOTAL

        /** [workerStackBytes] の既定（仮: 5 MiB。#1266。確定は #1309） */
        public const val DEFAULT_WORKER_STACK_BYTES: Long = 5L * 1024 * 1024

        /** [mainThreadBudgetNanos] の既定（仮: 5 ms。#356） */
        public const val DEFAULT_MAIN_THREAD_BUDGET_NANOS: Long = 5_000_000

        /** [totalMemoryBytes] の既定: JVM のヒープの最大値の半分（仮。#251） */
        private fun defaultTotalMemoryBytes(): Long = HeapBudgets.defaultGuestRamBytes(Runtime.getRuntime().maxMemory())

        /** 既定の設定 */
        @JvmField
        public val DEFAULT: SchedulerConfig = Builder().build()

        /** 設定を組み立て始める。 */
        @JvmStatic
        public fun builder(): Builder = Builder()
    }
}

private inline fun <T> ReentrantLock.withLockValue(block: () -> T): T {
    lock()
    try {
        return block()
    } finally {
        unlock()
    }
}
