package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.api.device.Device
import pro.ikili.kibicomputers.api.device.DeviceMethods
import pro.ikili.kibicomputers.core.display.CharWidth
import pro.ikili.kibicomputers.core.display.TextBuffer
import pro.ikili.kibicomputers.core.display.terminal.AnsiTerminal
import pro.ikili.kibicomputers.core.kernel.boot.BootVolume
import pro.ikili.kibicomputers.core.kernel.boot.BootVolumeOpener
import pro.ikili.kibicomputers.core.kernel.event.EventFilter
import pro.ikili.kibicomputers.core.kernel.event.EventLimits
import pro.ikili.kibicomputers.core.kernel.event.EventQueue
import pro.ikili.kibicomputers.core.kernel.event.EventValue
import pro.ikili.kibicomputers.core.kernel.event.KernelEvent
import pro.ikili.kibicomputers.core.kernel.event.RestoreEvents
import pro.ikili.kibicomputers.core.kernel.fd.FdTable
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.tty.Tty
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.kernel.wait.WaitCondition
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.FullSaveRule
import pro.ikili.kibicomputers.core.persist.MachineIdIndex
import pro.ikili.kibicomputers.core.persist.MachineIdentity
import pro.ikili.kibicomputers.core.persist.MachineOwner
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.MachineSnapshotSource
import pro.ikili.kibicomputers.core.persist.RestoreListener
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.RestoreRequest
import pro.ikili.kibicomputers.core.persist.RestoreSource
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1Kibi
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 標準 OS の `sh`・`nano` が、保存から戻ったとき（`restored` イベント。#87、ADR 0087）に、キーを待たずに画面を描き直すことを確かめる。
 * 戻したマシンの表示は新しい端末（[ScreenHost]）で、保存前の画面は残っていない
 */
class StandardOsRestoreTest {
    @TempDir
    lateinit var dir: Path

    /** スケジューラと保存の置き場で共有する、モジュールの置き場（#1285） */
    private val modules = MemoryModuleStore()

    private val limit = Duration.ofSeconds(180)
    private val owner = MachineOwner("minecraft:overworld", 0, 64, 0)

    /** 保存した台と戻した台の状態の突き合わせ（#1263） */
    private val states = SavedStateComparison()

    private class ScreenHost(columns: Int = 80, rows: Int = 25) : MachineHost {
        private val out = ByteArrayOutputStream()
        val terminal = AnsiTerminal(TextBuffer(columns, rows), 256)

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

        override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
            synchronized(this) {
                out.write(bytes, 0, bytes.size)
                terminal.write(bytes)
            }
        }

        fun text(): String = synchronized(this) { out.toString(Charsets.UTF_8) }

        fun bytes(): Int = synchronized(this) { out.size() }

        fun row(y: Int): String = synchronized(this) {
            buildString {
                var x = 0
                val b = terminal.buffer
                while (x < b.width) {
                    val cp = b.getCodePoint(x, y)
                    appendCodePoint(cp)
                    x += if (CharWidth.isWide(cp)) 2 else 1
                }
            }.trimEnd()
        }

