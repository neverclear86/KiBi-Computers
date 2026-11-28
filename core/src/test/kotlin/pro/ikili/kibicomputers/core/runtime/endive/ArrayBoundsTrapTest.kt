package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.runtime.WasmException
import pro.ikili.kibicomputers.core.runtime.WasmFunctionType
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmModule
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmTrapKind
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool

/**
 * GC の配列の命令の範囲の外で、JVM の例外が漏れずにトラップになる（#1003。ADR 0329 の「追記（#1003）」）。
 *
 * Endive 1.2.0 は、オフセットと長さを符号付きの `int` のまま足して確かめるので、負のオフセットや桁あふれで
 * `ArrayIndexOutOfBoundsException`（計測なしの負の長さの `array.new_*` は `NegativeArraySizeException`）が漏れていた。
 * どれもコンパイルありとインタプリタだけ、計測ありと計測なしの 4 通りで確かめる
 */
class ArrayBoundsTrapTest {
    private val runtimes = listOf("コンパイルあり" to EndiveRuntime(), "インタプリタだけ" to EndiveRuntime(compile = false))

    private val wat = """
        (module
          (type ${'$'}b (array (mut i8)))
          (type ${'$'}r (array (mut anyref)))
          (type ${'$'}f (array (mut funcref)))
          (data ${'$'}d "0123456789")
          (elem ${'$'}e funcref (ref.func ${'$'}g) (ref.func ${'$'}g) (ref.func ${'$'}g) (ref.func ${'$'}g) (ref.func ${'$'}g)
            (ref.func ${'$'}g) (ref.func ${'$'}g) (ref.func ${'$'}g) (ref.func ${'$'}g) (ref.func ${'$'}g))
          (func ${'$'}g)
          (func (export "fill") (param i32 i32)
            (array.fill ${'$'}b (array.new_default ${'$'}b (i32.const 10)) (local.get 0) (i32.const 7) (local.get 1)))
          (func (export "fillRef") (param i32 i32)
            (array.fill ${'$'}r (array.new_default ${'$'}r (i32.const 10)) (local.get 0) (ref.null any) (local.get 1)))
          (func (export "copy") (param i32 i32 i32)
            (array.copy ${'$'}b ${'$'}b (array.new_default ${'$'}b (i32.const 10)) (local.get 0)
              (array.new_default ${'$'}b (i32.const 10)) (local.get 1) (local.get 2)))
          (func (export "copyRef") (param i32 i32 i32)
            (array.copy ${'$'}r ${'$'}r (array.new_default ${'$'}r (i32.const 10)) (local.get 0)
              (array.new_default ${'$'}r (i32.const 10)) (local.get 1) (local.get 2)))
          (func (export "initData") (param i32 i32 i32)
            (array.init_data ${'$'}b ${'$'}d (array.new_default ${'$'}b (i32.const 10)) (local.get 0) (local.get 1) (local.get 2)))
          (func (export "initElem") (param i32 i32 i32)
            (array.init_elem ${'$'}f ${'$'}e (array.new_default ${'$'}f (i32.const 10)) (local.get 0) (local.get 1) (local.get 2)))
          (func (export "newData") (param i32 i32) (result i32)
            (array.len (array.new_data ${'$'}b ${'$'}d (local.get 0) (local.get 1))))
          (func (export "newElem") (param i32 i32) (result i32)
            (array.len (array.new_elem ${'$'}f ${'$'}e (local.get 0) (local.get 1))))
          (func (export "newArr") (param i32) (result i32)
            (array.len (array.new ${'$'}b (i32.const 7) (local.get 0))))
          (func (export "newArrRef") (param i32) (result i32)
            (array.len (array.new ${'$'}r (ref.null any) (local.get 0))))
          (func (export "newDefault") (param i32) (result i32)
            (array.len (array.new_default ${'$'}b (local.get 0))))
          (func (export "newDefaultRef") (param i32) (result i32)
            (array.len (array.new_default ${'$'}r (local.get 0))))
          ;; 要素・データのセグメントを落としてから使う（落としたセグメントは、長さ 0 として扱われる）
          (func (export "initElemDropped") (param i32 i32 i32)
            (elem.drop ${'$'}e)
            (array.init_elem ${'$'}f ${'$'}e (array.new_default ${'$'}f (i32.const 10)) (local.get 0) (local.get 1) (local.get 2)))
          (func (export "initDataDropped") (param i32 i32 i32)
            (data.drop ${'$'}d)
            (array.init_data ${'$'}b ${'$'}d (array.new_default ${'$'}b (i32.const 10)) (local.get 0) (local.get 1) (local.get 2)))
          (func (export "newElemDropped") (param i32 i32) (result i32)
            (elem.drop ${'$'}e)
            (array.len (array.new_elem ${'$'}f ${'$'}e (local.get 0) (local.get 1))))
          (func (export "newDataDropped") (param i32 i32) (result i32)
            (data.drop ${'$'}d)
            (array.len (array.new_data ${'$'}b ${'$'}d (local.get 0) (local.get 1))))
          ;; ゲストの try_table の catch_all でも、漏れた分は捕まえられない（トラップと同じ）
          (func (export "fillCaught") (param i32 i32) (result i32)
            (block ${'$'}h
              (try_table (catch_all ${'$'}h)
                (array.fill ${'$'}b (array.new_default ${'$'}b (i32.const 10)) (local.get 0) (i32.const 7) (local.get 1)))
              (return (i32.const 0)))
            (i32.const 1)))
    """.trimIndent()

