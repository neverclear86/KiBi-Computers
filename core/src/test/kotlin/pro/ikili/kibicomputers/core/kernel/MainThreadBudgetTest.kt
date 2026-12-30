package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import pro.ikili.kibicomputers.api.device.Device
import pro.ikili.kibicomputers.api.device.DeviceMethods
import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.core.device.CallResult
import pro.ikili.kibicomputers.core.device.PendingDeviceCall
import pro.ikili.kibicomputers.core.kernel.process.DeviceInvokeStart
import pro.ikili.kibicomputers.core.kernel.process.HostWait
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.wait.WaitCondition
import pro.ikili.kibicomputers.core.kernel.wait.WaitKey
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * メインスレッドで行うカーネルの処理の、サーバー全体の tick ごとの予算（#356、ADR 0356）。
 * 時計は手で進めるもの（呼び出し・通知の中で進める）にして、結果を決まったものにする
 */
class MainThreadBudgetTest {
    private val limit = Duration.ofSeconds(30)

    /** 手で進める時計と、予算 [budgetNanos] のスケジューラ */
    private class Budgeted(budgetNanos: Long) : AutoCloseable {
        val clock = AtomicLong(1_000_000)
        val h = Harness(
            schedulerConfig = SchedulerConfig.builder().maxConcurrentMachines(4).maxBlockingProcesses(64).mainThreadBudgetNanos(budgetNanos).build(),
            nanoTime = { clock.get() },
        )
        val log: MutableList<String> = CopyOnWriteArrayList()

        fun machine(maxHostCallsPerTick: Int = 64, fuelPerTick: Long = 100): Machine =
            h.machine(host = { _, _, _ -> }, maxHostCallsPerTick = maxHostCallsPerTick, fuelPerTick = fuelPerTick)

        /** [m] に、実行すると時計を [cost] 進めて [name] を記録する呼び出しを積む */
        fun call(m: Machine, name: String, cost: Long) = m.submitHostCall(0) {
            clock.addAndGet(cost)
            log += name
            name
        }

        /** [m] に、配ると時計を [cost] 進めて [name] を記録する通知を積む */
        fun notify(m: Machine, name: String, cost: Long) = m.postHostCallback {
            clock.addAndGet(cost)
            log += name
        }

        /** 1 tick 進めて、その tick に記録したものを返す */
        fun tick(): List<String> {
            val before = log.size
            h.scheduler.tick()
            return log.drop(before)
        }

        override fun close() = h.close()
    }

    @Test
    fun `既定の予算は5msで、1未満は断る`() {
        assertEquals(5_000_000L, SchedulerConfig.DEFAULT.mainThreadBudgetNanos)
        assertThrows(IllegalArgumentException::class.java) { SchedulerConfig.builder().mainThreadBudgetNanos(0) }
    }

    @Test
    fun `予算を超えた呼び出しは次のtickに回り、出した順は保たれる`() = timeout(limit) {
        Budgeted(100).use { b ->
            val m = b.machine()
            val futures = (1..5).map { b.call(m, "c$it", 40) }
            // 40・80・120: 3件目で予算を超えたので止める
            assertEquals(listOf("c1", "c2", "c3"), b.tick())
            assertEquals(1, b.h.scheduler.budgetCutTicks.get())
            assertEquals(listOf("c4", "c5"), b.tick())
            assertEquals(listOf("c1", "c2", "c3", "c4", "c5"), futures.map { it.get() })
            assertEquals(0, m.pendingHostCalls)
            // 空になったマシンは次の tick で見ない
            val visited = b.h.scheduler.tickVisitedMachines.get()
            assertEquals(emptyList<String>(), b.tick())
            assertEquals(visited, b.h.scheduler.tickVisitedMachines.get())
            assertEquals(1, b.h.scheduler.budgetCutTicks.get())
        }
    }

