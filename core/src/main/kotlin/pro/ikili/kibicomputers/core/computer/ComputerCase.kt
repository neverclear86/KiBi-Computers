package pro.ikili.kibicomputers.core.computer

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.core.kernel.BootConfig
import pro.ikili.kibicomputers.core.kernel.BootFailure
import pro.ikili.kibicomputers.core.kernel.DiskSnapshot
import pro.ikili.kibicomputers.core.kernel.Machine
import pro.ikili.kibicomputers.core.kernel.MachineConfig
import pro.ikili.kibicomputers.core.kernel.MachineEnvironment
import pro.ikili.kibicomputers.core.kernel.MachineHost
import pro.ikili.kibicomputers.core.kernel.MachineState
import pro.ikili.kibicomputers.core.machine.MachineManager
import pro.ikili.kibicomputers.core.machine.MachineSlot
import pro.ikili.kibicomputers.core.machine.isFatal
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.ColdBootCause
import pro.ikili.kibicomputers.core.persist.DeltaBase
import pro.ikili.kibicomputers.core.persist.FullSaveRule
import pro.ikili.kibicomputers.core.persist.MachineSnapshotSource
import pro.ikili.kibicomputers.core.persist.RestoreListener
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.RestoreRequest
import pro.ikili.kibicomputers.core.persist.RestoreSource
import pro.ikili.kibicomputers.core.persist.SnapshotCapturer
import pro.ikili.kibicomputers.core.persist.SaveReadiness

/** コンピューター（ケース）の状態。GUI の状態表示に出す（#121）。 */
@ApiStatus.Internal
public enum class ComputerStatus {
    /** 電源が切れている */
    OFF,

    /** 動いている */
    RUNNING,

    /** 起動できない・止まった（理由は [ComputerError]） */
    ERROR,

    /** 電力が足りずに止まった（#128） */
    NO_POWER,
}

/** [ComputerStatus.ERROR] の理由。 */
@ApiStatus.Internal
public enum class ComputerError {
    /** 起動に要る部品が挿さっていない（どれかは [ComputerCase.missingParts]） */
    MISSING_PARTS,

    /** カーネルの不整合でマシンが止まった */
    CRASHED,

    /**
     * マシンを作れなかった（サーバーの停止の途中など）。マシンを作る処理や、復元を始める前の用意（接続層）が投げたときもこれにする
     * （#808）。どちらも電源の状態（[ComputerCase.poweredOn]）は変えない。復元の途中（[ComputerCase.startRestore]・
     * [ComputerCase.abandonRestore]）なら電源が入ったままなので次の読み込みで復元し直し、[ComputerCase.turnOn] なら電源は入らないまま
     */
    UNAVAILABLE,

    /** 起動に失敗した（起動できるディスクがない・init を実行できないなど。理由の詳細は画面のコンソールに出る。#641） */
    BOOT_FAILED,
}

