package pro.ikili.kibicomputers.core.kernel.sched

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GcRecountHeapBudgetTest {
    @Test
    fun `上限に当たったものは当たった順に並び、後から来たものは先に並んだものの分の空きを残せるときだけ取る`() {
        val budget = GcRecountHeapBudget(limit = { 100 })
        val a = Any()
        val big = Any()
        val small = Any()
        assertTrue(budget.tryReserve(60, a))
        assertFalse(budget.tryReserve(60, big))
        // 空きはあるが、先に並んだ big の分（60）を残せない（60 + 60 + 10 > 100）ので取らない
        assertFalse(budget.tryReserve(10, small))
        assertEquals(2, budget.waitingNow)
        // 試し直しても並び直さない
        assertFalse(budget.tryReserve(60, big))
        assertEquals(2, budget.waitingNow)
        budget.release(60)
        // 先頭の big の分を残しても収まる（0 + 60 + 10 <= 100）ので、後ろの small も取る（#1122。試し直す順によらない）
        assertTrue(budget.tryReserve(10, small))
        assertEquals(1, budget.waitingNow)
        // big の分は残っている
        assertTrue(budget.tryReserve(60, big))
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
        // 先頭の big の分を残しても収まる（0 + 5000 + 200 <= 6400）ので、後ろの mid も取り、big の分は残る（#1122）
        assertTrue(budget.tryReserve(200, mid))
        assertTrue(budget.tryReserve(5000, big))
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

    @Test
    fun `小さいものが途切れずに来ても、先頭は決まった回数のうちに取れる`() {
        assertHeadTakenUnderSmallStream(6000)
    }

    @Test
    fun `小さいものが途切れずに来ても、上限より大きい先頭は決まった回数のうちに取れる`() {
        assertHeadTakenUnderSmallStream(7000)
    }

    /**
     * #1122 の症状 1: 上限 6400 で小さいもの（100）5 つが持ち、[headBytes] の先頭が並ぶ。1 tick（50 ms）ごとに小さいもの 1 つが返り、
     * 新しい小さいものが来る。先頭は、追い越しの幅（[GcRecountHeapBudget.OVERTAKE_NANOS]）と持っているものが返るまでのうちに取れる
     */
    private fun assertHeadTakenUnderSmallStream(headBytes: Long) {
        var t = 0L
        val budget = GcRecountHeapBudget({ 6400 }, { t })
        val holders = ArrayDeque<Any>()
        repeat(5) {
            val s = Any()
            assertTrue(budget.tryReserve(100, s))
            holders.addLast(s)
        }
        val head = Any()
        assertFalse(budget.tryReserve(headBytes, head))
        val tick = 50_000_000L
        val bound = (GcRecountHeapBudget.OVERTAKE_NANOS / tick).toInt() + 5 + 2
        var taken = -1
        for (i in 1..bound) {
            t += tick
            if (holders.isNotEmpty()) {
                holders.removeFirst()
                budget.release(100)
            }
            val s = Any()
            if (budget.tryReserve(100, s)) holders.addLast(s) else budget.cancel(s)
            if (budget.tryReserve(headBytes, head)) {
                taken = i
                break
            }
        }
        assertTrue(taken > 0, "先頭が $bound 回のうちに取れなかった")
        assertEquals(0, budget.waitingNow)
    }

    @Test
    fun `全部収まる並んだものは、試し直す順によらず1回りで全部取れる`() {
        val budget = GcRecountHeapBudget(limit = { 100 })
        val a = Any()
        val b = Any()
        val c = Any()
        assertTrue(budget.tryReserve(90, Any()))
        assertFalse(budget.tryReserve(30, a))
        assertFalse(budget.tryReserve(30, b))
        assertFalse(budget.tryReserve(30, c))
        assertEquals(3, budget.waitingNow)
        budget.release(90)
        // 列の逆順に試し直しても、前の分（C の前は A と B の 60）を残して取れる
        assertTrue(budget.tryReserve(30, c))
        assertTrue(budget.tryReserve(30, b))
        assertTrue(budget.tryReserve(30, a))
        assertEquals(0, budget.waitingNow)
        assertEquals(90L, budget.reservedNow)
    }

    @Test
    fun `新しく来たものは、列の全部の分を残せるときだけ取る`() {
        val budget = GcRecountHeapBudget(limit = { 100 })
        assertTrue(budget.tryReserve(90, Any()))
        assertFalse(budget.tryReserve(30, Any()))
        assertFalse(budget.tryReserve(30, Any()))
        budget.release(90)
        // 0 + 60 + 50 > 100
        val tooBig = Any()
        assertFalse(budget.tryReserve(50, tooBig))
        budget.cancel(tooBig)
        // 0 + 60 + 40 <= 100
        assertTrue(budget.tryReserve(40, Any()))
        assertEquals(2, budget.waitingNow)
    }

    @Test
    fun `並んでから追い越しの幅を過ぎた先頭は、小さいものに追い越されない`() {
        var t = 0L
        val budget = GcRecountHeapBudget({ 6400 }, { t })
        assertTrue(budget.tryReserve(5000, Any()))
        val big = Any()
        assertFalse(budget.tryReserve(5000, big))
        assertTrue(budget.tryReserve(100, Any()))
        t += GcRecountHeapBudget.OVERTAKE_NANOS - 1
        assertFalse(budget.tryReserve(5000, big))
        assertTrue(budget.tryReserve(100, Any()))
        t += 1
        assertFalse(budget.tryReserve(5000, big))
        // 幅を過ぎたので、小さいものも big の分を残せなければ並ぶ
        assertFalse(budget.tryReserve(100, Any()))
        assertEquals(2, budget.waitingNow)
    }

    @Test
    fun `列の待ちが追い越しの幅を超えて続いても、新しい先頭になってから幅の間は小さいものが追い越す`() {
        var t = 0L
        val budget = GcRecountHeapBudget({ 6400 }, { t })
        // 上限 6400 に 3000 が 2 つ辿っている（6000）。同じ重いもの 8 つが並び、どれも 2 秒前から並んでいる
        assertTrue(budget.tryReserve(3000, Any()))
        assertTrue(budget.tryReserve(3000, Any()))
        val heavy = List(8) { Any() }
        for (h in heavy) assertFalse(budget.tryReserve(3000, h))
        t += GcRecountHeapBudget.OVERTAKE_NANOS * 2
        // 持っているものが 1 つ返り、先頭が取る。次の先頭は、並んでからは 2 秒たっているが、先頭になったのは今
        budget.release(3000)
        assertTrue(budget.tryReserve(3000, heavy[0]))
        assertFalse(budget.tryReserve(3000, heavy[1]))
        for (h in heavy.drop(2)) assertFalse(budget.tryReserve(3000, h))
        // 6000 + 100 は収まるので、小さいものは、前の重いもの 7 つ（21000）を待たずに追い越す
        assertTrue(budget.tryReserve(100, Any()))
        t += GcRecountHeapBudget.OVERTAKE_NANOS - 1
        for (h in heavy.drop(1)) assertFalse(budget.tryReserve(3000, h))
        assertTrue(budget.tryReserve(100, Any()))
        // 先頭が先頭になってから幅を過ぎたら、追い越さない
        t += 1
        for (h in heavy.drop(1)) assertFalse(budget.tryReserve(3000, h))
        assertFalse(budget.tryReserve(100, Any()))
        assertEquals(8, budget.waitingNow)
    }

    @Test
    fun `先頭が替わると、追い越しの幅は新しい先頭から数え直す`() {
        var t = 0L
        val budget = GcRecountHeapBudget({ 6400 }, { t })
        assertTrue(budget.tryReserve(3000, Any()))
        assertTrue(budget.tryReserve(3000, Any()))
        val first = Any()
        val second = Any()
        assertFalse(budget.tryReserve(3000, first))
        assertFalse(budget.tryReserve(3000, second))
        t += GcRecountHeapBudget.OVERTAKE_NANOS
        assertFalse(budget.tryReserve(3000, first))
        assertFalse(budget.tryReserve(3000, second))
        // first の幅は過ぎた
        assertFalse(budget.tryReserve(100, Any()))
        // first が並びをやめると、second が新しい先頭になり、幅を数え直す
        budget.cancel(first)
        assertFalse(budget.tryReserve(3000, second))
        assertTrue(budget.tryReserve(100, Any()))
        t += GcRecountHeapBudget.OVERTAKE_NANOS
        assertFalse(budget.tryReserve(3000, second))
        assertFalse(budget.tryReserve(100, Any()))
    }

    @Test
    fun `長く試し直していない並んだものは、前の合計に入れない`() {
        var t = 0L
        val budget = GcRecountHeapBudget({ 100 }, { t })
        assertTrue(budget.tryReserve(40, Any()))
        // paused が最初に並び、次に fresh が並ぶ
        val paused = Any()
        val fresh = Any()
        assertFalse(budget.tryReserve(70, paused))
        assertFalse(budget.tryReserve(30, fresh))
        t += 600_000_000L
        assertFalse(budget.tryReserve(30, fresh))
        t += 600_000_000L
        // paused は 1.2 秒試し直していない（古い）。fresh は 0.6 秒前に試し直した（新しい）
        // 前にいる新しい並んだものは fresh の 30 だけ（paused の 70 は入れない）
        val tooBig = Any()
        // 40 + 30 + 50 > 100: fresh の分を残せないので取らない
        assertFalse(budget.tryReserve(50, tooBig))
        budget.cancel(tooBig)
        // 40 + 30 + 20 <= 100: paused の分（70）は入れず、fresh の分だけ残せば取れる
        assertTrue(budget.tryReserve(20, Any()))
        assertEquals(2, budget.waitingNow)
    }

    @Test
    fun `上限より大きい先頭は、小さいものに追い越されない`() {
        val budget = GcRecountHeapBudget(limit = { 6400 })
        assertTrue(budget.tryReserve(100, Any()))
        val huge = Any()
        assertFalse(budget.tryReserve(7000, huge))
        assertFalse(budget.tryReserve(100, Any()))
        budget.release(100)
        assertTrue(budget.tryReserve(7000, huge))
    }
}
