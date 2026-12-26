package pro.ikili.kibicomputers.core.display

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.sched.FairShareGroup
import java.util.UUID

/** 画面の同期の、再生の重さの勘定と、試すキーフレームの分を押さえる予算（#1300） */
class ScreenSyncReplayCostTest {
    private val text = ScreenTier.PIXEL.createTextBuffer()
    private val sender = ScreenSyncSender(text)
    private val white = CellColor.rgb(0xFFFFFF)

    private fun watch() {
        sender.flush(hasWatchers = false, hasNewWatchers = true)
    }

    private fun flush(): ScreenSyncFlush = sender.flush(hasWatchers = true, hasNewWatchers = false)

    private fun isKeyframe(f: ScreenSyncFlush): Boolean = f.forWatchers[0][1].toInt() == SyncOps.KIND_KEYFRAME

    private fun workChargeOf(operation: () -> Unit): Int {
        operation()
        val f = flush()
        assertFalse(isKeyframe(f), "should be sent as commands")
        return f.forWatchersWorkCharge
    }

    @Test
    fun `文字の命令は、触ったセルと行の数だけ重い`() {
        watch()
        val full = (160 * 50 * 8 + 50 * 512) / 512
        assertEquals(full, workChargeOf { text.fill(0, 0, 160, 50, 'a'.code, white, CellColor.DEFAULT) })
        assertEquals(full, workChargeOf { text.copy(0, 0, 160, 50, 0, 0) })
        assertEquals((2 * 160 * 8 + 2 * 512) / 512, workChargeOf { text.scroll(0, 49, 2, white, CellColor.DEFAULT) })
        // 書いた内容の分だけバイト数が増える命令は、重さを足さない
        assertEquals(0, workChargeOf { text.write(0, 0, "x".repeat(160), white, CellColor.DEFAULT) })
        assertEquals(0, workChargeOf { text.set(0, 0, 'b'.code, white, CellColor.DEFAULT) })
        assertEquals(0, workChargeOf { text.setCursor(1, 1, true) })
        // 幅を変えると、全部の行を作り直す
        assertEquals((128 * 50 * 8 + 50 * 512) / 512, workChargeOf { text.resize(128, 50) })
    }

    @Test
    fun `ピクセルの命令は、触ったピクセルと行の数だけ重い`() {
        val pixels = ScreenTier.PIXEL.createPixelBuffer()
        sender.pixels = pixels
        watch()
        val full = (320 * 200 * 3 + 200 * 512) / 512
        assertEquals(full, workChargeOf { pixels.fill(0, 0, 320, 200, 0xFF0000) })
        assertEquals(full, workChargeOf { pixels.copy(0, 0, 320, 200, 0, 0) })
        assertEquals(full, workChargeOf { pixels.clear(0x00FF00) })
        assertEquals(0, workChargeOf { pixels.set(1, 1, 0) })
        assertEquals(0, workChargeOf { pixels.setPixels(0, 0, 32, 32, IntArray(32 * 32), 0, 32) })
        assertEquals((256 * 200 * 3 + 200 * 512) / 512, workChargeOf { pixels.resize(256, 200) })
    }

    @Test
    fun `幅が狭く縦に長い命令は、要素が少なくても行の数だけ重い`() {
        val pixels = ScreenTier.PIXEL.createPixelBuffer()
        sender.pixels = pixels
        watch()
        val textColumn = (50 * 8 + 50 * 512) / 512
        assertEquals(textColumn, workChargeOf { text.fill(0, 0, 1, 50, 'a'.code, white, CellColor.DEFAULT) })
        assertEquals(textColumn, workChargeOf { text.copy(0, 0, 1, 50, 1, 0) })
        val pixelColumn = (200 * 3 + 200 * 512) / 512
        assertEquals(pixelColumn, workChargeOf { pixels.fill(0, 0, 1, 200, 0xFF0000) })
        assertEquals(pixelColumn, workChargeOf { pixels.copy(0, 0, 1, 200, 1, 0) })
    }

