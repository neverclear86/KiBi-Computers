package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.runtime.HostCost
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.component.ComponentLimits
import pro.ikili.kibicomputers.core.runtime.component.ComponentLoader
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonType
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentHost
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentProgram
import pro.ikili.kibicomputers.core.runtime.component.link.HostFunction
import pro.ikili.kibicomputers.core.runtime.component.link.HostWait
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import run.endive.wasm.Parser
import run.endive.wasm.WasmModule
import run.endive.wasm.types.GlobalImport
import run.endive.wasm.types.TableImport
import run.endive.wasm.types.ValType
import java.io.ByteArrayInputStream

/**
 * Endive の parse の中の型の解決（`ValType.resolve`）の手間の上限（#1042。[TypeResolveWork]、[ModuleLimits.maxTypeResolveWork]）。
 *
 * 具体的な型への参照（型のセクションの中、import・table・global・要素セグメントの型、ローカルの宣言の組）1 つを参照先の型の大きさで数え、
 * Endive の parse に入る前に断ることを確かめる。断ったことは文言と、時間の上限の時計を呼んだ回数（parse の前の確かめで止まったか）で確かめ、
 * 時間では判定しない
 */
class TypeResolveWorkTest {
    private val runtime = EndiveRuntime()

    /** 10 フィールドの struct（型 0）への参照 1 つの重み */
    private val w10 = TypeResolveWork.RESOLVE_BASE + TypeResolveWork.RESOLVE_FIELD * 10

    private fun wat(source: String): ByteArray = WitTool.wat(source.replace('%', '$'))

    private fun assertResolveWork(e: WasmLoadException, vararg parts: String) {
        val message = e.message!!
        assertTrue(message.startsWith("WASM の構造が上限を超える、または壊れている: parse の中の型の解決の手間"), message)
        for (part in parts) assertTrue(message.contains(part), message)
    }

    /** [wasm] の見積もりがちょうど [expected] で、その上限で構造の確認を通り、1 小さい上限で断る */
    private fun assertBoundary(wasm: ByteArray, expected: Long) {
        assertEquals(expected, TypeResolveWork.estimate(wasm))
        assertDoesNotThrow { ModulePrescan.check(wasm, ModuleLimits(maxTypeResolveWork = expected), null) }
        assertResolveWork(assertThrows { ModulePrescan.check(wasm, ModuleLimits(maxTypeResolveWork = expected - 1), null) }, "上限 ${expected - 1}")
    }

    @Test
    fun `型のセクションの中の参照を、参照先のstructのフィールドの数で数える`() {
        // 型 2・3 が、それぞれ型 0 を 3 回指す
        assertBoundary(TypeResolveShapes.typeRefs(10, 2, 3), 6 * w10)
    }

    @Test
    fun `型のセクションの中の前方の参照も数える`() {
        // 型 0 が、後ろの型 1（20 フィールドの struct）を 2 回指す
        val s = WasmBin().u(2)
        s.b(0x5F).u(2).b(0x63, 0x01, 0x00, 0x64, 0x01, 0x00)
        s.b(0x5F).u(20)
        repeat(20) { s.b(0x7F, 0x00) }
        val wasm = WasmBin.module(1 to s)
        assertBoundary(wasm, 2 * (TypeResolveWork.RESOLVE_BASE + TypeResolveWork.RESOLVE_FIELD * 20))
    }

    @Test
    fun `関数の型への参照を、引数と戻り値の数で数える`() {
        // GC の型（struct・array）を指さない形も数える（#1009 の早道に入れない）
        val wasm = TypeResolveShapes.funcTypeRefs(params = 7, refs = 4)
        assertBoundary(wasm, 4 * (TypeResolveWork.RESOLVE_BASE + TypeResolveWork.RESOLVE_PARAM * 7))
        // 関数の型の引数・戻り値の中の参照と、array の要素の参照も数える
        val s = WasmBin().u(3)
        s.b(0x5F).u(10)
        repeat(10) { s.b(0x7F, 0x00) }
        s.b(0x60).u(2).b(0x63, 0x00, 0x7F).u(1).b(0x64, 0x00) // (ref null 0) i32 -> (ref 0)
        s.b(0x5E, 0x63, 0x00, 0x01) // array (mut (ref null 0))
        assertBoundary(WasmBin.module(1 to s), 3 * w10)
    }

