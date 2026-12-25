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
import pro.ikili.kibicomputers.engine.endive.wasm.Parser
import pro.ikili.kibicomputers.engine.endive.wasm.WasmModule
import pro.ikili.kibicomputers.engine.endive.wasm.types.ExternalType
import pro.ikili.kibicomputers.engine.endive.wasm.types.FieldType
import pro.ikili.kibicomputers.engine.endive.wasm.types.FunctionImport
import pro.ikili.kibicomputers.engine.endive.wasm.types.SubType
import pro.ikili.kibicomputers.engine.endive.wasm.types.TypeSection
import pro.ikili.kibicomputers.engine.endive.wasm.types.ValType
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * コンパイルの、関数の型 × 関数の数の照合の手間（#1140。[CompileWork.dispatch]）。
 *
 * Endive 1.3.1 は、全部の関数の型ごとに全部の関数を照合し（一致が多い型は apply クラスに分け、もう 1 回照合する）、import の関数の型を引くたびに
 * import を全部なめ、末尾呼び出しを含む関数ごとに全部の型と照合する。見積もりが型の数・関数の数・import の数どおりに増えることと、
 * 上限を超えるモジュールはコンパイルに入らずに全体をインタプリタで動かすことを確かめる。時間では判定しない
 */
class DispatchWorkTest {
    private companion object {
        /** Endive 1.3.1 の `MAX_CALL_INDIRECT_METHODS`（一致がこれを超える型は apply クラスに分ける） */
        const val MAX_DIRECT_MATCHES = 128L

        /** apply クラス 1 つの関数の数（`CALL_INDIRECT_BLOCK_SIZE`） */
        const val APPLY_CHUNK = 512L

        /** 関数 [f] 個のモジュールの、一致の多い型 1 つの apply クラスの数 */
        fun applyClasses(f: Long): Long = (f + APPLY_CHUNK - 1) / APPLY_CHUNK
    }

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

    /**
     * Endive の検証なしの parse で読む（`ModulePrescan` と同じ読み方）。検証（`validateTypes`）が断る型の表でも、見積もりの多めの上界の
     * 道を確かめられるようにする。正しいモジュールは、検証ありと同じに読める
     */
    private fun parse(wasm: ByteArray): WasmModule = Parser.builder().withValidation(false).build().parse { ByteArrayInputStream(wasm) }

    private fun dispatch(wasm: ByteArray, maxTokens: Int = CompileWork.MAX_TOKENS): Long =
        CompileWork.dispatch(parse(wasm), maxTokens = maxTokens).work

    /** `module(distinct = true)` の型 0〜[t] - 1 の引数の数（型 k は k 個）の合計 */
    private fun paramSum(t: Int): Long = t.toLong() * (t - 1) / 2

    @Test
    fun `関数の型が1つなら、型のメソッド1つと、関数ごとの照合と一致の手間`() {
        for (f in listOf(1, 10, 128)) {
            assertEquals(
                CompileWork.TYPE_METHOD + f * (CompileWork.MATCH_EMIT + CompileWork.PAIR + CompileWork.COMPARE_STEP),
                dispatch(module(1, distinct = true, imports = 0, functions = f)),
            )
        }
    }

