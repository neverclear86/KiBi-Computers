package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.component.ComponentLimits
import pro.ikili.kibicomputers.core.runtime.component.ComponentLoader
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import run.endive.wasm.Parser
import run.endive.wasm.WasmModule
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/**
 * Endive の parse が使うヒープの見積もりの上限（#1110。[ParseHeapWork]、[ModuleLimits.maxParseHeapBytes]）。
 *
 * 命令の読み方が Endive と同じこと（実物のモジュールと、即値の形ごとの小さなモジュールで、命令の数・ローカル変数の数が Endive の parse の結果と
 * 一致する）、16 MiB 近くの最悪の形を Endive の parse に入る前に既定の上限で断ること（時間の上限の時計を呼んだ回数で確かめる）、
 * 燃料なし・燃料あり・コンポーネントの経路と、燃料の計測コードの挿入・待機点への変換の後のバイト列で断ることを確かめる。ヒープは測らない
 * （並列の JVM で結果が揺れるため。重みの根拠の計測は ADR 0048）
 */
class ParseHeapWorkTest {
    private val runtime = EndiveRuntime()

    private fun wat(source: String): ByteArray = WitTool.wat(source.replace('%', '$'))

    private fun parse(bytes: ByteArray): WasmModule = Parser.builder().withValidation(false).build().parse { ByteArrayInputStream(bytes) }

    private fun assertParseHeap(e: WasmLoadException, vararg parts: String) {
        val message = e.message!!
        assertTrue(message.startsWith("WASM の構造が上限を超える、または壊れている: parse が使うヒープの見積もり"), message)
        for (part in parts) assertTrue(message.contains(part), message)
    }

    /** [bytes] の内訳の命令・ローカル変数・関数の数が、Endive の parse の結果と同じ */
    private fun assertMatchesEndive(name: String, bytes: ByteArray) {
        val (_, b) = ParseHeapWork.breakdown(bytes)
        val m = parse(bytes)
        val bodies = m.codeSection().functionBodies()
        assertEquals(bodies.size.toLong(), b.functions, "$name: 関数の数")
        assertEquals(bodies.sumOf { it.instructions().size.toLong() }, b.instructions, "$name: 命令の数")
        assertEquals(bodies.sumOf { it.localTypes().size.toLong() }, b.locals, "$name: ローカル変数の数")
        assertEquals(bodies.maxOfOrNull { it.instructions().size.toLong() } ?: 0L, b.maxFunctionInstructions, "$name: 関数 1 つの命令の数")
    }

    private fun lua(): ByteArray = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")) { "lua.wasm がない" }.use { it.readBytes() }

