package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.computer.CaseTier
import pro.ikili.kibicomputers.core.computer.ComputerCase
import pro.ikili.kibicomputers.core.computer.ComputerError
import pro.ikili.kibicomputers.core.computer.ComputerStatus
import pro.ikili.kibicomputers.core.computer.InstalledParts
import pro.ikili.kibicomputers.core.kernel.BootConfig
import pro.ikili.kibicomputers.core.kernel.DiskSnapshot
import pro.ikili.kibicomputers.core.kernel.Machine
import pro.ikili.kibicomputers.core.kernel.MachineConfig
import pro.ikili.kibicomputers.core.kernel.MachineEnvironment
import pro.ikili.kibicomputers.core.kernel.MemoryModuleStore
import pro.ikili.kibicomputers.core.kernel.ResolvedDisk
import pro.ikili.kibicomputers.core.kernel.SchedulerConfig
import pro.ikili.kibicomputers.core.kernel.boot.BootVolume
import pro.ikili.kibicomputers.core.kernel.boot.BootVolumeOpener
import pro.ikili.kibicomputers.core.kernel.failOnInterrupt
import pro.ikili.kibicomputers.core.kernel.shutdownInCleanup
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.machine.MachineErrorListener
import pro.ikili.kibicomputers.core.machine.MachineManager
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 台の保存の状態（[MachineResidence]。#1287）を、偽の宿主と本物の置き場・本物のマシンで動かす。
 * 書き込みは [ManualSaveExecutor] で手で進め、順は状態だけで作る。マスの ID は `docs/design/persistence.md`
 */
