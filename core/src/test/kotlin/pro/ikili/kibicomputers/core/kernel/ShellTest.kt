package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.ShellFixture.ConsoleHost
import pro.ikili.kibicomputers.core.kernel.ShellFixture.Result
import pro.ikili.kibicomputers.core.kernel.ShellFixture.foregroundProcesses
import pro.ikili.kibicomputers.core.kernel.ShellFixture.imageFile
import pro.ikili.kibicomputers.core.kernel.ShellFixture.imageStat
import pro.ikili.kibicomputers.core.kernel.ShellFixture.put
import pro.ikili.kibicomputers.core.kernel.ShellFixture.root
import pro.ikili.kibicomputers.core.kernel.ShellFixture.run
import pro.ikili.kibicomputers.core.kernel.event.EventQueue
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.KillResult
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.FileStat
import pro.ikili.kibicomputers.core.kernel.vfs.FileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.FileType
import pro.ikili.kibicomputers.core.kernel.obj.ObjectQuota
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.WasmRuntime
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentHost
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.validation.ModuleLimits
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 標準 OS のシェル `/bin/sh`（#101）を、カーネルの上で動かして確かめる。
 * 外のコマンドには、イメージの `echo`・`true`・`false` と、`os/test/shprobe.zig`（`cat`・`args`・`envget`・`exitwith`・`errout`・`hang`・`nap`）を使う
 */
class ShellTest {
    private val limit = ShellFixture.LIMIT

