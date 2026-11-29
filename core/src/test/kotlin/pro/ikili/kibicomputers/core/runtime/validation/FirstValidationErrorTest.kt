package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import run.endive.wasm.InvalidException
import run.endive.wasm.MalformedException
import run.endive.wasm.Parser
import java.util.Properties
import java.util.zip.ZipInputStream
import kotlin.random.Random

/**
 * Endive の検証のなぞり（#1037。[ModulePrescan] の `checkFirstValidationError` と [FirstErrorValidator]）。
 *
 * Endive 1.2.0 は、検証の失敗（足りないオペランド・型の食い違いなど）のたびにスタックトレースつきの例外を積むので、届く場所に正しくない
 * 命令を並べたモジュールでヒープを使い切らせられる。構造の確認が、Endive と同じ手順の写しで最初の失敗を見つけて断ることと、
 * 正しいモジュールは断らないこと、ここで断るモジュールは Endive も断ることを確かめる。ヒープの量は測らない（並列の JVM で不安定になる）
 */
class FirstValidationErrorTest {
    /** `%` を `$` にして WAT を WASM にする */
    private fun wat(source: String): ByteArray = WitTool.wat(source.trimIndent().replace('%', '$'))

    private fun rejects(wasm: ByteArray): WasmLoadException {
        val e = assertThrows<WasmLoadException> { ModulePrescan.check(wasm, ModuleLimits.DEFAULT, null) }
        assertTrue(e.message!!.startsWith("WASM の検証に通らない: 関数 "), e.message)
        assertInstanceOf(InvalidException::class.java, e.cause)
        return e
    }

    /** Endive の検証ありの parse が断る */
    private fun assertEndiveRejects(wasm: ByteArray) {
        assertThrows<RuntimeException> { Parser.parse(wasm) }
    }

    @Test
    fun `写しの元のEndiveの版が1_2_0である`() {
        // FirstErrorValidator は Endive 1.2.0 の Validator.java の写し。Endive を上げたら、新しい版から写し直し、KiBi の変更を当て直してから、ここを直す
        val props = Properties()
        val stream = requireNotNull(Parser::class.java.getResourceAsStream("/META-INF/maven/run.endive/wasm/pom.properties")) { "Endive の pom.properties がない" }
        stream.use { props.load(it) }
        assertEquals("1.2.0", props.getProperty("version"), "Endive を上げたら FirstErrorValidator を新しい Validator.java から写し直す")
    }

    @Test
    fun `届く場所でオペランドの足りないi32_addを並べたモジュールを最初の1件で断る`() {
        // Issue の形（1 MB の i32.add で約 900 MB）。ここでは 20 万個（Endive なら数百 MB）。なぞりは最初の 1 件で止まる
        val wasm = wat("(module (func (export \"f\") ${"i32.add ".repeat(200_000)}))")
        val e = rejects(wasm)
        assertTrue(e.message!!.contains("関数 0 の命令 0: type mismatch"), e.message)
        // メッセージは 1 件だけ（Endive のように全部はつながない）
        assertTrue(e.message!!.length < 200, e.message)
        // 燃料ありの読み込みも、Endive の parse に入る前に同じ理由で断る
        val loaded = assertThrows<WasmLoadException> { Program.loadMetered(EndiveRuntime(), wasm, ModuleLimits.DEFAULT) }
        assertTrue(loaded.message!!.startsWith("WASM の検証に通らない: 関数 0 の命令 0"), loaded.message)
        assertEndiveRejects(wat("(module (func ${"i32.add ".repeat(10)}))"))
    }

    @Test
    fun `スタックが空にならない型の食い違いの繰り返しも断る`() {
        // f32 の上で i32.eqz と f32.neg を繰り返すと、スタックは空にならないのに、命令ごとに Endive が 1 件積む
        val wasm = wat("(module (func f32.const 0 ${"i32.eqz f32.neg ".repeat(1_000)} drop))")
        val e = rejects(wasm)
        assertTrue(e.message!!.contains("関数 0 の命令 1: type mismatch"), e.message)
        assertEndiveRejects(wasm)
    }

