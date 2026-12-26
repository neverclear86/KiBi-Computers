package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.asyncify.WasmSpecSuite.Companion.all
import pro.ikili.kibicomputers.core.runtime.asyncify.WasmSpecSuite.Companion.suspending

/** 仕様のテストのうち、テーブル・参照・グローバルと、モジュールのつなぎ方（[WasmSpecSuite]） */
class WasmSpecTableTest {
    @Test
    fun `仕様のテストを変換して動かしても、仕様の値と変換なしの実行に一致する`() = WasmSpecSuite(
        files = all(
            "elem", "exports", "global", "linking", "ref_func", "ref_is_null", "ref_null", "table", "table_copy", "table_fill", "table_get", "table_grow",
            "table_init", "table_set", "table_size",
        ) + suspending("imports"),
        // table は関数を呼ばない。ref_func はほかのモジュールの関数を import するので、巻き戻さずに補充だけで動かす
        neverUnwinds = setOf("ref_func", "table"),
        atLeast = CompareStats(stage1 = 750, rewritten = 2_400, compiled = 490, checked = 22_000, fuelUnwinds = 4_500, importUnwinds = 2),
    ).check()
}
