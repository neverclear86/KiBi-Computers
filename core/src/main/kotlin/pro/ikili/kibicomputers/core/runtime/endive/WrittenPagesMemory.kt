package pro.ikili.kibicomputers.core.runtime.endive

import pro.ikili.kibicomputers.core.runtime.WasmTableBudget
import run.endive.runtime.ConstantEvaluators
import run.endive.runtime.Instance
import run.endive.runtime.WasmRuntimeException
import run.endive.wasm.UninstantiableException
import run.endive.wasm.WasmEngineException
import run.endive.wasm.types.ActiveDataSegment
import run.endive.wasm.types.DataSegment
import run.endive.wasm.types.MemoryLimits
import run.endive.wasm.types.PassiveDataSegment
import java.nio.BufferOverflowException
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ReadOnlyBufferException
import java.util.function.IntFunction
import java.util.function.Supplier
import run.endive.runtime.Memory as EndiveMemory

/**
 * 初期データの 4 KiB の区画と、初めて書き込んだ 4 KiB の区画の数で RAM を数える、共有しない線形メモリ（#407・#1265。#370 で決定）。
 *
 * [LazyMemory] と同じく、区画の表を引いて読み書きし、読み取り専用の区画への書き込みの例外で差し替える
 * （読み書きの速い道に分岐を足さない）。違いは、区画が 4 KiB であることと、区画が3種類あること。
 *
 * - ゼロの区画: すべてのメモリで共有する読み取り専用の 4 KiB（[ZERO_CHUNK]）。確保しない。
 * - ROM の区画（初期データ）: インスタンスを作るとき（能動データセグメント）に書いた中身。読み取り専用。作る前に [budget] で 4 KiB を
 *   数え（#1265。#370 の「数えない」を改めた）、断られたら [MemoryLimitFailure]（インスタンスを作れない）。
 * - 書き換えた区画: 初めて書いたときに確保する。ゼロの区画だったなら [budget] で 4 KiB を数え、断られたら [RamExhausted] で
 *   トラップにする。ROM の区画だったなら中身を写し、数えた分を引き継ぐ（[romChunks] から [writtenChunks] に移す。使用量は変わらない）。
 *
 * 数えた分は、インスタンスを閉じるまで返さない（解放しても減らない。使った量の最高値になる）。閉じたら [releaseAll] でまとめて返す。
 *
 * `memory.grow` は、増やした大きさを RAM として数えず、アドレス空間の上限（[maximumPages]）だけを見る。
 * ただし、増やした所の最初と最後の 4 KiB だけは grow のときに数える（アロケーターが増やした直後に書く所。#370 の PoC。Lua などが使う Zig の libc の malloc（BrkAllocator）は、区画の先頭に頭を、free のときに区画の最後に空きリストの次を書く）。
 * 数えられなければ grow を -1 にして [onGrowRefused] を呼ぶ（アロケーターは NULL を返して優しく失敗できる）。
 *
 * 区画の表は `pages()` に合わせて伸ばす（上限の分を先に作らない）。共有メモリ（threads）には使わない。
 *
 * 区画の表そのもの（#753）: 1 ページあたり [TABLE_BYTES_PER_PAGE] を、作るとき（最初のページ数の分）・`memory.grow`（増やした分。端の区画と
 * 1 回で数える）・[restorePages]（増やした分）に [budget] で数える。数えた分は [tableBytes] に持ち、[releaseAll] で区画の分と一緒に返す。
 * 最初の分を数えられなければ、作らずに [PageTableRefused] を投げる。数えた後に表の確保が失敗したら（[OutOfMemoryError] など）、数えた分を
 * 返してから同じ例外を投げ直す（#946。`tableFactory` はその失敗をテストで差し込む口で、ふつうは渡さない）。宣言しただけの大きさの区画（4 KiB）は今までどおり数えない
 * （表は区画の 1/512 なので、小さい RAM でも起動を妨げない）。数えないもの: [parked]（保存の待機点で作るので断れない。保存できるのは p1 だけ）と、
 * grow のときに古い表と新しい表が一瞬並ぶ分（一時的なもの）
 *
 * 数えた後の確保の失敗（#1015）: `memory.grow`（表・端の区画・[parked] の伸長）、初めて書いた区画（`commit`）、[commitRange] も、
 * 数えた後の確保が失敗したら（[OutOfMemoryError] など）、まだ使っていない数えた分を [budget] に返してから同じ例外を投げ直す（包まない）。
 * 数える順番（数えてから確保）は変えない。勘定（[writtenChunks]・[tableBytes]）は確保がすべて済んでから足すので、失敗しても表と勘定は
 * 食い違わない。[commitRange] が途中で落ちたら、表に入れ終えた区画だけを数えに入れ、残りを返す（入れた区画は書ける区画のまま残る）。
 * [initialize] が途中で落ちたとき（後のセグメントが範囲外、RAM が足りない、など）も、表に入れていない数えた分を返す（#1265。
 * import したメモリの [releaseAll] は、作り手のインスタンスが閉じるまで来ないため）。中身は、ゼロと ROM の区画に書いた分は
 * 表に入れずに捨てるが、書き換えた区画（[parked] を含む）には直に書くので、落ちる前の分が残る（#1265 の前からの振る舞い。#1348）。
 * `chunkFactory` は数えた後の区画の確保の失敗をテストで差し込む口で、ふつうは渡さない（`tableFactory` は grow の表と [parked] の伸長にも使う）
 *
 * 変わった区画の追跡（#83、ADR 0083）: [parkWritten] は、書き換えた区画を同じ配列を指す読み取り専用の見え方に差し替え、
 * 元の書ける区画を [parked] に置く。次に書いたときの例外で [parked] から戻す（数え直さない・写さない）。なので
 * 「書ける区画 = 最後の [parkWritten] から変わった区画」「[parked] にある区画 = その時と同じ区画」になる。
 */
