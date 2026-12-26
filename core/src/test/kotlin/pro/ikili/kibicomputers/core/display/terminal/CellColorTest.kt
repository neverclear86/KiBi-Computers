package pro.ikili.kibicomputers.core.display.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.display.CellColor
import pro.ikili.kibicomputers.core.display.Palette
import pro.ikili.kibicomputers.core.display.TextBuffer
import pro.ikili.kibicomputers.core.display.drawnBackground
import pro.ikili.kibicomputers.core.display.drawnForeground

/** 端末がセルに書く色の語（番号・属性・既定色。#1299）と、語から描く色。 */
class CellColorTest {
    private val white = Palette.DEFAULT.foreground
    private val black = Palette.DEFAULT.background

    // 語を使う前の形: 書く時に 0xRRGGBB まで解決する。描く色がこれと変わらないことを確かめるための、別の書き方の実装
    private fun resolvedRgb(spec: Int, mode: ColorMode, fallback: Int): Int = when {
        spec == TerminalColors.DEFAULT -> fallback
        TerminalColors.isRgb(spec) -> when (mode) {
            ColorMode.TRUECOLOR, ColorMode.MONOCHROME -> spec and 0xFFFFFF
            ColorMode.ANSI256 -> TerminalColors.palette(TerminalColors.nearest256(spec and 0xFFFFFF))
            ColorMode.ANSI16 -> TerminalColors.palette(TerminalColors.nearest16(spec and 0xFFFFFF))
        }
        mode == ColorMode.ANSI16 && spec >= 16 -> TerminalColors.palette(TerminalColors.nearest16(TerminalColors.palette(spec)))
        else -> TerminalColors.palette(spec)
    }

    private fun resolved(fg: Int, bg: Int, bold: Boolean, inverse: Boolean, conceal: Boolean, mode: ColorMode): Pair<Int, Int> {
        var f = resolvedRgb(if (bold && fg in 0..7) fg + 8 else fg, mode, white)
        var b = resolvedRgb(bg, mode, black)
        if (inverse) f = b.also { b = f }
        if (mode == ColorMode.MONOCHROME) {
            b = if (TerminalColors.luminance(b) >= 128) white else black
            f = if (b == white) black else white
        }
        if (conceal) f = b
        return f to b
    }

    @Test
    fun `SGR のどの組み合わせでも、描く色は RGB に解決して書く形と同じで、描かない背景は反転していない既定だけ`() {
        val specs = listOf(TerminalColors.DEFAULT) + (0..16) + listOf(21, 52, 196, 208, 231, 232, 244, 255) +
            listOf(0x000000, 0xFFFFFF, 0x123456, 0x0A141E, 0x808080, 0xCD0000, 0x0000EE, 0xE5E5E5, 0x7F7F7F).map { TerminalColors.rgb(it) }
        var combinations = 0
        for (mode in ColorMode.entries) {
            for (fg in specs) {
                for (bg in specs) {
                    for (flags in 0 until 8) {
                        val bold = flags and 1 != 0
                        val inverse = flags and 2 != 0
                        val conceal = flags and 4 != 0
                        val words = TerminalColors.resolve(fg, bg, bold, inverse, conceal, mode)
                        val fgWord = (words ushr 32).toInt()
                        val bgWord = words.toInt()
                        val label = "$mode fg=$fg bg=$bg flags=$flags"
                        val expected = resolved(fg, bg, bold, inverse, conceal, mode)
                        val drawnFg = CellColor.drawnForeground(fgWord, bgWord, Palette.DEFAULT)
                        val drawnBg = CellColor.drawnBackground(fgWord, bgWord, Palette.DEFAULT)
                        assertEquals(expected, drawnFg to drawnBg, label)
                        assertEquals(inverse || bg != TerminalColors.DEFAULT, CellColor.drawsBackground(bgWord), label)
                        combinations++
                    }
                }
            }
        }
        assertEquals(4 * specs.size * specs.size * 8, combinations)
    }

