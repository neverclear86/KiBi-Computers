package pro.ikili.kibicomputers.buildlogic

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream

/** [SourceArchive.includes] の絞り込み（#1202）。アーカイブは先に置いておき、ネットワークは使わない */
class SourceArchiveTest {
    @TempDir
    lateinit var dir: Path

    /** 取得済みの [name]（中身は `top/` の下の a/1・a/2・ab/3・b/4）を置いて、[includes] で展開し、できたファイルを返す */
    private fun extract(vararg includes: String, name: String = "x.tar.gz"): Set<String> {
        val made = dir.resolve("made")
        TarArchiveOutputStream(GZIPOutputStream(Files.newOutputStream(made))).use { tar ->
            for (path in listOf("top/a/1", "top/a/2", "top/ab/3", "top/b/4")) {
                tar.putArchiveEntry(TarArchiveEntry(path).apply { size = 1 })
                tar.write(byteArrayOf(1))
                tar.closeArchiveEntry()
            }
        }
        val sha = Archives.sha256(made)
        val downloads = Files.createDirectories(dir.resolve("downloads"))
        Files.move(made, downloads.resolve("$sha-$name"))
        val out = dir.resolve("out")
        val project = ProjectBuilder.builder().withProjectDir(Files.createDirectories(dir.resolve("project")).toFile()).build()
        project.tasks.register("t", SourceArchive::class.java) {
            url.set("https://example.invalid/$name")
            sha256.set(sha)
            this.includes.set(includes.toList())
            downloadsDir.set(downloads.toFile())
            outputDir.set(out.toFile())
        }.get().extract()
        return Files.walk(out).use { s -> s.filter(Files::isRegularFile).map { out.relativize(it).toString().replace('\\', '/') }.toList().toSet() }
    }

    @Test
    fun `指定がなければ全部、あれば当たる接頭辞だけを展開する`() {
        assertEquals(setOf("a/1", "a/2", "ab/3", "b/4"), extract())
        dir.resolve("downloads").toFile().deleteRecursively()
        assertEquals(setOf("a/1", "a/2", "b/4"), extract("a/", "b/"))
    }

    @Test
    fun `当たるもののない接頭辞は失敗にする`() {
        val e = assertThrows<GradleException> { extract("a/", "none/") }
        assertTrue("none/" in e.message!! && "a/" !in e.message!!.substringBefore('（'), e.message)
    }

    @Test
    fun `tar_gz以外では使えない`() {
        assertThrows<GradleException> { extract("a/", name = "x.zip") }
    }
}
