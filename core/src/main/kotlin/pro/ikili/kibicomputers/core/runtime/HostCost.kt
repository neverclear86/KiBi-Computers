package pro.ikili.kibicomputers.core.runtime

/**
 * ホスト関数 1 回の費用の宣言（#1268）。登録に必ず要り、省ける形は置かない。
 *
 * 基本料金（[HostFuel.CALL]）は、どの作り方でも入る（テスト専用の [exactForTest] を除く）。引数だけで決まらない量（iovec の合計・
 * ファイルの大きさ・件数）は、関数の本体が [HostWork] に足す。今の決まりは `docs/design/resources.md`
 */
internal class HostCost private constructor(private val base: Long, private val extra: (LongArray) -> Long) {
    /** core の引数 [args] で呼んだときの燃料（基本料金を含む） */
    fun of(args: LongArray): Long = base + extra(args)

    companion object {
        /** 基本料金だけ */
        val CALL: HostCost = fixed(0)

        /** 基本料金と、いつも同じ量 [extra] */
        fun fixed(extra: Long): HostCost {
            require(extra >= 0) { "費用が負（$extra）" }
            return HostCost(HostFuel.CALL + extra) { 0 }
        }

        /**
         * 基本料金と、core の引数から出す量 [extra]。[extra] は引数を読むだけで、頭打ちにする（[HostFuel.upTo]。ゲストの決める u32・u64 を
         * そのまま掛けると、断るだけの呼び出しが大きな借りになる）
         */
        fun fromArgs(extra: (LongArray) -> Long): HostCost = HostCost(HostFuel.CALL, extra)

        /** テスト専用。本体のコードから呼ばない。基本料金を入れずに、ちょうど [fuel] だけ払う */
        fun exactForTest(fuel: Long): HostCost = HostCost(fuel) { 0 }
    }
}

/** ホストの仕事の燃料（どれも仮の値。確定は #251） */
internal object HostFuel {
    /** ホスト関数の呼び出し 1 回（基本料金） */
    const val CALL: Long = 100

    /** iovec 1 個 */
    const val IOVEC: Long = 4

    /** 引数の list の要素 1 個（p1 の `kibi:*` の引数、`poll_oneoff` の購読）。中身のバイト数は [bytes] で別に払う */
    const val LIST_ELEMENT: Long = 4

    /** 燃料 1 あたりの、読み書き・写しのバイト数 */
    const val BYTES_PER_FUEL: Long = 16

    /** 乱数 1 バイト */
    const val RANDOM_BYTE: Long = 1

    /** ホストのディスクで、パスを渡したホスト呼び出し 1 回（属性・一覧を開く・作る・消す・移す・開く。#1280） */
    const val HOST_PATH_CALL: Long = 2_000

    /** ホストのディスクの一覧で見た名前 1 つ */
    const val HOST_NAME: Long = 300

    /** ホストに渡したパスの段 1 つ */
    const val HOST_PATH_SEGMENT: Long = 10

    /** 解いた文字列のパスの段 1 つ（基点の段を含む。どのファイルシステムでも） */
    const val PATH_SEGMENT: Long = 4

    /** 列挙したディレクトリの項目 1 つ（どのファイルシステムでも） */
    const val DIRECTORY_ENTRY: Long = 4

    /** [n] バイトの読み書き・写しの燃料（切り上げ） */
    fun bytes(n: Long): Long = n / BYTES_PER_FUEL + (if (n % BYTES_PER_FUEL > 0) 1 else 0)

    /** [bytes] と同じ */
    fun bytes(n: Int): Long = bytes(n.toLong())

    /** 頼まれた量 [n]（負は、符号なしで `Long` に入らない量）が上限 [max] を超えて断るなら 0、断らないなら [n] */
    fun upTo(max: Long, n: Long): Long = if (n in 0..max) n else 0
}

/**
 * ホスト関数の途中で足した、まだ払っていない燃料（#1268）。関数の本体は、ループと確保の前に、頼まれた量を [add] で足すだけにする。
 * コンポーネントの lift・lower の分も、`LinkEnv.addWork` からここに足す（#1371）。
 * 払うのはカーネルの包みの出口（`ProcessRunner.payingHostWork`）だけなので、終わり・`AGAIN`・エラー・トラップ・巻き戻しでも払われる。
 *
 * プロセスのスレッドだけが触る（ロックを取らない）。待ち点ではいつも 0 なので、保存しない
 */
internal class HostWork {
    private var pending: Long = 0

    /** [fuel] を足す */
    fun add(fuel: Long) {
        require(fuel >= 0) { "費用が負（$fuel）" }
        pending += fuel
    }

    /** 足した分を取り出して 0 に戻す */
    fun take(): Long = pending.also { pending = 0 }
}

/** 費用を宣言して登録したホスト関数。登録したものを後から調べられるように、[cost] を持つ */
internal interface CostedHostFunction : WasmHostFunction {
    val cost: HostCost
}
