package pro.ikili.kibicomputers.core.runtime

import org.jetbrains.annotations.ApiStatus
import java.util.concurrent.atomic.AtomicLong

/**
 * WASM のランタイム（#34）。カーネルは特定のランタイムではなく、この抽象を通して WASM を動かす。
 *
 * 実装は Endive（[pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime]）と、テスト用のダミーがある。
 * 将来ネイティブのランタイムを足すときも、この形に合わせる。
 *
 * スレッド: [load] とモジュールの [WasmModule.instantiate] は、どのスレッドから呼んでもよい。
 * 1つの [WasmInstance] は、同時に1つのスレッドからだけ使う。
 */
@ApiStatus.Internal
public interface WasmRuntime {
    /** ログに出す名前（例: `endive`） */
    public val name: String

    /**
     * WASM のバイト列を読み込む（パースと検証。実装によってはコンパイルも）。
     *
     * 重い処理なので、メインスレッドでは呼ばない（#29）。
     */
    @Throws(WasmLoadException::class)
    public fun load(bytes: ByteArray): WasmModule

    /**
     * [load] と同じだが、呼んだ側の読み込みの時間の上限の残り [timeLeftNanos]（ナノ秒。このスレッドの CPU 時間。
     * 測れない JVM では経過時間）を渡す（#446）。実装は、省いてもよい時間のかかる処理（コンパイルのやり直しなど）を、
     * この残りに収まるように抑える。残りを超えても、呼んだ側はできた結果を使う（#1214）。既定は残りを見ずに [load] する
     * （別のランタイムに `by` で任せて [load] だけを差し替えるときは、こちらも差し替える。でないと任せた先に直接行く）
     */
    @Throws(WasmLoadException::class)
    public fun load(bytes: ByteArray, timeLeftNanos: Long): WasmModule = load(bytes)

    /**
     * [load] と同じだが、コンパイルの手間の上限 [maxCompileWork]（`ModuleLimits.maxCompileWork`。#1079）も渡す。コンパイルする実装は、
     * パースと検証の後、コンパイルに入る前に手間を見積もり、超えれば [WasmLoadException] で断る。既定は上限を見ずに
     * `load(bytes, timeLeftNanos)` する（コンパイルしない実装は、それでよい）
     */
    @Throws(WasmLoadException::class)
    public fun load(bytes: ByteArray, timeLeftNanos: Long, maxCompileWork: Long): WasmModule = load(bytes, timeLeftNanos)

    /**
     * WASM のバイト列の import と export だけを読む（#757。コンパイルしない）。[load] したときの [WasmModule.imports]・
     * [WasmModule.exports] と同じものを返す（燃料・待機点のためにランタイムがつなぐものは除く）。
     * コンポーネントのリンクの計画を、待機点への変換の前に作るのに使う。既定は [load] する
     */
    @Throws(WasmLoadException::class)
    public fun describe(bytes: ByteArray): WasmModuleShape = load(bytes)
}

/** モジュールの import と export（#757。[WasmRuntime.describe]） */
@ApiStatus.Internal
public interface WasmModuleShape {
    /** モジュールが求める import（宣言の順） */
    public val imports: List<WasmImportDescriptor>

    /** モジュールが出す export（宣言の順） */
    public val exports: List<WasmExportDescriptor>
}

/** 読み込んだモジュール。何度でもインスタンスを作れる。 */
@ApiStatus.Internal
public interface WasmModule : WasmModuleShape {
    /** モジュールが求める import（宣言の順） */
    override val imports: List<WasmImportDescriptor>

    /** モジュールが出す export（宣言の順） */
    override val exports: List<WasmExportDescriptor>

    /**
     * 燃料を計測するモジュールなら `true`（#28）。
     *
     * 計測のコードを挿入したモジュールは、[WasmFuel.IMPORT_MODULE].[WasmFuel.IMPORT_NAME] を import し、
     * [WasmFuel.EXPORT_GLOBAL] を export する。この2つはインスタンスを作るときにランタイムがつなぐので、
     * [imports] と [exports] には出さない。
     */
    public val isFuelMetered: Boolean

