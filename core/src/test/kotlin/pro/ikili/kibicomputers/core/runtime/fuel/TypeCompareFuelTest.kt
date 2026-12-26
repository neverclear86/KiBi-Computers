package pro.ikili.kibicomputers.core.runtime.fuel

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.validation.EquivalenceWork
import pro.ikili.kibicomputers.core.runtime.validation.ModuleLimits
import pro.ikili.kibicomputers.core.runtime.validation.TypeCosts
import pro.ikili.kibicomputers.core.runtime.validation.TypeShape
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.engine.endive.wasm.Parser
import pro.ikili.kibicomputers.engine.endive.wasm.types.CompType
import pro.ikili.kibicomputers.engine.endive.wasm.types.OpCode
import pro.ikili.kibicomputers.engine.endive.wasm.types.RecType
import pro.ikili.kibicomputers.engine.endive.wasm.types.StructType
import pro.ikili.kibicomputers.engine.endive.wasm.types.SubType
import pro.ikili.kibicomputers.engine.endive.wasm.types.TypeSection
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/**
 * 具体的な型と比べる命令（`ref.test`・`ref.cast`・`br_on_cast*`・`call_indirect`・`return_call_indirect`）の燃料（#1114。[TypeComparePlan]）。
 * 比べの段の数（[TypeCosts.compareSteps]）のうち slack を超えた分を、命令の重みに足す。
 */
class TypeCompareFuelTest {
    private fun wat(source: String): ByteArray = WitTool.wat(source.replace('%', '$'))

    private fun fields(n: Int) = "(field i32) ".repeat(n)

    private fun parse(wasm: ByteArray) = Parser.builder().withValidation(false).build().parse { ByteArrayInputStream(wasm) }

    /** 期待どおりの足す燃料: 段の数 [steps] のうち slack を超えた分 × 1 段の燃料 */
    private fun expected(steps: Long): Long = maxOf(0L, steps - FuelCosts.TYPE_COMPARE_SLACK) * FuelCosts.TYPE_COMPARE_STEP

    /**
     * 同じ形（種類・フィールドの数）で別のグループの struct %a・%b（フィールド [n] 個。%a の最後だけ i64 なので、比べは最後のフィールドで食い違う）と、
     * 同じ形の関数の型 %f1・%f2（引数 i32 が [params] 個）。比べの段の数は、どれも 1 + 要素の数（鎖はない）
     */
    private fun module(n: Int, params: Int, body: String) = wat(
        """
        (module
          (type %a (struct ${fields(n - 1)} (field i64)))
          (type %b (struct ${fields(n)}))
          (type %f1 (func (param ${"i32 ".repeat(params)})))
          (type %f2 (func (param ${"i32 ".repeat(params)})))
          (table 1 funcref)
          (elem (i32.const 0) func %g)
          (func %g (type %f2))
          (func (export "f") (result i32) (local %v (ref null %b)) $body (i32.const 0)))
        """.trimIndent(),
    )

    private val bodies = mapOf(
        OpCode.REF_TEST to "(drop (ref.test (ref %a) (local.get %v)))",
        OpCode.REF_TEST_NULL to "(drop (ref.test (ref null %a) (local.get %v)))",
        OpCode.CAST_TEST to "(drop (ref.cast (ref %a) (local.get %v)))",
        OpCode.CAST_TEST_NULL to "(drop (ref.cast (ref null %a) (local.get %v)))",
        OpCode.BR_ON_CAST to "(drop (block (result anyref) (drop (br_on_cast 0 anyref (ref null %a) (local.get %v))) (ref.null any)))",
        OpCode.BR_ON_CAST_FAIL to "(drop (block (result anyref) (drop (br_on_cast_fail 0 anyref (ref null %a) (local.get %v))) (ref.null any)))",
    )

    private fun extraOf(wasm: ByteArray, op: OpCode): Long {
        val m = parse(wasm)
        val plan = TypeComparePlan(m)
        val fns = m.codeSection().functionBodies()
        return fns.flatMap { it.instructions() }.filter { it.opcode() == op }.sumOf { plan.staticFuel(it) }
    }