    private companion object {
        /** パイプラインの段を起こす間の番（#1430）の引数 */
        val GUARD = listOf("sh", "-c", "read x")
        const val CTRL_C = 3
        const val CTRL_D = 4
        const val CTRL_BACKSLASH = 28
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
        assertEquals(FileType.REGULAR_FILE, imageStat("/bin/sh").type)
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

            /**
             * 前景グループに [target]（引数を空白でつないだもの）がいるのを確かめてから、[key] を 1 回だけ送る。
             * [reaped] があれば、それが刈り取られて、シェルが残りの子を待つのを先に待つ
             */
            fun press(line: String, target: String, key: Byte, reaped: String? = null) = step({ "$target が前面にならない: $line / ${live()}\n${host.text()}" }) {
                m.lock.withLockValue {
                    val settled = reaped == null ||
                        m.kernel.processes.all().none { it.args.joinToString(" ") == reaped } && m.stateOf(pid) == ProcessState.WAITING_EVENT
                    val ready = settled && m.foregroundProcesses().any { it.args.joinToString(" ") == target }
                    if (ready) m.offerConsoleInput(byteArrayOf(key))
                    ready
                }
            }

            fun interrupt(line: String, target: String, status: Int = 130, key: Byte = 3, reaped: String? = null) {
                val seen = host.text().length
                send(line)
                press(line, target, key, reaped)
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
            // 空きを待つ間に先の子を刈り取っても、後の子が動いている間は前景を取り戻さない（同じ子を 2 回数えない）
            interrupt("echo \"${d}y\" | head -c 1 | sleep 1000; $rest", "sleep 1000", reaped = "head -c 1")
            // nap は、hang がパイプを開いたままなので、必ず空きを待つ間に刈り取られる。その後に hang を止めて、空きを待つのを終わらせる
            val seen = host.text().length
            val line = "echo \"${d}y\" | hang | nap | sleep 1000; $rest"
            send(line)
            step({ "nap が刈り取られない: ${live()}\n${host.text()}" }) {
                m.lock.withLockValue {
                    val all = m.kernel.processes.all()
                    val ready = all.any { it.args == listOf("sleep", "1000") } && all.none { it.args == listOf("nap") }
                    if (ready) m.killLocked(all.single { it.args == listOf("hang") }.pid, KillSignal.TERMINATE)
                    ready
                }
            }
            press(line, "sleep 1000", 3, reaped = "hang")
            awaitPrompt(seen, line)
            assertEquals(listOf(pid), live().map { it.first }, "$line: ${live()}")
            assertTrue(type("echo st=$d?").contains("st=130\n"), host.text())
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
    fun `会話的なシェルの前面のコマンドは1つのグループで、Ctrl+C 1 回で孫まで止まり、後ろのジョブは止まらない`() = timeout(limit) {
        // #1277: 前景がグループなので、無視する段・途中のコマンド置換・スクリプトの中の子があっても、推測なしで全員に届く
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val host = ConsoleHost()
            val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 32L * 1024 * 1024)
            root(m, mapOf("/home/s.sh" to "sleep 1000\necho no\"tyet\"\n", "/home/nest.sh" to "sh\ncat\n"))
            for (name in listOf("sleep", "tee", "yes")) m.put("/bin/$name", imageFile("/bin/$name"))
            val pid = m.exec("/bin/sh", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("sh"), env = mapOf("PATH" to "/bin"), fds = SpawnOptions.ROOT_PREOPEN))
            fun live() = m.lock.withLockValue { m.kernel.processes.all().filter { !it.state.isTerminal }.map { it.args.joinToString(" ") } }
            fun step(what: String, done: () -> Boolean) = eventuallyDescribe(150_000, { "$what / ${live()} / 前景 ${m.foregroundProcesses().map { it.args }}\n${host.text()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                done()
            }
            fun send(line: String): Int = host.text().length.also { m.offerConsoleInput("$line\n".toByteArray()) }
            fun awaitPrompt(seen: Int, what: String) = step("プロンプトに戻らない: $what") { host.text().let { it.length > seen && it.endsWith("$ ") } }

            /** 前景グループがちょうど [names] になったのを確かめて、Ctrl+C を 1 回だけ送る */
            fun interruptAt(what: String, names: Set<String>) = step("前景が $names にならない: $what") {
                m.lock.withLockValue {
                    val ready = m.foregroundProcesses().map { it.args.joinToString(" ") }.toSet() == names
                    if (ready) m.offerConsoleInput(byteArrayOf(3))
                    ready
                }
            }

            step("プロンプトが出ない") { host.text().endsWith("$ ") }
            // 後ろのジョブは別のグループ。プロンプトでの Ctrl+C でも、前面のコマンドの Ctrl+C でも止まらない
            var seen = send("sleep 777 &")
            awaitPrompt(seen, "後ろのジョブ")
            seen = host.text().length
            m.offerConsoleInput(byteArrayOf(3))
            awaitPrompt(seen, "プロンプトの Ctrl+C")
            val rest = listOf("sh", "sleep 777")
            assertEquals(rest, live())

            // 最後の段が Ctrl+C を無視しても、書く側が止まれば終わる
            seen = send("yes | tee -i /tmp/log >/tmp/out")
            interruptAt("tee -i", setOf("yes", "tee -i /tmp/log"))
            awaitPrompt(seen, "tee -i")
            assertEquals(rest, live())
            // スクリプトの中の子（シェルから見て孫）も残らない
            seen = send("sh /home/s.sh | tee /tmp/log")
            interruptAt("スクリプト", setOf("sh /home/s.sh", "sleep 1000", "tee /tmp/log"))
            awaitPrompt(seen, "スクリプト")
            assertEquals(rest, live())

            // 途中のコマンド置換は前景を動かさない。先に起こした cat は、端末を読みながら待ち続ける
            seen = send("cat | echo $(args z)")
            step("コマンド置換の出力が出ない") { host.text().indexOf("<z>", seen) >= 0 }
            step("cat が待たない") { m.foregroundProcesses().singleOrNull()?.let { it.args == listOf("cat") && it.state == ProcessState.WAITING_EVENT } == true }
            interruptAt("コマンド置換", setOf("cat"))
            awaitPrompt(seen, "コマンド置換")

            // 入れ子の会話的なシェルを抜けると、前景はスクリプトのグループに戻る
            seen = send("sh /home/nest.sh")
            step("内側のシェルが前景にならない") { m.foregroundProcesses().map { it.args } == listOf(listOf("sh")) && host.text().let { it.length > seen && it.endsWith("$ ") } }
            seen = send("exit 3")
            interruptAt("入れ子の後", setOf("sh /home/nest.sh", "cat"))
            awaitPrompt(seen, "入れ子の後")
            assertEquals(rest, live())

            // 括弧の中で順に動かすものも、パイプの先の段も、1 回で止まる（#1278）
            seen = send("(sleep 1000; echo no\"tyet\") | cat")
            step("括弧の中が前面にならない") {
                m.lock.withLockValue {
                    val ready = m.foregroundProcesses().map { it.args.joinToString(" ") }.containsAll(listOf("sleep 1000", "cat"))
                    if (ready) m.offerConsoleInput(byteArrayOf(3))
                    ready
                }
            }
            awaitPrompt(seen, "括弧")
            assertEquals(rest, live())
            assertFalse(host.text().contains("notyet"), host.text())
            send("kill -9 $!; exit")
            step("終わらない") { m.stateOf(pid).isTerminal }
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
    fun `前面のグループの先頭でないスクリプトも、子が raw にした端末のモードを戻す`() {
        // #1184 のレビュー: `./s.sh | tee log` のように、前景の番号が自分の pid でない前面のスクリプト（ここでは 2 段目）でも戻す
        val r = run(emptyList(), input = listOf("nap | sh -c 'rawexit; ttymode; env rawexit; ttymode; echo a | xargs rawexit; ttymode'", "exit"))
        assertEquals(3, Regex("(?m)^mode=1f$").findAll(r.console).count(), r.console)
    }

    @Test
    fun `前景をほかのグループが持つ間は、モードを変えることも戻すこともカーネルに断られる`() {
        // #1257・#1277: fgraw は後ろのジョブ（自分のグループ）で、前景を取って raw にし、生きたまま待つ。sh と env はその後も子を待ち終えるたびに
        // 覚えたモードに戻そうとするが、前景のプログラムが設定したモードは変わらない。rawexit は set-mode を断られると 104 で終わる
        val d = "${'$'}"
        val script = "fgraw & while [ \"$d(ttymode)\" != mode=00 ]; do nap; done >/dev/null; rawexit; echo st $d?; env rawexit; echo st $d?; ttymode; kill -9 $d!"
        val r = run(listOf("-c", script))
        assertTrue(r.console.endsWith("st 104\nst 104\nmode=00\n"), r.console)
    }

    @Test
    fun `会話的なシェルは、子がシグナルで終わったときだけ端末のモードを戻す`() {
        // #1278: noechodie はエコーだけを切って（行単位のまま）死ぬので、行の編集はこのモードを直さない。noecho は普通に終わるので残る（ADR 0798）。
        // 4 行目は、先に起こした段がある中のコマンド置換の子が死ぬ形（外側の区間が戻す）
        val d = "${'$'}"
        val lines = listOf(
            "noechodie; ttymode",
            "noechodie | cat; ttymode",
            "x=$d(noechodie); ttymode",
            "nap | cat $d(noechodie); ttymode",
            "(noechodie); ttymode",
            "noecho; ttymode",
            "exit",
        )
        val r = run(emptyList(), input = lines)
        val modes = Regex("(?m)^mode=([0-9a-f]{2})$").findAll(r.console).map { it.groupValues[1] }.toList()
        assertEquals(listOf("1f", "1f", "1f", "1f", "1f", "1d"), modes, r.console)
    }

    @Test
    fun `set -e で括弧の失敗に終わるシェルも、先に端末のモードを戻す`() {
        // #1278: 端末を戻す区間を抜けてから `set -e` を見る
        var mode = -1
        val r = run(listOf("-c", "set -e; (rawdie); echo no"), after = { _, m -> mode = m.lock.withLockValue { m.consoleTtyLocked().mode.bits } })
        assertEquals(137, r.exitCode, r.console)
        assertEquals("", r.console)
        assertEquals(0x1f, mode)
    }

    @Test
    fun `後ろのジョブは、行の編集の間も read の間も、端末のモードを変えない`() = timeout(limit) {
        // #1257・#1278: 後ろのスクリプトは、子を起こす前に覚えたモードに、子が終わるたびに戻そうとする。前景グループでないので断られる。
        // hang を 1 つ止めるたびに、戻してから次の hang を起こす。1 つ目の前に覚えるのは read の cooked、2 つ目の前は行の編集のモード
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val host = ConsoleHost()
            val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 32L * 1024 * 1024)
            root(m, mapOf("/home/bg.sh" to "hang\nhang\nhang\n"))
            val pid = m.exec("/bin/sh", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("sh"), env = mapOf("PATH" to "/bin"), fds = SpawnOptions.ROOT_PREOPEN))
            fun step(what: String, done: () -> Boolean) = eventuallyDescribe(150_000, { "$what\n${host.text()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                done()
            }
            val editing = 0x10
            val cooked = 0x1f
            fun mode() = m.lock.withLockValue { m.consoleTtyLocked().mode.bits }
            fun hang() = m.lock.withLockValue { m.kernel.processes.all().firstOrNull { !it.state.isTerminal && it.args == listOf("hang") }?.pid }
            fun send(text: String) = m.offerConsoleInput(text.toByteArray())

            /** シェル自身がモード [bits] で入力を待っている */
            fun shellWaits(bits: Int) = m.lock.withLockValue {
                val tty = m.consoleTtyLocked()
                tty.mode.bits == bits && tty.foregroundGroup == pid && tty.inputAvailable == 0 &&
                    m.kernel.processes[pid]?.state == ProcessState.WAITING_EVENT
            }

            /** 後ろのスクリプトが待っている hang を止め、戻し終えて次の hang を起こすまで待つ */
            fun finishHang() {
                val old = hang()!!
                m.lock.withLockValue { m.killLocked(old, KillSignal.KILL) }
                step("次の hang が起きない") { hang().let { it != null && it != old } }
            }

            step("プロンプトが出ない") { host.text().endsWith("$ ") && shellWaits(editing) }
            send("sh /home/bg.sh & read x\n")
            step("read が待たない") { hang() != null && shellWaits(cooked) }
            var seen = host.text().length
            send("\n")
            step("read の後のプロンプトが出ない") { host.text().let { it.length > seen && it.endsWith("$ ") } && shellWaits(editing) }
            finishHang()
            assertEquals(editing, mode(), "行の編集の間に戻された")
            seen = host.text().length
            // 左矢印が効く（行の編集のまま）
            send("echo ac\u001b[Db\n")
            step("行が編集できない") { host.text().indexOf("\nabc\n", seen) >= 0 && shellWaits(editing) }

            send("read y\n")
            step("read が待たない") { shellWaits(cooked) }
            finishHang()
            assertEquals(cooked, mode(), "read の間に戻された")
            seen = host.text().length
            send("v\n")
            step("read が終わらない") { host.text().let { it.length > seen && it.endsWith("$ ") } }

            send("kill -9 %1; echo got ${'$'}y; exit\n")
            // 出力は tick で配るので、終わっただけでは届ききっていないことがある
            step("終わらない") { m.stateOf(pid).isTerminal && host.text().contains("\ngot v\n") }
            m.lock.withLockValue { assertEquals(emptyList<List<String>>(), m.kernel.processes.all().filter { !it.state.isTerminal }.map { it.args }) }
        }
    }

