package pro.ikili.kibicomputers.core.kernel

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.core.access.AccessPort
import pro.ikili.kibicomputers.core.kernel.sched.FairShareGroup
import java.nio.file.Path
import java.security.SecureRandom
import java.util.UUID

/**
 * 時計（接続層 → カーネル。#44）。中身の使い方（WASI の clock、タイマー）は #64・#69。
 *
 * **どのスレッドから呼ばれてもよいように作る。** プロセスのスレッド（システムコールの中）から呼ばれるため、
 * ワールドを直接読まない。ゲーム内時間は、接続層が tick ごとに `volatile` のフィールドなどに写しておき、それを返す。
 */
@ApiStatus.Internal
public interface MachineClock {
    /** 実時間。UNIX エポックからのナノ秒 */
    public fun realtimeNanos(): Long

    /** 単調に増える時計（ナノ秒）。起点は決めない。差だけを使う */
    public fun monotonicNanos(): Long

    /** ゲーム内時間（ワールドの tick。`Level.getGameTime()` 相当）。ワールドがなければ 0 */
    public fun worldTicks(): Long

    public companion object {
        /** JVM の時計を使う。ゲーム内時間は常に 0（テストや、ワールドのない環境向け） */
        @JvmField
        public val SYSTEM: MachineClock = object : MachineClock {
            override fun realtimeNanos(): Long {
                val now = java.time.Instant.now()
                return now.epochSecond * 1_000_000_000L + now.nano
            }

            override fun monotonicNanos(): Long = System.nanoTime()

            override fun worldTicks(): Long = 0

            override fun toString(): String = "MachineClock.SYSTEM"
        }
    }
}

/**
 * 乱数の元（接続層 → カーネル。#44）。WASI の `random_get` などが使う（#69）。
 *
 * どのスレッドから呼ばれてもよいように作る。暗号に使える質を求める（プログラムが鍵を作るため）。
 */
@ApiStatus.Internal
public fun interface EntropySource {
    /** [bytes] を乱数で埋める */
    public fun fill(bytes: ByteArray)

    public companion object {
        /** [SecureRandom] で埋める */
        @JvmField
        public val SECURE: EntropySource = object : EntropySource {
            private val random = SecureRandom()

            override fun fill(bytes: ByteArray) {
                random.nextBytes(bytes)
            }

            override fun toString(): String = "EntropySource.SECURE"
        }
    }
}

/**
 * ディスクの実体（[DiskResolver.resolve] の結果。#124）。中身を置くホストのディレクトリと、ディスクの容量。
 *
 * @property directory 中身を置くホストのディレクトリ（なければカーネルが作る。#52）
 * @property capacityBytes 使える量（バイト。中身の大きさ＋項目ごとの管理の分）
 * @property maxEntries ファイル・ディレクトリの数の上限（根を除く）
 * @param takeNew [takeNewlyAssigned] の中身。実体の値ではないので、[equals] では比べない
 */
@ApiStatus.Internal
public class ResolvedDisk @JvmOverloads constructor(
    @JvmField public val directory: Path,
    @JvmField public val capacityBytes: Long,
    @JvmField public val maxEntries: Int,
    private val takeNew: () -> Boolean = { false },
) {
    init {
        require(capacityBytes > 0) { "capacityBytes must be positive: $capacityBytes" }
        require(maxEntries > 0) { "maxEntries must be positive: $maxEntries" }
    }

    /**
     * 識別子を付けてから、まだ一度も開いていないディスクか（#1319。[directory] がなくて当たり前）。聞くと印は消え、次からは `false`。
     * 印は置き場（[pro.ikili.kibicomputers.core.computer.DiskStore]）が持つので、同じ識別子のほかの実体とも共有する
     */
    internal fun takeNewlyAssigned(): Boolean = takeNew()

    override fun equals(other: Any?): Boolean =
        other is ResolvedDisk && directory == other.directory &&
            capacityBytes == other.capacityBytes && maxEntries == other.maxEntries

    override fun hashCode(): Int = (directory.hashCode() * 31 + capacityBytes.hashCode()) * 31 + maxEntries

    override fun toString(): String = "ResolvedDisk($directory, $capacityBytes bytes, $maxEntries entries)"
}

/**
 * ディスクの実体（接続層 → カーネル。#44）。ディスクの識別子から、中身を置くホストのディレクトリと容量を返す。
 * ディスクの FS（#52）とマウント（#56）が使う。識別子の決め方（アイテムに持たせる UUID など）は接続層が決める
 * （ワールドのディスクは [pro.ikili.kibicomputers.core.computer.DiskStore.snapshot]。#124）。
 *
 * どのスレッドから呼ばれてもよいように作る。ディレクトリを作るのはカーネルの側（#52）。
 */
@ApiStatus.Internal
public fun interface DiskResolver {
    /** [diskId] のディスクの実体。知らない識別子なら `null` */
    public fun resolve(diskId: String): ResolvedDisk?

    public companion object {
        /** ディスクを1つも持たない */
        @JvmField
        public val NONE: DiskResolver = DiskResolver { null }
    }
}

