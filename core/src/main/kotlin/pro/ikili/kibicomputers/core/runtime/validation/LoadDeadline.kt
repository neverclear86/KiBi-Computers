package pro.ikili.kibicomputers.core.runtime.validation

import pro.ikili.kibicomputers.core.runtime.WasmLoadTimeoutException
import java.lang.management.ManagementFactory
import java.lang.management.ThreadMXBean

/**
 * モジュールの検証にかけてよい時間（#40）。作ったスレッドで [check] を呼ぶ。
 *
 * 時間は、作ったスレッドの CPU 時間で測る（測れない JVM では経過時間）。経過時間だと、サーバーが混んでいて
 * スレッドが待たされただけでも断ってしまうため。
 *
 * ランタイム（Endive）のパースと検証は途中で止められないので、その間は [check] を呼べない。
 * そこにかかる時間は、[ModuleLimits] の大きさと手間の上限で抑え、終わった後の [check] で超えていれば断る。
 * ただし、最後の一番重い段（ランタイムの `load`。パース・検証・コンパイル）だけは、入る直前に [check] し、入った後は超えても結果を使う
 * （#1214。費用はもう払っていて、捨てても次に頼まれたときに同じ費用を払い直すだけなので）。
 * コンポーネントの wasm-tools の検証だけは、別のスレッド（[ValidationWatchdog]）が時間を見て割り込み、途中で止める（#666）。
 */
internal class LoadDeadline(
    /** 上限（ナノ秒） */
    val limitNanos: Long,
    /** CPU 時間の時計（テストで差し替える）。`null` なら経過時間で測る。既定は、このスレッドの CPU 時間（測れなければ `null`） */
    cpuClock: (() -> Long)? = cpuClock(),
) {
    private val clock: () -> Long = cpuClock ?: WALL

    /** CPU 時間で測っているか（`false` なら経過時間） */
    val usesCpuTime: Boolean = clock !== WALL

    private val start = clock()

    /** 使った時間（ナノ秒） */
    val elapsedNanos: Long get() = clock() - start

    /** 上限までの残り（ナノ秒。超えていれば負） */
    val remainingNanos: Long get() = limitNanos - elapsedNanos

    /** 上限を超えていたら [WasmLoadTimeoutException] を投げる。[phase] はメッセージに入れる、今していること */
    @Throws(WasmLoadTimeoutException::class)
    fun check(phase: String) {
        val elapsed = elapsedNanos
        if (elapsed > limitNanos) throw exceeded(phase, elapsed)
    }

    /**
     * 上限を超えたときの例外（[check] と同じメッセージ）。[elapsed] は使った時間（ナノ秒）。
     * [ValidationWatchdog] が途中で止めたときに、呼んだ側がこれを投げる
     */
    fun exceeded(phase: String, elapsed: Long = elapsedNanos, cause: Throwable? = null): WasmLoadTimeoutException =
        WasmLoadTimeoutException("WASM の検証が時間の上限（${limitNanos / 1_000_000} ms）を超えた（$phase、${elapsed / 1_000_000} ms）", cause)

    internal companion object {
        /** 経過時間の時計（[usesCpuTime] の見分けに使う） */
        private val WALL: () -> Long = System::nanoTime

        /** 呼んだスレッドの CPU 時間を測る時計。測れなければ `null`（Endive のコンパイルのやり直しの時間にも使う） */
        fun cpuClock(): (() -> Long)? = try {
            val bean: ThreadMXBean = ManagementFactory.getThreadMXBean()
            if (bean.isCurrentThreadCpuTimeSupported && bean.isThreadCpuTimeEnabled) {
                { bean.currentThreadCpuTime }
            } else {
                null
            }
        } catch (e: Exception) {
            null
        } catch (e: LinkageError) {
            // java.management が無い実行環境
            null
        }
    }
}
