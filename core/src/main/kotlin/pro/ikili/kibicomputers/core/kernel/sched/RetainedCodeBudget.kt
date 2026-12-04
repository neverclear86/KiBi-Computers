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
 * 1 つの持ち主（台）がほかの全台の枠を埋めないよう、持ち主ごとにも上限を置く（[ownerLimit]。持ち主が使っているプログラムの見積もりの合計で、
 * 同じプログラムは持ち主の中で 1 回だけ足す）。持ち主の上限で断るのは、サーバー全体の勘定に新しく足すものだけで、すでに数えている
 * プログラム（ほかの台が使っているもの）を使うだけなら、持ち主の上限を超えていても断らない（サーバー全体の合計が増えないので）。
 * 持ち主が何も使っていなければ、上限より大きくても 1 つは許す
 *
 * どのスレッドから呼んでもよい（末端のロック。カーネルロックの中からも呼ぶ。中から別のロックを取らない）
 *
 * @param limit 上限のバイト数（呼ぶたびに読む。テストが差し替える）
 * @param ownerLimit 持ち主 1 つあたりの上限のバイト数（呼ぶたびに読む。既定は [limit] と同じ）。持ち主を渡さない呼び出しでは、キーごとが別の持ち主になる
 */
internal class RetainedCodeBudget(private val limit: () -> Long, private val ownerLimit: () -> Long = limit) {
    /** 数えているもの 1 つ（見積もりのバイト数と、使っている数） */
    private class Entry(val bytes: Long, var users: Int)

    /** 持ち主 1 つが使っているもの（キーごとの使っている数と、見積もりの合計） */
    private class OwnerUse {
        val counts = IdentityHashMap<Any, Int>()
        var bytes = 0L
    }

    private val entries = IdentityHashMap<Any, Entry>()
    private val owners = IdentityHashMap<Any, OwnerUse>()
    private var totalBytes = 0L
    private var maxBytes = 0L
    private var refusals = 0L
    private var ownerRefusals = 0L

    /**
     * [key]（見積もり [bytes]。0 より大きい）を、持ち主 [owner] が使い始める。もう数えていれば使う数を増やすだけ（持ち主の上限では断らない）。
     * 数えていなければ、今の合計に足して上限に収まるか（1 つも数えていなければ収まらなくても）、持ち主の合計に足して持ち主の上限に
     * 収まるか（持ち主が何も使っていなければ収まらなくても）を見て、どちらも収まれば数えて `true`。収まらなければ数えずに `false`
     * （断った回数に足す）。`true` なら、使い終わったら同じ [owner] で [release] を 1 回呼ぶ
     */
    @Synchronized
    fun tryAcquire(key: Any, bytes: Long, owner: Any = key): Boolean {
        require(bytes > 0) { "見積もりが 0 のものは数えない" }
        entries[key]?.let {
            it.users++
            chargeOwner(owner, key, it.bytes)
            return true
        }
        if (totalBytes > 0 && totalBytes + bytes > limit()) {
            refusals++
            return false
        }
        val used = owners[owner]?.bytes ?: 0L
        if (used > 0 && used + bytes > ownerLimit()) {
            refusals++
            ownerRefusals++
            return false
        }
        entries[key] = Entry(bytes, 1)
        totalBytes += bytes
        if (totalBytes > maxBytes) maxBytes = totalBytes
        chargeOwner(owner, key, bytes)
        return true
    }

    private fun chargeOwner(owner: Any, key: Any, bytes: Long) {
        val use = owners.getOrPut(owner) { OwnerUse() }
        val n = use.counts[key] ?: 0
        use.counts[key] = n + 1
        if (n == 0) use.bytes += bytes
    }

    /**
     * [tryAcquire] で [owner] が使い始めた [key] を使い終える。持ち主の中で最後の 1 つなら持ち主の合計から、
     * 全体で最後の 1 つなら合計から返す
     */
    @Synchronized
    fun release(key: Any, owner: Any = key) {
        val e = checkNotNull(entries[key]) { "数えていないプログラムを返した" }
        val use = checkNotNull(owners[owner]) { "この持ち主が数えていないプログラムを返した" }
        val n = checkNotNull(use.counts[key]) { "この持ち主が数えていないプログラムを返した" }
        if (n > 1) {
            use.counts[key] = n - 1
        } else {
            use.counts.remove(key)
            use.bytes -= e.bytes
            if (use.counts.isEmpty()) owners.remove(owner)
        }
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

    /** 上限に当たって断った回数の累計（持ち主の上限で断った分を含む） */
    @get:Synchronized
    val refusalCount: Long get() = refusals

    /** 持ち主の上限で断った回数の累計（[refusalCount] の内数） */
    @get:Synchronized
    val ownerRefusalCount: Long get() = ownerRefusals

    /** 持ち主 [owner] が今使っているものの見積もりの合計 */
    @Synchronized
    fun bytesOf(owner: Any): Long = owners[owner]?.bytes ?: 0L

    /** 前に読んでからの、数えたバイト数の最大を読み、今の値に戻す */
    @Synchronized
    fun takeMaxBytes(): Long {
        val m = maxBytes
        maxBytes = totalBytes
        return m
    }
}
