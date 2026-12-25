package pro.ikili.kibicomputers.core.wasi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.api.device.Device
import pro.ikili.kibicomputers.api.device.DeviceMethods
import pro.ikili.kibicomputers.core.kernel.Harness
import pro.ikili.kibicomputers.core.kernel.Machine
import pro.ikili.kibicomputers.core.kernel.TestDriver
import pro.ikili.kibicomputers.core.kernel.eventually
import pro.ikili.kibicomputers.core.kernel.fd.StdioSource
import pro.ikili.kibicomputers.core.kernel.fd.StdioSpec
import pro.ikili.kibicomputers.core.kernel.process.KernelLinkEnv
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.rt
import pro.ikili.kibicomputers.core.kernel.stateOf
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.kernel.withLockValue
import pro.ikili.kibicomputers.core.runtime.FakeModule
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonType
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonValue
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentCall
import pro.ikili.kibicomputers.core.wasi.p1.P1
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import pro.ikili.kibicomputers.core.wasi.p2.P2Testing
import pro.ikili.kibicomputers.core.wasi.p2.WasiP2Errors
import pro.ikili.kibicomputers.core.wasi.p2.WasiP2Host
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 開いた descriptor そのものへの操作を、同じ中身の 2 台のマシンで p1 の `fd_*` と p2 の `descriptor.*` から行い、結果を突き合わせる
 * （ADR 1183: 意味は 1 つ。#1220）。「開く対象 × 読み書きの権利 × 操作」のすべての組を機械で作る。
 * p1 の errno は [WasiP2Errors] で `error-code` の名前に写して比べる。
 */
class DescriptorOperationParityTest {
    private val limit = Duration.ofSeconds(60)

    private object TestDevice : Device {
        override val kind = "test:device"
        override val methods: DeviceMethods = DeviceMethods.builder().build()
    }

    /** 開く対象（根からの相対パス） */
    private val tty = "dev/tty"
    private val device = "dev/device/$ADDRESS"
    private val targets = listOf(tty, device, "dev/null", "dir", "rw/f.txt", "ro/f.txt")

    /** 読み書きの権利（読む・書く） */
    private val rights = listOf(false to false, true to false, false to true, true to true)

    /** 操作。どちらの層でも、この順に同じ descriptor へ行う */
    private enum class Op {
        SYNC, SYNC_DATA, ADVISE, SET_SIZE,
        SET_TIMES, SET_TIMES_NOW, SET_TIMES_NO_CHANGE, SET_TIMES_INVALID,
        READ, READ_EMPTY, READ_END, WRITE, WRITE_EMPTY, READ_DIRECTORY,
    }

    private data class Case(val path: String, val read: Boolean, val write: Boolean, val op: Op?)

    /** 1 つの層で、すべての組を行った結果（[Case.op] が `null` なら開いた結果） */
    private fun collect(open: (String, Boolean, Boolean) -> Pair<String, Long>, run: (Long, Op) -> String): Map<Case, String> {
        val out = LinkedHashMap<Case, String>()
        for (path in targets) {
            for ((read, write) in rights) {
                val (opened, handle) = open(path, read, write)
                out[Case(path, read, write, null)] = opened
                if (opened != OK) continue
                for (op in Op.entries) out[Case(path, read, write, op)] = run(handle, op)
            }
        }
        return out
    }

    private fun prepare(m: Machine) {
        m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
        for (dir in listOf("/dev", "/dir", "/rw", "/ro")) m.vfs.createDirectory(VfsPath.parse(dir))
        assertNull(m.mountDev())
        assertTrue(m.devices.attach(ADDRESS, TestDevice))
        // /dev/tty を開くには console の Tty が要る
        m.lock.withLockValue { m.ensureConsoleLocked() }
        // 同じ中身を、書けるマウントと読み取り専用のマウントで見せる
        val fs = TestMemoryFileSystem()
        m.vfs.mount(VfsPath.parse("/rw"), fs, readOnly = false, source = "test:rw")
        m.vfs.mount(VfsPath.parse("/ro"), fs, readOnly = true, source = "test:ro")
        val f = m.vfs.open(VfsPath.parse("/rw/f.txt"), OpenOptions(read = true, write = true, create = true))
        m.vfs.write(f, "abcdef".toByteArray(), 0, 6)
    }

