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
import pro.ikili.kibicomputers.core.runtime.WasmValueType
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.endive.interpretedFunctions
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
     * `w.wait` は呼ばれるたびに巻き戻し（[unwindAt] が、巻き直しでない何回目の呼び出しかを受けて `false` なら巻き戻さずに 41 を返す）、巻き直しで着いたら 41 を返す
     */
    private fun runUnwindingEveryWait(
        runtime: EndiveRuntime,
        wasm: ByteArray,
        debug: AsyncifyDebug = AsyncifyDebug.NONE,
        entry: String = "run",
        unwindAt: (Int) -> Boolean = { true },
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
                instance.asyncState = WasmAsyncState.REWINDING
                result = instance.call(entry)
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
    }

    /**
     * GC を使わないモジュール（lua.wasm と標準 OS のすべてのコマンド）は、変換しても参照の退避の import を足さず、変換の出力が検証に通る。
     * 出力のバイト列を #1059 の前の変換と比べるものではない（前の変換はこのテストからは動かせない）
     */
    @Test
    fun `GCを使わないlua・標準OSのコマンドには、参照の退避のimportを足さず、出力は検証に通る`() {
        val programs = LinkedHashMap<String, ByteArray>()
        programs["lua.wasm"] = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")).use { it.readBytes() }
        val os = requireNotNull(javaClass.getResourceAsStream("${pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem.RESOURCE_DIR}/os.zip")) { "同梱の OS イメージがない" }
        java.util.zip.ZipInputStream(os).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (e.isDirectory) continue
                val bytes = zip.readBytes()
                // wasm の印（\0asm）で始まるものだけ
                if (bytes.size >= 4 && bytes[0] == 0.toByte() && bytes[1] == 'a'.code.toByte() && bytes[2] == 's'.code.toByte() && bytes[3] == 'm'.code.toByte()) {
                    programs[e.name] = bytes
                }
            }
        }
        assertTrue(programs.size > 10, "標準 OS のコマンドを読めていない: ${programs.keys}")
        for ((name, bytes) in programs) {
            for (fuel in listOf(false, true)) {
                val out = if (fuel) {
                    // 段1（燃料切れも待ち点）で読み込める（#1152 で段1 の断りを緩めても、段1 で通っていたものはそのまま）
                    val applied = Instrumentation.applyDetailed(bytes, WasiP1.WAIT_IMPORTS)
                    assertTrue(applied.fuelYield, "$name: ${applied.fuelYieldRejection}")
                    applied.bytes
                } else {
                    Asyncify.transform(bytes, WasiP1.WAIT_IMPORTS).bytes
                }
                val parsed = run.endive.wasm.Parser.parse(out)
                val names = (0 until parsed.importSection().importCount()).map { parsed.importSection().getImport(it).name() }
                assertTrue(WasmAsync.PUSH_REF !in names && WasmAsync.POP_REF !in names, "$name fuel=$fuel: $names")
                // 関数の参照の退避の import も足さない（#1090）
                assertTrue(WasmAsync.PUSH_FUNC !in names && WasmAsync.POP_FUNC !in names, "$name fuel=$fuel: $names")
                // 例外の参照の退避の import も足さない（#1174。lua.wasm は exnref を使うが、待ち点をまたいで exnref のローカルを持たない。
                // 段1・段2 のどちらでも、退避する exnref のローカル・一時ローカルが 1 つもない）
                assertTrue(WasmAsync.PUSH_EXN !in names && WasmAsync.POP_EXN !in names, "$name fuel=$fuel: $names")
                assertNull(WitTool.validate(out), "$name fuel=$fuel: 変換の出力が検証に通らない")
                // 参照のローカルがないので、待ち点ごとに死んでいる参照を null にする形（#1092）は何も足さない
                if (!fuel) assertTrue(out.contentEquals(Asyncify.transform(bytes, WasiP1.WAIT_IMPORTS, debug = AsyncifyDebug.KEEP_DEAD_REFS).bytes), "$name: #1092 の前と出力が違う")
            }
        }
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
    fun `関数の参照は、nullでもnullでなくても番号で退避して戻し、参照の並びには積まない`() {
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
        // #1090 の前は、null でない関数の参照は巻き戻しで trap した。今は関数の番号を値の並びに積む（参照の並びは使わない）
        for ((name, rt) in runtimes) {
            val (result, unwinds, maxRefs) = runUnwindingEveryWait(rt, wasm)
            assertEquals(0L, result, name)
            assertEquals(1, unwinds, name)
            assertEquals(0, maxRefs, name)
        }
        val names = run.endive.wasm.Parser.parse(Asyncify.transform(wasm, setOf("w.wait")).bytes).importSection().let { s ->
            (0 until s.importCount()).map { s.getImport(it).name() }
        }
        assertTrue(WasmAsync.PUSH_FUNC in names && WasmAsync.PUSH_REF !in names, "$names")
        // null も巻き直せる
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

    /**
     * 待ち点を含む構造・関数のラベルの型を null を許す型に替えた形（#1059）を、条件付きの分岐・multi-value・例外・再帰で確かめるモジュール。
     * 出口 `t*` の結果は [shapeExpected]
     */
    private val shapesModule by lazy {
        wat(
            """
            (module
              (type %s (struct (field (mut i32))))
              (type %a (sub (struct (field i32))))
              (type %b (sub %a (struct (field i32) (field i32))))
              (tag %e (param (ref %s)))
              (import "w" "wait" (func %wait (result i32)))
              (func %use (param (ref %s)) (result i32) (struct.get %s 0 (local.get 0)))
              (func %use2 (param (ref %s) (ref %s)) (result i32) (i32.const 0))
              ;; 関数の結果へのラベル（br_if 0）。落ちる側の値を、null を許さない引数で使う
              (func %f1 (param %p (ref %s)) (param %c i32) (result (ref %s))
                (drop (call %wait))
                (drop (call %use (br_if 0 (local.get %p) (local.get %c))))
                (struct.new %s (i32.const 5)))
              ;; 待ち点を含む block の結果へのラベル
              (func %f2 (param %p (ref %s)) (param %c i32) (result i32)
                (struct.get %s 0
                  (block %l (result (ref %s))
                    (drop (call %use (br_if %l (local.get %p) (local.get %c))))
                    (drop (call %wait))
                    (struct.new %s (i32.const 9)))))
              ;; 運ぶ値のない block への br_on_null（落ちる側の参照は、分岐の命令が null を許さない型で積む）
              (func %f3 (param %q (ref null %s)) (result i32)
                (local %r i32)
                (block %l
                  (local.get %q)
                  (br_on_null %l)
                  (drop (call %wait))
                  (call %use)
                  (local.set %r))
                (local.get %r))
              ;; 3 つの値を運ぶ block への br_on_non_null（落ちる側の 2 つを、null を許さない型に戻す）
              (func %f4 (param %q (ref null %s)) (result i32)
                (local %x (ref null %s)) (local %y (ref null %s)) (local %z (ref null %s))
                (block %l (result (ref %s) (ref %s) (ref %s))
                  (drop (call %wait))
                  (struct.new %s (i32.const 4))
                  (struct.new %s (i32.const 5))
                  (br_on_non_null %l (local.get %q))
                  (drop (call %use2))
                  (struct.new %s (i32.const 1))
                  (struct.new %s (i32.const 2))
                  (struct.new %s (i32.const 3)))
                (local.set %z) (local.set %y) (local.set %x)
                (i32.add
                  (i32.add (struct.get %s 0 (local.get %x)) (i32.mul (i32.const 10) (struct.get %s 0 (local.get %y))))
                  (i32.mul (i32.const 100) (struct.get %s 0 (local.get %z)))))
              ;; 分岐に運ぶ値が部分型のとき、落ちる側はラベルの型（上位の型）になる
              (func %f5 (param %p (ref null %b)) (param %c i32) (result i32)
                (ref.is_null
                  (block %l (result (ref null %a))
                    (br_if %l (local.get %p) (local.get %c))
                    (drop (call %wait)))))
              ;; 引数・結果が null を許さない loop
              (func %lp (result i32)
                (local %t (ref null %s))
                (struct.new %s (i32.const 0))
                (loop %l (param (ref %s)) (result (ref %s))
                  (local.set %t)
                  (drop (call %wait))
                  (struct.set %s 0 (local.get %t) (i32.add (struct.get %s 0 (local.get %t)) (i32.const 1)))
                  (br_if %l (ref.as_non_null (local.get %t)) (i32.lt_u (struct.get %s 0 (local.get %t)) (i32.const 3))))
                (struct.get %s 0))
              ;; 引数・結果が null を許さない if
              (func %ifm (param %c i32) (result i32)
                (struct.new %s (i32.const 10))
                (local.get %c)
                (if (param (ref %s)) (result (ref %s))
                  (then (drop (call %wait)))
                  (else (drop (call %wait)) (drop) (struct.new %s (i32.const 20))))
                (struct.get %s 0))
              ;; try_table の catch 先が、型を替えたラベル
              (func %tt (result i32)
                (struct.get %s 0
                  (block %h (result (ref %s))
                    (try_table (catch %e %h)
                      (drop (call %wait))
                      (throw %e (struct.new %s (i32.const 11))))
                    (unreachable))))
              ;; 結果の型を替えた関数の再帰
              (func %rec (param %n i32) (result (ref %s))
                (drop (call %wait))
                (if (result (ref %s)) (i32.eqz (local.get %n))
                  (then (struct.new %s (i32.const 0)))
                  (else (struct.new %s (i32.add (struct.get %s 0 (call %rec (i32.sub (local.get %n) (i32.const 1)))) (local.get %n))))))
              ;; 結果が複数
              (func %two (result (ref %s) (ref %s))
                (drop (call %wait))
                (struct.new %s (i32.const 1))
                (struct.new %s (i32.const 2)))
              (func (export "t1a") (result i32) (struct.get %s 0 (call %f1 (struct.new %s (i32.const 3)) (i32.const 0))))
              (func (export "t1b") (result i32) (struct.get %s 0 (call %f1 (struct.new %s (i32.const 3)) (i32.const 1))))
              (func (export "t2a") (result i32) (call %f2 (struct.new %s (i32.const 3)) (i32.const 1)))
              (func (export "t2b") (result i32) (call %f2 (struct.new %s (i32.const 3)) (i32.const 0)))
              (func (export "t3a") (result i32) (call %f3 (struct.new %s (i32.const 6))))
              (func (export "t3b") (result i32) (call %f3 (ref.null %s)))
              (func (export "t4a") (result i32) (call %f4 (ref.null %s)))
              (func (export "t4b") (result i32) (call %f4 (struct.new %s (i32.const 7))))
              (func (export "t5a") (result i32) (call %f5 (ref.null %b) (i32.const 0)))
              (func (export "t5b") (result i32) (call %f5 (struct.new %b (i32.const 1) (i32.const 2)) (i32.const 0)))
              (func (export "t5c") (result i32) (call %f5 (struct.new %b (i32.const 1) (i32.const 2)) (i32.const 1)))
              (func (export "t6") (result i32) (call %lp))
              (func (export "t7a") (result i32) (call %ifm (i32.const 1)))
              (func (export "t7b") (result i32) (call %ifm (i32.const 0)))
              (func (export "t8") (result i32) (call %tt))
              (func (export "t9") (result i32) (struct.get %s 0 (call %rec (i32.const 3))))
              (func (export "t10") (result i32)
                (local %n i32)
                (call %two)
                (struct.get %s 0) (local.set %n)
                (struct.get %s 0) (i32.const 10) (i32.mul) (local.get %n) (i32.add)))
            """,
        )
    }

    private val shapeExpected = mapOf(
        "t1a" to 5L, "t1b" to 3L, "t2a" to 3L, "t2b" to 9L, "t3a" to 6L, "t3b" to 0L, "t4a" to 321L, "t4b" to 754L,
        "t5a" to 1L, "t5b" to 0L, "t5c" to 0L, "t6" to 3L, "t7a" to 10L, "t7b" to 20L, "t8" to 11L, "t9" to 6L, "t10" to 12L,
    )

    @Test
    fun `nullを許さない参照を運ぶラベルへの条件付きの分岐・loop・if・try_table・再帰・複数の結果は、型を替えても検証に通り、巻き戻して同じ結果になる`() {
        for ((name, rt) in runtimes) {
            for ((entry, expected) in shapeExpected) {
                val (result, unwinds, _) = runUnwindingEveryWait(rt, shapesModule, entry = entry)
                assertEquals(expected, result, "$name $entry")
                // 待つ前に分岐で抜ける形（t2a・t3b・t5c）は、巻き戻さない
                if (entry !in setOf("t2a", "t3b", "t5c")) assertTrue(unwinds > 0, "$name $entry")
            }
        }
    }

    @Test
    fun `nullを許さない参照を運ぶラベルへのbr_on_nullの下に値を残す形は、検証に通らない出力にせず断る`() {
        val wasm = wat(
            """
            (module
              (type %s (struct (field i32)))
              (import "w" "wait" (func %wait (result i32)))
              (func %use (param (ref %s)) (result i32) (struct.get %s 0 (local.get 0)))
              (func %f (param %p (ref %s)) (param %q (ref null %s)) (result i32)
                (struct.get %s 0
                  (block %l (result (ref %s))
                    (drop (call %wait))
                    (local.get %p)
                    (local.get %q)
                    (br_on_null %l)
                    (drop (call %use))))))
            """,
        )
        val e = assertThrows<AsyncifyUnsupported> { Asyncify.transform(wasm, setOf("w.wait")) }
        assertTrue(e.message!!.contains("br_on_null"), e.message)
    }

    @Test
    fun `関数の参照を持ったまま待つ形は、型付きの引数・structのフィールド・ローカルへ渡す形も型を保って変換し、巻き戻しても動く`() {
        // ref.func の値を、正確な型（(ref $ft)）の一時ローカルに移す（#1059）。検証に通り、巻き戻さなければ動く。#1090 の前は関数の参照を退避できず、
        // null でない参照を持ったまま巻き戻すと trap した。今は番号で退避して、巻き戻しても同じ結果になる
        val forms = mapOf(
            "引数" to """
                (func %callee (param (ref null %ft) i32) (drop (local.get 1)))
                (func (export "run") (result i32) (call %callee (ref.func %one) (call %wait)) (i32.const 5))
            """,
            "structのフィールド" to """
                (type %clo (struct (field (ref null %ft)) (field i32)))
                (func (export "run") (result i32) (drop (struct.new %clo (ref.func %one) (call %wait))) (i32.const 5))
            """,
            "ローカル" to """
                (func (export "run") (result i32) (local %r (ref null %ft))
                  (ref.func %one) (drop (call %wait)) (local.set %r) (i32.const 5))
            """,
            "call_ref" to """
                (func (export "run") (result i32) (i32.add (i32.const 4) (i32.wrap_i64 (call_ref %ft (ref.func %one) (drop (call %wait))))))
            """,
        )
        for ((name, body) in forms) {
            val wasm = wat(
                """
                (module
                  (type %ft (func (result i64)))
                  (import "w" "wait" (func %wait (result i32)))
                  (elem declare func %one)
                  (func %one (result i64) (i64.const 1))
                """ + body + ")",
            )
            for ((rtName, rt) in runtimes) {
                assertEquals(5L, runUnwindingEveryWait(rt, wasm, unwindAt = { false }).first, "$name $rtName")
                assertEquals(5L, runUnwindingEveryWait(rt, wasm).first, "$name $rtName")
            }
        }
    }

    /**
     * 関数の参照を、止まりうる関数への直接の `call` の引数にする形（#1059）。引数は巻き直しで読まれない（呼ばれた側が自分のローカルを戻す）ので、
     * 退避せず、巻き戻しても trap しない。null を許さない引数（`(ref $ft)`）の、参照が取られない関数は、引数の型を null を許す型に替える
     */
    private val funcArgModule by lazy {
        wat(
            """
            (module
              (type %ft (func (result i64)))
              (type %v (struct (field (ref %ft))))
              (type %s (struct (field i32)))
              (import "w" "wait" (func %wait (result i32)))
              (elem declare func %one)
              (func %one (result i64) (i64.const 1))
              (func %h (param funcref) (result i32) (call %wait))
              (func %ht (param (ref %ft)) (result i32) (call %wait))
              ;; 引数を待ち点の後で使う（呼ばれた側の生きているローカル。関数の参照は番号で退避する。#1090）
              (func %use (param %f (ref %ft)) (result i32) (i32.add (call %wait) (i32.wrap_i64 (call_ref %ft (local.get %f)))))
              (func %maybe (result i32) (call %wait))
              (func (export "a") (result i32) (call %h (ref.func %one)))
              (func (export "b") (result i32) (call %ht (ref.func %one)))
              (func (export "c") (result i32) (call %ht (struct.get %v 0 (struct.new %v (ref.func %one)))))
              (func (export "u") (result i32) (call %use (ref.func %one)))
              ;; 待ち点で一時ローカルに移した関数の参照を、止まりうるが待たなかった呼び出しの後で捨ててから、別の待ち点で待つ
              (func (export "d") (result i32)
                (struct.get %v 0 (struct.new %v (ref.func %one)))
                (call %maybe) (drop) (drop)
                (call %wait))
              ;; struct を一時ローカルに移した待ち点の後で捨ててから、別の待ち点で待つ
              (func (export "e") (result i32)
                (struct.new %s (i32.const 1)) (call %wait) (drop) (drop)
                (call %wait)))
            """,
        )
    }

    @Test
    fun `関数の参照を止まりうる関数への直接のcallの引数にする形は、引数を退避せず、巻き戻してもtrapしない`() {
        for ((name, rt) in runtimes) {
            for (debug in listOf(AsyncifyDebug.NONE, AsyncifyDebug.POISON_UNSAVED)) {
                for (entry in listOf("a", "b", "c")) {
                    val (result, unwinds, _) = runUnwindingEveryWait(rt, funcArgModule, debug, entry)
                    assertEquals(41L, result, "$name $debug $entry")
                    assertEquals(1, unwinds, "$name $debug $entry")
                }
                // 呼ばれた側が待ち点の後で使う関数の参照は、呼ばれた側が番号で退避して戻す（#1090。前は trap した）
                assertEquals(42L, runUnwindingEveryWait(rt, funcArgModule, debug, "u", unwindAt = { false }).first, "$name $debug")
                assertEquals(42L, runUnwindingEveryWait(rt, funcArgModule, debug, "u").first, "$name $debug")
            }
        }
    }

    @Test
    fun `使い終わった参照の一時ローカルは、後の待ち点で退避しない`() {
        for ((name, rt) in runtimes) {
            // 1 回目の待ち点（%maybe の中）は待たず、2 回目だけで巻き戻す。捨てた関数の参照も退避しない（#1090 の前は、退避すると trap した）
            assertEquals(41L, runUnwindingEveryWait(rt, funcArgModule, entry = "d", unwindAt = { it == 2 }).first, name)
            // 捨てた struct は、後の待ち点で参照の並びに積まない（積むと、保存の写しで殺され、GC の数え直しの根になる）
            val (result, unwinds, maxRefs) = runUnwindingEveryWait(rt, funcArgModule, entry = "e", unwindAt = { it == 2 })
            assertEquals(41L, result, name)
            assertEquals(1, unwinds, name)
            assertEquals(0, maxRefs, "$name: 捨てた struct を退避した")
            // 1 回目の待ち点では、生きている struct を積む
            assertEquals(1, runUnwindingEveryWait(rt, funcArgModule, entry = "e", unwindAt = { it == 1 }).third, name)
        }
    }

    /**
     * 参照の一時ローカルの上書き（#1059）が、巻き直しの道・呼び出しの引数の退避を壊さないことを確かめるモジュール。
     * どれも、巻き戻さなければ 5 を返す:
     * - `r1`: 結果が待ち点を含む呼び出しだけのブロックの後で、参照をスタックに持ったまま待つ（中身が空の最後のランの上書き）
     * - `r2`: 待ち点を含む構造が引数の参照を取った後で、同じ一時ローカルを使い回して別の参照を持ったまま待つ（構造の引数の上書き）
     * - `r3`: 参照が取られうる止まりうる関数 `%use`（null を許さない引数）に struct を渡す（巻き戻しで引数を null にしない）
     */
    private val tempReuseModule by lazy {
        wat(
            """
            (module
              (type %s (struct (field i32)))
              (import "w" "wait" (func %wait (result i32)))
              (func %mk (result (ref null %s)) (drop (call %wait)) (struct.new %s (i32.const 5)))
              (func %mk1 (param i32) (result (ref null %s)) (struct.new %s (local.get 0)))
              (func %use (export "use") (param %p (ref %s)) (result i32)
                (drop (call %wait))
                (struct.get %s 0 (local.get %p)))
              (func (export "r1") (result i32)
                (block (result (ref null %s)) (call %mk))
                (drop (call %wait))
                (struct.get %s 0))
              (func (export "r2") (result i32)
                (call %mk1 (i32.const 1))
                (block (param (ref null %s)) (result i32)
                  (struct.get %s 0)
                  (drop (call %wait)))
                drop
                (call %mk1 (i32.const 5))
                (drop (call %wait))
                (struct.get %s 0))
              (func (export "r3") (result i32)
                (call %use (struct.new %s (i32.const 5)))))
            """,
        )
    }

    @Test
    fun `使い回した参照の一時ローカルと、参照が取られうる関数への参照の引数は、どの待ち点で巻き戻しても元の値に戻る`() {
        for ((name, rt) in runtimes) {
            for (debug in listOf(AsyncifyDebug.NONE, AsyncifyDebug.POISON_UNSAVED)) {
                for (entry in listOf("r1", "r2", "r3")) {
                    assertEquals(5L, runUnwindingEveryWait(rt, tempReuseModule, debug, entry, unwindAt = { false }).first, "$name $debug $entry")
                    for (at in 1..2) {
                        if (entry == "r3" && at == 2) continue
                        val (result, unwinds, _) = runUnwindingEveryWait(rt, tempReuseModule, debug, entry, unwindAt = { it == at })
                        assertEquals(5L, result, "$name $debug $entry at=$at")
                        assertEquals(1, unwinds, "$name $debug $entry at=$at")
                    }
                    assertEquals(5L, runUnwindingEveryWait(rt, tempReuseModule, debug, entry).first, "$name $debug $entry all")
                }
            }
        }
    }

    /**
     * null を許さない参照（`(ref %s)`）を引数に持つ loop を、段1（燃料切れも待ち点。挿入の `FuelSites.checks` の位置に畳んだ燃料の確かめ）で
     * 燃料を 1 ずつ渡して巻き戻しながら動かす（#1059。loop の先頭の畳んだ確かめの直前のラン（`emitCondRun`）が、専用の引数ローカルを
     * `ref.as_non_null` を付けて積む形）。`run1` は `(param (ref %s))`、`run2` は `(param i32 (ref %s))` で、どちらも 1266 を返す
     */
    @Test
    fun `nullを許さない参照を引数に持つloopの先頭の畳んだ燃料の確かめで、燃料切れのたびに巻き戻しても同じ結果になる`() {
        val wasm = wat(
            """
            (module
              (type %s (struct (field (mut i32))))
              (import "w" "wait" (func %wait (result i32)))
              (func (export "run1") (result i32)
                (local %c (ref null %s))
                (local %i i32)
                (struct.new %s (i32.const 0))
                (loop %l (param (ref %s)) (result (ref %s))
                  (local.set %c)
                  (struct.set %s 0 (local.get %c) (i32.add (struct.get %s 0 (local.get %c)) (local.get %i)))
                  (local.set %i (i32.add (local.get %i) (i32.const 1)))
                  (ref.as_non_null (local.get %c))
                  (br_if %l (i32.lt_u (local.get %i) (i32.const 50))))
                (struct.get %s 0)
                (i32.add (call %wait)))
              (func (export "run2") (result i32)
                (local %c (ref null %s))
                (local %i i32)
                (i32.const 0)
                (struct.new %s (i32.const 0))
                (loop %l (param i32 (ref %s)) (result (ref %s))
                  (local.set %c)
                  (local.set %i)
                  (struct.set %s 0 (local.get %c) (i32.add (struct.get %s 0 (local.get %c)) (local.get %i)))
                  (local.set %i (i32.add (local.get %i) (i32.const 1)))
                  (local.get %i)
                  (ref.as_non_null (local.get %c))
                  (br_if %l (i32.lt_u (local.get %i) (i32.const 50)))
                  (local.set %c)
                  drop
                  (ref.as_non_null (local.get %c)))
                (struct.get %s 0)
                (i32.add (call %wait))))
            """,
        )
        val applied = Instrumentation.applyDetailed(wasm, setOf("w.wait"))
        assertTrue(applied.fuelYield, applied.fuelYieldRejection)
        assertNull(WitTool.validate(applied.bytes))
        for ((name, rt) in runtimes) {
            val module = rt.load(applied.bytes)
            for (entry in listOf("run1", "run2")) {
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
                    var result = instance.call(entry)
                    while (instance.asyncState == WasmAsyncState.UNWINDING) {
                        instance.asyncState = WasmAsyncState.REWINDING
                        instance.fuel = 1
                        result = instance.call(entry)
                    }
                    // 0 + 1 + … + 49 = 1225、+ 41
                    assertEquals(1266L, result[0], "$name $entry")
                    assertTrue(unwinds > 10, "$name $entry: $unwinds")
                    assertTrue(stack.maxRefs > 0, "$name $entry: 参照を退避していない")
                    assertTrue(stack.values.isEmpty() && stack.refs.isEmpty(), "$name $entry")
                }
            }
        }
    }

    /**
     * 参照を退避するモジュールは、参照の退避の import を足して 2 回書き換える（#1059）。2 回目の前に 1 回目の集計を捨てるので、
     * 集計は 1 回分になる: 同じ形で、参照の退避の import が要らない funcref を持つモジュール（1 回だけ書き換える）と、ランの数・畳んだ確かめの数が同じ
     */
    @Test
    fun `参照を退避するモジュールを2回書き換えても、ランと畳んだ燃料の確かめの集計は1回分`() {
        fun transformed(type: String): Asyncify.Result {
            val wasm = wat(
                """
                (module
                  (import "w" "wait" (func %wait (result i32)))
                  (func (export "run") (param %p TYPE) (result i32)
                    (local %i i32)
                    (loop %l
                      (local.set %i (i32.add (local.get %i) (i32.const 1)))
                      (br_if %l (i32.lt_u (local.get %i) (i32.const 10))))
                    (drop (call %wait))
                    (i32.add (local.get %i) (ref.is_null (local.get %p)))))
                """.replace("TYPE", type),
            )
            val metered = FuelInjector.inject(wasm)
            return Asyncify.transform(metered.bytes, setOf("w.wait"), Instrumentation.YIELD_IMPORT, metered::originalFunc, fuelSites = metered.sites)
        }
        fun imports(bytes: ByteArray): List<String> {
            val parsed = run.endive.wasm.Parser.parse(bytes)
            return (0 until parsed.importSection().importCount()).map { parsed.importSection().getImport(it).name() }
        }
        val twice = transformed("anyref")
        val once = transformed("funcref")
        assertTrue(WasmAsync.PUSH_REF in imports(twice.bytes), "anyref のモジュールを 2 回書き換えていない")
        assertTrue(WasmAsync.PUSH_REF !in imports(once.bytes))
        assertTrue(twice.foldedChecks > 0, "燃料の確かめを畳んでいない")
        assertEquals(twice.yieldSites, twice.foldedChecks)
        assertEquals(once.yieldSites, twice.yieldSites)
        assertEquals(once.foldedChecks, twice.foldedChecks)
        assertEquals(once.normalRuns, twice.normalRuns)
        assertEquals(once.savedLocals, twice.savedLocals)
    }

    /**
     * 解析が大きすぎてすべてを退避する道（`live == null`。[AsyncifyDebug.SAVE_ALL] と同じ道）でも、構造の結果の専用ローカルは退避しない（#1059）。
     * 結果が `(ref %f)`・`(ref %s)` の待ち点を含むブロックを通った後の待ち点で巻き戻しても、使い終わった参照を積まない（#1090 の前は、関数の参照なら trap した）
     */
    @Test
    fun `すべてを退避する道でも、待ち点を含むブロックの結果の専用ローカルは後の待ち点で退避しない`() {
        val wasm = wat(
            """
            (module
              (type %f (func (result i32)))
              (type %s (struct (field i32)))
              (import "w" "wait" (func %wait (result i32)))
              (elem declare func %one)
              (func %one (result i32) (i32.const 1))
              (func (export "f") (result i32)
                (drop (block (result (ref %f)) (drop (call %wait)) (ref.func %one)))
                (call %wait))
              (func (export "s") (result i32)
                (drop (block (result (ref %s)) (drop (call %wait)) (struct.new %s (i32.const 5))))
                (call %wait)))
            """,
        )
        for ((name, rt) in runtimes) {
            for (debug in AsyncifyDebug.entries) {
                for (entry in listOf("f", "s")) {
                    val (result, unwinds, maxRefs) = runUnwindingEveryWait(rt, wasm, debug, entry, unwindAt = { it == 2 })
                    assertEquals(41L, result, "$name $debug $entry")
                    assertEquals(1, unwinds, "$name $debug $entry")
                    assertEquals(0, maxRefs, "$name $debug $entry: 使い終わった参照を退避した")
                }
            }
        }
    }

    /**
     * 待ち点ごとに死んでいる参照の元のローカル（#1092）を確かめるモジュール。どれも、巻き戻さなければ（`w.wait` が 41 を返す）次を返す:
     * - `issue`: Issue の例。struct を持ち、待ち点 A の後で読み、待ち点 B の後では読まない（41）
     * - `fn`: null を許す関数の参照と、null を許さない関数の参照（`(ref %f)`）のローカルを A の後で使い、B の後では使わない（41）
     * - `retyped`: 参照の取られない関数 `%use2` の、null を許さない参照の引数（型を null を許す型に替える）を A の後で読み、B の後では読まない（41）
     * - `param`: 参照が取られうる関数 `%use` の、null を許さない参照の引数（型を替えられないので null にせず、死んでいる待ち点では印 0 だけを積む。#1151）。
     *   中身は `retyped` と同じ（41）。`viaRef`・`viaTable` は、同じ `%use` を `call_ref`・`call_indirect` で呼ぶ（41）
     * - `rewritten`: 参照が取られうる関数 `%use3` の、null を許さない参照の引数を待ち点 A の前に別の struct（7）に書き換え、A の後で読み、
     *   B・C の後では読まない（#1151。48）
     * - `ext`: 参照が取られうる関数 `%usex` の、null を許さない externref の引数（`(ref extern)`。any の階層とは積む・戻す道が違う。#1151）を
     *   A の後で読み、B の後では読まない（42）
     * - `catch`: `try_table` の catch 先でだけ読む参照（5）
     * - `loop`: loop の次の周でだけ読む参照（15）
     * - `table`: `br_table` の既定の先でだけ読む参照（6）
     */
    private val deadRefModule by lazy {
        wat(
            """
            (module
              (type %s (struct (field i32)))
              (type %f (func (param i32) (result i32)))
              (type %u (func (param (ref %s)) (result i32)))
              (type %ue (func (param (ref extern)) (result i32)))
              (tag %t)
              (import "w" "wait" (func %wait (result i32)))
              (table 1 funcref)
              (elem (i32.const 0) func %use)
              (elem declare func %one %use %use3 %usex)
              (func %one (param i32) (result i32) (local.get 0))
              (func (export "issue") (result i32)
                (local %x (ref null %s))
                (local.set %x (struct.new %s (i32.const 1)))
                (drop (call %wait))
                (drop (struct.get %s 0 (local.get %x)))
                (call %wait))
              (func (export "fn") (result i32)
                (local %r (ref null %f))
                (local %n (ref %f))
                (local.set %r (ref.func %one))
                (local.set %n (ref.func %one))
                (drop (call %wait))
                (drop (call_ref %f (i32.const 1) (local.get %r)))
                (drop (call_ref %f (i32.const 2) (local.get %n)))
                (call %wait))
              (func %use (type %u) (param %p (ref %s)) (result i32)
                (drop (call %wait))
                (drop (struct.get %s 0 (local.get %p)))
                (call %wait))
              (func %use3 (type %u) (param %p (ref %s)) (result i32)
                (local %v i32)
                (local.set %p (struct.new %s (i32.const 7)))
                (drop (call %wait))
                (local.set %v (struct.get %s 0 (local.get %p)))
                (drop (call %wait))
                (i32.add (local.get %v) (call %wait)))
              (func %use2 (param %p (ref %s)) (result i32)
                (drop (call %wait))
                (drop (struct.get %s 0 (local.get %p)))
                (call %wait))
              (func %usex (type %ue) (param %p (ref extern)) (result i32)
                (local %v i32)
                (drop (call %wait))
                (local.set %v (struct.get %s 0 (ref.cast (ref %s) (any.convert_extern (local.get %p)))))
                (i32.add (local.get %v) (call %wait)))
              (func (export "ext") (result i32) (call %usex (extern.convert_any (struct.new %s (i32.const 1)))))
              (func (export "param") (result i32) (call %use (struct.new %s (i32.const 1))))
              (func (export "viaRef") (result i32) (call_ref %u (struct.new %s (i32.const 1)) (ref.func %use)))
              (func (export "viaTable") (result i32) (call_indirect (type %u) (struct.new %s (i32.const 1)) (i32.const 0)))
              (func (export "rewritten") (result i32) (call %use3 (struct.new %s (i32.const 1))))
              (func (export "retyped") (result i32) (call %use2 (struct.new %s (i32.const 1))))
              (func %waitThrow (drop (call %wait)) (throw %t))
              (func (export "catch") (result i32)
                (local %x (ref null %s))
                (local.set %x (struct.new %s (i32.const 5)))
                (block %h
                  (try_table (catch %t %h)
                    (call %waitThrow))
                  (return (i32.const 0)))
                (struct.get %s 0 (local.get %x)))
              (func (export "loop") (result i32)
                (local %x (ref null %s))
                (local %i i32)
                (local %sum i32)
                (local.set %x (struct.new %s (i32.const 5)))
                (loop %l
                  (local.set %sum (i32.add (local.get %sum) (struct.get %s 0 (local.get %x))))
                  (drop (call %wait))
                  (local.set %i (i32.add (local.get %i) (i32.const 1)))
                  (br_if %l (i32.lt_u (local.get %i) (i32.const 3))))
                (local.get %sum))
              (func (export "table") (result i32)
                (local %x (ref null %s))
                (local %y (ref null %s))
                (local.set %x (struct.new %s (i32.const 5)))
                (local.set %y (struct.new %s (i32.const 6)))
                (block %b
                  (block %a
                    (br_table %a %b (i32.and (call %wait) (i32.const 1))))
                  (return (struct.get %s 0 (local.get %x))))
                (struct.get %s 0 (local.get %y))))
            """,
        )
    }

    @Test
    fun `待ち点の後で死んでいる参照のローカルは、その待ち点で巻き戻しても参照の並びに積まない`() {
        for ((name, rt) in runtimes) {
            // B だけで巻き戻すと、死んでいる struct を積まない（#1092 の前の形は積む）
            val (result, unwinds, maxRefs) = runUnwindingEveryWait(rt, deadRefModule, entry = "issue", unwindAt = { it == 2 })
            assertEquals(41L, result, name)
            assertEquals(1, unwinds, name)
            assertEquals(0, maxRefs, "$name: 待ち点 B の後で死んでいる struct を退避した")
            assertEquals(1, runUnwindingEveryWait(rt, deadRefModule, AsyncifyDebug.KEEP_DEAD_REFS, "issue", unwindAt = { it == 2 }).third, name)
            // A では生きているので積む
            assertEquals(1, runUnwindingEveryWait(rt, deadRefModule, entry = "issue", unwindAt = { it == 1 }).third, name)
            // 参照の取られない関数の、null を許さない参照の引数（型を替えたもの）も、B では積まない
            assertEquals(0, runUnwindingEveryWait(rt, deadRefModule, entry = "retyped", unwindAt = { it == 2 }).third, name)
            assertEquals(1, runUnwindingEveryWait(rt, deadRefModule, AsyncifyDebug.KEEP_DEAD_REFS, "retyped", unwindAt = { it == 2 }).third, name)
        }
    }

    @Test
    fun `参照が取られうる関数のnullを許さない引数は、死んでいる待ち点では参照の並びに積まない`() {
        for ((name, rt) in runtimes) {
            for (debug in listOf(AsyncifyDebug.NONE, AsyncifyDebug.POISON_UNSAVED)) {
                // 引数のローカルは null にできないので、B では印 0 だけを積む（#1151）。呼ぶ側の一時ローカル（直接の call の null を許さない引数、
                // call_ref・call_indirect の引数）も同じ struct を退避するので 0 にはならず、#1092 の前の形よりちょうど 1 個減る
                for (entry in listOf("param", "viaRef", "viaTable")) {
                    val (result, unwinds, maxRefs) = runUnwindingEveryWait(rt, deadRefModule, debug, entry, unwindAt = { it == 2 })
                    assertEquals(41L, result, "$name $debug $entry")
                    assertEquals(1, unwinds, "$name $debug $entry")
                    val keep = runUnwindingEveryWait(rt, deadRefModule, AsyncifyDebug.KEEP_DEAD_REFS, entry, unwindAt = { it == 2 }).third
                    assertEquals(keep - 1, maxRefs, "$name $debug $entry: 待ち点 B の後で死んでいる引数を退避した")
                    // A では生きているので積んで戻す（印 1 の道）
                    assertEquals(41L, runUnwindingEveryWait(rt, deadRefModule, debug, entry, unwindAt = { it == 1 }).first, "$name $debug $entry")
                    assertEquals(41L, runUnwindingEveryWait(rt, deadRefModule, debug, entry).first, "$name $debug $entry")
                }
                // 待ち点の前に書き換えた引数: A で巻き戻すと書き換えた値（7）を戻し、B・C で巻き戻すと積まずに、呼ぶ側の値のまま進む（読まれない）
                for ((at, label) in listOf<Pair<(Int) -> Boolean, String>>({ n: Int -> n == 1 } to "A", { n: Int -> n == 2 } to "B", { n: Int -> n == 3 } to "C", { _: Int -> true } to "すべて")) {
                    assertEquals(48L, runUnwindingEveryWait(rt, deadRefModule, debug, "rewritten", unwindAt = at).first, "$name $debug rewritten $label")
                }
                val keepB = runUnwindingEveryWait(rt, deadRefModule, AsyncifyDebug.KEEP_DEAD_REFS, "rewritten", unwindAt = { it == 2 }).third
                assertEquals(keepB - 1, runUnwindingEveryWait(rt, deadRefModule, debug, "rewritten", unwindAt = { it == 2 }).third, "$name $debug rewritten")
                assertEquals(
                    runUnwindingEveryWait(rt, deadRefModule, AsyncifyDebug.KEEP_DEAD_REFS, "rewritten", unwindAt = { it == 1 }).third,
                    runUnwindingEveryWait(rt, deadRefModule, debug, "rewritten", unwindAt = { it == 1 }).third,
                    "$name $debug rewritten A",
                )
            }
        }
    }

    @Test
    fun `参照が取られうる関数のnullを許さないexternrefの引数も、死んでいる待ち点では積まず、生きている待ち点では元の値を戻す`() {
        for ((name, rt) in runtimes) {
            for (debug in listOf(AsyncifyDebug.NONE, AsyncifyDebug.POISON_UNSAVED)) {
                assertEquals(42L, runUnwindingEveryWait(rt, deadRefModule, debug, "ext", unwindAt = { false }).first, "$name $debug")
                // A（引数が生きている。印 1 の道）・B（死んでいる。印 0 の道）・すべてで巻き戻しても結果は変わらない
                for ((at, label) in listOf<Pair<(Int) -> Boolean, String>>({ n: Int -> n == 1 } to "A", { n: Int -> n == 2 } to "B", { _: Int -> true } to "すべて")) {
                    val (result, unwinds, _) = runUnwindingEveryWait(rt, deadRefModule, debug, "ext", unwindAt = at)
                    assertEquals(42L, result, "$name $debug ext $label")
                    assertTrue(unwinds > 0, "$name $debug ext $label")
                }
                // B では、呼ぶ側の一時ローカルの分は残るので、引数の分だけ（1 個）参照が減る。A では #1092 の前の形と同じ
                val keepB = runUnwindingEveryWait(rt, deadRefModule, AsyncifyDebug.KEEP_DEAD_REFS, "ext", unwindAt = { it == 2 }).third
                assertEquals(keepB - 1, runUnwindingEveryWait(rt, deadRefModule, debug, "ext", unwindAt = { it == 2 }).third, "$name $debug ext B")
                assertEquals(
                    runUnwindingEveryWait(rt, deadRefModule, AsyncifyDebug.KEEP_DEAD_REFS, "ext", unwindAt = { it == 1 }).third,
                    runUnwindingEveryWait(rt, deadRefModule, debug, "ext", unwindAt = { it == 1 }).third,
                    "$name $debug ext A",
                )
            }
        }
    }

    @Test
    fun `待ち点の後で死んでいる関数の参照のローカルは、その待ち点で巻き戻してもtrapしない`() {
        for ((name, rt) in runtimes) {
            assertEquals(41L, runUnwindingEveryWait(rt, deadRefModule, entry = "fn", unwindAt = { false }).first, name)
            // B の後では使わないので、null にして印 0 だけを積む
            val (result, unwinds, _) = runUnwindingEveryWait(rt, deadRefModule, entry = "fn", unwindAt = { it == 2 })
            assertEquals(41L, result, name)
            assertEquals(1, unwinds, name)
            // A の後では使うので、関数の番号を値の並びに積んで戻す（#1090 の前は、退避できずに trap した）
            val (atA, unwindsA, _) = runUnwindingEveryWait(rt, deadRefModule, entry = "fn", unwindAt = { it == 1 })
            assertEquals(41L, atA, name)
            assertEquals(1, unwindsA, name)
            // 死んだ参照を null にしない形（KEEP_DEAD_REFS）でも、関数の参照は番号で積むので trap しない
            assertEquals(41L, runUnwindingEveryWait(rt, deadRefModule, AsyncifyDebug.KEEP_DEAD_REFS, "fn", unwindAt = { it == 2 }).first, name)
        }
    }

    @Test
    fun `catch先・loopの次の周・br_tableの先で読む参照は、nullにせずに巻き直しの後も元の値を読む`() {
        for ((name, rt) in runtimes) {
            for (debug in listOf(AsyncifyDebug.NONE, AsyncifyDebug.POISON_UNSAVED)) {
                for ((entry, expected) in listOf("catch" to 5L, "loop" to 15L, "table" to 6L)) {
                    assertEquals(expected, runUnwindingEveryWait(rt, deadRefModule, debug, entry, unwindAt = { false }).first, "$name $debug $entry")
                    val (result, unwinds, maxRefs) = runUnwindingEveryWait(rt, deadRefModule, debug, entry)
                    assertEquals(expected, result, "$name $debug $entry")
                    assertTrue(unwinds > 0 && maxRefs > 0, "$name $debug $entry")
                }
            }
        }
    }

    /**
     * [locals] 個の struct のローカルを作り、[sites] 個の待ち点を並べ、待ち点 k の後で `readAfter(k)` のローカルを読む `run`（7 を返す）
     */
    private fun manyDeadRefs(locals: Int, sites: Int, readAfter: (Int) -> IntRange): ByteArray {
        val sb = StringBuilder()
        sb.append("(module (type %s (struct (field i32))) (import \"w\" \"wait\" (func %wait (result i32)))\n")
        sb.append("(func (export \"run\") (result i32)\n")
        repeat(locals) { sb.append("(local (ref null %s))") }
        sb.append('\n')
        repeat(locals) { sb.append("(local.set $it (struct.new %s (i32.const 1)))") }
        sb.append('\n')
        for (k in 0 until sites) {
            sb.append("(drop (call %wait))")
            for (i in readAfter(k)) sb.append("(drop (struct.get %s 0 (local.get $i)))")
            sb.append('\n')
        }
        sb.append("(i32.const 7)))")
        return wat(sb.toString())
    }

    @Test
    fun `待ち点ごとの生存と、nullにする集合の大きさの上限を超えた関数は、今までの形に戻り、出力は決定的`() {
        val rt = EndiveRuntime(compile = false)
        // 待ち点 k の後で k 番目のローカルだけを読む: 待ち点 k で死んでいるのは 0 .. k-1。集合の大きさの和は n(n-1)/2、範囲は n-1 個（1 個を 2 と数える）で、
        // 62 は 1891 + 122 = 2013 で上限 2048 の内、63 は 1953 + 124 = 2077 で外
        val small = manyDeadRefs(62, 62) { it..it }
        val large = manyDeadRefs(63, 63) { it..it }
        // 待ち点 0 の後ですべてを読み、ほかの待ち点ではすべてが死んでいる（集合は 1 つで、大きさは 2000 で上限の内）。待ち点の数 × 組の数（32）が上限の内か外か
        val fewSites = manyDeadRefs(2000, 2000) { if (it == 0) 0 until 2000 else IntRange.EMPTY }
        val manySites = manyDeadRefs(2000, 2100) { if (it == 0) 0 until 2000 else IntRange.EMPTY }
        for ((wasm, sites, expectedRefs) in listOf(Triple(small, 62, 1), Triple(large, 63, 63), Triple(fewSites, 2000, 0), Triple(manySites, 2100, 2000))) {
            val a = Asyncify.transform(wasm, setOf("w.wait")).bytes
            assertTrue(a.contentEquals(Asyncify.transform(wasm, setOf("w.wait")).bytes), "同じ入力の出力が違う（$sites）")
            // 最後の待ち点だけで巻き戻す
            val (result, unwinds, maxRefs) = runUnwindingEveryWait(rt, wasm, unwindAt = { it == sites })
            assertEquals(7L, result, "$sites")
            assertEquals(1, unwinds, "$sites")
            assertEquals(expectedRefs, maxRefs, "$sites")
        }
    }

    @Test
    fun `nullにする集合の大きさの上限の内の関数は、コンパイルありでもインタプリタに回らない`() {
        // 集合の和で上限（2048）の内で最大の形。#1092 の前の形（KEEP_DEAD_REFS）と同じく、JVM のメソッドの上限に当たらない。
        // 上限を決めた測定では、200 個・和 約 2 万の形が、足した後にインタプリタに回った（ADR 0329 の「追記（#1092）」）
        val wasm = manyDeadRefs(62, 62) { it..it }
        for (debug in listOf(AsyncifyDebug.KEEP_DEAD_REFS, AsyncifyDebug.NONE)) {
            assertTrue(interpretedFunctions(EndiveRuntime().load(transformed(wasm, debug))).isEmpty(), "$debug")
        }
    }

    private fun transformed(wasm: ByteArray, debug: AsyncifyDebug): ByteArray = Asyncify.transform(wasm, setOf("w.wait"), debug = debug).bytes

    /** 参照のローカル 1 つを待ち点 0 の後でだけ読み、ほかの [sites] - 1 個の待ち点ではすべてで死んでいる形（集合 1 つ・範囲 1 つ） */
    private fun oneDeadRefAtManySites(sites: Int): ByteArray = manyDeadRefs(1, sites) { if (it == 0) 0..0 else IntRange.EMPTY }

    @Test
    fun `nullにする出口の大きさは待ち点の数に比例しない`() {
        // 待ち点の数だけ行き先を持つ br_table にすると、JVM の tableswitch が待ち点 1 つに 4 バイト足され、#1092 の前はコンパイルできた
        // 待ち点の多い関数がインタプリタに回った（待ち点 926 から 980 個のこの形。ADR 0329 の「追記（#1092）」）。範囲の確かめにして、足す量を一定にする
        val added = listOf(100, 900).map { n ->
            val wasm = oneDeadRefAtManySites(n)
            transformed(wasm, AsyncifyDebug.NONE).size - transformed(wasm, AsyncifyDebug.KEEP_DEAD_REFS).size
        }
        assertTrue(added[0] > 0, "$added")
        assertEquals(added[0], added[1], "待ち点の数で足す量が変わった: $added")
    }

    @Test
    fun `待ち点の多い関数で、nullにする形がコンパイルできる待ち点の数は、#1092の前の形からほとんど減らない`() {
        // #1092 の前の形（KEEP_DEAD_REFS）と null にする形のそれぞれで、コンパイルできる最大の待ち点の数を探して比べる
        // （Endive の版でこの数は変わるので、数を決め打ちしない）。足すもの（範囲の確かめ 1 つと null にする値 1 つ）は待ち点の数に比例しないので、
        // 差は待ち点 1 つ分（巻き直しのコードがおよそ 70 バイト）ほどに収まる。待ち点の数だけ行き先を持つ br_table の形では、980 個と 925 個で 55 個減った
        // （上限のぎりぎりの関数は、足すものがある限り押し出されうる。ADR 0329 の「追記（#1092）」）
        fun maxCompiling(debug: AsyncifyDebug): Int {
            fun compiles(n: Int) = interpretedFunctions(EndiveRuntime().load(transformed(oneDeadRefAtManySites(n), debug))).isEmpty()
            var lo = 2
            var hi = 1 shl 13
            assertTrue(compiles(lo) && !compiles(hi), "$debug: 探す範囲 $lo..$hi の外")
            while (hi - lo > 1) {
                val mid = (lo + hi) / 2
                if (compiles(mid)) lo = mid else hi = mid
            }
            return lo
        }
        val before = maxCompiling(AsyncifyDebug.KEEP_DEAD_REFS)
        val after = maxCompiling(AsyncifyDebug.NONE)
        assertTrue(after in before - 2..before, "#1092 の前は待ち点 $before 個までコンパイルできたのに、null にする形は $after 個まで")
    }
}
