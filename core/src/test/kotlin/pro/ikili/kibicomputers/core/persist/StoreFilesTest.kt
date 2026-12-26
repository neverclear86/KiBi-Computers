package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * 置き場のファイルを変える呼び出しは、口（[StoreChangeHook]）を通る [StoreFiles] だけに置く（#1283）。
 * [StoreFiles] の中で口を呼び忘れていないかは、`SaveCrashEnumerationTest` が写しの差で確かめる
 */
class StoreFilesTest {
    private val sources = File("src/main/kotlin/pro/ikili/kibicomputers/core/persist")

    private val changing = Regex(
        """\bFiles\s*\.\s*(create|delete|move|copy|write|set|newOutputStream|newBufferedWriter|newByteChannel)\w*|""" +
            """\bFileChannel\s*\.\s*open|\b(FileOutputStream|FileWriter|RandomAccessFile|PrintWriter)\b|\.toFile\(\)|""" +
            """\bimport\s+(kotlin\.io\.path|java\.nio\.file\.Files\.|java\.io\.File\b)""",
    )

    private fun changes(text: String): List<String> = text.lines().filter { changing.containsMatchIn(it) }.map { it.trim() }

    @Test
    fun `置き場のファイルを変える呼び出しは、StoreFilesの外にない`() {
        val files = sources.walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue(files.size > 20, "ソースが見つからない: ${files.size}")
        val (inside, outside) = files.partition { it.name == "StoreFiles.kt" }
        assertTrue(changes(inside.single().readText()).size >= 6, "StoreFiles の呼び出しが見つからない")
        assertEquals(emptyMap<String, List<String>>(), outside.associate { it.name to changes(it.readText()) }.filterValues { it.isNotEmpty() })
    }

    @Test
    fun `わざと直に変える呼び出しを足すと、検査が見つける`() {
        val bad = """
            import kotlin.io.path.deleteIfExists
            Files.deleteIfExists(path)
            Files.createTempFile(dir, "a", ".tmp")
            Files.setLastModifiedTime(path, time)
            FileChannel.open(path, WRITE)
            FileOutputStream(file)
            path.toFile().delete()
        """.trimIndent()
        assertEquals(bad.lines(), changes(bad))
        val good = """
            import java.nio.file.Files
            Files.readAllBytes(path)
            Files.newDirectoryStream(dir)
            StoreFiles.deleteIfExists(path, hook)
        """.trimIndent()
        assertEquals(emptyList<String>(), changes(good))
    }
}
