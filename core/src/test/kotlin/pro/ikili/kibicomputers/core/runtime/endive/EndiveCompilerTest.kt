package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.InterpreterReason
import pro.ikili.kibicomputers.core.runtime.TestWasiP1
import pro.ikili.kibicomputers.core.runtime.WasmAsyncStack
import pro.ikili.kibicomputers.core.runtime.WasmBinary
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmTrapKind
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import pro.ikili.kibicomputers.engine.asm.ClassTooLargeException
import pro.ikili.kibicomputers.engine.asm.MethodTooLargeException
import pro.ikili.kibicomputers.engine.endive.wasm.Parser
import pro.ikili.kibicomputers.engine.endive.wasm.WasmEngineException
import pro.ikili.kibicomputers.engine.endive.wasm.types.ExternalType

/** ランタイムコンパイラで動かす（#37。ADR 0029 の B） */
class EndiveCompilerTest {
    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/$name")) { "$name がリソースにない" }.use { it.readBytes() }

    @Test
    fun `既定ではコンパイルしたコードで動き、インタプリタも選べる`() {
        val bytes = resource("fib.wasm")
        val compiled = EndiveRuntime().load(bytes)
        val interpreted = EndiveRuntime(compile = false).load(bytes)
        assertTrue(isCompiled(compiled))
        assertFalse(isCompiled(interpreted))
        // 全部コンパイルしたもの・インタプリタだけの設定のものは、インタプリタに「回した」ものではない（#931）
        assertNull(compiled.interpreterUse)
        assertNull(interpreted.interpreterUse)
        val a = compiled.instantiate(WasmInstanceConfig.EMPTY).use { it.call("fib", 20)[0] }
        val b = interpreted.instantiate(WasmInstanceConfig.EMPTY).use { it.call("fib", 20)[0] }
        assertEquals(6765L, a)
        assertEquals(b, a)
    }

    @Test
    fun `コンパイルしても使う燃料はインタプリタと同じ`() {
        val bytes = FuelInjector.inject(resource("fuel.wasm")).bytes
        val config = WasmInstanceConfig.builder().fuel(1_000_000_000, null).build()
        fun used(compile: Boolean): Pair<Long, Long> = EndiveRuntime(compile).load(bytes).instantiate(config).use { instance ->
            val result = instance.call("fib", 18)[0]
            result to (config.initialFuel - instance.fuel)
        }
        val compiled = used(true)
        val interpreted = used(false)
        assertTrue(compiled.second > 0)
        assertEquals(interpreted, compiled)
    }

    @Test
    fun `燃料の計測と待機点への変換をかけたlua_wasmもコンパイルする`() {
        val lua = resource("lua.wasm")
        assertTrue(isCompiled(EndiveRuntime().load(FuelInjector.inject(lua).bytes)))
        // exec と同じ順（挿入 → 変換）なら、luaV_execute が JVM のメソッドの上限に収まる（#341）
        val module = EndiveRuntime().load(Instrumentation.apply(lua, WasiP1.WAIT_IMPORTS))
        assertTrue(isCompiled(module))
        assertTrue(module.isAsyncified && module.isFuelMetered)
    }

    @Test
    fun `例外処理を使うモジュールに大きすぎる関数があるときは、モジュール全体をインタプリタで動かす`() {
        // 例外処理を使うモジュールは関数ごとに混ぜないので、1 つでもコンパイルできないと全体をインタプリタにする（#37 で見つけた）。
        // lua.wasm を逆の順（変換 → 燃料の挿入）にした形では確かめない: その失敗は、長い分岐を書き直す ASM の不具合で起きていて、
        // 出力の並びが変わるだけで通るようになる（#1279 で起きた）。製品の順（挿入 → 変換）は上のテストで確かめる
        val add = "(local.set 0 (i32.add (local.get 0) (i32.const 100003)))\n".repeat(TOO_LARGE_GROUPS)
        val bytes = WitTool.wat("(module (tag \$t) (func (export \"big\") (result i32) (local i32) $add (local.get 0)))")
        val module = EndiveRuntime().load(bytes)
        assertFalse(isCompiled(module))
        assertUse(module, setOf(InterpreterReason.WHOLE_MODULE), wholeModules = 1, functions = 0)
        assertEquals((100_003L * TOO_LARGE_GROUPS).toInt(), module.instantiate(WasmInstanceConfig.EMPTY).use { it.call("big")[0] }.toInt())
    }

    @Test
    fun `燃料の計測と待機点への変換をかけたlua_wasmを、コンパイルしたコードで動かせる`() {
        // コルーチン（例外処理を使う）と、止まりうる fd_write を通る。関数ごとにインタプリタと混ぜたときは 2 だけになった（#341）
        val lua = Instrumentation.apply(resource("lua.wasm"), WasiP1.WAIT_IMPORTS)
        val script = "local co = coroutine.wrap(function(a) local b = coroutine.yield(a + 1) return b * 2 end) print(co(1), co(5))"
        val compiled = runLua(EndiveRuntime(compile = true), lua, script)
        assertEquals("2\t10\n", compiled.first)
    }

    /** `lua -e <script>` を動かし、(標準出力, 使った燃料) を返す。止まりうる import で巻き戻すことはしない */
    private fun runLua(runtime: EndiveRuntime, bytes: ByteArray, script: String): Pair<String, Long> {
        val module = runtime.load(bytes)
        val wasi = TestWasiP1(listOf("lua", "-e", script))
        val initial = 1_000_000_000L
        val config = wasi.config(module) {
            fuel(initial, null)
            asyncStack(
                object : WasmAsyncStack {
                    override fun push(value: Long) = throw AssertionError("巻き戻さないので積まない")

                    override fun pop(): Long = throw AssertionError("巻き戻さないので取り出さない")
                },
            )
        }
        val used = module.instantiate(config).use { instance ->
            val code = try {
                instance.call("_start")
                0
            } catch (e: TestWasiP1.Exit) {
                e.code
            }
            assertEquals(0, code, wasi.stderr.toString(Charsets.UTF_8))
            initial - instance.fuel
        }
        assertTrue(used > 0)
        return wasi.stdout.toString(Charsets.UTF_8) to used
    }

