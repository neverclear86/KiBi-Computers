package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.core.computer.ComputerCase
import pro.ikili.kibicomputers.core.computer.RestoreReady
import pro.ikili.kibicomputers.core.kernel.Machine
import java.util.UUID

/**
 * マシンの宿主（台が載っているもの。1.21.1 ではケースのブロックエンティティ）の口（#1287）。[MachineResidence] が使う。
 * ディメンションの中の位置だけを知り、チャンクという考えは入れない。すべてメインスレッドで呼ぶ
 */
@ApiStatus.Internal
public interface ResidenceHost {
    /** 今の位置（`owner.bin`・索引の持ち主）。まだ世界に入っていなければ `null` */
    public val position: MachineOwner?

    /** もう消えた（壊された・アンロードされた）。同じ宿主が戻ることがあるので、[MachineResidence] は覚えずに毎回引く */
    public val isGone: Boolean

    /**
     * ここでマシンを動かしてよい（ブロックなら、チャンクが FULL）。待っていた claim が決まった台を復元の順番待ちに入れるかを決める。
     * 順番が来た後（[MachineResidence.startRestore]）は見ない（偽になった宿主は、順番待ちから自分で外す）
     */
    public val mayRun: Boolean

    /** 書けた世代を採ったので、宿主のセーブデータに未保存の印を付ける（続く保存が [MachineResidence.saved] を書く） */
    public fun markUnsaved()

    /**
     * 復元の用意（マネージャー・キー・部品・設定・ディスク・環境・起動設定）をして、それで [ComputerCase.startRestore] を呼ぶものを返す。
     * 投げたら、台は順番待ちを抜けてエラーになり、例外は [MachineResidence.startRestore] の呼び手に届く（#808）
     */
    public fun prepareRestore(): RestoreStarter

    /** 復元の順番で用意のできた [machine] に、デバイスをつなぐ。[fromSave] は保存元があったか（[RestoreReady] の中から呼ぶ） */
    public fun connect(machine: Machine, fromSave: Boolean)

    /** 復元を始めたがマシンがない: 結線を外す（部品が足りないなどの知らせも、ここで出す） */
    public fun disconnect()

    /**
     * 復元が、前の保存の書き込みの終わりを長く待っている（#1351）。プレイヤーに見せたら `true`、今は見せる先がなければ `false`
     * （[RestoreQueue] が間を置いてもう一度呼ぶ）
     */
    public fun noticeWaitingForSave(): Boolean

    /**
     * アンロード・降格の途中で、止まった台を知らせの前にそろえる（[ComputerCase.settleStoppedMachine]。#698）。電源の状態が変わっても、
     * 宿主の変更の知らせを出さない（ブロックなら、隣のブロックがそのチャンクを読み直すことがあるため）。印は呼び手が付ける
     *
     * @return 電源の状態を変えた
     */
    public fun settleStoppedQuietly(): Boolean

    /** 停止のときに、止まった台をそろえる。電源の状態が変わったら、宿主のセーブデータに未保存の印まで付ける（#698・#653） */
    public fun settleStoppedForStop()
}

/**
 * [ResidenceHost.prepareRestore] で用意したものに、保存元と知らせの受け手を足して [ComputerCase.startRestore] を呼ぶ（#1287）。
 * マシンのキーの型を [MachineResidence] に出さないための口
 */
@ApiStatus.Internal
public fun interface RestoreStarter {
    public fun start(source: RestoreSource?, coldStartCause: ColdBootCause?, onReady: RestoreReady, finished: RestoreListener)
}

/**
 * [MachineResidence] が使う、サーバーに 1 つのもの（#1287）: 今の置き場・保存の設定・復元の列・後で付ける印・数え口。
 * 宿主ごとに違うもの（[ResidenceHost]）とは分ける。すべてメインスレッドで呼ぶ
 */
@ApiStatus.Internal
public interface ResidenceServices {
    /** 動いているサーバーの置き場。サーバーごとに作り直すので、毎回引く。動いていなければ `null` */
    public val store: MachineSaveStore?

    /** 今の保存の設定 */
    public val saveConfig: MachineSaveConfig

