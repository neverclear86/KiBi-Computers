package pro.ikili.kibicomputers.core.kernel.vfs

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.persist.DiskSpace
import pro.ikili.kibicomputers.core.persist.DiskSpaceGuard
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** ホストのディレクトリのディスク（#52。ADR 0052） */
class DiskFileSystemTest {
    @TempDir
    lateinit var dir: Path

    private val opened = ArrayList<DiskFileSystem>()

    private fun disk(
        name: String = "disk",
        quota: DiskQuota = DiskQuota(),
        budget: HostFileBudget = HostFileBudget(8, 16, AtomicInteger()),
    ): DiskFileSystem = DiskFileSystem.open(dir.resolve(name), quota, budget = budget).also { opened += it }

    /** テストで作ったジャンクション。`@TempDir` の後始末がジャンクションの先へ潜らないよう、先にリンクだけを消す */
    private val junctions = ArrayList<Path>()

    @AfterEach
    fun closeAll() {
        for (fs in opened) fs.retire()
        // ジャンクションの削除（RemoveDirectory）はリンクだけを消し、先は消さない
        for (j in junctions.asReversed()) Files.deleteIfExists(j)
    }

    /**
     * Windows のジャンクション [link] → [target] を作る（#1225。`mklink /J` は管理者権限が要らない）。
     * 作れないホスト（Windows 以外など）では飛ばす。[target] は `@TempDir` の中にする
     */
    private fun junction(link: Path, target: Path) {
        val made = System.getProperty("os.name").startsWith("Windows") && runCatching {
            val proc = ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectErrorStream(true)
                .start()
            proc.inputStream.readAllBytes()
            proc.waitFor(30, TimeUnit.SECONDS) && proc.exitValue() == 0
        }.getOrDefault(false)
        if (made) junctions.add(link)
        val attrs = if (made) Files.readAttributes(link, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) else null
        assumeTrue(attrs != null && attrs.isDirectory && attrs.isOther, "ジャンクションを作れるホストだけ")
    }

    private fun p(s: String) = VfsPath.parse(s)

    private fun errno(errno: Errno, block: () -> Unit) {
        val e = assertThrows<FsException> { block() }
        assertEquals(errno, e.errno, e.message)
    }

    private fun FileSystem.writeAll(path: String, text: String): Long {
        val node = try {
            stat(p(path)).node
        } catch (e: FsException) {
            createFile(p(path))
        }
        setSize(node, 0)
        val bytes = text.toByteArray()
        assertEquals(bytes.size, write(node, 0, bytes, 0, bytes.size))
        return node
    }

    private fun FileSystem.readAll(node: Long): String {
        val buf = ByteArray(statNode(node).size.toInt())
        val n = read(node, 0, buf, 0, buf.size)
        return String(buf, 0, n)
    }

    @Test
    fun `書いたものはすぐホストに見え、外で書いたものもすぐ見える`() {
        val fs = disk()
        fs.createDirectory(p("/a"))
        val node = fs.writeAll("/a/f.txt", "hello")
        assertEquals("hello", Files.readString(dir.resolve("disk/a/f.txt")))
        Files.writeString(dir.resolve("disk/a/f.txt"), "outside!")
        assertEquals("outside!", fs.readAll(node))
        Files.writeString(dir.resolve("disk/a/new.txt"), "x")
        assertEquals(listOf("f.txt", "new.txt"), fs.readDirectory(fs.stat(p("/a")).node).map { it.name })
        // 管理用のファイルを作らない
        Files.list(dir.resolve("disk")).use { s -> assertEquals(listOf("a"), s.map { it.fileName.toString() }.toList()) }
    }

    @Test
    fun `開いたままでも外での書き換えが見え、外で消すとSTALE`() {
        val fs = disk()
        val node = fs.writeAll("/f", "one")
        fs.retain(node, writable = true)
        assertEquals(1, fs.openHandles)
        Files.writeString(dir.resolve("disk/f"), "two")
        assertEquals("two", fs.readAll(node))
        fs.release(node)
        assertEquals(0, fs.openHandles)
        Files.delete(dir.resolve("disk/f"))
        errno(Errno.STALE) { fs.statNode(node) }
        errno(Errno.STALE) { fs.read(node, 0, ByteArray(1), 0, 1) }
    }

    @Test
    fun `開いたままのファイルを外で消す・置き換えることができる`() {
        // Windows でも、開いたままのファイルは削除の共有付きで開くので、外のエディタの保存（置き換え）と削除が通る
        val fs = disk()
        val node = fs.writeAll("/f", "one")
        fs.retain(node, writable = false)
        val tmp = dir.resolve("disk/f.tmp")
        Files.writeString(tmp, "replaced")
        Files.move(tmp, dir.resolve("disk/f"), StandardCopyOption.REPLACE_EXISTING)
        assertEquals("replaced", fs.readAll(fs.stat(p("/f")).node))
        fs.release(node)
        val other = fs.writeAll("/g", "g")
        fs.retain(other, writable = true)
        Files.delete(dir.resolve("disk/g"))
        assertFalse(Files.exists(dir.resolve("disk/g")))
        fs.release(other)
    }

    @Test
    fun `ゲームの中で開いたままのファイルを消し、名前を変えられる`() {
        val fs = disk()
        val a = fs.writeAll("/a", "a")
        val b = fs.writeAll("/b", "b")
        fs.retain(a, writable = true)
        fs.retain(b, writable = true)
        fs.removeFile(p("/a"))
        assertFalse(Files.exists(dir.resolve("disk/a")))
        errno(Errno.STALE) { fs.statNode(a) }
        fs.rename(p("/b"), p("/c"))
        assertEquals(b, fs.stat(p("/c")).node, "名前を変えても node は変わらない")
        assertEquals("b", fs.readAll(b))
        assertEquals(p("/c"), fs.pathOf(b))
        fs.release(a)
        fs.release(b)
        assertEquals(0, fs.openHandles)
    }

    @Test
    fun `ディレクトリの名前を変えると下のnodeも付け替わる`() {
        val fs = disk()
        fs.createDirectory(p("/d"))
        val f = fs.writeAll("/d/f", "x")
        fs.rename(p("/d"), p("/e"))
        assertEquals(p("/e/f"), fs.pathOf(f))
        assertEquals(f, fs.stat(p("/e/f")).node)
        errno(Errno.NOENT) { fs.stat(p("/d/f")) }
        // 置き換え: 空のディレクトリへは置き換えられ、ファイルとディレクトリは置き換えられない
        fs.createDirectory(p("/empty"))
        fs.createDirectory(p("/full"))
        fs.writeAll("/full/x", "1")
        errno(Errno.NOTEMPTY) { fs.rename(p("/e"), p("/full")) }
        errno(Errno.ISDIR) { fs.rename(p("/full/x"), p("/empty")) }
        errno(Errno.NOTDIR) { fs.rename(p("/empty"), p("/full/x")) }
        errno(Errno.NOTDIR) { fs.rename(p("/full/x"), p("/y"), requireDirectory = true) }
        fs.rename(p("/e"), p("/empty"))
        assertEquals("x", fs.readAll(fs.stat(p("/empty/f")).node))
    }

    @Test
    fun `Windowsで使えない名前はどのOSでもINVALで、引くとNOENT`() {
        val fs = disk()
        for (name in listOf("CON", "nul", "Com1", "LPT9.txt", "aux .log", "a<b", "a:b", "a\"b", "a\\b", "a|b", "a?b", "a*b", "a\u0001", "end.", "end ")) {
            errno(Errno.INVAL) { fs.createFile(p("/").child(name)) }
            errno(Errno.INVAL) { fs.createDirectory(p("/").child(name)) }
            errno(Errno.NOENT) { fs.stat(p("/").child(name)) }
        }
        fs.writeAll("/ok", "1")
        errno(Errno.INVAL) { fs.rename(p("/ok"), p("/PRN")) }
        assertTrue(DiskNames.isValid("console"))
        assertTrue(DiskNames.isValid("COM10"))
    }

    @Test
    fun `大文字小文字だけ違う名前は同じ名前`() {
        val fs = disk()
        val node = fs.writeAll("/foo", "x")
        errno(Errno.EXIST) { fs.createFile(p("/FOO")) }
        errno(Errno.EXIST) { fs.createDirectory(p("/Foo")) }
        assertEquals(node, fs.stat(p("/FOO")).node)
        // 大文字小文字だけの名前の変更
        fs.rename(p("/foo"), p("/Foo"))
        assertEquals(listOf("Foo"), fs.readDirectory(DiskFileSystem.ROOT_NODE).map { it.name })
        Files.list(dir.resolve("disk")).use { s -> assertEquals(listOf("Foo"), s.map { it.fileName.toString() }.toList()) }
        assertEquals(node, fs.stat(p("/foo")).node)
    }

    @Test
    fun `大文字小文字だけ違う名前が外から2つ置かれたら、名前の順で先のものだけ見える`() {
        val d = Files.createDirectories(dir.resolve("disk"))
        Files.writeString(d.resolve("a"), "lower")
        val upper = d.resolve("A")
        assumeTrue(runCatching { Files.writeString(upper, "upper") }.isSuccess && Files.list(d).use { it.count() } == 2L, "大文字小文字を区別するホストだけ")
        val fs = disk()
        assertEquals(listOf("A"), fs.readDirectory(DiskFileSystem.ROOT_NODE).map { it.name })
    }

    @Test
    fun `外から置かれた使えない名前は一覧に出ない`() {
        val d = Files.createDirectories(dir.resolve("disk"))
        Files.writeString(d.resolve("ok.txt"), "1")
        assumeTrue(runCatching { Files.writeString(d.resolve("bad:name"), "1") }.isSuccess, "その名前を作れるホストだけ")
        val fs = disk()
        assertEquals(listOf("ok.txt"), fs.readDirectory(DiskFileSystem.ROOT_NODE).map { it.name })
    }

    @Test
    fun `シンボリックリンクは見せず、辿って外へ出られない`() {
        val outside = Files.createDirectories(dir.resolve("outside"))
        Files.writeString(outside.resolve("secret"), "s")
        val d = Files.createDirectories(dir.resolve("disk"))
        assumeTrue(runCatching { Files.createSymbolicLink(d.resolve("link"), outside) }.isSuccess, "シンボリックリンクを作れるホストだけ")
        val fs = disk()
        assertTrue(fs.readDirectory(DiskFileSystem.ROOT_NODE).isEmpty())
        errno(Errno.NOENT) { fs.stat(p("/link")) }
        errno(Errno.NOENT) { fs.stat(p("/link/secret")) }
    }