    @Test
    fun `予算を使い切る台が先頭に居座らず、マシンの間は巡回する`() = timeout(limit) {
        Budgeted(100).use { b ->
            val machines = listOf("a", "b", "c").associateWith { b.machine() }
            for ((name, m) in machines) for (i in 1..4) b.call(m, "$name$i", 60)
            // 1台目が予算を使い切ると、手を付けていない台が次の tick の先頭になり、使い切った台は後ろへ回る
            assertEquals(listOf("a1", "a2"), b.tick())
            assertEquals(listOf("b1", "b2"), b.tick())
            assertEquals(listOf("c1", "c2"), b.tick())
            assertEquals(listOf("a3", "a4"), b.tick())
            assertEquals(listOf("b3", "b4"), b.tick())
            assertEquals(listOf("c3", "c4"), b.tick())
            assertEquals(emptyList<String>(), b.tick())
            // 手を付けずに持ち越した台を数える（1〜5 tick 目に2台・2台・2台・2台・1台）
            assertEquals(9, b.h.scheduler.carriedMachines.get())
            // 打ち切ったのは1〜5 tick 目（6 tick 目は予算を超えたが、残りがないので数えない）
            assertEquals(5, b.h.scheduler.budgetCutTicks.get())
        }
    }

    @Test
    fun `1件で予算を超えても、毎tick1件は進む`() = timeout(limit) {
        Budgeted(1).use { b ->
            val x = b.machine()
            val y = b.machine()
            for (i in 1..2) {
                b.call(x, "x$i", 1_000)
                b.call(y, "y$i", 1_000)
            }
            assertEquals(listOf("x1"), b.tick())
            assertEquals(listOf("y1"), b.tick())
            assertEquals(listOf("x2"), b.tick())
            assertEquals(listOf("y2"), b.tick())
            assertEquals(emptyList<String>(), b.tick())
        }
    }

    @Test
    fun `予算を切ったら、1台の上限だけがかかる`() = timeout(limit) {
        Budgeted(Long.MAX_VALUE).use { b ->
            val m = b.machine(maxHostCallsPerTick = 3)
            val n = b.machine(maxHostCallsPerTick = 3)
            for (i in 1..4) {
                b.call(m, "m$i", 1_000_000_000)
                b.call(n, "n$i", 1_000_000_000)
            }
            assertEquals(listOf("m1", "m2", "m3", "n1", "n2", "n3"), b.tick())
            assertEquals(listOf("m4", "n4"), b.tick())
            assertEquals(0, b.h.scheduler.budgetCutTicks.get())
        }
    }

    @Test
    fun `1台の上限に達した台も後ろへ回り、手を付けていない台が先になる`() = timeout(limit) {
        Budgeted(100).use { b ->
            val a = b.machine(maxHostCallsPerTick = 1)
            val c = b.machine()
            val d = b.machine()
            b.call(a, "a1", 10)
            b.call(a, "a2", 10)
            b.call(c, "c1", 200)
            b.call(d, "d1", 10)
            // a は上限で止まり（10）、c が予算を超える（210）。d は手を付けずに次の tick の先頭へ。a と c は後ろへ
            assertEquals(listOf("a1", "c1"), b.tick())
            assertEquals(listOf("d1", "a2"), b.tick())
        }
    }

    @Test
    fun `通知は予算の半分までで、台の途中では切らず、ホスト呼び出しを飢えさせない`() = timeout(limit) {
        Budgeted(200).use { b ->
            val ms = (1..3).map { b.machine() }
            for ((i, m) in ms.withIndex()) {
                b.notify(m, "n${i + 1}a", 30)
                b.notify(m, "n${i + 1}b", 30)
            }
            b.call(ms[0], "c1", 10)
            b.call(ms[0], "c2", 10)
            // 通知: 1台目 60（台の途中では切らない）、2台目 120 で半分（100）を超えたので止める。3台目は持ち越し。
            // ホスト呼び出し: 130・140 で予算の内なので、両方
            assertEquals(listOf("n1a", "n1b", "n2a", "n2b", "c1", "c2"), b.tick())
            assertEquals(1, b.h.scheduler.budgetCutTicks.get())
            // 3台目を配り切った tick は、時間が半分を超えても打ち切りに数えない
            assertEquals(listOf("n3a", "n3b"), b.tick())
            assertEquals(1, b.h.scheduler.budgetCutTicks.get())
        }
    }