    /** [residence] を復元の順番待ちに入れる */
    public fun offerRestore(residence: MachineResidence)

    /** [residence] を復元の順番待ちから外す */
    public fun cancelRestore(residence: MachineResidence)

    /** 次の tick の始め（それより先にサーバーが止まれば、停止の始め）に、[residence] の宿主に未保存の印を付ける（#762） */
    public fun markUnsavedLater(residence: MachineResidence)

    /** 書き込みを予約した（数え口） */
    public fun recordSubmit(submitted: CaptureSubmitResult)

    /** 復元を始めた（数え口）。[fromSave] は保存元があるか */
    public fun recordRestoreStart(fromSave: Boolean)

    /** [residence] の復元が終わった（数え口とログ） */
    public fun recordRestoreFinished(residence: MachineResidence, outcome: RestoreOutcome, cause: ColdBootCause?)
}

/**
 * 宿主のセーブデータに書く、マシンの ID の参照（`MachineId`・`SaveGeneration`・`OwnerEpoch`。#81）。
 * 読んだままの値なので、欄が欠けていることも、形が正しくないこともある。`null` の欄は書かない
 */
@ApiStatus.Internal
public data class SavedReference(
    public val id: String?,
    public val generation: Long?,
    public val epoch: Long?,
) {
    public companion object {
        /** 何も書いていない */
        @JvmField
        public val NONE: SavedReference = SavedReference(null, null, null)

        /** 確定した ID の参照 */
        @JvmStatic
        public fun of(identity: MachineIdentity): SavedReference =
            SavedReference(identity.id.toString(), identity.generation, identity.epoch)
    }
}

/**
 * 1 台の保存の状態（#1287）: 宿主のセーブデータから読んだ生の値と確定した ID、`claim`、書き込み中の予約、完了の採用、
 * どの世代から戻すかの判断。電源と部品は [computer] が持つ。
 * 状態ごとの振る舞いは `docs/design/persistence.md`、規則の番号は ADR 0084。
 *
 * - 宿主の値を読んだら [load]、宿主が世界に入ったら [enter]、外れたら [leave]。
 *   **値を読んでから入れる**のは宿主の責任（`enter` の後の [load] は `/data merge` と同じに扱い、電源の状態を見直さない）。
 *   1.20.1 はブロックを置く途中で `onLoad` を呼び、NBT をその後に読むので、`enter` を次の tick に遅らせる
 * - 宿主のセーブデータには [saved] を書く。[identity] を進めるのは、claim の確定・完了の採用（[onSaveCompleted]）・
 *   アンロードでの予約の採用（[adoptPendingSave]）だけで、取り出し（[captureAndSubmitAttempt]）では進めない
 * - 書き込みの完了・claim の確定・復元の知らせは、宿主でなくこれに届く（[PendingSave.tag]・[DeferredClaim.key]）。
 *   途中で宿主を替えても（[replaceHost]）、新しい宿主に伝わる
 *
 * スレッド: メインスレッドだけで使う（ロックも volatile も持たない）。置き場・順番待ちの表が参照で比べるので、`equals` を足さない。
 *
 * @param host 最初の宿主
 * @property computer 電源と部品
 */
