package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.api.device.Device
import pro.ikili.kibicomputers.api.device.DeviceMethods
import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.core.access.AccessPort
import pro.ikili.kibicomputers.core.access.AccessRequest
import pro.ikili.kibicomputers.core.access.AccessRequestLimiter
import pro.ikili.kibicomputers.core.access.AccessRequestRules
import pro.ikili.kibicomputers.core.access.AccessRules
import pro.ikili.kibicomputers.core.access.AccessView
import pro.ikili.kibicomputers.core.access.PlayerAccess
import pro.ikili.kibicomputers.core.access.PlayerRef
import pro.ikili.kibicomputers.core.kernel.ShellFixture.imageFile
import pro.ikili.kibicomputers.core.kernel.ShellFixture.put
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.TightFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.time.Duration
import java.util.UUID
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 標準出力に書けなかったときの扱い（#1442。設計書 stage1-basic-os.md の決定 13）。書いている途中でディスクがいっぱいになる先に
 * 書かせ、理由の 1 行と 0 でない終了コードになることを、`/bin` のコマンドの表とシェルの組み込みで確かめる。読み手が先に
 * 閉じた（`PIPE`）ときは、何も出ず、書く側の終了コードは表のとおり。`/bin` にコマンドを足したら、[commands]（標準出力に書く）か
 * [silent] に足す
 */
class StdoutWriteErrorTest {
    private val limit = Duration.ofSeconds(240)

    /**
     * [line]（行き先のリダイレクトは付けない）を動かすと、[name] の理由の行を出して [status] で終わる。読み手が先に閉じた
     * パイプに書いたときは、何も知らせずに [pipe] で終わる
     */
    private class Case(val line: String, val pipe: Int, val status: Int = 1, val name: String = line.substringAfter("/bin/").substringBefore(' '))

    /** シェルの組み込み [name] を [line] の形で動かす。[pipe] は [Case.pipe] と同じ */
    private class Builtin(val name: String, val line: String, val pipe: Int)

