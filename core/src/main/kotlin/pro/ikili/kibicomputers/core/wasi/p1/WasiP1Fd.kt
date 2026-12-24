package pro.ikili.kibicomputers.core.wasi.p1

import pro.ikili.kibicomputers.core.kernel.fd.FdIo
import pro.ikili.kibicomputers.core.kernel.fd.FdTable
import pro.ikili.kibicomputers.core.kernel.fd.IoResult
import pro.ikili.kibicomputers.core.kernel.fd.descriptorFileType
import pro.ikili.kibicomputers.core.kernel.obj.HandleEntry
import pro.ikili.kibicomputers.core.kernel.obj.HandleRights
import pro.ikili.kibicomputers.core.kernel.obj.KernelObject
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FileType
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.kernel.vfs.OpenFile
import pro.ikili.kibicomputers.core.kernel.vfs.Vfs
import pro.ikili.kibicomputers.core.kernel.vfs.Whence
import pro.ikili.kibicomputers.core.kernel.vfs.fsError
import pro.ikili.kibicomputers.core.runtime.HostFuel
import pro.ikili.kibicomputers.core.runtime.WasmMemory

/**
 * WASI p1 の `fd_*`（#70）。カーネルの fd 表（`FdTable`）・読み書き（`FdIo`）・VFS の上の薄い層。
 *
 * 各関数は p1 の `errno` の値を返す（成功は 0）。ゲストのメモリの範囲外は、読み書きの前に確かめて `FAULT` にする
 * （一部を読み書きしてから失敗して、データを失うことがないように）。
 *
 * - [wait] が [P1Wait.BLOCK]（`BLOCKING` のプロセス）なら、ストリームの読み書きはそろうまで `ctx.block` で待つ。
 *   [P1Wait.UNWIND]（待機点への変換をかけたプロセス。#329）なら、巻き戻して待つ（[WasiP1Suspend]）。`fd_read` は読む前に戻るので、
 *   やり直しはもう一度読むだけ。`fd_write` は1バイトも書けないときだけ巻き戻し、少しでも書けたらその数を返す（p1 では一部だけ書いてよく、
 *   wasi-libc は残りを書き直す。途中まで書いた分の状態を持たずに済む）。インスタンスを作っている途中は巻き戻せないので `ctx.block` で待つ。
 *   fd に `NONBLOCK`（[HandleEntry.flags] に p1 の `fdflags` のビットで持つ）があるか、[wait] が [P1Wait.NONE] なら `AGAIN`
 * - 燃料（#1268。仮の値で、確定は #251）: 基本料金と iovec の個数の分は登録の宣言（[WasiP1]）、読み書きの分は、読み書きできた量でなく
 *   頼まれた量（[MAX_IO_BYTES] で切った合計）を、確保の前に `ctx.hostWork` に足す。終わり・`AGAIN`・エラーでも同じだけ払う。
 *   巻き戻して待った呼び出しは、起きてやり直すたびに払う（バッファも確保し直すため。64 KiB で待つ読みは、1 回起きるごとに約 4,100）。
 *   ホストへ書き出した `fd_sync`・`fd_datasync` には加えて [SYNC_FUEL]（#1226）
 */
internal class WasiP1Fd(private val ctx: ProcessContext, private val wait: P1Wait, private val suspend: WasiP1Suspend) {
    /** 1回の読み書きの待ち方 */
    private enum class Style { BLOCK, UNWIND, NONE }

    // ---- 読み書き ----

    /** `fd_read(fd, iovs, iovs_len, nread*)` */
    fun read(memory: WasmMemory, fd: Int, iovs: Int, iovsLen: Int, nreadPtr: Int): Int {
        val vec = ioVecs(memory, iovs, iovsLen) ?: return Errno.FAULT.code
        if (!P1.inBounds(memory, nreadPtr, 4)) return Errno.FAULT.code
        val buf = ByteArray(vec.total)
        val n = when (val r = readStream(fd, buf)) {
            is IoResult.Bytes -> r.count
            IoResult.Eof -> 0
            is IoResult.WouldBlock -> {
                if (style(fd) != Style.UNWIND) return Errno.AGAIN.code
                suspend.unwind(listOf(r.key), null)
                return 0
            }
            is IoResult.Error -> return r.errno.code
        }
        vec.scatter(memory, buf, n)
        memory.writeI32(nreadPtr, n)
        return 0
    }

