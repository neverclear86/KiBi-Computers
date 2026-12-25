package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** ディスクの空きを測る口（[DiskSpaceGuard]。テストが差し替える） */
@ApiStatus.Internal
public fun interface DiskSpaceProbe {
    /** 今の空き。測れなければ [IOException] か `null` */
    @Throws(IOException::class)
    public fun measure(): DiskSpace?
}

/** ディスクの空き [usableBytes] と全体 [totalBytes]（バイト） */
@ApiStatus.Internal
public class DiskSpace(public val usableBytes: Long, public val totalBytes: Long)

/**
 * ワールドのディスクの空きの番人（#1285。今の決まりは `docs/design/persistence.md` の「総量と空きの上限」）。空きが下限（[floorOf]）を割ったら、
 * 新しい世代と、ゲストのディスクの伸びを断らせる。
 *
 * 測るのは、前に測ってから [INTERVAL_NANOS] か、足したバイト数が [MEASURE_BYTES] を過ぎたときだけで、そのとき来た 1 本のスレッドが測る
 * （専用のスレッドも tick ごとの仕事も持たない）。足りない間は何も足させないので、量は数えず、時間でだけ測り直す（空きが戻れば気付く）。
 * メインスレッドは [isLow] を読むだけにし、測らない。測れないときは、断らない側に倒す。
 *
 * スレッド: どのスレッドから呼んでもよい。
 *
 * @param probe 空きを測る口
 * @param clock 時計（ナノ秒。テストが手で進める）
 */
@ApiStatus.Internal
public class DiskSpaceGuard @JvmOverloads constructor(private val probe: DiskSpaceProbe, private val clock: () -> Long = System::nanoTime) {
    /** 空きが下限を割っている（最後に測ったとき） */
    @Volatile
    public var isLow: Boolean = false
        private set

    /** 次に測る時刻（最初は、来たらすぐ） */
    private val due = AtomicLong(clock())

    /** 最後に測ってから足したバイト数 */
    private val grown = AtomicLong()

    private val failureLogged = AtomicBoolean()

    /**
     * これから [bytes] 足してよいか。測る時機なら、このスレッドで測ってから答える（メインスレッドから呼ばない）。
     * [bytes] は実際に足す量にする（ほかの理由で断る分は、呼ぶ側が先に断る。数に入れると、測る間隔が守れない）
     */
    public fun allowsGrowth(bytes: Long): Boolean {
        // 足りない間は断るので数えない。数えると、断られる伸びを繰り返すだけで、呼ぶスレッドが間隔の前に何度も測る。
        // 1 回で測る量を超える分は要らない。そのまま足すと、大きな量で数があふれて負になる
        if (!isLow) grown.addAndGet(bytes.coerceIn(0, MEASURE_BYTES))
        if (claimMeasure()) measure()
        return !isLow
    }

    /** 測る時機が来ていれば、測る役を取る（取れるのは 1 本だけ。取ったら、どれかのスレッドで [measure] を呼ぶ） */
    public fun claimMeasure(): Boolean {
        val at = due.get()
        val now = clock()
        if (now - at < 0 && grown.get() < MEASURE_BYTES) return false
        if (!due.compareAndSet(at, now + INTERVAL_NANOS)) return false
        grown.set(0)
        return true
    }

    /** 空きを測って [isLow] を直す。変わったらログに出す */
    public fun measure() {
        var failure: Exception? = null
        val space = try {
            probe.measure()?.takeIf { it.totalBytes > 0 && it.usableBytes >= 0 }
        } catch (e: Exception) {
            // IOException のほか、SecurityException など
            failure = e
            null
        }
        val was = isLow
        if (space == null) {
            isLow = false
            if (failureLogged.compareAndSet(false, true)) {
                LOG.log(System.Logger.Level.WARNING, "Cannot measure the free space of the world's disk; computer saves are not limited by it", failure)
            }
            return
        }
        val floor = floorOf(space.totalBytes)
        // 境目で行き来しないよう、戻すのは下限より少し空いてから
        isLow = space.usableBytes < if (was) floor + floor / RECOVERY_DIVISOR else floor
        if (isLow == was) return
        val free = "${space.usableBytes / MIB} MiB free, floor ${floor / MIB} MiB"
        if (isLow) {
            LOG.log(System.Logger.Level.WARNING, "The disk of the world is almost full ($free); refusing new computer saves and disk growth")
        } else {
            LOG.log(System.Logger.Level.INFO, "The disk of the world has room again ($free); computers are saved again")
        }
    }

    public companion object {
        private val LOG: System.Logger = System.getLogger("kibicomputers.persist")

        private const val MIB: Long = 1024L * 1024

        /** 空きの下限の、小さいディスクでの値（仮。確定は #251） */
        public const val MIN_FREE_BYTES: Long = 2048 * MIB

        /** 空きの下限の、全体に対する割合の逆数（1/20 = 5%。仮。確定は #251） */
        private const val FREE_DIVISOR = 20

        /** 足りない状態から戻すのに要る余分（下限の 1/8） */
        private const val RECOVERY_DIVISOR = 8

        /** 測り直す間隔 */
        internal val INTERVAL_NANOS: Long = TimeUnit.SECONDS.toNanos(5)

        /** 間隔の前でも測り直す、足したバイト数 */
        internal const val MEASURE_BYTES: Long = 64 * MIB

        /** いつも足りる（空きを見ない） */
        @JvmField
        public val UNLIMITED: DiskSpaceGuard = DiskSpaceGuard({ DiskSpace(Long.MAX_VALUE, Long.MAX_VALUE) })

        /** 全体が [totalBytes] のディスクの、空きの下限 */
        @JvmStatic
        public fun floorOf(totalBytes: Long): Long = maxOf(MIN_FREE_BYTES, totalBytes / FREE_DIVISOR)

        /** [directory]（まだなければ、ある親）のあるディスクの番人 */
        @JvmStatic
        public fun forDirectory(directory: Path): DiskSpaceGuard = DiskSpaceGuard({
            generateSequence(directory) { it.parent }.firstOrNull { Files.exists(it) }?.let {
                val store = Files.getFileStore(it)
                DiskSpace(store.usableSpace, store.totalSpace)
            }
        })
    }
}
