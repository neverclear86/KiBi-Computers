package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.fd.StdioSource
import pro.ikili.kibicomputers.core.kernel.fd.StdioSpec
import pro.ikili.kibicomputers.core.kernel.io.ByteStream
import pro.ikili.kibicomputers.core.kernel.obj.HandleRights
import pro.ikili.kibicomputers.core.kernel.process.AsyncStackOverflowException
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.fuel.FuelCosts
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.core.wasi.p2.P2Testing
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 中断（巻き戻し）と再開（巻き直し）の費用を、燃料切れでも入出力の待ちでも引き、1 回の上限を置く（#1279）。
 * 退避の配列が伸びた分を台の RAM に数えることも見る。比べるのは燃料・回数・バイト数だけ（時間は見ない）
 */
class AsyncRewindCostTest {
    private val limit = Duration.ofSeconds(180)

    /** 深い再帰が、ワーカーのスタックより先に中断の上限に当たるように大きくする */
    private val deepStack = SchedulerConfig.builder().maxConcurrentMachines(4).workerStackBytes(16L shl 20).build()

    private val guests = ConcurrentHashMap<List<Any>, ByteArray>()

    /**
     * [depth] 段再帰した底で「1 バイト読んで 1 バイト書く」を繰り返す（[spin] なら計算し続ける）。段ごとに、呼び出しをまたぐ i64 を [live] 個持ち、
     * 頭に `br_if` で飛び越える待ち点（呼び出し）を [skipped] 個置く
     */
    private fun guest(depth: Int, live: Int = 0, skipped: Int = 0, spin: Boolean = false): ByteArray = guests.getOrPut(listOf(depth, live, skipped, spin)) {
        val each = 0 until live
        val bottom = if (spin) {
            // 止まりうる関数にするため、通らない待ち点を 1 つ置く
            "(if (i32.eqz (global.get %skip)) (then (call %never))) (global.set %g (i64.add (global.get %g) (i64.const 1)))"
        } else {
            "(drop (call %r (i32.const 0) (i32.const 0) (i32.const 1) (i32.const 8))) (drop (call %w (i32.const 1) (i32.const 0) (i32.const 1) (i32.const 8)))"
        }
        WitTool.wat(
            """
            (module
              (import "wasi_snapshot_preview1" "fd_read" (func %r (param i32 i32 i32 i32) (result i32)))
              (import "wasi_snapshot_preview1" "fd_write" (func %w (param i32 i32 i32 i32) (result i32)))
              (memory (export "memory") 1)
              (global %skip (mut i32) (i32.const 1))
              (global %g (mut i64) (i64.const 0))
              (func %never (drop (call %r (i32.const 0) (i32.const 0) (i32.const 1) (i32.const 8))))
              (func %bottom (loop %l $bottom (br %l)))
              (func %rec (param %d i32) ${each.joinToString(" ") { "(local %v$it i64)" }}
                (block %s (br_if %s (global.get %skip)) ${"(call %never) ".repeat(skipped)})
                ${each.joinToString(" ") { "(local.set %v$it (i64.extend_i32_u (local.get %d)))" }}
                (if (i32.eqz (local.get %d)) (then (call %bottom)) (else (call %rec (i32.sub (local.get %d) (i32.const 1)))))
                ${each.joinToString(" ") { "(global.set %g (i64.add (global.get %g) (local.get %v$it)))" }})
              (func (export "_start")
                (i32.store (i32.const 0) (i32.const 16))
                (i32.store (i32.const 4) (i32.const 1))
                (call %rec (i32.const $depth))))
            """.trimIndent().replace('%', '$'),
        )
    }

    /** [bytes] を動かしているプロセス。[input] に 1 バイト入れると 1 回起きる */
    private class Guest(val h: Harness, val m: Machine, name: String, bytes: ByteArray, args: List<String> = emptyList()) {
        val input: Int
        val output: Int
        val pid: Int

