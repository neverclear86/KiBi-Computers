package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.asyncify.WasmSpecSuite.Companion.all
import pro.ikili.kibicomputers.core.runtime.asyncify.WasmSpecSuite.Companion.dense
import pro.ikili.kibicomputers.core.runtime.asyncify.WasmSpecSuite.Companion.suspending
import pro.ikili.kibicomputers.core.testing.KnownDifferences

/** 仕様のテストのうち、制御・呼び出し・例外・モジュールの形（[WasmSpecSuite]） */
class WasmSpecControlTest {
    @Test
    fun `仕様のテストを変換して動かしても、仕様の値と変換なしの実行に一致する`() = WasmSpecSuite(
        files = all(
            "binary", "binary-leb128", "block", "br", "br_if", "br_table", "call", "call_indirect", "comments", "custom", "fac", "forward", "func", "if",
            "inline-module", "labels", "left-to-right", "local_get", "local_set", "local_tee", "loop", "nop", "return", "select", "stack", "start", "switch",
            "throw", "throw_ref", "token", "traps", "try_table-no-tail-call", "type", "unreachable", "unreached-valid", "unwind",
        ) + suspending("func_ptrs", "names") + dense("try_table"),
        // 関数を呼ぶ命令がない（モジュールを読んで作れることだけを確かめる）
        neverUnwinds = setOf("binary", "binary-leb128", "custom", "inline-module", "token", "type"),
        known = KnownDifferences {
            // 末尾呼び出しは T2 の外。その 2 つの関数を抜いた写し（try_table-no-tail-call）で、残りを確かめる
            differ("止まりうる関数への末尾呼び出しは、変換が断る", null, RunForm.DENSE.map { "try_table:10 [${it.name}]" })
        },
        skips = setOf("try_table"),
        atLeast = CompareStats(stage1 = 310, rewritten = 3_700, compiled = 160, checked = 16_500, fuelUnwinds = 27_000, importUnwinds = 6),
    ).check()
}