    /** `/bin` の、標準出力に書くコマンドと、その書き方 */
    private val commands: Map<String, List<Case>> = mapOf(
        "access" to listOf(Case("/bin/access", pipe = 0)),
        "basename" to listOf(Case("/bin/basename /a/b", pipe = 0)),
        "cat" to listOf(Case("/bin/cat /home/f", pipe = 1), Case("echo a | /bin/cat", pipe = 1)),
        "clear" to listOf(Case("/bin/clear", pipe = 1)),
        "cut" to listOf(Case("/bin/cut -c 1 /home/f", pipe = 1)),
        "date" to listOf(Case("/bin/date", pipe = 0)),
        "devcall" to listOf(Case("/bin/devcall test:dev get", pipe = 1)),
        "df" to listOf(Case("/bin/df", pipe = 1)),
        "diff" to listOf(Case("/bin/diff /home/f /home/g", pipe = 2, status = 2), Case("/bin/diff -u /home/f /home/g", pipe = 2, status = 2)),
        "dirname" to listOf(Case("/bin/dirname /a/b", pipe = 0)),
        "du" to listOf(Case("/bin/du /home/f", pipe = 1)),
        "echo" to listOf(Case("/bin/echo x", pipe = 1), Case("/bin/echo -n x", pipe = 1)),
        "env" to listOf(Case("/bin/env", pipe = 0)),
        "find" to listOf(Case("/bin/find /home", pipe = 1)),
        "grep" to listOf(
            Case("/bin/grep a /home/f", pipe = 0, status = 2),
            Case("/bin/grep -c a /home/f", pipe = 0, status = 2),
            Case("/bin/grep -l a /home/f", pipe = 0, status = 2),
        ),
        "head" to listOf(Case("/bin/head /home/f", pipe = 1), Case("/bin/head -c 3 /home/f", pipe = 1), Case("/bin/head /home/f /home/g", pipe = 1)),
        "kill" to listOf(Case("/bin/kill -l", pipe = 0)),
        "less" to listOf(Case("/bin/less /home/f", pipe = 0)),
        "ls" to listOf(Case("/bin/ls /home", pipe = 1), Case("/bin/ls -l /home", pipe = 1)),
        "lsdev" to listOf(Case("/bin/lsdev", pipe = 1), Case("/bin/lsdev -l", pipe = 1)),
        "man" to listOf(Case("/bin/man cat", pipe = 0), Case("/bin/man -k cat", pipe = 0)),
        "more" to listOf(Case("/bin/more /home/f", pipe = 0)),
        "mount" to listOf(Case("/bin/mount", pipe = 1), Case("/bin/mount -l", pipe = 1)),
        "nano" to listOf(Case("/bin/nano -h", pipe = 0)),
        "printenv" to listOf(Case("/bin/printenv", pipe = 0), Case("/bin/printenv PATH", pipe = 0)),
        "ps" to listOf(Case("/bin/ps", pipe = 1)),
        "pwd" to listOf(Case("/bin/pwd", pipe = 1)),
        "seq" to listOf(Case("/bin/seq 3", pipe = 0), Case("/bin/seq 100000", pipe = 0)),
        "sort" to listOf(Case("/bin/sort /home/f", pipe = 0)),
        "stat" to listOf(Case("/bin/stat /home/f", pipe = 1)),
        "tail" to listOf(Case("/bin/tail /home/f", pipe = 1), Case("/bin/tail -n +1 /home/f", pipe = 1), Case("/bin/tail /home/f /home/g", pipe = 1)),
        "tee" to listOf(Case("echo a | /bin/tee", pipe = 0)),
        "tr" to listOf(Case("echo a | /bin/tr a b", pipe = 1)),
        "uniq" to listOf(Case("/bin/uniq /home/f", pipe = 0)),
        "vi" to listOf(Case("/bin/vi -h", pipe = 0)),
        "wc" to listOf(Case("/bin/wc /home/f", pipe = 0)),
        "which" to listOf(Case("/bin/which cat", pipe = 0)),
        // 自分では書かない。起こした echo が知らせ、xargs は子の失敗の 123 で終わる
        "xargs" to listOf(Case("echo a | /bin/xargs", pipe = 123, name = "echo", status = 123)),
        "yes" to listOf(Case("/bin/yes", pipe = 0), Case("/bin/yes ${'$'}(printf %05000d 0)", pipe = 0)),
    )

    /** 標準出力に書くシェルの組み込みと、その書き方 */
    private val builtins: List<Builtin> = listOf(
        Builtin("echo", "echo x", pipe = 1),
        Builtin("printf", "printf x", pipe = 1),
        Builtin("printf", "printf 'x\\c'", pipe = 0),
        Builtin("pwd", "pwd", pipe = 1),
        Builtin("cd", "cd -", pipe = 0),
        Builtin("export", "export -p", pipe = 1),
        Builtin("readonly", "readonly -p", pipe = 1),
        Builtin("set", "set", pipe = 1),
        Builtin("set", "set -o", pipe = 0),
        Builtin("type", "type cd ls", pipe = 0),
        Builtin("command", "command -v cd", pipe = 0),
        Builtin("kill", "kill -l", pipe = 0),
        Builtin("jobs", "jobs", pipe = 1),
    )

    /** 標準出力に書かないコマンド */
    private val silent = setOf("cp", "false", "mkdir", "mv", "reboot", "rm", "rmdir", "shutdown", "sleep", "touch", "true", "umount")

    /**
     * 表に入れないもの。`sh` の組み込みは別のテストで確かめる。`lua` の出力はスクリプトが決める（`print` は上流の Lua と同じく
     * 失敗を返さず、`io.write` は失敗を返り値で返す）
     */
    private val excluded = setOf("sh", "lua")

    private object FakeAccessPort : AccessPort {
        override val limiter: AccessRequestLimiter = AccessRequestLimiter()

        override fun view(): AccessView =
            AccessView(PlayerAccess.ownedBy(PlayerRef(UUID.fromString("00000000-0000-0000-0000-00000000000a"), "Alex")), AccessRules.DEFAULT)

