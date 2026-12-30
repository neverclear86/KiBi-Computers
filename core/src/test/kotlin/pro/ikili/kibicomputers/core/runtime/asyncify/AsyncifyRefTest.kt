package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.WasmAsync
import pro.ikili.kibicomputers.core.runtime.WasmFunctionType
import pro.ikili.kibicomputers.core.runtime.WasmInstance
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmValueType
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.endive.callWithRefs
import pro.ikili.kibicomputers.core.runtime.endive.isCompiled
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import pro.ikili.kibicomputers.engine.endive.wasm.Parser

/**
 * 待ち点をまたぐ参照の退避（func・extern・exn の系統の、null を許す参照。#1059・#1090・#1092・#1174・#1305）。
 * WasmGC・型付き関数参照は読み込みで断る（#1272）ので、変換が扱う参照はこれだけ。動かすものは、コンパイルありとインタプリタだけの両方で確かめる
 */
class AsyncifyRefTest {
    private val runtimes = listOf("コンパイルあり" to EndiveRuntime(), "インタプリタだけ" to EndiveRuntime(compile = false))

    /** `%` を `$` に直して WAT を読む */
    private fun wat(text: String): ByteArray = WitTool.wat(text.trimIndent().replace('%', '$'))

    private fun importNames(bytes: ByteArray): List<String> {
        val imports = Parser.parse(bytes).importSection()
        return (0 until imports.importCount()).map { imports.getImport(it).name() }
    }

    /**
     * [wasm] を `w.wait` を止まりうる import として変換して動かし、(結果, 巻き戻した回数, 退避先の参照の最大の数) を返す。
     * `w.wait` は呼ばれるたびに巻き戻し（[unwindAt] が、巻き直しでない何回目の呼び出しかを受けて `false` なら巻き戻さずに 41 を返す）、巻き直しで着いたら 41 を返す。
     * [tamper] は、巻き直しの前に退避先を見る・書き換える
     */
    private fun runUnwindingEveryWait(
        runtime: EndiveRuntime,
        wasm: ByteArray,
        debug: AsyncifyDebug = AsyncifyDebug.NONE,
        entry: String = "run",
        tamper: (SaveStack) -> Unit = {},
        unwindAt: (Int) -> Boolean = { true },
    ): Triple<Long, Int, Int> {
        val transformed = Asyncify.transform(wasm, setOf("w.wait"), debug = debug).bytes
        assertNull(WitTool.validate(transformed), "変換の出力が検証に通らない")
        val module = runtime.load(transformed)
        val stack = SaveStack()
        var unwinds = 0
        var calls = 0
        val config = WasmInstanceConfig.builder()
            .waitImport(stack, unwind = { unwindAt(++calls).also { if (it) unwinds++ } }) { 41 }
            .asyncStack(stack)
            .build()
        return module.instantiate(config).use { instance ->
            val result = instance.callRewinding(entry) { tamper(stack) }
            assertTrue(stack.values.isEmpty() && stack.refs.isEmpty())
            Triple(result[0], unwinds, stack.maxRefs)
        }
    }

