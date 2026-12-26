package pro.ikili.kibicomputers.core.kernel.fd

import pro.ikili.kibicomputers.core.device.DeviceHandle
import pro.ikili.kibicomputers.core.kernel.io.Pipes
import pro.ikili.kibicomputers.core.kernel.obj.HandleEntry
import pro.ikili.kibicomputers.core.kernel.obj.HandleRights
import pro.ikili.kibicomputers.core.kernel.obj.KernelObject
import pro.ikili.kibicomputers.core.kernel.obj.ObjectTable
import pro.ikili.kibicomputers.core.kernel.process.Process
import pro.ikili.kibicomputers.core.kernel.process.ProcessObject
import pro.ikili.kibicomputers.core.kernel.tty.Tty
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.OpenFile
import pro.ikili.kibicomputers.core.kernel.vfs.SpecialFile
import pro.ikili.kibicomputers.core.kernel.vfs.Vfs
import pro.ikili.kibicomputers.core.kernel.vfs.fsError
import pro.ikili.kibicomputers.core.kernel.wait.WakeSink

/** 標準入力の fd */
internal const val STDIN: Int = 0

/** 標準出力の fd */
internal const val STDOUT: Int = 1

/** 標準エラー出力の fd */
internal const val STDERR: Int = 2

/**
 * プロセスのファイルディスクリプタ表（[Process.handles]）の操作。p1・p2・p3 のどの ABI 層もこれを通す。
 *
 * fd はオブジェクト表（[ObjectTable]）の参照を1つ持つ。fd を閉じると参照を返し、最後の参照なら `onLastClose` が呼ばれる。
 * 複製（[dup]・[dup2]）は同じオブジェクトを指すので、`OpenFile` の位置やストリームの中身を共有する。
 * 失敗は `FsException`（`BADF`・`MFILE`）。表を変えずに失敗する。
 *
 * カーネルロックの中で使う。状態を持たないので、使うたびに作ってよい。
 */
