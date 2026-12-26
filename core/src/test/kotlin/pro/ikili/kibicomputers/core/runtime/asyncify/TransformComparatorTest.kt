package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.WasmAsync
import pro.ikili.kibicomputers.core.runtime.WasmFunctionType
import pro.ikili.kibicomputers.core.runtime.WasmTrapKind
import pro.ikili.kibicomputers.core.runtime.WasmValueType
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.endive.interpretedFunctions
import pro.ikili.kibicomputers.core.runtime.endive.isCompiled
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.engine.endive.wasm.Parser
import pro.ikili.kibicomputers.engine.endive.wasm.types.AnnotatedInstruction
import pro.ikili.kibicomputers.engine.endive.wasm.types.OpCode

/** 変換の比較器（[TransformComparator]。#1262）そのもののテスト: わざと壊した変換を見つけること、多値の分岐、起点を足す口 */
class TransformComparatorTest {
    /** `%` を `$` に直して WAT を読む */
    private fun wat(text: String): ByteArray = WitTool.wat(text.trimIndent().replace('%', '$'))

    private fun i32(v: Int) = ScriptValue.Num("i32", v.toLong() and 0xFFFFFFFFL)

    /** [wasm] を作り、[name] を [args] で呼ぶ並び */
    private fun script(wasm: ByteArray, name: String, args: List<Int>, expected: Expected) =
        WasmScript("t", listOf(ScriptCommand.Module("module", wasm), ScriptCommand.Action("call", name, args.map(::i32), expected)))

    private val forms = RunForm.ALL + RunForm.SUSPENDING

    /** 待つ import。引数の 3 倍 + 1 を返す */
    private val ask = HostImport("w", "ask", WasmFunctionType.of(listOf(WasmValueType.I32), listOf(WasmValueType.I32))) { a -> longArrayOf((a[0].toInt() * 3 + 1).toLong()) }

    /**
     * 値を返す `sum`、メモリとグローバルにだけ書く `fill`、import の列にだけ出る `tell`。どれも、2 つの i32 のローカルが待ち点をまたいで生きている。
     * `%one`・`%two` は、呼び先を取り違えると結果が変わる、同じ型の関数
     */
    private val module by lazy {
        wat(
            """
            (module
              (import "w" "ask" (func %ask (param i32) (result i32)))
              (memory 1)
              (global %g (mut i32) (i32.const 0))
              (func %one (result i32) (i32.const 1))
              (func %two (result i32) (i32.const 2))
              (func (export "sum") (param %n i32) (result i32)
                (local %acc i32)
                (loop %l
                  (local.set %acc (i32.add (local.get %acc) (i32.add (call %ask (local.get %n)) (call %one))))
                  (local.set %n (i32.sub (local.get %n) (i32.const 1)))
                  (br_if %l (local.get %n)))
                (local.get %acc))
              (func (export "fill") (param %n i32)
                (local %acc i32)
                (loop %l
                  (local.set %acc (i32.add (local.get %acc) (i32.const 7)))
                  (i32.store8 (local.get %n) (local.get %acc))
                  (global.set %g (i32.add (global.get %g) (local.get %acc)))
                  (local.set %n (i32.sub (local.get %n) (i32.const 1)))
                  (br_if %l (local.get %n))))
              (func (export "tell") (param %n i32)
                (local %acc i32)
                (loop %l
                  (local.set %acc (i32.add (local.get %acc) (i32.const 7)))
                  (drop (call %ask (local.get %acc)))
                  (local.set %n (i32.sub (local.get %n) (i32.const 1)))
                  (br_if %l (local.get %n)))))
            """,
        )
    }

    private val sum get() = script(module, "sum", listOf(6), Expected.Returns(listOf(i32((1..6).sumOf { it * 3 + 2 }))))
    private val fill get() = script(module, "fill", listOf(6), Expected.Completes)
    private val tell get() = script(module, "tell", listOf(6), Expected.Completes)

    private fun compare(script: WasmScript, breakage: Breakage = Breakage()) = TransformComparator(script, forms, hosts = listOf(ask), breakage = breakage).compare()

    /** 壊していなければ通り、[breakage] で壊すと、[key] で始まる名前だけが失敗すること（読み込みは通り、動かした結果の比べで見つかる） */
    private fun assertFinds(script: WasmScript, breakage: Breakage, key: String, reason: String) {
        val sound = compare(script)
        assertEquals(emptyMap<String, String>(), sound.failures)
        assertTrue(sound.stats.fuelUnwinds > 20 && sound.stats.stage1 == sound.stats.modules, "${sound.stats}")
        val broken = compare(script, breakage).failures
        assertTrue(broken.isNotEmpty(), "壊した変換を見つけていない")
        assertTrue(broken.keys.all { it.startsWith(key) } && broken.values.all { reason in it }, "$broken")
    }

