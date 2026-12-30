package pro.ikili.kibicomputers.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * 大きさが変数の配列を作る所（#1290）は、どの上限で抑えているかを [ALLOWED] に書いたものだけにする。一覧にない所と、一覧にあるのに
 * 消えた所の両方で落とす。種類（A〜D）と表は `docs/design/resources.md`。
 *
 * 見るのは [PACKAGES] のソースの行。配列のコンストラクター（符号なしの型と、`kotlin.`・`java.` で完全修飾した形も）・`arrayOfNulls`・`ByteBuffer.allocate`・
 * 大きさを渡す `copyOf`・ファイルを丸ごと読む `readAllBytes`・`ByteArrayOutputStream`・引数を渡して作るコレクションと `StringBuilder`
 * （容量でも写し元でも、中で同じ大きさの配列を作る）。引数がリテラルと大文字の定数だけの所は見ない。
 *
 * 見つけられないもの: 別の関数に包んだ確保（`toByteArray`・`copyOfRange`・`toList`・`toMutableList`・`buildList`・自作の関数）、
 * 増え続けるコレクションと文字列、1 行に収まらない呼び出しのコレクション、`runtime` の中の確保。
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
            val i = java.nio.ByteBuffer.allocate(n)
            val j = kotlin.ByteArray(n)
            val k = UByteArray(n)
            val l = ULongArray(n)
            val m = ArrayList<String>(count.toInt())
            val o = java.util.ArrayList<Pair<String, List<Int>>>(n)
            val p = StringBuilder(n)
            val q = java.util.ArrayDeque(events)
            val r = LinkedHashMap(options.fds)
            val s = HashSet<UUID>(ids.size * 2)
        """.trimIndent()
        assertEquals(bad.lines().map { "X.kt: $it" }.toSet(), sitesIn("X.kt", bad).keys)
        val good = """
            val a = ByteArray(16)
            val b = ByteArray(P1.FDSTAT_SIZE)
            val c = ByteArray(16 * 1024)
            val d = text.toByteArray(Charsets.UTF_8)
            val e = buf.copyOf()
            val f = ArrayList<WasmInstance>(1)
            val g = ArrayList<Int>()
            val h = object : LinkedHashMap<Key, Retained>(16, 0.75f, true) {}
            val i = java.io.StringWriter()
            val j = MyArrayList(n)
            // ByteArray(n)
        """.trimIndent()
        assertEquals(emptyMap<String, Int>(), sitesIn("X.kt", good))
        assertEquals(listOf("X.kt: a（ソース 2 か所、一覧 1 か所）", "X.kt: b（ソース 0 か所、一覧 1 か所）"), mismatch(mapOf("X.kt: a" to 2), mapOf("X.kt: a" to 1, "X.kt: b" to 1)))
    }

    private companion object {
        val PACKAGES = listOf("kernel", "wasi", "display", "device", "persist")

        /** 大きさが決まっている引数（数・真偽値・大文字の定数） */
        const val FIXED = """(?:\d[\d_]*(?:\.\d+)?[fFL]?|true|false|(?:[A-Z]\w*\.)*[A-Z][A-Z0-9_]*)"""

        /** 型引数（入れ子は 3 段まで） */
        const val GENERICS = """(?:<(?:[^<>]|<(?:[^<>]|<[^<>]*>)*>)*>)?"""

        const val ARRAYS = """(?:(?:U?(?:Byte|Int|Long|Short)|Char|Boolean|Float|Double)?Array|arrayOfNulls)$GENERICS|ByteBuffer\.allocate(?:Direct)?"""

        const val COLLECTIONS =
            """(?:ArrayList|ArrayDeque|ArrayBlockingQueue|PriorityQueue|StringBuilder|(?:Linked|Identity|Weak|Concurrent)?HashMap|(?:Linked)?HashSet)$GENERICS"""

        val ALLOCATION = Regex(
            """(?<![\w.])(?:(?:kotlin|java)\.(?:[a-z]\w*\.)*)?(?:$ARRAYS|$COLLECTIONS)""" +
                """\((?!\s*\))(?!\s*$FIXED(?:\s*[*,]\s*$FIXED)*\s*\))""" +
                """|\.copyOf\((?!\s*\))|\b(?:readAllBytes|ByteArrayOutputStream)\(""",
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
                "C: 1 回の fd_readdir × ゲストの渡したバッファ（線形メモリに収まる長さ）",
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
                display/TextBuffer.kt: private var order = IntArray(rows.size) { it }
                display/TextBuffer.kt: order = IntArray(lines.size) { it }
                display/TextBuffer.kt: Array(newHeight) { y ->
                display/TextBuffer.kt: public fun copyOf(): TextBuffer = TextBuffer(Array(height) { rowOf(it).share() }, width, height).also {
                display/TextBuffer.kt: return Array(height) { blankRow(width) }
                display/TextRow.kt: this(IntArray(width), IntArray(width), IntArray(width)) {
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
                display/TextBuffer.kt: val read = Array(h) {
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
                persist/ModuleStore.kt: if (exists && ModuleStore.sha256(Files.readAllBytes(file)).contentEquals(sha256)) {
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
            // ここから、コレクションと文字列（容量か、写し元と同じ大きさの配列を中で作る）
            site(
                "D: サーバーに 1 つ。中身は、台の数・スレッドの数・保存の ID と世代の数・同梱物の数で決まる",
                """
                kernel/MachineScheduler.kt: private val wakeQueue = PriorityQueue<TickWake>(compareBy<TickWake> { it.tick }.thenBy { it.seq })
                kernel/MachineScheduler.kt: for (machine in ArrayList(machines.values)) {
                kernel/MachineScheduler.kt: for (t in ArrayList(dedicatedThreads)) {
                kernel/vfs/ImageFileSystem.kt: val all = LinkedHashMap<VfsPath, ByteArray?>(files)
                kernel/vfs/ImageFileSystem.kt: val byPath = HashMap<VfsPath, Entry>(all.size * 2)
                kernel/vfs/ImageFileSystem.kt: val byNode = HashMap<Long, Entry>(all.size * 2)
                wasi/p2/KibiP2Host.kt: val resources = HashMap<Int, HostResource>(WasiP2Host.resources)
                persist/AutosaveRotation.kt: val present = LinkedHashSet(machines)
                persist/MachineSaveStore.kt: val done = HashSet<UUID>(ids.size * 2)
                persist/MachineSaveStore.kt: val out = ArrayList(ready)
                persist/MachineSaveStore.kt: val names = LinkedHashSet<String>(scannedNames)
                persist/MachineSaveStore.kt: val keep = HashSet<Long>(extra)
                """,
            )
            site(
                "D: 1 台の、ディスク・デバイス・マウントの数（ゲストは増やせない）か、起動の設定の写し",
                """
                kernel/BootConfig.kt: public val bootDisks: List<String> = java.util.Collections.unmodifiableList(ArrayList(builder.bootDisks))
                kernel/Machine.kt: phaseDisks = HashSet(inserted.keys)
                kernel/MachineEnvironment.kt: if (disks.isEmpty()) EMPTY else DiskSnapshot(java.util.Collections.unmodifiableMap(LinkedHashMap(disks)))
                kernel/vfs/Vfs.kt: view = View(mounts.snapshot(), HashMap(fileSystems))
                device/DeviceBus.kt: setTableLocked(LinkedHashMap(table).also { it[address] = attached })
                device/DeviceBus.kt: setTableLocked(LinkedHashMap(table).also { it.remove(address) })
                device/wiring/MachineWiring.kt: val reach = HashSet<K>(neighbors)
                """,
            )
            site(
                "D: 呼び出し元が渡す定数の段数（frames）",
                """
                kernel/HostFailureSite.kt: val site = ArrayList<Any>(frames + 2)
                """,
            )
            site(
                "D: 1 台のイベントキュー 64 個（maxEventQueues）× フィルターの種類と、キュー 1 本の容量",
                """
                kernel/event/EventHub.kt: copy.byType = byType?.let { map -> HashMap(map.mapValues { LinkedHashSet(it.value) }) }
                kernel/event/EventHub.kt: queues = if (index.queues.isEmpty()) null else LinkedHashSet(index.queues)
                kernel/event/EventHub.kt: all = if (index.all.isEmpty()) null else LinkedHashSet(index.all)
                kernel/event/EventHub.kt: byType = if (index.byType.isEmpty()) null else HashMap(index.byType.associate { (t, ids) -> t to LinkedHashSet(ids) })
                kernel/event/EventQueue.kt: val types: Set<String> = if (types.isEmpty()) emptySet() else LinkedHashSet(types)
                kernel/event/EventQueue.kt: this.events = if (events.isEmpty()) null else ArrayDeque(events)
                kernel/event/EventQueue.kt: val list = ArrayList<KernelEvent>(n)
                """,
            )
            site(
                "D: 1 プロセスの resource 4,096 個（HostResourceTable.LIMIT）",
                """
                kernel/process/HostResourceTable.kt: entries?.let { m -> copy.entries = HashMap<Int, HostResourceEntry>(m.size * 2).also { c -> m.forEach { (k, v) -> c[k] = v.copyForSnapshot() } } }
                """,
            )
            site(
                "C: 1 回の呼び出し × 引数・環境変数の合計（ProcessArgs の上限）か、fd の指定の数",
                """
                kernel/Machine.kt: val p = Process(pid, parentPid, kind, program.hash, !metered, ArrayList(options.args), LinkedHashMap(env), cwd, groupId)
                wasi/kibi/KibiProcess.kt: val out = ArrayList<ByteArray>(minOf(args.size, MAX_LIST_ARGS))
                wasi/p1/WasiP1Basic.kt: val out = ArrayList<Pair<String, String>>(env.size + 1)
                wasi/p2/KibiP2Process.kt: val seen = HashSet(used)
                wasi/p2/KibiP2Process.kt: val fds = LinkedHashMap(options.fds)
                """,
            )
            site(
                "C: 復元 1 件の値の並び。数の上限（MAX_VALUES）と、ファイルに残っているバイト数を確かめてから作る（#1293）",
                """
                persist/snapshot/KernelObjectCodec.kt: DeviceValue.arrayUnsafe(Array(input.count(maxValues - total, 1)) { read(depth + 1) })
                persist/snapshot/KernelObjectCodec.kt: val keys = Array(n) { DeviceValue.none() }
                """,
            )
            site(
                "C: 1 回の呼び出しの list。要素の数の上限（maxCount・MAX_VALUES）を確かめてから作る",
                """
                wasi/p1/P1Canonical.kt: val out = ArrayList<String>(count.toInt())
                wasi/p1/P1Canonical.kt: val out = ArrayList<String>(count.toInt())
                wasi/p1/P1Canonical.kt: val out = ArrayList<Pair<String, String>>(count.toInt())
                wasi/p1/P1Canonical.kt: val out = ArrayList<KibiProcess.FdAssign>(count.toInt())
                device/DeviceValueCodec.kt: ARRAY -> DeviceValue.arrayUnsafe(Array(source.count(i).toInt()) { read() })
                device/DeviceValueCodec.kt: val keys = Array(n) { DeviceValue.none() }
                device/DeviceValueCodec.kt: val out = ArrayList<DeviceValue>(values.size)
                """,
            )
            site(
                "C: 1 回の呼び出しの結果。デバイスが返した配列と同じ大きさ",
                """
                device/DeviceDispatcher.kt: val list = ArrayList<DeviceValue>(values.size)
                """,
            )
            site(
                "C: 1 回の待ち × 購読・pollable 1,024 個（MAX_SUBSCRIPTIONS）",
                """
                kernel/process/TimedWait.kt: val keys = ArrayList<WaitKey>(step.keys.size + 1)
                wasi/p1/WasiP1Poll.kt: val subs = ArrayList<Subscription>(count)
                """,
            )
            site(
                "C: 1 回の呼び出しのパスか名前 1 つ（MAX_PATH_BYTES）",
                """
                kernel/vfs/DiskNames.kt: val sb = StringBuilder(name.length)
                kernel/vfs/VfsPath.kt: val stack = ArrayList<String>(if (absolute) 8 else base.segments.size + 8)
                """,
            )
            site(
                "C: 画面の同期 1 回。数は届いたバイト数の残りか、待っている配信の数まで",
                """
                display/ScreenSync.kt: val sb = StringBuilder(n)
                display/ScreenSyncTraffic.kt: val order = ArrayList<Delivery<P>>(pending.size)
                """,
            )
            site(
                "C: 保存か復元の 1 件。書いた区画の数（台の RAM）と、待っているホストの呼び出し（プロセスの数）まで",
                """
                persist/KernelStateCopy.kt: HashMap(hostWaits),
                persist/snapshot/ChunkCompression.kt: val result = ArrayList<ByteArray>(minOf(count, 1024))
                persist/snapshot/InstanceStateCodec.kt: val chunks = ArrayList<ByteArray>(state.writtenChunkCount)
                persist/snapshot/InstanceStateCodec.kt: val data = ArrayList<ByteArray>(n)
                persist/snapshot/InstanceStateMerge.kt: val indices = ArrayList<Int>(base.writtenChunkCount + delta.writtenChunkCount)
                persist/snapshot/InstanceStateMerge.kt: val data = ArrayList<ByteArray>(base.writtenChunkCount + delta.writtenChunkCount)
                """,
            )
        }
    }
}
