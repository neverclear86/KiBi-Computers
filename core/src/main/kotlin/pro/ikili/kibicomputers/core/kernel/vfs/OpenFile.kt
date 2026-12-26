package pro.ikili.kibicomputers.core.kernel.vfs

import pro.ikili.kibicomputers.core.kernel.obj.HostFootprint
import pro.ikili.kibicomputers.core.kernel.obj.KernelObject
import pro.ikili.kibicomputers.core.kernel.obj.ObjectQuota
import pro.ikili.kibicomputers.core.kernel.obj.ObjectTable
import pro.ikili.kibicomputers.core.kernel.wait.WaitCondition
import pro.ikili.kibicomputers.core.kernel.wait.WakeSink

/** [Vfs.open] の指定。WASI p1 の `oflags`・`fdflags` と、読み書きの権利に当たる */
internal data class OpenOptions(
    /** 読む */
    val read: Boolean = true,
    /** 書く */
    val write: Boolean = false,
    /** 書くときは常に終わりに足す */
    val append: Boolean = false,
    /** なければ作る（`O_CREAT`） */
    val create: Boolean = false,
    /** [create] のとき、あれば `EXIST`（`O_EXCL`） */
    val exclusive: Boolean = false,
    /** 大きさを 0 にする（`O_TRUNC`。[write] がなくてもよい。読み取り専用のマウントは `ROFS`。ADR 1202） */
    val truncate: Boolean = false,
    /** ディレクトリでなければ `NOTDIR`（`O_DIRECTORY`） */
    val directory: Boolean = false,
)

/** [Vfs.seek] の起点 */
internal enum class Whence {
    /** 先頭から */
    SET,

    /** 今の位置から */
    CUR,

    /** 終わりから */
    END,
}

/**
 * 開いたファイル（POSIX の「オープンファイル記述」。保存の対象）。[pro.ikili.kibicomputers.core.kernel.obj.ObjectTable] に置き、
 * fd（ハンドル）から指す。fd を複製すると、読み書きの位置を共有する。
 *
 * ファイルシステムは参照せず、`(mountId, node)` で指す（操作は [Vfs] を通す）。マウントが外れたら、操作は `IO` になる。
 * ファイルシステムに「閉じる」を伝えないので、最後の参照が外れても特別な処理は要らない。
 */
internal class OpenFile(
    /** 属するマウントの ID（マウントの祖先の、どの FS にもないディレクトリは 0） */
    val mountId: Int,
    /** ファイルシステムの中の node（[mountId] が 0 なら 0） */
    val node: Long,
    /** 開いたときの種類 */
    val type: FileType,
    /**
     * 開いたときの VFS の絶対パス。ディレクトリの fd から辿るとき（WASI の `path_open` など）と、
     * ディレクトリの中身にマウントの位置を足すときに使う。開いた後に名前が変わっても追わない
     */
    val path: VfsPath,
    /** 読める */
    val readable: Boolean,
    /** 書ける */
    val writable: Boolean,
    /** 書くときは常に終わりに足す（開いたときの値） */
    append: Boolean,
) : KernelObject() {
    override val footprint: HostFootprint get() = HostFootprint.counted(ObjectQuota.HANDLES, VfsPath.MAX_HEAP_BYTES)

    override val pathBytes: Long get() = pathCost(path)

    /** 書くときは常に終わりに足す。開いた後に変えられる（WASI p1 の `fd_fdstat_set_flags`、POSIX の `fcntl(F_SETFL)`） */
    var append: Boolean = append
        internal set

    /**
     * 読み書きの位置（バイト）。fd から使う開いたファイルでは、カーネルロックの中でだけ読み書きする
     * （読み書きそのものは、ロックの外で位置を渡して行う。#52）。位置を進める操作は [withPositionLock] で1本ずつにする（#431）
     */
    var position: Long = 0
        internal set

    /**
     * 位置を使う fd の読み書き（`FdIo.read`・`write`、`fd_seek`）を、この開いたファイルごとに1本ずつにする（#431。ADR 0052）。
     * 「位置を読む → ロックの外で I/O → 位置を進める」の間に、同じ開いたファイルを分け合うほかのスレッド（受け継いだ fd など）が
     * 割り込んで、互いのバイトを上書きしないようにする。この開いたファイルのモニターを使う（保存する状態に実行時のものを足さないため）。
     * カーネルロックより先に取る（カーネルロックを持ったまま取らない）。待つのは、同じ開いたファイルを使うスレッドどうしだけ
     */
    internal inline fun <T> withPositionLock(block: () -> T): T = synchronized(this) { block() }

    /**
     * ファイルシステムに開いたことを知らせた（[FileSystem.retain]）。実行時だけの印で、保存しない
     * （復元した開いたファイルは知らせないまま使う。[FileSystem.tracksOpenFiles]）。`Vfs.close` は、[FileSystem.release] が戻ってから
     * 落とす（途中でスタックが尽きても真のまま残り、閉じ直せる。#901）。`release` が戻ってから落とすまでの間に呼び出しを挟まないよう、
     * setter を通さないフィールドにする（`@JvmField` がないと、別のクラスからの代入は setter の呼び出しになり、その入口で尽きうる。
     * ADR 0043「尽きうるのは関数の入口だけ」。`ProcessRuntime.consolePumpReserved` と同じ）
     */
    @Volatile
    @JvmField
    internal var retained: Boolean = false

    /** ディレクトリか */
    val isDirectory: Boolean get() = type == FileType.DIRECTORY

    /** 写し（#82）。[retained] は実行時だけなので写さない（写しでは `false`。写しの中で閉じても知らせない） */
    override fun copyForSnapshot(): KernelObject = OpenFile(mountId, node, type, path, readable, writable, append).also {
        it.position = position
    }

    // 普通のファイルは、いつでも読める・書ける（POSIX の poll と同じ）。デバイスファイルは #54 で別の型にする
    override fun canWait(condition: WaitCondition): Boolean = !isDirectory

    override fun isReady(condition: WaitCondition): Boolean = !isDirectory

    // ファイルシステムに閉じたことを知らせる（カーネルロックの中なので、Vfs が後でロックの外で知らせる。#52）
    override fun onLastClose(sink: WakeSink) {
        if (retained) sink.fileClosed(this)
    }

    companion object {
        /** [path] を開いたファイル 1 つの重さの見積もり（バイト。1 台の合計に数える分。最大は [footprint] と同じ。#1396） */
        fun pathCost(path: VfsPath): Long = HostFootprint.OBJECT_BYTES + path.heapBytes

        /** ゲストが [path] を開く前の検査。1 台で開いているパスの合計が上限を超えるなら `MFILE`（#1396）。カーネルロックの中で呼ぶ */
        @Throws(FsException::class)
        fun checkPathRoomLocked(objects: ObjectTable, path: VfsPath) {
            if (!objects.hasPathRoom(pathCost(path))) fsError(Errno.MFILE, "1 台で開いているパスの合計が上限")
        }
    }
}