    private fun instructions(wasm: ByteArray): List<AnnotatedInstruction> =
        Parser.parse(wasm).codeSection().functionBodies().flatMap { it.instructions() }

    /** [ins] の、1 バイトに収まる最初のオペランドを [value] に書き換える */
    private fun patch(wasm: ByteArray, ins: AnnotatedInstruction, value: Int): ByteArray {
        val at = ins.address() + 1
        check(ins.operand(0) < 0x80 && value < 0x80 && wasm[at].toLong() == ins.operand(0)) { "オペランドが 1 バイトでない: $ins" }
        return wasm.copyOf().also { it[at] = value.toByte() }
    }

    @Test
    fun `燃料の挿入が関数の番号を付け違えたら、戻り値の比べで見つける`() {
        // 挿入の後の番号は、ask が 0、kibi.fuel が 1、%one が 2、%two が 3
        val breakage = Breakage(metered = { wasm -> patch(wasm, instructions(wasm).first { it.opcode() == OpCode.CALL && it.operand(0) == 2L }, 3) })
        assertFinds(sum, breakage, "call ", "仕様と違う")
    }

    /** 巻き戻しの出口で、i32 のローカル 0 の代わりにローカル 1 を積むように、変換の出力を変える */
    private val savesWrongLocal = Breakage(
        transformed = { wasm ->
            val imports = Parser.parse(wasm).importSection()
            val push = (0 until imports.importCount()).first { imports.getImport(it).name() == WasmAsync.PUSH }.toLong()
            // local.get 0; i64.extend_i32_*; call async_push
            instructions(wasm).windowed(3).filter { (get, extend, call) ->
                get.opcode() == OpCode.LOCAL_GET && get.operand(0) == 0L && extend.opcode() in setOf(OpCode.I64_EXTEND_I32_U, OpCode.I64_EXTEND_I32_S) &&
                    call.opcode() == OpCode.CALL && call.operand(0) == push
            }.also { check(it.isNotEmpty()) { "退避のコードが見つからない" } }.fold(wasm) { w, (get) -> patch(w, get, 1) }
        },
    )

    @Test
    fun `変換が退避するローカルを取り違えたら、戻り値の比べで見つける`() = assertFinds(sum, savesWrongLocal, "call ", "仕様と違う")

    /** 巻き戻すたびに、いちばん内側の関数が 2 番目に積んだローカルの値（[module] の `%acc`）を 1 つずらす（最後の値は呼び出しの番号なので触らない） */
    private val changesSavedAcc = Breakage(saved = { if (it.values.size > 2) it.values[1] = it.values[1] + 1 })

    @Test
    fun `戻した値が違えば、メモリとグローバルの比べと、importの列の比べでも見つける`() {
        // fill・tell は何も返さないので、戻り値では見つからない
        assertFinds(fill, changesSavedAcc, "t:end ", "のメモリ")
        assertFinds(tell, changesSavedAcc, "call ", "基準と違う")
    }

    @Test
    fun `退避した値が残っていれば見つける`() {
        val leaves = Breakage(saved = { it.values.add(0, 0L) })
        val broken = compare(fill, leaves).failures
        assertTrue(broken.keys.any { it == "call [コンパイル・燃料 1]" } && broken.values.any { "残っている" in it }, "$broken")
    }

    @Test
    fun `仕様のテストの並びでも、壊した変換を見つける`() {
        val script = WasmScript.spec("local_tee")
        val breakage = Breakage(saved = { if (it.values.size > 1) it.values[0] = it.values[0] xor 1 })
        val broken = TransformComparator(script, RunForm.DENSE, breakage = breakage).compare().failures
        assertTrue(broken.size > 5 && broken.values.all { "読み込めない" !in it }, "$broken")
    }