        init {
            if (m.lock.withLockValue { m.kernel.mounts.entries.isEmpty() }) m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
            val f = m.vfs.open(VfsPath.parse("/$name"), OpenOptions(read = true, write = true, create = true, truncate = true))
            m.vfs.write(f, bytes, 0, bytes.size)
            m.vfs.close(f)
            val ids = m.lock.withLockValue { List(2) { ByteStream(64 * 1024).also { m.kernel.objects.add(it) }.id } }
            input = ids[0]
            output = ids[1]
            val stdio = StdioSpec(StdioSource.Object(input, HandleRights.READ), StdioSource.Object(output, HandleRights.WRITE), StdioSource.Closed)
            pid = m.exec("/$name", KernelDrivers.DEFAULT, SpawnOptions(args = listOf(name) + args, stdio = stdio))
        }

        val rt = m.rt(pid)
        val values: Int get() = m.lock.withLockValue { rt.process.asyncStack!!.size }

        /** 入力を待っていて、スレッドも外れている */
        private fun idle() = m.lock.withLockValue { rt.process.state == ProcessState.WAITING_EVENT && rt.thread == null }

        private fun tickUntil(message: String, condition: () -> Boolean) = eventually(60_000, message) {
            h.scheduler.tick()
            condition()
        }

        fun awaitIdle() {
            tickUntil("入力を待たない") { idle() || rt.process.state.isTerminal }
            assertEquals(ProcessState.WAITING_EVENT, rt.process.state, "${rt.lastError}")
        }

        fun send(text: String) = m.lock.withLockValue {
            val b = text.toByteArray()
            (m.kernel.objects[input] as ByteStream).write(b, 0, b.size, m.wakeSink)
            Unit
        }

        fun written(): Int = m.lock.withLockValue { (m.kernel.objects[output] as ByteStream).available }

        /** 1 バイト送り、読んで書いて、また待つまで進める */
        fun echo() {
            val before = written()
            send("a")
            tickUntil("答えない") { written() > before && idle() }
        }

        fun awaitEnd(): ProcessState {
            tickUntil("終わらない") { rt.process.state.isTerminal && rt.thread == null }
            return rt.process.state
        }
    }

    private fun Harness.big(): Machine = machine(fuelPerTick = 1L shl 40, fuelSlice = 1L shl 40)

    private fun Harness.assertNoRam() = assertEquals(0L, scheduler.memoryAccount.usedBytes, "RAM の勘定が残った")

    private val cannotSuspend = "call stack too deep to suspend"

    @Test
    fun `入出力の待ちの燃料は、退避した値の数に比例する`() = timeout(limit) {
        /** (値の数, 待ち 1 回で引いた費用, 待ち 1 回の燃料の全部) */
        fun measure(live: Int): Triple<Int, Long, Long> = Harness(execRuntime = EndiveRuntime()).use { h ->
            val g = Guest(h, h.big(), "g", guest(1000, live))
            g.awaitIdle()
            g.echo()
            val cost = h.scheduler.waitUnwindCost.get()
            val fuel = h.scheduler.fuelConsumedTotal
            repeat(5) { g.echo() }
            assertEquals(0L, h.scheduler.fuelUnwindCost.get(), "燃料切れで巻き戻した")
            Triple(g.values, (h.scheduler.waitUnwindCost.get() - cost) / 5, (h.scheduler.fuelConsumedTotal - fuel) / 5)
        }
        val base = measure(0)
        for (live in listOf(10, 60)) {
            val r = measure(live)
            val values = r.first - base.first
            assertEquals(1001 * live, values)
            assertEquals(values * FuelCosts.ASYNC_VALUE, r.second - base.second)
            assertEquals(values * FuelCosts.ASYNC_VALUE, r.third - base.third, "ゲストの命令は同じなので、差は退避した値の分だけ")
        }
        assertTrue(base.second > base.first * FuelCosts.ASYNC_VALUE, "確かめる待ち点の分も引く")
    }

