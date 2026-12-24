package pro.ikili.kibicomputers.core.device

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.display.DisplayDevice
import pro.ikili.kibicomputers.core.display.ScreenTier
import pro.ikili.kibicomputers.core.input.Key
import pro.ikili.kibicomputers.core.input.KeyModifiers
import pro.ikili.kibicomputers.core.input.KeyboardEvent
import pro.ikili.kibicomputers.core.kernel.Harness
import pro.ikili.kibicomputers.core.kernel.awaitOrFail
import pro.ikili.kibicomputers.core.kernel.eventually
import pro.ikili.kibicomputers.core.kernel.joinOrFail
import pro.ikili.kibicomputers.core.kernel.io.ReadResult
import pro.ikili.kibicomputers.core.kernel.tty.Tty
import java.time.Duration
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.withLock
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * キーの連打（#1270）。キー入力はメインスレッドで処理するので、端末には書かず、TTY の中の仕事は入力の量に比例する。
 * エコーは次の tick に、画面の tick の上限（#357）の中で書く。
 */
class KeyboardFloodTest {
    private val limit = Duration.ofSeconds(120)

    private class Desk(val h: Harness) {
        val m = h.machine()
        val screen = ScreenDevice(DisplayDevice.forTier(ScreenTier.PIXEL))
        val keyboard = KeyboardDevice()

        init {
            m.attachConsole(screen, keyboard)
        }

        val tty: Tty = m.lock.withLock { m.consoleTtyLocked() }

        fun press(key: Key, modifiers: Int = KeyModifiers.NONE) = keyboard.input(KeyboardEvent.KeyDown(key, modifiers, false))

        /** 1 tick 進め、この tick に書いたセルが上限と 1 操作（画面全体の1行送り）の分に収まることを確かめる */
        fun tick() {
            h.scheduler.tick()
            val operation = screen.screen.width.toLong() * screen.screen.height + screen.screen.width
            assertTrue(screen.cellsUsedThisTick <= screen.cellsPerTick + operation, "cells ${screen.cellsUsedThisTick}")
        }

        /** TTY の出力と画面の取っておいた分がなくなるまで tick を進める */
        fun settle() = eventually(60_000, "出力が配り終わらない") {
            tick()
            m.lock.withLock { tty.outputAvailable == 0 } && screen.backlogBytes == 0
        }

        /** 確定した行を読み捨てる（読むプロセスの代わり） */
        fun consume() = m.lock.withLock {
            val buf = ByteArray(8192)
            while (tty.read(buf, 0, buf.size, m.wakeSink) is ReadResult.Bytes) Unit
        }

        fun editingLength(): Int = m.lock.withLock { tty.editingLength }

        fun rows(): String {
            val text = screen.screen
            val sb = StringBuilder()
            for (y in 0 until text.height) for (x in 0 until text.width) sb.appendCodePoint(text.getCodePoint(x, y))
            return sb.toString()
        }

        /**
         * 表示デバイスのロックを別のスレッドが持ったまま [keys] 個のキーを [input] で打ち、次の tick を進めて配り終える。
         * 打っている間は端末に書かない（書くなら、ロックを待って戻らない）。TTY の中の仕事（エコーの試行と行の走査）は、
         * キーの数と出力の上限で抑えられる
         */
        fun flood(keys: Int, input: () -> Unit) {
            val before = rows()
            val holding = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holder = Thread {
                screen.display.lock.withLock {
                    holding.countDown()
                    release.await()
                }
            }
            holder.start()
            try {
                holding.awaitOrFail("表示デバイスのロックを持てない")
                val echoed = m.lock.withLock { tty.outputWritten + tty.droppedEchoBytes }
                val examined = m.lock.withLock { tty.lineCharsExamined }
                input()
                assertEquals(before, rows(), "input の間に画面が変わった")
                assertEquals(0, screen.backlogBytes)
                m.lock.withLock {
                    // 出力の上限（超過分を含む）と、長い行の呼び戻し 1 回分と、キーごとの小さな定数
                    val echoLimit = tty.outputCapacity + Tty.ECHO_SLACK_BYTES + 10L * Tty.MAX_LINE_BYTES + 4L * keys
                    val echo = tty.outputWritten + tty.droppedEchoBytes - echoed
                    assertTrue(echo <= echoLimit, "エコー $echo バイト")
                    val scans = tty.lineCharsExamined - examined
                    assertTrue(scans <= 3L * keys + 2L * Tty.MAX_LINE_BYTES, "行の走査 $scans 回")
                }
            } finally {
                release.countDown()
                holder.joinOrFail("表示デバイスのロックを持つスレッドが終わらない")
            }
            tick()
            settle()
        }
    }

