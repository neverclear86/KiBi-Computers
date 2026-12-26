package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.core.KiBiComputers
import pro.ikili.kibicomputers.core.machine.MachineManager
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import java.util.function.Consumer
import java.util.function.Supplier

/** 外れる台のセーブデータに、未保存の印を付ける口（#1288）。付け方はアンロードと降格で違うので、呼び手が渡す */
@ApiStatus.Internal
public fun interface UnsavedMark {
    public fun mark()
}

/**
 * サーバーの全台の保存の進行役（#1288）: 書き込みの完了の配り、復元の順番待ち、後で付ける印、自動保存の周期、
 * アンロード・降格・停止の取り出し。1 台の状態は [MachineResidence] が、宿主の都合は [ResidenceHost] が持つ。
 * 状態ごとの振る舞いは `docs/design/persistence.md`、規則の番号は ADR 0084。
 *
 * 守る順序:
 * 1. 完了と claim の確定を、復元の順番待ちより先に配る（[tick]）
 * 2. アンロードは、書き終わりを待たずに予約の世代を載せる（[unload]。規則 4）。降格と停止は完了を待つ（規則 3・5）
 * 3. 止まった台のそろえは、取り出しの前と後の 2 回（#698）
 * 4. [markUnsavedLater] の予約は、[untrack] が捨てる前に印にする（#762）
 * 5. アンロードと降格のそろえでは、宿主の変更の知らせを出さない（[ResidenceHost.settleStoppedQuietly]）
 *
 * 台ごとの処理が例外を投げても、ほかの台は続ける（`Error` は捕まえない）。
 *
 * スレッド: メインスレッドだけで使う。
 *
 * @property stats 数え口
 * @param currentStore 動いているサーバーの置き場。サーバーごとに作り直すので、毎回引く
 */
