package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.WasmBinary
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import run.endive.compiler.InterpreterFallback
import run.endive.compiler.internal.ByteClassCollector
import run.endive.compiler.internal.Compiler
import run.endive.wasm.Parser

/**
 * Endive のクラスの定数プールの見積もり（#1136。[ClassPoolWork]）。
 *
 * 実物の Endive 1.2.0 で、組の作り直し（`loadChunkedClass` の半減）と bridge への切り替えを数えて比べる。数えるために、テストでだけ
 * Endive の内部の `Compiler` に、作ったクラスを覚える collector を渡す（本番のコードは内部の API を使わない）。時間では判定しない。
 */
class ClassPoolWorkTest {
    /** 1 回のコンパイルで Endive が作ったもの */
    private class Emitted(
        /** collector を作った回数（`loadChunkedClass` の 1 回の試み・bridge への切り替えごとに 1 つ） */
        val collectors: Int,
        /** 最後に残ったクラスの名前と定数プールの枠の数 */
        val pools: Map<String, Int>,
        val failure: Throwable?,
    ) {
        val groups: Map<String, Int> get() = pools.filterKeys { "FuncGroup_" in it }
        val bridged: Boolean get() = pools.keys.any { "CallIndirectBridge_" in it }
    }

    /** [bytes] を Endive の内部の `Compiler` で作る（[groupSize] が 0 なら既定の大きさ） */
    private fun emit(bytes: ByteArray, groupSize: Int = 0): Emitted {
        var collectors = 0
        val builder = Compiler.builder(Parser.parse(bytes)).withInterpreterFallback(InterpreterFallback.FAIL)
            .withClassCollectorFactory { collectors++; ByteClassCollector() }
        if (groupSize > 0) builder.withMaxFunctionsPerClass(groupSize)
        return try {
            val result = builder.build().compile()
            Emitted(collectors, result.classBytes().mapValues { (_, b) -> pool(b) }, null)
        } catch (e: RuntimeException) {
            Emitted(collectors, emptyMap(), e)
        }
    }

    /** クラスファイルの constant_pool_count */
    private fun pool(b: ByteArray): Int = ((b[8].toInt() and 0xFF) shl 8) or (b[9].toInt() and 0xFF)

    /** 見積もった大きさを Endive に渡したとき、Endive が組を縮めず、本体のクラスの溢れも見積もりの中に収まる */
    private fun assertPlanHolds(bytes: ByteArray): Pair<ClassPoolWork.Plan, Emitted> {
        val module = Parser.parse(bytes)
        val plan = ClassPoolWork.plan(module)
        assertFalse(plan.overflows)
        val emitted = emit(bytes, plan.groupSize)
        assertEquals(null, emitted.failure)
        val functions = module.importSection().count(run.endive.wasm.types.ExternalType.FUNCTION) + module.functionSection().functionCount()
        // 組を縮めていれば、組のクラスの数が増える
        assertEquals((functions + plan.groupSize - 1) / plan.groupSize, emitted.groups.size, "Endive が組を縮めた: ${emitted.groups}")
        assertTrue(emitted.groups.values.all { it <= ClassPoolWork.POOL_LIMIT })
        if (plan.rebuilds == 1) assertFalse(emitted.bridged, "本体のクラスが溢れないと見積もったのに bridge に切り替えた")
        return plan to emitted
    }

    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/$name")) { "$name がリソースにない" }.use { it.readBytes() }

    /** [functions] 個の関数が、それぞれ異なる i64 の定数を [perFunction] 個ずつ足して返す */
    private fun denseConstants(functions: Int, perFunction: Int): ByteArray = WasmBinary().run {
        repeat(functions) { f ->
            val body = java.io.ByteArrayOutputStream()
            body.write(WasmBinary.code(0x42, 0))
            repeat(perFunction) { body.write(WasmBinary.code(0x42, WasmBinary.sleb(1_000_000_000_000L + f * 1_000L + it), 0x7C)) }
            func(emptyList(), listOf(WasmBinary.I64), body.toByteArray())
        }
        build()
    }

