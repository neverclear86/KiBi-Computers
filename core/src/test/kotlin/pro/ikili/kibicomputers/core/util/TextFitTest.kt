package pro.ikili.kibicomputers.core.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

/** GUI の欄に収める文（#1443。根 21）: 欄からはみ出さず、切ったら必ず分かる。 */
class TextFitTest {
    /** ASCII は幅 1、ほかは幅 2 の、仮のフォント */
    private fun width(text: String): Int = text.codePoints().map { if (it < 0x80) 1 else 2 }.sum()

    private fun fit(text: String, rows: Int, maxWidth: Int): FittedText = TextFit.fit(text, rows, maxWidth, ::width)

    @Test
    fun keepsTextThatFits() {
        val fitted = fit("Error: missing CPU", 2, 30)
        assertEquals(listOf("Error: missing CPU"), fitted.lines)
        assertFalse(fitted.truncated)
    }

    @Test
    fun wrapsAtSpaces() {
        val fitted = fit("Error: missing CPU, Memory, Disk, EEPROM", 2, 27)
        assertEquals(listOf("Error: missing CPU, Memory,", "Disk, EEPROM"), fitted.lines)
        assertFalse(fitted.truncated)
    }

    @Test
    fun marksTheLastRowWhenTheRestDoesNotFit() {
        val fitted = fit("Error: missing CPU, Memory, Disk, EEPROM", 2, 19)
        assertEquals(listOf("Error: missing CPU,", "Memory, Disk, EE..."), fitted.lines)
        assertTrue(fitted.truncated)
    }

    @Test
    fun cutsInsideTheOnlyRow() {
        val fitted = fit("Cold boot: saved state unreadable", 1, 16)
        assertEquals(listOf("Cold boot: sa..."), fitted.lines)
        assertTrue(fitted.truncated)
    }

    /** 語の長さ・全角・サロゲートペア・行の数・幅を混ぜて、文が黙って消えないことを確かめる */
    @Test
    fun neverDropsTextSilently() {
        val words = listOf("CPU,", "Memory,", "a", "/sbin/init", "メモリ,", "起動できるディスクがない", "𠮷野家", "x".repeat(25))
        val random = Random(1443)
        var whole = 0
        var cut = 0
        var wrapped = 0
        repeat(4000) {
            val text = List(random.nextInt(1, 8)) { words.random(random) }.joinToString(" ")
            val rows = random.nextInt(1, 4)
            val maxWidth = random.nextInt(5, 40)
            val fitted = fit(text, rows, maxWidth)
            val case = "text=$text rows=$rows maxWidth=$maxWidth lines=${fitted.lines}"

            assertTrue(fitted.lines.size in 1..rows, case)
            assertTrue(fitted.lines.all { width(it) <= maxWidth }, case)
            // 行は元の文の先頭から順に並ぶ。間で抜けるのは折り返しの空白だけ
            var rest = text
            fitted.lines.forEachIndexed { i, line ->
                val shown = if (fitted.truncated && i == fitted.lines.lastIndex) line.removeSuffix(TextFit.ELLIPSIS) else line
                rest = rest.trimStart()
                assertTrue(rest.startsWith(shown), case)
                rest = rest.substring(shown.length)
            }
            // 残りがあるのは、「...」を付けたときだけ
            assertEquals(fitted.truncated, rest.isNotBlank(), case)
            assertEquals(fitted.truncated, fitted.lines.last().endsWith(TextFit.ELLIPSIS), case)
            if (fitted.truncated) cut++ else whole++
            if (fitted.lines.size > 1) wrapped++
        }
        // 作った入力が片方に寄っていないこと
        assertTrue(whole > 500 && cut > 500 && wrapped > 500, "whole=$whole cut=$cut wrapped=$wrapped")
    }
}
