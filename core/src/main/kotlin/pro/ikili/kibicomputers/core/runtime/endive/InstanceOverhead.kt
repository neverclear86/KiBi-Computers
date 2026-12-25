package pro.ikili.kibicomputers.core.runtime.endive

import pro.ikili.kibicomputers.core.runtime.WasmLinkException
import pro.ikili.kibicomputers.core.runtime.WasmTableBudget
import java.util.concurrent.atomic.AtomicLong
import pro.ikili.kibicomputers.engine.endive.wasm.WasmModule as EndiveModule

/**
 * インスタンス 1 つの固定費（#1290）: 線形メモリ・テーブルの外で、関数・グローバル・セグメント・import の数に比例してインスタンスごとに
 * 作られる配列とオブジェクト。モジュールの構造から数えた決まった値で、同じ勘定（1 プロセス）のインスタンス全部の合計のうち、[FREE_BYTES] を
 * 超える分だけを RAM に数える（ふつうのプログラムは収まり、0 になる。超えない分は、プロセスの数の上限で抑える。`docs/design/resources.md`）。
 * 数えない分はインスタンスごとではない（コンポーネントは 1 プロセスで core インスタンスを何百も作れるため）。
 *
 * 定数はどれも仮の値（確定は #251）。1 つあたりのヒープの増え方を測って（`InstanceOverheadTest`）、多めに丸めたもの。
 * Endive を上げたら `./gradlew :core:test --tests '*InstanceOverheadTest' -Pkibi.instanceOverheadMeasure=true` で測り直す
 */
internal class InstanceOverhead private constructor(private val budget: WasmTableBudget?, bytes: Long) {
    private val mine = AtomicLong(bytes)

    /** このインスタンスの分を合計から外して、要らなくなった分を返す。2 回呼んでもよい */
    fun release() {
        val bytes = mine.getAndSet(0)
        if (bytes == 0L || budget == null) return
        val after = budget.instanceOverheadBytes.addAndGet(-bytes)
        val back = counted(after + bytes) - counted(after)
        if (back > 0) budget.releaseBytes(back)
    }

    companion object {
        /** 数えない分（1 プロセスのインスタンス全部の合計） */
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

        /** 固定費の合計が [total] のときに、RAM に数えておく量 */
        private fun counted(total: Long): Long = (total - FREE_BYTES).coerceAtLeast(0)

        /**
         * [estimate] の [bytes] を [budget] の固定費の合計に足し、増える分（合計が [FREE_BYTES] を超える所）を数える。
         * 数えられなければ、何も足さずに [WasmLinkException]
         */
        @Throws(WasmLinkException::class)
        fun reserve(budget: WasmTableBudget?, bytes: Long): InstanceOverhead {
            if (budget == null || bytes == 0L) return InstanceOverhead(null, 0)
            val total = budget.instanceOverheadBytes
            while (true) {
                val before = total.get()
                val more = counted(before + bytes) - counted(before)
                if (more > 0 && !budget.tryReserveBytes(more)) {
                    throw WasmLinkException("インスタンスを作れない: 関数・グローバルなどの $more バイトを確保できない（RAM が足りない）")
                }
                if (total.compareAndSet(before, before + bytes)) return InstanceOverhead(budget, bytes)
                // ほかのインスタンスの出入りと重なった。数えた分を戻して、今の合計で数え直す
                if (more > 0) budget.releaseBytes(more)
            }
        }
    }
}