    /** [program] のプロセスを 1 つ動かし、その中で [body] を行う */
    private fun <T : Any> inProcess(
        program: (Harness) -> Program,
        configure: (ProcessContext, WasmInstanceConfig.Builder) -> Unit,
        body: (ProcessContext) -> T,
    ): T = Harness().use { h ->
        val m = h.machine(fuelPerTick = 100_000_000)
        prepare(m)
        val result = AtomicReference<Result<T>>()
        val driver = TestDriver(ProcessKind.BLOCKING, onConfigure = configure) { ctx ->
            result.set(runCatching { body(ctx) })
            StepResult.Exit(0)
        }
        val stdio = StdioSpec(StdioSource.Closed, StdioSource.Closed, StdioSource.Closed)
        val pid = m.spawn(program(h), driver, SpawnOptions(stdio = stdio, fds = SpawnOptions.ROOT_PREOPEN))
        eventually(30_000, "終わらない") {
            h.scheduler.tick()
            m.stateOf(pid).isTerminal
        }
        assertEquals(ProcessState.EXITED, m.stateOf(pid), "${m.rt(pid).lastError}")
        m.stop()
        result.get().getOrThrow()
    }

    private fun p1(): Map<Case, String> {
        val names = listOf(
            "path_open", "fd_sync", "fd_datasync", "fd_advise", "fd_filestat_set_size", "fd_filestat_set_times",
            "fd_pread", "fd_pwrite", "fd_readdir",
        )
        val b = FakeModule.builder().fuelMetered().memory(1)
        for (name in names) {
            val type = WasiP1.typeOf(name)!!
            b.import(P1.MODULE, name, type)
            b.export(name, type) { c, args -> c.callImport(P1.MODULE, name, *args) }
        }
        val module = b.build()
        return inProcess({ it.program(module) }, { ctx, c -> WasiP1.register(ctx, c, module, true) }) { ctx ->
            val mem = ctx.instance.memory!!
            fun call(name: String, vararg args: Long): String = when (val e = ctx.instance.call(name, *args)[0].toInt()) {
                0 -> OK
                else -> WasiP2Errors.name(Errno.ofCode(e)!!)
            }

            /** iovec 1 つ（[len] バイト）の読み書き。成功なら数も付ける */
            fun io(name: String, fd: Long, len: Int, offset: Long): String {
                mem.writeI32(IOV, DATA)
                mem.writeI32(IOV + 4, len)
                val r = call(name, fd, IOV.toLong(), 1, offset, OUT.toLong())
                return if (r == OK) "$OK ${mem.readI32(OUT)}" else r
            }
            collect(
                open = { path, read, write ->
                    val bytes = path.toByteArray()
                    mem.write(DATA, bytes)
                    val bits = (if (read) P1.RIGHT_FD_READ else 0L) or (if (write) P1.RIGHT_FD_WRITE else 0L)
                    call("path_open", 3, 0, DATA.toLong(), bytes.size.toLong(), 0, bits, 0, 0, OUT.toLong()) to mem.readI32(OUT).toLong()
                },
                run = { fd, op ->
                    fun times(flags: Int) = call("fd_filestat_set_times", fd, 5_000_000_000, 6_000_000_000, flags.toLong())
                    when (op) {
                        Op.SYNC -> call("fd_sync", fd)
                        Op.SYNC_DATA -> call("fd_datasync", fd)
                        Op.ADVISE -> call("fd_advise", fd, 0, 1, 0)
                        Op.SET_SIZE -> call("fd_filestat_set_size", fd, 5)
                        Op.SET_TIMES -> times(P1.FSTFLAGS_ATIM or P1.FSTFLAGS_MTIM)
                        Op.SET_TIMES_NOW -> times(P1.FSTFLAGS_ATIM_NOW or P1.FSTFLAGS_MTIM_NOW)
                        Op.SET_TIMES_NO_CHANGE -> times(0)
                        Op.SET_TIMES_INVALID -> times(P1.FSTFLAGS_MTIM or P1.FSTFLAGS_MTIM_NOW)
                        Op.READ -> io("fd_pread", fd, 4, 1)
                        Op.READ_EMPTY -> io("fd_pread", fd, 0, 1)
                        Op.READ_END -> io("fd_pread", fd, 4, 100)
                        Op.WRITE -> io("fd_pwrite", fd, 4, 1)
                        Op.WRITE_EMPTY -> io("fd_pwrite", fd, 0, 1)
                        Op.READ_DIRECTORY -> call("fd_readdir", fd, DATA.toLong(), 256, 0, OUT.toLong())
                    }
                },
            )
        }
    }

