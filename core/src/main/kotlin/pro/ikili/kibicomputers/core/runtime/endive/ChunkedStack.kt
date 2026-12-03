package pro.ikili.kibicomputers.core.runtime.endive

/**
 * 決まった大きさの塊をつないだスタック（GC の数え直しの作業の列。#1122）。
 *
 * `ArrayDeque` は大きくなるときに全部を新しい配列に写すので、その 1 回が要素の数に比例して長くなり、その手間は数え直しの区切りの手間に入らない。
 * ここでは塊（[CHUNK] 要素）を前の塊へのリンクでつなぎ（塊の並びを配列で持つと、その並びの写しがまた長さに比例する）、大きくするときは
 * 新しい塊を 1 つ作るだけにする。1 回の [push] の手間は、塊 1 つを作る（0 で埋める）ことを除いて定数になる。
 * 塊の境目で作る・捨てるを繰り返さないよう、空になった塊を予備に 1 つ残す。
 *
 * スレッドに安全ではない（数え直し 1 つが使う）
 */
internal class ChunkedStack {
    private class Chunk(val prev: Chunk?) {
        val items: Array<Any?> = arrayOfNulls(CHUNK)
    }

    /** 一番上の塊と、その中の要素の数 */
    private var top: Chunk? = null
    private var used = 0

    /** 空になった塊の予備（1 つまで） */
    private var spare: Chunk? = null

    /** 作った塊の枠の数の合計（テストが、1 回の区切りで作る量を確かめる） */
    var allocatedSlots: Long = 0
        private set

    fun isEmpty(): Boolean = top == null

    fun isNotEmpty(): Boolean = top != null

    fun push(o: Any) {
        var c = top
        if (c == null || used == CHUNK) {
            val reused = spare
            c = if (reused != null && reused.prev === c) {
                spare = null
                reused
            } else {
                allocatedSlots += CHUNK
                Chunk(c)
            }
            top = c
            used = 0
        }
        c.items[used++] = o
    }

    /** 一番上を取り出す（空なら例外） */
    fun pop(): Any {
        val c = top ?: throw NoSuchElementException()
        val o = c.items[--used]!!
        c.items[used] = null
        if (used == 0) {
            top = c.prev
            used = if (c.prev != null) CHUNK else 0
            spare = c
        }
        return o
    }

    /** 中身を全部捨てる（予備の塊も） */
    fun clear() {
        top = null
        used = 0
        spare = null
    }

    companion object {
        /** 塊 1 つの要素の数（仮の値。確定は #251） */
        const val CHUNK: Int = 1024
    }
}