    /**
     * 待機点への変換（asyncify。#329）をかけたモジュールなら `true`。
     *
     * 変換したモジュールは、[WasmAsync.IMPORT_MODULE] の [WasmAsync.PUSH]・[WasmAsync.POP] を import し、
     * [WasmAsync.STATE_EXPORT] を export する。この3つはインスタンスを作るときにランタイムがつなぐので、
     * [imports] と [exports] には出さない。インスタンスを作るときは [WasmInstanceConfig.asyncStack] が要る。
     */
    public val isAsyncified: Boolean

    /**
     * 燃料の残りを、ほかのインスタンスと共有するグローバルに置くモジュールなら `true`（#263。コンポーネントの core モジュール）。
     *
     * 共有するモジュールは、燃料のグローバルを定義せずに [WasmFuel.IMPORT_MODULE].[WasmFuel.IMPORT_GLOBAL]（可変の i64）として
     * import し、それを [WasmFuel.EXPORT_GLOBAL] として export し直す。この import もランタイムがつなぐ（[imports] には出さない）ので、
     * インスタンスを作るときは [WasmInstanceConfig.sharedFuel] が要る。[WasmInstanceConfig.initialFuel] は使わない
     */
    public val sharesFuel: Boolean get() = false

    /**
     * コンパイルしきれず、インタプリタで動くコードを持つなら、その理由と数（#931。読み込みのときに決めた、変わらない値。読むのは O(1)）。
     * 全部コンパイルした・インタプリタだけで動かす設定のランタイム・コンパイルしないランタイムでは `null`（既定）
     */
    public val interpreterUse: InterpreterUse? get() = null

    /**
     * パースした関数の本体のうち、読み込みの後も持ち続けるもの（インタプリタで動く関数の命令の列）のヒープの見積もり（バイト。#1129）。
     * 読み込みのときに決まる値で、`ProgramCache` の重さ（`Program.cacheWeight`）に足す。全部コンパイルして本体を手放したモジュールは 0（既定）
     */
    public val retainedCodeBytes: Long get() = 0

    /**
     * インスタンスを作る。モジュールに start 関数があれば、燃料を設定した後に実行する。
     *
     * @throws WasmLinkException import が足りない、型が合わない、またはデータ・要素のセグメントが範囲に収まらない
     * @throws WasmLoadException モジュールが検証に通らない（実装によっては [WasmRuntime.load] でなくここで分かる）
     * @throws WasmTrapException start 関数がトラップした
     */
    @Throws(WasmLinkException::class, WasmLoadException::class, WasmTrapException::class)
    public fun instantiate(config: WasmInstanceConfig): WasmInstance

    /**
     * 保存した状態 [state] からインスタンスを作り直す（#82、ADR 0082。戻すのは #85）。能動データセグメント（ROM の区画）と
     * 要素セグメントの初期化はするが、start 関数は動かさない。その後でメモリの大きさ・書き換えた区画・可変のグローバル・テーブル・
     * drop 済みのセグメントを上書きする。書き換えた区画はメモリの数える相手で1つずつ数え直し、断られたら [WasmLinkException]。
     * 既定は対応していない（[WasmLinkException]）
     *
     * @throws WasmLinkException import が足りない、状態がモジュールに合わない、RAM が足りない、start 関数を飛ばせない
     */
    @Throws(WasmLinkException::class, WasmLoadException::class)
    public fun instantiateForRestore(config: WasmInstanceConfig, state: WasmInstanceState): WasmInstance =
        throw WasmLinkException("このランタイムは状態からインスタンスを作れない")
}

/** モジュールのインスタンス。線形メモリ・グローバル・テーブルなど、実行の状態を持つ。 */
@ApiStatus.Internal
public interface WasmInstance : AutoCloseable {
    /** 元のモジュール */
    public val module: WasmModule

    /** 線形メモリ（0 番）。メモリを持たないモジュールでは `null` */
    public val memory: WasmMemory?

    /**
     * 燃料の残り。負なら行き過ぎた分（次の配分から引く。#28）。
     *
     * ホストの関数の中から読み書きしてよい（システムコールの費用を課すため）。
     *
     * @throws IllegalStateException 燃料を計測しないモジュール（[WasmModule.isFuelMetered] が `false`）
     */
    public var fuel: Long