    private val neg1 = -1L
    private val min = Int.MIN_VALUE.toLong()
    private val max = Int.MAX_VALUE.toLong()

    /** 2 つの引数（オフセット・長さ）の命令で、修正の前に JVM の例外が漏れていた組 */
    private val leaked2 = listOf(listOf(neg1, 2L), listOf(min, 2L), listOf(max, 2L))

    /** 3 つの引数（宛先・元・長さ）の命令で、修正の前に JVM の例外が漏れていた組 */
    private val leaked3 = listOf(
        listOf(neg1, 0L, 2L), listOf(0L, neg1, 2L), listOf(min, 0L, 2L), listOf(0L, min, 2L), listOf(max, 0L, 2L),
    )

    /**
     * 仕様ではトラップだが、Endive 1.2.0 は何もせずに成功する組（長さ 0 で負のオフセット、負の長さ）。
     * 漏れはしないので #1003 では直さず、今の振る舞いを固定する（上流への報告と後始末は #1057）
     */
    private val silent2 = listOf(listOf(neg1, 0L), listOf(0L, neg1))
    private val silent3 = listOf(listOf(neg1, 0L, 0L), listOf(0L, neg1, 0L), listOf(0L, 0L, neg1))

    private fun forEachModule(block: (String, WasmModule) -> Unit) {
        val plain = WitTool.wat(wat)
        val metered = FuelInjector.inject(plain).bytes
        for ((rtName, rt) in runtimes) {
            for ((modName, bytes) in listOf("計測なし" to plain, "計測あり" to metered)) {
                val module = rt.load(bytes)
                // コンパイルありの経路（Shaded の同じ処理）を本当に通す: インタプリタに落ちた関数がない
                assertNull(module.interpreterUse, "$rtName・$modName")
                block("$rtName・$modName", module)
            }
        }
    }

    private val config = WasmInstanceConfig.builder().fuel(1L shl 40, null).build()

    /** [fn] を [args] で呼んで、トラップ以外の例外を漏らさずにトラップすることを確かめ、そのトラップを返す */
    private fun assertTraps(module: WasmModule, label: String, fn: String, args: List<Long>): WasmTrapException =
        module.instantiate(config).use { inst ->
            val thrown = runCatching { inst.call(fn, *args.toLongArray()) }.exceptionOrNull()
            assertTrue(thrown is WasmTrapException, "$label $fn$args: トラップでない: $thrown")
            thrown as WasmTrapException
        }