    /**
     * 参照が待ち点をまたぐ形を並べたモジュール。出口と結果は [shapeExpected]。exnref は `%mk`（値を持つ例外を作る）と `%get`（投げ直して値を取り出す）で、
     * 戻した参照が元の例外かを値で確かめる
     */
    private val shapesModule by lazy {
        wat(
            """
            (module
              $EXN_PRELUDE
              (type %ft (func (result i32)))
              (table 2 funcref)
              (elem (i32.const 1) func %use)
              (elem declare func %seven %eight)
              (func %seven (result i32) (i32.const 7))
              (func %eight (result i32) (i32.const 8))
              (func %callee (param funcref i32) (result i32)
                (table.set (i32.const 0) (local.get 0))
                (i32.add (local.get 1) (call_indirect (type %ft) (i32.const 0))))
              ;; ref.func の値が待ち点をまたいで、表・引数・ブロックの結果・select・ローカルに届く
              (func (export "tableSet") (result i32)
                (i32.const 0) (ref.func %seven) (drop (call %wait)) (table.set 0)
                (call_indirect (type %ft) (i32.const 0)))
              (func (export "argument") (result i32) (call %callee (ref.func %seven) (call %wait)))
              (func (export "blockResult") (result i32)
                (block (result funcref) (ref.func %seven) (drop (call %wait)))
                (i32.const 1) (call %callee))
              (func (export "select") (result i32)
                (ref.func %seven) (ref.func %eight) (i32.sub (call %wait) (i32.const 41))
                (select (result funcref))
                (i32.const 0) (call %callee))
              (func (export "local") (result i32) (local %f funcref) (local %n funcref)
                (local.set %f (ref.func %seven))
                (drop (call %wait))
                (i32.add (call %callee (local.get %f) (i32.const 0)) (i32.mul (i32.const 10) (ref.is_null (local.get %n)))))
              ;; いつも null の型（nofunc・noextern・noexn）
              (func (export "bottoms") (result i32) (local %f nullfuncref) (local %e nullexternref) (local %x nullexnref)
                (drop (call %wait))
                (i32.add (ref.is_null (local.get %f)) (i32.add (ref.is_null (local.get %e)) (ref.is_null (local.get %x)))))
              ;; 分岐に運ぶ値が部分型のとき、落ちる側はラベルの型（上位の型）になる
              (func %subtype (param %p nullfuncref) (param %c i32) (result i32)
                (ref.is_null
                  (block %l (result funcref)
                    (br_if %l (local.get %p) (local.get %c))
                    (drop (call %wait)))))
              (func (export "subtypeStay") (result i32) (call %subtype (ref.null nofunc) (i32.const 0)))
              ;; exnref: ローカル、オペランドスタック、止まりうる関数の引数と結果
              (func %echo (param %e exnref) (result exnref) (drop (call %wait)) (local.get %e))
              (func (export "exn") (result i32) (local %a exnref)
                (local.set %a (call %mk (i32.const 40)))
                (call %mk (i32.const 2))
                (drop (call %wait))
                (i32.add (call %get) (call %get (call %echo (local.get %a)))))
              ;; 関数の結果と block の結果へのラベル
              (func %toResult (param %e exnref) (param %c i32) (result exnref)
                (drop (call %wait))
                (drop (call %get (br_if 0 (local.get %e) (local.get %c))))
                (call %mk (i32.const 5)))
              (func (export "branch") (result i32)
                (i32.add
                  (call %get (call %toResult (call %mk (i32.const 30)) (i32.const 1)))
                  (call %get (call %toResult (call %mk (i32.const 30)) (i32.const 0)))))
              ;; 参照を引数・結果に持つ loop・if
              (func (export "loop") (result i32) (local %e exnref) (local %n i32)
                (call %mk (i32.const 9))
                (loop %l (param exnref) (result exnref)
                  (local.set %e)
                  (drop (call %wait))
                  (local.set %n (i32.add (local.get %n) (i32.const 1)))
                  (br_if %l (local.get %e) (i32.lt_u (local.get %n) (i32.const 3))))
                (i32.add (call %get) (local.get %n)))
              (func %choose (param %c i32) (result i32)
                (call %mk (i32.const 10)) (local.get %c)
                (if (param exnref) (result exnref)
                  (then (drop (call %wait)))
                  (else (drop (call %wait)) (drop) (call %mk (i32.const 20))))
                (call %get))
              (func (export "if") (result i32) (i32.add (call %choose (i32.const 1)) (call %choose (i32.const 0))))
              ;; try_table の中の待ち点と、参照の結果の再帰・複数の結果
              (func (export "try") (result i32)
                (block %h (result i32 exnref)
                  (try_table (catch_ref %t %h) (drop (call %wait)) (throw %t (i32.const 11)))
                  (unreachable))
                (drop (call %wait))
                (call %get) (i32.add))
              (func %rec (param %n i32) (result exnref)
                (drop (call %wait))
                (if (result exnref) (i32.eqz (local.get %n))
                  (then (call %mk (i32.const 0)))
                  (else (call %mk (i32.add (call %get (call %rec (i32.sub (local.get %n) (i32.const 1)))) (local.get %n))))))
              (func (export "rec") (result i32) (call %get (call %rec (i32.const 3))))
              (func %two (result exnref funcref) (drop (call %wait)) (call %mk (i32.const 1)) (ref.func %seven))
              (func (export "two") (result i32) (call %two) (i32.const 0) (call %callee) (drop) (call %get))
              ;; 結果が待ち点を含む呼び出しだけのブロックの後で、参照をスタックに持ったまま待つ（中身が空の最後のランの上書き）
              (func %mkWait (result exnref) (drop (call %wait)) (call %mk (i32.const 5)))
              (func (export "emptyRun") (result i32) (block (result exnref) (call %mkWait)) (drop (call %wait)) (call %get))
              ;; 待ち点を含む構造が引数の参照を取った後で、同じ一時ローカルを使い回す（構造の引数の上書き）
              (func (export "reuse") (result i32)
                (call %mk (i32.const 1))
                (block (param exnref) (result i32) (call %get) (drop (call %wait)))
                drop
                (call %mk (i32.const 5)) (drop (call %wait)) (call %get))
              ;; 参照の引数を持つ関数への call_indirect（待ち点の後で引数を読む）
              (func %use (param %e exnref) (result i32) (drop (call %wait)) (call %get (local.get %e)))
              (func (export "indirect") (result i32) (call_indirect (param exnref) (result i32) (call %mk (i32.const 6)) (i32.const 1))))
            """,
        )
    }