    /**
     * 待機点への変換の状態（#329）。ホストの関数の中から読み書きしてよい。
     *
     * 止まりうる import の中で [WasmAsyncState.UNWINDING] にして戻ると、変換したコードが WASM のスタックを
     * [WasmInstanceConfig.asyncStack] に退避して export の呼び出しから戻る。[WasmAsyncState.REWINDING] にして同じ export を
     * 呼び直すと、退避した値を戻しながら止まった import まで進む（そこで呼ばれた側が [WasmAsyncState.NORMAL] に戻す）。
     *
     * @throws IllegalStateException 変換していないモジュール（[WasmModule.isAsyncified] が `false`）
     */
    public var asyncState: WasmAsyncState

    /**
     * export された関数 [name] を呼ぶ。引数と戻り値の表し方は [WasmValueType] を見る。
     *
     * ホストの関数（[WasmHostFunction]）や燃料切れの処理（[WasmFuelHandler]）が投げた例外は、包まずにそのまま外に出る。
     *
     * @throws IllegalArgumentException その名前の関数が export されていない
     * @throws IllegalStateException インスタンスを閉じた後に呼んだ
     * @throws WasmTrapException 実行がトラップした
     */
    @Throws(WasmTrapException::class)
    public fun call(name: String, vararg args: Long): LongArray

    /**
     * 実行の状態を取り出す（#82、ADR 0082）。呼び出しの中でないとき（待機点）だけ呼ぶ。区画の中身は写す。
     * 取り出せない作り（v128 のグローバルなど）なら [WasmStateException]。既定は対応していない（[WasmStateException]）
     */
    @Throws(WasmStateException::class)
    public fun captureState(): WasmInstanceState = throw WasmStateException("このランタイムは状態を取り出せない")

    /**
     * [mode] で実行の状態を取り出す（#83、ADR 0083）。[StateCaptureMode.FULL] は [captureState] と同じ。
     * ほかの形は [tracksChanges] が真のランタイムだけが受け付ける（既定は [WasmStateException]）
     */
    @Throws(WasmStateException::class)
    public fun captureState(mode: StateCaptureMode): WasmInstanceState =
        if (mode == StateCaptureMode.FULL) captureState() else throw WasmStateException("このランタイムは変わった区画を追えない（$mode）")

    /**
     * [captureState] が取り出せないと、状態を写さずに分かる理由（モジュールの作りで決まるもの）。分からなければ `null`（#1274）
     */
    public fun captureBlocker(): String? = null

    /**
     * 「基準から変わった区画」を追える（#83）。真なら [StateCaptureMode.FULL_AND_TRACK]・[StateCaptureMode.CHANGED] を受け付ける
     */
    public val tracksChanges: Boolean get() = false

    /** 線形メモリの区画の数（書き換えた区画と、そのうち基準から変わった区画）。追えないなら `null`（#83） */
    public fun memoryChunkCounts(): MemoryChunkCounts? = null

    /**
     * export [name] を、ほかのインスタンスの import に渡せる形で返す（#263。コンポーネントの core インスタンスどうしのリンク）。
     * その名前の export がなければ `null`。既定は対応していない（`null`）
     */
    public fun extern(name: String): WasmExtern? = null

    /** export された線形メモリ [name]（#263。canon の `memory` option）。なければ `null`。既定は対応していない（`null`） */
    public fun exportedMemory(name: String): WasmMemory? = null

    /** インスタンスを捨てる。以後 [call] は [IllegalStateException] になる。2回呼んでもよい。 */
    override fun close()
}

/**
 * インスタンスの export 1 つ（#263）。[WasmInstanceConfig.Builder.importExtern] で、ほかのインスタンスの import に渡す。
 *
 * 渡したメモリ・テーブルの確保は、作った側のインスタンスの数える相手（[WasmMemoryBudget] など）で数えたままにする
 * （受けた側では数え直さず、閉じたときにも返さない）。同じランタイムのインスタンスどうしでだけ渡せる
 */
@ApiStatus.Internal
public class WasmExtern internal constructor(
    /** 種類 */
    public val kind: WasmExternKind,
    /** export したインスタンス */
    internal val instance: WasmInstance,
    /** export の名前 */
    internal val exportName: String,
) {
    override fun toString(): String = "extern $exportName ($kind)"
}