internal class FdTable(
    private val process: Process,
    private val objects: ObjectTable,
    private val sink: WakeSink,
) {
    private val handles get() = process.handles

    /** 開いている fd の数 */
    val size: Int get() = handles.size

    /** 空き番号がない（[open]・[install] が `MFILE` になる） */
    val isFull: Boolean get() = handles.isFull

    /** [fd] のエントリ。開いていなければ `BADF` */
    fun entry(fd: Int): HandleEntry = handles[fd] ?: fsError(Errno.BADF, "fd $fd は開いていない")

    /** [fd] が指すオブジェクト。開いていなければ `BADF` */
    fun objectOf(fd: Int): KernelObject {
        val e = entry(fd)
        return checkNotNull(objects[e.objectId]) { "fd $fd が指すオブジェクト ${e.objectId} がない（pid ${process.pid}）" }
    }

    /** 開いている fd と、そのエントリ（番号の順） */
    fun entries(): Map<Int, HandleEntry> = handles.entries()

    /**
     * 参照を1つ受け取り、いちばん小さい空き番号に入れて返す。
     * 満杯なら `MFILE`（参照は呼び出し側に残る。閉じるのは呼び出し側）
     */
    fun install(objectId: Int, rights: Int = HandleRights.ALL, flags: Long = 0): Int {
        requireNotNull(objects[objectId]) { "オブジェクト $objectId がない" }
        val fd = handles.insert(HandleEntry(objectId, flags, rights))
        if (fd < 0) fsError(Errno.MFILE, "fd の数が上限（${handles.limit}）")
        return fd
    }

    /** [obj] をオブジェクト表に足し、いちばん小さい空き番号に入れて返す。満杯なら、表に足さずに `MFILE` */
    fun open(obj: KernelObject, rights: Int = HandleRights.ALL, flags: Long = 0): Int {
        if (handles.isFull) fsError(Errno.MFILE, "fd の数が上限（${handles.limit}）")
        val id = objects.add(obj)
        return install(id, rights, flags)
    }

    /**
     * [Vfs.open] で開いた [file] を、いちばん小さい空き番号に入れて返す（パスを開く ABI 層の `path_open` などが使う）。
     * 差し替え先のあるファイル（[Vfs.specialLocked]。ADR 0054）なら、[file] は入れずに、次のものを [rights] で指す
     * （`/dev` はファイルシステムに開いたことを知らせないので、[file] は捨ててよい。閉じるのは呼び出し側）。
     *
     * - 制御端末（`/dev/tty`。#485）: 端末 [terminalId]（`Tty`）の参照を1つ増やす。端末がなければ（[terminalId] が 0）`NXIO`
     * - デバイス（`/dev/device/<address>`。#54）: 新しい [DeviceHandle]（`kibi:device` で開いたものと同じ形。種類は今つないでいるもの）。
     *   開く途中でデバイスが外れていたら `NOENT`
     *
     * 満杯なら `MFILE`（[file] は表に足さない。閉じるのは呼び出し側）
     */
    fun openFile(file: OpenFile, vfs: Vfs, terminalId: Int, rights: Int, flags: Long = 0): Int {
        if (handles.isFull) fsError(Errno.MFILE, "fd の数が上限（${handles.limit}）")
        return install(openObject(file, vfs, objects, terminalId), rights, flags)
    }

    companion object {
        /**
         * [Vfs.open] で開いた [file] を、fd 表に入れずにオブジェクト表に置き、参照を 1 つ持ったオブジェクトID を返す
         * （[openFile] の差し替えの中身。p2 の descriptor も同じ口を通る。#267、ADR 0054）。差し替え先のあるファイルなら [file] は
         * 置かない（閉じるのは呼び出し側）。制御端末がなければ `NXIO`、デバイスが外れていれば `NOENT`
         */
        fun openObject(file: OpenFile, vfs: Vfs, objects: ObjectTable, terminalId: Int): Int = when (val special = vfs.specialLocked(file)) {
            null -> objects.add(file)
            SpecialFile.Terminal -> {
                if (terminalId == 0 || objects[terminalId] !is Tty) fsError(Errno.NXIO, "制御端末がない")
                objects.retain(terminalId)
                terminalId
            }
            is SpecialFile.Device -> objects.add(DeviceHandle(special.address, special.kind))
            SpecialFile.Detached -> fsError(Errno.NOENT, "デバイスが外れた")
        }
    }

    /**
     * 容量 [capacity] のパイプを作り、読む端（`READ`）と書く端（`WRITE`）を小さい空き番号から順に入れて返す（`pipe`。#59）。
     * 空き番号が2つないか、1 台のパイプが上限（[Pipes.create]）なら、何も作らずに `MFILE`
     */
    fun pipe(capacity: Int = Pipes.DEFAULT_CAPACITY): PipeFds {
        if (handles.limit - handles.size < 2) fsError(Errno.MFILE, "fd の数が上限（${handles.limit}）")
        val ids = Pipes.create(objects, capacity)
        val read = install(ids.read, HandleRights.READ)
        val write = install(ids.write, HandleRights.WRITE)
        return PipeFds(read, write)
    }

    /** [fd] を、いちばん小さい空き番号に複製する（`dup`）。権利とフラグも写す */
    fun dup(fd: Int): Int {
        val e = entry(fd)
        if (handles.isFull) fsError(Errno.MFILE, "fd の数が上限（${handles.limit}）")
        objects.retain(e.objectId)
        return handles.insert(e)
    }

    /**
     * [from] を [to] に複製する（`dup2`）。[to] が開いていれば閉じてから。同じ番号なら、開いているか確かめるだけ。
     * [to] が範囲外（負、上限以上）なら `BADF`
     */
    fun dup2(from: Int, to: Int): Int {
        val e = entry(from)
        if (from == to) return to
        checkRange(to)
        objects.retain(e.objectId)
        val old = handles[to]
        handles.insertAt(to, e)
        if (old != null) releaseRemoved(old)
        return to
    }

    /**
     * [from] を、開いている [to] へ移す（WASI p1 の `fd_renumber`）。[to] は閉じてから置き換え、[from] は閉じる。
     * 同じ番号なら、開いているか確かめるだけ。どちらかが開いていなければ（範囲外も）`BADF` で、表は変えない（ADR 1202。
     * [dup2] は閉じた番号へも複製できる）
     */
    fun renumber(from: Int, to: Int) {
        val e = entry(from)
        if (from == to) return
        val old = entry(to)
        handles.remove(from)
        handles.insertAt(to, e)
        releaseRemoved(old)
    }

    /** [fd] のフラグ（[HandleEntry.flags]。意味は ABI 層が決める）を [flags] にする。参照の数は変えない。開いていなければ `BADF` */
    fun setFlags(fd: Int, flags: Long) {
        val e = entry(fd)
        handles.insertAt(fd, e.copy(flags = flags))
    }

    /** [fd] を閉じる。開いていなければ `BADF` */
    fun close(fd: Int) {
        val e = handles.remove(fd) ?: fsError(Errno.BADF, "fd $fd は開いていない")
        releaseRemoved(e)
    }

    /**
     * 表から外した [e] の参照を返す。子のハンドル（[ProcessObject]）なら、その前に [WakeSink.processHandleClosed] で知らせる
     * （閉じ方に依らず、親が最後のハンドルを閉じたら子を付け替える。#74、ADR 0074）
     */
    private fun releaseRemoved(e: HandleEntry) {
        val obj = objects[e.objectId]
        if (obj is ProcessObject) sink.processHandleClosed(process, obj)
        objects.release(e.objectId, sink)
    }

    /** すべての fd を閉じる（プロセスの終わり。子のハンドルは知らせない: 続く `onFinishedLocked` がすべての子を付け替える） */
    fun closeAll() {
        for ((fd, e) in handles.entries()) {
            handles.remove(fd)
            objects.release(e.objectId, sink)
        }
    }

    /** [fd] に [entry] を入れる（参照を1つ増やす）。プロセスを作るときの標準入出力の割り当て用。[fd] は空いていること */
    internal fun installAt(fd: Int, entry: HandleEntry) {
        check(handles[fd] == null) { "fd $fd は使われている" }
        requireNotNull(objects[entry.objectId]) { "オブジェクト ${entry.objectId} がない" }
        objects.retain(entry.objectId)
        handles.insertAt(fd, entry)
    }

    private fun checkRange(fd: Int) {
        if (fd < 0 || fd >= handles.limit) fsError(Errno.BADF, "fd $fd は範囲外（上限 ${handles.limit}）")
    }
}

/** [FdTable.pipe] で開いたパイプの fd（[read] は読む端、[write] は書く端） */
internal data class PipeFds(val read: Int, val write: Int)
