package pro.ikili.kibicomputers.core.wasi.p2

import pro.ikili.kibicomputers.core.kernel.fd.FdTable
import pro.ikili.kibicomputers.core.kernel.fd.FdTarget
import pro.ikili.kibicomputers.core.kernel.fd.descriptorFileType
import pro.ikili.kibicomputers.core.kernel.obj.HandleEntry
import pro.ikili.kibicomputers.core.kernel.obj.HandleRights
import pro.ikili.kibicomputers.core.kernel.obj.KernelObject
import pro.ikili.kibicomputers.core.kernel.process.DirectoryReadAhead
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.vfs.DirEntry
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FileStat
import pro.ikili.kibicomputers.core.kernel.vfs.FileType
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.kernel.vfs.OpenFile
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.PathTarget
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.kernel.vfs.fsError
import pro.ikili.kibicomputers.core.runtime.HostCost
import pro.ikili.kibicomputers.core.runtime.HostFuel
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonStrings
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonType
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonValue
import pro.ikili.kibicomputers.core.wasi.p1.P1
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1Fd
import pro.ikili.kibicomputers.core.wasi.p2.P2.body

/**
 * `wasi:filesystem`（types・preopens）の実装（#267。ADR 0267）。p1 の `path_*`・`fd_*`（ADR 0070・0071）と同じ VFS の操作を呼ぶ薄い層。
 *
 * - `get-directories` は、fd 3 の preopen（`SpawnOptions.ROOT_PREOPEN`）と同じディレクトリを `/` の名前で返す（呼ぶたびに参照を増やした
 *   新しい descriptor）。flags は `read`・`mutate-directory`
 * - パスは基点の descriptor（ディレクトリの `OpenFile`。ほかは `not-directory`）から `VfsPath.resolveBeneath` で解く。絶対パスと外へ
 *   出る `..` は `not-permitted`（`NOTCAPABLE`）。基点の解決はカーネルロックの中、VFS の I/O はロックの外（ADR 0052）
 * - ディレクトリの中身を変える関数（`create-directory-at`・`remove-directory-at`・`rename-at`・`unlink-file-at`・`set-times-at`、
 *   `open-at` の作る・切り詰める・書く）は、基点の descriptor が `mutate-directory` を持つときだけ（なければ `read-only`）。
 *   `open-at` で開いたディレクトリは、基点の `mutate-directory` を引き継ぐ（wasmtime と同じ。持たない基点で求めたら `read-only`）
 * - `read-directory` の stream は、ディレクトリの参照と最後に返した名前だけを持つ。`read-directory-entry` は、続きの
 *   256 件までを先読みする（[DirectoryReadAhead]。プロセスに 1 つだけなので、stream を多く持っても中身の写しは増えない。#1280）
 * - 開くのは `FdTable.openObject` を通す（`/dev/tty`・`/dev/device/<address>` の差し替えは p1 と同じ口。ADR 0054）
 * - シンボリックリンク・ハードリンクはない（ADR 0051）: `symlink-at`・`link-at` は `unsupported`、`readlink-at` は `invalid`。
 *   `path-flags` の `symlink-follow` は受けて無視する
 * - `*-at` の検査の順は p1 の `path_*` と同じ（ADR 1183。#1388）: 時刻の引数の誤り → パスの長さ（`name-too-long`。パスが 2 つなら両方）
 *   → 基点 → 辿る → `mutate-directory` → VFS。`symlink-at`・`link-at` は、基点まで確かめたら、パスを辿らずに `unsupported`
 * - `read`・`write` の offset、`set-size` の size、`advise` の offset・length は、2^63 以上なら権利・種類の検査より先に `invalid`
 *   （p1 と同じ。[fileOffset]）。`read` の length と、p1 に当たる操作のない `*-via-stream` の offset は 2^63 - 1 に飽和させる（[P2.u64]）
 * - 時刻は p1 の `atim`・`mtim` と同じ u64 のナノ秒で、VFS の `Long` はそのビット列（2^63 以上も断らない）。`datetime` との変換も符号なしで
 *   行い、u64 に収まらない時刻は `overflow`（#1388）
 * - descriptor そのものへの操作（`read`・`write`・`set-size`・`set-times`・`advise`・`sync`・`read-directory`）の対象の検査は、p1 の `fd_*` と
 *   共有の [FdTarget]（ファイル以外の descriptor のエラーは操作ごとに違う。#1220）
 * - descriptor の `read`・`write` と、`read-via-stream` などの stream は、自分の位置で読み書きする（`OpenFile.position` は使わない）
 */
