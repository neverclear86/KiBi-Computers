package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.persist.MachineSaveConfig

/** ヒープの枠の計算（#1290） */
class HeapBudgetsTest {
    private val mib = 1024L * 1024
    private val save = MachineSaveConfig.DEFAULT.writerMaxPendingBytes

    private fun budgets(heapMiB: Long, totalMiB: Long? = null, compilerThreads: Int = 1): HeapBudgets {
        val total = totalMiB?.let { it * mib } ?: HeapBudgets.defaultGuestRamBytes(heapMiB * mib)
        return HeapBudgets(heapMiB * mib, SchedulerConfig.builder().totalMemoryBytes(total).compilerThreads(compilerThreads).build())
    }

    @Test
    fun `既定の設定の枠と合計`() {
        // 最大ヒープ → 合計（どちらも MiB）: 7/8 + 読み込み 256 + キャッシュ 32 + 書き込み待ち 256
        for ((heap, total) in mapOf(2_048L to 2_336L, 4_096L to 4_128L, 8_192L to 7_712L, 12_288L to 11_296L)) {
            val b = budgets(heap)
            assertEquals(heap / 2 * mib, b.guestRamBytes)
            for (part in listOf(b.pendingLoadBytes, b.retainedCodeBytes, b.gcRecountBytes)) assertEquals(heap / 8 * mib, part)
            assertEquals(256 * mib, b.parseBytes)
            assertEquals(32 * mib, b.programCacheBytes)
            assertEquals(total * mib, b.totalBytes(save), "$heap")
            assertEquals(total > heap, b.exceedsHeap(save), "$heap")
        }
    }

    @Test
    fun `RAMの総枠・スレッドの数・書き込み待ちの設定が合計に入る`() {
        val base = budgets(8_192)
        assertEquals(base.totalBytes(save) - 3_072 * mib, budgets(8_192, totalMiB = 1_024).totalBytes(save))
        assertEquals(base.totalBytes(save) + 256 * mib, budgets(8_192, compilerThreads = 2).totalBytes(save))
        assertEquals(base.totalBytes(save) + mib, base.totalBytes(save + mib))
        assertTrue(budgets(8_192, totalMiB = 8_192).exceedsHeap(save))
    }

    @Test
    fun `大きすぎる設定でも桁あふれしない`() {
        val b = HeapBudgets(8_192 * mib, Long.MAX_VALUE, Long.MAX_VALUE, Int.MAX_VALUE)
        assertEquals(Long.MAX_VALUE, b.totalBytes(Long.MAX_VALUE))
        assertTrue(b.exceedsHeap(save))
    }

    @Test
    fun `ちょうど最大ヒープなら超えない`() {
        val b = budgets(8_192)
        val room = b.maxHeapBytes - b.totalBytes(0)
        assertFalse(b.exceedsHeap(room))
        assertTrue(b.exceedsHeap(room + 1))
    }

    @Test
    fun `ログは1行で、内訳を全部出し、超えるときだけ対処を書く`() {
        val ok = budgets(8_192).summary(save)
        assertEquals(
            "Heap limits: 7712 MiB in total of 8192 MiB max heap [MiB: computer RAM 4096, programs in use 1024, programs waiting to load 1024, " +
                "GC recount 1024, program parsing 256, program cache 32, saves waiting to be written 256 (at startup)]",
            ok,
        )
        val over = budgets(2_048).summary(save)
        assertTrue("-Xmx" in over && "scheduler.totalMemoryMiB" in over && '\n' !in over, over)
    }

    @Test
    fun `スケジューラの枠はこの計算を使う`() {
        Harness().use { h ->
            val expected = HeapBudgets(Runtime.getRuntime().maxMemory(), h.scheduler.config)
            assertEquals(expected.retainedCodeBytes, h.scheduler.heapBudgets.retainedCodeBytes)
            assertEquals(Runtime.getRuntime().maxMemory() / 8, h.scheduler.heapBudgets.pendingLoadBytes)
        }
    }
}