    /** `fd_write(fd, iovs, iovs_len, nwritten*)`。待つ fd なら、全部書くまで繰り返す */
    fun write(memory: WasmMemory, fd: Int, iovs: Int, iovsLen: Int, nwrittenPtr: Int): Int {
        val vec = ioVecs(memory, iovs, iovsLen) ?: return Errno.FAULT.code
        if (!P1.inBounds(memory, nwrittenPtr, 4)) return Errno.FAULT.code
        val buf = vec.gather(memory)
        if (buf.isEmpty()) {
            val err = checkRight(fd, HandleRights.WRITE)
            if (err != 0) return err
            memory.writeI32(nwrittenPtr, 0)
            return 0
        }
        val style = style(fd)
        var done = 0
        while (done < buf.size) {
            val r = if (style == Style.BLOCK) FdIo.writeBlocking(ctx, fd, buf, done, buf.size - done) else FdIo.write(ctx, fd, buf, done, buf.size - done)
            when (r) {
                is IoResult.Bytes -> done += r.count
                is IoResult.WouldBlock -> {
                    if (done > 0) break
                    if (style != Style.UNWIND) return Errno.AGAIN.code
                    // 1バイトも書けない: 巻き戻して待つ（やり直しは最初から書き直す）
                    suspend.unwind(listOf(r.key), null)
                    return 0
                }
                is IoResult.Error -> if (done == 0) return r.errno.code else break
                IoResult.Eof -> break
            }
            // 待たない fd は1回だけ。巻き戻す fd は、書ける分だけ書いてから返す
            if (style == Style.NONE) break
        }
        memory.writeI32(nwrittenPtr, done)
        return 0
    }

    /** `fd_pread(fd, iovs, iovs_len, offset, nread*)`。位置は変えない */
    fun pread(memory: WasmMemory, fd: Int, iovs: Int, iovsLen: Int, offset: Long, nreadPtr: Int): Int {
        val vec = ioVecs(memory, iovs, iovsLen) ?: return Errno.FAULT.code
        if (!P1.inBounds(memory, nreadPtr, 4)) return Errno.FAULT.code
        if (offset < 0) return Errno.INVAL.code
        val buf = ByteArray(vec.total)
        val n = unlocked(fd) { entry, obj ->
            if (entry.rights and HandleRights.READ == 0) fsError(Errno.BADF)
            ctx.vfs.pread(file(obj), offset, buf, 0, buf.size)
        }
        vec.scatter(memory, buf, n)
        memory.writeI32(nreadPtr, n)
        return 0
    }

    /** `fd_pwrite(fd, iovs, iovs_len, offset, nwritten*)`。位置は変えない（追記の fd でも [offset] に書く） */
    fun pwrite(memory: WasmMemory, fd: Int, iovs: Int, iovsLen: Int, offset: Long, nwrittenPtr: Int): Int {
        val vec = ioVecs(memory, iovs, iovsLen) ?: return Errno.FAULT.code
        if (!P1.inBounds(memory, nwrittenPtr, 4)) return Errno.FAULT.code
        if (offset < 0) return Errno.INVAL.code
        val buf = vec.gather(memory)
        val n = unlocked(fd) { entry, obj ->
            if (entry.rights and HandleRights.WRITE == 0) fsError(Errno.BADF)
            ctx.vfs.pwrite(file(obj), offset, buf, 0, buf.size)
        }
        memory.writeI32(nwrittenPtr, n)
        return 0
    }

    // ---- 位置 ----