internal object WasiP2Fs {
    const val TYPES: String = "wasi:filesystem/types"
    const val PREOPENS: String = "wasi:filesystem/preopens"

    /** preopen のある fd（p1 と同じ。ADR 0071） */
    private const val PREOPEN_FD: Int = 3

    // descriptor-flags のビット（宣言の順）
    private const val FLAG_READ = 1
    private const val FLAG_WRITE = 2
    private const val FLAG_MUTATE = 32

    private const val NANOS_PER_SECOND = 1_000_000_000L

    fun functions(t: WasiP2Types): Map<String, Map<String, P2Function>> {
        val w = t[TYPES]
        val descriptorType = w.type<CanonType.Enum>("descriptor-type")
        val stat = w.type<CanonType.Record>("descriptor-stat")
        val dirEntry = w.type<CanonType.Record>("directory-entry")
        val newTimestamp = w.type<CanonType.Variant>("new-timestamp")
        val openFlags = w.type<CanonType.Flags>("open-flags")
        val hashValue = w.type<CanonType.Record>("metadata-hash-value")
        val datetime = t["wasi:clocks/wall-clock"].type<CanonType.Record>("datetime")

        /** `result<T, error-code>` を返す関数。[FsException] は err にする */
        fun fs(cost: HostCost, f: (ProcessContext, List<CanonValue>) -> CanonValue?) = body(cost) { ctx, a -> P2.fsResult(t) { f(ctx, a) } }

        fun time(nanos: Long): CanonValue = if (nanos == 0L) {
            CanonValue.NONE
        } else {
            CanonValue.some(
                datetime.value(
                    "seconds" to CanonValue.I64(java.lang.Long.divideUnsigned(nanos, NANOS_PER_SECOND)),
                    "nanoseconds" to CanonValue.I32(java.lang.Long.remainderUnsigned(nanos, NANOS_PER_SECOND).toInt()),
                ),
            )
        }

        fun typeOf(type: FileType): CanonValue = descriptorType.case(
            when (type) {
                FileType.UNKNOWN -> "unknown"
                FileType.CHARACTER_DEVICE -> "character-device"
                FileType.DIRECTORY -> "directory"
                FileType.REGULAR_FILE -> "regular-file"
            },
        )

        fun statValue(st: FileStat): CanonValue = stat.value(
            "type" to typeOf(st.type),
            "link-count" to CanonValue.I64(st.linkCount),
            "size" to CanonValue.I64(st.size),
            "data-access-timestamp" to time(st.accessedNanos),
            "data-modification-timestamp" to time(st.modifiedNanos),
            "status-change-timestamp" to time(st.changedNanos),
        )

        /** `new-timestamp` → VFS の時刻（`null` は変えない）。`now` は [now] の時刻 */
        fun timestamp(v: CanonValue, now: Lazy<Long>): Long? = when (newTimestamp.caseName(v)) {
            "no-change" -> null
            "now" -> now.value
            else -> {
                val d = (v as CanonValue.Case).payload!!
                val s = (datetime.field(d, "seconds") as CanonValue.I64).value
                val ns = (datetime.field(d, "nanoseconds") as CanonValue.I32).value.toLong() and 0xffffffffL
                if (ns >= NANOS_PER_SECOND) fsError(Errno.INVAL)
                // seconds は u64。全体が u64 のナノ秒に収まる最大の seconds を超えたら overflow（`-1L - ns` は u64 の最大 - ns）
                if (java.lang.Long.compareUnsigned(s, java.lang.Long.divideUnsigned(-1L - ns, NANOS_PER_SECOND)) > 0) fsError(Errno.OVERFLOW)
                s * NANOS_PER_SECOND + ns
            }
        }

        /** 変える時刻の組。両方が `now` でも、時計は 1 回だけ読む（p1 の [P1.times] と同じ） */
        fun times(ctx: ProcessContext, accessed: CanonValue, modified: CanonValue): P1.Times {
            val now = lazy(LazyThreadSafetyMode.NONE) { ctx.environment.clock.realtimeNanos() }
            return P1.Times(timestamp(accessed, now), timestamp(modified, now))
        }

        fun hash(st: FileStat): CanonValue = hashValue.value("lower" to CanonValue.I64(st.node), "upper" to CanonValue.I64(st.device))

        val types = mapOf(
            "[method]descriptor.read-via-stream" to fs(HostCost.CALL) { ctx, a -> stream(ctx, a[0], input = true, offset = P2.u64(a[1]), append = false) },
            "[method]descriptor.write-via-stream" to fs(HostCost.CALL) { ctx, a -> stream(ctx, a[0], input = false, offset = P2.u64(a[1]), append = false) },
            "[method]descriptor.append-via-stream" to fs(HostCost.CALL) { ctx, a -> stream(ctx, a[0], input = false, offset = 0, append = true) },
            "[method]descriptor.advise" to fs(HostCost.CALL) { ctx, a ->
                fileOffset(a[1])
                fileOffset(a[2])
                unlocked(ctx, a[0]) { _, obj -> FdTarget.seekable(obj) }
                null
            },
            "[method]descriptor.sync-data" to fs(HostCost.CALL) { ctx, a -> sync(ctx, a[0]) },
            "[method]descriptor.sync" to fs(HostCost.CALL) { ctx, a -> sync(ctx, a[0]) },
            "[method]descriptor.get-flags" to fs(HostCost.CALL) { ctx, a -> CanonValue.Flags(P2.entry<DescriptorEntry>(ctx, a[0]).flags) },
            "[method]descriptor.get-type" to fs(HostCost.CALL) { ctx, a ->
                val e = P2.entry<DescriptorEntry>(ctx, a[0])
                typeOf(ctx.withKernelLock { descriptorFileType(ctx.kernel.objects[e.objectId]) })
            },
            "[method]descriptor.set-size" to fs(HostCost.CALL) { ctx, a ->
                val size = fileOffset(a[1])
                unlocked(ctx, a[0]) { entry, obj -> ctx.vfs.setSize(FdTarget.resizable(entry, obj), size) }
                null
            },
            "[method]descriptor.set-times" to fs(HostCost.CALL) { ctx, a ->
                // 時刻の誤りは、対象の検査より先（p1 の fd_filestat_set_times と同じ順）
                val times = times(ctx, a[1], a[2])
                unlocked(ctx, a[0]) { _, obj -> ctx.vfs.setTimes(FdTarget.timestamped(obj), times.accessedNanos, times.modifiedNanos) }
                null
            },
            "[method]descriptor.read" to fs(HostCost.CALL) { ctx, a ->
                val offset = fileOffset(a[2])
                val f = unlocked(ctx, a[0]) { entry, obj -> FdTarget.positioned(entry, obj, HandleRights.READ) }
                val n = minOf(P2.u64(a[1]), P2.MAX_IO.toLong()).toInt()
                ctx.hostWork.add(HostFuel.bytes(n))
                val buf = ByteArray(n)
                val got = ctx.vfs.pread(f, offset, buf, 0, n)
                CanonValue.Fields(listOf(CanonValue.Bytes(if (got == n) buf else buf.copyOf(got)), CanonValue.Bool(n > 0 && got == 0)))
            },
            "[method]descriptor.write" to fs(HostCost.CALL) { ctx, a ->
                val offset = fileOffset(a[2])
                val f = unlocked(ctx, a[0]) { entry, obj -> FdTarget.positioned(entry, obj, HandleRights.WRITE) }
                val data = (a[1] as CanonValue.Bytes).bytes
                // 1 回に 64 KiB までの部分の書き（書けた数を返す関数。#1268）
                val len = minOf(data.size, P2.MAX_IO)
                ctx.hostWork.add(HostFuel.bytes(len))
                CanonValue.I64(ctx.vfs.pwrite(f, offset, data, 0, len).toLong())
            },
            "[method]descriptor.read-directory" to fs(HostCost.CALL) { ctx, a ->
                // 中身は持たない（ストリームは開いたディレクトリの参照だけ持つ）
                ctx.withKernelLock {
                    val (entry, obj) = targetLocked(ctx, a[0])
                    FdTarget.directory(obj)
                    val id = entry.objectId
                    ctx.kernel.objects.retain(id)
                    try {
                        P2.ownLocked(ctx, DirectoryStreamEntry(id))
                    } catch (ex: Throwable) {
                        ctx.kernel.objects.release(id, ctx.wakeSink)
                        throw ex
                    }
                }
            },
            "[method]descriptor.create-directory-at" to fs(HostCost.CALL) { ctx, a ->
                val target = resolveMutating(ctx, a[0], pathText(a[1]))
                if (target.lastIsDot) fsError(Errno.EXIST)
                ctx.vfs.createDirectory(target.path)
                null
            },
            "[method]descriptor.stat" to fs(HostCost.CALL) { ctx, a -> statValue(descriptorStat(ctx, a[0])) },
            "[method]descriptor.stat-at" to fs(HostCost.CALL) { ctx, a -> statValue(statAt(ctx, a[0], a[2])) },
            "[method]descriptor.set-times-at" to fs(HostCost.CALL) { ctx, a ->
                val times = times(ctx, a[3], a[4])
                val target = resolveMutating(ctx, a[0], pathText(a[2]))
                ctx.vfs.setTimes(target.path, times.accessedNanos, times.modifiedNanos, requireDirectory = target.trailingSlash)
                null
            },
            "[method]descriptor.link-at" to fs(HostCost.CALL) { ctx, a ->
                pathText(a[2])
                pathText(a[4])
                directory(ctx, a[0])
                directory(ctx, a[3])
                fsError(Errno.NOTSUP)
            },
            "[method]descriptor.open-at" to fs(HostCost.CALL) { ctx, a -> openAt(ctx, a, openFlags) },
            "[method]descriptor.readlink-at" to fs(HostCost.CALL) { ctx, a ->
                statAt(ctx, a[0], a[1])
                fsError(Errno.INVAL)
            },
            "[method]descriptor.remove-directory-at" to fs(HostCost.CALL) { ctx, a ->
                val target = resolveMutating(ctx, a[0], pathText(a[1]))
                when (target.lastName) {
                    "." -> fsError(Errno.INVAL)
                    ".." -> fsError(Errno.NOTEMPTY)
                }
                ctx.vfs.removeDirectory(target.path)
                null
            },
            "[method]descriptor.rename-at" to fs(HostCost.CALL) { ctx, a ->
                val fromText = pathText(a[1])
                val toText = pathText(a[3])
                val from = resolveMutating(ctx, a[0], fromText)
                val to = resolveMutating(ctx, a[2], toText)
                if (from.lastIsDot || to.lastIsDot) fsError(Errno.INVAL)
                ctx.vfs.rename(from.path, to.path, requireDirectory = from.trailingSlash || to.trailingSlash)
                null
            },
            "[method]descriptor.symlink-at" to fs(HostCost.CALL) { ctx, a ->
                pathText(a[1])
                pathText(a[2])
                directory(ctx, a[0])
                fsError(Errno.NOTSUP)
            },
            "[method]descriptor.unlink-file-at" to fs(HostCost.CALL) { ctx, a ->
                val target = resolveMutating(ctx, a[0], pathText(a[1]))
                if (target.trailingSlash) {
                    if (ctx.vfs.stat(target.path).type != FileType.DIRECTORY) fsError(Errno.NOTDIR)
                    fsError(Errno.ISDIR)
                }
                ctx.vfs.removeFile(target.path)
                null
            },
            // 真なら metadata-hash も等しい（同じオブジェクトか、同じ (node, device) の OpenFile。ファイル以外はいつも (0, 0)）
            "[method]descriptor.is-same-object" to body(HostCost.CALL) { ctx, a ->
                val x = P2.entry<DescriptorEntry>(ctx, a[0])
                val y = P2.entry<DescriptorEntry>(ctx, a[1])
                val (fx, fy) = ctx.withKernelLock { ctx.kernel.objects[x.objectId] to ctx.kernel.objects[y.objectId] }
                val same = when {
                    fx === fy -> true
                    fx is OpenFile && fy is OpenFile -> try {
                        val sx = ctx.vfs.stat(fx)
                        val sy = ctx.vfs.stat(fy)
                        sx.node == sy.node && sx.device == sy.device
                    } catch (_: FsException) {
                        false
                    }
                    else -> false
                }
                CanonValue.Bool(same)
            },
            // ファイル以外の fd は stat と同じく node・device が 0 なので (0, 0)（p1 の fd_filestat_get の ino・dev と同じ。#885）
            "[method]descriptor.metadata-hash" to fs(HostCost.CALL) { ctx, a -> hash(descriptorStat(ctx, a[0])) },
            "[method]descriptor.metadata-hash-at" to fs(HostCost.CALL) { ctx, a -> hash(statAt(ctx, a[0], a[2])) },
            "[method]directory-entry-stream.read-directory-entry" to fs(HostCost.CALL) { ctx, a ->
                val next = nextEntry(ctx, a[0])
                if (next == null) {
                    CanonValue.NONE
                } else {
                    CanonValue.some(dirEntry.value("type" to typeOf(next.type), "name" to CanonValue.str(next.name)))
                }
            },
            "filesystem-error-code" to body(HostCost.CALL) { ctx, a ->
                val e = P2.entry<ErrorEntry>(ctx, a[0])
                CanonValue.some(WasiP2Errors.code(t, e.errno))
            },
        )
        val preopens = mapOf("get-directories" to body(HostCost.CALL) { ctx, _ -> CanonValue.Items(preopens(ctx)) })
        return mapOf(TYPES to types, PREOPENS to preopens)
    }

