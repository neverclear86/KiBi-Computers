package pro.ikili.kibicomputers.neoforge.machine

import com.mojang.logging.LogUtils
import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTestServer
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.Tag
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ChunkHolder
import net.minecraft.server.level.FullChunkStatus
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.storage.LevelResource
import net.neoforged.neoforge.common.NeoForge
import net.neoforged.neoforge.event.level.ChunkDataEvent
import net.neoforged.neoforge.event.level.ChunkEvent
import net.neoforged.neoforge.event.level.ChunkTicketLevelUpdatedEvent
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent
import net.neoforged.neoforge.event.server.ServerStoppedEvent
import net.neoforged.neoforge.event.server.ServerStoppingEvent
import net.neoforged.neoforge.event.tick.ServerTickEvent
import pro.ikili.kibicomputers.core.KiBiComputers
import pro.ikili.kibicomputers.core.config.ConfigValues
import pro.ikili.kibicomputers.core.config.ConfigSide
import pro.ikili.kibicomputers.core.config.KiBiConfig
import pro.ikili.kibicomputers.core.config.OverridableValue
import pro.ikili.kibicomputers.core.kernel.HeapBudgets
import pro.ikili.kibicomputers.core.kernel.SchedulerConfig
import pro.ikili.kibicomputers.core.machine.MachineErrorListener
import pro.ikili.kibicomputers.core.machine.MachineManager
import pro.ikili.kibicomputers.core.persist.AutosaveCapture
import pro.ikili.kibicomputers.core.persist.AutosaveTarget
import pro.ikili.kibicomputers.core.persist.CaptureSubmitResult
import pro.ikili.kibicomputers.core.persist.ChunkMarkResult
import pro.ikili.kibicomputers.core.persist.DiskSpaceGuard
import pro.ikili.kibicomputers.core.persist.FileModuleStore
import pro.ikili.kibicomputers.core.persist.MachineIdentity
import pro.ikili.kibicomputers.core.persist.MachineIdentityLimits
import pro.ikili.kibicomputers.core.persist.MachineOwner
import pro.ikili.kibicomputers.core.persist.MachineResidence
import pro.ikili.kibicomputers.core.persist.MachineResidences
import pro.ikili.kibicomputers.core.persist.MachineSaveConfig
import pro.ikili.kibicomputers.core.persist.ModuleStore
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.PendingSave
import pro.ikili.kibicomputers.core.persist.QuiesceHandle
import pro.ikili.kibicomputers.core.persist.ResidenceStats
import pro.ikili.kibicomputers.core.persist.SaveCompletion
import pro.ikili.kibicomputers.core.persist.UnsavedMark
import pro.ikili.kibicomputers.core.util.CanonicalUuid
import pro.ikili.kibicomputers.neoforge.computer.CaseAccess
import pro.ikili.kibicomputers.neoforge.computer.CaseBlockEntity
import pro.ikili.kibicomputers.neoforge.config.KiBiConfigs
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Consumer

/** サーバーの中のマシンのキー: ディメンションとブロックの座標。 */
data class MachineKey(val dimension: ResourceKey<Level>, val pos: BlockPos) {
    companion object {
        /** [level] の [pos] のキー。[pos] は変わらない座標に写す。 */
        fun of(level: Level, pos: BlockPos): MachineKey = MachineKey(level.dimension(), pos.immutable())
    }
}

/**
 * サーバー側のマシン管理（#120）と待機点保存（#81、ADR 0081）の接続層。サーバーの起動・停止・tick・チャンクの出来事を、`core` につなぐ。
 * 全台の保存の順序（完了の配り・復元の順番待ち・自動保存・取り出し）は `core` の [MachineResidences]（[residences]。#1288）が持つ。
 * ここに残すのは、イベントの登録、チャンクの FULL の出入り、チャンクへの印、チャンクの NBT から世代を拾う所。
 *
 * - サーバーの起動（[ServerAboutToStartEvent]。ワールドとチャンクを読み込む前）に [MachineManager] を作る
 * - 毎 tick の始め（[ServerTickEvent.Pre]）に [MachineResidences.tick] を呼ぶ
 * - チャンクのアンロード（[ChunkEvent.Unload]）: そのチャンクのケースを [MachineResidences.unload] に渡し、チャンクに `setUnsaved(true)` を
 *   付ける（続く `ChunkMap.save` が書く。書き終わりは待たない。#84 の規則 4）
 * - チャンクが FULL でなくなった（[ChunkTicketLevelUpdatedEvent] でチケットの段階が 33 を超えた。#545）: [MachineResidences.demote] に
 *   渡してから、マシンを外す（[CaseBlockEntity.chunkDemoted]）。書き終わったら、そのチャンクに `setUnsaved(true)` を付け、holder の
 *   `wasAccessibleSinceLastSave` も立て直す（#84 の規則 5。[ChunkInternals.markDemotedChunkUnsaved]。#761）。
 *   スポーンのチャンク・強制読み込み・チャンクローダーのまわりのチャンクは、FULL でなくなってもアンロードされずメモリに残るため。
 *   イベントの中では印を付けるだけで、tick の終わり（[ServerTickEvent.Post]）に、tick の時間が残っている間だけ流す（1 tick に最低1チャンク）。
 *   流す前に FULL に戻ったチャンクは何もしない。FULL に戻ったチャンクのケースは、アンロードの後に読み込み直したのと同じく電源が切れている
 * - チャンクの保存（[ChunkDataEvent.Save]）: NBT に入ったケースの世代を、持ち主の位置のタグだけで `markChunkGeneration` に渡す
 * - サーバーの停止（[ServerStoppingEvent]。`saveAllChunks` の前）: [MachineResidences.stop]。印は、FULL でないチャンクにも付く（#653）。
 *   止めた台は [ServerStoppedEvent] で捨てるまで止めたまま。最後に、チャンクのアンロードの列を流しきる（[ChunkUnloadDrain]。#540）
 * - サーバーが止まった後（[ServerStoppedEvent]）に全マシンを止め、スレッドが終わるのを待つ（上限 [SHUTDOWN_TIMEOUT_MILLIS]）
 *
 * マシンの中や接続層の通知で起きた例外は、サーバーを落とさずログに書く。
 */
