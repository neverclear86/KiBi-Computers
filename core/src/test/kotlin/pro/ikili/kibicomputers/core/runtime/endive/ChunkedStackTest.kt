package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ChunkedStackTest {
    @Test
    fun `積んだ逆の順に取り出す`() {
        val s = ChunkedStack()
        val items = List(ChunkedStack.CHUNK * 3 + 5) { Any() }
        items.forEach { s.push(it) }
        for (o in items.asReversed()) assertSame(o, s.pop())
        assertTrue(s.isEmpty())
        assertThrows<NoSuchElementException> { s.pop() }
    }

    @Test
    fun `大きくするときは塊を1つ作るだけで、境目で積む・取り出すを繰り返しても作り直さない`() {
        val s = ChunkedStack()
        repeat(ChunkedStack.CHUNK * 4) { s.push(Any()) }
        assertEquals(ChunkedStack.CHUNK * 4L, s.allocatedSlots)
        // 塊の境目をまたいで積む・取り出すを繰り返す（予備の塊を使う）
        repeat(100) {
            s.push(Any())
            s.pop()
            s.pop()
            s.push(Any())
        }
        assertEquals(ChunkedStack.CHUNK * 5L, s.allocatedSlots)
        // 空にしてから積み直しても、予備の塊を使う
        repeat(ChunkedStack.CHUNK * 4) { s.pop() }
        assertTrue(s.isEmpty())
        s.push(Any())
        assertEquals(ChunkedStack.CHUNK * 5L, s.allocatedSlots)
    }

    @Test
    fun `clearで空になる`() {
        val s = ChunkedStack()
        repeat(ChunkedStack.CHUNK + 1) { s.push(Any()) }
        s.clear()
        assertTrue(s.isEmpty())
        val o = Any()
        s.push(o)
        assertSame(o, s.pop())
    }
}