    /**
     * stream [self] の次の項目（最後に返した名前より後の最初の 1 つ。並びは名前の順）。なければ `null`。
     * この stream の先読みがないか、返し終えて続きがあれば、ディレクトリを読み直して先読みを作る（VFS の I/O はロックの外）。
     * 読み直すたびに全項目の分を払う。終わりまで返したら先読みを捨てる（次の呼び出しは読み直すので、後から足されたものが見える）
     */
    private fun nextEntry(ctx: ProcessContext, self: CanonValue): DirEntry? {
        val (stream, dir) = ctx.withKernelLock {
            val s = P2.entryLocked<DirectoryStreamEntry>(ctx, self)
            s to (ctx.kernel.objects[s.objectId] as? OpenFile ?: fsError(Errno.BADF))
        }
        val held = ctx.directoryReadAhead?.takeIf { it.owner === stream && (it.hasNext || it.end) }
        val ahead = held ?: readAhead(ctx, stream, dir).also { ctx.directoryReadAhead = it }
        val next = ahead.poll()
        if (next == null) {
            ctx.directoryReadAhead = null
        } else {
            // 保存の写しと重ならないよう、ロックの中で進める（先読みは保存しないので、戻した後はここから読み直す）
            ctx.withKernelLock { stream.last = next.name }
        }
        return next
    }

