package pro.ikili.kibicomputers.core.kernel.sched

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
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
    fun `断らない口は、上限を超えても数え、ほかのものは断られたままで、返せば戻る`() {
        val budget = RetainedCodeBudget(limit = { 100 }, ownerLimit = { 50 })
        val a = Any()
        val owner = Any()
        assertTrue(budget.tryAcquire(a, 100))
        val b = Any()
        val c = Any()
        assertNull(budget.acquire(b, 40, owner, refusable = false))
        assertNull(budget.acquire(c, 40, owner, refusable = false))
        assertEquals(180L, budget.bytesNow)
        assertEquals(80L, budget.bytesOf(owner))
        assertEquals(0L, budget.refusalCount)
        assertFalse(budget.tryAcquire(Any(), 1))
        budget.release(b, owner)
        budget.release(c, owner)
        assertEquals(100L, budget.bytesNow)
        assertEquals(0L, budget.bytesOf(owner))
    }

    @Test
    // 名前を短くしているのは、ラムダのクラスのファイル名が長すぎて書き込めなくなるのを避けるため。
    // 持ち主ごとの上限を超えるものは、ほかの持ち主が数えていても断る。使っているものをもう1つ使うだけなら断らない。
    // 何も使っていない持ち主は、大きいものも1つ使える。
    fun `持ち主ごとの上限で断る`() {
        val budget = RetainedCodeBudget(limit = { 1_000 }, ownerLimit = { 100 })
        val a = Any()
        val b = Any()
        val x = Any()
        val y = Any()
        val z = Any()
        assertNull(budget.acquire(x, 500, a), "何も使っていない持ち主は上限より大きくても使える")
        assertEquals(RetainedCodeBudget.Refusal.OWNER, budget.acquire(y, 1, a))
        assertEquals(1L, budget.refusalCount)
        assertEquals(1L, budget.ownerRefusalCount)
        // ほかの持ち主は影響されない
        assertTrue(budget.tryAcquire(y, 50, b))
        assertEquals(550L, budget.bytesNow)
        // ほかの持ち主がすでに数えているものでも、持ち主の合計が上限を超えるなら断る
        assertEquals(RetainedCodeBudget.Refusal.OWNER, budget.acquire(y, 50, a))
        assertEquals(2L, budget.ownerRefusalCount)
        assertEquals(500L, budget.bytesOf(a))
        // すでに使っているものをもう 1 つ使うだけなら、上限を超えていても断らず、持ち主の合計にも 2 回は足さない
        assertTrue(budget.tryAcquire(x, 500, a))
        assertEquals(500L, budget.bytesOf(a))
        assertEquals(550L, budget.bytesNow)
        // 返すと持ち主の合計から外れる（最後の 1 つのときだけ）
        budget.release(x, a)
        assertEquals(500L, budget.bytesOf(a))
        budget.release(x, a)
        assertEquals(0L, budget.bytesOf(a))
        assertEquals(50L, budget.bytesNow)
        assertEquals(50L, budget.bytesOf(b))
        assertTrue(budget.tryAcquire(z, 500, a))
        assertThrows<IllegalStateException> { budget.release(y, a) }
    }

    @Test
    fun `持ち主の上限で通るかどうかは、ほかの持ち主と数える順に左右されない`() {
        // 台 a が、台 b も使う x と自分だけの y を使う。保存の前と、立て直した後の復元でどちらの台が先に戻っても、結果は同じ
        fun outcome(bFirst: Boolean, xBytes: Long, yBytes: Long): List<Boolean> {
            val budget = RetainedCodeBudget(limit = { 10_000 }, ownerLimit = { 100 })
            val a = Any()
            val b = Any()
            val x = Any()
            val y = Any()
            if (bFirst) assertTrue(budget.tryAcquire(x, xBytes, b))
            val result = listOf(budget.tryAcquire(y, yBytes, a), budget.tryAcquire(x, xBytes, a))
            if (!bFirst) assertTrue(budget.tryAcquire(x, xBytes, b))
            return result
        }
        assertEquals(listOf(true, false), outcome(bFirst = true, xBytes = 60, yBytes = 60))
        assertEquals(listOf(true, false), outcome(bFirst = false, xBytes = 60, yBytes = 60))
        assertEquals(listOf(true, true), outcome(bFirst = true, xBytes = 40, yBytes = 50))
        assertEquals(listOf(true, true), outcome(bFirst = false, xBytes = 40, yBytes = 50))
    }

    @Test
    fun `サーバー全体の上限で断ったときは、それを返す`() {
        val budget = RetainedCodeBudget(limit = { 100 })
        assertNull(budget.acquire(Any(), 80))
        assertEquals(RetainedCodeBudget.Refusal.SERVER, budget.acquire(Any(), 30))
        assertEquals(0L, budget.ownerRefusalCount)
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
