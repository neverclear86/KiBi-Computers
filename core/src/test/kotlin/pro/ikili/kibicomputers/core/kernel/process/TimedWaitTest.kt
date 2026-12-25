package pro.ikili.kibicomputers.core.kernel.process

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.Harness
import pro.ikili.kibicomputers.core.kernel.Machine
import pro.ikili.kibicomputers.core.kernel.MachineEnvironment
import pro.ikili.kibicomputers.core.kernel.ResourceLimitException
import pro.ikili.kibicomputers.core.kernel.TestDriver
import pro.ikili.kibicomputers.core.kernel.emptyModule
import pro.ikili.kibicomputers.core.kernel.spawnTest
import pro.ikili.kibicomputers.core.kernel.stateOf
import pro.ikili.kibicomputers.core.kernel.tickUntilTrue
import pro.ikili.kibicomputers.core.kernel.time.ManualClock
import pro.ikili.kibicomputers.core.kernel.time.ManualTimerService
import pro.ikili.kibicomputers.core.kernel.time.Timer
import pro.ikili.kibicomputers.core.kernel.time.TimerLimits
import pro.ikili.kibicomputers.core.kernel.wait.WaitKey
import pro.ikili.kibicomputers.core.kernel.withLockValue
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * p1 と p2 が共有する待つ輪 [awaitTimed]（#1216）。巻き戻す道のタイマーの渡し方・合わせ直し・閉じ方と、タイマーを動かせないときの
 * 扱い（層が渡す値か、投げ直し）を、本体から直に呼んで確かめる（`ctx.block` の道は p1・p2 の poll のテストが見る）
 */
class TimedWaitTest {
    private val limit = Duration.ofSeconds(30)
    private val ms = 1_000_000L

    private class Env {
        val clock = ManualClock()
        val timers = ManualTimerService(clock)
        val h = Harness(timers = timers)
        val env: MachineEnvironment = MachineEnvironment.builder().clock(clock).build()
        val m: Machine = h.machine(environment = env)
        val errors: MutableList<Throwable> = CopyOnWriteArrayList()

        /** マシンにあるタイマーのオブジェクトの数（ハンドルのタイマーも数える） */
        fun timerObjects(): Int {
            var n = 0
            m.lock.withLockValue { m.kernel.objects.forEachObject { if (it is Timer) n++ } }
            return n
        }

        /** 本体の中の失敗を [errors] に入れる */
        fun guard(body: () -> StepResult): StepResult = try {
            body()
        } catch (t: Throwable) {
            errors += t
            StepResult.Exit(1)
        }

        fun run(driver: TestDriver, between: (Int) -> Unit = {}) {
            val pid = m.spawnTest(h.program(emptyModule()), driver)
            between(pid)
            h.tickUntilTrue("終わらない") { m.stateOf(pid).isTerminal }
            errors.firstOrNull()?.let { throw it }
            assertEquals(ProcessState.EXITED, m.stateOf(pid))
        }
    }

    private fun env(block: (Env) -> Unit) {
        val e = Env()
        e.h.use { block(e) }
    }

    /** 巻き戻せる形で 1 回だけ呼び、[unwind] に渡されたものを [handed] に入れる */
    private fun ProcessContext.unwindOnce(
        inherited: WaitKey?,
        handed: MutableList<Pair<List<WaitKey>, WaitKey?>>,
        step: () -> WaitStep<String>,
    ): String? = awaitTimed(inherited, true, { keys, timer -> handed += keys to timer }) { step() }

    /** タイマーの上限まで、ハンドルのタイマーを動かす */
    private fun ProcessContext.armAllTimers(): List<Int> = List(TimerLimits.MAX_ARMED_TIMERS) { createTimer().also { setTimer(it, 60_000 * ms) } }

    @Test
    fun `巻き戻す道は、そろっていれば値を返し、まだなら開いたタイマーを閉じずに渡す`() = timeout(limit) {
        env { e ->
            e.run(
                TestDriver(ProcessKind.WAIT_POINT) { ctx ->
                    e.guard {
                        val handed = ArrayList<Pair<List<WaitKey>, WaitKey?>>()
                        assertEquals("ok", ctx.unwindOnce(null, handed) { WaitStep.Ready("ok") })
                        assertEquals(0, handed.size)
                        assertEquals(0, e.timerObjects())

                        val deadline = ctx.monotonicNanos() + 1_000 * ms
                        assertNull(ctx.unwindOnce(null, handed) { WaitStep.Pending(emptyList(), deadline) })
                        val (keys, timer) = handed.single()
                        assertNotNull(timer)
                        assertEquals(listOf(timer), keys)
                        assertEquals(1, e.timerObjects(), "渡したタイマーは閉じない")
                        ctx.closeWaitTimer(timer!!)
                        assertEquals(0, e.timerObjects())
                        StepResult.Exit(0)
                    }
                },
            )
        }
    }

