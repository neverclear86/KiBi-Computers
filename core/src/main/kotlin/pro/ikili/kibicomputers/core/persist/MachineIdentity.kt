package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.core.kernel.sched.FairShareGroup
import java.io.IOException
import java.util.UUID

/**
 * マシンの持ち主の位置（ディメンションの ID と座標。#81）。`owner.bin` と索引（[MachineIdIndex]）に入る。
 *
 * @property dimension ディメンションの ID（`minecraft:overworld` など）
 */
@ApiStatus.Internal
public data class MachineOwner(
    public val dimension: String,
    public val x: Int,
    public val y: Int,
    public val z: Int,
) {
    override fun toString(): String = "$dimension($x, $y, $z)"
}

/**
 * 確定したマシンの ID（#81）。ブロックエンティティの NBT に `MachineId`・`SaveGeneration`・`OwnerEpoch` として書く。
 *
 * @property id 変わらない ID（ディレクトリ `<uuid>/` の名前）
 * @property generation NBT が指す世代（最後に書いた世代ファイル。まだ書いていなければ 0）
 * @property epoch 持ち主の epoch（`owner.bin` と照らす）
 */
@ApiStatus.Internal
public data class MachineIdentity(
    public val id: UUID,
    public val generation: Long,
    public val epoch: Long,
)

/** 世代と epoch の範囲（#81） */
@ApiStatus.Internal
public object MachineIdentityLimits {
    /** 世代と epoch の上限（2^62）。0 以上これ以下だけを受け入れる */
    public const val MAX_COUNTER: Long = 1L shl 62

    /** [value] が世代・epoch の範囲（0 以上 [MAX_COUNTER] 以下）か */
    @JvmStatic
    public fun isValidCounter(value: Long): Boolean = value in 0..MAX_COUNTER
}

/** [MachineSaveStore.claim] の判定（#81、ADR 0081） */
@ApiStatus.Internal
public enum class ClaimResult {
    /** 自分が持ち主（`owner.bin` がなければ自分を持ち主として覚え、次の [MachineSaveStore.submit] が最初の世代の前に書く。#585） */
    KEPT,

    /** 持ち主の位置が違い、NBT の epoch が記録以上だったので引き取った（epoch + 1） */
    TAKEN_OVER,

    /** 索引に、同じ UUID の別の読み込み済みのブロックエンティティがいる → 新しい UUID */
    NEW_ID_DUPLICATE_LOADED,

    /** 古い写し（NBT の epoch が記録より小さい）→ 新しい UUID */
    NEW_ID_STALE,

    /** NBT の値が検査に外れた・引き取る epoch が上限 → 新しい UUID */
    NEW_ID_INVALID,

    /** `owner.bin` が壊れている・読めなかった（書き込みの仕事を待ちきれなかったときも）→ 新しい UUID（claim は `owner.bin` を書かない） */
    NEW_ID_UNREADABLE,
    ;

    /** 新しい UUID にした（冷えた起動） */
    public val isNewId: Boolean get() = this != KEPT && this != TAKEN_OVER
}

/**
 * [MachineSaveStore.claim] の結果。
 *
 * @property identity 確定した ID。claim は `owner.bin` を書かない（#585。次の [MachineSaveStore.submit] が書く）ので、今は常に非 `null`（型は互換のために `null` を許す）
 * @property result 判定
 */
@ApiStatus.Internal
public class Claim(
    public val identity: MachineIdentity?,
    public val result: ClaimResult,
) {
    override fun toString(): String = "Claim($result, $identity)"
}

/**
 * 待ちにした claim の結果（[MachineSaveStore.pollDeferredClaims]。#869）。
 *
 * @property key [MachineSaveStore.claimOrDefer] に渡した鍵
 * @property claim 確定した結果（索引にも入っている）
 */
@ApiStatus.Internal
public class DeferredClaim(
    public val key: Any,
    public val claim: Claim,
) {
    override fun toString(): String = "DeferredClaim($key, $claim)"
}