    @Test
    fun `参照の型の食い違いと初期化していないローカルとブロックの高さの食い違いも断る`() {
        val refMismatch = wat(
            """
            (module
              (type %a (struct (field i32)))
              (type %b (struct (field i64) (field i64)))
              (func (param %x (ref null %a))
                ${"local.get %x struct.get %b 0 drop ".repeat(100)}))
            """,
        )
        assertTrue(rejects(refMismatch).message!!.contains("関数 0 の命令 1"))
        assertEndiveRejects(refMismatch)

        val uninitialized = wat(
            """
            (module
              (type %a (struct (field i32)))
              (func (local %r (ref %a))
                ${"local.get %r drop ".repeat(100)}))
            """,
        )
        assertTrue(rejects(uninitialized).message!!.contains("uninitialized local"))
        assertEndiveRejects(uninitialized)

        val height = wat("(module (func ${"(block i32.const 1) ".repeat(100)}))")
        assertTrue(rejects(height).message!!.contains("mismatching stack height"))
        assertEndiveRejects(height)
    }

    @Test
    fun `2つ目の関数の失敗は関数の番号で示す`() {
        val wasm = wat(
            """
            (module
              (import "m" "f" (func))
              (func (result i32) i32.const 1)
              (func i32.const 1 i32.add drop))
            """,
        )
        // 関数の番号は import を含む番号。命令の番号は本体の中の位置
        assertTrue(rejects(wasm).message!!.contains("関数 2 の命令 1:"))
    }

    @Test
    fun `届かない場所の足りないオペランドと正しいモジュールは断らない`() {
        // unreachable の後は、空の pop がエラーにならない（Endive も通す）
        val wasm = wat("(module (func (result i32) unreachable ${"i32.add ".repeat(1_000)}))")
        assertDoesNotThrow { ModulePrescan.check(wasm, ModuleLimits.DEFAULT, null) }
        assertDoesNotThrow { Parser.parse(wasm) }
    }

    @Test
    fun `Endiveがその場で投げる失敗は断らずに通し、Endiveがいつもの理由で断る`() {
        // 知らないローカルは、Endive もその場で投げる（積まない）ので重くならない。メッセージと原因の型は Endive のまま
        val wasm = wat("(module (func (local i32) local.get 5 drop))")
        assertDoesNotThrow { ModulePrescan.check(wasm, ModuleLimits.DEFAULT, null) }
        val e = assertThrows<WasmLoadException> { Program.load(EndiveRuntime(), wasm, ModuleLimits.DEFAULT) }
        assertTrue(e.message!!.contains("unknown local"), e.message)
    }

    @Test
    fun `同梱のlua_wasmと標準OSの実行ファイルは断らない`() {
        val lua = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")) { "lua.wasm がない" }.use { it.readBytes() }
        assertDoesNotThrow { ModulePrescan.check(lua, ModuleLimits.DEFAULT, null) }
        var modules = 0
        val zip = requireNotNull(javaClass.getResourceAsStream("${ImageFileSystem.RESOURCE_DIR}/os.zip")) { "os.zip がない" }
        ZipInputStream(zip).use { z ->
            while (true) {
                val entry = z.nextEntry ?: break
                if (entry.isDirectory) continue
                val bytes = z.readBytes()
                // コアモジュール（version 1）だけ。コンポーネントは ComponentLoader が中の core モジュールに当てる
                if (bytes.size < 8 || !bytes.copyOfRange(0, 8).contentEquals(CORE_HEADER)) continue
                assertDoesNotThrow(entry.name) { ModulePrescan.check(bytes, ModuleLimits.DEFAULT, null) }
                modules++
            }
        }
        assertTrue(modules > 10, "os.zip のコアモジュールが $modules 個しかない")
    }