    private fun longLines(): Map<String, (Desk) -> Unit> = mapOf(
        "ASCII" to { d -> d.keyboard.input(KeyboardEvent.Paste("a".repeat(Tty.MAX_LINE_BYTES))) },
        "全角" to { d -> d.keyboard.input(KeyboardEvent.Paste("あ".repeat(Tty.MAX_LINE_BYTES / 3))) },
        "制御文字" to { d -> repeat(Tty.MAX_LINE_BYTES) { d.press(Key.A, KeyModifiers.CONTROL) } },
        "タブ" to { d -> d.keyboard.input(KeyboardEvent.Paste("\t".repeat(Tty.MAX_LINE_BYTES))) },
    )

    @Test
    fun `長い行で矢印・Backspace・Enter を1 tick に連打しても、端末に書かず、仕事は入力の量に比例する`() = timeout(limit) {
        for ((name, type) in longLines()) {
            Harness().use { h ->
                val d = Desk(h)
                type(d)
                d.press(Key.ENTER)
                d.settle()
                d.consume()
                assertEquals(1, d.m.lock.withLock { d.tty.historyCount }, name)

                d.flood(2 * 4096) {
                    repeat(4096) {
                        d.press(Key.UP)
                        d.press(Key.DOWN)
                    }
                }
                // 消去が収まらない呼び戻しは飛ばすので、呼び戻した行が残ることがある。打つ前の空の行に戻してから呼び戻す
                d.press(Key.DOWN)
                assertEquals(0, d.editingLength(), name)
                d.settle()

                d.press(Key.UP)
                val length = d.editingLength()
                assertTrue(length > 4000, "$name: 呼び戻せない（$length）")
                d.settle()
                d.flood(4096) { repeat(4096) { d.press(Key.BACKSPACE) } }
                assertEquals(0, d.editingLength(), name)

                d.settle()
                d.press(Key.DOWN)
                d.press(Key.UP)
                assertEquals(length, d.editingLength(), name)
                d.settle()
                d.flood(4096) { repeat(4096) { d.press(Key.ENTER) } }
                assertEquals(0, d.editingLength(), name)

                // 長い行の末尾で、タブを打っては消す（タブの桁を、打つたびに行の長さだけ数え直さない）
                d.settle()
                d.consume()
                d.press(Key.UP)
                d.press(Key.BACKSPACE)
                val shorter = d.editingLength()
                d.settle()
                d.flood(2 * 4096) {
                    repeat(4096) {
                        d.press(Key.TAB)
                        d.press(Key.BACKSPACE)
                    }
                }
                assertEquals(shorter, d.editingLength(), name)
                // 行の端を打ち直しながらでも同じ
                d.flood(4 * 1024) {
                    repeat(1024) {
                        d.press(Key.BACKSPACE)
                        d.keyboard.input(KeyboardEvent.Text("a"))
                        d.press(Key.TAB)
                        d.press(Key.BACKSPACE)
                    }
                }
            }
        }
    }

    @Test
    fun `打ち続けても、毎 tick エコーが画面に出る`() = timeout(limit) {
        Harness().use { h ->
            val d = Desk(h)
            repeat(50) { i ->
                d.keyboard.input(KeyboardEvent.Text("x"))
                d.tick()
                assertEquals("x".repeat(i + 1), d.rows().trimEnd(), "${i + 1} 回目")
            }
        }
    }
}