    private val shapeExpected = mapOf(
        "tableSet" to 7L, "argument" to 48L, "blockResult" to 8L, "select" to 8L, "local" to 17L, "bottoms" to 3L, "subtypeStay" to 1L,
        "exn" to 42L, "branch" to 35L, "loop" to 12L, "if" to 30L, "try" to 22L, "rec" to 6L, "two" to 1L, "emptyRun" to 5L, "reuse" to 5L, "indirect" to 6L,
    )

    @Test
    fun `関数の参照とexnrefは、どの形で待ち点をまたいでも、どの待ち点で巻き戻しても元の値に戻る`() {
        for ((name, rt) in runtimes) {
            for ((entry, expected) in shapeExpected) {
                assertEquals(expected, runUnwindingEveryWait(rt, shapesModule, entry = entry, unwindAt = { false }).first, "$name $entry")
                for (debug in AsyncifyDebug.entries) {
                    val (result, unwinds, _) = runUnwindingEveryWait(rt, shapesModule, debug, entry)
                    assertEquals(expected, result, "$name $debug $entry")
                    assertTrue(unwinds > 0, "$name $debug $entry")
                }
                for (at in 1..3) assertEquals(expected, runUnwindingEveryWait(rt, shapesModule, entry = entry, unwindAt = { it == at }).first, "$name $entry at=$at")
            }
        }
    }

    @Test
    fun `燃料切れの巻き戻し（段1）でも、参照が待ち点をまたぐ形は同じ結果になる`() {
        val applied = Instrumentation.applyDetailed(shapesModule, setOf("w.wait"))
        assertTrue(applied.fuelYield, applied.fuelYieldRejection)
        assertNull(WitTool.validate(applied.bytes))
        for ((name, rt) in runtimes) {
            val module = rt.load(applied.bytes)
            for ((entry, expected) in shapeExpected) {
                val stack = SaveStack()
                val handler = FuelUnwinder(grant = 1)
                val config = WasmInstanceConfig.builder()
                    .hostFunction("w", "wait", WasmFunctionType.of(emptyList(), listOf(WasmValueType.I32))) { _, _ -> longArrayOf(41) }
                    .asyncStack(stack)
                    .fuel(0, handler)
                    .build()
                module.instantiate(config).use { instance ->
                    assertEquals(expected, instance.callRewinding(entry, fuel = 1)[0], "$name $entry")
                    assertTrue(handler.unwinds > 0, "$name $entry")
                    assertTrue(stack.isEmpty, "$name $entry")
                }
            }
        }
    }

