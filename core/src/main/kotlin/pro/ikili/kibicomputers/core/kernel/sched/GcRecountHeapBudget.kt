package pro.ikili.kibicomputers.core.kernel.sched

import java.util.IdentityHashMap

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
 * （1 つも持っていないときも同じ。小さくない数え直しが追い越し続けて、先頭の台がいつまでも待たないように）。先頭は燃料を受け取れる番ごと
 * （おおむね tick ごと）に試し直すので、空いてから先頭が数えるまで、上限は最大 1 tick ほど使われないまま残る。
 * ただし、上限の [SMALL_DIVISOR] 分の 1 以下の小さい数え直しは、上限に収まれば、列に並んだものを追い越して数える（重い台が列にいる間、
 * 関係のない軽い台の待ち点が、重い数え直しが終わるまで秒〜十秒単位で止まらないように。小さいものは数個の区切りで終わり、途中の状態もすぐ返るので、
 * 列の先頭を待たせる時間は短い）。
 *
 * [STALE_NANOS] より長く試し直していない並んだもの（マシンの一時停止・quiesce の間は燃料待ちを起こさないので、試し直せない）は、
 * 先頭として後ろを止めない（止まった台が全部を止めないように。試し直せば、並んだ位置のまま先頭に戻る）。
 * 並んだまま数え直しをやめるときは [cancel] で外す。
 *
 * どのスレッドから呼んでもよい（末端のロック。カーネルロックの中からも呼ぶ）
 *
 * @param limit 上限のバイト数（呼ぶたびに読む。テストが差し替える）
 * @param nanoTime 並んだものが最後に試し直した時刻を読む時計（テストが差し替える）
 */
internal class GcRecountHeapBudget(private val limit: () -> Long, private val nanoTime: () -> Long = System::nanoTime) {
    private var reservedBytes = 0L
    private var walks = 0
    private var maxWalks = 0

    /** 並んだ順（先頭が一番先） */
    private val waiting = ArrayDeque<Any>()

    /** 並んだもの → 最後に試し直した時刻 */
    private val lastTry = IdentityHashMap<Any, Long>()

    /**
     * [bytes] を数えられれば数えて `true`（返すときは [release]）。上限に当たったか、先に並んだもの（[STALE_NANOS] の間に試し直したもの）が
     * いて [bytes] が小さくなければ、[ticket] を列に並べて（もう並んでいればそのまま）`false`。同じ数え直しは、試し直すたびに同じ [ticket] を渡す
     */
    @Synchronized
    fun tryReserve(bytes: Long, ticket: Any): Boolean {
        val t = nanoTime()
        val queued = lastTry.containsKey(ticket)
        if (queued) lastTry[ticket] = t
        val ahead = headFor(ticket, t)
        val max = limit()
        val overtaken = ahead != null && ahead !== ticket && bytes > max / SMALL_DIVISOR
        if (overtaken || (walks > 0 && reservedBytes + bytes > max)) {
            if (!queued) {
                waiting.addLast(ticket)
                lastTry[ticket] = t
            }
            return false
        }
        if (queued) remove(ticket)
        reservedBytes += bytes
        walks++
        if (walks > maxWalks) maxWalks = walks
        return true
    }

    /** 列の先頭として [ticket] の前を止めるもの（[ticket] 自身か、[STALE_NANOS] の間に試し直したものの最初）。いなければ `null` */
    private fun headFor(ticket: Any, t: Long): Any? {
        for (e in waiting) {
            if (e === ticket) return e
            if (t - lastTry.getValue(e) <= STALE_NANOS) return e
        }
        return null
    }

    private fun remove(ticket: Any) {
        if (lastTry.remove(ticket) == null) return
        val it = waiting.iterator()
        while (it.hasNext()) {
            if (it.next() === ticket) {
                it.remove()
                return
            }
        }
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
        remove(ticket)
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

        /** 並んだものがこれより長く試し直していなければ、先頭として後ろを止めない（1 秒。20 tick） */
        const val STALE_NANOS: Long = 1_000_000_000L
    }
}
