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
 * 当たったものは、当たった順に並ぶ（[tryReserve] の `ticket`）。空きは列の順でなく、前にいる新しい並んだもの（[STALE_NANOS] の間に
 * 試し直したもの）の合計で使う（#1122）:
 * - 前に新しい並んだものがいない（先頭か、新しく来て列が空）なら、持っている量と合わせて上限に収まるか、1 つも持っていなければ取る。
 * - 前に新しい並んだものがいれば、持っている量 + 前にいる新しい並んだものの合計 + 自分が上限に収まるときだけ取る（前の分の空きを残す）。
 *   試し直す順（マシン・ワーカーの順で、列の順と合わない）によらず、全部が収まるなら同じ回りで全部取れる。
 * - 上限の [SMALL_DIVISOR] 分の 1 以下の小さい数え直しは、持っている量と合わせて上限に収まれば、前の分を残さずに追い越して取る
 *   （重い台が列にいる間、関係のない軽い台の待ち点が、重い数え直しが終わるまで秒〜十秒単位で止まらないように）。ただし、先頭が上限より大きいときと、
 *   先頭が先頭になってから [OVERTAKE_NANOS] たったときは追い越さない。幅は並んでからでなく先頭になってから測り、先頭が替わるたびに数え直す
 *   （並んでからだと、列の待ちが [OVERTAKE_NANOS] を超えて続く間は次の先頭がどれも幅を過ぎていて、追い越しが一度も効かない）。
 *   先頭になった時刻は、新しい並んだものの先頭として初めて見た時刻（先頭自身か後ろのものが試し直したとき）。
 *
 * 先頭が待つ時間の上限: 追い越しをやめた後は、後から来たものは先頭の分を残してしか取らないので、持っている量は返るたびに減り、
 * 「上限 − 先頭の量」以下になった次の試し直し（おおむね 1 tick）で先頭が取る。上限より大きい先頭は、誰も新しく取らないので、持っているものが
 * 全部返った次の試し直しで取る。どちらも「先頭になってから [OVERTAKE_NANOS] + 今持っているものが返るまで」で済む（列の k 番目のものは、
 * 前の先頭が取るたびに幅を数え直す分も待つ）。
 *
 * [STALE_NANOS] より長く試し直していない並んだもの（マシンの一時停止・quiesce の間は燃料待ちを起こさないので、試し直せない）は、
 * 先頭として後ろを止めず、前の合計にも入れない（止まった台が全部を止めないように。試し直せば、並んだ位置のまま先頭に戻り、
 * 先頭になった時刻は見るときに戻してあるので、幅を数え直す）。
 * 並んだまま数え直しをやめるときは [cancel] で外す。
 *
 * どのスレッドから呼んでもよい（末端のロック。カーネルロックの中からも呼ぶ）
 *
 * @param limit 上限のバイト数（呼ぶたびに読む。テストが差し替える）
 * @param nanoTime 最後に試し直した時刻・先頭になった時刻を読む時計（テストが差し替える）
 */
internal class GcRecountHeapBudget(private val limit: () -> Long, private val nanoTime: () -> Long = System::nanoTime) {
    private var reservedBytes = 0L
    private var walks = 0
    private var maxWalks = 0

    /**
     * 並んだもの（バイト数、最後に試し直した時刻、先頭になった時刻）。先頭になった時刻は、新しい並んだものの先頭として
     * 初めて見た（先頭自身が試し直した、または後ろから見た）時刻。長く試し直していないものは見るときに [UNSET] に戻す
     * （試し直して先頭に戻ったら、幅を数え直す）
     */
    private class Entry(var bytes: Long, var lastTry: Long, var headSince: Long = UNSET)

    /** 並んだ順（先頭が一番先） */
    private val waiting = ArrayDeque<Entry>()

    /** 並んだもの → その要素 */
    private val entries = IdentityHashMap<Any, Entry>()

    /**
     * [bytes] を数えられれば数えて `true`（返すときは [release]）。数えられなければ（上の規則）、[ticket] を列に並べて
     * （もう並んでいればそのまま）`false`。同じ数え直しは、試し直すたびに同じ [ticket] を渡す
     */
    @Synchronized
    fun tryReserve(bytes: Long, ticket: Any): Boolean {
        val t = nanoTime()
        val self = entries[ticket]
        if (self != null) {
            self.lastTry = t
            self.bytes = bytes
        }
        val max = limit()
        if (!admits(bytes, self, t, max)) {
            if (self == null) {
                val e = Entry(bytes, t)
                waiting.addLast(e)
                entries[ticket] = e
            }
            return false
        }
        if (self != null) remove(ticket)
        reservedBytes += bytes
        walks++
        if (walks > maxWalks) maxWalks = walks
        return true
    }

    /**
     * [bytes] を今取れるか。前にいる新しい並んだもの（[self] より前。[self] が `null` なら列の全部）を前から見て、
     * 合計が前の分を残せる量を超えたら、その時点で打ち切る（並んだものが多くても、1 回の手間は空きの分までで済む）
     */
    private fun admits(bytes: Long, self: Entry?, t: Long, max: Long): Boolean {
        // 前の分を残して取れる、前の合計の上限（負なら、持っている量と合わせて上限に収まらない）
        val room = max - bytes - reservedBytes
        val fits = room >= 0
        var head: Entry? = null
        var ahead = 0L
        for (e in waiting) {
            if (e === self) break
            if (t - e.lastTry > STALE_NANOS) {
                e.headSince = UNSET
                continue
            }
            if (head == null) head = e
            ahead += e.bytes
            if (ahead > room) break
        }
        if (head == null) {
            // 自分が先頭（前に新しい並んだものがいない）
            if (self != null && self.headSince == UNSET) self.headSince = t
            return walks == 0 || fits
        }
        if (head.headSince == UNSET) head.headSince = t
        if (ahead <= room) return true
        // 小さいものの追い越し
        return fits && bytes <= max / SMALL_DIVISOR && head.bytes <= max && t - head.headSince < OVERTAKE_NANOS
    }

    private fun remove(ticket: Any) {
        val e = entries.remove(ticket) ?: return
        val it = waiting.iterator()
        while (it.hasNext()) {
            if (it.next() === e) {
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
        /** 上限のこの分の 1 以下の見積もりの数え直しは、列に並んだものを追い越して数える（仮の値。確定は #251） */
        const val SMALL_DIVISOR: Long = 64

        /** 並んだものがこれより長く試し直していなければ、先頭として後ろを止めない（1 秒。20 tick。仮の値。確定は #251） */
        const val STALE_NANOS: Long = 1_000_000_000L

        /** 先頭が先頭になってからこれだけたったら、小さいものも追い越さない（1 秒。20 tick。仮の値。確定は #251。#1122） */
        const val OVERTAKE_NANOS: Long = 1_000_000_000L

        /** 先頭になった時刻が決まっていない */
        private const val UNSET: Long = Long.MIN_VALUE
    }
}