/**
 * 挿さっているディスクの、変わらない表（識別子 → 実体。接続層が渡す順＝スロットの順。#56。`list-disks` もこの順。#453）。[DiskResolver] として引ける。
 * 電源を入れたときは [MachineEnvironment.disks] で、動いている間の挿し抜きは `ComputerCase.partsChanged` でマシンに渡す。
 * 作った後に元の表を変えても、中身は変わらない（プロセスのスレッドからも読むため）
 */
@ApiStatus.Internal
public class DiskSnapshot private constructor(
    /** 識別子 → 実体（変わらない写し。接続層が渡す順） */
    public val disks: Map<String, ResolvedDisk>,
) : DiskResolver {
    override fun resolve(diskId: String): ResolvedDisk? = disks[diskId]

    override fun toString(): String = "DiskSnapshot(${disks.keys})"

    public companion object {
        /** ディスクが1つもない */
        @JvmField
        public val EMPTY: DiskSnapshot = DiskSnapshot(emptyMap())

        /** [disks] の写しを取る（空なら [EMPTY]） */
        @JvmStatic
        public fun of(disks: Map<String, ResolvedDisk>): DiskSnapshot =
            if (disks.isEmpty()) EMPTY else DiskSnapshot(java.util.Collections.unmodifiableMap(LinkedHashMap(disks)))
    }
}

/**
 * マシンが動く環境（接続層 → カーネル。#44）。[MachineScheduler.createMachine] に渡す。[builder] で作る。
 *
 * ここにあるものは、どれもプロセスのスレッドからも使われる。接続層の実装は、ワールドに直接触らない（スレッドが違うため）。
 * ワールドに触る必要があるときは、カーネルがメインスレッドで実行する口（tick の中のホスト呼び出し）を使う。
 *
 * ```java
 * MachineEnvironment env = MachineEnvironment.builder()
 *         .clock(clock)
 *         .disks(diskStore.snapshot(installedDisks))
 *         .storageDirectory(saveDir.resolve(machineId))
 *         .build();
 * ```
 */
@ApiStatus.Internal
public class MachineEnvironment private constructor(builder: Builder) {
    /** 時計 */
    public val clock: MachineClock = builder.clock

    /** 乱数の元 */
    public val entropy: EntropySource = builder.entropy

    /** 電源を入れたときに挿さっていたディスク（その後の挿し抜きはマシンが受け取る。#56） */
    public val disks: DiskSnapshot = builder.disks

    /**
     * マシンの実行状態の保存先のディレクトリ（#81・#82・#84 が使う。中に置くファイルの形はそちらで決める）。
     * `null` なら保存しない（テストなど）。ディレクトリを作るのはカーネルの側
     */
    public val storageDirectory: Path? = builder.storageDirectory

    /**
     * 持ち主と権限の口（`kibi:computer/access`。#110、ADR 0110）。`null` なら、`get-access`・`request-*` は `not-supported`
     * （持ち主と権限を持たない環境: 1.20.1・テスト・ワールドのない環境）。接続層はケースごとに同じインスタンスを渡し続ける
     */
    public val access: AccessPort? = builder.access

    /**
     * 公平の組の鍵（ケースの持ち主のプレイヤーの UUID。#738、ADR 0738）。`null` なら持ち主なしの組（[FairShareGroup.NONE]）。
     * マシンを作るときの初めの値で、持ち主が変わったら接続層が [Machine.updateFairnessKey] で差し替える。保存しない
     */
    public val fairnessKey: UUID? = builder.fairnessKey

    /** [MachineEnvironment] を組み立てる。 */
    public class Builder internal constructor() {
        internal var clock: MachineClock = MachineClock.SYSTEM
        internal var entropy: EntropySource = EntropySource.SECURE
        internal var disks: DiskSnapshot = DiskSnapshot.EMPTY
        internal var storageDirectory: Path? = null
        internal var access: AccessPort? = null
        internal var fairnessKey: UUID? = null

        /** 時計（既定は [MachineClock.SYSTEM]） */
        public fun clock(value: MachineClock): Builder = apply { clock = value }

        /** 乱数の元（既定は [EntropySource.SECURE]） */
        public fun entropy(value: EntropySource): Builder = apply { entropy = value }

        /** 挿さっているディスク（既定は [DiskSnapshot.EMPTY]） */
        public fun disks(value: DiskSnapshot): Builder = apply { disks = value }

        /** 保存先のディレクトリ（既定は `null` = 保存しない） */
        public fun storageDirectory(value: Path?): Builder = apply { storageDirectory = value }

        /** 持ち主と権限の口（既定は `null` = `kibi:computer/access` は `not-supported`。#110） */
        public fun access(value: AccessPort?): Builder = apply { access = value }

        /** 公平の組の鍵（既定は `null` = 持ち主なしの組。#738） */
        public fun fairnessKey(value: UUID?): Builder = apply { fairnessKey = value }

        /** 環境を作る。 */
        public fun build(): MachineEnvironment = MachineEnvironment(this)
    }

    public companion object {
        /** 既定の環境（JVM の時計、[SecureRandom]、ディスクなし、保存しない、持ち主と権限の口なし） */
        @JvmField
        public val DEFAULT: MachineEnvironment = Builder().build()

        /** 環境を組み立て始める。 */
        @JvmStatic
        public fun builder(): Builder = Builder()
    }
}
