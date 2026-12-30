package pro.ikili.kibicomputers.core.kernel.tty

import pro.ikili.kibicomputers.core.display.CharWidth
import pro.ikili.kibicomputers.core.input.KeyboardText
import pro.ikili.kibicomputers.core.kernel.io.ReadResult
import pro.ikili.kibicomputers.core.kernel.io.WriteResult
import pro.ikili.kibicomputers.core.kernel.obj.HostFootprint
import pro.ikili.kibicomputers.core.kernel.obj.KernelObject
import pro.ikili.kibicomputers.core.kernel.obj.ObjectQuota
import pro.ikili.kibicomputers.core.persist.SnapshotFormatException
import pro.ikili.kibicomputers.core.persist.snapshot.SnapshotReader
import pro.ikili.kibicomputers.core.persist.snapshot.SnapshotWriter
import pro.ikili.kibicomputers.core.kernel.wait.WaitCondition
import pro.ikili.kibicomputers.core.kernel.wait.WaitKey
import pro.ikili.kibicomputers.core.kernel.wait.WakeSink

/**
 * TTY（行編集の規則＝ line discipline）のカーネルオブジェクト（#60、ADR 0060）。マシンのコンソールはこれ1つで、
 * fd 0 が読む側、fd 1・2 が書く側を指す。
 *
 * - 入力: 接続層から来たキー入力（[input]）を、モード（[TtyMode]）のビットに従って処理する。canonical なら行編集をして、
 *   確定した行だけをプロセスが読める（[read]）。そうでなければ、そのまま読める
 * - 出力: プロセスが書いたバイト（[write]）とエコーをためる。`nlToCrNl` なら LF を CR LF にする。たまったことは
 *   [WakeSink.outputPending] で知らせる（待ち手は起こさない）。カーネルの文言（[writeKernel]）も同じ列に積む。画面に書く側
 *   （`Console`）は、[peekOutput] で覗いて書き、読んだ分だけ [consumeOutput] で除く（#1296）
 * - Ctrl+C・Ctrl+\ は [TtyInputResult.signals] で返す。画面の大きさ（[size]）とその世代（[sizeGeneration]）も持つ
 * - canonical では、エコーしているときに確定した行を履歴に残し、上下の矢印（`ESC [ A`・`ESC [ B`）で編集中の行に呼び戻す（#96）。
 *   ほかの `ESC [` と `ESC O` のシーケンスは行に入れずに読み捨てる。呼び戻すのは、配っていない出力が空か、消去とエコーが収まる
 *   空きがあるときだけ（#1270）
 * - 入力はメインスレッドで処理するので、TTY の中の仕事は入力の量に比例させる（消去は消す分だけを見る。#1270）。エコーは出力に積むだけで、
 *   端末へは tick の配る道で書く
 *
 * - 貼り付け（分けてよい入力）が入りきらないときは、残りを実行時だけの待ちの列に積み、プロセスが読んで空いたら続きを入れる（#609）
 *
 * 状態はどれも番号・真偽・バイト列（保存の対象。書き出す形は #82。待ちの列だけは保存しない）。カーネルロックの中で使う。
 *
 * @param inputCapacity 入力の上限（読める入力＋編集中の行の合計）
 * @param outputCapacity 配っていない出力の上限（エコーはこれを [ECHO_SLACK_BYTES] まで、カーネルの文言はさらに
 *   [KERNEL_SLACK_BYTES] まで超えて積める）
 */
internal class Tty(val inputCapacity: Int, val outputCapacity: Int) : KernelObject() {
    init {
        require(inputCapacity >= 2) { "入力の上限は 2 以上" }
        require(outputCapacity >= 2) { "出力の上限は 2 以上" }
    }

    // 入力の側は、読める入力・編集中の行・その桁の覚え・呼び戻す前の行がそれぞれ上限まで。区切りは 1 つ 4 バイトで、倍に伸びる
    override val footprint: HostFootprint
        get() = HostFootprint.counted(
            ObjectQuota.CONSOLE,
            (4L + 8) * inputCapacity + outputLimit(outputCapacity) + HISTORY_MAX_BYTES + (1L + 8) * PENDING_INPUT_BYTES,
        )

    /** モード（既定は [TtyMode.COOKED]。[setMode] で変える） */
    var mode: TtyMode = TtyMode.COOKED
        private set

    private var columns = DEFAULT_COLUMNS
    private var rows = DEFAULT_ROWS

    /** 画面の大きさ */
    val size: TtySize get() = TtySize(columns, rows)

    /** 画面の大きさが変わった回数 */
    var sizeGeneration: Long = 0
        private set

    /**
     * 前景のプロセスグループの番号（0 = 空。#1277）。Ctrl+C・Ctrl+\ の相手で、読みとモードの変更はこのグループだけができる。
     * グループの者が終わっても TTY は書き換えない（空かどうかは `KernelState.mayUseTerminal`・`foregroundOf` が判定のたびに見る）。
     * 動いているマシンで変えるときは `KernelState.setForeground`（読み待ちを起こす）を使う
     */
    var foregroundGroup: Int = 0
        set(value) {
            require(value >= 0) { "グループの番号は 0 以上" }
            field = value
        }

    /** 読める入力（確定した行。非 canonical ではたまった全部） */
    private val input = TtyBytes(inputCapacity)

    /** 読める入力の区切り（canonical のときだけ。行ごとの長さ。0 は Ctrl+D の印） */
    private val lines = TtyLines()

    /** 編集中の行（canonical のときだけ） */
    private val line = TtyBytes(inputCapacity)

    /**
     * 編集中の行の桁の覚え（タブの幅の数え用。#1270）。添字は文字の境目のバイト位置、値はそこの桁を [TAB_WIDTH] で割った余り
     * （境目でなければ [NO_COLUMN]）。[columnKnown] の位置まで数えてある。行は後ろにだけ足し引きするので、前の分は次も使える。
     * [line] から求め直せる実行時だけの値で、保存しない
     */
    private var columnMarks: ByteArray? = null
    private var columnKnown = 0

