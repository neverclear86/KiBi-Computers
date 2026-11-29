package pro.ikili.kibicomputers.core.kernel.sched

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GcRecountHeapBudgetTest {
    @Test
    fun `上限に当たったものは当たった順に並び、後から来た小さいものは追い越さない`() {
        val budget = GcRecountHeapBudget(limit = { 100 })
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
        // 持っているものがなくても、先頭の big が数えるまでは後ろの small は数えない
        assertFalse(budget.tryReserve(10, small))
        assertEquals(2, budget.waitingNow)
        assertTrue(budget.tryReserve(60, big))
        assertEquals(1, budget.waitingNow)
        assertTrue(budget.tryReserve(10, small))
        assertEquals(0, budget.waitingNow)
        assertEquals(70L, budget.reservedNow)
        assertEquals(2, budget.walksNow)
    }

    @Test
    fun `持っているものがないときに来た大きいものも、並んだ先頭を追い越さない`() {
        val budget = GcRecountHeapBudget(limit = { 100 })
        assertTrue(budget.tryReserve(80, Any()))
        var head = Any()
        assertFalse(budget.tryReserve(80, head))
        // 持っているものがなくなるたびに新しい大きいものが来ても、先に取るのはいつも列の先頭（先頭が何度も追い越されない）
        repeat(5) {
            budget.release(80)
            assertEquals(0, budget.walksNow)
            val newcomer = Any()
            assertFalse(budget.tryReserve(80, newcomer))
            assertTrue(budget.tryReserve(80, head))
            assertEquals(1, budget.waitingNow)
            head = newcomer
        }
    }

    @Test
    fun `上限の64分の1以下の小さいものは、列に並んだものを追い越して数えるが、上限を超えるなら並ぶ`() {
        val budget = GcRecountHeapBudget(limit = { 6400 })
        val a = Any()
        val big = Any()
        val small = Any()
        val mid = Any()
        assertTrue(budget.tryReserve(5000, a))
        assertFalse(budget.tryReserve(5000, big))
        // 小さい（6400 / 64 = 100 以下）ものは、上限に収まれば、並んだ big を追い越す
        assertTrue(budget.tryReserve(100, small))
        assertEquals(1, budget.waitingNow)
        assertEquals(5100L, budget.reservedNow)
        // 小さくないものは、空きがあっても big の後ろに並ぶ
        assertFalse(budget.tryReserve(200, mid))
        assertEquals(2, budget.waitingNow)
        budget.release(100)
        budget.release(5000)
        // 持っているものがなくても、先頭の big より先には数えない
        assertFalse(budget.tryReserve(200, mid))
        assertTrue(budget.tryReserve(5000, big))
        assertTrue(budget.tryReserve(200, mid))
        assertEquals(0, budget.waitingNow)
    }

    @Test
    fun `小さいものも、上限を超えるなら並び、先に並んだものの後ろになる`() {
        val budget = GcRecountHeapBudget(limit = { 6400 })
        val a = Any()
        val big = Any()
        val small = Any()
        assertTrue(budget.tryReserve(6350, a))
        assertFalse(budget.tryReserve(5000, big))
        // 6350 + 100 は上限を超える
        assertFalse(budget.tryReserve(100, small))
        assertEquals(2, budget.waitingNow)
        assertEquals(6350L, budget.reservedNow)
    }

    @Test
    fun `並んだままやめたものは列から外し、次が取れる`() {
        val budget = GcRecountHeapBudget(limit = { 100 })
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

    @Test
    fun `長く試し直していない先頭は、後ろを止めない`() {
        var t = 0L
        val budget = GcRecountHeapBudget({ 100 }, { t })
        val a = Any()
        val paused = Any()
        val next = Any()
        assertTrue(budget.tryReserve(80, a))
        assertFalse(budget.tryReserve(80, paused))
        budget.release(80)
        t += GcRecountHeapBudget.STALE_NANOS
        // まだ STALE_NANOS 以内: 止める
        assertFalse(budget.tryReserve(80, next))
        t += 1
        // paused は STALE_NANOS より長く試し直していない（一時停止の台など）: next は追い越す
        assertTrue(budget.tryReserve(80, next))
        assertEquals(1, budget.waitingNow)
        // paused が試し直せば（next がまだ持っているので数えられない）、並んだ位置のまま先頭に戻る
        assertFalse(budget.tryReserve(80, paused))
        budget.release(80)
        assertFalse(budget.tryReserve(80, Any()))
        assertTrue(budget.tryReserve(80, paused))
        assertEquals(1, budget.waitingNow)
    }
}
