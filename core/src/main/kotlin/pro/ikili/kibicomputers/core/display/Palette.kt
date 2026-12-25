package pro.ikili.kibicomputers.core.display

import org.jetbrains.annotations.ApiStatus

/**
 * 画面のパレット（#1299）。番号の色と既定色を RGB にする。表示デバイス（[DisplayDevice]）が1つ持つ。
 *
 * 今は初期値（[DEFAULT]。xterm と同じ）のまま変えない。書き換える口は GPU・ピクセル画面の API（#137・#141）で決める。
 *
 * @property foreground 既定の前景色（`0xRRGGBB`）
 * @property background 既定の背景色（`0xRRGGBB`）
 */
@ApiStatus.Internal
public class Palette private constructor(
    private val colors: IntArray,
    public val foreground: Int,
    public val background: Int,
) {
    /**
     * [index]（0〜255）番の色（`0xRRGGBB`）。0〜15 は基本の 16 色、16〜231 は 6x6x6 の色の立方体、232〜255 は 24 段の灰色。
     */
    public fun color(index: Int): Int = colors[index]

    public companion object {
        private const val SIZE = 256

        /**
         * 基本の 16 色（xterm の既定に近い値。仮の値）。0〜7 が普通の色、8〜15 が明るい色。
         * 既定の前景色（白）・背景色（黒）は 15 番・0 番と同じ値。
         */
        private val ANSI16 = intArrayOf(
            0x000000, 0xCD0000, 0x00CD00, 0xCDCD00, 0x0000EE, 0xCD00CD, 0x00CDCD, 0xE5E5E5,
            0x7F7F7F, 0xFF0000, 0x00FF00, 0xFFFF00, 0x5C5CFF, 0xFF00FF, 0x00FFFF, 0xFFFFFF,
        )

        /** 6x6x6 の色の立方体の、各軸の段の値（xterm と同じ）。 */
        internal val CUBE_LEVELS: IntArray = intArrayOf(0, 95, 135, 175, 215, 255)

        /** 初期値のパレット。 */
        @JvmField
        public val DEFAULT: Palette = Palette(initialColors(), 0xFFFFFF, 0x000000)

        // コンストラクターの引数の中で配列を作ると、壊れたバイトコードになる（VerifyError）ので、関数に分ける
        private fun initialColors(): IntArray = IntArray(SIZE) { initialColor(it) }

        private fun initialColor(index: Int): Int = when {
            index < 16 -> ANSI16[index]
            index < 232 -> {
                val i = index - 16
                (CUBE_LEVELS[i / 36] shl 16) or (CUBE_LEVELS[i / 6 % 6] shl 8) or CUBE_LEVELS[i % 6]
            }
            else -> {
                val v = 8 + (index - 232) * 10
                (v shl 16) or (v shl 8) or v
            }
        }
    }
}
