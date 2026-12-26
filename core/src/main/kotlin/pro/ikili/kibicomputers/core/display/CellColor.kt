package pro.ikili.kibicomputers.core.display

import org.jetbrains.annotations.ApiStatus

/**
 * 文字のセルの色の語（#1299）と、語とパレットから描く色を求める関数。
 *
 * セルは前景と背景の語を1つずつ持つ。語は `Int` 1つで、上位 2 ビットが種類（[KIND_DEFAULT]・[KIND_INDEXED]・[KIND_RGB]）、
 * 続く 6 ビットが属性、下位 24 ビットが値（番号か `0xRRGGBB`。既定色は 0）。属性は、前景の語に文字の属性
 * （[BOLD]・[FAINT]・[ITALIC]・[UNDERLINE]・[STRIKETHROUGH]）、背景の語に [INVERSE]・[CONCEAL] を持つ。
 *
 * 画面の色数への丸めと、太字の明るい色への繰り上げは、書く側（端末）が済ませて、結果の番号を語に入れる。
 * 描く側は [drawnForeground]・[drawnBackground]・[drawsBackground] だけで色を決める。
 */
@ApiStatus.Internal
public object CellColor {
    /** 属性のない既定色の語（前景なら [Palette.foreground]、背景なら [Palette.background] で描く）。 */
    public const val DEFAULT: Int = 0

    /** 語の種類: 既定色。 */
    public const val KIND_DEFAULT: Int = 0

    /** 語の種類: パレットの番号（0〜255）。 */
    public const val KIND_INDEXED: Int = 1

    /** 語の種類: 24 ビット RGB。 */
    public const val KIND_RGB: Int = 2

    /** 太字（前景の語）。明るい色への繰り上げは書く側が済ませるので、描く色は変えない。 */
    public const val BOLD: Int = 1 shl 24

    /** 薄い（前景の語）。 */
    public const val FAINT: Int = 1 shl 25

    /** 斜体（前景の語）。 */
    public const val ITALIC: Int = 1 shl 26

    /** 下線（前景の語）。 */
    public const val UNDERLINE: Int = 1 shl 27

    /** 取り消し線（前景の語）。 */
    public const val STRIKETHROUGH: Int = 1 shl 28

    /** 反転（背景の語）。描くときに前景と背景の色を入れ替える。 */
    public const val INVERSE: Int = 1 shl 24

    /** 隠す（背景の語）。描くときに前景を背景と同じ色にする。 */
    public const val CONCEAL: Int = 1 shl 25

    private const val KIND_SHIFT = 30
    private const val VALUE_MASK = 0xFFFFFF
    private const val ATTRIBUTE_MASK = 0x3F000000
    private const val INDEX_MASK = 0xFF

    /** パレットの [index]（0〜255）番の語。 */
    @JvmStatic
    public fun indexed(index: Int): Int = (KIND_INDEXED shl KIND_SHIFT) or (index and INDEX_MASK)

    /** RGB（`0xRRGGBB`。上位 8 ビットは捨てる）の語。 */
    @JvmStatic
    public fun rgb(rgb: Int): Int = (KIND_RGB shl KIND_SHIFT) or (rgb and VALUE_MASK)

    /** [word] の種類。 */
    @JvmStatic
    public fun kind(word: Int): Int = word ushr KIND_SHIFT

    /** 同じ意味の語が同じ値になるようにする（使わないビットを落とす。知らない種類は既定色）。 */
    internal fun normalize(word: Int): Int = when (kind(word)) {
        KIND_INDEXED -> (word and VALUE_MASK.inv()) or (word and INDEX_MASK)
        KIND_RGB -> word
        else -> word and ATTRIBUTE_MASK
    }

    /** 前景の語 [foreground] と背景の語 [background] のセルの、文字を描く色（`0xRRGGBB`）。 */
    @JvmStatic
    public fun drawnForeground(foreground: Int, background: Int, palette: Palette): Int = when {
        background and CONCEAL != 0 -> drawnBackground(foreground, background, palette)
        background and INVERSE != 0 -> rgbOf(background, palette, palette.background)
        else -> rgbOf(foreground, palette, palette.foreground)
    }

    /** 前景の語 [foreground] と背景の語 [background] のセルの背景の色（`0xRRGGBB`）。 */
    @JvmStatic
    public fun drawnBackground(foreground: Int, background: Int, palette: Palette): Int =
        if (background and INVERSE != 0) {
            rgbOf(foreground, palette, palette.foreground)
        } else {
            rgbOf(background, palette, palette.background)
        }

    /**
     * 背景の語が [background] のセルの背景を描くか。反転していない既定の背景は描かない（画面の地やピクセル画面が見える）。
     * 色が地と同じでも、番号や RGB で指定した背景は描く。
     */
    @JvmStatic
    public fun drawsBackground(background: Int): Boolean =
        background and INVERSE != 0 || kind(background) != KIND_DEFAULT

    private fun rgbOf(word: Int, palette: Palette, default: Int): Int = when (kind(word)) {
        KIND_INDEXED -> palette.color(word and INDEX_MASK)
        KIND_RGB -> word and VALUE_MASK
        else -> default
    }
}
