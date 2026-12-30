package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.asyncify.WasmSpecSuite.Companion.all
import pro.ikili.kibicomputers.core.runtime.asyncify.WasmSpecSuite.Companion.suspending

/** 仕様のテストのうち、制御・呼び出し・例外・モジュールの形（[WasmSpecSuite]） */
class WasmSpecControlTest {
    @Test
    fun `仕様のテストを変換して動かしても、仕様の値と変換なしの実行に一致する`() = WasmSpecSuite(
        files = all(
            "binary", "binary-leb128", "block", "br", "br_if", "br_table", "call", "call_indirect", "comments", "custom", "fac", "forward", "func", "if",
            "inline-module", "labels", "left-to-right", "local_get", "local_set", "local_tee", "loop", "nop", "return", "select", "stack", "start", "switch",
            "throw", "throw_ref", "token", "traps", "try_table-no-tail-call", "type", "unreachable", "unreached-valid", "unwind",
        ) + suspending("func_ptrs", "names"),
        // try_table は、末尾呼び出し（T2 の外で、変換が断る）を抜き、型付き関数参照（本番が断る。#1272）を funcref に書き換えた写しで確かめる
        // 関数を呼ぶ命令がない（モジュールを読んで作れることだけを確かめる）
        neverUnwinds = setOf("binary", "binary-leb128", "custom", "inline-module", "token", "type"),
        atLeast = CompareStats(stage1 = 305, rewritten = 3_700, compiled = 160, checked = 16_500, fuelUnwinds = 27_000, importUnwinds = 6),
    ).check()
}