    @Test
    fun `importのtableとglobalの型を数える`() {
        val imports = WasmBin().u(3)
        fun name(n: String) = imports.u(n.length.toLong()).bytes(n.toByteArray())
        name("m")
        name("t")
        imports.b(0x01, 0x63, 0x00, 0x00).u(0) // table (ref null 0) min 0
        name("m")
        name("g")
        imports.b(0x03, 0x63, 0x00, 0x00) // global (ref null 0)
        name("m")
        name("f")
        imports.b(0x00).u(1) // 関数は型の番号だけ
        val wasm = WasmBin.module(1 to TypeResolveShapes.types(10), 2 to imports)
        assertBoundary(wasm, 2 * w10)
    }

    @Test
    fun `tableとglobalの型を数える`() {
        val tables = WasmBin().u(2).b(0x63, 0x00, 0x00).u(0).b(0x64, 0x00, 0x01).u(0).u(0)
        assertEquals(2 * w10, TypeResolveWork.estimate(WasmBin.module(1 to TypeResolveShapes.types(10), 4 to tables)))
        assertBoundary(TypeResolveShapes.globals(10, 3), 3 * w10)
    }

    @Test
    fun `初期値つきのtableの型を数え、定数式を読み飛ばす`() {
        // 0x40 0x00 の後に値の型・limits・定数式（Endive の parseTableSection の、初期値つきの形）。初期値なしの形と並べる
        val tables = WasmBin().u(3)
        tables.b(0x40, 0x00, 0x63, 0x00, 0x00).u(0).b(0xD0, 0x00, 0x0B) // (ref null 0) min 0 = ref.null 0
        tables.b(0x40, 0x00, 0x64, 0x00, 0x01).u(1).u(4).b(0xD0, 0x00, 0x0B) // (ref 0) min 1 max 4
        tables.b(0x63, 0x00, 0x00).u(0) // 初期値なし
        val wasm = WasmBin.module(1 to TypeResolveShapes.types(10), 4 to tables)
        // 構造の確認（ModulePrescan）は初期値つきの table を別の理由で断るので、見積もりだけを確かめる
        assertEquals(3 * w10, TypeResolveWork.estimate(wasm))
        // Endive が parse したモジュールでも、3 つとも型 0 への参照と読む
        val module = parse(wasm)
        for (i in 0 until 3) assertEquals(0, module.tableSection().getTable(i).elementType().resolvedFunctionTypeId())
    }

    @Test
    fun `初期値つきのtableが読めないときは、残りの項目をいちばん重い型への参照と数える`() {
        // 2 つ目の予約のバイトが 0 でない（Endive も断る）。読めなかった項目を含めて、残り 1 つを数える
        val tables = WasmBin().u(2)
        tables.b(0x40, 0x00, 0x63, 0x00, 0x00).u(0).b(0xD0, 0x00, 0x0B)
        tables.b(0x40, 0x01)
        assertEquals(2 * w10, TypeResolveWork.estimate(WasmBin.module(1 to TypeResolveShapes.types(10), 4 to tables)))
        // 型は読めた後で、定数式が知らない命令（nop）で読めない: 読めた型の分（w10）と、その項目を数え直した分（w10）
        val bad = WasmBin().u(1).b(0x40, 0x00, 0x63, 0x00, 0x00).u(0).b(0x01, 0x0B)
        assertEquals(2 * w10, TypeResolveWork.estimate(WasmBin.module(1 to TypeResolveShapes.types(10), 4 to bad)))
    }

    @Test
    fun `importのセクションに読めない項目があれば、その項目と残りを、いちばん重い型への参照と数える`() {
        val imports = WasmBin().u(4)
        fun name(n: String) = imports.u(n.length.toLong()).bytes(n.toByteArray())
        name("m")
        name("t")
        imports.b(0x01, 0x63, 0x00, 0x00).u(0) // 読める table（w10）
        name("m")
        name("x")
        imports.b(0x09) // 知らない種類。ここから先の 3 項目（読めなかった項目を含む）を数える
        val wasm = WasmBin.module(1 to TypeResolveShapes.types(10), 2 to imports)
        assertBoundary(wasm, 4 * w10)
        // 項目の数が読めないセクションは数えない（Endive も読めずに止まる）
        val noCount = WasmBin().b(0x80, 0x80, 0x80, 0x80, 0x80)
        assertEquals(0, TypeResolveWork.estimate(WasmBin.module(1 to TypeResolveShapes.types(10), 2 to noCount)))
    }

