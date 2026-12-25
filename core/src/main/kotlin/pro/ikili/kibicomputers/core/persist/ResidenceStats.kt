package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus

/**
 * [MachineResidences] の数え口（負荷試験・GameTest 用）。メインスレッドだけで読み書きする。
 * 予約と完了を 1 件ずつ記録したいとき（負荷試験）は、[recordSubmit]・[recordCompletion] を足して作る
 */
@ApiStatus.Internal
public open class ResidenceStats {
    /** 復元（#85）を始めた台のうち、保存した世代から戻そうとした数 */
    public var restoresFromSave: Long = 0

    /** 復元を始めた台のうち、最初から冷えた起動にした数（ID がない・新しい ID） */
    public var restoresColdStart: Long = 0

    /** 保存した世代から戻せた数 */
    public var restored: Long = 0

    /**
     * 冷えた起動の知らせ（[RestoreOutcome.COLD_BOOT]）の数。戻せずに冷えた起動にした台と、最初から冷えた起動にした台
     * （[restoresColdStart]。ID がない・新しい ID。#1221）の両方を含む
     */
    public var restoreFallbacks: Long = 0

    /** [restoreFallbacks] のうち、保存データを書いた MOD のバージョンが今のものと違ったもの（#88） */
    public var restoreVersionMismatches: Long = 0

    /** アンロード・降格で取り出して書いた台の数 */
    public var unloadCaptures: Long = 0

    /** アンロード・降格で行った書き込み（fsync）の回数 */
    public var unloadWrites: Long = 0

    /** 自動保存で書き込みに回した回数（tick ごとの最大） */
    public var autosaveMaxTickWrites: Int = 0

    /** 自動保存で書いた台の数（周期をまたいだ合計） */
    public var autosaveWritten: Long = 0

    /** 自動保存で飛ばした台の数（周期をまたいだ合計） */
    public var autosaveSkipped: Long = 0

    /**
     * 周期の数え口で自動保存の一巡を始めた回数。[reset] では戻さない
     * （負荷試験が、一巡が始まった tick を前の呼び出しとの差で知るため。#834）
     */
    public var autosaveCycleStarts: Long = 0

    /** 終わった自動保存の周期の、一巡にかかった tick 数（古い順） */
    public val autosaveCycleTicks: MutableList<Int> = ArrayList()

    /** 自動保存で、取り出して書き込みに回すのにかかった時間の合計（ナノ秒。メインスレッド。#84 から書き込みは含まない） */
    public var autosaveWriteNanos: Long = 0

    /** 自動保存で、取り出せると見た後の取り出しの時に TRANSIENT で、次の tick に取り直した回数（#1035） */
    public var autosaveTransientRetries: Long = 0

    /** 自動保存で、書き込み待ちの上限のために次の tick に回した回数（#84） */
    public var autosaveNoCapacity: Long = 0

    /** 保存（自動保存・アンロード・停止）で、取り出し（カーネルロックの中。メインスレッド）にかかった時間の合計（ナノ秒。#553） */
    public var captureNanos: Long = 0

    /**
     * 保存で、符号化（写しを保存データのバイト列にする。区画の圧縮を含む）にかかった時間の合計（ナノ秒。#553）。
     * 書き込みのスレッドで測り、完了を受け取ったときに足す（#84）
     */
    public var encodeNanos: Long = 0

    /**
     * 保存で、ファイルの書き込み（tmp → fsync → rename。世代ファイルと、振った `owner.bin`）にかかった時間の合計（ナノ秒。#553）。
     * 書き込みのスレッドで測り、完了を受け取ったときに足す（#84）
     */
    public var fileWriteNanos: Long = 0

    /** 書いた全体の世代の数（#83） */
    public var fullSaves: Long = 0

    /** 書いた差分の世代の数（#83） */
    public var deltaSaves: Long = 0

    /** 差分の基準が使えず、全体を取り直して書いた回数（#83） */
    public var deltaRetries: Long = 0

    /** 書けなかった書き込みの数（#84） */
    public var saveFailures: Long = 0

