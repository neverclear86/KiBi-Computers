package pro.ikili.kibicomputers.core.kernel

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.core.device.AttachedDevice
import pro.ikili.kibicomputers.core.device.DeviceBus
import pro.ikili.kibicomputers.core.device.DeviceDispatcher
import pro.ikili.kibicomputers.core.device.DeviceLimits
import pro.ikili.kibicomputers.core.device.PendingDeviceCall
import pro.ikili.kibicomputers.core.kernel.boot.BootCancelledException
import pro.ikili.kibicomputers.core.kernel.boot.BootSequence
import pro.ikili.kibicomputers.core.kernel.boot.BootVolume
import pro.ikili.kibicomputers.core.kernel.boot.BootVolumeOpener
import pro.ikili.kibicomputers.core.kernel.boot.MachineRestore
import pro.ikili.kibicomputers.core.kernel.boot.PreparedRestore
import pro.ikili.kibicomputers.core.kernel.wait.ProcessWaiter
import pro.ikili.kibicomputers.core.kernel.wait.WaitSet
import pro.ikili.kibicomputers.core.persist.ColdBootCause
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.RestoreRequest
import pro.ikili.kibicomputers.core.kernel.event.EventFilter
import pro.ikili.kibicomputers.core.kernel.event.EventLimits
import pro.ikili.kibicomputers.core.kernel.event.EventQueue
import pro.ikili.kibicomputers.core.kernel.event.EventValue
import pro.ikili.kibicomputers.core.kernel.event.KernelEvent
import pro.ikili.kibicomputers.core.kernel.event.RestoreEvents
import pro.ikili.kibicomputers.core.kernel.fd.FdPlacement
import pro.ikili.kibicomputers.core.kernel.fd.FdTable
import pro.ikili.kibicomputers.core.kernel.fd.HandlePlacement
import pro.ikili.kibicomputers.core.kernel.fd.openLocked
import pro.ikili.kibicomputers.core.kernel.fd.STDERR
import pro.ikili.kibicomputers.core.kernel.fd.STDIN
import pro.ikili.kibicomputers.core.kernel.fd.STDOUT
import pro.ikili.kibicomputers.core.kernel.fd.StdioSource
import pro.ikili.kibicomputers.core.kernel.fd.StdioSpec
import pro.ikili.kibicomputers.core.kernel.obj.HandleEntry
import pro.ikili.kibicomputers.core.kernel.obj.HandleRights
import pro.ikili.kibicomputers.core.kernel.obj.ObjectQuota
import pro.ikili.kibicomputers.core.kernel.process.DEFAULT_HANDLE_LIMIT
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.KillResult
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.PendingExec
import pro.ikili.kibicomputers.core.kernel.process.HostResourceTable
import pro.ikili.kibicomputers.core.kernel.process.Process
import pro.ikili.kibicomputers.core.kernel.process.ProcessArgs
import pro.ikili.kibicomputers.core.kernel.process.ProcessDriver
import pro.ikili.kibicomputers.core.kernel.process.ProcessDriverFactory
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.waitsForGcRecountHeap
import pro.ikili.kibicomputers.core.kernel.process.ProcessLifecycle
import pro.ikili.kibicomputers.core.kernel.process.ProcessHandle
import pro.ikili.kibicomputers.core.kernel.process.ProcessObject
import pro.ikili.kibicomputers.core.kernel.process.ProcessRunner
import pro.ikili.kibicomputers.core.kernel.process.ProcessRuntime
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.ProgramLoadBusyException
import pro.ikili.kibicomputers.core.kernel.process.Shebang
import pro.ikili.kibicomputers.core.kernel.process.SpawnGroup
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.sched.FairShareGroup
import pro.ikili.kibicomputers.core.kernel.sched.ThreadHoldQuota
import pro.ikili.kibicomputers.core.kernel.sched.KernelThread
import pro.ikili.kibicomputers.core.kernel.sched.MachineCpu
import pro.ikili.kibicomputers.core.kernel.time.ClockSnapshot
import pro.ikili.kibicomputers.core.kernel.time.MachineTimers
import pro.ikili.kibicomputers.core.kernel.time.TimeJump
import pro.ikili.kibicomputers.core.kernel.time.Timer
import pro.ikili.kibicomputers.core.kernel.time.TimerLimits
import pro.ikili.kibicomputers.core.kernel.time.TimerService
import pro.ikili.kibicomputers.core.kernel.time.saturatingSub
import pro.ikili.kibicomputers.core.kernel.tty.Tty
import pro.ikili.kibicomputers.core.kernel.tty.TtyLimits
import pro.ikili.kibicomputers.core.kernel.tty.TtySignal
import pro.ikili.kibicomputers.core.kernel.tty.TtySize
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.DevFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.DeviceDirectory
import pro.ikili.kibicomputers.core.kernel.vfs.DiskFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.FileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.FileType
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.kernel.vfs.HostFileBudget
import pro.ikili.kibicomputers.core.kernel.vfs.HostIoPayer
import pro.ikili.kibicomputers.core.kernel.vfs.MountEntry
import pro.ikili.kibicomputers.core.kernel.vfs.OpenFile
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TmpFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.Vfs
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.kernel.vfs.addPath
import pro.ikili.kibicomputers.core.kernel.vfs.fsError
import pro.ikili.kibicomputers.core.kernel.wait.WaitCondition
import pro.ikili.kibicomputers.core.kernel.wait.WaitKey
import pro.ikili.kibicomputers.core.kernel.wait.WaitRegistry
import pro.ikili.kibicomputers.core.kernel.wait.WakeSink
import pro.ikili.kibicomputers.core.log.GuestLogLimiter
import pro.ikili.kibicomputers.core.machine.isFatal
import pro.ikili.kibicomputers.core.kernel.process.BaseRef
import pro.ikili.kibicomputers.core.kernel.process.MemoryBase
import pro.ikili.kibicomputers.core.persist.CaptureAttempt
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.DeltaBase
import pro.ikili.kibicomputers.core.persist.FullSaveRule
import pro.ikili.kibicomputers.core.runtime.HostFuel
import pro.ikili.kibicomputers.core.runtime.HostWork
import pro.ikili.kibicomputers.core.runtime.InterpreterReason
import pro.ikili.kibicomputers.core.runtime.StateCaptureMode
import pro.ikili.kibicomputers.core.persist.ColdBootReason
import pro.ikili.kibicomputers.core.persist.KernelStateCopy
import pro.ikili.kibicomputers.core.persist.ModuleStore
import pro.ikili.kibicomputers.core.persist.SaveRefusal
import pro.ikili.kibicomputers.core.kernel.process.SnapshotCapableDriver
import pro.ikili.kibicomputers.core.persist.MachineSnapshotSource
import pro.ikili.kibicomputers.core.persist.map
import pro.ikili.kibicomputers.core.persist.QuiesceHandle
import pro.ikili.kibicomputers.core.persist.SaveReadiness
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.WasmMemory
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmTrapKind
import pro.ikili.kibicomputers.core.runtime.component.WasmBinaryHeader
import pro.ikili.kibicomputers.core.runtime.validation.ModuleLimits
import pro.ikili.kibicomputers.core.runtime.validation.UserReasons
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/** [Machine.holdBootForTest] の待ちの保険の上限（外し忘れても、起動用のスレッドを止めたままにしない。#1101） */
private const val BOOT_HOLD_LIMIT_MILLIS: Long = 30_000L

/** マシンの状態 */
@ApiStatus.Internal
public enum class MachineState {
    /** 動いているプロセスがない */
    STOPPED,

    /** 動いている */
    RUNNING,

    /** 止めている途中（`stop()` の後、プロセスが終わるまで） */
    STOPPING,

    /** カーネルの不整合で止まった */
    CRASHED,
}

/**
 * マシンの設定。[builder] で作る。値はどれも仮の値（確定は #47・#251）。
 */
@ApiStatus.Internal
public class MachineConfig private constructor(builder: Builder) {
    /** 1 tick に配る燃料（仮: 1 tick 約 2 ms 相当）。1回に渡すのは、そのうち [fuelSlice] まで */
    public val fuelPerTick: Long = builder.fuelPerTick

    /**
     * 1回に渡す燃料（スライス。#47、ADR 0047）。使い切ったら、CPU を待つプロセスがいれば譲り、いなければその場で次を足して続ける。
     * 既定は [defaultFuelSlice]。保存しない（[fuelPerTick] から毎回決める）
     */
    internal val fuelSlice: Long = minOf(builder.fuelSlice ?: defaultFuelSlice(builder.fuelPerTick), builder.fuelPerTick)

    /** プロセスの数の上限（終わっていないプロセスと、親が刈り取っていないゾンビの合計。仮: 64。#46） */
    public val maxProcesses: Int = builder.maxProcesses

    /**
     * 1 台の、スレッドを持つ待ちの枠（#1266、ADR 1182 の追記。仮: 8。確定は #251）。巻き戻せないところ（葉の関数の長い計算、段2、
     * 作っている途中など）で待つ待機点型のプロセスと、テスト専用のブロッキング型（#1182）を、合わせて数える。
     * 枠を取れない待機点型のプロセスは終わる（`too many busy threads (machine limit 8)`）。ブロッキング型は作るときに断る。
     * 入力やイベントをスレッドなしで待つものは数えない。コンフィグでは `machine.maxBusyThreads`
     */
    public val maxBlockingProcesses: Int = builder.maxBlockingProcesses

    /**
     * 1 tick にメインスレッドで実行するホスト呼び出し（ワールド操作など）の数の上限（仮: 64）。残りは次の tick へ。
     * サーバー全体の時間の予算（[SchedulerConfig.mainThreadBudgetNanos]。#356）は、これに重ねてかかる
     */
    public val maxHostCallsPerTick: Int = builder.maxHostCallsPerTick

    /**
     * コンピューター全体の RAM（バイト。#39）。全プロセスの線形メモリ（初期データと初めて書き込んだ 4 KiB の区画の数。#407・#1265）などの合計の上限で、
     * 64 KiB（1 ページ）単位に切り捨てて使う。
     * 仮: 32 MiB（RAM のアイテムで変わる。#123。wasi-libc の既定のスタックが 16 MiB なので、それより大きくしている）
     */
    public val memoryBytes: Long = builder.memoryBytes

    /**
     * 1 プロセスの線形メモリ（初期データと書き込んだ区画。#407・#1265）の合計の上限（バイト。#39）。64 KiB 単位に切り捨てて使う。
     * 仮: [memoryBytes] と同じ（1つのプロセスが RAM をすべて使ってよい）
     */
    public val maxProcessMemoryBytes: Long = builder.maxProcessMemoryBytes ?: builder.memoryBytes

    /**
     * つなげるデバイスの数の上限（#66、ADR 0066）。`DeviceBus` につないだもの全部を1つずつ数える（ケースのスピーカーも含む）。
     * 上限に達したら `DeviceBus.attach` は断る（`false`）。保存しない（CPU から毎回決める）。仮: 16（確定は #122・#251）
     */
    public val maxDevices: Int = builder.maxDevices

    /**
     * 1 台のイベントキューの数の上限（#63、#719。仮: [EventLimits.MAX_QUEUES]）。
     * 復号の上限（[EventLimits.MAX_QUEUES_CEILING]）を超えない。保存しない（電源を入れたとき・戻したときの設定で決まる）
     */
    public val maxEventQueues: Int = builder.maxEventQueues

    /** 1 台で溜めるイベントの見積もりの合計の上限（バイト。#63、#719。仮: [EventLimits.MAX_PENDING_BYTES]） */
    public val maxPendingEventBytes: Int = builder.maxPendingEventBytes

    /** 1 台で同時に動かせる（期限を待っている）タイマーの数の上限（#64、#719。仮: [TimerLimits.MAX_ARMED_TIMERS]） */
    public val maxArmedTimers: Int = builder.maxArmedTimers

    /**
     * 1 台が開いたままにできるホストのファイルの数（#52、#719。仮: [MachineLimits.HOST_FILES_PER_MACHINE]）。
     * サーバー全体の数は [SchedulerConfig.hostFilesTotal]
     */
    public val hostFilesPerMachine: Int = builder.hostFilesPerMachine

    /**
     * コンソールの TTY の入力の上限（バイト。読める入力＋編集中の行。#58、#719。仮: [MachineLimits.CONSOLE_INPUT_BYTES]）。
     * TTY を作るとき（冷えた起動）に決まり、戻した TTY は保存したときの大きさのまま
     */
    public val consoleInputBytes: Int = builder.consoleInputBytes

    /** コンソールの TTY の出力のバッファ（バイト。#58、#719。仮: [MachineLimits.CONSOLE_OUTPUT_BYTES]）。決まるときは [consoleInputBytes] と同じ */
    public val consoleOutputBytes: Int = builder.consoleOutputBytes

    /** 配っていないコンソール出力の上限（バイト。#719。仮: [MachineLimits.MAX_PENDING_CONSOLE_BYTES]） */
    public val maxPendingConsoleBytes: Long = builder.maxPendingConsoleBytes

    /** 明示したスライス（[Builder.fuelSlice]）。[toBuilder] で写すため */
    private val explicitFuelSlice: Long? = builder.fuelSlice

    /** 明示した 1 プロセスの上限（[Builder.maxProcessMemoryBytes]）。[toBuilder] で写すため */
    private val explicitMaxProcessMemoryBytes: Long? = builder.maxProcessMemoryBytes

    /** [fuelSlice] の今の値（接続層の負荷試験が結果に書く。#740） */
    public val fuelSliceValue: Long get() = fuelSlice

    /**
     * この設定の値をすべて写した [Builder]（#719）。写しの口はここ1つにする（フィールドを足したら、ここに1行足す）。
     * 明示していない値（スライス、1 プロセスの RAM）は明示していないまま写すので、燃料や RAM を変えると、それに合わせて決まり直す
     */
    public fun toBuilder(): Builder {
        val b = Builder()
        b.fuelPerTick = fuelPerTick
        b.fuelSlice = explicitFuelSlice
        b.maxProcesses = maxProcesses
        b.maxBlockingProcesses = maxBlockingProcesses
        b.maxHostCallsPerTick = maxHostCallsPerTick
        b.memoryBytes = memoryBytes
        b.maxProcessMemoryBytes = explicitMaxProcessMemoryBytes
        b.maxDevices = maxDevices
        b.maxEventQueues = maxEventQueues
        b.maxPendingEventBytes = maxPendingEventBytes
        b.maxArmedTimers = maxArmedTimers
        b.hostFilesPerMachine = hostFilesPerMachine
        b.consoleInputBytes = consoleInputBytes
        b.consoleOutputBytes = consoleOutputBytes
        b.maxPendingConsoleBytes = maxPendingConsoleBytes
        return b
    }

    /**
     * スライスだけを [value] に変えた設定（測定・テスト用。#740）。負荷試験が、スライスを `fuelPerTick` にして（1 tick に1回渡す）
     * #47 の前と受け渡しの回数を比べるのに使う。[fuelPerTick] を超えた分は切り詰める。ゲームの設定の口ではない（スライスの値は #251）
     */
    public fun withFuelSlice(value: Long): MachineConfig = toBuilder().fuelSlice(value).build()

    /** 値がすべて同じか（テスト用。[toBuilder] が全部を写すことを確かめる） */
    internal fun sameValues(other: MachineConfig): Boolean =
        fuelPerTick == other.fuelPerTick && fuelSlice == other.fuelSlice && explicitFuelSlice == other.explicitFuelSlice &&
            maxProcesses == other.maxProcesses && maxBlockingProcesses == other.maxBlockingProcesses &&
            maxHostCallsPerTick == other.maxHostCallsPerTick && memoryBytes == other.memoryBytes &&
            maxProcessMemoryBytes == other.maxProcessMemoryBytes &&
            explicitMaxProcessMemoryBytes == other.explicitMaxProcessMemoryBytes &&
            maxDevices == other.maxDevices && maxEventQueues == other.maxEventQueues &&
            maxPendingEventBytes == other.maxPendingEventBytes && maxArmedTimers == other.maxArmedTimers &&
            hostFilesPerMachine == other.hostFilesPerMachine && consoleInputBytes == other.consoleInputBytes &&
            consoleOutputBytes == other.consoleOutputBytes && maxPendingConsoleBytes == other.maxPendingConsoleBytes

    /** RAM のページ数 */
    internal val memoryPages: Int get() = pagesOf(memoryBytes)

    /** 1 プロセスのページ数の上限 */
    internal val maxProcessMemoryPages: Int get() = pagesOf(maxProcessMemoryBytes)

    /** [MachineConfig] を組み立てる。 */
    public class Builder internal constructor() {
        internal var fuelPerTick: Long = 1_000_000
        internal var fuelSlice: Long? = null
        internal var maxProcesses: Int = 64
        internal var maxBlockingProcesses: Int = 8
        internal var maxHostCallsPerTick: Int = 64
        internal var memoryBytes: Long = 32L * 1024 * 1024
        internal var maxProcessMemoryBytes: Long? = null
        internal var maxDevices: Int = 16
        internal var maxEventQueues: Int = EventLimits.MAX_QUEUES
        internal var maxPendingEventBytes: Int = EventLimits.MAX_PENDING_BYTES
        internal var maxArmedTimers: Int = TimerLimits.MAX_ARMED_TIMERS
        internal var hostFilesPerMachine: Int = MachineLimits.HOST_FILES_PER_MACHINE
        internal var consoleInputBytes: Int = MachineLimits.CONSOLE_INPUT_BYTES
        internal var consoleOutputBytes: Int = MachineLimits.CONSOLE_OUTPUT_BYTES
        internal var maxPendingConsoleBytes: Long = MachineLimits.MAX_PENDING_CONSOLE_BYTES

        /** 1 tick に配る燃料（1 以上） */
        public fun fuelPerTick(value: Long): Builder = apply {
            require(value >= 1) { "fuelPerTick は 1 以上" }
            fuelPerTick = value
        }

        /** 1回に渡す燃料（1 以上。[fuelPerTick] を超えた分は切り詰める。テスト用） */
        internal fun fuelSlice(value: Long): Builder = apply {
            require(value >= 1) { "fuelSlice は 1 以上" }
            fuelSlice = value
        }

        /** プロセスの数の上限（1 以上） */
        public fun maxProcesses(value: Int): Builder = apply {
            require(value >= 1) { "maxProcesses は 1 以上" }
            maxProcesses = value
        }

        /** 1 台の、スレッドを持つ待ちの枠（0 以上。#1266） */
        public fun maxBlockingProcesses(value: Int): Builder = apply {
            require(value >= 0) { "maxBlockingProcesses は 0 以上" }
            maxBlockingProcesses = value
        }

        /** 1 tick に実行するホスト呼び出しの数の上限（1 以上） */
        public fun maxHostCallsPerTick(value: Int): Builder = apply {
            require(value >= 1) { "maxHostCallsPerTick は 1 以上" }
            maxHostCallsPerTick = value
        }

        /** コンピューター全体の RAM（バイト。1 ページ = 64 KiB 以上） */
        public fun memoryBytes(value: Long): Builder = apply {
            require(value >= WasmMemory.PAGE_SIZE) { "memoryBytes は ${WasmMemory.PAGE_SIZE} 以上" }
            memoryBytes = value
        }

        /** 1 プロセスの線形メモリの上限（バイト。1 ページ = 64 KiB 以上）。設定しなければ [memoryBytes] と同じ */
        public fun maxProcessMemoryBytes(value: Long): Builder = apply {
            require(value >= WasmMemory.PAGE_SIZE) { "maxProcessMemoryBytes は ${WasmMemory.PAGE_SIZE} 以上" }
            maxProcessMemoryBytes = value
        }

        /** つなげるデバイスの数の上限（1 以上） */
        public fun maxDevices(value: Int): Builder = apply {
            require(value >= 1) { "maxDevices は 1 以上" }
            maxDevices = value
        }

        /** イベントキューの数の上限（1 以上 [EventLimits.MAX_QUEUES_CEILING] 以下） */
        public fun maxEventQueues(value: Int): Builder = apply {
            require(value in 1..EventLimits.MAX_QUEUES_CEILING) { "maxEventQueues は 1 以上 ${EventLimits.MAX_QUEUES_CEILING} 以下" }
            maxEventQueues = value
        }

        /** 溜めるイベントの見積もりの合計の上限（バイト。1 以上） */
        public fun maxPendingEventBytes(value: Int): Builder = apply {
            require(value >= 1) { "maxPendingEventBytes は 1 以上" }
            maxPendingEventBytes = value
        }

        /** 同時に動かせるタイマーの数の上限（1 以上） */
        public fun maxArmedTimers(value: Int): Builder = apply {
            require(value >= 1) { "maxArmedTimers は 1 以上" }
            maxArmedTimers = value
        }

        /** 開いたままにできるホストのファイルの数（1 以上） */
        public fun hostFilesPerMachine(value: Int): Builder = apply {
            require(value >= 1) { "hostFilesPerMachine は 1 以上" }
            hostFilesPerMachine = value
        }

        /** コンソールの TTY の入力の上限（バイト。2 以上 `Tty.MAX_SNAPSHOT_CAPACITY` 以下） */
        public fun consoleInputBytes(value: Int): Builder = apply {
            require(value in 2..Tty.MAX_SNAPSHOT_CAPACITY) { "consoleInputBytes は 2 以上 ${Tty.MAX_SNAPSHOT_CAPACITY} 以下" }
            consoleInputBytes = value
        }

        /** コンソールの TTY の出力のバッファ（バイト。2 以上 `Tty.MAX_SNAPSHOT_CAPACITY` 以下） */
        public fun consoleOutputBytes(value: Int): Builder = apply {
            require(value in 2..Tty.MAX_SNAPSHOT_CAPACITY) { "consoleOutputBytes は 2 以上 ${Tty.MAX_SNAPSHOT_CAPACITY} 以下" }
            consoleOutputBytes = value
        }

        /** 配っていないコンソール出力の上限（バイト。1 以上） */
        public fun maxPendingConsoleBytes(value: Long): Builder = apply {
            require(value >= 1) { "maxPendingConsoleBytes は 1 以上" }
            maxPendingConsoleBytes = value
        }

        /** 設定を作る。 */
        public fun build(): MachineConfig = MachineConfig(this)
    }

    public companion object {
        /** バイト数をページ数にする（切り捨て。32 ビットのメモリの上限まで） */
        private fun pagesOf(bytes: Long): Int = minOf(bytes / WasmMemory.PAGE_SIZE, WasmMemory.MAX_PAGES.toLong()).toInt()

        /**
         * スライスの下限（仮。#47、確定は #251）。確かめる点の間の行き過ぎ（lua.wasm で最大約 7,000 命令。ADR 0028。
         * 待機点に変換した止まりうる関数の中では課金が 2 倍になる（`FuelCosts.ASYNCIFY_NUMERATOR`。#389）ので、燃料では最大約 14,000）と
         * 前借りの上限（[pro.ikili.kibicomputers.core.kernel.process.FUEL_OVERDRAFT_LIMIT] = 50,000）より十分大きくして、区切りが崩れないようにする。
         * 重みや倍率を確定するとき（#251）は、行き過ぎ × 倍率がこれより十分小さいままかを見る
         */
        internal const val MIN_FUEL_SLICE: Long = 250_000

        /** 既定のスライス（仮）: `fuelPerTick` の 1/4 か [MIN_FUEL_SLICE] の大きいほう。ただし `fuelPerTick` まで */
        internal fun defaultFuelSlice(fuelPerTick: Long): Long = minOf(maxOf(fuelPerTick / 4, MIN_FUEL_SLICE), fuelPerTick)

        /** 既定の設定 */
        @JvmField
        public val DEFAULT: MachineConfig = Builder().build()

        /** 設定を組み立て始める。 */
        @JvmStatic
        public fun builder(): Builder = Builder()
    }
}

/**
 * コンピューター1台（= 1カーネル）。[MachineScheduler.createMachine] で作る。
 *
 * カーネルの状態（プロセス表、オブジェクト表、燃料）はマシンごとの1つのロック（カーネルロック）で守る。
 */
