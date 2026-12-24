package pro.ikili.kibicomputers.core.testing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class KnownDifferencesTest {
    private val known = KnownDifferences {
        differ("上流の誤り", 1271, listOf("a", "b"))
        mayDiffer("JIT で変わる", null, listOf("c"))
    }

    @Test
    fun `一覧とちょうど同じ失敗だけを通し、載っていない失敗と、載っているのに通ったものは落とす`() {
        assertNull(known.mismatch(mapOf("a" to "x", "b" to "y")))
        assertNull(known.mismatch(mapOf("a" to "x", "b" to "y", "c" to "z")))
        val unexpected = known.mismatch(mapOf("a" to "x", "b" to "y", "d" to "違う値"))!!
        assertTrue(unexpected.contains("d: 違う値"), unexpected)
        val fixed = known.mismatch(mapOf("a" to "x"))!!
        assertTrue(fixed.contains("b: 上流の誤り（#1271）"), fixed)
        assertThrows<AssertionError> { known.assertMatches(emptyMap()) }
    }

    @Test
    fun `失敗の文を決めた差は、別の所で落ちるようになったら落とす`() {
        val pinned = KnownDifferences {
            differ("名前だけ", null, listOf("a"))
            differAt("場所まで", 76, mapOf("b" to "x.rs:46:18:"))
        }
        assertEquals(setOf("a"), pinned.unpinned)
        assertNull(pinned.mismatch(mapOf("a" to "何でも", "b" to "panicked at x.rs:46:18: NOTSUP")))
        val moved = pinned.mismatch(mapOf("a" to "何でも", "b" to "panicked at x.rs:40:5: INVAL"))!!
        assertTrue(moved.contains("b: 期待する部分「x.rs:46:18:」がない: panicked at x.rs:40:5: INVAL"), moved)
        val fixed = pinned.mismatch(mapOf("a" to "何でも"))!!
        assertTrue(fixed.contains("b: 場所まで（#76）"), fixed)
        assertThrows<IllegalArgumentException> { KnownDifferences { differAt("空の文", null, mapOf("a" to "")) } }
    }

    @Test
    fun `同じ名前を 2 回は挙げられない`() {
        assertThrows<IllegalArgumentException> {
            KnownDifferences {
                differ("1", 1, listOf("a"))
                differ("2", 2, listOf("a"))
            }
        }
        assertThrows<IllegalArgumentException> {
            KnownDifferences {
                differ("1", 1, listOf("a"))
                differAt("2", 2, mapOf("a" to "x"))
            }
        }
    }
}
