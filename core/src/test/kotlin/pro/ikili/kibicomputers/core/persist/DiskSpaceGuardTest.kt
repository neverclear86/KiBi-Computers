package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path

/** ワールドのディスクの空きの番人（#1285）。空きも時計も手で動かす */
class DiskSpaceGuardTest {
    private val mib = 1024L * 1024
    private val floor = DiskSpaceGuard.MIN_FREE_BYTES
    private var now = 0L
    private var free = floor
    private var measured = 0
    private val guard = DiskSpaceGuard({ measured++; DiskSpace(free, 10 * floor) }, { now })

    private fun pass() {
        now += DiskSpaceGuard.INTERVAL_NANOS
    }

    @Test
    fun `下限は、2GiBと全体の5パーセントの大きい方`() {
        assertEquals(2048 * mib, DiskSpaceGuard.floorOf(100 * mib))
        assertEquals(50L * 1024 * mib, DiskSpaceGuard.floorOf(1000L * 1024 * mib))
    }

    @Test
    fun `下限を割ったら断り、少し余分に空いたら戻る`() {
        assertTrue(guard.allowsGrowth(1), "ちょうど下限は足りる")
        free = floor - 1
        assertTrue(guard.allowsGrowth(1), "測り直すまでは前の値")
        pass()
        assertFalse(guard.allowsGrowth(1))
        assertTrue(guard.isLow)
        // 境目で行き来しない
        free = floor + 1
        pass()
        assertFalse(guard.allowsGrowth(1))
        free = floor + floor / 8
        pass()
        assertTrue(guard.allowsGrowth(1), "書く人がいなくても、時間が来れば測り直す")
    }

    @Test
    fun `測るのは、間隔か足したバイト数を過ぎたときだけ`() {
        repeat(1_000) { guard.allowsGrowth(1) }
        assertEquals(1, measured)
        guard.allowsGrowth(DiskSpaceGuard.MEASURE_BYTES)
        assertEquals(2, measured)
        guard.allowsGrowth(1)
        assertEquals(2, measured)
        pass()
        assertTrue(guard.claimMeasure())
        assertFalse(guard.claimMeasure(), "測る役は 1 本だけ")
        assertEquals(2, measured, "役を取っただけでは測らない")
    }

    @Test
    fun `大きすぎる量を足しても、足した量で測り直すのは効き続ける`() {
        guard.allowsGrowth(1)
        guard.allowsGrowth(1)
        assertEquals(1, measured)
        guard.allowsGrowth(Long.MAX_VALUE)
        assertEquals(2, measured)
    }

    @Test
    fun `足りない間は、断る伸びを繰り返しても、間隔でしか測らない`() {
        free = 0
        assertFalse(guard.allowsGrowth(1))
        assertEquals(1, measured)
        repeat(100) { assertFalse(guard.allowsGrowth(8 * mib)) }
        repeat(3) { assertFalse(guard.allowsGrowth(DiskSpaceGuard.MEASURE_BYTES)) }
        assertEquals(1, measured, "断った分は足した量に数えない")
        pass()
        repeat(100) { assertFalse(guard.allowsGrowth(8 * mib)) }
        assertEquals(2, measured, "間隔ごとに 1 回")
        free = 10 * floor
        pass()
        assertTrue(guard.allowsGrowth(1), "空きが戻れば気付く")
        assertEquals(3, measured)
        // 戻った後は、足した量でも測り直す
        guard.allowsGrowth(DiskSpaceGuard.MEASURE_BYTES)
        assertEquals(4, measured)
    }

    @Test
    fun `測れなければ断らない`(@TempDir dir: Path) {
        assertTrue(DiskSpaceGuard({ throw IOException("Input/output error") }).allowsGrowth(1))
        assertTrue(DiskSpaceGuard({ null }).allowsGrowth(1))
        assertTrue(DiskSpaceGuard({ DiskSpace(0, 0) }).allowsGrowth(1))
        // 本物のディスク。まだないディレクトリでも、ある親のディスクを測れる（空きの量には頼らない）
        DiskSpaceGuard.forDirectory(dir.resolve("a/b")).measure()
    }
}
