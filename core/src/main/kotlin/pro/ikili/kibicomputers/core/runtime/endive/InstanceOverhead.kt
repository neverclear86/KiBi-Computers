package pro.ikili.kibicomputers.core.runtime.endive

import pro.ikili.kibicomputers.core.runtime.WasmLinkException
import pro.ikili.kibicomputers.core.runtime.WasmTableBudget
import java.util.concurrent.atomic.AtomicLong
import run.endive.wasm.WasmModule as EndiveModule

/**
 * インスタンス 1 つの固定費（#1290）: 線形メモリ・テーブルの外で、関数・グローバル・セグメント・import の数に比例してインスタンスごとに
 * 作られる配列とオブジェクト。モジュールの構造から数えた決まった値で、[FREE_BYTES] を超える分だけを RAM に数える
 * （ふつうのプログラムは収まり、0 になる。超えない分は、プロセスの数の上限で抑える。`docs/design/resources.md`）。
 *
 * 定数はどれも仮の値（確定は #251）。1 つあたりのヒープの増え方を測って（`InstanceOverheadTest`）、多めに丸めたもの
 */
internal class InstanceOverhead private constructor(private val budget: WasmTableBudget?, bytes: Long) {
    private val reserved = AtomicLong(bytes)

    /** 数えた分を返す。2 回呼んでもよい */
    fun release() {
        val bytes = reserved.getAndSet(0)
        if (bytes > 0) budget?.releaseBytes(bytes)
    }

    companion object {
        /** 数えない分（プロセス 1 つのインスタンス 1 つあたり） */
        const val FREE_BYTES: Long = 64L * 1024

        const val BYTES_PER_FUNCTION: Long = 8
        const val BYTES_PER_GLOBAL: Long = 64
        const val BYTES_PER_DATA_SEGMENT: Long = 8
        const val BYTES_PER_ELEMENT_SEGMENT: Long = 16
        const val BYTES_PER_TAG: Long = 48

        /** import の関数 1 つ（ホスト関数を包むオブジェクトと、呼ぶための関数） */
        const val BYTES_PER_IMPORT: Long = 128

        /** [module] のインスタンス 1 つの固定費の見積もり（バイト） */
        fun estimate(module: EndiveModule): Long =
            module.functionSection().functionCount() * BYTES_PER_FUNCTION +
                module.globalSection().globalCount() * BYTES_PER_GLOBAL +
                module.dataSection().dataSegmentCount() * BYTES_PER_DATA_SEGMENT +
                module.elementSection().elementCount() * BYTES_PER_ELEMENT_SEGMENT +
                module.tagSection().map { it.tagCount() }.orElse(0) * BYTES_PER_TAG +
                module.importSection().importCount() * BYTES_PER_IMPORT

        /** [estimate] の [bytes] のうち、[FREE_BYTES] を超える分を [budget] に数える。数えられなければ [WasmLinkException] */
        @Throws(WasmLinkException::class)
        fun reserve(budget: WasmTableBudget?, bytes: Long): InstanceOverhead {
            val counted = if (budget == null) 0 else (bytes - FREE_BYTES).coerceAtLeast(0)
            if (counted > 0 && !budget!!.tryReserveBytes(counted)) {
                throw WasmLinkException("インスタンスを作れない: 関数・グローバルなどの $counted バイトを確保できない（RAM が足りない）")
            }
            return InstanceOverhead(budget, counted)
        }
    }
}
