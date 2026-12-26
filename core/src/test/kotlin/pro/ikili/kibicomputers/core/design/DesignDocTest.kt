package pro.ikili.kibicomputers.core.design

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.device.DeviceLimits
import pro.ikili.kibicomputers.core.kernel.MachineConfig
import pro.ikili.kibicomputers.core.kernel.MachineLimits
import pro.ikili.kibicomputers.core.kernel.MachineState
import pro.ikili.kibicomputers.core.kernel.event.EventLimits
import pro.ikili.kibicomputers.core.kernel.openPathWorstBytes
import pro.ikili.kibicomputers.core.kernel.pendingCallsWorstBytes
import pro.ikili.kibicomputers.core.kernel.process.DEFAULT_HANDLE_LIMIT
import pro.ikili.kibicomputers.core.kernel.tty.Tty
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.log.GuestLogLimiter
import pro.ikili.kibicomputers.core.persist.ColdBootCause
import java.io.File
import java.util.zip.ZipInputStream

/**
 * 設計書（`docs/design/` の全部の `.md`。#1181・#1281）に書いた数と名前が、コードとずれていないこと（`SyscallDocTest` と同じ考え）。
 *
 * 設計書の守りたい行の末尾に `<!-- check: <名前>=<値> -->` の印を付ける。値は数か、名前の並び（`,` 区切り。`-names` で終わる印。順序は問わない）。
 * - 印の名前は [actual] の名前とちょうど一致する（コード側にある値は、設計書のどこかに印がある。設計書の印は、どれもコードに対応がある）
 * - 印の値は、コードの定数・列挙・ファイルから数えた値と一致する（名前の並びは、同じ名前の印を何行かに分けて書いてよい。文書をまたいでもよい。
 *   合わせてコードの集合とちょうど一致し、重複しない）
 * - 印の値は、その行の文にも出てくる（印だけ書き換えて、文の数を放っておくことはできない）。1 行に印が複数あるときは、同じ値の印の数だけ文にもその値が出てくることを求める
 *   （別の印の数に当たって通らないように。#1211）。`#` の後の数（Issue の番号）は数えない。ただし、文の中に印と関係のない同じ数がたまたまあれば、それには当たってしまう
 */
class DesignDocTest {
    private val designDir = File("../docs/design")

    /** [place] は `<設計書のディレクトリからの相対パス>:<行>` */
    private class Mark(val key: String, val value: String, val place: String, val text: String)

    private val markPattern = Regex("""<!-- check: ([a-z0-9-]+)=(\S+) -->""")

    /** [dir] の下の全部の `.md` の印 */
    private fun marks(dir: File = designDir): List<Mark> {
        val docs = dir.walkTopDown().filter { it.isFile && it.extension == "md" }.sorted().toList()
        assertTrue(docs.isNotEmpty(), "設計書がない: ${dir.path}")
        val out = ArrayList<Mark>()
        for (doc in docs) {
            val file = doc.relativeTo(dir).invariantSeparatorsPath
            doc.readLines().forEachIndexed { i, line ->
                val found = markPattern.findAll(line).toList()
                if (found.isEmpty()) return@forEachIndexed
                // 印を除いた文。数の「4,096」は「4096」と同じに見る
                val text = markPattern.replace(line, "").replace(",", "")
                for (m in found) out += Mark(m.groupValues[1], m.groupValues[2], "$file:${i + 1}", text)
            }
        }
        return out
    }