    /** `fd_seek(fd, offset, whence, newoffset*)` */
    fun seek(memory: WasmMemory, fd: Int, offset: Long, whence: Int, newOffsetPtr: Int): Int {
        if (!P1.inBounds(memory, newOffsetPtr, 8)) return Errno.FAULT.code
        val w = when (whence) {
            P1.WHENCE_SET -> Whence.SET
            P1.WHENCE_CUR -> Whence.CUR
            P1.WHENCE_END -> Whence.END
            else -> return Errno.INVAL.code
        }
        val f = unlocked(fd) { _, obj -> file(obj) }
        if (f.isDirectory) return Errno.ISDIR.code
        // 終わりの位置は、ロックの外で大きさを読む。位置を変えるのはロックの中。
        // 同じ開いたファイルの読み書き（FdIo）と重ならないように、その間は withPositionLock の中で行う（#431）
        val pos = f.withPositionLock {
            val end = if (w == Whence.END) ctx.vfs.size(f) else 0L
            ctx.withKernelLock {
                val base = when (w) {
                    Whence.SET -> 0L
                    Whence.CUR -> f.position
                    Whence.END -> end
                }
                Vfs.seekTarget(base, offset).also { f.position = it }
            }
        }
        memory.writeI64(newOffsetPtr, pos)
        return 0
    }

    /** `fd_tell(fd, offset*)` */
    fun tell(memory: WasmMemory, fd: Int, offsetPtr: Int): Int {
        if (!P1.inBounds(memory, offsetPtr, 8)) return Errno.FAULT.code
        val pos = locked(fd) { _, obj ->
            val f = file(obj)
            if (f.isDirectory) fsError(Errno.ISDIR)
            f.position
        }
        memory.writeI64(offsetPtr, pos)
        return 0
    }

    // ---- 閉じる・番号 ----

    /** `fd_close(fd)` */
    fun close(fd: Int): Int = ctx.withKernelLock { errno { table().close(fd) } }

    /** `fd_renumber(from, to)`。[to] が開いていなければ `BADF`（カーネルの `FdTable.renumber` と同じ。ADR 1202） */
    fun renumber(from: Int, to: Int): Int = ctx.withKernelLock { errno { table().renumber(from, to) } }

    // ---- 属性 ----

    /** `fd_fdstat_get(fd, fdstat*)` */
    fun fdstatGet(memory: WasmMemory, fd: Int, bufPtr: Int): Int {
        if (!P1.inBounds(memory, bufPtr, P1.FDSTAT_SIZE.toLong())) return Errno.FAULT.code
        val stat = locked(fd) { entry, obj -> fdstat(entry, obj) }
        val out = ByteArray(P1.FDSTAT_SIZE)
        memory.write(bufPtr, out)
        memory.writeU8(bufPtr, stat.fileType)
        memory.writeU8(bufPtr + 2, stat.flags and 0xff)
        memory.writeU8(bufPtr + 3, (stat.flags shr 8) and 0xff)
        memory.writeI64(bufPtr + 8, stat.rightsBase)
        memory.writeI64(bufPtr + 16, stat.rightsInheriting)
        return 0
    }

    /** `fd_fdstat_set_flags(fd, fdflags)`。`APPEND` と `NONBLOCK` を変えられる。`DSYNC`・`RSYNC`・`SYNC` は `NOTSUP` */
    fun fdstatSetFlags(fd: Int, flags: Int): Int {
        if (flags and P1.FDFLAGS_ALL.inv() != 0) return Errno.INVAL.code
        if (flags and (P1.FDFLAGS_DSYNC or P1.FDFLAGS_RSYNC or P1.FDFLAGS_SYNC) != 0) return Errno.NOTSUP.code
        return ctx.withKernelLock {
            errno {
                val table = table()
                val entry = table.entry(fd)
                val obj = table.objectOf(fd)
                if (obj is OpenFile && !obj.isDirectory) obj.append = flags and P1.FDFLAGS_APPEND != 0
                val nonblock = (flags and P1.FDFLAGS_NONBLOCK).toLong()
                table.setFlags(fd, (entry.flags and P1.FDFLAGS_NONBLOCK.toLong().inv()) or nonblock)
            }
        }
    }

    /** `fd_fdstat_set_rights(fd, base, inheriting)`。p1 の権利は持たない（p2 で無くなった）ので、fd を確かめて `NOTSUP` */
    fun fdstatSetRights(fd: Int): Int = ctx.withKernelLock {
        errno {
            table().entry(fd)
            fsError(Errno.NOTSUP)
        }
    }