    /** 標準 OS のイメージの WASM（コマンド）の全部 */
    private fun osCommands(): List<Pair<String, ByteArray>> {
        val zip = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/images/os.zip")) { "os.zip がない" }
        val out = ArrayList<Pair<String, ByteArray>>()
        ZipInputStream(zip).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val b = z.readBytes()
                if (b.size > 8 && b[0] == 0.toByte() && b[1] == 0x61.toByte() && b[4] == 1.toByte()) out += e.name to b
            }
        }
        assertTrue(out.size > 10, "os.zip のコマンドが少ない: ${out.size}")
        return out
    }

    @Test
    fun `実物のモジュールの命令の数とローカル変数の数は、Endiveのparseと同じ`() {
        val lua = lua()
        assertMatchesEndive("lua", lua)
        assertMatchesEndive("lua（挿入と変換の後）", Instrumentation.applyDetailed(lua, WasiP1.WAIT_IMPORTS).bytes)
        for ((name, b) in osCommands()) {
            assertMatchesEndive(name, b)
            assertMatchesEndive("$name（挿入と変換の後）", Instrumentation.applyDetailed(b, WasiP1.WAIT_IMPORTS).bytes)
        }
        val gc = WitTool.wat(requireNotNull(javaClass.getResource("/kibicomputers/wat/gc-load.wat")) { "gc-load.wat がない" }.readText())
        assertMatchesEndive("gc-load", gc)
        for (f in listOf("development", "production", "optimized")) {
            val b = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/realwasm/kotlin-wasm/exprcalc-$f.wasm")).use { it.readBytes() }
            assertMatchesEndive("Kotlin/Wasm $f", b)
        }
    }

    @Test
    fun `即値の形ごとに、命令の数がEndiveのparseと同じ`() {
        // 即値の形（WasmEncoding）を全部使う: BYTE（memory.size の 0）・VARUINT・VARSINT32・VARSINT64（長い符号化も）・FLOAT32・FLOAT64・
        // VEC_VARUINT（br_table）・VEC_CATCH（try_table の 4 種類）・V128・BLOCK_TYPE（空・値の型・参照の型・関数の型）・VEC_VALUE_TYPE（select_t）・
        // MEMARG（memidx つき）。drop・select（即値を読まない）と、2 バイトの命令（0xFC・0xFD・0xFB）も
        val wasm = wat(
            """
            (module
              (type %t (func (param i32) (result i32)))
              (type %s (struct (field i32)))
              (tag %e (param i32))
              (memory 1)
              (memory %m2 1)
              (table 2 funcref)
              (global %g (mut i64) (i64.const -9223372036854775808))
              (global %f32 f32 (f32.const 1.5))
              (global %r (ref null %s) (ref.null %s))
              (elem declare func %f)
              (data "abc")
              (func %f (param i32) (result i32) (local i64 f64 v128 (ref null %s))
                (block %b (result i32) (local.get 0))
                (drop)
                local.get 0
                block %b2 (type %t)
                end
                drop
                (block (result (ref null %s)) (ref.null %s))
                (drop)
                (block (br_table 0 0 0 0 (local.get 0)))
                (local.set 1 (i64.const 123456789012))
                (local.set 2 (f64.const 2.5))
                (local.set 3 (v128.const i64x2 1 2))
                (drop (i32x4.extract_lane 2 (local.get 3)))
                (drop (memory.size))
                (drop (i32.load offset=4 (i32.const 0)))
                (drop (i32.load %m2 offset=8 (i32.const 0)))
                (drop (select (result i32) (i32.const 1) (i32.const 2) (local.get 0)))
                (drop (select (i32.const 1) (i32.const 2) (local.get 0)))
                (drop (i32.trunc_sat_f32_s (global.get %f32)))
                (drop (ref.func %f))
                (local.set 4 (struct.new %s (i32.const 1)))
                (block %out
                  (block %h1 (result i32)
                    (block %h2 (result i32 exnref)
                      (block %h3
                        (block %h4 (result exnref)
                          (try_table (catch %e %h1) (catch_ref %e %h2) (catch_all %h3) (catch_all_ref %h4)
                            (throw %e (i32.const 1)))
                          (unreachable))
                        (drop)
                        (br %out))
                      (br %out))
                    (drop) (drop)
                    (br %out))
                  (drop))
                (local.get 0)))
            """.trimIndent(),
        )
        assertMatchesEndive("即値の形", wasm)
        val (_, b) = ParseHeapWork.breakdown(wasm)
        assertEquals(3, b.vectorItems, "br_table の行き先（既定の行き先を除く）")
        assertEquals(1, b.valueTypes, "select_t の値の型")
        assertEquals(4, b.catches, "try_table の catch")
        assertTrue(b.constInstructions > 0)
        assertTrue(b.elementInits == 1L, "${b.elementInits}")
    }

    @Test
    fun `本体の大きさをまたぐ命令は、Endiveと同じく次の本体の大きさを今の位置から読む`() {
        // 関数 0 の本体（ローカルの宣言 3 バイトと end）の大きさを 1 と書く。Endive はローカルの宣言をセクション全体で読み、終わりの位置を
        // 過ぎた最初の命令（end）までを関数 0 とし、そこから次の本体の大きさを読む（本体の大きさの食い違いでは止まらない）
        val code = WasmBin().u(2).u(1).b(0x01, 0x01, 0x7F, 0x0B).u(3).b(0x00, 0x01, 0x0B)
        val wasm = WasmBin.module(
            1 to WasmBin().u(1).b(0x60, 0x00, 0x00),
            3 to WasmBin().u(2).b(0x00, 0x00),
            10 to code,
        )
        val (_, b) = ParseHeapWork.breakdown(wasm)
        assertEquals(3, b.instructions)
        assertEquals(1, b.locals)
        assertMatchesEndive("はみ出す本体", wasm)
        // 終わりの位置に届いた命令が end でなければ、Endive はそこで止まるので、その先（関数 1）は数えない
        val stops = WasmBin.module(
            1 to WasmBin().u(1).b(0x60, 0x00, 0x00),
            3 to WasmBin().u(2).b(0x00, 0x00),
            10 to WasmBin().u(2).u(2).b(0x00, 0x01, 0x0B).u(3).b(0x00, 0x01, 0x0B),
        )
        assertEquals(1, ParseHeapWork.breakdown(stops).second.instructions)
    }

    /** 引数 i32 の関数の型 1 つと、[bodies] の本体（ローカルなし）の関数を持つモジュール。[table] ならテーブル（funcref 1 つ）も置く */
    private fun module(bodies: List<WasmBin>, table: Boolean = false, extra: List<Pair<Int, WasmBin>> = emptyList()): ByteArray {
        val sections = ArrayList<Pair<Int, WasmBin>>()
        sections += 1 to WasmBin().u(1).b(0x60, 0x01, 0x7F, 0x00)
        sections += 3 to WasmBin().u(bodies.size.toLong()).also { f -> repeat(bodies.size) { f.b(0x00) } }
        if (table) sections += 4 to WasmBin().u(1).b(0x70, 0x00, 0x01)
        sections += extra.filter { it.first < 10 }
        val code = WasmBin().u(bodies.size.toLong())
        for (body in bodies) code.u(body.out.size().toLong()).bin(body)
        sections += 10 to code
        sections += extra.filter { it.first > 10 }
        return WasmBin.module(*sections.toTypedArray())
    }

    /** [unit] を [bytes] バイトほどまで並べた本体（ローカルなし。[head]・[tail] で囲む） */
    private fun body(unit: IntArray, bytes: Int, head: IntArray = IntArray(0), tail: IntArray = IntArray(0)): WasmBin {
        val b = WasmBin().u(0).b(*head)
        repeat((bytes - head.size - tail.size - 2) / unit.size) { b.b(*unit) }
        return b.b(*tail).b(0x0B)
    }

    /** 本体の大きさの上限（4 MiB）より少し小さい本体を 4 つ（合わせて 16 MiB 弱） */
    private fun near16MiB(unit: IntArray, head: IntArray = IntArray(0), tail: IntArray = IntArray(0)): ByteArray {
        val per = ModuleLimits.DEFAULT.maxFunctionBodyBytes - 4096
        return module(List(4) { body(unit, per, head, tail) }, table = true)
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

    /**
     * [wasm] を既定の上限の構造の確認にかけ、parse の前（セクションを読み終えた後の 1 回の確かめの後、parse の後の確かめの前）に断ることを確かめる。
     * [functions] は関数の本体の数（構造の確認は、本体を 256 個読むごとにも時計を見る）
     */
    private fun assertRejectedBeforeParse(name: String, wasm: ByteArray, functions: Int = 0, cause: String = "") {
        assertTrue(wasm.size <= ModuleLimits.DEFAULT_MAX_BYTES, "$name: ${wasm.size} バイト")
        val atCreation = CountingClock().also { it.deadline() }.calls
        val clock = CountingClock()
        val e = assertThrows<WasmLoadException>(name) { ModulePrescan.check(wasm, ModuleLimits.DEFAULT, clock.deadline()) }
        assertParseHeap(e, cause)
        assertEquals(atCreation + 1 + functions / 256, clock.calls, name)
    }

    @Test
    fun `16MiB近くまで命令を並べた最悪の形は、Endiveのparseに入る前に既定の上限で断る`() {
        // 1 バイトの命令、#1079 の形（drop・local.tee・select・ref.is_null・br_if・table.get・table.set・table.size）
        val shapes = listOf(
            "nop" to intArrayOf(0x01),
            "local.get; drop" to intArrayOf(0x20, 0x00, 0x1A),
            "local.get; local.tee; drop" to intArrayOf(0x20, 0x00, 0x22, 0x00, 0x1A),
            "select" to intArrayOf(0x20, 0x00, 0x20, 0x00, 0x20, 0x00, 0x1B, 0x1A),
            "ref.null; ref.is_null; drop" to intArrayOf(0xD0, 0x70, 0xD1, 0x1A),
            "local.get; table.get; drop" to intArrayOf(0x20, 0x00, 0x25, 0x00, 0x1A),
            "table.size; drop" to intArrayOf(0xFC, 0x10, 0x00, 0x1A),
        )
        // 断ったメッセージは、プレイヤーにコードの量の制約だと分かるように、原因と変換の前の命令の数の目安を書く
        for ((name, unit) in shapes) assertRejectedBeforeParse(name, near16MiB(unit), cause = "プログラムのコード（関数の命令）が多すぎる")
        // 上限で止めずに最後まで数える時間（参考。判定には使わない）
        val nop = near16MiB(intArrayOf(0x01))
        repeat(3) { ParseHeapWork.estimate(nop) }
        val start = System.nanoTime()
        val all = ParseHeapWork.estimate(nop)
        println("#1110 16 MiB 弱の nop の見積もり $all バイト（数えるのに ${(System.nanoTime() - start) / 1_000_000} ms）")
        // br_if 0（block の中）
        assertRejectedBeforeParse("br_if", near16MiB(intArrayOf(0x20, 0x00, 0x0D, 0x00), head = intArrayOf(0x02, 0x40), tail = intArrayOf(0x0B)))
    }

    @Test
    fun `命令以外の重い形も、Endiveのparseに入る前に既定の上限で断る`() {
        // br_table の行き先: 本体 1 つに、行き先 400 万個（約 4 MB）
        val n = ModuleLimits.DEFAULT.maxFunctionBodyBytes - 4096
        val brTable = WasmBin().u(0).b(0x02, 0x40, 0x20, 0x00, 0x0E).u(n.toLong())
        repeat(n) { brTable.b(0x00) }
        brTable.b(0x00, 0x0B, 0x0B)
        assertRejectedBeforeParse("br_table", module(listOf(brTable)), cause = "プログラムのコード")

        // ローカル変数の展開: 関数 100,000 個（上限）のそれぞれに i32 を 50,000 個（関数ごとの上限）。約 800 KB で 50 億個
        val locals = WasmBin().u(1).u(50_000).b(0x7F).b(0x0B)
        assertRejectedBeforeParse(
            "locals",
            module(List(ModuleLimits.DEFAULT.maxFunctions) { locals }),
            ModuleLimits.DEFAULT.maxFunctions,
            cause = "ローカル変数が多すぎる",
        )

        // 要素セグメントの関数の番号: 1,500 万個（約 15 MB）
        val count = 15_000_000
        val elem = WasmBin().u(1).b(0x01, 0x00).u(count.toLong())
        repeat(count) { elem.b(0x00) }
        assertRejectedBeforeParse("elem", module(listOf(WasmBin().u(0).b(0x0B)), extra = listOf(9 to elem)), cause = "要素セグメントの初期値")
    }

    @Test
    fun `読む前に確保する大きさは、残りのバイト数を超えれば数バイトのモジュールでも断る`() {
        val big = Int.MAX_VALUE.toLong()
        // データセグメントの大きさ（new byte[大きさ]）
        val data = module(listOf(WasmBin().u(0).b(0x0B)), extra = listOf(5 to WasmBin().u(1).b(0x00, 0x01), 11 to WasmBin().u(1).u(1).u(big)))
        assertRejectedBeforeParse("data", data, cause = "データセグメント・名前・カスタムセクションが大きすぎる")
        // 要素セグメントの初期値の数（new ArrayList<>(数)）
        val elem = module(listOf(WasmBin().u(0).b(0x0B)), extra = listOf(9 to WasmBin().u(1).b(0x01, 0x00).u(big)))
        assertRejectedBeforeParse("elem", elem)
        // import の名前の大きさ（readName の new byte[大きさ]）
        val imp = WasmBin.module(1 to WasmBin().u(1).b(0x60, 0x00, 0x00), 2 to WasmBin().u(1).u(big))
        assertRejectedBeforeParse("import", imp)
        // カスタムセクションの名前の大きさ
        assertRejectedBeforeParse("custom", WasmBin.module(0 to WasmBin().u(big)))
        // 名前のセクション（name）の中の名前の大きさ（NameCustomSection.parse の readName）。部分セクションごとの形
        fun nameSection(subsection: Int, body: WasmBin) =
            WasmBin.module(0 to WasmBin().u(4).bytes("name".toByteArray()).section(subsection, body))
        assertRejectedBeforeParse("name 0（モジュール名）", nameSection(0, WasmBin().u(big)))
        for (id in intArrayOf(1, 5, 6, 7, 8, 9, 11)) {
            assertRejectedBeforeParse("name $id", nameSection(id, WasmBin().u(1).u(0).u(0x7FFF_FFF0L)))
        }
        for (id in intArrayOf(2, 3)) {
            assertRejectedBeforeParse("name $id", nameSection(id, WasmBin().u(1).u(0).u(1).u(0).u(0x7FFF_FFF0L)))
        }
        // 名前のセクションの中の名前の大きさが負なら、Endive は確保せずに止まるので、名前の分は数えない（中身の写しの 7 バイトと、セクションの名前の 4 バイトだけ）
        assertEquals(7L + 4, ParseHeapWork.estimate(nameSection(0, WasmBin().u(0xFFFF_FFFFL))))
        // 大きさが int の外（負になる）なら、Endive は確保せずに止まるので数えない
        assertEquals(0L, ParseHeapWork.estimate(WasmBin.module(0 to WasmBin().u(0xFFFF_FFFFL))))
    }

    @Test
    fun `名前のセクションは、名前の数と長さから数え、長い名前を中身のバイト数の何十倍にも見積もらない`() {
        // 関数の名前（部分セクション 1）を count 個。名前はどれも長さ len
        fun functionNames(count: Int, len: Int): ByteArray {
            val body = WasmBin().u(count.toLong())
            val name = ByteArray(len) { 'a'.code.toByte() }
            for (i in 0 until count) body.u(i.toLong()).u(len.toLong()).bytes(name)
            return WasmBin.module(0 to WasmBin().u(4).bytes("name".toByteArray()).section(1, body))
        }
        val one = functionNames(1, 10)
        val (estimate, b) = ParseHeapWork.breakdown(one)
        assertEquals(1L, b.names)
        // セクションの名前 4 + 中身の写し（id・大きさ・数・番号・名前の大きさ・名前 10 で 15） + 名前の配列 10 + 名前 1 つの分
        assertEquals(4L + 15 + 10 + ParseHeapWork.NAME_ENTRY + ParseHeapWork.NAME_BYTE * 10, estimate)

        // デバッグ情報付きのビルドのような、長い名前の大きな名前のセクション（名前 30 万個 × 30 バイト、約 9.6 MB）は、既定の上限に収まる
        // （名前 1 バイトを 48 と数えていた前は、約 5.3 MB で上限を超えた）。手元のヒープの測定では、この形の parse は 80 MB ほどで通る
        val long = functionNames(300_000, 30)
        val longEstimate = ParseHeapWork.estimate(long)
        println("#1110 名前 30 万個 × 30 バイト（${long.size} バイト）の見積もり: $longEstimate")
        assertTrue(longEstimate < ModuleLimits.DEFAULT.maxParseHeapBytes / 2, "長い名前: $longEstimate")
        assertTrue(longEstimate < long.size.toLong() * 12, "長い名前は中身の 1 バイトを 12 未満に数える: $longEstimate（${long.size} バイト）")
        assertDoesNotThrow { ModulePrescan.check(long, ModuleLimits.DEFAULT, null) }

        // 短い名前（長さ 0）は、名前 1 つ（2 バイト）ごとの項目の分が効く（手元で、100 万個の parse に 70〜80 MB）
        val (shortEstimate, sb) = ParseHeapWork.breakdown(functionNames(1_000_000, 0))
        assertEquals(1_000_000L, sb.names)
        assertTrue(shortEstimate >= 1_000_000L * ParseHeapWork.NAME_ENTRY, "短い名前: $shortEstimate")

        // 局所変数の名前（部分セクション 2）は、組ごとの分も数える
        val locals = WasmBin().u(2).u(0).u(1).u(0).u(1).b('x'.code).u(1).u(0)
        val withGroups = WasmBin.module(0 to WasmBin().u(4).bytes("name".toByteArray()).section(2, locals))
        val (groupEstimate, gb) = ParseHeapWork.breakdown(withGroups)
        assertEquals(1L, gb.names)
        // 名前のない組（数 0）は ListEntry を作らないので数えない
        assertEquals(4L + (2 + locals.out.size()) + 1 + ParseHeapWork.NAME_GROUP + ParseHeapWork.NAME_ENTRY + ParseHeapWork.NAME_BYTE, groupEstimate)
    }

    @Test
    fun `上限ちょうどで通り、1小さい上限で断る`() {
        val wasm = module(listOf(body(intArrayOf(0x20, 0x00, 0x1A), 1000)))
        val (estimate, b) = ParseHeapWork.breakdown(wasm)
        assertEquals(
            ParseHeapWork.FUNCTION + ParseHeapWork.INSTRUCTION * b.instructions,
            estimate,
        )
        assertEquals(estimate, ParseHeapWork.estimate(wasm))
        assertDoesNotThrow { ModulePrescan.check(wasm, ModuleLimits(maxParseHeapBytes = estimate), null) }
        assertParseHeap(assertThrows { ModulePrescan.check(wasm, ModuleLimits(maxParseHeapBytes = estimate - 1), null) }, "上限 ${estimate - 1}")
        // 上限を超えたところで数えるのをやめる
        assertEquals(1001, ParseHeapWork.estimate(wasm, 1000))
    }

    @Test
    fun `燃料なし・燃料ありの読み込みとコンポーネントのcoreモジュールで断る`() {
        val wasm = module(listOf(body(intArrayOf(0x20, 0x00, 0x1A), 1000)))
        val estimate = ParseHeapWork.estimate(wasm)
        val tight = ModuleLimits(maxParseHeapBytes = estimate - 1)
        assertParseHeap(assertThrows { Program.load(runtime, wasm, tight) })
        assertParseHeap(assertThrows { Program.loadMetered(runtime, wasm, tight) })
        assertDoesNotThrow { Program.load(runtime, wasm, ModuleLimits(maxParseHeapBytes = estimate)) }

        val component = wat(
            """
            (component
              (core module %m
                (func (export "f") ${"(nop) ".repeat(200)})))
            """.trimIndent(),
        )
        val loaded = ComponentLoader.load(component, ComponentLimits.DEFAULT)
        val core = ParseHeapWork.estimate(loaded.coreModuleBytes(loaded.coreModules.single()))
        assertDoesNotThrow { ComponentLoader.load(component, ComponentLimits(moduleLimits = ModuleLimits(maxParseHeapBytes = core))) }
        assertParseHeap(assertThrows { ComponentLoader.load(component, ComponentLimits(moduleLimits = ModuleLimits(maxParseHeapBytes = core - 1))) })
    }

    @Test
    fun `燃料の計測コードの挿入と待機点への変換で増えた分を、変換の後のバイト列で断る`() {
        val wasm = wat(
            """
            (module
              (import "wasi_snapshot_preview1" "fd_read" (func %read (param i32 i32 i32 i32) (result i32)))
              (memory (export "memory") 1)
              (func (export "_start")
                (loop %l
                  (drop (call %read (i32.const 0) (i32.const 0) (i32.const 0) (i32.const 0)))
                  (br %l))))
            """.trimIndent(),
        )
        val before = ParseHeapWork.estimate(wasm)
        val metered = ParseHeapWork.estimate(Instrumentation.applyDetailed(wasm, emptySet()).bytes)
        val after = ParseHeapWork.estimate(Instrumentation.applyDetailed(wasm, WasiP1.WAIT_IMPORTS).bytes)
        assertTrue(metered > before && after > metered, "元 $before、挿入の後 $metered、変換の後 $after")
        assertDoesNotThrow { ModulePrescan.check(wasm, ModuleLimits(maxParseHeapBytes = before), null) }
        // 挿入の後で超える（変換の中の parse の前に断る）
        assertParseHeap(
            assertThrows { Program.loadMetered(runtime, wasm, ModuleLimits(maxParseHeapBytes = before), WasiP1.WAIT_IMPORTS) },
            "燃料の計測コードの挿入の後",
        )
        // 変換の後で超える
        assertParseHeap(
            assertThrows { Program.loadMetered(runtime, wasm, ModuleLimits(maxParseHeapBytes = metered), WasiP1.WAIT_IMPORTS) },
            "燃料の計測コードの挿入と待機点への変換の後",
        )
        assertDoesNotThrow { Program.loadMetered(runtime, wasm, ModuleLimits(maxParseHeapBytes = after), WasiP1.WAIT_IMPORTS) }
    }

    @Test
    fun `luaと標準OSのコマンドの見積もりは、変換の前と後で既定の上限に収まる`() {
        val limit = ModuleLimits.DEFAULT.maxParseHeapBytes
        val lua = lua()
        val luaBefore = ParseHeapWork.breakdown(lua)
        val luaAfter = ParseHeapWork.breakdown(Instrumentation.applyDetailed(lua, WasiP1.WAIT_IMPORTS).bytes)
        println("#1110 lua.wasm の parse のヒープの見積もり: 変換の前 ${luaBefore.first}（${luaBefore.second}）、後 ${luaAfter.first}（${luaAfter.second}）、上限 $limit")
        assertTrue(luaAfter.first < limit * 6 / 10, "lua.wasm（挿入と変換の後）: ${luaAfter.first}")
        var largest = 0L
        // bin/lua は lua.wasm と同じもの（上で確かめた）
        for ((name, b) in osCommands().filter { it.first != "bin/lua" }) {
            val after = ParseHeapWork.estimate(Instrumentation.applyDetailed(b, WasiP1.WAIT_IMPORTS).bytes)
            if (after > largest) largest = after
            assertTrue(after < limit / 4, "$name（挿入と変換の後）: $after")
        }
        println("#1110 標準 OS のコマンドの parse のヒープの見積もりの最大（変換の後）: $largest")
        assertDoesNotThrow { Program.loadMetered(runtime, lua, ModuleLimits.DEFAULT, WasiP1.WAIT_IMPORTS) }
    }
}