    /**
     * 合図まで実行ファイルの読み込みを止める口（#1430）。子がグループに入る（`join`）前の順を、時間に頼らずに作る。
     * `hooks.duringSpawn` の時点の子はもうグループにいて直接届くので、そこでは作れない
     */
    private class LoadGates : ProgramLoader {
        class Gate(val bytes: ByteArray) {
            val reached = CountDownLatch(1)
            val release = CountDownLatch(1)
        }

        private val gates = CopyOnWriteArrayList<Gate>()

        fun add(bytes: ByteArray): Gate = Gate(bytes).also { gates += it }

        fun releaseAll() = gates.forEach { it.release.countDown() }

        override fun load(
            runtime: WasmRuntime,
            bytes: ByteArray,
            limits: ModuleLimits?,
            metered: Boolean,
            waitImports: Set<String>,
            host: ComponentHost,
        ): Program {
            gates.firstOrNull { it.bytes.contentEquals(bytes) }?.let {
                it.reached.countDown()
                // 期限なし（#916）。テストが落ちたときは、Harness の close の前に開ける（releaseOnClose）
                it.release.await()
            }
            return SharedPrograms.executableLoader.load(runtime, bytes, limits, metered, waitImports, host)
        }
    }

    /**
     * 会話的な `/bin/sh` を 1 つ動かす台（#1430）。`/p1/hang`〜`/p3/hang` は中身が互いに違い、読み込みを別々に止められる（[gate]）
     */
    private class Starting(private val h: Harness, val m: Machine, private val host: ConsoleHost, private val gates: LoadGates) {
        private val programs = List(3) { ShellFixture.freshProbe() }

