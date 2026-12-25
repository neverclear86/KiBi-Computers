package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.device.DeviceLimits
import pro.ikili.kibicomputers.core.device.PendingDeviceCall
import pro.ikili.kibicomputers.core.kernel.boot.BootVolume
import pro.ikili.kibicomputers.core.kernel.boot.BootVolumeOpener
import pro.ikili.kibicomputers.core.kernel.fd.FdTable
import pro.ikili.kibicomputers.core.kernel.fd.StdioSource
import pro.ikili.kibicomputers.core.kernel.fd.StdioSpec
import pro.ikili.kibicomputers.core.kernel.io.ByteStream
import pro.ikili.kibicomputers.core.kernel.obj.HandleRights
import pro.ikili.kibicomputers.core.kernel.obj.ObjectQuota
import pro.ikili.kibicomputers.core.kernel.obj.ObjectTable
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FileType
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.kernel.vfs.OpenFile
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.kernel.wait.WaitCondition
import pro.ikili.kibicomputers.core.kernel.wait.WaitKey
import pro.ikili.kibicomputers.core.kernel.wait.WakeSink
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.MachineIdIndex
import pro.ikili.kibicomputers.core.persist.MachineIdentity
import pro.ikili.kibicomputers.core.persist.MachineOwner
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.RestoreListener
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.RestoreRequest
import pro.ikili.kibicomputers.core.persist.RestoreSource
import pro.ikili.kibicomputers.core.runtime.FakeModule
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.kibi.KibiIo
import pro.ikili.kibicomputers.core.wasi.p1.P1
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** 表に直接入れる、[path] を開いたファイル */
private fun openFile(path: VfsPath): OpenFile = OpenFile(0, 0, FileType.DIRECTORY, path, readable = true, writable = false, append = false)

/** 1 文字の名前が [depth] 段並ぶパス */
private fun deepPath(depth: Int): VfsPath = VfsPath.parse("/a".repeat(depth))

/** [path] を開けなくなるまで、開いたファイルで [objects] を埋め、足した ID を返す（ほかのプロセスが開いた分の代わり。カーネルロックの中で呼ぶ） */
internal fun fillOpenPaths(objects: ObjectTable, path: VfsPath): List<Int> = buildList {
    for (p in listOf(deepPath(VfsPath.MAX_PATH_BYTES / 2), path)) {
        while (objects.hasPathRoom(OpenFile.pathCost(p))) add(objects.add(openFile(p)))
    }
}

/** 開いたファイルのパスの、1 台の最悪（バイト）。確かめてから足すまでに、ほかのプロセスも足しうる（プロセスごとに 1 本。設計書の「数の上限」） */
internal fun openPathWorstBytes(processes: Int): Long = MachineLimits.OPEN_PATH_BYTES + processes * OpenFile.pathCost(deepPath(VfsPath.MAX_PATH_BYTES / 2))

/** 積んだデバイスの呼び出しの、1 台の最悪（バイト）。invoke の待ちは断らない（1 プロセスに 1 つ。設計書の「数の上限」） */
internal fun pendingCallsWorstBytes(processes: Int): Long =
    (DeviceLimits.MAX_PENDING_CALLS_PER_MACHINE + processes) * PendingDeviceCall(PendingDeviceCall.State.Running).footprint.maxBytes

/** 1 台で開いているパスの重さの合計と上限（#1396）。どれも数えた値で比べる */
class OpenPathLimitTest {
    @TempDir
    lateinit var dir: Path

    private val deepest = deepPath(VfsPath.MAX_PATH_BYTES / 2)

    @Test
    fun `いちばん深いパスの重さは宣言した最悪値と同じで、長い名前や非ASCIIの名前でも超えない`() {
        val max = openFile(deepest).footprint.maxBytes
        assertEquals(max, OpenFile.pathCost(deepest))
        val names = listOf("a", "ab", "abcd", "abcde", "é", "あ", "\uD83D\uDE00", "n".repeat(VfsPath.MAX_NAME_BYTES), "あ".repeat(VfsPath.MAX_NAME_BYTES / 3))
        for (name in names) {
            val depth = VfsPath.MAX_PATH_BYTES / (name.toByteArray().size + 1)
            assertTrue(OpenFile.pathCost(VfsPath.parse("/$name".repeat(depth))) <= max, name)
        }
        assertEquals(0, VfsPath.ROOT.heapBytes)
    }

