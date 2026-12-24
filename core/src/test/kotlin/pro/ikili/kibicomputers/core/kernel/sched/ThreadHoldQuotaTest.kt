package pro.ikili.kibicomputers.core.kernel.sched

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.sched.ThreadHoldQuota.Refusal
import pro.ikili.kibicomputers.core.kernel.sched.ThreadHoldQuota.Stage
import java.util.UUID

/** スレッドを持つ待ちの枠の勘定（#1266） */
class ThreadHoldQuotaTest {
    private val a = FairShareGroup.of(UUID(0, 1))
    private val b = FairShareGroup.of(UUID(0, 2))
    private val c = FairShareGroup.of(UUID(0, 3))

    private fun ThreadHoldQuota.take(group: FairShareGroup, count: Int) = repeat(count) { assertNull(tryAcquire(group, 0, 100)) }

    @Test
    fun `1台、持ち主、全体の順に見て、当たった段と上限を返す`() {
        val q = ThreadHoldQuota(groupLimit = 2, totalLimit = 3, guarantee = 0)
        q.take(a, 2)
        assertEquals(Refusal(Stage.MACHINE, 1), q.tryAcquire(a, 1, 1), "どの段にも当たるなら 1 台が先")
        assertEquals(Refusal(Stage.OWNER, 2), q.tryAcquire(a, 0, 1))
        q.take(b, 1)
        assertEquals(Refusal(Stage.OWNER, 2), q.tryAcquire(a, 0, 1), "全体も埋まっていても、持ち主が先")
        assertEquals(Refusal(Stage.SERVER, 3), q.tryAcquire(b, 0, 1))
        assertEquals(3, q.held, "断ったら何も変えない")
        assertEquals(1, q.heldBy(b))
        assertEquals(listOf(1L, 2L, 1L), Stage.entries.map(q::refusals))
        assertEquals(4L, q.refusalCount)
    }

    @Test
    fun `全体が埋まっていても、持ち主ごとの保証分までは取れる`() {
        val q = ThreadHoldQuota(groupLimit = 4, totalLimit = 4, guarantee = 2)
        q.take(a, 4)
        q.take(b, 2)
        assertEquals(Refusal(Stage.SERVER, 4), q.tryAcquire(b, 0, 100))
        q.take(c, 2)
        assertEquals(8, q.held)
        // 1 台の上限は、保証分の中でも効く
        q.release(c)
        assertEquals(Refusal(Stage.MACHINE, 1), q.tryAcquire(c, 1, 1))
        // 保証分で上限を超えた分も、対称に引く
        repeat(4) { q.release(a) }
        repeat(2) { q.release(b) }
        q.release(c)
        assertEquals(0, q.held)
        assertEquals(0, q.groupCount, "0 になった組は消える")
    }

    @Test
    fun `組の上限が0なら持ち主の段はなく、保証分の判定のために数えはする`() {
        val q = ThreadHoldQuota(groupLimit = 0, totalLimit = 3, guarantee = 1)
        q.take(a, 3)
        assertEquals(3, q.heldBy(a))
        assertEquals(Refusal(Stage.SERVER, 3), q.tryAcquire(a, 0, 100))
        q.take(b, 1)
        assertEquals(Refusal(Stage.SERVER, 3), q.tryAcquire(b, 0, 100))
    }

    @Test
    fun `保証分は全体の上限まで`() {
        val q = ThreadHoldQuota(groupLimit = 0, totalLimit = 2, guarantee = 16)
        q.take(a, 2)
        assertEquals(Refusal(Stage.SERVER, 2), q.tryAcquire(a, 0, 100))
        assertEquals(Refusal(Stage.SERVER, 0), ThreadHoldQuota(0, 0, 16).tryAcquire(a, 0, 100))
    }

    @Test
    fun `最大を読むと、今の本数から数え直す`() {
        val q = ThreadHoldQuota(groupLimit = 0, totalLimit = 10, guarantee = 0)
        q.take(a, 3)
        q.release(a)
        assertEquals(3, q.takeMaxHeld())
        assertEquals(2, q.takeMaxHeld())
    }
}
