package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.runtime.InterpreterReason
import pro.ikili.kibicomputers.core.runtime.asyncify.Asyncify
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.fuel.TypeComparePlan
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import run.endive.wasm.Parser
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
    fun `Kotlin_Wasmの実物のGCの検証の手間と、関数の型とサブタイプの比べの手間は、既定の上限の半分以下`() {
        for (f in listOf(development, production, optimized)) {
            val estimate = ModulePrescan.estimateWork(bytes(f), ModuleLimits.DEFAULT)!!
            println("#1118 ${f.name}: $estimate（比べの手間は上限の ${"%.4f".format(estimate.signature.toDouble() / ModuleLimits.DEFAULT.maxSignatureValidationWork)}）")
            assertTrue(estimate.structTypes > 0, "${f.name}: GC の型がある実物で測る")
            assertTrue(
                2 * estimate.gc.total <= ModuleLimits.DEFAULT.maxGcValidationWork,
                "${f.name}: GC の検証の手間 ${estimate.gc} が上限 ${ModuleLimits.DEFAULT.maxGcValidationWork} の半分を超える",
            )
            // 構造で等しい別の型がない型との比べを、成功する比べの上界で数える（#1118）
            assertTrue(
                2 * estimate.signature <= ModuleLimits.DEFAULT.maxSignatureValidationWork,
                "${f.name}: 関数の型とサブタイプの比べの手間 ${estimate.signature} が上限 ${ModuleLimits.DEFAULT.maxSignatureValidationWork} の半分を超える",
            )
        }
    }

    @Test
    fun `Kotlin_Wasmの実物の、具体的な型との比べのコンパイルの見積もりと燃料（#1114）`() {
        for (f in listOf(development, production, optimized)) {
            val module = Parser.parse(bytes(f))
            val work = CompileWork.estimateFunctions(module, emptySet(), Long.MAX_VALUE)
            // 命令ごとに足す燃料の分布（静的な数。実行の回数は掛けていない）
            val plan = TypeComparePlan(module)
            val extras = module.codeSection().functionBodies().flatMap { it.instructions() }.map { plan.staticFuel(it) }.filter { it > 0 }
            println(
                "#1114 ${f.name}: コンパイルの見積もり $work（上限の ${"%.4f".format(work.toDouble() / ModuleLimits.DEFAULT.maxCompileWork)}）、" +
                    "比べの燃料を足す命令 ${extras.size} 個（最大 ${extras.maxOrNull() ?: 0}、合計 ${extras.sum()}）",
            )
            // どれも既定の上限で読める（下のテスト）。見積もりは上限の半分以下に収まる
            assertTrue(2 * work <= ModuleLimits.DEFAULT.maxCompileWork, "${f.name}: $work")
        }
    }

    @Test
    fun `Kotlin_Wasmの実物の、関数の型 × 関数の数の照合の見積もり（#1140）は上限に収まり、コンパイルされる`() {
        for (f in listOf(development, production, optimized)) {
            val b = bytes(f)
            val work = CompileWork.dispatch(Parser.parse(b)).work
            println("#1140 ${f.name}: 照合の見積もり $work（上限の ${"%.4f".format(work.toDouble() / ModuleLimits.DEFAULT.maxCompileWork)}）")
            // development の出力は、Endive だけでコンパイルすると、その約 45 %（約 0.2 秒）をこの照合に使う（手元でスタックを標本にとって測った）。
            // 上限を超えたモジュールは断らずに全体をインタプリタで動かすので、ここでは上限に収まり、この理由でインタプリタに回らないことを確かめる
            // （development・production は、型に v128 があるので、その理由（V128_SIGNATURE）で全体をインタプリタで動かす）
            assertTrue(work <= ModuleLimits.DEFAULT.maxCompileWork, "${f.name}: $work")
            val reasons = Program.load(EndiveRuntime(), b, ModuleLimits.DEFAULT).interpreterUse?.reasons.orEmpty()
            assertTrue(InterpreterReason.WHOLE_MODULE !in reasons, "${f.name}: $reasons")
        }
        // production と optimized は、上限の半分以下
        for (f in listOf(production, optimized)) {
            assertTrue(2 * CompileWork.dispatch(Parser.parse(bytes(f))).work <= ModuleLimits.DEFAULT.maxCompileWork, f.name)
        }
    }

    @Test
    fun `Kotlin_Wasmの実物の、巻き直しの型の比べの燃料（#1155）のフレームごとの最大`() {
        for (f in listOf(development, production, optimized)) {
            val r = Asyncify.transform(bytes(f), WasiP1.WAIT_IMPORTS)
            // 測るだけ（ADR 0048 の #1155 の項）。待つたびに、止まっている関数のフレームごとにこの値以下を借りにする
            println("#1155 ${f.name}: 変換した関数 ${r.instrumented} 個、巻き直しの比べの燃料のフレームごとの最大 ${r.maxRewindCost}")
            assertTrue(r.maxRewindCost >= 0)
        }
    }

    @Test
    fun `Kotlin_Wasmの出力は、既定の上限で構造の確認を通り、燃料ありでも燃料なしでも読み込める`() {
        // development の出力は、#1118 までは関数の型とサブタイプの比べの手間の見積もりで断られていた
        for (f in listOf(development, production, optimized)) {
            val b = bytes(f)
            assertDoesNotThrow("${f.name}: 構造の確認") { ModulePrescan.check(b, ModuleLimits.DEFAULT, null) }
            assertDoesNotThrow("${f.name}: 燃料なし") { Program.load(EndiveRuntime(), b, ModuleLimits.DEFAULT) }
            assertDoesNotThrow("${f.name}: 燃料あり") { Program.loadMetered(EndiveRuntime(), b, ModuleLimits.DEFAULT) }
        }
    }
}
