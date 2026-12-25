package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.kernel.sched.FairShareGroup
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.UUID

/** 世代が指すモジュールの書き込みと片付け、持ち主ごとの総量と空きの上限（#1285） */
class SaveModulesAndLimitsTest {
    @TempDir
    lateinit var dir: Path

    private val p = MachineOwner("minecraft:overworld", 0, 64, 0)
    private val q = MachineOwner("minecraft:overworld", 16, 64, 0)
    private val alice = FairShareGroup.of(UUID(0, 1))
    private val bob = FairShareGroup.of(UUID(0, 2))

    private val floor = DiskSpaceGuard.MIN_FREE_BYTES
    private var now = 0L
    private var free = 10 * floor
    private val space = DiskSpaceGuard({ DiskSpace(free, 10 * floor) }, { now })

    private val modules by lazy { FileModuleStore(dir.resolve("modules")) }
    private val store by lazy { open(modules) }

    private fun open(modules: ModuleStore) = MachineSaveStore(dir.resolve("machines"), MachineIdIndex(), "test", modules = modules, space = space)

    private fun module(name: String, size: Int = 100): SavedModule =
        name.toByteArray().copyOf(size).let { SavedModule(ModuleStore.sha256(it), it) }

    /** [list] を指し、中身が [size] バイトの写し */
    private fun src(vararg list: SavedModule, group: FairShareGroup = alice, size: Int = 16): MachineSnapshotSource = object : MachineSnapshotSource {
        override val modules: List<SavedModule> get() = list.toList()
        override val fairShareGroup: FairShareGroup get() = group

        override fun build(id: UUID, generation: Long, modVersion: String): MachineSnapshot {
            val abi = list.mapIndexed { i, module ->
                val out = ByteArrayOutputStream()
                DataOutputStream(out).use {
                    it.writeInt(i + 1)
                    it.writeShort(SnapshotSection.ABI_LAYER_P1)
                    it.writeShort(SnapshotSection.P1_LAYER_VERSION)
                    it.write(module.sha256)
                }
                SnapshotSection(SnapshotSection.PROCESS_ABI, SnapshotSection.PROCESS_ABI_VERSION, out.toByteArray())
            }
            return MachineSnapshot(id, generation, modVersion, listOf(SnapshotSection(SnapshotSection.KERNEL, 1, ByteArray(size))) + abi)
        }
    }

    private fun stored(): Set<String> {
        val root = dir.resolve("modules")
        if (!Files.exists(root)) return emptySet()
        return Files.list(root).use { files -> files.map { it.fileName.toString().removeSuffix(".wasm") }.toList().toSet() }
    }

    private fun MachineSaveStore.first(source: MachineSnapshotSource, at: MachineOwner = p): MachineIdentity = write(assignNewId(at)!!, at, source).identity

    private fun MachineSaveStore.save(identity: MachineIdentity?, source: MachineSnapshotSource, at: MachineOwner = p): SaveCompletion {
        submit(identity, at, source, null)
        return pollCompleted().single()
    }

    private fun fileBytes(identity: MachineIdentity) = Files.size(store.generationFile(identity.id, identity.generation))

    // ---- モジュール ----

    @Test
    fun `モジュールは、最後に指す世代が消えたときに消え、別の台が指していれば残る`() {
        val (shared, own) = listOf(module("shared"), module("own"))
        val a = store.first(src(shared, own))
        val b = store.first(src(shared), q)
        assertEquals(setOf(shared.hex, own.hex), stored())
        // 新しい走り（電源の入れ直し）が、前の世代を全部消す
        assertTrue(store.beginNewRun(a, p))
        assertEquals(setOf(shared.hex), stored())
        store.delete(b.id)
        assertEquals(emptySet<String>(), stored())
        // 消した後に、また指せる
        store.save(a, src(shared))
        assertEquals(setOf(shared.hex), stored())
    }

    @Test
    fun `印が進んで間引かれた世代だけが指すモジュールも消える`() {
        var identity = store.first(src(module("m1")))
        for (i in 2..6) {
            identity = store.write(identity, p, src(module("m$i"))).identity
            store.markChunkGeneration(identity.id, identity.generation, p)
        }
        val left = store.generationsOnDisk(identity.id).map { module("m$it").hex }.toSet()
        assertTrue(left.size < 6, "間引いていない")
        assertEquals(left, stored())
    }

    @Test
    fun `世代を書けなければ、新しく置いたモジュールを片付け、前の世代のものは残す`() {
        val kept = module("kept")
        val identity = store.first(src(kept))
        store.changeHook = StoreChangeHook { change, path ->
            if (change == StoreChange.RENAME && path.fileName.toString() != OwnerRecord.FILE_NAME) throw IOException("No space left on device")
        }
        repeat(3) { assertFalse(store.save(identity, src(kept, module("new$it"))).succeeded) }
        assertEquals(setOf(kept.hex), stored())
        assertEquals(listOf(1L), store.generationsOnDisk(identity.id))
    }