    /** 同梱イメージ（`os.zip`）の中の、`dir/` の下のファイルの名前 */
    private fun osImageFiles(dir: String): List<String> {
        val zip = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/images/os.zip")) { "os.zip がない" }
        val out = ArrayList<String>()
        ZipInputStream(zip).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (!e.isDirectory && e.name.startsWith("$dir/")) out += e.name.removePrefix("$dir/")
            }
        }
        return out
    }

    /** `core/src/main/wit/` の `package kibi:<名前>@<版>;` の（名前, 版）の組 */
    private fun witPackages(): Set<Pair<String, String>> {
        val pattern = Regex("""^package kibi:([a-z-]+)@([0-9.]+);""", RegexOption.MULTILINE)
        val witRoot = File("src/main/wit")
        val files = witRoot.walkTopDown().filter { it.isFile && it.extension == "wit" }.toList()
        assertTrue(files.isNotEmpty(), "WIT がない: ${witRoot.path}")
        return files.flatMap { f -> pattern.findAll(f.readText()).map { it.groupValues[1] to it.groupValues[2] } }.toSet()
    }

    /** 設計書の印の名前 → コードから数えた値。名前の並び（`-names`）は集合 */
    private fun actual(): Map<String, Set<String>> {
        val packages = witPackages()
        val bin = osImageFiles("bin")
        val sbin = osImageFiles("sbin")
        fun n(value: Int) = setOf(value.toString())
        // バイトを、0.5 MiB の単位に丸めた MiB の文字列にする（設計書の「約 16.5 MiB」の形）
        fun mib(bytes: Long) = setOf((Math.round(bytes / (512.0 * 1024)) / 2.0).toString().removeSuffix(".0"))
        val processes = MachineConfig.builder().build().maxProcesses
        val openPathWorst = openPathWorstBytes(processes)
        val pendingCallsWorst = pendingCallsWorstBytes(processes)
        return mapOf(
            "open-path-limit-mib" to mib(MachineLimits.OPEN_PATH_BYTES),
            "open-path-worst-mib" to mib(openPathWorst),
            "pending-calls-per-process" to n(DeviceLimits.MAX_PENDING_CALLS),
            "pending-calls-per-machine" to n(DeviceLimits.MAX_PENDING_CALLS_PER_MACHINE),
            "pending-calls-worst-mib" to mib(pendingCallsWorst),
            "open-path-and-pending-calls-worst-mib" to mib(openPathWorst + pendingCallsWorst),
            "machine-states" to n(MachineState.entries.size),
            "machine-state-names" to MachineState.entries.map { it.name }.toSet(),
            "cold-boot-causes" to n(ColdBootCause.entries.size),
            "kibi-wit-packages" to n(packages.map { it.first }.toSet().size),
            "kibi-wit-package-names" to packages.map { it.first }.toSet(),
            "kibi-wit-version" to packages.map { it.second }.toSet(),
            "guest-log-fuel-yield-programs" to n(GuestLogLimiter.FUEL_YIELD_PROGRAMS),
            "guest-log-window-ticks" to n(GuestLogLimiter.WINDOW_TICKS.toInt()),
            "guest-log-detail-limit" to n(GuestLogLimiter.DETAIL_LIMIT),
            "guest-log-max-message-chars" to n(GuestLogLimiter.MAX_MESSAGE_CHARS),
            "guest-log-max-stack-frames" to n(GuestLogLimiter.MAX_STACK_FRAMES),
            "guest-log-top-machines" to n(GuestLogLimiter.TOP_MACHINES),
            "fd-limit" to n(DEFAULT_HANDLE_LIMIT),
            "event-queue-capacity-max" to n(EventLimits.MAX_CAPACITY),
            "tty-history-lines" to n(Tty.HISTORY_MAX_ENTRIES),
            "vfs-name-max-bytes" to n(VfsPath.MAX_NAME_BYTES),
            "vfs-path-max-bytes" to n(VfsPath.MAX_PATH_BYTES),
            // `/bin` の Zig のコマンド（`/bin/lua` を除く）
            "os-bin-commands" to n(bin.count { it != "lua" }),
            "os-bin-command-names" to bin.filter { it != "lua" }.toSet(),
            // `/bin` のコマンドと `/bin/lua` と `/sbin` のもの
            "os-programs" to n(bin.size + sbin.size),
        )
    }

    private fun values(mark: Mark): Set<String> = if (mark.key.endsWith("-names")) mark.value.split(",").toSet() else setOf(mark.value)

    @Test
    fun `設計書の印の名前は、コードから数える値の名前とちょうど一致する`() {
        val marked = marks().map { it.key }.toSet()
        assertEquals(actual().keys, marked, "印のない値、またはコードに対応のない印がある")
    }

    @Test
    fun `設計書の印の値は、コードから数えた値と一致する`() {
        val actual = actual()
        val all = marks()
        // 数の印は、1 つずつがコードの値と一致する
        for (mark in all.filterNot { it.key.endsWith("-names") }) {
            assertEquals(actual.getValue(mark.key), values(mark), "${mark.place} の ${mark.key}")
        }
    }

    @Test
    fun `設計書の名前の印は、同じ名前の印を合わせるとコードの名前の集合とちょうど一致する`() {
        val actual = actual()
        // 名前の一覧は、何行かに分けて書いてよい（`os-bin-command-names` はコマンドの分類ごとの行）。重複も抜けも許さない
        val byKey = marks().filter { it.key.endsWith("-names") }.groupBy { it.key }
        for ((key, group) in byKey) {
            val listed = group.flatMap { values(it) }
            assertEquals(listed.size, listed.toSet().size, "$key の名前が重複している: ${listed.groupingBy { it }.eachCount().filterValues { it > 1 }.keys}")
            assertEquals(actual.getValue(key), listed.toSet(), "$key（${group.map { it.place }}）")
        }
    }

    @Test
    fun `設計書の印の値は、その行の文にも出てくる`() {
        val problems = marks().groupBy { it.place }.values.flatMap { lineMissing(it) }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun `印は、設計書のディレクトリの全部の文書から集める`(@TempDir dir: File) {
        dir.resolve("a.md").writeText("状態は 4 つ。 <!-- check: machine-states=4 -->\n")
        dir.resolve("sub").mkdir()
        dir.resolve("sub/b.md").writeText("見出し\n状態は 5 つ。 <!-- check: machine-states=5 -->\n")
        dir.resolve("note.txt").writeText("<!-- check: machine-states=6 -->\n")
        assertEquals(listOf("a.md:1=4", "sub/b.md:2=5"), marks(dir).map { "${it.place}=${it.value}" })
    }

    @Test
    fun `1 行に印が複数あっても、印の値は印の数だけ文に出てこなければならない`() {
        // #1211 のレビュー: 印が 3 つの行で、MachineState が 6 つに増えて印だけ直すと、同じ行の「6 パッケージ」に当たって通っていた
        val line = "・`MachineState` は 4 つ。<br>・冷えた起動の理由は 14 種。<br>・`kibi:*` は 6 パッケージ。<br>・#1029 の節"
        fun marksOf(vararg kv: Pair<String, String>) = kv.map { (k, v) -> Mark(k, v, "doc.md:1", line) }
        assertEquals(emptyList<String>(), lineMissing(marksOf("machine-states" to "4", "cold-boot-causes" to "14", "kibi-wit-packages" to "6")))
        assertEquals(1, lineMissing(marksOf("machine-states" to "6", "cold-boot-causes" to "14", "kibi-wit-packages" to "6")).size)
        assertEquals(1, lineMissing(marksOf("machine-states" to "4", "cold-boot-causes" to "6", "kibi-wit-packages" to "6")).size)
        // Issue の番号（`#1029`）は数として数えない
        assertEquals(1, lineMissing(marksOf("machine-states" to "1029")).size)
    }

    /**
     * 1 行の印（[marks] は同じ行のもの）のうち、値が文に足りないものの説明。
     * 同じ値の印が n 個あれば、文にもその値が n 回以上出てくることを求める（1 行に印が複数あるとき、別の印の数に当たって通らないように）。
     * 名前の並びの印は名前ごとに数え、数の印とは別に数える（名前と数は重ならない）。
     */
    private fun lineMissing(marks: List<Mark>): List<String> {
        val text = marks.first().text
        val needed = marks.flatMap { m -> values(m).map { it to m } }.groupBy({ it.first }, { it.second })
        return needed.mapNotNull { (value, owners) ->
            // `#` の後の数（Issue の番号）、語や版の一部は数えない
            val count = Regex("""(?<![\w.#])${Regex.escape(value)}(?![\w])""").findAll(text).count()
            if (count >= owners.size) {
                null
            } else {
                "${owners.first().place} の文に値 $value が ${owners.size} 回要る（${owners.joinToString { it.key }}）が $count 回しかない: ${text.trim()}"
            }
        }
    }
}