    private fun readAhead(ctx: ProcessContext, stream: DirectoryStreamEntry, dir: OpenFile): DirectoryReadAhead {
        val all = ctx.vfs.readDirectory(dir)
        ctx.hostWork.add(all.size * HostFuel.DIRECTORY_ENTRY)
        val last = stream.last
        val from = if (last == null) 0 else all.indexOfFirst { it.name > last }.let { if (it < 0) all.size else it }
        val to = minOf(all.size, from + DirectoryReadAhead.LIMIT)
        // 写しにする（subList のままだと、全項目がヒープに留まる）
        return DirectoryReadAhead(stream, all.subList(from, to).toList(), end = to == all.size)
    }

    /**
     * descriptor [self] の stat（`descriptor.stat` と `descriptor.metadata-hash` が使う）。
     *
     * [OpenFile] は VFS の値、ファイル以外（`/dev/tty` の `Tty`、`/dev/device/<address>` の `DeviceHandle` など）は
     * p1 の `fd_filestat_get` と同じく、種類のほかは node・device・size・時刻が 0 で、`link-count` だけが 1 の値（#865・#885）。
     * オブジェクトはカーネルロックの中で引き、VFS の I/O はロックの外で呼ぶ。
     */
    private fun descriptorStat(ctx: ProcessContext, self: CanonValue): FileStat {
        val e = P2.entry<DescriptorEntry>(ctx, self)
        val obj = ctx.withKernelLock { ctx.kernel.objects[e.objectId] }
        return if (obj is OpenFile) ctx.vfs.stat(obj) else FileStat(0, descriptorFileType(obj))
    }

