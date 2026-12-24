package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import pro.ikili.kibicomputers.api.device.Device
import pro.ikili.kibicomputers.api.device.DeviceMethods
import pro.ikili.kibicomputers.core.kernel.fd.StdioSource
import pro.ikili.kibicomputers.core.kernel.fd.StdioSpec
import pro.ikili.kibicomputers.core.kernel.io.ByteStream
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessRuntime
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.sched.ThreadHoldQuota.Stage
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.kernel.wait.WaitCondition
import pro.ikili.kibicomputers.core.kernel.wait.WaitKey
import pro.ikili.kibicomputers.core.runtime.FakeContext
import pro.ikili.kibicomputers.core.runtime.FakeModule
import pro.ikili.kibicomputers.core.runtime.WasmTrapKind
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * スレッドを持つ待ちの枠（#1266、ADR 1182 の追記）。前半は設計レビューの G007 の再現（実際の Endive。`fuel-spin-wasi.wasm` の `leaf` は
 * 葉の関数で計算を続けてスレッドを持って待ち、`main` は巻き戻して待つ）、後半は取る所・返す所をダミーのランタイムで見る
 */
@Timeout(10, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
class ThreadHoldLimitTest {
    private val endless = "4000000000"
    private val closed = StdioSpec(StdioSource.Closed, StdioSource.Closed, StdioSource.Closed)

    private fun owner(n: Long) = MachineEnvironment.builder().fairnessKey(UUID(0, n)).build()

    private fun config(owner: Int = 64, total: Int = 256, guarantee: Int = 16, permits: Int = 4): SchedulerConfig =
        SchedulerConfig.builder().maxConcurrentMachines(permits).maxBlockingProcesses(total).maxBlockingProcessesPerGroup(owner)
            .guaranteedBlockingProcessesPerGroup(guarantee).build()

    // ---- 実際の Endive ----

    /** 製品の既定の枠（1 台 8）のマシン。`/bin/spin` を入れておく */
    private fun Harness.spinMachine(owner: Long, limit: Int = 8): Machine {
        val m = machine(fuelPerTick = 1_000_000, environment = owner(owner), maxBlockingProcesses = limit)
        m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
        val bytes = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/fuel-spin-wasi.wasm")).use { it.readBytes() }
        val f = m.vfs.open(VfsPath.parse("/spin"), OpenOptions(read = true, write = true, create = true, truncate = true))
        m.vfs.write(f, bytes, 0, bytes.size)
        return m
    }

    private fun Machine.spin(mode: String): ProcessRuntime =
        rt(exec("/spin", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("spin", mode, "1", endless), stdio = closed)))

    private fun Harness.step() {
        scheduler.tick()
        Thread.sleep(2)
    }

    private fun ProcessRuntime.holds(): Boolean = machine.lock.withLockValue { threadHoldGroup != null }

    /** [all] のうち [survivors] 本だけが残るまで進める。先に枠を取ったプロセスが終わらされず、断られた理由が [reason] であることを見る */
    private fun Harness.awaitSurvivors(all: List<ProcessRuntime>, survivors: Int, reason: String) {
        val held = HashSet<ProcessRuntime>()
        fun live() = all.filter { !it.process.state.isTerminal }
        eventuallyDescribe(120_000, { "残りが ${live().size}、枠が ${scheduler.blockingProcesses}" }) {
            step()
            all.filterTo(held) { it.holds() }
            live().size == survivors && live().all { it.holds() }
        }
        repeat(20) { step() }
        assertEquals(held, live().toSet(), "先に枠を取ったプロセスが終わらされた")
        assertEquals(survivors, live().size)
        assertEquals(survivors, scheduler.blockingProcesses)
        for (rt in all - held) {
            assertEquals(ProcessState.CRASHED, rt.process.state, "${rt.lastError}")
            assertEquals(reason, rt.crashReason)
        }
    }

    @Test
    fun `1台で葉のループを64本動かしても、スレッドを持つのは8本まで`() {
        Harness(config(), execRuntime = EndiveRuntime()).use { h ->
            val m = h.spinMachine(1)
            h.awaitSurvivors(List(64) { m.spin("leaf") }, 8, "too many busy threads (machine limit 8)")
            assertEquals(8, h.scheduler.takeThreadHoldMax())
            assertEquals(56L, h.scheduler.threadHoldRefusalCount)
            m.stop()
            m.awaitTerminationOrFail()
            assertEquals(0, h.scheduler.blockingProcesses, "停止の後に枠が残った")
        }
    }

    @Test
    fun `4台で32本ずつ動かしても、スレッドを持つのは32本まで`() {
        Harness(config(), execRuntime = EndiveRuntime()).use { h ->
            val ms = List(4) { h.spinMachine(1) }
            h.awaitSurvivors(ms.flatMap { m -> List(32) { m.spin("leaf") } }, 32, "too many busy threads (machine limit 8)")
            assertEquals(List(4) { 8 }, ms.map { it.threadHolds })
        }
    }

    @Test
    fun `止まりうる関数の中の計算は、64本動かしても枠を使わない`() {
        Harness(config(), execRuntime = EndiveRuntime()).use { h ->
            val m = h.spinMachine(1)
            val all = List(64) { m.spin("main") }
            eventually(120_000, "全部が動かない") {
                h.step()
                m.fuelGrantsByProcess().let { g -> all.all { (g[it.pid] ?: 0L) >= 2 } }
            }
            assertTrue(all.none { it.process.state.isTerminal }, "${all.firstNotNullOfOrNull { it.lastError }}")
            assertEquals(0L, h.scheduler.threadHoldRefusalCount)
            assertEquals(0, h.scheduler.takeThreadHoldMax())
        }
    }

    @Test
    fun `ワーカーを作れる数が枠と許可の分しかなくても、無関係の台は動き続ける`() {
        // 直す前は、1 台の 32 本がスレッドを使い切り、無関係の台のスライスが 0 になった（G007）
        Harness(config(), execRuntime = EndiveRuntime(), workerIdleMillis = 300).use { h ->
            h.limitWorkers(8 + 4 + 4)
            val victims = List(3) { i -> h.spinMachine(100L + i).also { it.spin("main") } }
            val attacker = h.spinMachine(1)
            val attackers = List(64) { attacker.spin("leaf") }
            eventually(120_000, "攻撃側が枠を埋めない") {
                h.step()
                attacker.threadHolds == 8 && attackers.count { !it.process.state.isTerminal } == 8
            }
            fun grants() = victims.map { it.fuelGrantsByProcess().values.sum() }
            val before = grants()
            eventually(120_000, "無関係の台のスライスが進まない: $before → ${grants()}") {
                h.step()
                grants().zip(before).all { (now, then) -> now >= then + 50 }
            }
        }
    }

    /** ワーカーのスレッドを [limit] 本までしか作れない環境のまね（超えたら本物と同じ OutOfMemoryError） */
    private fun Harness.limitWorkers(limit: Int) {
        val pool = scheduler.workers.javaClass.getDeclaredField("pool").apply { isAccessible = true }.get(scheduler.workers) as ThreadPoolExecutor
        val inner = pool.threadFactory
        val made = CopyOnWriteArrayList<Thread>()
        pool.threadFactory = ThreadFactory { r ->
            if (made.count { it.isAlive } >= limit) throw OutOfMemoryError("unable to create native thread (test)")
            inner.newThread(r).also { made += it }
        }
    }

    // ---- ダミーのランタイム ----

    /** 待機点型で、[body] を呼ぶプロセス（ダミーのモジュールは巻き戻せないので、燃料が切れるとスレッドを持って待つ） */
    private fun Harness.spawnHolder(m: Machine, body: (FakeContext) -> Unit): ProcessRuntime {
        val module = FakeModule.builder().fuelMetered().export("run", VOID) { ctx, _ -> body(ctx); LongArray(0) }.build()
        return m.spawnRt(program(module), runDriver(ProcessKind.WAIT_POINT))
    }

    private val spin: (FakeContext) -> Unit = { ctx -> while (true) ctx.step(10) }

    /** start 関数の中（作っている途中）で [wait] を呼ぶ待機点型のプロセス */
    private fun Harness.spawnLoading(m: Machine, wait: (ProcessContext) -> Unit): ProcessRuntime {
        val module = FakeModule.builder().fuelMetered().import("env", "h", VOID).start { ctx, _ -> ctx.callImport("env", "h") }.build()
        val driver = TestDriver(ProcessKind.WAIT_POINT, onConfigure = { ctx, b -> b.host(ctx) { c, _, _ -> wait(c); LongArray(0) } }) { StepResult.Exit(0) }
        return m.spawnRt(program(module), driver)
    }

    private fun Harness.tickUntil(message: String, condition: () -> Boolean) = eventually(30_000, message) {
        step()
        condition()
    }

    private fun assertRefused(rt: ProcessRuntime, reason: String) {
        assertEquals(ProcessState.CRASHED, rt.process.state)
        assertEquals("too many busy threads ($reason)", rt.crashReason)
    }

    @Test
    fun `持ち主の枠に当たったら、その段を理由にする`() {
        Harness(config(owner = 3, total = 64)).use { h ->
            val m1 = h.machine(environment = owner(1))
            val m2 = h.machine(environment = owner(1))
            val first = List(3) { h.spawnHolder(m1, spin) }
            h.tickUntil("枠を取らない") { first.all { it.holds() } }
            val late = h.spawnHolder(m2, spin)
            h.tickUntil("断られない") { late.process.state.isTerminal }
            assertRefused(late, "owner limit 3")
            assertEquals(1L, h.scheduler.threadHolds.refusals(Stage.OWNER))
            // 別の持ち主は動く
            val other = h.machine(environment = owner(2))
            val rt = h.spawnHolder(other, spin)
            h.tickUntil("別の持ち主が枠を取れない") { rt.holds() }
        }
    }

    @Test
    fun `全体の枠を1人が埋めても、次の持ち主の計算は保証分まで動く`() {
        Harness(config(owner = 4, total = 4, guarantee = 2)).use { h ->
            val a = h.machine(environment = owner(1))
            val filling = List(4) { h.spawnHolder(a, spin) }
            h.tickUntil("枠が埋まらない") { filling.all { it.holds() } }
            for (n in 2L..4L) {
                val m = h.machine(environment = owner(n))
                val ok = List(2) { h.spawnHolder(m, spin) }
                h.tickUntil("持ち主 $n が保証分を取れない") { ok.all { it.holds() } }
                val over = h.spawnHolder(m, spin)
                h.tickUntil("保証分を超えても断られない") { over.process.state.isTerminal }
                assertRefused(over, "server limit 4")
                val before = m.fuelGrantsByProcess()
                h.tickUntil("持ち主 $n の計算が進まない") { ok.all { m.fuelGrantsByProcess().getValue(it.pid) > before.getValue(it.pid) } }
            }
            assertTrue(filling.none { it.process.state.isTerminal }, "先に枠を取ったプロセスが終わらされた")
        }
    }

    @Test
    fun `作っている途中のblockでも枠を取り、断ったら待ちの登録を残さない`() {
        Harness(config()).use { h ->
            val m = h.machine(maxBlockingProcesses = 1)
            val never = m.lock.withLockValue { m.kernel.objects.add(ByteStream(1)) }
            val block: (ProcessContext) -> Unit = { it.block(listOf(WaitKey(never, WaitCondition.READABLE))) }
            val first = h.spawnLoading(m, block)
            h.tickUntil("待たない") { first.process.state == ProcessState.WAITING_EVENT }
            assertTrue(first.holds())
            val registered = m.lock.withLockValue { m.registry.size }
            val second = h.spawnLoading(m, block)
            h.tickUntil("断られない") { second.process.state.isTerminal }
            assertRefused(second, "machine limit 1")
            assertEquals(registered, m.lock.withLockValue { m.registry.size }, "断った待ちの登録が残った")
            assertEquals(ProcessState.WAITING_EVENT, first.process.state)
        }
    }

    @Test
    fun `作っている途中のホスト呼び出しの待ちでも枠を取り、断ったら呼び出しを残さない`() {
        Harness(config()).use { h ->
            val m = h.machine(fuelPerTick = 100_000, maxBlockingProcesses = 1)
            val gate = CompletableFuture<Unit>()
            val first = h.spawnLoading(m) { it.awaitHost(gate) }
            h.tickUntil("待たない") { first.process.state == ProcessState.WAITING_HOST }
            assertTrue(first.holds())
            val address = "00000000-0000-4000-8000-000000001266"
            var ran = false
            m.devices.attach(address, object : Device {
                override val kind = "test:device"
                override val methods = DeviceMethods.builder().mainThread("w") { _, _ -> ran = true; emptyArray() }.build()
            })
            val waits = listOf<(ProcessContext) -> Unit>(
                { it.callOnMainThread { ran = true } },
                // invokeDevice は待ちの失敗を結果から読み直すが、枠の失敗はそのまま伝える
                { it.invokeDevice(address, "w", emptyList()) },
            )
            for (wait in waits) {
                val rt = h.spawnRefusedWithoutTick(m, wait)
                assertRefused(rt, "machine limit 1")
                assertEquals(0, m.pendingHostCalls, "断った呼び出しが残った")
            }
            h.step()
            assertFalse(ran, "断った呼び出しを実行した")
            gate.complete(Unit)
            h.tickUntil("続きから動かない") { first.process.state.isTerminal }
            assertEquals(ProcessState.EXITED, first.process.state, "${first.lastError}")
            eventually { m.lock.withLockValue { m.threadHolds } == 0 }
        }
    }

    /** ホスト呼び出しは tick で実行されるので、燃料を配った後は tick を進めずに、断られて終わるのを待つ */
    private fun Harness.spawnRefusedWithoutTick(m: Machine, wait: (ProcessContext) -> Unit): ProcessRuntime {
        scheduler.tick()
        val rt = spawnLoading(m, wait)
        eventually(30_000, "断られない: ${rt.process.state}") { rt.process.state.isTerminal }
        return rt
    }

    @Test
    fun `どの終わり方でも、枠は1台・持ち主・全体とも0に戻る`() {
        fun recurse(n: Int): Int = recurse(n + 1) + 1
        val endings = mapOf<String, Pair<ProcessState, (FakeContext) -> Unit>>(
            "正常終了" to (ProcessState.EXITED to { _ -> }),
            "トラップ" to (ProcessState.CRASHED to { it.trap(WasmTrapKind.UNREACHABLE) }),
            "スタック切れ" to (ProcessState.CRASHED to { recurse(0) }),
        )
        Harness(config()).use { h ->
            val m = h.machine(environment = owner(1))
            fun assertReturned(how: String) {
                eventually(30_000, "$how の後に枠が残った") { m.lock.withLockValue { m.threadHolds } == 0 }
                assertEquals(0, h.scheduler.blockingProcesses, how)
                assertEquals(0, h.scheduler.blockingGroupCount, how)
            }
            for ((how, ending) in endings) {
                val (state, end) = ending
                val rt = h.spawnHolder(m) { ctx ->
                    ctx.step(250)
                    end(ctx)
                }
                h.scheduler.tick()
                eventually(30_000, "$how: 枠を取らない") { rt.holds() }
                // 待っている間に持ち主が変わっても、取った組へ返す
                m.updateFairnessKey(UUID(0, 9))
                h.tickUntil("$how: 終わらない") { rt.process.state.isTerminal }
                assertEquals(state, rt.process.state, "$how: ${rt.lastError}")
                assertReturned(how)
                m.updateFairnessKey(UUID(0, 1))
            }
            val killed = h.spawnHolder(m, spin)
            h.tickUntil("枠を取らない") { killed.holds() }
            m.lock.withLockValue { m.killLocked(killed.pid, KillSignal.KILL) }
            h.tickUntil("kill で終わらない") { killed.process.state.isTerminal }
            assertReturned("kill")

            val stopped = List(3) { h.spawnHolder(m, spin) }
            h.tickUntil("枠を取らない") { stopped.all { it.holds() } }
            m.stop()
            m.awaitTerminationOrFail()
            assertEquals(0, h.scheduler.blockingProcesses, "awaitTermination が返った時点で 0")

            val last = h.machine(environment = owner(2))
            val closing = h.spawnHolder(last, spin)
            h.tickUntil("枠を取らない") { closing.holds() }
            h.scheduler.close()
            h.scheduler.awaitTerminationOrFail()
            assertEquals(0, h.scheduler.blockingProcesses, "スケジューラを閉じた後")
            assertEquals(0, h.scheduler.blockingGroupCount)
        }
    }

    @Test
    fun `1つのstepで何度待っても枠は1つで、待ちの間に手放さない`() {
        Harness(config()).use { h ->
            val m = h.machine()
            val rt = h.spawnHolder(m, spin)
            h.tickUntil("枠を取らない") { rt.holds() }
            repeat(20) {
                h.step()
                assertEquals(1, h.scheduler.blockingProcesses)
            }
            assertEquals(1, h.scheduler.takeThreadHoldMax())
        }
    }
}
