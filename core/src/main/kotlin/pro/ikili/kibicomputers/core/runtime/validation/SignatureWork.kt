package pro.ikili.kibicomputers.core.runtime.validation

import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.engine.endive.wasm.types.BlockType
import pro.ikili.kibicomputers.engine.endive.wasm.types.CatchOpCode
import pro.ikili.kibicomputers.engine.endive.wasm.types.Instruction
import pro.ikili.kibicomputers.engine.endive.wasm.types.OpCode
import pro.ikili.kibicomputers.engine.endive.wasm.types.ValType

/**
 * Endive の検証の手間のうち、関数の型の引数・戻り値の数とサブタイプの比べに比例する分を数える（#1038。[ModuleLimits.maxSignatureValidationWork]）。
 *
 * Endive 1.2.0 の検証（`Validator.java`）は、値の並びを確かめるたびに値 1 つずつ `popVal`（期待する型と `ValType.matches`）か `pushVal` をする。
 * 並びの長さは関数の型の引数・戻り値の数（1,000 まで）やラベルの型で決まり、命令 1 つ（2 バイト）で 2,000 回にできる。ここでは、その確かめ
 * 1 回ごとに値の重み（[TypeCosts.weight]。push は 1）の合計を出し、[ModuleLimits.signatureValidationSlack] を超えた分だけを足す
 * （超えない分はバイト数に比例する）。数える確かめは次のとおり（Endive の場所）。
 *
 * - 関数の入口（`validateFunction`。引数をローカルに積み、戻り値の型を確かめる）と、本体の終わり（戻り値を pop）
 * - `call`・`call_indirect`・`call_ref`: 引数を pop・戻り値を push。`return_call*` はさらに、末尾呼び出しの照合（`validateTailCall`。
 *   自分の戻り値を期待する型にする）と `return` の分
 * - ブロックの型が関数の型の `block`・`loop`・`if`・`try_table`: 入口で引数を pop・push、`end` で戻り値を pop・push、`else` で戻り値を pop・引数を push
 * - `br`・`return`: ラベルの型を pop。`br_if`・`br_on_null`・`br_on_non_null`・`br_on_cast*`: pop と push。`br_table`: ラベルごとに pop と push、既定のラベルの pop
 * - `try_table` の catch ごとに、タグの引数の push とラベルの型の pop（`popCtrl`）。`throw`: タグの引数を pop
 * - 関数の型を参照の型にするところ（`ref.func`・関数の型を名指しする `ref.null`・`ref.test`・`ref.cast`・`br_on_cast*`、型つき `select`・値の型の
 *   ブロックの `(ref null? 関数の型)`）: `ValType.resolve` が `FunctionType.hashCode` を取るので、引数と戻り値の数（struct の型は
 *   [ModuleLimits.maxGcValidationWork] が数える）
 * - 期待する型が具体的な型になりうる値 1 つの確かめ（`local.set`・`local.tee`・`global.set`・`table.set`・`table.grow`・`table.fill`、型つき `select`、
 *   struct・array の命令の参照のオペランドとフィールド・要素、`br_on_cast*` の型どうしの照合、定数式の結果、要素の式）は、比べの重みだけ
 *   （値 1 つの分はバイト数に比例するので数えない）。1 命令で値を 2 つ以上比べるもの（`struct.new`・`array.new_fixed`・型つき `select` など）は、
 *   その命令の比べの合計を 1 回の確かめとして slack と比べる（値 1 つずつは slack 以下でも、合計は超えうる）
 * - 親のある型ごとの、親の要素との比べ（`validateTypes`。比べの重みだけ）
 *
 * 届かない場所（`unreachable` の後）も数える（検証はそこも確かめる）。Endive を上げたら、`Validator.java` の `popVals`・`pushVals`・`popVal(`・
 * `labelTypes(`・`validateTailCall`・`.resolve(`・`valType(` を grep し直し、この一覧と合わせる。
 */
