package pro.ikili.kibicomputers.core.config

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.core.access.AccessRequestRules
import pro.ikili.kibicomputers.core.access.AccessRules
import pro.ikili.kibicomputers.core.display.ScreenSyncTraffic
import pro.ikili.kibicomputers.core.input.KeyboardEventCodec
import pro.ikili.kibicomputers.core.input.KeyboardInputBudget
import pro.ikili.kibicomputers.core.computer.MachineProfile
import pro.ikili.kibicomputers.core.computer.PartSpec
import pro.ikili.kibicomputers.core.computer.PartTier
import pro.ikili.kibicomputers.core.kernel.MachineConfig
import pro.ikili.kibicomputers.core.kernel.RebootBackoff
import pro.ikili.kibicomputers.core.kernel.SchedulerConfig
import pro.ikili.kibicomputers.core.kernel.event.EventLimits
import pro.ikili.kibicomputers.core.kernel.tty.Tty
import pro.ikili.kibicomputers.core.persist.snapshot.KernelLimits
import pro.ikili.kibicomputers.core.persist.DiskSpaceGuard
import pro.ikili.kibicomputers.core.persist.MachineSaveConfig
import pro.ikili.kibicomputers.core.persist.ModuleStore

/**
 * KiBi Computers のコンフィグの項目の一覧と、値から core の設定を組み立てる関数（#202、ADR 0202）。
 *
 * 項目を足すときは、ここに宣言を1つ足し（[ENTRIES] に入れる）、1.21.1 の lang（`en_us`・`ja_jp`）に名前と説明を足す
 * （1.20.1 には lang がなく、移植のとき #224 で足す）。接続層は [ENTRIES] を走査して spec に写すので、接続層は直さなくてよい。
 *
 * 既定の値はすべて仮の値（確定は #251）。機械によって変わる既定（コア数・ヒープ）は数を書かず、「自動」の番兵（0）にする。
 * バイト数は MiB・KiB の整数で受け、バイトに直すのはここの組み立てだけにする（桁あふれを1か所で防ぐ）。
 */
@ApiStatus.Internal
public object KiBiConfig {
    private const val MIB: Long = 1024L * 1024
    private const val KIB: Long = 1024L

    /** 自動保存の周期の最小（1 秒）。これより短くしても、止めた台が書かれる前に周期が替わりやすいだけ */
    private const val MIN_AUTOSAVE_PERIOD_TICKS: Int = 20

    /**
     * 自動保存の周期は「待つ tick + これ」以上にする。周期が替わると、止めている台は書く前でも `close` して列に戻す（AutosaveRotation）。
     * 止めた tick の次の tick から待つ tick の間に書けるよう、止める tick と書く tick の2つ分を足す
     */
    private const val AUTOSAVE_PERIOD_MARGIN_TICKS: Int = 2

    private val entries = ArrayList<ConfigEntry<*>>()

    private fun <E : ConfigEntry<*>> add(entry: E): E = entry.also { entries += it }

    private fun serverInt(
        section: String,
        name: String,
        default: Int,
        min: Int,
        max: Int,
        apply: ConfigApply,
        en: String,
        ja: String,
        auto: Int? = null,
        ownerScoped: Boolean = false,
    ): IntEntry = add(IntEntry(ConfigSide.SERVER, section, name, default, min, max, apply, en, ja, auto, ownerScoped))

    // ---- scheduler: スレッドと全体の上限（ADR 0027・0029・0037・0362）。スケジューラを作るときに決まるので、次の起動で効く ----

    /** 同時に WASM を実行するマシンの数の上限。0 は自動（CPU のスレッド数の半分。最低 1） */
    @JvmField
    public val MAX_CONCURRENT_MACHINES: IntEntry = serverInt(
        "scheduler", "maxConcurrentMachines", 0, 0, 4096, ConfigApply.WORLD_RESTART,
        "Maximum number of computers running WebAssembly at the same time. 0 = automatic (half of the CPU threads, at least 1).",
        "同時に WebAssembly を実行するコンピューターの数の上限。0 は自動（CPU のスレッド数の半分。最低 1）。",
        auto = 0,
    )

    /** ワーカー以外のカーネルのスレッドのスタックの大きさ（KiB） */
    @JvmField
    public val THREAD_STACK_KIB: IntEntry = serverInt(
        "scheduler", "threadStackKiB", 16 * 1024, 256, 1024 * 1024, ConfigApply.WORLD_RESTART,
        "Stack size of each kernel thread that loads programs or starts computers, in KiB. Only reserved; memory is used as needed. Threads that run programs use workerStackKiB.",
        "実行ファイルの読み込みやコンピューターの起動をするカーネルのスレッド1本のスタックの大きさ（KiB）。予約するだけで、使った分しかメモリを取らない。プログラムを動かすスレッドは workerStackKiB。",
    )

    /** プログラムを動かすワーカーのスタックの大きさ（KiB。#1266）。古い設定ファイルの `threadStackKiB = 16384` に引かれないよう、別のキーにする */
    @JvmField
    public val WORKER_STACK_KIB: IntEntry = serverInt(
        "scheduler", "workerStackKiB", (SchedulerConfig.DEFAULT_WORKER_STACK_BYTES / 1024).toInt(), 256, 1024 * 1024, ConfigApply.WORLD_RESTART,
        "Stack size of each thread that runs programs, in KiB. It limits how deep a program can recurse. Larger values let programs that occupy a thread keep more memory.",
        "プログラムを動かすスレッド1本のスタックの大きさ（KiB）。プログラムの再帰の深さの限りを決める。大きくすると、スレッドを占めるプログラムが持ち続けるメモリが増える。",
    )

    /** 1人の持ち主（公平の組。#738）が同時に WASM を実行できるコンピューターの数の上限。0 は上限なし */
    @JvmField
    public val MAX_CONCURRENT_MACHINES_PER_OWNER: IntEntry = serverInt(
        "scheduler", "maxConcurrentMachinesPerOwner", 0, 0, 4096, ConfigApply.WORLD_RESTART,
        "Maximum number of one owner's computers running WebAssembly at the same time. 0 = no limit (owners still take turns).",
        "1人の持ち主のコンピューターが同時に WebAssembly を実行できる数の上限。0 は上限なし（持ち主の間の順番は回す）。",
        ownerScoped = true,
    )

