package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.MemoryAccount
import pro.ikili.kibicomputers.core.kernel.ProcessMemory
import pro.ikili.kibicomputers.core.runtime.WasmInstance
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmModule
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmTrapKind
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool

/**
 * GC のオブジェクトの RAM の勘定を、生きている量で数え直す（#1002。ADR 0048 の「GC のオブジェクト」）。
 * 呼び出しの間（WASM のスタックが空）に数え直す。どれもコンパイルありとインタプリタだけの両方で確かめる
 */
class GcRecountTest {
    private val runtimes = listOf("コンパイルあり" to EndiveRuntime(), "インタプリタだけ" to EndiveRuntime(compile = false))

    /** プロセスの上限が [pages] ページ（64 KiB ずつ）の勘定 */
    private fun budget(pages: Int = 4): ProcessMemory {
        val server = MemoryAccount(Long.MAX_VALUE / 4)
        val machine = MemoryAccount(1L shl 40, server)
        return machine.process(pages)
    }

    private fun config(budget: ProcessMemory?): WasmInstanceConfig =
        WasmInstanceConfig.builder().fuel(1L shl 40, null).tableLimit(Int.MAX_VALUE, budget).build()

    /** `%` を `$` に直す */
    private fun w(text: String): String = text.replace('%', '$')

    private val module by lazy {
        FuelInjector.inject(
            WitTool.wat(
                w(
                    """
                    (module
                      (type %s (struct (field (mut i32)) (field (mut anyref))))
                      (type %b (array (mut i8)))
                      (type %r (array (mut anyref)))
                      (global %keep (mut anyref) (ref.null any))
                      (global %ext (mut externref) (ref.null extern))
                      (table %t 4 anyref)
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
                      (func (export "clear")
                        (global.set %keep (ref.null any))
                        (global.set %ext (ref.null extern))
                        (table.set %t (i32.const 0) (ref.null any)))
                      (func (export "bytes") (param i32) (global.set %keep (array.new_default %b (local.get 0))))
                      (func (export "shared") (param i32) (global.set %keep (array.new %r (call %cell (ref.null any)) (local.get 0))))
                      (func (export "cycle")
                        (local %a (ref null %s))
                        (local.set %a (call %cell (ref.null any)))
                        (struct.set %s 1 (local.get %a) (local.get %a))
                        (global.set %keep (local.get %a)))
                      (func (export "table") (table.set %t (i32.const 0) (call %cell (ref.null any))))
                      (func (export "ext") (global.set %ext (extern.convert_any (call %cell (ref.null any)))))
                      (func (export "i31") (global.set %keep (ref.i31 (i32.const 5)))))
                    """.trimIndent(),
                ),
            ),
        ).bytes
    }

    /** struct `%s` 1 つ: 64 + 16（i32）+ 32（anyref。i31ref の分を足す） */
    private val cell = 112L

    /** anyref のテーブル 4 要素（20 + 16 バイトずつ） */
    private val table = 4 * 36L

    /** 数え直すきっかけ（64 KiB）を超える分の、捨てる struct の数 */
    private val garbageCells = 600L

    private fun forEachRuntime(block: (String, WasmModule) -> Unit) {
        for ((name, rt) in runtimes) block(name, rt.load(module))
    }

    /** 捨てるオブジェクトを作ってから数え直す */
    private fun recountAfterGarbage(inst: WasmInstance, name: String, maxWork: Long? = null): GcRecount {
        inst.call("garbage", garbageCells)
        return checkNotNull(recountGcObjectsIfDue(inst, maxWork)) { name }
    }

    @Test
    fun `捨てるオブジェクトを上限の何倍作っても、待ち点ごとに数え直せば止まらない`() {
        forEachRuntime { name, module ->
            val memory = budget()
            module.instantiate(config(memory)).use { inst ->
                // 600 × 112 バイト × 100 回 = 約 6.4 MiB（上限 256 KiB の約 25 倍）
                repeat(100) {
                    val r = recountAfterGarbage(inst, name)
                    assertTrue(r.releasedBytes > 0, "$name ${r.releasedBytes}")
                    assertEquals(table, memory.usedBytes, name)
                }
                assertNull(memory.lastRefusal, name)
            }
            assertEquals(0L, memory.usedBytes, name)
            // 数え直さなければ、累計で上限に届いて止まる（#939 の振る舞い）
            module.instantiate(config(budget())).use { inst ->
                val e = assertThrows<WasmTrapException>(name) { repeat(100) { inst.call("garbage", garbageCells) } }
                assertEquals(WasmTrapKind.OUT_OF_MEMORY, e.kind, name)
            }
        }
    }