    /** 与えた種別だけを返す属性（ジャンクションのように `isDirectory` と `isOther` が両方真のものを、どのホストでも作る） */
    private fun attrs(
        regular: Boolean = false,
        directory: Boolean = false,
        other: Boolean = false,
        symlink: Boolean = false,
    ): BasicFileAttributes = object : BasicFileAttributes {
        override fun lastModifiedTime() = java.nio.file.attribute.FileTime.fromMillis(0)
        override fun lastAccessTime() = java.nio.file.attribute.FileTime.fromMillis(0)
        override fun creationTime() = java.nio.file.attribute.FileTime.fromMillis(0)
        override fun isRegularFile() = regular
        override fun isDirectory() = directory
        override fun isSymbolicLink() = symlink
        override fun isOther() = other
        override fun size() = 0L
        override fun fileKey(): Any? = null
    }

    @Test
    fun `見せる判定は、isOther のものを外す。ホストに依存しない（#1225）`() {
        assertTrue(DiskFileSystem.isShown(attrs(regular = true)))
        assertTrue(DiskFileSystem.isShown(attrs(directory = true)))
        // ジャンクション・OneDrive などの reparse point のディレクトリ: isDirectory と isOther が両方真
        assertFalse(DiskFileSystem.isShown(attrs(directory = true, other = true)))
        // reparse point のファイルや、デバイス・FIFO など
        assertFalse(DiskFileSystem.isShown(attrs(other = true)))
        assertFalse(DiskFileSystem.isShown(attrs(regular = true, other = true)))
        assertFalse(DiskFileSystem.isShown(attrs(symlink = true)))
        assertFalse(DiskFileSystem.isShown(attrs()))
    }

    @Test
    fun `根だけは、reparse point のディレクトリでも見せる。ほかは見せない（#1225）`() {
        val junctionLike = attrs(directory = true, other = true)
        assertTrue(DiskFileSystem.isVisible(junctionLike, isRoot = true))
        assertFalse(DiskFileSystem.isVisible(junctionLike, isRoot = false))
        // 根でも、ディレクトリでないものは見せない
        assertFalse(DiskFileSystem.isVisible(attrs(other = true), isRoot = true))
        assertFalse(DiskFileSystem.isVisible(attrs(regular = true, other = true), isRoot = true))
        assertTrue(DiskFileSystem.isVisible(attrs(regular = true), isRoot = false))
        assertTrue(DiskFileSystem.isVisible(attrs(directory = true), isRoot = false))
    }

