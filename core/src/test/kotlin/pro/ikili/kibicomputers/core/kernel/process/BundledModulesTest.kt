package pro.ikili.kibicomputers.core.kernel.process

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.persist.ModuleStore
import java.util.zip.ZipInputStream

/** 同梱の WASM の一覧（#1267）: ビルドが作った一覧が、同梱のイメージと lua.wasm の中の WASM の全部と過不足なく一致する */
class BundledModulesTest {
    private fun resource(path: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream(path)) { "$path がリソースにない" }.use { it.readBytes() }

    private fun isWasm(bytes: ByteArray): Boolean = bytes.size >= 4 && bytes.copyOf(4).contentEquals(byteArrayOf(0, 0x61, 0x73, 0x6d))

    private fun hex(bytes: ByteArray): String = ModuleStore.hex(ModuleStore.sha256(bytes))

    @Test
    fun `一覧は同梱のWASMの全部と一致する`() {
        val expected = HashMap<String, String>()
        for (image in listOf("os", "testboot")) {
            ZipInputStream(resource("${ImageFileSystem.RESOURCE_DIR}/$image.zip").inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val bytes = zip.readBytes()
                    if (isWasm(bytes)) expected[hex(bytes)] = "$image:${entry.name}"
                }
            }
        }
        val lua = hex(resource("/kibicomputers/wasm/lua.wasm"))
        expected[lua] = "lua.wasm"
        assertTrue(expected.values.any { it.endsWith("bin/sh") } && expected.values.any { it.endsWith("sbin/init") }, "${expected.values}")
        assertEquals(expected.keys.toSortedSet(), BundledModules.hashes.toSortedSet())
        assertTrue(BundledModules.contains(lua))
        assertFalse(BundledModules.contains(hex(byteArrayOf(1))))
    }
}
