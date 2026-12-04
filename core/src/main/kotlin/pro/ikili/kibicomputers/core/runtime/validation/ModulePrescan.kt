package pro.ikili.kibicomputers.core.runtime.validation

import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import run.endive.wasm.InvalidException
import run.endive.wasm.Parser
import run.endive.wasm.WasmModule
import run.endive.wasm.types.ActiveDataSegment
import run.endive.wasm.types.ActiveElement
import run.endive.wasm.types.BlockType
import run.endive.wasm.types.FunctionImport
import run.endive.wasm.types.GlobalImport
import run.endive.wasm.types.Instruction
import run.endive.wasm.types.OpCode
import run.endive.wasm.types.TableImport
import run.endive.wasm.types.TagImport
import run.endive.wasm.types.TypeSection
import run.endive.wasm.types.ValType
import java.io.ByteArrayInputStream

/**
 * ランタイムに渡す前の、WASM のバイナリの軽い確認（#40）。
 *
 * ランタイムのパーサーは、宣言された数に合わせて確保したり繰り返したりするので、小さなバイト列でも
 * 大きな確保や長い処理をさせられる。ここではバイト列を1回なめて、次を確かめる（どれも [ModuleLimits]）。
 *
 * - ヘッダー（WASM のコアモジュールの version 1）。Component Model のコンポーネント（layer 1）は「version 1 ではない」で断る
 *   （コンポーネントは `Program.loadExecutable` がヘッダーで見分けて `ComponentLoader` で読むので、ここには来ない。#687。
 *   `ComponentLoader` は中の core モジュールの1つずつにこれを当てる）
 * - セクションの大きさが残りに収まる
 * - 各セクションの要素の数が上限以下で、残りのバイト数以下（要素は 1 バイト以上なので、それより多いのは壊れている）
 * - 関数の本体の大きさと、宣言するローカル変数の数
 * - テーブルの最初の要素数
 * - 型の数（rec グループの中の型も 1 つずつ数える）と、型 1 つの親の型の数（1 つまで）と、struct の型のフィールドの数（型 1 つと、全部の合計。#1009）
 * - Endive の parse の中の型の解決（`ValType.resolve`）の手間（具体的な型への参照の数 × 参照先の型の大きさ。#1042。[TypeResolveWork]）。
 *   Endive の parse（ここの検証なしの parse を含む）に入る前に、自前の読みで数える
 * - Endive の parse が使うヒープ（命令・`br_table` の行き先・ローカル変数・要素・データと名前の大きさに比例する。読む前に確保する大きさも。#1110。
 *   [ParseHeapWork]）。型の解決の手間と同じく、Endive の parse に入る前に数える
 * - Endive の parse が名前のセクション（`name`）の名前を番号の順の並びに入れるときに写す量（番号が降順なら名前の数の 2 乗。#1128。
 *   [NameSectionWork]）。これも Endive の parse に入る前に数える
 * - GC の型（struct・array）があれば、ランタイムの検証の手間が struct の型の大きさ・即値に比例する命令（具体的な型を名指しする命令・値の型が具体的な型のブロックと
 *   `array.new_fixed` など）の手間の合計（#1009。[checkWork]）
 * - 型と関数の本体の検証を、Endive 1.2.0 の検証の写し（[FirstErrorValidator]）でなぞり、Endive が検証の失敗をリストに積む最初のところで断る
 *   （#1037。[checkFirstValidationError]。Endive は失敗のたびにスタックトレースつきの例外を積むので、正しくない命令を並べるだけでヒープを使い切らせられる）
 * - 関数の型の引数・戻り値の数、親の型が自分より前にあることとサブタイプの鎖の深さ、具体的な型との比べ 1 回の手間（#1038。[TypeCosts]。どのモジュールにも当てる）
 * - 関数の型の大きさとサブタイプの比べに比例する検証の手間の合計（#1038。[SignatureWork]）。関数の型の確かめも値 1 つの比べも
 *   [ModuleLimits.signatureValidationSlack] 以下のモジュール（GC の型がなければ命令を読まない早道）では 0 なので数えない
 *
 * Endive がその場で投げて止まる検証の失敗（知らないローカル・関数の番号など）と、定数式・要素・データの検証は、ランタイムの検証に任せる
 * （積まずにすぐ止まるので重くならない）。
 */
