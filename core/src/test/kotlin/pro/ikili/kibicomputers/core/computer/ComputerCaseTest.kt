package pro.ikili.kibicomputers.core.computer

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.device.SCREEN_ADDRESS
import pro.ikili.kibicomputers.core.device.ScreenDevice
import pro.ikili.kibicomputers.core.device.lines
import pro.ikili.kibicomputers.core.device.writeTty
import pro.ikili.kibicomputers.core.display.ScreenTier
import pro.ikili.kibicomputers.core.display.TextBuffer
import pro.ikili.kibicomputers.core.kernel.BootConfig
import pro.ikili.kibicomputers.core.kernel.BootFailure
import pro.ikili.kibicomputers.core.kernel.DiskSnapshot
import pro.ikili.kibicomputers.core.kernel.ResolvedDisk
import pro.ikili.kibicomputers.core.kernel.Machine
import pro.ikili.kibicomputers.core.kernel.MachineConfig
import pro.ikili.kibicomputers.core.kernel.MachineEnvironment
import pro.ikili.kibicomputers.core.kernel.MachineState
import pro.ikili.kibicomputers.core.kernel.RebootBackoff
import pro.ikili.kibicomputers.core.kernel.SchedulerConfig
import pro.ikili.kibicomputers.core.kernel.awaitOrFail
import pro.ikili.kibicomputers.core.kernel.awaitTerminationOrFail
import pro.ikili.kibicomputers.core.kernel.failOnInterrupt
import pro.ikili.kibicomputers.core.machine.MachineErrorListener
import pro.ikili.kibicomputers.core.machine.MachineManager
import pro.ikili.kibicomputers.core.kernel.awaitKeepingInterrupt
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.ColdBootCause
import pro.ikili.kibicomputers.core.persist.ColdBootReason
import pro.ikili.kibicomputers.core.persist.MachineIdIndex
import pro.ikili.kibicomputers.core.persist.MachineOwner
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.RestoreListener
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.RestoreSource
import pro.ikili.kibicomputers.core.persist.SaveReadiness
import pro.ikili.kibicomputers.core.kernel.MachineHost
import pro.ikili.kibicomputers.core.kernel.boot.BootVolume
import pro.ikili.kibicomputers.core.kernel.boot.BootVolumeOpener
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.withLock