@ApiStatus.Internal
public class MachineResidence(
    host: ResidenceHost,
    public val computer: ComputerCase<*>,
    private val services: ResidenceServices,
) {
    /** 今の宿主 */
    public var host: ResidenceHost = host
        private set

    /** 宿主のセーブデータから読んだ生の値 */
    private var raw: SavedReference = SavedReference.NONE

    /** 確定したマシンの ID（`claim` に通った・振った）。まだなければ `null` */
    public var identity: MachineIdentity? = null
        private set

    /** 書き込み中の最後の予約（#84）。完了を受け取って、それが最後の予約なら外す。書き込み中に次の予約をしたら置き換える */
    public var pendingSave: PendingSave? = null
        private set

    /** 今の ID（書き込み中なら最後の予約の ID、なければ [identity]。#84 の規則 7c）。次の予約・削除・索引の外し・戻す世代はこれを使う */
    public val currentIdentity: MachineIdentity? get() = pendingSave?.identity ?: identity

    /** 最後の `claim` の判定（まだなら `null`） */
    public var lastClaim: ClaimResult? = null
        private set

    /**
     * `claim` が `owner.bin` の読みを待っている（#869。[MachineSaveStore.claimOrDefer] が待ちにした）。待つ間は [identity] も [lastClaim] も
     * `null` のままで、索引にも入らない。取り出し・電源ボタン・復元の順番待ちへの offer はしない。
     * 確定は [onDeferredClaim]、取り消しは [leave]
     */
    public var isClaimDeferred: Boolean = false
        private set

    /** 宿主が世界に入っている（[enter] から [leave] まで。#653） */
    public var isEntered: Boolean = false
        private set

    /** 最後に [startRestore] で決めた戻す世代（テスト・#575 用。冷えた起動・まだなら `null`） */
    public var lastRestoreSource: RestoreSource? = null
        private set

    /** [startRestore] で復元を始めた回数（保存しない。#708） */
    public var restoreStarts: Int = 0
        private set

    /**
     * 最後に始めた復元の知らせ（テスト・#708 用）。始めた時点で `null` に戻す。保存元がない冷えた起動・`restore()` が受け付け
     * なかったときは、[startRestore] の中から同期で [RestoreOutcome.COLD_BOOT] が入る（#1221）。マシンを作れなかったときは
     * `null` のまま。前の復元の遅れた知らせでは上書きしない
     */
    public var lastRestoreOutcome: RestoreOutcome? = null
        private set

    /** 最後に始めた復元の知らせの、冷えた起動の理由（テスト・#1221 用。[lastRestoreOutcome] と同じ規則で記録する） */
    public var lastColdBootCause: ColdBootCause? = null
        private set

    // ---- 宿主 ----

    /**
     * 宿主を [next] に替える（ブロックエンティティの作り直しなど）。以後の完了・claim の確定・復元の知らせは [next] に伝える。
     * 索引と `owner.bin` は位置で持ち主を見るので、位置の違う宿主には替えられない（位置の付け替えは #1321）。
     * 結線・復元の順番待ち・[ComputerCase] の通知の相手は替えない（呼び手が付け替える）
     */
    public fun replaceHost(next: ResidenceHost) {
        check(next.position == host.position) { "the next host is at ${next.position}, not at ${host.position}" }
        host = next
    }

    /** 宿主のセーブデータに書く参照。確定した ID があればそれを、なければ（書き込み中でも）読んだ生の値をそのまま書き戻す */
    public val saved: SavedReference get() = identity?.let(SavedReference::of) ?: raw

    /** この台が [id] のマシンを指しているか（確定した ID か、読んだ生の ID。掃除の問い用。#564） */
    public fun references(id: UUID): Boolean = identity?.id == id || raw.id == id.toString()

    /**
     * 宿主のセーブデータから読んだ値を入れる。確定した ID は変えない（`/data merge` で claim を飛ばせるため。次の保存が [saved] で上書きする）。
     * もう入っていて（[isEntered]）ID がまだなければ、その場で持ち主を確かめる
     */
    public fun load(reference: SavedReference) {
        val confirmed = identity
        if (confirmed != null) {
            if (reference.id != null && reference != SavedReference.of(confirmed)) {
                debug { "Ignoring machine id change at ${host.position} ($confirmed -> $reference)" }
            }
            return
        }
        raw = reference
        if (isEntered) claimIdentity()
    }

    /**
     * 宿主が世界に入った: 持ち主を確かめ、電源が入っていたら復元の順番待ちに入れる（#85）。claim が待っていれば、順番待ちの印
     * （RUNNING の表示）だけを立て、offer は確定してから（ID のないまま offer すると冷えた起動になる。#653・#869）
     */
    public fun enter() {
        isEntered = true
        claimIdentity()
        if (computer.beginRestore() && !isClaimDeferred) services.offerRestore(this)
    }

    /**
     * 宿主が世界から外れた（アンロード・壊された）: 待っている claim を取り消し、索引から外す（自分を指しているときだけ。書き込み中なら
     * 予約の ID）。書き込み中の予約は残し、完了は後で届く。2 回呼んでもよい
     */
    public fun leave() {
        cancelDeferredClaim()
        if (!isEntered) return
        isEntered = false
        leaveIndex(currentIdentity)
    }

    private fun leaveIndex(id: MachineIdentity?) {
        val self = host.position ?: return
        if (id != null) services.store?.index?.removeIfOwner(id.id, self)
    }

    // ---- claim（#81・#869） ----

    /**
     * 生の値で持ち主を確かめる（ID がなければ何もしない）。読んだ値と違う ID になったら、後で宿主に未保存の印を付ける（#762）。
     * `owner.bin` の読みが要るときは、メインスレッドで読まずに待ちにする（[isClaimDeferred]）。待っていれば取り消してから出し直す
     */
    private fun claimIdentity() {
        // 先に取り出して ID が決まっていれば（書き込み中を含む）、それを使う（置いた直後の tick に取り出したときなど）
        if (currentIdentity != null) return
        val store = services.store ?: return
        val wasDeferred = isClaimDeferred
        cancelDeferredClaim()
        resolveClaim(store)
        // enter で待ちになって offer を見送った台が、待つ間の load で出し直されてその場で決まったとき（onDeferredClaim は来ない）。
        // 生の値がなくなって待たなくなったときも同じ
        if (wasDeferred && !isClaimDeferred) offerRestoreAfterClaim()
    }

    private fun resolveClaim(store: MachineSaveStore) {
        val self = host.position ?: return
        val id = raw.id ?: return
        val generation = raw.generation ?: 0
        val epoch = raw.epoch ?: 0
        // 動いている台（ID がまだない。置いた後に起動した台など）が `/data merge` で ID を得たときは、待たずに同期で確定する。
        // 待つと、待つ間の取り出し（アンロード・停止）が飛ばされて状態を失い、電源ボタンも効かなくなる。
        // 復元の途中の台も同じ（マシンがある）。ADR 0084 の規則 7a の例外で、読みの要る ID ならメインスレッドで owner.bin を読み、
        // その前に列の仕事を最大 claimWaitMillis 待つ（ID を持たずに動いている台にコマンドで ID を足したときだけ。数え口は mainOwnerReads）
        if (computer.machine != null) {
            applyClaim(store.claim(id, generation, epoch, self))
            return
        }
        val claim = store.claimOrDefer(id, generation, epoch, self, this)
        if (claim == null) {
            isClaimDeferred = true
            // ID のないまま復元の順番待ちに入っていた台は、順番を外す（ID のないまま順番が来ると、冷えた起動になる）。
            // 順番待ちの印（RUNNING の表示）は残し、確定したら onDeferredClaim が入れ直す
            services.cancelRestore(this)
            return
        }
        applyClaim(claim)
    }

    /** 待っていた claim が決まった後に、電源が入っていて動かしてよければ、復元の順番待ちに入れる（よくなければ、よくなったときに宿主が入れる） */
    private fun offerRestoreAfterClaim() {
        if (host.isGone || !isEntered) return
        if (host.mayRun && computer.beginRestore()) services.offerRestore(this)
    }

    private fun applyClaim(claim: Claim) {
        lastClaim = claim.result
        identity = claim.identity
        if (claim.identity?.let(SavedReference::of) != raw) services.markUnsavedLater(this)
    }

    /**
     * 待っていた claim が確定した（#869。tick の始めに、[MachineSaveStore.pollDeferredClaims] から）。置き場はもう索引に入れているので、
     * 待ちでなくなった・消えた・入っていない台なら、索引から外して捨てる
     */
    public fun onDeferredClaim(claim: Claim) {
        if (!isClaimDeferred || host.isGone || !isEntered || currentIdentity != null) {
            leaveIndex(claim.identity)
            debug { "Dropping a deferred claim of a computer at ${host.position} that is no longer waiting ($claim)" }
            return
        }
        isClaimDeferred = false
        applyClaim(claim)
        offerRestoreAfterClaim()
    }

    private fun cancelDeferredClaim() {
        if (!isClaimDeferred) return
        isClaimDeferred = false
        services.store?.cancelDeferredClaim(this)
    }

    // ---- 取り出しと書き込み（#84） ----

    /**
     * 動いているマシンの写しを取り、世代のファイルの書き込みを予約して書き込みのスレッドに回す（#81・#84）。ID がなければ置き場が振る。
     * 今の ID（[currentIdentity]）があれば、置き場の今の基準からの差分の世代にする（#83）。[identity] は変えない。
     *
     * 取り出さなかったら、理由を分けて返す（#1098）。[CaptureAttempt.Transient] は [CapturePolicy.SKIP_IF_TRANSIENT] でカーネルの判定が
     * TRANSIENT だったときだけ。claim の待ち（#869）・置き場や位置がない・マシンがない・取り出し済み・復元の途中・冷えた起動待ち・
     * CRASHED（#698）・init が保存できない（#1274）は、待っても写せないので [CaptureAttempt.Declined]。自動保存では、総量か空きの上限で
     * 断られると分かっている台も、写さずに [CaptureAttempt.Declined]（#1285。アンロードと停止は、写して書き込みのスレッドの判定に任せる）
     */
    public fun captureAndSubmitAttempt(policy: CapturePolicy): CaptureAttempt<PendingSave> {
        // claim が待っている台は取り出さない（取り出すと置き場が新しい ID を振り、元の ID の状態を失う。#869）
        if (isClaimDeferred) return CaptureAttempt.Declined
        val store = services.store ?: return CaptureAttempt.Declined
        val self = host.position ?: return CaptureAttempt.Declined
        if (policy == CapturePolicy.SKIP_IF_TRANSIENT) {
            val machine = computer.machine ?: return CaptureAttempt.Declined
            store.refusalFor(machine.fairShareGroup)?.let {
                machine.noteSaveRefused(it)
                return CaptureAttempt.Declined
            }
        }
        val capturer = computer.capturer(policy, services.saveConfig.fullSaveRule)
        return store.captureAndSubmitAttempt(currentIdentity, self, capturer, this).map { submitted ->
            pendingSave = submitted.pending
            services.recordSubmit(submitted)
            submitted.pending
        }
    }

    /**
     * 書き込みの完了を受け取る（#84。メインスレッド）。書けた世代を採るかは [adoptsCompletion] で決め、採ったら宿主に未保存の印を付ける
     * （消えた宿主には付けない）。書けなければ [identity] は変えない（前の世代のまま）。
     * 総量か空きの上限で断られたなら（#1285）、理由を台のコンソールに出す（サーバーのログは、置き場が持ち主・ディスクごとにまとめて出す）
     */
    public fun onSaveCompleted(completion: SaveCompletion) {
        var adopted = false
        val result = completion.result
        if (result != null) {
            if (adoptsCompletion(identity, currentIdentity, result.identity)) {
                identity = result.identity
                adopted = true
            }
        } else if (completion.refusal == null) {
            LOG.log(
                System.Logger.Level.WARNING,
                "Failed to save the computer at ${host.position} as ${completion.pending.identity} (keeping the previous generation)",
                completion.error,
            )
        }
        if (result != null || completion.refusal != null) computer.machine?.noteSaveRefused(completion.refusal)
        if (pendingSave === completion.pending) pendingSave = null
        if (adopted && !host.isGone) host.markUnsaved()
    }

    /**
     * アンロード（#84 の規則 4）: 書き込み中の予約の世代を、終わる前に [saved] に載せる。予約がなければ何もしない。
     * 未保存の印は呼び手が付ける（アンロードの途中は、ふつうの印が届かないため）
     *
     * @return 採った
     */
    public fun adoptPendingSave(): Boolean {
        val pending = pendingSave ?: return false
        if (identity == pending.identity) return false
        identity = pending.identity
        return true
    }

    /**
     * 自動保存の書き込みの回数の見積もり（今の ID があって `owner.bin` も書いてあれば 1。ID を振る台と、claim が受け入れた・振った ID で
     * `owner.bin` をまだ書いていない台は、最初の [MachineSaveStore.submit] が `owner.bin` も書くので 2。#585）
     */
    public val plannedWrites: Int
        get() {
            val id = currentIdentity ?: return 2
            return if (services.store?.hasUnwrittenOwner(id.id) == true) 2 else 1
        }

    /**
     * 人が宿主を壊した: このマシンの保存データのディレクトリを消す（ほかの経路で消えた宿主のディレクトリは残る）。
     * 書き込み中なら予約の ID を消す（消すのは書き込みの列の仕事で、書き込みの後に走る。#84 の規則 7）。
     * claim が `owner.bin` の読みを待っている間（#869）は、待ちを「確定したら、自分の ID なら消す」待ちに変える（#1223）。生の ID だけでは
     * 運んだ先や写しのものかもしれないので、その場では消さない。待ちの印を下ろすので、後の [leave] は待ちを取り消さない
     */
    public fun deleteSaves() {
        val store = services.store ?: return
        val id = currentIdentity
        if (id != null) {
            store.delete(id.id)
        } else if (isClaimDeferred) {
            isClaimDeferred = false
            store.deleteWhenClaimed(this)
        }
    }

    /** 新しい走りを始める直前（#1284。[ComputerCase] の `newRunStarting`）: 前の走りの世代を消す仕事を入れる（ID・置き場がなければ何もない） */
    public fun discardPreviousRun() {
        val store = services.store ?: return
        store.beginNewRun(currentIdentity ?: return, host.position ?: return)
    }

    // ---- 復元（#85） ----

    /**
     * 復元の順番が来た。順番待ちでない・宿主が消えていれば何もしない。今の ID（[currentIdentity]。書き込み中なら予約の世代。#575）が
     * `claim` に通っていれば、その世代から戻す（書けなかった世代なら、置き場が直下の世代に落とす。ADR 0084 の規則 9）。
     * ID がない・新しい ID を振ってからまだ 1 つも書いていないなら冷えた起動にする。その ID の書き込みが残っている間は、順番が来ない（#1273）
     */
    public fun startRestore() {
        if (!computer.isRestorePending || host.isGone) return
        // 用意や ComputerCase.startRestore が投げても、表示を RUNNING・順番待ちのまま残さない（#808）。順番待ちのままなら
        // ComputerCase.startRestore の前で投げたので、エラーにして順番待ちを抜ける（電源の状態は残す）。例外はそのまま RestoreQueue に
        // 返し、場所ごとに間引いてログに出させる（#785）
        try {
            val starter = host.prepareRestore()
            val store = services.store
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
            // 知らせは保存元がなければ starter.start の中から同期で届くので、記録を戻すのはその前にする（#1221）
            lastRestoreOutcome = null
            lastColdBootCause = null
            val serial = ++restoreStarts
            // 理由は知らせ（recordRestoreFinished）が INFO で出すので、ここは細部だけを DEBUG に出す（#1221。1 台 1 行に保つ）
            if (source == null) {
                debug { "Cold-booting the computer at ${host.position} ($coldStartCause; id=$id, claim=$lastClaim)" }
            }
            services.recordRestoreStart(source != null)
            starter.start(
                source,
                coldStartCause,
                RestoreReady { machine -> host.connect(machine, source != null) },
                RestoreListener { _, outcome, cause ->
                    noteRestoreOutcome(serial, outcome, cause)
                    services.recordRestoreFinished(this, outcome, cause)
                },
            )
        } finally {
            if (computer.isRestorePending) computer.abandonRestore()
            if (computer.machine == null) host.disconnect()
        }
    }

    /**
     * [serial] 番目に始めた復元の知らせを記録する（#708・#1221）。知らせはマシンを閉じた後も届くので、最後に始めた復元
     * （[restoreStarts]）のものだけを記録し、取り消した前の復元の遅れた知らせでは上書きしない。テストが直接呼んで確かめる
     */
    public fun noteRestoreOutcome(serial: Int, outcome: RestoreOutcome, cause: ColdBootCause?) {
        if (serial != restoreStarts) return
        lastRestoreOutcome = outcome
        lastColdBootCause = cause
    }

    override fun toString(): String = "MachineResidence(${host.position}, $currentIdentity, $computer)"

    private companion object {
        val LOG: System.Logger = System.getLogger("kibicomputers.persist")

        fun debug(message: () -> String): Unit = LOG.log(System.Logger.Level.DEBUG, java.util.function.Supplier { message() })
    }
}