    private fun p2(): Map<Case, String> {
        val empty = Program.component(P2Testing.loadWat("(component (core module \$m) (core instance (instantiate \$m)))"))
        val types = WasiP2Host.wit.getValue(TYPES)
        val newTimestamp = types.type<CanonType.Variant>("new-timestamp")
        val datetime = WasiP2Host.wit.getValue("wasi:clocks/wall-clock").type<CanonType.Record>("datetime")
        return inProcess({ empty }, { _, _ -> }) { ctx ->
            fun invoke(iface: String, fn: String, vararg args: CanonValue): CanonValue? = WasiP2Host.interfaces.getValue(iface).functions.getValue(fn)
                .body.call(ComponentCall(ctx.component, object : KernelLinkEnv(ctx) {}, iface, fn), args.toList())

            /** `result` を返す関数を呼び、[OK] か `error-code` の名前と、ok の値を返す */
            fun call(fn: String, vararg args: CanonValue): Pair<String, CanonValue?> {
                val r = invoke(TYPES, "[method]descriptor.$fn", *args) as CanonValue.Case
                return if (r.index == 0) OK to r.payload else types.type<CanonType.Enum>("error-code").caseName(r.payload!!) to null
            }

            fun at(seconds: Long, nanos: Int = 0) =
                newTimestamp.case("timestamp", datetime.value("seconds" to CanonValue.I64(seconds), "nanoseconds" to CanonValue.I32(nanos)))

            fun read(self: CanonValue, len: Long, offset: Long): String {
                val (r, v) = call("read", self, CanonValue.I64(len), CanonValue.I64(offset))
                return if (v == null) r else "$OK ${((v as CanonValue.Fields).fields[0] as CanonValue.Bytes).bytes.size}"
            }

            fun write(self: CanonValue, len: Int, offset: Long): String {
                val (r, v) = call("write", self, CanonValue.Bytes(ByteArray(len)), CanonValue.I64(offset))
                return if (v == null) r else "$OK ${(v as CanonValue.I64).value}"
            }
            val root = ((invoke("wasi:filesystem/preopens", "get-directories") as CanonValue.Items).items[0] as CanonValue.Fields).fields[0]
            collect(
                open = { path, read, write ->
                    val flags = listOfNotNull("read".takeIf { read }, "write".takeIf { write })
                    val (r, v) = call(
                        "open-at",
                        root,
                        types.type<CanonType.Flags>("path-flags").value(),
                        CanonValue.str(path),
                        types.type<CanonType.Flags>("open-flags").value(),
                        types.type<CanonType.Flags>("descriptor-flags").value(*flags.toTypedArray()),
                    )
                    r to ((v as CanonValue.Handle?)?.value ?: 0).toLong()
                },
                run = { rep, op ->
                    val self = CanonValue.Handle(rep.toInt())
                    val noChange = newTimestamp.case("no-change")
                    val now = newTimestamp.case("now")
                    when (op) {
                        Op.SYNC -> call("sync", self).first
                        Op.SYNC_DATA -> call("sync-data", self).first
                        Op.ADVISE -> call("advise", self, CanonValue.I64(0), CanonValue.I64(1), types.type<CanonType.Enum>("advice").case("normal")).first
                        Op.SET_SIZE -> call("set-size", self, CanonValue.I64(5)).first
                        Op.SET_TIMES -> call("set-times", self, at(5), at(6)).first
                        Op.SET_TIMES_NOW -> call("set-times", self, now, now).first
                        Op.SET_TIMES_NO_CHANGE -> call("set-times", self, noChange, noChange).first
                        Op.SET_TIMES_INVALID -> call("set-times", self, noChange, at(1, nanos = 1_000_000_000)).first
                        Op.READ -> read(self, 4, 1)
                        Op.READ_EMPTY -> read(self, 0, 1)
                        Op.READ_END -> read(self, 4, 100)
                        Op.WRITE -> write(self, 4, 1)
                        Op.WRITE_EMPTY -> write(self, 0, 1)
                        Op.READ_DIRECTORY -> call("read-directory", self).first
                    }
                },
            )
        }
    }