    @Test
    fun `退避のimportは、その種類の参照を退避するモジュールにだけ足す`() {
        fun added(type: String): Set<String> = importNames(
            Asyncify.transform(
                wat("(module (import \"w\" \"wait\" (func %wait (result i32))) (func (export \"run\") (param %p $type) (result i32) (drop (call %wait)) (ref.is_null (local.get %p))))"),
                setOf("w.wait"),
            ).bytes,
        ).toSet() - setOf("wait", WasmAsync.PUSH, WasmAsync.POP, WasmAsync.PUSH_SITE)
        for (type in listOf("externref", "nullexternref")) assertEquals(setOf(WasmAsync.PUSH_REF, WasmAsync.POP_REF), added(type), type)
        for (type in listOf("funcref", "nullfuncref")) assertEquals(setOf(WasmAsync.PUSH_FUNC, WasmAsync.POP_FUNC), added(type), type)
        assertEquals(setOf(WasmAsync.PUSH_EXN, WasmAsync.POP_EXN), added("exnref"))
        assertEquals(emptySet<String>(), added("nullexnref"), "noexn はいつも null なので、何も積まない")
    }

    /** externref の引数を 2 つ持ったまま待ち、渡し直した方を返す（ゲストは null でない externref を作れないので、呼ぶ側が渡す） */
    private val externModule by lazy {
        wat(
            """
            (module
              (import "w" "wait" (func %wait (result i32)))
              (func %inner (param %a externref) (param %b externref) (result externref)
                (drop (call %wait))
                (if (result externref) (ref.is_null (local.get %a)) (then (local.get %a)) (else (local.get %b))))
              (func (export "run") (param %a externref) (param %b externref) (result externref)
                (local.get %b)
                (drop (call %inner (local.get %a) (local.get %b)))
                (drop (call %wait))))
            """,
        )
    }

    private fun runExtern(runtime: EndiveRuntime, a: Any?, b: Any?, debug: AsyncifyDebug = AsyncifyDebug.NONE, tamper: (SaveStack) -> Unit = {}): Any? {
        val stack = SaveStack()
        val config = WasmInstanceConfig.builder().waitImport(stack) { 41 }.asyncStack(stack).build()
        return runtime.load(Asyncify.transform(externModule, setOf("w.wait"), debug = debug).bytes).instantiate(config).use { instance ->
            instance.rewinding({ null }, { tamper(stack) }) { callWithRefs(instance, "run", LongArray(2), arrayOf(a, b)) }
                .also { assertTrue(stack.isEmpty) }.refs()?.getOrNull(0)
        }
    }

    @Test
    fun `externrefは、nullでもnullでなくても、同じ参照に戻る`() {
        val a = Any()
        val b = Any()
        for ((name, rt) in runtimes) {
            for (debug in AsyncifyDebug.entries) {
                assertSame(b, runExtern(rt, a, b, debug), "$name $debug")
                assertNull(runExtern(rt, a, null, debug), "$name $debug")
            }
        }
    }

    @Test
    fun `取り出した参照が例外の参照なら、externrefの退避のimportは実行を止める`() {
        var exn: Any? = null
        runUnwindingEveryWait(EndiveRuntime(), shapesModule, entry = "exn", tamper = { if (it.refs.isNotEmpty()) exn = it.refs[0] })
        val e = assertThrows<IllegalStateException> { runExtern(EndiveRuntime(), Any(), Any()) { it.refs[0] = checkNotNull(exn) } }
        assertTrue(e.message!!.contains("async_pop_ref と合わない"), e.message)
    }

