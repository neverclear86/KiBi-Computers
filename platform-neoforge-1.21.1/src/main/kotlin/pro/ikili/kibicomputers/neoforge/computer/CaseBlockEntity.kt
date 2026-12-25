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
import pro.ikili.kibicomputers.core.computer.RestoreReady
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
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.PendingSave
import pro.ikili.kibicomputers.core.persist.RestoreListener
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.RestoreSource
import pro.ikili.kibicomputers.core.persist.SaveCompletion
import pro.ikili.kibicomputers.core.persist.adoptsCompletion
import pro.ikili.kibicomputers.core.persist.map
import pro.ikili.kibicomputers.neoforge.display.ScreenBlockEntity
import pro.ikili.kibicomputers.neoforge.machine.MachineKey
import pro.ikili.kibicomputers.neoforge.machine.WorldMachineSaves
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
 * マシンの ID（#81）:
 * - NBT から読んだ生の値（[rawId] など）と、確定した ID（[identity]）を分けて持つ。[saveAdditional] は確定した ID があればそれを、
 *   なければ生の値をそのまま書き戻す（参照を書くだけで、何も記録しない）
 * - サーバーで読み込まれたら（[onLoad]）、生の値で持ち主を確かめ（`MachineSaveStore.claim`）、ID の索引に入れる。
 *   アンロード・`setRemoved` で索引から外す
 * - 確定した ID があるときの [loadAdditional]（`/data merge` など）は、ID を変えない。読み込み済みで ID がまだなければ、その場で確かめる
 * - ID はマシンを初めて取り出すときに振る（電源を入れていないケースには振らない）
 *
 * 持ち主と権限（#131、ADR 0131）: [playerAccess] を持ち、NBT の `PlayerAccess` に書く（持ち主がいなければ書かない。タグのない古い
 * データは持ち主なし）。読めなかった記録は locked（OP だけが使える）にして、読んだ生のタグをそのまま書き戻す。ADR 0081 の
 * 「owner」（[owner]、マシン ID を持つブロックの位置）とは別物。クライアントには送らない（[getUpdateTag] は上書きしない）
 *
 * 書き込みのスレッド（#84、ADR 0084）: 取り出した写しは書き込みに回し（[captureAndSubmit]。予約は [pendingSave]）、NBT に書く [identity] は、
 * 書き込みの完了（[onSaveCompleted]）か、アンロードで予約の世代を採るとき（[adoptPendingSave]）にだけ進める。
 * 書き込み中の「今の ID」は [currentIdentity]（予約の ID。なければ [identity]）で、次の予約・削除・索引の外しはこれを使う
 */