    /** descriptor [self] のハンドルのエントリと、それが指すオブジェクト（カーネルロックの中。オブジェクトがなければ `bad-descriptor`） */
    private fun targetLocked(ctx: ProcessContext, self: CanonValue): Pair<HandleEntry, KernelObject> {
        val handle = P2.entryLocked<DescriptorEntry>(ctx, self).handle
        return handle to (ctx.kernel.objects[handle.objectId] ?: fsError(Errno.BADF))
    }

    /**
     * カーネルロックの中で descriptor [self] のエントリとオブジェクトを取り出し、ロックの外で [block] を実行する
     * （VFS の操作。ADR 0052。p1 の `WasiP1Fd.unlocked` と同じ形）。種類と権利は [FdTarget] で確かめる
     */
    private inline fun <T> unlocked(ctx: ProcessContext, self: CanonValue, block: (HandleEntry, KernelObject) -> T): T {
        val (entry, obj) = ctx.withKernelLock { targetLocked(ctx, self) }
        return block(entry, obj)
    }

    /** `descriptor.sync`・`sync-data`。ホストの fsync をしたときだけ重い燃料を足すのは、p1 の `fd_sync` と共有（[WasiP1Fd.sync]） */
    private fun sync(ctx: ProcessContext, self: CanonValue): CanonValue? {
        unlocked(ctx, self) { _, obj -> WasiP1Fd.sync(ctx, FdTarget.syncable(obj)) }
        return null
    }