    /** 型 0（10 フィールドの struct）と型 1（`() -> ()`）を持ち、コードのセクションに [code] を置いたモジュール */
    private fun withCode(code: WasmBin): ByteArray = WasmBin.module(1 to TypeResolveShapes.types(10), 10 to code)

    @Test
    fun `関数の本体のローカルの宣言が読めないときは、本体の残りのバイト数の半分を、いちばん重い型への参照と数える`() {
        // 本体: 組 2 つ。1 つ目は読める（w10）。2 つ目は型のコードが 5 バイトで終わらず読めない。その後ろに 4 バイト残る → 4 / 2 + 1 = 3
        val body = WasmBin().u(2).u(1).b(0x63, 0x00).u(1).b(0x80, 0x80, 0x80, 0x80, 0x80).b(0x01, 0x02, 0x03, 0x0B)
        val code = WasmBin().u(1).u(body.out.size().toLong()).bin(body)
        // 構造の確認はこの形を別の理由で断るので、見積もりだけを確かめる
        assertEquals(w10 + 3 * w10, TypeResolveWork.estimate(withCode(code)))
    }

    @Test
    fun `ローカルの宣言が本体の後ろにはみ出すときは、セクションの残りのバイト数の半分を数える`() {
        // 本体（大きさ 1）は組の数 3 だけで、組の中身は本体の後ろ（セクションの残り）にある。Endive 1.2.0 の parseCodeSectionLocalTypes は
        // 本体の大きさで区切らずに読むので、3 つとも resolve する。本体の残り（0 バイト）でなく、セクションの残り 9 バイトで数える → 9 / 2 + 1 = 5
        val code = WasmBin().u(1).u(1).u(3)
        repeat(3) { code.u(1).b(0x63, 0x00) }
        assertEquals(5 * w10, TypeResolveWork.estimate(withCode(code)))
    }

    @Test
    fun `関数の本体の大きさが残りを超えるときは、セクションの残りのバイト数の半分を数えて止める`() {
        // 本体の大きさ 100 に対して、後ろには 4 バイトしかない → 4 / 2 + 1 = 3
        val code = WasmBin().u(2).u(100).b(0x01, 0x02, 0x03, 0x04)
        assertEquals(3 * w10, TypeResolveWork.estimate(withCode(code)))
        // 本体の大きさそのものが読めない（5 バイトで終わらない）。読んだ後に 3 バイト残る → 3 / 2 + 1 = 2
        val noSize = WasmBin().u(2).b(0x80, 0x80, 0x80, 0x80, 0x80).b(0x01, 0x02, 0x03)
        assertEquals(2 * w10, TypeResolveWork.estimate(withCode(noSize)))
        // 関数の数が読めない
        assertEquals(0, TypeResolveWork.estimate(withCode(WasmBin().b(0x80, 0x80, 0x80, 0x80, 0x80))))
    }

    @Test
    fun `要素セグメントは参照の型を持つflag 5・6・7だけ数え、定数式を読み飛ばす`() {
        val els = WasmBin().u(5)
        els.b(0x05, 0x63, 0x00).u(2).b(0xD0, 0x00, 0x0B, 0xD0, 0x00, 0x0B) // パッシブ、式 2 つ
        els.b(0x06).u(0).b(0x41, 0x00, 0x0B, 0x63, 0x00).u(0) // アクティブ（表の番号つき）、オフセットの後に型
        els.b(0x07, 0x63, 0x00).u(1).b(0xFB, 0x01, 0x00, 0x0B) // 宣言、struct.new_default 0
        els.b(0x01, 0x00).u(1).u(0) // 要素の種類（funcref）。数えない
        els.b(0x00, 0x41, 0x00, 0x0B).u(0) // funcref に決まっている。数えない
        val wasm = WasmBin.module(1 to TypeResolveShapes.types(10), 9 to els)
        assertEquals(3 * w10, TypeResolveWork.estimate(wasm))
    }