/** ケースのティアと電源・状態（#121） */
@Timeout(10, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
class ComputerCaseTest {
    /** マネージャーのエラーの出し先に出たもの（#698） */
    private val managerErrors: MutableList<Pair<String, Throwable>> = CopyOnWriteArrayList()
    private val manager = MachineManager<String>(
        SchedulerConfig.builder().maxConcurrentMachines(1).build(),
        MachineErrorListener { message, error -> managerErrors += message to error },
    )
    private val config = MachineConfig.DEFAULT

    @AfterEach
    fun tearDown() {
        manager.shutdown(10_000)
    }

    /** 挿さっているスロットの集まり */
    private class Parts(vararg slots: Int) : InstalledParts {
        val installed = slots.toMutableSet()

        override fun isInstalled(slot: Int): Boolean = slot in installed
    }

    /** 挿さっているスロットと、ディスクのスロットの識別子 */
    private class DiskParts(vararg slots: Int) : InstalledParts {
        val installed = slots.toMutableSet()
        val ids = HashMap<Int, String>()

        override fun isInstalled(slot: Int): Boolean = slot in installed

        override fun diskIdAt(slot: Int): String? = if (slot in installed) ids[slot] else null
    }

    /** [tier] の起動に要るスロットを1つずつ挿し、最初のディスクのスロットに識別子 [id] のディスクを挿したもの */
    private fun withDisk(tier: CaseTier, id: String = "disk-a") =
        DiskParts(*PartKind.entries.filter { it.required }.map { tier.firstSlot(it) }.toIntArray()).also {
            it.ids[tier.firstSlot(PartKind.STORAGE)] = id
        }

    /** [tier] の起動に要るスロットを1つずつ挿したもの */
    private fun required(tier: CaseTier) =
        Parts(*PartKind.entries.filter { it.required }.map { tier.firstSlot(it) }.toIntArray())

    @Test
    fun `ティアごとのスロットの数と並び`() {
        assertEquals(listOf(5, 8, 11), CaseTier.entries.map { it.slotCount })
        for (tier in CaseTier.entries) {
            assertEquals(1, tier.slotCount(PartKind.CPU))
            assertEquals(1, tier.slotCount(PartKind.BOOT))
            assertEquals(PartKind.entries.sumOf { tier.slotCount(it) }, tier.slotCount)
            // 種類の順にまとまっている
            assertEquals(tier.slots.sortedBy { it.ordinal }, tier.slots)
            assertEquals(PartKind.CPU, tier.kindOf(0))
            assertSame(tier, CaseTier.fromLevel(tier.level))
        }
        assertEquals(3, CaseTier.SUPERIOR.slotCount(PartKind.MEMORY))
        assertEquals(1, CaseTier.ADVANCED.firstSlot(PartKind.MEMORY))
        assertEquals(3, CaseTier.ADVANCED.firstSlot(PartKind.STORAGE))
        assertThrows<IllegalArgumentException> { CaseTier.fromLevel(4) }
        assertThrows<IndexOutOfBoundsException> { CaseTier.BASIC.kindOf(5) }
    }

    @Test
    fun `足りない部品は必須の種類だけを順に返す`() {
        val tier = CaseTier.ADVANCED
        assertEquals(listOf(PartKind.CPU, PartKind.MEMORY, PartKind.STORAGE, PartKind.BOOT), tier.missingRequired(Parts()))
        assertEquals(emptyList<PartKind>(), tier.missingRequired(required(tier)))
        // 2つ目のメモリ・ディスクのスロットでもよい。拡張カードはなくてよい
        val parts = Parts(0, 2, 4, 5)
        assertEquals(emptyList<PartKind>(), tier.missingRequired(parts))
        parts.installed.remove(5)
        assertEquals(listOf(PartKind.BOOT), tier.missingRequired(parts))
    }

    @Test
    fun `部品がそろえば電源でマシンが作られ、もう一度押すと止まる`() {
        val case = ComputerCase<String>(CaseTier.BASIC)
        assertEquals(ComputerStatus.OFF, case.status)
        assertEquals(ComputerStatus.RUNNING, case.pressPowerButton(manager, "a", required(case.tier), true, config))
        val machine = case.machine
        assertNotNull(machine)
        assertSame(machine, manager["a"])
        assertNull(case.error)
        // 動いている間の turnOn は何もしない
        assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, "a", required(case.tier), true, config))
        assertSame(machine, manager["a"])

        assertEquals(ComputerStatus.OFF, case.pressPowerButton(manager, "a", required(case.tier), true, config))
        assertNull(case.machine)
        assertNull(manager["a"])
    }

    @Test
    fun `部品が足りなければエラーで、マシンを作らない`() {
        val case = ComputerCase<String>(CaseTier.BASIC)
        val parts = required(case.tier)
        parts.installed.remove(0)
        assertEquals(ComputerStatus.ERROR, case.turnOn(manager, "a", parts, true, config))
        assertEquals(ComputerError.MISSING_PARTS, case.error)
        assertEquals(listOf(PartKind.CPU), case.missingParts)
        assertEquals(0, manager.size)
        // 挿してからもう一度押すと動く
        parts.installed.add(0)
        assertEquals(ComputerStatus.RUNNING, case.pressPowerButton(manager, "a", parts, true, config))
        assertTrue(case.missingParts.isEmpty())
    }

    @Test
    fun `動いている間に必須の部品を抜くと止まる。拡張カードは止めない`() {
        val case = ComputerCase<String>(CaseTier.BASIC)
        val parts = required(case.tier)
        parts.installed.add(case.tier.firstSlot(PartKind.EXPANSION))
        case.turnOn(manager, "a", parts, true, config)
        parts.installed.remove(case.tier.firstSlot(PartKind.EXPANSION))
        assertFalse(case.partsChanged(parts, DiskSnapshot.EMPTY))
        assertEquals(ComputerStatus.RUNNING, case.status)

        parts.installed.remove(case.tier.firstSlot(PartKind.MEMORY))
        assertTrue(case.partsChanged(parts, DiskSnapshot.EMPTY))
        assertEquals(ComputerStatus.ERROR, case.status)
        assertEquals(listOf(PartKind.MEMORY), case.missingParts)
        assertNull(manager["a"])
        // 止まっている間は何もしない
        assertFalse(case.partsChanged(Parts(), DiskSnapshot.EMPTY))
        assertEquals(listOf(PartKind.MEMORY), case.missingParts)
    }

    @Test
    fun `電力がなければ起動せず、尽きたら止まる`() {
        val case = ComputerCase<String>(CaseTier.BASIC)
        assertEquals(ComputerStatus.NO_POWER, case.turnOn(manager, "a", required(case.tier), false, config))
        assertEquals(0, manager.size)
        assertFalse(case.powerLost())

        case.turnOn(manager, "a", required(case.tier), true, config)
        assertTrue(case.powerLost())
        assertEquals(ComputerStatus.NO_POWER, case.status)
        assertNull(manager["a"])
    }

    @Test
    fun `マシン管理がない・閉じているときは作れないエラー`() {
        val case = ComputerCase<String>(CaseTier.BASIC)
        assertEquals(ComputerStatus.ERROR, case.turnOn(null, "a", required(case.tier), true, config))
        assertEquals(ComputerError.UNAVAILABLE, case.error)
        manager.close()
        assertEquals(ComputerStatus.ERROR, case.turnOn(manager, "a", required(case.tier), true, config))
        assertEquals(ComputerError.UNAVAILABLE, case.error)
    }

    @Test
    fun `マシンがCRASHEDになるとエラーにして外す`() {
        val case = ComputerCase<String>(CaseTier.BASIC)
        case.turnOn(manager, "a", required(case.tier), true, config)
        val machine = case.machine!!
        // CRASHED でない通知は無視する
        case.onMachineStateChanged(machine, MachineState.STOPPING)
        assertEquals(ComputerStatus.RUNNING, case.status)
        case.onMachineStateChanged(machine, MachineState.CRASHED)
        assertEquals(ComputerStatus.ERROR, case.status)
        assertEquals(ComputerError.CRASHED, case.error)
        assertNull(manager["a"])
        // もう持っていないマシンの通知は無視する
        case.turnOn(manager, "a", required(case.tier), true, config)
        case.onMachineStateChanged(machine, MachineState.CRASHED)
        assertEquals(ComputerStatus.RUNNING, case.status)
    }

    @Test
    fun `アンロード・破壊でマシンを外してOFFにする`() {
        val case = ComputerCase<String>(CaseTier.BASIC)
        case.turnOn(manager, "a", required(case.tier), true, config)
        case.chunkUnloaded()
        assertEquals(ComputerStatus.OFF, case.status)
        assertNull(manager["a"])

        case.turnOn(manager, "a", required(case.tier), true, config)
        case.removed()
        assertEquals(ComputerStatus.OFF, case.status)
        assertNull(manager["a"])
    }

    /** 識別子 [ids] のディスクの表（中身は [dir] の下） */
    private fun snapshotOf(vararg ids: String): DiskSnapshot =
        DiskSnapshot.of(ids.associateWith { ResolvedDisk(dir.resolve(it), 1L shl 20, 64) })

    /** ディスク [ids] を挿して電源を入れ、init（kibi-power-wasi の hold）を disk-a から起動して動くまで待つ */
    private fun bootedCase(
        case: ComputerCase<String>,
        parts: InstalledParts,
        vararg ids: String,
        mode: String = "hold",
        machineConfig: MachineConfig = config,
    ): Machine {
        powerInitDisk("disk-a", mode)
        val env = MachineEnvironment.builder().disks(snapshotOf(*ids)).build()
        assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, "a", parts, true, machineConfig, env))
        val machine = case.machine!!
        assertTrue(machine.boot(BootConfig.builder().addBootDisk("disk-a").build()))
        if (mode == "hold") tickUntil("起動しない") { machine.state == MachineState.RUNNING && !machine.isBooting }
        return machine
    }

    @Test
    fun `電源を入れたときのディスクの表がマシンに入り、挿し抜きで変わる`() {
        val case = ComputerCase<String>(CaseTier.ADVANCED)
        val parts = withDisk(case.tier)
        val env = MachineEnvironment.builder().disks(snapshotOf("disk-a", "disk-b")).build()
        assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, "a", parts, true, config, env))
        val machine = case.machine!!
        assertEquals(setOf("disk-a", "disk-b"), machine.insertedDiskIds)
        // 起動していない（何もマウントしていない）マシンでは、どれを抜いても止めない
        assertFalse(case.partsChanged(parts, snapshotOf("disk-a")))
        assertEquals(setOf("disk-a"), machine.insertedDiskIds)
        assertFalse(case.partsChanged(parts, snapshotOf("disk-a", "disk-new")))
        assertEquals(setOf("disk-a", "disk-new"), machine.insertedDiskIds)
        assertEquals(ComputerStatus.RUNNING, case.status)
        assertSame(machine, case.machine)
    }

    @Test
    fun `動いている間に根のディスクを抜くと止まり、足りない部品はSTORAGE`() {
        val case = ComputerCase<String>(CaseTier.BASIC)
        val parts = withDisk(case.tier)
        bootedCase(case, parts, "disk-a")
        parts.installed.remove(case.tier.firstSlot(PartKind.STORAGE))
        assertTrue(case.partsChanged(parts, DiskSnapshot.EMPTY))
        assertEquals(ComputerStatus.ERROR, case.status)
        assertEquals(ComputerError.MISSING_PARTS, case.error)
        assertEquals(listOf(PartKind.STORAGE), case.missingParts)
        assertNull(case.machine)
        assertNull(manager["a"])
    }

    @Test
    fun `根でないディスクを抜いても、ディスクを足しても止めない`() {
        val case = ComputerCase<String>(CaseTier.ADVANCED)
        val parts = withDisk(case.tier)
        val machine = bootedCase(case, parts, "disk-a", "disk-b")
        assertFalse(case.partsChanged(parts, snapshotOf("disk-a")))
        assertFalse(case.partsChanged(parts, snapshotOf("disk-a", "disk-new")))
        assertEquals(ComputerStatus.RUNNING, case.status)
        assertSame(machine, case.machine)
        assertEquals(MachineState.RUNNING, machine.state)
    }

    @Test
    fun `ゲストが止めた後は電源が切れていて、根のディスクを抜いても何も起きない`() {
        val case = ComputerCase<String>(CaseTier.BASIC)
        val parts = withDisk(case.tier)
        bootedCase(case, parts, "disk-a", mode = "shutdown")
        tickUntil("止まらない") { case.status == ComputerStatus.OFF }
        assertNull(case.machine)
        assertFalse(case.partsChanged(parts, DiskSnapshot.EMPTY))
        assertEquals(ComputerStatus.OFF, case.status)
        assertEquals(emptyList<PartKind>(), case.missingParts)
    }

    @Test
    fun `CPUと根のディスクが同時に抜けると種類の順に並ぶ`() {
        val case = ComputerCase<String>(CaseTier.ADVANCED)
        val parts = withDisk(case.tier)
        val first = case.tier.firstSlot(PartKind.STORAGE)
        // 2つ目のディスクのスロットにも部品があり、STORAGE 自体は足りている
        parts.installed.add(first + 1)
        bootedCase(case, parts, "disk-a")
        parts.installed.remove(first)
        parts.installed.remove(case.tier.firstSlot(PartKind.CPU))
        assertTrue(case.partsChanged(parts, DiskSnapshot.EMPTY))
        assertEquals(listOf(PartKind.CPU, PartKind.STORAGE), case.missingParts)
    }

    @Test
    fun `ディスクの表が変わらなければ、部品だけを見る`() {
        val case = ComputerCase<String>(CaseTier.ADVANCED)
        val parts = required(case.tier)
        case.turnOn(manager, "a", parts, true, config)
        parts.installed.remove(case.tier.firstSlot(PartKind.STORAGE))
        parts.installed.add(case.tier.firstSlot(PartKind.STORAGE) + 1)
        assertFalse(case.partsChanged(parts, DiskSnapshot.EMPTY))
        assertEquals(ComputerStatus.RUNNING, case.status)
    }

    // ---- 電源の状態と復元（#85） ----

    @TempDir
    lateinit var dir: Path

    private val boot = BootConfig.builder().addBootDisk("none").build()

    /** [condition] がそろうまで manager を tick する（期限なし。止まったときはクラスの @Timeout が割り込む。#916） */
    private fun tickUntil(message: String, condition: () -> Boolean) {
        while (!condition()) {
            manager.tick()
            failOnInterrupt({ message }) { Thread.sleep(1) }
        }
    }

    /**
     * 起動の終わり（`Machine.endBoot`）が積んだ知らせを、ケースに届ける。`endBoot` は同じロックの中で
     * 起動中の印を下ろしてから知らせ（`BootFailed`）を積むので、`!isBooting` を見ただけでは、まだ積まれて
     * いないか、積まれても配られていない。ロックを取り直して `endBoot` の区間が終わったのを待ち、
     * その後の 1 tick で配る（列の 1 台目は必ず配られる）
     */
    private fun deliverBootEndNotifications(machine: Machine) {
        machine.lock.withLock { }
        manager.tick()
    }

    @Test
    fun `電源の状態は表のとおりに変わり、変わったら知らせる`() {
        var changes = 0
        val case = ComputerCase<String>(CaseTier.BASIC, null) { changes++ }
        val parts = required(case.tier)
        case.turnOn(manager, "a", parts, true, config)
        assertTrue(case.poweredOn)
        assertEquals(1, changes)
        // アンロードでは変えない
        case.chunkUnloaded()
        assertTrue(case.poweredOn)
        assertEquals(1, changes)
        case.turnOn(manager, "a", parts, true, config)
        case.turnOff()
        assertFalse(case.poweredOn)
        assertEquals(2, changes)
        // 部品を抜いた・電力が尽きた・CRASHED・ゲストが止めた
        case.turnOn(manager, "a", parts, true, config)
        parts.installed.remove(case.tier.firstSlot(PartKind.CPU))
        assertTrue(case.partsChanged(parts, DiskSnapshot.EMPTY))
        assertFalse(case.poweredOn)
        parts.installed.add(case.tier.firstSlot(PartKind.CPU))
        case.turnOn(manager, "a", parts, true, config)
        assertTrue(case.powerLost())
        assertFalse(case.poweredOn)
        case.turnOn(manager, "a", parts, true, config)
        case.onMachineStateChanged(case.machine!!, MachineState.CRASHED)
        assertFalse(case.poweredOn)
        case.turnOn(manager, "a", parts, true, config)
        case.onMachineStateChanged(case.machine!!, MachineState.STOPPED)
        assertFalse(case.poweredOn)
        // #640: ゲストが止めたら、電源ボタンで切ったときと同じく OFF にしてマシンを外す
        assertEquals(ComputerStatus.OFF, case.status)
        assertNull(case.machine)
        assertNull(manager["a"])
        // #641: 起動に失敗した
        case.turnOn(manager, "a", parts, true, config)
        assertTrue(case.poweredOn)
        case.host.onBootFailed(case.machine!!, BootFailure.NO_BOOT_DISK, "")
        assertFalse(case.poweredOn)
        assertEquals(ComputerStatus.ERROR, case.status)
        assertEquals(ComputerError.BOOT_FAILED, case.error)
        // 部品が足りなければ入らない。セーブデータから読むときは知らせない
        case.turnOff()
        val before = changes
        val other = ComputerCase<String>(CaseTier.BASIC, null) { changes++ }
        other.loadPoweredOn(true)
        assertTrue(other.poweredOn)
        assertEquals(before, changes)
        other.turnOn(manager, "b", Parts(), true, config)
        assertFalse(other.poweredOn)
        assertEquals(before + 1, changes)
    }

    @Test
    fun `電源が入っていたら復元の順番待ちになり、IDがなければつないでから冷えた起動する`() {
        val case = ComputerCase<String>(CaseTier.BASIC)
        assertFalse(case.beginRestore(), "電源が切れていれば待たない")
        case.loadPoweredOn(true)
        assertTrue(case.beginRestore())
        assertTrue(case.isRestorePending)
        assertEquals(ComputerStatus.RUNNING, case.status)
        assertNull(case.machine)
        val steps = ArrayList<String>()
        val ready = ArrayList<Machine>()
        val finished = ArrayList<Triple<Machine, RestoreOutcome, ColdBootCause?>>()
        val onReady = RestoreReady {
            ready += it
            steps += "ready"
        }
        val listener = RestoreListener { m, outcome, cause ->
            // 知らせは起動を受け付けた後に、startRestore の中から同期で届く（#1221）
            steps += "finished(booted=${m.lastBootConfig === boot})"
            finished += Triple(m, outcome, cause)
        }
        case.startRestore(manager, "a", required(case.tier), true, config, MachineEnvironment.DEFAULT, boot, null, ColdBootCause.NO_IDENTITY, onReady, listener)
        assertFalse(case.isRestorePending)
        assertFalse(case.isRestoring, "マシンの復元の経路は通らない")
        val machine = case.machine!!
        assertEquals(listOf(machine), ready)
        assertTrue(machine.lastBootConfig === boot, "起動を受け付けた")
        assertEquals(listOf("ready", "finished(booted=true)"), steps)
        assertEquals(listOf(Triple(machine, RestoreOutcome.COLD_BOOT, ColdBootCause.NO_IDENTITY)), finished)
        // 2回目は何もしない
        case.startRestore(manager, "a", required(case.tier), true, config, MachineEnvironment.DEFAULT, boot, null, ColdBootCause.NO_IDENTITY, onReady, listener)
        assertEquals(1, ready.size)
        assertEquals(1, finished.size)
    }

    @Test
    fun `保存元のない冷えた起動に理由がなければ、状態を触る前に断る`() {
        val case = ComputerCase<String>(CaseTier.BASIC)
        case.loadPoweredOn(true)
        case.beginRestore()
        assertThrows<IllegalArgumentException> {
            case.startRestore(manager, "a", required(case.tier), true, config, MachineEnvironment.DEFAULT, boot, null, null, RestoreReady { error("呼ばない") })
        }
        assertTrue(case.isRestorePending, "順番待ちのまま（呼び手が abandonRestore で抜ける）")
        assertNull(case.machine)
    }

    @Test
    fun `復元で部品が足りなければエラーにして電源を切る`() {
        val case = ComputerCase<String>(CaseTier.BASIC)
        case.loadPoweredOn(true)
        case.beginRestore()
        case.startRestore(
            manager, "a", Parts(), true, config, MachineEnvironment.DEFAULT, boot, null, ColdBootCause.NO_IDENTITY,
            RestoreReady { error("呼ばない") }, RestoreListener { _, _, _ -> error("マシンを作れなければ知らせない") },
        )
        assertEquals(ComputerStatus.ERROR, case.status)
        assertFalse(case.poweredOn)
        assertNull(case.machine)
    }

    @Test
    fun `戻せなければ知らせの後につないで冷えた起動する`() {
        // 冷えた起動が成功するよう、起動できるディスクを使う（起動に失敗するとケースはエラーで電源を切る。#641）
        powerInitDisk("disk-a", "hold")
        val bootable = BootConfig.builder().addBootDisk("disk-a").build()
        val store = MachineSaveStore(dir, MachineIdIndex(), "test")
        val identity = store.assignNewId(MachineOwner("o", 0, 0, 0))!!
        val case = ComputerCase<String>(CaseTier.BASIC)
        case.loadPoweredOn(true)
        case.beginRestore()
        val ready = ArrayList<Machine>()
        val finished = ArrayList<Pair<RestoreOutcome, ColdBootCause?>>()
        case.startRestore(
            manager, "a", required(case.tier), true, config, MachineEnvironment.DEFAULT, bootable,
            RestoreSource(store, identity.id, 3), null, RestoreReady { m -> ready += m },
            RestoreListener { _, outcome, cause -> finished += outcome to cause },
        )
        val machine = case.machine!!
        assertTrue(case.isRestoring)
        assertFalse(machine.boot(boot), "復元の途中は起動しない")
        tickUntil("知らせが来ない") { finished.isNotEmpty() }
        assertEquals(listOf(RestoreOutcome.COLD_BOOT to ColdBootCause.NO_GENERATION), finished)
        assertEquals(listOf(machine), ready)
        assertFalse(case.isRestoring)
        assertTrue(case.poweredOn)
        assertFalse(machine.coldBootAfterRestore(), "ケースがもう始めた")
    }

    @Test
    fun `戻せずに冷えた起動をして失敗したらエラーにして外す`() {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test")
        val identity = store.assignNewId(MachineOwner("o", 0, 0, 0))!!
        lateinit var case: ComputerCase<String>
        val events = BootFailures { case }
        case = ComputerCase(CaseTier.BASIC, events)
        case.loadPoweredOn(true)
        case.beginRestore()
        val finished = ArrayList<Pair<RestoreOutcome, ColdBootCause?>>()
        // 起動部品のない boot なので、復元に失敗した後の冷えた起動も失敗する
        case.startRestore(
            manager, "a", required(case.tier), true, config, MachineEnvironment.DEFAULT, boot,
            RestoreSource(store, identity.id, 3), null, RestoreReady { },
            RestoreListener { _, outcome, cause -> finished += outcome to cause },
        )
        tickUntil("起動の失敗が届かない: ${case.status}") { events.failures.isNotEmpty() }
        assertEquals(listOf(RestoreOutcome.COLD_BOOT to ColdBootCause.NO_GENERATION), finished)
        assertEquals(listOf(BootFailure.NO_BOOT_DISK), events.failures.toList())
        assertEquals(ComputerStatus.ERROR, case.status)
        assertEquals(ComputerError.BOOT_FAILED, case.error)
        assertFalse(case.poweredOn)
        assertFalse(case.isRestorePending)
        assertFalse(case.isRestoring)
        assertNull(case.machine)
        assertNull(manager["a"])
        // ケースの処理の後に中継する
        assertEquals(listOf<Machine?>(null), events.machineAtFailure.toList())
    }

    @Test
    fun `知らせが届く前に電源を切ったら、古いマシンにはつながない`() {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test")
        val identity = store.assignNewId(MachineOwner("o", 0, 0, 0))!!
        val case = ComputerCase<String>(CaseTier.BASIC)
        case.loadPoweredOn(true)
        case.beginRestore()
        val ready = ArrayList<Machine>()
        val finished = ArrayList<RestoreOutcome>()
        case.startRestore(
            manager, "a", required(case.tier), true, config, MachineEnvironment.DEFAULT, boot,
            RestoreSource(store, identity.id, 3), null, RestoreReady { ready += it },
            RestoreListener { _, outcome, _ -> finished += outcome },
        )
        val machine = case.machine!!
        // 前段が終わって知らせを積んだ後でも、取り消しでも、配る前に切ったマシンにはつながない
        Thread.sleep(50)
        case.turnOff()
        tickUntil("知らせが来ない") { finished.isNotEmpty() }
        repeat(3) { manager.tick() }
        // 前段が先に終わっても（冷えた起動待ち）、取り消しが先でも、届くのは取り消しの1回だけ（#576）
        assertEquals(listOf(RestoreOutcome.CANCELLED), finished)
        assertTrue(ready.isEmpty(), "今のマシンでないのでつながない")
        assertFalse(machine.isBooting, "冷えた起動を始めない")
        assertFalse(machine.isRestoring)
        assertFalse(case.poweredOn)
    }

    @Test
    fun `復元の順番待ちの間に電源を切ると、始めない`() {
        val case = ComputerCase<String>(CaseTier.BASIC)
        case.loadPoweredOn(true)
        case.beginRestore()
        case.turnOff()
        assertFalse(case.isRestorePending)
        case.startRestore(
            manager, "a", required(case.tier), true, config, MachineEnvironment.DEFAULT, boot, null, ColdBootCause.NO_IDENTITY,
            RestoreReady { error("呼ばない") }, RestoreListener { _, _, _ -> error("順番待ちでなければ知らせない") },
        )
        assertNull(case.machine)
        assertEquals(ComputerStatus.OFF, case.status)
    }

    /**
     * /sbin/init を kibi-power-wasi（#306）にし、/kpw-mode に [mode] を置いたディスク [id] を起動に使わせる。
     * 戻り値は、/kpw-mode の今の中身を読む関数
     */
    private fun powerInitDisk(id: String, mode: String): () -> String {
        val wasm = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/kibi-power-wasi.wasm")) { "kibi-power-wasi.wasm がない" }
            .use { it.readBytes() }
        val fs = TestMemoryFileSystem()
        fs.createDirectory(VfsPath.parse("/sbin"))
        val nodes = listOf(BootConfig.INIT_PATH to wasm, "/kpw-mode" to mode.toByteArray()).map { (path, bytes) ->
            fs.createFile(VfsPath.parse(path)).also { fs.write(it, 0, bytes, 0, bytes.size) }
        }
        manager.scheduler.hooks.bootVolumes = BootVolumeOpener { disk -> if (disk == id) BootVolume(fs, readOnly = false) else null }
        return {
            val buf = ByteArray(32)
            String(buf, 0, fs.read(nodes[1], 0, buf, 0, buf.size).coerceAtLeast(0))
        }
    }

    /** コンソールの出力を集める（ケースの events。画面に出る文言の確かめ用。#1197） */
    private class Consoles : MachineHost {
        val text = StringBuffer()

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

        override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
            text.append(String(bytes, Charsets.UTF_8))
        }
    }

    @Test
    fun `保存元のない冷えた起動は、理由をケースが覚え、画面にも書く`() {
        val events = Consoles()
        val case = ComputerCase<String>(CaseTier.BASIC, events)
        case.loadPoweredOn(true)
        case.beginRestore()
        case.startRestore(manager, "a", required(case.tier), true, config, MachineEnvironment.DEFAULT, boot, null, ColdBootCause.NO_IDENTITY, RestoreReady { })
        assertEquals(ColdBootCause.NO_IDENTITY, case.coldBootCause)
        tickUntil("画面に理由が出ない: ${events.text}") { events.text.contains("kibi: cold boot: no saved state id") }
        // 電源を切れば消える
        case.turnOff()
        assertNull(case.coldBootCause)
    }

    @Test
    fun `戻せなかった冷えた起動の理由も、ケースが覚え、画面に書く`() {
        powerInitDisk("disk-a", "hold")
        val bootable = BootConfig.builder().addBootDisk("disk-a").build()
        val store = MachineSaveStore(dir, MachineIdIndex(), "test")
        val identity = store.assignNewId(MachineOwner("o", 0, 0, 0))!!
        val events = Consoles()
        val case = ComputerCase<String>(CaseTier.BASIC, events)
        case.loadPoweredOn(true)
        case.beginRestore()
        val finished = ArrayList<ColdBootCause?>()
        case.startRestore(
            manager, "a", required(case.tier), true, config, MachineEnvironment.DEFAULT, bootable,
            RestoreSource(store, identity.id, 3), null, RestoreReady { },
            RestoreListener { _, _, cause -> finished += cause },
        )
        tickUntil("知らせが来ない") { finished.isNotEmpty() }
        assertEquals(ColdBootCause.NO_GENERATION, case.coldBootCause)
        tickUntil("画面に理由が出ない: ${events.text}") { events.text.contains("kibi: cold boot: no saved state") }
    }

    @Test
    fun `冷えた起動の理由はすべて、画面に書く英語の文言を持つ`() {
        for (cause in ColdBootCause.entries) {
            assertTrue(cause.reason.isNotBlank(), "$cause")
            assertEquals("kibi: cold boot: ${cause.reason}", cause.consoleNotice)
        }
        assertEquals(ColdBootCause.entries.size, ColdBootCause.entries.map { it.reason }.toSet().size, "理由の文言が重なっている")
    }

    @Test
    fun `CRASHEDになると、画面に理由を書いてからマシンを外す`() {
        val events = Consoles()
        val case = ComputerCase<String>(CaseTier.BASIC, events)
        val machine = bootedCase(case, withDisk(case.tier), "disk-a")
        crash(machine)
        tickUntil("画面に理由が出ない: ${events.text}") { events.text.contains("kibi: kernel panic") }
        tickUntil("マシンが外れない: ${case.status}") { case.status == ComputerStatus.ERROR }
        assertEquals(ComputerError.CRASHED, case.error)
        assertNull(case.machine)
    }

    @Test
    fun `知らせの前にそろえて外す台も、外す前に画面へ理由が届く`() {
        val events = Consoles()
        val case = ComputerCase<String>(CaseTier.BASIC, events)
        val machine = bootedCase(case, withDisk(case.tier), "disk-a")
        crash(machine)
        // tick を回さずにそろえる（アンロード・サーバーの停止の経路）。外した後は届かないので、外す前に届いていなければならない
        assertTrue(case.settleStoppedMachine())
        assertNull(case.machine)
        assertTrue(events.text.contains("kibi: kernel panic"), "画面に理由が出ない: ${events.text}")
    }

    @Test
    fun `配っていない出力が上限に達していても、CRASHEDの理由は捨てない`() {
        val events = Consoles()
        val case = ComputerCase<String>(CaseTier.BASIC, events)
        val machine = bootedCase(case, withDisk(case.tier), "disk-a")
        // 余白まで詰める（入りきらない行は捨てられる）
        while (machine.writeConsole("${"x".repeat(100)}\n".toByteArray())) Unit
        crash(machine)
        assertTrue(case.settleStoppedMachine())
        assertTrue(events.text.contains("kibi: kernel panic"), "上限で理由が捨てられた: ${events.text}")
    }

    /** 画面をつなぎ、1 tick では書ききれない量 [output] をためる（1 tick に [CRASH_CELLS] セル） */
    private fun busyScreen(machine: Machine, output: String): ScreenDevice {
        val screen = ScreenDevice(TextBuffer(80, 25), 2)
        machine.console.cellsPerTick = CRASH_CELLS
        machine.devices.attach(SCREEN_ADDRESS, screen)
        machine.writeTty(output)
        return screen
    }

    /** 上限まで出したものの後の、最後の行が理由で、メインスレッドが書いたセルが上限と 1 操作の分に収まる */
    private fun assertReasonIsLast(machine: Machine, screen: ScreenDevice) {
        val lines = screen.display.lines().filter { it.isNotEmpty() }
        assertEquals(Machine.CRASH_NOTICE, lines.last(), "$lines")
        val console = machine.console
        assertTrue(console.cellsUsedThisTick <= CRASH_CELLS + screen.screen.width * screen.screen.height, "cells ${console.cellsUsedThisTick}")
        assertEquals(0, console.pendingBytes, "余りは捨てる")
    }

    @Test
    fun `出力がたまったままでも、知らせの前にそろえて外す台の理由は最後に出る`() {
        // 行の途中で切れる・OSC の途中で切れる（端末は BEL まで飲み込む）・見えない色のまま切れる
        for (output in listOf("x".repeat(1500), "\u001b]0;" + "t".repeat(1500), "\u001b[8m\u001b(0" + "\n".repeat(1500))) {
            val case = ComputerCase<String>(CaseTier.BASIC, Consoles())
            val machine = bootedCase(case, withDisk(case.tier), "disk-a")
            val screen = busyScreen(machine, output)
            crash(machine)
            // tick を回さずにそろえる（アンロード・サーバーの停止の経路）
            assertTrue(case.settleStoppedMachine())
            assertNull(case.machine)
            assertReasonIsLast(machine, screen)
            // 後から届くものは書かない
            val shown = screen.display.lines()
            machine.writeConsoleLine("too late")
            repeat(3) { manager.tick() }
            assertEquals(shown, screen.display.lines())
        }
    }

    @Test
    fun `出力がたまったままでも、tickで届くCRASHEDの理由は最後に出て、その tick のセルは上限で止まる`() {
        val case = ComputerCase<String>(CaseTier.BASIC, Consoles())
        val machine = bootedCase(case, withDisk(case.tier), "disk-a")
        val screen = busyScreen(machine, "x".repeat(1500))
        crash(machine)
        manager.tick()
        assertEquals(ComputerStatus.ERROR, case.status)
        assertReasonIsLast(machine, screen)
        val x = screen.display.lines().sumOf { line -> line.count { it == 'x' } }
        assertTrue(x in 1..CRASH_CELLS.toInt(), "たまった出力も上限の中で出す: $x")
    }

    @Test
    fun `知らせの前にそろえて外すとき、コンソール以外の通知は配らない`() {
        val case = ComputerCase<String>(CaseTier.BASIC, Consoles())
        val machine = bootedCase(case, withDisk(case.tier), "disk-a")
        val ran = AtomicInteger()
        // デバイスの Callback（レッドストーン出力など）。外したマシンの通知は、そろえる経路では走らせない（#698）
        machine.postHostCallback { ran.incrementAndGet() }
        crash(machine)
        assertTrue(case.settleStoppedMachine())
        assertEquals(0, ran.get(), "そろえる経路でデバイスの Callback が走った")
    }

    @Test
    fun `保存の終わりを待つ知らせは、最も狭い画面で折り返さない`() {
        val notice = ComputerCase.WAITING_FOR_SAVE_NOTICE
        assertTrue(notice.all { it in ' '..'~' }, notice)
        assertTrue(notice.length <= ScreenTier.entries.minOf { it.maxColumns }, notice)
    }

    @Test
    fun `部品が足りないときの画面の文言は、足りない部品を種類の順に並べる`() {
        assertEquals("", ComputerCase.missingPartsNotice(emptyList()))
        assertEquals("kibi: cannot start: missing CPU", ComputerCase.missingPartsNotice(listOf(PartKind.CPU)))
        assertEquals(
            "kibi: cannot start: missing CPU, RAM, storage, boot firmware",
            ComputerCase.missingPartsNotice(CaseTier.BASIC.missingRequired(Parts())),
        )
    }

    /** 状態の変化を記録する（ケースの events） */
    private class States : MachineHost {
        val states: MutableList<MachineState> = CopyOnWriteArrayList()
        val reboots = AtomicInteger()

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) {
            states += state
        }

        override fun onRebootRequested(machine: Machine) {
            reboots.incrementAndGet()
            super.onRebootRequested(machine)
        }
    }

    /** 起動の失敗の中継を記録する（ケースの events）。届いたときのケースのマシンも覚える */
    private class BootFailures(private val case: () -> ComputerCase<String>) : MachineHost {
        val failures: MutableList<BootFailure> = CopyOnWriteArrayList()
        val machineAtFailure: MutableList<Machine?> = CopyOnWriteArrayList()
        val statusAtFailure: MutableList<ComputerStatus> = CopyOnWriteArrayList()

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

        override fun onBootFailed(machine: Machine, failure: BootFailure, detail: String) {
            machineAtFailure += case().machine
            statusAtFailure += case().status
            failures += failure
        }
    }

    @Test
    fun `起動に失敗したらエラーにしてマシンを外し、電源ボタン1回でまた起動する`() {
        lateinit var case: ComputerCase<String>
        val events = BootFailures { case }
        case = ComputerCase(CaseTier.BASIC, events)
        assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, "a", required(case.tier), true, config))
        val machine = case.machine!!
        // 接続層と同じく、電源を入れた後に起動する（起動部品がないので失敗する）
        assertTrue(machine.boot(boot))
        tickUntil("起動の失敗が届かない: ${case.status}") { events.failures.isNotEmpty() }
        assertEquals(ComputerStatus.ERROR, case.status)
        assertEquals(ComputerError.BOOT_FAILED, case.error)
        assertTrue(case.missingParts.isEmpty())
        // 失敗の種類を覚える（GUI が理由を出す。#1197）
        assertEquals(BootFailure.NO_BOOT_DISK, case.bootFailure)
        assertFalse(case.poweredOn)
        assertNull(case.machine)
        assertNull(manager["a"])
        // ケースの処理の後に中継する（接続層は「マシンが外れた」を見て結線を外す）
        assertEquals(listOf<Machine?>(null), events.machineAtFailure.toList())
        assertEquals(listOf(ComputerStatus.ERROR), events.statusAtFailure.toList())
        // 電源ボタンの1回目で入る（空振りしない）
        assertEquals(ComputerStatus.RUNNING, case.pressPowerButton(manager, "a", required(case.tier), true, config))
        assertTrue(case.poweredOn)
        assertNull(case.error)
        assertNull(case.bootFailure)
        val next = case.machine!!
        assertTrue(next !== machine)
        assertSame(next, manager["a"])
    }

    @Test
    fun `古いマシンや動いているマシンの起動の失敗は無視する`() {
        powerInitDisk("disk-a", "hold")
        val case = ComputerCase<String>(CaseTier.BASIC)
        case.turnOn(manager, "a", withDisk(case.tier), true, config)
        val old = case.machine!!
        case.turnOff()
        case.turnOn(manager, "a", withDisk(case.tier), true, config)
        case.host.onBootFailed(old, BootFailure.NO_BOOT_DISK, "")
        assertEquals(ComputerStatus.RUNNING, case.status)
        assertTrue(case.poweredOn)
        // 知らせが届くまでに起動し直して動いていたら、その起動を巻き込まない
        val machine = case.machine!!
        assertTrue(machine.boot(BootConfig.builder().addBootDisk("disk-a").build()))
        tickUntil("動かない: ${machine.state}") { machine.state == MachineState.RUNNING && !machine.isBooting }
        case.host.onBootFailed(machine, BootFailure.NO_BOOT_DISK, "")
        assertEquals(ComputerStatus.RUNNING, case.status)
        assertSame(machine, case.machine)
        assertTrue(case.poweredOn)
    }

    @Test
    fun `新しい走りの始まりを、電源を入れてマシンを作った後と、今のマシンの再起動でだけ知らせる`() {
        var runs = 0
        var reboots = 0
        lateinit var case: ComputerCase<String>
        val events = object : MachineHost {
            override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

            override fun onRebootRequested(machine: Machine) {
                // 起動し直す（接続層の受け手）より前に知らせる
                reboots++
                assertEquals(1 + reboots, runs)
            }
        }
        case = ComputerCase(CaseTier.BASIC, events, {
            runs++
            assertTrue(case.machine != null && !case.machine!!.isBooting, "マシンを作った後、起動の前")
        })
        // 部品が足りない・マシンを作れないときは始まらない
        assertEquals(ComputerStatus.ERROR, case.turnOn(manager, "a", Parts(), true, config))
        assertEquals(ComputerStatus.ERROR, case.turnOn(null, "a", required(case.tier), true, config))
        assertEquals(0, runs)
        case.turnOn(manager, "a", required(case.tier), true, config)
        assertEquals(1, runs)
        case.turnOn(manager, "a", required(case.tier), true, config)
        assertEquals(1, runs, "もう動いている")
        val old = case.machine!!
        case.host.onRebootRequested(old)
        assertEquals(2, runs)
        case.turnOff()
        assertEquals(2, runs, "電源を切っただけでは始まらない")
        case.turnOn(manager, "a", required(case.tier), true, config)
        assertEquals(3, runs)
        ComputerCase<String>(CaseTier.BASIC, null, { runs++ }).host.onRebootRequested(old)
        assertEquals(3, runs, "外したマシンの遅れた知らせ")
    }

    @Test
    fun `再起動の後に起動に失敗してもエラーにして外す`() {
        powerInitDisk("disk-a", "reboot-once")
        // 1回目の起動の後はディスクを開けなくする（再起動の起動は NO_BOOT_DISK で失敗する）
        val opener = manager.scheduler.hooks.bootVolumes!!
        val opened = AtomicInteger()
        manager.scheduler.hooks.bootVolumes = BootVolumeOpener { disk -> if (opened.getAndIncrement() == 0) opener.open(disk) else null }
        lateinit var case: ComputerCase<String>
        val events = BootFailures { case }
        case = ComputerCase(CaseTier.BASIC, events)
        case.turnOn(manager, "a", withDisk(case.tier), true, config)
        val machine = case.machine!!
        assertTrue(machine.boot(BootConfig.builder().addBootDisk("disk-a").build()))
        tickUntil("起動の失敗が届かない: ${case.status}") { events.failures.isNotEmpty() }
        assertEquals(listOf(BootFailure.NO_BOOT_DISK), events.failures.toList())
        assertEquals(ComputerStatus.ERROR, case.status)
        assertEquals(ComputerError.BOOT_FAILED, case.error)
        assertFalse(case.poweredOn)
        assertNull(case.machine)
        assertNull(manager["a"])
    }

    @Test
    fun `ゲストがkibi_computer_powerで止めたら電源が切れる`() {
        powerInitDisk("disk-a", "shutdown")
        val events = States()
        val case = ComputerCase<String>(CaseTier.BASIC, events)
        assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, "a", withDisk(case.tier), true, config))
        assertTrue(case.poweredOn)
        val machine = case.machine!!
        // 接続層と同じく、電源を入れた後に起動する
        assertTrue(machine.boot(BootConfig.builder().addBootDisk("disk-a").build()))
        tickUntil("止まらない: ${events.states}") { machine.state == MachineState.STOPPED && !case.poweredOn }
        assertEquals(0, events.reboots.get())
        assertEquals(listOf(MachineState.RUNNING, MachineState.STOPPING, MachineState.STOPPED), events.states.toList())
        // #640: 状態の表示も OFF になり、マシンは外れる
        assertEquals(ComputerStatus.OFF, case.status)
        assertNull(case.machine)
        assertNull(manager["a"])
        // 電源ボタンを1回押せば、また起動できる
        assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, "a", withDisk(case.tier), true, config))
        assertTrue(case.poweredOn)
        val next = case.machine!!
        assertTrue(next !== machine)
        assertSame(next, manager["a"])
    }

    @Test
    fun `initが自分で終わったら電源が切れて表示もOFFになる`() {
        // 知らないモードでは init が 2 で終わる
        powerInitDisk("disk-a", "exit")
        val events = States()
        val case = ComputerCase<String>(CaseTier.BASIC, events)
        assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, "a", withDisk(case.tier), true, config))
        val machine = case.machine!!
        assertTrue(machine.boot(BootConfig.builder().addBootDisk("disk-a").build()))
        tickUntil("止まらない: ${events.states}") { case.status == ComputerStatus.OFF }
        assertFalse(case.poweredOn)
        assertNull(case.machine)
        assertNull(manager["a"])
        assertEquals(0, events.reboots.get())
    }

    @Test
    fun `ゲストがkibi_computer_powerで再起動しても電源は切れない`() {
        val modeFile = powerInitDisk("disk-a", "reboot-once")
        val events = States()
        val case = ComputerCase<String>(CaseTier.BASIC, events)
        assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, "a", withDisk(case.tier), true, config))
        val machine = case.machine!!
        assertTrue(machine.boot(BootConfig.builder().addBootDisk("disk-a").build()))
        tickUntil("再起動しない: ${events.states}") {
            events.reboots.get() == 1 && events.states.size >= 4 && !machine.isBooting && !machine.isRebootPending
        }
        assertTrue(case.poweredOn, "再起動の途中の STOPPED では電源を切らない")
        assertEquals(ComputerStatus.RUNNING, case.status, "再起動では表示も変えない")
        assertSame(machine, case.machine)
        assertEquals(listOf(MachineState.RUNNING, MachineState.STOPPING, MachineState.STOPPED, MachineState.RUNNING), events.states.toList())
        // 2回目の起動の init は hold で眠り続ける
        assertEquals("hold", modeFile())
    }

    @Test
    fun `再起動を待つ間はSTOPPEDが先に届いても電源を切らず、期限の後に同じマシンが起動し直す`() {
        // #635: 待ちがあると STOPPED の通知だけが先に配られ、再起動の通知は期限の tick まで来ない
        val modeFile = powerInitDisk("disk-a", "reboot-once")
        val events = States()
        val case = ComputerCase<String>(CaseTier.BASIC, events)
        assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, "a", withDisk(case.tier), true, config))
        val machine = case.machine!!
        // 借りを積んでおき、1回目の再起動から待たせる（借りは boot では戻らない）
        machine.rebootDebt = 4 * RebootBackoff.DEFAULT.decayTicks
        assertTrue(machine.boot(BootConfig.builder().addBootDisk("disk-a").build()))
        tickUntil("待ちに入らない: ${events.states}") { machine.isRebootDeferred }
        machine.awaitTerminationOrFail()
        // 状態の通知は次の tick で配る。待ち（40 tick）の間に STOPPED まで届く
        tickUntil("STOPPED が届かない: ${events.states}") { events.states.size >= 3 }
        assertTrue(machine.isRebootDeferred, "STOPPED が届いた時点でも、まだ待っている")
        assertEquals(MachineState.STOPPED, machine.state)
        assertEquals(listOf(MachineState.RUNNING, MachineState.STOPPING, MachineState.STOPPED), events.states.toList())
        assertEquals(0, events.reboots.get())
        assertTrue(case.poweredOn, "待つ間に STOPPED を受け取っても電源を切らない")
        assertEquals(ComputerStatus.RUNNING, case.status)
        assertSame(machine, case.machine)
        assertSame(machine, manager["a"])
        // 保存: 判定は TRANSIENT のまま（自動保存は前の世代を残す）。tick でしか解けないので、メインスレッドで待つ呼び手は待たない
        assertEquals(SaveReadiness.TRANSIENT, case.saveReadiness())
        assertFalse(case.isSettlingForSave)
        assertNull(case.capture(CapturePolicy.SKIP_IF_TRANSIENT))
        // 待たずに取り出す（アンロード）と、再起動の途中の冷えた起動として書く
        assertTrue(case.prepareUnload())
        val snapshot = case.capture(CapturePolicy.KILL_TRANSIENT)!!.build(UUID.randomUUID(), 1, "test")
        assertEquals(ColdBootReason.REBOOT_PENDING, snapshot.coldBootReason)
        assertEquals(emptyList<Int>(), snapshot.killedPids)
        case.endQuiesce()
        // 期限の前の tick でも、電源も表示も変わらない
        repeat(5) {
            manager.tick()
            assertTrue(machine.isRebootDeferred)
            assertTrue(case.poweredOn)
            assertEquals(ComputerStatus.RUNNING, case.status)
        }
        tickUntil("起動し直さない: ${events.states}") {
            events.reboots.get() == 1 && events.states.size >= 4 && !machine.isBooting && !machine.isRebootPending
        }
        assertTrue(case.poweredOn)
        assertEquals(ComputerStatus.RUNNING, case.status)
        assertSame(machine, case.machine)
        assertEquals(listOf(MachineState.RUNNING, MachineState.STOPPING, MachineState.STOPPED, MachineState.RUNNING), events.states.toList())
        assertEquals("hold", modeFile())
    }

    // ---- 止まったマシンを知らせの前にそろえる（#698） ----

    /** [machine] をカーネルの不整合で CRASHED にする（知らせは次の tick まで配らない） */
    private fun crash(machine: Machine) {
        machine.lock.withLock { machine.inconsistencyLocked("テスト") }
        assertEquals(MachineState.CRASHED, machine.state)
    }

    @Test
    fun `CRASHEDの知らせの前にそろえると、エラーにして電源を切り、後の知らせで二重にならない`() {
        var changes = 0
        val events = States()
        val case = ComputerCase<String>(CaseTier.BASIC, events) { changes++ }
        val machine = bootedCase(case, withDisk(case.tier), "disk-a")
        assertTrue(case.poweredOn)
        val before = changes
        crash(machine)
        // 知らせの前は、まだ動いている表示のまま。写しは取らない
        assertEquals(ComputerStatus.RUNNING, case.status)
        assertNull(case.capture(CapturePolicy.KILL_TRANSIENT))
        assertNull(case.capture(CapturePolicy.SKIP_IF_TRANSIENT))
        assertFalse(case.isSettlingForSave)
        assertTrue(case.settleStoppedMachine())
        assertEquals(ComputerStatus.ERROR, case.status)
        assertEquals(ComputerError.CRASHED, case.error)
        assertFalse(case.poweredOn)
        assertNull(case.machine)
        assertNull(manager["a"])
        assertEquals(before + 1, changes)
        assertEquals(1, events.states.count { it == MachineState.CRASHED }, "events に中継していない: ${events.states}")
        // 2回目は何もしない。後で届く知らせも外したマシンのものなので捨てる
        assertFalse(case.settleStoppedMachine())
        repeat(5) { manager.tick() }
        assertEquals(before + 1, changes)
        assertEquals(1, events.states.count { it == MachineState.CRASHED }, "二重に届いた: ${events.states}")
        assertEquals(ComputerError.CRASHED, case.error)
    }

    @Test
    fun `写した後にCRASHEDになった台も、そろえると電源が切れる`() {
        val case = ComputerCase<String>(CaseTier.BASIC, States())
        val machine = bootedCase(case, withDisk(case.tier), "disk-a")
        assertTrue(case.prepareUnload())
        assertNotNull(case.capture(CapturePolicy.KILL_TRANSIENT))
        crash(machine)
        assertTrue(case.settleStoppedMachine())
        assertFalse(case.poweredOn)
        assertEquals(ComputerError.CRASHED, case.error)
        assertNull(manager["a"])
    }

    /**
     * 状態表の S11×E10・S12×E10: 止まった・CRASHED の知らせがケースに届く前は、表示が RUNNING のままなので、電源ボタンは `turnOff`。
     * CRASHED でも ERROR でなく OFF になり、後で届く知らせは外したマシンのものなので捨てる
     */
    @Test
    fun `止まった・CRASHEDの知らせが届く前に電源を切ると、どちらもOFFにして後の知らせは捨てる`() {
        for (crashed in listOf(false, true)) {
            val case = ComputerCase<String>(CaseTier.BASIC, States())
            val parts = withDisk(case.tier)
            val machine = bootedCase(case, parts, "disk-a")
            if (crashed) {
                crash(machine)
            } else {
                machine.stop()
                machine.awaitTerminationOrFail()
                assertEquals(MachineState.STOPPED, machine.state)
            }
            assertEquals(ComputerStatus.RUNNING, case.status, "知らせの前（crashed=$crashed）")
            assertEquals(ComputerStatus.OFF, case.pressPowerButton(manager, "a", parts, true, config))
            assertNull(case.error)
            assertFalse(case.poweredOn)
            assertNull(case.machine)
            assertNull(manager["a"])
            repeat(5) { manager.tick() }
            assertEquals(ComputerStatus.OFF, case.status, "後の知らせで表示が変わった（crashed=$crashed）")
            assertNull(case.error)
        }
    }

    /**
     * 状態表の S11×E18・S12×E18: 止まった・CRASHED の知らせがケースに届く前は、表示が RUNNING のままなので、起動に要る部品を抜くと
     * `partsChanged` は同じ判定を通る。マシンを外して `MISSING_PARTS`（足りない部品はそのまま）にし、電源を切る。
     * 後で届く知らせは外したマシンのものなので捨てる（表示は ERROR のまま、CRASHED・OFF に変わらない）
     */
    @Test
    fun `止まった・CRASHEDの知らせが届く前に必須の部品を抜くと、MISSING_PARTSにして後の知らせは捨てる`() {
        for (crashed in listOf(false, true)) {
            val case = ComputerCase<String>(CaseTier.BASIC, States())
            val parts = withDisk(case.tier)
            val machine = bootedCase(case, parts, "disk-a")
            if (crashed) {
                crash(machine)
            } else {
                machine.stop()
                machine.awaitTerminationOrFail()
                assertEquals(MachineState.STOPPED, machine.state)
            }
            assertEquals(ComputerStatus.RUNNING, case.status, "知らせの前（crashed=$crashed）")
            assertTrue(case.poweredOn)
            parts.installed.remove(case.tier.firstSlot(PartKind.CPU))
            assertTrue(case.partsChanged(parts, snapshotOf("disk-a")), "crashed=$crashed")
            assertEquals(ComputerStatus.ERROR, case.status)
            assertEquals(ComputerError.MISSING_PARTS, case.error)
            assertEquals(listOf(PartKind.CPU), case.missingParts)
            assertFalse(case.poweredOn)
            assertNull(case.machine)
            assertNull(manager["a"])
            repeat(5) { manager.tick() }
            assertEquals(ComputerStatus.ERROR, case.status, "後の知らせで表示が変わった（crashed=$crashed）")
            assertEquals(ComputerError.MISSING_PARTS, case.error)
            assertEquals(listOf(PartKind.CPU), case.missingParts)
        }
    }

    /**
     * 状態表の S14×E10: FULL でないチャンクで休止した台（`chunkUnloaded` が印と表示だけを下ろし、`poweredOn` は真のまま）は、
     * 表示が OFF なので電源ボタンは `turnOn`。復元はせず、新しく起動する。部品が足りなければ S02 にして電源を切る
     */
    @Test
    fun `FULLでないチャンクで休止した台は、電源ボタンで復元せずに新しく起動し、部品が足りなければ電源を切る`() {
        val case = ComputerCase<String>(CaseTier.BASIC)
        case.loadPoweredOn(true)
        assertTrue(case.beginRestore())
        // S04×E02 → S14
        case.chunkUnloaded()
        assertEquals(ComputerStatus.OFF, case.status)
        assertTrue(case.poweredOn)
        assertFalse(case.isRestorePending)
        assertNull(case.machine)
        assertEquals(ComputerStatus.RUNNING, case.pressPowerButton(manager, "a", required(case.tier), true, config))
        val machine = case.machine!!
        assertSame(machine, manager["a"])
        assertFalse(case.isRestoring, "復元の経路は通らない")
        assertFalse(case.isRestorePending)
        assertTrue(case.poweredOn)
        // 動いている台の E02 も S14 になる。部品が足りなければ電源を切る
        case.chunkUnloaded()
        assertNull(manager["a"])
        assertTrue(case.poweredOn)
        assertEquals(ComputerStatus.ERROR, case.pressPowerButton(manager, "a", Parts(), true, config))
        assertEquals(ComputerError.MISSING_PARTS, case.error)
        assertFalse(case.poweredOn)
        assertNull(case.machine)
    }

    @Test
    fun `止まったSTOPPEDの台は、知らせの前にそろえるとOFFにして電源を切る`() {
        val events = States()
        val case = ComputerCase<String>(CaseTier.BASIC, events)
        val machine = bootedCase(case, withDisk(case.tier), "disk-a")
        machine.stop()
        machine.awaitTerminationOrFail()
        assertEquals(MachineState.STOPPED, machine.state)
        assertTrue(case.poweredOn, "知らせの前")
        assertTrue(case.settleStoppedMachine())
        assertEquals(ComputerStatus.OFF, case.status)
        assertFalse(case.poweredOn)
        assertNull(manager["a"])
        assertEquals(MachineState.STOPPED, events.states.last())
        val delivered = events.states.size
        repeat(5) { manager.tick() }
        assertEquals(delivered, events.states.size, "外した後の知らせが届いた: ${events.states}")
    }

    @Test
    fun `動いている・再起動の途中・マシンがない台は、そろえても何もしない`() {
        val case = ComputerCase<String>(CaseTier.BASIC, States())
        assertFalse(case.settleStoppedMachine(), "マシンがない")
        val machine = bootedCase(case, withDisk(case.tier), "disk-a")
        assertFalse(case.settleStoppedMachine(), "動いている")
        assertSame(machine, case.machine)
        assertTrue(machine.reboot())
        machine.awaitTerminationOrFail()
        assertTrue(machine.isRebootPending)
        assertFalse(case.settleStoppedMachine(), "再起動の途中")
        assertTrue(case.poweredOn)
        assertSame(machine, case.machine)
        tickUntil("起動し直さない") { machine.state == MachineState.RUNNING && !machine.isBooting }
        assertFalse(case.settleStoppedMachine())
        assertEquals(ComputerStatus.RUNNING, case.status)
    }

    @Test
    fun `復元の途中の台は、STOPPEDでもそろえても何もしない`() {
        // 復元の途中は、マシンが止まっていて STOPPED のまま知らせを出さない。ここで電源を切ると、復元を取り消してしまう
        val store = MachineSaveStore(dir, MachineIdIndex(), "test")
        val identity = store.assignNewId(MachineOwner("o", 0, 0, 0))!!
        val case = ComputerCase<String>(CaseTier.BASIC)
        case.loadPoweredOn(true)
        case.beginRestore()
        val finished = ArrayList<RestoreOutcome>()
        case.startRestore(
            manager, "a", required(case.tier), true, config, MachineEnvironment.DEFAULT, boot,
            RestoreSource(store, identity.id, 3), null, RestoreReady { },
            RestoreListener { _, outcome, _ -> finished += outcome },
        )
        val machine = case.machine!!
        // 終わりの知らせは tick で配るので、まだ返っていない
        assertTrue(case.isRestoring)
        assertEquals(MachineState.STOPPED, machine.state)
        assertFalse(case.settleStoppedMachine(), "復元の途中")
        assertTrue(case.poweredOn)
        assertSame(machine, case.machine)
        assertTrue(case.isRestoring, "復元を取り消していない")
        tickUntil("知らせが来ない") { finished.isNotEmpty() }
        assertEquals(listOf(RestoreOutcome.COLD_BOOT), finished)
    }

    @Test
    fun `起動の手順の途中の台は、STOPPEDでもそろえても何もしない`() {
        powerInitDisk("disk-a", "hold")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        // 起動の手順（init を作る前）で止める。この間は STOPPED のまま、起動中の印が立っている
        manager.scheduler.hooks.beforeInitExec = {
            entered.countDown()
            release.await()
        }
        val case = ComputerCase<String>(CaseTier.BASIC, States())
        val env = MachineEnvironment.builder().disks(snapshotOf("disk-a")).build()
        assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, "a", withDisk(case.tier), true, config, env))
        val machine = case.machine!!
        try {
            assertTrue(machine.boot(BootConfig.builder().addBootDisk("disk-a").build()))
            tickUntil("起動の手順に入らない") { entered.count == 0L }
            assertTrue(machine.isBooting)
            assertEquals(MachineState.STOPPED, machine.state)
            assertFalse(case.settleStoppedMachine(), "起動の途中")
            assertTrue(case.poweredOn)
            assertSame(machine, case.machine)
        } finally {
            release.countDown()
        }
        tickUntil("起動しない") { machine.state == MachineState.RUNNING && !machine.isBooting }
        assertFalse(case.settleStoppedMachine())
        assertTrue(case.poweredOn)
        assertEquals(ComputerStatus.RUNNING, case.status)
    }

    @Test
    fun `起動を待たせる口で止めた台は起動中のまま取り出され、口を閉じると起動し終える`() {
        // #1101: テスト用の口（holdBootForTest）は、起動の手順を頭で待たせる。その間は起動中で、冷えた起動（BOOTING）の写しになる
        powerInitDisk("disk-a", "hold")
        val case = ComputerCase<String>(CaseTier.BASIC, States())
        val env = MachineEnvironment.builder().disks(snapshotOf("disk-a")).build()
        assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, "a", withDisk(case.tier), true, config, env))
        val machine = case.machine!!
        val hold = machine.holdBootForTest()
        try {
            assertTrue(machine.boot(BootConfig.builder().addBootDisk("disk-a").build()))
            // 口を閉じるまでは起動し終えない（何 tick 回しても）
            repeat(20) {
                manager.tick()
                failOnInterrupt({ "tick の間に割り込まれた" }) { Thread.sleep(1) }
            }
            assertTrue(machine.isBooting)
            assertEquals(MachineState.STOPPED, machine.state)
            assertTrue(case.prepareUnload())
            val snapshot = try {
                case.capture(CapturePolicy.KILL_TRANSIENT)!!.build(UUID.randomUUID(), 1, "test")
            } finally {
                case.endQuiesce()
            }
            assertEquals(ColdBootReason.BOOTING, snapshot.coldBootReason)
            assertTrue(snapshot.sections.isEmpty(), "冷えた写しは KILLED 節だけ: ${snapshot.sections}")
            assertTrue(machine.isBooting, "取り出しは起動を止めない")
        } finally {
            hold.close()
        }
        hold.close() // 何度閉じてもよい
        tickUntil("起動しない") { machine.state == MachineState.RUNNING && !machine.isBooting }
        assertEquals(ComputerStatus.RUNNING, case.status)
    }

    @Test
    fun `起動を待たせる口で止めた台は、閉じなくてもstopで待ちが解けて止まる`() {
        powerInitDisk("disk-a", "hold")
        val case = ComputerCase<String>(CaseTier.BASIC, States())
        val env = MachineEnvironment.builder().disks(snapshotOf("disk-a")).build()
        assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, "a", withDisk(case.tier), true, config, env))
        val machine = case.machine!!
        val hold = machine.holdBootForTest()
        try {
            assertTrue(machine.boot(BootConfig.builder().addBootDisk("disk-a").build()))
            assertTrue(machine.isBooting)
            machine.stop()
            // 口は閉じていないが、取り消しで待ちが解け、init を作らずに起動を終える
            tickUntil("起動の取り消しで止まらない") { !machine.isBooting }
            assertEquals(MachineState.STOPPED, machine.state)
            // 取り消した起動は失敗の知らせを出さない（状態表の E14「`stop` で取り消した起動」）
            deliverBootEndNotifications(machine)
            assertNull(case.error, "取り消した起動を失敗として知らせた")
            assertTrue(managerErrors.isEmpty(), "$managerErrors")
            assertTrue(machine.boot(BootConfig.builder().addBootDisk("disk-a").build()), "止まった後は起動を受け付ける")
            machine.stop()
            tickUntil("2 回目の起動の取り消しで止まらない") { !machine.isBooting }
            deliverBootEndNotifications(machine)
            assertNull(case.error, "2 回目の取り消しを失敗として知らせた")
        } finally {
            hold.close()
        }
        machine.awaitTerminationOrFail()
    }

    @Test
    fun `起動を待たせる口の待ちは、割り込まれると印を戻して起動を続けない答えを返す`() {
        // #1101: 割り込まれた待ちは false を返し、BootSequence は beginBoot に進まずに取り消しとして終える
        powerInitDisk("disk-a", "hold")
        val case = ComputerCase<String>(CaseTier.BASIC, States())
        val env = MachineEnvironment.builder().disks(snapshotOf("disk-a")).build()
        assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, "a", withDisk(case.tier), true, config, env))
        val machine = case.machine!!
        val hold = machine.holdBootForTest()
        try {
            assertTrue(machine.boot(BootConfig.builder().addBootDisk("disk-a").build()))
            assertTrue(machine.isBooting)
            // 起動中（取り消しの信号がまだ終わっていない）の待ちを、印を立てたこのスレッドで呼ぶ
            Thread.currentThread().interrupt()
            val proceed = try {
                machine.awaitBootHold()
            } finally {
                assertTrue(Thread.interrupted(), "割り込みの印を戻していない")
            }
            assertFalse(proceed)
        } finally {
            hold.close()
        }
        // 閉じていない口がない台の待ちは、すぐに続けてよい答えを返す
        assertTrue(machine.awaitBootHold())
        tickUntil("起動しない") { machine.state == MachineState.RUNNING && !machine.isBooting }
    }

    @Test
    fun `起動に失敗したSTOPPEDの台は、知らせの前にそろえるとBOOT_FAILEDでなくOFFになる`() {
        // 知らせ（onBootFailed）が届く前の台。ここを通ると表示は OFF になる（どちらもマシンを外して電源が切れるので、セーブデータには違いが出ない）
        val case = ComputerCase<String>(CaseTier.BASIC, States())
        assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, "a", required(case.tier), true, config))
        val machine = case.machine!!
        // 起動部品のない boot なので、起動に失敗して STOPPED のまま止まる。tick は回さない（知らせは配らない）
        assertTrue(machine.boot(boot))
        while (machine.isBooting) failOnInterrupt({ "起動の手順が終わらない" }) { Thread.sleep(1) }
        assertEquals(MachineState.STOPPED, machine.state)
        assertTrue(case.poweredOn, "知らせの前")
        assertTrue(case.settleStoppedMachine())
        assertEquals(ComputerStatus.OFF, case.status)
        assertNull(case.error)
        assertFalse(case.poweredOn)
        assertNull(case.machine)
        assertNull(manager["a"])
    }

    @Test
    fun `CRASHEDでそろえた台の原因は、マネージャーの出し先に1回だけ出て、後の知らせで重ならない`() {
        val case = ComputerCase<String>(CaseTier.BASIC, States())
        val machine = bootedCase(case, withDisk(case.tier), "disk-a")
        crash(machine)
        assertTrue(case.settleStoppedMachine())
        assertEquals(1, managerErrors.size, "原因が出ていない: $managerErrors")
        assertTrue(managerErrors[0].first.contains("カーネルの不整合"), "$managerErrors")
        assertNull(case.machine)
        // 2回目は外した後なので、出さない
        assertFalse(case.settleStoppedMachine())
        // アンロード・FULL でなくなった経路では tick が回り、外した後も CRASHED の知らせが配られる。原因は重ねて出さない
        repeat(5) { manager.tick() }
        assertEquals(1, managerErrors.size, "二重に出た: $managerErrors")
    }

    @Test
    fun `そろえずにCRASHEDの知らせが届いた台の原因も、マネージャーの出し先に1回だけ出る`() {
        val case = ComputerCase<String>(CaseTier.BASIC, States())
        val machine = bootedCase(case, withDisk(case.tier), "disk-a")
        crash(machine)
        tickUntil("知らせが届かない") { case.machine == null }
        assertEquals(ComputerError.CRASHED, case.error)
        assertEquals(1, managerErrors.size, "$managerErrors")
        assertFalse(case.settleStoppedMachine())
        repeat(3) { manager.tick() }
        assertEquals(1, managerErrors.size, "$managerErrors")
    }

    @Test
    fun `ゲストが止めたSTOPPEDでは、原因の出し先を呼ばない`() {
        val case = ComputerCase<String>(CaseTier.BASIC, States())
        val machine = bootedCase(case, withDisk(case.tier), "disk-a")
        machine.stop()
        machine.awaitTerminationOrFail()
        assertTrue(case.settleStoppedMachine())
        repeat(3) { manager.tick() }
        assertTrue(managerErrors.isEmpty(), "$managerErrors")
    }

    /**
     * init（ブロッキング型）が最初にコンソールへ書いたところで、そのスレッドを止めておいて起動する（カーネルロックの外。
     * 割り込まれても門が開くまで待つ）。返した `stop` で止めると、スレッドが終わり切らないので STOPPING のまま残る。門を開けると終わる
     */
    private inner class HeldInit(case: ComputerCase<String>) {
        private val atGate = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val machine: Machine

        init {
            val first = java.util.concurrent.atomic.AtomicBoolean(true)
            manager.scheduler.hooks.beforeConsoleFlush = { _, _ ->
                if (first.compareAndSet(true, false)) {
                    atGate.countDown()
                    gate.awaitKeepingInterrupt()
                }
            }
            machine = bootedCase(case, withDisk(case.tier), "disk-a")
            atGate.awaitOrFail("init がコンソールに書かない")
        }

        fun stop(stopper: () -> Unit) {
            stopper()
            assertEquals(MachineState.STOPPING, machine.state, "スレッドが終わり切る前")
        }

        fun release() {
            manager.scheduler.hooks.beforeConsoleFlush = null
            gate.countDown()
        }
    }

    @Test
    fun `ゲストが止めた直後のSTOPPINGの台も、そろえると写す前に電源を切る`() {
        val events = States()
        val case = ComputerCase<String>(CaseTier.BASIC, events)
        val held = HeldInit(case)
        val machine = held.machine
        try {
            held.stop { machine.stop() }
            // ブロッキング型のプロセスが残るので、保存の待ちは待たない（待たずに写すと、init を殺した冷えた起動の世代になる）
            assertEquals(SaveReadiness.UNSAVEABLE, machine.saveReadiness())
            assertFalse(case.isSettlingForSave)
            assertTrue(case.poweredOn, "知らせの前")
            assertTrue(case.prepareUnload())
            assertTrue(case.settleStoppedMachine())
            assertEquals(ComputerStatus.OFF, case.status)
            assertFalse(case.poweredOn)
            assertNull(case.machine)
            assertNull(manager["a"])
            assertNull(case.capture(CapturePolicy.KILL_TRANSIENT), "外した後は写さない")
            assertEquals(MachineState.STOPPED, events.states.last())
        } finally {
            held.release()
        }
        machine.awaitTerminationOrFail()
        val delivered = events.states.size
        repeat(5) { manager.tick() }
        assertEquals(delivered, events.states.size, "外した後の知らせが届いた: ${events.states}")
        assertFalse(case.poweredOn)
    }

    @Test
    fun `再起動の途中のSTOPPINGの台は、そろえても何もしない`() {
        val case = ComputerCase<String>(CaseTier.BASIC, States())
        val held = HeldInit(case)
        val machine = held.machine
        try {
            held.stop { assertTrue(machine.reboot()) }
            assertTrue(machine.isRebootPending)
            assertFalse(case.settleStoppedMachine(), "再起動の途中")
            assertTrue(case.poweredOn)
            assertSame(machine, case.machine)
        } finally {
            held.release()
        }
        tickUntil("起動し直さない") { machine.state == MachineState.RUNNING && !machine.isBooting && !machine.isRebootPending }
        assertTrue(case.poweredOn)
        assertEquals(ComputerStatus.RUNNING, case.status)
    }

    private companion object {
        /** [busyScreen] で 1 tick に書けるセルの数 */
        const val CRASH_CELLS = 100L
    }
}
