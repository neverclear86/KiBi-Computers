package pro.ikili.kibicomputers.core.display

/**
 * 画面バッファの描画命令の記録（ADR 0031 の方式 B）。[ScreenSyncSender] が、見ているプレイヤーがいる間だけ
 * バッファにつなぐ。クライアントは同じ命令を同じ `core` の描画関数で再生する（[ScreenSyncReceiver]）。
 *
 * 十数バイトの塗りでも、クライアントは画面全体を塗り直す。そのため、命令はバイト数だけでなく再生の重さも数える（#1300）。
 * 重さは、触った要素の数と行の数（[textWeight]・[pixelWeight]）。幅の狭い縦長の命令は、要素が少なくても行の数だけ手間がかかる。
 * 勘定の値（[charge]）が [limit] を超えたら、それ以上は記録せずに捨てる（[overflow]）。そのときは画面全体
 * （キーフレーム）を送るほうが軽いので、命令は要らない。
 */
internal class DrawLog(var limit: Int) {
    val out = SyncWriter()

    /** 記録した命令の再生の重さ（[textWeight]・[pixelWeight] の合計） */
    var work: Long = 0L
        private set

    /** 記録が [limit] を超えて、命令を捨てたか。 */
    var overflow: Boolean = false
        private set

    val size: Int
        get() = out.size

    /** 再生の重さを、バイト数と同じ物差しに直した値 */
    val workCharge: Int
        get() = (work / WORK_PER_BYTE).toInt()

    /** 勘定の値（バイト数 + 再生の重さの分）。キーフレームへの切り替えと送信量の予算は、この値で見る */
    val charge: Int
        get() = size + workCharge

    /**
     * 命令を1つ記録する。[weight] は、その命令の再生の重さ（塗り・コピーなどは [textWeight] か [pixelWeight]。
     * 書いた内容の分だけバイト数が増える命令は 0）。
     */
    inline fun record(weight: Long, block: SyncWriter.() -> Unit) {
        if (overflow) return
        out.block()
        work += weight
        if (charge > limit) {
            overflow = true
            out.reset()
            work = 0L
        }
    }

    fun reset() {
        out.reset()
        work = 0L
        overflow = false
    }

    companion object {
        /** 文字のセル1つの重み */
        const val TEXT_WEIGHT = 8

        /** ピクセル1つの重み */
        const val PIXEL_WEIGHT = 3

        /**
         * 触った行1つの重み。行ごとの手間（行を引く、配列を写す・塗る）は、幅が 1 でもかかる。
         * 1 行を 1 バイトと数える（仮の値）
         */
        const val ROW_WEIGHT = 512

        /** 重さをこの値で割って、バイト数に足す。1 人 1 tick 分の予算を塗りやコピーだけで使っても、再生が約 2 ms に収まる値（仮の値） */
        const val WORK_PER_BYTE = 512

        /** [rows] 行にわたる [cells] セルを触る、文字画面の命令の重さ */
        fun textWeight(cells: Int, rows: Int): Long = cells.toLong() * TEXT_WEIGHT + rows.toLong() * ROW_WEIGHT

        /** [rows] 行にわたる [pixels] ピクセルを触る、ピクセル画面の命令の重さ */
        fun pixelWeight(pixels: Int, rows: Int): Long = pixels.toLong() * PIXEL_WEIGHT + rows.toLong() * ROW_WEIGHT
    }
}

/** 描画命令の番号。文字画面とピクセル画面で範囲を分ける。 */
internal object SyncOps {
    const val TEXT_SET = 1
    const val TEXT_WRITE = 2
    const val TEXT_FILL = 3
    const val TEXT_COPY = 4
    const val TEXT_RESIZE = 5
    const val TEXT_CURSOR = 6
    const val TEXT_SCROLL = 7

    const val PIXEL_SET = 16
    const val PIXEL_FILL = 17
    const val PIXEL_COPY = 18
    const val PIXEL_IMAGE = 19
    const val PIXEL_CLEAR = 20
    const val PIXEL_RESIZE = 21

    /** メッセージの種類: 描画命令。 */
    const val KIND_COMMANDS = 0

    /** メッセージの種類: 画面全体（キーフレーム）。 */
    const val KIND_KEYFRAME = 1
}
