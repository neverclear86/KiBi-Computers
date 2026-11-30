package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.runtime.WasmAsync
import pro.ikili.kibicomputers.core.runtime.WasmAsyncStack
import pro.ikili.kibicomputers.core.runtime.WasmAsyncState
import pro.ikili.kibicomputers.core.runtime.WasmFuelHandler
import pro.ikili.kibicomputers.core.runtime.WasmFunctionType
import pro.ikili.kibicomputers.core.runtime.WasmInstance
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.WasmModule
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmValueType
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool

/**
 * 止まりうる `call_ref` の変換と、関数の参照の退避（#1090。ADR 0329 の「追記（#1090）」）。
 * 動かすものは、コンパイルありとインタプリタだけの両方で確かめる（取り出した関数の参照の `ref.cast` と `call_ref` が、両方で同じに動くこと）
 */
class AsyncifyCallRefTest {
    private val runtimes = listOf("コンパイルあり" to EndiveRuntime(), "インタプリタだけ" to EndiveRuntime(compile = false))

    /** `%` を `$` に直して WAT を読む */
    private fun wat(text: String): ByteArray = WitTool.wat(text.trimIndent().replace('%', '$'))

    /** 値と参照を積む退避先。[onPush] で、積む値を書き換えられる（壊れた保存データの代わり） */
    private class Stack : WasmAsyncStack {
        val values = ArrayList<Long>()
        val refs = ArrayList<Any>()
        var maxRefs = 0

        override fun push(value: Long) {
            values += value
        }

        override fun pop(): Long = values.removeAt(values.size - 1)

        override fun pushRef(value: Any) {
            refs += value
            maxRefs = maxOf(maxRefs, refs.size)
        }

        override fun popRef(): Any = refs.removeAt(refs.size - 1)
    }

    private fun importNames(bytes: ByteArray): List<String> {
        val parsed = run.endive.wasm.Parser.parse(bytes)
        return (0 until parsed.importSection().importCount()).map { parsed.importSection().getImport(it).name() }
    }

    /**
     * [wasm] を `w.wait` を止まりうる import として変換して動かし、(結果, 巻き戻した回数, 退避先の参照の最大の数) を返す。
     * `w.wait` は呼ばれるたびに巻き戻し（[unwindAt] が `false` なら巻き戻さずに 41 を返す）、巻き直しで着いたら 41 を返す。
     * [tamper] は巻き戻した直後の値の並びを受け取る（壊れた保存データを真似る）
     */
    private fun runUnwinding(
        runtime: EndiveRuntime,
        wasm: ByteArray,
        debug: AsyncifyDebug = AsyncifyDebug.NONE,
        entry: String = "run",
        unwindAt: (Int) -> Boolean = { true },
        tamper: (ArrayList<Long>) -> Unit = {},
    ): Triple<Long, Int, Int> {
        val transformed = Asyncify.transform(wasm, setOf("w.wait"), debug = debug).bytes
        assertNull(WitTool.validate(transformed), "変換の出力が検証に通らない")
        val module = runtime.load(transformed)
        val stack = Stack()
        var unwinds = 0
        var calls = 0
        val config = WasmInstanceConfig.builder()
            .hostFunction("w", "wait", WasmFunctionType.of(emptyList(), listOf(WasmValueType.I32))) { instance, _ ->
                if (instance.asyncState == WasmAsyncState.REWINDING) {
                    assertTrue(stack.values.isEmpty() && stack.refs.isEmpty(), "巻き直しの後に退避した値が残っている")
                    instance.asyncState = WasmAsyncState.NORMAL
                    longArrayOf(41)
                } else if (!unwindAt(++calls)) {
                    longArrayOf(41)
                } else {
                    unwinds++
                    instance.asyncState = WasmAsyncState.UNWINDING
                    longArrayOf(0)
                }
            }
            .asyncStack(stack)
            .build()
        return module.instantiate(config).use { instance ->
            var result = instance.call(entry)
            while (instance.asyncState == WasmAsyncState.UNWINDING) {
                tamper(stack.values)
                instance.asyncState = WasmAsyncState.REWINDING
                result = instance.call(entry)
            }
            assertTrue(stack.values.isEmpty() && stack.refs.isEmpty())
            Triple(result[0], unwinds, stack.maxRefs)
        }
    }