    /** 配っていない出力 */
    private val output = TtyBytes(outputLimit(outputCapacity))

    /** 編集中の行が始まった出力の桁 */
    private var lineStartColumn = 0

    /** 出力の今の桁（出力した CR・LF・BS・タブ・文字の幅で数える） */
    private var column = 0

    /** 入力の履歴（canonical のとき。#96） */
    private val history = TtyHistory(HISTORY_MAX_ENTRIES, HISTORY_MAX_BYTES)

    /** 呼び戻している履歴の位置（-1 = 呼び戻していない） */
    private var historyCursor = -1

    /** 履歴を呼び戻す前の編集中の行（呼び戻していなければ `null`） */
    private var historyDraft: ByteArray? = null

    /** canonical の入力のエスケープシーケンスの読み途中（[ESC_NONE] など）と、CSI のパラメーターのバイト数 */
    private var escState = ESC_NONE
    private var escLength = 0

    /** 出力の UTF-8 の途中の文字（桁の数え用）: 組み立て中のコードポイントと、残りの続きのバイト数 */
    private var outCodePoint = 0
    private var outRemaining = 0

    /**
     * 入りきらなかった入力の待ちの列（#609）。実行時だけの値で、保存しない（[copyForSnapshot]・[writeSnapshot] に入れない）。
     * [pendingChunks] は入力1回ごとの長さで、正は分けてよい（貼り付け）、負は分けてはいけない（キーのバイト列）
     */
    private val pending = TtyBytes(PENDING_INPUT_BYTES)
    private val pendingChunks = TtyLines()

    /** あふれて捨てた入力のバイト数（数え口） */
    var droppedInputBytes: Long = 0
        private set

    /** 捨てたエコーのバイト数（数え口） */
    var droppedEchoBytes: Long = 0
        private set

    /** 読める入力のバイト数（編集中の行は含まない） */
    val inputAvailable: Int get() = input.length

    /** 編集中の行のバイト数 */
    val editingLength: Int get() = line.length

    /** 待ちの列のバイト数（#609。実行時だけ） */
    val pendingInputBytes: Int get() = pending.length

    /** 配っていない出力のバイト数 */
    val outputAvailable: Int get() = output.length

    /** 出力に今書ける空き（バイト。p1 の `poll_oneoff` の `nbytes`。#72） */
    val outputFree: Int get() = outputSpace.coerceAtLeast(0)

    /** 確保しているバッファの合計（テスト用） */
    internal val allocatedBytes: Int get() =
        input.allocatedBytes + line.allocatedBytes + output.allocatedBytes + pending.allocatedBytes + (columnMarks?.size ?: 0)

    /** 履歴の行の数（テスト用） */
    internal val historyCount: Int get() = history.count

    /** 消去のために、編集中の行の文字を調べた回数（テスト用の数え口。#1270。保存しない） */
    internal var lineCharsExamined: Long = 0
        private set

    private val readable: Boolean get() = input.length > 0 || lines.count > 0

    private val outputSpace: Int get() = outputCapacity - output.length

    // 1回の input・write の中だけで使う（実行時だけの値ではなく、呼び出しの終わりに必ず戻す）
    private var outputAdded = false
    private var droppedInCall = 0

    override fun canWait(condition: WaitCondition): Boolean = condition == WaitCondition.READABLE || condition == WaitCondition.WRITABLE

    override fun isReady(condition: WaitCondition): Boolean = when (condition) {
        WaitCondition.READABLE -> readable
        // LF は CR LF の2バイトになるので、2バイト空いていれば必ず1バイトは書ける
        WaitCondition.WRITABLE -> outputSpace >= 2
        else -> false
    }

    /**
     * 接続層からのキー入力。モードに従って処理する。エコーは出力に積む。[splittable] でない入力は全部処理する（途中で止めない）。
     *
     * [splittable] は、UTF-8 の文字の境目で分けて入れてよい入力（貼り付け。#609）。入りきらず、プロセスが読めば空く
     * （読める入力がある）ときは、入った文字の後ろから残りを待ちの列に積み、[read] で空いたら続きを入れる。
     * 待ちの列が空でない間は、後から来た入力も順番を保つために列の後ろに積む（シグナルのバイトを含む入力は除く。
     * シグナルは今の入力と一緒に待ちの列も捨てる）。列にも入らない分は捨てて数える。
     * 列があるときは消去のキーも列の後ろに積むので、列の先頭が入るまで効かない（打った順に効かせるため）
     */
    fun input(src: ByteArray, off: Int, len: Int, sink: WakeSink, splittable: Boolean = false): TtyInputResult {
        require(off >= 0 && len >= 0 && off + len <= src.size) { "src の範囲外" }
        val wasReadable = readable
        var flushed = false
        var signals: MutableList<TtySignal>? = null
        outputAdded = false
        droppedInCall = 0
        val end = off + len
        val hasSignal = mode.signals && containsSignal(src, off, end)
        if (hasSignal) clearPending()
        if (!hasSignal && pendingChunks.count > 0) {
            enqueue(src, off, end, splittable)
        } else {
            var i = off
            while (i < end) {
                val raw = src[i].toInt() and 0xFF
                val b = if (raw == CR && mode.crToNl) LF else raw
                if (mode.signals && (b == CTRL_C || b == CTRL_BACKSLASH)) {
                    input.clear()
                    lines.clear()
                    line.clear()
                    resetLineState()
                    flushed = true
                    echoChar(b)
                    echoChar(LF)
                    (signals ?: ArrayList<TtySignal>(1).also { signals = it }) += if (b == CTRL_C) TtySignal.INTERRUPT else TtySignal.QUIT
                    i++
                    continue
                }
                if (splittable && !hasSignal) {
                    val k = charLength(src, i, end)
                    if (!fitsChar(src, i, k) && readable) {
                        enqueue(src, i, end, splittable = true)
                        break
                    }
                    for (j in i until i + k) processByte(src[j].toInt() and 0xFF)
                    i += k
                    continue
                }
                processByte(b)
                i++
            }
        }
        if (readable && (!wasReadable || flushed)) sink.wake(WaitKey(id, WaitCondition.READABLE))
        if (outputAdded) sink.outputPending(id)
        val dropped = droppedInCall
        outputAdded = false
        droppedInCall = 0
        return TtyInputResult(signals ?: emptyList(), dropped)
    }

