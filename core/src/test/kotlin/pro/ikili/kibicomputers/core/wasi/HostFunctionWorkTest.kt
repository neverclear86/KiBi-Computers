package pro.ikili.kibicomputers.core.wasi

import com.sun.management.ThreadMXBean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import pro.ikili.kibicomputers.api.device.Device
import pro.ikili.kibicomputers.api.device.DeviceMethods
import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.core.device.DeviceHandle
import pro.ikili.kibicomputers.core.device.DeviceLimits
import pro.ikili.kibicomputers.core.device.PendingDeviceCall
import pro.ikili.kibicomputers.core.device.CallResult
import pro.ikili.kibicomputers.core.kernel.Harness
import pro.ikili.kibicomputers.core.kernel.ProcessKilledException
import pro.ikili.kibicomputers.core.kernel.Machine
import pro.ikili.kibicomputers.core.kernel.TestDriver
import pro.ikili.kibicomputers.core.kernel.event.EventFilter
import pro.ikili.kibicomputers.core.kernel.event.EventLimits
import pro.ikili.kibicomputers.core.kernel.event.EventQueue
import pro.ikili.kibicomputers.core.kernel.event.EventValue
import pro.ikili.kibicomputers.core.kernel.event.KernelEvent
import pro.ikili.kibicomputers.core.kernel.eventually
import pro.ikili.kibicomputers.core.kernel.fd.FdTable
import pro.ikili.kibicomputers.core.kernel.fd.StdioSource
import pro.ikili.kibicomputers.core.kernel.fd.StdioSpec
import pro.ikili.kibicomputers.core.kernel.io.ByteStream
import pro.ikili.kibicomputers.core.kernel.obj.HandleEntry
import pro.ikili.kibicomputers.core.kernel.obj.KernelObject
import pro.ikili.kibicomputers.core.kernel.process.DEFAULT_HANDLE_LIMIT
import pro.ikili.kibicomputers.core.kernel.process.HostResourceTable
import pro.ikili.kibicomputers.core.kernel.process.KernelLinkEnv
import pro.ikili.kibicomputers.core.kernel.process.ModuleHash
import pro.ikili.kibicomputers.core.kernel.process.Process
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessObject
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.rt
import pro.ikili.kibicomputers.core.kernel.stateOf
import pro.ikili.kibicomputers.core.kernel.time.Timer
import pro.ikili.kibicomputers.core.kernel.tty.Tty
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.TmpFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.kernel.wait.WakeSink
import pro.ikili.kibicomputers.core.runtime.FakeModule
import pro.ikili.kibicomputers.core.runtime.HostCost
import pro.ikili.kibicomputers.core.runtime.HostFuel
import pro.ikili.kibicomputers.core.runtime.WasmFunctionType
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmValueType
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonValue
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentCall
import pro.ikili.kibicomputers.core.runtime.component.link.HostInterface
import pro.ikili.kibicomputers.core.runtime.component.link.ResourceTable
import pro.ikili.kibicomputers.core.testing.KnownDifferences
import pro.ikili.kibicomputers.core.wasi.kibi.KibiProcess
import pro.ikili.kibicomputers.core.wasi.p1.P1
import pro.ikili.kibicomputers.core.wasi.p1.P1Canonical
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1Exit
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1Kibi
import pro.ikili.kibicomputers.core.wasi.p2.DescriptorEntry
import pro.ikili.kibicomputers.core.wasi.p2.DirectoryStreamEntry
import pro.ikili.kibicomputers.core.wasi.p2.ErrorEntry
import pro.ikili.kibicomputers.core.wasi.p2.KernelEntry
import pro.ikili.kibicomputers.core.wasi.p2.KibiP2Host
import pro.ikili.kibicomputers.core.wasi.p2.MarkerEntry
import pro.ikili.kibicomputers.core.wasi.p2.P2
import pro.ikili.kibicomputers.core.wasi.p2.P2Entry
import pro.ikili.kibicomputers.core.wasi.p2.P2Testing
import pro.ikili.kibicomputers.core.wasi.p2.PollableEntry
import pro.ikili.kibicomputers.core.wasi.p2.StreamEntry
import pro.ikili.kibicomputers.core.wasi.p2.WasiP2Exit
import pro.ikili.kibicomputers.core.wasi.p2.WasiP2Host
import java.lang.management.ManagementFactory
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 登録したホスト関数を全部、最大の引数・満杯の表で呼び、確保したバイト数と触った表の項目の数が、払った燃料に見合うことを確かめる（#1290。原則 15）。
 *
 * - 関数は登録の側から挙げる（p1 の仕様の名前と `kibi:*` の表、p2 のインターフェース・resource）。例（[p1Examples]・[p2Examples]・[dropExamples]）
 *   のない関数は落ちるので、足した関数は例を書くまで通らない
 * - 確保は、プロセスのスレッドの `getThreadAllocatedBytes` の差（時間は測らない）。初回はクラスの読み込みが乗るので、[REPEAT] 回の最小を取る
 * - 触った項目は、表の全項目を見る操作の数え口（`ObjectTable.visited`・`HostResourceTable.visited`）。走査は確保しないので、別に数える
 * - p2 は関数の本体を直に呼び、lift・lower の燃料（[carried]）を足す。lift・lower の確保は `CanonHold` が RAM に数えるので、ここでは見ない
 */