    @Test
    fun `幅が1の縦長のコピーの連打は、キーフレームになる`() {
        watch()
        // 命令のバイト数の合計は 5 KB ほどで、セルの数（3 万）の重さを足しても半分に届かない
        repeat(600) { text.copy(0, 0, 1, 50, 1, 0) }
        assertTrue(isKeyframe(flush()), "narrow text copies should switch to a keyframe")

        val pixels = ScreenTier.PIXEL.createPixelBuffer()
        sender.pixels = pixels
        flush()
        repeat(1_500) { pixels.copy(0, 0, 1, 200, 1, 0) }
        assertTrue(isKeyframe(flush()), "narrow pixel copies should switch to a keyframe")
    }

    @Test
    fun `全面の塗りの連打は、バイト数が小さくてもキーフレームになる`() {
        watch()
        repeat(300) { text.fill(0, 0, 160, 50, 'a'.code + it % 26, white, CellColor.DEFAULT) }
        assertTrue(isKeyframe(flush()), "text fills should switch to a keyframe")

        val pixels = ScreenTier.PIXEL.createPixelBuffer()
        sender.pixels = pixels
        flush()
        repeat(400) { pixels.fill(0, 0, 320, 200, it) }
        assertTrue(isKeyframe(flush()), "pixel fills should switch to a keyframe")
    }

    @Test
    fun `数十行のログと、塗りと小さなスプライトは、命令のまま送る`() {
        val pixels = ScreenTier.PIXEL.createPixelBuffer()
        sender.pixels = pixels
        watch()
        repeat(40) {
            text.scroll(0, 49, 1, white, CellColor.DEFAULT)
            text.write(0, 49, "[$it] a line of ordinary log output from a program", white, CellColor.DEFAULT)
        }
        assertFalse(isKeyframe(flush()))
        text.clear()
        pixels.clear()
        repeat(4) { pixels.setPixels(it * 20, 10, 16, 16, IntArray(256) { p -> p }, 0, 16) }
        assertFalse(isKeyframe(flush()))
    }

    private class Host(private val group: FairShareGroup, private val distance: Double) : ScreenSyncHost<String> {
        var sent = 0

        override fun candidates(): Iterable<String> = emptyList()

        override fun distanceSquared(player: String): Double = distance * distance

        override fun send(player: String, fragment: ByteArray) {
            sent++
        }

        override fun fairShareGroup(): FairShareGroup = group
    }

    private val a = FairShareGroup.of(UUID(0, 1))
    private val b = FairShareGroup.of(UUID(0, 2))

    @Test
    fun `プレイヤーの予算と送る順は勘定の値で、サーバー全体の予算と統計は実バイトで見る`() {
        val tr = ScreenSyncTraffic<String>(playerBytesPerSecond = 1000, serverBytesPerSecond = 2000)
        val watchers = ScreenWatchers<String>()
        val heavy = Host(FairShareGroup.NONE, 1.0)
        val light = Host(FairShareGroup.NONE, 1.0)
        fun queue(host: Host, workCharge: Int) =
            tr.enqueue(watchers, host, "p", listOf(ByteArray(100)), keyframe = false, host.distanceSquared("p"), workCharge)
        queue(heavy, 850)
        queue(light, 0)
        queue(light, 0)
        tr.endTick()
        // 軽い 2 つ（勘定 100 ずつ）が先。重い 1 つ（勘定 950）は残り 800 に収まらない
        assertEquals(2, light.sent)
        assertEquals(0, heavy.sent)
        assertEquals(200L, tr.totalBytes)
        assertEquals(200L, tr.bytesSent("p"))
        assertEquals(850L, tr.remainingBudget("p"))
        assertEquals(1900L, tr.remainingServerBudget)

        // 満タンなら重いものも送る。予算からは勘定の値を引く
        repeat(20) { tr.endTick() }
        queue(heavy, 850)
        tr.endTick()
        assertEquals(1, heavy.sent)
        assertEquals(300L, tr.totalBytes)
        assertEquals(100L, tr.remainingBudget("p"))
    }

