package pro.ikili.kibicomputers.core.kernel.process

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** 退避の配列が伸びる分の勘定（#1279）。上限と参照の並びは `AsyncRefStackTest` */
class AsyncStackTest {
    private class Budget(val limit: Long = Long.MAX_VALUE) : AsyncStackBudget {
        var bytes = 0L
        var calls = 0

        override fun reserve(bytes: Long) {
            calls++
            check(this.bytes + bytes <= limit) { "断った" }
            this.bytes += bytes
        }
    }

    @Test
    fun `配列が 512 個より伸びた分だけを数え、取り出しても積み直しても増えない`() {
        val budget = Budget()
        val stack = AsyncStack()
        repeat(512) { stack.push(it.toLong(), budget) }
        repeat(512) { stack.pushRef(it, budget) }
        assertEquals(0, budget.calls)
        stack.push(512, budget)
        assertEquals(512 * 8L, budget.bytes)
        repeat(1000) { stack.push(it.toLong(), budget) }
        assertEquals((2048 - 512) * 8L, budget.bytes)
        stack.pushRef(512, budget)
        assertEquals((2048 - 512 + 512) * 8L, budget.bytes, "参照の並びも数える")
        val before = budget.bytes
        repeat(1513) { stack.pop() }
        repeat(1513) { stack.push(it.toLong(), budget) }
        stack.copyForSnapshot()
        assertEquals(before, budget.bytes)
        repeat(AsyncStack.MAX_VALUES - 1513) { stack.push(0, budget) }
        assertEquals((AsyncStack.MAX_VALUES - 512 + 512) * 8L, budget.bytes)
    }

    @Test
    fun `数えられなければ伸ばさず、積んだ値は残る`() {
        val budget = Budget(limit = 512 * 8L)
        val stack = AsyncStack()
        repeat(1024) { stack.push(it.toLong(), budget) }
        assertThrows<IllegalStateException> { stack.push(1024, budget) }
        assertArrayEquals(LongArray(1024) { it.toLong() }, stack.toLongArray())
        assertEquals(512 * 8L, budget.bytes)
    }
}