    /** `fd_filestat_get(fd, filestat*)` */
    fun filestatGet(memory: WasmMemory, fd: Int, bufPtr: Int): Int {
        if (!P1.inBounds(memory, bufPtr, P1.FILESTAT_SIZE.toLong())) return Errno.FAULT.code
        val out = unlocked(fd) { _, obj ->
            when (obj) {
                is OpenFile -> P1.filestat(ctx.vfs.stat(obj))
                else -> ByteArray(P1.FILESTAT_SIZE).also {
                    it[16] = streamFileType(obj).toByte()
                    putI64(it, 24, 1)
                }
            }
        }
        memory.write(bufPtr, out)
        return 0
    }

    /** `fd_filestat_set_size(fd, size)` */
    fun filestatSetSize(fd: Int, size: Long): Int {
        if (size < 0) return Errno.INVAL.code
        unlocked(fd) { entry, obj ->
            if (obj !is OpenFile) fsError(Errno.INVAL)
            if (entry.rights and HandleRights.WRITE == 0) fsError(Errno.BADF)
            ctx.vfs.setSize(obj, size)
        }
        return 0
    }

    /** `fd_filestat_set_times(fd, atim, mtim, fst_flags)` */
    fun filestatSetTimes(fd: Int, atim: Long, mtim: Long, fstFlags: Int): Int {
        val times = P1.times(fstFlags, atim, mtim) { ctx.environment.clock.realtimeNanos() }
        val a = times.accessedNanos
        val m = times.modifiedNanos
        unlocked(fd) { _, obj ->
            if (obj !is OpenFile) fsError(Errno.NOTSUP)
            if (a != null || m != null) ctx.vfs.setTimes(obj, a, m)
        }
        return 0
    }

    // ---- ファイルの付随する操作 ----

    /** `fd_advise(fd, offset, len, advice)`。中身には効かない（確かめるだけ） */
    fun advise(fd: Int, offset: Long, len: Long, advice: Int): Int {
        if (advice !in 0..P1.ADVICE_MAX || offset < 0 || len < 0) return Errno.INVAL.code
        locked(fd) { _, obj -> if (obj !is OpenFile) fsError(Errno.SPIPE) }
        return 0
    }

    /** `fd_allocate(fd, offset, len)`。`offset + len` まで大きさを広げる（縮めない） */
    fun allocate(fd: Int, offset: Long, len: Long): Int {
        if (offset < 0 || len <= 0) return Errno.INVAL.code
        if (offset > Long.MAX_VALUE - len) return Errno.FBIG.code
        unlocked(fd) { entry, obj ->
            val f = file(obj)
            if (entry.rights and HandleRights.WRITE == 0) fsError(Errno.BADF)
            if (f.isDirectory) fsError(Errno.ISDIR)
            // 伸ばすだけ（大きさを読んでから伸ばすまでを、ファイルシステムの中で不可分に行う。#52）
            ctx.vfs.allocate(f, offset + len)
        }
        return 0
    }

    /** `fd_sync(fd)`・`fd_datasync(fd)` */
    fun sync(fd: Int): Int {
        unlocked(fd) { _, obj ->
            if (obj !is OpenFile) fsError(Errno.INVAL)
            sync(ctx, obj)
        }
        return 0
    }

    // ---- ディレクトリ ----

