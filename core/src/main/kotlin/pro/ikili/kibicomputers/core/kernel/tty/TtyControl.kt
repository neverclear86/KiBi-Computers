package pro.ikili.kibicomputers.core.kernel.tty

import pro.ikili.kibicomputers.core.kernel.fd.FdTable
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.kernel.vfs.fsError

/**
 * fd を通した TTY の操作（ABI 層が使う。#60、ADR 0060）。カーネルロックは自分で取る。
 *
 * fd が開いていなければ `BADF`、TTY でなければ `NOTTY`。fd の権利（読み・書き）は問わない（termios と同じ）。
 * WASM への見せ方（`kibi:io/tty` の WIT と p1 向け import）は #427（ADR 0427）。
 */
internal object TtyControl {
    /** fd [fd] が TTY を指すか（開いていなければ `false`） */
    fun isTty(ctx: ProcessContext, fd: Int): Boolean = ctx.withKernelLock {
        try {
            table(ctx).objectOf(fd) is Tty
        } catch (e: FsException) {
            false
        }
    }

    /** モード */
    @Throws(FsException::class)
    fun mode(ctx: ProcessContext, fd: Int): TtyMode = withTty(ctx, fd) { it.mode }

    /** モードを変える。前景グループの者でなく、前景が空でもなければ `PERM`（#1277） */
    @Throws(FsException::class)
    fun setMode(ctx: ProcessContext, fd: Int, mode: TtyMode): Unit = withTty(ctx, fd) {
        if (!ctx.kernel.mayUseTerminal(ctx.pid, it)) fsError(Errno.PERM, "前景グループでない")
        it.setMode(mode, ctx.wakeSink)
    }

    /** 画面の大きさ */
    @Throws(FsException::class)
    fun size(ctx: ProcessContext, fd: Int): TtySize = withTty(ctx, fd) { it.size }

    /** 画面の大きさが変わった回数（前に覚えた値と比べて、変わったことを知る） */
    @Throws(FsException::class)
    fun sizeGeneration(ctx: ProcessContext, fd: Int): Long = withTty(ctx, fd) { it.sizeGeneration }

    /** 画面の大きさと世代を、1回のロックで読む（#427） */
    @Throws(FsException::class)
    fun sizeInfo(ctx: ProcessContext, fd: Int): TtySizeInfo = withTty(ctx, fd) { TtySizeInfo(it.size, it.sizeGeneration) }

    /** 前景をグループ [group] にする（0 = 空にする。負は `INVAL`）。前景でない者も呼べ、グループに誰かいるかは確かめない */
    @Throws(FsException::class)
    fun setForeground(ctx: ProcessContext, fd: Int, group: Int) {
        if (group < 0) fsError(Errno.INVAL, "グループの番号は 0 以上")
        withTty(ctx, fd) { ctx.kernel.setForeground(it, group, ctx.wakeSink) }
    }

    /** 前景グループの番号（0 = 空。入れてあるグループに誰もいないときも 0） */
    @Throws(FsException::class)
    fun foreground(ctx: ProcessContext, fd: Int): Int = withTty(ctx, fd) { ctx.kernel.foregroundOf(it) }

    private fun table(ctx: ProcessContext): FdTable {
        val process = checkNotNull(ctx.kernel.processes[ctx.pid]) { "プロセス ${ctx.pid} がない" }
        return FdTable(process, ctx.kernel.objects, ctx.wakeSink)
    }

    private inline fun <T> withTty(ctx: ProcessContext, fd: Int, crossinline block: (Tty) -> T): T = ctx.withKernelLock {
        val tty = table(ctx).objectOf(fd) as? Tty ?: fsError(Errno.NOTTY, "fd $fd は TTY ではない")
        block(tty)
    }
}