    @Test
    fun `要素セグメントのflagは、Endiveと同じく下位3ビットだけで読む`() {
        // 0x0D（= 8 | 5）は flag 5 と同じに読み、断らない（壊れているとしていちばん重い型で数えない）
        val els = WasmBin().u(2)
        els.u(0x0D).b(0x63, 0x00).u(1).b(0xD0, 0x00, 0x0B)
        els.u(0x09).b(0x00).u(1).u(0) // flag 1 と同じ。数えない
        val wasm = WasmBin.module(1 to TypeResolveShapes.types(10), 9 to els)
        assertEquals(w10, TypeResolveWork.estimate(wasm))
    }

    @Test
    fun `ローカルの宣言は、個数0の組も組ごとに数える`() {
        assertBoundary(TypeResolveShapes.localGroups(10, 5), 5 * w10)
        assertEquals(5 * w10, TypeResolveWork.estimate(TypeResolveShapes.localGroups(10, 5, count = 3)))
    }

    @Test
    fun `抽象の型・範囲の外の番号・型のセクションより前の参照は数えない`() {
        val globals = WasmBin().u(3)
        globals.b(0x63, 0x70, 0x00, 0xD0, 0x70, 0x0B) // (ref null func)
        globals.b(0x70, 0x00, 0xD0, 0x70, 0x0B) // funcref
        globals.b(0x63, 0x05, 0x00, 0xD0, 0x70, 0x0B) // 型 5（型は 2 つしかない）
        assertEquals(0, TypeResolveWork.estimate(WasmBin.module(1 to TypeResolveShapes.types(10), 6 to globals)))
        // 型のセクションより前の global（Endive は空の型の表で解決して止まる）
        val early = WasmBin().u(1).b(0x63, 0x00, 0x00, 0xD0, 0x00, 0x0B)
        assertEquals(0, TypeResolveWork.estimate(WasmBin.module(6 to early, 1 to TypeResolveShapes.types(10))))
    }

    @Test
    fun `型のコードとヒープの型の最短でない符号化も、Endiveと同じに読む`() {
        // 型のコード 0x63 を 2 バイト（E3 00）、ヒープの型 0 を 5 バイト（80 80 80 80 00）で書いた global
        val g = WasmBin().u(1).b(0xE3, 0x00, 0x80, 0x80, 0x80, 0x80, 0x00, 0x00, 0xD0, 0x00, 0x0B)
        val wasm = WasmBin.module(1 to TypeResolveShapes.types(10), 6 to g)
        assertEquals(w10, TypeResolveWork.estimate(wasm))
        // Endive も同じ型（型 0 への参照）と読む
        assertEquals(0, parse(wasm).globalSection().globals()[0].valueType().resolvedFunctionTypeId())
        // 7F は符号を広げて -1（抽象の型の側）と読む（型 127 と読み違えない）。数えない
        val minusOne = WasmBin().u(1).b(0x63, 0x7F, 0x00, 0xD0, 0x00, 0x0B)
        assertEquals(0, TypeResolveWork.estimate(WasmBin.module(1 to TypeResolveShapes.types(10), 6 to minusOne)))
    }

    private fun parse(wasm: ByteArray): WasmModule = Parser.builder().withValidation(false).build().parse { ByteArrayInputStream(wasm) }

    /** Endive が parse したモジュールで、resolve した型（型の番号が 0 以上の参照）の重みを足す（ローカルの宣言は組が残らないので除く） */
    private fun reference(module: WasmModule): Long {
        val types = module.typeSection()
        fun weight(t: ValType?): Long {
            if (t == null || t.resolvedFunctionTypeId() < 0) return 0
            val ct = types.getSubType(t.resolvedFunctionTypeId()).compType()
            val struct = ct.structType()
            val func = ct.funcType()
            return TypeResolveWork.RESOLVE_BASE + when {
                struct != null -> TypeResolveWork.RESOLVE_FIELD * struct.fieldTypes().size
                func != null -> TypeResolveWork.RESOLVE_PARAM * (func.params().size + func.returns().size)
                else -> 0
            }
        }
        var sum = 0L
        for (i in 0 until types.subTypeCount()) {
            val ct = types.getSubType(i).compType()
            ct.funcType()?.let { f -> (f.params() + f.returns()).forEach { sum += weight(it) } }
            ct.arrayType()?.let { sum += weight(it.fieldType().storageType().valType()) }
            ct.structType()?.let { s -> s.fieldTypes().forEach { sum += weight(it.storageType().valType()) } }
        }
        val imports = module.importSection()
        for (i in 0 until imports.importCount()) {
            when (val imp = imports.getImport(i)) {
                is TableImport -> sum += weight(imp.entryType())
                is GlobalImport -> sum += weight(imp.type())
                else -> {}
            }
        }
        val tables = module.tableSection()
        for (i in 0 until tables.tableCount()) sum += weight(tables.getTable(i).elementType())
        for (g in module.globalSection().globals()) sum += weight(g.valueType())
        for (el in module.elementSection().elements()) sum += weight(el.type())
        return sum
    }