    @Test
    fun `配り切った・実行し切ったtickは、予算を超えても打ち切りに数えない`() = timeout(limit) {
        Budgeted(100).use { b ->
            val m = b.machine()
            // 通知: 1台だけで、予算の半分を大きく超えるが、残りはない
            b.notify(m, "n", 500)
            assertEquals(listOf("n"), b.tick())
            assertEquals(0, b.h.scheduler.budgetCutTicks.get())
            // ホスト呼び出し: 最後の1件で予算を超えるが、残りはない
            b.call(m, "c1", 10)
            b.call(m, "c2", 500)
            assertEquals(listOf("c1", "c2"), b.tick())
            assertEquals(0, b.h.scheduler.budgetCutTicks.get())
            assertEquals(0, b.h.scheduler.carriedMachines.get())
            // 残りがあれば数える
            b.call(m, "c3", 500)
            b.call(m, "c4", 1)
            assertEquals(listOf("c3"), b.tick())
            assertEquals(1, b.h.scheduler.budgetCutTicks.get())
        }
    }

    @Test
    fun `通知が毎tick予算を使い切っても、ホスト呼び出しは毎tick1件進む`() = timeout(limit) {
        Budgeted(100).use { b ->
            val m = b.machine()
            val other = b.machine()
            b.call(m, "c1", 1)
            b.call(m, "c2", 1)
            // 毎 tick、配るだけで予算を使い切る通知
            b.notify(other, "n1", 1_000)
            assertEquals(listOf("n1", "c1"), b.tick())
            b.notify(other, "n2", 1_000)
            assertEquals(listOf("n2", "c2"), b.tick())
            b.notify(other, "n3", 1_000)
            assertEquals(listOf("n3"), b.tick())
            // 1 tick 目だけ、c2 が残ったので数える。2・3 tick 目は、予算を使い切っても残りがない
            assertEquals(1, b.h.scheduler.budgetCutTicks.get())
        }
    }

    @Test
    fun `呼び出しの致命的なエラーでtickを抜けても、実行していた台と手を付けていない台の残りは後のtickで実行される`() = timeout(limit) {
        Budgeted(Long.MAX_VALUE).use { b ->
            val bad = b.machine()
            val good = b.machine()
            bad.submitHostCall(0) { throw OutOfMemoryError("test") }
            b.call(bad, "bad-after", 1)
            b.call(good, "good", 1)
            assertThrows(OutOfMemoryError::class.java) { b.h.scheduler.tick() }
            assertTrue(b.log.isEmpty())
            assertEquals(setOf("bad-after", "good"), b.tick().toSet())
            assertEquals(0, bad.pendingHostCalls)
            assertEquals(0, good.pendingHostCalls)
            // 印が立ったままになっていない（空を見て下ろし、また積める）
            b.call(bad, "bad-again", 1)
            b.call(good, "good-again", 1)
            assertEquals(setOf("bad-again", "good-again"), b.tick().toSet())
        }
    }

    @Test
    fun `通知の致命的なエラーでtickを抜けても、持ち越した台と投げた台の残りは後のtickで配られる`() = timeout(limit) {
        Budgeted(Long.MAX_VALUE).use { b ->
            val bad = b.machine()
            val good = b.machine()
            bad.postHostCallback { throw OutOfMemoryError("test") }
            b.notify(bad, "bad-after", 1)
            b.notify(good, "good", 1)
            assertThrows(OutOfMemoryError::class.java) { b.h.scheduler.tick() }
            assertTrue(b.log.isEmpty())
            assertEquals(setOf("bad-after", "good"), b.tick().toSet())
            b.notify(bad, "bad-again", 1)
            b.notify(good, "good-again", 1)
            assertEquals(setOf("bad-again", "good-again"), b.tick().toSet())
        }
    }

