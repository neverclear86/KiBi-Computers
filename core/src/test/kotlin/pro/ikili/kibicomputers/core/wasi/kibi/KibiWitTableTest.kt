package pro.ikili.kibicomputers.core.wasi.kibi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.core.device.DeviceValueCodec
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1Kibi
import java.io.File

/**
 * p1 向けの import の表（[WasiP1Kibi]）が、`core/src/main/wit/` の WIT からずれていないこと（#73・#75・#426・#427）。
 * 完全なパーサーではなく、`package`・`interface`・`resource`・関数の名前だけを読む。
 * WIT として正しいか（解析・解決できるか）は `KibiWitParseTest` が wasm-tools で確かめる。ここの予約語の検査は、速く分かりやすく失敗させるための補助。
 *
 * 書き方の検査は、凍結の前の改訂の案（`src/main/wit-draft/v0.1/`。#1276。ADR 1276）にも掛ける。案はまだ実装していないので、p1 の表とは比べない。
 * 案は #1335 が消すので、ディレクトリがなければ案の検査は何もしない。
 */
class KibiWitTableTest {
    private val mainRoot = File("src/main/wit")

    private val draftRoot = File("src/main/wit-draft/v0.1")

    /** 書き方の検査を掛ける WIT の置き場（今の WIT と、あれば改訂の案） */
    private fun roots(): List<File> = listOfNotNull(mainRoot, draftRoot.takeIf { it.isDirectory })

    /** [root] の WIT から ADR 0073 の規則で導いた、(モジュール名, 関数名) の集合 */
    private fun derived(root: File = mainRoot): Set<Pair<String, String>> {
        val out = HashSet<Pair<String, String>>()
        val files = witFiles(root)
        val pkgRe = Regex("""^\s*package\s+([a-z0-9-]+):([a-z0-9-]+)@([0-9.]+)\s*;""")
        val ifaceRe = Regex("""^\s*interface\s+([a-z0-9-]+)\s*\{""")
        val resourceRe = Regex("""^\s*resource\s+([a-z0-9-]+)\s*\{""")
        val funcRe = Regex("""^\s*%?([a-z0-9-]+)\s*:\s*(static\s+)?(async\s+)?func\b""")
        val ctorRe = Regex("""^\s*constructor\s*\(""")
        for (f in files) {
            var pkg: Triple<String, String, String>? = null
            var iface: String? = null
            var resource: String? = null
            var depth = 0
            for (raw in f.readLines()) {
                val line = raw.substringBefore("//")
                pkgRe.find(line)?.let { pkg = Triple(it.groupValues[1], it.groupValues[2], it.groupValues[3]) }
                val p = pkg
                if (depth == 0) ifaceRe.find(line)?.let { iface = it.groupValues[1] }
                if (depth == 1) resourceRe.find(line)?.let { r ->
                    resource = r.groupValues[1]
                    out += module(p!!, iface!!) to "[resource-drop]${r.groupValues[1]}"
                }
                val i = iface
                if (p != null && i != null) {
                    val r = resource
                    if (depth == 1 && r == null) funcRe.find(line)?.let { out += module(p, i) to it.groupValues[1] }
                    if (depth == 2 && r != null) {
                        funcRe.find(line)?.let {
                            val kind = if (it.groupValues[2].isNotBlank()) "[static]" else "[method]"
                            out += module(p, i) to "$kind$r.${it.groupValues[1]}"
                        }
                        if (ctorRe.containsMatchIn(line)) out += module(p, i) to "[constructor]$r"
                    }
                }
                depth += line.count { it == '{' } - line.count { it == '}' }
                if (depth <= 1) resource = null
                if (depth == 0) iface = null
            }
        }
        return out
    }

    private fun module(p: Triple<String, String, String>, iface: String) = "${p.first}:${p.second}/$iface@${p.third}"

    @Test
    fun `p1向けのimportはすべてWITにある`() {
        val wit = derived()
        for (fn in WasiP1Kibi.functions) assertTrue(fn in wit, "$fn が WIT にない（WIT から導いたもの: $wit）")
    }

    @Test
    fun `p1に出しているinterfaceのWITの関数はすべてp1に出している`() {
        val wit = derived().filter { it.first in WasiP1Kibi.modules }.toSet()
        assertTrue(wit.isNotEmpty())
        for (fn in wit) assertTrue(fn in WasiP1Kibi.functions, "$fn を p1 に出していない")
    }