@ApiStatus.Internal
public class MachineResidences internal constructor(
    public val stats: ResidenceStats,
    private val currentStore: Supplier<MachineSaveStore?>,
    private val nanoTime: () -> Long,
    private val parkNanos: (Long) -> Unit,
) : ResidenceServices {
    public constructor(stats: ResidenceStats, currentStore: Supplier<MachineSaveStore?>) :
        this(stats, currentStore, System::nanoTime, LockSupport::parkNanos)

    override val store: MachineSaveStore? get() = currentStore.get()

    /** 待機点保存の設定。替えると次の tick から効く（自動保存の周期の途中でも、列と数え口は残す） */
    override var saveConfig: MachineSaveConfig = MachineSaveConfig.DEFAULT
        set(value) {
            field = value
            rotation.reconfigure(value)
        }

    /** 自動保存を回すか */
    public var autosaveEnabled: Boolean = true

    /** 世界に入っている台（入った順） */
    private val tracked = LinkedHashSet<MachineResidence>()

    /** 次の [flushMarks] で未保存の印を付ける台 */
    private val markLater = LinkedHashSet<MachineResidence>()

    private val rotation = AutosaveRotation<MachineResidence>(saveConfig)

    // ログに出す台の書き方: ディメンション・位置・ID（#785）
    private val restoreQueue = RestoreQueue<MachineResidence>({ it.host.noticeWaitingForSave() }) {
        "${it.host.position ?: "位置不明"} id=${it.currentIdentity?.id ?: "なし"}"
    }

    /** 自動保存の周期を数える tick */
    private var autosaveTicks = 0L

    /** 冷えた起動のログの出し方（MOD のバージョン違いの要約は、サーバーの起動ごとに1回。#88） */
    private var coldBootLog = ColdBootLog()

    /** 待機点を待った時間の合計。アンロードと降格は、同じ tick の全部で [tickWait] を共有する */
    private class WaitTally {
        var nanos = 0L
    }

    private val tickWait = WaitTally()

    /** 取り出した後、2 回目のそろえの前に、取り出しにかけた台を渡す（テスト用。待ち・取り出しの間に止まる台を作る。#698） */
    public var afterCaptureForTest: Consumer<List<MachineResidence>>? = null

    /** すべて忘れる（サーバーの起動の前と、止まった後） */
    public fun clear() {
        tracked.clear()
        markLater.clear()
        rotation.clear()
        restoreQueue.clear()
        autosaveTicks = 0
        coldBootLog = ColdBootLog()
        tickWait.nanos = 0
    }

    // ---- 台の出入り ----

    /** [residence] の宿主が世界に入った（[MachineResidence.enter] の前に呼ぶ） */
    public fun track(residence: MachineResidence) {
        tracked += residence
    }

    /** [residence] の宿主が世界から外れた。印の予約・自動保存・復元の順番待ちからも外す（止めていれば、ここで続ける） */
    public fun untrack(residence: MachineResidence) {
        tracked -= residence
        markLater -= residence
        rotation.remove(residence)?.close()
        restoreQueue.remove(residence)
    }

    /** 世界に入っている台（写し） */
    public fun tracked(): List<MachineResidence> = tracked.toList()

    override fun offerRestore(residence: MachineResidence): Unit = restoreQueue.offer(residence, residence.currentIdentity?.id, nanoTime())

    override fun cancelRestore(residence: MachineResidence) {
        restoreQueue.remove(residence)
    }

    /**
     * 降格した [residence] を、また動かしてよくなった（#85）。電源が入っていてマシンがなければ、復元の順番待ちに入れる。
     * まだ [MachineResidence.enter] の済んでいない台（#653）と、claim が待っている台（#869）は何もしない: ID が決まる前に順番が来ると
     * 冷えた起動になる。それぞれ、入ったとき・確定したときに順番待ちに入る
     */
    public fun promote(residence: MachineResidence) {
        if (residence.host.isGone || !residence.isEntered || residence.isClaimDeferred) return
        if (residence.computer.beginRestore()) offerRestore(residence)
    }

    /** [residence] が復元の順番待ちに積まれている */
    public fun isRestoreQueued(residence: MachineResidence): Boolean = residence in restoreQueue

    /** 復元の順番待ちの台数 */
    public val pendingRestores: Int get() = restoreQueue.size

    override fun recordSubmit(submitted: CaptureSubmitResult): Unit = stats.recordSubmit(submitted, store)

    override fun recordRestoreStart(fromSave: Boolean): Unit = stats.recordRestoreStart(fromSave)

    override fun recordRestoreFinished(residence: MachineResidence, outcome: RestoreOutcome, cause: ColdBootCause?) {
        stats.recordRestoreFinished(outcome, cause)
        if (outcome != RestoreOutcome.COLD_BOOT) return
        val at = residence.host.position
        val kind = coldBootLog.classify(cause)
        if (kind == ColdBootLog.Kind.EACH) {
            LOG.log(System.Logger.Level.INFO, "Could not restore the computer at $at ($cause); cold-booting")
            return
        }
        if (kind == ColdBootLog.Kind.SUMMARY) {
            LOG.log(
                System.Logger.Level.INFO,
                if (cause == ColdBootCause.OVER_LIMIT) {
                    // コンフィグ・部品で上限（プロセスの数・RAM）を下げた後（#719）
                    "Some computer saves do not fit the current limits (processes or RAM were lowered); " +
                        "those computers will cold-boot instead of being restored"
                } else {
                    "Computer saves were written by a different version of ${KiBiComputers.MOD_ID}; " +
                        "running computers will cold-boot instead of being restored"
                },
            )
        }
        LOG.log(System.Logger.Level.DEBUG, Supplier { "Cold-booting the computer at $at ($cause)" })
    }

    // ---- 後で付ける印（#762） ----

    override fun markUnsavedLater(residence: MachineResidence) {
        markLater += residence
    }

    /** [residence] が [markUnsavedLater] の印を待っているか */
    public fun isMarkedLater(residence: MachineResidence): Boolean = residence in markLater

    /** [markUnsavedLater] で予約した印を、今すぐ付ける。消えた宿主は飛ばす。見るのは予約した台だけ（全台はなめない） */
    public fun flushMarks() {
        if (markLater.isEmpty()) return
        val list = markLater.toList()
        markLater.clear()
        forEachIsolated("mark as unsaved", list) { if (!it.host.isGone) it.host.markUnsaved() }
    }

    // ---- tick ----

    /**
     * 毎 tick の始め: 完了 → claim の確定 → マシンの tick → 復元の順番待ち → 予約した印 → 自動保存。
     * 完了を先に配るのは、書けなかった ID を外したこと（規則 7b）と進んだ世代を、確定と復元が見るため。確定が復元と印より先なのは、
     * そこで積んだ台と予約した印をこの tick のうちに流すため（#869）。
     * [manager] がなければ（サーバーが動いていない）、マシンの tick・復元・自動保存はしない
     */
    public fun tick(manager: MachineManager<*>?) {
        val t0 = nanoTime()
        processCompletions()
        processDeferredClaims()
        val t1 = nanoTime()
        manager?.tick()
        val t2 = nanoTime()
        stats.completionTickNanos += t1 - t0
        stats.managerTickNanos += t2 - t1
        if (manager != null) restoreQueue.tick(nanoTime(), store, saveConfig, MachineResidence::startRestore)
        tickWait.nanos = 0
        flushMarks()
        val t3 = nanoTime()
        if (manager != null && autosaveEnabled) autosaveTick()
        stats.autosaveTickNanos += nanoTime() - t3
    }

    /**
     * 書き込みのスレッドで終わった書き込みを受け取り、台に返す（毎 tick の始めと [drainSaves]）。消えた宿主の台への完了は数える。
     * 置き場は完了を 1 度しか返さないので、1 件が投げても残りを配る
     */
    public fun processCompletions() {
        val store = store ?: return
        forEachIsolated("hand over a finished save of", store.pollCompleted()) { completion ->
            stats.completionsReceived++
            stats.recordCompletion(completion)
            val residence = completion.pending.tag as? MachineResidence
            if (residence != null) {
                residence.onSaveCompleted(completion)
                if (residence.host.isGone) stats.completionsForGone++
            }
        }
    }

    /** 読みを待っていた claim のうち、確定したものを台に返す（#869。[processCompletions] の後に呼ぶ） */
    private fun processDeferredClaims() {
        val store = store ?: return
        forEachIsolated("hand over the claim of", store.pollDeferredClaims()) { (it.key as? MachineResidence)?.onDeferredClaim(it.claim) }
    }

    // ---- 自動保存 ----

    private fun autosaveTick() {
        autosaveTicks++
        val period = saveConfig.autosavePeriodTicks
        if (autosaveTicks % period == 0L) {
            if (!rotation.isCycleDone) LOG.log(System.Logger.Level.WARNING, "Autosave of computers did not finish within $period ticks")
            rotation.startCycle(autosaveCandidates())
            stats.autosaveCycleStarts++
        }
        if (rotation.isCycleDone) return
        rotation.tick(autosaveTarget)
        stats.autosaveMaxTickWrites = maxOf(stats.autosaveMaxTickWrites, rotation.lastTickWrites)
        if (rotation.isCycleDone) {
            stats.autosaveWritten += rotation.writtenInCycle
            stats.autosaveSkipped += rotation.skippedInCycle
            stats.autosaveCycleTicks += rotation.cycleTicks
        }
    }

    /** 取り出せる台: マシンがあり、復元の途中でない（セーブデータは前の世代を指したまま。戻し終わるまで保存しない。#85） */
    private fun isRunning(residence: MachineResidence) = residence.computer.machine != null && !residence.computer.isRestoring

    /** 自動保存の周期に入れる台 */
    public fun autosaveCandidates(): List<MachineResidence> = tracked.filter(::isRunning)

    /** 自動保存の列が使っている設定（テスト用）。いつも [saveConfig] と同じになる */
    public val rotationConfig: MachineSaveConfig get() = rotation.config

    /** 自動保存の周期が終わっている（負荷試験用） */
    public val isAutosaveCycleDone: Boolean get() = rotation.isCycleDone

    /**
     * 自動保存の周期を、[only] の台だけで今すぐ1つ始める（負荷試験用。本番では呼ばない。周期の数え方は変えない。#749）。
     * [only] にない台の前の周期からの持ち越しは捨てられる（[AutosaveRotation.startCycle]）
     */
    public fun startAutosaveCycle(only: Set<MachineResidence>): Unit = rotation.startCycle(autosaveCandidates().filter { it in only })

    /**
     * 自動保存の周期の数え口を、[ticksUntilCycle] tick 後の [tick] に周期が来るように合わせる（負荷試験用。#834。本番では呼ばない）。
     * 1 は次の tick。[MachineSaveConfig.autosavePeriodTicks] より小さくする
     */
    public fun alignAutosaveCounter(ticksUntilCycle: Long) {
        val period = saveConfig.autosavePeriodTicks
        require(ticksUntilCycle in 1 until period) { "ticksUntilCycle must be in 1 until $period: $ticksUntilCycle" }
        autosaveTicks = period - ticksUntilCycle
    }

    /** 自動保存で台を止めて書く相手（#81） */
    public val autosaveTarget: AutosaveTarget<MachineResidence> = object : AutosaveTarget<MachineResidence> {
        override fun quiesce(machine: MachineResidence): QuiesceHandle? = if (machine.host.isGone) null else machine.computer.machine?.quiesce()

        override fun plannedWrites(machine: MachineResidence): Int = machine.plannedWrites

        override fun writeIfReady(machine: MachineResidence, handle: QuiesceHandle): Int =
            writeIfReady(handle) { machine.captureAndSubmitAttempt(CapturePolicy.SKIP_IF_TRANSIENT).map { it.writes } }
    }

    /**
     * [AutosaveTarget.writeIfReady] の中身。[capture] は1回の取り出し。本番は `captureAndSubmitAttempt(SKIP_IF_TRANSIENT)` で、
     * GameTest が、取り出せると見た後の一瞬の TRANSIENT（#1020）に当たった形に差し替える（#1035）
     */
    public fun writeIfReady(handle: QuiesceHandle, capture: AutosaveCapture.Capture): Int {
        if (!handle.readiness.isCapturable) return AutosaveTarget.NOT_READY
        // 書き込み待ちの上限（#84）: 台ごとに、取り出しの直前に見る。余地がなければ、この台と後ろの台は次の tick
        if (store?.hasCapacity == false) {
            stats.autosaveNoCapacity++
            return AutosaveTarget.NO_CAPACITY
        }
        val start = nanoTime()
        return try {
            // 世代は、書き終わった完了を受け取ったときに進める（規則 2）。断った理由は取り出しの結果で分ける（#1098）
            val writes = AutosaveCapture.writeOrNotReady(capture)
            if (writes == AutosaveTarget.NOT_READY) stats.autosaveTransientRetries++
            writes
        } finally {
            stats.autosaveWriteNanos += nanoTime() - start
        }
    }

    // ---- アンロード・降格 ----

    /**
     * [leaving] の宿主がアンロードされる: 取り出して書き込みに回し、書き終わりを待たずに予約の世代を載せる（規則 4。続く宿主の保存が書く。
     * 書き込み中だった自動保存の予約も同じ）。[mark] は続く保存に書かせる印
     */
    public fun unload(leaving: List<MachineResidence>, mark: UnsavedMark) {
        saveLeaving(leaving, mark)
        forEachIsolated("adopt the pending save of", leaving) { if (it.adoptPendingSave()) mark.mark() }
    }

    /**
     * [leaving] の宿主が、メモリに残ったまま動かしてはいけなくなる（#545）: 取り出して書き込みに回す。世代は、書き終わった完了を
     * 受け取ってから進める（規則 5）。マシンを外すのは、この後に呼び手がする
     */
    public fun demote(leaving: List<MachineResidence>, mark: UnsavedMark): Unit = saveLeaving(leaving, mark)

    /** アンロードと降格の、世代の載せ方のほかの部分。待機点の待ちは、同じ tick の全部で [MachineSaveConfig.unloadWaitBudgetMillis] まで */
    private fun saveLeaving(leaving: List<MachineResidence>, mark: UnsavedMark) {
        val store = store ?: return
        // 止まった台は電源を切ってから書く（宿主の変更の知らせは出さず、変わったら印を付ける。#698）
        val settle = { residence: MachineResidence -> if (residence.host.settleStoppedQuietly()) mark.mark() }
        val targets = ArrayList<MachineResidence>()
        forEachIsolated("prepare the save of", leaving) { residence ->
            // まだ流れていない印の予約は、ここで付ける（この後の untrack が予約を捨てるため。#762）
            if (markLater.remove(residence)) mark.mark()
            settle(residence)
            when {
                !isRunning(residence) -> {}
                // 停止の手順で取り出し済み: ディスクの宿主がまだ古い世代を指していれば、保存させる
                residence.computer.isCaptured -> if (isMarkBehind(store, residence)) mark.mark()
                else -> targets += residence
            }
        }
        if (targets.isEmpty()) return
        for (pending in capture(targets, saveConfig.unloadWaitBudgetMillis, tickWait, settle)) {
            stats.unloadCaptures++
            stats.unloadWrites += pending.writes
        }
    }

    /** 宿主のセーブデータの、最後に保存した世代が、確定した世代と違う */
    private fun isMarkBehind(store: MachineSaveStore, residence: MachineResidence): Boolean {
        val id = residence.identity ?: return false
        val marked = store.chunkGeneration(id.id)
        return !marked.isPresent || marked.asLong != id.generation
    }

    /**
     * 取り出しの共通の手順: 止める → 待つ → 台ごとに書き込み待ちの上限を確かめて取り出し、書き込みに回す → もう一度そろえる。
     * 1 回目のそろえと、取り出す台の選び方は呼び手がする
     *
     * @param waitMillis 待機点を待つ上限。[waited] に積んだ時間を引く
     * @param settle 止まった台のそろえ。待ち・取り出しの間に止まった台も、電源を切った状態で書く（#698）
     * @return 書き込みに回した予約
     */
    private fun capture(targets: List<MachineResidence>, waitMillis: Long, waited: WaitTally, settle: (MachineResidence) -> Unit): List<PendingSave> {
        forEachIsolated("quiesce", targets) {
            // 自動保存で止めていた台は引き継ぐ（止め直してから、自動保存の印を返す。逆にすると一瞬動く）
            it.computer.prepareUnload()
            rotation.remove(it)?.close()
        }
        val budget = TimeUnit.MILLISECONDS.toNanos(waitMillis)
        val start = nanoTime()
        while (waited.nanos + (nanoTime() - start) < budget && anySettling(targets)) parkNanos(WAIT_STEP_NANOS)
        waited.nanos += nanoTime() - start

        val submitted = ArrayList<PendingSave>()
        val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(saveConfig.writerFlushMillis)
        // 期限は全台で共有し、一度過ぎたら残りは待たずに回す
        var waiting = true
        forEachIsolated("save", targets) { residence ->
            store?.let { if (waiting) waiting = awaitCapacity(it, deadline) else stats.capacityChecks++ }
            residence.captureAndSubmitAttempt(CapturePolicy.KILL_TRANSIENT).valueOrNull?.let { submitted += it }
        }
        afterCaptureForTest?.accept(targets)
        forEachIsolated("settle", targets, settle)
        return submitted
    }

    /**
     * [residences] に、待てば保存の判定が READY に近づく台があるか。再起動の通知を積んだ後の台（#635）は、メインスレッドで待っても
     * 解けないので数えない
     */
    public fun anySettling(residences: List<MachineResidence>): Boolean = residences.any { it.computer.isSettlingForSave }

    /** 書き込み待ちの上限に余地ができるまで、[deadline] まで待つ（#84）。過ぎたら `false` */
    private fun awaitCapacity(store: MachineSaveStore, deadline: Long): Boolean {
        stats.capacityChecks++
        if (store.hasCapacity) return true
        stats.capacityWaits++
        val start = nanoTime()
        val ok = try {
            store.awaitCapacity(TimeUnit.NANOSECONDS.toMillis((deadline - start).coerceAtLeast(0)))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        stats.capacityWaitNanos += nanoTime() - start
        if (!ok) {
            stats.capacityTimeouts++
            LOG.log(
                System.Logger.Level.WARNING,
                "Pending computer saves stayed over ${store.maxPendingBytes} bytes for ${saveConfig.writerFlushMillis} ms; " +
                    "queueing the rest without waiting",
            )
        }
        return ok
    }

    // ---- 停止 ----

    /**
     * サーバーの停止（宿主の最後の保存の前）: 予約した印を付ける → 全台を保存する（[saveForStop]）→ [drainUnloads]（溜まったアンロードを
     * 流す。流れた [unload] は、取り出し済みの台の印を見るだけ）。前の段が投げても、次の段へ進む（#1288）。
     * 印を先に付けるのは、読み込んだ直後の tick に止まると [tick] で流れず、取り出さない台の claim の値が書かれないため（#762）
     */
    public fun stop(drainUnloads: Runnable) {
        stage("mark computers as unsaved") { flushMarks() }
        stage("save computers") { saveForStop(tracked()) }
        stage("run the queued unloads") { drainUnloads.run() }
    }

    private inline fun stage(what: String, action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            LOG.log(System.Logger.Level.ERROR, "Failed to $what before the server stop", e)
        }
    }

    /**
     * [targets] を止めて取り出し（待機点の待ちは全体で [MachineSaveConfig.stopQuiesceMillis] まで）、書き終わるのを待って、
     * 世代を進めて印を付ける（規則 3・5）。取り出した後に状態が進まないように、止めたままにする
     *
     * @return 書き込みに回した台の数
     */
    public fun saveForStop(targets: List<MachineResidence>): Int {
        rotation.clear()
        val present = targets.filter { !it.host.isGone }
        // 止まった台の知らせはもう届かないので、ここで電源を切る（#698）
        forEachIsolated("settle", present) { it.host.settleStoppedForStop() }
        val running = present.filter(::isRunning)
        try {
            val saved = capture(running, saveConfig.stopQuiesceMillis, WaitTally()) { it.host.settleStoppedForStop() }.size
            if (running.isNotEmpty()) LOG.log(System.Logger.Level.INFO, "Queued the saves of $saved of ${running.size} running computers")
            return saved
        } finally {
            drainSaves()
        }
    }

    /**
     * 書き込みのスレッドが空になるまで待ち（上限 [MachineSaveConfig.writerFlushMillis]）、終わった書き込みを台に返す
     *
     * @return 上限までに空になった
     */
    public fun drainSaves(): Boolean {
        val store = store ?: return true
        val timeout = saveConfig.writerFlushMillis
        val flushed = try {
            store.flush(timeout)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!flushed) LOG.log(System.Logger.Level.WARNING, "Computer saves did not finish within $timeout ms")
        processCompletions()
        return flushed
    }

    /** [items] に順に [action] をする。例外を投げたものは飛ばして残りを続け、最後にまとめて 1 回だけログに出す（`Error` は捕まえない） */
    private inline fun <T> forEachIsolated(what: String, items: List<T>, action: (T) -> Unit) {
        var failures = 0
        var first: Exception? = null
        var firstItem: T? = null
        for (item in items) {
            try {
                action(item)
            } catch (e: Exception) {
                if (e is InterruptedException) Thread.currentThread().interrupt()
                if (failures++ == 0) {
                    first = e
                    firstItem = item
                }
            }
        }
        if (first != null) LOG.log(System.Logger.Level.ERROR, "Failed to $what $failures computers (first: ${describe(firstItem)})", first)
    }

    /** ログに出す書き方。例外を投げた台は、位置を聞いても投げることがある */
    private fun describe(item: Any?): String = try {
        item.toString()
    } catch (e: Exception) {
        "unknown"
    }

    override fun toString(): String = "MachineResidences(tracked=${tracked.size}, restores=${restoreQueue.size}, $rotation)"

    private companion object {
        val LOG: System.Logger = System.getLogger("kibicomputers.persist")

        /** 待機点を待つ間の1回の待ち */
        val WAIT_STEP_NANOS = TimeUnit.MICROSECONDS.toNanos(200)
    }
}
