package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.api.device.DeviceTable
import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.core.device.CallError
import pro.ikili.kibicomputers.core.device.CallResult
import pro.ikili.kibicomputers.core.device.DeviceHandle
import pro.ikili.kibicomputers.core.device.PendingDeviceCall
import pro.ikili.kibicomputers.core.kernel.boot.BootVolume
import pro.ikili.kibicomputers.core.kernel.boot.BootVolumeOpener
import pro.ikili.kibicomputers.core.kernel.event.EventFilter
import pro.ikili.kibicomputers.core.kernel.event.EventQueue
import pro.ikili.kibicomputers.core.kernel.event.KernelEvent
import pro.ikili.kibicomputers.core.kernel.fd.StdioSource
import pro.ikili.kibicomputers.core.kernel.fd.StdioSpec
import pro.ikili.kibicomputers.core.kernel.io.ByteStream
import pro.ikili.kibicomputers.core.kernel.io.PipeEnd
import pro.ikili.kibicomputers.core.kernel.io.Pipes
import pro.ikili.kibicomputers.core.kernel.obj.HandleEntry
import pro.ikili.kibicomputers.core.kernel.obj.HandleRights
import pro.ikili.kibicomputers.core.kernel.obj.HandleTable
import pro.ikili.kibicomputers.core.kernel.obj.KernelObject
import pro.ikili.kibicomputers.core.kernel.process.AsyncWait
import pro.ikili.kibicomputers.core.kernel.process.ExitReason
import pro.ikili.kibicomputers.core.kernel.process.ExitStatus
import pro.ikili.kibicomputers.core.kernel.process.HostCompletion
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ModuleHash
import pro.ikili.kibicomputers.core.kernel.process.ModuleSource
import pro.ikili.kibicomputers.core.kernel.process.Process
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessObject
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.time.ClockSnapshot
import pro.ikili.kibicomputers.core.kernel.time.ManualClock
import pro.ikili.kibicomputers.core.kernel.time.Timer
import pro.ikili.kibicomputers.core.kernel.tty.Tty
import pro.ikili.kibicomputers.core.kernel.tty.TtyMode
import pro.ikili.kibicomputers.core.kernel.tty.TtySize
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FileType
import pro.ikili.kibicomputers.core.kernel.vfs.OpenFile
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.TmpFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.kernel.wait.WaitCondition
import pro.ikili.kibicomputers.core.kernel.wait.WaitKey
import pro.ikili.kibicomputers.core.kernel.wait.WakeSink
import pro.ikili.kibicomputers.core.persist.KernelStateCopy
import pro.ikili.kibicomputers.core.persist.MachineIdIndex
import pro.ikili.kibicomputers.core.persist.MachineOwner
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.RestoreListener
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.RestoreRequest
import pro.ikili.kibicomputers.core.persist.RestoreSource
import pro.ikili.kibicomputers.core.persist.snapshot.KernelLimits
import pro.ikili.kibicomputers.core.persist.snapshot.KernelSectionCodec
import pro.ikili.kibicomputers.core.persist.snapshot.P1SectionCodec
import pro.ikili.kibicomputers.core.persist.snapshot.TmpfsSectionCodec
import pro.ikili.kibicomputers.core.runtime.WasmInstanceState
import pro.ikili.kibicomputers.core.runtime.WasmValueType
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 保存の対象の全フィールドが、2 通り以上の値で往復することを確かめる（#1263）。
 *
 * カーネルの状態にフィールドを足して保存を忘れると、その名前（`型.フィールド名`）を出して落ちる:
 * - どこかの場面で既定値と違う値を取るなら、戻した側との差として
 * - どの場面でも既定値のままなら、網羅の不足として。場面（下の `fill*`）に、既定値と違う値を足す
 *
 * 保存しない・動かせないフィールドは、理由を付けて [SavedStateRules.DEFAULT] に載せる。
 * 集計はテストをまたげない（`:core:test` は複数の JVM に分かれる）ので、1 つのメソッドの中で全部の場面を回して判定する
 */
class KernelStateRoundTripTest {
    @TempDir
    lateinit var dir: Path

    /** スケジューラと保存の置き場で共有する、モジュールの置き場（#1285） */
    private val modules = MemoryModuleStore()

