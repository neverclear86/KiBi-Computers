package pro.ikili.kibicomputers.core.kernel.vfs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.HostFuel
import pro.ikili.kibicomputers.core.runtime.HostWork

/** p1 と p2 が共有する、基点からパスを辿る [PathTarget.resolve]（#1216） */
class PathTargetTest {
    private val base = VfsPath.parse("/disk")

    private fun resolve(text: String): PathTarget = PathTarget.resolve(base, text, HostWork())

    @Test
    fun `正規化したパスと、正規化の前の最後の名前と、末尾の斜線を持つ`() {
        val t = resolve("a//b/")
        assertEquals(VfsPath.parse("/disk/a/b"), t.path)
        assertEquals("b", t.lastName)
        assertTrue(t.trailingSlash)
        assertFalse(t.lastIsDot)

        val plain = resolve("a/b")
        assertEquals("b", plain.lastName)
        assertFalse(plain.trailingSlash)
    }

    @Test
    fun `最後の名前がドットなら、正規化の後でもそれと分かる`() {
        val dot = resolve("a/.")
        assertEquals(VfsPath.parse("/disk/a"), dot.path)
        assertEquals(".", dot.lastName)
        assertTrue(dot.lastIsDot)

        val up = resolve("a/b/../")
        assertEquals(VfsPath.parse("/disk/a"), up.path)
        assertEquals("..", up.lastName)
        assertTrue(up.lastIsDot)
        assertTrue(up.trailingSlash)

        val self = resolve(".")
        assertEquals(base, self.path)
        assertTrue(self.lastIsDot)
        assertFalse(self.trailingSlash, "1 文字は末尾の斜線と見ない")
    }

    @Test
    fun `誤りはresolveBeneathと同じ`() {
        assertErrno(Errno.NOENT) { resolve("") }
        assertErrno(Errno.NOTCAPABLE) { resolve("..") }
        assertErrno(Errno.NOTCAPABLE) { resolve("/disk/a") }
    }

    @Test
    fun `基点の段と文字列の段の分を払い、断られるパスでも払う（#1280）`() {
        fun segments(text: String): Long {
            val work = HostWork()
            try {
                PathTarget.resolve(base, text, work)
            } catch (_: FsException) {
                // 断られても払う
            }
            return work.take() / HostFuel.PATH_SEGMENT
        }
        assertEquals(2, segments("a"))
        assertEquals(4, segments("a/b/c"))
        assertEquals(4, segments("../../.."))
        assertEquals(1L + VfsPath.MAX_PATH_BYTES + 1, segments("/".repeat(100_000)), "長すぎるパスは頭打ち")
    }
}