    @Test
    fun `今のWITの関数は、すべて改訂の案にもある`() {
        // 今の WIT に関数を足す・改名する PR が、案に写し忘れると落ちる（ADR 1276 の「案の寿命」5）。案にだけある関数は、まだ実装していない分
        if (!draftRoot.isDirectory) return
        val missing = derived() - derived(draftRoot)
        assertEquals(emptySet<Pair<String, String>>(), missing, "src/main/wit を変えたら、同じ変更を src/main/wit-draft/v0.1 にも入れる")
    }

    private fun witFiles(root: File): List<File> =
        root.walkTopDown().filter { it.isFile && it.extension == "wit" }.toList().also { assertTrue(it.isNotEmpty(), "WIT がない: $root") }

    /** 書き方の検査を掛ける、すべての置き場（[roots]）の WIT */
    private fun allWitFiles(): List<File> = roots().flatMap { witFiles(it) }

    private fun witText(path: String): String = File(mainRoot, path).readText()

    @Test
    fun `kibi_ioのfdとpipeの関数はすべてp1に出している`() {
        val io = derived().filter { it.first.startsWith("kibi:io/") }.toSet()
        assertEquals(
            setOf(WasiP1Kibi.IO_FD to "dup", WasiP1Kibi.IO_FD to "dup-to", WasiP1Kibi.IO_PIPE to "create"),
            io.filter { it.first == WasiP1Kibi.IO_FD || it.first == WasiP1Kibi.IO_PIPE }.toSet(),
        )
        // p2 だけの interface は p1 に出さない
        val streams = "kibi:io/pipe-streams@0.1.0"
        assertTrue(io.any { it.first == streams }, "$streams が WIT にない")
        assertFalse(streams in WasiP1Kibi.modules, "$streams を p1 に出している")
    }

    @Test
    fun `kibi_ioのp1のworldはwasiを参照せず、p2はwasi_io_streamsのstreamだけを使う`() {
        val world = witText("kibi-io/world.wit")
        val imports = Regex("""world\s+imports\s*\{([^}]*)}""").find(world)!!.groupValues[1]
        assertFalse("wasi:" in imports, imports)
        for (f in listOf("fd.wit", "pipe.wit", "tty.wit")) {
            assertFalse(useLines(witText("kibi-io/$f")).any { "wasi:" in it }, "$f が wasi:* を使っている")
        }
        val uses = useLines(witText("kibi-io/pipe-streams.wit")).filter { "wasi:" in it }
        assertEquals(listOf("use wasi:io/streams@0.2.12.{input-stream, output-stream};"), uses)
    }

    @Test
    fun `kibi_io_ttyの関数はすべてp1に出していて、2つのworldがttyをimportし、ttyはwasiを参照しない`() {
        val expected = setOf("is-tty", "get-mode", "set-mode", "get-size", "get-foreground", "set-foreground").map { WasiP1Kibi.IO_TTY to it }.toSet()
        assertEquals(expected, derived().filter { it.first == WasiP1Kibi.IO_TTY }.toSet())
        for (fn in expected) assertTrue(fn in WasiP1Kibi.functions, "$fn を p1 に出していない")
        val world = witText("kibi-io/world.wit")
        for (w in listOf("imports", "imports-p2")) {
            val body = Regex("""world\s+$w\s*\{([^}]*)}""").find(world)!!.groupValues[1]
            assertTrue(Regex("""(?m)^\s*import\s+tty\s*;""").containsMatchIn(body), "$w が tty を import していない: $body")
        }
        assertFalse(useLines(witText("kibi-io/tty.wit")).any { "wasi:" in it }, "tty.wit が wasi:* を使っている")
    }

    @Test
    fun `kibi_kernel_timersとkibi_computer_clockの関数はすべてp1に出している`() {
        val wit = derived()
        val timers = setOf(
            "[static]timer.create", "[method]timer.set-after", "[method]timer.set-at", "[method]timer.cancel", "[method]timer.read", "[resource-drop]timer",
        ).map { WasiP1Kibi.TIMERS to it }.toSet()
        val clock = setOf("uptime-ticks", "world-ticks").map { WasiP1Kibi.CLOCK to it }.toSet()
        assertEquals(timers, wit.filter { it.first == WasiP1Kibi.TIMERS }.toSet())
        assertEquals(clock, wit.filter { it.first == WasiP1Kibi.CLOCK }.toSet())
        for (fn in timers + clock) assertTrue(fn in WasiP1Kibi.functions, "$fn を p1 に出していない")
    }

