package pro.ikili.kibicomputers.core.display

import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * 行の並びの [TextBuffer]（#1298）を、平らな配列の実装（置き換える前の作り）と、乱数の操作列で突き合わせる。
 * 写し（[TextBuffer.copyOf]）も残して操作し続け、片方への書き込みがもう片方に出ないことを確かめる。
 */
class TextBufferModelTest {
    /** セル1つ分の中身（文字・前景と背景の色の語） */
    private data class Cell(val cp: Int = ' '.code, val fg: Int = CellColor.DEFAULT, val bg: Int = CellColor.DEFAULT)

    /** 種類（既定・番号・RGB）と属性を混ぜた色の語。同じ値がよく出るように、値の幅は狭くする */
    private fun Random.colorWord(): Int {
        val color = when (nextInt(3)) {
            0 -> CellColor.DEFAULT
            1 -> CellColor.indexed(nextInt(4))
            else -> CellColor.rgb(nextInt(4))
        }
        return if (nextInt(4) == 0) color or CellColor.BOLD else color
    }

    /** 素直な平らな配列の実装。どの操作も、触ったセルの数を返す */
    private class Flat(var width: Int, var height: Int, var cells: Array<Cell> = Array(width * height) { Cell() }) {
        fun copyOf() = Flat(width, height, cells.copyOf())

        private fun put(x: Int, y: Int, cell: Cell): Int {
            if (x !in 0 until width || y !in 0 until height) return 0
            cells[y * width + x] = cell
            return 1
        }

        fun set(x: Int, y: Int, cell: Cell) {
            put(x, y, cell)
        }

        fun write(x: Int, y: Int, text: String, fg: Int, bg: Int): Int {
            var n = 0
            text.codePoints().toArray().forEachIndexed { i, c ->
                n += put(x + i, y, Cell(if (c in 0xD800..0xDFFF) 0xFFFD else c, fg, bg))
            }
            return n
        }

        fun fill(x: Int, y: Int, w: Int, h: Int, cell: Cell): Int {
            var n = 0
            for (ty in y until y + h) for (tx in x until x + w) n += put(tx, ty, cell)
            return n
        }

        fun copy(x: Int, y: Int, w: Int, h: Int, dx: Int, dy: Int): Int {
            val before = cells.copyOf()
            var n = 0
            for (sy in y until y + h) {
                for (sx in x until x + w) {
                    if (sx in 0 until width && sy in 0 until height) n += put(sx + dx, sy + dy, before[sy * width + sx])
                }
            }
            return n
        }

        // 置き換える前の端末のスクロール（幅いっぱいの写しと、空いた行の消去）
        fun scroll(top: Int, bottom: Int, n: Int, blank: Cell): Int {
            val from = max(top, 0)
            val to = min(bottom, height - 1) + 1
            if (from >= to || n == 0) return 0
            val size = to - from
            val count = min(abs(n), size)
            if (n > 0) {
                copy(0, from + count, width, size - count, 0, -count)
                return fill(0, to - count, width, count, blank)
            }
            copy(0, from, width, size - count, 0, count)
            return fill(0, from, width, count, blank)
        }

        fun resize(w: Int, h: Int): Int {
            val old = cells
            val oldWidth = width
            val oldHeight = height
            cells = Array(w * h) { i ->
                val x = i % w
                val y = i / w
                if (x < oldWidth && y < oldHeight) old[y * oldWidth + x] else Cell()
            }
            width = w
            height = h
            // 幅が同じで残る行は、触らない
            return w * if (w == oldWidth) max(0, h - oldHeight) else h
        }

