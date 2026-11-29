package pro.ikili.kibicomputers.core.runtime.endive

/**
 * 同一性で比べるオブジェクトの集合（GC の数え直しの訪れたもの。#1095）。
 *
 * `IdentityHashMap` は大きくなるときに全部を 1 回で入れ直すので、その 1 回が要素の数（マシンの RAM）に比例して長くなる
 * （区切った数え直しの 1 つの区切りが、RAM いっぱいの鎖の約 200 万要素で数十 ms 延びた）。ここでは、大きくするときに新しい表だけを作り、
 * 古い表の中身は以後の [add] ごとに少しずつ移す（線形探索の開番地法。移している間は両方の表を見る）。
 * 1 回の [add] の手間は、新しい表を作る（0 で埋める）ことを除いて定数になる。
 *
 * スレッドに安全ではない（数え直し 1 つが使う）
 */
internal class IdentitySet {
    private var table: Array<Any?> = arrayOfNulls(INITIAL_CAPACITY)
    private var size = 0

    /** 移している途中の古い表（なければ `null`）と、次に移す位置 */
    private var old: Array<Any?>? = null
    private var migrated = 0

    /** 入っている数 */
    val count: Int get() = size

    /** [o] を入れる。もう入っていれば `false` */
    fun add(o: Any): Boolean {
        val h = mix(System.identityHashCode(o))
        old?.let { prev ->
            if (indexOf(prev, o, h) >= 0) return false
        }
        if (indexOf(table, o, h) >= 0) return false
        if (old != null) migrateSome()
        if ((size + 1) * 2 > table.size) grow()
        insert(table, o, h)
        size++
        return true
    }

    /** 中身を捨てる（大きな表を保たない） */
    fun clear() {
        table = arrayOfNulls(INITIAL_CAPACITY)
        old = null
        migrated = 0
        size = 0
    }

    private fun grow() {
        // 前の移しが終わっていなければ、先に終える（移しは 1 回の add ごとに MIGRATE_STEP 個ずつで、ふつうは次に大きくする前に終わる）
        while (old != null) migrateSome()
        old = table
        migrated = 0
        table = arrayOfNulls(table.size * 2)
    }

    private fun migrateSome() {
        val prev = old ?: return
        val end = minOf(prev.size, migrated + MIGRATE_STEP)
        // 線形探索の鎖を切らないよう、古い表からは消さずに写すだけにする（古い表は移し終えたら丸ごと捨てる）
        for (i in migrated until end) {
            val o = prev[i] ?: continue
            insert(table, o, mix(System.identityHashCode(o)))
        }
        migrated = end
        if (migrated == prev.size) old = null
    }

    private fun indexOf(t: Array<Any?>, o: Any, h: Int): Int {
        val mask = t.size - 1
        var i = h and mask
        while (true) {
            val e = t[i] ?: return -1
            if (e === o) return i
            i = (i + 1) and mask
        }
    }

    private fun insert(t: Array<Any?>, o: Any, h: Int) {
        val mask = t.size - 1
        var i = h and mask
        while (t[i] != null) {
            if (t[i] === o) return
            i = (i + 1) and mask
        }
        t[i] = o
    }

    private companion object {
        const val INITIAL_CAPACITY = 64

        /**
         * 1 回の [add] で古い表から移す枠の数。大きくした直後の要素の数は古い表の枠の 1/2 で、次に大きくするのは
         * 新しい表（古い表の 2 倍）が半分埋まったとき（要素がさらに古い表の枠の 1/2 だけ増えたとき）なので、2 以上なら間に合う
         */
        const val MIGRATE_STEP = 4

        /** `identityHashCode` を表の位置に散らす（下位のビットだけを使うため） */
        fun mix(h: Int): Int {
            val x = h * -0x61c88647
            return x xor (x ushr 16)
        }
    }
}
