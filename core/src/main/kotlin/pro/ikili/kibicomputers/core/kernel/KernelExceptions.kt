package pro.ikili.kibicomputers.core.kernel

import pro.ikili.kibicomputers.core.kernel.sched.ThreadHoldQuota

/**
 * プロセスが止められた（停止の印、割り込み）。プロセスのスレッドで投げ、そのプロセスを `KILLED` で終える。
 *
 * WASM の例外ではないので、WASM の中では捕まえられない（#34 の規約）。ABI 層も捕まえない。
 */
internal class ProcessKilledException(cause: Throwable? = null) : RuntimeException("プロセスが止められた", cause)

/** プロセスの数・スレッドの数などの上限を超えた。ABI 層がエラーに直す（#45）。 */
internal class ResourceLimitException(message: String) : RuntimeException(message)

/**
 * スレッドを持つ待ちの枠を取れなかった（#1266）。待たずに、このプロセスだけを `CRASHED` で終える。
 *
 * [ResourceLimitException] とは分ける（ABI 層が errno に直すと、プロセスが終わらずに枠なしで進むため）。ABI 層は捕まえない。
 */
internal class ThreadHoldRefusedException(val refusal: ThreadHoldQuota.Refusal) :
    RuntimeException("スレッドを持つ待ちの枠を取れない（${refusal.stage.label} の上限 ${refusal.limit}）")

/** カーネル自身の不整合。投げる前に、そのマシンを `CRASHED` にしてある。 */
internal class KernelInconsistencyException(message: String) : IllegalStateException(message)