/**
 * [MachineSaveStore.write] の結果。
 *
 * @property identity 書いた後の ID（世代は書いた世代）
 * @property reassigned 書く前の確かめで、新しい UUID に振り直した
 * @property writes 実際に行った書き込み（fsync）の回数（世代ファイル 1 回 + 振り直した `owner.bin` の回数）
 * @property encodeNanos 符号化（[MachineSnapshotSource.build] と、バイト列にするところ）にかかった時間（ナノ秒。負荷試験用。#553）
 * @property fileWriteNanos ファイルの書き込み（世代ファイルと、振り直した `owner.bin` の tmp → fsync → rename）にかかった時間（ナノ秒。#553）
 * @property fileBytes 書いた世代のファイルの大きさ（バイト）
 * @property tmpfsBytes 世代のファイルの `TMPFS` 節の中身の大きさの合計（バイト。節の見出しは数えない）
 * @property delta 差分の世代を書いた（#83）
 */
@ApiStatus.Internal
public class WriteResult(
    public val identity: MachineIdentity,
    public val reassigned: Boolean,
    public val writes: Int,
    public val encodeNanos: Long = 0,
    public val fileWriteNanos: Long = 0,
    public val fileBytes: Int = 0,
    public val tmpfsBytes: Int = 0,
    public val delta: Boolean = false,
) {
    override fun toString(): String =
        "WriteResult($identity, reassigned=$reassigned, writes=$writes, encode=${encodeNanos}ns, fileWrite=${fileWriteNanos}ns, " +
            "$fileBytes bytes, tmpfs $tmpfsBytes bytes, delta=$delta)"
}

/** [MachineSaveStore.markChunkGeneration] の結果（#81） */
@ApiStatus.Internal
public enum class ChunkMarkResult {
    /** 印が進み、残さない世代ファイルを消した */
    ADVANCED,

    /** 印を戻した（ファイルは消さない） */
    MOVED_BACK,

    /** 同じ値（ファイルは消さない） */
    UNCHANGED,

    /** 位置が持ち主と違う。印もファイルも変えない */
    NOT_OWNER,

    /** その UUID の `owner.bin` を覚えていない。印もファイルも変えない */
    UNKNOWN_ID,
}

/**
 * 世代と UUID が決まってから、書き出す中身を作る（書く前の確かめで振り直したときに、UUID を入れ直すため。#81）。
 */
@ApiStatus.Internal
public fun interface MachineSnapshotSource {
    /** [id]・[generation] の保存データを作る。[modVersion] は書き出す MOD のバージョン */
    public fun build(id: UUID, generation: Long, modVersion: String): MachineSnapshot

    /**
     * 差分の写しなら、指す基準（#83。[build] が作る保存データの [MachineSnapshot.deltaBase] と同じ）。全体の写しなら `null`。
     * [MachineSaveStore.write] は、これが置き場の覚えている基準と合わなければ何も書かずに [DeltaBaseUnavailableException] を投げる
     */
    public val deltaBase: DeltaBase? get() = null

    /**
     * 置き場が [id] の世代 [generation] のファイルを書けた後に呼ぶ（#83。全体保存なら、マシンのプロセスの基準を進める）。
     * [id] は書いたファイルの UUID（振り直した後なら新しい UUID）
     */
    public fun committed(id: UUID, generation: Long) {}

    /**
     * 書き込み待ちの間に持つ写しの大きさの見積もり（バイト。#84。書き込み待ちのメモリの上限に使う）。
     * [build] は書き込みのスレッドで呼ばれ、[committed] はメインスレッド（[MachineSaveStore.pollCompleted] の中）で呼ばれる
     */
    public val estimatedBytes: Long get() = 0

    /** [build] が作る保存データが指すモジュール（重複を除く。#1285）。置き場は、世代のファイルより先にこれを書く */
    public val modules: List<SavedModule> get() = emptyList()

    /** 写した台の公平の組（持ち主。#1285）。保存データの総量をこの組に数える */
    public val fairShareGroup: FairShareGroup get() = FairShareGroup.NONE
}