/**
 * インスタンスどうしで共有する燃料の残り（#263。[WasmModule.sharesFuel]）。1 つのプロセスのコンポーネントの core インスタンスは、
 * みな同じものを import する。値は、共有するどのインスタンスの [WasmInstance.fuel] からも読み書きできる（同じ値）。
 *
 * [initial] は最初の値。ランタイムは初めてインスタンスに渡すときに、自分のグローバルを作って [binding] に結び付ける
 */
@ApiStatus.Internal
public class WasmSharedFuel(internal val initial: Long) {
    /** ランタイムのグローバル（初めてインスタンスに渡すときに作る。同じランタイムでだけ使う） */
    @Volatile
    internal var binding: Any? = null
}

/**
 * 線形メモリ。アドレスは WASM の i32 の値（符号なし 32 ビットとして扱う）。値はリトルエンディアン。
 *
 * 範囲の外を読み書きすると [WasmMemoryAccessException] を投げる。
 */
@ApiStatus.Internal
public interface WasmMemory {
    /** 今のページ数（1 ページ = [PAGE_SIZE] バイト） */
    public val pages: Int

    /** 今の大きさ（バイト） */
    public val byteSize: Long get() = pages.toLong() * PAGE_SIZE

    /**
     * [deltaPages] ページ増やし、増やす前のページ数を返す。増やせないとき（上限を超える、
     * [WasmMemoryBudget] が断る。#39）は -1。
     */
    public fun grow(deltaPages: Int): Int

    /** [address] から [length] バイトを [dst] の [dstOffset] に読む。 */
    @Throws(WasmMemoryAccessException::class)
    public fun read(address: Int, dst: ByteArray, dstOffset: Int, length: Int)

    /** [address] から [length] バイトを読んで返す。 */
    @Throws(WasmMemoryAccessException::class)
    public fun read(address: Int, length: Int): ByteArray = ByteArray(length).also { read(address, it, 0, length) }

    /** [src] の [srcOffset] から [length] バイトを [address] に書く。 */
    @Throws(WasmMemoryAccessException::class)
    public fun write(address: Int, src: ByteArray, srcOffset: Int, length: Int)

    /** [src] をすべて [address] に書く。 */
    @Throws(WasmMemoryAccessException::class)
    public fun write(address: Int, src: ByteArray): Unit = write(address, src, 0, src.size)

    /** 1 バイト読む（符号なし。0〜255）。 */
    @Throws(WasmMemoryAccessException::class)
    public fun readU8(address: Int): Int

    /** 1 バイト書く（下位 8 ビット）。 */
    @Throws(WasmMemoryAccessException::class)
    public fun writeU8(address: Int, value: Int)

    /** 32 ビットの整数を読む。 */
    @Throws(WasmMemoryAccessException::class)
    public fun readI32(address: Int): Int

    /** 32 ビットの整数を書く。 */
    @Throws(WasmMemoryAccessException::class)
    public fun writeI32(address: Int, value: Int)

    /** 64 ビットの整数を読む。 */
    @Throws(WasmMemoryAccessException::class)
    public fun readI64(address: Int): Long

    /** 64 ビットの整数を書く。 */
    @Throws(WasmMemoryAccessException::class)
    public fun writeI64(address: Int, value: Long)

    /**
     * [address] から [length] バイト（どちらも符号なし 32 ビット）の範囲を、今のうちに RAM として数える（`kibi:computer/memory` の `commit`。#408）。
     *
     * 数えた後の残りが [keepBytes]（符号なし 64 ビット。負の値は 2^63 以上として扱う）未満になるなら、何も数えずに `false`。
     * 新しく数える所がなければ（[keepBytes] を見ずに）`true`。範囲が線形メモリの外なら [WasmMemoryAccessException]
     * （[length] が 0 なら、[address] が大きさ以下で範囲内）。
     *
     * 既定は範囲を確かめて `true`（書き込んだ区画で数えないメモリには、まだ数えていない所がない）
     */
    @Throws(WasmMemoryAccessException::class)
    public fun commit(address: Int, length: Int, keepBytes: Long): Boolean {
        val end = address.toUInt().toLong() + length.toUInt().toLong()
        if (end > byteSize) throw WasmMemoryAccessException("メモリの範囲外: ${address.toUInt()}〜$end（大きさ $byteSize）")
        return true
    }