    @Test
    fun `kibi_computer_powerの関数はすべてp1に出していて、worldがpowerをimportし、wasiを参照しない`() {
        val wit = derived()
        val power = setOf("shutdown", "reboot").map { WasiP1Kibi.POWER to it }.toSet()
        assertEquals(power, wit.filter { it.first == WasiP1Kibi.POWER }.toSet())
        for (fn in power) assertTrue(fn in WasiP1Kibi.functions, "$fn を p1 に出していない")
        val world = witText("kibi-computer/world.wit")
        assertTrue(Regex("""import\s+power\s*;""").containsMatchIn(world), world)
        assertFalse(useLines(witText("kibi-computer/power.wit")).any { "wasi:" in it })
    }

    @Test
    fun `kibi_computer_accessの関数はすべてp1に出していて、2つのworldがaccessをimportし、wasiを参照しない`() {
        val access = setOf("get-access", "request-add", "request-remove", "request-transfer").map { WasiP1Kibi.ACCESS to it }.toSet()
        assertEquals(access, derived().filter { it.first == WasiP1Kibi.ACCESS }.toSet())
        for (fn in access) assertTrue(fn in WasiP1Kibi.functions, "$fn を p1 に出していない")
        val world = witText("kibi-computer/world.wit")
        for (w in listOf("imports", "imports-p2")) {
            val body = Regex("""world\s+$w\s*\{([^}]*)}""").find(world)!!.groupValues[1]
            assertTrue(Regex("""(?m)^\s*import\s+access\s*;""").containsMatchIn(body), "$w が access を import していない: $body")
        }
        assertFalse(useLines(witText("kibi-computer/access.wit")).any { "wasi:" in it })
    }

    @Test
    fun `kibi_kernelのp2のinterfaceはWITにあり、p1には出さない`() {
        val wit = derived()
        val expected = mapOf(
            "kibi:kernel/timers-poll@0.1.0" to "subscribe",
            "kibi:kernel/events-poll@0.1.0" to "subscribe",
        )
        for ((m, f) in expected) {
            assertTrue((m to f) in wit, "$m.$f が WIT にない")
            assertFalse(m in WasiP1Kibi.modules, "$m を p1 に出している")
        }
    }

    @Test
    fun `kibi_kernelのp1の部分はwasiを参照せず、p2はpipe-streamsと同じ版のwasi_io_pollのpollableだけを使う`() {
        val world = witText("kibi-kernel/world.wit")
        val imports = Regex("""world\s+imports\s*\{([^}]*)}""").find(world)!!.groupValues[1]
        assertFalse("wasi:" in imports, imports)
        for (f in listOf("types.wit", "events.wit", "timers.wit", "world.wit")) {
            assertFalse(useLines(witText("kibi-kernel/$f")).any { "wasi:" in it }, "$f が wasi:* を使っている")
        }
        assertFalse(useLines(witText("kibi-computer/clock.wit")).any { "wasi:" in it })
        for (f in listOf("timers-poll.wit", "events-poll.wit")) {
            val uses = useLines(witText("kibi-kernel/$f")).filter { "wasi:" in it }
            assertEquals(listOf("use wasi:io/poll@0.2.12.{pollable};"), uses, f)
        }
        // pipe-streams（ADR 0075）と同じ wasi:io の版（同じゲストの中で pollable の型をそろえる。ADR 0426）
        val ioVersion = Regex("""wasi:io/[a-z-]+@([0-9]+\.[0-9]+\.[0-9]+)""")
        val streamsVersion = ioVersion.find(witText("kibi-io/pipe-streams.wit"))!!.groupValues[1]
        val pollVersion = ioVersion.find(witText("kibi-kernel/timers-poll.wit"))!!.groupValues[1]
        assertEquals(streamsVersion, pollVersion)
    }

