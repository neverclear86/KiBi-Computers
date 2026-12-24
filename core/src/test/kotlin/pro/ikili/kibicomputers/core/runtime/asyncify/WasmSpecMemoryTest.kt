package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.asyncify.WasmSpecSuite.Companion.all

/** 仕様のテストのうち、線形メモリ（[WasmSpecSuite]） */
class WasmSpecMemoryTest {
    @Test
    fun `仕様のテストを変換して動かしても、仕様の値と変換なしの実行に一致する`() = WasmSpecSuite(
        files = all(
            "address", "align", "bulk", "data", "load", "memory", "memory_copy", "memory_fill", "memory_grow", "memory_init", "memory_redundancy",
            "memory_size", "memory_trap", "store",
        ),
        // data は関数を持たない（データのセグメントでメモリを初期化できることだけを確かめる）
        neverUnwinds = setOf("data"),
        atLeast = CompareStats(stage1 = 350, rewritten = 810, compiled = 175, checked = 38_000, fuelUnwinds = 140_000),
    ).check()
}