    @Test
    fun `合計はオブジェクト1つにつき1回数え、最後の参照を返すと戻り、写しを捨てても元は変わらない`() {
        val objects = ObjectTable()
        val id = objects.add(openFile(deepest))
        objects.add(ByteStream(1))
        val cost = OpenFile.pathCost(deepest)
        objects.retain(id)
        assertEquals(cost, objects.pathBytes)
        val copy = objects.copyForSnapshot()
        assertEquals(cost, copy.pathBytes)
        repeat(2) { copy.release(id, WakeSink.NONE) }
        assertEquals(0, copy.pathBytes)
        objects.release(id, WakeSink.NONE)
        assertEquals(cost, objects.pathBytes)
        objects.release(id, WakeSink.NONE)
        assertEquals(0, objects.pathBytes)
    }

    /** 保存したときの、init の PID と、上限を超えて持たせた fd */
    private class Saved(val identity: MachineIdentity, val pid: Int, val fileFds: List<Int>, val callFds: List<Int>)

    @Test
    fun `上限を超えた台を保存から戻せて、減るまで新しいパスと積んだ呼び出しだけを断り、invokeの待ちは通る`() = timeout(Duration.ofSeconds(120)) {
        val modules = MemoryModuleStore()
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        val owner = MachineOwner("minecraft:overworld", 0, 64, 0)
        val cost = OpenFile.pathCost(deepest)
        val files = (MachineLimits.OPEN_PATH_BYTES / cost).toInt() + 1
        val calls = DeviceLimits.MAX_PENDING_CALLS_PER_MACHINE + 1
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "root") BootVolume(TestMemoryFileSystem(), readOnly = false) else null }
            // 入力を待つ init の fd 表に、上限を超える数を直に入れてから保存する（ゲストの口は断るので）
            val saved = run {
                val m = h.machine(fuelPerTick = 10_000_000)
                val bytes = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/prompt-wasi.wasm")) { "prompt-wasi.wasm がない" }.use { it.readBytes() }
                m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "disk:root")
                m.vfs.createDirectory(VfsPath.parse("/bin"))
                val f = m.vfs.open(VfsPath.parse("/bin/prompt"), OpenOptions(write = true, create = true))
                m.vfs.write(f, bytes, 0, bytes.size)
                val (input, output) = m.lock.withLockValue { m.kernel.objects.add(ByteStream(4096)) to m.kernel.objects.add(ByteStream(4096)) }
                val stdio = StdioSpec(StdioSource.Object(input, HandleRights.READ), StdioSource.Object(output, HandleRights.WRITE), StdioSource.Closed)
                val pid = m.exec("/bin/prompt", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("prompt"), stdio = stdio))
                m.lock.withLockValue { m.kernel.initPid = pid }
                eventually(60_000, "入力を待たない") {
                    h.scheduler.tick()
                    m.stateOf(pid) == ProcessState.WAITING_EVENT && m.isAtWaitPoint
                }
                val (fileFds, callFds) = m.lock.withLockValue {
                    val table = FdTable(m.kernel.processes[pid]!!, m.kernel.objects, m.wakeSink)
                    List(files) { table.open(openFile(deepest), HandleRights.READ) } to
                        List(calls) { m.openPendingDeviceCallLocked(pid, PendingDeviceCall.State.Running, countTowardLimit = false).first }
                }
                val identity = store.assignNewId(owner)!!
                val written = store.write(identity, owner, m.captureSnapshot(CapturePolicy.SKIP_IF_TRANSIENT)!!).identity
                m.close()
                Saved(written, pid, fileFds, callFds)
            }

            val m = h.machine(fuelPerTick = 10_000_000)
            val outcomes = CopyOnWriteArrayList<RestoreOutcome>()
            val request = RestoreRequest(
                RestoreSource(store, saved.identity.id, saved.identity.generation),
                BootConfig.builder().addBootDisk("none").build(),
                RestoreListener { _, outcome, _ -> outcomes += outcome },
            )
            assertTrue(m.restore(request))
            eventually(60_000, "復元が終わらない") {
                h.scheduler.tick()
                outcomes.isNotEmpty()
            }
            assertEquals(listOf(RestoreOutcome.RESTORED), outcomes.toList())

            // 積んでいない別のプロセス（1 プロセスの上限には当たらない。tick は回さないので動かない）
            val other = m.spawnTest(h.program(emptyModule()), TestDriver(ProcessKind.WAIT_POINT) { error("動かさない") })
            m.lock.withLockValue {
                val objects = m.kernel.objects
                val init = FdTable(m.kernel.processes[saved.pid]!!, objects, m.wakeSink)
                fun start(limited: Boolean = true) = m.openPendingDeviceCallLocked(other, PendingDeviceCall.State.Running, countTowardLimit = limited).first
                fun assertStartRefused() = assertEquals(Errno.AGAIN, assertThrows<FsException> { start() }.errno)
                fun assertOpenRefused(path: VfsPath) = assertEquals(Errno.MFILE, assertThrows<FsException> { OpenFile.checkPathRoomLocked(objects, path) }.errno)

                assertEquals(files * cost, objects.pathBytes)
                assertEquals(calls, objects.count(ObjectQuota.DEVICE_CALLS))

                // 積んだ呼び出し: start は断り、invoke の待ちは通る。上限より少なくなるまで断る
                assertStartRefused()
                FdTable(m.kernel.processes[other]!!, objects, m.wakeSink).close(start(limited = false))
                init.close(saved.callFds[0])
                assertStartRefused()
                init.close(saved.callFds[1])
                start()
                assertStartRefused()

                // パス: 上限に収まるまで、いちばん軽いものも断る
                assertOpenRefused(VfsPath.ROOT)
                init.close(saved.fileFds[0])
                OpenFile.checkPathRoomLocked(objects, VfsPath.ROOT)
                assertOpenRefused(deepest)
                init.close(saved.fileFds[1])
                OpenFile.checkPathRoomLocked(objects, deepest)
            }
            m.close()
        }
    }

    @Test
    fun `パスと積んだ呼び出しの1台の最悪は、合わせても台のRAMに収まる`() {
        val config = MachineConfig.builder().build()
        val paths = openPathWorstBytes(config.maxProcesses)
        val calls = pendingCallsWorstBytes(config.maxProcesses)
        assertTrue(paths + calls <= config.memoryBytes, "$paths + $calls > ${config.memoryBytes}")
    }

    // ---- p1 の path_open ----

    /** `path_open`（基点は fd 3 = `/`）。成功すれば fd、失敗すれば `-errno` */
    private fun interface Open {
        operator fun invoke(path: VfsPath, oflags: Int, rights: Long): Int
    }

    private inner class Guests(val h: Harness) {
        val m: Machine = h.machine(fuelPerTick = 10_000_000)
        private val gate: Int
        private val errors = CopyOnWriteArrayList<Throwable>()

        /** `/tmp` の深いディレクトリ（中に `keep` がある。名前を足せるよう、上限より少し浅い） */
        val deep: VfsPath

        init {
            m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
            m.vfs.createDirectory(MachineLimits.TMP_PATH)
            assertEquals(null, m.mountTmp())
            var dir = MachineLimits.TMP_PATH
            repeat(2_030) {
                dir = dir.child("a")
                m.vfs.createDirectory(dir)
            }
            deep = dir
            val f = m.vfs.open(deep.child("keep"), OpenOptions(write = true, create = true))
            m.vfs.write(f, ByteArray(5), 0, 5)
            m.vfs.close(f)
            gate = m.lock.withLockValue { m.kernel.objects.add(ByteStream(1)) }
        }

        val pathBytes: Long get() = m.lock.withLockValue { m.kernel.objects.pathBytes }

        /** [body] を実行してから、開いたものを持ったまま待ち続けるプロセスを動かし、待つところまで進める */
        fun start(fds: Map<Int, StdioSource> = emptyMap(), body: (ProcessContext, Open) -> Unit): Int {
            val type = WasiP1.typeOf("path_open")!!
            val module = FakeModule.builder().fuelMetered().memory(1)
                .import(P1.MODULE, "path_open", type)
                .export("path_open", type) { c, args -> c.callImport(P1.MODULE, "path_open", *args) }
                .build()
            val driver = TestDriver(ProcessKind.WAIT_POINT, onConfigure = { ctx, b -> WasiP1.register(ctx, b, module, true) }) { ctx ->
                val mem = ctx.instance.memory!!
                try {
                    body(ctx) { path, oflags, rights ->
                        val bytes = path.toString().drop(1).toByteArray()
                        mem.write(8192, bytes)
                        val e = ctx.instance.call("path_open", 3, 0, 8192, bytes.size.toLong(), oflags.toLong(), rights, 0, 0, 100)[0].toInt()
                        if (e == 0) mem.readI32(100) else -e
                    }
                } catch (t: Throwable) {
                    errors += t
                }
                StepResult.Wait(listOf(WaitKey(gate, WaitCondition.READABLE)))
            }
            val pid = m.spawn(h.program(module), driver, SpawnOptions(stdio = StdioSpec.CLOSED, fds = SpawnOptions.ROOT_PREOPEN + fds))
            eventually(30_000, "待たない") {
                h.scheduler.tick()
                m.stateOf(pid) == ProcessState.WAITING_EVENT || m.stateOf(pid).isTerminal
            }
            errors.firstOrNull()?.let { throw it }
            assertEquals(ProcessState.WAITING_EVENT, m.stateOf(pid))
            return pid
        }

        fun kill(pid: Int) {
            m.lock.withLockValue { m.killLocked(pid, KillSignal.KILL) }
            eventually(30_000, "終わらない") {
                h.scheduler.tick()
                m.stateOf(pid).isTerminal
            }
        }
    }

    @Test
    fun `複数のプロセスでtmpの深いパスを上限まで開くと次はMFILEで、作りも空にもせず、別のコマンドは動き、終わると戻る`() = timeout(Duration.ofSeconds(120)) {
        Harness().use { h ->
            val g = Guests(h)
            val read = P1.RIGHT_FD_READ
            val write = P1.RIGHT_FD_WRITE
            val cost = OpenFile.pathCost(g.deep)
            val preopen = OpenFile.pathCost(VfsPath.ROOT)
            assertEquals(0, g.pathBytes)

            var shared = 0
            val a = g.start { ctx, open ->
                val fd = List(40) { open(g.deep, 0, read) }.onEach { assertTrue(it >= 0, "$it") }.first()
                shared = ctx.withKernelLock { ctx.kernel.processes[ctx.pid]!!.handles[fd]!!.objectId }
                KibiIo.dup(ctx, fd.toLong())
            }
            assertEquals(40 * cost + preopen, g.pathBytes, "複製は数えない")

            var second = 0
            val b = g.start { _, open ->
                while (true) {
                    val r = open(g.deep, 0, read)
                    if (r < 0) {
                        assertEquals(-Errno.MFILE.code, r)
                        break
                    }
                    second++
                }
                assertEquals(-Errno.MFILE.code, open(g.deep.child("new"), P1.OFLAGS_CREAT, read or write))
                assertEquals(-Errno.MFILE.code, open(g.deep.child("keep"), P1.OFLAGS_TRUNC, read or write))
            }
            assertTrue(second in 1..200, "fd の表より先に、1 台の合計に当たる（$second）")
            val full = (40 + second) * cost + 2 * preopen
            assertEquals(full, g.pathBytes)
            assertTrue(full <= MachineLimits.OPEN_PATH_BYTES && full + cost > MachineLimits.OPEN_PATH_BYTES, "$full")
            assertEquals(5L, g.m.vfs.stat(g.deep.child("keep")).size)
            assertEquals(Errno.NOENT, runCatching { g.m.vfs.stat(g.deep.child("new")) }.exceptionOrNull().let { (it as FsException).errno })

            // 上限の台でも別のコマンドは起動でき、浅いパスは開ける。受け継いだファイルは数えない
            val c = g.start(mapOf(4 to StdioSource.Object(shared, HandleRights.READ))) { _, open ->
                assertEquals(-Errno.MFILE.code, open(g.deep, 0, read))
                assertTrue(open(MachineLimits.TMP_PATH, 0, read) >= 0)
            }
            val shallow = OpenFile.pathCost(MachineLimits.TMP_PATH)
            assertEquals(full + preopen + shallow, g.pathBytes)

            // 開いたプロセスが先に終わっても、受け継いだ側が持つ間は残る
            g.kill(a)
            assertEquals((1 + second) * cost + 2 * preopen + shallow, g.pathBytes)
            g.kill(c)
            assertEquals(second * cost + preopen, g.pathBytes)
            g.kill(b)
            assertEquals(0, g.pathBytes)
        }
    }
}