    @Test
    fun `保存の対象の全フィールドと全種類のカーネルオブジェクトが、2通り以上の値で往復する`() = timeout(Duration.ofSeconds(180)) {
        val coverage = StateCoverage()
        throughMachines(coverage)
        for (full in listOf(false, true)) {
            throughKernelSection(coverage, full)
            throughTmpfsSection(coverage, full)
            throughP1Section(coverage, full)
        }

        // 種類は main のクラスから挙げる（手で並べた一覧は、種類を足したときに直し忘れる）
        val kinds = StateTable.concreteSubclasses(KernelObject::class.java).map { StateTable.nameOf(it) }.toSet()
        assertTrue(kinds.size >= 10, "カーネルオブジェクトの種類を挙げられていない: $kinds")
        assertEquals(emptySet<String>(), kinds - coverage.types, "往復していないカーネルオブジェクトの種類")
        // 挙げ方が壊れて何も見ていないのに通るのを防ぐ下限
        val fields = StateTable.fieldsOf(SavedStateRoots.types).values.sumOf { it.size }
        assertTrue(fields >= 200, "保存の対象のフィールドを挙げられていない（$fields 個）")
        val problems = coverage.problems(SavedStateRoots.types)
        assertTrue(problems.isEmpty(), "保存を確かめられていないフィールド・型:\n" + problems.joinToString("\n"))
    }

    // ---- 本物のマシンの保存と復元（KernelState と 4 つの表の直下は 1 つずつ手で入れるので、入れ忘れはここでしか見えない） ----