    @Test
    fun `具体的な型との比べの段の数がslackを超えた分を、命令の重みに足す`() {
        val n = 1000
        val steps = TypeCosts.compute(TypeShape.of(parse(module(n, 1, "")).typeSection()), ModuleLimits.DEFAULT).compareSteps(0)
        assertEquals(n + 1L, steps)
        for ((op, body) in bodies) {
            assertEquals(expected(steps), extraOf(module(n, 1, body), op), "$op")
        }
        // call_indirect と return_call_indirect は、即値の関数の型との比べ（引数 200 個の関数の型: 段の数 201）
        val call = module(4, 200, "(call_indirect (type %f1) ${"(i32.const 0) ".repeat(200)}(i32.const 0))")
        assertEquals(expected(201), extraOf(call, OpCode.CALL_INDIRECT))
        val tail = wat(
            """
            (module
              (type %f1 (func (param ${"i32 ".repeat(200)})))
              (type %f2 (func (param ${"i32 ".repeat(200)})))
              (table 1 funcref)
              (func (export "f") (return_call_indirect (type %f1) ${"(i32.const 0) ".repeat(200)}(i32.const 0))))
            """.trimIndent(),
        )
        assertEquals(expected(201), extraOf(tail, OpCode.RETURN_CALL_INDIRECT))
    }

    @Test
    fun `抽象の型との比べと、slack以下の型は足さない`() {
        val small = module(10, 4, bodies.getValue(OpCode.REF_TEST))
        assertEquals(0L, extraOf(small, OpCode.REF_TEST))
        assertFalse(TypeComparePlan(parse(small)).active)
        val abstract = module(1000, 1, "(drop (ref.test (ref struct) (local.get %v)))")
        assertEquals(0L, extraOf(abstract, OpCode.REF_TEST))
    }

    /** 別々のグループの struct %a（[a] のフィールド）と %b（[b] のフィールド。どちらも [n] 個）を置き、%a で `ref.test` するモジュール */
    private fun pair(a: String, b: String, n: Int, head: String = "") = wat(
        """
        (module
          $head
          (type %a ${a.replace("F", "(field ${"i32 ".repeat(n)})")})
          (type %b ${b.replace("F", "(field ${"i32 ".repeat(n)})")})
          (func (export "f") (param anyref) (result i32) (ref.test (ref %a) (local.get 0))))
        """.trimIndent(),
    )

    @Test
    fun `構造で等しくなりえない相手との比べは、食い違う字句で止まるものとして数え、足さない`() {
        val n = 1000
        val cases = mapOf(
            // 位置 0 の最初の要素で食い違う（種類と要素の数は同じなので、cmp は全部の要素を数える）
            "最初の要素" to pair("(struct (field i64) F)", "(struct (field i32) F)", n),
            // 可変か
            "可変か" to pair("(struct (field (mut i32)) F)", "(struct (field i32) F)", n),
            // packed の種類
            "packed" to pair("(struct (field i8) F)", "(struct (field i16) F)", n),
            // isFinal（位置 0 の頭で食い違う）
            "isFinal" to pair("(sub (struct F))", "(struct F)", n),
            // 参照先の同値類（%x と %y は別の形）
            "参照先" to pair("(struct (field (ref null %x)) F)", "(struct (field (ref null %y)) F)", n, "(type %x (struct (field i32))) (type %y (struct (field i64)))"),
        )
        for ((name, wasm) in cases) {
            val shape = TypeShape.of(parse(wasm).typeSection())
            val a = shape.count - 2
            val cmp = TypeCosts.bounded(shape, FuelCosts.TYPE_COMPARE_MAX_STEPS).compareSteps(a)
            assertTrue(cmp > n, "$name: cmp は形（種類・要素の数）だけで相手と見るので、全部の要素を数える: $cmp")
            val plan = TypeComparePlan(parse(wasm))
            assertTrue(plan.compareSteps(a) <= 3, "$name: ${plan.compareSteps(a)}")
            assertEquals(0L, extraOf(wasm, OpCode.REF_TEST), name)
            assertFalse(plan.active, name)
        }
        // 最後の要素だけ違う相手（[module]）は、今までどおり全部の要素を数える
        val last = module(n, 1, bodies.getValue(OpCode.REF_TEST))
        assertEquals(n + 1L, TypeComparePlan(parse(last)).compareSteps(0))
        // 参照先が構造で等しい双子なら、参照先の比べも数える（参照先 %x・%y はフィールド n 個の双子。%a・%b の比べは参照先の比べを含む）
        val twins = pair(
            "(struct (field (ref null %x)) (field i64))",
            "(struct (field (ref null %y)) (field i32))",
            0,
            "(type %x (struct (field ${"i32 ".repeat(n)}))) (type %y (struct (field ${"i32 ".repeat(n)})))",
        )
        assertTrue(TypeComparePlan(parse(twins)).compareSteps(2) > n, "${TypeComparePlan(parse(twins)).compareSteps(2)}")
        assertArrayEquals(FuelInjector.inject(twins).bytes, FuelInjector.inject(twins).bytes)
    }

