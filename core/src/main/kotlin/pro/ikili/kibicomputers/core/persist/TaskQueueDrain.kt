package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus
import java.util.Queue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/**
 * 自分を積み直すことのある仕事の列を、メインスレッドの仕事を進めながら流しきる（#540。サーバーの停止の前の、ゲームの外す仕事の列）。
 *
 * 積み直す仕事は、ほかの仕事（メインスレッドで進む段）が終わるまで積み直し続けるので、列だけを回すと抜けられない。
 */
@ApiStatus.Internal
public object TaskQueueDrain {
    /** 何も進まなかったときに、ほかのスレッドを待つ1回の時間 */
    private val IDLE_NANOS = TimeUnit.MILLISECONDS.toNanos(1)

    /** メインスレッドの仕事を 1 つ進める */
    public fun interface MainThreadTasks {
        /** 進めたら `true`、進める仕事がなければ `false` */
        public fun runOne(): Boolean
    }

    /**
     * [queue] を、空になるか [deadline]（`System.nanoTime` の値）を過ぎるまで流す。メインスレッドで呼ぶ。
     * [queue] が `null`（列を別の仕組みに替える MOD が入っている。#1288）なら、流すものがない
     *
     * @return 列が空になった
     */
    @JvmStatic
    public fun drain(queue: Queue<Runnable>?, deadline: Long, mainThread: MainThreadTasks): Boolean {
        if (queue == null) return true
        while (true) {
            // 今ある分だけ流す（積み直された分は、メインスレッドの仕事を進めてから流す）
            for (i in 0 until queue.size) {
                val task = queue.poll() ?: break
                task.run()
            }
            if (queue.isEmpty()) return true
            var progressed = false
            while (mainThread.runOne()) progressed = true
            if (queue.isEmpty()) return true
            if (System.nanoTime() >= deadline) return false
            if (!progressed) LockSupport.parkNanos(IDLE_NANOS)
        }
    }
}