/**
 * ケースブロック1つの電源と状態（#121）。電源ボタン・部品の抜き差し・電力の有無を、マシンの起動・停止に変える。
 *
 * - 電源を入れる（[turnOn]）と、起動に要る部品（[CaseTier.missingRequired]）がそろい、電力があれば、
 *   [MachineManager] にマシンを作る（[MachineSlot]）。そろっていなければ [ComputerStatus.ERROR]、電力がなければ
 *   [ComputerStatus.NO_POWER] にして、マシンは作らない
 * - 動いている間に起動に要る部品が抜けた・電源を入れたときにあったディスクが抜けた（[partsChanged]）・
 *   電力が尽きた（[powerLost]）ら、マシンを止める
 * - マシンが [MachineState.CRASHED] になったら [ComputerStatus.ERROR]（[ComputerError.CRASHED]）
 * - ゲストが止めた（再起動の途中でない [MachineState.STOPPED]。`poweroff`・init の終了）ら、[turnOff] と同じく
 *   マシンを外して [ComputerStatus.OFF] にする（#640）
 * - 起動に失敗した（[MachineHost.onBootFailed]。再起動・復元の後の起動を含む）ら、マシンを外して [ComputerStatus.ERROR]
 *   （[ComputerError.BOOT_FAILED]）にする（#641）
 * - ブロックエンティティの `onChunkUnloaded`・`setRemoved` で [chunkUnloaded]・[removed] を呼ぶ（[MachineSlot] と同じ）。
 *   どちらも状態を [ComputerStatus.OFF] にする
 *
 * 電源の状態（[poweredOn]）は、接続層がセーブデータ（`PoweredOn`）に書き、読み込んだら [loadPoweredOn] で戻す（#85、ADR 0085）。
 * 入っていたら、チャンクの読み込みで [beginRestore] → [startRestore] で保存した状態に戻す（戻せなければ冷えた起動）。
 * [poweredOn] が変わる出来事（ADR 0085 の表）:
 *
 * | 出来事 | [poweredOn] |
 * | --- | --- |
 * | [turnOn] でマシンを作った・[startRestore] でマシンを作った | `true` |
 * | [turnOff]・[partsChanged] で止めた・[powerLost] で止めた | `false` |
 * | マシンが CRASHED になった・ゲストが止めた（再起動の途中でない STOPPED）・起動に失敗した | `false` |
 * | 部品が足りない・電力がないので [turnOn]・[startRestore] で作れなかった | `false` |
 * | [chunkUnloaded]・[removed]・マシンを作れなかった（サーバーの停止の途中など。作る処理・復元の前の用意が投げた [abandonRestore] を含む） | 変えない |
 *
 * スレッド: メインスレッドから呼ぶ（マシンの通知もメインスレッドで届く）。
 *
 * @param K マシンのキー（[MachineManager] と同じ）
 * @property tier ケースのティア
 * @param events マシンからの通知（状態、コンソールの出力、起動の失敗、再起動）をそのまま受け取る相手。
 *   ケース自身の処理（CRASHED・起動の失敗でエラーにする、ゲストが止めたら外す）の後に呼ぶ。`null` なら渡さない（再起動の求めは、既定どおり前回の設定で起動し直す）
 * @param newRunStarting 前の走りを捨てて、新しい走りを始める直前に呼ぶ（#1284。[pro.ikili.kibicomputers.core.persist.MachineResidence.discardPreviousRun] が、保存した世代を消す仕事を入れる）。呼ぶのは、
 *   電源を入れてマシンを作った後（[turnOn]）、ゲストの再起動で起動し直す前、前の世代を全部捨てると決めた冷えた起動の前だけ。
 *   混雑・RAM・I/O・版の違いなど、ほかの理由の冷えた起動では呼ばない（前の世代に戻れるように残す）
 */
