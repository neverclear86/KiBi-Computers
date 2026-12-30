package pro.ikili.kibicomputers.core.kernel.vfs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.runtime.HostWork
import java.nio.file.Path

/** ホストのディスクの I/O を、今のスレッドのプロセスに払わせる [HostIoPayer]（#1280） */
class HostIoPayerTest {
    @Test
    fun `例外で抜けても前の払う先に戻る`() {
        val outer = HostWork()
        val inner = HostWork()
        HostIoPayer.with(outer) {
            assertThrows<IllegalStateException> { HostIoPayer.with(inner) { error("失敗") } }
            assertSame(outer, HostIoPayer.work)
        }
        assertNull(HostIoPayer.work)
    }

    @Test
    fun `払う先のあるスレッドの分だけを、失敗した操作でも払う`(@TempDir dir: Path) {
        val fs = DiskFileSystem.open(dir.resolve("disk"))
        val work = HostWork()
        fs.createFile(VfsPath.parse("/a"))
        assertEquals(0, work.take(), "払う先のないスレッド（起動・復元）の分は捨てる")
        HostIoPayer.with(work) {
            val before = fs.ioCount.fuel
            assertThrows<FsException> { fs.stat(VfsPath.parse("/none")) }
            val paid = work.take()
            assertTrue(paid > 0)
            assertEquals(fs.ioCount.fuel - before, paid)
        }
        fs.stat(VfsPath.parse("/a"))
        assertEquals(0, work.take())
        fs.retire()
    }
}