        fun screen(): String = synchronized(this) { (0 until terminal.buffer.height).joinToString("\n") { row(it) } }
    }

    private val image: ImageFileSystem by lazy { requireNotNull(ImageFileSystem.bundled("os")) { "os.zip がリソースにない" } }

    private fun imageFile(path: String): ByteArray {
        val stat = image.stat(VfsPath.parse(path))
        val bytes = ByteArray(stat.size.toInt())
        image.read(stat.node, 0, bytes, 0, bytes.size)
        return bytes
    }

    private fun Machine.put(path: String, bytes: ByteArray) {
        val f = vfs.open(VfsPath.parse(path), OpenOptions(read = true, write = true, create = true, truncate = true))
        vfs.write(f, bytes, 0, bytes.size)
    }

    private fun bootConfig(): BootConfig = BootConfig.builder().addBootDisk("none").build()

    /** 入力を待つところまで進め、出力が止まるまで待つ */
    private fun settle(h: Harness, m: Machine, host: ScreenHost, pid: Int) {
        var last = -1
        var still = 0
        eventuallyDescribe(60_000, { "入力を待たない: ${m.stateOf(pid)}\n${host.screen()}" }) {
            h.scheduler.tick()
            Thread.sleep(1)
            val state = m.stateOf(pid)
            val idle = state.isTerminal || (state == ProcessState.WAITING_EVENT && m.isAtWaitPoint)
            val now = host.bytes()
            still = if (idle && now == last) still + 1 else 0
            last = now
            still >= 5
        }
    }

    /** [program] を動かし、[setup] の後に入力を待ったところで書いてマシンを閉じる */
    private fun saveRunning(
        h: Harness,
        store: MachineSaveStore,
        program: String,
        args: List<String> = emptyList(),
        files: Map<String, ByteArray> = emptyMap(),
        setup: (Machine, ScreenHost, Int) -> Unit,
    ): Pair<MachineIdentity, Int> {
        val (m, host, pid) = start(h, program, args, files)
        setup(m, host, pid)
        settle(h, m, host, pid)
        val identity = store.assignNewId(owner)!!
        val captured = requireNotNull(states.capture(m)) { "待っている間は保存できる" }
        val written = store.write(identity, owner, captured.source).identity
        states.written(written, captured)
        m.close()
        return written to pid
    }

    /** [program] を init として動かし、入力を待つところまで進める */
    private fun start(
        h: Harness,
        program: String,
        args: List<String> = emptyList(),
        files: Map<String, ByteArray> = emptyMap(),
    ): Triple<Machine, ScreenHost, Int> {
        h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "root") BootVolume(TestMemoryFileSystem(), readOnly = false) else null }
        val host = ScreenHost()
        val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 16L * 1024 * 1024)
        m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "disk:root")
        for (d in listOf("/bin", "/tmp", "/home")) m.vfs.createDirectory(VfsPath.parse(d))
        m.put("/bin/$program", imageFile("/bin/$program"))
        for ((path, bytes) in files) {
            var dirPath = ""
            for (part in path.trim('/').split('/').dropLast(1)) {
                dirPath += "/$part"
                if (runCatching { m.vfs.stat(VfsPath.parse(dirPath)) }.isFailure) m.vfs.createDirectory(VfsPath.parse(dirPath))
            }
            m.put(path, bytes)
        }
        val pid = m.exec(
            "/bin/$program",
            KernelDrivers.DEFAULT,
            SpawnOptions(args = listOf(program) + args, env = mapOf("PATH" to "/bin", "HOME" to "/home", "PWD" to "/home"), cwd = "/home", fds = SpawnOptions.ROOT_PREOPEN),
        )
        m.lock.withLockValue { m.kernel.initPid = pid }
        settle(h, m, host, pid)
        return Triple(m, host, pid)
    }

    /**
     * 新しい表示のマシンに戻し、受け手が返るまで回す。[probe] は受け手の中（復元の quiesce が閉じる前）で、プロセス [pid] の
     * 状態と、それまでに表示に届いた出力・コンソールの TTY にたまった出力のバイト数を見る（少し待ってから。受け手の中でプロセスが
     * 動くなら、その間に書いて待ちに戻る）
     */
    private fun restore(
        h: Harness,
        store: MachineSaveStore,
        identity: MachineIdentity,
        // 戻した状態を、保存した台と突き合わせる（[states]）
        compareState: Boolean = true,
        // 受け手の中（プロセスが動き出す前）で呼ぶ。接続層が受け手でデバイスをつなぎ直すのと同じ（ADR 0067）
        onReady: ((Machine) -> Unit)? = null,
        pid: Int? = null,
        probe: ((ProcessState, String, Int) -> Unit)? = null,
    ): Pair<Machine, ScreenHost> {
        val host = ScreenHost()
        val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 16L * 1024 * 1024)
        val outcomes = CopyOnWriteArrayList<RestoreOutcome>()
        val listener = RestoreListener { machine, outcome, _ ->
            onReady?.invoke(machine)
            if (pid != null && probe != null) {
                Thread.sleep(300)
                val pendingTty = machine.lock.withLockValue {
                    (machine.kernel.objects[machine.kernel.consoleTtyId] as? Tty)?.outputAvailable ?: -1
                }
                probe(machine.stateOf(pid), host.text(), pendingTty)
            }
            outcomes += outcome
        }
        val run = {
            assertTrue(m.restore(RestoreRequest(RestoreSource(store, identity.id, identity.generation), bootConfig(), listener)))
            eventually(60_000, "復元が終わらない") {
                h.scheduler.tick()
                outcomes.isNotEmpty()
            }
            assertEquals(listOf(RestoreOutcome.RESTORED), outcomes.toList())
        }
        if (compareState) states.restoring(h, identity, run) else run()
        return m to host
    }

    @Test
    fun `shは戻るとプロンプトと入力中の行を描き直し、続きの入力も効く`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val (saved, pid) = saveRunning(h, store, "sh") { m, host, _ ->
                assertTrue(host.text().endsWith("$ "), host.text())
                m.offerConsoleInput("echo hi".toByteArray())
            }
            var inListener: ProcessState? = null
            var drawnInListener: String? = null
            var pendingInListener: Int? = null
            val (m, host) = restore(h, store, saved, pid = pid) { state, text, pending ->
                inListener = state
                drawnInListener = text
                pendingInListener = pending
            }
            // 受け手の中では、sh は起こされている（restored が入った）が、まだ1歩も進んでいない（進めば描いて待ちに戻る）
            assertEquals(ProcessState.RUNNABLE, inListener, "受け手の中の sh の状態")
            assertEquals("", drawnInListener, "受け手の中では、まだ何も描いていない")
            assertEquals(0, pendingInListener, "受け手の中では、コンソールの TTY にも書いていない")
            eventuallyDescribe(60_000, { "描き直さない: ${host.text()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.row(0) == "$ echo hi"
            }
            settle(h, m, host, pid)
            assertEquals("$ echo hi", host.row(0))
            assertEquals(7 + 2, host.terminal.cursorX, "カーソルは入力中の行の後ろ")
            // 待っている間に空回りしない（キューを空にしてから、入力とキューを待つ）
            val bytes = host.bytes()
            repeat(20) {
                h.scheduler.tick()
                Thread.sleep(1)
            }
            assertEquals(ProcessState.WAITING_EVENT, m.stateOf(pid))
            assertTrue(m.isAtWaitPoint)
            assertEquals(bytes, host.bytes())
            // 続きを打つ（戻す前に打った分と続けて1行になる）
            m.offerConsoleInput("!\n".toByteArray())
            eventuallyDescribe(60_000, { "答えない: ${host.screen()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.row(1) == "hi!" && host.row(2) == "$"
            }
            m.close()
        }
    }

    /**
     * `sh` に、続きのないエスケープシーケンス（Esc のキーだけ、Alt+[ など）を送ってから保存して戻す。`sh` は続きを待たずに
     * そこでキーを区切り（#769）、キーの境目の待ちに戻っているので、戻した直後（キーを打つ前）に行を描き直し、次のキーも
     * 捨てずに効く（#636 では続きを待っている間の復元を確かめていたが、#769 の後は続きを待たない）
     *
     * @param prefix 保存前に、1 回の入力で送るエスケープシーケンスの途中まで
     */
    private fun restoredShellRedrawsAfterEscape(prefix: String) = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val (saved, pid) = saveRunning(h, store, "sh") { m, host, p ->
                assertTrue(host.text().endsWith("$ "), host.text())
                m.offerConsoleInput("echo hi".toByteArray())
                settle(h, m, host, p)
                assertEquals("$ echo hi", host.row(0))
                m.offerConsoleInput(prefix.toByteArray())
                settle(h, m, host, p)
                // 読み切って区切り、行は変わっていない
                val pendingInput = m.lock.withLockValue { m.consoleTtyLocked().inputAvailable }
                assertEquals(0, pendingInput, "途中までの入力を読み切っていない")
                assertEquals("$ echo hi", host.row(0))
            }
            var stateInListener: ProcessState? = null
            val (m, host) = restore(h, store, saved, pid = pid) { state, _, _ -> stateInListener = state }
            assertEquals(ProcessState.RUNNABLE, stateInListener, "受け手の中の sh は、restored で起こされている")
            eventuallyDescribe(60_000, { "描き直さない: ${host.screen()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.row(0) == "$ echo hi"
            }
            settle(h, m, host, pid)
            assertEquals("$ echo hi", host.row(0))
            assertEquals(9, host.terminal.cursorX, "カーソルは入力中の行の後ろ")
            // 次のキーは、エスケープシーケンスの続きとして捨てられず、それぞれのキーとして効く
            m.offerConsoleInput("!\r".toByteArray())
            eventuallyDescribe(60_000, { "次のキーが効かない: ${host.screen()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.row(1) == "hi!" && host.row(2) == "$"
            }
            assertEquals("$ echo hi!", host.row(0))
            m.close()
        }
    }

    @Test
    fun `shはEscだけの後で戻っても行を描き直し、次のキーも効く`() = restoredShellRedrawsAfterEscape("\u001b")

    @Test
    fun `shは続きのないESCと開き角括弧の後で戻っても行を描き直し、次のキーも効く`() = restoredShellRedrawsAfterEscape("\u001b[")

    @Test
    fun `shは続きのないESCと大文字Oの後で戻っても行を描き直し、次のキーも効く`() = restoredShellRedrawsAfterEscape("\u001bO")

    @Test
    fun `shはCSIのパラメーターの途中で区切った後で戻っても行を描き直し、次のキーも効く`() = restoredShellRedrawsAfterEscape("\u001b[1;")

    /**
     * `sh` で 3 行に折り返す行を打った（描き直しの `cur_row` が 2 の）まま、`sh` の子に保存できないブロッキング型の子を
     * [blockers] 個作って書き、戻す。カーネルが先に書いた殺した子の知らせ（#86、ADR 0086）を `sh` の描き直しが消さず、
     * その下にプロンプトと入力中の行を描き直し、続きの入力も効くことを確かめる（#832）。[blockers] が 0 なら、空の画面の
     * 頭から描く
     */
    private fun restoredShellKeepsKilledNotice(blockers: Int) = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val word = "x".repeat(170)
            val (m0, host0, pid) = start(h, "sh")
            m0.offerConsoleInput("echo $word".toByteArray())
            settle(h, m0, host0, pid)
            assertEquals("$ echo " + "x".repeat(73), host0.row(0))
            assertEquals("x".repeat(17), host0.row(2))
            // 子は待機点に来ないので settle は使わない。写しは KilledOnSaveNoticeTest と同じく取れるまで回す
            val gate = Gate(m0)
            val children = List(blockers) {
                m0.spawn(h.program(emptyModule()), gated(gate, kind = ProcessKind.BLOCKING), SpawnOptions(args = listOf("blocker")), pid)
            }
            h.tickUntilTrue("子が待たない") { children.all { m0.stateOf(it) == ProcessState.WAITING_EVENT } }
            var source: MachineSnapshotSource? = null
            eventually(10_000, "写しが取れない") {
                source = m0.captureSnapshot(CapturePolicy.SKIP_IF_TRANSIENT, null, FullSaveRule(1.0))
                source != null
            }
            val saved = store.write(store.assignNewId(owner)!!, owner, source!!).identity
            gate.open()
            m0.close()

            // 写しの中で子を殺すので、戻した状態は元と正しく違う（突き合わせない）
            val (m, host) = restore(h, store, saved, compareState = false)
            val notices = children.map { "kibi: blocker (pid $it) was killed: could not be saved" }
            val top = notices.size
            eventuallyDescribe(60_000, { "描き直さない: ${host.screen()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.row(top + 2) == "x".repeat(17)
            }
            settle(h, m, host, pid)
            val expected = notices + listOf("$ echo " + "x".repeat(73), "x".repeat(80), "x".repeat(17), "")
            assertEquals(expected, (0 until expected.size).map { host.row(it) }, host.screen())
            assertEquals(17 to top + 2, host.terminal.cursorX to host.terminal.cursorY, "カーソルは入力中の行の後ろ")
            // 続きを打って実行する（殺した子のゾンビを、行の子と取り違えない）
            m.offerConsoleInput("!\r".toByteArray())
            eventuallyDescribe(60_000, { "答えない: ${host.screen()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.row(top + 5) == "x".repeat(10) + "!" && host.row(top + 6) == "$"
            }
            assertEquals(expected.take(top + 2), (0 until top + 2).map { host.row(it) }, host.screen())
            assertEquals("x".repeat(80), host.row(top + 3))
            assertEquals("x".repeat(80), host.row(top + 4))
            m.close()
        }
    }

    @Test
    fun `shは戻ると、殺した子の知らせを消さずにその下へ折り返した行を描き直す`() = restoredShellKeepsKilledNotice(2)

    @Test
    fun `shは知らせのないとき、折り返した行を空の画面の頭から描き直す`() = restoredShellKeepsKilledNotice(0)

    /**
     * 動いている `sh` の `restored` のキューに、[withRestored] なら `restored` を、どちらでもあふれて捨てた分を入れ、描き直しの
     * 分かれ方を確かめる（`drainRestoredKind` の `.restored` と `.dropped`。#832）。`sh` は 3 行に折り返した行を打っている
     * （描き直しの `cur_row` が 2）。`restored` があれば今の位置の次の行の頭から描くので、同じ行がその下にもう一度出る。
     * あふれた分だけなら、画面はそのままのことが多いので、相対の描き直しで同じ場所に描き、画面は変わらない
     */
    private fun shellRedrawsOnQueueSignal(withRestored: Boolean) = timeout(limit) {
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val (m, host, pid) = start(h, "sh")
            val line = "$ echo " + "x".repeat(73)
            m.offerConsoleInput(("echo " + "x".repeat(170)).toByteArray())
            settle(h, m, host, pid)
            assertEquals(listOf(line, "x".repeat(80), "x".repeat(17), ""), (0..3).map { host.row(it) }, host.screen())
            val before = host.bytes()
            val queues = m.lock.withLockValue {
                val table = FdTable(checkNotNull(m.kernel.processes[pid]), m.kernel.objects, m.wakeSink)
                val qs = table.entries().keys.mapNotNull { table.objectOf(it) as? EventQueue }
                assertEquals(1, qs.size, "sh がキューを開いて待っていない")
                qs.forEach { it.drop(m.wakeSink) }
                if (withRestored) {
                    val values = listOf(EventValue.Integer(0), EventValue.Integer(0))
                    m.kernel.events.post(KernelEvent(RestoreEvents.TYPE, RestoreEvents.SOURCE, values), m.kernel.objects, m.wakeSink)
                }
                qs
            }
            assertEquals(1, queues.size)
            eventuallyDescribe(60_000, { "描き直さない: ${host.screen()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.bytes() > before
            }
            settle(h, m, host, pid)
            if (withRestored) {
                // 書いた行の次の行の頭から描き直す（行は下にもう一度出る。カーソルは書き直した行の後ろ）
                val expected = listOf(line, "x".repeat(80), "x".repeat(17), line, "x".repeat(80), "x".repeat(17), "")
                assertEquals(expected, (0..6).map { host.row(it) }, host.screen())
                assertEquals(17 to 5, host.terminal.cursorX to host.terminal.cursorY)
            } else {
                // 相対の描き直し: 同じ場所に描くので、画面は変わらない
                assertEquals(listOf(line, "x".repeat(80), "x".repeat(17), "", ""), (0..4).map { host.row(it) }, host.screen())
                assertEquals(17 to 2, host.terminal.cursorX to host.terminal.cursorY)
            }
            // 続きの入力も効く
            m.offerConsoleInput("!\r".toByteArray())
            val top = if (withRestored) 3 else 0
            eventuallyDescribe(60_000, { "答えない: ${host.screen()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.row(top + 5) == "x".repeat(10) + "!" && host.row(top + 6) == "$"
            }
            m.close()
        }
    }

    @Test
    fun `shはカーネルのrestoredがあれば、あふれた分があっても次の行の頭から描き直す`() = shellRedrawsOnQueueSignal(withRestored = true)

    @Test
    fun `shはあふれて捨てた分だけなら、同じ場所に相対で描き直す`() = shellRedrawsOnQueueSignal(withRestored = false)

    @Test
    fun `保存したときにTTYに残っていた出力は、誰も書かなくても戻した画面に出る`() = timeout(limit) {
        // #1286: 配る印は写しに入らないので、復元で付け直す。cat は入力を待つだけで、戻っても何も書かない
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val (m, before, _) = start(h, "cat")
            val captured = m.lock.withLockValue {
                val left = "left over\n".toByteArray()
                m.consoleTtyLocked().write(left, 0, left.size, m.wakeSink)
                requireNotNull(states.capture(m)) { "待っている間は保存できる" }
            }
            val saved = store.write(store.assignNewId(owner)!!, owner, captured.source).identity
            states.written(saved, captured)
            assertEquals("", before.text())
            m.close()
            val (_, host) = restore(h, store, saved)
            eventuallyDescribe(60_000, { "残った出力が出ない: ${host.text()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.text() == "left over\r\n"
            }
        }
    }

    @Test
    fun `保存したときにTTYが満杯で書き込みを待つプロセスは、戻ると起きて書き終える`() = timeout(limit) {
        // #1286: 配る印を付け直さないと、戻した台の TTY は空かず、WRITABLE を待つ書き手は起きない
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val (m, before, pid) = start(h, "cat")
            val filler = "z".repeat(MachineLimits.CONSOLE_OUTPUT_BYTES)
            m.lock.withLockValue {
                val bytes = filler.toByteArray()
                m.consoleTtyLocked().write(bytes, 0, bytes.size, m.wakeSink)
                assertEquals(bytes.size, m.consoleTtyLocked().outputAvailable)
            }
            // tick を回さないので、TTY は空かない。cat は読んだ行を書こうとして待つ
            m.offerConsoleInput("x\n".toByteArray())
            eventuallyDescribe(60_000, { "書き込みを待たない: ${m.describeProcesses()}" }) {
                Thread.sleep(1)
                m.lock.withLockValue { m.kernel.processes[pid]!!.wait?.any { it.condition == WaitCondition.WRITABLE } == true && m.isAtWaitPoint }
            }
            val captured = requireNotNull(states.capture(m)) { "待っている間は保存できる" }
            val saved = store.write(store.assignNewId(owner)!!, owner, captured.source).identity
            states.written(saved, captured)
            assertEquals("", before.text())
            m.close()
            val (_, host) = restore(h, store, saved)
            // 満杯にした分、入力のエコー、cat が書いた行
            val expected = filler + "x\r\nx\r\n"
            eventuallyDescribe(60_000, { "書き終えない: ${host.text().length} 文字（期待 ${expected.length}）" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.text() == expected
            }
        }
    }

    @Test
    fun `nanoは戻ると代替画面に入り直して全体を描き直す`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val (saved, pid) = saveRunning(h, store, "nano", listOf("note.txt")) { m, host, _ ->
                assertTrue(host.terminal.alternateScreen)
                m.offerConsoleInput("hello".toByteArray())
            }
            val (m, host) = restore(h, store, saved)
            eventuallyDescribe(60_000, { "描き直さない: ${host.text()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.row(1) == "hello"
            }
            settle(h, m, host, pid)
            assertTrue(host.text().startsWith("\u001b[?1049h\u001b[?7l"), host.text())
            assertTrue(host.terminal.alternateScreen)
            assertTrue(host.row(0).contains("note.txt"), host.screen())
            assertTrue(host.row(23).startsWith("^G Help"), host.screen())
            assertEquals(5 to 1, host.terminal.cursorX to host.terminal.cursorY)
            // 続きの入力も効く
            m.offerConsoleInput(" world".toByteArray())
            eventuallyDescribe(60_000, { "打てない: ${host.screen()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.row(1) == "hello world"
            }
            m.close()
        }
    }

    /** `lsdev -w`（#108）の試験用のデバイス */
    private class Gadget : Device {
        override val kind = "test:gadget"
        override val methods: DeviceMethods = DeviceMethods.empty()
    }

    @Test
    fun `lsdev -wは戻ると一覧を読み直して差を書き、続きの接続も書く`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        val a = "00000000-0000-4000-8000-0000000001a1"
        val b = "00000000-0000-4000-8000-0000000001b2"
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val (saved, pid) = saveRunning(h, store, "lsdev", listOf("-w")) { m, host, _ ->
                assertTrue(m.devices.attach(a, Gadget()))
                assertTrue(m.devices.attach(b, Gadget()))
                eventuallyDescribe(60_000, { "書かない: ${host.text()}" }) {
                    h.scheduler.tick()
                    Thread.sleep(1)
                    host.text().replace("\r\n", "\n") == "+ $a test:gadget\n+ $b test:gadget\n"
                }
            }
            // 戻したマシンには b だけをつなぎ直す（デバイスの一覧は保存しない）。a は外れたと書き、b は重ねて書かない
            val (m, host) = restore(h, store, saved, onReady = { assertTrue(it.devices.attach(b, Gadget())) })
            eventuallyDescribe(60_000, { "読み直さない: ${host.text()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.text().replace("\r\n", "\n").contains("- $a test:gadget\n")
            }
            settle(h, m, host, pid)
            assertTrue(m.devices.attach(a, Gadget()))
            eventuallyDescribe(60_000, { "続きを書かない: ${host.text()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.text().replace("\r\n", "\n").endsWith("+ $a test:gadget\n")
            }
            assertEquals(listOf("- $a test:gadget", "+ $a test:gadget"), host.text().replace("\r\n", "\n").lines().filter { it.isNotEmpty() })
            m.close()
        }
    }

    @Test
    fun `manは戻ると代替画面に入り直し、rawのまま同じページの同じ位置を描き直す`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            var before = ""
            val (saved, pid) = saveRunning(h, store, "man", listOf("man"), mapOf("/usr/share/man/man1/man.1" to imageFile("/usr/share/man/man1/man.1"))) { m, host, p ->
                assertTrue(host.terminal.alternateScreen)
                assertTrue(host.row(24).startsWith("--More--("), host.screen())
                // 1 画面送って、先頭ではない位置で保存する
                m.offerConsoleInput(" ".toByteArray())
                settle(h, m, host, p)
                assertTrue(host.row(0) != "man(1)", host.screen())
                before = host.screen()
            }
            val (m, host) = restore(h, store, saved)
            eventuallyDescribe(60_000, { "描き直さない: ${host.screen()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.terminal.alternateScreen && host.screen() == before
            }
            settle(h, m, host, pid)
            assertTrue(host.text().startsWith("\u001b[?1049h\u001b[?7l"), host.text())
            val mode = m.lock.withLockValue { m.consoleTtyLocked().mode }
            assertTrue(!mode.canonical && !mode.signals, mode.toString())
            assertEquals(before, host.screen())
            // 続きの入力も効く（戻した後も 1 行戻ると、先頭の位置が動く）
            m.offerConsoleInput("k".toByteArray())
            eventuallyDescribe(60_000, { "動かない: ${host.screen()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.screen() != before
            }
            m.close()
        }
    }

    @Test
    fun `キューを開けなくてもshは入力だけを待って動く`() = timeout(limit) {
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val host = ScreenHost()
            val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 16L * 1024 * 1024)
            m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
            for (d in listOf("/bin", "/home")) m.vfs.createDirectory(VfsPath.parse(d))
            for (name in listOf("sh", "echo")) m.put("/bin/$name", imageFile("/bin/$name"))
            val pid = m.exec("/bin/sh", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("sh"), env = mapOf("PATH" to "/bin", "HOME" to "/home"), cwd = "/", fds = SpawnOptions.ROOT_PREOPEN))
            // マシンのキューを上限まで使い切る（sh の open は NFILE で失敗する）
            m.lock.withLockValue { repeat(EventLimits.MAX_QUEUES) { m.openEventQueueLocked(pid, EventFilter.ALL, 1) } }
            eventuallyDescribe(60_000, { "プロンプトが出ない: ${host.text()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.text().endsWith("$ ")
            }
            m.offerConsoleInput("echo ok\n".toByteArray())
            eventuallyDescribe(60_000, { "答えない: ${host.screen()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.row(1) == "ok" && host.row(2) == "$"
            }
            m.close()
        }
    }

    /** プロセス [pid] が開いているイベントキューの fd を、カーネルの側から閉じる（ハンドルを不正にする）。閉じた数を返す */
    private fun closeQueuesFromKernel(m: Machine, pid: Int): Int = m.lock.withLockValue {
        val table = FdTable(checkNotNull(m.kernel.processes[pid]), m.kernel.objects, m.wakeSink)
        val fds = table.entries().keys.filter { table.objectOf(it) is EventQueue }
        fds.forEach { table.close(it) }
        fds.size
    }

    /**
     * キューのハンドルを不正にしてから入力を送る。待ち（poll のキュー側のエラー）か取り出し（BADF）が失敗するが、
     * 不正なハンドルを drop せず（drop はトラップ）に手放し、入力だけを待って続ける（#87、ADR 0087）
     */
    private fun survivesBrokenQueue(program: String, args: List<String>, typed: String, expect: (ScreenHost) -> Boolean) = timeout(limit) {
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val host = ScreenHost()
            val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 16L * 1024 * 1024)
            m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
            for (d in listOf("/bin", "/home")) m.vfs.createDirectory(VfsPath.parse(d))
            for (name in listOf(program, "echo")) m.put("/bin/$name", imageFile("/bin/$name"))
            val pid = m.exec(
                "/bin/$program",
                KernelDrivers.DEFAULT,
                SpawnOptions(args = listOf(program) + args, env = mapOf("PATH" to "/bin", "HOME" to "/home", "PWD" to "/home"), cwd = "/home", fds = SpawnOptions.ROOT_PREOPEN),
            )
            settle(h, m, host, pid)
            assertEquals(1, closeQueuesFromKernel(m, pid), "$program がキューを開いて待っていない")
            m.offerConsoleInput(typed.toByteArray())
            eventuallyDescribe(60_000, { "続かない: ${m.stateOf(pid)}\n${host.screen()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                expect(host)
            }
            settle(h, m, host, pid)
            assertEquals(ProcessState.WAITING_EVENT, m.stateOf(pid), "$program が終わった")
            m.close()
        }
    }

    @Test
    fun `キューのハンドルが不正になってもshは落ちずに入力だけを待つ`() = survivesBrokenQueue("sh", emptyList(), "echo ok\n") { host ->
        host.row(1) == "ok" && host.row(2) == "$"
    }

    @Test
    fun `キューのハンドルが不正になってもnanoは落ちずに入力だけを待つ`() = survivesBrokenQueue("nano", listOf("note.txt"), "hello") { host ->
        host.row(1) == "hello"
    }

    @Test
    fun `viは戻ると代替画面に入り直して全体を描き直し、挿入を続けられる`() = timeout(limit) {
        val store = MachineSaveStore(dir, MachineIdIndex(), "test", modules = modules)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val (saved, pid) = saveRunning(h, store, "vi", listOf("note.txt")) { m, host, _ ->
                assertTrue(host.terminal.alternateScreen)
                m.offerConsoleInput("ihello".toByteArray())
            }
            val (m, host) = restore(h, store, saved)
            eventuallyDescribe(60_000, { "描き直さない: ${host.text()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.row(0) == "hello"
            }
            settle(h, m, host, pid)
            assertTrue(host.text().startsWith("[?1049h[?7l"), host.text())
            assertTrue(host.terminal.alternateScreen)
            assertEquals("~", host.row(1))
            assertEquals("-- INSERT --", host.row(24))
            assertEquals(5 to 0, host.terminal.cursorX to host.terminal.cursorY)
            // 挿入の続きと、Esc の後のコマンドも効く
            m.offerConsoleInput(" world0x".toByteArray())
            eventuallyDescribe(60_000, { "打てない: ${host.screen()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.row(0) == "ello world"
            }
            m.close()
        }
    }

    @Test
    fun `キューのハンドルが不正になってもviは落ちずに入力だけを待つ`() = survivesBrokenQueue("vi", listOf("note.txt"), "ihello") { host ->
        host.row(0) == "hello"
    }

    @Test
    fun `cabi_reallocの要るimportを持つプログラムだけがcabi_reallocをexportし、ほかの export は増えない`() {
        val runtime = EndiveRuntime()
        val realloc = mutableSetOf<String>()
        var checked = 0
        for (dir in listOf("/bin", "/sbin")) {
            val entries = image.readDirectory(image.stat(VfsPath.parse(dir)).node)
            for (entry in entries) {
                val module = runtime.load(imageFile("$dir/${entry.name}"))
                val exports = module.exports.map { it.name }.toSet()
                val needs = module.imports.filter { WasiP1Kibi.needsRealloc(it.module, it.name) }.map { "${it.module}#${it.name}" }
                if (needs.isNotEmpty()) {
                    assertEquals(setOf("memory", "_start", "cabi_realloc"), exports, "$dir/${entry.name} の export（$needs を import する）")
                    realloc += "$dir/${entry.name}"
                } else {
                    // 要らないプログラムには何も足さない（`-rdynamic` は `__stack_pointer` まで足してしまう）
                    assertEquals(setOf("memory", "_start"), exports, "$dir/${entry.name} の export")
                }
                checked++
            }
        }
        // 名前を並べた検査ではないが、取り違え（import がなくなった・増えた）に気づけるよう、今の集合も確かめる
        // /bin/lua は C の lua.wasm（#94 の peripheral・os が `cabi_realloc` を export する。osReallocPrograms ではない）
        assertEquals(setOf("/bin/sh", "/bin/nano", "/bin/ps", "/bin/df", "/bin/mount", "/bin/man", "/bin/lua", "/bin/access", "/bin/lsdev", "/bin/devcall", "/bin/vi", "/bin/less", "/bin/more"), realloc)
        assertTrue(checked > 2, "イメージのプログラムを見ていない")
    }
}