    @Test
    fun `関数の参照は番号で退避し、取り出した値が関数の数の範囲になければ実行を止め、0ならnullに戻す`() {
        for ((name, rt) in runtimes) {
            // 並びは [表の要素の番号, 関数の参照, 待ち点の番号]
            var seen = -1L
            val (result, _, maxRefs) = runUnwindingEveryWait(rt, shapesModule, entry = "tableSet", tamper = { seen = it.values[1] })
            assertEquals(7L, result, name)
            assertTrue(seen > 0, "$name: 関数の参照を番号 + 1 で積んでいない: $seen")
            assertEquals(0, maxRefs, "$name: 関数の参照を参照の並びに積んだ")
            for (bad in listOf(1_000_000L, -5L)) {
                val e = assertThrows<Throwable>(name) { runUnwindingEveryWait(rt, shapesModule, entry = "tableSet", tamper = { it.values[1] = bad }) }
                assertTrue(generateSequence(e) { it.cause }.any { it.message?.contains("範囲にない") == true }, "$name: $e")
            }
            // 0 は null（表に null が入り、call_indirect が trap する）
            assertThrows<WasmTrapException>(name) { runUnwindingEveryWait(rt, shapesModule, entry = "tableSet", tamper = { it.values[1] = 0 }) }
        }
    }

    /**
     * 参照を退避するモジュールは、退避の import を足して 2 回書き換える（#1059）。2 回目の前に 1 回目の集計を捨てるので、集計は 1 回分になる:
     * 同じ形で、退避の import が要らない noexn を持つモジュール（1 回だけ書き換える）と、ランの数・畳んだ確かめの数が同じ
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
            return Instrumentation.transformStage1(FuelInjector.inject(wasm), setOf("w.wait"))
        }
        val once = transformed("nullexnref")
        for (type in listOf("externref", "funcref", "exnref")) {
            val twice = transformed(type)
            assertTrue(importNames(twice.bytes).size == importNames(once.bytes).size + 2, "$type のモジュールを 2 回書き換えていない")
            assertTrue(twice.foldedChecks > 0, "燃料の確かめを畳んでいない")
            assertEquals(twice.yieldSites, twice.foldedChecks)
            assertEquals(once.yieldSites, twice.yieldSites)
            assertEquals(once.foldedChecks, twice.foldedChecks)
            assertEquals(once.normalRuns, twice.normalRuns)
            assertEquals(once.savedLocals, twice.savedLocals)
        }
    }

    /**
     * 待ち点ごとに死んでいる参照の元のローカル（#1092）と、使い終わった一時ローカルを確かめるモジュール。結果は、巻き戻さなければ:
     * - `issue`: 待ち点 A の後で読み、B の後では読まない（41）。`param`・`viaTable` は、それを引数でする関数を直接・表から呼ぶ（41）
     * - `temp`: 待ち点の前にスタックにあり、後で捨てる（41）。`result`: 待ち点を含むブロックの結果を捨ててから待つ（41）
     * - `catch`・`loop`・`table`: catch 先（5）・次の周（15）・`br_table` の先（6）でだけ読む
     */
    private val deadRefModule by lazy {
        wat(
            """
            (module
              $EXN_PRELUDE
              (tag %u)
              (table funcref (elem %use))
              (func (export "issue") (result i32) (local %x exnref)
                (local.set %x (call %mk (i32.const 1)))
                (drop (call %wait))
                (drop (call %get (local.get %x)))
                (call %wait))
              (func %use (param %x exnref) (result i32)
                (drop (call %wait))
                (drop (call %get (local.get %x)))
                (call %wait))
              (func (export "param") (result i32) (call %use (call %mk (i32.const 1))))
              (func (export "viaTable") (result i32) (call_indirect (param exnref) (result i32) (call %mk (i32.const 1)) (i32.const 0)))
              (func (export "temp") (result i32) (call %mk (i32.const 1)) (call %wait) (drop) (drop) (call %wait))
              (func (export "result") (result i32) (drop (block (result exnref) (drop (call %wait)) (call %mk (i32.const 1)))) (call %wait))
              (func %waitThrow (drop (call %wait)) (throw %u))
              (func (export "catch") (result i32) (local %x exnref)
                (local.set %x (call %mk (i32.const 5)))
                (block %h (try_table (catch %u %h) (call %waitThrow)) (return (i32.const 0)))
                (call %get (local.get %x)))
              (func (export "loop") (result i32) (local %x exnref) (local %i i32) (local %sum i32)
                (local.set %x (call %mk (i32.const 5)))
                (loop %l
                  (local.set %sum (i32.add (local.get %sum) (call %get (local.get %x))))
                  (drop (call %wait))
                  (local.set %i (i32.add (local.get %i) (i32.const 1)))
                  (br_if %l (i32.lt_u (local.get %i) (i32.const 3))))
                (local.get %sum))
              (func (export "table") (result i32) (local %x exnref) (local %y exnref)
                (local.set %x (call %mk (i32.const 5)))
                (local.set %y (call %mk (i32.const 6)))
                (block %b
                  (block %a (br_table %a %b (i32.and (call %wait) (i32.const 1))))
                  (return (call %get (local.get %x))))
                (call %get (local.get %y))))
            """,
        )
    }