    private fun term(colors: Int) = AnsiTerminal(TextBuffer(8, 2), colors)

    private fun AnsiTerminal.fg(x: Int): Int = buffer.getForeground(x, 0)

    private fun AnsiTerminal.bg(x: Int): Int = buffer.getBackground(x, 0)

    @Test
    fun `色の番号と RGB と既定色を区別して残し、丸めた結果は番号で入れる`() {
        val t = term(256)
        t.write("a\u001b[31;48;5;200mb\u001b[38;2;10;20;30mc")
        assertEquals(CellColor.DEFAULT to CellColor.DEFAULT, t.fg(0) to t.bg(0))
        assertEquals(CellColor.indexed(1) to CellColor.indexed(200), t.fg(1) to t.bg(1))
        assertEquals(CellColor.indexed(TerminalColors.nearest256(0x0A141E)), t.fg(2))
        val rgb = term(1 shl 24)
        rgb.write("\u001b[38;2;10;20;30ma")
        assertEquals(CellColor.rgb(0x0A141E), rgb.fg(0))
    }

    @Test
    fun `属性を前景と背景の語に残し、解除で落とす`() {
        val t = term(256)
        t.write("\u001b[1;2;3;4;9ma\u001b[22mb\u001b[23mc\u001b[24md\u001b[29me\u001b[7;8mf\u001b[27mg\u001b[28mh")
        val all = CellColor.BOLD or CellColor.FAINT or CellColor.ITALIC or CellColor.UNDERLINE or CellColor.STRIKETHROUGH
        val afterNormal = CellColor.ITALIC or CellColor.UNDERLINE or CellColor.STRIKETHROUGH
        assertEquals(
            listOf(all, afterNormal, CellColor.UNDERLINE or CellColor.STRIKETHROUGH, CellColor.STRIKETHROUGH, 0),
            (0..4).map { t.fg(it) },
        )
        assertEquals(listOf(CellColor.INVERSE or CellColor.CONCEAL, CellColor.CONCEAL, 0), (5..7).map { t.bg(it) })
    }

    @Test
    fun `下線の形と下線の色のパラメーターは、ほかの属性として読まない`() {
        val t = term(256)
        t.write("\u001b[31;4:3ma\u001b[4:0mb\u001b[58;5;1mc\u001b[58;2;1;2;3md\u001b[58:5:4me")
        val red = CellColor.indexed(1)
        assertEquals(listOf(red or CellColor.UNDERLINE, red, red, red, red), (0..4).map { t.fg(it) })
    }

    @Test
    fun `消した場所と保存したカーソルの属性`() {
        val t = term(16)
        t.write("\u001b[1;4;7;31;44m\u001b[2J")
        // 消したセルは、反転を除いた色で、文字の属性を持たない
        assertEquals(CellColor.indexed(9) to CellColor.indexed(4), t.fg(0) to t.bg(0))
        t.write("\u001b7\u001b[0m\u001b8x")
        assertEquals(CellColor.indexed(9) or CellColor.BOLD or CellColor.UNDERLINE, t.fg(0))
        assertEquals(CellColor.indexed(4) or CellColor.INVERSE, t.bg(0))
    }

    @Test
    fun `指定した黒の背景は描き、既定の背景は描かない`() {
        for (colors in listOf(2, 16, 256, 1 shl 24)) {
            val t = term(colors)
            t.write("a\u001b[40mb\u001b[48;2;0;0;0mc\u001b[49md")
            assertFalse(CellColor.drawsBackground(t.bg(0)), "$colors")
            assertTrue(CellColor.drawsBackground(t.bg(1)), "$colors")
            assertTrue(CellColor.drawsBackground(t.bg(2)), "$colors")
            assertFalse(CellColor.drawsBackground(t.bg(3)), "$colors")
            assertEquals(black, t.buffer.drawnBackground(1, 0), "$colors")
            assertEquals(white, t.buffer.drawnForeground(1, 0), "$colors")
        }
    }
}
