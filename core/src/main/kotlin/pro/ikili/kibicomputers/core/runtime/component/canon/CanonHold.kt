package pro.ikili.kibicomputers.core.runtime.component.canon

import pro.ikili.kibicomputers.core.runtime.WasmTrapException

/**
 * lift した一時的な値（[CanonValue]）がホストのヒープを占める量の見積もりと、その分の RAM の予約（#1269。ADR 0264「予算」）。
 * コンポーネントのインスタンス（`LinkedComponent`）ごとに 1 つで、入れ子の呼び出しの分も同じ見積もりに足す。
 *
 * - 値 1 つを [VALUE_BYTES]、`list<u8>` を 1 バイト 1、文字列を 1 バイト [STRING_WEIGHT] と見積もる（仮の値。確定は #251）。
 *   値を作る前に足すので、断られた分のオブジェクトは作らない
 * - 見積もりが [FREE_BYTES] までは予約しない（同時に持てるのは、ゲストの中で止まっている呼び出しの数 × この量まで）。超えた分を
 *   [STEP_BYTES] 刻みで予約するので、値ごとには RAM の勘定（サーバー全体の CAS）に触らない
 * - 予約できなければ、メモリ不足のトラップ（待たない）
 * - 返すのは、呼び出しの入口で取った印（[mark]）まで戻す [releaseTo]。呼び出しの `finally` で必ず戻す
 *
 * 燃料と 1 回の呼び出しの上限（[CanonBudget] の `usedBytes`・`usedValues`）とは別の数で、混ぜない。プロセスのスレッドだけが使う
 *
 * @param tryReserve 正のバイト数を予約する。できなければ `false`
 * @param release 予約した分のうち、正のバイト数を返す
 */
internal class CanonHold(
    private val tryReserve: (Long) -> Boolean,
    private val release: (Long) -> Unit,
) {
    /** 今持っている値の見積もり（バイト） */
    var estimatedBytes: Long = 0
        private set

    /** 予約してある量（[STEP_BYTES] の倍数） */
    var reservedBytes: Long = 0
        private set

    /** 今の印（[releaseTo] に渡す） */
    fun mark(): Long = estimatedBytes

    /** 値を 1 つ持つ */
    @Throws(WasmTrapException::class)
    fun addValue() = addBytes(VALUE_BYTES)

    /** 文字列の中身（線形メモリでの [byteLength] バイト）を持つ */
    @Throws(WasmTrapException::class)
    fun addString(byteLength: Long) = addBytes(byteLength * STRING_WEIGHT)

    /** [bytes] バイトを持つ */
    @Throws(WasmTrapException::class)
    fun addBytes(bytes: Long) {
        cover(estimatedBytes + bytes)
        estimatedBytes += bytes
    }

    /** これから作る [count] 個の値の分を、見積もりには足さずに先に予約する（大きな配列を作る前。値は作るたびに [addValue] で足す） */
    @Throws(WasmTrapException::class)
    fun reserveAhead(count: Int) = cover(estimatedBytes + count * VALUE_BYTES)

    /** ホストの関数が返した値 [v] を、入れ子の中身ごと持つ */
    @Throws(WasmTrapException::class)
    fun addHostValue(v: CanonValue) {
        addValue()
        when (v) {
            is CanonValue.Str -> addString(CanonStrings.byteLength(v))
            is CanonValue.Bytes -> addBytes(v.bytes.size.toLong())
            is CanonValue.Items -> for (e in v.items) addHostValue(e)
            is CanonValue.Fields -> for (e in v.fields) addHostValue(e)
            is CanonValue.Case -> v.payload?.let { addHostValue(it) }
            else -> Unit
        }
    }

    /**
     * 見積もりを [mark] まで戻し、要らなくなった予約を返す。
     * 返すのは、予約したときと同じか浅いフレームなので、予約のときに確かめたスタックの余裕（`StackHeadroom.MEMORY_ACCOUNT_FRAMES`）の中で動く
     */
    fun releaseTo(mark: Long) {
        estimatedBytes = mark
        val excess = reservedBytes - reservationFor(mark)
        if (excess > 0) {
            reservedBytes -= excess
            release(excess)
        }
    }

    /** 見積もりが [estimate] になっても足りるだけ予約する */
    private fun cover(estimate: Long) {
        val more = reservationFor(estimate) - reservedBytes
        if (more <= 0) return
        if (!tryReserve(more)) CanonTraps.outOfMemory("コンポーネントの間で渡す値（見積もり $estimate バイト）を RAM に予約できない")
        reservedBytes += more
    }

    companion object {
        /**
         * 値 1 つの見積もり。1 要素の tuple（`Fields`・`ArrayList`・要素 1 つの配列・親の配列の 1 マス）の実測は約 64 バイトで、
         * 圧縮参照のない JVM（ヒープが 32 GB 以上）では約 90 バイトの計算
         */
        const val VALUE_BYTES: Long = 96

        /** 文字列の 1 バイトの見積もり（UTF-8 の ASCII に 0x100 以上の文字が 1 つ混ざると、`String` は 1 文字 2 バイトになる） */
        const val STRING_WEIGHT: Long = 2

        /** 予約せずに持てる量 */
        const val FREE_BYTES: Long = 64L * 1024

        /**
         * 見積もりが [FREE_BYTES] をこれだけ超えるまでは予約しない（予約する量の計算には入れない）。ちょうど 64 KiB の `list<u8>`
         * （p2 の `read`・`write` の 1 回の上限）が、包む値の分だけ [FREE_BYTES] を超えて、呼び出しのたびに勘定に触るのを避ける
         */
        const val FREE_SLACK_BYTES: Long = 4L * 1024

        /** 予約の刻み */
        const val STEP_BYTES: Long = 64L * 1024

        /** 見積もりが [estimate] のときに予約しておく量 */
        fun reservationFor(estimate: Long): Long =
            if (estimate <= FREE_BYTES + FREE_SLACK_BYTES) 0 else (estimate - FREE_BYTES + STEP_BYTES - 1) / STEP_BYTES * STEP_BYTES
    }
}
