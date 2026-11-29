package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.MemoryAccount
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.WasmAsync
import pro.ikili.kibicomputers.core.runtime.WasmAsyncStack
import pro.ikili.kibicomputers.core.runtime.WasmAsyncState
import pro.ikili.kibicomputers.core.runtime.WasmFuelHandler
import pro.ikili.kibicomputers.core.runtime.WasmFunctionType
import pro.ikili.kibicomputers.core.runtime.WasmInstance
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmValueType
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.endive.recountGcObjectsIfDue
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1

/**
 * 止まりうる関数の中の GC の命令と、待ち点をまたぐ参照（#1059。ADR 0329 の「追記（#1059）」）。
 * 動かすものは、コンパイルありとインタプリタだけの両方で確かめる
 */
class AsyncifyGcTest {
    private val runtimes = listOf("コンパイルあり" to EndiveRuntime(), "インタプリタだけ" to EndiveRuntime(compile = false))

    /** `%` を `$` に直して WAT を読む */
    private fun wat(text: String): ByteArray = WitTool.wat(text.trimIndent().replace('%', '$'))

    /** 値と参照を積む退避先 */
    private class Stack : WasmAsyncStack {
        val values = ArrayList<Long>()
        val refs = ArrayList<Any>()
        var maxRefs = 0

        /** [refRoots] を空にする（数え直しの根を渡さない形と比べる） */
        var hideRoots = false

        override fun push(value: Long) {
            values += value
        }

        override fun pop(): Long = values.removeAt(values.size - 1)

        override fun pushRef(value: Any) {
            refs += value
            maxRefs = maxOf(maxRefs, refs.size)
        }

        override fun popRef(): Any = refs.removeAt(refs.size - 1)

        override fun refRoots(): Array<Any?> = if (hideRoots) arrayOfNulls(0) else refs.toTypedArray()
    }

    /**
     * 止まりうる関数の中で struct を作り、参照を待ち点をまたいで持つモジュール。`run` は 131 を返す:
     * - `%mk`: 結果が `(ref %s)`（直接の `call` からだけ呼ぶので、結果の型を null を許す型に替える）。null を許さないローカルが待ち点をまたぐ（40）
     * - `run`: null を許さないローカルと、オペランドスタックの `(ref %s)` が待ち点をまたぐ（40 + 42）
     * - `%cast`: `br_on_cast` が落ちた側の anyref（i31ref）が待ち点をまたぎ、待ち点を含むブロックの結果が `(ref %s)`（7）
     * - `%param`: null を許さない引数と、結果が `(ref %s)` の待ち点を含むブロック（42）
     * - `%ext`: null でない externref が待ち点をまたぐ（0）
     */
    private val structModule by lazy {
        wat(
            """
            (module
              (type %s (struct (field (mut i32))))
              (import "w" "wait" (func %wait (result i32)))
              (func %mk (param i32) (result (ref %s))
                (local %x (ref %s))
                (local.set %x (struct.new %s (local.get 0)))
                (drop (call %wait))
                (local.get %x))
              (func %cast (param %p anyref) (result i32)
                (struct.get %s 0
                  (block %l (result (ref %s))
                    (br_on_cast %l anyref (ref %s) (local.get %p))
                    (drop (call %wait))
                    (if (i32.eqz (i31.get_u (ref.cast (ref i31) (local.get %p)))) (then (unreachable)))
                    drop
                    (struct.new %s (i32.const 7)))))
              (func %param (param %p (ref %s)) (result i32)
                (struct.get %s 0 (block (result (ref %s)) (drop (call %wait)) (local.get %p))))
              (func %ext (param %e externref) (result i32)
                (drop (call %wait))
                (ref.is_null (local.get %e)))
              (func (export "run") (result i32)
                (local %a (ref null %s))
                (local %b (ref %s))
                (local.set %a (call %mk (i32.const 40)))
                (local.set %b (struct.new %s (i32.const 1)))
                (struct.set %s 0 (local.get %b) (i32.add (struct.get %s 0 (local.get %b)) (call %wait)))
                (i32.add
                  (i32.add (struct.get %s 0 (local.get %a)) (struct.get %s 0 (local.get %b)))
                  (i32.add
                    (call %cast (ref.i31 (i32.const 3)))
                    (i32.add (call %param (local.get %b)) (call %ext (extern.convert_any (local.get %a))))))))
            """,
        )
    }