    /** プロセスが読む（fd 0）。canonical では1回に1行まで（行の境目を越えない）。読んで空いたら待ちの列から続きを入れる（#609） */
    fun read(dst: ByteArray, off: Int, len: Int, sink: WakeSink): ReadResult {
        require(off >= 0 && len >= 0 && off + len <= dst.size) { "dst の範囲外" }
        if (!readable) return ReadResult.WouldBlock
        if (len == 0) return ReadResult.Bytes(0)
        val result: ReadResult
        if (lines.count > 0) {
            val first = lines.first
            if (first == 0) {
                lines.removeFirst()
                result = ReadResult.Eof
            } else {
                val n = minOf(len, first)
                input.take(dst, off, n)
                lines.consumeFirst(n)
                result = ReadResult.Bytes(n)
            }
        } else {
            val n = minOf(len, input.length)
            input.take(dst, off, n)
            result = ReadResult.Bytes(n)
        }
        refill(sink)
        return result
    }

    /** プロセスが書く（fd 1・2）。空いている分だけ書く（一部だけのことがある）。数は [src] の側のバイト数 */
    fun write(src: ByteArray, off: Int, len: Int, sink: WakeSink): WriteResult {
        require(off >= 0 && len >= 0 && off + len <= src.size) { "src の範囲外" }
        if (len == 0) return WriteResult.Bytes(0)
        var space = outputSpace
        var n = 0
        outputAdded = false
        while (n < len) {
            val b = src[off + n].toInt() and 0xFF
            val need = if (b == LF && mode.nlToCrNl) 2 else 1
            if (need > space) break
            emit(b)
            space -= need
            n++
        }
        if (outputAdded) sink.outputPending(id)
        outputAdded = false
        return if (n == 0) WriteResult.WouldBlock else WriteResult.Bytes(n)
    }

    /**
     * カーネルの文言 [bytes]（改行は CR LF にしてある）を、プロセスの出力と同じ列に積む（#1296）。モードによらずそのまま積む。
     * 入りきらなければ、行の途中で切れないように、何も積まずに `false`
     */
    fun writeKernel(bytes: ByteArray, sink: WakeSink): Boolean {
        if (output.length + bytes.size > outputLimit(outputCapacity)) return false
        for (b in bytes) put(b.toInt() and 0xFF)
        if (outputAdded) sink.outputPending(id)
        outputAdded = false
        return true
    }

    /**
     * TTY ができる前のカーネルの文言 [bytes] を、残っている出力の前に入れる（保存から戻したとき。#1296）。入りきらなければ何もせずに `false`。
     * 文言は行で終わっているので、今の桁は変えない
     */
    fun prependKernel(bytes: ByteArray): Boolean {
        if (output.length + bytes.size > outputLimit(outputCapacity)) return false
        output.addFirst(bytes)
        return true
    }

    /** たまった出力の先頭の写し（[max] バイトまで。除かない） */
    fun peekOutput(max: Int): ByteArray = output.peek(max)

    /** たまった出力の先頭から [n] バイトを除く。書けなかった状態から空いたら `(id, WRITABLE)` を知らせる */
    fun consumeOutput(n: Int, sink: WakeSink) {
        if (n == 0) return
        val wasBlocked = !isReady(WaitCondition.WRITABLE)
        output.skip(n)
        if (wasBlocked && isReady(WaitCondition.WRITABLE)) sink.wake(WaitKey(id, WaitCondition.WRITABLE))
    }

    /**
     * モードを変える。canonical → 非 canonical では、編集中の行を読める入力の後ろに移す（行の区切りと Ctrl+D の印は捨てる）。
     * 非 canonical → canonical では、たまった入力を確定した1つの塊として残す。読めるようになったら `(id, READABLE)` を知らせる
     */
    fun setMode(mode: TtyMode, sink: WakeSink) {
        val old = this.mode
        val wasReadable = readable
        if (old.canonical && !mode.canonical) {
            input.addAll(line)
            line.clear()
            lines.clear()
            resetLineState()
        } else if (!old.canonical && mode.canonical) {
            lines.clear()
            if (input.length > 0) lines.add(input.length)
        }
        this.mode = mode
        if (!wasReadable && readable) sink.wake(WaitKey(id, WaitCondition.READABLE))
        // 入る量はモードで変わる（canonical は確定の LF の1バイトを残す）ので、続きを入れ直す
        refill(sink)
    }

    /** 画面の大きさを変える。変わったら世代を1つ進めて `true`（待ち手は起こさない。待てる形の知らせは `Machine.resizeConsole` が入れる `tty-resize` のイベント。ADR 0427） */
    fun resize(size: TtySize): Boolean {
        if (size.columns == columns && size.rows == rows) return false
        columns = size.columns
        rows = size.rows
        sizeGeneration++
        return true
    }

    /** 写し（#82）。待ちの列（#609）は実行時だけなので写さない（写しでは空） */
    override fun copyForSnapshot(): KernelObject {
        val out = SnapshotWriter(64 + input.length + line.length + output.length + history.totalBytes)
        writeSnapshot(out)
        return readSnapshot(SnapshotReader(out.toByteArray()))
    }