    @Test
    fun `壊したモジュールのうち、なぞりが断るものはEndiveも断る`() {
        // 固定の seed で、正しいモジュールの関数の本体を 1〜3 バイト書き換えたものを多数作り、差分を確かめる
        val base = wat(
            """
            (module
              (type %s (struct (field (mut i32)) (field i64)))
              (memory 1)
              (global %g (mut i32) (i32.const 0))
              (table 2 funcref)
              (func %h (param i32) (result i32) local.get 0 i32.const 1 i32.add)
              (func (export "f") (param %p i32) (result i64)
                (local %l i64) (local %r (ref null %s))
                (local.set %r (struct.new %s (local.get %p) (i64.const 7)))
                (block %out (result i64)
                  (loop %top
                    (local.set %p (call %h (local.get %p)))
                    (br_if %top (i32.lt_u (local.get %p) (i32.const 10))))
                  (if (i32.eqz (global.get %g)) (then (global.set %g (i32.const 1))))
                  (i64.add (struct.get %s 1 (local.get %r)) (i64.extend_i32_u (i32.load (i32.const 0))))
                  (br %out))))
            """,
        )
        val random = Random(1037)
        var rejectedHere = 0
        var rejectedByEndive = 0
        repeat(3_000) {
            val bytes = base.copyOf()
            // 関数の本体はモジュールの後ろの方にあるので、後ろ半分を書き換える
            repeat(1 + random.nextInt(3)) {
                val at = bytes.size / 2 + random.nextInt(bytes.size - bytes.size / 2)
                bytes[at] = random.nextInt(256).toByte()
            }
            val here = try {
                ModulePrescan.check(bytes, ModuleLimits.DEFAULT, null)
                null
            } catch (e: WasmLoadException) {
                e
            }
            val endive = try {
                Parser.parse(bytes)
                null
            } catch (e: RuntimeException) {
                e
            } catch (e: StackOverflowError) {
                e
            }
            if (endive != null) rejectedByEndive++
            if (here != null && here.message!!.startsWith("WASM の検証に通らない")) {
                rejectedHere++
                assertTrue(endive != null, "なぞりは断ったのに Endive は通した: ${here.message}")
            }
            // なぞりを通したなら、Endive の失敗は 1 件だけ（つないだ " - " がない）
            if (here == null && endive is InvalidException) {
                assertTrue(!endive.message.orEmpty().contains(" - "), "なぞりを通したのに Endive が複数の失敗を積んだ: ${endive.message}")
            }
        }
        assertTrue(rejectedHere > 20, "なぞりが断った数 $rejectedHere（Endive は $rejectedByEndive）")
    }

    @Test
    fun `なぞりの途中でも時間の上限を確かめる`() {
        // 時計を呼んだ回数で比べる（壁時計の時間に頼らない）
        fun calls(wasm: ByteArray): Int {
            var n = 0
            ModulePrescan.check(wasm, ModuleLimits.DEFAULT, LoadDeadline(Long.MAX_VALUE / 2) { n++.toLong() })
            return n
        }
        val small = calls(wat("(module (func nop))"))
        val large = calls(wat("(module (func ${"nop ".repeat(300_000)}))"))
        // 65,536 命令ごとに 1 回（30 万命令で 4 回）
        assertTrue(large - small >= 4, "small=$small large=$large")
        // 小さなモジュールの最後の確かめ（なぞりの後）の回から時間切れにすると、大きなモジュールでは、なぞりの途中（65,536 命令ごとの確かめ）で断る
        var n = 0
        val e = assertThrows<WasmLoadException> {
            ModulePrescan.check(
                wat("(module (func ${"nop ".repeat(300_000)}))"),
                ModuleLimits.DEFAULT,
                LoadDeadline(1_000_000) { if (++n >= small) Long.MAX_VALUE / 2 else 0L },
            )
        }
        assertTrue(e.message!!.contains("検証のなぞり"), e.message)
    }

    @Test
    fun `長い失敗のメッセージは切り、原因の型を保つ`() {
        val long = "type mismatch - ".repeat(100_000)
        for (original in listOf(InvalidException(long), MalformedException(long))) {
            val cause = LoadFailureMessages.cause(original)
            assertEquals(original.javaClass, cause.javaClass)
            assertTrue(cause.message!!.length <= LoadFailureMessages.MAX_CHARS + 100, "${cause.message!!.length}")
            assertTrue(LoadFailureMessages.message(original).length <= LoadFailureMessages.MAX_CHARS + 100)
            assertTrue(LoadFailureMessages.message(original).endsWith("文字を省いた）"))
        }
        val other = LoadFailureMessages.cause(IllegalStateException(long))
        assertTrue(other.message!!.startsWith("java.lang.IllegalStateException: "))
        assertTrue(other.message!!.length <= LoadFailureMessages.MAX_CHARS + 200)
        // 短ければそのもの
        val short = InvalidException("short")
        assertTrue(LoadFailureMessages.cause(short) === short)
        assertEquals("short", LoadFailureMessages.message(short))
    }

    private companion object {
        val CORE_HEADER = byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00)
    }
}
