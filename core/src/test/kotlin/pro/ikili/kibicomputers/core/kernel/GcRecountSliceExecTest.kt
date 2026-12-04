package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.kernel.boot.BootVolume
import pro.ikili.kibicomputers.core.kernel.boot.BootVolumeOpener
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.process.ProcessDriver
import pro.ikili.kibicomputers.core.kernel.process.ProcessDriverFactory
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.kernel.wait.WaitKey
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.MachineIdIndex
import pro.ikili.kibicomputers.core.persist.MachineOwner
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.RestoreListener
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.RestoreRequest
import pro.ikili.kibicomputers.core.persist.RestoreSource
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.fuel.FuelCosts
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import java.nio.file.Path
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.assertTimeoutPreemptively as timeout

/**
 * `exec` の経路で、待ち点の GC の数え直しを区切って続ける（#1095。ADR 0048 の「追記（#1095）」）。区切りの手間はフック
 * （[KernelTestHooks.gcRecountSliceWork]）で小さくし、小さい数え直しも区切らせる。
 *
 * コマンドは、止まらない葉の関数で 4 KiB の i8 の配列（約 65.6 KB で数える）を作り、待ち点（`poll_oneoff` の 1 ms か、`fd_write`）に入るのを
 * [count] 回繰り返す。[keepFirst] 回目までの配列は鎖（グローバル）に残すので、数え直しは生きている量を辿る
 */
class GcRecountSliceExecTest {
    @TempDir
    lateinit var dir: Path

    private val limit = Duration.ofSeconds(120)

    /**
     * [io] が `false` なら待ち点の呼び出しをせず、待ち点は燃料切れの巻き戻しだけになる（呼び出しは通らない分岐に残し、`_start` を止まりうる関数にする。
     * 止まりうる関数がないと、燃料切れで巻き戻さずにスレッドを持って待つ）
     */
    private fun command(poll: Boolean, keepFirst: Int, count: Int = 120, io: Boolean = true): ByteArray = WitTool.wat(
        """
        (module
          (type %b (array (mut i8)))
          (type %c (struct (field anyref) (field anyref)))
          (import "wasi_snapshot_preview1" "fd_write" (func %fd_write (param i32 i32 i32 i32) (result i32)))
          (import "wasi_snapshot_preview1" "poll_oneoff" (func %poll_oneoff (param i32 i32 i32 i32) (result i32)))
          (import "wasi_snapshot_preview1" "proc_exit" (func %exit (param i32)))
          (memory (export "memory") 1)
          ${if (keepFirst > 0) "(global %keep (mut anyref) (ref.null any))" else ""}
          (func %make (param %i i32) (result i32)
            (local %a (ref null %b))
            (local.set %a (array.new_default %b (i32.const 4096)))
            ${if (keepFirst > 0) "(if (i32.lt_u (local.get %i) (i32.const $keepFirst)) (then (global.set %keep (struct.new %c (local.get %a) (global.get %keep)))))" else ""}
            (array.len (local.get %a)))
          (func (export "_start")
            (local %i i32)
            (i32.store (i32.const 0) (i32.const 16))
            (i32.store (i32.const 4) (i32.const 1))
            (i32.store8 (i32.const 16) (i32.const 46))
            (i32.store (i32.const 64) (i32.const 1))
            (i64.store (i32.const 72) (i64.const 1000000))
            (loop %l
              (drop (call %make (local.get %i)))
              ${if (!io) "(if (i32.eq (local.get %i) (i32.const -1)) (then (drop (call %poll_oneoff (i32.const 48) (i32.const 256) (i32.const 1) (i32.const 512)))))" else if (poll) "(drop (call %poll_oneoff (i32.const 48) (i32.const 256) (i32.const 1) (i32.const 512)))" else "(drop (call %fd_write (i32.const 1) (i32.const 0) (i32.const 1) (i32.const 8)))"}
              (local.set %i (i32.add (local.get %i) (i32.const 1)))
              (br_if %l (i32.lt_u (local.get %i) (i32.const $count))))
            (call %exit (i32.const 0))))
        """.trimIndent().replace('%', '$'),
    )

