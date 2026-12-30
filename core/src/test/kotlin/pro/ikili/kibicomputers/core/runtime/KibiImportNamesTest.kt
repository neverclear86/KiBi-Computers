package pro.ikili.kibicomputers.core.runtime

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.ModuleHash
import pro.ikili.kibicomputers.core.kernel.process.ModuleSource
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.runtime.WasmBinary.Companion.I32
import pro.ikili.kibicomputers.core.runtime.WasmBinary.Companion.code
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1

/** `kibi:*` の import の版を基準の版に直す（#1328。ADR 1328） */
class KibiImportNamesTest {
    private val runtime = EndiveRuntime()

    /** [modules] の順に、関数 `f` を import するモジュール */
    private fun module(vararg modules: String): ByteArray = WasmBinary().run {
        for (m in modules) importFunc(m, "f", listOf(I32), emptyList())
        exportFunc("_start", func(emptyList(), emptyList(), code()))
        build()
    }

    private fun imported(wasm: ByteArray): List<String> = runtime.load(wasm).imports.map { it.module }

    @Test
    fun `0点1系の版だけを基準の版に直し、元の名前を引ける`() {
        val long = "kibi:a/b@0.1." + "9".repeat(300)
        val names = arrayOf("env", "kibi:a/b@0.1.1", "kibi:a/c@0.1.0", long, "wasi_snapshot_preview1", "kibi:unknown-pkg/x@0.1.12")
        val before = module(*names)
        val r = KibiImportNames.normalize(before)
        assertEquals(
            listOf("env", "kibi:a/b@0.1.0", "kibi:a/c@0.1.0", "kibi:a/b@0.1.0", "wasi_snapshot_preview1", "kibi:unknown-pkg/x@0.1.0"),
            imported(r.bytes),
        )
        assertTrue(r.bytes.size < before.size)
        // import の名前のほかは変えない（基準の版で作ったものと同じ）
        assertArrayEquals(module("env", "kibi:a/b@0.1.0", "kibi:a/c@0.1.0", "kibi:a/b@0.1.0", "wasi_snapshot_preview1", "kibi:unknown-pkg/x@0.1.0"), r.bytes)
        // 同じ名前に重なったら、先のものを残す
        assertEquals("kibi:a/b@0.1.1", r.declared.moduleOf("kibi:a/b@0.1.0", "f"))
        assertEquals("kibi:unknown-pkg/x@0.1.12", r.declared.moduleOf("kibi:unknown-pkg/x@0.1.0", "f"))
        assertEquals("kibi:a/c@0.1.0", r.declared.moduleOf("kibi:a/c@0.1.0", "f"))
        assertEquals("env", r.declared.moduleOf("env", "f"))
    }

    @Test
    fun `直すものがなければ、同じ配列を返す`() {
        val untouched = listOf(
            arrayOf(),
            arrayOf("env", "kibi:a/b@0.1.0"),
            // 受けない版は触らず、後の検査に断らせる
            arrayOf("kibi:a/b", "kibi:a/b@0.2.0", "kibi:a/b@0.2.1", "kibi:a/b@1.1.1", "kibi:a/b@0.1.1-rc", "kibi:a/b@0.1.1+b", "kibi:a/b@0.1.01", "kibi:a/b@0.1", "kibi:a@0.1.1"),
            // 予約の名前（コロンなし）・ほかの名前空間
            arrayOf("kibi", "kibix:a/b@0.1.1", "wasi:a/b@0.1.1"),
            // 長い pre-release でもスタックを使い切らない
            arrayOf("kibi:a/b@0.1.1-a" + ".a".repeat(200_000)),
        )
        for (names in untouched) {
            val wasm = module(*names)
            val r = KibiImportNames.normalize(wasm)
            assertSame(wasm, r.bytes, names.joinToString { it.take(40) })
            assertSame(DeclaredKibiImports.NONE, r.declared)
        }
    }

    @Test
    fun `壊れた入力でも例外を出さない`() {
        val wasm = module("kibi:a/b@0.1.1", "kibi:a/b@0.1.2")
        // 途中で切る: import のセクションが欠けていれば、同じ配列のまま
        for (n in 0..wasm.size) KibiImportNames.normalize(wasm.copyOf(n))
        val head = wasm.copyOf(20)
        assertSame(head, KibiImportNames.normalize(head).bytes)
        // どのバイトを壊しても、例外を出さない
        for (i in 8 until wasm.size) for (b in listOf(0x00, 0x7f, 0x80, 0xff)) KibiImportNames.normalize(wasm.copyOf().also { it[i] = b.toByte() })
        // 大きさが末尾を大きく超えるセクション
        val huge = wasm.copyOf(8) + byteArrayOf(2, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x07, 1)
        assertSame(huge, KibiImportNames.normalize(huge).bytes)
    }

    @Test
    fun `保存と置き場が使うハッシュと元のバイト列は、直す前のもの`() {
        val old = module("kibi:a/b@0.1.0")
        val new = module("kibi:a/b@0.1.1")
        for (metered in listOf(false, true)) {
            fun load(b: ByteArray) = if (metered) Program.loadMetered(runtime, b, null, WasiP1.WAIT_IMPORTS) else Program.load(runtime, b)
            val a = load(old)
            val b = load(new)
            assertEquals(listOf("kibi:a/b@0.1.0"), b.module.imports.map { it.module })
            assertArrayEquals(new, b.sourceBytes)
            assertArrayEquals(ModuleSource.sha256(new), b.moduleSource.originalHash)
            assertArrayEquals(ModuleSource.sha256(new), b.savedModule!!.sha256)
            assertNotEquals(a.moduleSource, b.moduleSource)
            assertEquals(a.moduleSource.waitImports, b.moduleSource.waitImports)
            // 読み込んだバイト列（識別子）は、基準の版で作ったものと同じ
            assertEquals(a.hash, b.hash)
            if (!metered) assertEquals(ModuleHash.of(old), b.hash)
        }
    }
}