    /** パスの基点の descriptor [self] が指すディレクトリ（ファイル以外も `not-directory`。p1 の `path_*` の基点と同じ） */
    private fun directory(ctx: ProcessContext, self: CanonValue): OpenFile = ctx.withKernelLock {
        val (_, obj) = targetLocked(ctx, self)
        if (obj !is OpenFile || !obj.isDirectory) fsError(Errno.NOTDIR)
        obj
    }

    /** ファイルの中の位置・大きさ（u64）。2^63 以上は `invalid`（p1 の `fd_pread` などと同じ。#1388） */
    private fun fileOffset(v: CanonValue): Long {
        val offset = (v as CanonValue.I64).value
        if (offset < 0) fsError(Errno.INVAL)
        return offset
    }

    /** パスの引数の文字列。長すぎれば、基点を見る前に `name-too-long`（p1 の [P1.readPath] と同じ。#1388） */
    private fun pathText(v: CanonValue): String {
        val text = P2.str(v)
        if (CanonStrings.utf8Length(text) > VfsPath.MAX_PATH_BYTES) fsError(Errno.NAMETOOLONG, "パスが長すぎる")
        return text
    }

    /** 基点 [self] から [text]（[pathText]）を辿る（基点の解決はカーネルロックの中。辿り方は p1 と共有の [PathTarget.resolve]。#1216） */
    private fun resolve(ctx: ProcessContext, self: CanonValue, text: String): PathTarget = 
        PathTarget.resolve(directory(ctx, self).path, text, ctx.hostWork)