    /** WASM を動かし始めた（`resume`）ときに、数え直しを区切っている途中なら [violations] を数えるドライバー */
    private fun watchingDrivers(walking: AtomicBoolean, violations: AtomicInteger): ProcessDriverFactory =
        object : ProcessDriverFactory {
            override val waitImports: Set<String> get() = KernelDrivers.DEFAULT.waitImports

            override fun create(program: Program): ProcessDriver {
                val inner = KernelDrivers.DEFAULT.create(program)
                return object : ProcessDriver by inner {
                    override fun resume(ctx: ProcessContext, ready: List<WaitKey>): StepResult {
                        if (walking.get()) violations.incrementAndGet()
                        return inner.resume(ctx, ready)
                    }
                }
            }
        }

    private fun write(m: Machine, bytes: ByteArray) {
        val f = m.vfs.open(VfsPath.parse("/cmd"), OpenOptions(read = true, write = true, create = true, truncate = true))
        m.vfs.write(f, bytes, 0, bytes.size)
    }

    private class Run(val h: Harness, val m: Machine, val pid: Int)

    /** [command] を動かし始める（[setup] は exec の前にフックを付ける） */
    private fun start(
        h: Harness,
        command: ByteArray,
        fuelPerTick: Long,
        drivers: ProcessDriverFactory = KernelDrivers.DEFAULT,
        fs: TestMemoryFileSystem = TestMemoryFileSystem(),
        fuelSlice: Long? = null,
        setup: (Harness, Machine) -> Unit = { _, _ -> },
    ): Run {
        val m = h.machine(fuelPerTick = fuelPerTick, memoryBytes = 2L shl 20, fuelSlice = fuelSlice)
        setup(h, m)
        m.vfs.mount(VfsPath.ROOT, fs, readOnly = false, source = "disk:root")
        write(m, command)
        val pid = m.exec("/cmd", drivers, SpawnOptions())
        assertEquals(ProcessKind.WAIT_POINT, m.lock.withLockValue { m.kernel.processes[pid]!!.kind })
        return Run(h, m, pid)
    }

    private fun runToEnd(r: Run) {
        eventually(60_000, "終わらない") {
            r.h.scheduler.tick()
            r.m.stateOf(r.pid).isTerminal
        }
    }

    /** 数え直しの数え口（区切らないときと比べる） */
    private class Counts(val recounts: Long, val work: Long, val released: Long)

    private fun counts(h: Harness) = Counts(h.scheduler.gcRecounts.get(), h.scheduler.gcRecountWork.get(), h.scheduler.gcRecountReleased.get())

    /** 区切って最後まで動いたことと、燃料・ヒープの数えが合うことを確かめる */
    private fun assertSlicedRun(r: Run) {
        val s = r.h.scheduler
        assertEquals(ProcessState.EXITED, r.m.stateOf(r.pid))
        assertEquals(0, r.m.lock.withLockValue { r.m.kernel.processes[r.pid]?.exitCode })
        assertTrue(s.gcRecounts.get() > 0, "数え直していない")
        assertTrue(s.gcRecountParks.get() > 0, "区切っていない")
        assertTrue(s.gcRecountSlices.get() > s.gcRecounts.get() * 2, "区切り ${s.gcRecountSlices.get()}、数え直し ${s.gcRecounts.get()}")
        assertEquals(0L, s.gcRecountFailures.get())
        // 区切っても、燃料の合計は辿った手間 × GC_RECOUNT_WORK のまま
        assertEquals(s.gcRecountWork.get() * FuelCosts.GC_RECOUNT_WORK, s.gcRecountFuel.get())
        assertTrue(s.fuelConsumed.get() >= s.gcRecountFuel.get(), "使った燃料 ${s.fuelConsumed.get()}、数え直しの燃料 ${s.gcRecountFuel.get()}")
        // 途中の状態はすべて捨てた（ヒープの数えが返っている）
        assertEquals(0, s.gcRecountHeap.walksNow)
        assertEquals(0L, s.gcRecountHeap.reservedNow)
        assertNull(r.m.lock.withLockValue { r.m.runtimes[r.pid]?.gcRecount })
        // 累計（約 7.9 MB）のうち、RAM（2 MiB）を超える分は返している
        assertTrue(s.gcRecountReleased.get() > (5L shl 20), "返した量 ${s.gcRecountReleased.get()}")
    }

