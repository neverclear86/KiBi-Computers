package pro.ikili.kibicomputers.core.persist

import java.util.UUID

/** claim が見る `owner.bin` の記録（覚えているもの・先読み・読んだ結果） */
internal sealed class OwnerLookup {
    /** 記録がある */
    class Found(val record: OwnerRecord) : OwnerLookup()

    /** 記録がない */
    object Missing : OwnerLookup()

    /** 読めない・壊れている（[reason] はログ用） */
    class Unreadable(val reason: String) : OwnerLookup()
}

/** 受け入れた claim の `owner.bin` をいつ書くか */
internal enum class OwnerWrite {
    /** 最初の世代の書き込みの前に書く（claim では書かない） */
    BEFORE_NEXT_GENERATION,

    /** すぐ書き込みの列に入れる */
    NOW,

    /** 前の `owner.bin` の書き込みの仕事か失敗が残っているときだけ、書き直す */
    IF_PENDING,
}

/** claim の判定（適用は [MachineSaveStore]） */
internal sealed class ClaimDecision {
    /** 新しい ID を振る。[reason] はログ用、[remember] は元の ID の、覚えておく記録（なければ何も覚えない） */
    class Reassign(val result: ClaimResult, val reason: String, val remember: OwnerRecord? = null) : ClaimDecision()

    /** NBT の ID を保つ。[record] は次の記録で、確定した epoch は [OwnerRecord.epoch] */
    class Accept(val result: ClaimResult, val record: OwnerRecord, val write: OwnerWrite) : ClaimDecision()
}

/**
 * 世代から戻すときの、試す順と消すもの（[SaveRules.planRestore]）
 *
 * @property candidates 戻す世代の候補（大きい順）。先頭から試し、中身が壊れているときだけ次へ進む（V09）。空なら戻せる世代がない（V07・V08）
 * @property hasNewer 今の世代より大きい世代がある。捨てた時間線のものなので、動き出す前に全部消す（V04・V06・V07）
 */
internal class RestorePlan(val candidates: List<Long>, val hasNewer: Boolean)

/**
 * 保存の規則の判定だけを集めた純粋な関数（#1282）。I/O をせず、状態を持たない。
 * 規則の表は `docs/design/persistence.md` の「保存の規則」で、コメントの C・V はそのマスの ID（`SaveRulesTest` がマスごとに確かめる）
 */
internal object SaveRules {
    /**
     * claim の判定のうち、`owner.bin` の記録を見ずに決まる分（値の検査と、索引の重複）。記録の取り出しには副作用と待ちがあるので、先に分ける。
     *
     * @param id [rawId] を読んだもの（読めなければ `null`）
     * @param indexed 索引にある、[id] の読み込み済みの位置
     * @return 新しい ID を振る判定。`null` なら [decideClaim] に進む（[id] は `null` でない）
     */
    fun precheckClaim(
        rawId: String?,
        id: UUID?,
        generation: Long,
        epoch: Long,
        indexed: MachineOwner?,
        self: MachineOwner,
    ): ClaimDecision.Reassign? = when {
        // C02
        id == null || !MachineIdentityLimits.isValidCounter(generation) || !MachineIdentityLimits.isValidCounter(epoch) ->
            ClaimDecision.Reassign(ClaimResult.NEW_ID_INVALID, "invalid values (id=$rawId, generation=$generation, epoch=$epoch)")
        // C03
        indexed != null && indexed != self ->
            ClaimDecision.Reassign(ClaimResult.NEW_ID_DUPLICATE_LOADED, "$id is already loaded at $indexed")
        else -> null
    }

    /** `owner.bin` の記録（[lookup]）がそろった後の claim の判定。[epoch] は NBT の値（[precheckClaim] を通ったもの） */
    fun decideClaim(id: UUID, epoch: Long, lookup: OwnerLookup, self: MachineOwner): ClaimDecision {
        val record = when (lookup) {
            // C04（確かめられずに「ない」になった C05 も、ここに来る）
            OwnerLookup.Missing ->
                return ClaimDecision.Accept(ClaimResult.KEPT, OwnerRecord(epoch, self), OwnerWrite.BEFORE_NEXT_GENERATION)
            // C12・C13
            is OwnerLookup.Unreadable ->
                return ClaimDecision.Reassign(ClaimResult.NEW_ID_UNREADABLE, "owner.bin of $id is unreadable: ${lookup.reason}")
            is OwnerLookup.Found -> lookup.record
        }
        return when {
            // C06〜C08。NBT の epoch が古いのは、引き取って owner.bin を書いた後、チャンクの保存の前に落ちたとき。記録の値に直す
            record.owner == self -> ClaimDecision.Accept(ClaimResult.KEPT, record, OwnerWrite.IF_PENDING)
            // C11
            epoch < record.epoch -> ClaimDecision.Reassign(
                ClaimResult.NEW_ID_STALE,
                "$id is a stale copy (epoch $epoch < ${record.epoch}, owner ${record.owner})",
                remember = record,
            )
            // C10
            record.epoch >= MachineIdentityLimits.MAX_COUNTER ->
                ClaimDecision.Reassign(ClaimResult.NEW_ID_INVALID, "epoch of $id cannot be advanced")
            // C09
            else -> ClaimDecision.Accept(ClaimResult.TAKEN_OVER, OwnerRecord(record.epoch + 1, self), OwnerWrite.NOW)
        }
    }

    /**
     * 戻す世代（V03〜V08。ADR 0084 の規則 9）: [onDisk]（小さい順）のうち、[generation] 以下で最大のもの。なければ `null`（冷えた起動）。
     * 掃除（規則 10）も、残す世代をこれで選ぶ
     */
    fun generationToRestore(onDisk: List<Long>, generation: Long): Long? = onDisk.lastOrNull { it <= generation }

    /** 復元（V03〜V09。#1284）: ディスクの世代 [onDisk]（小さい順）と、ケースの今の世代 [generation]（表の G）から、試す順と消すものを決める */
    fun planRestore(onDisk: List<Long>, generation: Long): RestorePlan =
        RestorePlan(onDisk.filter { it <= generation }.asReversed(), hasNewer = onDisk.any { it > generation })
}
