package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.MachineConfig
import pro.ikili.kibicomputers.core.kernel.failOnInterrupt
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.function.Consumer

/**
 * 全台の保存の進行役（[MachineResidences]。#1288）の順序と、途中で例外が出たときの続き方。待ちの時計は手で進める。
 * マスの ID は `docs/design/persistence.md`
 */
@Timeout(10, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
class MachineResidencesTest : ResidenceTestBase() {
    private var now = 0L
    private var parked = 0L
    private val stats = ResidenceStats()
    private val residences = MachineResidences(stats, { currentStore }, { now }) {
        now += it
        parked += it
    }
    override val services: ResidenceServices get() = residences

    override fun receive() = residences.processCompletions()

    /** 宿主のセーブデータに付いた印の数 */
    private var marked = 0
    private val mark = UnsavedMark { marked++ }

    /** 世界に入って待機点で眠っている台 */
    private fun running(at: MachineOwner = p): Rig = Rig(at).also {
        enter(it)
        it.powerOn()
    }

    private fun enter(rig: Rig) {
        residences.track(rig.residence)
        rig.residence.enter()
    }

    /** 起動が終わらない台（待てば READY に近づくと答え続ける） */
    private fun booting(at: MachineOwner): Rig = Rig(at).also {
        enter(it)
        it.case.turnOn(manager, at, ALL_PARTS, true, MachineConfig.DEFAULT, environment)
        assertTrue(it.case.machine!!.boot(boot))
        assertTrue(it.case.isSettlingForSave)
    }

    // ---- 1. 完了と claim の確定は、復元の順番待ちより先 ----

    @Test
    fun `書き込みの完了を配ってから、復元を始める（E09→E21）`() {
        openStore()
        val a = running()
        residences.demote(listOf(a.residence), mark)
        a.case.chunkUnloaded()
        val pending = a.residence.pendingSave!!
        jobs.runAll()
        residences.promote(a.residence)
        assertTrue(residences.isRestoreQueued(a.residence))

        var seen: Pair<MachineIdentity?, PendingSave?>? = null
        a.onPrepare = { seen = a.residence.identity to a.residence.pendingSave }
        residences.tick(manager)
        assertEquals(pending.identity to null, seen, "復元の用意のときには、完了を受け取っている")
        assertEquals(1, a.host.marks)
        assertEquals(1, a.residence.restoreStarts)
    }

    @Test
    fun `claimの確定で積んだ台と予約した印は、同じtickのうちに流す（E05）`() {
        val id = unreadId(q)
        val a = Rig(p)
        a.load(id.toString(), 0, 0, poweredOn = true)
        enter(a)
        assertTrue(a.residence.isClaimDeferred)
        residences.promote(a.residence)
        assertFalse(residences.isRestoreQueued(a.residence), "確定するまでは積まない")
        jobs.runAll()
        residences.tick(manager)
        assertEquals(ClaimResult.TAKEN_OVER, a.residence.lastClaim)
        assertEquals(1, a.residence.restoreStarts)
        assertEquals(1, a.host.marks)
        assertEquals(0, residences.pendingRestores)
    }

    @Test
    fun `入る前の台は、動かしてよくなっても順番待ちに入れない（E03）`() {
        openStore()
        val a = Rig(p)
        a.load(null, null, null, poweredOn = true)
        residences.promote(a.residence)
        assertFalse(residences.isRestoreQueued(a.residence))
        enter(a)
        assertTrue(residences.isRestoreQueued(a.residence))
        residences.untrack(a.residence)
        assertFalse(residences.isRestoreQueued(a.residence))
    }

    // ---- 2. アンロードだけが、予約の世代をすぐ載せる ----

    @Test
    fun `アンロードは書き終わる前に予約の世代を載せる（S09×E01）`() {
        openStore()
        val a = running()
        residences.unload(listOf(a.residence), mark)
        assertEquals(1, a.residence.saved.generation)
        assertEquals(1, marked)
        assertEquals(1L to 2L, stats.unloadCaptures to stats.unloadWrites)
        assertEquals(0 to 0, a.host.marks to a.host.stopSettles)
    }

    @Test
    fun `降格は書き終わった完了を受け取ってから世代を進める（S09×E02）`() {
        openStore()
        val a = running()
        residences.demote(listOf(a.residence), mark)
        a.case.chunkUnloaded()
        assertNull(a.residence.saved.generation)
        assertEquals(0, marked)
        jobs.runAll()
        residences.tick(manager)
        assertEquals(1, a.residence.saved.generation)
        assertEquals(1, a.host.marks)
        assertEquals(0, a.host.stopSettles)
    }

    @Test
    fun `停止は書き終わるのを待って世代を進め、止めたままにする（S09×E06）。後のアンロードは取り直さない（E07）`() {
        openStore()
        val a = running()
        var drained = 0
        residences.stop {
            drained++
            assertEquals(1, a.residence.saved.generation, "溜まったアンロードを流す前に書き終える")
            residences.unload(listOf(a.residence), mark)
        }
        assertEquals(1, drained)
        assertEquals(1, a.host.marks)
        assertTrue(a.case.isCaptured)
        assertEquals(0, stats.unloadCaptures)
        assertEquals(1, marked, "宿主の保存がまだなので、書かせる")
        currentStore!!.markChunkGeneration(a.residence.identity!!.id, 1, p)
        residences.unload(listOf(a.residence), mark)
        assertEquals(1, marked)
    }

    // ---- 3. 止まった台は、取り出しの前と後にそろえる ----

    @Test
    fun `取り出しの前に止まった台は、写さずに電源を切る（S11×E01・E02・E06）`() {
        openStore()
        for ((index, save) in savePaths().withIndex()) {
            val a = running(p.copy(x = index))
            a.case.machine!!.stop()
            assertTrue(a.case.poweredOn)
            marked = 0
            save(a)
            assertFalse(a.case.poweredOn)
            assertNull(a.residence.currentIdentity, "写していない")
            assertEquals(1, marked + a.host.marks)
        }
    }

    @Test
    fun `取り出しの間に止まった台も、電源を切った状態で書く（S11×E01・E02・E06）`() {
        openStore()
        residences.afterCaptureForTest = Consumer { targets -> for (r in targets) r.computer.machine!!.stop() }
        for ((index, save) in savePaths().withIndex()) {
            val a = running(p.copy(x = index))
            marked = 0
            save(a)
            assertFalse(a.case.poweredOn)
            assertTrue(a.residence.currentIdentity != null, "写した")
            assertTrue(marked + a.host.marks > 0)
        }
    }

    /** アンロード・降格・停止 */
    private fun savePaths(): List<(Rig) -> Unit> = listOf(
        { residences.unload(listOf(it.residence), mark) },
        { residences.demote(listOf(it.residence), mark) },
        { residences.saveForStop(listOf(it.residence)) },
    )

    // ---- 4. 印の予約は、捨てる前に付ける ----

    @Test
    fun `流れていない印の予約は、アンロードと降格が付けてから外す（#762）`() {
        openStore()
        val a = Rig(p)
        enter(a)
        for (save in savePaths().take(2)) {
            marked = 0
            residences.markUnsavedLater(a.residence)
            save(a)
            assertEquals(1, marked)
            assertFalse(residences.isMarkedLater(a.residence))
        }
        residences.untrack(a.residence)
        residences.flushMarks()
        assertEquals(0, a.host.marks)
    }

    // ---- 5. アンロードと降格は、宿主の変更の知らせを出さない ----

    @Test
    fun `そろえで変更の知らせを出すのは停止だけ（#698）`() {
        openStore()
        val a = running()
        residences.unload(listOf(a.residence), mark)
        residences.demote(listOf(a.residence), mark)
        assertEquals(0, a.host.stopSettles)
        residences.saveForStop(listOf(a.residence))
        assertEquals(2, a.host.stopSettles)
    }

    // ---- 停止の 3 段と、台ごとの例外（#1288） ----

    @Test
    fun `列がなくても、停止の保存は終わる`() {
        openStore()
        val a = running()
        residences.stop { assertTrue(TaskQueueDrain.drain(null, Long.MIN_VALUE) { error("進める仕事はない") }) }
        assertEquals(1, a.residence.identity?.generation)
    }

    @Test
    fun `停止の前の段が投げても、次の段へ進む`() {
        openStore()
        val a = running()
        val b = running(q)
        val broken = Rig(p.copy(x = 32))
        enter(broken)
        broken.host.failMark = IllegalStateException("印を流す段")
        residences.markUnsavedLater(broken.residence)
        residences.markUnsavedLater(b.residence)
        residences.afterCaptureForTest = Consumer { throw IllegalStateException("保存の段") }
        var drained = 0
        residences.stop {
            drained++
            throw IllegalStateException("列を流す段")
        }
        assertEquals(1, drained)
        for (rig in listOf(a, b)) assertEquals(1, rig.residence.identity?.generation, "書いた分は受け取っている")
        assertEquals(2, b.host.marks, "予約した印と、世代の印")
    }

    @Test
    fun `停止の途中のErrorは捕まえない`() {
        openStore()
        assertThrows<LinkageError> { residences.stop { throw LinkageError() } }
    }

    @Test
    fun `1台の取り出しが投げても、残りの台を書く`() {
        for (path in savePaths().indices) {
            openStore()
            val a = running(p.copy(x = path))
            val b = running(q.copy(x = 16 + path))
            a.host.failPosition = IllegalStateException("位置")
            val both = listOf(a.residence, b.residence)
            when (path) {
                0 -> residences.unload(both, mark)
                1 -> residences.demote(both, mark)
                else -> residences.saveForStop(both)
            }
            jobs.runAll()
            receive()
            assertNull(a.residence.currentIdentity)
            assertEquals(1, b.residence.identity?.generation)
            a.host.failPosition = null
        }
    }

    @Test
    fun `1件の完了が投げても、残りの完了を配る`() {
        openStore()
        val a = running()
        val b = running(q)
        a.save()
        b.save()
        a.host.failMark = IllegalStateException("印")
        jobs.runAll()
        residences.tick(manager)
        assertEquals(2, stats.completionsReceived)
        assertEquals(1, b.residence.identity?.generation)
        assertEquals(1, b.host.marks)
        assertNull(a.residence.pendingSave)
    }

    @Test
    fun `1件のclaimの確定の配りが投げても、残りを配る`() {
        val first = unreadId(p)
        val second = unreadId(q)
        val (a, b) = listOf(p to first, q to second).map { (at, id) ->
            Rig(at).also {
                it.load(id.toString(), 0, 0, poweredOn = true)
                enter(it)
                assertTrue(it.residence.isClaimDeferred)
            }
        }
        a.host.failMayRun = IllegalStateException("動かしてよいか")
        jobs.runAll()
        residences.tick(manager)
        assertEquals(0, a.residence.restoreStarts)
        assertEquals(ClaimResult.KEPT, b.residence.lastClaim)
        assertEquals(1, b.residence.restoreStarts)
    }

    @Test
    fun `自動保存で1台の取り出しが投げても、残りの台を書き、投げた台は次の周期に書く（S09×E08）`() {
        openStore()
        residences.saveConfig = MachineSaveConfig(autosaveQuiesceTicks = Int.MAX_VALUE)
        val a = running()
        val b = running(q)
        a.host.failPosition = IllegalStateException("位置")

        fun cycle() {
            residences.alignAutosaveCounter(1)
            residences.tick(manager)
            while (!residences.isAutosaveCycleDone) {
                residences.tick(manager)
                failOnInterrupt({ "周期が終わらない" }) { Thread.sleep(1) }
            }
            jobs.runAll()
            residences.tick(manager)
        }
        cycle()
        assertEquals(1L to 1L, stats.autosaveWritten to stats.autosaveSkipped)
        assertNull(a.residence.currentIdentity)
        assertEquals(1, b.residence.identity?.generation)

        a.host.failPosition = null
        cycle()
        assertEquals(1, a.residence.identity?.generation)
    }

    // ---- 待ちの予算 ----

    @Test
    fun `同じtickのアンロードと降格は、待ちの予算を分け合う（S08×E01・E02）`() {
        openStore()
        bootGate = CountDownLatch(1)
        residences.saveConfig = MachineSaveConfig(unloadWaitBudgetMillis = 50, stopQuiesceMillis = 500)
        val rigs = (0 until 4).map { booting(p.copy(x = it)) }
        residences.unload(listOf(rigs[0].residence), mark)
        assertEquals(TimeUnit.MILLISECONDS.toNanos(50), parked)
        residences.demote(listOf(rigs[1].residence), mark)
        assertEquals(TimeUnit.MILLISECONDS.toNanos(50), parked, "使い切ったら待たない")
        assertEquals(2, stats.unloadCaptures, "待ちきれなくても写す")

        residences.tick(null)
        residences.unload(listOf(rigs[2].residence), mark)
        assertEquals(TimeUnit.MILLISECONDS.toNanos(100), parked, "次の tick はまた待てる")
        residences.saveForStop(listOf(rigs[3].residence))
        assertEquals(TimeUnit.MILLISECONDS.toNanos(600), parked, "停止は別の上限")
    }

    @Test
    fun `書き込み待ちの上限の期限を過ぎたら、残りの台は待たずに回す`() {
        openStore().maxPendingBytes = 1
        residences.saveConfig = MachineSaveConfig(writerFlushMillis = 0)
        val rigs = (0 until 3).map { running(p.copy(x = it)) }
        residences.demote(rigs.map { it.residence }, mark)
        assertEquals(3L to 3L, stats.unloadCaptures to stats.capacityChecks)
        assertEquals(1L to 1L, stats.capacityWaits to stats.capacityTimeouts)
    }

    // ---- 自動保存 ----

    @Test
    fun `周期が来たら動いている台だけを書き、完了で世代を進める（S09×E08）`() {
        openStore()
        // 止めた後の一瞬の TRANSIENT（#1020）で飛ばさないように、待つ tick に上限を置かない
        residences.saveConfig = MachineSaveConfig(autosaveQuiesceTicks = Int.MAX_VALUE)
        val a = running()
        val off = Rig(q)
        enter(off)
        assertEquals(listOf(a.residence), residences.autosaveCandidates())
        residences.alignAutosaveCounter(2)
        residences.tick(manager)
        assertTrue(residences.isAutosaveCycleDone)
        residences.tick(manager)
        assertEquals(1, stats.autosaveCycleStarts)
        while (!residences.isAutosaveCycleDone) {
            residences.tick(manager)
            failOnInterrupt({ "周期が終わらない" }) { Thread.sleep(1) }
        }
        assertEquals(1L to 0L, stats.autosaveWritten to stats.autosaveSkipped)
        assertNull(a.residence.identity)
        jobs.runAll()
        residences.tick(manager)
        assertEquals(1, a.residence.identity?.generation)
        assertNull(off.residence.currentIdentity)
    }

    @Test
    fun `自動保存を切っている間と、マシンの管理がない間は、周期を数えない`() {
        openStore()
        residences.saveConfig = MachineSaveConfig(autosavePeriodTicks = 1)
        assertEquals(residences.saveConfig, residences.rotationConfig)
        residences.tick(null)
        residences.autosaveEnabled = false
        residences.tick(manager)
        assertEquals(0, stats.autosaveCycleStarts)
        residences.autosaveEnabled = true
        residences.tick(manager)
        assertEquals(1, stats.autosaveCycleStarts)
    }
}
