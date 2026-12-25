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
import net.minecraft.world.level.block.entity.BlockEntityType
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
import pro.ikili.kibicomputers.core.persist.AutosaveRotation
import pro.ikili.kibicomputers.core.persist.AutosaveTarget
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.CaptureSubmitResult
import pro.ikili.kibicomputers.core.persist.ColdBootCause
import pro.ikili.kibicomputers.core.persist.ColdBootLog
import pro.ikili.kibicomputers.core.persist.ChunkMarkResult
import pro.ikili.kibicomputers.core.persist.DiskSpaceGuard
import pro.ikili.kibicomputers.core.persist.FileModuleStore
import pro.ikili.kibicomputers.core.persist.MachineIdentity
import pro.ikili.kibicomputers.core.persist.MachineIdentityLimits
import pro.ikili.kibicomputers.core.persist.MachineOwner
import pro.ikili.kibicomputers.core.persist.MachineSaveConfig
import pro.ikili.kibicomputers.core.persist.ModuleStore
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.PendingSave
import pro.ikili.kibicomputers.core.persist.QuiesceHandle
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.map
import pro.ikili.kibicomputers.core.persist.RestoreQueue
import pro.ikili.kibicomputers.core.persist.WriteResult
import pro.ikili.kibicomputers.core.util.CanonicalUuid
import pro.ikili.kibicomputers.neoforge.computer.CaseAccess
import pro.ikili.kibicomputers.neoforge.computer.CaseBlockEntity
import pro.ikili.kibicomputers.neoforge.config.KiBiConfigs
import pro.ikili.kibicomputers.neoforge.registry.KiBiBlocks
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/** サーバーの中のマシンのキー: ディメンションとブロックの座標。 */
data class MachineKey(val dimension: ResourceKey<Level>, val pos: BlockPos) {
    companion object {
        /** [level] の [pos] のキー。[pos] は変わらない座標に写す。 */
        fun of(level: Level, pos: BlockPos): MachineKey = MachineKey(level.dimension(), pos.immutable())
    }
}