    /**
     * 止まりうる関数を `call_ref` で呼ぶモジュール（`run` は、待たなければ 42 + 41 + 42 + 42 = 167 を返す）:
     * - ローカルに持った関数の参照（`(ref null %v_i)`）で、止まりうる `%inner` を呼ぶ（待ち点の中で巻き戻す）
     * - 止まりうる import（`%wait`）の関数の参照で、import を直接呼ぶ
     * - 同じ関数の参照を、前の待ち点をまたいで持ち、もう一度呼ぶ（参照を番号で退避して戻す）
     * - 部分型（`%sub`）の関数を、上位の型（`%base`）の `call_ref` で呼ぶ（取り出した参照を `(ref null %sub)` に戻す）
     */
    private val callRefModule by lazy {
        wat(
            """
            (module
              (type %v_i (func (result i32)))
              (type %base (sub (func (result i32))))
              (type %sub (sub %base (func (result i32))))
              (import "w" "wait" (func %wait (type %v_i)))
              (elem declare func %inner %wait %subf)
              (func %inner (type %v_i) (i32.add (call %wait) (i32.const 1)))
              (func %subf (type %sub) (i32.add (call %wait) (i32.const 1)))
              (func (export "run") (result i32)
                (local %f (ref null %v_i))
                (local %s (ref null %sub))
                (local.set %f (ref.func %inner))
                (local.set %s (ref.func %subf))
                (i32.add
                  (i32.add (call_ref %v_i (local.get %f)) (call_ref %v_i (ref.func %wait)))
                  (i32.add (call_ref %v_i (local.get %f)) (call_ref %base (local.get %s))))))
            """,
        )
    }

    @Test
    fun `止まりうるcall_refを巻き戻して巻き直し、関数の参照は値の並びに番号で退避する`() {
        val out = Asyncify.transform(callRefModule, setOf("w.wait"))
        assertEquals(3, out.instrumented)
        val names = importNames(out.bytes)
        assertTrue(WasmAsync.PUSH_FUNC in names && WasmAsync.POP_FUNC in names, "$names")
        // 関数の参照は参照の並びに積まない（GC のオブジェクトがないので、参照の退避の import も足さない）
        assertTrue(WasmAsync.PUSH_REF !in names, "$names")
        for ((name, rt) in runtimes) {
            for (debug in AsyncifyDebug.entries) {
                val (result, unwinds, maxRefs) = runUnwinding(rt, callRefModule, debug)
                assertEquals(167L, result, "$name $debug")
                assertEquals(4, unwinds, "$name $debug")
                assertEquals(0, maxRefs, "$name $debug: 関数の参照を参照の並びに積んだ")
                // 巻き戻さなければ同じ結果
                assertEquals(167L, runUnwinding(rt, callRefModule, debug, unwindAt = { false }).first, "$name $debug")
            }
        }
    }

    @Test
    fun `nofuncと、nullの関数の参照も退避して戻す`() {
        val wasm = wat(
            """
            (module
              (type %v_i (func (result i32)))
              (import "w" "wait" (func %wait (type %v_i)))
              (func (export "run") (result i32)
                (local %n (ref null nofunc))
                (local %f (ref null %v_i))
                (local %g funcref)
                (drop (call %wait))
                (i32.add (ref.is_null (local.get %n)) (i32.add (ref.is_null (local.get %f)) (ref.is_null (local.get %g))))))
            """,
        )
        for ((name, rt) in runtimes) {
            for (debug in AsyncifyDebug.entries) assertEquals(3L, runUnwinding(rt, wasm, debug).first, "$name $debug")
        }
    }

