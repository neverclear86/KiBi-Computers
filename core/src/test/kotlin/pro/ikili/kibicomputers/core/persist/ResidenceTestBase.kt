package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.computer.CaseTier
import pro.ikili.kibicomputers.core.computer.ComputerCase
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
import pro.ikili.kibicomputers.core.kernel.eventuallyAfter
import pro.ikili.kibicomputers.core.kernel.failOnInterrupt
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.shutdownInCleanup
import pro.ikili.kibicomputers.core.kernel.time.ManualClock
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.machine.MachineErrorListener
import pro.ikili.kibicomputers.core.machine.MachineManager
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch

/**
 * 台の保存のテスト（[MachineResidenceTest]・[MachineResidencesTest]）の土台: 偽の宿主（[FakeHost]）と、本物の置き場・本物のマシン。
 * 書き込みは [ManualSaveExecutor] で手で進め、順は状態だけで作る
 */
abstract class ResidenceTestBase {
    @TempDir
    lateinit var dir: Path

    protected val p = MachineOwner("minecraft:overworld", 0, 64, 0)
    protected val q = MachineOwner("minecraft:overworld", 16, 64, 0)

    /** スケジューラと保存の置き場で共有する、モジュールの置き場（#1285） */
    private val modules = MemoryModuleStore()
    internal var jobs = ManualSaveExecutor()
    protected var currentStore: MachineSaveStore? = null
    protected abstract val services: ResidenceServices
    private val managerCreated = lazy(::newManager)
    protected val manager by managerCreated

    /** あれば、開くまで台の起動が終わらない */
    @Volatile
    protected var bootGate: CountDownLatch? = null

    @AfterEach
    fun tearDown() {
        bootGate?.countDown()
        if (managerCreated.isInitialized()) manager.shutdownInCleanup()
    }

    /** 終わった書き込みを、台に返す */
    protected abstract fun receive()

    // ---- 偽の宿主 ----

    class FakeHost(position: MachineOwner?, private val case: ComputerCase<*>, private val starter: () -> RestoreStarter) : ResidenceHost {
        /** 位置を聞かれたら投げる */
        var failPosition: Throwable? = null
        override val position: MachineOwner? = position
            get() = failPosition?.let { throw it } ?: field
        override var isGone = false

        /** 動かしてよいかを聞かれたら投げる */
        var failMayRun: Throwable? = null
        override var mayRun = true
            get() = failMayRun?.let { throw it } ?: field

        /** 未保存の印を付けようとしたら投げる */
        var failMark: Throwable? = null
        var marks = 0
        val connected = ArrayList<Boolean>()
        var disconnects = 0

        /** 停止のそろえ（変更の知らせを出すほう）の回数 */
        var stopSettles = 0

        override fun markUnsaved() {
            failMark?.let { throw it }
            marks++
        }

        override fun prepareRestore(): RestoreStarter = starter()

        override fun connect(machine: Machine, fromSave: Boolean) {
            connected += fromSave
        }

        override fun disconnect() {
            disconnects++
        }

        override fun noticeWaitingForSave(): Boolean = true

        override fun settleStoppedQuietly(): Boolean = case.settleStoppedMachine()

        override fun settleStoppedForStop() {
            stopSettles++
            if (case.settleStoppedMachine()) markUnsaved()
        }
    }

    /** 宿主 1 つと、その台 */
    internal inner class Rig(val at: MachineOwner) {
        var failPreparation: Throwable? = null

        /** 復元の用意のときに呼ぶ */
        var onPrepare: () -> Unit = {}
        val case: ComputerCase<MachineOwner> = ComputerCase(CaseTier.BASIC, null, ::startNewRun)
        internal val host = newHost()
        val residence: MachineResidence = MachineResidence(host, case, services)

        private fun startNewRun() = residence.discardPreviousRun()

        fun newHost(position: MachineOwner = at) = FakeHost(position, case) {
            onPrepare()
            failPreparation?.let { throw it }
            RestoreStarter { source, cause, onReady, finished ->
                case.startRestore(manager, at, ALL_PARTS, true, MachineConfig.DEFAULT, environment, boot, source, cause, onReady, finished)
            }
        }

        fun load(id: String?, generation: Long?, epoch: Long?, poweredOn: Boolean = false) {
            case.loadPoweredOn(poweredOn)
            residence.load(SavedReference(id, generation, epoch))
        }

        /** 電源を入れて、init が眠る（待ちに入る）まで待つ */
        fun powerOn(): Machine {
            assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, at, ALL_PARTS, true, MachineConfig.DEFAULT, environment))
            val machine = case.machine!!
            // READY だけでは足りない: 起動する前も、init が一度も走っていなくても（CREATED・スレッドのない RUNNABLE）真になり、
            // その後の保存の間に走り出した init が、写しの中で殺される（#1413）
            eventuallyAfter(
                describe = { "init が眠らない: ${case.saveReadiness()} ${machine.describeProcesses()}" },
                cause = { assertTrue(machine.boot(boot)) },
                step = ::advance,
            ) { !machine.isBooting && machine.processState(1) == ProcessState.WAITING_EVENT && case.saveReadiness() == SaveReadiness.READY }
            return machine
        }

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

    protected val boot = BootConfig.builder().addBootDisk(DISK).build()

    /** 時計は進めないので、眠った init は起きない（起きると、保存の写しの中で走っていることがある） */
    protected val environment by lazy {
        MachineEnvironment.builder().disks(DiskSnapshot.of(mapOf(DISK to ResolvedDisk(dir.resolve(DISK), 1L shl 20, 64)))).clock(ManualClock()).build()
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
        manager.scheduler.hooks.bootVolumes = BootVolumeOpener { disk ->
            bootGate?.await()
            if (disk == DISK) BootVolume(fs, readOnly = false) else null
        }
        return manager
    }

    /** 書き込みの仕事を進めて 1 tick 進める */
    private fun advance() {
        jobs.runAll()
        manager.tick()
    }

    /** [advance] を回して [condition] を待つ（期限なし。止まったときはクラスの @Timeout が割り込む） */
    protected fun tickUntil(message: String, condition: () -> Boolean) {
        while (!condition()) {
            advance()
            failOnInterrupt({ message }) { Thread.sleep(1) }
        }
    }

    /** 置き場を開く（もう開いていれば、同じ根で開き直す。書いていない仕事は捨てる） */
    internal fun openStore(): MachineSaveStore {
        jobs = ManualSaveExecutor()
        return MachineSaveStore(dir.resolve("machines"), MachineIdIndex(), "test", jobs, modules = modules).also { currentStore = it }
    }

    /** [owner] の台のディレクトリを作ってから置き場を開く（claim が `owner.bin` の読みを待つ） */
    protected fun unreadId(owner: MachineOwner = p): UUID {
        val id = UUID.randomUUID()
        OwnerRecord.write(dir.resolve("machines").resolve(id.toString()).resolve(OwnerRecord.FILE_NAME), OwnerRecord(0, owner))
        openStore()
        return id
    }

    internal fun exists(identity: MachineIdentity) = Files.exists(currentStore!!.generationFile(identity.id, identity.generation))

    protected companion object {
        const val DISK = "disk-a"
        val ALL_PARTS = object : InstalledParts {
            override fun isInstalled(slot: Int): Boolean = true
        }
    }
}
