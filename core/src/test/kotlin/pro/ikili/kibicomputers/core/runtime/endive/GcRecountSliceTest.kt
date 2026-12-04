package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.MemoryAccount
import pro.ikili.kibicomputers.core.kernel.ProcessMemory
import pro.ikili.kibicomputers.core.runtime.WasmInstance
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool

/**
 * GC の数え直しを区切って続ける（#1095。ADR 0048 の「追記（#1095）」）。区切っても、区切らないときと同じ結果（生きている量・辿った手間・
 * 返したバイト数）になり、1 つの区切りの手間は渡した分をほとんど超えない（大きな配列・struct・テーブルも途中で止まる）ことを確かめる。
 * どれもコンパイルありとインタプリタだけの両方で確かめる
 */
class GcRecountSliceTest {
    private val runtimes = listOf("コンパイルあり" to EndiveRuntime(), "インタプリタだけ" to EndiveRuntime(compile = false))

    private fun budget(pages: Int = 1024): ProcessMemory {
        val server = MemoryAccount(Long.MAX_VALUE / 4)
        val machine = MemoryAccount(1L shl 40, server)
        return machine.process(pages)
    }

    private fun config(budget: ProcessMemory): WasmInstanceConfig =
        WasmInstanceConfig.builder().fuel(1L shl 40, null).tableLimit(Int.MAX_VALUE, budget).build()

    private val module by lazy {
        FuelInjector.inject(
            WitTool.wat(
                """
                (module
                  (type %s (struct (field (mut i32)) (field (mut anyref))))
                  (type %r (array (mut anyref)))
                  (global %keep (mut anyref) (ref.null any))
                  (global %arr (mut anyref) (ref.null any))
                  (table %t 50000 anyref)
                  (func %cell (param %next anyref) (result (ref %s)) (struct.new %s (i32.const 1) (local.get %next)))
                  (func (export "garbage") (param %n i32)
                    (loop %l
                      (drop (call %cell (ref.null any)))
                      (local.tee %n (i32.sub (local.get %n) (i32.const 1)))
                      (br_if %l)))
                  (func (export "push") (param %n i32)
                    (loop %l
                      (global.set %keep (call %cell (global.get %keep)))
                      (local.tee %n (i32.sub (local.get %n) (i32.const 1)))
                      (br_if %l)))
                  (func (export "array") (param %n i32)
                    (local %a (ref null %r))
                    (local.set %a (array.new_default %r (local.get %n)))
                    (loop %l
                      (local.set %n (i32.sub (local.get %n) (i32.const 1)))
                      (array.set %r (local.get %a) (local.get %n) (call %cell (ref.null any)))
                      (br_if %l (local.get %n)))
                    (global.set %arr (local.get %a)))
                  (func (export "same") (param %n i32)
                    (global.set %arr (array.new %r (call %cell (ref.null any)) (local.get %n))))
                  (func (export "fill") (param %n i32)
                    (loop %l
                      (local.set %n (i32.sub (local.get %n) (i32.const 1)))
                      (table.set %t (local.get %n) (call %cell (ref.null any)))
                      (br_if %l (local.get %n)))))
                """.trimIndent().replace('%', '$'),
            ),
        ).bytes
    }

    /** 区切りの手間の上限 [budget] で終わるまで辿った結果と、区切りごとの手間 */
    private class Sliced(val result: GcRecount, val slices: List<Long>)

    private fun sliced(inst: WasmInstance, budget: Long, maxWork: Long? = null): Sliced {
        val run = checkNotNull(beginGcRecount(inst, maxWork)) { "数え直す頃でない" }
        val slices = ArrayList<Long>()
        while (true) {
            val r = run.advance(budget)
            slices += run.lastSliceWork
            if (r != null) return Sliced(r, slices)
        }
    }

    /** 同じ形の 2 つのインスタンスに [setup] して、片方は区切らずに、もう片方は [budget] ずつ区切って数え直し、同じ結果になることを確かめる */
    private fun compare(budget: Long, minSlices: Int, setup: (WasmInstance) -> Unit) {
        for ((name, rt) in runtimes) {
            val m = rt.load(module)
            val memA = budget()
            val memB = budget()
            m.instantiate(config(memA)).use { a ->
                m.instantiate(config(memB)).use { b ->
                    setup(a)
                    setup(b)
                    val whole = checkNotNull(recountGcObjectsIfDue(a)) { name }
                    val s = sliced(b, budget)
                    assertTrue(whole.releasedBytes > 0, "$name ${whole.releasedBytes}")
                    assertEquals(whole.work, s.result.work, name)
                    assertEquals(whole.releasedBytes, s.result.releasedBytes, name)
                    assertEquals(memA.usedBytes, memB.usedBytes, name)
                    // 燃料の課金（区切りごとの手間）の合計は、辿った手間と同じ
                    assertEquals(s.result.work, s.slices.sum(), name)
                    assertTrue(s.slices.size >= minSlices, "$name 区切りが少ない: ${s.slices.size}")
                    // 最後でない区切りは、渡した分と、オブジェクト 1 つ・根 1 つの分しか超えない
                    for (w in s.slices.dropLast(1)) assertTrue(w <= budget + GcLiveCount.OBJECT_WORK + 1, "$name 区切りの手間 $w")
                }
            }
        }
    }

    @Test
    fun `長い鎖を区切って辿っても、区切らないときと同じに数える`() {
        compare(budget = 100, minSlices = 100) { inst ->
            inst.call("push", 5_000)
            inst.call("garbage", 2_000)
        }
    }

