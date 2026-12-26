package pro.ikili.kibicomputers.core.wasi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.api.device.Device
import pro.ikili.kibicomputers.api.device.DeviceMethods
import pro.ikili.kibicomputers.core.kernel.Harness
import pro.ikili.kibicomputers.core.kernel.Machine
import pro.ikili.kibicomputers.core.kernel.MachineClock
import pro.ikili.kibicomputers.core.kernel.MachineEnvironment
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
import pro.ikili.kibicomputers.core.kernel.vfs.FileType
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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 開いた descriptor そのものへの操作を、同じ中身の 2 台のマシンで p1 の `fd_*` と p2 の `descriptor.*` から行い、結果を突き合わせる
 * （ADR 1183: 意味は 1 つ。#1220）。「開く対象 × 読み書きの権利 × 操作」のすべての組を機械で作る。
 * p1 の errno は [WasiP2Errors] で `error-code` の名前に写して比べる。`*-via-stream` は、stream を作る結果を p1 の `fd_read`・`fd_write` の
 * 結果と比べる。
 *
 * パスの操作（p1 の `path_*` と p2 の `*-at`）は、「基点 × パス × 操作」のすべての組で同じように突き合わせる（#1388）。`metadata-hash-at` に
 * 当たる p1 の操作はないので、成否を `path_filestat_get` と比べる。不正な UTF-8 のパスは、p2 では lift でトラップになる仕様の差
 * （差の表の `d-lift-trap`）なので入れない。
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
        READ_STREAM, WRITE_STREAM, APPEND_STREAM,

        // offset・size の u64 の端（#1388）。MAX は 2^63 - 1、OVER は 2^63、U64_MAX は 2^64 - 1。SET_SIZE の MAX は、
        // TestMemoryFileSystem がその大きさの配列を作ろうとするので入れない
        READ_MAX, READ_OVER, READ_U64_MAX, WRITE_MAX, WRITE_OVER, WRITE_U64_MAX, SET_SIZE_OVER, SET_SIZE_U64_MAX,
        ADVISE_MAX, ADVISE_OFFSET_OVER, ADVISE_OFFSET_U64_MAX, ADVISE_LENGTH_OVER, ADVISE_LENGTH_U64_MAX,

        // 時刻（u64 のナノ秒）の 2^63 以上（#1388）。offset・size と違い、どちらの層も断らずにそのまま持つ
        SET_TIMES_OVER, SET_TIMES_U64_MAX,
    }

    private data class Case(val path: String, val read: Boolean, val write: Boolean, val op: Op?)

    /** 開いた結果。開けない組では操作が 1 つも動かないので、どの組が開けるかをここに固定する */
    private fun openResult(path: String, read: Boolean, write: Boolean): String = when {
        path == "dir" && write -> "is-directory"
        path == "ro/f.txt" && write -> "read-only"
        else -> OK
    }

    /**
     * 突き合わせの誤り（空なら合格）。すべての組が [openResult] のとおりに開き、開けた組は全部の操作が動き（下限。両方の層で同じように
     * 開けなくなっても落ちる）、両方の層の結果が同じことを確かめる
     */
    private fun problems(p1: Map<Case, String>, p2: Map<Case, String>): List<String> {
        val out = mutableListOf<String>()
        for (path in targets) {
            for ((read, write) in rights) {
                val opened = openResult(path, read, write)
                val ops: List<Op?> = if (opened == OK) Op.entries else emptyList()
                for (op in listOf<Op?>(null) + ops) {
                    val c = Case(path, read, write, op)
                    val p = difference(c, p1, p2)
                    if (p != null) {
                        out += p
                    } else if (op == null && p1[c] != opened) {
                        out += "開いた結果が違う: $c ${p1[c]}"
                    }
                }
            }
        }
        return out
    }

    /** 組 [c] の 2 つの層の結果の食い違い（どちらかで動いていないのも含む）。同じなら `null` */
    private fun <C> difference(c: C, p1: Map<C, String>, p2: Map<C, String>): String? {
        val a = p1[c]
        val b = p2[c]
        return when {
            a == null || b == null -> "動いていない: $c p1=$a p2=$b"
            a != b -> "層で違う: $c p1=$a p2=$b"
            else -> null
        }
    }

    /** 1 つの層で、すべての組を行った結果（[Case.op] が `null` なら開いた結果） */
    private fun collect(open: (String, Boolean, Boolean) -> Pair<String, Long>, run: (Long, String, Op) -> String): Map<Case, String> {
        val out = LinkedHashMap<Case, String>()
        for (path in targets) {
            for ((read, write) in rights) {
                val (opened, handle) = open(path, read, write)
                out[Case(path, read, write, null)] = opened
                if (opened != OK) continue
                for (op in Op.entries) out[Case(path, read, write, op)] = run(handle, path, op)
            }
        }
        return out
    }

    // ---- パスの操作（#1388） ----

    /** パスの基点（根からの相対パス。読む権利で開く） */
    private val directoryBase = "w"
    private val fileBase = "base.txt"
    private val bases = listOf(directoryBase, fileBase, tty)

    /** 基点から辿るパス。長いものは名前で呼ぶ（[Case] を読めるように、値は [pathOf] で引く） */
    private val paths = listOf(
        "f", "d", "none", "", "/f", "../base.txt", "f/", "d/", "none/", "f/x", ".", "d/..", "a\u0000b",
        LONG_NAME, PATH_MAX, PATH_OVER, PATH_OVER_MULTIBYTE,
    )

    private fun pathOf(name: String): String = when (name) {
        LONG_NAME -> "n".repeat(256)
        PATH_MAX -> "./".repeat(2048)
        PATH_OVER -> "./".repeat(2048) + "."
        // 文字数は上限より小さいが、UTF-8 のバイト数（4098）は超える
        PATH_OVER_MULTIBYTE -> "あ".repeat(1366)
        else -> name
    }

    /** パスの操作。パスが 2 つの操作は、確かめるパスと基点を置く側ごとに分ける（置かない側の基点は [directoryBase]） */
    private enum class PathOp {
        SYMLINK, SYMLINK_OLD, LINK_OLD, LINK_NEW,
        SET_TIMES, SET_TIMES_INVALID, SET_TIMES_NO_CHANGE,
        STAT, METADATA_HASH, READLINK, CREATE_DIRECTORY, REMOVE_DIRECTORY, UNLINK,
        RENAME_OLD, RENAME_NEW,

        /** 旧パスが絶対パス（辿れない）で、確かめるパスを新側に置く。両方のパスの長さを、辿る前に見る */
        RENAME_NEW_BAD_OLD,

        /** 確かめる基点を旧側に、確かめるパスを新側に置く。両方のパスの長さを、旧側の基点より先に見る */
        LINK_NEW_OLD_BASE, RENAME_NEW_OLD_BASE,
        OPEN, OPEN_CREATE,
    }

    private data class PathCase(val base: String, val path: String, val op: PathOp)

    private val pathCases = bases.flatMap { b -> paths.flatMap { p -> PathOp.entries.map { PathCase(b, p, it) } } }

    private fun pathProblems(p1: Map<PathCase, String>, p2: Map<PathCase, String>): List<String> = pathCases.mapNotNull { difference(it, p1, p2) }

    /** 1 つの層で、すべてのパスの組を行った結果。中身を変える操作が後の組に響かないように、組ごとに [directoryBase] の中身を戻す */
    private fun collectPaths(ctx: ProcessContext, open: (String) -> Long, run: (Long, Long, String, PathOp) -> String): Map<PathCase, String> {
        val handles = bases.associateWith(open)
        return pathCases.associateWith { c ->
            resetDirectoryBase(ctx)
            run(handles.getValue(c.base), handles.getValue(directoryBase), pathOf(c.path), c.op)
        }
    }

    /** [directoryBase] の中身を、ファイル `f` と空のディレクトリ `d` だけにする */
    private fun resetDirectoryBase(ctx: ProcessContext) {
        val base = VfsPath.parse("/$directoryBase")
        val dir = ctx.vfs.open(base, OpenOptions(read = true, directory = true))
        val entries = ctx.vfs.readDirectory(dir)
        ctx.vfs.close(dir)
        for (e in entries) if (e.type == FileType.DIRECTORY) ctx.vfs.removeDirectory(base.child(e.name)) else ctx.vfs.removeFile(base.child(e.name))
        ctx.vfs.createDirectory(base.child("d"))
        ctx.vfs.close(ctx.vfs.open(base.child("f"), OpenOptions(read = true, write = true, create = true)))
    }

    private fun prepare(m: Machine) {
        m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
        for (dir in listOf("/dev", "/dir", "/rw", "/ro", "/$directoryBase")) m.vfs.createDirectory(VfsPath.parse(dir))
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
        m.vfs.close(m.vfs.open(VfsPath.parse("/$fileBase"), OpenOptions(read = true, write = true, create = true)))
    }

    /** [program] のプロセスを 1 つ動かし、その中で [body] を行う */
    private fun <T : Any> inProcess(
        program: (Harness) -> Program,
        configure: (ProcessContext, WasmInstanceConfig.Builder) -> Unit,
        environment: MachineEnvironment = MachineEnvironment.DEFAULT,
        body: (ProcessContext) -> T,
    ): T = Harness().use { h ->
        val m = h.machine(fuelPerTick = 100_000_000, environment = environment)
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

    /** p1 のゲストの側（[ctx] のプロセスから import を呼ぶ） */
    private class P1Guest(private val ctx: ProcessContext) {
        private val mem = ctx.instance.memory!!

        fun call(name: String, vararg args: Long): String = when (val e = ctx.instance.call(name, *args)[0].toInt()) {
            0 -> OK
            else -> WasiP2Errors.name(Errno.ofCode(e)!!)
        }

        /** [text] を [at] に置いた `(ptr, len)` */
        fun path(text: String, at: Int = DATA): LongArray {
            val bytes = text.toByteArray()
            mem.write(at, bytes)
            return longArrayOf(at.toLong(), bytes.size.toLong())
        }

        /** 根の preopen（fd 3）か [base] から [text] を開いた結果（成功なら fd は [opened]） */
        fun open(text: String, read: Boolean = true, write: Boolean = false, base: Long = 3, oflags: Int = 0): String {
            val bits = (if (read) P1.RIGHT_FD_READ else 0L) or (if (write) P1.RIGHT_FD_WRITE else 0L)
            return call("path_open", base, 0, *path(text), oflags.toLong(), bits, 0, 0, OUT.toLong())
        }

        val opened: Long get() = mem.readI32(OUT).toLong()

        /** iovec 1 つ（[len] バイト）の読み書き。成功なら数も付ける */
        fun io(name: String, fd: Long, len: Int, offset: Long): String {
            mem.writeI32(IOV, DATA)
            mem.writeI32(IOV + 4, len)
            val r = call(name, fd, IOV.toLong(), 1, offset, OUT.toLong())
            return if (r == OK) "$OK ${mem.readI32(OUT)}" else r
        }

        /** stream を作るのに当たる `fd_read`・`fd_write`（[len] バイト）の結果 */
        fun stream(name: String, fd: Long, len: Int): String {
            mem.writeI32(IOV, DATA)
            mem.writeI32(IOV + 4, len)
            return call(name, fd, IOV.toLong(), 1, OUT.toLong())
        }
    }

    private fun <T : Any> inP1(body: P1Guest.(ProcessContext) -> T): T {
        val names = listOf(
            "path_open", "fd_sync", "fd_datasync", "fd_advise", "fd_filestat_set_size", "fd_filestat_set_times",
            "fd_pread", "fd_pwrite", "fd_readdir", "fd_read", "fd_write",
            "path_symlink", "path_link", "path_filestat_set_times", "path_filestat_get", "path_readlink", "path_create_directory",
            "path_remove_directory", "path_unlink_file", "path_rename",
        )
        val b = FakeModule.builder().fuelMetered().memory(1)
        for (name in names) {
            val type = WasiP1.typeOf(name)!!
            b.import(P1.MODULE, name, type)
            b.export(name, type) { c, args -> c.callImport(P1.MODULE, name, *args) }
        }
        val module = b.build()
        return inProcess({ it.program(module) }, { ctx, c -> WasiP1.register(ctx, c, module, true) }) { ctx -> P1Guest(ctx).body(ctx) }
    }

    private fun p1(): Map<Case, String> = inP1 {
        collect(
            open = { path, read, write -> open(path, read, write) to opened },
            run = { fd, path, op ->
                fun times(flags: Int) = call("fd_filestat_set_times", fd, 5_000_000_000, 6_000_000_000, flags.toLong())
                fun advise(offset: Long, length: Long) = call("fd_advise", fd, offset, length, 0)
                fun setSize(size: Long) = call("fd_filestat_set_size", fd, size)
                fun timesAt(nanos: Long) = call("fd_filestat_set_times", fd, nanos, nanos, (P1.FSTFLAGS_ATIM or P1.FSTFLAGS_MTIM).toLong())
                // `/dev/tty` は読むと待ち、デバイスは読み書きが `NOSYS` なので、その 2 つは長さ 0（権利の検査だけ）で呼ぶ
                val streamLength = if (path == tty || path == device) 0 else 4
                when (op) {
                    Op.SYNC -> call("fd_sync", fd)
                    Op.SYNC_DATA -> call("fd_datasync", fd)
                    Op.ADVISE -> advise(0, 1)
                    Op.SET_SIZE -> setSize(5)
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
                    Op.READ_STREAM -> stream("fd_read", fd, streamLength)
                    Op.WRITE_STREAM, Op.APPEND_STREAM -> stream("fd_write", fd, streamLength)
                    Op.READ_MAX -> io("fd_pread", fd, 4, MAX)
                    Op.READ_OVER -> io("fd_pread", fd, 4, OVER)
                    Op.READ_U64_MAX -> io("fd_pread", fd, 4, U64_MAX)
                    Op.WRITE_MAX -> io("fd_pwrite", fd, 4, MAX)
                    Op.WRITE_OVER -> io("fd_pwrite", fd, 4, OVER)
                    Op.WRITE_U64_MAX -> io("fd_pwrite", fd, 4, U64_MAX)
                    Op.SET_SIZE_OVER -> setSize(OVER)
                    Op.SET_SIZE_U64_MAX -> setSize(U64_MAX)
                    Op.ADVISE_MAX -> advise(MAX, MAX)
                    Op.ADVISE_OFFSET_OVER -> advise(OVER, 1)
                    Op.ADVISE_OFFSET_U64_MAX -> advise(U64_MAX, 1)
                    Op.ADVISE_LENGTH_OVER -> advise(0, OVER)
                    Op.ADVISE_LENGTH_U64_MAX -> advise(0, U64_MAX)
                    Op.SET_TIMES_OVER -> timesAt(OVER)
                    Op.SET_TIMES_U64_MAX -> timesAt(U64_MAX)
                }
            },
        )
    }

    private fun p1Paths(): Map<PathCase, String> = inP1 { ctx ->
        collectPaths(
            ctx,
            open = { path ->
                assertEquals(OK, open(path), path)
                opened
            },
            run = { base, dir, text, op ->
                val path = path(text)
                fun other(text: String) = path(text, at = DATA2)
                fun times(flags: Int) = call("path_filestat_set_times", base, 0, *path, 5_000_000_000, 6_000_000_000, flags.toLong())
                when (op) {
                    PathOp.SYMLINK -> call("path_symlink", *other("f"), base, *path)
                    PathOp.SYMLINK_OLD -> call("path_symlink", *path, base, *other("new"))
                    PathOp.LINK_OLD -> call("path_link", base, 0, *path, dir, *other("new"))
                    PathOp.LINK_NEW -> call("path_link", dir, 0, *other("f"), base, *path)
                    PathOp.SET_TIMES -> times(P1.FSTFLAGS_ATIM or P1.FSTFLAGS_MTIM)
                    PathOp.SET_TIMES_INVALID -> times(P1.FSTFLAGS_MTIM or P1.FSTFLAGS_MTIM_NOW)
                    PathOp.SET_TIMES_NO_CHANGE -> times(0)
                    PathOp.STAT, PathOp.METADATA_HASH -> call("path_filestat_get", base, 0, *path, OUT.toLong())
                    PathOp.READLINK -> call("path_readlink", base, *path, DATA2.toLong(), 16, OUT.toLong())
                    PathOp.CREATE_DIRECTORY -> call("path_create_directory", base, *path)
                    PathOp.REMOVE_DIRECTORY -> call("path_remove_directory", base, *path)
                    PathOp.UNLINK -> call("path_unlink_file", base, *path)
                    PathOp.RENAME_OLD -> call("path_rename", base, *path, dir, *other("new"))
                    PathOp.RENAME_NEW -> call("path_rename", dir, *other("f"), base, *path)
                    PathOp.RENAME_NEW_BAD_OLD -> call("path_rename", dir, *other("/f"), base, *path)
                    PathOp.LINK_NEW_OLD_BASE -> call("path_link", base, 0, *other("f"), dir, *path)
                    PathOp.RENAME_NEW_OLD_BASE -> call("path_rename", base, *other("f"), dir, *path)
                    PathOp.OPEN -> open(text, base = base)
                    PathOp.OPEN_CREATE -> open(text, write = true, base = base, oflags = P1.OFLAGS_CREAT)
                }
            },
        )
    }

    /** p2 のゲストの側（[ctx] のプロセスから `wasi:*` の関数を呼ぶ） */
    private class P2Guest(private val ctx: ProcessContext) {
        private val types = WasiP2Host.wit.getValue(TYPES)
        private val newTimestamp = types.type<CanonType.Variant>("new-timestamp")
        private val datetime = WasiP2Host.wit.getValue("wasi:clocks/wall-clock").type<CanonType.Record>("datetime")

        val noChange = newTimestamp.case("no-change")
        val now = newTimestamp.case("now")
        val invalidTime = at(1, nanos = 1_000_000_000)

        /** `path-flags` の空の値 */
        val noPathFlags = types.type<CanonType.Flags>("path-flags").value()
        val root = ((invoke("wasi:filesystem/preopens", "get-directories") as CanonValue.Items).items[0] as CanonValue.Fields).fields[0]

        fun invoke(iface: String, fn: String, vararg args: CanonValue): CanonValue? = WasiP2Host.interfaces.getValue(iface).functions.getValue(fn)
            .body.call(ComponentCall(ctx.component, object : KernelLinkEnv(ctx) {}, iface, fn), args.toList())

        /** `result` を返す関数を呼び、[OK] か `error-code` の名前と、ok の値を返す */
        fun callForValue(fn: String, vararg args: CanonValue): Pair<String, CanonValue?> {
            val r = invoke(TYPES, "[method]descriptor.$fn", *args) as CanonValue.Case
            return if (r.index == 0) OK to r.payload else types.type<CanonType.Enum>("error-code").caseName(r.payload!!) to null
        }

        fun call(fn: String, vararg args: CanonValue): String = callForValue(fn, *args).first

        fun at(seconds: Long, nanos: Int = 0) =
            newTimestamp.case("timestamp", datetime.value("seconds" to CanonValue.I64(seconds), "nanoseconds" to CanonValue.I32(nanos)))

        /** u64 のナノ秒 [nanos]（p1 の `atim`・`mtim` と同じ値）の時刻 */
        fun atNanos(nanos: Long) = at(java.lang.Long.divideUnsigned(nanos, 1_000_000_000), java.lang.Long.remainderUnsigned(nanos, 1_000_000_000).toInt())

        /** `stat` が返す、読んだ時刻と変えた時刻の (seconds, nanoseconds) */
        fun statTimes(self: CanonValue): List<Pair<Long, Int>> {
            val (r, v) = callForValue("stat", self)
            assertEquals(OK, r)
            val stat = types.type<CanonType.Record>("descriptor-stat")
            return listOf("data-access-timestamp", "data-modification-timestamp").map { name ->
                val time = (stat.field(v!!, name) as CanonValue.Case).payload!!
                (datetime.field(time, "seconds") as CanonValue.I64).value to (datetime.field(time, "nanoseconds") as CanonValue.I32).value
            }
        }

        /** [base] から [path] を開いた結果と、成功ならその rep */
        fun open(path: String, read: Boolean = true, write: Boolean = false, base: CanonValue = root, create: Boolean = false): Pair<String, Long> {
            val flags = listOfNotNull("read".takeIf { read }, "write".takeIf { write })
            val (r, v) = callForValue(
                "open-at",
                base,
                noPathFlags,
                CanonValue.str(path),
                types.type<CanonType.Flags>("open-flags").value(*listOfNotNull("create".takeIf { create }).toTypedArray()),
                types.type<CanonType.Flags>("descriptor-flags").value(*flags.toTypedArray()),
            )
            return r to ((v as CanonValue.Handle?)?.value ?: 0).toLong()
        }

        fun read(self: CanonValue, len: Long, offset: Long): String {
            val (r, v) = callForValue("read", self, CanonValue.I64(len), CanonValue.I64(offset))
            return if (v == null) r else "$OK ${((v as CanonValue.Fields).fields[0] as CanonValue.Bytes).bytes.size}"
        }

        fun write(self: CanonValue, len: Int, offset: Long): String {
            val (r, v) = callForValue("write", self, CanonValue.Bytes(ByteArray(len)), CanonValue.I64(offset))
            return if (v == null) r else "$OK ${(v as CanonValue.I64).value}"
        }

        fun setSize(self: CanonValue, size: Long) = call("set-size", self, CanonValue.I64(size))

        fun advise(self: CanonValue, offset: Long, length: Long) =
            call("advise", self, CanonValue.I64(offset), CanonValue.I64(length), types.type<CanonType.Enum>("advice").case("normal"))
    }

    private fun <T : Any> inP2(environment: MachineEnvironment = MachineEnvironment.DEFAULT, body: P2Guest.(ProcessContext) -> T): T {
        val empty = Program.component(P2Testing.loadWat("(component (core module \$m) (core instance (instantiate \$m)))"))
        return inProcess({ empty }, { _, _ -> }, environment) { ctx -> P2Guest(ctx).body(ctx) }
    }

    private fun p2(): Map<Case, String> = inP2 {
        collect(
            open = { path, read, write -> open(path, read, write) },
            run = { rep, _, op ->
                val self = CanonValue.Handle(rep.toInt())
                when (op) {
                    Op.SYNC -> call("sync", self)
                    Op.SYNC_DATA -> call("sync-data", self)
                    Op.ADVISE -> advise(self, 0, 1)
                    Op.SET_SIZE -> setSize(self, 5)
                    Op.SET_TIMES -> call("set-times", self, at(5), at(6))
                    Op.SET_TIMES_NOW -> call("set-times", self, now, now)
                    Op.SET_TIMES_NO_CHANGE -> call("set-times", self, noChange, noChange)
                    Op.SET_TIMES_INVALID -> call("set-times", self, noChange, invalidTime)
                    Op.READ -> read(self, 4, 1)
                    Op.READ_EMPTY -> read(self, 0, 1)
                    Op.READ_END -> read(self, 4, 100)
                    Op.WRITE -> write(self, 4, 1)
                    Op.WRITE_EMPTY -> write(self, 0, 1)
                    Op.READ_DIRECTORY -> call("read-directory", self)
                    Op.READ_STREAM -> call("read-via-stream", self, CanonValue.I64(0))
                    Op.WRITE_STREAM -> call("write-via-stream", self, CanonValue.I64(0))
                    Op.APPEND_STREAM -> call("append-via-stream", self)
                    Op.READ_MAX -> read(self, 4, MAX)
                    Op.READ_OVER -> read(self, 4, OVER)
                    Op.READ_U64_MAX -> read(self, 4, U64_MAX)
                    Op.WRITE_MAX -> write(self, 4, MAX)
                    Op.WRITE_OVER -> write(self, 4, OVER)
                    Op.WRITE_U64_MAX -> write(self, 4, U64_MAX)
                    Op.SET_SIZE_OVER -> setSize(self, OVER)
                    Op.SET_SIZE_U64_MAX -> setSize(self, U64_MAX)
                    Op.ADVISE_MAX -> advise(self, MAX, MAX)
                    Op.ADVISE_OFFSET_OVER -> advise(self, OVER, 1)
                    Op.ADVISE_OFFSET_U64_MAX -> advise(self, U64_MAX, 1)
                    Op.ADVISE_LENGTH_OVER -> advise(self, 0, OVER)
                    Op.ADVISE_LENGTH_U64_MAX -> advise(self, 0, U64_MAX)
                    Op.SET_TIMES_OVER -> call("set-times", self, atNanos(OVER), atNanos(OVER))
                    Op.SET_TIMES_U64_MAX -> call("set-times", self, atNanos(U64_MAX), atNanos(U64_MAX))
                }
            },
        )
    }

    private fun p2Paths(): Map<PathCase, String> = inP2 { ctx ->
        collectPaths(
            ctx,
            open = { path -> open(path).also { assertEquals(OK, it.first, path) }.second },
            run = { baseRep, dirRep, text, op ->
                val base = CanonValue.Handle(baseRep.toInt())
                val dir = CanonValue.Handle(dirRep.toInt())
                fun str(text: String) = CanonValue.str(text)
                val path = str(text)
                when (op) {
                    PathOp.SYMLINK -> call("symlink-at", base, str("f"), path)
                    PathOp.SYMLINK_OLD -> call("symlink-at", base, path, str("new"))
                    PathOp.LINK_OLD -> call("link-at", base, noPathFlags, path, dir, str("new"))
                    PathOp.LINK_NEW -> call("link-at", dir, noPathFlags, str("f"), base, path)
                    PathOp.SET_TIMES -> call("set-times-at", base, noPathFlags, path, at(5), at(6))
                    PathOp.SET_TIMES_INVALID -> call("set-times-at", base, noPathFlags, path, noChange, invalidTime)
                    PathOp.SET_TIMES_NO_CHANGE -> call("set-times-at", base, noPathFlags, path, noChange, noChange)
                    PathOp.STAT -> call("stat-at", base, noPathFlags, path)
                    PathOp.METADATA_HASH -> call("metadata-hash-at", base, noPathFlags, path)
                    PathOp.READLINK -> call("readlink-at", base, path)
                    PathOp.CREATE_DIRECTORY -> call("create-directory-at", base, path)
                    PathOp.REMOVE_DIRECTORY -> call("remove-directory-at", base, path)
                    PathOp.UNLINK -> call("unlink-file-at", base, path)
                    PathOp.RENAME_OLD -> call("rename-at", base, path, dir, str("new"))
                    PathOp.RENAME_NEW -> call("rename-at", dir, str("f"), base, path)
                    PathOp.RENAME_NEW_BAD_OLD -> call("rename-at", dir, str("/f"), base, path)
                    PathOp.LINK_NEW_OLD_BASE -> call("link-at", base, noPathFlags, str("f"), dir, path)
                    PathOp.RENAME_NEW_OLD_BASE -> call("rename-at", base, str("f"), dir, path)
                    PathOp.OPEN -> open(text, base = base).first
                    PathOp.OPEN_CREATE -> open(text, write = true, base = base, create = true).first
                }
            },
        )
    }

    /** ファイル以外の descriptor への操作の結果（両方の層が一緒にずれても落ちるように、文字列で固定する） */
    private fun nonFile(c: Case): String = when (c.op) {
        null -> OK
        Op.SYNC, Op.SYNC_DATA, Op.SET_SIZE, Op.SET_TIMES_INVALID -> "invalid"
        Op.SET_TIMES, Op.SET_TIMES_NOW, Op.SET_TIMES_NO_CHANGE, Op.SET_TIMES_OVER, Op.SET_TIMES_U64_MAX -> "unsupported"
        Op.ADVISE, Op.READ_DIRECTORY -> "invalid-seek"
        Op.READ, Op.READ_EMPTY, Op.READ_END -> if (c.read) "invalid-seek" else "bad-descriptor"
        Op.WRITE, Op.WRITE_EMPTY -> if (c.write) "invalid-seek" else "bad-descriptor"
        // stream は位置を持たないものにも作れる
        Op.READ_STREAM -> if (c.read) OK else "bad-descriptor"
        Op.WRITE_STREAM, Op.APPEND_STREAM -> if (c.write) OK else "bad-descriptor"
        Op.READ_MAX -> if (c.read) "invalid-seek" else "bad-descriptor"
        Op.WRITE_MAX -> if (c.write) "invalid-seek" else "bad-descriptor"
        Op.ADVISE_MAX -> "invalid-seek"
        // 2^63 以上の offset・size は、権利・種類より先に断る（#1388）
        Op.READ_OVER, Op.READ_U64_MAX, Op.WRITE_OVER, Op.WRITE_U64_MAX, Op.SET_SIZE_OVER, Op.SET_SIZE_U64_MAX,
        Op.ADVISE_OFFSET_OVER, Op.ADVISE_OFFSET_U64_MAX, Op.ADVISE_LENGTH_OVER, Op.ADVISE_LENGTH_U64_MAX,
        -> "invalid"
    }

    @Test
    fun `開いたdescriptorへの操作の結果は、対象と権利のどの組でもp1とp2で同じ（#1220）`() = timeout(limit) {
        val p1 = p1()
        val p2 = p2()
        assertEquals("", problems(p1, p2).joinToString("\n"))

        // 検査器の壊れの確かめ（原則 13）: 片方の層だけがずれた形（#1220 の前の p2 は、権利のないファイルの長さ 0 の read が成功した）と、
        // 両方の層で同じように組が開けなくなった形を、どちらも落とす
        val noRights = Case("rw/f.txt", read = false, write = false, op = null)
        assertEquals(1, problems(p1, p2 + (noRights.copy(op = Op.READ_EMPTY) to "$OK 0")).size)
        fun unopened(m: Map<Case, String>) = m.filterKeys { it.copy(op = null) != noRights } + (noRights to "no-entry")
        assertEquals(Op.entries.size + 1, problems(unopened(p1), unopened(p2)).size)

        for (path in listOf(tty, device)) {
            for ((c, actual) in p2.filterKeys { it.path == path }) assertEquals(nonFile(c), actual, "$c")
        }

        // ファイルの側も代表を固定する（両方の層が一緒にずれても落ちるように）
        fun result(path: String, op: Op, read: Boolean = true, write: Boolean = false) = p2[Case(path, read, write, op)]
        assertEquals("$OK 4", result("rw/f.txt", Op.READ))
        assertEquals("$OK 0", result("rw/f.txt", Op.READ_END))
        assertEquals("$OK 4", result("rw/f.txt", Op.WRITE, write = true))
        assertEquals("bad-descriptor", result("rw/f.txt", Op.WRITE_EMPTY))
        assertEquals("bad-descriptor", result("rw/f.txt", Op.READ_EMPTY, read = false))
        assertEquals(OK, result("rw/f.txt", Op.READ_STREAM))
        assertEquals("bad-descriptor", result("rw/f.txt", Op.WRITE_STREAM))
        assertEquals("not-directory", result("rw/f.txt", Op.READ_DIRECTORY))
        assertEquals("$OK 4", result("dev/null", Op.WRITE, write = true))
        assertEquals(OK, result("dev/null", Op.SYNC))
        assertEquals("read-only", result("ro/f.txt", Op.SET_TIMES))
        assertEquals(OK, result("ro/f.txt", Op.SET_TIMES_NO_CHANGE))
        assertEquals(OK, result("dir", Op.ADVISE))
        assertEquals("is-directory", result("dir", Op.READ))
        assertEquals("bad-descriptor", result("dir", Op.READ, read = false))
        assertEquals("bad-descriptor", result("dir", Op.SET_SIZE))
        assertEquals("is-directory", result("dir", Op.READ_STREAM))
        assertEquals("bad-descriptor", result("dir", Op.READ_STREAM, read = false))
        assertEquals("bad-descriptor", result("dir", Op.WRITE_STREAM))
        assertEquals("bad-descriptor", result("dir", Op.APPEND_STREAM))
        assertEquals("$OK 0", result("rw/f.txt", Op.READ_MAX))
        assertEquals("file-too-large", result("rw/f.txt", Op.WRITE_MAX, write = true))
        assertEquals(OK, result("rw/f.txt", Op.ADVISE_MAX))
        assertEquals("invalid", result("rw/f.txt", Op.READ_OVER, read = false))
        assertEquals("invalid", result("rw/f.txt", Op.WRITE_U64_MAX))
        assertEquals("invalid", result("dir", Op.SET_SIZE_OVER))
        assertEquals("invalid", result("dir", Op.ADVISE_LENGTH_U64_MAX))
        assertEquals(OK, result("rw/f.txt", Op.SET_TIMES_OVER))
        assertEquals(OK, result("rw/f.txt", Op.SET_TIMES_U64_MAX))
        assertEquals("read-only", result("ro/f.txt", Op.SET_TIMES_U64_MAX))
    }

    @Test
    fun `パスの操作の結果は、基点とパスのどの組でもp1とp2で同じ（#1388）`() = timeout(limit) {
        val p1 = p1Paths()
        val p2 = p2Paths()
        assertEquals("", pathProblems(p1, p2).joinToString("\n"))

        // 検査器の壊れの確かめ（原則 13）: 片方の層だけがずれた形（#1388 の前の p2 は、辿れないパスの symlink-at が not-permitted だった）と、
        // 両方の層で同じ組が動かなくなった形を、どちらも落とす
        val absolute = PathCase(directoryBase, "/f", PathOp.SYMLINK)
        assertEquals(1, pathProblems(p1, p2 + (absolute to "not-permitted")).size)
        assertEquals(1, pathProblems(p1 - absolute, p2 - absolute).size)

        // 代表を固定する（両方の層が一緒にずれても落ちるように）
        fun check(expected: String, op: PathOp, path: String, base: String = directoryBase) = assertEquals(expected, p2[PathCase(base, path, op)], "$op $path")
        // リンクはパスを辿らない。見るのは、両方のパスの長さ → 基点
        for (op in listOf(PathOp.SYMLINK, PathOp.SYMLINK_OLD, PathOp.LINK_OLD, PathOp.LINK_NEW, PathOp.LINK_NEW_OLD_BASE)) {
            for (path in listOf("f", "/f", "../base.txt", "", "none", LONG_NAME, PATH_MAX)) {
                check("unsupported", op, path)
                check("not-directory", op, path, base = fileBase)
            }
            for (base in bases) for (path in listOf(PATH_OVER, PATH_OVER_MULTIBYTE)) check("name-too-long", op, path, base)
        }
        // 時刻の誤り → パスの長さ → 基点 → 辿る
        for (base in bases) for (path in listOf("/f", "none", PATH_OVER)) check("invalid", PathOp.SET_TIMES_INVALID, path, base)
        check("not-permitted", PathOp.SET_TIMES, "/f")
        check("name-too-long", PathOp.SET_TIMES, PATH_OVER, base = fileBase)
        check("name-too-long", PathOp.STAT, PATH_OVER, base = tty)
        check("not-directory", PathOp.STAT, PATH_MAX, base = fileBase)
        check(OK, PathOp.STAT, PATH_MAX)
        check("name-too-long", PathOp.RENAME_NEW_BAD_OLD, PATH_OVER)
        check("not-permitted", PathOp.RENAME_NEW_BAD_OLD, "none")
        check("name-too-long", PathOp.RENAME_NEW_OLD_BASE, PATH_OVER, base = fileBase)
        check("not-directory", PathOp.RENAME_NEW_OLD_BASE, "none", base = fileBase)
        check("not-directory", PathOp.METADATA_HASH, "f/")
        for (op in listOf(PathOp.SET_TIMES, PathOp.STAT, PathOp.METADATA_HASH, PathOp.UNLINK, PathOp.RENAME_OLD, PathOp.OPEN)) check(OK, op, "f")
        for (op in listOf(PathOp.CREATE_DIRECTORY, PathOp.RENAME_NEW, PathOp.OPEN_CREATE)) check(OK, op, "none")
        check(OK, PathOp.REMOVE_DIRECTORY, "d")
        check("invalid", PathOp.READLINK, "f")
    }

    @Test
    fun `両方の時刻をnowにすると、時計を1回だけ読んで同じ時刻にする（#1388）`() = timeout(limit) {
        // 読むたびに進む時計
        val reads = AtomicLong(1_000)
        val clock = object : MachineClock by MachineClock.SYSTEM {
            override fun realtimeNanos(): Long = reads.incrementAndGet()
        }
        inP2(MachineEnvironment.builder().clock(clock).build()) { ctx ->
            fun times(path: String) = ctx.vfs.stat(VfsPath.parse(path)).let { it.accessedNanos to it.modifiedNanos }
            val f = open("rw/f.txt").also { assertEquals(OK, it.first) }.second
            assertEquals(OK, call("set-times", CanonValue.Handle(f.toInt()), now, now))
            val first = times("/rw/f.txt")
            assertEquals(first.first, first.second)
            assertEquals(OK, call("set-times-at", root, noPathFlags, CanonValue.str("rw/f.txt"), now, now))
            val second = times("/rw/f.txt")
            assertEquals(second.first, second.second)
            // 時計を本当に読んでいる
            assertTrue(first.first > 1_000 && second.first > first.first, "$first $second")
        }
    }

    @Test
    fun `2の63乗以上の時刻はp1と同じ値で持ち、u64に収まらない時刻はoverflow（#1388）`() = timeout(limit) {
        inP2 { ctx ->
            fun stored() = ctx.vfs.stat(VfsPath.parse("/rw/f.txt")).let { it.accessedNanos to it.modifiedNanos }
            val self = CanonValue.Handle(open("rw/f.txt").also { assertEquals(OK, it.first) }.second.toInt())
            val path = CanonValue.str("rw/f.txt")
            val over = 9_223_372_036L to 854_775_808
            val max = 18_446_744_073L to 709_551_615

            // p1 の atim・mtim に同じ u64 を渡したときと同じビット列を持ち、stat は設定した時刻を返す
            assertEquals(OK, call("set-times", self, atNanos(OVER), atNanos(U64_MAX)))
            assertEquals(OVER to U64_MAX, stored())
            assertEquals(listOf(over, max), statTimes(self))
            assertEquals(OK, call("set-times-at", root, noPathFlags, path, atNanos(U64_MAX), atNanos(OVER)))
            assertEquals(U64_MAX to OVER, stored())
            assertEquals(listOf(max, over), statTimes(self))

            // u64 に収まらない時刻（p1 では表せない）は overflow で、何も変えない。seconds が Long で負になる値も同じ
            for (time in listOf(at(max.first, max.second + 1), at(max.first + 1), at(OVER), at(-9_223_372_036), at(U64_MAX))) {
                assertEquals("overflow", call("set-times", self, time, noChange))
                assertEquals("overflow", call("set-times-at", root, noPathFlags, path, noChange, time))
            }
            assertEquals(U64_MAX to OVER, stored())
        }
    }

    private companion object {
        const val OK = "ok"
        const val TYPES = "wasi:filesystem/types"
        const val ADDRESS = "00000000-0000-4000-8000-000000001220"

        // p1 のゲストのメモリの置き場
        const val OUT = 16
        const val IOV = 32
        const val DATA = 1024
        const val DATA2 = 8192

        // u64 の端
        const val MAX = Long.MAX_VALUE
        const val OVER = Long.MIN_VALUE
        const val U64_MAX = -1L

        // 長いパスの名前
        const val LONG_NAME = "<256 バイトの名前>"
        const val PATH_MAX = "<4096 バイトのパス>"
        const val PATH_OVER = "<4097 バイトのパス>"
        const val PATH_OVER_MULTIBYTE = "<1366 文字・4098 バイトのパス>"
    }
}
