package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.ShellFixture.put
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.DevFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.DeviceDirectory
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import java.time.Duration
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * WASM でないファイルの起こし方と、動かせない WASM の扱い（#1333。#19）: `.lua` は `/bin/lua` に渡し、バイナリは文として読まず、
 * カーネルが理由の 1 行をコンソールに書く
 */
class ScriptLaunchTest {
    private val limit = Duration.ofSeconds(180)

    private val image: ImageFileSystem by lazy { requireNotNull(ImageFileSystem.bundled("os")) { "os.zip がリソースにない" } }

    /** `/bin/sh` を [args] で動かし、コンソールの出力を返す。根は標準 OS のイメージで、`/home` に [files] を置く */
    private fun sh(files: Map<String, ByteArray>, vararg args: String, input: List<String> = emptyList()): String = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val host = ShellFixture.ConsoleHost()
            val m = h.machine(fuelPerTick = 10_000_000, host = host, memoryBytes = 16L * 1024 * 1024)
            m.vfs.mount(VfsPath.ROOT, image, readOnly = true, source = "disk:image:os")
            m.vfs.mount(VfsPath.parse("/home"), TestMemoryFileSystem(), readOnly = false, source = "test:home")
            m.vfs.mount(VfsPath.parse("/tmp"), TestMemoryFileSystem(), readOnly = false, source = "test:tmp")
            m.vfs.mount(VfsPath.parse("/dev"), DevFileSystem(m.environment.entropy, DeviceDirectory.of(m.devices)), readOnly = false, source = "dev")
            for ((name, bytes) in files) m.put("/home/$name", bytes)
            val env = mapOf("PATH" to "/bin", "HOME" to "/home")
            val options = SpawnOptions(args = listOf("sh") + args, env = env, cwd = "/home", fds = SpawnOptions.ROOT_PREOPEN)
            val pid = m.exec("/bin/sh", KernelDrivers.DEFAULT, options)
            var next = 0
            var seen = 0
            eventuallyDescribe(150_000, { "終わらない: ${host.text()}" }) {
                h.scheduler.tick()
                val text = host.text()
                if (next < input.size && text.length > seen && text.endsWith("$ ")) {
                    seen = text.length
                    m.offerConsoleInput((input[next++] + "\n").toByteArray())
                }
                Thread.sleep(1)
                m.stateOf(pid).isTerminal
            }
            repeat(5) { h.scheduler.tick() }
            assertEquals(ProcessState.EXITED, m.stateOf(pid), host.text())
            host.text()
        }
    }

    private fun script(source: String): ByteArray = source.trimIndent().plus("\n").toByteArray()

    private fun wat(source: String): ByteArray = WitTool.wat(source.replace('%', '$'))

    /** シェルが文として読めば `/tmp/created` ができる行（バイナリの中に入れる） */
    private val trap = "\n> /tmp/created\n".toByteArray()

    /** [module] の後ろに、[trap] を持つカスタムセクションを足す（モジュールの意味は変わらない） */
    private fun withTrap(module: ByteArray): ByteArray =
        module + byteArrayOf(0, (2 + trap.size).toByte(), 1, 'x'.code.toByte()) + trap

    @Test
    fun `シバンのないluaは名前だけでluaが動かし、ほかのスクリプトはshが動かす`() {
        val files = mapOf(
            "hello.lua" to script("print('lua', arg[0], ...)"),
            "shebang" to script("#!/bin/lua\nprint('shebang')"),
            "plain" to script("echo plain \$1"),
        )
        val out = sh(files, "-c", "./hello.lua a; env ./hello.lua b; echo c | xargs ./hello.lua; ./shebang; env ./plain d; ./plain e")
        assertEquals(
            "lua\t/home/hello.lua\ta\nlua\t/home/hello.lua\tb\nlua\t/home/hello.lua\tc\nshebang\nplain d\nplain e\n",
            out,
        )
    }

    @Test
    fun `対話型のshは、今のディレクトリのファイルの名前だけを打つと、試す打ち方を教える`() {
        val files = mapOf("hello.lua" to script("print('hi')"))
        val interactive = sh(files, input = listOf("hello.lua", "nothing", "exit"))
        assertTrue("sh: hello.lua: not found (try ./hello.lua)\n" in interactive, interactive)
        assertTrue("sh: nothing: not found\n" in interactive, interactive)
        assertEquals("sh: hello.lua: not found\n", sh(files, "-c", "hello.lua"))
    }

    @Test
    fun `TTYをスクリプトとして渡すと、打った行をすぐに動かす`() {
        // 打った行のこだまが「$ 」で終わらないように、プロンプトの代わりの文字は変数で書く
        val out = sh(emptyMap(), "-c", "printf '$ '; sh /dev/tty; echo end", input = listOf("p='$'; echo got \$((1+2)); printf \"\$p \"", "exit"))
        assertTrue("got 3\n" in out, out)
        assertTrue(out.endsWith("end\n"), out)
    }

    @Test
    fun `シバンの先が動かせないWASMなら、理由の行は1回だけ出る`() {
        val oldVersion = wat(
            """
            (module
              (import "kibi:process/process@0.2.0" "spawn" (func))
              (memory (export "memory") 1)
              (func (export "_start")))
            """,
        )
        val files = mapOf("ver.wasm" to oldVersion, "viaver" to script("#!/home/ver.wasm"))
        val out = sh(files, "-c", "./viaver; echo st \$?; env ./viaver; echo st \$?")
        val reason = "kibi: cannot run /home/ver.wasm: unsupported version kibi:process/process@0.2.0 " +
            "(this computer has kibi 0.1)\n"
        assertEquals(
            reason + "sh: ./viaver: /home/ver.wasm: Exec format error\nst 126\n" +
                reason + "env: ./viaver: Exec format error\nst 126\n",
            out,
        )
    }

    @Test
    fun `版の違うWASM・壊れたWASM・PNGは126で終わり、中の行を動かさない`() {
        val oldVersion = wat(
            """
            (module
              (import "kibi:process/process@0.2.0" "spawn" (func))
              (memory (export "memory") 1)
              (func (export "_start")))
            """,
        )
        val files = mapOf(
            "ver.wasm" to withTrap(oldVersion),
            "broken.wasm" to byteArrayOf(0, 'a'.code.toByte(), 's'.code.toByte(), 'm'.code.toByte(), 1, 0, 0, 0) + trap,
            "image.png" to byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10, 0, 0, 0, 13) + trap,
        )
        val out = sh(
            files,
            "-c",
            "./ver.wasm; echo st \$?; ./broken.wasm; echo st \$?; ./image.png; echo st \$?; env ./ver.wasm; echo st \$?; " +
                "sh broken.wasm; echo st \$?; . ./image.png; echo st \$?; [ -e /tmp/created ] && echo CREATED; echo end",
        )
        val version = "kibi: cannot run /home/ver.wasm: unsupported version kibi:process/process@0.2.0 " +
            "(this computer has kibi 0.1)\n"
        val refused = "sh: /home/ver.wasm: cannot run this WebAssembly program\nst 126\n"
        assertEquals(
            version + refused +
                "kibi: cannot run /home/broken.wasm: not a runnable WebAssembly program\n" +
                "sh: /home/broken.wasm: cannot run this WebAssembly program\nst 126\n" +
                "sh: /home/image.png: cannot execute binary file\nst 126\n" +
                version + refused +
                "sh: broken.wasm: cannot run this WebAssembly program\nst 126\n" +
                "sh: .: ./image.png: cannot execute binary file\nst 126\n" +
                "end\n",
            out,
        )
    }

    @Test
    fun `作り手が直せる理由は、短い英語の1行にする`() {
        fun command(vararg imports: String, body: String = ""): ByteArray =
            wat("(module ${imports.joinToString(" ")} (memory (export \"memory\") 1) (func (export \"_start\") $body))")
        val cases = listOf(
            "missing" to (command("""(import "env" "foo" (func))""") to "import env.foo is not available on this computer"),
            "global" to (command("""(import "env" "x" (global i32))""") to "import env.x is not available on this computer"),
            // 予約した名前は、燃料の挿入（fuel）と待機点への変換（async_push）が別々に断る
            "fuelname" to (command("""(import "kibi" "fuel" (func))""") to "import kibi.fuel is not available on this computer"),
            "waitname" to (command("""(import "kibi" "async_push" (func))""") to "import kibi.async_push is not available on this computer"),
            // 端末の制御の文字（ESC・BEL）は消す
            "control" to (command("""(import "env" "a\1b[31m\07b" (func))""") to "import env.a[31mb is not available on this computer"),
            "newer" to (
                command("""(import "kibi:process/process@0.1.0" "nope" (func))""") to
                    "import kibi:process/process@0.1.0#nope is not in this version of the mod (the mod may be outdated)"
                ),
            // 0.1 系は受けて、ない関数だけを、書いてある版のまま示して断る（#1328）
            "newer7" to (
                command("""(import "kibi:process/process@0.1.7" "nope" (func))""") to
                    "import kibi:process/process@0.1.7#nope is not in this version of the mod (the mod may be outdated)"
                ),
            "type" to (
                command("""(import "wasi_snapshot_preview1" "fd_write" (func))""") to
                    "import wasi_snapshot_preview1.fd_write has the wrong type"
                ),
            "gc" to (command("(type (struct))") to "WasmGC and typed function references are not supported"),
            "simd" to (
                wat(
                    """
                    (module
                      (import "wasi_snapshot_preview1" "fd_read" (func %read (param i32 i32 i32 i32) (result i32)))
                      (memory (export "memory") 1)
                      (func (export "_start") (local v128)
                        (drop (call %read (i32.const 0) (i32.const 0) (i32.const 0) (i32.const 0)))))
                    """,
                ) to "it cannot be paused while it waits (e.g. SIMD or tail calls in a function that waits for input)"
                ),
            "reactor" to (wat("(module)") to "no _start export (not a command)"),
            "p3" to (wat("""(component (import "wasi:clocks/monotonic-clock@0.3.0" (instance)))""") to "WASI 0.3 (p3) is not supported yet"),
            "p3run" to (
                wat(
                    """
                    (component
                      (core module %m (memory (export "memory") 1) (func (export "run") (result i32) i32.const 0))
                      (core instance %i (instantiate %m))
                      (func %run (result (result)) (canon lift (core func %i "run")))
                      (instance %inst (export "run" (func %run)))
                      (export "wasi:cli/run@0.3.0" (instance %inst)))
                    """,
                ) to "WASI 0.3 (p3) is not supported yet"
                ),
            // 実際の p3 の形（`async func` の型を、callback の ABI で lift する）。`wasi:*@0.3` の import はない
            "p3async" to (
                wat(
                    """
                    (component
                      (core module %m
                        (memory (export "memory") 1)
                        (func (export "run") (result i32) i32.const 0)
                        (func (export "cb") (param i32 i32 i32) (result i32) i32.const 0))
                      (core instance %i (instantiate %m))
                      (func %run async (result (result))
                        (canon lift (core func %i "run") async (callback (core func %i "cb"))))
                      (instance %inst (export "run" (func %run)))
                      (export "wasi:cli/run@0.3.0" (instance %inst)))
                    """,
                ) to "WASI 0.3 (p3) is not supported yet"
                ),
            "p3stream" to (
                wat(
                    """
                    (component
                      (core module %m (func (export "take") (param i32)))
                      (core instance %i (instantiate %m))
                      (type %s (stream u8))
                      (func %take (param "x" %s) (canon lift (core func %i "take"))))
                    """,
                ) to "WASI 0.3 (p3) is not supported yet"
                ),
            "p2func" to (
                wat("""(component (import "kibi:process/process@0.1.0" (instance (export "nope" (func)))))""") to
                    "import kibi:process/process@0.1.0#nope is not in this version of the mod (the mod may be outdated)"
                ),
            "p2func7" to (
                wat("""(component (import "kibi:process/process@0.1.7" (instance (export "nope" (func)))))""") to
                    "import kibi:process/process@0.1.7#nope is not in this version of the mod (the mod may be outdated)"
                ),
            "p2iface" to (
                wat("""(component (import "kibi:gpu/screen@0.1.3" (instance)))""") to
                    "import kibi:gpu/screen@0.1.3 is not in this version of the mod (the mod may be outdated)"
                ),
            "p2old" to (
                wat("""(component (import "kibi:gpu/screen@0.1.0" (instance)))""") to
                    "import kibi:gpu/screen@0.1.0 is not available on this computer"
                ),
            "p2ver" to (
                wat("""(component (import "kibi:process/process@0.2.0" (instance)))""") to
                    "unsupported version kibi:process/process@0.2.0 (this computer has kibi 0.1)"
                ),
        )
        val files = cases.associate { (name, case) -> name to case.first }
        val out = sh(files, "-c", cases.joinToString("; ") { (name, _) -> "./$name 2>/tmp/err" } + "; echo st \$?")
        assertEquals(cases.joinToString("") { (name, case) -> "kibi: cannot run /home/$name: ${case.second}\n" } + "st 126\n", out)
        assertFalse('\u001b' in out, out)
    }
}