    /**
     * 保存する値をすべて書く（#82、ADR 0082。`KERNEL` 節の `Tty`）。private の欄はここと [readSnapshot] でだけ触る。
     * 待ちの列（#609）は実行時だけなので書かない
     */
    fun writeSnapshot(out: SnapshotWriter) {
        out.i32(inputCapacity)
        out.i32(outputCapacity)
        out.i32(mode.bits)
        out.i32(columns)
        out.i32(rows)
        out.i64(sizeGeneration)
        out.i32(foregroundGroup)
        out.blob(input.toByteArray())
        val lineLengths = lines.toIntArray()
        out.count(lineLengths.size)
        for (n in lineLengths) out.i32(n)
        out.blob(line.toByteArray())
        out.blob(output.toByteArray())
        out.i32(lineStartColumn)
        out.i32(column)
        val historyLines = history.toList()
        out.count(historyLines.size)
        for (h in historyLines) out.blob(h)
        out.i32(historyCursor)
        val draft = historyDraft
        out.bool(draft != null)
        if (draft != null) out.blob(draft)
        out.u8(escState)
        out.i32(escLength)
        out.i32(outCodePoint)
        out.i32(outRemaining)
        out.i64(droppedInputBytes)
        out.i64(droppedEchoBytes)
    }

    override fun onLastClose(sink: WakeSink) {
        input.clear()
        lines.clear()
        line.clear()
        output.clear()
        history.clear()
        clearPending()
        resetLineState()
    }

    // ---- 待ちの列（#609） ----

    /**
     * 待ちの列の先頭から、入る間だけ入力に入れる。分けてよいかたまりは文字ずつ、分けてはいけないかたまりは全部入るときだけ入れる。
     * 入らなくても読める入力がない（待っても空かない）ときは、今までどおり処理して（あふれた分は捨てて）進む。
     * 列のバイトはシグナルとして扱わない（signals が有効なときはシグナルのバイトを列に積まない。切れていたときに積んだバイトはただのデータ）
     */
    private fun refill(sink: WakeSink) {
        if (pendingChunks.count == 0) return
        val wasReadable = readable
        outputAdded = false
        droppedInCall = 0
        val buf = ByteArray(MAX_CHAR_BYTES)
        while (pendingChunks.count > 0) {
            val v = pendingChunks.first
            if (v > 0) {
                val k = pendingCharLength(v)
                if (!fitsPendingChar(k) && readable) break
                pending.take(buf, 0, k)
                pendingChunks.consumeFirst(k)
                for (j in 0 until k) processByte(buf[j].toInt() and 0xFF)
            } else {
                val n = -v
                // 1バイトのキー（消去など）は、場所を使わないものを待たせない。それより長いかたまりは全部入る空きを待つ
                val fits = if (n == 1) fitsByte(pending[0].toInt() and 0xFF) else fitsWhole(n)
                if (!fits && readable) break
                val bytes = ByteArray(n)
                pending.take(bytes, 0, n)
                pendingChunks.removeFirst()
                for (x in bytes) processByte(x.toInt() and 0xFF)
            }
        }
        if (!wasReadable && readable) sink.wake(WaitKey(id, WaitCondition.READABLE))
        if (outputAdded) sink.outputPending(id)
        outputAdded = false
        droppedInCall = 0
    }

    /** [src] の [from] から [end] の手前までを待ちの列の後ろに積む。入りきらない分は捨てて数える（分けてよければ文字の境目まで積む） */
    private fun enqueue(src: ByteArray, from: Int, end: Int, splittable: Boolean) {
        val n = end - from
        if (n <= 0) return
        val room = PENDING_INPUT_BYTES - pending.length
        val take = when {
            n <= room -> n
            !splittable -> 0
            else -> {
                var t = 0
                var i = from
                while (i < end) {
                    val k = charLength(src, i, end)
                    if (t + k > room) break
                    t += k
                    i += k
                }
                t
            }
        }
        for (j in from until from + take) pending.add(src[j])
        if (take > 0) pendingChunks.add(if (splittable) take else -take)
        if (take < n) dropMany(n - take)
    }

    private fun clearPending() {
        pending.clear()
        pendingChunks.clear()
    }

    /** 待ちの列の先頭の1文字のバイト数（先頭のかたまり [chunk] バイトの中で数える） */
    private fun pendingCharLength(chunk: Int): Int {
        val n = utf8Length(pending[0].toInt() and 0xFF)
        if (n < 2) return 1
        var k = 1
        while (k < n && k < chunk && isContinuation(pending[k].toInt())) k++
        return k
    }

    private fun fitsPendingChar(k: Int): Boolean =
        if (k == 1) fitsByte(pending[0].toInt() and 0xFF) else charRoom() >= k + escSlack()

    /** [src] の [i] から始まる1文字のバイト数（[end] で途切れたら、そこまで。壊れた UTF-8 は1） */
    private fun charLength(src: ByteArray, i: Int, end: Int): Int {
        val n = utf8Length(src[i].toInt() and 0xFF)
        if (n < 2) return 1
        var k = 1
        while (k < n && i + k < end && isContinuation(src[i + k].toInt())) k++
        return k
    }

    private fun fitsChar(src: ByteArray, i: Int, k: Int): Boolean =
        if (k == 1) fitsByte(src[i].toInt() and 0xFF) else charRoom() >= k + escSlack()

    /** [n] バイトのかたまりが、どのバイトも捨てずに入るか（多めに見積もる。1バイトで行と入力は合わせて1バイトまでしか増えない） */
    private fun fitsWhole(n: Int): Boolean = charRoom() >= n + escSlack()

    /** 文字を入れられる残り（canonical は行に入れる文字の残り、非 canonical は読める入力の残り） */
    private fun charRoom(): Int =
        if (!mode.canonical) {
            inputCapacity - input.length
        } else {
            minOf(inputCapacity - 1 - input.length - line.length, MAX_LINE_BYTES - line.length)
        }

