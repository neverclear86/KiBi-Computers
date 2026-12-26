package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * 復元の順番待ち（#85）: tick ごとの台数の上限、重ねて積まない、書き込みの終わっていない台の後回し（期限はない）と長い待ちの WARNING（#1273）、
 * 長い待ちの知らせ（#1351）。始める処理が投げても残りの台を始め、ログは投げた場所ごとに間引く（#785）
 */
class RestoreQueueTest {
    @TempDir
    lateinit var dir: Path

    private val config = MachineSaveConfig(restoresPerTick = 2)

    @Test
    fun `積んだ順にtickごとの上限まで始め、重ねて積まない`() {
        val queue = RestoreQueue<String>()
        for (name in listOf("a", "b", "a", "c")) queue.offer(name, null, 0)
        assertEquals(3, queue.size)
        val started = ArrayList<String>()
        assertEquals(2, queue.tick(0, null, config) { started += it })
        assertEquals(listOf("a", "b"), started)
        assertTrue(queue.remove("c"))
        assertFalse(queue.remove("c"))
        assertEquals(0, queue.tick(0, null, config) { started += it })
        assertEquals(0, queue.size)
    }

    private val self = MachineOwner("o", 0, 0, 0)

    private fun seconds(n: Long): Long = TimeUnit.SECONDS.toNanos(n)

    private fun newStore(executor: SaveExecutor) = MachineSaveStore(dir, MachineIdIndex(), "test", executor)

    /** [identity] の世代の書き込みを [store] の列に積む（[fail] なら、走らせたときに投げる） */
    private fun submit(store: MachineSaveStore, identity: MachineIdentity, fail: Boolean = false) {
        val source = object : MachineSnapshotSource {
            override val deltaBase: DeltaBase? get() = null

            override fun build(id: UUID, generation: Long, modVersion: String): MachineSnapshot {
                check(!fail) { "書けない" }
                return MachineSnapshot(id, generation, modVersion, listOf(SnapshotSection(SnapshotSection.KERNEL, 1, ByteArray(16))))
            }

            override fun committed(id: UUID, generation: Long) {}
        }
        store.captureAndSubmit(identity, self, { _, _ -> CaptureAttempt.Captured(source) }, null)
    }

    @Test
    fun `書き込みの終わっていない台は何分たっても始めず、書き終わった次のtickに始める`() {
        val executor = ManualSaveExecutor()
        val store = newStore(executor)
        val identity = store.assignNewId(self)!!
        submit(store, identity)
        val queue = RestoreQueue<String>()
        queue.offer("busy", identity.id, 0)
        queue.offer("free", UUID.randomUUID(), 0)
        val started = ArrayList<String>()
        // 待つ台があっても、後ろの台は始まる
        assertEquals(1, queue.tick(0, store, config) { started += it })
        assertEquals(listOf("free"), started)
        for (s in listOf(2L, 60L, 3600L)) assertEquals(0, queue.tick(seconds(s), store, config) { started += it })
        assertTrue("busy" in queue)
        executor.runAll()
        assertEquals(1, queue.tick(seconds(3601), store, config) { started += it })
        assertEquals(listOf("free", "busy"), started)
    }

    @Test
    fun `書き込みが失敗しても断られても、待ちは終わる`() {
        val executor = ManualSaveExecutor()
        val store = newStore(executor)
        val failing = store.assignNewId(self)!!
        val refused = store.assignNewId(self)!!
        submit(store, failing, fail = true)
        val queue = RestoreQueue<String>()
        queue.offer("failing", failing.id, 0)
        val started = ArrayList<String>()
        assertEquals(0, queue.tick(0, store, config) { started += it })
        executor.runAll()
        assertEquals(1, queue.tick(1, store, config) { started += it })
        executor.closed = true
        submit(store, refused)
        queue.offer("refused", refused.id, 2)
        assertEquals(1, queue.tick(2, store, config) { started += it })
        assertEquals(listOf("failing", "refused"), started)
    }