    @Test
    fun `見積もりは、Endiveがparseしたモジュールでresolveした型の重みの合計と合う`() {
        // Endive を上げて resolve の場所や読み方が変わったら、ここがずれる
        val wasm = wat(
            """
            (module
              (type %s (struct (field i32) (field i64) (field (mut (ref null %s)))))
              (type %f (func (param (ref null %s) i32) (result (ref null %f))))
              (type %a (array (mut (ref null %f))))
              (rec (type %r1 (struct (field (ref null %r2)))) (type %r2 (struct (field (ref null %r1)) (field i32))))
              (import "m" "g" (global %ig (ref null %s)))
              (import "m" "t" (table 1 (ref null %f)))
              (table 2 (ref null %a))
              (global %g1 (ref null %s) (ref.null %s))
              (global %g2 (mut (ref null %r1)) (struct.new_default %r1))
              (global %g3 i64 (i64.add (i64.const 1) (i64.const 2)))
              (global %g4 (ref null %a) (ref.null %a))
              (elem %e1 (ref null %s) (ref.null %s) (ref.null %s))
              (elem %e2 declare (ref null %f) (ref.null %f))
              (func (param (ref null %s)) (local (ref null %s)) (local i32) (local (ref null %a))))
            """.trimIndent(),
        )
        // ローカルの宣言の組は Endive のモジュールに残らないので、足す: (ref null %s)（3 フィールド）と (ref null %a)（array）
        val locals = (TypeResolveWork.RESOLVE_BASE + TypeResolveWork.RESOLVE_FIELD * 3) + TypeResolveWork.RESOLVE_BASE
        assertEquals(reference(parse(wasm)) + locals, TypeResolveWork.estimate(wasm))
    }

    @Test
    fun `定数式に知らない命令があれば、そのセクションの残りの項目を、いちばん重い型への参照と数える`() {
        // 1 つ目の global の初期値に nop（定数式に使えない）。残りの 3 つを、いちばん重い型（10 フィールドの struct）への参照と数える
        val g = WasmBin().u(3)
        g.b(0x7F, 0x00, 0x01, 0x0B) // i32 (nop)
        g.b(0x63, 0x00, 0x00, 0xD0, 0x00, 0x0B)
        g.b(0x63, 0x00, 0x00, 0xD0, 0x00, 0x0B)
        assertEquals(3 * w10, TypeResolveWork.estimate(WasmBin.module(1 to TypeResolveShapes.types(10), 6 to g)))
    }

    @Test
    fun `上限を超えたところで数えるのをやめ、桁あふれしない`() {
        val wasm = TypeResolveShapes.localGroups(10_000, 1_000)
        val each = TypeResolveWork.RESOLVE_BASE + TypeResolveWork.RESOLVE_FIELD * 10_000
        assertEquals(1_000 * each, TypeResolveWork.estimate(wasm))
        assertEquals(each * 3 + 1, TypeResolveWork.estimate(wasm, each * 3))
    }

    /** 呼ばれた回数を数える時計（時間切れにはしない） */
    private class CountingClock {
        var calls = 0
        fun deadline() = LoadDeadline(
            1_000_000_000_000L,
            cpuClock = {
                calls++
                0L
            },
        )
    }