    @Test
    fun `グローバル・テーブル・externrefの包み・循環・共有から辿れるオブジェクトは、確保のときと同じ見積もりで数え続ける`() {
        val cases = listOf(
            // 鎖の 50 個
            Triple("push", 50L, 50 * cell),
            // 自分を指す struct
            Triple("cycle", null, cell),
            Triple("table", null, cell),
            Triple("ext", null, cell),
            // 参照でない要素の配列も 1 要素 16 バイト（下げた後の array.copy が Object[] を作っても下回らない）
            Triple("bytes", 1000L, 64 + 16 * 1000L),
            // 同じ struct を 10 要素で共有する配列（anyref の要素は 32 バイト）
            Triple("shared", 10L, 64 + 32 * 10L + cell),
            // グローバルの i31ref は 1 つ 16 バイト
            Triple("i31", null, 16L),
        )
        forEachRuntime { name, module ->
            for ((export, arg, live) in cases) {
                val memory = budget(16)
                module.instantiate(config(memory)).use { inst ->
                    if (arg != null) inst.call(export, arg) else inst.call(export)
                    recountAfterGarbage(inst, "$name $export")
                    assertEquals(table + live, memory.usedBytes, "$name $export")
                    // 持ち続けたものは、手放してから数え直すと下がる
                    inst.call("clear")
                    recountAfterGarbage(inst, "$name $export")
                    assertEquals(table, memory.usedBytes, "$name $export")
                }
            }
        }
    }

    @Test
    fun `数え直した後も、持ち続けている分と合わせて上限を超える確保は断る`() {
        forEachRuntime { name, module ->
            val memory = budget()
            module.instantiate(config(memory)).use { inst ->
                inst.call("push", 1500)
                recountAfterGarbage(inst, name)
                assertEquals(table + 1500 * cell, memory.usedBytes, name)
                // 残りは 256 KiB - 144 - 168,000 バイト。1,000 個（112,000 バイト）は収まらない
                val e = assertThrows<WasmTrapException>(name) { inst.call("push", 1000) }
                assertEquals(WasmTrapKind.OUT_OF_MEMORY, e.kind, name)
            }
        }
    }

    @Test
    fun `前回から確保が閾値に届かなければ辿らず、閉じたインスタンスは数え直さない`() {
        forEachRuntime { name, module ->
            val memory = budget(16)
            val inst = module.instantiate(config(memory))
            inst.use {
                // 作ったばかり（確保なし）
                assertNull(recountGcObjectsIfDue(inst), name)
                inst.call("garbage", 10)
                assertNull(recountGcObjectsIfDue(inst), name)
                recountAfterGarbage(inst, name)
                // 数え直した直後は、確保がなければ辿らない
                assertNull(recountGcObjectsIfDue(inst), name)
                // 閾値は前回の生きている量と 64 KiB の大きい方: 生きている量が大きければ、その分を確保するまで辿らない
                inst.call("push", 1500)
                recountAfterGarbage(inst, name)
                inst.call("garbage", garbageCells)
                assertNull(recountGcObjectsIfDue(inst), name)
                inst.call("garbage", garbageCells * 2)
                assertNotNull(recountGcObjectsIfDue(inst), name)
            }
            assertNull(recountGcObjectsIfDue(inst), name)
            assertEquals(0L, memory.usedBytes, name)
        }
    }

    @Test
    fun `辿る手間の上限を超えたら、やめて勘定を下げない`() {
        forEachRuntime { name, module ->
            val memory = budget()
            module.instantiate(config(memory)).use { inst ->
                inst.call("push", 20)
                inst.call("garbage", garbageCells)
                val before = memory.usedBytes
                val r = checkNotNull(recountGcObjectsIfDue(inst, maxWork = 10)) { name }
                assertEquals(-1L, r.releasedBytes, name)
                assertTrue(r.work > 10, "$name ${r.work}")
                assertEquals(before, memory.usedBytes, name)
                // やめたときも、きっかけの量は 0 に戻す（待ち点のたびに辿り直さない）
                assertNull(recountGcObjectsIfDue(inst), name)
                // 次のきっかけ（やめたときに数えていた量（約 69 KiB）と 64 KiB の大きい方）まで確保すれば、また数え直す
                inst.call("garbage", garbageCells * 2)
                assertNotNull(recountGcObjectsIfDue(inst), name)
                assertEquals(table + 20 * cell, memory.usedBytes, name)
            }
        }
    }

    @Test
    fun `長い鎖を辿ってもJVMのスタックを使い切らない`() {
        forEachRuntime { name, module ->
            val memory = budget(512)
            module.instantiate(config(memory)).use { inst ->
                inst.call("push", 100_000)
                val r = recountAfterGarbage(inst, name)
                assertTrue(r.work >= 100_000 * 6, "$name ${r.work}")
                assertEquals(table + 100_000 * cell, memory.usedBytes, name)
            }
        }
    }
}