/**
 * 差分の世代が指す基準（#83、ADR 0083）。`DELTA_BASE` 節の中身（世代・ファイルの長さ・CRC32C）と、外枠の UUID。
 *
 * @property id 基準の UUID（差分の世代の UUID と同じ）
 * @property generation 基準の世代
 * @property fileLength 基準のファイルの長さ（バイト）
 * @property crc32c 基準のファイルの CRC32C
 */
@ApiStatus.Internal
public data class DeltaBase(
    public val id: UUID,
    public val generation: Long,
    public val fileLength: Long,
    public val crc32c: Int,
)

/**
 * 差分の写しの基準が、置き場の覚えている基準と合わない（#83。[MachineSaveStore.submit] が何も入れずに投げる）。
 * [MachineSaveStore.captureAndSubmit] は、全体の写しを取り直して入れる
 */
@ApiStatus.Internal
public class DeltaBaseUnavailableException(message: String) : IOException(message)

/**
 * 写しを取る（#83。[MachineSaveStore.captureAndSubmit] が呼ぶ）
 */
@ApiStatus.Internal
public fun interface SnapshotCapturer {
    /**
     * [deltaBase] を基準に取り出す（`null` なら全体）。[retry] なら、止めている間に取り出し済みでも取り出す（取り直し）。
     * 取り出せなければ、断った理由（#1098。[CaptureAttempt.Transient] は待てば写せる、[CaptureAttempt.Declined] は待っても写せない）
     */
    public fun capture(deltaBase: DeltaBase?, retry: Boolean): CaptureAttempt<MachineSnapshotSource>
}

/**
 * 読んだ世代のファイル（#83。[MachineSaveStore.readGeneration]）
 *
 * @property snapshot 中身
 * @property fileLength ファイルの長さ
 * @property crc32c ファイルの CRC32C
 */
@ApiStatus.Internal
public class StoredSnapshot(
    public val snapshot: MachineSnapshot,
    public val fileLength: Long,
    public val crc32c: Int,
) {
    /** これを基準として指す [DeltaBase] */
    public fun asDeltaBase(): DeltaBase = DeltaBase(snapshot.machineId, snapshot.generation, fileLength, crc32c)
}

/**
 * [MachineSaveStore.submit] で予約した書き込み（#84、ADR 0084）。
 *
 * @property identity 書き込みが終われば NBT に書く値（世代は予約したもの。振り直したなら新しい UUID）
 * @property reassigned 予約の時点の確かめで、新しい UUID に振り直した（`current` があって、持ち主が合わなかった）
 * @property writes 書き込み（fsync）の回数の見積もり（新しい UUID の `owner.bin` を書くなら 2）
 * @property estimatedBytes 書き込み待ちの写しの大きさの見積もり（バイト。[MachineSnapshotSource.estimatedBytes]）
 * @property deltaBase 差分の世代なら指す基準
 * @property tag 完了で返す呼び出し側の印（ケースなど）
 */
@ApiStatus.Internal
public class PendingSave(
    public val identity: MachineIdentity,
    public val reassigned: Boolean,
    public val writes: Int,
    public val estimatedBytes: Long,
    public val deltaBase: DeltaBase?,
    public val tag: Any?,
) {
    override fun toString(): String = "PendingSave($identity, reassigned=$reassigned, writes=$writes, $estimatedBytes bytes, base=${deltaBase?.generation})"
}

/**
 * 終わった書き込み（#84。[MachineSaveStore.pollCompleted] が返す）。[result] か [error] のどちらか。
 * 走らせなかった仕事（閉じた後に入れた・使えない ID の後続）と、断った世代（[refusal]）も [error] で返る。予約1つにつき、完了は必ず1つ返る
 *
 * @property pending 予約
 * @property result 書けたときの結果
 * @property error 書けなかったときの理由
 */