    /** 1人の持ち主（公平の組。#738）の、読み込みを待つ実行ファイルの数の上限。0 は上限なし */
    @JvmField
    public val MAX_PENDING_LOADS_PER_OWNER: IntEntry = serverInt(
        "scheduler", "maxPendingLoadsPerOwner", 64, 0, 65536, ConfigApply.WORLD_RESTART,
        "Maximum number of programs one owner's computers may have waiting to load. Startup and restore are not refused. 0 = no limit.",
        "1人の持ち主のコンピューターが読み込みを待たせられる実行ファイルの数の上限。起動と復元の読み込みは断らない。0 は上限なし。",
        ownerScoped = true,
    )

    /** サーバー全体の、スレッドを持つ待ちの枠（#1266） */
    @JvmField
    public val MAX_BUSY_THREADS: IntEntry = serverInt(
        "scheduler", "maxBusyThreads", SchedulerConfig.DEFAULT.maxBlockingProcesses, 1, 65536, ConfigApply.WORLD_RESTART,
        "Maximum number of programs on the server that may each occupy a thread because they compute for long inside one function. A program over the limit is terminated. Ordinary programs and programs waiting for input do not count.",
        "1つの関数の中で長く計算し続けてスレッドを1本ずつ占めるプログラムの、サーバー全体の数の上限。超えたプログラムは終わる。ふつうのプログラムと、入力を待つプログラムは数えない。",
    )

    /** 1人の持ち主（公平の組。#738）の、スレッドを持つ待ちの枠（#1266）。0 は上限なし */
    @JvmField
    public val MAX_BUSY_THREADS_PER_OWNER: IntEntry = serverInt(
        "scheduler", "maxBusyThreadsPerOwner", SchedulerConfig.DEFAULT.maxBlockingProcessesPerGroup, 0, 65536, ConfigApply.WORLD_RESTART,
        "Maximum number of thread-occupying programs (see maxBusyThreads) on one owner's computers. 0 = no limit.",
        "1人の持ち主のコンピューターの、スレッドを占めるプログラム（maxBusyThreads を参照）の数の上限。0 は上限なし。",
        ownerScoped = true,
    )

    /** サーバー全体の枠が埋まっていても断らない、1人の持ち主の本数（#1266） */
    @JvmField
    public val GUARANTEED_BUSY_THREADS_PER_OWNER: IntEntry = serverInt(
        "scheduler", "guaranteedBusyThreadsPerOwner", SchedulerConfig.DEFAULT.guaranteedBlockingProcessesPerGroup, 0, 65536, ConfigApply.WORLD_RESTART,
        "Number of thread-occupying programs each owner may run even when maxBusyThreads is reached, so a few owners cannot lock out the others.",
        "maxBusyThreads に達していても、持ち主ごとに動かせる、スレッドを占めるプログラムの数。少ない人数が枠を埋めても、ほかの人の計算が動く。",
        ownerScoped = true,
    )

    /** 実行ファイルを読み込む（計測コードの挿入・コンパイル）スレッドの数 */
    @JvmField
    public val COMPILER_THREADS: IntEntry = serverInt(
        "scheduler", "compilerThreads", 1, 1, 64, ConfigApply.WORLD_RESTART,
        "Number of low-priority threads that load (instrument and compile) programs.",
        "実行ファイルを読み込む（計測コードの挿入・コンパイル）、優先度を下げたスレッドの数。",
    )

    /** 使われていなくても残す、読み込んだ実行ファイルの数 */
    @JvmField
    public val PROGRAM_CACHE_ENTRIES: IntEntry = serverInt(
        "scheduler", "programCacheEntries", 32, 1, 4096, ConfigApply.WORLD_RESTART,
        "Number of loaded programs kept in memory even when no computer uses them.",
        "どのコンピューターも使っていなくても、メモリに残しておく読み込み済みの実行ファイルの数。",
    )

    /** 使われていなくても残す実行ファイルの、WASM の大きさの合計の上限（MiB） */
    @JvmField
    public val PROGRAM_CACHE_MIB: IntEntry = serverInt(
        "scheduler", "programCacheMiB", 32, 1, 65536, ConfigApply.WORLD_RESTART,
        "Total WebAssembly size of the unused programs kept in memory, in MiB.",
        "メモリに残す、使われていない実行ファイルの WebAssembly の大きさの合計の上限（MiB）。",
    )

    /** サーバー全体の RAM の上限（MiB）。0 は自動（JVM のヒープの最大値の半分） */
    @JvmField
    public val TOTAL_MEMORY_MIB: IntEntry = serverInt(
        "scheduler", "totalMemoryMiB", 0, 0, Int.MAX_VALUE, ConfigApply.WORLD_RESTART,
        "Total RAM limit for all computers on the server, in MiB. 0 = automatic (half of the maximum JVM heap).",
        "サーバーの全コンピューターの RAM の合計の上限（MiB）。0 は自動（JVM のヒープの最大値の半分）。",
        auto = 0,
    )

    /** メインスレッドで通知とホスト呼び出しに使う、tick ごとの時間の予算（マイクロ秒。#356、#719） */
    @JvmField
    public val MAIN_THREAD_BUDGET_MICROS: IntEntry = serverInt(
        "scheduler", "mainThreadBudgetMicros", (SchedulerConfig.DEFAULT_MAIN_THREAD_BUDGET_NANOS / 1000).toInt(), 100, 1_000_000,
        ConfigApply.WORLD_RESTART,
        "Time per tick the server thread spends on computer notifications and world calls, in microseconds. The rest waits for later ticks.",
        "1 tick にサーバーのスレッドが、コンピューターの通知とワールドの操作に使う時間（マイクロ秒）。残りは後の tick に回す。",
    )

    /** サーバー全体で開いたままにできるホストのファイルの数（#52、#719） */
    @JvmField
    public val HOST_FILES_TOTAL: IntEntry = serverInt(
        "scheduler", "hostFilesTotal", SchedulerConfig.DEFAULT_HOST_FILES_TOTAL, 1, 1_000_000, ConfigApply.WORLD_RESTART,
        "Maximum number of disk files kept open by all computers on the server together.",
        "サーバーの全コンピューターが開いたままにできる、ディスクのファイルの数の合計の上限。",
    )

    // ---- reboot: ゲストの再起動の待ち（#635、ADR 0635）。スケジューラを作るときに決まるので、次の起動で効く ----

    /** 待たずに起動し直す段の数 */
    @JvmField
    public val REBOOT_FREE: IntEntry = serverInt(
        "reboot", "freeReboots", RebootBackoff.DEFAULT.freeReboots, 0, 1000, ConfigApply.WORLD_RESTART,
        "Number of quick reboots a computer may make without waiting.",
        "コンピューターが待たずに再起動できる回数。",
    )

