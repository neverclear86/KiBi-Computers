package pro.ikili.kibicomputers.core.runtime.component

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.log.LogRecorder

/** 検証器そのものの失敗のログ（#1198、ADR 1198） */
class ValidatorFailureLogTest {
    @Test
    fun `段階ごとに最初の1回だけスタックトレースつきで、後は通算が10倍になるたびに1行だけ出す`() {
        val rec = LogRecorder.fresh()
        val log = ValidatorFailureLog(rec.logger)
        val boom = IllegalStateException("x")
        repeat(1000) { log.report(ValidatorFailureLog.Phase.EXECUTION, boom) }
        val lines = rec.records()
        assertEquals(4, lines.size, "${rec.messages()}")
        assertSame(boom, lines[0].thrown)
        for ((i, n) in listOf(10, 100, 1000).withIndex()) {
            assertNull(lines[i + 1].thrown)
            assertTrue(lines[i + 1].message.endsWith("同じ段階で通算 $n 回"), lines[i + 1].message)
        }
        log.report(ValidatorFailureLog.Phase.INITIALIZATION, boom)
        assertSame(boom, rec.records().last().thrown)
        assertEquals(5, rec.records().size)
    }
}
