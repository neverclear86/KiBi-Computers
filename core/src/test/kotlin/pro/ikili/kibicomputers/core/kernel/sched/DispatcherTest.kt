package pro.ikili.kibicomputers.core.kernel.sched

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import pro.ikili.kibicomputers.core.kernel.eventually
import pro.ikili.kibicomputers.core.kernel.eventuallyEquals
import pro.ikili.kibicomputers.core.kernel.joinOrFail
import pro.ikili.kibicomputers.core.kernel.sched.Dispatcher.Stage
import pro.ikili.kibicomputers.core.testing.RecordingLogger
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** ディスパッチャーは例外で終わらず、マシンを列から失わない（#1327）。マシンは文字列で代える */
@Timeout(5, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
internal class DispatcherTest {
    private class Fixture(logger: System.Logger? = null, private val answer: (String) -> Boolean) : AutoCloseable {
        val log = RecordingLogger()
        val tick = AtomicLong()

        /** [answer] を呼んだマシン（順のまま） */
        val calls: MutableList<String> = CopyOnWriteArrayList()
        val dispatcher = Dispatcher<String>(1L shl 20, { tick.get() }, logger ?: log) { machine ->
            calls += machine
            answer(machine)
        }

        init {
            dispatcher.start()
        }

        /** 知らせて、[expected] のマシン（順は問わない）が呼ばれるのを待つ */
        fun signalAndExpect(vararg expected: String) {
            calls.clear()
            dispatcher.signal()
            eventuallyEquals(expected.sorted(), "呼ばれたマシン") { calls.sorted() }
        }

        override fun close() {
            dispatcher.close()
            dispatcher.thread.joinOrFail("ディスパッチャーが終わらない")
        }
    }

    private fun warnings(f: Fixture) = f.log.of(System.Logger.Level.WARNING)

    @Test
    fun `1回だけ投げたマシンも、ほかのマシンも、次の知らせで呼ばれる`() {
        val failOnce = AtomicInteger(1)
        Fixture { machine ->
            if (machine == "b" && failOnce.getAndDecrement() > 0) throw OutOfMemoryError("test")
            machine != "c"
        }.use { f ->
            listOf("a", "b", "c").forEach(f.dispatcher::add)
            f.signalAndExpect("a", "b", "c")
            eventuallyEquals(2, "列に残るのは a と b") { f.dispatcher.size }
            f.signalAndExpect("a", "b")
            assertEquals(1L, f.dispatcher.failures.get())
        }
    }

    @Test
    fun `周の途中で投げても、見ていないマシンが列に残る`() {
        Fixture { true }.use { f ->
            val seen = AtomicInteger()
            f.dispatcher.atStage = { stage -> if (stage == Stage.SWEEP && seen.incrementAndGet() == 2) throw OutOfMemoryError("test") }
            listOf("a", "b", "c").forEach(f.dispatcher::add)
            f.dispatcher.signal()
            eventuallyEquals(1L) { f.dispatcher.failures.get() }
            assertEquals(1, f.calls.size, "2 つ目を見る前に投げた")
            assertEquals(3, f.dispatcher.size)
            f.signalAndExpect("a", "b", "c")
        }
    }

    @Test
    fun `新しいマシンを移すのに失敗しても、前からいるマシンは進み、新しいマシンは次に呼ばれる`() {
        Fixture { true }.use { f ->
            f.dispatcher.add("a")
            f.signalAndExpect("a")
            val failOnce = AtomicInteger(1)
            f.dispatcher.atStage = { stage -> if (stage == Stage.MERGE && failOnce.getAndDecrement() > 0) throw OutOfMemoryError("test") }
            f.dispatcher.add("b")
            f.signalAndExpect("a")
            assertEquals(1L, f.dispatcher.failures.get())
            assertEquals(2, f.dispatcher.size)
            f.signalAndExpect("a", "b")
        }
    }

    @Test
    fun `失敗が続く間は、ログを間引く`() {
        val failure = IllegalStateException("test")
        Fixture { throw failure }.use { f ->
            f.dispatcher.add("a")
            repeat(3) { f.signalAndExpect("a") }
            eventuallyEquals(3L) { f.dispatcher.failures.get() }
            assertEquals(1, warnings(f).size)
            assertSame(failure, warnings(f).single().thrown)
            f.tick.set(1200)
            f.signalAndExpect("a")
            eventually { warnings(f).size == 2 }
            assertTrue("失敗 3 回、累計 4 回" in warnings(f)[1].message, warnings(f)[1].message)
        }
    }

    @Test
    fun `ログを出せなくても続き、失敗が続いていてもcloseで終わる`() {
        val broken = object : System.Logger by RecordingLogger() {
            override fun log(level: System.Logger.Level, msg: String?, thrown: Throwable?): Unit = throw OutOfMemoryError("log")
        }
        Fixture(broken) { throw OutOfMemoryError("test") }.use { f ->
            f.dispatcher.add("a")
            repeat(2) { f.signalAndExpect("a") }
            f.dispatcher.atStage = { throw OutOfMemoryError("test") }
            f.dispatcher.signal()
            eventually { f.dispatcher.failures.get() >= 3 }
        } // close がスレッドの終わりを待つ
    }

    @Test
    fun `見直すたびに先頭がずれ、残るマシンが均等に先頭になる`() {
        Fixture { true }.use { f ->
            listOf("a", "b", "c").forEach(f.dispatcher::add)
            val firsts = List(6) {
                f.signalAndExpect("a", "b", "c")
                f.calls.first()
            }
            assertEquals(mapOf("a" to 2, "b" to 2, "c" to 2), firsts.groupingBy { it }.eachCount())
        }
    }
}