    @Test
    fun `モジュールを置けなければ、世代も書かない`() {
        val identity = store.first(src(module("kept")))
        modules.changeHook = StoreChangeHook { change, _ -> if (change == StoreChange.WRITE_TEMP) throw IOException("No space left on device") }
        val failed = store.save(identity, src(module("new")))
        assertFalse(failed.succeeded)
        assertNull(failed.refusal, "断ったのではない")
        assertEquals(listOf(1L), store.generationsOnDisk(identity.id))
    }

    @Test
    fun `前のサーバーが残したモジュールは、指す世代がなくなっても消さない（掃除に任せる）`() {
        val old = module("old")
        val a = store.first(src(old))
        val reopened = open(FileModuleStore(dir.resolve("modules")))
        assertEquals(ClaimResult.KEPT, reopened.claim(a.id.toString(), a.generation, a.epoch, p).result)
        reopened.first(src(old), q)
        reopened.delete(a.id)
        assertEquals(setOf(old.hex), stored())
    }

    @Test
    fun `振り直した元のIDの世代が指すモジュールは残る`() {
        val old = module("old")
        val a = store.first(src(old))
        // 持ち主が合わないので、新しい ID に書く
        val moved = store.save(a, src(module("new")), q)
        assertTrue(moved.pending.reassigned)
        assertTrue(old.hex in stored())
        assertEquals(listOf(1L), store.generationsOnDisk(a.id))
    }

    // ---- 総量 ----

    @Test
    fun `総量は、世代のファイルと、持ち主の中で重複を除いたモジュールの合計`() {
        val (m1, m2) = listOf(module("m1", 1_000), module("m2", 2_000))
        val a = store.first(src(m1, m2))
        val b = store.first(src(m1), q)
        assertEquals(fileBytes(a) + fileBytes(b) + 3_000, store.savedBytesOf(alice))
        // ほかの持ち主と共有していても、それぞれに全量を数える。持ち主が変わった台は、次に書いたときに前の世代ごと移る
        val b2 = store.save(b, src(m1, group = bob), q).result!!.identity
        assertEquals(fileBytes(a) + 3_000, store.savedBytesOf(alice))
        assertEquals(fileBytes(b) + fileBytes(b2) + 1_000, store.savedBytesOf(bob))
        store.delete(a.id)
        store.delete(b.id)
        assertEquals(0L, store.savedBytesOf(alice))
        assertEquals(0L, store.savedBytesOf(bob))
    }

    @Test
    fun `前のサーバーが残した世代は、その台を初めて書くときに数える`() {
        val m = module("m", 1_000)
        val a = store.first(src(m, size = 5_000))
        val reopened = open(FileModuleStore(dir.resolve("modules")))
        reopened.claim(a.id.toString(), a.generation, a.epoch, p)
        assertEquals(0L, reopened.savedBytesOf(alice))
        val next = reopened.save(a, src(m)).result!!.identity
        assertEquals(fileBytes(a) + fileBytes(next) + 1_000, reopened.savedBytesOf(alice))
    }

    @Test
    fun `総量を超えた持ち主の世代だけを断り、前の世代は残し、電源の入れ直しで戻る`() {
        store.maxSavedBytesPerOwner = 1_000
        assertNull(store.refusalFor(alice))
        val a = store.first(src(size = 2_000))
        assertEquals(SaveRefusal.OWNER_LIMIT, store.refusalFor(alice))
        assertNull(store.refusalFor(bob))
        val refused = store.save(a, src(module("new")))
        assertEquals(SaveRefusal.OWNER_LIMIT, refused.refusal)
        assertEquals(listOf(1L), store.generationsOnDisk(a.id))
        assertEquals(emptySet<String>(), stored(), "モジュールも書かない")
        // 別の持ち主は書ける
        assertTrue(store.save(store.assignNewId(q), src(group = bob), q).succeeded)
        // 新しい走りが前の世代を消すと、また書ける
        assertTrue(store.beginNewRun(refused.pending.identity, p))
        assertNull(store.refusalFor(alice))
        assertTrue(store.save(refused.pending.identity, src()).succeeded)
        // 0 は上限なし
        store.maxSavedBytesPerOwner = 0
        assertTrue(store.save(store.assignNewId(MachineOwner("d", 1, 1, 1)), src(size = 5_000), MachineOwner("d", 1, 1, 1)).succeeded)
        assertNull(store.refusalFor(alice))
    }

