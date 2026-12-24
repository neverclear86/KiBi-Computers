package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.core.kernel.MachineScheduler
import pro.ikili.kibicomputers.core.kernel.hostFailureSite
import pro.ikili.kibicomputers.core.machine.isFatal
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 復元を始める順番待ち（#85、ADR 0085）。チャンクの読み込みで電源が入っていたケースを積み、tick ごとに
 * [MachineSaveConfig.restoresPerTick] 台まで始める。その ID の書き込みが終わっていない台は、終わるまで後回しにする。待ちに期限はない
 * （時間切れで状態を捨てない。#1273）。書き込みの仕事は成功・失敗・断りのどれでも終わったと数えるので、列が進む限り待ちは終わり、
 * 書けなかったときは置き場が直下の世代に落とす（ADR 0084 の規則 9）。
 * 書き込みの終わりは止まらずに確かめる（[MachineSaveStore.awaitRestorable] に 0 を渡す。`owner.bin` だけの書き込みは待たない。#585）ので、メインスレッドを止めない。
 * 書き込みを最も長く待つ台が [LONG_WAIT_NANOS] を超えたら、台数・最長の秒数・列が進んでいるかを WARNING に出す（[WAIT_WARNING_INTERVAL_NANOS] に1本まで）。
 *
 * 書き込みを [NOTICE_WAIT_NANOS] より長く待つ台は、[SlowWriteListener] に渡す（プレイヤーに待っていることを見せる口。#1351）。
 * 知らせられたら待ち 1 回につき 1 回だけで、今は知らせる先がなければ、[NOTICE_RETRY_NANOS] より後にもう一度渡す。
 * 知らせは、始める順番・台数の枠に影響しない。
 *
 * 始める処理（[Starter]。接続層）が投げても、ほかの台の開始は続ける（#785。ADR 0044 と同じ考え方）。投げた台は積み直さず、
 * 例外はログに出して捨てる。ログは列全体で、投げた場所ごとに最初の1回だけ WARNING とスタックトレースにし、同じ場所の繰り返しは
 * DEBUG にする（1,000 台が同じ不具合で投げてもログを埋めない）。台を書いた WARNING を省いた台があれば、投げた台数と省いた内訳を数えた
 * WARNING を足す（既定のログレベルでも、何台が残ったか分かる）。数の WARNING は時間で間引く（最初の1本はすぐ、以後は
 * [SUMMARY_INTERVAL_NANOS] に1本まで。間の分は足し合わせて次の1本に書く）ので、本数は台数にも tick ごとの台数の上限にも比例しない。
 * どの台かは [describe] で書く（位置・ディメンション・ID）。JVM の致命的なエラー（[isFatal]）は捨てずに投げ、まだ始めていない台は
 * 列に戻して次の tick に回す。
 *
 * スレッド: メインスレッドだけで使う。
 *
 * @param T 積むもの（接続層のブロックエンティティ）
 * @param slowWriteListener 書き込みを長く待つ台の知らせ先（なければ知らせない）
 * @param describe ログに出す台の書き方（位置・ディメンション・ID など。既定は `toString`）。投げたら `toString` に戻す
 */
