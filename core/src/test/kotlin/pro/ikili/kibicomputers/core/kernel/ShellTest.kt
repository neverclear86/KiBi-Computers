package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.KillResult
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.FileType
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.io.ByteArrayOutputStream
import java.time.Duration
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 標準 OS のシェル `/bin/sh`（#101）を、カーネルの上で動かして確かめる。
 * 外のコマンドには、イメージの `echo`・`true`・`false` と、`os/test/shprobe.zig`（`cat`・`args`・`envget`・`exitwith`・`errout`・`hang`・`nap`）を使う
 */
class ShellTest {
    private val limit = Duration.ofSeconds(180)

    private class ConsoleHost : MachineHost {
        private val out = ByteArrayOutputStream()

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

        override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
            synchronized(out) { out.write(bytes, 0, bytes.size) }
        }

        fun text(): String = rawText().replace("\r\n", "\n")

        /** CR LF を直さない、端末に出たままの文字列 */
        fun rawText(): String = synchronized(out) { out.toString(Charsets.UTF_8) }
    }

    private class Result(val console: String, val exitCode: Int?, val raw: String = "")

    private val image: ImageFileSystem by lazy { requireNotNull(ImageFileSystem.bundled("os")) { "os.zip がリソースにない" } }

    private val probe: ByteArray by lazy {
        requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/os-shprobe.wasm")) { "os-shprobe.wasm がリソースにない" }
            .use { it.readBytes() }
    }

    /** RAM の上限を超えて書くとトラップで落ちる、メモリ不足の試し（`oom write <KiB>`・`oom grow <終了コード>`。#1196） */
    private val oom: ByteArray by lazy {
        requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/oom-wasi.wasm")) { "oom-wasi.wasm がリソースにない" }
            .use { it.readBytes() }
    }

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

    /** 書けるメモリの FS に、イメージの `/bin` のプログラムと試しのコマンド、[files] を置く */
    private fun root(m: Machine, files: Map<String, String>) {
        m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
        for (d in listOf("/bin", "/tmp", "/home", "/home/sub")) m.vfs.createDirectory(VfsPath.parse(d))
        for (name in listOf("sh", "echo", "true", "false", "kill", "env", "xargs")) m.put("/bin/$name", imageFile("/bin/$name"))
        for (name in listOf("cat", "args", "envget", "exitwith", "errout", "hang", "nap", "rawdie", "rawexit", "ttymode", "fgother", "fgraw")) m.put("/bin/$name", probe)
        m.put("/bin/oom", oom)
        for ((path, text) in files) m.put(path, text.toByteArray())
    }

    /**
     * `/bin/sh` を [args] で動かして終わるまで待つ。[input] はコンソールに打つ行（プロンプトが出るたびに 1 行）。
     * [after] は、シェルが終わった後に、同じマシンで確かめること。
     * [ready] は、[input] の i 行目を打ってよいか（偽の間は、プロンプトが出ていても待つ）
     */
    private fun run(
        args: List<String>,
        files: Map<String, String> = emptyMap(),
        input: List<String> = emptyList(),
        ready: (Int, Machine) -> Boolean = { _, _ -> true },
        program: String = "/bin/sh",
        after: (Harness, Machine) -> Unit = { _, _ -> },
    ): Result = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val host = ConsoleHost()
            val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 16L * 1024 * 1024)
            root(m, files)
            val env = mapOf("PATH" to "/bin", "HOME" to "/home")
            val pid = m.exec(program, KernelDrivers.DEFAULT, SpawnOptions(args = listOf(program.substringAfterLast('/')) + args, env = env, cwd = "/", fds = SpawnOptions.ROOT_PREOPEN))
            var next = 0
            var seen = 0
            eventuallyDescribe(150_000, { "終わらない: ${host.text()}" }) {
                h.scheduler.tick()
                val text = host.text()
                if (next < input.size && text.length > seen && (text.endsWith("$ ") || text.endsWith("> ")) && ready(next, m)) {
                    seen = text.length
                    m.offerConsoleInput((input[next++] + "\n").toByteArray())
                }
                Thread.sleep(1)
                m.stateOf(pid).isTerminal
            }
            val exitCode = m.lock.withLockValue { m.kernel.processes[pid]!!.exitCode }
            assertEquals(ProcessState.EXITED, m.stateOf(pid), host.text())
            repeat(5) { h.scheduler.tick() }
            after(h, m)
            Result(host.text(), exitCode, host.rawText())
        }
    }

    /**
     * [script] を `sh -c` で動かし、終わるまでに使った燃料を、1 tick [perTick] の何 tick 分かで返す。
     * 燃料を待って止まったときだけ tick を進めるので、遅い環境でも数は揺れない（1 tick 分の誤差まで）
     */
    private fun fuelTicks(script: String, perTick: Long = 1_000_000): Int = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val host = ConsoleHost()
            val m = h.machine(fuelPerTick = perTick, host = host, memoryBytes = 16L * 1024 * 1024)
            root(m, emptyMap())
            val pid = m.exec("/bin/sh", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("sh", "-c", script), env = mapOf("PATH" to "/bin"), cwd = "/", fds = SpawnOptions.ROOT_PREOPEN))
            var ticks = 0
            while (!m.stateOf(pid).isTerminal) {
                h.scheduler.tick()
                ticks++
                eventuallyDescribe(150_000, { "終わらない: ${host.text()}" }) {
                    when (m.stateOf(pid)) {
                        // この tick の燃料を受け取ってから（補充した tick が今）、また燃料を待っている
                        ProcessState.WAITING_FUEL -> m.lock.withLockValue { m.fuelAccount.lastRefillTick == h.scheduler.now }
                        ProcessState.RUNNABLE -> m.lock.withLockValue {
                            val rt = m.rt(pid)
                            m.fuelAccount.lastRefillTick == h.scheduler.now &&
                                rt.thread == null && rt.waitSet == null && rt.process.asyncStack?.isEmpty == false
                        }
                        else -> m.stateOf(pid).isTerminal
                    }
                }
            }
            assertEquals(ProcessState.EXITED, m.stateOf(pid), host.text())
            ticks
        }
    }

    private fun sh(script: String, files: Map<String, String> = emptyMap()): Result = run(listOf("-c", script.trimIndent()), files)

    private fun assertOutput(expected: String, script: String, files: Map<String, String> = emptyMap()) {
        val r = sh(script, files)
        assertEquals(expected.trimIndent() + "\n", r.console, "script:\n${script.trimIndent()}")
    }

    @Test
    fun `同梱イメージosにbin_shが入る`() {
        assertEquals(FileType.REGULAR_FILE, image.stat(VfsPath.parse("/bin/sh")).type)
    }

    @Test
    fun `コマンドの実行と引数と引用`() {
        assertOutput(
            """
            <a> <b c> <d e> <f g> <h"i> <$\> <x>
            <> <a b>
            <*> <~> </home/x> <a~>
            hello, world
            built-in and
            external
            """,
            """
            args a "b c" 'd e' f\ g 'h"i' "\$\\" x
            args "" "a ""b"
            args '*' "~" ~/x a~
            echo hello, world
            echo built-in and; /bin/echo external
            """,
        )
    }

    @Test
    fun `パイプとリダイレクト`() {
        assertOutput(
            """
            one
            one
            two
            to stderr
            via pipe
            three stages
            from file
            here 42
            literal ${'$'}x
            	keep tab
            strip
            in group
            after
            """,
            """
            echo one >/tmp/a
            cat /tmp/a
            echo two >>/tmp/a
            cat </tmp/a
            errout to stderr 2>&1 | cat
            echo via pipe | cat | cat
            /bin/echo three stages | cat | cat
            echo from file >/tmp/b; cat /tmp/b | cat
            x=42
            cat <<EOF
            here ${'$'}x
            EOF
            cat <<'EOF'
            literal ${'$'}x
            EOF
            cat <<EOF
            	keep tab
            EOF
            cat <<-EOF
            		strip
            	EOF
            { echo in group; } >/tmp/c
            cat /tmp/c
            echo hidden >/tmp/null 2>&1 && echo after
            """,
        )
    }

    @Test
    fun `変数と環境変数と終了コード`() {
        assertOutput(
            """
            v=1 w=
            1 0 127
            FOO=bar
            ONLY=temp
            ONLY unset
            NOT unset
            def set alt
            3 file.tar gz file
            7 15 1
            2 <a b> <c>
            2 c
            0
            exit 5
            """,
            """
            v=1; echo "v=${'$'}v w=${'$'}w"
            false; a=${'$'}?; true; b=${'$'}?; nosuchcmd 2>/tmp/null; echo ${'$'}a ${'$'}b ${'$'}?
            export FOO=bar; envget FOO
            ONLY=temp envget ONLY; envget ONLY
            NOT=1; envget NOT
            x=set; echo ${'$'}{none:-def} ${'$'}{x:-def} ${'$'}{x:+alt}
            f=file.tar.gz; echo ${'$'}{#x} ${'$'}{f%.*} ${'$'}{f##*.} ${'$'}{f%%.*}
            echo ${'$'}((1+2*3)) ${'$'}(( (1+2) * 5 )) ${'$'}((10 > 3 && 2 != 3))
            set -- "a b" c; echo ${'$'}# "<${'$'}1>" "<${'$'}2>"
            shift; echo ${'$'}((${'$'}# + 1)) ${'$'}1
            unset x; echo ${'$'}{#x}
            exitwith 5; echo exit ${'$'}?
            """,
        )
    }

    @Test
    fun `if・for・while・case・関数`() {
        assertOutput(
            """
            two
            a-1 b-1 c-1
            0 1 2
            3 2 1
            fruit veg other
            hello Ann 2
            120
            local inner
            after outer
            1 3
            ret 4
            """,
            """
            n=2
            if [ ${'$'}n -eq 1 ]; then echo one
            elif [ ${'$'}n = 2 ]; then echo two
            else echo many; fi
            s=; for x in a b c; do s="${'$'}s ${'$'}x-1"; done; echo ${'$'}s
            s=; i=0; while [ ${'$'}i -lt 3 ]; do s="${'$'}s ${'$'}i"; i=${'$'}((i+1)); done; echo ${'$'}s
            s=; until [ ${'$'}i -eq 0 ]; do s="${'$'}s ${'$'}i"; i=${'$'}((i-1)); done; echo ${'$'}s
            s=
            for w in apple carrot rock; do
              case ${'$'}w in
                apple|pear) s="${'$'}s fruit" ;;
                car*) s="${'$'}s veg" ;;
                *) s="${'$'}s other"
              esac
            done
            echo ${'$'}s
            greet() { echo "hello ${'$'}1 ${'$'}#"; }
            greet Ann x
            fact() {
              if [ ${'$'}1 -le 1 ]; then echo 1; return; fi
              echo ${'$'}(( ${'$'}1 * ${'$'}(fact ${'$'}((${'$'}1 - 1))) ))
            }
            fact 5
            v=outer; f() { local v=inner; echo local ${'$'}v; }; f; echo after ${'$'}v
            s=; for i in 1 2 3 4; do [ ${'$'}i = 2 ] && continue; s="${'$'}s ${'$'}i"; [ ${'$'}i = 3 ] && break; done; echo ${'$'}s
            r() { return 4; }; r; echo ret ${'$'}?
            """,
        )
    }

    @Test
    fun `コマンド置換とサブシェル`() {
        assertOutput(
            """
            [inner] [/home/sub]
            nested: x-y
            back tick
            sub 1 /home
            out=
            hidden=secret
            multi
            line
            status 1
            same
            fn x
            y=1 z=2
            """,
            """
            cd /home/sub
            echo "[${'$'}(echo inner)]" "[${'$'}(pwd)]"
            cd ..
            echo "nested: ${'$'}(echo ${'$'}(echo x)-y)"
            echo `echo back` tick
            (cd /tmp; x=1; echo sub ${'$'}x ${'$'}OLDPWD); echo "out=${'$'}x"
            s=secret; echo "hidden=${'$'}(echo ${'$'}s | cat)"
            printf 'multi\nline\n' | cat
            false; (echo status ${'$'}?) | cat; [ ${'$'}${'$'} = ${'$'}(echo ${'$'}${'$'} | cat) ] && echo same
            f() { echo fn ${'$'}1; }; f x | cat
            y=1; export z=2; { echo y=${'$'}y z=${'$'}z; } | cat
            """,
        )
    }

    @Test
    fun `スクリプトの実行`() {
        val files = mapOf(
            "/home/s.sh" to "echo script \"\$0\" \"\$1\" \$#\nexit 3\n",
            "/home/run" to "#!/bin/sh\necho shebang \$1\n",
            "/home/plain" to "echo plain \$*\n",
            "/home/lib.sh" to "LIBVAR=loaded\nlibf() { echo libf \$1; }\n",
        )
        assertOutput(
            """
            script /home/s.sh a 2
            status 3
            shebang one
            plain p q
            loaded
            libf z
            """,
            """
            sh /home/s.sh a b; echo status ${'$'}?
            /home/run one
            cd /home; ./plain p q
            . /home/lib.sh; echo ${'$'}LIBVAR; libf z
            """,
            files,
        )
        // ファイルを引数にしたシェルと、終了コード
        val r = run(listOf("/home/s.sh", "x"), files)
        assertEquals("script /home/s.sh x 1\n", r.console)
        assertEquals(3, r.exitCode)
        // set -e は失敗で止まる
        val e = sh("set -e; echo before; false; echo after")
        assertEquals("before\n", e.console)
        assertEquals(1, e.exitCode)
    }

    @Test
    fun `誤り`() {
        val nf = sh("nosuch arg; echo \$?")
        assertEquals("sh: nosuch: not found\n127\n", nf.console)
        val syn = sh("echo ok; if then")
        assertTrue(syn.console.contains("syntax error"), syn.console)
        assertEquals(2, syn.exitCode)
        val unset = sh("echo \${nope:?missing}; echo not reached")
        assertEquals("sh: nope: missing\n", unset.console)
        assertEquals(1, unset.exitCode)
    }

    @Test
    fun `パス名の展開と後ろのジョブ`() {
        val files = mapOf("/tmp/a.txt" to "", "/tmp/b.txt" to "", "/tmp/c.log" to "")
        assertOutput(
            """
            /tmp/a.txt /tmp/b.txt
            /tmp/*.none
            a.txt b.txt c.log
            *.txt
            bg done
            """,
            """
            echo /tmp/*.txt
            echo /tmp/*.none
            cd /tmp; echo *
            echo "*.txt"
            echo bg >/tmp/bg & wait; cat /tmp/bg | { read v; echo ${'$'}v done; }
            """,
            files,
        )
    }

    @Test
    fun `jobsは後ろのジョブの番号・状態・コマンドを書く`() {
        val d = "${'$'}"
        val long = "echo " + "x".repeat(100)
        assertOutput(
            """
            [1] Exit 3  exitwith 3
            [2] Done  true
            [3] Running  hang &
            [4] Done  ${"echo " + "x".repeat(72)}...
            again
            [1] Exit 3  exitwith 3
            pids ok
            long ok
            sh: jobs: %1: job specs are not supported
            2
            dashdash 0
            sh: jobs: -l: job specs are not supported
            2
            """,
            """
            exitwith 3 &
            true &
            hang & h=$d!
            $long >/tmp/out &
            while :; do
                jobs >/tmp/j; n=0
                while read l; do case ${d}l in *Running*) n=${d}((n+1));; esac; done </tmp/j
                [ ${d}n = 1 ] && break
            done
            cat /tmp/j
            echo again
            jobs >/tmp/j
            read first </tmp/j; echo "${d}first"
            jobs -p >/tmp/p; { read a; read b; read c; } </tmp/p; [ ${d}c = ${d}h ] && echo pids ok
            jobs -l >/tmp/l; while read l; do case ${d}l in "[3] ${d}h Running  hang &") echo long ok;; esac; done </tmp/l
            jobs %1; echo ${d}?
            jobs -- >/tmp/j; echo dashdash ${d}?
            jobs -- -l; echo ${d}?
            kill ${d}h; wait ${d}h
            """,
        )
    }

    @Test
    fun `会話的なシェルのjobsは、終わったと書いたジョブを片付ける`() {
        // #492: 同じ行の中で終わったジョブを使う（wait で表を空にしない。プロンプトでの知らせも挟まらない）。
        // Done と書くまで jobs を回し、書いた後の jobs が何も書かないことを確かめる
        val d = "${'$'}"
        val line = "true & while :; do jobs >/tmp/j; read l </tmp/j; case ${d}l in *Done*) break;; esac; done; " +
            "cat /tmp/j; jobs; jobs; echo end"
        val r = run(emptyList(), input = listOf("hang &", "jobs", "kill ${d}!; wait", line, "exit"))
        val text = r.console.replace(Regex(" *\r\u001b\\[K\r\u001b\\[J"), "")
        assertTrue(text.contains("[1] Running  hang &\n"), text)
        assertTrue(text.contains("\n[1] Done  true\nend\n$ exit"), text)
        // 片付けたものは、プロンプトの前にもう一度知らせない
        assertEquals(1, Regex("Done  true").findAll(text).count(), text)
    }

    @Test
    fun `会話的なシェルは、終わったジョブをコマンド付きでプロンプトの前に知らせる`() {
        // #492: 知らせも jobs と同じ形にする。
        // #497: ジョブが終わったのをカーネルで確かめてから次の行を打つ（時間に頼らない）
        val exited = { i: Int, m: Machine ->
            i != 1 || m.lock.withLockValue {
                m.kernel.processes.all().none { it.args.firstOrNull() == "exitwith" && !it.state.isTerminal }
            }
        }
        val r = run(emptyList(), input = listOf("exitwith 3 &", "echo end", "exit"), ready = exited)
        val text = r.console.replace(Regex(" *\r\u001b\\[K\r\u001b\\[J"), "")
        assertTrue(text.contains("[1] Exit 3  exitwith 3\n"), text)
    }

    private fun catRunning(m: Machine): Boolean = m.lock.withLockValue {
        m.kernel.processes.all().any { it.args.firstOrNull() == "cat" }
    }

    @Test
    fun `会話的なシェルでは、Ctrl+Cは前景の子だけを止める`() = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val host = ConsoleHost()
            val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 16L * 1024 * 1024)
            root(m, emptyMap())
            val pid = m.exec("/bin/sh", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("sh"), env = mapOf("PATH" to "/bin"), fds = SpawnOptions.ROOT_PREOPEN))
            var step = 0
            var lastSent = 0L
            eventuallyDescribe(150_000, { "終わらない: ${host.text()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                val text = host.text()
                val now = System.nanoTime()
                when {
                    step == 0 && text.endsWith("$ ") -> {
                        m.offerConsoleInput("cat\n".toByteArray())
                        step = 1
                    }
                    // cat が前景になるまで、Ctrl+C を何度か送る（シェルは無視する）。
                    // cat を打った直後はまだ「$ 」で終わっているので、cat が実際に起動するまで次へ進めない
                    step == 1 && lastSent == 0L && !catRunning(m) -> Unit
                    step == 1 && !text.endsWith("$ ") && now - lastSent > 200_000_000 -> {
                        m.offerConsoleInput(byteArrayOf(3))
                        lastSent = now
                    }
                    step == 1 && lastSent != 0L && text.endsWith("$ ") -> {
                        m.offerConsoleInput("echo after ${'$'}?\n".toByteArray())
                        step = 2
                    }
                    step == 2 && text.contains("after ") && text.endsWith("$ ") -> {
                        m.offerConsoleInput("exit\n".toByteArray())
                        step = 3
                    }
                }
                m.stateOf(pid).isTerminal
            }
            assertTrue(host.text().contains("after 130\n"), host.text())
            // Ctrl+C で止めたことは、打った人が分かっているので知らせない（#1196）
            assertFalse(host.text().contains("sh: "), host.text())
        }
    }

    @Test
    fun `会話的なシェルは、前面のコマンドがCtrl+Cで止まったら打った行の残りを捨てる`() = timeout(limit) {
        // #1275: ループの次の周・`;` の後ろ・関数やパイプラインの残りを動かさず、Ctrl+C 1 回でプロンプトに戻る。
        // `while sleep …` の形は、条件の失敗で抜けて直す前も 1 回で止まるので、使わない
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val host = ConsoleHost()
            val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 32L * 1024 * 1024)
            root(m, emptyMap())
            m.put("/bin/sleep", imageFile("/bin/sleep"))
            m.put("/bin/grep", imageFile("/bin/grep"))
            val pid = m.exec("/bin/sh", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("sh"), env = mapOf("PATH" to "/bin"), fds = SpawnOptions.ROOT_PREOPEN))
            val d = "${'$'}"
            fun live() = m.lock.withLockValue { m.kernel.processes.all().filter { !it.state.isTerminal }.map { it.pid to it.args } }
            fun step(describe: () -> String, done: () -> Boolean) = eventuallyDescribe(150_000, describe) {
                h.scheduler.tick()
                Thread.sleep(1)
                done()
            }
            fun awaitPrompt(seen: Int, line: String) = step({ "プロンプトに戻らない: $line / ${live()}\n${host.text()}" }) {
                host.text().let { it.length > seen && it.endsWith("$ ") }
            }

            fun send(line: String) = m.offerConsoleInput("$line\n".toByteArray())

            /** [line] を打ち、次のプロンプトまでに出た文字を返す */
            fun type(line: String): String {
                val seen = host.text().length
                send(line)
                awaitPrompt(seen, line)
                return host.text().substring(seen)
            }

            /** 前面が [target]（引数を空白でつないだもの）になったのを確かめてから、[key] を 1 回だけ送る */
            fun press(line: String, target: String, key: Byte) = step({ "$target が前面にならない: $line / ${live()}\n${host.text()}" }) {
                m.lock.withLockValue {
                    val fg = m.kernel.processes[m.consoleTtyLocked().foregroundPid]
                    val ready = fg != null && !fg.state.isTerminal && fg.args.joinToString(" ") == target
                    if (ready) m.offerConsoleInput(byteArrayOf(key))
                    ready
                }
            }

            fun interrupt(line: String, target: String, status: Int = 130, key: Byte = 3) {
                val seen = host.text().length
                send(line)
                press(line, target, key)
                awaitPrompt(seen, line)
                assertEquals(listOf(pid), live().map { it.first }, "$line: ${live()}")
                val out = type("echo st=$d?")
                assertTrue(out.contains("st=$status\n"), "$line: $out")
            }

            step({ "プロンプトが出ない: ${host.text()}" }) { host.text().endsWith("$ ") }
            // 打った行のエコーと区別できるよう、残りが出すはずの文字は引用符で分けて書く（出力は notyet）
            val rest = "echo no\"tyet\""
            interrupt("while true; do sleep 1000; done; $rest", "sleep 1000")
            interrupt("for i in 1 2 3; do sleep 1000; $rest; done", "sleep 1000")
            interrupt("sleep 1000; $rest", "sleep 1000")
            interrupt("f() { while true; do sleep 1000; done; $rest; }; f; $rest", "sleep 1000")
            interrupt("while true; do x=$d(sleep 1000); $rest; done", "sleep 1000")
            interrupt("while true; do sleep 1000 | cat; $rest; done", "cat")
            // 最後の段が先に 0 で終わり、前面がまだ動いている段に移っても同じ
            interrupt("while true; do sleep 1000 | true; $rest; done", "sleep 1000")
            // シェルの中で動かす段の展開、子で動かす段の展開の途中で止めても、ほかの段を残さない
            interrupt("echo $d(sleep 1000) | cat; $rest", "sleep 1000")
            interrupt("sleep 1000 | cat $d(sleep 1001); $rest", "sleep 1001")
            // シェルの中のリダイレクトの語・ヒアドキュメントの展開の途中で止めても、シェル自身の fd を戻す。
            // 戻らなければ、後の `echo` の出力やプロンプト（標準エラー出力）が、ファイルに入る
            interrupt("echo x >/tmp/f 2>$d(sleep 1000); $rest", "sleep 1000")
            interrupt("echo x 2>/tmp/e >$d(sleep 1000); $rest", "sleep 1000")
            interrupt("{ echo x; } >/tmp/f 2>$d(sleep 1000); $rest", "sleep 1000")
            interrupt("g() { echo x; }; g >/tmp/f 2>$d(sleep 1000); $rest", "sleep 1000")
            interrupt("v=1 >/tmp/f 2>$d(sleep 1000); $rest", "sleep 1000")
            interrupt("echo x >/tmp/f <<E\n$d(sleep 1000)\nE", "sleep 1000")
            // 途中の段の大きい出力（ためる上限の 64 KiB より大きい）の空きを待つ間に止めても、後のシェルの中の段を動かさない
            type("x=a; for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14; do x=$d{x}$d{x}; done")
            type("y=$d{x}$d{x}$d{x}$d{x}$d{x}$d{x}$d{x}$d{x}")
            interrupt("echo \"${d}y\" | hang | echo $d(sleep 1000); $rest", "hang")
            interrupt("echo \"${d}y\" | hang | $rest", "hang")
            // 空きを待つ間に子へ渡した前景は、後の段の展開の子へ渡し直せる（渡せないと Ctrl+C が届かない）
            interrupt("echo \"${d}y\" | grep zzz | echo $d(sleep 1000); $rest", "sleep 1000")
            // スクリプトは今までどおり丸ごと止まり、呼んだ行の残りも捨てる
            interrupt("sh -c 'while true; do sleep 1000; done; $rest'; $rest", "sleep 1000")
            // Ctrl+\ は 131
            interrupt("while true; do sleep 1000; $rest; done", "sleep 1000", status = 131, key = 0x1c)
            // `set -e` でも、会話的なシェルは終わらない
            type("set -e")
            interrupt("sleep 1000; $rest", "sleep 1000")
            type("set +e")
            assertFalse(host.text().contains("notyet"), host.text())
            // `exec` は置き換えなので、止まっても今までどおりシェルが終わる
            send("exec sleep 1000; $rest")
            press("exec", "sleep 1000", 3)
            step({ "シェルが終わらない: ${live()}\n${host.text()}" }) { m.stateOf(pid).isTerminal }
            assertEquals(130, m.lock.withLockValue { m.kernel.processes[pid]!!.exitCode })
        }
    }

    @Test
    fun `会話的なシェルは、前景の子がシグナルで止まると理由と終了コードを1行で出す`() {
        // #1196: 子が自分にシグナルを送るので、決まった順で起きる（時間に頼らない）
        val d = "${'$'}"
        val r = run(
            emptyList(),
            input = listOf(
                "sh -c 'kill -s TERM ${d}${d}'; echo st ${d}?",
                "sh -c 'kill -9 ${d}${d}'; echo st ${d}?",
                // QUIT と INT で止まった前面の子は打った行の残りを捨てる（#1275）ので、`$?` は次の行で見る
                "sh -c 'kill -s QUIT ${d}${d}'",
                "echo st ${d}?",
                // Ctrl+C と同じ INT は知らせない
                "sh -c 'kill -s INT ${d}${d}'",
                "echo st ${d}?",
                // パイプラインは 1 行だけ: 最後の段が異常ならそれを、でなければ異常で終わった段を
                "sh -c 'kill -9 ${d}${d}' | sh -c 'kill -s TERM ${d}${d}'; echo st ${d}?",
                "sh -c 'kill -9 ${d}${d}' | cat; echo st ${d}?",
                // 子のシェル（会話的でない）は知らせない。子のシェルの最後のコマンドは echo なので、外のシェルには exited(0) に見え、外も知らせない
                "sh -c \"sh -c 'kill -9 \\${d}\\${d}'; echo inner \\${d}?\"; echo st ${d}?",
                // 括弧の中が外のプログラム 1 つなら、括弧を外して直に起こすので、外のシェルが知らせる
                "( sh -c 'kill -9 ${d}${d}' ); echo st ${d}?",
                // 中が並びなら子のシェルで動く。中の子が落ちても、子のシェルは会話的でないので知らせず、外のシェルには exited(143)（中の子の SIGTERM の終了コード）に見える
                "( true; sh -c 'kill -s TERM ${d}${d}' ); echo st ${d}?",
                // コマンド置換の子も知らせない
                "x=${d}(sh -c 'kill -9 ${d}${d}'); echo st ${d}?",
                "exit",
            ),
        )
        val text = r.console
        assertTrue(text.contains("\nsh: terminated by SIGTERM (exit 143)\nst 143\n"), text)
        assertTrue(text.contains("\nsh: killed by SIGKILL (exit 137)\nst 137\n"), text)
        assertTrue(text.contains("\nsh: quit by SIGQUIT (exit 131)\n"), text)
        assertTrue(text.contains("\nst 131\n"), text)
        assertTrue(text.contains("st 130\n"), text)
        // パイプラインの 1 つ目（最後の段の TERM）は、上の単純なコマンドと同じ文言
        assertEquals(2, Regex("\nsh: terminated by SIGTERM \\(exit 143\\)\nst 143\n").findAll(text).count(), text)
        assertTrue(text.contains("\nsh: killed by SIGKILL (exit 137)\nst 0\n"), text)
        assertTrue(text.contains("inner 137\nst 0\n"), text)
        // 括弧: 1 コマンドだけの括弧は知らせ、並びの括弧は知らせない（$? は 143 のまま）
        assertEquals(2, Regex("\nsh: killed by SIGKILL \\(exit 137\\)\nst 137\n").findAll(text).count(), text)
        assertEquals(3, Regex("\nst 143\n").findAll(text).count(), text)
        // 知らせる行は、TERM・KILL・QUIT・パイプライン 2 つ・括弧 1 つの 6 行だけ
        assertEquals(6, Regex("(?m)^sh: ").findAll(text).count(), text)
    }

    @Test
    fun `子が改行を CR LF にしない端末のモードのまま止まっても、知らせの行は行頭に戻る`() {
        // #1196: rawdie は端末を raw にして自分を KILL する。sh の行は CR を足して CR LF で終わる（足さないと LF だけになる）
        val d = "${'$'}"
        val r = run(emptyList(), input = listOf("rawdie; echo st ${d}?", "exit"))
        assertTrue(r.raw.contains("sh: killed by SIGKILL (exit 137)\r\n"), r.raw)
        assertFalse(r.raw.contains("\r\r\n"), r.raw)
        assertTrue(r.console.contains("st 137\n"), r.console)
    }

    @Test
    fun `会話的でないシェルは、raw にして殺された子の後、次のコマンドが cooked で読めるよう端末のモードを戻す`() {
        // #1184（受け入れの S11）: スクリプト・-c・パイプラインの段・括弧・コマンド置換のどの道でも、rawdie の後の ttymode は cooked（1f）を見る。
        // 会話的でない道では、sh の行編集（edit.zig）が読む前に戻すことがなく、誰も戻さなかった
        val d = "${'$'}"
        val cases = listOf(
            "rawdie; echo st ${d}?; ttymode" to "st 137\nmode=1f\n",
            "rawdie | cat; ttymode" to "mode=1f\n",
            "(rawdie; true); ttymode" to "mode=1f\n",
            "( rawdie ); ttymode" to "mode=1f\n",
            "x=${d}(rawdie; echo out); ttymode" to "mode=1f\n",
            "rawdie | cat | cat; ttymode" to "mode=1f\n",
        )
        for ((script, expected) in cases) {
            val r = run(listOf("-c", script))
            assertEquals(expected, r.console, script)
        }
        // スクリプトのファイル。途中の rawdie の後も、次の行は cooked で、最後まで cooked のまま
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to "rawdie\nttymode\nrawdie\nttymode\n"))
        assertEquals("mode=1f\nmode=1f\n", r.console)
    }

    @Test
    fun `会話的でないシェルは、子が raw にして普通に終わっても、次のコマンドの前にモードを戻す`() {
        // 終わり方は問わない（正常・異常・殺された）。rawexit は raw にして 0 で終わる
        val r = run(listOf("-c", "rawexit; ttymode; rawexit | cat; ttymode"))
        assertEquals("mode=1f\nmode=1f\n", r.console)
    }

    @Test
    fun `env が起こした子を raw にして殺されても、env の後に端末は元のモードに戻る`() {
        // #1184: cli.run（env・xargs が使う、前面の子を起こして待つ共通の部品）が、起こす前のモードを戻す
        var mode = -1
        val r = run(
            listOf("rawdie"),
            program = "/bin/env",
            after = { _, m -> mode = m.lock.withLockValue { m.consoleTtyLocked().mode.bits } },
        )
        assertEquals(137, r.exitCode, r.console)
        assertEquals(0x1f, mode)
    }

    @Test
    fun `xargs が起こした子を raw にして殺されても、xargs の後に端末は元のモードに戻る`() {
        // #1184: xargs ももう一方の cli.run の使い手。標準入力がパイプでも、標準エラーの TTY のモードを戻す
        val r = run(listOf("-c", "echo a | xargs rawdie; ttymode"))
        assertTrue(r.console.endsWith("mode=1f\n"), r.console)
    }

    @Test
    fun `前景を持たない sh や cli_run は、前景が待つ間に動かなければ戻し、ほかへ移ったら戻さない`() {
        // #1184 のレビュー: 前景を自分にする fgother・fgraw で、前景が別のプロセスにいる状態にする（前景は終わった後もそのプロセスのまま。
        // 0 でも sh 自身でもない）
        val cases = listOf(
            // 前景がほかにいて、待つ間も動かない（`./s.sh | tee log` の途中の段・`./s.sh < file` のように、前景をもらっていない前面の
            // スクリプト）: 子が raw にしたまま終わっても殺されても、戻す
            "fgother; rawexit; ttymode" to "mode=1f\n",
            "fgother; rawdie; ttymode" to "mode=1f\n",
            "fgother; rawexit | cat; ttymode" to "mode=1f\n",
            "fgother; (rawexit; true); ttymode" to "mode=1f\n",
            "fgother; x=${'$'}(rawexit; echo out); ttymode" to "mode=1f\n",
            "fgother; env rawexit; ttymode" to "mode=1f\n",
            "fgother; echo a | xargs rawexit; ttymode" to "mode=1f\n",
            // 待つ間に前景がほかに移った（後ろのジョブ（`&`）の中の sh・env・xargs が子を待つ間に、利用者が前景で nano などを
            // 動かしたとき）: 前景のプログラムが設定したモードを戻さない。子が前景を取って raw にしたまま
            "fgraw; ttymode" to "mode=00\n",
            "fgother; fgraw; ttymode" to "mode=00\n",
            "env fgraw; ttymode" to "mode=00\n",
            "echo a | xargs fgraw; ttymode" to "mode=00\n",
        )
        for ((script, expected) in cases) {
            val r = run(listOf("-c", script))
            assertTrue(r.console.endsWith(expected), "$script: ${r.console}")
        }
    }

    @Test
    fun `会話的なシェルは、メモリ不足で落ちた子をカーネルの理由の行の後に1行で知らせる`() {
        // #1196: RAM（16 MiB）を超えて書くとトラップで落ちる（CRASHED）。理由はカーネルの行が、終わり方と終了コードは sh の行が出す
        val d = "${'$'}"
        val r = run(emptyList(), input = listOf("oom write 20480; echo st ${d}?", "oom grow 3; echo st ${d}?", "exit"))
        val text = r.console
        val kernel = Regex("""kibi: oom \(pid \d+\) crashed: out of memory""").find(text)
        assertTrue(kernel != null, text)
        val sh = text.indexOf("\nsh: crashed (exit 139)\nst 139\n")
        assertTrue(sh > kernel!!.range.first, text)
        // memory.grow を断られて自分で終わったものは、正常な終わり（EXITED）なので知らせない
        assertTrue(text.contains("st 3\n"), text)
        assertEquals(1, Regex("(?m)^sh: ").findAll(text).count(), text)
    }

    @Test
    fun `燃料が尽きても子は終わらず、外から止めると会話的なシェルが1行で知らせる`() = timeout(limit) {
        // #1196: 燃料が尽きた子は補充を待つだけで終わらない（止まらない計算は、別の道から kill で止める）
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val host = ConsoleHost()
            val perTick = 200_000L
            val m = h.machine(fuelPerTick = perTick, host = host, memoryBytes = 16L * 1024 * 1024)
            root(m, emptyMap())
            val pid = m.exec("/bin/sh", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("sh"), env = mapOf("PATH" to "/bin"), fds = SpawnOptions.ROOT_PREOPEN))
            val spin = listOf("sh", "-c", "while :; do :; done")
            fun spinPid(): Int? = m.lock.withLockValue {
                m.kernel.processes.all().firstOrNull { it.args == spin && !it.state.isTerminal }?.pid
            }
            var step = 0
            var fuelAtStart = 0L
            eventuallyDescribe(150_000, { "終わらない: ${host.text()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                val text = host.text()
                when {
                    step == 0 && text.endsWith("$ ") -> {
                        m.offerConsoleInput("sh -c 'while :; do :; done'; echo st ${'$'}?\n".toByteArray())
                        step = 1
                    }
                    step == 1 && spinPid() != null -> {
                        fuelAtStart = h.scheduler.fuelConsumedTotal
                        step = 2
                    }
                    // 何 tick 分もの燃料を使い切っても、まだ動いている
                    step == 2 && h.scheduler.fuelConsumedTotal - fuelAtStart > 20 * perTick -> {
                        val p = requireNotNull(spinPid()) { "燃料が尽きて終わった: ${host.text()}" }
                        m.lock.withLockValue { assertEquals(KillResult.DELIVERED, m.killLocked(p, KillSignal.KILL)) }
                        step = 3
                    }
                    step == 3 && text.contains("st ") && text.endsWith("$ ") -> {
                        m.offerConsoleInput("exit\n".toByteArray())
                        step = 4
                    }
                }
                m.stateOf(pid).isTerminal
            }
            assertTrue(host.text().contains("\nsh: killed by SIGKILL (exit 137)\nst 137\n"), host.text())
        }
    }

    @Test
    fun `パイプの大きさを超えるヒアドキュメントでも、待ち合わずに渡る`() {
        // パイプ（4 KiB）2 つ分と cat の読み込み先を十分に超える。-c の引数には大きすぎるので、スクリプトのファイルにする
        val body = (1..200).joinToString("\n") { i -> "line $i ".padEnd(99, 'x') }
        val len = body.length
        val script = "cat <<EOF | cat | cat >/tmp/o\n$body\nEOF\n" +
            "x=${'$'}(cat /tmp/o); echo ${'$'}{#x}\n" +
            "y=${'$'}(cat <<EOF\n$body\nEOF\n); echo ${'$'}{#y}\n" +
            "cat <<EOF >/tmp/p &\n$body\nEOF\n" +
            "wait; z=${'$'}(cat /tmp/p); echo ${'$'}{#z}\n"
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to script))
        assertEquals("$len\n$len\n$len\n", r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `算術の割り算の代入`() {
        assertOutput(
            """
            -9223372036854775808
            0
            0 1 unset
            """,
            """
            x=-9223372036854775808; : ${'$'}((x/=-1)); echo ${'$'}x
            x=-9223372036854775808; : ${'$'}((x%=-1)); echo ${'$'}x
            echo ${'$'}((0 && (y/=0))) ${'$'}((1 || (y%=0))) ${'$'}{y:-unset}
            """,
        )
        val r = sh("x=1; : \$((x/=0)); echo not reached")
        assertTrue(r.console.contains("division by zero"), r.console)
    }

    @Test
    fun `ドットで読むファイルの大きさ`() {
        val files = mapOf("/home/empty" to "", "/home/big" to "#".repeat(300 * 1024) + "\n")
        assertOutput(
            """
            empty 0
            sh: .: file too large
            big 1
            """,
            """
            . /home/empty; . /home/empty; echo empty ${'$'}?
            . /home/big; echo big ${'$'}?
            """,
            files,
        )
    }

    @Test
    fun `ドットで読むファイルが残る領域に入らなければ、知らせて1を返し、シェルは続く`() {
        // 残る領域（512 KiB）に 128 KiB の変数を 3 つ置くと、上限（256 KiB）より小さい 200 KiB のファイルも入らない
        val files = mapOf("/home/big" to "#".repeat(200 * 1024) + "\n")
        assertOutput(
            """
            sh: .: /home/big: not enough memory to read the file
            dot 1
            again 0
            """,
            """
            x=a; for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17; do x=${'$'}x${'$'}x; done
            y=a; for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17; do y=${'$'}y${'$'}y; done
            z=${'$'}x
            . /home/big; echo dot ${'$'}?
            unset x y z; . /home/big; echo again ${'$'}?
            """,
            files,
        )
    }

    @Test
    fun `パイプラインの途中の組み込みは、大きい出力も切らずに渡す`() {
        // 128 KiB の変数を、途中の段の echo・printf で流す（全部ためると、変数と合わせて残る領域に入らない）
        assertOutput(
            """
            131073
            131072
            2
            """,
            """
            x=a; for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17; do x=${'$'}x${'$'}x; done
            echo "${'$'}x" | cat | cat >/tmp/o
            printf %s "${'$'}x" | cat >/tmp/p
            unset x
            y=${'$'}(cat /tmp/o); echo ${'$'}((${'$'}{#y} + 1))
            y=${'$'}(cat /tmp/p); echo ${'$'}{#y}
            unset y; x=a; for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17; do x=${'$'}x${'$'}x; done
            echo "${'$'}x" | exitwith 2; echo ${'$'}?
            """,
        )
    }

    @Test
    fun `ヒアドキュメント付きの後ろのジョブも、killで本来のコマンドが止まる`() {
        // パイプ（4 KiB）に入りきるものと、入りきらないもの。書くだけの子のシェルは % や \ を解かずに渡す
        val big = (1..100).joinToString("\n") { i -> "line $i % \\ ".padEnd(99, 'x') }
        val script = "hang <<EOF &\nsmall\nEOF\n" +
            "kill ${'$'}!; wait ${'$'}!; echo small ${'$'}?\n" +
            "hang <<EOF &\n$big\nEOF\n" +
            "kill ${'$'}!; wait ${'$'}!; echo big ${'$'}?\n" +
            "cat <<'EOF' >/tmp/q &\n$big\nEOF\n" +
            "wait; a=${'$'}(cat /tmp/q); b=${'$'}(cat <<'EOF'\n$big\nEOF\n); [ \"${'$'}a\" = \"${'$'}b\" ] && echo same\n"
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to script)) { h, m ->
            // 止めた hang も、書くだけの子のシェルも残らない
            fun live() = m.lock.withLockValue { m.kernel.processes.all().filter { !it.state.isTerminal }.map { it.pid } }
            eventuallyDescribe(30_000, { "残っている: ${live()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                live().isEmpty()
            }
        }
        assertEquals("small 143\nbig 143\nsame\n", r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `括弧に包んだ外のコマンド1つの後ろのジョブも、killで本来のコマンドが止まる`() {
        // `( cmd ) &` はサブシェルを挟まずに起こすので、`$!` は cmd を指す（#471）。括弧のリダイレクトは外から順に重ねる
        val script = "( hang ) &\n" +
            "kill ${'$'}!; wait ${'$'}!; echo paren ${'$'}?\n" +
            "( ( hang ) ) >/tmp/o 2>&1 &\n" +
            "kill ${'$'}!; wait ${'$'}!; echo nested ${'$'}?\n" +
            "( hang <<EOF\nsmall\nEOF\n) &\n" +
            "kill ${'$'}!; wait ${'$'}!; echo heredoc ${'$'}?\n" +
            "echo in >/tmp/i; ( cat >/tmp/c ) </tmp/i & wait ${'$'}!; cat /tmp/c\n" +
            "( exitwith 3 ) & wait ${'$'}!; echo exit ${'$'}?\n" +
            // 親の状態を変えうる展開があれば、今までどおりサブシェルで（親の x は変わらない）
            "( args ${'$'}{x:=set} ) & wait; echo \"x=${'$'}x\"\n"
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to script)) { h, m ->
            fun live() = m.lock.withLockValue { m.kernel.processes.all().filter { !it.state.isTerminal }.map { it.pid } }
            eventuallyDescribe(30_000, { "残っている: ${live()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                live().isEmpty()
            }
        }
        assertEquals("paren 143\nnested 143\nheredoc 143\nin\nexit 3\n<set>\nx=\n", r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `括弧の中の展開の誤りは、括弧だけを終えて親のスクリプトは続く`() {
        // 括弧を外して起こしても、`${x?msg}`・`set -u`・bad substitution は括弧の中のエラー（POSIX）。親は止まらない
        val d = '$'
        val script = "( args ${d}{x?unset} ) & wait; echo bg\n" +
            "( args ${d}{x?unset} ); echo fg ${d}?\n" +
            "set -u; ( args ${d}undef ); echo nounset ${d}?\n" +
            "( args ${d}{x@@} ); echo bad ${d}?\n" +
            "echo ${d}( ( args ${d}{x?unset} ) ) end\n" +
            "echo after\n"
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to script))
        assertEquals(
            "sh: x: unset\nbg\nsh: x: unset\nfg 1\nsh: undef: parameter not set\nnounset 1\n" +
                "sh: x@@: bad substitution\nbad 1\nsh: x: unset\nend\nafter\n",
            r.console,
        )
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `途中の括弧のリダイレクトに親の状態を変えうる展開があれば、サブシェルで起こす`() {
        // 一番内側のコマンドだけでなく、途中の段のリダイレクト・引用なしのヒアドキュメントも見る（#471）
        val d = '$'
        val script = "( ( args a ) >/tmp/${d}{x:=f} ) & wait; echo \"x=${d}x\"\n" +
            "( ( cat ) <<EOF\n${d}{y:=h}\nEOF\n) | cat; echo \"y=${d}y\"\n"
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to script))
        assertEquals("x=\nh\ny=\n", r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `ヒアドキュメントを渡したサブシェルの出力の前に空行が入らない`() {
        // #478。括弧を外して起こすもの・サブシェルで起こすもの・パイプの段・後ろのジョブ
        val d = '$'
        val script = "( cat <<EOF\na\nEOF\n) & wait\n" +
            "( ( cat ) <<EOF\nb\nEOF\n) | cat\n" +
            "( cat <<EOF; echo c2\nc\nEOF\n) & wait\n" +
            "( ( cat ) <<EOF\n${d}{y:=d}\nEOF\n) | cat\n" +
            "( cat <<EOF\ne\nEOF\n)\n" +
            "( : ${d}{z:=1}; cat <<EOF\nf\nEOF\n) & wait\n"
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to script))
        assertEquals("a\nb\nc\nc2\nd\ne\nf\n", r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `set -xの代入の跡は、名前と=と値を1語にして出す`() {
        // #504: bash・dash と同じく `+ s=1`（`+ s = 1` ではない）。値は展開したもの
        val d = '$'
        val script = "set -x\n" +
            "s=1\n" +
            "t=${d}s u=v${d}{s}w\n" +
            "e=\n" +
            "x=1 args c\n" +
            "set +x\n" +
            "echo ${d}s ${d}t ${d}u ${d}x.\n"
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to script))
        // コマンドの前の代入（`x=1 cmd`）も、bash・dash と同じく `+ x=1 args c` と跡に出す（#508）
        assertEquals("+ s=1\n+ t=1\n+ u=v1w\n+ e=\n+ x=1 args c\n<c>\n+ set +x\n1 1 v1w .\n", r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `set -xのコマンドの前の代入は、展開を1回だけして跡に値を出す`() {
        // #508: 跡のためにもう一度展開しない。コマンド置換は動くたびに /tmp/n に1バイト足す
        // （置換の中の跡は /tmp/j へ）。外のプログラム・組み込み・特別な組み込み・関数・command・パイプの段・括弧
        val d = '$'
        val sub = "${d}({ set +x; echo >>/tmp/n; echo v; } 2>/tmp/j)"
        val script = "f() { :; }\n" +
            "set -x\n" +
            "x=$sub args c\n" +
            "x=$sub y=${d}((1+1)) echo e\n" +
            "x=$sub :\n" +
            "x=$sub f a\n" +
            "x=$sub command args d\n" +
            "x=$sub args p | cat\n" +
            "( x=$sub args q )\n" +
            "set +x\n"
        var count = -1L
        val r = run(
            listOf("/home/t.sh"),
            mapOf("/home/t.sh" to script),
            after = { _, m -> count = m.vfs.stat(VfsPath.parse("/tmp/n")).size },
        )
        assertEquals(
            "+ x=v args c\n<c>\n+ x=v y=2 echo e\ne\n+ x=v :\n+ x=v f a\n+ :\n" +
                "+ x=v command args d\n<d>\n+ x=v args p\n+ cat\n<p>\n+ x=v args q\n<q>\n+ set +x\n",
            r.console,
        )
        assertEquals(7L, count)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `動かすもののないcommandの前の代入は、set -xがなくても1回だけ展開し、跡に出す`() {
        // #513: `x=... command` は何も起こさないが、代入の値は展開する（コマンド置換・`${d}{y:=w}` が動く。bash・dash と同じ）
        val d = '$'
        val sub = "${d}({ set +x; echo >>/tmp/n; echo v; } 2>/tmp/j)"
        val script = "x=$sub command\n" +
            "x=${d}{y:=w} command\n" +
            "echo y=${d}y x=${d}x\n" +
            "set -x\n" +
            "x=$sub z=${d}{z:=u} command\n" +
            "set +x\n" +
            "echo z=${d}z x=${d}x\n"
        var count = -1L
        val r = run(
            listOf("/home/t.sh"),
            mapOf("/home/t.sh" to script),
            after = { _, m -> count = m.vfs.stat(VfsPath.parse("/tmp/n")).size },
        )
        assertEquals("y=w x=\n+ x=v z=u command\n+ set +x\nz=u x=\n", r.console)
        assertEquals(2L, count)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `括弧を外して起こすコマンドの長い代入は跡の長さに入り、パイプの容量を超えても跡は1回だけ丸ごと出る`() {
        // #513: 語だけでは容量（4096）に入るが、代入を足すと超える跡。サブシェルに回して子に書かせる
        val d = '$'
        val value = "a".repeat(16 * 512)
        val script = "v=aaaaaaaaaaaaaaaa\n" +
            "for i in 1 2 3 4 5 6 7 8 9; do v=${d}v${d}v; done\n" +
            "set -x\n" +
            "( x=${d}v args q ) 2>&1 | cat >/tmp/p\n" +
            "( x=short args r ) 2>&1 | cat >/tmp/q\n" +
            "set +x\n" +
            "cat /tmp/p /tmp/q\n"
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to script))
        assertEquals("+ cat\n+ cat\n+ set +x\n+ x=$value args q\n<q>\n+ x=short args r\n<r>\n", r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `関数の再帰は上限の100段まで動き、上限で知らせて止まる`() {
        // #514: 上限に届く前に、スタックが尽きてシェルが落ちていた
        val d = '$'
        val r = sh("f() { echo -n .; f; }; f; echo after")
        assertEquals(".".repeat(100) + "sh: f: too deeply nested function calls\n", r.console)
        assertEquals(1, r.exitCode)
        assertOutput("deep", "f() { case ${d}1 in 100) echo deep;; *) f ${d}((${d}1+1));; esac; }; f 1")
        // 関数の中に複合コマンドの入れ子があっても、100段まで届く
        val nested = sh("f() { if true; then while true; do { for i in 1; do case x in x) echo -n .; f;; esac; done; }; done; fi; }; f")
        assertEquals(".".repeat(100) + "sh: f: too deeply nested function calls\n", nested.console)
        assertEquals(1, nested.exitCode)
    }

    @Test
    fun `100段の括弧の入れ子は、段ごとに子を起こさずに動く`() {
        // #518: 中身が組み込みのとき、段ごとに子のシェルを起こし、段の数だけ同時に生きて NFILE で止まっていた
        val d = '$'
        fun nest(n: Int, body: String) = "( ".repeat(n) + body + " )".repeat(n)
        assertOutput("ok\n", nest(100, "echo ok"))
        // 中身が複数のコマンド・終わりの状態・親の変数を変えないこと
        assertOutput("a\nb\n3\nx=1\n", "x=1; " + nest(100, "echo a; echo b; x=2; exit 3") + "; echo ${d}?; echo x=${d}x")
        // 途中の段のリダイレクトは効く（その段からは子がまとめる）
        assertOutput(
            "in\nout\n",
            nest(50, "( " + nest(50, "echo in; echo out >&2") + " ) 2>&1") + " | cat",
        )
        // ヒアドキュメントも一番内側に届く
        assertOutput("doc\n", nest(100, "cat <<E") + "\ndoc\nE")
    }

    @Test
    fun `関数の深さの誤りでも、set -xの跡は代入を展開して出す`() {
        // #513・#514: 呼べない101段目も、呼ぶときと同じ `+ x=1 f` の跡を出してから知らせる
        val r = sh("f() { x=1 f; }\nset -x\nf")
        assertEquals("+ f\n" + "+ x=1 f\n".repeat(100) + "sh: f: too deeply nested function calls\n", r.console)
        assertEquals(1, r.exitCode)
    }

    @Test
    fun `スタックが尽きる前に、深い入れ子を誤りにして止まる`() {
        // #514: 段の数の上限に届かなくても、eval・構文・算術式の入れ子でスタックが尽きる前に止まる（シェルは落ちない。
        // [run] がプロセスの EXITED を確かめる）
        val d = '$'
        // eval の中の構文の誤りは、ほかと同じく eval が 2 で終わるだけ
        val eval = sh("f() { " + "eval ".repeat(20) + "f; }; f; echo after ${d}?")
        assertTrue(eval.console.endsWith("too deeply nested\nafter 2\n"), eval.console.takeLast(300))
        assertEquals(0, eval.exitCode)
        // 線形メモリのスタックをほとんど使わない入れ子は、ホストのスタックの見積もりで止まる（#1266）。動かす所で止まるので、今のコマンドをやめる
        val braces = sh("f() { eval 'if true; then " + "{ ".repeat(20) + "f; " + "}; ".repeat(20) + "fi'; }; f; echo after ${d}?")
        assertEquals("sh: too deeply nested\n", braces.console)
        assertEquals(1, braces.exitCode)
        // 1 段のホストのスタックは入れ子の形ごとに違うので、形ごとに止まるまで回す。読みの所で線形メモリの残りが先に尽きれば、
        // 構文の誤り（`$?` は 2）になって続く
        val nests = listOf(
            "{ " to "}; ",
            "if true; then " to "fi; ",
            // 構文の誤りで戻ってきても回り続けないように、抜ける
            "while true; do " to "break; done; ",
            "for i in 1; do " to "done; ",
            "case x in x) " to ";; esac; ",
            "true && ! { " to "}; ",
            ":; if true; then :; " to "fi; ",
        )
        for ((open, close) in nests) {
            val r = sh("f() { " + open.repeat(20) + "f; " + close.repeat(20) + "}; f; echo after ${d}?")
            val parsed = r.console.endsWith("syntax error: too deeply nested\nafter 2\n")
            assertTrue(parsed || r.console == "sh: too deeply nested\n", "$open: ${r.console.takeLast(300)}")
            assertEquals(if (parsed) 0 else 1, r.exitCode, open)
        }
        for (script in listOf("(".repeat(5000) + "1" + ")".repeat(5000), "!".repeat(5000) + "1")) {
            val r = sh("echo ${d}(( $script )); echo after")
            assertTrue(r.console.contains("too deeply nested"), r.console.takeLast(300))
            assertFalse(r.console.contains("after"), r.console.takeLast(300))
            assertTrue(r.exitCode != 0, "exit ${r.exitCode}")
        }
    }

    @Test
    fun `set -xの代入の跡を書くために、代入が領域不足で失敗しない`() {
        // #510: 跡のために名前と値を構文木などの領域（`mem.ast`、512 KiB）でつないでいたので、
        // 括弧の中の構文木で領域が埋まっていると、大きな値の代入が跡のせいで失敗した。
        // 跡は名前・`=`・値を続けて書くので、つなぐ領域は要らない。
        // 構文木は、動かさない `if false; then : a a ...; fi` の語（3 万語）で埋める
        val d = '$'
        val half = "v".repeat(100 * 1024)
        val filler = List(30000) { "a" }.joinToString(" ")
        val script = "y=${d}(cat /home/big)\n" +
            "set -x\n" +
            "{ x=${d}y${d}y; if false; then : $filler; fi; } 2>/tmp/t\n" +
            "set +x\n" +
            "echo len ${d}{#x}\n"
        var traced = -1L
        val r = run(
            listOf("/home/t.sh"),
            mapOf("/home/t.sh" to script, "/home/big" to half),
            after = { _, m -> traced = m.vfs.stat(VfsPath.parse("/tmp/t")).size },
        )
        // 跡は `+ x=<値>`・`+ false` の 2 行
        val len = half.length * 2
        val trace = "+ x=\n".length + len + "+ false\n".length
        assertEquals("+ set +x\nlen $len\n", r.console)
        assertEquals(trace.toLong(), traced)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `括弧を外して起こすコマンドのset -xの跡は、括弧のリダイレクトに従う`() {
        // サブシェルで起こしていたときと同じ出先（#478）。コマンド自身のリダイレクトは効かない
        val script = "set -x\n" +
            "( args a ) 2>/tmp/e\n" +
            "( ( args b ) 2>/tmp/f )\n" +
            "( args c 2>/tmp/g )\n" +
            "( args d ) >/tmp/o 2>/tmp/h & wait\n" +
            "( args e ) 2>&1 | cat >/tmp/p\n" +
            "( args f; : ) 2>/tmp/i\n" +
            "set +x\n" +
            "cat /tmp/e /tmp/f /tmp/g /tmp/h /tmp/p /tmp/i\n"
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to script))
        assertEquals(
            "<a>\n<b>\n+ args c\n<c>\n+ wait\n+ cat\n<f>\n+ set +x\n" +
                "+ args a\n+ args b\n+ args d\n+ args e\n<e>\n+ args f\n+ :\n",
            r.console,
        )
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `括弧を外して起こすコマンドの長いset -xの跡は、語が多くてもパイプに丸ごと入る`() {
        // #500: パイプの容量（4096）を超える跡を、パターンの展開で出た多くの語で作る（#497 のテストは長い語1つ）
        val names = (100 until 300).map { "/home/sub/file-with-a-long-name-$it" }
        val script = "set -x\n" +
            "( args /home/sub/* ) 2>&1 | cat >/tmp/p\n" +
            "set +x\n" +
            "cat /tmp/p\n"
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to script) + names.associateWith { "" })
        val trace = "+ args " + names.joinToString(" ") + "\n"
        assertTrue(trace.length > 4096)
        val out = names.joinToString(" ") { "<$it>" } + "\n"
        assertEquals("+ cat\n+ set +x\n$trace$out", r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `括弧を外して起こすコマンドが起こせなくても、長いset -xの跡はパイプに丸ごと入る`() {
        // #500 で見つけた形: 引数が多すぎて起こせない（`ls -d /bin/*` を何度も並べたとき）。
        // 跡（4096 を超える）と起こせなかった知らせが、どちらも括弧の 2>&1 の先に出る。
        // 起こせないのは、引数の数（argv[0] を足して 4,201）が `process.MAX_SPAWN_ARGS`（4,096。#501）を超えるため。
        // 上限を変えたら、この数もそれを超えるように直す
        val d = '$'
        val words = (10000 until 14200).map { "w$it" }
        val script = "x='${words.joinToString(" ")}'\n" +
            "set -x\n" +
            "( args ${d}x ) 2>&1 | cat >/tmp/p\n" +
            "set +x\n" +
            "cat /tmp/p\n"
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to script))
        val trace = "+ args " + words.joinToString(" ") + "\n"
        assertTrue(trace.length > 4096)
        assertEquals("+ cat\n+ set +x\n${trace}sh: args: Argument list too long\n", r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `引数が300個あっても、シェルが起こして子が受け取れる`() {
        // #501: 標準 OS のライブラリの上限が 256 だった（`process.MAX_SPAWN_ARGS`・`process.MAX_ARGS`）。
        // 起こす側（sh の spawn）と受け取る側（shprobe の `args` の `process.args()`）の両方を通す
        val names = (100 until 400).map { "/home/sub/f$it" }
        val r = run(listOf("-c", "args /home/sub/*; echo status $?"), names.associateWith { "" })
        assertEquals(names.joinToString(" ") { "<$it>" } + "\nstatus 0\n", r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `引数はカーネルの上限の4096個（argv0を含む）まで渡せて、それを超えると起こせない`() {
        // #501: 上限は `process.MAX_SPAWN_ARGS`・`process.MAX_ARGS`（カーネルの `KibiProcess.MAX_ARGS` と同じ 4,096）
        val d = '$'
        val words = (10000 until 14095).map { "w$it" }
        val script = "x='${words.joinToString(" ")}'\n" +
            "args ${d}x; echo status ${d}?\n" +
            "args ${d}x extra; echo status ${d}?\n"
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to script))
        val out = words.joinToString(" ") { "<$it>" } + "\n"
        assertEquals("${out}status 0\nsh: args: Argument list too long\nstatus 126\n", r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `括弧を外して起こすコマンドのset -xの跡がパイプに入りきらなくても、シェルは止まらない`() {
        // #497: 跡の出先が、読む側をまだ起こしていないパイプの段の書く端（`( cmd ) 2>&1 | cat`）。
        // 跡がパイプの容量（4096）を超えても、親が書き込みで止まらず、跡も欠けない
        val d = '$'
        val word = "a".repeat(16 * 512)
        val script = "v=aaaaaaaaaaaaaaaa\n" +
            "for i in 1 2 3 4 5 6 7 8 9; do v=${d}v${d}v; done\n" +
            "set -x\n" +
            "( args ${d}v ) 2>&1 | cat >/tmp/p\n" +
            "( ( args ${d}v ) 2>&1 ) | cat >/tmp/q\n" +
            "set +x\n" +
            "cat /tmp/p /tmp/q\n"
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to script))
        val pair = "+ args $word\n<$word>\n"
        assertEquals("+ cat\n+ cat\n+ set +x\n$pair$pair", r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `括弧を外して起こすコマンドのset -xの跡は、括弧でfd2を閉じたときと途中の括弧が失敗したときは書かない`() {
        // #495 の設計メモのとおり。閉じた fd 2 には書かず、途中の括弧のリダイレクトが失敗したらコマンドまで進まない。
        // 途中の括弧が失敗した括弧自身の終了コードは 1（#499。`set +x` の前に取っておく）
        val d = '$'
        val script = "set -x\n" +
            "( args a ) 2>&-\n" +
            "( ( args b ) </nonexistent ) 2>/tmp/e || echo status ${d}?\n" +
            "set +x\n" +
            "cat /tmp/e\n"
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to script))
        assertEquals("<a>\n+ echo status 1\nstatus 1\n+ set +x\nsh: /nonexistent: No such file or directory\n", r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `括弧の中のコマンド自身のリダイレクトの誤りは、括弧のリダイレクトの先に出る`() {
        // #498 から、POSIX のサブシェルと同じく、括弧の 2> の先に出る（シェルの stderr には出ない）
        val d = '$'
        val script = "( cat </nonexistent ) 2>/tmp/e\n" +
            "echo status ${d}?\n" +
            "cat /tmp/e\n"
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to script))
        assertEquals("status 1\nsh: /nonexistent: No such file or directory\n", r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `一番外の括弧のリダイレクトの展開の誤りは、括弧の中身によらず同じに扱う`() {
        // 一番外のリダイレクトは括弧を外す前も親で展開していた。中身がコマンド1つでも複合コマンドでも同じ（#471）
        val d = '$'
        // 中の展開も誤るときも、一番外のリダイレクトが先
        val pairs = listOf(
            "( args a ) >${d}{x?u}" to "( args a; args b ) >${d}{x?u}",
            "( args ${d}{y?v} ) >${d}{x?u}" to "( args ${d}{y?v}; : ) >${d}{x?u}",
        )
        for ((single, compound) in pairs) {
            val results = listOf(single, compound).map { cmd ->
                val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to "$cmd\necho after ${d}?\n"))
                r.console to r.exitCode
            }
            assertEquals(results[1], results[0], single)
            assertFalse(results[0].first.contains("after"), results[0].first)
        }
        // 途中の括弧のリダイレクトなら、その括弧だけを終える
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to "( ( args a ) >${d}{x?u} ); echo after ${d}?\n"))
        assertEquals("sh: x: u\nafter 1\n", r.console)
        assertEquals(0, r.exitCode)
        // 括弧の中の展開の誤りの知らせは、一番外のリダイレクトに従う
        val quiet = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to "( args ${d}{x?u} ) 2>/tmp/e; echo after ${d}?; cat /tmp/e\n"))
        assertEquals("after 1\nsh: x: u\n", quiet.console)
    }

    @Test
    fun `括弧のコマンドを起こせなかったときも、set -eでスクリプトが止まる`() {
        // 括弧を外して親から起こしても、起こせなかった括弧は失敗したコマンド（#471）
        val d = '$'
        val cases = listOf(
            "( nosuchcmd )" to 127,
            "( cat </nonexistent )" to 1,
            "( args ${d}{x?u} )" to 1,
            "( : ) </nonexistent" to 1,
        )
        for ((cmd, code) in cases) {
            val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to "set -e\n$cmd\necho after\n"))
            assertFalse(r.console.contains("after"), "$cmd: ${r.console}")
            assertEquals(code, r.exitCode, cmd)
        }
        // 条件の中では止まらない
        val r = run(listOf("/home/t.sh"), mapOf("/home/t.sh" to "set -e\n( nosuchcmd ) || echo or\necho after\n"))
        assertTrue(r.console.endsWith("or\nafter\n"), r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `会話的なシェルでは、シェルの中で動かす段があってもCtrl+Cが届く`() = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val host = ConsoleHost()
            val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 16L * 1024 * 1024)
            root(m, emptyMap())
            val pid = m.exec("/bin/sh", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("sh"), env = mapOf("PATH" to "/bin"), fds = SpawnOptions.ROOT_PREOPEN))
            // (打つ行, Ctrl+C を送る相手の名前)。#473: Ctrl+C は、その名前の生きているプロセスが前景になったのを
            // カーネルで確かめてから1回だけ送る。出力や時間で待つと、遅いときに前景が移る前の子（nap）へ届いてしまう。
            // 余分に送ると、行の編集中に入って $? を 130 にし、検査が偽の成功にも偽の失敗にもなりうる
            val steps = listOf<Pair<String, String?>>(
                "x=a; for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14; do x=${'$'}x${'$'}x; done" to null,
                // echo の出力はパイプより大きく、hang は読まない
                "echo \"${'$'}x\" | hang" to "hang",
                "echo after ${'$'}?" to null,
                // ためる上限（64 KiB）より大きく、空きを待つ間に Ctrl+C を受ける
                "y=${'$'}x${'$'}x${'$'}x${'$'}x${'$'}x${'$'}x${'$'}x${'$'}x; echo \"${'$'}y\" | hang" to "hang",
                "echo big ${'$'}?" to null,
                // 3 段: 前景の cat が Ctrl+C で止まったら、読まない途中の hang も止めて、空きを待つのをやめる
                "echo \"${'$'}y\" | hang | cat" to "cat",
                "echo three ${'$'}?" to null,
                // 前景にした最後の段（外のコマンド nap）が先に自分で終わったら、動いている hang に前景を移す。
                // 前景が hang に移ったのを確かめてから Ctrl+C を送るので、移らなければ終わらない（空きを待つ間と、子を待つ間）
                "echo \"${'$'}y\" | hang | nap" to "hang",
                "echo moved ${'$'}?" to null,
                "hang | nap" to "hang",
                "echo waited ${'$'}?" to null,
                // 最後の段がシェルの中で動く
                "hang | echo last" to "hang",
                "echo second ${'$'}?" to null,
                "exit" to null,
            )
            fun live() = m.lock.withLockValue { m.kernel.processes.all().filter { !it.state.isTerminal }.map { it.pid to it.args } }
            fun foreground() = m.lock.withLockValue { m.consoleTtyLocked().foregroundPid }
            var next = 0
            var target: String? = null
            var sent = false
            var seen = 0
            eventuallyDescribe(150_000, { "終わらない（前景が移らない？）: ${steps.getOrNull(next - 1)?.first} / ${live()} / ${foreground()}\n${host.text()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                val text = host.text()
                val atPrompt = text.length > seen && text.endsWith("$ ")
                when {
                    atPrompt && next < steps.size -> {
                        seen = text.length
                        val (line, name) = steps[next++]
                        target = name
                        sent = false
                        m.offerConsoleInput((line + "\n").toByteArray())
                    }
                    target != null && !sent -> m.lock.withLockValue {
                        // 確かめてから送るまでを同じロックの中で行う（hang と cat は自分では終わらないので、前景は変わらない）
                        val fg = m.consoleTtyLocked().foregroundPid
                        if (m.kernel.processes.all().any { !it.state.isTerminal && it.pid == fg && it.args.firstOrNull() == target }) {
                            m.offerConsoleInput(byteArrayOf(3))
                            sent = true
                        }
                    }
                }
                m.stateOf(pid).isTerminal
            }
            val text = host.text()
            assertTrue(text.contains("after 130\n"), text)
            assertTrue(text.contains("big 130\n"), text)
            assertTrue(text.contains("three 130\n"), text)
            // 前景にした段が Ctrl+C で止まったら、最後の段が 0 で終わっていても 130（打った行の残りを捨てる。#1275）
            assertTrue(text.contains("moved 130\n"), text)
            assertTrue(text.contains("waited 130\n"), text)
            // nap は2回とも自分で終わっている（前景を移す経路を通った）
            assertEquals(2, Regex("napped\n").findAll(text).count(), text)
            assertTrue(text.contains("last\n"), text)
            assertTrue(text.contains("second 130\n"), text)
        }
    }

    @Test
    fun `TTYからは会話的に読み、プロンプトを出す`() {
        val r = run(emptyList(), input = listOf("echo hi", "if true", "then echo multi", "fi", "exit 7"))
        assertEquals(7, r.exitCode)
        // 入力のエコーとプロンプト（$ と >）、出力。行の編集（#102）がプロンプトの前に書く空白と制御は除いて見る
        val text = r.console.replace(Regex(" *\r\u001b\\[K\r\u001b\\[J"), "")
        assertTrue(text.contains("$ echo hi\nhi\n"), text)
        assertTrue(text.contains("> then echo multi\n> fi\nmulti\n"), text)
    }

    @Test
    fun `1000語ほどのコマンド行でも、echoとforが動く`() {
        // #502: 語ごとにほかのものと交互に積まれる列（argv・for の値）が、語の数の 2 乗で領域を使っていた
        val words = (1..1000).map { "w$it" }
        val line = words.joinToString(" ")
        val r = sh("echo $line; n=0; for i in $line; do n=${'$'}((n+1)); done; echo ${'$'}n ${'$'}i")
        assertEquals("$line\n1000 w1000\n", r.console)
        assertEquals(0, r.exitCode)
    }

    /** [script] をファイルに置いて動かす（引数の大きさの上限を超える長いスクリプト用） */
    private fun shFile(script: String, files: Map<String, String> = emptyMap()): Result = run(listOf("/tmp/t.sh"), files + ("/tmp/t.sh" to script))

    @Test
    fun `ふつうに書きうる長さの連鎖と入れ子は、誤りにならずに動く`() {
        // #517: 入力の大きさに比例して再帰していた道（&&・||・elif の連鎖）は再帰しない。入れ子は 100 段まで動く
        val d = '$'
        val cases = linkedMapOf(
            "&& 1000" to List(1000) { "true" }.joinToString(" && ") + " && echo ok",
            "|| 1000" to "false" + " || false".repeat(999) + " || echo ok",
            "&&と|| 1000" to List(500) { "true && false" }.joinToString(" || ") + " || echo ok",
            "; 1000" to "n=0; " + "n=${d}((n+1)); ".repeat(1000) + "[ ${d}n = 1000 ] && echo ok",
            "elif 1000" to "x=999; if [ ${d}x = 0 ]; then echo no; " + (1..999).joinToString("\n") { "elif [ ${d}x = $it ]; then echo ok;" } + " else echo no; fi",
            "case 1000" to "case w999 in\n" + (0..999).joinToString("\n") { "w$it) echo ok ;;" } + "\nesac",
            "{ } 100" to "{ ".repeat(100) + "echo ok; " + "}; ".repeat(100),
            "if 100" to "if true; then ".repeat(100) + "echo ok; " + "fi; ".repeat(100),
            "関数の中の { } 100" to "f() { " + "{ ".repeat(100) + "echo ok; " + "}; ".repeat(100) + "}; f",
            "while 100" to "while true; do ".repeat(100) + "echo ok; break 100; " + "done; ".repeat(100),
            "$( ) 100" to "echo " + "${d}(echo ".repeat(100) + "ok" + ")".repeat(100),
            "\${ } 100" to "echo " + "${d}{u:-\"".repeat(100) + "ok" + "\"}".repeat(100),
            "算術の括弧 100" to "[ ${d}(( " + "(".repeat(100) + "1" + ")".repeat(100) + " )) = 1 ] && echo ok",
            "算術の代入 100" to "[ ${d}(( " + "x=".repeat(100) + "1 )) = 1 ] && [ ${d}x = 1 ] && echo ok",
            "算術の+= 100" to "x=0; : ${d}(( " + "x+=".repeat(100) + "1 )) && echo ok",
            "算術の?: 100" to "[ ${d}(( " + "1?".repeat(100) + "1" + ":0".repeat(100) + " )) = 1 ] && echo ok",
            "算術の項 10000" to "[ ${d}(( " + List(10000) { "1" }.joinToString("+") + " )) = 10000 ] && echo ok",
            "test の ! 1000" to "[ " + "! ".repeat(1000) + "x ] && echo ok",
            "* の多いパターン" to "s=" + "ab".repeat(500) + "; case ${d}s in " + "*a".repeat(200) + "*c) echo no ;; " + "*a*b".repeat(200) + ") echo ok ;; esac",
        )
        for ((name, script) in cases) {
            val r = shFile(script)
            assertEquals("ok\n", r.console, name)
            assertEquals(0, r.exitCode, name)
        }
    }

    @Test
    fun `長いスクリプトとヒアドキュメントも動く`() {
        val d = '$'
        val lines = (1..2000).joinToString("\n") { "line $it ${d}x" }
        val expected = (1..2000).joinToString("\n") { "line $it v" }
        val script = "x=v; n=0\n" + "n=${d}((n+1))\n".repeat(2000) + "cat <<EOF\n$lines\nEOF\necho ${d}n"
        val r = shFile(script)
        assertEquals("$expected\n2000\n", r.console)
        assertEquals(0, r.exitCode)
    }

    @Test
    fun `極端に深い入れ子と連鎖は、誤りにしてシェルが動き続ける`() {
        // #517: 数千段〜数万段の入れ子は、スタックが尽きる前に誤りにする（子のシェルが落ちずに誤りで終わり、親が続ける）
        val d = '$'
        val cases = linkedMapOf(
            "算術の代入" to "echo ${d}(( " + "x=".repeat(20000) + "1 ))",
            "算術の+=" to "echo ${d}(( " + "x+=".repeat(20000) + "1 ))",
            "算術の?:" to "echo ${d}(( " + "1?".repeat(5000) + "1" + ":0".repeat(5000) + " ))",
            "{ }" to "{ ".repeat(20000) + "echo ok; " + "}; ".repeat(20000),
            "if" to "if true; then ".repeat(20000) + "echo ok; " + "fi; ".repeat(20000),
            "$( )" to "echo " + "${d}(echo ".repeat(5000) + "ok" + ")".repeat(5000),
            "\${ }" to "echo " + "${d}{u:-".repeat(20000) + "ok" + "}".repeat(20000),
            "\"\${ }\"" to "echo " + "${d}{u:-\"".repeat(5000) + "ok" + "\"}".repeat(5000),
        )
        for ((name, script) in cases) {
            val r = shFile("sh /tmp/deep.sh; echo after ${d}?", mapOf("/tmp/deep.sh" to script))
            assertTrue(r.console.contains("too deeply nested"), "$name: ${r.console.takeLast(300)}")
            assertTrue(Regex("after [12]\n$").containsMatchIn(r.console), "$name: ${r.console.takeLast(300)}")
            assertFalse(r.console.contains("ok\n"), name)
        }
    }

    @Test
    fun `コマンド置換を動かす中で読みが深さで止まれば、深さの誤りにして今のコマンドをやめる`() {
        // #521: 外の読みは通るが、入れ子の `$( )` を動かす間にスタックが減って中の読みが止まる深さがある。
        // そこでは構文の誤り（コマンド全体を出す）ではなく深さの誤りにし、空の結果で外のコマンドを続けない
        val d = '$'
        var stoppedInside = false
        for (n in 140..260 step 5) {
            val script = "echo " + "${d}(echo ".repeat(n) + "ok" + ")".repeat(n)
            val r = shFile("sh /tmp/deep.sh; echo after ${d}?", mapOf("/tmp/deep.sh" to script))
            assertFalse(r.console.contains("syntax error in command substitution"), "$n: ${r.console.takeLast(300)}")
            if (r.console == "sh: too deeply nested\nafter 2\n") {
                stoppedInside = true
            } else if (r.console != "ok\nafter 0\n") {
                assertTrue(r.console.endsWith("syntax error: too deeply nested\nafter 2\n"), "$n: ${r.console.takeLast(300)}")
            }
        }
        assertTrue(stoppedInside, "中の読みで止まる深さがなかった")
    }

    @Test
    fun `誤りの知らせに入れる式やコマンドは、長ければ頭だけにして切り詰める`() {
        // #521: 深すぎる式などをそのまま出すと画面が埋まるので、頭の 40 バイトに `...` を付ける
        val d = '$'
        val arithSyntax = "1 + " + "2 ".repeat(100)
        val subst = "echo " + "x ".repeat(100) + ")"
        val cases = linkedMapOf(
            "echo ${d}(( " + "x=".repeat(5000) + "1 ))" to "sh: arithmetic: too deeply nested: " + "x=".repeat(20) + "...\nafter 1\n",
            "echo ${d}(( $arithSyntax ))" to "sh: arithmetic: syntax error: " + arithSyntax.take(40) + "...\nafter 1\n",
            "echo `$subst`" to "sh: syntax error in command substitution: " + subst.take(40) + "...\n\nafter 0\n",
            "echo ${d}{" + "a".repeat(100) + "!}" to "sh: " + "a".repeat(40) + "...: bad substitution\nafter 1\n",
            // 短いものは切り詰めない
            "echo ${d}(( 1 + ))" to "sh: arithmetic: expected an operand: 1 +\nafter 1\n",
        )
        for ((script, expected) in cases) {
            val r = shFile("sh /tmp/t2.sh; echo after ${d}?", mapOf("/tmp/t2.sh" to script))
            assertEquals(expected, r.console, script.take(60))
        }
    }

    @Test
    fun `入れ子のバッククォートと、*の多いパターンのglobが動く`() {
        // #517・#521: バッククォートの入れ子は `\` を重ねて書く。`*` の多いパターン・深いパスの glob は、合っても合わなくても終わる
        val d = '$'
        fun nested(k: Int): String = if (k == 0) "echo ok" else "echo `" + nested(k - 1).replace("\\", "\\\\").replace("`", "\\`") + "`"
        val long = "a".repeat(100)
        val files = mapOf("/home/sub/$long" to "")
        val cases = linkedMapOf(
            nested(3) to "ok\nafter 0\n",
            nested(12) to "ok\nafter 0\n",
            // `\` が倍々に増えて入力に入りきらない深さは、誤りにして続く
            nested(16) to "sh: command too long\nafter 2\n",
            "echo /home/sub/" + "*a".repeat(50) + "*" to "/home/sub/$long\nafter 0\n",
            "echo /home/sub/" + "*a".repeat(50) + "*b" to "/home/sub/" + "*a".repeat(50) + "*b\nafter 0\n",
            "echo /home/sub/" + "*a".repeat(3000) + "* | args" to null,
            "echo /home/" + "*/".repeat(3000) + "x | args" to null,
            "echo /" + "*/".repeat(20000) + "x | args" to null,
        )
        for ((script, expected) in cases) {
            val r = shFile("sh /tmp/t2.sh; echo after ${d}?", files + ("/tmp/t2.sh" to script))
            if (expected != null) {
                assertEquals(expected, r.console, script.take(60))
            } else {
                // 合わないパターンはそのまま 1 語で渡る
                assertTrue(r.console.endsWith("after 0\n"), "${script.take(60)}: ${r.console.takeLast(300)}")
                assertFalse(r.console.contains("sh: "), "${script.take(60)}: ${r.console.takeLast(300)}")
            }
        }
    }

    @Test
    fun `数万のtestの!や括弧、&&・||・elifの連鎖は、誤りにしてシェルが動き続ける`() {
        // #517・#521: 再帰しない道（連鎖）も、極端な大きさでは領域が足りずに誤りになる。シェルは落ちずに親が続ける
        val d = '$'
        val cases = linkedMapOf(
            "test の ! 15000" to "[ " + "! ".repeat(15000) + "x ]; echo st",
            "test の ! 25000（展開）" to "s='" + "! ".repeat(25000) + "'; [ ${d}s x ]; echo st",
            "test の ( 15000（展開）" to "s='" + "( ".repeat(15000) + "x" + " )".repeat(15000) + "'; [ ${d}s ]; echo st",
            "test の ( 12000" to "[ " + "\\( ".repeat(12000) + "x" + " \\)".repeat(12000) + " ]; echo st",
            "&& 15000" to "true" + "&&true".repeat(15000) + "&&echo ok",
            "|| 15000" to "false" + "||false".repeat(15000) + "||echo ok",
            "elif 15000" to "if false; then :; " + "elif false; then :; ".repeat(15000) + "else echo ok; fi",
            "elif 30000" to "if false; then :; " + (1..30000).joinToString("\n") { "elif false; then :;" } + " else echo ok; fi",
        )
        for ((name, script) in cases) {
            val r = shFile("sh /tmp/big.sh; echo after ${d}?", mapOf("/tmp/big.sh" to script))
            assertTrue(Regex("sh: (out of memory|command too long|test: too deeply nested)\n").containsMatchIn(r.console), "$name: ${r.console.takeLast(300)}")
            assertTrue(Regex("after [12]\n$").containsMatchIn(r.console), "$name: ${r.console.takeLast(300)}")
            assertFalse(r.console.contains("ok\n") || r.console.contains("st\n"), name)
        }
    }

    @Test
    fun `変数に文字列を足していくループは、ループだけの燃料の数倍に収まる`() {
        // #520: 以前は足す値を 1 文字ずつ写していたので、長さの 2 乗で燃料を使った（3,000 回で 20 倍ほど）
        val d = '$'
        val n = 3000
        val loop = fuelTicks("i=0; while [ ${d}i -lt $n ]; do i=${d}((i+1)); done")
        val append = fuelTicks("s=; i=0; while [ ${d}i -lt $n ]; do s=\"${d}s x=\"; i=${d}((i+1)); done; [ ${d}{#s} -eq ${n * 3} ]")
        assertTrue(append <= loop * 2, "ループだけ $loop tick、足すループ $append tick")
    }

    @Test
    fun `長い値を何度も積み上げても、シェルの残る領域は尽きない`() {
        // #520: 古い値を返した空きが断片にならず、使い回される（足した量の合計は残る領域の 512 KiB を大きく超える）
        assertOutput(
            """
            3300 3000 ok
            """,
            """
            r=0
            while [ ${'$'}r -lt 40 ]; do
                s=; t=; i=0
                while [ ${'$'}i -lt 300 ]; do s="${'$'}s abcdefghij"; t="${'$'}t a*b?[c]\d"; i=${'$'}((i+1)); done
                r=${'$'}((r+1))
            done
            echo ${'$'}{#s} ${'$'}{#t} ok
            """,
        )
    }

    @Test
    fun `パターンに効く文字のある値とない値は、展開で引用のとおりに扱う`() {
        // #520: 値にパターンに効く文字がないと覚えた変数は、まとめて写す。ある値は今までどおり印を付ける
        assertOutput(
            """
            x* x*
            glob
            lit
            plain
            [x] y
            nolit
            """,
            """
            s=x; s="${'$'}s*"; t=${'$'}s; echo "${'$'}s" "${'$'}t"
            case xyz in ${'$'}t) echo glob;; esac
            case 'x*' in "${'$'}t") echo lit;; esac
            p=abc; q="${'$'}p"; case abc in ${'$'}q) echo plain;; esac
            u='[x]'; v="${'$'}u"; w=y; echo "${'$'}v" ${'$'}w
            case x in "${'$'}u") echo lit;; *) echo nolit;; esac
            """,
        )
    }

    @Test
    fun `誤りの知らせに入れる式やコマンドは、最初の改行の手前で切り詰める`() {
        // #524: 複数行の式やコマンドは、先頭の空白と改行を飛ばし、最初の行だけに `...` を付ける
        val d = '$'
        val cases = linkedMapOf(
            "echo `echo hi\n)`" to "sh: syntax error in command substitution: echo hi...\n\nafter 0\n",
            "echo `\n  echo hi\n)`" to "sh: syntax error in command substitution: echo hi...\n\nafter 0\n",
            "echo ${d}(( 1 +\n 2 2 ))" to "sh: arithmetic: syntax error: 1 +...\nafter 1\n",
            "echo ${d}(( 1 +\r\n 2 2 ))" to "sh: arithmetic: syntax error: 1 +...\nafter 1\n",
            // 後ろに空白と改行しか残らなければ、切ったとはしない
            "echo ${d}((\n 1 +\n ))" to "sh: arithmetic: expected an operand: 1 +\nafter 1\n",
        )
        for ((script, expected) in cases) {
            val r = shFile("sh /tmp/t2.sh; echo after ${d}?", mapOf("/tmp/t2.sh" to script))
            assertEquals(expected, r.console, script.take(60))
        }
    }

    @Test
    fun `誤りの知らせを切り詰めるとき、UTF-8の字の途中では切らない`() {
        // #521・#524: 40 バイト目をまたぐ多バイトの字は、字ごと落とす。40 バイト目で終わる字は残す
        val d = '$'
        val cases = linkedMapOf(
            // 2 バイトの字が 40・41 バイト目
            "a".repeat(39) + "é" + "a".repeat(10) to "a".repeat(39),
            // 3 バイトの字が 39〜41 バイト目
            "a".repeat(38) + "あ" + "a".repeat(10) to "a".repeat(38),
            // 4 バイトの字が 38〜41 バイト目
            "a".repeat(37) + "😀" + "a".repeat(10) to "a".repeat(37),
            // 2 バイトの字が 39・40 バイト目（ちょうど 40 バイトで終わる）
            "a".repeat(38) + "é" + "a".repeat(10) to "a".repeat(38) + "é",
            // 多バイトの字だけ
            "あ".repeat(20) to "あ".repeat(13),
        )
        for ((inner, shown) in cases) {
            val r = shFile("sh /tmp/t2.sh; echo after ${d}?", mapOf("/tmp/t2.sh" to "echo ${d}{$inner!}"))
            assertEquals("sh: $shown...: bad substitution\nafter 1\n", r.console, inner)
        }
    }

    @Test
    fun `IFSを変えたときのフィールド分割はPOSIXの決まりに従う`() {
        // #524: 空白でない IFS は続けば間に空のフィールドを作り、末尾の 1 つは空のフィールドを作らない。
        // IFS の空白は前後で無視し、空白でない区切りの隣の空白は区切りの一部になる。`IFS=` では分けない
        val d = '$'
        assertOutput(
            """
            <a> <> <b>
            <> <a>
            < a >
            <a> <b> <c> <> <d>
            <a> <b>
            <a b:c>
            <x y> <z>
            <x yz>
            <x y:z>
            <x y> <z>
            <x y> <z>
            <1> <2> <3> <x1> <2> <3y>
            <a:b> <a> <b>
            <p> <q> <x y z>
            <a> <b> <c>
            <a> <b>
            <x y z>
            """,
            """
            IFS=:
            v='a::b:'; args ${d}v
            v=':a'; args ${d}v
            v=' a '; args ${d}v
            IFS=' :'
            v=' a : b  c :: d '; args ${d}v
            v='a :'; args ${d}v b
            IFS=
            v='a b:c'; args ${d}v
            set -- 'x y' z; args ${d}*
            args "${d}*"
            IFS=':,'
            args "${d}*"
            args ${d}*
            args "${d}@"
            v='1,2:3'; args ${d}v x${d}{v}y
            v='a:b'; args "${d}v" ${d}v
            unset IFS
            v='  p   q  '; args ${d}v "${d}*"
            IFS=:; set -- 'a:b' c; args ${d}*
            args ${d}(echo 'a:b')
            IFS=' :'; set -- x y z; args "${d}*"
            """,
        )
    }
}