class CaseBlockEntity(pos: BlockPos, state: BlockState) :
    BlockEntity(KiBiBlocks.CASE_BLOCK_ENTITY.get(), pos, state), MenuProvider {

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

    // ---- マシンの ID（#81） ----

    /** NBT から読んだ生の `MachineId`（なければ `null`） */
    private var rawId: String? = null

    /** NBT から読んだ生の `SaveGeneration`（なければ `null`） */
    private var rawGeneration: Long? = null

    /** NBT から読んだ生の `OwnerEpoch`（なければ `null`） */
    private var rawEpoch: Long? = null

    /** 確定したマシンの ID（`claim` に通った・振った）。まだなければ `null` */
    var identity: MachineIdentity? = null
        private set

    /**
     * 書き込み中の最後の予約（#84）。完了を受け取って、それが最後の予約なら外す。書き込み中に次の予約をしたら置き換える
     */
    var pendingSave: PendingSave? = null
        private set

    /** 今の ID（書き込み中なら最後の予約の ID、なければ [identity]。#84 の規則 7c） */
    val currentIdentity: MachineIdentity?
        get() = pendingSave?.identity ?: identity

    /** FULL でなくなったときのチャンク（#545・#84。書き込みの完了で `setUnsaved(true)` を付ける。FULL に戻っても同じもの） */
    internal var demotedChunk: LevelChunk? = null
        private set

    /** 最後の `claim` の判定（テスト・#85 用。まだなら `null`） */
    var lastClaim: ClaimResult? = null
        private set

    /**
     * `claim` が `owner.bin` の読みを待っている（#869。`MachineSaveStore.claimOrDefer` が待ちにした）。待つ間は [identity] も [lastClaim] も
     * `null` のままで、索引にも入らない。取り出し（[captureAndSubmit]）・電源ボタン・復元の順番待ちへの offer はしない。
     * 確定は [ServerMachines] の tick の始めの [onDeferredClaim]。アンロード・`setRemoved` で取り消す
     */
    internal var isClaimDeferred: Boolean = false
        private set

    /** サーバーで読み込まれた（[onLoad] の後。アンロード・`setRemoved` で下ろす） */
    private var loadedOnServer = false

    /**
     * サーバーで [onLoad] を済ませた（ID の `claim` を通した）か。チャンクが FULL になってから `onLoad` が呼ばれるまで
     * （次の tick のブロックエンティティの処理まで）は偽（#653）
     */
    internal val isLoadedOnServer: Boolean get() = loadedOnServer

    /** このブロックエンティティの位置（持ち主の照合に使う。`owner.bin` と同じ書き方） */
    val owner: MachineOwner?
        get() = level?.let { MachineOwner(it.dimension().location().toString(), blockPos.x, blockPos.y, blockPos.z) }

    /** このケースが [id] のマシンを指しているか（確定した ID か、NBT から読んだ生の ID。掃除の問い用。#564） */
    internal fun referencesMachine(id: UUID): Boolean = identity?.id == id || rawId == id.toString()

    override fun onLoad() {
        super.onLoad()
        val level = level as? ServerLevel ?: return
        loadedOnServer = true
        ServerMachines.track(this)
        claimIdentity()
        // 電源が入っていたら、復元の順番待ちに入る（#85。始めるのは ServerMachines の tick）。claim が待っていれば、順番待ちの印
        // （RUNNING の表示）だけを立て、offer は確定してから（ID のないまま offer すると冷えた起動になる。#653・#869）
        if (computer.beginRestore() && !isClaimDeferred) ServerMachines.offerRestore(this)
    }

    /**
     * [startRestore] の用意（設定・ディスク・保存元）の最初に呼ぶ（テスト用。#808）。ゲーム内で用意を投げさせる口がないので、
     * GameTest がここで例外を投げて、`finally` の後始末（順番待ちを抜ける・つなぎを外す）を通す。普段は `null`
     */
    internal var restorePreparationHook: Runnable? = null

    /** 挿さっている部品と今のコンフィグ（#719）から決めたマシンの設定（#347）。負荷試験の差し替え（[configOverride]）があれば通す */
    private fun machineConfig(): MachineConfig {
        val config = MachineSpecs.configOf(tier, parts.tiers, KiBiConfig.machineProfile(KiBiConfigs.server))
        return configOverride?.apply(config) ?: config
    }

    /** 最後に [startRestore] で決めた戻す世代（テスト・#575 用。冷えた起動なら `null`。まだなら `null`） */
    internal var lastRestoreSource: RestoreSource? = null
        private set

    /**
     * [startRestore] で復元を始めた回数（テスト・#708 用。メモリにだけ持ち、保存しない）。共有の [ServerMachines.Stats] は並行する
     * ほかのテストのケースでも動くので、テストはこのケースの記録を見る
     */
    internal var restoreStarts: Int = 0
        private set

    /**
     * 最後に始めた復元の知らせ（テスト・#708 用）。始めた時点で `null` に戻す。保存元がない冷えた起動・`restore()` が受け付け
     * なかったときは、[startRestore] の中から同期で [RestoreOutcome.COLD_BOOT] が入る（#1221）。マシンを作れなかったときは
     * `null` のまま。前の復元の遅れた知らせでは上書きしない
     */
    internal var lastRestoreOutcome: RestoreOutcome? = null
        private set

    /** 最後に始めた復元の知らせの、冷えた起動の理由（テスト・#1221 用。[lastRestoreOutcome] と同じ規則で記録する） */
    internal var lastColdBootCause: ColdBootCause? = null
        private set

    /**
     * 復元の順番が来た（#85。[ServerMachines] の tick から）。順番待ちでなければ何もしない。今の ID（[currentIdentity]。
     * 書き込み中なら予約の世代。#575）が `claim` に通っていれば、その世代から戻す（書けなかった世代なら、置き場が直下の世代に落とす。
     * ADR 0084 の規則 9）。ID がない・新しい ID を振ってからまだ1つも書いていないなら冷えた起動にする。その ID の書き込みが残っている間は、
     * 順番が来ない（#1273）
     */
    internal fun startRestore() {
        val level = level as? ServerLevel ?: return
        if (!computer.isRestorePending || isRemoved) return
        // 用意（ディスク・設定・保存元）や ComputerCase.startRestore が投げても、表示を RUNNING・順番待ちのまま残さない（#808）。
        // 順番待ちのままなら startRestore の前で投げたので、エラーにして順番待ちを抜ける（PoweredOn は残す）。例外はそのまま
        // RestoreQueue に返し、場所ごとに間引いてログに出させる（#785）
        try {
            restorePreparationHook?.run()
            val config = machineConfig()
            val disks = prepareDisks()
            val environment = machineEnvironment(level, disks.snapshot)
            // プレイヤーはいないので、前回の言語を使う。戻したマシンの再起動・冷えた起動もこの値を引き継ぐ（#661）
            val boot = ProvisionalBoot.bootConfig(disks.bootOrder, fallbackBootDisk, bootLanguage)
            val store = WorldMachineSaves.current
            // 予約の世代を使う: FULL でなくなったときの取り出しは identity を進めず（規則 5）、完了を受け取る前に順番が来ることがある（#575）
            val id = currentIdentity
            // 新しい ID は振った直後（世代 0）だけ冷えた起動にする。その後に書いた世代があれば戻す（FULL に戻ったときなど。#575）
            val coldStartCause = ColdBootCause.forColdStart(
                hasStore = store != null,
                hasIdentity = id != null,
                newIdUnwritten = lastClaim?.isNewId == true && id?.generation == 0L,
            )
            val source = if (coldStartCause == null && store != null && id != null) RestoreSource(store, id.id, id.generation) else null
            lastRestoreSource = source
            // 知らせは保存元がなければ computer.startRestore の中から同期で届くので、記録を戻すのはその前にする（#1221）
            lastRestoreOutcome = null
            lastColdBootCause = null
            val serial = ++restoreStarts
            // 理由は知らせ（ServerMachines.recordRestoreFinished）が INFO で出すので、ここは細部だけを DEBUG に出す（#1221。1 台 1 行に保つ）
            if (source == null) LOGGER.debug("Cold-booting the computer at {} ({}; id={}, claim={})", blockPos, coldStartCause, id, lastClaim)
            ServerMachines.recordRestoreStart(source != null)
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
                RestoreReady { machine ->
                    wiring.attach(level, blockPos, machine, speakerAddress)
                    logRestoreWiring(machine, source != null)
                },
                RestoreListener { _, outcome, cause ->
                    noteRestoreOutcome(serial, outcome, cause)
                    ServerMachines.recordRestoreFinished(blockPos, outcome, cause)
                },
            )
        } finally {
            if (computer.isRestorePending) computer.abandonRestore()
            if (computer.machine == null) {
                wiring.disconnect()
                noticeMissingPartsOnScreens()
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
     * 復元が、前の保存の書き込みの終わりを長く待っていることを隣の画面に書く（#1351。[ServerMachines] の順番待ちから呼ぶ）。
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

    /**
     * [serial] 番目に始めた復元の知らせを [lastRestoreOutcome]・[lastColdBootCause] に記録する（#708・#1221）。知らせは close の後も
     * 届くので、最後に始めた復元（[restoreStarts]）の知らせだけを記録し、取り消した前の復元の遅れた知らせでは上書きしない。
     * GameTest が直接呼んで確かめる
     */
    internal fun noteRestoreOutcome(serial: Int, outcome: RestoreOutcome, cause: ColdBootCause? = null) {
        if (serial != restoreStarts) return
        lastRestoreOutcome = outcome
        lastColdBootCause = cause
    }

    /**
     * 生の値で持ち主を確かめる（ID がなければ何もしない）。NBT と違う値になったら、次の tick の始め（か停止の始め）にチャンクに印を付ける（#762）。
     * `owner.bin` の読みが要るときは、メインスレッドで読まずに待ちにする（[isClaimDeferred]。#869）。待っていれば取り消してから出し直す
     * （`/data merge` で生の値が変わったとき）
     */
    private fun claimIdentity() {
        // 先に取り出して ID が決まっていれば（書き込み中を含む）、それを使う（置いた直後の tick に取り出したときなど）
        if (currentIdentity != null) return
        val store = WorldMachineSaves.current ?: return
        val wasDeferred = isClaimDeferred
        cancelDeferredClaim()
        resolveClaim(store)
        // onLoad で待ちになって順番待ちへの offer を見送った台が、待つ間の loadAdditional で出し直されてその場で決まったとき
        // （[onDeferredClaim] は来ない）。生の値がなくなって待たなくなったときも同じ
        if (wasDeferred && !isClaimDeferred) offerRestoreAfterClaim()
    }

    private fun resolveClaim(store: MachineSaveStore) {
        val self = owner ?: return
        val raw = rawId ?: return
        // 動いている台（ID がまだない。置いた後に起動した台など）が `/data merge` で ID を得たときは、待たずに同期で確定する（これまでと同じ）。
        // 待つと、待つ間の取り出し（アンロード・停止）が飛ばされて状態を失い、電源ボタンも効かなくなる。
        // 復元の途中の台も同じ（マシンがある）。ADR 0084 の規則 7a の例外で、読みの要る ID ならメインスレッドで owner.bin を読み、
        // その前に列の仕事を最大 claimWaitMillis 待つ（ID を持たずに動いている台にコマンドで ID を足したときだけ。数え口は mainOwnerReads）
        if (computer.machine != null) {
            applyClaim(store.claim(raw, rawGeneration ?: 0, rawEpoch ?: 0, self), raw)
            return
        }
        val claim = store.claimOrDefer(raw, rawGeneration ?: 0, rawEpoch ?: 0, self, this)
        if (claim == null) {
            isClaimDeferred = true
            // ID のないまま復元の順番待ちに入っていた台は、順番を外す（ID のないまま順番が来ると、冷えた起動になる）。
            // 順番待ちの印（RUNNING の表示）は残し、確定したら [onDeferredClaim] が入れ直す
            ServerMachines.cancelRestore(this)
            return
        }
        applyClaim(claim, raw)
    }

    /** 待っていた claim が決まった後に、電源が入っていてチャンクが FULL なら、復元の順番待ちに入れる（FULL でなければ、FULL に戻ったときに入る） */
    private fun offerRestoreAfterClaim() {
        val level = level as? ServerLevel ?: return
        if (isRemoved || !loadedOnServer) return
        if (level.hasChunkAt(blockPos) && computer.beginRestore()) ServerMachines.offerRestore(this)
    }

    private fun applyClaim(claim: Claim, raw: String?) {
        lastClaim = claim.result
        identity = claim.identity
        val id = claim.identity
        if (id == null || id.id.toString() != raw || id.generation != rawGeneration || id.epoch != rawEpoch) ServerMachines.markChangedLater(this)
    }

    /**
     * 待っていた claim が確定した（#869。[ServerMachines] の tick の始めに、`MachineSaveStore.pollDeferredClaims` から）。置き場はもう索引に
     * 入れているので、待ちでなくなった・消えた・読み込まれていない台なら、索引から外して捨てる。受け取ったら、電源が入っていて
     * チャンクが FULL なら、復元の順番待ちに入れる（[onLoad] で待たせた分。FULL でなければ、FULL に戻ったときに入る）
     */
    internal fun onDeferredClaim(claim: Claim) {
        val self = owner
        if (!isClaimDeferred || isRemoved || !loadedOnServer || currentIdentity != null) {
            val id = claim.identity
            if (id != null && self != null) WorldMachineSaves.current?.index?.removeIfOwner(id.id, self)
            LOGGER.debug("Dropping a deferred claim of a case at {} that is no longer waiting ({})", blockPos, claim)
            return
        }
        isClaimDeferred = false
        applyClaim(claim, rawId)
        offerRestoreAfterClaim()
    }

    /** 待っている claim を取り消す（#869。アンロード・`setRemoved`・出し直し） */
    private fun cancelDeferredClaim() {
        if (!isClaimDeferred) return
        isClaimDeferred = false
        WorldMachineSaves.current?.cancelDeferredClaim(this)
    }

    /** 索引から外す（自分を指しているときだけ。書き込み中なら予約の ID） */
    private fun leaveIndex() {
        if (!loadedOnServer) return
        loadedOnServer = false
        val id = currentIdentity ?: return
        val self = owner ?: return
        WorldMachineSaves.current?.index?.removeIfOwner(id.id, self)
    }

    /**
     * 動いているマシンの写しを取り、世代のファイルの書き込みを予約して書き込みのスレッドに回す（#81・#84）。マシンがない・取り出し済み・
     * [policy] が [CapturePolicy.SKIP_IF_TRANSIENT] で TRANSIENT か init が保存できない（#1274）・復元の途中（終わりの知らせが返るまで）・冷えた起動待ち・CRASHED の台（#698）なら何もせず `null`（#589）。CRASHED の台の電源を切るのは呼び手（[ServerMachines] のアンロード・停止の経路）。ID がなければ置き場が振る（`owner.bin` も書き込みのスレッドで書く）。
     * 今の ID（[currentIdentity]）があれば、置き場の今の基準からの差分の世代にする（#83。基準が使えなければ全体を取り直す）。
     * [identity] は変えない（完了か [adoptPendingSave] で進む）。取り出しの時間は [ServerMachines.Stats] に数える（負荷試験用。#553）
     *
     * @return 予約した書き込み（[PendingSave.writes] が書き込みの回数の見積もり）
     */
    internal fun captureAndSubmit(policy: CapturePolicy): PendingSave? = captureAndSubmitAttempt(policy).valueOrNull

    /**
     * [captureAndSubmit] と同じで、取り出さなかった理由を分けて返す（#1098。自動保存が使う）。[CaptureAttempt.Transient] は
     * [CapturePolicy.SKIP_IF_TRANSIENT] でカーネルの判定が TRANSIENT だったときだけ。claim の待ち（#869）・置き場がない・
     * 持ち主がない・init が保存できない（#1274）は、待っても（この周期の中では）写せないので [CaptureAttempt.Declined]。
     * 自動保存では、総量か空きの上限で断られると分かっている台も、写さずに [CaptureAttempt.Declined]（#1285。アンロードと停止は、
     * 写して書き込みのスレッドの判定に任せる）
     */
    internal fun captureAndSubmitAttempt(policy: CapturePolicy): CaptureAttempt<PendingSave> {
        // claim が待っている台は取り出さない（取り出すと置き場が新しい ID を振り、元の ID の状態を失う。#869）
        if (isClaimDeferred) return CaptureAttempt.Declined
        val store = WorldMachineSaves.current ?: return CaptureAttempt.Declined
        val self = owner ?: return CaptureAttempt.Declined
        if (policy == CapturePolicy.SKIP_IF_TRANSIENT) {
            val machine = computer.machine ?: return CaptureAttempt.Declined
            store.refusalFor(machine.fairShareGroup)?.let {
                machine.noteSaveRefused(it)
                return CaptureAttempt.Declined
            }
        }
        val capturer = computer.capturer(policy, ServerMachines.saveConfig.fullSaveRule)
        return store.captureAndSubmitAttempt(currentIdentity, self, capturer, this).map { submitted ->
            pendingSave = submitted.pending
            ServerMachines.recordSubmit(submitted)
            submitted.pending
        }
    }

    /**
     * 書き込みの完了を受け取る（#84。[ServerMachines] がメインスレッドで呼ぶ）。書けた世代を採るかは [adoptsCompletion] で決める。
     * 書けなければ NBT は変えない（前の世代のまま）。最後の予約の完了なら [pendingSave] を外す。
     * 総量か空きの上限で断られたなら（#1285）、理由を台のコンソールに出す（サーバーのログは、置き場が持ち主・ディスクごとにまとめて出す）
     *
     * @return [identity] を進めた（呼び出し側が `setChanged` する）
     */
    internal fun onSaveCompleted(completion: SaveCompletion): Boolean {
        var adopted = false
        val result = completion.result
        if (result != null) {
            if (adoptsCompletion(identity, currentIdentity, result.identity)) {
                identity = result.identity
                adopted = true
            }
        } else if (completion.refusal == null) {
            LOGGER.warn(
                "Failed to save the computer at {} as {} (keeping the previous generation)", blockPos, completion.pending.identity, completion.error,
            )
        }
        if (result != null || completion.refusal != null) computer.machine?.noteSaveRefused(completion.refusal)
        if (pendingSave === completion.pending) pendingSave = null
        return adopted
    }

    /**
     * アンロード（#84 の規則 4）: 書き込み中の予約の世代を、終わる前に NBT に載せる（続く `ChunkMap.save` が書く）。
     * 予約がなければ何もしない
     *
     * @return 採った
     */
    internal fun adoptPendingSave(): Boolean {
        val pending = pendingSave ?: return false
        if (identity == pending.identity) return false
        identity = pending.identity
        return true
    }

    /**
     * 自動保存の書き込みの回数の見積もり（今の ID があって `owner.bin` も書いてあれば 1。ID を振る台と、claim が受け入れた・振った ID で
     * `owner.bin` をまだ書いていない台は、最初の [submit][pro.ikili.kibicomputers.core.persist.MachineSaveStore.submit] が `owner.bin` も書くので 2。#585）
     */
    internal val plannedWrites: Int
        get() {
            val id = currentIdentity ?: return 2
            return if (WorldMachineSaves.current?.hasUnwrittenOwner(id.id) == true) 2 else 1
        }

    /**
     * プレイヤーの破壊・爆発: このマシンの保存データのディレクトリを消す（ほかの経路で消えたブロックのディレクトリは残る）。
     * 書き込み中なら予約の ID を消す（消すのは書き込みの列の仕事で、書き込みの後に走る。#84 の規則 7）。
     * claim が `owner.bin` の読みを待っている間（#869）は、待ちを「確定したら、自分の ID なら消す」待ちに変える（#1223）。生の ID だけでは
     * 運んだ先や写しのものかもしれないので、その場では消さない。待ちの印を下ろすので、後の `setRemoved` は待ちを取り消さない
     */
    internal fun deleteSaves() {
        val store = WorldMachineSaves.current ?: return
        val id = currentIdentity
        if (id != null) {
            store.delete(id.id)
        } else if (isClaimDeferred) {
            isClaimDeferred = false
            store.deleteWhenClaimed(this)
        }
    }

    /** 新しい走りを始める直前（#1284）: 前の走りの世代を消す仕事を入れる（ID・置き場がなければ何もない） */
    private fun discardPreviousRun() {
        val store = WorldMachineSaves.current ?: return
        store.beginNewRun(currentIdentity ?: return, owner ?: return)
    }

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
     * 順番待ちの印（[ComputerCase.isRestorePending]）が下りていたら、復元の列（[ServerMachines]）からも外す（#1222。ADR 1188 の
     * 食い違い D2）。電源ボタン・部品の変更の後に呼ぶ。印が立ったまま（部品がそろったままの変更など）なら列に残す。
     * #128 で [ComputerCase.powerLost] を呼ぶときも、その後にこれを通す
     */
    private fun leaveRestoreQueueIfDropped() {
        if (!computer.isRestorePending) ServerMachines.cancelRestore(this)
    }

    override fun onChunkUnloaded() {
        super.onChunkUnloaded()
        cancelDeferredClaim()
        leaveIndex()
        ServerMachines.untrack(this)
        ServerMachines.cancelRestore(this)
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
        cancelDeferredClaim()
        leaveIndex()
        ServerMachines.untrack(this)
        ServerMachines.cancelRestore(this)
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
        val id = identity
        if (id != null) {
            tag.putString(MACHINE_ID_TAG, id.id.toString())
            tag.putLong(SAVE_GENERATION_TAG, id.generation)
            tag.putLong(OWNER_EPOCH_TAG, id.epoch)
        } else {
            rawId?.let { tag.putString(MACHINE_ID_TAG, it) }
            rawGeneration?.let { tag.putLong(SAVE_GENERATION_TAG, it) }
            rawEpoch?.let { tag.putLong(OWNER_EPOCH_TAG, it) }
        }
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
        val confirmed = identity
        if (confirmed != null) {
            // 確定した ID は変えない（/data merge で claim を飛ばせるため）。次の saveAdditional が確定した値で上書きする
            if (id != null && (id != confirmed.id.toString() || generation != confirmed.generation || epoch != confirmed.epoch)) {
                LOGGER.debug("Ignoring machine id change at {} ({} -> {}, {}, {})", blockPos, confirmed, id, generation, epoch)
            }
            return
        }
        rawId = id
        rawGeneration = generation
        rawEpoch = epoch
        // 読み込み済みで ID がまだなかった（/data merge で ID を足したときなど）: その場で確かめる
        if (loadedOnServer) claimIdentity()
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
