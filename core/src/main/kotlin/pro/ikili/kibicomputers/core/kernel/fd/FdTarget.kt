package pro.ikili.kibicomputers.core.kernel.fd

import pro.ikili.kibicomputers.core.kernel.obj.HandleEntry
import pro.ikili.kibicomputers.core.kernel.obj.HandleRights
import pro.ikili.kibicomputers.core.kernel.obj.KernelObject
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.OpenFile
import pro.ikili.kibicomputers.core.kernel.vfs.fsError

/**
 * ファイルの操作の対象を、ハンドルのエントリとオブジェクトから取り出す検査。p1 の `fd_*` と p2 の `descriptor.*` が共有する
 * （ADR 1183。#1220）。ファイル以外（`/dev/tty` の `Tty`、`/dev/device/<address>` の `DeviceHandle`、パイプなど）のエラーと、
 * 権利の検査との順は操作ごとに違うので、操作の種類ごとに関数を分ける。
 *
 * エントリとオブジェクトを見るだけで、VFS は呼ばない（カーネルロックの中でも外でもよい）。ディレクトリかどうかなど、
 * [OpenFile] の中の検査は `Vfs` が行う。
 */
internal object FdTarget {
    /** 位置を持つもの（`fd_seek`・`fd_tell`・`fd_allocate`・`fd_advise`・`descriptor.advise`）。ファイル以外は `SPIPE` */
    fun seekable(obj: KernelObject): OpenFile = obj as? OpenFile ?: fsError(Errno.SPIPE)

    /**
     * 位置を渡す読み書き（`fd_pread`・`fd_pwrite`、`descriptor.read`・`write`）。権利 [right]（[HandleRights]）がなければ `BADF`、
     * その後で、ファイル以外は `SPIPE`
     */
    fun positioned(entry: HandleEntry, obj: KernelObject, right: Int): OpenFile {
        if (entry.rights and right == 0) fsError(Errno.BADF)
        return seekable(obj)
    }

    /** 大きさを変えるもの（`fd_filestat_set_size`・`descriptor.set-size`）。ファイル以外は `INVAL`、その後で、書く権利がなければ `BADF` */
    fun resizable(entry: HandleEntry, obj: KernelObject): OpenFile {
        if (obj !is OpenFile) fsError(Errno.INVAL)
        if (entry.rights and HandleRights.WRITE == 0) fsError(Errno.BADF)
        return obj
    }

    /** 時刻を変えるもの（`fd_filestat_set_times`・`descriptor.set-times`）。ファイル以外は `NOTSUP`（権利は見ない） */
    fun timestamped(obj: KernelObject): OpenFile = obj as? OpenFile ?: fsError(Errno.NOTSUP)

    /** 書き出すもの（`fd_sync`・`fd_datasync`、`descriptor.sync`・`sync-data`）。ファイル以外は `INVAL`（権利は見ない） */
    fun syncable(obj: KernelObject): OpenFile = obj as? OpenFile ?: fsError(Errno.INVAL)

    /** 中身を並べるディレクトリ（`fd_readdir`・`descriptor.read-directory`）。ファイル以外は `SPIPE`、ディレクトリでなければ `NOTDIR` */
    fun directory(obj: KernelObject): OpenFile = seekable(obj).also { if (!it.isDirectory) fsError(Errno.NOTDIR) }
}
