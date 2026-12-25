package pro.ikili.kibicomputers.core.display

/**
 * [TextBuffer] の1行。セルの文字・前景色・背景色を持ち、中の配列は外に出さない。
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

    private fun checkWritable() {
        check(!shared) { "shared row must not be written" }
    }
}