internal class SignatureWork(
    private val costs: TypeCosts,
    private val limits: ModuleLimits,
    /** 関数（import を先に）ごとの型の番号 */
    private val funcTypes: IntArray,
    /** タグ（import を先に）ごとの型の番号 */
    private val tagTypes: IntArray,
    /** グローバル（import を先に）の型 */
    private val globalTypes: List<ValType>,
    /** テーブル（import を先に）の要素の型 */
    private val tableTypes: List<ValType>,
) {
    /** 数えた手間 */
    var work: Long = 0L
        private set

    private val slack = limits.signatureValidationSlack.toLong()

    /** どの具体的な型との比べも重み 0（比べの手間のある型がない）なら、比べの重みはどれも足さない */
    private val noCompare = costs.maxValueWeight <= 1

    /**
     * 値 1 つの重みが全部 slack 以下なら、値 1 つだけを比べる確かめ（`local.set` など）はどれも slack を超えないので数えない。
     * 1 命令で値を 2 つ以上比べるもの（`struct.new`・`struct.set`・`array.new`・`array.new_fixed`・`array.set`・`array.fill`・`array.copy`・
     * 型つき `select`・`br_on_cast*`）は、1 つずつは slack 以下でも合計が slack を超えうるので、これでは飛ばさない
     */
    private val cheapValues = costs.maxValueWeight <= slack

    /** struct の型ごとの、フィールドの比べの重みの合計（まだ出していなければ -1） */
    private val structCompare = LongArray(costs.count) { -1L }

    /** 制御の枠ごとに [FRAME] 個: ラベルの重み・数、終わりの型の重み・数、始めの型の重み・数 */
    private var frames = LongArray(FRAME * 16)
    private var depth = 0
    private var selfResultWeight = 0L
    private var locals: List<ValType> = emptyList()
    private var selfType = -1

    private fun add(n: Long) {
        if (n <= slack) return
        work += n - slack
        if (work > limits.maxSignatureValidationWork) {
            throw WasmLoadException(
                "WASM の構造が上限を超える、または壊れている: 関数の型の引数・戻り値とサブタイプの比べの検証の手間が上限 " +
                    "${limits.maxSignatureValidationWork} を超える",
            )
        }
    }

    private fun heap(v: ValType?): Int = TypeShape.heapOf(v)

    private fun valueId(id: Long): ValType? = if (ValType.isValid(id)) {
        try {
            ValType.builder().fromId(id).build()
        } catch (e: RuntimeException) {
            null
        }
    } else {
        null
    }

    /** 関数の型 [t] を参照の型にするとき（`ValType.resolve`）の手間 */
    private fun resolveFunc(t: Int) {
        if (costs.isFunc(t)) add(costs.paramCount(t).toLong() + costs.resultCount(t))
    }

    private fun typeOfFunction(f: Long): Int = if (f in funcTypes.indices) funcTypes[f.toInt()] else -1
    private fun typeOfTag(t: Long): Int = if (t in tagTypes.indices) tagTypes[t.toInt()] else -1

    /** 親のある型ごとの比べ（`validateTypes`） */
    fun subtypeChecks() = costs.forEachSubtypeCheck(::add)

    /** 定数式の結果を型 [expected] と比べる（グローバルの初期値・要素の式・テーブルの初期値） */
    fun constResult(expected: ValType?) {
        if (!cheapValues && !noCompare) add(costs.compareUnits(heap(expected)))
    }

    /** 関数の本体を始める。[typeIdx] は関数の型の番号、[localTypes] は宣言したローカル変数の型 */
    fun beginFunction(typeIdx: Int, localTypes: List<ValType>) {
        val pw = costs.paramWeight(typeIdx)
        val rw = costs.resultWeight(typeIdx)
        add(pw + rw)
        selfResultWeight = rw
        locals = localTypes
        selfType = typeIdx
        depth = 0
        push(rw, costs.resultCount(typeIdx).toLong(), rw, costs.resultCount(typeIdx).toLong(), 0, 0)
    }

    private fun push(labelW: Long, labelC: Long, endW: Long, endC: Long, startW: Long, startC: Long) {
        if ((depth + 1) * FRAME > frames.size) frames = frames.copyOf(frames.size * 2)
        val b = depth * FRAME
        frames[b] = labelW
        frames[b + 1] = labelC
        frames[b + 2] = endW
        frames[b + 3] = endC
        frames[b + 4] = startW
        frames[b + 5] = startC
        depth++
    }

    /** ラベル [n] の枠の先頭（なければ -1。Endive が断る） */
    private fun label(n: Long): Int = if (n in 0 until depth) (depth - 1 - n.toInt()) * FRAME else -1

    private fun labelPop(n: Long) {
        val b = label(n)
        if (b >= 0) add(frames[b])
    }

    private fun labelPopPush(n: Long) {
        val b = label(n)
        if (b >= 0) {
            add(frames[b])
            add(frames[b + 1])
        }
    }

    private fun localWeight(x: Long): Long {
        val t = costs.paramCount(selfType)
        val v = when {
            // 引数の型は関数の型の要素
            x < t -> return costs.elemCompareUnits(selfType, x.toInt())
            x - t < locals.size -> locals[(x - t).toInt()]
            else -> null
        }
        return costs.compareUnits(heap(v))
    }

    private fun call(t: Int, tail: Boolean) {
        add(costs.paramWeight(t))
        add(costs.resultCount(t).toLong())
        if (tail) {
            // validateTailCall（呼ぶ先の戻り値を、自分の戻り値の型と比べる）と VALIDATE_RETURN（自分の戻り値を pop）
            add(selfResultWeight)
            add(selfResultWeight)
        }
    }

    /** 命令 1 つ */
    fun instruction(ins: Instruction) {
        when (ins.opcode()) {
            OpCode.BLOCK, OpCode.LOOP, OpCode.IF, OpCode.TRY_TABLE -> {
                val bt = ins.operand(0)
                var pw = 0L
                var pc = 0L
                var rw = 0L
                var rc = 0L
                if (BlockType.isTypeIndex(bt)) {
                    val t = BlockType.typeIndex(bt).toInt()
                    pw = costs.paramWeight(t)
                    pc = costs.paramCount(t).toLong()
                    rw = costs.resultWeight(t)
                    rc = costs.resultCount(t).toLong()
                } else if (BlockType.isValueType(bt)) {
                    val v = valueId(BlockType.valueTypeId(bt))
                    resolveFunc(heap(v))
                    rw = costs.weight(heap(v))
                    rc = 1
                }
                add(pw)
                add(pc)
                if (ins.opcode() == OpCode.TRY_TABLE) {
                    val catches = try {
                        CatchOpCode.decode(ins.operands())
                    } catch (e: RuntimeException) {
                        emptyList()
                    }
                    for (c in catches) {
                        var pushed = when (c.opcode()) {
                            CatchOpCode.CATCH, CatchOpCode.CATCH_REF -> costs.paramCount(typeOfTag(c.tag().toLong())).toLong()
                            else -> 0L
                        }
                        if (c.opcode() == CatchOpCode.CATCH_REF || c.opcode() == CatchOpCode.CATCH_ALL_REF) pushed++
                        add(pushed)
                        labelPop(c.label().toLong())
                    }
                }
                if (ins.opcode() == OpCode.LOOP) push(pw, pc, rw, rc, pw, pc) else push(rw, rc, rw, rc, pw, pc)
            }
            OpCode.END -> if (depth > 0) {
                val b = (depth - 1) * FRAME
                add(frames[b + 2])
                add(frames[b + 3])
                depth--
            }
            OpCode.ELSE -> if (depth > 0) {
                val b = (depth - 1) * FRAME
                add(frames[b + 2])
                add(frames[b + 5])
            }
            OpCode.BR -> labelPop(ins.operand(0))
            OpCode.BR_IF, OpCode.BR_ON_NULL, OpCode.BR_ON_NON_NULL -> labelPopPush(ins.operand(0))
            OpCode.BR_TABLE -> {
                val n = ins.operandCount()
                for (i in 0 until n - 1) labelPopPush(ins.operand(i))
                if (n > 0) labelPop(ins.operand(n - 1))
            }
            OpCode.BR_ON_CAST, OpCode.BR_ON_CAST_FAIL -> {
                val ht1 = ins.operand(2).toInt()
                val ht2 = ins.operand(3).toInt()
                labelPopPush(ins.operand(1))
                // rt2 <: rt1 の照合と、rt1 の pop（2 つの比べを合わせて slack と比べる）
                if (!noCompare) add(2 * costs.compareUnits(ht1))
                resolveFunc(ht1)
                resolveFunc(ht1)
                resolveFunc(ht2)
            }
            OpCode.RETURN -> add(selfResultWeight)
            OpCode.CALL -> call(typeOfFunction(ins.operand(0)), false)
            OpCode.RETURN_CALL -> call(typeOfFunction(ins.operand(0)), true)
            OpCode.CALL_INDIRECT, OpCode.CALL_REF -> call(ins.operand(0).toInt(), false)
            OpCode.RETURN_CALL_INDIRECT, OpCode.RETURN_CALL_REF -> call(ins.operand(0).toInt(), true)
            OpCode.THROW -> add(costs.paramWeight(typeOfTag(ins.operand(0))))
            OpCode.REF_FUNC -> resolveFunc(typeOfFunction(ins.operand(0)))
            OpCode.REF_NULL, OpCode.REF_TEST, OpCode.REF_TEST_NULL, OpCode.CAST_TEST, OpCode.CAST_TEST_NULL ->
                resolveFunc(ins.operand(0).toInt())
            OpCode.SELECT_T -> for (id in ins.operands()) {
                val h = heap(valueId(id))
                resolveFunc(h)
                // 2 つの値の比べを合わせて slack と比べる
                if (!noCompare) add(2 * costs.compareUnits(h))
            }
            else -> if (!noCompare) valueCompare(ins)
        }
    }

    /**
     * 期待する型が具体的な型になりうる値の確かめの比べの重み。1 命令の比べの合計を 1 回で slack と比べる（値 1 つずつではない）。
     * 値 1 つだけを比べる命令は、[cheapValues] なら slack を超えないので飛ばす
     */
    private fun valueCompare(ins: Instruction) {
        when (ins.opcode()) {
            // 値を 2 つ以上比べる命令
            OpCode.STRUCT_NEW -> {
                val t = ins.operand(0).toInt()
                if (costs.isStruct(t)) add(structFieldsCompare(t))
            }
            OpCode.STRUCT_SET -> {
                val t = ins.operand(0).toInt()
                val f = ins.operand(1)
                add(costs.compareUnits(t) + if (costs.isStruct(t) && f in 0 until costs.elems(t)) costs.elemCompareUnits(t, f.toInt()) else 0L)
            }
            OpCode.ARRAY_NEW, OpCode.ARRAY_SET, OpCode.ARRAY_FILL -> {
                val t = ins.operand(0).toInt()
                add(costs.compareUnits(t) + elemUnits(t))
            }
            OpCode.ARRAY_NEW_FIXED -> {
                val t = ins.operand(0).toInt()
                add((ins.operand(1) and 0xFFFF_FFFFL) * elemUnits(t))
            }
            OpCode.ARRAY_COPY -> {
                val t1 = ins.operand(0).toInt()
                val t2 = ins.operand(1).toInt()
                add(costs.compareUnits(t1) + costs.compareUnits(t2) + elemUnits(t1))
            }
            else -> if (!cheapValues) singleValueCompare(ins)
        }
    }

    /** struct の型 [t] のフィールドを全部比べる重み（型ごとに 1 回だけ足し上げる） */
    private fun structFieldsCompare(t: Int): Long {
        val cached = structCompare[t]
        if (cached >= 0) return cached
        var w = 0L
        for (i in 0 until costs.elems(t)) w += costs.elemCompareUnits(t, i)
        structCompare[t] = w
        return w
    }

    /** 値 1 つだけを比べる確かめの比べの重み */
    private fun singleValueCompare(ins: Instruction) {
        when (ins.opcode()) {
            OpCode.LOCAL_SET, OpCode.LOCAL_TEE -> add(localWeight(ins.operand(0)))
            OpCode.GLOBAL_SET -> {
                val g = ins.operand(0)
                if (g in globalTypes.indices) add(costs.compareUnits(heap(globalTypes[g.toInt()])))
            }
            OpCode.TABLE_SET, OpCode.TABLE_GROW, OpCode.TABLE_FILL -> {
                val x = ins.operand(0)
                if (x in tableTypes.indices) add(costs.compareUnits(heap(tableTypes[x.toInt()])))
            }
            OpCode.STRUCT_GET, OpCode.STRUCT_GET_S, OpCode.STRUCT_GET_U -> add(costs.compareUnits(ins.operand(0).toInt()))
            OpCode.ARRAY_GET, OpCode.ARRAY_GET_S, OpCode.ARRAY_GET_U, OpCode.ARRAY_NEW_DATA, OpCode.ARRAY_NEW_ELEM,
            OpCode.ARRAY_INIT_DATA, OpCode.ARRAY_INIT_ELEM,
            -> add(costs.compareUnits(ins.operand(0).toInt()))
            else -> Unit
        }
    }

    private fun elemUnits(t: Int): Long = if (costs.isArray(t)) costs.elemCompareUnits(t, 0) else 0L

    private companion object {
        const val FRAME = 6
    }
}
