package pro.ikili.kibicomputers.core.display.terminal

import pro.ikili.kibicomputers.core.display.CellColor
import pro.ikili.kibicomputers.core.display.Palette

/**
 * 端末の色の扱い（#61）。SGR で指定された色（既定・パレットの番号・24 ビット RGB）を、画面の色数に合わせて丸めて、
 * セルに書く色の語（[CellColor]。#1299）にする。丸めの比べには初期値のパレット（[Palette.DEFAULT]）を使う。
 * 計算は整数だけで行い、同じ入力ならどこでも同じ結果になる。
 *
 * 色の指定（spec）は1つの `Int` で持つ: [DEFAULT]（-1）、パレットの番号（0〜255）、[rgb] で作った RGB。
 */
internal object TerminalColors {
    /** 既定の色（前景なら [Palette.foreground]、背景なら [Palette.background]）。 */
    const val DEFAULT: Int = -1

    private const val RGB_FLAG = 0x1000000
    private const val RGB_MASK = 0xFFFFFF
    private const val BASIC_COLORS = 16

    // 単色で書く白と黒の番号
    private const val WHITE_INDEX = 15
    private const val BLACK_INDEX = 0

    /** 24 ビット RGB の指定を作る。 */
    fun rgb(rgb: Int): Int = RGB_FLAG or (rgb and RGB_MASK)

    /** [spec] が RGB の指定か。 */
    fun isRgb(spec: Int): Boolean = spec >= RGB_FLAG

    /** パレットの [index]（0〜255）番の色。 */
    fun palette(index: Int): Int = Palette.DEFAULT.color(index)

    /** [rgb] にいちばん近い基本の 16 色の番号。同じ近さなら番号の小さい方。 */
    fun nearest16(rgb: Int): Int {
        var best = 0
        var bestDistance = Long.MAX_VALUE
        for (i in 0 until BASIC_COLORS) {
            val d = distance(rgb, palette(i))
            if (d < bestDistance) {
                best = i
                bestDistance = d
            }
        }
        return best
    }

    /** [rgb] にいちばん近い 256 色のパレットの番号（16〜255 から選ぶ。0〜15 は端末ごとに色が違うので使わない）。 */
    fun nearest256(rgb: Int): Int {
        val r = rgb shr 16 and 0xFF
        val g = rgb shr 8 and 0xFF
        val b = rgb and 0xFF
        val cube = 16 + 36 * nearestLevel(r) + 6 * nearestLevel(g) + nearestLevel(b)
        // 灰色の段は 8, 18, ..., 238
        val avg = (r + g + b) / 3
        val grayStep = ((avg - 8 + 5) / 10).coerceIn(0, 23)
        val gray = 232 + grayStep
        return if (distance(rgb, palette(gray)) < distance(rgb, palette(cube))) gray else cube
    }

    private fun nearestLevel(v: Int): Int {
        var best = 0
        val levels = Palette.CUBE_LEVELS
        for (i in 1 until levels.size) {
            if (Math.abs(levels[i] - v) < Math.abs(levels[best] - v)) best = i
        }
        return best
    }

    // 人の目の感じ方に寄せた重み付きの距離（緑を重く、青を軽く）
    private fun distance(a: Int, b: Int): Long {
        val dr = (a shr 16 and 0xFF) - (b shr 16 and 0xFF)
        val dg = (a shr 8 and 0xFF) - (b shr 8 and 0xFF)
        val db = (a and 0xFF) - (b and 0xFF)
        return 2L * dr * dr + 4L * dg * dg + 3L * db * db
    }

    /** 明るさ（0〜255）。ITU-R BT.601 の重み。 */
    fun luminance(rgb: Int): Int = ((rgb shr 16 and 0xFF) * 299 + (rgb shr 8 and 0xFF) * 587 + (rgb and 0xFF) * 114) / 1000

