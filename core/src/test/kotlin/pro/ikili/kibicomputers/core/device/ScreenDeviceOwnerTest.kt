package pro.ikili.kibicomputers.core.device

import pro.ikili.kibicomputers.core.computer.CaseTier
import pro.ikili.kibicomputers.core.computer.ComputerCase
import pro.ikili.kibicomputers.core.computer.ComputerStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.display.DisplayDevice
import pro.ikili.kibicomputers.core.display.TextBuffer
import pro.ikili.kibicomputers.core.kernel.Machine
import pro.ikili.kibicomputers.core.kernel.MachineConfig
import pro.ikili.kibicomputers.core.kernel.MachineHost
import pro.ikili.kibicomputers.core.kernel.eventuallyDescribe
import pro.ikili.kibicomputers.core.kernel.shutdownInCleanup
import pro.ikili.kibicomputers.core.machine.MachineManager
import java.time.Duration
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 1 tick の上限より多い出力がたまっている間に、コンソールの画面が替わるとき（#381・#397・#1296）。
 * マシンは起動しない（コンソールの出力は、TTY に直接書くか、カーネルの文言と TTY のエコーで出す）
 */
class ScreenDeviceOwnerTest {
    private val limit = Duration.ofSeconds(60)

    private fun lines(text: TextBuffer): List<String> = DisplayDevice(text, 2).lines()

    private fun count(text: TextBuffer, ch: Char): Int = lines(text).sumOf { line -> line.count { it == ch } }

    private class Env(val manager: MachineManager<String>) {
        val host: MachineHost = MachineHost { _, _, _ -> }

        fun turnOn(id: String): ComputerCase<String> {
            val case = ComputerCase<String>(CaseTier.BASIC, host)
            assertEquals(ComputerStatus.RUNNING, case.turnOn(manager, id, { true }, true, MachineConfig.DEFAULT))
            return case
        }
    }

    private fun env(block: (Env) -> Unit) {
        val manager = MachineManager<String>()
        try {
            block(Env(manager))
        } finally {
            assertTrue(manager.shutdownInCleanup())
        }
    }

    private fun MachineManager<String>.tickUntil(describe: () -> String, condition: () -> Boolean) =
        eventuallyDescribe(30_000, describe) {
            tick()
            condition()
        }

    /** 1 tick に [cells] セルまでの画面をつなぐ */
    private fun Machine.screen(cells: Long, width: Int = 80, height: Int = 25): ScreenDevice {
        console.cellsPerTick = cells
        return ScreenDevice(TextBuffer(width, height), 2).also { assertTrue(devices.attach(SCREEN_ADDRESS, it)) }
    }

    // 上限を超える量をためて、最初の tick の分だけ書く（1文字 = 1セル + 読んだ 1 バイト）
    private fun Env.fill(machine: Machine, n: Int) {
        machine.writeTty("x".repeat(n))
        manager.tick()
        assertTrue(machine.console.pendingBytes > 0, "書ききれずに残る")
    }

    @Test
    fun `マシンを外すと、その tick の上限の残りまで書いて、残りはその画面に出さない`() = timeout(limit) {
        env { e ->
            val case = e.turnOn("pc")
            val machine = case.machine!!
            val console = machine.screen(100)
            e.fill(machine, 1500)
            val shown = count(console.screen, 'x')
            assertTrue(shown in 1..100, "最初の tick は上限まで: $shown")

            // 使いきった tick に外しても、もう書かない
            machine.devices.detach(SCREEN_ADDRESS)
            assertEquals(shown, count(console.screen, 'x'))
            e.manager.tick()
            assertEquals(shown, count(console.screen, 'x'))
            case.turnOff()
        }
    }

    @Test
    fun `まだ書いていない tick に外すと、上限までは書いてから外す`() = timeout(limit) {
        env { e ->
            val case = e.turnOn("pc")
            val machine = case.machine!!
            val console = machine.screen(100)
            e.manager.tick()
            machine.writeTty("x".repeat(1500))
            machine.devices.detach(SCREEN_ADDRESS)
            assertTrue(count(console.screen, 'x') in 1..100, "${count(console.screen, 'x')}")
            case.turnOff()
        }
    }