    @Test
    fun `kibi_fsのmountsの関数はすべてp1に出し、一覧の2つだけがcabi_reallocを要り、待たない`() {
        val wit = derived()
        val expected = setOf("mount", "unmount", "list-mounts", "list-disks").map { WasiP1Kibi.FS_MOUNTS to it }.toSet()
        assertEquals(expected, wit.filter { it.first == WasiP1Kibi.FS_MOUNTS }.toSet())
        for (fn in expected) assertTrue(fn in WasiP1Kibi.functions, "$fn を p1 に出していない")
        for (name in listOf("list-mounts", "list-disks")) {
            assertTrue(WasiP1Kibi.needsRealloc(WasiP1Kibi.FS_MOUNTS, name))
            assertFalse("${WasiP1Kibi.FS_MOUNTS}.$name" in WasiP1.WAIT_IMPORTS)
        }
        assertFalse(WasiP1Kibi.needsRealloc(WasiP1Kibi.FS_MOUNTS, "mount"))
        assertFalse(WasiP1Kibi.needsRealloc(WasiP1Kibi.FS_MOUNTS, "unmount"))
    }

    @Test
    fun `kibi_processのprocessの関数はすべてp1に出し、process-pollは出さない`() {
        val wit = derived()
        val expected = setOf(
            "[static]process.spawn", "[method]process.pid", "[method]process.status", "[method]process.kill", "[resource-drop]process",
            "kill-pid", "kill-group", "new-group", "list-processes", "self-pid", "parent-pid", "set-signal-ignored", "get-cwd", "set-cwd",
        ).map { WasiP1Kibi.PROCESS to it }.toSet()
        assertEquals(expected, wit.filter { it.first == WasiP1Kibi.PROCESS }.toSet())
        for (fn in expected) assertTrue(fn in WasiP1Kibi.functions, "$fn を p1 に出していない")
        assertTrue(WasiP1Kibi.needsRealloc(WasiP1Kibi.PROCESS, "get-cwd"))
        assertTrue(WasiP1Kibi.needsRealloc(WasiP1Kibi.PROCESS, "list-processes"))
        assertFalse("${WasiP1Kibi.PROCESS}.list-processes" in WasiP1.WAIT_IMPORTS)
        assertFalse(WasiP1Kibi.needsRealloc(WasiP1Kibi.PROCESS, "[static]process.spawn"))
        val poll = "kibi:process/process-poll@0.1.0"
        assertTrue((poll to "subscribe") in wit, "$poll が WIT にない")
        assertFalse(poll in WasiP1Kibi.modules, "$poll を p1 に出している")
    }

    @Test
    fun `kibi_processのp1の部分はwasiを参照せず、p2はほかのkibiパッケージと同じ版のwasiだけを使う`() {
        val world = witText("kibi-process/world.wit")
        val imports = Regex("""world\s+imports\s*\{([^}]*)}""").find(world)!!.groupValues[1]
        assertFalse("wasi:" in imports, imports)
        assertFalse(useLines(witText("kibi-process/process.wit")).any { "wasi:" in it }, "process.wit が wasi:* を使っている")
        assertEquals(
            listOf(
                "use wasi:io/poll@0.2.12.{pollable};",
                "use wasi:io/streams@0.2.12.{input-stream, output-stream};",
                "use wasi:filesystem/types@0.2.12.{descriptor};",
            ),
            useLines(witText("kibi-process/process-poll.wit")).filter { "wasi:" in it },
        )
        // process は kibi:kernel/types の error-code を使う（p1 の errno と同じ並び）
        assertTrue("use kibi:kernel/types@0.1.0.{error-code};" in useLines(witText("kibi-process/process.wit")))
    }

    /** WIT のパッケージ（`ns:pkg@ver`）→ interface 名 → その中で定義した型と、`use` で取り込んだ型の名前（取り込んだ型も、ほかの interface から `use` できる） */
    private fun definedTypes(texts: List<String>): Map<String, Map<String, Set<String>>> {
        val out = HashMap<String, HashMap<String, HashSet<String>>>()
        val pkgRe = Regex("""^\s*package\s+([a-z0-9-]+:[a-z0-9-]+@[0-9.]+)\s*;""")
        val ifaceRe = Regex("""^\s*interface\s+([a-z0-9-]+)\s*\{""")
        val typeRe = Regex("""^\s*(?:enum|variant|record|flags|resource|type)\s+%?([a-z0-9-]+)""")
        val usedRe = Regex("""^\s*use\s+[^{]*\{([^}]*)}""")
        for (text in texts) {
            var pkg: String? = null
            var iface: String? = null
            var depth = 0
            for (raw in text.lines()) {
                val line = raw.substringBefore("//")
                pkgRe.find(line)?.let { pkg = it.groupValues[1] }
                if (depth == 0) ifaceRe.find(line)?.let { iface = it.groupValues[1] }
                val p = pkg
                val i = iface
                if (depth == 1 && p != null && i != null) {
                    val types = out.getOrPut(p) { HashMap() }.getOrPut(i) { HashSet() }
                    typeRe.find(line)?.let { types += it.groupValues[1] }
                    usedRe.find(line)?.let { u -> types += u.groupValues[1].split(",").map { it.trim().substringAfter(" as ") }.filter { it.isNotEmpty() } }
                }
                depth += line.count { it == '{' } - line.count { it == '}' }
                if (depth == 0) iface = null
            }
        }
        return out
    }