@ApiStatus.Internal
public class Machine private constructor(
    internal val scheduler: MachineScheduler,
    /** スケジューラの中の番号（保存しない。実行時だけ） */
    public val id: Long,
    internal val host: MachineHost,
    /** 設定 */
    public val config: MachineConfig,
    /** 動く環境（時計、乱数、ディスク、保存先。#44） */
    public val environment: MachineEnvironment,
) : AutoCloseable {
    /** カーネルロック。持ったまま待たない・WASM を呼ばない・[MachineHost] を呼ばない */
    internal val lock = ReentrantLock()

    /**
     * 今の公平の組（#738、ADR 0738）。許可・ブロッキング型の枠・読み込みの待ち行列・画面の送信の予算で、まずこの組の間で公平にし、
     * 組ごとの上限をかける。初めは [MachineEnvironment.fairnessKey] から決め、持ち主が変わったら [updateFairnessKey] で差し替える。
     * 差し替えは次に並ぶときから効き、並んでいる・借りているものは、並んだ・借りたときの組に返す。どのスレッドから読んでもよい
     */
    @Volatile
    public var fairShareGroup: FairShareGroup = FairShareGroup.of(environment.fairnessKey)
        private set

    /** 公平の組の鍵（持ち主のプレイヤーの UUID。`null` は持ち主なし）を差し替える（#738）。どのスレッドから呼んでもよい */
    public fun updateFairnessKey(playerId: UUID?) {
        if (fairShareGroup.playerId != playerId) fairShareGroup = FairShareGroup.of(playerId)
    }

    /** カーネルの状態（保存の対象） */
    internal val kernel = KernelState(config.maxProcesses, config.maxEventQueues, config.maxPendingEventBytes).also {
        it.clocks.start(environment.clock, scheduler.now)
    }

    /** タイマーの期限の予定（実行時だけ。#64、ADR 0064） */
    internal val timers: MachineTimers = MachineTimers(scheduler.timerService) { timerId, generation -> onTimerDue(timerId, generation) }

    /** 燃料の遅延補充 */
    internal val fuelAccount = FuelAccount(kernel, config.fuelPerTick, scheduler.now, scheduler.fuelConsumed)

    /** このマシンのプロセスが、燃料切れで巻き戻した回数（譲るための巻き戻しも数える。数え口） */
    private val fuelUnwindsDone = AtomicLong()

    /**
     * このマシンのプロセスが、燃料切れ・譲るために巻き戻した回数（#821）。接続層の負荷試験が、台ごとに計算するコマンドの起動が済んだか
     * （起動の途中は巻き戻せず、スレッドを持って待つことがある。ADR 0757）を見るために読む
     */
    public val fuelUnwindCount: Long get() = fuelUnwindsDone.get()

    /** このマシンのホスト呼び出しを、メインスレッドで実行した件数（数え口。#356）。書くのは [runHostCalls]（メインスレッド）だけ */
    private val hostCallsRun = AtomicLong()

    /**
     * このマシンのホスト呼び出しを、スケジューラの [MachineScheduler.tick] で実行した件数の累計（#356）。接続層の負荷試験が、
     * 予算が効いている間も呼び出す台がみな前に進んでいる（巡回が壊れていない）かを見るために読む
     */
    public val hostCallRunCount: Long get() = hostCallsRun.get()

    internal fun countFuelUnwind() {
        fuelUnwindsDone.incrementAndGet()
    }

    /** このマシンのプロセスが、待ち点で GC のオブジェクトの勘定を数え直した回数（数え口。#1063） */
    private val gcRecountsDone = AtomicLong()

    /**
     * このマシンのプロセスが、待ち点で GC のオブジェクトの勘定を数え直した回数（#1063。#1002 の数え直し）。接続層の負荷試験が、
     * GC のコマンドを動かす台の全部で数え直しが走ったか（待機点型で読み込まれたか）を見るために読む
     */
    public val gcRecountCount: Long get() = gcRecountsDone.get()

    internal fun countGcRecount() {
        gcRecountsDone.incrementAndGet()
    }

    /**
     * マシンの燃料（最後に補充・受け渡ししたときの値で、その後の補充は当てはめない）。負なら借り（#1063。数え直しの費用・
     * 巻き戻しの費用・前借り）。カーネルロックを取るので、毎 tick は呼ばない（接続層の負荷試験が 10 tick ごとに読む）
     */
    public val fuelBalance: Long get() = lock.withLockValue { kernel.fuel }

    /**
     * インタプリタで動くコードを持つプログラム（[Program.interpreterUse]）でプロセスを作った回数（#931。exec と復元。実行時だけで、保存しない）。
     * 書くのはカーネルロックの中（[noteProcessProgramLocked]）、読むのはどのスレッドからでもよい
     */
    private val interpretedProcesses = AtomicLong()

    /** [interpretedProcesses] の理由ごと（[InterpreterReason] の順。コンポーネントで理由が複数あれば、それぞれに数える）。書くのはカーネルロックの中 */
    private val interpretedProcessesByReason = AtomicLongArray(InterpreterReason.entries.size)

    /** [interpretedProcesses] の理由の和（[InterpreterReason.bit]）。書くのはカーネルロックの中 */
    @Volatile
    private var interpretedReasonBits = 0

    /** インタプリタで動くコードを持つプログラムのうち、最後にプロセスにしたものの名前（[Program.label]）。書くのはカーネルロックの中 */
    @Volatile
    private var lastInterpretedLabel: String? = null

    /**
     * この台が、インタプリタで動くコードを持つプログラムでプロセスを作った回数の累計（#931。exec したものと、保存から戻したもの）。
     * 運用者の口（接続層のコマンド）が、どの台がインタプリタのプログラムを動かしているかを引くために読む。実行時だけで、保存しない
     * （サーバーを立て直す・チャンクを読み直すと 0 から）
     */
    public val interpretedProcessCount: Long get() = interpretedProcesses.get()

    /**
     * [interpretedProcessCount] のうち、[reason] でインタプリタに回したコードを持つプログラムの分（#931）。運用者の口が、理由で絞って台を並べるために読む
     * （既定の経路の SIMD_FUNCTIONS の台が多くても、TOO_LARGE_FUNCTIONS の台を引ける）。コンポーネントで理由が複数あれば、それぞれに数えるので、
     * 理由ごとの和は [interpretedProcessCount] より大きくなりうる
     */
    public fun interpretedProcessCount(reason: InterpreterReason): Long = interpretedProcessesByReason.get(reason.ordinal)

    /** [interpretedProcessCount] に数えたプログラムの、インタプリタに回した理由の和（#931） */
    public val interpretedReasons: Set<InterpreterReason> get() = InterpreterReason.setOf(interpretedReasonBits)

    /** [interpretedProcessCount] に数えたプログラムのうち、最後のものの名前（#931。[Program.label]。数えていなければ `null`） */
    public val lastInterpretedProgram: String? get() = lastInterpretedLabel

    /**
     * [program] でプロセスを作った（引き返せない点の後。#931）。インタプリタで動くコードを持つなら、この台とサーバー全体の数え口に足す。
     * この [Machine] で初めての理由があれば、DEBUG に1行出す（この [Machine] のオブジェクトにつき、1理由1回。ADR 0088 の「追記（#931）」。
     * 同じ理由の2回目からは出さない）。間引く状態はオブジェクトごとで、電源の入れ直し・チャンクの読み直し・サーバーの立て直しで台を作り直すと
     * また出る（行の数の上限は、台を起動・復元した回数 × 理由の数）。
     * 足すのは O(1)（理由と数は読み込みのときに決めてある）。カーネルロックの中で呼ぶ
     */
    internal fun noteProcessProgramLocked(program: Program, pid: Int, restored: Boolean) {
        val use = program.interpreterUse ?: return
        interpretedProcesses.incrementAndGet()
        for (r in InterpreterReason.entries) if (use.reasonBits and r.bit != 0) interpretedProcessesByReason.incrementAndGet(r.ordinal)
        lastInterpretedLabel = program.label
        scheduler.countInterpretedProcess(use)
        val fresh = use.reasonBits and interpretedReasonBits.inv()
        if (fresh == 0) return
        interpretedReasonBits = interpretedReasonBits or use.reasonBits
        if (LOG.isLoggable(System.Logger.Level.DEBUG)) {
            LOG.log(
                System.Logger.Level.DEBUG,
                "マシン $id で、インタプリタで動くコードを持つ WASM（SHA-256 ${program.label}…）のプロセス pid $pid を" +
                    (if (restored) "保存から戻した" else "作った（exec）") +
                    "（理由 ${InterpreterReason.setOf(use.reasonBits).joinToString(", ")}、全体をインタプリタで動かす core モジュール ${use.wholeModules} 個、" +
                    "インタプリタで動かす関数 ${use.functions} 個）。この台で同じ理由の2回目からは出さない",
            )
        }
    }

    /** 線形メモリの使用量（RAM。#39）。親はサーバー全体の勘定（#362） */
    internal val memoryAccount = MemoryAccount(config.memoryPages, scheduler.memoryAccount)

    /**
     * 仮想ファイルシステム（マウントの表は [kernel] の中。ファイルシステムは実行時だけ）。ファイルシステムに届く操作は
     * カーネルロックの外で使う（#52。ADR 0052）。閉じたファイルの知らせは、起動用のスレッドでロックの外で行う
     */
    internal val vfs = Vfs(kernel.mounts) { lock.isHeldByCurrentThread }.also { v ->
        v.onDeferred = { scheduleVfsDrain() }
    }

    /** このマシンが開いたままにできるホストのファイルの枠（ディスク。#52） */
    internal val hostFiles = HostFileBudget(config.hostFilesPerMachine, scheduler.config.hostFilesTotal)

    /** [vfs] の後で行う知らせを、起動用のスレッドに積んだか（積むのは1つだけ） */
    private val vfsDrainScheduled = AtomicBoolean()

    /** 待ち手の表（実行時だけ） */
    internal val registry = WaitRegistry()

    /**
     * オブジェクトの操作に渡す知らせ口。[registry] に渡し、コンソールの TTY に出力がたまったら、次の tick 以降に配るよう印を付ける。
     * カーネルの中でオブジェクトの状態を変えるときは、[registry] ではなくこれを使う
     */
    internal val wakeSink: WakeSink = object : WakeSink {
        override fun wake(key: WaitKey) = registry.wake(key)

        override fun wakeObject(objectId: Int) = registry.wakeObject(objectId)

        override fun outputPending(objectId: Int) {
            if (objectId != 0 && objectId == kernel.consoleTtyId) markConsoleDirty()
        }

        override fun timerClosed(objectId: Int) = timers.cancel(objectId)

        override fun deviceCallClosed(objectId: Int) {
            pendingDeviceCalls.remove(objectId)?.cancelLocked()
        }

        override fun fileClosed(file: OpenFile) = vfs.releaseLater(file)

        override fun processHandleClosed(holder: Process, obj: ProcessObject) = lifecycle.onProcessHandleClosedLocked(holder, obj)
    }

    /** [vfs] の後で行う知らせ（閉じたファイル、外したファイルシステム）を、起動用のスレッドでロックの外で行う（カーネルロックの中から呼んでよい） */
    private fun scheduleVfsDrain() {
        if (!vfsDrainScheduled.compareAndSet(false, true)) return
        val drain = Runnable {
            vfsDrainScheduled.set(false)
            vfs.drainDeferred()
        }
        try {
            scheduler.bootExecutor.execute(drain)
        } catch (e: RejectedExecutionException) {
            // スケジューラが閉じた。ロックを持っていなければこのスレッドで行い、持っていれば次の VFS の操作に任せる
            vfsDrainScheduled.set(false)
            if (!lock.isHeldByCurrentThread) vfs.drainDeferred()
        }
    }

    /**
     * コンソールの TTY のシグナル（Ctrl+C など）の受け口。既定は、前景グループの全員に `INTERRUPT`・`QUIT` を送る
     * （終わっている者と init は飛ばす。前景が空なら誰にも届かない。#46、ADR 0046、#1277）。テストで差し替える
     */
    @Volatile
    internal var ttySignalHandler: TtySignalHandler = DEFAULT_TTY_SIGNAL_HANDLER

    /** コンソールの出力に、まだ配っていないバイトがあるかもしれない */
    private val consoleDirty = AtomicBoolean(false)

    /** pid → 実行時だけのもの */
    internal val runtimes = HashMap<Int, ProcessRuntime>()

    internal val runner = ProcessRunner(this)

    /** 終わりの記録・刈り取り・シグナル（#46） */
    internal val lifecycle = ProcessLifecycle(this)

    /** マシンの CPU */
    internal val cpu = MachineCpu(
        // CPU を渡したら、許可の待ち行列に並べる。許可を受け取ってからワーカーに渡す（#350）
        // 並べたときの組を控え、step の終わりにその組へ返す（#738。並んでいる間に持ち主が変わっても数を合わせる）
        // spawn の直接の道（strict）だけ、ワーカーに渡せなければ投げる（巻き戻す。#629）。ほかの道は投げずに取り残しの列へ（#875。
        // 呼び手は CPU のロック・カーネルロックを持っていて、巻き戻せない。CPU は持ち主のまま、取り残した step が動いたときに返る）
        onThreadlessGranted = { rt, strict ->
            val group = fairShareGroup
            val task = Runnable {
                rt.permitGroup = group
                runner.runStep(rt)
            }
            if (strict) scheduler.permits.submit(rt, group, task) else scheduler.permits.submitOrStrand(rt, group, task)
        },
        onThreadlessRevoked = { rt -> scheduler.permits.remove(rt) },
    )

    @Volatile
    private var stateValue = MachineState.STOPPED

    private var crashCause: Throwable? = null

    /**
     * CRASHED にした原因（[MachineHost.onStateChanged] に渡すもの）。ケースが知らせを待たずにマシンを外すとき（[pro.ikili.kibicomputers.core.computer.ComputerCase.settleStoppedMachine]。#698）に使う。
     * CRASHED になる前は `null`
     */
    internal val crashCauseForHost: Throwable? get() = lock.withLockValue { crashCause }

    /** 登録されているスレッドの数（カーネルロック） */
    private var registeredThreads = 0

    private val terminated = lock.newCondition()

    private val notifications = ConcurrentLinkedQueue<HostNotification>()
    private val queuedForNotify = AtomicBoolean(false)

    /**
     * コンソールの出力を止めている相手（#357。画面の処理が追いつかないとき [holdConsoleOutput] で止める）。
     * `null` なら止めていない。メインスレッドだけで書く（[consoleSink] があれば、そのロックの中で）。
     * プロセスのスレッドは [pumpConsole] で、[consoleSink] のロックの中で読む（#355）
     */
    @Volatile
    private var consoleHold: ConsoleHoldListener? = null

    /**
     * コンソールの出力を書く先（表示デバイス。#355）。あれば、コンソールの TTY に書いたプロセスが、自分のスレッドで
     * [pumpConsole] から書く（端末の処理の重さは、そのプロセスの燃料で払う）。カーネルのメッセージと、プロセス以外が TTY に
     * 積んだ出力（キー入力のエコーなど）は、これまでどおり [MachineHost.onConsoleOutput] でメインスレッドに配る。
     * メインスレッドから入れ替える（`ScreenDevice.machine`）
     */
    @Volatile
    internal var consoleSink: ConsoleSink? = null

    /**
     * 止めている間に配らなかったコンソールの出力（[HostNotification.Console] と、TTY の出力の印 [HostNotification.TtyOutput]）。
     * 書いた順に並べる。TTY から取り出すのは再開したとき。TTY の印は [consoleDirty] を下ろさずに持つので、多くても1つ
     * （印の後に TTY に書いた分は、カーネルのメッセージの目印 [HostNotification.Console.ttyMark] で前後を分ける。#381）。
     * メインスレッドだけで読み書きする
     */
    private var deferredConsole: ArrayList<HostNotification>? = null

    /** 配っていないコンソール出力のバイト数（上限を超えた分は捨てる） */
    private val pendingConsoleBytes = AtomicLong()

    /** 捨てたコンソール出力のバイト数（数え口） */
    internal val droppedConsoleBytes = AtomicLong()

    /** メインスレッドで実行するのを待つホスト呼び出し（カーネルロック） */
    private val hostCalls = ArrayDeque<PendingHostCall<*>>()
    private val queuedForHostCalls = AtomicBoolean(false)

    /**
     * 実行に回して、まだ終わっていない待たずに積んだデバイスの呼び出し（`PendingDeviceCall` のオブジェクトID → 始めた呼び出し。#532）。
     * 最後の fd を閉じたら取り消す（[WakeSink.deviceCallClosed]）。終わったら外す。カーネルロック
     */
    private val pendingDeviceCalls = HashMap<Int, DeviceDispatcher.Started>()

    /**
     * つないでいるデバイスの表（#65、ADR 0065）。接続層が `attach`・`detach` でデバイスをつなぐ（どのスレッドからも呼べる。待たない）。
     * 表を変えるたびに世代（`DeviceBus.generation`）が上がる（ADR 0044 の変更の知らせを置き換えた。ADR 0065）
     */
    public val devices: DeviceBus = DeviceBus(this)

    // ---- 起動（#49）。どれも実行時だけで、保存しない（カーネルロック）。init の pid は [KernelState.initPid]（保存の対象。#365） ----

    /**
     * 起動の手順が動いている（受け付けてから init を作るか、失敗・取り消しで終わるまで）。
     * 実行時だけの値。立っている間は [isAtWaitPoint] が `false` なので、起動の途中の状態は保存されない（#365）
     */
    @Volatile
    private var bootingValue = false

    /** 起動の途中で `stop()`・`reboot()` された */
    @Volatile
    private var bootCancelled = false

    /**
     * 起動の手順が終わった（init を作った・init を作らずに終えた）か、取り消されたことを、init の読み込み（コンパイル）を待つ
     * 起動の手順の取り消しの登録（[whenInitLoaded]）に伝える（#344）。[boot]・[coldBootAfterRestore] で作り直し、
     * init を作ったとき（[spawnInternal]）・[endBoot]・取り消し（[stopLocked]）で終える。終えると登録が外れる（#592）。
     * 取り消されたかは [bootCancelled] で見る（これでは見分けない）。カーネルロックの中で書く
     */
    @Volatile
    internal var bootCancelSignal: CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)
        private set

    /** [holdBootForTest] が立てた、起動の手順を頭で待たせる口。立っていなければ `null`（テスト用。#1101） */
    @Volatile
    private var bootHold: CompletableFuture<Unit>? = null

    /**
     * テスト用（#1101）。この台の起動の手順（[boot]・[coldBootAfterRestore] が積むもの）を、頭（ディスクを探す前、
     * カーネルロックの外）で待たせる。返したものを閉じるまで、台は起動中（[isBooting]）のまま、init を作らない。
     *
     * 起動を受け付ける前に立てる（受け付けた後に立てても、起動の手順がもう頭を過ぎていれば効かない）。
     * 待ちは、閉じたとき・起動が取り消されたとき（`stop()`・`close()`・`reboot()`）・保険の上限（30 秒）の
     * どれかで解ける。閉じるのは何度でもよい。立てていない台の起動に足す手間は、volatile の読み 1 回だけ
     *
     * 注意: 待っている間、この台の起動の手順は、スケジューラ共有の起動用のスレッド（`maxConcurrentMachines` 本。
     * ほかの台の起動・復元・VFS の書き出しも使う）を 1 本握ったままになる（上限 30 秒）。口を立てている間は、
     * 同じスケジューラの起動用のスレッドが 1 本減るので、口を tick をまたいで立てると、同じスケジューラで並んで動く
     * ほかのテストの起動を遅らせうる。テストの本体の中（同じ tick か、`try`/`finally` の中）で立てて閉じ、
     * 長く立てたままにしない
     */
    public fun holdBootForTest(): AutoCloseable {
        val hold = CompletableFuture<Unit>()
        bootHold = hold
        return AutoCloseable {
            hold.complete(Unit)
            if (bootHold === hold) bootHold = null
        }
    }

    /**
     * 起動の手順の頭で、[holdBootForTest] の口があれば、閉じるか起動が取り消されるまで待つ（上限 30 秒）。
     * 起動用のスレッドで、カーネルロックの外で呼ぶ。待つ間は、スケジューラ共有の起動用のスレッドを 1 本握る
     * （[holdBootForTest] の注意を参照）。
     *
     * 起動を続けてよければ `true`。待っている間に割り込まれたら、印を戻して `false` を返す。呼び手の [BootSequence] は
     * [beginBoot] に進まず、取り消しとして init を作らずに起動を終える（[beginBoot] は、前の起動のスレッドが残っていて
     * 待つときにしか割り込みの印を見ないので、ここで見分ける）。口が立っていない・閉じた・取り消された・上限に
     * 達したときは `true`（取り消しは [beginBoot] が見る）
     */
    internal fun awaitBootHold(): Boolean {
        val hold = bootHold ?: return true
        // 取り消しの信号は起動ごとに作り直す（boot・coldBootAfterRestore）。積む前に作るので、ここで読むのはこの起動のもの
        val cancel = bootCancelSignal
        try {
            CompletableFuture.anyOf(hold, cancel).get(BOOT_HOLD_LIMIT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } catch (e: TimeoutException) {
            // 外し忘れでも、起動用のスレッドを止めたままにしない
        } catch (e: ExecutionException) {
            // どちらも例外では終えない
        }
        return true
    }

    /** 最後に受け付けた [boot] の設定。実行時だけの値（戻したマシンでは、接続層が渡し直す。ADR 0049・#81） */
    @Volatile
    private var lastBootConfigValue: BootConfig? = null

    /**
     * 再起動を求められ、プロセスがすべて止まるのを待っている。実行時だけの値。立っている間は [isAtWaitPoint] が `false`（#365）。
     * カーネルロックの中で書き、[isRunningBootingOrRebooting] がロックなしでも読む（#626）
     */
    @Volatile
    private var rebootRequested = false

    /**
     * 再起動の求めを通知の列に積み、まだ配っていない（`stop()` で取り消す）。実行時だけの値。
     * この間はプロセスが0個の [MachineState.STOPPED] だが、ここで保存すると再起動が消えるので、[isAtWaitPoint] は `false`（#365）。
     * カーネルロックの中で書き、[isRunningBootingOrRebooting] がロックなしでも読む（#626）
     */
    @Volatile
    private var rebootNotified = false

    // ---- 起動ループの抑止（#635、ADR 0635）。どれも実行時だけで、保存しない。カーネルロックの中で読み書きする ----

    /** 再起動の借り（[RebootBackoff]）。[stop] でだけ 0 に戻す */
    private var rebootDebtTicks = 0L

    /** 今の init が動き始めた tick（init を作った・復元で戻した tick）。動いていなければ `-1` */
    private var initStartTick = -1L

    /** 受け付けた [reboot] の、その起動で init が動いた tick 数。求めがなければ `-1` */
    private var pendingRebootRanTicks = -1L

    /**
     * 再起動の通知を、この tick まで遅らせている（[rebootNotified] は立てたまま）。遅らせていなければ `0`。
     * 期限に [MachineScheduler] が [wakeDeferredReboot] を呼ぶ。[stop]・[boot]・[coldBootAfterRestore] で下ろす
     */
    private var rebootDueTick = 0L

    // ---- 復元（#85、ADR 0085）。どれも実行時だけで、保存しない ----

    /**
     * 復元を受け付けてから、表に入れ終える（後段）か、冷えた起動待ちに切り替える（前段の失敗）か、取り消すまで立つ。
     * 立っている間は、コンソールの入力・大きさの変更を受け付けず、コンソールの TTY を作らない（表を空のまま保つ）
     */
    @Volatile
    private var restoringValue = false

    /**
     * 復元の間このマシンを止める [quiesce]。受け付けたときに取り、終わりの知らせ（[RestoreRequest.listener]）が返った後か、
     * [stopLocked] で閉じる。`null` でない間は [isRestoring]
     */
    @Volatile
    private var restoreHandle: QuiesceHandle? = null

    /** 前段で戻せなかったので、[coldBootAfterRestore] を待っている */
    @Volatile
    private var coldBootPending = false

    /**
     * 前段が、ディスクの世代を全部捨てると決めた（再起動の途中の写しだった・どの世代も中身が壊れていた。#1284 の X10・V10）。
     * [RestoreOutcome.COLD_BOOT] の知らせを受けたケースが、冷えた起動の前に見て、世代を消す
     */
    @Volatile
    internal var coldBootDiscardsSaves: Boolean = false
        private set

    /**
     * 冷えた起動の前にコンソールに書く知らせ（#86、ADR 0086・#1197。冷えた起動の理由。init を写しの中で殺した写しは ADR 0086 の文言）。
     * [coldBootPending] と一緒に立て、一緒に下ろす（[coldBootAfterRestore] が書くか、取り消しで捨てる）。カーネルロックの中で触る
     */
    private var coldBootNotice: String? = null

    /**
     * 復元が `stop()`・`close()` で取り消された（前段が見る）。一度立ったら下ろさない（その Machine の [restore] は断る。#576）。
     * 取り消された古い前段がまだ起動用スレッドで走っていても、この印で止まる
     */
    @Volatile
    private var restoreCancelled = false

    /**
     * 前段が終わった、または取り消されたことを、モジュールの読み込みを待つ前段の取り消しの登録に伝える。[restore] で作り直し、
     * 前段の終わり（[completeRestore]・[restoreFellBack]）か取り消し（[stopLocked]）で終える。終えると登録が外れ、前段が持っていた
     * もの（読み込んだ `Program`・読んだ写し）が回収される（#587）。取り消されたかは [isRestoreCancelled] で見る（これでは見分けない）
     */
    @Volatile
    internal var restoreCancelSignal: CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)
        private set

    /** 受け付けた復元（終わりの知らせの宛先） */
    @Volatile
    private var restoreRequest: RestoreRequest? = null

    /** 前段から: 取り消されたか */
    internal val isRestoreCancelled: Boolean get() = restoreCancelled || scheduler.isClosed

    /** テスト用: 前段が戻せずに冷えた起動待ちになり、[coldBootAfterRestore] を待っているか（知らせを配る前も真） */
    internal val isColdBootPending: Boolean get() = coldBootPending

    /**
     * 復元を受け付けてから終わりの知らせが返るまで（[isRestoring]）と、冷えた起動待ちの間（保存しない・待機点にしない。#589、ADR 0085）。
     * 後段が [restoringValue] を下ろした後も、知らせ（RESTORED）が返るまでは [restoreHandle] が開いているので写さない。
     * [restoringValue] は [restoreHandle] より先に立たず後に下りないが、印がずれても安全側に倒すため両方を見る
     */
    private val restoreTransient: Boolean get() = restoringValue || restoreHandle != null || coldBootPending

    /** 刈り取ったプロセス・前の起動のプロセスの専用スレッドで、まだ終わっていないかもしれないもの（[awaitTermination] で待つ） */
    private val retiredThreads = ArrayList<Thread>()

    /** 状態 */
    public val state: MachineState get() = stateValue

    /**
     * 保存してよい待機点にいるなら `true`（#81 の判定の土台）。次をすべて満たすとき:
     *
     * - 起動の手順が動いていない（[isBooting] でない）
     * - 再起動を求められて待っていない（[reboot] を受け付けてから、[MachineHost.onRebootRequested] を呼ぶまで）
     * - 全プロセスが待機点にいる（または1つもない）
     * - 復元の途中（[isRestoring]。終わりの知らせが返るまで）でも、冷えた起動待ちでもない（#589）
     *
     * 起動中・再起動の待ちの印は実行時だけの値で保存しないので、その間は待機点にしない（#365）。
     */
    public val isAtWaitPoint: Boolean
        get() = lock.withLockValue {
            !bootingValue && !rebootRequested && !rebootNotified && !restoreTransient && kernel.processes.all().all { isAtWaitPointLocked(it) }
        }

    /** 起動の手順が動いている（[boot] を受け付けてから、init を作るか、失敗・取り消しで終わるまで） */
    public val isBooting: Boolean get() = bootingValue

    /**
     * 止まっていない（[MachineState.RUNNING] か、起動の手順の途中（[isBooting]））なら `true`。ロックを取らずに読むので、
     * メインスレッドから何度呼んでもよい（#625）。
     *
     * 起動中の印を先に、状態を後に読む。init を作るときは、同じカーネルロックの区間で `RUNNING` にしてから印を下ろすので
     * （[spawnInternal]）、印が下りて見えたなら `RUNNING` も見える（どちらも `@Volatile`）。この2つの順番を入れ替えると、
     * 区間の途中で「止まっていて起動中でもない」に見えることがある。
     * 再起動の途中（[reboot] を受け付けてから、起動し直すまで）は含まない（含めるなら [isRunningBootingOrRebooting]）
     */
    public val isRunningOrBooting: Boolean
        get() {
            val booting = bootingValue
            return booting || stateValue == MachineState.RUNNING
        }

    /**
     * 止まっていない（[isRunningOrBooting]）か、再起動の途中（[reboot] を受け付けてから、[MachineHost.onRebootRequested] で
     * 起動し直すまで）なら `true`。カーネルが止めた（[MachineState.CRASHED]）なら、再起動を求められていても `false`（#535）。
     * [stop] で取り消した再起動は含まない（[stop] は再起動の求めの印を下ろす。ゲストが電源の求めで [stop] を呼んだときも同じ）。
     * [reboot] の後に init が自分で終わっただけなら、求めの印は残るので `true` のまま再起動が続く（ゲストが止めても `false` とは限らない）。
     * ロックを取らずに読むので、メインスレッドから何度呼んでもよい（#626）。
     *
     * 印と状態は、受け渡しの古い側を先に読む: 起動中の印 → 状態 → 再起動の求め（[rebootRequested]）→ 積んだ再起動の通知
     * （[rebootNotified]）。書く側はどれも、次の印を立ててから前の印を下ろす（init を作るときは `RUNNING` にしてから起動中の印を
     * 下ろす、[reboot] は求めの印を立ててから止める、[maybePostRebootLocked] は通知の印を立ててから求めの印を下ろす、起動の途中の
     * [reboot] は求めの印が立った後で `endBoot` が起動中の印を下ろす）ので、この順で読めば受け渡しの途中で「止まっていて
     * 再起動の途中でもない」に見えない。どれも `@Volatile`。
     *
     * 通知を配るときだけは、通知の印を下ろしてから [MachineHost.onRebootRequested] の中で [boot] が起動中の印を立てる。
     * これは通知を配るスレッド（メインスレッド）の中の続きなので、メインスレッドから読むときは見えない。ほかのスレッドから読むときと、
     * [MachineHost.onRebootRequested] の中で [boot] より前に読むときは `false` になりうる
     */
    public val isRunningBootingOrRebooting: Boolean
        get() {
            val booting = bootingValue
            val s = stateValue
            if (booting || s == MachineState.RUNNING) return true
            // reboot() の後、止まり切る前にカーネルが止めても、求めの印は下りない（stopLocked は印を触らない）
            if (s == MachineState.CRASHED) return false
            val requested = rebootRequested
            return requested || rebootNotified
        }

    /**
     * 復元の途中（#85、ADR 0085）: [restore] を受け付けてから、終わりの知らせ（[RestoreRequest.listener]）が返るか、取り消されるまで。
     * この間はマシンが [quiesce] で止まっていて（プロセスに step を割り当てない）、保存しない（[saveReadiness] が
     * [SaveReadiness.TRANSIENT]、[captureSnapshot] が `null`。#589）。知らせはメインスレッドで配るので、メインスレッドで READY を
     * 待つ呼び手は、この台を先に外す
     */
    public val isRestoring: Boolean get() = restoreHandle != null

    /**
     * 成功した復元（[completeRestore]）で `restored` イベント（#87、ADR 0087）を入れたキューの数。復元で出していなければ（冷えた起動、
     * 取り消し、CRASHED、復元していないマシン）-1。数えるのは入れられたキューだけで、捨てた分（溜めている量が上限を超えた・入れられなかった）は
     * 数えない（`EventHub.post` の戻り値）。0 は、`restored` を受けるキューを開いたプロセスがなかったか、開いていても全部捨てた
     * （捨てると、受け手は `dropped` で描き直す）かのどちらかで、この値だけでは見分けられない。
     * 入り直した後に画面が空のままになる件（#636）を切り分けるため、接続層が復元の受け手でログに出す（プロセスの側は [describeProcesses]）
     */
    @Volatile
    public var restoredEventQueues: Int = -1
        private set

    /**
     * 終わっていないプロセスの pid・プログラム名・状態・待っている相手を1行にしたもの（ログ用。待つものがなければ `none`）。
     * 例: `1:sh=WAITING_EVENT waits=[3:READABLE,7:READABLE]`。復元の受け手で見ると、`restored` を受けるはずのプロセスが
     * 起きたか（`RUNNABLE`）、入力だけを待ったままか（`WAITING_EVENT`）が分かる（#636）。
     * プログラム名（argv[0]。プレイヤーが決められる）は [processLabel] と同じに制御文字を `?` にして切り（ログに偽の行を作らせない）、
     * 待っている相手は1プロセスにつき [MAX_LOGGED_WAITS] 件まで出す（残りは `+n`）
     */
    public fun describeProcesses(): String = lock.withLockValue {
        kernel.processes.all()
            .filter { !it.state.isTerminal }
            .joinToString("; ") { p ->
                val waits = p.wait?.let { w ->
                    val shown = w.take(MAX_LOGGED_WAITS).joinToString(",") { "${it.objectId}:${it.condition}" }
                    val more = if (w.size > MAX_LOGGED_WAITS) ",+${w.size - MAX_LOGGED_WAITS}" else ""
                    "[$shown$more]"
                } ?: "-"
                val name = p.args.firstOrNull()?.takeIf { it.isNotEmpty() }?.let(::sanitizeForConsole) ?: "?"
                "${p.pid}:$name=${p.state} waits=$waits"
            }
            .ifEmpty { "none" }
    }

    /**
     * 終わっていないプロセスごとの、燃料のスライスを受け取った回数（pid → 回数。実行時だけの数え口で、保存しない。戻した後は 0 から数える。#740）。
     * 接続層の負荷試験が、同じ台の中で計算し続けるプロセスが全部進んでいるか（譲り合いが壊れて1本だけが回り続けていないか）を見るために、
     * 測る区間の始めと終わりに読む。カーネルロックを取るので、毎 tick は呼ばない
     */
    public fun fuelGrantsByProcess(): Map<Int, Long> = lock.withLockValue {
        runtimes.values.filter { !it.process.state.isTerminal }.associate { it.pid to it.fuelGrants }
    }

    /** 再起動を求められて、まだ [MachineHost.onRebootRequested] を呼んでいない（#85。`STOPPED` が再起動の途中かを見分ける） */
    public val isRebootPending: Boolean get() = lock.withLockValue { rebootRequested || rebootNotified }

    // ---- 待機点保存（#81、ADR 0081） ----

    /** [quiesce] の数（0 より大きい間は、スケジューラがこのマシンに新しい step を割り当てない） */
    private val quiesceCount = AtomicInteger()

    /** [quiesce] で止められている */
    public val isQuiesced: Boolean get() = quiesceCount.get() > 0

    /**
     * このマシンだけを止める（#81）。スケジューラの `tryActivate` が、このマシンのプロセスに新しい step（と燃料）を割り当てなくなる。
     * 走っている step は待機点（または燃料切れ）まで走る。返した [QuiesceHandle] の `close()` で続ける。重ねて呼んでもよい
     * （すべて `close()` するまで止まる）。どのスレッドから呼んでもよい。待たない
     */
    public fun quiesce(): QuiesceHandle {
        quiesceCount.incrementAndGet()
        return object : QuiesceHandle {
            private val done = AtomicBoolean(false)

            override val readiness: SaveReadiness get() = saveReadiness()

            override fun close() {
                if (done.compareAndSet(false, true)) endQuiesce()
            }
        }
    }

    private fun endQuiesce() {
        if (quiesceCount.decrementAndGet() > 0) return
        // 止めている間に燃料待ちに入ったものを起こす（ディスパッチャーも見直す）
        lock.withLockValue { wakeFuelWaitersLocked() }
        scheduler.dispatcher.signal()
    }

    /**
     * 今保存できるか（#81）。起動中・再起動の待ち・復元の途中（[isRestoring]）・冷えた起動待ちなら [SaveReadiness.TRANSIENT]。そうでなければ、プロセスの判定のうち
     * TRANSIENT があれば TRANSIENT、UNSAVEABLE があれば UNSAVEABLE、どちらもなければ READY（プロセスがなくても READY）
     */
    public fun saveReadiness(): SaveReadiness = lock.withLockValue { saveReadinessLocked() }

    /**
     * 保存の判定が [SaveReadiness.TRANSIENT] で、待てば READY に近づくなら `true`（#635）。
     * 再起動の通知を積んだ後（[MachineHost.onRebootRequested] を呼ぶまで。起動し直すまでの待ちの間を含む）は、
     * [MachineScheduler.tick]（メインスレッド）が通知を配るか [stop] でしか解けない。メインスレッドで [saveReadiness] の変わるのを待つ呼び手
     * （チャンクのアンロード、サーバーの停止）は、待っても tick が進まず予算を使い切るだけなので、これが偽の台は待たずに取り出す
     * （取り出す内容は、待っても変わらない。[ColdBootReason.REBOOT_PENDING] の冷えた起動）。
     * CRASHED の台も偽（再起動を求めた後に CRASHED になると [saveReadiness] は TRANSIENT のまま残るが、待っても解けず、写しも取らない。#698）
     */
    public val isSettlingForSave: Boolean get() = lock.withLockValue {
        stateValue != MachineState.CRASHED && saveReadinessLocked() == SaveReadiness.TRANSIENT && !rebootNotified
    }

    /**
     * 再起動の通知を、起動し直すまでの待ち（[RebootBackoff]。#635）で遅らせている間なら `true`。この間は [isRebootPending]・
     * [saveReadiness] の `TRANSIENT` のままで、[MachineScheduler.tick] が期限に通知を積む（[stop]・[boot] で取り消す）
     */
    public val isRebootDeferred: Boolean get() = lock.withLockValue { rebootNotified && rebootDueTick != 0L }

    private fun saveReadinessLocked(): SaveReadiness {
        if (bootingValue || rebootRequested || rebootNotified || restoreTransient) return SaveReadiness.TRANSIENT
        var result = SaveReadiness.READY
        for (process in kernel.processes.all()) {
            when (processReadinessLocked(process)) {
                SaveReadiness.TRANSIENT -> return SaveReadiness.TRANSIENT
                SaveReadiness.UNSAVEABLE -> result = SaveReadiness.UNSAVEABLE
                SaveReadiness.READY -> {}
            }
        }
        return result
    }

    /**
     * プロセス1つの判定。終わったプロセス（ゾンビ）は READY（ドライバー・ストアは見ない。#82）。終わっていないプロセスは、
     * 静的に保存できないもの（[isStaticallySaveableLocked]）なら UNSAVEABLE、[isAtWaitPointLocked] が真なら READY、
     * 待機点型は TRANSIENT、ブロッキング型は UNSAVEABLE
     */
    private fun processReadinessLocked(process: Process): SaveReadiness {
        if (process.state.isTerminal) return SaveReadiness.READY
        // 終わっていないのに実行時の部分がない（今は起きない。後段の失敗で runtimes に入らなかったものも KILLED にする。#671。守りだけ）
        val rt = runtimes[process.pid] ?: return SaveReadiness.UNSAVEABLE
        if (!isStaticallySaveableLocked(rt)) return SaveReadiness.UNSAVEABLE
        return when {
            isAtWaitPointLocked(process) -> SaveReadiness.READY
            process.kind == ProcessKind.WAIT_POINT -> SaveReadiness.TRANSIENT
            else -> SaveReadiness.UNSAVEABLE
        }
    }

    /**
     * 待っても直らない「保存できないもの」でないか（#82）: ドライバーが保存に対応している（[SnapshotCapableDriver]）、
     * モジュールの元のバイト列を持ち、置き場がある（書くのは世代を書くとき。#1285）、
     * インスタンスが1つ以下（`CREATED` は 0）、コンポーネントでない（#263。保存の形は #269）。型と参照の判定だけなので軽い
     */
    private fun isStaticallySaveableLocked(rt: ProcessRuntime): Boolean =
        rt.driver is SnapshotCapableDriver &&
            rt.program.component == null &&
            rt.instances.size <= 1 &&
            rt.program.savedModule != null &&
            scheduler.moduleStore !== ModuleStore.NONE

    /**
     * カーネルの状態の写しを取る（#81）。カーネルロックの中で写し（[pro.ikili.kibicomputers.core.persist.KernelStateCopy]）を作り、
     * 元のマシンは止めない・変えない。
     *
     * - 復元の途中（[isRestoring]。終わりの知らせが返るまで）か冷えた起動待ちなら、どちらの方針でも `null`（#85、#589）
     * - 状態が [MachineState.CRASHED] なら、どちらの方針でも `null`（#698。壊れた台は保存しない。後段の失敗の不変条件の崩れた表
     *   （[endUnadoptedRestoredProcessesLocked]）も写さない）。断るときは取り出しの番号・差分の基準に触らない
     * - [CapturePolicy.SKIP_IF_TRANSIENT] で [SaveReadiness.TRANSIENT] なら `null`（自動保存は前の世代を残す）
     * - [CapturePolicy.SKIP_IF_TRANSIENT] で init が `UNSAVEABLE` なら `null`（#1274。写しの中で init を殺すと、自動保存の周期ごとに
     *   冷えた起動の世代を書くだけになる）。判定が READY でも中身を取れないと分かる init（[captureBlockerLocked]）も同じ
     * - そうでなければ必ず写しを返す。`UNSAVEABLE` のプロセスと、中身を取れないプロセス（[CapturePolicy.KILL_TRANSIENT] なら
     *   `TRANSIENT` のものも）は、写しの中でだけ `SIGKILL` で殺し、殺した pid を記録する
     * - マシン全体が TRANSIENT（起動中・再起動の待ち）で [CapturePolicy.KILL_TRANSIENT] なら、殺さずにそのまま写し、
     *   冷えた起動の理由（[ColdBootReason.REBOOT_PENDING]、なければ [ColdBootReason.BOOTING]）を立てる
     *
     * [deltaBase] があれば差分の写しにする（#83、ADR 0083）: その基準に全体の形で入っているプロセスは、そこから変わった区画だけを取る。
     * ただし [fullSaveRule] が全体と決めたら（基準なしのプロセスがいない場合に変わった区画が下限を超え、かつ「変わった区画 ÷ 書き換えた区画」が
     * 境目を超えたら。基準なしのプロセスがいれば比だけで決める。#668）
     * 全体の写しにする。基準がない（[deltaBase] が `null`）ときは、規則によらず全体。
     * 全体の写しでは、変わった区画を追えるプロセスの区画を読み取り専用に戻し、置き場が書けたら（[MachineSnapshotSource.committed]）
     * その世代を基準にする
     */
    @JvmOverloads
    public fun captureSnapshot(
        policy: CapturePolicy,
        deltaBase: DeltaBase? = null,
        fullSaveRule: FullSaveRule = FullSaveRule.DEFAULT,
    ): MachineSnapshotSource? = captureCopy(policy, deltaBase, fullSaveRule)?.toSource()

    /**
     * [captureSnapshot] と同じ取り出しで、断った理由を分けて返す（#1098）。[CapturePolicy.SKIP_IF_TRANSIENT] でカーネルロックの中の判定が
     * TRANSIENT だったときだけ [CaptureAttempt.Transient]（待てば写せる）。復元の途中・冷えた起動待ち・CRASHED・
     * [CapturePolicy.SKIP_IF_TRANSIENT] で init が保存できない（UNSAVEABLE か、中身を取れないと分かる。#1274）は
     * [CaptureAttempt.Declined]（待っても写せない）。断った取り出しは何も変えない
     */
    @JvmOverloads
    public fun captureSnapshotAttempt(
        policy: CapturePolicy,
        deltaBase: DeltaBase? = null,
        fullSaveRule: FullSaveRule = FullSaveRule.DEFAULT,
    ): CaptureAttempt<MachineSnapshotSource> = captureCopyAttempt(policy, deltaBase, fullSaveRule).map { it.toSource() }

    /** 取り出しの番号（#83。カーネルロックの中で増やす） */
    private var captureToken = 0L

    /** [captureSnapshot] の写しそのもの（テストと #82 用） */
    internal fun captureCopy(
        policy: CapturePolicy,
        deltaBase: DeltaBase? = null,
        fullSaveRule: FullSaveRule = FullSaveRule.DEFAULT,
    ): KernelStateCopy? = captureCopyAttempt(policy, deltaBase, fullSaveRule).valueOrNull

    /**
     * [captureCopy] の中身（#1098）。断った理由を分ける: [CapturePolicy.SKIP_IF_TRANSIENT] でこのロックの中の判定が TRANSIENT のときだけ
     * [CaptureAttempt.Transient]。ほかの断りは [CaptureAttempt.Declined]（理由を足すときも、待てば写せると分かるもの以外はこちら）
     */
    internal fun captureCopyAttempt(
        policy: CapturePolicy,
        deltaBase: DeltaBase? = null,
        fullSaveRule: FullSaveRule = FullSaveRule.DEFAULT,
    ): CaptureAttempt<KernelStateCopy> {
        // 写しの中で止めたプロセスのログは、カーネルロックを放してから、種類ごとに 1 回の写しにつき 1 件にまとめて出す（#1198）
        val stopped = CaptureStops()
        val attempt = captureCopyAttempt(policy, deltaBase, fullSaveRule, stopped)
        val blocked = stopped.blocked
        if (blocked.isNotEmpty()) {
            reportGuestLog(GuestLogLimiter.Kind.UNSAVEABLE_PROCESS) {
                val shown = blocked.joinToString("、", limit = LOGGED_UNSAVEABLE, truncated = "ほか ${blocked.size - LOGGED_UNSAVEABLE} 個")
                "マシン $id のプロセス ${blocked.size} 個は保存できないので、保存データの中では止める: $shown"
            }
        }
        stopped.failed.firstOrNull()?.let { (pid, failure) ->
            reportGuestLog(GuestLogLimiter.Kind.CAPTURE_FAILED, failure) {
                val others = if (stopped.failed.size > 1) "（ほか ${stopped.failed.size - 1} 個も）" else ""
                "マシン $id の pid $pid の状態を取り出せないので、保存データの中では止める$others: $failure"
            }
        }
        return attempt
    }

    /** 写しの中で止めたプロセス（ログ用。#1198） */
    private class CaptureStops {
        /** 保存できないもの（pid と理由） */
        val blocked = ArrayList<String>()

        /** 状態の取り出しが例外を投げたもの（pid と例外） */
        val failed = ArrayList<Pair<Int, Exception>>()
    }

    /** [captureCopyAttempt] の本体。写しの中で止めたプロセスを [stopped] に足す（ログは出さない） */
    private fun captureCopyAttempt(
        policy: CapturePolicy,
        deltaBase: DeltaBase?,
        fullSaveRule: FullSaveRule,
        stopped: CaptureStops,
    ): CaptureAttempt<KernelStateCopy> = lock.withLockValue {
        // 復元の途中（知らせが返るまで）・冷えた起動待ちは写さない（表が空か、入れたばかりで、前の世代を残す。#85、#589）
        // CRASHED の台は写さない（#698）。ケースが知らせを受けて外すまでの間に呼ばれうる。CRASHED は抜けないので、ここで見れば足りる
        if (restoreTransient || stateValue == MachineState.CRASHED) return@withLockValue CaptureAttempt.Declined
        val wholeTransient = bootingValue || rebootRequested || rebootNotified
        if (policy == CapturePolicy.SKIP_IF_TRANSIENT) {
            // 待てば写せる断りは、この判定の1か所だけ（#1098。ロックの外で判定を読み直して決めない）
            if (saveReadinessLocked() == SaveReadiness.TRANSIENT) return@withLockValue CaptureAttempt.Transient
            // 自動保存は、init が保存できない台を写さない（#1274）。待っても変わらないので Declined
            if (isInitUnsaveableLocked()) return@withLockValue CaptureAttempt.Declined
        }
        val hostWaits = HashMap<Int, IntArray>()
        for ((pid, rt) in runtimes) if (rt.hostWaits.isNotEmpty()) hostWaits[pid] = rt.hostWaits.keys.toIntArray()
        val copy = KernelStateCopy.of(kernel, kernel.clocks.snapshot(environment.clock, scheduler.now), hostWaits)
        copy.fairShareGroup = fairShareGroup
        // 戻した直後の起こしをまだ使っていないプロセスは、次の保存でも起こす（#85）
        for ((pid, rt) in runtimes) if (rt.restoreWake) copy.markWakeOnRestore(pid)
        if (wholeTransient) {
            copy.markColdBoot(if (rebootRequested || rebootNotified) ColdBootReason.REBOOT_PENDING else ColdBootReason.BOOTING)
        } else {
            // ① #81 の判定（静的に保存できないものを含む）と、待機点でも中身を取れないと分かるもの（[captureBlockerLocked]）で殺す。
            // 全体か差分かを決める前に、落とすプロセスをそろえる（#1274）
            for (process in kernel.processes.all()) {
                when (processReadinessLocked(process)) {
                    SaveReadiness.UNSAVEABLE -> copy.killInCopy(process.pid)
                    SaveReadiness.TRANSIENT -> if (policy == CapturePolicy.KILL_TRANSIENT) copy.killInCopy(process.pid)
                    SaveReadiness.READY -> captureBlockerLocked(process)?.let {
                        stopped.blocked += "pid ${process.pid}（$it）"
                        copy.killInCopy(process.pid)
                    }
                }
            }
        }
        // 全体か差分かを決める（#83）
        val token = ++captureToken
        val full = deltaBase == null ||
            changedChunksLocked(BaseRef(deltaBase.id, deltaBase.generation), copy.killedPids).let { fullSaveRule.isFull(it.changed, it.total, it.unbased) }
        copy.token = token
        copy.fullSave = full
        copy.deltaBase = if (full) null else deltaBase
        copy.onCommitted = { c, id, generation -> commitCapture(c, id, generation) }
        // ② 理由が NONE のときだけ中身を取る（NONE でなければ、待機点にいないプロセスのインスタンスを読まない。#82 の 12.）
        if (copy.coldBootReason == ColdBootReason.NONE) captureContentLocked(copy, stopped)
        // 写しの中で殺したプロセスは基準なし（古い基準を残さない。#83）
        for (pid in copy.killedPids) runtimes[pid]?.memoryBase = MemoryBase.None
        // ③ ②で init を殺して冷えた起動になったら、取った中身を捨てる。この写しで読み取り専用に戻したプロセスは基準なしに戻す
        if (copy.coldBootReason != ColdBootReason.NONE) {
            copy.discardContent()
            copy.commitable = false
            for (rt in runtimes.values) {
                val base = rt.memoryBase
                if (base is MemoryBase.Pending && base.token == token) rt.memoryBase = MemoryBase.None
            }
        }
        CaptureAttempt.Captured(copy)
    }

    /** init がいて、待っても保存できない（[SaveReadiness.UNSAVEABLE] か、[captureBlockerLocked]）か */
    private fun isInitUnsaveableLocked(): Boolean {
        val init = kernel.processes[kernel.initPid] ?: return false
        return when (processReadinessLocked(init)) {
            SaveReadiness.UNSAVEABLE -> true
            SaveReadiness.READY -> captureBlockerLocked(init) != null
            SaveReadiness.TRANSIENT -> false
        }
    }

    /**
     * 判定が [SaveReadiness.READY] のプロセスでも、中身を取れないと状態を写さずに分かる理由
     * （[SnapshotCapableDriver.captureBlocker]。GC の参照を持つ p1 など。#1274）。分からなければ `null`
     */
    private fun captureBlockerLocked(process: Process): String? {
        if (process.state.isTerminal) return null
        val rt = runtimes[process.pid] ?: return null
        return (rt.driver as? SnapshotCapableDriver)?.captureBlocker(rt)
    }

    /**
     * 差分の写しで書く量（#83、#668）: 生きているプロセスのうち、[ref] を基準にしているものは変わった区画、ほかは書き換えた区画すべてを
     * 「変わった量」、全プロセスの書き換えた区画を「全体の量」とする。区画を数えられないプロセスは毎回全体の形なので数えない。
     * 基準に入っていない（区画を数えられる）プロセスの書き換えた区画の合計は「基準なし」として別に持つ（下限は効かない。[FullSaveRule]）。
     * [excluded]（この写しで落とすプロセス）は書かないので、どの量にも数えない（#1274。毎回基準なしになるので、数えると毎周期が全体になりうる）。
     * 区画の表をなめるのはプロセスごとに1回（[FullSaveRule] はこの合計だけで決める）
     */
    private fun changedChunksLocked(ref: BaseRef, excluded: Collection<Int> = emptyList()): ChangedChunks {
        var changed = 0L
        var total = 0L
        var unbased = 0L
        for (rt in runtimes.values) {
            if (rt.process.state.isTerminal || rt.process.pid in excluded) continue
            val instance = rt.instances.firstOrNull() ?: continue
            val counts = instance.memoryChunkCounts() ?: continue
            if (MemoryBase.matches(rt.memoryBase, ref, instance)) {
                changed += counts.changed
            } else {
                changed += counts.written
                unbased += counts.written
            }
            total += counts.written
        }
        return ChangedChunks(changed, total, unbased)
    }

    /** 差分の写しで書く量（[changedChunksLocked]）。区画の数 */
    internal class ChangedChunks(val changed: Long, val total: Long, val unbased: Long = 0) {
        override fun toString(): String = "ChangedChunks(changed=$changed, total=$total, unbased=$unbased)"
    }

    /** [deltaBase] を基準にしたときの [changedChunksLocked]（テスト用。#668 の測定） */
    internal fun changedChunks(deltaBase: DeltaBase): ChangedChunks =
        lock.withLockValue { changedChunksLocked(BaseRef(deltaBase.id, deltaBase.generation)) }

    /**
     * 置き場が [copy] の写しを [id] の世代 [generation] として書けた（#83）。全体の写しで冷えた起動でなければ、その写しで
     * 全体の形（`FULL_AND_TRACK`）で取ったプロセスのうち、今も同じインスタンスのものの基準をこの世代にする。
     * この写しで読み取り専用に戻したほかのプロセスは基準なしにする
     */
    private fun commitCapture(copy: KernelStateCopy, id: java.util.UUID, generation: Long) = lock.withLockValue {
        if (!copy.fullSave || !copy.commitable) return@withLockValue
        val ref = BaseRef(id, generation)
        for ((pid, rt) in runtimes) {
            val base = rt.memoryBase as? MemoryBase.Pending ?: continue
            if (base.token != copy.token) continue
            val tracked = copy.abiCaptures[pid]?.trackedFull == true
            rt.memoryBase = if (tracked && rt.instances.firstOrNull() === base.instance) {
                MemoryBase.Committed(ref, base.instance)
            } else {
                MemoryBase.None
            }
        }
    }

    /**
     * 写しの中身を取る（#82 の 11. ②。カーネルロックの中）: 生きているプロセスのホスト側の処理の待ちを外し、ABI 層の写しを取り
     * （取れなければ写しの中で殺し、[stopped] に足す）、`/tmp` の写しと、開いたファイルの FS の中のパスを取る
     */
    private fun captureContentLocked(copy: KernelStateCopy, stopped: CaptureStops) {
        val live = kernel.processes.all().filter { copy.processes[it.pid]?.state?.isTerminal == false }.map { it.pid }
        for (pid in live) copy.dropHostWaitsInCopy(pid)
        for (pid in live) {
            if (copy.processes[pid]?.state?.isTerminal != false) continue
            val rt = runtimes[pid]
            val driver = rt?.driver as? SnapshotCapableDriver
            // インスタンスの状態の取り方（#83）: 差分なら基準に入っているものだけ変わった区画、全体なら追えるものは追い始める
            val instance = rt?.instances?.firstOrNull()
            val delta = copy.deltaBase
            val mode = when {
                rt == null || instance == null -> StateCaptureMode.FULL
                delta != null -> if (MemoryBase.matches(rt.memoryBase, BaseRef(delta.id, delta.generation), instance)) {
                    StateCaptureMode.CHANGED
                } else {
                    StateCaptureMode.FULL
                }
                instance.tracksChanges -> StateCaptureMode.FULL_AND_TRACK
                else -> StateCaptureMode.FULL
            }
            var failure: Exception? = null
            val payload = if (rt == null || driver == null) {
                null
            } else {
                try {
                    driver.capturePayload(rt, mode)
                } catch (e: Exception) {
                    failure = e
                    null
                }
            }
            if (payload == null || driver == null) {
                val cause = failure
                if (cause != null) stopped.failed += pid to cause else stopped.blocked += "pid $pid（状態を取り出せない）"
                copy.killInCopy(pid)
                if (copy.coldBootReason != ColdBootReason.NONE) return
            } else {
                copy.putAbi(pid, driver.abiLayer, driver.abiLayerVersion, payload, mode == StateCaptureMode.FULL_AND_TRACK, rt!!.program.savedModule)
                // 全体の写しでは、追い始めたものは置き場が書けるのを待つ。ほかは基準なし（差分の写しでは変えない）
                if (copy.fullSave) {
                    rt.memoryBase = if (mode == StateCaptureMode.FULL_AND_TRACK && instance != null) {
                        MemoryBase.Pending(copy.token, instance)
                    } else {
                        MemoryBase.None
                    }
                }
            }
        }
        for (entry in kernel.mounts.entries) {
            if (entry.source != MachineLimits.TMP_SOURCE) continue
            val fs = vfs.fileSystemLocked(entry.id) as? TmpFileSystem ?: continue
            fs.snapshot()?.let { copy.putTmpfs(entry.id, it) }
        }
        copy.objects.forEachObject { obj ->
            if (obj is OpenFile && obj.mountId != 0) vfs.pathHintLocked(obj)?.let { copy.putFilePath(obj.id, it) }
        }
    }


    /** 最後に受け付けた [boot] の設定（[reboot] と、[MachineHost.onRebootRequested] の既定の実装が使う）。まだなければ `null` */
    public val lastBootConfig: BootConfig? get() = lastBootConfigValue

    /**
     * 起動する（#49）。どのスレッドから呼んでもよい。待たずに返す（ディスクを探し、`/sbin/init` を読み込むのは起動用のスレッド `KiBi-boot-*`。#350）。
     *
     * 起動部品がない・起動ディスクがない・init がない・動かせないときは、コンソールにメッセージを書いて
     * [MachineHost.onBootFailed] で知らせ、マシンは [MachineState.STOPPED] のまま。init を作れたら [MachineState.RUNNING] になる。
     * init が自分で終わったら、ほかのプロセスもすべて止めて [MachineState.STOPPED] にする（自動では再起動しない）。
     *
     * @return 受け付けたら `true`。[MachineState.STOPPED] でない、起動の途中、スケジューラが閉じているなら `false`
     */
    public fun boot(config: BootConfig): Boolean {
        lock.lock()
        try {
            if (scheduler.isClosed || stateValue != MachineState.STOPPED || bootingValue) return false
            // 復元の途中・冷えた起動待ちは断る（冷えた起動は coldBootAfterRestore。#85）
            if (restoreHandle != null || coldBootPending) return false
            bootingValue = true
            bootCancelled = false
            bootCancelSignal = CompletableFuture()
            rebootRequested = false
            rebootNotified = false
            rebootDueTick = 0L
            pendingRebootRanTicks = -1L
            initStartTick = -1L
            lastBootConfigValue = config
            // 段の印と同じ区間で、この起動が頼るディスクを今の表にする（#56）
            beginPhaseDisksLocked()
        } finally {
            lock.unlock()
        }
        scheduler.bootExecutor.execute { BootSequence(this, config).run() }
        return true
    }

    /**
     * 保存データから戻す（#85、ADR 0085）。どのスレッドから呼んでもよい。待たずに返す（読み・復号・モジュールの読み込み・
     * インスタンスの作り直しは起動用のスレッド）。受け付けたらマシンを [quiesce] で止め（[isRestoring]）、終わったら
     * [RestoreRequest.listener] に結果を知らせる（メインスレッドで、通知の列から）。知らせが返った後に止めるのをやめる。
     *
     * - 戻せたら [MachineState.RUNNING] にして [RestoreOutcome.RESTORED]（`StateChanged` は知らせの前に届く）
     * - 戻せなかったら（カーネルの表は空のまま）[RestoreOutcome.COLD_BOOT]。受け手は [coldBootAfterRestore] で冷えた起動を始める
     *   （受け手がなければマシンが自分で始める）。その間 [boot] は断る
     * - `stop()`・`close()` で取り消したら [RestoreOutcome.CANCELLED]（マシンは STOPPED のまま）。冷えた起動待ちになった後、
     *   知らせを配る前に取り消したときも CANCELLED（知らせは復元1回につき1回。#576）
     * - 表に入れる途中で失敗したら、カーネルの不整合として [MachineState.CRASHED] にし、知らせは送らない
     *   （前段で作ったものは起動用スレッドで返す）
     *
     * @return 受け付けたら `true`。[MachineState.STOPPED] でない、起動・復元の途中、一度でも動いた（表が空でない）、
     *   このマシンで復元を一度取り消した（#576）、スケジューラが閉じているなら `false`
     */
    public fun restore(request: RestoreRequest): Boolean {
        lock.lock()
        try {
            if (scheduler.isClosed || closedValue || stateValue != MachineState.STOPPED || bootingValue) return false
            if (restoreHandle != null || coldBootPending || rebootRequested || rebootNotified) return false
            // 取り消した後は受け付けない（取り消された古い前段が、まだ起動用スレッドで走っているかもしれない。#576）
            if (restoreCancelled) return false
            if (kernel.processes.size != 0 || kernel.mounts.entries.isNotEmpty() || kernel.consoleTtyId != 0 || runtimes.isNotEmpty()) return false
            restoringValue = true
            restoreCancelSignal = CompletableFuture()
            beginPhaseDisksLocked()
            restoreRequest = request
            restoreHandle = quiesce()
            lastBootConfigValue = request.bootConfig
        } finally {
            lock.unlock()
        }
        try {
            scheduler.bootExecutor.execute { MachineRestore(this, request).run() }
        } catch (e: RejectedExecutionException) {
            // スケジューラが閉じた: 取り消しと同じにする
            stop()
        }
        return true
    }

    /**
     * 復元が [RestoreOutcome.COLD_BOOT] で終わったマシンの、冷えた起動を始める（#85）。[RestoreRequest.bootConfig] で [boot] と同じことをする。
     * 冷えた起動待ちでない・取り消された・スケジューラが閉じているなら何もせず `false`。どのスレッドから呼んでもよい
     */
    public fun coldBootAfterRestore(): Boolean {
        val config: BootConfig
        lock.lock()
        try {
            if (!coldBootPending) return false
            coldBootPending = false
            val notice = coldBootNotice
            coldBootNotice = null
            config = lastBootConfigValue ?: return false
            if (scheduler.isClosed || closedValue || stateValue != MachineState.STOPPED || bootingValue) return false
            bootingValue = true
            bootCancelled = false
            bootCancelSignal = CompletableFuture()
            rebootRequested = false
            rebootNotified = false
            rebootDueTick = 0L
            pendingRebootRanTicks = -1L
            initStartTick = -1L
            beginPhaseDisksLocked()
            // 起動のメッセージより前に、通知の列で受け手（この関数を呼ぶ知らせ）より後ろに並べる（#86）
            if (notice != null) writeConsoleLine(notice)
        } finally {
            lock.unlock()
        }
        closeRestoreHandle()
        scheduler.bootExecutor.execute { BootSequence(this, config).run() }
        return true
    }

    /**
     * 保存元がないままの冷えた起動（[pro.ikili.kibicomputers.core.computer.ComputerCase.startRestore]。#1221）の理由を、[boot] の前に
     * コンソールに書く（#1197。保存元から戻せなかったときの冷えた起動は [restoreFellBack] が同じ文言を書く）。どのスレッドから呼んでもよい
     */
    public fun noteColdBoot(cause: ColdBootCause) {
        writeConsoleLine(cause.consoleNotice)
    }

    /** 復元の [quiesce] を閉じる（まだ閉じていなければ）。どのスレッドから呼んでもよい */
    private fun closeRestoreHandle() {
        val handle = lock.withLockValue { restoreHandle.also { restoreHandle = null } }
        handle?.close()
    }

    /**
     * 後段（#85）: 前段の [prepared] を表に入れる（起動用のスレッドから）。
     *
     * @return [prepared] の持ち主がカーネルに移ったら `true`。取り消されていた・入れる途中で失敗したら `false` で、
     *   呼び手がロックの外で [PreparedRestore.discard] する（#576）。途中で失敗したときは、カーネルの不整合として CRASHED にする。
     *   表に入れ終えたもの（インスタンス・つないだファイルシステム）は [stopLocked] が先に閉じるが、discard で重ねて閉じても何も起きない
     *   （どの位置で失敗しても、`runtimes` に入らなかったインスタンス・表のプロセスが持ったままの `/tmp` の RAM・ディスクのリースが返る）。
     *   `runtimes` に入れる前の表のプロセスは、[stopLocked] が `runtimes` のプロセスを終えた後に KILLED にする
     *   （[endUnadoptedRestoredProcessesLocked]。[awaitTermination] が返り、`/tmp` も [stopLocked] の中で外れる。#671）
     */
    internal fun completeRestore(prepared: PreparedRestore): Boolean = lock.withLockValue {
        if (!restoringValue || restoreCancelled || scheduler.isClosed) return@withLockValue false
        val jump = try {
            installRestoredLocked(prepared)
        } catch (t: Throwable) {
            // 後段に入った後の失敗は、前段の失敗（restoreFellBack。表が空のはず）に流さない: 先に印を下ろす
            restoringValue = false
            val fatal = t is VirtualMachineError && t !is StackOverflowError
            if (!fatal) LOG.log(System.Logger.Level.ERROR, GuestLogLimiter.oneLine("マシン $id を表に戻す途中で失敗した: $t"))
            // runtimes に入れる前の表のプロセスは stopLocked が止めないので、stopLocked が runtimes のプロセスを終えた後に終わった状態にする（#671）
            endUnadoptedOnStop = true
            try {
                inconsistencyLocked("保存データを表に戻せない: $t")
            } finally {
                endUnadoptedOnStop = false
            }
            // stopLocked が終えているはずだが、どの経路でも登録が残らないように重ねて終える（#587）
            restoreCancelSignal.complete(Unit)
            if (fatal) throw t
            return@withLockValue false
        }
        restoringValue = false
        // 戻したプロセスも、exec したものと同じく数える（#931。サーバーの立て直しの後も、どの台かの手がかりが 0 にならないように）
        for ((rt, _) in prepared.runtimes) noteProcessProgramLocked(rt.program, rt.pid, restored = true)
        // 前段が終わった: 取り消しの登録を外す（待っている読み込みはないので、登録は何もしない。#587）
        restoreCancelSignal.complete(Unit)
        // 段の予約を外す（戻したマウントの持ち主はカーネルに移った）。戻した表にある挿し込みは自動マウントしない（#56）。
        // 途中で抜かれて予約が外れていれば何もしない（そのとき disksChanged はもう true を返している）
        for (claim in prepared.claims) {
            if (claim.generation == runGeneration) markHandledLocked(claim)
            releaseLocked(claim)
        }
        setStateLocked(MachineState.RUNNING, null)
        // 戻した init は、ここから動いたと数える（起動ループの抑止。#635）
        initStartTick = scheduler.now
        // 「保存から戻った」を知らせる（#87、ADR 0087）。索引と待ちを戻した後なので、戻したキューに届き、待っているプロセスが起きる。
        // 起きたプロセスは、この復元の quiesce が閉じる（受け手が返る）まで割り当てられない。受け手より前に入れるので、受け手の中で
        // つなぎ直したデバイスのイベントや tty-resize より先に並ぶ
        val values = listOf(EventValue.Integer(jump.realtimeNanos), EventValue.Integer(jump.worldTicks))
        restoredEventQueues = kernel.events.post(KernelEvent(RestoreEvents.TYPE, RestoreEvents.SOURCE, values), kernel.objects, wakeSink)
        // 前段で開けずに表から落としたマウントを知らせる（#56。保存したときの位置で1回だけ。失敗・取り消し・冷えた起動では出さない）
        for ((diskId, point) in prepared.droppedDisks) postDiskEventLocked(DiskEvents.REMOVED, diskId, point)
        postRestoreFinishedLocked(RestoreOutcome.RESTORED, null)
        // 写しの TTY に残っていた出力を配る印を付け直す（印は写しに入らない。#1286）。付けないと、次に誰かが書くまで画面に出ず、
        // TTY が満杯で書き込みを待つプロセスは起きない。受け手（画面をつなぐ）より後ろに並べる
        if (((kernel.objects[kernel.consoleTtyId] as? Tty)?.outputAvailable ?: 0) > 0) markConsoleDirty()
        // 写しの中で殺したプロセスを知らせる（#86、ADR 0086）。受け手（画面をつなぐ）より後ろに並べるので、つないだ画面に出る
        noticeKilledOnSaveLocked(prepared.killedPids)
        true
    }

    /**
     * 写しの中で殺したプロセス [pids]（`KILLED` 節）を、1つずつコンソールに書く（#86、ADR 0086。カーネルロックの中、[completeRestore] から）。
     * 名前は戻した表から引く（殺したものはゾンビとして残る）。表にない（刈り取られた）・KILLED でない（pid の使い回し）なら `pid n`。
     * 書くのは [MAX_KILLED_NOTICES] 行までで、残りは数だけ1行にまとめる
     */
    private fun noticeKilledOnSaveLocked(pids: List<Int>) {
        if (pids.isEmpty()) return
        for (pid in pids.take(MAX_KILLED_NOTICES)) {
            val process = kernel.processes[pid]?.takeIf { it.state == ProcessState.KILLED }
            val label = if (process == null) "pid $pid" else processLabel(process)
            writeConsoleLine("kibi: $label was killed: could not be saved")
        }
        val more = pids.size - MAX_KILLED_NOTICES
        if (more > 0) writeConsoleLine("kibi: $more more ${if (more == 1) "process was" else "processes were"} killed: could not be saved")
    }

    /**
     * 後段の失敗（[completeRestore]）で、表にあるのに `runtimes` に入っていない、終わっていないプロセスを KILLED にする（#671。カーネルロックの中）。
     * [stopLocked] は `runtimes` のプロセスしか止めないので、これがないと [awaitTermination] が返らず、表と `runtimes` が食い違ったまま残る。
     *
     * [stopLocked] が `runtimes` のプロセスをすべて終えた**後**に呼ぶ（[endUnadoptedOnStop]）。先に KILLED にすると、採用済みの親の終わり
     * （[ProcessRunner.finishLocked] の終わりの記録・fd を閉じたときの付け替え）が、終わった未採用の子を `reapLocked` で表から外し、
     * `ProcessObject` の参照を返してしまうため。後なら、その時点で未採用の子は終わっていないので、親なしに付け替えられるだけで表に残る。
     *
     * 半端な表は巻き戻さない（ADR 0085）: 表から外さず、状態と待ちを書き換えるだけ。fd・オブジェクト・待ちの登録には触らない
     * （オブジェクトの表は途中まで戻っているかもしれず、返すと投げたり [PreparedRestore.discard] と二重に返したりしうる。
     * 前段で作ったものは discard が、`/tmp` は [stopLocked] の [checkAllDoneLocked] が返す）。投げる操作はしない。
     * 親への知らせ・コンソールへの書き込みもしない（台は CRASHED になり、ケースが外す）。
     * 場所を後段の失敗に限るのは、spawn の途中（表に足した後、`runtimes` に足す前）のプロセスを巻き込まないため。
     *
     * 終わりの記録（`ExitBookkeeping.recordExit`・[ProcessRunner.finishLocked]）を通さないので、ここで KILLED にしたプロセスについては、
     * 表の次の不変条件が崩れたまま残る（ADR 0085 の追記（#696））:
     * - `ProcessObject.status` は `null` のまま（`EXITED` の待ちも起こさない）。終了コード・`termSignal` も入れない
     * - 親がいない・親が終わっているものも、親のないゾンビの並び（`orphanZombies`）に入れない。そのため古い順の刈り取りにもかからない
     * - 親に知らせない（`pendingChildExits`・`CHILD_EXITED`）。子の付け替えも、子のゾンビの刈り取りもしない。
     *   採用済みの子と未採用の親が混ざる場合（pid の使い回しで、子の pid が親より小さい）、子は先に終わって親付きのゾンビになり、
     *   終わった親を指したまま表に残る（上限の数えにも入ったまま）
     * - init でも `kernel.initPid` を下ろさない（[onProcessFinishedLocked] を通らない）
     * - fd・一時的なタイマー（`waitTimers`）・オブジェクトの参照を返さない（わざと。上のとおり）
     *
     * 台は CRASHED のまま使い続けない: [boot]・[reboot] は断り、ケースは CRASHED の知らせでマシンを外して閉じる。
     * 保存もしない（[captureCopy] は CRASHED の台を断る。#698）ので、崩れた表が置き場に書かれることはない
     */
    private fun endUnadoptedRestoredProcessesLocked() {
        for (process in kernel.processes.all()) {
            if (process.state.isTerminal || runtimes.containsKey(process.pid)) continue
            kernel.processes.finish(process, ProcessState.KILLED)
            process.wait = null
        }
    }

    /**
     * 後段の失敗の [stopLocked] の間だけ立てる（[completeRestore]。カーネルロックの中）。立っていれば、[stopLocked] は `runtimes` のプロセスを終えた後に
     * [endUnadoptedRestoredProcessesLocked] を呼ぶ（#671）
     */
    private var endUnadoptedOnStop = false

    /**
     * 前段から（#85）: 戻せなかったので冷えた起動待ちにして知らせる（取り消されていたら何もしない）。
     * [reason] が [ColdBootReason.INIT_KILLED]（写しの中で init を殺した）なら、冷えた起動の前にそうコンソールに書く（#86、ADR 0086）。
     * [discardSaves] は [coldBootDiscardsSaves]
     */
    internal fun restoreFellBack(
        cause: ColdBootCause,
        reason: ColdBootReason? = null,
        discardSaves: Boolean = false,
    ): Unit = lock.withLockValue {
        if (!restoringValue || restoreCancelled) return@withLockValue
        restoringValue = false
        coldBootPending = true
        coldBootDiscardsSaves = discardSaves
        // 理由は画面にも書く（#1197）。init を殺した写しは、より具体的な文言にする（ADR 0086）
        coldBootNotice = if (reason == ColdBootReason.INIT_KILLED) INIT_KILLED_NOTICE else cause.consoleNotice
        // 前段が終わった: 取り消しの登録を外す（#587）
        restoreCancelSignal.complete(Unit)
        postRestoreFinishedLocked(RestoreOutcome.COLD_BOOT, cause)
    }

    /**
     * 復元の終わりを、通知の列に積む（カーネルロックの中）。配るときに受け手を呼び（受け手がなく COLD_BOOT なら冷えた起動を始め）、
     * その後で、この復元の [quiesce] がまだ同じなら閉じる（取り消しでは、閉じるのは [stopLocked]）
     */
    private fun postRestoreFinishedLocked(outcome: RestoreOutcome, cause: ColdBootCause?) {
        val request = restoreRequest ?: return
        val handle = restoreHandle
        postNotification(
            HostNotification.Callback {
                // 冷えた起動待ちのまま、配る前に取り消された（stopLocked は CANCELLED を積まない）: 取り消しとして配る（#576。1回だけ届く）。
                // 戻した後に止めた RESTORED は替えない（戻したことに変わりない）
                val cancelled = outcome == RestoreOutcome.COLD_BOOT && restoreCancelled
                val delivered = if (cancelled) RestoreOutcome.CANCELLED else outcome
                val deliveredCause = if (cancelled) null else cause
                try {
                    val listener = request.listener
                    if (listener != null) {
                        safely(HostFailureKind.RESTORE_LISTENER) { listener.onRestoreFinished(this, delivered, deliveredCause) }
                    } else if (delivered == RestoreOutcome.COLD_BOOT) {
                        coldBootAfterRestore()
                    }
                } finally {
                    if (delivered != RestoreOutcome.CANCELLED && handle != null) {
                        val close = lock.withLockValue {
                            if (restoreHandle === handle) {
                                restoreHandle = null
                                true
                            } else {
                                false
                            }
                        }
                        if (close) {
                            handle.close()
                            // 保存した表にない挿さっているディスクを、戻した後にマウントする（#56）
                            if (delivered == RestoreOutcome.RESTORED) lock.withLockValue { scheduleAutoMount() }
                        }
                    }
                }
            },
        )
    }

    /**
     * 前段で作ったものを表に入れ、実行時の部分を作る（#85、ADR 0085。カーネルロックの中）。表は空のはず。
     * プロセスの割り当ては、復元の [quiesce] を閉じるまで止まっている。時計の飛び（[restoreClocks] の結果）を返す（`restored` イベントの値。#87）
     */
    private fun installRestoredLocked(prepared: PreparedRestore): TimeJump {
        val d = prepared.decoded.kernel
        check(kernel.processes.size == 0 && kernel.mounts.entries.isEmpty() && kernel.consoleTtyId == 0 && runtimes.isEmpty()) {
            "空でない表には戻さない"
        }
        kernel.processes.restore(d.processes.all().toList(), d.processes.orphanZombies.toList(), d.processes.nextPid)
        kernel.objects.restoreFrom(d.objects)
        kernel.events.restoreIndex(d.events.index())
        // 前段で開けなかったマウント（#56）は表に入れない（指す開いたファイルは IO になる。ADR 0051）
        kernel.mounts.restore(d.mounts.entries.filter { it.id !in prepared.droppedMountIds }, d.mounts.nextMountId)
        for ((mountId, fs) in prepared.fileSystems) vfs.attach(mountId, fs)
        kernel.fuel = minOf(d.fuel, config.fuelPerTick)
        kernel.consoleTtyId = d.consoleTtyId
        kernel.initPid = d.initPid
        val jump = restoreClocks(d.clocks)
        scheduler.hooks.duringRestoreInstall?.invoke(this)
        for ((rt, instance) in prepared.runtimes) {
            val process = kernel.processes[rt.pid]
            check(process != null && process === rt.process) { "pid ${rt.pid} のプロセスが表と違う" }
            runtimes[rt.pid] = rt
            if (instance != null) runner.adoptRestoredInstanceLocked(rt, instance)
            scheduler.hooks.afterRestoreAdopt?.invoke(this, rt.pid)
        }
        for ((rt, _) in prepared.runtimes) {
            val process = rt.process
            val wake = process.pid in d.wakeOnRestore
            when (process.state) {
                ProcessState.CREATED -> cpu.enqueueThreadless(rt)
                ProcessState.WAITING_EVENT -> {
                    val keys = process.wait.orEmpty()
                    if (keys.isNotEmpty()) registerRestoredWaitLocked(rt, keys)
                    if (wake || keys.isEmpty()) rt.restoreWake = true
                    val ready = rt.waitSet?.let { kernel.readyKeys(it, rt.pid) }.orEmpty()
                    if (rt.restoreWake || ready.isNotEmpty()) scheduleThreadlessLocked(rt)
                }
                ProcessState.RUNNABLE -> {
                    val keys = process.wait
                    if (!keys.isNullOrEmpty()) registerRestoredWaitLocked(rt, keys)
                    if (wake || (keys != null && keys.isEmpty())) rt.restoreWake = true
                    // 燃料をもらってから続ける（燃料待ちの列から。quiesce を閉じるまでは割り当てない）
                    rt.fuelWaitThreadless = true
                    rt.fuelReady = false
                    addFuelWaiterLocked(rt)
                }
                else -> throw IllegalStateException("pid ${process.pid} の状態 ${process.state} は戻せない")
            }
        }
        return jump
    }

    private fun registerRestoredWaitLocked(rt: ProcessRuntime, keys: List<WaitKey>) {
        val waiter = ProcessWaiter { scheduleThreadlessLocked(rt) }
        rt.waitSet = WaitSet.register(registry, kernel.objects, keys, waiter)
    }

    /**
     * 戻したマシンの、まだ実行していないデバイスの呼び出し（[PendingDeviceCall.State.Queued]）を実行に回し直す（#85。メインスレッドから、
     * デバイスをつないだ後）。カーネルロックを持たずに呼ぶ。回した数を返す
     */
    internal fun redispatchRestoredDeviceCalls(): Int {
        val queued = lock.withLockValue {
            val owners = HashMap<Int, Int>()
            for (process in kernel.processes.all().sortedBy { it.pid }) {
                if (process.state.isTerminal) continue
                for (entry in process.handles.entries().values) owners.putIfAbsent(entry.objectId, process.pid)
            }
            val list = ArrayList<Pair<Int, PendingDeviceCall>>()
            kernel.objects.forEachObject { obj ->
                if (obj is PendingDeviceCall && obj.state is PendingDeviceCall.State.Queued && obj.id !in pendingDeviceCalls) {
                    val pid = owners[obj.id] ?: return@forEachObject
                    list += pid to obj
                }
            }
            list
        }
        for ((pid, obj) in queued) dispatchPendingDeviceCall(pid, obj)
        return queued.size
    }

    /**
     * 再起動する（#49）。動いていれば [stop] と同じく止め、プロセスがすべて終わって [MachineState.STOPPED] になったら、
     * 次の `tick()` 以降に [MachineHost.onRebootRequested] を呼ぶ（通知にもサーバー全体の予算があり、混んでいれば後の tick。既定の実装は [lastBootConfig] で [boot] する）。
     * 起動の途中なら、それを取り消してから同じようにする。どのスレッドから呼んでもよい。待たずに返す。
     * 求めた後に [stop] すると、再起動を取り消す。
     *
     * 短い間に繰り返すと、止まった後、[MachineHost.onRebootRequested] を呼ぶまで待つ（起動ループの抑止。#635、ADR 0635。
     * [RebootBackoff]）。待つ間も再起動の途中（[isRebootPending]）で、受け付けたことは変わらない
     *
     * @return 受け付けたら `true`。一度も [boot] していない、[MachineState.CRASHED]、スケジューラが閉じているなら `false`
     */
    public fun reboot(): Boolean {
        lock.lock()
        try {
            if (lastBootConfigValue == null || scheduler.isClosed || stateValue == MachineState.CRASHED) return false
            // この起動で init が動いた時間を、求めを受け付けたときに数える（重ねて呼んだ分は数え直さない。#635）
            if (!rebootRequested && !rebootNotified) {
                val start = initStartTick
                pendingRebootRanTicks = if (start >= 0 && stateValue == MachineState.RUNNING && !bootingValue) scheduler.now - start else 0L
            }
            rebootRequested = true
            stopLocked(null)
            maybePostRebootLocked()
            return true
        } finally {
            lock.unlock()
        }
    }

    /**
     * 停止の印を立て、プロセスのスレッドに割り込んで、待たずに返す。どのスレッドから呼んでもよい
     * （メインスレッド、`onStateChanged` の中、そのマシンのプロセスのホスト関数の中も含む）。2回呼んでもよい。
     * 起動の途中なら取り消し、求めた再起動（[reboot]）も取り消す。
     */
    public fun stop() {
        lock.lock()
        try {
            rebootRequested = false
            rebootNotified = false
            rebootDueTick = 0L
            pendingRebootRanTicks = -1L
            // 止めたら借りを返す（電源を切った・ゲストの shutdown。#635）
            rebootDebtTicks = 0L
            stopLocked(null)
        } finally {
            lock.unlock()
        }
    }

    /**
     * プロセスのスレッドがすべて終わるまで待つ。終わったら `true`。
     *
     * @throws IllegalStateException カーネルのスレッドから呼んだ
     */
    @Throws(InterruptedException::class)
    public fun awaitTermination(timeoutMillis: Long): Boolean {
        check(!KernelThread.isCurrent()) { "カーネルのスレッドからは呼べない" }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtLeast(0))
        val threads: List<Thread>
        lock.lockInterruptibly()
        try {
            while (kernel.processes.liveCount() > 0 || registeredThreads > 0) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return false
                terminated.awaitNanos(remaining)
            }
            threads = runtimes.values.mapNotNull { it.dedicatedThread } + retiredThreads
        } finally {
            lock.unlock()
        }
        for (t in threads) {
            t.join(TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1))
            if (t.isAlive) return false
        }
        return true
    }

    /** `stop()` してスケジューラから外す。待たずに返す */
    override fun close() {
        stop()
        lock.withLockValue {
            closedValue = true
            timers.cancelAll()
            // 表に残るプロセス（ゾンビ・止まり切っていないもの）の命令の列の勘定を返す（#1164。stop で kill 済みなので、この後に数えるものはない）
            for (rt in runtimes.values) runner.releaseRetainedCode(rt)
        }
        scheduler.removeMachine(this)
    }

    override fun toString(): String = "Machine($id, $stateValue)"

    // ---- カーネルの内部 ----

    /**
     * プロセスを作る（#45・#49 が使う）。Process を `CREATED` で表に足し、型に応じて専用スレッドを作る（BLOCKING）か、
     * CPU の待ち行列に入れる（WAIT_POINT）。インスタンスはここでは作らない。カーネルロックを自分で取る。
     * 作業ディレクトリ（[SpawnOptions.cwd]）か preopen（[StdioSource.Directory]）を指定するときは、VFS をロックの外で使うので、
     * カーネルロックを持たずに呼ぶ（持っていれば [IllegalStateException]。#52）。
     *
     * 引数・環境変数・作業ディレクトリ・fd は [options] で決める（[SpawnOptions]）。どれも表を変える前に確かめ、
     * 失敗したら何も変えない。表に足した後で失敗したとき（内部エラー。メモリ不足など）も、足した分（表・オブジェクト・fd・
     * 実行時の部分・ブロッキング型の枠・init の pid）を同じロックの中で巻き戻し、例外をそのまま投げる（#629）。
     * 割り当てた pid と、ついでに刈り取った親のないゾンビは戻さない。
     *
     * @param parentPid 0 は親なし（init）。0 以外は、表にある、終わっていないプロセスの pid でなければ [IllegalArgumentException]
     * @param asInit 起動の手順（#49）が init を作る。起動が取り消されていれば [BootCancelledException]。作れたら init として覚え、起動の手順を終える
     * @return 割り当てた pid
     * @throws IllegalArgumentException 燃料を計測しないモジュールで `allowUnmetered` が `false`、または親がない・終わっている
     * @throws FsException 引数・環境変数が正しくない（`INVAL`）・大きすぎる（`TOOBIG`）、作業ディレクトリがない（`NOENT`）・
     *   ディレクトリでない（`NOTDIR`）、渡す fd が開いていない・範囲外（`BADF`）、preopen（[StdioSource.Directory]）の
     *   ディレクトリがない（`NOENT`）・ディレクトリでない（`NOTDIR`）、前景を渡す fd（[SpawnGroup.NewForeground]）が開いていない（`BADF`）・
     *   TTY でない（`NOTTY`）、入るグループ（[SpawnGroup.Join]）に誰もいない（`SRCH`）
     * @throws ResourceLimitException プロセスの上限・ブロッキング型の上限を超えた
     * @throws IllegalStateException マシンが STOPPING・CRASHED、またはスケジューラが閉じている
     */
    @Throws(FsException::class)
    internal fun spawn(
        program: Program,
        driver: ProcessDriver,
        options: SpawnOptions = SpawnOptions(),
        parentPid: Int = 0,
        asInit: Boolean = false,
    ): Int = spawnInternal(program, driver, options, parentPid, asInit, withHandle = false).pid

    /**
     * [spawn] と同じだが、子の `ProcessObject` を指す fd（読む権利だけ）を親 [parentPid] の fd 表に入れ、子の pid と一緒に返す
     * （`kibi:process` の `[static]process.spawn`。#74、ADR 0074）。fd は子を表に足すのと同じカーネルロックの中で入れるので、
     * 子は fd が入る前に動き出さない。親の fd 表が満杯なら、子を作らずに `MFILE`。[parentPid] は 0 にできない。
     * [place] を渡したら、fd 表ではなくそこに入れる（p2 の `process` のハンドル。#685。返す [ProcessHandle.fd] はその番号）
     */
    @Throws(FsException::class)
    internal fun spawnWithHandle(
        program: Program,
        driver: ProcessDriver,
        options: SpawnOptions,
        parentPid: Int,
        place: HandlePlacement? = null,
    ): ProcessHandle {
        require(parentPid != 0) { "親のないプロセスにはハンドルを返せない" }
        return spawnInternal(program, driver, options, parentPid, asInit = false, withHandle = true, place = place)
    }

    @Throws(FsException::class)
    private fun spawnInternal(
        program: Program,
        driver: ProcessDriver,
        options: SpawnOptions,
        parentPid: Int,
        asInit: Boolean,
        withHandle: Boolean,
        place: HandlePlacement? = null,
    ): ProcessHandle {
        val paths = resolveSpawnPaths(options, parentPid)
        lock.lock()
        try {
            // 起動の init: 取り消されていれば作らない（stop() と取り違えないよう、表を変えるのと同じロックの中で確かめる）
            if (asInit && (!bootingValue || bootCancelled)) throw BootCancelledException()
            check(!scheduler.isClosed) { "スケジューラは閉じている" }
            check(stateValue != MachineState.STOPPING && stateValue != MachineState.CRASHED) { "マシンは $stateValue" }
            val metered = program.isFuelMetered
            require(metered || options.allowUnmetered) { "燃料を計測しないモジュールはプロセスにできない" }
            val parent = parentLocked(parentPid)
            if (kernel.processes.limitedCount() >= config.maxProcesses) throw ResourceLimitException("プロセスの数が上限（${config.maxProcesses}）")
            // init は断らない（原則 4）。復元はここを通らない
            if (!asInit) checkModuleRoomLocked(program)
            val env = options.env ?: parent?.env ?: emptyMap()
            ProcessArgs.check(options.args, env)
            // 前もって決めた作業ディレクトリ・preopen は、親の作業ディレクトリが同じときだけ使う（親の cwd を変えるのは親自身のスレッドだけ）
            if (paths != null && (parent?.cwd ?: VfsPath.ROOT) != paths.base) fsError(Errno.AGAIN, "親の作業ディレクトリが変わった")
            val cwd = paths?.cwd ?: (parent?.cwd ?: VfsPath.ROOT)
            val fdEntries = resolveFdsLocked(options, parent, paths)
            val foregroundTty = (options.group as? SpawnGroup.NewForeground)?.let { foregroundTtyLocked(parent, it.fd) }
            checkJoinLocked(options.group)
            // 親に返すハンドルの空きは、表を変える前に確かめる（子を作ってから MFILE で断らない）
            val handlePlace = if (withHandle) place ?: FdPlacement(checkNotNull(parent), kernel.objects, wakeSink) else null
            handlePlace?.checkRoomLocked()
            val kind = driver.kind
            // ブロッキング型は専用スレッドを持ち続けるので、スレッドを持つ待ちの枠（#1266）を作るときに取る。
            // 取った組を控え、終わり・巻き戻しでその組へ返す
            val reserved = if (kind == ProcessKind.BLOCKING) fairShareGroup else null
            if (reserved != null) {
                acquireThreadHoldLocked(reserved)?.let {
                    throw ResourceLimitException("ブロッキング型のプロセスの数が上限（${it.stage.label} の上限 ${it.limit}）")
                }
            }
            // ここから引き返せない点（スレッドを動かす・待ち行列に積む）までに例外が出たら、足した分を巻き戻して投げ直す（#629）。
            // どこまで進んだかを覚えておき、進んだ分だけ戻す（rollbackSpawnLocked）。成功の道筋では何も作らない
            val prevInitPid = kernel.initPid
            var process: Process? = null
            var handleRetained = false
            var handleFd = -1
            var rt: ProcessRuntime? = null
            var thread: KernelThread? = null
            var enqueued = false
            try {
                reapOrphanZombiesLocked()
                // 入るグループの最後の者が、今刈り取った親のないゾンビだったかもしれない
                checkJoinLocked(options.group)
                val pid = kernel.processes.allocatePid()
                val groupId = when (val g = options.group) {
                    SpawnGroup.Inherit -> parent?.groupId ?: pid
                    SpawnGroup.NewGroup, is SpawnGroup.NewForeground -> pid
                    is SpawnGroup.Join -> g.group
                }
                val p = Process(pid, parentPid, kind, program.hash, !metered, ArrayList(options.args), LinkedHashMap(env), cwd, groupId)
                kernel.processes.add(p)
                process = p
                spawnStage(SpawnStage.TABLE)
                p.objectId = kernel.objects.add(ProcessObject(pid))
                if (asInit) kernel.initPid = pid
                spawnStage(SpawnStage.OBJECT)
                installFdsLocked(FdTable(p, kernel.objects, wakeSink), fdEntries)
                // 親に返すハンドル（空きは上で確かめた。子の fd に親の fd を写した後なので、子には渡らない）
                if (withHandle) {
                    kernel.objects.retain(p.objectId)
                    handleRetained = true
                    spawnStage(SpawnStage.HANDLE_RETAINED)
                    handleFd = checkNotNull(handlePlace).placeLocked(HandleEntry(p.objectId, rights = HandleRights.READ))
                    spawnStage(SpawnStage.HANDLE)
                }
                val r = ProcessRuntime(this, p, program, driver)
                r.threadHoldGroup = reserved
                runner.initRuntime(r)
                spawnStage(SpawnStage.RUNTIME_INIT)
                runtimes[pid] = r
                rt = r
                spawnStage(SpawnStage.RUNTIME)
                if (kind == ProcessKind.BLOCKING) {
                    val t = KernelThread("KiBi-m$id-p$pid", scheduler.config.threadStackBytes) { runner.runBlocking(r) }
                    r.dedicatedThread = t
                    scheduler.dedicatedThreads.add(t)
                    thread = t
                }
                // フックは、すべて確保した後・引き返せない点の前に呼ぶ（投げると、いちばん多く巻き戻す）
                if (asInit) scheduler.hooks.duringInitSpawn?.invoke(this)
                scheduler.hooks.duringSpawn?.invoke(this, pid)
                // 引き返せない点。新しいスレッド・ワーカーは、登録でカーネルロックを取る（ProcessRunner.register）ので、
                // このロックを返すまで動き出さない。だから、RUNNING にする前に動かしても、子が先に動くことはない
                if (thread != null) {
                    thread.start()
                } else {
                    enqueued = true
                    // strict: その場でワーカーに渡せなければ投げ、下の巻き戻しで CPU と許可を戻す（#629）。
                    // CPU が埋まっていて並んだだけなら、後で渡すときは投げない（#875）
                    cpu.enqueueThreadless(r, strict = true)
                }
            } catch (t: Throwable) {
                rollbackSpawnLocked(t, reserved, prevInitPid, process, handleRetained, handleFd, handlePlace, rt, thread, enqueued)
                throw t
            }
            // ここからは投げない処理だけ（巻き戻せないので）
            // 断った spawn（上限・MFILE など）は数えない（#931）
            val spawned = checkNotNull(process)
            noteProcessProgramLocked(program, spawned.pid, restored = false)
            // 子はこのロックを放すまで動かないので、子の最初の set-mode・読みは前景の者として通る（#1277）
            if (foregroundTty != null) kernel.setForeground(foregroundTty, spawned.groupId, wakeSink)
            if (spawned.groupId == spawned.pid) kernel.wakeForegroundReaders(spawned.groupId, wakeSink)
            if (stateValue == MachineState.STOPPED) setStateLocked(MachineState.RUNNING, null)
            if (asInit) {
                initStartTick = scheduler.now
                // 起動中の印は、RUNNING にした後に下ろす（この順番は不変条件。ロックを取らずに読む [isRunningOrBooting] が、
                // 区間の途中で「止まっていて起動中でもない」に見えないように。#625、ADR 0049）。
                // ここより前（引き返せない点の前）で例外が出たら、足した分を巻き戻してから（#629）、印が立ったまま起動の手順に返り、
                // endBoot が INIT_START_FAILED として知らせる
                bootingValue = false
                // 起動の手順が終わった。取り消しの登録（whenInitLoaded）を外す。登録は読み込みが終わった後なので何もしない（#592）
                bootCancelSignal.complete(Unit)
                // 起動の途中に挿して、起動の手順が扱わなかったディスクをマウントする（#56）
                scheduleAutoMount()
            }
            return ProcessHandle(spawned.pid, handleFd)
        } finally {
            lock.unlock()
        }
    }

    /** 親 [parent] の fd [fd] が指す TTY（[SpawnGroup.NewForeground]）。開いていない・親がなければ `BADF`、TTY でなければ `NOTTY` */
    @Throws(FsException::class)
    private fun foregroundTtyLocked(parent: Process?, fd: Int): Tty {
        if (parent == null) fsError(Errno.BADF, "親のないプロセスは fd を指せない")
        return FdTable(parent, kernel.objects, wakeSink).objectOf(fd) as? Tty ?: fsError(Errno.NOTTY, "fd $fd は TTY ではない")
    }

    /** [SpawnGroup.Join] の相手のグループに誰もいなければ `SRCH` */
    @Throws(FsException::class)
    private fun checkJoinLocked(group: SpawnGroup) {
        if (group is SpawnGroup.Join && !kernel.processes.hasGroup(group.group)) fsError(Errno.SRCH, "グループ ${group.group} には誰もいない")
    }

    /**
     * [spawnInternal] が表に足した後で失敗したときの巻き戻し（#629）。カーネルロックの中で、進んだところまでだけを戻す。
     *
     * ふつうの終わり方（`finishLocked`・`reapLocked`）は使わない。親への終わりの知らせ・ゾンビ・コンソールの文が出てしまうため。
     * 状態（`stateValue`）と起動中の印（`bootingValue`・`bootCancelSignal`）には触らない（起動の init なら、印は endBoot が下ろす）。
     * pid・オブジェクトの ID は戻さない（すぐには使い回さない）。刈り取った親のないゾンビ・コンソールの Tty も戻さない。
     * 各段は独立させ、途中の段が投げても残りを続ける。出た例外は [cause] に `addSuppressed` で付ける（[cause] は包まずに投げ直す）
     */
    private fun rollbackSpawnLocked(
        cause: Throwable,
        reserved: FairShareGroup?,
        prevInitPid: Int,
        process: Process?,
        handleRetained: Boolean,
        handleFd: Int,
        handlePlace: HandlePlacement?,
        rt: ProcessRuntime?,
        thread: KernelThread?,
        enqueued: Boolean,
    ) {
        if (thread != null) rollbackStep(cause) { scheduler.dedicatedThreads.remove(thread) }
        if (enqueued && rt != null) rollbackStep(cause) { cpu.removeThreadless(rt) }
        if (process != null) {
            val pid = process.pid
            // 表から先に外す。親のハンドルを閉じても、子の付け替え（onProcessHandleClosedLocked）が起きない
            rollbackStep(cause) { if (runtimes[pid] === rt) runtimes.remove(pid) }
            rollbackStep(cause) { if (kernel.processes[pid] === process) kernel.processes.remove(pid) }
            // 子の fd（installFdsLocked が途中で投げても、入った分はここで拾う）
            rollbackStep(cause) { FdTable(process, kernel.objects, wakeSink).closeAll() }
            if (handleFd >= 0) rollbackStep(cause) { checkNotNull(handlePlace).unplaceLocked(handleFd) }
            if (handleRetained) rollbackStep(cause) { kernel.objects.release(process.objectId, wakeSink) }
            // カーネルが持つ ProcessObject の参照（最後の1つ）
            if (process.objectId != 0) rollbackStep(cause) { kernel.objects.release(process.objectId, wakeSink) }
        }
        kernel.initPid = prevInitPid
        if (reserved != null) releaseThreadHoldLocked(reserved)
        // awaitTermination で待っている側を起こす（状態は変えないので、checkAllDoneLocked は呼ばない）
        if (kernel.processes.liveCount() == 0 && registeredThreads == 0) terminated.signalAll()
    }

    /** テスト用のフック（[KernelTestHooks.atSpawnStage]）を呼ぶ */
    private fun spawnStage(stage: SpawnStage) {
        scheduler.hooks.atSpawnStage?.invoke(stage)
    }

    private inline fun rollbackStep(cause: Throwable, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            if (e !== cause) cause.addSuppressed(e)
        }
    }

    /**
     * VFS の実行ファイル [path] を読み込んで、プロセスを作る（#45）。ドライバーは [drivers] が、読み込んだ [Program] から作る。
     *
     * - [path] の相対パスは、親の作業ディレクトリから辿る（親がなければ `/`）。`PATH` からは探さない（シェルの役目）
     * - 普通のファイルでなければ `ACCES`、[MachineLimits.MAX_EXECUTABLE_BYTES] を超えたら `FBIG`、WASM として読めなければ `NOEXEC`
     * - 読み込むときに、[drivers] の止まりうる import（[ProcessDriverFactory.waitImports]）で待機点への変換をかける（#329）。
     *   変換できない作り（v128 のローカル、末尾呼び出しなど）は `NOEXEC` で断り、メッセージにどの命令・どの機能かを書く（#367。
     *   `BLOCKING` 型には落とさない）。予約した名前（`kibi.async_push` など）をすでに使っている WASM も `NOEXEC`
     * - 読み込むときに燃料の計測コードを挿入する（#38）。計測の名前（`kibi.fuel`・`kibi_fuel`）をすでに使っている WASM も `NOEXEC`
     * - 読み込む前に構造の上限（関数・ローカル変数・テーブルの要素の数など）を確かめ、挿入・パース・検証に時間の上限を設ける
     *   （#40。[pro.ikili.kibicomputers.core.runtime.validation.ModuleLimits]）。超えたら `NOEXEC`。import の確認はドライバー（[drivers]）がする
     * - `options.args` が空なら、argv を [path] の文字列1つにする
     * - 先頭が `#!` のファイル（シバン付きのスクリプト。#93）は、その行のインタプリタを代わりに読み込む（解釈は [Shebang]）。
     *   argv は `[インタプリタ, (シバンの引数), スクリプトの絶対パス, 元の argv[1..]]` にする（Linux と同じ並び。
     *   スクリプトのパスは、WASI に作業ディレクトリがないので絶対パスで渡す）。インタプリタのパスの相対パスも親の作業ディレクトリから辿る。
     *   インタプリタもシバン付きならさらにたどり、[Shebang.MAX_DEPTH] 回を超えたら `LOOP`。拡張子は見ない
     * - ファイルを読むのはカーネルロックの外（#52）、WASM の読み込み（変換・挿入・パース・検証・コンパイル）はロックの外の、
     *   コンパイル用のスレッドで行う（#37）。同じ中身・同じ読み込み方の WASM は、読み込んだ結果をサーバー全体で共有する
     *   （[pro.ikili.kibicomputers.core.kernel.process.ProgramCache]）。読み込みが終わっていなければ [await] で待つ
     *   （プロセスからの呼び出しは、CPU と許可を返して待つ）。重いので、メインスレッドからは呼ばない
     * - 読み込みの待ち行列はマシンごとに分けて巡回する（#363）。このマシンの読み込み中・待ち行列にある読み込みが上限
     *   （[pro.ikili.kibicomputers.core.kernel.process.ProgramCache.DEFAULT_MAX_PENDING_PER_OWNER]）に達していたら `AGAIN`。
     *   プロセスからの呼び出しは、待っている実行ファイルのバイト数が台・持ち主・サーバー全体の上限を超えるときも `AGAIN`（#1267）。
     *   待つのをやめたら（止められた・起動の取り消し）、ほかに待つ側がなく、まだ始まっていない読み込みは取り消す。
     *   ほかの台が相乗りしていても、このマシンの数からは外す（#383。始まっていない読み込みは相乗りした台の数に移る）。
     *   最近 WASM として読めなかったものは、読み込み直さずに `NOEXEC`
     * - Component Model のコンポーネント（layer 1）は、ヘッダーで見分けて `ComponentProgram.load` で読み込み、リンクの計画まで作る
     *   （#687。[Program.loadExecutable]。ホストは固定の [KernelDrivers.COMPONENT_HOST]）。計画は p1 と同じく `ProgramCache` で全マシンが
     *   共有する。p1 の待機点への変換（`asyncifyExecutables`）はかけず、コンポーネント全体の変換を常にかける（#757。ADR 0757）。
     *   待機点に変換できない作りは、p1 と同じく読み込みで断り `NOEXEC`（#844。理由はメッセージに書く。失敗は覚える）。
     *   ドライバー（[drivers]）がコンポーネントを動かせなければ `NOEXEC`（[KernelDrivers.DEFAULT] は p2 のコマンドとして `WAIT_POINT` で動かす）。コンポーネントの検証の途中でコンパイル用のスレッドが割り込まれたら `AGAIN`
     *   （内容の失敗ではないので覚えない）。コンポーネントのプロセスは保存できない（#269）
     *
     * カーネルロックを持たずに呼ぶ。ほかの失敗は [spawn] と同じ。[asInit] は起動の手順だけが使う（[spawn]）。
     * [work] は、読み取りとハッシュの燃料を足す先（[beginExec]。プロセスから呼ぶときだけ）。
     */
    @Throws(FsException::class)
    internal fun exec(
        path: String,
        drivers: ProcessDriverFactory,
        options: SpawnOptions = SpawnOptions(),
        parentPid: Int = 0,
        asInit: Boolean = false,
        work: HostWork? = null,
        await: ((CompletableFuture<Program>) -> Program)? = null,
    ): Int {
        val pending = beginExec(path, drivers, options, parentPid, work)
        awaitExecLoad(pending, asInit, await)
        return finishExec(pending, asInit)
    }

    /**
     * [exec] と同じだが、子のハンドルを親 [parentPid] の fd 表に入れて返す（[spawnWithHandle]。#74）。
     * 親の fd 表が満杯なら、読み込みの前に `MFILE`（子を作ってから断らない）
     */
    @Throws(FsException::class)
    internal fun execWithHandle(
        path: String,
        drivers: ProcessDriverFactory,
        options: SpawnOptions,
        parentPid: Int,
        work: HostWork?,
        await: ((CompletableFuture<Program>) -> Program)? = null,
        place: HandlePlacement? = null,
    ): ProcessHandle {
        checkHandleRoom(parentPid, place)
        val pending = beginExec(path, drivers, options, parentPid, work)
        awaitExecLoad(pending, asInit = false, await)
        return finishExecWithHandle(pending, place)
    }

    /**
     * 親 [parentPid] の置き場 [place]（`null` なら fd 表）に、子のハンドルを入れる空きがあるか確かめる（なければ `MFILE`）。
     * カーネルロックを自分で取る
     */
    @Throws(FsException::class)
    internal fun checkHandleRoom(parentPid: Int, place: HandlePlacement? = null): Unit = lock.withLockValue {
        val parent = requireNotNull(parentLocked(parentPid)) { "親のないプロセスにはハンドルを返せない" }
        (place ?: FdPlacement(parent, kernel.objects, wakeSink)).checkRoomLocked()
    }

    /** [exec] の読み込みの終わりを待つ（[await] がなければこのスレッドで）。待つのをやめたら、始まっていない読み込みは取り消す */
    private fun awaitExecLoad(pending: PendingExec, asInit: Boolean, await: ((CompletableFuture<Program>) -> Program)?) {
        val future = pending.future
        if (future.isDone) return
        try {
            when {
                await != null -> await(future)
                // 起動の init は、起動の取り消し（stop()・reboot()・スケジューラの停止）で待つのをやめる
                else -> awaitProgram(future, if (asInit) bootCancelSignal else null)
            }
        } catch (e: Throwable) {
            // 待つのをやめた（止められた・起動の取り消し）。ほかに待つ側がなく、まだ始まっていなければ読み込まない（#363）
            future.cancel(false)
            // 読み込みの失敗そのものなら、後の finishExec で errno にする
            if (loadFailureOf(future) !== e) throw e
        }
    }

    /**
     * [exec] の前半（#358）: 実行ファイルを読み（シバンをたどる）、読み込み（コンパイル）を始めて、待たずに返す。
     * 読み込みが終わったら（`future` が終わったら）[finishExec] でプロセスを作る。待つのをやめるときは `future.cancel(false)`。
     * ファイルの失敗（`NOENT`・`ACCES`・`FBIG`・`LOOP` など）はここで投げる。読み込みの失敗（`NOEXEC`・`AGAIN`）は [finishExec] で投げる。
     * カーネルロックを持たずに呼ぶ。
     *
     * ファイルの読み取りとハッシュは呼んだスレッドで走るので、その分の燃料を、読む前に大きさで [work] に足す（#1268。[HostFuel.bytes]）。
     * 共有の読み込みに当たっても、相乗りでも、混んでいて断られても（`AGAIN`）払う。払う相手のいない init は `null`
     */
    @Throws(FsException::class)
    internal fun beginExec(path: String, drivers: ProcessDriverFactory, options: SpawnOptions, parentPid: Int, work: HostWork?): PendingExec {
        check(!lock.isHeldByCurrentThread) { "カーネルロックを持ったまま exec を呼ばない" }
        val base = lock.withLockValue { parentLocked(parentPid)?.cwd ?: VfsPath.ROOT }
        // 実行ファイルを読むのはロックの外（#52）
        val executable = loadExecutable(path, options.args.ifEmpty { listOf(path) }, base, work)
        val runtime = scheduler.options.runtime
        val limits = scheduler.options.moduleLimits
        val metered = scheduler.options.meterExecutables
        // コンポーネントは待機点への変換を使わないので、キーの止まりうる import を空にそろえる（#687。二重に読み込まない）
        val waitImports = Program.cacheWaitImports(executable.bytes, if (scheduler.options.asyncifyExecutables) drivers.waitImports else emptySet())
        val host = KernelDrivers.COMPONENT_HOST
        val loader = scheduler.options.programLoader ?: ProgramLoader(Program::loadExecutable)
        // 公平の組の読み込みの数と、待ちのバイト数（#1267）の上限で断るのはゲストの exec だけ（init は parentPid = 0。起動の失敗にしない。#738）
        val future = scheduler.programs.load(id, fairShareGroup, parentPid != 0, executable.bytes, metered, waitImports) { bytes ->
            loader.load(runtime, bytes, limits, metered, waitImports, host)
        }
        // 元のバイト列は待つ側に持たせない（読み込むまでは ProgramCache の読み込み 1 つが、読み込んだ後は Program が、1 個だけ持つ。#1267）
        val wasmMagic = WasmBinaryHeader.hasMagic(executable.bytes)
        return PendingExec(executable.path.toString(), wasmMagic, executable.args, drivers, options, parentPid, future)
    }

    /**
     * [program] のプロセスを足すと、生きているプロセスのモジュールの合計（中身の重複を除く。同梱は 0）が 1 台の上限
     * （[MachineLimits.MAX_LIVE_MODULE_BYTES]）を超えるなら `AGAIN` で断る（#1285。カーネルロックの中）。動き出したものは必ず保存するので、
     * 1 回の保存で書くモジュールの量を、ここで抑える。もう動いているものと同じ中身なら増えないので断らない
     */
    @Throws(FsException::class)
    private fun checkModuleRoomLocked(program: Program) {
        val module = program.savedModule ?: return
        if (module.countedBytes == 0L) return
        val live = runtimes.values.filter { !it.process.state.isTerminal }.mapNotNull { it.program.savedModule }.distinctBy { it.hex }
        if (live.any { it.hex == module.hex }) return
        if (live.sumOf { it.countedBytes } + module.countedBytes > MachineLimits.MAX_LIVE_MODULE_BYTES) {
            fsError(Errno.AGAIN, "動いているプログラムの元のバイト列の合計が上限（${MachineLimits.MAX_LIVE_MODULE_BYTES} バイト）")
        }
    }

    /**
     * [program] が燃料切れを待ち点にできないもの（段2。[Program.fuelYieldRejection]）なら、段1を断った理由をログに出す（#396・#803）。
     * 燃料待ちの間スレッドを持ち続ける（台数が多いとスレッドを使う）ので、運用の側から気付けるようにする。同じプログラムの理由は
     * サーバー全体で 1 回だけ出す（[MachineScheduler.fuelYieldRejected]）。間引かれて出せなかったプログラムは覚えず、要約に数えて、
     * 次に使う台で出せるようにする。読み込みは台をまたいで共有するので、読み込みの層でなく、
     * 読み込んだものを使う側（`exec` と復元）が、カーネルロックの外で呼ぶ（#1198）
     */
    internal fun reportFuelYieldRejection(program: Program) {
        val reason = program.fuelYieldRejection ?: return
        if (!scheduler.fuelYieldRejected.add(program.hash)) return
        val shown = reportGuestLog(GuestLogLimiter.Kind.FUEL_YIELD_REJECTED) {
            if (program.component != null) {
                "マシン $id の WASM コンポーネント ${program.hash} には燃料切れを待ち点にできない core モジュールがあるので、その中で燃料を待つ間はスレッドを持つ: $reason"
            } else {
                "マシン $id の WASM モジュール ${program.hash} は燃料切れを待ち点にできないので、燃料を待つ間スレッドを持つ（入力待ちだけを待ち点にした）: $reason"
            }
        }
        if (!shown) scheduler.fuelYieldRejected.remove(program.hash)
    }

    /** この台のログの出どころ（詳しい行をもう出した種類を持つ。#1198。保存しない） */
    private val guestLogSource = GuestLogLimiter.Source(id)

    /** ゲストの操作がきっかけのログを、間引いて出す（#1198。[GuestLogLimiter]）。カーネルロックの外で呼ぶ */
    internal fun reportGuestLog(kind: GuestLogLimiter.Kind, thrown: Throwable? = null, message: () -> String): Boolean =
        scheduler.guestLogs.report(guestLogSource, kind, scheduler.now, thrown, message)

    /**
     * [exec] の後半（#358）: 終わった読み込み [pending] からドライバーとプロセスを作る。読み込みの失敗は errno にして投げる
     * （待機点に変換できない作り・WASM として読めない → `NOEXEC`、読み込みが多すぎる → `AGAIN`）。
     * 読み込みが終わっていなければ [IllegalStateException]。ほかの失敗は [spawn] と同じ。カーネルロックを持たずに呼ぶ
     */
    @Throws(FsException::class)
    internal fun finishExec(pending: PendingExec, asInit: Boolean = false): Int {
        val (program, driver) = programAndDriver(pending)
        return spawn(program, driver, pending.options.copy(args = pending.args), pending.parentPid, asInit)
    }

    /** [finishExec] と同じだが、子のハンドルを親の fd 表に入れて返す（[spawnWithHandle]。#74） */
    @Throws(FsException::class)
    internal fun finishExecWithHandle(pending: PendingExec, place: HandlePlacement? = null): ProcessHandle {
        val (program, driver) = programAndDriver(pending)
        return spawnWithHandle(program, driver, pending.options.copy(args = pending.args), pending.parentPid, place)
    }

    /**
     * 読み込みの終わった [pending] の [Program] とドライバー。ゲストの spawn はどれもここを通る（[finishExec]・[finishExecWithHandle]）。
     * WASM の印で始まるのに動かせない（`NOEXEC`）ときは、理由の 1 行をコンソールに書いてから、同じ例外を投げ直す（#1333。
     * spawn が親に返すのは errno だけで、理由を受け取る口がないため）。起動の init（親がない）は、起動の失敗として別に知らせる。
     * 燃料切れを待ち点にできないプログラムの記録も、ここで出す（[reportFuelYieldRejection]）
     */
    @Throws(FsException::class)
    private fun programAndDriver(pending: PendingExec): Pair<Program, ProcessDriver> = try {
        val program = loadedProgram(pending)
        reportFuelYieldRejection(program)
        program to pending.drivers.create(program)
    } catch (e: FsException) {
        if (e.errno == Errno.NOEXEC && pending.wasmMagic && pending.parentPid != 0) {
            writeConsoleLine(UserReasons.consoleLine(pending.path, e.userReason))
        }
        throw e
    }

    /**
     * 終わった読み込み [pending] の [Program]。失敗は errno にして投げる（読めない → `NOEXEC`、混んでいる・コンポーネントの検証の途中で
     * 割り込まれた（[WasmTrapKind.INTERRUPTED]。#687）→ `AGAIN`）。終わっていなければ [IllegalStateException]
     */
    @Throws(FsException::class)
    private fun loadedProgram(pending: PendingExec): Program {
        val future = pending.future
        check(future.isDone) { "読み込みが終わっていない" }
        return try {
            awaitProgram(future, null)
        } catch (e: WasmLoadException) {
            Program.unsuspendableReason(e)?.let {
                fsError(Errno.NOEXEC, "${pending.path} は待機点に変換できない作りなので動かせない: $it", UserReasons.UNSUSPENDABLE)
            }
            fsError(Errno.NOEXEC, "${pending.path} は WASM として読めない: ${e.message}", e.userReason)
        } catch (e: ProgramLoadBusyException) {
            fsError(Errno.AGAIN, "${pending.path} を読み込めない: ${e.message}")
        } catch (e: WasmTrapException) {
            // コンポーネントの検証の途中で、コンパイル用のスレッドが割り込まれた（スケジューラの停止など。#687・ADR 0262）。
            // 内容の失敗ではない（ProgramCache も覚えない）ので、一時的な失敗にする。呼んだプロセス・マシンは壊さない
            if (e.kind != WasmTrapKind.INTERRUPTED) throw IllegalStateException("読み込みが予期しないトラップで終わった（内部の誤り）", e)
            fsError(Errno.AGAIN, "${pending.path} の読み込みが割り込まれた: ${e.message}")
        }
    }

    /**
     * 起動の init の読み込み（[pending]）の終わりを、スレッドを持たずに待つ（#358）。終わったら、起動用のスレッドで [onLoaded] を呼ぶ。
     * 先に起動が取り消されたら（`stop()`・`reboot()`・スケジューラの停止）、読み込みを待つのをやめ（始まっていなければ読み込まない。#363）、
     * 起動用のスレッドで何も知らせずに起動を終える。どちらか一方だけを1回呼ぶ
     */
    internal fun whenInitLoaded(pending: PendingExec, onLoaded: () -> Unit) {
        val cancel = lock.withLockValue { bootCancelSignal }
        val fired = AtomicBoolean()
        // 取り消しの登録は、待っている読み込みの入れ物と fired だけを持つ（pending・onLoaded を捕まえない。#592）。
        // 信号は起動の終わり（spawnInternal の init・endBoot）でも終えるので、登録はそこで外れる
        val waiting = AtomicReference<CompletableFuture<Program>?>(pending.future)
        pending.future.whenComplete { _, _ ->
            if (fired.compareAndSet(false, true)) {
                waiting.set(null)
                runBootStep(onLoaded)
            }
        }
        cancel.whenComplete { _, _ ->
            // stopLocked・spawnInternal・endBoot の中（カーネルロックの中）から呼ばれる。取り消しは読み込みの側のロックだけを取るので、
            // ここで行ってよい。読み込みが先に終わっていれば（起動の終わりで信号を終えたとき）何もしない
            if (fired.compareAndSet(false, true)) {
                waiting.getAndSet(null)?.cancel(false)
                runBootStep { endBoot(null, "") }
            }
        }
    }

    /** 起動の手順の続きを、起動用のスレッドで動かす（スケジューラが閉じて受け付けなければ、このスレッドで） */
    private fun runBootStep(step: () -> Unit) {
        try {
            scheduler.bootExecutor.execute(step)
        } catch (e: RejectedExecutionException) {
            step()
        }
    }

    /** 失敗で終わった（取り消しでない）[future] の例外。成功・終わっていない・取り消されたなら `null` */
    private fun loadFailureOf(future: CompletableFuture<Program>): Throwable? {
        if (!future.isCompletedExceptionally || future.isCancelled) return null
        return try {
            future.getNow(null)
            null
        } catch (e: CompletionException) {
            e.cause ?: e
        }
    }

    /**
     * 読み込みの終わりをこのスレッドで待つ（起動の手順など、許可を持たないスレッド）。読み込みの例外はそのまま投げる。
     * [cancel] が先に終わったら、待つのをやめて [BootCancelledException] を投げる（読み込みは続き、終われば共有される）
     */
    private fun awaitProgram(future: CompletableFuture<Program>, cancel: CompletableFuture<Unit>?): Program = try {
        if (cancel != null) {
            // anyOf の失敗（読み込みの失敗）は、下の future.get() で同じ例外として投げ直す
            try {
                CompletableFuture.anyOf(future, cancel).get()
            } catch (e: ExecutionException) {
                // 何もしない
            }
            if (!future.isDone) throw BootCancelledException()
        }
        future.get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IllegalStateException("WASM の読み込みを待つ間に割り込まれた", e)
    }

    /** 読み込む WASM（[path] はそのファイル。シバンをたどった後ならインタプリタ）と、プロセスに渡す argv */
    private class Executable(val path: VfsPath, val bytes: ByteArray, val args: List<String>)

    /** 実行ファイルの中身。WASM（ほかの形も、読み込むときに断る）か、シバン付きのスクリプト */
    private sealed interface ExecutableContent {
        class Binary(val bytes: ByteArray) : ExecutableContent

        class Script(val line: Shebang.Line) : ExecutableContent
    }

    /** [text] を読み、シバンがあればインタプリタへたどる（カーネルロックの外。相対パスは [base] から。#93） */
    private fun loadExecutable(text: String, args: List<String>, base: VfsPath, work: HostWork?): Executable {
        var target = text
        var argv = args
        repeat(Shebang.MAX_DEPTH + 1) {
            work?.addPath(base, target)
            val path = VfsPath.resolve(base, target)
            when (val content = readExecutable(path, VfsPath.hasTrailingSlash(target), work)) {
                is ExecutableContent.Binary -> return Executable(path, content.bytes, argv)
                is ExecutableContent.Script -> {
                    val line = content.line
                    argv = buildList {
                        add(line.interpreter)
                        line.arg?.let { add(it) }
                        add(path.toString())
                        addAll(argv.drop(1))
                    }
                    target = line.interpreter
                }
            }
        }
        fsError(Errno.LOOP, "$text のシバンをたどる回数が上限（${Shebang.MAX_DEPTH}）を超えた")
    }

    /** [pid] の子の pid（ゾンビを含む。割り当ての順） */
    internal fun children(pid: Int): List<Int> = lock.withLockValue { kernel.processes.childrenOf(pid) }

    /** 親のプロセス（0 なら `null`）。ない・終わっているなら [IllegalArgumentException] */
    private fun parentLocked(parentPid: Int): Process? {
        if (parentPid == 0) return null
        val parent = requireNotNull(kernel.processes[parentPid]) { "親のプロセス $parentPid がない" }
        require(!parent.state.isTerminal) { "親のプロセス $parentPid は終わっている" }
        return parent
    }

    /** [spawn] の前に VFS で決めたもの（[base] は決めたときの親の作業ディレクトリ） */
    private class SpawnPaths(val base: VfsPath, val cwd: VfsPath, val directories: Map<Int, OpenFile>)

    /**
     * 作業ディレクトリと preopen のディレクトリを、カーネルロックの外で決める（#52）。どちらも指定がなければ `null`（VFS を使わない）。
     * 作業ディレクトリは、指定がなければ親と同じ（親がなければ `/`。確かめない）。指定があれば、ディレクトリか確かめる
     */
    private fun resolveSpawnPaths(options: SpawnOptions, parentPid: Int): SpawnPaths? {
        val sources = listOf(STDIN, STDOUT, STDERR).associateWith { options.stdio.source(it) } + options.fds
        val directories = sources.filterValues { it is StdioSource.Directory }.mapValues { it.value as StdioSource.Directory }
        if (options.cwd == null && directories.isEmpty()) return null
        check(!lock.isHeldByCurrentThread) { "作業ディレクトリ・preopen を指定する spawn は、カーネルロックを持たずに呼ぶ" }
        val base = lock.withLockValue { parentLocked(parentPid)?.cwd ?: VfsPath.ROOT }
        // 段の分は、呼んだスレッドのプロセスが払う（#1280。起動用のスレッドなら誰も払わない）
        val work = HostIoPayer.work
        val cwd = options.cwd?.let { text ->
            work?.addPath(base, text)
            val path = VfsPath.resolve(base, text)
            if (vfs.stat(path).type != FileType.DIRECTORY) fsError(Errno.NOTDIR, "$path はディレクトリではない")
            path
        } ?: base
        // OpenFile はファイルシステムを参照せず、ディレクトリは開いたことを知らせないので、表に足す前に捨てても何も漏れない
        val opened = LinkedHashMap<Int, OpenFile>()
        for ((fd, d) in directories) {
            work?.addPath(base, d.path)
            opened[fd] = vfs.open(VfsPath.resolve(base, d.path), OpenOptions(read = true, directory = true))
        }
        return SpawnPaths(base, cwd, opened)
    }

    /**
     * 実行ファイル [path] の中身を読む（カーネルロックの外）。先頭が `#!` なら、シバンの行だけを読んで [ExecutableContent.Script] を返す
     * （スクリプトには [MachineLimits.MAX_EXECUTABLE_BYTES] の上限をかけない）
     */
    private fun readExecutable(path: VfsPath, trailingSlash: Boolean, work: HostWork?): ExecutableContent {
        val stat = vfs.stat(path)
        if (stat.type != FileType.REGULAR_FILE) fsError(Errno.ACCES, "$path は普通のファイルではない")
        val file = vfs.open(path, OpenOptions(read = true), trailingSlash)
        try {
            return readExecutableContent(path, stat.size, file, work)
        } finally {
            vfs.close(file)
        }
    }

    private fun readExecutableContent(path: VfsPath, size: Long, file: OpenFile, work: HostWork?): ExecutableContent {
        // 先頭（シバンの行の上限まで）を読んで、スクリプトか見分ける
        work?.add(HostFuel.bytes(Shebang.MAX_LINE_BYTES))
        val head = ByteArray(Shebang.MAX_LINE_BYTES)
        var headLength = 0
        while (headLength < head.size) {
            val n = vfs.read(file, head, headLength, head.size - headLength)
            if (n <= 0) break
            headLength += n
        }
        Shebang.parse(head, headLength)?.let { return ExecutableContent.Script(it) }
        if (size > MachineLimits.MAX_EXECUTABLE_BYTES) executableTooLarge("$path は大きすぎる（$size バイト。上限 ${MachineLimits.MAX_EXECUTABLE_BYTES}）")
        if (headLength < head.size) return ExecutableContent.Binary(head.copyOf(headLength))
        // stat の大きさの配列に直接読む（写しを作らない。#1267）。stat は開く前のものなので、読む間に伸び縮みしていれば合わせる
        val expected = maxOf(size.toInt(), headLength)
        work?.add(HostFuel.bytes(expected - headLength))
        var bytes = head.copyOf(expected)
        var length = headLength
        val probe = ByteArray(1)
        while (true) {
            if (length < bytes.size) {
                val n = vfs.read(file, bytes, length, bytes.size - length)
                if (n <= 0) break
                length += n
            } else {
                // 配列が埋まった。まだ続きがあれば（読む間に伸びた・stat の大きさが 0 のファイル）伸ばす
                if (vfs.read(file, probe, 0, 1) <= 0) break
                if (length >= MachineLimits.MAX_EXECUTABLE_BYTES) executableTooLarge("$path は大きすぎる（上限 ${MachineLimits.MAX_EXECUTABLE_BYTES}）")
                val grown = minOf(maxOf(length * 2, 64 * 1024), MachineLimits.MAX_EXECUTABLE_BYTES)
                work?.add(HostFuel.bytes(grown - length))
                bytes = bytes.copyOf(grown)
                bytes[length++] = probe[0]
            }
        }
        return ExecutableContent.Binary(if (length == bytes.size) bytes else bytes.copyOf(length))
    }

    private fun executableTooLarge(message: String): Nothing =
        fsError(Errno.FBIG, message, UserReasons.tooLarge(MachineLimits.MAX_EXECUTABLE_BYTES))

    /** 割り当てる fd 1つ。表にあるオブジェクト（[Existing]）か、まだ表に足していないもの（[NewObject]） */
    private sealed interface PendingFd {
        /** 表にあるオブジェクトのエントリ（参照はまだ増やさない） */
        class Existing(val entry: HandleEntry) : PendingFd

        /** まだ表にない [obj]。[installFdsLocked] が表に足してから割り当てる */
        class NewObject(val obj: OpenFile, val rights: Int) : PendingFd
    }

    /**
     * fd 0/1/2（[SpawnOptions.stdio]）と fd 3 以降（[SpawnOptions.fds]）の割り当てを決める（参照はまだ増やさない）。
     * 表は変えない（コンソールは作ることがある。preopen のディレクトリは開くだけで、表に足すのは [installFdsLocked]）。
     * 親の fd が開いていない・範囲外なら `BADF`、preopen のディレクトリがない・ディレクトリでないなら `NOENT`・`NOTDIR`、
     * オブジェクトがなければ [IllegalArgumentException]
     */
    private fun resolveFdsLocked(options: SpawnOptions, parent: Process?, paths: SpawnPaths?): Map<Int, PendingFd> {
        val out = LinkedHashMap<Int, PendingFd>()
        for (fd in listOf(STDIN, STDOUT, STDERR)) resolveFdLocked(fd, options.stdio.source(fd), parent, paths)?.let { out[fd] = it }
        for ((fd, source) in options.fds.entries.sortedBy { it.key }) {
            if (fd <= STDERR || fd >= DEFAULT_HANDLE_LIMIT) fsError(Errno.BADF, "fd $fd は渡せない（3 以上 $DEFAULT_HANDLE_LIMIT 未満）")
            resolveFdLocked(fd, source, parent, paths)?.let { out[fd] = it }
        }
        return out
    }

    /** fd [fd] の割り当て1つ。割り当てないなら `null` */
    private fun resolveFdLocked(fd: Int, source: StdioSource, parent: Process?, paths: SpawnPaths?): PendingFd? = when (source) {
        StdioSource.Inherit -> when {
            parent != null -> parent.handles[fd]?.let { PendingFd.Existing(it) }
            fd <= STDERR -> PendingFd.Existing(consoleEntryLocked(fd))
            else -> null
        }
        is StdioSource.ParentFd -> {
            val p = requireNotNull(parent) { "親のないプロセスに親の fd は渡せない" }
            PendingFd.Existing(p.handles[source.fd] ?: fsError(Errno.BADF, "親の fd ${source.fd} は開いていない"))
        }
        is StdioSource.Object -> {
            require(kernel.objects[source.objectId] != null) { "オブジェクト ${source.objectId} がない" }
            PendingFd.Existing(HandleEntry(source.objectId, rights = source.rights))
        }
        is StdioSource.Directory -> {
            // 開くのはロックの外（resolveSpawnPaths）
            PendingFd.NewObject(checkNotNull(paths?.directories?.get(fd)) { "fd $fd の preopen を前もって開いていない" }, HandleRights.READ)
        }
        StdioSource.Console -> PendingFd.Existing(consoleEntryLocked(fd))
        StdioSource.Closed -> null
    }

    /**
     * [pending] を [fds] に割り当てる。[PendingFd.NewObject] は割り当ての直前に表に足し（参照 1）、割り当てで参照 2 にしてから、
     * 最後に作ったときの参照を必ず返す。成功すれば fd の参照だけが残り、途中で失敗すれば 0 になって表から消える
     */
    private fun installFdsLocked(fds: FdTable, pending: Map<Int, PendingFd>) {
        val created = ArrayList<Int>()
        try {
            for ((fd, p) in pending) {
                val entry = when (p) {
                    is PendingFd.Existing -> p.entry
                    is PendingFd.NewObject -> HandleEntry(kernel.objects.add(p.obj).also { created += it }, rights = p.rights)
                }
                fds.installAt(fd, entry)
                spawnStage(SpawnStage.FD)
            }
        } finally {
            for (id in created) kernel.objects.release(id, wakeSink)
        }
    }

    private fun consoleEntryLocked(fd: Int): HandleEntry {
        val id = consoleTtyLocked().id
        return HandleEntry(id, rights = if (fd == STDIN) HandleRights.READ else HandleRights.WRITE)
    }

    /** コンソールの `Tty` を、なければ作る（カーネルが参照を1つ持ち、閉じない） */
    internal fun ensureConsoleLocked() {
        if (kernel.consoleTtyId == 0) kernel.consoleTtyId = kernel.objects.add(Tty(config.consoleInputBytes, config.consoleOutputBytes))
    }

    /** コンソールの `Tty`（なければ作る） */
    internal fun consoleTtyLocked(): Tty {
        ensureConsoleLocked()
        return kernel.objects[kernel.consoleTtyId] as Tty
    }

    /**
     * コンソールの TTY にキー入力 [bytes] を渡す（キーボードから）。どのスレッドから呼んでもよい。
     * TTY がモードに従って全部処理し（行編集、エコー、Ctrl+C）、受け付けたバイト数（あふれて捨てた分を除く。TTY の待ちの列に
     * 積んだ分は受け付けたものとして数える。#609）を返す。
     * Ctrl+C などのシグナルは、カーネルロックの中で、起きた順に [ttySignalHandler] に渡す。1 回の入力の中の同じシグナルは 1 回にまとめる
     * （同じロックの中で 2 回送っても結果は同じで、貼り付けに並んだ Ctrl+C の数だけプロセス表を走査させない。#1277）。
     *
     * @param splittable 文字の境目で分けて入れてよい入力（貼り付けと文字の入力）。入りきらない分は TTY の待ちの列に積み、
     *   プロセスが読んで空いたら続きを入れる（#609）。キーのバイト列（エスケープシーケンス）や画面の応答は `false`（分けない）
     */
    internal fun offerConsoleInput(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset, splittable: Boolean = false): Int = lock.withLockValue {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) { "範囲が配列の外" }
        // 復元の途中は受け付けない（表を空のまま保つ。#85）
        if (restoringValue) return@withLockValue 0
        val tty = consoleTtyLocked()
        val r = tty.input(bytes, offset, length, wakeSink, splittable)
        if (r.signals.isNotEmpty()) {
            val handler = ttySignalHandler
            for (s in r.signals.distinct()) handler.onSignal(this, s, tty.foregroundGroup)
        }
        length - r.dropped
    }

    /**
     * コンソールの画面の大きさを変える（画面のデバイス `ScreenDevice` から。#65）。どのスレッドから呼んでもよい。1 未満は [IllegalArgumentException]。
     * 大きさが実際に変わったときだけ、同じロックの中で `tty-resize` のイベント（値は列・行・世代。ADR 0427）を入れる
     */
    internal fun resizeConsole(columns: Int, rows: Int) {
        val size = TtySize(columns, rows)
        lock.withLockValue {
            // 復元の途中は受け付けない（戻した後に画面のデバイスが渡し直す。#85）
            if (restoringValue) return@withLockValue
            val tty = consoleTtyLocked()
            if (tty.resize(size)) {
                val values = listOf(EventValue.Integer(columns.toLong()), EventValue.Integer(rows.toLong()), EventValue.Integer(tty.sizeGeneration))
                kernel.events.post(KernelEvent(TtyLimits.RESIZE_EVENT_TYPE, TtyLimits.CONSOLE_SOURCE, values), kernel.objects, wakeSink)
            }
        }
    }

    /** コンソールの画面の大きさ */
    internal val consoleSize: TtySize get() = lock.withLockValue { if (restoringValue && kernel.consoleTtyId == 0) TtySize(Tty.DEFAULT_COLUMNS, Tty.DEFAULT_ROWS) else consoleTtyLocked().size }

    /** コンソールの画面の大きさが変わった回数 */
    internal val consoleSizeGeneration: Long get() = lock.withLockValue { if (restoringValue && kernel.consoleTtyId == 0) 0L else consoleTtyLocked().sizeGeneration }

    private fun markConsoleDirty() {
        // 通知の列に印を積んで、TTY の出力の順番を、ほかの通知（カーネルのメッセージなど）との前後で決める
        if (consoleDirty.compareAndSet(false, true)) postNotification(HostNotification.TtyOutput)
    }

    /** コンソールの TTY にたまった出力を取り出す（書き手を起こす）。なければ `null` */
    private fun drainConsoleOutput(): ByteArray? = lock.withLockValue { drainConsoleOutputLocked() }

    private fun drainConsoleOutputLocked(): ByteArray? {
        val id = kernel.consoleTtyId
        val tty = (if (id == 0) null else kernel.objects[id] as? Tty) ?: return null
        return tty.drainOutput(wakeSink)
    }

    /**
     * コンソールの TTY にたまった出力を、呼んだスレッドで [consoleSink] に書く（#355）。コンソールの TTY に書いたプロセスの
     * スレッドから呼ぶ（`ProcessContext.flushConsole`）。触ったセルの数（燃料で払わせる重さ）を返す。
     *
     * 書いた順を保つため、次のときは書かずに 0 を返す（残りはメインスレッドが [deliverNotifications] で配る）:
     * - [consoleSink] がない、またはカーネルロックを持っている（ロックの順は「表示デバイス → カーネル」）
     * - 配っていないカーネルのメッセージがある（その前後の TTY の出力は、メインスレッドが目印で分けて配る。#381）
     * - メインスレッドがコンソールの出力を止めている（画面の処理が追いついていない。#357）
     *
     * [reservedBy] なら、そのプロセスの [reserveConsolePumpLocked] の予約を消す（書いても書かなくても。#419）。予約は、TTY から
     * 取り出すのと同じカーネルロックの中で消すので、書く先のロックを持つメインスレッドからは、予約が消えたときには TTY が空になっている
     * （書かずに 0 を返したときは、残りをメインスレッドが配る）。
     *
     * ここで消すのは、例外でない道だけ（#890）。途中でスタックが尽きた（表示デバイスのロック・カーネルロックを取る途中など）ときは、
     * 同じ深さの `finally` で取り戻そうとはせず（また溢れる。ADR 0043）、プロセスの終わり（`ProcessRunner.finishLocked`。スタックが
     * 空いた浅いところ）が戻す。予約してからここに入るまでの間で尽きたときも同じ
     */
    internal fun pumpConsole(reservedBy: ProcessRuntime? = null): Long {
        val sink = consoleSink
        if (sink == null || lock.isHeldByCurrentThread) {
            // 書かない。予約だけ消す（カーネルロックを持っているなら再入する）。残りはメインスレッドが配る
            if (reservedBy != null) lock.withLockValue { releaseConsolePumpLocked(reservedBy) }
            return 0
        }
        sink.lock.lock()
        try {
            val bytes = lock.withLockValue {
                if (reservedBy != null) releaseConsolePumpLocked(reservedBy)
                if (consoleSink !== sink || consoleHold != null || pendingConsoleBytes.get() > 0L) null else drainConsoleOutputLocked()
            } ?: return 0
            return sink.write(bytes)
        } finally {
            sink.lock.unlock()
        }
    }

    /**
     * コンソールの TTY に書いて、まだ [pumpConsole] で書いていないプロセスの数（#419。カーネルロック）。
     * 0 より大きい間は、TTY に残った出力を書き手がいないものとして、メインスレッドが取り出さない（[drainUnreservedConsoleOutput]）。
     * 予約の持ち主はプロセスで（[ProcessRuntime.consolePumpReserved]。1 つのプロセスが数えるのは 1 つまで）、[pumpConsole] か
     * プロセスの終わり（`ProcessRunner.finishLocked`）の早い方で戻る（#890。スタックが尽きて [pumpConsole] に届かなくても残らない）。
     * メインスレッドは tick ごとにこの数だけを読む（プロセスを数え直さない）
     */
    private var consolePumpsReserved = 0

    /** [consolePumpsReserved] の今の値（テスト用。#858。スタックが尽きて予約が戻らなかったかを確かめる） */
    internal val consolePumpsReservedForTest: Int get() = lock.withLockValue { consolePumpsReserved }

    /**
     * コンソールの TTY に書いたプロセス [rt] が、この後に [pumpConsole]（`reservedBy = rt`）で書くと予約する（#419）。
     * TTY に書いたのと同じカーネルロックの中で呼ぶ。もう予約していれば何もしない（#890）。
     * 中では印と数のフィールドだけを読み書きし、ほかの関数を呼ばない（スタックが尽きうるのは、この関数の入口だけにする）
     */
    internal fun reserveConsolePumpLocked(rt: ProcessRuntime) {
        if (!rt.consolePumpReserved) {
            rt.consolePumpReserved = true
            consolePumpsReserved++
        }
    }

    /**
     * プロセス [rt] の [reserveConsolePumpLocked] の予約を消す（#890）。カーネルロックの中で呼ぶ。予約していなければ何もしない
     * （[pumpConsole] とプロセスの終わりの両方から呼ばれても、1 回だけ戻る）。中では印と数のフィールドだけを読み書きする
     */
    internal fun releaseConsolePumpLocked(rt: ProcessRuntime) {
        if (rt.consolePumpReserved) {
            rt.consolePumpReserved = false
            consolePumpsReserved--
        }
    }

    /**
     * イベントを、種類の合うイベントキューに配る（#63、ADR 0063。出す側はタイマー #64、デバイス #65・#67、入力 #143、ネットワーク #164）。
     * どのスレッドから呼んでもよい。待たない（カーネルロックを短く取る）。quiesce で止めている間・止まったマシンでも受け付ける（キューがなければ捨てる）。
     * 配ったキューの数を返す（あふれて捨てた分は数えない）
     */
    internal fun postEvent(event: KernelEvent): Int = lock.withLockValue { kernel.events.post(event, kernel.objects, wakeSink) }

    // ---- デバイスの呼び出し（#65、ADR 0065） ----

    /**
     * プロセス [pid] に、待たずに積むデバイスの呼び出し（[PendingDeviceCall]、[state]）を作って fd 表に入れ、fd とオブジェクトを返す
     * （読む権利だけ）。カーネルロックの中で呼ぶ。実行に回すのは、ロックを放してから [dispatchPendingDeviceCall] で行う。
     * [countTowardLimit] なら、そのプロセスの `pending-call` が [DeviceLimits.MAX_PENDING_CALLS] 個あるときと、1 台の合計が
     * [DeviceLimits.MAX_PENDING_CALLS_PER_MACHINE] 個あるとき（#1396）に `AGAIN`
     * （`false` は p1 の待機点型の `invoke` が結果を待つ間に持つもの。1プロセスに同時に1つしかないので断らず、1 プロセスの数にも数えない。
     * #77、ADR 0077。1 台の合計は、表にあるものをすべて数えるので、この分も入る）。
     * 1 プロセスの数は fd 表と p2 のハンドル（[Process.hostResources]）の分を合わせて数える（#685）。
     * 置き場 [place]（`null` なら fd 表）が満杯なら `MFILE`
     */
    @Throws(FsException::class)
    internal fun openPendingDeviceCallLocked(
        pid: Int,
        state: PendingDeviceCall.State,
        countTowardLimit: Boolean = true,
        place: HandlePlacement? = null,
    ): Pair<Int, PendingDeviceCall> {
        val process = checkNotNull(kernel.processes[pid]) { "プロセス $pid がない" }
        if (countTowardLimit) {
            // fd 表と p2 のハンドル（ホストの resource の表）の両方を数える（#685。p2 の `start` で上限を素通りさせない）
            var open = process.handles.entries().values.count { kernel.objects[it.objectId] is PendingDeviceCall }
            payHostResourceVisitLocked(process)
            process.hostResources.forEach { _, e -> if (e.objectId != 0 && kernel.objects[e.objectId] is PendingDeviceCall) open++ }
            if (open >= DeviceLimits.MAX_PENDING_CALLS) {
                fsError(Errno.AGAIN, "待たずに積んだデバイスの呼び出しは ${DeviceLimits.MAX_PENDING_CALLS} 個まで")
            }
            if (kernel.objects.count(ObjectQuota.DEVICE_CALLS) >= DeviceLimits.MAX_PENDING_CALLS_PER_MACHINE) {
                fsError(Errno.AGAIN, "待たずに積んだデバイスの呼び出しは、1 台で ${DeviceLimits.MAX_PENDING_CALLS_PER_MACHINE} 個まで")
            }
        }
        val obj = PendingDeviceCall(state)
        val slot = (place ?: FdPlacement(process, kernel.objects, wakeSink)).openLocked(kernel.objects, wakeSink, obj, HandleRights.READ)
        return slot to obj
    }

    /**
     * [process] のホストの resource の表を全部見る分を、そのプロセスのホストの仕事の燃料に足す（#1290。項目がなければ 0）。
     * ホスト関数の中で、そのプロセスのスレッドから、カーネルロックの中で呼ぶ（払うのは関数の出口）
     */
    internal fun payHostResourceVisitLocked(process: Process) {
        runtimes[process.pid]?.hostWork?.add(process.hostResources.size * HostResourceTable.VISIT_FUEL)
    }

    /**
     * まだ実行していない [obj]（表に入っていること）を、デバイスの呼び出しとして実行に回す（保存から戻したものの積み直しにも使う）。
     * 直接のメソッドは、このスレッドで実行してから返る。終わったら [obj] を終わりにして待ち手を起こす（閉じた後なら何もしない）。
     * カーネルロックを持たずに呼ぶ（デバイスのハンドラーを呼ぶため）。払う燃料を返す（まだ実行していないものでなければ 0）。
     * [expectedKind] を渡したら、その種類のデバイスでなければ `detached`（device の fd からの呼び出し。#66。保存した呼び出しは
     * address だけを持つので、戻したものは照合しない）。デバイスはここで1回だけ引き、引いたもので [dispatchPendingDeviceCall] に回す
     */
    internal fun dispatchPendingDeviceCall(pid: Int, obj: PendingDeviceCall, expectedKind: String? = null): Long {
        check(!lock.isHeldByCurrentThread) { "カーネルロックを持ってデバイスを呼ばない" }
        val queued = lock.withLockValue { obj.state as? PendingDeviceCall.State.Queued } ?: return 0
        return dispatchPendingDeviceCall(pid, obj, devices.dispatcher.resolve(queued.address, expectedKind))
    }

    /**
     * 呼んだ側が引いたデバイス [device]（`null` = 外れている・種類が違う）で、まだ実行していない [obj] を実行に回す（ほかは上と同じ）。
     * ここではデバイスを引き直さない: 「メインスレッドのメソッドか」を確かめたデバイスと、実行するデバイスを同じものにするため
     * （ADR 0066。p1 の待機点型の `invoke` が使う。#77、ADR 0077）
     */
    internal fun dispatchPendingDeviceCall(pid: Int, obj: PendingDeviceCall, device: AttachedDevice?): Long {
        check(!lock.isHeldByCurrentThread) { "カーネルロックを持ってデバイスを呼ばない" }
        val queued = lock.withLockValue { obj.state as? PendingDeviceCall.State.Queued } ?: return 0
        val started = devices.dispatcher.start(pid, device, queued.method, queued.args) {
            lock.withLockValue { obj.markRunning() }
        }
        lock.withLockValue {
            // 終わるまでに最後の fd を閉じたら取り消す（閉じた後なら、その場で取り消す。#532）
            if (started.future.isDone) return@withLockValue
            if (obj.id != 0 && kernel.objects[obj.id] === obj) pendingDeviceCalls[obj.id] = started else started.cancelLocked()
        }
        started.future.whenComplete { _, _ ->
            val result = DeviceDispatcher.resultOf(started.future)
            lock.withLockValue {
                if (pendingDeviceCalls[obj.id] === started) pendingDeviceCalls.remove(obj.id)
                if (obj.id != 0 && kernel.objects[obj.id] === obj && obj.finish(result)) {
                    wakeSink.wake(WaitKey(obj.id, WaitCondition.READABLE))
                }
            }
        }
        return started.fuel
    }

    /**
     * プロセス [pid] にイベントキューを作ってハンドル表に入れ、ハンドル番号を返す（読む権利だけ）。カーネルロックの中で呼ぶ。
     * 確かめる順は capacity（範囲外は `INVAL`）→ マシンのキューの数（[ResourceLimitException]）→ ハンドル表（満杯は `MFILE`）。
     * ハンドルは [place]（`null` なら fd 表。p2 はホストの resource の表。#685）に置く。
     * 失敗したら何も残さない
     */
    internal fun openEventQueueLocked(pid: Int, filter: EventFilter, capacity: Int, place: HandlePlacement? = null): Int {
        if (capacity !in 1..EventLimits.MAX_CAPACITY) fsError(Errno.INVAL, "キューの件数は 1..${EventLimits.MAX_CAPACITY}（$capacity）")
        val process = checkNotNull(kernel.processes[pid]) { "プロセス $pid がない" }
        kernel.events.ensureCapacity(kernel.objects)
        val queue = EventQueue(filter, capacity)
        val fd = (place ?: FdPlacement(process, kernel.objects, wakeSink)).openLocked(kernel.objects, wakeSink, queue, HandleRights.READ)
        kernel.events.subscribe(queue, kernel.objects)
        return fd
    }

    // ---- 時計・タイマー（#64、ADR 0064） ----

    /** [close] した（カーネルロック）。この後はタイマーの予定を入れない */
    private var closedValue = false

    /** マシンの単調時計（ナノ秒。マシンを作ったときが 0）。カーネルロックの中で呼ぶ */
    internal fun monotonicNanosLocked(): Long = kernel.clocks.monotonicNanos(environment.clock)

    /** マシンの単調時計。どのスレッドから呼んでもよい（カーネルロックを短く取る） */
    internal fun monotonicNanos(): Long = lock.withLockValue { monotonicNanosLocked() }

    /** 起動からの経過（tick）。どのスレッドから呼んでもよい */
    internal fun uptimeTicks(): Long = lock.withLockValue { kernel.clocks.uptimeTicks(scheduler.now) }

    /**
     * タイマー [timer]（オブジェクト表に入っていること）を、単調時計の [deadline] に鳴るように設定する（[interval] が正なら繰り返す）。
     * カーネルロックの中で呼ぶ。[interval] が負か、正で `MIN_INTERVAL_NANOS` 未満なら `INVAL`。
     * 予定を入れていないタイマーを足すと、マシンの動いているタイマーの数が上限を超えるなら [ResourceLimitException]
     */
    @Throws(FsException::class, ResourceLimitException::class)
    internal fun armTimerLocked(timer: Timer, deadline: Long, interval: Long) {
        if (interval < 0 || (interval in 1 until TimerLimits.MIN_INTERVAL_NANOS)) {
            fsError(Errno.INVAL, "繰り返しの間隔は 0 か ${TimerLimits.MIN_INTERVAL_NANOS} ns 以上（$interval）")
        }
        if (!timers.isScheduled(timer.id) && timers.scheduledCount >= config.maxArmedTimers) {
            throw ResourceLimitException("動いているタイマーの数が上限（${config.maxArmedTimers}）")
        }
        timer.arm(deadline, interval)
        scheduleTimerLocked(timer)
    }

    /** タイマー [timer] を止める（数えた回数も 0 に戻す）。カーネルロックの中で呼ぶ */
    internal fun disarmTimerLocked(timer: Timer) {
        timer.disarm()
        timers.cancel(timer.id)
    }

    /**
     * タイマー [timer] の鳴った回数を取り出して 0 に戻す。止めておいた繰り返しのタイマー（[MachineTimers]）は、
     * ここで過ぎた回をまとめて数えてから取り出し、次の期限の予定を入れ直す。カーネルロックの中で呼ぶ
     */
    internal fun readTimerLocked(timer: Timer): Long {
        if (timer.armed && !timers.isScheduled(timer.id)) timer.expire(monotonicNanosLocked(), wakeSink)
        val n = timer.read()
        if (timer.armed && !timers.isScheduled(timer.id)) scheduleTimerLocked(timer)
        return n
    }

    /** [timer] の今の期限に予定を入れる（期限を過ぎていればすぐ）。カーネルロックの中で呼ぶ */
    private fun scheduleTimerLocked(timer: Timer) {
        if (closedValue || !timer.armed) {
            timers.cancel(timer.id)
            return
        }
        timers.schedule(timer.id, timer.generation, saturatingSub(timer.deadlineNanos, monotonicNanosLocked()))
    }

    /** 期限の予定が来た（[TimerService] のスレッドから）。カーネルロックを短く取って、タイマーを鳴らす */
    private fun onTimerDue(timerId: Int, generation: Long): Unit = lock.withLockValue {
        val timer = kernel.objects[timerId] as? Timer
        if (timer == null || timer.generation != generation) return@withLockValue
        if (!timer.armed) {
            timers.forget(timerId)
            return@withLockValue
        }
        val now = monotonicNanosLocked()
        val count = timer.expire(now, wakeSink)
        if (count > 0 && timer.sendsEvents) deliverTimerEventLocked(timer, count)
        // 読まれていない繰り返しのタイマー（イベントを出さないもの）は、読まれるまで予定を入れない
        if (timer.armed && (timer.sendsEvents || timer.expirations == 0L)) {
            scheduleTimerLocked(timer)
        } else {
            timers.forget(timerId)
        }
    }

    /** [timer] のイベント（`timer`。値は tag と回数）を、そのキューにだけ入れる。キューが閉じていれば捨てる */
    private fun deliverTimerEventLocked(timer: Timer, count: Long) {
        val queue = kernel.objects[timer.eventQueueId] as? EventQueue ?: return
        // イベントで知らせた回数は読んだことにする（数えた回数は READABLE のためだけに残さない）
        timer.read()
        val event = KernelEvent(TimerLimits.EVENT_TYPE, "", listOf(EventValue.Integer(timer.eventTag), EventValue.Integer(count)))
        kernel.events.deliverTo(queue, event, kernel.objects, wakeSink)
    }

    /** 今の時計の値（保存に書き出す。#81）。どのスレッドから呼んでもよい */
    internal fun captureClocks(): ClockSnapshot = lock.withLockValue { kernel.clocks.snapshot(environment.clock, scheduler.now) }

    /**
     * [snapshot] の時点から単調時計と経過時間が続くように決め直し、動いているタイマーの予定を入れ直す（復元。#81）。
     * タイマーの期限は単調時計で持つので、止まっていた間の分は進まない（残りの時間から続く）。
     * 実時間とゲーム内時間がどれだけ飛んだかを返す。イベント（`restored`。#87、ADR 0087）にするのは呼び手の [completeRestore] で、
     * ここでは出さない。どのスレッドから呼んでもよい
     */
    internal fun restoreClocks(snapshot: ClockSnapshot): TimeJump = lock.withLockValue {
        val jump = kernel.clocks.restore(snapshot, environment.clock, scheduler.now)
        timers.cancelAll()
        kernel.objects.forEachObject { obj ->
            if (obj is Timer && obj.armed && (obj.sendsEvents || obj.expirations == 0L)) scheduleTimerLocked(obj)
        }
        jump
    }

    internal fun runtime(pid: Int): ProcessRuntime? = lock.withLockValue { runtimes[pid] }

    internal fun processState(pid: Int): ProcessState? = lock.withLockValue { kernel.processes[pid]?.state }

    /** 待機点か（#30・ADR 0043 の「データ形式」） */
    private fun isAtWaitPointLocked(process: Process): Boolean {
        val state = process.state
        if (state.isTerminal || state == ProcessState.CREATED) return true
        if (process.kind != ProcessKind.WAIT_POINT) return false
        val rt = runtimes[process.pid] ?: return true
        if (rt.stackActive || rt.loading != null) return false
        return state == ProcessState.WAITING_EVENT || (state == ProcessState.RUNNABLE && rt.thread == null)
    }

    /** 停止（[crash] があればマシンの不整合）。カーネルロックの中で呼ぶ */
    internal fun stopLocked(crash: Throwable?) {
        // 復元の途中・冷えた起動待ちなら取り消す（#85）。止めるのをやめるのは、プロセスを止めた後
        val restoreHandleToClose = restoreHandle
        // 知らせを積むのは前段の途中だけ。冷えた起動待ち（COLD_BOOT を積んだ後）は、配るときに CANCELLED に替える（#576）
        val wasRestoring = restoreHandleToClose != null && restoringValue
        if (restoreHandleToClose != null || coldBootPending) {
            restoreCancelled = true
            restoringValue = false
            coldBootPending = false
            coldBootNotice = null
            restoreHandle = null
            restoreCancelSignal.complete(Unit)
        }
        if (bootingValue) {
            bootCancelled = true
            // 後続（init の読み込みの待ち。whenInitLoaded）は、読み込みを取り消して起動用のスレッドに続きを積むだけなので、ロックの中で終えてよい
            bootCancelSignal.complete(Unit)
        }
        if (crash != null) {
            if (crashCause == null) {
                crashCause = crash
                // 理由は画面にも書く（#1197）。細部（原因の例外）はサーバーのログに出るので、ここは短い英語の1行にする。
                // 状態の知らせ（ケースがマシンを外す）より前に積むので、外される前に画面に届く
                writeConsoleLineForced(CRASH_NOTICE)
                setStateLocked(MachineState.CRASHED, crash)
            }
        } else if (stateValue == MachineState.RUNNING) {
            setStateLocked(MachineState.STOPPING, null)
        }
        for (rt in runtimes.values.toList()) {
            if (rt.process.state.isTerminal) continue
            killRuntimeLocked(rt, null)
        }
        // 後段の失敗では、runtimes に入っていない表のプロセスも終える。採用済みの親の終わりが未採用の子を刈り取らないよう、上の後（#671）
        if (endUnadoptedOnStop) endUnadoptedRestoredProcessesLocked()
        // 取りこぼし（すでに終わったプロセスが残した分など）を防ぐため、残りもすべて取り消す
        cancelHostCallsLocked()
        // 後で返すデバイスの呼び出し（#65）は、実行中のまま残さず取り消す（isCancelled が立つ）
        devices.dispatcher.cancelAllLocked()
        // ホストのディスク（#52）は、この後の操作を断る（止まり切っていない古いスレッドが触らないように）。閉じるのはロックの外
        vfs.revokeAll()
        // 実行の終わり: 開いている途中の予約を取り消す（#56）
        endRunLocked()
        checkAllDoneLocked()
        if (restoreHandleToClose != null) {
            // 止めるのをやめても、プロセスはすべて止めた後なので動かない
            restoreHandleToClose.close()
            if (wasRestoring && crash == null) postRestoreFinishedLocked(RestoreOutcome.CANCELLED, null)
            restoreRequest = null
        }
    }

    /**
     * プロセス1つを止める（[stopLocked] と、シグナルの [ProcessLifecycle.killLocked] から。カーネルロックの中）。
     * 停止の印を立て、まだ実行していないホスト呼び出しを取り消し、スレッドがあれば割り込む。スレッドのない待機点型はその場で終える。
     * スレッドがまだ登録されていないブロッキング型は、登録のときに印を見て終わる。
     *
     * @param signal 止めたシグナル（`stop()` なら `null`）。すでに止めているときは、最初のものを残す
     */
    internal fun killRuntimeLocked(rt: ProcessRuntime, signal: KillSignal?) {
        if (rt.process.state.isTerminal) return
        if (!rt.killed) rt.killSignal = signal
        rt.killed = true
        cancelHostCallsLocked(rt.pid)
        val thread = rt.thread
        if (thread != null) {
            scheduler.hooks.stopBeforeInterrupt?.invoke(this, rt.pid)
            scheduler.interruptsSent.incrementAndGet()
            thread.interrupt()
        } else if (rt.process.kind == ProcessKind.WAIT_POINT) {
            // スレッドを持たないプロセスは、その場で終える
            cpu.removeThreadless(rt)
            runner.finishLocked(rt, ProcessState.KILLED, null)
        }
    }

    /** [pid] にシグナルを送る（[ProcessLifecycle.killLocked]）。カーネルロックの中で呼ぶ。ゲストが頼んだものなら [payer] が払う */
    internal fun killLocked(pid: Int, signal: KillSignal, payer: HostWork? = null): KillResult = lifecycle.killLocked(pid, signal, payer)

    /** [pid] が今の起動の init か（カーネルロックの中） */
    internal fun isInitLocked(pid: Int): Boolean = kernel.initPid != 0 && pid == kernel.initPid

    /**
     * 終わったプロセス [pid] を刈り取る（#46）。表と実行時の部分から外し、カーネルが持つ `ProcessObject` の参照を返す。
     * 専用スレッドがまだ生きていれば [retiredThreads] に足し、同時に終わったスレッドを外す（再起動しなくても増え続けない）。
     * カーネルロックの中で呼ぶ。表にないか、終わっていなければ何もしない
     */
    internal fun reapLocked(pid: Int) {
        val process = kernel.processes[pid] ?: return
        if (!process.state.isTerminal) return
        kernel.processes.remove(pid)
        val rt = runtimes.remove(pid)
        if (rt != null) {
            // ゾンビまで持っていた命令の列の勘定を返す（#1164）
            runner.releaseRetainedCode(rt)
            fuelWaiters.remove(rt)
            rt.dedicatedThread?.let { if (it.isAlive) retiredThreads += it }
        }
        retiredThreads.removeAll { !it.isAlive }
        lifecycle.onReapedLocked(process)
        scheduler.hooks.afterReapLocked?.invoke(this, process)
    }

    /**
     * 表（ゾンビを含む）が `maxProcesses` × 2 に達していたら、親のないゾンビを古い順に刈り取って空ける
     * （仮の値。確定は #251）。カーネルロックの中で呼ぶ
     */
    private fun reapOrphanZombiesLocked() {
        val cap = config.maxProcesses.toLong() * ORPHAN_ZOMBIE_TABLE_FACTOR
        while (kernel.processes.size >= cap) {
            val oldest = kernel.processes.orphanZombies.firstOrNull() ?: break
            reapLocked(oldest)
        }
    }

    /** 専用スレッドのうち、まだ終わっていないかもしれないものの数（テスト用） */
    internal val retiredThreadCount: Int get() = lock.withLockValue { retiredThreads.size }

    /** マシンの不整合: マシンを CRASHED にして、投げる例外を返す。カーネルロックの中で呼ぶ */
    internal fun inconsistencyLocked(message: String): KernelInconsistencyException {
        val e = KernelInconsistencyException(message)
        stopLocked(e)
        return e
    }

    /** スレッドを持たない待機点型のプロセスを動けるようにする（step の途中ならスレッドが外れてから） */
    internal fun scheduleThreadlessLocked(rt: ProcessRuntime) {
        if (rt.process.state.isTerminal) return
        if (rt.process.state == ProcessState.WAITING_EVENT) rt.process.state = ProcessState.RUNNABLE
        if (rt.thread == null) {
            cpu.enqueueThreadless(rt)
        } else if (!rt.pendingSchedule) {
            rt.pendingSchedule = true
            pendingSchedules++
        }
    }

    /**
     * step の途中に起こされ、スレッドが外れるのを待っているプロセスの数（[ProcessRuntime.pendingSchedule]。カーネルロック）。
     * スレッドが外れるまでは CPU の待ち行列にも燃料待ちにもいないが、CPU を待つ者として数える（スライスをその場で足すかを決めるとき。#47）
     */
    private var pendingSchedules = 0

    /** スレッドが外れるのを待って CPU の待ち行列に入るプロセスがいるか。カーネルロックの中で呼ぶ */
    internal fun hasPendingSchedulesLocked(): Boolean = pendingSchedules > 0

    /** [ProcessRuntime.pendingSchedule] を下ろす。立っていたら `true`。カーネルロックの中で呼ぶ */
    internal fun clearPendingScheduleLocked(rt: ProcessRuntime): Boolean {
        if (!rt.pendingSchedule) return false
        rt.pendingSchedule = false
        pendingSchedules--
        return true
    }

    /** 燃料待ち（・quiesce の解除待ち）のプロセス（カーネルロック） */
    private val fuelWaiters = ArrayList<ProcessRuntime>()

    /** ディスパッチャーの列に入っている（カーネルロック。列に入れ終えてから立て、列から外すと決めたときに下ろす。#1327） */
    private var inDispatcher = false

    /** 燃料待ちの数（テスト用） */
    internal val fuelWaiterCount: Int get() = lock.withLockValue { fuelWaiters.size }

    /**
     * 終わっていない燃料待ちがいるか（スライスを使い切ったときに、譲るかを決めるのに使う。#47）。カーネルロックの中で呼ぶ。
     * 数え直しが途中の状態のヒープの上限に当たって待っている待ち手（`waitsForGcRecountHeap`。#1095）は数えない（燃料を使わないので、譲っても進まない）
     */
    internal fun hasFuelWaitersLocked(): Boolean = fuelWaiters.any { !it.process.state.isTerminal && !it.waitsForGcRecountHeap }

    /**
     * 燃料待ちに入れる。カーネルロックの中で呼ぶ。
     *
     * [behindCpu] は、スライスを使い切った直後に並ぶ待ち手（[ProcessRuntime.fuelWaitBehindCpu]）: CPU を返す前に並ぶ待機点型と、
     * その tick の最後のスライスを使い切って CPU を取り直し、燃料がなかったスレッドを持つ待ち手（#742）。CPU の待ち行列にいたプロセスは、
     * この後で CPU を取って燃料がないと分かってから並ぶので、そのまま後ろに足すと、使い切った側がいつも先頭になり、次の tick も同じ順で
     * 起こされる（プロセスの数が 1 tick のスライスの数 - 1 を割り切ると、配分が偏るか飢える。#47）。そこで、[behindCpu] の待ち手は列の後ろに置き、
     * そうでない待ち手はその前に入れる。次の tick は、CPU の待ち行列にいた順の続きから起こすことになる（ラウンドロビン）
     */
    internal fun addFuelWaiterLocked(rt: ProcessRuntime, behindCpu: Boolean = false) {
        if (fuelWaiters.none { it === rt }) {
            rt.fuelWaitBehindCpu = behindCpu
            if (behindCpu) {
                fuelWaiters.add(rt)
            } else {
                val at = fuelWaiters.indexOfFirst { it.fuelWaitBehindCpu }
                if (at < 0) fuelWaiters.add(rt) else fuelWaiters.add(at, rt)
            }
        }
        if (!inDispatcher) {
            // 先に印を立てると、列を伸ばせずに投げたとき、列にいないのに二度と入れない台になる（#1327）
            scheduler.dispatcher.add(this)
            inDispatcher = true
        }
    }

    /**
     * 燃料待ちを起こす（燃料があるか、燃料を計測しないプロセスで、マシンが止められていなければ）。カーネルロックの中で呼ぶ。
     * 起こすだけで燃料は渡さない（渡すのは、起こされたプロセスが CPU を取るとき）。起こした数を返す。
     *
     * 起こす順は、燃料待ちの列の順（入った順。ただし、スライスを使い切った直後に並んだ待ち手は、CPU の待ち行列にいたプロセスの後ろ。
     * [addFuelWaiterLocked]）。スレッドを持たないプロセスはその順で CPU の待ち行列に並び、スレッドを持つ待ち手もその順で位置を予約する
     * （[MachineCpu.reserve]。起こされたスレッドが着くまでの間も、待つ者に数える。#742、#737）。
     * 起こすたびに先頭をずらさないのは、ずらすと tick をまたぐ順番が実行の様子（巻き戻して譲るたびに起こす回数）で変わり、プロセスが
     * 1 tick のスライスの数より多いときに配分が偏るため（#47、ADR 0047）。
     *
     * スレッドを持たない待ち手で、燃料待ちに入った step のスレッドがまだ外れていないものに来たら、そこで止める（#956）。その待ち手から後ろは
     * 列に残し、スレッドが外れたら（[fuelWaiterThreadDetachedLocked]）続きを起こす（その tick の燃料が残っていれば。尽きていれば列の前に残り、次の tick に先に起こされる）。止めずに起こすと、その待ち手が CPU の待ち行列に
     * 入るのはスレッドが外れてから（[ProcessRuntime.pendingSchedule]）になり、列で後ろにいる待ち手（スライスを使い切った側）に先を越されて、
     * tick の境目の順がスレッドの外れ方でぶれ、同じ側が続けて得をした
     *
     * 燃料待ちの列から外すのは、CPU の待ち行列へ入れ終えてから（#1327）。途中で投げても（ヒープ不足など）待ち手は列に残り、
     * 次に起こすときにやり直す。入れ終えた印は [ProcessRuntime.fuelReady] で、印の立った待ち手は起こし直さずに外す（二重に動かさない）
     *
     * 投げない（#1327）。呼び手はディスパッチャーのほかに、燃料を返したプロセス、step のスレッドの後始末（[fuelWaiterThreadDetachedLocked]）、
     * quiesce の解除で、例外が届くと、返した側のプロセスが落ちる・スレッドの登録が残る・ディスパッチャーへの知らせが飛ぶ。受け止めて記録し
     * （`Dispatcher.noteFailure`）、残った待ち手はディスパッチャーが次の tick にやり直す。投げた回は 0 を返す
     */
    internal fun wakeFuelWaitersLocked(): Int = try {
        wakeEachFuelWaiterLocked()
    } catch (t: Throwable) {
        scheduler.dispatcher.noteFailure(t)
        0
    }

    /** [wakeFuelWaitersLocked] の中身。途中で投げうる */
    private fun wakeEachFuelWaiterLocked(): Int {
        if (fuelWaiters.isEmpty() || isQuiesced) return 0
        val hasFuel = fuelAccount.estimate(scheduler.now) > 0
        var woken = 0
        fuelWakeBlockedBy = null
        for (rt in fuelWaiters.toList()) {
            if (rt.process.state.isTerminal || rt.fuelReady) {
                leaveFuelWaitLocked(rt)
                continue
            }
            if (!hasFuel && !rt.process.unmetered) {
                // 譲って列に並んだスレッドを持つ待ち手（#1085）は、起こせないまま次の tick の補充までスレッドを持って待つので、ここで燃料待ちに数える
                // （起こされた後に取れなかったときだけ数えると、tick をまたぐ待ちが数え口と状態に出ない）
                if (rt.fuelQueuedYield && !rt.fuelQueuedYieldCounted) {
                    rt.fuelQueuedYieldCounted = true
                    queuedYieldFuelBlocks++
                    scheduler.fuelBlockingWaits.incrementAndGet()
                    rt.process.state = ProcessState.WAITING_FUEL
                }
                continue
            }
            // 数え直しが途中の状態のヒープの上限に当たって、この tick にもう試し直した待ち手（#1095）は、次の tick まで列に残す
            // （同じ台のほかのプロセスが燃料を返すたびに空の step を繰り返さない）。起こすのも止めない（後ろの待ち手は起こす）
            if (rt.gcRecount?.let { !it.reserved && it.heapRetryTick == scheduler.now } == true) continue
            if (rt.fuelWaitThreadless && rt.thread != null) {
                // 燃料待ちに入った step のスレッドがまだ外れていない（#956）: ここで起こすと、CPU の待ち行列に入るのはスレッドが外れてから
                // （pendingSchedule）になり、列で後ろの待ち手に先を越される。この待ち手から後ろは列に残し、スレッドが外れたら続きを起こす
                // （[fuelWaiterThreadDetachedLocked]）
                fuelWakeBlockedBy = rt
                fuelWakeBlocks++
                break
            }
            scheduler.hooks.duringFuelWake?.invoke(this, rt.pid, false)
            if (rt.fuelWaitThreadless) {
                scheduleThreadlessLocked(rt)
            } else {
                // 起き上がりを待たずに、列の順で CPU の待ち行列の位置を取る（#742、#737）。スレッドは acquireCpu で受け取る。
                // 止められたスレッドは CPU に着かない（燃料待ちを例外で抜けた後、終わる前にここへ来うる）。ここで予約すると、
                // 取り消す者がいなくなって CPU が終わったプロセスのものになったままになる。止める印の書き込みもここもカーネルロックの中なので、
                // 印を見て予約しなければ、止められた後の予約は起こらない（印の前の予約は、割り込まれた側の cancelReservation が外す）
                if (!rt.killed) cpu.reserve(rt)
                rt.fuelCondition.signalAll()
            }
            rt.fuelReady = true
            scheduler.hooks.duringFuelWake?.invoke(this, rt.pid, true)
            leaveFuelWaitLocked(rt)
            woken++
        }
        return woken
    }

    /** 燃料待ちの列から外し、列にいる間の印を下ろす。カーネルロックの中で呼ぶ */
    private fun leaveFuelWaitLocked(rt: ProcessRuntime) {
        rt.fuelWaitThreadless = false
        rt.fuelWaitBehindCpu = false
        rt.fuelQueuedYield = false
        fuelWaiters.remove(rt)
    }

    /**
     * 燃料待ちを起こすのを止めた待ち手（[wakeFuelWaitersLocked]。スレッドを持たない待ち手で、燃料待ちに入った step のスレッドがまだ外れていなかったもの。
     * #956）。実行時だけ（保存しない）。カーネルロックの中で読み書きする
     */
    private var fuelWakeBlockedBy: ProcessRuntime? = null

    /** [wakeFuelWaitersLocked] が待ち手で止めた回数（#956。カーネルロックの中で足す。テスト用） */
    private var fuelWakeBlocks = 0L

    /**
     * 燃料待ちを起こすのが待ち手で止まっているか（#956）。止まっている間、その待ち手から後ろはまだ CPU の待ち行列にいないので、
     * スライスを使い切って譲ったスレッドを持つ待ち手は、CPU を返す前に燃料待ちの列の後ろに並ぶ（ProcessRunner の onFuelExhausted。#1085）。カーネルロックの中で呼ぶ
     */
    internal fun isFuelWakeBlockedLocked(): Boolean = fuelWakeBlockedBy != null

    /** 譲って燃料待ちの列に並んだスレッドを持つ待ち手を、起こせないまま燃料待ちに数えた回数（#1085。カーネルロックの中で足す。テスト用） */
    private var queuedYieldFuelBlocks = 0L

    /** [queuedYieldFuelBlocks] の今の値（#1085。テスト用） */
    internal val queuedYieldFuelBlockCount: Long get() = lock.withLockValue { queuedYieldFuelBlocks }

    /** 譲るとき、CPU を返す前に燃料待ちの列へ並んだ回数（#1085。カーネルロックの中で足す。テスト用） */
    private var yieldQueues = 0L

    /** [yieldQueues] の今の値（#1085。テスト用） */
    internal val yieldQueueCount: Long get() = lock.withLockValue { yieldQueues }

    internal fun countYieldQueueLocked() {
        yieldQueues++
    }

    /** 燃料待ちを起こすのを止めている待ち手の pid（いなければ null。#956。テスト用） */
    internal val fuelWakeBlockedPid: Int? get() = lock.withLockValue { fuelWakeBlockedBy?.pid }

    /** [wakeFuelWaitersLocked] が待ち手で止めた回数（#956。テスト用） */
    internal val fuelWakeBlockCount: Long get() = lock.withLockValue { fuelWakeBlocks }

    /**
     * step のスレッドが [rt] から外れた（`rt.thread = null` の直後。カーネルロックの中で呼ぶ）。[rt] で燃料待ちを起こすのを止めていたら、
     * 続きを列の順に起こす（#956）。止めている間も待ち手は燃料待ちの列に残る（スライスを使い切った側は、待つ者がいると見て譲る）
     */
    internal fun fuelWaiterThreadDetachedLocked(rt: ProcessRuntime) {
        if (fuelWakeBlockedBy !== rt) return
        fuelWakeBlockedBy = null
        wakeFuelWaitersLocked()
    }

    /**
     * ディスパッチャーから: 燃料待ちを起こし、まだ残っているか（ディスパッチャーの列に残すか）を返す。
     * 投げたら [inDispatcher] は立ったままで、ディスパッチャーも列に残す。印を下ろした後には、投げうること（確保など）をしない（#1327）
     */
    internal fun dispatchFuelWaiters(): Boolean = lock.withLockValue {
        scheduler.dispatcher.woken.addAndGet(wakeFuelWaitersLocked().toLong())
        val remaining = fuelWaiters.isNotEmpty()
        if (!remaining) inDispatcher = false
        remaining
    }

    /** この台が今取っている、スレッドを持つ待ちの枠の数（#1266）。カーネルロックの中で読み書きする */
    internal var threadHolds: Int = 0
        private set

    /** スレッドを持つ待ちの枠（[MachineScheduler.threadHolds]）を組 [group] で 1 つ取る。取れなければ当たった段を返す。カーネルロックの中で呼ぶ */
    internal fun acquireThreadHoldLocked(group: FairShareGroup): ThreadHoldQuota.Refusal? {
        val refusal = scheduler.threadHolds.tryAcquire(group, threadHolds, config.maxBlockingProcesses)
        if (refusal == null) threadHolds++
        return refusal
    }

    /** [acquireThreadHoldLocked] で取った枠を、取った組 [group] へ返す。カーネルロックの中で呼ぶ */
    internal fun releaseThreadHoldLocked(group: FairShareGroup) {
        threadHolds--
        scheduler.threadHolds.release(group)
    }

    internal fun threadRegisteredLocked() {
        registeredThreads++
    }

    internal fun threadUnregisteredLocked() {
        registeredThreads--
        checkAllDoneLocked()
    }

    /**
     * 最後のプロセスが終わったら STOPPED にする。カーネルロックの中で呼ぶ。
     *
     * 起動の途中（[bootingValue]）でなければ、`/tmp`（RAM に数えるファイルシステム）のマウントを外して RAM を返す（#362）。
     * ディスクなどほかのマウントは、次の起動まで残す。
     * 次の起動を待たずに、止まったマシン・閉じたマシン（`close()` はプロセスの終わりを待たない）が
     * サーバー全体の勘定（[MachineScheduler.memoryAccount]）を持ち続けないようにする。
     * 起動の途中の取り消しは [endBoot] が外す。
     */
    internal fun checkAllDoneLocked() {
        if (kernel.processes.liveCount() > 0) return
        if (!bootingValue) unmountTmpLocked()
        if (stateValue == MachineState.RUNNING || stateValue == MachineState.STOPPING) {
            // 実行の終わり（init が最後に自分で終わったときは stopLocked を通らない。#56）
            endRunLocked()
            setStateLocked(MachineState.STOPPED, null)
        }
        if (registeredThreads == 0) {
            terminated.signalAll()
            maybePostRebootLocked()
        }
    }

    // ---- ディスクの挿し抜きとマウント（#56、ADR 0056）。どれも実行時だけで、保存しない ----

    /**
     * 今挿さっているディスクの表（識別子 → 挿し込み。接続層が渡す順＝スロットの順）。変わらない表を差し替えるだけで、差し替えはカーネルロックの中
     * （[disksChanged]）。ロックを取らずに読むのは、開き手（[openerForCurrentDisks]）・取り消しの確かめ・[insertedDiskIds] だけ。
     * 最初の値は [MachineEnvironment.disks]
     */
    @Volatile
    private var inserted: Map<String, Insertion> = LinkedHashMap<String, Insertion>().also { map ->
        for ((diskId, disk) in environment.disks.disks) map[diskId] = Insertion(diskId, disk)
    }

    /** 今挿さっているディスクの識別子（GameTest・GUI 用。ロックを取らずに読む写し） */
    public val insertedDiskIds: Set<String> get() = inserted.keys

    /** ディスク [diskId] のマウントの位置（GameTest 用）。マウントしていなければ `null`。カーネルロックを取って読む */
    public fun mountPointOfDisk(diskId: String): String? = lock.withLockValue { kernel.mounts.bySource(diskSource(diskId))?.point?.toString() }

    /**
     * 実行の世代（#56）。実行の終わりと段の始め（[endRunLocked]）で進める。予約（[DiskClaim]）を作ったときの世代と違えば、
     * その予約の開き手は取り消された。ロックを取らずに読む（開き手の取り消しの確かめ）
     */
    @Volatile
    private var runGeneration = 0L

    /** ディスクの識別子 → 開いている途中の持ち主（カーネルロックの中だけ）。同じディスクを2つの持ち主が同時に開かない（ADR 0052 のリース） */
    private val diskClaims = HashMap<String, DiskClaim>()

    /**
     * この起動・復元が頼るディスク（カーネルロックの中だけ）。段の印（[bootingValue]・[restoringValue]）を立てるのと同じ区間で今の表の
     * 識別子に入れ直し、段の予約（[claimPhaseDisk]）のたびに足す。起動・復元の途中にここにある識別子が抜けたら止める（[disksChanged]）
     */
    private var phaseDisks: MutableSet<String> = HashSet()

    /** 自動マウントの仕事（[reconcileMounts]）を、起動用のスレッドに積んだか（積むのは1台に1つ） */
    private val autoMountScheduled = AtomicBoolean()

    /** 自動マウントの仕事を走らせた回数（テスト用） */
    internal val autoMountRuns = AtomicInteger()

    /** 自動マウントの仕事を最後まで走らせ終えた回数（後始末 [unmountStaleDisksLocked] とマウントの後。テスト用） */
    internal val autoMountFinished = AtomicInteger()

    /** 開いている途中の予約の数（テスト用） */
    internal val diskClaimCount: Int get() = lock.withLockValue { diskClaims.size }

    /** 挿し込み1回（識別子と実体）。抜いたら [cancelled] が立つ。同じ識別子を挿し直したら別の挿し込み */
    internal class Insertion(val diskId: String, val disk: ResolvedDisk) {
        /** 抜かれた（ロックを取らずに読む） */
        @Volatile
        var cancelled = false

        /** この実行で、自動マウント・起動のマウントを済ませた（試した）。カーネルロックの中だけ */
        var handled = false
    }

    /** 開く処理1回ごとの予約（持ち主の印）。[insertion] は挿し込みのないもの（同梱イメージ・テストのフック）なら `null` */
    internal class DiskClaim(val diskId: String, val insertion: Insertion?, val generation: Long)

    /** 実行の終わり・段の始め（カーネルロックの中）: 世代を進め、予約を空にする（#56） */
    private fun endRunLocked() {
        runGeneration++
        diskClaims.clear()
    }

    /** 段の始め（[boot]・[coldBootAfterRestore]・[restore] の、段の印を立てる区間。カーネルロックの中） */
    private fun beginPhaseDisksLocked() {
        endRunLocked()
        phaseDisks = HashSet(inserted.keys)
        for (insertion in inserted.values) insertion.handled = false
    }

    /**
     * 今の表からディスクを開く口。テストのフック（[KernelTestHooks.bootVolumes]）があればそれ、なければ今の表（[inserted]）を引く
     * [BootVolumeOpener.forDisks]（開くたびに今の表を読む）
     */
    internal fun openerForCurrentDisks(): BootVolumeOpener =
        scheduler.hooks.bootVolumes
            ?: BootVolumeOpener.forDisks(DiskResolver { inserted[it]?.disk }, hostFiles, scheduler.config.diskSpace, ::noteDiskFolderMissing)

    /**
     * あるはずのディスクのフォルダがなく、空で作ったことを知らせる（#1319。カーネルロックの外）。起動の途中ならコンソールにも出す。
     * コンソールはプレイヤーが見るので、ホストの絶対パスは WARN だけに書く
     */
    private fun noteDiskFolderMissing(diskId: String, directory: Path) {
        LOG.log(System.Logger.Level.WARNING, "マシン $id のディスク $diskId のフォルダがないので、空で作った: ${directory.toAbsolutePath()}")
        if (isBooting) writeConsoleLine("kibi: disk folder was missing, created empty: disks/$diskId")
    }

    /**
     * [diskId] を予約する（カーネルロックの中）。[insertion] があれば、それがまだ今の表にあって抜かれていないことを確かめる。
     * もうマウントしている・ほかの持ち主が予約しているなら `null`。[phase] なら同じ区間で [phaseDisks] に足す（段の予約）
     */
    private fun claimLocked(diskId: String, insertion: Insertion?, phase: Boolean): DiskClaim? {
        if (insertion != null && (inserted[diskId] !== insertion || insertion.cancelled)) return null
        if (diskClaims.containsKey(diskId)) return null
        if (kernel.mounts.bySource(diskSource(diskId)) != null) return null
        val claim = DiskClaim(diskId, insertion, runGeneration)
        diskClaims[diskId] = claim
        if (phase) phaseDisks.add(diskId)
        return claim
    }

    /** [claim] を外す（カーネルロックの中）。もう外れていた・ほかの持ち主のものなら何もしない */
    private fun releaseLocked(claim: DiskClaim) {
        diskClaims.remove(claim.diskId, claim)
    }

    /** [claim] がまだ生きているか（世代が同じ・挿し込みが抜かれていない・予約が残っている。カーネルロックの中） */
    private fun claimAliveLocked(claim: DiskClaim): Boolean =
        claim.generation == runGeneration && insertionAliveLocked(claim) && diskClaims[claim.diskId] === claim

    private fun insertionAliveLocked(claim: DiskClaim): Boolean {
        val insertion = claim.insertion ?: return true
        return inserted[claim.diskId] === insertion && !insertion.cancelled
    }

    /**
     * 開き終えた [claim] を、自動マウント・システムコールでマウントしてよいか（カーネルロックの中）。RUNNING で起動・復元の途中でなく、
     * 予約が生きている。マウントの位置が空いているかは、呼び手が別に確かめる（#56）
     */
    private fun canMountClaimLocked(claim: DiskClaim): Boolean = runningSteadyLocked() && claimAliveLocked(claim)

    /** RUNNING で起動・復元の途中でない（自動マウント・システムコールのマウントとディスクのイベントを出してよい）。カーネルロックの中 */
    private fun runningSteadyLocked(): Boolean = stateValue == MachineState.RUNNING && !bootingValue && !restoreTransient

    /** [claim] の開き手の取り消しの確かめ（リースのロックの中で呼ばれる。volatile を読むだけ。ADR 0052） */
    private fun claimCancelled(claim: DiskClaim): Boolean =
        claim.generation != runGeneration || claim.insertion?.cancelled == true

    /**
     * 段の予約（起動の根の候補・`/home`・`/mnt`、復元の保存した表の `disk:`）。どのスレッドから呼んでもよい（ロックを自分で取る）。
     * 今の表にない識別子は、同梱イメージ（`image:`）かテストのフックがあるときだけ予約する。予約できなければ `null`（開けないとして扱う）
     */
    internal fun claimPhaseDisk(diskId: String): DiskClaim? = lock.withLockValue {
        val insertion = inserted[diskId]
        if (insertion == null && !diskId.startsWith(BootConfig.IMAGE_DISK_PREFIX) && scheduler.hooks.bootVolumes == null) {
            return@withLockValue null
        }
        claimLocked(diskId, insertion, phase = true)
    }

    /** 予約を外す（ロックを自分で取る） */
    internal fun releaseDiskClaim(claim: DiskClaim): Unit = lock.withLockValue { releaseLocked(claim) }

    /** 予約をまとめて外す（ロックを自分で取る。復元の失敗・取り消し） */
    internal fun releaseDiskClaims(claims: List<DiskClaim>) {
        if (claims.isEmpty()) return
        lock.withLockValue { for (claim in claims) releaseLocked(claim) }
    }

    /** 起動の段の予約 [claim] の取り消しの確かめ（起動の取り消しか、予約の取り消し） */
    internal fun bootClaimCancelled(claim: DiskClaim): () -> Boolean = { bootCancelled || claimCancelled(claim) }

    /** 復元の段の予約 [claim] の取り消しの確かめ */
    internal fun restoreClaimCancelled(claim: DiskClaim): () -> Boolean = { isRestoreCancelled || claimCancelled(claim) }

    /** 段の予約 [claim] が取り消された（開いた後の確かめ。ロックを取らずに読む） */
    internal fun isClaimCancelled(claim: DiskClaim): Boolean = claimCancelled(claim)

    /** 起動の段の予約 [claim] がまだ生きているか（ロックを自分で取る） */
    internal fun isPhaseClaimAlive(claim: DiskClaim): Boolean = lock.withLockValue { claimAliveLocked(claim) }

    /** 起動の途中に `/mnt` へマウントする候補（今の表のうち、まだ扱っておらず、マウントも予約もしていないもの。表の順＝スロットの順） */
    internal fun bootMountCandidates(): List<String> = lock.withLockValue {
        inserted.values.filter {
            !it.handled && kernel.mounts.bySource(diskSource(it.diskId)) == null && !diskClaims.containsKey(it.diskId)
        }.map { it.diskId }
    }

    /** [claim] の挿し込みを、この実行で扱った（自動マウントしない）印にする（カーネルロックの中） */
    private fun markHandledLocked(claim: DiskClaim) {
        val insertion = claim.insertion ?: return
        if (inserted[claim.diskId] === insertion) insertion.handled = true
    }

    /**
     * 起動の途中に、[claim]（段の予約）のディスクを `/mnt/<名前>` にマウントする（起動用のスレッドから。#56）。イベントは出さない
     * （ゲストがまだいない）。開けない・位置が使えないときは、マウントせずに続ける。起動が取り消されたら [BootCancelledException]
     */
    internal fun mountBootDisk(claim: DiskClaim) {
        val result = try {
            mountUnderMnt(claim, bootClaimCancelled(claim)) { !bootCancelled && claimAliveLocked(claim) }
        } finally {
            lock.withLockValue {
                markHandledLocked(claim)
                releaseLocked(claim)
            }
        }
        if (result == MntResult.SILENT && bootCancelled) throw BootCancelledException()
    }

    /** [mountUnderMnt] の結果 */
    private enum class MntResult {
        /** マウントした（予約は外した） */
        MOUNTED,

        /** 開けない・位置が使えない（開いたものは閉じた） */
        FAILED,

        /** 取り消された・マウントしてよい状態でなくなった（開いたものは閉じた） */
        SILENT,
    }

    /**
     * [claim] のディスクを開いて `/mnt/<識別子の先頭8文字>` にマウントする（ロックの外から。#56、ADR 0056）。名前を決め、ロックの外で
     * 位置を確かめて開き、ロックの中で [canMountLocked] と位置が空いていることを確かめてマウントする（同じ区間で予約を外し、
     * [onMountedLocked] を呼ぶ）。位置が埋まっていたら、開いたものを持ったまま名前を延ばしてやり直す（上限つき）。
     * マウントしなかったら、開いたものをロックの外で閉じる。マウントしなかったときの予約は外さない（呼び手が外す）
     */
    private fun mountUnderMnt(
        claim: DiskClaim,
        cancelled: () -> Boolean,
        onMountedLocked: (VfsPath) -> Unit = {},
        canMountLocked: () -> Boolean,
    ): MntResult {
        val names = autoMountPoints(claim.diskId)
        var volume: BootVolume? = null
        var result = MntResult.FAILED
        try {
            var index = 0
            var tries = 0
            while (true) {
                // 名前を決める（ロックの中で、表のすべての位置と比べる）
                val next = lock.withLockValue {
                    if (!canMountLocked()) return@withLockValue -1
                    var i = index
                    while (i < names.size && kernel.mounts.at(names[i]) != null) i++
                    i
                }
                if (next < 0) {
                    result = MntResult.SILENT
                    return result
                }
                if (next >= names.size || ++tries > MAX_AUTO_MOUNT_TRIES) return result
                index = next
                val point = names[index]
                try {
                    vfs.checkMountPoint(point)
                } catch (e: FsException) {
                    return result
                }
                val opened = volume ?: run {
                    val v = try {
                        openerForCurrentDisks().open(claim.diskId, cancelled)
                    } catch (e: Exception) {
                        null
                    }
                    if (v == null) {
                        if (cancelled()) result = MntResult.SILENT
                        return result
                    }
                    volume = v
                    v
                }
                val mounted: Boolean? = lock.withLockValue {
                    if (!canMountLocked()) return@withLockValue null
                    if (kernel.mounts.at(point) != null) return@withLockValue false
                    vfs.mountLocked(point, opened.fs, opened.readOnly, diskSource(claim.diskId))
                    releaseLocked(claim)
                    onMountedLocked(point)
                    true
                }
                when (mounted) {
                    null -> {
                        result = MntResult.SILENT
                        return result
                    }
                    true -> {
                        result = MntResult.MOUNTED
                        return result
                    }
                    false -> index++
                }
            }
        } finally {
            if (result != MntResult.MOUNTED) volume?.fs?.retire()
        }
    }

    /**
     * ディスクの挿し抜き（メインスレッドから。`ComputerCase.partsChanged`。#56）。今挿さっているディスクの表を [disks] に差し替える。
     * 止めるべきなら `true`（抜けたディスクが `/`・`/home` にマウントしてある、または起動・復元の途中でそれが頼るディスク）。
     * 止めないときは、RUNNING で起動・復元の途中でなければ、抜けたディスクを外して `disk-removed` を出し、増えたら自動マウントの仕事を積む。
     * それ以外の状態では、表の差し替え・取り消しの印・予約の解除だけをする。これらは1つのカーネルロックの区間で行う
     * （µs。例外はメインスレッドに漏らさない）
     */
    internal fun disksChanged(disks: DiskSnapshot): Boolean = try {
        lock.withLockValue { disksChangedLocked(disks) }
    } catch (e: RuntimeException) {
        LOG.log(System.Logger.Level.ERROR, "マシン $id のディスクの挿し抜きを扱えない: $e")
        false
    }

    private fun disksChangedLocked(disks: DiskSnapshot): Boolean {
        val old = inserted
        if (old.keys == disks.disks.keys) {
            // 同じ組み合わせのまま並び（スロット）だけ変わったら、挿し込みはそのままに並びだけ直す（list-disks の順。#453）
            if (old.keys.toList() != disks.disks.keys.toList()) {
                inserted = LinkedHashMap<String, Insertion>().also { map -> for (diskId in disks.disks.keys) map[diskId] = old.getValue(diskId) }
            }
            return false
        }
        val next = LinkedHashMap<String, Insertion>()
        for ((diskId, disk) in disks.disks) next[diskId] = old[diskId] ?: Insertion(diskId, disk)
        val removed = old.values.filter { next[it.diskId] !== it }
        val added = next.values.any { old[it.diskId] !== it }
        inserted = next
        for (insertion in removed) {
            insertion.cancelled = true
            // どの持ち主の予約でも外す（持ち主は後で remove(id, claim) で外すので、新しい持ち主のものを消さない）
            diskClaims.remove(insertion.diskId)
        }
        val phase = bootingValue || restoreTransient
        for (insertion in removed) {
            val source = diskSource(insertion.diskId)
            // /home は FS の規則で比べる（根がディスクなら /HOME に置いたものも /home のマウント。#606）
            val essential = kernel.mounts.entries.any { it.source == source && (it.point == VfsPath.ROOT || kernel.mounts.isAt(it, MachineLimits.HOME_PATH)) }
            if (essential || (phase && insertion.diskId in phaseDisks)) return true
        }
        if (!runningSteadyLocked()) return false
        for (insertion in removed) {
            val entry = kernel.mounts.bySource(diskSource(insertion.diskId))
            val point = if (entry != null) {
                vfs.unmountForcedLocked(entry.id)
                entry.point.toString()
            } else {
                ""
            }
            postDiskEventLocked(DiskEvents.REMOVED, insertion.diskId, point)
        }
        if (added) scheduleAutoMount()
        return false
    }

    /** ディスクのイベント（[DiskEvents]）を出す（カーネルロックの中） */
    private fun postDiskEventLocked(kind: String, diskId: String, point: String) {
        val values = listOf(EventValue.Text(diskId), EventValue.Text(point))
        kernel.events.post(KernelEvent(kind, DiskEvents.SOURCE, values), kernel.objects, wakeSink)
    }

    /** 自動マウントの仕事を積む（カーネルロックの中から呼んでよい。積むだけで待たない。積むのは1台に1つ） */
    private fun scheduleAutoMount() {
        if (!autoMountScheduled.compareAndSet(false, true)) return
        val job = Runnable {
            // 印を下ろしてから状態を読む（下ろした後の挿し込みは、もう1回積まれる）
            autoMountScheduled.set(false)
            autoMountRuns.incrementAndGet()
            try {
                reconcileMounts()
            } finally {
                autoMountFinished.incrementAndGet()
            }
        }
        try {
            scheduler.bootExecutor.execute(job)
        } catch (e: RejectedExecutionException) {
            // スケジューラが閉じた: 何も開いていないので印を戻すだけ
            autoMountScheduled.set(false)
        }
    }

    /** 予約をマウントせずに外したとき（カーネルロックの中）: 飛ばされた挿し込みが残っていれば、自動マウントの仕事を積み直す */
    private fun rescheduleAutoMountLocked() {
        if (!runningSteadyLocked()) return
        if (inserted.values.any { !it.handled && !diskClaims.containsKey(it.diskId) }) scheduleAutoMount()
    }

    /**
     * 自動マウントの仕事（起動用のスレッドで。#56）。今の表のうち、この実行でまだ扱っていない挿し込みを1つずつ `/mnt/<名前>` にマウントし、
     * `disk-inserted` を出す。RUNNING で起動・復元の途中でなければ何もしない
     */
    private fun reconcileMounts() {
        // フックで開くテストは、表にないディスクも開いてマウントするので、表にないマウントを外さない
        val cleanup = scheduler.hooks.bootVolumes == null
        while (true) {
            val claim = lock.withLockValue {
                if (!runningSteadyLocked()) return
                if (cleanup) unmountStaleDisksLocked()
                val firmwareRoot = kernel.mounts.at(VfsPath.ROOT)?.source == MachineLimits.FIRMWARE_SOURCE
                for (insertion in inserted.values) {
                    if (insertion.handled) continue
                    val existing = kernel.mounts.bySource(diskSource(insertion.diskId))
                    if (existing != null) {
                        // システムコールでマウントしたものなど
                        insertion.handled = true
                        postDiskEventLocked(DiskEvents.INSERTED, insertion.diskId, existing.point.toString())
                        continue
                    }
                    if (firmwareRoot) {
                        // プログラムだけの起動（ADR 0099）: ディスクは自動でマウントしない。開かず、位置の空の disk-inserted で知らせるだけ
                        insertion.handled = true
                        postDiskEventLocked(DiskEvents.INSERTED, insertion.diskId, "")
                        continue
                    }
                    // ほかの持ち主が開いている途中なら飛ばす（その持ち主がマウントせずに外したら積み直される）
                    val c = claimLocked(insertion.diskId, insertion, phase = false) ?: continue
                    insertion.handled = true
                    return@withLockValue c
                }
                null
            } ?: return
            autoMount(claim)
        }
    }

    /** 今の表にない `disk:` のマウント（`/`・`/home`（FS の規則で比べる。#606）・同梱イメージ以外）を外して `disk-removed` を出す（カーネルロックの中） */
    private fun unmountStaleDisksLocked() {
        for (entry in kernel.mounts.entries.toList()) {
            if (!entry.source.startsWith(MachineLimits.DISK_SOURCE_PREFIX)) continue
            if (entry.point == VfsPath.ROOT || kernel.mounts.isAt(entry, MachineLimits.HOME_PATH)) continue
            val diskId = entry.source.substring(MachineLimits.DISK_SOURCE_PREFIX.length)
            if (diskId.startsWith(BootConfig.IMAGE_DISK_PREFIX) || inserted.containsKey(diskId)) continue
            vfs.unmountForcedLocked(entry.id)
            postDiskEventLocked(DiskEvents.REMOVED, diskId, entry.point.toString())
        }
    }

    /** 予約 [claim] のディスクを自動マウントする（起動用のスレッドで、ロックの外から） */
    private fun autoMount(claim: DiskClaim) {
        var result = MntResult.SILENT
        try {
            result = mountUnderMnt(
                claim,
                cancelled = { claimCancelled(claim) },
                onMountedLocked = { point -> postDiskEventLocked(DiskEvents.INSERTED, claim.diskId, point.toString()) },
                canMountLocked = { canMountClaimLocked(claim) },
            )
        } catch (e: RuntimeException) {
            reportGuestLog(GuestLogLimiter.Kind.AUTO_MOUNT) { "マシン $id のディスク ${claim.diskId} を自動マウントできない: $e" }
            result = MntResult.FAILED
        } finally {
            lock.withLockValue {
                // 位置が使えない・開けない: マウントせずに知らせる（RUNNING の挿し込み1つにつき disk-inserted は1回）
                val report = result == MntResult.FAILED && runningSteadyLocked() &&
                    claim.generation == runGeneration && insertionAliveLocked(claim)
                releaseLocked(claim)
                if (report) postDiskEventLocked(DiskEvents.INSERTED, claim.diskId, "")
                if (result != MntResult.MOUNTED) rescheduleAutoMountLocked()
            }
        }
    }

    /**
     * システムコールの `mount`（プロセスのスレッドから。#56、ADR 0056）。[source] はその台に今挿さっている `disk:<識別子>` だけ。
     * ディスクはこのスレッドで同期に開く（`path_open` と同じ）。[readOnly] が偽でも、開いたものが読み取り専用ならそのままマウントする。
     * カーネルロックを持たずに呼ぶ
     *
     * @return マウントしたディスクの項目（ファイル・ディレクトリ）の数。開いたときに木をたどった量で、呼び手が燃料を払う目安にする
     *   （ホストのディスクでないものは 0）
     * @throws FsException 挿さっていない・`disk:` でない・同梱イメージ（`NOENT`）、もうマウント中・ほかの持ち主が開いている途中・
     *   位置にもうマウントがある（`BUSY`）、位置がディレクトリでない（`NOTDIR`）、開けない・途中で抜かれた・マシンが止まった（`IO`）
     */
    @Throws(FsException::class)
    internal fun mountDisk(source: String, point: VfsPath, readOnly: Boolean): Int {
        check(!lock.isHeldByCurrentThread) { "カーネルロックを持ったまま mount を呼ばない" }
        if (!source.startsWith(MachineLimits.DISK_SOURCE_PREFIX)) fsError(Errno.NOENT, "$source はディスクではない")
        val diskId = source.substring(MachineLimits.DISK_SOURCE_PREFIX.length)
        if (diskId.startsWith(BootConfig.IMAGE_DISK_PREFIX)) fsError(Errno.NOENT, "$source は挿さっていない")
        val claim = lock.withLockValue {
            // 入口の確かめ（rt.killed）の後に止まったマシンでは予約を取らない。止まった後の予約は新しい世代を持つので取り消されず、
            // 開くとリースの世代を進めて、同じディスクを開いた次の台を IO にしてしまう（ADR 0052、不変条件 (d)）
            if (!runningSteadyLocked()) fsError(Errno.IO, "マシンが止まった")
            val insertion = inserted[diskId] ?: fsError(Errno.NOENT, "$source は挿さっていない")
            if (diskClaims.containsKey(diskId) || kernel.mounts.bySource(source) != null) fsError(Errno.BUSY, "$source は使用中")
            claimLocked(diskId, insertion, phase = false) ?: fsError(Errno.NOENT, "$source は挿さっていない")
        }
        var volume: BootVolume? = null
        var mounted = false
        try {
            vfs.checkMountPoint(point)
            val v = try {
                openerForCurrentDisks().open(diskId) { claimCancelled(claim) }
            } catch (e: Exception) {
                null
            } ?: fsError(Errno.IO, "$source を開けない")
            volume = v
            lock.withLockValue {
                if (!canMountClaimLocked(claim)) fsError(Errno.IO, "$source は抜かれた・マシンが止まった")
                if (kernel.mounts.at(point) != null) fsError(Errno.BUSY, "$point にはもうマウントがある")
                vfs.mountLocked(point, v.fs, readOnly || v.readOnly, source)
                mounted = true
                releaseLocked(claim)
            }
            return (v.fs as? DiskFileSystem)?.usedEntries ?: 0
        } finally {
            if (!mounted) volume?.fs?.retire()
            lock.withLockValue {
                releaseLocked(claim)
                // マウントできなかったときも、できたときも積み直す: 自動マウントの仕事がこの予約に阻まれて飛ばした挿し込みが残っていれば、
                // 仕事はマウント済みを見つけて disk-inserted を出し、扱った印を付ける（できたときに積まないと、次の挿し込みまで届かない）
                rescheduleAutoMountLocked()
            }
        }
    }

    /**
     * システムコールの `unmount`（プロセスのスレッドから。#56）。開いたファイルがあっても外す（その後の操作は `IO`。ADR 0051）
     *
     * @throws FsException マウントの位置でない（`INVAL`）、下にマウントがある・`/` か `tmp`・`dev` のマウント（`BUSY`）
     */
    @Throws(FsException::class)
    internal fun unmountAt(point: VfsPath): Unit = lock.withLockValue {
        val entry = kernel.mounts.at(point) ?: fsError(Errno.INVAL, "$point はマウントの位置ではない")
        if (entry.point == VfsPath.ROOT || entry.source == MachineLimits.TMP_SOURCE || entry.source == MachineLimits.DEV_SOURCE) {
            fsError(Errno.BUSY, "$point は外せない")
        }
        vfs.unmount(entry.id)
    }

    private fun diskSource(diskId: String): String = MachineLimits.DISK_SOURCE_PREFIX + diskId

    // ---- マウントとディスクの一覧（#453、ADR 0453） ----

    /** ロックの中で写したマウント1つと、そのファイルシステム（つながっていなければ `null`）。容量はロックの外で読む */
    internal class MountRef(val entry: MountEntry, val fs: FileSystem?)

    /** マウントの表の写し（足した順。カーネルロックの中）。表の実体は外へ出さない */
    internal fun listMountsLocked(): List<MountRef> = kernel.mounts.entries.map { MountRef(it, vfs.fileSystemLocked(it.id)) }

    /** 挿さっているディスクの写し（スロットの順。カーネルロックの中）。ディスクは開かない */
    internal fun listDisksLocked(): List<DiskListing> = inserted.values.map {
        DiskListing(it.diskId, it.disk.capacityBytes, it.disk.maxEntries, kernel.mounts.bySource(diskSource(it.diskId))?.point?.toString())
    }

    /**
     * マウントの一覧（`list-mounts`。足した順）。待たない。カーネルロックを持たずに呼ぶ（`cabi_realloc` の中からも呼べる）。
     * ロックの中で表を写し、ロックを放してから各ファイルシステムの容量（[FileSystem.usage]。I/O なし）を読む。
     * 読んだ後に、もう一度短くロックを取り、その間に外れたマウントの容量を `null` にする（外したファイルシステムの数を見せない）
     */
    internal fun listMounts(): List<MountListing> {
        check(!lock.isHeldByCurrentThread) { "カーネルロックを持ったまま list-mounts を呼ばない" }
        val refs = lock.withLockValue { listMountsLocked() }
        val usages = refs.map { it.fs?.usage() }
        val alive = lock.withLockValue { refs.map { kernel.mounts[it.entry.id] === it.entry && vfs.fileSystemLocked(it.entry.id) === it.fs } }
        return refs.mapIndexed { i, r ->
            MountListing(
                id = r.entry.id,
                point = r.entry.point.toString(),
                source = r.entry.source,
                readOnly = r.entry.readOnly || r.fs?.readOnly == true,
                usage = if (alive[i]) usages[i] else null,
            )
        }
    }

    /** 挿さっているディスクの一覧（`list-disks`。スロットの順）。待たない。カーネルロックを短く取り、写してから放す */
    internal fun listDisks(): List<DiskListing> = lock.withLockValue { listDisksLocked() }

    // ---- 起動・init の終わり・再起動（#49） ----

    /** 起動の途中で取り消された */
    internal val isBootCancelled: Boolean get() = bootCancelled

    /**
     * プロセス [process] が終わった（`ProcessRunner.finishLocked` から。カーネルロックの中）。
     *
     * - init が `stop()`・再起動によらずに終わったら、コンソールに書いて、残りのプロセスをすべて止める
     * - init でないプロセスが例外で `CRASHED` になったら、理由をコンソールに書く（#41）。ほかのプロセスはそのまま
     *
     * - init でないプロセスが 0 以外の終了コードで終わり、[exitNote] があれば（`memory.grow` を RAM の上限で断られていた。#407）、そう書く
     *
     * @param crashReason `CRASHED` の理由（[crashReason][pro.ikili.kibicomputers.core.kernel.process.crashReason]）。それ以外は `null`
     * @param exitNote `EXITED` で 0 以外の終了コードのときに添える文（メモリ不足。#407）。なければ `null`
     */
    internal fun onProcessFinishedLocked(process: Process, crashReason: String?, exitNote: String?) {
        val isInit = kernel.initPid != 0 && process.pid == kernel.initPid && process.parentPid == 0
        if (isInit) kernel.initPid = 0
        // STOPPING（stop()・reboot()）と CRASHED（カーネルの不整合）では何も言わない
        if (stateValue != MachineState.RUNNING) return
        val note = if (exitNote != null) " ($exitNote)" else ""
        if (!isInit) {
            when {
                process.state == ProcessState.CRASHED -> writeConsoleLine("kibi: ${processLabel(process)} crashed: ${crashReason ?: "unknown"}")
                process.state == ProcessState.EXITED && exitNote != null ->
                    writeConsoleLine("kibi: ${processLabel(process)} exited with code ${process.exitCode}$note")
            }
            return
        }
        val message = when (process.state) {
            ProcessState.EXITED -> "kibi: init exited with code ${process.exitCode}$note"
            ProcessState.CRASHED -> "kibi: init crashed: ${crashReason ?: "unknown"}"
            else -> "kibi: init was killed"
        }
        writeConsoleLine(message)
        if (kernel.processes.liveCount() > 0) stopLocked(null)
    }

    /** コンソールのメッセージでプロセスを指す名前（`argv[0] (pid n)`。引数がなければ `pid n`） */
    private fun processLabel(process: Process): String {
        val name = process.args.firstOrNull()?.takeIf { it.isNotEmpty() }?.let(::sanitizeForConsole)
        return if (name == null) "pid ${process.pid}" else "$name (pid ${process.pid})"
    }

    /** 制御文字を `?` にし、長すぎれば切る（プレイヤーが決めた名前で端末を操作させない） */
    private fun sanitizeForConsole(s: String): String {
        val cleaned = buildString {
            for (c in s) append(if (Character.isISOControl(c)) '?' else c)
        }
        return if (cleaned.length <= MAX_LABEL_CHARS) cleaned else cleaned.take(MAX_LABEL_CHARS) + "..."
    }

    /**
     * 再起動を求められていて、プロセスもスレッドも残っていなければ、再起動の求めを通知の列に積む（カーネルロックの中）。
     * 短い間に繰り返していれば、積まずに期限の tick まで遅らせる（[RebootBackoff]。#635）。どのスレッドからも呼ばれるので、
     * ここでは期限を決めるだけで、host は呼ばない
     */
    private fun maybePostRebootLocked() {
        if (!rebootRequested || bootingValue || stateValue != MachineState.STOPPED) return
        if (kernel.processes.liveCount() > 0 || registeredThreads > 0) return
        if (rebootNotified) {
            // もう通知を積んだか、遅らせている（重ねて呼んだ reboot）。今の予定のままにし、借りも増やさない
            rebootRequested = false
            return
        }
        val step = (scheduler.options.rebootBackoff ?: scheduler.config.rebootBackoff).next(rebootDebtTicks, pendingRebootRanTicks.coerceAtLeast(0))
        rebootDebtTicks = step.debtTicks
        pendingRebootRanTicks = -1L
        initStartTick = -1L
        // 通知の印を立ててから求めの印を下ろす（この順番は不変条件。ロックを取らずに読む [isRunningBootingOrRebooting] が、
        // 間で「再起動の途中でない」と見ないため。#626）
        rebootNotified = true
        scheduler.hooks.duringRebootPost?.invoke(this)
        rebootRequested = false
        if (step.delayTicks > 0) {
            // 待つ間も rebootNotified は立てたまま（再起動の途中。保存しない・isRebootPending・stop で取り消す、は今までどおり）
            val due = scheduler.now + step.delayTicks
            rebootDueTick = due
            scheduler.wakeAtTick(this, due)
        } else {
            postNotification(HostNotification.RebootRequested)
        }
    }

    /**
     * 遅らせた再起動の期限の tick に、[MachineScheduler] がメインスレッドから呼ぶ（#635）。まだ待っていて期限が来ていれば、
     * 再起動の通知を積む（同じ tick の中で配る）。取り消された・起動し直した・新しい期限に替わったなら何もしない
     */
    internal fun wakeDeferredReboot() {
        lock.withLockValue {
            val due = rebootDueTick
            if (!rebootNotified || due == 0L || scheduler.now < due) return@withLockValue
            rebootDueTick = 0L
            postNotification(HostNotification.RebootRequested)
        }
    }

    /** テスト用: 遅らせている再起動の期限の tick（遅らせていなければ `0`） */
    internal val deferredRebootDueTick: Long get() = lock.withLockValue { rebootDueTick }

    /** テスト用: 再起動の借り（tick）。借りのあるマシンを、再起動を重ねずに作るために書き換えられる */
    internal var rebootDebt: Long
        get() = lock.withLockValue { rebootDebtTicks }
        set(value) = lock.withLockValue { rebootDebtTicks = value }

    /** テスト用: 今の init が動き始めた tick（動いていなければ `-1`） */
    internal val initStartedTick: Long get() = lock.withLockValue { initStartTick }

    /**
     * 起動の手順の始め（起動用のスレッドから）。前の起動のスレッドが登録を外すのを待ち、ゾンビを外して pid を 1 に戻し、
     * マウントをすべて外す（コンソールの TTY は残す）。取り消されたら `false`
     */
    internal fun beginBoot(): Boolean = lock.withLockValue {
        try {
            while (registeredThreads > 0 && !bootCancelled && !scheduler.isClosed) terminated.awaitNanos(BOOT_WAIT_NANOS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return@withLockValue false
        }
        if (bootCancelled || scheduler.isClosed) return@withLockValue false
        check(kernel.processes.liveCount() == 0) { "起動の前に終わっていないプロセスがある" }
        for (rt in runtimes.values) {
            rt.dedicatedThread?.let { retiredThreads += it }
            runner.releaseRetainedCode(rt)
        }
        retiredThreads.removeAll { !it.isAlive }
        runtimes.clear()
        fuelWaiters.removeAll { it.process.state.isTerminal }
        // 前の起動のゾンビの ProcessObject を返す（#46）
        for (process in kernel.processes.all()) {
            if (process.objectId != 0 && kernel.objects[process.objectId] != null) kernel.objects.release(process.objectId, wakeSink)
        }
        kernel.processes.reset()
        // 起動からの経過を 0 に戻す（ADR 0064）
        kernel.clocks.resetUptime(scheduler.now)
        // 閉じたイベントキューの ID を索引から外す（ADR 0063）
        kernel.events.sweep(kernel.objects)
        kernel.initPid = 0
        unmountAllLocked()
        if (kernel.consoleTtyId != 0) consoleTtyLocked().foregroundGroup = 0
        true
    }

    /**
     * 起動ディスク [diskId] の [volume] を `/` にマウントする（起動用のスレッドから）。[claim] はその段の予約で、同じ区間で外す（#56）。
     * 取り消されていた・予約が外れていた（途中で抜かれた）なら何もせず `false`
     */
    internal fun mountBootRoot(diskId: String, volume: BootVolume, claim: DiskClaim): Boolean {
        // 位置の確かめ（ファイルシステムを呼ぶことがある）はロックの外、表を変えるのはロックの中（#52）
        vfs.checkMountPoint(VfsPath.ROOT)
        return lock.withLockValue {
            if (bootCancelled || !claimAliveLocked(claim)) return@withLockValue false
            vfs.mountLocked(VfsPath.ROOT, volume.fs, volume.readOnly, "${MachineLimits.DISK_SOURCE_PREFIX}$diskId")
            markHandledLocked(claim)
            releaseLocked(claim)
            true
        }
    }

    /**
     * 起動部品のプログラムを置いた [fs] を `/` にマウントする（起動用のスレッドから。プログラムだけの起動。#99）。
     * ディスクではないので予約は要らない。取り消されていたら何もせず `false`
     */
    internal fun mountFirmwareRoot(fs: FileSystem): Boolean {
        vfs.checkMountPoint(VfsPath.ROOT)
        return lock.withLockValue {
            if (bootCancelled) return@withLockValue false
            vfs.mountLocked(VfsPath.ROOT, fs, readOnly = true, source = MachineLimits.FIRMWARE_SOURCE)
            true
        }
    }

    /**
     * 空の `/tmp`（[TmpFileSystem]。中身は RAM に数える。#53）を [MachineLimits.TMP_PATH] にマウントする（起動用のスレッドから、根のマウントの後）。
     * 根のディスクの `/tmp` がディレクトリ以外のものなら、マウントせずにその [Errno] を返す（起動は続ける）
     */
    internal fun mountTmp(): Errno? {
        val fs = TmpFileSystem(memoryAccount) { environment.clock.realtimeNanos() }
        return try {
            // 根のディスクの /tmp の確かめ（ホストの I/O のことがある）はロックの外（#52）
            vfs.checkMountPoint(MachineLimits.TMP_PATH)
            lock.withLockValue { vfs.mountLocked(MachineLimits.TMP_PATH, fs, readOnly = false, source = MachineLimits.TMP_SOURCE) }
            null
        } catch (e: FsException) {
            e.errno
        }
    }

    /**
     * デバイスファイル（[DevFileSystem]。`null`・`zero`・`random`・`tty`・`device/` など。#485・#54）を [MachineLimits.DEV_PATH] にマウントする（起動用のスレッドから、`/tmp` のマウントの後）。
     * 根のディスクの `/dev` がディレクトリ以外のものなら、マウントせずにその [Errno] を返す（起動は続ける）。
     * 中身は状態を持たず RAM も使わないので、ディスクと同じく、外すのは次の起動の始め（か起動の取り消し）
     */
    internal fun mountDev(): Errno? = try {
        vfs.checkMountPoint(MachineLimits.DEV_PATH)
        lock.withLockValue { vfs.mountLocked(MachineLimits.DEV_PATH, DevFileSystem(environment.entropy, DeviceDirectory.of(devices)), readOnly = false, source = MachineLimits.DEV_SOURCE) }
        null
    } catch (e: FsException) {
        e.errno
    }

    /**
     * [volume]（ディスク [diskId]）を [MachineLimits.HOME_PATH] に書き込める形でマウントする（起動用のスレッドから、`/tmp` のマウントの後。#461）。
     * 根の `/home` がディレクトリ以外のものなら、マウントせずにその [Errno] を返す（起動は続ける）。マウントしなかったら [volume] を閉じる。
     * 起動が取り消されていた・予約 [claim] が外れていた（途中で抜かれた）なら [BootCancelledException]。予約はマウントと同じ区間で外す
     * （マウントしなかったときは呼び手が外す。#56）
     */
    internal fun mountHome(diskId: String, volume: BootVolume, claim: DiskClaim): Errno? {
        try {
            vfs.checkMountPoint(MachineLimits.HOME_PATH)
            val mounted = lock.withLockValue {
                if (bootCancelled || !claimAliveLocked(claim)) return@withLockValue false
                vfs.mountLocked(MachineLimits.HOME_PATH, volume.fs, readOnly = false, source = "${MachineLimits.DISK_SOURCE_PREFIX}$diskId")
                markHandledLocked(claim)
                releaseLocked(claim)
                true
            }
            if (!mounted) {
                volume.fs.retire()
                throw BootCancelledException()
            }
            return null
        } catch (e: FsException) {
            volume.fs.retire()
            return e.errno
        } catch (t: Throwable) {
            if (t !is BootCancelledException) volume.fs.retire()
            throw t
        }
    }

    /**
     * 起動の手順を、init を作らずに終える（起動用のスレッドから）。マウントを外す。
     * [failure] が `null`（取り消し）か、取り消されていれば何も知らせない。そうでなければコンソールに書いて [MachineHost.onBootFailed] で知らせる。
     * init を動かせない・作れない失敗は、受け手が [detail] を捨てても追えるように、サーバーのログにも出す
     *
     * @param reason コンソールのメッセージに入れる短い英語（errno の名前など）
     * @param detail [MachineHost.onBootFailed] に渡す理由（`null` なら [reason]）。内部の診断の文なので、コンソールには書かない
     * @param screenReason コンソールの次の行に書く英語の理由（[UserReasons]。`null` なら書かない。#1387）
     */
    internal fun endBoot(
        failure: BootFailure?,
        reason: String,
        detail: String? = null,
        screenReason: String? = null,
    ) {
        var diagnosis: String? = null
        lock.withLockValue {
            if (!bootingValue) return@withLockValue
            bootingValue = false
            // 取り消しの登録（whenInitLoaded）を外す。読み込みの後の失敗なら登録は何もしない。取り消しなら信号はもう終わっている（#592）
            bootCancelSignal.complete(Unit)
            if (kernel.processes.liveCount() == 0) unmountAllLocked()
            if (failure != null && !bootCancelled) {
                writeConsoleLine(BootSequence.consoleMessage(failure, reason))
                if (screenReason != null) writeConsoleLine(UserReasons.bootLine(screenReason))
                postNotification(HostNotification.BootFailed(failure, detail ?: reason))
                if (failure == BootFailure.INIT_NOT_EXECUTABLE || failure == BootFailure.INIT_START_FAILED) diagnosis = detail ?: reason
            }
            bootCancelled = false
            maybePostRebootLocked()
        }
        // ログはカーネルロックの外で出す（#1198）
        diagnosis?.let { reportGuestLog(GuestLogLimiter.Kind.BOOT_FAILED) { "マシン $id の起動に失敗した（$failure）: $it" } }
    }

    /**
     * `/tmp`（[MachineLimits.TMP_SOURCE]）のマウントを外し、中身が持つ RAM を返す（カーネルロックの中）。
     * ゲストが `/tmp` の下にマウントしたもの（`mount` は位置を選ばない。#56）も一緒に、深いほうから外す
     * （下にマウントがあると、強制でない外し方は `BUSY` を投げ、止めるべき道筋から例外が漏れる）
     */
    private fun unmountTmpLocked() {
        for (tmp in kernel.mounts.entries.filter { it.source == MachineLimits.TMP_SOURCE }) {
            // 下にあるかは、大文字小文字の規則も含めて比べる（根がディスクなら /TMP/x も /tmp の下。#606）
            val doomed = kernel.mounts.entries.filter { kernel.mounts.isAtOrBelow(it, tmp) }.sortedByDescending { it.point.depth }
            for (entry in doomed) {
                // 入れ子の /tmp が先に外れていることがある
                if (kernel.mounts[entry.id] != null) vfs.unmountForcedLocked(entry.id)
            }
        }
    }

    /** マウントを深いほうからすべて外す（カーネルロックの中） */
    private fun unmountAllLocked() {
        for (entry in kernel.mounts.entries.sortedByDescending { it.point.depth }) vfs.unmount(entry.id)
    }

    /** コンソールに出した、保存を断られた理由（[noteSaveRefused]。メインスレッドだけが触る） */
    private var notedRefusal: SaveRefusal? = null

    /**
     * この台の保存が、総量か空きの上限で断られた（#1285。メインスレッド）。離れるときに前の世代へ戻りうるので、断られ始めたときに 1 回だけ、
     * 理由をコンソールに書く（周期ごとには書かない）。保存できたら `null` で呼ぶ（次に断られたとき、また書く）
     */
    public fun noteSaveRefused(refusal: SaveRefusal?) {
        if (refusal == notedRefusal) return
        notedRefusal = refusal
        if (refusal != null) writeConsoleLine(refusal.consoleNotice)
    }

    /** カーネルのメッセージを1行、コンソールに書く（改行を足す） */
    internal fun writeConsoleLine(line: String) {
        writeConsole((line + "\n").toByteArray(Charsets.UTF_8))
    }

    /**
     * 止まる理由の1行を、配っていない分の上限（[MachineConfig.maxPendingConsoleBytes]）に関わらず積む（#1197）。
     * 上限を超えて出力している台が CRASHED になっても、理由を捨てないため。1台につき1回・短い1行だけなので、上限を超えるのはその分だけ。
     * 画面にも、画面の tick の上限（#357）によらずに書く（[HostNotification.Console.urgent]。ケースがすぐマシンを外し、続きを書く tick がないため）
     */
    private fun writeConsoleLineForced(line: String) {
        val bytes = "$line\n".toByteArray(Charsets.UTF_8)
        postConsole(nlToCrNl(bytes, 0, bytes.size), force = true)
    }

    private fun setStateLocked(state: MachineState, cause: Throwable?) {
        if (stateValue == state) return
        stateValue = state
        postNotification(HostNotification.StateChanged(state, cause))
    }

    private fun postNotification(n: HostNotification) {
        notifications.add(n)
        if (queuedForNotify.compareAndSet(false, true)) scheduler.enqueueNotify(this)
    }

    // ---- カーネル → 接続層（#44） ----

    /**
     * コンソールへ出力する（次の `tick()` 以降に [MachineHost.onConsoleOutput] に渡す。混んでいれば後の tick。#356）。どのスレッドから呼んでもよい。
     * TTY を通らないカーネルのメッセージ用（TTY の桁の数えには入らない）。TTY の出力とそろえて、LF を CR LF にする（#60）。
     * 配っていない分（CR LF にした後のバイト数）が [MachineConfig.maxPendingConsoleBytes] を超えるなら、超える分を捨てて `false`。
     * 書き手を待たせる流量の制御は、ABI 層が TTY（fd 1・2）で行う（#58・#60）。
     * TTY の出力との前後を保つため、カーネルロックの中で、その時点の TTY の出力の位置を目印に付けて積む（#381）
     */
    internal fun writeConsole(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Boolean {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) { "範囲が配列の外" }
        if (length == 0) return true
        return postConsole(nlToCrNl(bytes, offset, length))
    }

    /** LF を CR LF にした [bytes] を通知の列に積む（上限を超える分は捨てる） */
    private fun postConsole(bytes: ByteArray, force: Boolean = false): Boolean = lock.withLockValue {
        val length = bytes.size
        var accepted: Int
        while (true) {
            val pending = pendingConsoleBytes.get()
            // force は上限を見ない（writeConsoleLineForced）
            accepted = if (force) length else (config.maxPendingConsoleBytes - pending).coerceIn(0, length.toLong()).toInt()
            if (accepted == 0 || pendingConsoleBytes.compareAndSet(pending, pending + accepted)) break
        }
        if (accepted < length) droppedConsoleBytes.addAndGet((length - accepted).toLong())
        if (accepted > 0) {
            // 目印と列の位置を、TTY の印（markConsoleDirty。TTY に書くときにカーネルロックの中で積む）とそろえる
            val tty = kernel.consoleTtyId.let { if (it == 0) null else kernel.objects[it] as? Tty }
            val chunk = if (accepted == length) bytes else bytes.copyOf(accepted)
            postNotification(HostNotification.Console(chunk, tty, tty?.outputWritten ?: 0L, urgent = force))
        }
        accepted == length
    }

    /** [bytes] の範囲を写し、LF を CR LF にする（ONLCR と同じ） */
    private fun nlToCrNl(bytes: ByteArray, offset: Int, length: Int): ByteArray {
        var lf = 0
        for (i in offset until offset + length) if (bytes[i] == LF_BYTE) lf++
        if (lf == 0) return bytes.copyOfRange(offset, offset + length)
        val out = ByteArray(length + lf)
        var j = 0
        for (i in offset until offset + length) {
            val b = bytes[i]
            if (b == LF_BYTE) out[j++] = CR_BYTE
            out[j++] = b
        }
        return out
    }

    /**
     * [callback] を次の `tick()` 以降に、メインスレッドから、ほかの通知と起きた順に呼ぶ（スピーカーのデバイスの音など。#65）。
     * 通知にもサーバー全体の予算（[SchedulerConfig.mainThreadBudgetNanos]。#356）があり、混んでいれば後の tick に回る（捨てない）。
     * どのスレッドから呼んでもよい。待たない。中で投げた例外はログに出して捨てる（JVM の致命的なエラーは投げる。#674）
     */
    internal fun postHostCallback(callback: Runnable) {
        postNotification(HostNotification.Callback(callback))
    }

    /**
     * `tick()` の中で、メインスレッドから通知を配る（ロックの外）。続いたコンソール出力は1回にまとめる。
     *
     * TTY の出力は、たまった最初のときに通知の列へ印（[HostNotification.TtyOutput]）を積む。印より後は、TTY から取り出して、
     * 前後の通知と書いた順に並べる（起動のログ → init の出力 → init の終了のメッセージ → RUNNING など）。カーネルのメッセージの前では、
     * 印を見たかによらず、そのメッセージを書いた時点までに TTY に書いた分を取り出す（[HostNotification.Console.ttyMark]。#381、#435）
     */
    internal fun deliverNotifications() {
        queuedForNotify.set(false)
        val out = ConsoleCollector()
        // 止めている相手に、新しい tick になったことを知らせる（続きを処理して、追いつけば止めるのをやめる）
        consoleHold?.let { safely(HostFailureKind.CONSOLE_HOLD_RESUME) { it.resume() } }
        if (consoleHold == null) resumeDeferredConsole(out)
        while (true) {
            val n = notifications.poll() ?: break
            // 前の通知の中で止めるのをやめたなら、取っておいた分を、後ろの通知より先に配る（書いた順。#435）
            if (consoleHold == null) resumeDeferredConsole(out)
            if (n is HostNotification.Console || n === HostNotification.TtyOutput) {
                // 止めている間は、書いた順に取っておく（配っていないバイト数は、配るまで減らさない。TTY の印は下ろさない）
                if (consoleHold != null) deferConsole(n) else out.add(n)
                continue
            }
            out.flush()
            when (n) {
                is HostNotification.StateChanged -> safely(HostFailureKind.STATE_CHANGED) { host.onStateChanged(this, n.state, n.cause) }
                is HostNotification.Callback -> safely(HostFailureKind.CALLBACK) { n.callback.run() }
                is HostNotification.BootFailed -> safely(HostFailureKind.BOOT_FAILED) { host.onBootFailed(this, n.failure, n.detail) }
                HostNotification.RebootRequested -> {
                    // 積んだ後に stop() されたら、再起動しない
                    // 遅らせている間（期限の前）は配らない（積んだのは期限が来た後だけなので、普通は起きない。#635）
                    val go = lock.withLockValue { (rebootNotified && rebootDueTick == 0L).also { if (it) rebootNotified = false } }
                    if (go) safely(HostFailureKind.REBOOT_REQUESTED) { host.onRebootRequested(this) }
                }
                is HostNotification.Console, HostNotification.TtyOutput -> Unit
            }
        }
        // 通知の中で止めるのをやめた（つなぎを外したなど）なら、取っておいた分もここで配る
        if (consoleHold == null) resumeDeferredConsole(out)
        out.flush()
        // 止めている間は、通知を配るたびに積み直す（止めている台だけ。待っている台の負荷は増えない）。予算（#356）で持ち越されない限り毎 tick 回ってくる
        if (consoleHold != null) requestNotify()
        // TTY に残った出力を、次の tick 以降に見直す（この tick の中では配り直さない。混んでいれば予算で後の tick。#356）
        if (recheckTtyOutput) {
            recheckTtyOutput = false
            if (consoleDirty.compareAndSet(false, true)) postNotification(HostNotification.TtyOutput)
        }
    }

    /**
     * ケースが CRASHED のマシンを外す前に（#1197）、積んだまま・止めている間（[holdConsoleOutput]）に取っておいたままのコンソールの出力
     * （止まる理由の1行を含む）だけを、止めているかによらず、書いた順に配る。外した後は画面につながらず、届かないため。
     * ほかの通知（デバイスの Callback・BootFailed・RebootRequested・状態の知らせ）は配らずに列に残し、通知の列の印（[queuedForNotify]）
     * も変えない（外したマシンの通知として、これまでどおりスケジューラーの通知の列と予算（#356）で扱う）。
     * 止まる理由の1行は、画面の tick の上限（#357）によらずに書く（[HostNotification.Console.urgent]）。メインスレッドから呼ぶ
     */
    internal fun deliverConsoleBeforeRelease() {
        val out = ConsoleCollector()
        try {
            deferredConsole?.let { deferred ->
                deferredConsole = null
                for (n in deferred) out.add(n)
            }
            // 列の中のコンソールの通知だけを、順を変えずに抜き出す（ほかの通知の前後は変えない）
            val it = notifications.iterator()
            while (it.hasNext()) {
                val n = it.next()
                if (n is HostNotification.Console || n === HostNotification.TtyOutput) {
                    it.remove()
                    out.add(n)
                }
            }
        } finally {
            out.flush()
        }
    }

    /**
     * 1回の通知で配るコンソール出力を、書いた順にまとめる（メインスレッドだけで使う）。
     * TTY の印を見たら、TTY から取り出すのを、ほかの通知の前・終わり（全部）まで遅らせる。
     * カーネルのメッセージの前では、印を見たか・飛ばしたか、間にほかの通知が挟まったかによらず、書く先のロックを持ってから、
     * そのメッセージの目印までを取り出す（#435。配っていないカーネルのメッセージがある間は、プロセスのスレッドは TTY から取り出さない
     * ので、ここで取り出さないと、メッセージより前に書いた分がメッセージの後に出る）
     */
    private inner class ConsoleCollector {
        private var bytes: ByteArrayOutputStream? = null

        // TTY の印を見て、まだ全部は取り出していない
        private var ttyPending = false

        // TTY から取り出してから、配り終えるまで持つ、書く先のロック（#355。その間にプロセスのスレッドが後の出力を先に書かないように）
        private var locked: ConsoleSink? = null

        private fun lockSink() {
            if (locked != null) return
            val sink = consoleSink ?: return
            sink.lock.lock()
            locked = sink
        }

        // 書く先のロックを、待たずに取ってみる。書く先がない（メインスレッドで取り出して配る）なら、取れたものとする
        private fun tryLockSink(): Boolean {
            if (locked != null) return true
            val sink = consoleSink ?: return true
            if (!sink.lock.tryLock()) return false
            locked = sink
            return true
        }

        private fun unlockSink() {
            val sink = locked ?: return
            locked = null
            sink.lock.unlock()
        }

        fun add(n: HostNotification) {
            if (n === HostNotification.TtyOutput) {
                // 印を下ろしてから取り出す（下ろした後の出力は、新しい印で積まれる）
                consoleDirty.set(false)
                if (!tryLockSink()) {
                    // プロセスのスレッドが書く先に書いている最中なら、TTY の出力はそのスレッドが書く（#355）。
                    // メインスレッドはロックを待たず、残ったままの出力がないかを次の tick 以降に見直す（#351。待つと、出力し続ける台の数に比例して
                    // メインスレッドが止まる）。この tick にカーネルのメッセージが来たら、そのときにロックを待って、その目印までを取り出す
                    recheckTtyOutput = true
                    return
                }
                ttyPending = true
                return
            }
            n as HostNotification.Console
            // 止まる理由の1行（#1197）は、前の分を普通に配ってから、それだけを画面の上限によらずに書く
            if (n.urgent) flush()
            // カーネルのメッセージはまれなので、書く先のロックを待ってよい。ロックを持ってから取り出す（プロセスのスレッドと二重に書かない）
            lockSink()
            // メッセージより前に TTY に書いた分は、印を見ていなくても（飛ばした、ほかの通知の前の flush で見送ったなど）先に出す（#435）
            drainTtyBefore(n)?.let(::append)
            pendingConsoleBytes.addAndGet(-n.bytes.size.toLong())
            append(n.bytes)
            if (n.urgent) flush(urgent = true)
        }

        /**
         * たまった分を [host] に渡す（TTY の残りも取り出す）。[urgent] なら、画面には tick の上限（#357）によらずに書く
         * （[pro.ikili.kibicomputers.core.device.ScreenDevice.writeUrgent]。画面が取っておいた古い出力は捨てる）
         */
        fun flush(urgent: Boolean = false) {
            try {
                if (ttyPending) {
                    ttyPending = false
                    // 書く先があれば、プロセスが書いた TTY の出力はそのプロセスのスレッドが書く。書き手のいないものだけ取り出す（#355）
                    (if (locked == null) drainConsoleOutput() else drainUnreservedConsoleOutput())?.let(::append)
                }
                val b = bytes ?: return
                bytes = null
                val bytes = b.toByteArray()
                // 画面のデバイスをつないでいればそこへ（#65、ADR 0065）、なければ接続層へ
                val screen = devices.primaryScreen
                if (screen != null && screen.machine === this@Machine) {
                    safely(HostFailureKind.SCREEN_WRITE) { if (urgent) screen.writeUrgent(bytes) else screen.write(bytes) }
                } else {
                    safely(HostFailureKind.CONSOLE_OUTPUT) { host.onConsoleOutput(this@Machine, bytes) }
                }
            } finally {
                unlockSink()
            }
        }

        private fun append(b: ByteArray) {
            (bytes ?: ByteArrayOutputStream().also { bytes = it }).write(b, 0, b.size)
        }
    }

    // 次に通知を配るとき（次の tick 以降）に、TTY の出力が残ったままか見直す
    private var recheckTtyOutput = false

    /**
     * 書く先（[consoleSink]）があるとき、コンソールの TTY の出力のうち、書き手のいないものを取り出す（#355）。
     * プロセスが書いた出力は、書いたプロセスが [pumpConsole] で自分のスレッドで書くので、メインスレッドでは書かない。
     * TTY に書いたプロセスがまだ書いていない（[consolePumpsReserved]。#419）なら取り出さず、次に通知を配るとき（次の tick 以降）に見直す。
     * 予約がなければ、すぐ取り出す（キー入力のエコー、プロセスが書けなかった分など）。打ち続けて書き足され続けていても、毎 tick 出る（#1270）
     */
    private fun drainUnreservedConsoleOutput(): ByteArray? = lock.withLockValue {
        if (consolePumpsReserved == 0) {
            drainConsoleOutputLocked()
        } else {
            recheckTtyOutput = true
            null
        }
    }

    /**
     * カーネルのメッセージ [message] を書いた時点までにコンソールの TTY に書いた分を取り出す（書き手を起こす）。なければ `null`。
     * TTY が替わっていたら（状態を読み込んだなど）全部取り出す
     */
    private fun drainTtyBefore(message: HostNotification.Console): ByteArray? = lock.withLockValue {
        val id = kernel.consoleTtyId
        val tty = (if (id == 0) null else kernel.objects[id] as? Tty) ?: return@withLockValue null
        when {
            // 書いたときは TTY がなかった（それより前の TTY の出力はない）
            message.tty == null -> null
            message.tty === tty -> tty.drainOutput(wakeSink, message.ttyMark)
            else -> tty.drainOutput(wakeSink)
        }
    }

    /**
     * コンソールの出力を配るのを止める（#357）。メインスレッドから呼ぶ。止めている間は、TTY の出力を取り出さないので、
     * TTY がいっぱいになると書き手（プロセス）は待つ。カーネルのメッセージも、書いた順に取っておく。
     * 止めている間、このマシンに通知を配るたびに、その始めに [listener] の `resume` を呼ぶ（配るたびに積み直すので、ふつうは毎 tick。
     * メインスレッドの予算（#356）で通知が持ち越された tick には呼ばない）。[releaseConsoleOutput] で、取っておいた分を
     * 次の通知で（`resume` の中で止めるのをやめたなら、その通知のうちに）書いた順に配る。
     * すでに止めていれば、知らせる先を [listener] に替える
     */
    internal fun holdConsoleOutput(listener: ConsoleHoldListener) {
        consoleHold = listener
        requestNotify()
    }

    /** [holdConsoleOutput] で止めたのをやめる。メインスレッドから呼ぶ。止めていなければ何もしない */
    internal fun releaseConsoleOutput() {
        if (consoleHold == null) return
        consoleHold = null
        if (deferredConsole != null) requestNotify()
    }

    /** コンソールの出力を止めているか（#357）。メインスレッドから呼ぶ */
    internal val consoleOutputHeld: Boolean get() = consoleHold != null

    private fun requestNotify() {
        if (queuedForNotify.compareAndSet(false, true)) scheduler.enqueueNotify(this)
    }

    /** [deliverNotifications] が致命的なエラーで途中で抜けたので、残りの通知を次の tick に配り直す（#674）。スケジューラの `tick()` から呼ぶ */
    internal fun requestNotifyAfterAbort() {
        requestNotify()
    }

    private fun deferConsole(n: HostNotification) {
        (deferredConsole ?: ArrayList<HostNotification>().also { deferredConsole = it }).add(n)
    }

    /** 止めている間に取っておいた出力を、書いた順に [out] へ渡す */
    private fun resumeDeferredConsole(out: ConsoleCollector) {
        val deferred = deferredConsole ?: return
        deferredConsole = null
        for (n in deferred) out.add(n)
    }

    /**
     * 接続層に配る通知を呼ぶ。接続層の例外は、ログに出して捨てる（ほかのマシン・後の通知に伝えない。ADR 0044）。
     * JVM の致命的なエラー（[isFatal]）は、ログに出さずに投げる（#674）。呼ぶのは [deliverNotifications] の中（メインスレッド）だけ
     */
    private inline fun safely(kind: HostFailureKind, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            if (isFatal(t)) throw t
            reportHostFailure(kind, t)
        }
    }

    /**
     * 接続層の例外を、この台で一度ログに出した種類（[HostFailureKind] の ordinal のビット。#674）。
     * メインスレッド（[deliverNotifications] の中）だけで読み書きする。保存しない（作り直したマシンでは、また最初の1回になる）
     */
    private var hostFailuresLogged = 0

    /**
     * 種類ごとに、この台で最後にログに出した例外の目印（クラスとメッセージのハッシュ）。[hostFailuresLogged] が立っている種類だけ意味がある。
     * 同じ目印の繰り返し（毎 tick 投げるなど）では、スタックトレースを読まずに済ませるために持つ。[hostFailuresLogged] と同じく
     * メインスレッドだけで読み書きし、保存しない
     */
    private var hostFailureSignatures: IntArray? = null

    /**
     * [safely] が捨てる例外をログに出す（#674）。1台・1種類につき最初の1回は WARNING、同じ例外の繰り返しは DEBUG（スタックトレースなし）。
     * 例外の中身が変わったとき（クラスかメッセージが違う）は、スケジューラ全体で見て、投げた場所（例外のクラスと
     * スタックの上のほう。標準ライブラリのフレームは除く）がまだ記録にない場合に限り、WARNING にスタックトレースを付ける（[MachineScheduler.claimHostFailureTrace]）。
     * 記録が上限に達して新しい場所を覚えられないときは、スタックトレースを付けず、そう書いた WARNING にする。
     * 全台が同じ不具合で投げても、1,000 本のスタックトレースでログを埋めない（ADR 0088 の「ログと数え口」と同じ考え方）
     */
    private fun reportHostFailure(kind: HostFailureKind, t: Throwable) {
        try {
            val bit = 1 shl kind.ordinal
            val first = hostFailuresLogged and bit == 0
            val signature = 31 * t.javaClass.hashCode() + (t.message?.hashCode() ?: 0)
            val signatures = hostFailureSignatures ?: IntArray(HostFailureKind.entries.size).also { hostFailureSignatures = it }
            if (!first && signatures[kind.ordinal] == signature) {
                if (LOG.isLoggable(System.Logger.Level.DEBUG)) {
                    LOG.log(System.Logger.Level.DEBUG, "マシン $id の接続層の${kind.label}がまた例外を投げた（捨てて続ける）: $t")
                }
                return
            }
            hostFailuresLogged = hostFailuresLogged or bit
            signatures[kind.ordinal] = signature
            val trace = scheduler.claimHostFailureTrace(kind.ordinal, t)
            if (trace == MachineScheduler.HostFailureTrace.NEW) {
                val message = "マシン $id の接続層の${kind.label}が例外を投げた（捨てて続ける。同じ例外の繰り返しは DEBUG）: $t"
                LOG.log(System.Logger.Level.WARNING, message, t)
            } else if (first) {
                val omitted = if (trace == MachineScheduler.HostFailureTrace.KNOWN) {
                    "投げた場所は記録済みなので、スタックトレースは省く"
                } else {
                    "スタックトレースを出した場所の数が上限に達したので、スタックトレースは省く"
                }
                val message = "マシン $id の接続層の${kind.label}が例外を投げた（捨てて続ける。同じ例外の繰り返しは DEBUG。$omitted）: $t"
                LOG.log(System.Logger.Level.WARNING, message)
            } else if (LOG.isLoggable(System.Logger.Level.DEBUG)) {
                LOG.log(System.Logger.Level.DEBUG, "マシン $id の接続層の${kind.label}が別の例外を投げた（捨てて続ける）: $t")
            }
        } catch (e: Throwable) {
            // ログに出せない（例外の toString が投げたなど）: 捨てる。致命的なエラーは投げる
            if (isFatal(e)) throw e
        }
    }

    /** [safely] で呼ぶ接続層の通知の種類（ログの出し分けに使う。#674） */
    private enum class HostFailureKind(val label: String) {
        /** [MachineHost.onStateChanged] */
        STATE_CHANGED("状態の通知"),

        /** [MachineHost.onBootFailed] */
        BOOT_FAILED("起動の失敗の通知"),

        /** [MachineHost.onRebootRequested] */
        REBOOT_REQUESTED("再起動の通知"),

        /** [MachineHost.onConsoleOutput] */
        CONSOLE_OUTPUT("コンソール出力"),

        /** 画面のデバイスへの書き込み */
        SCREEN_WRITE("画面への書き込み"),

        /** [postHostCallback] の処理 */
        CALLBACK("処理（postHostCallback）"),

        /** 復元の受け手（[pro.ikili.kibicomputers.core.persist.RestoreListener]） */
        RESTORE_LISTENER("復元の受け手"),

        /** コンソールの出力を止めている相手の再開（[ConsoleHoldListener.resume]） */
        CONSOLE_HOLD_RESUME("出力の再開"),
    }

    // ---- メインスレッドでのホスト呼び出し（#44） ----

    /**
     * [call] を次の `tick()` 以降にメインスレッドから実行する（1 tick に [MachineConfig.maxHostCallsPerTick] まで。
     * 残りは次の tick へ、出した順に。サーバー全体の予算（[SchedulerConfig.mainThreadBudgetNanos]。#356）を使い切った tick では、
     * 後の tick に回る。断らない）。プロセスのスレッドからは `ProcessContext.callOnMainThread` で使う。
     * マシンが止めている途中・止まった（CRASHED）とき、スケジューラが閉じているときは、[ProcessKilledException] で終えた future を返す。
     * 実行する前にマシンを止めたときも、同じ例外で終える（実行しない）。
     *
     * [pid] は出したプロセス（0 = プロセスでない。テスト・カーネル）。そのプロセスが止められている・終わっていれば、
     * 同じロックの中で確かめて積まずに断る。積んだ後にそのプロセスを止めたら、実行する前のものを取り消す（#46）
     */
    internal fun <T> submitHostCall(pid: Int, call: HostCall<T>): CompletableFuture<T> {
        val future = CompletableFuture<T>()
        lock.lock()
        try {
            val stopped = pid != 0 && runtimes[pid].let { it == null || it.killed || it.process.state.isTerminal }
            if (stopped || stateValue == MachineState.STOPPING || stateValue == MachineState.CRASHED || scheduler.isClosed) {
                future.completeExceptionally(ProcessKilledException())
                return future
            }
            hostCalls.addLast(PendingHostCall(pid, call, future))
        } finally {
            lock.unlock()
        }
        if (queuedForHostCalls.compareAndSet(false, true)) scheduler.enqueueHostCalls(this)
        return future
    }

    /**
     * `tick()` の中で、メインスレッドからホスト呼び出しを実行する（ロックの外）。まだ残っていれば `true`。
     * 1 tick に [MachineConfig.maxHostCallsPerTick] 件まで。1件ごとにサーバー全体の予算（[budget]。#356）を確かめ、
     * 使い切ったらそこで止める（呼んだ時点で1件は実行する）
     */
    internal fun runHostCalls(budget: TickBudget): Boolean {
        var ran = 0
        while (ran < config.maxHostCallsPerTick) {
            val pending = lock.withLockValue { hostCalls.removeFirstOrNull() } ?: break
            ran++
            pending.run()
            if (budget.check()) break
        }
        if (ran > 0) {
            hostCallsRun.addAndGet(ran.toLong())
            scheduler.hostCallsRun.addAndGet(ran.toLong())
        }
        return lock.withLockValue {
            val remains = hostCalls.isNotEmpty()
            // 空だと確かめたのと同じロックの中で印を下ろす（submitHostCall の追加と取り違えない）
            if (!remains) queuedForHostCalls.set(false)
            remains
        }
    }

    /** 実行を待つホスト呼び出しの数（テスト用） */
    internal val pendingHostCalls: Int get() = lock.withLockValue { hostCalls.size }

    private fun cancelHostCallsLocked() {
        while (true) {
            val pending = hostCalls.removeFirstOrNull() ?: break
            // future の後続は、待つプロセスのスレッドの get() か、待ちのオブジェクトの印（カーネルロックを取り直すだけ。#358）なので、ロックの中で終えてよい
            pending.future.completeExceptionally(ProcessKilledException())
        }
    }

    /** まだ実行していないホスト呼び出し [future] を取り消す（実行し始めたものはそのまま。#358）。カーネルロックの中で呼ぶ */
    internal fun cancelHostCallLocked(future: CompletableFuture<*>) {
        if (hostCalls.isEmpty()) return
        hostCalls.removeAll { pending ->
            (pending.future === future).also { if (it) pending.future.completeExceptionally(ProcessKilledException()) }
        }
    }

    /** プロセス [pid] が出して、まだ実行していないホスト呼び出しを取り消す（ほかのプロセスの分は順番を変えずに残す。#46） */
    internal fun cancelHostCallsLocked(pid: Int) {
        if (hostCalls.isEmpty()) return
        hostCalls.removeAll { pending ->
            (pending.pid == pid).also { if (it) pending.future.completeExceptionally(ProcessKilledException()) }
        }
    }

    public companion object {
        /** マシンを作る（[MachineScheduler.createMachine] から呼ぶ）。 */
        @JvmSynthetic
        internal fun create(
            scheduler: MachineScheduler,
            id: Long,
            host: MachineHost,
            config: MachineConfig,
            environment: MachineEnvironment,
        ): Machine = Machine(scheduler, id, host, config, environment)

        /** 保存まわりの警告を出す口（#82） */
        private val LOG: System.Logger = System.getLogger("kibicomputers.machine")

        /** 保存できないプロセスのログに並べる数（ほかは個数だけ） */
        private const val LOGGED_UNSAVEABLE: Int = 4

        /** 親のないゾンビを刈り取り始める、表の大きさの `maxProcesses` に対する倍率（仮の値。確定は #251） */
        private const val ORPHAN_ZOMBIE_TABLE_FACTOR: Int = 2

        /** 既定の TTY のシグナルの受け口: 前景グループの全員に送る（結果は捨てる。空なら誰にも届かない） */
        private val DEFAULT_TTY_SIGNAL_HANDLER = TtySignalHandler { machine, signal, foregroundGroup ->
            val kill = when (signal) {
                TtySignal.INTERRUPT -> KillSignal.INTERRUPT
                TtySignal.QUIT -> KillSignal.QUIT
            }
            machine.lifecycle.killGroupLocked(foregroundGroup, kill, payer = null)
        }

        /** 起動の始めに、前のスレッドを待つときの見直しの間隔 */
        private const val BOOT_WAIT_NANOS: Long = 10_000_000

        /** 自動マウントで、位置が埋まっていたときに名前を延ばしてやり直す回数の上限（#56） */
        private const val MAX_AUTO_MOUNT_TRIES: Int = 32

        /**
         * ディスク [diskId] を自動マウントする位置の候補（#56、ADR 0056）: `/mnt/<識別子の先頭8文字>`（小文字）。重なったら1文字ずつ延ばし、
         * `-` で終わる長さは飛ばす（UUID なら 8 → 10 → 11 …）。1つのパスの部分にできない文字（`/` など）を含む長さは使わない
         */
        internal fun autoMountPoints(diskId: String): List<VfsPath> {
            val name = diskId.lowercase()
            val out = ArrayList<VfsPath>()
            for (len in minOf(AUTO_MOUNT_NAME_CHARS, name.length)..name.length) {
                if (len == 0) continue
                val part = name.substring(0, len)
                if (part.endsWith("-")) continue
                if (part == "." || part == ".." || part.any { it == '/' || it == '\\' || it.code < 0x20 }) continue
                val point = try {
                    VfsPath.parse("/mnt/$part")
                } catch (e: RuntimeException) {
                    continue
                }
                if (point.depth == 2) out += point
            }
            return out
        }

        /** 自動マウントの名前の長さ（識別子の先頭の文字数） */
        private const val AUTO_MOUNT_NAME_CHARS: Int = 8

        /** コンソールのメッセージに出すプロセスの名前の最大の文字数 */
        private const val MAX_LABEL_CHARS: Int = 64

        /** 復元の後に、写しの中で殺したプロセスを1行ずつ知らせる最大の数（残りは数だけ。#86） */
        internal const val MAX_KILLED_NOTICES: Int = 8

        /** init を写しの中で殺した写しから、冷えた起動にするときの知らせ（#86） */
        internal const val INIT_KILLED_NOTICE: String = "kibi: init could not be saved; starting fresh"

        /** マシンが CRASHED になったときの画面の知らせ（#1197） */
        internal const val CRASH_NOTICE: String = "kibi: kernel panic: the machine crashed (see the server log)"

        /** [describeProcesses] が1プロセスにつき出す待っている相手の最大の数 */
        private const val MAX_LOGGED_WAITS: Int = 8

        private const val LF_BYTE: Byte = 0x0A
        private const val CR_BYTE: Byte = 0x0D
    }
}