    /**
     * `fd_readdir(fd, buf, buf_len, cookie, bufused*)`。`.`・`..` の後に、VFS の中身を名前の順に並べる。
     * cookie は並びの番号（次の dirent の `d_next` は番号 + 1）。入りきらない最後の dirent は途中で切る（`bufused == buf_len`）
     */
    fun readdir(memory: WasmMemory, fd: Int, bufPtr: Int, bufLen: Int, cookie: Long, bufusedPtr: Int): Int {
        val cap = P1.u32(bufLen.toLong())
        if (!P1.inBounds(memory, bufPtr, cap) || !P1.inBounds(memory, bufusedPtr, 4)) return Errno.FAULT.code
        val entries = unlocked(fd) { _, obj ->
            val f = file(obj)
            if (!f.isDirectory) fsError(Errno.NOTDIR)
            val parent = f.path.parent
            val parentNode = if (parent == null) {
                f.node
            } else {
                try {
                    ctx.vfs.stat(parent).node
                } catch (_: FsException) {
                    0L
                }
            }
            val list = ArrayList<Dirent>()
            list += Dirent(".", P1.FILETYPE_DIRECTORY, f.node)
            list += Dirent("..", P1.FILETYPE_DIRECTORY, parentNode)
            for (e in ctx.vfs.readDirectory(f)) list += Dirent(e.name, P1.fileType(e.type), e.node)
            list
        }
        val out = java.io.ByteArrayOutputStream()
        if (cookie >= 0 && cookie < entries.size) {
            for (i in cookie.toInt() until entries.size) {
                if (out.size() >= cap) break
                val e = entries[i]
                val name = e.name.toByteArray(Charsets.UTF_8)
                val header = ByteArray(P1.DIRENT_SIZE)
                putI64(header, 0, i + 1L)
                putI64(header, 8, e.node)
                putI32(header, 16, name.size)
                header[20] = e.type.toByte()
                out.write(header)
                out.write(name)
            }
        }
        val used = minOf(out.size().toLong(), cap).toInt()
        // 1 回の上限はない（部分で返すと、呼び手は一覧の終わりと読む）。列挙そのものの費用は #1280
        ctx.hostWork.add(HostFuel.bytes(used))
        val bytes = out.toByteArray()
        memory.write(bufPtr, bytes, 0, used)
        memory.writeI32(bufusedPtr, used)
        return 0
    }

    /** `fd_prestat_get(fd, prestat*)`。ディレクトリの fd は preopen として答える（名前は開いたときの VFS の絶対パス） */
    fun prestatGet(memory: WasmMemory, fd: Int, bufPtr: Int): Int {
        if (!P1.inBounds(memory, bufPtr, P1.PRESTAT_SIZE.toLong())) return Errno.FAULT.code
        val name = prestatName(fd) ?: return Errno.BADF.code
        memory.write(bufPtr, ByteArray(P1.PRESTAT_SIZE))
        memory.writeU8(bufPtr, P1.PREOPENTYPE_DIR)
        memory.writeI32(bufPtr + 4, name.size)
        return 0
    }

    /** `fd_prestat_dir_name(fd, path, path_len)`。NUL は付けない。[pathLen] が名前より短ければ `NAMETOOLONG` */
    fun prestatDirName(memory: WasmMemory, fd: Int, pathPtr: Int, pathLen: Int): Int {
        val len = P1.u32(pathLen.toLong())
        if (!P1.inBounds(memory, pathPtr, len)) return Errno.FAULT.code
        val name = prestatName(fd) ?: return Errno.BADF.code
        if (len < name.size) return Errno.NAMETOOLONG.code
        memory.write(pathPtr, name)
        return 0
    }

    // ---- 中身 ----

    private class Dirent(val name: String, val type: Int, val node: Long)

    private class FdStat(val fileType: Int, val flags: Int, val rightsBase: Long, val rightsInheriting: Long)

    private fun prestatName(fd: Int): ByteArray? = ctx.withKernelLock {
        try {
            val obj = table().objectOf(fd)
            if (obj is OpenFile && obj.isDirectory) obj.path.toString().toByteArray(Charsets.UTF_8) else null
        } catch (_: FsException) {
            null
        }
    }

    private fun fdstat(entry: HandleEntry, obj: KernelObject): FdStat {
        val nonblock = (entry.flags and P1.FDFLAGS_NONBLOCK.toLong()).toInt()
        val canRead = entry.rights and HandleRights.READ != 0
        val canWrite = entry.rights and HandleRights.WRITE != 0
        return when (obj) {
            is OpenFile -> if (obj.isDirectory) {
                FdStat(P1.FILETYPE_DIRECTORY, nonblock, P1.RIGHTS_DIRECTORY, P1.RIGHTS_ALL)
            } else {
                var rights = P1.RIGHTS_FILE_BASE
                if (canRead && obj.readable) rights = rights or P1.RIGHT_FD_READ
                if (canWrite && obj.writable) rights = rights or P1.RIGHTS_FILE_WRITE
                val append = if (obj.append) P1.FDFLAGS_APPEND else 0
                FdStat(P1.fileType(obj.type), append or nonblock, rights, 0)
            }
            else -> {
                var rights = P1.RIGHTS_STREAM_BASE
                if (canRead) rights = rights or P1.RIGHT_FD_READ
                if (canWrite) rights = rights or P1.RIGHT_FD_WRITE
                FdStat(streamFileType(obj), nonblock, rights, 0)
            }
        }
    }

