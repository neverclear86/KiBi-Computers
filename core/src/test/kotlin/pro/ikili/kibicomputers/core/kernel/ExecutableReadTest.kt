package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.process.ProcessDriverFactory
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.Shebang
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FileStat
import pro.ikili.kibicomputers.core.kernel.vfs.FileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.FakeModule
import java.time.Duration
import pro.ikili.kibicomputers.core.runtime.HostFuel
import pro.ikili.kibicomputers.core.runtime.HostWork
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** 実行ファイルの読み方（#1267）: stat の大きさの配列に直接読み、読む間に伸び縮みしたファイルは実際の中身に合わせる */
class ExecutableReadTest {
    private val limit = Duration.ofSeconds(60)
    private val max = MachineLimits.MAX_EXECUTABLE_BYTES

    /** パスの stat の大きさを [claimed] と見せるファイルシステム（開く前の stat の後に、中身が変わったのと同じ） */
    private class StaleSize(private val inner: FileSystem, private val claimed: Long) : FileSystem by inner {
        override fun stat(path: VfsPath): FileStat = inner.stat(path).let { if (path.isRoot) it else it.copy(size = claimed) }
    }

    /** [content] を置き、大きさを [claimed] と見せて exec する。読み込んだ [Program] を返す */
    private fun exec(content: ByteArray, claimed: Long = content.size.toLong()): Program = Harness().use { h ->
        val fs = TestMemoryFileSystem()
        fs.write(fs.createFile(VfsPath.parse("/x")), 0, content, 0, content.size)
        h.runtime.define(content, FakeModule.builder().fuelMetered().build())
        val m = h.machine()
        m.vfs.mount(VfsPath.ROOT, StaleSize(fs, claimed), readOnly = true, source = "test:root")
        lateinit var loaded: Program
        m.exec("/x", ProcessDriverFactory { p ->
            loaded = p
            TestDriver(ProcessKind.BLOCKING) { StepResult.Exit(0) }
        })
        m.stop()
        m.awaitTerminationOrFail()
        loaded
    }

    private fun content(size: Int) = ByteArray(size) { (it * 31 + it / 251).toByte() }.also { if (size > 0) it[0] = 1 }

    private fun assertReads(size: Int, claimed: Long) {
        val content = content(size)
        assertArrayEquals(content, exec(content, claimed).sourceBytes, "size=$size claimed=$claimed")
    }

    @Test
    fun `statの大きさどおりでも、伸びていても縮んでいても、実際の中身を読む`() = timeout(limit) {
        for (size in listOf(3, 300, 5_000, 200_000)) {
            for (claimed in listOf(size.toLong(), 0L, 1L, size - 1L, size + 1L, size * 3L)) assertReads(size, claimed)
        }
    }

    @Test
    fun `上限ちょうどは読め、超えるとstatがどう見えてもFBIG`() = timeout(limit) {
        assertReads(max, max.toLong())
        assertReads(max, 0)
        for (claimed in listOf(max + 1L, max.toLong(), 0L)) {
            val e = assertThrows<FsException> { exec(content(max + 1), claimed) }
            assertEquals(Errno.FBIG, e.errno, "claimed=$claimed")
        }
        // stat だけが大きいもの（開く前に縮んだ）も、確保する前に断る
        assertEquals(Errno.FBIG, assertThrows<FsException> { exec(content(10), Long.MAX_VALUE) }.errno)
    }

    /** `/名前` を解く分（基点の根と文字列の 2 段。#1280） */
    private val pathFuel = 2 * HostFuel.PATH_SEGMENT

    /** 根にある実行ファイルを 1 つ読む燃料: パスを解く分と、読み取りとハッシュの分（頭（シバンの行の上限）と、残り） */
    private fun readFuel(size: Int): Long =
        pathFuel + HostFuel.bytes(Shebang.MAX_LINE_BYTES.toLong()) + HostFuel.bytes(maxOf(0L, size.toLong() - Shebang.MAX_LINE_BYTES))