object ServerMachines {
    private val LOGGER = LogUtils.getLogger()

    /** 停止のときに、マシンのスレッドが終わるのを待つ上限 */
    const val SHUTDOWN_TIMEOUT_MILLIS: Long = 5_000

    private val ERRORS = MachineErrorListener { message, error -> LOGGER.error(message, error) }

    @Volatile
    private var manager: MachineManager<MachineKey>? = null

    /** 動いているサーバーのマシン管理。サーバーが動いていなければ `null` */
    val current: MachineManager<MachineKey>?
        get() = manager

    /**
     * 待機点保存の設定の2層（#202）。コンフィグ（[KiBiConfigs.server]）の値の上に、テスト（GameTest・負荷試験）の上書きが載る。
     * メインスレッドだけで使う
     */
    private val save = OverridableValue(MachineSaveConfig.DEFAULT)

    /** 全台の保存の進行役（core。#1288）。サーバーをまたいで同じものを使い、起動の前と止まった後に空にする */
    internal val residences: MachineResidences = MachineResidences(Stats) { WorldMachineSaves.current }.also {
        it.afterCaptureForTest = Consumer { targets ->
            if (afterCaptureForTest.isNotEmpty()) for (be in targets.mapNotNull { r -> r.case }) afterCaptureForTest[be]?.invoke(be)
        }
    }

    /** 最後に当てたコンフィグの写し（参照の違いで、読み直しを見つける） */
    private var appliedConfig: ConfigValues? = null

    /** サーバーのコンフィグを読んだ後で、サーバーを作る前（[onServerAboutToStart]）に、コンフィグが読まれていたか（テスト用） */
    @Volatile
    internal var configLoadedAtStart: Boolean = false
        private set

    /**
     * 待機点保存の設定（#202。コンフィグの値。値はまだ仮で、確定は #251）。負荷試験・GameTest が差し替え、終わったら戻す。
     * 差し替えている間に読み直したコンフィグは、元の値に戻したときに効く（[OverridableValue]）
     */
    internal var saveConfig: MachineSaveConfig
        get() = save.value
        set(value) {
            val previous = save.value
            save.set(value)
            applySaveConfig(previous)
        }

    /** 自動保存の列が使っている設定（テスト用）。いつも [saveConfig] と同じになる */
    internal val rotationConfig: MachineSaveConfig get() = residences.rotationConfig

    /** スケジューラを作った設定（テスト用）。サーバーが動いていなければ `null` */
    @Volatile
    internal var schedulerConfig: SchedulerConfig? = null
        private set

    /** スケジューラの設定を、今のコンフィグ（[KiBiConfigs.server]）から作る。サーバーを開くとき（[onServerAboutToStart]）に使う */
    internal fun schedulerConfigFromConfig(modules: ModuleStore): SchedulerConfig =
        KiBiConfig.schedulerConfig(KiBiConfigs.server, modules, diskSpace = diskSpace)

    /** [saveConfig] が [previous] から変わったら、自動保存の列と書き込みの上限に当てる */
    private fun applySaveConfig(previous: MachineSaveConfig) {
        val value = saveConfig
        if (value == previous) return
        residences.saveConfig = value
        WorldMachineSaves.current?.let {
            it.maxPendingBytes = value.writerMaxPendingBytes
            it.maxSavedBytesPerOwner = value.maxSavedBytesPerOwner
            it.claimWaitMillis = value.writerFlushMillis
        }
    }

    /**
     * コンフィグの写しが変わっていたら、読み直しで効く値を当てる（#202）。読み直しはファイルを見張るスレッドで写しを
     * 差し替えるだけなので、ここ（メインスレッドの tick の始め）で当てる。変わっていなければ参照を1回比べるだけ
     */
    internal fun applyConfigIfChanged() {
        if (KiBiConfigs.server === appliedConfig) return
        applyConfig(save.value)
    }