    @Test
    fun `最悪の形は、Endiveのparseに入る前に既定の上限で断る`() {
        // 500 フィールドの struct を、型のセクションの中の 1,000 個の struct（それぞれ 100 フィールド）の全部のフィールドで指す。約 300 KB で、
        // 見積もりは約 10^9（上限 10^8 の 10 倍）。型との比べ 1 回の手間（#1038）が既定の上限 100,000 に収まる形にする
        // （フィールドが多い struct を多くのフィールドから指す形は、型の解決の手間より先に比べの手間の確かめが断る）
        val wasm = TypeResolveShapes.typeRefs(500, 1_000, 100)
        val atCreation = CountingClock().also { it.deadline() }.calls
        val clock = CountingClock()
        assertResolveWork(assertThrows { ModulePrescan.check(wasm, ModuleLimits.DEFAULT, clock.deadline()) })
        // 時計は、セクションを読み終えたところの 1 回だけ（型の解決の手間の確かめの後の確かめと、parse の後の確かめには届いていない）
        assertEquals(atCreation + 1, clock.calls)
        // 通るモジュールは、型の解決の手間の確かめの後の確かめと、parse の後の確かめにも届く
        val passing = CountingClock()
        ModulePrescan.check(TypeResolveShapes.typeRefs(10, 1, 1), ModuleLimits.DEFAULT, passing.deadline())
        assertTrue(passing.calls >= atCreation + 3, "${passing.calls}")
        // ほかの重い形も、既定の上限で断る
        val heavy = listOf(
            TypeResolveShapes.localGroups(10_000, 100_000),
            TypeResolveShapes.globals(10_000, 10_000),
            TypeResolveShapes.funcTypeRefs(1_000, 10_000, 2),
        )
        for (h in heavy) assertResolveWork(assertThrows { ModulePrescan.check(h, ModuleLimits.DEFAULT, null) })
    }

    @Test
    fun `燃料なし・燃料ありの読み込みとコンポーネントのcoreモジュールで断る`() {
        val wasm = TypeResolveShapes.globals(10, 3)
        val limit = ModuleLimits(maxTypeResolveWork = 3 * w10 - 1)
        assertResolveWork(assertThrows { Program.load(runtime, wasm, limit) })
        assertResolveWork(assertThrows { Program.loadMetered(runtime, wasm, limit) })
        assertDoesNotThrow { Program.load(runtime, wasm, ModuleLimits(maxTypeResolveWork = 3 * w10)) }
        assertDoesNotThrow { Program.loadMetered(runtime, wasm, ModuleLimits(maxTypeResolveWork = 3 * w10)) }

        val component = wat(
            """
            (component
              (core module %m
                (type %s (struct ${"(field i32) ".repeat(10)}))
                (global (ref null %s) (ref.null %s))
                (global (ref null %s) (ref.null %s))))
            """.trimIndent(),
        )
        // コンポーネントの検証は、中の core モジュールの GC を（今は）断る。構造の確認（ModulePrescan）はその前なので、上限の側が先に効く
        val passed = assertThrows<WasmLoadException> {
            ComponentLoader.load(component, ComponentLimits(moduleLimits = ModuleLimits(maxTypeResolveWork = 2 * w10)))
        }
        assertTrue(!passed.message!!.contains("型の解決の手間"), passed.message)
        assertResolveWork(
            assertThrows { ComponentLoader.load(component, ComponentLimits(moduleLimits = ModuleLimits(maxTypeResolveWork = 2 * w10 - 1))) },
            "上限 ${2 * w10 - 1}",
        )
    }

    /** 待ち点（fd_read）をまたいで、具体的な型への参照と i32 を交互にスタックに積む p1 のモジュール（変換が、退避する値のためのローカルを型ごとの組で足す形） */
    private fun waitingModule(): ByteArray = wat(
        """
        (module
          (type %s (struct ${"(field i32) ".repeat(10)}))
          (import "wasi_snapshot_preview1" "fd_read" (func %read (param i32 i32 i32 i32) (result i32)))
          (memory (export "memory") 1)
          (func (export "_start") (local %r (ref null %s))
            (local.get %r) (i32.const 1) (local.get %r) (i32.const 2) (local.get %r) (i32.const 3)
            (call %read (i32.const 0) (i32.const 0) (i32.const 0) (i32.const 0))
            (drop) (drop) (drop) (drop) (drop) (drop) (drop)))
        """.trimIndent(),
    )