    @Test
    fun `書き込みを10秒より長く待つ台があれば、台数と最長の秒数と列の進みを1分に1本までWARNINGに出す`() {
        Captured().use { log ->
            val executor = ManualSaveExecutor()
            val store = newStore(executor)
            val ids = List(3) { store.assignNewId(self)!! }
            for (id in ids) submit(store, id)
            val queue = RestoreQueue<String>()
            queue.offer("a", ids[0].id, 0)
            queue.offer("b", ids[1].id, seconds(3))
            queue.offer("c", ids[2].id, seconds(8))
            fun tick(second: Long) = queue.tick(seconds(second), store, limit(1)) {}

            tick(8)
            tick(10)
            assertEquals(0, log.waits().size, "10 秒ちょうどまでは出さない")
            // 書き込みを待たない台は、始める枠（1台）を待っていても数えない
            queue.offer("free1", null, 0)
            queue.offer("free2", null, 0)
            tick(11)
            val first = log.waits().single().message
            assertTrue(first.contains("3 台、最長 11 秒"), first)
            assertTrue(first.contains("止まっている（待ち始めてから終わった仕事がない）"), first)
            assertTrue(first.contains("残りの仕事 ${executor.size} 件"), first)

            tick(70)
            assertEquals(1, log.waits().size, "1 分に 1 本まで")
            // a の書き込みが終わり、列が進んだ
            while (!store.awaitRestorable(ids[0].id, 0)) executor.runNext()
            tick(71)
            assertFalse("a" in queue)
            assertEquals(1, log.waits().size, "上限の台数を始めた tick は、後ろの待ちを見ない")
            tick(72)
            val second = log.waits().last().message
            assertEquals(2, log.waits().size)
            assertTrue(second.contains("2 台、最長 69 秒"), second)
            assertTrue(second.contains("進んでいる（最後に仕事が終わってから 1 秒）"), second)

            tick(131)
            assertEquals(2, log.waits().size)
            tick(132)
            val third = log.waits().last().message
            assertEquals(3, log.waits().size)
            assertTrue(third.contains("止まっている（最後に仕事が終わってから 61 秒）"), third)

            // clear の後は、間を待たずにまた出る
            queue.clear()
            queue.offer("b", ids[1].id, seconds(132))
            tick(143)
            assertEquals(4, log.waits().size)
            executor.runAll()
        }
    }

    @Test
    fun `書き込みを2秒より長く待つ台を、待ち1回につき1回だけ知らせる`() {
        val executor = ManualSaveExecutor()
        val store = newStore(executor)
        val ids = List(2) { store.assignNewId(self)!! }
        val noticed = ArrayList<String>()
        val queue = RestoreQueue<String>({ noticed.add(it) })
        submit(store, ids[0])
        queue.offer("slow", ids[0].id, 0)
        fun tick(nanos: Long) = queue.tick(nanos, store, limit(1)) {}

        tick(seconds(2))
        assertEquals(emptyList<String>(), noticed, "2 秒ちょうどまでは知らせない")
        // 始める枠（1台）を待っているだけの台には知らせない
        for (name in listOf("free1", "free2", "free3")) queue.offer(name, null, 0)
        tick(seconds(2) + 1)
        assertEquals(listOf("slow"), noticed)
        for (s in listOf(3L, 4L, 5L, 60L, 3600L)) tick(seconds(s))
        assertEquals(listOf("slow"), noticed, "待ち 1 回につき 1 回")

        // 外して積み直すと、新しい待ちとしてまた 1 回
        queue.remove("slow")
        queue.offer("slow", ids[0].id, seconds(3600))
        tick(seconds(3602))
        assertEquals(1, noticed.size)
        tick(seconds(3603))
        assertEquals(listOf("slow", "slow"), noticed)

        // 2 秒までに書き終わった台は、始めるのがその後でも知らせない
        submit(store, ids[1])
        queue.offer("quick", ids[1].id, seconds(3603))
        tick(seconds(3604))
        executor.runAll()
        tick(seconds(3700))
        tick(seconds(3701))
        assertEquals(0, queue.size)
        assertEquals(listOf("slow", "slow"), noticed)
    }

