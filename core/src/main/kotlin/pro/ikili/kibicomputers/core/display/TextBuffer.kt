package pro.ikili.kibicomputers.core.display

import org.jetbrains.annotations.ApiStatus
import kotlin.math.abs

/**
 * 文字画面のバッファ。幅 [width]・高さ [height] の文字セルを持つ。
 *
 * 1つのセルは、文字（Unicode のコードポイント）と、前景・背景の色の語（[CellColor]。色の番号・RGB・既定色と属性。#1299）からなる。
 * 書き込む関数の `foreground`・`background` は色の語で、読む関数も色の語を返す。画面のティアに応じた色の丸め
 * （単色・色数の制限）はこのバッファではせず、書き込む側（ANSI の解釈など）が行う。描く色は [CellColor] の関数で求める。
 *
 * 1セルに1コードポイントを置く。全角文字を2セルで扱うかどうかは、書き込む側とフォント（#139）で決める。
 *
 * 中身は行の並びで持つ（#1298）。[scroll] は行の順を回すだけ、[copyOf] は行の参照を写すだけで、写した後に書いた行だけを
 * 複製する。[fill]・[copy]・[scroll]・[write]・[resize] は触ったセルの数を返し、書く側の重さ（燃料・1 tick の上限）は
 * この数で数える。
 *
 * 座標は左上が `(0, 0)`。1セルを読む関数は画面の外を指すと例外を投げ、書き込む関数は
 * 画面の内側だけに切り取って書く（画面からはみ出す描画をそのまま渡せるように）。
 * 描画は整数演算だけで行い、同じ操作を同じ順に行えばどこでも同じ内容になる。
 *
 * スレッドセーフではない。
 */
