package pro.ikili.kibicomputers.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * 大きさが変数の配列を作る所（#1290）は、どの上限で抑えているかを [ALLOWED] に書いたものだけにする。一覧にない所と、一覧にあるのに
 * 消えた所の両方で落とす。種類（A〜D）と表は `docs/design/resources.md`。
 *
 * 見るのは [PACKAGES] のソースの行。配列のコンストラクター・`arrayOfNulls`・`ByteBuffer.allocate`・大きさを渡す `copyOf`・ファイルを丸ごと読む
 * `readAllBytes`・`ByteArrayOutputStream`。大きさがリテラルと大文字の定数だけの所は見ない。
 *
 * 見つけられないもの: 別の関数に包んだ確保（`toByteArray`・`copyOfRange`・自作の関数）、増え続けるコレクションと文字列、`runtime` の中の確保。
 * これらはオブジェクトの費用の宣言（`HostFootprintTest`）と、呼び出しの確保を測る検査（`HostFunctionWorkTest`）で補う。
 */
class HeapAllocationSitesTest {
    private val root = File("src/main/kotlin/pro/ikili/kibicomputers/core")

    /** 「ファイル: 行の中身」→ 数。行番号は無関係な変更で動くので使わない */
    private fun sitesIn(name: String, text: String): Map<String, Int> =
        text.lines().map { it.trim() }.filter { !it.startsWith("*") && !it.startsWith("//") && !it.startsWith("/*") }
            .filter { ALLOCATION.containsMatchIn(it) }.groupingBy { "$name: $it" }.eachCount()

    private fun mismatch(found: Map<String, Int>, allowed: Map<String, Int>): List<String> =
        (found.keys + allowed.keys).filter { found[it] != allowed[it] }
            .map { "$it（ソース ${found[it] ?: 0} か所、一覧 ${allowed[it] ?: 0} か所）" }.sorted()

    @Test
    fun `大きさが変数の配列を作る所は、抑えている上限を書いた一覧とちょうど一致する`() {
        val files = PACKAGES.flatMap { p -> File(root, p).walkTopDown().filter { it.extension == "kt" }.toList() }
        assertTrue(files.size > 150, "ソースが見つからない: ${files.size}")
        val found = HashMap<String, Int>()
        for (f in files) found += sitesIn(f.relativeTo(root).invariantSeparatorsPath, f.readText())
        assertTrue(found.values.sum() > 50, "確保が見つからない（検査が空振りしている）: ${found.values.sum()}")
        assertEquals(emptyList<String>(), mismatch(found, ALLOWED), "確保を足したら、抑えている上限を一覧に書く（なければ、数えるか上限を置く）")
    }

    @Test
    fun `わざと確保を足す・消すと、検査が見つける`() {
        val bad = """
            val a = ByteArray(len)
            val b = Array<Foo?>(n) { null }
            val c = arrayOfNulls<Any>(count)
            val d = ByteBuffer.allocateDirect(size)
            val e = buf.copyOf(size * 2)
            val f = LongArray(
            val g = ByteArray(MAX_VALUES * n)
            val h = Files.readAllBytes(file)
        """.trimIndent()
        assertEquals(bad.lines().map { "X.kt: $it" }.toSet(), sitesIn("X.kt", bad).keys)
        val good = """
            val a = ByteArray(16)
            val b = ByteArray(P1.FDSTAT_SIZE)
            val c = ByteArray(16 * 1024)
            val d = text.toByteArray(Charsets.UTF_8)
            val e = buf.copyOf()
            // ByteArray(n)
        """.trimIndent()
        assertEquals(emptyMap<String, Int>(), sitesIn("X.kt", good))
        assertEquals(listOf("X.kt: a（ソース 2 か所、一覧 1 か所）", "X.kt: b（ソース 0 か所、一覧 1 か所）"), mismatch(mapOf("X.kt: a" to 2), mapOf("X.kt: a" to 1, "X.kt: b" to 1)))
    }

