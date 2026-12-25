package pro.ikili.kibicomputers.core.display

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.random.Random

/** 文字画面のキーフレーム（行ごとの連長と生の形。#1299）の往復と、壊れたデータの扱い。 */
class TextSnapshotTest {
    private fun encode(buffer: TextBuffer): ByteArray {
        val out = SyncWriter()
        buffer.writeSnapshot(out)
        return out.toByteArray()
    }

    private fun decode(bytes: ByteArray): TextBuffer {
        val buffer = TextBuffer(1, 1)
        val input = SyncReader(bytes)
        buffer.readSnapshot(input)
        require(!input.hasMore) { "trailing data" }
        return buffer
    }

    private fun uintSize(value: Int): Int = SyncWriter().also { it.uint(value) }.size

    private fun colorSize(word: Int): Int = SyncWriter().also { it.color(word) }.size

    private fun cellSize(b: TextBuffer, x: Int, y: Int): Int =
        uintSize(b.getCodePoint(x, y)) + colorSize(b.getForeground(x, y)) + colorSize(b.getBackground(x, y))

    // 生の形で書いたときの、行の部分のバイト数
    private fun rawRowsSize(b: TextBuffer): Int = (0 until b.height).sumOf { y -> (0 until b.width).sumOf { x -> cellSize(b, x, y) } }

    // 大きさ（各 1 バイト。127 まで）の次の、形の番号
    private fun formOf(bytes: ByteArray): Int = bytes[2].toInt()

    private fun Random.word(): Int {
        val color = when (nextInt(3)) {
            0 -> CellColor.DEFAULT
            1 -> CellColor.indexed(nextInt(256))
            else -> CellColor.rgb(nextInt())
        }
        return if (nextInt(3) == 0) color or (nextInt(64) shl 24) else color
    }

    // 連長の区切りのいろいろ（長い空白、同じ文字の繰り返し、色の違う1セル、全角、コードポイントの両端）を混ぜた画面
    private fun random(rnd: Random): TextBuffer {
        val b = TextBuffer(rnd.nextInt(1, 41), rnd.nextInt(1, 9))
        // 色の変わりやすさ。0 はセルごとに違う色（生の形になる側）
        val style = rnd.nextInt(4)
        val codePoints = intArrayOf(' '.code, 'a'.code, 'あ'.code, 0, 126, 127, 128, 0x3FFF, 0x10FFFF, 0x1F600)
        for (y in 0 until b.height) {
            var x = 0
            var fg = rnd.word()
            var bg = rnd.word()
            while (x < b.width) {
                if (style == 0 || rnd.nextInt(style * 3) == 0) {
                    fg = rnd.word()
                    bg = rnd.word()
                }
                val length = if (style == 0) 1 else rnd.nextInt(1, 12)
                val codePoint = if (style == 0) 'a'.code + rnd.nextInt(26) else codePoints[rnd.nextInt(codePoints.size)]
                b.fill(x, y, length, 1, codePoint, fg, bg)
                x += length
            }
        }
        b.setCursor(rnd.nextInt(45), rnd.nextInt(10), rnd.nextBoolean())
        return b
    }

    @Test
    fun `乱数の画面の往復が一致し、生の形より大きくならない`() {
        val rnd = Random(1299)
        val counts = HashMap<String, Int>()
        fun count(name: String) {
            counts[name] = (counts[name] ?: 0) + 1
        }
        repeat(3000) { i ->
            val b = random(rnd)
            val bytes = encode(b)
            val read = decode(bytes)
            assertTrue(read.contentEquals(b), "case $i")
            assertEquals(Triple(b.cursorX, b.cursorY, b.cursorVisible), Triple(read.cursorX, read.cursorY, read.cursorVisible), "case $i")
            val rows = bytes.size - 3 - uintSize(b.cursorX) - uintSize(b.cursorY) - 1
            assertTrue(rows <= rawRowsSize(b), "case $i: $rows > ${rawRowsSize(b)}")
            count(if (formOf(bytes) == TextBuffer.SNAPSHOT_RUNS) "runs" else "cells")
            if (formOf(bytes) == TextBuffer.SNAPSHOT_RUNS && b.width >= 4) {
                val repeated = (0 until b.width - 3).any { x -> (1..3).all { b.getCodePoint(x + it, 0) == b.getCodePoint(x, 0) } }
                if (repeated) count("repeat")
            }
        }
        // どちらの形も、繰り返しの印も、動かないまま通らないようにする
        for (name in listOf("runs", "cells", "repeat")) {
            assertTrue((counts[name] ?: 0) >= 100, "$name ran only ${counts[name]} times: $counts")
        }
    }

    @Test
    fun `全セルが別の色の画面は生の形にする`() {
        val b = TextBuffer(20, 3)
        for (y in 0 until 3) for (x in 0 until 20) b.set(x, y, 'a'.code + x, CellColor.rgb(y * 100 + x), CellColor.indexed(x))
        val bytes = encode(b)
        assertEquals(TextBuffer.SNAPSHOT_CELLS, formOf(bytes))
        assertTrue(decode(bytes).contentEquals(b))
    }