@ApiStatus.Internal
public class TextBuffer private constructor(
    // 行の入れ物。上からの順は order が持つ。共有している行（TextRow.shared）は writable を通して書く
    private var rows: Array<TextRow>,
    width: Int,
    height: Int,
) {
    // 上から y 番目の行が rows のどこにあるか。スクロールはこの番号だけを寄せる
    // （行の参照を寄せると、GC の書き込みの後処理が行の数だけかかる。#1298 の測定）
    private var order = IntArray(rows.size) { it }

    /**
     * 幅 [width]・高さ [height] の、空白のバッファを作る。
     *
     * @throws IllegalArgumentException 大きさが正でないとき、または大きすぎるとき
     */
    @Throws(IllegalArgumentException::class)
    public constructor(width: Int, height: Int) : this(blankRows(width, height), width, height)

    /** 横のセル数。 */
    public var width: Int = width
        private set

    /** 縦のセル数。 */
    public var height: Int = height
        private set

    /**
     * 書き込みのたびに増える番号。内容を変えうる操作（画面の外への書き込みも含む）を呼ぶと必ず増える。
     * 描画側（#139）が、前に描いたときから変わったかを安く調べるのに使う。
     */
    public var revision: Long = 0
        private set

    /** カーソルの列（0 から）。画面の外を指していてもよい（描く側が画面の内側のときだけ描く）。 */
    public var cursorX: Int = 0
        private set

    /** カーソルの行（0 から）。画面の外を指していてもよい。 */
    public var cursorY: Int = 0
        private set

    /** カーソルを表示するか。既定では表示しない（端末として書く側 [setCursor] で表示する）。 */
    public var cursorVisible: Boolean = false
        private set

    /** 描画命令の記録先（画面の同期 #140）。見ているプレイヤーがいる間だけ [ScreenSyncSender] がつなぐ。 */
    internal var log: DrawLog? = null

    /** `(x, y)` のセルの文字（コードポイント）。 */
    @Throws(IndexOutOfBoundsException::class)
    public fun getCodePoint(x: Int, y: Int): Int = rowAt(x, y).codePoint(x)

    /** `(x, y)` のセルの前景の色の語。 */
    @Throws(IndexOutOfBoundsException::class)
    public fun getForeground(x: Int, y: Int): Int = rowAt(x, y).foreground(x)

    /** `(x, y)` のセルの背景の色の語。 */
    @Throws(IndexOutOfBoundsException::class)
    public fun getBackground(x: Int, y: Int): Int = rowAt(x, y).background(x)

    /**
     * `(x, y)` のセルを書き換える。画面の外なら何もしない。
     *
     * @throws IllegalArgumentException [codePoint] が Unicode のコードポイントでないとき
     */
    @Throws(IllegalArgumentException::class)
    public fun set(x: Int, y: Int, codePoint: Int, foreground: Int, background: Int) {
        checkCodePoint(codePoint)
        revision++
        if (x !in 0 until width || y !in 0 until height) return
        val fg = CellColor.normalize(foreground)
        val bg = CellColor.normalize(background)
        log?.record(0) {
            byte(SyncOps.TEXT_SET)
            uint(x)
            uint(y)
            uint(codePoint)
            color(fg)
            color(bg)
        }
        writable(y).set(x, codePoint, fg, bg)
    }

    /**
     * `(x, y)` から右へ [text] を1コードポイントずつ1セルに書く。折り返しはせず、画面の外の分は捨てる。
     * 対になっていないサロゲートは U+FFFD に置き換える。
     *
     * @return 触ったセルの数（画面の内側に書いた文字の数）
     */
    public fun write(x: Int, y: Int, text: String, foreground: Int, background: Int): Int {
        revision++
        val fg = CellColor.normalize(foreground)
        val bg = CellColor.normalize(background)
        val inRow = y in 0 until height
        // 画面の内側に書いた文字だけを、書いた順に記録する（再生では同じ位置から書けば同じになる）
        val log = log?.takeIf { inRow && !it.overflow }
        var row: TextRow? = null
        var first = -1
        var count = 0
        var cx = x.toLong()
        var i = 0
        while (i < text.length) {
            val c = text.codePointAt(i)
            i += Character.charCount(c)
            if (inRow && cx in 0 until width) {
                val cp = if (c in Character.MIN_SURROGATE.code..Character.MAX_SURROGATE.code) REPLACEMENT else c
                // 画面の内側に書く文字があるときだけ、行を書ける形にする
                val target = row ?: writable(y).also { row = it }
                target.set(cx.toInt(), cp, fg, bg)
                if (first < 0) first = cx.toInt()
                count++
            }
            cx++
        }
        if (log != null && count > 0) {
            val written = rowOf(y)
            log.record(0) {
                byte(SyncOps.TEXT_WRITE)
                uint(first)
                uint(y)
                color(fg)
                color(bg)
                uint(count)
                for (k in first until first + count) uint(written.codePoint(k))
            }
        }
        return count
    }

    /**
     * 矩形 `(x, y, w, h)` のセルをすべて同じ内容にする。画面の外の部分は無視する。
     *
     * @return 触ったセルの数
     * @throws IllegalArgumentException [codePoint] が Unicode のコードポイントでないとき
     */
    @Throws(IllegalArgumentException::class)
    public fun fill(x: Int, y: Int, w: Int, h: Int, codePoint: Int, foreground: Int, background: Int): Int {
        checkCodePoint(codePoint)
        revision++
        val fg = CellColor.normalize(foreground)
        val bg = CellColor.normalize(background)
        val x0 = Rects.start(x, width)
        val x1 = Rects.end(x, w, width)
        if (x0 >= x1) return 0
        val y0 = Rects.start(y, height)
        val y1 = Rects.end(y, h, height)
        if (y0 >= y1) return 0
        log?.record(DrawLog.textWeight((x1 - x0) * (y1 - y0), y1 - y0)) {
            byte(SyncOps.TEXT_FILL)
            uint(x0)
            uint(y0)
            uint(x1 - x0)
            uint(y1 - y0)
            uint(codePoint)
            color(fg)
            color(bg)
        }
        for (row in y0 until y1) fillRow(row, x0, x1, codePoint, fg, bg)
        return (x1 - x0) * (y1 - y0)
    }

    /**
     * 矩形 `(x, y, w, h)` の内容を `(dx, dy)` だけずらした位置に写す（幅の一部をずらすときに使う。
     * 幅いっぱいの行をずらすのは [scroll]）。
     *
     * 写し元・写し先とも画面の内側に切り取る。重なっていても写す前の内容が写る。
     * 写し先にならなかったセルは元のまま残る。
     *
     * @return 触ったセルの数（写し先のセル）
     */
    public fun copy(x: Int, y: Int, w: Int, h: Int, dx: Int, dy: Int): Int {
        revision++
        var rowCount = 0
        val touched = Rects.copy(width, height, x, y, w, h, dx, dy) { sourceX, sourceY, targetX, targetY, length ->
            writable(targetY).copyFrom(rowOf(sourceY), sourceX, targetX, length)
            rowCount++
        }
        log?.record(DrawLog.textWeight(touched, rowCount)) {
            byte(SyncOps.TEXT_COPY)
            sint(x)
            sint(y)
            sint(w)
            sint(h)
            sint(dx)
            sint(dy)
        }
        return touched
    }

    /**
     * 行 [top]〜[bottom]（どちらも含む）を幅いっぱいのまま [n] 行上へ（負なら下へ）ずらし、空いた行を
     * 色の語 [foreground]・[background] の空白にする。[n] が領域の高さ以上なら全部を消す。画面の外の行は無視する。
     *
     * @return 触ったセルの数（消した行のセル。ずらす行は順を回すだけなので数えない）
     */
    public fun scroll(top: Int, bottom: Int, n: Int, foreground: Int, background: Int): Int {
        revision++
        val from = top.coerceAtLeast(0)
        val to = minOf(bottom, height - 1) + 1
        if (from >= to || n == 0) return 0
        val count = minOf(abs(n.toLong()), (to - from).toLong()).toInt()
        val fg = CellColor.normalize(foreground)
        val bg = CellColor.normalize(background)
        log?.record(DrawLog.textWeight(count * width, count)) {
            byte(SyncOps.TEXT_SCROLL)
            uint(from)
            uint(to - 1)
            sint(if (n > 0) count else -count)
            color(fg)
            color(bg)
        }
        // 出ていく count 行の番号を取り出して残りを寄せ、反対側の端に戻して消す（行の中身は写さない）
        val gone: IntArray
        val empty: Int
        if (n > 0) {
            gone = order.copyOfRange(from, from + count)
            order.copyInto(order, from, from + count, to)
            empty = to - count
        } else {
            gone = order.copyOfRange(to - count, to)
            order.copyInto(order, from + count, from, to - count)
            empty = from
        }
        gone.copyInto(order, empty)
        for (row in empty until empty + count) fillRow(row, 0, width, BLANK, fg, bg)
        return count * width
    }

    /**
     * カーソルを列 [x]・行 [y] に置き、表示するか [visible] を決める。前と同じなら何もしない。
     * セルの中身は変えない（カーソルを描くのは描画側。#348 の入力 GUI など）。
     *
     * @throws IllegalArgumentException 位置が負のとき
     */
    @Throws(IllegalArgumentException::class)
    public fun setCursor(x: Int, y: Int, visible: Boolean) {
        require(x >= 0 && y >= 0) { "cursor position must not be negative: ($x, $y)" }
        if (x == cursorX && y == cursorY && visible == cursorVisible) return
        revision++
        log?.record(0) {
            byte(SyncOps.TEXT_CURSOR)
            uint(x)
            uint(y)
            byte(if (visible) 1 else 0)
        }
        cursorX = x
        cursorY = y
        cursorVisible = visible
    }

    /** 画面全体を空白にする。触ったセルの数を返す。 */
    @JvmOverloads
    public fun clear(foreground: Int = CellColor.DEFAULT, background: Int = CellColor.DEFAULT): Int =
        fill(0, 0, width, height, BLANK, foreground, background)

    /**
     * 大きさを変える。左上の重なる部分の内容は残し、増えた部分は空白（既定の色）にする。
     *
     * @return 触ったセルの数（作り直した行と増えた行のセル。幅が同じで残る行はそのまま使うので数えない）
     * @throws IllegalArgumentException 大きさが正でないとき、または大きすぎるとき
     */
    @Throws(IllegalArgumentException::class)
    public fun resize(newWidth: Int, newHeight: Int): Int {
        Rects.area(newWidth, newHeight)
        revision++
        var touched = 0
        replaceRows(
            Array(newHeight) { y ->
                val old = if (y < height) rowOf(y) else null
                if (old != null && newWidth == width) {
                    old
                } else {
                    touched += newWidth
                    blankRow(newWidth).also { row -> if (old != null) row.copyFrom(old, 0, 0, minOf(width, newWidth)) }
                }
            },
        )
        width = newWidth
        height = newHeight
        log?.record(DrawLog.textWeight(touched, newHeight)) {
            byte(SyncOps.TEXT_RESIZE)
            uint(newWidth)
            uint(newHeight)
        }
        return touched
    }

    /** 大きさとすべてのセルが [other] と同じか。カーソルは比べない。 */
    public fun contentEquals(other: TextBuffer): Boolean = width == other.width &&
        height == other.height &&
        (0 until height).all { rowOf(it).contentEquals(other.rowOf(it)) }

    /** 同じ内容の、独立したバッファを作る。行は参照だけを写し、後で書いた行だけを複製する。 */
    public fun copyOf(): TextBuffer = TextBuffer(Array(height) { rowOf(it).share() }, width, height).also {
        it.cursorX = cursorX
        it.cursorY = cursorY
        it.cursorVisible = cursorVisible
    }

    /**
     * 画面全体（キーフレーム）を書く。大きさと形の番号に続けて行を上から並べ、最後にカーソルを書く。
     * 形は行ごとの連長（[TextRow.writeRuns]）で、生の形（[TextRow.writeCells]）より大きくなるときは生の形にする（#1299）。
     */
    internal fun writeSnapshot(out: SyncWriter) {
        out.uint(width)
        out.uint(height)
        val formAt = out.size
        out.byte(SNAPSHOT_RUNS)
        var rawSize = 0
        for (y in 0 until height) rawSize += rowOf(y).writeRuns(out)
        if (out.size - formAt - 1 > rawSize) {
            out.truncate(formAt)
            out.byte(SNAPSHOT_CELLS)
            for (y in 0 until height) rowOf(y).writeCells(out)
        }
        out.uint(cursorX)
        out.uint(cursorY)
        out.byte(if (cursorVisible) 1 else 0)
    }

    /** [writeSnapshot] で書いた画面全体を読み込む。大きさが違えば合わせる。 */
    internal fun readSnapshot(input: SyncReader) {
        val w = input.uint()
        val h = input.uint()
        val n = Rects.area(w, h)
        // 連長の形は小さいデータで大きな画面を表せるので、確保する前に大きさに上限を置く
        require(n <= MAX_SNAPSHOT_CELLS) { "text snapshot is too large: ${w}x$h" }
        val form = input.byte()
        // 生の形は1セル 3 バイト以上、連長の形は1行 4 バイト以上。足りなければ確保する前に壊れたデータとして扱う
        val minimum = when (form) {
            SNAPSHOT_CELLS -> n.toLong() * 3
            SNAPSHOT_RUNS -> h.toLong() * 4
            else -> throw IllegalArgumentException("unknown text snapshot form: $form")
        }
        require(input.remaining >= minimum) { "text snapshot is truncated" }
        val read = Array(h) {
            if (form == SNAPSHOT_RUNS) TextRow.readRuns(input, w) else TextRow.readCells(input, w)
        }
        val cx = input.uint()
        val cy = input.uint()
        val visible = input.byte() == 1
        revision++
        width = w
        height = h
        replaceRows(read)
        cursorX = cx
        cursorY = cy
        cursorVisible = visible
    }

    /**
     * 描画命令をキーフレームに切り替える境目（半分）を決める、[writeSnapshot] が書く大きさの目安（バイト）。
     * 上限ではない（色がすべて RGB の画面は超える）。上限は [maxSnapshotSize]。
     */
    internal val snapshotSize: Int
        get() = width * height * 8 + 21

    /**
     * [writeSnapshot] が書く大きさの上限（バイト）。止められた人に送り直すときの予算の確かめに使う。
     * 実際の大きさは中身で変わる（ほぼ空白の画面はずっと小さい）。
     */
    internal val maxSnapshotSize: Int
        get() = width * height * MAX_CELL_BYTES + MAX_SNAPSHOT_FRAME_BYTES

    private fun rowAt(x: Int, y: Int): TextRow {
        Rects.checkIndex(x, y, width, height)
        return rowOf(y)
    }

    // 上から y 番目の行
    private fun rowOf(y: Int): TextRow = rows[order[y]]

    // 行を上からの順に並んだ lines に入れ替える
    private fun replaceRows(lines: Array<TextRow>) {
        rows = lines
        order = IntArray(lines.size) { it }
    }

    // 行 y を書ける形にする（共有していれば複製に差し替える）
    private fun writable(y: Int): TextRow {
        val slot = order[y]
        return rows[slot].writable().also { rows[slot] = it }
    }

    // 行 y の列 from から to の手前までを塗る。行の全部を塗るなら、共有の行は複製せずに作り直す
    private fun fillRow(y: Int, from: Int, to: Int, codePoint: Int, foreground: Int, background: Int) {
        if (from == 0 && to == width && rowOf(y).shared) {
            rows[order[y]] = TextRow(width, codePoint, foreground, background)
        } else {
            writable(y).fill(from, to, codePoint, foreground, background)
        }
    }

    public companion object {
        /** 空白のセルの文字（U+0020）。 */
        public const val BLANK: Int = ' '.code

        private const val REPLACEMENT = 0xFFFD

        // キーフレームの形の番号
        internal const val SNAPSHOT_CELLS = 0
        internal const val SNAPSHOT_RUNS = 1

        // 生の形の1セルの上限: コードポイント 3 バイトと、RGB の色の語 4 バイトが2つ
        private const val MAX_CELL_BYTES = 3 + 4 + 4

        // セル以外の上限: 幅・高さ・カーソルの列と行（可変長で各 5 バイト）と、形の番号・カーソルを表示するか
        private const val MAX_SNAPSHOT_FRAME_BYTES = 4 * 5 + 2

        // キーフレームで受け付けるセルの数の上限（今いちばん大きい画面は 160x50。#138 で足りなければ上げる）
        private const val MAX_SNAPSHOT_CELLS = 1 shl 20

        private fun blankRow(width: Int): TextRow = TextRow(width, BLANK, CellColor.DEFAULT, CellColor.DEFAULT)

        private fun blankRows(width: Int, height: Int): Array<TextRow> {
            Rects.area(width, height)
            return Array(height) { blankRow(width) }
        }

        private fun checkCodePoint(codePoint: Int) {
            require(Character.isValidCodePoint(codePoint)) { "invalid code point: $codePoint" }
        }
    }
}