@ApiStatus.Internal
public class SaveCompletion(
    public val pending: PendingSave,
    public val result: WriteResult?,
    public val error: IOException?,
) {
    init {
        require((result == null) != (error == null)) { "結果か理由のどちらか一方" }
    }

    /** 書けた */
    public val succeeded: Boolean get() = result != null

    /** 総量か空きの上限のために断ったなら、その理由（#1285）。書けた・ほかの理由で書けなかったなら `null` */
    public val refusal: SaveRefusal? get() = (error as? SaveRefusedException)?.refusal

    override fun toString(): String = if (result != null) "SaveCompletion($result)" else "SaveCompletion(${pending.identity} failed: $error)"
}

/**
 * [MachineSaveStore.captureAndSubmit] の結果（#84）
 *
 * @property pending 予約した書き込み
 * @property captureNanos 取り出しにかかった時間（取り直したら、その分も足す）
 * @property retried 基準が使えず、全体を取り直した
 */
@ApiStatus.Internal
public class CaptureSubmitResult(
    public val pending: PendingSave,
    public val captureNanos: Long,
    public val retried: Boolean,
) {
    override fun toString(): String = "CaptureSubmitResult($pending, capture=${captureNanos}ns, retried=$retried)"
}

/**
 * 書き込みの完了を、ケースの NBT に書く ID（[identity]）に採るか（#84、ADR 0084 の「完了の扱い」）。
 *
 * 1. [completed] の UUID が今の ID（[current]。書き込み中ならその予約の ID）と違えば採らない（壊した・登録し直した後の遅れた完了など）
 * 2. そうでなく、[identity] が `null` か UUID が違えば（新しい台・振り直しの完了）、世代を比べずに採る
 *    （振り直した UUID は世代 0 から始まるので、元の UUID の世代とは比べない）
 * 3. そうでなく（同じ UUID）、世代が [identity] より大きいときだけ採る
 *
 * @param identity ケースが今 NBT に書く ID
 * @param current ケースの今の ID（`予約中の ID ?: identity`）
 * @param completed 書けた世代の ID
 */
@ApiStatus.Internal
public fun adoptsCompletion(identity: MachineIdentity?, current: MachineIdentity?, completed: MachineIdentity): Boolean {
    if (current == null || completed.id != current.id) return false
    if (identity == null || identity.id != completed.id) return true
    return completed.generation > identity.generation
}

/**
 * 差分の写しを頼まれたとき、全体の写しに切り替えるかの規則（#83、#668、ADR 0083 の規則 3）。
 *
 * 「変わった区画」は、基準に全体の形で入っているプロセスでは基準から変わった区画、ほかのプロセスでは書き換えた区画すべて。
 * 「書き換えた区画」は全プロセスの書き換えた区画（数え方は `Machine` の取り出し）。
 * 「基準なしの区画」は、基準に入っていない（区画を数えられる）プロセスの書き換えた区画。差分の写しの中では、そのプロセスは毎回
 * 全体の形で写され、基準を付け直せるのは全体の写しだけなので、下限は基準なしの区画がないときにだけ効かせる。
 *
 * @property changedRatio 「変わった区画 ÷ 書き換えた区画」の境目。これを**超えたら**全体（ちょうどなら差分）
 * @property minChangedChunks 変わった区画の数の下限。基準なしの区画がなく、変わった区画が**これ以下なら**、比を見ずに差分。
 *   0 なら比だけで決める
 */
