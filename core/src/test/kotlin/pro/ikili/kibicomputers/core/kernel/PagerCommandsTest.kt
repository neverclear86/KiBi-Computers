package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.display.CharWidth
import pro.ikili.kibicomputers.core.display.TextBuffer
import pro.ikili.kibicomputers.core.display.terminal.AnsiTerminal
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.time.ManualClock
import pro.ikili.kibicomputers.core.kernel.time.ManualTimerService
import pro.ikili.kibicomputers.core.kernel.tty.TtyMode
import pro.ikili.kibicomputers.core.kernel.vfs.DevFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.DeviceDirectory
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.io.ByteArrayOutputStream
import java.time.Duration
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * `/bin/less`・`/bin/more`（#1193）と `tail -f`（#1193）。
 *
 * ページ送りは TTY の上で `/bin/less` を直に動かして、端末の解釈（`AnsiTerminal`）の画面で確かめる（`ManCommandTest` と同じ）。
 * `tail -f` は手で進める時計で動かし、待っている間に燃料が増えないことと、時計が進んだときだけ書き足しを読むことを確かめる
 */
class PagerCommandsTest {
    private val limit = Duration.ofSeconds(240)
    private val ms = 1_000_000L

    private val image: ImageFileSystem by lazy { requireNotNull(ImageFileSystem.bundled("os")) { "os.zip がリソースにない" } }

    private fun imageFile(path: String): ByteArray {
        val stat = image.stat(VfsPath.parse(path))
        val bytes = ByteArray(stat.size.toInt())
        image.read(stat.node, 0, bytes, 0, bytes.size)
        return bytes
    }

    private fun Machine.put(path: String, bytes: ByteArray) {
        val p = VfsPath.parse(path)
        var parent = VfsPath.ROOT
        for (name in p.toString().trim('/').split('/').dropLast(1)) {
            parent = VfsPath.parse("$parent/$name".replace("//", "/"))
            if (runCatching { vfs.stat(parent) }.isFailure) vfs.createDirectory(parent)
        }
        val f = vfs.open(p, OpenOptions(read = true, write = true, create = true, truncate = true))
        vfs.write(f, bytes, 0, bytes.size)
    }

    private fun Machine.append(path: String, text: String) {
        val f = vfs.open(VfsPath.parse(path), OpenOptions(read = false, write = true, append = true))
        val bytes = text.toByteArray()
        vfs.write(f, bytes, 0, bytes.size)
    }

    private fun Machine.rewrite(path: String, text: String) = put(path, text.toByteArray())

    private fun Machine.setUp(programs: List<String>, files: Map<String, ByteArray>) {
        vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
        for (d in listOf("/bin", "/tmp", "/home", "/dev")) vfs.createDirectory(VfsPath.parse(d))
        vfs.mount(VfsPath.parse("/dev"), DevFileSystem(environment.entropy, DeviceDirectory.of(devices)), readOnly = false, source = "dev")
        for (name in programs) put("/bin/$name", imageFile("/bin/$name"))
        for ((path, bytes) in files) put(path, bytes)
    }

    private fun lines(n: Int): ByteArray = (1..n).joinToString("") { "line $it\n" }.toByteArray()

    private fun spawn(m: Machine, program: String, args: List<String>): Int = m.exec(
        "/bin/$program",
        KernelDrivers.DEFAULT,
        SpawnOptions(args = listOf(program) + args, env = mapOf("PATH" to "/bin", "PWD" to "/"), cwd = "/", fds = SpawnOptions.ROOT_PREOPEN),
    )

    // ---- コンソールに書くだけのもの ----

    private class ConsoleHost : MachineHost {
        private val out = ByteArrayOutputStream()

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

        override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
            synchronized(out) { out.write(bytes, 0, bytes.size) }
        }