    @Test
    fun `大きな参照の配列1本も、要素の途中で区切って続ける`() {
        compare(budget = 64, minSlices = 1_000) { inst ->
            inst.call("array", 20_000)
            inst.call("garbage", 2_000)
        }
    }

    @Test
    fun `同じオブジェクトを指す参照ばかりの配列も、取り出しを手間に数えて区切る`() {
        // 要素は 1 つのオブジェクトを指す参照ばかり。2 つ目以降の取り出しは新しく数えないが、1 回で 1 の手間に数えるので、
        // 取り出しの全部が 1 つの区切りの中で終わらない（許可を持つ時間が要素の数に比例しない）
        compare(budget = 64, minSlices = 500) { inst ->
            inst.call("same", 20_000)
            inst.call("garbage", 2_000)
        }
    }

    @Test
    fun `同じオブジェクトを指す参照ばかりの幅の広い配列でも、1つの区切りで作業の列に作る枠は区切りの手間ほどに収まる`() {
        // 配列の走査は取り出しより先なので、走査が終わるまで作業の列は配列の長さまで伸びる。列は塊をつないだスタックなので、
        // 容量の境目（塊の大きさの数倍）をまたいでも、1 つの区切りで作る（0 で埋める）枠は、その区切りで積んだ分と塊 1 つの分しかない（#1122）
        val n = ChunkedStack.CHUNK * 5 + 7
        val slice = 64L
        for ((name, rt) in runtimes) {
            val mem = budget()
            rt.load(module).instantiate(config(mem)).use { inst ->
                inst.call("same", n.toLong())
                inst.call("garbage", 2_000)
                val run = checkNotNull(beginGcRecount(inst)) { "$name 数え直す頃でない" }
                var prev = 0L
                var maxSlots = 0L
                while (true) {
                    val r = run.advance(slice)
                    maxSlots = maxOf(maxSlots, run.queueAllocatedSlots - prev)
                    prev = run.queueAllocatedSlots
                    if (r != null) break
                }
                // 列は配列の長さまで伸びた（塊を何度も作った）
                assertTrue(prev >= n, "$name 作った枠 $prev")
                assertTrue(maxSlots <= ChunkedStack.CHUNK, "$name 1 つの区切りで作った枠 $maxSlots")
            }
        }
    }

    @Test
    fun `大きなテーブルの走査も、スロットの途中で区切って続ける`() {
        // ほぼ空（null のスロットは 8 つで手間 1）の部分と、根を入れた部分の両方を通る
        compare(budget = 50, minSlices = 500) { inst ->
            inst.call("fill", 10_000)
            inst.call("garbage", 2_000)
        }
    }

    @Test
    fun `辿る手間の上限は、区切っても1回の数え直しの合計で効く`() {
        for ((name, rt) in runtimes) {
            val mem = budget()
            rt.load(module).instantiate(config(mem)).use { inst ->
                inst.call("push", 2_000)
                inst.call("garbage", 2_000)
                val before = mem.usedBytes
                // 区切り 1 つ（100）は上限（1,000）より小さいが、合計で上限を超えたところでやめる
                val s = sliced(inst, budget = 100, maxWork = 1_000)
                assertEquals(-1L, s.result.releasedBytes, name)
                assertTrue(s.result.work in 1_001..1_200, "$name ${s.result.work}")
                assertEquals(s.result.work, s.slices.sum(), name)
                assertTrue(s.slices.size >= 10, "$name ${s.slices.size}")
                assertEquals(before, mem.usedBytes, name)
                // やめたときも、きっかけは 0 に戻す
                assertNull(recountGcObjectsIfDue(inst), name)
            }
        }
    }

    @Test
    fun `区切りの間に捨てたら、勘定を下げずに終わり、閉じた後も下げない`() {
        for ((name, rt) in runtimes) {
            val mem = budget()
            rt.load(module).instantiate(config(mem)).use { inst ->
                inst.call("push", 2_000)
                inst.call("garbage", 2_000)
                val before = mem.usedBytes
                val run = checkNotNull(beginGcRecount(inst)) { name }
                assertNull(run.advance(100), name)
                run.discard()
                val r = checkNotNull(run.advance(100)) { name }
                assertEquals(-1L, r.releasedBytes, name)
                assertTrue(!r.failed, name)
                assertEquals(before, mem.usedBytes, name)
            }
            // 区切りの間に閉じた（kill）: 勘定は全部返り、続きは下げずに終わる
            val mem2 = budget()
            val inst2 = rt.load(module).instantiate(config(mem2))
            inst2.call("push", 2_000)
            inst2.call("garbage", 2_000)
            val run2 = checkNotNull(beginGcRecount(inst2)) { name }
            assertNull(run2.advance(100), name)
            inst2.close()
            assertEquals(0L, mem2.usedBytes, name)
            val r2 = checkNotNull(run2.advance(100)) { name }
            assertEquals(-1L, r2.releasedBytes, name)
            assertTrue(!r2.failed, name)
            assertEquals(0L, mem2.usedBytes, name)
        }
    }

    @Test
    fun `途中の状態のヒープの見積もりは、数えている量に比例する`() {
        for ((name, rt) in runtimes) {
            val mem = budget()
            rt.load(module).instantiate(config(mem)).use { inst ->
                inst.call("push", 10_000)
                inst.call("garbage", 2_000)
                val run = checkNotNull(beginGcRecount(inst)) { name }
                // 数えている量（約 1.3 MB）の半分ほど
                assertTrue(run.heapEstimate > 500_000, "$name ${run.heapEstimate}")
                run.advance(Long.MAX_VALUE)
            }
        }
    }
}