    @Test
    fun `実行すると、比べる命令の燃料が足した分だけ増える`() {
        val n = 1000
        fun body(times: Int) = "(drop (ref.test (ref %a) (local.get %v))) ".repeat(times)
        for (runtime in listOf(EndiveRuntime(), EndiveRuntime(compile = false))) {
            fun used(times: Int): Long {
                val module = runtime.load(FuelInjector.inject(module(n, 1, body(times))).bytes)
                module.instantiate(WasmInstanceConfig.builder().fuel(1L shl 40, null).tableLimit(Int.MAX_VALUE, null).build()).use { inst ->
                    val before = inst.fuel
                    inst.call("f")
                    return before - inst.fuel
                }
            }
            // ref.test 1 つは local.get・ref.test・drop の 3 命令と、足す分
            assertEquals(3 + expected(n + 1L), used(2) - used(1))
        }
    }

    @Test
    fun `段の数は構造の確認の上限で断らずに、決まった上限で止め、挿入は決定的`() {
        // A_k = struct { (ref A_{k-1}) × 2 } と、構造で等しい双子 B_k を 1 つずつのグループに置く（A_40 と B_40 の比べは 2^40 段）。
        // 構造の確認は断るが、挿入の計算は断らずに上限で止める。字句で細かくしても、双子の参照の再帰は細かくならない（#1160）
        val types = (0..40).joinToString(" ") { i ->
            listOf("a", "b").joinToString(" ") { x ->
                "(type %$x$i (struct ${if (i == 0) "(field i32)" else "(field (ref null %$x${i - 1})) ".repeat(2)}))"
            }
        }
        val wasm = wat("(module $types (func (export \"f\") (param anyref) (result i32) (ref.test (ref %a40) (local.get 0))))")
        val shape = TypeShape.of(parse(wasm).typeSection())
        assertThrows<WasmLoadException> { TypeCosts.compute(shape, ModuleLimits.DEFAULT) }
        assertEquals(FuelCosts.TYPE_COMPARE_MAX_STEPS, TypeCosts.bounded(shape, FuelCosts.TYPE_COMPARE_MAX_STEPS).compareSteps(80))
        assertEquals(FuelCosts.TYPE_COMPARE_MAX_STEPS, TypeComparePlan(parse(wasm)).compareSteps(80))
        assertEquals(expected(FuelCosts.TYPE_COMPARE_MAX_STEPS), extraOf(wasm, OpCode.REF_TEST))
        assertArrayEquals(FuelInjector.inject(wasm).bytes, FuelInjector.inject(wasm).bytes)
    }

    @Test
    fun `相手のいない関数の型でも、引数と戻り値の数がslackを超えれば、その数で足す`() {
        // 関数の型 %f は、同じ形の相手がいない（cmp は鎖の深さだけ）。足す分は、cmp ではなく引数 + 戻り値の数で決まる（別のインスタンスの関数との FunctionType.matches）
        val call = wat(
            """
            (module
              (type %f (func (param ${"i32 ".repeat(200)})))
              (table 1 funcref)
              (func (export "f") (call_indirect (type %f) ${"(i32.const 0) ".repeat(200)}(i32.const 0))))
            """.trimIndent(),
        )
        val costs = TypeCosts.bounded(TypeShape.of(parse(call).typeSection(), strict = false), FuelCosts.TYPE_COMPARE_MAX_STEPS)
        assertTrue(costs.compareSteps(0) <= FuelCosts.TYPE_COMPARE_SLACK, "相手がいないので cmp は slack 以下: ${costs.compareSteps(0)}")
        assertTrue(expected(200) > 0)
        assertEquals(expected(200), extraOf(call, OpCode.CALL_INDIRECT))
        // 引数 100 個 + 戻り値 50 個 = 150
        val args = (0 until 100).joinToString(" ") { "(local.get $it)" }
        val tail = wat(
            """
            (module
              (type %f (func (param ${"i32 ".repeat(100)}) (result ${"i32 ".repeat(50)})))
              (table 1 funcref)
              (func (export "f") (type %f) (return_call_indirect (type %f) $args (i32.const 0))))
            """.trimIndent(),
        )
        assertTrue(expected(150) > 0)
        assertEquals(expected(150), extraOf(tail, OpCode.RETURN_CALL_INDIRECT))
    }