    @Test
    fun `長い待ちの知らせが投げても、ほかの台の知らせと開始は続き、WARNINGはclearまで1回`() {
        Captured().use { log ->
            val executor = ManualSaveExecutor()
            val store = newStore(executor)
            val names = listOf("a", "b", "c")
            val ids = names.map { store.assignNewId(self)!! }
            for (id in ids) submit(store, id)
            val calls = ArrayList<String>()
            val queue = RestoreQueue<String>({
                calls += it
                if (it != "c") boom()
                true
            })
            fun offerAll() = names.forEachIndexed { i, name -> queue.offer(name, ids[i].id, 0) }
            offerAll()
            queue.offer("free", null, 0)
            val started = ArrayList<String>()
            assertEquals(1, queue.tick(seconds(3), store, config) { started += it })
            assertEquals(listOf("free"), started)
            assertEquals(names, calls)
            assertEquals(1, log.noticeFailures().size)
            assertTrue(log.noticeFailures()[0].message.contains(": a: "), log.noticeFailures()[0].message)
            // 投げた台も繰り返さない
            queue.tick(seconds(4), store, config) { started += it }
            assertEquals(names, calls)

            queue.clear()
            offerAll()
            queue.tick(seconds(3), store, config) { started += it }
            assertEquals(2, log.noticeFailures().size)

            executor.runAll()
            assertEquals(3, queue.tick(seconds(5), store, limit(3)) { started += it })
            assertEquals(listOf("free") + names, started)
        }
    }

    @Test
    fun `知らせる先がなかった台は、2秒より後にもう一度渡し、知らせられたら止める`() {
        val executor = ManualSaveExecutor()
        val store = newStore(executor)
        val identity = store.assignNewId(self)!!
        submit(store, identity)
        var calls = 0
        var delivered = false
        val queue = RestoreQueue<String>({
            calls++
            delivered
        })
        queue.offer("a", identity.id, 0)
        fun tick(nanos: Long) = queue.tick(nanos, store, config) {}

        tick(seconds(3))
        assertEquals(1, calls)
        tick(seconds(4))
        tick(seconds(5))
        assertEquals(1, calls, "渡し直すまでの間は渡さない")
        tick(seconds(5) + 1)
        assertEquals(2, calls)

        delivered = true
        tick(seconds(8))
        assertEquals(3, calls)
        for (s in listOf(11L, 60L, 3600L)) tick(seconds(s))
        assertEquals(3, calls, "知らせられたら渡さない")
        executor.runAll()
    }

    @Test
    fun `長い待ちの知らせの致命的なエラーは投げ、台は列に残る`() {
        val executor = ManualSaveExecutor()
        val store = newStore(executor)
        val identity = store.assignNewId(self)!!
        submit(store, identity)
        val oom = OutOfMemoryError("test")
        val queue = RestoreQueue<String>({ throw oom })
        queue.offer("a", identity.id, 0)
        assertSame(oom, assertThrows(OutOfMemoryError::class.java) { queue.tick(seconds(3), store, config) {} })
        assertTrue("a" in queue)
        executor.runAll()
    }

    @Test
    fun `長い待ちの知らせは1tickに64台までで、残りは次のtickに出し、知らせの中で外した台には出さない`() {
        val executor = ManualSaveExecutor()
        val store = newStore(executor)
        val identity = store.assignNewId(self)!!
        submit(store, identity)
        val noticed = ArrayList<Int>()
        lateinit var queue: RestoreQueue<Int>
        queue = RestoreQueue({
            noticed += it
            if (it == 0) queue.remove(1)
            true
        })
        for (i in 0 until 100) queue.offer(i, identity.id, 0)
        queue.tick(seconds(3), store, config) {}
        assertEquals((0 until 64) - 1, noticed)
        queue.tick(seconds(4), store, config) {}
        assertEquals((0 until 100) - 1, noticed)
        queue.tick(seconds(5), store, config) {}
        assertEquals(99, noticed.size)
        executor.runAll()
    }

    @Test
    fun `引き取りのowner_binの書き込みだけが残っている台は待たずに始める`() {
        val executor = ManualSaveExecutor()
        val index = MachineIdIndex()
        val store = MachineSaveStore(dir, index, "test", executor)
        val from = MachineOwner("o", 0, 0, 0)
        val to = MachineOwner("o", 9, 0, 0)
        val identity = store.assignNewId(from)!!
        index.removeIfOwner(identity.id, from)
        // 運んだ先が引き取る（owner.bin の書き込みが列に残る。#585）
        assertEquals(ClaimResult.TAKEN_OVER, store.claim(identity.id.toString(), 0, 0, to).result)
        assertEquals(1, executor.size)
        val queue = RestoreQueue<String>()
        queue.offer("moved", identity.id, 0)
        val started = ArrayList<String>()
        assertEquals(1, queue.tick(0, store, config) { started += it })
        assertEquals(listOf("moved"), started)
    }