    public companion object {
        /** 1 ページの大きさ（64 KiB） */
        public const val PAGE_SIZE: Int = 65536

        /** 32 ビットの線形メモリのページ数の上限（4 GiB） */
        public const val MAX_PAGES: Int = 65536
    }
}

/**
 * 線形メモリの確保を数える相手（#39）。[WasmInstanceConfig.Builder.memoryLimit] で渡す。
 *
 * ランタイムは、メモリを作るとき（最初のページ数）と増やすとき（`memory.grow`）に [tryReserve] を呼び、
 * インスタンスを閉じたとき（作るのに失敗したときも）に、確保した分をまとめて [release] で返す。
 * 複数のインスタンスで1つを共有して、合計を制限してよい（カーネルはプロセスごと・マシンごとに数える）。
 *
 * スレッド: どのスレッドから呼ばれてもよいように作る（別々のインスタンスが、別々のスレッドから同時に呼ぶ）。
 * WASM の実行の中から呼ばれるので、待たない・WASM を呼ばない。
 */
@ApiStatus.Internal
public interface WasmMemoryBudget {
    /**
     * [pages] ページ（1 以上）を確保してよければ、確保した分として数えて `true` を返す。
     * だめなら何も数えずに `false` を返す。
     */
    public fun tryReserve(pages: Int): Boolean

    /** [tryReserve] で確保した分のうち [pages] ページ（1 以上）を返す。 */
    public fun release(pages: Int)
}

/**
 * テーブルの確保を数える相手（#361）。[WasmInstanceConfig.Builder.tableLimit] で渡す。
 *
 * ランタイムは、テーブルを作るとき（最初の要素数）と増やすとき（`table.grow`）に、要素数 × 要素1つのバイト数を
 * [tryReserveBytes] で数え、インスタンスを閉じたとき（作るのに失敗したときも）に、まとめて [releaseBytes] で返す。
 * 増やすのに失敗したら数えない。スレッドの約束は [WasmMemoryBudget] と同じ。
 *
 * カーネルの外に出す必要がまだないので、`internal` にしてある（カーネルの [pro.ikili.kibicomputers.core.kernel.ProcessMemory] が実装する）。
 */
internal interface WasmTableBudget {
    /** [bytes] バイト（1 以上）を確保してよければ、数えて `true`。だめなら何も数えずに `false` */
    fun tryReserveBytes(bytes: Long): Boolean

    /**
     * [tryReserveBytes] と同じだが、数えた後の残りが [keepBytes]（符号なし 64 ビット。負の値は 2^63 以上）未満になるなら、
     * 何も数えずに `false`（`kibi:computer/memory` の `commit`。#408）。読みと数えるのは不可分に行う（同時に動くほかの確保と食い違わない）
     */
    fun tryReserveBytes(bytes: Long, keepBytes: Long): Boolean

    /** [tryReserveBytes] で確保した分のうち [bytes] バイト（1 以上）を返す */
    fun releaseBytes(bytes: Long)

    /**
     * [tryReserveBytes] と同じだが、断っても断った記録（メモリ不足の表示に使うもの）を残さない（#939。GC のオブジェクトの前借り）。
     * 前借りを断られても、要る分だけなら数えられることがあるため。既定は [tryReserveBytes]
     */
    fun tryPrefetchBytes(bytes: Long): Boolean = tryReserveBytes(bytes)

    /**
     * 今あと何バイト数えられるかの目安（#1002。GC のオブジェクトの勘定を数え直すきっかけに使う）。ほかの確保と同時に変わるので、
     * 読んだ後の [tryReserveBytes] が通るとは限らない。分からなければ [Long.MAX_VALUE]（既定）
     */
    val remainingBytes: Long get() = Long.MAX_VALUE

    /**
     * この勘定で作ったインスタンスの固定費の見積もりの合計（#1290。数えない分も含む）。数えない分はこの合計に 1 回だけ引くので、
     * 勘定 1 つにつき 1 つ持つ。[pro.ikili.kibicomputers.core.runtime.endive.InstanceOverhead] だけが変える
     */
    val instanceOverheadBytes: AtomicLong
}

/**
 * ホストの関数（システムコールなど）。
 *
 * 投げた例外は、WASM の中では捕まえられず、[WasmInstance.call] からそのまま外に出る。
 * 実行を止める（終了、tick の待ちでの中断など）には例外を投げる。
 */
