package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.random.Random

class IdentitySetTest {
    @Test
    fun `大きくしながら移している途中も、入れたものを二度入れない`() {
        val set = IdentitySet()
        val expected = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val objects = List(50_000) { Any() }
        val random = Random(1095)
        // 入れたものを何度も入れ直す（移している途中の古い表にだけあるものも含む）
        repeat(200_000) {
            val o = objects[random.nextInt(if (it < 100_000) it / 2 + 1 else objects.size)]
            assertEquals(expected.add(o), set.add(o))
        }
        assertEquals(expected.size, set.count)
        // 残りも入れ、もう一度入れても増えない
        for (o in objects) assertEquals(expected.add(o), set.add(o))
        for (o in objects) assertFalse(set.add(o), "全部入っているはず")
        assertEquals(objects.size, set.count)
    }

    @Test
    fun `同じ値でも別のオブジェクトは別に数え、clear で空になる`() {
        val set = IdentitySet()
        val a = String(charArrayOf('x'))
        val b = String(charArrayOf('x'))
        assertTrue(set.add(a))
        assertTrue(set.add(b))
        assertFalse(set.add(a))
        assertEquals(2, set.count)
        set.clear()
        assertEquals(0, set.count)
        assertTrue(set.add(a))
    }
}
