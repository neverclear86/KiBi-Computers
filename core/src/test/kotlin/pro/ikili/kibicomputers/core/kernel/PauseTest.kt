package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.FakeModule
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** 動いているプロセスが、マシンを止める印（[Machine.quiesce]）でいつ止まるか。待機点の判定・保存との組み合わせは [MachineQuiesceTest] */
class PauseTest {
    private val limit = Duration.ofSeconds(30)

    @Test
    fun `quiesceの間はどのプロセスも進まず、closeで再開する`() = timeout(limit) {
        Harness().use { h ->
            val progress = AtomicInteger()
            val m = h.machine(fuelPerTick = 1000)
            m.spawnTest(h.program(spinForever(progress)), runDriver())
            h.scheduler.tick()
            eventually { progress.get() > 0 }
            val handle = h.quiesceAndAwait(m)
            val atPause = progress.get()
            repeat(5) {
                h.scheduler.tick()
                Thread.sleep(10)
            }
            assertEquals(atPause, progress.get(), "止めている間は進まない")
            handle.close()
            handle.close() // 2回呼んでもよい
            h.scheduler.tick()
            eventually { progress.get() > atPause }
            m.stop()
        }
    }

    @Test
    fun `止まるまでに進むのは手持ちを使い切るまで`() = timeout(limit) {
        Harness().use { h ->
            val progress = AtomicInteger()
            val m = h.machine(fuelPerTick = 50)
            m.spawnTest(h.program(spinForever(progress, sleepMillis = 1)), runDriver())
            h.scheduler.tick()
            eventually { progress.get() > 0 }
            val start = progress.get()
            h.quiesceAndAwait(m).use {
                assertTrue(progress.get() - start <= 50 + 1, "渡した燃料は最大で fuelPerTick")
            }
            m.stop()
        }
    }

    @Test
    fun `燃料を計測しないプロセスが計算中だとquiesceしても止まらず、ほかのマシンは進む`() = timeout(limit) {
        Harness().use { h ->
            val m = h.machine()
            val other = h.machine(fuelPerTick = 1000)
            val unmetered = h.program(
                FakeModule.builder().export("run", VOID) { ctx, _ ->
                    while (true) ctx.step(1)
                    @Suppress("UNREACHABLE_CODE")
                    LongArray(0)
                }.build(),
            )
            m.spawnTest(unmetered, runDriver(), unmetered = true)
            eventually { h.scheduler.activeProcesses == 1 }
            m.quiesce().use {
                val progress = AtomicInteger()
                other.spawnTest(h.program(spinForever(progress)), runDriver())
                h.scheduler.tick()
                eventually { progress.get() > 0 }
                // ほかのマシンを止めても、計測しない計算の 1 つが残る
                other.quiesce().use {
                    eventuallyEquals(1) { h.scheduler.activeProcesses }
                }
            }
            m.stop()
            other.stop()
        }
    }
}