    @Test
    fun `予算で持ち越した通知も、印が合っていて二重に積まれない`() = timeout(limit) {
        Budgeted(2).use { b ->
            val x = b.machine()
            val y = b.machine()
            b.notify(x, "x1", 10)
            b.notify(y, "y1", 10)
            assertEquals(listOf("x1"), b.tick())
            // 持ち越している間に積んだ通知は、同じ台の1回の配布にまとまる（列には1回だけ載る）
            b.notify(y, "y2", 0)
            assertEquals(listOf("y1", "y2"), b.tick())
            assertEquals(emptyList<String>(), b.tick())
        }
    }

    @Test
    fun `持ち越しの列にいる間に止めた台は、回ってきたときに印が下り、起動し直した後の呼び出しをまた積める`() = timeout(limit) {
        Budgeted(100).use { b ->
            val x = b.machine()
            val y = b.machine()
            b.call(x, "x1", 200)
            val cancelled = listOf(b.call(y, "y1", 1), b.call(y, "y2", 1))
            // x が予算を使い切り、y は手を付けずに持ち越しの列に残る
            assertEquals(listOf("x1"), b.tick())
            assertEquals(2, y.pendingHostCalls)
            y.stop()
            assertTrue(cancelled.all { it.isCompletedExceptionally })
            assertEquals(0, y.pendingHostCalls)
            // 回ってきても何も実行せず、印を下ろす
            assertEquals(emptyList<String>(), b.tick())
            // 印が下りているので、積み直した呼び出しが列に載り、実行される
            val again = b.call(y, "y3", 1)
            assertEquals(listOf("y3"), b.tick())
            assertEquals("y3", again.get())
            assertEquals(0, y.pendingHostCalls)
        }
    }

    @Test
    fun `出力が残り続ける台は、予算で打ち切る tick をまたいでも1 tick に2回配られず、ほかの台を飢えさせない`() = timeout(limit) {
        Budgeted(100).use { b ->
            val held = b.machine()
            val p = b.machine()
            val q = b.machine()
            // 毎 tick、書ききれずに自分を積み直す台（1 tick に 1 バイト書いて時計を進め、予算の半分を超える）
            held.console.cellsPerTick = 1
            held.console.retarget(object : ConsoleSink {
                override val lock = ReentrantLock(true)
                override val cost = 1L

                override fun write(bytes: ByteArray, budget: Long): Int {
                    b.clock.addAndGet(1_000)
                    b.log += "held"
                    return 1
                }

                override fun writeLastLine(line: ByteArray) = Unit
            })
            held.writeConsole(ByteArray(10))
            b.notify(p, "p", 1_000)
            b.notify(q, "q", 1_000)
            // 1 tick に1台ずつ。held は積み直しで次の tick の後ろに回り、p・q が先に配られる
            assertEquals(listOf("held"), b.tick())
            assertEquals(listOf("p"), b.tick())
            assertEquals(listOf("q"), b.tick())
            assertEquals(listOf("held"), b.tick())
            assertEquals(listOf("held"), b.tick())
        }
    }