@ApiStatus.Internal
public class RestoreQueue<T : Any>(
    private val slowWriteListener: SlowWriteListener<T>? = null,
    private val describe: (T) -> String = { it.toString() },
) {
    /** 始める（[tick] から） */
    public fun interface Starter<T> {
        /** [target] の復元を始める */
        public fun start(target: T)
    }

    /** 書き込みの終わりを長く待つ台の知らせ（#1351） */
    public fun interface SlowWriteListener<T> {
        /**
         * [target] が書き込みの終わりを長く待っている。知らせた（もう渡さなくてよい）なら `true`、今は知らせる先がないなら `false`
         * （間を置いてもう一度渡す）。`true` を返すか投げた後は、外して積み直すまで渡さない
         */
        public fun onSlowWrite(target: T): Boolean
    }

    private class Entry(val id: UUID?, val since: Long) {
        /** [slowWriteListener] に次に渡すのは、この時刻（[tick] の `nowNanos`）を過ぎてから */
        var noticeAt = since + NOTICE_WAIT_NANOS

        /** [slowWriteListener] に渡し終えたか */
        var noticed = false
    }

    /** 列から見つけた台（この tick に始める・知らせる） */
    private class Found<T>(val target: T, val entry: Entry)

    private val entries = LinkedHashMap<T, Entry>()

    /** スタックトレースを出した、開始の例外の投げた場所（[hostFailureSite]。[clear] で消す。#785） */
    private val tracedSites = HashSet<List<Any>>()

    /** 場所の数が上限に達したことを WARNING で知らせたか（[clear] で戻す） */
    private var traceLimitReported = false

    /** まだ数の WARNING に書いていない、開始が投げた台の数（[reportFailureSummary]） */
    private val pending = Failures()

    /** 最後に数の WARNING を出した時刻（[tick] の `nowNanos`）。まだ出していなければ `null`（[clear] で戻す） */
    private var lastSummaryNanos: Long? = null

    /** 最後に、書き込みの長い待ちの WARNING を出した時刻（[tick] の `nowNanos`）。まだ出していなければ `null`（[clear] で戻す） */
    private var lastWaitWarningNanos: Long? = null

    /** [slowWriteListener] が投げたことを WARNING で知らせたか（[clear] で戻す） */
    private var noticeFailureReported = false

    /** 最後に見た [MachineSaveStore.finishedCount]。まだ見ていなければ `null`（[clear] と、列が空になったときに戻す） */
    private var seenFinished: Long? = null

    /** [seenFinished] が最後に増えた時刻。見始めてからまだ増えていなければ `null`（[seenFinished] と一緒に戻す） */
    private var lastFinishNanos: Long? = null

    /** 待っている台数 */
    public val size: Int get() = entries.size

    /** [target] を積む（もう積んであれば何もしない）。[id] はその ID（なければ `null`。書き込みを待たない） */
    public fun offer(target: T, id: UUID?, nowNanos: Long) {
        entries.putIfAbsent(target, Entry(id, nowNanos))
    }

    /** [target] を外す（アンロード・電源を切った・壊したなど）。積んであれば `true` */
    public fun remove(target: T): Boolean = entries.remove(target) != null

    /** [target] を積んでいるか */
    public operator fun contains(target: T): Boolean = target in entries

    /**
     * すべて外す。ログの間引きの記録も消す（サーバーの起動ごとに、最初の WARNING がまた出る）。まだ書いていない数の WARNING は、
     * 間を待たずにここで出す
     */
    public fun clear() {
        flushSummary()
        lastSummaryNanos = null
        lastWaitWarningNanos = null
        forgetProgress()
        entries.clear()
        tracedSites.clear()
        traceLimitReported = false
        noticeFailureReported = false
    }

    /**
     * 積んだ順に、[config] の台数まで [starter] で始める。[store] があれば、その ID の書き込みが終わっていない台は、終わるまで後回しにする
     * （何分たっても始めない。#1273）。
     *
     * [starter] が投げても、残りの台は始める。投げた台は列から外したまま積み直さない（例外はログに出して捨てる。#785）。
     * ただし JVM の致命的なエラー（[isFatal]）は、まだ始めていない台を列に戻してから投げる（積んだ時刻は元のまま）。
     *
     * 始めた後に、書き込みを長く待っている台を [slowWriteListener] に渡す（1 tick に [NOTICES_PER_TICK] 台まで。残りは次の tick。
     * 見回りは上限の台数を始めた所で終わるので、その後ろの台も次の tick 以降になる）。
     *
     * @return 始めた台数（[starter] が投げた台も含む。その tick の上限の枠は使ったため）
     */
    public fun tick(nowNanos: Long, store: MachineSaveStore?, config: MachineSaveConfig, starter: Starter<T>): Int {
        if (entries.isEmpty()) {
            // 列が空でも、間引いて残した数の WARNING は間が過ぎたら出す
            if (pending.omitted > 0) reportFailureSummary(nowNanos)
            forgetProgress()
            return 0
        }
        if (store != null) observeProgress(store, nowNanos)
        var started = 0
        var longestWaitNanos = 0L
        val it = entries.entries.iterator()
        val ready = ArrayList<Found<T>>()
        val slow = ArrayList<Found<T>>()
        while (it.hasNext() && started < config.restoresPerTick) {
            val (target, entry) = it.next()
            if (store != null && isWriting(entry, store)) {
                longestWaitNanos = maxOf(longestWaitNanos, nowNanos - entry.since)
                if (!entry.noticed && nowNanos - entry.noticeAt > 0 && slow.size < NOTICES_PER_TICK) slow += Found(target, entry)
                continue
            }
            it.remove()
            ready += Found(target, entry)
            started++
        }
        // 始める処理が積み直しても（同じ tick の中）、回っている列を壊さないように、外してから呼ぶ
        var next = 0
        try {
            while (next < ready.size) {
                val r = ready[next++]
                try {
                    starter.start(r.target)
                } catch (t: Throwable) {
                    if (isFatal(t)) throw t
                    pending.add(reportStartFailure(r.target, t))
                }
            }
            reportFailureSummary(nowNanos)
        } catch (t: Throwable) {
            // ここまで来るのは致命的なエラーだけ: まだ始めていない台を次の tick に回す（投げた台は途中まで始めたので戻さない。
            // ループの中で積み直された台は上書きしない）
            for (j in next until ready.size) entries.putIfAbsent(ready[j].target, ready[j].entry)
            reportFailureSummary(nowNanos)
            throw t
        }
        if (store != null && longestWaitNanos > LONG_WAIT_NANOS) reportLongWait(nowNanos, store)
        noticeSlowWrites(nowNanos, slow)
        return started
    }

    /** [slow] の台を [slowWriteListener] に渡す。投げてもほかの台は続け、WARNING は [clear] までに 1 回だけ（致命的なエラーは投げる） */
    private fun noticeSlowWrites(nowNanos: Long, slow: List<Found<T>>) {
        val listener = slowWriteListener ?: return
        for (s in slow) {
            // 始める処理やほかの台の知らせが外した・積み直した
            if (entries[s.target] !== s.entry) continue
            // 投げた台を tick ごとに繰り返さないように、先に印を立てる
            s.entry.noticed = true
            try {
                if (!listener.onSlowWrite(s.target)) {
                    s.entry.noticed = false
                    s.entry.noticeAt = nowNanos + NOTICE_RETRY_NANOS
                }
            } catch (t: Throwable) {
                if (isFatal(t)) throw t
                reportNoticeFailure(s.target, t)
            }
        }
    }

    private fun reportNoticeFailure(target: T, t: Throwable) {
        if (noticeFailureReported) return
        noticeFailureReported = true
        try {
            val message = "書き込みの終わりを待つ台の知らせが例外を投げた（復元は続ける。以後の知らせの例外はログに出さない）: ${nameOf(target)}: $t"
            LOG.log(System.Logger.Level.WARNING, message, t)
        } catch (e: Throwable) {
            // ログに出せない（例外の toString が投げたなど）: 捨てる
            if (isFatal(e)) throw e
        }
    }

    /** [entry] の ID の、復元を待たせる書き込みが残っているか（待たずに見る） */
    private fun isWriting(entry: Entry, store: MachineSaveStore): Boolean = entry.id != null && !store.awaitRestorable(entry.id, 0)

    /** 書き込みの列の仕事が終わった時刻を覚える（[reportLongWait] が、列が進んでいるかを書くため） */
    private fun observeProgress(store: MachineSaveStore, nowNanos: Long) {
        val finished = store.finishedCount
        if (seenFinished == finished) return
        if (seenFinished != null) lastFinishNanos = nowNanos
        seenFinished = finished
    }

    private fun forgetProgress() {
        seenFinished = null
        lastFinishNanos = null
    }

    /**
     * 書き込みの終わりを長く待っている台があることを WARNING で知らせる（#1273。待ちに期限がないので、ディスクが返らないときに気付く口）。
     * 前の1本から [WAIT_WARNING_INTERVAL_NANOS] が過ぎるまでは何もしない。列を全部見て数えるのは、出すときだけにする。tick の中の見回りは
     * 上限の台数を始めた所で終わるので、復元が上限まで進んでいる tick には、後ろの長い待ちに気付かないことがある（次に余った tick で出る）。
     * tick ごとの上限の枠を待っているだけの台は数えない
     */
    private fun reportLongWait(nowNanos: Long, store: MachineSaveStore) {
        val last = lastWaitWarningNanos
        if (last != null && nowNanos - last < WAIT_WARNING_INTERVAL_NANOS) return
        var count = 0
        var longest = 0L
        for (entry in entries.values) {
            if (!isWriting(entry, store)) continue
            count++
            longest = maxOf(longest, nowNanos - entry.since)
        }
        // 見ている間に書き終わった
        if (count == 0) return
        lastWaitWarningNanos = nowNanos
        val idle = lastFinishNanos?.let { nowNanos - it }
        val progress = if (idle != null && idle <= LONG_WAIT_NANOS) "進んでいる" else "止まっている"
        val since = if (idle == null) "待ち始めてから終わった仕事がない" else "最後に仕事が終わってから ${TimeUnit.NANOSECONDS.toSeconds(idle)} 秒"
        LOG.log(
            System.Logger.Level.WARNING,
            "復元の順番待ち: 保存の書き込みの終わりを待つ台が $count 台、最長 ${TimeUnit.NANOSECONDS.toSeconds(longest)} 秒。" +
                "書き込みの列は$progress（$since）。残りの仕事 ${store.pendingCount} 件。書き終わったら復元を始める（電源を切ると、保存した状態から戻さない）",
        )
    }

    /** 開始が投げた台をログにどう出したか（[reportStartFailure]） */
    private enum class Logged {
        /** 台と例外を書いた WARNING を出した */
        DETAILED,

        /** 既に WARNING を出した場所の繰り返し（台は DEBUG） */
        REPEATED,

        /** 場所の数が上限に達した後の新しい場所（台は DEBUG） */
        OVER_LIMIT,

        /** ログに出す処理が投げた（台はどこにも出ていない） */
        UNLOGGED,
    }

    /** 開始が投げた台数と、ログへの出し方ごとの内訳（前の数の WARNING から足し合わせる） */
    private class Failures {
        var count = 0
        var detailed = 0
        var repeated = 0
        var overLimit = 0
        var unlogged = 0

        /** 台を書いた WARNING を省いた台数 */
        val omitted: Int get() = count - detailed

        fun add(logged: Logged) {
            count++
            when (logged) {
                Logged.DETAILED -> detailed++
                Logged.REPEATED -> repeated++
                Logged.OVER_LIMIT -> overLimit++
                Logged.UNLOGGED -> unlogged++
            }
        }

        fun reset() {
            count = 0
            detailed = 0
            repeated = 0
            overLimit = 0
            unlogged = 0
        }
    }

    /** [target] の書き方（[describe]。投げたら `toString`、それも投げたらクラス名） */
    private fun nameOf(target: T): String {
        try {
            return describe(target)
        } catch (e: Throwable) {
            if (isFatal(e)) throw e
        }
        return try {
            target.toString()
        } catch (e: Throwable) {
            if (isFatal(e)) throw e
            target.javaClass.name
        }
    }

    /**
     * 台を書いた WARNING を省いた台があれば、投げた台数とその内訳の WARNING を出す（既定のログレベルでも、何台が残ったか分かるように。
     * #785）。時間で間引く: まだ1本も出していなければすぐ出し、以後は前の1本から [SUMMARY_INTERVAL_NANOS] が過ぎるまで足し合わせて待つ。
     * 台の特定は、場所ごとの最初の WARNING と DEBUG が受け持つ。
     */
    private fun reportFailureSummary(nowNanos: Long) {
        if (pending.omitted <= 0) return
        val last = lastSummaryNanos
        if (last != null && nowNanos - last < SUMMARY_INTERVAL_NANOS) return
        lastSummaryNanos = nowNanos
        flushSummary()
    }

    /** まだ書いていない数を WARNING に出して、数え直す（省いた台がなければ何もしない） */
    private fun flushSummary() {
        val f = pending
        if (f.omitted <= 0) {
            f.reset()
            return
        }
        try {
            val parts = ArrayList<String>(3)
            if (f.repeated > 0) parts += "既に WARNING を出した場所の繰り返し ${f.repeated} 台"
            if (f.overLimit > 0) parts += "場所の数が上限に達した後の新しい場所 ${f.overLimit} 台"
            val debug = if (parts.isEmpty()) "" else parts.joinToString("、") + "（台は DEBUG に出る）"
            val unlogged = if (f.unlogged > 0) "ログに出す処理が投げて台を書けなかったもの ${f.unlogged} 台" else ""
            val detail = listOf(debug, unlogged).filter { it.isNotEmpty() }.joinToString("、")
            LOG.log(
                System.Logger.Level.WARNING,
                "順番待ちの復元: 前の数の報告から（初回はサーバーの開始から）${f.count} 台の開始が例外を投げた（積み直さない）。" +
                    "台と例外を書いた WARNING は ${f.detailed} 件。省いた ${f.omitted} 台の内訳: $detail",
            )
        } catch (e: Throwable) {
            if (isFatal(e)) throw e
        } finally {
            f.reset()
        }
    }

    /**
     * [starter][Starter] が [target] で投げた [t] をログに出す（投げた場所ごとに最初の1回だけ WARNING。#785）。
     *
     * @return ログへの出し方
     */
    private fun reportStartFailure(target: T, t: Throwable): Logged {
        try {
            val name = nameOf(target)
            val site = hostFailureSite(SITE_KIND, t, MachineScheduler.HOST_FAILURE_FRAMES)
            if (site in tracedSites) {
                if (LOG.isLoggable(System.Logger.Level.DEBUG)) {
                    LOG.log(System.Logger.Level.DEBUG, "順番待ちの復元の開始がまた例外を投げた（捨てて続ける）: $name: $t")
                }
                return Logged.REPEATED
            }
            if (tracedSites.size < MachineScheduler.HOST_FAILURE_TRACE_LIMIT) {
                tracedSites += site
                val message = "順番待ちの復元の開始が例外を投げた（その台は積み直さず、ほかの台は続ける。同じ場所の繰り返しは DEBUG）: $name: $t"
                LOG.log(System.Logger.Level.WARNING, message, t)
                return Logged.DETAILED
            } else if (!traceLimitReported) {
                traceLimitReported = true
                val message = "順番待ちの復元の開始が例外を投げた（その台は積み直さず、ほかの台は続ける。スタックトレースを出した場所の数が" +
                    "上限に達したので、スタックトレースは省き、以後の新しい場所は DEBUG）: $name: $t"
                LOG.log(System.Logger.Level.WARNING, message)
                return Logged.DETAILED
            } else if (LOG.isLoggable(System.Logger.Level.DEBUG)) {
                LOG.log(System.Logger.Level.DEBUG, "順番待ちの復元の開始が別の場所で例外を投げた（捨てて続ける）: $name: $t")
            }
            return Logged.OVER_LIMIT
        } catch (e: Throwable) {
            // ログに出せない（例外の toString が投げたなど）: 捨てる。致命的なエラーは投げる
            if (isFatal(e)) throw e
            return Logged.UNLOGGED
        }
    }

    private companion object {
        private val LOG: System.Logger = System.getLogger("kibicomputers.persist")

        /** 投げた場所のキーの種類（[hostFailureSite]） */
        private const val SITE_KIND = "restore-start"

        /** 書き込みをこれより長く待つ台を知らせる（[noticeSlowWrites]。#1351） */
        private val NOTICE_WAIT_NANOS: Long = TimeUnit.SECONDS.toNanos(2)

        /** 知らせる先がなかった台を、次に渡すまでの間 */
        private val NOTICE_RETRY_NANOS: Long = TimeUnit.SECONDS.toNanos(2)

        /**
         * 1 tick に知らせる台数の上限（多数の台がまとめて待つときに、画面への書き込みを 1 tick に集めない）。渡し直す台もこの枠を使うが、
         * [NOTICE_RETRY_NANOS] の間（20 TPS で 40 tick）に 2,560 台まで回るので、後ろの台も順が来る
         */
        private const val NOTICES_PER_TICK = 64

        /** 数の WARNING の間（[reportFailureSummary]）。1分に1本まで */
        private val SUMMARY_INTERVAL_NANOS: Long = TimeUnit.MINUTES.toNanos(1)

        /** 書き込みをこれより長く待つ台があれば、WARNING を出す（[reportLongWait]）。仕事がこれより長く終わらなければ、列が止まっていると書く */
        private val LONG_WAIT_NANOS: Long = TimeUnit.SECONDS.toNanos(10)

        /** 書き込みの長い待ちの WARNING の間（[reportLongWait]）。1分に1本まで */
        private val WAIT_WARNING_INTERVAL_NANOS: Long = TimeUnit.MINUTES.toNanos(1)
    }
}