    /** 書き込み待ちの仕事の数の最大（予約の直後に見る。#84） */
    public var maxPendingCount: Int = 0

    /** 書き込み待ちの写しの見積もりの合計の最大（予約の直後に見る。#84） */
    public var maxPendingBytes: Long = 0

    /** アンロード・降格・停止で、取り出しの前に書き込み待ちの上限を確かめた台の数（#84） */
    public var capacityChecks: Long = 0

    /** そのうち、上限で待った台の数（#84） */
    public var capacityWaits: Long = 0

    /** 上限で待った時間の合計（ナノ秒。#84） */
    public var capacityWaitNanos: Long = 0

    /** 上限の待ちが期限を過ぎた回数（#84） */
    public var capacityTimeouts: Long = 0

    /** 消えた台（アンロード済み・壊した）への完了の数（#84。数えるだけ） */
    public var completionsForGone: Long = 0

    /*
     * tick の始めの区間ごとの時間の累計（ナノ秒）と、受け取った完了の数の累計（#600）。
     * 負荷試験が長い tick の内訳を出すのに、tick ごとの増分を取る。[reset] では戻さない（増分だけを使う）
     */

    /** 書き込みの完了と claim の確定の受け取り（毎 tick の始めの分だけ） */
    public var completionTickNanos: Long = 0

    /** マシンの管理の tick */
    public var managerTickNanos: Long = 0

    /** 自動保存の tick（取り出しと予約を含む） */
    public var autosaveTickNanos: Long = 0

    /** 受け取った完了の数（どこから受け取ったかによらない） */
    public var completionsReceived: Long = 0

    /** 書き込みを予約した。[store] は今の置き場 */
    public open fun recordSubmit(submitted: CaptureSubmitResult, store: MachineSaveStore?) {
        captureNanos += submitted.captureNanos
        if (submitted.retried) deltaRetries++
        if (store == null) return
        maxPendingCount = maxOf(maxPendingCount, store.pendingCount)
        maxPendingBytes = maxOf(maxPendingBytes, store.pendingBytes)
    }

    /** 書き込みの完了（書けた・書けなかった）を受け取った。台に返す前に呼ぶ */
    public open fun recordCompletion(completion: SaveCompletion) {
        val result = completion.result
        if (result == null) {
            saveFailures++
            return
        }
        encodeNanos += result.encodeNanos
        fileWriteNanos += result.fileWriteNanos
        if (result.delta) deltaSaves++ else fullSaves++
    }

    /** 復元を始めた。[fromSave] は保存元があるか */
    public fun recordRestoreStart(fromSave: Boolean) {
        if (fromSave) restoresFromSave++ else restoresColdStart++
    }

    /** 復元が終わった */
    public fun recordRestoreFinished(outcome: RestoreOutcome, cause: ColdBootCause?) {
        when (outcome) {
            RestoreOutcome.RESTORED -> restored++
            RestoreOutcome.COLD_BOOT -> {
                restoreFallbacks++
                if (cause == ColdBootCause.MOD_VERSION) restoreVersionMismatches++
            }
            RestoreOutcome.CANCELLED -> {}
        }
    }

    /** 数え直す（戻さないと書いたもののほか） */
    public open fun reset() {
        restoresFromSave = 0
        restoresColdStart = 0
        restored = 0
        restoreFallbacks = 0
        restoreVersionMismatches = 0
        unloadCaptures = 0
        unloadWrites = 0
        autosaveMaxTickWrites = 0
        autosaveWritten = 0
        autosaveSkipped = 0
        autosaveCycleTicks.clear()
        autosaveWriteNanos = 0
        autosaveTransientRetries = 0
        autosaveNoCapacity = 0
        captureNanos = 0
        encodeNanos = 0
        fileWriteNanos = 0
        fullSaves = 0
        deltaSaves = 0
        deltaRetries = 0
        saveFailures = 0
        maxPendingCount = 0
        maxPendingBytes = 0
        capacityChecks = 0
        capacityWaits = 0
        capacityWaitNanos = 0
        capacityTimeouts = 0
        completionsForGone = 0
    }
}
