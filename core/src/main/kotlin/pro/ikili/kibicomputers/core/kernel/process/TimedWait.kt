package pro.ikili.kibicomputers.core.kernel.process

import pro.ikili.kibicomputers.core.kernel.ProcessKilledException
import pro.ikili.kibicomputers.core.kernel.ResourceLimitException
import pro.ikili.kibicomputers.core.kernel.wait.WaitKey
import pro.ikili.kibicomputers.core.runtime.WasmTrapException

/**
 * [awaitTimed] の判定 1 回の結果（#1216）。判定そのもの（何を見るか、燃料、結果の形）は層が持つ。
 */
internal sealed interface WaitStep<out R : Any> {
    /** そろった。[value] が [awaitTimed] の戻り値になる */
    class Ready<out R : Any>(val value: R) : WaitStep<R>

    /**
     * まだ。[keys] は待つ key、[deadlineNanos] は時計のいちばん早い期限（マシンの単調時計。なければ `null`）。
     * [ifTimerUnavailable] は、一時的なタイマーを動かせない（[ResourceLimitException]）ときに代わりに返す値。
     * `null` なら例外を投げ直す（ADR 1183 の差の表 `d-timer-exhausted`: p1 は呼んだ側で `AGAIN`、p2 は期限の来ていない時計を
     * そろったことにして返す。ADR 0267）
     */
    class Pending<out R : Any>(
        val keys: List<WaitKey>,
        val deadlineNanos: Long?,
        val ifTimerUnavailable: R? = null,
    ) : WaitStep<R>
}

/**
 * そろうまで待つ輪（#1216。p1 の `poll_oneoff` と p2 の `poll`・`block` などが共有する。ADR 0329・0757）。
 * [evaluate] で判定し、まだなら key と、時計の期限があれば一時的なタイマー 1 つ（持ち主は `Process.waitTimers`）で待つ。
 *
 * - [canUnwind] が `false` なら、そろうまで `ctx.block` で待って判定し直す。タイマーは期限が変わったか鳴ったのに期限が来ていない
 *   （時計が戻された、など）ときだけ合わせ直す。[inherited] があれば（来ないはずだが）先に閉じる。戻り値はいつも `null` でない
 * - `true` なら、判定は 1 回。そろっていなければ [unwind] に key とタイマーを渡して `null` を返す（巻き戻して待つ。タイマーは閉じずに
 *   渡し、層が [AsyncWait] に入れる）。[inherited]（前に巻き戻したときのタイマー）は、鳴った後かもしれないので期限を必ず合わせ直し、
 *   期限がなくなっていれば閉じる
 *
 * 所有: [inherited] は呼んだ時点でこの関数のものになる（呼んだ側は閉じない）。[unwind] が戻ったら、渡したタイマーは層のもの。
 * それ以外のタイマーは、返るとき（例外のときも）に閉じる。判定（[evaluate]）は自分でカーネルロックを取り、タイマーの操作と `ctx.block` は
 * ロックの外で呼ぶ。[ProcessKilledException] と [WasmTrapException] は通す。
 */
@Throws(ProcessKilledException::class, WasmTrapException::class, ResourceLimitException::class)
internal inline fun <R : Any> ProcessContext.awaitTimed(
    inherited: WaitKey?,
    canUnwind: Boolean,
    unwind: (keys: List<WaitKey>, timer: WaitKey?) -> Unit,
    evaluate: () -> WaitStep<R>,
): R? {
    var timer = inherited
    if (!canUnwind && timer != null) {
        closeWaitTimer(timer)
        timer = null
    }
    var timerDeadline = 0L
    // 引き継いだタイマーは、1 回目に必ず合わせ直す
    var timerStale = true
    try {
        while (true) {
            val step = when (val s = evaluate()) {
                is WaitStep.Ready -> return s.value
                is WaitStep.Pending -> s
            }
            val keys = ArrayList<WaitKey>(step.keys.size + 1)
            keys += step.keys
            val deadline = step.deadlineNanos
            if (deadline != null) {
                val t = timer
                try {
                    if (t == null) {
                        timer = openWaitTimer(deadline)
                    } else if (timerStale || deadline != timerDeadline) {
                        resetWaitTimer(t, deadline)
                    }
                } catch (e: ResourceLimitException) {
                    return step.ifTimerUnavailable ?: throw e
                }
                timerDeadline = deadline
                timerStale = false
                keys += timer!!
            } else if (canUnwind && timer != null) {
                closeWaitTimer(timer)
                timer = null
            }
            check(keys.isNotEmpty()) { "待つものがない" }
            if (canUnwind) {
                unwind(keys, timer)
                timer = null
                return null
            }
            val woke = block(keys)
            if (timer != null && timer in woke) timerStale = true
        }
    } finally {
        timer?.let { closeWaitTimer(it) }
    }
}
