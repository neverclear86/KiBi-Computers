package pro.ikili.kibicomputers.core.display

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** 画面の多い場所で見はじめたときに、表示がそろうまでの tick 数（#1299。キーフレームを連長で書く前は約 100 tick）。 */
class ScreenSyncManyScreensTest {
    private class Client : ScreenSyncTarget {
        override val text = TextBuffer(1, 1)
        override fun pixels(): PixelBuffer? = null
        override fun pixelsIfCreated(): PixelBuffer? = null
        val receiver = ScreenSyncReceiver()
    }

    private class Screen(val display: DisplayDevice) {
        val sender = ScreenSyncSender(display.text)
        val watchers = ScreenWatchers<String>()
        val client = Client()
        val host = object : ScreenSyncHost<String> {
            override fun candidates(): Iterable<String> = listOf(PLAYER)
            override fun distanceSquared(player: String): Double = 4.0
            override fun send(player: String, fragment: ByteArray) {
                client.receiver.receive(fragment, client)
            }
        }
    }

    @Test
    fun `文字の詰まった 3 段目の画面 100 枚が、1 秒以内にそろう`() {
        val screens = List(100) { n ->
            val display = DisplayDevice.forTier(ScreenTier.PIXEL)
            repeat(ScreenTier.PIXEL.maxRows) { line ->
                display.writeNotice(
                    "\u001b[1;34mdir-$n\u001b[0m  \u001b[32mprogram-$line.wasm\u001b[0m  " +
                        "a rather long line of plain output that fills most of the width of the screen, again and again",
                )
            }
            Screen(display)
        }
        val traffic = ScreenSyncTraffic<String>()
        var ticks = 0
        while (screens.any { !it.client.text.contentEquals(it.display.text) }) {
            for (s in screens) s.watchers.tick(ticks.toLong(), s.sender, s.host, traffic)
            traffic.endTick()
            ticks++
            assertTrue(ticks <= ScreenSyncSender.TICKS_PER_SECOND, "not converged after $ticks ticks (${traffic.totalBytes} bytes)")
        }
    }

    private companion object {
        const val PLAYER = "player"
    }
}
