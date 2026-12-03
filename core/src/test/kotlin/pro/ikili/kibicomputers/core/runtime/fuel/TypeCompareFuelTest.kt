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
import pro.ikili.kibicomputers.core.runtime.validation.ModuleLimits
import pro.ikili.kibicomputers.core.runtime.validation.TypeCosts
import pro.ikili.kibicomputers.core.runtime.validation.TypeShape
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import run.endive.wasm.Parser
import run.endive.wasm.types.CompType
import run.endive.wasm.types.OpCode
import run.endive.wasm.types.RecType
import run.endive.wasm.types.StructType
import run.endive.wasm.types.SubType
import run.endive.wasm.types.TypeSection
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
        // A_k = struct { (ref A_{k-1}) × 2 } を 1 つずつのグループに置く（比べは 2^k 段）。構造の確認は断るが、挿入の計算は断らずに上限で止める
        val types = (0..40).joinToString(" ") { i ->
            "(type %a$i (struct ${if (i == 0) "(field i32)" else "(field (ref null %a${i - 1})) ".repeat(2)}))"
        }
        val wasm = wat("(module $types (func (export \"f\") (param anyref) (result i32) (ref.test (ref %a40) (local.get 0))))")
        val shape = TypeShape.of(parse(wasm).typeSection())
        assertThrows<WasmLoadException> { TypeCosts.compute(shape, ModuleLimits.DEFAULT) }
        assertEquals(FuelCosts.TYPE_COMPARE_MAX_STEPS, TypeCosts.bounded(shape, FuelCosts.TYPE_COMPARE_MAX_STEPS).compareSteps(40))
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
        val steps = TypeCosts.bounded(shape, FuelCosts.TYPE_COMPARE_MAX_STEPS).compareSteps(99)
        assertTrue(steps >= 99, "$steps")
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
