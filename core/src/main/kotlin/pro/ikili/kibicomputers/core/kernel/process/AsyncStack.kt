package pro.ikili.kibicomputers.core.kernel.process

import pro.ikili.kibicomputers.core.kernel.wait.WaitKey

/**
 * 呼び出しが深すぎて中断できない: 退避する値の数の上限（[AsyncStack.MAX_VALUES]）か、1 回の巻き戻し・巻き直しの費用の上限
 * （`FuelCosts.ASYNC_MAX_COST`。#1279）を超えた。プロセスは、巻き直す前に `CRASHED` になる
 */
internal class AsyncStackOverflowException(message: String) : RuntimeException(message)

/**
 * 待機点への変換をかけたプロセスが、巻き戻しで退避した値（#329。[Process.asyncStack]、`KernelState` の下）。
 *
 * i64 の並び（後入れ先出し）。待っている間は、ここと線形メモリ・可変のグローバルに続きがある（ADR 0316）。
 * 番号だけを持ち、ランタイムの型を参照しない（保存できる。書き出す形は #81・#82）。
 *
 * スレッド: 積む・取り出すのは、プロセスを動かしているスレッド（WASM の実行の中）。スレッドを持たないときは、カーネルロックの中で読み書きしてよい。
 * 読み書きはどれもこのインスタンスのモニターの中で行うので、走っている途中のプロセスのものを、カーネルロックの中から写しても
 * 壊れない（[copyForSnapshot]。待機点型のコンポーネントは静的に保存できず、step の終わりを待たずに写して殺す。#757）。
 * そのとき写した中身は巻き戻し・巻き直しの途中のものでありうるが、写しの中で殺すので使わない
 *
 * 参照の並び（#1059）: null でない GC のオブジェクトなど（[pushRef]）を、値とは別の後入れ先出しの並びに持つ（i64 の並びには、参照を積んだかの印が入る。
 * ADR 0329 の「追記（#1059）」）。参照は保存できない（GC のオブジェクトは保存をまたがない）ので、参照を持つ間のプロセスは保存の写しで殺す
 * （[heldRefs]。`WasiP1Driver.capturePayload`）。待ち点では、GC のオブジェクトの勘定を数え直すときの根になる（[refRoots]）。
 * 上限（[MAX_VALUES]）は値と参照で別々に数える（参照 1 つには印が 1 つあるので、参照の数は値の数を超えない）
 *
 * 配列を [UNCOUNTED_CAPACITY] より大きくするときは、伸ばす前に、増えるバイト数を [AsyncStackBudget] に数える（#1279。台の RAM。断るなら例外）。
 * 取り出しても配列は縮めないので、数えた分はプロセスの終わりまで持つ。勘定は実行時のものなので、ここには持たず、積むときに受け取る
 */
internal class AsyncStack {
    private var values = LongArray(INITIAL_CAPACITY)

    private var count = 0

    private var refs: Array<Any?> = EMPTY_REFS

    private var refCount = 0

    /** 積んでいる値と参照の数（巻き戻しの費用と、空かどうかの確かめに使う） */
    val size: Int
        get() = synchronized(this) { count + refCount }

    val isEmpty: Boolean get() = size == 0

    /** 積んでいる参照の数（#1059。0 でなければ保存できない） */
    val heldRefs: Int
        get() = synchronized(this) { refCount }

    /** null でない参照 [value] を積む（#1059）。上限を超えたら [AsyncStackOverflowException]。配列が伸びる分は [budget] に数える */
    fun pushRef(value: Any, budget: AsyncStackBudget? = null): Unit = synchronized(this) {
        if (refCount == refs.size) {
            if (refCount >= MAX_VALUES) throw AsyncStackOverflowException("退避する参照が上限（$MAX_VALUES 個）を超えた")
            val capacity = minOf(maxOf(refs.size * 2, INITIAL_CAPACITY), MAX_VALUES)
            reserveGrowth(refs.size, capacity, budget)
            refs = refs.copyOf(capacity)
        }
        refs[refCount++] = value
    }

    /** 最後に積んだ参照を取り出す（#1059）。空なら [IllegalStateException] */
    fun popRef(): Any = synchronized(this) {
        check(refCount > 0) { "退避した参照がない" }
        val v = refs[--refCount]
        // 取り出した参照を配列に残さない（オブジェクトを長く生かさない）
        refs[refCount] = null
        checkNotNull(v) { "退避した参照が null" }
    }