    /** 基点 [self] から [path] を辿った先の stat。末尾の `/` があり、ディレクトリでなければ `not-directory` */
    private fun statAt(ctx: ProcessContext, self: CanonValue, path: CanonValue): FileStat {
        val target = resolve(ctx, self, pathText(path))
        val st = ctx.vfs.stat(target.path)
        if (target.trailingSlash && st.type != FileType.DIRECTORY) fsError(Errno.NOTDIR)
        return st
    }

    /**
     * [resolve] して、基点 [self] が `mutate-directory` を持つことを確かめる（なければ `read-only`。WIT の約束。
     * ディレクトリの中身を変える関数に使う）
     */
    private fun resolveMutating(ctx: ProcessContext, self: CanonValue, text: String): PathTarget {
        val target = resolve(ctx, self, text)
        if (P2.entry<DescriptorEntry>(ctx, self).flags and FLAG_MUTATE == 0) fsError(Errno.ROFS, "descriptor に mutate-directory がない")
        return target
    }

    /**
     * `read-via-stream`・`write-via-stream`・`append-via-stream`。stream はファイルの参照を自分で持つ。
     * 作るときの検査は、権利がディレクトリより先（p1 の `fd_read`・`fd_write` と同じ順。#1220）
     */
    private fun stream(ctx: ProcessContext, self: CanonValue, input: Boolean, offset: Long, append: Boolean): CanonValue = ctx.withKernelLock {
        val e = P2.entryLocked<DescriptorEntry>(ctx, self)
        val obj = ctx.kernel.objects[e.objectId] ?: fsError(Errno.BADF)
        val right = if (input) HandleRights.READ else HandleRights.WRITE
        if (e.handle.rights and right == 0) fsError(Errno.BADF)
        if (obj is OpenFile && obj.isDirectory) fsError(Errno.ISDIR)
        ctx.kernel.objects.retain(e.objectId)
        try {
            P2.ownLocked(ctx, StreamEntry(HandleEntry(e.objectId, rights = right), input, offset, append))
        } catch (ex: Throwable) {
            ctx.kernel.objects.release(e.objectId, ctx.wakeSink)
            throw ex
        }
    }