    @Test
    fun `致命的なエラーの時点で1台の上限に達していた台も、失われずに後のtickで実行される`() = timeout(limit) {
        Budgeted(Long.MAX_VALUE).use { b ->
            val capped = b.machine(maxHostCallsPerTick = 1)
            val bad = b.machine()
            val good = b.machine()
            b.call(capped, "capped-1", 1)
            b.call(capped, "capped-2", 1)
            bad.submitHostCall(0) { throw OutOfMemoryError("test") }
            b.call(bad, "bad-after", 1)
            b.call(good, "good", 1)
            // capped は上限に達して again に入った後で、bad が投げる
            assertThrows(OutOfMemoryError::class.java) { b.h.scheduler.tick() }
            assertEquals(listOf("capped-1"), b.log.toList())
            assertEquals(setOf("capped-2", "bad-after", "good"), b.tick().toSet())
            assertEquals(0, capped.pendingHostCalls)
            // 印が立ったままになっていない
            b.call(capped, "capped-again", 1)
            assertEquals(listOf("capped-again"), b.tick())
        }
    }

    /** 時計を [cost] 進めて [name] を記録し、9 を返すメインスレッドのメソッド `m` を持つデバイス */
    private class ClockDevice(private val b: Budgeted, private val name: String, private val cost: Long) : Device {
        override val kind = "test:budget"
        override val methods: DeviceMethods = DeviceMethods.builder().mainThread("m") { _, _ ->
            b.clock.addAndGet(cost)
            b.log += name
            arrayOf(DeviceValue.of(9L))
        }.build()
    }

    @Test
    fun `ブロッキング型のcallOnMainThreadは、予算で後のtickに回っても結果まで待つ`() = timeout(limit) {
        Budgeted(100).use { b ->
            val hog = b.machine()
            val m = b.machine().also { it.fillFuel() }
            // 予算を使い切る呼び出しを先に積み、プロセスの呼び出しを後ろに並べる
            b.call(hog, "hog", 1_000)
            val got = AtomicReference<String>()
            val pid = m.spawnTest(b.h.program(emptyModule()), doing { ctx -> got.set(ctx.callOnMainThread { b.log += "p"; "done" }) })
            eventually { m.pendingHostCalls == 1 }
            // hog が予算を使い切り、プロセスの呼び出しは手を付けずに持ち越す。プロセスは待ったまま
            assertEquals(listOf("hog"), b.tick())
            assertEquals(1, b.h.scheduler.carriedMachines.get())
            assertEquals(1, m.pendingHostCalls)
            assertNull(got.get())
            assertFalse(m.stateOf(pid).isTerminal)
            // 次の tick の先頭で実行し、プロセスは結果を受け取って終わる
            assertEquals(listOf("p"), b.tick())
            eventually { m.stateOf(pid) == ProcessState.EXITED }
            assertEquals("done", got.get())
        }
    }

    @Test
    fun `待機点型のHostWaitは、予算で後のtickに回ってもスレッドを持たずに待ち、結果を受け取る`() = timeout(limit) {
        Budgeted(100).use { b ->
            val hog = b.machine()
            val m = b.machine().also { it.fillFuel() }
            b.call(hog, "hog", 1_000)
            val wait = AtomicReference<HostWait<String>>()
            val got = AtomicReference<String>()
            val driver = TestDriver(
                ProcessKind.WAIT_POINT,
                onResume = { ctx, _ ->
                    got.set(ctx.takeHostResult(wait.get()))
                    StepResult.Exit(0)
                },
            ) { ctx ->
                val w = ctx.submitHostCall { b.log += "p"; "done" }
                wait.set(w)
                StepResult.Wait(listOf(w.key))
            }
            val pid = m.spawnTest(b.h.program(emptyModule()), driver)
            eventually { m.pendingHostCalls == 1 && m.isAtWaitPoint }
            assertEquals(listOf("hog"), b.tick())
            assertEquals(1, b.h.scheduler.carriedMachines.get())
            // 持ち越しの列にいる間も、待機点で待ったまま（断らず、捨てない）
            assertEquals(1, m.pendingHostCalls)
            assertTrue(m.isAtWaitPoint)
            assertFalse(wait.get().future.isDone)
            assertEquals(ProcessState.WAITING_EVENT, m.stateOf(pid))
            assertEquals(listOf("p"), b.tick())
            eventually { m.stateOf(pid) == ProcessState.EXITED }
            assertEquals("done", got.get())
        }
    }