    @Test
    fun `空白だけの画面は1行が数バイトになり、全角の画面も往復する`() {
        val blank = TextBuffer(100, 50)
        assertTrue(encode(blank).size < 100 * 50 / 10)
        assertTrue(decode(encode(blank)).contentEquals(blank))
        val wide = TextBuffer(100, 3)
        for (y in 0 until 3) wide.write(0, y, "漢字かな交じりの行。".repeat(5), CellColor.indexed(2), CellColor.DEFAULT)
        assertEquals(TextBuffer.SNAPSHOT_RUNS, formOf(encode(wide)))
        assertTrue(decode(encode(wide)).contentEquals(wide))
    }

    // 幅 4・高さ 1 の連長の形。rows は行の中身
    private fun runs(vararg rows: Int): ByteArray =
        intArrayOf(4, 1, TextBuffer.SNAPSHOT_RUNS, *rows, 0, 0, 0).map { it.toByte() }.toByteArray()

    @Test
    fun `長さの合計がセルの数と合わないなど、壊れた連長は例外`() {
        val a = 'a'.code + 1
        // 正しい形（長さ 4、既定の色、a と、あと 3 回）
        assertEquals('a'.code, decode(runs(4, 0, 0, a, 0, 3)).getCodePoint(3, 0))
        val broken = mapOf(
            "長さ 0 の連なり" to runs(0, 0, 0),
            "幅より長い連なり" to runs(5, 0, 0, a, 0, 4),
            "合計が幅より短い" to runs(2, 0, 0, a, a),
            "合計が幅より長い" to runs(2, 0, 0, a, a, 3, 0, 0, a, 0, 2),
            "直前の文字のない繰り返し" to runs(4, 0, 0, 0, 3, a),
            "0 回の繰り返し" to runs(4, 0, 0, a, 0, 0, a, a, a),
            "連なりより長い繰り返し" to runs(4, 0, 0, a, 0, 4),
            "コードポイントでない値" to runs(4, 0, 0, 0xFF, 0xFF, 0x7F, a, a, a),
            "知らない色の種類" to runs(4, 0xC0, 0, a, 0, 3),
            "知らない形" to byteArrayOf(4, 1, 9, 0, 0, 0),
            "大きすぎる画面" to byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 1, 1, TextBuffer.SNAPSHOT_RUNS.toByte(), 0, 0, 0, 0),
        )
        for ((name, bytes) in broken) {
            assertThrows<IllegalArgumentException>(name) { decode(bytes) }
        }
    }

    @Test
    fun `どこで切れたキーフレームも例外になる`() {
        val rnd = Random(12990)
        repeat(100) {
            val bytes = encode(random(rnd))
            for (length in bytes.indices) {
                assertThrows<IllegalArgumentException>("case $it length $length") { decode(bytes.copyOf(length)) }
            }
        }
    }

    // 見はじめた人に送るバイト数
    private fun keyframeBytes(buffer: TextBuffer): Int =
        ScreenSyncSender(buffer).flush(hasWatchers = false, hasNewWatchers = true).forNewWatchers.sumOf { it.size }

    @Test
    fun `大きさの上限は、いちばん長いセルとカーソルの画面も超えない`() {
        val b = TextBuffer(160, 50)
        for (y in 0 until 50) {
            for (x in 0 until 160) b.set(x, y, Character.MAX_CODE_POINT, CellColor.rgb(y * 160 + x), CellColor.rgb(x))
        }
        b.setCursor(Int.MAX_VALUE, Int.MAX_VALUE, true)
        val size = encode(b).size
        // すべてのセルが上限の長さ。余るのは、幅と高さが 5 バイトに満たない分だけ
        assertEquals(b.maxSnapshotSize - (5 - uintSize(160)) - (5 - uintSize(50)), size)

        // 予算の確かめに使う値は、ピクセル画面の有無と分割の数を含めて、実際に送る量以上
        for (pixels in listOf(null, PixelBuffer(32, 16))) {
            val sender = ScreenSyncSender(b, maxFragmentSize = 1000)
            sender.pixels = pixels
            val expected = sender.keyframeBytes
            val sent = sender.flush(hasWatchers = false, hasNewWatchers = true).forNewWatchers.sumOf { it.size }
            assertTrue(sent <= expected, "$sent > $expected (pixels=${pixels != null})")
        }
    }

    @Test
    fun `乱数の画面も大きさの上限を超えない`() {
        val rnd = Random(12991)
        repeat(1000) { i ->
            val b = random(rnd)
            val size = encode(b).size
            assertTrue(size <= b.maxSnapshotSize, "case $i: $size > ${b.maxSnapshotSize}")
        }
    }

    @Test
    fun `プロンプトだけの 160x50 は 1 KB 未満で、ls の並ぶ画面は 5 KB 未満`() {
        val prompt = DisplayDevice.forTier(ScreenTier.PIXEL)
        prompt.writeNotice("\u001b[1;32mroot@kibi\u001b[0m:\u001b[1;34m/home\u001b[0m$ ")
        val promptBytes = keyframeBytes(prompt.text)
        assertTrue(promptBytes < 1024, "prompt: $promptBytes")

        val ls = DisplayDevice.forTier(ScreenTier.PIXEL)
        repeat(60) { line ->
            ls.writeNotice("\u001b[1;34mbin\u001b[0m  \u001b[1;34metc\u001b[0m  notes-$line.txt  \u001b[1;32mrun.wasm\u001b[0m  readme.md")
        }
        val lsBytes = keyframeBytes(ls.text)
        assertTrue(lsBytes < 5 * 1024, "ls: $lsBytes")
    }
}