@ApiStatus.Internal
public class ComputerCase<K : Any> @JvmOverloads constructor(
    public val tier: CaseTier,
    private val events: MachineHost? = null,
    private val newRunStarting: Runnable? = null,
    private val poweredOnChanged: Runnable? = null,
) {
    private val slot = MachineSlot<K>()

    /**
     * 電源が入っている（#85。接続層がセーブデータに書く）。マシンがなくても（チャンクのアンロードの後・復元の順番待ち）`true` のことがある。
     * 変わったら、コンストラクターの `poweredOnChanged` を呼ぶ（[loadPoweredOn] では呼ばない）
     */
    public var poweredOn: Boolean = false
        private set

    /** チャンクの読み込みで復元を待っている（[beginRestore] から [startRestore]・[abandonRestore] まで） */
    public var isRestorePending: Boolean = false
        private set

    /** 今のマシンが復元の途中（[Machine.isRestoring]） */
    public val isRestoring: Boolean get() = slot.machine?.isRestoring == true

    /** 今の状態 */
    public var status: ComputerStatus = ComputerStatus.OFF
        private set

    /** [status] が [ComputerStatus.ERROR] のときの理由。ほかの状態では `null` */
    public var error: ComputerError? = null
        private set

    /** [ComputerError.MISSING_PARTS] のときに足りない部品の種類（[PartKind] の順）。ほかのときは空 */
    public var missingParts: List<PartKind> = emptyList()
        private set

    /** [ComputerError.BOOT_FAILED] のときの失敗の種類（#1197。GUI が理由を出す）。ほかのときは `null` */
    public var bootFailure: BootFailure? = null
        private set

    /**
     * 保存元から戻せず（保存元がないのを含む）冷えた起動にした理由（#1197。GUI が理由を出す）。電源を入れ直す・止まる・エラーになるまで残る。
     * 戻せた・普通に電源を入れたときは `null`。保存はしない（読み込み直したら、そのときの復元で決まる）
     */
    public var coldBootCause: ColdBootCause? = null
        private set

    /** 動いているマシン。動いていなければ `null` */
    public val machine: Machine? get() = slot.machine

    /**
     * このケースがマシンに渡す [MachineHost]。ケース自身の処理（CRASHED・起動の失敗でエラーにする・ゲストが止めたら外す）をしてから、
     * 渡された `events` に中継する。接続層のテストが、マシンを実際に壊さずに通知の経路を確かめるために公開している（#640）
     */
    public val host: MachineHost = object : MachineHost {
        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) {
            onMachineStateChanged(machine, state)
            events?.onStateChanged(machine, state, cause)
        }

        override fun receivesConsoleOutput(): Boolean = events?.receivesConsoleOutput() == true

        override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
            events?.onConsoleOutput(machine, bytes)
        }

        override fun onBootFailed(machine: Machine, failure: BootFailure, detail: String) {
            onMachineBootFailed(machine, failure)
            events?.onBootFailed(machine, failure, detail)
        }

        override fun onRebootRequested(machine: Machine) {
            if (machine === slot.machine) newRunStarting?.run()
            val e = events
            if (e != null) e.onRebootRequested(machine) else super.onRebootRequested(machine)
        }
    }

    /**
     * 電源ボタン: 動いていれば [turnOff]、そうでなければ [turnOn]。
     * マシンを作る処理が投げたら、[turnOn] と同じく [ComputerError.UNAVAILABLE] にして例外を投げ直す（#808）。
     *
     * @return 押した後の状態
     */
    @JvmOverloads
    public fun pressPowerButton(
        manager: MachineManager<K>?,
        key: K,
        parts: InstalledParts,
        hasPower: Boolean,
        config: MachineConfig,
        environment: MachineEnvironment = MachineEnvironment.DEFAULT,
    ): ComputerStatus =
        if (status == ComputerStatus.RUNNING) {
            turnOff()
            status
        } else {
            turnOn(manager, key, parts, hasPower, config, environment)
        }

    /**
     * 電源を入れる。もう動いていれば何もしない。
     *
     * マシンを作る処理が投げたら、[ComputerStatus.ERROR]（[ComputerError.UNAVAILABLE]）にして例外を投げ直す（#808）。
     * 電源は入れない（[poweredOn] は偽のまま）。ログは呼び手に任せる。JVM の致命的なエラーは、状態を触らずにそのまま投げる。
     *
     * @param manager マシンを作る先。`null`（サーバーが動いていない）なら [ComputerError.UNAVAILABLE]
     * @param key このケースのマシンのキー
     * @param parts 部品の挿さり具合
     * @param hasPower 起動に足りる電力があるか（#128。今は接続層が常に `true` を渡す）
     * @param config 作るマシンの設定（CPU・RAM で変わる。#122・#123）
     * @param environment 作るマシンの環境（挿さっているディスクの写しなど。#124）
     * @return 入れた後の状態
     */
    @JvmOverloads
    public fun turnOn(
        manager: MachineManager<K>?,
        key: K,
        parts: InstalledParts,
        hasPower: Boolean,
        config: MachineConfig,
        environment: MachineEnvironment = MachineEnvironment.DEFAULT,
    ): ComputerStatus {
        if (status == ComputerStatus.RUNNING) return status
        isRestorePending = false
        if (load(manager, key, parts, hasPower, config, environment) != null) {
            setPoweredOn(true)
            newRunStarting?.run()
        }
        return status
    }

    /**
     * [turnOn]・[startRestore] の共通: 部品・電力・マシンを確かめてマシンを作る。作れなければ状態をエラーなどにして `null`。
     * マシンを作る処理が投げたら、[ComputerError.UNAVAILABLE] にして例外を投げ直す（JVM の致命的なエラーは状態を触らずに投げる。#808）
     */
    private fun load(
        manager: MachineManager<K>?,
        key: K,
        parts: InstalledParts,
        hasPower: Boolean,
        config: MachineConfig,
        environment: MachineEnvironment,
    ): Machine? {
        val missing = tier.missingRequired(parts)
        when {
            missing.isNotEmpty() -> {
                fail(ComputerError.MISSING_PARTS, missing)
                setPoweredOn(false)
            }
            !hasPower -> {
                set(ComputerStatus.NO_POWER)
                setPoweredOn(false)
            }
            manager == null -> fail(ComputerError.UNAVAILABLE)
            else -> {
                // 作る処理が投げたら（接続層・スケジューラーの不具合など。#808）、表示を RUNNING のまま残さずエラーにして投げ直す。
                // 電源の状態は変えない（ADR 0085 の「マシンを作れなかった」）。ログは呼び手（RestoreQueue の間引きなど）に任せる。
                // JVM の致命的なエラーは、状態を触らずにそのまま投げる
                val machine = try {
                    slot.load(manager, key, host, config, environment)
                } catch (t: Throwable) {
                    if (!isFatal(t)) fail(ComputerError.UNAVAILABLE)
                    throw t
                }
                if (machine == null) {
                    fail(ComputerError.UNAVAILABLE)
                } else {
                    set(ComputerStatus.RUNNING)
                    return machine
                }
            }
        }
        return null
    }

    /** セーブデータから読んだ電源の状態を入れる（#85。マシンがないときだけ。`poweredOnChanged` は呼ばない） */
    public fun loadPoweredOn(value: Boolean) {
        if (slot.machine != null || isRestorePending) return
        poweredOn = value
    }

    /**
     * チャンクの読み込み（#85）: 電源が入っていてマシンがなければ、復元の順番待ちにして [ComputerStatus.RUNNING] を見せる
     * （順番が来たら [startRestore]）。2回呼んでもよい。
     *
     * @return 順番待ちにした（もう順番待ちなら `true`）
     */
    public fun beginRestore(): Boolean {
        if (isRestorePending) return true
        if (!poweredOn || slot.machine != null) return false
        isRestorePending = true
        set(ComputerStatus.RUNNING)
        return true
    }

    /**
     * 復元の順番待ちを、マシンを作らずに抜ける（#808）。[startRestore] の前の用意（接続層。ディスクの用意・設定の組み立てなど）が
     * 投げたときに呼ぶ。順番待ちなら印を下ろして [ComputerStatus.ERROR]（[ComputerError.UNAVAILABLE]）にし、`true` を返す。
     * [poweredOn] は変えない（`poweredOnChanged` も呼ばない）ので、次の読み込みで復元し直す（ADR 0085 の「マシンを作れなかった」）。
     * 順番待ちでなければ何もしない（OFF・ERROR・動いているマシンの表示を上書きしない）。
     *
     * @return 順番待ちを抜けた
     */
    public fun abandonRestore(): Boolean {
        if (!isRestorePending) return false
        isRestorePending = false
        fail(ComputerError.UNAVAILABLE)
        return true
    }

    /**
     * [startRestore] が保存元のあるマシンの [Machine.restore] を呼ぶ直前に呼ぶ（テスト用。#1221）。
     * 受け付けられない状況（マシンを閉じるなど）を決まった順で作り、`RESTORE_FAILED` の知らせを確かめる。普段は `null`
     */
    internal var beforeRestoreRequest: ((Machine) -> Unit)? = null

    /**
     * 復元を始める（#85、ADR 0085）。[beginRestore] で順番待ちでなければ何もしない。部品・電力・マシンを [turnOn] と同じに確かめて
     * マシンを作り、[source] があれば [Machine.restore] で戻す。終わったら（戻せた・冷えた起動にする）メインスレッドで、まだこのケースの
     * 今のマシンなら [onReady] を呼び（デバイスをつなぐ）、戻せたらまだ実行していないデバイスの呼び出しを回し直し、冷えた起動なら
     * [Machine.coldBootAfterRestore] を呼ぶ。[source] がない（ID がない・新しい ID）か、受け付けられなければ、
     * マシンの復元の経路は通さずに（`quiesce` も取らない）、[onReady] → [bootConfig] での起動 → `finished`
     * （[RestoreOutcome.COLD_BOOT]。理由は [coldStartCause]、受け付けられなければ [ColdBootCause.RESTORE_FAILED]）の順に、
     * この関数の中から同期で進める（#1221、状態表の S04×E21）。マシンを作れなければ（部品・電力・管理・作る処理が投げた）
     * `finished` は呼ばない。
     *
     * [onReady] が投げても（接続層の不具合）、後の手順（回し直し・冷えた起動・同期の起動・`finished`）は必ず走らせる（#677）。
     * つなぎかけのまま続けるので、つながらなかったデバイスへの呼び出しは `detached` で終わる。例外は捨てずに投げ直す:
     * 復元の知らせの中なら [Machine] が「復元の受け手」としてログに出し（ADR 0044。マシンは続く）、同期の起動なら起動した後に
     * この関数から投げる。JVM の致命的なエラーだけは、後の手順を走らせずにそのまま投げる。
     *
     * マシンを作る処理が投げたら、順番待ちを抜けて [ComputerError.UNAVAILABLE] にし（[poweredOn] は変えない）、例外を投げ直す（#808）。
     *
     * @param coldStartCause [source] がないときの冷えた起動の理由（[ColdBootCause.forColdStart]）。[source] がないのに `null` なら、
     *   状態を触る前に [IllegalArgumentException]。[source] があるときは使わない
     * @param finished 終わりの知らせ。保存元から戻すときはマシンの通知の列から、保存元がない・受け付けられないときはこの関数の中から届く
     * @return 始めた後の状態
     */
    @JvmOverloads
    public fun startRestore(
        manager: MachineManager<K>?,
        key: K,
        parts: InstalledParts,
        hasPower: Boolean,
        config: MachineConfig,
        environment: MachineEnvironment,
        bootConfig: BootConfig,
        source: RestoreSource?,
        coldStartCause: ColdBootCause?,
        onReady: RestoreReady,
        finished: RestoreListener? = null,
    ): ComputerStatus {
        if (!isRestorePending) return status
        require(source != null || coldStartCause != null) { "A cold start without a restore source needs its cause" }
        isRestorePending = false
        val machine = load(manager, key, parts, hasPower, config, environment) ?: return status
        setPoweredOn(true)
        val listener = RestoreListener { m, outcome, cause ->
            // onReady（接続層）が投げても、後の手順（配り直し・冷えた起動・finished）は必ず走らせる（#677）
            val steps = RestoreSteps()
            // 知らせは close の後も届く: 今のマシンでなければ（電源を切った・アンロードした）何もしない（ADR 0085）
            if (m === slot.machine && outcome != RestoreOutcome.CANCELLED) {
                if (outcome == RestoreOutcome.COLD_BOOT) coldBootCause = cause
                steps.attempt { onReady.onReady(m) }
                // onReady の中でケースがマシンを外したら、外したマシンは動かさない（外すと閉じるので、今は Machine の側でも
                // 冷えた起動待ちが消え、プロセスも終わっている。閉じ方の細部に頼らず、ここでも確かめる）
                if (m === slot.machine) {
                    when (outcome) {
                        RestoreOutcome.RESTORED -> steps.attempt { m.redispatchRestoredDeviceCalls() }
                        RestoreOutcome.COLD_BOOT -> {
                            if (m.coldBootDiscardsSaves) steps.attempt { newRunStarting?.run() }
                            steps.attempt { m.coldBootAfterRestore() }
                        }
                        RestoreOutcome.CANCELLED -> {}
                    }
                }
            }
            steps.attempt { finished?.onRestoreFinished(m, outcome, cause) }
            // ログは Machine が受け手の種類で出す（間引き付き。#674）。ここでは出さずに投げ直す
            steps.rethrow()
        }
        val cause = when {
            source == null -> coldStartCause
            else -> {
                beforeRestoreRequest?.invoke(machine)
                source.store.prepareRestore(source.id)
                // 受け付けられなかった（スケジューラが閉じたときなど）なら RESTORE_FAILED
                if (machine.restore(RestoreRequest(source, bootConfig, listener))) null else ColdBootCause.RESTORE_FAILED
            }
        }
        if (cause != null) {
            // 保存元のない冷えた起動（#1221）: 復元の経路（E24）と同じ順に onReady → 起動 → finished。どれかが投げても
            // 後の手順は走らせ、例外は最後に呼び手へ投げ直す（#677）
            val steps = RestoreSteps()
            coldBootCause = cause
            steps.attempt { onReady.onReady(machine) }
            // 画面に理由を書いてから起動する（保存元から戻せなかったときは、Machine が同じ文言を書く。#1197）
            steps.attempt { machine.noteColdBoot(cause) }
            steps.attempt { machine.boot(bootConfig) }
            steps.attempt { finished?.onRestoreFinished(machine, RestoreOutcome.COLD_BOOT, cause) }
            steps.rethrow()
        }
        return status
    }

    /**
     * 復元の後の手順を、前の手順が投げても続けて走らせる（#677）。JVM の致命的なエラー（[isFatal]）はその場で投げ、後の手順は走らせない。
     * それ以外は最初の例外を覚えておき（2つ目からは [Throwable.addSuppressed]）、[rethrow] で投げ直す
     */
    private class RestoreSteps {
        private var failure: Throwable? = null

        inline fun attempt(step: () -> Unit) {
            try {
                step()
            } catch (t: Throwable) {
                if (isFatal(t)) throw t
                val first = failure
                if (first == null) failure = t else if (first !== t) first.addSuppressed(t)
            }
        }

        fun rethrow() {
            failure?.let { throw it }
        }
    }

    /** 電源を切る。マシンを止めて [ComputerStatus.OFF] にする（エラーの表示も消す）。 */
    public fun turnOff() {
        isRestorePending = false
        slot.removed()
        set(ComputerStatus.OFF)
        setPoweredOn(false)
    }

    /**
     * 部品が挿された・抜かれた（#56）。[disks] は今挿さっているディスク（[DiskStore.snapshot]）。動いている間なら、マシンに今の表を渡す
     * （[Machine.disksChanged]。挿したディスクは `/mnt` に自動でマウントし、抜いたディスクは外す）。
     * 起動に要る部品がなくなった、またはマシンが止めるべきと答えた（`/`・`/home` のディスク、起動・復元の途中ならそれが頼るディスクが抜けた）
     * なら、マシンを止めて [ComputerError.MISSING_PARTS] にする。ディスクで止めたときは、ほかのディスクが残っていても [missingParts] に
     * [PartKind.STORAGE] を入れる。同じディスクを別のディスクのスロットに挿し直したとき（識別子が残る）は止めない。
     * マシンがない（復元の順番待ち）ときは部品だけを見る。動いていなければ何もしない（足りない部品の表示も変えない）。
     *
     * @return マシンを止めたら `true`
     */
    public fun partsChanged(parts: InstalledParts, disks: DiskSnapshot): Boolean {
        if (status != ComputerStatus.RUNNING) return false
        val missing = tier.missingRequired(parts)
        val diskGone = slot.machine?.disksChanged(disks) == true
        if (missing.isEmpty() && !diskGone) return false
        isRestorePending = false
        slot.removed()
        val kinds = if (diskGone) PartKind.entries.filter { it in missing || it == PartKind.STORAGE } else missing
        fail(ComputerError.MISSING_PARTS, kinds)
        setPoweredOn(false)
        return true
    }

    /**
     * 電力が尽きた（#128）。動いていればマシンを止めて [ComputerStatus.NO_POWER] にする（実行中の処理は失われる）。
     *
     * @return マシンを止めたら `true`
     */
    public fun powerLost(): Boolean {
        if (status != ComputerStatus.RUNNING) return false
        isRestorePending = false
        slot.removed()
        set(ComputerStatus.NO_POWER)
        setPoweredOn(false)
        return true
    }

    /** チャンクのアンロードの前に、マシンを止める（[MachineSlot.prepareUnload]。#81）。マシンがあれば `true` */
    public fun prepareUnload(): Boolean = slot.prepareUnload()

    /** [prepareUnload] で止めたのをやめて続ける（[MachineSlot.endQuiesce]） */
    public fun endQuiesce(): Unit = slot.endQuiesce()

    /** マシンの今の判定。マシンがなければ `null` */
    public fun saveReadiness(): SaveReadiness? = slot.readiness()

    /** マシンの保存の判定が、待てば READY に近づくか（[MachineSlot.isSettlingForSave]）。マシンがなければ `false` */
    public val isSettlingForSave: Boolean get() = slot.isSettlingForSave

    /** 止めている間に、もう取り出した（[MachineSlot.isCaptured]） */
    public val isCaptured: Boolean get() = slot.isCaptured

    /**
     * マシンの写しを取る（[MachineSlot.capture]）。マシンがない・CRASHED の台（#698）なら `null`。
     * 写す前と後に [settleStoppedMachine] を呼ぶのは呼び手（`MachineResidences` のアンロード・降格・停止の経路）
     */
    @JvmOverloads
    public fun capture(
        policy: CapturePolicy,
        deltaBase: DeltaBase? = null,
        fullSaveRule: FullSaveRule = FullSaveRule.DEFAULT,
    ): MachineSnapshotSource? = slot.capture(policy, deltaBase, fullSaveRule)

    /** 全体の写しを取り直す（[MachineSlot.recapture]。#83）。マシンがなければ `null` */
    public fun recapture(policy: CapturePolicy): MachineSnapshotSource? = slot.recapture(policy)

    /**
     * 置き場への書き込みの取り出し口（#83。[pro.ikili.kibicomputers.core.persist.MachineSaveStore.captureAndSubmit] に渡す）。
     * 最初は [policy] と基準で取り、取り直しは [recapture]。断った理由は分けて返す（#1098。[MachineSlot.captureAttempt]）
     */
    public fun capturer(policy: CapturePolicy, fullSaveRule: FullSaveRule): SnapshotCapturer = SnapshotCapturer { deltaBase, retry ->
        if (retry) slot.recaptureAttempt(policy) else slot.captureAttempt(policy, deltaBase, fullSaveRule)
    }

    /**
     * 止まったマシンを、知らせを待たずに今の状態にそろえる（#698。メインスレッドで、保存の前と後に呼ぶ）。
     * 今のマシンが CRASHED なら、[MachineHost.onStateChanged] の知らせと同じ後始末をその場でする
     * （外して [ComputerError.CRASHED] にし、電源を切り、`events` にも CRASHED を中継する）。
     * ゲストが止めた・起動に失敗した（復元の途中・起動の途中・再起動の途中でない STOPPED）なら、同じく STOPPED を受けた扱いで
     * [turnOff] と同じにする（起動の失敗も [ComputerStatus.OFF] になる。どちらも電源が切れるので、セーブデータには違いが出ない）。
     * ゲストが止めた直後で、プロセスのスレッドがまだ終わり切っていない STOPPING（`stop()`・init の終わりの後。再起動の途中でない）も、
     * 待てば必ずゲストが止めた STOPPED になるので、同じく STOPPED を受けた扱いにする（`events` にも STOPPED を中継する）。
     * ブロッキング型のプロセスが残る台は保存の待ち（[isSettlingForSave]）が待たないので、写す前にこれを通さないと、写しの中で init を
     * 殺した冷えた起動の世代と電源の入った状態が書かれ、ゲストが電源を切った台が次の読み込みで起動し直す。
     * STOPPING の台がケースに付いたままなのは、ゲストが止めたときと再起動の途中だけ（ケースが自分で止めるときは先に外す。
     * スケジューラを閉じるのは、保存の経路が終わった後）。
     *
     * CRASHED・STOPPED の知らせは次の [MachineManager.tick] で届くが、チャンクのアンロード・サーバーの停止では届く前に
     * セーブデータ（`PoweredOn`）を書き、外した後の知らせは捨てられる。そのため、ここで電源を切ってから書く。
     * 後で届く知らせは、外したマシンのものなので二重にならない（[onMachineStateChanged] と `ManagedHost.released`）。
     * CRASHED の原因（カーネルの不整合の例外）は、外す前に [MachineManager] の [pro.ikili.kibicomputers.core.machine.MachineErrorListener]
     * に出す（[MachineSlot.reportCrash]）。後で知らせが届いても（tick が回るアンロード・FULL でなくなった経路）重ねて出さず、
     * 届かなくても（tick の回らないサーバーの停止）ここで出してあるので残る。
     * CRASHED では、外す前に積んだままのコンソールの出力（CRASHED の理由を書いた画面の知らせ。#1197）だけを配る
     * （[onMachineStateChanged]。外した後は画面につながらず、届かないため。デバイスの Callback などほかの通知は配らない）。
     * 状態を読むだけなので軽い（[Machine.state] は volatile。STOPPED・STOPPING のときだけ再起動の待ちをロックで読む）。
     * 読む順番は [Machine.isRunningOrBooting] と同じで、起動中の印を先に、状態を後に読む（起動用のスレッドは、init を作るときに
     * `RUNNING` にしてから印を下ろすので、逆に読むと「止まっていて起動中でもない」に見えて、起動し終えたばかりの台の電源を切ってしまう）。
     *
     * @return マシンを外して電源の状態を変えたら `true`
     */
    public fun settleStoppedMachine(): Boolean {
        val machine = slot.machine ?: return false
        // 起動中の印を、状態より先に読む（この順番を入れ替えない）
        val booting = machine.isBooting
        when (machine.state) {
            MachineState.CRASHED -> {
                // 外すと一覧から消えるので、原因は先に出す（1台につき1回）
                slot.reportCrash()
                // 画面に書く理由（#1197）は、外す前に onMachineStateChanged が配る
                host.onStateChanged(machine, MachineState.CRASHED, machine.crashCauseForHost)
            }
            MachineState.STOPPED, MachineState.STOPPING -> {
                // 復元の途中・冷えた起動待ちも STOPPED で、知らせを出さない。ここで電源を切ると復元を取り消してしまう。
                // 再起動の途中は STOPPING・STOPPED を通るが、電源を切らない（#640）
                if (booting || machine.isRestoring || machine.isRebootPending) return false
                host.onStateChanged(machine, MachineState.STOPPED, null)
            }
            MachineState.RUNNING -> return false
        }
        return slot.machine !== machine
    }

    /** チャンクがアンロードされる。マシンを外して [ComputerStatus.OFF] にする（休止は #132）。 */
    public fun chunkUnloaded() {
        isRestorePending = false
        slot.chunkUnloaded()
        set(ComputerStatus.OFF)
    }

    /** ブロックエンティティが消える。マシンを外して [ComputerStatus.OFF] にする。 */
    public fun removed() {
        isRestorePending = false
        slot.removed()
        set(ComputerStatus.OFF)
    }

    /**
     * マシンの状態が変わった（[MachineHost.onStateChanged]）。今のマシンが CRASHED になったらエラーにして電源を切り、
     * ゲストが止めた（再起動の途中でも起動の途中でもない STOPPED）なら、[turnOff] と同じくマシンを外して
     * [ComputerStatus.OFF] にする（#85・#640）。外したマシンは閉じる（[MachineSlot.removed]）
     */
    internal fun onMachineStateChanged(machine: Machine, state: MachineState) {
        if (machine !== slot.machine) return
        when (state) {
            MachineState.CRASHED -> {
                // 外すと画面がつながらなくなるので、コンソールの出力（止まる理由の1行。#1197）だけを先に終える（tick の知らせなら、もう終えている）。
                // デバイスの Callback などほかの通知は配らない（外したマシンの通知のまま）
                machine.console.finish()
                slot.removed()
                fail(ComputerError.CRASHED)
                setPoweredOn(false)
            }
            MachineState.STOPPED -> if (!machine.isBooting && !machine.isRebootPending) turnOff()
            else -> {}
        }
    }

    /**
     * 起動に失敗した（[MachineHost.onBootFailed]。#641）。今のマシンなら、CRASHED と同じくマシンを外して
     * [ComputerError.BOOT_FAILED] にし、電源を切る。起動の失敗では状態の通知が出ない（ADR 0049）ので、ここで拾う。
     * 知らせが届くまでに同じマシンがもう起動し直していたら（動いている・起動の途中）、その起動を巻き込まない
     */
    internal fun onMachineBootFailed(machine: Machine, failure: BootFailure) {
        if (machine !== slot.machine || machine.isRunningOrBooting) return
        isRestorePending = false
        slot.removed()
        fail(ComputerError.BOOT_FAILED)
        bootFailure = failure
        setPoweredOn(false)
    }

    private fun setPoweredOn(value: Boolean) {
        if (poweredOn == value) return
        poweredOn = value
        poweredOnChanged?.run()
    }

    private fun set(newStatus: ComputerStatus) {
        status = newStatus
        error = null
        missingParts = emptyList()
        clearReasons()
    }

    private fun fail(reason: ComputerError, missing: List<PartKind> = emptyList()) {
        status = ComputerStatus.ERROR
        error = reason
        missingParts = missing
        clearReasons()
    }

    /** 状態が変わったので、前の状態の理由（起動の失敗の種類・冷えた起動の理由。#1197）を捨てる。必要なら呼び手がこの後で入れ直す */
    private fun clearReasons() {
        bootFailure = null
        coldBootCause = null
    }

    override fun toString(): String = "ComputerCase($tier, $status${error?.let { ", $it" } ?: ""})"

    public companion object {
        /**
         * 復元が、前の保存の書き込みの終わりを長く待っているときに画面へ書く1行（#1351）。電源を切ると保存した状態を捨てるので、
         * 切らないように書く。最も狭い画面（50 桁）で折り返さない長さにする
         */
        public const val WAITING_FOR_SAVE_NOTICE: String = "kibi: waiting for a save to finish; keep power on"

        /**
         * [ComputerError.MISSING_PARTS] で、マシンを作れずに画面へ書く1行（#1197。カーネルの文言と同じ英語）。
         * マシンがあれば、カーネルが書く。足りない部品がなければ空の文字列
         */
        @JvmStatic
        public fun missingPartsNotice(missing: List<PartKind>): String =
            if (missing.isEmpty()) "" else "kibi: cannot start: missing ${missing.joinToString(", ") { it.consoleName }}"

        private val PartKind.consoleName: String
            get() = when (this) {
                PartKind.CPU -> "CPU"
                PartKind.MEMORY -> "RAM"
                PartKind.STORAGE -> "storage"
                PartKind.BOOT -> "boot firmware"
                PartKind.EXPANSION -> "expansion card"
            }
    }
}

/** [ComputerCase.startRestore] の、マシンの用意ができた知らせ（デバイスをつなぐ。#85） */
@ApiStatus.Internal
public fun interface RestoreReady {
    /**
     * [machine] にデバイスをつなぐ（メインスレッドで。この後に、戻したマシンが続くか、冷えた起動を始める）。
     * 投げても後の手順は走り、例外は受け手の外（[Machine] のログ、同期の起動なら [ComputerCase.startRestore] の呼び手）に出る（#677）
     */
    public fun onReady(machine: Machine)
}
