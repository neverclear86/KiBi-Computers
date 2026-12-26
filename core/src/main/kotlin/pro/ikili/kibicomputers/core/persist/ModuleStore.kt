package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus
import java.io.IOException
import java.nio.channels.ClosedByInterruptException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * 待機点保存が指すモジュールの、元のバイト列の置き場（#82、ADR 0082）。中身のハッシュ（SHA-256）で引く（content-addressed）。
 *
 * 保存データはプロセスのモジュールを元のハッシュで指し、戻すとき（#85）にここから元のバイト列を取り出して、同じ読み込み方でやり直す。
 * 書くのは、世代のファイルを書く直前だけ（#1285。今の決まりは `docs/design/persistence.md` の「モジュールを書く時機・消す時機」）。
 *
 * スレッド: どのスレッドから呼んでもよいが、[put]・[remove] を呼ぶのは書き込みのスレッド、[get] は起動用のスレッド（復元）。
 * どれもファイルの I/O をするので、メインスレッドとカーネルロックの中では呼ばない。
 */
@ApiStatus.Internal
public interface ModuleStore {
    /**
     * 元のバイト列 [bytes]（SHA-256 が [sha256]）を置く。既にあれば中身を確かめ、合わなければ書き直す。
     * [bytes] のハッシュが [sha256] と違えば [IllegalArgumentException]
     */
    public fun put(sha256: ByteArray, bytes: ByteArray): ModulePut

    /** [sha256] のモジュールの元のバイト列。ハッシュを確かめて返す。ない・合わなければ `null` */
    @Throws(IOException::class)
    public fun get(sha256: ByteArray): ByteArray?

    /** ハッシュ [hex]（16進）のモジュールのファイルの大きさ（バイト）。ない・分からなければ 0 */
    public fun sizeOf(hex: String): Long

    /**
     * ハッシュ [hex]（16進）のモジュールを消す。呼び手は、[ModulePut.ADDED] を受け取ったもので、どの世代も指していないと確かめたものだけを渡す。
     * 消した（もうない）なら `true`、消せなければ残して `false`（ログに出す）
     */
    public fun remove(hex: String): Boolean