@ApiStatus.Internal
public data class FullSaveRule @JvmOverloads constructor(
    public val changedRatio: Double = MachineSaveConfig.DEFAULT_FULL_SAVE_CHANGED_RATIO,
    public val minChangedChunks: Long = MachineSaveConfig.DEFAULT_FULL_SAVE_MIN_CHANGED_CHUNKS,
) {
    init {
        require(changedRatio in 0.0..1.0) { "全体保存に切り替える比は 0 以上 1 以下" }
        require(minChangedChunks >= 0) { "全体保存に切り替える区画の下限は 0 以上" }
    }

    /**
     * 変わった区画が [changed]（基準なしの区画 [unbased] を含む）、書き換えた区画が [total] のとき、全体の写しにするか。
     * [unbased] が 0 で [changed] が [minChangedChunks] 以下なら `false`。そうでなければ `changed / total` が [changedRatio] を超えたら
     * `true`（[total] が 0 なら比は 0）。[unbased] が 1 以上なら下限は効かない（全体の写しでしか基準を付け直せないため。#668）
     */
    @JvmOverloads
    public fun isFull(changed: Long, total: Long, unbased: Long = 0): Boolean {
        if (unbased <= 0L && changed <= minChangedChunks) return false
        val ratio = if (total <= 0L) 0.0 else changed.toDouble() / total
        return ratio > changedRatio
    }

    public companion object {
        /** 仮の既定値の規則 */
        @JvmField
        public val DEFAULT: FullSaveRule = FullSaveRule()
    }
}

/**
 * 待機点保存の仮の値（#81。確定は #251）。
 *
 * @property autosavePeriodTicks 自動保存の周期（tick）
 * @property autosaveQuiesceTicks 自動保存で、止めてから取り出せる（[SaveReadiness.isCapturable]）ようになるまで待つ上限（tick）
 * @property autosaveWritesPerTick 自動保存で tick ごとに書き込みに回す回数の予算。`owner.bin` を書く台（ID を振る台・claim が受け入れてまだ書いていない台）は 2 と数える。
 *   書き込み（符号化・圧縮・fsync）は書き込みのスレッドで行う（#84）ので、メインスレッドのコストは取り出しだけ。
 *   仮の値 4（#84。確定は #251）。1,000 台の一巡は、ID を振る初回で約 500 tick、2回目から約 250 tick（周期 6000 tick より短い）
 * @property unloadWaitBudgetMillis チャンクのアンロードで、tick ごとに待機点を待つ時間の合計の上限
 * @property stopQuiesceMillis サーバーの停止で、全台が待機点に来るのを待つ上限
 * @property fullSaveChangedRatio 差分の世代を書く代わりに全体保存にする、「基準から変わった区画の数 ÷ 書き換えた区画の数」の境目（#83）。
 *   これを超えたら全体保存。仮の値 0.5（確定は #251）
 * @property fullSaveMinChangedChunks 全体保存に切り替えるのに要る、変わった区画（4 KiB）の数の下限（#668）。変わった区画の合計が
 *   これ以下なら、比を見ずに差分にする（[FullSaveRule]）。ただし、基準に入っていないプロセス（基準の後に起こしたもの、復元の直後のもの）が
 *   いるときは下限を見ず、比だけで決める（全体の写しでしか基準を付け直せないため）。0 なら比だけで決める（#668 より前と同じ）。
 *   仮の値 64 = 256 KiB（確定は #251）
 * @property writerMaxPendingBytes 書き込み待ちの写しの見積もりの合計の上限（バイト。#84）。これ以上なら、自動保存は次の tick に回し、
 *   アンロード・停止は書き込みのスレッドが進むのを待つ。仮の値 256 MiB（確定は #251）
 * @property writerFlushMillis 書き込みのスレッドを待つ上限（ミリ秒。#84）: 停止の `flush`・スレッドの join、アンロード・停止の
 *   メモリの上限の待ち（チャンク・停止全体で共有）、claim がその ID の仕事を待つ上限。仮の値 30 秒
 * @property restoresPerTick チャンクの読み込みで、tick ごとに復元（#85）を始める台数の上限。読み・復号・インスタンスの作り直しは
 *   起動用のスレッドなので、メインスレッドのコストは始める手間だけ。仮の値 16（確定は #251）
 * @property maxSavedBytesPerOwner 1 人の持ち主（公平の組）の台の、保存データ（世代のファイルとモジュール）の合計の上限（バイト。#1285）。
 *   0 は上限なし。仮の値 2 GiB（確定は #251）
 */
