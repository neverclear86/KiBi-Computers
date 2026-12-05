package pro.ikili.kibicomputers.core.kernel.vfs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** p1 と p2 が共有する、基点からパスを辿る [PathTarget.resolve]（#1216） */
class PathTargetTest {
    private val base = VfsPath.parse("/disk")

    @Test
    fun `正規化したパスと、正規化の前の最後の名前と、末尾の斜線を持つ`() {
        val t = PathTarget.resolve(base, "a//b/")
        assertEquals(VfsPath.parse("/disk/a/b"), t.path)
        assertEquals("b", t.lastName)
        assertTrue(t.trailingSlash)
        assertFalse(t.lastIsDot)

        val plain = PathTarget.resolve(base, "a/b")
        assertEquals("b", plain.lastName)
        assertFalse(plain.trailingSlash)
    }

    @Test
    fun `最後の名前がドットなら、正規化の後でもそれと分かる`() {
        val dot = PathTarget.resolve(base, "a/.")
        assertEquals(VfsPath.parse("/disk/a"), dot.path)
        assertEquals(".", dot.lastName)
        assertTrue(dot.lastIsDot)

        val up = PathTarget.resolve(base, "a/b/../")
        assertEquals(VfsPath.parse("/disk/a"), up.path)
        assertEquals("..", up.lastName)
        assertTrue(up.lastIsDot)
        assertTrue(up.trailingSlash)

        val self = PathTarget.resolve(base, ".")
        assertEquals(base, self.path)
        assertTrue(self.lastIsDot)
        assertFalse(self.trailingSlash, "1 文字は末尾の斜線と見ない")
    }

    @Test
    fun `誤りはresolveBeneathと同じ`() {
        assertErrno(Errno.NOENT) { PathTarget.resolve(base, "") }
        assertErrno(Errno.NOTCAPABLE) { PathTarget.resolve(base, "..") }
        assertErrno(Errno.NOTCAPABLE) { PathTarget.resolve(base, "/disk/a") }
    }
}