    @Test
    fun `負のオフセットと桁あふれは、JVMの例外を漏らさずOTHERのトラップになる`() {
        forEachModule { label, module ->
            for (fn in listOf("fill", "fillRef")) {
                for (args in leaked2 + listOf(listOf(1L, max))) {
                    val e = assertTraps(module, label, fn, args)
                    assertEquals(WasmTrapKind.OTHER, e.kind, "$label $fn$args")
                    assertEquals("out of bounds array or segment access", e.message, "$label $fn$args")
                }
            }
            for (fn in listOf("copy", "copyRef", "initData", "initElem")) {
                for (args in leaked3) assertEquals(WasmTrapKind.OTHER, assertTraps(module, label, fn, args).kind, "$label $fn$args")
            }
            // 元のオフセットが大きい組は、copy・init_elem だけが漏れていた（init_data は Endive がデータの範囲外として断る）
            for (fn in listOf("copy", "copyRef", "initElem")) {
                assertEquals(WasmTrapKind.OTHER, assertTraps(module, label, fn, listOf(0L, max, 2L)).kind, "$label $fn")
            }
            assertEquals(WasmTrapKind.MEMORY_OUT_OF_BOUNDS, assertTraps(module, label, "initData", listOf(0L, max, 2L)).kind, label)
            for (args in listOf(listOf(neg1, 2L), listOf(min, 2L))) {
                assertEquals(WasmTrapKind.OTHER, assertTraps(module, label, "newData", args).kind, "$label newData$args")
            }
            for (args in leaked2) assertEquals(WasmTrapKind.OTHER, assertTraps(module, label, "newElem", args).kind, "$label newElem$args")
        }
    }

    @Test
    fun `負の長さのarray_newとarray_new_defaultとarray_new_dataとarray_new_elemは、計測なしでもトラップになる`() {
        forEachModule { label, module ->
            // 計測ありは kibi.gc_alloc が先に断る（#939）。計測なしは NegativeArraySizeException を変えたもの
            val expected = if (label.endsWith("計測あり")) WasmTrapKind.OUT_OF_MEMORY else WasmTrapKind.OTHER
            for (fn in listOf("newData", "newElem")) {
                assertEquals(expected, assertTraps(module, label, fn, listOf(0L, neg1)).kind, "$label $fn")
            }
            for (fn in listOf("newArr", "newArrRef", "newDefault", "newDefaultRef")) {
                assertEquals(expected, assertTraps(module, label, fn, listOf(neg1)).kind, "$label $fn")
            }
        }
    }

    @Test
    fun `落としたセグメントのarray_init_elemは、元のオフセットと長さの和が0以下の組だけNullPointerExceptionが漏れる（残っていること）`() {
        forEachModule { label, module ->
            // 落としたセグメントは長さ 0 の扱い。Endive 1.2.0 の array.init_elem は、null のセグメントの initializers() を呼ぶ前に
            // 「元のオフセット + 長さ > 0」でしか断らないので、和が 0 以下だと NullPointerException が漏れる（#1057）。変換しない
            for (args in listOf(listOf(0L, neg1, 1L), listOf(0L, -2L, 1L))) {
                module.instantiate(config).use { inst ->
                    val thrown = runCatching { inst.call("initElemDropped", *args.toLongArray()) }.exceptionOrNull()
                    assertTrue(thrown is NullPointerException, "$label initElemDropped$args: $thrown")
                }
            }
            // ほかの組は、Endive 自身のトラップか、変換したトラップ
            for (args in listOf(listOf(0L, 0L, 1L), listOf(neg1, 0L, 1L), listOf(0L, neg1, 2L))) {
                assertEquals(WasmTrapKind.TABLE_OUT_OF_BOUNDS, assertTraps(module, label, "initElemDropped", args).kind, "$label $args")
            }
            for (args in listOf(listOf(0L, neg1, 1L), listOf(0L, -2L, 1L))) {
                assertEquals(WasmTrapKind.OTHER, assertTraps(module, label, "initDataDropped", args).kind, "$label $args")
            }
            for (args in listOf(listOf(0L, 0L, 1L), listOf(neg1, 0L, 1L))) {
                assertEquals(WasmTrapKind.MEMORY_OUT_OF_BOUNDS, assertTraps(module, label, "initDataDropped", args).kind, "$label $args")
            }
            assertEquals(WasmTrapKind.TABLE_OUT_OF_BOUNDS, assertTraps(module, label, "newElemDropped", listOf(neg1, 1L)).kind, label)
            assertEquals(WasmTrapKind.OTHER, assertTraps(module, label, "newDataDropped", listOf(neg1, 1L)).kind, label)
            // 長さ 0 は何もせずに成功する
            module.instantiate(config).use { inst ->
                inst.call("initElemDropped", 0, 0, 0)
                inst.call("initDataDropped", 0, 0, 0)
                assertEquals(0L, inst.call("newDataDropped", 0, 0).single(), label)
            }
        }
    }