    @Test
    fun `関数が少なくても定数の濃いモジュールは、Endive だけだと組を半分にして作り直すが、見積もった大きさを渡せば作り直さない`() {
        // 関数 200 個 × 異なる i64 の定数 400 個。全体で約 16 万枠なので、12,288 → 6,144 → … → 64 の空の半減（全部 1 組のまま）が続く
        val bytes = denseConstants(200, 400)
        val (plan, planned) = assertPlanHolds(bytes)
        assertTrue(plan.groupSize < ClassPoolWork.DEFAULT_GROUP_SIZE)
        assertEquals(1, plan.rebuilds)
        val alone = emit(bytes)
        // Endive の試みの回数（collector の数）は、半減の段の数だけ多い。渡せば、溢れない普通のモジュールと同じく 1 回で作る
        assertTrue(alone.collectors >= planned.collectors + 7, "alone=${alone.collectors} planned=${planned.collectors}")
        assertEquals(emit(denseConstants(200, 1)).collectors, planned.collectors)
    }

    @Test
    fun `関数が既定の組の大きさを超えるモジュールでも、見積もりで Endive は組を縮めない`() {
        assertPlanHolds(denseConstants(2_000, 40))
        assertPlanHolds(WasmBinary().run { repeat(13_000) { func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, 1)) }; build() })
    }

    @Test
    fun `組をまたぐ呼び出しと、いろいろな即値も、見積もりが実物を下回らない`() {
        val bytes = WasmBinary().run {
            memory(1, null)
            val type = typeIndex(emptyList(), listOf(WasmBinary.I32))
            table(16)
            repeat(13_000) { i ->
                val body = java.io.ByteArrayOutputStream()
                body.write(WasmBinary.code(0x41, 0))
                if (i >= 12_288) {
                    // 前の組の関数を 20 個呼ぶ
                    repeat(20) { k -> body.write(WasmBinary.code(0x10, WasmBinary.uleb((i * 20L + k) % 12_288), 0x6A)) }
                } else if (i % 100 == 0) {
                    // 範囲外の i32・f32・f64、メモリのオフセット、call_indirect
                    repeat(30) { k ->
                        body.write(WasmBinary.code(0x41, WasmBinary.sleb(100_000L + i + k), 0x6A))
                        body.write(WasmBinary.code(0x43, java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putFloat(i + k + 0.5f).array(), 0x1A))
                        body.write(WasmBinary.code(0x44, java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putDouble(i + k + 0.25).array(), 0x1A))
                        body.write(WasmBinary.code(0x41, 0, 0x28, 2, WasmBinary.uleb(40_000L + k), 0x6A))
                    }
                    body.write(WasmBinary.code(0x41, 0, 0x11, WasmBinary.uleb(type.toLong()), 0, 0x6A))
                }
                func(emptyList(), listOf(WasmBinary.I32), body.toByteArray())
            }
            build()
        }
        assertPlanHolds(bytes)
    }

    @Test
    fun `lua_wasm と既存のテストの WASM は、既定の組の大きさのままで、生成するクラスを変えない`() {
        val lua = resource("lua.wasm")
        for (bytes in listOf(lua, Instrumentation.apply(lua, WasiP1.WAIT_IMPORTS), resource("fib.wasm"), resource("fuel.wasm"))) {
            val plan = assertPlanHolds(bytes).first
            assertEquals(ClassPoolWork.DEFAULT_GROUP_SIZE, plan.groupSize)
            assertEquals(1, plan.rebuilds)
        }
    }

    @Test
    fun `型の多い大きなモジュールは、本体のクラスが溢れて bridge に切り替わることを見積もる`() {
        // 関数 30,000 個を 60 の型に分ける（型ごとに 500 個。call_indirect の照合が本体のクラスに入る）
        val bytes = WasmBinary().run {
            repeat(30_000) { i ->
                val k = i % 60
                val params = List(k % 30) { WasmBinary.I32 }
                if (k < 30) func(params, listOf(WasmBinary.I32), WasmBinary.code(0x41, 0)) else func(params, listOf(WasmBinary.I64), WasmBinary.code(0x42, 0))
            }
            build()
        }
        val (plan, emitted) = assertPlanHolds(bytes)
        assertEquals(2, plan.rebuilds)
        assertTrue(emitted.bridged)
    }

    @Test
    fun `関数1つでも組が溢れるなら、溢れると見積もる`() {
        val bytes = denseConstants(1, 33_000)
        assertTrue(ClassPoolWork.plan(Parser.parse(bytes)).overflows)
    }
}
