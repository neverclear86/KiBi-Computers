package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import run.endive.wasm.Parser
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/**
 * 関数の型の引数・戻り値の数とサブタイプの鎖に比例する検証の手間の上限（#1038）: 関数の型の引数・戻り値の数、親の型が自分より前にあること、
 * サブタイプの鎖の深さ、具体的な型との比べ 1 回の手間とその再帰の深さ（[TypeCosts]）と、確かめ 1 回ごとに slack を超えた分の合計
 * （[ModuleLimits.maxSignatureValidationWork]。[SignatureWork]）。どれも Endive の検証に入る前の [ModulePrescan] で断る。
 *
 * 指数・循環の型を Endive に渡すと止まらない・スタックが溢れるので、ここでは [ModulePrescan] で断られることだけを確かめる。
 */
class SignatureValidationWorkTest {
    private val runtime = EndiveRuntime()

    /** `%` を `$` にして WAT を WASM にする */
    private fun wat(source: String): ByteArray = WitTool.wat(source.replace('%', '$'))

    private fun rejects(wasm: ByteArray, limits: ModuleLimits = ModuleLimits.DEFAULT): WasmLoadException =
        assertThrows<WasmLoadException> { ModulePrescan.check(wasm, limits, null) }

    private fun assertMessage(e: WasmLoadException, vararg parts: String) {
        val message = e.message!!
        assertTrue(message.startsWith("WASM の構造が上限を超える、または壊れている: "), message)
        for (part in parts) assertTrue(message.contains(part), message)
    }

    private fun section(id: Int, content: ByteArray): ByteArray = byteArrayOf(id.toByte(), content.size.toByte()) + content

