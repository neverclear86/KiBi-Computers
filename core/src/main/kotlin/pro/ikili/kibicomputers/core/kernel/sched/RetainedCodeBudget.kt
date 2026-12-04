package pro.ikili.kibicomputers.core.kernel.sched

import java.util.IdentityHashMap

/**
 * 使われている間のプログラムが持ち続ける命令の列（インタプリタで動く関数の本体。`WasmModule.retainedCodeBytes`。#1129）の、
 * サーバー全体の上限（#1164。ADR 0048 の「追記（#1164）」）。
 *
 * `ProgramCache` の重さが抑えるのは強い参照で持つ分だけで、プロセスが使っている間の `Program` は弱い参照で生き続ける。
 * 中身を少しずつ変えた重いプログラムを多数の台で動かすと、その分はどこにも数えられないので、ここで見積もりの合計を抑える。
 * RAM の 3 段（`MemoryAccount`）には混ぜない（読み込んだものは全台が共有するので、どの台に数えるかが決まらない。ADR 0048）。
 *
 * 数えるのは、使っているプログラム（[tryAcquire] の `key`。`Program` のオブジェクト）ごとに 1 回。同じものを多数のプロセス・台が
 * 使っても、足すのは最初の 1 回だけで、最後の 1 つが [release] したときに返す。上限に当たったら断る（呼んだ側は、インスタンスを作らずに
 * プロセスをメモリ不足で `CRASHED` にする）。1 つも数えていなければ、上限より大きくても許す（1 つの大きなプログラムが
 * どこでも動かなくならないように。1 つの大きさは、読み込みの parse のヒープの上限（#1110）で上が決まる）。
 *
 * どのスレッドから呼んでもよい（末端のロック。カーネルロックの中からも呼ぶ。中から別のロックを取らない）
 *
 * @param limit 上限のバイト数（呼ぶたびに読む。テストが差し替える）
 */
internal class RetainedCodeBudget(private val limit: () -> Long) {
    /** 数えているもの 1 つ（見積もりのバイト数と、使っている数） */
    private class Entry(val bytes: Long, var users: Int)

    private val entries = IdentityHashMap<Any, Entry>()
    private var totalBytes = 0L
    private var maxBytes = 0L
    private var refusals = 0L

    /**
     * [key]（見積もり [bytes]。0 より大きい）を使い始める。もう数えていれば使う数を増やすだけ。数えていなければ、今の合計に足して
     * 上限に収まるか、1 つも数えていなければ数えて `true`。収まらなければ数えずに `false`（断った回数に足す）。`true` なら、使い終わったら
     * [release] を 1 回呼ぶ
     */
    @Synchronized
    fun tryAcquire(key: Any, bytes: Long): Boolean {
        require(bytes > 0) { "見積もりが 0 のものは数えない" }
        entries[key]?.let {
            it.users++
            return true
        }
        if (totalBytes > 0 && totalBytes + bytes > limit()) {
            refusals++
            return false
        }
        entries[key] = Entry(bytes, 1)
        totalBytes += bytes
        if (totalBytes > maxBytes) maxBytes = totalBytes
        return true
    }

    /** [tryAcquire] で使い始めた [key] を使い終える。最後の 1 つなら合計から返す */
    @Synchronized
    fun release(key: Any) {
        val e = checkNotNull(entries[key]) { "数えていないプログラムを返した" }
        if (--e.users > 0) return
        entries.remove(key)
        totalBytes -= e.bytes
    }

    /** 今数えているバイト数 */
    @get:Synchronized
    val bytesNow: Long get() = totalBytes

    /** 今数えているプログラムの数 */
    @get:Synchronized
    val programsNow: Int get() = entries.size

    /** 上限に当たって断った回数の累計 */
    @get:Synchronized
    val refusalCount: Long get() = refusals

    /** 前に読んでからの、数えたバイト数の最大を読み、今の値に戻す */
    @Synchronized
    fun takeMaxBytes(): Long {
        val m = maxBytes
        maxBytes = totalBytes
        return m
    }
}