    /** [text]（package 宣言のある1ファイル）の `use` の参照のうち、[types] で見つからないもの */
    private fun unresolvedUses(text: String, types: Map<String, Map<String, Set<String>>>): List<String> {
        val own = Regex("""(?m)^\s*package\s+([a-z0-9-]+:[a-z0-9-]+@[0-9.]+)\s*;""").find(text)!!.groupValues[1]
        val useRe = Regex("""^use\s+(?:([a-z0-9-]+:[a-z0-9-]+)/)?([a-z0-9-]+)(@[0-9.]+)?\.\{([^}]*)}\s*;$""")
        val out = ArrayList<String>()
        for (u in useLines(text)) {
            val m = useRe.find(u) ?: run {
                out += u
                null
            } ?: continue
            val ns = m.groupValues[1]
            if (ns.startsWith("wasi:")) {
                if (!Regex("""^[0-9]+\.[0-9]+\.[0-9]+$""").matches(m.groupValues[3].removePrefix("@"))) out += u
                continue
            }
            val pkg = if (ns.isEmpty()) own else "$ns${m.groupValues[3]}"
            val iface = types[pkg]?.get(m.groupValues[2])
            for (name in m.groupValues[4].split(",").map { it.trim().substringBefore(" as ") }.filter { it.isNotEmpty() }) {
                if (iface == null || name !in iface) out += "$u ($name)"
            }
        }
        return out
    }

    @Test
    fun `WITのuseの参照先のパッケージ・interface・型が同じ置き場のWITにある`() {
        for (root in roots()) {
            val rootTypes = definedTypes(witFiles(root).map { it.readText() })
            for (f in witFiles(root)) {
                assertEquals(emptyList<String>(), unresolvedUses(f.readText(), rootTypes), f.path)
            }
        }
        // 誤りを見つけられること: ない型・ない interface・版の違い
        val bad = """
            package kibi:process@0.1.0;
            interface x {
                use kibi:kernel/types@0.1.0.{no-such-type};
                use kibi:kernel/nothing@0.1.0.{error-code};
                use kibi:kernel/types@0.9.0.{error-code};
                use process.{exit-status, nope};
            }
        """.trimIndent()
        val types = definedTypes(witFiles(mainRoot).map { it.readText() })
        assertEquals(4, unresolvedUses(bad, types).size, unresolvedUses(bad, types).toString())
    }

    @Test
    fun `WITの置き場にはdepsもシンボリックリンクも置かない`() {
        val all = roots().flatMap { it.walkTopDown().toList() }
        assertFalse(all.any { it.isDirectory && it.name == "deps" }, "deps/ を置いている（解決はテストの時に組み立てる）")
        assertFalse(all.any { java.nio.file.Files.isSymbolicLink(it.toPath()) }, "シンボリックリンクを置いている")
    }

    private fun useLines(text: String): List<String> =
        text.lines().map { it.substringBefore("//").trim() }.filter { it.startsWith("use ") }

    @Test
    fun `WITの識別子は予約語に当たらない`() {
        for (f in allWitFiles()) {
            val bad = reservedIdentifiers(f.readText())
            assertTrue(bad.isEmpty(), "${f.path}: 予約語の識別子（% で逃がすか改名する）: $bad")
        }
    }

    @Test
    fun `予約語の検査は引数名のfromを拾い、%fromは通す`() {
        val bad = """
            interface fd {
                dup-to: func(from: u32, to: u32) -> result<_, error-code>;
            }
        """.trimIndent()
        assertEquals(listOf("from"), reservedIdentifiers(bad))
        assertEquals(emptyList<String>(), reservedIdentifiers(bad.replace("(from:", "(%from:")))
        val names = """
            interface use {
                enum e {
                    ok,
                    stream,
                }
            }
        """.trimIndent()
        assertEquals(listOf("use", "stream"), reservedIdentifiers(names))
    }