/**
 * サーバー側のマシン管理（#120）と待機点保存（#81、ADR 0081）の接続層。サーバーの起動・停止・tick・チャンクの出来事を、`core` につなぐ。
 *
 * - サーバーの起動（[ServerAboutToStartEvent]。ワールドとチャンクを読み込む前）に [MachineManager] を作る
 * - 毎 tick の始め（[ServerTickEvent.Pre]）に [MachineManager.tick] を呼び、自動保存（[AutosaveRotation]）を1 tick 分すすめる
 * - 毎 tick の始めに、書き込みのスレッドで終わった書き込みを受け取り（[processCompletions]）、ケースの NBT の世代を進める（#84）。
 *   印はチャンクが FULL なら `setChanged`、FULL でなければ `ChunkHolder` の最新のチャンクに直接 `setUnsaved(true)`（[markChunkUnsaved]。#653）
 * - チャンクのアンロード（[ChunkEvent.Unload]）: そのチャンクのケースを止め、待ち（tick ごとの予算）、取り出して書き込みに回し、
 *   予約した世代を NBT に載せてチャンクに `setUnsaved(true)` を付ける（続く `ChunkMap.save` が書く。書き終わりは待たない。#84 の規則 4）
 * - チャンクが FULL でなくなった（[ChunkTicketLevelUpdatedEvent] でチケットの段階が 33 を超えた。#545）: アンロードと同じく
 *   止め、待ち、取り出して書き込みに回してから、マシンを外す（[CaseBlockEntity.chunkDemoted]）。書き終わったら、そのチャンクに
 *   `setUnsaved(true)` を付け、holder の `wasAccessibleSinceLastSave` も立て直す（#84 の規則 5。[markDemotedChunkUnsaved]。#761）。
 *   スポーンのチャンク・強制読み込み・チャンクローダーのまわりのチャンクは、FULL でなくなってもアンロードされずメモリに残るため。
 *   イベントの中では印を付けるだけで、tick の終わり（[ServerTickEvent.Post]）に、tick の時間が残っている間だけ流す（1 tick に最低1チャンク）。
 *   流す前に FULL に戻ったチャンクは何もしない。FULL に戻ったチャンクのケースは、アンロードの後に読み込み直したのと同じく電源が切れている
 * - チャンクの保存（[ChunkDataEvent.Save]）: NBT に入ったケースの世代を、持ち主の位置のタグだけで `markChunkGeneration` に渡す
 * - サーバーの停止（[ServerStoppingEvent]。`saveAllChunks` の前）: まず、`claim` で予約した印（[markChangedLater]）を流す
 *   （[flushChangedLater]。読み込んだ直後の tick に止まると、tick の始めに流れないため。#762）。全台を止め、待ち、取り出して書き込みに回し、書き込みのスレッドが
 *   空になるのを待って（[drainSaves]）、書けた台のチャンクに印を付ける（#84 の規則 3。FULL でないチャンクにも付く。#653）。
 *   止めた台は [ServerStoppedEvent] で捨てるまで止めたまま。そのあと、チャンクのアンロードの列を流しきる（[ChunkUnloadDrain]。#540）
 * - サーバーが止まった後（[ServerStoppedEvent]）に全マシンを止め、スレッドが終わるのを待つ（上限 [SHUTDOWN_TIMEOUT_MILLIS]）
 *
 * 世代のファイルの符号化と書き込みは、書き込みのスレッドで行う（#84、ADR 0084）。メインスレッドは取り出しと予約だけをする。
 * 書き込み待ちの写しの合計が上限（[MachineSaveConfig.writerMaxPendingBytes]）以上なら、自動保存は次の tick に回し、
 * アンロード・停止は台ごとに待つ（期限はチャンク・停止全体で共有）。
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
    internal val rotationConfig: MachineSaveConfig get() = rotation.config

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
        // 周期の途中でも列（まだ書いていない台・次の周期の先頭に回す台）と数え口は残し、次の tick から新しい予算で回す
        rotation.reconfigure(value)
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
    @Volatile
    internal var autosaveEnabled: Boolean = true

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

    /** サーバーで読み込まれているケース（読み込んだ順）。メインスレッドだけで使う */
    private val tracked = LinkedHashSet<CaseBlockEntity>()

    /**
     * 次の tick の始めに未保存の印を付けるケース（`onLoad` の中ではチャンクに触らないため）。tick の始めとサーバーの停止の始めに
     * [flushChangedLater] が流す。アンロード（[saveForUnload]）はそのチャンクに印を付けて外す
     */
    private val changedLater = LinkedHashSet<CaseBlockEntity>()

    private var rotation = AutosaveRotation<CaseBlockEntity>(saveConfig)

    /** FULL でなくなって、まだ流していないチャンク（積んだ順）。メインスレッドだけで使う（#545） */
    private val demoted = LinkedHashMap<ChunkHolder, ServerLevel>()

    /** FULL に戻ったチャンク（#85。次の tick の終わりに、電源が入っていたケースを復元の順番待ちに入れる）。メインスレッドだけで使う */
    private val promoted = LinkedHashMap<ChunkHolder, ServerLevel>()

    /** 復元の順番待ち（#85）。メインスレッドだけで使う */
    // ログに出す台の書き方: ディメンション・位置・ID（ブロックエンティティの toString は位置を含まない。#785）
    private val restoreQueue = RestoreQueue<CaseBlockEntity>(CaseBlockEntity::noticeWaitingForSave) { be ->
        "${be.owner ?: "位置不明"} id=${be.currentIdentity?.id ?: "なし"}"
    }

    /** 自動保存の周期を数える tick */
    private var autosaveTicks = 0L

    /** 冷えた起動のログの出し方（MOD のバージョン違いの要約は、サーバーの起動ごとに1回。#88） */
    private var coldBootLog = ColdBootLog()

    /** この tick のアンロードで待機点を待った時間の合計（ナノ秒） */
    private var unloadWaitedNanos = 0L

    /** 数え口（負荷試験・GameTest 用）。メインスレッドだけで読み書きする */
    internal object Stats {
        /** 受けた [ChunkEvent.Unload] のうち、ケースのあったもの */
        var unloadEventsWithCases: Long = 0

        /** 復元（#85）を始めた台のうち、保存した世代から戻そうとした数 */
        var restoresFromSave: Long = 0

        /** 復元を始めた台のうち、最初から冷えた起動にした数（ID がない・新しい ID） */
        var restoresColdStart: Long = 0

        /** 保存した世代から戻せた数 */
        var restored: Long = 0

        /**
         * 冷えた起動の知らせ（[RestoreOutcome.COLD_BOOT]）の数。戻せずに冷えた起動にした台と、最初から冷えた起動にした台
         * （[restoresColdStart]。ID がない・新しい ID。#1221）の両方を含む
         */
        var restoreFallbacks: Long = 0

        /** [restoreFallbacks] のうち、保存データを書いた MOD のバージョンが今のものと違ったもの（#88） */
        var restoreVersionMismatches: Long = 0

        /** FULL でなくなったチャンク（[ChunkTicketLevelUpdatedEvent]）のうち、動いているケースのあったもの（#545） */
        var demotedChunksWithCases: Long = 0

        /** FULL でなくなったチャンクで外したマシンの数（#545。取り出して書いた数は [unloadCaptures] に入る） */
        var demotedMachines: Long = 0

        /** アンロード・FULL でなくなったチャンクで取り出して書いた台の数 */
        var unloadCaptures: Long = 0

        /** アンロードで行った書き込み（fsync）の回数 */
        var unloadWrites: Long = 0

        /** 自動保存で書き込みに回した回数（tick ごとの最大） */
        var autosaveMaxTickWrites: Int = 0

        /** 自動保存で書いた台・飛ばした台の数（周期をまたいだ合計） */
        var autosaveWritten: Long = 0
        var autosaveSkipped: Long = 0

        /**
         * 周期の数え口（[autosaveTick] の `% autosavePeriodTicks`）で自動保存の一巡を始めた回数。[reset] では戻さない
         * （負荷試験が、一巡が始まった tick を前の呼び出しとの差で知るため。#834）
         */
        var autosaveCycleStarts: Long = 0

        /** 終わった自動保存の周期の、一巡にかかった tick 数（古い順） */
        val autosaveCycleTicks: MutableList<Int> = ArrayList()

        /** 自動保存で、取り出して書き込みに回すのにかかった時間の合計（ナノ秒。メインスレッド。#84 から書き込みは含まない） */
        var autosaveWriteNanos: Long = 0

        /** 自動保存で、取り出せると見た後の取り出しの時に TRANSIENT で、次の tick に取り直した回数（#1035） */
        var autosaveTransientRetries: Long = 0

        /**
         * 保存（自動保存・アンロード・停止。`CaseBlockEntity.captureAndSubmit`）で、取り出し（`captureCopy`。カーネルロックの中。
         * メインスレッド）にかかった時間の合計（ナノ秒。#553）
         */
        var captureNanos: Long = 0

        /**
         * 保存で、符号化（写しを保存データのバイト列にする。区画の圧縮を含む）にかかった時間の合計（ナノ秒。#553）。
         * 書き込みのスレッドで測り、完了を受け取ったときに足す（#84）
         */
        var encodeNanos: Long = 0

        /**
         * 保存で、ファイルの書き込み（tmp → fsync → rename。世代ファイルと、振った `owner.bin`）にかかった時間の合計（ナノ秒。#553）。
         * 書き込みのスレッドで測り、完了を受け取ったときに足す（#84）
         */
        var fileWriteNanos: Long = 0

        /** 書けなかった書き込みの数（#84） */
        var saveFailures: Long = 0

        /** 書き込み待ちの仕事の数・写しの見積もりの合計の最大（予約の直後に見る。#84） */
        var maxPendingCount: Int = 0
        var maxPendingBytes: Long = 0

        /** アンロード・停止で、取り出しの前に書き込み待ちの上限を確かめた台の数（#84） */
        var capacityChecks: Long = 0

        /** そのうち、上限で待った台の数と、待った時間の合計（ナノ秒）、期限を過ぎた回数（#84） */
        var capacityWaits: Long = 0
        var capacityWaitNanos: Long = 0
        var capacityTimeouts: Long = 0

        /** 自動保存で、書き込み待ちの上限のために次の tick に回した回数（#84） */
        var autosaveNoCapacity: Long = 0

        /** 消えたケース（アンロード済み・壊した）への完了の数（#84。数えるだけ） */
        var completionsForGone: Long = 0

        /*
         * tick の始め（ServerTickEvent.Pre）の区間ごとの時間の累計（ナノ秒）と、受け取った完了の数の累計（#600）。
         * 負荷試験が長い tick の内訳を出すのに、tick ごとの増分を取る。[reset] では戻さない（増分だけを使う）
         */

        /** 書き込みの完了の受け取り（[processCompletions]。毎 tick の始めの分だけ） */
        var completionTickNanos: Long = 0

        /** マシンの管理の tick（`manager.tick()`） */
        var managerTickNanos: Long = 0

        /** 自動保存の tick（取り出しと予約を含む） */
        var autosaveTickNanos: Long = 0

        /** [processCompletions] で受け取った完了の数（どこから呼んだかによらない） */
        var completionsReceived: Long = 0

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

        /** 世代のファイルを1つ書けた（完了を受け取ったとき。[captureNanos] は予約の前の取り出しの時間） */
        fun recordSave(pos: BlockPos, captureNanos: Long, result: WriteResult) {
            encodeNanos += result.encodeNanos
            fileWriteNanos += result.fileWriteNanos
            if (result.delta) deltaSaves++ else fullSaves++
            if (recordSaves) {
                saves += SaveSample(
                    pos, captureNanos, result.encodeNanos, result.fileWriteNanos, result.fileBytes, result.tmpfsBytes, result.delta,
                )
            }
        }

        /** 書いた全体の世代・差分の世代の数（#83） */
        var fullSaves: Long = 0
        var deltaSaves: Long = 0

        /** 差分の基準が使えず、全体を取り直して書いた回数（#83） */
        var deltaRetries: Long = 0

        fun reset() {
            restoresFromSave = 0
            restoresColdStart = 0
            restored = 0
            restoreFallbacks = 0
            restoreVersionMismatches = 0
            unloadEventsWithCases = 0
            demotedChunksWithCases = 0
            demotedMachines = 0
            unloadCaptures = 0
            unloadWrites = 0
            autosaveMaxTickWrites = 0
            autosaveWritten = 0
            autosaveSkipped = 0
            autosaveCycleTicks.clear()
            autosaveWriteNanos = 0
            autosaveTransientRetries = 0
            captureNanos = 0
            encodeNanos = 0
            fileWriteNanos = 0
            fullSaves = 0
            deltaSaves = 0
            deltaRetries = 0
            saveFailures = 0
            maxPendingCount = 0
            maxPendingBytes = 0
            capacityChecks = 0
            capacityWaits = 0
            capacityWaitNanos = 0
            capacityTimeouts = 0
            autosaveNoCapacity = 0
            completionsForGone = 0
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
        tracked.clear()
        changedLater.clear()
        rotation.clear()
        demoted.clear()
        promoted.clear()
        unmarkedCases.clear()
        restoreQueue.clear()
        submitOf.clear()
        coldBootLog = ColdBootLog()
        autosaveTicks = 0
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

    // ---- ケースの出入り ----

    /** サーバーで読み込まれたケース（`onLoad`） */
    internal fun track(be: CaseBlockEntity) {
        tracked += be
    }

    /** 電源が入っていたケースを、復元の順番待ちに入れる（#85。[CaseBlockEntity.onLoad] から） */
    internal fun offerRestore(be: CaseBlockEntity) {
        restoreQueue.offer(be, be.currentIdentity?.id, System.nanoTime())
    }

    /** 復元の順番待ちから外す（アンロード・`setRemoved`・FULL でなくなった・claim の待ち・電源ボタンや部品の抜き取りで印が下りた。#1222） */
    internal fun cancelRestore(be: CaseBlockEntity) {
        restoreQueue.remove(be)
    }

    /** [be] が復元の順番待ちに積まれている（テスト用） */
    internal fun isRestoreQueued(be: CaseBlockEntity): Boolean = be in restoreQueue

    /** 復元の順番待ちの台数（テスト用） */
    internal val pendingRestores: Int get() = restoreQueue.size

    /** 復元を始めた（[CaseBlockEntity.startRestore]）。数え口に入れる */
    internal fun recordRestoreStart(fromSave: Boolean) {
        if (fromSave) Stats.restoresFromSave++ else Stats.restoresColdStart++
    }

    /** 復元が終わった（メインスレッド）。数え口に入れ（[countRestoreFinished]）、冷えた起動にしたら理由をログに残す */
    internal fun recordRestoreFinished(pos: BlockPos, outcome: RestoreOutcome, cause: ColdBootCause?) {
        countRestoreFinished(outcome, cause)
        when (outcome) {
            RestoreOutcome.RESTORED -> {}
            RestoreOutcome.COLD_BOOT -> {
                when (coldBootLog.classify(cause)) {
                    ColdBootLog.Kind.EACH -> LOGGER.info("Could not restore the computer at {} ({}); cold-booting", pos, cause)
                    ColdBootLog.Kind.SUMMARY -> {
                        if (cause == ColdBootCause.OVER_LIMIT) {
                            // コンフィグ・部品で上限（プロセスの数・RAM）を下げた後（#719）
                            LOGGER.info(
                                "Some computer saves do not fit the current limits (processes or RAM were lowered); those computers will cold-boot instead of being restored",
                            )
                        } else {
                            LOGGER.info(
                                "Computer saves were written by a different version of {}; running computers will cold-boot instead of being restored",
                                KiBiComputers.MOD_ID,
                            )
                        }
                        LOGGER.debug("Cold-booting the computer at {} ({})", pos, cause)
                    }
                    ColdBootLog.Kind.QUIET -> LOGGER.debug("Cold-booting the computer at {} ({})", pos, cause)
                }
            }
            RestoreOutcome.CANCELLED -> {}
        }
    }

    /**
     * 復元の終わりを数え口にだけ入れる（ログは出さず、[coldBootLog] の「起動ごとに1回の要約」も使わない）。
     * [recordRestoreFinished] から呼ぶほか、GameTest が数え方だけを確かめるのに使う（#708）
     */
    internal fun countRestoreFinished(outcome: RestoreOutcome, cause: ColdBootCause?) {
        when (outcome) {
            RestoreOutcome.RESTORED -> Stats.restored++
            RestoreOutcome.COLD_BOOT -> {
                Stats.restoreFallbacks++
                if (cause == ColdBootCause.MOD_VERSION) Stats.restoreVersionMismatches++
            }
            RestoreOutcome.CANCELLED -> {}
        }
    }

    /** アンロード・`setRemoved` されたケース。自動保存の列からも外す（止めていれば、ここで続ける） */
    internal fun untrack(be: CaseBlockEntity) {
        tracked -= be
        changedLater -= be
        rotation.remove(be)?.close()
    }

    /** 次の tick の始め（それより先にサーバーが止まれば、停止の始め）に [be] のチャンクに未保存の印を付ける（[flushChangedLater]） */
    internal fun markChangedLater(be: CaseBlockEntity) {
        changedLater += be
    }

    /** [be] が [markChangedLater] で印を待っているか（GameTest 用） */
    internal fun isChangedLater(be: CaseBlockEntity): Boolean = be in changedLater

    /**
     * [markChangedLater] で予約した印を、今すぐ付ける（tick の始めとサーバーの停止の始め。#762）。印は [markChunkUnsaved] で付ける:
     * チャンクが FULL なら `setChanged`、FULL でなければ（`onLoad` の後、次の tick までに `pollTask` でチケットの段階が下がったときなど）
     * `setChanged` を呼ばずに（届かず、隣のブロックにも触らせたくない。#698）チャンクに直接 `setUnsaved(true)` を付ける（ADR 0084 の規則 5）。
     * 消えたケースは飛ばす。対象は予約したケースだけ（普段は空。全台はなめない）。メインスレッドで呼ぶ
     */
    internal fun flushChangedLater() {
        if (changedLater.isEmpty()) return
        val list = changedLater.toList()
        changedLater.clear()
        for (be in list) if (!be.isRemoved) markChunkUnsaved(be)
    }

    /** 読み込まれているケース（写し） */
    internal fun trackedCases(): List<CaseBlockEntity> = tracked.toList()

    // ---- tick と自動保存 ----

    /**
     * 自動保存の周期を、今すぐ1つ始める。周期に入れるのは、読み込まれているケースのうち [only] にあり、動いていて復元中でない台だけ
     * （負荷試験用。本番では呼ばない。周期の数え方は変えない）。
     *
     * 前の回の GameTest が残した強制読み込みなどで、試験と関係のない台が動いていても、その台は数えない（#749）。
     * 同じ台かどうかは参照で比べる。[only] にない台の前の周期からの持ち越し（`carry`）は捨てられる
     * （[AutosaveRotation.startCycle]）ので、本番の周期には使わない。
     */
    internal fun startAutosaveCycle(only: Collection<CaseBlockEntity>) {
        val onlySet: MutableSet<CaseBlockEntity> = Collections.newSetFromMap(IdentityHashMap())
        onlySet.addAll(only)
        rotation.startCycle(tracked.filter { it in onlySet && it.computer.machine != null && !it.computer.isRestoring })
    }

    /**
     * 自動保存の周期の数え口を、[ticksUntilCycle] tick 後の tick の始め（`ServerTickEvent.Pre`）に周期が来るように合わせる
     * （負荷試験の本番の形の段階用。#834。本番では呼ばない）。周期は本物の経路（[autosaveTick] の `% autosavePeriodTicks`）で始まる。
     * 1 は次の tick。[MachineSaveConfig.autosavePeriodTicks] より小さくする
     */
    internal fun alignAutosaveCounter(ticksUntilCycle: Long) {
        val period = saveConfig.autosavePeriodTicks
        require(ticksUntilCycle in 1 until period) { "ticksUntilCycle must be in 1 until $period: $ticksUntilCycle" }
        autosaveTicks = period - ticksUntilCycle
    }

    /** 自動保存の周期が終わっている（負荷試験用） */
    internal val isAutosaveCycleDone: Boolean
        get() = rotation.isCycleDone

    private fun onServerTick(event: ServerTickEvent.Pre) {
        // ゲーム内時間をマシンの時計に写す（#439）。復元・マシンの tick より前に（この tick で戻すマシンが今の値を見る）
        WorldClocks.publishAll()
        applyConfigIfChanged()
        if (diskSpace.isLow != lowDiskAnnounced) {
            lowDiskAnnounced = !lowDiskAnnounced
            announceDiskSpace(event.server.playerList.players, lowDiskAnnounced)
        }
        val t0 = System.nanoTime()
        processCompletions()
        // 読みを待っていた claim を確定する（#869）。完了の後（規則 7b で外した ID を先に反映する）、復元の順番待ちと印の前
        // （確定で offer した台・予約した印を、この tick のうちに流す）
        processDeferredClaims()
        val t1 = System.nanoTime()
        manager?.tick()
        val t2 = System.nanoTime()
        Stats.completionTickNanos += t1 - t0
        Stats.managerTickNanos += t2 - t1
        // 復元を始める（#85。tick ごとの台数の上限つき。書き込みの終わっていない台は後回し）
        if (manager != null) {
            restoreQueue.tick(System.nanoTime(), WorldMachineSaves.current, saveConfig) { be ->
                if (!be.isRemoved) be.startRestore()
            }
        }
        unloadWaitedNanos = 0
        flushChangedLater()
        val t3 = System.nanoTime()
        if (manager != null && autosaveEnabled) autosaveTick()
        Stats.autosaveTickNanos += System.nanoTime() - t3
    }

    /** ワールドのディスクの空きが足りなくなった（[low]）・戻ったことを、[players] のうちの OP に知らせる（#1285。変わったときに 1 回だけ呼ぶ） */
    internal fun announceDiskSpace(players: Collection<ServerPlayer>, low: Boolean) {
        val message = Component.translatable(if (low) LOW_DISK_KEY else DISK_RECOVERED_KEY)
        for (player in players) if (CaseAccess.isOp(player)) player.sendSystemMessage(message)
    }

    internal const val LOW_DISK_KEY: String = "message.kibicomputers.saves.low_disk"
    internal const val DISK_RECOVERED_KEY: String = "message.kibicomputers.saves.disk_recovered"

    private fun autosaveTick() {
        autosaveTicks++
        if (autosaveTicks % saveConfig.autosavePeriodTicks == 0L) {
            if (!rotation.isCycleDone) LOGGER.warn("Autosave of computers did not finish within {} ticks", saveConfig.autosavePeriodTicks)
            rotation.startCycle(autosaveCandidates())
            Stats.autosaveCycleStarts++
        }
        if (rotation.isCycleDone) return
        rotation.tick(autosaveTarget)
        Stats.autosaveMaxTickWrites = maxOf(Stats.autosaveMaxTickWrites, rotation.lastTickWrites)
        if (rotation.isCycleDone) {
            Stats.autosaveWritten += rotation.writtenInCycle
            Stats.autosaveSkipped += rotation.skippedInCycle
            Stats.autosaveCycleTicks += rotation.cycleTicks
        }
    }

    /**
     * 自動保存の周期に入れる台: マシンがあり、復元の途中でない台だけ（マシンのない台は写すものがなく、復元の途中の台は戻し終わるまで
     * 保存しない）。GameTest が周期の入れ方を確かめるため `internal`（#1189）
     */
    internal fun autosaveCandidates(): List<CaseBlockEntity> = tracked.filter { it.computer.machine != null && !it.computer.isRestoring }

    /** 自動保存で台を止めて書く相手（#81）。GameTest が包んで使えるよう `internal`（#1035） */
    internal val autosaveTarget: AutosaveTarget<CaseBlockEntity> = object : AutosaveTarget<CaseBlockEntity> {
        override fun quiesce(machine: CaseBlockEntity): QuiesceHandle? = if (machine.isRemoved) null else machine.computer.machine?.quiesce()

        override fun plannedWrites(machine: CaseBlockEntity): Int = machine.plannedWrites

        override fun writeIfReady(machine: CaseBlockEntity, handle: QuiesceHandle): Int =
            writeIfReady(machine, handle) { machine.captureAndSubmitAttempt(CapturePolicy.SKIP_IF_TRANSIENT).map { it.writes } }
    }

    /**
     * [AutosaveTarget.writeIfReady] の中身。[capture] は1回の取り出し（写して書き込みに回したらその回数、写さなかったら断った理由。#1098）。
     * 本番は `captureAndSubmitAttempt(SKIP_IF_TRANSIENT)`。GameTest が取り出しを差し替えて、取り出せると見た後の一瞬の TRANSIENT（#1020）に
     * 当たった形を作るために分けている（#1035）
     */
    internal fun writeIfReady(machine: CaseBlockEntity, handle: QuiesceHandle, capture: AutosaveCapture.Capture): Int {
        if (!handle.readiness.isCapturable) return AutosaveTarget.NOT_READY
        // 書き込み待ちの上限（#84）: 台ごとに、取り出しの直前に見る。余地がなければ、この台と後ろの台は次の tick
        val store = WorldMachineSaves.current
        if (store != null && !store.hasCapacity) {
            Stats.autosaveNoCapacity++
            return AutosaveTarget.NO_CAPACITY
        }
        val start = System.nanoTime()
        return try {
            // NBT の世代は、書き終わった完了を受け取ったときに進めて setChanged する（規則 2）。
            // 取り出しの時に TRANSIENT だった（取り出せると見た後の一瞬。#1020）なら NOT_READY で次の tick に取り直す（#1035）。
            // 断った理由は取り出しの結果で分け、handle は読み直さない（#1098）
            val writes = AutosaveCapture.writeOrNotReady(capture)
            if (writes == AutosaveTarget.NOT_READY) Stats.autosaveTransientRetries++
            writes
        } finally {
            Stats.autosaveWriteNanos += System.nanoTime() - start
        }
    }

    // ---- 書き込みの完了（#84） ----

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
            .map { (pending, info) ->
                OutstandingSave(pending.identity, (pending.tag as? CaseBlockEntity)?.blockPos, info.submittedAtNanos, info.submittedAtTick)
            }
            .toList()

    /** ケースが書き込みを予約した（[CaseBlockEntity.captureAndSubmit] から）。数え口に入れる */
    internal fun recordSubmit(submitted: CaptureSubmitResult) {
        Stats.captureNanos += submitted.captureNanos
        if (submitted.retried) Stats.deltaRetries++
        if (Stats.recordSaves) {
            submitOf[submitted.pending] = SubmitInfo(
                submitted.captureNanos, Stats.window, System.nanoTime(), (submitted.pending.tag as? CaseBlockEntity)?.level?.server?.tickCount ?: -1,
            )
            Stats.windowSubmits++
        }
        val store = WorldMachineSaves.current ?: return
        Stats.maxPendingCount = maxOf(Stats.maxPendingCount, store.pendingCount)
        Stats.maxPendingBytes = maxOf(Stats.maxPendingBytes, store.pendingBytes)
    }

    /**
     * 書き込みのスレッドで終わった書き込みを受け取り、ケースに返す（メインスレッド。毎 tick の始めと [drainSaves]）。
     * ケースが世代を採ったら（[CaseBlockEntity.onSaveCompleted]）`setChanged` し、FULL でなくなったチャンクなら `setUnsaved(true)` を付ける。
     * 消えたケースへの完了は数えるだけ。[Stats.recordSaves] の間は、今の区間に予約した完了だけを数え口に入れる（#614。
     * ケースへは、区間によらずすべての完了を返す）
     */
    internal fun processCompletions() {
        val store = WorldMachineSaves.current ?: return
        for (completion in store.pollCompleted()) {
            Stats.completionsReceived++
            val be = completion.pending.tag as? CaseBlockEntity
            val info = submitOf.remove(completion.pending)
            val result = completion.result
            if (Stats.recordSaves && (info == null || info.window != Stats.window)) {
                Stats.staleCompletions++
            } else {
                if (Stats.recordSaves) Stats.windowCompletions++
                if (result != null) Stats.recordSave(be?.blockPos ?: BlockPos.ZERO, info?.captureNanos ?: 0L, result) else Stats.saveFailures++
            }
            if (be == null) continue
            val adopted = be.onSaveCompleted(completion)
            if (be.isRemoved) {
                Stats.completionsForGone++
                continue
            }
            if (adopted) {
                markChunkUnsaved(be)
                // FULL でなくなったときのチャンク（#545。規則 5）。markChunkUnsaved が FULL でないチャンクにも付けるが、ここは前からの印として残す
                be.demotedChunk?.let(::markDemotedChunkUnsaved)
            }
        }
    }

    /**
     * 読みを待っていた claim のうち、確定したものをケースに返す（#869。メインスレッドで、毎 tick の始めの [processCompletions] の後）。
     * 待ちがなければ置き場が O(1) で返す
     */
    internal fun processDeferredClaims() {
        val store = WorldMachineSaves.current ?: return
        for (deferred in store.pollDeferredClaims()) {
            val be = deferred.key as? CaseBlockEntity ?: continue
            be.onDeferredClaim(deferred.claim)
        }
    }

    /**
     * [be] のチャンクに未保存の印を付ける（続くチャンクの保存が NBT を書く。#653）。チャンクが FULL なら（`hasChunkAt`）`setChanged`。
     * FULL でなければ `setChanged` が届かない（`Level.blockEntityChanged` は `hasChunkAt` のときだけ印を付ける）ので、そのチャンクの
     * `ChunkHolder` の最新のチャンクに `setUnsaved(true)` を直接付け、holder の `wasAccessibleSinceLastSave` も立て直す
     * （[markDemotedChunkUnsaved]。ADR 0084 の規則 5、#761）。チャンクを読み込み直さない（チケットは足さない）。
     *
     * アンロード待ちのチャンク（`ChunkMap.processUnloads` が holder を外し、`visibleChunkMap` から消えたが、アンロードの仕事がまだ走っていない。
     * tick に時間が残らないと残る）は、`visibleChunkMap` では見つからないので、アンロード待ちの表（`pendingUnloads`）の holder から引いて
     * 同じく印を付ける（[findHolder]）。アンロードの仕事が走る前にチケットが戻ると、バニラはその holder を使い直し、アンロードの仕事は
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
        val chunk = findHolder(level, ChunkPos.asLong(pos))?.latestChunk as? LevelChunk
        when {
            chunk == null -> {
                unmarkedCases += be
                LOGGER.debug("No chunk holder holds the computer at {}; marking it unsaved on unload", pos)
            }
            chunk.blockEntities[pos] === be -> markDemotedChunkUnsaved(chunk)
            else -> LOGGER.debug("Another chunk holds the position of the computer at {}; not marking it unsaved", pos)
        }
    }

    /**
     * FULL でないままメモリに残る [chunk] に未保存の印を付ける（#761。ADR 0084 の規則 5）。`isUnsaved` を付け、そのチャンクを最新に持つ
     * `ChunkHolder` が見えれば、その `wasAccessibleSinceLastSave` も立て直す。
     * バニラの tick の保存（`ChunkMap.saveChunkIfNeeded`）と `saveAllChunks` は、このフラグが立った holder しか書かず、FULL でない holder の
     * フラグは一度保存を試すと偽になって、FULL に戻るまで立たない。立て直さないと、印がアンロードか停止までディスクに行かない。
     * 立て直した後は、FULL のチャンクの `setChanged` と同じく、tick の急ぎの保存（時間が残る tick に最大 20 チャンク）か自動保存が書く
     * （書いた後、フラグはまた偽になる）。
     *
     * アンロード待ちで `visibleChunkMap` から見えない holder（[findHolder]）のフラグも立てる。アンロードの仕事が走れば、
     * `ChunkMap.save` はフラグを見ずに印だけで書くので、立てても害はない。走る前にチケットが戻ると、バニラはその holder を
     * 使い直す（アンロードの仕事は何もせず終わる）。FULL でない段階で戻ったときは、フラグを立てておかないと、印が次の本物の
     * アンロードか停止までディスクに行かない（#761）。
     * holder の最新のチャンクが [chunk] でなければ（読み込み直した別のチャンク）フラグには触らない。どこにも holder が
     * なければ印だけ付ける。1 回につきハッシュを高々 3 回引くだけ（全 holder はなめない）。メインスレッドで呼ぶ
     */
    internal fun markDemotedChunkUnsaved(chunk: LevelChunk) {
        chunk.isUnsaved = true
        val level = chunk.level as? ServerLevel ?: return
        val holder = findHolder(level, chunk.pos.toLong()) ?: return
        // フィールドへの代入（AT で public にした）。同じ名前の public メソッド wasAccessibleSinceLastSave() は読み取り
        if (holder.latestChunk === chunk) holder.wasAccessibleSinceLastSave = true
    }

    /**
     * チャンク [pos] の `ChunkHolder`。`visibleChunkMap`（見える holder）→ `updatingChunkMap`（チケットが戻って、まだ見える表に移っていない）→
     * `pendingUnloads`（アンロード待ち。アンロードの仕事がまだ走っていない）の順に引く（どれも AT で読めるようにした。#761）。
     * メインスレッドで呼ぶ
     */
    internal fun findHolder(level: ServerLevel, pos: Long): ChunkHolder? {
        val map = level.chunkSource.chunkMap
        return map.getVisibleChunkIfPresent(pos) ?: map.getUpdatingChunkIfPresent(pos) ?: map.pendingUnloads.get(pos)
    }

    /**
     * [markChunkUnsaved] が印を付けられなかった（チャンクの holder がどこにも見つからない）ケース。続くアンロード（[saveForUnload]）が
     * チャンクに `isUnsaved` を付けて外す（メインスレッドだけで触る。消えたケースは残さない）
     */
    internal val unmarkedCases: MutableSet<CaseBlockEntity> = Collections.newSetFromMap(WeakHashMap())

    /**
     * 書き込みのスレッドが空になるまで待ち（上限 [MachineSaveConfig.writerFlushMillis]）、終わった書き込みを受け取る（停止の手順と GameTest）
     *
     * @return 上限までに空になった
     */
    internal fun drainSaves(): Boolean {
        val store = WorldMachineSaves.current ?: return true
        val flushed = try {
            store.flush(saveConfig.writerFlushMillis)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!flushed) LOGGER.warn("Computer saves did not finish within {} ms", saveConfig.writerFlushMillis)
        processCompletions()
        return flushed
    }

    /**
     * アンロード・停止で、取り出しの前に書き込み待ちの上限を確かめ、余地がなければ [deadline]（`System.nanoTime` の値。チャンク・停止全体で共有）
     * まで待つ（#84）。期限を過ぎたら warn して `false`（呼び出し側は残りの台を待たずに回す）
     */
    private fun awaitCapacity(store: MachineSaveStore, deadline: Long): Boolean {
        Stats.capacityChecks++
        if (store.hasCapacity) return true
        Stats.capacityWaits++
        val start = System.nanoTime()
        val ok = try {
            store.awaitCapacity(TimeUnit.NANOSECONDS.toMillis((deadline - start).coerceAtLeast(0)))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        Stats.capacityWaitNanos += System.nanoTime() - start
        if (!ok) {
            Stats.capacityTimeouts++
            LOGGER.warn(
                "Pending computer saves stayed over {} bytes for {} ms; queueing the rest without waiting",
                store.maxPendingBytes, saveConfig.writerFlushMillis,
            )
        }
        return ok
    }

    /**
     * [cases] に、待てば保存の判定が READY に近づく台（[pro.ikili.kibicomputers.core.computer.ComputerCase.isSettlingForSave]）があるか。
     * アンロードと停止の待ちは、メインスレッドで待つので、再起動の通知を積んだ後の台（起動し直すまでの待ちの間を含む。#635）は
     * 待っても解けない。待たずに取り出す（`REBOOT_PENDING` の冷えた起動になるのは、待っても変わらない）
     */
    internal fun anySettling(cases: List<CaseBlockEntity>): Boolean = cases.any { it.computer.isSettlingForSave }

    /**
     * 止まった台（CRASHED・ゲストが止めた）を、知らせを待たずに電源の切れた状態にそろえる（#698。
     * [pro.ikili.kibicomputers.core.computer.ComputerCase.settleStoppedMachine]）。アンロード・FULL でなくなった・停止の経路で、
     * 取り出す前と後に呼ぶ（これらの経路では、知らせが届く前に NBT を書き、外した後の知らせは捨てられるため）。
     * ゲストが止めた直後の STOPPING（プロセスのスレッドが終わり切る前）も、止まったものとしてそろえる。
     * CRASHED で外した台の原因（カーネルの不整合の例外）は、core がマネージャーのエラーの出し先（[ERRORS]）に1回だけ出す
     * （tick が回るアンロード・FULL でなくなった経路で後から知らせが届いても重ねず、tick の回らない停止でも残る）。
     * [quiet]（アンロード・FULL でなくなった経路）なら、電源の状態が変わっても `setChanged` を呼ばない
     * （隣のブロックの `onNeighborChange` が、アンロード中・FULL でないチャンクを読み直すのを避ける）。呼び手がチャンクに `isUnsaved` を付ける
     *
     * @return 電源の状態を変えた
     */
    private fun settleStopped(be: CaseBlockEntity, quiet: Boolean): Boolean = be.settleStopped(quiet)

    /**
     * 取り出した後・写した後のそろえ（[settleStopped]）の前に、取り出した台のうち登録のある台にだけ呼ぶフック（GameTest 用。#698）。
     * 待ち・取り出しの間に止まる台を作るのに使う。メインスレッドで呼ぶ。本番では空。
     * ケースごとに登録するので、並行する GameTest が互いのフックを上書きしない（#713）。登録した側が必ず外す
     */
    internal val afterCaptureForTest: MutableMap<CaseBlockEntity, (CaseBlockEntity) -> Unit> = ConcurrentHashMap()

    /** [targets] のうち、[afterCaptureForTest] に登録のある台のフックを呼ぶ。本番では空かどうかを1回見るだけ */
    private fun runAfterCaptureForTest(targets: List<CaseBlockEntity>) {
        if (afterCaptureForTest.isEmpty()) return
        for (be in targets) afterCaptureForTest[be]?.invoke(be)
    }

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
     * アンロードされる [chunk] の [cases] を取り出して書き込みに回す。止める → 待つ（tick ごとの予算 [MachineSaveConfig.unloadWaitBudgetMillis]）→
     * 台ごとに書き込み待ちの上限を確かめる（期限はチャンクで共有）→ 取り出す（`KILL_TRANSIENT`）→ 書き込みに回す。
     * [adopt]（アンロード）なら、書き込み中の予約の世代を NBT に載せ、チャンクに `setUnsaved(true)` を付ける（アンロードでは `setChanged` が
     * 効かないため。#84 の規則 4）。FULL でなくなっただけなら（[adopt] が偽）、書き終わってから進める（規則 5）
     */
    internal fun saveForUnload(chunk: LevelChunk, cases: List<CaseBlockEntity>, adopt: Boolean) {
        val store = WorldMachineSaves.current ?: return
        // FULL でなくなっただけでメモリに残るチャンクは、holder の保存のフラグも立て直す（#761）。アンロードでは holder が外れていて、
        // 続く ChunkMap.save がフラグを見ずに書くので、印だけでよい
        val markUnsaved = { if (adopt) chunk.isUnsaved = true else markDemotedChunkUnsaved(chunk) }
        // 止まった台は電源を切ってから書く（アンロードでは setChanged が効かないので、変わったらチャンクに印を付ける。#698）
        for (be in cases) if (settleStopped(be, quiet = true)) markUnsaved()
        // アンロード待ちで印を付けられなかったケース（markChunkUnsaved。#653）の分を、このチャンクに付ける
        if (unmarkedCases.isNotEmpty()) for (be in cases) if (unmarkedCases.remove(be)) markUnsaved()
        // claim で予約した印（markChangedLater）がまだ流れていない分も、このチャンクに付ける（アンロードの untrack が予約を捨てるため。#762）
        if (changedLater.isNotEmpty()) for (be in cases) if (changedLater.remove(be)) markUnsaved()
        val targets = ArrayList<CaseBlockEntity>()
        for (be in cases) {
            if (be.computer.machine == null) continue
            // 復元の途中の台は取り出さない（NBT は前の世代と電源の状態を指したまま。外すと復元を取り消す。#85）
            if (be.computer.isRestoring) continue
            if (be.computer.isCaptured) {
                // 停止の手順で取り出し済み: チャンクの NBT がまだ古い世代を指していれば、保存させる
                val id = be.identity
                if (id != null && store.chunkGeneration(id.id).let { !it.isPresent || it.asLong != id.generation }) markUnsaved()
                continue
            }
            // 自動保存で止めていた台は、アンロードの手順が引き継ぐ（止め直してから、自動保存の印を返す）
            be.computer.prepareUnload()
            rotation.remove(be)?.close()
            targets += be
        }
        if (targets.isNotEmpty()) {
            val budget = TimeUnit.MILLISECONDS.toNanos(saveConfig.unloadWaitBudgetMillis)
            val start = System.nanoTime()
            while (unloadWaitedNanos + (System.nanoTime() - start) < budget && anySettling(targets)) {
                LockSupport.parkNanos(WAIT_STEP_NANOS)
            }
            unloadWaitedNanos += System.nanoTime() - start
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(saveConfig.writerFlushMillis)
            var waiting = true
            for (be in targets) {
                if (waiting) waiting = awaitCapacity(store, deadline) else Stats.capacityChecks++
                val pending = be.captureAndSubmit(CapturePolicy.KILL_TRANSIENT) ?: continue
                Stats.unloadCaptures++
                Stats.unloadWrites += pending.writes
            }
            runAfterCaptureForTest(targets)
            // 待ち・取り出しの間に止まった台（別のスレッドで CRASHED になる・ゲストが止める）も、電源を切った状態で NBT に載せる（#698）
            for (be in targets) if (settleStopped(be, quiet = true)) markUnsaved()
        }
        // 書き終わりは待たずに、予約した世代を NBT に載せる（書き込み中だった自動保存の予約も同じ。規則 4）
        if (adopt) for (be in cases) if (be.adoptPendingSave()) chunk.isUnsaved = true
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

    /**
     * FULL に戻ったチャンクの [be] を、電源が入っていてマシンがなければ、復元の順番待ちに入れる（[restorePromoted]）。
     * まだ `onLoad` の済んでいないケース（[CaseBlockEntity.isLoadedOnServer] が偽）は何もしない（#653）。
     * ディスクから読み込んで FULL になったばかりのチャンクのケースは、`onLoad`（次の tick のブロックエンティティの処理）の前に
     * ここに来ることがあり、ID の `claim` の前に順番が来ると、ID がないとして冷えた起動になる。そのケースは `onLoad` が順番待ちに入れる。
     * claim が `owner.bin` の読みを待っている台（[CaseBlockEntity.isClaimDeferred]）も同じ理由で何もしない（確定したときに入れる。#869）
     */
    internal fun restorePromotedCase(be: CaseBlockEntity) {
        if (be.isRemoved || !be.isLoadedOnServer || be.isClaimDeferred) return
        if (be.computer.beginRestore()) offerRestore(be)
    }

    // ---- チャンクの保存（NBT が指す世代の印） ----

    private fun onChunkDataSave(event: ChunkDataEvent.Save) {
        val level = event.level as? ServerLevel ?: return
        markChunkGenerations(level.dimension().location().toString(), event.data)
    }

    /**
     * チャンクの NBT [data]（`ChunkSerializer.write` の結果）の `block_entities` のうち、ケースのタグの世代を記録する。
     * タグの座標（`x`・`y`・`z`）と [dimension] を持ち主の照合に使う（ブロックエンティティのインスタンスは見ない。
     * タグに入った値だけがディスクに行く値）。持ち主でない位置のタグは debug でログに残して無視する
     *
     * @return 印を動かした（[ChunkMarkResult.ADVANCED]・[ChunkMarkResult.MOVED_BACK]・[ChunkMarkResult.UNCHANGED]）タグの数
     */
    internal fun markChunkGenerations(dimension: String, data: CompoundTag): Int {
        val store = WorldMachineSaves.current ?: return 0
        val list = data.getList("block_entities", Tag.TAG_COMPOUND.toInt())
        if (list.isEmpty()) return 0
        val caseId = BlockEntityType.getKey(KiBiBlocks.CASE_BLOCK_ENTITY.get())?.toString() ?: return 0
        var marked = 0
        for (i in 0 until list.size) {
            val tag = list.getCompound(i)
            if (tag.getString("id") != caseId) continue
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
        // 読み込んだ直後の tick に止まると、claim で予約した印（markChangedLater）が tick の始めに流れないまま saveAllChunks に進む。
        // 電源の切れた台・復元の途中の台は saveForStop が取り出さないので、ここで付けないと NBT が claim の前の値のまま残る（#762）。
        // 位置の条件は saveAllChunks より前（ServerStoppingEvent の中）だけ。drainAll が流すアンロード（saveForUnload）も、流れていない予約を見てチャンクに印を付けてから外す
        flushChangedLater()
        if (manager != null) saveForStop(tracked.toList(), keepQuiesced = true)
        // 取り出した後に流す（流した分のアンロードは、取り出し済みの台の印を見るだけ）。止める手順が回り続けないように（#540）
        ChunkUnloadDrain.drainAll(event.server)
    }

    /**
     * [targets] を止め、まとめて待ち（上限 [MachineSaveConfig.stopQuiesceMillis]）、全台を `KILL_TRANSIENT` で取り出して書き込みに回し
     * （台ごとに書き込み待ちの上限を確かめる。期限は全体で共有）、書き込みのスレッドが空になるのを待って（[drainSaves]）、
     * 書けた台のチャンクに未保存の印を付ける（[markChunkUnsaved]。FULL のチャンクなら `setChanged`、FULL でなければ `setChanged` を呼ばずに
     * チャンクに直接 `setUnsaved(true)`。続く `saveAllChunks(true)` が、強制読み込みのチャンクも含めて NBT を書く。#84 の規則 3・5、#653）。
     * [keepQuiesced] なら止めたままにする（サーバーの停止。取り出した後に状態が進まないように）。GameTest は `false` で続ける
     *
     * @return 書き込みに回した台の数
     */
    internal fun saveForStop(targets: List<CaseBlockEntity>, keepQuiesced: Boolean): Int {
        rotation.clear()
        // 止まった台（CRASHED・ゲストが止めた）は、知らせがもう届かないので、ここで電源を切る（チャンクに印を付けて NBT に載せる。#698・#653）
        for (be in targets) if (!be.isRemoved) settleStoppedForStop(be)
        // 復元の途中の台は取り出さない（NBT は前の世代を指したまま。次に読み込んだときに戻し直す。#85）
        val running = targets.filter { !it.isRemoved && it.computer.machine != null && !it.computer.isRestoring }
        for (be in running) be.computer.prepareUnload()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(saveConfig.stopQuiesceMillis)
        while (System.nanoTime() < deadline && anySettling(running)) {
            LockSupport.parkNanos(WAIT_STEP_NANOS)
        }
        var saved = 0
        val store = WorldMachineSaves.current
        val capacityDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(saveConfig.writerFlushMillis)
        var waiting = true
        for (be in running) {
            if (store != null) {
                if (waiting) waiting = awaitCapacity(store, capacityDeadline) else Stats.capacityChecks++
            }
            if (be.captureAndSubmit(CapturePolicy.KILL_TRANSIENT) != null) saved++
        }
        runAfterCaptureForTest(running)
        // 待ち・取り出しの間に止まった台も、電源を切った状態で NBT に載せる（写しは取らないか、取っても電源が切れているので戻されない。#698）
        for (be in running) settleStoppedForStop(be)
        // 書き終わってから NBT の世代を進めてチャンクに印を付ける（processCompletions → markChunkUnsaved。規則 3・5）
        drainSaves()
        if (!keepQuiesced) for (be in running) be.computer.endQuiesce()
        if (keepQuiesced && running.isNotEmpty()) LOGGER.info("Saved {} of {} running computers", saved, running.size)
        return saved
    }

    /**
     * 停止の経路のそろえ（[settleStopped]）。FULL のチャンクなら今まで通り `setChanged` で NBT に載せる。FULL でないチャンク
     * （1人プレイの「保存してタイトルに戻る」で、プレイヤーのチケットが先に外れたときなど）では `setChanged` が届かず、
     * 隣のブロックにも触らせたくない（#698）ので `quiet` でそろえ、変わったらチャンクに直接印を付ける（[markChunkUnsaved]。アンロード待ちで holder が見えないときは、続くアンロードが付ける。#653）
     */
    private fun settleStoppedForStop(be: CaseBlockEntity) {
        val level = be.level
        if (level == null || level.hasChunkAt(be.blockPos)) {
            settleStopped(be, quiet = false)
        } else if (settleStopped(be, quiet = true)) {
            markChunkUnsaved(be)
        }
    }

    private fun onServerStopped(event: ServerStoppedEvent) {
        // 時計の表だけを空にする（マシンの環境が持つ時計は、最後に写した値のまま残る。#439）
        WorldClocks.clear()
        val m = manager ?: return
        manager = null
        schedulerConfig = null
        tracked.clear()
        changedLater.clear()
        rotation.clear()
        demoted.clear()
        promoted.clear()
        unmarkedCases.clear()
        restoreQueue.clear()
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

    /** 待機点を待つ間の1回の待ち */
    private val WAIT_STEP_NANOS = TimeUnit.MICROSECONDS.toNanos(200)
}