    private companion object {
        val PACKAGES = listOf("kernel", "wasi", "display", "device", "persist")

        const val FIXED = """(?:\d[\d_]*|(?:[A-Z]\w*\.)*[A-Z][A-Z0-9_]*)"""
        val ALLOCATION = Regex(
            """(?<![\w.])(?:(?:Byte|Int|Long|Short|Char|Boolean|Float|Double)?Array(?:<[^>]*>)?|arrayOfNulls(?:<[^>]*>)?|ByteBuffer\.allocate(?:Direct)?)""" +
                """\((?!\s*$FIXED(?:\s*\*\s*$FIXED)*\s*\))|\.copyOf\((?!\s*\))|\b(?:readAllBytes|ByteArrayOutputStream)\(""",
        )

        /** [reason]（種類と、抑えている上限）の下に、「ファイル: 行の中身」を 1 行ずつ。同じ行が 2 つあれば 2 回書く */
        private fun MutableMap<String, Int>.site(reason: String, lines: String) {
            require(reason.matches(Regex("[A-D]: .+"))) { "種類がない: $reason" }
            for (line in lines.trimIndent().lines()) merge(line, 1, Int::plus)
        }

        val ALLOWED: Map<String, Int> = buildMap {
            site(
                "C: 読んでいる exec 1 件 × 16 MiB（MAX_EXECUTABLE_BYTES）。読み終えたら読み込み待ちの枠に数える",
                """
                kernel/Machine.kt: if (headLength < head.size) return ExecutableContent.Binary(head.copyOf(headLength))
                kernel/Machine.kt: var bytes = head.copyOf(expected)
                kernel/Machine.kt: bytes = bytes.copyOf(grown)
                kernel/Machine.kt: return ExecutableContent.Binary(if (length == bytes.size) bytes else bytes.copyOf(length))
                """,
            )
            site(
                "C: 1 台のコンソールの通知 1 回 × 64 KiB（maxPendingConsoleBytes）と TTY の出力の上限",
                """
                kernel/Machine.kt: val chunk = if (accepted == length) bytes else bytes.copyOf(accepted)
                kernel/Machine.kt: val out = ByteArray(length + lf)
                kernel/Machine.kt: (bytes ?: ByteArrayOutputStream().also { bytes = it }).write(b, 0, b.size)
                """,
            )
            site(
                "D: 列挙の項目の数で決まる小さな配列。1 台かサーバーに 1 つ",
                """
                kernel/InterpreterCounts.kt: LongArray(compileCounts.size) { compileCounts[it] - other.compileCounts[it] },
                kernel/InterpreterCounts.kt: LongArray(processCounts.size) { processCounts[it] - other.processCounts[it] },
                kernel/InterpreterCounts.kt: public val ZERO: InterpreterCounts = InterpreterCounts(LongArray(InterpreterReason.entries.size), LongArray(InterpreterReason.entries.size))
                kernel/InterpreterCounts.kt: LongArray(reasons.size) { EndiveRuntime.FALLBACK_LOG.count(reasons[it]) },
                kernel/InterpreterCounts.kt: LongArray(reasons.size) { scheduler?.interpretedProcessCount(reasons[it]) ?: 0L },
                kernel/Machine.kt: val signatures = hostFailureSignatures ?: IntArray(HostFailureKind.entries.size).also { hostFailureSignatures = it }
                kernel/obj/KernelObject.kt: private val counts = IntArray(ObjectQuota.entries.size)
                kernel/sched/ThreadHoldQuota.kt: private val refused = LongArray(Stage.entries.size)
                """,
            )
            site(
                "D: パイプ 512 本/台 × 容量 4 KiB（ObjectQuota.PIPES）",
                """
                kernel/io/ByteStream.kt: val next = ByteArray(size)
                """,
            )
            site(
                "D: 1 プロセスの fd 256 本（DEFAULT_HANDLE_LIMIT）",
                """
                kernel/obj/HandleTable.kt: private var slots: Array<Any?> = arrayOfNulls(minOf(INITIAL_SIZE, limit))
                kernel/obj/HandleTable.kt: slots = slots.copyOf(n.coerceAtMost(limit))
                """,
            )
            site(
                "A: 512 個を超えて伸びる分は、伸ばす前に台の RAM に数える（#1279）。写しは 65,536 個（MAX_VALUES）まで",
                """
                kernel/process/AsyncStack.kt: refs = refs.copyOf(capacity)
                kernel/process/AsyncStack.kt: fun refRoots(): Array<Any?> = synchronized(this) { refs.copyOf(refCount) }
                kernel/process/AsyncStack.kt: values = values.copyOf(capacity)
                kernel/process/AsyncStack.kt: fun toLongArray(): LongArray = synchronized(this) { values.copyOf(count) }
                kernel/process/AsyncStack.kt: if (count > copy.values.size) copy.values = LongArray(count)
                kernel/process/AsyncStack.kt: copy.refs = arrayOfNulls(refCount)
                """,
            )
            site(
                "D: 1 台の動いているタイマーの数（maxArmedTimers）",
                """
                kernel/process/WaitTimerSet.kt: if (size == a.size) ids = a.copyOf(a.size * 2)
                kernel/process/WaitTimerSet.kt: fun toIntArray(): IntArray = ids?.copyOf(size) ?: IntArray(0)
                """,
            )
            site(
                "D: 1 台に 1 つのコンソールの、入力・出力・待ちの列の容量（Tty の費用の宣言）",
                """
                kernel/tty/Tty.kt: val bytes = ByteArray(n)
                kernel/tty/Tty.kt: val bytes = ByteArray(n)
                kernel/tty/Tty.kt: if (marks.size <= pos) marks = marks.copyOf(maxOf(pos + 1, marks.size * 2))
                kernel/tty/Tty.kt: val lineLengths = IntArray(lineCount) { input.i32() }
                kernel/tty/TtyBuffers.kt: val out = ByteArray(length)
                kernel/tty/TtyBuffers.kt: val next = ByteArray(size)
                kernel/tty/TtyBuffers.kt: val next = if (count < current.size / 2) current else IntArray(current.size * 2)
                """,
            )
            site(
                "C: 1 回の読み × 256 バイト（MAX_RANDOM_READ）",
                """
                kernel/vfs/DevFileSystem.kt: val part = ByteArray(minOf(len, MAX_RANDOM_READ))
                """,
            )
            site(
                "D: 同梱イメージの中身。ビルドで決まり、サーバーに 1 つだけ読む",
                """
                kernel/vfs/ImageFileSystem.kt: val out = ByteArrayOutputStream()
                """,
            )
            site(
                "D: 1 台のマウントの数 × 位置の深さ（1 段 1 バイト）",
                """
                kernel/vfs/MountTable.kt: val done = arrayOfNulls<BooleanArray>(list.size)
                kernel/vfs/MountTable.kt: val fold = BooleanArray(point.depth)
                kernel/vfs/MountTable.kt: folds = Array(list.size) { checkNotNull(done[it]) }
                """,
            )
            site(
                "C: 1 回の一覧 × プロセスの数 × 返す引数の上限。件数で燃料を払う",
                """
                wasi/kibi/KibiProcess.kt: if (end > 0) out += bytes.copyOf(end)
                """,
            )
            site(
                "C: 関数の結果の数（1 個まで）か、AsyncStack の写し（65,536 個まで。プロセスを作るときだけ）",
                """
                wasi/p1/WasiP1.kt: LongArray(type.results.size).also { if (it.isNotEmpty() && type.results[0] == I32) it[0] = Errno.NOSYS.code.toLong() }
                """,
            )
            site(
                "C: 1 回の呼び出し × 引数・環境変数の合計（ProcessArgs の上限）。バイト数で燃料を払う",
                """
                wasi/p1/WasiP1Basic.kt: val buf = ByteArray(total.toInt())
                """,
            )
            site(
                "C: 1 回の呼び出し × RANDOM_CHUNK",
                """
                wasi/p1/WasiP1Basic.kt: val chunk = ByteArray(minOf(len, RANDOM_CHUNK.toLong()).toInt())
                wasi/p1/WasiP1Basic.kt: val part = if (n == chunk.size) chunk else ByteArray(n)
                """,
            )
            site(
                "C: 1 回の fd_readdir × ゲストの渡したバッファ（線形メモリに収まる長さ）。列挙の費用は #1280",
                """
                wasi/p1/WasiP1Fd.kt: val out = java.io.ByteArrayOutputStream()
                """,
            )
            site(
                "C: 1 回の読み書き × 64 KiB（MAX_IO_BYTES）",
                """
                wasi/p1/WasiP1Fd.kt: val buf = ByteArray(vec.total)
                wasi/p1/WasiP1Fd.kt: val buf = ByteArray(vec.total)
                wasi/p1/WasiP1Fd.kt: val buf = ByteArray(total)
                """,
            )
            site(
                "C: 1 回の poll_oneoff × 購読 1,024 個",
                """
                wasi/p1/WasiP1Poll.kt: val out = ByteArray(events.size * P1.EVENT_SIZE)
                """,
            )
            site(
                "C: 1 回の呼び出し × 1 MiB（MAX_RANDOM_BYTES）。長さの分の燃料を払う",
                """
                wasi/p2/WasiP2Cli.kt: val out = ByteArray(len.toInt())
                """,
            )
            site(
                "C: 1 回の読み書き × 64 KiB（P2.MAX_IO）",
                """
                wasi/p2/WasiP2Fs.kt: val buf = ByteArray(n)
                wasi/p2/WasiP2Fs.kt: CanonValue.Fields(listOf(CanonValue.Bytes(if (got == n) buf else buf.copyOf(got)), CanonValue.Bool(n > 0 && got == 0)))
                wasi/p2/WasiP2Io.kt: is ReadOutcome.Bytes -> CanonValue.ok(if (skip) CanonValue.I64(r.count.toLong()) else CanonValue.Bytes(r.buffer.copyOf(r.count)))
                wasi/p2/WasiP2Io.kt: ctx.withKernelLock { out.pendingSplice = if (buffer.size == count) buffer else buffer.copyOf(count) }
                wasi/p2/WasiP2Io.kt: val buf = ByteArray(n)
                wasi/p2/WasiP2Io.kt: return write(ctx, wait, self, ByteArray(n), n, wait.resumed)
                """,
            )
            site(
                "C: 1 回の呼び出しの文字列 1 つ（引数・パスの上限まで）",
                """
                wasi/WasiUtf8.kt: return ByteArray(buf.remaining()).also { buf.get(it) }
                """,
            )
            site(
                "D: 画面 1 つの、処理しきれなかった出力。1 tick に配るコンソールの出力の上限まで",
                """
                device/ScreenDevice.kt: val joined = ByteArray(pending + bytes.size)
                """,
            )
            site(
                "D: 画面 1 つ × ティアの最大の大きさ（ScreenTier。ゲストは広げられない）",
                """
                display/PixelBuffer.kt: private var pixels: IntArray = IntArray(Rects.area(width, height))
                display/Rects.kt: val out = IntArray(newWidth * newHeight)
                display/terminal/AnsiTerminal.kt: private fun customTabs(): BooleanArray = tabStops ?: BooleanArray(columns) { it % TAB_WIDTH == 0 }.also { tabStops = it }
                display/terminal/AnsiTerminal.kt: tabStops = tabStops?.let { old -> BooleanArray(columns) { if (it < old.size) old[it] else it % TAB_WIDTH == 0 } }
                display/TextBuffer.kt: codePoints = IntArray(n).also { it.fill(BLANK) }
                display/TextBuffer.kt: foregrounds = IntArray(n).also { it.fill(DEFAULT_FOREGROUND) }
                display/TextBuffer.kt: backgrounds = IntArray(n).also { it.fill(DEFAULT_BACKGROUND) }
                """,
            )
            site(
                "C: 画面の同期 1 回 × 画面の全体の写し（ScreenTier の大きさ）。送る量は ScreenSyncTraffic の予算まで",
                """
                display/PixelBuffer.kt: val px = IntArray(n)
                display/ScreenSync.kt: ByteArray(len + 1).also {
                display/ScreenSync.kt: val src = IntArray(n.toInt()) { input.rgb() }
                display/SyncBytes.kt: var bytes: ByteArray = ByteArray(initialCapacity.coerceAtLeast(16))
                display/SyncBytes.kt: fun toByteArray(): ByteArray = bytes.copyOf(size)
                display/SyncBytes.kt: bytes = bytes.copyOf(cap.coerceAtMost(Int.MAX_VALUE - 8L).toInt())
                display/TextBuffer.kt: val cps = IntArray(n)
                display/TextBuffer.kt: val fgs = IntArray(n)
                display/TextBuffer.kt: val bgs = IntArray(n)
                """,
            )
            site(
                "C: 書き込み待ちの写し（MachineSaveConfig.writerMaxPendingBytes）の、書いている 1 件",
                """
                persist/MachineSaveStore.kt: val bytes = ByteArrayOutputStream(256)
                persist/MachineSnapshot.kt: val bytes = ByteArrayOutputStream(4 + killedPids.size * 4 + 1)
                persist/snapshot/ChunkCompression.kt: val out = java.io.ByteArrayOutputStream(minOf(rawSize, 1L shl 16).toInt())
                persist/snapshot/SnapshotIo.kt: private var buf = ByteArray(maxOf(initialCapacity, 16))
                persist/snapshot/SnapshotIo.kt: buf = buf.copyOf(cap.coerceAtMost(Int.MAX_VALUE - 8L).toInt())
                persist/snapshot/SnapshotIo.kt: fun toByteArray(): ByteArray = buf.copyOf(size)
                """,
            )
            site(
                "C: 1 件 × 64 KiB（OwnerRecord.MAX_BYTES）",
                """
                persist/OwnerRecord.kt: val bytes = ByteArrayOutputStream(32 + owner.dimension.length)
                persist/OwnerRecord.kt: return fromBytes(Files.readAllBytes(file))
                """,
            )
            site(
                "C: 読み書き 1 件 × 16 MiB（置くときに確かめた実行ファイルの上限）",
                """
                persist/ModuleStore.kt: if (Files.isRegularFile(file) && ModuleStore.sha256(Files.readAllBytes(file)).contentEquals(sha256)) {
                persist/ModuleStore.kt: val bytes = Files.readAllBytes(file)
                """,
            )
            site(
                "C: 復元か掃除の 1 件 × 世代のファイルの大きさ（1 節 1 GiB まで。枠はまだない。docs/design/resources.md の「まだ枠のないもの」）",
                """
                persist/MachineSaveStore.kt: val data = Files.readAllBytes(generationFile(id, generation))
                persist/MachineSnapshot.kt: val payload = ByteArray(length.toInt())
                """,
            )
            site(
                "C: 復元 1 件。数はファイルに残っているバイト数で確かめ、区画は ChunkReadBudget（台の RAM）まで",
                """
                persist/snapshot/InstanceStateCodec.kt: indices = IntArray(n)
                persist/snapshot/InstanceStateCodec.kt: indices = IntArray(n)
                persist/snapshot/InstanceStateCodec.kt: val elements = IntArray(n) {
                persist/snapshot/InstanceStateCodec.kt: return IntArray(n) {
                persist/snapshot/P1SectionCodec.kt: val stack = LongArray(stackSize) { input.i64() }
                """,
            )
        }
    }
}
