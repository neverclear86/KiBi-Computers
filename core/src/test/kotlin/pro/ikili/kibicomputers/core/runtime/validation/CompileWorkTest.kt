package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.component.ComponentImportPolicy
import pro.ikili.kibicomputers.core.runtime.component.ComponentLimits
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentHost
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentProgram
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import run.endive.wasm.Parser
import java.io.ByteArrayOutputStream

/**
 * Endive のコンパイルの手間の上限（#1079。[CompileWork]、[ModuleLimits.maxCompileWork]）。
 *
 * 型の大きさ × 型を作り直す命令（`drop`・`local.tee`・型つきの `select`・`ref.is_null`・`table.get`・`table.set`・値を運ぶ分岐など）と、
 * スタックの高さ × ブロック・分岐の数を、パースと検証の後、コンパイルに入る前に見積もって断る。燃料なし・燃料ありの読み込みと、
 * コンポーネントの core モジュールで確かめる。どれも、断ったことを文言（コンパイルに入る前の [CompileWork] のもの）で確かめ、時間では判定しない
 */
class CompileWorkTest {
    private val runtime = EndiveRuntime()

    private fun wat(source: String): ByteArray = WitTool.wat(source.replace('%', '$'))

    private fun estimate(wasm: ByteArray, limit: Long = Long.MAX_VALUE): Long = CompileWork.estimateFunctions(Parser.parse(wasm), emptySet(), limit)

    private fun assertCompileWork(e: WasmLoadException) {
        val message = e.message!!
        assertTrue(message.startsWith("WASM の構造が上限を超える、または壊れている: コンパイルの手間"), message)
    }

    /** LEB128 と節を書く、WASM のバイナリの小さな書き手 */
    private class Bin {
        val out = ByteArrayOutputStream()

        fun b(vararg bytes: Int) = apply { for (x in bytes) out.write(x) }

        fun u(value: Long) = apply {
            var v = value
            do {
                var x = (v and 0x7f).toInt()
                v = v ushr 7
                if (v != 0L) x = x or 0x80
                out.write(x)
            } while (v != 0L)
        }

        fun bytes(data: ByteArray) = apply { out.writeBytes(data) }

