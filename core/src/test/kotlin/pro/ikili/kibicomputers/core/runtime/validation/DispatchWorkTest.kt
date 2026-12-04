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
import run.endive.wasm.types.TypeSection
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
     * 型を [types] 個（[distinct] なら、型 k は i32 の引数 k 個の別々の形。そうでなければ全部 `(func (param i32 × commonParams))` を
     * 別々の rec グループに置いたもので、どれも構造で等しい）、型 0 の関数の import を [imports] 個、型 0 の関数を [functions] 個
     * （本体は [body]。番号を受け取る）持つモジュール
     */
    private fun module(
        types: Int,
        distinct: Boolean,
        imports: Int,
        functions: Int,
        commonParams: Int = 0,
        body: (Int) -> IntArray = { IntArray(0) },
    ): ByteArray {
        val typeSection = Bin().u(types.toLong())
        for (k in 0 until types) {
            typeSection.b(0x60)
            val params = if (distinct) k else commonParams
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

    private fun dispatch(wasm: ByteArray, maxTokens: Int = CompileWork.MAX_TOKENS): Long =
        CompileWork.dispatchWork(Parser.parse(wasm), maxTokens = maxTokens)

    /** `module(distinct = true)` の型 0〜[t] - 1 の引数の数（型 k は k 個）の合計 */
    private fun paramSum(t: Int): Long = t.toLong() * (t - 1) / 2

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
                t * CompileWork.TYPE_METHOD + CompileWork.TYPE_PARAM * paramSum(t) + f * CompileWork.MATCH_EMIT +
                    t.toLong() * f * (CompileWork.PAIR + CompileWork.COMPARE_STEP),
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
                t * CompileWork.TYPE_METHOD + CompileWork.TYPE_PARAM * paramSum(t) + f * CompileWork.MATCH_EMIT +
                    t * f * (CompileWork.PAIR + CompileWork.COMPARE_STEP) + t.toLong() * i * i * CompileWork.IMPORT_SCAN,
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
        val call = dispatch(module(t, distinct = true, imports = 0, functions = 3, body = { intArrayOf(0x10, it) }))
        val tail = dispatch(module(t, distinct = true, imports = 0, functions = 3, body = { intArrayOf(0x12, it) }))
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
    fun `一致1つと型1つの手間は、型の引数の数に比例して増える`() {
        val t = 3
        val f = 4
        val plain = dispatch(module(t, distinct = false, imports = 0, functions = f))
        for (p in listOf(10, 100)) {
            // 構造で等しい型なので、どの型も全部の関数と一致する（一致 t × f 組）。型の表が大きくなる分の比べの段も増えるので、下限だけ見る
            val wide = dispatch(module(t, distinct = false, imports = 0, functions = f, commonParams = p))
            val least = t.toLong() * p * CompileWork.TYPE_PARAM + t.toLong() * f * p * CompileWork.MATCH_PARAM
            assertTrue(wide - plain >= least, "引数 $p 個: ${wide - plain} < $least")
        }
    }

    /** 関数 [a] の型の、親の鎖（自分を含む。型の番号は平らな番号） */
    private fun chain(types: TypeSection, a: Int): List<Int> {
        val out = ArrayList<Int>()
        var s = a
        while (true) {
            out += s
            val supers = types.getSubType(s).typeIdx()
            if (supers.isEmpty() || supers[0] !in 0 until s) return out
            s = supers[0]
        }
    }

    /**
     * Endive が実際に一致とみなす関数の数と、照合の鎖の段の数から作った、見積もりの下限（比べの段のうち、型の字句の分は含めない）。
     * 一致は、関数の型の親の鎖のどれかが、期待する型と同じ番号か `canonicallyEquivalent` で等しいもの
     */
    private fun leastWork(wasm: ByteArray): Long {
        val module = Parser.parse(wasm)
        val types = module.typeSection()
        val funcs = IntArray(module.functionSection().functionCount()) { module.functionSection().getFunctionType(it) }
        val chains = funcs.map { chain(types, it) }
        val chainSum = chains.sumOf { it.size }.toLong()
        var least = 0L
        for (e in 0 until types.subTypeCount()) {
            val func = types.getSubType(e).compType().funcType() ?: continue
            val slots = (func.params().size + func.returns().size).toLong()
            val matches = chains.count { c -> c.any { s -> s == e || types.canonicallyEquivalent(s, e) } }.toLong()
            least += CompileWork.TYPE_METHOD + CompileWork.TYPE_PARAM * slots +
                matches * (CompileWork.MATCH_EMIT + CompileWork.MATCH_PARAM * slots) +
                funcs.size * CompileWork.PAIR + CompileWork.COMPARE_STEP * chainSum
        }
        return least
    }

    private fun wat(source: String): ByteArray = WitTool.wat(source.replace('%', '$'))

    private val subtypes = wat(
        """
        (module
          (type %p (sub (func (param i32))))
          (type %c (sub %p (func (param i32))))
          (type %d (sub %c (func (param i32))))
          (func (type %d)) (func (type %d)) (func (type %c)))
        """.trimIndent(),
    )

    /** 2 つ以上の型の rec グループ、構造の等しいグループ、グループの外への参照（参照先は違う型） */
    private val groups = wat(
        """
        (module
          (type %s1 (struct (field i32)))
          (type %s2 (struct (field i64)))
          (rec (type %a1 (func (param (ref null %s1)))) (type %b1 (func (param (ref null %a1)) (result i32))))
          (rec (type %a2 (func (param (ref null %s2)))) (type %b2 (func (param (ref null %a2)) (result i32))))
          (rec (type %a3 (func (param (ref null %s1)))) (type %b3 (func (param (ref null %a3)) (result i32))))
          (func (type %b1) (i32.const 0)) (func (type %b2) (i32.const 0)) (func (type %b3) (i32.const 0)) (func (type %a1)) (func (type %a2)))
        """.trimIndent(),
    )

    /** グループの外への参照が、さらに前のグループへの参照を重ねる（外への参照の比べが再帰する） */
    private val references = wat(
        """
        (module
          (type %x0 (struct))
          (type %x1 (struct (field (ref null %x0))))
          (type %x2 (struct (field (ref null %x1))))
          (type %y0 (struct (field i32)))
          (type %y1 (struct (field (ref null %y0))))
          (type %y2 (struct (field (ref null %y1))))
          (type %fx (func (param (ref null %x2))))
          (type %fy (func (param (ref null %y2))))
          (type %fz (func (param (ref null %x2))))
          (func (type %fx)) (func (type %fy)) (func (type %fz)))
        """.trimIndent(),
    )

    @Test
    fun `親の型の鎖は、一致の数と照合の段の数に入る`() {
        // 型 p・c・d。関数は d 2 つと c 1 つ。p・c は 3 個全部、d は d の 2 個と一致する。鎖の段の数は 2 × 3 + 1 × 2。
        // 親の鎖を数えなければ、一致は 0・1・2 個（c は c の 1 個、p は 0 個）で、下の下限より 5 組分（MATCH_EMIT 以上）少なくなる
        val types = 3L
        val f = 3L
        val chainSteps = 8L
        val matches = 3L + 3 + 2
        val least = types * (CompileWork.TYPE_METHOD + CompileWork.TYPE_PARAM + f * CompileWork.PAIR + CompileWork.COMPARE_STEP * chainSteps) +
            matches * (CompileWork.MATCH_EMIT + CompileWork.MATCH_PARAM)
        assertEquals(least, leastWork(subtypes))
        // 比べの字句の分は、鎖の段の数の高々 型の数 倍の段（1 段 COMPARE_STEP）で、一致の分の手間（MATCH_EMIT）には届かない
        val work = dispatch(subtypes)
        assertTrue(work in least..least + CompileWork.COMPARE_STEP * types * chainSteps, "$work / $least")
    }

    @Test
    fun `Endiveが一致とみなす関数の数と鎖の段の数より少なく見積もらない`() {
        for ((name, wasm) in listOf("親の鎖" to subtypes, "rec グループ" to groups, "外への参照" to references)) {
            val least = leastWork(wasm)
            val precise = dispatch(wasm)
            assertTrue(precise >= least, "$name: $precise < $least")
            // 字句を持たない多めの上界は、字句を使った見積もりより小さくならない
            val coarse = dispatch(wasm, maxTokens = 0)
            assertTrue(coarse >= precise, "$name: 字句なし $coarse < $precise")
            assertTrue(coarse >= least, "$name: 字句なし $coarse < $least")
        }
    }

    @Test
    fun `外への参照が違う型の比べは、字句を使うと少なく数え、字句を使わない上界は多く数える`() {
        // fx と fz は構造が同じ（外への参照が同じ x2）で、fy は参照先が違う。fx・fy の比べは外への参照を再帰でたどる
        val precise = dispatch(references)
        val coarse = dispatch(references, maxTokens = 0)
        assertTrue(coarse > precise, "字句なし $coarse / 字句あり $precise")
    }

    @Test
    fun `字句が上限を超えるモジュールは、字句を使わずに数え、見積もりの手間が型の表の大きさに比例する`() {
        // 型 600 個 × 引数 1,000 個 = 字句 60 万個（上限 MAX_TOKENS を超える）
        val wasm = module(600, distinct = false, imports = 0, functions = 2, commonParams = 1_000)
        val capped = dispatch(wasm)
        assertEquals(dispatch(wasm, maxTokens = 0), capped)
        assertTrue(dispatch(wasm, maxTokens = Int.MAX_VALUE) <= capped)
        assertTrue(capped >= leastWork(wasm))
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