    /** canonical で ESC の次を待っているなら、その ESC が行に入る分の1 */
    private fun escSlack(): Int = if (mode.canonical && escState == ESC_START) 1 else 0

    /** 1バイト [raw] を今処理して、捨てずに入るか（[processByte] と同じ分かれ方で見る） */
    private fun fitsByte(raw: Int): Boolean {
        val b = if (raw == CR && mode.crToNl) LF else raw
        if (!mode.canonical) return input.length < inputCapacity
        return when (escState) {
            ESC_START -> when (b) {
                LEFT_BRACKET, LETTER_O -> true
                else -> charRoom() >= 1 + (if (usesRoom(b)) 1 else 0)
            }
            // シーケンスの途中で終わりのバイトでも続きのバイトでもないものが来ると、シーケンスをやめて [canonicalInput] で扱う。
            // ESC もそのまま行に入る（新しいシーケンスは始まらない）ので、場所を使う
            ESC_CSI -> if (b in 0x20..0x7E) true else fitsAfterAbort(b)
            ESC_SS3 -> if (b in 0x40..0x7E) true else fitsAfterAbort(b)
            else -> fitsPlain(b)
        }
    }

    /** エスケープシーケンスをやめた直後の1バイトが（[canonicalInput] で普通に扱われて）捨てずに入るか。ESC は行に入るので場所を使う */
    private fun fitsAfterAbort(b: Int): Boolean = if (b == ESC) charRoom() >= 1 else fitsPlain(b)

    /** エスケープシーケンスの外の1バイトが、canonical で捨てずに入るか */
    private fun fitsPlain(b: Int): Boolean = when {
        b == ESC -> true
        b == LF -> line.length > 0 || input.length < inputCapacity
        usesRoom(b) -> charRoom() >= 1
        else -> true
    }

    /** canonical で、行に入って場所を使うバイトか（LF・消去・Ctrl+D・ESC は使わない） */
    private fun usesRoom(b: Int): Boolean = b != LF && b != DEL && b != BS && b != CTRL_U && b != CTRL_W && b != CTRL_D && b != ESC

    private fun containsSignal(src: ByteArray, from: Int, end: Int): Boolean {
        for (i in from until end) {
            val b = src[i].toInt() and 0xFF
            if (b == CTRL_C || b == CTRL_BACKSLASH) return true
        }
        return false
    }

    // ---- 入力 ----

    /** シグナルを除く1バイトを、モードに従って処理する（入らなければ捨てて数える） */
    private fun processByte(raw: Int) {
        val b = if (raw == CR && mode.crToNl) LF else raw
        if (mode.canonical) {
            if (!escapeInput(b)) canonicalInput(b)
        } else {
            rawInput(b)
        }
    }

    private fun canonicalInput(b: Int) {
        when (b) {
            LF -> {
                // 行に文字があれば、確定の1バイトはいつも残してある
                if (line.length == 0 && input.length + 1 > inputCapacity) {
                    drop()
                    return
                }
                val n = line.length + 1
                if (mode.echo) history.add(line.toByteArray())
                resetLineState()
                input.addAll(line)
                input.add(LF.toByte())
                line.clear()
                lines.add(n)
                echoChar(LF)
            }
            DEL, BS -> {
                if (line.length == 0) return
                eraseTo(charStartBefore(line.length))
            }
            CTRL_U -> eraseTo(0)
            CTRL_W -> {
                var end = line.length
                while (end > 0 && isBlank(line[end - 1].toInt())) end--
                while (end > 0 && !isBlank(line[end - 1].toInt())) end--
                eraseTo(end)
            }
            CTRL_D -> {
                if (line.length == 0) {
                    if (lines.count == 0 || lines.last != 0) lines.add(0)
                } else {
                    val n = line.length
                    input.addAll(line)
                    line.clear()
                    lines.add(n)
                    resetLineState()
                }
            }
            else -> {
                if (input.length + line.length + 1 > inputCapacity - 1 || line.length + 1 > MAX_LINE_BYTES) {
                    drop()
                    return
                }
                if (line.length == 0) lineStartColumn = column
                line.add(b.toByte())
                echoChar(b)
            }
        }
    }

    /**
     * canonical の入力のエスケープシーケンス（#96）。使ったら `true`、[canonicalInput] で普通に扱うなら `false`。
     *
     * - `ESC [` … 終わりのバイト（0x40〜0x7E）: `A` は履歴の前、`B` は履歴の次。ほかは読み捨てる。パラメーター（修飾キー）は見ない
     * - `ESC O` ＋1バイト: 同じ（`A`・`B` だけを使う）
     * - ESC の後が `[`・`O` でなければ、ESC を行に入れて、そのバイトは普通に扱う（Alt+キー）
     * - 途中に制御文字が来たら、シーケンスをやめて、そのバイトは普通に扱う
     */
    private fun escapeInput(b: Int): Boolean {
        when (escState) {
            ESC_NONE -> {
                if (b != ESC) return false
                escState = ESC_START
                return true
            }
            ESC_START -> {
                escState = ESC_NONE
                return when (b) {
                    LEFT_BRACKET -> {
                        escState = ESC_CSI
                        escLength = 0
                        true
                    }
                    LETTER_O -> {
                        escState = ESC_SS3
                        true
                    }
                    else -> {
                        canonicalInput(ESC)
                        escapeInput(b)
                    }
                }
            }
            ESC_CSI -> return when (b) {
                in 0x20..0x3F -> {
                    if (++escLength > MAX_CSI_PARAM_BYTES) escState = ESC_NONE
                    true
                }
                in 0x40..0x7E -> {
                    escState = ESC_NONE
                    escapeFinal(b)
                    true
                }
                else -> {
                    escState = ESC_NONE
                    false
                }
            }
            else -> { // ESC_SS3
                escState = ESC_NONE
                if (b !in 0x40..0x7E) return false
                escapeFinal(b)
                return true
            }
        }
    }