    /** 今のコンフィグの写しを [save] に入れ、[previous] から変わっていれば当てる */
    private fun applyConfig(previous: MachineSaveConfig) {
        val values = KiBiConfigs.server
        appliedConfig = values
        save.configure(KiBiConfig.machineSaveConfig(values))
        applySaveConfig(previous)
    }

    /**
     * 新しいサーバーを開くときに、テストの上書きを捨て、今のコンフィグを当て直す。上書きが戻されずに残っていても
     * （統合サーバーの開き直しなど）、設定と自動保存の列がずれない
     */
    internal fun resetConfigForNewServer() {
        val previous = save.value
        save.clearOverride()
        applyConfig(previous)
    }

    /**
     * MOD の自動保存を回すか。GameTest のサーバー（`runGameTestServer`・`runLoadTestServer`）では、起動のときに切る
     * （ほかのテストのケースを止めて、結果を揺らさないように）。負荷試験（`LoadRun`）は試験の間だけ有効にし、終わったら戻す
     */
    internal var autosaveEnabled: Boolean by residences::autosaveEnabled

    /** 動いているサーバーのモジュールの置き場（#82。掃除が使う。#564）。サーバーの起動ごとに作り直す */
    @Volatile
    internal var moduleStore: FileModuleStore? = null
        private set

    /** 動いているサーバーのワールドのディスクの空きの番人（#1285）。サーバーの起動ごとに作り直す */
    @Volatile
    internal var diskSpace: DiskSpaceGuard = DiskSpaceGuard.UNLIMITED
        private set

    /** 空きが足りないことを OP に知らせてある（[announceDiskSpace]） */
    private var lowDiskAnnounced = false

    /** FULL でなくなって、まだ流していないチャンク（積んだ順）。メインスレッドだけで使う（#545） */
    private val demoted = LinkedHashMap<ChunkHolder, ServerLevel>()

    /** FULL に戻ったチャンク（#85。次の tick の終わりに、電源が入っていたケースを復元の順番待ちに入れる）。メインスレッドだけで使う */
    private val promoted = LinkedHashMap<ChunkHolder, ServerLevel>()

    /** 数え口（負荷試験・GameTest 用）。一般のものは core の [ResidenceStats]。メインスレッドだけで読み書きする */
    internal object Stats : ResidenceStats() {
        /** 受けた [ChunkEvent.Unload] のうち、ケースのあったもの */
        var unloadEventsWithCases: Long = 0

        /** FULL でなくなったチャンク（[ChunkTicketLevelUpdatedEvent]）のうち、動いているケースのあったもの（#545） */
        var demotedChunksWithCases: Long = 0

        /** FULL でなくなったチャンクで外したマシンの数（#545。取り出して書いた数は [unloadCaptures] に入る） */
        var demotedMachines: Long = 0

        /**
         * 世代のファイルを書くたびに [saves] に1件残すか（負荷試験が有効にする。ふだんは残さない）。
         * 有効な間は、予約を区間（[window]。[reset] で次に進む）ごとに分け、前の区間に予約した完了（と、無効な間に予約した完了）は
         * [saves] や時間・数の数え口に入れず、[staleCompletions] に数える（#614）
         */
        var recordSaves: Boolean = false

        /** 今の区間の番号（[reset] のたびに増える。[recordSaves] のときだけ使う。#614） */
        var window: Long = 0
            private set

        /** 今の区間に予約した書き込みの数（[recordSaves] のときだけ数える。#614） */
        var windowSubmits: Long = 0

        /** 今の区間に予約した書き込みのうち、完了（書けた・書けなかった）を受け取った数（[recordSaves] のときだけ数える。#614） */
        var windowCompletions: Long = 0

        /** 今の区間に予約して、まだ完了を受け取っていない書き込みの数（[recordSaves] のときだけ意味を持つ。#614） */
        val windowOutstanding: Long get() = windowSubmits - windowCompletions

        /** 今の区間より前に予約した書き込みの完了の数（[recordSaves] のときだけ数える。数え口には入れない。#614） */
        var staleCompletions: Long = 0

        /** 世代のファイルを書いた1回ごとの記録（[recordSaves] のときだけ。古い順） */
        val saves: MutableList<SaveSample> = ArrayList()

        override fun recordSubmit(submitted: CaptureSubmitResult, store: MachineSaveStore?) {
            super.recordSubmit(submitted, store)
            if (!recordSaves) return
            submitOf[submitted.pending] =
                SubmitInfo(submitted.captureNanos, window, System.nanoTime(), submitted.pending.case?.level?.server?.tickCount ?: -1)
            windowSubmits++
        }

