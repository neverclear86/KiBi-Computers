package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.InterpreterReason
import pro.ikili.kibicomputers.core.runtime.WasmBinary
import pro.ikili.kibicomputers.core.runtime.validation.CompileWork
import pro.ikili.kibicomputers.core.runtime.validation.ModuleLimits
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import pro.ikili.kibicomputers.engine.endive.compiler.InterpreterFallback
import pro.ikili.kibicomputers.engine.endive.compiler.internal.ByteClassCollector
import pro.ikili.kibicomputers.engine.endive.compiler.internal.Compiler
import pro.ikili.kibicomputers.engine.endive.wasm.Parser

/**
 * Endive のクラスの定数プールの見積もり（#1136。[ClassPoolWork]）。
 *
 * 実物の Endive 1.3.1 で、組の作り直し（`loadChunkedClass` の半減）と bridge への切り替えを数えて比べる。数えるために、テストでだけ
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

        /** 本体のクラスの定数プール（補助のクラスを除く。なければ 0） */
        val main: Int
            get() = pools.filterKeys {
                "FuncGroup_" !in it && "CallIndirectBridge_" !in it && "MachineCall" !in it && "Shaded" !in it && "Dispatch" !in it &&
                    "CallIndirect" !in it
            }.values.maxOrNull() ?: 0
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

    /**
     * 見積もりで組が溢れない最大の大きさ（[ClassPoolWork.Plan.fitSize]）を Endive に渡したとき、Endive が組を縮めず、
     * 組ごと・本体のクラスの見積もりが実物の定数プールを下回らず、bridge に切り替わるかどうかも見積もりと合う
     * （組の数が多すぎて持ち上げた大きさ（[ClassPoolWork.Plan.groupSize]）は、ここでは使わない）
     */
    private fun assertPlanHolds(bytes: ByteArray): Pair<ClassPoolWork.Plan, Emitted> {
        val module = Parser.parse(bytes)
        val plan = ClassPoolWork.plan(module)
        assertEquals(emptySet<Int>(), plan.tooLarge)
        val analysis = ClassPoolWork.analyze(module)
        val g = plan.fitSize
        val emitted = emit(bytes, g)
        assertEquals(null, emitted.failure)
        // 組を縮めていれば、組のクラスの数が増える
        assertEquals((analysis.functions + g - 1) / g, emitted.groups.size, "Endive が組を縮めた: ${emitted.groups.size} 組")
        assertTrue(emitted.groups.values.all { it <= ClassPoolWork.POOL_LIMIT })
        // 見積もりは実物の枠の数（constant_pool_count は枠の数 + 1）を下回らない
        for ((name, count) in emitted.groups) {
            val k = GROUP.find(name)!!.groupValues[1].toInt()
            val estimate = analysis.groupTotal(k * g, minOf((k + 1) * g, analysis.functions))
            assertTrue(count - 1 <= estimate, "組 $k の見積もり $estimate が実物 ${count - 1} を下回る")
        }
        val main = emitted.main
        assertTrue(main - 1 <= analysis.mainTotal(g), "本体のクラスの見積もり ${analysis.mainTotal(g)} が実物 ${main - 1} を下回る")
        if (analysis.mainTotal(g) <= ClassPoolWork.POOL_LIMIT) assertFalse(emitted.bridged, "本体のクラスが溢れないと見積もったのに bridge に切り替えた")
        return plan to emitted
    }

    private val GROUP = Regex("FuncGroup_(\\d+)")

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
        // 関数 30,000 個を 240 の型に分ける（型ごとに 125 個。call_indirect の照合が本体のクラスに入る）
        val (plan, emitted) = assertPlanHolds(functionTypesModule(240, rec = false, perType = 125))
        assertEquals(2, plan.rebuilds)
        assertTrue(emitted.bridged)
    }

    @Test
    fun `一致が128を超える型は、関数の参照を本体のクラスに置かず、applyクラスの参照を置く`() {
        // 関数の数は上と同じ。型ごとに 500 個なので apply クラスに分かれ、本体のクラスは溢れない
        val (few, fewEmitted) = assertPlanHolds(functionTypesModule(60, rec = false, perType = 500))
        assertEquals(1, few.rebuilds)
        assertFalse(fewEmitted.bridged)
        // 関数 70,000 個 × 型 140 個。apply クラスは型ごとに 137 個で、その参照だけで本体のクラスがほぼ埋まる
        val bytes = functionTypesModule(140, rec = false, perType = 500)
        val (full, fullEmitted) = assertPlanHolds(bytes)
        assertEquals(1, full.rebuilds)
        assertTrue(fullEmitted.main > 140 * 137 * ClassPoolWork.MAIN_APPLY_ENTRIES, "${fullEmitted.main}")
        assertFalse(fullEmitted.bridged)
    }

    @Test
    fun `一致の多い型のapplyクラスの参照でbridgeクラスまで溢れる形は、コンパイルに入らず全体をインタプリタで動かす`() {
        // 構造の同じ型 300 個（関数 130 個と一致）と、形の違う型の関数 38,870 個。apply クラスは型ごとに 77 個。
        // Endive 1.3.1 は、bridge クラスを半分にして作り直すと同じ名前の apply クラスを 2 回定義し、LinkageError になる
        // （上流の不具合。#1369。名前で上書きする collector では見えない）ので、入る前に手間の上限で止まることを確かめる
        val same = 300
        val types = java.io.ByteArrayOutputStream()
        types.write(WasmBinary.uleb(same + 1L))
        repeat(same) { types.write(byteArrayOf(0x60, 0, 0)) }
        types.write(byteArrayOf(0x60, 1, 0x7F, 0))
        val functions = 39_000
        val bytes = rawModule(types.toByteArray(), IntArray(functions) { if (it < 130) 0 else same }, List(functions) { byteArrayOf(0x00, 0x0B) })
        val (plan, emitted) = assertPlanHolds(bytes)
        assertEquals(2, plan.rebuilds)
        assertTrue(emitted.pools.keys.count { "CallIndirectBridge_" in it } > 1, "bridge クラスが半分になっていない")
        assertTrue(CompileWork.dispatch(Parser.parse(bytes)).work > ModuleLimits.DEFAULT.maxCompileWork)
        val use = Program.load(EndiveRuntime(), bytes, ModuleLimits.DEFAULT).interpreterUse
        assertEquals(setOf(InterpreterReason.WHOLE_MODULE), use?.reasons)
        assertEquals(1, use?.wholeModules)
    }

    @Test
    fun `関数1つでも組が溢れるなら、その関数をインタプリタに回すものとして、ほかの関数で組の大きさを決める`() {
        val bytes = WasmBinary().run {
            func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, 1))
            func(emptyList(), listOf(WasmBinary.I64), manyConstants(33_000))
            func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, 1))
            build()
        }
        val plan = ClassPoolWork.plan(Parser.parse(bytes))
        assertEquals(setOf(1), plan.tooLarge)
        assertEquals(ClassPoolWork.DEFAULT_GROUP_SIZE, plan.groupSize)
        assertEquals(1, plan.rebuilds)
        // 初めからインタプリタに回す関数は、定数を数えない
        assertEquals(emptySet<Int>(), ClassPoolWork.plan(Parser.parse(bytes), setOf(1)).tooLarge)
    }

    @Test
    fun `呼び先の多い関数をインタプリタに回すのは、Endive でもメソッドの上限を超える関数だけ`() {
        // 関数 0 が、引数も戻り値もない関数 1..10,580 を 1 回ずつ呼ぶ。呼び先が全部組の外なら関数 1 つの組が溢れうる最小の数
        // （2,048 + 6 + 4 + 10,580 × 6 > 65,535）で、全部が同じ組に入る既定の大きさなら、実際には定数プールに収まる
        val callees = 10_580
        val bytes = WasmBinary().run {
            val body = java.io.ByteArrayOutputStream()
            for (k in 1..callees) body.write(WasmBinary.code(0x10, WasmBinary.uleb(k.toLong())))
            func(emptyList(), emptyList(), body.toByteArray())
            repeat(callees) { func(emptyList(), emptyList(), ByteArray(0)) }
            build()
        }
        assertEquals(setOf(0), ClassPoolWork.plan(Parser.parse(bytes)).tooLarge)
        // それでも、Endive は呼び出し 1 つに 7 バイトを超える命令を出すので、関数 0 はメソッドの上限を超え、#1136 の前も
        // インタプリタに回っていた（Endive を上げて呼び出しが短くなり、ここが落ちたら、ClassPoolWork の tooLarge の判定を見直す）
        val failure = emit(bytes).failure
        assertEquals(0, failure?.let { EndiveRuntime.tooLargeFunction(it, 0..callees) }, "関数 0 がメソッドの上限で断られない: $failure")
    }

    private fun manyConstants(count: Int): ByteArray = java.io.ByteArrayOutputStream().apply {
        write(WasmBinary.code(0x42, 0))
        repeat(count) { write(WasmBinary.code(0x42, WasmBinary.sleb(1_000_000_000_000L + it), 0x7C)) }
    }.toByteArray()

    @Test
    fun `SIMD を使う関数の定数は、初めからインタプリタに回すので数えない`() {
        // v128.const（0xFD 0x0C + 16 バイト）を使う関数に、異なる i64 の定数を 20,000 個（40,000 枠）。同じ組に 2 つ並べると 65,535 を超える
        val simdBody = java.io.ByteArrayOutputStream().apply {
            write(WasmBinary.code(0xFD, 0x0C, ByteArray(16), 0x1A))
            write(manyConstants(20_000))
        }.toByteArray()
        val bytes = WasmBinary().run {
            func(emptyList(), listOf(WasmBinary.I64), simdBody)
            func(emptyList(), listOf(WasmBinary.I64), simdBody)
            build()
        }
        val module = Parser.parse(bytes)
        val simd = EndiveRuntime.simdFunctions(module)!!
        assertEquals(setOf(0, 1), simd)
        assertTrue(ClassPoolWork.plan(module).groupSize < ClassPoolWork.DEFAULT_GROUP_SIZE)
        val plan = ClassPoolWork.plan(module, simd)
        assertEquals(ClassPoolWork.DEFAULT_GROUP_SIZE, plan.groupSize)
        assertEquals(emptySet<Int>(), plan.tooLarge)
    }

    @Test
    fun `型を 1 つの rec グループに入れたモジュールは、rec グループの数でなく型の数で数える`() {
        // 引数の並びが違う関数の型 13,500 個を 1 つの rec グループに入れ、関数 13,500 個がそれぞれの型を使う。typeCount() は 1
        val bytes = functionTypesModule(13_500, rec = true)
        val module = Parser.parse(bytes)
        assertEquals(1, module.typeSection().typeCount())
        assertEquals(13_500, module.typeSection().subTypeCount())
        assertEquals(13_500, ClassPoolWork.analyze(module).types)
        val (plan, emitted) = assertPlanHolds(bytes)
        // 型が多く、関数も多いので、本体のクラスが溢れて bridge に切り替わる
        assertEquals(2, plan.rebuilds)
        assertTrue(emitted.bridged)
        // 同じ型を rec グループに入れずに並べても同じ
        assertEquals(plan.fitSize, ClassPoolWork.plan(Parser.parse(functionTypesModule(13_500, rec = false))).fitSize)
    }

    @Test
    fun `型の番号が 32,767 を超えるモジュールの ref_test は、1 つにつき定数を 1 枠足す`() {
        // 空の struct の型 58,000 個。関数 25 個が、それぞれ別々の型（32,768 以上）の ref null のローカルを 1,000 個ずつ持ち、ref.test する
        val wide = refTestModule(25, 1_000, wide = true)
        val (plan, emitted) = assertPlanHolds(wide)
        assertEquals(1, plan.rebuilds)
        val small = refTestModule(25, 1_000, wide = false)
        // 型の番号が short に収まれば、スタックの型の番号は定数にならない（見積もりも足さない）
        val smallEmitted = emit(small, ClassPoolWork.plan(Parser.parse(small)).fitSize)
        assertTrue(emitted.groups.values.max() - smallEmitted.groups.values.max() > 20_000, "wide=${emitted.groups} small=${smallEmitted.groups}")
        val analysis = ClassPoolWork.analyze(Parser.parse(wide))
        val smallAnalysis = ClassPoolWork.analyze(Parser.parse(small))
        assertTrue(analysis.groupTotal(0, 25) - smallAnalysis.groupTotal(0, 25) >= 25_000)
    }

    @Test
    fun `組の外の別々の型の関数を呼ぶと、呼び先の記述子も数える`() {
        // 定数の濃い関数が同じ組に入れず（組が小さくなる）、別々の組にある別々の型の関数を 2,600 個呼ぶ関数がある
        val bytes = crossGroupCalls(callees = 2_600, consts = 25_200)
        val (plan, _) = assertPlanHolds(bytes)
        assertTrue(plan.fitSize < 12, "fit=${plan.fitSize}")
    }

    @Test
    fun `return_call と多値の戻り値も、見積もりが実物を下回らない`() {
        val bytes = WasmBinary().run {
            repeat(13_000) { i ->
                val body = java.io.ByteArrayOutputStream()
                // 組をまたいで別の関数を呼び（多値の戻り値）、最後に return_call
                repeat(10) { k -> body.write(WasmBinary.code(0x10, WasmBinary.uleb((i * 31L + k * 1_237 + 5) % 13_000), 0x1A, 0x1A)) }
                body.write(WasmBinary.code(0x12, WasmBinary.uleb((i * 17L + 3) % 13_000)))
                func(emptyList(), listOf(WasmBinary.I32, WasmBinary.I64), body.toByteArray())
            }
            build()
        }
        assertPlanHolds(bytes)
    }

    @Test
    fun `定数の濃い関数で組が 1 になっても、関数ごとに組のクラスを作るところまでは小さくせず、本体のクラスの溢れを見積もる`() {
        // 異なる i64 の定数を 16,000 個ずつ持つ関数 2 つ（同じ組に入れない）と、小さい関数 13,300 個
        val bytes = denseThenSmall(small = 13_300, perType = 100, heavyConsts = 16_000)
        val module = Parser.parse(bytes)
        val plan = ClassPoolWork.plan(module)
        assertEquals(1, plan.fitSize)
        // 本体のクラスは、関数 1 つにつき 3 枠と、組のクラス 1 つにつき 2 枠で、組が小さいほど増える
        val analysis = ClassPoolWork.analyze(module)
        assertTrue(analysis.mainTotal(1) > ClassPoolWork.POOL_LIMIT)
        assertTrue(analysis.mainTotal(ClassPoolWork.DEFAULT_GROUP_SIZE) < ClassPoolWork.POOL_LIMIT)
        val emitted = emit(bytes, plan.fitSize)
        assertEquals(null, emitted.failure)
        assertTrue(emitted.bridged)
        assertTrue(emitted.main - 1 <= analysis.mainTotal(1))
        // 組が 1 つの関数だけなら、Endive が bridge に切り替えるぶんも数える（組が小さいほど、全体を作る回数が増える）
        assertTrue(plan.rebuilds >= 2)
        assertTrue(plan.groupSize >= plan.fitSize)
    }

    @Test
    fun `関数が非常に多く、組が溢れない大きさが極端に小さいモジュールは、組のクラスの数を抑えた大きさを渡す`() {
        // 定数の濃い関数 2 つと、空に近い関数 99,000 個。見積もりでは組が 1 になるが、関数 1 つにつきクラス 1 つにはしない
        val bytes = denseThenSmall(small = 99_000, perType = 99_000, heavyConsts = 15_900)
        val module = Parser.parse(bytes)
        val plan = ClassPoolWork.plan(module)
        val functions = 99_002
        assertEquals(1, plan.fitSize)
        assertTrue((functions + plan.groupSize - 1) / plan.groupSize <= ClassPoolWork.MAX_GROUP_CLASSES, "groupSize=${plan.groupSize}")
        assertTrue(plan.groupSize < ClassPoolWork.DEFAULT_GROUP_SIZE)
        // Endive が自分で縮めうる回数と、本体のクラスの bridge を、1 回のコンパイルの手間に数える
        var shrinks = 0
        var h = plan.groupSize
        while (h > plan.fitSize) { h = h shr 1; shrinks++ }
        assertEquals((1 + shrinks) * 2, plan.rebuilds)
    }

    /** 定数の濃い関数 2 つ（異なる i64 を [heavyConsts] 個ずつ）に続けて、小さい関数を [small] 個（型は [perType] 個ずつで 1 つ）並べる */
    private fun denseThenSmall(small: Int, perType: Int, heavyConsts: Int): ByteArray {
        val typeCount = (small + perType - 1) / perType
        val types = java.io.ByteArrayOutputStream()
        types.write(WasmBinary.uleb(typeCount + 1L))
        types.write(byteArrayOf(0x60, 0, 1, 0x7E))
        repeat(typeCount) { t ->
            types.write(byteArrayOf(0x60))
            types.write(WasmBinary.uleb(1L + t))
            repeat(1 + t) { types.write(0x7F) }
            types.write(byteArrayOf(1, 0x7E))
        }
        val funcs = IntArray(2 + small) { if (it < 2) 0 else 1 + (it - 2) / perType }
        val bodies = ArrayList<ByteArray>()
        repeat(2) { f ->
            val body = java.io.ByteArrayOutputStream()
            body.write(0)
            body.write(WasmBinary.code(0x42, 0))
            repeat(heavyConsts) { body.write(WasmBinary.code(0x42, WasmBinary.sleb(1_000_000_000_000L + f * 1_000_000L + it), 0x7C)) }
            body.write(0x0B)
            bodies += body.toByteArray()
        }
        val tiny = byteArrayOf(0, 0x42, 0, 0x0B)
        repeat(small) { bodies += tiny }
        return rawModule(types.toByteArray(), funcs, bodies, table = true)
    }

    /** 引数の並びが違う関数の型 [count] 個（rec なら 1 つの rec グループに入れる）と、それぞれの型を使う関数 [perType] 個ずつ */
    private fun functionTypesModule(count: Int, rec: Boolean, perType: Int = 1): ByteArray {
        val types = java.io.ByteArrayOutputStream()
        if (rec) {
            types.write(WasmBinary.uleb(1))
            types.write(0x4E)
        }
        types.write(WasmBinary.uleb(count.toLong()))
        repeat(count) { j ->
            types.write(0x60)
            types.write(WasmBinary.uleb(14))
            repeat(14) { b -> types.write(if ((j shr b) and 1 == 0) 0x7F else 0x7E) }
            types.write(WasmBinary.uleb(0))
        }
        return rawModule(types.toByteArray(), IntArray(count * perType) { it / perType }, List(count * perType) { byteArrayOf(0x00, 0x0B) }, table = true)
    }

    /** 空の struct の型を並べ、それぞれ別々の型の ref null のローカルを [perFunction] 個ずつ持つ関数 [functions] 個が、全部を ref.test する */
    private fun refTestModule(functions: Int, perFunction: Int, wide: Boolean): ByteArray {
        val firstType = if (wide) 32_768 else 0
        val structs = firstType + functions * perFunction + 10
        val types = java.io.ByteArrayOutputStream()
        types.write(WasmBinary.uleb(structs + 1L))
        repeat(structs) { types.write(byteArrayOf(0x5F, 0x00)) }
        types.write(byteArrayOf(0x60, 0, 0))
        var next = firstType
        val bodies = List(functions) {
            val out = java.io.ByteArrayOutputStream()
            out.write(WasmBinary.uleb(perFunction.toLong()))
            repeat(perFunction) { k -> out.write(WasmBinary.code(1, 0x63, WasmBinary.sleb((next + k).toLong()))) }
            repeat(perFunction) { k -> out.write(WasmBinary.code(0x20, WasmBinary.uleb(k.toLong()), 0xFB, 0x14, 0x6B, 0x1A)) }
            out.write(0x0B)
            next += perFunction
            out.toByteArray()
        }
        return rawModule(types.toByteArray(), IntArray(functions) { structs }, bodies)
    }

    /** 定数の濃い関数と、別々の型の関数を [callees] 個呼ぶ関数（[consts] は定数の数）がある、組をまたぐ呼び出しのモジュール */
    private fun crossGroupCalls(callees: Int, consts: Int): ByteArray {
        val n = 9 + 3 * callees
        val types = java.io.ByteArrayOutputStream()
        types.write(WasmBinary.uleb(callees + 1L))
        types.write(byteArrayOf(0x60, 0, 0))
        repeat(callees) { j ->
            types.write(0x60)
            types.write(WasmBinary.uleb(12))
            repeat(12) { b -> types.write(if ((j shr b) and 1 == 0) 0x7F else 0x7E) }
            types.write(WasmBinary.uleb(0))
        }
        val funcs = IntArray(n)
        var next = 1_000_000_000_000L
        val bodies = List(n) { i ->
            val out = java.io.ByteArrayOutputStream()
            out.write(0)
            when {
                i == 2 || i == 3 -> repeat(16_000) { out.write(WasmBinary.code(0x42, WasmBinary.sleb(next++), 0x1A)) }
                i == 6 -> for (j in 0 until callees) {
                    for (b in 0 until 12) out.write(WasmBinary.code(if ((j shr b) and 1 == 0) 0x41 else 0x42, 0))
                    out.write(WasmBinary.code(0x10, WasmBinary.uleb((9 + 3 * j).toLong())))
                }
                i == 7 || i == 8 -> repeat(consts / 2) { out.write(WasmBinary.code(0x42, WasmBinary.sleb(next++), 0x1A)) }
                i >= 9 && (i - 9) % 3 == 0 -> funcs[i] = 1 + (i - 9) / 3
            }
            out.write(0x0B)
            out.toByteArray()
        }
        return rawModule(types.toByteArray(), funcs, bodies)
    }

    /**
     * 型のセクションの中身（[types]。個数を含む）と、関数ごとの型の番号・本体（ローカル変数の宣言から end まで）からモジュールを作る
     * （[WasmBinary] は関数の数に 2 乗の手間がかかるので、10 万個の関数にはこちらを使う）
     */
    private fun rawModule(types: ByteArray, funcs: IntArray, bodies: List<ByteArray>, table: Boolean = false): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00))
        fun section(id: Int, content: ByteArray) {
            out.write(id)
            out.write(WasmBinary.uleb(content.size.toLong()))
            out.write(content)
        }
        section(1, types)
        section(
            3,
            java.io.ByteArrayOutputStream().apply {
                write(WasmBinary.uleb(funcs.size.toLong()))
                for (t in funcs) write(WasmBinary.uleb(t.toLong()))
            }.toByteArray(),
        )
        if (table) section(4, byteArrayOf(1, 0x70, 0x00, 1))
        section(
            10,
            java.io.ByteArrayOutputStream().apply {
                write(WasmBinary.uleb(bodies.size.toLong()))
                for (b in bodies) {
                    write(WasmBinary.uleb(b.size.toLong()))
                    write(b)
                }
            }.toByteArray(),
        )
        return out.toByteArray()
    }
}