    @Test
    fun `巻き直しで飛ばす待ち点の数と、関数の大きさで費用が増える`() = timeout(limit) {
        fun cost(skipped: Int): Long = Harness(execRuntime = EndiveRuntime()).use { h ->
            val g = Guest(h, h.big(), "g", guest(100, skipped = skipped))
            g.awaitIdle()
            h.scheduler.waitUnwindCost.get()
        }
        val base = cost(0)
        assertEquals(101 * 20 * FuelCosts.ASYNC_SITE, cost(20) - base)
        // 大きな関数は、飛ばさない待ち点も重い側の値になる
        assertTrue(cost(300) - base > 101 * 300 * FuelCosts.ASYNC_SITE_HUGE)
    }

    @Test
    fun `飛ばす待ち点の多い深い再帰は、一度も巻き直さずに終わり、ほかのプロセスと台は続く`() = timeout(limit) {
        for (spin in listOf(false, true)) {
            // 読み込んだばかりの大きな関数はインタプリタのフレームで動き、1 段が大きい
            val config = SchedulerConfig.builder().maxConcurrentMachines(4).workerStackBytes(128L shl 20).build()
            Harness(config, execRuntime = EndiveRuntime()).use { h ->
                val m = h.machine(fuelPerTick = 10_000_000)
                val neighbours = listOf(Guest(h, m, "n", guest(0)), Guest(h, h.big(), "n", guest(0)))
                neighbours.forEach { it.awaitIdle() }
                val waits = AtomicInteger()
                var deepPid = -1
                h.scheduler.hooks.beforeWaitRegister = { mm, pid -> if (mm === m && pid == deepPid) waits.incrementAndGet() }
                h.scheduler.hooks.beforeFuelUnwound = h.scheduler.hooks.beforeWaitRegister
                val cost = h.scheduler.waitUnwindCost.get()
                deepPid = m.lock.withLockValue { m.kernel.processes.all().maxOf { it.pid } } + 1
                val g = Guest(h, m, "g", guest(20_000, skipped = 900, spin = spin))
                assertEquals(deepPid, g.pid)
                assertEquals(ProcessState.CRASHED, g.awaitEnd())
                assertTrue(g.rt.lastError is AsyncStackOverflowException, "${g.rt.lastError}")
                assertEquals(cannotSuspend, g.rt.crashReason)
                assertEquals(0, waits.get(), "待ち点に着いた（巻き直しうる）")
                assertTrue(h.scheduler.waitUnwindCost.get() - cost > FuelCosts.ASYNC_MAX_COST, "落ちても、巻き戻した分は払う")
                neighbours.forEach { it.echo() }
                neighbours.forEach { it.m.close() }
                h.assertNoRam()
            }
        }
    }

