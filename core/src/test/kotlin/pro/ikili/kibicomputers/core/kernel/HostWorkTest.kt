package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.api.device.Device
import pro.ikili.kibicomputers.api.device.DeviceMethods
import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.core.kernel.fd.FdPlacement
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.KernelHostFunction
import pro.ikili.kibicomputers.core.kernel.process.KernelLinkEnv
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.process.ProcessDriverFactory
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.FakeModule
import pro.ikili.kibicomputers.core.runtime.HostCost
import pro.ikili.kibicomputers.core.runtime.HostFuel
import pro.ikili.kibicomputers.core.runtime.WasmInstance
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonType
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentHost
import pro.ikili.kibicomputers.core.runtime.component.link.HostFunction
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting.call
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** ホスト関数の仕事の燃料の支払い口（#1268。`ProcessRunner.payingHostWork`）: 出口で 1 回だけ、例外で抜けるときも払う */
@Timeout(10, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
class HostWorkTest {
    private val limit = Duration.ofSeconds(60)

    private companion object {
        /** コンソールに書いたことにするセルの数（1 セルが 1 燃料） */
        const val DIRECT = 100_000L
    }

    /** import `env.h` を [cost] と [host] で登録し、[body] を動かして最後まで進める */
    private fun run(
        cost: HostCost,
        host: KernelHostFunction,
        module: FakeModule = hostCallModule(),
        unmetered: Boolean = false,
        expected: ProcessState = ProcessState.EXITED,
        body: (ProcessContext) -> Unit,
    ): Unit = timeout(limit) {
        Harness().use { h ->
            val m = h.machine(fuelPerTick = 10_000)
            val failure = AtomicReference<Throwable>()
            val driver = TestDriver(ProcessKind.BLOCKING, onConfigure = { ctx, b -> b.hostFunction("env", "h", VOID, ctx.hostFunction(cost, host)) }) { ctx ->
                try {
                    body(ctx)
                } catch (e: ProcessKilledException) {
                    throw e
                } catch (t: Throwable) {
                    failure.set(t)
                }
                StepResult.Exit(0)
            }
            val pid = m.spawnTest(h.program(module), driver, unmetered = unmetered)
            h.scheduler.tick()
            eventually { m.stateOf(pid).isTerminal }
            failure.get()?.let { throw it }
            assertState(expected, m, pid)
        }
    }

    @Test
    fun `本体が例外を投げても、宣言した費用と足した分を払い、元の例外が出る`() =
        run(HostCost.fixed(7), { c, _, _ ->
            c.hostWork.add(30)
            throw IllegalStateException("本体の失敗")
        }) { ctx ->
            val before = ctx.fuelHolder.fuel
            assertEquals("本体の失敗", assertThrows<IllegalStateException> { ctx.instance.call("run") }.message)
            assertEquals(HostFuel.CALL + 7 + 30, before - ctx.fuelHolder.fuel)
            assertEquals(0, ctx.hostWork.take())
        }

    @Test
    fun `入れ子のホスト関数でも、どの分もちょうど1回払う`() {
        val module = FakeModule.builder().fuelMetered().import("env", "h", VOID)
            .export("run", VOID) { c, _ -> c.callImport("env", "h") }
            .build()
        val depth = AtomicLong()
        run(HostCost.fixed(1), { c, caller, _ ->
            c.hostWork.add(10)
            if (depth.getAndIncrement() == 0L) c.callGuest { caller.call("run") }
            c.hostWork.add(5)
            LongArray(0)
        }, module) { ctx ->
            val before = ctx.fuelHolder.fuel
            ctx.instance.call("run")
            assertEquals(2, depth.get())
            assertEquals(2 * (HostFuel.CALL + 1 + 10 + 5), before - ctx.fuelHolder.fuel)
            assertEquals(0, ctx.hostWork.take())
        }
    }

    @Test
    fun `本体の中で止められたら払わず、例外を足さない`() {
        run(HostCost.CALL, { c, _, _ ->
            c.hostWork.add(30)
            c.kill(c.pid, KillSignal.TERMINATE)
            throw ProcessKilledException()
        }, expected = ProcessState.KILLED) { ctx ->
            val holder = ctx.fuelHolder
            val before = holder.fuel
            val e = assertThrows<ProcessKilledException> { ctx.instance.call("run") }
            assertEquals(0, e.suppressed.size)
            assertEquals(before, holder.fuel)
            assertEquals(0, ctx.hostWork.take())
            throw e
        }
    }

    @Test
    fun `作っている途中は仮のholderから払い、燃料を計測しないプロセスでは捨てる`() {
        val body = KernelHostFunction { c, _, _ ->
            c.hostWork.add(30)
            LongArray(0)
        }
        val starting = FakeModule.builder().fuelMetered().import("env", "h", VOID).start { c, _ -> c.callImport("env", "h") }.build()
        run(HostCost.CALL, body, starting) { ctx -> assertEquals(10_000 - HostFuel.CALL - 30, ctx.fuelHolder.fuel) }
        run(HostCost.CALL, body, hostCallModule(metered = false), unmetered = true) { ctx ->
            ctx.instance.call("run")
            assertEquals(0, ctx.hostWork.take())
        }
    }

    // ---- コンポーネント ----

    /** `through`: core モジュールから lower したホストの関数を呼ぶ。`direct`: lift した関数の中身が lower したホストの関数そのもの（`CoreRef.Lowered`） */
    private val component = """
        (component
          (import "test:host/k" (instance ${'$'}h (export "get" (func (result u32)))))
          (alias export ${'$'}h "get" (func ${'$'}get))
          (core func ${'$'}l (canon lower (func ${'$'}get)))
          (core module ${'$'}M (import "" "get" (func ${'$'}g (result i32))) (func (export "f") (result i32) (call ${'$'}g)))
          (core instance ${'$'}m (instantiate ${'$'}M (with "" (instance (export "get" (func ${'$'}l))))))
          (func (export "through") (result u32) (canon lift (core func ${'$'}m "f")))
          (func (export "direct") (result u32) (canon lift (core func ${'$'}l))))
    """

    /** ホストの関数の費用が [cost]、本体が足す量が [work] のときに、[export] の 1 回の呼び出しで減る燃料 */
    private fun componentFuel(export: String, cost: HostCost, work: Long): Long = timeout(limit) {
        val host = ComponentHost.of(
            LinkTesting.host(
                "test:host/k",
                "get" to HostFunction(LinkTesting.fn(emptyList(), CanonType.U32), cost) { call, _ ->
                    (call.env as KernelLinkEnv).ctx.hostWork.add(work)
                    LinkTesting.u32(1)
                },
            ),
        )
        Harness().use { h ->
            val m = h.machine(fuelPerTick = 1_000_000)
            val used = AtomicLong(-1)
            val left = AtomicLong(-1)
            val rt = m.spawnRt(
                Program.component(LinkTesting.load(component, host, metered = true)),
                TestDriver(ProcessKind.BLOCKING) { ctx ->
                    val before = ctx.fuelHolder.fuel
                    ctx.component.call(export)
                    used.set(before - ctx.fuelHolder.fuel)
                    left.set(ctx.hostWork.take())
                    StepResult.Exit(0)
                },
            )
            eventually(20_000, "終わらない") {
                h.scheduler.tick()
                rt.process.state.isTerminal
            }
            assertEquals(ProcessState.EXITED, rt.process.state, "${rt.lastError}")
            assertEquals(0, left.get())
            used.get()
        }
    }

    @Test
    fun `コンポーネントのホストの関数は、包みを通らない道でもちょうど1回払う`() {
        for (export in listOf("through", "direct")) {
            val free = componentFuel(export, HostCost.exactForTest(0), 0)
            assertEquals(HostFuel.CALL, componentFuel(export, HostCost.CALL, 0) - free, export)
            assertEquals(HostFuel.CALL + 1_000 + 30, componentFuel(export, HostCost.fixed(1_000), 30) - free, export)
        }
    }

    // ---- exec ----

    @Test
    fun `execの4つの入口は、どれも読み取りとハッシュの分を大きさで足す`() = timeout(limit) {
        Harness().use { h ->
            val content = ByteArray(5_000) { 1 }
            h.runtime.define(content, emptyModule())
            val fs = TestMemoryFileSystem()
            fs.write(fs.createFile(VfsPath.parse("/x")), 0, content, 0, content.size)
            val m = h.machine()
            m.vfs.mount(VfsPath.ROOT, fs, readOnly = true, source = "test:root")
            val exits = ProcessDriverFactory { TestDriver(ProcessKind.BLOCKING) { StepResult.Exit(0) } }
            val seen = ArrayList<Long>()
            val driver = TestDriver(ProcessKind.BLOCKING) { ctx ->
                val place = ctx.withKernelLock { FdPlacement(ctx.kernel.processes[ctx.pid]!!, ctx.kernel.objects, ctx.wakeSink) }
                val entries = listOf<() -> Unit>(
                    { ctx.exec("/x", exits) },
                    { ctx.execWithHandle("/x", exits) },
                    { ctx.execWithHandle("/x", exits, SpawnOptions(), place) },
                    { ctx.closeHostWait(ctx.beginExec("/x", exits).wait) },
                )
                for (e in entries) {
                    ctx.hostWork.take()
                    e()
                    seen += ctx.hostWork.take()
                }
                StepResult.Exit(0)
            }
            val pid = m.spawnTest(h.program(emptyModule()), driver)
            eventually {
                h.scheduler.tick()
                m.stateOf(pid).isTerminal
            }
            assertEquals(ProcessState.EXITED, m.stateOf(pid), "${m.rt(pid).lastError}")
            // パスを解く分（基点の根と /x の 2 段）と、読む分。頭（256 バイト）と残りを、別々に切り上げる。2 回目からは共有の読み込みに当たるが、同じだけ払う
            val expected = 2 * HostFuel.PATH_SEGMENT + HostFuel.bytes(256) + HostFuel.bytes(5_000 - 256)
            assertEquals(List(4) { expected }, seen)
        }
    }

    // ---- 借りが効くところ ----

    /** `random_get` を 1 MiB で呼ぶ命令（約 105 万燃料で、前借りの上限を大きく超える） */
    private val randomMiB = "(drop (call ${'$'}random (i32.const 0) (i32.const 1048576)))"

    /** `_start` の本体が [body] のプログラムを、乱数を作ったバイト数 [filled] を数えるマシンで動かし始める（1 tick の燃料は 10 万） */
    private fun startRandom(h: Harness, body: String, filled: AtomicLong): Pair<Machine, Int> {
        val module = LinkTesting.wat(
            """
            (module
              (import "wasi_snapshot_preview1" "random_get" (func ${'$'}random (param i32 i32) (result i32)))
              (import "wasi_snapshot_preview1" "proc_exit" (func ${'$'}exit (param i32)))
              (memory (export "memory") 17)
              (func (export "_start") (local ${'$'}n i32)
                $body))
            """,
        )
        val source = EntropySource { filled.addAndGet(it.size.toLong()) }
        val m = h.machine(fuelPerTick = 100_000, environment = MachineEnvironment.builder().entropy(source).build())
        val fs = TestMemoryFileSystem()
        fs.write(fs.createFile(VfsPath.parse("/x")), 0, module, 0, module.size)
        m.vfs.mount(VfsPath.ROOT, fs, readOnly = true, source = "test:root")
        return m to m.exec("/x", KernelDrivers.DEFAULT)
    }

    private fun tickUntilTerminal(h: Harness, m: Machine, pid: Int) = eventually(30_000, "終わらない") {
        h.scheduler.tick()
        m.stateOf(pid).isTerminal
    }

    @Test
    fun `ホストの呼び出しをループなしで並べても、借りが上限に届いていれば次の呼び出しの前で燃料を待つ`() = timeout(limit) {
        val filled = AtomicLong()
        Harness(execRuntime = EndiveRuntime()).use { h ->
            // 並びの間に、燃料を確かめるところ（関数の入口・loop の先頭）はない
            val (m, pid) = startRandom(h, "${randomMiB.repeat(4)} (call ${'$'}exit (i32.const 42))", filled)
            h.scheduler.tick()
            eventually(30_000, "燃料を待たない") { m.stateOf(pid).let { it == ProcessState.WAITING_FUEL || it.isTerminal } }
            assertEquals(ProcessState.WAITING_FUEL, m.stateOf(pid), "燃料を待たずに最後まで走った")
            assertEquals(1L shl 20, filled.get(), "2 回目の呼び出しの本体まで進んだ")
            tickUntilTerminal(h, m, pid)
            assertEquals(ProcessState.EXITED, m.stateOf(pid), "${m.rt(pid).lastError}")
            assertEquals(42, m.lock.withLockValue { m.rt(pid).process.exitCode })
            assertEquals(4L shl 20, filled.get())
            assertTrue(h.scheduler.fuelConsumedTotal >= 4L shl 20, "使った燃料: ${h.scheduler.fuelConsumedTotal}")
        }
    }

    @Test
    fun `重いホストの呼び出しの後にトラップで落ちても、借りはマシンの燃料から引く`() = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val (m, pid) = startRandom(h, "$randomMiB unreachable", AtomicLong())
            tickUntilTerminal(h, m, pid)
            assertEquals(ProcessState.CRASHED, m.stateOf(pid))
            assertOnce(h.scheduler.fuelConsumedTotal)
        }
    }

    @Test
    fun `借りを燃料切れの処理で返した後にトラップで落ちても、二度は引かない`() = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            // loop の先頭の確かめで借りを返してから、呼び出しを挟まずに（グローバルが書き直されないまま）落ちる
            val body = "$randomMiB (local.set ${'$'}n (i32.const 2)) " +
                "(loop ${'$'}l (br_if ${'$'}l (local.tee ${'$'}n (i32.sub (local.get ${'$'}n) (i32.const 1))))) unreachable"
            val (m, pid) = startRandom(h, body, AtomicLong())
            tickUntilTerminal(h, m, pid)
            assertEquals(ProcessState.CRASHED, m.stateOf(pid))
            assertOnce(h.scheduler.fuelConsumedTotal)
        }
    }

    /** 使った燃料 [consumed] が、乱数 1 MiB の分を 1 回だけ含む */
    private fun assertOnce(consumed: Long) = assertTrue(consumed >= 1L shl 20 && consumed < 2L shl 20, "使った燃料: $consumed")

    // ---- その場で引く道（コンソール・デバイス） ----

    /** 前借りの上限（`FUEL_OVERDRAFT_LIMIT`）と 1 tick の燃料より大きい燃料を、その場で引く呼び出し */
    private class DirectCharge(val name: String, val charge: (ProcessContext) -> Unit)

    /** [m] につなぐ: コンソールの書く先（[DIRECT] セル書いたことにする）と、直接のメソッド `d` を持つデバイス */
    private fun directCharges(m: Machine): List<DirectCharge> {
        m.console.retarget(object : ConsoleSink {
            override val lock = ReentrantLock()

            override val cost = DIRECT

            override fun write(bytes: ByteArray, budget: Long): Int = bytes.size

            override fun writeLastLine(line: ByteArray) = Unit
        })
        val address = "00000000-0000-4000-8000-000000001371"
        m.devices.attach(
            address,
            object : Device {
                override val kind = "test:device"
                override val methods = DeviceMethods.builder().direct("d") { _, _ -> emptyArray() }.build()
            },
        )
        val tty = m.lock.withLockValue { m.consoleTtyLocked() }
        return listOf(
            DirectCharge("コンソール") { ctx ->
                ctx.withKernelLock {
                    tty.write(byteArrayOf('x'.code.toByte()), 0, 1, ctx.wakeSink)
                    ctx.reserveConsoleFlushLocked()
                }
                ctx.flushConsole()
            },
            // 引数のバイト数（64 KiB）の分を引く
            DirectCharge("デバイス") { ctx -> ctx.invokeDevice(address, "d", listOf(DeviceValue.of(ByteArray(64 * 1024)))) },
        )
    }

    /** ホスト関数 `env.h` の本体が [host] のプロセスを 1 つ、終わるまで進める（1 tick の燃料は 1 万） */
    private fun runDirect(expected: ProcessState, host: (DirectCharge, ProcessContext, WasmInstance) -> Unit, verify: (Harness) -> Unit) =
        timeout(limit) {
            for (i in 0..1) {
                Harness().use { h ->
                    val m = h.machine(fuelPerTick = 10_000)
                    val direct = directCharges(m)[i]
                    h.scheduler.tick()
                    val driver = runDriver { ctx, b ->
                        b.hostFunction("env", "h", VOID, ctx.hostFunction(HostCost.CALL) { c, caller, _ ->
                            host(direct, c, caller)
                            LongArray(0)
                        })
                    }
                    val pid = m.spawnTest(h.program(hostCallModule()), driver)
                    eventually(30_000, "${direct.name}: 終わらない") {
                        h.scheduler.tick()
                        m.stateOf(pid).isTerminal
                    }
                    assertEquals(expected, m.stateOf(pid), "${direct.name}: ${m.rt(pid).lastError}")
                    verify(h)
                }
            }
        }

    @Test
    fun `コンソールとデバイスがその場で引いた燃料も、直後にトラップしたら払う`() {
        runDirect(ProcessState.CRASHED, { direct, c, _ ->
            direct.charge(c)
            throw IllegalStateException("本体の失敗")
        }) { h ->
            val used = h.scheduler.fuelConsumedTotal
            assertTrue(used >= 64 * 1024, "使った燃料: $used")
        }
    }

    @Test
    fun `コンソールとデバイスがその場で作った借りが上限に届いていれば、次のホスト関数の入口で燃料を待つ`() {
        val depth = AtomicLong()
        val hand = AtomicLong()
        runDirect(ProcessState.EXITED, { direct, c, caller ->
            if (depth.getAndIncrement() % 2 == 0L) {
                direct.charge(c)
                // 外の出口で払う前に、次のホスト関数の入口へ来る（`cabi_realloc` の中のゲストが import を呼ぶ形）
                c.callGuest { caller.call("run") }
            } else {
                hand.set(c.fuelHolder.fuel)
            }
        }) { _ ->
            // 待てば、新しい手持ち（正）を受け取ってから本体に入る
            assertTrue(hand.get() > 0, "入口で待たなかった（手持ち ${hand.get()}）")
            hand.set(0)
        }
    }

    // ---- 大きな借り ----

    @Test
    fun `大きな乱数の借りの後、巻き戻せない関数でループを回しても、プロセスは続く`() = timeout(limit) {
        // random_get 1 MiB は約 105 万燃料で、前借りの上限（FUEL_OVERDRAFT_LIMIT）を大きく超える。leaf は止まりうる関数でないので、
        // 燃料が切れても巻き戻せず、スレッドを持って燃料を待つ
        val module = LinkTesting.wat(
            """
            (module
              (import "wasi_snapshot_preview1" "random_get" (func ${'$'}random (param i32 i32) (result i32)))
              (import "wasi_snapshot_preview1" "fd_read" (func ${'$'}read (param i32 i32 i32 i32) (result i32)))
              (import "wasi_snapshot_preview1" "proc_exit" (func ${'$'}exit (param i32)))
              (memory (export "memory") 17)
              (func ${'$'}leaf (param ${'$'}n i32) (result i32) (local ${'$'}x i32)
                (loop ${'$'}l
                  (local.set ${'$'}x (i32.add (local.get ${'$'}x) (local.get ${'$'}n)))
                  (local.set ${'$'}n (i32.sub (local.get ${'$'}n) (i32.const 1)))
                  (br_if ${'$'}l (local.get ${'$'}n)))
                (local.get ${'$'}x))
              (func (export "_start")
                (if (call ${'$'}random (i32.const 0) (i32.const 1048576)) (then (call ${'$'}exit (i32.const 9))))
                (drop (call ${'$'}leaf (i32.const 1000)))
                (if (i32.eq (call ${'$'}read (i32.const 99) (i32.const 0) (i32.const 0) (i32.const 0)) (i32.const 8))
                  (then (call ${'$'}exit (i32.const 42))))))
            """,
        )
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val m = h.machine(fuelPerTick = 100_000)
            val fs = TestMemoryFileSystem()
            fs.write(fs.createFile(VfsPath.parse("/x")), 0, module, 0, module.size)
            m.vfs.mount(VfsPath.ROOT, fs, readOnly = true, source = "test:root")
            val pid = m.exec("/x", KernelDrivers.DEFAULT)
            assertEquals(ProcessKind.WAIT_POINT, m.rt(pid).process.kind)
            eventually(30_000, "終わらない") {
                h.scheduler.tick()
                m.stateOf(pid).isTerminal
            }
            assertEquals(ProcessState.EXITED, m.stateOf(pid), "${m.rt(pid).lastError}")
            assertEquals(42, m.lock.withLockValue { m.rt(pid).process.exitCode })
            assertTrue(h.scheduler.fuelConsumedTotal > 1_048_576, "使った燃料: ${h.scheduler.fuelConsumedTotal}")
        }
    }
}
