package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.gcRecountFuel
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.fuel.FuelCosts
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import java.time.Duration
import org.junit.jupiter.api.assertTimeoutPreemptively as timeout

/**
 * `exec` の経路（挿入 → 待機点への変換 → コンパイルあり）で、待ち点ごとに GC のオブジェクトの勘定を生きている量で数え直す（#1002）。
 *
 * コマンドは、止まらない葉の関数で 4 KiB の i8 の配列（64 + 16 × 4,096 バイトで数える）を作り、`fd_write` を呼ぶ（止まりうる `_start` にする）
 * のを 300 回繰り返す。累計は約 19 MiB で、マシンの RAM（2 MiB）の何倍にもなる。待ち点は燃料切れの巻き戻し（1 tick の燃料を小さくする）と、入出力の待ち（`poll_oneoff`。1 tick の燃料を大きくして巻き戻しを起こさない）
 */
class GcRecountExecTest {
    private val limit = Duration.ofSeconds(120)

    /** [nullGlobals] は、使わない null の `(mut anyref)` のグローバルを足す数（#1073） */
    private fun command(keep: Boolean, poll: Boolean = false, pollFirst: Boolean = false, nullGlobals: Int = 0): ByteArray = WitTool.wat(
        """
        (module
          (type %b (array (mut i8)))
          (type %c (struct (field anyref) (field anyref)))
          (import "wasi_snapshot_preview1" "fd_write" (func %fd_write (param i32 i32 i32 i32) (result i32)))
          (import "wasi_snapshot_preview1" "poll_oneoff" (func %poll_oneoff (param i32 i32 i32 i32) (result i32)))
          (import "wasi_snapshot_preview1" "proc_exit" (func %exit (param i32)))
          (memory (export "memory") 1)
          (global %keep (mut anyref) (ref.null any))
          ${(0 until nullGlobals).joinToString(" ") { "(global %n$it (mut anyref) (ref.null any))" }}
          (func %make (result i32)
            (local %a (ref null %b))
            (local.set %a (array.new_default %b (i32.const 4096)))
            ${if (keep) "(global.set %keep (struct.new %c (local.get %a) (global.get %keep)))" else ""}
            (array.len (local.get %a)))
          (func (export "_start")
            (local %i i32)
            (i32.store (i32.const 0) (i32.const 16))
            (i32.store (i32.const 4) (i32.const 1))
            (i32.store8 (i32.const 16) (i32.const 46))
            ;; 相対の単調時計（id 1）で 1 ms 待つ購読（48 バイト。型 0 = 時計、id は 16、時間は 24、精度は 32、フラグは 40）
            (i32.store (i32.const 64) (i32.const 1))
            (i64.store (i32.const 72) (i64.const 1000000))
            (loop %l
              ${if (pollFirst) "(drop (call %poll_oneoff (i32.const 48) (i32.const 256) (i32.const 1) (i32.const 512)))" else ""}
              (drop (call %make))
              ${if (pollFirst) "" else if (poll) "(drop (call %poll_oneoff (i32.const 48) (i32.const 256) (i32.const 1) (i32.const 512)))" else "(drop (call %fd_write (i32.const 1) (i32.const 0) (i32.const 1) (i32.const 8)))"}
              (local.set %i (i32.add (local.get %i) (i32.const 1)))
              (br_if %l (i32.lt_u (local.get %i) (i32.const 300))))
            (call %exit (i32.const 0))))
        """.trimIndent().replace('%', '$'),
    )