        fun text(): String = synchronized(out) { out.toString(Charsets.UTF_8).replace("\r\n", "\n") }
    }

    /** `/bin/sh -c [script]` を動かし、終わるまで待ってコンソールの出力を返す */
    private fun sh(script: String, files: Map<String, ByteArray> = emptyMap()): String = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val host = ConsoleHost()
            val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 32L * 1024 * 1024)
            m.setUp(listOf("sh", "less", "more", "tail", "seq", "cat", "echo", "head"), files)
            val pid = spawn(m, "sh", listOf("-c", script.trimIndent()))
            eventuallyDescribe(200_000, { "終わらない: ${host.text()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                m.stateOf(pid).isTerminal
            }
            repeat(5) { h.scheduler.tick() }
            assertEquals(ProcessState.EXITED, m.stateOf(pid), host.text())
            host.text()
        }
    }

    @Test
    fun `標準出力が端末でなければ、lessはcatと同じに入力をそのまま書く`() {
        val text = sh(
            """
            seq 3 | less | cat
            less /tmp/f | cat
            less /tmp/f /tmp/g | cat
            less /tmp/none 2>&1 | cat; echo ${'$'}?
            more /tmp/f | cat
            """,
            mapOf("/tmp/f" to "a\tb\u001b[0m\n".toByteArray(), "/tmp/g" to "tail".toByteArray()),
        )
        assertEquals("1\n2\n3\na\tb\u001b[0m\na\tb\u001b[0m\ntail" + "less: /tmp/none: No such file or directory\n0\na\tb\u001b[0m\n", text)
    }

    @Test
    fun `標準出力が端末で1画面に収まるなら、送らずに書き、制御文字とタブと不正なUTF-8を直す`() {
        val text = sh(
            """
            echo hi | less
            less /tmp/f
            less /tmp/none 2>&1; echo ${'$'}?
            less 2>&1; echo ${'$'}?
            """,
            mapOf("/tmp/f" to byteArrayOf('a'.code.toByte(), 9, 'b'.code.toByte(), 0x1b, '['.code.toByte(), 'm'.code.toByte(), 0x80.toByte(), 10, 'x'.code.toByte(), 13, 10)),
        )
        assertEquals(
            "hi\na" + " ".repeat(7) + "b^[[m�\nx\nless: /tmp/none: No such file or directory\n1\nless: missing filename\nusage: less [file...]\n2\n",
            text,
        )
    }

    @Test
    fun `tail -fはパイプとファイルでない入力は終わりまで読んで終わり、使い方の誤りは2`() {
        val files = (1..17).map { "/tmp/f$it" }
        val text = sh(
            """
            seq 5 | tail -f -n 2
            tail -f ${files.joinToString(" ")} 2>&1 | head -n 2
            echo ${'$'}?
            """,
            files.associateWith { "x\n".toByteArray() },
        )
        // head は終わっても tail の戻りの値は見ない（$? は head のもの）。使い方の誤りは tail の標準エラー
        assertEquals("4\n5\ntail: too many files to follow\nusage: tail [-f] [-n [+]lines] [file...]\n0\n", text)
    }

    // ---- ページ送り ----

    private class ScreenHost(columns: Int, rows: Int) : MachineHost {
        private val out = ByteArrayOutputStream()
        val terminal = AnsiTerminal(TextBuffer(columns, rows), 256)

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

        override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
            synchronized(this) {
                out.write(bytes, 0, bytes.size)
                terminal.write(bytes)
            }
        }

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

        fun rows(): List<String> = synchronized(this) { (0 until terminal.buffer.height).map { row(it) } }

        /** 行の先頭の桁の色（前景と背景。反転した行は、反転していない行と違う） */
        fun colors(y: Int): Pair<Int, Int> = synchronized(this) { terminal.buffer.getForeground(0, y) to terminal.buffer.getBackground(0, y) }
    }

    private inner class Pager(val h: Harness, val m: Machine, val host: ScreenHost, val pid: Int) {
        fun settle() {
            var last = -1
            var still = 0
            eventuallyDescribe(60_000, { "入力を待たない: ${m.stateOf(pid)}\n${host.rows().joinToString("\n")}" }) {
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

        fun keys(s: String) {
            m.offerConsoleInput(s.toByteArray())
            settle()
        }

        val rows: List<String> get() = host.rows()
        fun screen(): String = rows.joinToString("\n")
        val ttyMode: TtyMode get() = m.lock.withLockValue { m.consoleTtyLocked().mode }
        val finished: Boolean get() = m.stateOf(pid).isTerminal

        fun exitCode(): Int {
            assertEquals(ProcessState.EXITED, m.stateOf(pid))
            return m.lock.withLockValue { m.kernel.processes[pid]!!.exitCode }!!
        }
    }

    private fun pager(
        program: String,
        args: List<String>,
        files: Map<String, ByteArray>,
        columns: Int = 40,
        rows: Int = 10,
        body: Pager.() -> Unit,
    ) = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val host = ScreenHost(columns, rows)
            val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 32L * 1024 * 1024)
            m.resizeConsole(columns, rows)
            m.setUp(listOf("sh", "less", "more", "seq"), files)
            val pid = spawn(m, program, args)
            val p = Pager(h, m, host, pid)
            p.settle()
            p.body()
        }
    }

    @Test
    fun `lessは画面ごとに送り、探して、qで元の画面とモードに戻る`() = pager("less", listOf("/tmp/f"), mapOf("/tmp/f" to lines(60))) {
        assertFalse(ttyMode.canonical)
        assertFalse(ttyMode.signals)
        assertTrue(host.terminal.alternateScreen)
        assertEquals("line 1", rows[0])
        assertEquals("line 9", rows[8])
        assertTrue(rows[9].startsWith("--More--("), screen())
        keys(" ")
        assertEquals("line 10", rows[0])
        // 前向きに探す: 合った行がいちばん上になる。パターンは打っている間、最後の行に出る
        keys("/line 3")
        assertEquals("/line 3", rows[9])
        keys("\u007f")
        assertEquals("/line", rows[9])
        keys("3\r")
        assertEquals("line 30", rows[0])
        keys("n")
        assertEquals("line 31", rows[0])
        keys("N")
        assertEquals("line 30", rows[0])
        // 後ろ向きに探す。Enter だけなら前のパターン
        keys("?line 1\r")
        assertEquals("line 19", rows[0])
        keys("?\r")
        assertEquals("line 18", rows[0])
        // 見つからない・取り消し
        keys("/zzz\r")
        assertEquals("Pattern not found", rows[9])
        assertEquals("line 18", rows[0])
        keys("j")
        assertTrue(rows[9].startsWith("--More--("), screen())
        keys("/ab\u001b")
        assertTrue(rows[9].startsWith("--More--("), screen())
        keys("/ab\u0003")
        assertTrue(rows[9].startsWith("--More--("), screen())
        assertFalse(finished)
        // 大文字を含むパターンは大小を区別する
        keys("g/LINE 5\r")
        assertEquals("Pattern not found", rows[9])
        keys("g/line 5\r")
        assertEquals("line 5", rows[0])
        keys("G")
        assertEquals("(END)", rows[9])
        assertEquals("line 60", rows[8])
        keys("q")
        assertTrue(finished)
        assertEquals(0, exitCode())
        assertFalse(host.terminal.alternateScreen)
        assertEquals(TtyMode.COOKED, ttyMode)
    }

    @Test
    fun `合った行が最後のページの中でも、nは次の一致へ進み、合った行を反転して見せ、終わりでは見つからないと出す`() =
        pager("less", listOf("/tmp/f"), mapOf("/tmp/f" to lines(60))) {
            // 9 行の画面で、最後のページは line 52 から。"line 5" は line 5・line 50〜59 に合う
            keys("/line 5\r")
            assertEquals("line 5", rows[0])
            assertTrue(host.colors(0) != host.colors(8), "合った行が反転していない: ${screen()}")
            assertEquals(host.colors(8), host.colors(5), screen())
            keys("n")
            assertEquals("line 50", rows[0])
            keys("n")
            assertEquals("line 51", rows[0])
            keys("n")
            assertEquals("line 52", rows[0])
            assertTrue(host.colors(0) != host.colors(8), "合った行が反転していない: ${screen()}")
            // ここから先は、いちばん上が動かない（最後のページ）。合った行だけが移る
            for (k in 1..7) {
                keys("n")
                assertEquals("line 52", rows[0])
                assertEquals("line ${52 + k}", rows[k])
                assertTrue(host.colors(k) != host.colors(8), "line ${52 + k} が反転していない: ${screen()}")
                assertEquals(host.colors(8), host.colors(k - 1), "前の行がまだ反転している: ${screen()}")
            }
            // line 59 が最後の一致。もう一度 n を押すと、動かずに知らせる
            keys("n")
            assertEquals("Pattern not found", rows[9], screen())
            assertEquals("line 52", rows[0])
            // 逆向きは、合った行から戻る
            keys("N")
            assertEquals("line 58", rows[6])
            assertTrue(host.colors(6) != host.colors(8), screen())
            // 画面をずらすと反転は外れる
            keys("k")
            assertEquals(host.colors(8), host.colors(6), screen())
            // 同じ位置に戻しても反転は戻らず、次の n は合った行（line 58）でなく、いちばん上（line 52）の次から探す
            keys("j")
            assertEquals("line 52", rows[0])
            assertEquals(host.colors(8), host.colors(6), screen())
            keys("n")
            assertEquals("line 52", rows[0])
            assertTrue(host.colors(1) != host.colors(8), "line 53 が反転していない: ${screen()}")
            assertEquals(host.colors(8), host.colors(6), screen())
            // 描かずに続けて読んだキー（ずらして戻す）でも忘れる
            keys("kj")
            assertEquals(host.colors(8), host.colors(1), screen())
            keys("q")
            assertTrue(finished)
        }

    @Test
    fun `lessは幅で折り、タブ・制御文字を直して画面に出す`() = pager(
        "less",
        listOf("/tmp/f"),
        // 100 桁の行 → 40・40・20 桁。2 行目は ESC を含む
        mapOf("/tmp/f" to ("x".repeat(100) + "\n\u001b[31mred\tz\n" + (1..20).joinToString("") { "n$it\n" }).toByteArray()),
    ) {
        assertEquals("x".repeat(40), rows[0])
        assertEquals("x".repeat(40), rows[1])
        assertEquals("x".repeat(20), rows[2])
        assertEquals("^[[31mred" + " ".repeat(7) + "z", rows[3])
        assertEquals("n1", rows[4])
        keys("q")
        assertTrue(finished)
    }

    @Test
    fun `パイプで受けた本文も、dev ttyからキーを読んで送れる`() = pager("sh", listOf("-c", "seq 100 | less"), emptyMap()) {
        assertTrue(host.terminal.alternateScreen, screen())
        assertEquals("1", rows[0])
        assertEquals("9", rows[8])
        keys(" ")
        assertEquals("10", rows[0])
        keys("/55\r")
        assertEquals("55", rows[0])
        keys("q")
        assertTrue(finished)
        assertEquals(0, exitCode())
        assertFalse(host.terminal.alternateScreen)
        assertEquals(TtyMode.COOKED, ttyMode)
    }

    @Test
    fun `moreは最後の行を見せたら自分で閉じ、最後の画面を元の画面に残す`() = pager("more", listOf("/tmp/f"), mapOf("/tmp/f" to lines(60))) {
        assertTrue(host.terminal.alternateScreen)
        assertEquals("line 1", rows[0])
        repeat(10) { if (!finished) keys(" ") }
        assertTrue(finished, screen())
        assertEquals(0, exitCode())
        assertFalse(host.terminal.alternateScreen)
        assertEquals(TtyMode.COOKED, ttyMode)
        // 最後の画面（9 行）が元の画面にある
        assertTrue(rows.contains("line 52"), screen())
        assertEquals("line 60", rows.last { it.startsWith("line ") })
        assertFalse(rows.contains("line 51"), screen())
    }

    @Test
    fun `lessは名前がmoreでなければ最後まで送っても閉じない`() = pager("less", listOf("/tmp/f"), mapOf("/tmp/f" to lines(60))) {
        keys("G")
        assertFalse(finished)
        assertEquals("(END)", rows[9])
        keys("q")
        assertTrue(finished)
    }

    // ---- tail -f ----

    @Test
    fun `tail -fは書き足しを時計で待ち、待つ間は燃料を使わず、短くなったら読み直す`() = timeout(limit) {
        val clock = ManualClock()
        val timers = ManualTimerService(clock)
        Harness(execRuntime = EndiveRuntime(), timers = timers).use { h ->
            val host = ConsoleHost()
            val env = MachineEnvironment.builder().clock(clock).build()
            val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 32L * 1024 * 1024, environment = env)
            m.setUp(listOf("tail"), mapOf("/tmp/f" to "1\n2\n3\n".toByteArray()))
            val pid = spawn(m, "tail", listOf("-f", "-n", "2", "/tmp/f"))

            fun waiting() = m.stateOf(pid) == ProcessState.WAITING_EVENT && m.isAtWaitPoint
            fun settleOutput(expected: String) = eventuallyDescribe(60_000, { "出力が合わない: [${host.text()}] ${m.stateOf(pid)}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.text() == expected && waiting()
            }

            settleOutput("2\n3\n")
            // 待っている間は、tick を何回回しても燃料は増えない（時計の待ち。G1）
            val fuel0 = h.scheduler.fuelConsumedTotal
            repeat(300) { h.scheduler.tick() }
            assertEquals(fuel0, h.scheduler.fuelConsumedTotal, "待っている間に燃料を使った")
            assertTrue(waiting())
            assertTrue(timers.pending >= 1, "時計の待ちがない")

            // 書き足しても、時計が進むまでは読まない
            m.append("/tmp/f", "4\n5\n")
            repeat(50) { h.scheduler.tick() }
            assertEquals("2\n3\n", host.text())
            assertEquals(fuel0, h.scheduler.fuelConsumedTotal)
            timers.advance(1_000 * ms)
            settleOutput("2\n3\n4\n5\n")
            val woke = h.scheduler.fuelConsumedTotal - fuel0
            assertTrue(woke < 5_000_000, "1 回起きた分が大きすぎる: $woke")
            // 書き足しがなければ、また待つ（起きて読むだけ）
            timers.advance(1_000 * ms)
            settleOutput("2\n3\n4\n5\n")

            // 短くなったら知らせて、先頭から読み直す
            m.rewrite("/tmp/f", "x\n")
            timers.advance(1_000 * ms)
            settleOutput("2\n3\n4\n5\ntail: /tmp/f: file truncated\nx\n")
        }
    }

    @Test
    fun `tail -fは2つ以上のファイルでは、出す先が変わるときに見出しを書く`() = timeout(limit) {
        val clock = ManualClock()
        val timers = ManualTimerService(clock)
        Harness(execRuntime = EndiveRuntime(), timers = timers).use { h ->
            val host = ConsoleHost()
            val env = MachineEnvironment.builder().clock(clock).build()
            val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 32L * 1024 * 1024, environment = env)
            m.setUp(listOf("tail"), mapOf("/tmp/a" to "a1\n".toByteArray(), "/tmp/b" to "b1\n".toByteArray()))
            val pid = spawn(m, "tail", listOf("-f", "/tmp/a", "/tmp/b"))

            fun settleOutput(expected: String) = eventuallyDescribe(60_000, { "出力が合わない: [${host.text()}]" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                host.text() == expected && m.stateOf(pid) == ProcessState.WAITING_EVENT && m.isAtWaitPoint
            }

            val first = "==> /tmp/a <==\na1\n\n==> /tmp/b <==\nb1\n"
            settleOutput(first)
            // 最後に書いたのは b。b に足されても見出しは要らない。a に足されると見出しを書く
            m.append("/tmp/b", "b2\n")
            timers.advance(1_000 * ms)
            settleOutput(first + "b2\n")
            m.append("/tmp/a", "a2\n")
            timers.advance(1_000 * ms)
            settleOutput(first + "b2\n\n==> /tmp/a <==\na2\n")
        }
    }
}