    @Test
    fun `待機点への変換の前に、燃料の計測コードの挿入の後のバイト列を渡す`() {
        // 変換（Asyncify.transform）は、挿入の後のバイト列を Endive の parse に最大 2 回かける。その前に、呼び出し元が数えられる
        val wasm = waitingModule()
        val received = mutableListOf<ByteArray>()
        val applied = Instrumentation.applyDetailed(wasm, WasiP1.WAIT_IMPORTS, afterFuel = { received += it })
        assertEquals(1, received.size)
        // 渡されるのは変換の前のバイト列（変換の後の結果とは違い、挿入だけのバイト列と同じ）
        assertTrue(received.single().contentEquals(Instrumentation.applyDetailed(wasm, emptySet()).bytes))
        assertTrue(!received.single().contentEquals(applied.bytes))
        // 燃料の計測コードの挿入は、具体的な型への参照を増やさない（今は、i32・i64 のローカルの組と数値の型の import・global だけを足す）。
        // 挿入の後のバイト列の見積もりが元と同じことを、いろいろな形で確かめる。ここが崩れたら、変換の中の parse の手間を、元のバイト列の見積もりで見込めない
        val shapes = listOf(
            wasm,
            TypeResolveShapes.globals(10, 3),
            TypeResolveShapes.localGroups(10, 5, count = 2),
            TypeResolveShapes.typeRefs(10, 2, 3),
            TypeResolveShapes.funcTypeRefs(7, 4),
        )
        for (shape in shapes) {
            val injected = Instrumentation.applyDetailed(shape, emptySet()).bytes
            assertEquals(TypeResolveWork.estimate(shape), TypeResolveWork.estimate(injected))
        }
        // 変換しない（待ち点の import がない）ときは呼ばない（挿入の後のバイト列は、呼び出し元が変換の後の確かめで数える）
        var called = 0
        Instrumentation.applyDetailed(wasm, emptySet(), afterFuel = { called++ })
        assertEquals(0, called)
        // 投げた例外は、そのまま出る
        val e = assertThrows<WasmLoadException> {
            Instrumentation.applyDetailed(wasm, WasiP1.WAIT_IMPORTS, afterFuel = { throw WasmLoadException("止める") })
        }
        assertEquals("止める", e.message)
    }

    @Test
    fun `待機点への変換の後のバイト列でも数える`() {
        // 待ち点（fd_read）をまたいで、具体的な型への参照と i32 を交互にスタックに積む。変換は、退避する値のためのローカルを型ごとの組で足す
        val wasm = waitingModule()
        val before = TypeResolveWork.estimate(wasm)
        val after = TypeResolveWork.estimate(Instrumentation.applyDetailed(wasm, WasiP1.WAIT_IMPORTS).bytes)
        assertTrue(after > before, "変換の前 $before、後 $after")
        val limits = ModuleLimits(maxTypeResolveWork = before)
        assertDoesNotThrow { ModulePrescan.check(wasm, limits, null) }
        assertResolveWork(assertThrows { Program.loadMetered(runtime, wasm, limits, WasiP1.WAIT_IMPORTS) }, "待機点への変換の後")
        assertDoesNotThrow { Program.loadMetered(runtime, wasm, ModuleLimits(maxTypeResolveWork = after), WasiP1.WAIT_IMPORTS) }
    }

    /** 待ち点（ホストの関数 `get`）をまたいで、具体的な型への参照と i32 を交互にスタックに積む core モジュールを持つコンポーネント */
    private fun waitingComponent(): ByteArray = wat(
        """
        (component
          (import "test:host/wait" (instance %h (export "get" (func (result u32)))))
          (alias export %h "get" (func %get))
          (core func %get_lower (canon lower (func %get)))
          (core module %main
            (type %s (struct ${"(field i32) ".repeat(10)}))
            (import "host" "get" (func %get (result i32)))
            (func (export "run") (result i32) (local %r (ref null %s))
              (local.get %r) (i32.const 1) (local.get %r) (i32.const 2) (local.get %r) (i32.const 3)
              (drop (call %get))
              (drop) (drop) (drop) (drop) (drop) (drop)
              (i32.const 0)))
          (core instance %hx (export "get" (func %get_lower)))
          (core instance %m (instantiate %main (with "host" (instance %hx))))
          (func (export "run") (result u32) (canon lift (core func %m "run"))))
        """.trimIndent(),
    )