    /** 最初に待つ段の待ち（tick） */
    @JvmField
    public val REBOOT_BASE_DELAY_TICKS: IntEntry = serverInt(
        "reboot", "baseDelayTicks", RebootBackoff.DEFAULT.baseDelayTicks.toInt(), 1, 72_000, ConfigApply.WORLD_RESTART,
        "First wait before a reboot after the free ones, in ticks. Doubles with each further quick reboot.",
        "待たない回を使い切った後の、最初の再起動の待ち（tick）。続けて再起動するたびに倍になる。",
    )

    /** 待ちの上限（tick） */
    @JvmField
    public val REBOOT_MAX_DELAY_TICKS: IntEntry = serverInt(
        "reboot", "maxDelayTicks", RebootBackoff.DEFAULT.maxDelayTicks.toInt(), 1, 1_728_000, ConfigApply.WORLD_RESTART,
        "Longest wait before a reboot, in ticks. Raised to at least decayTicks.",
        "再起動の待ちの上限（tick）。decayTicks より短いときは、それに引き上げる。",
    )

    /** この長さ動くと1段戻る（tick） */
    @JvmField
    public val REBOOT_DECAY_TICKS: IntEntry = serverInt(
        "reboot", "decayTicks", RebootBackoff.DEFAULT.decayTicks.toInt(), 1, 1_728_000, ConfigApply.WORLD_RESTART,
        "Ticks a computer must run to earn back one quick reboot. In the long run, each computer reboots at most once per this many ticks.",
        "コンピューターがこの長さ動くと、再起動の段が1つ戻る（tick）。長い目で見ると、1台の再起動はこの長さに1回以下になる。",
    )

    /** 借りの上限（段） */
    @JvmField
    public val REBOOT_CAP_LEVELS: IntEntry = serverInt(
        "reboot", "capLevels", RebootBackoff.DEFAULT.capLevels, 1, 64, ConfigApply.WORLD_RESTART,
        "Most levels of reboot debt kept. Raised so the wait can reach maxDelayTicks.",
        "再起動の段の上限。待ちが maxDelayTicks に届く段の数より少ないときは、それに引き上げる。",
    )

    // ---- machine: マシンごとの上限（#719、ADR 0719）。次に電源を入れた・読み込み直したコンピューターから効く ----

    /** プロセスの数の上限 */
    @JvmField
    public val MACHINE_MAX_PROCESSES: IntEntry = serverInt(
        "machine", "maxProcesses", MachineConfig.DEFAULT.maxProcesses, 1, KernelLimits.MAX_PROCESSES_CEILING, ConfigApply.RELOAD,
        "Maximum number of processes on one computer.",
        "1台のコンピューターのプロセスの数の上限。",
    )

    /** 1 台の、スレッドを持つ待ちの枠（#1266） */
    @JvmField
    public val MACHINE_MAX_BUSY_THREADS: IntEntry = serverInt(
        "machine", "maxBusyThreads", MachineConfig.DEFAULT.maxBlockingProcesses, 1, KernelLimits.MAX_PROCESSES_CEILING, ConfigApply.RELOAD,
        "Maximum number of programs on one computer that may each occupy a thread because they compute for long inside one function. A program over the limit is terminated.",
        "1つの関数の中で長く計算し続けてスレッドを1本ずつ占めるプログラムの、1台のコンピューターでの数の上限。超えたプログラムは終わる。",
    )

    /** 1 tick に実行するホスト呼び出しの数の上限 */
    @JvmField
    public val MACHINE_MAX_HOST_CALLS_PER_TICK: IntEntry = serverInt(
        "machine", "maxHostCallsPerTick", MachineConfig.DEFAULT.maxHostCallsPerTick, 1, 4096, ConfigApply.RELOAD,
        "Maximum number of world calls (device calls and the like) one computer runs on the server thread per tick.",
        "1台のコンピューターが 1 tick にサーバーのスレッドで実行するワールドの操作（デバイスの呼び出しなど）の数の上限。",
    )

    /** イベントキューの数の上限 */
    @JvmField
    public val MACHINE_MAX_EVENT_QUEUES: IntEntry = serverInt(
        "machine", "maxEventQueues", MachineConfig.DEFAULT.maxEventQueues, 1, EventLimits.MAX_QUEUES_CEILING, ConfigApply.RELOAD,
        "Maximum number of event queues on one computer.",
        "1台のコンピューターのイベントキューの数の上限。",
    )

    /** 溜めるイベントの合計の上限（KiB） */
    @JvmField
    public val MACHINE_MAX_PENDING_EVENT_KIB: IntEntry = serverInt(
        "machine", "maxPendingEventKiB", (MachineConfig.DEFAULT.maxPendingEventBytes / KIB).toInt(), 16, 65536, ConfigApply.RELOAD,
        "Maximum total size of undelivered events held by one computer, in KiB.",
        "1台のコンピューターが溜めておける、受け取られていないイベントの大きさの合計の上限（KiB）。",
    )

    /** 同時に動かせるタイマーの数の上限 */
    @JvmField
    public val MACHINE_MAX_ARMED_TIMERS: IntEntry = serverInt(
        "machine", "maxArmedTimers", MachineConfig.DEFAULT.maxArmedTimers, 1, 4096, ConfigApply.RELOAD,
        "Maximum number of running timers on one computer.",
        "1台のコンピューターで同時に動かせるタイマーの数の上限。",
    )

    /** 開いたままにできるホストのファイルの数 */
    @JvmField
    public val MACHINE_HOST_FILES: IntEntry = serverInt(
        "machine", "hostFilesPerMachine", MachineConfig.DEFAULT.hostFilesPerMachine, 1, 4096, ConfigApply.RELOAD,
        "Maximum number of disk files one computer keeps open.",
        "1台のコンピューターが開いたままにできる、ディスクのファイルの数の上限。",
    )

    /** コンソールの入力の上限（KiB） */
    @JvmField
    public val MACHINE_CONSOLE_INPUT_KIB: IntEntry = serverInt(
        "machine", "consoleInputKiB", (MachineConfig.DEFAULT.consoleInputBytes / KIB).toInt(), 1, (Tty.MAX_SNAPSHOT_CAPACITY / KIB).toInt(),
        ConfigApply.RELOAD,
        "Console input buffer of one computer (typed and unread input), in KiB. Applies when a computer cold-boots.",
        "1台のコンピューターのコンソールの入力のバッファ（入力して読まれていない分）の大きさ（KiB）。冷えた起動のときに効く。",
    )

