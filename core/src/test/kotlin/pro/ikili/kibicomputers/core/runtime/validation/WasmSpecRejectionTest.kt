package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.asyncify.ScriptCommand
import pro.ikili.kibicomputers.core.runtime.asyncify.WasmScript
import java.nio.file.Paths
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.nameWithoutExtension

/**
 * 公式の仕様テスト（`wasm-spec/`。`docs/design/verification.md` の「T2 の確かめ方」）のモジュールに、本番の構造の確認（[ModulePrescan]）を当てる。
 * 比較器（`WasmSpec*Test`）は構造の確認を通らないので、T2 の範囲のうち本番が WasmGC・型付き関数参照の断り（#1272）で断るものと、
 * ほかのモジュールがどれも断られないことを、ここで確かめる
 */
class WasmSpecRejectionTest {
    @Test
    fun `仕様テストのモジュールで本番が断るのは、具体的な型への参照を書くtry_tableのモジュールだけ`() {
        val directory = Paths.get(requireNotNull(javaClass.getResource("/wasm-spec/README.md")) { "wasm-spec がない" }.toURI()).parent
        val files = directory.listDirectoryEntries("*.wast").map { it.nameWithoutExtension }.sorted()
        var accepted = 0
        val rejected = LinkedHashMap<String, String>()
        for (file in files) {
            for (command in WasmScript.spec(file).commands.filterIsInstance<ScriptCommand.Module>()) {
                try {
                    ModulePrescan.check(command.wasm, ModuleLimits.DEFAULT, null)
                    // check は、検証なしの parse に失敗したモジュールを断らずに通す。走査まで届いたことを別に確かめる
                    assertNotNull(ModulePrescan.estimateWork(command.wasm, ModuleLimits.DEFAULT), command.key)
                    accepted++
                } catch (e: WasmLoadException) {
                    rejected[command.key] = e.message!!
                }
            }
        }
        // 空振りで緑にしないように、読んだファイルと通したモジュールの数の下限も確かめる
        assertTrue(files.size >= 86, "ファイルが ${files.size} 個しかない")
        assertTrue(accepted >= 1_000, "通したモジュールが $accepted 個しかない")
        assertEquals(EXPECTED, rejected.keys.toList(), rejected.entries.joinToString("\n"))
        for ((key, message) in rejected) assertTrue(message.startsWith("WasmGC・型付き関数参照には対応していない: "), "$key: $message")
    }

    private companion object {
        /** タグの引数に具体的な型への参照（`(ref $t)`）を使うモジュール。末尾呼び出しを抜いた写しにも同じものがある */
        val EXPECTED: List<String> = listOf("try_table:393", "try_table-no-tail-call:374")
    }
}
