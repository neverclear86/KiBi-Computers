package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.device.CallError
import pro.ikili.kibicomputers.core.device.PendingDeviceCall
import pro.ikili.kibicomputers.core.kernel.io.ByteStream
import pro.ikili.kibicomputers.core.kernel.obj.HandleEntry
import pro.ikili.kibicomputers.core.kernel.obj.HandleTable
import pro.ikili.kibicomputers.core.kernel.wait.WakeSink

/** 保存の書き忘れを落とす検査（[StateTable]・[StateCoverage]）そのものを、わざと書き忘れた型で確かめる（#1263） */
class StateTableTest {
    /** 保存する型のまね。[copy] は [forgotten] を写し忘れている */
    private class Sample(var kept: Int = 0, var forgotten: Int = 0) {
        fun copy(): Sample = Sample(kept)
    }

    private val rules = SavedStateRules()
    private val roots = listOf<Class<*>>(Sample::class.java)

    private fun of(value: Any?): StateNode = StateTable.of(value, "sample", rules)

    private fun StateCoverage.add(sample: Sample) = roundTripped(of(sample), of(sample.copy()), "sample")

    @Test
    fun `書き忘れたフィールドが既定値と違う場面では、場所と名前と両側の値を出して落ちる`() {
        val error = assertThrows<AssertionError> { StateCoverage(rules).add(Sample(kept = 1, forgotten = 7)) }
        assertTrue("sample.forgotten（StateTableTest\$Sample.forgotten）: 元 7 → 戻した側 0" in error.message!!, error.message)
        assertTrue("kept" !in error.message!!, error.message)
    }

    @Test
    fun `書き忘れたフィールドが既定値のままの場面しかなければ、一致していても、網羅の不足として名前を出す`() {
        val coverage = StateCoverage(rules)
        coverage.add(Sample(kept = 1))
        coverage.add(Sample(kept = 2))
        val problem = coverage.problems(roots).single()
        assertTrue(problem.startsWith("StateTableTest\$Sample.forgotten: 往復で一致した値が 1 通りしかない"), problem)
    }

    @Test
    fun `一度も往復していない型と、決まりの古くなった名前も出す`() {
        val stale = SavedStateRules(
            notSaved = mapOf("StateTableTest\$Sample.gone" to "消えたフィールド"),
            fixed = mapOf("StateTableTest\$Sample.kept" to "動かないはず"),
            neverRestored = mapOf("Gone" to "消えた型"),
        )
        val untouched = StateCoverage(stale).problems(roots)
        assertTrue(untouched.any { it.startsWith("StateTableTest\$Sample: 往復した場面に一度も出ていない") }, "$untouched")
        assertTrue(untouched.any { it.startsWith("StateTableTest\$Sample.gone: ") }, "$untouched")
        assertTrue(untouched.any { it.startsWith("Gone: ") }, "$untouched")
        val moved = StateCoverage(stale)
        moved.add(Sample(kept = 1))
        moved.add(Sample(kept = 2))
        assertTrue(moved.problems(roots).any { it.startsWith("StateTableTest\$Sample.kept: 動いた") }, "${moved.problems(roots)}")
    }

    @Test
    fun `復元が手で入れる型のフィールドは、書き出しの往復で2通りそろっても、本物のマシンの経路の2通りを求める`() {
        val byHand = SavedStateRules(installedByHand = mapOf("StateTableTest\$Sample" to "手で入れる", "Lost" to "消えた型"))
        val coverage = StateCoverage(byHand)
        fun add(sample: Sample, throughMachine: Boolean) = coverage.roundTripped(of(sample), of(sample), "sample", throughMachine)
        add(Sample(kept = 1, forgotten = 1), throughMachine = false)
        add(Sample(kept = 2, forgotten = 2), throughMachine = false)
        add(Sample(kept = 1), throughMachine = true)
        add(Sample(kept = 2), throughMachine = true)
        val problems = coverage.problems(roots)
        assertEquals(2, problems.size, "$problems")
        assertTrue(problems[0].startsWith("StateTableTest\$Sample.forgotten: 往復で一致した値が 1 通りしかない"), problems[0])
        assertTrue(problems[1].startsWith("Lost: "), problems[1])
    }

    @Test
    fun `中身が同じなら器の違いは差にならず、フィールドのないobjectの違いは型名で見える`() {
        val a = ByteStream(8)
        a.write("abcdef".toByteArray(), 0, 6, WakeSink.NONE)
        a.read(ByteArray(4), 0, 4, WakeSink.NONE)
        assertEquals(StateTable.of(a, "a"), StateTable.of(ByteStream.restore(8, false, false, "ef".toByteArray()), "a"))
        val b = HandleTable<HandleEntry>(32).also { t ->
            repeat(9) { t.insert(HandleEntry(it)) }
            t.remove(8)
        }
        val c = HandleTable<HandleEntry>(32).also { t -> repeat(8) { t.insert(HandleEntry(it)) } }
        assertEquals(StateTable.of(b, "t"), StateTable.of(c, "t"))
        assertNotEquals(StateTable.of(CallError.Detached, "e"), StateTable.of(CallError.NoSuchMethod, "e"))
        assertNotEquals(
            StateTable.of(PendingDeviceCall.State.Running, "s"),
            StateTable.of(PendingDeviceCall.State.Queued("a", "m", emptyList()), "s"),
        )
    }

    @Test
    fun `同じ値を何度参照しても、表に毎回出る`() {
        val shared = Sample(kept = 3)
        val rows = StateTable.of(listOf(shared, shared, 5, 5), "l", rules).rows("l")
        assertEquals("3", rows.getValue("l[0].kept").value)
        assertEquals("3", rows.getValue("l[1].kept").value)
        assertEquals(listOf("5", "5"), listOf(rows.getValue("l[2]").value, rows.getValue("l[3]").value))
    }
}