/**
 * ディスクの挿し抜きのイベント（#56、ADR 0056）。RUNNING のマシンにカーネルが出す（同報）。
 * 形は `event { kind: "disk-inserted" | "disk-removed", source: "", values: [text(識別子), text(マウントの位置)] }`。
 * マウントしていなければ位置は `""`
 */
internal object DiskEvents {
    /** 挿した（自動マウントを試した後に1回） */
    const val INSERTED: String = "disk-inserted"

    /** 抜いた */
    const val REMOVED: String = "disk-removed"

    /** 出したもの（カーネル） */
    const val SOURCE: String = ""
}

/** マシンの内部の上限など（公開 API の外） */
internal object MachineLimits {
    /** 配っていないコンソール出力の上限（バイト。仮の値） */
    internal const val MAX_PENDING_CONSOLE_BYTES: Long = 64L * 1024

    /** 実行ファイルの大きさの上限（バイト。仮の値。確定は #251） */
    internal const val MAX_EXECUTABLE_BYTES: Int = ModuleLimits.DEFAULT_MAX_BYTES

    /**
     * 1 台の、生きているプロセスのモジュール（元のバイト列。中身の重複を除く。同梱は 0）の合計の上限（バイト。#1285。仮の値。確定は #251）。
     * 1 回の保存で書くモジュールの量になる
     */
    internal const val MAX_LIVE_MODULE_BYTES: Long = 32L * 1024 * 1024