@ApiStatus.Internal
public data class MachineSaveConfig @JvmOverloads constructor(
    public val autosavePeriodTicks: Long = 6000,
    public val autosaveQuiesceTicks: Int = 4,
    public val autosaveWritesPerTick: Int = 4,
    public val unloadWaitBudgetMillis: Long = 50,
    public val stopQuiesceMillis: Long = 500,
    public val fullSaveChangedRatio: Double = DEFAULT_FULL_SAVE_CHANGED_RATIO,
    public val writerMaxPendingBytes: Long = DEFAULT_WRITER_MAX_PENDING_BYTES,
    public val writerFlushMillis: Long = DEFAULT_WRITER_FLUSH_MILLIS,
    public val restoresPerTick: Int = 16,
    public val fullSaveMinChangedChunks: Long = DEFAULT_FULL_SAVE_MIN_CHANGED_CHUNKS,
    public val maxSavedBytesPerOwner: Long = DEFAULT_MAX_SAVED_BYTES_PER_OWNER,
) {
    init {
        require(maxSavedBytesPerOwner >= 0) { "持ち主ごとの保存データの上限は 0 以上" }
        require(autosavePeriodTicks > 0) { "自動保存の周期は 1 以上" }
        require(autosaveQuiesceTicks > 0) { "待つ tick は 1 以上" }
        require(autosaveWritesPerTick > 0) { "書き込みの予算は 1 以上" }
        require(unloadWaitBudgetMillis >= 0) { "アンロードの待ちの予算は 0 以上" }
        require(stopQuiesceMillis >= 0) { "停止の待ちは 0 以上" }
        require(fullSaveChangedRatio in 0.0..1.0) { "全体保存に切り替える比は 0 以上 1 以下" }
        require(writerMaxPendingBytes > 0) { "書き込み待ちの上限は 1 以上" }
        require(writerFlushMillis >= 0) { "書き込みのスレッドを待つ上限は 0 以上" }
        require(restoresPerTick > 0) { "復元を始める台数は 1 以上" }
        require(fullSaveMinChangedChunks >= 0) { "全体保存に切り替える区画の下限は 0 以上" }
    }

    /** 全体か差分かを決める規則（#83、#668） */
    public val fullSaveRule: FullSaveRule get() = FullSaveRule(fullSaveChangedRatio, fullSaveMinChangedChunks)

    public companion object {
        /** [fullSaveChangedRatio] の仮の既定値（#83。確定は #251） */
        public const val DEFAULT_FULL_SAVE_CHANGED_RATIO: Double = 0.5

        /**
         * [fullSaveMinChangedChunks] の仮の既定値（#668。確定は #251）。64 区画 = 256 KiB。標準 OS の init と sh だけの台が
         * 1 行のコマンドで変える区画（十数区画。ADR 0083 の付録）に、余裕を持たせた数
         */
        public const val DEFAULT_FULL_SAVE_MIN_CHANGED_CHUNKS: Long = 64

        /** [writerMaxPendingBytes] の仮の既定値（256 MiB。#84） */
        public const val DEFAULT_WRITER_MAX_PENDING_BYTES: Long = 256L * 1024 * 1024

        /**
         * [maxSavedBytesPerOwner] の仮の既定値（2 GiB。#1285。確定は #251）。標準 OS の 1,000 台の 1 世代は約 93 MiB
         * （`docs/load-test.md`）なので、1 人が 1,000 台を持っても、残る世代（数個）の分では当たらない
         */
        public const val DEFAULT_MAX_SAVED_BYTES_PER_OWNER: Long = 2048L * 1024 * 1024

        /** [writerFlushMillis] の仮の既定値（30 秒。#84） */
        public const val DEFAULT_WRITER_FLUSH_MILLIS: Long = 30_000

        /** 仮の既定値 */
        @JvmField
        public val DEFAULT: MachineSaveConfig = MachineSaveConfig()
    }
}
