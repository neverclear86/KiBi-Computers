package pro.ikili.kibicomputers.core.wasi.p1

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.testing.KnownDifferences
import java.nio.file.Path

/** wasi-testsuite の p1 のうち AssemblyScript と C（[WasiTestsuite]）と、動かし方そのものの確かめ */
class WasiTestsuiteTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `AssemblyScriptのテストは、既知の差のほかは全部通る`() = WasiTestsuite.check(
        "assemblyscript",
        count = 12,
        temp,
        KnownDifferences {
            // 数の比べで落ちる（場所はテストのソース `src_input.ts` の行と列）。その後の値の比べは動かないので、値は WasiP1BasicTest が守る
            differAt(
                "環境変数に PWD を必ず足す（ADR 0332）", null,
                mapOf(
                    "assemblyscript/environ_get-multiple-variables" to "src_input.ts(18:1)",
                    "assemblyscript/environ_sizes_get-multiple-variables" to "src_input.ts(12:1)",
                    "assemblyscript/environ_sizes_get-no-variables" to "src_input.ts(12:1)",
                ),
            )
        },
    )

    @Test
    fun `Cのテストは、既知の差のほかは全部通る`() = WasiTestsuite.check(
        "c",
        count = 14,
        temp,
        KnownDifferences {
            differAt(
                "ソケットがなく、sock_* は NOSYS", 76,
                mapOf(
                    "c/sock_shutdown-invalid_fd" to "sock_shutdown-invalid_fd.c: main: 10)",
                    "c/sock_shutdown-not_sock" to "sock_shutdown-not_sock.c: main: 9)",
                ),
            )
        },
    )

    @Test
    fun `期待する終了コードか標準出力が違えば、失敗として出る`() {
        val cases = WasiTestsuite.cases("assemblyscript").associateBy { it.name }
        val exit = cases.getValue("assemblyscript/proc_exit-failure")
        assertEquals(33, exit.exitCode)
        assertNull(WasiTestsuite.run(exit, temp.resolve("exit")))
        val wrongExit = WasiTestsuite.run(exit.copy(exitCode = 0), temp.resolve("wrong-exit"))
        assertTrue(wrongExit!!.contains("終了コードが 33（期待 0）"), wrongExit)

        val hello = cases.getValue("assemblyscript/fd_write-to-stdout")
        assertEquals("hello", hello.stdout)
        assertNull(WasiTestsuite.run(hello, temp.resolve("hello")))
        val wrongOutput = WasiTestsuite.run(hello.copy(stdout = "hell"), temp.resolve("wrong-output"))
        assertTrue(wrongOutput!!.contains("標準出力が「hello」（期待「hell」）"), wrongOutput)
    }

    @Test
    fun `JSONの指定を読み、知らないキーは落とす`() {
        val wasm = Path.of("d/x.wasm")
        assertEquals(WasiTestCase("c/x", wasm), WasiTestsuite.parse("c/x", wasm, "{}"))
        assertEquals(
            WasiTestCase("c/x", wasm, listOf("a", "b \"c\""), mapOf("K" to "v\n"), Path.of("d/fs"), 3, "out"),
            WasiTestsuite.parse("c/x", wasm, """{"args": ["a", "b \"c\""], "env": {"K": "v\n"}, "root": "fs", "exit_code": 3, "stdout": "out"}"""),
        )
        val e = assertThrows<IllegalArgumentException> { WasiTestsuite.parse("c/x", wasm, """{"stderr": "x"}""") }
        assertTrue(e.message!!.contains("stderr"), e.message)
    }
}
