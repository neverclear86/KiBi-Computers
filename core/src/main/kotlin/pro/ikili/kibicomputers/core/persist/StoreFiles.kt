package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** 置き場のファイルの変更の種類（[StoreChangeHook]） */
@ApiStatus.Internal
public enum class StoreChange {
    /** ディレクトリを作る */
    CREATE_DIRECTORY,

    /** 空の一時ファイルを作る（モジュールの置き場だけ。名前は作るまで決まらないので、パスは置き場のディレクトリ） */
    CREATE_TEMP,

    /** 一時ファイルに書いて fsync する（なければ作る） */
    WRITE_TEMP,

    /** 一時ファイルを置き換え先に移す（パスは置き換え先） */
    RENAME,

    /** ファイルかディレクトリを消す */
    DELETE,
}

/**
 * 置き場のファイルを変える直前に、変えるスレッドで呼ぶ口（#1264・#1283）。保存の手順の途中で落ちる位置を決める・写しを取る・書き込みを失敗させる
 * 試験だけが使う（既定は `null` で、何もしない）。変えるものがないとき（ディレクトリがもうある・消すファイルがない）は呼ばない。
 *
 * モジュールの置き場では、ハッシュの錠の中のプロセスのスレッドから呼ぶことがある
 */
@ApiStatus.Internal
public fun interface StoreChangeHook {
    /** これから [path] を [change] で変える。[IOException] を投げると、その変更が失敗したのと同じに扱う */
    @Throws(IOException::class)
    public fun beforeChange(change: StoreChange, path: Path)
}

/**
 * 置き場（[MachineSaveStore]・[FileModuleStore]）がファイルを変える呼び出しを、全部ここに集める（#1283）。
 * どれも変える直前に [StoreChangeHook] を呼ぶ。`persist` のほかのファイルから直に変えると、`StoreFilesTest` が落とす。
 * 口を渡し忘れないよう、引数の既定値は付けない
 */
internal object StoreFiles {
    /** [dir] と、ない親を作る */
    @Throws(IOException::class)
    fun createDirectories(dir: Path, hook: StoreChangeHook?) {
        if (hook != null && !Files.isDirectory(dir)) hook.beforeChange(StoreChange.CREATE_DIRECTORY, dir)
        Files.createDirectories(dir)
    }

    /** [dir] に、重ならない名前（[prefix] で始まり `.tmp` で終わる）の空の一時ファイルを作る */
    @Throws(IOException::class)
    fun createTemp(dir: Path, prefix: String, hook: StoreChangeHook?): Path {
        hook?.beforeChange(StoreChange.CREATE_TEMP, dir)
        return Files.createTempFile(dir, prefix, ".tmp")
    }

    /** [tmp] を [bytes] にして fsync する（なければ作る） */
    @Throws(IOException::class)
    fun writeTemp(tmp: Path, bytes: ByteArray, hook: StoreChangeHook?) {
        hook?.beforeChange(StoreChange.WRITE_TEMP, tmp)
        FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) ch.write(buf)
            ch.force(true)
        }
    }

    /** [tmp] を [file] に不可分に置き換える */
    @Throws(IOException::class)
    fun renameAtomically(tmp: Path, file: Path, hook: StoreChangeHook?) {
        hook?.beforeChange(StoreChange.RENAME, file)
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    /** [tmp] を [file] に移す（[renameAtomically] ができないファイルシステムでの退避） */
    @Throws(IOException::class)
    fun rename(tmp: Path, file: Path, hook: StoreChangeHook?) {
        hook?.beforeChange(StoreChange.RENAME, file)
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
    }

    /** [path] があれば消す。消したら `true` */
    @Throws(IOException::class)
    fun deleteIfExists(path: Path, hook: StoreChangeHook?): Boolean {
        if (hook != null && Files.exists(path, LinkOption.NOFOLLOW_LINKS)) hook.beforeChange(StoreChange.DELETE, path)
        return Files.deleteIfExists(path)
    }

    /**
     * [bytes] を `<file>.tmp` に書いて fsync し、`ATOMIC_MOVE` で [file] に置き換える（#81）。
     * 親のディレクトリがなければ作る。失敗したら tmp を消して [IOException]
     */
    @Throws(IOException::class)
    fun writeAtomically(file: Path, bytes: ByteArray, hook: StoreChangeHook?) {
        file.parent?.let { createDirectories(it, hook) }
        val tmp = file.resolveSibling(file.fileName.toString() + ".tmp")
        try {
            writeTemp(tmp, bytes, hook)
            try {
                renameAtomically(tmp, file, hook)
            } catch (e: AtomicMoveNotSupportedException) {
                throw IOException("rename を不可分にできない: $file", e)
            }
        } catch (e: IOException) {
            try {
                deleteIfExists(tmp, hook)
            } catch (_: IOException) {
            }
            throw e
        }
    }

    /**
     * [dir] の中の `*.tmp`（書き込みの途中で落ちて残った一時ファイル）を消す（#84 の規則 8）。ディレクトリがなければ何もしない。
     * 世代のファイル・`owner.bin` は消さない
     */
    @Throws(IOException::class)
    fun deleteStaleTemps(dir: Path, hook: StoreChangeHook?) {
        if (!Files.isDirectory(dir)) return
        Files.newDirectoryStream(dir, "*.tmp").use { stream ->
            for (path in stream) {
                if (Files.isRegularFile(path)) deleteIfExists(path, hook)
            }
        }
    }
}
