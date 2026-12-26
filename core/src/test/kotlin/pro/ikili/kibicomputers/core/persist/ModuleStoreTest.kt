package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** モジュールの置き場（#82）: 書く・あるか・確かめて返す・作るときの種 */
class ModuleStoreTest {
    @TempDir
    lateinit var dir: Path

    private val bytes = "module-bytes".toByteArray()
    private val hash = ModuleStore.sha256(bytes)

    @Test
    fun `書いたものはあり、ファイルに元のバイト列が入る`() {
        val root = dir.resolve("modules")
        val store = FileModuleStore(root)
        assertNull(store.get(hash))
        assertEquals(0, store.sizeOf(ModuleStore.hex(hash)))
        assertEquals(ModulePut.ADDED, store.put(hash, bytes))
        assertEquals(bytes.size.toLong(), store.sizeOf(ModuleStore.hex(hash)))
        assertArrayEquals(bytes, Files.readAllBytes(root.resolve(ModuleStore.hex(hash) + ".wasm")))
        assertArrayEquals(bytes, store.get(hash))
        // 2回目は書かない（集合を引くだけ）
        assertEquals(ModulePut.PRESENT, store.put(hash, bytes))
        assertEquals(listOf(ModuleStore.hex(hash) + ".wasm"), Files.list(root).use { s -> s.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun `ハッシュの違うバイト列は書かない`() {
        val store = FileModuleStore(dir)
        assertThrows<IllegalArgumentException> { store.put(hash, "other".toByteArray()) }
        assertNull(store.get(hash))
    }

    @Test
    fun `新しく置いたものを消すと、次に置いたときも新しく置いたことになる`() {
        val store = FileModuleStore(dir)
        val file = dir.resolve(ModuleStore.hex(hash) + ".wasm")
        store.put(hash, bytes)
        assertTrue(store.remove(ModuleStore.hex(hash)))
        assertFalse(Files.exists(file))
        assertNull(store.get(hash))
        assertEquals(ModulePut.ADDED, store.put(hash, bytes))
        assertArrayEquals(bytes, Files.readAllBytes(file))
    }

    @Test
    fun `開いたときにあったものは、書き直しても新しく置いたことにしない`() {
        // 前のサーバーの世代が指しているかもしれないので、世代の台帳（SaveLedger）に消させない（消すのは掃除だけ）
        val file = dir.resolve(ModuleStore.hex(hash) + ".wasm")
        Files.write(file, "tampered".toByteArray())
        assertEquals(ModulePut.PRESENT, FileModuleStore(dir).put(hash, bytes), "壊れていた")
        assertEquals(ModulePut.PRESENT, FileModuleStore(dir).put(hash, bytes), "そのまま使える")
        val opened = FileModuleStore(dir)
        Files.delete(file)
        assertEquals(ModulePut.PRESENT, opened.put(hash, bytes), "開いた後に外から消された")
        // 掃除が、どの世代も指していないと確かめて消したものは別
        Files.setLastModifiedTime(file, FileTime.fromMillis(1000))
        val swept = FileModuleStore(dir)
        assertEquals(bytes.size.toLong(), swept.deleteIfUnused(ModuleStore.hex(hash)))
        assertEquals(ModulePut.ADDED, swept.put(hash, bytes))
    }

    @Test
    fun `作るときにあったファイルは、getで中身を確かめる`() {
        FileModuleStore(dir).put(hash, bytes)
        Files.writeString(dir.resolve("not-a-hash.wasm"), "x")
        val other = ModuleStore.sha256("broken".toByteArray())
        Files.write(dir.resolve(ModuleStore.hex(other) + ".wasm"), "tampered".toByteArray())

        val store = FileModuleStore(dir)
        assertEquals(setOf(ModuleStore.hex(hash), ModuleStore.hex(other)), store.sweepCandidates().toSet(), "ファイル名が種になる")
        assertArrayEquals(bytes, store.get(hash))
        assertNull(store.get(other), "中身が合わなければ null")
    }

    @Test
    fun `既にあるファイルの中身が合わなければ書き直す`() {
        Files.write(dir.resolve(ModuleStore.hex(hash) + ".wasm"), "tampered".toByteArray())
        val same = FileModuleStore(dir)
        assertEquals(ModulePut.PRESENT, same.put(hash, bytes), "種だけのハッシュは put で中身を確かめる")
        assertArrayEquals(bytes, Files.readAllBytes(dir.resolve(ModuleStore.hex(hash) + ".wasm")))
        assertArrayEquals(bytes, same.get(hash))
    }

    @Test
    fun `ファイルが消えていればgetはnullで、次のputで書き直す`() {
        val store = FileModuleStore(dir)
        store.put(hash, bytes)
        Files.delete(dir.resolve(ModuleStore.hex(hash) + ".wasm"))
        assertNull(store.get(hash))
        assertEquals(ModulePut.ADDED, store.put(hash, bytes))
        assertArrayEquals(bytes, store.get(hash))
    }

    /** 割り込みの印を立てて [FileModuleStore.put] を呼び、書けて、印が残ることを確かめる */
    private fun assertPutsWhileInterrupted(store: FileModuleStore) {
        Thread.currentThread().interrupt()
        try {
            assertNotEquals(ModulePut.FAILED, store.put(hash, bytes))
            assertTrue(Thread.currentThread().isInterrupted, "割り込みの印を残す")
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `呼ぶスレッドが割り込まれていても書き切り、割り込みの印は残す`() {
        assertPutsWhileInterrupted(FileModuleStore(dir))
        val file = dir.resolve(ModuleStore.hex(hash) + ".wasm")
        assertArrayEquals(bytes, Files.readAllBytes(file))
        // 既にあるファイルの中身を確かめる道も同じ
        val reopened = FileModuleStore(dir)
        assertPutsWhileInterrupted(reopened)
        assertArrayEquals(bytes, reopened.get(hash))
        assertEquals(listOf(file.fileName.toString()), Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList() }, "一時ファイルを残さない")
    }

    @Test
    fun `NONEは何も書かず、すべてない`() {
        assertEquals(ModulePut.FAILED, ModuleStore.NONE.put(hash, bytes))
        assertNull(ModuleStore.NONE.get(hash))
    }
}
