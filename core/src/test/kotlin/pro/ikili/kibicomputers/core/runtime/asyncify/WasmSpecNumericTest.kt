package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.asyncify.WasmSpecSuite.Companion.all
import pro.ikili.kibicomputers.core.runtime.asyncify.WasmSpecSuite.Companion.dense
import pro.ikili.kibicomputers.core.testing.KnownDifferences

/** 仕様のテストのうち、数値の計算（[WasmSpecSuite]） */
class WasmSpecNumericTest {
    @Test
    fun `仕様のテストを変換して動かしても、仕様の値と変換なしの実行に一致する`() = WasmSpecSuite(
        // 分岐もループもない計算がほとんどなので、float_exprs 以外は動かし方を減らす（CI の時間）
        files = all("float_exprs") + dense(
            "const", "conversions", "endianness", "f32", "f32_bitwise", "f32_cmp", "f64", "f64_bitwise", "f64_cmp", "float_literals", "float_memory",
            "float_misc", "i32", "i64", "int_exprs", "int_literals",
        ),
        known = KnownDifferences {
            // 新しい Java（21 で確かめた）では正しい値になるので、テストの JVM で決まる
            mayDiffer(
                "Java 17 の Math.abs(float) は、負の NaN の符号を落とさない（Endive の f32.abs）", 1361,
                (listOf(RunForm.REFERENCE) + RunForm.DENSE).flatMap { listOf("f32_bitwise:350 [${it.name}]", "float_misc:637 [${it.name}]") },
            )
        },
        atLeast = CompareStats(stage1 = 1_070, rewritten = 2_150, compiled = 530, checked = 33_000, fuelUnwinds = 32_000),
    ).check()
}
