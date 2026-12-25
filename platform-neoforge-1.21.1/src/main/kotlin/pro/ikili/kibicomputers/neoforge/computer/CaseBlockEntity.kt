package pro.ikili.kibicomputers.neoforge.computer

import com.mojang.logging.LogUtils
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.HolderLookup
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.Tag
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.MenuProvider
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.entity.player.Player
import net.minecraft.world.inventory.AbstractContainerMenu
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunk
import net.neoforged.neoforge.common.util.FakePlayer
import pro.ikili.kibicomputers.core.access.PlayerAccess
import pro.ikili.kibicomputers.core.access.PlayerAccessRecord
import pro.ikili.kibicomputers.core.computer.CaseTier
import pro.ikili.kibicomputers.core.computer.ComputerCase
import pro.ikili.kibicomputers.core.computer.ComputerError
import pro.ikili.kibicomputers.core.computer.ComputerStatus
import pro.ikili.kibicomputers.core.computer.MachineSpecs
import pro.ikili.kibicomputers.core.config.KiBiConfig
import pro.ikili.kibicomputers.neoforge.config.KiBiConfigs
import pro.ikili.kibicomputers.core.computer.PartKind
import pro.ikili.kibicomputers.core.computer.PartTier
import pro.ikili.kibicomputers.core.kernel.BootFailure
import pro.ikili.kibicomputers.core.kernel.BootLanguage
import pro.ikili.kibicomputers.core.kernel.DiskSnapshot
import pro.ikili.kibicomputers.core.kernel.Machine
import pro.ikili.kibicomputers.core.kernel.MachineConfig
import pro.ikili.kibicomputers.core.kernel.MachineHost
import pro.ikili.kibicomputers.core.kernel.MachineState
import pro.ikili.kibicomputers.core.kernel.MachineEnvironment
import pro.ikili.kibicomputers.core.persist.CaptureAttempt
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.Claim
import pro.ikili.kibicomputers.core.persist.ClaimResult
import pro.ikili.kibicomputers.core.persist.ColdBootCause
import pro.ikili.kibicomputers.core.persist.MachineIdentity
import pro.ikili.kibicomputers.core.persist.MachineOwner
import pro.ikili.kibicomputers.core.persist.MachineResidence
import pro.ikili.kibicomputers.core.persist.PendingSave
import pro.ikili.kibicomputers.core.persist.ResidenceHost
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.RestoreSource
import pro.ikili.kibicomputers.core.persist.RestoreStarter
import pro.ikili.kibicomputers.core.persist.SavedReference
import pro.ikili.kibicomputers.neoforge.display.ScreenBlockEntity
import pro.ikili.kibicomputers.neoforge.machine.ChunkInternals
import pro.ikili.kibicomputers.neoforge.machine.MachineKey
import pro.ikili.kibicomputers.neoforge.machine.MachineReferrer
import pro.ikili.kibicomputers.neoforge.machine.ServerMachines
import pro.ikili.kibicomputers.neoforge.machine.WorldClocks
import pro.ikili.kibicomputers.neoforge.registry.KiBiBlocks
import pro.ikili.kibicomputers.neoforge.registry.KiBiDataComponents
import java.util.UUID

/**
 * ケースブロックのブロックエンティティ（#121）。部品スロット（[parts]）と、電源・状態（`core` の [ComputerCase]）を持つ。
 *
 * - 電源ボタン（[pressPowerButton]）で、サーバーのマシン管理（[ServerMachines]）にマシンを作る・止める
 * - 動いている間に起動に要る部品・電源を入れたときにあったディスクを抜くと止まる（判断は `core` の [ComputerCase]）
 * - 電源を入れるとき、識別子のないディスクに識別子を付け（#124）、挿さっているディスクの写しをマシンの環境に渡す
 * - チャンクのアンロード・チャンクが FULL でなくなったとき（[chunkDemoted]。#545）・ブロックの破壊でマシンを外す
 * - 電源を入れると、隣の画面とキーボードにつなぎ（[CaseWiring]。#129）、ディスク → 標準 OS の同梱イメージの順に起動する
 *   （仮の起動。[ProvisionalBoot]、#307・#461）。同梱イメージから起動したら、最初のディスクが `/home` になる。
 *   動いている間に隣にデバイスを置いた・読み込んだ・ほかのケースが手放したら、tick の終わりにつなぎ直す（[DeviceWiring]）
 *
 * セーブデータには部品（`Parts`）と、マシンの ID の参照（`MachineId`・`SaveGeneration`・`OwnerEpoch`。#81、ADR 0081）と、
 * 電源の状態（`PoweredOn`。#85、ADR 0085）を書く。電源が入っていたら、サーバーで読み込まれたとき（[onLoad]）・チャンクが FULL に
 * 戻ったときに復元の順番待ち（[ServerMachines.offerRestore]）に入り、順番が来たら（[startRestore]）保存した世代から戻す
 * （戻せなければ冷えた起動）。`PoweredOn` のない古いセーブデータは、電源が切れているとして読む。
 *
 * マシンの ID・claim・書き込み中の予約・戻す世代の判断は `core` の [MachineResidence]（[residence]。#1287）が持つ。ここは NBT の読み書き
 * （[saveAdditional] は [MachineResidence.saved] を書くだけで、何も記録しない）と、ブロックエンティティの出入りを伝えるだけ:
 * サーバーで読み込まれたら（[onLoad]）`enter`、アンロード・`setRemoved` で `leave`。ID はマシンを初めて取り出すときに振る
 * （電源を入れていないケースには振らない）
 *
 * 持ち主と権限（#131、ADR 0131）: [playerAccess] を持ち、NBT の `PlayerAccess` に書く（持ち主がいなければ書かない。タグのない古い
 * データは持ち主なし）。読めなかった記録は locked（OP だけが使える）にして、読んだ生のタグをそのまま書き戻す。ADR 0081 の
 * 「owner」（[owner]、マシン ID を持つブロックの位置）とは別物。クライアントには送らない（[getUpdateTag] は上書きしない）
 */
