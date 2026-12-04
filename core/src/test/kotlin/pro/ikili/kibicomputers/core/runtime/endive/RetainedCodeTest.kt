package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.SharedPrograms
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.ProgramCache
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.runtime.component.WasmBinaryHeader
import pro.ikili.kibicomputers.core.runtime.component.WasmBinaryKind
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentHost
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentProgram
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import java.util.concurrent.Executor
import java.util.zip.ZipInputStream

/**
 * インタプリタで動く関数が持ち続ける命令の列を、`ProgramCache` の重さ（`Program.cacheWeight`）に入れる（#1129。[RetainedCode]）。
 * どれも構造から数えた値で比べ、ヒープや時間は測らない。
 */
class RetainedCodeTest {
    /**
     * SIMD を使う関数 `s`（インタプリタで動く）と、コンパイルする関数 `c` を持つモジュール。`s` には、i32 のローカルを [locals] 個、
     * `(drop (i32.const 1))` を [drops] 組、行き先が [targets] 個（と既定）の `br_table` を置く。`c` には `(drop (i32.const 1))` を [compiledDrops] 組
     */
    private fun simdModule(drops: Int = 0, locals: Int = 0, targets: Int = 1, compiledDrops: Int = 0): ByteArray {
        val i32Locals = if (locals == 0) "" else "(local ${"i32 ".repeat(locals)})"
        return WitTool.wat(
            """
            (module
              (func (export "s") (result i32) (local v128) $i32Locals
                (block (br_table ${"0 ".repeat(targets)}0 (i32.const 0)))
                ${"(drop (i32.const 1)) ".repeat(drops)}
                (i32.const 7))
              (func (export "c") (result i32)
                ${"(drop (i32.const 1)) ".repeat(compiledDrops)}
                (i32.const 8)))
            """.trimIndent(),
        )
    }

    private fun retained(bytes: ByteArray): Long = EndiveRuntime().load(bytes).retainedCodeBytes

    private companion object {
        /** `(drop (i32.const 1))` 1 組の重さ。命令 2 つと即値 2 つ（Endive は `drop` にも型の枠の即値を 1 つ持たせる。ADR 0048） */
        const val DROP_PAIR: Long = 2 * (RetainedCode.BYTES_PER_INSTRUCTION + RetainedCode.BYTES_PER_OPERAND)
    }

    @Test
    fun `全部コンパイルしたモジュールは、残る本体がなく重さはバイト数のまま`() {
        val bytes = WitTool.wat("(module (func (export \"f\") (result i32) (drop (i32.const 1)) (i32.const 2)))")
        val module = EndiveRuntime().load(bytes)
        assertTrue(isCompiled(module))
        assertEquals(0L, module.retainedCodeBytes)
        assertEquals(bytes.size.toLong(), Program.load(EndiveRuntime(), bytes).cacheWeight)
    }

    @Test
    fun `SIMDを使う関数の本体を、命令・即値・行き先・ローカルの数で数える`() {
        val base = simdModule()
        val module = EndiveRuntime().load(base)
        assertTrue(isCompiled(module))
        assertEquals(setOf(0), interpretedFunctions(module))
        val weight = module.retainedCodeBytes
        assertTrue(weight >= RetainedCode.BYTES_PER_BODY + RetainedCode.BYTES_PER_LOCAL + 5 * RetainedCode.BYTES_PER_INSTRUCTION, "$weight")
        // 命令（drop と i32.const）と即値
        assertEquals(weight + 1000 * DROP_PAIR, retained(simdModule(drops = 1000)))
        // ローカル
        assertEquals(weight + 100 * RetainedCode.BYTES_PER_LOCAL, retained(simdModule(locals = 100)))
        // br_table の行き先（命令は 1 つのまま。即値に行き先を持つかは Endive 次第なので、その分は幅で見る）
        val manyTargets = retained(simdModule(targets = 1001)) - weight
        assertTrue(manyTargets >= 1000 * RetainedCode.BYTES_PER_LABEL, "$manyTargets")
        assertTrue(manyTargets <= 1000 * (RetainedCode.BYTES_PER_LABEL + RetainedCode.BYTES_PER_OPERAND), "$manyTargets")
        // コンパイルした関数の本体は手放すので、数えない
        assertEquals(weight, retained(simdModule(compiledDrops = 1000)))
    }

