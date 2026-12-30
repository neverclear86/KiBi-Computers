package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import java.security.MessageDigest

/**
 * 実際の GC 言語のモジュール（Kotlin/Wasm 2.4.21 の `wasmWasi`。作り方と SHA-256 は素材の隣の README.md）を、上限の理由に化けずに、
 * 対応していないという理由で断る（#1272）
 */
class RealGcModuleTest {
    private class Fixture(val name: String, val sha256: String)

    private val development = Fixture("exprcalc-development.wasm", "1385ad0b02048ad32ee02eaeeb210127eb40bc4b459fe127eb84d1d8b9ff7d60")
    private val production = Fixture("exprcalc-production.wasm", "389a739e73b852dcfb2afa13dbc4af2222889548bdf80845f14995cfcefe1edd")
    private val optimized = Fixture("exprcalc-optimized.wasm", "d0fad2b0fc7c9cb728e13e9e330815fcd87fcf8b1c42fddf81b6aeca77833f61")

    private fun bytes(f: Fixture): ByteArray {
        val b = javaClass.getResourceAsStream("/kibicomputers/realwasm/kotlin-wasm/${f.name}")!!.use { it.readBytes() }
        // README.md に書いた素材と同じもの（作り直したら、README.md とこの値を一緒に直す）
        val hash = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        assertTrue(hash == f.sha256, "${f.name} の SHA-256 が README.md と違う: $hash")
        return b
    }

    @Test
    fun `Kotlin_Wasmの実物は、対応していないという理由で断る（#1272）`() {
        for (f in listOf(development, production, optimized)) {
            val e = assertThrows<WasmLoadException>(f.name) { ModulePrescan.check(bytes(f), ModuleLimits.DEFAULT, null) }
            assertTrue(e.message!!.startsWith("WasmGC・型付き関数参照には対応していない: "), "${f.name}: ${e.message}")
        }
    }
}