    /** ファイル以外の種類（[descriptorFileType]）。TTY（コンソール）は `CHARACTER_DEVICE`（wasi-libc の `isatty` が真になる）。ほかは `UNKNOWN` */
    private fun streamFileType(obj: KernelObject): Int = P1.fileType(descriptorFileType(obj))

    /** 読む。待つ fd なら、少しでも読めるまで待つ。長さ 0 なら fd と権利を確かめるだけ */
    private fun readStream(fd: Int, buf: ByteArray): IoResult {
        if (buf.isEmpty()) {
            val err = checkRight(fd, HandleRights.READ)
            return if (err != 0) IoResult.Error(Errno.ofCode(err)!!) else IoResult.Bytes(0)
        }
        return if (style(fd) == Style.BLOCK) FdIo.readBlocking(ctx, fd, buf, 0, buf.size) else FdIo.read(ctx, fd, buf, 0, buf.size)
    }

    /** [fd] が開いていて、権利 [right] を持つか（errno。持てば 0） */
    private fun checkRight(fd: Int, right: Int): Int = ctx.withKernelLock {
        errno { if (table().entry(fd).rights and right == 0) fsError(Errno.BADF) }
    }

    /**
     * ストリームの読み書きの待ち方。fd に `NONBLOCK` があるか [P1Wait.NONE] なら待たない。
     * [P1Wait.UNWIND] でも、巻き戻せないとき（インスタンスを作っている途中）は `ctx.block` で待つ
     */
    private fun style(fd: Int): Style {
        if (wait == P1Wait.NONE) return Style.NONE
        val flags = ctx.withKernelLock { ctx.kernel.processes[ctx.pid]?.handles?.get(fd)?.flags }
        if (flags != null && flags and P1.FDFLAGS_NONBLOCK.toLong() != 0L) return Style.NONE
        return if (wait == P1Wait.UNWIND && suspend.canUnwind()) Style.UNWIND else Style.BLOCK
    }

    private fun table(): FdTable = FdTable(checkNotNull(ctx.kernel.processes[ctx.pid]), ctx.kernel.objects, ctx.wakeSink)

    /** カーネルロックの中で、[fd] のエントリとオブジェクトで [block] を実行する（VFS を呼ばないもの）。失敗は [FsException] のまま投げる */
    private fun <T> locked(fd: Int, block: (HandleEntry, KernelObject) -> T): T = ctx.withKernelLock {
        val t = table()
        block(t.entry(fd), t.objectOf(fd))
    }

    /**
     * カーネルロックの中で [fd] のエントリとオブジェクトを取り出し、ロックの外で [block] を実行する（VFS の操作。#52。ADR 0052）。
     * 失敗は [FsException] のまま投げる。間に fd が閉じられても、取り出したオブジェクトで最後まで行う（POSIX と同じ）
     */
    private fun <T> unlocked(fd: Int, block: (HandleEntry, KernelObject) -> T): T {
        val (entry, obj) = ctx.withKernelLock {
            val t = table()
            t.entry(fd) to t.objectOf(fd)
        }
        return block(entry, obj)
    }

    /** 位置を持つファイルでなければ `SPIPE`（ストリーム） */
    private fun file(obj: KernelObject): OpenFile = obj as? OpenFile ?: fsError(Errno.SPIPE)

    private inline fun errno(block: () -> Unit): Int = try {
        block()
        0
    } catch (e: FsException) {
        e.errno.code
    }

    /** 並びを読み（[IoVecs.load]）、頼まれたバイト数の燃料を足す（読み書きのバッファの確保より前） */
    private fun ioVecs(memory: WasmMemory, iovs: Int, iovsLen: Int): IoVecs? =
        IoVecs.load(memory, iovs, iovsLen)?.also { ctx.hostWork.add(HostFuel.bytes(it.total)) }