    @Test
    fun `インタプリタの関数を持つプログラムの重さは、バイト数に残る本体の見積もりを足したもの`() {
        val bytes = simdModule(drops = 1000)
        val plain = Program.load(EndiveRuntime(), bytes)
        assertEquals(bytes.size + plain.module.retainedCodeBytes, plain.cacheWeight)
        // 燃料の計測コードを挿入して読み込むときも、元のバイト数に足す（元のバイト数の部分は今までどおり挿入の前のもの）
        val metered = Program.loadMetered(EndiveRuntime(), bytes, null, emptySet())
        assertTrue(metered.module.retainedCodeBytes > plain.module.retainedCodeBytes)
        assertEquals(bytes.size + metered.module.retainedCodeBytes, metered.cacheWeight)
        // 残る命令の列は、入力のバイト数よりずっと重い（4 バイトほどの入力の組が、[DROP_PAIR] バイト残る）
        assertTrue(plain.cacheWeight > 20L * bytes.size, "${plain.cacheWeight} / ${bytes.size}")
    }

    @Test
    fun `モジュール全体をインタプリタで動かすときは、全部の関数の本体を数える`() {
        // 関数の型に v128 があると、モジュール全体をインタプリタで動かす
        fun whole(drops: Int) = WitTool.wat(
            """
            (module
              (func ${'$'}takes (param v128) (result i32) (i32.const 1))
              (func (export "c") (result i32)
                ${"(drop (i32.const 1)) ".repeat(drops)}
                (i32.const 8)))
            """.trimIndent(),
        )
        val module = EndiveRuntime().load(whole(0))
        assertFalse(isCompiled(module))
        assertEquals(module.retainedCodeBytes + 1000 * DROP_PAIR, retained(whole(1000)))
    }

    @Test
    fun `インタプリタの関数がreturn_call_indirectを持つと、Endiveが残すコンパイルした関数の本体も数える`() {
        // Endive は、インタプリタで動く関数に return_call_indirect があると、全部の関数の本体を残す。
        // インタプリタに回した関数の数から数えると、この分を取りこぼす
        fun tail(drops: Int) = WitTool.wat(
            """
            (module
              (type ${'$'}t (func (result i32)))
              (table 1 funcref)
              (elem (i32.const 0) func ${'$'}c)
              (func (export "s") (result i32) (local v128)
                (return_call_indirect (type ${'$'}t) (i32.const 0)))
              (func ${'$'}c (export "c") (result i32)
                ${"(drop (i32.const 1)) ".repeat(drops)}
                (i32.const 8)))
            """.trimIndent(),
        )
        val module = EndiveRuntime().load(tail(0))
        assertTrue(isCompiled(module))
        assertEquals(setOf(0), interpretedFunctions(module))
        assertEquals(module.retainedCodeBytes + 1000 * DROP_PAIR, retained(tail(1000)))
    }

    @Test
    fun `ProgramCacheは、バイト数では収まってもインタプリタの命令の列が重いものを強い参照で持たない`() {
        val bytes = simdModule(drops = 1000)
        val program = Program.load(EndiveRuntime(), bytes)
        val direct = Executor { it.run() }
        // バイト数だけなら 10 個収まる上限
        val cache = ProgramCache(100, bytes.size * 10L, direct)
        (1..2).forEach { n -> cache.load(1, "simd-$n".toByteArray(), false, emptySet()) { program }.get() }
        // 1 つで上限を超えるものは、最新の 1 つでも強い参照で持たない（#1164。使っている間はサーバー全体の勘定に数える）
        assertEquals(0, cache.retainedCount)
        assertEquals(program.module.retainedCodeBytes, program.retainedCodeBytes)
    }

