package pro.ikili.kibicomputers.core.device

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import pro.ikili.kibicomputers.core.computer.CaseTier
import pro.ikili.kibicomputers.core.computer.ComputerCase
import pro.ikili.kibicomputers.core.computer.ComputerStatus
import pro.ikili.kibicomputers.core.display.TextBuffer
import pro.ikili.kibicomputers.core.kernel.Machine
import pro.ikili.kibicomputers.core.kernel.MachineConfig
import pro.ikili.kibicomputers.core.kernel.MachineHost
import pro.ikili.kibicomputers.core.kernel.awaitOrFail
import pro.ikili.kibicomputers.core.kernel.eventuallyDescribe
import pro.ikili.kibicomputers.core.kernel.joinOrFail
import pro.ikili.kibicomputers.core.kernel.shutdownInCleanup
import pro.ikili.kibicomputers.core.machine.MachineManager
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * コンソールの出力が、書いた順に出ること（#435、#381、#397、#1296）。プロセスの出力・エコー・カーネルの文言は 1 本の列に積むので、
 * 書く先のロックが取れずに見送ったときや、間にほかの通知が挟まったとき、1 tick の上限で残ったときも同じ。
 * マシンは起動しない（TTY の出力はキー入力のエコー、カーネルのメッセージは writeConsoleLine で出す）
 */
@Timeout(10, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
class ScreenDeviceConsoleOrderTest {
    private val limit = Duration.ofSeconds(60)

    private class Env(val manager: MachineManager<String>, val machine: Machine, val console: ScreenDevice)

    private fun env(block: (Env) -> Unit) {
        val manager = MachineManager<String>()
        try {
            val case = ComputerCase<String>(CaseTier.BASIC, MachineHost { _, _, _ -> })
            assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, "pc", { true }, true, MachineConfig.DEFAULT))
            val machine = case.machine!!
            val console = ScreenDevice(TextBuffer(40, 10), 2)
            machine.devices.attach(SCREEN_ADDRESS, console)
            manager.tick()
            block(Env(manager, machine, console))
            case.turnOff()
        } finally {
            assertTrue(manager.shutdownInCleanup())
        }
    }

    private fun Env.shown(): List<String> = console.display.lines().filter { it.isNotEmpty() }

    // 残った TTY の出力を見直す分（次の tick の印、取り出さずに見送る1回）まで回す
    private fun Env.settle() = repeat(5) { manager.tick() }

    /**
     * 別のスレッドで表示デバイスのロックを持つ（書き手が書いている最中を作る）。[releaseWhen] が true になるか、割り込まれたら放す。
     * 期限では放さない（#916。負荷の高い CI で、相手が待ち始める前に放すと、確かめたい順が作れない）。失敗したときは、後始末で
     * 割り込んで放させる
     */
    private fun holdDisplay(console: ScreenDevice, releaseWhen: () -> Boolean): Thread {
        val holding = CountDownLatch(1)
        val lock = console.display.lock
        val holder = Thread {
            lock.lock()
            try {
                holding.countDown()
                while (!releaseWhen() && !Thread.currentThread().isInterrupted) Thread.onSpinWait()
            } finally {
                lock.unlock()
            }
        }
        holder.isDaemon = true
        holder.start()
        holding.awaitOrFail("ロックを持てない")
        return holder
    }

    @Test
    fun `書く先のロックが取れない tick は待たずに返り、放した後の tick で書いた順に出る`() = timeout(limit) {
        env { e ->
            val release = CountDownLatch(1)
            // tick がロックを待つなら、放す者がいないので戻らない
            val holder = holdDisplay(e.console) { release.count == 0L }
            try {
                e.machine.offerConsoleInput("E1\n".toByteArray())
                e.machine.writeConsoleLine("K1")
                repeat(3) { e.manager.tick() }
                assertEquals(0, e.machine.console.cellsUsedThisTick)
            } finally {
                release.countDown()
                holder.joinOrFail("表示デバイスのロックを放さない")
            }
            e.machine.offerConsoleInput("E2\n".toByteArray())
            e.manager.tick()
            assertEquals(listOf("E1", "K1", "E2"), e.shown())
        }
    }

    @Test
    fun `見送った後にほかの通知が挟まっても、書いた順に出る`() = timeout(limit) {
        env { e ->
            val release = CountDownLatch(1)
            val holder = holdDisplay(e.console) { release.count == 0L }
            try {
                e.machine.offerConsoleInput("E1\n".toByteArray())
                // 通知の中（メインスレッド）でロックを空けるので、「印を飛ばす → ほかの通知 → カーネルのメッセージ」の順が決まる
                e.machine.postHostCallback {
                    release.countDown()
                    holder.joinOrFail("表示デバイスのロックを放さない")
                }
                e.machine.writeConsoleLine("K1")
                e.manager.tick()
            } finally {
                release.countDown()
                holder.joinOrFail("表示デバイスのロックを放さない")
            }
            e.settle()
            assertEquals(listOf("E1", "K1"), e.shown())
        }
    }

    @Test
    fun `エコーとカーネルの文言の間にほかの通知が挟まっても、書いた順に出る`() = timeout(limit) {
        env { e ->
            e.machine.offerConsoleInput("E1\n".toByteArray())
            e.machine.postHostCallback {}
            e.machine.writeConsoleLine("K1")
            e.manager.tick()
            e.settle()
            assertEquals(listOf("E1", "K1"), e.shown())
        }
    }

    @Test
    fun `1 tick の上限で残っている間に文言・エコー・ほかの通知が混ざっても、書いた順に出る`() = timeout(limit) {
        env { e ->
            e.machine.console.cellsPerTick = 40
            e.machine.writeTty("x".repeat(600) + "\n")
            e.manager.tick()
            assertTrue(e.machine.console.pendingBytes > 0)
            e.machine.writeConsoleLine("K1")
            e.manager.tick()
            e.machine.offerConsoleInput("E1\n".toByteArray())
            e.machine.postHostCallback {}
            e.machine.writeConsoleLine("K2")
            e.manager.tick()
            e.machine.offerConsoleInput("E2\n".toByteArray())
            assertTrue(e.machine.console.pendingBytes > 0, "まだ残っている")
            eventuallyDescribe(30_000, { "書ききらない: ${e.shown()}" }) {
                e.manager.tick()
                e.machine.console.pendingBytes == 0
            }
            assertEquals(listOf("K1", "E1", "K2", "E2"), e.shown().filter { !it.all { c -> c == 'x' } }, "${e.shown()}")
        }
    }
}
