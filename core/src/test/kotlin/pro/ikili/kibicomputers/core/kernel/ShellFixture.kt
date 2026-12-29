package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import pro.ikili.kibicomputers.core.display.CharWidth
import pro.ikili.kibicomputers.core.display.TextBuffer
import pro.ikili.kibicomputers.core.display.terminal.AnsiTerminal
import pro.ikili.kibicomputers.core.kernel.boot.BootVolume
import pro.ikili.kibicomputers.core.kernel.boot.BootVolumeOpener
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.Process
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** 標準 OS のシェルを動かすテスト（[ShellTest]・[ShellSwapTest]）の、根の FS・画面・動かし方 */
internal object ShellFixture {
    val LIMIT: Duration = Duration.ofSeconds(180)

    class ConsoleHost : MachineHost {
        private val out = ByteArrayOutputStream()

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

        override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
            synchronized(out) { out.write(bytes, 0, bytes.size) }
        }

        fun text(): String = rawText().replace("\r\n", "\n")

        /** CR LF を直さない、端末に出たままの文字列 */
        fun rawText(): String = synchronized(out) { out.toString(Charsets.UTF_8) }
    }

    class Result(val console: String, val exitCode: Int?, val raw: String = "", val swapper: MachineSwapper? = null)

    /** 端末に出した文字列を画面に写したもの。[line] は、カーソルのある行の、カーソルより前 */
    class Screen(raw: String) {
        private val terminal = AnsiTerminal(TextBuffer(COLUMNS, ROWS), 256).also { it.write(raw.toByteArray()) }

        val rows: List<String> = (0 until ROWS).map { row(it, COLUMNS).trimEnd() }.dropLastWhile { it.isEmpty() }
        val line: String = row(terminal.cursorY, terminal.cursorX)

        private fun row(y: Int, end: Int): String = buildString {
            var x = 0
            while (x < end) {
                val cp = terminal.buffer.getCodePoint(x, y)
                appendCodePoint(cp)
                x += if (CharWidth.isWide(cp)) 2 else 1
            }
        }

        private companion object {
            const val COLUMNS = 80

            /** 会話の台本が流れて消えない高さ */
            const val ROWS = 100
        }
    }

    /**
     * 会話的なシェルに打つもの。シェル（[foreground] があれば、引数を空白でつないだものがそれに等しい、前景グループのプロセス）が入力や時計を待っていて、
     * カーソルのある行が [line] になったら [text] を送る。[swap] なら、送る前に台を止め、送った直後（起こされたプロセスが 1 歩も進まないうち）に入れ替える
     */
    class Typed(val text: String, val line: String = "$ ", val foreground: String? = null, val swap: Boolean = false)

    /**
     * [run] の途中で台を入れ替える（#1286）。[plan] が `null` なら、同じ前提（init としてのシェル、根は `disk:root`）で入れ替えずに流す（期待値）。
     *
     * @param dir 世代を書く置き場
     * @param commands 根に足す、イメージのコマンド
     * @param tmpfs `/tmp` をメモリのマウントにする
     * @param freshPrograms `/home/fresh<番号>/args` に置く、毎回中身の違う（共有の表・キャッシュにない）プログラムの数。起こすと、読み込みを待つ
     */
    class Swapping(
        val plan: SwapPlan?,
        val dir: Path,
        val report: SwapReport,
        val fuelPerTick: Long = FUEL_PER_TICK,
        val commands: List<String> = emptyList(),
        val tmpfs: Boolean = false,
        val freshPrograms: Int = 0,
        val typing: List<Typed> = emptyList(),
    )

    /** これまでに作った、中身の違うプログラムの数 */
    private val freshCount = AtomicInteger()

    /** [probe] に、名前だけが違うカスタムセクションを足したもの */
    private fun freshProbe(): ByteArray {
        val name = "fresh-${freshCount.incrementAndGet()}".toByteArray()
        return probe + byteArrayOf(0, (name.size + 1).toByte(), name.size.toByte()) + name
    }

    private const val FUEL_PER_TICK = 10_000_000L

    private val image: ImageFileSystem by lazy { requireNotNull(ImageFileSystem.bundled("os")) { "os.zip がリソースにない" } }

    private val probe: ByteArray by lazy { resource("os-shprobe.wasm") }

    /** RAM の上限を超えて書くとトラップで落ちる、メモリ不足の試し（`oom write <KiB>`・`oom grow <終了コード>`。#1196） */
    private val oom: ByteArray by lazy { resource("oom-wasi.wasm") }

    private fun resource(name: String): ByteArray =
        requireNotNull(ShellFixture::class.java.getResourceAsStream("/kibicomputers/wasm/$name")) { "$name がリソースにない" }.use { it.readBytes() }

    /** 端末の前景グループの、終わっていないプロセス（カーネルロックを自分で取る） */
    fun Machine.foregroundProcesses(): List<Process> = lock.withLockValue {
        val group = consoleTtyLocked().foregroundGroup
        kernel.processes.all().filter { it.groupId == group && !it.state.isTerminal }
    }

    fun imageStat(path: String) = image.stat(VfsPath.parse(path))

    fun imageFile(path: String): ByteArray {
        val stat = imageStat(path)
        val bytes = ByteArray(stat.size.toInt())
        image.read(stat.node, 0, bytes, 0, bytes.size)
        return bytes
    }

    fun Machine.put(path: String, bytes: ByteArray) {
        val f = vfs.open(VfsPath.parse(path), OpenOptions(read = true, write = true, create = true, truncate = true))
        vfs.write(f, bytes, 0, bytes.size)
    }

    /** 書けるメモリの FS に、イメージの `/bin` のプログラムと試しのコマンド、[files] を置く */
    fun root(
        m: Machine,
        files: Map<String, String>,
        fs: TestMemoryFileSystem = TestMemoryFileSystem(),
        source: String = "test:root",
        commands: List<String> = emptyList(),
        tmpfs: Boolean = false,
    ) {
        m.vfs.mount(VfsPath.ROOT, fs, readOnly = false, source = source)
        for (d in listOf("/bin", "/tmp", "/home", "/home/sub")) m.vfs.createDirectory(VfsPath.parse(d))
        if (tmpfs) assertEquals(null, m.mountTmp())
        for (name in listOf("sh", "echo", "true", "false", "kill", "env", "xargs") + commands) m.put("/bin/$name", imageFile("/bin/$name"))
        for (name in listOf("cat", "args", "envget", "exitwith", "errout", "hang", "nap", "rawdie", "rawexit", "noecho", "noechodie", "ttymode", "fgraw")) m.put("/bin/$name", probe)
        m.put("/bin/oom", oom)
        for ((path, text) in files) m.put(path, text.toByteArray())
    }

    /**
     * `/bin/sh` を [args] で動かして終わるまで待つ。[input] はコンソールに打つ行（プロンプトが出るたびに 1 行）。
     * [after] は、シェルが終わった後に、同じマシンで確かめること。
     * [ready] は、[input] の i 行目を打ってよいか（偽の間は、プロンプトが出ていても待つ）。
     * [swapping] があれば、シェルを init にして、途中で台を保存・復元して入れ替える（画面は 1 つのまま）。打つものは [Swapping.typing] で渡す
     */
    fun run(
        args: List<String>,
        files: Map<String, String> = emptyMap(),
        input: List<String> = emptyList(),
        ready: (Int, Machine) -> Boolean = { _, _ -> true },
        program: String = "/bin/sh",
        swapping: Swapping? = null,
        after: (Harness, Machine) -> Unit = { _, _ -> },
    ): Result = timeout(LIMIT) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val host = ConsoleHost()
            val newMachine = { screen: MachineHost ->
                h.machine(fuelPerTick = swapping?.fuelPerTick ?: FUEL_PER_TICK, host = screen, memoryBytes = 16L * 1024 * 1024)
            }
            val swapper = swapping?.plan?.let { MachineSwapper(h, swapping.dir, it, swapping.report, host, newMachine) }
            var m = swapper?.machine ?: newMachine(host)
            if (swapping == null) {
                root(m, files)
            } else {
                // 戻すたびに同じ実体を返す（ディスクのファイルは、保存をまたいで残る）
                val fs = TestMemoryFileSystem()
                h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "root") BootVolume(fs, readOnly = false) else null }
                root(m, files, fs, source = "disk:root", swapping.commands, swapping.tmpfs)
                for (i in 1..swapping.freshPrograms) {
                    m.vfs.createDirectory(VfsPath.parse("/home/fresh$i"))
                    m.put("/home/fresh$i/args", freshProbe())
                }
            }
            val env = mapOf("PATH" to "/bin", "HOME" to "/home")
            val options = SpawnOptions(args = listOf(program.substringAfterLast('/')) + args, env = env, cwd = "/", fds = SpawnOptions.ROOT_PREOPEN)
            // 数え始めは、最初の step より前。止まった台を見るのは poll なので、init の pid を入れるのは後でよい
            swapper?.start()
            val pid = m.exec(program, KernelDrivers.DEFAULT, options)
            if (swapping != null) m.lock.withLockValue { m.kernel.initPid = pid }
            var next = 0
            var seen = 0
            eventuallyDescribe(150_000, { "終わらない: ${host.text()}" }) {
                // tick（TTY の出力を配る）より先に見る。出力が TTY に残ったままの写しも作るため
                if (swapper != null) m = swapper.poll()
                h.scheduler.tick()
                val text = host.text()
                if (next < input.size && text.length > seen && (text.endsWith("$ ") || text.endsWith("> ")) && ready(next, m)) {
                    seen = text.length
                    m.offerConsoleInput((input[next++] + "\n").toByteArray())
                }
                if (swapping != null && next < swapping.typing.size && type(m, pid, host, swapping.typing[next], swapper)) next++
                Thread.sleep(1)
                m.stateOf(pid).isTerminal
            }
            swapper?.finish()
            val exitCode = m.lock.withLockValue { m.kernel.processes[pid]!!.exitCode }
            assertEquals(ProcessState.EXITED, m.stateOf(pid), host.text())
            repeat(5) { h.scheduler.tick() }
            after(h, m)
            Result(host.text(), exitCode, host.rawText(), swapper)
        }
    }

    /** [typed] を打ってよければ打つ。打てたら `true`（見るのと打つのは、同じカーネルロックの区間） */
    private fun type(m: Machine, shell: Int, host: ConsoleHost, typed: Typed, swapper: MachineSwapper?): Boolean = m.lock.withLockValue {
        val tty = m.consoleTtyLocked()
        val foreground = tty.foregroundGroup
        val target = if (typed.foreground == null) {
            m.kernel.processes[shell]?.takeIf { foreground == 0 || foreground == shell }
        } else {
            m.foregroundProcesses().firstOrNull { it.args.joinToString(" ") == typed.foreground }
        }
        val waiting = !m.isQuiesced && target != null && target.state == ProcessState.WAITING_EVENT
        // 復元の後の描き直しも済んでいる（描き直す間のシェルは WAITING_EVENT でない）
        val typing = waiting && tty.inputAvailable == 0 && tty.outputAvailable == 0 && Screen(host.rawText()).line == typed.line
        if (typing) {
            if (typed.swap) swapper?.stopNow("入力 ${typed.text.map { it.code }} の直後")
            m.offerConsoleInput(typed.text.toByteArray())
        }
        typing
    }
}