    /** ファイル以外の descriptor への操作の結果（両方の層が一緒にずれても落ちるように、文字列で固定する） */
    private fun nonFile(c: Case): String = when (c.op) {
        null -> OK
        Op.SYNC, Op.SYNC_DATA, Op.SET_SIZE, Op.SET_TIMES_INVALID -> "invalid"
        Op.SET_TIMES, Op.SET_TIMES_NOW, Op.SET_TIMES_NO_CHANGE -> "unsupported"
        Op.ADVISE, Op.READ_DIRECTORY -> "invalid-seek"
        Op.READ, Op.READ_EMPTY, Op.READ_END -> if (c.read) "invalid-seek" else "bad-descriptor"
        Op.WRITE, Op.WRITE_EMPTY -> if (c.write) "invalid-seek" else "bad-descriptor"
    }

    @Test
    fun `開いたdescriptorへの操作の結果は、対象と権利のどの組でもp1とp2で同じ（#1220）`() = timeout(limit) {
        val p1 = p1()
        val p2 = p2()
        assertEquals(p1.entries.joinToString("\n"), p2.entries.joinToString("\n"))

        for (path in listOf(tty, device)) {
            val cases = p2.filterKeys { it.path == path }
            assertEquals(rights.size * (Op.entries.size + 1), cases.size, "$path の組がすべて動いていない")
            for ((c, actual) in cases) assertEquals(nonFile(c), actual, "$c")
        }

        // ファイルの側も代表を固定する（組が動いたことの確かめを兼ねる）
        fun result(path: String, op: Op, read: Boolean = true, write: Boolean = false) = p2[Case(path, read, write, op)]
        assertEquals("$OK 4", result("rw/f.txt", Op.READ))
        assertEquals("$OK 0", result("rw/f.txt", Op.READ_END))
        assertEquals("$OK 4", result("rw/f.txt", Op.WRITE, write = true))
        assertEquals("bad-descriptor", result("rw/f.txt", Op.WRITE_EMPTY))
        assertEquals("not-directory", result("rw/f.txt", Op.READ_DIRECTORY))
        assertEquals("$OK 4", result("dev/null", Op.WRITE, write = true))
        assertEquals(OK, result("dev/null", Op.SYNC))
        assertEquals("read-only", result("ro/f.txt", Op.SET_TIMES))
        assertEquals(OK, result("ro/f.txt", Op.SET_TIMES_NO_CHANGE))
        assertEquals(OK, result("dir", Op.ADVISE))
        assertEquals("is-directory", result("dir", Op.READ))
        assertEquals("bad-descriptor", result("dir", Op.READ, read = false))
        assertEquals("bad-descriptor", result("dir", Op.SET_SIZE))
    }

    private companion object {
        const val OK = "ok"
        const val TYPES = "wasi:filesystem/types"
        const val ADDRESS = "00000000-0000-4000-8000-000000001220"

        // p1 のゲストのメモリの置き場
        const val OUT = 16
        const val IOV = 32
        const val DATA = 1024
    }
}