    /** iovec の並び。範囲を確かめた後のもの */
    private class IoVecs(private val addrs: IntArray, private val lens: IntArray, val total: Int) {
        /** [buf] の先頭 [n] バイトを、並びの順に書き込む */
        fun scatter(memory: WasmMemory, buf: ByteArray, n: Int) {
            var off = 0
            for (i in addrs.indices) {
                if (off >= n) break
                val c = minOf(lens[i], n - off)
                memory.write(addrs[i], buf, off, c)
                off += c
            }
        }

        /** 並びの中身をつなげて読む */
        fun gather(memory: WasmMemory): ByteArray {
            val buf = ByteArray(total)
            var off = 0
            for (i in addrs.indices) {
                memory.read(addrs[i], buf, off, lens[i])
                off += lens[i]
            }
            return buf
        }

        companion object {
            /**
             * 並びを読み、範囲を確かめる。範囲外なら `null`。合わせて [MAX_IO_BYTES] を超える分は切る。
             * [MAX_IOVECS] 個を超えたら、番地を見ずに `INVAL`（`poll_oneoff` と同じ順）
             */
            fun load(memory: WasmMemory, iovs: Int, iovsLen: Int): IoVecs? {
                val count = P1.u32(iovsLen.toLong())
                if (count > MAX_IOVECS) fsError(Errno.INVAL, "iovec は $MAX_IOVECS 個まで（$count）")
                if (!P1.inBounds(memory, iovs, count * P1.IOVEC_SIZE)) return null
                val addrs = ArrayList<Int>()
                val lens = ArrayList<Int>()
                var total = 0L
                for (i in 0 until count.toInt()) {
                    val at = iovs + i * P1.IOVEC_SIZE
                    val addr = memory.readI32(at)
                    val len = P1.u32(memory.readI32(at + 4).toLong())
                    if (!P1.inBounds(memory, addr, len)) return null
                    val take = minOf(len, MAX_IO_BYTES - total)
                    if (take <= 0) continue
                    addrs += addr
                    lens += take.toInt()
                    total += take
                }
                return IoVecs(addrs.toIntArray(), lens.toIntArray(), total.toInt())
            }
        }
    }

    companion object {
        /** 1回の読み書きの上限（バイト）。超える分は読み書きしない（POSIX と同じく、一部だけの読み書きになる） */
        const val MAX_IO_BYTES: Long = 64L * 1024

        /** 1回の読み書きの iovec の個数の上限（Linux の `IOV_MAX` と同じ）。超えたら `INVAL` */
        const val MAX_IOVECS: Long = 1024

        /**
         * ホストの記憶装置へ書き出した sync（`fd_sync`・`fd_datasync`、p2 の `descriptor.sync`・`sync-data`）に、
         * 基本料金（[HostFuel.CALL]）に加えて払う燃料（仮の値。確定は #251。#1226）。
         *
         * 既定の CPU は 1 tick に約 2 ms 相当の 1,000,000 燃料（1 燃料はおよそ 2 ns）なので、250,000 は約 0.5 ms 相当で、
         * SSD の fsync（0.2〜数 ms）と同じ桁にした。既定の CPU で 1 tick に 4 回、最上位（4,000,000）で 16 回までになる。
         * ホストへ書き出さないもの（`/tmp`・同梱イメージ・ディレクトリ）には引かない（ADR 1199 の項目 6）
         */
        const val SYNC_FUEL: Long = 250_000

        /**
         * [file] を書き出し、ホストの fsync をしたときだけ [SYNC_FUEL] を足す（p1 の `fd_sync` と p2 の `descriptor.sync`。#1226）。
         * fsync が失敗しても（`IO`）、ホストの仕事はしているので足す（#1268）
         */
        fun sync(ctx: ProcessContext, file: OpenFile) {
            val synced = try {
                ctx.vfs.sync(file)
            } catch (e: FsException) {
                if (e.errno == Errno.IO) ctx.hostWork.add(SYNC_FUEL)
                throw e
            }
            if (synced) ctx.hostWork.add(SYNC_FUEL)
        }

        private fun putI64(b: ByteArray, at: Int, v: Long) = P1.putI64(b, at, v)

        private fun putI32(b: ByteArray, at: Int, v: Int) = P1.putI32(b, at, v)
    }
}