    /** 1 台で開いているファイルのパスの重さ（[OpenFile.pathCost]）の合計の上限（バイト。#1396。仮の値。確定は #251） */
    internal const val OPEN_PATH_BYTES: Long = 8L * 1024 * 1024

    /** コンソールの TTY の入力の上限（読める入力＋編集中の行。仮の値。確定は #251） */
    internal const val CONSOLE_INPUT_BYTES: Int = 4 * 1024

    /** コンソールの TTY の出力のバッファ。1 tick に配る量の上限を兼ね、超えると書き手が待つ（仮の値。確定は #251） */
    internal const val CONSOLE_OUTPUT_BYTES: Int = 16 * 1024

    /** 表示デバイスに書くときに、触ったセル1つあたりにプロセスが払う燃料（#355。仮の値。確定は #251） */
    internal const val CONSOLE_FUEL_PER_CELL: Long = 1

    /**
     * システムコールの `mount` が払う燃料の固定分（#56。仮の値。確定は #251）。ホスト側で毎回ディスクを開き、木をたどり、リースを取るので、
     * ふつうの呼び出し（[HostFuel.CALL] = 100）の 500 倍にする
     */
    internal const val MOUNT_FUEL: Long = 50_000

    /** `mount` が開いたディスクの項目1つ（ファイル・ディレクトリ）あたりに払う燃料（木をたどった量に比例する。仮の値。確定は #251） */
    internal const val MOUNT_FUEL_PER_ENTRY: Long = 100

