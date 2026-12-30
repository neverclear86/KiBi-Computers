package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.api.device.Device
import pro.ikili.kibicomputers.api.device.DeviceMethods
import pro.ikili.kibicomputers.core.device.DeviceHandle
import pro.ikili.kibicomputers.core.device.DeviceInfo
import pro.ikili.kibicomputers.core.kernel.boot.BootVolume
import pro.ikili.kibicomputers.core.kernel.boot.BootVolumeOpener
import pro.ikili.kibicomputers.core.kernel.fd.StdioSource
import pro.ikili.kibicomputers.core.kernel.fd.StdioSpec
import pro.ikili.kibicomputers.core.kernel.io.ByteStream
import pro.ikili.kibicomputers.core.kernel.obj.HandleRights
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.ProcessObject
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnGroup
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.tty.TtySize
import pro.ikili.kibicomputers.core.kernel.vfs.DevFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.FileType
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.kernel.vfs.OpenFile
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.ColdBootCause
import pro.ikili.kibicomputers.core.persist.MachineIdIndex
import pro.ikili.kibicomputers.core.persist.MachineIdentity
import pro.ikili.kibicomputers.core.persist.MachineOwner
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.RestoreListener
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.RestoreRequest
import pro.ikili.kibicomputers.core.persist.RestoreSource
import pro.ikili.kibicomputers.core.persist.SaveReadiness
import pro.ikili.kibicomputers.core.runtime.InterpreterReason
import pro.ikili.kibicomputers.core.runtime.InterpreterUse
import pro.ikili.kibicomputers.core.runtime.WasmInstance
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmInstanceState
import pro.ikili.kibicomputers.core.runtime.WasmLinkException
import pro.ikili.kibicomputers.core.runtime.WasmModule
import pro.ikili.kibicomputers.core.runtime.WasmRuntime
import pro.ikili.kibicomputers.core.runtime.WasmTableBudget
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.endive.WrittenPagesMemory
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 保存データからの復元（#85、ADR 0085）: `prompt-wasi.wasm` が入力を待っているところを書き、新しいマシンに戻して続きを動かす。
 * 戻せないときの冷えた起動・取り消し・表に入れる途中の失敗・止めている間の振る舞いも確かめる
 */
