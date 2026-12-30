package pro.ikili.kibicomputers.core.wasi.kibi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.io.File

/**
 * `core/src/main/wit/` の WIT を、wasm-tools（`wasm-tools component wit`。[WitTool]）で解析・解決できること（#75。ADR 0073・0075）。
 *
 * パッケージのディレクトリごとに、ほかの `kibi:*` のパッケージと、テストのリソースの `wit-stubs/`（`wasi:*` の最小のスタブ）を
 * `deps/` に置いて動かす（wit-parser の `deps/` の規則）。これで、予約語の識別子などの書き方の誤りと、
 * `use kibi:kernel/types@0.1.0.{error-code}` のようなパッケージをまたぐ参照の誤りを拾う。
 * `component wit` はパッケージの全 interface・全 world を解析するので、world ごとに分けない。
 *
 * p3 の動かしていない下書き（`src/main/wit-draft/p3/`。#1328。ADR 1328）は公開しないので、`src/main/wit` は p3 のスタブなしで解析し、
 * 下書きは同じパッケージに重ねて、p3 のスタブを足して解析する。
 *
 * 凍結の前の改訂の案（`src/main/wit-draft/v0.1/`。#1276。ADR 1276）も、案どうしだけを `deps/` に置いて解析する（同じ名前のパッケージが
 * 2 組にならないように、`src/main/wit` とは混ぜない）。案は #1335 が消すので、ディレクトリがなければ案の検査は何もしない。
 */
class KibiWitParseTest {
    private val root = File("src/main/wit")

    private val draftRoot = File("src/main/wit-draft/v0.1")

    private val p3Root = File("src/main/wit-draft/p3")

    /** [dir]（既定は `src/main/wit/`）のパッケージのディレクトリ（後から足すパッケージも対象になる） */
    private fun packages(dir: File = root): List<File> =
        dir.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }.also { assertTrue(it.isNotEmpty(), "WIT のパッケージがない: $dir") }

    /** [dir] の中の `.wit` を、[prefix] の下の相対パス → 中身にする */
    private fun witFiles(dir: File, prefix: String): Map<String, ByteArray> =
        dir.walkTopDown().filter { it.isFile && it.extension == "wit" }
            .associate { "$prefix/${it.relativeTo(dir).invariantSeparatorsPath}" to it.readBytes() }

    /** テストのリソースの `wit-stubs/` の各パッケージ。[p3] でなければ、`wasi:*` の 0.3 のものを除く */
    private fun stubs(p3: Boolean = false): List<File> {
        val url = checkNotNull(javaClass.getResource("/wit-stubs")) { "wit-stubs がテストのリソースにない" }
        val (async, others) = File(url.toURI()).listFiles { f -> f.isDirectory }.orEmpty().partition { it.name == "wasi-filesystem-0.3.0" }
        assertEquals(1, async.size, "p3 のスタブがない（名前が変わった）")
        return if (p3) others + async else others
    }

    /** パッケージ [target]（`work/<名前>/` に置く）を、ほかのパッケージとスタブを `deps/` に置いて解析する */
    private fun parse(target: String, files: Map<String, ByteArray>, others: List<File>, stubs: List<File> = stubs()): WitTool.Result {
        val all = HashMap(files)
        for (o in others) all += witFiles(o, "$target/deps/${o.name}")
        for (s in stubs) all += witFiles(s, "$target/deps/${s.name}")
        return WitTool.run(listOf("component", "wit", "${WitTool.WORK}/$target"), all)
    }

    @TestFactory
    fun `src_main_witのパッケージはすべて、p3のスタブなしにwasm-toolsで解析できる`(): List<DynamicTest> = parseTests(packages())

    @TestFactory
    fun `p3の下書きは、src_main_witの同じパッケージに重ねて解析できる`(): List<DynamicTest> = packages(p3Root).map { draft ->
        DynamicTest.dynamicTest(draft.name) {
            val base = File(root, draft.name)
            assertTrue(base.isDirectory, "重ねる先がない: $base")
            val own = witFiles(base, draft.name)
            val added = witFiles(draft, draft.name)
            assertEquals(emptySet<String>(), own.keys intersect added.keys, "本体のファイルと名前が重なる")
            val r = parse(draft.name, own + added, packages() - base, stubs(p3 = true))
            assertEquals(0, r.exitCode, "wasm-tools component wit $draft が失敗した:\n${r.stderr}${r.stdout}")
            assertTrue("world imports-p3" in r.stdout, r.stdout)
        }
    }

    @TestFactory
    fun `改訂の案のパッケージはすべて、案どうしだけで、p3のスタブなしに解析できる`(): List<DynamicTest> {
        if (!draftRoot.isDirectory) return emptyList()
        return parseTests(packages(draftRoot))
    }

    /** [pkgs] の1つずつを、残りの [pkgs] とスタブ（p3 のものを除く）を `deps/` に置いて解析するテスト */
    private fun parseTests(pkgs: List<File>): List<DynamicTest> = pkgs.map { pkg ->
        DynamicTest.dynamicTest(pkg.name) {
            val r = parse(pkg.name, witFiles(pkg, pkg.name), pkgs - pkg)
            assertEquals(0, r.exitCode, "wasm-tools component wit $pkg が失敗した:\n${r.stderr}${r.stdout}")
            // 解決した結果（WIT のテキスト）にパッケージ名が出る
            assertTrue("package kibi:" in r.stdout, r.stdout)
        }
    }

    @Test
    fun `予約語を引数名にしたWITは失敗する`() {
        // #75 のプランの第3版にあった誤り（from は WIT のキーワード）を、このテストが本当に拾えることの確認
        val wit = """
            package kibi:probe@0.1.0;

            interface fd {
                use kibi:kernel/types@0.1.0.{error-code};

                dup-to: func(from: u32, to: u32) -> result<_, error-code>;
            }
        """.trimIndent()
        val r = parse("kibi-probe", mapOf("kibi-probe/fd.wit" to wit.toByteArray()), packages())
        assertNotEquals(0, r.exitCode, "予約語の引数名が通ってしまった: ${r.stdout}")
        // 同じ WIT で引数名を逃がせば通る（失敗の理由が予約語であることの確認）
        val ok = parse("kibi-probe", mapOf("kibi-probe/fd.wit" to wit.replace("(from:", "(%from:").toByteArray()), packages())
        assertEquals(0, ok.exitCode, "%from でも失敗した:\n${ok.stderr}")
    }

    @Test
    fun `存在しないパッケージの型を参照したWITは失敗する`() {
        val wit = """
            package kibi:probe@0.1.0;

            interface x {
                use kibi:kernel/types@0.1.0.{no-such-type};
            }
        """.trimIndent()
        val r = parse("kibi-probe", mapOf("kibi-probe/x.wit" to wit.toByteArray()), packages())
        assertNotEquals(0, r.exitCode, "存在しない型の参照が通ってしまった: ${r.stdout}")
    }
}