    /** コンソールの出力のバッファ（KiB） */
    @JvmField
    public val MACHINE_CONSOLE_OUTPUT_KIB: IntEntry = serverInt(
        "machine", "consoleOutputKiB", (MachineConfig.DEFAULT.consoleOutputBytes / KIB).toInt(), 1, (Tty.MAX_SNAPSHOT_CAPACITY / KIB).toInt(),
        ConfigApply.RELOAD,
        "Console output buffer of one computer, in KiB. Programs wait when it is full. Applies when a computer cold-boots.",
        "1台のコンピューターのコンソールの出力のバッファの大きさ（KiB）。いっぱいならプログラムが待つ。冷えた起動のときに効く。",
    )

    /** 配っていないコンソール出力の上限（KiB） */
    @JvmField
    public val MACHINE_MAX_PENDING_CONSOLE_KIB: IntEntry = serverInt(
        "machine", "maxPendingConsoleKiB", (MachineConfig.DEFAULT.maxPendingConsoleBytes / KIB).toInt(), 1, 65536, ConfigApply.RELOAD,
        "Maximum console output of one computer waiting to be shown, in KiB. Output beyond this is dropped.",
        "1台のコンピューターの、表示を待っているコンソールの出力の上限（KiB）。超えた分は捨てる。",
    )

    // ---- cpu・memory・storage: 部品のティアごとの性能値（#347、ADR 0066、#719）。次に電源を入れた・読み込み直したコンピューター、挿したディスクから効く ----

    /** ティアの項目の名前の頭（`tier1`〜`tier4`、`creative`） */
    private fun tierKey(tier: PartTier): String = if (tier == PartTier.CREATIVE) "creative" else "tier${tier.level}"

    /** ティアの説明（英語・日本語） */
    private fun tierLabel(tier: PartTier): Pair<String, String> =
        if (tier == PartTier.CREATIVE) "creative" to "クリエイティブ" else "tier ${tier.level}" to "ティア ${tier.level}"

    private fun perTier(build: (PartTier, String, Pair<String, String>) -> IntEntry): Map<PartTier, IntEntry> =
        PartTier.entries.associateWith { build(it, tierKey(it), tierLabel(it)) }

    /** CPU の 1 tick の燃料 */
    @JvmField
    public val CPU_FUEL_PER_TICK: Map<PartTier, IntEntry> = perTier { tier, key, (en, ja) ->
        serverInt(
            "cpu", "${key}FuelPerTick", tier.defaultSpec.cpuFuelPerTick.toInt(), 100_000, 1_000_000_000, ConfigApply.RELOAD,
            "Fuel (WebAssembly instructions, roughly) per tick of a $en CPU.",
            "$ja の CPU の 1 tick の燃料（おおよそ WebAssembly の命令の数）。",
        )
    }

    /** CPU でつなげるデバイスの数 */
    @JvmField
    public val CPU_MAX_DEVICES: Map<PartTier, IntEntry> = perTier { tier, key, (en, ja) ->
        serverInt(
            // 最小 3: 画面・キーボード・ケースのスピーカーは入る（ADR 0066）。最大 256: Lua の list-devices の結果の見積もり
            "cpu", "${key}MaxDevices", tier.defaultSpec.cpuMaxDevices, 3, 256, ConfigApply.RELOAD,
            "Number of devices a computer with a $en CPU can connect (the case speaker counts as one).",
            "$ja の CPU のコンピューターがつなげるデバイスの数（ケースのスピーカーも1つと数える）。",
        )
    }

    /** RAM 1 つの容量（MiB） */
    @JvmField
    public val MEMORY_MIB: Map<PartTier, IntEntry> = perTier { tier, key, (en, ja) ->
        serverInt(
            "memory", "${key}MiB", (tier.defaultSpec.memoryBytes / MIB).toInt(), 1, 4096, ConfigApply.RELOAD,
            "Capacity of one $en RAM module, in MiB. A computer's total RAM is capped at 4096 MiB.",
            "$ja の RAM 1 つの容量（MiB）。コンピューターの RAM の合計は 4096 MiB で頭打ち。",
        )
    }

    /** ディスク 1 つの容量（MiB） */
    @JvmField
    public val STORAGE_MIB: Map<PartTier, IntEntry> = perTier { tier, key, (en, ja) ->
        serverInt(
            "storage", "${key}MiB", (tier.defaultSpec.diskBytes / MIB).toInt(), 1, 65536, ConfigApply.RELOAD,
            "Capacity of one $en disk, in MiB. Lowering it does not delete files; writes that would grow a fuller disk are refused.",
            "$ja のディスク 1 つの容量（MiB）。下げてもファイルは消えず、容量を超えたディスクは増える書き込みを断る。",
        )
    }

    /** ディスク 1 つのファイル・ディレクトリの数の上限 */
    @JvmField
    public val STORAGE_MAX_ENTRIES: Map<PartTier, IntEntry> = perTier { tier, key, (en, ja) ->
        serverInt(
            "storage", "${key}MaxEntries", tier.defaultSpec.diskEntries, 16, 65536, ConfigApply.RELOAD,
            "Maximum number of files and directories on one $en disk.",
            "$ja のディスク 1 つのファイル・ディレクトリの数の上限。",
        )
    }

    // ---- save: 待機点保存（ADR 0081・0083・0084・0085）。読み直しで効く ----

    /** 自動保存の周期（tick） */
    @JvmField
    public val AUTOSAVE_PERIOD_TICKS: IntEntry = serverInt(
        "save", "autosavePeriodTicks", 6000, MIN_AUTOSAVE_PERIOD_TICKS, Int.MAX_VALUE, ConfigApply.RELOAD,
        "Interval between autosaves of running computers, in ticks. Raised to at least autosaveQuiesceTicks + 2 (a shorter interval would close computers before they are written).",
        "動いているコンピューターを自動保存する周期（tick）。autosaveQuiesceTicks + 2 より短いときは、それに引き上げる（短いと、書く前に止めた台を戻してしまう）。",
    )

    /** 自動保存で、待機点に来るのを待つ tick の数 */
    @JvmField
    public val AUTOSAVE_QUIESCE_TICKS: IntEntry = serverInt(
        "save", "autosaveQuiesceTicks", 4, 1, 1200, ConfigApply.RELOAD,
        "Ticks an autosave waits for a computer to reach a safe point.",
        "自動保存で、コンピューターが待機点に来るのを待つ tick の数。",
    )

    /** 自動保存で、tick ごとに取り出して書き込みに回す台数の上限 */
    @JvmField
    public val AUTOSAVE_WRITES_PER_TICK: IntEntry = serverInt(
        "save", "autosaveWritesPerTick", 4, 1, 1000, ConfigApply.RELOAD,
        "Maximum number of computers captured for autosave per tick.",
        "自動保存で、1 tick に取り出して書き込みに回すコンピューターの数の上限。",
    )