    /** 起動ディスクのマウントの `source`（`disk:<識別子>`） */
    internal const val DISK_SOURCE_PREFIX: String = "disk:"

    /** `/tmp`（メモリ上のファイルシステム。#53）のマウントの `source` */
    internal const val TMP_SOURCE: String = "tmp"

    /** `/dev`（デバイスファイル。#485）のマウントの `source` */
    internal const val DEV_SOURCE: String = "dev"

    /** プログラムだけで起動したときの根（起動部品のプログラムを置いた読み取り専用の FS。#99、ADR 0099）のマウントの `source` */
    internal const val FIRMWARE_SOURCE: String = "firmware"

    /** `/dev` をマウントする場所 */
    internal val DEV_PATH: VfsPath = VfsPath.parse("/dev")

    /** `/tmp` をマウントする場所 */
    internal val TMP_PATH: VfsPath = VfsPath.parse("/tmp")

    /** 根が読み取り専用のときに [BootConfig.homeDisk] をマウントする場所（#461） */
    internal val HOME_PATH: VfsPath = VfsPath.parse("/home")

    /** ホストのディレクトリのディスク（#52）1つの容量（バイト。仮の値。ディスクの種類ごとの値は #124、確定は #251） */
    internal const val DISK_CAPACITY_BYTES: Long = 2L * 1024 * 1024