    /** 積んでいる参照の写し（#1059。下から順。GC のオブジェクトの勘定を数え直すときの根） */
    fun refRoots(): Array<Any?> = synchronized(this) { refs.copyOf(refCount) }

    /** [value] を積む。上限を超えたら [AsyncStackOverflowException]。配列が伸びる分は [budget] に数える */
    fun push(value: Long, budget: AsyncStackBudget? = null): Unit = synchronized(this) {
        if (count == values.size) {
            if (count >= MAX_VALUES) throw AsyncStackOverflowException("退避する値が上限（$MAX_VALUES 個）を超えた")
            val capacity = minOf(values.size * 2, MAX_VALUES)
            reserveGrowth(values.size, capacity, budget)
            values = values.copyOf(capacity)
        }
        values[count++] = value
    }

    /** 配列を [from] 個から [to] 個に伸ばす分のうち、[UNCOUNTED_CAPACITY] を超える分を [budget] に数える */
    private fun reserveGrowth(from: Int, to: Int, budget: AsyncStackBudget?) {
        val slots = to - maxOf(from, UNCOUNTED_CAPACITY)
        if (slots > 0) budget?.reserve(slots.toLong() * SLOT_BYTES)
    }

    /** 最後に積んだ値を取り出す。空なら [IllegalStateException] */
    fun pop(): Long = synchronized(this) {
        check(count > 0) { "退避した値がない" }
        values[--count]
    }

    /** 積んでいる値の写し（下から順。テストと保存用） */
    fun toLongArray(): LongArray = synchronized(this) { values.copyOf(count) }

    /**
     * 同じ値を積んだ別のインスタンス（保存の写し。#81）。参照は写さず、数だけを写す（#1059。写しがオブジェクトを生かさないように。
     * 参照を持つ写しは保存できないので、中身は使わない）
     */
    fun copyForSnapshot(): AsyncStack {
        val copy = AsyncStack()
        synchronized(this) {
            if (count > copy.values.size) copy.values = LongArray(count)
            values.copyInto(copy.values, 0, 0, count)
            copy.count = count
            if (refCount > 0) {
                copy.refs = arrayOfNulls(refCount)
                copy.refCount = refCount
            }
        }
        return copy
    }

    /** 空にする（プロセスが終わったとき。kill も。参照を放す） */
    fun clear(): Unit = synchronized(this) {
        count = 0
        if (values.size > INITIAL_CAPACITY) values = LongArray(INITIAL_CAPACITY)
        refCount = 0
        refs = EMPTY_REFS
    }

    companion object {
        /** 退避する値の数の上限（512 KiB。仮の値。確定は #251） */
        const val MAX_VALUES: Int = 65_536

        private const val INITIAL_CAPACITY = 64

        /**
         * RAM に数えない大きさ（4 KiB。値と参照の配列のそれぞれ。仮の値）。浅いところで待つだけのプロセス（標準のシェル、Lua のイベント待ち）は
         * ここに収まるので、RAM がほとんど残っていない台でも、待つだけでメモリ不足にならない
         */
        const val UNCOUNTED_CAPACITY: Int = 512

        /** 配列の要素 1 つのバイト数（値は i64。参照も、圧縮しないときの 8 バイトで数える） */
        private const val SLOT_BYTES = 8L

        private val EMPTY_REFS = arrayOfNulls<Any>(0)
    }
}

/** [AsyncStack] の配列が伸びる分の勘定（#1279） */
internal fun interface AsyncStackBudget {
    /** [bytes] バイト（正）を数える。数えられなければ例外を投げる（配列は伸ばさない） */
    fun reserve(bytes: Long)
}

/**
 * 巻き戻しで待っている呼び出しを、やり直すときに要る値（#329。[Process.asyncWait]、`KernelState` の下）。
 * 待っている間だけ [Process.asyncWait] に入る。番号と時刻だけを持つ（保存できる）。
 *
 * @property timer 一時的なタイマーの key（p1 の `poll_oneoff` が時計で待つときだけ）。参照するだけで、閉じる責任は
 *   持たない（持ち主は [Process.waitTimers]）
 * @property monotonicBase 相対の期限の基準にした、マシンの単調時計の時刻
 * @property realtimeBase 実時間の期限を単調時計へ写すのに使った実時間の時刻（使っていなければ `null`）
 */
internal class AsyncWait(val timer: WaitKey?, val monotonicBase: Long, val realtimeBase: Long?)