    /** チャンクのアンロードで、tick ごとに待機点を待つ時間の合計の上限（ミリ秒） */
    @JvmField
    public val UNLOAD_WAIT_BUDGET_MILLIS: IntEntry = serverInt(
        "save", "unloadWaitBudgetMillis", 50, 0, 10_000, ConfigApply.RELOAD,
        "Total time per tick spent waiting for computers in unloading chunks to reach a safe point, in milliseconds.",
        "チャンクのアンロードで、1 tick にコンピューターが待機点に来るのを待つ時間の合計の上限（ミリ秒）。",
    )

    /** サーバーの停止で、全台が待機点に来るのを待つ上限（ミリ秒） */
    @JvmField
    public val STOP_QUIESCE_MILLIS: IntEntry = serverInt(
        "save", "stopQuiesceMillis", 500, 0, 600_000, ConfigApply.RELOAD,
        "Time the server waits on shutdown for all computers to reach a safe point, in milliseconds.",
        "サーバーの停止で、全コンピューターが待機点に来るのを待つ上限（ミリ秒）。",
    )

    /** 差分の代わりに全体保存にする、変わった区画の比の境目 */
    @JvmField
    public val FULL_SAVE_CHANGED_RATIO: DoubleEntry = add(
        DoubleEntry(
            ConfigSide.SERVER, "save", "fullSaveChangedRatio", MachineSaveConfig.DEFAULT_FULL_SAVE_CHANGED_RATIO, 0.0, 1.0,
            ConfigApply.RELOAD,
            "Write a full save instead of a delta when more than this fraction of the rewritten pages changed from the base.",
            "書き換えた区画のうち、基準から変わった区画の割合がこれを超えたら、差分ではなく全体を保存する。",
        ),
    )

    /** 全体保存に切り替えるのに要る、変わった区画の数の下限（#668） */
    @JvmField
    public val FULL_SAVE_MIN_CHANGED_CHUNKS: IntEntry = serverInt(
        "save", "fullSaveMinChangedChunks", MachineSaveConfig.DEFAULT_FULL_SAVE_MIN_CHANGED_CHUNKS.toInt(), 0, 1_048_576,
        ConfigApply.RELOAD,
        "Write a delta regardless of the threshold when at most this many 4 KiB pages changed from the base. Pages of processes not in the base (started after it, or after a restore) are not counted as under this limit: the threshold decides, so a full save can give them a base. 0 uses the threshold alone.",
        "基準から変わった区画（4 KiB）がこの数以下なら、割合によらず差分を保存する。基準に入っていないプロセス（基準の後に起こした、復元した）がいるときは、全体保存で基準を付け直すため、この下限によらず割合で決める。0 なら割合だけで決める。",
    )

    /** 書き込み待ちの写しの合計の上限（MiB） */
    @JvmField
    public val WRITER_MAX_PENDING_MIB: IntEntry = serverInt(
        "save", "writerMaxPendingMiB", (MachineSaveConfig.DEFAULT_WRITER_MAX_PENDING_BYTES / MIB).toInt(), 1, 65536,
        ConfigApply.RELOAD,
        "Maximum total size of saves waiting to be written, in MiB. Above this, autosaves are postponed.",
        "書き込み待ちの保存の大きさの合計の上限（MiB）。これ以上なら、自動保存を先に延ばす。",
    )

    /** 1人の持ち主（公平の組。#738）のコンピューターの、保存データの合計の上限（MiB。#1285）。0 は上限なし */
    @JvmField
    public val MAX_SAVED_MIB_PER_OWNER: IntEntry = serverInt(
        "save", "maxSavedMiBPerOwner", (MachineSaveConfig.DEFAULT_MAX_SAVED_BYTES_PER_OWNER / MIB).toInt(), 0, Int.MAX_VALUE,
        ConfigApply.RELOAD,
        "Maximum total size of the saved states and programs of one owner's computers, in MiB. Above this, their new saves are refused and the previous ones are kept. Turning a computer off and on, or breaking it, frees its saves. 0 = no limit.",
        "1人の持ち主のコンピューターの、保存した状態とプログラムの大きさの合計の上限（MiB）。超えている間は新しい保存を断り、前の保存を残す。コンピューターの電源を入れ直すか壊すと、その分が減る。0 は上限なし。",
        ownerScoped = true,
    )

    /** 書き込みのスレッドを待つ上限（ミリ秒） */
    @JvmField
    public val WRITER_FLUSH_MILLIS: IntEntry = serverInt(
        "save", "writerFlushMillis", MachineSaveConfig.DEFAULT_WRITER_FLUSH_MILLIS.toInt(), 0, 600_000, ConfigApply.RELOAD,
        "Maximum time to wait for the save writer thread (on shutdown and when the pending limit is reached), in milliseconds.",
        "保存の書き込みのスレッドを待つ上限（停止のときと、書き込み待ちが上限に達したとき。ミリ秒）。",
    )

    /** tick ごとに復元を始める台数の上限 */
    @JvmField
    public val RESTORES_PER_TICK: IntEntry = serverInt(
        "save", "restoresPerTick", 16, 1, 1000, ConfigApply.RELOAD,
        "Maximum number of computers whose restore starts per tick when chunks load.",
        "チャンクの読み込みで、1 tick に復元を始めるコンピューターの数の上限。",
    )

    // ---- screenSync: 画面の同期の送信量（#359、#352）。読み直しで効く ----

    /** プレイヤーごとの画面の同期の送信量の上限（バイト/秒） */
    @JvmField
    public val SCREEN_PLAYER_BYTES_PER_SECOND: IntEntry = serverInt(
        "screenSync", "playerBytesPerSecond", ScreenSyncTraffic.DEFAULT_PLAYER_BYTES_PER_SECOND, 1, Int.MAX_VALUE,
        ConfigApply.RELOAD,
        "Maximum screen update traffic sent to one player, in bytes per second.",
        "1人のプレイヤーに送る、画面の同期の送信量の上限（バイト/秒）。",
    )

    /** サーバー全体の画面の同期の送信量の上限（バイト/秒） */
    @JvmField
    public val SCREEN_SERVER_BYTES_PER_SECOND: IntEntry = serverInt(
        "screenSync", "serverBytesPerSecond", ScreenSyncTraffic.DEFAULT_SERVER_BYTES_PER_SECOND, 1, Int.MAX_VALUE,
        ConfigApply.RELOAD,
        "Maximum screen update traffic sent to all players together, in bytes per second.",
        "全プレイヤーの合計の、画面の同期の送信量の上限（バイト/秒）。",
    )

