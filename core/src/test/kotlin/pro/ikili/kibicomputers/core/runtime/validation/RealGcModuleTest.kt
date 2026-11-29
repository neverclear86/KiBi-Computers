package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.security.MessageDigest

/**
 * 実際の GC 言語のモジュール（Kotlin/Wasm 2.4.21 の `wasmWasi`。作り方と SHA-256 は素材の隣の README.md）が、GC の検証の手間の予算
 * （[ModuleLimits.maxGcValidationWork]。#1009）に十分な余裕を持って収まり、既定の上限で読み込めることを確かめる（#1071。測った値は ADR 0048）。
 *
 * 時間は確かめない（壁時計で合否を決めない）。数えた手間と、断られないことだけを見る。
 */
class RealGcModuleTest {
    private class Fixture(val name: String, val sha256: String)

    private val development = Fixture("exprcalc-development.wasm", "1385ad0b02048ad32ee02eaeeb210127eb40bc4b459fe127eb84d1d8b9ff7d60")
    private val production = Fixture("exprcalc-production.wasm", "389a739e73b852dcfb2afa13dbc4af2222889548bdf80845f14995cfcefe1edd")
    private val optimized = Fixture("exprcalc-optimized.wasm", "d0fad2b0fc7c9cb728e13e9e330815fcd87fcf8b1c42fddf81b6aeca77833f61")

    private fun bytes(f: Fixture): ByteArray {
        val b = javaClass.getResourceAsStream("/kibicomputers/realwasm/kotlin-wasm/${f.name}")!!.use { it.readBytes() }
        // README.md に書いた素材と同じもの（作り直したら、README.md・ADR 0048 の表とこの値を一緒に直す）
        val hash = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        assertTrue(hash == f.sha256, "${f.name} の SHA-256 が README.md と違う: $hash")
        return b
    }

    @Test
    fun `Kotlin_Wasmの実物のGCの検証の手間は、既定の上限の半分以下`() {
        // development の出力は、関数の型とサブタイプの比べの手間（#1038）の見積もりで断られる（#1118）ので、その予算だけを外して GC の手間を数える
        val limits = ModuleLimits(maxSignatureValidationWork = Long.MAX_VALUE / 4)
        for (f in listOf(development, production, optimized)) {
            val estimate = ModulePrescan.estimateWork(bytes(f), limits)!!
            assertTrue(estimate.structTypes > 0, "${f.name}: GC の型がある実物で測る")
            assertTrue(
                2 * estimate.gc.total <= ModuleLimits.DEFAULT.maxGcValidationWork,
                "${f.name}: GC の検証の手間 ${estimate.gc} が上限 ${ModuleLimits.DEFAULT.maxGcValidationWork} の半分を超える",
            )
        }
    }

    @Test
    fun `Kotlin_Wasmのproductionの出力は、既定の上限で構造の確認を通り、燃料ありでも燃料なしでも読み込める`() {
        for (f in listOf(production, optimized)) {
            val b = bytes(f)
            assertDoesNotThrow("${f.name}: 構造の確認") { ModulePrescan.check(b, ModuleLimits.DEFAULT, null) }
            assertDoesNotThrow("${f.name}: 燃料なし") { Program.load(EndiveRuntime(), b, ModuleLimits.DEFAULT) }
            assertDoesNotThrow("${f.name}: 燃料あり") { Program.loadMetered(EndiveRuntime(), b, ModuleLimits.DEFAULT) }
        }
    }
}