    @Test
    fun `v128のローカル変数を持つ関数だけをインタプリタで動かし、ほかはコンパイルする`() {
        // v128 のローカル変数を持つ関数（#0。KiBi はコンパイルに回さない。#443）と、持たない関数（#1）
        val bytes = WasmBinary().run {
            exportFunc("seven", func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, 7), locals = listOf(0x7B)))
            exportFunc("eight", func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, 8)))
            build()
        }
        val module = EndiveRuntime().load(bytes)
        assertTrue(isCompiled(module))
        assertEquals(setOf(0), interpretedFunctions(module))
        assertUse(module, setOf(InterpreterReason.SIMD_FUNCTIONS), wholeModules = 0, functions = 1)
        module.instantiate(WasmInstanceConfig.EMPTY).use {
            assertEquals(7L, it.call("seven")[0])
            assertEquals(8L, it.call("eight")[0])
        }
    }

    @Test
    fun `SIMDを含むモジュールもコンパイルし、SIMDを使う関数だけをインタプリタで動かす`() {
        val bytes = resource("simd.wasm")
        val module = EndiveRuntime().load(bytes)
        assertTrue(isCompiled(module))
        val interpreted = interpretedFunctions(module)
        val simd = EndiveRuntime.simdFunctions(Parser.parse(bytes))!!
        assertEquals(simd, interpreted)
        assertUse(module, setOf(InterpreterReason.SIMD_FUNCTIONS), wholeModules = 0, functions = simd.size)
        // sum・fill_seq・dot4 は SIMD を使い、fib は使わない
        assertTrue(simd.size >= 3, "$simd")
        assertFalse(exportIndex(bytes, "fib") in simd)
        assertTrue(exportIndex(bytes, "dot4") in simd)
        val reference = EndiveRuntime(compile = false).load(bytes)
        fun results(m: pro.ikili.kibicomputers.core.runtime.WasmModule) = m.instantiate(WasmInstanceConfig.EMPTY).use { i ->
            listOf(i.call("run", 1000)[0], i.call("sum", 777)[0], i.call("dot4", 5, 7)[0], i.call("fib", 15)[0])
        }
        val expected = listOf(1000L * 999 / 2 + (1000 + 1001 + 1002 + 1003) * 3 + 55, 777L * 776 / 2, (5L + 6 + 7 + 8) * 7, 610L)
        assertEquals(expected, results(reference))
        assertEquals(expected, results(module))
    }

    @Test
    fun `SIMDを使う関数をインタプリタで動かしても、使う燃料と燃料切れはインタプリタと同じ`() {
        val bytes = FuelInjector.inject(resource("simd.wasm")).bytes
        assertTrue(isCompiled(EndiveRuntime().load(bytes)))
        assertTrue(interpretedFunctions(EndiveRuntime().load(bytes)).isNotEmpty())
        fun used(compile: Boolean): Pair<Long, Long> {
            val config = WasmInstanceConfig.builder().fuel(1_000_000_000, null).build()
            return EndiveRuntime(compile).load(bytes).instantiate(config).use { instance ->
                val result = instance.call("run", 5000)[0]
                result to (config.initialFuel - instance.fuel)
            }
        }
        val compiled = used(true)
        assertTrue(compiled.second > 0)
        assertEquals(used(false), compiled)

        // 少ない燃料を足しながら動かす。燃料切れの回数（SIMD を使う関数の中でも起きる）と結果がインタプリタと同じ
        fun refills(compile: Boolean): Pair<Long, Int> {
            var count = 0
            val config = WasmInstanceConfig.builder().fuel(1_000) { _, remaining ->
                count++
                remaining + 1_000
            }.build()
            val result = EndiveRuntime(compile).load(bytes).instantiate(config).use { it.call("run", 5000)[0] }
            return result to count
        }
        val refilled = refills(true)
        assertTrue(refilled.second > 10, "$refilled")
        assertEquals(refills(false), refilled)

        // 燃料切れで止まる
        val config = WasmInstanceConfig.builder().fuel(1_000, null).build()
        val e = assertThrows<WasmTrapException> { EndiveRuntime().load(bytes).instantiate(config).use { it.call("sum", 5000) } }
        assertEquals(WasmTrapKind.FUEL_EXHAUSTED, e.kind)
    }

    @Test
    fun `燃料の計測と待機点への変換をかけたSIMDのモジュールもコンパイルする`() {
        // 止まりうる関数がなければ変換で断らない。SIMD を使う関数だけインタプリタで動かす
        val module = EndiveRuntime().load(Instrumentation.apply(resource("simd.wasm"), WasiP1.WAIT_IMPORTS))
        assertTrue(module.isAsyncified && module.isFuelMetered)
        assertTrue(isCompiled(module))
        assertTrue(interpretedFunctions(module).isNotEmpty())
        val config = WasmInstanceConfig.builder().fuel(1_000_000_000, null).asyncStack(
            object : WasmAsyncStack {
                override fun push(value: Long) = throw AssertionError("巻き戻さないので積まない")

                override fun pop(): Long = throw AssertionError("巻き戻さないので取り出さない")
            },
        ).build()
        assertEquals(1L * 100 * 99 / 2 + (100 + 101 + 102 + 103) * 3 + 55, module.instantiate(config).use { it.call("run", 100)[0] })
    }

    @Test
    fun `struct・arrayの型を持つモジュールでも、SIMDを使う関数だけをインタプリタで動かし、GCの参照を引数・戻り値で受け渡せる`() {
        // v128 のローカルを持つ関数（$mk・$bump・$id・$mkArr）はインタプリタ、ほかはコンパイル。GC の参照（structref・arrayref・
        // (ref null $s)・eqref）が、コンパイルした関数とインタプリタの関数の間を引数・戻り値で行き来する（#891。前例 #341）
        val bytes = WitTool.wat(
            """
            (module
              (type ${'$'}s (struct (field (mut i32))))
              (type ${'$'}a (array (mut i32)))
              (func ${'$'}mk (param i32) (result structref) (local v128)
                (struct.new ${'$'}s (local.get 0)))
              (func ${'$'}bump (param (ref null ${'$'}s)) (param i32) (result (ref null ${'$'}s)) (local v128)
                (if (i32.eqz (ref.is_null (local.get 0)))
                  (then (struct.set ${'$'}s 0 (local.get 0) (i32.add (struct.get ${'$'}s 0 (local.get 0)) (local.get 1)))))
                (local.get 0))
              (func ${'$'}id (param eqref) (result eqref) (local v128) (local.get 0))
              (func ${'$'}mkArr (param i32) (result arrayref) (local v128)
                (array.new ${'$'}a (call ${'$'}get (call ${'$'}mk (local.get 0))) (i32.const 3)))
              (func ${'$'}get (param structref) (result i32)
                (struct.get ${'$'}s 0 (ref.cast (ref ${'$'}s) (local.get 0))))
              (func ${'$'}sum (param arrayref) (result i32)
                (i32.add
                  (array.len (local.get 0))
                  (array.get ${'$'}a (ref.cast (ref ${'$'}a) (local.get 0)) (i32.const 2))))
              (func (export "run") (result i32) (local ${'$'}x (ref null ${'$'}s))
                (local.set ${'$'}x (ref.cast (ref null ${'$'}s) (call ${'$'}mk (i32.const 5))))
                (local.set ${'$'}x (call ${'$'}bump (local.get ${'$'}x) (i32.const 10)))
                (i32.add
                  (i32.add
                    (call ${'$'}get (local.get ${'$'}x))
                    (ref.eq (local.get ${'$'}x) (call ${'$'}id (local.get ${'$'}x))))
                  (i32.add
                    (call ${'$'}sum (call ${'$'}mkArr (i32.const 7)))
                    (ref.is_null (call ${'$'}bump (ref.null ${'$'}s) (i32.const 0)))))))
            """.trimIndent(),
        )
        val simd = EndiveRuntime.simdFunctions(Parser.parse(bytes))!!
        assertEquals(setOf(0, 1, 2, 3), simd)
        val module = EndiveRuntime().load(bytes)
        assertTrue(isCompiled(module))
        assertEquals(simd, interpretedFunctions(module))
        // get(5 + 10) = 15、ref.eq = 1、sum = 3 + 7、ref.is_null = 1
        val expected = 15L + 1 + 3 + 7 + 1
        assertEquals(expected, EndiveRuntime(compile = false).load(bytes).instantiate(WasmInstanceConfig.EMPTY).use { it.call("run")[0] })
        assertEquals(expected, module.instantiate(WasmInstanceConfig.EMPTY).use { it.call("run")[0] })
    }

    @Test
    fun `例外処理を使うモジュールの関数がSIMDを使うときは、モジュール全体をインタプリタで動かし、その理由を残す`() {
        val bytes = WitTool.wat(
            """
            (module
              (tag ${'$'}t)
              (func (export "seven") (result i32) (local v128)
                (i32.const 7)))
            """.trimIndent(),
        )
        val before = EndiveRuntime.FALLBACK_LOG.count(InterpreterReason.SIMD_WITH_EXCEPTIONS)
        val module = EndiveRuntime().load(bytes)
        assertFalse(isCompiled(module))
        assertUse(module, setOf(InterpreterReason.SIMD_WITH_EXCEPTIONS), wholeModules = 1, functions = 0)
        assertEquals(before + 1, EndiveRuntime.FALLBACK_LOG.count(InterpreterReason.SIMD_WITH_EXCEPTIONS))
        assertEquals(7L, module.instantiate(WasmInstanceConfig.EMPTY).use { it.call("seven")[0] })
    }

    /** [module] がインタプリタで動くコードを持ち、その理由と数が合う（#931） */
    private fun assertUse(module: pro.ikili.kibicomputers.core.runtime.WasmModule, reasons: Set<InterpreterReason>, wholeModules: Int, functions: Int) {
        val use = checkNotNull(module.interpreterUse) { "インタプリタで動くコードを持つはず" }
        assertEquals(reasons, use.reasons)
        assertEquals(wholeModules, use.wholeModules)
        assertEquals(functions, use.functions)
    }

    @Test
    fun `関数の型にv128があるときは、モジュール全体をインタプリタで動かす`() {
        // (v128) -> i32 のように型に v128 がある関数を持つモジュールは、KiBi がコンパイルに回さない（#443）
        val bytes = WasmBinary().run {
            val takesV128 = func(listOf(0x7B), listOf(WasmBinary.I32), WasmBinary.code(0x20, 0, 0xFD, 0x1B, 2))
            // v128.const（i32x4 で 0, 0, 9, 0）を渡す
            val v128 = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 9, 0, 0, 0, 0, 0, 0, 0)
            exportFunc("nine", func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0xFD, 0x0C, v128, 0x10, takesV128)))
            build()
        }
        assertEquals(null, EndiveRuntime.simdFunctions(Parser.parse(bytes)))
        val module = EndiveRuntime().load(bytes)
        assertFalse(isCompiled(module))
        assertUse(module, setOf(InterpreterReason.V128_SIGNATURE), wholeModules = 1, functions = 0)
        assertEquals(9L, module.instantiate(WasmInstanceConfig.EMPTY).use { it.call("nine")[0] })
    }

    /**
     * i32 の局所変数 0 に、[value] を [groups] 回足して返す（`local.get 0; i32.const <値>; i32.add; local.set 0` の繰り返し）。
     * JVM のバイトコードで1組あたり数バイトになる
     */
    private fun sumBody(groups: Int, value: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val add = WasmBinary.code(0x20, 0, 0x41, WasmBinary.sleb(value.toLong()), 0x6A, 0x21, 0)
        repeat(groups) { out.write(add) }
        out.write(WasmBinary.code(0x20, 0))
        return out.toByteArray()
    }

    @Test
    fun `SIMDの関数と大きすぎる関数がいくつもあるモジュールでも、大きすぎる関数だけをインタプリタに回す`() {
        // #446: SIMD の関数があると Endive の自動の切り替えが使えない。失敗の例外から大きすぎる関数を読み取って足す。
        // 大きすぎる関数（5 つ）は、命令の数がもっと多いがコンパイルできる関数（nop だけ）より下にある（命令の数の順では選ばれない）
        val tooLarge = ArrayList<Int>()
        val nops = ArrayList<Int>()
        val bytes = WasmBinary().run {
            exportFunc("seven", func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, 7), locals = listOf(0x7B)))
            repeat(2) { i ->
                val body = WasmBinary.code(ByteArray(TOO_LARGE_GROUPS * 5) { 0x01 }, 0x41, 40 + i)
                nops += func(emptyList(), listOf(WasmBinary.I32), body).also { exportFunc("nops$i", it) }
            }
            exportFunc("small", func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, 8)))
            repeat(5) { i ->
                tooLarge += func(emptyList(), listOf(WasmBinary.I32), sumBody(TOO_LARGE_GROUPS, 100_003 + i), locals = listOf(WasmBinary.I32)).also { exportFunc("big$i", it) }
            }
            build()
        }
        val parsed = Parser.parse(bytes)
        assertTrue(nops.all { parsed.codeSection().getFunctionBody(it).instructions().size > TOO_LARGE_GROUPS * 4 + 1 })
        // 時計は止めておく（負荷しだいで時間の上限に掛かって不安定にならないように。上限の動きは compileWithFallback のテストで確かめる）
        val module = EndiveRuntime(true) { 0L }.load(bytes)
        assertTrue(isCompiled(module))
        assertEquals(setOf(0) + tooLarge, interpretedFunctions(module))
        assertUse(module, setOf(InterpreterReason.TOO_LARGE_FUNCTIONS), wholeModules = 0, functions = 1 + tooLarge.size)
        val reference = EndiveRuntime(compile = false).load(bytes)
        val names = listOf("seven", "small", "nops0", "nops1") + (0 until 5).map { "big$it" }
        fun results(m: pro.ikili.kibicomputers.core.runtime.WasmModule) = m.instantiate(WasmInstanceConfig.EMPTY).use { i -> names.map { i.call(it)[0] } }
        val expected = results(reference)
        assertEquals(listOf(7L, 8L, 40L, 41L), expected.take(4))
        assertEquals(expected, results(module))
    }

    @Test
    fun `燃料の計測コードを挿入したモジュールでも、import を含めた番号で大きすぎる関数を読み取る`() {
        // 製品の経路では、燃料の計測コードの挿入が関数の import を足す（定義した関数の番号が import の分ずれる）。
        // Endive のメソッドの名前（func_<番号>）が import を含めた番号で、定義した関数の範囲（defined）と合っていることを、実物で確かめる
        val tooLarge = ArrayList<Int>()
        var simd = -1
        val original = WasmBinary().run {
            simd = func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, 7), locals = listOf(0x7B)).also { exportFunc("seven", it) }
            exportFunc("small", func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, 8)))
            repeat(4) { i ->
                tooLarge += func(emptyList(), listOf(WasmBinary.I32), sumBody(TOO_LARGE_GROUPS, 200_003 + i), locals = listOf(WasmBinary.I32)).also { exportFunc("big$i", it) }
            }
            build()
        }
        val injected = FuelInjector.inject(original)
        val parsed = Parser.parse(injected.bytes)
        val imported = parsed.importSection().count(ExternalType.FUNCTION)
        assertTrue(imported > 0, "燃料の計測コードの挿入が関数の import を足していない")
        // 時計は止めておく（時間の上限に掛からないように）
        val module = EndiveRuntime(true) { 0L }.load(injected.bytes)
        assertTrue(isCompiled(module))
        val interpreted = interpretedFunctions(module)
        // import を含めた番号で、定義した関数の範囲に入っている
        assertTrue(interpreted.all { it >= imported }, "$interpreted")
        assertEquals(setOf(simd) + tooLarge, interpreted.map(injected::originalFunc).toSet())
        val config = WasmInstanceConfig.builder().fuel(1_000_000_000, null).build()
        val names = listOf("seven", "small") + (0 until 4).map { "big$it" }
        val expected = EndiveRuntime(compile = false).load(injected.bytes).instantiate(config).use { i -> names.map { i.call(it)[0] } }
        assertEquals(listOf(7L, 8L), expected.take(2))
        val config2 = WasmInstanceConfig.builder().fuel(1_000_000_000, null).build()
        assertEquals(expected, module.instantiate(config2).use { i -> names.map { i.call(it)[0] } })
    }

    @Test
    fun `やり直しの時間の上限は、呼んだ側の残りの半分を超えない`() {
        val second = 1_000_000_000L
        // 残りが多ければ既定の 4 秒
        assertEquals(EndiveRuntime.COMPILE_RETRY_BUDGET_NANOS, EndiveRuntime.retryBudget(Long.MAX_VALUE, 0))
        assertEquals(EndiveRuntime.COMPILE_RETRY_BUDGET_NANOS, EndiveRuntime.retryBudget(10 * second, second))
        // 残り 5 秒でパースに 0.5 秒使ったなら 2 秒。残りがなければ 0
        assertEquals(2 * second, EndiveRuntime.retryBudget(5 * second, second / 2))
        assertEquals(0L, EndiveRuntime.retryBudget(second, 2 * second))
        assertEquals(0L, EndiveRuntime.retryBudget(-second, 0))
    }

    @Test
    fun `呼んだ側の残りが少なければ、3回を超えるやり直しをその分で止める`() {
        // #446 のレビュー: 1回 0.3 秒、大きすぎる関数が 12 個。時間の上限が 4 秒なら 12 回目まで（3.6 秒 + 0.3 秒）やり直すが、
        // コンポーネントの core モジュールの1つ目で、残りの等分が 2.4 秒（上限 1.2 秒）なら、4 回のコンパイル（#446 の前と同じ）で止める
        var now = 0L
        var calls = 0
        fun run(budget: Long): Any? {
            now = 0L
            calls = 0
            return EndiveRuntime.compileWithFallback(setOf(0), true, 0..100, { emptyList() }, clock = { now }, budgetNanos = budget) { set ->
                calls++
                now += 300_000_000L
                if (set.size <= 12) throw tooLarge("func_${set.size}")
                "ok"
            }
        }
        assertEquals(null, run(EndiveRuntime.retryBudget(2_400_000_000L, 0)))
        assertEquals(EndiveRuntime.MAX_COMPILE_RETRIES + 1, calls)
        // 上限が 0 でも、#446 の前から許していた 3 回のやり直しはする
        assertEquals(null, run(0L))
        assertEquals(EndiveRuntime.MAX_COMPILE_RETRIES + 1, calls)
        // 既定の 4 秒なら、13 回目のコンパイルで通る（3.6 秒 + 0.3 秒が 4 秒に収まる）
        assertEquals("ok", (run(EndiveRuntime.COMPILE_RETRY_BUDGET_NANOS) as EndiveRuntime.Companion.Fallback<*>).value)
        assertEquals(13, calls)
    }

    @Test
    fun `大きすぎる関数を特定できないときは、命令の数の多い順に3回までやり直す`() {
        val calls = ArrayList<Set<Int>>()
        val result = EndiveRuntime.compileWithFallback(setOf(0), true, 0..9, { listOf(5, 6, 7, 8) }) { set ->
            calls += set
            throw IllegalStateException("特定できない")
        }
        assertEquals(null, result)
        assertEquals(listOf(setOf(0), setOf(0, 5), setOf(0, 5, 6), setOf(0, 5, 6, 7)), calls)
        assertEquals(EndiveRuntime.MAX_COMPILE_RETRIES + 1, calls.size)
    }

    @Test
    fun `大きすぎる関数を特定できたら、その関数を足してやり直す`() {
        val calls = ArrayList<Set<Int>>()
        // 4 つ大きすぎる関数があり、1回に1つずつ分かる。命令の数の順の候補には入っていない
        val result = EndiveRuntime.compileWithFallback(setOf(1), true, 1..20, { listOf(2, 3) }) { set ->
            calls += set
            val next = listOf(11, 12, 13, 14).firstOrNull { it !in set } ?: return@compileWithFallback "ok"
            throw tooLarge("func_$next")
        }!!
        assertEquals("ok", result.value)
        assertEquals(setOf(1, 11, 12, 13, 14), result.interpreted)
        assertEquals(5, calls.size)
    }

    @Test
    fun `SIMDの関数だけを回したときと、大きすぎる関数を足したときは、別の理由で数える`() {
        // #680: 先に SIMD のモジュールが読まれても、大きすぎる関数の最初の1回が WARNING になるよう、理由を分ける
        fun counts() = InterpreterReason.SIMD_FUNCTIONS.let(EndiveRuntime.FALLBACK_LOG::count) to
            EndiveRuntime.FALLBACK_LOG.count(InterpreterReason.TOO_LARGE_FUNCTIONS)
        val (simd0, large0) = counts()
        assertEquals("ok", EndiveRuntime.compileWithFallback(setOf(1), true, 1..20, { emptyList() }) { "ok" }!!.value)
        assertEquals(simd0 + 1 to large0, counts())
        EndiveRuntime.compileWithFallback(setOf(1), true, 1..20, { emptyList() }) { set ->
            if (11 !in set) throw tooLarge("func_11")
            "ok"
        }!!
        assertEquals(simd0 + 1 to large0 + 1, counts())
    }

    @Test
    fun `関数の本体でないメソッドや範囲の外の番号は、特定できない失敗として扱う`() {
        val defined = 2..5
        assertEquals(3, EndiveRuntime.tooLargeFunction(tooLarge("func_3"), defined))
        assertEquals(null, EndiveRuntime.tooLargeFunction(tooLarge("func_1"), defined))
        assertEquals(null, EndiveRuntime.tooLargeFunction(tooLarge("func_9"), defined))
        assertEquals(null, EndiveRuntime.tooLargeFunction(tooLarge("call_3"), defined))
        assertEquals(null, EndiveRuntime.tooLargeFunction(tooLarge("call_indirect_3"), defined))
        assertEquals(null, EndiveRuntime.tooLargeFunction(tooLarge("func_3x"), defined))
        assertEquals(null, EndiveRuntime.tooLargeFunction(IllegalStateException("func_3"), defined))
        // 包まれていてもたどる
        assertEquals(4, EndiveRuntime.tooLargeFunction(RuntimeException(RuntimeException(MethodTooLargeException("C", "func_4", "()I", 70000))), defined))
    }

    @Test
    fun `同じ関数でまた落ちたら、特定できない失敗の枠に回す`() {
        val calls = ArrayList<Set<Int>>()
        val result = EndiveRuntime.compileWithFallback(emptySet(), true, 0..9, { emptyList() }) { set ->
            calls += set
            throw tooLarge("func_4")
        }
        assertEquals(null, result)
        // 1回目で 4 を足し、2回目も 4 で落ちたら、候補がないので諦める
        assertEquals(listOf(emptySet(), setOf(4)), calls)
    }

    @Test
    fun `特定できた関数でのやり直しは、回数に上限がある`() {
        var calls = 0
        val many = EndiveRuntime.compileWithFallback(setOf(0), true, 0..10_000, { emptyList() }, clock = { 0L }) { set ->
            calls++
            throw tooLarge("func_${set.size}")
        }
        assertEquals(null, many)
        assertEquals(EndiveRuntime.MAX_IDENTIFIED_RETRIES + 1, calls)
    }

    /** 大きすぎる関数が [count] 個あるモジュールを、1 回のコンパイルの手間を [perCompile] として、時計を止めてコンパイルしたときの回数と、通ったか */
    private fun compilesWithManyTooLarge(count: Int, perCompile: Long, costCalls: IntArray = IntArray(1)): Pair<Int, Boolean> {
        var calls = 0
        val result = EndiveRuntime.compileWithFallback(
            emptySet(), true, 0 until count, { emptyList() }, clock = { 0L }, compileCost = { costCalls[0]++; perCompile },
        ) { set ->
            calls++
            // まだ回していない大きすぎる関数のうち、いちばん番号の小さいもので落ちる（Endive の FAIL と同じく、1 回で 1 つだけ分かる）
            val next = (0 until count).firstOrNull { it !in set } ?: return@compileWithFallback "ok"
            throw tooLarge("func_$next")
        }
        return calls to (result != null)
    }

    @Test
    fun `大きすぎる関数が多数でも、コンパイルの回数は手間の合計の上限で止まり、時計に頼らない`() {
        // #1109: SIMD のないモジュール（自動の切り替え SILENT を使っていた経路）でも、やり直しを数えて止める。時計は止めてある
        val perCompile = 400_000_000L
        val (calls, compiled) = compilesWithManyTooLarge(1_000, perCompile)
        assertFalse(compiled)
        // コンパイルの回数 × 1 回の手間 ≦ 上限 に収まる最大の回数（MAX_IDENTIFIED_RETRIES + 1 より小さい）
        val expected = (EndiveRuntime.MAX_RETRY_WORK / perCompile).toInt()
        assertTrue(expected in (EndiveRuntime.MAX_COMPILE_RETRIES + 2)..EndiveRuntime.MAX_IDENTIFIED_RETRIES)
        assertEquals(expected, calls)
        assertTrue(calls * perCompile <= EndiveRuntime.MAX_RETRY_WORK)
    }

    @Test
    fun `1回のコンパイルが大きいモジュールほど、やり直しの回数が減り、3回までのやり直しにも手間の上限を掛ける`() {
        // #1109 のレビュー: 1 回で上限を使い切る大きさなら、最初の失敗の後にやり直さない（4 回のフルのコンパイルを走らせない）
        assertEquals(1 to false, compilesWithManyTooLarge(1_000, EndiveRuntime.MAX_RETRY_WORK))
        // 1 回が上限の 3 分の 1 なら、3 回のコンパイルまで（4 回目は上限を超える）。大きすぎる関数が 3 つでも、4 回目には行かない
        assertEquals(3 to false, compilesWithManyTooLarge(3, EndiveRuntime.MAX_RETRY_WORK / 3))
        // 1 回が上限の 4 分の 1 なら、大きすぎる関数が 3 つのモジュールは 4 回目で全部コンパイルできる
        assertEquals(EndiveRuntime.MAX_COMPILE_RETRIES + 1 to true, compilesWithManyTooLarge(3, EndiveRuntime.MAX_RETRY_WORK / 4))
        // 小さなモジュールは、特定できた分の上限（MAX_IDENTIFIED_RETRIES）まで
        assertEquals(EndiveRuntime.MAX_IDENTIFIED_RETRIES + 1, compilesWithManyTooLarge(1_000, 1_000).first)
        assertEquals(10 to true, compilesWithManyTooLarge(9, 1_000))
    }

    @Test
    fun `1回のコンパイルの手間は、最初のコンパイルが通れば見積もらず、失敗したら1回だけ見積もる`() {
        val costCalls = IntArray(1)
        compilesWithManyTooLarge(0, EndiveRuntime.MAX_RETRY_WORK, costCalls)
        assertEquals(0, costCalls[0])
        compilesWithManyTooLarge(3, 1_000, costCalls)
        assertEquals(1, costCalls[0])
        compilesWithManyTooLarge(1_000, 1_000, costCalls)
        assertEquals(2, costCalls[0])
    }

    @Test
    fun `手間の上限が Long_MAX_VALUE でも、手間の掛け算と足し算は溢れない`() {
        // #1109 のレビュー: 上限 + 1 や 回数 × 手間 が溢れて負になると、手間の上限に決して当たらない
        val stops = EndiveRuntime.compileWithFallback(
            emptySet(), true, 0..1_000, { emptyList() }, clock = { 0L }, compileCost = { Long.MAX_VALUE }, maxRetryWork = Long.MAX_VALUE,
        ) { set -> throw tooLarge("func_${set.size}") }
        assertEquals(null, stops)
        val bytes = WasmBinary().run {
            exportFunc("a", func(emptyList(), listOf(WasmBinary.I32), sumBody(10, 1), locals = listOf(WasmBinary.I32)))
            build()
        }
        val parsed = Parser.parse(bytes)
        assertEquals(EndiveRuntime.compileCost(parsed, emptySet(), BIG), EndiveRuntime.compileCost(parsed, emptySet(), Long.MAX_VALUE))
        assertTrue(EndiveRuntime.compileCost(parsed, emptySet(), Long.MAX_VALUE) > 0)
    }

    @Test
    fun `呼んだ側の時間の上限の残りを超えると見込めば、3回までのやり直しでもやめる`() {
        // #1109 のレビュー: 1 回 2 秒、残り 5 秒なら、1 回目の失敗の後は 2 + 2 = 4 秒で収まるのでやり直し、2 回目の失敗の後は 4 + 2 = 6 秒で超えるのでやめる。
        // SIMD のないモジュール（CPU 時間の予算は見ない）でも同じ
        var now = 0L
        var calls = 0
        val result = EndiveRuntime.compileWithFallback(
            emptySet(), true, 0..100, { emptyList() }, clock = { now }, budgetNanos = Long.MAX_VALUE, deadlineNanos = 5_000_000_000L,
        ) { set ->
            calls++
            now += 2_000_000_000L
            throw tooLarge("func_${10 + set.size}")
        }
        assertEquals(null, result)
        assertEquals(2, calls)
        assertEquals(5_000_000_000L, EndiveRuntime.deadlineBudget(6_000_000_000L, 1_000_000_000L))
        assertEquals(0L, EndiveRuntime.deadlineBudget(1_000_000_000L, 2_000_000_000L))
        assertEquals(Long.MAX_VALUE, EndiveRuntime.deadlineBudget(Long.MAX_VALUE, -1))
    }

    @Test
    fun `コンパイルする命令の数は、インタプリタに回す関数を数えない`() {
        val bytes = WasmBinary().run {
            exportFunc("a", func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, 1)))
            exportFunc("b", func(emptyList(), listOf(WasmBinary.I32), sumBody(10, 1), locals = listOf(WasmBinary.I32)))
            build()
        }
        val parsed = Parser.parse(bytes)
        val a = parsed.codeSection().getFunctionBody(0).instructions().size.toLong()
        val b = parsed.codeSection().getFunctionBody(1).instructions().size.toLong()
        assertTrue(b > a)
        assertEquals(a + b, EndiveRuntime.compileInstructions(parsed, emptySet()))
        assertEquals(a, EndiveRuntime.compileInstructions(parsed, setOf(1)))
    }

    @Test
    fun `1回のコンパイルの手間は、命令の数に加えて CompileWork の見積もりを数え、インタプリタに回す関数を除く`() {
        // 値を 200 個積んだまま、ブロックを 200 重に入れ子にする（命令は 1,000 ほどだが、スタックの高さ × ブロックの数の手間が大きい）
        val deep = java.io.ByteArrayOutputStream().apply {
            repeat(200) { write(WasmBinary.code(0x41, 1)) }
            repeat(200) { write(WasmBinary.code(0x02, 0x40)) }
            repeat(200) { write(WasmBinary.code(0x0B)) }
            repeat(199) { write(WasmBinary.code(0x1A)) }
        }.toByteArray()
        val bytes = WasmBinary().run {
            exportFunc("flat", func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, 1)))
            exportFunc("deep", func(emptyList(), listOf(WasmBinary.I32), deep))
            build()
        }
        val parsed = Parser.parse(bytes)
        val work = pro.ikili.kibicomputers.core.runtime.validation.CompileWork.estimate(parsed, emptySet(), BIG)
        assertTrue(work > 0, "入れ子のブロックはスタックを写す手間がある")
        val instructions = EndiveRuntime.compileInstructions(parsed, emptySet())
        assertEquals(instructions * EndiveRuntime.RETRY_WORK_PER_INSTRUCTION + work, EndiveRuntime.compileCost(parsed, emptySet(), BIG))
        // 深い方をインタプリタに回せば、その関数の命令の数も見積もりも数えない（関数の型 × 関数の数の項は、インタプリタに回す関数も
        // 照合するので残る。#1140）
        val flat = EndiveRuntime.compileInstructions(parsed, setOf(1))
        val dispatch = pro.ikili.kibicomputers.core.runtime.validation.CompileWork.dispatch(parsed).work
        assertTrue(dispatch > 0)
        assertEquals(flat * EndiveRuntime.RETRY_WORK_PER_INSTRUCTION + dispatch, EndiveRuntime.compileCost(parsed, setOf(1), BIG))
        // 命令の数だけで上限を超えるなら、見積もりに行かずにその値を返す（上限を超えている）
        assertTrue(EndiveRuntime.compileCost(parsed, emptySet(), 1L) > 1L)
    }

    /** 大きすぎる関数を [count] 個持つモジュール。[simd] なら SIMD を使う関数（v128 のローカルを持つ関数）も 1 つ持つ。大きすぎる関数の番号を返す */
    private fun manyTooLargeModule(count: Int, simd: Boolean): Pair<ByteArray, Set<Int>> {
        val tooLarge = LinkedHashSet<Int>()
        val bytes = WasmBinary().run {
            if (simd) exportFunc("seven", func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, 7), locals = listOf(0x7B)))
            exportFunc("small", func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, 8)))
            repeat(count) { i ->
                tooLarge += func(emptyList(), listOf(WasmBinary.I32), sumBody(TOO_LARGE_GROUPS, 100_003 + i), locals = listOf(WasmBinary.I32)).also { exportFunc("big$i", it) }
            }
            build()
        }
        return bytes to tooLarge
    }

    @Test
    fun `読み込みは、モジュールの手間をやり直しの上限に渡し、上限に当たればモジュール全体をインタプリタで動かす`() {
        // compileModule が compileWithFallback に 1 回のコンパイルの手間を渡していることを、実際のモジュールで確かめる（渡し忘れると既定の 0 で、いつまでもやり直す）。
        // 大きすぎる関数は 5 つ。上限が小さければ、最初の失敗の後にやり直さずに止まる
        val (bytes, tooLarge) = manyTooLargeModule(5, simd = false)
        val limited = EndiveRuntime(true, maxRetryWork = 1L) { 0L }.load(bytes)
        assertFalse(isCompiled(limited))
        assertUse(limited, setOf(InterpreterReason.WHOLE_MODULE), wholeModules = 1, functions = 0)
        // 上限が十分なら、同じモジュールが大きすぎる関数だけをインタプリタに回して通る
        val open = EndiveRuntime(true) { 0L }.load(bytes)
        assertTrue(isCompiled(open))
        assertEquals(tooLarge, interpretedFunctions(open))
    }

    @Test
    fun `SIMD のないモジュールは CPU 時間の予算で止めず、SIMD のある関数を持つモジュールは止める`() {
        // 1 回の読み取りごとに 10 秒進む時計。予算（4 秒）を見るなら、4 回目の失敗の後に諦める（#1109 の前の SILENT は時計に左右されなかった）
        fun slowClock(): () -> Long {
            var t = 0L
            return { t += 10_000_000_000L; t }
        }
        val (plain, plainTooLarge) = manyTooLargeModule(5, simd = false)
        val noSimd = EndiveRuntime(true, clock = slowClock()).load(plain)
        assertTrue(isCompiled(noSimd))
        assertEquals(plainTooLarge, interpretedFunctions(noSimd))
        val (withSimd, _) = manyTooLargeModule(5, simd = true)
        val simdModule = EndiveRuntime(true, clock = slowClock()).load(withSimd)
        assertFalse(isCompiled(simdModule))
        assertUse(simdModule, setOf(InterpreterReason.WHOLE_MODULE), wholeModules = 1, functions = 0)
        // ただし呼んだ側の時間の上限の残りは、SIMD のないモジュールも見る（#1109 のレビュー）。パースに 10 秒、1 回のコンパイルに 10 秒の時計で、
        // 残りが 35 秒なら、2 回目の失敗の後（20 秒 + 10 秒が残りの 25 秒を超える）にやめ、モジュール全体をインタプリタで動かす
        val bounded = EndiveRuntime(true, clock = slowClock()).load(plain, 35_000_000_000L)
        assertFalse(isCompiled(bounded))
        assertUse(bounded, setOf(InterpreterReason.WHOLE_MODULE), wholeModules = 1, functions = 0)
    }

    @Test
    fun `やり直しが3回までなら、1回が遅くても時間で諦めない`() {
        // #446 の前は、時間を見ずに 3 回までやり直していた。1回に 2 秒かかっても、4 回目のコンパイルで通る
        var now = 0L
        val calls = ArrayList<Set<Int>>()
        val result = EndiveRuntime.compileWithFallback(setOf(0), true, 0..100, { emptyList() }, clock = { now }) { set ->
            calls += set
            now += 2_000_000_000L
            if (set.size < 4) throw tooLarge("func_${10 + set.size}")
            "ok"
        }!!
        assertEquals(setOf(0, 11, 12, 13), result.interpreted)
        assertEquals(4, calls.size)
    }

    @Test
    fun `やり直しが3回を超えるときは、時間の上限を超えるならやめる`() {
        // 1回に 1.5 秒: 3 回やり直した（4 回コンパイルした）後は、6 秒 + 1.5 秒が上限の 4 秒を超えるのでやめる
        var now = 0L
        var calls = 0
        val slow = EndiveRuntime.compileWithFallback(setOf(0), true, 0..100, { emptyList() }, clock = { now }) { set ->
            calls++
            now += 1_500_000_000L
            throw tooLarge("func_${set.size}")
        }
        assertEquals(null, slow)
        assertEquals(EndiveRuntime.MAX_COMPILE_RETRIES + 1, calls)

        // 1回 0.5 秒なら、7 回目（3.5 秒 + 0.5 秒が 4 秒に収まる）までやり直せる。8 回目の後は 4 秒 + 0.5 秒で超える
        now = 0L
        calls = 0
        val fast = EndiveRuntime.compileWithFallback(setOf(0), true, 0..100, { emptyList() }, clock = { now }) { set ->
            calls++
            now += 500_000_000L
            throw tooLarge("func_${set.size}")
        }
        assertEquals(null, fast)
        assertEquals(8, calls)
    }

    @Test
    fun `特定できない失敗の時間も、時間の上限に数える`() {
        // 特定できない失敗 3 回（4.5 秒）の後に特定できた失敗が出ても、時間の上限（4 秒）を超えているのでやり直さない
        var now = 0L
        var calls = 0
        val result = EndiveRuntime.compileWithFallback(emptySet(), true, 0..100, { listOf(5, 6, 7) }, clock = { now }) {
            calls++
            now += 1_500_000_000L
            throw if (calls <= 3) IllegalStateException("特定できない") else tooLarge("func_50")
        }
        assertEquals(null, result)
        assertEquals(4, calls)
    }

    @Test
    fun `特定できた失敗と特定できない失敗は別々に数え、特定できない分の枠は特定できた分で減らない`() {
        // 特定できた 2 回の後に、特定できない 3 回が使える（時計は進めない）
        val calls = ArrayList<Set<Int>>()
        val result = EndiveRuntime.compileWithFallback(emptySet(), true, 0..100, { listOf(5, 6, 7, 8) }, clock = { 0L }) { set ->
            calls += set
            when (calls.size) {
                1 -> throw tooLarge("func_11")
                2 -> throw tooLarge("func_12")
                3, 4, 5 -> throw IllegalStateException("特定できない")
                else -> "ok"
            }
        }!!
        assertEquals(setOf(11, 12, 5, 6, 7), result.interpreted)
        assertEquals(6, calls.size)

        // 特定できない失敗が 4 回続けば、特定できた分があっても諦める
        calls.clear()
        val giveUp = EndiveRuntime.compileWithFallback(emptySet(), true, 0..100, { listOf(5, 6, 7, 8, 9) }, clock = { 0L }) { set ->
            calls += set
            if (calls.size == 1) throw tooLarge("func_11")
            throw IllegalStateException("特定できない")
        }
        assertEquals(null, giveUp)
        // 特定できた 1 回 + 特定できない 3 回のやり直し = 5 回のコンパイル
        assertEquals(5, calls.size)
    }

    @Test
    fun `特定できない失敗の後に特定できた失敗が出るモジュールは、両方の関数を足す`() {
        // #37 の型の失敗で、命令の数の順に 1 つ足し、次に MethodTooLargeException で別の関数が特定できる（SIMD がなくても起きる経路）
        val calls = ArrayList<Set<Int>>()
        val result = EndiveRuntime.compileWithFallback(emptySet(), true, 0..100, { listOf(5, 6) }) { set ->
            calls += set
            when {
                calls.size == 1 -> throw IllegalStateException("特定できない")
                11 !in set -> throw tooLarge("func_11")
                else -> "ok"
            }
        }!!
        assertEquals(setOf(5, 11), result.interpreted)
        assertEquals(listOf(emptySet(), setOf(5), setOf(5, 11)), calls)
    }

    @Test
    fun `命令の数の順の候補と特定した関数が重なったら、特定できない失敗として扱って次の候補を足す`() {
        // 候補の 5 を足した後に、5 で落ちた（すでに回している）なら、特定できない失敗として次の 6 を足し、候補が尽きたら諦める
        val calls = ArrayList<Set<Int>>()
        val result = EndiveRuntime.compileWithFallback(emptySet(), true, 0..100, { listOf(5, 6) }) { set ->
            calls += set
            if (calls.size == 1) throw IllegalStateException("特定できない")
            throw tooLarge("func_5")
        }
        assertEquals(null, result)
        assertEquals(listOf(emptySet(), setOf(5), setOf(5, 6)), calls)
    }

    @Test
    fun `時計を測れる JVM では、既定の時計はこのスレッドのCPU時間で測る`() {
        val clock = EndiveRuntime.defaultCompileClock()
        val a = clock()
        // 待っても CPU 時間は進まない（経過時間なら 200 ms 以上進む）
        Thread.sleep(200)
        val waited = clock() - a
        val bean = java.lang.management.ManagementFactory.getThreadMXBean()
        if (bean.isCurrentThreadCpuTimeSupported && bean.isThreadCpuTimeEnabled) {
            assertTrue(waited < 100_000_000L, "待っただけで ${waited / 1_000_000} ms 進んだ")
        }
    }

    @Test
    fun `例外処理を使うモジュールは、特定できてもやり直さない`() {
        var calls = 0
        val result = EndiveRuntime.compileWithFallback(emptySet(), false, 0..9, { listOf(3) }) {
            calls++
            throw tooLarge("func_3")
        }
        assertEquals(null, result)
        assertEquals(1, calls)
    }

    @Test
    fun `クラスの定数プールが溢れたら、やり直さずにモジュール全体をインタプリタで動かす`() {
        // #1136: Endive は組を 1 まで縮め、bridge にも切り替えた後に ClassTooLargeException を外に出す。関数を回しても直らない
        var calls = 0
        var costCalls = 0
        val result = EndiveRuntime.compileWithFallback(
            emptySet(), true, 0..9, { listOf(3, 4, 5) }, clock = { 0L }, compileCost = { costCalls++; 1L },
        ) {
            calls++
            throw WasmEngineException("too large", ClassTooLargeException("Machine", 70_000))
        }
        assertEquals(null, result)
        assertEquals(1, calls)
        assertEquals(0, costCalls)
        assertTrue(EndiveRuntime.classTooLarge(ClassTooLargeException("Machine", 70_000)))
        assertFalse(EndiveRuntime.classTooLarge(tooLarge("func_3")))
    }

    @Test
    fun `本体のクラスが溢れうるモジュールは、1回のコンパイルを2回分に数え、最初のコンパイルも手間の上限で止める`() {
        // #1136: 直に呼ぶ関数が多いと Endive は本体のクラスの溢れで bridge に切り替え、1 回のコンパイルで全体を 2 回作りうる。
        // 1 つの型に 128 個を超えて一致すると、本体のクラスから直には呼ばないので、引数の並びの違う型 190 個に 120 個ずつ分ける
        val bytes = WasmBinary().run {
            repeat(190) { t ->
                val params = List(8) { if ((t shr it) and 1 == 0) WasmBinary.I32 else WasmBinary.I64 }
                repeat(120) { func(params, listOf(WasmBinary.I32), WasmBinary.code(0x41, 1)) }
            }
            build()
        }
        val parsed = Parser.parse(bytes)
        assertEquals(2, ClassPoolWork.plan(parsed).rebuilds)
        val once = EndiveRuntime.compileCost(parsed, emptySet(), BIG)
        // 1 回分の手間では収まるが 2 回分では超える上限なら、コンパイルに入らずに全体をインタプリタで動かす
        val refused = EndiveRuntime(true, maxRetryWork = 2 * once - 1) { 0L }.load(bytes)
        assertFalse(isCompiled(refused))
        assertUse(refused, setOf(InterpreterReason.WHOLE_MODULE), wholeModules = 1, functions = 0)
        assertTrue(isCompiled(EndiveRuntime(true, maxRetryWork = 2 * once) { 0L }.load(bytes)))
    }

    @Test
    fun `関数1つでもクラスの定数プールに収まらないモジュールは、その関数だけをインタプリタで動かし、ほかはコンパイルする`() {
        // 異なる i64 の定数を 33,000 個（Long は 2 枠なので、関数 1 つで 65,535 枠を超える）。Endive は組を 1 まで縮めても作れない。
        // #1136 の前は MethodTooLargeException でこの関数だけをインタプリタに回していた（全体をインタプリタにするのは後退）
        val body = java.io.ByteArrayOutputStream().apply {
            write(WasmBinary.code(0x42, 0))
            repeat(33_000) { write(WasmBinary.code(0x42, WasmBinary.sleb(1_000_000_000_000L + it), 0x7C)) }
        }.toByteArray()
        val bytes = WasmBinary().run {
            exportFunc("one", func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, 1)))
            exportFunc("many", func(emptyList(), listOf(WasmBinary.I64), body))
            build()
        }
        assertEquals(setOf(1), ClassPoolWork.plan(Parser.parse(bytes)).tooLarge)
        val module = EndiveRuntime(true) { 0L }.load(bytes)
        assertTrue(isCompiled(module))
        assertUse(module, setOf(InterpreterReason.TOO_LARGE_FUNCTIONS), wholeModules = 0, functions = 1)
        assertEquals(1L, module.instantiate(WasmInstanceConfig.EMPTY).use { it.call("one")[0] })
        assertEquals(1_000_000_000_000L * 33_000 + 33_000L * 32_999 / 2, module.instantiate(WasmInstanceConfig.EMPTY).use { it.call("many")[0] })
    }

    /** Endive の FAIL の分岐と同じ形（ASM の例外を原因に持つ） */
    private fun tooLarge(method: String): RuntimeException =
        WasmEngineException("too large", MethodTooLargeException("Machine", method, "()I", 70_000))

    /** export された関数の番号（import を含めた番号） */
    private fun exportIndex(bytes: ByteArray, name: String): Int {
        val exports = Parser.parse(bytes).exportSection()
        return (0 until exports.exportCount()).map(exports::getExport).first { it.name() == name }.index().toInt()
    }

    @Test
    fun `同じコンパイル結果から別々のインスタンスを作れる`() {
        val module = EndiveRuntime().load(resource("fib.wasm"))
        val results = (0 until 4).map { module.instantiate(WasmInstanceConfig.EMPTY) }.map { instance -> instance.use { it.call("fib", 10)[0] } }
        assertEquals(List(4) { 55L }, results)
    }

    @Test
    fun `大きすぎる関数だけのモジュールは、その関数だけをインタプリタに回し、標準エラーに何も書かない`() {
        // #680: SIMD の関数がないモジュール。#1109 からは Endive の自動の切り替え（SILENT）を使わず、失敗の例外から読み取って回す
        // （compileWithFallback）。燃料の計測コードも挿入する（製品の経路と同じ）
        val tooLarge = ArrayList<Int>()
        val original = WasmBinary().run {
            exportFunc("small", func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, 8)))
            repeat(2) { i ->
                tooLarge += func(emptyList(), listOf(WasmBinary.I32), sumBody(TOO_LARGE_GROUPS, 300_003 + i), locals = listOf(WasmBinary.I32)).also { exportFunc("big$i", it) }
            }
            build()
        }
        val injected = FuelInjector.inject(original)
        val before = EndiveRuntime.FALLBACK_LOG.count(InterpreterReason.TOO_LARGE_FUNCTIONS)
        // JUL の root の ConsoleHandler は、初めて使うときの System.err をつかむ。差し替えの前に作らせておかないと、このテストが JVM で最初の
        // 報告（WARNING）を出したとき、MOD 自身のログが差し替え先に書かれ、ConsoleHandler が捨てる先をつかんだままになる（単独実行で起きる）
        java.util.logging.Logger.getLogger("").handlers
        // 標準エラーは JVM 全体の状態なので、読み込みの間だけ差し替えて、必ず戻す（core のテストは並列に動かさない）
        val err = java.io.ByteArrayOutputStream()
        val saved = System.err
        val module = try {
            System.setErr(java.io.PrintStream(err, true, Charsets.UTF_8))
            EndiveRuntime(true) { 0L }.load(injected.bytes)
        } finally {
            System.setErr(saved)
        }
        assertEquals("", err.toString(Charsets.UTF_8))
        assertTrue(isCompiled(module))
        assertEquals(tooLarge.toSet(), interpretedFunctions(module).map(injected::originalFunc).toSet())
        assertUse(module, setOf(InterpreterReason.TOO_LARGE_FUNCTIONS), wholeModules = 0, functions = interpretedFunctions(module).size)
        // 自分の言葉で1回報告した（WARNING か DEBUG かは、同じ JVM の前のテストしだい）
        assertEquals(before + 1, EndiveRuntime.FALLBACK_LOG.count(InterpreterReason.TOO_LARGE_FUNCTIONS))
        val names = listOf("small", "big0", "big1")
        fun run(m: pro.ikili.kibicomputers.core.runtime.WasmModule): Pair<List<Long>, Long> {
            val config = WasmInstanceConfig.builder().fuel(1_000_000_000, null).build()
            return m.instantiate(config).use { i -> names.map { i.call(it)[0] } to (config.initialFuel - i.fuel) }
        }
        val expected = run(EndiveRuntime(compile = false).load(injected.bytes))
        assertEquals(8L, expected.first[0])
        assertTrue(expected.second > 0)
        // 結果も使う燃料もインタプリタと同じ
        assertEquals(expected, run(module))
    }

    @Test
    fun `ログに並べる関数の番号は、上限を超えた分を個数にする`() {
        assertEquals("[0, 1, 2]", EndiveRuntime.describeFunctions(setOf(0, 1, 2)))
        val n = EndiveRuntime.MAX_LOGGED_FUNCTIONS
        assertEquals((0 until n).toSet().toString(), EndiveRuntime.describeFunctions((0 until n).toSet()))
        val big = EndiveRuntime.describeFunctions((0 until 100_000).toSet())
        assertEquals((0 until n).joinToString(", ", "[", "") + ", … ほか ${100_000 - n} 個]", big)
        assertTrue(big.length < 200)
    }

    @Test
    fun `ログに並べる関数には名前を添え、長い名前は切り、制御文字は置き換える`() {
        val long = "x".repeat(1000)
        val names = mapOf(0 to "main", 1 to "a\nb", 2 to long, 3 to "")
        assertEquals("[0(main), 1(a?b), 4]", EndiveRuntime.describeFunctions(linkedSetOf(0, 1, 4), names::get))
        assertEquals("[2(${"x".repeat(EndiveRuntime.MAX_LOGGED_NAME_CHARS)}…), 3]", EndiveRuntime.describeFunctions(linkedSetOf(2, 3), names::get))
        // 関数が多く名前が長くても、1行は上限の数 × 名前の上限ほどに収まる
        val many = EndiveRuntime.describeFunctions((0 until 100_000).toSet()) { long }
        assertTrue(many.length < EndiveRuntime.MAX_LOGGED_FUNCTIONS * (EndiveRuntime.MAX_LOGGED_NAME_CHARS + 12) + 50, "${many.length}")
    }

    @Test
    fun `ログのモジュールの名前は、中身のSHA-256の先頭16桁`() {
        val label = EndiveRuntime.moduleLabel(byteArrayOf())()
        // 空のバイト列の SHA-256 は e3b0c44298fc1c14...
        assertEquals("WASM（SHA-256 e3b0c44298fc1c14…）", label)
    }

    @Test
    fun `大きすぎる関数が間接の末尾呼び出しを持っても、インタプリタに回すのはその関数だけ`() {
        // #680: Endive は、インタプリタに回した関数に return_call_indirect があると、定義した関数の全部の本体を残す。
        // #1109 からは、本体が残った関数でなく、自分で決めて渡した集合を数える（ほかの関数はコンパイルしたコードで動く）
        val type = WasmBinary().typeIndex(emptyList(), listOf(WasmBinary.I32))
        val smalls = ArrayList<Int>()
        var big = -1
        val bytes = WasmBinary().run {
            table(1)
            repeat(40) { i -> smalls += func(emptyList(), listOf(WasmBinary.I32), WasmBinary.code(0x41, i)).also { exportFunc("small$i", it) } }
            elem(0, listOf(smalls[0]))
            // 大きすぎる関数。最後は 0 番のテーブルの要素への return_call_indirect
            big = func(
                emptyList(),
                listOf(WasmBinary.I32),
                WasmBinary.code(sumBody(TOO_LARGE_GROUPS, 400_003), 0x1A, 0x41, 0, 0x13, type, 0),
                locals = listOf(WasmBinary.I32),
            ).also { exportFunc("big", it) }
            build()
        }
        val module = EndiveRuntime().load(bytes)
        assertTrue(isCompiled(module))
        assertEquals(setOf(big), interpretedFunctions(module))
        assertUse(module, setOf(InterpreterReason.TOO_LARGE_FUNCTIONS), wholeModules = 0, functions = 1)
        module.instantiate(WasmInstanceConfig.EMPTY).use {
            assertEquals(0L, it.call("big")[0])
            assertEquals(7L, it.call("small7")[0])
        }
    }

    private companion object {
        /** JVM のメソッドの上限（64 KiB）を超える数の、[sumBody] の命令の組 */
        const val TOO_LARGE_GROUPS: Int = 30_000

        /** 手間の上限として十分に大きい値（見積もりの途中で打ち切らない。`Long.MAX_VALUE` は上限 + 1 が溢れる） */
        const val BIG: Long = 1L shl 50
    }
}