    @Test
    fun `ジャンクションは見せず、辿って外へ出られない（#1225）`() {
        val outside = Files.createDirectories(dir.resolve("outside"))
        Files.writeString(outside.resolve("secret"), "s")
        val d = Files.createDirectories(dir.resolve("disk"))
        junction(d.resolve("j"), outside)
        val fs = disk()
        assertTrue(fs.readDirectory(DiskFileSystem.ROOT_NODE).isEmpty())
        errno(Errno.NOENT) { fs.stat(p("/j")) }
        errno(Errno.NOENT) { fs.stat(p("/j/secret")) }
        errno(Errno.NOENT) { fs.createFile(p("/j/x")) }
        errno(Errno.NOENT) { fs.createDirectory(p("/j/y")) }
        assertEquals(listOf("secret"), Files.list(outside).use { s -> s.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun `マウントのときの数え直しは、ジャンクションの先を数えない（#1225）`() {
        val outside = Files.createDirectories(dir.resolve("outside"))
        Files.write(outside.resolve("secret"), ByteArray(500))
        val d = Files.createDirectories(dir.resolve("disk"))
        Files.write(d.resolve("ok"), ByteArray(10))
        junction(d.resolve("j"), outside)
        val fs = disk()
        assertEquals(1, fs.usedEntries)
        assertEquals(10 + DiskFileSystem.ENTRY_COST, fs.usedBytes)
        assertEquals(visibleUsage(fs), fs.usedEntries to fs.usedBytes)
    }

    @Test
    fun `祖先を指すジャンクションがあっても、数え直しは潜り続けない（#1225）`() {
        val d = Files.createDirectories(dir.resolve("disk"))
        Files.write(d.resolve("ok"), ByteArray(10))
        val sub = Files.createDirectories(d.resolve("sub"))
        junction(sub.resolve("loop"), d)
        val fs = disk()
        assertEquals(2, fs.usedEntries)
        assertEquals(listOf("ok", "sub"), fs.readDirectory(DiskFileSystem.ROOT_NODE).map { it.name }.sorted())
        assertTrue(fs.readDirectory(fs.stat(p("/sub")).node).isEmpty())
        assertEquals(emptyList<String>(), fs.consistencyProblemsForTest())
    }

    @Test
    fun `ジャンクションの名前への名前の変更は、それを消さずにEXIST（#1225）`() {
        val outside = Files.createDirectories(dir.resolve("outside"))
        val d = Files.createDirectories(dir.resolve("disk"))
        junction(d.resolve("j"), outside)
        val fs = disk()
        val node = fs.writeAll("/f", "x")
        errno(Errno.EXIST) { fs.rename(p("/f"), p("/j")) }
        assertTrue(Files.readAttributes(d.resolve("j"), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).isOther)
        assertEquals(node, fs.stat(p("/f")).node)
        assertEquals(0L, Files.list(outside).use { it.count() })
    }

    @Test
    fun `マウント中に外でディレクトリをジャンクションに置き換えたら、そのnodeはSTALE（#1225）`() {
        val outside = Files.createDirectories(dir.resolve("outside"))
        Files.writeString(outside.resolve("secret"), "s")
        val fs = disk()
        fs.createDirectory(p("/sub"))
        val node = fs.stat(p("/sub")).node
        Files.delete(dir.resolve("disk/sub"))
        junction(dir.resolve("disk/sub"), outside)
        errno(Errno.STALE) { fs.statNode(node) }
        errno(Errno.STALE) { fs.readDirectory(node) }
        errno(Errno.NOENT) { fs.stat(p("/sub/secret")) }
    }

    @Test
    fun `ディスクのディレクトリ自身がジャンクションなら、たどって先をディスクにする（#1225。根は対象外）`() {
        val real = Files.createDirectories(dir.resolve("real"))
        Files.writeString(real.resolve("a"), "a")
        junction(dir.resolve("disk"), real)
        val fs = disk()
        assertEquals(listOf("a"), fs.readDirectory(DiskFileSystem.ROOT_NODE).map { it.name })
        assertEquals("a", fs.readAll(fs.stat(p("/a")).node))
    }

    @Test
    fun `容量は中身と項目ごとの分で数え、超えると短い書き込みとNOSPC`() {
        val fs = disk(quota = DiskQuota(maxBytes = 1000, maxEntries = 3))
        assertEquals(0, fs.usedBytes)
        val node = fs.createFile(p("/f"))
        assertEquals(DiskFileSystem.ENTRY_COST, fs.usedBytes)
        val big = ByteArray(2000) { 7 }
        val n = fs.write(node, 0, big, 0, big.size)
        assertEquals(1000 - DiskFileSystem.ENTRY_COST.toInt(), n, "入る分だけ書く")
        errno(Errno.NOSPC) { fs.write(node, n.toLong(), big, 0, 1) }
        errno(Errno.NOSPC) { fs.allocate(node, 5000) }
        errno(Errno.NOSPC) { fs.createFile(p("/g")) }
        // 縮めれば空く。上書き（伸ばさない書き込み）は数えない
        fs.setSize(node, 0)
        assertEquals(DiskFileSystem.ENTRY_COST, fs.usedBytes)
        fs.createDirectory(p("/d"))
        fs.createFile(p("/d/x"))
        errno(Errno.NOSPC) { fs.createFile(p("/d/y")) }
        assertEquals(3, fs.usedEntries)
        fs.removeFile(p("/d/x"))
        assertEquals(2, fs.usedEntries)
    }

    @Test
    fun `ホストの空きが足りない間は、伸ばす操作だけをNOSPCで断る`() {
        val floor = DiskSpaceGuard.MIN_FREE_BYTES
        var now = 0L
        var free = 2 * floor
        var measured = 0
        val space = DiskSpaceGuard({ measured++; DiskSpace(free, 10 * floor) }, { now })
        val fs = DiskFileSystem.open(dir.resolve("disk"), DiskQuota(maxBytes = 16L * 1024 * 1024), space = space).also { opened += it }
        val node = fs.createFile(p("/f"))
        val bytes = ByteArray(100) { 1 }
        assertEquals(100, fs.write(node, 0, bytes, 0, 100))
        free = 0
        now += Long.MAX_VALUE / 4
        errno(Errno.NOSPC) { fs.append(node, bytes, 0, 1) }
        errno(Errno.NOSPC) { fs.setSize(node, 101) }
        errno(Errno.NOSPC) { fs.allocate(node, 101) }
        errno(Errno.NOSPC) { fs.createFile(p("/g")) }
        errno(Errno.NOSPC) { fs.createDirectory(p("/d")) }
        // 容量に収まる大きな伸びを断られ続けても、測り直さない
        val before = measured
        repeat(20) {
            errno(Errno.NOSPC) { fs.setSize(node, 8L * 1024 * 1024) }
            errno(Errno.NOSPC) { fs.allocate(node, 8L * 1024 * 1024) }
        }
        assertEquals(before, measured)
        // 上書き・縮小・名前の変更・削除は通す（空きを作る操作を塞がない）。はみ出す書き込みは、伸ばさない分だけ書く
        assertEquals(100, fs.write(node, 0, bytes, 0, 100))
        assertEquals(10, fs.write(node, 90, bytes, 0, 100))
        fs.rename(p("/f"), p("/h"), requireDirectory = false)
        fs.setSize(node, 50)
        fs.removeFile(p("/h"))
        assertEquals(0, fs.usedEntries)
        free = 2 * floor
        now += Long.MAX_VALUE / 4
        fs.createFile(p("/g"))
    }

    @Test
    fun `容量で断る伸びは、空きの番人が足した量に数えない`() {
        var measured = 0
        // 時計を止めて、足した量でだけ測り直させる
        val space = DiskSpaceGuard({ measured++; DiskSpace(Long.MAX_VALUE, Long.MAX_VALUE) }, { 0L })
        val fs = DiskFileSystem.open(dir.resolve("disk"), DiskQuota(maxBytes = 1024 * 1024), space = space).also { opened += it }
        val node = fs.createFile(p("/f"))
        assertEquals(1, measured)
        val bytes = ByteArray(1)
        repeat(3) {
            errno(Errno.NOSPC) { fs.setSize(node, DiskSpaceGuard.MEASURE_BYTES) }
            errno(Errno.NOSPC) { fs.allocate(node, Long.MAX_VALUE) }
            // 32 ビットを超える位置（下の 32 ビットだけを見ると、容量の残りが正になる）
            errno(Errno.NOSPC) { fs.write(node, 1L shl 32, bytes, 0, 1) }
            errno(Errno.NOSPC) { fs.write(node, Long.MAX_VALUE / 2, bytes, 0, 1) }
        }
        assertEquals(1, measured)
        assertEquals(0L, fs.statNode(node).size)
    }

    @Test
    fun `マウントのときに数え直し、外で上限を超えて置かれていても読める`() {
        val d = Files.createDirectories(dir.resolve("disk"))
        Files.createDirectories(d.resolve("sub"))
        Files.write(d.resolve("sub/big"), ByteArray(3000))
        val fs = disk(quota = DiskQuota(maxBytes = 1000, maxEntries = 10))
        assertEquals(3000 + 2 * DiskFileSystem.ENTRY_COST, fs.usedBytes)
        assertEquals(2, fs.usedEntries)
        val node = fs.stat(p("/sub/big")).node
        assertEquals(10, fs.read(node, 0, ByteArray(10), 0, 10))
        errno(Errno.NOSPC) { fs.write(node, 3000, ByteArray(1), 0, 1) }
        assertEquals(1, fs.write(node, 0, ByteArray(1), 0, 1), "伸ばさない上書きはできる")
    }

    @Test
    fun `容量を下げた後に開いたディスクは、読む・消す・縮める・上書きができ、増やす書き込みと作成だけを断る`() {
        // コンフィグでディスクの容量を下げた（#719）: 大きな容量で書いたディスクを、小さな容量で開き直す
        val before = disk(quota = DiskQuota(maxBytes = 1L shl 20, maxEntries = 100))
        val a = before.writeAll("/a", "x".repeat(3000))
        before.writeAll("/b", "y".repeat(3000))
        before.createDirectory(p("/d"))
        before.writeAll("/d/c", "z".repeat(100))
        assertTrue(a > 0)
        before.retire()
        opened.remove(before)

        val fs = disk(quota = DiskQuota(maxBytes = 2000, maxEntries = 2))
        assertTrue(fs.usedBytes > 2000 && fs.usedEntries == 4, "上限を超えたまま開ける")
        assertEquals(0L, fs.usage().availableBytes, "空きは 0 で止まる")
        // 読める・伸ばさない上書きはできる
        val nodeA = fs.stat(p("/a")).node
        assertEquals("x".repeat(3000), fs.readAll(nodeA))
        assertEquals(1, fs.write(nodeA, 0, "w".toByteArray(), 0, 1))
        // 増やす書き込み・作成・伸ばすのは断る
        errno(Errno.NOSPC) { fs.write(nodeA, 3000, ByteArray(1), 0, 1) }
        errno(Errno.NOSPC) { fs.createFile(p("/new")) }
        errno(Errno.NOSPC) { fs.createDirectory(p("/newdir")) }
        errno(Errno.NOSPC) { fs.setSize(nodeA, 5000) }
        // 消す・縮めると空く
        fs.removeFile(p("/d/c"))
        fs.removeDirectory(p("/d"))
        fs.setSize(nodeA, 0)
        fs.removeFile(p("/b"))
        assertEquals(1, fs.usedEntries)
        fs.createFile(p("/new"))
        assertEquals(2, fs.usedEntries)
    }

    @Test
    fun `追記とallocateは不可分で、allocateは縮めない`() {
        val fs = disk()
        val node = fs.writeAll("/f", "abc")
        assertEquals(Written(3, 2), fs.append(node, "de".toByteArray(), 0, 2))
        fs.allocate(node, 2)
        assertEquals(5, fs.statNode(node).size)
        fs.allocate(node, 8)
        assertEquals(8, fs.statNode(node).size)
        assertArrayEquals("abcde\u0000\u0000\u0000".toByteArray(), Files.readAllBytes(dir.resolve("disk/f")))
        assertEquals(8, fs.sizeHint(node))
    }

    @Test
    fun `同じディレクトリを開き直すと古いほうはIOになり、revokeの後もIO`() {
        val first = disk()
        first.writeAll("/f", "x")
        val second = disk()
        errno(Errno.IO) { first.stat(p("/f")) }
        assertEquals(1, second.stat(p("/f")).size)
        second.revoke()
        errno(Errno.IO) { second.stat(p("/f")) }
    }

    @Test
    fun `フォルダを作ったときだけ知らせ、作った後に取り消されても知らせる（#1319）`() {
        val created = AtomicInteger()
        val root = dir.resolve("disks/new")
        assertThrows<DiskOpenCancelledException> { DiskFileSystem.open(root, cancelled = { true }, onCreated = { created.incrementAndGet() }) }
        assertEquals(1, created.get())
        opened += DiskFileSystem.open(root, onCreated = { created.incrementAndGet() })
        assertEquals(1, created.get(), "前からあるフォルダ")
    }

    @Test
    fun `置き場が普通のファイルで塞がれていれば、開けず、作らず、ファイルも変えない（#1319）`() {
        // ディスクの置き方を変える版が、古い版に触らせないための形（docs/design/persistence.md の「方式と置き場」）
        val blocked = dir.resolve("disks")
        Files.write(blocked, "moved".toByteArray())
        val created = AtomicInteger()
        for (root in listOf(blocked.resolve("id"), blocked)) {
            assertThrows<java.io.IOException> { DiskFileSystem.open(root, onCreated = { created.incrementAndGet() }) }
        }
        assertEquals(0, created.get())
        assertEquals("moved", String(Files.readAllBytes(blocked)))
    }

    @Test
    fun `取り消された開き手は世代を進めず、今の持ち主を締め出さず、取った分を返す`() {
        // #588: 取り消しはリースのロックの中で見る
        val leases = HostDiskLeases.size
        val owner = disk()
        owner.writeAll("/f", "x")
        val budget = HostFileBudget(8, 16, AtomicInteger())
        assertThrows<DiskOpenCancelledException> { DiskFileSystem.open(dir.resolve("disk"), budget = budget, cancelled = { true }) }
        assertEquals(1, owner.stat(p("/f")).size, "今の持ち主は使えるまま")
        assertEquals(leases + 1, HostDiskLeases.size)
        owner.retire()
        assertEquals(leases, HostDiskLeases.size, "断った分の users を戻していない")
    }

    @Test
    fun `開いたままのファイルの数はマシンとサーバー全体の枠で数える`() {
        val total = AtomicInteger()
        val a = disk("a", budget = HostFileBudget(perMachine = 2, totalLimit = 3, total = total))
        val b = disk("b", budget = HostFileBudget(perMachine = 2, totalLimit = 3, total = total))
        val nodes = (1..3).map { a.writeAll("/f$it", "x") }
        a.retain(nodes[0], writable = false)
        a.retain(nodes[0], writable = true)
        assertEquals(1, a.openHandles, "同じ node は1つを分け合う")
        a.retain(nodes[1], writable = false)
        errno(Errno.MFILE) { a.retain(nodes[2], writable = false) }
        val bn = (1..2).map { b.writeAll("/g$it", "y") }
        b.retain(bn[0], writable = false)
        errno(Errno.NFILE) { b.retain(bn[1], writable = false) }
        assertEquals(3, total.get())
        a.release(nodes[0])
        assertEquals(2, a.openHandles, "参照が残っている間は閉じない")
        a.release(nodes[0])
        a.retire()
        assertEquals(1, total.get(), "外したら閉じる")
        b.release(bn[0])
        assertEquals(0, total.get())
    }

    @Test
    fun `開いたファイルの上限でopenが失敗したら、作成も切り詰めもしない`() {
        val budget = HostFileBudget(perMachine = 1, totalLimit = 16, total = AtomicInteger())
        val fs = disk(budget = budget)
        fs.writeAll("/keep", "hello")
        fs.writeAll("/held", "x")
        val vfs = Vfs()
        vfs.mount(VfsPath.ROOT, fs, readOnly = false, source = "disk")
        val held = vfs.open(p("/held"), OpenOptions(read = true))
        assertEquals(1, budget.inUse)
        // 作る open（#434）: 枠がなければ、ファイルを作らない
        errno(Errno.MFILE) { vfs.open(p("/new"), OpenOptions(read = true, write = true, create = true)) }
        assertFalse(Files.exists(dir.resolve("disk").resolve("new")), "上限で失敗した open がファイルを作った")
        // 切り詰める open: 枠がなければ、中身を変えない
        errno(Errno.MFILE) { vfs.open(p("/keep"), OpenOptions(write = true, truncate = true)) }
        assertEquals("hello", Files.readString(dir.resolve("disk").resolve("keep")))
        assertEquals(1, budget.inUse, "失敗した open が枠を残した")
        // 同じ node を分け合うなら、枠は要らない（予約した枠は返す）
        val again = vfs.open(p("/held"), OpenOptions(read = true, write = true, truncate = true))
        assertEquals(1, budget.inUse)
        assertEquals(0, vfs.size(again))
        vfs.close(again)
        vfs.close(held)
        assertEquals(0, budget.inUse)
        // 枠が空けば作れる。O_EXCL で EXIST になっても枠は残さない
        val created = vfs.open(p("/new"), OpenOptions(read = true, write = true, create = true))
        assertEquals(1, budget.inUse)
        vfs.close(created)
        errno(Errno.EXIST) { vfs.open(p("/new"), OpenOptions(write = true, create = true, exclusive = true)) }
        assertEquals(0, budget.inUse)
    }

    @Test
    fun `書く権利なしのO_TRUNCで、ホストのファイルが空になり、使用量が戻る（#1202）`() {
        val fs = disk()
        val vfs = mounted(fs)
        fs.writeAll("/f", "hello")
        assertEquals(5 + DiskFileSystem.ENTRY_COST, fs.usedBytes)
        val f = vfs.open(p("/f"), OpenOptions(read = true, truncate = true))
        assertEquals(0, Files.size(dir.resolve("disk/f")))
        assertEquals(DiskFileSystem.ENTRY_COST, fs.usedBytes)
        errno(Errno.BADF) { vfs.write(f, ByteArray(1), 0, 1) }
        vfs.close(f)
        assertEquals(0, fs.openHandles)
    }

    // 作る open で createFile が失敗したとき、予約した枠を返す経路（Vfs.openOnce の catch 2つ。#469）

    /** [inner] の createFile を [create] で差し替えた包み。ほかは [inner]（本物の枠の数え方）に委ねる */
    private fun failingCreate(inner: DiskFileSystem, create: (VfsPath) -> Long): FileSystem = object : FileSystem by inner {
        override fun createFile(path: VfsPath): Long = create(path)
    }

    private fun mounted(fs: FileSystem): Vfs = Vfs().also { it.mount(VfsPath.ROOT, fs, readOnly = false, source = "disk") }

    private val create = OpenOptions(read = true, write = true, create = true)

    @Test
    fun `ほかのスレッドが先に作ってEXISTになったら、枠を返して開き直す`() {
        val total = AtomicInteger()
        val budget = HostFileBudget(perMachine = 1, totalLimit = 16, total = total)
        val inner = disk(budget = budget)
        // 1回目の作成を「ほかのスレッド」が先に済ませたことにする（2回目が EXIST）
        val vfs = mounted(failingCreate(inner) { path -> inner.createFile(path); inner.createFile(path) })
        // マシンの枠は1つ。予約を返し忘れると、開き直す retain が MFILE になる
        val file = vfs.open(p("/new"), create)
        assertEquals(1, budget.inUse, "予約した枠が残った")
        assertEquals(1, total.get())
        vfs.close(file)
        assertEquals(0, budget.inUse)
        assertEquals(0, total.get())
    }

    @Test
    fun `O_EXCLでほかのスレッドが先に作ってEXISTになったら、枠を返して失敗する`() {
        val total = AtomicInteger()
        val budget = HostFileBudget(perMachine = 1, totalLimit = 16, total = total)
        val inner = disk(budget = budget)
        val vfs = mounted(failingCreate(inner) { path -> inner.createFile(path); inner.createFile(path) })
        errno(Errno.EXIST) { vfs.open(p("/new"), OpenOptions(read = true, write = true, create = true, exclusive = true)) }
        assertEquals(0, budget.inUse, "失敗した open が枠を残した")
        assertEquals(0, total.get())
        // 枠が残っていないので、次の open は開ける
        val file = vfs.open(p("/new"), OpenOptions(read = true))
        assertEquals(1, budget.inUse)
        vfs.close(file)
        assertEquals(0, budget.inUse)
    }

    @Test
    fun `作るときにNOSPCになったら、枠を返してファイルを作らない`() {
        val total = AtomicInteger()
        val budget = HostFileBudget(perMachine = 1, totalLimit = 16, total = total)
        val inner = disk(quota = DiskQuota(maxEntries = 1), budget = budget)
        inner.writeAll("/full", "x")
        val vfs = mounted(inner)
        errno(Errno.NOSPC) { vfs.open(p("/new"), create) }
        assertFalse(Files.exists(dir.resolve("disk").resolve("new")))
        assertEquals(0, budget.inUse, "失敗した open が枠を残した")
        assertEquals(0, total.get())
        // 枠が残っていないので、あるファイルは開ける
        val file = vfs.open(p("/full"), OpenOptions(read = true))
        assertEquals(1, budget.inUse)
        vfs.close(file)
        assertEquals(0, budget.inUse)
    }

    @Test
    fun `作るときにIOになったら、枠を返して失敗する`() {
        val total = AtomicInteger()
        val budget = HostFileBudget(perMachine = 1, totalLimit = 16, total = total)
        val inner = disk(budget = budget)
        val vfs = mounted(failingCreate(inner) { fsError(Errno.IO, "壊れた") })
        errno(Errno.IO) { vfs.open(p("/new"), create) }
        assertEquals(0, budget.inUse, "失敗した open が枠を残した")
        assertEquals(0, total.get())
    }

    @Test
    fun `作るときにFsException以外の例外が出ても、枠を返して投げ直す`() {
        val total = AtomicInteger()
        val budget = HostFileBudget(perMachine = 1, totalLimit = 16, total = total)
        val inner = disk(budget = budget)
        val vfs = mounted(failingCreate(inner) { error("想定外") })
        val e = assertThrows<IllegalStateException> { vfs.open(p("/new"), create) }
        assertEquals("想定外", e.message)
        assertEquals(0, budget.inUse, "失敗した open が枠を残した")
        assertEquals(0, total.get())
    }

    @Test
    fun `最後の試行までEXISTが続いたら、どの試行の枠も返してEXISTで失敗する`() {
        val total = AtomicInteger()
        val budget = HostFileBudget(perMachine = 1, totalLimit = 16, total = total)
        val inner = disk(budget = budget)
        val target = p("/new")
        var reserves = 0
        var cancels = 0
        // 見るときはいつもなく、作るときはいつもある（ほかのスレッドが作っては消し続ける）
        val fs = object : FileSystem by inner {
            override fun stat(path: VfsPath): FileStat = if (path == target) fsError(Errno.NOENT) else inner.stat(path)
            override fun createFile(path: VfsPath): Long = fsError(Errno.EXIST)
            override fun reserveOpen() {
                reserves++
                inner.reserveOpen()
            }
            override fun cancelOpen() {
                cancels++
                inner.cancelOpen()
            }
        }
        val vfs = mounted(fs)
        errno(Errno.EXIST) { vfs.open(target, create) }
        assertEquals(Vfs.MAX_RETRIES, reserves)
        assertEquals(Vfs.MAX_RETRIES, cancels)
        assertEquals(0, budget.inUse, "失敗した open が枠を残した")
        assertEquals(0, total.get())
    }

    @Test
    fun `割り込まれたスレッドの操作はIOになり、ほかのスレッドは同じファイルを使い続けられる`() {
        val fs = disk()
        val node = fs.writeAll("/f", "hello")
        fs.retain(node, writable = true)
        var interrupted: FsException? = null
        val t = Thread {
            Thread.currentThread().interrupt()
            interrupted = runCatching { fs.read(node, 0, ByteArray(5), 0, 5) }.exceptionOrNull() as? FsException
        }
        t.start()
        t.join()
        assertEquals(Errno.IO, interrupted?.errno)
        assertEquals("hello", fs.readAll(node), "開き直して読める")
        fs.release(node)
    }

    @Test
    fun `時刻はホストの属性で、変えられる`() {
        val fs = disk()
        val node = fs.writeAll("/f", "x")
        fs.setTimes(node, 2_000_000_000L * 1_000_000_000L / 1000, 1_500_000_000_000_000_000L)
        val st = fs.statNode(node)
        assertEquals(1_500_000_000_000_000_000L / 1000 * 1000, st.modifiedNanos / 1000 * 1000)
        assertEquals(st.modifiedNanos, st.changedNanos)
        assertNull(fs.pathOf(12345))
    }

    @Test
    fun `pathHintはロックを取らずにFSの中のパスを返し、名前を変えると追う`() {
        val fs = disk()
        fs.createDirectory(p("/a"))
        val node = fs.writeAll("/a/f.txt", "hello")
        assertEquals(p("/a/f.txt"), fs.pathHint(node))
        assertEquals(VfsPath.ROOT, fs.pathHint(fs.stat(VfsPath.ROOT).node))
        fs.rename(p("/a"), p("/b"), false)
        assertEquals(p("/b/f.txt"), fs.pathHint(fs.stat(p("/b/f.txt")).node))
        fs.removeFile(p("/b/f.txt"))
        assertNull(fs.pathHint(12345))
    }
    @Test
    fun `保存した開いたファイルのnodeを登録すると読め、外で消すとSTALE（#85）`() {
        Files.createDirectories(dir.resolve("disk/a"))
        Files.writeString(dir.resolve("disk/a/f.txt"), "saved")
        val fs = disk()
        // I/O をしない登録。番号は保存したもの
        assertTrue(fs.adoptNode(42, p("/a/f.txt"), FileType.REGULAR_FILE))
        assertTrue(fs.adoptNode(42, p("/a/f.txt"), FileType.REGULAR_FILE), "同じものは何度でも")
        assertFalse(fs.adoptNode(42, p("/a/g.txt"), FileType.REGULAR_FILE), "同じ番号の別のパスは断る")
        assertFalse(fs.adoptNode(43, p("/a/f.txt"), FileType.REGULAR_FILE), "同じパスの別の番号は断る")
        assertTrue(fs.adoptNode(1, VfsPath.ROOT, FileType.DIRECTORY))
        assertEquals("saved", fs.readAll(42))
        assertEquals(p("/a/f.txt"), fs.pathHint(42))
        // 後で作るファイルは、登録した番号と重ならない
        val created = fs.writeAll("/a/new.txt", "x")
        assertTrue(created > 42)
        // 外で消したら STALE
        assertTrue(fs.adoptNode(50, p("/a/gone.txt"), FileType.REGULAR_FILE))
        errno(Errno.STALE) { fs.read(50, 0, ByteArray(1), 0, 1) }
        // 表に入れなかった番号も、後から作るものに配らない（別のファイルに当たらず STALE のまま。#1436）
        assertFalse(fs.adoptNode(60, p("/a/f.txt"), FileType.REGULAR_FILE))
        assertEquals(61, fs.writeAll("/a/after-refused.txt", "x"))
        errno(Errno.STALE) { fs.statNode(60) }
        fs.reserveNode(70)
        fs.reserveNode(65)
        assertEquals(71, fs.writeAll("/a/after-reserved.txt", "x"))
        errno(Errno.STALE) { fs.statNode(70) }
    }

    @Test
    fun `名前の変更で4096バイトを超えたもののpathHintは例外でなくnullで、浅く戻せばパスを返す（#1436）`() {
        val fs = disk()
        val a = "/" + List(15) { "a".repeat(200) }.joinToString("/")
        val b = "/" + List(15) { "b".repeat(200) }.joinToString("/")
        Files.createDirectories(dir.resolve("disk$a"))
        Files.createDirectories(dir.resolve("disk$b"))
        val node = fs.stat(p(b)).node
        val top = p("/" + "b".repeat(200))
        val moved = p("$a/b")
        fs.rename(top, moved)
        try {
            assertNull(fs.pathHint(node))
            assertEquals(moved, fs.pathHint(fs.stat(moved).node), "上限に収まるものはパスを返す")
        } finally {
            // 深いままだと、Linux では @TempDir の後始末が絶対パスで消せない
            fs.rename(moved, top)
        }
        assertEquals(p(b), fs.pathHint(node))
    }

    // ---- #433: 名前の引き方と、大文字小文字の端のケース ----

    private fun hostNames(sub: String = ""): List<String> =
        Files.list(dir.resolve("disk").resolve(sub)).use { s -> s.map { it.fileName.toString() }.sorted().toList() }

    @Test
    fun `Windowsの特殊な名前と8点3形式の短い名前の形は、どのOSでも使えない`() {
        for (name in listOf("CONIN$", "conout$", "Clock$.txt", "conin$ .log", "ABCDEF~1", "ab12~1.txt", "~1", "A~12.TXT", "abcdef~9.c")) {
            assertFalse(DiskNames.isValid(name), name)
        }
        for (name in listOf("conin", "CONIN$$", "foo~bar", "abcdefghi~1", "a~1.html", "a~1.b.c", "a~", "~", "a~x1", ".kibi-rename-1", "x~1y")) {
            assertTrue(DiskNames.isValid(name), name)
        }
        val fs = disk()
        for (name in listOf("CONIN$", "CLOCK$.txt", "PROGRA~1", "abcdef~1.txt")) {
            errno(Errno.INVAL) { fs.createFile(p("/").child(name)) }
            errno(Errno.NOENT) { fs.stat(p("/").child(name)) }
        }
        fs.writeAll("/ok", "1")
        errno(Errno.INVAL) { fs.rename(p("/ok"), p("/ok~1")) }
        assertEquals(listOf("ok"), hostNames())
    }

    @Test
    fun `大文字小文字をそろえる比べ方はfoldと同じ`() {
        for ((a, b) in listOf("abc" to "ABC", "Straße" to "STRAßE", "ǆ" to "Ǆ", "a" to "b", "ab" to "abc", "ﬀ" to "FF")) {
            assertEquals(DiskNames.fold(a) == DiskNames.fold(b), DiskNames.sameName(a, b), "$a / $b")
        }
    }

    @Test
    fun `Windowsの8点3形式の別名では引けず、作れない`() {
        val d = Files.createDirectories(dir.resolve("disk"))
        Files.writeString(d.resolve("abcdefghij.txt"), "long")
        assumeTrue(Files.exists(d.resolve("ABCDEF~1.TXT")), "8.3 形式の短い名前があるホストだけ")
        val fs = disk()
        errno(Errno.NOENT) { fs.stat(p("/ABCDEF~1.TXT")) }
        errno(Errno.INVAL) { fs.createFile(p("/ABCDEF~1.TXT")) }
        fs.writeAll("/x", "x")
        errno(Errno.INVAL) { fs.rename(p("/x"), p("/abcdef~1.txt")) }
        assertEquals("long", Files.readString(d.resolve("abcdefghij.txt")))
    }

    @Test
    fun `大文字小文字だけ違う名前が2つあれば、引くときも一覧と同じ項目を選ぶ`() {
        val d = Files.createDirectories(dir.resolve("disk"))
        Files.createDirectory(d.resolve("a"))
        val upper = d.resolve("A")
        assumeTrue(runCatching { Files.writeString(upper, "upper") }.isSuccess && Files.list(d).use { it.count() } == 2L, "大文字小文字を区別するホストだけ")
        val fs = disk()
        val listed = fs.readDirectory(DiskFileSystem.ROOT_NODE).single()
        assertEquals("A", listed.name)
        assertEquals(FileType.REGULAR_FILE, listed.type)
        val st = fs.stat(p("/a"))
        assertEquals(FileType.REGULAR_FILE, st.type)
        assertEquals(listed.node, st.node)
        assertEquals(FileType.REGULAR_FILE, fs.statNode(st.node).type, "STALE にならない")
        errno(Errno.NOTDIR) { fs.stat(p("/a/x")) }
        assertEquals("upper", fs.readAll(st.node))
        assertEquals(p("/A"), fs.pathOf(st.node))
    }

    @Test
    fun `大文字小文字だけ違う名前の先がシンボリックリンクなら、見せるほうを選ぶ`() {
        val d = Files.createDirectories(dir.resolve("disk"))
        Files.writeString(d.resolve("a"), "lower")
        assumeTrue(
            runCatching { Files.createSymbolicLink(d.resolve("A"), d.resolve("a")) }.isSuccess && Files.list(d).use { it.count() } == 2L,
            "大文字小文字を区別し、リンクを作れるホストだけ",
        )
        val fs = disk()
        assertEquals(listOf("a"), fs.readDirectory(DiskFileSystem.ROOT_NODE).map { it.name })
        assertEquals("lower", fs.readAll(fs.stat(p("/A")).node))
    }

    @Test
    fun `大文字小文字だけ違う自分の下への名前の変更はINVALで、ホストに触らない`() {
        val fs = disk()
        fs.createDirectory(p("/d"))
        fs.createDirectory(p("/d/e"))
        errno(Errno.INVAL) { fs.rename(p("/d"), p("/D/x")) }
        errno(Errno.INVAL) { fs.rename(p("/d"), p("/D/E/x")) }
        errno(Errno.INVAL) { fs.rename(p("/d"), p("/D/E")) }
        assertEquals(listOf("d"), hostNames())
        assertEquals(listOf("e"), hostNames("d"))
        // 名前の頭だけが同じものは、下ではない
        fs.createDirectory(p("/dd"))
        fs.rename(p("/d"), p("/DD/x"))
        assertEquals(listOf("x"), hostNames("dd"))
    }

    @Test
    fun `大文字小文字だけ違う項目を置き換える名前の変更`() {
        val fs = disk()
        val old = fs.writeAll("/Foo", "old")
        val src = fs.writeAll("/bar", "new!")
        val entries = fs.usedEntries
        val bytes = fs.usedBytes
        fs.rename(p("/bar"), p("/foo"))
        assertEquals(listOf("foo"), hostNames())
        assertEquals("new!", Files.readString(dir.resolve("disk/foo")))
        assertEquals(src, fs.stat(p("/FOO")).node)
        assertEquals(p("/foo"), fs.pathOf(src))
        errno(Errno.STALE) { fs.statNode(old) }
        assertEquals(entries - 1, fs.usedEntries)
        assertEquals(bytes - 3 - DiskFileSystem.ENTRY_COST, fs.usedBytes)
        // ディレクトリ: 空のディレクトリを置き換える
        fs.createDirectory(p("/Dst"))
        fs.createDirectory(p("/src"))
        val inner = fs.writeAll("/src/f", "f")
        fs.rename(p("/src"), p("/dst"))
        assertEquals(listOf("dst", "foo"), hostNames())
        assertEquals(listOf("f"), hostNames("dst"))
        assertEquals(p("/dst/f"), fs.pathOf(inner))
        assertEquals("f", fs.readAll(fs.stat(p("/DST/F")).node))
    }

    @Test
    fun `置き換えるホストのmoveが失敗したら、何も変わらない`() {
        val fs = disk()
        val old = fs.writeAll("/Foo", "old")
        val src = fs.writeAll("/bar", "new!")
        fs.createDirectory(p("/Dst"))
        fs.createDirectory(p("/src"))
        fs.writeAll("/src/f", "f")
        val entries = fs.usedEntries
        val bytes = fs.usedBytes
        val before = hostNames()
        // 置き換えの move（ファイル: 1手目。ディレクトリ: src を移す2手目）を失敗させる
        fs.beforeHostMove = { from, _ -> if (from.fileName.toString() in setOf("bar", "src")) throw java.io.IOException("boom") }
        errno(Errno.IO) { fs.rename(p("/bar"), p("/foo")) }
        errno(Errno.IO) { fs.rename(p("/src"), p("/dst")) }
        fs.beforeHostMove = null
        assertEquals(before, hostNames())
        assertEquals("old", Files.readString(dir.resolve("disk/Foo")))
        assertEquals(old, fs.stat(p("/foo")).node)
        assertEquals(src, fs.stat(p("/bar")).node)
        assertEquals(listOf("f"), hostNames("src"))
        assertTrue(hostNames("Dst").isEmpty())
        assertEquals(entries, fs.usedEntries)
        assertEquals(bytes, fs.usedBytes)
    }

    @Test
    fun `置き換えた後に名前をそろえられなければ、古い大文字小文字のまま成功する`() {
        val fs = disk()
        fs.writeAll("/Foo", "old")
        val src = fs.writeAll("/bar", "new!")
        // 一時的な名前から新しい名前（foo）への move を失敗させる
        fs.beforeHostMove = { _, to -> if (to.fileName.toString() == "foo") throw java.io.IOException("boom") }
        fs.rename(p("/bar"), p("/foo"))
        fs.beforeHostMove = null
        assertEquals(listOf("Foo"), hostNames(), "一時的な名前は残らない")
        assertEquals("new!", Files.readString(dir.resolve("disk/Foo")))
        assertEquals(src, fs.stat(p("/foo")).node)
        assertEquals(p("/Foo"), fs.pathOf(src))
    }

    @Test
    fun `置き換えた後に名前をそろえられず、戻せもしなければ、一時的な名前に残して失敗にする`() {
        val fs = disk()
        val old = fs.writeAll("/Foo", "old")
        val src = fs.writeAll("/bar", "new!")
        val entries = fs.usedEntries
        val bytes = fs.usedBytes
        // 置き換えの後の、一時的な名前からの move（新しい名前への2手目と、元の名前へ戻す手）を失敗させる
        fs.beforeHostMove = { from, _ -> if (from.fileName.toString().startsWith(".kibi-rename-")) throw java.io.IOException("boom") }
        errno(Errno.IO) { fs.rename(p("/bar"), p("/foo")) }
        fs.beforeHostMove = null
        val temp = hostNames().single()
        assertTrue(temp.startsWith(".kibi-rename-"), temp)
        assertEquals("new!", Files.readString(dir.resolve("disk/$temp")))
        // 表はホストに合わせる（置き換えは済んでいる）
        errno(Errno.NOENT) { fs.stat(p("/foo")) }
        assertEquals(src, fs.stat(p("/$temp")).node)
        assertEquals(p("/$temp"), fs.pathOf(src))
        errno(Errno.STALE) { fs.statNode(old) }
        assertEquals(entries - 1, fs.usedEntries)
        assertEquals(bytes - 3 - DiskFileSystem.ENTRY_COST, fs.usedBytes)
    }

    @Test
    fun `空のディレクトリの置き換えで、退かしたものを戻せなければ、表をその一時的な名前に合わせて失敗にする`() {
        val fs = disk()
        fs.createDirectory(p("/Dst"))
        val old = fs.stat(p("/Dst")).node
        fs.createDirectory(p("/src"))
        val src = fs.stat(p("/src")).node
        val inner = fs.writeAll("/src/f", "f")
        val entries = fs.usedEntries
        val bytes = fs.usedBytes
        // src を移す手と、退かしたものを戻す手を失敗させる
        fs.beforeHostMove = { from, _ ->
            if (from.fileName.toString() == "src" || from.fileName.toString().startsWith(".kibi-rename-")) throw java.io.IOException("boom")
        }
        errno(Errno.IO) { fs.rename(p("/src"), p("/dst")) }
        fs.beforeHostMove = null
        val temp = hostNames().single { it.startsWith(".kibi-rename-") }
        assertEquals(listOf(temp, "src"), hostNames())
        assertEquals(old, fs.stat(p("/$temp")).node)
        assertEquals(p("/$temp"), fs.pathOf(old))
        assertEquals(src, fs.stat(p("/src")).node)
        assertEquals(p("/src/f"), fs.pathOf(inner))
        errno(Errno.NOENT) { fs.stat(p("/dst")) }
        assertEquals(entries, fs.usedEntries)
        assertEquals(bytes, fs.usedBytes)
    }

    @Test
    fun `空のディレクトリの置き換えで、退かしたものを消せなければ、その項目を数えたままにする`() {
        val fs = disk()
        fs.createDirectory(p("/Dst"))
        fs.createDirectory(p("/src"))
        val inner = fs.writeAll("/src/f", "f")
        val entries = fs.usedEntries
        val bytes = fs.usedBytes
        // src を移す手の前に、退かしたものへ外からファイルを置く（消そうとすると DirectoryNotEmpty）
        fs.beforeHostMove = { from, _ ->
            if (from.fileName.toString() == "src") {
                val aside = hostNames().single { it.startsWith(".kibi-rename-") }
                Files.writeString(dir.resolve("disk/$aside/outside"), "x")
            }
        }
        fs.rename(p("/src"), p("/dst"))
        fs.beforeHostMove = null
        val temp = hostNames().single { it.startsWith(".kibi-rename-") }
        assertEquals(p("/dst/f"), fs.pathOf(inner))
        // 残った項目は見える名前で、数えたまま（置き換えで項目は増えも減りもしない）
        assertEquals(entries, fs.usedEntries)
        assertEquals(bytes, fs.usedBytes)
        // 外のファイルがなくなれば、ゲームの中から消せる。消せば1項目ぶん減るだけで、負にならない
        Files.delete(dir.resolve("disk/$temp/outside"))
        fs.removeDirectory(p("/$temp"))
        assertEquals(entries - 1, fs.usedEntries)
        assertEquals(bytes - DiskFileSystem.ENTRY_COST, fs.usedBytes)
        assertEquals(listOf("dst"), hostNames())
    }

    @Test
    fun `大文字小文字だけの名前の変更が失敗したら、元の名前に戻す`() {
        val fs = disk()
        val node = fs.writeAll("/foo", "x")
        fs.beforeHostMove = { _, to -> if (to.fileName.toString() == "Foo") throw java.io.IOException("boom") }
        errno(Errno.IO) { fs.rename(p("/foo"), p("/Foo")) }
        fs.beforeHostMove = null
        assertEquals(listOf("foo"), hostNames())
        assertEquals(node, fs.stat(p("/FOO")).node)
        assertEquals(p("/foo"), fs.pathOf(node))
    }

    @Test
    fun `大文字小文字だけの名前の変更で、見せていない大文字小文字違いがホストにあれば、それを消さずにEXIST`() {
        val d = Files.createDirectories(dir.resolve("disk"))
        Files.writeString(d.resolve("a"), "lower")
        assumeTrue(
            runCatching { Files.writeString(d.resolve("A"), "upper") }.isSuccess && Files.list(d).use { it.count() } == 2L,
            "大文字小文字を区別するホストだけ",
        )
        val fs = disk()
        // 見せるのは名前の順で先の A。a は外から置いた、見せていないもの
        val node = fs.stat(p("/A")).node
        val entries = fs.usedEntries
        val bytes = fs.usedBytes
        errno(Errno.EXIST) { fs.rename(p("/A"), p("/a")) }
        assertEquals(listOf("A", "a"), hostNames(), "一時的な名前は残らない")
        assertEquals("upper", Files.readString(d.resolve("A")))
        assertEquals("lower", Files.readString(d.resolve("a")))
        assertEquals(node, fs.stat(p("/a")).node)
        assertEquals(p("/A"), fs.pathOf(node))
        assertEquals(entries, fs.usedEntries)
        assertEquals(bytes, fs.usedBytes)
    }

    @Test
    fun `大文字小文字違いを置き換える名前の変更で、見せていない新しい大文字小文字がホストにあれば、それを消さずに古い大文字小文字で成功する`() {
        val d = Files.createDirectories(dir.resolve("disk"))
        Files.writeString(d.resolve("foo"), "outside")
        assumeTrue(
            runCatching { Files.writeString(d.resolve("Foo"), "old") }.isSuccess && Files.list(d).use { it.count() } == 2L,
            "大文字小文字を区別するホストだけ",
        )
        val fs = disk()
        // 見せるのは名前の順で先の Foo
        val old = fs.stat(p("/foo")).node
        assertEquals(p("/Foo"), fs.pathOf(old))
        val src = fs.writeAll("/bar", "new!")
        fs.rename(p("/bar"), p("/foo"))
        assertEquals(listOf("Foo", "foo"), hostNames(), "一時的な名前は残らない")
        assertEquals("new!", Files.readString(d.resolve("Foo")))
        assertEquals("outside", Files.readString(d.resolve("foo")), "外のものは消さない")
        assertEquals(src, fs.stat(p("/foo")).node)
        assertEquals(p("/Foo"), fs.pathOf(src))
        errno(Errno.STALE) { fs.statNode(old) }
        errno(Errno.NOENT) { fs.stat(p("/bar")) }
    }

    @Test
    fun `見せていないホストの項目への名前の変更は、それを消さずにEXIST`() {
        val outside = Files.createDirectories(dir.resolve("outside"))
        val d = Files.createDirectories(dir.resolve("disk"))
        assumeTrue(runCatching { Files.createSymbolicLink(d.resolve("link"), outside) }.isSuccess, "シンボリックリンクを作れるホストだけ")
        val fs = disk()
        val node = fs.writeAll("/f", "x")
        errno(Errno.EXIST) { fs.rename(p("/f"), p("/link")) }
        assertTrue(Files.isSymbolicLink(d.resolve("link")))
        assertEquals(node, fs.stat(p("/f")).node)
    }

    @Test
    fun `usageは容量と、項目ごとの管理の分を含む使用量を、開き直さずに返す`() {
        val quota = DiskQuota(maxBytes = 10_000, maxEntries = 8)
        val fs = disk(quota = quota)
        assertEquals(FsUsage(10_000, 0, 10_000, 8, 0), fs.usage())
        fs.createDirectory(p("/d"))
        val node = fs.createFile(p("/d/a"))
        fs.write(node, 0, ByteArray(100), 0, 100)
        val used = 100 + 2 * DiskFileSystem.ENTRY_COST
        assertEquals(FsUsage(10_000, used, 10_000 - used, 8, 2), fs.usage())
    }

    @Test
    fun `外で書き足して使用量が容量を超えても、usageの空きは0で止まる`() {
        Files.createDirectories(dir.resolve("full"))
        Files.write(dir.resolve("full/big"), ByteArray(2_000))
        val fs = disk("full", quota = DiskQuota(maxBytes = 1_000, maxEntries = 8))
        val u = fs.usage()
        assertEquals(2_000 + DiskFileSystem.ENTRY_COST, u.usedBytes)
        assertEquals(0, u.availableBytes)
        assertEquals(1, u.usedEntries)
    }

    /** 根から [readDirectory] でたどった項目の数と、使用量の定義（中身＋項目ごとの分）での合計 */
    private fun visibleUsage(fs: DiskFileSystem): Pair<Int, Long> {
        var entries = 0
        var bytes = 0L
        val stack = ArrayDeque<Long>()
        stack.addLast(DiskFileSystem.ROOT_NODE)
        while (stack.isNotEmpty()) {
            for (e in fs.readDirectory(stack.removeLast())) {
                entries++
                bytes += DiskFileSystem.ENTRY_COST
                if (e.type == FileType.DIRECTORY) stack.addLast(e.node) else bytes += fs.statNode(e.node).size
            }
        }
        return entries to bytes
    }

    private fun caseSensitive(d: Path): Boolean {
        val probe = Files.createDirectories(d.resolve(".case-probe"))
        Files.writeString(probe.resolve("x"), "")
        val ok = runCatching { Files.writeString(probe.resolve("X"), "") }.isSuccess && Files.list(probe).use { it.count() } == 2L
        Files.list(probe).use { s -> s.forEach { Files.delete(it) } }
        Files.delete(probe)
        return ok
    }

    @Test
    fun `マウントのときの数え直しは、深い木でも一覧でたどれるものと同じになる（#607）`() {
        val d = Files.createDirectories(dir.resolve("disk"))
        var cur = d
        for (i in 0 until 100) {
            cur = Files.createDirectories(cur.resolve("d$i"))
            Files.write(cur.resolve("f"), ByteArray(i))
        }
        Files.writeString(d.resolve("top.txt"), "hello")
        val fs = disk()
        assertEquals(201, fs.usedEntries)
        assertEquals(visibleUsage(fs), fs.usedEntries to fs.usedBytes)
    }

    @Test
    fun `マウントのときの数え直しは、使えない名前の項目と、その下の木を数えない（#607）`() {
        val d = Files.createDirectories(dir.resolve("disk"))
        Files.write(d.resolve("ok"), ByteArray(10))
        // 8.3 形式の短い名前の形は、どのホストでも作れ、どのホストでも使えない名前
        assertFalse(DiskNames.isValid("zz~1"))
        Files.write(d.resolve("zz~1"), ByteArray(100))
        val badDir = Files.createDirectories(d.resolve("yy~1"))
        Files.write(badDir.resolve("inner"), ByteArray(200))
        Files.createDirectories(badDir.resolve("deep"))
        // 深いところにも
        val sub = Files.createDirectories(d.resolve("sub"))
        Files.write(sub.resolve("ww~2"), ByteArray(300))
        Files.write(sub.resolve("keep"), ByteArray(7))
        val fs = disk()
        assertEquals(listOf("ok", "sub"), fs.readDirectory(DiskFileSystem.ROOT_NODE).map { it.name }.sorted())
        assertEquals(3, fs.usedEntries)
        assertEquals(10 + 7 + 3 * DiskFileSystem.ENTRY_COST, fs.usedBytes)
        assertEquals(visibleUsage(fs), fs.usedEntries to fs.usedBytes)
    }

    @Test
    fun `マウントのときの数え直しは、シンボリックリンクの先を数えない（#607）`() {
        val outside = Files.createDirectories(dir.resolve("outside"))
        Files.write(outside.resolve("secret"), ByteArray(500))
        val d = Files.createDirectories(dir.resolve("disk"))
        Files.write(d.resolve("ok"), ByteArray(10))
        assumeTrue(runCatching { Files.createSymbolicLink(d.resolve("link"), outside) }.isSuccess, "シンボリックリンクを作れるホストだけ")
        val fs = disk()
        assertEquals(1, fs.usedEntries)
        assertEquals(10 + DiskFileSystem.ENTRY_COST, fs.usedBytes)
    }

    /**
     * ディレクトリ [d] の一覧を読めなくして、元に戻す手続きを返す。できないホスト（root で動いているなど）では `null`。
     * POSIX は権限を外し、Windows は ACL で一覧を拒否する
     */
    private fun makeUnlistable(d: Path): (() -> Unit)? {
        fun listable() = runCatching { Files.newDirectoryStream(d).use { it.iterator().hasNext() } }.isSuccess
        val posix = Files.getFileAttributeView(d, java.nio.file.attribute.PosixFileAttributeView::class.java)
        if (posix != null) {
            val before = posix.readAttributes().permissions()
            posix.setPermissions(emptySet())
            val restore = { posix.setPermissions(before) }
            if (listable()) {
                restore()
                return null
            }
            return restore
        }
        val acl = Files.getFileAttributeView(d, java.nio.file.attribute.AclFileAttributeView::class.java) ?: return null
        val before = acl.getAcl()
        val deny = java.nio.file.attribute.AclEntry.newBuilder()
            .setType(java.nio.file.attribute.AclEntryType.DENY)
            .setPrincipal(acl.owner)
            .setPermissions(java.nio.file.attribute.AclEntryPermission.LIST_DIRECTORY)
            .build()
        acl.setAcl(listOf(deny) + before)
        val restore = { acl.setAcl(before) }
        if (listable()) {
            restore()
            return null
        }
        return restore
    }

    @Test
    fun `マウントのときの数え直しは、読めないディレクトリの下を数えずに続け、マウントを失敗させない（#607）`() {
        val d = Files.createDirectories(dir.resolve("disk"))
        Files.write(d.resolve("ok"), ByteArray(10))
        val locked = Files.createDirectories(d.resolve("locked"))
        Files.write(locked.resolve("inner"), ByteArray(500))
        Files.createDirectories(locked.resolve("deeper"))
        val fine = Files.createDirectories(d.resolve("fine"))
        Files.write(fine.resolve("f"), ByteArray(7))
        val restore = makeUnlistable(locked)
        assumeTrue(restore != null, "ディレクトリの一覧を読めなくできるホストだけ")
        try {
            val fs = disk()
            // 読めないディレクトリ自身は数え、その下は数えない。ほかは続けて数える
            assertEquals(4, fs.usedEntries)
            assertEquals(10 + 7 + 4 * DiskFileSystem.ENTRY_COST, fs.usedBytes)
        } finally {
            restore?.invoke()
        }
    }

    @Test
    fun `数えていないファイルを縮めても、使用量は0未満にならない（#607）`() {
        val fs = disk()
        fs.writeAll("/counted", "0123456789")
        // マウントの後に外で置いたものは数えていない
        Files.write(dir.resolve("disk/late"), ByteArray(5000))
        val late = fs.stat(p("/late")).node
        fs.setSize(late, 0)
        assertEquals(0, fs.usedBytes)
        assertEquals(1, fs.usedEntries)
    }

    @Test
    fun `数えていない項目を名前の変更で置き換えても、使用量は0未満にならない（#607）`() {
        val fs = disk()
        fs.writeAll("/a", "0123456789")
        Files.write(dir.resolve("disk/b"), ByteArray(5000))
        fs.rename(p("/a"), p("/b"), false)
        assertEquals(0, fs.usedBytes)
        assertEquals(0, fs.usedEntries)
        assertEquals(listOf("b"), fs.readDirectory(DiskFileSystem.ROOT_NODE).map { it.name })
    }

    @Test
    fun `大文字小文字だけ違う名前が2つあれば、数え直しも見せるほうだけを数え、隠れた側の下はたどらない（#607）`() {
        val d = Files.createDirectories(dir.resolve("disk"))
        assumeTrue(caseSensitive(d), "大文字小文字を区別するホストだけ")
        // 根: A（ファイル）と a（ディレクトリ。下に木がある）。見せるのは A だけ
        Files.write(d.resolve("A"), ByteArray(30))
        val hidden = Files.createDirectories(d.resolve("a"))
        Files.write(hidden.resolve("x"), ByteArray(1000))
        Files.createDirectories(hidden.resolve("y"))
        // 深いところ: sub/X と sub/x（どちらもファイル）。見せるのは X だけ
        val sub = Files.createDirectories(d.resolve("sub"))
        Files.write(sub.resolve("X"), ByteArray(7))
        Files.write(sub.resolve("x"), ByteArray(70))
        val fs = disk()
        assertEquals(listOf("A", "sub"), fs.readDirectory(DiskFileSystem.ROOT_NODE).map { it.name }.sorted())
        assertEquals(3, fs.usedEntries)
        assertEquals(30 + 7 + 3 * DiskFileSystem.ENTRY_COST, fs.usedBytes)
        assertEquals(visibleUsage(fs), fs.usedEntries to fs.usedBytes)
    }

    @Test
    fun `大文字小文字だけ違う名前の先がシンボリックリンクなら、数え直しは見せるほうを数える（#607）`() {
        val d = Files.createDirectories(dir.resolve("disk"))
        Files.write(d.resolve("a"), ByteArray(40))
        assumeTrue(
            runCatching { Files.createSymbolicLink(d.resolve("A"), d.resolve("a")) }.isSuccess && Files.list(d).use { it.count() } == 2L,
            "大文字小文字を区別し、リンクを作れるホストだけ",
        )
        val fs = disk()
        assertEquals(1, fs.usedEntries)
        assertEquals(40 + DiskFileSystem.ENTRY_COST, fs.usedBytes)
    }

    @Test
    fun `数えていない項目を消しても、使用量は0未満にならない（#607）`() {
        val fs = disk()
        // マウントの後に外で置いたものは数えていない
        Files.write(dir.resolve("disk/late"), ByteArray(5000))
        Files.createDirectories(dir.resolve("disk/lated"))
        fs.removeFile(p("/late"))
        fs.removeDirectory(p("/lated"))
        assertEquals(0, fs.usedBytes)
        assertEquals(0, fs.usedEntries)
        assertEquals(FsUsage(DiskQuota().maxBytes, 0, DiskQuota().maxBytes, DiskQuota().maxEntries.toLong(), 0), fs.usage())
    }

    @Test
    fun `大文字小文字だけ違う名前の隠れた側を消しても、使用量は0未満にならない（#607）`() {
        val d = Files.createDirectories(dir.resolve("disk"))
        assumeTrue(caseSensitive(d), "大文字小文字を区別するホストだけ")
        Files.write(d.resolve("A"), ByteArray(100))
        Files.write(d.resolve("a"), ByteArray(900))
        val fs = disk()
        assertEquals(100 + DiskFileSystem.ENTRY_COST, fs.usedBytes)
        fs.removeFile(p("/a"))
        // 隠れていた a が見えるようになる。数えていないので、消しても 0 で止まる
        assertEquals(listOf("a"), fs.readDirectory(DiskFileSystem.ROOT_NODE).map { it.name })
        fs.removeFile(p("/a"))
        assertEquals(0, fs.usedBytes)
        assertEquals(0, fs.usedEntries)
    }

    // ---- 近道と、数えた量（#1280） ----

    /** [block] が増やした、ホスト呼び出し・見た名前・段の数 */
    private fun DiskFileSystem.counted(block: () -> Unit): Triple<Long, Long, Long> {
        val (c, n, s) = Triple(ioCount.calls, ioCount.names, ioCount.segments)
        block()
        return Triple(ioCount.calls - c, ioCount.names - n, ioCount.segments - s)
    }

    @Test
    fun `2回目のstatのホスト呼び出しは、項目の数によらず、一覧しない`() {
        for (n in listOf(10, 1_000)) {
            val d = Files.createDirectories(dir.resolve("n$n/d"))
            for (i in 1..n) Files.createFile(d.resolve("f$i"))
            val fs = disk("n$n")
            // 根の属性・根の一覧・/d の属性・/d の一覧・/d/f1 の属性
            assertEquals(Triple(5L, 1L + n, 4L), fs.counted { fs.stat(p("/d/f1")) }, "$n 項目の 1 回目")
            assertEquals(Triple(3L, 0L, 3L), fs.counted { fs.stat(p("/D/F1")) }, "$n 項目の 2 回目")
            assertEquals(Triple(3L, n.toLong(), 2L), fs.counted { errno(Errno.NOENT) { fs.stat(p("/d/none")) } }, "$n 項目の、ないパス")
            // 一覧で見た名前も、次からは一覧しない
            val node = fs.stat(p("/d")).node
            assertEquals(Triple(2L, n.toLong(), 2L), fs.counted { fs.readDirectory(node) }, "$n 項目の一覧")
            assertEquals(Triple(3L, 0L, 3L), fs.counted { fs.stat(p("/d/f2")) })
        }
    }

    /** `/d` にファイル `f` だけがあるディスクを、一度引いた名前ばかりの状態にする */
    private fun knownDisk(): DiskFileSystem = disk().also {
        it.createDirectory(p("/d"))
        it.createFile(p("/d/f"))
    }

    // 数は (ホスト呼び出し, 見た名前, 段)。パスを引く分は、根と `/d` の属性（2 回・1 段）と、前に見た名前の属性（1 回・2 段）

    @Test
    fun `作る・消すは、ホスト呼び出しを1回ずつ数える`() {
        val fs = knownDisk()
        // 根・/d の属性、/d の一覧、作る
        assertEquals(Triple(4L, 1L, 4L), fs.counted { fs.createFile(p("/d/g")) })
        assertEquals(Triple(4L, 2L, 4L), fs.counted { fs.createDirectory(p("/d/s")) })
        // 根・/d・対象の属性、消す
        assertEquals(Triple(4L, 0L, 5L), fs.counted { fs.removeFile(p("/d/g")) })
        assertEquals(Triple(4L, 0L, 5L), fs.counted { fs.removeDirectory(p("/d/s")) })
    }

    @Test
    fun `開くと時刻の変更は、ホスト呼び出しを1回ずつ数える`() {
        val fs = knownDisk()
        val node = fs.stat(p("/d/f")).node
        // 属性と、開く
        assertEquals(Triple(2L, 0L, 4L), fs.counted { fs.retain(node, writable = true) })
        fs.release(node)
        // 属性と、時刻の口
        assertEquals(Triple(2L, 0L, 4L), fs.counted { fs.setTimes(node, 0, 0) })
    }

    @Test
    fun `名前の変更は、移すパスも一覧も空かの確かめも、ホスト呼び出しに数える`() {
        val fs = knownDisk()
        // 移す元を引く（3 回・3 段）、置き換え先の親を引く（2 回・1 段）、親の一覧（1 回・1 段）、移す（2 パス・4 段）
        assertEquals(Triple(8L, 1L, 9L), fs.counted { fs.rename(p("/d/f"), p("/d/h")) })
        // 大文字小文字だけ: 上の一覧の後に、前の名前の属性（1 回・2 段）と、一時的な名前を通る 2 回の移動（4 パス・8 段）
        assertEquals(Triple(11L, 1L, 15L), fs.counted { fs.rename(p("/d/h"), p("/d/H")) })
        // ファイルを置き換える: 一覧の後に、置き換え先の属性と、移す（2 パス・4 段）
        fs.createFile(p("/d/i"))
        assertEquals(Triple(9L, 2L, 11L), fs.counted { fs.rename(p("/d/i"), p("/d/H")) })
        // 空のディレクトリを置き換える: さらに、空かの確かめ（名前 1 つに数える）、退かす・移す（4 パス・8 段）、消す
        fs.createDirectory(p("/d/x"))
        fs.createDirectory(p("/d/y"))
        assertEquals(Triple(13L, 4L, 19L), fs.counted { fs.rename(p("/d/x"), p("/d/y")) })
    }

    @Test
    fun `後片付けはホスト呼び出しに数えない`() {
        val fs = disk()
        val node = fs.writeAll("/f", "x")
        fs.retain(node, writable = true)
        assertEquals(Triple(0L, 0L, 0L), fs.counted { fs.release(node) })
        fs.retain(node, writable = true)
        assertEquals(Triple(0L, 0L, 0L), fs.counted { fs.retire() })
    }

    @Test
    fun `一度見た名前を外で消す・作り直す・種類を変えると、すぐ見える`() {
        val fs = disk()
        val file = dir.resolve("disk/f")
        val node = fs.writeAll("/f", "one")
        Files.delete(file)
        errno(Errno.NOENT) { fs.stat(p("/f")) }
        Files.writeString(file, "again")
        assertEquals("again", fs.readAll(fs.stat(p("/f")).node))
        // ファイル → ディレクトリ
        Files.delete(file)
        Files.createDirectory(file)
        Files.writeString(file.resolve("x"), "x")
        val replaced = fs.stat(p("/f"))
        assertEquals(FileType.DIRECTORY, replaced.type)
        assertTrue(replaced.node != node)
        errno(Errno.STALE) { fs.statNode(node) }
        assertEquals("x", fs.readAll(fs.stat(p("/f/x")).node))
        // ディレクトリ → ファイル
        Files.delete(file.resolve("x"))
        Files.delete(file)
        Files.writeString(file, "file")
        errno(Errno.NOTDIR) { fs.stat(p("/f/x")) }
        assertEquals("file", fs.readAll(fs.stat(p("/f")).node))
    }

    /** 大文字小文字だけの名前の変更を、外で行う（一時的な名前を通す） */
    private fun renameOutside(from: String, to: String) {
        val temp = dir.resolve("disk/temp")
        Files.move(dir.resolve("disk/$from"), temp)
        Files.move(temp, dir.resolve("disk/$to"))
    }

    @Test
    fun `一度見た名前の大文字小文字を外で変えても引け、名前の変更は今のホストの名前で決める`() {
        val fs = disk()
        val node = fs.writeAll("/a", "x")
        renameOutside("a", "A")
        assertEquals(node, fs.stat(p("/a")).node)
        assertEquals("x", fs.readAll(node))
        assertEquals(listOf("A"), fs.readDirectory(DiskFileSystem.ROOT_NODE).map { it.name })
        // 表は A、ホストは a: A への変更を「何もしない」と誤らない
        renameOutside("A", "a")
        fs.rename(p("/a"), p("/A"))
        assertEquals(listOf("A"), hostNames())
        assertEquals(node, fs.stat(p("/a")).node)
    }

    @Test
    fun `一度見たディレクトリをジャンクションに置き換えると、見えなくなる`() {
        val outside = Files.createDirectories(dir.resolve("outside"))
        Files.writeString(outside.resolve("x"), "secret")
        val fs = disk()
        fs.createDirectory(p("/d"))
        fs.writeAll("/d/x", "mine")
        fs.stat(p("/d/x"))
        Files.delete(dir.resolve("disk/d/x"))
        Files.delete(dir.resolve("disk/d"))
        junction(dir.resolve("disk/d"), outside)
        errno(Errno.NOENT) { fs.stat(p("/d")) }
        errno(Errno.NOENT) { fs.stat(p("/d/x")) }
    }

    @Test
    fun `一度見たファイルをシンボリックリンクに置き換えると、見えなくなる`() {
        val outside = Files.writeString(dir.resolve("outside"), "secret")
        val fs = disk()
        fs.writeAll("/f", "mine")
        Files.delete(dir.resolve("disk/f"))
        assumeTrue(runCatching { Files.createSymbolicLink(dir.resolve("disk/f"), outside) }.isSuccess, "シンボリックリンクを作れるホストだけ")
        errno(Errno.NOENT) { fs.stat(p("/f")) }
    }

    @Test
    fun `一度見た後に大文字小文字違いが外から足されたら、次の一覧からそちらを選ぶ`() {
        val fs = disk()
        fs.writeAll("/a", "lower")
        assumeTrue(
            runCatching { Files.writeString(dir.resolve("disk/A"), "upper") }.isSuccess && hostNames().size == 2,
            "大文字小文字を区別するホストだけ",
        )
        assertEquals("lower", fs.readAll(fs.stat(p("/a")).node))
        assertEquals(listOf("A"), fs.readDirectory(DiskFileSystem.ROOT_NODE).map { it.name })
        assertEquals("upper", fs.readAll(fs.stat(p("/a")).node))
    }

    @Test
    fun `読めないディレクトリの一覧と、その中の初めて見る名前はACCES`() {
        val fs = disk()
        fs.createDirectory(p("/d"))
        val host = dir.resolve("disk/d")
        val node = fs.stat(p("/d")).node
        assumeTrue(runCatching { Files.setPosixFilePermissions(host, emptySet()) }.isSuccess, "POSIX の権限があるホストだけ")
        try {
            assumeTrue(runCatching { Files.newDirectoryStream(host).close() }.isFailure, "root では読める")
            errno(Errno.ACCES) { fs.readDirectory(node) }
            errno(Errno.ACCES) { fs.stat(p("/d/x")) }
        } finally {
            Files.setPosixFilePermissions(host, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `パスは128段まで通り、129段はどの操作でもホストに触らずにNAMETOOLONG`() {
        val deepest = "/d".repeat(DiskFileSystem.MAX_DEPTH)
        Files.createDirectories(dir.resolve("disk/" + deepest.substring(1)))
        val fs = disk()
        fs.writeAll("/f", "x")
        val bottom = fs.stat(p(deepest))
        assertEquals(FileType.DIRECTORY, bottom.type)
        fs.removeDirectory(p(deepest))
        fs.createDirectory(p(deepest))
        val over = p("$deepest/x")
        val ops = listOf<() -> Unit>(
            { fs.stat(over) }, { fs.createFile(over) }, { fs.createDirectory(over) }, { fs.removeFile(over) }, { fs.removeDirectory(over) },
            { fs.rename(p("/f"), over) }, { fs.rename(over, p("/g")) },
        )
        for ((i, op) in ops.withIndex()) assertEquals(Triple(0L, 0L, 0L), fs.counted { errno(Errno.NAMETOOLONG, op) }, "$i 番目")
    }

    @Test
    fun `名前の変更で128段を超えたものは、パスで引けないが、開いたものは使え、浅く戻せば引ける`() {
        val fs = disk()
        Files.createDirectories(dir.resolve("disk/top" + "/d".repeat(DiskFileSystem.MAX_DEPTH - 2)))
        val inner = "/d".repeat(DiskFileSystem.MAX_DEPTH - 2) + "/f"
        val node = fs.writeAll("/top$inner", "deep")
        fs.createDirectory(p("/a"))
        fs.rename(p("/top"), p("/a/top"))
        errno(Errno.NAMETOOLONG) { fs.stat(p("/a/top$inner")) }
        assertEquals("deep", fs.readAll(node))
        // 4,096 バイトに収まるので、保存するパスは返す（段の数では断らない。#1436）
        assertEquals(p("/a/top$inner"), fs.pathHint(node))
        fs.rename(p("/a/top"), p("/top"))
        assertEquals(node, fs.stat(p("/top$inner")).node)
    }
}