    /**
     * `open-at(path-flags, path, open-flags, descriptor-flags)`。読み書きは `read`・`write` の flags で決める。基点が `mutate-directory`
     * を持たないのに、作る・切り詰める・書く・`mutate-directory` を求めたら `read-only`。開いたディレクトリは、求めたかに依らず
     * 基点の `mutate-directory` を引き継ぐ。ホストの resource の表が満杯なら、開く前にトラップ。1 台で開いているパスの合計が上限なら、開く前に `insufficient-memory`（#1396）。`file-integrity-sync`・`data-integrity-sync`・`requested-write-sync` は p1 の `DSYNC` などと同じく `unsupported`
     */
    private fun openAt(ctx: ProcessContext, a: List<CanonValue>, openFlags: CanonType.Flags): CanonValue {
        val requested = (a[4] as CanonValue.Flags).bits
        if (requested and (4 or 8 or 16) != 0) fsError(Errno.NOTSUP)
        val target = resolve(ctx, a[0], pathText(a[2]))
        val base = P2.entry<DescriptorEntry>(ctx, a[0])
        val read = requested and FLAG_READ != 0
        val write = requested and FLAG_WRITE != 0
        val of = a[3]
        // 変える開き方（作る・切り詰める・書く）と、`mutate-directory` を求める開き方は、基点が `mutate-directory` を持つときだけ（`read-only`）
        val mutates = write || openFlags.has(of, "create") || openFlags.has(of, "truncate")
        if ((mutates || requested and FLAG_MUTATE != 0) && base.flags and FLAG_MUTATE == 0) fsError(Errno.ROFS, "descriptor に mutate-directory がない")
        val options = OpenOptions(
            read = read,
            write = write,
            create = openFlags.has(of, "create"),
            exclusive = openFlags.has(of, "exclusive"),
            truncate = openFlags.has(of, "truncate"),
            directory = openFlags.has(of, "directory"),
        )
        // 表が満杯なら、開く前に断る（作る・切り詰めるを済ませてから失敗しないように。p1 の path_open が開く前に MFILE を確かめるのと同じ）
        // 1 台のパスの合計が上限なら `insufficient-memory`（`MFILE` の写し。トラップにしない。#1396）
        ctx.withKernelLock {
            P2.checkRoomLocked(ctx)
            OpenFile.checkPathRoomLocked(ctx.kernel.objects, target.path)
        }
        val file = ctx.vfs.open(target.path, options, target.trailingSlash)
        return try {
            ctx.withKernelLock {
                val id = FdTable.openObject(file, ctx.vfs, ctx.kernel.objects, ctx.kernel.consoleTtyId)
                val rights = (if (read) HandleRights.READ else 0) or (if (write) HandleRights.WRITE else 0)
                // 開いたディレクトリは、基点の mutate-directory を引き継ぐ（wasmtime のホストと同じく、変えられるかは preopen の権限で決め、
                // 開いたディレクトリごとには絞らない。アダプターの path_open は mutate-directory を求めないため）。ファイルは持たない
                val mutate = if (file.isDirectory) base.flags and FLAG_MUTATE else 0
                val flags = (requested and (FLAG_READ or FLAG_WRITE)) or mutate
                try {
                    P2.ownLocked(ctx, DescriptorEntry(HandleEntry(id, rights = rights), flags))
                } catch (ex: Throwable) {
                    ctx.kernel.objects.release(id, ctx.wakeSink)
                    throw ex
                }
            }
        } catch (ex: Throwable) {
            // 表に置く前に失敗した（置いた後の失敗は、上で参照を返している。そのときファイルは表の後始末が閉じる）
            if (ctx.withKernelLock { file.id == 0 }) ctx.vfs.close(file)
            throw ex
        }
    }

    /** `get-directories`。fd 3 がディレクトリなら、それを `/` の名前で（ADR 0071 の preopen と同じ見え方） */
    private fun preopens(ctx: ProcessContext): List<CanonValue> = ctx.withKernelLock {
        val process = ctx.kernel.processes[ctx.pid] ?: P2.trap("プロセスがない")
        val entry = process.handles[PREOPEN_FD] ?: return@withKernelLock emptyList()
        val obj = ctx.kernel.objects[entry.objectId]
        if (obj !is OpenFile || !obj.isDirectory) return@withKernelLock emptyList()
        ctx.kernel.objects.retain(entry.objectId)
        val h = try {
            P2.ownLocked(ctx, DescriptorEntry(HandleEntry(entry.objectId, rights = HandleRights.READ), FLAG_READ or FLAG_MUTATE))
        } catch (ex: Throwable) {
            ctx.kernel.objects.release(entry.objectId, ctx.wakeSink)
            throw ex
        }
        listOf(CanonValue.Fields(listOf(h, CanonValue.str("/"))))
    }
}