    /** ディスク1つのファイル・ディレクトリの数の上限（根を除く。仮の値。確定は #251） */
    internal const val DISK_MAX_ENTRIES: Int = 4096

    /** マシン1台が開いたままにできるホストのファイルの数（#52。CC: Tweaked の既定と同じ。仮の値。確定は #251） */
    internal const val HOST_FILES_PER_MACHINE: Int = 128

    /** サーバー全体で開いたままにできるホストのファイルの数（#52。仮の値。確定は #251） */
    internal const val HOST_FILES_TOTAL: Int = 2048
}

/**
 * コンソールの TTY のシグナル（Ctrl+C・Ctrl+\）の受け口（#60）。[Machine.ttySignalHandler] に入れる。
 * カーネルロックの中で、キー入力を渡したスレッドから呼ばれる
 */
internal fun interface TtySignalHandler {
    /** [signal] が起きた。[foregroundGroup] は TTY に入れてある前景グループの番号（0 = 空。もう誰もいないこともある） */
    fun onSignal(machine: Machine, signal: TtySignal, foregroundGroup: Int)
}

/** メインスレッドで実行する処理（ワールド操作、デバイスの呼び出しなど）。[Machine.submitHostCall] に渡す */
internal fun interface HostCall<T> {
    fun run(): T
}

