package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.core.kernel.sched.FairShareGroup
import pro.ikili.kibicomputers.core.util.CanonicalUuid
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.DirectoryStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.OptionalLong
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.stream.Stream
import java.util.zip.CRC32C
import kotlin.concurrent.withLock

/** 根の名前の列挙を開く口（テストが、列挙の失敗を差し込むために差し替える。#585） */
internal var openRootEntries: (Path) -> DirectoryStream<Path> = { Files.newDirectoryStream(it) }

/**
 * マシンの保存データの置き場（#81、ADR 0081）。根は `<world>/kibicomputers/machines`。
 *
 * - `<root>/<uuid>/<世代>.bin`（世代は10進）が保存データ（[MachineSnapshot]）、`<root>/<uuid>/owner.bin` が持ち主（[OwnerRecord]）。
 *   どちらも tmp に書いて fsync し、`ATOMIC_MOVE` で置き換える
 * - 持ち主の規則（回答 A。epoch 方式）は [claim]。書く予約の時点（[submit]）にも、覚えている `owner.bin` と照らす
 * - NBT が指す世代（チャンクの印）は、チャンクの保存（`ChunkDataEvent.Save`）から [markChunkGeneration] で受け取る。
 *   残すのは「今の印」「前の印（2つ）」「覚えている最新の世代」と、印より大きい世代、それらがディスクにないときの直下の世代、
 *   書き込み待ちの世代とその基準。それ以外は印が進んだときに消す
 *
 * `owner.bin` の中身・印・書いた最新の世代はメモリに覚え（このサーバーが書いた・読んだもの）、毎回ディスクは読まない。
 * 新しい ID の重なりは、開いたときに根の名前を 1 回読んだ集合で確かめ、振るときにディスクは見ない（#579）。
 * 印はメモリの上だけに持ち、保存しない（再起動の後は [claim] で読んだ世代から始まる）。
 *
 * 差分の世代（#83、ADR 0083）: 全体の世代を書けたら（完了を受け取ったら）、それを今の基準として覚える（メモリだけ。再起動の後の最初の保存は全体）。
 * 差分の世代は今の基準を指す（[deltaBaseFor] → 取り出し → [submit]。まとめたものが [captureAndSubmit]）。
 *
 * モジュールと総量（#1285。今の決まりは `docs/design/persistence.md`）: 世代が指すモジュールは、世代のファイルより先に [modules] に書き、指す世代が
 * なくなったら消す。持ち主ごとの総量（[maxSavedBytesPerOwner]）かディスクの空き（[space]）の上限に当たる世代は書かない（[SaveRefusal]。
 * 前の世代は残る）。数えるのは [SaveLedger]。
 *
 * 書き込みのスレッド（#84、ADR 0084）: 世代の符号化（圧縮を含む）と書き込み、`owner.bin`、古い世代の掃除、
 * ディレクトリの削除は、`executor` の列に入れて順に走らせる。メインスレッドは予約（[submit]。世代を決め、持ち主を確かめる）と、
 * 完了の受け取り（[pollCompleted]）だけをする。[claim] もメインスレッドでは書かない（#585。ADR 0084 の規則 7a）: 引き取りの `owner.bin` は
 * その場で列に入れ、`owner.bin` がなかった ID と新しく振った ID の `owner.bin` は、最初の世代の書き込みの前に書く（[submit]）。
 * claim がディスクを読むのは、覚えておらず、先読み（`prefetchOwners`）でも分からない ID だけ。サーバーのメインスレッドは
 * [claimOrDefer] を使い、その読みもしない（#869）: 読みを先読みのスレッド、列の外の読み手（その ID の仕事が列に残っていないとき。#877）、
 * 書き込みのスレッド（残っているとき）のどれかに回して claim を待ちにし、読み終わった後の tick に [pollDeferredClaims] で確定する。例外は、マシンのある台（動いている・復元の途中）が `/data merge` で
 * ID を得たときで、接続層は同期の [claim] を呼ぶ（待つと取り出しが飛ばされ状態を失うため。ADR 0084 の規則 7a）。
 *
 * スレッド: 列の仕事のほかは、メインスレッドだけで使う。[hasCapacity]・[pendingBytes]・[pendingCount] はどのスレッドから読んでもよい。
 *
 * @property root 置き場の根
 * @property index サーバーの ID の索引
 * @property modVersion 保存データに書く MOD のバージョン（戻すときは保存データのものと比べる。#88）
 * @param executor 保存の仕事を走らせる口（既定は呼んだスレッドでその場で走らせる [SaveExecutor.DIRECT]）
 * @param maxPendingBytes 書き込み待ちの写しの見積もりの合計の上限（[hasCapacity]）
 * @param claimWaitMillis [claim] がその UUID の仕事を待つ上限（`owner.bin` を読む前だけ。過ぎたら新しい UUID にする）。
 *   [claimOrDefer] が待ちにした claim の待ちの上限も兼ねる（#869。過ぎたら新しい UUID にする）
 * @param prefetchOwners 開いたときに、根にあった ID の `owner.bin` を別のスレッドで先読みするか（#585。サーバーの置き場は真。
 *   既定は偽で、テストは [startOwnerPrefetch] で走らせ方を決める）
 * @param sideOwnerReads 待ちにした claim の `owner.bin` を、その ID の仕事が列に残っていなければ、書き込みの列の外の読み手
 *   （置き場に 1 本のスレッド）で読むか（#877。サーバーの置き場は真。偽なら今までどおり書き込みの列の後ろで読む）
 * @param modules 世代が指すモジュールの置き場（#1285。スケジューラに渡したものと同じもの）。既定の [ModuleStore.NONE] では、
 *   モジュールを指す世代は書けない
 * @param space ワールドのディスクの空きの番人（#1285）。既定は、空きを見ない
 */