    public companion object {
        /** 置き場がない（何も書かず、すべて「ない」。プロセスは保存できない） */
        @JvmField
        public val NONE: ModuleStore = object : ModuleStore {
            override fun put(sha256: ByteArray, bytes: ByteArray): ModulePut = ModulePut.FAILED

            override fun get(sha256: ByteArray): ByteArray? = null

            override fun sizeOf(hex: String): Long = 0

            override fun remove(hex: String): Boolean = false

            override fun toString(): String = "ModuleStore.NONE"
        }

        /** [sha256] の16進小文字（ファイル名）。32 バイトでなければ [IllegalArgumentException] */
        @JvmStatic
        public fun hex(sha256: ByteArray): String {
            require(sha256.size == 32) { "SHA-256 は 32 バイト" }
            return sha256.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        /** [bytes] の SHA-256 */
        @JvmStatic
        public fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}

/** [ModuleStore.put] の結果（#1285） */
@ApiStatus.Internal
public enum class ModulePut {
    /** 新しく置いた。置き場を開いたときにあったもの（どの世代が指しているか、まだ分からない）を書き直しただけなら [PRESENT] */
    ADDED,

    /** 前からあって、中身を確かめた（合わなければ書き直した） */
    PRESENT,

    /** 書けなかった（ログに出してある） */
    FAILED,
}

/**
 * ワールドごとのモジュールの置き場（#82）。`<root>/<SHA-256 の16進小文字>.wasm` に元のバイト列をそのまま置く。
 * 書くときは一時ファイル → fsync → `ATOMIC_MOVE`。中身を確かめたハッシュは、2 回目から I/O をしない。
 *
 * 消す道は 2 つ。このサーバーで新しく置いたものは、指す世代がなくなったときに [SaveLedger] が [remove] で消す（#1285）。
 * 作ったときに置き場にあったファイル（[sweepCandidates]）は、掃除（#564、ADR 0564）が、このセッションで [put]・[get] に来ておらず（[touched]）、
 * どの世代のファイルからも参照されていないものだけを消す（[deleteIfUnused]）。掃除が参照を読んだ後に書いた世代のモジュールは、
 * 世代の前に必ず [put] を通るので [touched] で守る。
 */
@ApiStatus.Internal
public class FileModuleStore(private val root: Path) : ModuleStore {
    /** 中身を確かめたハッシュ（16進。[put] はこれにあるときだけ書かずに戻る。種は入らない） */
    private val verified: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** このセッションで [put]・[get] に来たハッシュ（16進。掃除で消さない。#564） */
    private val touched: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 掃除が消そうとしているハッシュ（16進。[put] は、これにあるとき速い道を使わない。#564） */
    private val deleting: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 作ったときに置き場にあったファイルのハッシュ（16進。掃除の候補。#564。作った後は変えない） */
    private val seeds = LinkedHashSet<String>()

    /** 種のうち、掃除で消した・もうないと分かったハッシュ（16進。[sweepCandidates] から外す。#564） */
    private val swept: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 作った時刻（ミリ秒。これより後に更新されたファイルは掃除しない。#564） */
    private val createdMillis = System.currentTimeMillis()

    /** 置き場のファイルを変える直前に呼ぶ口（#1283。[MachineSaveStore.changeHook] と同じ）。既定は `null`（何もしない）。試験だけが使う */
    @Volatile
    internal var changeHook: StoreChangeHook? = null

    init {
        // 置き場にあるファイルの名前を種にする（中身は put・get で確かめる）
        try {
            if (Files.isDirectory(root)) {
                Files.newDirectoryStream(root).use { dir ->
                    for (p in dir) {
                        val name = p.fileName.toString()
                        if (name.endsWith(SUFFIX)) {
                            val hex = name.removeSuffix(SUFFIX)
                            if (isHexName(hex) && Files.isRegularFile(p)) seeds += hex
                        }
                    }
                }
            }
        } catch (e: IOException) {
            LOG.log(System.Logger.Level.WARNING, "モジュールの置き場 $root を読めない: $e")
        }
    }

    override fun put(sha256: ByteArray, bytes: ByteArray): ModulePut {
        val hex = ModuleStore.hex(sha256)
        // 使ったことを先に記す（掃除は「消す印 → touched を見る」の順。こちらは「touched → 消す印 → verified」の順に見る。#564）
        touched += hex
        if (hex !in deleting && hex in verified) return ModulePut.PRESENT
        require(ModuleStore.sha256(bytes).contentEquals(sha256)) { "バイト列のハッシュが $hex でない" }
        // FileChannel は、呼ぶスレッドが割り込まれると閉じて失敗する（#1267）ので、割り込みの印を外して書き直し、最後に印を戻す
        var interrupted = false
        try {
            while (true) {
                try {
                    return write(hex, sha256, bytes)
                } catch (e: ClosedByInterruptException) {
                    Thread.interrupted()
                    interrupted = true
                }
            }
        } catch (e: IOException) {
            LOG.log(System.Logger.Level.WARNING, "モジュール $hex を置き場 $root に書けない（これを指す世代も書かない）: $e")
            return ModulePut.FAILED
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /** [put] の書き込み 1 回分。割り込まれたら [ClosedByInterruptException]（一時ファイルは消してある） */
    @Throws(IOException::class)
    private fun write(hex: String, sha256: ByteArray, bytes: ByteArray): ModulePut = synchronized(lockFor(hex)) { writeLocked(hex, sha256, bytes) }

    /** [write] の本体（ハッシュの錠の中） */
    @Throws(IOException::class)
    private fun writeLocked(hex: String, sha256: ByteArray, bytes: ByteArray): ModulePut {
        val file = root.resolve(hex + SUFFIX)
        // 消すのもこの錠の中なので、ここでは消えた後の状態を見る
        val exists = Files.isRegularFile(file)
        if (exists && hex in verified) return ModulePut.PRESENT
        // 既にあって中身が合えば書かない（合わなければ書き直す）
        if (exists && ModuleStore.sha256(Files.readAllBytes(file)).contentEquals(sha256)) {
            verified += hex
            return ModulePut.PRESENT
        }
        val hook = changeHook
        StoreFiles.createDirectories(root, hook)
        val tmp = StoreFiles.createTemp(root, "$hex.", hook)
        try {
            StoreFiles.writeTemp(tmp, bytes, hook)
            try {
                StoreFiles.renameAtomically(tmp, file, hook)
            } catch (e: AtomicMoveNotSupportedException) {
                StoreFiles.rename(tmp, file, hook)
            }
        } finally {
            StoreFiles.deleteIfExists(tmp, hook)
        }
        verified += hex
        // 開いたときにあったものは、まだ読んでいない世代が指しているかもしれないので、「新しく置いた」にしない（掃除だけが消す）
        return if (exists || (hex in seeds && hex !in swept)) ModulePut.PRESENT else ModulePut.ADDED
    }

    override fun sizeOf(hex: String): Long = try {
        Files.size(root.resolve(hex + SUFFIX))
    } catch (_: IOException) {
        0
    }

    @Throws(IOException::class)
    override fun get(sha256: ByteArray): ByteArray? {
        val hex = ModuleStore.hex(sha256)
        touched += hex
        val file = root.resolve(hex + SUFFIX)
        if (!Files.isRegularFile(file)) {
            verified -= hex
            return null
        }
        val bytes = Files.readAllBytes(file)
        if (!ModuleStore.sha256(bytes).contentEquals(sha256)) {
            verified -= hex
            return null
        }
        verified += hex
        return bytes
    }

    override fun remove(hex: String): Boolean {
        deleting += hex
        try {
            synchronized(lockFor(hex)) {
                verified -= hex
                StoreFiles.deleteIfExists(root.resolve(hex + SUFFIX), changeHook)
                return true
            }
        } catch (e: IOException) {
            LOG.log(System.Logger.Level.WARNING, "モジュール $hex を置き場 $root から消せない（次の起動の掃除に任せる）: $e")
            return false
        } finally {
            deleting -= hex
        }
    }

    /**
     * 掃除の候補（作ったときに置き場にあったファイルのハッシュ。16進。#564）。前の掃除で消した・もうないと分かったもの（[deleteIfUnused]）は外す
     * （同じサーバーで2回目の掃除の数を実態に合わせる）
     */
    public fun sweepCandidates(): List<String> = seeds.filter { it !in swept }

    /** このセッションで [put]・[get] に来たか（#564。テスト・掃除の数え口） */
    public fun isTouched(hex: String): Boolean = hex in touched

    /**
     * どの世代のファイルからも参照されていないと分かったハッシュ [hex] のファイルを消す（#564。書き込みのスレッドから呼ぶ）。
     * このセッションで使った（[touched]）・作った後に更新された・ないなら消さない。消したらそのバイト数、消さなければ -1。
     *
     * 順: 消す印を立てる → [touched] を見る → ハッシュの錠の中で [touched] を見直し、集合から外してファイルを消す → 印を外す。
     * [put] は「[touched] に入れる → 印を見る → [verified] を見る」の順なので、どちらかが必ず相手を見る（[put] は錠の中の遅い道で書き直す）
     */
    public fun deleteIfUnused(hex: String): Long {
        if (!isHexName(hex)) return -1
        deleting += hex
        try {
            if (hex in touched) return -1
            synchronized(lockFor(hex)) {
                if (hex in touched) return -1
                val file = root.resolve(hex + SUFFIX)
                return try {
                    if (!Files.isRegularFile(file)) {
                        // ないと確かめられたら、次の掃除の候補から外す（確かめられないだけなら残す）
                        if (Files.notExists(file)) swept += hex
                        return -1
                    }
                    if (Files.getLastModifiedTime(file).toMillis() > createdMillis) return -1
                    val size = Files.size(file)
                    verified -= hex
                    if (!StoreFiles.deleteIfExists(file, changeHook)) throw NoSuchFileException("$file")
                    swept += hex
                    size
                } catch (e: IOException) {
                    LOG.log(System.Logger.Level.WARNING, "モジュール $hex を置き場 $root から消せない: $e")
                    -1
                }
            }
        } finally {
            deleting -= hex
        }
    }

    /**
     * 置き場に残った一時ファイル（`*.tmp`。[put] の途中で落ちたもの）のうち、作ったときより前のものを消す（#564。書き込みのスレッドから呼ぶ）。
     * 消した数
     */
    public fun deleteStaleTemps(): Int {
        var count = 0
        try {
            if (!Files.isDirectory(root)) return 0
            Files.newDirectoryStream(root, "*.tmp").use { stream ->
                for (path in stream) {
                    try {
                        if (!Files.isRegularFile(path) || Files.getLastModifiedTime(path).toMillis() >= createdMillis) continue
                        if (StoreFiles.deleteIfExists(path, changeHook)) count++
                    } catch (e: IOException) {
                        LOG.log(System.Logger.Level.WARNING, "置き場の一時ファイル $path を消せない: $e")
                    }
                }
            }
        } catch (e: IOException) {
            LOG.log(System.Logger.Level.WARNING, "置き場 $root の一時ファイルを読めない: $e")
        } catch (e: RuntimeException) {
            // DirectoryIteratorException（反復中の IOException）・SecurityException など。結果が返らないと掃除が終わらない
            LOG.log(System.Logger.Level.WARNING, "置き場 $root の一時ファイルを読めない: $e")
        }
        return count
    }

    override fun toString(): String = "FileModuleStore($root)"

    private fun lockFor(hex: String): Any = locks.computeIfAbsent(hex) { Any() }

    private val locks = ConcurrentHashMap<String, Any>()

    private companion object {
        const val SUFFIX = ".wasm"
        val LOG: System.Logger = System.getLogger("kibicomputers.persist")

        fun isHexName(s: String): Boolean = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }
    }
}
