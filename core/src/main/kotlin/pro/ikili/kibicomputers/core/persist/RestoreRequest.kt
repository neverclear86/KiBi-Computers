package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.core.kernel.BootConfig
import pro.ikili.kibicomputers.core.kernel.Machine
import java.util.UUID

/**
 * 戻す保存データの在りか（#85）: 置き場 [store] の [id] の、NBT が指す世代 [generation]
 * （`claim` の後の世代。書き込み中なら予約の世代。ADR 0084 の規則 4）。
 * 実際に読む世代は [MachineSaveStore.restorableGeneration] が決める（規則 9・10）
 */
@ApiStatus.Internal
public class RestoreSource(
    public val store: MachineSaveStore,
    public val id: UUID,
    public val generation: Long,
) {
    override fun toString(): String = "RestoreSource($id, $generation)"
}

/**
 * [Machine.restore] の入力（#85、ADR 0085）。
 *
 * @property source 戻す保存データ
 * @property bootConfig 戻せなかったときの冷えた起動の設定。戻したマシンの [Machine.lastBootConfig] にもなる（ADR 0049。`reboot()` が効く）
 * @property listener 終わりの知らせ（メインスレッドで、マシンの通知の列から届く）。`null` なら、[RestoreOutcome.COLD_BOOT] では
 *   マシンが自分で [Machine.coldBootAfterRestore] を呼ぶ
 */
@ApiStatus.Internal
public class RestoreRequest @JvmOverloads constructor(
    public val source: RestoreSource,
    public val bootConfig: BootConfig,
    public val listener: RestoreListener? = null,
)

/**
 * 復元の終わりの知らせ（#85）。メインスレッドで、マシンの通知の列から1回だけ届く。
 * 保存元のない冷えた起動（ID がない・新しい ID・書き込みが終わらない。#1221）と、[Machine.restore] が受け付けなかったときは、
 * [pro.ikili.kibicomputers.core.computer.ComputerCase.startRestore] の中から同期で [RestoreOutcome.COLD_BOOT] が届く
 * （マシンの復元の経路は通らないので、`quiesce` はない。下の `quiesce` の説明は当たらない）。
 * 後段の失敗（カーネルの不整合。[pro.ikili.kibicomputers.core.kernel.MachineState.CRASHED]）では呼ばない（ADR 0085）。
 * 知らせは [Machine.close] の後も配られるので、受け手は自分の今のマシンか確かめる（ADR 0085）。
 * これが返った後に、マシンが復元の `quiesce` を閉じる（そこで初めてプロセスに step が割り当てられる）。
 * 投げた例外はログに出して捨てる（`quiesce` は閉じる。JVM の致命的なエラーは投げる。#674）
 */
@ApiStatus.Internal
public fun interface RestoreListener {
    /** [machine] の復元が [outcome] で終わった。[cause] は [RestoreOutcome.COLD_BOOT] のときの理由（ほかは `null`） */
    public fun onRestoreFinished(machine: Machine, outcome: RestoreOutcome, cause: ColdBootCause?)
}

/** 復元の結果（#85） */
@ApiStatus.Internal
public enum class RestoreOutcome {
    /** 保存した状態に戻した（マシンは [pro.ikili.kibicomputers.core.kernel.MachineState.RUNNING]） */
    RESTORED,

    /**
     * 戻せなかった（カーネルの表は空のまま）。[Machine.restore] の経路で戻せなかったときは、マシンは「冷えた起動待ち」で、
     * [Machine.coldBootAfterRestore] で [RestoreRequest.bootConfig] の起動を始める。保存元のない冷えた起動と、
     * [Machine.restore] が受け付けなかったとき（#1221）は、冷えた起動待ちを立てずに、
     * [pro.ikili.kibicomputers.core.computer.ComputerCase.startRestore] が `boot` を受け付けさせた後でこれを知らせる
     * （[Machine.coldBootAfterRestore] は `false` を返すだけ）
     */
    COLD_BOOT,

    /**
     * 取り消した（`stop()`・`close()`）。マシンは STOPPED のまま（`StateChanged` は出さない）。
     * 冷えた起動待ちになった後、知らせを配る前に取り消したときもこれ（[COLD_BOOT] は届かない。#576）
     */
    CANCELLED,
}