@ApiStatus.Internal
public class MachineSaveStore @JvmOverloads constructor(
    public val root: Path,
    public val index: MachineIdIndex,
    public val modVersion: String = "unknown",
    private val executor: SaveExecutor = SaveExecutor.DIRECT,
    maxPendingBytes: Long = Long.MAX_VALUE,
    claimWaitMillis: Long = MachineSaveConfig.DEFAULT_WRITER_FLUSH_MILLIS,
    prefetchOwners: Boolean = false,
    private val sideOwnerReads: Boolean = false,
    private val modules: ModuleStore = ModuleStore.NONE,
    private val space: DiskSpaceGuard = DiskSpaceGuard.UNLIMITED,
) {
    /** 書き込み待ちの写しの見積もりの合計の上限（バイト。GameTest が差し替える） */
    @Volatile
    public var maxPendingBytes: Long = maxPendingBytes

    /** 1 人の持ち主（公平の組）の台の、世代のファイルとモジュールの合計の上限（バイト。0 は上限なし。#1285）。接続層がコンフィグの値を入れる */
    @Volatile
    public var maxSavedBytesPerOwner: Long = 0

    /** [claim] が `owner.bin` を読む前に、その UUID の仕事を待つ上限（ミリ秒）。待ちにした claim の待ちの上限も兼ねる（#869） */
    public var claimWaitMillis: Long = claimWaitMillis

    /**
     * 置き場のファイルを変える直前（ディレクトリの作成・tmp の書き込み・rename・削除の全部。[StoreFiles]）に、書き込みのスレッドが呼ぶ口
     * （#1264・#1283）。保存の手順の途中でプロセスを落とす位置を決めるもので、試験だけが使う。既定は `null`（何もしない）
     */
    @Volatile
    public var changeHook: StoreChangeHook? = null

    // ---- メインスレッドだけが触る ----

    /** 覚えている `owner.bin`（このサーバーが書いた・読んだもの。書く予定で、まだ書いていないもの（[unwrittenOwners]）も含む） */
    private val owners = HashMap<UUID, OwnerRecord>()

    /**
     * [owners] のうち、まだディスクに書いていない `owner.bin`（#585）。claim で `owner.bin` がなかった ID（KEPT）と、新しく振った ID。
     * 次の [submit] がその世代の前に書く（同じ仕事の中で、`owner.bin` → 世代の順）。引き取り・`delete`・ID を外したときに外す
     */
    private val unwrittenOwners = HashMap<UUID, OwnerRecord>()

    /** このサーバーで `delete` した ID（`owner.bin` は消える。claim はディスクを読まずに「ない」とする。#585）。claim し直したら外す */
    private val deletedIds = HashSet<UUID>()

    /**
     * [deleteUnreferenced] で「消した」にし、まだ削除の仕事の結果を受け取っていない ID（#900。メインスレッドだけが触る）。
     * その間に claim・[delete] が来たら外す（その ID の「消した」は、もう掃除のものではないので、消さなかった結果でも外さない）
     */
    private val cleanupDeletesPending = HashSet<UUID>()

    /** [deleteUnreferenced] の仕事の結果（消したバイト数。消さなかったら -1）。書き込みのスレッドが積み、[drainCompleted] が受け取る（#900） */
    private class CleanupDeleteResult(val id: UUID, val bytes: Long)

    private val cleanupDeleteResults = ConcurrentLinkedQueue<CleanupDeleteResult>()

    /** このサーバーで claim・`delete`・ID を振った ID（先読みの値を使わない。先読みは開いたときのディスクの写しのため。#585） */
    private val touched = HashSet<UUID>()

    /** [root] の名前を全部読めたか（偽なら [knownDirectories] が欠けているかもしれないので、claim は読む側に倒す。#585） */
    internal var scanComplete: Boolean = false

    /** チャンクの印（今の印と、前の印2つ） */
    private val marks = HashMap<UUID, Marks>()

    /** その UUID で書けた（完了を受け取った）最新の世代 */
    private val latest = HashMap<UUID, Long>()

    /** その UUID で予約した最大の世代（失敗しても戻さない。#84） */
    private val reserved = HashMap<UUID, Long>()

    /** その UUID の、予約して完了を受け取っていない世代 → 差分ならその基準の世代（全体なら `null`。#84） */
    private val inFlight = HashMap<UUID, HashMap<Long, Long?>>()

    /** その UUID の今の基準（次の差分が指す全体の世代。#83）。全体の世代の完了を受け取ったときに進む */
    private val bases = HashMap<UUID, DeltaBase>()

    /** その UUID の登録（claim・ID を振ったときに作り、`delete` で消す。古い登録の完了は表を進めない。#84） */
    private val registrations = HashMap<UUID, Registration>()

    /** 受け取ったが、まだ [pollCompleted] で返していない完了（[write] が自分の分だけ抜く） */
    private val ready = ArrayList<SaveCompletion>()

    /**
     * ディレクトリがあるかもしれない UUID（#579。新しい ID の重なりの確かめに使い、ディスクは見ない。ADR 0084 の規則 2）。
     *
     * 不変条件: 開いたときに [root] にあった名前（UUID として読めるもの。大文字も）∪ このストアがディレクトリを作りうる ID
     * （[newUuid] が返したもの・`owner.bin` を書こうとしたもの）を含む。サーバーが動いている間は外さない（`delete` や、
     * 新しく振った `owner.bin` が書けなかったときに消えても、多めに持つ側に倒す）。動いている間に外から置かれたディレクトリは見ない
     */
    private val knownDirectories = HashSet<UUID>()

    /** 開いたときに [root] にあった、UUID として読める名前（大文字も。そのままの綴り。#564 の掃除が使う。開いた後は変えない） */
    private val scannedNames = ArrayList<String>()

    // ---- 書き込みのスレッドの持ち物 ----

    /**
     * UUID → 世代 → その世代が指す基準の世代（全体の世代なら `null`。#83）。ファイルの頭の写し（キャッシュ）で、
     * 忘れても次に要るときに [deltaBaseReader] で読み直すだけ。消せた世代・`delete` で忘れる
     */
    private val baseOf = ConcurrentHashMap<UUID, HashMap<Long, Long?>>()

    /** どの世代がどのモジュールを指すかと、持ち主ごとの総量（#1285） */
    private val ledger = SaveLedger(modules)

    /** このサーバーで書いたディレクトリ（初めて書く前に、残った `*.tmp` を片付ける。#84 の規則 8） */
    private val initialized: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    /**
     * 新しく振った `owner.bin` が書けなかった UUID（後続の仕事は書かずに失敗で返す。#84 の規則 7b）。外すのは、メインスレッドが
     * 「使えない」の失敗の完了を全部受け取り（[unreceivedUnusable] にない）、かつその UUID の仕事が残っていないとき
     * （#566。仕事が尽きた時点で外すと、受け取る前に入れた後続が書かれる）。`owner.bin` の書き込みが成功したときも外す
     */
    private val unusable: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    /**
     * UUID → 積んだが、メインスレッドがまだ受け取っていない「使えない」の失敗の完了（[Done.unusable]）の数（#566・#585）。
     * 受け入れ直しで同じ ID の `owner.bin` の失敗が 2 回以上続いても、最後の失敗を受け取るまで [unusable] を外さないよう、集合でなく数で持つ。
     * [accept] は「数を減らす → 仕事が残っているか見る」、[finishTask] は「数を増やす → 完了を積む → 仕事の数を減らす → ここにあるか見る」
     * の順なので、どちらかが必ず最後の仕事・最後の受け取りの後に [unusable] から外す
     */
    private val unreceivedUnusable = ConcurrentHashMap<UUID, Int>()

    // ---- 両方が触る ----

    /** 総量の上限で断り始めたことをログに出した持ち主（#1285。上限の中に戻ったら外す） */
    private val overLimitLogged: MutableSet<FairShareGroup> = ConcurrentHashMap.newKeySet()

    /** UUID → 列に入れて終わっていない仕事の数 */
    private val outstanding = ConcurrentHashMap<UUID, Int>()
    private val pendingBytesCounter = AtomicLong()
    private val pendingTasks = AtomicInteger()

    /** 列から抜けた（走り終えた・断られた）仕事の累計（[finishedCount]。#852） */
    private val finishedTasks = AtomicLong()
    private val completed = ConcurrentLinkedQueue<Done>()
    private val waitLock = ReentrantLock()
    private val progress = waitLock.newCondition()

    /** 開いたときに [root] の名前を読んだ回数（数え口。テストが「振るときにディスクを見ない」を確かめる。#579） */
    internal var directoryScans: Int = 0
        private set

    /** 新しい ID の候補を作る口（テストが差し替える。既定は [UUID.randomUUID]。#579） */
    internal var uuidSource: () -> UUID = UUID::randomUUID

    // ---- owner.bin の先読み（#585） ----

    /**
     * 先読みの結果（#585・#869）。先読みのスレッドが 1 件読むたびに入れ（読み終えた ID は、その時点で claim が使える）、
     * メインスレッドが claim で使うときに抜く。ない ID は、まだ読んでいない（または先読みしない・読まない）
     */
    private val prefetched = ConcurrentHashMap<UUID, OwnerLookup>()

    /** 先読みのスレッドが終わった（[ownerPrefetchDone]） */
    @Volatile
    private var prefetchFinished: Boolean = false

    /**
     * 先読みのスレッドが終わったら開く門（[awaitOwnerPrefetch]。テストが壁時計の期限なしで終わりを待つため。#878）。
     * `init` より上に置く（先読みのスレッドは `init` で始まるので、ここより下だと作る前の門に触る。#869）
     */
    private val prefetchDoneSignal = CountDownLatch(1)

    /** 先読みが読む ID（[startOwnerPrefetch] のときの [knownDirectories]。メインスレッドだけが触る。#869） */
    private var prefetchIds: Set<UUID> = emptySet()

    /** 先読みのスレッドに、順番より先に読んでほしい ID（待っている claim の ID。#869）。先読みのスレッドが毎回先に見る */
    private val prefetchUrgent = ConcurrentLinkedQueue<UUID>()

    /**
     * 先読みのスレッドが読まない ID（このサーバーで触った ID。[touched] の写しで、どのスレッドからも読める。#585）。
     * 触った ID は、書き込みのスレッドが `owner.bin` を置き換えうる。Windows では、開いているファイルへの置き換え（`ATOMIC_MOVE`）が
     * 失敗するので、触った ID は先読みで開かない（[awaitPrefetchRead]）
     */
    private val prefetchSkip: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    /** 先読みのスレッドが今読んでいる ID（[prefetchReading]）と、[prefetchSkip] の確かめを守る錠（#585） */
    private val prefetchLock = ReentrantLock()
    private val prefetchIdle = prefetchLock.newCondition()

    /** 先読みのスレッドが今開いている `owner.bin` の ID（[prefetchLock] の中で読み書きする） */
    private var prefetchReading: UUID? = null

    /** 先読みの仕事を作ってから、その仕事が終わるまで真 */
    @Volatile
    private var prefetchRunning: Boolean = false

    /** 先読みの値で claim した回数（数え口。#585） */
    public var prefetchHits: Long = 0
        private set

    /** 先読みのスレッドが `owner.bin` を読む口（テストが、読みの途中で止めるために差し替える。#585） */
    internal var prefetchOwnerReader: (Path) -> OwnerRecord? = { OwnerRecord.read(it) }

    /** 先読みのスレッドが終わったか（数え口・テスト用） */
    public val ownerPrefetchDone: Boolean get() = prefetchFinished

    /**
     * 先読みのスレッドが終わるまで待つ（テスト用。#878）。[startOwnerPrefetch]（`prefetchOwners` を含む）で先読みを始め、
     * その仕事が走った後だけ返る。始めていない置き場や、仕事を走らせない runner では返らない。
     * メインスレッドや tick からは呼ばない（メインスレッドは先読みを待たない。ADR 0084）。待ち終えた後は、先読みの結果
     * （[prefetchHits] の元になる表など）がすべて見える
     */
    @Throws(InterruptedException::class)
    internal fun awaitOwnerPrefetch() {
        prefetchDoneSignal.await()
    }

    /**
     * 開いたときに [root] にあった ID（[knownDirectories] の今の中身）の `owner.bin` を読む仕事を作り、[runner] で走らせる（#585）。
     * 読むのは別のスレッドで、1 件読むたびに結果を [prefetched] に入れる（#869）。毎回、先に [prefetchUrgent]（待っている claim の ID）を見る。
     * このサーバーで触った ID（claim・`delete`）には使わず、読む前に触っていたら開かない（書き込みのスレッドの `owner.bin` の置き換えと
     * 重ねない。[awaitPrefetchRead]）
     */
    internal fun startOwnerPrefetch(runner: (Runnable) -> Unit) {
        val ids = knownDirectories.toList()
        prefetchIds = ids.toHashSet()
        prefetchRunning = true
        runner(
            Runnable {
                val start = System.nanoTime()
                val order = ids.iterator()
                val done = HashSet<UUID>(ids.size * 2)
                try {
                    while (true) {
                        val id = prefetchUrgent.poll() ?: (if (order.hasNext()) order.next() else break)
                        if (!done.add(id)) continue
                        val skip = prefetchLock.withLock {
                            (id in prefetchSkip).also { if (!it) prefetchReading = id }
                        }
                        if (skip) continue
                        try {
                            // 読みを止める（prefetchReading を外す）前に入れる。メインスレッドは、結果がなければ待つ側に回す
                            prefetched[id] = readOwnerWith(prefetchOwnerReader, id)
                        } finally {
                            prefetchLock.withLock {
                                prefetchReading = null
                                prefetchIdle.signalAll()
                            }
                        }
                    }
                } finally {
                    // 結果を全部入れてから下ろす（メインスレッドは、下りたのを見てから「先読みでは来ない」とする。[ensureOwnerRead]）
                    prefetchRunning = false
                    prefetchFinished = true
                    prefetchDoneSignal.countDown()
                }
                val millis = (System.nanoTime() - start) / 1_000_000.0
                LOG.log(System.Logger.Level.INFO, "Prefetched owner.bin of ${ids.size} machines in $root (${"%.1f".format(millis)} ms)")
            },
        )
    }

    /** [id] の `owner.bin` を [reader] で読む（先読み・書き込みのスレッドと、[readOwner]。例外は [OwnerLookup.Unreadable] にする） */
    private fun readOwnerWith(reader: (Path) -> OwnerRecord?, id: UUID): OwnerLookup = try {
        reader(directoryOf(id).resolve(OwnerRecord.FILE_NAME))?.let { OwnerLookup.Found(it) } ?: OwnerLookup.Missing
    } catch (e: IOException) {
        OwnerLookup.Unreadable("${e.message}")
    } catch (e: RuntimeException) {
        OwnerLookup.Unreadable("$e")
    }

    /** [id] を触った（claim・`delete`・振った）。先読みの値を使わず、先読みのスレッドもその ID を開かない（#585） */
    private fun touch(id: UUID) {
        touched += id
        prefetchSkip += id
    }

    /**
     * 書き込みのスレッドで、[id] の `owner.bin` を置き換える・消す前に、先読みのスレッドと列の外の読み手（#877）がそのファイルを
     * 読み終えるのを待つ（#585）。Windows では、開いているファイルへの `ATOMIC_MOVE`（`REPLACE_EXISTING`）が `AccessDeniedException` になるため。
     * メインスレッドは、その仕事を入れる前に [touch] で [prefetchSkip] に入れ、[outstanding] を増やしているので、ここを抜けた後に
     * 先読みも読み手も [id] を開くことはない（読み手は、開く前に錠の中で [outstanding] を見る）。待つのは読みの 1 回分まで（1 件数 ms）で、
     * 読み手に頼んだがまだ開いていない読みは待たない。先読みが終わり、読み手も始めていなければ錠を取らない
     */
    private fun awaitPrefetchRead(id: UUID) {
        if (!prefetchRunning && !sideReaderStarted) return
        prefetchLock.withLock {
            while (prefetchReading == id || sideReading == id) prefetchIdle.awaitUninterruptibly()
        }
    }

    // ---- 列の外の owner.bin の読み手（#877） ----

    /**
     * 読み手の列（#960）: 頼んで、まだ要る読み（ID → [requestedReads] の番号）を、頼んだ順に持つ。ID ごとに 1 件（列に (id, 番号) がある間は
     * [requestedReads] にも同じ番号があり、[ensureOwnerRead] は頼み済みの ID を頼み直さないので、列にある ID を列の中で頼み直すことはない。
     * 取り消して頼み直した ID は、列の末尾に入り直す）。メインスレッドが頼むときに入れ、その ID の待ちがなくなったら外し（[forgetReads]。O(1)）、読み手のスレッドは
     * 先頭を取り出して外してから読む。取り消した読みは列から消えるので開かず（チャンクのアンロードで多数の待ちが消えても、ディスクの読みを
     * 無駄にしない）、列の長さは、読みを頼んでまだ読み手が取り出していない待ちの ID の数を超えない（先頭の読みがストレージの遅れで止まり、
     * その間に読み込みと解放を何度繰り返しても、読み込みの回数に比例して伸びない）。[sideQueueLock] の中で読み書きする
     */
    private val sideQueue = LinkedHashMap<UUID, Long>()

    /** [sideQueue] と [sideQueueClosed] を守る錠（持つのは出し入れの一瞬だけ。[prefetchLock] とは同時に持たない） */
    private val sideQueueLock = ReentrantLock()
    private val sideQueueReady = sideQueueLock.newCondition()

    /** 読み手を止める（[stopSideReader]。[sideQueueLock] の中で読み書きする）。止めた後も、それまでに頼まれていた分は読んでから抜ける */
    private var sideQueueClosed: Boolean = false

    /** 読み手が今開いている `owner.bin` の ID（[prefetchLock] の中で読み書きする） */
    private var sideReading: UUID? = null

    /**
     * 読み手が列から取り出して、まだ結果を [ownerReadResults] に入れていない頼み（読み手のスレッドが書く。#960）。
     * 読み手が途中で死んだら（[recoverDeadSideReader]）、メインスレッドがこれを見て頼み直す
     */
    @Volatile
    private var sideTaken: Pair<UUID, Long>? = null

    /**
     * 読み手が `owner.bin` を開きうる（[awaitPrefetchRead] が錠を取る印）。スレッドの起動を試みる前に真にし、一度真にしたら戻さない
     * （起動に失敗したときは、書き込みのスレッドが余分に錠を取るだけ。#960）。スレッドが動いているかは [sideReaderThread] で見る
     */
    @Volatile
    private var sideReaderStarted: Boolean = false

    /** 読み手を止めた（[close]）。止めた後の読みは、書き込みの列に回す */
    @Volatile
    private var sideReaderClosed: Boolean = false

    /** 読み手のスレッド（起動に成功してからだけ入れ、止める前に死んだのを見たら外す。#960。メインスレッドだけが触る） */
    private var sideReaderThread: Thread? = null

    /**
     * 読み手のスレッドの起動に最後に失敗した時刻か、止める前に死んだのを最後に見た時刻（`System.nanoTime`。#960）。
     * 続けて失敗していなければ `null`。メインスレッドだけが触る
     */
    private var sideReaderFailedAt: Long? = null

    /**
     * 読み手のスレッドを作って始める口（テストが、起動の失敗を差し込むために差し替える。#960）。始めたスレッドを返す。
     * 投げたら（`OutOfMemoryError: unable to create native thread` など）、その頼みは書き込みの列に回す
     */
    internal var sideReaderThreadStarter: (Runnable) -> Thread = { body ->
        Thread(body, "KiBi-OwnerReader").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 読み手のスレッドの起動に失敗してから、または止める前に死んだのを見てから、次に起動を試みるまでの間（ナノ秒。#960。仮の内部の値）。
     * 資源が戻らないままチャンクの読み込みで多数の台が来ても、作ったスレッドが続けてすぐ死んでも、台ごとにスレッドの生成を試みない
     * （その間の読みは書き込みの列に回す）。テストは 0 にする
     */
    internal var sideReaderRetryNanos: Long = TimeUnit.SECONDS.toNanos(1)

    /** 列の外の読み手が `owner.bin` を読む口（テストが、読みの途中で止めるために差し替える。GameTest も使う。#877） */
    @Volatile
    public var sideOwnerReader: (Path) -> OwnerRecord? = { OwnerRecord.read(it) }

    /** claim のために、列の外の読み手に `owner.bin` の読みを頼んだ回数（数え口。#877） */
    public var sideOwnerReadRequests: Long = 0
        private set

    /** 列の外の読み手が、開く前にその ID の仕事が列に入ったのを見て読まず、書き込みの列に回し直した回数（数え口。#877） */
    public var sideOwnerReadRetries: Long = 0
        private set

    /** 列の外の読み手のスレッドが、止める前に死んでいたのを見た回数（数え口・テスト用。#960） */
    internal var sideReaderDeaths: Long = 0
        private set

    /** 列の外の読み手のスレッドの起動に失敗した回数（数え口・テスト用。#960） */
    internal var sideReaderStartFailures: Long = 0
        private set

    /** 列の外の読み手のスレッドが動いているか（テスト用。[close] で止まる） */
    internal val sideReaderAlive: Boolean get() = sideReaderThread?.isAlive == true

    /** 読み手の列の長さ（頼んで、まだ読み手が取り出していない読みの数。テスト用。#960） */
    internal val sideReadQueueLength: Int get() = sideQueueLock.withLock { sideQueue.size }

    /**
     * 読み手のスレッドを始める（最初の頼みのとき。置き場に 1 本で、台数によらない）。動いている（始められた）なら `true`。
     * 起動に失敗したら（#960）`false` を返し、[sideReaderRetryNanos] の間は試み直さない（`false` のまま）。止める前に死んだのを見たとき
     * （[recoverDeadSideReader]）も同じ間を置く。warn は、続けて失敗したうちの最初の 1 回と、その後に始められたときだけ出す
     * （死んだのを見たときは、その warn が最初の 1 回になる）。失敗した・死んだ [Thread] は使い回さず、試み直すときは新しく作る
     */
    private fun startSideReader(): Boolean {
        val running = sideReaderThread
        if (running != null) {
            if (running.isAlive) return true
            // 止める前に死んでいた（#960）: 残った頼みを頼み直せるようにしてから、下で作り直す
            recoverDeadSideReader()
        }
        val now = System.nanoTime()
        val failedAt = sideReaderFailedAt
        if (failedAt != null && now - failedAt < sideReaderRetryNanos) return false
        // 試みる前に立てる: 始まったスレッドが開きうるときは、書き込みのスレッドから必ず真に見える（[awaitPrefetchRead]）
        sideReaderStarted = true
        val thread = try {
            sideReaderThreadStarter(Runnable(::runSideReader))
        } catch (e: Throwable) {
            // OutOfMemoryError（ネイティブのスレッド・ヒープ）など。チャンクの読み込み（claimOrDefer の呼び手）まで上げない
            sideReaderStartFailures++
            if (failedAt == null) {
                LOG.log(System.Logger.Level.WARNING, "Failed to start the owner reader of $root; reading owner.bin on the save writer instead", e)
            }
            sideReaderFailedAt = now
            return false
        }
        if (failedAt != null) {
            LOG.log(System.Logger.Level.WARNING, "Started the owner reader of $root again (failed starts so far: $sideReaderStartFailures, unexpected stops so far: $sideReaderDeaths)")
        }
        sideReaderFailedAt = null
        sideReaderThread = thread
        return true
    }

    /** 読み手に [id] の読みを頼む（番号 [seq]。[id] は列にない。頼み済みは [ensureOwnerRead] が弾く）。列が空だったときだけ読み手を起こす（メインスレッド） */
    private fun offerSideRead(id: UUID, seq: Long) {
        sideQueueLock.withLock {
            val wasEmpty = sideQueue.isEmpty()
            sideQueue[id] = seq
            if (wasEmpty) sideQueueReady.signal()
        }
    }

    /**
     * 読み手のスレッドが、止める（[close]）前に死んでいたら（#960）、その頼みを頼み直せるようにする（メインスレッド。[pollDeferredClaims] の
     * 初めと [startSideReader] が呼ぶ）。読みの `try` の外の Error（メモリ不足など）や割り込みで抜けると、読み手のいない列に頼みが残り、
     * 取り出し済みの 1 件も結果を返さないまま、その台が待ちの上限で新しい UUID になるため。死んだスレッドの結果を先に受け取ってから、
     * 列に残った頼みと取り出し済みの 1 件（[sideTaken]）のうち、まだ結果を待っているものを [requestedReads] から外す（次の [ensureOwnerRead] が、
     * 新しい番号で読み手を作り直すか、書き込みの列に回す）。死んだのを見たら、起動の失敗と同じく [sideReaderRetryNanos] の間は作り直さない
     * （続けてすぐ死ぬとき、待ちの ID ごとにスレッドの生成と warn を繰り返さず、その間の頼みは書き込みの列で読む）。warn は、続けた失敗・死の
     * 最初の 1 回だけ出す。動いている・止めた・始めていなければ何もしない
     */
    private fun recoverDeadSideReader() {
        val thread = sideReaderThread ?: return
        if (sideReaderClosed || thread.isAlive) return
        // isAlive が偽を返した後は、死んだスレッドの書き込み（結果・sideTaken）がすべて見える
        sideReaderThread = null
        sideReaderDeaths++
        if (sideReaderFailedAt == null) {
            LOG.log(System.Logger.Level.WARNING, "The owner reader of $root stopped unexpectedly; requesting its reads again")
        }
        sideReaderFailedAt = System.nanoTime()
        drainOwnerReadResults()
        val left = sideQueueLock.withLock { sideQueue.entries.map { it.key to it.value }.also { sideQueue.clear() } }
        val taken = sideTaken
        sideTaken = null
        for ((id, seq) in left + listOfNotNull(taken)) {
            if (requestedReads[id] == seq) requestedReads.remove(id)
        }
        // 読みの finally で外すので開いたまま死ぬことはないが、書き込みのスレッドを待たせ続けないように外しておく
        prefetchLock.withLock {
            sideReading = null
            prefetchIdle.signalAll()
        }
    }

    /** 読み手の列から [id] の頼みを外す（O(1)。メインスレッド） */
    private fun dropSideRead(id: UUID) {
        sideQueueLock.withLock { sideQueue.remove(id) }
    }

    /**
     * 読み手のスレッドの本体。頼まれた順に読み、結果を [ownerReadResults] に番号つきで入れる。列の先頭を錠の中で取り出して外し、錠を離してから、
     * 開く前に [prefetchLock] の中で、その ID の仕事が列に残っていないかを見る: 残っていれば読まず、「やり直し」（値が `null`）を返す
     * （メインスレッドが書き込みの列に回し直す。前の仕事の前のディスクを読まず、書き込みのスレッドの置き換えとも重ねない）。
     * 読みが落ちても（Error も）「読めなかった」で返す。止められたら（[stopSideReader]）、それまでに頼まれていた分を読んでから抜ける。
     * 止める前に抜けたら（読みの `try` の外の Error・割り込み）、残った頼みと取り出し済みの 1 件は、メインスレッドが [recoverDeadSideReader] で頼み直す
     * （メインスレッドが気づく前に止めたときは、[stopSideReader] が読めなかったとして返す）
     */
    private fun runSideReader() {
        while (true) {
            val (id, seq) = try {
                sideQueueLock.withLock {
                    while (sideQueue.isEmpty() && !sideQueueClosed) sideQueueReady.await()
                    val entries = sideQueue.entries.iterator()
                    if (entries.hasNext()) {
                        // 外す前に読む（Map.Entry は、イテレーターが返した後に元の Map が変わると振る舞いが未定義）
                        val first = entries.next()
                        val taken = first.key to first.value
                        entries.remove()
                        sideTaken = taken
                        taken
                    } else {
                        null
                    }
                }
            } catch (_: InterruptedException) {
                null
            } ?: break
            val open = prefetchLock.withLock {
                (!outstanding.containsKey(id)).also { if (it) sideReading = id }
            }
            if (!open) {
                ownerReadResults.add(OwnerRead(id, seq, null))
                sideTaken = null
                continue
            }
            val value = try {
                readOwnerWith(sideOwnerReader, id)
            } catch (e: Throwable) {
                LOG.log(System.Logger.Level.WARNING, "Failed to read owner.bin of $id", e)
                OwnerLookup.Unreadable("$e")
            } finally {
                prefetchLock.withLock {
                    sideReading = null
                    prefetchIdle.signalAll()
                }
            }
            ownerReadResults.add(OwnerRead(id, seq, value))
            sideTaken = null
        }
        // 止める前に割り込みで抜けたときは、残った頼みを列に残す（メインスレッドが死んだのを見て頼み直す。気づく前に止めたら stopSideReader が返す。#960）
        if (!sideReaderClosed) return
        // 止めた後に割り込みで抜けたときに残った頼みは、読めなかったとして返す（書き込みの口が閉じたときと同じ）
        val left = sideQueueLock.withLock { sideQueue.entries.map { it.key to it.value }.also { sideQueue.clear() } }
        for ((id, seq) in left) ownerReadResults.add(OwnerRead(id, seq, OwnerLookup.Unreadable("the owner reader is closed")))
    }

    /**
     * 読み手を止めて join する（[close]）。止まれば（始めていなければ）`true`。止まった後に、列に残った頼みと取り出し済みの 1 件（[sideTaken]）が
     * あれば（止める前に死んでいて、メインスレッドがまだ気づいていなかった。#960）、読めなかったとして返す（止めた後は [recoverDeadSideReader] が
     * 頼み直さないので、返さないとその ID の待ちが上限まで残る）
     */
    private fun stopSideReader(timeoutMillis: Long): Boolean {
        sideReaderClosed = true
        val thread = sideReaderThread ?: return true
        sideQueueLock.withLock {
            sideQueueClosed = true
            sideQueueReady.signalAll()
        }
        try {
            thread.join(timeoutMillis.coerceAtLeast(1))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (thread.isAlive) return false
        // isAlive が偽を返した後は、読み手の書き込み（結果・sideTaken）がすべて見える。ふつうに抜けたなら、列は空で取り出し済みもない
        val left = sideQueueLock.withLock { sideQueue.entries.map { it.key to it.value }.also { sideQueue.clear() } }
        val taken = sideTaken
        sideTaken = null
        val unread = left + listOfNotNull(taken)
        if (unread.isNotEmpty()) {
            LOG.log(System.Logger.Level.WARNING, "The owner reader of $root had stopped before close; ${unread.size} reads are returned as unreadable")
            for ((id, seq) in unread) ownerReadResults.add(OwnerRead(id, seq, OwnerLookup.Unreadable("the owner reader is closed")))
        }
        return true
    }

    /**
     * [root] の名前を一度だけ読み、[knownDirectories] に入れる（#579。サーバーの起動時）。名前だけを見て、エントリごとに stat しない
     * （ファイルでも、今までの `Files.exists` と同じく避ける）。`Files.isDirectory(root)` が偽のとき（根がない・根がファイル・
     * 親に入れないなどでディレクトリかどうか判定できない）は、warn を出さずに空の集合で始める（新しいワールドでは根がないのがふつう）。
     * warn が出るのは、列挙（`newDirectoryStream` 以降）に失敗したときだけで、読めた分だけで始める
     */
    private fun scanDirectories() {
        directoryScans++
        val start = System.nanoTime()
        try {
            if (!Files.isDirectory(root)) {
                // 根がないと確かに分かるときだけ、全部読めたとする（根がファイル・入れないなどは、claim が読む側に倒す）
                scanComplete = Files.notExists(root)
            } else {
                openRootEntries(root).use { entries ->
                    for (entry in entries) {
                        val name = entry.fileName?.toString() ?: continue
                        if (name.length != UUID_NAME_LENGTH) continue
                        try {
                            knownDirectories += UUID.fromString(name)
                            scannedNames += name
                        } catch (_: IllegalArgumentException) {
                            // UUID の名前でないものは読み飛ばす
                        }
                    }
                }
                scanComplete = true
            }
        } catch (e: IOException) {
            LOG.log(System.Logger.Level.WARNING, "Failed to list machine directories in $root; continuing with ${knownDirectories.size} entries", e)
        } catch (e: RuntimeException) {
            // DirectoryIteratorException（反復中の IOException）・SecurityException など
            LOG.log(System.Logger.Level.WARNING, "Failed to list machine directories in $root; continuing with ${knownDirectories.size} entries", e)
        }
        val millis = (System.nanoTime() - start) / 1_000_000.0
        LOG.log(System.Logger.Level.INFO, "Found ${knownDirectories.size} machine directories in $root (${"%.1f".format(millis)} ms)")
    }

    /** 世代のファイルの頭から基準を読む（#83。テストが差し替える。既定は [MachineSnapshot.readDeltaBase]） */
    internal var deltaBaseReader: (Path) -> DeltaBase? = { path ->
        DataInputStream(BufferedInputStream(Files.newInputStream(path), 64)).use { MachineSnapshot.readDeltaBase(it) }
    }

    /** ディレクトリの中の名前を列挙する口（テストが、列挙の失敗を差し込むために差し替える。#1283。[listGenerations] だけが使う） */
    internal var generationLister: (Path) -> Stream<Path> = { Files.list(it) }

    /** 掃除のために、ディレクトリの世代が参照するモジュールを読む口（テストが、見落としを差し込むために差し替える。#1283） */
    internal var moduleReferenceReader: (Path) -> Set<String>? = { readReferencesIn(it) }

    private class Marks(var current: Long? = null) {
        /** 印が最後に変わる直前の値（[previous2] はその1つ前）。`claim` 直後・ID の振り直し直後は空 */
        var previous: Long? = null
        var previous2: Long? = null

        fun moveTo(value: Long) {
            previous2 = previous
            previous = current
            current = value
        }
    }

    /** UUID の登録（中身は持たない。同じものかだけを見る） */
    private class Registration

    /**
     * 書き込みのスレッドで終わった世代の書き込み（[pollCompleted] でメインスレッドが受け取る）。[pending] が `null` なのは、claim の
     * `owner.bin` だけを書く仕事の失敗（#585。[ownerOnly] がその ID。外には返さず、ID を外すだけ）
     */
    private class Done(
        val pending: PendingSave?,
        val registration: Registration?,
        val self: MachineOwner,
        val snapshot: MachineSnapshotSource?,
        val result: WriteResult?,
        val error: IOException?,
        /** 書けた全体の世代（冷えた起動の写しでないもの）なら、それを指す基準 */
        val newBase: DeltaBase? = null,
        /** この UUID は `owner.bin` が書けず、使えない（規則 7b） */
        val unusable: Boolean = false,
        /** `owner.bin` だけを書く仕事の ID（[pending] が `null` のとき） */
        val ownerOnly: UUID? = null,
    )

    /** [id] のディレクトリ */
    public fun directoryOf(id: UUID): Path = root.resolve(id.toString())

    /** [id] の世代 [generation] のファイル */
    public fun generationFile(id: UUID, generation: Long): Path = directoryOf(id).resolve("$generation$GENERATION_SUFFIX")

    // ---- 持ち主の確かめ ----

    /**
     * 読み込まれたブロックエンティティ（位置 [self]）の NBT の値で、持ち主を確かめる（#81 の 8.）。例外を投げない。
     *
     * 判定の順: 値の検査 → 索引の重複 → `owner.bin` がない（自分を持ち主に）→ 持ち主が自分 → 引き取り（NBT の epoch が記録以上）→ 古い写し。
     * 新しい UUID にしたときも索引に入れる（[assignNewId]）。通った ID は索引に入れる（外すのは呼び出し側。アンロード・`setRemoved`）。
     *
     * メインスレッドでは `owner.bin` を書かない（#585。ADR 0084 の規則 7a）。引き取りの `owner.bin` は書き込みの列に入れ、`owner.bin` が
     * なかったとき・新しい UUID は最初の世代の前に書く。書けなければ、メインスレッドが完了を受け取ったときにその ID を外し（規則 7b）、
     * 次の [submit] が振り直す。`owner.bin` を読むのは、覚えておらず、このサーバーで消した ID でも、開いたときに根になかった ID でもなく、
     * 先読みの値も使えないときだけ。そのときその UUID の仕事が列に残っていれば、終わるのを待ってから読む（上限 [claimWaitMillis]。
     * 過ぎたら新しい UUID）。
     *
     * この口は、読みが要れば呼んだスレッドで読む（テスト・スレッドのない置き場用）。サーバーのメインスレッドは [claimOrDefer] を使う（#869）。
     * ただし、マシンのある台（動いている・復元の途中）が `/data merge` で ID を得たときは、サーバーのメインスレッドもこの口を使う
     * （待つと、待つ間の取り出しが飛ばされて状態を失い、電源ボタンも効かなくなるため。読みの要る ID なら、メインスレッドで読み、
     * その前に列の仕事を最大 [claimWaitMillis] 待つ。数え口は [mainOwnerReads]。ADR 0084 の規則 7a）
     */
    public fun claim(rawId: String?, rawGeneration: Long, rawEpoch: Long, self: MachineOwner): Claim {
        val start = System.nanoTime()
        try {
            return claimInner(rawId, rawGeneration, rawEpoch, self, defer = false)!!
        } finally {
            claimCount++
            claimNanos += System.nanoTime() - start
        }
    }

    // ---- 読みの要る claim の待ち（#869。ADR 0084 の規則 7a） ----

    /** 待っている claim（[claimOrDefer]） */
    private class DeferredEntry(
        val key: Any,
        val rawId: String,
        val rawGeneration: Long,
        val rawEpoch: Long,
        val self: MachineOwner,
        val since: Long,
    ) {
        /** 呼び手が壊された（[deleteWhenClaimed]）。確定しても返さず、自分の ID に決まればディレクトリを消す（#1223） */
        var deleteWhenOwned: Boolean = false
    }

    /** ID → 待っている claim（来た順。メインスレッドだけが触る）。ID の並びも入れた順（確定の順を決まったものにする） */
    private val deferredById = LinkedHashMap<UUID, ArrayDeque<DeferredEntry>>()

    /** 待ちの鍵 → 待っている claim（[cancelDeferredClaim]。鍵は参照で比べる） */
    private val deferredByKey = java.util.IdentityHashMap<Any, Pair<UUID, DeferredEntry>>()

    /** 書き込みのスレッド・列の外の読み手に読みを頼んだ ID → 頼んだ番号（古い頼みの結果を捨てる。メインスレッドだけが触る） */
    private val requestedReads = HashMap<UUID, Long>()

    /** 先読みのスレッドに先に読んでほしいと頼んだ ID（同じ ID を何度も積まない。メインスレッドだけが触る） */
    private val urgentRequested = HashSet<UUID>()

    /** 書き込みのスレッド・列の外の読み手が読んで、まだ claim に使っていない `owner.bin`（メインスレッドだけが触る。その ID の待ちがなくなったら捨てる） */
    private val ownerReads = HashMap<UUID, OwnerLookup>()

    /**
     * 書き込みのスレッド・列の外の読み手が読んだ `owner.bin`（メインスレッドが [pollDeferredClaims] で受け取る）。[value] が `null` なのは、
     * 読み手が開く前にその ID の仕事が列に入ったのを見て、読まなかったとき（やり直し。#877）
     */
    private class OwnerRead(val id: UUID, val seq: Long, val value: OwnerLookup?)

    private val ownerReadResults = ConcurrentLinkedQueue<OwnerRead>()
    private var readSeq = 0L

    /** 書き込みのスレッドが claim のために `owner.bin` を読む口（テストが差し替える。#869） */
    internal var writerOwnerReader: (Path) -> OwnerRecord? = { OwnerRecord.read(it) }

    /** [claimOrDefer] が待ちにした回数（数え口。#869） */
    public var deferredClaims: Long = 0
        private set

    /** 今待っている claim の数（数え口。#869。壊された台の待ち（[deleteWhenClaimed]）は数えない） */
    public val waitingClaims: Int get() = deferredByKey.size

    /** 待ちにしてから確定するまでの時間の最大（ナノ秒。数え口。#869） */
    public var maxDeferredClaimNanos: Long = 0
        private set

    /** 先読みのスレッドに、順番より先に読んでほしいと頼んだ回数（数え口。#869） */
    public var prefetchRequests: Long = 0
        private set

    /** claim のために、書き込みのスレッドに `owner.bin` の読みを頼んだ回数（数え口。#869） */
    public var writerOwnerReadRequests: Long = 0
        private set

    /** 待ちにした claim が [claimWaitMillis] を過ぎ、読みを待たずに新しい UUID にした回数（数え口。#869） */
    public var deferredClaimTimeouts: Long = 0
        private set

    /**
     * [claim] と同じ判定をするが、メインスレッドで `owner.bin` を読まない（#869。ADR 0084 の規則 7a）。メインスレッドだけが呼ぶ。
     *
     * メモリで決まる（値の検査・索引の重複・覚えている `owner.bin`・消した ID・根になかった ID・先読みの値がある）なら、その場で結果を返す。
     * 読みが要るときは `null` を返して待ちにし、読みを先読みのスレッド（まだ読んでいなければ順番より先に）、列の外の読み手（先読みで決まらず、
     * その ID の仕事が列に残っていない ID。#877）か、書き込みのスレッド（残っている ID。列は全 ID で 1 本なので、そのとき列にあるすべての
     * 仕事の後ろ）に回す（[ensureOwnerRead]）。結果は後の tick の
     * [pollDeferredClaims] が [key] と一緒に返す。待ちが [claimWaitMillis] を過ぎたら、読みを待たずに新しい UUID にする
     * （`NEW_ID_UNREADABLE`、warn。同期の [claim] の待ちの上限と同じ）。
     * 同じ ID に待ちがあれば、後ろに並ぶ（確定は ID ごとに来た順）。同じ [key] の待ちがあれば、取り消してから出し直す。
     * 待っている間は索引に入れず、`owner.bin` も書かない。待ちを取り消すときは [cancelDeferredClaim]
     *
     * @param key 待ちの鍵（呼び手のブロックエンティティなど。参照で比べる）
     * @return 決まった結果。待ちにしたら `null`
     */
    public fun claimOrDefer(rawId: String?, rawGeneration: Long, rawEpoch: Long, self: MachineOwner, key: Any): Claim? {
        val start = System.nanoTime()
        try {
            cancelDeferredClaim(key)
            val id = CanonicalUuid.parse(rawId)
            val waiting = if (id != null) deferredById[id] else null
            if (waiting == null) {
                val claim = claimInner(rawId, rawGeneration, rawEpoch, self, defer = true)
                if (claim != null) return claim
            }
            // ここに来るのは、ID が読めて、読みが要る（か、その ID に待ちがある）ときだけ
            val entry = DeferredEntry(key, rawId!!, rawGeneration, rawEpoch, self, start)
            deferredById.getOrPut(id!!) { ArrayDeque() }.addLast(entry)
            deferredByKey[key] = id to entry
            deferredClaims++
            ensureOwnerRead(id)
            // 起動の直後には台数だけ来うるので、文字列は DEBUG のときだけ作る
            LOG.log(System.Logger.Level.DEBUG, java.util.function.Supplier { "Deferring the claim of $id at $self until its owner.bin is read" })
            return null
        } finally {
            claimCount++
            claimNanos += System.nanoTime() - start
        }
    }

    /** [key] の待ちを取り消す（アンロード・`setRemoved`・NBT の値が変わったとき。#869）。待ちがなければ何もしない。メインスレッドだけが呼ぶ */
    public fun cancelDeferredClaim(key: Any) {
        val (id, entry) = deferredByKey.remove(key) ?: return
        val queue = deferredById[id] ?: return
        queue.remove(entry)
        if (queue.isEmpty()) forgetWaiting(id)
    }

    /**
     * [key] の待ちを、確定したら消す待ちに変える（#1223。プレイヤーの破壊・爆発で、claim が `owner.bin` の読みを待つ間に壊されたとき。
     * 状態表の S03×E16）。生の ID だけでは持ち主が分からない（運んだ先や写しのものかもしれない）ので、その場では消さない。
     * 待ちは同じ ID の並びに残したまま（来た順の確定と、[seenThisSession] の「見た ID」はそのまま）鍵の表から外すので、後の
     * [cancelDeferredClaim]・[isClaimDeferred]・[waitingClaims] には出ない。確定したら [pollDeferredClaims] が返さずに片付ける:
     * `KEPT`・`TAKEN_OVER`（その ID が自分のもの）なら索引から外して [delete]（`TAKEN_OVER` の `owner.bin` の書き込みの後に走る。FIFO）、
     * 新しい UUID（古い写し・重複・読めない・時間切れ）なら索引から外すだけで消さない（残りは掃除が拾う。ADR 0564）。
     * 置き場が閉じれば待ちごと失われる（同じく掃除が拾う）。待ちがなければ何もしない。メインスレッドだけが呼ぶ
     *
     * @return 待ちがあった
     */
    public fun deleteWhenClaimed(key: Any): Boolean {
        val (_, entry) = deferredByKey.remove(key) ?: return false
        entry.deleteWhenOwned = true
        return true
    }

    /**
     * テスト用（#869。GameTest が読みの要る claim を作る）: [id] の覚えている `owner.bin` を忘れ、開いたときに根にあった ID として扱う
     * （再起動の後と同じく、次の claim は `owner.bin` の読みを要する）。索引・登録・列の仕事には触らない
     */
    public fun forgetOwnerForTest(id: UUID) {
        owners.remove(id)
        unwrittenOwners.remove(id)
        deletedIds.remove(id)
        cleanupDeletesPending.remove(id)
        knownDirectories += id
    }

    /** [key] の claim が待っているか（テスト用） */
    public fun isClaimDeferred(key: Any): Boolean = deferredByKey.containsKey(key)

    /** 書き込みのスレッド・列の外の読み手の読みの結果を受け取る（古い番号の結果は捨てる。メインスレッド） */
    private fun drainOwnerReadResults() {
        while (true) {
            val read = ownerReadResults.poll() ?: break
            if (requestedReads[read.id] != read.seq) continue
            requestedReads.remove(read.id)
            val value = read.value
            if (value == null) {
                // やり直し: ensureOwnerRead が、その ID の仕事の後ろ（書き込みの列）に回し直す（#877）
                sideOwnerReadRetries++
                continue
            }
            ownerReads[read.id] = value
        }
    }

    /**
     * 待っている claim のうち、読みの結果がそろったものを確定して返す（#869。メインスレッドで毎 tick、[pollCompleted] の後に呼ぶ）。
     * 確定は ID ごとに来た順で、そのたびに [claim] と同じ判定（索引の重複・覚えている `owner.bin` を含む）をやり直す。
     * 待ちにしてから [claimWaitMillis] を過ぎた claim は、読みを待たずに新しい UUID にする（`NEW_ID_UNREADABLE`、warn）。
     * 返したものは待ちから外れている（索引にも入っている）ので、呼び手はその場で受け取る。壊された台の待ち（[deleteWhenClaimed]）は
     * 返さず、ここで片付ける（#1223）。待ちがなければ何もしない
     */
    public fun pollDeferredClaims(): List<DeferredClaim> {
        // 読み手が止める前に死んでいたら、その頼みを下の ensureOwnerRead で頼み直す（#960）
        if (sideReaderThread != null) recoverDeadSideReader()
        drainOwnerReadResults()
        if (deferredById.isEmpty()) return emptyList()
        val out = ArrayList<DeferredClaim>()
        val start = System.nanoTime()
        val ids = deferredById.entries.iterator()
        val left = ArrayList<UUID>()
        val waitLimit = TimeUnit.MILLISECONDS.toNanos(claimWaitMillis.coerceAtLeast(0))
        while (ids.hasNext()) {
            val (id, queue) = ids.next()
            // 判定の材料が何も変わっていなければ、判定をやり直さない（待ちの台数 × tick の、UUID の読み直しと索引の引きを避ける）。
            // 先頭の待ちが上限を過ぎていれば、下で新しい UUID にする
            if (!mayDecide(id) && start - queue.first().since <= waitLimit) {
                left += id
                continue
            }
            while (queue.isNotEmpty()) {
                val entry = queue.first()
                val claim = claimInner(entry.rawId, entry.rawGeneration, entry.rawEpoch, entry.self, defer = true)
                    ?: timedOut(id, entry, start, waitLimit)
                    ?: break
                queue.removeFirst()
                maxDeferredClaimNanos = maxOf(maxDeferredClaimNanos, System.nanoTime() - entry.since)
                if (entry.deleteWhenOwned) {
                    // 後ろの待ちの判定より前に片付ける（索引に残すと、後ろの写しが重複になる）
                    settleDeleted(entry, claim)
                } else {
                    deferredByKey.remove(entry.key)
                    out += DeferredClaim(entry.key, claim)
                }
            }
            if (queue.isEmpty()) {
                ids.remove()
                forgetReads(id)
            } else {
                left += id
            }
        }
        for (id in left) ensureOwnerRead(id)
        if (out.isNotEmpty()) claimNanos += System.nanoTime() - start
        return out
    }

    /**
     * 待ちが上限（[claimWaitMillis]）を過ぎた [entry] を、読みを待たずに新しい UUID にする（同期の [claim] が列の仕事を待ちきれなかったときと
     * 同じ `NEW_ID_UNREADABLE`。触った ID にはしない）。過ぎていなければ `null`。書き込みの列が長い（ほかの台の書き込みが詰まっている）・
     * 読みの仕事が落ちた・先読みが止まった、のどれでも、ケースが動かせないまま残らないようにする（#869）
     */
    private fun timedOut(id: UUID, entry: DeferredEntry, now: Long, waitLimit: Long): Claim? {
        if (now - entry.since <= waitLimit) return null
        deferredClaimTimeouts++
        return fresh(entry.self, ClaimResult.NEW_ID_UNREADABLE, "owner.bin of $id was not read within $claimWaitMillis ms")
    }

    /**
     * 壊された台の待ち（[deleteWhenClaimed]）が [claim] に確定した: 索引から外し、その ID が自分のもの（`KEPT`・`TAKEN_OVER`）なら
     * ディレクトリを消す（#1223）。新しい UUID に決まったときは消さない（元の ID の持ち主は分からないまま。新しい UUID はまだ
     * ディレクトリがない）
     */
    private fun settleDeleted(entry: DeferredEntry, claim: Claim) {
        val identity = claim.identity ?: return
        index.removeIfOwner(identity.id, entry.self)
        if (claim.result == ClaimResult.KEPT || claim.result == ClaimResult.TAKEN_OVER) {
            delete(identity.id)
            deletedAfterDeferredClaim++
        }
        LOG.log(System.Logger.Level.DEBUG, "Settled the claim of a removed machine at ${entry.self} as $claim")
    }

    /** 壊された台の待ち（[deleteWhenClaimed]）が自分の ID に決まり、ディレクトリを消した回数（数え口。#1223） */
    public var deletedAfterDeferredClaim: Long = 0
        private set

    /**
     * 待っている [id] の claim が、今の判定で決まりうるか（読みの結果が来た・先読みの値がある・索引に入った・覚えた・消した）。
     * 偽なら [claimInner] は必ず待ちを返すので、呼ばずに飛ばす
     */
    private fun mayDecide(id: UUID): Boolean =
        id in ownerReads || index.ownerOf(id) != null || owners.containsKey(id) || id in deletedIds ||
            (id !in touched && prefetched.containsKey(id))

    /** [id] の待ちがなくなった: 待ちの表と、頼んだ読み・読んだ結果を捨てる */
    private fun forgetWaiting(id: UUID) {
        deferredById.remove(id)
        forgetReads(id)
    }

    private fun forgetReads(id: UUID) {
        // 読み手の列からも外す（取り消した読みを開かず、列を今待っている ID の数に抑える。#960）
        if (requestedReads.remove(id) != null && sideReaderThread != null) dropSideRead(id)
        ownerReads.remove(id)
        urgentRequested.remove(id)
    }

    /**
     * 待っている [id] の `owner.bin` の読みを手配する（#869・#877）。頼んであれば何もしない（毎 tick 呼ばれるので O(1)）。
     *
     * 1. 先読みのスレッドがまだ読みうる（動いていて、開いたときの ID で、触っていない）なら、順番より先に読んでもらう
     * 2. そうでなく（先読みが終わった・触った ID・根の列挙が欠けて先読みにない ID）、その ID の仕事が列に残っていなくて、列の外の読み手
     *    （[sideOwnerReads]）のスレッドを使えるなら（[startSideReader] が真）、そちらに頼む。メインスレッドは列に仕事を入れる唯一のスレッドなので、残っていなければ前の仕事は全部終わっていて、
     *    ディスクは最終の形。ほかの ID の仕事の後ろに並ばないので、書き込みの列が詰まっていても数 tick で決まる。読み手は開く前に錠の中で
     *    もう一度見て、その間に仕事が入っていれば読まずに「やり直し」を返し、次の呼び出しが 3 に回す
     * 3. 残っていれば（または読み手を使わない置き場・読み手を止めた後・読み手のスレッドを始められなかったとき）、書き込みのスレッドの列に
     *    読む仕事を入れる（前の仕事の後のディスクを読むので、仕事の終わりを待たなくてよい）。読み手の起動の失敗や死を見てから
     *    [sideReaderRetryNanos] の間は、読み手を作り直さずにこちらへ回す（#960）。列は全 ID で 1 本なので、読みはそのとき列にあるすべての仕事の後に走る
     *
     * 待ちの長さは [claimWaitMillis] で抑える（[pollDeferredClaims]）
     */
    private fun ensureOwnerRead(id: UUID) {
        if (id in requestedReads || id in ownerReads) return
        if (id !in touched && prefetchRunning && id in prefetchIds) {
            if (urgentRequested.add(id)) {
                prefetchUrgent.add(id)
                prefetchRequests++
            }
            return
        }
        val seq = ++readSeq
        requestedReads[id] = seq
        // 読み手を始められなければ（#960）、下の書き込みの列で読む（読み手のいない列に頼みを残さない）
        if (sideOwnerReads && !sideReaderClosed && !outstanding.containsKey(id) && startSideReader()) {
            sideOwnerReadRequests++
            offerSideRead(id, seq)
            return
        }
        writerOwnerReadRequests++
        enqueue(id, 0, {
            // 読みが IOException・RuntimeException 以外で落ちても結果を返す（返さないと、頼み済みのままその ID の待ちが上限まで残る）
            val value = try {
                readOwnerWith(writerOwnerReader, id)
            } catch (e: Throwable) {
                ownerReadResults.add(OwnerRead(id, seq, OwnerLookup.Unreadable("$e")))
                throw e
            }
            ownerReadResults.add(OwnerRead(id, seq, value))
            null
        }, {
            ownerReadResults.add(OwnerRead(id, seq, OwnerLookup.Unreadable("the save writer is closed")))
            null
        }, blocksRestore = false)
    }

    /**
     * 次の [submit] が [id] の `owner.bin` も書く（claim が受け入れた ID・振った ID で、まだ書いていない。#585）。メインスレッドだけが呼ぶ。
     * 自動保存の書き込みの見積もり（2 回）に使う
     */
    public fun hasUnwrittenOwner(id: UUID): Boolean = id in unwrittenOwners

    /** [claim] を呼んだ回数（数え口。#585） */
    public var claimCount: Long = 0
        private set

    /** [claim] にかかった時間の合計（ナノ秒。`owner.bin` の読み（先読みがなかったとき）と、その UUID の仕事の待ちを含む。書きは含まない。数え口。#585） */
    public var claimNanos: Long = 0
        private set

    /** メインスレッドで `owner.bin` を読んだ回数（数え口。#585） */
    public var mainOwnerReads: Long = 0
        private set

    /** メインスレッドで `owner.bin` を読んだ時間の合計（ナノ秒。数え口。#585） */
    public var mainOwnerReadNanos: Long = 0
        private set

    /** メインスレッドで [id] の `owner.bin` を読む（同期の [claim]。回数と時間を数える） */
    private fun readOwner(id: UUID): OwnerLookup {
        val start = System.nanoTime()
        try {
            return readOwnerWith(OwnerRecord::read, id)
        } finally {
            mainOwnerReads++
            mainOwnerReadNanos += System.nanoTime() - start
        }
    }

    /**
     * claim の手順: 記録を見ずに決まる分（[SaveRules.precheckClaim]）→ 記録を集める（[lookupOwner]）→ 判定（[SaveRules.decideClaim]）→ 適用。
     * 記録の取り出しには副作用（先読みの値を使う・読む・待つ）があるので、重複などで決まる台では取り出さない（#1282）。
     * [defer] なら、読みが要るときにメインスレッドで読まず、読んだ結果がまだなければ何も変えずに `null` を返す（#869）。
     * [defer] が偽なら、呼んだスレッドで読み、`null` を返さない
     */
    private fun claimInner(rawId: String?, rawGeneration: Long, rawEpoch: Long, self: MachineOwner, defer: Boolean): Claim? {
        val id = CanonicalUuid.parse(rawId)
        val indexed = id?.let { index.ownerOf(it) }
        val early = SaveRules.precheckClaim(rawId, id, rawGeneration, rawEpoch, indexed, self)
        if (early != null) return fresh(self, early.result, early.reason)
        val lookup = lookupOwner(id!!, defer)
            ?: return if (defer) null else fresh(self, ClaimResult.NEW_ID_UNREADABLE, busy(id))
        return when (val decision = SaveRules.decideClaim(id, rawEpoch, lookup, self)) {
            is ClaimDecision.Reassign -> {
                decision.remember?.let { owners[id] = it }
                fresh(self, decision.result, decision.reason)
            }
            is ClaimDecision.Accept -> {
                acceptClaim(id, decision, self)
                // 印は、読み込んだ NBT（チャンクのファイルから来たもの）の世代から始める。前の印は空
                marks[id] = Marks(rawGeneration)
                Claim(MachineIdentity(id, rawGeneration, decision.record.epoch), decision.result)
            }
        }
    }

    /**
     * claim の判定に使う [id] の `owner.bin` の記録を集める。覚えている記録 → 消した ID → 根になかった ID → 先読みの値 →
     * 読んだ結果（[defer] なら [ownerReads]、そうでなければここで読む）の順。
     * 集められたら [id] を触った（[touch]）ことにする。集められなければ、何も変えずに `null` を返す: [defer] なら読みの結果を待つ、
     * そうでなければ、その ID の仕事が [claimWaitMillis] の間に終わらなかった
     */
    private fun lookupOwner(id: UUID, defer: Boolean): OwnerLookup? {
        val known = owners[id]
        val lookup = when {
            known != null -> OwnerLookup.Found(known)
            // このサーバーで消した: 削除の仕事の後に書くので「ない」（FIFO）
            id in deletedIds -> OwnerLookup.Missing
            // 開いたときに根になく、このサーバーも作っていない（動いている間に外から置かれたディレクトリは見ない。ADR 0084）
            scanComplete && id !in knownDirectories -> OwnerLookup.Missing
            else -> {
                val value = if (id in touched) null else prefetched.remove(id)
                when {
                    value != null -> value.also { if (it !is OwnerLookup.Unreadable) prefetchHits++ }
                    // 書き込みのスレッド・列の外の読み手が読んだ結果（その ID の前の仕事の後のディスク）。なければ待ち
                    defer -> ownerReads.remove(id) ?: return null
                    !awaitIdle(id) -> return null
                    else -> {
                        // 読む前に触ったことにする（先読みのスレッドに開かせない）
                        touch(id)
                        readOwner(id)
                    }
                }
            }
        }
        touch(id)
        return lookup
    }

    /** 受け入れた claim を、記録の表・登録・索引・書き込みの列に当てる */
    private fun acceptClaim(id: UUID, decision: ClaimDecision.Accept, self: MachineOwner) {
        val record = decision.record
        // 前の持ち主の仕事が残っているなら、その owner.bin の書き込みが失敗しても自分の状態を外さないよう、登録を新しくする。
        // enqueueOwnerWrite より前に見る（列に入れると、その仕事が「残っている」に数えられる）
        val renewed = renewRegistrationIfOwnerPending(id)
        // どの書き方でも覚える（ここに載らないと、次の submit が持ち主を確かめられず、新しい UUID に振り直す）
        owners[id] = record
        when (decision.write) {
            // owner.bin は最初の世代の前に書く（#585）
            OwnerWrite.BEFORE_NEXT_GENERATION -> {
                unwrittenOwners[id] = record
                knownDirectories += id
                deletedIds -= id
                cleanupDeletesPending -= id
            }
            OwnerWrite.IF_PENDING -> if (renewed && id !in unwrittenOwners) enqueueOwnerWrite(id, record, self)
            OwnerWrite.NOW -> {
                unwrittenOwners.remove(id)
                knownDirectories += id
                enqueueOwnerWrite(id, record, self)
            }
        }
        index.put(id, self)
        registrations.getOrPut(id) { Registration() }
    }

    /**
     * [id] の `owner.bin` を書く仕事が列に残っている（まだ書いていない）か、書けなかった失敗がまだ受け取られていない（「使えない」の印が
     * 付いている）なら、登録を新しくして `true`。その仕事の失敗を後から受け取っても、引き取り直した登録の状態を外さないように（#585）。
     * `owner.bin` を書かない世代の仕事だけが残っているときは新しくしない（その完了は、今の登録の最新の世代・基準に進める）。
     * 印は、後の `owner.bin` の書き込みの成功で外れる。書き込みのスレッドは、印を付けてから [ownerWriteJobs] を減らすので、
     * ここでは [ownerWriteJobs] → 印の順に見る
     */
    private fun renewRegistrationIfOwnerPending(id: UUID): Boolean {
        if (!ownerWriteJobs.containsKey(id) && id !in unusable) return false
        registrations[id] = Registration()
        return true
    }

    /**
     * [id] の `owner.bin` を [record] で書く仕事を列に入れる（引き取り。#585）。その UUID の前の仕事の後に走る（FIFO）。
     * 書けなければ、受け取ったときにその ID を外す（規則 7b）。復元の待ち（[awaitRestorable]）には数えない
     */
    private fun enqueueOwnerWrite(id: UUID, record: OwnerRecord, self: MachineOwner) {
        val registration = registrations.getOrPut(id) { Registration() }
        enqueue(id, 0, {
            prepareDirectory(id)
            awaitPrefetchRead(id)
            try {
                OwnerRecord.write(directoryOf(id).resolve(OwnerRecord.FILE_NAME), record, changeHook)
                // 書けたので、前の登録の失敗の印が残っていても外す（後に入れた世代は書ける）
                forgetUnusable(id)
                null
            } catch (e: IOException) {
                LOG.log(System.Logger.Level.WARNING, "Failed to write owner.bin of $id", e)
                unusable += id
                Done(null, registration, self, null, null, e, unusable = true, ownerOnly = id)
            }
        }, {
            LOG.log(System.Logger.Level.WARNING, "The save writer is closed; owner.bin of $id is not written")
            null
        }, blocksRestore = false, writesOwner = true)
    }

    private fun busy(id: UUID) = "writes of $id did not finish within $claimWaitMillis ms"

    /** claim でその UUID の仕事を待った時間の合計（ナノ秒。数え口。#84） */
    public var claimWaitNanos: Long = 0
        private set

    /** [id] の仕事が列に残っていれば、終わるまで待つ（上限 [claimWaitMillis]。`owner.bin` を読む前）。待ちきれなければ `false`（規則 7a） */
    private fun awaitIdle(id: UUID): Boolean {
        if (!outstanding.containsKey(id)) return true
        val start = System.nanoTime()
        return try {
            awaitWrites(id, claimWaitMillis)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } finally {
            claimWaitNanos += System.nanoTime() - start
        }
    }

    private fun fresh(self: MachineOwner, result: ClaimResult, reason: String): Claim {
        val identity = assignNewId(self)
        LOG.log(System.Logger.Level.WARNING, "Machine at $self gets a new id (${identity?.id ?: "none"}, $result): $reason")
        return Claim(identity, result)
    }

    /**
     * 新しい ID を振る（#81 の 7.。claim の振り直し）: 索引にもディレクトリにもない UUID を作り、索引に入れる。印なしから始める。
     * `owner.bin`（epoch 0、持ち主は [self]）はメインスレッドでは書かず、次の [submit] が最初の世代の前に書き込みのスレッドで書く（#585）。
     * 書けなければ、そのときに ID を外し、その次の [submit] が振り直す（規則 7b）。今は `null` を返さない
     */
    public fun assignNewId(self: MachineOwner): MachineIdentity? {
        val id = newUuid()
        val record = OwnerRecord(0, self)
        owners[id] = record
        unwrittenOwners[id] = record
        touch(id)
        register(id, self)
        return MachineIdentity(id, 0, 0)
    }

    /**
     * 索引・覚えている `owner.bin`・列・ディレクトリがあるかもしれない UUID（[knownDirectories]）のどれにもない UUID。
     * メモリだけで確かめ、ディスクは見ない（#579、ADR 0084 の規則 2）。返す ID は [knownDirectories] に足す
     */
    private fun newUuid(): UUID {
        var id: UUID
        do {
            id = uuidSource()
        } while (
            index.ownerOf(id) != null || owners.containsKey(id) || outstanding.containsKey(id) || id in knownDirectories ||
            deferredById.containsKey(id)
        )
        knownDirectories += id
        return id
    }

    /** 振った [id] を索引に入れ、新しい登録で始める */
    private fun register(id: UUID, self: MachineOwner) {
        index.put(id, self)
        registrations[id] = Registration()
        marks.remove(id)
        bases.remove(id)
        latest.remove(id)
        reserved.remove(id)
        inFlight.remove(id)
    }

    // ---- 書き込み ----

    /**
     * [current] の次の世代の書き込みを予約し、書き込みの列に入れる（メインスレッド。#84）。印は変えない。
     *
     * 予約の時点で、覚えている `owner.bin` の持ち主と epoch が [self]・[current] と合うかを確かめる。合わない（または覚えていない、
     * 次の世代が上限を超える）か、[current] が `null` なら、新しい UUID を振り（索引を付け替え、`owner.bin` は書き込みのスレッドで
     * 世代の前に書く）、そこに書く。合っていても、claim・[assignNewId] が `owner.bin` をまだ書いていなければ、同じく世代の前に書く（#585）。次の世代は「[current] の世代 + 1」と「予約した最大の世代 + 1」の大きい方。
     *
     * 差分の写し（[MachineSnapshotSource.deltaBase] が `null` でない。#83）は、[deltaBaseFor] と同じ確かめで得る基準と一致するときだけ入れる
     * （振り直しは起きない）。合わなければ何も入れずに [DeltaBaseUnavailableException]。
     *
     * 書けたかどうかは、後で [pollCompleted] が返す（予約1つにつき完了が必ず1つ）。[tag] はその完了の [SaveCompletion.pending] に入る
     *
     * @throws DeltaBaseUnavailableException 差分の写しの基準が今の基準と合わない
     */
    @Throws(DeltaBaseUnavailableException::class)
    public fun submit(current: MachineIdentity?, self: MachineOwner, snapshot: MachineSnapshotSource, tag: Any?): PendingSave {
        val wantedBase = snapshot.deltaBase
        if (wantedBase != null) {
            val candidate = current?.let { deltaBaseCandidate(it, self) }
            if (candidate != wantedBase) {
                throw DeltaBaseUnavailableException("the delta base $wantedBase of ${current?.id} is not the current base $candidate")
            }
        }
        val identity: MachineIdentity
        var ownerRecord: OwnerRecord? = null
        var reassigned = false
        if (current != null && matchesOwner(current, self)) {
            identity = current
            // claim・assignNewId で書かずにおいた owner.bin を、この世代の前に書く（#585）
            ownerRecord = unwrittenOwners.remove(current.id)
        } else {
            val id = newUuid()
            val record = OwnerRecord(0, self)
            if (current != null) {
                val old = owners[current.id]
                LOG.log(
                    System.Logger.Level.WARNING,
                    "Machine ${current.id} at $self does not match its owner.bin (${old?.owner}, epoch ${old?.epoch} vs ${current.epoch}) " +
                        "or ran out of generations; writing under a new id $id",
                )
                index.removeIfOwner(current.id, self)
                reassigned = true
            }
            owners[id] = record
            register(id, self)
            ownerRecord = record
            identity = MachineIdentity(id, 0, 0)
        }
        val id = identity.id
        val generation = nextGeneration(identity)
        reserved[id] = generation
        inFlight.getOrPut(id) { HashMap() }[generation] = wantedBase?.generation
        val estimated = snapshot.estimatedBytes.coerceAtLeast(0)
        val pending = PendingSave(
            identity.copy(generation = generation), reassigned, if (ownerRecord != null) 2 else 1, estimated, wantedBase, tag,
        )
        val registration = registrations.getOrPut(id) { Registration() }
        enqueue(
            id,
            estimated,
            { writeGeneration(pending, registration, self, snapshot, ownerRecord, if (reassigned) current?.id else null) },
            { Done(pending, registration, self, snapshot, null, IOException("the save writer is closed; generation $generation of $id is not written")) },
            writesOwner = ownerRecord != null,
            // writeGeneration は例外を失敗の完了にするが、その組み立て自体が投げても予約 1 つに完了 1 つを保つ（#852）。
            // 原因の文字列（toString）は作らない（それが投げることがあるため）。「使えない」の印は writeGeneration の失敗と同じく付ける
            // （付けないと、受け取る前に印が外れ、owner.bin のないディレクトリに後続の世代を書きうる。規則 7b・#566）
            crashed = { e ->
                val error = IOException("failed to write generation $generation of $id", e)
                Done(pending, registration, self, snapshot, null, error, unusable = id in unusable)
            },
        )
        return pending
    }

    /**
     * [deltaBaseFor] → [capturer] で取り出し → [submit] をまとめて行う（#83・#84）。[submit] が [DeltaBaseUnavailableException] を投げたら
     * （何も入れていない）、その場で全体を取り直して（`capturer.capture(null, retry = true)`）入れる。取り出せなければ `null`
     */
    public fun captureAndSubmit(current: MachineIdentity?, self: MachineOwner, capturer: SnapshotCapturer, tag: Any?): CaptureSubmitResult? =
        captureAndSubmitAttempt(current, self, capturer, tag).valueOrNull

    /**
     * [captureAndSubmit] と同じで、取り出せなかった理由を分けて返す（#1098）。取り直しが断ったときも、その理由を返す
     * （1回目の写しは差分の写しで入れていない。差分の写しは基準を進めないので、次に最初からやり直してよい）
     */
    public fun captureAndSubmitAttempt(
        current: MachineIdentity?,
        self: MachineOwner,
        capturer: SnapshotCapturer,
        tag: Any?,
    ): CaptureAttempt<CaptureSubmitResult> {
        val base = current?.let { deltaBaseFor(it, self) }
        var start = System.nanoTime()
        val first = capturer.capture(base, false)
        var captureNanos = System.nanoTime() - start
        val source = when (first) {
            is CaptureAttempt.Captured -> first.value
            CaptureAttempt.Transient -> return CaptureAttempt.Transient
            CaptureAttempt.Declined -> return CaptureAttempt.Declined
        }
        return try {
            CaptureAttempt.Captured(CaptureSubmitResult(submit(current, self, source, tag), captureNanos, false))
        } catch (e: DeltaBaseUnavailableException) {
            LOG.log(System.Logger.Level.WARNING, "Delta base of ${current?.id} is unavailable; capturing a full snapshot again: ${e.message}")
            start = System.nanoTime()
            val again = capturer.capture(null, true)
            captureNanos += System.nanoTime() - start
            val full = when (again) {
                is CaptureAttempt.Captured -> again.value
                CaptureAttempt.Transient -> return CaptureAttempt.Transient
                CaptureAttempt.Declined -> return CaptureAttempt.Declined
            }
            CaptureAttempt.Captured(CaptureSubmitResult(submit(current, self, full, tag), captureNanos, true))
        }
    }

    /**
     * 同期の書き込み（[submit] して、列を流しきるまで待ち、自分の完了だけを受け取って返す。ほかの完了は次の [pollCompleted] に残す）。
     * テストと、スレッドを使わない置き場用
     *
     * @throws IOException 書けなかった（振り直しの `owner.bin` が書けなかったときも）
     * @throws DeltaBaseUnavailableException 差分の写しの基準が今の基準と合わない
     */
    @Throws(IOException::class)
    public fun write(current: MachineIdentity, self: MachineOwner, snapshot: MachineSnapshotSource): WriteResult {
        val pending = submit(current, self, snapshot, null)
        val finished = try {
            executor.flush(WRITE_WAIT_MILLIS) && awaitWrites(pending.identity.id, WRITE_WAIT_MILLIS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("interrupted while writing generation ${pending.identity.generation} of ${pending.identity.id}", e)
        }
        if (!finished) throw IOException("generation ${pending.identity.generation} of ${pending.identity.id} was not written in time")
        drainCompleted()
        val mine = ready.firstOrNull { it.pending === pending } ?: throw IOException("the completion of ${pending.identity} was not returned")
        ready.remove(mine)
        return mine.result ?: throw mine.error!!
    }

    /** 書き込みのスレッドの仕事: 世代のファイル（新しく振った UUID なら先に `owner.bin`）を書く。例外は捕まえて失敗の完了にする */
    private fun writeGeneration(
        pending: PendingSave,
        registration: Registration,
        self: MachineOwner,
        snapshot: MachineSnapshotSource,
        ownerRecord: OwnerRecord?,
        forget: UUID?,
    ): Done {
        // 振り直した元の UUID の頭の写しは忘れる（ファイルは残るが、要れば読み直せる）
        if (forget != null) baseOf.remove(forget)
        val id = pending.identity.id
        val generation = pending.identity.generation
        fun failed(error: IOException) = Done(pending, registration, self, snapshot, null, error, unusable = id in unusable)
        try {
            // owner.bin を自分で書く仕事は、前の登録の失敗の印があっても書く（書けたら印を外す。#585）
            if (ownerRecord == null && id in unusable) {
                return failed(IOException("owner.bin of $id could not be written; generation $generation is not written"))
            }
            prepareDirectory(id)
            var fileWriteNanos = 0L
            if (ownerRecord != null) {
                val start = System.nanoTime()
                awaitPrefetchRead(id)
                try {
                    OwnerRecord.write(directoryOf(id).resolve(OwnerRecord.FILE_NAME), ownerRecord, changeHook)
                } catch (e: IOException) {
                    unusable += id
                    return failed(IOException("owner.bin of $id at $self cannot be written", e))
                }
                forgetUnusable(id)
                fileWriteNanos += System.nanoTime() - start
            }
            // 断るのは owner.bin の後（書く予定から外してあるので、ここで書かないと二度と書かれない）、符号化とモジュールの前（#1285）
            val group = snapshot.fairShareGroup
            adoptGenerations(id, group)
            val refusal = if (space.allowsGrowth(0)) overLimit(group) else SaveRefusal.LOW_DISK
            if (refusal != null) return failed(SaveRefusedException(refusal, "generation $generation of $id is refused ($refusal)"))
            val encodeStart = System.nanoTime()
            val built = snapshot.build(id, generation, modVersion)
            check(built.deltaBase == pending.deltaBase) { "写しの基準と保存データの基準が違う" }
            val bytes = ByteArrayOutputStream(256)
            DataOutputStream(bytes).use { out -> built.writeTo(out) }
            val data = bytes.toByteArray()
            val encodeNanos = System.nanoTime() - encodeStart
            val tmpfsBytes = built.sections.sumOf { if (it.kind == SnapshotSection.TMPFS) it.size else 0 }
            val writeStart = System.nanoTime()
            val file = generationFile(id, generation)
            val placed: Long
            try {
                // モジュール → 世代の順。逆だと、間で落ちたときに、モジュールのない世代が残る（X14）
                placed = ledger.place(snapshot.modules)
                StoreFiles.writeAtomically(file, data, changeHook)
            } catch (e: Throwable) {
                // 残すと、失敗を繰り返すたびに増える。世代が残っているかもしれなければ、消さない側に倒す
                if (Files.notExists(file)) ledger.discardUnused(snapshot.modules)
                throw e
            }
            ledger.add(id, group, generation, SaveLedger.Generation(data.size.toLong(), snapshot.modules.mapTo(HashSet()) { it.hex }))
            // 足した分を知らせる（多ければ測り直し、次の世代の判定に使う）
            space.allowsGrowth(placed + data.size)
            fileWriteNanos += System.nanoTime() - writeStart
            baseOf.getOrPut(id) { HashMap() }[generation] = built.deltaBase?.generation
            // 全体の世代（冷えた起動の写しでないもの）を、次の差分の基準にする（覚えるのは完了を受け取ったとき。規則 12）
            val newBase = if (built.deltaBase == null && !built.requiresColdBoot) {
                DeltaBase(id, generation, data.size.toLong(), crc32c(data))
            } else {
                null
            }
            val result = WriteResult(
                pending.identity, pending.reassigned, pending.writes, encodeNanos, fileWriteNanos, data.size, tmpfsBytes, built.deltaBase != null,
            )
            return Done(pending, registration, self, snapshot, result, null, newBase)
        } catch (e: IOException) {
            return failed(e)
        } catch (e: Throwable) {
            return failed(IOException("failed to write generation $generation of $id: $e", e))
        }
    }

    // ---- 総量と空きの上限（#1285） ----

    /**
     * 自動保存の取り出しの前に、[group] の台の世代を今は断るかを見る（メインスレッド。無駄な写しと符号化を省くため）。断らなければ `null`。
     * 最後の判定は書き込みのスレッドがする。離れるとき（アンロード・停止）は、保存する最後の機会なので、これを見ずに取り出して任せる。
     * 空きはここでは測らない。測る時機なら、書き込みの列に測る仕事を入れる（書く台がいなくなっても、空きが戻ったのに気付くように）
     */
    public fun refusalFor(group: FairShareGroup): SaveRefusal? {
        if (!space.isLow) return overLimit(group)
        if (space.claimMeasure()) runOnWriter { space.measure() }
        return SaveRefusal.LOW_DISK
    }

    /**
     * [group] の今の総量が上限を超えていれば [SaveRefusal.OWNER_LIMIT]。これから書く世代の大きさは見ない（符号化の前に決めるため。
     * はみ出すのは 1 世代の分まで）。ログには、断り始めたときと、戻ったときだけ出す
     */
    private fun overLimit(group: FairShareGroup): SaveRefusal? {
        val limit = maxSavedBytesPerOwner
        val used = ledger.bytesOf(group)
        if (limit > 0 && used > limit) {
            if (overLimitLogged.add(group)) {
                LOG.log(System.Logger.Level.WARNING, "Saves of $group use $used bytes (limit $limit); refusing new saves of its computers")
            }
            return SaveRefusal.OWNER_LIMIT
        }
        if (overLimitLogged.remove(group)) {
            LOG.log(System.Logger.Level.INFO, "Saves of $group are within the limit again ($used of $limit bytes)")
        }
        return null
    }

    /** [group] の台の保存データの合計（バイト。このサーバーで書いた台の分。どのスレッドから読んでもよい。数え口） */
    public fun savedBytesOf(group: FairShareGroup): Long = ledger.bytesOf(group)

    /**
     * 書き込みのスレッドで、このサーバーで初めて書く台の、前のサーバーが残した世代を台帳に載せる（#1285。起動のときに全部の台は読まない）。
     * 指すモジュールが読めない世代は、大きさだけを数える（前のサーバーのモジュールは、台帳でなく掃除が消すので、数え漏らしても消えない）
     */
    private fun adoptGenerations(id: UUID, group: FairShareGroup) {
        if (ledger.knows(id)) return
        val found = HashMap<Long, SaveLedger.Generation>()
        for (generation in generationsOnDisk(id)) {
            val file = generationFile(id, generation)
            try {
                val hashes = HashSet<String>()
                try {
                    readReferences(file, hashes)
                } catch (e: IOException) {
                    LOG.log(System.Logger.Level.DEBUG, "Cannot read the module references of $file; counting only its size", e)
                }
                found[generation] = SaveLedger.Generation(Files.size(file), hashes)
            } catch (e: IOException) {
                LOG.log(System.Logger.Level.WARNING, "Cannot read the size of $file; not counting it", e)
            }
        }
        ledger.adopt(id, group, found)
    }

    /** 書き込みのスレッドで、[id] の世代 [generation] のファイルを消し、消えたら台帳から引く（指す世代がなくなったモジュールも消える） */
    @Throws(IOException::class)
    private fun deleteGeneration(id: UUID, generation: Long) {
        StoreFiles.deleteIfExists(generationFile(id, generation), changeHook)
        ledger.remove(id, generation)
    }

    /** 書き込みのスレッドで、このサーバーで初めて書くディレクトリの残った `*.tmp` を片付ける（規則 8） */
    private fun prepareDirectory(id: UUID) {
        if (!initialized.add(id)) return
        try {
            StoreFiles.deleteStaleTemps(directoryOf(id), changeHook)
        } catch (e: IOException) {
            LOG.log(System.Logger.Level.WARNING, "Failed to delete leftover temporary files of $id", e)
        }
    }

    /**
     * [task] を列に入れる。閉じていれば [rejected] の完了で返す。終わったら（どちらでも）見積もりと数を戻し、待ち手を起こす。
     * [task] が投げたら、[crashed] があればその完了を積み（予約 1 つに完了 1 つを保つ。#852）、例外は投げ直す（書き込みのスレッドが warn する）
     */
    private fun enqueue(
        id: UUID,
        bytes: Long,
        task: () -> Done?,
        rejected: () -> Done?,
        blocksRestore: Boolean = true,
        writesOwner: Boolean = false,
        crashed: ((Throwable) -> Done?)? = null,
    ) {
        if (writesOwner) ownerWriteJobs.merge(id, 1, Int::plus)
        if (blocksRestore) restoreBlocking.merge(id, 1, Int::plus)
        outstanding.merge(id, 1, Int::plus)
        pendingTasks.incrementAndGet()
        pendingBytesCounter.addAndGet(bytes)
        // 終わりの処理は 1 回だけ。[SaveExecutor.DIRECT] は仕事をその場で走らせるので、仕事が投げた例外が下の catch まで届き、
        // 「断られた」として 2 回目の完了を積んでしまう（予約 1 つに完了 1 つを保つ。#852）
        val settled = AtomicBoolean(false)
        val accepted = try {
            executor.execute(id) {
                var done: Done? = null
                try {
                    done = task()
                } catch (e: Throwable) {
                    if (crashed != null) {
                        done = try {
                            crashed(e)
                        } catch (_: Throwable) {
                            null
                        }
                    }
                    throw e
                } finally {
                    if (settled.compareAndSet(false, true)) finishTask(id, bytes, done, blocksRestore, writesOwner)
                }
            }
        } catch (e: RuntimeException) {
            if (settled.get()) {
                LOG.log(System.Logger.Level.WARNING, "A save task of $id failed", e)
                return
            }
            LOG.log(System.Logger.Level.WARNING, "Failed to queue a save task of $id", e)
            false
        }
        if (!accepted && settled.compareAndSet(false, true)) finishTask(id, bytes, rejected(), blocksRestore, writesOwner)
    }

    private fun finishTask(id: UUID, bytes: Long, done: Done?, blocksRestore: Boolean, writesOwner: Boolean) {
        // 印を付けた後（仕事の中）に減らす。[renewRegistrationIfOwnerPending] が、仕事の数 → 印の順に見るため
        if (writesOwner) ownerWriteJobs.compute(id) { _, n -> if (n == null || n <= 1) null else n - 1 }
        // 「使えない」の失敗は、積む前に数える（受け取る側が減らす。#566）
        if (done?.unusable == true) unreceivedUnusable.merge(id, 1, Int::plus)
        // 完了を先に積む（その UUID を待っていた呼び出しが、起きたときに完了を受け取れるように）
        if (done != null) completed.add(done)
        if (blocksRestore) restoreBlocking.compute(id) { _, n -> if (n == null || n <= 1) null else n - 1 }
        pendingBytesCounter.addAndGet(-bytes)
        pendingTasks.decrementAndGet()
        finishedTasks.incrementAndGet()
        val left = outstanding.compute(id) { _, n -> if (n == null || n <= 1) null else n - 1 }
        if (left == null && id in unusable && !unreceivedUnusable.containsKey(id)) forgetUnusable(id)
        waitLock.withLock { progress.signalAll() }
    }

    /** [id] の「使えない」の印を外す（#566。受け取っていない失敗の数は、受け取る側が減らすので触らない） */
    private fun forgetUnusable(id: UUID) {
        unusable.remove(id)
    }

    /** UUID → 列に入れて終わっていない、`owner.bin` を書く仕事（世代の仕事に付くものも含む）の数（#585） */
    private val ownerWriteJobs = ConcurrentHashMap<UUID, Int>()

    /** 列で `owner.bin` だけを書く仕事を除いた、[id] の仕事の数（[awaitRestorable]。#585） */
    private val restoreBlocking = ConcurrentHashMap<UUID, Int>()

    /** [id] が「使えない」の印を持つか（テスト用） */
    internal fun isUnusable(id: UUID): Boolean = id in unusable

    private fun nextGeneration(identity: MachineIdentity): Long =
        maxOf(identity.generation, reserved[identity.id] ?: -1L, latest[identity.id] ?: -1L) + 1

    /** 覚えている `owner.bin` の持ち主・epoch が合い、次の世代が上限以下（[submit] が振り直さずに書ける） */
    private fun matchesOwner(current: MachineIdentity, self: MachineOwner): Boolean {
        val record = owners[current.id]
        return record != null && record.owner == self && record.epoch == current.epoch &&
            nextGeneration(current) <= MachineIdentityLimits.MAX_COUNTER
    }

    /** [submit] が差分の世代を書ける基準（#83）。振り直さずに書けて、今の基準を覚えているときだけ */
    private fun deltaBaseCandidate(current: MachineIdentity, self: MachineOwner): DeltaBase? {
        if (!matchesOwner(current, self)) return null
        return bases[current.id]
    }

    /**
     * 次の差分の世代が指せる基準（#83）。`null` なら全体を書く（置き場が基準を知らない（初めての保存・再起動の後・振り直しの後・
     * 全体の世代の書き込みの完了をまだ受け取っていない）、持ち主・epoch が合わない、世代の上限）。同じ呼び出しの中で、置き場を変えずに
     * [submit] まで進めれば、[submit] の確かめと一致する
     */
    public fun deltaBaseFor(current: MachineIdentity, self: MachineOwner): DeltaBase? = deltaBaseCandidate(current, self)

    // ---- 完了の受け取り ----

    /**
     * 終わった書き込みを受け取る（メインスレッドで、毎 tick。#84）。失敗したもの・走らせなかったものも入る。
     * その予約を作った登録が今も同じときだけ、書けた最新の世代・今の基準を進め、[MachineSnapshotSource.committed] を呼ぶ。
     * 新しく振った `owner.bin` が書けなかった UUID は、覚えていること・索引から外す（規則 7b）。
     * [deleteUnreferenced] の削除の仕事の結果もここで受け取り、消さなかった ID を「このサーバーで消した」から外す（#900。返す一覧には入れない）
     */
    public fun pollCompleted(): List<SaveCompletion> {
        drainCompleted()
        if (ready.isEmpty()) return emptyList()
        val out = ArrayList(ready)
        ready.clear()
        return out
    }

    private fun drainCompleted() {
        while (true) {
            val result = cleanupDeleteResults.poll() ?: break
            cleanupDeleteFinished(result.id, result.bytes)
        }
        while (true) {
            val done = completed.poll() ?: return
            accept(done)?.let { ready += it }
        }
    }

    private fun accept(done: Done): SaveCompletion? {
        val pending = done.pending
        val id = pending?.identity?.id ?: done.ownerOnly ?: return null
        val generation = pending?.identity?.generation ?: -1L
        if (pending != null) {
            inFlight[id]?.let {
                it.remove(generation)
                if (it.isEmpty()) inFlight.remove(id)
            }
        }
        if (done.unusable) {
            // 印を外すのは、その UUID の「使えない」の失敗を全部受け取り、かつ仕事が残っていないときだけ
            // （受け取る前に入れた後続も書かずに失敗で返す。受け入れ直しで失敗が 2 回続いても、最後の失敗を受け取るまで外さない。#566・#585）
            val left = unreceivedUnusable.compute(id) { _, n -> if (n == null || n <= 1) null else n - 1 }
            if (left == null && !outstanding.containsKey(id)) forgetUnusable(id)
        }
        if (done.registration != null && registrations[id] === done.registration) {
            val result = done.result
            if (done.unusable) {
                LOG.log(System.Logger.Level.WARNING, "Dropping the id $id because its owner.bin could not be written")
                owners.remove(id)
                unwrittenOwners.remove(id)
                index.removeIfOwner(id, done.self)
                registrations.remove(id)
                reserved.remove(id)
                inFlight.remove(id)
                marks.remove(id)
                latest.remove(id)
                bases.remove(id)
            } else if (result != null && pending != null) {
                latest[id] = maxOf(latest[id] ?: -1L, generation)
                done.newBase?.let { bases[id] = it }
                try {
                    done.snapshot?.committed(id, generation)
                } catch (e: RuntimeException) {
                    LOG.log(System.Logger.Level.WARNING, "Failed to commit generation $generation of $id", e)
                }
            }
        }
        if (pending == null) return null
        return SaveCompletion(pending, done.result, done.error)
    }

    // ---- 走りの区切り（#1284） ----

    /**
     * 新しい走りを始める（電源ボタン・ゲストの再起動・前の世代を全部捨てると決めた冷えた起動。`docs/design/persistence.md` の
     * X01・X02・X10・V10）: [current] の ID の世代を全部消す仕事を書き込みの列に入れ、登録を新しくする。待たない（メインスレッド）。
     * `owner.bin` とディレクトリ、予約した最大の世代（番号を使い回さないため）は残す。
     *
     * 前の走りの書き込みは、列の前にあるので消す仕事より先に終わり、その完了は、登録が替わっているので最新の世代・基準を進めない。
     * [submit] と同じく、覚えている持ち主・epoch が [self]・[current] と合わなければ、何もせずに `false`。
     *
     * 消せなかった（IO の失敗・列が閉じている）ときは、WARNING を出すだけで新しい走りは止めない。残った前の走りの世代へは戻りうる
     * （`persistence.md` の「全部消す仕事が失敗したとき」。やり直すのは #1312）
     */
    public fun beginNewRun(current: MachineIdentity, self: MachineOwner): Boolean {
        drainCompleted()
        val id = current.id
        val record = owners[id]
        if (record == null || record.owner != self || record.epoch != current.epoch) return false
        // 前の登録で owner.bin を書く仕事か失敗が残っていれば、新しい登録で書き直す（消す仕事より前に入れる）。書き直さないと、その失敗を
        // 受け取っても ID が外れず、owner.bin のないディレクトリに世代を書く（受け入れた claim と同じ。#585）
        if (!renewRegistrationIfOwnerPending(id)) {
            registrations[id] = Registration()
        } else if (id !in unwrittenOwners) {
            enqueueOwnerWrite(id, record, self)
        }
        latest.remove(id)
        bases.remove(id)
        enqueue(id, 0, {
            try {
                deleteGenerations(id) { true }
            } catch (e: IOException) {
                LOG.log(System.Logger.Level.WARNING, "Failed to delete the generations of the previous run of $id", e)
            }
            null
        }, {
            LOG.log(System.Logger.Level.WARNING, "The save writer is closed; the generations of the previous run of $id are not deleted")
            null
        })
        return true
    }

    /**
     * [id] を世代から戻す直前に呼ぶ（メインスレッド。[awaitRestorable] が真になった後）: 今の基準を忘れる。復元が消す世代や、壊れていて選ばない
     * 世代かもしれないため。戻した台はどのみち基準を持たないので、最初の保存は全体の写しになる
     */
    public fun prepareRestore(id: UUID) {
        // 走り終えた書き込みの完了を先に受け取る（後で受け取ると、忘れた基準がまた入る）
        drainCompleted()
        bases.remove(id)
    }

    /**
     * [id] の、[generation] より大きい世代（捨てた時間線）を消す仕事を書き込みの列に入れる（復元の前段から。どのスレッドから呼んでもよい）。
     * 消し終えたら返した future が終わり、列挙か削除に失敗した・列が閉じているなら例外で終わる。
     *
     * 仕事が走り始めるときに [cancelled] を見て、復元が取り消されていれば何も消さない: 消すと、その後に始まった新しい走りが
     * 書いた世代まで消しうる（見た後に始まった走りの書き込みは、列の後ろに並ぶ）。
     * ID が「使えない」（規則 7b）ときも何も消さない（その ID は後で外れ、次の保存が新しい ID を振る）
     */
    internal fun discardNewer(id: UUID, generation: Long, cancelled: () -> Boolean): CompletableFuture<Unit> {
        val done = CompletableFuture<Unit>()
        enqueue(id, 0, {
            try {
                if (!cancelled()) deleteGenerations(id) { it > generation }
                done.complete(Unit)
            } catch (e: IOException) {
                done.completeExceptionally(e)
            }
            null
        }, {
            done.completeExceptionally(IOException("the save writer is closed; generations of $id newer than $generation are not deleted"))
            null
        }, crashed = { e ->
            done.completeExceptionally(e)
            null
        })
        return done
    }

    /**
     * 書き込みのスレッドで、[id] の [which] に当たる世代を小さい順に消す。1 つでも失敗したら、そこで止めて投げる。
     *
     * 小さい順なのは、途中で落ちても、残るのが「いちばん新しい世代」か「基準のない差分」になるように: 大きい順だと、もっと古い、
     * とうに捨てた世代へ戻る。ID が「使えない」（規則 7b）なら何も消さない
     */
    @Throws(IOException::class)
    private fun deleteGenerations(id: UUID, which: (Long) -> Boolean) {
        if (id in unusable) return
        val gone = listGenerations(id).filter(which)
        val known = baseOf[id]
        for (generation in gone) {
            deleteGeneration(id, generation)
            known?.remove(generation)
        }
        if (gone.isNotEmpty()) LOG.log(System.Logger.Level.DEBUG, "Deleted discarded generations $gone of $id")
    }

    /** 書き込みに回してよいか（書き込み待ちの見積もりの合計が上限未満。列が空なら必ず真。#84） */
    public val hasCapacity: Boolean get() = pendingBytesCounter.get() < maxPendingBytes

    /** 書き込み待ちの写しの見積もりの合計（バイト。書き込みのスレッドで、仕事が終わった時点で減る。数え口） */
    public val pendingBytes: Long get() = pendingBytesCounter.get()

    /** 列に入れて終わっていない仕事の数（数え口） */
    public val pendingCount: Int get() = pendingTasks.get()

    /**
     * 列から抜けた仕事（世代の書き込みのほか、掃除・`owner.bin`・削除・読みも。断られたものも含む）の累計（数え口。どのスレッドから読んでもよい）。
     * 負荷試験が、書き込みのスレッドが進んでいるかを見る（#852。段階の保存の前に別の仕事が並んでいても、進んでいれば止まったと見ない）
     */
    public val finishedCount: Long get() = finishedTasks.get()

    /** [hasCapacity] が真になるまで、最大 [timeoutMillis] ミリ秒待つ（アンロード・停止の取り出しの前。#84）。待ちきれなければ `false` */
    @Throws(InterruptedException::class)
    public fun awaitCapacity(timeoutMillis: Long): Boolean = awaitUntil(timeoutMillis) { hasCapacity }

    /** [id] の仕事がすべて終わるまで、最大 [timeoutMillis] ミリ秒待つ（claim が `owner.bin` を読む前など）。終われば `true` */
    @Throws(InterruptedException::class)
    public fun awaitWrites(id: UUID, timeoutMillis: Long): Boolean = awaitUntil(timeoutMillis) { !outstanding.containsKey(id) }

    /**
     * [id] の、`owner.bin` だけを書く仕事（claim の引き取り）を除いた仕事がすべて終わるまで、最大 [timeoutMillis] ミリ秒待つ
     * （#85 が世代のファイルを読む前。#585）。復元は世代のファイルだけを読むので、`owner.bin` の書き込みは待たない。終われば `true`
     */
    @Throws(InterruptedException::class)
    public fun awaitRestorable(id: UUID, timeoutMillis: Long): Boolean = awaitUntil(timeoutMillis) { !restoreBlocking.containsKey(id) }

    private inline fun awaitUntil(timeoutMillis: Long, condition: () -> Boolean): Boolean {
        if (condition()) return true
        var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtLeast(0))
        waitLock.withLock {
            while (!condition()) {
                if (remaining <= 0) return false
                remaining = progress.awaitNanos(remaining)
            }
        }
        return true
    }

    /** 入れた仕事がすべて終わるまで待つ（停止の手順）。終われば `true`。完了は [pollCompleted] で受け取る */
    @Throws(InterruptedException::class)
    public fun flush(timeoutMillis: Long): Boolean = executor.flush(timeoutMillis)

    /**
     * 書き込みの口を閉じる（入っている仕事は終える）。列の外の `owner.bin` の読み手（#877）も止めて join する（閉じた後の置き場の読み手が、
     * 同じ根で開き直した置き場の書き込みのスレッドの置き換えと重ならないように。錠は置き場ごと）。止まれば `true`。
     * 後から入れた予約は失敗の完了で返る
     */
    public fun close(timeoutMillis: Long): Boolean {
        val start = System.nanoTime()
        val reader = stopSideReader(timeoutMillis)
        if (!reader) LOG.log(System.Logger.Level.WARNING, "The owner reader of $root did not stop within $timeoutMillis ms")
        val left = timeoutMillis - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        return executor.close(left.coerceAtLeast(0)) && reader
    }

    /** 予約した最大の世代（なければ空。#84） */
    public fun reservedGeneration(id: UUID): OptionalLong = reserved[id].toOptional()

    /**
     * [id] の世代 [generation] のファイルを読む（#83。差分の世代を戻すときは、これで基準を読んで確かめる）。
     * ファイルの長さと CRC32C も返す
     *
     * @throws IOException 読めない・壊れている
     */
    @Throws(IOException::class)
    public fun readGeneration(id: UUID, generation: Long): StoredSnapshot {
        val data = Files.readAllBytes(generationFile(id, generation))
        val snapshot = DataInputStream(data.inputStream()).use { MachineSnapshot.readFrom(it) }
        if (snapshot.machineId != id || snapshot.generation != generation) {
            throw SnapshotFormatException("世代のファイル $id/$generation の外枠が ${snapshot.machineId}/${snapshot.generation}")
        }
        return StoredSnapshot(snapshot, data.size.toLong(), crc32c(data))
    }

    /**
     * [id] の世代 [generation] のファイルの外枠から、書いた MOD のバージョンだけを読む（#88）。
     * ファイル全体の読み込み・CRC・節の解釈をせずに、戻す前に MOD のバージョンを比べるための口
     *
     * @throws IOException 読めない・外枠が壊れている・形式の版が違う
     */
    @Throws(IOException::class)
    public fun readGenerationModVersion(id: UUID, generation: Long): String =
        DataInputStream(BufferedInputStream(Files.newInputStream(generationFile(id, generation)), 256)).use { MachineSnapshot.readModVersion(it) }

    /**
     * [id] のディレクトリを消し、覚えていることも忘れる（プレイヤーの破壊・爆発のときだけ呼ぶ）。消すのは書き込みの列の仕事で、
     * それより前に入れた書き込みの後に走る（#84 の規則 7）。消せなければ warn
     */
    public fun delete(id: UUID) {
        owners.remove(id)
        unwrittenOwners.remove(id)
        deletedIds += id
        cleanupDeletesPending.remove(id)
        touch(id)
        marks.remove(id)
        latest.remove(id)
        reserved.remove(id)
        inFlight.remove(id)
        bases.remove(id)
        registrations.remove(id)
        enqueue(id, 0, {
            deleteDirectory(id)
            null
        }, {
            LOG.log(System.Logger.Level.WARNING, "The save writer is closed; the directory of $id is not deleted")
            null
        })
    }

    private fun deleteDirectory(id: UUID) {
        baseOf.remove(id)
        initialized.remove(id)
        awaitPrefetchRead(id)
        val dir = directoryOf(id)
        try {
            if (!Files.exists(dir)) return
            // owner.bin は最後（ディレクトリの前）に消す。途中で落ちた・1つが消せなかったときに「owner.bin なし・世代あり」の残骸
            // （掃除が外からの書き換えとして残す形）を作らず、次の掃除が owner.bin から回収できる
            val ownerFile = dir.resolve(OwnerRecord.FILE_NAME)
            // 世代は大きい順に消す（名前の順だと 9 が 10 より先に消え、途中で落ちると、基準のない差分が残る。#1284）
            val order = compareByDescending<Path> { parseGeneration(it.fileName.toString()) ?: -1L }.then(Comparator.reverseOrder())
            val paths = Files.walk(dir).use { walk -> walk.sorted(order).toList() }
            for (path in paths) {
                if (path == dir || path == ownerFile) continue
                val generation = if (path.parent == dir) parseGeneration(path.fileName.toString()) else null
                if (generation != null) deleteGeneration(id, generation) else StoreFiles.deleteIfExists(path, changeHook)
            }
            StoreFiles.deleteIfExists(ownerFile, changeHook)
            StoreFiles.deleteIfExists(dir, changeHook)
            ledger.forget(id)
        } catch (e: Exception) {
            LOG.log(System.Logger.Level.WARNING, "Failed to delete the directory of $id", e)
        }
    }

    // ---- 残ったディレクトリとモジュールの置き場の掃除（#564、ADR 0564） ----

    /**
     * 掃除の候補: 開いたときに [root] にあった名前のうち、正規の小文字の UUID のもの（[CanonicalUuid]）。大文字の名前は候補にしない
     * （NTFS では、大文字の名前で消すと小文字の本物を消しうる）。メインスレッドだけが呼ぶ
     */
    public fun cleanupCandidates(): List<UUID> = scannedNames.mapNotNull { CanonicalUuid.parse(it) }.distinct()

    /**
     * [id] をこのサーバーで見たか（claim・振った・`delete`・掃除で消した・予約した・書けた・印を付けた・索引にある・claim が待っている）。
     * 見た ID のディレクトリは掃除しない（アンロードで索引から外れても、登録・印は残るので見たまま）。メインスレッドだけが呼ぶ。
     *
     * 待っている claim（[claimOrDefer]）は、確定するまで索引・登録・触った ID のどれにも入らないので、[deferredById] で見る。
     * 見ないと、`owner.bin` の位置と違う場所の claim（運んだ先の引き取り）が読みを待つ間に、元の位置が「ない」と判定されて消え、
     * 待っていた claim が `TAKEN_OVER` でなく `owner.bin` なしの `KEPT`（冷えた起動）に確定する
     */
    public fun seenThisSession(id: UUID): Boolean =
        id in touched || owners.containsKey(id) || registrations.containsKey(id) || marks.containsKey(id) ||
            reserved.containsKey(id) || inFlight.containsKey(id) || latest.containsKey(id) || index.ownerOf(id) != null ||
            deferredById.containsKey(id)

    /**
     * [id] のディレクトリを調べる仕事を書き込みの列に入れる（`owner.bin`・最新の更新時刻・世代のファイルの数・大きさ）。
     * 結果は書き込みのスレッドで [sink] に1回渡す（列が閉じていれば、呼んだスレッドで [CleanupInspection.skipped] を渡す）。
     * [cancelled] が真なら調べずに [CleanupInspection.skipped] を渡す。メインスレッドの表は触らない。復元の待ちには数えない
     */
    public fun inspectForCleanup(id: UUID, cancelled: () -> Boolean, sink: (CleanupInspection) -> Unit) {
        enqueue(id, 0, {
            sink(
                when {
                    cancelled() -> CleanupInspection.skipped(id)
                    else -> try {
                        inspectDirectory(id)
                    } catch (e: RuntimeException) {
                        // 結果が返らないと掃除が終わらない（SaveCleanup.inFlight が戻らない）ので、調べられなかったことにする
                        CleanupInspection(id, exists = true, error = "$e")
                    }
                },
            )
            null
        }, {
            sink(CleanupInspection.skipped(id))
            null
        }, blocksRestore = false)
    }

    /**
     * どの NBT からも指されていないと判定した [id] のディレクトリを消す仕事を、書き込みの列に入れる（#564）。このサーバーで見た ID
     * （[seenThisSession]）なら何もせずに `false`。入れたら、その ID は「このサーバーで消した」として扱い（claim はディスクを読まずに
     * `owner.bin` がないとする。[delete] と同じ）、見た ID になる。
     *
     * 仕事の中で調べ直し、判定に使った最新の更新時刻 [judgedNewestMillis] より新しいものがある・調べられないときは消さない。
     * [sink] には消したバイト数（もうなかったら 0、消さなかったら -1）を書き込みのスレッドで1回渡す（列が閉じていれば、呼んだスレッドで）。
     * [sink] は数えるためのもので、「消した」の取り消しには使わない。結果は置き場自身も受け取り、消さなかったときは、次の [pollCompleted]
     * （メインスレッドで毎 tick）で「このサーバーで消した」から外す（claim がディスクの `owner.bin` を読むように。#900）。
     * 結果を受け取る前にその ID を claim・[delete] したときは外さない
     */
    public fun deleteUnreferenced(id: UUID, judgedNewestMillis: Long, sink: (Long) -> Unit): Boolean {
        if (seenThisSession(id)) return false
        deletedIds += id
        cleanupDeletesPending += id
        touch(id)
        enqueue(id, 0, {
            val bytes = try {
                deleteIfUnchanged(id, judgedNewestMillis)
            } catch (e: RuntimeException) {
                LOG.log(System.Logger.Level.WARNING, "Failed to delete the unreferenced directory of $id", e)
                -1L
            }
            // 置き場の列に積んでから渡す（掃除が数えた時点で、置き場はもう受け取れる）
            cleanupDeleteResults.add(CleanupDeleteResult(id, bytes))
            sink(bytes)
            null
        }, {
            cleanupDeleteResults.add(CleanupDeleteResult(id, -1))
            sink(-1)
            null
        }, crashed = {
            // 仕事が RuntimeException の外で落ちた（sink は呼ばれない）。「消した」のままにしない
            cleanupDeleteResults.add(CleanupDeleteResult(id, -1))
            null
        })
        return true
    }

    /** 書き込みのスレッドで、判定の後に変わっていなければ [id] のディレクトリを消す。消したバイト数（もうなかったら 0、消さなかったら -1） */
    private fun deleteIfUnchanged(id: UUID, judgedNewestMillis: Long): Long {
        val now = inspectDirectory(id)
        return when {
            !now.exists -> 0
            now.error != null || now.newestMillis > judgedNewestMillis -> {
                LOG.log(System.Logger.Level.INFO, "Keeping the directory of $id: it changed after the cleanup judged it (${now.error ?: "newer files"})")
                -1
            }
            else -> {
                deleteDirectory(id)
                if (Files.exists(directoryOf(id))) -1 else now.bytes
            }
        }
    }

    /**
     * [deleteUnreferenced] の仕事の結果を受け取る（メインスレッド。#900）。消さなかった（[bytes] が負）なら、[id] を「このサーバーで消した」
     * から外す（claim がディスクの `owner.bin` を読むように）。結果の前にその ID を claim・[delete] していれば、何もしない
     */
    private fun cleanupDeleteFinished(id: UUID, bytes: Long) {
        if (!cleanupDeletesPending.remove(id)) return
        if (bytes < 0) deletedIds -= id
    }

    /**
     * モジュールの参照を読むディレクトリの名前: 開いたときに [root] にあった名前（大文字も、そのままの綴り）と、このストアがディレクトリを
     * 作りうる ID（[knownDirectories]）。メインスレッドだけが呼ぶ
     */
    public fun referenceDirectories(): List<String> {
        val names = LinkedHashSet<String>(scannedNames)
        for (id in knownDirectories) names += id.toString()
        return names.toList()
    }

    /**
     * ディレクトリ [name]（[referenceDirectories] の1つ）の世代のファイルが参照するモジュールを読む仕事を、書き込みの列に入れる（#564）。
     * その ID の書き込み・掃除と同じ列で順に走る。[sink] には書き込みのスレッドで1回、16進のハッシュの集合（読めなければ `null`）を渡す。
     * 読んでいる間に消えたファイル（[NoSuchFileException]）は「ない」として飛ばす。[cancelled] が真なら読まずに `null`
     */
    public fun readModuleReferences(name: String, cancelled: () -> Boolean, sink: (Set<String>?) -> Unit) {
        val id = try {
            UUID.fromString(name)
        } catch (_: IllegalArgumentException) {
            sink(null)
            return
        }
        enqueue(id, 0, {
            val hashes = try {
                if (cancelled()) null else moduleReferenceReader(root.resolve(name))
            } catch (e: RuntimeException) {
                LOG.log(System.Logger.Level.WARNING, "Cannot read the module references in $name; keeping all modules this time: $e")
                null
            }
            sink(hashes)
            null
        }, {
            sink(null)
            null
        }, blocksRestore = false)
    }

    /**
     * [task] を書き込みの列の最後に入れる（#564。モジュールの置き場の掃除の仕事。マシンの ID を持たない仕事なので、使われない ID
     * [CLEANUP_ID] で並べる）。閉じていれば走らせずに `false`
     */
    public fun runOnWriter(task: Runnable): Boolean {
        var ran = true
        enqueue(CLEANUP_ID, 0, {
            task.run()
            null
        }, {
            ran = false
            null
        }, blocksRestore = false)
        return ran
    }

    /** 書き込みのスレッドで、[id] のディレクトリを調べる（[inspectForCleanup]・[deleteUnreferenced]） */
    private fun inspectDirectory(id: UUID): CleanupInspection {
        val dir = directoryOf(id)
        // 「確かにない」ときだけ ない。ディレクトリでない・判定できない（権限・I/O エラー）ときは、調べられなかったことにする（残す）
        if (Files.notExists(dir)) return CleanupInspection(id, exists = false)
        if (!Files.isDirectory(dir)) return CleanupInspection(id, exists = true, error = "not a readable directory: $dir")
        var newest: Long
        var bytes = 0L
        var generations = 0
        try {
            newest = Files.getLastModifiedTime(dir).toMillis()
            Files.newDirectoryStream(dir).use { entries ->
                for (entry in entries) {
                    val attrs = Files.readAttributes(entry, BasicFileAttributes::class.java)
                    newest = maxOf(newest, attrs.lastModifiedTime().toMillis())
                    bytes += attrs.size()
                    if (attrs.isRegularFile && parseGeneration(entry.fileName.toString()) != null) generations++
                }
            }
        } catch (e: IOException) {
            return CleanupInspection(id, exists = true, error = "$e")
        } catch (e: RuntimeException) {
            return CleanupInspection(id, exists = true, error = "$e")
        }
        var owner: OwnerRecord? = null
        var ownerError: String? = null
        try {
            owner = OwnerRecord.read(dir.resolve(OwnerRecord.FILE_NAME))
        } catch (e: IOException) {
            ownerError = "${e.message}"
        } catch (e: RuntimeException) {
            ownerError = "$e"
        }
        return CleanupInspection(id, true, owner, ownerError, newest, bytes, generations)
    }

    /** 書き込みのスレッドで、ディレクトリ [dir] の世代のファイルが参照するモジュールを読む。読めなければ `null`（warn） */
    private fun readReferencesIn(dir: Path): Set<String>? {
        val result = HashSet<String>()
        val files = ArrayList<Path>()
        try {
            // 「確かにない」ときだけ参照なし。ディレクトリでない・判定できない（権限・I/O エラー）ときは、読めなかったことにする
            if (Files.notExists(dir)) return result
            if (!Files.isDirectory(dir)) {
                LOG.log(System.Logger.Level.WARNING, "Cannot list the generations in $dir for the module cleanup: it is not a readable directory")
                return null
            }
            Files.newDirectoryStream(dir).use { entries ->
                for (entry in entries) if (parseGeneration(entry.fileName.toString()) != null) files.add(entry)
            }
        } catch (e: IOException) {
            LOG.log(System.Logger.Level.WARNING, "Cannot list the generations in $dir for the module cleanup: $e")
            return null
        } catch (e: RuntimeException) {
            // DirectoryIteratorException（反復中の IOException）・SecurityException など
            LOG.log(System.Logger.Level.WARNING, "Cannot list the generations in $dir for the module cleanup: $e")
            return null
        }
        for (file in files) {
            try {
                readReferences(file, result)
            } catch (_: NoSuchFileException) {
                // 読む前に消えた世代（世代の掃除）は、もう参照しない
            } catch (e: IOException) {
                LOG.log(System.Logger.Level.WARNING, "Cannot read the module references of $file; keeping all modules this time: $e")
                return null
            } catch (e: RuntimeException) {
                LOG.log(System.Logger.Level.WARNING, "Cannot read the module references of $file; keeping all modules this time: $e")
                return null
            }
        }
        return result
    }

    /** 世代のファイル [file] が指すモジュールを [into] に足す */
    @Throws(IOException::class)
    private fun readReferences(file: Path, into: MutableSet<String>) {
        DataInputStream(BufferedInputStream(Files.newInputStream(file), 8192)).use { input ->
            MachineSnapshot.readModuleReferences(input) { hash -> into += ModuleStore.hex(hash) }
        }
    }

    // ---- 印と掃除 ----

    /**
     * チャンクの保存（`ChunkDataEvent.Save`）で、NBT に入った [id] の世代 [generation] を記録する（#81 の 9.）。
     *
     * [at]（タグの座標とディメンション）が覚えている `owner.bin` の持ち主と合うときだけ印を動かす。印が変わると、
     * 前の印 = 変わる前の印、今の印 = [generation] にする。印が進んだ（[ChunkMarkResult.ADVANCED]）ときだけ、
     * 残さない世代ファイルを消す仕事を書き込みの列に入れる（[pruneGenerations]）。戻す向き・同じ値では消さない
     */
    public fun markChunkGeneration(id: UUID, generation: Long, at: MachineOwner): ChunkMarkResult {
        val record = owners[id] ?: return ChunkMarkResult.UNKNOWN_ID
        if (record.owner != at) return ChunkMarkResult.NOT_OWNER
        val m = marks.getOrPut(id) { Marks() }
        val current = m.current
        return when {
            current == generation -> ChunkMarkResult.UNCHANGED
            current != null && generation < current -> {
                m.moveTo(generation)
                ChunkMarkResult.MOVED_BACK
            }
            else -> {
                m.moveTo(generation)
                schedulePrune(id, m)
                ChunkMarkResult.ADVANCED
            }
        }
    }

    /** keep の材料（印・完了した最新・書き込み待ちの世代と基準・今の基準）をメインスレッドで集め、掃除を列に入れる（#84） */
    private fun schedulePrune(id: UUID, m: Marks) {
        val current = m.current ?: return
        val k = setOfNotNull(current, m.previous, m.previous2, latest[id])
        val extra = HashSet<Long>()
        inFlight[id]?.forEach { (generation, base) ->
            extra += generation
            if (base != null) extra += base
        }
        bases[id]?.let { extra += it.generation }
        enqueue(id, 0, {
            pruneGenerations(id, current, k, extra)
            null
        }, { null })
    }

    /**
     * 残さない世代を消す（書き込みのスレッド。ADR 0081。#83 で差分の基準を、#84 で直下の世代と書き込み待ちを残すように広げた。ADR 0083・0084）:
     *
     * 1. 候補: K（今の印・前の印2つ・覚えている最新）に入る世代と、今の印より大きい世代。K の世代がディスクにないときは、
     *    それより小さいうちディスクにある最大の世代も候補にする（規則 10。読み込みで戻す世代と同じ [SaveRules.generationToRestore] で選ぶ）
     * 2. 候補の基準: [baseOf] に覚えていればそれ、なければファイルの頭（[deltaBaseReader]）から読んで覚える
     * 3. keep = 候補 ∪ 候補の差分が指す基準 ∪ [extra]（書き込み待ちの世代とその基準・今の基準。規則 11）
     * 4. keep に入らず、今の印より小さい世代を消す
     *
     * 2. で頭を読めなければ（[IOException]）、その回はこの UUID の世代を1つも消さない（基準を失わない側に倒す）。
     * 読めない世代は印が進めば K から外れ（最大 3 回）、候補でなくなるので掃除が再開する
     */
    private fun pruneGenerations(id: UUID, current: Long, k: Set<Long>, extra: Set<Long>) {
        val onDisk = generationsOnDisk(id)
        val present = onDisk.toHashSet()
        val candidates = LinkedHashSet<Long>()
        for (generation in onDisk) if (generation > current) candidates += generation
        for (generation in k) SaveRules.generationToRestore(onDisk, generation)?.let { candidates += it }
        val known = baseOf.getOrPut(id) { HashMap() }
        val keep = HashSet<Long>(extra)
        for (generation in candidates) {
            keep += generation
            val base = if (known.containsKey(generation)) {
                known[generation]
            } else {
                val read = try {
                    deltaBaseReader(generationFile(id, generation))
                } catch (e: IOException) {
                    LOG.log(
                        System.Logger.Level.WARNING,
                        "Cannot read the delta base of generation $generation of $id; keeping all generations this time: $e",
                    )
                    return
                }
                known[generation] = read?.generation
                read?.generation
            }
            if (base != null) keep += base
        }
        val gone = HashSet<Long>()
        for (generation in onDisk) {
            if (generation >= current || generation in keep) continue
            try {
                deleteGeneration(id, generation)
                gone += generation
            } catch (e: IOException) {
                LOG.log(System.Logger.Level.WARNING, "Failed to delete generation $generation of $id", e)
            }
        }
        // 消せた世代と、もうディスクにない世代の頭の写しを忘れる
        known.keys.removeAll { it in gone || it !in present }
    }

    /** [id] の世代の頭の写しを忘れる（テストが「覚えていない世代」を作る用。#83） */
    internal fun forgetBaseCache(id: UUID) {
        baseOf.remove(id)
    }

    /** 覚えている、[id] の世代の頭の写し（[baseOf] のキー。検査用。#83） */
    internal fun rememberedBaseGenerations(id: UUID): Set<Long> = baseOf[id]?.keys?.toSet().orEmpty()

    /** 今の基準（次の差分が指す全体の世代。なければ `null`。#83） */
    public fun currentBase(id: UUID): DeltaBase? = bases[id]

    /** ディスクにある [id] の世代ファイルの世代（小さい順。tmp は含めない）。列挙できなければ warn して空 */
    public fun generationsOnDisk(id: UUID): List<Long> = try {
        listGenerations(id)
    } catch (e: IOException) {
        LOG.log(System.Logger.Level.WARNING, "Failed to list generations of $id", e)
        emptyList()
    }

    /**
     * [generationsOnDisk] と同じで、「ない」と「分からない」を分ける（#1284）: ディレクトリが確かになければ空、列挙できなければ [IOException]
     */
    @Throws(IOException::class)
    internal fun listGenerations(id: UUID): List<Long> {
        val dir = directoryOf(id)
        if (Files.notExists(dir)) return emptyList()
        return try {
            generationLister(dir).use { paths ->
                val result = ArrayList<Long>()
                paths.forEach { path -> parseGeneration(path.fileName.toString())?.let(result::add) }
                result.sorted()
            }
        } catch (e: UncheckedIOException) {
            // 列挙の途中の失敗
            throw e.cause!!
        }
    }

    /** 記録した今の印（なければ空） */
    public fun chunkGeneration(id: UUID): OptionalLong = marks[id]?.current.toOptional()

    /** 前の印（印が最後に変わる直前の値）。`claim`・引き取り・振り直しの直後は空 */
    public fun previousChunkGeneration(id: UUID): OptionalLong = marks[id]?.previous.toOptional()

    /** 残す前の印（[previousChunkGeneration] と、その1つ前。新しい順。なければ空の並び） */
    public fun previousChunkGenerations(id: UUID): List<Long> = marks[id]?.let { listOfNotNull(it.previous, it.previous2) }.orEmpty()

    /** その UUID で書けた（完了を受け取った）最新の世代（なければ空） */
    public fun latestGeneration(id: UUID): OptionalLong = latest[id].toOptional()

    /** 覚えている `owner.bin` の持ち主（ディスクは読まない） */
    public fun ownerOf(id: UUID): MachineOwner? = owners[id]?.owner

    /** 覚えている `owner.bin` の epoch（ディスクは読まない） */
    public fun epochOf(id: UUID): OptionalLong = owners[id]?.epoch.toOptional()

    // 初期化子は書いた順に走るので、ほかのプロパティ（先読みの表・錠・待ちの表など）をすべて作った後に、根を読み、先読みを始める
    // （先に始めると、先読みのスレッドが作る前の表に触り、後から走る初期化子が先読みの印を消す。#869）
    init {
        scanDirectories()
        if (prefetchOwners) {
            startOwnerPrefetch { task -> Thread(task, "KiBi-OwnerPrefetch").apply { isDaemon = true }.start() }
        }
    }

    override fun toString(): String = "MachineSaveStore($root)"

    private companion object {
        val LOG: System.Logger = System.getLogger("kibicomputers.persist")

        const val GENERATION_SUFFIX = ".bin"

        /** モジュールの置き場の掃除の仕事を並べる ID（マシンの ID には使われない。[newUuid] は列に仕事がある ID を避ける） */
        val CLEANUP_ID: UUID = UUID(0, 0)

        /** UUID の名前（`8-4-4-4-12`）の長さ */
        const val UUID_NAME_LENGTH = 36

        /** [write] が書き込みを待つ上限（実際には待ちきる） */
        const val WRITE_WAIT_MILLIS = 24L * 60 * 60 * 1000

        val GENERATION_NAME = Regex("(0|[1-9][0-9]{0,18})\\.bin")

        fun parseGeneration(name: String): Long? {
            if (!GENERATION_NAME.matches(name)) return null
            return name.removeSuffix(GENERATION_SUFFIX).toLongOrNull()?.takeIf { MachineIdentityLimits.isValidCounter(it) }
        }

        fun Long?.toOptional(): OptionalLong = if (this == null) OptionalLong.empty() else OptionalLong.of(this)

        fun crc32c(data: ByteArray): Int = CRC32C().also { it.update(data, 0, data.size) }.value.toInt()
    }
}
