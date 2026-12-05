package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** 保存元のない冷えた起動の理由の決め方（#1221、ADR 1188 の S04×E21） */
class ColdBootCauseTest {
    private fun cause(store: Boolean = true, identity: Boolean = true, timedOut: Boolean = false, newId: Boolean = false) =
        ColdBootCause.forColdStart(hasStore = store, hasIdentity = identity, writesTimedOut = timedOut, newIdUnwritten = newId)

    @Test
    fun `IDと置き場があり書き込みも終わっていて新しいIDでなければ、保存元から戻す`() {
        assertNull(cause())
    }

    @Test
    fun `置き場かIDがなければ NO_IDENTITY がいちばん先`() {
        assertEquals(ColdBootCause.NO_IDENTITY, cause(store = false))
        assertEquals(ColdBootCause.NO_IDENTITY, cause(identity = false))
        assertEquals(ColdBootCause.NO_IDENTITY, cause(store = false, identity = false, timedOut = true, newId = true))
    }

    @Test
    fun `書き込みの期限切れは新しいIDより先`() {
        assertEquals(ColdBootCause.WRITES_PENDING, cause(timedOut = true))
        assertEquals(ColdBootCause.WRITES_PENDING, cause(timedOut = true, newId = true))
    }

    @Test
    fun `新しいIDを振った直後なら NEW_ID`() {
        assertEquals(ColdBootCause.NEW_ID, cause(newId = true))
    }
}