    @Test
    fun `画面が外れたときは、たまった分をその画面に書かない`() = timeout(limit) {
        env { e ->
            val case = e.turnOn("pc")
            val machine = case.machine!!
            val console = machine.screen(100)
            e.manager.tick()
            machine.writeTty("x".repeat(1500))
            console.discardOutput()
            e.manager.tick()
            machine.devices.detach(SCREEN_ADDRESS)
            assertEquals(0, count(console.screen, 'x'))
            case.turnOff()
        }
    }

    @Test
    fun `つなぎ替えた画面には、残りの出力が続きから出る`() = timeout(limit) {
        env { e ->
            val case = e.turnOn("pc")
            val machine = case.machine!!
            machine.console.cellsPerTick = 100
            val first = ScreenDevice(TextBuffer(80, 25), 2)
            val second = ScreenDevice(TextBuffer(80, 25), 2)
            machine.devices.attach(SCREEN_ADDRESS, first)
            machine.devices.attach(SECOND, second)
            e.fill(machine, 1500)
            machine.devices.detach(SCREEN_ADDRESS)
            e.manager.tickUntil({ "書ききらない: ${machine.console.pendingBytes}" }) { machine.console.pendingBytes == 0 }
            assertEquals(1500, count(first.screen, 'x') + count(second.screen, 'x'), "欠けず、重ならない")
            case.turnOff()
        }
    }

    @Test
    fun `画面が2枚なら最初の1枚に出し、2枚目を外しても出続ける`() = timeout(limit) {
        env { e ->
            val case = e.turnOn("pc")
            val machine = case.machine!!
            val first = ScreenDevice(TextBuffer(40, 10), 2)
            val second = ScreenDevice(TextBuffer(20, 5), 2)
            machine.devices.attach(SCREEN_ADDRESS, first)
            machine.devices.attach(SECOND, second)
            assertEquals(40 to 10, machine.consoleSize.columns to machine.consoleSize.rows, "大きさも出す画面に合わせる")
            machine.writeConsoleLine("one")
            e.manager.tick()
            machine.devices.detach(SECOND)
            machine.writeConsoleLine("two")
            e.manager.tick()
            assertEquals(listOf("one", "two"), lines(first.screen).filter { it.isNotEmpty() })
            assertTrue(lines(second.screen).all { it.isEmpty() })
            // 最初の画面を外すと、2 枚目に移る（大きさも）
            machine.devices.attach(SECOND, second)
            machine.devices.detach(SCREEN_ADDRESS)
            assertEquals(20 to 5, machine.consoleSize.columns to machine.consoleSize.rows)
            machine.writeConsoleLine("three")
            e.manager.tick()
            assertEquals("three", lines(second.screen)[0])
            case.turnOff()
        }
    }

    @Test
    fun `別のマシンに外さずに替えると、前のマシンの出力はもう出ない`() = timeout(limit) {
        env { e ->
            val caseA = e.turnOn("a")
            val caseB = e.turnOn("b")
            val a = caseA.machine!!
            val b = caseB.machine!!
            val console = a.screen(100, 20, 5)
            b.devices.attach(SCREEN_ADDRESS, console)
            a.writeConsoleLine("from a")
            b.writeConsoleLine("from b")
            e.manager.tick()
            assertEquals(listOf("from b"), lines(console.screen).filter { it.isNotEmpty() })
            caseA.turnOff()
            caseB.turnOff()
        }
    }

    @Test
    fun `電源を入れ直すと、前のマシンの残りは新しいマシンに持ち越さない`() = timeout(limit) {
        env { e ->
            val case = e.turnOn("pc")
            val old = case.machine!!
            val console = old.screen(100)
            e.fill(old, 1500)

            // 結線と同じ順: 外す → 電源を切る → 入れる → 画面を消してつなぐ
            old.devices.detach(SCREEN_ADDRESS)
            case.turnOff()
            assertEquals(ComputerStatus.RUNNING, case.turnOn(e.manager, "pc", { true }, true, MachineConfig.DEFAULT))
            val fresh = case.machine!!
            console.display.resetTerminal()
            fresh.devices.attach(SCREEN_ADDRESS, console)
            e.manager.tick()
            assertEquals(0, count(console.screen, 'x'), "前のマシンの出力は書かない")
            fresh.writeConsoleLine("again")
            e.manager.tickUntil({ "${lines(console.screen)}" }) { lines(console.screen)[0] == "again" }
            case.turnOff()
        }
    }

    private companion object {
        const val SECOND = "00000000-0000-4000-8000-000000000012"
    }
}