    /** 1人の持ち主（公平の組。#738）のコンピューターの画面の同期の送信量の上限（バイト/秒）。0 は上限なし */
    @JvmField
    public val SCREEN_OWNER_BYTES_PER_SECOND: IntEntry = serverInt(
        "screenSync", "ownerBytesPerSecond", ScreenSyncTraffic.DEFAULT_GROUP_BYTES_PER_SECOND, 0, Int.MAX_VALUE,
        ConfigApply.RELOAD,
        "Maximum screen update traffic from the screens of one owner's computers, in bytes per second. 0 = no limit.",
        "1人の持ち主のコンピューターの画面から送る、画面の同期の送信量の上限（バイト/秒）。0 は上限なし。",
        ownerScoped = true,
    )

    // ---- keyboard: キーボードの入力の量（#142）。読み直した後に開いたキーボードから効く ----

    /** キーボードの入力の、ためておける量（バイト） */
    @JvmField
    public val KEYBOARD_INPUT_CAPACITY: IntEntry = serverInt(
        "keyboard", "inputCapacityBytes", KeyboardInputBudget.DEFAULT_CAPACITY, KeyboardEventCodec.MAX_PACKET_BYTES,
        Int.MAX_VALUE, ConfigApply.RELOAD,
        "Burst size of keyboard input a computer accepts, in bytes. Applies to keyboards opened after a change.",
        "キーボードの入力を一度に受け取れる量（バイト）。変えた後に開いたキーボードから効く。",
    )

    /** キーボードの入力の、tick ごとに戻る量（バイト） */
    @JvmField
    public val KEYBOARD_INPUT_REFILL_PER_TICK: IntEntry = serverInt(
        "keyboard", "inputRefillBytesPerTick", KeyboardInputBudget.DEFAULT_REFILL_PER_TICK, 0, Int.MAX_VALUE,
        ConfigApply.RELOAD,
        "Keyboard input allowance restored per tick, in bytes. Applies to keyboards opened after a change.",
        "キーボードの入力の、1 tick ごとに戻る量（バイト）。変えた後に開いたキーボードから効く。",
    )

    // ---- access: 持ち主と権限（#131、ADR 0131）。読み直しで効く ----

    /** この権限レベル以上のプレイヤー（OP）は、持ち主のあるコンピューターも操作・破壊・管理できる */
    @JvmField
    public val ACCESS_OP_PERMISSION_LEVEL: IntEntry = serverInt(
        "access", "opPermissionLevel", AccessRules.DEFAULT_OP_PERMISSION_LEVEL, 1, 4, ConfigApply.RELOAD,
        "Players with at least this permission level can use, break and manage computers owned by others.",
        "この権限レベル以上のプレイヤーは、ほかの人が持ち主のコンピューターも操作・破壊・管理できる。",
        ownerScoped = true,
    )

    /** 保留の追加の期限（時間） */
    @JvmField
    public val ACCESS_PENDING_INVITE_HOURS: IntEntry = serverInt(
        "access", "pendingInviteHours", AccessRules.DEFAULT_PENDING_TTL_HOURS, 1, 720, ConfigApply.RELOAD,
        "Hours a member added by name waits for that player to use the computer before it expires.",
        "名前で足したメンバーが、そのプレイヤーがコンピューターを使うのを待つ時間（時間）。過ぎたら取り消す。",
        ownerScoped = true,
    )

    /** 1台のメンバーの上限 */
    @JvmField
    public val ACCESS_MAX_MEMBERS: IntEntry = serverInt(
        "access", "maxMembers", AccessRules.DEFAULT_MAX_MEMBERS, 0, 256, ConfigApply.RELOAD,
        "Maximum number of members of one computer.",
        "1台のコンピューターのメンバーの数の上限。",
        ownerScoped = true,
    )

    /** 1台の保留の上限 */
    @JvmField
    public val ACCESS_MAX_PENDING_INVITES: IntEntry = serverInt(
        "access", "maxPendingInvites", AccessRules.DEFAULT_MAX_PENDING, 0, 64, ConfigApply.RELOAD,
        "Maximum number of members added by name that are still waiting, per computer.",
        "1台のコンピューターの、名前で足してまだ待っているメンバーの数の上限。",
        ownerScoped = true,
    )

    /** OS からの依頼（#110）の期限（秒） */
    @JvmField
    public val ACCESS_REQUEST_TTL_SECONDS: IntEntry = serverInt(
        "access", "requestTtlSeconds", AccessRequestRules.DEFAULT_TTL_SECONDS, 30, 86400, ConfigApply.RELOAD,
        "Seconds a change requested by a program on a computer waits for the owner or an operator to approve it.",
        "コンピューターのプログラムが出した変更の依頼が、持ち主か OP の承認を待つ時間（秒）。過ぎたら取り消す。",
        ownerScoped = true,
    )

    /** 1台の承認待ちの依頼の上限（#110） */
    @JvmField
    public val ACCESS_MAX_REQUESTS_PER_COMPUTER: IntEntry = serverInt(
        "access", "maxRequestsPerComputer", AccessRequestRules.DEFAULT_MAX_OUTSTANDING, 1, 32, ConfigApply.RELOAD,
        "Maximum number of change requests from one computer that are waiting for approval.",
        "1台のコンピューターの、承認を待っている変更の依頼の数の上限。",
        ownerScoped = true,
    )

    /** すべての項目（宣言の順） */
    @JvmField
    public val ENTRIES: List<ConfigEntry<*>> = entries.toList()

    /**
     * [side] の項目（宣言の順）。
     *
     * [ownerGroups] が false なら、持ち主の仕組みに依る項目（[ConfigEntry.ownerScoped]）を除く（#897）。持ち主の仕組み
     * （PlayerAccess と、ケースから渡す公平の組の鍵）を持たない接続層は、spec の登録と値の写しの両方にこの一覧を使い、
     * 意味の違う項目をコンフィグに出さない。その接続層は、組み立て（[schedulerConfig]・[screenSyncTraffic]）にも同じ値を渡す
     */
    @JvmStatic
    @JvmOverloads
    public fun entries(side: ConfigSide, ownerGroups: Boolean = true): List<ConfigEntry<*>> =
        ENTRIES.filter { it.side == side && (ownerGroups || !it.ownerScoped) }