    private fun escapeFinal(b: Int) {
        when (b) {
            LETTER_A -> historyPrevious()
            LETTER_B -> historyNext()
        }
    }

    /** 1つ前（古いほう）の履歴を呼び戻す。エコーしていなければ何もしない */
    private fun historyPrevious() {
        if (!mode.echo || history.count == 0) return
        val next = if (historyCursor < 0) history.count - 1 else historyCursor - 1
        if (next < 0) {
            echoBytes(BEL)
            return
        }
        val bytes = history[next]
        if (!canReplaceLine(bytes.size)) return
        if (historyCursor < 0) historyDraft = line.toByteArray()
        replaceLine(bytes)
        historyCursor = next
    }

    /** 1つ後（新しいほう）の履歴を呼び戻す。いちばん新しい履歴の次は、呼び戻す前の行に戻る */
    private fun historyNext() {
        if (!mode.echo || historyCursor < 0) return
        val next = historyCursor + 1
        val back = next >= history.count
        val bytes = if (back) historyDraft ?: EMPTY else history[next]
        if (!canReplaceLine(bytes.size)) return
        replaceLine(bytes)
        if (back) {
            historyCursor = -1
            historyDraft = null
        } else {
            historyCursor = next
        }
    }

    /**
     * 編集中の行を、[size] バイトの行に置き換えてよいか。入力の上限に入らなければ BEL を鳴らして `false`。
     *
     * 呼び戻しは、数バイトのキーで行の長さの何倍もの消去とエコーを作れる。そのため、配っていない出力が空（配る側が追いついていれば
     * いつも動く）か、消去とエコーが必ず収まる空きがあるときだけ許す（#1270）。空きがなければ何もせず `false`（BEL も鳴らさない）
     */
    private fun canReplaceLine(size: Int): Boolean {
        if (input.length + size > inputCapacity - 1 || size > MAX_LINE_BYTES) {
            echoBytes(BEL)
            return false
        }
        if (output.length == 0) return true
        val room = outputCapacity + ECHO_SLACK_BYTES - output.length
        return ERASE_ECHO_MAX_PER_BYTE * line.length + ECHO_MAX_PER_BYTE * size <= room
    }

    /** 編集中の行を [bytes] に置き換える（消してからエコーする）。[canReplaceLine] が `true` のときに呼ぶ */
    private fun replaceLine(bytes: ByteArray) {
        eraseTo(0)
        for (x in bytes) {
            if (line.length == 0) lineStartColumn = column
            line.add(x)
            echoChar(x.toInt() and 0xFF)
        }
    }

    /** 行ごとの状態（履歴の呼び戻し・エスケープシーケンスの読み途中・桁の覚え）を戻す */
    private fun resetLineState() {
        columnMarks = null
        columnKnown = 0
        historyCursor = -1
        historyDraft = null
        escState = ESC_NONE
        escLength = 0
    }

    private fun rawInput(b: Int) {
        if (input.length + 1 > inputCapacity) {
            drop()
            return
        }
        input.add(b.toByte())
        echoChar(b)
    }

    /** あふれた1バイトを捨てる。エコーするなら BEL を鳴らす */
    private fun drop() {
        droppedInCall++
        droppedInputBytes++
        if (mode.echo) echoBytes(BEL)
    }

    /** あふれた [n] バイトをまとめて捨てる。エコーするなら BEL を1回鳴らす */
    private fun dropMany(n: Int) {
        droppedInCall += n
        droppedInputBytes += n
        if (mode.echo) echoBytes(BEL)
    }

    /**
     * 編集中の行の [i] から始まる1文字の（バイト数、表示のセル数）。行の終わりで途切れた UTF-8 は、残り全部で幅 0。
     * 壊れた UTF-8 は1バイトで幅 1。タブの幅は桁によるので、ここでは -1 を返す
     */
    private fun charAt(i: Int): Pair<Int, Int> {
        lineCharsExamined++
        val end = line.length
        val b = line[i].toInt() and 0xFF
        if (b < 0x80) {
            return when {
                b == TAB -> 1 to -1
                b < 0x20 || b == DEL -> 1 to 2 // ^X
                else -> 1 to 1
            }
        }
        val n = utf8Length(b)
        if (n < 2) return 1 to 1
        var cp = b and (0xFF shr (n + 1))
        for (k in 1 until n) {
            if (i + k >= end) return (end - i) to 0
            val c = line[i + k].toInt() and 0xFF
            if (!isContinuation(c)) return 1 to 1
            cp = (cp shl 6) or (c and 0x3F)
        }
        return n to CharWidth.of(cp)
    }

    /** 編集中の行の [end]（文字の境目）の直前の文字の始まり。前から [charAt] で区切るのと同じ分け方を、後ろから求める */
    private fun charStartBefore(end: Int): Int {
        var start = end - 1
        // 1文字は最大 MAX_CHAR_BYTES バイト。壊れた入力で続きのバイトが並んでいても、それより前は見ない
        while (start > 0 && end - start < MAX_CHAR_BYTES && isContinuation(line[start].toInt())) start--
        // start の文字が end の手前まで届かなければ、end - 1 は 1 バイトで数える、はぐれた続きのバイト
        return if (start + charAt(start).first >= end) start else end - 1
    }

