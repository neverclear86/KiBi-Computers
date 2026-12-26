package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.time.Duration
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * ふつうの RAM（線形メモリを書いて埋める）で、サーバー全体の枠を満たす（#1290）。断られるのは取りに来たプロセスだけで、先に動いていた台は
 * 動き続け、止めると勘定が 0 に戻る。
 *
 * 普段は小さい枠と少ない台数で回す。`-Pkibi.ramFillMachines=100` を付けると、その台数を既定の枠（最大ヒープの 1/2）で回す（ヒープは 4 GiB）
 */
class GuestRamFillTest {
    private val loadMachines = System.getProperty("kibi.ramFillMachines")?.toInt()
    private val machines = loadMachines ?: 8

    private class Console : MachineHost {
        private val out = ByteArrayOutputStream()

        @Volatile
        var state: MachineState? = null

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) {
            this.state = state
        }

        override fun onConsoleOutput(machine: Machine, bytes: ByteArray) = synchronized(out) { out.write(bytes, 0, bytes.size) }

        fun text(): String = synchronized(out) { out.toString(Charsets.UTF_8) }
    }

    private class Running(val machine: Machine, val console: Console, val pid: Int)

    private val lua: ByteArray by lazy {
        requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")) { "lua.wasm がない" }.use { it.readBytes() }
    }

    private fun Harness.lua(script: String): Running {
        val console = Console()
        val m = machine(fuelPerTick = 50_000_000, host = console)
        m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
        m.vfs.write(m.vfs.open(VfsPath.parse("/lua"), OpenOptions(write = true, create = true)), lua, 0, lua.size)
        return Running(m, console, m.exec("/lua", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("lua", "-e", script))))
    }

    @Test
    fun `枠を満たしても、断られるのは取りに来たプロセスだけで、止めると勘定が戻る`() = timeout(Duration.ofMinutes(if (loadMachines == null) 3 else 30)) {
        val config = SchedulerConfig.builder().apply { if (loadMachines == null) totalMemoryBytes(96L * 1024 * 1024) }.build()
        Harness(config, execRuntime = EndiveRuntime()).use { h ->
            val account = h.scheduler.memoryAccount
            // 先に動いていて、入力を待つだけの台
            val idle = h.lua("io.write('ready\\n') while true do local l = io.read() io.write('echo ' .. l .. '\\n') end")
            eventually(60_000, "先の台が始まらない") {
                h.scheduler.tick()
                "ready" in idle.console.text() && idle.machine.stateOf(idle.pid) == ProcessState.WAITING_EVENT
            }
            val fillers = List(machines) {
                h.lua(
                    "local t = {} pcall(function() while true do t[#t + 1] = string.rep('x', 60000) .. #t end end) " +
                        "io.write('full ' .. #t .. '\\n') io.read()",
                )
            }
            fun settled(r: Running) = r.machine.stateOf(r.pid).let { it.isTerminal || it == ProcessState.WAITING_EVENT }
            eventually(if (loadMachines == null) 120_000 else 1_200_000, "埋め終わらない") {
                h.scheduler.tick()
                fillers.all(::settled)
            }
            val used = account.usedBytes
            val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage
            val ended = fillers.filter { it.machine.stateOf(it.pid).isTerminal }
            println(
                "#1290 RAM を埋める $machines 台: 枠 ${h.scheduler.heapBudgets.guestRamBytes / MIB} MiB、使用 ${used / MIB} MiB、断った回数 ${fillers.sumOf { it.machine.rt(it.pid).memory.refusalCount }}、" +
                    "メモリ不足で終わったプロセス ${ended.size}、待っているプロセス ${fillers.size - ended.size}、ヒープ ${heap.used / MIB} / ${heap.max / MIB} MiB",
            )
            assertTrue(used <= h.scheduler.heapBudgets.guestRamBytes)
            assertTrue(used > h.scheduler.heapBudgets.guestRamBytes * 9 / 10, "枠が埋まっていない（$used）")
            // 終わったものは、どれも RAM が足りないため（ホストの OutOfMemoryError ではない）
            for (r in ended) {
                val e = r.machine.rt(r.pid).lastError
                assertTrue(generateSequence(e) { it.cause }.none { it is OutOfMemoryError }, "$e")
            }
            for (r in fillers + idle) assertTrue(r.console.state != MachineState.CRASHED, "台が落ちた")

            // 満杯のまま、先の台は動き続ける
            idle.machine.offerConsoleInput("hello\n".toByteArray())
            eventually(60_000, "先の台が答えない: ${idle.console.text()}") {
                h.scheduler.tick()
                "echo hello" in idle.console.text()
            }
            for (r in fillers + idle) r.machine.stop()
            eventually(60_000, "止まらない") {
                h.scheduler.tick()
                (fillers + idle).all { it.machine.stateOf(it.pid).isTerminal }
            }
            assertEquals(0L, account.usedBytes)
        }
    }

    private companion object {
        const val MIB = 1024L * 1024
    }
}