    /** 区画の説明（英語・日本語）。TOML の区画のコメントに出す */
    @JvmField
    public val SECTION_COMMENTS: Map<String, List<String>> = mapOf(
        "scheduler" to listOf(
            "Threads and server-wide limits. Changes take effect when the world is next opened.",
            "スレッドとサーバー全体の上限。変えた値は、次にワールドを開いたときに効く。",
        ),
        "reboot" to listOf(
            "Waits before a computer that keeps rebooting starts again. Changes take effect when the world is next opened.",
            "再起動を繰り返すコンピューターが、起動し直すまでの待ち。変えた値は、次にワールドを開いたときに効く。",
        ),
        "machine" to listOf(
            "Limits of each computer. Changes apply to computers powered on or loaded afterwards; lowering them can make saved computers cold-boot.",
            "コンピューター1台ごとの上限。変えた値は、その後に電源を入れた・読み込んだコンピューターから効く。下げると、保存済みのコンピューターが冷えた起動になることがある。",
        ),
        "cpu" to listOf(
            "Performance of each CPU tier. Changes apply to computers powered on or loaded afterwards.",
            "CPU のティアごとの性能。変えた値は、その後に電源を入れた・読み込んだコンピューターから効く。",
        ),
        "memory" to listOf(
            "Capacity of each RAM tier. Changes apply to computers powered on or loaded afterwards; lowering them can make saved computers cold-boot.",
            "RAM のティアごとの容量。変えた値は、その後に電源を入れた・読み込んだコンピューターから効く。下げると、保存済みのコンピューターが冷えた起動になることがある。",
        ),
        "storage" to listOf(
            "Capacity of each disk tier. Changes apply to disks inserted or computers powered on afterwards; files are kept when lowered.",
            "ディスクのティアごとの容量。変えた値は、その後に挿した・電源を入れたコンピューターのディスクから効く。下げてもファイルは消えない。",
        ),
        "save" to listOf("Saving and restoring running computers.", "動いているコンピューターの保存と復元。"),
        "screenSync" to listOf("Network budget for screen updates.", "画面の更新を送る量の予算。"),
        "keyboard" to listOf("Limits on keyboard input.", "キーボードの入力の上限。"),
        "access" to listOf("Owners and permissions of computers.", "コンピューターの持ち主と権限。"),
    )

    /** [section] の区画の名前の lang のキー */
    @JvmStatic
    public fun sectionTranslationKey(section: String): String = ConfigEntry.TRANSLATION_PREFIX + section

    // ---- 値から core の設定を組み立てる ----

    /**
     * [values] からスケジューラの設定を作る。「自動」の項目は [SchedulerConfig] の既定に任せる。
     *
     * [ownerGroups] が false なら、公平の組（#738）ごとの上限を掛けない（許可・読み込み・スレッドを持つ待ちの枠とも 0 = 上限なし。読み込みを待つバイト数の組の段も外す。#897・#1267）。持ち主の仕組みを
     * 持たない接続層では全台が `FairShareGroup.NONE` の1組になり、組ごとの上限がサーバー全体の上限として効いてしまうため。
     * そのときは [values] の組ごとの項目を読まない（コンフィグに出していないので、読むと既定の 64 が入る）。
     * 全体の上限（許可・スレッドを持つ待ちの枠・読み込みの1台ごとの上限）はそのまま効く。
     * [diskSpace] は、ワールドのディスクの空きの番人（#1285。既定は、空きを見ない）
     */
    @JvmStatic
    @JvmOverloads
    public fun schedulerConfig(
        values: ConfigValues,
        moduleStore: ModuleStore,
        ownerGroups: Boolean = true,
        diskSpace: DiskSpaceGuard = DiskSpaceGuard.UNLIMITED,
    ): SchedulerConfig {
        val builder = SchedulerConfig.builder()
            .threadStackBytes(values[THREAD_STACK_KIB] * KIB)
            .workerStackBytes(values[WORKER_STACK_KIB] * KIB)
            .maxConcurrentMachinesPerGroup(if (ownerGroups) values[MAX_CONCURRENT_MACHINES_PER_OWNER] else 0)
            .maxPendingLoadsPerGroup(if (ownerGroups) values[MAX_PENDING_LOADS_PER_OWNER] else 0)
            .ownerGroups(ownerGroups)
            .maxBlockingProcesses(values[MAX_BUSY_THREADS])
            .maxBlockingProcessesPerGroup(if (ownerGroups) values[MAX_BUSY_THREADS_PER_OWNER] else 0)
            .guaranteedBlockingProcessesPerGroup(if (ownerGroups) values[GUARANTEED_BUSY_THREADS_PER_OWNER] else 0)
            .compilerThreads(values[COMPILER_THREADS])
            .programCacheEntries(values[PROGRAM_CACHE_ENTRIES])
            .programCacheBytes(values[PROGRAM_CACHE_MIB] * MIB)
            .moduleStore(moduleStore)
            .diskSpace(diskSpace)
            .mainThreadBudgetNanos(values[MAIN_THREAD_BUDGET_MICROS] * 1000L)
            .hostFilesTotal(values[HOST_FILES_TOTAL])
            .rebootBackoff(rebootBackoff(values))
        values[MAX_CONCURRENT_MACHINES].let { if (it != MAX_CONCURRENT_MACHINES.auto) builder.maxConcurrentMachines(it) }
        values[TOTAL_MEMORY_MIB].let { if (it != TOTAL_MEMORY_MIB.auto) builder.totalMemoryBytes(it * MIB) }
        return builder.build()
    }

    /**
     * [values] から再起動の待ちを作る（#635、#719）。上限の見積もり（ADR 0635: 1台の再起動は長い目で見て `decayTicks` に1回以下）が
     * 成り立つよう、`maxDelayTicks` を `decayTicks` 以上に、`capLevels` を待ちが `maxDelayTicks` に届く段の数以上に引き上げる
     */
    internal fun rebootBackoff(values: ConfigValues): RebootBackoff {
        val free = values[REBOOT_FREE]
        val base = values[REBOOT_BASE_DELAY_TICKS].toLong()
        val decay = values[REBOOT_DECAY_TICKS].toLong()
        val maxDelay = maxOf(values[REBOOT_MAX_DELAY_TICKS].toLong(), decay)
        // base から倍々にして maxDelay に届くまでの回数
        var shifts = 0
        var d = base
        while (d < maxDelay) {
            d = d shl 1
            shifts++
        }
        val cap = maxOf(values[REBOOT_CAP_LEVELS], free + 1 + shifts)
        return RebootBackoff(free, base, maxDelay, decay, cap)
    }

    /** 最後に組み立てた [machineProfile]（コンフィグの写しの参照と組。読み直しは別スレッドから来るので、組ごと差し替える） */
    @Volatile
    private var lastProfile: Pair<ConfigValues, MachineProfile>? = null