internal class WrittenPagesMemory(
    private val limits: MemoryLimits,
    private val budget: WasmTableBudget?,
    private val tableFactory: IntFunction<Array<ByteBuffer?>>? = null,
    private val chunkFactory: Supplier<ByteBuffer>? = null,
    private val onGrowRefused: Runnable? = null,
) : EndiveMemory {
    init {
        require(!limits.shared()) { "共有メモリには使わない" }
    }

    private val maxPages: Int = minOf(limits.maximumPages(), EndiveMemory.RUNTIME_MAX_PAGES)

    /** RAM として数えた区画の表のバイト数（#753。[countedBytes] には入れない） */
    @Volatile
    var tableBytes: Long = 0
        private set

    /** 4 KiB の区画の表。範囲内でまだ書いていない区画は [ZERO_CHUNK]、範囲外は表の外 */
    @Volatile
    private var chunks: Array<ByteBuffer?>

    init {
        // 先に数え、断られたら何も確保しない（#753）。数えた後の表の確保が失敗したら、数えた分を返してから同じ例外を
        // 投げ直す（#946。作り途中なので releaseAll は使わない）。tableBytes には確保できてから入れる
        val pages = limits.initialPages()
        val initialTable = tableBytesOf(pages)
        val reserved = budget != null && initialTable > 0
        if (reserved && !budget!!.tryReserveBytes(initialTable)) throw PageTableRefused(pages)
        chunks = try {
            val size = pages * CHUNKS_PER_PAGE
            tableFactory?.apply(size)?.also { java.util.Arrays.fill(it, ZERO_CHUNK) } ?: Array(size) { ZERO_CHUNK }
        } catch (t: Throwable) {
            if (reserved) budget!!.releaseBytes(initialTable)
            throw t
        }
        if (reserved) tableBytes = initialTable
        // ここより後のプロパティの初期化子で確保をしない（数えた分を返せない窓になる）
    }

    /** 今の大きさ（64 KiB のページ数） */
    @Volatile
    private var nPages: Int = limits.initialPages()

    /** 書き換えた 4 KiB の区画の数（保存に書く区画と同じ） */
    @Volatile
    var writtenChunks: Int = 0
        private set

    /** RAM として数えた区画のバイト数（ROM の区画と書き換えた区画の数 × 4 KiB） */
    val countedBytes: Long get() = (romChunks.toLong() + writtenChunks) * CHUNK_SIZE

    /** ROM の区画（データセグメントで書いた 4 KiB）のうち、まだ書き換えていないものの数。RAM として数えている（#1265） */
    @Volatile
    var romChunks: Int = 0
        private set

    /** 閉じた（[releaseAll] した）。以後は数えない */
    private var released = false

    /** インスタンスを作っている途中に、データセグメントを書き込む先（作り終えたら読み取り専用にする） */
    private var romWriting: HashMap<Int, ByteBuffer>? = null

    /** [romWriting] の区画のうち、[budget] で数えて、まだ表に入れていないもの（[romChunks] に入っていないもの）の数 */
    private var romReserved = 0

    private var dataSegments: Array<DataSegment>? = null

    /**
     * [parkWritten] で読み取り専用の見え方に差し替えた、書き換えた区画の元のバッファ（区画の表と同じ長さ。初めて [parkWritten] したときに作る）。
     * ここにある区画は数えたまま（[writtenChunks] に入っている）
     */
    private var parked: Array<ByteBuffer?>? = null

    override fun pages(): Int = nPages

    @Synchronized
    override fun grow(size: Int): Int {
        val prev = nPages
        val next = prev + size
        if (next > maximumPages() || next < prev) return -1
        if (size == 0) return prev
        // 増やした所の最初と最後の 4 KiB は、先に数えて確保する（アロケーターは増やした直後にそこへ管理の情報を書く）。
        // 数えられなければ増やさない（-1。アロケーターは NULL を返せる。トラップより優しい失敗）
        val headChunk = prev * CHUNKS_PER_PAGE
        val tailChunk = next * CHUNKS_PER_PAGE - 1
        val edges = if (headChunk == tailChunk) 1 else 2
        // 区画の表の増えた分も、端の区画と 1 回で数える（片方だけ数えた状態を作らない。#753）
        val growTable = tableBytesOf(size)
        val counting = !released && budget != null
        if (counting && !budget!!.tryReserveBytes(edges.toLong() * CHUNK_SIZE + growTable)) {
            onGrowRefused?.run()
            return -1
        }
        // 数えた後の確保（表・端の区画・parked の伸長）は、差し替える前にすべてローカルで行う。失敗したら数えた分を返して
        // 同じ例外を投げ直す（#1015。勘定にも表にも触っていないので、grow の前のまま）
        val old = chunks
        val fresh = try {
            newTable(next * CHUNKS_PER_PAGE).also {
                System.arraycopy(old, 0, it, 0, old.size)
                java.util.Arrays.fill(it, old.size, it.size, ZERO_CHUNK)
                it[headChunk] = countedChunk()
                it[tailChunk] = countedChunk()
            }
        } catch (t: Throwable) {
            if (counting) budget!!.releaseBytes(edges.toLong() * CHUNK_SIZE + growTable)
            throw t
        }
        val newParked = try {
            grownParked(fresh.size)
        } catch (t: Throwable) {
            if (counting) budget!!.releaseBytes(edges.toLong() * CHUNK_SIZE + growTable)
            throw t
        }
        // ここから先は確保をしない
        if (!released) writtenChunks += edges
        if (counting) tableBytes += growTable
        parked = newParked
        chunks = fresh
        nPages = next
        return prev
    }

    override fun initialPages(): Int = limits.initialPages()

    override fun maximumPages(): Int = maxPages

    override fun shared(): Boolean = false

    @Suppress("OVERRIDE_DEPRECATION")
    override fun lock(address: Int): Any = this

    @Suppress("OVERRIDE_DEPRECATION")
    override fun waitOn(address: Int, expected: Int, timeout: Long): Int = throw WasmEngineException("Attempt to wait on a non-shared memory, not supported.")

    @Suppress("OVERRIDE_DEPRECATION")
    override fun waitOn(address: Int, expected: Long, timeout: Long): Int = throw WasmEngineException("Attempt to wait on a non-shared memory, not supported.")

    @Suppress("OVERRIDE_DEPRECATION")
    override fun notify(address: Int, maxThreads: Int): Int = 0

    override fun initialize(instance: Instance, dataSegments: Array<DataSegment>?) = initialize(instance, dataSegments, 0)

    override fun initialize(instance: Instance, dataSegments: Array<DataSegment>?, memoryIndex: Int) {
        this.dataSegments = dataSegments
        if (dataSegments == null) return
        // import したメモリでは、データを持つ 2 つ目以降のインスタンスからも呼ばれる（#1265。数は足していく）
        val rom = HashMap<Int, ByteBuffer>()
        romWriting = rom
        try {
            for (s in dataSegments) {
                when (s) {
                    is ActiveDataSegment -> {
                        if (s.index() != memoryIndex.toLong()) continue
                        val data = s.bytes()
                        val offset = ConstantEvaluators.computeConstantValue(instance, s.offsetInstructions())[0].toInt()
                        checkBounds(offset, data.size, sizeInBytes()) { UninstantiableException(it) }
                        write(offset, data, 0, data.size)
                    }
                    is PassiveDataSegment -> Unit
                    else -> throw WasmEngineException("Data segment should be active or passive: $s")
                }
            }
            // 書いた区画を読み取り専用にして表に入れる。1 つ入れるごとに数を移す（途中で落ちたら、残りだけを返す）
            val table = chunks
            for ((index, buf) in rom) {
                val view = readOnlyView(buf)
                val added = table[index] === ZERO_CHUNK
                table[index] = view
                if (added) {
                    romChunks++
                    if (romReserved > 0) romReserved--
                }
            }
        } finally {
            romWriting = null
            val rest = romReserved
            romReserved = 0
            if (rest > 0) budget!!.releaseBytes(rest.toLong() * CHUNK_SIZE)
        }
    }

    override fun initPassiveSegment(segmentId: Int, dest: Int, offset: Int, size: Int) {
        write(dest, dataSegments!![segmentId].bytes(), offset, size)
    }

    override fun drop(segment: Int) {
        dataSegments!![segment] = PassiveDataSegment.EMPTY
    }

    private fun sizeInBytes(): Int = EndiveMemory.PAGE_SIZE * nPages

    /** [index] の区画を書き込めるようにして返す。範囲外なら範囲外の例外 */
    private fun writableChunk(index: Int, addr: Int, size: Int): ByteBuffer {
        val table = chunks
        val chunk = if (index in table.indices) table[index] else null
        if (chunk == null) throw outOfBounds(addr, size)
        if (!chunk.isReadOnly) return chunk
        return commit(index)
    }

    @Synchronized
    private fun commit(index: Int): ByteBuffer {
        val table = chunks
        val chunk = table.getOrNull(index) ?: throw outOfBounds(index shl CHUNK_SHIFT, 1)
        if (!chunk.isReadOnly) return chunk
        // 全体保存の後に初めて書く区画: 数えずに元のバッファへ戻す（中身は同じ配列）
        unpark(index)?.let { return it }
        // ゼロの区画だけを数える。ROM の区画は、作るときに数えてある（#1265）
        val isRom = chunk !== ZERO_CHUNK
        val reserved = !isRom && !released && budget != null
        val rom = romWriting
        if (rom != null) {
            // インスタンスを作っている途中（データセグメント）: ROM の区画に書く。前のインスタンスが書いた ROM の区画
            // （メモリを import したとき）なら、中身を写してから書く（#1265。写さないと前のデータが消える）
            rom[index]?.let { return it }
            if (reserved && !budget!!.tryReserveBytes(CHUNK_SIZE.toLong())) {
                throw MemoryLimitFailure("初期データの 4 KiB の区画（アドレス ${(index shl CHUNK_SHIFT).toUInt()}）を確保できない（RAM が足りない）")
            }
            if (reserved) romReserved++
            return newChunk().also {
                if (isRom) chunk.get(0, it.array(), 0, CHUNK_SIZE)
                rom[index] = it
            }
        }
        if (reserved && !budget!!.tryReserveBytes(CHUNK_SIZE.toLong())) {
            throw RamExhausted(index shl CHUNK_SHIFT)
        }
        val fresh = try {
            countedChunk().also { if (isRom) chunk.get(0, it.array(), 0, CHUNK_SIZE) }
        } catch (t: Throwable) {
            // 数えた後の確保の失敗（#1015）: 数えた分を返して投げ直す。表は元の読み取り専用の区画のまま
            if (reserved) budget!!.releaseBytes(CHUNK_SIZE.toLong())
            throw t
        }
        install(index, fresh, isRom)
        return fresh
    }

    /**
     * 確保が済んだ書ける区画 [fresh] を表に入れ、書き換えた区画として数に入れる。[wasRom] なら、数えた分を ROM の区画から引き継ぐ。
     * 表と数が食い違わないよう、ここでは確保をしない。ロックの中で呼ぶ
     */
    private fun install(index: Int, fresh: ByteBuffer, wasRom: Boolean) {
        chunks[index] = fresh
        if (released) return
        if (wasRom) romChunks--
        writtenChunks++
    }

    /**
     * [address] から [length] バイト（どちらも符号なし 32 ビット）にかかる区画のうち、まだ数えていないもの（ゼロの区画）を、
     * 今のうちに書き換えた区画として数えて確保する（`kibi:computer/memory` の `commit`。#408）。ROM の区画は、作るときに数えてあるので、
     * 数えずに中身を写して書き換えた区画にする（#1265）。
     *
     * 数える区画がなければ `true`（[keepBytes] を見ない）。数えた後の残りが [keepBytes]（符号なし 64 ビット）未満になるなら、
     * 何も数えず・確保せずに `false`（区画は読み取り専用のまま。後で書けば普通に数える）。
     * 範囲が外なら範囲外の例外（[length] が 0 なら、[address] が大きさ以下で範囲内）。
     * 閉じた後と、[budget] がないときは、数えずに確保だけして `true`。
     * 数えた後の確保が途中で失敗したら（#1015）、表に入れ終えた区画だけを [writtenChunks] に入れ、残りの数えた分を返してから
     * 同じ例外を投げ直す（入れた区画は書ける区画のまま。表と勘定は食い違わない）。
     * 初めて書いたときの数え方（`commit(index)`）と同じロックで行う
     */
    @Synchronized
    fun commitRange(address: Int, length: Int, keepBytes: Long): Boolean {
        val start = address.toUInt().toLong()
        val len = length.toUInt().toLong()
        val size = EndiveMemory.PAGE_SIZE.toLong() * nPages
        if (start + len > size) {
            throw WasmRuntimeException("out of bounds memory access: attempted to access address: ${address.toUInt()} but limit is: $size and size: ${length.toUInt()}")
        }
        if (len == 0L) return true
        val first = (start ushr CHUNK_SHIFT).toInt()
        val last = ((start + len - 1) ushr CHUNK_SHIFT).toInt()
        val table = chunks
        // まだ数えていない（ゼロの）区画のうち、表に入れ終えていない数
        var rest = 0
        for (i in first..last) if (table[i] === ZERO_CHUNK) rest++
        val reserved = rest > 0 && !released && budget != null
        if (reserved && !budget!!.tryReserveBytes(rest.toLong() * CHUNK_SIZE, keepBytes)) return false
        try {
            for (i in first..last) {
                val chunk = table[i]!!
                if (!chunk.isReadOnly) continue
                // もう数えた区画（parkWritten したもの）は、数えずに戻すだけ
                if (unpark(i) != null) continue
                val isRom = chunk !== ZERO_CHUNK
                val copy = countedChunk()
                if (isRom) chunk.get(0, copy.array(), 0, CHUNK_SIZE)
                install(i, copy, isRom)
                if (!isRom) rest--
            }
        } catch (t: Throwable) {
            // 数えた後の確保が途中で失敗した（#1015）: 入れ終えた区画は数に入っている。残りを返して投げ直す
            if (reserved && rest > 0) budget!!.releaseBytes(rest.toLong() * CHUNK_SIZE)
            throw t
        }
        return true
    }

    /**
     * 書き換えた区画（[writtenChunks]。ROM の区画は含めない）の番号（昇順）と中身の写し（#82）。[changedOnly] なら、最後の [parkWritten] から
     * 変わった区画（書ける区画）だけ（#83）。待機点（WASM が動いていないとき）で呼ぶ。
     * [parked] の区画は、読み取り専用の見え方の `array()` が使えないので、元のバッファから写す
     */
    @Synchronized
    fun writtenChunkSnapshot(changedOnly: Boolean = false): Pair<IntArray, List<ByteArray>> {
        val table = chunks
        val park = parked
        val indices = ArrayList<Int>()
        val data = ArrayList<ByteArray>()
        for (i in table.indices) {
            val chunk = table[i] ?: continue
            val source = when {
                !chunk.isReadOnly -> chunk
                changedOnly -> null
                else -> park?.get(i)
            } ?: continue
            indices += i
            data += source.array().copyOf()
        }
        return indices.toIntArray() to data
    }

    /**
     * 今の書き換えた区画を基準にして、ここから変わった区画を追い始める（#83。全体保存の取り出しのとき）。
     * 書ける区画を、同じ配列を指す読み取り専用の見え方に差し替え、元のバッファを [parked] に置く。数は変えない。
     * 待機点（WASM が動いていないとき）で呼ぶ
     */
    @Synchronized
    fun parkWritten() {
        val table = chunks
        val park = parked ?: arrayOfNulls<ByteBuffer>(table.size).also { parked = it }
        for (i in table.indices) {
            val chunk = table[i] ?: continue
            if (chunk.isReadOnly) continue
            park[i] = chunk
            table[i] = readOnlyView(chunk)
        }
    }

    /** 書き換えた区画の数と、最後の [parkWritten] から変わった区画の数（#83） */
    @Synchronized
    fun chunkCounts(): Pair<Int, Int> {
        val table = chunks
        val park = parked
        var written = 0
        var changed = 0
        for (i in table.indices) {
            val chunk = table[i] ?: continue
            if (!chunk.isReadOnly) {
                written++
                changed++
            } else if (park?.get(i) != null) {
                written++
            }
        }
        return written to changed
    }

    /** [parked] の [index] を区画の表に戻して返す。なければ `null`。ロックの中で呼ぶ */
    private fun unpark(index: Int): ByteBuffer? {
        val park = parked ?: return null
        val buf = park[index] ?: return null
        park[index] = null
        chunks[index] = buf
        return buf
    }

    private fun growParked(size: Int) {
        parked = grownParked(size)
    }

    /** [size] に伸ばした [parked]（伸ばさなくてよければ今のもの）。[parked] には書かない */
    private fun grownParked(size: Int): Array<ByteBuffer?>? {
        val park = parked ?: return null
        if (park.size >= size) return park
        val grown = newTable(size)
        System.arraycopy(park, 0, grown, 0, park.size)
        java.util.Arrays.fill(grown, park.size, size, null)
        return grown
    }

    /** 区画の表（または [parked]）の配列。中身は呼ぶ側が埋める（テストの口 `tableFactory` が返す中身に頼らない） */
    private fun newTable(size: Int): Array<ByteBuffer?> = tableFactory?.apply(size) ?: arrayOfNulls(size)

    /** 数えた後に確保する書ける区画（#1015。テストの口 `chunkFactory` で失敗を差し込める） */
    private fun countedChunk(): ByteBuffer = chunkFactory?.get() ?: newChunk()

    /**
     * 大きさを [pages] に戻す（#82。保存した状態からインスタンスを作り直すとき）。`memory.grow` と違い、端の区画を数えない
     * （区画は [restoreChunk] で1つずつ数える）。区画の表の増えた分は数える（#753。生きている間の勘定と合わせる）。
     * 縮められない・上限を超える・表の分を断られたら `false`
     */
    @Synchronized
    fun restorePages(pages: Int): Boolean {
        if (pages < nPages || pages > maximumPages()) return false
        if (pages == nPages) return true
        val growTable = tableBytesOf(pages - nPages)
        val counting = !released && budget != null
        if (counting && !budget!!.tryReserveBytes(growTable)) return false
        if (counting) tableBytes += growTable
        val old = chunks
        val fresh = arrayOfNulls<ByteBuffer>(pages * CHUNKS_PER_PAGE)
        System.arraycopy(old, 0, fresh, 0, old.size)
        java.util.Arrays.fill(fresh, old.size, fresh.size, ZERO_CHUNK)
        growParked(fresh.size)
        chunks = fresh
        nPages = pages
        return true
    }

    /**
     * 区画 [index] を、中身 [data]（[CHUNK_SIZE] バイト）の書き換えた区画として戻す（#82）。ゼロの区画なら RAM に 4 KiB を数え、
     * 断られたら何もせずに `false`。作るときに数えた ROM の区画なら、数えずに引き継ぐ（#1265。生きている間の勘定と合わせる）。
     * 範囲外なら [IllegalArgumentException]
     */
    @Synchronized
    fun restoreChunk(index: Int, data: ByteArray): Boolean {
        require(data.size == CHUNK_SIZE) { "区画は $CHUNK_SIZE バイト" }
        require(index in chunks.indices) { "区画 $index はメモリの外" }
        // 書き込みと同じ道で、書ける区画にしてから中身を差し替える（数え方・引き継ぎ・失敗したときの返し方も同じ）
        val chunk = try {
            commit(index)
        } catch (_: RamExhausted) {
            return false
        }
        System.arraycopy(data, 0, chunk.array(), 0, CHUNK_SIZE)
        return true
    }

    /** 数えた分をすべて返す。以後は数えない（閉じたインスタンスのメモリ）。2回呼んでもよい */
    @Synchronized
    fun releaseAll() {
        if (released) return
        released = true
        val bytes = countedBytes + tableBytes
        if (bytes > 0 && budget != null) budget.releaseBytes(bytes)
    }

    private fun outOfBounds(addr: Int, size: Int): WasmRuntimeException =
        WasmRuntimeException("out of bounds memory access: attempted to access address: $addr but limit is: ${sizeInBytes()} and size: $size")

    private fun translate(e: RuntimeException, addr: Int, size: Int): RuntimeException = when (e) {
        is IndexOutOfBoundsException, is BufferOverflowException, is BufferUnderflowException,
        is IllegalArgumentException, is NullPointerException, is NegativeArraySizeException,
        -> outOfBounds(addr, size)
        else -> e
    }

    private inline fun checkBounds(addr: Int, size: Int, limit: Int, error: (String) -> WasmEngineException) {
        if (addr < 0 || size < 0 || addr > limit || (size > 0 && addr.toLong() + size > limit)) {
            throw error("out of bounds memory access: attempted to access address: $addr but limit is: $limit and size: $size")
        }
    }

    // --- 読み込み（ゼロ・ROM の区画もそのまま読める） ---

    override fun read(addr: Int): Byte = try {
        chunks[addr ushr CHUNK_SHIFT]!!.get(addr and CHUNK_MASK)
    } catch (e: RuntimeException) {
        throw translate(e, addr, 1)
    }

    override fun readBytes(addr: Int, len: Int): ByteArray {
        checkBounds(addr, len, sizeInBytes()) { WasmRuntimeException(it) }
        val result = ByteArray(len)
        val table = chunks
        var a = addr
        var dst = 0
        var remaining = len
        while (remaining > 0) {
            val off = a and CHUNK_MASK
            val n = minOf(remaining, CHUNK_SIZE - off)
            val chunk = table[a ushr CHUNK_SHIFT]!!
            if (chunk !== ZERO_CHUNK) chunk.get(off, result, dst, n)
            a += n
            dst += n
            remaining -= n
        }
        return result
    }

    override fun readInt(addr: Int): Int {
        val off = addr and CHUNK_MASK
        if (off + 4 > CHUNK_SIZE) {
            return (read(addr).toInt() and 0xff) or
                ((read(addr + 1).toInt() and 0xff) shl 8) or
                ((read(addr + 2).toInt() and 0xff) shl 16) or
                ((read(addr + 3).toInt() and 0xff) shl 24)
        }
        return try {
            chunks[addr ushr CHUNK_SHIFT]!!.getInt(off)
        } catch (e: RuntimeException) {
            throw translate(e, addr, 4)
        }
    }

    override fun readLong(addr: Int): Long {
        val off = addr and CHUNK_MASK
        if (off + 8 > CHUNK_SIZE) {
            return (readInt(addr).toLong() and 0xffffffffL) or (readInt(addr + 4).toLong() shl 32)
        }
        return try {
            chunks[addr ushr CHUNK_SHIFT]!!.getLong(off)
        } catch (e: RuntimeException) {
            throw translate(e, addr, 8)
        }
    }

    override fun readShort(addr: Int): Short {
        val off = addr and CHUNK_MASK
        if (off + 2 > CHUNK_SIZE) {
            return ((read(addr).toInt() and 0xff) or ((read(addr + 1).toInt() and 0xff) shl 8)).toShort()
        }
        return try {
            chunks[addr ushr CHUNK_SHIFT]!!.getShort(off)
        } catch (e: RuntimeException) {
            throw translate(e, addr, 2)
        }
    }

    override fun readU16(addr: Int): Long = readShort(addr).toLong() and 0xffffL

    override fun readF32(addr: Int): Long = readInt(addr).toLong()

    override fun readFloat(addr: Int): Float = java.lang.Float.intBitsToFloat(readInt(addr))

    override fun readF64(addr: Int): Long = readLong(addr)

    override fun readDouble(addr: Int): Double = java.lang.Double.longBitsToDouble(readLong(addr))

    // --- 書き込み（読み取り専用の区画なら、確保してからやり直す） ---

    override fun writeByte(addr: Int, data: Byte) {
        try {
            chunks[addr ushr CHUNK_SHIFT]!!.put(addr and CHUNK_MASK, data)
        } catch (e: ReadOnlyBufferException) {
            writableChunk(addr ushr CHUNK_SHIFT, addr, 1).put(addr and CHUNK_MASK, data)
        } catch (e: RuntimeException) {
            throw translate(e, addr, 1)
        }
    }

    override fun writeI32(addr: Int, data: Int) {
        val off = addr and CHUNK_MASK
        if (off + 4 > CHUNK_SIZE) {
            checkBounds(addr, 4, sizeInBytes()) { WasmRuntimeException(it) }
            for (i in 0 until 4) writeByte(addr + i, (data ushr (8 * i)).toByte())
            return
        }
        try {
            chunks[addr ushr CHUNK_SHIFT]!!.putInt(off, data)
        } catch (e: ReadOnlyBufferException) {
            writableChunk(addr ushr CHUNK_SHIFT, addr, 4).putInt(off, data)
        } catch (e: RuntimeException) {
            throw translate(e, addr, 4)
        }
    }

    override fun writeLong(addr: Int, data: Long) {
        val off = addr and CHUNK_MASK
        if (off + 8 > CHUNK_SIZE) {
            checkBounds(addr, 8, sizeInBytes()) { WasmRuntimeException(it) }
            for (i in 0 until 8) writeByte(addr + i, (data ushr (8 * i)).toByte())
            return
        }
        try {
            chunks[addr ushr CHUNK_SHIFT]!!.putLong(off, data)
        } catch (e: ReadOnlyBufferException) {
            writableChunk(addr ushr CHUNK_SHIFT, addr, 8).putLong(off, data)
        } catch (e: RuntimeException) {
            throw translate(e, addr, 8)
        }
    }

    override fun writeShort(addr: Int, data: Short) {
        val off = addr and CHUNK_MASK
        if (off + 2 > CHUNK_SIZE) {
            checkBounds(addr, 2, sizeInBytes()) { WasmRuntimeException(it) }
            writeByte(addr, data.toByte())
            writeByte(addr + 1, (data.toInt() ushr 8).toByte())
            return
        }
        try {
            chunks[addr ushr CHUNK_SHIFT]!!.putShort(off, data)
        } catch (e: ReadOnlyBufferException) {
            writableChunk(addr ushr CHUNK_SHIFT, addr, 2).putShort(off, data)
        } catch (e: RuntimeException) {
            throw translate(e, addr, 2)
        }
    }

    override fun writeF32(addr: Int, data: Float) = writeI32(addr, java.lang.Float.floatToRawIntBits(data))

    override fun writeF64(addr: Int, data: Double) = writeLong(addr, java.lang.Double.doubleToRawLongBits(data))

    override fun write(addr: Int, data: ByteArray, offset: Int, size: Int) {
        checkBounds(offset, size, data.size) { WasmRuntimeException(it) }
        checkBounds(addr, size, sizeInBytes()) { WasmRuntimeException(it) }
        var a = addr
        var src = offset
        var remaining = size
        while (remaining > 0) {
            val off = a and CHUNK_MASK
            val n = minOf(remaining, CHUNK_SIZE - off)
            val index = a ushr CHUNK_SHIFT
            // ゼロの区画にゼロだけを書くなら、確保しない（データセグメントの .bss など）。
            // ただしインスタンスを作っている途中で、前のデータセグメントが書いた ROM の区画なら書く
            // （表はまだ ZERO_CHUNK のまま。重なるセグメントは後のものが勝つ。#413）
            if (chunks[index] !== ZERO_CHUNK || !isZero(data, src, n) || romWriting?.containsKey(index) == true) {
                writableChunk(index, a, n).put(off, data, src, n)
            }
            a += n
            src += n
            remaining -= n
        }
    }

    override fun zero() = fill(0, 0, sizeInBytes())

    override fun fill(value: Byte, fromIndex: Int, toIndex: Int) {
        var a = fromIndex
        var remaining = toIndex - fromIndex
        checkBounds(a, remaining, sizeInBytes()) { WasmRuntimeException(it) }
        while (remaining > 0) {
            val off = a and CHUNK_MASK
            val n = minOf(remaining, CHUNK_SIZE - off)
            val index = a ushr CHUNK_SHIFT
            if (chunks[index] !== ZERO_CHUNK || value != 0.toByte()) {
                java.util.Arrays.fill(writableChunk(index, a, n).array(), off, off + n, value)
            }
            a += n
            remaining -= n
        }
    }

    override fun copy(dest: Int, src: Int, size: Int) {
        val limit = sizeInBytes()
        checkBounds(dest, size, limit) { WasmRuntimeException(it) }
        checkBounds(src, size, limit) { WasmRuntimeException(it) }
        if (dest > src && dest < src + size) copyBackward(dest, src, size) else copyForward(dest, src, size)
    }

    /** [src] の区画の [srcOff] から [n] バイトを、[dest] の区画の [destOff] に写す */
    private fun copyChunk(dest: Int, destOff: Int, src: Int, srcOff: Int, n: Int) {
        val destIndex = dest ushr CHUNK_SHIFT
        val srcIndex = src ushr CHUNK_SHIFT
        if (chunks[srcIndex] === ZERO_CHUNK) {
            // ゼロを写す。写し先もゼロの区画なら何もしない
            if (chunks[destIndex] === ZERO_CHUNK) return
            java.util.Arrays.fill(writableChunk(destIndex, dest, n).array(), destOff, destOff + n, 0)
            return
        }
        // 写し先を先に書き込めるようにしてから、写し元を引き直す（同じ区画の ROM なら、写した後の区画を使う）
        val destArray = writableChunk(destIndex, dest, n).array()
        val srcChunk = chunks[srcIndex]!!
        if (srcChunk.isReadOnly) {
            // ROM の区画（読み取り専用は array() を使えない）。写し先とは別の配列
            srcChunk.get(srcOff, destArray, destOff, n)
        } else {
            System.arraycopy(srcChunk.array(), srcOff, destArray, destOff, n)
        }
    }

    private fun copyForward(dest0: Int, src0: Int, size0: Int) {
        var dest = dest0
        var src = src0
        var size = size0
        while (size > 0) {
            val destOff = dest and CHUNK_MASK
            val srcOff = src and CHUNK_MASK
            val n = minOf(size, CHUNK_SIZE - maxOf(destOff, srcOff))
            copyChunk(dest, destOff, src, srcOff, n)
            dest += n
            src += n
            size -= n
        }
    }

    private fun copyBackward(dest0: Int, src0: Int, size0: Int) {
        var dest = dest0 + size0
        var src = src0 + size0
        var size = size0
        while (size > 0) {
            val destIn = dest and CHUNK_MASK
            val srcIn = src and CHUNK_MASK
            val destAvail = if (destIn == 0) CHUNK_SIZE else destIn
            val srcAvail = if (srcIn == 0) CHUNK_SIZE else srcIn
            val n = minOf(size, minOf(destAvail, srcAvail))
            dest -= n
            src -= n
            copyChunk(dest, dest and CHUNK_MASK, src, src and CHUNK_MASK, n)
            size -= n
        }
    }

    internal companion object {
        /** 数える単位（4 KiB） */
        const val CHUNK_SIZE: Int = 4096
        private const val CHUNK_SHIFT = 12
        private const val CHUNK_MASK = CHUNK_SIZE - 1
        private const val CHUNKS_PER_PAGE = EndiveMemory.PAGE_SIZE / CHUNK_SIZE

        /**
         * 区画の表の 1 ページあたりのバイト数（#753。仮の値。確定は #251）。区画 16 個 × 参照 8 バイト（圧縮しない参照。
         * テーブルの要素の見積もり `tableElementBytes`（#361）と同じ前提）
         */
        const val TABLE_BYTES_PER_PAGE: Long = CHUNKS_PER_PAGE * 8L

        /** [pages] ページ分の区画の表のバイト数 */
        fun tableBytesOf(pages: Int): Long = pages.toLong() * TABLE_BYTES_PER_PAGE

        /** すべての [WrittenPagesMemory] で共有する、読み取り専用のゼロの区画。位置を動かす操作は使わない */
        private val ZERO_CHUNK: ByteBuffer = ByteBuffer.allocate(CHUNK_SIZE).asReadOnlyBuffer()

        private fun newChunk(): ByteBuffer = ByteBuffer.allocate(CHUNK_SIZE).order(ByteOrder.LITTLE_ENDIAN)

        /**
         * [buf] と同じ配列を指す読み取り専用の見え方。`asReadOnlyBuffer()` はバイト順を引き継がず BIG_ENDIAN に戻るので付け直す
         * （付け直さないと `getInt` などがバイトの入れ替わった値を返す）
         */
        private fun readOnlyView(buf: ByteBuffer): ByteBuffer = buf.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN)

        private fun isZero(data: ByteArray, from: Int, length: Int): Boolean {
            for (i in from until from + length) if (data[i] != 0.toByte()) return false
            return true
        }
    }
}

/** 区画の表の最初の分（[pages] ページ）を RAM に数えられなかった（#753）。インスタンスを作れない */
internal class PageTableRefused(pages: Int) : RuntimeException("線形メモリの最初の $pages ページの区画の表を確保できない（RAM が足りない）")

/**
 * 書き換えた区画が RAM の上限を超えた（#407）。Endive のトラップとしてプロセスを止める。
 * ランタイムの外へは [pro.ikili.kibicomputers.core.runtime.WasmTrapKind.OUT_OF_MEMORY] のトラップにして出す
 */
internal class RamExhausted(address: Int) :
    WasmRuntimeException("out of memory: RAM の上限を超えて書き込んだ（アドレス ${address.toUInt()} の 4 KiB の区画）")
