package pro.ikili.kibicomputers.core.display

/**
 * [TextBuffer] の1行。セルの文字と、前景・背景の色の語（[CellColor]）を持ち、中の配列は外に出さない。
 *
 * 写し（[TextBuffer.copyOf]）は行の参照だけを写し、[share] で行に共有の印を付ける。共有の行は書き換えられないので、
 * 書く側は [writable] が返す行に書く。一度共有した行は、相手が捨てられても共有のまま（次に書くときに1回だけ複製する）。
 * 共有した行の中身はもう変わらないので、写しは別のスレッドから読んでよい。
 */
internal class TextRow private constructor(
    private val codePoints: IntArray,
    private val foregrounds: IntArray,
    private val backgrounds: IntArray,
) {
    /** 幅 [width] の、すべてのセルが同じ内容の行。 */
    constructor(width: Int, codePoint: Int, foreground: Int, background: Int) :
        this(IntArray(width), IntArray(width), IntArray(width)) {
        fill(0, width, codePoint, foreground, background)
    }

    var shared: Boolean = false
        private set

    fun codePoint(x: Int): Int = codePoints[x]

    fun foreground(x: Int): Int = foregrounds[x]

    fun background(x: Int): Int = backgrounds[x]

    /** 共有の印を付けて、この行を返す。 */
    fun share(): TextRow {
        shared = true
        return this
    }

    /** 書き換えてよい行。共有していなければこの行、していれば同じ中身の新しい行。 */
    fun writable(): TextRow =
        if (shared) TextRow(codePoints.copyOf(), foregrounds.copyOf(), backgrounds.copyOf()) else this

    fun set(x: Int, codePoint: Int, foreground: Int, background: Int) {
        checkWritable()
        codePoints[x] = codePoint
        foregrounds[x] = foreground
        backgrounds[x] = background
    }

    /** 列 [from] から [to] の手前までを同じ内容にする。 */
    fun fill(from: Int, to: Int, codePoint: Int, foreground: Int, background: Int) {
        checkWritable()
        codePoints.fill(codePoint, from, to)
        foregrounds.fill(foreground, from, to)
        backgrounds.fill(background, from, to)
    }

    /** [source] の列 [sourceX] から [length] セルを、列 [x] に写す。[source] がこの行で重なっていても、写す前の内容が写る。 */
    fun copyFrom(source: TextRow, sourceX: Int, x: Int, length: Int) {
        checkWritable()
        System.arraycopy(source.codePoints, sourceX, codePoints, x, length)
        System.arraycopy(source.foregrounds, sourceX, foregrounds, x, length)
        System.arraycopy(source.backgrounds, sourceX, backgrounds, x, length)
    }

    fun contentEquals(other: TextRow): Boolean = this === other ||
        codePoints.contentEquals(other.codePoints) &&
        foregrounds.contentEquals(other.foregrounds) &&
        backgrounds.contentEquals(other.backgrounds)

    /** 各セルの文字・前景の語・背景の語を、左から順に書く（キーフレームの生の形）。 */
    fun writeCells(out: SyncWriter) {
        for (x in codePoints.indices) {
            out.uint(codePoints[x])
            out.color(foregrounds[x])
            out.color(backgrounds[x])
        }
    }

    /**
     * この行を連長の形で書き、[writeCells] で書いたときのバイト数を返す。
     *
     * 形は「前景と背景の語が同じセルが続く長さ・前景の語・背景の語・文字の並び」の繰り返し。文字はコードポイントに 1 を足して書き、
     * 0 は「直前の文字をあと n 回」（n が続く）。
     */
    fun writeRuns(out: SyncWriter): Int {
        var rawSize = 0
        var x = 0
        while (x < codePoints.size) {
            val foreground = foregrounds[x]
            val background = backgrounds[x]
            var end = x + 1
            while (end < codePoints.size && foregrounds[end] == foreground && backgrounds[end] == background) end++
            out.uint(end - x)
            val colorsAt = out.size
            out.color(foreground)
            out.color(background)
            rawSize += (out.size - colorsAt) * (end - x)
            while (x < end) {
                val codePoint = codePoints[x]
                var next = x + 1
                while (next < end && codePoints[next] == codePoint) next++
                val repeats = next - x - 1
                val literalAt = out.size
                out.uint(codePoint + 1)
                // 生の形の文字のバイト数（コードポイント。1 を足した形とは、7 ビットの境目の値でだけ長さが違う）
                rawSize += uintSize(codePoint) * (repeats + 1)
                val literalSize = out.size - literalAt
                if (repeats * literalSize > REPEAT_MIN_BYTES) {
                    out.uint(REPEAT)
                    out.uint(repeats)
                } else {
                    repeat(repeats) { out.uint(codePoint + 1) }
                }
                x = next
            }
        }
        return rawSize
    }

    private fun checkWritable() {
        check(!shared) { "shared row must not be written" }
    }

    companion object {
        private const val REPEAT = 0

        // 繰り返しの印（1 バイト）と回数（1 バイト以上）より、文字を並べる方が小さいか同じなら、並べる
        private const val REPEAT_MIN_BYTES = 2

        private fun uintSize(value: Int): Int = (32 - Integer.numberOfLeadingZeros(value or 1) + 6) / 7

        /** [writeCells] で書いた幅 [width] の行を読む。 */
        fun readCells(input: SyncReader, width: Int): TextRow {
            val row = TextRow(width, 0, CellColor.DEFAULT, CellColor.DEFAULT)
            for (x in 0 until width) row.set(x, readCodePoint(input.uint()), input.color(), input.color())
            return row
        }

        /**
         * [writeRuns] で書いた幅 [width] の行を読む。
         *
         * @throws IllegalArgumentException 長さの合計が [width] に合わないなど、データが壊れているとき
         */
        fun readRuns(input: SyncReader, width: Int): TextRow {
            val row = TextRow(width, 0, CellColor.DEFAULT, CellColor.DEFAULT)
            var x = 0
            while (x < width) {
                val length = input.count(width - x)
                require(length > 0) { "empty run" }
                val foreground = input.color()
                val background = input.color()
                val end = x + length
                var previous = -1
                while (x < end) {
                    val value = input.uint()
                    if (value == REPEAT) {
                        require(previous >= 0) { "nothing to repeat" }
                        val repeats = input.count(end - x)
                        require(repeats > 0) { "empty repeat" }
                        row.fill(x, x + repeats, previous, foreground, background)
                        x += repeats
                    } else {
                        previous = readCodePoint(value - 1)
                        row.set(x++, previous, foreground, background)
                    }
                }
            }
            return row
        }

        private fun readCodePoint(codePoint: Int): Int {
            require(Character.isValidCodePoint(codePoint)) { "invalid code point: $codePoint" }
            return codePoint
        }
    }
}