    /** [command] を動かし、終わった状態と終了コードを返す（[setup] は exec の前にフックを付ける） */
    private fun run(
        command: ByteArray,
        fuelPerTick: Long = 50_000,
        setup: (Harness, Machine) -> Unit = { _, _ -> },
        check: (Harness, Machine, Int) -> Unit,
    ) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val m = h.machine(fuelPerTick = fuelPerTick, memoryBytes = 2L shl 20)
            setup(h, m)
            m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
            val f = m.vfs.open(VfsPath.parse("/cmd"), OpenOptions(read = true, write = true, create = true, truncate = true))
            m.vfs.write(f, command, 0, command.size)
            val pid = m.exec("/cmd", KernelDrivers.DEFAULT, SpawnOptions())
            assertEquals(ProcessKind.WAIT_POINT, m.lock.withLockValue { m.kernel.processes[pid]!!.kind })
            eventually(60_000, "終わらない") {
                h.scheduler.tick()
                m.stateOf(pid).isTerminal
            }
            check(h, m, pid)
        }
    }

    @Test
    fun `捨てる配列を累計でRAMの何倍も作るコマンドは、待ち点で数え直して最後まで動く`() = timeout(limit) {
        run(command(keep = false)) { h, m, pid ->
            assertEquals(ProcessState.EXITED, m.stateOf(pid))
            assertEquals(0, m.lock.withLockValue { m.kernel.processes[pid]?.exitCode })
            assertTrue(h.scheduler.gcRecounts.get() > 0, "数え直していない")
            // 累計（約 19 MiB）のうち、RAM（2 MiB）を超える分は返している
            assertTrue(h.scheduler.gcRecountReleased.get() > (16L shl 20), "返した量 ${h.scheduler.gcRecountReleased.get()}")
        }
    }

    @Test
    fun `入出力の待ち（poll_oneoff）でも、待ち点で数え直して最後まで動く`() = timeout(limit) {
        // 1 tick の燃料を大きくして、燃料切れの巻き戻しを起こさない。数え直しは入出力の待ち（StepResult.Wait）の道だけで起きる
        run(command(keep = false, poll = true), fuelPerTick = 500_000_000) { h, m, pid ->
            assertEquals(ProcessState.EXITED, m.stateOf(pid))
            assertEquals(0, m.lock.withLockValue { m.kernel.processes[pid]?.exitCode })
            assertTrue(h.scheduler.gcRecounts.get() > 0, "数え直していない")
            assertTrue(h.scheduler.gcRecountReleased.get() > (16L shl 20), "返した量 ${h.scheduler.gcRecountReleased.get()}")
        }
    }

    @Test
    fun `数え直しの費用は、辿った手間をそのまま燃料にし、燃料を計測しないプロセスでは0`() {
        assertEquals(1234L * FuelCosts.GC_RECOUNT_WORK, gcRecountFuel(1234, unmetered = false))
        assertTrue(gcRecountFuel(1234, unmetered = false) > 0)
        assertEquals(0L, gcRecountFuel(1234, unmetered = true))
    }

    /**
     * 数え直しの費用（フックで 1 回 [cost] に差し替える）が、実際にマシンの燃料から引かれたことを確かめる。
     * 差し替えた費用はコマンド自身の燃料（4 KiB の配列 300 個で約 130 万）より十分大きいので、どこかの道で引き忘れると `fuelConsumed` が足りなくなる
     */
    private fun assertRecountCharged(h: Harness, cost: Long) {
        val recounts = h.scheduler.gcRecounts.get()
        assertTrue(recounts >= 10, "数え直しが少ない: $recounts")
        assertEquals(recounts * cost, h.scheduler.gcRecountFuel.get())
        assertTrue(h.scheduler.fuelConsumed.get() >= recounts * cost, "使った燃料 ${h.scheduler.fuelConsumed.get()}、数え直し $recounts 回")
        assertEquals(0L, h.scheduler.gcRecountFailures.get())
    }

    @Test
    fun `入出力の待ち（Wait）の道で数え直した費用は、マシンの燃料から引く`() = timeout(limit) {
        val cost = 1_000_000L
        run(command(keep = false, poll = true), fuelPerTick = 500_000_000, setup = { h, _ -> h.scheduler.hooks.gcRecountFuel = { cost } }) { h, m, pid ->
            assertEquals(ProcessState.EXITED, m.stateOf(pid))
            assertRecountCharged(h, cost)
        }
    }

    @Test
    fun `燃料切れの巻き戻し（WaitFuel）の道で数え直した費用は、マシンの燃料から引く`() = timeout(limit) {
        val cost = 1_000_000L
        run(command(keep = false), setup = { h, _ -> h.scheduler.hooks.gcRecountFuel = { cost } }) { h, m, pid ->
            assertEquals(ProcessState.EXITED, m.stateOf(pid))
            assertRecountCharged(h, cost)
            // この道では、巻き戻しの費用と一緒に書き戻す残りから引く
            assertTrue(h.scheduler.fuelUnwinds.get() + h.scheduler.fuelYields.get() > 0, "巻き戻していない")
        }
    }

    @Test
    fun `数え直しの間に待つ条件がそろい、CPUを持ったまま続けても、手持ちを負にせずスレッドを持って燃料を待たない`() = timeout(limit) {
        // 待ち（1 ms の時計）を登録する前の数え直しの間に 5 ms 止め、登録の時点で条件がそろった道（readyNow）に入れる。
        // 再開した直後の燃料の確かめは止まらない葉の関数（make の入口）なので、手持ちが前借りの上限より負なら、スレッドを持って燃料を待つ
        val cost = 3_000_000L
        run(
            command(keep = false, pollFirst = true),
            fuelPerTick = 1_000_000,
            setup = { h, _ ->
                h.scheduler.hooks.gcRecountFuel = { cost }
                h.scheduler.hooks.duringGcRecount = { _, _ -> Thread.sleep(5) }
            },
        ) { h, m, pid ->
            assertEquals(ProcessState.EXITED, m.stateOf(pid))
            assertRecountCharged(h, cost)
            assertEquals(0L, h.scheduler.fuelBlockingWaits.get(), "スレッドを持って燃料を待った")
        }
    }

    @Test
    fun `数え直しの間に別のスレッドのkillがインスタンスを閉じても、数え直しの不具合にせずkillで終わる`() = timeout(limit) {
        run(
            command(keep = false, poll = true),
            fuelPerTick = 500_000_000,
            setup = { h, m ->
                h.scheduler.hooks.duringGcRecount = { _, pid ->
                    // kill の finishLocked がインスタンスを閉じてから、閉じたインスタンスを辿って例外が出た形にする
                    m.lock.withLockValue {
                        val rt = m.runtimes.getValue(pid)
                        m.killRuntimeLocked(rt, KillSignal.KILL)
                        m.runner.finishLocked(rt, ProcessState.KILLED, null)
                    }
                    throw IllegalStateException("閉じたインスタンス")
                }
            },
        ) { h, m, pid ->
            assertEquals(ProcessState.KILLED, m.stateOf(pid))
            // 終わった状態はフックの中の finishLocked で見えるので、数え口は数え直しから戻ってから増える
            eventually(10_000, "数え直しから戻らない") { h.scheduler.gcRecounts.get() == 1L }
            assertEquals(0L, h.scheduler.gcRecountFailures.get())
        }
    }

    @Test
    fun `閉じていないインスタンスを辿って思いがけない例外が出たら、数え口に残し、勘定は下げない`() = timeout(limit) {
        run(
            command(keep = false, poll = true),
            fuelPerTick = 500_000_000,
            setup = { h, _ -> h.scheduler.hooks.duringGcRecount = { _, _ -> throw IllegalStateException("数え直しの不具合") } },
        ) { h, m, pid ->
            // 下げられないので、累計で RAM の上限に届いて止まる（#939 の振る舞い）。外からは数え口で分かる
            assertEquals(ProcessState.CRASHED, m.stateOf(pid))
            assertTrue(h.scheduler.gcRecounts.get() > 0, "数え直していない")
            assertEquals(h.scheduler.gcRecounts.get(), h.scheduler.gcRecountFailures.get())
            assertEquals(0L, h.scheduler.gcRecountReleased.get())
        }
    }

    @Test
    fun `持ち続ける配列は数え直しても下がらず、RAMの上限で止まる`() = timeout(limit) {
        run(command(keep = true)) { h, m, pid ->
            assertEquals(ProcessState.CRASHED, m.stateOf(pid))
            assertTrue(h.scheduler.gcRecounts.get() > 0, "数え直していない")
        }
    }

    @Test
    fun `nullのグローバルを回る手間も、数え直しの手間と実際に引く燃料に数える`() = timeout(limit) {
        // 待ち点で生きているオブジェクトはない（keep = false）。違いは使わない null のグローバルの数だけ（#1073）
        val extra = 500
        val perRecount = mutableListOf<Long>()
        for (n in listOf(0, extra)) {
            run(command(keep = false, poll = true, nullGlobals = n), fuelPerTick = 500_000_000) { h, m, pid ->
                assertEquals(ProcessState.EXITED, m.stateOf(pid))
                val recounts = h.scheduler.gcRecounts.get()
                val work = h.scheduler.gcRecountWork.get()
                val fuel = h.scheduler.gcRecountFuel.get()
                assertTrue(recounts > 0, "数え直していない")
                assertEquals(0L, h.scheduler.gcRecountFailures.get())
                // 数え直しごとの手間は、グローバルの数（どの回も同じ）
                assertEquals(0L, work % recounts, "手間 $work、数え直し $recounts 回")
                assertEquals(work * FuelCosts.GC_RECOUNT_WORK, fuel)
                assertTrue(h.scheduler.fuelConsumed.get() >= fuel, "使った燃料 ${h.scheduler.fuelConsumed.get()}、数え直しの燃料 $fuel")
                perRecount += work / recounts
            }
        }
        // 直す前は、どちらも 0 だった（null の参照と参照でないグローバルは課金していなかった）
        assertTrue(perRecount[0] > 0, "グローバルを回る手間を数えていない: $perRecount")
        assertEquals(extra.toLong(), perRecount[1] - perRecount[0], "1 回の手間: $perRecount")
    }
}