    @Test
    fun `上限を超えた台がいても、別の持ち主の自動保存は同じ周期で終わる`() {
        store.maxSavedBytesPerOwner = 1_000
        val owners = List(6) { MachineOwner("minecraft:overworld", it, 64, 0) }
        val groups = owners.associateWith { if (it.x < 3) alice else bob }
        val identities = HashMap<MachineOwner, MachineIdentity>()
        // alice の 1 台目が上限を超える
        identities[owners[0]] = store.first(src(size = 2_000), owners[0])
        val target = object : AutosaveTarget<MachineOwner> {
            override fun quiesce(machine: MachineOwner): QuiesceHandle = object : QuiesceHandle {
                override val readiness: SaveReadiness get() = SaveReadiness.READY

                override fun close() = Unit
            }

            override fun plannedWrites(machine: MachineOwner): Int = 1

            // 接続層（CaseBlockEntity.captureAndSubmitAttempt）と同じ順: 断られるなら写さない
            override fun writeIfReady(machine: MachineOwner, handle: QuiesceHandle): Int = AutosaveCapture.writeOrNotReady {
                val group = groups.getValue(machine)
                if (store.refusalFor(group) != null) return@writeOrNotReady CaptureAttempt.Declined
                val done = store.save(identities[machine], src(group = group), machine)
                identities[machine] = done.result!!.identity
                CaptureAttempt.Captured(1)
            }
        }
        val rotation = AutosaveRotation<MachineOwner>(MachineSaveConfig(autosaveWritesPerTick = 1))
        rotation.startCycle(owners)
        var ticks = 0
        while (!rotation.isCycleDone) {
            rotation.tick(target)
            assertTrue(++ticks < 100, "一巡しない")
        }
        assertEquals(setOf(owners[0]) + owners.filter { groups[it] == bob }, identities.keys)
        assertEquals(1L, identities.getValue(owners[0]).generation, "上限を超えた台は書いていない")
    }

    // ---- 空き ----

    @Test
    fun `空きの下限を割ると書かず、前の世代から戻れ、空きが戻れば書ける`() {
        val m = module("m")
        val identity = store.first(src(m))
        free = floor - 1
        now += DiskSpaceGuard.INTERVAL_NANOS
        val refused = store.save(identity, src(m, module("new")))
        assertEquals(SaveRefusal.LOW_DISK, refused.refusal)
        assertEquals(listOf(1L), store.generationsOnDisk(identity.id))
        assertEquals(setOf(m.hex), stored())
        // 断った世代の番号を NBT が指していても、開き直した置き場の claim は同じ ID を保ち、前の世代に戻る（V05。復元の通しは
        // 列挙と MachineRestoreGameTests が確かめる）
        val nbt = refused.pending.identity
        val reopened = open(FileModuleStore(dir.resolve("modules")))
        val claim = reopened.claim(nbt.id.toString(), nbt.generation, nbt.epoch, p)
        assertEquals(ClaimResult.KEPT, claim.result)
        assertEquals(nbt, claim.identity)
        assertEquals(listOf(1L), SaveRules.planRestore(reopened.generationsOnDisk(nbt.id), nbt.generation).candidates)
        reopened.readGeneration(nbt.id, 1)
        // 取り出しの前にも分かる。書く台がいなくても、間隔が過ぎれば書き込みの列が測り直す
        assertEquals(SaveRefusal.LOW_DISK, store.refusalFor(bob))
        free = 10 * floor
        assertEquals(SaveRefusal.LOW_DISK, store.refusalFor(bob))
        now += DiskSpaceGuard.INTERVAL_NANOS
        store.refusalFor(bob)
        assertNull(store.refusalFor(bob))
        assertTrue(store.save(refused.pending.identity, src(m)).succeeded)
    }

    @Test
    fun `新しいIDの最初の世代を断っても、owner_binは書いてある`() {
        free = 0
        val refused = store.save(null, src())
        assertEquals(SaveRefusal.LOW_DISK, refused.refusal)
        val id = refused.pending.identity.id
        assertEquals(p, OwnerRecord.read(store.directoryOf(id).resolve(OwnerRecord.FILE_NAME))!!.owner)
        assertFalse(store.isUnusable(id))
        // 続きは同じ ID に書ける
        free = 10 * floor
        now += DiskSpaceGuard.INTERVAL_NANOS
        val next = store.save(refused.pending.identity, src())
        assertTrue(next.succeeded)
        assertEquals(id, next.pending.identity.id)
    }

    @Test
    fun `落ちて残ったモジュールは、次の起動の掃除が消す`() {
        // モジュールを置いた後、世代を書く前に落ちた形
        val left = module("left")
        modules.put(left.sha256, left.bytes)
        Files.list(dir.resolve("modules")).use { it.forEach { f -> Files.setLastModifiedTime(f, FileTime.fromMillis(1000)) } }
        val fresh = FileModuleStore(dir.resolve("modules"))
        val cleanup = SaveCleanup(open(fresh), fresh, { _, _, answer -> answer.accept(MachineReference.PRESENT) }) { System.currentTimeMillis() }
        var ticks = 0
        while (!cleanup.finished) {
            cleanup.tick()
            check(++ticks < 1_000)
        }
        assertEquals(emptySet<String>(), stored())
    }
}