@Timeout(10, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
class MachineRestoreTest {
    @TempDir
    lateinit var dir: Path

    /** スケジューラと保存の置き場で共有する、モジュールの置き場（#1285） */
    private val modules = MemoryModuleStore()

    private val limit = Duration.ofSeconds(120)
    private val owner = MachineOwner("minecraft:overworld", 0, 64, 0)

    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/$name")) { "$name がリソースにない" }.use { it.readBytes() }

    /** 終わりの知らせの記録 */
    private class Finished {
        val outcomes: MutableList<Triple<Machine, RestoreOutcome, ColdBootCause?>> = CopyOnWriteArrayList()

        @Volatile
        var onFinished: ((Machine, RestoreOutcome) -> Unit)? = null

        /** 受け手の中で失敗した確かめ（受け手の例外はマシンが捨てるので、ここに取っておく） */
        val errors: MutableList<Throwable> = CopyOnWriteArrayList()

        val listener = RestoreListener { m, outcome, cause ->
            try {
                onFinished?.invoke(m, outcome)
            } catch (t: Throwable) {
                errors += t
            }
            outcomes += Triple(m, outcome, cause)
        }

        /** 受け手の中の確かめが通った */
        fun assertNoErrors() {
            errors.firstOrNull()?.let { throw AssertionError("受け手の中の確かめが落ちた", it) }
        }
    }

    /** 書いた世代と、標準入出力のオブジェクトの ID */
    private class Saved(val identity: MachineIdentity, val input: Int, val output: Int, val pid: Int)

    /**
     * `prompt` を init として動かし、入力を待ったところで置き場に書き、マシンを閉じる。根は `disk:root`（[root] を開く口を [h] に入れる）
     */
    private fun saveWaitingPrompt(
        h: Harness,
        store: MachineSaveStore,
        root: TestMemoryFileSystem,
        tmpBytes: Int = 0,
        args: List<String> = emptyList(),
        beforeSave: (Machine) -> Unit = {},
    ): Saved {
        // 戻すマシンには、新しい空のファイルシステムを渡す（閉じたマシンの根は使わない）
        h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "root") BootVolume(TestMemoryFileSystem(), readOnly = false) else null }
        val m = h.machine(fuelPerTick = 10_000_000)
        val bytes = resource("prompt-wasi.wasm")
        m.vfs.mount(VfsPath.ROOT, root, readOnly = false, source = "disk:root")
        m.vfs.createDirectory(VfsPath.parse("/bin"))
        val f = m.vfs.open(VfsPath.parse("/bin/prompt"), OpenOptions(read = true, write = true, create = true, truncate = true))
        m.vfs.write(f, bytes, 0, bytes.size)
        if (tmpBytes > 0) {
            // /tmp の中身も写す（戻すときに RAM の勘定に数え直す）
            m.vfs.createDirectory(VfsPath.parse("/tmp"))
            assertNull(m.mountTmp())
            val t = m.vfs.open(VfsPath.parse("/tmp/x"), OpenOptions(read = false, write = true, create = true))
            assertEquals(tmpBytes, m.vfs.write(t, ByteArray(tmpBytes), 0, tmpBytes))
        }
        val (input, output) = m.lock.withLockValue {
            ByteStream(4096).also { m.kernel.objects.add(it) }.id to ByteStream(64 * 1024).also { m.kernel.objects.add(it) }.id
        }
        val stdio = StdioSpec(StdioSource.Object(input, HandleRights.READ), StdioSource.Object(output, HandleRights.WRITE), StdioSource.Closed)
        val pid = m.exec("/bin/prompt", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("prompt") + args, stdio = stdio))
        m.lock.withLockValue { m.kernel.initPid = pid }
        eventually(60_000, "入力を待たない") {
            h.scheduler.tick()
            m.stateOf(pid) == ProcessState.WAITING_EVENT && m.isAtWaitPoint
        }
        beforeSave(m)
        val identity = store.assignNewId(owner)!!
        val written = store.write(identity, owner, m.captureSnapshot(CapturePolicy.SKIP_IF_TRANSIENT)!!).identity
        m.close()
        return Saved(written, input, output, pid)
    }

    /**
     * [saveWaitingPrompt] の `prompt` に、その子の `prompt` を足した2つが、入力を待ったところで保存する。子の pid も返す。
     * [Saved.pid] は親（init）。[childFirst] なら、pid の小さい方（先に作った方）を子にし、大きい方を親（init）にする
     * （pid が一周して使い回され、子の pid が親より小さくなった状態を、表の親子の印で作る。#696）
     */
    private fun saveWaitingPromptWithChild(h: Harness, store: MachineSaveStore, childFirst: Boolean = false): Pair<Saved, Int> {
        h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "root") BootVolume(TestMemoryFileSystem(), readOnly = false) else null }
        val m = h.machine(fuelPerTick = 10_000_000)
        val bytes = resource("prompt-wasi.wasm")
        m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "disk:root")
        m.vfs.createDirectory(VfsPath.parse("/bin"))
        val f = m.vfs.open(VfsPath.parse("/bin/prompt"), OpenOptions(read = true, write = true, create = true, truncate = true))
        m.vfs.write(f, bytes, 0, bytes.size)
        fun spawn(): Triple<Int, Int, Int> {
            val (input, output) = m.lock.withLockValue {
                ByteStream(4096).also { m.kernel.objects.add(it) }.id to ByteStream(64 * 1024).also { m.kernel.objects.add(it) }.id
            }
            val stdio = StdioSpec(StdioSource.Object(input, HandleRights.READ), StdioSource.Object(output, HandleRights.WRITE), StdioSource.Closed)
            return Triple(m.exec("/bin/prompt", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("prompt"), stdio = stdio)), input, output)
        }
        val first = spawn()
        val second = spawn()
        val (pid, input, output) = if (childFirst) second else first
        val childPid = if (childFirst) first.first else second.first
        m.lock.withLockValue {
            m.kernel.initPid = pid
            // 子を親の子にする（表の親子の印だけ。子のハンドルは持たせない）
            m.kernel.processes.run { changeParent(get(childPid)!!, pid) }
        }
        eventually(60_000, "入力を待たない") {
            h.scheduler.tick()
            m.stateOf(pid) == ProcessState.WAITING_EVENT && m.stateOf(childPid) == ProcessState.WAITING_EVENT && m.isAtWaitPoint
        }
        val identity = store.assignNewId(owner)!!
        val written = store.write(identity, owner, m.captureSnapshot(CapturePolicy.SKIP_IF_TRANSIENT)!!).identity
        m.close()
        return Saved(written, input, output, pid) to childPid
    }

    @Test
    fun `端末の読み待ちは、グループと前景ごと戻り、前景が移るとioで終わる`() = timeout(limit) {
        // #1277: 子は自分のグループ（前景）で端末を読んで待つ。init のグループ（99）は、先頭がもういない
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val child = AtomicInteger()
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem()) { m ->
                val pid = m.lock.withLockValue { m.kernel.initPid }
                val stdio = StdioSpec(StdioSource.Console, StdioSource.Closed, StdioSource.Closed)
                child.set(m.exec("/bin/prompt", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("prompt"), stdio = stdio, group = SpawnGroup.NewGroup), pid))
                m.lock.withLockValue {
                    m.kernel.processes.changeGroup(m.kernel.processes[pid]!!, 99)
                    m.kernel.setForeground(m.consoleTtyLocked(), child.get(), m.wakeSink)
                }
                eventually(60_000, "子が端末を待たない") {
                    h.scheduler.tick()
                    m.stateOf(child.get()) == ProcessState.WAITING_EVENT && m.isAtWaitPoint
                }
            }
            val r = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(r.restore(RestoreRequest(RestoreSource(store, saved.identity.id, saved.identity.generation), bootConfig(), finished.listener)))
            eventually(60_000, "復元が終わらない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            assertEquals(RestoreOutcome.RESTORED, finished.outcomes.single().second)
            r.lock.withLockValue {
                assertEquals(listOf(99, child.get()), listOf(saved.pid, child.get()).map { r.kernel.processes[it]!!.groupId })
                assertTrue(r.kernel.processes.hasGroup(99))
                assertEquals(child.get(), r.kernel.foregroundOf(r.consoleTtyLocked()))
            }
            repeat(20) { h.scheduler.tick() }
            assertEquals(ProcessState.WAITING_EVENT, r.stateOf(child.get()), "前景のままなら待ち続ける")
            r.lock.withLockValue { r.kernel.setForeground(r.consoleTtyLocked(), 99, r.wakeSink) }
            eventually(60_000, "読み待ちが終わらない") {
                h.scheduler.tick()
                r.stateOf(child.get()).isTerminal
            }
            r.stop()
            r.awaitTerminationOrFail()
        }
    }

    private fun output(m: Machine, id: Int): String = m.lock.withLockValue {
        (m.kernel.objects[id] as ByteStream).availableBytes().toString(Charsets.UTF_8)
    }

    private fun bootConfig(): BootConfig = BootConfig.builder().addBootDisk("none").build()

    /** 閉じた（[FileSystem.retire]）回数を数えるディスク（復元で開き直すディスクの後始末を確かめる） */
    private class CountingDisk(private val inner: TestMemoryFileSystem = TestMemoryFileSystem()) : FileSystem by inner {
        val retired = AtomicInteger()

        override fun retire() {
            retired.incrementAndGet()
            inner.retire()
        }
    }

    /** 戻すマシンが開く根のディスクを [disk] にする */
    private fun openRootAs(h: Harness, disk: FileSystem) {
        h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "root") BootVolume(disk, readOnly = false) else null }
    }

    /** 作り直し（instantiateForRestore）だけ [WasmLinkException] で断るランタイム（RAM の不足でない失敗） */
    private class LinkFailingRestoreRuntime(private val inner: WasmRuntime) : WasmRuntime by inner {
        // 残りを渡す読み込みも、下の load を通す（`by inner` のままだと inner に直接行く）
        override fun load(bytes: ByteArray, timeLeftNanos: Long): WasmModule = load(bytes)

        override fun load(bytes: ByteArray, timeLeftNanos: Long, maxCompileWork: Long): WasmModule = load(bytes)

        override fun load(bytes: ByteArray): WasmModule {
            val module = inner.load(bytes)
            return object : WasmModule by module {
                override fun instantiateForRestore(config: WasmInstanceConfig, state: WasmInstanceState): WasmInstance =
                    throw WasmLinkException("テスト: 状態が合わない")
            }
        }
    }

    /**
     * 作り直し（instantiateForRestore）で、区画の表の増えた分（`restorePages`）の確保だけを、RAM の勘定が断ったことにするランタイム（#753）。
     * 最初の表（作るときの分）は通し、その次に来る「保存したページ数との差の分」の確保で、本物の勘定に断らせる
     * （[ProcessMemory.refusedReservation] が立つので、冷えた起動の原因が NO_MEMORY になる）
     */
    private class TableRefusingRestoreRuntime(private val inner: WasmRuntime) : WasmRuntime by inner {
        // 残りを渡す読み込みも、下の load を通す（`by inner` のままだと inner に直接行く）
        override fun load(bytes: ByteArray, timeLeftNanos: Long): WasmModule = load(bytes)

        override fun load(bytes: ByteArray, timeLeftNanos: Long, maxCompileWork: Long): WasmModule = load(bytes)

        @Volatile
        var refused = false

        override fun load(bytes: ByteArray): WasmModule {
            val module = inner.load(bytes)
            return object : WasmModule by module {
                override fun instantiateForRestore(config: WasmInstanceConfig, state: WasmInstanceState): WasmInstance {
                    val real = checkNotNull(config.writtenMemoryBudget)
                    val wrapped = object : WasmTableBudget by real {
                        private var initialBytes = -1L

                        override fun tryReserveBytes(bytes: Long): Boolean {
                            if (initialBytes < 0) {
                                initialBytes = bytes
                            } else if (bytes == WrittenPagesMemory.tableBytesOf(state.memoryPages) - initialBytes) {
                                refused = true
                                // 上限を超える keep を渡すと、本物の勘定が断って、断った記録（lastRefusal）を残す
                                return real.tryReserveBytes(bytes, Long.MAX_VALUE)
                            }
                            return real.tryReserveBytes(bytes)
                        }
                    }
                    val b = WasmInstanceConfig.builder()
                    config.hostImports.forEach { b.hostFunction(it) }
                    b.fuel(config.initialFuel, config.fuelHandler)
                    b.maxMemoryPages = config.maxMemoryPages
                    b.memoryBudget = config.memoryBudget
                    b.asyncStack = config.asyncStack
                    b.maxTableElements = config.maxTableElements
                    b.tableBudget = config.tableBudget
                    b.writtenMemory = config.writtenMemory
                    b.writtenMemoryBudget = wrapped
                    b.onMemoryGrowRefused = config.onMemoryGrowRefused
                    b.sharedFuel = config.sharedFuel
                    b.externImports.putAll(config.externImports)
                    return module.instantiateForRestore(b.build(), state)
                }
            }
        }
    }

    /** 読み込んだモジュールを、どれもインタプリタで動く関数を持つことにするランタイム（#931。数え口を確かめるだけで、動きは変えない） */
    private class InterpretedRuntime(private val inner: WasmRuntime) : WasmRuntime by inner {
        // 残りを渡す読み込みも、下の load を通す（`by inner` のままだと inner に直接行く）
        override fun load(bytes: ByteArray, timeLeftNanos: Long): WasmModule = load(bytes)

        override fun load(bytes: ByteArray, timeLeftNanos: Long, maxCompileWork: Long): WasmModule = load(bytes)

        override fun load(bytes: ByteArray): WasmModule {
            val module = inner.load(bytes)
            return object : WasmModule by module {
                override val interpreterUse: InterpreterUse? = InterpreterUse.functions(InterpreterReason.TOO_LARGE_FUNCTIONS, 2)
            }
        }
    }

    @Test
    fun `戻したプロセスも、インタプリタで動くコードを持つプログラムの数え口に数える`() = timeout(limit) {
        // #931: サーバーを立て直した後（exec を通らず保存から戻した台）も、どの台かの手がかりが 0 にならない
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = InterpretedRuntime(EndiveRuntime()), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
            // 保存した台は exec で1回数えた
            assertEquals(1L, h.scheduler.interpretedProcessCount(InterpreterReason.TOO_LARGE_FUNCTIONS))
            val m = h.machine(fuelPerTick = 10_000_000)
            assertEquals(0L, m.interpretedProcessCount)
            val finished = Finished()
            assertTrue(m.restore(request(saved, store, finished)))
            eventually(60_000, "復元が終わらない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            finished.assertNoErrors()
            assertEquals(RestoreOutcome.RESTORED, finished.outcomes.single().second)
            assertEquals(1L, m.interpretedProcessCount)
            assertEquals(setOf(InterpreterReason.TOO_LARGE_FUNCTIONS), m.interpretedReasons)
            assertEquals(m.lock.withLockValue { m.runtime(saved.pid)!!.program.label }, m.lastInterpretedProgram)
            assertEquals(2L, h.scheduler.interpretedProcessCount(InterpreterReason.TOO_LARGE_FUNCTIONS))
            assertEquals(2L, h.scheduler.interpretedProcessTotal)
            m.close()
        }
    }

    private fun request(saved: Saved, store: MachineSaveStore, finished: Finished): RestoreRequest =
        RestoreRequest(RestoreSource(store, saved.identity.id, saved.identity.generation), bootConfig(), finished.listener)

    @Test
    fun `入力を待っていたp1のプロセスを戻し、続きの入力に答える`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            // 知らせが返るまでは止めたまま（プロセスに step を割り当てない）
            finished.onFinished = { machine, _ ->
                assertTrue(machine.isRestoring)
                assertTrue(machine.isQuiesced)
            }
            assertTrue(m.restore(RestoreRequest(RestoreSource(store, saved.identity.id, saved.identity.generation), bootConfig(), finished.listener)))
            assertTrue(m.isRestoring)
            assertFalse(m.isAtWaitPoint, "復元の途中は待機点にしない")
            assertNull(m.captureCopy(CapturePolicy.KILL_TRANSIENT), "復元の途中は写さない")
            assertFalse(m.boot(bootConfig()), "復元の途中は起動しない")
            eventually(60_000, "復元が終わらない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            finished.assertNoErrors()
            val (machine, outcome, cause) = finished.outcomes.single()
            assertTrue(machine === m)
            assertEquals(RestoreOutcome.RESTORED, outcome)
            assertNull(cause)
            assertEquals(MachineState.RUNNING, m.state)
            assertFalse(m.isRestoring)
            assertFalse(m.isQuiesced)
            assertEquals(ProcessState.WAITING_EVENT, m.stateOf(saved.pid))
            val before = output(m, saved.output)
            m.lock.withLockValue {
                val line = "hello\n".toByteArray()
                (m.kernel.objects[saved.input] as ByteStream).write(line, 0, line.size, m.wakeSink)
            }
            eventually(60_000, "戻したプロセスが答えない") {
                h.scheduler.tick()
                output(m, saved.output).length > before.length && output(m, saved.output).contains("hello")
            }
            m.lock.withLockValue { (m.kernel.objects[saved.input] as ByteStream).closeWrite(m.wakeSink) }
            eventually(60_000, "終わらない") {
                h.scheduler.tick()
                m.state == MachineState.STOPPED
            }
            m.close()
        }
    }

    private object TestDevice : Device {
        override val kind = "test:device"
        override val methods: DeviceMethods = DeviceMethods.builder().build()
    }

    @Test
    fun `devの開いたファイルとデバイスのハンドルは戻り、戻したdevもデバイスの表と乱数の元を使う`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        val address = "00000000-0000-4000-8000-000000000054"
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            var randomId = 0
            var handleId = 0
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem()) { m ->
                m.vfs.createDirectory(VfsPath.parse("/dev"))
                assertNull(m.mountDev())
                assertTrue(m.devices.attach(address, TestDevice))
                val random = m.vfs.open(VfsPath.parse("/dev/random"), OpenOptions(read = true))
                m.lock.withLockValue {
                    randomId = m.kernel.objects.add(random)
                    handleId = m.kernel.objects.add(DeviceHandle(address, TestDevice.kind))
                }
            }
            // 戻すマシンの乱数の元は一定値: 復元で作り直した /dev がこの元を使うかを中身で確かめる（#694）
            val m = h.machine(fuelPerTick = 10_000_000, environment = MachineEnvironment.builder().entropy { it.fill(0x5A) }.build())
            val finished = Finished()
            assertTrue(m.restore(request(saved, store, finished)))
            eventually(60_000, "復元が終わらない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            finished.assertNoErrors()
            assertEquals(RestoreOutcome.RESTORED, finished.outcomes.single().second)
            val (random, handle) = m.lock.withLockValue { m.kernel.objects[randomId] as OpenFile to m.kernel.objects[handleId] as DeviceHandle }
            assertEquals(DevFileSystem.RANDOM_NODE, random.node)
            val bytes = ByteArray(16)
            assertEquals(16, m.vfs.pread(random, 0, bytes, 0, 16), "保存した node のまま読める")
            assertTrue(bytes.all { it == 0x5A.toByte() }, "戻した /dev は戻すマシンの乱数の元を使う")
            assertEquals(DeviceInfo(address, TestDevice.kind), handle.info)
            // 戻した /dev も、このマシンのデバイスの表を見る
            assertEquals(Errno.NOENT, assertThrows<FsException> { m.vfs.stat(VfsPath.parse("/dev/device/$address")) }.errno)
            assertTrue(m.devices.attach(address, TestDevice))
            assertEquals(FileType.CHARACTER_DEVICE, m.vfs.stat(VfsPath.parse("/dev/device/$address")).type)
            m.close()
        }
    }

    @Test
    fun `後段の後も、知らせ（RESTORED）が返るまでは保存しない`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            // 受け手は tick のスレッドで動く: 待たずに1回だけ確かめる（#589。restoringValue は下りていて、restoreHandle はまだ開いている）
            finished.onFinished = { machine, outcome ->
                assertEquals(RestoreOutcome.RESTORED, outcome)
                assertTrue(machine.isRestoring)
                assertEquals(SaveReadiness.TRANSIENT, machine.saveReadiness(), "知らせの中は TRANSIENT")
                assertFalse(machine.isAtWaitPoint, "知らせの中は待機点にしない")
                assertNull(machine.captureCopy(CapturePolicy.SKIP_IF_TRANSIENT), "知らせの中は写さない（SKIP_IF_TRANSIENT）")
                assertNull(machine.captureCopy(CapturePolicy.KILL_TRANSIENT), "知らせの中は写さない（KILL_TRANSIENT）")
                assertNull(machine.captureSnapshot(CapturePolicy.KILL_TRANSIENT), "知らせの中は取り出さない")
                val q = machine.quiesce()
                try {
                    assertEquals(SaveReadiness.TRANSIENT, q.readiness, "知らせの中で取った quiesce も TRANSIENT")
                } finally {
                    q.close()
                }
            }
            assertTrue(m.restore(request(saved, store, finished)))
            eventually(60_000, "復元が終わらない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            finished.assertNoErrors()
            assertEquals(RestoreOutcome.RESTORED, finished.outcomes.single().second)
            assertFalse(m.isRestoring)
            // 知らせが返った後は、待機点に戻れば写せる
            eventually(60_000, "知らせの後も写せない") {
                h.scheduler.tick()
                m.saveReadiness() == SaveReadiness.READY && m.captureCopy(CapturePolicy.SKIP_IF_TRANSIENT) != null
            }
            assertEquals(ProcessState.WAITING_EVENT, m.stateOf(saved.pid))
            m.close()
        }
    }

    @Test
    fun `後段の後、知らせを配る前にstopしても、TRANSIENTのまま残らない`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            // 配るときには stopLocked が restoreHandle を下ろし終えている（#589。知らせは別の handle を閉じない）
            finished.onFinished = { machine, outcome ->
                assertEquals(RestoreOutcome.RESTORED, outcome, "戻した後に止めた RESTORED は替えない")
                assertFalse(machine.isRestoring, "知らせの中でも、止めた後は復元の途中でない")
            }
            assertTrue(m.restore(request(saved, store, finished)))
            // tick を回さない（知らせを配らない）まま、後段が RESTORED を積むのを待つ
            eventually(60_000, "後段が終わらない") { m.state == MachineState.RUNNING }
            assertTrue(m.isRestoring, "知らせを配る前は restoreHandle が開いている")
            assertEquals(SaveReadiness.TRANSIENT, m.saveReadiness())
            m.stop()
            assertFalse(m.isRestoring, "stop が restoreHandle を下ろす")
            eventually(10_000, "知らせが来ない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            repeat(3) { h.scheduler.tick() }
            finished.assertNoErrors()
            assertEquals(listOf(RestoreOutcome.RESTORED), finished.outcomes.map { it.second })
            assertFalse(m.isRestoring)
            assertFalse(m.isQuiesced)
            eventually(10_000, "止めた後も TRANSIENT のまま") {
                h.scheduler.tick()
                m.saveReadiness() != SaveReadiness.TRANSIENT
            }
            m.close()
        }
    }

    @Test
    fun `受け手がない復元も、知らせの後は写せる`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
            val m = h.machine(fuelPerTick = 10_000_000)
            assertTrue(m.restore(RestoreRequest(RestoreSource(store, saved.identity.id, saved.identity.generation), bootConfig(), null)))
            assertNull(m.captureCopy(CapturePolicy.KILL_TRANSIENT), "復元の途中は写さない")
            eventually(60_000, "復元が終わらない") {
                h.scheduler.tick()
                !m.isRestoring
            }
            assertEquals(MachineState.RUNNING, m.state)
            eventually(60_000, "知らせの後も写せない") {
                h.scheduler.tick()
                m.saveReadiness() == SaveReadiness.READY && m.captureCopy(CapturePolicy.SKIP_IF_TRANSIENT) != null
            }
            m.close()
        }
    }

    @Test
    fun `戻せる世代がなければ冷えた起動待ちになり、受け手が始める`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness().use { h ->
            val identity = store.assignNewId(owner)!!
            val m = h.machine()
            val finished = Finished()
            finished.onFinished = { machine, outcome ->
                assertEquals(RestoreOutcome.COLD_BOOT, outcome)
                // 受け手が画面をつなぐ: 戻す途中ではないので、大きさが入る（冷えた起動でも残る）
                machine.resizeConsole(40, 12)
                assertFalse(machine.boot(bootConfig()), "冷えた起動待ちは boot を断る")
                assertTrue(machine.coldBootAfterRestore())
                assertFalse(machine.coldBootAfterRestore(), "2回目は何もしない")
            }
            assertTrue(m.restore(RestoreRequest(RestoreSource(store, identity.id, 5), bootConfig(), finished.listener)))
            eventually(10_000, "知らせが来ない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            finished.assertNoErrors()
            assertEquals(ColdBootCause.NO_GENERATION, finished.outcomes.single().third)
            eventually(10_000, "起動の手順が終わらない") {
                h.scheduler.tick()
                !m.isBooting
            }
            assertFalse(m.isRestoring)
            assertEquals(TtySize(40, 12), m.consoleSize, "冷えた起動の前に渡した画面の大きさが残る")
            m.close()
        }
    }

    @Test
    fun `受け手がなければ冷えた起動を自分で始める`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness().use { h ->
            val identity = store.assignNewId(owner)!!
            val m = h.machine()
            assertTrue(m.restore(RestoreRequest(RestoreSource(store, identity.id, 1), bootConfig())))
            eventually(10_000, "冷えた起動を始めない") {
                h.scheduler.tick()
                !m.isRestoring && !m.isBooting && m.lastBootConfig != null
            }
            assertFalse(m.isQuiesced)
            m.close()
        }
    }

    @Test
    fun `表に入れる前にstopすると取り消し、マシンは止まったまま`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.scheduler.hooks.beforeRestoreInstall = {
                entered.countDown()
                release.await()
            }
            h.releaseOnClose { release.countDown() }
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(m.restore(RestoreRequest(RestoreSource(store, saved.identity.id, saved.identity.generation), bootConfig(), finished.listener)))
            entered.awaitOrFail()
            // 戻す途中は、コンソールの入力・大きさを受け付けず、コンソールも作らない
            m.resizeConsole(10, 5)
            assertEquals(TtySize(80, 25), m.consoleSize)
            assertEquals(0, m.offerConsoleInput("a".toByteArray()))
            assertEquals(0, m.lock.withLockValue { m.kernel.consoleTtyId })
            m.stop()
            assertFalse(m.isRestoring)
            release.countDown()
            eventually(10_000, "取り消しの知らせが来ない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            finished.assertNoErrors()
            assertEquals(RestoreOutcome.CANCELLED, finished.outcomes.single().second)
            // 後段は入れない
            Thread.sleep(100)
            h.scheduler.tick()
            assertEquals(MachineState.STOPPED, m.state)
            assertEquals(0, m.lock.withLockValue { m.kernel.processes.size })
            assertFalse(m.isQuiesced)
            assertEquals(1, finished.outcomes.size)
            m.close()
        }
    }

    @Test
    fun `表に入れる途中で失敗したらCRASHEDにし、知らせは送らず、作ったものを返す`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem(), tmpBytes = 10_000)
            val disk = CountingDisk()
            openRootAs(h, disk)
            val base = h.scheduler.memoryAccount.usedBytes
            var duringInstall = -1L
            // つないだ後（マウント・/tmp を表に入れ、プロセスはまだ runtimes に入れていない）で落とす
            h.scheduler.hooks.duringRestoreInstall = { m ->
                duringInstall = m.memoryAccount.usedBytes
                throw IllegalStateException("テストの失敗")
            }
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(m.restore(request(saved, store, finished)))
            eventually(60_000, "CRASHED にならない") {
                h.scheduler.tick()
                m.state == MachineState.CRASHED
            }
            h.awaitRestoreCleanup(m)
            assertTrue(finished.outcomes.isEmpty(), "後段の失敗で知らせを送った: ${finished.outcomes}")
            assertFalse(m.isRestoring)
            // 復元の途中でなくなっても、崩れた表は写さない（#698）
            assertNull(m.captureSnapshot(CapturePolicy.KILL_TRANSIENT))
            assertNull(m.captureSnapshot(CapturePolicy.SKIP_IF_TRANSIENT))
            assertFalse(m.isSettlingForSave)
            assertFalse(m.isQuiesced)
            assertEquals(1, h.events.count { it.first == m.id && it.second == MachineState.CRASHED })
            // インスタンス・/tmp の RAM はサーバー全体の勘定にも返り、ディスクは閉じる（#576。起動用スレッドで返す）
            assertTrue(duringInstall >= 10_000, "戻す途中で RAM を数えていない（$duringInstall）")
            eventually(10_000, "RAM が返らない") { h.scheduler.memoryAccount.usedBytes == base }
            assertEquals(0L, m.memoryAccount.usedBytes)
            eventually(10_000, "ディスクを閉じない") { disk.retired.get() >= 1 }
            // runtimes に入れる前の表のプロセスも終わった状態になり、awaitTermination が返る（#671）。表は巻き戻さない
            m.awaitTerminationOrFail("表のプロセスが終わっていない")
            m.lock.withLockValue {
                assertEquals(0, m.kernel.processes.liveCount())
                assertTrue(m.kernel.processes.size > 0, "表を巻き戻した")
                assertTrue(m.kernel.processes.all().all { it.state.isTerminal })
                assertTrue(m.kernel.processes.all().any { it.state == ProcessState.KILLED })
            }
            m.close()
        }
    }

    @Test
    fun `採用済みの親と未採用の子が混ざる位置で後段が失敗しても、未採用の子は表に残ったままKILLEDになり、awaitTerminationが返る`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            // 親（init）と、その子の2つが、入力待ちで保存される
            val (saved, childPid) = saveWaitingPromptWithChild(h, store)
            val parentPid = saved.pid
            val disk = CountingDisk()
            openRootAs(h, disk)
            var adopted = -1
            // 1つ目を runtimes に入れた直後（1つ目のループの途中）で落とす。2つ目は runtimes に入らない
            h.scheduler.hooks.afterRestoreAdopt = { _, pid ->
                if (adopted < 0) {
                    adopted = pid
                    throw IllegalStateException("テストの失敗")
                }
            }
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(m.restore(request(saved, store, finished)))
            eventually(60_000, "CRASHED にならない") {
                h.scheduler.tick()
                m.state == MachineState.CRASHED
            }
            h.awaitRestoreCleanup(m)
            // 先に入れたのは親（pid の小さい方）で、子は runtimes に入っていない
            assertEquals(parentPid, adopted, "親が先に runtimes に入っていない")
            assertTrue(finished.outcomes.isEmpty(), "後段の失敗で知らせを送った: ${finished.outcomes}")
            assertFalse(m.isRestoring)
            // 復元の途中でなくなっても、崩れた表は写さない（#698）
            assertNull(m.captureSnapshot(CapturePolicy.KILL_TRANSIENT))
            assertNull(m.captureSnapshot(CapturePolicy.SKIP_IF_TRANSIENT))
            assertFalse(m.isSettlingForSave)
            assertFalse(m.isQuiesced, "復元の quiesce が閉じていない")
            assertEquals(1, h.events.count { it.first == m.id && it.second == MachineState.CRASHED })
            // stopLocked が最後まで進み、表のプロセスがすべて終わっている
            m.awaitTerminationOrFail("表のプロセスが終わっていない")
            m.lock.withLockValue {
                assertNotNull(m.runtimes[parentPid], "親が runtimes にない")
                assertNull(m.runtimes[childPid], "子が runtimes に入っている")
                assertEquals(0, m.kernel.processes.liveCount())
                // 表は巻き戻さない: 採用済みの親の終わりが、未採用の子を刈り取っていない
                val child = m.kernel.processes[childPid]
                assertNotNull(child, "未採用の子が表から外れた")
                assertEquals(ProcessState.KILLED, child!!.state)
                assertEquals(0, child.parentPid, "親なしに付け替わっていない")
                assertNotNull(m.kernel.objects[child.objectId], "未採用の子の ProcessObject の参照が返った")
                assertTrue(m.kernel.processes.all().all { it.state.isTerminal })
            }
            m.close()
        }
    }

    @Test
    fun `採用済みの子と未採用の親が混ざる位置で後段が失敗しても、両方KILLEDになり、awaitTerminationが返る`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            // 子（pid の小さい方）と、その親（init。pid の大きい方）の2つが、入力待ちで保存される。
            // pid が一周して使い回され、子の pid が親より小さくなった状態を、表の親子の印で作る（#696）
            val (saved, childPid) = saveWaitingPromptWithChild(h, store, childFirst = true)
            val parentPid = saved.pid
            assertTrue(childPid < parentPid)
            val disk = CountingDisk()
            openRootAs(h, disk)
            var adopted = -1
            // runtimes は pid の昇順で作るので、1つ目（子）を runtimes に入れた直後で落とすと、親は runtimes に入らない
            h.scheduler.hooks.afterRestoreAdopt = { _, pid ->
                if (adopted < 0) {
                    adopted = pid
                    throw IllegalStateException("テストの失敗")
                }
            }
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(m.restore(request(saved, store, finished)))
            eventually(60_000, "CRASHED にならない") {
                h.scheduler.tick()
                m.state == MachineState.CRASHED
            }
            h.awaitRestoreCleanup(m)
            assertEquals(childPid, adopted, "子が先に runtimes に入っていない")
            assertTrue(finished.outcomes.isEmpty(), "後段の失敗で知らせを送った: ${finished.outcomes}")
            assertFalse(m.isRestoring)
            // 復元の途中でなくなっても、崩れた表は写さない（#698）
            assertNull(m.captureSnapshot(CapturePolicy.KILL_TRANSIENT))
            assertNull(m.captureSnapshot(CapturePolicy.SKIP_IF_TRANSIENT))
            assertFalse(m.isSettlingForSave)
            assertFalse(m.isQuiesced, "復元の quiesce が閉じていない")
            assertEquals(1, h.events.count { it.first == m.id && it.second == MachineState.CRASHED })
            m.awaitTerminationOrFail("表のプロセスが終わっていない")
            m.lock.withLockValue {
                assertNotNull(m.runtimes[childPid], "子が runtimes にない")
                assertNull(m.runtimes[parentPid], "親が runtimes に入っている")
                assertEquals(0, m.kernel.processes.liveCount())
                assertEquals(2, m.kernel.processes.size, "表を巻き戻した・刈り取った")
                // 採用済みの子は stopLocked の finishLocked で終わる。そのとき親はまだ終わっていないので、親付きのゾンビとして残り、親に知らせる
                val child = m.kernel.processes[childPid]!!
                assertEquals(ProcessState.KILLED, child.state)
                assertEquals(parentPid, child.parentPid, "子が親なしに付け替わった")
                val childObject = m.kernel.objects[child.objectId] as ProcessObject?
                assertNotNull(childObject, "子の ProcessObject の参照が返った")
                assertNotNull(childObject!!.status, "子の終わりを記録していない")
                // 未採用の親は endUnadoptedRestoredProcessesLocked が状態と待ちだけを書き換える（終わりの記録を通らない）。
                // そのため ProcessObject.status は null のまま、親のないゾンビの並びにも入らず、子のゾンビも刈り取らない。
                // ADR 0085 の記録（追記 #696）どおり。recordExit を通すように変えたら、ここも変える
                val parent = m.kernel.processes[parentPid]!!
                assertEquals(ProcessState.KILLED, parent.state)
                assertNull(parent.wait)
                val parentObject = m.kernel.objects[parent.objectId] as ProcessObject?
                assertNotNull(parentObject, "親の ProcessObject の参照が返った")
                assertNull(parentObject!!.status, "未採用の親の終わりを記録した（ADR 0085 の記録と違う）")
                assertEquals(1, parentObject.pendingChildExits, "子の終わりが親に届いていない")
                assertFalse(parentPid in m.kernel.processes.orphanZombies, "未採用の親を親のないゾンビにした（ADR 0085 の記録と違う）")
                // init は onProcessFinishedLocked を通らないので、終わった親を指したまま
                assertEquals(parentPid, m.kernel.initPid)
            }
            m.close()
        }
    }

    @Test
    fun `表に何も入れる前に後段が失敗しても、作ったものを返す`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem(), tmpBytes = 10_000)
            val disk = CountingDisk()
            openRootAs(h, disk)
            val base = h.scheduler.memoryAccount.usedBytes
            var beforeInstall = -1L
            // 表を空でなくして、後段の最初の確かめで落とす
            h.scheduler.hooks.beforeRestoreInstall = { m ->
                beforeInstall = m.memoryAccount.usedBytes
                m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "disk:dummy")
            }
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(m.restore(request(saved, store, finished)))
            eventually(60_000, "CRASHED にならない") {
                h.scheduler.tick()
                m.state == MachineState.CRASHED
            }
            h.awaitRestoreCleanup(m)
            assertTrue(finished.outcomes.isEmpty(), "後段の失敗で知らせを送った: ${finished.outcomes}")
            assertFalse(m.isColdBootPending, "後段の失敗は冷えた起動にしない")
            assertFalse(m.isRestoring)
            assertFalse(m.isQuiesced)
            assertEquals(1, h.events.count { it.first == m.id && it.second == MachineState.CRASHED })
            assertTrue(beforeInstall >= 10_000, "戻す途中で RAM を数えていない（$beforeInstall）")
            eventually(10_000, "RAM が返らない") { h.scheduler.memoryAccount.usedBytes == base }
            eventually(10_000, "ディスクを閉じない") { disk.retired.get() >= 1 }
            m.close()
        }
    }

    @Test
    fun `冷えた起動待ちで知らせを配る前にstopすると、CANCELLEDが1回だけ届く`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness().use { h ->
            val identity = store.assignNewId(owner)!!
            val m = h.machine()
            val finished = Finished()
            assertTrue(m.restore(RestoreRequest(RestoreSource(store, identity.id, 5), bootConfig(), finished.listener)))
            // tick を回さない（知らせを配らない）まま、前段が冷えた起動待ちに切り替えるのを待つ
            eventually(10_000, "冷えた起動待ちにならない") { m.isColdBootPending }
            m.stop()
            repeat(5) { h.scheduler.tick() }
            finished.assertNoErrors()
            val (machine, outcome, cause) = finished.outcomes.single()
            assertTrue(machine === m)
            assertEquals(RestoreOutcome.CANCELLED, outcome)
            assertNull(cause)
            assertFalse(m.isBooting, "冷えた起動を始めない")
            assertFalse(m.isRestoring)
            assertFalse(m.isQuiesced)
            assertFalse(m.isColdBootPending)
            assertEquals(MachineState.STOPPED, m.state)
            m.close()
        }
    }

    @Test
    fun `取り消した後のrestoreは断り、古い前段のものは返す`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem(), tmpBytes = 10_000)
            val base = h.scheduler.memoryAccount.usedBytes
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            var beforeInstall = -1L
            h.scheduler.hooks.beforeRestoreInstall = { m ->
                beforeInstall = m.memoryAccount.usedBytes
                entered.countDown()
                release.await()
            }
            h.releaseOnClose { release.countDown() }
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(m.restore(request(saved, store, finished)))
            entered.awaitOrFail()
            m.stop()
            // 古い前段はまだ後段の手前で止まっている: 受け付け直すと、古い prepared を表に入れてしまう
            assertFalse(m.restore(request(saved, store, finished)), "取り消したマシンの restore は断る")
            release.countDown()
            eventually(10_000, "RAM が返らない") {
                h.scheduler.tick()
                h.scheduler.memoryAccount.usedBytes == base
            }
            repeat(3) { h.scheduler.tick() }
            finished.assertNoErrors()
            assertTrue(beforeInstall >= 10_000, "戻す途中で RAM を数えていない（$beforeInstall）")
            assertEquals(listOf(RestoreOutcome.CANCELLED), finished.outcomes.map { it.second })
            assertEquals(MachineState.STOPPED, m.state)
            assertEquals(0, m.lock.withLockValue { m.kernel.processes.size })
            assertTrue(m.lock.withLockValue { m.kernel.mounts.entries.isEmpty() })
            assertFalse(m.isQuiesced)
            m.close()
        }
    }

    @Test
    fun `サーバー全体のRAMが足りずにインスタンスを作り直せなければNO_MEMORY`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        val config = SchedulerConfig.builder().maxConcurrentMachines(4).maxBlockingProcesses(64).totalMemoryBytes(256L * 1024 * 1024).build()
        Harness(config, execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
            val total = h.scheduler.memoryAccount
            val filler = total.limitBytes - total.usedBytes
            assertTrue(total.tryReserveBytes(filler), "サーバー全体の RAM を埋める")
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(m.restore(request(saved, store, finished)))
            eventually(60_000, "知らせが来ない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            finished.assertNoErrors()
            assertEquals(RestoreOutcome.COLD_BOOT, finished.outcomes.single().second)
            assertEquals(ColdBootCause.NO_MEMORY, finished.outcomes.single().third)
            m.close()
            total.releaseBytes(filler)
        }
    }

    /** 退避の配列がRAM に数えない大きさ（512 個）より伸びる深さで待つ（#1279） */
    private val deep = listOf("deep", "300")

    @Test
    fun `退避した値の配列の分も戻した台のRAMに数え、戻せなくても捨てても返す`() = timeout(limit) {
        val ram = HashMap<Boolean, Long>()
        for (args in listOf(emptyList(), deep)) {
            val store = MachineSaveStore(dir.resolve("s${args.size}"), MachineIdIndex(), "test", modules = modules)
            Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
                val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem(), args = args)
                assertEquals(0L, h.scheduler.memoryAccount.usedBytes)
                val m = h.machine(fuelPerTick = 10_000_000)
                val finished = Finished()
                // 1 回目は後段の手前で取り消す（discard）、2 回目は戻す
                h.scheduler.hooks.beforeRestoreInstall = { it.stop() }
                assertTrue(m.restore(request(saved, store, finished)))
                eventually(60_000, "取り消しが終わらない") {
                    h.scheduler.tick()
                    finished.outcomes.isNotEmpty() && h.scheduler.memoryAccount.usedBytes == 0L
                }
                assertEquals(RestoreOutcome.CANCELLED, finished.outcomes.single().second)
                h.scheduler.hooks.beforeRestoreInstall = null
                val m2 = h.machine(fuelPerTick = 10_000_000)
                val finished2 = Finished()
                assertTrue(m2.restore(request(saved, store, finished2)))
                eventually(60_000, "復元が終わらない") {
                    h.scheduler.tick()
                    finished2.outcomes.isNotEmpty()
                }
                assertEquals(RestoreOutcome.RESTORED, finished2.outcomes.single().second)
                ram[args.isEmpty()] = m2.rt(saved.pid).memory.usedBytes
                m2.close()
                m.close()
                assertEquals(0L, h.scheduler.memoryAccount.usedBytes, "RAM の勘定が残った")
            }
        }
        assertTrue(ram.getValue(false) - ram.getValue(true) >= (2048 - 512) * 8L, "$ram")
    }

    @Test
    fun `作り直しに失敗したら、数えた退避の配列の分を返す`() = timeout(limit) {
        for (runtime in listOf(LinkFailingRestoreRuntime(EndiveRuntime()), TableRefusingRestoreRuntime(EndiveRuntime()))) {
            val store = MachineSaveStore(dir.resolve(runtime.javaClass.simpleName), MachineIdIndex(), "test", modules = modules)
            Harness(execRuntime = runtime, moduleStore = modules).use { h ->
                val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem(), args = deep)
                val m = h.machine(fuelPerTick = 10_000_000)
                val finished = Finished()
                assertTrue(m.restore(request(saved, store, finished)))
                eventually(60_000, "知らせが来ない") {
                    h.scheduler.tick()
                    finished.outcomes.isNotEmpty()
                }
                assertEquals(RestoreOutcome.COLD_BOOT, finished.outcomes.single().second)
                m.close()
                assertEquals(0L, h.scheduler.memoryAccount.usedBytes, "RAM の勘定が残った")
            }
        }
    }

    @Test
    fun `退避した値の配列をRAMに数えられなければNO_MEMORY`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        val config = SchedulerConfig.builder().maxConcurrentMachines(4).maxBlockingProcesses(64).totalMemoryBytes(256L * 1024 * 1024).build()
        Harness(config, execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem(), args = deep)
            val total = h.scheduler.memoryAccount
            // 配列が 512 → 1,024 個に伸びる分だけ残す（作り直しは、値を戻してからインスタンスを作る）
            val filler = total.limitBytes - total.usedBytes - 512 * 8
            assertTrue(total.tryReserveBytes(filler))
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(m.restore(request(saved, store, finished)))
            eventually(60_000, "知らせが来ない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            assertEquals(ColdBootCause.NO_MEMORY, finished.outcomes.single().third)
            m.close()
            assertEquals(filler, total.usedBytes)
            total.releaseBytes(filler)
        }
    }

    @Test
    fun `区画の表の増えた分を断られてインスタンスを作り直せなければNO_MEMORY`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        val runtime = TableRefusingRestoreRuntime(EndiveRuntime())
        Harness(execRuntime = runtime, moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(m.restore(request(saved, store, finished)))
            eventually(60_000, "知らせが来ない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            finished.assertNoErrors()
            assertTrue(runtime.refused, "表の増えた分の確保を断っていない（保存したページ数が最初のページ数と同じ）")
            assertEquals(RestoreOutcome.COLD_BOOT, finished.outcomes.single().second)
            assertEquals(ColdBootCause.NO_MEMORY, finished.outcomes.single().third)
            m.close()
        }
    }

    /** [RetainedCodeRuntime] で命令の列を 1,000 バイト持つと見せた `prompt` の重さ（元のバイト列の分も入る。#1267） */
    private val promptWeight: Long by lazy { 1_000L + resource("prompt-wasi.wasm").size }

    /** 読み込んだモジュールが、使っている間に命令の列を [retained] バイト持つと見せるランタイム（#1164） */
    private class RetainedCodeRuntime(private val inner: WasmRuntime, private val retained: Long) : WasmRuntime by inner {
        override fun load(bytes: ByteArray, timeLeftNanos: Long): WasmModule = load(bytes)

        override fun load(bytes: ByteArray, timeLeftNanos: Long, maxCompileWork: Long): WasmModule = load(bytes)

        override fun load(bytes: ByteArray): WasmModule {
            val module = inner.load(bytes)
            return object : WasmModule by module {
                override val retainedCodeBytes: Long get() = retained
            }
        }
    }

    @Test
    fun `戻したプロセスも命令の列をサーバー全体の勘定に数える`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = RetainedCodeRuntime(EndiveRuntime(), 1_000), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
            assertEquals(0L, h.scheduler.retainedCodeBytesNow, "保存した台を閉じたら返る")
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(m.restore(request(saved, store, finished)))
            eventually(60_000, "知らせが来ない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            finished.assertNoErrors()
            assertEquals(RestoreOutcome.RESTORED, finished.outcomes.single().second)
            assertEquals(promptWeight, h.scheduler.retainedCodeBytesNow)
            m.close()
            assertEquals(0L, h.scheduler.retainedCodeBytesNow)
        }
    }

    @Test
    fun `使用中のプログラムの上限が埋まっていても、復元は断らずに数えて戻す`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = RetainedCodeRuntime(EndiveRuntime(), 1_000), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
            // ほかのプログラムが勘定を使っていて、戻すプロセスの分が上限に収まらない（断ると冷えた起動になり、状態を失う。#1267）
            h.scheduler.hooks.retainedCodeLimit = 1_500
            val filler = Any()
            assertTrue(h.scheduler.retainedCode.tryAcquire(filler, 1_000))
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(m.restore(request(saved, store, finished)))
            eventually(60_000, "知らせが来ない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            finished.assertNoErrors()
            assertEquals(RestoreOutcome.RESTORED, finished.outcomes.single().second, "${finished.outcomes.single().third}")
            assertEquals(0L, h.scheduler.retainedCodeRefusalCount)
            assertEquals(1_000L + promptWeight, h.scheduler.retainedCodeBytesNow, "上限を超えても数える")
            m.close()
            assertEquals(1_000L, h.scheduler.retainedCodeBytesNow)
            h.scheduler.retainedCode.release(filler)
        }
    }

    @Test
    fun `作り直した後にインスタンスの作り直しが失敗したら、数えた命令の列の分は返り、断った扱いにもならない`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = RetainedCodeRuntime(LinkFailingRestoreRuntime(EndiveRuntime()), 1_000), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(m.restore(request(saved, store, finished)))
            eventually(60_000, "知らせが来ない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            finished.assertNoErrors()
            assertEquals(RestoreOutcome.COLD_BOOT, finished.outcomes.single().second)
            assertEquals(ColdBootCause.RESTORE_FAILED, finished.outcomes.single().third)
            assertEquals(0L, h.scheduler.retainedCodeRefusalCount)
            assertEquals(0L, h.scheduler.retainedCodeBytesNow, "数えた後に作り直せなかった分は残らない")
            m.close()
        }
    }

    @Test
    fun `表に入れる前にstopして取り消すと、前段で数えた命令の列の分は返る`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = RetainedCodeRuntime(EndiveRuntime(), 1_000), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.scheduler.hooks.beforeRestoreInstall = {
                entered.countDown()
                release.await()
            }
            h.releaseOnClose { release.countDown() }
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(m.restore(request(saved, store, finished)))
            entered.awaitOrFail()
            assertEquals(promptWeight, h.scheduler.retainedCodeBytesNow, "前段で数えている")
            m.stop()
            release.countDown()
            eventually(10_000, "取り消しの知らせが来ない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            finished.assertNoErrors()
            assertEquals(RestoreOutcome.CANCELLED, finished.outcomes.single().second)
            h.awaitRestoreCleanup(m)
            assertEquals(0L, h.scheduler.retainedCodeBytesNow, "捨てた復元の分は返る")
            m.close()
        }
    }

    @Test
    fun `RAMの不足でなくインスタンスを作り直せなければRESTORE_FAILED`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = LinkFailingRestoreRuntime(EndiveRuntime()), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(m.restore(request(saved, store, finished)))
            eventually(60_000, "知らせが来ない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            finished.assertNoErrors()
            assertEquals(RestoreOutcome.COLD_BOOT, finished.outcomes.single().second)
            assertEquals(ColdBootCause.RESTORE_FAILED, finished.outcomes.single().third)
            m.close()
        }
    }

    @Test
    fun `モジュールが置き場になければ冷えた起動にする`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
            modules.remove(pro.ikili.kibicomputers.core.persist.ModuleStore.sha256(resource("prompt-wasi.wasm")))
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            assertTrue(m.restore(RestoreRequest(RestoreSource(store, saved.identity.id, saved.identity.generation), bootConfig(), finished.listener)))
            eventually(60_000, "知らせが来ない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            finished.assertNoErrors()
            assertEquals(RestoreOutcome.COLD_BOOT, finished.outcomes.single().second)
            assertEquals(ColdBootCause.MODULE_MISSING, finished.outcomes.single().third)
            assertEquals(0, m.lock.withLockValue { m.kernel.processes.size }, "表は空のまま")
            m.close()
        }
    }

    @Test
    fun `戻したプロセスは知らせが返るまで動かない`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
            val m = h.machine(fuelPerTick = 10_000_000)
            val finished = Finished()
            var stepsBefore = -1L
            var initial = ""
            finished.onFinished = { machine, _ ->
                initial = output(machine, saved.output)
                // 入力を入れても、止めている間は step に入らない（起こされても燃料・CPU の割り当てを待つ）
                machine.lock.withLockValue {
                    val line = "x\n".toByteArray()
                    (machine.kernel.objects[saved.input] as ByteStream).write(line, 0, line.size, machine.wakeSink)
                }
                Thread.sleep(200)
                stepsBefore = output(machine, saved.output).length.toLong()
                assertEquals(initial, output(machine, saved.output), "止めている間に動いた")
                assertNotNull(machine.runtime(saved.pid))
            }
            assertTrue(m.restore(RestoreRequest(RestoreSource(store, saved.identity.id, saved.identity.generation), bootConfig(), finished.listener)))
            eventually(60_000, "復元が終わらない") {
                h.scheduler.tick()
                finished.outcomes.isNotEmpty()
            }
            finished.assertNoErrors()
            val atFinish = stepsBefore
            eventually(60_000, "止めるのをやめた後に動かない") {
                h.scheduler.tick()
                output(m, saved.output).length > atFinish
            }
            m.close()
        }
    }

    /** 戻したマシンで電源の求めを確かめる接続層（#306）。再起動の求めでは、既定の実装（`boot(lastBootConfig)`）に任せる */
    private class PowerHost : MachineHost {
        val reboots = AtomicInteger()
        val failures: MutableList<BootFailure> = CopyOnWriteArrayList()

        /** 再起動の求めを受けたときの [Machine.lastBootConfig] */
        @Volatile
        var configAtReboot: BootConfig? = null

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) {}

        override fun onBootFailed(machine: Machine, failure: BootFailure, detail: String) {
            failures += failure
        }

        override fun onRebootRequested(machine: Machine) {
            configAtReboot = machine.lastBootConfig
            reboots.incrementAndGet()
            super.onRebootRequested(machine)
        }
    }

    /**
     * `prompt` を init として書いた世代を、起動ディスク `boot`（`/sbin/init` に `prompt`）を指す [BootConfig] で戻し、RESTORED まで進める。
     * 戻した init の子として、電源を求める [driver] を動かす
     */
    private fun restoreThenAsk(h: Harness, store: MachineSaveStore, host: PowerHost, driver: TestDriver): Triple<Machine, Saved, BootConfig> {
        val saved = saveWaitingPrompt(h, store, TestMemoryFileSystem())
        val bootDisk = TestMemoryFileSystem().also { fs ->
            fs.createDirectory(VfsPath.parse("/sbin"))
            val bytes = resource("prompt-wasi.wasm")
            fs.write(fs.createFile(VfsPath.parse(BootConfig.INIT_PATH)), 0, bytes, 0, bytes.size)
        }
        h.scheduler.hooks.bootVolumes = BootVolumeOpener { id ->
            when (id) {
                "root" -> BootVolume(TestMemoryFileSystem(), readOnly = false)
                "boot" -> BootVolume(bootDisk, readOnly = true)
                else -> null
            }
        }
        val config = BootConfig.builder().addBootDisk("boot").build()
        val m = h.machine(fuelPerTick = 10_000_000, host = host)
        val finished = Finished()
        assertTrue(m.restore(RestoreRequest(RestoreSource(store, saved.identity.id, saved.identity.generation), config, finished.listener)))
        eventually(60_000, "復元が終わらない") {
            h.scheduler.tick()
            finished.outcomes.isNotEmpty()
        }
        assertEquals(RestoreOutcome.RESTORED, finished.outcomes.single().second)
        assertEquals(MachineState.RUNNING, m.state)
        assertTrue(m.lastBootConfig === config, "復元の求めの BootConfig が最後の BootConfig になる")
        // 戻した init（saved.pid）の子にする。子がすぐ終わって刈り取られても取り逃さないよう、spawnRt で取る
        m.spawnRt(h.program(emptyModule()), driver, SpawnOptions(), parentPid = saved.pid)
        return Triple(m, saved, config)
    }

    @Test
    fun `戻したマシンでもプロセスの再起動の求めを受け付け、戻した表を片付けて最後のBootConfigで起動し直す`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val host = PowerHost()
            val returned = AtomicInteger()
            val asker = TestDriver(ProcessKind.BLOCKING) { ctx ->
                ctx.requestReboot()
                returned.incrementAndGet()
                StepResult.Exit(0)
            }
            val (m, _, config) = restoreThenAsk(h, store, host, asker)
            eventually(60_000, "再起動して init が入力を待たない") {
                h.scheduler.tick()
                host.reboots.get() == 1 && m.state == MachineState.RUNNING && !m.isBooting && !m.isRebootPending &&
                    m.lock.withLockValue {
                        val init = m.kernel.processes[m.kernel.initPid]
                        init != null && init.state == ProcessState.WAITING_EVENT
                    }
            }
            assertEquals(0, returned.get(), "受け付けたら戻らない")
            assertTrue(host.configAtReboot === config)
            assertEquals(emptyList<BootFailure>(), host.failures.toList())
            m.lock.withLockValue {
                // 戻した表（prompt と電源を求めた子）は片付き、起動し直した init だけが残る（オブジェクトの ID は使い回されうるので見ない）
                assertEquals(listOf(m.kernel.initPid), m.kernel.processes.all().map { it.pid })
            }
            m.close()
        }
    }

    @Test
    fun `戻したマシンでプロセスが停止を求めると、再起動せずに止まる`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val host = PowerHost()
            val asker = TestDriver(ProcessKind.BLOCKING) { ctx -> ctx.requestShutdown() }
            val (m, saved, _) = restoreThenAsk(h, store, host, asker)
            eventually(60_000, "止まらない") {
                h.scheduler.tick()
                m.state == MachineState.STOPPED
            }
            m.awaitTerminationOrFail()
            repeat(20) {
                h.scheduler.tick()
                Thread.sleep(5)
            }
            assertEquals(0, host.reboots.get())
            assertEquals(MachineState.STOPPED, m.state)
            assertEquals(ProcessState.KILLED, m.stateOf(saved.pid))
            m.close()
        }
    }
}