@ApiStatus.Internal
public fun interface WasmHostFunction {
    /**
     * @param instance 呼び出したインスタンス。メモリと燃料を読み書きできる
     * @param args 引数（型は import の宣言のとおり）
     * @return 戻り値（数と型は import の宣言のとおり）
     */
    public fun call(instance: WasmInstance, args: LongArray): LongArray
}

/** 燃料切れのときに呼ばれる処理（#28・#27）。 */
@ApiStatus.Internal
public fun interface WasmFuelHandler {
    /**
     * @param instance 燃料が切れたインスタンス
     * @param remaining 今の残り（負。行き過ぎた分）
     * @return 新しい残り。正でなければ、次に燃料を確かめるところでまた呼ばれる。実行を止めるには例外を投げる
     */
    public fun onFuelExhausted(instance: WasmInstance, remaining: Long): Long

    /**
     * 巻き戻せるところ（待機点への変換をかけたモジュールの、止まりうる関数の中）で燃料が切れた（#339。[WasmAsync.FUEL] の import）。
     *
     * [WasmInstance.asyncState] を [WasmAsyncState.UNWINDING] にして戻れば巻き戻る（戻り値は捨てられる）。
     * [WasmAsyncState.REWINDING] のときに呼ばれたら、巻き直しが止まった呼び出しに着いた（[WasmAsyncState.NORMAL] に戻して、新しい残りを返す）。
     * 既定は [onFuelExhausted] と同じ（巻き戻さない）
     */
    public fun onFuelExhaustedUnwindable(instance: WasmInstance, remaining: Long): Long = onFuelExhausted(instance, remaining)
}

/** 燃料を計測するモジュールが使う名前（#28）。カーネルの内部のもので、プレイヤーには見せない。 */
@ApiStatus.Internal
public object WasmFuel {
    /** 燃料切れを知らせる import のモジュール名。型は `(i64 残り) -> (i64 新しい残り)` */
    public const val IMPORT_MODULE: String = "kibi"

    /** 燃料切れを知らせる import の名前 */
    public const val IMPORT_NAME: String = "fuel"

    /**
     * 燃料の残りを共有するモジュール（[WasmModule.sharesFuel]。#263）が、残りのグローバル（可変の i64）を import する名前。
     * モジュール名は [IMPORT_MODULE]
     */
    public const val IMPORT_GLOBAL: String = "fuel_global"

    /** 燃料の残りを入れる、可変の i64 のグローバルの export 名 */
    public const val EXPORT_GLOBAL: String = "kibi_fuel"

    /**
     * GC のオブジェクト（struct・array）を作る前に、そのバイト数を RAM に数える import の名前（#939）。モジュール名は [IMPORT_MODULE]、型は
     * [IMPORT_TYPE]（引数はバイト数、戻り値は使わない）。オブジェクトを作る命令を持つモジュールにだけ足す。数えられなければ
     * [WasmTrapKind.OUT_OF_MEMORY] のトラップでプロセスを止める
     */
    public const val GC_ALLOC_NAME: String = "gc_alloc"

    /** 燃料切れを知らせる import の型 */
    @JvmField
    public val IMPORT_TYPE: WasmFunctionType = WasmFunctionType.of(listOf(WasmValueType.I64), listOf(WasmValueType.I64))
}

/** 待機点への変換をかけたモジュールの状態（#329）。状態のグローバルの値は、この並びの順に 0・1・2 */
@ApiStatus.Internal
public enum class WasmAsyncState {
    /** ふつうに実行している */
    NORMAL,

    /** 巻き戻し中（WASM のスタックを退避しながら、export の呼び出しから戻っている） */
    UNWINDING,

    /** 巻き直し中（退避した値を戻しながら、止まった呼び出しまで進んでいる） */
    REWINDING,
}

/**
 * 待機点への変換をかけたモジュールが、巻き戻しで退避する値の置き場所（#329）。[WasmInstanceConfig.Builder.asyncStack] で渡す。
 *
 * 値は後入れ先出し（巻き戻しは内側の関数から積み、巻き直しは外側の関数から取り出す）。
 *
 * スレッド: WASM の実行の中（インスタンスを使っているスレッド）から呼ばれるので、待たない・WASM を呼ばない。
 * 投げた例外は、[WasmInstance.call] からそのまま外に出る（実行を止める）。
 */