private class PendingHostCall<T>(
    /** 出したプロセス（0 = プロセスでない） */
    val pid: Int,
    val call: HostCall<T>,
    val future: CompletableFuture<T>,
) {
    fun run() {
        if (future.isDone) return
        try {
            future.complete(call.run())
        } catch (t: Throwable) {
            future.completeExceptionally(t)
            // JVM が続けられないエラーは、待ち手を終えてからそのまま投げる（`tick()` へ。デバイスの直接のメソッドと同じ。#532）
            if (isFatal(t)) throw t
        }
    }
}

/**
 * コンソールの出力を書く先（表示デバイス。#355、[Machine.consoleSink]）。
 * ロックの順は「[lock] → カーネルロック」。カーネルロックを持ったまま [lock] を取らない
 */
internal interface ConsoleSink {
    /** 書く先の状態を守るロック */
    val lock: ReentrantLock

    /** [lock] を持って呼ぶ。[bytes]（TTY を通ったバイト列）を端末として書き、触ったセルの数を返す */
    fun write(bytes: ByteArray): Long
}

/** コンソールの出力を止めている相手（#357。[Machine.holdConsoleOutput]） */
internal fun interface ConsoleHoldListener {
    /**
     * 止めている間、マシンに通知を配るたびに、その始めにメインスレッドから呼ぶ（ふつうは毎 tick。予算（#356）で通知が持ち越された tick には呼ばない）。
     * 追いついたら中で [Machine.releaseConsoleOutput] を呼んでよい
     */
    fun resume()
}

/** マシンごとの通知の列の要素 */
private sealed class HostNotification {
    class StateChanged(val state: MachineState, val cause: Throwable?) : HostNotification()

    /**
     * カーネルのメッセージ。[tty] は書いたときのコンソールの TTY（なければ `null`）、[ttyMark] はそのときの
     * [Tty.outputWritten]（TTY の出力との前後の目印。#381）。
     * [urgent] は止まる理由の1行（[Machine.writeConsoleLineForced]。#1197）で、画面の tick の上限（#357）によらずに書く
     */
    class Console(val bytes: ByteArray, val tty: Tty?, val ttyMark: Long, val urgent: Boolean = false) : HostNotification()

    /** コンソールの TTY に出力がたまった印（取り出すのは配るとき。列の中の位置が、書いた順の目印になる） */
    data object TtyOutput : HostNotification()

    /** [Machine.postHostCallback] で積んだ処理 */
    class Callback(val callback: Runnable) : HostNotification()

    class BootFailed(val failure: BootFailure, val detail: String) : HostNotification()

    data object RebootRequested : HostNotification()
}

private inline fun <T> ReentrantLock.withLockValue(block: () -> T): T {
    lock()
    try {
        return block()
    } finally {
        unlock()
    }
}