    @Test
    fun `照合は関数の型の数 × 関数の数で増える`() {
        // 引数の数の違う型は、位置 0 の形が違うので、構造の比べは O(1)（1 段）
        for ((t, f) in listOf(10 to 10, 100 to 50, 300 to 128)) {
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
    fun `一致が128を超える型は、applyクラスを作り、照合を2回し、一致ごとの手間も重い`() {
        for ((f, classes) in listOf(129 to 1, 512 to 1, 513 to 2, 1_000 to 2, 1_024 to 2, 1_025 to 3)) {
            assertEquals(
                CompileWork.TYPE_METHOD + 2L * f * (CompileWork.PAIR + CompileWork.COMPARE_STEP) + f * CompileWork.MATCH_EMIT_APPLY +
                    classes * CompileWork.APPLY_CLASS,
                dispatch(module(1, distinct = true, imports = 0, functions = f)),
                "関数 $f 個",
            )
        }
        val t = 20
        // どの型も構造で等しいので、全部の関数と一致する
        val applied = dispatch(module(t, distinct = false, imports = 0, functions = 5_000))
        assertTrue(applied >= t * (5_000L * (CompileWork.MATCH_EMIT_APPLY + 2 * CompileWork.PAIR) + 10 * CompileWork.APPLY_CLASS), "$applied")
        // 別々の形の型なら、一致は型 0 だけ
        val distinctTypes = dispatch(module(t, distinct = true, imports = 0, functions = 5_000))
        assertTrue(distinctTypes < applied / 5, "$distinctTypes / $applied")
    }

    @Test
    fun `一致が128から1025個の型を並べた形は、型の数が前の版の見積もりで上限に当たった数なら、今も上限を超える`() {
        val limit = ModuleLimits.DEFAULT.maxCompileWork
        for (f in listOf(128, 129, 512, 1_000, 1_024, 1_025)) {
            // Endive 1.2.0 では、一致 1,024 個までの型は 1 つにつき MATCH_EMIT で数えていた
            val t = (limit / (f * CompileWork.MATCH_EMIT) + 1).toInt()
            val work = dispatch(module(t, distinct = false, imports = 0, functions = f))
            assertTrue(work > limit, "型 $t 個 × 関数 $f 個: $work")
        }
    }

    @Test
    fun `一致が129個の型でも、関数が多ければ、一致のない範囲のapplyクラスの数でコンパイルに入らない`() {
        // 構造の同じ型 100 個（関数 129 個と一致）と、形の違う型の関数 50,000 個。apply クラスは型ごとに 98 個
        val t = 100
        val others = 50_000
        val types = List(t) { Bin().b(0x60).u(0).u(0) } + Bin().b(0x60).u(1).b(0x7F).u(0)
        val wasm = rawModule(types, IntArray(129 + others) { if (it < 129) 0 else t })
        val limit = ModuleLimits.DEFAULT.maxCompileWork
        val f = 129L + others
        // 照合と一致の手間だけなら上限に収まる
        assertTrue(t * (2 * f * (CompileWork.PAIR + CompileWork.COMPARE_STEP) + 129 * CompileWork.MATCH_EMIT_APPLY) < limit)
        assertTrue(dispatch(wasm) > limit, "${dispatch(wasm)}")
        assertEquals(setOf(InterpreterReason.WHOLE_MODULE), Program.load(runtime, wasm, ModuleLimits.DEFAULT).interpreterUse?.reasons)
        // 一致が 128 個なら、apply クラスを作らない
        val direct = rawModule(types, IntArray(128 + others) { if (it < 128) 0 else t })
        assertTrue(dispatch(wasm) - dispatch(direct) > t * applyClasses(f) * CompileWork.APPLY_CLASS)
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
        // 型 1 つ 3 バイト、関数 1 つ 3 バイトほど。Endive がコンパイルすると、照合が 50 億組、apply クラスが 490 万個になる
        val n = 50_000
        val wasm = module(n, distinct = false, imports = 0, functions = n)
        val module = Parser.parse(wasm)
        val work = CompileWork.dispatch(module).work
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

    /**
     * Endive 1.3.1 の照合（`Compiler.isFuncTypeMatch` → `ValType.heapTypeSubtype` → `TypeSection.canonicallyEquivalent`）を、
     * そのままの順になぞって、比べの段を数えるもの（見積もりの [CompileWork] とは別に書いた、突き合わせの基準）。
     *
     * 段の数え方は見積もりの単位に合わせる: `canonicallyEquivalent` の呼び出し 1 回に 1 段と、比べた字句 1 つに 1 段。字句は、
     * 位置 0 でない型の「isFinal と親の数」と「種類と要素の数」、親の参照 1 つ、要素（引数・戻り値・フィールド）1 つ。グループの外への参照は、
     * 参照先どうしの比べ（`crossModuleCanonicallyEquivalent` の再帰）の字句も足す。グループの大きさ・位置と、位置 0 の型の
     * 「isFinal と親の数」「種類と要素の数」は O(1) の分として数えない（見積もりと同じ）
     */
    private class EndiveMatching(private val types: TypeSection) {
        private val n = types.subTypeCount()
        private val base = IntArray(n)
        private val size = IntArray(n)
        private var calls = 0L
        private var tokens = 0L

        init {
            var b = 0
            for (g in 0 until types.typeCount()) {
                val s = types.getRecType(g).subTypes().size
                for (p in 0 until s) {
                    base[b + p] = b
                    size[b + p] = s
                }
                b += s
            }
        }

        /** 照合 1 回の結果。[calls] は `canonicallyEquivalent` の呼び出しの数、[tokens] は比べた字句の数 */
        data class Match(val ok: Boolean, val calls: Long, val tokens: Long) {
            val steps: Long get() = calls + tokens
        }

        /** 実際の型 [a] の関数を、期待する型 [e] と照合する（`isFuncTypeMatch` は、同じ番号なら比べずに一致とする） */
        fun match(a: Int, e: Int): Match {
            calls = 0
            tokens = 0
            val ok = a == e || subtype(a, e)
            return Match(ok, calls, tokens)
        }

        /** `heapTypeSubtype(a, e)`（具体的な型どうし）: 親を先にたどり、一致しなければ自分を比べる */
        private fun subtype(a: Int, e: Int): Boolean {
            if (a == e) return true
            if (a !in 0 until n) return false
            for (s in types.getSubType(a).typeIdx()) if (subtype(s, e)) return true
            calls++
            return cross(a, e)
        }

        /** `crossModuleCanonicallyEquivalent`（同じ型の表） */
        private fun cross(a: Int, b: Int): Boolean {
            if (a == b) return true
            if (a !in 0 until n || b !in 0 until n) return false
            if (size[a] != size[b] || a - base[a] != b - base[b]) return false
            for (p in 0 until size[a]) {
                if (!subType(types.getSubType(base[a] + p), base[a], types.getSubType(base[b] + p), base[b], p == 0)) return false
            }
            return true
        }

        private fun subType(x: SubType, bx: Int, y: SubType, by: Int, first: Boolean): Boolean {
            if (!first) tokens++
            if (x.isFinal != y.isFinal || x.typeIdx().size != y.typeIdx().size) return false
            for (i in x.typeIdx().indices) {
                tokens++
                if (!ref(x.typeIdx()[i], bx, y.typeIdx()[i], by)) return false
            }
            if (!first) tokens++
            val fx = x.compType()?.funcType()
            val fy = y.compType()?.funcType()
            val sx = x.compType()?.structType()
            val sy = y.compType()?.structType()
            val ax = x.compType()?.arrayType()
            val ay = y.compType()?.arrayType()
            return when {
                fx != null && fy != null -> {
                    if (fx.params().size != fy.params().size || fx.returns().size != fy.returns().size) return false
                    fx.params().indices.all { tokens++; value(fx.params()[it], bx, fy.params()[it], by) } &&
                        fx.returns().indices.all { tokens++; value(fx.returns()[it], bx, fy.returns()[it], by) }
                }
                sx != null && sy != null -> {
                    if (sx.fieldTypes().size != sy.fieldTypes().size) return false
                    sx.fieldTypes().indices.all { tokens++; field(sx.fieldTypes()[it], bx, sy.fieldTypes()[it], by) }
                }
                ax != null && ay != null -> {
                    tokens++
                    field(ax.fieldType(), bx, ay.fieldType(), by)
                }
                else -> false
            }
        }

        private fun field(x: FieldType, bx: Int, y: FieldType, by: Int): Boolean {
            if (x.mut() != y.mut()) return false
            val px = x.storageType().packedType()
            val py = y.storageType().packedType()
            if (px != null || py != null) return px == py
            return value(x.storageType().valType(), bx, y.storageType().valType(), by)
        }

        private fun value(x: ValType, bx: Int, y: ValType, by: Int): Boolean {
            if (x.opcode() != y.opcode()) return false
            if (!x.isReference()) return true
            return ref(x.typeIdx(), bx, y.typeIdx(), by)
        }

        /** `refIdxCanonicallyEquals` */
        private fun ref(i: Int, bi: Int, j: Int, bj: Int): Boolean {
            if (i < 0 && j < 0) return i == j
            val inI = i >= bi && i < bi + size[bi]
            val inJ = j >= bj && j < bj + size[bj]
            if (inI && inJ) return i - bi == j - bj
            if (inI || inJ) return false
            return cross(i, j)
        }
    }

    /** モジュールの関数（import を含む）の型の番号 */
    private fun functionTypes(module: WasmModule): IntArray {
        val imports = module.importSection()
        val out = ArrayList<Int>()
        for (i in 0 until imports.importCount()) (imports.getImport(i) as? FunctionImport)?.let { out += it.typeIndex() }
        for (i in 0 until module.functionSection().functionCount()) out += module.functionSection().getFunctionType(i)
        return out.toIntArray()
    }

    /** 期待する型 1 つと全部の関数の照合 1 回分の実際（[EndiveMatching] で数えたもの）。一致の数・比べの段の数・そのうちの字句の数 */
    private data class Actual(val matches: Long, val steps: Long, val tokens: Long)

    /** 関数の型（期待する型）ごとの [Actual] */
    private fun actualMatching(wasm: ByteArray): Map<Int, Actual> {
        val module = parse(wasm)
        val types = module.typeSection()
        val matching = EndiveMatching(types)
        val count = functionTypes(module).toList().groupingBy { it }.eachCount()
        val out = LinkedHashMap<Int, Actual>()
        for (e in 0 until types.subTypeCount()) {
            if (types.getSubType(e).compType()?.funcType() == null) continue
            var matches = 0L
            var steps = 0L
            var tokens = 0L
            for ((a, c) in count) {
                val m = matching.match(a, e)
                if (m.ok) matches += c
                steps += c * m.steps
                tokens += c * m.tokens
            }
            out[e] = Actual(matches, steps, tokens)
        }
        return out
    }

    /**
     * Endive が実際にする照合（[EndiveMatching]。一致の数と、字句まで含めた比べの段の数）から作った、見積もりの下限。一致の多い型の
     * apply クラスを作る手間・照合し直しと、import をなめる手間も、実際の一致の数で数える。末尾呼び出しの表と bridge クラスの半減は含めない
     */
    private fun leastWork(wasm: ByteArray): Long {
        val module = parse(wasm)
        val types = module.typeSection()
        val f = functionTypes(module).size.toLong()
        val imports = module.importSection()
        val importScan = imports.count(ExternalType.FUNCTION).toLong() * imports.importCount() * CompileWork.IMPORT_SCAN
        var least = 0L
        for ((e, actual) in actualMatching(wasm)) {
            val func = types.getSubType(e).compType().funcType()
            val slots = (func.params().size + func.returns().size).toLong()
            val directly = actual.matches <= MAX_DIRECT_MATCHES
            val passes = if (directly) 1L else 2L
            val emit = (if (directly) CompileWork.MATCH_EMIT else CompileWork.MATCH_EMIT_APPLY) + CompileWork.MATCH_PARAM * slots
            least += CompileWork.TYPE_METHOD + CompileWork.TYPE_PARAM * slots + actual.matches * emit +
                passes * (f * CompileWork.PAIR + importScan + CompileWork.COMPARE_STEP * actual.steps) +
                if (directly) 0L else applyClasses(f) * (CompileWork.APPLY_CLASS + CompileWork.TYPE_PARAM * slots)
        }
        return least
    }

    /** 実際の照合の、全部の期待する型の字句の段の和（照合 1 回分） */
    private fun actualTokens(wasm: ByteArray): Long = actualMatching(wasm).values.sumOf { it.tokens }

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

    /** 字句の比べが長く続く形（同じ大きさのグループに、先頭の引数がそろった多数の型と、2 型のグループの 2 つ目の型） */
    private val longPrefixes = wat(
        buildString {
            append("(module ")
            // 引数 6 個。先頭の 5 個は同じで、最後の 1 個だけが違う
            for (k in 0 until 4) append("(type (func (param i32 i32 i32 i32 i32 ${listOf("i32", "i64", "f32", "f64")[k]})))")
            // 2 型のグループ。位置 0 は同じで、位置 1 の最後の引数だけが違う
            for (k in 0 until 3) append("(rec (type (func (param i64))) (type (func (param i32 i32 ${listOf("i32", "i64", "f32")[k]}))))")
            for (t in 0 until 10) append("(func (type $t))(func (type $t))")
            append(")")
        },
    )

    private val tokenShapes get() = listOf("親の鎖" to subtypes, "rec グループ" to groups, "外への参照" to references, "長い一致" to longPrefixes)

    @Test
    fun `突き合わせの基準は、Endiveの比べの字句と外への参照の再帰をなぞる`() {
        val m = EndiveMatching(Parser.parse(references).typeSection())
        // fy（7）の関数を fx（6）と照合: 引数の字句 1、x2・y2 のフィールドの字句 1、x1・y1 のフィールドの字句 1、x0・y0 はフィールドの数で O(1)
        assertEquals(EndiveMatching.Match(false, 1, 3), m.match(7, 6))
        // fz（8）は fx と構造が同じ。参照先が同じ x2 なので、引数の字句 1 で終わる
        assertEquals(EndiveMatching.Match(true, 1, 1), m.match(8, 6))
        // 親の鎖: d の関数を p と照合すると、p（同じ番号）で止まり、比べない
        val chain = EndiveMatching(Parser.parse(subtypes).typeSection())
        assertEquals(EndiveMatching.Match(true, 0, 0), chain.match(2, 0))
        // p の関数を d と照合: p と d の比べ 1 回。親の数が違うので O(1)
        assertEquals(EndiveMatching.Match(false, 1, 0), chain.match(0, 2))
    }

    @Test
    fun `親の型の鎖は、一致の数と照合の段の数に入る`() {
        // 型 p・c・d。関数は d 2 つと c 1 つ。p・c は 3 個全部、d は d の 2 個と一致する（親の鎖を数えなければ、一致は 0・1・2 個）
        assertEquals(listOf(3L, 3L, 2L), actualMatching(subtypes).values.map { it.matches })
        val least = leastWork(subtypes)
        val work = dispatch(subtypes)
        assertTrue(work >= least, "$work < $least")
        // 一致の数を親の鎖ぶん少なく数えると、一致 5 組分（MATCH_EMIT 以上）下回る。見積もりの余りはそれより小さい
        assertTrue(work - least < 5 * CompileWork.MATCH_EMIT, "$work / $least")
    }

    @Test
    fun `比べの段は、Endiveが実際に比べる字句と再帰の段の数より少なく見積もらない`() {
        for ((name, wasm) in tokenShapes) {
            val least = leastWork(wasm)
            // 実際に字句を比べる形であること（字句の分を落とした見積もりが、この比べで落ちる）
            val tokens = actualTokens(wasm)
            assertTrue(tokens > 0, "$name: 字句の比べがない")
            val precise = dispatch(wasm)
            assertTrue(precise >= least, "$name: $precise < $least（字句 $tokens 段）")
            // 字句を持たない多めの上界も、実際の段の数を下回らない
            val coarse = dispatch(wasm, maxTokens = 0)
            assertTrue(coarse >= least, "$name: 字句なし $coarse < $least")
        }
    }

    @Test
    fun `外への参照が違う型の比べは、参照先の再帰の字句まで数える`() {
        // fx と fz は構造が同じ（外への参照が同じ x2）で、fy は参照先が違う。fx・fy の比べは外への参照を再帰でたどる
        val actual = actualMatching(references)
        // 期待する型 fx（6）: fx 自身は 0 段、fy は 1 + 3 段、fz は 1 + 1 段
        assertEquals(Actual(2, 6, 4), actual[6])
        val precise = dispatch(references)
        assertTrue(precise >= leastWork(references), "$precise < ${leastWork(references)}")
        val coarse = dispatch(references, maxTokens = 0)
        assertTrue(coarse > precise, "字句なし $coarse / 字句あり $precise")
    }

    /** 型の節の rec グループ（中身は [groups] の 1 つずつ）と、型 [funcTypes] の関数（本体は空）を持つモジュール */
    private fun rawModule(groups: List<Bin>, funcTypes: IntArray): ByteArray {
        val typeSection = Bin().u(groups.size.toLong())
        for (g in groups) typeSection.bytes(g.out.toByteArray())
        val m = Bin().b(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00).section(1, typeSection)
        val funcs = Bin().u(funcTypes.size.toLong())
        for (t in funcTypes) funcs.u(t.toLong())
        m.section(3, funcs)
        val code = Bin().u(funcTypes.size.toLong())
        repeat(funcTypes.size) { code.u(2).b(0x00, 0x0B) }
        return m.section(10, code).out.toByteArray()
    }

    /** `(sub [super] (func (param [params]...)))`（final でない） */
    private fun subFunc(superIdx: Int?, vararg params: Int): Bin = Bin().b(0x50).apply {
        if (superIdx == null) u(0) else u(1).u(superIdx.toLong())
    }.b(0x60).u(params.size.toLong()).b(*params).u(0)

    @Test
    fun `親の鎖が上限より長いと、どの型も全部の関数と一致すると数える`() {
        // 型 t0〜t69 が 1 本の鎖（t_i の親は t_(i-1)）、型 70 は鎖の外の (func (param i32))。関数は t69 が 1 つ、型 70 が 20 個
        val chain = 70
        val types = (0 until chain).map { subFunc(if (it == 0) null else it - 1) } + Bin().b(0x60).u(1).b(0x7F).u(0)
        val wasm = rawModule(types, IntArray(21) { if (it == 0) chain - 1 else chain })
        val actual = actualMatching(wasm)
        // 実際は、鎖の型は t69 の関数 1 つ、型 70 は 20 個と一致する
        assertEquals(List(chain) { 1L } + 20L, actual.values.map { it.matches })
        val least = leastWork(wasm)
        val work = dispatch(wasm)
        // 一致を全部の関数（21 個）と数えるので、鎖の型ごとに 20 個、型 70 に 1 個多い
        val extra = (chain * 20L + 1) * CompileWork.MATCH_EMIT
        assertTrue(work - least >= extra, "${work - least} < $extra")
        // 鎖が上限に収まる長さなら、一致を数え分ける
        val shortChain = 60
        val shortTypes = (0 until shortChain).map { subFunc(if (it == 0) null else it - 1) } + Bin().b(0x60).u(1).b(0x7F).u(0)
        val short = rawModule(shortTypes, IntArray(21) { if (it == 0) shortChain - 1 else shortChain })
        val shortWork = dispatch(short)
        val shortLeast = leastWork(short)
        assertTrue(shortWork >= shortLeast, "$shortWork < $shortLeast")
        assertTrue(shortWork - shortLeast < shortChain * 20L * CompileWork.MATCH_EMIT, "${shortWork - shortLeast}")
    }

    @Test
    fun `同値類を作れない型の表では、どの型も全部の関数と一致すると数える`() {
        // 型 0 の親が、グループの外の後ろの型 1（Endive の検証が断る形。同値類を作れない。検証なしで読んで、多めの上界の道を通す）
        val types = listOf(
            subFunc(1),
            subFunc(null),
            Bin().b(0x60).u(1).b(0x7F).u(0),
        )
        val wasm = rawModule(types, IntArray(21) { if (it == 0) 0 else if (it <= 10) 1 else 2 })
        // 型 1 は、型 1 の関数 10 個と、親の鎖に型 1 を持つ型 0 の関数 1 つと一致する
        assertEquals(listOf(1L, 11L, 10L), actualMatching(wasm).values.map { it.matches })
        val least = leastWork(wasm)
        val work = dispatch(wasm)
        // 一致を全部の関数（21 個）と数えるので、20 + 10 + 11 個多い
        val extra = 41 * CompileWork.MATCH_EMIT
        assertTrue(work - least >= extra, "${work - least} < $extra")
        // 後ろを指さない形（型 0 を親のない (func (param i64)) にしたもの）なら、一致を数え分ける
        val valid = rawModule(listOf(Bin().b(0x60).u(1).b(0x7E).u(0)) + types.drop(1), IntArray(21) { if (it == 0) 0 else if (it <= 10) 1 else 2 })
        assertTrue(dispatch(valid) - leastWork(valid) < extra, "${dispatch(valid) - leastWork(valid)}")
    }

    /** 別々の形の型 [n] 個（引数 7 個。型 k の引数は k の 4 進の各桁の値の型）と、型 0〜[spread] - 1 の関数 [per] 個ずつを持つモジュール */
    private fun manyTypes(n: Int, spread: Int, per: Int): ByteArray {
        val values = intArrayOf(0x7F, 0x7E, 0x7D, 0x7C)
        val types = (0 until n).map { k -> Bin().b(0x60).u(7).b(*IntArray(7) { values[(k shr (2 * it)) and 3] }).u(0) }
        return rawModule(types, IntArray(spread * per) { it / per })
    }

    @Test
    fun `bridgeクラスの定数プールが溢れる型の数では、照合と出力をやり直す分を掛ける`() {
        // 型 8,000 個（bridge クラス 1 つの型の枠 8 × 8,000 が定数プールを超える）。組を 6,144 個に半分にすると収まる
        val once = manyTypes(8_000, spread = 1, per = 1)
        val onceWork = dispatch(once)
        val onceLeast = leastWork(once)
        assertTrue(onceWork >= 2 * onceLeast, "$onceWork < 2 × $onceLeast")
        assertTrue(onceWork < 3 * onceLeast, "$onceWork / $onceLeast")
        // さらに、直に呼ぶ関数 5,000 個（型 40 個に 125 個ずつ。1 つ 3 枠）が先頭の組に入ると、6,144 個でも溢れ、3,072 個にする
        val twice = manyTypes(8_000, spread = 40, per = 125)
        val twiceWork = dispatch(twice)
        val twiceLeast = leastWork(twice)
        assertTrue(twiceWork >= 3 * twiceLeast, "$twiceWork < 3 × $twiceLeast")
        assertTrue(twiceWork < 4 * twiceLeast, "$twiceWork / $twiceLeast")
        // 型が少なければ、掛けない
        val none = manyTypes(4_000, spread = 40, per = 125)
        assertTrue(dispatch(none) < 2 * leastWork(none), "${dispatch(none)} / ${leastWork(none)}")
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