    @Test
    fun `小さな関数の深い再帰は、入力待ちでも燃料切れでも続く`() = timeout(limit) {
        Harness(deepStack, execRuntime = EndiveRuntime()).use { h ->
            val g = Guest(h, h.big(), "g", guest(20_000))
            g.awaitIdle()
            repeat(3) { g.echo() }
            val s = Guest(h, h.machine(fuelPerTick = 1_000_000), "s", guest(20_000, spin = true))
            val unwinds = h.scheduler.fuelUnwinds.get()
            eventually(60_000, "巻き戻して続かない") {
                h.scheduler.tick()
                h.scheduler.fuelUnwinds.get() >= unwinds + 5 || s.rt.process.state.isTerminal
            }
            assertTrue(!s.rt.process.state.isTerminal, "${s.rt.lastError}")
        }
        // ワーカーのスタックが既定の大きさでも、届く深さなら動く
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val g = Guest(h, h.big(), "g", guest(1_000, live = 60))
            g.awaitIdle()
            g.echo()
        }
    }

    @Test
    fun `コンポーネントも、深すぎれば同じ理由で終わり、浅ければ続く`() = timeout(limit) {
        Harness(deepStack, execRuntime = EndiveRuntime()).use { h ->
            val m = h.big()
            val shallow = Guest(h, m, "shallow", P2Testing.wrap("prompt-wasi"), listOf("deep", "100"))
            shallow.awaitIdle()
            assertTrue(h.scheduler.waitUnwindCost.get() >= shallow.values * FuelCosts.ASYNC_VALUE)
            val deep = Guest(h, m, "deep", P2Testing.wrap("prompt-wasi"), listOf("deep", "20000"))
            assertEquals(ProcessState.CRASHED, deep.awaitEnd())
            assertTrue(deep.rt.lastError is AsyncStackOverflowException, "${deep.rt.lastError}")
            assertEquals(cannotSuspend, deep.rt.crashReason)
            assertEquals(0L, deep.rt.memory.usedBytes)
            shallow.send("exit\n")
            assertEquals(ProcessState.EXITED, shallow.awaitEnd())
            h.assertNoRam()
        }
    }

    /** Lua は C の呼び出しの入れ子を 200 までで止めるので、その底で待っても上限に届かない */
    @Test
    fun `Luaの入れ子の限界で待っても続く`() = timeout(limit) {
        val lua = P2Testing.resource("/kibicomputers/wasm/lua.wasm")
        val scripts = mapOf(
            "メタメソッド" to "local t = setmetatable({}, {__index = function(t, k) if k == 0 then wait() return 0 end return t[k - 1] end}) return t[%d]",
            "gsub" to "local function f(n) if n == 0 then wait() end return (('a'):gsub('a', function() return f(n - 1) end)) end f(%d)",
            "コルーチン" to "local function c(n) return coroutine.wrap(function() if n == 0 then wait() end return c(n - 1) end)() end c(%d)",
        )
        Harness(execRuntime = EndiveRuntime()).use { h ->
            for ((name, script) in scripts) {
                val source = "local function wait() while true do io.write(io.read(1)) io.flush() end end\n" + script.replace("%d", "190")
                val g = Guest(h, h.big(), "lua", lua, listOf("-e", source))
                val cost = h.scheduler.waitUnwindCost.get()
                g.awaitIdle()
                val once = h.scheduler.waitUnwindCost.get() - cost
                assertTrue(once in 300_000..FuelCosts.ASYNC_MAX_COST / 3 * 2, "$name: $once")
                g.echo()
                g.m.close()
            }
        }
    }

    @Test
    fun `退避の配列が伸びた分を台のRAMに数え、どの終わり方でも返す`() = timeout(limit) {
        val ends = mapOf<String, (Guest) -> Unit>(
            "kill" to { g -> g.m.lock.withLockValue { g.m.killLocked(g.pid, KillSignal.KILL) } },
            "台の停止" to { g -> g.m.stop() },
        )
        for ((name, end) in ends) {
            Harness(execRuntime = EndiveRuntime()).use { h ->
                val flat = Guest(h, h.big(), "g", guest(0))
                flat.awaitIdle()
                val base = flat.rt.memory.usedBytes
                flat.m.close()
                h.assertNoRam()
                val g = Guest(h, h.big(), "g", guest(1000, live = 60))
                g.awaitIdle()
                // 63,000 個ほどなので、配列は 65,536 個。数えない 512 個を引いた分
                assertEquals((65_536 - 512) * 8L, g.rt.memory.usedBytes - base)
                val used = g.rt.memory.usedBytes
                g.echo()
                assertEquals(used, g.rt.memory.usedBytes, "起きて待ち直しても増えない")
                assertEquals(used, h.scheduler.memoryAccount.usedBytes)
                end(g)
                g.awaitEnd()
                assertEquals(0L, g.rt.memory.usedBytes, name)
                assertEquals(0L, g.m.memoryAccount.usedBytes, name)
                h.assertNoRam()
            }
        }
    }

    @Test
    fun `退避の配列をRAMに数えられなければ、メモリ不足で終わる`() = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val m = h.machine(fuelPerTick = 1L shl 40, memoryBytes = 256L * 1024)
            val g = Guest(h, m, "g", guest(1000, live = 60))
            assertEquals(ProcessState.CRASHED, g.awaitEnd())
            assertEquals("out of memory (RAM limit 256 KiB)", g.rt.crashReason)
            h.assertNoRam()
        }
    }
}
