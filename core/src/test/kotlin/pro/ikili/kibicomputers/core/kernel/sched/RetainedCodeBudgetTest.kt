package pro.ikili.kibicomputers.core.kernel.sched

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** 使われている間のプログラムが持ち続ける命令の列の、サーバー全体の勘定（#1164。[RetainedCodeBudget]） */
class RetainedCodeBudgetTest {
    @Test
    fun `同じものは使う数だけ増やし、1回分しか数えない。最後の1つが返したときに合計から外す`() {
        val budget = RetainedCodeBudget(limit = { 100 })
        val a = Any()
        repeat(5) { assertTrue(budget.tryAcquire(a, 80)) }
        assertEquals(80L, budget.bytesNow)
        assertEquals(1, budget.programsNow)
        repeat(4) { budget.release(a) }
        assertEquals(80L, budget.bytesNow)
        budget.release(a)
        assertEquals(0L, budget.bytesNow)
        assertEquals(0, budget.programsNow)
        assertThrows<IllegalStateException> { budget.release(a) }
    }

    @Test
    fun `別々のものは合計が上限を超えるなら断り、返した後は数えられる`() {
        val budget = RetainedCodeBudget(limit = { 100 })
        val a = Any()
        val b = Any()
        val c = Any()
        assertTrue(budget.tryAcquire(a, 60))
        assertTrue(budget.tryAcquire(b, 40))
        assertFalse(budget.tryAcquire(c, 1))
        assertEquals(100L, budget.bytesNow)
        assertEquals(1L, budget.refusalCount)
        // 使っているものは、上限ちょうどでも使う数を増やせる（足すバイト数がないので）
        assertTrue(budget.tryAcquire(a, 60))
        budget.release(a)
        budget.release(a)
        assertTrue(budget.tryAcquire(c, 50))
        assertEquals(90L, budget.bytesNow)
    }

    @Test
    fun `1つも数えていなければ、上限より大きくても1つは許す`() {
        val budget = RetainedCodeBudget(limit = { 100 })
        val big = Any()
        assertTrue(budget.tryAcquire(big, 1_000))
        assertFalse(budget.tryAcquire(Any(), 1))
        budget.release(big)
        assertTrue(budget.tryAcquire(Any(), 1))
    }

    @Test
    fun `持ち主ごとの上限を超える新しいものは断るが、数えているものを使うだけなら断らない。何も使っていない持ち主は大きいものも1つ使える`() {
        val budget = RetainedCodeBudget(limit = { 1_000 }, ownerLimit = { 100 })
        val a = Any()
        val b = Any()
        val x = Any()
        val y = Any()
        val z = Any()
        assertTrue(budget.tryAcquire(x, 500, a), "何も使っていない持ち主は上限より大きくても使える")
        assertFalse(budget.tryAcquire(y, 1, a))
        assertEquals(1L, budget.refusalCount)
        assertEquals(1L, budget.ownerRefusalCount)
        // ほかの持ち主は影響されない
        assertTrue(budget.tryAcquire(y, 50, b))
        assertEquals(550L, budget.bytesNow)
        // すでに数えているものは、持ち主の上限を超えても使える（全体は増えない）
        assertTrue(budget.tryAcquire(y, 50, a))
        assertEquals(550L, budget.bytesNow)
        assertEquals(550L, budget.bytesOf(a))
        // 持ち主の合計に同じものを 2 回は足さない
        assertTrue(budget.tryAcquire(y, 50, a))
        assertEquals(550L, budget.bytesOf(a))
        assertFalse(budget.tryAcquire(z, 1, a))
        // 返すと持ち主の合計から外れる（最後の 1 つのときだけ）
        budget.release(y, a)
        assertEquals(550L, budget.bytesOf(a))
        budget.release(y, a)
        assertEquals(500L, budget.bytesOf(a))
        budget.release(x, a)
        assertEquals(0L, budget.bytesOf(a))
        assertEquals(50L, budget.bytesNow)
        assertEquals(50L, budget.bytesOf(b))
        assertTrue(budget.tryAcquire(z, 500, a))
        assertThrows<IllegalStateException> { budget.release(y, a) }
    }

    @Test
    fun `数えた最大は読むと今の値に戻る`() {
        var limit = 1_000L
        val budget = RetainedCodeBudget(limit = { limit })
        val a = Any()
        val b = Any()
        budget.tryAcquire(a, 300)
        budget.tryAcquire(b, 200)
        budget.release(b)
        assertEquals(500L, budget.takeMaxBytes())
        assertEquals(300L, budget.takeMaxBytes())
        // 上限は呼ぶたびに読む
        limit = 300
        assertFalse(budget.tryAcquire(b, 1))
    }
}