    /** `kibicomputers.persist` のログを拾う（core のテストでは System.Logger が JUL に流れる。DEBUG は FINE） */
    private class Captured : AutoCloseable {
        // JUL のロガーは弱参照で持たれるので、ここで持ったままにする
        private val logger: Logger = Logger.getLogger("kibicomputers.persist")
        private val oldLevel: Level? = logger.level
        val records: MutableList<LogRecord> = CopyOnWriteArrayList()
        private val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                records += record
            }

            override fun flush() = Unit

            override fun close() = Unit
        }

        init {
            logger.level = Level.ALL
            logger.addHandler(handler)
        }

        /** 順番待ちの復元の開始についての、[level] のレコード */
        fun of(level: Level): List<LogRecord> =
            records.toList().filter { it.level == level && it.message.startsWith("順番待ちの復元の開始") }

        /** 書き込みの長い待ちの WARNING（#1273） */
        fun waits(): List<LogRecord> =
            records.toList().filter { it.level == Level.WARNING && it.message.startsWith("復元の順番待ち: ") }

        /** 長い待ちの知らせが投げた WARNING（#1351） */
        fun noticeFailures(): List<LogRecord> =
            records.toList().filter { it.level == Level.WARNING && it.message.startsWith("書き込みの終わりを待つ台の知らせ") }

        /** 投げた台数の WARNING（数の報告） */
        fun summaries(): List<LogRecord> =
            records.toList().filter { it.level == Level.WARNING && it.message.startsWith("順番待ちの復元: ") }

        override fun close() {
            logger.removeHandler(handler)
            logger.level = oldLevel
        }
    }

    private fun boom(): Nothing = throw IllegalStateException("boom")

    private fun otherBoom(): Nothing = throw IllegalStateException("other")

    private fun limit(perTick: Int) = MachineSaveConfig(restoresPerTick = perTick)

    @Test
    fun `1台が投げても残りの台を始め、投げた台は積み直さない`() {
        Captured().use { log ->
            val queue = RestoreQueue<String>()
            for (name in listOf("a", "b", "c", "d")) queue.offer(name, null, 0)
            val started = ArrayList<String>()
            val starter = RestoreQueue.Starter<String> { t ->
                if (t == "b") boom()
                started += t
            }
            // 投げた台も上限の枠を使う
            assertEquals(3, queue.tick(0, null, limit(3), starter))
            assertEquals(listOf("a", "c"), started)
            assertFalse("b" in queue)
            assertEquals(1, queue.size)
            assertEquals(1, queue.tick(0, null, config, starter))
            assertEquals(listOf("a", "c", "d"), started)
            assertEquals(0, queue.size)
            val warnings = log.of(Level.WARNING)
            assertEquals(1, warnings.size)
            assertNotNull(warnings[0].thrown)
        }
    }

    @Test
    fun `同じ場所で多数の台が投げてもWARNINGは1件で、別の場所はもう1件になり、clearの後はまた出る`() {
        Captured().use { log ->
            val queue = RestoreQueue<Int>()
            for (i in 0 until 100) queue.offer(i, null, 0)
            val many = limit(1000)
            // 同じラムダで呼ぶ: clear 以外では、投げた場所が変わらない
            val sameSite = RestoreQueue.Starter<Int> { boom() }
            assertEquals(100, queue.tick(0, null, many, sameSite))
            assertEquals(1, log.of(Level.WARNING).size)
            assertEquals(99, log.of(Level.FINE).size)

            queue.offer(100, null, 0)
            queue.tick(0, null, many) { otherBoom() }
            assertEquals(2, log.of(Level.WARNING).size)
            assertNotNull(log.of(Level.WARNING)[1].thrown)

            // clear の前は、同じ場所の繰り返しは出ない
            queue.offer(101, null, 0)
            queue.tick(0, null, many, sameSite)
            assertEquals(2, log.of(Level.WARNING).size)

            queue.clear()
            queue.offer(102, null, 0)
            queue.tick(0, null, many, sameSite)
            assertEquals(3, log.of(Level.WARNING).size)
            assertNotNull(log.of(Level.WARNING)[2].thrown)
        }
    }

    @Test
    fun `場所の数が上限に達したら、スタックトレースなしのWARNINGを1回出して、以後はDEBUG`() {
        Captured().use { log ->
            val queue = RestoreQueue<Int>()
            for (i in 0 until 64 + 3) queue.offer(i, null, 0)
            queue.tick(0, null, limit(1000), perSiteThrower)
            val warnings = log.of(Level.WARNING)
            assertEquals(65, warnings.size)
            assertTrue(warnings.take(64).all { it.thrown != null })
            assertNull(warnings[64].thrown)
            assertEquals(2, log.of(Level.FINE).size)

            // clear は上限の知らせも戻す: 場所を数え直し、もう一度上限に達したらまたスタックトレースなしの WARNING が1回出る
            queue.clear()
            for (i in 0 until 64 + 3) queue.offer(i, null, 0)
            queue.tick(0, null, limit(1000), perSiteThrower)
            val again = log.of(Level.WARNING)
            assertEquals(130, again.size)
            assertTrue(again.subList(65, 129).all { it.thrown != null })
            assertNull(again[129].thrown)
            assertEquals(4, log.of(Level.FINE).size)
        }
    }

    /** 台ごとに別のスタック（スタックトレースを差し替える）で投げる */
    private val perSiteThrower = RestoreQueue.Starter<Int> { i ->
        val e = IllegalStateException("site $i")
        e.stackTrace = arrayOf(StackTraceElement("test.Site$i", "run", "Site.kt", i + 1))
        throw e
    }

    @Test
    fun `ログには台の書き方を使い、書き方が投げたらtoStringに戻す`() {
        Captured().use { log ->
            val queue = RestoreQueue<Int> { "case#$it" }
            for (i in 0 until 3) queue.offer(i, null, 0)
            queue.tick(0, null, limit(1000)) { boom() }
            val warning = log.of(Level.WARNING).single()
            assertTrue(warning.message.contains("case#0"), warning.message)
            val debug = log.of(Level.FINE)
            assertEquals(2, debug.size)
            assertTrue(debug[0].message.contains("case#1") && debug[1].message.contains("case#2"))
        }
        Captured().use { log ->
            val queue = RestoreQueue<Int> { throw IllegalStateException("describe") }
            queue.offer(7, null, 0)
            assertEquals(1, queue.tick(0, null, limit(1000)) { boom() })
            val warning = log.of(Level.WARNING).single()
            assertTrue(warning.message.contains("7"), warning.message)
        }
    }

    @Test
    fun `数のWARNINGは時間で間引き、台数やtickごとの上限に比例しない`() {
        Captured().use { log ->
            val queue = RestoreQueue<Int>()
            for (i in 0 until 1000) queue.offer(i, null, 0)
            val starter = RestoreQueue.Starter<Int> { boom() }
            val minute = TimeUnit.MINUTES.toNanos(1)
            // 1tick に 1 台ずつ（コンフィグの下限）: 最初の省いた台ですぐ1本、以後は1分経つまで出さない
            var now = 0L
            for (tick in 0 until 1000) {
                queue.tick(now, null, limit(1), starter)
                now += TimeUnit.MILLISECONDS.toNanos(50)
            }
            // 1,000 台を 50 秒で回したので、数の WARNING は最初の1本だけ（台を書いた WARNING は1件）
            assertEquals(1, log.summaries().size)
            assertTrue(log.summaries()[0].message.contains("2 台"), log.summaries()[0].message)
            assertEquals(1, log.of(Level.WARNING).size)

            // 列が空のままでも、1分過ぎた tick で残りをまとめて出す
            queue.tick(minute * 2, null, limit(1), starter)
            val all = log.summaries()
            assertEquals(2, all.size)
            assertTrue(all[1].message.contains("998 台"), all[1].message)
            assertTrue(all[1].message.contains("繰り返し 998 台"), all[1].message)
            assertTrue(all[1].message.contains("WARNING は 0 件"), all[1].message)

            // 書くものがなければ出さない
            queue.tick(minute * 2 + 1, null, limit(1), starter)
            assertEquals(2, log.summaries().size)

            // clear は待たずに出す
            queue.offer(2000, null, 0)
            queue.tick(minute * 2 + 2, null, limit(1), starter)
            assertEquals(2, log.summaries().size)
            queue.clear()
            assertEquals(3, log.summaries().size)
            assertTrue(log.summaries()[2].message.contains("1 台の開始"), log.summaries()[2].message)
        }
    }

    @Test
    fun `数のWARNINGは、省いた台の内訳を書き分ける`() {
        Captured().use { log ->
            val queue = RestoreQueue<Int>()
            // 場所の上限を超える: 64 件は詳しい WARNING、65 件目は上限の知らせ、残り 2 件は新しい場所（DEBUG）
            for (i in 0 until 64 + 3) queue.offer(i, null, 0)
            queue.tick(0, null, limit(1000), perSiteThrower)
            val summary = log.summaries().single()
            assertTrue(summary.message.contains("67 台"), summary.message)
            assertTrue(summary.message.contains("上限に達した後の新しい場所 2 台"), summary.message)
            assertFalse(summary.message.contains("繰り返し"), summary.message)
        }
        Captured().use { log ->
            val queue = RestoreQueue<String>()
            for (name in listOf("a", "b")) queue.offer(name, null, 0)
            val nasty = object : RuntimeException() {
                override fun toString(): String = throw IllegalStateException("toString")
            }
            queue.tick(0, null, config) { throw nasty }
            val summary = log.summaries().single()
            assertTrue(summary.message.contains("書けなかったもの 2 台"), summary.message)
            assertFalse(summary.message.contains("繰り返し"), summary.message)
        }
        Captured().use { log ->
            // 1 台だけ投げたときは、詳しい WARNING が全部なので、数の WARNING は出ない
            val queue = RestoreQueue<Int>()
            queue.offer(1, null, 0)
            queue.tick(0, null, config) { boom() }
            queue.clear()
            assertEquals(0, log.summaries().size)
        }
    }

    @Test
    fun `致命的なエラーは投げ、まだ始めていない台だけを列に戻す`() {
        val queue = RestoreQueue<String>()
        for (name in listOf("a", "b", "c")) queue.offer(name, null, 0)
        val started = ArrayList<String>()
        val oom = OutOfMemoryError("test")
        val thrown = assertThrows(OutOfMemoryError::class.java) {
            queue.tick(0, null, limit(3)) { t ->
                if (t == "b") throw oom
                started += t
            }
        }
        assertSame(oom, thrown)
        assertEquals(listOf("a"), started)
        assertFalse("a" in queue)
        assertFalse("b" in queue)
        assertTrue("c" in queue)
        assertEquals(1, queue.tick(0, null, limit(3)) { started += it })
        assertEquals(listOf("a", "c"), started)
    }

    @Test
    fun `致命的なエラーで戻した台は、書き込みの待ちが元の積んだ時刻から数えられる`() {
        Captured().use { log ->
            val executor = ManualSaveExecutor()
            val store = newStore(executor)
            val identity = store.assignNewId(self)!!
            val queue = RestoreQueue<String>()
            queue.offer("first", null, 0)
            queue.offer("waiting", identity.id, 0)
            // 書き込みはまだないので、2台とも始める枠に入る。投げる tick の時刻は、積んだ時刻（0）と違う値にする
            assertThrows(OutOfMemoryError::class.java) {
                queue.tick(seconds(5), store, config) { if (it == "first") throw OutOfMemoryError("test") }
            }
            assertTrue("waiting" in queue)
            // 戻した後に書き込みを溜める: 待ちは元の積んだ時刻（0）から数える
            submit(store, identity)
            assertEquals(0, queue.tick(seconds(12), store, config) {})
            assertTrue(log.waits().single().message.contains("1 台、最長 12 秒"), log.waits().single().message)
            executor.runAll()
        }
    }

    @Test
    fun `スタックの溢れは致命的でないので、捨てて続ける`() {
        Captured().use { log ->
            val queue = RestoreQueue<String>()
            for (name in listOf("a", "b")) queue.offer(name, null, 0)
            val started = ArrayList<String>()
            val count = queue.tick(0, null, config) { t ->
                if (t == "a") throw StackOverflowError()
                started += t
            }
            assertEquals(2, count)
            assertEquals(listOf("b"), started)
            assertEquals(1, log.of(Level.WARNING).size)
        }
    }

    @Test
    fun `例外のtoStringが投げても、tickは投げずに続ける`() {
        val queue = RestoreQueue<String>()
        for (name in listOf("a", "b")) queue.offer(name, null, 0)
        val started = ArrayList<String>()
        val nasty = object : RuntimeException() {
            override fun toString(): String = throw IllegalStateException("toString")
        }
        val count = queue.tick(0, null, config) { t ->
            if (t == "a") throw nasty
            started += t
        }
        assertEquals(2, count)
        assertEquals(listOf("b"), started)
    }
}