@ApiStatus.Internal
public interface WasmAsyncStack {
    /** 退避する値 [value] を1つ積む。上限を超えたら例外を投げる（実行を止める） */
    public fun push(value: Long)

    /** 最後に積んだ値を取り出す。空なら例外を投げる */
    public fun pop(): Long

    /**
     * 巻き戻しで退避した 1 つのフレームの最後の値として、止まった待ち点の番号 [site]（0 から）を積む（#1279）。取り出すのは [pop]。
     * [frameFuel] は、このフレームを [site] まで巻き直す燃料（正。手前の待ち点の確かめと、通るラン・構造の分）。既定は積むだけ（燃料を数えない退避先）
     */
    public fun pushSite(site: Long, frameFuel: Long) {
        push(site)
    }

    /**
     * null でない参照 [value]（GC のオブジェクトなど。#1059）を1つ積む。値（[push]）とは別の後入れ先出しの並び。上限を超えたら例外を投げる。
     * 既定は対応しない（例外）。参照の退避の import（[WasmAsync.PUSH_REF]・[WasmAsync.PUSH_EXN]。#1174）を持つモジュールだけが呼ぶ
     */
    public fun pushRef(value: Any) {
        throw UnsupportedOperationException("この退避先は参照を積めない")
    }

    /** 最後に積んだ参照を取り出す。空なら例外を投げる（#1059） */
    public fun popRef(): Any {
        throw UnsupportedOperationException("この退避先は参照を積めない")
    }

    /**
     * 積んでいる参照の写し（#1059。GC のオブジェクトの勘定を数え直すときの根。下から順）。待ち点（WASM のスタックが空）で、
     * WASM を動かしているスレッドから呼ぶ
     */
    public fun refRoots(): Array<Any?> = EMPTY_REFS

    /**
     * 巻き戻しで退避した 1 つのフレームが、次の巻き直しの型の比べ（`ref.cast`）に使う燃料 [fuel]（正の値。#1155）を知らせる。
     * [WasmAsync.REWIND_COST] の import を持つモジュールだけが、巻き戻しの出口で呼ぶ。既定は何もしない（燃料を数えない退避先）
     */
    public fun rewindCost(fuel: Long) {}
}

private val EMPTY_REFS = arrayOfNulls<Any>(0)

/** 待機点への変換をかけたモジュールが使う名前（#329）。カーネルの内部のもので、プレイヤーには見せない。 */
@ApiStatus.Internal
public object WasmAsync {
    /** 退避の import のモジュール名（燃料の [WasmFuel.IMPORT_MODULE] と同じ予約の空間） */
    public const val IMPORT_MODULE: String = "kibi"

    /** 値を1つ積む import の名前。型は [PUSH_TYPE] */
    public const val PUSH: String = "async_push"

    /** 値を1つ取り出す import の名前。型は [POP_TYPE] */
    public const val POP: String = "async_pop"

    /**
     * フレームの最後の値（止まった待ち点の番号）を積む import の名前（#1279）。型は [PUSH_SITE_TYPE]。ランタイムは [WasmAsyncStack.pushSite] に
     * つなぐ。[PUSH] と分けるのは、並びの中の番号を退避したローカルと見分けられず、番号で決まる巻き直しの手間を数えられないため
     */
    public const val PUSH_SITE: String = "async_push_site"

    /** [PUSH_SITE] の型 `(i64 待ち点の番号, i64 そのフレームの巻き直しの燃料) -> ()` */
    @JvmField
    public val PUSH_SITE_TYPE: WasmFunctionType = WasmFunctionType.of(listOf(WasmValueType.I64, WasmValueType.I64), emptyList())

    /** 状態（[WasmAsyncState] の順番）を入れる、可変の i32 のグローバルの export 名 */
    public const val STATE_EXPORT: String = "kibi_async_state"

    /** [PUSH] の型 `(i64) -> ()` */
    @JvmField
    public val PUSH_TYPE: WasmFunctionType = WasmFunctionType.of(listOf(WasmValueType.I64), emptyList())

    /** [POP] の型 `() -> (i64)` */
    @JvmField
    public val POP_TYPE: WasmFunctionType = WasmFunctionType.of(emptyList(), listOf(WasmValueType.I64))