        fun difference(real: TextBuffer): String? {
            if (real.width != width || real.height != height) return "size ${real.width}x${real.height} != ${width}x$height"
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val got = Cell(real.getCodePoint(x, y), real.getForeground(x, y), real.getBackground(x, y))
                    if (got != cells[y * width + x]) return "($x, $y): $got != ${cells[y * width + x]}"
                }
            }
            return null
        }
    }

    private class Tracked(val real: TextBuffer, val model: Flat)

    /**
     * 乱数の操作列を流して、最初の食い違いを返す（なければ null）。[duplicate] は写しの作り方。
     * [counts] に、動いた操作の回数（触った要素があったもの）を数える
     */
    private fun run(seed: Int, duplicate: (TextBuffer) -> TextBuffer, counts: MutableMap<String, Int>): String? {
        val rnd = Random(seed)
        val pairs = mutableListOf(Tracked(TextBuffer(7, 5), Flat(7, 5)))
        // 画面の外も少し指すが、ほとんどは画面に当たる範囲
        fun coordinate() = rnd.nextInt(-2, 8)
        fun count(name: String) {
            counts[name] = (counts[name] ?: 0) + 1
        }
        repeat(600) { step ->
            val target = pairs[rnd.nextInt(pairs.size)]
            val real = target.real
            val model = target.model
            val cp = 'a'.code + rnd.nextInt(26)
            val fg = rnd.colorWord()
            val bg = rnd.colorWord()
            val x = coordinate()
            val y = coordinate()
            val w = rnd.nextInt(-1, 14)
            val h = rnd.nextInt(-1, 9)
            var expected = 0
            var actual = 0
            val name = when (rnd.nextInt(10)) {
                0 -> {
                    real.set(x, y, cp, fg, bg)
                    model.set(x, y, Cell(cp, fg, bg))
                    "set"
                }
                1 -> {
                    val text = listOf("hello", "x\uD800yあ😀", "", "0123456789abc").random(rnd)
                    actual = real.write(x, y, text, fg, bg)
                    expected = model.write(x, y, text, fg, bg)
                    "write"
                }
                2 -> {
                    actual = real.fill(x, y, w, h, cp, fg, bg)
                    expected = model.fill(x, y, w, h, Cell(cp, fg, bg))
                    "fill"
                }
                3 -> {
                    val dx = rnd.nextInt(-5, 6)
                    val dy = rnd.nextInt(-4, 5)
                    actual = real.copy(x, y, w, h, dx, dy)
                    expected = model.copy(x, y, w, h, dx, dy)
                    "copy"
                }
                4, 5 -> {
                    val top = rnd.nextInt(-2, 8)
                    val bottom = rnd.nextInt(-2, 10)
                    val n = rnd.nextInt(-7, 8)
                    actual = real.scroll(top, bottom, n, fg, bg)
                    expected = model.scroll(top, bottom, n, Cell(' '.code, fg, bg))
                    if (n > 0) "scrollUp" else "scrollDown"
                }
                6 -> {
                    val newWidth = if (rnd.nextBoolean()) real.width else rnd.nextInt(4, 11)
                    val newHeight = rnd.nextInt(3, 8)
                    actual = real.resize(newWidth, newHeight)
                    expected = model.resize(newWidth, newHeight)
                    "resize"
                }
                7 -> {
                    // キーフレームの往復で、別の組の中身を置き換える
                    val other = pairs[rnd.nextInt(pairs.size)]
                    val out = SyncWriter()
                    real.writeSnapshot(out)
                    other.real.readSnapshot(SyncReader(out.bytes, 0, out.size))
                    other.model.width = model.width
                    other.model.height = model.height
                    other.model.cells = model.cells.copyOf()
                    actual = 1
                    expected = 1
                    "snapshot"
                }
                else -> {
                    val copy = Tracked(duplicate(real), model.copyOf())
                    if (pairs.size < 4) pairs.add(copy) else pairs[rnd.nextInt(pairs.size)] = copy
                    actual = 1
                    expected = 1
                    "copyOf"
                }
            }
            if (actual != expected) return "seed $seed step $step $name: touched $actual != $expected"
            if (expected > 0 || name == "set") count(name)
            // 書いた組だけでなく、写しを含むすべての組を比べる
            pairs.forEachIndexed { i, p ->
                p.model.difference(p.real)?.let { return "seed $seed step $step $name: pair $i $it" }
            }
        }
        return null
    }

    @Test
    fun `乱数の操作列で、平らな配列の実装と中身と触った数が一致する`() {
        val counts = mutableMapOf<String, Int>()
        for (seed in 0 until 50) assertNull(run(seed, TextBuffer::copyOf, counts))
        // 一度も動かなかった操作がないように、下限を置く
        for (name in listOf("set", "write", "fill", "copy", "scrollUp", "scrollDown", "resize", "snapshot", "copyOf")) {
            assertTrue((counts[name] ?: 0) >= 500, "$name ran only ${counts[name]} times: $counts")
        }
    }

    @Test
    fun `写しを共有したままにすると、突き合わせが食い違いを見つける`() {
        // 検査器がわざと壊したものを見逃さないことを確かめる（写しのつもりで同じバッファを返す）
        assertNotNull(run(0, { it }, mutableMapOf()))
    }
}