    @Test
    fun `ProgramCacheは、持たない重いものが来ても、表に入っているほかのものを追い出さない`() {
        val heavyBytes = simdModule(drops = 1000)
        val heavy = Program.load(EndiveRuntime(), heavyBytes)
        val light = Program.load(EndiveRuntime(), simdModule())
        val direct = Executor { it.run() }
        val cache = ProgramCache(100, heavyBytes.size * 10L, direct)
        assertTrue(light.cacheWeight < heavyBytes.size * 10L && heavy.cacheWeight > heavyBytes.size * 10L, "${light.cacheWeight} ${heavy.cacheWeight}")
        cache.load(1, "light".toByteArray(), false, emptySet()) { light }.get()
        assertEquals(1, cache.retainedCount)
        // 重いものは弱い参照の表にだけ入り、軽いものは強い参照のまま残る
        cache.load(1, "heavy".toByteArray(), false, emptySet()) { heavy }.get()
        assertEquals(1, cache.retainedCount)
        val reloaded = cache.load(1, "light".toByteArray(), false, emptySet()) { error("読み込み直した") }.get()
        assertTrue(reloaded === light)
        // 重いものを使っている間に弱い参照で当たって、もう一度持とうとしても、同じ
        cache.load(1, "heavy".toByteArray(), false, emptySet()) { error("読み込み直した") }.get()
        assertEquals(1, cache.retainedCount)
    }

    @Test
    fun `コンポーネントの重さに、中のcoreモジュールに残る本体を足す`() {
        val text = """
            (component
              (core module
                (func (export "s") (result i32) (local v128)
                  ${"(drop (i32.const 1)) ".repeat(1000)}
                  (i32.const 7)))
              (core instance (instantiate 0)))
        """.trimIndent()
        val p = ComponentProgram.load(EndiveRuntime(), WitTool.wat(text), ComponentHost.NONE, metered = true)
        val retained = p.plan.modules.sumOf { it.retainedCodeBytes }
        assertTrue(retained >= 1000 * DROP_PAIR, "$retained")
        // サーバー全体の勘定に数える値（#1164）は、中の core モジュールの合計
        assertEquals(retained, p.retainedCodeBytes)
        assertEquals(retained, Program.component(p).retainedCodeBytes)
        // 残りは、ランタイムに渡したバイト数（正）
        val bytes = p.cacheWeight - ComponentProgram.weightOf(retained, p.plan)
        assertTrue(bytes > 0 && bytes < retained, "${p.cacheWeight} $retained")
    }

    @Test
    fun `exec と同じ読み込みのlua_wasmは全部コンパイルし、重さはバイト数のまま`() {
        val lua = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")) { "lua.wasm がない" }.use { it.readBytes() }
        val program = SharedPrograms.loadMetered(lua, WasiP1.WAIT_IMPORTS)
        assertEquals(0L, program.module.retainedCodeBytes)
        assertEquals(0L, program.retainedCodeBytes, "lua.wasm はサーバー全体の勘定（#1164）に触らない")
        assertEquals(lua.size.toLong(), program.cacheWeight)
    }

    @Test
    fun `標準OSのコマンドは全部コンパイルし、重さはバイト数のまま`() {
        val zip = requireNotNull(javaClass.getResourceAsStream("${ImageFileSystem.RESOURCE_DIR}/os.zip")) { "os.zip がない" }
        val commands = LinkedHashMap<String, ByteArray>()
        ZipInputStream(zip).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val name = e.name.trimStart('/')
                if (e.isDirectory || !(name.startsWith("bin/") || name.startsWith("sbin/"))) continue
                val b = z.readBytes()
                if (WasmBinaryHeader.kindOf(b) == WasmBinaryKind.CORE_MODULE) commands[name] = b
            }
        }
        assertTrue("bin/sh" in commands, "${commands.keys}")
        for ((name, b) in commands) {
            val program = SharedPrograms.loadMetered(b, WasiP1.WAIT_IMPORTS)
            assertEquals(0L, program.module.retainedCodeBytes, name)
            assertEquals(0L, program.retainedCodeBytes, name)
            assertEquals(b.size.toLong(), program.cacheWeight, name)
        }
    }
}