        /** [recordSaves] の間は、今の区間に予約した完了だけを数え口に入れる（#614） */
        override fun recordCompletion(completion: SaveCompletion) {
            val info = submitOf.remove(completion.pending)
            if (!recordSaves) {
                super.recordCompletion(completion)
                return
            }
            if (info == null || info.window != window) {
                staleCompletions++
                return
            }
            windowCompletions++
            super.recordCompletion(completion)
            val result = completion.result ?: return
            saves += SaveSample(
                completion.pending.case?.blockPos ?: BlockPos.ZERO,
                info.captureNanos, result.encodeNanos, result.fileWriteNanos, result.fileBytes, result.tmpfsBytes, result.delta,
            )
        }

        override fun reset() {
            super.reset()
            unloadEventsWithCases = 0
            demotedChunksWithCases = 0
            demotedMachines = 0
            saves.clear()
            window++
            windowSubmits = 0
            windowCompletions = 0
            staleCompletions = 0
        }
    }

    /**
     * 世代のファイルを1つ書いた記録（負荷試験用。#553）。
     *
     * @property pos ケースの位置
     * @property captureNanos 取り出し（`captureCopy`）の時間
     * @property encodeNanos 符号化の時間
     * @property fileWriteNanos ファイルの書き込み（fsync を含む。ID を振った `owner.bin` も）の時間
     * @property fileBytes 世代のファイルの大きさ
     * @property tmpfsBytes `TMPFS` 節の中身の大きさ
     */
    internal data class SaveSample(
        val pos: BlockPos,
        val captureNanos: Long,
        val encodeNanos: Long,
        val fileWriteNanos: Long,
        val fileBytes: Int,
        val tmpfsBytes: Int,
        /** 差分の世代（#83） */
        val delta: Boolean = false,
    )

    /** NeoForge のイベントバスに登録する。MOD の初期化で1回だけ呼ぶ。 */
    fun register() {
        NeoForge.EVENT_BUS.addListener(::onServerAboutToStart)
        NeoForge.EVENT_BUS.addListener(::onServerTick)
        NeoForge.EVENT_BUS.addListener(::onServerTickPost)
        NeoForge.EVENT_BUS.addListener(::onChunkUnload)
        NeoForge.EVENT_BUS.addListener(::onChunkTicketLevelUpdated)
        NeoForge.EVENT_BUS.addListener(::onChunkDataSave)
        NeoForge.EVENT_BUS.addListener(::onServerStopping)
        NeoForge.EVENT_BUS.addListener(::onServerStopped)
    }

    private fun onServerAboutToStart(event: ServerAboutToStartEvent) {
        // 前のサーバーのものが残っていれば止める（統合サーバーを開き直したときなど）
        manager?.let { stop(it) }
        // ワールドごとの時計（#439）も作り直す（統合サーバーを開き直したとき、前のワールドの時計を使い回さない）
        WorldClocks.clear()
        residences.clear()
        demoted.clear()
        promoted.clear()
        unmarkedCases.clear()
        submitOf.clear()
        // GameTest のサーバーでは自動保存を切る（負荷試験は自分で有効にする）
        autosaveEnabled = event.server !is GameTestServer
        // 待機点保存が指すモジュールの置き場（#82）: <world>/kibicomputers/modules
        val world = event.server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize()
        val modules = FileModuleStore(world.resolve(KiBiComputers.MOD_ID).resolve("modules"))
        moduleStore = modules
        // GameTest の結果を、動かす機械の空きに頼らせない
        diskSpace = if (event.server is GameTestServer) DiskSpaceGuard.UNLIMITED else DiskSpaceGuard.forDirectory(world.resolve(KiBiComputers.MOD_ID))
        lowDiskAnnounced = false
        // コンフィグ（#202）。SERVER のコンフィグは、このイベントの前（ServerLifecycleHooks.handleServerAboutToStart）に読まれる。
        // スレッドの数などは、ここで作るときに決まる（読み直しでは変えない。ADR 0202）
        configLoadedAtStart = KiBiConfigs.isLoaded(ConfigSide.SERVER)
        resetConfigForNewServer()
        val scheduler = schedulerConfigFromConfig(modules)
        schedulerConfig = scheduler
        manager = MachineManager(scheduler, ERRORS)
        // ヒープの枠の内訳（#1290）。書き込み待ちの上限は読み直しで変わるので、起動時の値
        val budgets = HeapBudgets(Runtime.getRuntime().maxMemory(), scheduler)
        val savePending = saveConfig.writerMaxPendingBytes
        if (budgets.exceedsHeap(savePending)) LOGGER.warn(budgets.summary(savePending)) else LOGGER.info(budgets.summary(savePending))
    }

    // ---- core の進行役（[residences]）への口。ケースで受ける（GameTest と負荷試験が使う） ----

    /** 電源が入っていたケースを、復元の順番待ちに入れる（[MachineResidences.offerRestore]） */
    internal fun offerRestore(be: CaseBlockEntity): Unit = residences.offerRestore(be.residence)

    /** 復元の順番待ちから外す（[MachineResidences.cancelRestore]。FULL でなくなった・電源ボタンや部品の抜き取りで印が下りた。#1222） */
    internal fun cancelRestore(be: CaseBlockEntity): Unit = residences.cancelRestore(be.residence)