class CaseBlockEntity(pos: BlockPos, state: BlockState) :
    BlockEntity(KiBiBlocks.CASE_BLOCK_ENTITY.get(), pos, state), MenuProvider, MachineReferrer {

    /** このケースのティア。ブロックから決まる。 */
    val tier: CaseTier = (state.block as CaseBlock).tier

    /** 部品スロット */
    val parts: CaseParts = CaseParts(tier) { onPartsChanged() }

    /** 隣のデバイスの結線（#129）。つなぎ直すのは、この結線のマシンがケースの今のマシンのときだけ */
    internal val wiring: CaseWiring = CaseWiring({ computer.machine }) { player, touch ->
        if (!touch) {
            checkAccess(player)
        } else {
            touchAccess(player).also { if (!it) CaseAccess.deny(player, playerAccess) }
        }
    }

    /**
     * マシンからの通知を [wiring] に中継する。ケース（[computer]）が自分の判断でマシンを外した（CRASHED・ゲストが止めた。#640、
     * 起動に失敗した。#641）ときは、結線も外す（キーボードの持ち主・画面の listener を残さない）。外すかどうかは [ComputerCase] が決め、ここでは結果
     * （[ComputerCase.machine] が `null`）だけを見る。[ComputerCase] は自分の処理の後に呼ぶので、このときにはもう外れている。
     * 結線に先に渡してから外す（起動の失敗の理由 [CaseWiring.bootFailure] は、つないでいるマシンのものだけを覚え、外しても残る）
     */
    private val machineEvents = object : MachineHost {
        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) {
            wiring.onStateChanged(machine, state, cause)
            if (computer.machine == null && wiring.connectedMachine === machine) wiring.disconnect()
        }

        override fun onConsoleOutput(machine: Machine, bytes: ByteArray) = wiring.onConsoleOutput(machine, bytes)

        override fun onBootFailed(machine: Machine, failure: BootFailure, detail: String) {
            wiring.onBootFailed(machine, failure, detail)
            if (computer.machine == null && wiring.connectedMachine === machine) wiring.disconnect()
        }

        override fun onRebootRequested(machine: Machine) = wiring.onRebootRequested(machine)
    }

    /** 電源と状態。サーバーでだけ動く（クライアントでは常に [ComputerStatus.OFF]） */
    val computer: ComputerCase<MachineKey> = ComputerCase(tier, machineEvents, ::discardPreviousRun) { if (!quietChange) setChanged() }

    /**
     * 電源の状態が変わっても [setChanged] を呼ばない間（[settleStopped] の `quiet`）。アンロード中・FULL でなくなったチャンクの上で
     * `setChanged` を呼ぶと、隣のブロックの `onNeighborChange`（コンパレーターなど）が、そのチャンクを読み直すことがある。
     * 呼び手がチャンクに `isUnsaved` を付けて、NBT を書かせる。メインスレッドだけで使う
     */
    private var quietChange = false

    /**
     * 止まった台を知らせの前にそろえる（#698。[ComputerCase.settleStoppedMachine]）。CRASHED の原因は、core がマネージャーの
     * エラーの出し先（[ServerMachines] のログ）に1回だけ出す（後で知らせが届いても重ねない）。[quiet] なら、電源の状態が変わっても
     * `setChanged` を呼ばない（アンロード・FULL でなくなったチャンクの経路。呼び手がチャンクに `isUnsaved` を付ける）
     *
     * @return 電源の状態を変えた
     */
    internal fun settleStopped(quiet: Boolean): Boolean {
        quietChange = quiet
        try {
            return computer.settleStoppedMachine()
        } finally {
            quietChange = false
        }
    }

    /** [setChanged] を呼んだ回数（テスト・#698 用。[settleStopped] の `quiet` を確かめる。メモリにだけ持つ） */
    internal var setChangedCalls: Int = 0
        private set

    override fun setChanged() {
        setChangedCalls++
        super.setChanged()
    }

    /**
     * 起動ディスクの候補の最後に足す同梱イメージ（既定は標準 OS。[ProvisionalBoot.OS_BOOT_DISK]）。
     * GameTest と負荷試験が、試験用の起動イメージ（Lua の REPL。[ProvisionalBoot.TEST_BOOT_DISK]）で動かすために差し替える。保存しない
     */
    internal var fallbackBootDisk: String = ProvisionalBoot.OS_BOOT_DISK

    /** ケースに入っているスピーカー（`kibicomputers:speaker`）のデバイスの address（#65）。最初に使うときに作り、セーブデータの [SPEAKER_ADDRESS_TAG] に書く */
    val speakerAddress: String get() = speakerSlot.get()

    private val speakerSlot = DeviceAddressSlot(SPEAKER_ADDRESS_TAG) { setChanged() }

    /**
     * OS の既定の言語（#661、ADR 0661）。POSIX の形（[BootLanguage.isValid] に合うもの）か `null`（英語）。
     * 電源ボタンで起動したプレイヤーの言語で更新し、プレイヤーのいない起動（復元・復元の後の再起動・冷えた起動）は前回の値を使う。
     * セーブデータの [BOOT_LANGUAGE_TAG] に書く。サーバーのメインスレッドでだけ読み書きする
     */
    internal var bootLanguage: String? = null
        private set

    // 起動部品（#125）はまだないので、挿さっているとみなす（仮。#307）
    private val installedForBoot = ProvisionalBoot.withBootPart(tier, parts.installed)

    // ---- 持ち主と権限（#131） ----

    /**
     * 持ち主と権限。サーバーのメインスレッドで書く（クライアントでは常に [PlayerAccess.NONE]）。変わらない値なので、プロセスのスレッドも
     * `@Volatile` で1回読めば一貫した写しになる（`kibi:computer/access` の `get-access`。[accessPort]。#110）
     */
    @Volatile
    internal var playerAccess: PlayerAccess = PlayerAccess.NONE
        private set(value) {
            val before = field.owner?.id
            field = value
            // 持ち主が変わったら、動いているマシンの公平の組を差し替える（#738、ADR 0738。次に並ぶときから効く）。
            // マシンを作るときは、その時の持ち主を環境（fairnessKey）で渡す。毎 tick 見回らない
            val after = value.owner?.id
            if (after != before) computer.machine?.updateFairnessKey(after)
        }

    /**
     * `kibi:computer/access` の口（#110、ADR 0110）。BE が生きている間、同じインスタンスをマシンの環境に渡す（作り直したマシンにも。
     * 承認待ちの枠が再起動をまたいで続く）。保存しない
     */
    internal val accessPort: CaseAccessPort = CaseAccessPort(this)

    /** 読めなかった `PlayerAccess` の生のタグ（[playerAccess] が locked のときだけ。そのまま書き戻す） */
    private var rawPlayerAccess: Tag? = null

    /** 読めなかった記録の WARN を出した（BE ごとに1回） */
    private var warnedLockedAccess = false

    /** 持ち主の UUID（持ち主なし・読めなかった記録なら `null`。#205 のプレイヤーごとの台数で使う） */
    internal val ownerPlayerId: UUID? get() = playerAccess.owner?.id

    /**
     * 持ち主と権限を [access] に置き換える（設置・テスト・#110 の管理）。読めなかった生のタグは捨てる。
     *
     * locked（読めなかった記録）は読み込みからだけ作る。locked の今の値の変更の結果（[PlayerAccess.addPending] などは locked なら
     * そのまま返す）を渡したときは何もせず、生のタグを持ち続ける。locked でないケースを locked にはできない（生のタグがないと保存で
     * 何も書けず、読み直すと持ち主なしに戻ってしまう）ので、[IllegalArgumentException] を投げる
     */
    internal fun replacePlayerAccess(access: PlayerAccess) {
        if (access.locked) {
            require(playerAccess.locked) { "a locked access can only come from loading an unreadable record" }
            return
        }
        if (access === playerAccess && rawPlayerAccess == null) return
        playerAccess = access
        rawPlayerAccess = null
        setChanged()
    }

    /** [player] がこのケースを操作（GUI・キーボード・破壊）できるか。副作用はない（毎 tick の確かめにも使う） */
    internal fun checkAccess(player: Player): Boolean {
        val rules = CaseAccess.rules()
        return playerAccess.mayUse(CaseAccess.ref(player), CaseAccess.isOp(player, rules))
    }

    /**
     * [player] のアクセス（ケースの右クリック・キーボードのセッションを開く）: 保留の昇格と最後の名前の更新をしてから（変わったときだけ
     * `setChanged`）、操作できるかを返す
     */
    internal fun touchAccess(player: ServerPlayer): Boolean {
        val rules = CaseAccess.rules()
        val ref = CaseAccess.ref(player)
        val next = playerAccess.onAccess(ref, System.currentTimeMillis(), rules)
        if (next !== playerAccess) {
            playerAccess = next
            setChanged()
        }
        return playerAccess.mayUse(ref, CaseAccess.isOp(player, rules))
    }

    // ---- 保存の状態（#81・#1287） ----

    /**
     * マシンの ID・claim・書き込み中の予約・戻す世代の判断（core。#1287）。書き込みの完了・claim の確定・復元の知らせはこれに届く。
     * 下の [identity] などは、これを見せるだけ
     */
    internal val residence: MachineResidence = MachineResidence(Host(), computer, ServerMachines.residences)

    /** 確定したマシンの ID（[MachineResidence.identity]） */
    val identity: MachineIdentity? get() = residence.identity

    /** 書き込み中の最後の予約（[MachineResidence.pendingSave]） */
    val pendingSave: PendingSave? get() = residence.pendingSave

    /** 今の ID（[MachineResidence.currentIdentity]） */
    val currentIdentity: MachineIdentity? get() = residence.currentIdentity

    /** FULL でなくなったときのチャンク（#545・#84。書き込みの完了で `setUnsaved(true)` を付ける。FULL に戻っても同じもの） */
    internal var demotedChunk: LevelChunk? = null
        private set

    /** 最後の `claim` の判定（[MachineResidence.lastClaim]） */
    val lastClaim: ClaimResult? get() = residence.lastClaim

    /** `claim` が `owner.bin` の読みを待っている（[MachineResidence.isClaimDeferred]。#869） */
    internal val isClaimDeferred: Boolean get() = residence.isClaimDeferred

    /**
     * サーバーで [onLoad] を済ませた（ID の `claim` を通した）か。チャンクが FULL になってから `onLoad` が呼ばれるまで
     * （次の tick のブロックエンティティの処理まで）は偽（#653）
     */
    internal val isLoadedOnServer: Boolean get() = residence.isEntered

    /** このブロックエンティティの位置（持ち主の照合に使う。`owner.bin` と同じ書き方） */
    val owner: MachineOwner?
        get() = level?.let { MachineOwner(it.dimension().location().toString(), blockPos.x, blockPos.y, blockPos.z) }

    override fun referencesMachine(id: UUID): Boolean = residence.references(id)

    override fun onLoad() {
        super.onLoad()
        if (level !is ServerLevel) return
        ServerMachines.residences.track(residence)
        residence.enter()
    }

    /**
     * 復元の用意（設定・ディスク・保存元）の最初に呼ぶ（テスト用。#808）。ゲーム内で用意を投げさせる口がないので、
     * GameTest がここで例外を投げて、[MachineResidence.startRestore] の後始末（順番待ちを抜ける・つなぎを外す）を通す。普段は `null`
     */
    internal var restorePreparationHook: Runnable? = null

    /** 挿さっている部品と今のコンフィグ（#719）から決めたマシンの設定（#347）。負荷試験の差し替え（[configOverride]）があれば通す */
    private fun machineConfig(): MachineConfig {
        val config = MachineSpecs.configOf(tier, parts.tiers, KiBiConfig.machineProfile(KiBiConfigs.server))
        return configOverride?.apply(config) ?: config
    }

    /** 最後に決めた戻す世代（[MachineResidence.lastRestoreSource]。テスト用） */
    internal val lastRestoreSource: RestoreSource? get() = residence.lastRestoreSource

    /**
     * 復元を始めた回数（[MachineResidence.restoreStarts]。テスト用。#708）。共有の [ServerMachines.Stats] は並行するほかのテストの
     * ケースでも動くので、テストはこのケースの記録を見る
     */
    internal val restoreStarts: Int get() = residence.restoreStarts

    /** 最後に始めた復元の知らせ（[MachineResidence.lastRestoreOutcome]。テスト用） */
    internal val lastRestoreOutcome: RestoreOutcome? get() = residence.lastRestoreOutcome

    /** 最後に始めた復元の、冷えた起動の理由（[MachineResidence.lastColdBootCause]。テスト用） */
    internal val lastColdBootCause: ColdBootCause? get() = residence.lastColdBootCause

    /** 復元の順番が来た（[MachineResidence.startRestore]。GameTest が直接呼んで確かめる） */
    internal fun startRestore() {
        if (level is ServerLevel) residence.startRestore()
    }

    /** 保存の状態（[residence]）から見たケース（#1287） */
    internal inner class Host : ResidenceHost {
        val case: CaseBlockEntity get() = this@CaseBlockEntity

        override val position: MachineOwner? get() = owner

        override val isGone: Boolean get() = isRemoved

        /** チャンクが FULL */
        override val mayRun: Boolean get() = (level as? ServerLevel)?.hasChunkAt(blockPos) == true

        override fun markUnsaved() {
            ServerMachines.markChunkUnsaved(this@CaseBlockEntity)
            // FULL でなくなったときのチャンク（#545。規則 5）。markChunkUnsaved が FULL でないチャンクにも付けるが、ここは前からの印として残す
            demotedChunk?.let(ChunkInternals::markDemotedChunkUnsaved)
        }

        override fun prepareRestore(): RestoreStarter {
            restorePreparationHook?.run()
            val level = level as ServerLevel
            val config = machineConfig()
            val disks = prepareDisks()
            val environment = machineEnvironment(level, disks.snapshot)
            // プレイヤーはいないので、前回の言語を使う。戻したマシンの再起動・冷えた起動もこの値を引き継ぐ（#661）
            val boot = ProvisionalBoot.bootConfig(disks.bootOrder, fallbackBootDisk, bootLanguage)
            return RestoreStarter { source, coldStartCause, onReady, finished ->
                computer.startRestore(
                    ServerMachines.current,
                    MachineKey.of(level, blockPos),
                    installedForBoot,
                    true,
                    config,
                    environment,
                    boot,
                    source,
                    coldStartCause,
                    onReady,
                    finished,
                )
            }
        }

        override fun connect(machine: Machine, fromSave: Boolean) {
            wiring.attach(level as ServerLevel, blockPos, machine, speakerAddress)
            logRestoreWiring(machine, fromSave)
        }

        override fun disconnect() {
            wiring.disconnect()
            noticeMissingPartsOnScreens()
        }

        override fun noticeWaitingForSave(): Boolean = this@CaseBlockEntity.noticeWaitingForSave()

        override fun settleStoppedQuietly(): Boolean = settleStopped(quiet = true)

        /**
         * FULL のチャンクなら `setChanged` で NBT に載せる。FULL でないチャンク（1人プレイの「保存してタイトルに戻る」で、プレイヤーの
         * チケットが先に外れたときなど）では `setChanged` が届かず、隣のブロックにも触らせたくない（#698）ので `quiet` でそろえ、
         * 変わったらチャンクに直接印を付ける（アンロード待ちで holder が見えないときは、続くアンロードが付ける。#653）
         */
        override fun settleStoppedForStop() {
            val level = level
            if (level == null || level.hasChunkAt(blockPos)) {
                settleStopped(quiet = false)
            } else if (settleStopped(quiet = true)) {
                ServerMachines.markChunkUnsaved(this@CaseBlockEntity)
            }
        }
    }

    /**
     * 部品が足りずにマシンがない（[ComputerError.MISSING_PARTS]。電源を入れられなかった・動いている間に部品が抜けて止めた）とき、
     * 理由を隣の画面にも書く（#1197。マシンがあれば、カーネルが同じ形の文言を書く）。ほかのケースが使っている画面には書かない。
     * [wiring] を外した後に呼ぶ（外す前だと、この結線の画面が「使われている」ままになる）
     */
    private fun noticeMissingPartsOnScreens() {
        if (computer.error != ComputerError.MISSING_PARTS || computer.machine != null) return
        writeNoticeOnFreeScreens(ComputerCase.missingPartsNotice(computer.missingParts))
    }

    /**
     * 復元が、前の保存の書き込みの終わりを長く待っていることを隣の画面に書く（#1351。[ResidenceHost.noticeWaitingForSave]）。
     * 待つ間は表示が RUNNING のまま画面が空なので、故障と思って電源を切ると状態を捨ててしまう。復元が終わって画面をつなぐと、知らせは消える。
     * 順番を待っていて書ける画面がなければ `false`（順番待ちが間を置いてもう一度呼ぶ）
     */
    internal fun noticeWaitingForSave(): Boolean {
        if (isRemoved || !computer.isRestorePending) return true
        return writeNoticeOnFreeScreens(ComputerCase.WAITING_FOR_SAVE_NOTICE)
    }

    /**
     * 隣の、どのマシンにもつながっていない画面に [notice] を書く。隣のチャンクが FULL でなければ飛ばす（読み込ませない）。
     * 1 枚でも書けば `true`
     */
    private fun writeNoticeOnFreeScreens(notice: String): Boolean {
        val level = level as? ServerLevel ?: return false
        var written = false
        for (direction in Direction.entries) {
            val pos = blockPos.relative(direction)
            if (!level.isLoaded(pos)) continue
            val screen = level.getBlockEntity(pos) as? ScreenBlockEntity ?: continue
            if (screen.wiredTo != null) continue
            screen.display.writeNotice(notice)
            written = true
        }
        return written
    }

    /**
     * チャンクの読み込みで動かした台の受け手（[RestoreReady]）でつないだ結果を debug で1行出す（#636。入り直した後に画面が空のままに
     * なる件の切り分け用。[ComputerCase.startRestore] 1回につき1行）。受け手は戻せたときだけでなく、冷えた起動に落ちたときと、保存元が
     * ない・受け付けられずにそのまま起動したときにも呼ばれるので、どれだったかを `result` に出す: `restored`（戻せた）、`cold-boot`
     * （保存元はあったが戻せず冷えた起動にした・受け付けられなかった）、`no-source`（保存元がなく起動した）。
     * ほかに、ケースと画面の位置・チャンク、画面をつないだ回数、`restored` を入れたキューの数（[Machine.restoredEventQueues]。
     * 戻せたとき以外は -1）、プロセスの状態（[Machine.describeProcesses]。`restored` を受けるはずのシェルが起きたか、入力だけを
     * 待ったままかが分かる）。受け手の時点の画面はまだ描き直す前なので、中身は出さない
     */
    private fun logRestoreWiring(machine: Machine, hadSource: Boolean) {
        if (!LOGGER.isDebugEnabled) return
        val screenPos = wiring.connectedScreen?.blockPos
        val queues = machine.restoredEventQueues
        val result = when {
            !hadSource -> "no-source"
            queues >= 0 -> "restored"
            else -> "cold-boot"
        }
        LOGGER.debug(
            "Wired the computer at {} after loading (result={}, chunk {}): screen={} (chunk {}), screenAttaches={}, restoredEventQueues={}, processes={}",
            blockPos,
            result,
            ChunkPos(blockPos),
            screenPos ?: "none",
            screenPos?.let(::ChunkPos) ?: "-",
            wiring.screenAttachCount,
            machine.restoredEventQueues,
            machine.describeProcesses(),
        )
    }

    /** [MachineResidence.noteRestoreOutcome]（GameTest が直接呼んで確かめる） */
    internal fun noteRestoreOutcome(serial: Int, outcome: RestoreOutcome, cause: ColdBootCause? = null): Unit =
        residence.noteRestoreOutcome(serial, outcome, cause)

    /** 待っていた claim が確定した（[MachineResidence.onDeferredClaim]。GameTest が直接呼んで確かめる） */
    internal fun onDeferredClaim(claim: Claim): Unit = residence.onDeferredClaim(claim)

    /**
     * 動いているマシンの写しを取って書き込みに回す（[MachineResidence.captureAndSubmitAttempt]）。取り出さなければ `null`（#589）。
     * CRASHED の台の電源を切るのは呼び手（core の `MachineResidences` のアンロード・停止の経路。#698）
     *
     * @return 予約した書き込み（[PendingSave.writes] が書き込みの回数の見積もり）
     */
    internal fun captureAndSubmit(policy: CapturePolicy): PendingSave? = captureAndSubmitAttempt(policy).valueOrNull

    /** [captureAndSubmit] と同じで、取り出さなかった理由を分けて返す（#1098。自動保存が使う） */
    internal fun captureAndSubmitAttempt(policy: CapturePolicy): CaptureAttempt<PendingSave> = residence.captureAndSubmitAttempt(policy)

    /** アンロード: 書き込み中の予約の世代を NBT に載せる（[MachineResidence.adoptPendingSave]。#84 の規則 4）。採ったら `true` */
    internal fun adoptPendingSave(): Boolean = residence.adoptPendingSave()

    /** 自動保存の書き込みの回数の見積もり（[MachineResidence.plannedWrites]。#585） */
    internal val plannedWrites: Int get() = residence.plannedWrites

    /** プレイヤーの破壊・爆発: このマシンの保存データのディレクトリを消す（[MachineResidence.deleteSaves]） */
    internal fun deleteSaves(): Unit = residence.deleteSaves()

    /** 新しい走りを始める直前（#1284。[computer] から）。[residence] は [computer] の後に作るので、参照を直に渡さない */
    private fun discardPreviousRun(): Unit = residence.discardPreviousRun()

    /**
     * 電源ボタン。サーバーでだけ働く。電力の有無（#128）は、今は常にあるとして扱う。
     *
     * 起動するときは、[player] の言語（クライアントの設定）を OS の既定の言語にして覚える（#661）。[player] が `null`・
     * [FakePlayer]（他の MOD の自動化）・言語の形が合わないときは、前回の値を使う。止める操作では言語を変えない
     *
     * @return 押した後の状態
     */
    fun pressPowerButton(player: ServerPlayer? = null): ComputerStatus {
        val level = level as? ServerLevel ?: return computer.status
        // claim が待っている間（ふつうは読み込みの直後の数 tick。上限 claimWaitMillis）は効かない（動かすと、取り出せない台が ID のないまま動く。#869）
        if (isClaimDeferred) return computer.status
        val before = computer.machine
        // マシンの設定は挿さっている CPU・RAM から決める（#347。正式な式は #122・#123）
        val config = machineConfig()
        var environment = machineEnvironment(level, null)
        var boot = ProvisionalBoot.bootConfig(emptyList(), fallbackBootDisk)
        if (computer.status != ComputerStatus.RUNNING) {
            updateBootLanguage(player)
            val disks = prepareDisks()
            environment = machineEnvironment(level, disks.snapshot)
            boot = ProvisionalBoot.bootConfig(disks.bootOrder, fallbackBootDisk, bootLanguage)
        }
        val status = computer.pressPowerButton(
            ServerMachines.current,
            MachineKey.of(level, blockPos),
            installedForBoot,
            true,
            config,
            environment,
        )
        leaveRestoreQueueIfDropped()
        val machine = computer.machine
        if (machine == null) {
            wiring.disconnect()
            noticeMissingPartsOnScreens()
        } else if (machine !== before) {
            wiring.connect(level, blockPos, machine, speakerAddress, boot)
        }
        return status
    }

    /** 起動するプレイヤーの言語で [bootLanguage] を更新する。取れなければ前回の値のまま。変わったときだけ setChanged する */
    private fun updateBootLanguage(player: ServerPlayer?) {
        if (player == null || player is FakePlayer) return
        val language = BootLanguage.fromMinecraft(player.clientInformation().language()) ?: return
        if (language == bootLanguage) return
        bootLanguage = language
        setChanged()
    }

    /** 電源を入れる前のディスクの用意: 挿さっているディスクの写しと、起動の候補（ディスクのスロットの順） */
    /**
     * マシンの環境（起動・復元・電源ボタンの3か所で同じものを作る）。時計は [level] のもの（ゲーム内時間を見せる。#439）。
     * [disks] が `null` なら挿さっているディスクを渡さない（動いているマシンを止めるときなど）
     */
    private fun machineEnvironment(level: ServerLevel, disks: DiskSnapshot?): MachineEnvironment {
        val builder = MachineEnvironment.builder().access(accessPort).fairnessKey(ownerPlayerId).clock(WorldClocks.of(level))
        if (disks != null) builder.disks(disks)
        return builder.build()
    }

    private class PreparedDisks(val snapshot: DiskSnapshot, val bootOrder: List<String>)

    /**
     * ディスクのスロットの、識別子のないディスクに識別子を付け（形の正しくない値は上書きしない）、
     * 挿さっているディスクの写し（[pro.ikili.kibicomputers.core.computer.DiskStore.snapshot]）を作る。
     * サーバーのディスクの置き場（[WorldDisks]）がなければ、ディスクなし
     */
    private fun prepareDisks(): PreparedDisks {
        val store = WorldDisks.current ?: return PreparedDisks(DiskSnapshot.EMPTY, emptyList())
        val disks = LinkedHashMap<String, PartTier>()
        var assigned = false
        for (slot in 0 until tier.slotCount) {
            if (tier.kindOf(slot) != PartKind.STORAGE) continue
            val stack = parts.getStackInSlot(slot)
            val item = stack.item as? DiskItem ?: continue
            if (DiskItem.needsId(stack)) {
                stack.set(KiBiDataComponents.DISK_ID.get(), store.newId())
                assigned = true
            }
            DiskItem.diskIdOf(stack)?.let { disks.putIfAbsent(it, item.tier) }
        }
        if (assigned) setChanged()
        return PreparedDisks(store.snapshot(disks, KiBiConfig.machineProfile(KiBiConfigs.server)), disks.keys.toList())
    }

    private fun onPartsChanged() {
        setChanged()
        val level = level ?: return
        if (level.isClientSide) return
        // 動いている間だけ、今挿さっているディスクの表を作り直してマシンに渡す（#56。挿したディスクに識別子も付ける）
        val disks = if (computer.status == ComputerStatus.RUNNING) prepareDisks().snapshot else DiskSnapshot.EMPTY
        if (computer.partsChanged(installedForBoot, disks)) {
            wiring.disconnect()
            noticeMissingPartsOnScreens()
        }
        leaveRestoreQueueIfDropped()
    }

    /**
     * 順番待ちの印（[ComputerCase.isRestorePending]）が下りていたら、復元の列（core の `MachineResidences`）からも外す（#1222。ADR 1188 の
     * 食い違い D2）。電源ボタン・部品の変更の後に呼ぶ。印が立ったまま（部品がそろったままの変更など）なら列に残す。
     * #128 で [ComputerCase.powerLost] を呼ぶときも、その後にこれを通す
     */
    private fun leaveRestoreQueueIfDropped() {
        if (!computer.isRestorePending) ServerMachines.cancelRestore(this)
    }

    /** 保存の進行役から外す。進行役はサーバーのメインスレッドだけで使うので、クライアントのブロックエンティティは触らない（#1288） */
    private fun leaveServer() {
        if (level !is ServerLevel) return
        residence.leave()
        ServerMachines.residences.untrack(residence)
    }

    override fun onChunkUnloaded() {
        super.onChunkUnloaded()
        leaveServer()
        computer.chunkUnloaded()
        wiring.disconnect()
    }

    /**
     * チャンクが FULL でなくなった（ティックしなくなったが、メモリには残る。#545）。[ServerMachines] が取り出して書いた後に呼ぶ。
     * マシンを外して電源を切る（アンロードと同じ）。ブロックエンティティは残るので、ID の索引と、読み込まれたケースの一覧には残す。
     * 電源の状態（[ComputerCase.poweredOn]）は変えないので、チャンクが FULL に戻ったら、読み込み直したのと同じく復元する（#85）
     */
    internal fun chunkDemoted(chunk: LevelChunk) {
        demotedChunk = chunk
        ServerMachines.cancelRestore(this)
        computer.chunkUnloaded()
        wiring.disconnect()
    }

    override fun setRemoved() {
        super.setRemoved()
        leaveServer()
        computer.removed()
        wiring.disconnect()
    }

    override fun saveAdditional(tag: CompoundTag, registries: HolderLookup.Provider) {
        super.saveAdditional(tag, registries)
        tag.put(PARTS_TAG, parts.serializeNBT(registries))
        speakerSlot.save(tag)
        tag.putBoolean(POWERED_ON_TAG, computer.poweredOn)
        bootLanguage?.let { tag.putString(BOOT_LANGUAGE_TAG, it) }
        savePlayerAccess(tag)
        // 参照を書くだけ（チャンクの保存のほかに /data get block・/clone・ピックブロックからも呼ばれる。印は ChunkDataEvent.Save で付ける）
        val reference = residence.saved
        reference.id?.let { tag.putString(MACHINE_ID_TAG, it) }
        reference.generation?.let { tag.putLong(SAVE_GENERATION_TAG, it) }
        reference.epoch?.let { tag.putLong(OWNER_EPOCH_TAG, it) }
    }

    override fun loadAdditional(tag: CompoundTag, registries: HolderLookup.Provider) {
        super.loadAdditional(tag, registries)
        if (tag.contains(PARTS_TAG, Tag.TAG_COMPOUND.toInt())) parts.deserializeNBT(registries, tag.getCompound(PARTS_TAG))
        speakerSlot.load(tag)
        // 古いセーブデータ（タグがない）は電源が切れている（#85）
        computer.loadPoweredOn(tag.getBoolean(POWERED_ON_TAG))
        // タグがない（古いセーブデータ）・形が合わない（/data merge など）なら言語なし（英語。#661）
        bootLanguage = if (tag.contains(BOOT_LANGUAGE_TAG, Tag.TAG_STRING.toInt())) {
            tag.getString(BOOT_LANGUAGE_TAG).takeIf { BootLanguage.isValid(it) }
        } else {
            null
        }
        loadPlayerAccess(tag)
        val id = if (tag.contains(MACHINE_ID_TAG, Tag.TAG_STRING.toInt())) tag.getString(MACHINE_ID_TAG) else null
        val generation = if (tag.contains(SAVE_GENERATION_TAG, Tag.TAG_LONG.toInt())) tag.getLong(SAVE_GENERATION_TAG) else null
        val epoch = if (tag.contains(OWNER_EPOCH_TAG, Tag.TAG_LONG.toInt())) tag.getLong(OWNER_EPOCH_TAG) else null
        // 読み込み済みで ID がまだなければ（/data merge で ID を足したときなど）、その場で確かめる
        residence.load(SavedReference(id, generation, epoch))
    }

    // 持ち主がいなければ書かない。期限切れの保留は書く前に捨てる（値が減るだけなので setChanged は要らない）
    private fun savePlayerAccess(tag: CompoundTag) {
        val access = playerAccess
        if (access.locked) {
            rawPlayerAccess?.let { tag.put(PLAYER_ACCESS_TAG, it.copy()) }
            return
        }
        if (access.owner == null) return
        val pruned = access.pruneExpired(System.currentTimeMillis(), CaseAccess.rules())
        playerAccess = pruned
        PlayerAccessRecord.of(pruned)?.let { tag.put(PLAYER_ACCESS_TAG, PlayerAccessNbt.write(it)) }
    }

    // タグがなければ持ち主なし（古いデータ・/setblock）。読めなければ locked にして、生のタグを持ち続ける
    private fun loadPlayerAccess(tag: CompoundTag) {
        val raw = tag.get(PLAYER_ACCESS_TAG)
        if (raw == null) {
            playerAccess = PlayerAccess.NONE
            rawPlayerAccess = null
            return
        }
        val access = if (raw is CompoundTag) PlayerAccessRecord.toAccess(PlayerAccessNbt.read(raw)) else PlayerAccess.LOCKED
        playerAccess = access
        rawPlayerAccess = if (access.locked) raw.copy() else null
        if (access.locked && !warnedLockedAccess) {
            warnedLockedAccess = true
            LOGGER.warn("Could not read the owner of the computer at {} ({}); only operators can use it", blockPos, raw)
        }
    }

    override fun getDisplayName(): Component = blockState.block.name

    override fun createMenu(containerId: Int, playerInventory: Inventory, player: Player): AbstractContainerMenu =
        CaseMenu.server(containerId, playerInventory, this)

    companion object {
        /**
         * マシンの設定の差し替え（負荷試験用。#740）。電源を入れるときと復元を始めるときに、部品から決めた設定に当てる。
         * 負荷試験が、スライスを変えて比べる回（`-PloadTestFuelSlice`）で立て、試験の終わり（失敗のときも）に `null` に戻す。普段は `null`
         */
        @Volatile
        internal var configOverride: java.util.function.UnaryOperator<MachineConfig>? = null

        /** セーブデータの部品のキー */
        const val PARTS_TAG: String = "Parts"

        /** セーブデータの、スピーカーのデバイスの address のキー（#65） */
        const val SPEAKER_ADDRESS_TAG: String = "SpeakerAddress"

        /** セーブデータの、マシンの ID のキー（UUID の正規の小文字の文字列。#81） */
        const val MACHINE_ID_TAG: String = "MachineId"

        /** セーブデータの、NBT が指す世代のキー（#81） */
        const val SAVE_GENERATION_TAG: String = "SaveGeneration"

        /** セーブデータの、持ち主の epoch のキー（#81） */
        const val OWNER_EPOCH_TAG: String = "OwnerEpoch"

        /** セーブデータの、持ち主と権限のキー（#131、ADR 0131） */
        const val PLAYER_ACCESS_TAG: String = "PlayerAccess"

        /** セーブデータの、電源が入っているかのキー（#85、ADR 0085） */
        const val POWERED_ON_TAG: String = "PoweredOn"

        /** セーブデータの、OS の既定の言語のキー（#661、ADR 0661。中身は POSIX の形。言語がなければ書かない） */
        const val BOOT_LANGUAGE_TAG: String = "BootLanguage"

        private val LOGGER = LogUtils.getLogger()
    }
}