        fun section(id: Int, content: Bin) = apply {
            b(id)
            u(content.out.size().toLong())
            bytes(content.out.toByteArray())
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    /**
     * 型 0 が [fields] 個の i32 のフィールドの struct、型 1 が `(func (param (ref null 0)))`（[fields] が 0 なら型 0 は `(func)` だけ）の
     * モジュール。関数は型 1（[fields] が 0 なら型 0）で、本体は [body] を [repeat] 回並べたものを [functions] 個。[table] なら
     * `(table 1 (ref null 0))` を足す
     */
    private fun module(fields: Int, body: IntArray, repeat: Int, functions: Int = 1, table: Boolean = false): ByteArray {
        val types = Bin()
        if (fields > 0) {
            types.u(2).b(0x5F).u(fields.toLong())
            repeat(fields) { types.b(0x7F, 0x00) }
            types.b(0x60).u(1).b(0x63, 0x00).u(0)
        } else {
            types.u(1).b(0x60).u(0).u(0)
        }
        val funcType = if (fields > 0) 1L else 0L
        val funcs = Bin().u(functions.toLong())
        repeat(functions) { funcs.u(funcType) }
        val code = Bin().u(functions.toLong())
        val one = Bin().b(0x00)
        repeat(repeat) { one.b(*body) }
        one.b(0x0B)
        repeat(functions) { code.u(one.out.size().toLong()).bytes(one.toByteArray()) }
        val m = Bin().b(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00).section(1, types).section(3, funcs)
        if (table) m.section(4, Bin().u(1).b(0x63, 0x00, 0x00).u(1))
        return m.section(10, code).toByteArray()
    }

    /** i32 の値を [height] 個積み、[body] を [repeat] 回並べ、最後に積んだ値を捨てる関数 1 つのモジュール（GC の型はない） */
    private fun deepStack(height: Int, body: IntArray, repeat: Int): ByteArray {
        val prefix = IntArray(height * 2) { if (it % 2 == 0) 0x41 else 0x00 }
        val suffix = IntArray(height) { 0x1A }
        val code = ArrayList<Int>(prefix.size + body.size * repeat + suffix.size)
        code.addAll(prefix.toList())
        repeat(repeat) { code.addAll(body.toList()) }
        code.addAll(suffix.toList())
        return module(0, code.toIntArray(), 1)
    }

    /** 1 回の [CompileWork.RESOLVE_BASE] + フィールドの数 × [CompileWork.RESOLVE_FIELD] */
    private fun structCost(fields: Int): Long = CompileWork.RESOLVE_BASE + CompileWork.RESOLVE_FIELD * fields

    @Test
    fun `型を作り直す命令は、型の大きさで数える`() {
        val fields = 10
        val cost = structCost(fields)
        val drop = intArrayOf(0x20, 0x00, 0x1A)
        assertEquals(7 * cost, estimate(module(fields, drop, 7)))
        // local.tee と drop で 2 回
        assertEquals(7 * 2 * cost, estimate(module(fields, intArrayOf(0x20, 0x00, 0x22, 0x00, 0x1A), 7)))
        // 型つきの select（即値・オペランド）と drop で 3 回
        assertEquals(5 * 3 * cost, estimate(module(fields, intArrayOf(0x20, 0x00, 0x20, 0x00, 0x41, 0x00, 0x1C, 0x01, 0x63, 0x00, 0x1A), 5)))
        // ref.is_null（結果は i32 なので、drop は 0）
        assertEquals(5 * cost, estimate(module(fields, intArrayOf(0x20, 0x00, 0xD1, 0x1A), 5)))
        // table.get（テーブルの要素の型）と drop で 2 回、table.set で 1 回
        assertEquals(3 * 2 * cost, estimate(module(fields, intArrayOf(0x41, 0x00, 0x25, 0x00, 0x1A), 3, table = true)))
        assertEquals(3 * cost, estimate(module(fields, intArrayOf(0x41, 0x00, 0x20, 0x00, 0x26, 0x00), 3, table = true)))
        // 関数の型（引数 1 つ）への参照は、引数と戻り値の数で数える
        assertEquals(
            4 * (CompileWork.RESOLVE_BASE + CompileWork.RESOLVE_PARAM),
            estimate(wat("(module (type %t (func (param (ref null %t)))) (func (type %t) ${"(drop (local.get 0)) ".repeat(4)}))")),
        )
        // 抽象の型（funcref など）と数値は 0
        assertEquals(0, estimate(wat("(module (func (param funcref i32) ${"(drop (local.get 0)) (drop (local.get 1)) ".repeat(4)}))")))
    }

    @Test
    fun `値を運ぶ分岐は、行き先のブロックの型と運ぶ値を数える`() {
        val fields = 10
        val cost = structCost(fields)
        // block (result (ref null 0)) (local.get 0) (i32.const 0) (br_if 0) end drop:
        // ブロックの入口の型 1 回、分岐の行き先の型 1 回（捨てる値はない）、drop 1 回。分岐の命令はスタックの高さ（1）ぶんのフレームと、
        // ローカル変数（引数 1 つ）ぶんのフレーム
        val wasm = module(fields, intArrayOf(0x02, 0x63, 0x00, 0x20, 0x00, 0x41, 0x00, 0x0D, 0x00, 0x0B, 0x1A), 3)
        assertEquals(3 * (3 * cost + CompileWork.FRAME + CompileWork.LOCAL_ENTER + CompileWork.LOCAL_BRANCH), estimate(wasm))
    }

    @Test
    fun `スタックの高さは、ブロックに入るたびと値を捨てる分岐のたびに数える`() {
        val h = 100L
        val n = 30L
        // block end: 入るたびにスタックを写す
        assertEquals(n * CompileWork.COPY * h, estimate(deepStack(h.toInt(), intArrayOf(0x02, 0x40, 0x0B), n.toInt())))
        // if: 入口と、条件の分岐の行き先の分。else があれば、両方の側のためにもう 1 回写す
        assertEquals(n * (CompileWork.COPY + CompileWork.IF_EXTRA) * h, estimate(deepStack(h.toInt(), intArrayOf(0x41, 0x00, 0x04, 0x40, 0x0B), n.toInt())))
        assertEquals(n * (2 * CompileWork.COPY + CompileWork.IF_EXTRA) * h, estimate(deepStack(h.toInt(), intArrayOf(0x41, 0x00, 0x04, 0x40, 0x05, 0x0B), n.toInt())))
        // 関数への br_if: 分岐のフレームと、全部の値を捨てる DROP_KEEP
        assertEquals(n * (CompileWork.FRAME + CompileWork.UNWIND) * h, estimate(deepStack(h.toInt(), intArrayOf(0x41, 0x00, 0x0D, 0x00), n.toInt())))
        // 値を捨てない分岐（ブロックの中の高さ 0 で抜ける）は、フレームだけ
        assertEquals(
            n * (CompileWork.COPY * h + CompileWork.FRAME * h),
            estimate(deepStack(h.toInt(), intArrayOf(0x02, 0x40, 0x41, 0x00, 0x0D, 0x00, 0x0B), n.toInt())),
        )
    }

    @Test
    fun `届かない場所はEndiveと同じに飛ばし、ブロックの終わりで戻り値の高さに戻す`() {
        // unreachable の後の drop・block は数えない。ブロックの終わりで (result (ref null 0)) の値 1 つに戻り、それを drop する
        val fields = 10
        val cost = structCost(fields)
        val wasm = module(fields, intArrayOf(0x02, 0x63, 0x00, 0x00, 0x20, 0x00, 0x1A, 0x02, 0x40, 0x0B, 0x0B, 0x1A), 4)
        // ブロックの入口の型 1 回と、終わりの後の drop 1 回（戻り値を積み直すのは COPY 1 つ）。入口のローカル変数（引数 1 つ）ぶんのフレーム
        assertEquals(4 * (2 * cost + CompileWork.COPY + CompileWork.LOCAL_ENTER), estimate(wasm))
    }

    @Test
    fun `上限ちょうどなら通り、1つ超えれば断る`() {
        val wasm = module(10, intArrayOf(0x20, 0x00, 0x1A), 7)
        val work = estimate(wasm)
        assertDoesNotThrow { Program.load(runtime, wasm, ModuleLimits(maxCompileWork = work)) }
        assertCompileWork(assertThrows { Program.load(runtime, wasm, ModuleLimits(maxCompileWork = work - 1)) })
        // 上限を超えたところで数えるのをやめる
        assertTrue(estimate(wasm, work - 1) > work - 1)
    }

    @Test
    fun `Issueの形はどれも、既定の上限でコンパイルの前に断る`() {
        // 10,000 フィールドの struct への参照を、型を作り直す命令で 5,000 回使う（守りがなければ、手元のコンパイルで数秒かかる形）
        val shapes = mapOf(
            "drop" to intArrayOf(0x20, 0x00, 0x1A),
            "local.tee" to intArrayOf(0x20, 0x00, 0x22, 0x00, 0x1A),
            // 即値は anyref（検証の手間は 0）で、オペランドは (ref null %s)。Endive のコンパイルはスタックの型で作り直す
            "select" to intArrayOf(0x20, 0x00, 0x20, 0x00, 0x41, 0x00, 0x1C, 0x01, 0x6E, 0x1A),
            "ref.is_null" to intArrayOf(0x20, 0x00, 0xD1, 0x1A),
            // 空のブロックの中で (ref null %s) を積んだまま抜ける br_if（DROP_KEEP がその値を捨てる）。値の型のブロックは検証の手間で数える
            "br_if" to intArrayOf(0x02, 0x40, 0x20, 0x00, 0x41, 0x00, 0x0D, 0x00, 0x1A, 0x0B),
            // 即値が抽象の型（none）でも、Endive はスタックにある元の型（struct への参照）を作り直す（`Emitters.isSourceGcRef`）
            "ref.test" to intArrayOf(0x20, 0x00, 0xFB, 0x14, 0x71, 0x1A),
            "ref.cast" to intArrayOf(0x20, 0x00, 0xFB, 0x17, 0x71, 0x1A),
        )
        for ((name, body) in shapes) {
            val wasm = module(10_000, body, 5_000)
            // 構造の確認（GC の検証の手間）は通る形
            assertDoesNotThrow(name) { ModulePrescan.check(wasm, ModuleLimits.DEFAULT, null) }
            assertCompileWork(assertThrows({ name }) { Program.load(runtime, wasm, ModuleLimits.DEFAULT) })
            assertCompileWork(assertThrows({ name }) { Program.loadMetered(runtime, wasm, ModuleLimits.DEFAULT) })
        }
        for ((name, body) in mapOf("table.get" to intArrayOf(0x41, 0x00, 0x25, 0x00, 0x1A), "table.set" to intArrayOf(0x41, 0x00, 0x20, 0x00, 0x26, 0x00))) {
            val wasm = module(10_000, body, 5_000, table = true)
            assertCompileWork(assertThrows({ name }) { Program.load(runtime, wasm, ModuleLimits.DEFAULT) })
            assertCompileWork(assertThrows({ name }) { Program.loadMetered(runtime, wasm, ModuleLimits.DEFAULT) })
        }
        // GC の型がなくても、スタックの高さ × ブロック・分岐の数で断る（守りがなければ、手元のコンパイルで約 5 秒かかる形）
        for ((name, body) in mapOf("block" to intArrayOf(0x02, 0x40, 0x0B), "br_if" to intArrayOf(0x41, 0x00, 0x0D, 0x00))) {
            val wasm = deepStack(10_000, body, 10_000)
            assertCompileWork(assertThrows({ name }) { Program.load(runtime, wasm, ModuleLimits.DEFAULT) })
        }
        // スタックの高さ 0 でも、ローカル変数が多ければ、ブロック・分岐・if のたびに ASM のフレームがローカルの数ぶん回る
        // （守りがなければ、ローカル 50,000 個で 5,000 回並べるだけで、手元のコンパイルが 1〜3 秒かかる形）
        val locals = "i32 ".repeat(40_000)
        for ((name, body) in mapOf("br_if" to "(br_if 0 (i32.const 0)) ", "if" to "(if (i32.const 0) (then)) ", "block" to "(block) ")) {
            val wasm = wat("(module (func (local $locals) ${body.repeat(8_000)}))")
            assertCompileWork(assertThrows({ name }) { Program.load(runtime, wasm, ModuleLimits.DEFAULT) })
            assertCompileWork(assertThrows({ name }) { Program.loadMetered(runtime, wasm, ModuleLimits.DEFAULT) })
        }
    }

    @Test
    fun `ref_testとref_castは、即値が抽象の型でもスタックにある元の型を数える`() {
        val cost = structCost(10)
        fun body(vararg op: Int) = module(10, intArrayOf(0x20, 0x00, *op, 0x1A), 5)
        // 即値が none（0）: 元の型の分だけ
        assertEquals(5 * cost, estimate(body(0xFB, 0x14, 0x71))) // ref.test (ref none)
        assertEquals(5 * cost, estimate(body(0xFB, 0x15, 0x71))) // ref.test (ref null none)
        assertEquals(5 * cost, estimate(body(0xFB, 0x16, 0x71))) // ref.cast (ref none)
        assertEquals(5 * cost, estimate(body(0xFB, 0x17, 0x71))) // ref.cast (ref null none)
        // 即値が型 0: 元の型と即値の型。ref.cast の結果は型 0 への参照なので、drop でもう 1 回
        assertEquals(5 * 2 * cost, estimate(body(0xFB, 0x14, 0x00))) // ref.test (ref 0)
        assertEquals(5 * 2 * cost, estimate(body(0xFB, 0x15, 0x00))) // ref.test (ref null 0)
        assertEquals(5 * 3 * cost, estimate(body(0xFB, 0x16, 0x00))) // ref.cast (ref 0)
        assertEquals(5 * 3 * cost, estimate(body(0xFB, 0x17, 0x00))) // ref.cast (ref null 0)
    }

    @Test
    fun `ローカル変数の数は、ブロック・分岐・ifのたびに数える`() {
        val locals = 1_000L
        fun fn(body: String) = wat("(module (func (local ${"i32 ".repeat(locals.toInt())}) ${body.repeat(5)}))")
        assertEquals(5 * CompileWork.LOCAL_ENTER * locals, estimate(fn("(block) ")))
        assertEquals(5 * CompileWork.LOCAL_ENTER * locals, estimate(fn("(loop) ")))
        // br_if は、行き先（関数）へのフレーム 1 つ。スタックの高さは 0
        assertEquals(5 * CompileWork.LOCAL_BRANCH * locals, estimate(fn("(br_if 0 (i32.const 0)) ")))
        // ブロックの中から外のブロックへの br_if: ブロックに入るぶんと、分岐ぶん
        assertEquals(5 * (CompileWork.LOCAL_ENTER + CompileWork.LOCAL_BRANCH) * locals, estimate(fn("(block (br_if 0 (i32.const 0))) ")))
        // if は、ブロックに入るぶんに、条件の分岐の行き先のぶんを足す。else があっても同じ（スタックの高さは 0）
        assertEquals(5 * (CompileWork.LOCAL_ENTER + CompileWork.LOCAL_IF_EXTRA) * locals, estimate(fn("(if (i32.const 0) (then)) ")))
        assertEquals(5 * (CompileWork.LOCAL_ENTER + CompileWork.LOCAL_IF_EXTRA) * locals, estimate(fn("(if (i32.const 0) (then) (else)) ")))
        // 引数もローカルのうち。ローカルのない関数は 0
        assertEquals(5 * CompileWork.LOCAL_ENTER * 3, estimate(wat("(module (func (param i32 i32 i32) ${"(block) ".repeat(5)}))")))
        assertEquals(0, estimate(wat("(module (func ${"(block) (br_if 0 (i32.const 0)) ".repeat(5)}))")))
    }

    @Test
    fun `table_growとtable_fillは、積んだ参照の型を数える`() {
        val cost = structCost(10)
        val table = "(type %s (struct ${"(field i32) ".repeat(10)})) (table %t 1 (ref null %s))"
        // 値（参照）、増やす数 → table.grow → 前の大きさ（i32。drop は 0）
        val grow = wat("(module $table (func (param (ref null %s)) ${"(drop (table.grow %t (local.get 0) (i32.const 1))) ".repeat(3)}))")
        assertEquals(3 * cost, estimate(grow))
        // 開始、値（参照）、数
        val fill = wat("(module $table (func (param (ref null %s)) ${"(table.fill %t (i32.const 0) (local.get 0) (i32.const 1)) ".repeat(3)}))")
        assertEquals(3 * cost, estimate(fill))
    }

    @Test
    fun `try_tableは、下の値と値の型とcatchの数で数え、中身がなければ飛ばす`() {
        // 高さ 3 の i32 を積んでから、catch が 1 つ・2 つの try_table。ローカルはない
        val push3 = "(i32.const 0) (i32.const 0) (i32.const 0) "
        val pop3 = "(drop) (drop) (drop) "
        val h = 3L
        fun fn(catches: String, inner: String) =
            wat("(module (tag %tg) (func $push3 (block (try_table $catches $inner)) $pop3))")
        val oneCatch = fn("(catch_all 0)", "(i32.const 0) (drop)")
        assertEquals(CompileWork.COPY * h + (CompileWork.TRY_PASSES + 1) * CompileWork.UNWIND * h + CompileWork.COPY * h, estimate(oneCatch))
        val twoCatches = fn("(catch %tg 0) (catch_all 0)", "(i32.const 0) (drop)")
        assertEquals(CompileWork.COPY * h + (CompileWork.TRY_PASSES + 2) * CompileWork.UNWIND * h + CompileWork.COPY * h, estimate(twoCatches))
        // 中身のない try_table は、Endive が END ごと飛ばす: 外のブロックに入るぶんだけ
        assertEquals(CompileWork.COPY * h, estimate(fn("(catch_all 0)", "")))
        // 下の値が struct への参照なら、型を作り直す手間（累積和）も足す。引数 1 つのローカルのぶんのフレームも付く
        val cost = structCost(10)
        val refs = wat(
            """
            (module (tag %tg) (type %s (struct ${"(field i32) ".repeat(10)}))
              (func (param (ref null %s))
                (local.get 0) (local.get 0) (local.get 0)
                (block (try_table (catch_all 0) (i32.const 0) (drop)))
                (drop) (drop) (drop)))
            """.trimIndent(),
        )
        val enter = CompileWork.COPY * h + CompileWork.LOCAL_ENTER
        val tryTable = (CompileWork.TRY_PASSES + 1) * (CompileWork.UNWIND * h + 3 * cost) + CompileWork.LOCAL_BRANCH
        assertEquals(enter + tryTable + enter + 3 * cost, estimate(refs))
    }

    @Test
    fun `loopへの分岐は引数を残し、br_tableは行き先ごとに数える`() {
        // loop (param i32) への br_if: 引数 1 つを運び、上の値を捨てる。スタックは [引数, 0, 0] で高さ 3、行き先の入口は 1
        val loop = wat(
            """
            (module (func (result i32)
              (i32.const 0)
              (loop (param i32) (result i32)
                (i32.const 0) (i32.const 0) (i32.const 1) (br_if 0) (drop) (drop))))
            """.trimIndent(),
        )
        assertEquals(CompileWork.COPY * 1 + CompileWork.FRAME * 3 + CompileWork.UNWIND * 3, estimate(loop))
        // br_table は、同じ行き先を 1 回にまとめて数える（0 1 0 で 2 つ）。条件を除いた高さ 6 のうち、入口の高さ 4 より上の 2 つを捨てる
        val table = wat(
            """
            (module (func
              (i32.const 0) (i32.const 0) (i32.const 0) (i32.const 0)
              (block (block
                (i32.const 0) (i32.const 0) (i32.const 0)
                (br_table 0 1 0)))
              (drop) (drop) (drop) (drop)))
            """.trimIndent(),
        )
        val branch = CompileWork.FRAME * 6 + CompileWork.UNWIND * 2
        assertEquals(2 * CompileWork.COPY * 4 + 2 * branch, estimate(table))
    }

    @Test
    fun `引数つきのblockとifから前へ飛ぶ分岐は、引数の分の値も捨てる`() {
        // 引数 1 つを積んで入り、中で高さ 3 にして飛ぶ。結果がなければ 3 つ捨て、あれば 1 つ運んで 2 つ捨てる（どちらも 3 つを扱う）
        fun work(enter: String, end: String) = estimate(wat("(module (func (i32.const 0) $enter (i32.const 0) (i32.const 0) (i32.const 1) (br_if 0) $end)))"))
        val branch = CompileWork.COPY + CompileWork.FRAME * 3 + CompileWork.UNWIND * 3
        assertEquals(branch, work("(block (param i32)", "(drop) (drop) (drop)"))
        assertEquals(branch, work("(block (param i32) (result i32)", "(drop) (drop)) (drop"))
        // else のある if は、入ったときの引数とスタックをもう 1 回写す
        assertEquals(branch + CompileWork.IF_EXTRA + 2 * CompileWork.COPY, work("(i32.const 1) (if (param i32) (then", "(drop) (drop) (drop)) (else (drop))"))
    }

    @Test
    fun `br_on_nullとbr_on_non_nullとref_as_non_nullは、参照の型を数える`() {
        val cost = structCost(10)
        val struct = "(type %s (struct ${"(field i32) ".repeat(10)}))"
        // ref.as_non_null は 2 回、drop で 1 回
        assertEquals(3 * cost, estimate(wat("(module $struct (func (param (ref null %s)) (drop (ref.as_non_null (local.get 0)))))")))
        // br_on_null: 3 回、drop で 1 回。ブロック（引数 1 つのローカル）に入るぶんと、分岐のフレーム
        val onNull = wat("(module $struct (func (param (ref null %s)) (block (br_on_null 0 (local.get 0)) (drop))))")
        assertEquals(CompileWork.LOCAL_ENTER + 4 * cost + CompileWork.LOCAL_BRANCH, estimate(onNull))
        // br_on_non_null: 2 回。値の型のブロックの入口と、そこへの分岐のたびに型 1 回。戻り値を積み直すところは COPY、drop で 1 回。
        // 分岐が運ぶ参照は、スタックに積んだまま（高さ 1）で数える
        val onNonNull = wat(
            "(module $struct (func (param (ref null %s)) (drop (block (result (ref %s)) (br_on_non_null 0 (local.get 0)) (unreachable)))))",
        )
        val frame = CompileWork.FRAME + CompileWork.LOCAL_BRANCH
        assertEquals(cost + CompileWork.LOCAL_ENTER + 2 * cost + frame + cost + CompileWork.COPY + cost, estimate(onNonNull))
    }

    @Test
    fun `br_on_castとbr_on_cast_failは、元の型と先の型を数える`() {
        // 型 0（10 フィールド）と、その subtype の型 1（11 フィールド）。元の型と先の型の大きさが違うので、取り違えを見分けられる
        val s = structCost(10)
        val t = structCost(11)
        val types = "(type %s (sub (struct ${"(field i32) ".repeat(10)}))) (type %t (sub %s (struct ${"(field i32) ".repeat(11)})))"
        val frame = CompileWork.FRAME + CompileWork.LOCAL_BRANCH
        val enter = CompileWork.LOCAL_ENTER
        // br_on_cast: 行き先のブロックは (ref %t)。元の型 + 先の型、分岐の行き先の型、落ちる側（(ref null %s)）の drop、
        // ブロックの終わりで積み直す (ref %t) の drop
        val cast = wat(
            "(module $types (func (param (ref null %s)) (drop (block (result (ref %t)) (br_on_cast 0 (ref null %s) (ref %t) (local.get 0)) (drop) (unreachable)))))",
        )
        assertEquals(t + enter + (s + t) + frame + t + s + CompileWork.COPY + t, estimate(cast))
        // br_on_cast_fail: 行き先のブロックは (ref null %s)、落ちる側は (ref %t)
        val fail = wat(
            "(module $types (func (param (ref null %s)) (drop (block (result (ref null %s)) (br_on_cast_fail 0 (ref null %s) (ref %t) (local.get 0)) (drop) (unreachable)))))",
        )
        assertEquals(s + enter + (s + t) + frame + s + t + CompileWork.COPY + s, estimate(fail))
    }

    @Test
    fun `elseのあるifは、elseの入口に引数の手間を戻す`() {
        val cost = structCost(10)
        val wasm = wat(
            """
            (module (type %s (struct ${"(field i32) ".repeat(10)}))
              (func (param (ref null %s))
                (local.get 0) (i32.const 1)
                (if (param (ref null %s)) (result i32)
                  (then (drop) (i32.const 0))
                  (else (drop) (i32.const 1)))
                (drop)))
            """.trimIndent(),
        )
        // 入口（スタックの値 1 つ + 引数の保存 1 つ）、if の分（else があれば COPY をもう 1 つ）、then の drop と else の drop（引数を戻してあるので、
        // どちらも参照の型を数える）。ローカルは引数 1 つ
        val enter = CompileWork.COPY + CompileWork.LOCAL_ENTER + CompileWork.COPY
        val ifExtra = CompileWork.IF_EXTRA + CompileWork.LOCAL_IF_EXTRA + CompileWork.COPY
        assertEquals(enter + ifExtra + 2 * cost, estimate(wasm))
    }

    @Test
    fun `インタプリタに回す関数は数えず、型を追えない命令は関数の残りを命令の数の2乗で数える`() {
        val wasm = module(10, intArrayOf(0x20, 0x00, 0x1A), 7)
        val work = estimate(wasm)
        assertEquals(7 * structCost(10), work)
        assertEquals(0, CompileWork.estimateFunctions(Parser.parse(wasm), setOf(0), Long.MAX_VALUE))
        // 関数の番号は import を含める。import の関数が 1 つあれば、本体の関数は 1 番
        val withImport = wat(
            "(module (import \"m\" \"f\" (func)) (type %s (struct ${"(field i32) ".repeat(10)})) (func (param (ref null %s)) (drop (local.get 0))))",
        )
        assertEquals(structCost(10), estimate(withImport))
        assertEquals(structCost(10), CompileWork.estimateFunctions(Parser.parse(withImport), setOf(0), Long.MAX_VALUE))
        assertEquals(0, CompileWork.estimateFunctions(Parser.parse(withImport), setOf(1), Long.MAX_VALUE))
        // SIMD の命令（v128.const）は型を追えない: 手前の 2 命令は数え（0）、v128.const から後ろ（END を含む）を、命令の数 n の 2 乗で数える
        val simd = wat("(module (func (i32.const 0) (drop) (v128.const i64x2 0 0) (drop)))")
        val n = Parser.parse(simd).codeSection().functionBodies()[0].instructions().size.toLong()
        assertEquals((n - 2) * n * CompileWork.UNWIND, estimate(simd))
        assertEquals(0, CompileWork.estimateFunctions(Parser.parse(simd), setOf(0), Long.MAX_VALUE))
    }

    @Test
    fun `上限なしなら見積もらず、通す`() {
        val wasm = module(2_000, intArrayOf(0x20, 0x00, 0x1A), 500)
        val work = estimate(wasm)
        assertTrue(work > 10_000_000, "$work")
        assertCompileWork(assertThrows { Program.load(runtime, wasm, ModuleLimits(maxCompileWork = 10_000_000)) })
        assertDoesNotThrow { Program.load(runtime, wasm, ModuleLimits(maxCompileWork = Long.MAX_VALUE)) }
    }

    @Test
    fun `大きなモジュールでも、コンパイルの前に断る`() {
        // `local.get 0; drop` を 35 万回（約 1 MB、命令 70 万個）並べる。見積もりは上限を超えたところ（2,000 回ほど）で
        // やめるので、命令を増やしても同じところで断る。16 MiB まで並べた形は、テストの JVM のヒープ（512 MB）では、構造の確認と Endive の
        // パースが命令の列を持ちきれない（#1110）ので、ここでは 1 MB ほどにする。時間の上限は広げ、断る理由が
        // コンパイルの手間であることを確かめる
        val wasm = module(10_000, intArrayOf(0x20, 0x00, 0x1A), 350_000)
        assertTrue(wasm.size > 1_000_000, "${wasm.size}")
        val limits = ModuleLimits(timeLimitNanos = 600_000_000_000L)
        assertCompileWork(assertThrows { Program.load(runtime, wasm, limits) })
    }

    @Test
    fun `燃料ありの読み込みは、挿入の後のバイト列で数える`() {
        val wasm = module(10, intArrayOf(0x20, 0x00, 0x1A), 7)
        val injected = Instrumentation.applyDetailed(wasm, emptySet()).bytes
        val work = estimate(injected)
        assertTrue(work >= estimate(wasm), "$work")
        assertDoesNotThrow { Program.loadMetered(runtime, wasm, ModuleLimits(maxCompileWork = work)) }
        assertCompileWork(assertThrows { Program.loadMetered(runtime, wasm, ModuleLimits(maxCompileWork = work - 1)) })
    }

    @Test
    fun `コンポーネントの中のcoreモジュールにも効く`() {
        // コンポーネントの検証は core モジュールの GC を断るので、スタックの高さの形で確かめる
        val h = 200
        val component = wat(
            """
            (component
              (core module %m
                (func (export "f")
                  ${"(i32.const 0) ".repeat(h)}
                  ${"(block) ".repeat(50)}
                  ${"(drop) ".repeat(h)})))
            """.trimIndent(),
        )
        fun load(limit: Long) = ComponentProgram.load(
            runtime,
            component,
            ComponentHost.NONE,
            metered = false,
            limits = ComponentLimits(moduleLimits = ModuleLimits(maxCompileWork = limit)),
            policy = ComponentImportPolicy { null },
        )
        val work = 50L * CompileWork.COPY * h
        assertDoesNotThrow { load(work) }
        assertCompileWork(assertThrows { load(work - 1) })
    }

    /** 同じ形で別のグループの struct %a・%b（フィールド [n] 個。正しいモジュールでは同じ型と見なされ、比べは全部の要素をたどる。段の数は 1 + n） */
    private fun twins(n: Int, extra: String, body: String) = wat(
        """
        (module
          (type %a (struct ${"(field i32) ".repeat(n)}))
          (type %b (struct ${"(field i32) ".repeat(n)}))
          $extra
          (func %use (param %x (ref null %b)) (result (ref null %a)) (local %y (ref null %a)) $body (local.get %y)))
        """.trimIndent(),
    )

    @Test
    fun `宣言された具体的な型を期待する値の確かめは、スタックの型と番号が違えば比べの手間を足す`() {
        val n = 300
        val step = CompileWork.COMPARE_STEP * (n + 1)
        val g = "(func %g (param (ref null %a)))"
        fun diff(extra: String, one: String, same: String = one.replace("%x", "%y")): Long {
            // 2 回並べたものと 1 回のものの差から、番号が同じもの（%y は %a）の差を引くと、比べの分だけが残る
            val d = estimate(twins(n, extra, one.repeat(2))) - estimate(twins(n, extra, one))
            val s = estimate(twins(n, extra, same.repeat(2))) - estimate(twins(n, extra, same))
            return d - s
        }
        // 呼び出しの引数
        assertEquals(step, diff(g, "(call %g (local.get %x)) "))
        // struct の命令の参照のオペランド（struct.get は %a を期待する）
        assertEquals(step, diff("", "(drop (struct.get %a 0 (local.get %x))) "))
        // struct.new のフィールドは、値ごとでなく全部を足す（フィールド 3 つが %a を期待する）
        val holder = "(type %h (struct (field (ref null %a)) (field (ref null %a)) (field (ref null %a))))"
        assertEquals(3 * step, diff(holder, "(drop (struct.new %h (local.get %x) (local.get %x) (local.get %x))) "))
        // array.new_fixed の要素も、全部を足す
        assertEquals(4 * step, diff("(type %r (array (ref null %a)))", "(drop (array.new_fixed %r 4 (local.get %x) (local.get %x) (local.get %x) (local.get %x))) "))
        // 関数の戻り値（return）
        assertEquals(step, diff("", "(if (i32.const 0) (then (return (local.get %x)))) "))
        // drop・local.tee・select は、スタックにある型そのものを期待するので数えない
        assertEquals(0L, diff("", "(drop (local.get %x)) "))
        assertEquals(0L, diff("", "(drop (local.tee %x (local.get %x))) "))
    }

    /** `%a`（番号 0）・`%b`（番号 1）と、[defs]（型・関数など）を持つモジュール（[twins] と同じ [n] 個の i32 のフィールドの struct の組） */
    private fun twinModule(n: Int, defs: String) = wat(
        """
        (module
          (type %a (struct ${"(field i32) ".repeat(n)}))
          (type %b (struct ${"(field i32) ".repeat(n)}))
          $defs)
        """.trimIndent(),
    )

    /** 型の番号 [typeIdx] を期待したときの、成功する比べの段の数（[TypeCosts.successSteps]。見積もりと同じ表から数える。#1160） */
    private fun stepsOf(wasm: ByteArray, typeIdx: Int): Long {
        val types = Parser.parse(wasm).typeSection()
        return TypeCosts.bounded(TypeShape.of(types, strict = false), 100_000, TypeClasses.uniqueTypes(types)).successSteps(typeIdx)
    }

    @Test
    fun `構造で等しい別の型がない型を期待する比べは、成功する比べの上界（下にある鎖の長さ）で数える`() {
        // %p は構造で等しい別の型がない（%q は同じ形だがフィールドの型が違う）。%p の下の鎖は %c1・%c2 の 2 段
        val n = 300
        fun module(value: String) = wat(
            """
            (module
              (type %p (sub (struct (field ${"i32 ".repeat(n)}))))
              (type %q (sub (struct (field ${"i64 ".repeat(n)}))))
              (type %c1 (sub %p (struct (field ${"i32 ".repeat(n)}))))
              (type %c2 (sub %c1 (struct (field ${"i32 ".repeat(n)}))))
              (func %g (param (ref null %p)))
              (func (param %x (ref null $value)) (call %g (local.get %x))))
            """.trimIndent(),
        )
        val mismatch = module("%c2")
        val types = Parser.parse(mismatch).typeSection()
        val shape = TypeShape.of(types, strict = false)
        assertTrue(TypeCosts.bounded(shape, 100_000).compareSteps(0) > n, "cmp は形だけで %q を相手と見る")
        assertEquals(2L, stepsOf(mismatch, 0))
        assertEquals(CompileWork.COMPARE_STEP * 2, estimate(mismatch) - estimate(module("%p")))
        // 同値類を作れない・渡さないときは cmp のまま
        assertEquals(TypeCosts.bounded(shape, 100_000).compareSteps(0), TypeCosts.bounded(shape, 100_000).successSteps(0))
    }

    @Test
    fun `構造で等しい双子の型を期待する比べは、今までどおりcmpで数える`() {
        val wasm = twinModule(300, "")
        val types = Parser.parse(wasm).typeSection()
        assertEquals(TypeCosts.bounded(TypeShape.of(types, strict = false), 100_000).compareSteps(0), stepsOf(wasm, 0))
        assertEquals(301L, stepsOf(wasm, 0))
    }

    /**
     * [defs] に型の名前 [bad]（期待する型と番号が違うが、同じ形で別のグループの型）を渡して作ったモジュールと、[good]（期待する型と同じ番号）を
     * 渡して作ったモジュールの見積もりの差が、[charged]（比べを足す期待する型の番号。1 回ごとに 1 つ）の比べの手間の合計に一致することを確かめる。
     * 番号を追う経路のどこかで番号を取り違えたり落としたりすると、足す回数か足す型が変わって食い違う。番号が違うモジュールが検証を通ることも確かめる。
     * 比べるモジュール（[bad] のもの）を返す
     */
    private fun assertCharged(bad: String, good: String, charged: List<Int>, n: Int = 300, defs: (String) -> String): ByteArray {
        val mismatch = twinModule(n, defs(bad))
        val match = twinModule(n, defs(good))
        assertDoesNotThrow { Program.load(runtime, mismatch, ModuleLimits(maxCompileWork = Long.MAX_VALUE)) }
        val expected = CompileWork.COMPARE_STEP * charged.sumOf { stepsOf(mismatch, it) }
        assertTrue(expected > 0, "$expected")
        assertEquals(expected, estimate(mismatch) - estimate(match))
        return mismatch
    }

    private val callG = "(func %g (param (ref null %a))) "

    @Test
    fun `elseで戻すifの引数は、スタックにあった型の番号のまま、thenでもelseでも数える`() {
        assertCharged("%b", "%a", listOf(0, 0)) { t ->
            callG + "(func (param %x (ref null ${t})) (local.get %x) (i32.const 0) (if (param (ref null %a)) (then (call %g)) (else (call %g))))"
        }
    }

    @Test
    fun `届かない場所の後のブロックの終わりは、ブロックの戻り値の型の番号に戻す`() {
        assertCharged("%b", "%a", listOf(0, 0)) { t ->
            callG +
                "(func (block (result (ref null ${t})) unreachable) (call %g)) " +
                "(func (block (result (ref null ${t})) (br 0 (ref.null ${t}))) (call %g))"
        }
    }

    @Test
    fun `関数の終わりの暗黙の戻り値も、関数の型で確かめる`() {
        assertCharged("%b", "%a", listOf(0)) { t -> "(func (param %x (ref null ${t})) (result (ref null %a)) (local.get %x))" }
    }

    @Test
    fun `return_call・return_call_indirect・return_call_ref・call_indirect・call_refの引数も、呼ぶ先の型で確かめる`() {
        assertCharged("%b", "%a", listOf(0, 0, 0, 0, 0)) { t ->
            "(type %ft (func (param (ref null %a)) (result (ref null %a)))) (table 1 funcref) (func %g2 (type %ft) (local.get 0)) " +
                "(func (param %x (ref null ${t})) (result (ref null %a)) (return_call %g2 (local.get %x))) " +
                "(func (param %x (ref null ${t})) (result (ref null %a)) (return_call_indirect (type %ft) (local.get %x) (i32.const 0))) " +
                "(func (param %x (ref null ${t})) (param %f (ref null %ft)) (result (ref null %a)) (return_call_ref %ft (local.get %x) (local.get %f))) " +
                "(func (param %x (ref null ${t})) (param %f (ref null %ft)) (drop (call_ref %ft (local.get %x) (local.get %f)))) " +
                "(func (param %x (ref null ${t})) (drop (call_indirect (type %ft) (local.get %x) (i32.const 0))))"
        }
    }

    @Test
    fun `array_set・array_fill・array_copyは、オペランドごとに期待する型の番号で数える`() {
        // %r（番号 2）は変更できる配列、%r2（番号 3）は同じ形の別のグループ。要素は %a（番号 0）を期待する
        val r = "(type %r (array (mut (ref null %a)))) (type %r2 (array (mut (ref null %a)))) "
        // 値の位置は要素の型（%a）、配列の位置は配列の型（%r）。取り違えると足す型が変わる
        val set = assertCharged("%b", "%a", listOf(0)) { t ->
            callG + r + "(func (param %x (ref null ${t})) (param %arr (ref null %r)) (array.set %r (local.get %arr) (i32.const 0) (local.get %x)))"
        }
        assertNotEquals(stepsOf(set, 0), stepsOf(set, 2))
        assertCharged("%r2", "%r", listOf(2)) { t ->
            callG + r + "(func (param %arr (ref null ${t})) (param %x (ref null %a)) (array.set %r (local.get %arr) (i32.const 0) (local.get %x)))"
        }
        assertCharged("%b", "%a", listOf(0)) { t ->
            callG + r + "(func (param %x (ref null ${t})) (param %arr (ref null %r)) (array.fill %r (local.get %arr) (i32.const 0) (local.get %x) (i32.const 1)))"
        }
        assertCharged("%r2", "%r", listOf(2)) { t ->
            callG + r + "(func (param %arr (ref null ${t})) (param %x (ref null %a)) (array.fill %r (local.get %arr) (i32.const 0) (local.get %x) (i32.const 1)))"
        }
        // array.copy の即値は dst・src の順。%p・%q・%q2（番号 4・5・6）は、親 %p を持つ、%r とは比べの手間の違う配列
        val copyTypes = r + "(type %p (sub (array (ref null %a)))) (type %q (sub %p (array (ref null %a)))) (type %q2 (sub %p (array (ref null %a)))) "
        val copy = assertCharged("%r2", "%r", listOf(2)) { t ->
            callG + copyTypes +
                "(func (param %d (ref null ${t})) (param %s (ref null %q)) " +
                "(array.copy %r %q (local.get %d) (i32.const 0) (local.get %s) (i32.const 0) (i32.const 1)))"
        }
        assertNotEquals(stepsOf(copy, 2), stepsOf(copy, 5))
        assertCharged("%q2", "%q", listOf(5)) { t ->
            callG + copyTypes +
                "(func (param %d (ref null %r)) (param %s (ref null ${t})) " +
                "(array.copy %r %q (local.get %d) (i32.const 0) (local.get %s) (i32.const 0) (i32.const 1)))"
        }
    }

    @Test
    fun `ローカル変数・グローバル・テーブル・ref_null・フィールド・要素から積んだ値も、型の番号を追う`() {
        // ボディのローカル（パラメーターは、ほかのテストが確かめている）
        assertCharged("%b", "%a", listOf(0)) { t -> callG + "(func (local %z (ref null ${t})) (call %g (local.get %z)))" }
        assertCharged("%b", "%a", listOf(0)) { t ->
            callG + "(global %gl (ref null ${t}) (ref.null ${t})) (func (call %g (global.get %gl)))"
        }
        assertCharged("%b", "%a", listOf(0)) { t ->
            callG + "(table %tb 1 (ref null ${t})) (func (call %g (table.get %tb (i32.const 0))))"
        }
        assertCharged("%b", "%a", listOf(0)) { t -> callG + "(func (call %g (ref.null ${t})))" }
        assertCharged("%b", "%a", listOf(0)) { t ->
            callG + "(type %h (struct (field (ref null ${t})))) (func (param %hh (ref null %h)) (call %g (struct.get %h 0 (local.get %hh))))"
        }
        assertCharged("%b", "%a", listOf(0)) { t ->
            callG + "(type %ar (array (ref null ${t}))) (func (param %aa (ref null %ar)) (call %g (array.get %ar (local.get %aa) (i32.const 0))))"
        }
        // 値の型をそのまま引き継ぐ命令（select・local.tee・ref.as_non_null）
        assertCharged("%b", "%a", listOf(0, 0, 0)) { t ->
            callG +
                "(func (param %x (ref null ${t})) (call %g (select (result (ref null ${t})) (local.get %x) (local.get %x) (i32.const 0)))) " +
                "(func (param %x (ref null ${t})) (call %g (local.tee %x (local.get %x)))) " +
                "(func (param %x (ref null ${t})) (call %g (ref.as_non_null (local.get %x))))"
        }
    }

    @Test
    fun `luaの見積もりは既定の上限の5パーセントに届かない`() {
        val lua = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")) { "lua.wasm がない" }.use { it.readBytes() }
        val injected = Instrumentation.applyDetailed(lua, WasiP1.WAIT_IMPORTS).bytes
        val work = estimate(injected)
        println("#1079 lua.wasm（挿入・変換の後）のコンパイルの手間の見積もり: $work")
        assertTrue(work < ModuleLimits.DEFAULT.maxCompileWork / 20, "$work")
        assertDoesNotThrow { Program.loadMetered(runtime, lua, ModuleLimits.DEFAULT, WasiP1.WAIT_IMPORTS) }
    }
}