    @Test
    fun `試すと決めたキーフレームの分は、その tick の間だけ押さえる`() {
        val tr = ScreenSyncTraffic<String>(playerBytesPerSecond = 100, serverBytesPerSecond = 1 shl 30)
        assertTrue(tr.tryReserve("p", 60, a, 100.0))
        assertFalse(tr.tryReserve("p", 60, a, 100.0), "the rest is reserved")
        // 押さえたどれと比べても距離が半分未満の画面は、呼ぶ順が後でも通す。少し近いだけでは通さない
        assertFalse(tr.tryReserve("p", 60, a, 81.0), "only slightly nearer")
        assertFalse(tr.tryReserve("p", 60, a, 25.0), "exactly half the distance")
        assertTrue(tr.tryReserve("p", 60, a, 4.0))
        assertFalse(tr.tryReserve("p", 60, a, 25.0))
        // ほかの組の最初の1つと、ほかのプレイヤーの分は通す
        assertTrue(tr.tryReserve("p", 60, b, 400.0))
        assertFalse(tr.tryReserve("p", 60, b, 400.0))
        assertTrue(tr.tryReserve("q", 60, a, 400.0))
        // 押さえても、予算は減らさない
        assertEquals(100L, tr.remainingBudget("p"))
        tr.endTick()
        assertTrue(tr.tryReserve("p", 60, a, 100.0))
    }

    @Test
    fun `遠い順に呼んでも、押さえた分を超えて通る数は画面の数で増えない`() {
        val tr = ScreenSyncTraffic<String>(playerBytesPerSecond = 100, serverBytesPerSecond = 1 shl 30)
        // 距離 64 から 1 まで、遠い順の 1000 画面。押さえられるのは 1 つで、ほかは距離が半分になるたびの 1 つだけ
        val passed = (0 until 1000).map { 64.0 - it * 63.0 / 999 }.filter { tr.tryReserve("p", 60, a, it * it) }
        assertEquals(6, passed.size, "passed at $passed")
    }

    @Test
    fun `止められた多数の画面は、届く分だけを符号化する`() {
        deliverThrottledScreens { 2.0 }
    }

    @Test
    fun `距離の違う止められた画面を遠い順に呼んでも、届く分だけを符号化する`() {
        deliverThrottledScreens { 64.0 - it * 0.6 }
    }

    @Test
    fun `距離の違う止められた画面を近い順に呼んでも、届く分だけを符号化する`() {
        deliverThrottledScreens { 4.0 + it * 0.6 }
    }

    // 100 枚の画面を [distanceOf] の距離に置いて番号の順に呼び、全部が届くまで、止められた後の符号化を捨てないことを確かめる
    private fun deliverThrottledScreens(distanceOf: (Int) -> Double) {
        class Screen(private val distance: Double) {
            val buffer = TextBuffer(40, 10)
            val sender = ScreenSyncSender(buffer)
            val watchers = ScreenWatchers<String>()
            var received = 0
            val host = object : ScreenSyncHost<String> {
                override fun candidates(): Iterable<String> = listOf("p")

                override fun distanceSquared(player: String): Double = distance * distance

                override fun send(player: String, fragment: ByteArray) {
                    received++
                }
            }
        }
        val screens = List(100) { n ->
            Screen(distanceOf(n)).also { s ->repeat(10) { s.buffer.write(0, it, "screen $n line $it", white, CellColor.DEFAULT) } }
        }
        val tr = ScreenSyncTraffic<String>(playerBytesPerSecond = 5_000, serverBytesPerSecond = 1 shl 30)
        var tick = 0L
        fun step() {
            for (s in screens) s.watchers.tick(tick, s.sender, s.host, tr)
            tr.endTick()
            tick++
        }
        step()
        // 見はじめた tick は全部の画面を符号化するので、予算に収まらない分は捨てる
        val first = tr.totalThrottled
        assertTrue(first > 50, "most of the first keyframes should exceed the budget: $first")
        while (screens.any { it.received == 0 }) {
            step()
            assertTrue(tick < 400, "not delivered after $tick ticks")
        }
        // 止められた後に試す分は、予算に収まるものだけ（符号化して捨てない）
        assertEquals(first, tr.totalThrottled)
    }
}
