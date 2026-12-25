package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import pro.ikili.kibicomputers.core.kernel.io.ByteStream
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessRuntime
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.wait.WaitCondition
import pro.ikili.kibicomputers.core.kernel.wait.WaitKey
import pro.ikili.kibicomputers.core.runtime.FakeModule
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 燃料待ちを起こす途中で投げても、待ち手を失わず、二重にも動かさない（#1327）。数えるのは受け取った手持ちの回数（1 tick に 1 回） */
@Timeout(5, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
internal class FuelWakeFailureTest {
    /**
     * 1 tick に 1 回だけ手持ちを受け取り、使い切って燃料を待つプロセス。[ProcessKind.WAIT_POINT] なら、手持ちを使い切ってから stream を待ち、
     * 燃料のないうちに届いた 1 バイト（[settledLocked]）で起こされて、スレッドを持たない燃料待ちになる
     */
    private class Spin(h: Harness, private val m: Machine, kind: ProcessKind) {
        private val input = m.lock.withLockValue { ByteStream(16).also { m.kernel.objects.add(it) } }
        val rt: ProcessRuntime = if (kind == ProcessKind.BLOCKING) {
            m.spawnRt(h.program(spinForever()), runDriver())
        } else {
            val module = FakeModule.builder().fuelMetered().export("run", VOID) { ctx, _ -> ctx.step(FUEL); LongArray(0) }.build()
            val step = { ctx: ProcessContext ->
                ctx.instance.call("run")
                StepResult.Wait(listOf(WaitKey(input.id, WaitCondition.READABLE)))
            }
            val resume = { ctx: ProcessContext, _: List<WaitKey> ->
                m.lock.withLockValue { input.read(ByteArray(1), 0, 1, m.registry) }
                step(ctx)
            }
            m.spawnRt(h.program(module), TestDriver(kind, onResume = resume, onStart = step))
        }

        /** 燃料待ちの列に戻っている（スレッドを持たない待ち手は、スレッドも外れている）。stream を待っていれば 1 バイト送る */
        private fun settledLocked(): Boolean {
            if (rt.process.state == ProcessState.WAITING_EVENT && input.availableBytes().isEmpty()) input.write(byteArrayOf(1), 0, 1, m.registry)
            return m.fuelWaiterCount == 1 && !rt.fuelReady && rt.fuelWaitThreadless == (rt.thread == null)
        }

        private fun describe() = "${rt.process.state}、燃料 ${m.kernel.fuel}、手持ち ${rt.fuelGrants} 回、燃料待ち ${m.fuelWaiterCount}、${rt.lastError}"

        /** 今の tick の燃料を使い切って待つまで待ち、受け取った手持ちの回数を返す（起動のときの回数に頼らない） */
        fun startWaiting(h: Harness): Long {
            var grants = 0L
            eventuallyLocked(m, { "燃料を使い切って待たない: ${describe()}" }) {
                grants = rt.fuelGrants
                settledLocked() && m.fuelAccount.lastRefillTick == h.scheduler.now && m.kernel.fuel <= 0
            }
            return grants
        }

        /** 手持ちを [grants] 回受け取り、使い切って燃料待ちの列に戻るまで待つ */
        fun awaitWaiting(grants: Long) = eventuallyLocked(m, { "手持ちを $grants 回受け取って待つはず: ${describe()}" }) {
            settledLocked() && rt.fuelGrants == grants
        }
    }

    /** ディスパッチャーが [target] の待ち手を起こす途中で、1 回だけ投げる */
    private fun failOnce(h: Harness, target: Machine, queued: Boolean) {
        val left = AtomicInteger(1)
        h.scheduler.hooks.duringFuelWake = { m, _, q ->
            if (m === target && q == queued && Thread.currentThread() === h.scheduler.dispatcher.thread && left.getAndDecrement() > 0) {
                throw OutOfMemoryError("test")
            }
        }
    }

    @Test
    fun `1台で1回失敗しても、ほかの台はその tick に、その台は次の tick に進む`() {
        Harness().use { h ->
            val (a, b) = List(2) { h.machine(fuelPerTick = FUEL, fuelSlice = FUEL) }
            val pa = Spin(h, a, ProcessKind.BLOCKING)
            val pb = Spin(h, b, ProcessKind.BLOCKING)
            h.scheduler.tick()
            val ga = pa.startWaiting(h)
            val gb = pb.startWaiting(h)
            failOnce(h, a, queued = false)
            h.scheduler.tick()
            pb.awaitWaiting(gb + 1)
            eventuallyEquals(1L) { h.scheduler.dispatcher.failures.get() }
            pa.awaitWaiting(ga)
            h.scheduler.tick()
            pa.awaitWaiting(ga + 1)
            pb.awaitWaiting(gb + 2)
            a.stop()
            b.stop()
        }
    }

    @ParameterizedTest(name = "{0}、CPU の待ち行列へ入れた後={1}")
    @CsvSource("BLOCKING,false", "BLOCKING,true", "WAIT_POINT,false", "WAIT_POINT,true")
    fun `起こす途中のどこで投げても、待ち手を失わず二重にも動かさない`(kind: ProcessKind, queued: Boolean) {
        Harness().use { h ->
            val m = h.machine(fuelPerTick = FUEL, fuelSlice = FUEL)
            val p = Spin(h, m, kind)
            h.scheduler.tick()
            var grants = p.startWaiting(h)
            failOnce(h, m, queued)
            h.scheduler.tick()
            eventuallyEquals(1L) { h.scheduler.dispatcher.failures.get() }
            // 入れる前なら次の tick にやり直し、入れた後ならこの tick に 1 回だけ動く
            if (queued) grants++
            p.awaitWaiting(grants)
            repeat(3) {
                h.scheduler.tick()
                p.awaitWaiting(++grants)
            }
            eventuallyEquals(null, "CPU を持ったまま") { m.cpu.currentOwner }
            assertEquals(0, m.cpu.waiting)
            assertFalse(m.cpu.hasReservation(p.rt), "受け取る者のいない予約が残った")
            m.stop()
        }
    }

    @Test
    fun `入れた後に投げて列に残った待ち手が、もう別のものを待っていれば、起こし直さずに外す`() {
        Harness().use { h ->
            val m = h.machine(fuelPerTick = FUEL, fuelSlice = FUEL)
            val input = m.lock.withLockValue { ByteStream(16).also { m.kernel.objects.add(it) } }
            val module = FakeModule.builder().fuelMetered().import("env", "h", VOID).export("run", VOID) { ctx, _ ->
                ctx.step(FUEL + 1) // 1 回だけ燃料を待つ
                ctx.callImport("env", "h")
            }.build()
            val driver = runDriver(configure = { ctx, b ->
                b.host(ctx) { c, _, _ ->
                    c.block(listOf(WaitKey(input.id, WaitCondition.READABLE)))
                    LongArray(0)
                }
            })
            val rt = m.spawnRt(h.program(module), driver)
            h.scheduler.tick()
            eventuallyLocked(m, { "燃料を待たない: ${rt.process.state}" }) { rt.process.state == ProcessState.WAITING_FUEL && m.fuelWaiterCount == 1 }
            failOnce(h, m, queued = true)
            h.scheduler.tick()
            eventuallyLocked(m, { "入力を待たない: ${rt.process.state}" }) { rt.process.state == ProcessState.WAITING_EVENT }
            // 残った待ち手は、燃料を返したとき（giveBack）か次の tick に外れる
            h.scheduler.tick()
            eventuallyEquals(0) { m.fuelWaiterCount }
            assertFalse(m.cpu.hasReservation(rt), "CPU に着かないスレッドの予約を取った")
            m.stop()
        }
    }

    private companion object {
        const val FUEL = 100L
    }
}