    /** 型のセクション（[types] が型の数から始まる中身）だけのモジュール */
    private fun typeModule(vararg types: Int): ByteArray =
        byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00) + section(1, ByteArray(types.size) { types[it].toByte() })

    /** slack を 0 にして、[wasm] の検証の手間（確かめ 1 回ごとの値の重みの合計）を、断られない最小の予算として求める */
    private fun work(wasm: ByteArray): Long {
        var lo = 0L
        var hi = 1L shl 40
        while (lo < hi) {
            val mid = (lo + hi) / 2
            val ok = try {
                ModulePrescan.check(wasm, ModuleLimits(signatureValidationSlack = 0, maxSignatureValidationWork = mid), null)
                true
            } catch (e: WasmLoadException) {
                false
            }
            if (ok) hi = mid else lo = mid + 1
        }
        return lo
    }

    @Test
    fun `関数の型の引数と戻り値の数は上限で断る`() {
        fun module(params: Int, results: Int) = wat("(module (type (func (param ${"i32 ".repeat(params)}) (result ${"i32 ".repeat(results)}))))")
        val limits = ModuleLimits(maxFunctionParams = 3, maxFunctionResults = 2)
        assertDoesNotThrow { ModulePrescan.check(module(3, 2), limits, null) }
        assertMessage(rejects(module(4, 2), limits), "型 0 の関数の型の引数の数 4", "上限 3")
        assertMessage(rejects(module(3, 3), limits), "型 0 の関数の型の戻り値の数 3", "上限 2")
        // 既定は V8 と同じ 1,000（WAT のツールは 1,000 を超える数を書けないので、バイト列を組む）
        assertDoesNotThrow { ModulePrescan.check(module(1000, 1000), ModuleLimits.DEFAULT, null) }
        fun raw(params: Int, results: Int): ByteArray {
            fun leb(v: Int): ByteArray = if (v < 0x80) byteArrayOf(v.toByte()) else byteArrayOf((v and 0x7f or 0x80).toByte()) + leb(v ushr 7)
            val body = byteArrayOf(1, 0x60) + leb(params) + ByteArray(params) { 0x7F } + leb(results) + ByteArray(results) { 0x7F }
            return byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 1) + leb(body.size) + body
        }
        assertDoesNotThrow { ModulePrescan.check(raw(1000, 1000), ModuleLimits.DEFAULT, null) }
        assertMessage(rejects(raw(1001, 0)), "引数の数 1001", "上限 1000")
        assertMessage(rejects(raw(0, 1001)), "戻り値の数 1001", "上限 1000")
    }

    @Test
    fun `親の型が自分より前にない型は断る`() {
        // rec グループに struct 2 つ。型 0 の親が型 1（同じグループの前向き）。Endive 1.2.0 の検証は受け付ける
        assertMessage(rejects(typeModule(1, 0x4E, 2, 0x50, 1, 1, 0x5F, 0, 0x50, 1, 0, 0x5F, 0)), "型 0 の親の型 1 が自分より前にない")
        // 自分自身が親
        assertMessage(rejects(typeModule(1, 0x50, 1, 0, 0x5F, 0)), "型 0 の親の型 0 が自分より前にない")
        // 関数の型でも同じ（GC の型がなくても当てる）
        assertMessage(rejects(typeModule(1, 0x50, 1, 0, 0x60, 0, 0)), "型 0 の親の型 0")
        // 範囲の外
        assertMessage(rejects(typeModule(1, 0x50, 1, 5, 0x5F, 0)), "型 0 の親の型 5")
        // 前の型（同じグループの中でも）は通る
        assertDoesNotThrow { ModulePrescan.check(typeModule(1, 0x4E, 2, 0x50, 0, 0x5F, 0, 0x50, 1, 0, 0x5F, 0), ModuleLimits.DEFAULT, null) }
    }

    /** 親の鎖の深さが [depth] の struct の型の鎖 */
    private fun chain(depth: Int): ByteArray = wat(
        """
        (module
          (type %t0 (sub (struct (field i32))))
          ${(1..depth).joinToString(" ") { "(type %t$it (sub %t${it - 1} (struct (field i32))))" }}
          (func (export "f") (drop (struct.new_default %t$depth))))
        """.trimIndent(),
    )

    @Test
    fun `サブタイプの鎖の深さは上限で断る`() {
        assertDoesNotThrow { ModulePrescan.check(chain(3), ModuleLimits(maxSubtypeDepth = 3), null) }
        assertMessage(rejects(chain(4), ModuleLimits(maxSubtypeDepth = 3)), "型 4 のサブタイプの鎖の深さ 4", "上限 3")
        // 既定は 63（V8 と同じ）
        assertMessage(rejects(chain(64)), "鎖の深さ 64", "上限 63")
        assertDoesNotThrow { Program.loadMetered(runtime, chain(10), ModuleLimits.DEFAULT) }
    }

    /** `A_k = struct { (ref A_{k-1}) × fanout }` の鎖（[rec] なら全部を 1 つの rec グループに、でなければ 1 つずつのグループに置く） */
    private fun fanout(k: Int, fanout: Int, rec: Boolean): ByteArray {
        val types = (0..k).joinToString(" ") { i ->
            val fields = if (i == 0) "(field i32)" else "(field (ref null %a${i - 1})) ".repeat(fanout)
            "(type %a$i (struct $fields))"
        }
        return wat(
            """
            (module
              ${if (rec) "(rec $types)" else types}
              (func (export "f") (param (ref null %a$k)) (local (ref null %a$k)) (local.set 1 (local.get 0))))
            """.trimIndent(),
        )
    }

    @Test
    fun `同じ大きさのrecグループの比べが指数になる型は断る`() {
        // 1 つずつのグループの型は、どれも同じ大きさ 1 の相手がいるので、グループの外への参照を比べ直す。手間は fanout^k
        assertMessage(rejects(fanout(40, 2, rec = false)), "比べ 1 回の手間", "上限 100000")
        assertMessage(rejects(fanout(12, 2, rec = false), ModuleLimits(maxTypeComparisonWork = 1_000)), "比べ 1 回の手間", "上限 1000")
        // 全部が 1 つの大きな rec グループ（GC の言語の出力に多い形）は、相手がいないので比べは O(1)
        assertDoesNotThrow { ModulePrescan.check(fanout(40, 2, rec = true), ModuleLimits.DEFAULT, null) }
        assertDoesNotThrow { Program.loadMetered(runtime, fanout(40, 2, rec = true), ModuleLimits.DEFAULT) }
    }

    /**
     * 大きさ 2 の rec グループの鎖。`A_i = rec { struct { (ref A_{i-1}) × 2 }, [tail(i)] }`（A_0 は位置 0 が `struct { i32 }`）。
     * [prefix] は位置 0 の struct に足すフィールド（グループごとに変えれば位置 0 から食い違う）、[tail] は位置 1 の型
     */
    private fun pairChain(k: Int, prefix: (Int) -> String = { "" }, tail: (Int) -> String): ByteArray {
        val groups = (0..k).joinToString(" ") { i ->
            val fields = if (i == 0) "(field i32)" else "(field (ref null %a${i - 1})) ".repeat(2) + prefix(i)
            val t0 = "(sub (struct $fields))"
            "(rec (type %a$i $t0) (type %a${i}x ${tail(i)}))"
        }
        return wat("(module $groups)")
    }

    private fun i32s(n: Int) = "(field i32) ".repeat(n)

    @Test
    fun `大きさ2以上のrecグループは、前の位置が同じで後ろの位置だけ違っても、前の位置の比べの手間を数える`() {
        // 位置 0 は全グループで同じ形、位置 1 の要素の数だけがグループごとに違う。Endive は位置 0 を（外への参照の再帰も含め）比べ終えてから位置 1 で false を返す
        assertMessage(rejects(pairChain(40, tail = { "(sub (struct ${i32s(it)}))" })), "比べ 1 回の手間", "上限 100000")
        // 位置 1 の種類（struct と array）だけが違う（2 種類の鎖を交互に作る）
        assertMessage(rejects(pairChain(40, tail = { if (it % 2 == 0) "(sub (struct))" else "(sub (array i32))" })), "比べ 1 回の手間")
        // 親の有無だけが違う（位置 1 に親を付けると、位置 1 が食い違う前に、位置 0 は比べ終えている）
        assertMessage(rejects(pairChain(40, tail = { if (it % 2 == 0) "(sub (struct))" else "(sub %a${it - 1}x (struct))" })), "比べ 1 回の手間")
        // isFinal だけが違うものは、形に入れていないので一致として数える（多く見積もる側に倒して断る）
        assertMessage(rejects(pairChain(40, tail = { if (it % 2 == 0) "(sub (struct))" else "(struct)" })), "比べ 1 回の手間")
        // 手間が上限に収まる浅い鎖は通る
        assertDoesNotThrow { ModulePrescan.check(pairChain(8, tail = { "(sub (struct ${i32s(it)}))" }), ModuleLimits.DEFAULT, null) }
    }

    @Test
    fun `大きさ2以上のrecグループは、位置0から食い違うなら比べが浅いので通す`() {
        // 位置 0 の要素の数がグループごとに違う。Endive は位置 0 の要素の数で false を返し、外への参照を比べない
        val wasm = pairChain(40, prefix = { i32s(it) }, tail = { "(sub (struct))" })
        assertDoesNotThrow { ModulePrescan.check(wasm, ModuleLimits.DEFAULT, null) }
        assertDoesNotThrow { Program.loadMetered(runtime, wasm, ModuleLimits.DEFAULT) }
    }

    @Test
    fun `比べの再帰の深さは上限で断る`() {
        // 1 つずつのグループの鎖（A_k は A_{k-1} を 1 つ指す）。手間は k に比例するが、再帰の深さも k
        assertMessage(rejects(fanout(300, 1, rec = false)), "比べの再帰の深さ", "上限 256")
        assertMessage(rejects(fanout(20, 1, rec = false), ModuleLimits(maxTypeComparisonDepth = 10)), "比べの再帰の深さ 11", "上限 10")
        assertDoesNotThrow { Program.loadMetered(runtime, fanout(200, 1, rec = false), ModuleLimits.DEFAULT) }
    }

    @Test
    fun `1つずつのrecグループに置いたstructの型が数百あっても、既定の上限で読み込める`() {
        val types = (0 until 300).joinToString(" ") { "(type %s$it (struct (field i32) (field (mut i64)) (field (ref null %s${it / 50 * 50}))))" }
        val uses = (1 until 300).joinToString(" ") { "(drop (struct.new %s$it (i32.const 1) (i64.const 2) (ref.null %s${it / 50 * 50})))" }
        val wasm = wat("(module $types (func (export \"f\") $uses))")
        assertDoesNotThrow { Program.loadMetered(runtime, wasm, ModuleLimits.DEFAULT) }
    }

    /** 型 %g（引数 i32 i32・戻り値 i32）、タグ %e（引数 i32 i32）、関数 %g・%h と、本体に [body] を 1 回か 2 回並べた関数 %f（戻り値 i32） */
    private fun calls(body: String, times: Int): ByteArray = wat(
        """
        (module
          (type %g (func (param i32 i32) (result i32)))
          (table 1 funcref)
          (tag %e (param i32 i32))
          (tag %t (param i32))
          (elem declare func %g)
          (func %g (type %g) (i32.const 0))
          (func %f (export "f") (result i32)
            unreachable
            ${body.repeat(times)}))
        """.trimIndent(),
    )

    @Test
    fun `呼び出しと分岐とブロックの型は、値の並びの確かめごとに値の数で数える`() {
        val cases = listOf(
            // 引数 2 の pop と戻り値 1 の push
            "(call %g) " to 3,
            "(call_indirect (type %g)) " to 3,
            // call_ref は関数の参照を pop するので、ref.func（関数の型の resolve で 3）で用意する（#1037 の検証のなぞりが、i32 を pop する並びを断るため）
            "(call_ref %g (ref.func %g)) " to 3 + 3,
            // さらに、末尾呼び出しの照合（自分の戻り値 1）と return の pop（自分の戻り値 1）
            "(return_call %g) " to 5,
            "(return_call_indirect (type %g)) " to 5,
            "(return_call_ref %g (ref.func %g)) " to 5 + 3,
            // 自分の戻り値 1 の pop
            "(return) " to 1,
            // 入口で引数 2 の pop・push、end で戻り値 1 の pop・push
            "(drop (block (type %g) unreachable)) " to 6,
            // br のラベルは block なら戻り値、loop なら引数
            "(drop (block (type %g) unreachable (br 0))) " to 7,
            "(drop (loop (type %g) unreachable (br 0))) " to 8,
            // br_table はラベルごとに pop・push、既定のラベルは pop
            "(drop (block (type %g) unreachable (br_table 0 0 0))) " to 11,
            // if は end のほかに else で戻り値の pop と引数の push
            "(drop (if (type %g) (i32.const 1) (then unreachable) (else unreachable))) " to 9,
            // throw はタグの引数の pop、try_table の catch はタグの引数の push とラベルの型（戻り値 1）の pop
            "(throw %e) " to 2,
            // （#1037 の検証のなぞりが通る形にする: try_table の引数はブロックの中の unreachable で用意し、catch のラベルの型（i32）にタグ %t の引数（i32）を合わせる）
            "(drop (block (result i32) unreachable (try_table (type %g) (catch %t 0) unreachable))) " to 10,
            // ref.func は関数の型の resolve（引数と戻り値の数）
            "(drop (ref.func %g)) " to 3,
            // 値の型が i32 のものは比べの重みが 0
            "(drop (block (result i32) unreachable)) (local.set 0 (i32.const 1)) " to 2,
        )
        for ((body, units) in cases) {
            val one = work(calls(body, 1))
            val two = work(calls(body, 2))
            assertEquals(units.toLong(), two - one, body)
        }
    }

    @Test
    fun `関数の入口は引数と戻り値の数で数え、slackを超えた分だけを足す`() {
        fun module(params: Int, functions: Int) = wat(
            """
            (module
              (type %g (func (param ${"i32 ".repeat(params)})))
              ${"(func (type %g)) ".repeat(functions)})
            """.trimIndent(),
        )
        // 関数の入口（引数 40）と本体の終わり（戻り値 0）。slack 16 を超えた 24 ずつ
        val limits = ModuleLimits(maxSignatureValidationWork = 24L * 3)
        assertDoesNotThrow { ModulePrescan.check(module(40, 3), limits, null) }
        assertMessage(rejects(module(40, 4), limits), "関数の型の引数・戻り値とサブタイプの比べの検証の手間", "上限 72")
        // slack 以下の関数の型だけなら、どれだけ並べても数えない（命令も読まない）
        assertDoesNotThrow { ModulePrescan.check(module(16, 1000), ModuleLimits(maxSignatureValidationWork = 0), null) }
    }

    @Test
    fun `戻り値の多いブロックへのbr_tableは、既定の上限で断る`() {
        fun module(results: Int, labels: Int) = wat(
            """
            (module
              (type %r (func (result ${"i32 ".repeat(results)})))
              (func (export "f")
                (block (type %r) unreachable (br_table ${"0 ".repeat(labels)})) ${"drop ".repeat(results)}))
            """.trimIndent(),
        )
        // ラベルごとに 1,000 の pop と push。2 バイトほどで 2,000 の確かめになる
        assertMessage(rejects(module(1000, 1000)), "関数の型の引数・戻り値とサブタイプの比べの検証の手間")
        // 戻り値が slack 以下なら、命令を読まずに通す
        assertDoesNotThrow { ModulePrescan.check(module(8, 50_000), ModuleLimits(maxSignatureValidationWork = 0), null) }
        assertDoesNotThrow { Program.loadMetered(runtime, module(8, 1000), ModuleLimits.DEFAULT) }
    }

    /** 1 つずつのグループの struct の鎖 %a ← %b ← %c ← %s（深さ 3）と [extra] の型。本体は `unreachable` の後に `local.set 0` を [times] 回 */
    private fun localSets(local: String, extra: String, times: Int) = wat(
        """
        (module
          (type %a (sub (struct (field i32) (field i32) (field i32) (field i32))))
          (type %b (sub %a (struct (field i32) (field i32) (field i32) (field i32))))
          (type %c (sub %b (struct (field i32) (field i32) (field i32) (field i32))))
          (type %s (sub %c (struct (field i32) (field i32) (field i32) (field i32))))
          $extra
          (func (export "f") (local $local)
            unreachable
            ${"(local.set 0) ".repeat(times)}))
        """.trimIndent(),
    )

    @Test
    fun `構造で等しい別の型がある具体的な型を期待する値の確かめは、比べの重みを足す`() {
        // %s2 は %s と構造で等しい（別のグループ）。%s を期待する比べは、canonicallyEquivalent で別のグループを構造で比べうる
        val equal = "(type %s2 (sub %c (struct (field i32) (field i32) (field i32) (field i32))))"
        fun diff(local: String) = work(localSets(local, equal, 2)) - work(localSets(local, equal, 1))
        assertEquals(0L, diff("i32"))
        assertTrue(diff("(ref null %s)") > 1, "${diff("(ref null %s)")}")
    }

    @Test
    fun `構造で等しい別の型がない型を期待する値の確かめは、下にある鎖の長さだけを数える（#1118）`() {
        fun diff(local: String) = work(localSets(local, "", 2)) - work(localSets(local, "", 1))
        // %s の下には型がない（比べが成功するのは番号が同じときだけ）
        assertEquals(0L, diff("(ref null %s)"))
        // %a の下には深さ 3 の鎖がある（親を 3 段たどれば届く。4 段で 1）
        assertEquals(1L, diff("(ref null %a)"))
    }

    @Test
    fun `構造で等しい別のグループの型どうしを何度も比べる正しいモジュールは、予算で断る（#1118）`() {
        // 1 つずつのグループの A_k = struct { (ref null A_{k-1}) × 2 } と、同じ形の B_k。B_12 の値を A_12 のローカルに入れるたびに、
        // Endive は canonicallyEquivalent で 2^12 ほどの段を比べる（成功する比べ）
        fun types(name: String) = (0..12).joinToString(" ") { i ->
            val fields = if (i == 0) "(field i32)" else "(field (ref null %$name${i - 1})) ".repeat(2)
            "(type %$name$i (struct $fields))"
        }
        fun module(param: String, times: Int) = wat(
            """
            (module
              ${types("a")} ${types("b")}
              (func (export "f") (param (ref null $param)) (local (ref null %a12))
                ${"(local.set 1 (local.get 0)) ".repeat(times)}))
            """.trimIndent(),
        )
        assertMessage(rejects(module("%b12", 400)), "関数の型の引数・戻り値とサブタイプの比べの検証の手間")
        // 同じ型の値を入れるだけなら、番号が同じなので比べない（B_k があって A_12 に等しい型があっても、比べ 1 回の手間の上限には収まる）
        assertDoesNotThrow { ModulePrescan.check(module("%a12", 1), ModuleLimits.DEFAULT, null) }
        assertDoesNotThrow { Program.load(runtime, module("%b12", 1), ModuleLimits.DEFAULT) }
    }

    @Test
    fun `構造で等しい別の型がない型との食い違いを並べた正しくないモジュールは、検証のなぞりが最初の1回で断る（#1118）`() {
        // %x と %y は構造で等しくない。食い違う比べは手間の見積もりに数えないが、検証のなぞり（#1037）が最初の 1 回で断る
        val wasm = wat(
            """
            (module
              (type %x (struct (field i32)))
              (type %y (struct (field i64)))
              (func (export "f") (param (ref null %y)) (local (ref null %x))
                ${"(local.set 1 (local.get 0)) ".repeat(1000)}))
            """.trimIndent(),
        )
        val e = assertThrows<WasmLoadException> { ModulePrescan.check(wasm, ModuleLimits.DEFAULT, null) }
        assertTrue(e.message!!.startsWith("WASM の検証に通らない: "), e.message)
    }

    @Test
    fun `関数の型のサブタイプの確かめは、引数を反変で比べるので、子の引数の型の重みで数える（#1118）`() {
        // %x は構造で等しい別の型 %x2 がある（比べに手間がかかる）。%leaf は %x の子で、構造で等しい別の型も下の型もない（重み 0）。
        // F1 <: F0 の確かめは、typeMatches(親の引数 %leaf, 子の引数 %x) の向きなので、期待する型は子の引数 %x
        val wasm = wat(
            """
            (module
              (type %x (sub (struct (field i32) (field i32) (field i32) (field i32))))
              (type %x2 (sub (struct (field i32) (field i32) (field i32) (field i32))))
              (type %leaf (sub %x (struct (field i32) (field i32) (field i32) (field i32) (field i32))))
              (type %f0 (sub (func (param (ref null %leaf)))))
              (type %f1 (sub %f0 (func (param (ref null %x))))))
            """.trimIndent(),
        )
        val costs = costsOf(wasm)
        val x = costs.compareUnits(0)
        assertTrue(x > 0, "$x")
        assertEquals(0L, costs.compareUnits(2))
        val checks = ArrayList<Long>()
        costs.forEachSubtypeCheck { checks.add(it) }
        // %leaf <: %x（要素は i32 だけで 0）と %f1 <: %f0（子の引数 %x の重み）
        assertEquals(listOf(0L, x), checks)
    }

    @Test
    fun `struct・arrayのサブタイプの確かめは、要素を親と子の重みの大きい方で数える（#1118）`() {
        // %x は構造で等しい別の型 %x2 があり（重みが正）、%leaf は %x の子で重み 0。
        // 子の要素の型の方が重い（%sc・%ac）: 可変の要素は両向きで比べうるので、子の要素 %x の重みで数える（親の %leaf の 0 ではない）。
        // 親の要素の型の方が重い（%sc2・%ac2）: 親の要素 %x の重みで数える
        val wasm = wat(
            """
            (module
              (type %x (sub (struct (field i32) (field i32) (field i32) (field i32))))
              (type %x2 (sub (struct (field i32) (field i32) (field i32) (field i32))))
              (type %leaf (sub %x (struct (field i32) (field i32) (field i32) (field i32) (field i32))))
              (type %sp (sub (struct (field (mut (ref null %leaf))))))
              (type %sc (sub %sp (struct (field (mut (ref null %x))))))
              (type %ap (sub (array (mut (ref null %leaf)))))
              (type %ac (sub %ap (array (mut (ref null %x)))))
              (type %sp2 (sub (struct (field (ref null %x)))))
              (type %sc2 (sub %sp2 (struct (field (ref null %leaf)))))
              (type %ap2 (sub (array (ref null %x))))
              (type %ac2 (sub %ap2 (array (ref null %leaf)))))
            """.trimIndent(),
        )
        val costs = costsOf(wasm)
        val x = costs.compareUnits(0)
        assertTrue(x > 0, "$x")
        assertEquals(0L, costs.compareUnits(2))
        val checks = ArrayList<Long>()
        costs.forEachSubtypeCheck { checks.add(it) }
        // %leaf <: %x（要素は i32 だけで 0）、%sc <: %sp・%ac <: %ap（子の要素 %x）、%sc2 <: %sp2・%ac2 <: %ap2（親の要素 %x）
        assertEquals(listOf(0L, x, x, x, x), checks)
    }

    /** 既定の slack のまま、[wasm] の検証の手間を、断られない最小の予算として求める */
    private fun workAtDefaultSlack(wasm: ByteArray): Long {
        var lo = 0L
        val top = 1L shl 40
        var hi = top
        while (lo < hi) {
            val mid = (lo + hi) / 2
            val ok = try {
                ModulePrescan.check(wasm, ModuleLimits(maxSignatureValidationWork = mid), null)
                true
            } catch (e: WasmLoadException) {
                false
            }
            if (ok) hi = mid else lo = mid + 1
        }
        assertTrue(lo < top, "ほかの理由で断られる")
        return lo
    }

    /** [ModulePrescan] の手間の確かめと同じに、Endive が読んだ型の表と同値類から作る */
    private fun costsOf(wasm: ByteArray): TypeCosts {
        val types = Parser.builder().withValidation(false).build().parse { ByteArrayInputStream(wasm) }.typeSection()
        return TypeCosts.compute(TypeShape.of(types), ModuleLimits.DEFAULT, TypeClasses.uniqueTypes(types))
    }

    /** slack を超えた分（超えなければ 0） */
    private fun overSlack(n: Long): Long = maxOf(0L, n - ModuleLimits.DEFAULT.signatureValidationSlack)

    /**
     * 1 つの rec グループに、深さ 48 の鎖 %t0..%t48（[kind] は `struct` か `func`）と [extra] の型を置く（構造で等しい別の型がないので、
     * 比べ 1 回の手間は、期待する型の下にある鎖の長さ。%t0 なら 48）。
     * 本体は `unreachable` の後に [body] を [times] 回
     */
    private fun recChain(kind: String, extra: String, body: String, times: Int): ByteArray {
        val chain = (0..48).joinToString(" ") { if (it == 0) "(type %t0 (sub ($kind)))" else "(type %t$it (sub %t${it - 1} ($kind)))" }
        return wat("(module (rec $chain $extra) (func (export \"f\") unreachable ${body.repeat(times)}))")
    }

    @Test
    fun `値1つの比べの重みがslack以下でも、1命令で比べる値の合計がslackを超えた分を数える`() {
        // %big と %arr も深さ 48 の鎖の先頭にする（構造で等しい別の型がなく、下に鎖があるので、比べの重みが %t0 と同じ 48 段になる。
        // 下に型がないと 0 で、参照のオペランドと要素の比べを合わせて数える確かめが「0 == 0」になる）
        val bigFields = "(field (mut (ref null %t0))) ".repeat(20)
        val bigs = (0..48).joinToString(" ") { if (it == 0) "(type %big (sub (struct $bigFields)))" else "(type %big$it (sub %big${if (it == 1) "" else (it - 1)} (struct $bigFields)))" }
        val arrs = (0..48).joinToString(" ") { if (it == 0) "(type %arr (sub (array (mut (ref null %t0)))))" else "(type %arr$it (sub %arr${if (it == 1) "" else (it - 1)} (array (mut (ref null %t0)))))" }
        val extra = "$bigs $arrs"
        val costs = costsOf(recChain("struct", extra, "", 1))
        val slack = ModuleLimits.DEFAULT.signatureValidationSlack.toLong()
        val cu = costs.compareUnits(0)
        val big = costs.compareUnits(49)
        val arr = costs.compareUnits(49 + 49)
        // 値 1 つの重みは slack 以下（値 1 つだけを比べる命令は数えない）だが、2 つ合わせると slack を超える
        assertTrue(costs.maxValueWeight <= slack, "${costs.maxValueWeight}")
        assertTrue(2 * cu > slack, "$cu")
        assertTrue(big == cu && arr == cu, "big=$big arr=$arr cu=$cu")
        val cases = listOf(
            // フィールド 20 個の比べ
            "(drop (struct.new %big)) " to overSlack(20 * cu),
            // 要素 20 個の比べ
            "(drop (array.new_fixed %arr 20)) " to overSlack(20 * cu),
            // 参照のオペランドとフィールドの比べ
            "(struct.set %big 0) " to overSlack(big + cu),
            // 参照のオペランドと要素の比べ
            "(array.set %arr) " to overSlack(arr + cu),
            "(drop (array.new %arr)) " to overSlack(arr + cu),
            "(array.fill %arr) " to overSlack(arr + cu),
            // 参照のオペランド 2 つと要素の比べ
            "(array.copy %arr %arr) " to overSlack(2 * arr + cu),
            // 2 つの値の比べ
            "(drop (select (result (ref null %t0)))) " to overSlack(2 * cu),
            // ラベルの pop・push（値 1 つずつで slack 以下）と、rt2 <: rt1 の照合と rt1 の pop
            "(drop (block (result (ref null %t0)) unreachable (br_on_cast 0 (ref null %t0) (ref null %t0)))) " to overSlack(2 * cu),
            // 値 1 つだけを比べる命令は数えない
            "(drop (struct.get %big 0)) " to 0L,
        )
        for ((body, units) in cases) {
            val one = workAtDefaultSlack(recChain("struct", extra, body, 1))
            val two = workAtDefaultSlack(recChain("struct", extra, body, 2))
            assertEquals(units, two - one, body)
        }
    }

    @Test
    fun `GCの型がなくても、値2つを比べる命令の合計がslackを超えるなら、命令を読む`() {
        // 関数の型だけの鎖（GC の型（struct・array）はない）。値 1 つの重みも関数の型も slack 以下だが、型つき select と br_on_cast は 2 つ比べる
        val costs = costsOf(recChain("func", "", "", 1))
        val slack = ModuleLimits.DEFAULT.signatureValidationSlack.toLong()
        val cu = costs.compareUnits(0)
        assertTrue(costs.maxValueWeight <= slack && costs.maxSignatureWeight <= slack && 2 * cu > slack, "$cu")
        val cases = listOf(
            "(drop (select (result (ref null %t0)))) " to 2 * cu - slack,
            "(drop (block (result (ref null %t0)) unreachable (br_on_cast 0 (ref null %t0) (ref null %t0)))) " to 2 * cu - slack,
        )
        for ((body, units) in cases) {
            val one = workAtDefaultSlack(recChain("func", "", body, 1))
            val two = workAtDefaultSlack(recChain("func", "", body, 2))
            assertEquals(units, two - one, body)
            // 予算 0 なら断る（早道で命令を読まずに通さない）
            assertMessage(rejects(recChain("func", "", body, 1), ModuleLimits(maxSignatureValidationWork = 0)), "関数の型の引数・戻り値とサブタイプの比べの検証の手間")
        }
    }

    /** 同梱の lua.wasm と標準 OS（`image:os`）のコマンド */
    private fun bundled(): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        out["lua.wasm"] = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")).use { it.readBytes() }
        val zip = requireNotNull(javaClass.getResourceAsStream("${ImageFileSystem.RESOURCE_DIR}/os.zip")) { "os.zip がリソースにない" }
        ZipInputStream(zip).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val bytes = z.readBytes()
                if (!e.isDirectory && bytes.size >= 8 && bytes[0] == 0.toByte() && bytes[1] == 0x61.toByte() && bytes[4] == 1.toByte()) out[e.name] = bytes
            }
        }
        return out
    }

    /** 時計を呼んだ回数（命令を読むと、parse の後と数え終わった後の確かめが増える） */
    private fun clockCalls(wasm: ByteArray, limits: ModuleLimits): Int {
        var calls = 0
        ModulePrescan.check(wasm, limits, LoadDeadline(1_000_000_000_000L, cpuClock = { calls++; 0L }))
        return calls
    }

    @Test
    fun `同梱のlua_wasmと標準OSのコマンドは、命令を読まない早道を通る`() {
        val modules = bundled()
        assertTrue(modules.size > 10, "${modules.keys}")
        val noScan = ModuleLimits(signatureValidationSlack = Int.MAX_VALUE)
        for ((name, wasm) in modules) {
            assertEquals(clockCalls(wasm, noScan), clockCalls(wasm, ModuleLimits.DEFAULT), name)
        }
    }
}
