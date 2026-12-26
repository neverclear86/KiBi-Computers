package pro.ikili.kibicomputers.core.runtime.endive

import pro.ikili.kibicomputers.engine.endive.wasm.WasmModule as EndiveModule

/**
 * 読み込みの後も [EndiveRuntime] のモジュールが持ち続ける、パースした関数の本体（命令の列）のヒープの見積もり（#1129）。
 *
 * コンパイルした関数の本体は手放すが、インタプリタで動く関数（SIMD を使う関数、JVM のメソッドの上限を超える関数、モジュール全体を
 * インタプリタで動かすとき）の本体は残る。それを `ProgramCache` の重さ（`Program.cacheWeight`）に足すための値。
 *
 * 数えるのは、実際に残ったモジュールのコードセクションの、`null` でない本体（コンパイルしたときは Endive が `retainingFunctionBodies` で
 * 残した本体だけ。インタプリタで動く関数から末尾呼び出しで届く関数や、`return_call_indirect` があるときの全部の関数も入る）。
 * ヒープを測らずに、構造から数えた決まった値にする（ADR 0048。同じモジュールならいつも同じ値）。
 *
 * 定数はどれも仮の値（確定は #251）。圧縮参照の 64 ビット JVM での、オブジェクトの大きさの手計算を多めに丸めたもの（根拠は ADR 0048 の追記（#1129））。
 */
internal object RetainedCode {
    /**
     * 関数の本体 1 つ（バイト）。`FunctionBody`（約 24 B）と、ローカルの型・命令の 2 つのリスト（それぞれ約 40 B と配列の頭）
     */
    const val BYTES_PER_BODY: Long = 128

    /** ローカル 1 つ（バイト）。`ValType`（約 32 B）とリストの参照 */
    const val BYTES_PER_LOCAL: Long = 40

    /**
     * 命令 1 つ（バイト）。`AnnotatedInstruction`（ヘッダーとフィールドで約 48 B）、リストの参照（8 B）、即値の配列の頭（16 B。即値のない
     * 命令は共有の空の配列だが、多めに数える）
     */
    const val BYTES_PER_INSTRUCTION: Long = 80

    /** 即値 1 つ（バイト。`long[]` の要素） */
    const val BYTES_PER_OPERAND: Long = 8

    /** `br_table` の行き先 1 つ（バイト）。`Integer`（16 B）とリストの参照 */
    const val BYTES_PER_LABEL: Long = 24

    /** `try_table` の catch 1 つ（バイト）。`CatchOpCode.Catch`（約 32 B）とリストの参照 */
    const val BYTES_PER_CATCH: Long = 40

    /** [module] のコードセクションに残っている関数の本体の見積もり（バイト）。本体が 1 つも残っていなければ 0 */
    fun bytesOf(module: EndiveModule): Long {
        val bodies = module.codeSection()?.functionBodies() ?: return 0
        var total = 0L
        for (body in bodies) {
            if (body == null) continue
            total += BYTES_PER_BODY + body.localTypes().size * BYTES_PER_LOCAL
            for (ins in body.instructions()) {
                total += BYTES_PER_INSTRUCTION +
                    ins.operandCount() * BYTES_PER_OPERAND +
                    (ins.labelTable()?.size ?: 0) * BYTES_PER_LABEL +
                    (ins.catches()?.size ?: 0) * BYTES_PER_CATCH
            }
        }
        return total
    }
}