    @Test
    fun `範囲の中と、Endiveがもう断っていた範囲の外は、今までどおり`() {
        forEachModule { label, module ->
            module.instantiate(config).use { inst ->
                inst.call("fill", 9, 1)
                inst.call("copy", 0, 5, 5)
                inst.call("initData", 2, 3, 7)
                inst.call("initElem", 0, 0, 10)
                assertEquals(10L, inst.call("newData", 0, 10).single(), label)
                assertEquals(3L, inst.call("newElem", 7, 3).single(), label)
            }
            // 和が長さを 1 だけ超える（符号付きでも確かめに当たる）ものは、Endive 自身のトラップ
            assertEquals(WasmTrapKind.OTHER, assertTraps(module, label, "fill", listOf(5L, 6L)).kind, label)
            assertEquals(WasmTrapKind.MEMORY_OUT_OF_BOUNDS, assertTraps(module, label, "newData", listOf(5L, 6L)).kind, label)
            assertEquals(WasmTrapKind.TABLE_OUT_OF_BOUNDS, assertTraps(module, label, "newElem", listOf(5L, 6L)).kind, label)
        }
    }

    @Test
    fun `長さ0の負のオフセットと負の長さは、Endive 1_2_0では何もせずに成功する（残っていること）`() {
        forEachModule { label, module ->
            module.instantiate(config).use { inst ->
                for (fn in listOf("fill", "fillRef")) for (args in silent2) inst.call(fn, *args.toLongArray())
                for (fn in listOf("copy", "copyRef", "initData", "initElem")) for (args in silent3) inst.call(fn, *args.toLongArray())
                assertEquals(0L, inst.call("newData", neg1, 0).single(), label)
                assertEquals(0L, inst.call("newElem", neg1, 0).single(), label)
            }
        }
    }

    @Test
    fun `漏れた例外はゲストのtry_tableでは捕まえられない`() {
        forEachModule { label, module ->
            module.instantiate(config).use { inst ->
                // 範囲の外として Endive が投げたトラップも、捕まえられない（どちらもトラップ）
                for (args in listOf(listOf(neg1, 2L), listOf(5L, 6L))) {
                    val e = assertThrows<WasmTrapException>("$label $args") { inst.call("fillCaught", *args.toLongArray()) }
                    assertEquals(WasmTrapKind.OTHER, e.kind, "$label $args")
                }
                assertEquals(0L, inst.call("fillCaught", 0, 10).single(), label)
            }
        }
    }

    @Test
    fun `start関数で漏れてもトラップになる`() {
        val bytes = WitTool.wat(
            """
            (module
              (type ${'$'}b (array (mut i8)))
              (func ${'$'}s (array.fill ${'$'}b (array.new_default ${'$'}b (i32.const 10)) (i32.const -1) (i32.const 7) (i32.const 2)))
              (start ${'$'}s))
            """.trimIndent(),
        )
        for ((name, rt) in runtimes) {
            for ((modName, b) in listOf("計測なし" to bytes, "計測あり" to FuelInjector.inject(bytes).bytes)) {
                val module = rt.load(b)
                val thrown = runCatching { module.instantiate(config).close() }.exceptionOrNull()
                assertTrue(thrown is WasmTrapException, "$name・$modName: $thrown")
                assertEquals(WasmTrapKind.OTHER, (thrown as WasmTrapException).kind, "$name・$modName")
            }
        }
    }

    @Test
    fun `ホストの関数が投げたIndexOutOfBoundsExceptionは、トラップに変えずにそのまま投げる`() {
        val bytes = WitTool.wat(
            """
            (module
              (import "host" "f" (func ${'$'}f))
              (func (export "run") (call ${'$'}f)))
            """.trimIndent(),
        )
        for ((name, rt) in runtimes) {
            val module = rt.load(bytes)
            val original = ArrayIndexOutOfBoundsException("ホストの不具合")
            val cfg = WasmInstanceConfig.builder()
                .hostFunction("host", "f", WasmFunctionType.of(emptyList(), emptyList())) { _, _ -> throw original }
                .build()
            module.instantiate(cfg).use { inst ->
                val thrown = runCatching { inst.call("run") }.exceptionOrNull()
                assertSame(original, thrown, name)
                assertTrue(thrown !is WasmException, name)
            }
        }
    }
}