    /** [be] が復元の順番待ちに積まれている */
    internal fun isRestoreQueued(be: CaseBlockEntity): Boolean = residences.isRestoreQueued(be.residence)

    /** 復元の順番待ちの台数 */
    internal val pendingRestores: Int get() = residences.pendingRestores

    /** FULL に戻ったチャンクの [be]（[MachineResidences.promote]） */
    internal fun restorePromotedCase(be: CaseBlockEntity): Unit = residences.promote(be.residence)

    /** [MachineResidences.markUnsavedLater] */
    internal fun markChangedLater(be: CaseBlockEntity): Unit = residences.markUnsavedLater(be.residence)

    /** [be] が [markChangedLater] で印を待っているか */
    internal fun isChangedLater(be: CaseBlockEntity): Boolean = residences.isMarkedLater(be.residence)

    /** [MachineResidences.flushMarks] */
    internal fun flushChangedLater(): Unit = residences.flushMarks()

    /** 読み込まれているケース（写し） */
    internal fun trackedCases(): List<CaseBlockEntity> = residences.tracked().mapNotNull { it.case }

    /** [MachineResidences.processCompletions] */
    internal fun processCompletions(): Unit = residences.processCompletions()

    /** [MachineResidences.drainSaves] */
    internal fun drainSaves(): Boolean = residences.drainSaves()

    /** [MachineResidences.anySettling] */
    internal fun anySettling(cases: List<CaseBlockEntity>): Boolean = residences.anySettling(cases.map { it.residence })

    /** [MachineResidences.startAutosaveCycle]（負荷試験用。本番では呼ばない） */
    internal fun startAutosaveCycle(only: Collection<CaseBlockEntity>): Unit = residences.startAutosaveCycle(only.mapTo(HashSet()) { it.residence })

    /** [MachineResidences.alignAutosaveCounter]（負荷試験用。本番では呼ばない） */
    internal fun alignAutosaveCounter(ticksUntilCycle: Long): Unit = residences.alignAutosaveCounter(ticksUntilCycle)

    /** 自動保存の周期が終わっている（負荷試験用） */
    internal val isAutosaveCycleDone: Boolean get() = residences.isAutosaveCycleDone

    /** [MachineResidences.autosaveCandidates] */
    internal fun autosaveCandidates(): List<CaseBlockEntity> = residences.autosaveCandidates().mapNotNull { it.case }

    /** [MachineResidences.autosaveTarget] を、ケースの自前の `AutosaveRotation` で回せるようにしたもの（GameTest 用。#1035） */
    internal val autosaveTarget: AutosaveTarget<CaseBlockEntity> = object : AutosaveTarget<CaseBlockEntity> {
        override fun quiesce(machine: CaseBlockEntity): QuiesceHandle? = residences.autosaveTarget.quiesce(machine.residence)

        override fun plannedWrites(machine: CaseBlockEntity): Int = residences.autosaveTarget.plannedWrites(machine.residence)

        override fun writeIfReady(machine: CaseBlockEntity, handle: QuiesceHandle): Int =
            residences.autosaveTarget.writeIfReady(machine.residence, handle)
    }

    /** [MachineResidences.writeIfReady]（GameTest が取り出しを差し替える。#1035） */
    internal fun writeIfReady(handle: QuiesceHandle, capture: AutosaveCapture.Capture): Int = residences.writeIfReady(handle, capture)

    /**
     * 取り出した後のそろえの前に、取り出した台のうち登録のある台にだけ呼ぶフック（GameTest 用。#698。[MachineResidences.afterCaptureForTest]）。
     * 本番では空。ケースごとに登録するので、並行する GameTest が互いのフックを上書きしない（#713）。登録した側が必ず外す
     */
    internal val afterCaptureForTest: MutableMap<CaseBlockEntity, (CaseBlockEntity) -> Unit> = ConcurrentHashMap()

    /** [targets] を停止の手順で保存する（[MachineResidences.saveForStop]。GameTest 用）。[keepQuiesced] が偽なら、終わったら続ける */
    internal fun saveForStop(targets: List<CaseBlockEntity>, keepQuiesced: Boolean): Int {
        val running = targets.filter { it.computer.machine != null && !it.computer.isRestoring }
        val saved = residences.saveForStop(targets.map { it.residence })
        if (!keepQuiesced) for (be in running) be.computer.endQuiesce()
        return saved
    }

    // ---- tick ----

    private fun onServerTick(event: ServerTickEvent.Pre) {
        // ゲーム内時間をマシンの時計に写す（#439）。復元・マシンの tick より前に（この tick で戻すマシンが今の値を見る）
        WorldClocks.publishAll()
        applyConfigIfChanged()
        if (diskSpace.isLow != lowDiskAnnounced) {
            lowDiskAnnounced = !lowDiskAnnounced
            announceDiskSpace(event.server.playerList.players, lowDiskAnnounced)
        }
        residences.tick(manager)
    }

