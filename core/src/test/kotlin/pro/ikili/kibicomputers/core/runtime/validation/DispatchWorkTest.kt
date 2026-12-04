package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.InterpreterReason
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import run.endive.wasm.Parser
import java.io.ByteArrayOutputStream

/**
 * コンパイルの、関数の型 × 関数の数の照合の手間（#1140。[CompileWork.dispatchWork]）。
 *
 * Endive 1.2.0 は、全部の関数の型ごとに全部の関数を照合し（一致が多い型は apply クラスごとに照合し直す）、import の関数の型を引くたびに
 * import を全部なめ、末尾呼び出しを含む関数ごとに全部の型と照合する。見積もりが型の数・関数の数・import の数どおりに増えることと、
 * 上限を超えるモジュールはコンパイルに入らずに全体をインタプリタで動かすことを確かめる。時間では判定しない
 */
class DispatchWorkTest {
    private val runtime = EndiveRuntime()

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
    }

    /**
     * 型を [types] 個（[distinct] なら、型 k は i32 の引数 k 個の別々の形。そうでなければ全部 `(func)` を別々の rec グループに置いたもので、
     * どれも構造で等しい）、型 0 の関数の import を [imports] 個、型 0 の関数を [functions] 個（本体は [body]。番号を受け取る）持つモジュール
     */
    private fun module(types: Int, distinct: Boolean, imports: Int, functions: Int, body: (Int) -> IntArray = { IntArray(0) }): ByteArray {
        val typeSection = Bin().u(types.toLong())
        for (k in 0 until types) {
            typeSection.b(0x60)
            val params = if (distinct) k else 0
            typeSection.u(params.toLong())
            repeat(params) { typeSection.b(0x7F) }
            typeSection.u(0)
        }
        val m = Bin().b(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00).section(1, typeSection)
        if (imports > 0) {
            val imp = Bin().u(imports.toLong())
            for (i in 0 until imports) {
                val name = "f$i".toByteArray()
                imp.u(1).b('m'.code).u(name.size.toLong()).bytes(name).b(0x00).u(0)
            }
            m.section(2, imp)
        }
        val funcs = Bin().u(functions.toLong())
        repeat(functions) { funcs.u(0) }
        m.section(3, funcs)
        val code = Bin().u(functions.toLong())
        for (i in 0 until functions) {
            val one = Bin().b(0x00).b(*body(imports + i)).b(0x0B)
            code.u(one.out.size().toLong()).bytes(one.out.toByteArray())
        }
        return m.section(10, code).out.toByteArray()
    }

    private fun dispatch(wasm: ByteArray): Long = CompileWork.dispatchWork(Parser.parse(wasm))

    @Test
    fun `関数の型が1つなら、型のメソッド1つと、関数ごとの照合と一致の手間`() {
        for (f in listOf(1, 10, 1_000)) {
            assertEquals(
                CompileWork.TYPE_METHOD + f * (CompileWork.MATCH_EMIT + CompileWork.PAIR + CompileWork.COMPARE_STEP),
                dispatch(module(1, distinct = true, imports = 0, functions = f)),
            )
        }
    }

    @Test
    fun `照合は関数の型の数 × 関数の数で増える`() {
        // 引数の数の違う型は、位置 0 の形が違うので、構造の比べは O(1)（1 段）
        for ((t, f) in listOf(10 to 10, 100 to 50, 300 to 200)) {
            assertEquals(
                t * CompileWork.TYPE_METHOD + f * CompileWork.MATCH_EMIT + t.toLong() * f * (CompileWork.PAIR + CompileWork.COMPARE_STEP),
                dispatch(module(t, distinct = true, imports = 0, functions = f)),
                "型 $t 個 × 関数 $f 個",
            )
        }
    }

    @Test
    fun `importの関数は、型ごとにimportの関数の数 × importの数をなめる`() {
        for ((t, i) in listOf(1 to 10, 5 to 100)) {
            val f = i + 1L
            assertEquals(
                t * CompileWork.TYPE_METHOD + f * CompileWork.MATCH_EMIT + t * f * (CompileWork.PAIR + CompileWork.COMPARE_STEP) +
                    t.toLong() * i * i * CompileWork.IMPORT_SCAN,
                dispatch(module(t, distinct = true, imports = i, functions = 1)),
                "型 $t 個・import $i 個",
            )
        }
    }

    @Test
    fun `一致が1024を超える型は、applyクラスごとに全部の関数を照合し直し、一致ごとの手間も重い`() {
        val t = 20
        // どの型も構造で等しいので、全部の関数と一致する
        val direct = dispatch(module(t, distinct = false, imports = 0, functions = 1_000))
        assertTrue(direct >= t * 1_000L * CompileWork.MATCH_EMIT, "$direct")
        // 関数 5,000 個: apply クラスは 2 つ。照合は 1 + 2 回
        val applied = dispatch(module(t, distinct = false, imports = 0, functions = 5_000))
        assertTrue(applied >= t * 5_000L * (CompileWork.MATCH_EMIT_APPLY + 3 * CompileWork.PAIR), "$applied")
        // 別々の形の型なら、一致は型 0 だけ
        val distinctTypes = dispatch(module(t, distinct = true, imports = 0, functions = 5_000))
        assertTrue(distinctTypes < applied / 5, "$distinctTypes / $applied")
    }

    @Test
    fun `末尾呼び出しを含む関数は、全部の型と照合する`() {
        val t = 50
        // 型 0 は引数なし。自分を call・return_call する
        val call = dispatch(module(t, distinct = true, imports = 0, functions = 3) { intArrayOf(0x10, it) })
        val tail = dispatch(module(t, distinct = true, imports = 0, functions = 3) { intArrayOf(0x12, it) })
        assertEquals(3L * t * CompileWork.TAIL_TYPE + t * 3L * CompileWork.COMPARE_STEP, tail - call)
    }

    @Test
    fun `importの関数へのref_funcは、importをなめる手間を数える`() {
        fun work(source: String) = CompileWork.estimateFunctions(Parser.parse(WitTool.wat(source.replace('%', '$'))), emptySet(), Long.MAX_VALUE)
        val imports = (0 until 9).joinToString(" ") { "(import \"m\" \"g$it\" (global i32))" }
        val imported = work("(module (import \"m\" \"f\" (func %f)) $imports (elem declare func %f) (func (drop (ref.func %f))))")
        val defined = work("(module $imports (func %f) (elem declare func %f) (func (drop (ref.func %f))))")
        assertEquals(10 * CompileWork.IMPORT_SCAN, imported - defined)
    }

    @Test
    fun `照合の手間が上限を超えるモジュールは、コンパイルに入らずに全体をインタプリタで動かす`() {
        val wasm = module(20, distinct = false, imports = 0, functions = 2_000)
        val work = dispatch(wasm)
        val compiled = Program.load(runtime, wasm, ModuleLimits(maxCompileWork = work))
        assertNull(compiled.interpreterUse, "上限ちょうどならコンパイルする")
        val use = Program.load(runtime, wasm, ModuleLimits(maxCompileWork = work - 1)).interpreterUse
        assertEquals(setOf(InterpreterReason.WHOLE_MODULE), use?.reasons)
        assertEquals(1, use?.wholeModules)
    }

    @Test
    fun `Issueの形（構造の同じ型を別々のグループに5万個、関数5万個）は、既定の上限でコンパイルに入らない`() {
        // 型 1 つ 3 バイト、関数 1 つ 3 バイトほど。Endive がコンパイルすると、照合が 25 億組、apply クラスが 65 万個になる
        val n = 50_000
        val wasm = module(n, distinct = false, imports = 0, functions = n)
        val module = Parser.parse(wasm)
        val work = CompileWork.dispatchWork(module)
        println("#1140 型 $n 個 × 関数 $n 個の見積もり: $work")
        assertTrue(work > 100 * ModuleLimits.DEFAULT.maxCompileWork, "$work")
        val use = Program.load(runtime, wasm, ModuleLimits.DEFAULT).interpreterUse
        assertEquals(setOf(InterpreterReason.WHOLE_MODULE), use?.reasons)
    }

    @Test
    fun `luaと標準のモジュールは、既定の上限に十分な余裕を持って収まる`() {
        val lua = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")) { "lua.wasm がない" }.use { it.readBytes() }
        for ((name, bytes) in listOf("lua.wasm" to lua, "lua.wasm（挿入・変換の後）" to Instrumentation.applyDetailed(lua, WasiP1.WAIT_IMPORTS).bytes)) {
            val work = dispatch(bytes)
            println("#1140 $name の照合の見積もり: $work（上限の ${"%.4f".format(work.toDouble() / ModuleLimits.DEFAULT.maxCompileWork)}）")
            assertTrue(work < ModuleLimits.DEFAULT.maxCompileWork / 20, "$name: $work")
        }
    }
}