    /**
     * [wasm] を `w.wait` を止まりうる import として変換して動かし、(結果, 巻き戻した回数, 退避先の参照の最大の数) を返す。
     * `w.wait` は呼ばれるたびに巻き戻し、巻き直しで着いたら 41 を返す
     */
    private fun runUnwindingEveryWait(runtime: EndiveRuntime, wasm: ByteArray, debug: AsyncifyDebug = AsyncifyDebug.NONE): Triple<Long, Int, Int> {
        val transformed = Asyncify.transform(wasm, setOf("w.wait"), debug = debug).bytes
        assertNull(WitTool.validate(transformed), "変換の出力が検証に通らない")
        val module = runtime.load(transformed)
        val stack = Stack()
        var unwinds = 0
        val config = WasmInstanceConfig.builder()
            .hostFunction("w", "wait", WasmFunctionType.of(emptyList(), listOf(WasmValueType.I32))) { instance, _ ->
                if (instance.asyncState == WasmAsyncState.REWINDING) {
                    assertTrue(stack.values.isEmpty() && stack.refs.isEmpty(), "巻き直しの後に退避した値が残っている")
                    instance.asyncState = WasmAsyncState.NORMAL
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
            var result = instance.call("run")
            while (instance.asyncState == WasmAsyncState.UNWINDING) {
                instance.asyncState = WasmAsyncState.REWINDING
                result = instance.call("run")
            }
            assertTrue(stack.values.isEmpty() && stack.refs.isEmpty())
            Triple(result[0], unwinds, stack.maxRefs)
        }
    }

    @Test
    fun `止まりうる関数の中で作ったstructの参照を待ち点をまたいで持ち、巻き直した後も同じ中身を読む`() {
        val r = Asyncify.transform(structModule, setOf("w.wait"))
        val module = EndiveRuntime(compile = false).load(r.bytes)
        assertTrue(module.isAsyncified)
        for ((name, rt) in runtimes) {
            for (debug in AsyncifyDebug.entries) {
                val (result, unwinds, maxRefs) = runUnwindingEveryWait(rt, structModule, debug)
                assertEquals(131L, result, "$name $debug")
                assertEquals(5, unwinds, "$name $debug")
                assertTrue(maxRefs > 0, "$name $debug: 参照を退避していない")
            }
        }
    }

    @Test
    fun `参照の退避のimportは、anyとexternの階層の参照を退避するモジュールにだけ足す`() {
        val parsed = run.endive.wasm.Parser.parse(Asyncify.transform(structModule, setOf("w.wait")).bytes)
        val names = (0 until parsed.importSection().importCount()).map { parsed.importSection().getImport(it).name() }
        assertTrue(WasmAsync.PUSH_REF in names && WasmAsync.POP_REF in names, "$names")
        // 数値と funcref だけのモジュール（lua.wasm）は足さない（出力を変えない）
        val lua = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")).use { it.readBytes() }
        val luaOut = run.endive.wasm.Parser.parse(Asyncify.transform(lua, WasiP1.WAIT_IMPORTS).bytes)
        val luaNames = (0 until luaOut.importSection().importCount()).map { luaOut.importSection().getImport(it).name() }
        assertTrue(WasmAsync.PUSH_REF !in luaNames && WasmAsync.POP_REF !in luaNames, "$luaNames")
    }

    @Test
    fun `結果がnullを許さない参照で、参照が取られうる止まりうる関数は断る`() {
        val exported = wat(
            """
            (module
              (type %s (struct (field i32)))
              (import "w" "wait" (func %wait (result i32)))
              (func (export "make") (result (ref %s))
                (drop (call %wait))
                (struct.new %s (i32.const 1))))
            """,
        )
        val e = assertThrows<AsyncifyUnsupported> { Asyncify.transform(exported, setOf("w.wait")) }
        assertTrue(e.message!!.contains("結果が null を許さない参照型"), e.message)
        val loaded = assertThrows<WasmLoadException> { Program.loadMetered(EndiveRuntime(compile = false), exported, null, setOf("w.wait")) }
        assertTrue(Program.unsuspendableReason(loaded)?.contains("結果が null を許さない参照型") == true, loaded.message)
    }

    @Test
    fun `関数の参照は今までどおりnullだけを退避し、nullでなければ巻き戻しでtrapする`() {
        val wasm = wat(
            """
            (module
              (type %f (func (result i32)))
              (import "w" "wait" (func %wait (result i32)))
              (elem declare func %one)
              (func %one (result i32) (i32.const 1))
              (func (export "run") (result i32)
                (local %r (ref null %f))
                (local.set %r (ref.func %one))
                (drop (call %wait))
                (ref.is_null (local.get %r))))
            """,
        )
        for ((name, rt) in runtimes) assertThrows<WasmTrapException>(name) { runUnwindingEveryWait(rt, wasm) }
        // null なら印だけで巻き直せる
        val nullWasm = wat(
            """
            (module
              (type %f (func (result i32)))
              (import "w" "wait" (func %wait (result i32)))
              (func (export "run") (result i32)
                (local %r (ref null %f))
                (drop (call %wait))
                (ref.is_null (local.get %r))))
            """,
        )
        for ((name, rt) in runtimes) assertEquals(1L, runUnwindingEveryWait(rt, nullWasm).first, name)
    }

    /** `exec` の経路の挿入と段1（燃料切れも待ち点）の変換で、燃料を 1 ずつ渡して巻き戻しながら `run` を動かす */
    @Test
    fun `燃料切れの巻き戻し（段1）でも、loopをまたぐstructの参照を退避して戻す`() {
        val wasm = wat(
            """
            (module
              (type %s (struct (field (mut i32))))
              (import "w" "wait" (func %wait (result i32)))
              (func (export "run") (result i32)
                (local %c (ref %s))
                (local %i i32)
                (local.set %c (struct.new %s (i32.const 0)))
                (loop %l
                  (struct.set %s 0 (local.get %c) (i32.add (struct.get %s 0 (local.get %c)) (local.get %i)))
                  (local.set %i (i32.add (local.get %i) (i32.const 1)))
                  (br_if %l (i32.lt_u (local.get %i) (i32.const 50))))
                (i32.add (struct.get %s 0 (local.get %c)) (call %wait))))
            """,
        )
        val applied = Instrumentation.applyDetailed(wasm, setOf("w.wait"))
        assertTrue(applied.fuelYield, applied.fuelYieldRejection)
        assertNull(WitTool.validate(applied.bytes))
        for ((name, rt) in runtimes) {
            val module = rt.load(applied.bytes)
            val stack = Stack()
            var unwinds = 0
            val handler = object : WasmFuelHandler {
                override fun onFuelExhausted(instance: WasmInstance, needed: Long): Long = throw AssertionError("巻き戻せない燃料切れ")

                override fun onFuelExhaustedUnwindable(instance: WasmInstance, needed: Long): Long {
                    if (instance.asyncState == WasmAsyncState.REWINDING) {
                        instance.asyncState = WasmAsyncState.NORMAL
                        return needed
                    }
                    unwinds++
                    instance.asyncState = WasmAsyncState.UNWINDING
                    return 0
                }
            }
            val config = WasmInstanceConfig.builder()
                .hostFunction("w", "wait", WasmFunctionType.of(emptyList(), listOf(WasmValueType.I32))) { _, _ -> longArrayOf(41) }
                .asyncStack(stack)
                .fuel(0, handler)
                .build()
            module.instantiate(config).use { instance ->
                var result = instance.call("run")
                while (instance.asyncState == WasmAsyncState.UNWINDING) {
                    instance.asyncState = WasmAsyncState.REWINDING
                    instance.fuel = 1
                    result = instance.call("run")
                }
                // 0 + 1 + … + 49 = 1225、+ 41
                assertEquals(1266L, result[0], name)
                assertTrue(unwinds > 10, "$name: $unwinds")
                assertTrue(stack.maxRefs > 0, name)
                assertTrue(stack.values.isEmpty() && stack.refs.isEmpty(), name)
            }
        }
    }

    @Test
    fun `待ち点で退避した参照は、GCのオブジェクトの数え直しの根になる`() {
        // 100,000 要素の i8 の配列（約 1.6 MB で数える）を、待ち点をまたぐローカルにだけ持つ
        val wasm = wat(
            """
            (module
              (type %b (array (mut i8)))
              (import "w" "wait" (func %wait (result i32)))
              (func (export "run") (result i32)
                (local %a (ref null %b))
                (local.set %a (array.new_default %b (i32.const 100000)))
                (drop (call %wait))
                (array.len (local.get %a))))
            """,
        )
        val metered = FuelInjector.inject(wasm)
        val transformed = Asyncify.transform(metered.bytes, setOf("w.wait")).bytes
        for ((name, rt) in runtimes) {
            for (hide in listOf(false, true)) {
                val module = rt.load(transformed)
                val memory = MemoryAccount(1L shl 40, MemoryAccount(Long.MAX_VALUE / 4)).process(64)
                val stack = Stack().also { it.hideRoots = hide }
                val config = WasmInstanceConfig.builder()
                    .hostFunction("w", "wait", WasmFunctionType.of(emptyList(), listOf(WasmValueType.I32))) { instance, _ ->
                        if (instance.asyncState == WasmAsyncState.REWINDING) {
                            instance.asyncState = WasmAsyncState.NORMAL
                        } else {
                            instance.asyncState = WasmAsyncState.UNWINDING
                        }
                        longArrayOf(0)
                    }
                    .asyncStack(stack)
                    .fuel(1L shl 40, null)
                    .tableLimit(Int.MAX_VALUE, memory)
                    .build()
                module.instantiate(config).use { instance ->
                    instance.call("run")
                    assertEquals(WasmAsyncState.UNWINDING, instance.asyncState)
                    val before = memory.usedBytes
                    assertTrue(before > 1_600_000, "$name $before")
                    val r = checkNotNull(recountGcObjectsIfDue(instance)) { name }
                    if (hide) {
                        // 根を渡さなければ、生きている配列を勘定から外してしまう（RAM の上限をすり抜けられる）
                        assertTrue(r.releasedBytes > 1_600_000, "$name ${r.releasedBytes}")
                    } else {
                        assertEquals(0L, r.releasedBytes, name)
                        assertEquals(before, memory.usedBytes, name)
                    }
                    instance.asyncState = WasmAsyncState.REWINDING
                    assertEquals(100_000L, instance.call("run")[0], name)
                }
            }
        }
    }
}
