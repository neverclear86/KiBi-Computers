package pro.ikili.kibicomputers.core.kernel.sched

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GcRecountHeapBudgetTest {
    @Test
    fun `上限に当たったものは当たった順に並び、後から来た小さいものは追い越さない`() {
        val budget = GcRecountHeapBudget { 100 }
        val a = Any()
        val big = Any()
        val small = Any()
        assertTrue(budget.tryReserve(60, a))
        assertFalse(budget.tryReserve(60, big))
        // 空きはあるが、先に並んだ big がいるので取らない
        assertFalse(budget.tryReserve(10, small))
        assertEquals(2, budget.waitingNow)
        // 試し直しても並び直さない
        assertFalse(budget.tryReserve(60, big))
        assertEquals(2, budget.waitingNow)
        budget.release(60)
        // 持っているものがなければ、列のどこにいても許す（先頭が試し直さなくなっても止まらない）
        assertTrue(budget.tryReserve(10, small))
        assertEquals(1, budget.waitingNow)
        assertTrue(budget.tryReserve(60, big))
        assertEquals(0, budget.waitingNow)
        assertEquals(70L, budget.reservedNow)
        assertEquals(2, budget.walksNow)
    }

    @Test
    fun `並んだままやめたものは列から外し、次が取れる`() {
        val budget = GcRecountHeapBudget { 100 }
        val a = Any()
        val gone = Any()
        val next = Any()
        assertTrue(budget.tryReserve(90, a))
        assertFalse(budget.tryReserve(50, gone))
        assertFalse(budget.tryReserve(5, next))
        budget.cancel(gone)
        assertEquals(1, budget.waitingNow)
        assertTrue(budget.tryReserve(5, next))
        assertEquals(0, budget.waitingNow)
        assertEquals(2, budget.takeMaxWalks())
    }
}
