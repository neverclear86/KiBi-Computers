package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertEquals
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

    private fun estimate(wasm: ByteArray, limit: Long = Long.MAX_VALUE): Long = CompileWork.estimate(Parser.parse(wasm), emptySet(), limit)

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
        // ブロックの入口の型 1 回、分岐の行き先の型 1 回（捨てる値はない）、drop 1 回。分岐の命令はスタックの高さ（1）ぶんのフレーム
        val wasm = module(fields, intArrayOf(0x02, 0x63, 0x00, 0x20, 0x00, 0x41, 0x00, 0x0D, 0x00, 0x0B, 0x1A), 3)
        assertEquals(3 * (3 * cost + CompileWork.FRAME), estimate(wasm))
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
        // ブロックの入口の型 1 回と、終わりの後の drop 1 回（戻り値を積み直すのは COPY 1 つ）
        assertEquals(4 * (2 * cost + CompileWork.COPY), estimate(wasm))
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

    @Test
    fun `luaの見積もりは既定の上限の1パーセントに届かない`() {
        val lua = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")) { "lua.wasm がない" }.use { it.readBytes() }
        val injected = Instrumentation.applyDetailed(lua, WasiP1.WAIT_IMPORTS).bytes
        val work = estimate(injected)
        println("#1079 lua.wasm（挿入・変換の後）のコンパイルの手間の見積もり: $work")
        assertTrue(work < ModuleLimits.DEFAULT.maxCompileWork / 100, "$work")
        assertDoesNotThrow { Program.loadMetered(runtime, lua, ModuleLimits.DEFAULT, WasiP1.WAIT_IMPORTS) }
    }
}
