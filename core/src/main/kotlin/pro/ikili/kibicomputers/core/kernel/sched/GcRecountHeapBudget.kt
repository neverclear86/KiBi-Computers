package pro.ikili.kibicomputers.core.kernel.sched

/**
 * 数え直しの途中の状態（訪れたものの集合・作業の列）が持つホストのヒープの、サーバー全体の上限（#1095。ADR 0048 の「追記（#1095）」）。
 *
 * 数え直しを区切ると、許可を返した後も途中の状態が残る。区切る前は、途中の状態を同時に持つのは許可の数（既定 16）までだったが、
 * 区切ると重い台の全部が同時に持ちうる。これは RAM の 3 段に数えないヒープなので、見積もり（[tryReserve] に渡すバイト数）の合計で抑える。
 * 上限に当たった数え直しは始めない（呼んだ側が、プロセスをその待ち点で待たせ、燃料を受け取れる番ごとに試し直す。数え直しを飛ばして
 * プロセスを進めると、捨てたものを勘定に残したまま作り続けて RAM の上限で落ちるため）。1 つも持っていなければ、上限より大きくても許す
 * （1 台だけの大きなマシンが数え直せなくならないように）。
 *
 * 当たったものは、当たった順に並ぶ（[tryReserve] の `ticket`）。先に並んだものが数えられるまで、後から来たものは空いていても数えない
 * （小さい数え直しが追い越し続けて、大きい数え直しの台がいつまでも待たないように）。ただし、上限の [SMALL_DIVISOR] 分の 1 以下の小さい数え直しは、
 * 上限に収まれば、列に並んだものを追い越して数える（重い台が列にいる間、関係のない軽い台の待ち点が、重い数え直しが終わるまで秒〜十秒単位で
 * 止まらないように。小さいものは数個の区切りで終わり、途中の状態もすぐ返るので、列の先頭を待たせる時間は短い）。
 * 並んだまま数え直しをやめるときは [cancel] で外す。
 *
 * どのスレッドから呼んでもよい（末端のロック。カーネルロックの中からも呼ぶ）
 *
 * @param limit 上限のバイト数（呼ぶたびに読む。テストが差し替える）
 */
internal class GcRecountHeapBudget(private val limit: () -> Long) {
    private var reservedBytes = 0L
    private var walks = 0
    private var maxWalks = 0
    private val waiting = ArrayDeque<Any>()

    /**
     * [bytes] を数えられれば数えて `true`（返すときは [release]）。上限に当たったか、先に並んだものがいれば、[ticket] を列に並べて
     * （もう並んでいればそのまま）`false`。同じ数え直しは、試し直すたびに同じ [ticket] を渡す
     */
    @Synchronized
    fun tryReserve(bytes: Long, ticket: Any): Boolean {
        val ahead = waiting.firstOrNull()
        val max = limit()
        val overtaken = ahead != null && ahead !== ticket && bytes > max / SMALL_DIVISOR
        if (walks > 0 && (overtaken || reservedBytes + bytes > max)) {
            if (!waiting.any { it === ticket }) waiting.addLast(ticket)
            return false
        }
        if (ahead === ticket) {
            waiting.removeFirst()
        } else if (ahead != null) {
            // 持っているものがなく許したとき（walks == 0）は、列のどこにいても外す
            waiting.removeAll { it === ticket }
        }
        reservedBytes += bytes
        walks++
        if (walks > maxWalks) maxWalks = walks
        return true
    }

    /** [tryReserve] で数えた [bytes] を返す */
    @Synchronized
    fun release(bytes: Long) {
        check(walks > 0) { "数えていない数え直しを返した" }
        reservedBytes -= bytes
        walks--
    }

    /** 数えられずに並んでいた [ticket] を列から外す（数えずにやめたとき） */
    @Synchronized
    fun cancel(ticket: Any) {
        waiting.removeAll { it === ticket }
    }

    /** 今、途中の状態を持っている数え直しの数 */
    @get:Synchronized
    val walksNow: Int get() = walks

    /** 今数えているバイト数 */
    @get:Synchronized
    val reservedNow: Long get() = reservedBytes

    /** 今、上限に当たって並んでいる数え直しの数 */
    @get:Synchronized
    val waitingNow: Int get() = waiting.size

    /** 前に読んでからの、同時に持った数え直しの数の最大を読み、今の数に戻す */
    @Synchronized
    fun takeMaxWalks(): Int {
        val m = maxWalks
        maxWalks = walks
        return m
    }

    companion object {
        /** 上限のこの分の 1 以下の見積もりの数え直しは、列に並んだものを追い越して数える */
        const val SMALL_DIVISOR: Long = 64
    }
}