    @Test
    fun `待たずに積んだデバイスの呼び出しは、持ち越しの列にいる間はQueuedのままで、写しを戻すと積み直して実行する`() = timeout(limit) {
        Budgeted(100).use { b ->
            val address = "00000000-0000-4000-8000-000000000356"
            val hog = b.machine()
            val m = b.machine()
            assertTrue(m.devices.attach(address, ClockDevice(b, "dev", 1)))
            b.call(hog, "hog", 1_000)
            val call = PendingDeviceCall(PendingDeviceCall.State.Queued(address, "m", emptyList()))
            m.lock.withLockValue { m.kernel.objects.add(call) }
            assertTrue(m.dispatchPendingDeviceCall(0, call) > 0)
            assertEquals(listOf("hog"), b.tick())
            assertEquals(1, b.h.scheduler.carriedMachines.get())
            // 持ち越しの列にいる間: 実行し始めていないので Queued で写す（Running・interrupted にしない）
            val snapshot = m.lock.withLockValue { call.snapshot() }
            assertEquals(PendingDeviceCall.Snapshot.Queued(address, "m", emptyList()), snapshot)
            assertFalse(m.lock.withLockValue { call.isReady(WaitCondition.READABLE) })

            // 写しを別のマシンに戻すと、積み直して実行する（保存から戻したのと同じ。ADR 0077）
            val restoredOn = b.machine()
            assertTrue(restoredOn.devices.attach(address, ClockDevice(b, "restored", 1)))
            val restored = PendingDeviceCall.restore(snapshot)
            restoredOn.lock.withLockValue { restoredOn.kernel.objects.add(restored) }
            assertTrue(restoredOn.dispatchPendingDeviceCall(0, restored) > 0)

            // 元の呼び出しは次の tick の先頭で、戻した呼び出しはその後ろで実行する
            assertEquals(listOf("dev", "restored"), b.tick())
            assertEquals(CallResult.Values(listOf(DeviceValue.of(9L))), m.lock.withLockValue { call.result })
            assertEquals(CallResult.Values(listOf(DeviceValue.of(9L))), restoredOn.lock.withLockValue { restored.result })
        }
    }

    /** 待機点型のプロセスが、メインスレッドのメソッドを積む口 */
    enum class DeviceCallPath { BEGIN_INVOKE, START_BY_ADDRESS, START_BY_FD }