    /**
     * 色の指定 [spec] を、色の出し方 [mode] で丸めた色の語にする。[ColorMode.MONOCHROME] では丸めない
     * （白黒への丸めは前景と背景の組で [resolve] が行う）。
     */
    fun toWord(spec: Int, mode: ColorMode): Int = when {
        spec == DEFAULT -> CellColor.DEFAULT
        isRgb(spec) -> {
            val v = spec and RGB_MASK
            when (mode) {
                ColorMode.TRUECOLOR, ColorMode.MONOCHROME -> CellColor.rgb(v)
                ColorMode.ANSI256 -> CellColor.indexed(nearest256(v))
                ColorMode.ANSI16 -> CellColor.indexed(nearest16(v))
            }
        }
        mode == ColorMode.ANSI16 && spec >= BASIC_COLORS -> CellColor.indexed(nearest16(palette(spec)))
        else -> CellColor.indexed(spec)
    }

    /**
     * 前景色・背景色の指定と属性から、セルに書く色の語を求める。結果は `前景の語 shl 32 or 背景の語`。
     *
     * - [bold] で前景が 0〜7 番なら、明るい色（8〜15 番）の番号にする
     * - [inverse]・[conceal] は背景の語の属性に残し、色の入れ替えは描くときに行う（[CellColor.drawnForeground]）
     * - 単色では、ここで反転と隠しを済ませる。背景を明るさで白か黒にし、前景をその反対にする（文字がいつも読めるように）。
     *   反転していない既定の背景は、既定のままにする
     *
     * 前景の文字の属性（太字・下線など）は、呼ぶ側が前景の語に足す。
     */
    fun resolve(fg: Int, bg: Int, bold: Boolean, inverse: Boolean, conceal: Boolean, mode: ColorMode): Long {
        val fgSpec = if (bold && fg in 0..7) fg + 8 else fg
        if (mode == ColorMode.MONOCHROME) return resolveMonochrome(fgSpec, bg, inverse, conceal)
        var background = toWord(bg, mode)
        if (inverse) background = background or CellColor.INVERSE
        if (conceal) background = background or CellColor.CONCEAL
        return pack(toWord(fgSpec, mode), background)
    }

    private fun resolveMonochrome(fg: Int, bg: Int, inverse: Boolean, conceal: Boolean): Long {
        // 丸めていない語を作り、描くときと同じ関数で背景の色を求めて、明るさで白か黒にする
        var source = toWord(bg, ColorMode.MONOCHROME)
        if (inverse) source = source or CellColor.INVERSE
        val drawn = CellColor.drawnBackground(toWord(fg, ColorMode.MONOCHROME), source, Palette.DEFAULT)
        val whiteBackground = luminance(drawn) >= 128
        val background = if (CellColor.drawsBackground(source)) {
            CellColor.indexed(if (whiteBackground) WHITE_INDEX else BLACK_INDEX)
        } else {
            CellColor.DEFAULT
        }
        val whiteForeground = whiteBackground == conceal
        val foreground = if (fg == DEFAULT && whiteForeground) {
            CellColor.DEFAULT
        } else {
            CellColor.indexed(if (whiteForeground) WHITE_INDEX else BLACK_INDEX)
        }
        return pack(foreground, background)
    }

    private fun pack(foreground: Int, background: Int): Long =
        (foreground.toLong() shl 32) or (background.toLong() and 0xFFFFFFFFL)
}

/** 画面の色の出し方。画面（と GPU）の色数から決まる。 */
internal enum class ColorMode {
    /** 白と黒の2色。 */
    MONOCHROME,

    /** 基本の 16 色。 */
    ANSI16,

    /** 256 色のパレット。 */
    ANSI256,

    /** 24 ビット RGB をそのまま。 */
    TRUECOLOR,
    ;

    companion object {
        /** 色数 [maxColors] の画面の出し方。2 以下は単色、16〜255 は 16 色、256 は 256 色、それより多ければ RGB。 */
        fun forColors(maxColors: Int): ColorMode = when {
            maxColors > 256 -> TRUECOLOR
            maxColors >= 256 -> ANSI256
            maxColors >= 16 -> ANSI16
            else -> MONOCHROME
        }
    }
}