    /** ワールドのディスクの空きが足りなくなった（[low]）・戻ったことを、[players] のうちの OP に知らせる（#1285。変わったときに 1 回だけ呼ぶ） */
    internal fun announceDiskSpace(players: Collection<ServerPlayer>, low: Boolean) {
        val message = Component.translatable(if (low) LOW_DISK_KEY else DISK_RECOVERED_KEY)
        for (player in players) if (CaseAccess.isOp(player)) player.sendSystemMessage(message)
    }

    internal const val LOW_DISK_KEY: String = "message.kibicomputers.saves.low_disk"
    internal const val DISK_RECOVERED_KEY: String = "message.kibicomputers.saves.disk_recovered"

    // ---- 予約の記録（負荷試験用） ----

    /** 予約ごとの取り出しの時間と区間（[Stats.recordSaves] のときだけ。完了で [Stats.saves] に入れる） */
    private val submitOf = IdentityHashMap<PendingSave, SubmitInfo>()

    /**
     * 予約の記録（負荷試験用。[captureNanos] は取り出しの時間、[window] は予約した区間の番号。#614。
     * [submittedAtNanos] は予約したときの `System.nanoTime`、[submittedAtTick] はそのときのサーバーの tick。#852 の失敗の文言に出す）
     */
    private class SubmitInfo(val captureNanos: Long, val window: Long, val submittedAtNanos: Long, val submittedAtTick: Int)

    /** 今の区間に予約して、まだ完了を受け取っていない書き込み（負荷試験の失敗の文言用。#852） */
    internal class OutstandingSave(val identity: MachineIdentity, val pos: BlockPos?, val submittedAtNanos: Long, val submittedAtTick: Int)

    /**
     * 今の区間に予約して、まだ完了を受け取っていない書き込みのうち、古い順に [limit] 件（負荷試験が失敗したときだけ呼ぶ。#852）。
     * [Stats.recordSaves] の間だけ表に載るので、ふだんは空
     */
    internal fun outstandingWindowSaves(limit: Int): List<OutstandingSave> =
        submitOf.entries.asSequence()
            .filter { it.value.window == Stats.window }
            .sortedBy { it.value.submittedAtNanos }
            .take(limit)
            .map { (pending, info) -> OutstandingSave(pending.identity, pending.case?.blockPos, info.submittedAtNanos, info.submittedAtTick) }
            .toList()

    // ---- チャンクの印 ----

    /**
     * [be] のチャンクに未保存の印を付ける（続くチャンクの保存が NBT を書く。#653）。チャンクが FULL なら（`hasChunkAt`）`setChanged`。
     * FULL でなければ `setChanged` が届かない（`Level.blockEntityChanged` は `hasChunkAt` のときだけ印を付ける）ので、そのチャンクの
     * `ChunkHolder` の最新のチャンクに `setUnsaved(true)` を直接付け、holder の `wasAccessibleSinceLastSave` も立て直す
     * （[ChunkInternals.markDemotedChunkUnsaved]。ADR 0084 の規則 5、#761）。チャンクを読み込み直さない（チケットは足さない）。
     *
     * アンロード待ちのチャンク（`ChunkMap.processUnloads` が holder を外し、`visibleChunkMap` から消えたが、アンロードの仕事がまだ走っていない。
     * tick に時間が残らないと残る）は、`visibleChunkMap` では見つからないので、アンロード待ちの表（`pendingUnloads`）の holder から引いて
     * 同じく印を付ける（[ChunkInternals.findHolder]）。アンロードの仕事が走る前にチケットが戻ると、バニラはその holder を使い直し、アンロードの仕事は
     * 何もせず終わる（`ChunkEvent.Unload` も来ない）ので、「続くアンロードが書く」には頼れない（#761）。
     * どこにも holder が見つからないときだけ [unmarkedCases] に覚え、続くアンロード（[saveForUnload]）がそのチャンクに印を付ける。
     * チャンクの中のブロックエンティティが [be] でなければ（読み込み直した別のチャンク）付けない
     */
    internal fun markChunkUnsaved(be: CaseBlockEntity) {
        val level = be.level as? ServerLevel ?: return
        val pos = be.blockPos
        if (level.hasChunkAt(pos)) {
            be.setChanged()
            return
        }
        val chunk = ChunkInternals.findHolder(level, ChunkPos.asLong(pos))?.latestChunk as? LevelChunk
        when {
            chunk == null -> {
                unmarkedCases += be
                LOGGER.debug("No chunk holder holds the computer at {}; marking it unsaved on unload", pos)
            }
            chunk.blockEntities[pos] === be -> ChunkInternals.markDemotedChunkUnsaved(chunk)
            else -> LOGGER.debug("Another chunk holds the position of the computer at {}; not marking it unsaved", pos)
        }
    }