    /**
     * [text] の中で、`%` を付けずに予約語を使った識別子（定義する名前・引数名・フィールド名・case 名）。
     * `package`・`use`・`import`・`export`・`include` の行の中（パッケージ名など）は見ない
     */
    private fun reservedIdentifiers(text: String): List<String> {
        val out = ArrayList<String>()
        val named = Regex("""(?<![%\w-])(?:interface|world|resource|record|variant|enum|flags|type)\s+([a-z][a-z0-9-]*)""")
        val beforeColon = Regex("""(?<![%\w-])([a-z][a-z0-9-]*)\s*:(?!:)""")
        val caseName = Regex("""^\s*(%?)([a-z][a-z0-9-]*)\s*[,(]""")
        val opener = Regex("""^\s*(enum|flags|variant)\b[^{]*\{""")
        var inCases = false
        for (raw in text.lines()) {
            val line = raw.substringBefore("//")
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            if (Regex("""^(package|use|import|export|include)\b""").containsMatchIn(trimmed)) continue
            named.findAll(line).forEach { if (it.groupValues[1] in WIT_KEYWORDS) out += it.groupValues[1] }
            beforeColon.findAll(line).forEach { if (it.groupValues[1] in WIT_KEYWORDS) out += it.groupValues[1] }
            if (inCases) {
                caseName.find(line)?.let { if (it.groupValues[1].isEmpty() && it.groupValues[2] in WIT_KEYWORDS) out += it.groupValues[2] }
                if ("}" in line) inCases = false
            }
            if (opener.containsMatchIn(line) && "}" !in line.substringAfter("{")) inCases = true
        }
        return out
    }

    @Test
    fun `WITはどれもpackage行を持ち、置き場とパッケージ名が合い、パッケージごとにworld importsがある`() {
        val pkgRe = Regex("""(?m)^\s*package\s+kibi:([a-z0-9-]+)@0\.1\.0\s*;""")
        for (f in allWitFiles()) {
            val m = pkgRe.find(f.readText())
            assertTrue(m != null, "${f.path} に package kibi:<pkg>@0.1.0; の行がない（KibiWitTableTest の derived・unresolvedUses の前提）")
            assertEquals("kibi-${m!!.groupValues[1]}", f.parentFile.name, "${f.path}: 置き場 kibi-<pkg>/ とパッケージ名が合わない")
        }
        val dirs = roots().flatMap { it.listFiles { d -> d.isDirectory }.orEmpty().toList() }
        assertTrue(dirs.isNotEmpty())
        for (d in dirs) {
            val text = d.listFiles { f -> f.extension == "wit" }.orEmpty().joinToString("\n") { it.readText() }
            assertTrue(Regex("""(?m)^\s*world\s+imports\s*\{""").containsMatchIn(text), "$d に world imports がない（ADR 0073）")
        }
    }

    @Test
    fun `公開するWITに、動かしていないp3の下書きがない（#1328）`() {
        for (f in allWitFiles()) {
            assertFalse(f.name.endsWith("-async.wit"), f.path)
            val code = f.readLines().joinToString("\n") { it.substringBefore("//") }
            assertFalse(Regex("""\basync\b|-async\b|\bimports-p3\b|wasi:[^;]*@0\.3\.""").containsMatchIn(code), "${f.path} に p3 の下書きが残っている（置き場は wit-draft/p3）")
        }
    }

    @Test
    fun `WITには%で逃がした識別子がない`() {
        val escaped = Regex("""%([a-z][a-z0-9-]*)""")
        val found = allWitFiles().flatMap { f ->
            f.readLines().map { it.substringBefore("//") }.flatMap { line -> escaped.findAll(line).map { f.name to it.groupValues[1] }.toList() }
        }.toSet()
        assertEquals(ESCAPED_ALLOWED, found, "WIT のキーワードに当たらない名前を選ぶ（ADR 0073）。逃がすときは ADR に理由を書いて ESCAPED_ALLOWED に足す")
    }

