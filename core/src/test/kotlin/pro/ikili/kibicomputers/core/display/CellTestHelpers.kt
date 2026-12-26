package pro.ikili.kibicomputers.core.display

/** `(x, y)` のセルの文字を描く色（`0xRRGGBB`。初期値のパレット）。 */
internal fun TextBuffer.drawnForeground(x: Int, y: Int): Int = ScreenCells.foreground(this, x, y, Palette.DEFAULT)

/** `(x, y)` のセルの背景の色（`0xRRGGBB`。初期値のパレット。描かない背景は地の色）。 */
internal fun TextBuffer.drawnBackground(x: Int, y: Int): Int =
    CellColor.drawnBackground(getForeground(x, y), getBackground(x, y), Palette.DEFAULT)

/** セルごとに違う色で埋める。キーフレームが連長で縮まず、生の形（1 セル 7 バイト）になる。予算のテストで大きいキーフレームを作る。 */
internal fun TextBuffer.fillWithDistinctColors() {
    for (y in 0 until height) {
        for (x in 0 until width) set(x, y, 'a'.code + x % 26, CellColor.rgb(y * width + x), CellColor.indexed(x))
    }
}