    /**
     * 編集中の行の [pos] バイト目（タブの始まり）の桁を [TAB_WIDTH] で割った余り。前に数えた所（[columnMarks]）から先だけを数えるので、
     * 仕事は、前に数えた後で行に足した分と、短くなった端の数バイトに比例する（#1270）
     */
    private fun columnBefore(pos: Int): Int {
        var marks = columnMarks ?: ByteArray(INITIAL_COLUMN_MARKS)
        if (marks.size <= pos) marks = marks.copyOf(maxOf(pos + 1, marks.size * 2))
        columnMarks = marks
        // 文字の区切りは後ろの MAX_CHAR_BYTES - 1 バイトまで見て決まるので、行が短くなっていたら、端のその分は数え直す
        var i = minOf(columnKnown, line.stableLength - (MAX_CHAR_BYTES - 1)).coerceAtLeast(0)
        while (i > 0 && marks[i] == NO_COLUMN) i--
        if (i == 0) marks[0] = Math.floorMod(lineStartColumn, TAB_WIDTH).toByte()
        while (i < pos) {
            val (bytes, width) = charAt(i)
            // 幅が負（タブ）なら、次はタブ位置
            val next = if (width < 0) 0 else (marks[i] + width) % TAB_WIDTH
            marks.fill(NO_COLUMN, i + 1, i + bytes)
            i += bytes
            marks[i] = next.toByte()
        }
        columnKnown = i
        line.markStable()
        return marks[pos].toInt()
    }

    /**
     * 編集中の行を [target] バイト（文字の境目）まで、後ろから1文字ずつ消す。エコーするなら、表示の幅の分だけ消す。
     * 行の長さによらず、消す分だけを見る（タブの幅は、覚えた桁から数える。#1270）
     */
    private fun eraseTo(target: Int) {
        if (target >= line.length) return
        if (mode.echo) {
            var end = line.length
            while (end > target) {
                val start = charStartBefore(end)
                if (line[start].toInt() == TAB) {
                    repeat(TAB_WIDTH - columnBefore(start)) { echoBytes(BS) }
                } else {
                    val cells = charAt(start).second
                    repeat(cells) { echoBytes(BS) }
                    repeat(cells) { echoBytes(SPACE) }
                    repeat(cells) { echoBytes(BS) }
                }
                end = start
            }
        }
        line.dropLast(line.length - target)
    }

    // ---- 出力 ----

    /** エコーを積む（[TtyMode.echo] のときだけ）。LF・タブと普通の文字はそのまま、ほかの制御文字は `^X` */
    private fun echoChar(b: Int) {
        if (!mode.echo) return
        if (b == LF || b == TAB || (b >= 0x20 && b != DEL)) {
            echoBytes(b)
        } else {
            echoBytes(CARET)
            echoBytes(b xor 0x40)
        }
    }

    /** エコーの1バイトを、出力の上限を [ECHO_SLACK_BYTES] まで超えて積む。それも超えたら捨てて数える */
    private fun echoBytes(b: Int) {
        val need = if (b == LF && mode.nlToCrNl) 2 else 1
        if (output.length + need > outputCapacity + ECHO_SLACK_BYTES) {
            droppedEchoBytes += need
            return
        }
        emit(b)
    }

    /** 出力に1バイト積む（`nlToCrNl` なら LF を CR LF に）。空きは呼び出し側が確かめる */
    private fun emit(b: Int) {
        if (b == LF && mode.nlToCrNl) put(CR)
        put(b)
    }

    private fun put(b: Int) {
        output.add(b.toByte())
        outputAdded = true
        trackColumn(b)
    }

    /** 出力した1バイトで、今の桁を進める */
    private fun trackColumn(b: Int) {
        if (outRemaining > 0 && isContinuation(b)) {
            outCodePoint = (outCodePoint shl 6) or (b and 0x3F)
            outRemaining--
            if (outRemaining == 0) column += CharWidth.of(outCodePoint)
            return
        }
        outRemaining = 0
        if (b < 0x80) {
            when {
                b == CR -> column = 0
                b == BS -> if (column > 0) column--
                b == TAB -> column = (column / TAB_WIDTH + 1) * TAB_WIDTH
                b < 0x20 || b == DEL -> Unit // LF（CR なし）と制御文字は桁を変えない
                else -> column++
            }
            return
        }
        val n = utf8Length(b)
        if (n < 2) {
            column++
            return
        }
        outCodePoint = b and (0xFF shr (n + 1))
        outRemaining = n - 1
    }

