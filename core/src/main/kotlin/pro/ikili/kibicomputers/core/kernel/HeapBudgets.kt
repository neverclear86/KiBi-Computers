package pro.ikili.kibicomputers.core.kernel

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.core.runtime.validation.ModuleLimits

/**
 * サーバーのヒープの枠を、最大ヒープ [maxHeapBytes] と設定から計算する 1 つの場所（#1290。原則 7。表は `docs/design/resources.md`）。
 * 値はどれも仮（確定は #251）。JVM の今の状態は読まない（同じ引数ならいつも同じ値）。
 *
 * 枠どうしは別々に数えるので、合わせて最大ヒープを超えうる。超える設定は、起動時に [summary] を警告で出して知らせる
 * （ゲストの RAM の既定を下げて収めるのは #1323）
 */
@ApiStatus.Internal
public class HeapBudgets internal constructor(
    public val maxHeapBytes: Long,
    /** 全マシンの RAM の合計の上限（[SchedulerConfig.totalMemoryBytes]） */
    public val guestRamBytes: Long,
    /** どのマシンも使っていないプログラムの、残しておく分の上限（[SchedulerConfig.programCacheBytes]） */
    public val programCacheBytes: Long,
    compilerThreads: Int,
) {
    public constructor(maxHeapBytes: Long, config: SchedulerConfig) :
        this(maxHeapBytes, config.totalMemoryBytes, config.programCacheBytes, config.compilerThreads)

    /** 読み込みを待つ実行ファイルのバイト数の上限（#1267） */
    public val pendingLoadBytes: Long = maxHeapBytes / 8

    /** 使われている間のプログラムが持ち続けるヒープの上限（#1164・#1267） */
    public val retainedCodeBytes: Long = maxHeapBytes / 8

    /** 数え直しの途中の状態が持つヒープの上限（#1095） */
    public val gcRecountBytes: Long = maxHeapBytes / 8

    /** 読み込みの parse が同時に使うヒープの上限（スレッドの数 × 1 件の上限。#1110） */
    public val parseBytes: Long = compilerThreads * ModuleLimits.DEFAULT_MAX_PARSE_HEAP_BYTES

    /** 全部の枠の合計。書き込み待ちの写しの上限 [savePendingBytes] は保存の設定で、動いている間も変わるので、受け取る */
    public fun totalBytes(savePendingBytes: Long): Long =
        listOf(guestRamBytes, programCacheBytes, pendingLoadBytes, retainedCodeBytes, gcRecountBytes, parseBytes, savePendingBytes)
            .fold(0L) { sum, n -> if (n > Long.MAX_VALUE - sum) Long.MAX_VALUE else sum + n }

    /** 全部の枠が同時に埋まると、最大ヒープを超えるか */
    public fun exceedsHeap(savePendingBytes: Long): Boolean = totalBytes(savePendingBytes) > maxHeapBytes

    /** 起動時のログの 1 行（英語）。最大ヒープを超えるなら、対処も書く */
    public fun summary(savePendingBytes: Long): String {
        val total = totalBytes(savePendingBytes)
        val parts = "computer RAM ${mib(guestRamBytes)}, programs in use ${mib(retainedCodeBytes)}, programs waiting to load ${mib(pendingLoadBytes)}, " +
            "GC recount ${mib(gcRecountBytes)}, program parsing ${mib(parseBytes)}, program cache ${mib(programCacheBytes)}, " +
            "saves waiting to be written ${mib(savePendingBytes)} (at startup)"
        val line = "Heap limits: ${mib(total)} MiB in total of ${mib(maxHeapBytes)} MiB max heap [MiB: $parts]"
        if (!exceedsHeap(savePendingBytes)) return line
        return "$line. The server can run out of memory if they all fill up at once; raise the max heap (-Xmx) or lower scheduler.totalMemoryMiB"
    }

    public companion object {
        /** [SchedulerConfig.totalMemoryBytes] の既定（最大ヒープの半分） */
        @JvmStatic
        public fun defaultGuestRamBytes(maxHeapBytes: Long): Long = maxHeapBytes / 2

        private fun mib(bytes: Long): Long = bytes / (1024 * 1024)
    }
}