    @Test
    fun `待ち点の後で死んでいる参照は、その待ち点で巻き戻しても参照の並びに積まない`() {
        for ((name, rt) in runtimes) {
            fun refs(entry: String, at: Int, debug: AsyncifyDebug = AsyncifyDebug.NONE): Int {
                val (result, unwinds, maxRefs) = runUnwindingEveryWait(rt, deadRefModule, debug, entry, unwindAt = { it == at })
                assertEquals(41L, result, "$name $debug $entry")
                assertEquals(1, unwinds, "$name $debug $entry")
                return maxRefs
            }
            for (entry in listOf("issue", "param")) {
                assertEquals(1, refs(entry, at = 1), "$name $entry: 生きている")
                assertEquals(0, refs(entry, at = 2), "$name $entry: 死んでいる")
                // #1092 の前の形は積む
                assertEquals(1, refs(entry, at = 2, AsyncifyDebug.KEEP_DEAD_REFS), "$name $entry")
            }
            // call_indirect の引数は、巻き直しで同じ関数を呼び直すのに要るので、呼ぶ側が持つ分は残る
            assertEquals(1, refs("viaTable", at = 2), name)
            assertEquals(2, refs("viaTable", at = 2, AsyncifyDebug.KEEP_DEAD_REFS), name)
            assertEquals(1, refs("temp", at = 1), name)
            assertEquals(0, refs("temp", at = 2), "$name: 使い終わった一時ローカルを退避した")
            // 構造の結果の専用ローカルは、すべてを退避する道でも退避しない
            for (debug in AsyncifyDebug.entries) assertEquals(0, refs("result", at = 2, debug), "$name $debug")
        }
    }

    @Test
    fun `catch先・loopの次の周・br_tableの先で読む参照は、nullにせずに巻き直しの後も元の値を読む`() {
        for ((name, rt) in runtimes) {
            for (debug in listOf(AsyncifyDebug.NONE, AsyncifyDebug.POISON_UNSAVED)) {
                for ((entry, expected) in listOf("catch" to 5L, "loop" to 15L, "table" to 6L)) {
                    val (result, unwinds, maxRefs) = runUnwindingEveryWait(rt, deadRefModule, debug, entry)
                    assertEquals(expected, result, "$name $debug $entry")
                    assertTrue(unwinds > 0 && maxRefs > 0, "$name $debug $entry")
                }
            }
        }
    }