    @Test
    fun `鎖が深すぎる型でも、挿入は断らずに数える`() {
        // 鎖の深さ 99（構造の確認の上限は 63）。上限なしの挿入は、鎖をそのまま数える（maxSubtypeDepth に Int.MAX_VALUE を渡す経路）
        val types = (0..99).joinToString(" ") { i -> if (i == 0) "(type %t0 (sub (struct)))" else "(type %t$i (sub %t${i - 1} (struct)))" }
        val wasm = wat("(module $types (func (export \"f\") (param anyref) (result i32) (ref.test (ref %t99) (local.get 0))))")
        val shape = TypeShape.of(parse(wasm).typeSection())
        assertThrows<WasmLoadException> { TypeCosts.compute(shape, ModuleLimits.DEFAULT) }
        // 親の参照の再帰（t_i と t_j は、親どうしを比べ直す）は鎖ごとに数える。字句で細かくした値（#1160）も、cmp を超えない
        val steps = TypeComparePlan(parse(wasm)).compareSteps(99)
        assertTrue(steps >= 99 + 100 * 99, "$steps")
        assertTrue(steps <= TypeCosts.bounded(shape, FuelCosts.TYPE_COMPARE_MAX_STEPS).compareSteps(99), "$steps")
        assertTrue(expected(steps) > 0)
        assertEquals(expected(steps), extraOf(wasm, OpCode.REF_TEST))
    }

    @Test
    fun `親が2つの型と前にない親は、構造の確認は断るが、挿入の計算は断らない`() {
        fun struct(vararg supers: Int) = SubType.builder()
            .withTypeIdx(supers)
            .withCompType(CompType.builder().withStructType(StructType.builder().build()).build())
            .withFinal(false)
            .build()
        fun rec(vararg subs: SubType) = RecType.builder().withSubTypes(arrayOf(*subs)).build()
        val section = TypeSection.builder()
            .addRecType(rec(struct())) // 0: 親なし
            .addRecType(rec(struct(0, 0))) // 1: 親が 2 つ
            .addRecType(rec(struct(2))) // 2: 自分自身が親（前にない）
            .addRecType(rec(struct(9))) // 3: 後ろの型が親（前にない）
            .addRecType(rec(struct(1), struct(5))) // 4・5: 親が 2 つの型の子と、同じグループの前向きの親
            .build()
        assertThrows<WasmLoadException> { TypeShape.of(section) }
        val shape = TypeShape.of(section, strict = false)
        assertThrows<WasmLoadException> { TypeCosts.compute(shape, ModuleLimits.DEFAULT) }
        val costs = TypeCosts.bounded(shape, FuelCosts.TYPE_COMPARE_MAX_STEPS)
        assertEquals(6, costs.count)
        for (t in 0 until costs.count) assertTrue(costs.compareSteps(t) in 0..FuelCosts.TYPE_COMPARE_MAX_STEPS, "type $t: ${costs.compareSteps(t)}")
    }

    @Test
    fun `形の分からない型は、構造の確認は断るが、挿入の計算は要素のないstructと数える`() {
        // 合成の型（func・struct・array）を持たない SubType。Endive の builder では作れる
        val unknown = SubType.builder().withTypeIdx(intArrayOf()).withFinal(false).build()
        val child = SubType.builder()
            .withTypeIdx(intArrayOf(0))
            .withCompType(CompType.builder().withStructType(StructType.builder().build()).build())
            .withFinal(false)
            .build()
        val section = TypeSection.builder()
            .addRecType(RecType.builder().withSubTypes(arrayOf(unknown)).build()) // 0: 形の分からない型
            .addRecType(RecType.builder().withSubTypes(arrayOf(child)).build()) // 1: 0 の子
            .build()
        assertThrows<WasmLoadException> { TypeShape.of(section) }
        val shape = TypeShape.of(section, strict = false)
        assertEquals(2, shape.count)
        assertEquals(0, shape.elemsOf(0))
        val costs = TypeCosts.bounded(shape, FuelCosts.TYPE_COMPARE_MAX_STEPS)
        assertTrue(costs.isStruct(0), "形の分からない型は struct と数える")
        assertFalse(costs.isFunc(0))
        assertEquals(0, costs.paramCount(0) + costs.resultCount(0))
        for (t in 0 until costs.count) assertTrue(costs.compareSteps(t) in 0..FuelCosts.TYPE_COMPARE_SLACK, "type $t: ${costs.compareSteps(t)}")
        // 成功の上界も使わず cmp のまま（TypeClasses は形の分からない型を struct と読まないので、食い違う）
        assertTrue(shape.irregular)
        val unique = TypeCosts.bounded(shape, FuelCosts.TYPE_COMPARE_MAX_STEPS, BooleanArray(shape.count) { true })
        for (t in 0 until unique.count) assertEquals(costs.compareSteps(t), unique.successSteps(t), "type $t")
    }