    @Test
    fun `巻き戻す道でタイマーを動かせないときは、層が渡した値を返すか投げ直し、タイマーを残さない`() = timeout(limit) {
        env { e ->
            e.run(
                TestDriver(ProcessKind.WAIT_POINT) { ctx ->
                    e.guard {
                        ctx.armAllTimers()
                        val handed = ArrayList<Pair<List<WaitKey>, WaitKey?>>()
                        val deadline = ctx.monotonicNanos() + 1_000 * ms
                        // p2: 期限の来ていない時計をそろったことにして返す
                        assertEquals("early", ctx.unwindOnce(null, handed) { WaitStep.Pending(emptyList(), deadline, "early") })
                        // p1: 投げ直し（pollOneoff が AGAIN にする）
                        assertThrows<ResourceLimitException> { ctx.unwindOnce(null, handed) { WaitStep.Pending(emptyList(), deadline) } }
                        assertEquals(0, handed.size, "巻き戻さない")
                        assertEquals(TimerLimits.MAX_ARMED_TIMERS, e.timerObjects(), "一時的なタイマーは残らない")
                        StepResult.Exit(0)
                    }
                },
            )
        }
    }

    @Test
    fun `引き継いだタイマーは、期限がなくなれば閉じ、合わせ直しが上限で失敗しても閉じる`() = timeout(limit) {
        env { e ->
            var inherited: WaitKey? = null
            e.run(
                TestDriver(
                    ProcessKind.WAIT_POINT,
                    onResume = { ctx, _ ->
                        e.guard {
                            // 鳴った後の引き継いだタイマー（予定から外れている）。上限に達していると合わせ直せない
                            val handles = ctx.armAllTimers()
                            val handed = ArrayList<Pair<List<WaitKey>, WaitKey?>>()
                            val deadline = ctx.monotonicNanos() + 1_000 * ms
                            assertEquals("early", ctx.unwindOnce(inherited, handed) { WaitStep.Pending(emptyList(), deadline, "early") })
                            assertEquals(0, handed.size)
                            assertEquals(TimerLimits.MAX_ARMED_TIMERS, e.timerObjects(), "引き継いだタイマーは閉じる")

                            // 期限がなくなったら、引き継いだタイマーを閉じて渡さない
                            ctx.cancelTimer(handles[0])
                            val other = ctx.openWaitTimer(deadline)
                            val key = ctx.timerWaitKey(handles[0])
                            assertNull(ctx.unwindOnce(other, handed) { WaitStep.Pending(listOf(key), null) })
                            assertEquals(listOf(listOf(key) to null), handed)
                            assertEquals(TimerLimits.MAX_ARMED_TIMERS, e.timerObjects(), "ハンドルのタイマーだけが残る")
                            StepResult.Exit(0)
                        }
                    },
                ) { ctx ->
                    e.guard {
                        val t = ctx.openWaitTimer(ctx.monotonicNanos() + 1 * ms)
                        inherited = t
                        StepResult.Wait(listOf(t))
                    }
                },
            ) { pid ->
                e.h.tickUntilTrue("待たない") { e.m.stateOf(pid) == ProcessState.WAITING_EVENT }
                e.timers.advance(1 * ms)
            }
        }
    }

    @Test
    fun `巻き戻せないときは、引き継いだタイマーを先に閉じる`() = timeout(limit) {
        env { e ->
            e.run(
                TestDriver(ProcessKind.WAIT_POINT) { ctx ->
                    e.guard {
                        val inherited = ctx.openWaitTimer(ctx.monotonicNanos() + 1_000 * ms)
                        var timersAtEvaluate = -1
                        val got = ctx.awaitTimed<String>(inherited, false, { _, _ -> error("巻き戻さない") }) {
                            timersAtEvaluate = e.timerObjects()
                            WaitStep.Ready("ok")
                        }
                        assertEquals("ok", got)
                        assertEquals(0, timersAtEvaluate, "判定より前に閉じる")
                        StepResult.Exit(0)
                    }
                },
            )
        }
    }
}
