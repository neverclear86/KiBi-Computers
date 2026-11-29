package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** 自動保存の取り出しの受け止め（`AutosaveCapture.writeOrNotReady`）のテスト（#1035） */
class AutosaveCaptureTest {
    /** 読まれるたびに [readings] を先頭から返す handle（尽きたら最後の値） */
    private class ScriptedHandle(vararg readings: SaveReadiness) : QuiesceHandle {
        private val left = ArrayDeque(readings.toList())
        private var last = SaveReadiness.READY
        var reads = 0

        override val readiness: SaveReadiness
            get() {
                reads++
                if (left.isNotEmpty()) last = left.removeFirst()
                return last
            }

        override fun close() {}
    }

    /** 呼ばれるたびに [results] を先頭から返す取り出し */
    private class ScriptedCapture(vararg results: Int?) : AutosaveCapture.Capture {
        private val left = ArrayDeque(results.toList())
        var calls = 0

        override fun capture(): Int? {
            calls++
            return left.removeFirst()
        }
    }

    @Test
    fun `写しが取れたらその回数を返し、読み直しも取り直しもしない`() {
        val handle = ScriptedHandle()
        val capture = ScriptedCapture(2)
        assertEquals(2, AutosaveCapture.writeOrNotReady(handle, capture))
        assertEquals(1, capture.calls)
        assertEquals(0, handle.reads)
    }

    @Test
    fun `nullで読み直すとTRANSIENTならNOT_READYで、取り直さない`() {
        val handle = ScriptedHandle(SaveReadiness.TRANSIENT)
        val capture = ScriptedCapture(null)
        assertEquals(AutosaveTarget.NOT_READY, AutosaveCapture.writeOrNotReady(handle, capture))
        assertEquals(1, capture.calls)
    }

    @Test
    fun `nullで読み直すとREADYなら1回だけ取り直し、取れたらその回数`() {
        val handle = ScriptedHandle(SaveReadiness.READY)
        val capture = ScriptedCapture(null, 1)
        assertEquals(1, AutosaveCapture.writeOrNotReady(handle, capture))
        assertEquals(2, capture.calls)
    }

    @Test
    fun `取り直しもnullでREADYのままなら0（待っても写せない台は書いたものとして数える）`() {
        val handle = ScriptedHandle(SaveReadiness.READY, SaveReadiness.READY)
        val capture = ScriptedCapture(null, null)
        assertEquals(0, AutosaveCapture.writeOrNotReady(handle, capture))
        assertEquals(2, capture.calls, "取り直しは1回だけ")
    }

    @Test
    fun `取り直しもnullで、そのときTRANSIENTならNOT_READY`() {
        val handle = ScriptedHandle(SaveReadiness.READY, SaveReadiness.TRANSIENT)
        val capture = ScriptedCapture(null, null)
        assertEquals(AutosaveTarget.NOT_READY, AutosaveCapture.writeOrNotReady(handle, capture))
        assertEquals(2, capture.calls)
    }

    @Test
    fun `NOT_READYを返すのは、返す時点でREADYでないときだけ（UNSAVEABLEもREADYでない）`() {
        val handle = ScriptedHandle(SaveReadiness.UNSAVEABLE)
        assertEquals(AutosaveTarget.NOT_READY, AutosaveCapture.writeOrNotReady(handle, ScriptedCapture(null)))
    }
}