    private fun leb(v: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var x = v
        do {
            var b = x and 0x7F
            x = x ushr 7
            if (x != 0) b = b or 0x80
            out.write(b)
        } while (x != 0)
        return out.toByteArray()
    }

    /**
     * 型の節だけのバイト列。型 0・1 はフィールド [n] 個の別のグループの struct（0 は最初のフィールドだけ i64。比べは最初で食い違う）、
     * 型 2 は [supers] を親に持つ要素のない struct（検証を通らない形も、読み込みは通る）
     */
    private fun irregularModule(n: Int, vararg supers: Int): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        body.write(leb(3))
        body.write(0x5F)
        body.write(leb(n))
        body.write(0x7E)
        body.write(0x00)
        repeat(n - 1) {
            body.write(0x7F)
            body.write(0x00)
        }
        body.write(0x5F)
        body.write(leb(n))
        repeat(n) {
            body.write(0x7F)
            body.write(0x00)
        }
        body.write(0x50)
        body.write(leb(supers.size))
        supers.forEach { body.write(leb(it)) }
        body.write(0x5F)
        body.write(0x00)
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
        out.write(0x01)
        out.write(leb(body.size()))
        out.write(body.toByteArray())
        return out.toByteArray()
    }

    @Test
    fun `親が2つの型と前にない親があるモジュールは、字句も成功の上界も使わず、cmpのまま数える`() {
        val n = 1000
        val cases = mapOf("親が2つ" to irregularModule(n, 0, 1), "前にない親" to irregularModule(n, 5))
        for ((name, wasm) in cases) {
            val shape = TypeShape.of(parse(wasm).typeSection(), strict = false)
            assertTrue(shape.irregular, name)
            val costs = TypeCosts.bounded(shape, FuelCosts.TYPE_COMPARE_MAX_STEPS, BooleanArray(shape.count) { true })
            val plan = TypeComparePlan(parse(wasm))
            // 型 0 は最初の要素で食い違う相手なので、字句を使えば数段で済む。使わないので cmp（全部の要素）のまま
            assertTrue(costs.compareSteps(0) > n, "$name: ${costs.compareSteps(0)}")
            for (t in 0 until shape.count) {
                assertEquals(costs.compareSteps(t), plan.compareSteps(t), "$name: 燃料の段の数 type $t")
                assertEquals(costs.compareSteps(t), costs.successSteps(t), "$name: 成功の上界 type $t")
            }
        }
        // 親が正しい（前にある親が 1 つ）モジュールは、字句を使って数段で済む（対照）
        val regular = irregularModule(n, 0)
        assertFalse(TypeShape.of(parse(regular).typeSection(), strict = false).irregular)
        assertTrue(TypeComparePlan(parse(regular)).compareSteps(0) < 10, "${TypeComparePlan(parse(regular)).compareSteps(0)}")
    }

    /**
     * 型の節だけのバイト列。型 0 は最初のフィールドだけ i64 の、型 1 から [count] - 1 はフィールドが全部 i32 の、フィールド [n] 個の struct
     * （どれも別のグループ。型 0 の比べは最初で食い違う）。[bad] なら、最後に、グループの外の後ろの型を指す参照 1 つの
     * struct（型 [count]）と、その参照先の要素のない struct（型 [count] + 1）を足す（検証を通らない形も、読み込みは通る。
     * [TypeShape.irregular] にはならない）
     */
    private fun twinsModule(n: Int, count: Int, bad: Boolean = false): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        body.write(leb(count + if (bad) 2 else 0))
        for (t in 0 until count) {
            body.write(0x5F)
            body.write(leb(n))
            for (i in 0 until n) {
                body.write(if (t == 0 && i == 0) 0x7E else 0x7F)
                body.write(0x00)
            }
        }
        if (bad) {
            body.write(0x5F)
            body.write(leb(1))
            body.write(0x63) // ref null
            body.write(count + 1) // 次の（最後の）型。後ろの型への参照は、読み込みは通る（1 バイトの s33。64 未満）
            body.write(0x00)
            body.write(0x5F) // 参照される、要素のない struct
            body.write(leb(0))
        }
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00))
        out.write(0x01)
        out.write(leb(body.size()))
        out.write(body.toByteArray())
        return out.toByteArray()
    }

    @Test
    fun `字句が上限を超える表は、字句を使わず、cmpのまま数える`() {
        val n = 8000
        val over = FuelCosts.TYPE_COMPARE_MAX_TOKENS / n + 2 // 字句の数 over × n が上限を超える
        val big = parse(twinsModule(n, over))
        val bigCosts = TypeCosts.bounded(TypeShape.of(big.typeSection(), strict = false), FuelCosts.TYPE_COMPARE_MAX_STEPS)
        assertTrue(EquivalenceWork(big.typeSection(), bigCosts, FuelCosts.TYPE_COMPARE_MAX_TOKENS, FuelCosts.TYPE_COMPARE_MAX_STEPS).overflow)
        val plan = TypeComparePlan(big)
        // 型 0 は最初の要素で食い違う相手なので、字句を使えば数段で済む。使わないので cmp（全部の要素）のまま
        assertTrue(bigCosts.compareSteps(0) > n, "${bigCosts.compareSteps(0)}")
        for (t in 0 until bigCosts.count) assertEquals(bigCosts.compareSteps(t), plan.compareSteps(t), "type $t")
        // 対照: 字句が上限に収まる同じ形の表は、字句を使って数段で済む
        assertTrue(TypeComparePlan(parse(twinsModule(n, 3))).compareSteps(0) < 10)
    }

    @Test
    fun `同値類を作れない表（グループの外の後ろを指す参照）は、字句を使わず、cmpのまま数える`() {
        val n = 8000
        val wasm = twinsModule(n, 3, bad = true)
        val module = parse(wasm)
        val shape = TypeShape.of(module.typeSection(), strict = false)
        assertFalse(shape.irregular)
        val costs = TypeCosts.bounded(shape, FuelCosts.TYPE_COMPARE_MAX_STEPS)
        val work = EquivalenceWork(module.typeSection(), costs, FuelCosts.TYPE_COMPARE_MAX_TOKENS, FuelCosts.TYPE_COMPARE_MAX_STEPS)
        assertFalse(work.usable)
        assertEquals(null, work.rep)
        val plan = TypeComparePlan(module)
        assertTrue(costs.compareSteps(0) > n, "${costs.compareSteps(0)}")
        for (t in 0 until costs.count) assertEquals(costs.compareSteps(t), plan.compareSteps(t), "type $t")
        // 対照: 後ろを指す参照がなければ、字句を使って数段で済む
        assertTrue(TypeComparePlan(parse(twinsModule(n, 3))).compareSteps(0) < 10)
    }

    /**
     * 別のインスタンスのテーブルの関数を `call_indirect` で呼ぶ形（#1154）。2 つのモジュールは、別々の rec グループに同じ形の struct の双子
     * %a・%b（フィールド [n] 個）を置く。テーブルを export する側の関数 %g は、引数（[results] なら戻り値）が `(ref null %b)` × [k] 個の型で、
     * import する側は `(ref null %a)` × [k] 個の型で呼ぶ。%a と %b は同じ形なので仕様どおり通る呼び出しで、要素ごとに双子の構造を全部比べる
     */
    private fun crossPair(n: Int, k: Int, results: Boolean): Pair<ByteArray, ByteArray> {
        val twins = "(rec (type %a (struct ${fields(n)}))) (rec (type %b (struct ${fields(n)})))"
        fun sig(t: String) = if (results) "(result ${"(ref null $t) ".repeat(k)})" else "(param ${"(ref null $t) ".repeat(k)})"
        val exporter = wat(
            """
            (module $twins
              (type %fb (func ${sig("%b")}))
              (table (export "t") 1 funcref)
              (elem (i32.const 0) func %g)
              (func %g (type %fb) (local %v (ref null %b)) ${if (results) "(local.get %v) ".repeat(k) else ""}))
            """.trimIndent(),
        )
        val call = if (results) {
            "(call_indirect %t (type %fa) (i32.const 0)) ${"(drop) ".repeat(k)}"
        } else {
            "(call_indirect %t (type %fa) ${"(local.get %v) ".repeat(k)}(i32.const 0))"
        }
        val importer = wat(
            """
            (module $twins
              (type %fa (func ${sig("%a")}))
              (import "env" "t" (table %t 1 funcref))
              (func (export "f") (param %times i32) (local %v (ref null %a))
                (loop %l
                  $call
                  (br_if %l (local.tee %times (i32.sub (local.get %times) (i32.const 1)))))))
            """.trimIndent(),
        )
        return exporter to importer
    }

    @Test
    fun `別のインスタンスの関数をcall_indirectで呼ぶと、具体的な型の要素ごとに比べの上限を足す`() {
        // 直す前（#1154）は、どちらの向き・ランタイムでも 1 回の燃料が 179（足す分は (100 − 64) × 2 だけ）で、1 回に約 0.5 ms かかった
        val n = 2000
        val k = 100
        for (results in listOf(false, true)) {
            val (exporter, importer) = crossPair(n, k, results)
            val perCall = expected(k * FuelCosts.TYPE_COMPARE_MAX_STEPS)
            assertEquals(perCall, extraOf(importer, OpCode.CALL_INDIRECT))
            for ((name, runtime) in listOf("compile" to EndiveRuntime(), "interpret" to EndiveRuntime(compile = false))) {
                runtime.load(exporter).instantiate(WasmInstanceConfig.builder().build()).use { e ->
                    val module = runtime.load(FuelInjector.inject(importer).bytes)
                    val b = WasmInstanceConfig.builder().fuel(1L shl 50, null).tableLimit(Int.MAX_VALUE, null)
                    b.importExtern("env", "t", requireNotNull(e.extern("t")))
                    module.instantiate(b.build()).use { inst ->
                        fun used(times: Int): Pair<Long, Long> {
                            val before = inst.fuel
                            val t0 = System.nanoTime()
                            inst.call("f", times.toLong())
                            return (before - inst.fuel) to (System.nanoTime() - t0)
                        }
                        used(20)
                        val (f1, t1) = used(10)
                        val (f2, t2) = used(20)
                        // 時間は記録だけ（判定には使わない）
                        println("#1154 results=$results $name fuel/call=${(f2 - f1) / 10} ns/call=${(t2 - t1) / 10}")
                        assertTrue((f2 - f1) / 10 >= perCall, "$name results=$results: ${(f2 - f1) / 10}")
                    }
                }
            }
        }
    }

    /** テーブル・グローバルの import・export を [head] に置き、`(ref null %a)` の引数 [params] 個の関数の型で `call_indirect` するモジュール */
    private fun indirect(head: String, params: Int) = wat(
        """
        (module
          (type %a (struct (field i32)))
          (type %f (func (param ${"(ref null %a) ".repeat(params)})))
          $head
          (table %t 1 funcref)
          (func (export "f") (local %v (ref null %a))
            (call_indirect %t (type %f) ${"(local.get %v) ".repeat(params)}(i32.const 0))))
        """.trimIndent(),
    )

    @Test
    fun `別のインスタンスの関数がテーブルに入りうるモジュールだけ、要素ごとの上限で数える`() {
        val concrete = expected(2 * FuelCosts.TYPE_COMPARE_MAX_STEPS)
        // テーブルの import・export、参照の型のグローバルの import（アクティブの要素に置ける。#706）
        for (head in listOf(
            "(import \"env\" \"t2\" (table 1 funcref))",
            "(table (export \"t2\") 1 funcref)",
            "(import \"env\" \"g\" (global funcref))",
        )) {
            assertEquals(concrete, extraOf(indirect(head, 2), OpCode.CALL_INDIRECT), head)
        }
        // 共有しないモジュールは今までどおり（引数 2 個は slack 以下）。数値のグローバルの import と、テーブル以外の export も同じ
        for (head in listOf("", "(import \"env\" \"n\" (global i32))", "(memory (export \"m\") 1)")) {
            val wasm = indirect(head, 2)
            assertEquals(0L, extraOf(wasm, OpCode.CALL_INDIRECT), head)
            assertFalse(TypeComparePlan(parse(wasm)).active, head)
        }
    }

    /**
     * `TypeComparePlan.foreignFuncs` の前提を留める（#1154。ADR 0048）: Endive 1.2.0 の funcref の値は関数の番号だけで、`table.set` は実行した側の
     * インスタンスを記録する。だから、テーブルも参照の型のグローバルも共有しないモジュールは、引数で渡された別のインスタンスの funcref を
     * `table.set` して `call_indirect` しても、自分のインスタンスの同じ番号の関数を呼ぶだけで、別のインスタンスの関数との比べは起きない。
     * Endive が funcref に持ち主を持たせるよう直ると、この呼びは渡した側の関数（99）になって、このテストが落ちる。そのときは `foreignFuncs` を、
     * `Asyncify` の `foreignFuncRefs` のように（funcref を引数・結果に持つ関数の import・export なども）広げる
     */
    @Test
    fun `テーブルを共有しないモジュールは、引数で渡された別のインスタンスのfuncrefを自分のインスタンスの番号として呼ぶ`() {
        // 渡す側は関数の 1 番が 99 を返す。受け取る側は 0 番が 10・1 番が 11（番号をずらして、取り違えが分かるようにする）
        val provider = wat(
            """
            (module
              (func %q (result i32) i32.const 1)
              (func %p (result i32) i32.const 99)
              (func (export "get") (result funcref) (ref.func %p)))
            """.trimIndent(),
        )
        val consumer = wat(
            """
            (module
              (type %t (func (result i32)))
              (table %tb 1 funcref)
              (func %f0 (result i32) i32.const 10)
              (func %f1 (result i32) i32.const 11)
              (func (export "run") (param funcref) (result i32)
                (table.set %tb (i32.const 0) (local.get 0))
                (call_indirect %tb (type %t) (i32.const 0))))
            """.trimIndent(),
        )
        assertFalse(TypeComparePlan(parse(consumer)).active)
        for ((name, runtime) in listOf("compile" to EndiveRuntime(), "interpret" to EndiveRuntime(compile = false))) {
            runtime.load(provider).instantiate(WasmInstanceConfig.builder().build()).use { p ->
                runtime.load(consumer).instantiate(WasmInstanceConfig.builder().build()).use { c ->
                    val ref = p.call("get").single()
                    assertEquals(11L, c.call("run", ref).single(), "$name: 渡した側の 1 番（99）ではなく、受け取った側の 1 番が呼ばれる")
                }
            }
        }
    }

    @Test
    fun `抽象の型の戻り値は親の鎖の分、抽象の型の引数と数値は1で数える`() {
        val shared = "(table (export \"t2\") 1 funcref)"
        // 抽象の型の戻り値 2 つ: 64 × 2 = 128
        val abstractResults = wat(
            """
            (module $shared
              (type %f (func (result funcref funcref)))
              (table %t 1 funcref)
              (func (export "f") (call_indirect %t (type %f) (i32.const 0)) (drop) (drop)))
            """.trimIndent(),
        )
        assertEquals(expected(2 * FuelCosts.TYPE_COMPARE_CHAIN_STEPS), extraOf(abstractResults, OpCode.CALL_INDIRECT))
        // 抽象の型の引数 30 個と数値 30 個（60 は slack 以下）
        val cheap = wat(
            """
            (module $shared
              (type %f (func (param ${"funcref ".repeat(30)}${"i32 ".repeat(30)})))
              (table %t 1 funcref)
              (func (export "f") (call_indirect %t (type %f) ${"(ref.null func) ".repeat(30)}${"(i32.const 0) ".repeat(30)}(i32.const 0))))
            """.trimIndent(),
        )
        assertEquals(0L, extraOf(cheap, OpCode.CALL_INDIRECT))
        // ref.test の即値の関数の型は、call_indirect の数え方を使わない（cmp だけ）
        val test = wat(
            """
            (module $shared
              (type %a (struct (field i32)))
              (type %f (func (param (ref null %a) (ref null %a))))
              (func (export "f") (param funcref) (result i32) (ref.test (ref %f) (local.get 0))))
            """.trimIndent(),
        )
        assertEquals(0L, extraOf(test, OpCode.REF_TEST))
        assertArrayEquals(FuelInjector.inject(indirect(shared, 2)).bytes, FuelInjector.inject(indirect(shared, 2)).bytes)
    }

    @Test
    fun `同梱のlua_wasmと標準OSのコマンドは、比べの燃料を足さず、挿入の出力が変わらない`() {
        val modules = LinkedHashMap<String, ByteArray>()
        modules["lua.wasm"] = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")).use { it.readBytes() }
        val zip = requireNotNull(javaClass.getResourceAsStream("${ImageFileSystem.RESOURCE_DIR}/os.zip"))
        ZipInputStream(zip).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val bytes = z.readBytes()
                if (!e.isDirectory && bytes.size >= 8 && bytes[0] == 0.toByte() && bytes[1] == 0x61.toByte() && bytes[4] == 1.toByte()) modules[e.name] = bytes
            }
        }
        assertTrue(modules.size > 10, "${modules.keys}")
        for ((name, wasm) in modules) assertFalse(TypeComparePlan(parse(wasm)).active, name)
    }
}