    /** [text] の中の variant [name] の case 名（並び順） */
    private fun variantCases(text: String, name: String): List<String> {
        val body = Regex("""variant\s+$name\s*\{([^}]*)}""").find(text.lines().joinToString("\n") { it.substringBefore("//") })
        checkNotNull(body) { "variant $name がない" }
        return body.groupValues[1].split(",").map { it.trim().substringBefore("(").trim() }.filter { it.isNotEmpty() }
    }

    @Test
    fun `値の型はkibi_kernelのtypesに1つだけで、case名の並びは判別子とDeviceValueの種類に合う`() {
        val value = variantCases(witText("kibi-kernel/types.wit"), "value")
        assertEquals(DeviceValue.Type.entries.map { it.name.lowercase() }, value)
        val tags = mapOf(
            "none" to DeviceValueCodec.NONE, "integer" to DeviceValueCodec.INTEGER, "float" to DeviceValueCodec.FLOAT, "boolean" to DeviceValueCodec.BOOLEAN,
            "text" to DeviceValueCodec.TEXT, "bytes" to DeviceValueCodec.BYTES, "array" to DeviceValueCodec.ARRAY, "table" to DeviceValueCodec.TABLE,
        )
        assertEquals(value.indices.toList(), value.map { tags[it] })
        // イベントとデバイスは、use で同じ型を使う（別の型を持たない。#1293）
        for (file in listOf("kibi-kernel/events.wit", "kibi-device/types.wit")) {
            val text = witText(file).lines().joinToString("\n") { it.substringBefore("//") }
            assertTrue(Regex("""use\s+\S*types\S*\.\{error-code, value}""").containsMatchIn(text), file)
            assertFalse(Regex("""variant\s+\S*value""").containsMatchIn(text), file)
        }
    }

    @Test
    fun `kibi_deviceはbusだけをp1に出し、typesとp2のinterfaceは出さない`() {
        val device = derived().filter { it.first.startsWith("kibi:device/") }.toSet()
        assertTrue(("kibi:device/bus@0.1.0" to "list-devices") in device, device.toString())
        assertTrue(("kibi:device/bus-poll@0.1.0" to "subscribe") in device, device.toString())
        assertEquals(setOf("kibi:device/bus@0.1.0"), WasiP1Kibi.modules.filter { it.startsWith("kibi:device/") }.toSet())
        // 止まりうるのは invoke だけ（#77。ADR 0077）
        assertEquals(
            setOf("kibi:device/bus@0.1.0.[method]device.invoke"),
            WasiP1.WAIT_IMPORTS.filter { it.startsWith("kibi:device/") }.toSet(),
        )
    }

    private companion object {
        /**
         * WIT のキーワード（wit-parser の字句解析 `crates/wit-parser/src/ast/lex.rs` の `keyword`）。
         * `kibi:*` では、識別子にキーワードを使わない名前を選ぶ（ADR 0073）。どうしても使うときだけ `%` を付け（例: 引数名の `%from`）、
         * 理由を ADR に書いて [ESCAPED_ALLOWED] に足す
         *
         * `KibiWitParseTest` が使う wasm-tools 1.256.0（Endive 1.3.1 の `run.endive:wasm-tools` が同梱する版）の
         * lex.rs と突き合わせた。Endive を上げて同梱の wasm-tools が変わったら、その版の lex.rs と見比べて直す。
         * `float32`・`float64` は今の lexer にはない（古い WIT のキーワード）が、識別子に使うと古いツールで
         * 読めなくなるので残している
         */
        val WIT_KEYWORDS: Set<String> = setOf(
            "use", "type", "func", "from", "as", "with", "include", "static", "constructor", "async",
            "interface", "world", "package", "import", "export", "resource", "record", "variant", "enum", "flags",
            "own", "borrow", "list", "map", "option", "result", "tuple", "future", "stream", "error-context",
            "string", "char", "bool", "u8", "u16", "u32", "u64", "s8", "s16", "s32", "s64", "f32", "f64", "float32", "float64", "_",
        )

        /**
         * `src/main/wit/` で `%` で逃がしてよい識別子（ファイル名 → 識別子）。今はない（ADR 0073。#65 で `event-value` の
         * case 名を、逃がさずに済む名前に改名した）。足すときは、改名すると意味が変わる・WASI の同じ概念と名前が食い違う理由を ADR に書く
         */
        val ESCAPED_ALLOWED: Set<Pair<String, String>> = emptySet()
    }
}