    /**
     * [markChunkUnsaved] が印を付けられなかった（チャンクの holder がどこにも見つからない）ケース。続くアンロード（[saveForUnload]）が
     * チャンクに `isUnsaved` を付けて外す（メインスレッドだけで触る。消えたケースは残さない）
     */
    internal val unmarkedCases: MutableSet<CaseBlockEntity> = Collections.newSetFromMap(WeakHashMap())

    // ---- チャンクのアンロード ----

    private fun onChunkUnload(event: ChunkEvent.Unload) {
        val chunk = event.chunk as? LevelChunk ?: return
        if (chunk.level !is ServerLevel || manager == null) return
        val cases = chunk.blockEntities.values.filterIsInstance<CaseBlockEntity>()
        if (cases.isEmpty()) return
        Stats.unloadEventsWithCases++
        saveForUnload(chunk, cases, adopt = true)
    }

    /**
     * [chunk] の [cases] を取り出して書き込みに回す。[adopt] ならアンロード（[MachineResidences.unload]。holder は外れていて、続く
     * `ChunkMap.save` がフラグを見ずに書くので、チャンクの印だけでよい）、偽なら FULL でなくなっただけ（[MachineResidences.demote]。
     * メモリに残るので、holder の保存のフラグも立て直す。#761）
     */
    internal fun saveForUnload(chunk: LevelChunk, cases: List<CaseBlockEntity>, adopt: Boolean) {
        val mark = UnsavedMark { if (adopt) chunk.isUnsaved = true else ChunkInternals.markDemotedChunkUnsaved(chunk) }
        // アンロード待ちで印を付けられなかったケース（markChunkUnsaved。#653）の分を、このチャンクに付ける
        if (unmarkedCases.isNotEmpty()) for (be in cases) if (unmarkedCases.remove(be)) mark.mark()
        val leaving = cases.map { it.residence }
        if (adopt) residences.unload(leaving, mark) else residences.demote(leaving, mark)
    }

    // ---- FULL でなくなったチャンク（#545） ----

    /**
     * チケットの段階が変わった。FULL（33 以下）から FULL でない段階に下がったチャンクを、[demoted] に積む。
     * チケットの更新の途中で呼ばれる（`ChunkMap.updateChunkScheduling`。チャンクの状態はまだ下がっていない）ので、ここでは何もしない。
     * 多くのチャンクで頻繁に来るので、段階をまたいだかだけを先に見る
     */
    private fun onChunkTicketLevelUpdated(event: ChunkTicketLevelUpdatedEvent) {
        val down = event.oldTicketLevel <= FULL_LEVEL && event.newTicketLevel > FULL_LEVEL
        val up = event.oldTicketLevel > FULL_LEVEL && event.newTicketLevel <= FULL_LEVEL
        if (!down && !up) return
        val holder = event.chunkHolder ?: return
        if (manager == null) return
        if (down) {
            promoted.remove(holder)
            demoted[holder] = event.level
        } else {
            promoted[holder] = event.level
        }
    }

    private fun onServerTickPost(event: ServerTickEvent.Post) {
        if (promoted.isNotEmpty() && manager != null) restorePromoted()
        if (demoted.isEmpty() || manager == null) return
        // 1 tick に最低1チャンク。そのあとは tick の時間が残っている間だけ（バニラのアンロードの列と同じ）
        var first = true
        while (demoted.isNotEmpty() && (first || event.hasTime())) {
            val it = demoted.entries.iterator()
            val entry = it.next()
            it.remove()
            if (saveForDemotion(entry.key)) first = false
        }
    }

    /**
     * FULL でなくなった [holder] のチャンクのケースを、アンロードと同じ手順（[saveForUnload]）で取り出して書き、マシンを外す。
     * FULL に戻っていた・チャンクがもうない・動いているケースがなければ何もしない
     *
     * GameTest が直に呼ぶため `internal`（#1189）
     *
     * @return 取り出す手順を回した（動いているケースがあった）
     */
    internal fun saveForDemotion(holder: ChunkHolder): Boolean {
        if (holder.fullStatus.isOrAfter(FullChunkStatus.FULL)) return false
        val chunk = holder.latestChunk as? LevelChunk ?: return false
        val live = chunk.blockEntities.values.filterIsInstance<CaseBlockEntity>().filter { !it.isRemoved }
        // 復元の順番待ちの台（マシンがまだない）は、取り出すものがないので、順番待ちから外して電源を切った見た目に戻すだけ（#545）。
        // 外さないと順番が来たときに、FULL でないチャンクにマシンを作ってしまう
        for (be in live) if (be.computer.machine == null && be.computer.isRestorePending) be.chunkDemoted(chunk)
        val cases = live.filter { it.computer.machine != null }
        if (cases.isEmpty()) return false
        Stats.demotedChunksWithCases++
        saveForUnload(chunk, cases, adopt = false)
        for (be in cases) {
            be.chunkDemoted(chunk)
            Stats.demotedMachines++
        }
        return true
    }