    /**
     * 止まりうる関数の中の燃料切れを知らせる import の名前（#339）。型は [FUEL_TYPE]。
     * 燃料を計測し、変換もしたモジュールだけが持てる。ランタイムは [WasmFuelHandler.onFuelExhaustedUnwindable] につなぐ
     */
    public const val FUEL: String = "async_fuel"

    /** [FUEL] の型（[WasmFuel.IMPORT_TYPE] と同じ `(i64) -> (i64)`） */
    @JvmField
    public val FUEL_TYPE: WasmFunctionType = WasmFuel.IMPORT_TYPE

    /**
     * null でない参照（any・extern の階層の GC のオブジェクト）を1つ積む import の名前（#1059）。型は `(anyref) -> ()`。
     * any・extern の階層の参照を待ち点をまたいで持つ止まりうる関数があるモジュールだけが持つ（[PUSH]・[POP] と組で）。
     * ランタイムは [WasmAsyncStack.pushRef] につなぐ
     */
    public const val PUSH_REF: String = "async_push_ref"

    /** [PUSH_REF] で積んだ参照を1つ取り出す import の名前（#1059）。型は `() -> (anyref)`。ランタイムは [WasmAsyncStack.popRef] につなぐ */
    public const val POP_REF: String = "async_pop_ref"

    /**
     * 関数の参照（func の階層）を1つ退避する import の名前（#1090）。型は `(funcref) -> ()`。func の階層の参照を待ち点をまたいで持つ
     * 止まりうる関数があるモジュールだけが持つ（[POP_FUNC] と組で）。ランタイムは、関数の番号（null なら 0、そうでなければ番号 + 1）を
     * [WasmAsyncStack.push] で値の並びに積む（参照の並びは使わないので、保存できる）
     */
    public const val PUSH_FUNC: String = "async_push_func"

    /**
     * [PUSH_FUNC] で積んだ関数の参照を1つ取り出す import の名前（#1090）。型は `() -> (funcref)`。ランタイムは [WasmAsyncStack.pop] で取り出した値を
     * 関数の番号に戻す（0 なら null）。番号がインスタンスの関数の数の範囲になければ、実行を止める（壊れた保存データ）
     */
    public const val POP_FUNC: String = "async_pop_func"

    /**
     * 巻き直しの型の比べの燃料を知らせる import の名前（#1155）。型は [PUSH_TYPE]（`(i64) -> ()`）。巻き直しの入口で、退避した具体的な型の
     * 参照のローカルを `ref.cast` で元の型に戻す関数が、その比べの段の数のうち slack を超えた分の燃料（関数ごとの定数）を、巻き戻しの出口で渡す。
     * 比べの燃料が 0 でない関数があるモジュールだけが持つ（[PUSH_FUNC]・[POP_FUNC] の後に並ぶ）。ランタイムは [WasmAsyncStack.rewindCost] につなぐ
     */
    public const val REWIND_COST: String = "async_rewind_cost"

    /**
     * null でない例外の参照（exn の階層。`try_table` の `catch_ref`・`catch_all_ref` で取り出したもの）を1つ積む import の名前（#1174）。
     * 型は `(exnref) -> ()`。exn の階層の参照を待ち点をまたいで持つ止まりうる関数があるモジュールだけが持つ（[POP_EXN] と組で。
     * [REWIND_COST] の後に並ぶ）。ランタイムは [WasmAsyncStack.pushRef] につなぐ（[PUSH_REF] と同じ参照の並び）
     */
    public const val PUSH_EXN: String = "async_push_exn"

    /**
     * [PUSH_EXN] で積んだ例外の参照を1つ取り出す import の名前（#1174）。型は `() -> (exnref)`。ランタイムは [WasmAsyncStack.popRef] につなぎ、
     * 取り出したものが例外の値でなければ実行を止める（順番の食い違い）
     */
    public const val POP_EXN: String = "async_pop_exn"

    /** 予約した import の名前（プログラムが同じ名前を使っていたら、変換が断る） */
    @JvmField
    public val RESERVED_IMPORTS: Set<String> = setOf(PUSH, POP, PUSH_SITE, FUEL, PUSH_REF, POP_REF, PUSH_FUNC, POP_FUNC, REWIND_COST, PUSH_EXN, POP_EXN)
}