@Timeout(10, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
class HostFunctionWorkTest {
    /** 1 回の呼び出しが払った燃料と、した仕事 */
    private data class Work(val fuel: Long, val allocated: Long, val visited: Long)

    /** 仕事が燃料に見合わなければ、その説明 */
    private fun violation(w: Work): String? {
        val bytes = BASE_BYTES + w.fuel * BYTES_PER_FUEL
        val items = BASE_ITEMS + w.fuel * ITEMS_PER_FUEL
        val problems = listOfNotNull(
            "確保 ${w.allocated} バイト > $bytes".takeIf { w.allocated > bytes },
            "触った項目 ${w.visited} > $items".takeIf { w.visited > items },
        )
        return if (problems.isEmpty()) null else "${problems.joinToString("、")}（燃料 ${w.fuel}）"
    }

    /** 例を [REPEAT] 回呼んだ、仕事ごとの最小（燃料は最小の確保のときの値） */
    private fun best(works: List<Work>): Work = works.minBy { it.allocated }.copy(visited = works.minOf { it.visited })

    private inner class Guest(val m: Machine, val ctx: ProcessContext) {
        val process: Process = checkNotNull(ctx.kernel.processes[ctx.pid])
        private var fresh = 0
        private val children = ArrayList<Int>()

        /** 呼ぶたびに違う数 */
        fun next(): Int = ++fresh

        fun add(obj: KernelObject): Int = ctx.withKernelLock { ctx.kernel.objects.add(obj) }

        fun <T> fds(block: (FdTable) -> T): T = ctx.withKernelLock { block(FdTable(process, ctx.kernel.objects, ctx.wakeSink)) }

        /** [block]（ホスト関数 1 回）の仕事を測る。[declared] は、包みを通らずに呼ぶ p2 の関数の宣言した費用 */
        fun measure(declared: Long, block: () -> Unit): Work {
            val objects = ctx.kernel.objects
            val visited = objects.visited + process.hostResources.visited
            val fuel = ctx.fuelHolder.fuel
            val before = THREADS.getThreadAllocatedBytes(Thread.currentThread().id)
            try {
                block()
            } catch (_: WasmTrapException) {
                // 断るだけの呼び出しも、払った分に見合うかを見る
            } finally {
                last = Work(0, THREADS.getThreadAllocatedBytes(Thread.currentThread().id) - before, objects.visited + process.hostResources.visited - visited)
                last = last.copy(fuel = fuel - ctx.fuelHolder.fuel + ctx.hostWork.take() + declared)
            }
            return last
        }

        /** 最後に測った仕事（`proc_exit`・`shutdown` のように、例外で抜ける関数のため） */
        var last: Work = Work(0, 0, 0)

        fun stream(filled: Boolean): ByteStream = ByteStream(IO).also {
            add(it)
            if (filled) ctx.withKernelLock { it.write(ByteArray(IO), 0, IO, ctx.wakeSink) }
        }

        fun open(path: String, write: Boolean = false): Int = add(m.vfs.open(VfsPath.parse(path), OpenOptions(read = true, write = write)))

        /** 中身のいっぱい入ったイベントキュー */
        fun queue(): EventQueue = EventQueue(EventFilter.ALL, EventLimits.MAX_CAPACITY).also {
            add(it)
            val payload = listOf(EventValue.Bytes(ByteArray(EventLimits.MAX_PAYLOAD_BYTES)))
            ctx.withKernelLock { repeat(EventLimits.MAX_PENDING_BYTES / EventLimits.MAX_PAYLOAD_BYTES) { _ -> it.offer(KernelEvent("e", "s", payload), ctx.wakeSink) } }
        }

        /** 終わっていない子のプロセスと、そのハンドル */
        fun child(): ProcessObject = ctx.withKernelLock {
            val pid = 1_000 + next()
            val obj = ProcessObject(pid)
            val child = Process(pid, ctx.pid, ProcessKind.WAIT_POINT, ModuleHash.of(byteArrayOf(1)), false, List(KibiProcess.MAX_LIST_ARGS) { "x".repeat(15) })
            child.objectId = ctx.kernel.objects.add(obj)
            ctx.kernel.processes.add(child)
            children += pid
            obj
        }

        /** [child] で作ったものを表から外す（動かすスレッドがないので、残すと台が終わらない） */
        fun removeChildren() = ctx.withKernelLock {
            for (pid in children) ctx.kernel.processes.remove(pid)
            children.clear()
        }

        fun finished(): PendingDeviceCall = PendingDeviceCall(PendingDeviceCall.State.Done(CallResult.Values(listOf(PAYLOAD)))).also { add(it) }
    }

    private class LoadDevice : Device {
        override val kind: String = "test:device"
        override val methods: DeviceMethods = DeviceMethods.builder().apply {
            direct("echo") { _, _ -> arrayOf(PAYLOAD) }
            for (i in 1 until DeviceLimits.MAX_METHODS) direct("m$i".padEnd(DeviceLimits.MAX_METHOD_BYTES, 'x')) { _, _ -> emptyArray() }
        }.build()
    }

    /** 新しい台のプロセスの中で [body] を動かす。終わり方は見ない（自分を止める関数があるため） */
    private fun inProcess(program: (Harness) -> Program, args: List<String>, configure: (ProcessContext, pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig.Builder) -> Unit, body: Guest.() -> Unit) {
        Harness().use { h ->
            val m = h.machine(fuelPerTick = 1_000_000_000, memoryBytes = 64L * 1_024 * 1_024)
            m.vfs.mount(VfsPath.ROOT, TmpFileSystem(m.memoryAccount) { 0 }, readOnly = false, source = "test:root")
            for (d in listOf("/d", "/m")) m.vfs.createDirectory(VfsPath.parse(d))
            for (i in 1..DIRECTORY_ENTRIES) m.vfs.createDirectory(VfsPath.parse("/d/entry$i"))
            m.vfs.open(VfsPath.parse("/f"), OpenOptions(read = true, write = true, create = true)).let { m.vfs.write(it, ByteArray(IO), 0, IO) }
            for (i in 1..MOUNTS) {
                m.vfs.createDirectory(VfsPath.parse("/m/$i"))
                m.vfs.mount(VfsPath.parse("/m/$i"), TestMemoryFileSystem(), readOnly = false, source = "test:$i")
            }
            m.devices.attach(ADDRESS, LoadDevice())
            for (i in 1..OTHER_DEVICES) m.devices.attach("00000000-0000-4000-9000-%012x".format(i), LoadDevice())
            val failure = AtomicReference<Throwable>()
            val started = AtomicBoolean()
            val driver = TestDriver(ProcessKind.BLOCKING, onConfigure = configure) { ctx ->
                val guest = Guest(m, ctx)
                started.set(true)
                try {
                    guest.body()
                } catch (t: Throwable) {
                    if (t !is ProcessKilledException && t !is WasiP1Exit && t !is WasiP2Exit) failure.set(t)
                } finally {
                    guest.removeChildren()
                }
                StepResult.Exit(0)
            }
            val options = SpawnOptions(args = args, env = emptyMap(), stdio = StdioSpec(StdioSource.Closed, StdioSource.Closed, StdioSource.Closed), fds = SpawnOptions.ROOT_PREOPEN)
            val pid = m.spawn(program(h), driver, options, 0)
            eventually(60_000, "終わらない") {
                h.scheduler.tick()
                m.stateOf(pid).isTerminal
            }
            failure.get()?.let { throw it }
            assertTrue(started.get()) { "始まらなかった: ${m.rt(pid).lastError}" }
        }
    }

    // ---- p1 ----

    /** p1 の関数 1 つの例: 呼ぶ前の用意をして、引数を返す */
    private class P1Example(val once: Boolean, val args: P1Guest.() -> LongArray)

    private inner class P1Guest(val g: Guest) {
        val mem = g.ctx.instance.memory!!
        private var at = 1_024

        fun reset() {
            at = 1_024
        }

        /** [size] バイトの場所（8 バイト境界） */
        fun space(size: Int): Long = at.toLong().also { at += (size + 7) / 8 * 8 }

        fun text(s: String): LongArray {
            val bytes = s.toByteArray()
            val p = space(bytes.size)
            mem.write(p.toInt(), bytes)
            return longArrayOf(p, bytes.size.toLong())
        }

        /** 8 バイトの (番地, 長さ) を [count] 個。どれも [len] バイトの同じ中身を指す */
        fun list(count: Int, len: Int): LongArray {
            val content = space(len)
            mem.write(content.toInt(), ByteArray(len) { 'a'.code.toByte() })
            val p = space(count * 8)
            for (i in 0 until count) {
                mem.writeI32(p.toInt() + i * 8, content.toInt())
                mem.writeI32(p.toInt() + i * 8 + 4, len)
            }
            return longArrayOf(p, count.toLong())
        }

        /** 合わせて 64 KiB の iovec */
        fun iov(): LongArray = list(1_024, IO / 1_024)

        val ret: Long get() = space(64)

        fun fd(objectId: Int): Long = g.fds { it.install(objectId) }.toLong()

        fun fd(obj: KernelObject): Long = fd(g.add(obj))

        fun file(): Long = fd(g.open("/f", write = true))

        fun dir(): Long = fd(g.open("/d"))

        fun tty(): Long = fd(Tty(4_096, 16_384))

        /** device の値の並び（64 KiB の bytes 1 つ） */
        fun values(): LongArray {
            val content = space(DeviceLimits.MAX_PAYLOAD_BYTES)
            val p = space(P1Canonical.DEVICE_VALUE_SIZE)
            mem.writeU8(p.toInt(), P1Canonical.DEVICE_VALUE_BYTES)
            mem.writeI32(p.toInt() + 8, content.toInt())
            mem.writeI32(p.toInt() + 12, DeviceLimits.MAX_PAYLOAD_BYTES)
            return longArrayOf(p, 1)
        }

        /** 残りが数個になるまで fd 表を埋める */
        fun fill() = g.fds { t ->
            val any = t.entries().keys.first()
            while (t.size < DEFAULT_HANDLE_LIMIT - 4) t.dup(any)
        }
    }

    private val p1Examples: Map<String, P1Example> = buildMap {
        fun ex(name: String, once: Boolean = false, args: P1Guest.() -> LongArray) = check(put(name, P1Example(once, args)) == null) { "$name が 2 つある" }
        for (n in listOf("args_get", "environ_get")) ex(n) { longArrayOf(space(200_000), space(200_000)) }
        for (n in listOf("args_sizes_get", "environ_sizes_get")) ex(n) { longArrayOf(ret, ret) }
        ex("clock_res_get") { longArrayOf(1, ret) }
        ex("clock_time_get") { longArrayOf(1, 0, ret) }
        ex("random_get") { longArrayOf(0, 1L shl 20) }
        ex("sched_yield") { longArrayOf() }
        ex("proc_exit", once = true) { longArrayOf(3) }
        ex("poll_oneoff") {
            // すぐそろう fd の読み 1,024 個
            val f = file()
            val subs = space(P1.SUBSCRIPTION_SIZE * 1_024)
            for (i in 0 until 1_024) {
                mem.writeU8(subs.toInt() + i * P1.SUBSCRIPTION_SIZE + 8, P1.EVENTTYPE_FD_READ)
                mem.writeI32(subs.toInt() + i * P1.SUBSCRIPTION_SIZE + 16, f.toInt())
            }
            longArrayOf(subs, space(32 * 1_024), 1_024, ret)
        }
        ex("fd_advise") { longArrayOf(file(), 0, IO.toLong(), 0) }
        ex("fd_allocate") { longArrayOf(file(), 0, IO.toLong()) }
        for (n in listOf("fd_close", "fd_datasync", "fd_sync")) ex(n) { longArrayOf(file()) }
        for (n in listOf("fd_fdstat_get", "fd_filestat_get", "fd_tell")) ex(n) { longArrayOf(file(), ret) }
        ex("fd_fdstat_set_flags") { longArrayOf(file(), 4) }
        ex("fd_fdstat_set_rights") { longArrayOf(file(), P1.RIGHTS_ALL, P1.RIGHTS_ALL) }
        ex("fd_filestat_set_size") { longArrayOf(file(), IO.toLong()) }
        ex("fd_filestat_set_times") { longArrayOf(file(), 1, 1, 5) }
        ex("fd_pread") { longArrayOf(file()) + iov() + longArrayOf(0, ret) }
        ex("fd_pwrite") { longArrayOf(file()) + iov() + longArrayOf(0, ret) }
        ex("fd_read") { longArrayOf(fd(g.stream(filled = true).id)) + iov() + ret }
        ex("fd_write") { longArrayOf(fd(g.stream(filled = false).id)) + iov() + ret }
        ex("fd_prestat_get") { longArrayOf(3, ret) }
        ex("fd_prestat_dir_name") { longArrayOf(3, space(4_096), 4_096) }
        // 書く場所が 0 でも、全項目を列挙する
        ex("fd_readdir") { longArrayOf(dir(), ret, 0, 0, ret) }
        ex("fd_renumber") { longArrayOf(file(), file()) }
        ex("fd_seek") { longArrayOf(file(), 0, 0, ret) }
        ex("path_create_directory") { longArrayOf(3) + text(DEEP) }
        ex("path_filestat_get") { longArrayOf(3, 0) + text(DEEP) + ret }
        ex("path_filestat_set_times") { longArrayOf(3, 0) + text(DEEP) + longArrayOf(1, 1, 5) }
        ex("path_link") { longArrayOf(3, 0) + text(DEEP) + 3L + text(DEEP) }
        ex("path_open") { longArrayOf(3, 0) + text(DEEP) + longArrayOf(0, P1.RIGHTS_ALL, P1.RIGHTS_ALL, 0, ret) }
        ex("path_readlink") { longArrayOf(3) + text(DEEP) + longArrayOf(space(4_096), 4_096, ret) }
        ex("path_remove_directory") { longArrayOf(3) + text(DEEP) }
        ex("path_rename") { longArrayOf(3) + text(DEEP) + 3L + text(DEEP) }
        ex("path_symlink") { text(DEEP) + 3L + text(DEEP) }
        ex("path_unlink_file") { longArrayOf(3) + text(DEEP) }

        val events = WasiP1Kibi.EVENTS
        ex("$events.[static]event-queue.open") { list(EventLimits.MAX_FILTER_TYPES, EventLimits.MAX_TYPE_BYTES) + longArrayOf(1, EventLimits.MAX_CAPACITY.toLong(), ret) }
        ex("$events.[method]event-queue.take") { longArrayOf(fd(g.queue().id), 1_024, ret) }
        ex("$events.[resource-drop]event-queue") { longArrayOf(fd(g.queue().id)) }
        val timers = WasiP1Kibi.TIMERS
        ex("$timers.[static]timer.create") { longArrayOf(1, fd(g.queue().id), 7, ret) }
        for (n in listOf("set-after", "set-at")) ex("$timers.[method]timer.$n") { longArrayOf(fd(Timer()), 1L shl 40, 1L shl 40, ret) }
        for (n in listOf("cancel", "read")) ex("$timers.[method]timer.$n") { longArrayOf(fd(Timer()), ret) }
        ex("$timers.[resource-drop]timer") { longArrayOf(fd(Timer())) }
        for (n in listOf("uptime-ticks", "world-ticks")) ex("${WasiP1Kibi.CLOCK}.$n") { longArrayOf() }
        ex("${WasiP1Kibi.MEMORY}.remaining") { longArrayOf() }
        ex("${WasiP1Kibi.MEMORY}.commit") { longArrayOf(0, 1L shl 20, 0) }
        ex("${WasiP1Kibi.POWER}.shutdown", once = true) { longArrayOf() }
        ex("${WasiP1Kibi.POWER}.reboot", once = true) { longArrayOf(ret) }
        ex("${WasiP1Kibi.ACCESS}.get-access") { longArrayOf(ret) }
        for (n in listOf("add", "remove", "transfer")) ex("${WasiP1Kibi.ACCESS}.request-$n") { text("x".repeat(64)) + ret }
        ex("${WasiP1Kibi.IO_FD}.dup") { longArrayOf(file(), ret) }
        ex("${WasiP1Kibi.IO_FD}.dup-to") { longArrayOf(file(), file(), ret) }
        ex("${WasiP1Kibi.IO_PIPE}.create") { longArrayOf(ret) }
        val tty = WasiP1Kibi.IO_TTY
        ex("$tty.is-tty") { longArrayOf(tty()) }
        for (n in listOf("get-mode", "get-size", "get-foreground")) ex("$tty.$n") { longArrayOf(tty(), ret) }
        ex("$tty.set-mode") { longArrayOf(tty(), 31, ret) }
        ex("$tty.set-foreground") { longArrayOf(tty(), g.ctx.pid.toLong(), ret) }
        val mounts = WasiP1Kibi.FS_MOUNTS
        ex("$mounts.mount") { text("x".repeat(128)) + text(DEEP) + longArrayOf(0, ret) }
        ex("$mounts.unmount") { text(DEEP) + ret }
        for (n in listOf("list-mounts", "list-disks")) ex("$mounts.$n") { longArrayOf(ret) }

        val process = WasiP1Kibi.PROCESS
        ex("$process.[static]process.spawn") {
            text("/none") + list(KibiProcess.MAX_ARGS, 7) + longArrayOf(0, 0, 0, 0, 0, 0) + longArrayOf(space(8), 0, ret)
        }
        ex("$process.[method]process.pid") { longArrayOf(fd(g.child().id)) }
        ex("$process.[method]process.status") { longArrayOf(fd(g.child().id), ret) }
        ex("$process.[method]process.kill") { longArrayOf(fd(g.child().id), 0, ret) }
        ex("$process.[resource-drop]process") { longArrayOf(fd(g.child().id)) }
        ex("$process.kill-pid") { longArrayOf(g.child().pid.toLong(), 0, ret) }
        ex("$process.list-processes") {
            repeat(8) { g.child() }
            longArrayOf(ret)
        }
        for (n in listOf("self-pid", "parent-pid")) ex("$process.$n") { longArrayOf() }
        ex("$process.set-signal-ignored") { longArrayOf(0, 1, ret) }
        ex("$process.get-cwd") { longArrayOf(ret) }
        ex("$process.set-cwd") { text(DEEP) + ret }

        val device = WasiP1Kibi.DEVICE
        ex("$device.list-devices") { longArrayOf(ret) }
        ex("$device.[static]device.open") { text(ADDRESS) + ret }
        for (n in listOf("info", "methods")) ex("$device.[method]device.$n") { longArrayOf(fd(DeviceHandle(ADDRESS, "test:device")), ret) }
        for (n in listOf("invoke", "start")) ex("$device.[method]device.$n") { longArrayOf(fd(DeviceHandle(ADDRESS, "test:device"))) + text("echo") + values() + ret }
        ex("$device.[method]pending-call.take") { longArrayOf(fd(g.finished().id), ret) }
        ex("$device.[resource-drop]device") { longArrayOf(fd(DeviceHandle(ADDRESS, "test:device"))) }
        ex("$device.[resource-drop]pending-call") { longArrayOf(fd(g.finished().id)) }
    }

    /** p1 の全関数（登録の側から）。モジュール → 名前。仕様の関数はモジュールを付けない名前で挙げる */
    private val p1Functions: Map<String, Pair<String, String>> =
        WasiP1.specFunctions.filter { WasiP1.typeOf(it) != null }.associateWith { P1.MODULE to it } +
            WasiP1Kibi.functions.associateBy { (module, name) -> "$module.$name" }

    private fun p1Work(key: String, example: P1Example): Work {
        val (module, name) = p1Functions.getValue(key)
        val type = if (module == P1.MODULE) WasiP1.typeOf(name)!! else WasiP1Kibi.typeOf(module, name)!!
        // cabi_realloc は、いつも同じ広い場所を返す（中身は読まない）
        val fake = FakeModule.builder().fuelMetered().memory(PAGES)
            .import(module, name, type)
            .export("f", type) { c, args -> c.callImport(module, name, *args) }
            .export(WasiP1Kibi.REALLOC, WasiP1Kibi.REALLOC_TYPE) { _, _ -> longArrayOf(REALLOC_AT) }
            .build()
        val works = ArrayList<Work>()
        repeat(if (example.once) REPEAT else 1) {
            inProcess({ h -> h.program(fake) }, listOf("x".repeat(60_000)), { ctx, c -> WasiP1.register(ctx, c, fake, blocking = true) }) {
                val p1 = P1Guest(this)
                repeat(if (example.once) 1 else REPEAT) {
                    p1.reset()
                    val args = example.args(p1)
                    p1.fill()
                    try {
                        measure(0) { ctx.instance.call("f", *args) }
                    } finally {
                        works += last
                        removeChildren()
                    }
                    fds { t -> t.entries().keys.filter { it > 3 }.forEach(t::close) }
                }
            }
        }
        return best(works)
    }

    // ---- p2 ----

    private val component: Program by lazy { Program.component(P2Testing.loadWat("(component (core module \$m) (core instance (instantiate \$m)))")) }

    /** p2 の関数 1 つの例: 呼ぶ前の用意をして、引数を返す */
    private class P2Example(val once: Boolean, val args: P2Guest.() -> List<CanonValue>)

    private inner class P2Guest(val g: Guest) {
        fun own(entry: P2Entry): CanonValue = P2.own(g.ctx, entry)

        fun input(filled: Boolean = true): CanonValue = own(StreamEntry(HandleEntry(g.stream(filled).id), input = true))

        fun output(): CanonValue = own(StreamEntry(HandleEntry(g.stream(filled = false).id), input = false).also { it.allowance = IO.toLong() })

        fun file(): CanonValue = own(DescriptorEntry(HandleEntry(g.open("/f", write = true)), ALL_FLAGS))

        fun dir(path: String = "/d"): CanonValue = own(DescriptorEntry(HandleEntry(g.open(path)), ALL_FLAGS))

        fun kernel(obj: KernelObject, label: String): CanonValue = kernel(g.add(obj), label)

        fun kernel(objectId: Int, label: String): CanonValue = own(KernelEntry(HandleEntry(objectId), label))

        fun device(): CanonValue = kernel(DeviceHandle(ADDRESS, "test:device"), "device")

        fun child(): CanonValue = kernel(g.child().id, "process")

        fun tty(): CanonValue = CanonValue.I32(g.fds { it.install(g.add(Tty(4_096, 16_384))) })

        val bytes: CanonValue get() = CanonValue.Bytes(ByteArray(IO))
        val deep: CanonValue get() = CanonValue.str(DEEP)

        /** 残りが数個になるまで resource の表を埋める */
        fun fill() = g.ctx.withKernelLock { while (g.process.hostResources.size < HostResourceTable.LIMIT - 8) g.process.hostResources.add(MarkerEntry("filler")) }
    }

    private fun i32(v: Int): CanonValue = CanonValue.I32(v)

    private fun i64(v: Long): CanonValue = CanonValue.I64(v)

    private fun spawnOptions(): CanonValue = CanonValue.Fields(
        listOf(CanonValue.Items(List(KibiProcess.MAX_ARGS) { CanonValue.str("aaaaaaa") }), CanonValue.NONE, CanonValue.NONE, CanonValue.Items(emptyList())),
    )

    private val p2Examples: Map<String, P2Example> = buildMap {
        fun ex(name: String, once: Boolean = false, args: P2Guest.() -> List<CanonValue>) = check(put(name, P2Example(once, args)) == null) { "$name が 2 つある" }
        val none: P2Guest.() -> List<CanonValue> = { emptyList() }
        val flags = CanonValue.Flags(0)
        val now = CanonValue.Case(1, null)

        ex("wasi:io/error#[method]error.to-debug-string") { listOf(own(ErrorEntry(Errno.IO))) }
        for (n in listOf("ready", "block")) ex("wasi:io/poll#[method]pollable.$n") { listOf(own(PollableEntry.Ready(0))) }
        ex("wasi:io/poll#poll") {
            val p = own(PollableEntry.Ready(0))
            listOf(CanonValue.Items(List(1_024) { p }))
        }
        val streams = "wasi:io/streams"
        for (n in listOf("read", "blocking-read", "skip", "blocking-skip")) ex("$streams#[method]input-stream.$n") { listOf(input(), i64(Long.MAX_VALUE)) }
        ex("$streams#[method]input-stream.subscribe") { listOf(input()) }
        for (n in listOf("check-write", "flush", "blocking-flush", "subscribe")) ex("$streams#[method]output-stream.$n") { listOf(output()) }
        ex("$streams#[method]output-stream.write") { listOf(output(), bytes) }
        ex("$streams#[method]output-stream.blocking-write-and-flush") { listOf(output(), CanonValue.Bytes(ByteArray(P2.MAX_BLOCKING_WRITE.toInt()))) }
        ex("$streams#[method]output-stream.write-zeroes") { listOf(output(), i64(IO.toLong())) }
        ex("$streams#[method]output-stream.blocking-write-zeroes-and-flush") { listOf(output(), i64(P2.MAX_BLOCKING_WRITE)) }
        for (n in listOf("splice", "blocking-splice")) ex("$streams#[method]output-stream.$n") { listOf(output(), input(), i64(Long.MAX_VALUE)) }

        for (n in listOf("get-environment", "get-arguments", "initial-cwd")) ex("wasi:cli/environment#$n", args = none)
        ex("wasi:cli/exit#exit", once = true) { listOf(CanonValue.ok()) }
        ex("wasi:cli/exit#exit-with-code", once = true) { listOf(i32(3)) }
        for (n in listOf("stdin", "stdout", "stderr")) {
            ex("wasi:cli/$n#get-$n", args = none)
            ex("wasi:cli/terminal-$n#get-terminal-$n", args = none)
        }
        for (n in listOf("now", "resolution")) {
            ex("wasi:clocks/monotonic-clock#$n", args = none)
            ex("wasi:clocks/wall-clock#$n", args = none)
        }
        for (n in listOf("instant", "duration")) ex("wasi:clocks/monotonic-clock#subscribe-$n") { listOf(i64(1)) }
        ex("wasi:random/random#get-random-bytes") { listOf(i64(1L shl 20)) }
        ex("wasi:random/random#get-random-u64", args = none)
        ex("wasi:random/insecure#get-insecure-random-bytes") { listOf(i64(1L shl 20)) }
        ex("wasi:random/insecure#get-insecure-random-u64", args = none)
        ex("wasi:random/insecure-seed#insecure-seed", args = none)

        val fs = "wasi:filesystem/types#[method]descriptor"
        for (n in listOf("read-via-stream", "write-via-stream", "set-size")) ex("$fs.$n") { listOf(file(), i64(0)) }
        for (n in listOf("append-via-stream", "sync-data", "sync", "get-flags", "get-type", "stat", "metadata-hash")) ex("$fs.$n") { listOf(file()) }
        ex("$fs.advise") { listOf(file(), i64(0), i64(IO.toLong()), CanonValue.Case(0, null)) }
        ex("$fs.set-times") { listOf(file(), now, now) }
        ex("$fs.read") { listOf(file(), i64(Long.MAX_VALUE), i64(0)) }
        ex("$fs.write") { listOf(file(), bytes, i64(0)) }
        ex("$fs.read-directory") { listOf(dir()) }
        for (n in listOf("create-directory-at", "remove-directory-at", "unlink-file-at", "readlink-at")) ex("$fs.$n") { listOf(dir(), deep) }
        for (n in listOf("stat-at", "metadata-hash-at")) ex("$fs.$n") { listOf(dir(), flags, deep) }
        ex("$fs.set-times-at") { listOf(dir(), flags, deep, now, now) }
        ex("$fs.link-at") { listOf(dir(), flags, deep, dir(), deep) }
        ex("$fs.open-at") { listOf(dir(), flags, deep, flags, CanonValue.Flags(1)) }
        ex("$fs.rename-at") { listOf(dir(), deep, dir(), deep) }
        ex("$fs.symlink-at") { listOf(dir(), deep, deep) }
        ex("$fs.is-same-object") { listOf(file(), file()) }
        ex("wasi:filesystem/types#[method]directory-entry-stream.read-directory-entry") {
            listOf(own(DirectoryStreamEntry(g.open("/d")).also { it.last = "a" }))
        }
        ex("wasi:filesystem/types#filesystem-error-code") { listOf(own(ErrorEntry(Errno.IO))) }
        ex("wasi:filesystem/preopens#get-directories", args = none)

        ex("wasi:sockets/instance-network#instance-network", args = none)
        // まだ not-supported を返すだけ（#164）。引数は読まない
        for (n in listOf("tcp-create-socket#create-tcp-socket", "udp-create-socket#create-udp-socket", "ip-name-lookup#resolve-addresses")) ex("wasi:sockets/$n", args = none)

        val events = "kibi:kernel/events"
        ex("$events#[static]event-queue.open") {
            listOf(CanonValue.Items(List(EventLimits.MAX_FILTER_TYPES) { CanonValue.str("$it".padEnd(EventLimits.MAX_TYPE_BYTES, 'x')) }), CanonValue.some(i32(EventLimits.MAX_CAPACITY)))
        }
        ex("$events#[method]event-queue.take") { listOf(kernel(g.queue().id, "event-queue"), i32(1_024)) }
        ex("$events-poll#subscribe") { listOf(kernel(g.queue().id, "event-queue")) }
        val timers = "kibi:kernel/timers"
        ex("$timers#[static]timer.create") { listOf(CanonValue.some(CanonValue.Fields(listOf(kernel(g.queue().id, "event-queue"), i64(7))))) }
        for (n in listOf("set-after", "set-at")) ex("$timers#[method]timer.$n") { listOf(kernel(Timer(), "timer"), i64(1L shl 40), i64(1L shl 40)) }
        for (n in listOf("cancel", "read")) ex("$timers#[method]timer.$n") { listOf(kernel(Timer(), "timer")) }
        ex("$timers-poll#subscribe") { listOf(kernel(Timer(), "timer")) }
        ex("kibi:io/pipe-streams#create", args = none)
        for (n in listOf("is-tty", "get-mode", "get-size", "get-foreground")) ex("kibi:io/tty#$n") { listOf(tty()) }
        ex("kibi:io/tty#set-mode") { listOf(tty(), CanonValue.Flags(31)) }
        ex("kibi:io/tty#set-foreground") { listOf(tty(), i32(g.ctx.pid)) }
        ex("kibi:fs/mounts#mount") { listOf(CanonValue.str("x".repeat(128)), deep, CanonValue.FALSE) }
        ex("kibi:fs/mounts#unmount") { listOf(deep) }
        for (n in listOf("list-mounts", "list-disks")) ex("kibi:fs/mounts#$n", args = none)
        ex("kibi:computer/memory#remaining", args = none)
        ex("kibi:computer/memory#commit") { listOf(i32(0), i32(1 shl 20), i64(0)) }
        for (n in listOf("uptime-ticks", "world-ticks")) ex("kibi:computer/clock#$n", args = none)
        for (n in listOf("shutdown", "reboot")) ex("kibi:computer/power#$n", once = true, args = none)
        ex("kibi:computer/access#get-access", args = none)
        for (n in listOf("add", "remove", "transfer")) ex("kibi:computer/access#request-$n") { listOf(CanonValue.str("x".repeat(64))) }

        val process = "kibi:process/process"
        ex("$process#[static]process.spawn") { listOf(CanonValue.str("/none"), spawnOptions()) }
        ex("$process-poll#spawn-with-handles") { listOf(CanonValue.str("/none"), spawnOptions(), CanonValue.Items(emptyList())) }
        for (n in listOf("pid", "status")) ex("$process#[method]process.$n") { listOf(child()) }
        ex("$process#[method]process.kill") { listOf(child(), CanonValue.Case(0, null)) }
        ex("$process-poll#subscribe") { listOf(child()) }
        ex("$process#kill-pid") { listOf(i32(g.child().pid), CanonValue.Case(0, null)) }
        ex("$process#list-processes") {
            repeat(8) { g.child() }
            emptyList()
        }
        for (n in listOf("self-pid", "parent-pid", "get-cwd")) ex("$process#$n", args = none)
        ex("$process#set-signal-ignored") { listOf(CanonValue.Case(0, null), CanonValue.TRUE) }
        ex("$process#set-cwd") { listOf(deep) }

        val bus = "kibi:device/bus"
        ex("$bus#list-devices", args = none)
        ex("$bus#[static]device.open") { listOf(CanonValue.str(ADDRESS)) }
        for (n in listOf("info", "methods")) ex("$bus#[method]device.$n") { listOf(device()) }
        for (n in listOf("invoke", "start")) {
            ex("$bus#[method]device.$n") { listOf(device(), CanonValue.str("echo"), CanonValue.Items(listOf(CanonValue.Case(P1Canonical.DEVICE_VALUE_BYTES, bytes)))) }
        }
        ex("$bus#[method]pending-call.take") { listOf(kernel(g.finished().id, "pending-call")) }
        ex("$bus-poll#subscribe") { listOf(kernel(g.finished().id, "pending-call")) }
    }

    /** resource の drop（どれも [P2.drop] を通る）の例。名前は WIT の resource */
    private val dropExamples: Map<String, P2Guest.() -> CanonValue> = mapOf(
        "error" to { own(ErrorEntry(Errno.IO)) },
        "pollable" to { own(PollableEntry.Ready(0)) },
        "input-stream" to { input() },
        "output-stream" to { output() },
        "terminal-input" to { own(MarkerEntry("terminal-input")) },
        "terminal-output" to { own(MarkerEntry("terminal-output")) },
        "descriptor" to { file() },
        "directory-entry-stream" to { own(DirectoryStreamEntry(g.open("/d"))) },
        "network" to { own(MarkerEntry("network")) },
        "event-queue" to { kernel(g.queue().id, "event-queue") },
        "timer" to { kernel(Timer(), "timer") },
        // 最後のハンドルを閉じると、親の表をもう一度全部見る
        "process" to { child() },
        "device" to { device() },
        "pending-call" to { kernel(g.finished().id, "pending-call") },
    )

    private val interfaces: Map<String, HostInterface> get() = WasiP2Host.interfaces + KibiP2Host.interfaces

    private fun p2Process(once: Boolean, body: P2Guest.() -> Unit): List<Work> {
        val works = ArrayList<Work>()
        repeat(if (once) REPEAT else 1) {
            inProcess({ component }, listOf("x".repeat(60_000)), { _, _ -> }) {
                val p2 = P2Guest(this)
                repeat(if (once) 1 else REPEAT) {
                    try {
                        p2.body()
                    } finally {
                        works += last
                        removeChildren()
                    }
                    ctx.withKernelLock {
                        val table = process.hostResources
                        val reps = ArrayList<Int>()
                        table.forEach { rep, _ -> reps += rep }
                        reps.forEach(table::remove)
                    }
                    fds { t -> t.entries().keys.filter { it > 3 }.forEach(t::close) }
                }
            }
        }
        return works
    }

    /** lift・lower が値 [v] を運ぶ燃料（`LinkedComponent.cost` と同じ: 値 1 つで 1、バイト 8 つで 1） */
    private fun carried(v: CanonValue): Long = 1 + when (v) {
        is CanonValue.Bytes -> v.bytes.size / 8L
        is CanonValue.Str -> v.value.length / 8L
        is CanonValue.Items -> v.items.sumOf(::carried)
        is CanonValue.Fields -> v.fields.sumOf(::carried)
        is CanonValue.Case -> v.payload?.let(::carried) ?: 0
        else -> 0
    }

    private fun p2Work(key: String, example: P2Example): Work {
        val (iface, name) = key.split("#")
        val f = interfaces.getValue(iface).functions.getValue(name)
        return best(
            p2Process(example.once) {
                val args = example.args(this)
                fill()
                val call = ComponentCall(g.ctx.component, object : KernelLinkEnv(g.ctx) {}, iface, name)
                val declared = f.cost.of(LongArray(16).also { a -> (args.firstOrNull() as? CanonValue.I64)?.let { a[0] = it.value } })
                var result: CanonValue? = null
                g.measure(declared + args.sumOf(::carried)) { result = f.body.call(call, args) }
                g.last = g.last.copy(fuel = g.last.fuel + (result?.let(::carried) ?: 0))
            },
        )
    }

    // ---- 検査 ----

    /** まだ直していない、見合わない関数 */
    private val known = KnownDifferences {
        val fs = "wasi:filesystem/types#[method]"
        differAt(
            "ディレクトリの全項目を、読んだ数で払わずに列挙する",
            1280,
            listOf("fd_readdir", "${fs}directory-entry-stream.read-directory-entry").associateWith { "確保" },
        )
        differAt(
            "パスを、段の数で払わずに解く",
            1280,
            listOf(
                "path_create_directory", "path_filestat_get", "path_filestat_set_times", "path_open", "path_readlink", "path_remove_directory",
                "path_rename", "path_unlink_file", "${fs}descriptor.create-directory-at", "${fs}descriptor.remove-directory-at",
                "${fs}descriptor.unlink-file-at", "${fs}descriptor.readlink-at", "${fs}descriptor.stat-at", "${fs}descriptor.metadata-hash-at",
                "${fs}descriptor.set-times-at", "${fs}descriptor.link-at", "${fs}descriptor.open-at", "${fs}descriptor.rename-at",
                "${fs}descriptor.symlink-at", "${WasiP1Kibi.FS_MOUNTS}.unmount", "kibi:fs/mounts#unmount",
                "${WasiP1Kibi.PROCESS}.set-cwd", "kibi:process/process#set-cwd",
            ).associateWith { "確保" },
        )
    }

    @Test
    fun `どのホスト関数も、最大の引数で呼んだときの確保と触った項目が、払った燃料に見合う`() = timeout(Duration.ofMinutes(8)) {
        // 例のない関数・関数のない例
        assertEquals(p1Functions.keys.toSortedSet(), p1Examples.keys.toSortedSet(), "p1 の例と関数が合わない")
        val p2Functions = interfaces.flatMap { (iface, i) -> i.functions.keys.map { "$iface#$it" } }.toSet()
        val unreachable = p2Functions.filter { it.startsWith("wasi:sockets/") && it.substringAfter('#').startsWith("[method]") }.toSet()
        assertEquals((p2Functions - unreachable).toSortedSet(), p2Examples.keys.toSortedSet(), "p2 の例と関数が合わない")
        val resources = interfaces.values.flatMap { it.resources.keys }.toSet()
        assertEquals((resources - SOCKET_RESOURCES).toSortedSet(), dropExamples.keys.toSortedSet(), "drop の例と resource が合わない")
        assertTrue(p1Examples.size + p2Examples.size > 180, "関数が見つからない（検査が空振りしている）")

        val works = LinkedHashMap<String, Work>()
        for ((key, example) in p1Examples) works[key] = p1Work(key, example)
        for ((key, example) in p2Examples) works[key] = p2Work(key, example)
        for ((name, entry) in dropExamples) {
            works["[resource-drop]$name"] = best(
                p2Process(once = false) {
                    val v = entry(this) as CanonValue.Handle
                    fill()
                    g.measure(HostFuel.CALL) { P2.drop(g.ctx, v.value) }
                },
            )
        }
        for ((name, w) in works.entries.sortedByDescending { (it.value.allocated - BASE_BYTES).toDouble() / it.value.fuel }.take(12)) println("#1290 $name: $w")
        for ((name, w) in works) {
            // 自分の台を止める関数は、止められた呼び出しなので払わない（ProcessRunner.payHostWork）
            if ("computer/power" !in name) assertTrue(w.fuel >= HostFuel.CALL, "$name が基本料金を払っていない: $w")
        }
        known.assertMatches(works.mapNotNull { (name, w) -> violation(w)?.let { name to it } }.toMap())
    }

    @Test
    fun `まだないソケットのメソッドは、何もせずにトラップする`() = timeout(Duration.ofMinutes(2)) {
        // 実装したら、この検査が落ちる（p2Examples に最大の引数の例を足し、ここの対象から外す）
        val methods = WasiP2Host.interfaces.filterKeys { it.startsWith("wasi:sockets/") }
            .flatMap { (iface, i) -> i.functions.filterKeys { it.startsWith("[method]") }.map { Triple(iface, it.key, it.value) } }
        assertTrue(methods.size > 30, "${methods.size}")
        inProcess({ component }, emptyList(), { _, _ -> }) {
            for ((iface, name, f) in methods) {
                val e = org.junit.jupiter.api.assertThrows<WasmTrapException> {
                    f.body.call(ComponentCall(ctx.component, object : KernelLinkEnv(ctx) {}, iface, name), emptyList())
                }
                assertTrue("#164" in e.message!!, "$iface#$name: ${e.message}")
            }
        }
    }

    @Test
    fun `ゲストのresourceの表の1項目の確保は、基本料金に見合う`() {
        // resource.new・rep・drop（LinkedComponent が基本料金だけで付ける）が触るのは、この表の 1 項目だけ。表が伸びる分はならす
        val table = ResourceTable()
        val n = 20_000
        val before = THREADS.getThreadAllocatedBytes(Thread.currentThread().id)
        val handles = IntArray(n) { table.addOwn(1, it) }
        for (h in handles) table.remove(h)
        val each = (THREADS.getThreadAllocatedBytes(Thread.currentThread().id) - before) / n
        assertNull(violation(Work(HostFuel.CALL, each, 0)))
    }

    @Test
    fun `わざと費用に見合わない関数を足すと、検査が見つける`() = timeout(Duration.ofMinutes(2)) {
        val allocating = P2.body(HostCost.CALL) { _, a -> CanonValue.Bytes(ByteArray((a[0] as CanonValue.I32).value)) }
        val scanning = P2.body(HostCost.CALL) { ctx, _ -> CanonValue.I32(ctx.withKernelLock { P2.tableLocked(ctx).count { true } }) }
        val paying = P2.body(HostCost.CALL) { ctx, a ->
            val n = (a[0] as CanonValue.I32).value
            ctx.hostWork.add(HostFuel.bytes(n))
            CanonValue.Bytes(ByteArray(n))
        }
        fun workOf(f: pro.ikili.kibicomputers.core.wasi.p2.P2Function): Work = best(
            p2Process(once = false) {
                fill()
                val call = ComponentCall(g.ctx.component, object : KernelLinkEnv(g.ctx) {}, "test", "f")
                g.measure(f.cost.of(LongArray(1))) { sink = f.body.call(call, listOf(i32(IO))) }
            },
        )
        assertTrue("確保" in violation(workOf(allocating))!!)
        assertTrue("触った項目" in violation(workOf(scanning))!!)
        assertNull(violation(workOf(paying)))
        assertNotNull(sink)
    }

    /** 確保が最適化で消えないように、結果を置く所 */
    @Volatile
    private var sink: CanonValue? = null

    private companion object {
        val THREADS = ManagementFactory.getThreadMXBean() as ThreadMXBean

        /** 呼び出し 1 回にいつも許す確保と、触る項目（仮の値。確定は #251） */
        const val BASE_BYTES = 32L * 1_024
        const val BASE_ITEMS = 256L

        /** 燃料 1 あたりに許す確保のバイト数と、触る項目（仮の値。確定は #251） */
        const val BYTES_PER_FUEL = 96L
        const val ITEMS_PER_FUEL = 2L

        const val REPEAT = 4
        const val IO = 64 * 1_024
        const val PAGES = 16
        const val REALLOC_AT = 512L * 1_024
        const val ALL_FLAGS = 35
        const val DIRECTORY_ENTRIES = 1_000
        const val MOUNTS = 30
        const val OTHER_DEVICES = 10
        const val ADDRESS = "00000000-0000-4000-8000-0000000000e1"

        /** 1 文字の名前が並ぶ、いちばん長いパス */
        val DEEP: String = "a/".repeat(VfsPath.MAX_PATH_BYTES / 2 - 1) + "a"
        val PAYLOAD: DeviceValue = DeviceValue.of(ByteArray(DeviceLimits.MAX_PAYLOAD_BYTES))

        /** ソケットを作れないので、まだハンドルのない resource（#164） */
        val SOCKET_RESOURCES = setOf("tcp-socket", "udp-socket", "incoming-datagram-stream", "outgoing-datagram-stream", "resolve-address-stream")
    }
}
