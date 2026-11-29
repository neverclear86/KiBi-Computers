package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.process.ProcessDriver
import pro.ikili.kibicomputers.core.kernel.process.ProcessDriverFactory
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.gcRecountFuel
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.WasmHostFunction
import pro.ikili.kibicomputers.core.runtime.WasmHostImport
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.fuel.FuelCosts
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.core.wasi.p1.P1
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.assertTimeoutPreemptively as timeout

/**
 * `exec` の経路（挿入 → 待機点への変換 → コンパイルあり）で、待ち点ごとに GC のオブジェクトの勘定を生きている量で数え直す（#1002）。
 *
 * コマンドは、止まらない葉の関数で 4 KiB の i8 の配列（64 + 16 × 4,096 バイトで数える）を作り、`fd_write` を呼ぶ（止まりうる `_start` にする）
 * のを 300 回繰り返す。累計は約 19 MiB で、マシンの RAM（2 MiB）の何倍にもなる。待ち点は燃料切れの巻き戻し（1 tick の燃料を小さくする）と、入出力の待ち（`poll_oneoff`。1 tick の燃料を大きくして巻き戻しを起こさない）
 */
class GcRecountExecTest {
    private val limit = Duration.ofSeconds(120)

    /**
     * [instantiateAt] があれば、その回の頭で `sched_yield`（止まらない import）を 1 回呼ぶ（テストのドライバーが、そこで 2 つ目のインスタンスを作る）。
     * ないときのバイト列は今までと同じ。[count] は繰り返す回数
     */
    private fun command(
        keep: Boolean,
        poll: Boolean = false,
        pollFirst: Boolean = false,
        instantiateAt: Int? = null,
        nullGlobals: Int = 0,
        count: Int = 300,
    ): ByteArray = WitTool.wat(
        """
        (module
          (type %b (array (mut i8)))
          (type %c (struct (field anyref) (field anyref)))
          (import "wasi_snapshot_preview1" "fd_write" (func %fd_write (param i32 i32 i32 i32) (result i32)))
          (import "wasi_snapshot_preview1" "poll_oneoff" (func %poll_oneoff (param i32 i32 i32 i32) (result i32)))
          (import "wasi_snapshot_preview1" "proc_exit" (func %exit (param i32)))
          ${if (instantiateAt != null) "(import \"wasi_snapshot_preview1\" \"sched_yield\" (func %sched_yield (result i32)))" else ""}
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
              ${if (instantiateAt != null) "(if (i32.eq (local.get %i) (i32.const $instantiateAt)) (then (drop (call %sched_yield))))" else ""}
              ${if (pollFirst) "(drop (call %poll_oneoff (i32.const 48) (i32.const 256) (i32.const 1) (i32.const 512)))" else ""}
              (drop (call %make))
              ${if (pollFirst) "" else if (poll) "(drop (call %poll_oneoff (i32.const 48) (i32.const 256) (i32.const 1) (i32.const 512)))" else "(drop (call %fd_write (i32.const 1) (i32.const 0) (i32.const 1) (i32.const 8)))"}
              (local.set %i (i32.add (local.get %i) (i32.const 1)))
              (br_if %l (i32.lt_u (local.get %i) (i32.const $count))))
            (call %exit (i32.const 0))))
        """.trimIndent().replace('%', '$'),
    )

    /** [command] を動かし、終わった状態と終了コードを返す（[setup] は exec の前にフックを付ける） */
    private fun run(
        command: ByteArray,
        fuelPerTick: Long = 50_000,
        drivers: ProcessDriverFactory = KernelDrivers.DEFAULT,
        setup: (Harness, Machine) -> Unit = { _, _ -> },
        check: (Harness, Machine, Int) -> Unit,
    ) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val m = h.machine(fuelPerTick = fuelPerTick, memoryBytes = 2L shl 20)
            setup(h, m)
            m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
            val f = m.vfs.open(VfsPath.parse("/cmd"), OpenOptions(read = true, write = true, create = true, truncate = true))
            m.vfs.write(f, command, 0, command.size)
            val pid = m.exec("/cmd", drivers, SpawnOptions())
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

    /** 2 つ目のインスタンスにするモジュール（燃料を計測し、待機点に変換しない。メモリ・テーブル・GC の命令は持たない） */
    private val second: Program by lazy {
        SharedPrograms.loadMetered(WitTool.wat("(module (func (export \"f\") (result i32) (i32.const 1)))"), emptySet())
    }

    /** 作った直後の記録（数え直しの回数と、そのときのプロセスのインスタンスの数） */
    private class Instantiated(val recounts: Long, val machineRecounts: Long, val instances: Int)

