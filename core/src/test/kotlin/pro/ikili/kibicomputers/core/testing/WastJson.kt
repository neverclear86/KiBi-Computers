package pro.ikili.kibicomputers.core.testing

import org.junit.jupiter.api.Assertions.assertEquals
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool

/** 仕様のテスト（`.wast`）を `wasm-tools json-from-wast` で、命令の並び（JSON）とバイナリにする */
internal object WastJson {
    /** [convert] の出力の名前の前に付くディレクトリ。命令の `filename` は `DIR/filename` で引く */
    const val DIR: String = "out"

    /** 命令の並びの JSON（[TestJson] で読む） */
    const val SCRIPT: String = "$DIR/t.json"

    /** 読むバイナリの番号の上限（`const.wast` は 402 個。足りなければ、命令の `filename` が引けずに呼ぶ側が落ちる） */
    private const val MAX_FILES = 2000

    /** [wast] を変換した出力（名前 → 中身。`(module quote …)` は WAT のまま `.wat` になる）。[name] は失敗の文に使う */
    fun convert(name: String, wast: ByteArray): Map<String, ByteArray> {
        val r = WitTool.run(
            listOf("json-from-wast", "${WitTool.WORK}/t.wast", "-o", "${WitTool.WORK}/$SCRIPT", "--wasm-dir", "${WitTool.WORK}/$DIR"),
            mapOf("t.wast" to wast, "$DIR/.keep" to ByteArray(0)),
            listOf(SCRIPT) + (0 until MAX_FILES).flatMap { listOf("$DIR/t.$it.wasm", "$DIR/t.$it.wat") },
        )
        assertEquals(0, r.exitCode, "$name: json-from-wast に失敗: ${r.stderr}")
        return r.outputs
    }
}