    @Test
    fun `execの燃料は大きさに比例し、共有の読み込みに当たっても、断られても払う（#1268）`() = timeout(limit) {
        Harness().use { h ->
            val fs = TestMemoryFileSystem()
            fun put(path: String, bytes: ByteArray) = fs.write(fs.createFile(VfsPath.parse(path)), 0, bytes, 0, bytes.size)
            val sizes = listOf(3, 256, 257, 5_000, 200_000)
            for (size in sizes) {
                put("/b$size", content(size))
                h.runtime.define(content(size), FakeModule.builder().fuelMetered().build())
            }
            put("/bad", content(1_000).also { it[0] = 2 })
            put("/s1", "#!/b5000\n".toByteArray())
            put("/s2", "#!/s1\n".toByteArray() + ByteArray(10_000))
            put("/huge", content(max + 1))
            val m = h.machine()
            m.vfs.mount(VfsPath.ROOT, fs, readOnly = true, source = "test:root")
            val exits = ProcessDriverFactory { TestDriver(ProcessKind.BLOCKING) { StepResult.Exit(0) } }
            val work = HostWork()
            fun fuel(path: String): Long {
                try {
                    m.exec(path, exits, work = work)
                } catch (_: FsException) {
                    // 断られても、読んだ分は払う
                }
                return work.take()
            }
            for (size in sizes) repeat(2) { assertEquals(readFuel(size), fuel("/b$size"), "$size バイト、${it + 1} 回目") }
            assertEquals(readFuel(1_000), fuel("/bad"), "WASM として読めない")
            assertEquals(2 * readFuel(0) + readFuel(5_000), fuel("/s2"), "シバンの段ごとに頭の分")
            assertEquals(readFuel(0), fuel("/huge"), "大きすぎて断るなら頭の分だけ")
            assertEquals(pathFuel, fuel("/none"), "ないファイルは、パスを解く分だけ")
            m.stop()
            m.awaitTerminationOrFail()
        }
    }

    @Test
    fun `読む間に伸びた分も払う（#1268）`() = timeout(limit) {
        Harness().use { h ->
            val content = content(200_000)
            val fs = TestMemoryFileSystem()
            fs.write(fs.createFile(VfsPath.parse("/x")), 0, content, 0, content.size)
            h.runtime.define(content, FakeModule.builder().fuelMetered().build())
            val m = h.machine()
            m.vfs.mount(VfsPath.ROOT, StaleSize(fs, 0), readOnly = true, source = "test:root")
            val work = HostWork()
            m.exec("/x", ProcessDriverFactory { TestDriver(ProcessKind.BLOCKING) { StepResult.Exit(0) } }, work = work)
            val fuel = work.take()
            // 伸ばすたびに倍にするので、確保した大きさ（中身の 2 倍まで）で払う
            assertTrue(fuel in readFuel(200_000)..2 * readFuel(200_000), "$fuel")
            m.stop()
            m.awaitTerminationOrFail()
        }
    }

    @Test
    fun `スクリプトには大きさの上限をかけない`() = timeout(limit) {
        Harness().use { h ->
            val fs = TestMemoryFileSystem()
            val interpreter = content(100)
            val script = "#!/i\n".toByteArray() + ByteArray(max + 1)
            for ((name, bytes) in listOf("/i" to interpreter, "/x" to script)) fs.write(fs.createFile(VfsPath.parse(name)), 0, bytes, 0, bytes.size)
            h.runtime.define(interpreter, FakeModule.builder().fuelMetered().build())
            val m = h.machine()
            m.vfs.mount(VfsPath.ROOT, fs, readOnly = true, source = "test:root")
            lateinit var loaded: Program
            m.exec("/x", ProcessDriverFactory { p ->
                loaded = p
                TestDriver(ProcessKind.BLOCKING) { StepResult.Exit(0) }
            })
            assertArrayEquals(interpreter, loaded.sourceBytes)
            m.stop()
            m.awaitTerminationOrFail()
        }
    }
}