        /** 起こしたプロセスの引数を、起こした順に */
        val spawned = CopyOnWriteArrayList<String>()

        /** 起こしたプロセスが、新しいグループの先頭か（[spawned] と同じ順） */
        val leads = CopyOnWriteArrayList<Boolean>()

        /** 次の [duringSpawn] で呼ぶもの（カーネルロックの中） */
        var duringSpawn: (String) -> Unit = {}
        private val shell: Int
        private var baseline = 0 to 0

        init {
            root(m, emptyMap())
            m.put("/bin/tee", imageFile("/bin/tee"))
            for ((i, bytes) in programs.withIndex()) {
                m.vfs.createDirectory(VfsPath.parse("/p${i + 1}"))
                m.put("/p${i + 1}/hang", bytes)
            }
            shell = m.exec("/bin/sh", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("sh"), env = mapOf("PATH" to "/bin"), fds = SpawnOptions.ROOT_PREOPEN))
            h.scheduler.hooks.duringSpawn = { mm, child ->
                val process = mm.kernel.processes[child]!!
                val args = process.args.joinToString(" ")
                spawned += args
                leads += process.groupId == child
                duringSpawn(args)
            }
            step("プロンプトが出ない") { host.text().endsWith("$ ") }
            baseline = resources()
        }

        /** `/home/sub` に空のファイル [name] を置いたファイルシステムをマウントし、そのファイルが最初に調べられた（開く前）ときに [action] を呼ぶ */
        fun onStat(name: String, action: () -> Unit) {
            val files = TestMemoryFileSystem()
            files.createFile(VfsPath.parse("/$name"))
            var called = false
            val trigger = object : FileSystem by files {
                override fun stat(path: VfsPath): FileStat {
                    if (!called && path == VfsPath.parse("/$name")) {
                        called = true
                        action()
                    }
                    return files.stat(path)
                }
            }
            m.vfs.mount(VfsPath.parse("/home/sub"), trigger, readOnly = false, source = "test:trigger")
        }

        /** 読み込みを止める（[number] は `/p<number>/hang`） */
        fun gate(number: Int): LoadGates.Gate = gates.add(programs[number - 1])

        fun live(): List<String> = m.lock.withLockValue { m.kernel.processes.all().filter { !it.state.isTerminal }.map { it.args.joinToString(" ") } }

        /** パイプの数と、シェルの fd の数 */
        private fun resources(): Pair<Int, Int> = m.lock.withLockValue {
            m.kernel.objects.count(ObjectQuota.PIPES) to m.kernel.processes[shell]!!.handles.size
        }

        /**
         * コマンドを動かす間のシェルの fd の空きが [free] 個になるように、fd 表を標準入力の写しで埋める（大きい番号から。小さい番号は
         * シェルが使う）。行を読む間だけ開いているイベントキュー（行の編集）は、空きに数える。[back] の数え方も合わせる
         */
        fun leaveFds(free: Int) = m.lock.withLockValue {
            val handles = m.kernel.processes[shell]!!.handles
            val stdin = handles[0]!!
            val editing = handles.entries().values.count { m.kernel.objects[it.objectId] is EventQueue }
            var fd = handles.limit
            var filled = 0
            while (handles.limit - handles.size + editing > free) {
                if (handles[--fd] != null) continue
                m.kernel.objects.retain(stdin.objectId)
                handles.insertAt(fd, stdin)
                filled++
            }
            baseline = baseline.first to baseline.second + filled
        }

        /** 番にだけ [signal] を送る */
        fun killGuard(signal: KillSignal) = m.lock.withLockValue {
            m.killLocked(m.kernel.processes.all().single { it.args == GUARD }.pid, signal)
        }

        fun step(what: String, done: () -> Boolean) = eventuallyDescribe(150_000, { "$what / ${live()} / 起こしたもの $spawned\n${host.text()}" }) {
            h.scheduler.tick()
            Thread.sleep(1)
            done()
        }

        /** [line] を打つ。返すのは、打つ前の出力の長さ（[back] に渡す） */
        fun send(line: String): Int = host.text().length.also { m.offerConsoleInput("$line\n".toByteArray()) }

        fun press(key: Int) {
            m.offerConsoleInput(byteArrayOf(key.toByte()))
        }

        /** [gate] の読み込みが始まったら [key] を打って、読み込みを通す */
        fun pressAt(gate: LoadGates.Gate, key: Int = CTRL_C) {
            step("読み込みが始まらない") { gate.reached.count == 0L }
            press(key)
            gate.release.countDown()
        }

        fun output(seen: Int): String = host.text().substring(seen)

        /** プロンプトに戻り、シェルのほかに何も残っていない（番・ゾンビ・パイプ・fd）ことを確かめる */
        fun back(seen: Int) {
            step("プロンプトに戻らない") { host.text().let { it.length > seen && it.endsWith("$ ") } }
            assertEquals(listOf("sh"), live(), host.text())
            m.lock.withLockValue {
                assertEquals(1, m.kernel.processes.limitedCount(), "刈り取っていない子がある: ${host.text()}")
                assertTrue(m.kernel.processes.all().none { it.args == GUARD }, "番が残っている: ${host.text()}")
            }
            assertEquals(baseline, resources(), "パイプか fd が残っている: ${host.text()}")
        }