internal object ModulePrescan {
    private val HEADER = byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00)

    private const val SEC_CUSTOM = 0
    private const val SEC_TYPE = 1
    private const val SEC_IMPORT = 2
    private const val SEC_FUNCTION = 3
    private const val SEC_TABLE = 4
    private const val SEC_MEMORY = 5
    private const val SEC_GLOBAL = 6
    private const val SEC_EXPORT = 7
    private const val SEC_START = 8
    private const val SEC_ELEMENT = 9
    private const val SEC_CODE = 10
    private const val SEC_DATA = 11
    private const val SEC_DATA_COUNT = 12
    private const val SEC_TAG = 13

    /** 型 1 つの親の型の数の上限。WebAssembly の仕様（GC）が決める値で、設定にはしない */
    private const val MAX_SUPER_TYPES = 1

    /** [bytes] を確かめる。だめなら [WasmLoadException] */
    @Throws(WasmLoadException::class)
    fun check(bytes: ByteArray, limits: ModuleLimits, deadline: LoadDeadline?) {
        if (bytes.size > limits.maxBytes) fail("大きすぎる（${bytes.size} バイト。上限 ${limits.maxBytes}）")
        if (bytes.size < HEADER.size) fail("WASM のヘッダーがない")
        for (i in 0 until 4) if (bytes[i] != HEADER[i]) fail("WASM のヘッダーがない")
        for (i in 4 until 8) if (bytes[i] != HEADER[i]) fail("WASM のコアモジュール（version 1）ではない")
        val r = Reader(bytes, HEADER.size, bytes.size)
        var hasGcTypes = false
        var seenTypes = false
        var shape: TypeShape? = null
        while (r.pos < r.end) {
            val id = r.u8()
            val size = r.u32()
            if (size > r.end - r.pos) fail("セクション $id の大きさ $size が残りを超える")
            val s = Reader(bytes, r.pos, r.pos + size.toInt())
            r.pos = s.end
            when (id) {
                SEC_CUSTOM, SEC_START, SEC_DATA_COUNT -> Unit
                SEC_TYPE -> {
                    // Endive も型のセクションが 2 つあれば断る。ここで見る型の表と Endive が読む表を、1 つに決めておく
                    if (seenTypes) fail("型のセクションが 2 つある")
                    seenTypes = true
                    val read = TypeShape()
                    hasGcTypes = checkTypes(s, limits, read)
                    shape = read
                }
                SEC_IMPORT -> s.count("import", limits.maxImports)
                SEC_FUNCTION -> s.count("関数", limits.maxFunctions)
                SEC_TABLE -> checkTables(s, limits)
                SEC_MEMORY -> s.count("メモリ", limits.maxMemories)
                SEC_GLOBAL -> s.count("グローバル", limits.maxGlobals)
                SEC_EXPORT -> s.count("export", limits.maxExports)
                SEC_ELEMENT -> s.count("要素のセグメント", limits.maxElementSegments)
                SEC_CODE -> checkCode(s, limits, deadline)
                SEC_DATA -> s.count("データのセグメント", limits.maxDataSegments)
                SEC_TAG -> s.count("タグ", limits.maxTags)
                else -> fail("知らないセクション $id")
            }
        }
        // 親の番号・鎖の深さ・比べの手間の上限（#1038）。どのモジュールにも当てる
        val costs = TypeCosts.compute(shape ?: TypeShape(), limits)
        deadline?.check("構造の確認")
        // parse の中の型の解決（ValType.resolve）の手間は、Endive の parse に入る前に、自前の読みで数えて断る（#1042。parse は途中で止められない）
        TypeResolveWork.check(bytes, limits.maxTypeResolveWork)
        // parse が使うヒープ（命令・ローカル変数・要素・データの数に比例する）も、Endive の parse に入る前に数えて断る（#1110）
        ParseHeapWork.check(bytes, limits.maxParseHeapBytes)
        // 名前のセクションの名前を並びに入れる写し（番号が降順なら名前の数の 2 乗）も、Endive の parse に入る前に数えて断る（#1128）
        NameSectionWork.check(bytes, limits.maxNameSectionWork)
        deadline?.check("構造の確認")
        // 命令の中身は、Endive の検証なしの parse で読む（後の検証が見るものと同じ並び。自前のデコーダーは作らない）。parse は 1 回にし、
        // GC の手間・関数の型の手間の確かめと検証のなぞりで共有する。parse が失敗するモジュールは、ここでは断らずに通す（後のランタイムの parse が同じところで
        // 失敗して、いつもの理由で断る。重い検証は parse の後なので、そこには届かない。parse の中の型の解決の手間は、上の上限の中に収まる）
        val module = parseUnvalidated(bytes) ?: return
        deadline?.check("構造の確認")
        // 関数の型の確かめも比べも slack 以下なら、関数の型・比べの手間は 0 なので、命令を読まない（GC の型のないふつうのモジュールの早道）。
        // GC の型（struct・array）がなければ、1 命令で比べるのは型つき `select`・`br_on_cast*` の 2 つまでなので、比べの重みの最大の 2 倍で見る
        // （GC の型があれば、フィールド・要素の数だけ比べる命令があるので、いつも命令を読む）
        val slack = limits.signatureValidationSlack.toLong()
        val maxCompare = costs.maxValueWeight - 1
        val signatures = costs.maxSignatureWeight > slack || costs.maxValueWeight > slack || 2 * maxCompare > slack
        if (hasGcTypes || signatures) {
            checkWork(module, limits, deadline)
            deadline?.check("構造の確認")
        }
        // 検証のなぞりは、手間の上限（checkWork）の後。なぞりにも、Endive の検証と同じだけの手間がかかるため
        checkFirstValidationError(module, deadline)
        deadline?.check("構造の確認")
    }

    /**
     * [bytes] の検証の手間の見積もり（[checkWork] が数える値と内訳）を返す。測る・テストで確かめるための口（#1071）。
     *
     * [check] と同じ parse と同じ数え方で、上限（[limits] の [ModuleLimits.maxGcValidationWork]・[ModuleLimits.maxSignatureValidationWork] など）を
     * 超えれば [check] と同じく [WasmLoadException] で断る（本番の [check] の振る舞いは変えない。上限の外の値を見たいときは、上限を上げた [limits] を渡す）。
     * [check] と違い、GC の型も関数の型の手間もないモジュールでも命令を数える。parse できなければ `null`
     */
    @Throws(WasmLoadException::class)
    fun estimateWork(bytes: ByteArray, limits: ModuleLimits): WorkEstimate? {
        val module = parseUnvalidated(bytes) ?: return null
        return checkWork(module, limits, null)
    }

    /**
     * [checkWork] が数える GC の検証の手間（[ModuleLimits.maxGcValidationWork] の単位）の内訳（#1071）。単位はどれも struct のフィールド 1 つ
     * （`array.new_fixed` は要素 1 つ）
     */
    internal class GcWork {
        /** `struct.new`・`struct.new_default` が名指しした型のフィールドの数 */
        var structNew: Long = 0L

        /** そのほかの型を名指しする命令（`struct.get`・`struct.set`・`ref.null`・`ref.test`・`ref.cast`・`br_on_cast*`）の分 */
        var named: Long = 0L

        /** 値の型を即値に持つ命令（型つきの `select`、ブロックの型が値の型のブロック）の分 */
        var valueTypes: Long = 0L

        /** いちばん大きな struct の型で数える命令（`ref.as_non_null`・`br_on_null`・`br_on_non_null`）の分 */
        var widest: Long = 0L

        /** `array.new_fixed` の要素の数 */
        var arrayNewFixed: Long = 0L

        /** 合計（予算と比べる値） */
        val total: Long get() = structNew + named + valueTypes + widest + arrayNewFixed

        override fun toString(): String =
            "total=$total (struct.new=$structNew, named=$named, valueTypes=$valueTypes, widest=$widest, array.new_fixed=$arrayNewFixed)"
    }

    /** [estimateWork] の結果。[gc] は GC の手間、[signature] は関数の型とサブタイプの比べの手間（[SignatureWork]。#1038） */
    internal class WorkEstimate(val gc: GcWork, val signature: Long, val structTypes: Int, val maxStructFields: Long) {
        override fun toString(): String = "gc=[$gc] signature=$signature structTypes=$structTypes maxStructFields=$maxStructFields"
    }

    /** [bytes] を Endive の検証なしの parse で読む。読めなければ `null`（[check] は断らずに通す） */
    private fun parseUnvalidated(bytes: ByteArray): WasmModule? = try {
        // 後の Endive の読み込み（`Parser.parse(bytes)`）と、検証のありなしだけが違う設定にする（読む section・custom section の読み手は既定のまま）
        Parser.builder().withValidation(false).build().parse { ByteArrayInputStream(bytes) }
    } catch (e: RuntimeException) {
        null
    } catch (e: StackOverflowError) {
        null
    }

    /**
     * Endive 1.2.0 の検証（型と関数の本体）を、同じ手順の写し（[FirstErrorValidator]）でなぞり、Endive が検証の失敗を積む最初のところで断る（#1037）。
     *
     * Endive の `Validator` は、オペランドの足りない pop・型の食い違い・初期化していないローカルの読み出し・ブロックの終わりの高さの食い違い
     * （`popVal`・`popRef`・`getLocal`・`popCtrl`）のたびに、スタックトレースつきの `InvalidException` を作ってリストに積み、関数の終わりに
     * まとめて投げる。届く場所に正しくない命令を並べるだけで、関数 1 つ（本体は最大 [ModuleLimits.maxFunctionBodyBytes]）で数 GB の
     * ヒープを使わせられる（1 MB の `i32.add` で約 900 MB）。写しは同じ手順をたどり、最初に積むところで止まる（[FirstErrorValidator.DeferredError]）。
     * そこまでは Endive と同じ道なので、ここで断るモジュールは Endive も必ず断る（正しいモジュールを断ることはない）。ここで通したモジュールは、
     * Endive の検証でエラーを 1 件も積まない（積む前に、その場で投げて止まるか、通る）。
     *
     * 写しがその場で投げる例外（`unknown local` など。Endive も同じところでその場で投げる）と、写しの組み立ての失敗は、断らずに通す
     * （Endive が同じところで、いつもの理由で断る。それまでにエラーを積んでいないので、重くならない）。
     *
     * 断るときのメッセージは、最初の 1 件だけ（Endive のように全部はつながない）。原因（`cause`）は、同じ文面の `InvalidException`
     */
    private fun checkFirstValidationError(module: WasmModule, deadline: LoadDeadline?) {
        try {
            val validator = FirstErrorValidator(module) { deadline?.check("構造の確認（検証のなぞり）") }
            // Endive の `WasmModule.Builder.build()` と同じ順。型の検証で投げれば、Endive は関数の本体を検証しない
            validator.validateTypes()
            validator.validateFunctions()
        } catch (e: FirstErrorValidator.DeferredError) {
            val message = "関数 ${e.function} の命令 ${e.instruction}: ${e.message}"
            throw WasmLoadException("WASM の検証に通らない: $message", InvalidException(message))
        } catch (e: WasmLoadException) {
            throw e // 時間の上限
        } catch (e: RuntimeException) {
            return
        } catch (e: StackOverflowError) {
            return
        }
    }

    /**
     * 型のセクションを読み、型の数とフィールドの数を確かめる。GC の型（struct か array）があれば `true`
     *
     * 読み方は Endive 1.2.0 の `Parser.parseTypeSection` と合わせる（ずれると、ここで見た型の並びと Endive が検証する並びが違い、上限が効かなくなる）。
     * 値の型のコードと型の形の識別子は、`readVarUInt32`（最短でない符号化も受け付ける）で読む。
     * `0x4E` は subtype のベクター、`0x50`・`0x4F` は親の型の番号のベクター（仕様どおり 1 つまで。2 つ以上は断る）と comptype、ほかは comptype だけ。comptype は
     * `0x5E`（array）・`0x5F`（struct）・`0x60`（関数）で、ほかは断る（Endive も断る）。読み終わったあとにセクションの読み残しがあれば断る
     * （Endive は section size mismatch で断る）
     */
    private fun checkTypes(s: Reader, limits: ModuleLimits, shape: TypeShape): Boolean {
        val groups = s.count("型", limits.maxTypes)
        var types = 0
        var totalFields = 0L
        var gc = false
        fun subType(head: Long) {
            var form = head
            var superIdx = -1L
            if (form == 0x50L || form == 0x4FL) {
                // WebAssembly の仕様（GC）は、親の型を 1 つまでにする（sub final? x* comptype の |x*| ≤ 1）。Endive 1.2.0 は 2 つ以上も断らず、
                // 親の数だけ型の検証（`validateStructSubtype`）・`SubType.hashCode()`・`ValType.heapTypeSubtype` が走るので、仕様どおり断る（#1009）
                val supers = s.count("親の型", limits.maxTypes)
                if (supers > MAX_SUPER_TYPES) fail("型 $types の親の型の数 $supers が上限 $MAX_SUPER_TYPES を超える（仕様では親は 1 つまで）")
                // 親の番号は TypeCosts が「自分より前」と鎖の深さを確かめる（#1038）
                if (supers == 1) superIdx = s.u32()
                form = s.u32()
            }
            when (form) {
                0x5EL -> {
                    shape.beginType(TypeShape.ARRAY, superIdx)
                    shape.addElem(s.fieldType())
                    gc = true
                }
                0x5FL -> {
                    val count = s.u32()
                    if (count > limits.maxStructFields) fail("struct の型 $types のフィールドの数 $count が上限 ${limits.maxStructFields} を超える")
                    if (count > s.end - s.pos) fail("struct の型 $types のフィールドの数 $count が型のセクションの大きさに合わない")
                    totalFields += count
                    if (totalFields > limits.maxTotalStructFields) fail("struct の型のフィールドの数の合計が上限 ${limits.maxTotalStructFields} を超える")
                    shape.beginType(TypeShape.STRUCT, superIdx)
                    repeat(count.toInt()) { shape.addElem(s.fieldType()) }
                    gc = true
                }
                0x60L -> {
                    // 引数・戻り値の数の上限（#1038）。Endive の WasmLimits の同じ値は、Endive のどこからも使われていない
                    shape.beginType(TypeShape.FUNC, superIdx)
                    repeat(s.count("型 $types の関数の型の引数", limits.maxFunctionParams)) { shape.addElem(s.valType()) }
                    shape.markParams()
                    repeat(s.count("型 $types の関数の型の戻り値", limits.maxFunctionResults)) { shape.addElem(s.valType()) }
                }
                else -> fail("知らない型の形 0x${form.toString(16)}")
            }
            if (++types > limits.maxTypes) fail("型の数（rec グループの中の型も数える）が上限 ${limits.maxTypes} を超える")
        }
        repeat(groups) {
            val head = s.u32()
            shape.beginGroup()
            if (head == 0x4EL) {
                repeat(s.count("rec グループの型", limits.maxTypes)) { subType(s.u32()) }
            } else {
                subType(head)
            }
        }
        if (s.pos != s.end) fail("型のセクションの大きさに合わない（${s.end - s.pos} バイトが読み残される）")
        return gc
    }

    /**
     * Endive の型の表から、平らな型の番号（rec グループの中の型を 1 つずつ数えた番号）ごとの struct のフィールドの数（struct でない型は 0）を作る。
     * [checkTypes] と同じ上限を、Endive が読んだ表にも当てる（2 つの読み方が食い違っても、上限が効くように）
     */
    private fun structFieldCounts(types: TypeSection, limits: ModuleLimits): IntArray {
        val n = types.subTypeCount()
        if (n > limits.maxTypes) fail("型の数（rec グループの中の型も数える）が上限 ${limits.maxTypes} を超える")
        val counts = IntArray(n)
        var total = 0L
        for (i in 0 until n) {
            val fields = types.getSubType(i).compType().structType()?.fieldTypes()?.size ?: continue
            if (fields > limits.maxStructFields) fail("struct の型 $i のフィールドの数 $fields が上限 ${limits.maxStructFields} を超える")
            total += fields
            if (total > limits.maxTotalStructFields) fail("struct の型のフィールドの数の合計が上限 ${limits.maxTotalStructFields} を超える")
            counts[i] = fields
        }
        return counts
    }

    /**
     * ランタイムの検証の手間のうち、struct の型の大きさ・即値に比例する分を数え、上限（[ModuleLimits.maxGcValidationWork]）を超えれば断る（#1009）。
     *
     * Endive 1.2.0 の検証（`Validator.java`）は、`struct.new` 1 つごとに型の全フィールドを、`array.new_fixed` 1 つごとに即値の数だけ
     * オペランドを確かめる。また、具体的な型を指す参照の型を作るたび（`valType(opcode, typeIdx)` → `ValType.resolve`）に、参照先の
     * `SubType.hashCode()` を取り直す（覚えていないので、struct なら全フィールドを走査する）。どれも型・即値の大きさに上限がないので、
     * 小さなモジュールで検証を何時間にも延ばせ、検証は途中で止められない。そこで、関数の本体と全部の定数式（グローバルの初期値、
     * 要素の式と offset、データの offset、テーブルの初期値）の全部の命令について、次を足し上げる（struct でない型は 0 と数える）。
     *
     * - 型を名指しする命令（`struct.new`・`struct.new_default`・`struct.get`・`struct.get_s`・`struct.get_u`・`struct.set`・`ref.null`・
     *   `ref.test`・`ref.cast`（null つきも））: 名指しした型のフィールドの数。`br_on_cast`・`br_on_cast_fail` は、
     *   1 つ目の型を 2 回、2 つ目の型を 1 回作るので、その分
     * - 値の型を即値に持つ命令（型つきの `select` と、ブロックの型が値の型の `block`・`loop`・`if`・`try_table`）: 長い形の
     *   `(ref null? 具体的な型)` なら、その型のフィールドの数。短い形の抽象の型（funcref・externref・anyref など）は、型の番号が 0 でも
     *   Endive が resolve しない（`resolvedFunctionTypeId` が立たない）ので 0。ブロックの型が関数の型の番号・空のときも 0
     * - スタックの参照の型を作り直す命令（`ref.as_non_null`・`br_on_null`・`br_on_non_null`）: 即値がなく、どの型かは型の推論をしないと
     *   分からないので、いちばん大きな struct の型のフィールドの数
     * - `array.new_fixed`: 要素の数（1 つで重くできるので、1 つの要素の数にも上限（[ModuleLimits.maxArrayNewFixed]）を置く）
     *
     * array の型は大きさが決まっている（フィールド 1 つ。親の型は [checkTypes] が 1 つまでに絞る）ので数えない。関数の型の大きさ
     * （引数・戻り値。関数の型を参照の型にする resolve も）とサブタイプの比べは、同じ parse・同じ命令の走査で [SignatureWork] が数える（#1038。
     * 予算は [ModuleLimits.maxSignatureValidationWork] で別。この予算の数え方は変えない）。
     *
     * Endive 1.2.0 が検証の中で `ValType.resolve` を呼ぶ場所は、`Validator.valType(long)`（型つきの `select` と、`getReturns` のブロックの型）と
     * `Validator.valType(opcode, typeIdx)`（`ref.null`・`ref.func`・struct と array の命令・`br_on_*`・`ref.as_non_null` など）の 2 つだけ。
     * `ref.func` と関数の型を指す参照の型は [SignatureWork]（#1038）、array の命令は array の型（数えない）。Endive を上げたら `.resolve(` と `valType(` を grep し直す。
     * 届かない場所（`unreachable` の後）も数える（検証はそこも確かめる）。テーブルの初期値は、式を書かないテーブルにも Endive が
     * `ref.null <要素の型>` を補うので、その分も数える。
     *
     * 型の表と命令は Endive の検証なしの parse（[parseUnvalidated]。[checkFirstValidationError] と共有する）で読む（後の検証が見るものと
     * 同じ並び。自前の読み手の表は使わない）。parse が失敗するモジュールは、ここに来ない（[check] が断らずに通す）。
     *
     * この parse 自体の中の型の解決（`ValType.resolve`。型の大きさ × 具体的な型への参照の数）は、parse の前に [TypeResolveWork] が数えて
     * 上限（[ModuleLimits.maxTypeResolveWork]）で抑える（#1042）。
     *
     * 数えるのは検証の手間だけ。検証の後のコンパイル（`MachineFactoryCompiler`。`Emitters.valType` が `resolve` する）と `WasmAnalyzer` には、
     * ここで 0 と数えるふつうの命令（`drop`・`local.tee`・`select`・`ref.is_null`・値を運ぶ分岐・`table.get`・`table.set`・`table.grow`・
     * `table.fill`）で、同じ「struct の型の大きさ × 命令の数」の手間が残る。そちらは、パースと検証の後、コンパイルに入る前に
     * [CompileWork] が見積もって断る（#1079。[ModuleLimits.maxCompileWork]）
     *
     * 数えた値は、内訳（[GcWork]）と [SignatureWork] の値を [WorkEstimate] で返す（#1071。測る口は [estimateWork]）
     */
    private fun checkWork(module: WasmModule, limits: ModuleLimits, deadline: LoadDeadline?): WorkEstimate {
        val typeSection = module.typeSection()
        // フィールドの数は、Endive が読んだ型の表（後の検証が見るもの）から取る。自前の読み手の表には頼らない
        val structFields = structFieldCounts(typeSection, limits)
        val maxFields = structFields.maxOrNull()?.toLong() ?: 0L
        // struct の型の数（フィールドが 0 の struct も数える。structFields は struct でない型も 0 になるので、そこからは数えられない）
        val structTypeCount = (0 until typeSection.subTypeCount()).count { typeSection.getSubType(it).compType().structType() != null }
        // 関数の型とサブタイプの比べの手間（#1038）も、Endive が読んだ型の表から作り、自前の読み手と同じ上限を当てる。比べの重みは、
        // 構造で等しい別の型がない型を、成功する比べの上界で数える（#1118。失敗する比べは、この後の検証のなぞりが最初の 1 回で断る）
        val sig = signatureWork(TypeCosts.compute(TypeShape.of(typeSection), limits, TypeClasses.uniqueTypes(typeSection)), limits, module)
        sig.subtypeChecks()

        /** 型の番号（ヒープの型。抽象の型は負）[heapType] が struct の型なら、そのフィールドの数。ほかは 0 */
        fun fields(heapType: Long): Long = if (heapType in structFields.indices) structFields[heapType.toInt()].toLong() else 0L

        /**
         * 値の型の id [id] を Endive が `ValType.resolve` するときの手間。Endive は `Builder.build()` が `resolvedFunctionTypeId` を立てた型
         * （長い形の `(ref null? 具体的な型)`）だけ、参照先の `SubType.hashCode()` を取り直す。短い形の抽象の型（funcref・externref・anyref など）と
         * 抽象のヒープの型は、型の番号が 0 でも立たないので、0 と数える
         */
        fun valTypeWork(id: Long): Long {
            if (!ValType.isValid(id)) return 0L
            val resolved = try {
                ValType.builder().fromId(id).build().resolvedFunctionTypeId()
            } catch (e: RuntimeException) {
                return 0L
            }
            return if (resolved >= 0) fields(resolved.toLong()) else 0L
        }
        val work = GcWork()
        var seen = 0
        fun add(ins: Instruction) {
            if (deadline != null && ++seen and 0xffff == 0) deadline.check("構造の確認")
            sig.instruction(ins)
            when (ins.opcode()) {
                OpCode.STRUCT_NEW, OpCode.STRUCT_NEW_DEFAULT -> work.structNew += fields(ins.operand(0))
                OpCode.STRUCT_GET, OpCode.STRUCT_GET_S, OpCode.STRUCT_GET_U,
                OpCode.STRUCT_SET, OpCode.REF_NULL, OpCode.REF_TEST, OpCode.REF_TEST_NULL, OpCode.CAST_TEST, OpCode.CAST_TEST_NULL,
                -> work.named += fields(ins.operand(0))
                OpCode.BR_ON_CAST, OpCode.BR_ON_CAST_FAIL -> work.named += 2 * fields(ins.operand(2)) + fields(ins.operand(3))
                // 即値は値の型の id（参照の型なら、上位 32 ビットが型の番号）。Endive は 2 つ以上なら resolve の前に断るが、全部数える
                OpCode.SELECT_T -> for (id in ins.operands()) work.valueTypes += valTypeWork(id)
                // ブロックの型が値の型のとき、Endive の `getReturns` が `ValType.resolve` する（parse は id を作るだけで resolve しない）。
                // 関数の型の番号・空のブロックの型は、ここでは resolve しない
                OpCode.BLOCK, OpCode.LOOP, OpCode.IF, OpCode.TRY_TABLE -> {
                    val blockType = ins.operand(0)
                    if (BlockType.isValueType(blockType)) work.valueTypes += valTypeWork(BlockType.valueTypeId(blockType))
                }
                OpCode.REF_AS_NON_NULL, OpCode.BR_ON_NULL, OpCode.BR_ON_NON_NULL -> work.widest += maxFields
                OpCode.ARRAY_NEW_FIXED -> {
                    val n = ins.operand(1) and 0xFFFF_FFFFL
                    if (n > limits.maxArrayNewFixed) fail("array.new_fixed の要素の数 $n が上限 ${limits.maxArrayNewFixed} を超える")
                    work.arrayNewFixed += n
                }
                else -> return
            }
            // 1 つ足す分は 2^32 未満なので、上限（Long）を超えたところで止めれば桁あふれしない
            if (work.total > limits.maxGcValidationWork) {
                fail("GC の型を使う命令の検証の手間（struct のフィールド・array.new_fixed の要素の数の合計）が上限 ${limits.maxGcValidationWork} を超える")
            }
        }
        // 定数式（Endive の validateTables・validateGlobals・validateElements・validateData が確かめるもの）
        val tables = module.tableSection()
        for (i in 0 until tables.tableCount()) {
            val table = tables.getTable(i)
            table.initialize()?.forEach(::add)
            sig.constResult(table.elementType())
        }
        for (g in module.globalSection().globals()) {
            g.initInstructions().forEach(::add)
            sig.constResult(g.valueType())
        }
        for (el in module.elementSection().elements()) {
            if (el is ActiveElement) el.offset().forEach(::add)
            for (init in el.initializers()) {
                init.forEach(::add)
                sig.constResult(el.type())
            }
        }
        for (segment in module.dataSection().dataSegments()) if (segment is ActiveDataSegment) segment.offsetInstructions().forEach(::add)
        val functions = module.functionSection()
        for ((i, body) in module.codeSection().functionBodies().withIndex()) {
            sig.beginFunction(if (i < functions.functionCount()) functions.getFunctionType(i) else -1, body.localTypes())
            body.instructions().forEach(::add)
            if (deadline != null && i and 0xff == 0xff) deadline.check("構造の確認")
        }
        return WorkEstimate(work, sig.work, structTypeCount, maxFields)
    }

    /** Endive の parse の結果から、関数・タグ・グローバル・テーブルの型を import を先に並べて [SignatureWork] を作る */
    private fun signatureWork(costs: TypeCosts, limits: ModuleLimits, module: WasmModule): SignatureWork {
        val funcTypes = ArrayList<Int>()
        val tagTypes = ArrayList<Int>()
        val globalTypes = ArrayList<ValType>()
        val tableTypes = ArrayList<ValType>()
        val imports = module.importSection()
        for (i in 0 until imports.importCount()) {
            when (val im = imports.getImport(i)) {
                is FunctionImport -> funcTypes += im.typeIndex()
                is TagImport -> tagTypes += im.tagType().typeIdx()
                is GlobalImport -> globalTypes += im.type()
                is TableImport -> tableTypes += im.entryType()
                else -> Unit
            }
        }
        val functions = module.functionSection()
        for (i in 0 until functions.functionCount()) funcTypes += functions.getFunctionType(i)
        module.tagSection().ifPresent { tags -> for (i in 0 until tags.tagCount()) tagTypes += tags.getTag(i).typeIdx() }
        for (g in module.globalSection().globals()) globalTypes += g.valueType()
        val tables = module.tableSection()
        for (i in 0 until tables.tableCount()) tableTypes += tables.getTable(i).elementType()
        return SignatureWork(costs, limits, funcTypes.toIntArray(), tagTypes.toIntArray(), globalTypes, tableTypes)
    }

    private fun checkTables(s: Reader, limits: ModuleLimits) {
        val n = s.count("テーブル", limits.maxTables)
        repeat(n) {
            // 先頭は Endive の parseTableSection と同じく readVarUInt32 で読む（最短でない符号化の 0xC0 0x00 も 0x40 になる）。
            // 初期値の式を持つ形（0x40 0x00 から始まる）は、燃料の計測コードの挿入が対応していないので断る
            val head = s.u32()
            if (head == 0x40L) fail("初期値の式を持つテーブルには対応していない")
            s.valTypeFrom(head)
            val flags = s.u8()
            if (flags and 0x04 != 0) fail("64 ビットのテーブルには対応していない")
            val min = s.u32()
            if (flags and 0x01 != 0) s.u32()
            if (min > limits.maxTableElements) fail("テーブルの最初の要素数 $min が上限 ${limits.maxTableElements} を超える")
        }
        // Endive も読み残しを section size mismatch で断る。読み方がずれたまま通さない
        if (s.pos != s.end) fail("テーブルのセクションの大きさに合わない（${s.end - s.pos} バイトが読み残される）")
    }

    private fun checkCode(s: Reader, limits: ModuleLimits, deadline: LoadDeadline?) {
        val n = s.count("関数の本体", limits.maxFunctions)
        for (i in 0 until n) {
            val size = s.u32()
            if (size > s.end - s.pos) fail("関数 $i の本体の大きさ $size が残りを超える")
            if (size > limits.maxFunctionBodyBytes) fail("関数 $i の本体が大きすぎる（$size バイト。上限 ${limits.maxFunctionBodyBytes}）")
            val body = Reader(s.bytes, s.pos, s.pos + size.toInt())
            s.pos = body.end
            val groups = body.u32()
            if (groups > body.end - body.pos) fail("関数 $i のローカル変数の宣言が壊れている")
            var locals = 0L
            for (g in 0 until groups) {
                locals += body.u32()
                if (locals > limits.maxLocalsPerFunction) fail("関数 $i のローカル変数が多すぎる（上限 ${limits.maxLocalsPerFunction}）")
                body.valType()
            }
            if (deadline != null && i and 0xff == 0xff) deadline.check("構造の確認")
        }
    }

    private fun fail(message: String): Nothing = throw WasmLoadException("WASM の構造が上限を超える、または壊れている: $message")

    /** [bytes] の [pos]〜[end] を読む */
    private class Reader(val bytes: ByteArray, var pos: Int, val end: Int) {
        fun peek(): Int {
            if (pos >= end) fail("途中で終わっている")
            return bytes[pos].toInt() and 0xff
        }

        fun u8(): Int = peek().also { pos++ }

        /** 符号なし LEB128 の 32 ビット */
        fun u32(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val b = u8()
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) break
                shift += 7
                if (shift >= 35) fail("整数が長すぎる")
            }
            if (result > 0xffff_ffffL) fail("整数が 32 ビットを超える")
            return result
        }

        /**
         * ヒープの型（符号つき LEB128）。Endive 1.2.0 と同じく `readVarSInt32` で読む（最大 5 バイト、最短でない符号化も受け、Int の範囲の外は断る）。
         * 具体的な型（0 以上）ならその番号、抽象の型（負）なら -1
         */
        fun heapType(): Int {
            var result = 0L
            var shift = 0
            var n = 0
            var b: Int
            do {
                n++
                b = u8()
                if (b and 0x80 != 0 && n >= 5) fail("整数が長すぎる")
                result = result or ((b and 0x7f).toLong() shl shift)
                shift += 7
            } while (b and 0x80 != 0)
            if (b and 0x40 != 0) result = result or -(1L shl shift)
            if (result < Int.MIN_VALUE || result > Int.MAX_VALUE) fail("整数が 32 ビットを超える")
            return if (result >= 0) result.toInt() else -1
        }

        /** ベクターの数を読み、上限と残りのバイト数で確かめる */
        fun count(what: String, max: Int): Int {
            val n = u32()
            if (n > max) fail("${what}の数 $n が上限 $max を超える")
            if (n > end - pos) fail("${what}の数 $n がセクションの大きさに合わない")
            return n.toInt()
        }

        /** struct・array のフィールドの型（i8・i16 か値の型と、可変かの 1 バイト）を読む。具体的な型を指す参照ならその番号、ほかは -1 */
        fun fieldType(): Int {
            val heap = valType() // i8・i16（0x78・0x77）も、後ろに何も付かない 1 つの型のコードとして同じに読める
            u8()
            return heap
        }

        /**
         * 値の型（参照の型を含む）を読み飛ばす。型のコードは Endive と同じ `readVarUInt32`（最大 5 バイトで、最短でない符号化も受ける）で読み、
         * 0x63・0x64 のときだけヒープの型が付く。ほかのコードは、どんなバイトでも 1 つの型として読む（検査は Endive に任せる）。
         * 具体的な型を指す参照ならその番号、ほかは -1
         */
        fun valType(): Int = valTypeFrom(u32())

        /** 型のコード [code] を読んだあとの、値の型の残り（参照の型のヒープの型）を読む。具体的な型を指す参照ならその番号、ほかは -1 */
        fun valTypeFrom(code: Long): Int = if (code == 0x63L || code == 0x64L) heapType() else -1
    }
}
