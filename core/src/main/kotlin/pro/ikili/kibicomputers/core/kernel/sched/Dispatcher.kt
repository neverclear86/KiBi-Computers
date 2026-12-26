package pro.ikili.kibicomputers.core.kernel.sched

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import java.util.function.LongSupplier

/**
 * ディスパッチャー（`KiBi-dispatcher`。スケジューラに1本）。
 *
 * `tick()`（と quiesce の解除）から知らせを受け、燃料待ちのプロセスがいるマシンの列だけを見直して、
 * 燃料待ち（step の途中で燃料切れの処理の中にいるスレッドと、境目で燃料を待つスレッドを持たないプロセス）を起こす・CPU の待ち行列に入れ直す。
 * メインスレッドは燃料待ちを起こさない（1,000 台が燃料待ちのとき、起こす処理がメインスレッドの tick に乗るため）。
 *
 * 列の先頭は見直すたびにずらす（マシン間の公平さ。サーバー全体の燃料の配分は #205。マシンの中の順番は ADR 0047）。
 *
 * このスレッドが終わると全台の燃料待ちが止まるので、例外（ヒープ不足や不具合）では終わらない（#1327）。マシンは、[dispatch] が
 * 「もう待ちはない」と返したときだけ列から外す。投げたマシンと、途中で投げて見ていないマシンは列に残り、次の知らせ（次の tick）にやり直す
 *
 * @param M マシン
 * @param now 今の tick の番号（失敗の記録を間引くのに使う）
 * @param dispatch カーネルロックを取って、そのマシンの燃料待ちを起こし、まだ待ちが残っているかを返す。列のロックの外で呼ぶ
 */
internal class Dispatcher<M : Any>(
    stackBytes: Long,
    private val now: LongSupplier,
    private val log: System.Logger = LOG,
    private val dispatch: (M) -> Boolean,
) {
    private val lock = ReentrantLock()
    private val condition = lock.newCondition()

    /** 新しく入ったマシン（列のロック）。見直すときに [work] の後ろへ移す */
    private val pending = ArrayList<M>()
    private var signaled = false
    private var closed = false

    /** 燃料待ちのいるマシン。ディスパッチャーのスレッドだけが触る。`null` は外したもの（1 周の終わりに詰める） */
    private val work = ArrayList<M?>()

    /** [work] の長さ（[size] のため） */
    @Volatile
    private var workSize = 0
    private var rotation = 0

    /** 前の記録からの失敗の数と、前に記録した tick（[noteFailure] のモニターの中） */
    private var unreported = 0L
    private var lastReportTick = 0L

    /** 起こした数（数え口。起こす側のマシンが足す） */
    val woken: AtomicLong = AtomicLong()

    /** 例外を受け止めた回数（数え口。#1327） */
    val failures: AtomicLong = AtomicLong()

    /** 確保の失敗を作るための口（テスト用。#1327）。[Stage] の所で呼ぶ */
    @Volatile
    var atStage: ((Stage) -> Unit)? = null

    /** [atStage] を呼ぶ所 */
    enum class Stage {
        /** 新しいマシンを [pending] に入れる前（列のロックの中。[add] を呼んだスレッド） */
        ADD,

        /** 新しく入ったマシンを [work] へ移す前（列のロックの中） */
        MERGE,

        /** 1 周の途中（マシン 1 つを見る前。[dispatch] の外） */
        SWEEP,
    }

    val thread: Thread = KernelThread("KiBi-dispatcher", stackBytes) { loop() }

    fun start() = thread.start()

    /** 燃料待ちのいるマシンの列に入れる。カーネルロックの中から呼んでよい（列のロックは末端） */
    fun add(machine: M) {
        lock.withLockValue {
            atStage?.invoke(Stage.ADD)
            pending.add(machine)
        }
    }

    /** 列の長さ（テスト用） */
    val size: Int get() = lock.withLockValue { pending.size + workSize }

    /** 列を見直す */
    fun signal() {
        lock.withLockValue {
            signaled = true
            condition.signal()
        }
    }

    fun close() {
        lock.withLockValue {
            closed = true
            condition.signal()
        }
    }

    private fun loop() {
        while (true) {
            try {
                if (!awaitSignal()) return
                try {
                    mergePending()
                } catch (t: Throwable) {
                    // 新しく入ったマシンは pending に残る。前からいるマシンの見直しは進める
                    noteFailure(t)
                }
                sweep()
            } catch (t: Throwable) {
                noteFailure(t)
                // 待つこと自体が失敗し続けても（確保できないなど）、CPU を占有しない
                LockSupport.parkNanos(FAILURE_PAUSE_NANOS)
            }
        }
    }

    /** 知らせを待つ。閉じたら `false` */
    private fun awaitSignal(): Boolean = lock.withLockValue {
        while (!signaled && !closed) condition.awaitUninterruptibly()
        signaled = false
        !closed
    }

    /** 新しく入ったマシンを [work] へ移す。投げたときは、どちらの列も元のまま */
    private fun mergePending() = lock.withLockValue {
        if (pending.isEmpty()) return
        atStage?.invoke(Stage.MERGE)
        work.addAll(pending)
        pending.clear()
        workSize = work.size
    }

    /** [work] を 1 周する。マシンを列から出さずに見るので、どこで投げても、外すと決めていないマシンは残る */
    private fun sweep() {
        val count = work.size
        if (count == 0) return
        val start = Math.floorMod(rotation++, count)
        for (k in 0 until count) {
            val i = (start + k) % count
            val machine = work[i] ?: continue
            atStage?.invoke(Stage.SWEEP)
            val remaining = try {
                dispatch(machine)
            } catch (t: Throwable) {
                noteFailure(t)
                true
            }
            if (!remaining) work[i] = null
        }
        // その場で詰める（新しい確保をしない）
        work.removeAll { it == null }
        workSize = work.size
    }

    /**
     * 失敗を数え、間引いて WARNING に出す（最初の 1 回と、続いている間は [REPORT_INTERVAL_TICKS] tick に 1 回まで）。
     * 投げない（ヒープ不足の間は、ログも出せないことがある）。ディスパッチャーのほかに、燃料待ちを起こすほかのスレッドも呼ぶ
     * （[pro.ikili.kibicomputers.core.kernel.Machine.wakeFuelWaitersLocked]）
     */
    @Synchronized
    fun noteFailure(failure: Throwable) {
        try {
            val total = failures.incrementAndGet()
            unreported++
            val tick = now.asLong
            if (total > 1 && tick - lastReportTick < REPORT_INTERVAL_TICKS) return
            lastReportTick = tick
            val since = unreported
            unreported = 0
            log.log(
                System.Logger.Level.WARNING,
                "燃料待ちを起こす途中で例外が起きた（前の記録からの失敗 $since 回、累計 $total 回）。起こせなかった待ち手は列に残し、次の tick にやり直す。" +
                    "続いている間は、$REPORT_INTERVAL_TICKS tick に 1 回だけ記録する",
                failure,
            )
        } catch (_: Throwable) {
        }
    }

    private companion object {
        private val LOG: System.Logger = System.getLogger("kibicomputers.kernel")

        /** 失敗を記録する間（1分 = 1,200 tick。運用の値。`PermitPool` の要約と同じ間） */
        private const val REPORT_INTERVAL_TICKS = 1200L

        /** 1 周の外で失敗した後の休み（1 tick。運用の値） */
        private val FAILURE_PAUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(50)
    }
}