    /**
     * モジュール（lua.wasm と標準 OS のすべてのコマンド）は、変換しても参照の退避の import を足さず、変換の出力が検証に通る
     */
    @Test
    fun `lua・標準OSのコマンドには、参照の退避のimportを足さず、出力は検証に通る`() {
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
                val parsed = Parser.parse(out)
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

    /**
     * [locals] 個の exnref のローカルを作り、[sites] 個の待ち点を並べ、待ち点 k の後で `readAfter(k)` のローカルを読む `run`（7 を返す）
     */
    private fun manyDeadRefs(locals: Int, sites: Int, readAfter: (Int) -> IntRange): ByteArray {
        val sb = StringBuilder()
        sb.append("(module $EXN_PRELUDE\n")
        sb.append("(func (export \"run\") (result i32)\n")
        repeat(locals) { sb.append("(local exnref)") }
        sb.append('\n')
        repeat(locals) { sb.append("(local.set $it (call %mk (i32.const 1)))") }
        sb.append('\n')
        for (k in 0 until sites) {
            sb.append("(drop (call %wait))")
            for (i in readAfter(k)) sb.append("(drop (ref.is_null (local.get $i)))")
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
    fun `nullにする集合の大きさの上限の内の関数は、コンパイルできる`() {
        // 集合の和で上限（2048）の内で最大の形。#1092 の前の形（KEEP_DEAD_REFS）と同じく、JVM のメソッドの上限に当たらない。
        // 上限を決めた測定では、200 個・和 約 2 万の形が、足した後にインタプリタに回った（ADR 0329 の「追記（#1092）」）
        val wasm = manyDeadRefs(62, 62) { it..it }
        for (debug in listOf(AsyncifyDebug.KEEP_DEAD_REFS, AsyncifyDebug.NONE)) {
            assertTrue(isCompiled(EndiveRuntime().load(transformed(wasm, debug))), "$debug")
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
            fun compiles(n: Int) = isCompiled(EndiveRuntime().load(transformed(oneDeadRefAtManySites(n), debug)))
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

    // --- 読み込みの確かめ ---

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
        assertThrows<WasmLoadException> { EndiveRuntime().load(asyncModule("""$pushFunc (import "kibi" "async_pop_func" (func (result externref)))""")) }
        assertThrows<WasmLoadException> { EndiveRuntime().load(WitTool.wat("(module $pushFunc $popFunc (func (export \"f\")))")) }
        // 予約した名前なので、変換の入力が使っていたら断る
        for (imp in listOf(pushFunc, popFunc)) {
            assertThrows<WasmLoadException>(imp) { Asyncify.transform(WitTool.wat("(module $imp (func (export \"f\")))"), emptySet()) }
        }
        // import は実行の側に見せない
        val module = EndiveRuntime().load(Asyncify.transform(shapesModule, setOf("w.wait")).bytes)
        assertTrue(module.imports.none { it.module == WasmAsync.IMPORT_MODULE }, "${module.imports}")
    }

    @Test
    fun `燃料の挿入と変換は、構造の確認を通さなくても、WasmGC・型付き関数参照を断る`() {
        for (fields in listOf(
            "(type (struct (field i32))) (func (drop (struct.new_default 0)))",
            "(type (array i8)) (func (drop (array.new_default 0 (i32.const 9))))",
            "(type (sub (func))) (type (sub 0 (func)))",
            "(type (func)) (func (param (ref null 0)))",
            "(type (func)) (func %f) (elem declare func %f) (func (call_ref 0 (ref.func %f)))",
            "(func (param externref) (drop (any.convert_extern (local.get 0))))",
        )) {
            val wasm = wat("(module $fields)")
            for ((stage, run) in listOf<Pair<String, () -> Any>>("挿入" to { FuelInjector.inject(wasm) }, "変換" to { Asyncify.transform(wasm, emptySet()) })) {
                val e = assertThrows<WasmLoadException>("$stage $fields") { run() }
                assertTrue(e.message!!.startsWith("WasmGC・型付き関数参照には対応していない: "), "$stage $fields: ${e.message}")
            }
        }
    }

    private companion object {
        /** `w.wait` と、値 [i32] を持つ例外の参照を作る `%mk`・投げ直して値を取り出す `%get` */
        const val EXN_PRELUDE = """
              (import "w" "wait" (func %wait (result i32)))
              (tag %t (param i32))
              (func %mk (param i32) (result exnref) (local %e exnref)
                (block %h (result i32 exnref) (try_table (catch_ref %t %h) (throw %t (local.get 0))) (unreachable))
                (local.set %e) (drop) (local.get %e))
              (func %get (param exnref) (result i32)
                (block %h (result i32) (try_table (catch %t %h) (throw_ref (local.get 0))) (unreachable)))"""
    }
}
