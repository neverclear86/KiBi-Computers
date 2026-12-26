package pro.ikili.kibicomputers.core.log

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.joinOrFail
import pro.ikili.kibicomputers.core.log.GuestLogLimiter.Kind
import pro.ikili.kibicomputers.core.log.GuestLogLimiter.Source
import java.util.ResourceBundle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Level

/** ゲストの操作がきっかけのログの、台ごと・サーバー全体の上限（#1198、ADR 1198） */
@Timeout(10, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
class GuestLogLimiterTest {
    private val rec = LogRecorder.fresh()

    @Test
    fun `1台が同じことを1000回起こしても、詳しい行は1本、間が過ぎると要約が1本で止まる`() {
        val limiter = GuestLogLimiter(windowTicks = 100, log = rec.logger)
        val a = Source(7)
        repeat(1000) { limiter.report(a, Kind.AUTO_MOUNT, now = 5) { "書けない $it" } }
        val first = rec.records().single()
        assertEquals(Level.WARNING, first.level)
        assertTrue(first.message.startsWith("書けない 0"), first.message)
        limiter.tick(104)
        assertEquals(1, rec.records().size, "間が過ぎるまで要約は出ない")
        limiter.tick(105)
        val summary = rec.messages().drop(1).single()
        assertTrue(summary.contains("999 回あった（1 台）"), summary)
        assertTrue(summary.contains("${Kind.AUTO_MOUNT.label} 999 回"), summary)
        assertTrue(summary.contains("マシン 7 が 999 回"), summary)
        // 数え直すので、もう出ない
        limiter.tick(10_000)
        limiter.flushPending()
        assertEquals(2, rec.records().size)
        // 間が過ぎても、同じ台の同じ種類は詳しく出さない。別の種類は出す
        limiter.report(a, Kind.AUTO_MOUNT, now = 20_000) { "もう一度" }
        assertEquals(2, rec.records().size)
        limiter.report(a, Kind.UNSAVEABLE_PROCESS, now = 20_000) { "別の種類" }
        assertEquals(3, rec.records().size)
    }

    @Test
    fun `多数の台が同時に起こしても、サーバー全体の上限で止まり、要約は1行で多い台だけを並べる`() {
        val limiter = GuestLogLimiter(windowTicks = 100, detailLimit = 8, log = rec.logger)
        val sources = List(1000) { Source(it.toLong()) }
        for (s in sources) limiter.report(s, Kind.UNSAVEABLE_PROCESS, now = 0) { "台 ${s.machineId}" }
        repeat(3) { limiter.report(sources[500], Kind.UNSAVEABLE_PROCESS, now = 1) { "多い台" } }
        assertEquals(8, rec.records().size)
        limiter.tick(100)
        val summary = rec.messages().drop(8).single()
        assertTrue(summary.contains("995 回あった（992 台）"), summary)
        assertTrue(summary.contains("多い台: マシン 500 が 4 回、マシン 8 が 1 回"), summary)
        assertEquals(GuestLogLimiter.TOP_MACHINES, Regex("マシン \\d+ が").findAll(summary).count(), summary)
        // 上限で詳しい行を出せなかった台は、次の間に出せる。もう出した台は出せない
        limiter.report(sources[0], Kind.UNSAVEABLE_PROCESS, now = 100) { "出さない" }
        limiter.report(sources[500], Kind.UNSAVEABLE_PROCESS, now = 100) { "次の間" }
        assertTrue(rec.messages().last().startsWith("次の間"))
        assertEquals(10, rec.records().size)
    }

    @Test
    fun `サーバー全体の詳しい行の枠は種類ごとで、INFOが使い切っても不具合の手がかりは出る`() {
        val limiter = GuestLogLimiter(windowTicks = 100, detailLimit = 8, log = rec.logger)
        for (id in 0L until 100) limiter.report(Source(id), Kind.FUEL_YIELD_REJECTED, now = 0) { "段2" }
        assertEquals(8, rec.records().size)
        val boom = IllegalStateException("x")
        assertTrue(limiter.report(Source(100), Kind.LOCK_LEAK, now = 1, thrown = boom) { "漏れ" })
        assertTrue(limiter.report(Source(101), Kind.CAPTURE_FAILED, now = 1, thrown = boom) { "取り出せない" })
        assertEquals(listOf(Level.SEVERE, Level.WARNING), rec.records().drop(8).map { it.level })
        assertTrue(rec.records().drop(8).all { it.thrown != null })
    }

    @Test
    fun `閉じるときに残りを出し、INFOの種類だけなら要約もINFO、混ざればWARNING`() {
        val limiter = GuestLogLimiter(log = rec.logger)
        limiter.flushPending()
        assertEquals(0, rec.records().size)
        val a = Source(1)
        val n = Kind.FUEL_YIELD_REJECTED.perSource
        repeat(n + 1) { limiter.report(a, Kind.FUEL_YIELD_REJECTED, now = 0) { "x" } }
        limiter.flushPending()
        assertEquals(List(n + 1) { Level.INFO }, rec.records().map { it.level })
        val boom = IllegalStateException("x")
        repeat(2) {
            limiter.report(a, Kind.FUEL_YIELD_REJECTED, now = 0) { "x" }
            limiter.report(a, Kind.LOCK_LEAK, now = 0, thrown = boom) { "漏れ" }
        }
        limiter.flushPending()
        val (leak, summary) = rec.records().drop(n + 1)
        assertEquals(Level.SEVERE, leak.level)
        assertEquals("java.lang.IllegalStateException: x", leak.thrown.message)
        assertEquals(Level.WARNING, summary.level)
        assertTrue(summary.message.contains("${Kind.FUEL_YIELD_REJECTED.label} 2 回、${Kind.LOCK_LEAK.label} 1 回"), summary.message)
    }

    @Test
    fun `改行・制御文字・巨大な本文でも、後ろの文まで含めて1行で長さの上限に収まる`() {
        assertEquals("a?b?c?d?e?f", GuestLogLimiter.oneLine("a\nb\rc\u001bd\u2028e\u0085f"))
        assertEquals("x".repeat(500), GuestLogLimiter.oneLine("x".repeat(500)))
        assertEquals("x".repeat(499) + "…", GuestLogLimiter.oneLine("x".repeat(1_000_000)))
        val limiter = GuestLogLimiter(log = rec.logger)
        limiter.report(Source(1), Kind.AUTO_MOUNT, now = 0) { "\n".repeat(100_000) }
        val line = rec.messages().single()
        assertFalse(line.contains('\n'))
        assertEquals(GuestLogLimiter.MAX_MESSAGE_CHARS, line.length, line)
    }

    @Test
    fun `付ける例外は、1行にした例外の名前と、スタックの上の決まった数だけにする`() {
        val limiter = GuestLogLimiter(log = rec.logger)
        val deep = StackOverflowError("a\nb".repeat(1000)).also {
            it.stackTrace = Array(1024) { i -> StackTraceElement("C", "m", "C.kt", i) }
            it.addSuppressed(IllegalStateException("付けない"))
            it.initCause(IllegalStateException("付けない"))
        }
        limiter.report(Source(1), Kind.LOCK_LEAK, now = 0, thrown = deep) { "漏れ" }
        val thrown = rec.records().single().thrown
        assertEquals(GuestLogLimiter.MAX_STACK_FRAMES, thrown.stackTrace.size)
        assertEquals(deep.stackTrace.first(), thrown.stackTrace.first())
        assertTrue(thrown.message!!.startsWith("java.lang.StackOverflowError: a?b"), thrown.message)
        assertEquals(GuestLogLimiter.MAX_MESSAGE_CHARS, thrown.message!!.length)
        assertEquals(null, thrown.cause)
        assertEquals(0, thrown.suppressed.size)
    }

    @Test
    fun `1台で複数回出す種類は、上限まで詳しく出して、最後の1回にだけそのことを書く`() {
        val limiter = GuestLogLimiter(log = rec.logger)
        val a = Source(1)
        val n = Kind.FUEL_YIELD_REJECTED.perSource
        val shown = List(n + 2) { limiter.report(a, Kind.FUEL_YIELD_REJECTED, now = 0) { "p$it" } }
        assertEquals(List(n) { true } + listOf(false, false), shown)
        val lines = rec.messages()
        assertEquals(n, lines.size, "$lines")
        assertEquals(listOf("p0", "p1", "p2"), lines.take(n - 1))
        assertTrue(lines.last().startsWith("p3（この台の同じ種類の記録は"), lines.last())
    }

    @Test
    fun `ログに出す処理が投げても投げない（致命的なエラーだけ投げ直す）`() {
        val broken = object : System.Logger {
            override fun getName(): String = "broken"

            override fun isLoggable(level: System.Logger.Level): Boolean = true

            override fun log(level: System.Logger.Level, bundle: ResourceBundle?, msg: String?, thrown: Throwable?): Unit =
                throw IllegalStateException("ログが壊れた")

            override fun log(level: System.Logger.Level, bundle: ResourceBundle?, format: String?, vararg params: Any?): Unit =
                throw IllegalStateException("ログが壊れた")
        }
        val limiter = GuestLogLimiter(windowTicks = 1, log = broken)
        val a = Source(1)
        repeat(3) { limiter.report(a, Kind.AUTO_MOUNT, now = 0) { "x" } }
        limiter.tick(100)
        limiter.report(a, Kind.LOCK_LEAK, now = 0) { throw IllegalStateException("本文を作れない") }
        assertThrows<OutOfMemoryError> { limiter.report(a, Kind.UNSAVEABLE_PROCESS, now = 0) { throw OutOfMemoryError("テスト") } }
    }

    @Test
    fun `複数のスレッドから報告し、途中で要約を出しても、数の合計は合う`() {
        val limiter = GuestLogLimiter(windowTicks = 1, log = rec.logger)
        val threads = 8
        val perThread = 2000
        val start = CountDownLatch(1)
        val source = Source(1)
        val workers = List(threads) { t ->
            Thread {
                start.await()
                repeat(perThread) {
                    limiter.report(source, Kind.AUTO_MOUNT, now = it.toLong()) { "x" }
                    if (t == 0) limiter.tick(it + 1L)
                }
            }.also(Thread::start)
        }
        start.countDown()
        workers.forEach { it.joinOrFail("報告するスレッドが終わらない") }
        limiter.flushPending()
        val counted = rec.messages().drop(1).sumOf { Regex("省いた記録が (\\d+) 回").find(it)!!.groupValues[1].toLong() }
        assertEquals(threads * perThread - 1L, counted)
    }
}