    /**
     * [values] からマシンの設定の元（上限とティアごとの性能値）を作る（#719）。同じ写し（参照）には同じものを返すので、
     * 電源を入れる・戻す・ディスクを挿すたびに呼んでよい（台ごとに作り直さない）。どのスレッドから呼んでもよい
     */
    @JvmStatic
    public fun machineProfile(values: ConfigValues): MachineProfile {
        lastProfile?.let { (v, p) -> if (v === values) return p }
        val base = MachineConfig.builder()
            .maxProcesses(values[MACHINE_MAX_PROCESSES])
            .maxBlockingProcesses(values[MACHINE_MAX_BUSY_THREADS])
            .maxHostCallsPerTick(values[MACHINE_MAX_HOST_CALLS_PER_TICK])
            .maxEventQueues(values[MACHINE_MAX_EVENT_QUEUES])
            .maxPendingEventBytes((values[MACHINE_MAX_PENDING_EVENT_KIB] * KIB).toInt())
            .maxArmedTimers(values[MACHINE_MAX_ARMED_TIMERS])
            .hostFilesPerMachine(values[MACHINE_HOST_FILES])
            .consoleInputBytes((values[MACHINE_CONSOLE_INPUT_KIB] * KIB).toInt())
            .consoleOutputBytes((values[MACHINE_CONSOLE_OUTPUT_KIB] * KIB).toInt())
            .maxPendingConsoleBytes(values[MACHINE_MAX_PENDING_CONSOLE_KIB] * KIB)
            .build()
        val specs = PartTier.entries.associateWith { tier ->
            PartSpec(
                cpuFuelPerTick = values[CPU_FUEL_PER_TICK.getValue(tier)].toLong(),
                memoryBytes = values[MEMORY_MIB.getValue(tier)] * MIB,
                diskBytes = values[STORAGE_MIB.getValue(tier)] * MIB,
                diskEntries = values[STORAGE_MAX_ENTRIES.getValue(tier)],
                cpuMaxDevices = values[CPU_MAX_DEVICES.getValue(tier)],
            )
        }
        return MachineProfile(base, specs).also { lastProfile = values to it }
    }

    /** [values] から待機点保存の設定を作る。[ownerGroups] が false なら、持ち主ごとの総量の上限を掛けない（0。理由は [schedulerConfig] と同じ） */
    @JvmStatic
    @JvmOverloads
    public fun machineSaveConfig(values: ConfigValues, ownerGroups: Boolean = true): MachineSaveConfig = MachineSaveConfig(
        autosavePeriodTicks = maxOf(
            values[AUTOSAVE_PERIOD_TICKS].toLong(),
            values[AUTOSAVE_QUIESCE_TICKS].toLong() + AUTOSAVE_PERIOD_MARGIN_TICKS,
        ),
        autosaveQuiesceTicks = values[AUTOSAVE_QUIESCE_TICKS],
        autosaveWritesPerTick = values[AUTOSAVE_WRITES_PER_TICK],
        unloadWaitBudgetMillis = values[UNLOAD_WAIT_BUDGET_MILLIS].toLong(),
        stopQuiesceMillis = values[STOP_QUIESCE_MILLIS].toLong(),
        fullSaveChangedRatio = values[FULL_SAVE_CHANGED_RATIO],
        fullSaveMinChangedChunks = values[FULL_SAVE_MIN_CHANGED_CHUNKS].toLong(),
        writerMaxPendingBytes = values[WRITER_MAX_PENDING_MIB] * MIB,
        writerFlushMillis = values[WRITER_FLUSH_MILLIS].toLong(),
        restoresPerTick = values[RESTORES_PER_TICK],
        maxSavedBytesPerOwner = if (ownerGroups) values[MAX_SAVED_MIB_PER_OWNER] * MIB else 0,
    )

    /**
     * [values] から画面の同期の送信量の勘定を作る（作り直すと、プレイヤーごとの勘定は空に戻る）。
     *
     * [ownerGroups] が false なら、組ごとの上限を掛けない（0 = 上限なし。#897。理由は [schedulerConfig] と同じ）
     */
    @JvmStatic
    @JvmOverloads
    public fun <P : Any> screenSyncTraffic(values: ConfigValues, ownerGroups: Boolean = true): ScreenSyncTraffic<P> =
        ScreenSyncTraffic(
            values[SCREEN_PLAYER_BYTES_PER_SECOND],
            values[SCREEN_SERVER_BYTES_PER_SECOND],
            if (ownerGroups) values[SCREEN_OWNER_BYTES_PER_SECOND] else 0,
        )

    /** [values] から、キーボード1つの入力の予算を作る */
    @JvmStatic
    public fun keyboardInputBudget(values: ConfigValues): KeyboardInputBudget =
        KeyboardInputBudget(values[KEYBOARD_INPUT_CAPACITY], values[KEYBOARD_INPUT_REFILL_PER_TICK])

    /**
     * [values] に合うキーボードの入力の予算。[existing]（使いかけの予算）が今の値（ためておける量・戻る量）と同じならそれを返し、
     * 違えば作り直す（使った分は戻る）。使いかけの予算は満タンに戻るまで残るので、値を変えた後に開いたキーボードにも、
     * 古い値の予算が残らないようにする
     */
    @JvmStatic
    public fun keyboardInputBudget(values: ConfigValues, existing: KeyboardInputBudget?): KeyboardInputBudget {
        val capacity = values[KEYBOARD_INPUT_CAPACITY]
        val refill = values[KEYBOARD_INPUT_REFILL_PER_TICK]
        return if (existing != null && existing.capacity == capacity && existing.refillPerTick == refill) {
            existing
        } else {
            KeyboardInputBudget(capacity, refill)
        }
    }

    /** [values] から持ち主と権限の仮値を作る（#131） */
    @JvmStatic
    public fun accessRules(values: ConfigValues): AccessRules = AccessRules(
        values[ACCESS_OP_PERMISSION_LEVEL],
        AccessRules.hoursToMillis(values[ACCESS_PENDING_INVITE_HOURS]),
        values[ACCESS_MAX_MEMBERS],
        values[ACCESS_MAX_PENDING_INVITES],
    )

    /** [values] から OS からの依頼の期限と件数の仮値を作る（#110） */
    @JvmStatic
    public fun accessRequestRules(values: ConfigValues): AccessRequestRules = AccessRequestRules(
        values[ACCESS_REQUEST_TTL_SECONDS] * 1000L,
        values[ACCESS_MAX_REQUESTS_PER_COMPUTER],
    )
}