    /** 引数を持つブロックからの分岐を、素のインタプリタ・素のコンパイル・本番の形（計測と変換の後）で動かす（#1271） */
    @Test
    fun `引数を持つブロックからの分岐は、どの動かし方でも仕様の値を返す`() {
        val failures = LinkedHashMap<String, String>()
        var stats = CompareStats()
        for (c in MultiValueBranch.ALL) {
            val script = WasmScript(
                c.name,
                listOf(
                    ScriptCommand.Module("${c.name}・読み込み", c.wasm),
                    ScriptCommand.Action(c.name, "f", c.args.map(::i32), Expected.Returns(listOf(i32(c.expected)))),
                ),
            )
            val r = TransformComparator(script, listOf(RunForm.PLAIN_COMPILED) + RunForm.ALL).compare()
            failures += r.failures
            stats += r.stats
            // 変換しない形は、比較器がコンパイルできたかを数えない
            val plain = EndiveRuntime().load(c.wasm)
            assertTrue(isCompiled(plain) && interpretedFunctions(plain).isEmpty(), "${c.name}: インタプリタに落ちた")
        }
        println("多値の分岐: $stats")
        assertEquals(stats.modules, stats.stage1)
        assertEquals(stats.compileTried, stats.compiled, "コンパイルできずにインタプリタで動いた: $stats")
        assertTrue(stats.compiled > 0 && stats.fuelUnwinds > 0, "$stats")
        assertEquals(emptyMap<String, String>(), failures)
    }

    /** メモリの持ち主と import した側が、同じ大きさのパッシブなデータをそれぞれ持つ形（#1346。公式の仕様のテストにはない） */
    @Test
    fun `メモリをimportしたインスタンスがいても、memory_initとdata_dropはどの動かし方でも自分のセグメントに効く`() {
        fun module(memory: String, data: String) = wat(
            """
            (module
              $memory
              (data %d "$data")
              (func (export "init") (param i32) (memory.init %d (local.get 0) (i32.const 0) (i32.const 1)))
              (func (export "drop") (data.drop %d))
              (func (export "load") (param i32) (result i32) (i32.load8_u (local.get 0))))
            """,
        )
        var line = 0
        fun call(instance: String, name: String, arg: Int?, expected: Expected) =
            ScriptCommand.Action("call ${++line} $instance.$name", name, listOfNotNull(arg).map(::i32), expected, instance)
        val nothing = Expected.Returns(emptyList())
        val imported = "(import \"a\" \"mem\" (memory 1))"
        val script = WasmScript(
            "imported-memory",
            listOf(
                ScriptCommand.Module("a", module("(memory (export \"mem\") 1)", "A"), "a"),
                ScriptCommand.Register("register a", "a", "a"),
                ScriptCommand.Module("b", module(imported, "B"), "b"),
                ScriptCommand.Module("c", module(imported, "C"), "c"),
                call("a", "init", 0, nothing),
                call("b", "init", 1, nothing),
                call("b", "drop", null, nothing),
                call("b", "init", 2, Expected.Traps(WasmTrapKind.MEMORY_OUT_OF_BOUNDS)),
                call("a", "init", 2, nothing),
                call("c", "init", 3, nothing),
            ) + "ABAC".mapIndexed { i, c -> call("c", "load", i, Expected.Returns(listOf(i32(c.code)))) },
        )
        val r = TransformComparator(script, listOf(RunForm.PLAIN_COMPILED) + RunForm.ALL).compare()
        assertEquals(emptyMap<String, String>(), r.failures)
        assertEquals(r.stats.compileTried, r.stats.compiled, "${r.stats}")
        assertTrue(r.stats.compiled > 0 && r.stats.fuelUnwinds > 0, "${r.stats}")
    }

    @Test
    fun `起点を足す口を使わなければ出力は今と同じで、使えば待つimportのないモジュールも変換する`() {
        val waits = setOf("w.ask")
        val metered = FuelInjector.inject(module)
        val production = Instrumentation.apply(module, waits)
        assertArrayEquals(production, Instrumentation.transformStage1(metered, waits).bytes)
        assertArrayEquals(production, Instrumentation.transformStage1(metered, waits, extraRoots = { false }).bytes)
        // 待つ import を指定しない: 起点がなければ 1 つも書き換えず、足した関数（と、それを呼ぶ関数）だけを書き換える
        val none = emptySet<String>()
        assertEquals(0, Instrumentation.transformStage1(metered, none).instrumented)
        assertArrayEquals(Instrumentation.transformStage1(metered, none).bytes, Instrumentation.transformStage1(metered, none, extraRoots = { false }).bytes)
        // 定義した関数の番号（import を除く）: %one 0、%two 1、sum 2、fill 3、tell 4。%one は sum だけが呼ぶ
        assertEquals(2, Instrumentation.transformStage1(metered, none, extraRoots = { it == 0 }).instrumented)
        assertEquals(1, Instrumentation.transformStage1(metered, none, extraRoots = { it == 3 }).instrumented)
        assertEquals(5, Instrumentation.transformStage1(metered, none, extraRoots = { true }).instrumented)
    }
}
