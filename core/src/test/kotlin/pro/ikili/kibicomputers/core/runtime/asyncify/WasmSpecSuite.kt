package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import pro.ikili.kibicomputers.core.testing.KnownDifferences

/**
 * WebAssembly の仕様のテスト（`src/test/resources/wasm-spec/`。版と範囲はその README）を、変換の比較器（[TransformComparator]）で動かす（#1262）。
 * すべての関数を止まりうる関数の起点にして、燃料の挿入と待機点への変換が、WASM 2.0（SIMD を除く）と exnref の意味を変えないことを確かめる。
 * CI の組に分かれるよう、ファイルの組ごとにクラスを分ける（[WasmSpecControlTest]・[WasmSpecNumericTest]・[WasmSpecMemoryTest]・[WasmSpecTableTest]）。
 *
 * NaN はビットを比べない（仕様の `nan:canonical`・`nan:arithmetic` は、どの NaN でもよいことにする）。JVM の浮動小数点の演算は NaN の
 * ビットを決めず、同じ演算でも JIT の前後で変わりうるため。NaN をビットで書いた期待値（`f32.abs` などのビットの演算）は、そのまま比べる
 */
internal class WasmSpecSuite(
    /** ファイル（拡張子なし）→ 動かし方 */
    private val files: Map<String, List<RunForm>>,
    /** 1 回も巻き戻さないはずのファイル（理由は呼ぶ側に書く）。ここにないファイルが巻き戻さなければ、空振りとして落とす */
    private val neverUnwinds: Set<String> = emptySet(),
    private val known: KnownDifferences = KnownDifferences(),
    /** モジュールを作れない既知の差のせいで、動かせない命令があるファイル */
    private val skips: Set<String> = emptySet(),
    /** 全部のファイルの合計の下限（測った値の少し下。測った値は #1262 の PR） */
    private val atLeast: CompareStats,
) {
    fun check() {
        val failures = LinkedHashMap<String, String>()
        var total = CompareStats()
        var rejected = 0
        val idle = LinkedHashSet<String>()
        val skipped = LinkedHashSet<String>()
        for ((name, forms) in files) {
            val script = WasmScript.spec(name)
            val r = TransformComparator(script, forms).compare()
            failures += r.failures
            total += r.stats
            rejected += script.rejected
            if (r.stats.fuelUnwinds + r.stats.importUnwinds == 0) idle += name
            if (r.stats.skipped > 0) skipped += name
        }
        println("仕様のテスト ${files.size} ファイル: $total、対象外（assert_invalid・assert_malformed）$rejected")
        known.assertMatches(failures)
        assertEquals(neverUnwinds, idle, "1 回も巻き戻さなかったファイル")
        assertEquals(skips, skipped, "動かせない命令があったファイル")
        // 変換した関数は、全部を起点にしたので全部。コンパイルする形は、全部の関数をコンパイルできる
        assertEquals(total.functions, total.rewritten, "書き換えなかった関数がある: $total")
        assertEquals(total.compileTried, total.compiled, "コンパイルできずにインタプリタで動いた: $total")
        fun floor(what: String, value: (CompareStats) -> Int) = assertTrue(value(total) >= value(atLeast)) { "$what が ${value(atLeast)} より少ない: $total" }
        floor("段1 で変換したモジュール") { it.stage1 }
        floor("書き換えた関数") { it.rewritten }
        floor("コンパイルしたモジュール") { it.compiled }
        floor("比べた命令") { it.checked }
        floor("燃料切れの巻き戻し") { it.fuelUnwinds }
        floor("待つ import の巻き戻し") { it.importUnwinds }
    }

    companion object {
        /** [names] を、[RunForm.ALL] で動かす */
        fun all(vararg names: String): Map<String, List<RunForm>> = names.associateWith { RunForm.ALL }

        /** [names] を、いちばん多く巻き戻す形だけ（[RunForm.DENSE]）で動かす */
        fun dense(vararg names: String): Map<String, List<RunForm>> = names.associateWith { RunForm.DENSE }

        /** [names] を、[RunForm.ALL] と、import で待つ形（[RunForm.SUSPENDING]）で動かす（`spectest` の関数を呼ぶファイル） */
        fun suspending(vararg names: String): Map<String, List<RunForm>> = names.associateWith { RunForm.ALL + RunForm.SUSPENDING }
    }
}