    /**
     * [KernelDrivers.DEFAULT] の `sched_yield` を包み、最初の 1 回だけ、元の関数を呼んだ後に `ctx.instantiate` で [second] のインスタンスを作る
     * （[instantiate] が偽なら作らず、そのときの記録だけ取る。対照の実行用）。
     * 止まらない import を使うので、巻き直しでもう一度入ることはない
     */
    private fun instantiatingDrivers(
        h: () -> Harness,
        m: () -> Machine,
        record: AtomicReference<Instantiated>,
        instantiate: Boolean = true,
    ): ProcessDriverFactory =
        object : ProcessDriverFactory {
            override val waitImports: Set<String> get() = KernelDrivers.DEFAULT.waitImports

            override fun create(program: Program): ProcessDriver {
                val inner = KernelDrivers.DEFAULT.create(program)
                return object : ProcessDriver by inner {
                    override fun configure(ctx: ProcessContext, builder: WasmInstanceConfig.Builder) {
                        inner.configure(ctx, builder)
                        val index = builder.hostImports.indexOfFirst { it.module == P1.MODULE && it.name == "sched_yield" }
                        check(index >= 0) { "sched_yield がない" }
                        val original = builder.hostImports[index]
                        builder.hostImports[index] = WasmHostImport(
                            original.module,
                            original.name,
                            original.type,
                            WasmHostFunction { instance, args ->
                                // 元の関数（呼び元のインスタンスの照合を含む）を先に呼ぶ
                                val result = original.function.call(instance, args)
                                if (record.get() == null) {
                                    if (instantiate) ctx.instantiate(second.module) { }
                                    // 数え直しは同じプロセスのスレッドの待ち点でしか起きないので、ここで読んだ値はずれない
                                    val mm = m()
                                    val instances = mm.lock.withLockValue { mm.runtimes.getValue(ctx.pid).instances.size }
                                    record.set(Instantiated(h().scheduler.gcRecounts.get(), mm.gcRecountCount, instances))
                                }
                                result
                            },
                        )
                    }
                }
            }
        }

    /**
     * 入出力の待ち（poll_oneoff）で、1 回まわるごとに待ち点が 1 回ちょうど来る。20 回目の頭で（[instantiate] なら）2 つ目を作り、その後に 8 回まわる。
     * 1 回で約 65,600 バイトを数える。[check] には、作った直後の記録と、終わった後の状態を渡す
     */
    private fun runAfterInstantiating(instantiate: Boolean, check: (Instantiated, Harness, Machine) -> Unit) {
        assertTrue(second.module.isFuelMetered, "2 つ目のモジュールが燃料を計測しない")
        val record = AtomicReference<Instantiated>()
        val harness = AtomicReference<Harness>()
        val machine = AtomicReference<Machine>()
        run(
            command(keep = false, poll = true, instantiateAt = 20, count = 28),
            fuelPerTick = 500_000_000,
            drivers = instantiatingDrivers({ harness.get() }, { machine.get() }, record, instantiate),
            setup = { h, m ->
                harness.set(h)
                machine.set(m)
            },
        ) { h, m, pid ->
            assertEquals(ProcessState.EXITED, m.stateOf(pid))
            assertEquals(0, m.lock.withLockValue { m.kernel.processes[pid]?.exitCode })
            val at = checkNotNull(record.get()) { "記録を取っていない" }
            check(at, h, m)
        }
    }

    @Test
    fun `インスタンスが2つになった後は、待ち点で数え直さない`() = timeout(limit) {
        // 数え直さないので確保は積み上がるが、8 回（約 525 KB）なら RAM（2 MiB）に収まる
        runAfterInstantiating(instantiate = true) { at, h, m ->
            assertEquals(2, at.instances)
            // 陽性の対照: インスタンスが 1 つの間は数え直していた
            assertTrue(at.recounts > 0, "1 つの間に数え直していない")
            assertEquals(at.recounts, at.machineRecounts)
            // 2 つ目を作った後は、待ち点を 8 回通っても数え直さない
            assertEquals(at.recounts, h.scheduler.gcRecounts.get())
            assertEquals(at.machineRecounts, m.gcRecountCount)
            assertEquals(0L, h.scheduler.gcRecountFailures.get())
        }
    }

    @Test
    fun `対照 - 2つ目を作らなければ、同じ待ち点の8回で数え直す`() = timeout(limit) {
        // 上のテストの 8 回が「数え直す頃」になっていることの確かめ。同じ形で 2 つ目だけを作らないと、8 回の間に数え直す。
        // 数え直しのきっかけの閾値（GcAllocations.RECOUNT_MIN_BYTES など）が上がって 8 回では届かなくなったら、ここが落ちる
        // （上のテストが、インスタンスの数の条件を消しても通ったまま、検出力を失うのを防ぐ）
        runAfterInstantiating(instantiate = false) { at, h, m ->
            assertEquals(1, at.instances)
            assertTrue(h.scheduler.gcRecounts.get() > at.recounts, "後の 8 回で数え直していない（上のテストが何も確かめなくなる）")
            assertTrue(m.gcRecountCount > at.machineRecounts, "マシンの数え直しの回数が増えていない")
            assertEquals(0L, h.scheduler.gcRecountFailures.get())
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
