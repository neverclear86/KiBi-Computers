package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.ProgramCache
import pro.ikili.kibicomputers.core.kernel.process.ProgramLoadBusyException
import pro.ikili.kibicomputers.core.runtime.TestModules
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmTrapKind
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.validation.LoadDeadline
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 読み込んだ実行ファイルの共有（#37） */
@Timeout(10, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
class ProgramCacheTest {
    private val runtime = EndiveRuntime()
    private val direct = Executor { it.run() }

    private fun bytes(n: Int): ByteArray = "program-$n".toByteArray()

    /** キーは [bytes] で分け、読み込むのは毎回同じ小さなモジュール（呼ぶたびに別の [Program] になる） */
    @Suppress("UNUSED_PARAMETER")
    private fun loader(b: ByteArray): Program = Program.load(runtime, TestModules.ADD)

    @Test
    fun `同じ中身と読み込み方なら1回だけ読み込んで同じものを返す`() {
        val cache = ProgramCache(4, Long.MAX_VALUE, direct)
        val a = cache.load(1, bytes(1), true, setOf("w.wait"), ::loader).get()
        val b = cache.load(1, bytes(1), true, setOf("w.wait"), ::loader).get()
        assertSame(a, b)
        assertEquals(1, cache.loads.get())
        // 読み込み方が違えば別に読み込む
        assertNotSame(a, cache.load(1, bytes(1), false, setOf("w.wait"), ::loader).get())
        assertNotSame(a, cache.load(1, bytes(1), true, emptySet(), ::loader).get())
        assertNotSame(a, cache.load(1, bytes(2), true, setOf("w.wait"), ::loader).get())
        assertEquals(4, cache.loads.get())
    }

    @Test
    fun `読み込みのCPU時間と経過時間を、実際に読み込んだ分だけ数える`() {
        val cache = ProgramCache(4, Long.MAX_VALUE, direct)
        // スレッドの CPU 時間が取れない JVM では、CPU 時間は 0 のまま（経過時間だけ確かめる）
        val clock = LoadDeadline.cpuClock()
        // CPU を使う読み込み。スレッドの CPU 時間が進むまで回す（刻みが粗い OS や、CPU を取り合う回でも、いずれは進む。
        // 経過時間の長さには頼らない）。回す最長は 60 秒
        fun spin() {
            if (clock != null) {
                val start = clock()
                val limit = System.nanoTime() + 60_000_000_000L
                var x = 0L
                while (clock() - start < 1_000_000 && System.nanoTime() < limit) x++
                check(x >= 0)
            }
        }
        val busy = { b: ByteArray -> spin(); loader(b) }
        cache.load(1, bytes(1), true, emptySet(), busy).get()
        val cpu = cache.loadCpuNanos.get()
        val wall = cache.loadWallNanos.get()
        if (clock != null) assertTrue(cpu >= 1_000_000, "CPU 時間: $cpu") else assertEquals(0, cpu)
        assertTrue(wall > 0, "経過時間: $wall")
        assertEquals(cpu, cache.maxLoadCpuNanos.get())
        // 共有に当たった分は数えない
        cache.load(2, bytes(1), true, emptySet(), busy).get()
        assertEquals(cpu, cache.loadCpuNanos.get())
        assertEquals(wall, cache.loadWallNanos.get())
        // 失敗した読み込みも数える（回数・CPU 時間・経過時間のどれも増える）
        val failing = { _: ByteArray -> spin(); Thread.sleep(5); throw WasmLoadException("だめ") }
        assertThrows<ExecutionException> { cache.load(1, bytes(2), true, emptySet(), failing).get() }
        assertEquals(2, cache.loads.get())
        assertTrue(cache.loadWallNanos.get() >= wall + 5_000_000, "経過時間: ${cache.loadWallNanos.get()} (前 $wall)")
        if (clock != null) assertTrue(cache.loadCpuNanos.get() >= cpu + 1_000_000, "CPU 時間: ${cache.loadCpuNanos.get()} (前 $cpu)")
        // 1 回の最大は、増えた分以上
        assertTrue(cache.maxLoadCpuNanos.get() >= cpu)
    }

    @Test
    fun `同時に頼まれても1回だけ読み込んで待ち合わせる`() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val cache = ProgramCache(4, Long.MAX_VALUE, pool)
            val gate = CountDownLatch(1)
            val slow = { b: ByteArray -> gate.await(); loader(b) }
            val futures = (0 until 8).map { cache.load(1, bytes(1), true, emptySet(), slow) }
            assertTrue(futures.none { it.isDone })
            gate.countDown()
            val programs = futures.map { it.getOrFail() }
            assertTrue(programs.all { it === programs[0] })
            assertEquals(1, cache.loads.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `WASMとして読めなかったものはしばらく覚えて読み込まずに失敗を返す`() {
        var now = 0L
        val cache = ProgramCache(4, Long.MAX_VALUE, direct, failureTtlNanos = 1_000, nanoTime = { now })
        var fail = true
        val flaky = { b: ByteArray -> if (fail) throw WasmLoadException("だめ") else loader(b) }
        val e = assertThrows<ExecutionException> { cache.load(1, bytes(1), true, emptySet(), flaky).get() }
        assertTrue(e.cause is WasmLoadException)
        fail = false
        // 期限の間は、別の台から頼まれても読み込まない
        val again = assertThrows<ExecutionException> { cache.load(2, bytes(1), true, emptySet(), flaky).get() }
        assertSame(e.cause, again.cause)
        assertEquals(1, cache.loads.get())
        // 読み込み方が違えば別のもの
        cache.load(1, bytes(1), false, emptySet(), flaky).get()
        assertEquals(2, cache.loads.get())
        // 期限が過ぎたら読み込み直す
        now = 1_000
        cache.load(1, bytes(1), true, emptySet(), flaky).get()
        assertEquals(3, cache.loads.get())
    }

    @Test
    fun `読み込みの途中の割り込みは覚えない`() {
        val cache = ProgramCache(4, Long.MAX_VALUE, direct)
        var fail = true
        val flaky = { b: ByteArray -> if (fail) throw WasmTrapException(WasmTrapKind.INTERRUPTED, "割り込み") else loader(b) }
        val e = assertThrows<ExecutionException> { cache.load(1, bytes(1), true, emptySet(), flaky).get() }
        assertTrue(e.cause is WasmTrapException)
        fail = false
        cache.load(1, bytes(1), true, emptySet(), flaky).get()
        assertEquals(2, cache.loads.get())
    }

    @Test
    fun `WASMの失敗でないものは覚えない`() {
        val cache = ProgramCache(4, Long.MAX_VALUE, direct)
        var fail = true
        val flaky = { b: ByteArray -> if (fail) throw IllegalStateException("一時的") else loader(b) }
        assertThrows<ExecutionException> { cache.load(1, bytes(1), true, emptySet(), flaky).get() }
        fail = false
        cache.load(1, bytes(1), true, emptySet(), flaky).get()
        assertEquals(2, cache.loads.get())
    }

    @Test
    fun `1台が大量に積んでも別の台の読み込みが先に進む`() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val cache = ProgramCache(100, Long.MAX_VALUE, pool, maxPendingPerOwner = 100)
            val gate = CountDownLatch(1)
            val order = Collections.synchronizedList(ArrayList<Int>())
            val tracking = { n: Int -> { b: ByteArray -> gate.await(); order += n; loader(b) } }
            // 台 1 が 20 個積む（最初の 1 つは読み込み始めて止まる）
            val heavy = (0 until 20).map { cache.load(1, bytes(it), true, emptySet(), tracking(it)) }
            // 後から台 2・台 3 が 1 つずつ
            val light2 = cache.load(2, bytes(100), true, emptySet(), tracking(100))
            val light3 = cache.load(3, bytes(200), true, emptySet(), tracking(200))
            gate.countDown()
            light2.getOrFail()
            light3.getOrFail()
            heavy.forEach { it.getOrFail() }
            // 台 1 の読み込み中のもの（0）の次は、台 1 の残りより先に台 2・台 3
            assertEquals(0, order[0])
            assertEquals(setOf(100, 200), order.subList(1, 4).filter { it >= 100 }.toSet(), order.toString())
            assertTrue(order.indexOf(200) <= 3, order.toString())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `台ごとの読み込みの数が上限に達したら受け付けない`() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val cache = ProgramCache(100, Long.MAX_VALUE, pool, maxPendingPerOwner = 2)
            val gate = CountDownLatch(1)
            val slow = { b: ByteArray -> gate.await(); loader(b) }
            val a = cache.load(1, bytes(1), true, emptySet(), slow)
            val b = cache.load(1, bytes(2), true, emptySet(), slow)
            val e = assertThrows<ExecutionException> { cache.load(1, bytes(3), true, emptySet(), slow).get() }
            assertTrue(e.cause is ProgramLoadBusyException)
            // 別の台は受け付ける。台 1 の読み込みに相乗りするのは数えない
            val other = cache.load(2, bytes(3), true, emptySet(), slow)
            val shared = cache.load(1, bytes(3), true, emptySet(), slow)
            gate.countDown()
            listOf(a, b, other, shared).forEach { it.getOrFail() }
            assertSame(other.get(), shared.get())
            // 終われば、また受け付ける
            cache.load(1, bytes(4), true, emptySet(), slow).getOrFail()
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `待つ側がいなくなった読み込みは始まる前なら取り消す`() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val cache = ProgramCache(100, Long.MAX_VALUE, pool, maxPendingPerOwner = 2)
            val gate = CountDownLatch(1)
            val started = Collections.synchronizedList(ArrayList<Int>())
            val tracking = { n: Int -> { b: ByteArray -> started += n; gate.await(); loader(b) } }
            val running = cache.load(1, bytes(1), true, emptySet(), tracking(1))
            eventually { started.isNotEmpty() }
            // 2 つが待つ。片方がやめても、もう片方が待つ間は取り消さない
            val queuedA = cache.load(1, bytes(2), true, emptySet(), tracking(2))
            val queuedB = cache.load(2, bytes(2), true, emptySet(), tracking(2))
            val lone = cache.load(2, bytes(3), true, emptySet(), tracking(3))
            queuedA.cancel(false)
            lone.cancel(false)
            assertEquals(2, cache.loadingCount)
            // 始まっていない読み込みを取り消せば、台の数からも外れる
            queuedB.cancel(false)
            assertEquals(1, cache.loadingCount)
            cache.load(1, bytes(4), true, emptySet(), tracking(4))
            // 読み込み中のものは、待つ側がやめても最後まで読み込んで共有する
            running.cancel(false)
            gate.countDown()
            eventually { cache.loadingCount == 0 }
            assertEquals(listOf(1, 4), started.toList())
            assertEquals(2, cache.loads.get())
            assertEquals(2, cache.retainedCount)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `持ち主が待つのをやめたら持ち主の数から外し、相乗りした台に移す`() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val cache = ProgramCache(100, Long.MAX_VALUE, pool, maxPendingPerOwner = 2)
            val gate = CountDownLatch(1)
            val order = Collections.synchronizedList(ArrayList<Int>())
            val tracking = { n: Int -> { b: ByteArray -> order += n; gate.await(); loader(b) } }
            // 台 1 が 2 つ積む（1 は読み込み中、2 は待ち行列）。台 2 が両方に相乗りし、自分でも 1 つ積む
            val running1 = cache.load(1, bytes(1), true, emptySet(), tracking(1))
            eventually { order.isNotEmpty() }
            val queued1 = cache.load(1, bytes(2), true, emptySet(), tracking(2))
            val running2 = cache.load(2, bytes(1), true, emptySet(), tracking(1))
            val own2 = cache.load(2, bytes(3), true, emptySet(), tracking(3))
            val queued2 = cache.load(2, bytes(2), true, emptySet(), tracking(2))
            assertEquals(2, cache.pendingOf(1))
            assertEquals(1, cache.pendingOf(2))
            // 台 1 が待つのをやめる（reboot など）。台 1 の数は 0 になり、待ち行列の 2 は台 2 の数に移る
            running1.cancel(false)
            queued1.cancel(false)
            assertEquals(0, cache.pendingOf(1))
            assertEquals(2, cache.pendingOf(2))
            assertEquals(3, cache.loadingCount)
            // 台 1 はまた上限まで頼める
            val fresh = (4..5).map { cache.load(1, bytes(it), true, emptySet(), tracking(it)) }
            assertEquals(2, cache.pendingOf(1))
            gate.countDown()
            listOf(running2, own2, queued2).forEach { it.getOrFail() }
            fresh.forEach { it.getOrFail() }
            // 移した 2 は台 2 の列の末尾（3 の後）。台 1 と台 2 を巡回する
            assertEquals(listOf(1, 3, 4, 2, 5), order.toList())
            assertEquals(0, cache.pendingOf(1))
            assertEquals(0, cache.pendingOf(2))
            assertEquals(0, cache.loadingCount)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `覚える失敗の数が上限を超えたら古いものから忘れる`() {
        val cache = ProgramCache(4, Long.MAX_VALUE, direct, maxFailures = 2)
        val broken = { _: ByteArray -> throw WasmLoadException("だめ") }
        (1..3).forEach { n -> assertThrows<ExecutionException> { cache.load(1, bytes(n), true, emptySet(), broken).get() } }
        assertEquals(3, cache.loads.get())
        // 新しい 2 つ（2・3）は覚えているので読み込まない
        (2..3).forEach { n -> assertThrows<ExecutionException> { cache.load(1, bytes(n), true, emptySet(), broken).get() } }
        assertEquals(3, cache.loads.get())
        // 最も古い 1 は忘れたので読み込み直す
        assertThrows<ExecutionException> { cache.load(1, bytes(1), true, emptySet(), broken).get() }
        assertEquals(4, cache.loads.get())
        // 1 を覚え直したので、次に古い 2 を忘れた
        assertThrows<ExecutionException> { cache.load(1, bytes(2), true, emptySet(), broken).get() }
        assertEquals(5, cache.loads.get())
    }

    @Test
    fun `上限を超えたら古いものから外すが、使われているものは共有し続ける`() {
        val cache = ProgramCache(2, Long.MAX_VALUE, direct)
        val first = cache.load(1, bytes(1), true, emptySet(), ::loader).get()
        cache.load(1, bytes(2), true, emptySet(), ::loader).get()
        cache.load(1, bytes(3), true, emptySet(), ::loader).get()
        assertEquals(2, cache.retainedCount)
        // 1 は強い参照から外れたが、ここで使っているので同じものが返る（読み込み直さない）
        assertSame(first, cache.load(1, bytes(1), true, emptySet(), ::loader).get())
        assertEquals(3, cache.loads.get())
        assertEquals(2, cache.retainedCount)
    }

    @Test
    fun `重さの合計の上限を超えたら古いものから外す`() {
        // 重さは読み込んだ Program の cacheWeight（#687。p1 は読み込む前のバイト数）
        val size = loader(bytes(0)).cacheWeight
        assertEquals(TestModules.ADD.size.toLong(), size)
        val cache = ProgramCache(100, size * 2, direct)
        val first = cache.load(1, bytes(1), true, emptySet(), ::loader).get()
        (2..5).forEach { cache.load(1, bytes(it), true, emptySet(), ::loader).get() }
        assertEquals(2, cache.retainedCount)
        // 強い参照から外れた後に持ち直しても、重さは変わらない（上限の 2 つのまま）
        assertSame(first, cache.load(1, bytes(1), true, emptySet(), ::loader).get())
        assertEquals(2, cache.retainedCount)
        assertEquals(5, cache.loads.get())
        // 1 つで上限を超えるものも、最新の 1 つは持つ
        val tiny = ProgramCache(100, 1, direct)
        tiny.load(1, bytes(1), true, emptySet(), ::loader).get()
        assertEquals(1, tiny.retainedCount)
    }

    @Test
    fun `どこからも使われなくなったものは回収される`() {
        val cache = ProgramCache(1, Long.MAX_VALUE, direct)
        cache.load(1, bytes(1), true, emptySet(), ::loader).get()
        cache.releaseAll()
        // GC で弱い参照が消えれば、次は読み込み直す
        eventually(10_000, "回収されない") {
            System.gc()
            cache.load(1, bytes(1), true, emptySet(), ::loader).get()
            cache.releaseAll()
            cache.loads.get() > 1
        }
    }

    @Test
    fun `読み込むスレッドが止まっていたら失敗する`() {
        val pool = Executors.newSingleThreadExecutor().also { it.shutdown() }
        val cache = ProgramCache(1, Long.MAX_VALUE, pool)
        val e = assertThrows<ExecutionException> { cache.load(1, bytes(1), true, emptySet(), ::loader).get() }
        assertTrue(e.cause is IllegalStateException)
    }
}
