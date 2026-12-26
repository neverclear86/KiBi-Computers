package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.ArrayDeque
import java.util.Queue
import java.util.concurrent.TimeUnit

/** 自分を積み直す仕事の列を流しきる（[TaskQueueDrain]。#540・#1288） */
@Timeout(10, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
class TaskQueueDrainTest {
    @Test
    fun `列がなければ、何も進めずに空とする`() {
        assertTrue(TaskQueueDrain.drain(null, Long.MIN_VALUE) { error("呼ばない") })
    }

    @Test
    fun `積み直す仕事は、メインスレッドの仕事を進めると終わる`() {
        val queue: Queue<Runnable> = ArrayDeque()
        var steps = 0
        var runs = 0
        queue += object : Runnable {
            override fun run() {
                runs++
                if (steps < 3) queue += this
            }
        }
        assertTrue(TaskQueueDrain.drain(queue, System.nanoTime() + TimeUnit.MINUTES.toNanos(5)) { steps++ < 3 })
        assertEquals(2, runs)
        assertTrue(queue.isEmpty())
    }

    @Test
    fun `期限を過ぎたら、積み直す仕事を残して諦める`() {
        val queue: Queue<Runnable> = ArrayDeque()
        var runs = 0
        queue += object : Runnable {
            override fun run() {
                runs++
                queue += this
            }
        }
        assertFalse(TaskQueueDrain.drain(queue, System.nanoTime()) { false })
        assertEquals(1, runs)
        assertEquals(1, queue.size)
    }
}