@Timeout(10, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
class MachineResidenceTest {
    @TempDir
    lateinit var dir: Path

    private val p = MachineOwner("minecraft:overworld", 0, 64, 0)
    private val q = MachineOwner("minecraft:overworld", 16, 64, 0)

    /** スケジューラと保存の置き場で共有する、モジュールの置き場（#1285） */
    private val modules = MemoryModuleStore()
    private var jobs = ManualSaveExecutor()
    private val services = FakeServices()
    private val managerCreated = lazy(::newManager)
    private val manager by managerCreated

    @AfterEach
    fun tearDown() {
        if (managerCreated.isInitialized()) manager.shutdownInCleanup()
    }

    // ---- 偽の宿主とサーバー ----

    private class FakeHost(override val position: MachineOwner?, private val starter: () -> RestoreStarter) : ResidenceHost {
        override var isGone = false
        override var mayRun = true
        var marks = 0
        val connected = ArrayList<Boolean>()
        var disconnects = 0

        override fun markUnsaved() {
            marks++
        }

        override fun prepareRestore(): RestoreStarter = starter()

        override fun connect(machine: Machine, fromSave: Boolean) {
            connected += fromSave
        }

        override fun disconnect() {
            disconnects++
        }
    }

    private class FakeServices : ResidenceServices {
        override var store: MachineSaveStore? = null
        override val saveConfig: MachineSaveConfig = MachineSaveConfig.DEFAULT
        val queue = LinkedHashSet<MachineResidence>()
        val later = LinkedHashSet<MachineResidence>()
        val started = ArrayList<Boolean>()
        val finished = ArrayList<Pair<RestoreOutcome, ColdBootCause?>>()
        var submits = 0

        override fun offerRestore(residence: MachineResidence) {
            queue += residence
        }

        override fun cancelRestore(residence: MachineResidence) {
            queue -= residence
        }

        override fun markUnsavedLater(residence: MachineResidence) {
            later += residence
        }

        override fun recordSubmit(submitted: CaptureSubmitResult) {
            submits++
        }

        override fun recordRestoreStart(fromSave: Boolean) {
            started += fromSave
        }

        override fun recordRestoreFinished(residence: MachineResidence, outcome: RestoreOutcome, cause: ColdBootCause?) {
            finished += outcome to cause
        }
    }

    /** 宿主 1 つと、その台 */
    private inner class Rig(val at: MachineOwner) {
        var failPreparation: Throwable? = null
        val case: ComputerCase<MachineOwner> = ComputerCase(CaseTier.BASIC, null, ::startNewRun)
        val host = newHost()
        val residence: MachineResidence = MachineResidence(host, case, services)

        private fun startNewRun() = residence.discardPreviousRun()

        fun newHost(position: MachineOwner = at) = FakeHost(position) {
            failPreparation?.let { throw it }
            RestoreStarter { source, cause, onReady, finished ->
                case.startRestore(manager, at, ALL_PARTS, true, MachineConfig.DEFAULT, environment, boot, source, cause, onReady, finished)
            }
        }

        fun load(id: String?, generation: Long?, epoch: Long?, poweredOn: Boolean = false) {
            case.loadPoweredOn(poweredOn)
            residence.load(SavedReference(id, generation, epoch))
        }

        /** 電源を入れて、init が待機点で眠るまで待つ */
        fun powerOn(): Machine {
            assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, at, ALL_PARTS, true, MachineConfig.DEFAULT, environment))
            val machine = case.machine!!
            assertTrue(machine.boot(boot))
            awaitReady()
            return machine
        }

        fun awaitReady() = tickUntil("待機点に来ない: ${case.saveReadiness()}") { !case.machine!!.isBooting && case.saveReadiness() == SaveReadiness.READY }

        fun save(): PendingSave = residence.captureAndSubmitAttempt(CapturePolicy.KILL_TRANSIENT).valueOrNull!!

        /** 予約して、書いて、受け取る */
        fun saveAndReceive(): MachineIdentity {
            save()
            jobs.runAll()
            receive()
            return residence.identity!!
        }

        /** 宿主が世界から外れる（取り出さない） */
        fun remove() {
            host.isGone = true
            residence.leave()
            services.cancelRestore(residence)
            case.chunkUnloaded()
        }
    }

    private val boot = BootConfig.builder().addBootDisk(DISK).build()
    private val environment by lazy {
        MachineEnvironment.builder().disks(DiskSnapshot.of(mapOf(DISK to ResolvedDisk(dir.resolve(DISK), 1L shl 20, 64)))).build()
    }

    private fun newManager(): MachineManager<MachineOwner> {
        val config = SchedulerConfig.builder().maxConcurrentMachines(1).moduleStore(modules).build()
        val manager = MachineManager<MachineOwner>(config, MachineErrorListener { _, _ -> })
        // /sbin/init を kibi-power-wasi（#306）の hold（眠り続ける）にする
        val wasm = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/kibi-power-wasi.wasm")).use { it.readBytes() }
        val fs = TestMemoryFileSystem()
        fs.createDirectory(VfsPath.parse("/sbin"))
        for ((path, bytes) in listOf(BootConfig.INIT_PATH to wasm, "/kpw-mode" to "hold".toByteArray())) {
            fs.createFile(VfsPath.parse(path)).also { fs.write(it, 0, bytes, 0, bytes.size) }
        }
        manager.scheduler.hooks.bootVolumes = BootVolumeOpener { disk -> if (disk == DISK) BootVolume(fs, readOnly = false) else null }
        return manager
    }

    /** 書き込みの仕事を進めながら tick して [condition] を待つ（期限なし。止まったときはクラスの @Timeout が割り込む） */
    private fun tickUntil(message: String, condition: () -> Boolean) {
        while (!condition()) {
            jobs.runAll()
            manager.tick()
            failOnInterrupt({ message }) { Thread.sleep(1) }
        }
    }

    /** 置き場を開く（もう開いていれば、同じ根で開き直す。書いていない仕事は捨てる） */
    private fun openStore(): MachineSaveStore {
        jobs = ManualSaveExecutor()
        return MachineSaveStore(dir.resolve("machines"), MachineIdIndex(), "test", jobs, modules = modules).also { services.store = it }
    }

    /** 終わった書き込みを、台に返す（接続層の `processCompletions`） */
    private fun receive() {
        for (completion in services.store!!.pollCompleted()) (completion.pending.tag as MachineResidence).onSaveCompleted(completion)
    }

    /** 確定した claim を、台に返す（接続層の `processDeferredClaims`） */
    private fun decideClaims() {
        for (deferred in services.store!!.pollDeferredClaims()) (deferred.key as MachineResidence).onDeferredClaim(deferred.claim)
    }

    /** [owner] の台のディレクトリを作ってから置き場を開く（claim が `owner.bin` の読みを待つ） */
    private fun unreadId(owner: MachineOwner = p): UUID {
        val id = UUID.randomUUID()
        OwnerRecord.write(dir.resolve("machines").resolve(id.toString()).resolve(OwnerRecord.FILE_NAME), OwnerRecord(0, owner))
        openStore()
        return id
    }

    private fun exists(identity: MachineIdentity) = Files.exists(services.store!!.generationFile(identity.id, identity.generation))

    // ---- 保存 → 完了 → 引き取り → 復元 ----

    @Test
    fun `保存した台は、完了で世代を進め、別の位置の宿主が引き取って、その世代から戻る`() {
        val store = openStore()
        val a = Rig(p)
        a.residence.enter()
        assertNull(a.residence.currentIdentity, "取り出すまで ID は振らない")
        assertEquals(2, a.residence.plannedWrites, "ID を振る台は owner.bin も書く")
        a.powerOn()

        // 初回の書き込みの間は、読んだままの値（なし）を書き戻す
        val first = a.save()
        assertSame(first, a.residence.pendingSave)
        assertEquals(first.identity, a.residence.currentIdentity)
        assertNull(a.residence.identity)
        assertEquals(SavedReference.NONE, a.residence.saved)
        assertEquals(0, a.host.marks)
        jobs.runAll()
        receive()
        assertEquals(first.identity, a.residence.identity)
        assertNull(a.residence.pendingSave)
        assertEquals(1, a.host.marks)
        assertEquals(1, a.residence.plannedWrites)
        assertEquals(1, services.submits)
        val saved = a.residence.saved
        assertEquals(SavedReference(first.identity.id.toString(), 1, 0), saved)

        a.remove()
        assertNull(store.index.ownerOf(first.identity.id), "外れたら索引から外す")
        assertEquals(saved, a.residence.saved)

        // 運んだ先（C09 の引き取り）
        val b = Rig(q)
        b.load(saved.id, saved.generation, saved.epoch, poweredOn = true)
        b.residence.enter()
        assertEquals(ClaimResult.TAKEN_OVER, b.residence.lastClaim)
        assertEquals(MachineIdentity(first.identity.id, 1, 1), b.residence.identity)
        assertEquals(setOf(b.residence), services.later, "読んだ値と epoch が違うので、後で印を付ける")
        assertEquals(setOf(b.residence), services.queue)

        b.residence.startRestore()
        assertEquals(1L, b.residence.lastRestoreSource!!.generation)
        assertEquals(1, b.residence.restoreStarts)
        assertNull(b.residence.lastRestoreOutcome, "知らせが来るまでは決まらない")
        tickUntil("復元が終わらない") { b.residence.lastRestoreOutcome != null }
        assertEquals(RestoreOutcome.RESTORED to null, b.residence.lastRestoreOutcome to b.residence.lastColdBootCause)
        assertEquals(listOf(true), b.host.connected)
        assertEquals(0, b.host.disconnects)
        assertEquals(listOf(true), services.started)
        assertEquals(listOf<Pair<RestoreOutcome, ColdBootCause?>>(RestoreOutcome.RESTORED to null), services.finished)
    }

    @Test
    fun `書き込み中に順番が来たら予約の世代から戻す（S04×E21）`() {
        openStore()
        val a = Rig(p)
        a.residence.enter()
        a.powerOn()
        a.saveAndReceive()
        // FULL でなくなった: 取り出して外すが、NBT の世代はまだ進めない（規則 5）
        val pending = a.save()
        a.case.chunkUnloaded()
        assertEquals(1L, a.residence.saved.generation)
        assertTrue(a.case.beginRestore())
        a.residence.startRestore()
        assertEquals(2L, pending.identity.generation)
        assertEquals(2L, a.residence.lastRestoreSource!!.generation)
        jobs.runAll()
        receive()
        assertEquals(pending.identity, a.residence.identity)
        assertEquals(2, a.host.marks)
        tickUntil("復元が終わらない") { a.residence.lastRestoreOutcome != null }
        assertEquals(RestoreOutcome.RESTORED, a.residence.lastRestoreOutcome)
    }

    @Test
    fun `書けなければ前の世代のまま、消えた宿主と先に採った予約には印を付けない（E09）`() {
        val store = openStore()
        val a = Rig(p)
        a.residence.enter()
        a.powerOn()
        val before = a.saveAndReceive()

        store.changeHook = StoreChangeHook { change, _ -> if (change == StoreChange.RENAME) throw IOException("No space left on device") }
        a.save()
        jobs.runAll()
        store.changeHook = null
        receive()
        assertEquals(before, a.residence.identity)
        assertNull(a.residence.pendingSave)
        assertEquals(1, a.host.marks)

        // アンロード: 書き終わる前に予約を載せる。後から来た完了は、もう採らない
        val adopted = a.save()
        assertTrue(a.residence.adoptPendingSave())
        assertFalse(a.residence.adoptPendingSave(), "2 回目は何もしない")
        assertEquals(SavedReference.of(adopted.identity), a.residence.saved)
        jobs.runAll()
        receive()
        assertEquals(1, a.host.marks)
        assertNull(a.residence.pendingSave)

        // 外れた後に届いた完了は、世代は進めるが、消えた宿主には触らない
        val last = a.save()
        a.remove()
        jobs.runAll()
        receive()
        assertEquals(last.identity, a.residence.identity)
        assertEquals(1, a.host.marks)
    }

    @Test
    fun `持ち主が変わっていた台の書き込みは新しいIDになり、完了で世代を比べずに採る`() {
        val store = openStore()
        val a = Rig(p)
        a.residence.enter()
        a.powerOn()
        a.saveAndReceive()
        val before = a.saveAndReceive()
        assertEquals(2, before.generation)
        // ほかの位置が引き取った
        store.index.removeIfOwner(before.id, p)
        assertEquals(ClaimResult.TAKEN_OVER, store.claim(before.id.toString(), 2, 0, q).result)
        val moved = a.save()
        assertTrue(moved.reassigned)
        assertNotEquals(before.id, moved.identity.id)
        jobs.runAll()
        receive()
        assertEquals(moved.identity, a.residence.identity)
        assertEquals(1, moved.identity.generation)
    }

    @Test
    fun `総量の上限で断られる台は、自動保存では写さず、アンロードでは予約して断りを受け取る（S09×E08）`() {
        val store = openStore()
        val a = Rig(p)
        a.residence.enter()
        a.powerOn()
        val before = a.saveAndReceive()
        store.maxSavedBytesPerOwner = 1
        assertSame(CaptureAttempt.Declined, a.residence.captureAndSubmitAttempt(CapturePolicy.SKIP_IF_TRANSIENT))
        assertEquals(1, services.submits)
        a.save()
        jobs.runAll()
        receive()
        assertEquals(2, services.submits)
        assertEquals(before, a.residence.identity)
        assertNull(a.residence.pendingSave)
    }

    @Test
    fun `新しい走りを始めると、前の走りの世代を消す`() {
        openStore()
        val a = Rig(p)
        a.residence.enter()
        a.powerOn()
        val before = a.saveAndReceive()
        assertTrue(exists(before))
        a.case.turnOff()
        assertTrue(exists(before), "電源を切っただけでは消さない")
        a.powerOn()
        jobs.runAll()
        assertFalse(exists(before))
    }

    // ---- claim の待ち ----

    @Test
    fun `claimを待つ間は取り出さず列にも積まず、決まったら積む（S03×E05）`() {
        val id = unreadId()
        val a = Rig(p)
        a.load(id.toString(), 0, 0, poweredOn = true)
        a.residence.enter()
        assertTrue(a.residence.isClaimDeferred)
        assertTrue(services.store!!.isClaimDeferred(a.residence), "待ちの鍵は宿主でなく台")
        assertTrue(a.case.isRestorePending, "RUNNING の表示だけを立てる")
        assertTrue(services.queue.isEmpty())
        assertNull(a.residence.currentIdentity)
        for (policy in CapturePolicy.entries) assertSame(CaptureAttempt.Declined, a.residence.captureAndSubmitAttempt(policy))

        jobs.runAll()
        decideClaims()
        assertFalse(a.residence.isClaimDeferred)
        assertEquals(ClaimResult.KEPT, a.residence.lastClaim)
        assertEquals(MachineIdentity(id, 0, 0), a.residence.identity)
        assertEquals(setOf(a.residence), services.queue)
        assertTrue(services.later.isEmpty(), "読んだ値と同じなら印は要らない")
    }

    @Test
    fun `claimが決まったときに動かしてはいけない宿主の台は、列に積まない（S03×E05）`() {
        val id = unreadId()
        val a = Rig(p)
        a.load(id.toString(), 0, 0, poweredOn = true)
        a.residence.enter()
        a.host.mayRun = false
        jobs.runAll()
        decideClaims()
        assertEquals(id, a.residence.identity?.id)
        assertTrue(services.queue.isEmpty())
    }

    @Test
    fun `外れた台の待ちは取り消し、行き違いで届いた確定は索引から外して捨てる（S03×E01）`() {
        val id = unreadId()
        val store = services.store!!
        val a = Rig(p)
        a.load(id.toString(), 0, 0, poweredOn = true)
        a.residence.enter()
        a.residence.leave()
        a.residence.leave()
        assertFalse(a.residence.isClaimDeferred)
        assertEquals(0, store.waitingClaims)
        jobs.runAll()
        decideClaims()
        assertNull(a.residence.lastClaim)

        val late = store.claim(id.toString(), 0, 0, p)
        assertEquals(p, store.index.ownerOf(id))
        a.residence.onDeferredClaim(late)
        assertNull(store.index.ownerOf(id))
        assertNull(a.residence.identity)
        assertTrue(services.queue.isEmpty())
    }

    @Test
    fun `待つ間に壊された台は、外れた後に自分のIDと決まったら消す（S03×E16）`() {
        val id = unreadId()
        val a = Rig(p)
        a.load(id.toString(), 0, 0)
        a.residence.enter()
        a.residence.deleteSaves()
        assertFalse(a.residence.isClaimDeferred)
        a.remove()
        assertTrue(Files.exists(services.store!!.directoryOf(id)), "決まるまでは消さない")
        jobs.runAll()
        decideClaims()
        jobs.runAll()
        assertFalse(Files.exists(services.store!!.directoryOf(id)))
    }

    @Test
    fun `書き込み中に壊された台は、予約のIDを消す（E16）`() {
        openStore()
        val a = Rig(p)
        a.residence.enter()
        a.powerOn()
        val pending = a.save()
        a.residence.deleteSaves()
        a.remove()
        jobs.runAll()
        receive()
        assertFalse(Files.exists(services.store!!.directoryOf(pending.identity.id)))
    }

    @Test
    fun `待つ間に読み直した値がその場で決まれば、見送った列に積む（S03×E19）`() {
        for (id in listOf("not-a-uuid", null)) {
            val unread = unreadId()
            services.queue.clear()
            val a = Rig(p)
            a.load(unread.toString(), 0, 0, poweredOn = true)
            a.residence.enter()
            assertTrue(a.residence.isClaimDeferred)
            a.residence.load(SavedReference(id, null, null))
            assertFalse(a.residence.isClaimDeferred)
            assertEquals(0, services.store!!.waitingClaims)
            assertEquals(if (id == null) null else ClaimResult.NEW_ID_INVALID, a.residence.lastClaim)
            assertEquals(setOf(a.residence), services.queue)
        }
    }

    @Test
    fun `列にいる台が読みの要るIDを得たら列から外し、マシンのある台は待たずに決める（E19）`() {
        val id = unreadId()
        val waiting = Rig(p)
        waiting.load(null, null, null, poweredOn = true)
        waiting.residence.enter()
        assertEquals(setOf(waiting.residence), services.queue)
        waiting.residence.load(SavedReference(id.toString(), 0, 0))
        assertTrue(waiting.residence.isClaimDeferred)
        assertTrue(services.queue.isEmpty())
        waiting.remove()

        val running = Rig(p)
        running.residence.enter()
        running.powerOn()
        services.store!!.forgetOwnerForTest(id)
        running.residence.load(SavedReference(id.toString(), 0, 0))
        assertFalse(running.residence.isClaimDeferred)
        assertEquals(ClaimResult.KEPT, running.residence.lastClaim)
        assertEquals(id, running.residence.identity?.id)
    }

    // ---- 書き戻す値 ----

    @Test
    fun `確定するまでは欄が欠けた値も形の合わない値もそのまま書き戻し、確定した後は読んだ値で変えない`() {
        openStore()
        val id = UUID.randomUUID()
        val a = Rig(p)
        for (raw in listOf(SavedReference(id.toString(), null, 3), SavedReference(null, 5, null), SavedReference("NOPE", -1, -2))) {
            a.residence.load(raw)
            assertEquals(raw, a.residence.saved)
        }
        assertFalse(a.residence.references(id))
        a.residence.load(SavedReference(id.toString(), 4, 0))
        assertTrue(a.residence.references(id), "確定する前も、生の ID で指している")

        a.residence.enter()
        assertEquals(MachineIdentity(id, 4, 0), a.residence.identity)
        a.residence.load(SavedReference(UUID.randomUUID().toString(), 9, 9))
        a.residence.load(SavedReference.NONE)
        assertEquals(SavedReference(id.toString(), 4, 0), a.residence.saved)
    }

    // ---- 復元の判断 ----

    @Test
    fun `IDのない台と新しいIDの台は、理由を付けて同期で冷えた起動になる（S04×E21）`() {
        openStore()
        val cases = listOf(null to ColdBootCause.NO_IDENTITY, "not-a-uuid" to ColdBootCause.NEW_ID)
        for ((index, case) in cases.withIndex()) {
            val (id, cause) = case
            val a = Rig(p.copy(x = index))
            a.load(id, null, null, poweredOn = true)
            a.residence.enter()
            a.residence.startRestore()
            assertNull(a.residence.lastRestoreSource)
            assertEquals(RestoreOutcome.COLD_BOOT to cause, a.residence.lastRestoreOutcome to a.residence.lastColdBootCause)
            assertEquals(listOf(false), a.host.connected)
            assertEquals(RestoreOutcome.COLD_BOOT to cause, services.finished.last())
            assertNotNull(a.case.machine)

            // 前の復元の遅れた知らせは記録しない
            a.residence.noteRestoreOutcome(a.residence.restoreStarts - 1, RestoreOutcome.CANCELLED, null)
            assertEquals(RestoreOutcome.COLD_BOOT, a.residence.lastRestoreOutcome)
            // 順番待ちでなければ何もしない
            a.residence.startRestore()
            assertEquals(1, a.residence.restoreStarts)
        }
    }

    @Test
    fun `用意が投げたら順番待ちを抜けてエラーにし、復元を始めたことにしない`() {
        openStore()
        val a = Rig(p)
        a.load(null, null, null, poweredOn = true)
        a.residence.enter()
        val boom = IllegalStateException("用意のバグ")
        a.failPreparation = boom
        assertSame(boom, assertThrows<IllegalStateException> { a.residence.startRestore() })
        assertEquals(ComputerStatus.ERROR to ComputerError.UNAVAILABLE, a.case.status to a.case.error)
        assertFalse(a.case.isRestorePending)
        assertTrue(a.case.poweredOn, "次の読み込みで復元し直す")
        assertEquals(1, a.host.disconnects)
        assertEquals(0, a.residence.restoreStarts)
        assertTrue(services.started.isEmpty())
    }

    @Test
    fun `消えた宿主の台は復元を始めない`() {
        openStore()
        val a = Rig(p)
        a.load(null, null, null, poweredOn = true)
        a.residence.enter()
        a.host.isGone = true
        a.residence.startRestore()
        assertEquals(0, a.residence.restoreStarts)
        assertNull(a.case.machine)
    }

    // ---- 宿主の差し替え ----

    @Test
    fun `書き込みと復元の途中で宿主を替えると、知らせは新しい宿主に届く`() {
        openStore()
        val a = Rig(p)
        a.residence.enter()
        a.powerOn()
        val pending = a.save()
        val second = a.newHost()
        a.residence.replaceHost(second)
        jobs.runAll()
        receive()
        assertEquals(pending.identity, a.residence.identity)
        assertEquals(0 to 1, a.host.marks to second.marks)

        a.case.chunkUnloaded()
        assertTrue(a.case.beginRestore())
        a.residence.startRestore()
        val third = a.newHost()
        a.residence.replaceHost(third)
        tickUntil("復元が終わらない") { a.residence.lastRestoreOutcome != null }
        assertEquals(RestoreOutcome.RESTORED, a.residence.lastRestoreOutcome)
        assertTrue(a.host.connected.isEmpty() && second.connected.isEmpty())
        assertEquals(listOf(true), third.connected)

        assertThrows<IllegalStateException> { a.residence.replaceHost(a.newHost(q)) }
        assertSame(third, a.residence.host)
    }

    private companion object {
        const val DISK = "disk-a"
        val ALL_PARTS = object : InstalledParts {
            override fun isInstalled(slot: Int): Boolean = true
        }
    }
}