    /**
     * FULL に戻ったチャンク（#85）の、電源が入っていてマシンのないケースを、復元の順番待ちに入れる（読み込み直したのと同じ）。
     * まだ FULL でない・チャンクがもうないものは何もしない
     */
    private fun restorePromoted() {
        val list = promoted.keys.toList()
        promoted.clear()
        for (holder in list) {
            if (!holder.fullStatus.isOrAfter(FullChunkStatus.FULL)) continue
            val chunk = holder.latestChunk as? LevelChunk ?: continue
            for (be in chunk.blockEntities.values) if (be is CaseBlockEntity) restorePromotedCase(be)
        }
    }

    // ---- チャンクの保存（NBT が指す世代の印） ----

    private fun onChunkDataSave(event: ChunkDataEvent.Save) {
        val level = event.level as? ServerLevel ?: return
        markChunkGenerations(level.dimension().location().toString(), event.data)
    }

    /**
     * チャンクの NBT [data]（`ChunkSerializer.write` の結果）の `block_entities` のうち、マシンの ID のタグの世代を記録する
     * （ブロックエンティティの種類は見ない。#1287）。
     * タグの座標（`x`・`y`・`z`）と [dimension] を持ち主の照合に使う（ブロックエンティティのインスタンスは見ない。
     * タグに入った値だけがディスクに行く値）。持ち主でない位置のタグは debug でログに残して無視する
     *
     * @return 印を動かした（[ChunkMarkResult.ADVANCED]・[ChunkMarkResult.MOVED_BACK]・[ChunkMarkResult.UNCHANGED]）タグの数
     */
    internal fun markChunkGenerations(dimension: String, data: CompoundTag): Int {
        val store = WorldMachineSaves.current ?: return 0
        val list = data.getList("block_entities", Tag.TAG_COMPOUND.toInt())
        if (list.isEmpty()) return 0
        var marked = 0
        for (i in 0 until list.size) {
            val tag = list.getCompound(i)
            if (!tag.contains(CaseBlockEntity.MACHINE_ID_TAG, Tag.TAG_STRING.toInt())) continue
            if (!tag.contains(CaseBlockEntity.SAVE_GENERATION_TAG, Tag.TAG_LONG.toInt())) continue
            if (!tag.contains("x", Tag.TAG_INT.toInt()) || !tag.contains("y", Tag.TAG_INT.toInt()) || !tag.contains("z", Tag.TAG_INT.toInt())) continue
            val id: UUID = CanonicalUuid.parse(tag.getString(CaseBlockEntity.MACHINE_ID_TAG)) ?: continue
            val generation = tag.getLong(CaseBlockEntity.SAVE_GENERATION_TAG)
            if (!MachineIdentityLimits.isValidCounter(generation)) continue
            if (tag.contains(CaseBlockEntity.OWNER_EPOCH_TAG, Tag.TAG_LONG.toInt()) &&
                !MachineIdentityLimits.isValidCounter(tag.getLong(CaseBlockEntity.OWNER_EPOCH_TAG))
            ) {
                continue
            }
            val at = MachineOwner(dimension, tag.getInt("x"), tag.getInt("y"), tag.getInt("z"))
            when (val result = store.markChunkGeneration(id, generation, at)) {
                ChunkMarkResult.NOT_OWNER, ChunkMarkResult.UNKNOWN_ID ->
                    LOGGER.debug("Ignoring the generation {} of machine {} at {} in a chunk save ({})", generation, id, at, result)
                else -> marked++
            }
        }
        return marked
    }

    // ---- サーバーの停止 ----

    private fun onServerStopping(event: ServerStoppingEvent) {
        // saveAllChunks より前（ServerStoppingEvent の中）に終える
        residences.stop { ChunkUnloadDrain.drainAll(event.server) }
    }

    private fun onServerStopped(event: ServerStoppedEvent) {
        // 時計の表だけを空にする（マシンの環境が持つ時計は、最後に写した値のまま残る。#439）
        WorldClocks.clear()
        val m = manager ?: return
        manager = null
        schedulerConfig = null
        residences.clear()
        demoted.clear()
        promoted.clear()
        unmarkedCases.clear()
        afterCaptureForTest.clear()
        stop(m)
    }

    private fun stop(m: MachineManager<MachineKey>) {
        val count = m.size
        try {
            if (!m.shutdown(SHUTDOWN_TIMEOUT_MILLIS)) {
                LOGGER.warn("Computer threads did not finish within {} ms", SHUTDOWN_TIMEOUT_MILLIS)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            LOGGER.error("Failed to stop computers", e)
        }
        LOGGER.info("Stopped {} computers", count)
    }

    /** FULL のチャンクのチケットの段階の上限（`ChunkLevel.byStatus(FullChunkStatus.FULL)`） */
    private const val FULL_LEVEL = 33
}

/** 今の宿主のケース。ケースでなければ `null` */
internal val MachineResidence.case: CaseBlockEntity? get() = (host as? CaseBlockEntity.Host)?.case

private val PendingSave.case: CaseBlockEntity? get() = (tag as? MachineResidence)?.case