        /** [seen] の行が Ctrl+C・Ctrl+\\ でやめられ、`$?` が [status] で、後ろの `echo no"tyet"` が動いていない */
        fun interrupted(seen: Int, status: Int = 130) {
            back(seen)
            assertFalse(output(seen).contains("notyet"), host.text())
            // シェルの失敗の知らせは出ない（Ctrl+\\ は、止まった段を知らせる 1 行が出る。#1196）
            if (status == 130) assertFalse(output(seen).contains("sh: "), host.text())
            val next = send("echo st=$?")
            back(next)
            assertTrue(output(next).contains("\nst=$status\n"), host.text())
        }
    }

    private fun starting(maxProcesses: Int = 64, block: Starting.() -> Unit) = timeout(limit) {
        val gates = LoadGates()
        Harness(execRuntime = EndiveRuntime(), programLoader = gates).use { h ->
            h.releaseOnClose { gates.releaseAll() }
            val host = ConsoleHost()
            val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 32L * 1024 * 1024, maxProcesses = maxProcesses)
            Starting(h, m, host, gates).block()
        }
    }

    @Test
    fun `パイプラインの段の読み込み中のCtrl+C 1回で、後から入る段も止まる`() {
        // #1430: 1 段目の読み込み中は番だけがグループにいる。2 段目・3 段目の読み込み中は、先の段と番がいる
        val rest = "; echo no\"tyet\""
        val two = "/p1/hang 1 | /p2/hang 2"
        val three = "$two | /p3/hang 3"
        val cases = listOf(
            Triple(two, 2, CTRL_C),
            Triple(two, 2, CTRL_BACKSLASH),
            Triple(two, 1, CTRL_C),
            Triple(three, 2, CTRL_C),
            Triple(three, 3, CTRL_C),
        )
        for ((line, number, key) in cases) {
            starting {
                val gate = gate(number)
                val seen = send(line + rest)
                pressAt(gate, key)
                interrupted(seen, if (key == CTRL_C) 130 else 131)
                // 止めた段より後の段は起こさない
                assertEquals(listOf(GUARD.joinToString(" ")) + (1..number).map { "/p$it/hang $it" }, spawned.toList(), line)
            }
        }
    }

    @Test
    fun `途中の段のコマンド置換を起こしている途中のCtrl+C 1回で、全部の段が止まる`() {
        // #1430: 置換の子も後から入る子。シェルの中で動かす echo と、子として起こす cat の両方の形で確かめる
        for (stage in listOf("echo", "cat")) {
            val line = { substitution: String -> "/p1/hang 1 | $stage $substitution; echo no\"tyet\"" }
            val d = "${'$'}"
            // 置換の子の読み込み中
            starting {
                val gate = gate(2)
                val seen = send(line("$d(/p2/hang 2)"))
                pressAt(gate)
                interrupted(seen)
            }
            // 1 段目が入った直後で、置換が始まる前。起こしている途中の子そのものは、このフックの中では止められない（本番では 1 回の
            // ロックで起こし終えるので、起きない形）ので、番にだけ INT を送る。1 段目は、気付いたシェルの kill-group で止まる
            starting {
                duringSpawn = { if (it == "/p1/hang 1") killGuard(KillSignal.INTERRUPT) }
                val seen = send(line("$d(/p2/hang 2)"))
                interrupted(seen)
                assertFalse(spawned.contains("/p2/hang 2"), spawned.toString())
            }
            // 1 つ目の置換の子を刈り取った直後
            starting {
                m.lock.withLockValue {
                    m.scheduler.hooks.afterReapLocked = { _, p -> if (p.args == listOf("nap")) press(CTRL_C) }
                }
                val seen = send(line("$d(nap) $d(/p2/hang 2)"))
                interrupted(seen)
                assertFalse(spawned.contains("/p2/hang 2"), spawned.toString())
            }
            // 2 つ目の置換の子の読み込み中
            starting {
                val gate = gate(2)
                val seen = send(line("$d(nap) $d(/p2/hang 2)"))
                pressAt(gate)
                interrupted(seen)
            }
            // 置換の中がパイプライン: 置換の子のシェルがグループに入る前（表に足しただけの所。まだ届かない）
            starting {
                var armed = false
                duringSpawn = { if (it == "/p1/hang 1") armed = true }
                m.scheduler.hooks.atSpawnStage = { at ->
                    if (armed && at == SpawnStage.TABLE) {
                        armed = false
                        press(CTRL_C)
                    }
                }
                val seen = send(line("$d(/p2/hang 2 | /p3/hang 3)"))
                interrupted(seen)
            }
            // 置換の中がパイプライン: 子のシェルが 2 段目を読み込んでいる間
            starting {
                val gate = gate(3)
                val seen = send(line("$d(/p2/hang 2 | /p3/hang 3)"))
                pressAt(gate)
                interrupted(seen)
            }
        }
    }

    @Test
    fun `起こしている途中のCtrl+Cでも、INTERRUPTを無視する段は止めず、まだ起こしていない段は起こさない`() = starting {
        val gate = gate(2)
        val seen = send("tee -i /tmp/log | /p2/hang 2 | /p3/hang 3; echo no\"tyet\"")
        step("読み込みが始まらない") { gate.reached.count == 0L }
        step("tee が無視を始めない") {
            m.lock.withLockValue { m.kernel.processes.all().any { it.args.first() == "tee" && KillSignal.INTERRUPT in it.ignoredSignals } }
        }
        press(CTRL_C)
        gate.release.countDown()
        step("後の段が止まらない") { "/p2/hang 2" in spawned && live() == listOf("sh", "tee -i /tmp/log") }
        assertFalse(spawned.contains("/p3/hang 3"), spawned.toString())
        press(CTRL_D)
        interrupted(seen)
    }

    @Test
    fun `番だけがTERMで止まっても、パイプラインは続き、次のCtrl+Cで止まる`() = starting {
        // #1430: グループ全体に届く INT・QUIT だけを、起こしている途中の Ctrl+C とみなす
        val gate = gate(2)
        val seen = send("/p1/hang 1 | /p2/hang 2")
        step("読み込みが始まらない") { gate.reached.count == 0L }
        killGuard(KillSignal.TERMINATE)
        gate.release.countDown()
        step("2 つの段が動かない") {
            m.foregroundProcesses().map { it.args.joinToString(" ") }.toSet() == setOf("/p1/hang 1", "/p2/hang 2")
        }
        press(CTRL_C)
        interrupted(seen)
    }

    @Test
    fun `番は後から入る子があるパイプラインにだけ置き、終われば何も残さない`() = starting {
        val d = "${'$'}"
        val withGuard = listOf("nap | cat", "nap | echo $d(nap)", "echo $d(nap) | cat", "nap | cat $d(nap) | echo last", "nosuch1 | nosuch2")
        val withoutGuard = listOf("echo a | cat", "nap", "x=$d(nap)", "echo a | echo b")
        for ((lines, guards) in listOf(withGuard to 1, withoutGuard to 0)) {
            for (line in lines) {
                spawned.clear()
                back(send(line))
                assertEquals(guards, spawned.count { it == GUARD.joinToString(" ") }, "$line: $spawned")
            }
        }
    }

    @Test
    fun `番の分でプロセスの上限に当たるパイプラインは、番を片付けて今までどおり動く`() {
        // #1430: 上限は、番がいなければちょうど足りる数（シェルと子 2 つ）
        val d = "${'$'}"
        starting(maxProcesses = 3) {
            for ((line, expected) in listOf(
                "nap | cat" to "napped\n",
                "nap | cat $d(nap)" to "cat: napped: cannot open\n",
                "nap | echo $d(nap)" to "napped\n",
            )) {
                val seen = send(line)
                back(seen)
                assertTrue(output(seen).contains(expected), output(seen))
                assertFalse(output(seen).contains("sh: "), output(seen))
            }
        }
        // 置換の子の読み込み中の Ctrl+C で、その spawn が番の分で上限に当たる: 起こし直さず、失敗も知らせない
        starting(maxProcesses = 3) {
            val gate = gate(2)
            val seen = send("/p1/hang 1 | echo $d(/p2/hang 2); echo no\"tyet\"")
            pressAt(gate)
            interrupted(seen)
            assertFalse(spawned.contains("/p2/hang 2"), spawned.toString())
        }
    }

    @Test
    fun `番の分でfdの上限に当たるパイプラインは、番を片付けて今までどおり動く`() {
        // #1430: シェルの fd の空きを、番がいると足りない数にする。やり直す所（段のパイプ・子の spawn・コマンド置換のパイプ・
        // ヒアドキュメントのパイプ）ごとに 1 件。tight の件は、番がいなければちょうど足りる数（1 つ少ないと動かない）
        class Case(val line: String, val free: Int, val expected: String, val tight: Boolean = true)

        val d = "${'$'}"
        val cases = listOf(
            // 段のパイプ
            Case("nap | cat", 3, "napped\n"),
            // 子の spawn（段のパイプは通る）
            Case("nap | cat", 4, "napped\n", tight = false),
            // コマンド置換のパイプ
            Case("echo $d(nap) | cat", 5, "napped\n"),
            // ヒアドキュメントのパイプ（打った行のエコーと区別できるよう、中身は展開させる）
            Case("nap | cat <<E\n$d((6*7))\nE", 5, "42\n"),
        )
        for (case in cases) {
            starting {
                leaveFds(case.free)
                val seen = send(case.line)
                back(seen)
                assertTrue(output(seen).contains(case.expected), "${case.line} ${case.free}: ${output(seen)}")
                assertFalse(output(seen).contains("sh: "), "${case.line} ${case.free}: ${output(seen)}")
            }
            if (!case.tight) continue
            starting {
                leaveFds(case.free - 1)
                val seen = send(case.line)
                back(seen)
                assertTrue(output(seen).contains("sh: "), "${case.line} ${case.free - 1}: ${output(seen)}")
            }
        }
    }

    @Test
    fun `番がCtrl+Cを受けた後でfdの上限に当たったら、失敗を知らせずにやめる`() {
        // #1430: 子の spawn。後の段の読み込み中に fd 表を埋めて Ctrl+C を送る（読み込みの後の spawn が MFILE になる）
        starting {
            val gate = gate(2)
            val seen = send("/p1/hang 1 | /p2/hang 2; echo no\"tyet\"")
            step("読み込みが始まらない") { gate.reached.count == 0L }
            leaveFds(0)
            press(CTRL_C)
            gate.release.countDown()
            interrupted(seen)
        }
        // シェルが作るパイプ（ヒアドキュメント）。直前のリダイレクトがファイルを開く所を合図に、番にだけ INT を送る（シェルは番を
        // 見る所を過ぎているので、気付くのはパイプを作れなかった後）
        starting {
            onStat("in") { killGuard(KillSignal.INTERRUPT) }
            leaveFds(6)
            val seen = send("nap | cat </home/sub/in <<E; echo no\"tyet\"\nbody\nE")
            interrupted(seen)
        }
    }

    @Test
    fun `番がいなければ、前の子を刈り取った後の子は新しい前景グループで起こす`() = starting {
        // #1278・#1430: 番がいる間は、途中の段の後のコマンド置換も番のグループに入る。番がいない（起こせない・上限で片付けた・TERM で
        // 止まった）ときは、前の子をすべて刈り取っていれば（前景は取り戻してある）、人の残るグループには入れず、新しいグループで起こす
        val d = "${'$'}"
        val open = CopyOnWriteArrayList<List<String>>()
        m.lock.withLockValue {
            m.scheduler.hooks.afterReapLocked = { mm, p -> if (mm.kernel.foregroundOf(mm.consoleTtyLocked()) == 0) open += p.args }
        }
        back(send("x=a; for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17; do x=$d{x}$d{x}; done"))
        // 2 段目は自分を KILL して、hang が親なしで同じグループに残る。その刈り取りは、1 段目の大きい出力（128 KiB）の空きを待つ間。
        // 番は、2 段目を起こすときに TERM で止める
        val stage = "hang </bin/cat >/tmp/h | { kill -s KILL $d$d; }"
        duringSpawn = {
            if (it == "sh -c $stage") {
                duringSpawn = {}
                killGuard(KillSignal.TERMINATE)
            }
        }
        val seen = send("echo \"${d}x\" | sh -c '$stage' | echo $d(nap)")
        step("プロンプトに戻らない") { output(seen).endsWith("$ ") }
        assertEquals(listOf("sh", "hang"), live(), output(seen).takeLast(500))
        assertFalse(leads[spawned.indexOf("sh -c $stage")], "$spawned $leads")
        assertTrue(leads[spawned.indexOf("nap")], "$spawned $leads")
        assertTrue(output(seen).contains("\nnapped\n"), output(seen).takeLast(500))
        assertEquals(emptyList<List<String>>(), open.toList())
        m.lock.withLockValue { m.killLocked(m.kernel.processes.all().single { it.args == listOf("hang") }.pid, KillSignal.KILL) }
        back(seen)
    }

    @Test
    fun `パイプラインの段を起こしている途中で1つの段だけが止まっても、後の段は止めず、次のCtrl+Cで止まる`() = timeout(limit) {
        // #1430・#1278: 番（グループ全体に届いたシグナルだけで止まる）があっても、段だけに届いたシグナルではほかの段を止めない。
        // 2 段目の spawn の途中で 1 段目にだけ INT を送って作る（時間に頼らない）。後の段は動き続けるが、次の Ctrl+C で止まり、残るものはない
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val host = ConsoleHost()
            val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 32L * 1024 * 1024)
            root(m, emptyMap())
            val pid = m.exec("/bin/sh", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("sh"), env = mapOf("PATH" to "/bin"), fds = SpawnOptions.ROOT_PREOPEN))
            fun live() = m.lock.withLockValue { m.kernel.processes.all().filter { !it.state.isTerminal }.map { it.args.joinToString(" ") } }
            fun step(what: String, done: () -> Boolean) = eventuallyDescribe(150_000, { "$what / ${live()}\n${host.text()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                done()
            }
            step("プロンプトが出ない") { host.text().endsWith("$ ") }
            // カーネルロックの中で呼ばれる
            h.scheduler.hooks.duringSpawn = { mm, child ->
                if (mm.kernel.processes[child]?.args == listOf("hang", "2")) {
                    val first = mm.kernel.processes.all().single { it.args == listOf("hang", "1") }
                    mm.killLocked(first.pid, KillSignal.INTERRUPT)
                }
            }
            val seen = host.text().length
            m.offerConsoleInput("hang 1 | hang 2\n".toByteArray())
            step("後の段が前面で待たない") {
                m.foregroundProcesses().singleOrNull()?.let { it.args == listOf("hang", "2") && it.state == ProcessState.WAITING_EVENT } == true
            }
            m.offerConsoleInput(byteArrayOf(3))
            step("プロンプトに戻らない") { host.text().let { it.length > seen && it.endsWith("$ ") } }
            assertEquals(listOf("sh"), live())
            m.offerConsoleInput("echo st=$?; exit\n".toByteArray())
            step("終わらない") { m.stateOf(pid).isTerminal && host.text().contains("\nst=130\n") }
        }
    }

    @Test
    fun `会話的なシェルは、前面の子を刈り取る間も前景を空にしない`() {
        // #1257・#1278: 前面のグループの最後の子を刈り取ると、グループは空になる。空の前景は誰でもモードを変えて読めるので、
        // 後ろのジョブが割り込めないよう、刈り取る前に前景を取り戻す。刈り取った瞬間を全部見る（時間に頼らない）
        val d = "${'$'}"
        val lines = listOf(
            // 単純なコマンド・パイプライン・括弧・コマンド置換・途中のコマンド置換・殺された子
            "nap",
            "nap | cat",
            "(nap)",
            "(nap; nap)",
            "x=$d(nap)",
            "nap | cat $d(nap)",
            "noechodie",
            // 途中の段の大きい出力（128 KiB）の空きを待つ間に刈り取り、その後の段のコマンド置換を動かす（番がいるので、置換の子は
            // 番のグループに入る。番がいないときに新しいグループで起こす形は `番がいなければ…` のテスト）
            "x=a; for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17; do x=$d{x}$d{x}; done",
            "echo \"${d}x\" | nap",
            "echo \"${d}x\" | nap | echo $d(nap)",
            "exit",
        )
        var reaps = 0
        val open = mutableListOf<List<String>>()
        val r = run(
            emptyList(),
            input = lines,
            ready = { i, m ->
                if (i == 0) {
                    // カーネルロックの中で呼ばれる
                    m.scheduler.hooks.afterReapLocked = { mm, p ->
                        reaps++
                        if (mm.kernel.foregroundOf(mm.consoleTtyLocked()) == 0) open += p.args
                    }
                }
                true
            },
        )
        assertEquals(emptyList<List<String>>(), open, r.console)
        // 上の行が起こす子（置換の中・括弧の中の子のシェルの子を含む）。刈り取りを見ていなければ落とす
        assertTrue(reaps >= 13, "reaps=$reaps ${r.console}")
        // 途中の段の後のコマンド置換も動く
        assertTrue(r.console.contains("\nnapped\n"), r.console)
    }

    @Test
    fun `killは%番号と-グループ番号で、後ろのジョブを孫まで止める`() {
        // #1278: 後ろのジョブは自分のグループ。スクリプトの中の hang（シェルから見て孫）も一緒に止まる。`/bin/kill` は `%番号` を受けない
        val d = "${'$'}"
        fun hangs(m: Machine) = m.lock.withLockValue { m.kernel.processes.all().count { !it.state.isTerminal && it.args == listOf("hang") } }
        val start = "sh /home/h.sh &"
        val lines = listOf(
            start,
            "kill %1; wait $d!; echo job $d?",
            start,
            "kill -- -$d!; wait $d!; echo group $d?",
            start,
            "/bin/kill -s INT -$d!; wait $d!; echo external $d?",
            "kill %9; echo none $d?",
            "/bin/kill %1; echo nojobs $d?",
            "exit",
        )
        var left = -1
        val r = run(
            emptyList(),
            mapOf("/home/h.sh" to "hang\necho no\"tyet\"\n"),
            input = lines,
            // 後ろに起こした次の行は、孫の hang が起きてから打つ
            ready = { i, m -> i == 0 || lines[i - 1] != start || hangs(m) == 1 },
            after = { _, m -> left = hangs(m) },
        )
        for (expected in listOf("\njob 143\n", "\ngroup 143\n", "\nexternal 130\n", "kill: %9: no such job\nnone 1\n", "kill: %1: arguments must be process IDs\nnojobs 1\n")) {
            assertTrue(r.console.contains(expected), "$expected: ${r.console}")
        }
        assertFalse(r.console.contains("notyet"), r.console)
        assertEquals(0, left, r.console)
    }

    @Test
    fun `会話的なシェルは、1つの段が自分のシグナルで止まっても、ほかの段を止めない`() {
        // #1278: 端末の Ctrl+C はカーネルが全段に届けるので、シェルからは止めない。打った行の残りは今までどおり捨てる（#1275）
        val d = "${'$'}"
        val r = run(emptyList(), input = listOf("sh -c 'kill -s INT $d$d' | nap", "echo st $d?", "exit"))
        assertTrue(r.console.contains("napped\n"), r.console)
        assertTrue(r.console.contains("\nst 130\n"), r.console)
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
            // (打つ行, Ctrl+C を送る相手の名前)。#473: Ctrl+C は、前景グループの生きているプロセスがちょうどその並びになったのを
            // カーネルで確かめてから1回だけ送る。出力や時間で待つと、遅いときに先に終わるはずの子（nap）へも届いてしまう。
            // nap のある行は、nap が書き終えたことも確かめる。hang を起こしてから nap を起こすまでの間も、前景は hang だけなので。
            // 余分に送ると、行の編集中に入って $? を 130 にし、検査が偽の成功にも偽の失敗にもなりうる
            val steps = listOf<Pair<String, List<String>?>>(
                "x=a; for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14; do x=${'$'}x${'$'}x; done" to null,
                // echo の出力はパイプより大きく、hang は読まない
                "echo \"${'$'}x\" | hang" to listOf("hang"),
                "echo after ${'$'}?" to null,
                // ためる上限（64 KiB）より大きく、空きを待つ間に Ctrl+C を受ける
                "y=${'$'}x${'$'}x${'$'}x${'$'}x${'$'}x${'$'}x${'$'}x${'$'}x; echo \"${'$'}y\" | hang" to listOf("hang"),
                "echo big ${'$'}?" to null,
                // 3 段: 読まない途中の hang にも届き、空きを待つのをやめる
                "echo \"${'$'}y\" | hang | cat" to listOf("hang", "cat"),
                "echo three ${'$'}?" to null,
                // 最後の段（外のコマンド nap）が先に自分で終わっても、残っている hang に届く（空きを待つ間と、子を待つ間）
                "echo \"${'$'}y\" | hang | nap" to listOf("hang"),
                "echo moved ${'$'}?" to null,
                "hang | nap" to listOf("hang"),
                "echo waited ${'$'}?" to null,
                // 最後の段がシェルの中で動く
                "hang | echo last" to listOf("hang"),
                "echo second ${'$'}?" to null,
                "exit" to null,
            )
            fun live() = m.lock.withLockValue { m.kernel.processes.all().filter { !it.state.isTerminal }.map { it.pid to it.args } }
            var next = 0
            var target: List<String>? = null
            var sent = false
            var seen = 0
            eventuallyDescribe(150_000, { "終わらない: ${steps.getOrNull(next - 1)?.first} / ${live()} / ${m.foregroundProcesses().map { it.args }}\n${host.text()}" }) {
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
                        // 確かめてから送るまでを同じロックの中で行う（hang と cat は自分では終わらないので、並びは変わらない）
                        val napDone = !steps[next - 1].first.endsWith("| nap") || host.text().indexOf("napped\n", seen) >= 0
                        if (napDone && m.foregroundProcesses().map { it.args.first() } == target) {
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
            // nap は2回とも自分で終わっている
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
