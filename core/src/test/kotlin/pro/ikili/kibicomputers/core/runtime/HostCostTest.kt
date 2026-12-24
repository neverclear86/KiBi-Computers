package pro.ikili.kibicomputers.core.runtime

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File

/** ホスト関数の費用の宣言と、まだ払っていない燃料の入れ物（#1268）。払う側は `HostWorkTest` */
class HostCostTest {
    private val sources = File("src/main/kotlin/pro/ikili/kibicomputers/core")

    @Test
    fun `費用には必ず基本料金が入り、引数から出す量が足される`() {
        val args = longArrayOf(3, 40)
        assertEquals(HostFuel.CALL, HostCost.CALL.of(args))
        assertEquals(HostFuel.CALL + 7, HostCost.fixed(7).of(args))
        assertEquals(HostFuel.CALL + 43, HostCost.fromArgs { it[0] + it[1] }.of(args))
        assertThrows<IllegalArgumentException> { HostCost.fixed(-1) }
    }

    @Test
    fun `バイト数の燃料は切り上げ、上限を超えて断る量は0`() {
        assertEquals(listOf(0L, 1L, 1L, 2L, 4096L), listOf(0L, 1L, 16L, 17L, 65_536L).map(HostFuel::bytes))
        assertEquals(Long.MAX_VALUE / 16 + 1, HostFuel.bytes(Long.MAX_VALUE))
        assertEquals(listOf(0L, 10L, 0L, 0L), listOf(0L, 10L, 11L, -1L).map { HostFuel.upTo(10, it) })
    }

    @Test
    fun `足した分は取り出すと0に戻り、負は足せない`() {
        val work = HostWork()
        work.add(3)
        work.add(4)
        assertThrows<IllegalArgumentException> { work.add(-1) }
        assertEquals(7, work.take())
        assertEquals(0, work.take())
    }

    /** 払う所が散ると、失敗の枝で払い忘れる（#1268 の元の問題）。WASI の層は `ctx.hostWork` に足すだけにする */
    @Test
    fun `WASIの層はその場で燃料を引かず、本体のコードは基本料金のない費用を作らない`() {
        fun uses(dir: File, text: String) = dir.walkTopDown().filter { it.extension == "kt" }.sortedBy { it.path }
            .filter { f -> f.readLines().any { text in it } }.map { it.name }.toList()
        assertTrue(uses(File(sources, "wasi"), "hostWork.add(").size > 5, "ソースが見つからない: ${sources.absolutePath}")
        assertEquals(emptyList<String>(), uses(File(sources, "wasi"), "chargeFuel("))
        assertEquals(listOf("HostCost.kt"), uses(sources, "exactForTest("))
    }
}