    @Test
    fun `入出力の待ちで区切った数え直しは、WASMを動かさずに続け、終わってから待ちを登録して最後まで動く`() = timeout(limit) {
        val bytes = command(poll = true, keepFirst = 8)
        // 区切らない回（比べる元）
        val whole = Harness(execRuntime = EndiveRuntime()).use { h ->
            val r = start(h, bytes, fuelPerTick = 500_000_000)
            runToEnd(r)
            assertEquals(ProcessState.EXITED, r.m.stateOf(r.pid))
            assertEquals(0L, h.scheduler.gcRecountParks.get())
            counts(h)
        }
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val walking = AtomicBoolean()
            val violations = AtomicInteger()
            val r = start(h, bytes, fuelPerTick = 500_000_000, drivers = watchingDrivers(walking, violations)) { hh, _ ->
                hh.scheduler.hooks.gcRecountSliceWork = 4
                hh.scheduler.hooks.afterGcRecountSlice = { _, _, done -> walking.set(!done) }
            }
            runToEnd(r)
            assertSlicedRun(r)
            assertEquals(0, violations.get(), "区切りの間に WASM が動いた")
            // 待ち点は区切らないときと同じなので、数え直しの回数・手間・返した量も同じ
            val sliced = counts(h)
            assertEquals(whole.recounts, sliced.recounts)
            assertEquals(whole.work, sliced.work)
            assertEquals(whole.released, sliced.released)
        }
    }

    @Test
    fun `燃料切れの巻き戻しで区切った数え直しも、続きを辿ってから巻き直して最後まで動く`() = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val walking = AtomicBoolean()
            val violations = AtomicInteger()
            val r = start(h, command(poll = false, keepFirst = 8), fuelPerTick = 50_000, drivers = watchingDrivers(walking, violations)) { hh, _ ->
                hh.scheduler.hooks.gcRecountSliceWork = 4
                hh.scheduler.hooks.afterGcRecountSlice = { _, _, done -> walking.set(!done) }
            }
            runToEnd(r)
            assertSlicedRun(r)
            assertEquals(0, violations.get(), "区切りの間に WASM が動いた")
            assertTrue(h.scheduler.fuelUnwinds.get() + h.scheduler.fuelYields.get() > 0, "巻き戻していない")
        }
    }

    @Test
    fun `区切りの手間を決めないとき、1つの区切りはスライスの燃料で辿れる分までで、小さい数え直しは区切らない`() = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val r = start(h, command(poll = true, keepFirst = 8), fuelPerTick = 500_000_000)
            runToEnd(r)
            assertEquals(ProcessState.EXITED, r.m.stateOf(r.pid))
            assertTrue(h.scheduler.gcRecounts.get() > 0, "数え直していない")
            assertEquals(h.scheduler.gcRecounts.get(), h.scheduler.gcRecountSlices.get())
            assertEquals(0L, h.scheduler.gcRecountParks.get())
        }
    }

    /** 区切りの燃料を大きくして（マシンの燃料を借りにして）、区切りの途中で、スレッドを持たずに燃料を待つところに止める */
    private fun parkedHarnessSetup(sliceWork: Long): (Harness, Machine) -> Unit = { h, _ ->
        h.scheduler.hooks.gcRecountSliceWork = sliceWork
        h.scheduler.hooks.gcRecountFuel = { 20_000_000L }
    }

    /** 数え直しを区切って、スレッドを持たずに燃料を待っている */
    private fun parked(r: Run): Boolean = r.m.lock.withLockValue {
        val rt = r.m.runtimes[r.pid] ?: return@withLockValue false
        rt.gcRecount != null && rt.thread == null && r.m.kernel.processes[r.pid]!!.state == ProcessState.RUNNABLE && r.m.isAtWaitPoint
    }

    private fun tickUntilParked(r: Run) {
        eventually(60_000, "区切りの途中で止まらない") {
            if (parked(r)) return@eventually true
            r.h.scheduler.tick()
            Thread.sleep(1)
            false
        }
    }

    @Test
    fun `区切りの途中でスレッドを持たずに待つプロセスをkillすると、途中の状態を捨ててRAMを全段に返す`() = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val r = start(h, command(poll = true, keepFirst = 8), fuelPerTick = 1_000_000, setup = parkedHarnessSetup(4))
            tickUntilParked(r)
            assertEquals(1, h.scheduler.gcRecountHeap.walksNow)
            r.m.lock.withLockValue { r.m.killRuntimeLocked(r.m.runtimes.getValue(r.pid), KillSignal.KILL) }
            assertEquals(ProcessState.KILLED, r.m.stateOf(r.pid))
            assertEquals(0, h.scheduler.gcRecountHeap.walksNow)
            assertEquals(0L, h.scheduler.gcRecountHeap.reservedNow)
            assertNull(r.m.lock.withLockValue { r.m.runtimes[r.pid]?.gcRecount })
            // インスタンスを閉じ、GC のオブジェクトの勘定もマシン・サーバーの段から返した
            assertEquals(0L, r.m.memoryAccount.usedBytes)
        }
    }

    @Test
    fun `区切りの途中でも、マシンは待機点として保存でき、戻したプロセスは0から数え直して最後まで動く`() = timeout(limit) {
        // 根に参照のないプログラム（参照型の可変のグローバルも、待ち点のローカルの参照もない）は保存できる
        val fs = TestMemoryFileSystem()
        Harness(execRuntime = EndiveRuntime(), moduleStore = MemoryModuleStore()).use { h ->
            h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "root") BootVolume(fs, readOnly = false) else null }
            val r = start(h, command(poll = true, keepFirst = 0), fuelPerTick = 1_000_000, fs = fs, setup = parkedHarnessSetup(1))
            // 戻すには init が生きている必要がある
            r.m.lock.withLockValue { r.m.kernel.initPid = r.pid }
            tickUntilParked(r)
            val before = r.m.lock.withLockValue { r.m.kernel.processes[r.pid]!!.wait }
            assertNotNull(before, "入出力の待ちの key を写しのために置いていない")
            val snapshot = r.m.captureSnapshot(CapturePolicy.SKIP_IF_TRANSIENT)
            assertNotNull(snapshot, "区切りの途中で保存できない")
            // 写しの中で殺していない（保存できるプロセス）
            assertEquals(ProcessState.RUNNABLE, r.m.stateOf(r.pid))
            val store = MachineSaveStore(dir.resolve("machines"), MachineIdIndex(), "test")
            val owner = MachineOwner("minecraft:overworld", 0, 64, 0)
            val written = store.write(store.assignNewId(owner)!!, owner, snapshot!!)
            r.m.close()
            assertEquals(0, h.scheduler.gcRecountHeap.walksNow, "閉じたマシンの途中の状態が残っている")
            // 区切りの手間・燃料を戻して、ふつうに動かす
            h.scheduler.hooks.gcRecountSliceWork = null
            h.scheduler.hooks.gcRecountFuel = null
            val restored = h.machine(fuelPerTick = 1_000_000, memoryBytes = 2L shl 20)
            // 戻したマシンで辿った区切りが、どれも戻したマシンで始めた数え直しのものかを記録する。duringGcRecount は数え直し 1 回の最初の区切りの
            // 辿る直前にだけ呼ぶ（そのとき gcRecount はもう置いてある）ので、始めた数え直しを同一性で覚える。afterGcRecountSlice（区切りを辿った後・
            // gcRecount を外す前。同じプロセスのスレッド）では、辿った区切りの数え直しが覚えたものかを見る。途中の状態を戻して続けると、
            // その続きの区切りは戻したマシンで始めていない数え直しのものになる（タイミングによらず、辿った区切りごとに確かめる）
            val begun = Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<Any, Boolean>()))
            val slices = AtomicInteger()
            val foreignSlices = AtomicInteger()
            h.scheduler.hooks.duringGcRecount = { m, pid ->
                if (m === restored) m.lock.withLockValue { m.runtimes[pid]?.gcRecount?.run }?.let { begun += it }
            }
            h.scheduler.hooks.afterGcRecountSlice = { m, pid, _ ->
                if (m === restored) {
                    slices.incrementAndGet()
                    val run = m.lock.withLockValue { m.runtimes[pid]?.gcRecount?.run }
                    if (run == null || run !in begun) foreignSlices.incrementAndGet()
                }
            }
            val outcomes = Collections.synchronizedList(ArrayList<RestoreOutcome>())
            val listener = RestoreListener { _, outcome, _ -> outcomes += outcome }
            val boot = BootConfig.builder().addBootDisk("none").build()
            assertTrue(restored.restore(RestoreRequest(RestoreSource(store, written.identity.id, written.identity.generation), boot, listener)))
            eventually(60_000, "復元が終わらない") {
                h.scheduler.tick()
                Thread.sleep(1)
                outcomes.isNotEmpty()
            }
            assertEquals(listOf(RestoreOutcome.RESTORED), outcomes.toList())
            runToEnd(Run(h, restored, r.pid))
            assertEquals(ProcessState.EXITED, restored.stateOf(r.pid))
            assertEquals(0, restored.lock.withLockValue { restored.kernel.processes[r.pid]?.exitCode })
            // 戻した後に数え直していて、辿った区切りはどれも戻したマシンで 0 から始めた数え直しのもの（途中の状態を戻して続けたのではない）
            assertTrue(slices.get() > 0, "戻した後に数え直していない")
            assertEquals(0, foreignSlices.get(), "戻した後に、始めていない（戻した途中の状態の）数え直しの区切りを辿った")
        }
    }

    @Test
    fun `途中の状態のヒープの上限に当たったら、辿らずに待ち点で待ち、空いてから数え直して最後まで動く`() = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            // 1 台目を区切りの途中で止めておき、上限（1 バイト）に当てる
            val first = start(h, command(poll = true, keepFirst = 8), fuelPerTick = 1_000_000, setup = parkedHarnessSetup(4))
            tickUntilParked(first)
            assertEquals(1, h.scheduler.gcRecountHeap.walksNow)
            h.scheduler.hooks.gcRecountHeapLimit = 1
            // 2 台目は区切らない（ふつうの手間）。1 台目の続きは借り（1 区切り 2,000 万）を返すまで止まったまま
            h.scheduler.hooks.gcRecountSliceWork = null
            val second = start(h, command(poll = true, keepFirst = 8), fuelPerTick = 500_000_000)
            eventually(60_000, "2 台目が上限で待たない") {
                second.h.scheduler.tick()
                Thread.sleep(1)
                // gcRecount を置いた後、step のスレッドが外れる（rt.thread = null）までは待ち点でないので、外れるのも待つ
                second.m.lock.withLockValue { second.m.runtimes[second.pid]?.let { it.gcRecount?.reserved == false && it.thread == null } == true }
            }
            assertTrue(h.scheduler.gcRecountDeferrals.get() > 0)
            assertEquals(1, h.scheduler.gcRecountHeap.waitingNow)
            second.m.lock.withLockValue {
                // 当たった 2 台目は、辿らずに待ち点で待っている（数え直しを飛ばして作り続けない）
                assertEquals(ProcessState.RUNNABLE, second.m.kernel.processes[second.pid]!!.state)
                assertTrue(second.m.isAtWaitPoint)
            }
            val secondRecounts = second.m.gcRecountCount
            // 何 tick か回しても、1 台目が持っている間は 2 台目は進まない
            repeat(5) {
                h.scheduler.tick()
                Thread.sleep(2)
            }
            if (first.m.lock.withLockValue { first.m.runtimes[first.pid]?.gcRecount?.reserved == true }) {
                assertEquals(secondRecounts, second.m.gcRecountCount)
                assertEquals(false, second.m.lock.withLockValue { second.m.runtimes[second.pid]?.gcRecount?.reserved })
            }
            // 上限は 1 バイトのまま。1 台目が終われば（持っているものがなくなれば）、2 台目も数え直して最後まで動く
            h.scheduler.hooks.gcRecountFuel = null
            runToEnd(first)
            runToEnd(second)
            assertEquals(ProcessState.EXITED, first.m.stateOf(first.pid))
            assertEquals(ProcessState.EXITED, second.m.stateOf(second.pid))
            assertEquals(0, second.m.lock.withLockValue { second.m.kernel.processes[second.pid]?.exitCode })
            assertTrue(second.m.gcRecountCount > secondRecounts, "2 台目が数え直していない")
            assertEquals(0, h.scheduler.gcRecountHeap.walksNow)
            assertEquals(0L, h.scheduler.gcRecountHeap.reservedNow)
            assertEquals(0, h.scheduler.gcRecountHeap.waitingNow)
            assertEquals(0L, h.scheduler.gcRecountFailures.get())
        }
    }

    @Test
    fun `上限に当たって待っているプロセスをkillしても、数えていないヒープは返さない`() = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val first = start(h, command(poll = true, keepFirst = 8), fuelPerTick = 1_000_000, setup = parkedHarnessSetup(4))
            tickUntilParked(first)
            h.scheduler.hooks.gcRecountHeapLimit = 1
            h.scheduler.hooks.gcRecountSliceWork = null
            val second = start(h, command(poll = true, keepFirst = 8), fuelPerTick = 500_000_000)
            eventually(60_000, "2 台目が上限で待たない") {
                second.h.scheduler.tick()
                Thread.sleep(1)
                second.m.lock.withLockValue { second.m.runtimes[second.pid]?.gcRecount?.reserved == false }
            }
            val walks = h.scheduler.gcRecountHeap.walksNow
            val reserved = h.scheduler.gcRecountHeap.reservedNow
            second.m.lock.withLockValue { second.m.killRuntimeLocked(second.m.runtimes.getValue(second.pid), KillSignal.KILL) }
            assertEquals(ProcessState.KILLED, second.m.stateOf(second.pid))
            // 1 台目の数えはそのまま（2 台目は数えていなかったので、返して減らさない）。並んでいた列からは外す
            assertEquals(walks, h.scheduler.gcRecountHeap.walksNow)
            assertEquals(0, h.scheduler.gcRecountHeap.waitingNow)
            assertEquals(reserved, h.scheduler.gcRecountHeap.reservedNow)
            h.scheduler.hooks.gcRecountFuel = null
            runToEnd(first)
            assertEquals(ProcessState.EXITED, first.m.stateOf(first.pid))
            assertEquals(0, h.scheduler.gcRecountHeap.walksNow)
            assertEquals(0L, h.scheduler.gcRecountHeap.reservedNow)
        }
    }

    @Test
    fun `燃料切れの巻き戻しから来た数え直しも、上限に当たったら辿らずに待ち、空いてから数えて巻き直し、最後まで動く`() = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val first = start(h, command(poll = true, keepFirst = 8), fuelPerTick = 1_000_000, setup = parkedHarnessSetup(4))
            tickUntilParked(first)
            h.scheduler.hooks.gcRecountHeapLimit = 1
            h.scheduler.hooks.gcRecountSliceWork = null
            // 2 台目は待ち点の呼び出しをしない（数え直すのは燃料切れの巻き戻しだけ）
            val second = start(h, command(poll = false, keepFirst = 8, io = false), fuelPerTick = 50_000)
            eventually(60_000, "2 台目が上限で待たない") {
                second.h.scheduler.tick()
                Thread.sleep(1)
                // gcRecount を置いた後、step のスレッドが外れる（rt.thread = null）までは待ち点でないので、外れるのも待つ
                second.m.stateOf(second.pid).isTerminal ||
                    second.m.lock.withLockValue { second.m.runtimes[second.pid]?.let { it.gcRecount?.reserved == false && it.thread == null } == true }
            }
            assertTrue(!second.m.stateOf(second.pid).isTerminal, "2 台目が上限で待たずに終わった")
            second.m.lock.withLockValue {
                val rt = second.m.runtimes.getValue(second.pid)
                // 燃料切れの巻き戻しから来た（key がない）。辿らずに、退避した値を持ったまま待ち点で待つ
                assertNull(rt.gcRecount!!.keys)
                assertEquals(ProcessState.RUNNABLE, second.m.kernel.processes[second.pid]!!.state)
                assertTrue(second.m.isAtWaitPoint)
                assertTrue(rt.process.asyncStack?.isEmpty == false, "退避した値がない")
            }
            val secondRecounts = second.m.gcRecountCount
            h.scheduler.hooks.gcRecountFuel = null
            runToEnd(first)
            // 空いたら、続きの step が数えて辿り、止まった燃料切れの呼び出しまで巻き直して最後まで動く
            runToEnd(second)
            assertEquals(ProcessState.EXITED, second.m.stateOf(second.pid))
            assertEquals(0, second.m.lock.withLockValue { second.m.kernel.processes[second.pid]?.exitCode })
            assertTrue(second.m.gcRecountCount > secondRecounts, "2 台目が数え直していない")
            assertEquals(0, h.scheduler.gcRecountHeap.walksNow)
            assertEquals(0L, h.scheduler.gcRecountHeap.reservedNow)
            assertEquals(0, h.scheduler.gcRecountHeap.waitingNow)
            assertEquals(0L, h.scheduler.gcRecountFailures.get())
        }
    }

    @Test
    fun `燃料切れの巻き戻しから来た続きが辿り終えて手持ちが残らなければ、続きを外して燃料待ちに並び、次のstepが巻き直す`() = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val walking = AtomicBoolean()
            val violations = AtomicInteger()
            val finished = AtomicInteger()
            // 最初の区切りは 1 だけ辿って止め、続きの step の区切りで辿り終える。区切りの燃料は大きくし、辿り終えた時点で手持ちが残らないようにする
            val r = start(h, command(poll = false, keepFirst = 8, io = false), fuelPerTick = 50_000, drivers = watchingDrivers(walking, violations)) { hh, _ ->
                hh.scheduler.hooks.gcRecountSliceWork = 1
                hh.scheduler.hooks.gcRecountFuel = { 20_000_000L }
                hh.scheduler.hooks.afterGcRecountSlice = { _, _, done ->
                    // 前の区切りで終わっていなかった（walking）なら、続きの step の区切りで辿り終えた
                    if (done && walking.get()) finished.incrementAndGet()
                    walking.set(!done)
                    hh.scheduler.hooks.gcRecountSliceWork = if (done) 1 else 1L shl 30
                }
            }
            eventually(60_000, "続きの step で辿り終えない") {
                if (finished.get() > 0 || r.m.stateOf(r.pid).isTerminal) return@eventually true
                r.h.scheduler.tick()
                Thread.sleep(1)
                false
            }
            assertTrue(finished.get() > 0) {
                "続きの step で辿り終えずに終わった: ${r.m.stateOf(r.pid)}、終了コード ${r.m.lock.withLockValue { r.m.kernel.processes[r.pid]?.exitCode }}、" +
                    "数え直し ${h.scheduler.gcRecounts.get()}、区切り ${h.scheduler.gcRecountSlices.get()}、区切りの止まり ${h.scheduler.gcRecountParks.get()}、" +
                    "巻き戻し ${h.scheduler.fuelUnwinds.get() + h.scheduler.fuelYields.get()}"
            }
            // 辿り終えた続きの step は、手持ちが残っていないので巻き直さず、続きを外して（gcRecount なし）燃料待ちに並ぶ。
            // 借りを返すまで（区切り 1 つ 2,000 万）次の step は来ない
            eventually(60_000, "続きの step が燃料待ちに並ばない") {
                r.m.lock.withLockValue {
                    val rt = r.m.runtimes.getValue(r.pid)
                    rt.thread == null && r.m.kernel.processes[r.pid]!!.state == ProcessState.RUNNABLE
                }
            }
            r.m.lock.withLockValue {
                val rt = r.m.runtimes.getValue(r.pid)
                assertNull(rt.gcRecount, "辿り終えた続きが残っている")
                assertNull(rt.waitSet)
                assertTrue(rt.process.asyncStack?.isEmpty == false, "退避した値がない（巻き直すものがない）")
                assertTrue(r.m.isAtWaitPoint)
            }
            assertEquals(0, h.scheduler.gcRecountHeap.walksNow)
            // 次の step は、ふつうの燃料待ちからの巻き直し（fuelResume）で最後まで動く
            h.scheduler.hooks.gcRecountFuel = null
            h.scheduler.hooks.afterGcRecountSlice = { _, _, done -> walking.set(!done) }
            runToEnd(r)
            assertEquals(ProcessState.EXITED, r.m.stateOf(r.pid))
            assertEquals(0, r.m.lock.withLockValue { r.m.kernel.processes[r.pid]?.exitCode })
            assertEquals(0, violations.get(), "区切りの間に WASM が動いた")
            assertEquals(0, h.scheduler.gcRecountHeap.walksNow)
            assertEquals(0L, h.scheduler.gcRecountFailures.get())
        }
    }

    @Test
    fun `上限に当たって待つプロセスは、同じ台のほかのプロセスが燃料を返しても、tickに1回しか試し直さず、ほかのプロセスを譲らせない`() = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val first = start(h, command(poll = true, keepFirst = 8), fuelPerTick = 1_000_000, setup = parkedHarnessSetup(4))
            tickUntilParked(first)
            h.scheduler.hooks.gcRecountHeapLimit = 1
            h.scheduler.hooks.gcRecountSliceWork = null
            // 2 台目は、数え直すプロセスと、燃料を使い続ける（スライスを使い切っては足す）プロセスを持つ
            val second = start(h, command(poll = true, keepFirst = 8), fuelPerTick = 5_000_000, fuelSlice = 50_000)
            eventually(60_000, "2 台目が上限で待たない") {
                second.h.scheduler.tick()
                Thread.sleep(1)
                second.m.lock.withLockValue { second.m.runtimes[second.pid]?.gcRecount?.reserved == false }
            }
            val spin = WitTool.wat(
                """
                (module
                  (import "wasi_snapshot_preview1" "proc_exit" (func %exit (param i32)))
                  (memory (export "memory") 1)
                  (func (export "_start") (loop %l (br %l))))
                """.trimIndent().replace('%', '$'),
            )
            val f = second.m.vfs.open(VfsPath.parse("/spin"), OpenOptions(read = true, write = true, create = true, truncate = true))
            second.m.vfs.write(f, spin, 0, spin.size)
            val spinner = second.m.exec("/spin", KernelDrivers.DEFAULT, SpawnOptions())
            val steps = AtomicInteger()
            h.scheduler.hooks.beforeStepStart = { m, pid -> if (m === second.m && pid == second.pid) steps.incrementAndGet() }
            // 回り始めるまで待つ
            eventually(60_000, "回るプロセスが燃料を使わない") {
                second.h.scheduler.tick()
                Thread.sleep(2)
                second.m.lock.withLockValue { second.m.runtimes[spinner]?.fuelGrants ?: 0 } > 0
            }
            steps.set(0)
            val renewals = h.scheduler.fuelSliceRenewals.get()
            val ticks = 20
            repeat(ticks) {
                h.scheduler.tick()
                Thread.sleep(5)
            }
            // 1 台目が持っている間は、2 台目の数え直しは待ったまま
            if (first.m.lock.withLockValue { first.m.runtimes[first.pid]?.gcRecount?.reserved == true }) {
                assertEquals(false, second.m.lock.withLockValue { second.m.runtimes[second.pid]?.gcRecount?.reserved })
            }
            // 試し直しは tick に 1 回まで（回るプロセスが燃料を返すたびに起こされて、空の step を繰り返さない）
            assertTrue(steps.get() <= ticks + 2, "試し直し ${steps.get()} 回、tick $ticks 回")
            // 回るプロセスは、待っているプロセスに譲らずに、同じ tick の中でスライスを足す
            assertTrue(h.scheduler.fuelSliceRenewals.get() > renewals, "スライスを足していない")
            second.m.lock.withLockValue { second.m.killRuntimeLocked(second.m.runtimes.getValue(spinner), KillSignal.KILL) }
            h.scheduler.hooks.beforeStepStart = null
            h.scheduler.hooks.gcRecountFuel = null
            runToEnd(first)
            runToEnd(second)
            assertEquals(0, second.m.lock.withLockValue { second.m.kernel.processes[second.pid]?.exitCode })
            assertEquals(0, h.scheduler.gcRecountHeap.walksNow)
            assertEquals(0, h.scheduler.gcRecountHeap.waitingNow)
        }
    }
}
