package pro.ikili.kibicomputers.core.runtime.component

import java.util.concurrent.atomic.AtomicLongArray

/**
 * コンポーネントの検証器そのものの失敗（内容の失敗ではない）のログ（#1198、ADR 1198）。
 *
 * 環境が壊れていると、違う中身を `exec` するたびに失敗する。読み込みは台をまたいで共有され、ここでは台が分からないので、
 * 段階（[Phase]）ごとに、最初の1回だけスタックトレースつきの ERROR、後は通算が 10 倍になるたび（10・100・1,000 …回目）に1行だけ出す。
 * JVM 全体で1つ（[SHARED]）。どのスレッドから呼んでもよい
 */
internal class ValidatorFailureLog(private val log: System.Logger) {
    /** 失敗した段階 */
    enum class Phase(val label: String) {
        CLASS_LOADING("クラスの読み込み"),
        INITIALIZATION("初期化"),
        EXECUTION("実行"),
    }

    private val counts = AtomicLongArray(Phase.entries.size)

    fun report(phase: Phase, e: Throwable) {
        val n = counts.incrementAndGet(phase.ordinal)
        val message = "コンポーネントの検証器（wasm-tools）を動かせない（${phase.label}）"
        when {
            n == 1L -> log.log(System.Logger.Level.ERROR, "$message。同じ段階の失敗は、この後は通算が 10 倍になるたびに回数だけを出す", e)
            isPowerOfTen(n) -> log.log(System.Logger.Level.ERROR, "$message。同じ段階で通算 $n 回")
        }
    }

    private fun isPowerOfTen(n: Long): Boolean {
        var rest = n
        while (rest % 10 == 0L) rest /= 10
        return rest == 1L
    }

    companion object {
        val SHARED: ValidatorFailureLog = ValidatorFailureLog(System.getLogger("kibicomputers.component"))
    }
}