        override fun requestRules(): AccessRequestRules = AccessRequestRules(60_000, 2)

        override fun deliver(request: AccessRequest) = Unit
    }

    private object TestDevice : Device {
        override val kind: String = "test:dev"
        override val methods: DeviceMethods = DeviceMethods.builder()
            .direct("get") { _, _ -> arrayOf(DeviceValue.of(1L)) }
            .build()
    }

    private val image: ImageFileSystem by lazy { requireNotNull(ImageFileSystem.bundled("os")) { "os.zip がリソースにない" } }

    private val binNames: List<String> by lazy { image.readDirectory(image.stat(VfsPath.parse("/bin")).node).map { it.name } }

    /**
     * `/bin/sh -c [script]` を動かし、終わるまで待ってコンソールの出力を返す。`/full` は何も書けないディスク（開くことと作ることはできる）、
     * `/part` は [PART_BYTES] バイトで途中でいっぱいになるディスク
     */
    private fun sh(script: String): String = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val host = ShellFixture.ConsoleHost()
            val m = h.machine(
                fuelPerTick = 10_000_000,
                host = host,
                maxProcesses = 64,
                memoryBytes = 32L * 1024 * 1024,
                environment = MachineEnvironment.builder().access(FakeAccessPort).build(),
            )
            m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
            for (d in listOf("/bin", "/tmp", "/home", "/full", "/part", "/usr", "/usr/share", "/usr/share/man", "/usr/share/man/man1")) {
                m.vfs.createDirectory(VfsPath.parse(d))
            }
            m.vfs.mount(VfsPath.parse("/full"), TightFileSystem().apply { free = 0 }, readOnly = false, source = "test:full")
            m.vfs.mount(VfsPath.parse("/part"), TightFileSystem().apply { free = PART_BYTES }, readOnly = false, source = "test:part")
            assertTrue(m.devices.attach("00000000-0000-4000-8000-0000000001a1", TestDevice))
            for (name in binNames) m.put("/bin/$name", imageFile("/bin/$name"))
            m.put("/usr/share/man/man1/cat.1", imageFile("/usr/share/man/man1/cat.1"))
            m.put("/home/f", "a\nb\n".toByteArray())
            m.put("/home/g", "a\nc\n".toByteArray())
            m.put("/home/big", (1..BIG_LINES).joinToString("") { "x$it\n" }.toByteArray())
            val pid = m.exec(
                "/bin/sh",
                KernelDrivers.DEFAULT,
                SpawnOptions(
                    args = listOf("sh", "-c", script),
                    env = mapOf("PATH" to "/bin", "HOME" to "/home"),
                    cwd = "/",
                    fds = SpawnOptions.ROOT_PREOPEN,
                ),
            )
            eventuallyDescribe(200_000, { "終わらない: ${host.text()}" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                m.stateOf(pid).isTerminal
            }
            assertEquals(ProcessState.EXITED, m.stateOf(pid), host.text())
            repeat(5) { h.scheduler.tick() }
            host.text()
        }
    }

    @Test
    fun `binのコマンドは、表か、標準出力に書かないものの一覧に入っている`() {
        assertEquals(binNames.sorted(), (commands.keys.toList() + silent + excluded).sorted())
    }

    @Test
    fun `書けないディスクに書くと、どのコマンドも理由を1行出して0でない終了コードで終わる`() {
        val cases = commands.values.flatten()
        // 落ちたときにどの行か分かるように、終了コードの後ろに行を出す（単引用符で、`$(...)` は展開しない）
        val script = cases.withIndex().joinToString("\n") { (i, c) -> "${c.line} 2>&1 >/full/$i; echo ${'$'}? '${c.line}'" }
        val expected = cases.joinToString("") { c -> "${c.name}: write error: $NO_SPACE\n${c.status} ${c.line}\n" }
        assertEquals(expected, sh(script))
    }

    @Test
    fun `シェルの組み込みも、書けないと理由を1行出して1で終わる`() {
        val script = "cd /tmp; cd /home; readonly R=1; sleep 100 &\n" +
            builtins.withIndex().joinToString("\n") { (i, b) -> "${b.line} 2>&1 >/full/$i; echo ${'$'}?" } +
            "\nkill ${'$'}!\n" +
            // `-e` は、書けなかった組み込みで止まる
            "set -e; echo x >/full/e 2>/tmp/e; echo 止まらない"
        val expected = builtins.joinToString("") { "sh: ${it.name}: write error: $NO_SPACE\n1\n" }
        assertEquals(expected, sh(script))
    }

    @Test
    fun `途中でいっぱいになる形、出力のファイルを指す形、teeのファイル、ほかの知らせとの順`() {
        val out = sh(
            """
            cat /home/big 2>&1 >/part/a; echo ${'$'}?; wc -c /part/a
            sort -o /full/o /home/f 2>&1; echo ${'$'}?
            uniq /home/f /full/u 2>&1; echo ${'$'}?
            echo a | tee /home/copy 2>&1 >/full/t; echo ${'$'}?; cat /home/copy
            grep a /home/f /nope 2>&1 >/full/g; echo ${'$'}?
            """.trimIndent(),
        )
        assertEquals(
            """
            cat: write error: $NO_SPACE
            1
            16384 /part/a
            sort: /full/o: $NO_SPACE
            1
            uniq: /full/u: $NO_SPACE
            1
            tee: write error: $NO_SPACE
            1
            a
            grep: /nope: No such file or directory
            grep: write error: $NO_SPACE
            2
            """.trimIndent() + "\n",
            out,
        )
    }

    @Test
    fun `読み手が先に閉じた形では、何も出ない`() {
        val lines = listOf(
            "yes" to "y",
            "seq 100000" to "1",
            "cat /home/big" to "x1",
            "head -n 100000 /home/big" to "x1",
            "tail -n 100000 /home/big" to "x1",
            "less /home/big" to "x1",
            "grep x /home/big" to "x1",
            "sort /home/big" to "x1",
            "uniq /home/big" to "x1",
            "cut -c 1- /home/big" to "x1",
            "tr a b </home/big" to "x1",
            "cat /home/big | tee" to "x1",
            "x=${'$'}(cat /home/big); echo \"${'$'}x\"" to "x1",
            "sh -c 'while echo y; do :; done'" to "y",
        )
        val script = lines.joinToString("\n") { "{ ${it.first}; } | head -n 1" }
        assertEquals(lines.joinToString("") { it.second + "\n" }, sh(script))
    }

    @Test
    fun `読み手が先に閉じた形では、どのコマンドも組み込みも何も知らせず、終了コードは表のとおり`() {
        val lines = commands.values.flatten().map { it.line to it.pipe } + builtins.map { it.line to it.pipe }
        // 先に `yes` を同じパイプに書かせる。`yes` が終わるのは読み手が閉じた後なので、続く行の書き込みは必ず `PIPE` になる
        val script = "cd /tmp; cd /home; readonly R=1\n" +
            lines.joinToString("\n") { (line, _) ->
                // 組み込みの `jobs` は、書くものがあるように後ろのジョブを 1 つ作る
                val job = if (line == "jobs") "sleep 100 & " else ""
                val quoted = line.replace("'", "'\\''")
                "{ ${job}yes; $line 2>>/tmp/err; echo ${'$'}? '$quoted' >>/tmp/status; } | true"
            } +
            "\ncat /tmp/status /tmp/err"
        assertEquals(lines.joinToString("") { (line, pipe) -> "$pipe $line\n" }, sh(script))
    }

    private companion object {
        const val NO_SPACE = "No space left on device"

        /** 途中でいっぱいになるディスクの大きさ（`cat` の 1 回の書き込み 8 KiB が 2 回入る） */
        const val PART_BYTES = 20_000L

        /** パイプの大きさより大きくなる行の数 */
        const val BIG_LINES = 20_000
    }
}
