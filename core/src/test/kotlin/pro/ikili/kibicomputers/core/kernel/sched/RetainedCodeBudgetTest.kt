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