    /**
     * 上の「待たずに積んだデバイスの呼び出し」と違い、プロセスを通して積む（p1 の `[method]device.invoke` の
     * `beginDeviceInvoke`、WIT の `start` の `startDeviceCall`）。ほかの台が予算を使い切って呼び出しが持ち越されても、
     * プロセスは待機点でスレッドを持たずに待ち続け、呼び出しは Queued のまま（写しにも Queued で入る）で、次の tick に結果を受け取って終わる
     */
    @ParameterizedTest
    @EnumSource(DeviceCallPath::class)
    fun `待機点型のプロセスが積んだメインスレッドのデバイス呼び出しは、予算で持ち越されてもQueuedのまま待ち、結果を受け取って終わる`(path: DeviceCallPath) = timeout(limit) {
        Budgeted(100).use { b ->
            val address = "00000000-0000-4000-8000-000000000736"
            val hog = b.machine()
            // 呼び出しの燃料（DeviceLimits.CALL_FUEL）を1 tick 分で払えるようにする（燃料の補充を待つ tick を挟まない）
            val m = b.machine(fuelPerTick = 1_000_000)
            assertTrue(m.devices.attach(address, ClockDevice(b, "dev", 1)))
            m.fillFuel()
            // 予算を使い切る呼び出しを先に積み、プロセスの呼び出しを同じ tick の後ろに並べる
            b.call(hog, "hog", 1_000)
            val callFd = AtomicReference<Int>()
            val callId = AtomicReference<Int>()
            val got = AtomicReference<CallResult>()
            val driver = TestDriver(
                ProcessKind.WAIT_POINT,
                onResume = { ctx, ready ->
                    val result = ctx.takeDeviceCall(callFd.get())
                    if (result == null) {
                        StepResult.Wait(ready)
                    } else {
                        got.set(result)
                        StepResult.Exit(0)
                    }
                },
            ) { ctx ->
                val key = when (path) {
                    DeviceCallPath.BEGIN_INVOKE -> {
                        val s = ctx.beginDeviceInvoke(ctx.openDevice(address), "m", emptyList(), mayWait = true)
                        assertTrue(s is DeviceInvokeStart.Waiting, "メインスレッドのメソッドは待つ")
                        val w = s as DeviceInvokeStart.Waiting
                        callFd.set(w.callFd)
                        w.key
                    }
                    DeviceCallPath.START_BY_ADDRESS -> {
                        val fd = ctx.startDeviceCall(address, "m", emptyList())
                        callFd.set(fd)
                        WaitKey(ctx.objectOf(fd), WaitCondition.READABLE)
                    }
                    DeviceCallPath.START_BY_FD -> {
                        val fd = ctx.startDeviceCall(ctx.openDevice(address), "m", emptyList())
                        callFd.set(fd)
                        WaitKey(ctx.objectOf(fd), WaitCondition.READABLE)
                    }
                }
                callId.set(key.objectId)
                assertNull(ctx.takeDeviceCall(callFd.get()), "まだ実行していない")
                StepResult.Wait(listOf(key))
            }
            val pid = m.spawnTest(b.h.program(emptyModule()), driver)
            eventually { m.pendingHostCalls == 1 && m.isAtWaitPoint }
            // hog が予算を使い切り、プロセスの台は手を付けずに持ち越す
            assertEquals(listOf("hog"), b.tick())
            assertEquals(1, b.h.scheduler.carriedMachines.get())
            assertEquals(1, m.pendingHostCalls)
            // 持ち越しの列にいる間も、待機点でスレッドを持たずに待ったまま（again を返さず、断らず、捨てない）
            assertTrue(m.isAtWaitPoint)
            assertEquals(ProcessState.WAITING_EVENT, m.stateOf(pid))
            // ワーカーは WAITING_EVENT にしてロックを放した後で、ロックを取り直して thread を外すので、外れるまで待つ
            assertNotNull(m.lock.withLockValue { m.runtime(pid) }, "待機点のプロセスの runtime がある")
            eventually(5_000, "待機点でスレッドが外れない") { m.lock.withLockValue { m.runtime(pid)?.thread == null } }
            val call = m.lock.withLockValue { m.kernel.objects[callId.get()] as PendingDeviceCall }
            assertTrue(m.lock.withLockValue { call.state } is PendingDeviceCall.State.Queued, "実行し始めるまでは Queued")
            // マシン全体の写しにも Queued で入る（実行中の interrupted にしない）
            val copy = m.captureCopy(CapturePolicy.SKIP_IF_TRANSIENT)
            assertTrue(copy != null, "待機点で待っている間は写せる")
            assertEquals(PendingDeviceCall.Snapshot.Queued(address, "m", emptyList()), (copy!!.objects[callId.get()] as PendingDeviceCall).snapshot())
            // 次の tick の先頭で実行し、プロセスは結果を受け取って終わる
            assertEquals(listOf("dev"), b.tick())
            eventually { m.stateOf(pid) == ProcessState.EXITED }
            assertEquals(CallResult.Values(listOf(DeviceValue.of(9L))), got.get())
        }
    }

    /** fd [fd] が指すオブジェクトの ID */
    private fun ProcessContext.objectOf(fd: Int): Int = withKernelLock { kernel.processes[pid]!!.handles[fd]!!.objectId }