    @Test
    fun `取り出した値が関数の数の範囲になければ実行を止め、0ならnullに戻す`() {
        // run の退避する値の並びは [関数の参照, 呼び出しの番号]（%wait は import なので、内側の関数の値はない）
        val wasm = wat(
            """
            (module
              (type %v_i (func (result i32)))
              (import "w" "wait" (func %wait (type %v_i)))
              (elem declare func %one)
              (func %one (type %v_i) (i32.const 1))
              (func (export "run") (result i32)
                (local %f (ref null %v_i))
                (local.set %f (ref.func %one))
                (drop (call %wait))
                (call_ref %v_i (local.get %f))))
            """,
        )
        for ((name, rt) in runtimes) {
            assertEquals(1L, runUnwinding(rt, wasm).first, name)
            // 番号 + 1 で積む（%one は import の %wait と足した import の後の番号）
            var seen = -1L
            runUnwinding(rt, wasm, tamper = { seen = it[0] })
            assertTrue(seen > 0, "$name: 関数の参照を番号 + 1 で積んでいない: $seen")
            val e = assertThrows<Throwable>(name) { runUnwinding(rt, wasm, tamper = { it[0] = 1_000_000 }) }
            assertTrue(generateSequence(e) { it.cause }.any { it.message?.contains("範囲にない") == true }, "$name: $e")
            assertThrows<Throwable>(name) { runUnwinding(rt, wasm, tamper = { it[0] = -5 }) }
            // 0 は null（call_ref が null の参照で trap する）
            assertThrows<WasmTrapException>(name) { runUnwinding(rt, wasm, tamper = { it[0] = 0 }) }
        }
    }

    /** 燃料が切れるたびに巻き戻す（巻き戻せないところでは補充して続ける） */
    private class Unwinder : WasmFuelHandler {
        var unwinds = 0

        override fun onFuelExhausted(instance: WasmInstance, remaining: Long): Long = 1

        override fun onFuelExhaustedUnwindable(instance: WasmInstance, remaining: Long): Long {
            if (instance.asyncState == WasmAsyncState.REWINDING) {
                instance.asyncState = WasmAsyncState.NORMAL
                return instance.fuel
            }
            unwinds++
            instance.asyncState = WasmAsyncState.UNWINDING
            return remaining
        }
    }

    /** [module] の `run` を、燃料を 1 ずつ渡して切れるたびに巻き戻しながら動かし、(結果, 巻き戻した回数) を返す。`w.wait` は巻き戻さずに 41 を返す */
    private fun runMetered(module: WasmModule): Pair<Long, Int> {
        val stack = Stack()
        val handler = Unwinder()
        val config = WasmInstanceConfig.builder()
            .hostFunction("w", "wait", WasmFunctionType.of(emptyList(), listOf(WasmValueType.I32))) { _, _ -> longArrayOf(41) }
            .asyncStack(stack)
            .fuel(0, handler)
            .build()
        return module.instantiate(config).use { instance ->
            var result = instance.call("run")
            while (instance.asyncState == WasmAsyncState.UNWINDING) {
                instance.asyncState = WasmAsyncState.REWINDING
                instance.fuel = 1
                result = instance.call("run")
            }
            assertTrue(stack.values.isEmpty())
            result[0] to handler.unwinds
        }
    }

    @Test
    fun `燃料切れも待ち点にする変換（段1）で、call_refの中と関数の参照を持ったloopから巻き戻しても動く`() {
        val wasm = wat(
            """
            (module
              (type %v_i (func (result i32)))
              (import "w" "wait" (func %wait (type %v_i)))
              (elem declare func %inner)
              (func %inner (type %v_i) (local %i i32) (local %s i32)
                (loop %l
                  (local.set %s (i32.add (local.get %s) (local.get %i)))
                  (local.set %i (i32.add (local.get %i) (i32.const 1)))
                  (br_if %l (i32.lt_u (local.get %i) (i32.const 10))))
                (i32.add (local.get %s) (call %wait)))
              (func (export "run") (result i32)
                (local %f (ref %v_i))
                (local.set %f (ref.func %inner))
                (loop %m)
                (i32.add (call_ref %v_i (local.get %f)) (call_ref %v_i (local.get %f)))))
            """,
        )
        for ((name, rt) in runtimes) {
            val program = Program.loadMetered(rt, wasm, null, setOf("w.wait"))
            assertTrue(program.fuelYield, "$name: ${program.fuelYieldRejection}")
            assertNull(program.fuelYieldRejection)
            val (result, unwinds) = runMetered(program.module)
            assertEquals(2 * (45L + 41L), result, name)
            assertTrue(unwinds > 10, "$name: 燃料切れで巻き戻していない（$unwinds）")
        }
    }

