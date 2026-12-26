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
import pro.ikili.kibicomputers.engine.endive.wasm.Parser
import pro.ikili.kibicomputers.engine.endive.wasm.types.GlobalImport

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

    private val module by lazy { gcModule() }

    /** [extraGlobals] は、`%ext` の後に足すグローバルの宣言（#1073） */
    private fun gcModule(extraGlobals: String = ""): ByteArray =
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
                      $extraGlobals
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

    /** 挿入した後の [bytes] のグローバルの数（import したものを含む。数え直しはグローバル 1 つを手間 1 に数える。#1073） */
    private fun globalCount(bytes: ByteArray): Long {
        val m = Parser.parse(bytes)
        val imports = m.importSection()
        val imported = (0 until imports.importCount()).count { imports.getImport(it) is GlobalImport }
        return (imported + m.globalSection().globalCount()).toLong()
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
    fun `数え直した後の空きが閾値より小さくても、空きの半分を使ったら数え直すので、待ち点ごとに捨てる分は上限に届かない`() {
        forEachRuntime { name, module ->
            val memory = budget()
            module.instantiate(config(memory)).use { inst ->
                // 生きている量 168,000 バイト（閾値も 168,000）。数え直した後の空きは約 94,000 バイトで、閾値より小さい
                inst.call("push", 1500)
                recountAfterGarbage(inst, name)
                repeat(20) {
                    // 捨てる 67,200 バイトは閾値に届かないが、残り（約 27,000 バイト）以上なので数え直す
                    inst.call("garbage", garbageCells)
                    val r = checkNotNull(recountGcObjectsIfDue(inst)) { "$name $it" }
                    assertTrue(r.releasedBytes > 0, "$name ${r.releasedBytes}")
                    assertEquals(table + 1500 * cell, memory.usedBytes, name)
                }
                assertNull(memory.lastRefusal, name)
                // 確保が 4 KiB に届かなければ、残りが少なくても辿らない
                inst.call("garbage", 10)
                assertNull(recountGcObjectsIfDue(inst), name)
            }
        }
    }

    @Test
    fun `辿って思いがけない例外が出たら、勘定を下げずに不具合として返し、閉じた後の例外は不具合にしない`() {
        forEachRuntime { name, module ->
            val memory = budget()
            module.instantiate(config(memory)).use { inst ->
                inst.call("garbage", garbageCells)
                val before = memory.usedBytes
                val r = checkNotNull(recountGcObjectsIfDue(inst, beforeCount = { throw IllegalStateException("不具合") })) { name }
                assertTrue(r.failed, name)
                assertEquals(-1L, r.releasedBytes, name)
                assertEquals(before, memory.usedBytes, name)
                // 次のきっかけまで確保すれば、また数え直す（このときは下がる）
                inst.call("garbage", garbageCells * 2)
                val ok = checkNotNull(recountGcObjectsIfDue(inst)) { name }
                assertTrue(!ok.failed && ok.releasedBytes > 0, "$name ${ok.releasedBytes}")
            }
            // 辿っている最中に閉じた（kill と重なった）: 例外は捨て、不具合にしない。閉じたときに数えた分はすべて返っている
            val inst = module.instantiate(config(memory))
            inst.call("garbage", garbageCells)
            val r = checkNotNull(
                recountGcObjectsIfDue(inst, beforeCount = {
                    inst.close()
                    throw IllegalStateException("閉じたインスタンス")
                }),
            ) { name }
            assertTrue(!r.failed, name)
            assertEquals(-1L, r.releasedBytes, name)
            assertEquals(0L, memory.usedBytes, name)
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


    @Test
    fun `nullの参照と参照でないグローバルも、回る手間を1つ1で数え直しの手間に数える`() {
        val nulls = 500
        val scalars = 500
        val extra = (0 until nulls).joinToString(" ") { "(global %n$it (mut anyref) (ref.null any))" } + " " +
            (0 until scalars).joinToString(" ") { "(global %i$it (mut i32) (i32.const $it))" }
        val variants = listOf(module, gcModule(extra))
        // 挿入の後も、足したグローバルはそのまま残る
        assertEquals((nulls + scalars).toLong(), globalCount(variants[1]) - globalCount(variants[0]))
        for ((name, rt) in runtimes) {
            val results = variants.map { bytes ->
                val memory = budget()
                rt.load(bytes).instantiate(config(memory)).use { inst ->
                    inst.call("push", 20)
                    val r = recountAfterGarbage(inst, name)
                    assertTrue(r.releasedBytes > 0, "$name ${r.releasedBytes}")
                    // 生きている量はどちらも同じ（テーブルと、持ち続ける 20 個）
                    assertEquals(table + 20 * cell, memory.usedBytes, name)
                    r.work
                }
            }
            // 直す前は、null の参照と参照でないグローバルを回っても手間 0 だった
            assertEquals((nulls + scalars).toLong(), results[1] - results[0], "$name $results")
        }
    }

    @Test
    fun `nullでない参照のグローバルは、先払いの1だけで根として二重には引かない`() {
        val globals = globalCount(module)
        // struct `%s` 1 つを辿る手間: OBJECT_WORK + フィールド 2 つ
        val cellWork = GcLiveCount.OBJECT_WORK + 2
        val cases = listOf(
            // 鎖の 20 個を指すグローバル（根は 1 つ）
            Triple("push", 20L, 20 * cellWork),
            // 自分を指す参照の取り出しは、もう訪れたものなので新しく数えないが、取り出し 1 回で手間 1（#1095）
            Triple("cycle", null, cellWork + 1),
            // externref の包みは数えず、中身を辿る
            Triple("ext", null, cellWork),
            // i31ref のグローバルは辿るものがない
            Triple("i31", null, 0L),
            // テーブルのスロット（null でないもの）は根として 1 を引く。4 スロットの走査は 4 / 8 = 0
            Triple("table", null, cellWork + 1),
        )
        forEachRuntime { name, module ->
            for ((export, arg, traversed) in cases) {
                module.instantiate(config(budget(16))).use { inst ->
                    if (arg != null) inst.call(export, arg) else inst.call(export)
                    val r = recountAfterGarbage(inst, "$name $export")
                    assertEquals(globals + traversed, r.work, "$name $export")
                }
            }
        }
    }

    @Test
    fun `グローバルの先払いが上限を超えるなら、1つも回らずにやめて、先払いの分だけ手間に数える`() {
        val extra = (0 until 500).joinToString(" ") { "(global %n$it (mut anyref) (ref.null any))" }
        val bytes = gcModule(extra)
        val globals = globalCount(bytes)
        assertTrue(globals > 500, "$globals")
        for ((name, rt) in runtimes) {
            val memory = budget()
            rt.load(bytes).instantiate(config(memory)).use { inst ->
                inst.call("push", 20)
                inst.call("garbage", garbageCells)
                val before = memory.usedBytes
                // 上限（100）がグローバルの数より小さい。辿る前にやめるので、手間は先払いの分だけ（オブジェクトは 1 つも辿らない）
                val r = checkNotNull(recountGcObjectsIfDue(inst, maxWork = 100)) { name }
                assertEquals(-1L, r.releasedBytes, name)
                assertEquals(globals, r.work, name)
                assertEquals(before, memory.usedBytes, name)
            }
        }
    }

    /** 大きなテーブル（10 万スロット）を持つモジュール */
    private val bigModule by lazy {
        FuelInjector.inject(
            WitTool.wat(
                w(
                    """
                    (module
                      (type %s (struct (field (mut i32)) (field (mut anyref))))
                      (table %t 100000 anyref)
                      (func %cell (param %next anyref) (result (ref %s)) (struct.new %s (i32.const 1) (local.get %next)))
                      (func (export "garbage") (param %n i32)
                        (loop %l
                          (drop (call %cell (ref.null any)))
                          (local.tee %n (i32.sub (local.get %n) (i32.const 1)))
                          (br_if %l)))
                      (func (export "fill") (table.fill %t (i32.const 0) (ref.i31 (i32.const 7)) (i32.const 100000))))
                    """.trimIndent(),
                ),
            ),
        ).bytes
    }

    /** exnref のグローバルに例外の値を持つモジュール（数えられない参照） */
    private val exnModule by lazy {
        FuelInjector.inject(
            WitTool.wat(
                w(
                    """
                    (module
                      (type %s (struct (field (mut i32)) (field (mut anyref))))
                      (tag %e)
                      (global %ex (mut exnref) (ref.null exn))
                      (func %cell (param %next anyref) (result (ref %s)) (struct.new %s (i32.const 1) (local.get %next)))
                      (func (export "garbage") (param %n i32)
                        (loop %l
                          (drop (call %cell (ref.null any)))
                          (local.tee %n (i32.sub (local.get %n) (i32.const 1)))
                          (br_if %l)))
                      (func (export "catch")
                        (global.set %ex (block (result exnref) (try_table (catch_all_ref 0) (throw %e)) (unreachable)))))
                    """.trimIndent(),
                ),
            ),
        ).bytes
    }

    /** テーブルを export するモジュール */
    private val exporterModule by lazy {
        FuelInjector.inject(WitTool.wat(w("""(module (table (export "t") 4 anyref) (func (export "nop")))"""))).bytes
    }

    /** テーブルを import するモジュール */
    private val importerModule by lazy {
        FuelInjector.inject(
            WitTool.wat(
                w(
                    """
                    (module
                      (type %s (struct (field (mut i32)) (field (mut anyref))))
                      (import "a" "t" (table 4 anyref))
                      (func %cell (param %next anyref) (result (ref %s)) (struct.new %s (i32.const 1) (local.get %next)))
                      (func (export "garbage") (param %n i32)
                        (loop %l
                          (drop (call %cell (ref.null any)))
                          (local.tee %n (i32.sub (local.get %n) (i32.const 1)))
                          (br_if %l))))
                    """.trimIndent(),
                ),
            ),
        ).bytes
    }

    @Test
    fun `ほぼ空の大きなテーブルの走査も手間に数え、上限を超えるなら走査せずにやめ、次のきっかけを遠くする`() {
        // グローバル（挿入が足したもの）は 1 つ 1 で数える（#1073）
        val globals = globalCount(bigModule)
        for ((name, rt) in runtimes) {
            val module = rt.load(bigModule)
            val memory = budget(128)
            module.instantiate(config(memory)).use { inst ->
                val before = memory.usedBytes
                // 10 万スロットを 8 スロットで手間 1 に数える（null のスロットだけでも、燃料 0 では走らせない）
                inst.call("garbage", garbageCells)
                val r = checkNotNull(recountGcObjectsIfDue(inst)) { name }
                assertEquals(12_500L + globals, r.work, name)
                assertTrue(r.releasedBytes > 0, "$name ${r.releasedBytes}")
                assertEquals(before, memory.usedBytes, name)
                // 次のきっかけは、辿った手間のバイト換算（（12,500 + グローバルの数）× 16 = 約 200,000 バイト）まで確保してから
                inst.call("garbage", garbageCells)
                assertNull(recountGcObjectsIfDue(inst), name)
                inst.call("garbage", 1300)
                // 上限が走査の分より小さければ、1 スロットも走査せずにやめる（勘定は下げない。グローバルの分は先に引いている）
                val cut = checkNotNull(recountGcObjectsIfDue(inst, maxWork = 1000)) { name }
                assertEquals(-1L, cut.releasedBytes, name)
                assertEquals(12_500L + globals, cut.work, name)
            }
        }
    }

    @Test
    fun `テーブルを多数の根で埋めたプログラムも、上限に根の分を足してあるので数え直せる`() {
        for ((name, rt) in runtimes) {
            val module = rt.load(bigModule)
            val memory = budget(128)
            module.instantiate(config(memory)).use { inst ->
                inst.call("fill")
                val before = memory.usedBytes
                // 数えている量が小さい（約 67 KiB）ので、根 10 万個の分を足さなければ、辿る上限（約 7 万）を超えてやめてしまう
                inst.call("garbage", garbageCells)
                val r = checkNotNull(recountGcObjectsIfDue(inst)) { name }
                assertTrue(r.releasedBytes > 0, "$name ${r.releasedBytes}")
                assertTrue(r.work >= 100_000, "$name ${r.work}")
                assertEquals(before, memory.usedBytes, name)
            }
        }
    }

    @Test
    fun `知らない参照（exnrefの例外の値）を持つインスタンスは、数えずにやめて勘定を下げない`() {
        for ((name, rt) in runtimes) {
            val module = rt.load(exnModule)
            val memory = budget()
            module.instantiate(config(memory)).use { inst ->
                inst.call("catch")
                inst.call("garbage", garbageCells)
                val before = memory.usedBytes
                val r = checkNotNull(recountGcObjectsIfDue(inst)) { name }
                assertEquals(-1L, r.releasedBytes, name)
                assertEquals(before, memory.usedBytes, name)
            }
            assertEquals(0L, memory.usedBytes, name)
        }
    }

    @Test
    fun `テーブルをimportするモジュールは、ほかのインスタンスのオブジェクトを指しうるので数えない`() {
        for ((name, rt) in runtimes) {
            val exporter = rt.load(exporterModule).instantiate(config(null))
            exporter.use {
                val memory = budget()
                val importerConfig = WasmInstanceConfig.builder().fuel(1L shl 40, null).tableLimit(Int.MAX_VALUE, memory)
                    .importExtern("a", "t", checkNotNull(exporter.extern("t")) { name }).build()
                rt.load(importerModule).instantiate(importerConfig).use { inst ->
                    inst.call("garbage", garbageCells)
                    val before = memory.usedBytes
                    val r = checkNotNull(recountGcObjectsIfDue(inst)) { name }
                    assertEquals(-1L, r.releasedBytes, name)
                    assertEquals(0L, r.work, name)
                    assertEquals(before, memory.usedBytes, name)
                }
            }
        }
    }

    @Test
    fun `数え直しの間に確保があったら結果を捨て、閉じた後は反映しない`() {
        val memory = budget()
        val base = memory.usedBytes
        val gc = GcAllocations(memory)
        assertTrue(gc.allocate(100_000))
        assertEquals(base + 100_000L, memory.usedBytes)
        val epoch = gc.recountEpoch()
        // 数えている間に確保があった（前借りもした）: 捨てる（勘定もきっかけも変えない）
        assertTrue(gc.allocate(10))
        assertEquals(-1L, gc.applyRecount(0, epoch, 5))
        assertEquals(base + 100_000L + GcAllocations.PREFETCH_BYTES, memory.usedBytes)
        assertTrue(gc.recountDue())
        // 確保がなければ反映する（確保を断らないための前借りの残りも返す）
        assertEquals(100_000L + GcAllocations.PREFETCH_BYTES, gc.applyRecount(0, gc.recountEpoch(), 5))
        assertEquals(base, memory.usedBytes)
        // 数えている間に閉じた: 反映せず、返した分を二度返さない
        assertTrue(gc.allocate(100_000))
        val epoch2 = gc.recountEpoch()
        gc.releaseAll()
        assertEquals(base, memory.usedBytes)
        assertEquals(-1L, gc.applyRecount(0, epoch2, 5))
        assertEquals(base, memory.usedBytes)
        assertTrue(!gc.recountDue())
    }
}