    @Test
    fun `重なったtickは持ち越しの列を触らずに返し、残りは後のtickで処理する`() = timeout(limit) {
        Budgeted(Long.MAX_VALUE).use { b ->
            val m = b.machine()
            val other = b.machine()
            val before = b.h.scheduler.now
            // 呼び出しの中から（同じスレッドで）と、ほかのスレッドから、tick を重ねて呼ぶ
            m.submitHostCall(0) {
                b.h.scheduler.tick()
                val t = Thread { b.h.scheduler.tick() }
                t.start()
                t.join()
                b.log += "m"
            }
            b.call(other, "other", 1)
            assertEquals(listOf("m", "other"), b.tick())
            assertEquals(2, b.h.scheduler.overlappedTicks.get())
            // 重なった tick も番号は進める
            assertEquals(before + 3, b.h.scheduler.now)
            // 重なった tick の間に積んだものは、後の tick で処理する
            b.call(m, "again", 1)
            assertEquals(listOf("again"), b.tick())
        }
    }

    @Test
    fun `予算の差し替えは次のtickから効き、外すと設定の値に戻る`() = timeout(limit) {
        Budgeted(100).use { b ->
            val s = b.h.scheduler
            val m = b.machine()
            assertNull(s.mainThreadBudgetOverrideNanos)
            for (i in 1..9) b.call(m, "c$i", 40)
            // 設定の予算（100）: 3件で止める
            assertEquals(listOf("c1", "c2", "c3"), b.tick())
            // 差し替え（40）: 1件で止める
            s.mainThreadBudgetOverrideNanos = 40
            assertEquals(40L, s.mainThreadBudgetOverrideNanos)
            assertEquals(listOf("c4"), b.tick())
            // 予算なし（比べる基準）: 残りを全部
            s.mainThreadBudgetOverrideNanos = Long.MAX_VALUE
            for (i in 10..12) b.call(m, "c$i", 40)
            assertEquals((5..12).map { "c$it" }, b.tick())
            // 外すと設定の値に戻る
            s.mainThreadBudgetOverrideNanos = null
            assertNull(s.mainThreadBudgetOverrideNanos)
            for (i in 13..17) b.call(m, "c$i", 40)
            assertEquals(listOf("c13", "c14", "c15"), b.tick())
            assertThrows(IllegalArgumentException::class.java) { s.mainThreadBudgetOverrideNanos = 0 }
            assertNull(s.mainThreadBudgetOverrideNanos)
        }
    }

    @Test
    fun `負荷試験の数え口は、打ち切ったtick・持ち越した台・実行した件数と時間を数える`() = timeout(limit) {
        Budgeted(100).use { b ->
            val s = b.h.scheduler
            val a = b.machine()
            val c = b.machine()
            for (i in 1..3) b.call(a, "a$i", 60)
            b.call(c, "c1", 10)
            b.notify(a, "n1", 20)
            // 通知 20、a1・a2（60・60）で予算を超えて止める。c は手を付けずに持ち越す
            assertEquals(listOf("n1", "a1", "a2"), b.tick())
            assertEquals(1L, s.budgetCutTickCount)
            assertEquals(1L, s.carriedMachineCount)
            assertEquals(2L, s.hostCallsRunTotal)
            assertEquals(20L, s.notifyNanosTotal)
            assertEquals(120L, s.hostCallNanosTotal)
            assertEquals(2L, a.hostCallRunCount)
            assertEquals(0L, c.hostCallRunCount)
            // c1・a3 で残りがなくなる（打ち切りは増えない）
            assertEquals(listOf("c1", "a3"), b.tick())
            assertEquals(1L, s.budgetCutTickCount)
            assertEquals(4L, s.hostCallsRunTotal)
            assertEquals(190L, s.hostCallNanosTotal)
            assertEquals(3L, a.hostCallRunCount)
            assertEquals(1L, c.hostCallRunCount)
        }
    }
}
