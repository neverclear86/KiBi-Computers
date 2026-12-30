package pro.ikili.kibicomputers.core.runtime.fuel

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.component.WasmBinaryHeader
import pro.ikili.kibicomputers.core.runtime.component.WasmBinaryKind
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.validation.ModuleLimits
import pro.ikili.kibicomputers.core.runtime.validation.ModulePrescan
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.engine.endive.wasm.Parser
import pro.ikili.kibicomputers.engine.endive.wasm.types.OpCode
import java.util.zip.ZipInputStream

/** `call_indirect` の関数の型の照合の燃料（[CallIndirectFuel]。#1114・#1305） */
class CallIndirectFuelTest {
    private fun wat(source: String): ByteArray = WitTool.wat(source.trimIndent().replace('%', '$'))

    private fun params(n: Int): String = "(param ${"i32 ".repeat(n)})"

    /** [wasm] の [op] ごとの、足す燃料 */
    private fun extraOf(wasm: ByteArray, op: OpCode = OpCode.CALL_INDIRECT): List<Long> {
        val module = Parser.parse(wasm)
        val fuel = CallIndirectFuel(module.typeSection())
        return module.codeSection().functionBodies().flatMap { it.instructions() }.filter { it.opcode() == op }.map(fuel::extraFuel)
    }

    private fun expected(steps: Long): Long = (steps - FuelCosts.TYPE_COMPARE_SLACK) * FuelCosts.TYPE_COMPARE_STEP

    /** 型の番号 [t] の関数を呼ぶ `call_indirect` を 1 つ持つモジュール（型 [t] は引数・戻り値なし） */
    private fun call(types: String, t: Int): ByteArray = wat("(module $types (table 1 funcref) (func (export \"f\") (call_indirect (type $t) (i32.const 0))))")

    @Test
    fun `引数と戻り値の数がslackを超えた分を、型を名指しする命令に足す`() {
        fun one(n: Int, results: Int, instruction: String) = wat(
            """
            (module (type %f (func ${params(n)} (result ${"i32 ".repeat(results)}))) (table 1 funcref)
              (func (type %f) (unreachable) ($instruction (type %f)) (unreachable)))
            """,
        )
        // 段の数は、型そのものの 1 と、引数と戻り値の数
        assertEquals(listOf(0L), extraOf(one(60, 3, "call_indirect")))
        assertEquals(listOf(expected(65)), extraOf(one(60, 4, "call_indirect")))
        assertEquals(listOf(expected(101)), extraOf(one(0, 100, "return_call_indirect"), OpCode.RETURN_CALL_INDIRECT))
    }

    @Test
    fun `recグループの型は、グループの全部の型の大きさで数える`() {
        // Endive は、同じ大きさの別のグループの型とは、グループの全部の型を位置 0 から比べる。引数のない型でも、同じグループの大きな型の分がかかる
        val rec = "(rec (type (func)) (type (func ${params(500)})) (type (func ${params(500)})))"
        for (types in listOf(rec, "$rec $rec")) {
            assertEquals(listOf(expected(3 + 1000)), extraOf(call(types, 0)))
        }
        // 別のグループの小さい型には足さない
        assertEquals(listOf(0L), extraOf(call("$rec (type (func))", 3)))
    }

    @Test
    fun `段の数は、決まった上限で止める`() {
        val rec = "(rec ${"(type (func ${params(1000)})) ".repeat(120)} (type (func)))"
        assertEquals(listOf(expected(FuelCosts.TYPE_COMPARE_MAX_STEPS)), extraOf(call(rec, 120)))
    }

    @Test
    fun `双子の大きなrecグループの型で呼ぶと、足した分だけ燃料が減る`() {
        // 構造の確認は通る形（関数の型だけの rec グループ）。表の関数は 1 つ目のグループの型、呼び出しは 2 つ目のグループの同じ位置の型
        fun module(size: Int): ByteArray {
            val rec = "(rec ${"(type (func ${params(size)})) ".repeat(20)} (type (func)))"
            return wat(
                """
                (module $rec $rec (table 1 funcref) (elem (i32.const 0) func %g)
                  (func %g (type 20))
                  (func (export "run") (call_indirect (type 41) (i32.const 0))))
                """,
            )
        }
        fun used(size: Int): List<Long> {
            val wasm = module(size)
            assertDoesNotThrow { ModulePrescan.check(wasm, ModuleLimits.DEFAULT, null) }
            assertArrayEquals(FuelInjector.inject(wasm).bytes, FuelInjector.inject(wasm).bytes)
            return listOf(EndiveRuntime(), EndiveRuntime(compile = false)).map { runtime ->
                runtime.load(FuelInjector.inject(wasm).bytes).instantiate(WasmInstanceConfig.builder().fuel(1L shl 40, null).build()).use {
                    it.call("run")
                    (1L shl 40) - it.fuel
                }
            }
        }
        val small = used(0)
        val large = used(1000)
        assertEquals(small.map { it + expected(21 + 20 * 1000) }, large)
    }

    @Test
    fun `同梱のlua_wasmと標準OSのコマンドには足さない`() {
        val modules = LinkedHashMap<String, ByteArray>()
        modules["lua.wasm"] = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")).use { it.readBytes() }
        ZipInputStream(requireNotNull(javaClass.getResourceAsStream("${ImageFileSystem.RESOURCE_DIR}/os.zip"))).use { z ->
            generateSequence { z.nextEntry }.filterNot { it.isDirectory }.forEach { e ->
                val bytes = z.readBytes()
                if (WasmBinaryHeader.kindOf(bytes) == WasmBinaryKind.CORE_MODULE) modules[e.name] = bytes
            }
        }
        var calls = 0
        for ((name, wasm) in modules) {
            val extras = extraOf(wasm)
            calls += extras.size
            assertEquals(0L, extras.sum(), name)
        }
        assertEquals(true, modules.size > 10 && calls > 10, "${modules.keys} $calls")
    }
}