    private fun throughMachines(coverage: StateCoverage) {
        val clock = ManualClock()
        val environment = MachineEnvironment.builder().clock(clock).build()
        val owner = MachineOwner("minecraft:overworld", 0, 64, 0)
        val states = SavedStateComparison(coverage)
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "root") BootVolume(TestMemoryFileSystem(), readOnly = false) else null }
            for (full in listOf(false, true)) {
                val m = h.machine(fuelPerTick = FUEL, environment = environment)
                // 時計のずれが、保存する側と戻す側で違うようにする
                clock.monotonic.addAndGet(5_000_000_000)
                val pid = startPrompt(m, full)
                eventually(60_000, "待たない") {
                    h.scheduler.tick()
                    m.stateOf(pid) == ProcessState.WAITING_EVENT && m.isAtWaitPoint
                }
                var captured: SavedStateComparison.Captured? = null
                eventually(10_000, "写しが取れない") {
                    captured = states.capture(m) {
                        m.kernel.fuel = if (full) -1234 else 5678
                        if (full) fillMachine(m, pid)
                    }
                    captured != null
                }
                val identity = store.write(store.assignNewId(owner)!!, owner, captured!!.source).identity
                states.written(identity, captured!!)
                m.close()

                clock.monotonic.addAndGet(7_000_000_000)
                val r = h.machine(fuelPerTick = FUEL, environment = environment)
                states.restoring(h, identity) {
                    val outcomes = CopyOnWriteArrayList<RestoreOutcome>()
                    val listener = RestoreListener { _, outcome, _ -> outcomes += outcome }
                    val bootConfig = BootConfig.builder().addBootDisk("none").build()
                    assertTrue(r.restore(RestoreRequest(RestoreSource(store, identity.id, identity.generation), bootConfig, listener)))
                    eventually(60_000, "復元が終わらない") {
                        h.scheduler.tick()
                        outcomes.isNotEmpty()
                    }
                    assertEquals(listOf(RestoreOutcome.RESTORED), outcomes.toList())
                }
                r.close()
            }
        }
    }

    /** `prompt` を init として動かす。[full] なら、時計で待つ形にし、`/tmp` を付け、pid をずらす */
    private fun startPrompt(m: Machine, full: Boolean): Int {
        m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "disk:root")
        if (full) assertEquals(null, m.mountTmp())
        m.vfs.createDirectory(VfsPath.parse("/bin"))
        write(m, "/bin/prompt", requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/prompt-wasi.wasm")).use { it.readBytes() })
        if (full) write(m, "/tmp/a.txt", "tmp".toByteArray())
        val (input, output) = m.lock.withLockValue {
            if (full) m.kernel.processes.setNextPidForTest(7)
            m.kernel.objects.add(ByteStream(4096)) to m.kernel.objects.add(ByteStream(4096))
        }
        val out = StdioSource.Object(output, HandleRights.WRITE)
        val args = if (full) listOf("prompt", "sleep", "3600000") else listOf("prompt")
        val pid = m.exec("/bin/prompt", KernelDrivers.DEFAULT, SpawnOptions(args = args, stdio = StdioSpec(StdioSource.Object(input, HandleRights.READ), out, out)))
        m.lock.withLockValue { m.kernel.initPid = pid }
        return pid
    }

    private fun write(m: Machine, path: String, bytes: ByteArray) {
        val f = m.vfs.open(VfsPath.parse(path), OpenOptions(read = true, write = true, create = true, truncate = true))
        m.vfs.write(f, bytes, 0, bytes.size)
    }

    /** 動いているマシンの状態に、全種類のオブジェクトと終わった子を足す（カーネルロックの中） */
    private fun fillMachine(m: Machine, init: Int) {
        m.consoleTtyLocked().input("typing".toByteArray(), 0, 6, WakeSink.NONE)
        fillObjects(m.kernel)
        addZombies(m.kernel, init)
    }

    private fun StateCoverage.compare(name: String, saved: Any, restored: Any?) =
        roundTripped(StateTable.of(saved, name), StateTable.of(restored, name), name)

    // ---- KERNEL 節 ----

    private fun throughKernelSection(coverage: StateCoverage, full: Boolean) {
        val kernel = KernelState(64)
        if (full) {
            fillObjects(kernel)
            fillProcesses(kernel)
            kernel.mounts.add(VfsPath.ROOT, readOnly = false, source = "disk:root")
            kernel.mounts.add(VfsPath.parse("/mnt/ro"), readOnly = true, source = "disk:other")
        }
        val copy = KernelStateCopy.of(kernel, ClockSnapshot(1, 2, 3, 4), emptyMap())
        val back = KernelSectionCodec.read(KernelSectionCodec.write(copy), KernelLimits(64))
        coverage.compare("processes", kernel.processes, back.processes)
        coverage.compare("objects", kernel.objects, back.objects)
        coverage.compare("events", kernel.events, back.events)
        coverage.compare("mounts", kernel.mounts, back.mounts)
    }

    /** マシンでは戻せない値（`BLOCKING`・`unmetered` など）を含む、プロセスの全フィールド */
    private fun fillProcesses(kernel: KernelState) {
        val timer = kernel.objects.add(Timer())
        val stream = kernel.objects.add(ByteStream(16))
        val p = Process(
            3, 0, ProcessKind.BLOCKING, ModuleHash.of(byteArrayOf(1)), unmetered = true,
            args = listOf("prog", "-x"), env = linkedMapOf("PATH" to "/bin", "HOME" to "/home"), cwd = VfsPath.parse("/home/user"),
            groupId = 2, // 先頭（pid 2）はもう表にいない
        )
        p.objectId = kernel.objects.add(ProcessObject(3).also { it.pendingChildExits = 2 })
        p.state = ProcessState.WAITING_EVENT
        p.ignoredSignals += listOf(KillSignal.INTERRUPT, KillSignal.QUIT)
        p.wait = listOf(WaitKey(stream, WaitCondition.READABLE), WaitKey(timer, WaitCondition.READABLE), WaitKey(p.objectId, WaitCondition.CHILD_EXITED))
        p.waitTimers.add(timer)
        p.restoreHandles(HandleTable<HandleEntry>(16).also { it.insertAt(9, HandleEntry(stream, flags = 5, rights = HandleRights.READ)) })
        kernel.processes.add(p)
        addZombies(kernel, 3)
        kernel.processes.setNextPidForTest(40)
    }

    /** [parent] の終わった子 1 つと、親のないゾンビ 2 つ（終わった順は pid の順と逆） */
    private fun addZombies(kernel: KernelState, parent: Int) {
        fun zombie(pid: Int, parentPid: Int, groupId: Int, state: ProcessState, code: Int?, signal: KillSignal?, reason: ExitReason) {
            val p = Process(pid, parentPid, ProcessKind.WAIT_POINT, ModuleHash.of(byteArrayOf(pid.toByte())), unmetered = false, groupId = groupId)
            p.objectId = kernel.objects.add(ProcessObject(pid).also { it.status = ExitStatus(pid, reason, code ?: 0, signal) })
            p.state = state
            p.exitCode = code
            p.termSignal = signal
            kernel.processes.add(p)
        }
        zombie(20, parent, parent, ProcessState.EXITED, 3, null, ExitReason.EXITED)
        zombie(21, 0, 21, ProcessState.KILLED, null, KillSignal.TERMINATE, ExitReason.KILLED)
        zombie(22, 0, 21, ProcessState.CRASHED, null, null, ExitReason.CRASHED)
        kernel.processes.addOrphanZombie(22)
        kernel.processes.addOrphanZombie(21)
    }

    /** 全種類のカーネルオブジェクトを、フィールドごとに 2 通り以上の値で足す（プロセスのものを除く） */
    private fun fillObjects(kernel: KernelState) {
        val objects = kernel.objects
        // パイプ: 読んで先頭がずれたもの、片側・両側を閉じたもの
        val pipe = objects[Pipes.create(objects, 8).read] as PipeEnd
        val stream = objects[pipe.streamId] as ByteStream
        stream.write("abcdef".toByteArray(), 0, 6, WakeSink.NONE)
        stream.read(ByteArray(2), 0, 2, WakeSink.NONE)
        stream.closeWrite(WakeSink.NONE)
        objects.add(ByteStream(32).also { it.closeRead(WakeSink.NONE) })

        objects.add(OpenFile(1, 42, FileType.REGULAR_FILE, VfsPath.parse("/a"), readable = true, writable = false, append = false))
        objects.add(OpenFile(2, 7, FileType.DIRECTORY, VfsPath.parse("/mnt/b"), readable = false, writable = true, append = true).also { it.position = 123 })

        val filtered = EventQueue(EventFilter(setOf("key", "timer")), 2)
        val all = EventQueue(EventFilter.ALL)
        for (q in listOf(filtered, all)) {
            objects.add(q)
            kernel.events.subscribe(q, objects)
        }
        val values = listOf(
            DeviceValue.of(1), DeviceValue.of(-2), DeviceValue.of(0.5), DeviceValue.of(-0.0), DeviceValue.of(true), DeviceValue.of(false),
            DeviceValue.of("a"), DeviceValue.of("日本語"), DeviceValue.of(byteArrayOf(1)), DeviceValue.of(byteArrayOf(2, 3)),
            DeviceValue.none(), nestedValue, DeviceValue.of(listOf(DeviceValue.of("x"))),
        )
        for (event in listOf(KernelEvent("key", "keyboard:1", values), KernelEvent("other"), KernelEvent("timer"), KernelEvent("key"))) {
            kernel.events.post(event, objects, WakeSink.NONE)
        }

        // タイマー: 繰り返しで鳴ったもの（イベントを出す）と、1 回だけ待っているもの。期限は遠くに置く（途中で鳴らない）
        objects.add(Timer(filtered.id, 7).also { it.restoreState(armed = false, deadlineNanos = 9, intervalNanos = 50_000_000, expirations = 3, generation = 4) })
        objects.add(Timer().also { it.arm(Long.MAX_VALUE / 2, 0) })

        objects.add(HostCompletion())
        objects.add(HostCompletion().also { it.done = true })
        fillDevices(kernel)
        fillTtys(kernel)
    }

    /** 表と配列と none の入れ子（#1293） */
    private val nestedValue: DeviceValue =
        DeviceValue.of(DeviceTable.builder().put("a", DeviceValue.of(listOf(DeviceValue.of(1), DeviceValue.none()))).put(-3, DeviceValue.of("b")).build())

    private fun fillDevices(kernel: KernelState) {
        val objects = kernel.objects
        objects.add(DeviceHandle("address-1", "screen"))
        objects.add(DeviceHandle("address-2", "disk_drive"))
        val values = listOf(
            DeviceValue.none(), DeviceValue.of(1L), DeviceValue.of(2L), DeviceValue.of(2.5), DeviceValue.of(-1.0), DeviceValue.of(true), DeviceValue.of(false),
            DeviceValue.of("s"), DeviceValue.of("t"), DeviceValue.of(byteArrayOf(3)), DeviceValue.of(byteArrayOf(4, 5)),
            nestedValue, DeviceValue.of(listOf(DeviceValue.of("x"))),
            DeviceValue.of(DeviceTable.builder().put("other", DeviceValue.of(5)).build()),
        )
        objects.add(PendingDeviceCall(PendingDeviceCall.State.Queued("address-1", "beep", values)))
        objects.add(PendingDeviceCall(PendingDeviceCall.State.Queued("address-2", "eject", emptyList())))
        val results = listOf(CallResult.Values(values), CallResult.Values(emptyList())) + listOf(
            CallError.Kernel(Errno.ACCES), CallError.Kernel(Errno.NOENT), CallError.Detached, CallError.NoSuchMethod,
            CallError.BadArguments("bad"), CallError.BadArguments("worse"), CallError.Failed("failed"), CallError.Failed("again"),
        ).map { CallResult.Error(it) }
        for (r in results) objects.add(PendingDeviceCall(PendingDeviceCall.State.Done(r)))
    }

    private fun fillTtys(kernel: KernelState) {
        fun Tty.type(text: String) = text.toByteArray().let { input(it, 0, it.size, WakeSink.NONE) }
        fun Tty.print(bytes: ByteArray) = write(bytes, 0, bytes.size, WakeSink.NONE)
        // 行編集の途中: 確定した 2 行、履歴から呼び戻した行と呼び戻す前の行、CSI の途中、UTF-8 の途中の出力
        val cooked = Tty(64, 256)
        kernel.objects.add(cooked)
        cooked.type("first\nsecond\n")
        cooked.print("$ ".toByteArray())
        cooked.type("draft\u001b[A\u001b[1;")
        cooked.print("あ".toByteArray().copyOf(2))
        cooked.foregroundGroup = 3
        cooked.resize(TtySize(132, 50))
        // 入力とエコーがあふれた、行編集をしない端末
        val raw = Tty(4096, 8)
        kernel.objects.add(raw)
        raw.setMode(TtyMode(TtyMode.ECHO), WakeSink.NONE)
        raw.type("x".repeat(5000))
        assertTrue(raw.droppedInputBytes > 0 && raw.droppedEchoBytes > 0, "あふれていない")
    }

    // ---- TMPFS 節 ----

    private fun throughTmpfsSection(coverage: StateCoverage, full: Boolean) {
        var now = 1_000L
        val memory = MemoryAccount(64)
        val tmp = TmpFileSystem(memory) { now++ }
        if (full) {
            tmp.createDirectory(VfsPath.parse("/dir"))
            val file = tmp.createFile(VfsPath.parse("/dir/file"))
            tmp.write(file, 5_000, "data".toByteArray(), 0, 4) // 先頭の塊は穴
            tmp.setTimes(file, 1, 2)
            tmp.createFile(VfsPath.parse("/gone"))
            tmp.removeFile(VfsPath.parse("/gone"))
        }
        val decoded = TmpfsSectionCodec.read(TmpfsSectionCodec.write(5, tmp.snapshot()!!))
        assertEquals(5, decoded.mountId)
        val back = TmpFileSystem.restore(memory, { 0 }, decoded.snapshot)
        assertNotNull(back)
        coverage.compare("tmpfs", tmp, back)
    }

    // ---- PROCESS_ABI 節の p1 の層 ----

    private fun throughP1Section(coverage: StateCoverage, full: Boolean) {
        val source = ModuleSource(ByteArray(32) { if (full) 1 else 2 }, full, if (full) listOf("b", "a") else emptyList(), if (full) 3 else 0, full)
        val hash = ModuleHash.of(byteArrayOf(if (full) 1 else 2))
        val instance = if (full) {
            WasmInstanceState(
                2,
                intArrayOf(1, 20),
                listOf(ByteArray(WasmInstanceState.CHUNK_BYTES) { 7 }, ByteArray(WasmInstanceState.CHUNK_BYTES) { it.toByte() }),
                listOf(WasmInstanceState.GlobalValue(0, WasmValueType.I32, 5), WasmInstanceState.GlobalValue(3, WasmValueType.F64, -1)),
                listOf(WasmInstanceState.TableState(0, intArrayOf(1, -1)), WasmInstanceState.TableState(1, IntArray(0))),
                intArrayOf(1),
                intArrayOf(0, 2),
                changedOnly = true,
            )
        } else {
            WasmInstanceState(-1, IntArray(0), emptyList(), emptyList(), emptyList(), IntArray(0), IntArray(0))
        }
        val stack = if (full) longArrayOf(1, -2) else LongArray(0)
        val wait = if (full) AsyncWait(WaitKey(4, WaitCondition.READABLE), 10, 20) else AsyncWait(null, 11, null)
        val back = P1SectionCodec.read(P1SectionCodec.write(source, hash, instance, stack, wait))
        coverage.compare("source", source, back.moduleSource)
        coverage.compare("hash", hash, back.loadedHash)
        coverage.compare("instance", instance, back.instance)
        coverage.compare("asyncStack", stack, back.asyncStack)
        coverage.compare("asyncWait", wait, back.asyncWait)
    }

    private companion object {
        const val FUEL = 10_000_000L
    }
}
