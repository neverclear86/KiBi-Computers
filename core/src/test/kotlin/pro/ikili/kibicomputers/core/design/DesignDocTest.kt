package pro.ikili.kibicomputers.core.design

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.MachineState
import pro.ikili.kibicomputers.core.kernel.event.EventLimits
import pro.ikili.kibicomputers.core.kernel.process.DEFAULT_HANDLE_LIMIT
import pro.ikili.kibicomputers.core.kernel.tty.Tty
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.persist.ColdBootCause
import java.io.File
import java.util.zip.ZipInputStream

/**
 * 基本 OS の設計書（`docs/design/stage1-basic-os.md`。#1181）に書いた数と名前が、コードとずれていないこと（`SyscallDocTest` と同じ考え）。
 *
 * 設計書の守りたい行の末尾に `<!-- check: <名前>=<値> -->` の印を付ける。値は数か、名前の並び（`,` 区切り。`-names` で終わる印。順序は問わない）。
 * - 印の名前は [actual] の名前とちょうど一致する（コード側にある値は、設計書のどこかに印がある。設計書の印は、どれもコードに対応がある）
 * - 印の値は、コードの定数・列挙・ファイルから数えた値と一致する（名前の並びは、同じ名前の印を何行かに分けて書いてよい。合わせてコードの集合とちょうど一致し、重複しない）
 * - 印の値は、その行の文にも出てくる（印だけ書き換えて、文の数を放っておくことはできない）
 */
class DesignDocTest {
    private val doc = File("../docs/design/stage1-basic-os.md")

    private class Mark(val key: String, val value: String, val lineNumber: Int, val text: String)

    private val markPattern = Regex("""<!-- check: ([a-z0-9-]+)=(\S+) -->""")

    private fun marks(): List<Mark> {
        assertTrue(doc.isFile, "設計書がない: ${doc.path}")
        val out = ArrayList<Mark>()
        doc.readLines().forEachIndexed { i, line ->
            val found = markPattern.findAll(line).toList()
            if (found.isEmpty()) return@forEachIndexed
            // 印を除いた文。数の「4,096」は「4096」と同じに見る
            val text = markPattern.replace(line, "").replace(",", "")
            for (m in found) out += Mark(m.groupValues[1], m.groupValues[2], i + 1, text)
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
        return mapOf(
            "machine-states" to n(MachineState.entries.size),
            "machine-state-names" to MachineState.entries.map { it.name }.toSet(),
            "cold-boot-causes" to n(ColdBootCause.entries.size),
            "kibi-wit-packages" to n(packages.map { it.first }.toSet().size),
            "kibi-wit-package-names" to packages.map { it.first }.toSet(),
            "kibi-wit-version" to packages.map { it.second }.toSet(),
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
            assertEquals(actual.getValue(mark.key), values(mark), "${doc.name}:${mark.lineNumber} の ${mark.key}")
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
            assertEquals(actual.getValue(key), listed.toSet(), "${doc.name} の $key（行 ${group.map { it.lineNumber }}）")
        }
    }

    @Test
    fun `設計書の印の値は、その行の文にも出てくる`() {
        for (mark in marks()) {
            for (value in values(mark)) {
                val found = Regex("""(?<![\w.])${Regex.escape(value)}(?![\w])""").containsMatchIn(mark.text)
                assertTrue(found, "${doc.name}:${mark.lineNumber} の文に ${mark.key} の値 $value がない: ${mark.text.trim()}")
            }
        }
    }
}