    internal companion object {
        /** 1行の上限（バイト。仮の値。確定は #251） */
        const val MAX_LINE_BYTES: Int = 4095

        /** エコーが出力の上限を超えて積める量（バイト。仮の値。確定は #251） */
        const val ECHO_SLACK_BYTES: Int = 1024

        /**
         * カーネルの文言が、エコーの分も超えて積める量（バイト。#1296。仮の値。確定は #251）。プロセスの出力とエコーは使えないので、
         * それらがいっぱいでも文言が入る。小さくするときは、前の保存を読めるように [readSnapshot] の上限を今の値のまま残す
         */
        const val KERNEL_SLACK_BYTES: Int = 2048

        /** 配っていない出力の、余白を含めた上限（バイト） */
        private fun outputLimit(capacity: Int): Int = capacity + ECHO_SLACK_BYTES + KERNEL_SLACK_BYTES

        /**
         * 入りきらなかった入力の待ちの列の上限（バイト。#609）。入力がいっぱいでも1回の貼り付けを欠けずに受けられるよう、
         * 貼り付けの上限 [KeyboardText.MAX_PASTE_BYTES] に合わせる（2つがずれると #609 と同じく黙って欠ける。仮の値。確定は #251）
         */
        const val PENDING_INPUT_BYTES: Int = KeyboardText.MAX_PASTE_BYTES

        /** UTF-8 の1文字の最大のバイト数 */
        private const val MAX_CHAR_BYTES = 4

        /** 画面の大きさの既定（仮の値。画面のデバイスがつながったら `ScreenDevice` が入れる。#65） */
        const val DEFAULT_COLUMNS: Int = 80
        const val DEFAULT_ROWS: Int = 25

        const val TAB_WIDTH: Int = 8

        /** [columnMarks] の、文字の境目でない位置の印 */
        private const val NO_COLUMN: Byte = -1

        /** [columnMarks] の最初の大きさ（仮の値） */
        private const val INITIAL_COLUMN_MARKS = 64

        /** 行の1バイトを消すエコーの最大のバイト数（タブの BS。全角・`^X` は 1 バイトあたりこれより少ない） */
        private const val ERASE_ECHO_MAX_PER_BYTE = TAB_WIDTH

        /** 行の1バイトのエコーの最大のバイト数（`^X`） */
        private const val ECHO_MAX_PER_BYTE = 2

        /** 履歴の上限（行の数とバイト数。仮の値。確定は #251） */
        const val HISTORY_MAX_ENTRIES: Int = 32
        const val HISTORY_MAX_BYTES: Int = 4096

        /** CSI のパラメーターの長さの上限（超えたらシーケンスをやめる） */
        private const val MAX_CSI_PARAM_BYTES = 16

        /** 保存データから読む [Tty] の、入力・出力の上限の上限（壊れたデータで大きな配列を確保しない） */
        const val MAX_SNAPSHOT_CAPACITY: Int = 1 shl 20

        /** [writeSnapshot] で書いたものを読む（#82）。値が合わなければ [SnapshotFormatException] */
        @Throws(SnapshotFormatException::class)
        fun readSnapshot(input: SnapshotReader): Tty {
            val inCap = input.i32()
            val outCap = input.i32()
            if (inCap !in 2..MAX_SNAPSHOT_CAPACITY || outCap !in 2..MAX_SNAPSHOT_CAPACITY) throw SnapshotFormatException("TTY の上限が不正（$inCap, $outCap）")
            val tty = Tty(inCap, outCap)
            val modeBits = input.i32()
            if (modeBits and TtyMode.ALL.inv() != 0) throw SnapshotFormatException("TTY のモードが不正（$modeBits）")
            tty.mode = TtyMode(modeBits)
            val cols = input.i32()
            val rows = input.i32()
            if (cols < 1 || rows < 1) throw SnapshotFormatException("TTY の大きさが不正（$cols x $rows）")
            tty.columns = cols
            tty.rows = rows
            tty.sizeGeneration = input.i64()
            val fg = input.i32()
            if (fg < 0) throw SnapshotFormatException("TTY の前景のグループが負")
            tty.foregroundGroup = fg
            val inBytes = input.blob(inCap)
            val lineCount = input.count(inCap + 1, 4)
            val lineLengths = IntArray(lineCount) { input.i32() }
            val editing = input.blob(inCap)
            if (inBytes.size + editing.size > inCap) throw SnapshotFormatException("TTY の入力が上限を超える")
            if (lineLengths.any { it < 0 } || (lineCount > 0 && lineLengths.sumOf { it.toLong() } != inBytes.size.toLong())) {
                throw SnapshotFormatException("TTY の行の区切りが入力と合わない")
            }
            val outBytes = input.blob(outputLimit(outCap))
            tty.input.replaceWith(inBytes)
            tty.lines.replaceWith(lineLengths)
            tty.line.replaceWith(editing)
            tty.output.replaceWith(outBytes)
            tty.lineStartColumn = input.i32()
            tty.column = input.i32()
            val historyCount = input.count(HISTORY_MAX_ENTRIES, 4)
            val historyLines = List(historyCount) { input.blob(HISTORY_MAX_BYTES) }
            try {
                tty.history.replaceWith(historyLines)
            } catch (e: IllegalArgumentException) {
                throw SnapshotFormatException("TTY の履歴が不正", e)
            }
            val cursor = input.i32()
            if (cursor < -1 || cursor >= historyCount) throw SnapshotFormatException("TTY の履歴の位置が不正（$cursor）")
            tty.historyCursor = cursor
            tty.historyDraft = if (input.bool()) input.blob(inCap) else null
            val esc = input.u8()
            if (esc !in ESC_NONE..ESC_SS3) throw SnapshotFormatException("TTY のエスケープの状態が不正（$esc）")
            tty.escState = esc
            tty.escLength = input.i32()
            tty.outCodePoint = input.i32()
            tty.outRemaining = input.i32()
            if (tty.escLength < 0 || tty.outRemaining !in 0..3) throw SnapshotFormatException("TTY の途中の状態が不正")
            tty.droppedInputBytes = input.i64()
            tty.droppedEchoBytes = input.i64()
            return tty
        }

        private const val ESC_NONE = 0
        private const val ESC_START = 1
        private const val ESC_CSI = 2
        private const val ESC_SS3 = 3

        private val EMPTY = ByteArray(0)

        private const val CTRL_C = 0x03
        private const val CTRL_D = 0x04
        private const val BEL = 0x07
        private const val BS = 0x08
        private const val TAB = 0x09
        private const val LF = 0x0A
        private const val CR = 0x0D
        private const val CTRL_U = 0x15
        private const val CTRL_W = 0x17
        private const val ESC = 0x1B
        private const val CTRL_BACKSLASH = 0x1C
        private const val SPACE = 0x20
        private const val LETTER_A = 0x41
        private const val LETTER_B = 0x42
        private const val LETTER_O = 0x4F
        private const val LEFT_BRACKET = 0x5B
        private const val CARET = 0x5E
        private const val DEL = 0x7F

        private fun isBlank(b: Int): Boolean = (b and 0xFF) == SPACE || (b and 0xFF) == TAB

        /** UTF-8 の続きのバイトか */
        private fun isContinuation(b: Int): Boolean = (b and 0xC0) == 0x80

        /** UTF-8 の先頭のバイトから、その文字のバイト数（2〜4）。先頭でなければ 0 */
        private fun utf8Length(b: Int): Int = when {
            b and 0xE0 == 0xC0 -> 2
            b and 0xF0 == 0xE0 -> 3
            b and 0xF8 == 0xF0 -> 4
            else -> 0
        }
    }
}