    @Test
    fun `コンポーネントのcoreモジュールも、燃料の計測コードの挿入の後と待機点への変換の後のバイト列で数える`() {
        val host = ComponentHost.of(
            LinkTesting.host("test:host/wait", "get" to HostFunction(LinkTesting.fn(emptyList(), CanonType.U32), HostCost.CALL, HostWait.UNWIND) { _, _ -> LinkTesting.u32(7) }),
        )
        val component = waitingComponent()
        // wasm-tools の検証は core モジュールの GC を（今は）断るので、差し替えて ComponentProgram の側の確かめまで届かせる
        val noValidation: (ByteArray) -> Unit = {}
        val loaded = ComponentLoader.load(component, ComponentLimits.DEFAULT, LinkTesting.ANY_IMPORT, validate = noValidation)
        val original = loaded.coreModuleBytes(loaded.coreModules.single())
        val before = TypeResolveWork.estimate(original)
        assertTrue(before > 0, "元のバイト列の見積もりが 0")
        // 燃料の計測コードの挿入が足すのは i64・i32 のローカルの組だけで、具体的な型への参照は増えない（挿入の後の確かめは安全網）
        assertEquals(before, TypeResolveWork.estimate(FuelInjector.inject(original, sharedGlobal = true).bytes))

        fun load(work: Long, asyncify: Boolean) = ComponentProgram.load(
            LinkTesting.runtime,
            component,
            host,
            metered = true,
            limits = ComponentLimits(moduleLimits = ModuleLimits(maxTypeResolveWork = work)),
            policy = LinkTesting.ANY_IMPORT,
            validate = noValidation,
            asyncify = asyncify,
        )
        // 変換しない（挿入の後のバイト列がそのまま Endive に渡る）読み込みは、元と同じ見積もりで通る
        assertDoesNotThrow { load(before, asyncify = false) }
        // 待機点に変換する読み込みは、変換が足したローカルの組の分だけ見積もりが増え、元のバイト列では通る上限で、変換の後のバイト列が断る
        val e = assertThrows<WasmLoadException> { load(before, asyncify = true) }
        assertResolveWork(e, "上限 $before", "燃料の計測コードの挿入と待機点への変換の後")
        val p = assertDoesNotThrow { load(ModuleLimits.DEFAULT.maxTypeResolveWork, asyncify = true) }
        assertTrue(p.waitPoints, "${p.waitPointRejection}")
    }

    @Test
    fun `待機点に変換しないpのモジュールの読み込みで断る段の名前は、変換に触れない`() {
        // 変換するモジュール（待ち点の import あり）が足したローカルの組は、待ち点の import を渡さなければ入らない（waitImports が空なら燃料の挿入だけ）
        val wasm = TypeResolveShapes.globals(10, 3)
        val limits = ModuleLimits(maxTypeResolveWork = 3 * w10)
        assertDoesNotThrow { Program.loadMetered(runtime, wasm, limits) }
        // 変換の後で超えるモジュールの断る理由は、変換の段の名前を持つ（待機点を渡したときだけ）
        val waiting = waitingModule()
        val tight = ModuleLimits(maxTypeResolveWork = TypeResolveWork.estimate(waiting))
        val withWaits = assertThrows<WasmLoadException> { Program.loadMetered(runtime, waiting, tight, WasiP1.WAIT_IMPORTS) }
        assertTrue(withWaits.message!!.contains("待機点への変換の後"), withWaits.message)
        // 待機点を渡さなければ変換しないので、同じ上限で通る（見積もりは元と同じ）
        assertDoesNotThrow { Program.loadMetered(runtime, waiting, tight) }
        // 変換しない読み込みが断るときの段の名前は、挿入の後だけ（変換が原因のように読めない）
        val noWaits = assertThrows<WasmLoadException> {
            Program.loadMetered(runtime, waiting, ModuleLimits(maxTypeResolveWork = TypeResolveWork.estimate(waiting) - 1))
        }
        assertTrue(noWaits.message!!.contains("上限"), noWaits.message)
    }

    @Test
    fun `luaと負荷試験のGCのコマンドの見積もりは、既定の上限よりずっと小さい`() {
        val lua = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")) { "lua.wasm がない" }.use { it.readBytes() }
        assertEquals(0, TypeResolveWork.estimate(lua))
        assertEquals(0, TypeResolveWork.estimate(Instrumentation.applyDetailed(lua, WasiP1.WAIT_IMPORTS).bytes))
        val gc = WitTool.wat(requireNotNull(javaClass.getResource("/kibicomputers/wat/gc-load.wat")) { "gc-load.wat がない" }.readText())
        assertTrue(TypeResolveWork.estimate(gc) < ModuleLimits.DEFAULT.maxTypeResolveWork / 1_000)
    }
}