    @Test
    fun `外の型のcall_refも待ち点にする`() {
        // 型 %v_l は、このモジュールの中では止まりうる関数の型でない。外の型（#757）に入れると、止まりうる call_ref になる
        val wasm = wat(
            """
            (module
              (type %v_l (func (result i64)))
              (elem declare func %seven)
              (func %seven (type %v_l) (i64.const 7))
              (func (export "run") (result i64) (call_ref %v_l (ref.func %seven))))
            """,
        )
        val external = setOf(Asyncify.Signature(emptyList(), listOf(0x7E)))
        val prepared = Asyncify.prepare(wasm)
        assertEquals(setOf("run"), prepared.analyze(emptySet(), external).suspendableExports)
        val out = prepared.transform(emptySet(), external)
        assertEquals(1, out.instrumented)
        assertNull(WitTool.validate(out.bytes))
        assertEquals(0, prepared.transform(emptySet()).instrumented)
    }

    @Test
    fun `止まりうる関数へのreturn_call_refは今までどおり断る`() {
        val wasm = wat(
            """
            (module
              (type %v_i (func (result i32)))
              (import "w" "wait" (func %wait (type %v_i)))
              (elem declare func %wait)
              (func (export "run") (result i32) (drop (call %wait)) (return_call_ref %v_i (ref.func %wait))))
            """,
        )
        val e = assertThrows<AsyncifyUnsupported> { Asyncify.transform(wasm, setOf("w.wait")) }
        assertTrue(e.message!!.contains("末尾呼び出し"), e.message)
    }

    @Test
    fun `変換は決定的で、関数の参照の退避のimportは関数の参照を退避するモジュールにだけ足す`() {
        assertArrayEquals(Asyncify.transform(callRefModule, setOf("w.wait")).bytes, Asyncify.transform(callRefModule, setOf("w.wait")).bytes)
        // 関数の参照を待ち点をまたいで持たないモジュール
        val plain = wat(
            """
            (module
              (import "w" "wait" (func %wait (result i32)))
              (func (export "run") (result i32) (local %x i32) (local.set %x (i32.const 1)) (i32.add (call %wait) (local.get %x))))
            """,
        )
        val names = importNames(Asyncify.transform(plain, setOf("w.wait")).bytes)
        assertTrue(WasmAsync.PUSH_FUNC !in names && WasmAsync.POP_FUNC !in names, "$names")
    }

    // --- 読み込みの確かめ（EndiveRuntime） ---

    /** 待機点への変換の import・export と、[funcImports] を持つモジュール（関数は何もしない） */
    private fun asyncModule(funcImports: String): ByteArray = WitTool.wat(
        """
        (module
          (import "kibi" "async_push" (func (param i64)))
          (import "kibi" "async_pop" (func (result i64)))
          $funcImports
          (global (export "kibi_async_state") (mut i32) (i32.const 0))
          (func (export "f")))
        """.trimIndent(),
    )

    private val pushFunc = """(import "kibi" "async_push_func" (func (param funcref)))"""
    private val popFunc = """(import "kibi" "async_pop_func" (func (result funcref)))"""

    @Test
    fun `関数の参照の退避のimportは、組で型が合い、待機点に変換したモジュールだけが持てる`() {
        assertTrue(EndiveRuntime().load(asyncModule("$pushFunc $popFunc")).isAsyncified)
        assertThrows<WasmLoadException> { EndiveRuntime().load(asyncModule(pushFunc)) }
        assertThrows<WasmLoadException> { EndiveRuntime().load(asyncModule(popFunc)) }
        assertThrows<WasmLoadException> { EndiveRuntime().load(asyncModule("""(import "kibi" "async_push_func" (func (param i64))) $popFunc""")) }
        assertThrows<WasmLoadException> { EndiveRuntime().load(asyncModule("""$pushFunc (import "kibi" "async_pop_func" (func (result anyref)))""")) }
        assertThrows<WasmLoadException> { EndiveRuntime().load(WitTool.wat("(module $pushFunc $popFunc (func (export \"f\")))")) }
        // 予約した名前なので、変換の入力が使っていたら断る
        for (imp in listOf(pushFunc, popFunc)) {
            assertThrows<WasmLoadException>(imp) { Asyncify.transform(WitTool.wat("(module $imp (func (export \"f\")))"), emptySet()) }
        }
        // import は実行の側に見せない
        val module = EndiveRuntime().load(Asyncify.transform(callRefModule, setOf("w.wait")).bytes)
        assertTrue(module.imports.none { it.module == WasmAsync.IMPORT_MODULE }, "${module.imports}")
    }
}
