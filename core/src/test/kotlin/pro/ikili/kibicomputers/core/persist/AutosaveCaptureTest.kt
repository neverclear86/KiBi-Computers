package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** 自動保存の取り出しの受け止め（`AutosaveCapture.writeOrNotReady`）のテスト（#1035、#1098） */
class AutosaveCaptureTest {
    /** 呼ばれるたびに [results] を先頭から返す取り出し */
    private class ScriptedCapture(vararg results: CaptureAttempt<Int>) : AutosaveCapture.Capture {
        private val left = ArrayDeque(results.toList())
        var calls = 0

        override fun capture(): CaptureAttempt<Int> {
            calls++
            return left.removeFirst()
        }
    }

    @Test
    fun `写しが取れたらその回数を返し、取り直さない`() {
        val capture = ScriptedCapture(CaptureAttempt.Captured(2))
        assertEquals(2, AutosaveCapture.writeOrNotReady(capture))
        assertEquals(1, capture.calls)
    }

    @Test
    fun `TRANSIENTで断ったらNOT_READYで、その場で取り直さない`() {
        val capture = ScriptedCapture(CaptureAttempt.Transient)
        assertEquals(AutosaveTarget.NOT_READY, AutosaveCapture.writeOrNotReady(capture))
        assertEquals(1, capture.calls)
    }

    @Test
    fun `待っても写せない断りは0（書いたものとして数える）`() {
        val capture = ScriptedCapture(CaptureAttempt.Declined)
        assertEquals(0, AutosaveCapture.writeOrNotReady(capture))
        assertEquals(1, capture.calls)
    }

    /**
     * #1098 の順序: handle は READY のまま、取り出しが TRANSIENT → TRANSIENT → 写せた。前は2回目の断りの後の読み直しが READY なので
     * 0（書いた）を返していた。今は handle を受け取らず、取り出しの結果だけで決める
     */
    @Test
    fun `2回TRANSIENTで断られても0を返さず、写せた回に回数を返す`() {
        val capture = ScriptedCapture(CaptureAttempt.Transient, CaptureAttempt.Transient, CaptureAttempt.Captured(1))
        val results = List(3) { AutosaveCapture.writeOrNotReady(capture) }
        assertEquals(listOf(AutosaveTarget.NOT_READY, AutosaveTarget.NOT_READY, 1), results)
        assertEquals(3, capture.calls)
    }
}
