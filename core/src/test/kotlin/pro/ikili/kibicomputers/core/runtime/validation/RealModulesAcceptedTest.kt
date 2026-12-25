package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.runtime.component.ComponentLimits
import pro.ikili.kibicomputers.core.runtime.component.ComponentParser
import pro.ikili.kibicomputers.core.runtime.component.WasmBinaryHeader
import pro.ikili.kibicomputers.core.runtime.component.WasmBinaryKind
import pro.ikili.kibicomputers.core.wasi.p1.WasiTestsuite
import pro.ikili.kibicomputers.core.wasi.p2.P2Testing
import pro.ikili.kibicomputers.engine.endive.wasm.Parser
import pro.ikili.kibicomputers.engine.endive.wasm.types.OpCode
import java.util.zip.ZipInputStream
import kotlin.io.path.readBytes

/**
 * 動かすと約束するもの（`docs/design/stage1-basic-os.md` の決定 2 の T1・T2）の実物が、既定の上限の構造の確認を通り、WasmGC・型付き関数参照の
 * 断り（#1272）に 1 つも当たらないこと。空振りで緑にしないように、当てた core モジュールの数も確かめる。Rust の p2 の実物は #1340 で足す
 */
class RealModulesAcceptedTest {
    private fun resource(path: String): ByteArray = requireNotNull(javaClass.getResourceAsStream(path)) { "$path がない" }.use { it.readBytes() }

    private fun native(name: String): ByteArray = resource("/kibicomputers/wasm-native/$name.wasm")

    /** [bytes] の中の core モジュール（core モジュールならそれ自身。WASM でなければ空） */
    private fun coreModules(bytes: ByteArray): List<ByteArray> = when (WasmBinaryHeader.kindOf(bytes)) {
        WasmBinaryKind.CORE_MODULE -> listOf(bytes)
        WasmBinaryKind.COMPONENT ->
            ComponentParser.parse(bytes, ComponentLimits.DEFAULT, LoadDeadline(Long.MAX_VALUE / 2)).allCoreModules().map { it.copyOf(bytes) }
        null -> emptyList()
    }

    /** [bytes] の中の core モジュールが全部、構造の確認を通ることを確かめ、その数を返す */
    private fun accepted(name: String, bytes: ByteArray): Int = coreModules(bytes).onEach { module ->
        assertDoesNotThrow(name) { ModulePrescan.check(module, ModuleLimits.DEFAULT, null) }
        // check は、検証なしの parse に失敗したモジュールを断らずに通す。走査まで届いたことを別に確かめる
        assertNotNull(ModulePrescan.estimateWork(module, ModuleLimits.DEFAULT), name)
    }.size

    @Test
    fun `標準OSの全コマンドとlua_wasm`() {
        assertEquals(1, accepted("lua.wasm", resource("/kibicomputers/wasm/lua.wasm")))
        var modules = 0
        ZipInputStream(resource("${ImageFileSystem.RESOURCE_DIR}/os.zip").inputStream()).use { z ->
            generateSequence { z.nextEntry }.filterNot { it.isDirectory }.forEach { modules += accepted(it.name, z.readBytes()) }
        }
        assertTrue(modules > 10, "os.zip の core モジュールが $modules 個しかない")
    }

    @Test
    fun `wasi-sdkのp2・p3のコンポーネント`() {
        for (name in listOf("hello-wasi-p2", "exit3-p2", "exit-native-p2", "path-wasi-p2", "dev-device-wasi-p2", "basic-native-p2", "fuel-spin-p2", "hello-wasi-p3")) {
            assertTrue(accepted(name, native(name)) >= 1, name)
        }
    }

    @Test
    fun `wasi-sdkのC++の例外`() {
        val bytes = native("cxx-exceptions-p2")
        val tryTables = coreModules(bytes).sumOf { module ->
            Parser.parse(module).codeSection().functionBodies().sumOf { body -> body.instructions().count { it.opcode() == OpCode.TRY_TABLE } }
        }
        assertTrue(tryTables > 0, "例外を使っていない")
        assertTrue(accepted("cxx-exceptions-p2", bytes) >= 1)
    }

    @Test
    fun `wit-componentがアダプターで包んだコンポーネントの、shimとfixupを含むcoreモジュール`() {
        // 元のプログラム・アダプター・shim・fixup の 4 つ
        assertEquals(4, accepted("hello-wasi の p2", P2Testing.wrap("hello-wasi")))
        assertEquals(1, accepted("アダプター", resource("/kibicomputers/wasi-adapter/wasi_snapshot_preview1.command.wasm")))
    }

    @Test
    fun `wasi-testsuiteのAssemblyScript・C・Rustのp1`() {
        for ((language, least) in listOf("assemblyscript" to 5, "c" to 5, "rust" to 46)) {
            val cases = WasiTestsuite.cases(language)
            assertTrue(cases.size >= least, "$language: ${cases.size}")
            for (case in cases) assertEquals(1, accepted(case.name, case.wasm.readBytes()), case.name)
        }
    }
}
