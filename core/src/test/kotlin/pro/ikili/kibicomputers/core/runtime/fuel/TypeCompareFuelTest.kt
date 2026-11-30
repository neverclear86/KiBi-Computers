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
import run.endive.wasm.types.OpCode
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