/** 冷えた起動にした理由（#85。ログ・数え口・テスト用） */
@ApiStatus.Internal
public enum class ColdBootCause(
    /** 冷えた起動にしたとき画面に書く理由（英語。カーネルの文言は `LANG` の前に出るので翻訳しない。#1197）。[consoleNotice] の `kibi: cold boot: ` の後ろに続く */
    public val reason: String,
) {
    /** 電源は入っていたが ID がない（一度も取り出さずに落ちた・`owner.bin` が書けない） */
    NO_IDENTITY("no saved state id"),

    /** `claim` が新しい ID を振った（`NEW_ID_*`） */
    NEW_ID("new machine id"),

    /** 期限を過ぎても、その ID の書き込みが終わらない */
    WRITES_PENDING("save not finished"),

    /** 戻せる世代がない（`restorableGeneration` が空） */
    NO_GENERATION("no saved state"),

    /** 保存データを書いた MOD のバージョンが今のものと違う（差分の基準のものを含む。#88、ADR 0088） */
    MOD_VERSION("mod version changed"),

    /** `KILLED` 節の理由が 0 以外（起動中・再起動の待ち・init を殺した写し） */
    KILLED_SECTION("saved while booting or without init"),

    /** 読めない・壊れている・`KILLED` 節が読めない・差分の基準がない・合わない */
    UNREADABLE("saved state unreadable"),

    /** モジュールが置き場にない */
    MODULE_MISSING("program missing"),

    /** 読み込み直したモジュールのハッシュが保存データと合わない・読み込めない */
    MODULE_MISMATCH("program changed"),

    /** 戻せないプロセス（ABI 層 0・p1 以外、入口と状態の組み合わせが表にない、BLOCKING のドライバー） */
    UNSUPPORTED_PROCESS("process cannot be restored"),

    /** init が終わっている・表にない */
    NO_LIVE_INIT("init was not running"),

    /** ディスク・イメージが開けない、`/tmp` の中身がない、知らないマウント */
    MOUNT("disk unavailable"),

    /** RAM が足りない（区画・テーブル・`/tmp`。プロセス・マシン・サーバー全体の RAM の勘定が確保を断った） */
    NO_MEMORY("not enough RAM"),

    /**
     * そのほかの失敗（インスタンスを作り直せない（状態が合わない・start 関数を持つ・リンクできない）、内部の例外）。
     * [Machine.restore] が復元を受け付けなかった（スケジューラが閉じた・マシンがもう動いているなど）ときも、
     * [pro.ikili.kibicomputers.core.computer.ComputerCase.startRestore] がこの理由で知らせる（#1221）
     */
    RESTORE_FAILED("restore failed"),

    /**
     * 保存データが今のマシンの上限（プロセスの数・RAM）に収まらない（#719）。コンフィグ・部品で上限を下げた後、
     * 下げる前に保存した台を戻したとき。壊れてはいない
     */
    OVER_LIMIT("saved state over the limits"),
    ;

    /** 冷えた起動にしたとき画面に書く1行（#1197） */
    public val consoleNotice: String get() = "kibi: cold boot: $reason"

    public companion object {
        /**
         * 復元の順番が来たときに、保存元を作らず最初から冷えた起動にする理由を決める（#1221、ADR 1188 の S04×E21）。
         * 保存元を作って戻すなら `null`。優先は [NO_IDENTITY] → [WRITES_PENDING] → [NEW_ID]。
         *
         * @param hasStore ID を確かめる置き場がある（ないときは ID を振れないので [NO_IDENTITY]）
         * @param hasIdentity 今の ID がある
         * @param writesTimedOut その ID の書き込みが期限までに終わらなかった
         * @param newIdUnwritten `claim` が新しい ID を振った直後で、まだ1つも書いていない（世代 0）
         */
        @JvmStatic
        public fun forColdStart(hasStore: Boolean, hasIdentity: Boolean, writesTimedOut: Boolean, newIdUnwritten: Boolean): ColdBootCause? =
            when {
                !hasStore || !hasIdentity -> NO_IDENTITY
                writesTimedOut -> WRITES_PENDING
                newIdUnwritten -> NEW_ID
                else -> null
            }
    }
}
