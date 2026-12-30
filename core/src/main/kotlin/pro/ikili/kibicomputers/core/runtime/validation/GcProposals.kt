package pro.ikili.kibicomputers.core.runtime.validation

import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.engine.endive.wasm.WasmModule
import pro.ikili.kibicomputers.engine.endive.wasm.types.ActiveDataSegment
import pro.ikili.kibicomputers.engine.endive.wasm.types.ActiveElement
import pro.ikili.kibicomputers.engine.endive.wasm.types.BlockType
import pro.ikili.kibicomputers.engine.endive.wasm.types.GlobalImport
import pro.ikili.kibicomputers.engine.endive.wasm.types.Instruction
import pro.ikili.kibicomputers.engine.endive.wasm.types.OpCode
import pro.ikili.kibicomputers.engine.endive.wasm.types.TableImport
import pro.ikili.kibicomputers.engine.endive.wasm.types.ValType
import pro.ikili.kibicomputers.engine.endive.wasm.types.ValType.TypeIdxCode

/**
 * WasmGC と型付き関数参照の提案を使うモジュールを断る（#1272）。保存できる方式がまだないため。何を断るかの決まりは
 * `docs/design/stage1-basic-os.md` の決定 2。
 *
 * 型のセクションの struct・array・親のある型・具体的な型への参照は、[ModulePrescan] が型のセクションを読むときに断る（上限の理由に化けないように早く）。
 * ここの [findUse] は、Endive の検証なしの parse の結果から、残りの場所を見る。スタックの型は推論せず、書かれた型と即値だけを見る
 * （`ref.func` の結果の型は `(ref $t)` だが、即値は関数の番号だけなので通す）。null を許さない参照型は、型付き関数参照の提案が足したものなので、
 * func・extern・exn の系統でも、書かれていれば断る（要素のセグメントの型は除く）
 */
internal object GcProposals {
    /** GC の抽象のヒープの型（any の系統）。func・extern・exn の系統（nofunc などを含む）の `ref.null` は断らない */
    private val GC_HEAP_TYPES: Set<Long> = listOf(
        TypeIdxCode.ANY, TypeIdxCode.EQ, TypeIdxCode.I31, TypeIdxCode.STRUCT, TypeIdxCode.ARRAY, TypeIdxCode.NONE,
    ).mapTo(HashSet()) { it.code().toLong() }

    /** 使っている場所 [use] を理由にして断る */
    fun reject(use: String): Nothing =
        throw WasmLoadException("WasmGC・型付き関数参照には対応していない: $use", userReason = UserReasons.GC)

    /**
     * [module] が GC・型付き関数参照を使っていれば断る。[findUse] に、型のセクションの struct・array・親のある型を足したもの。
     *
     * 本番の読み込みでは [ModulePrescan] がもう断っているので、当たらない。燃料の挿入と待機点への変換が、構造の確認を通さずに呼ばれたとき
     * （上限なしの読み込みなど）にも、数えないまま・型を追えないまま通さないための確かめ（#1305）
     */
    fun rejectAny(module: WasmModule) {
        val types = module.typeSection()
        for (i in 0 until types.subTypeCount()) {
            val sub = types.getSubType(i)
            if (sub.compType().funcType() == null) reject("型 $i が struct か array")
            if (sub.typeIdx().isNotEmpty()) reject("型 $i が親の型を持つ")
        }
        findUse(module)?.let(::reject)
    }

    /** [module] が GC・型付き関数参照を使う最初の場所の説明。使っていなければ `null`。[deadline] を途中で確かめる */
    fun findUse(module: WasmModule, deadline: LoadDeadline? = null): String? {
        val types = module.typeSection()
        for (i in 0 until types.subTypeCount()) {
            val func = types.getSubType(i).compType().funcType() ?: continue
            for (t in func.params() + func.returns()) typeUse(t)?.let { return "型 $i の関数の型: $it" }
        }
        val imports = module.importSection()
        for (i in 0 until imports.importCount()) {
            val type = when (val im = imports.getImport(i)) {
                is GlobalImport -> im.type()
                is TableImport -> im.entryType()
                else -> continue
            }
            typeUse(type)?.let { return "import $i: $it" }
        }

        var seen = 0
        fun scan(code: Iterable<Instruction>): String? {
            for (ins in code) {
                if (deadline != null && ++seen and 0xffff == 0) deadline.check("構造の確認")
                instructionUse(ins)?.let { return it }
            }
            return null
        }
        val tables = module.tableSection()
        for (i in 0 until tables.tableCount()) {
            val table = tables.getTable(i)
            (typeUse(table.elementType()) ?: table.initialize()?.let(::scan))?.let { return "テーブル $i: $it" }
        }
        for ((i, g) in module.globalSection().globals().withIndex()) {
            (typeUse(g.valueType()) ?: scan(g.initInstructions()))?.let { return "グローバル $i: $it" }
        }
        for ((i, el) in module.elementSection().elements().withIndex()) {
            // 要素のセグメントの型は、null を許さないかを見ない。関数の番号で並べる形は、書かれていなくても Endive の parse の結果が (ref func) になる。
            // 値が移る先の表・ローカルの型は、それぞれの場所で見る
            val use = heapTypeUse(el.type())
                ?: (el as? ActiveElement)?.let { scan(it.offset()) }
                ?: el.initializers().firstNotNullOfOrNull(::scan)
            if (use != null) return "要素のセグメント $i: $use"
        }
        for ((i, segment) in module.dataSection().dataSegments().withIndex()) {
            if (segment is ActiveDataSegment) scan(segment.offsetInstructions())?.let { return "データのセグメント $i: $it" }
        }
        for ((i, body) in module.codeSection().functionBodies().withIndex()) {
            (body.localTypes().firstNotNullOfOrNull(::typeUse) ?: scan(body.instructions()))?.let { return "関数の本体 $i: $it" }
            if (deadline != null && i and 0xff == 0xff) deadline.check("構造の確認")
        }
        return null
    }

    private fun instructionUse(ins: Instruction): String? {
        val op = ins.opcode()
        return when (op) {
            // 即値はヒープの型の番号そのもの（0 以上なら具体的な型、負なら抽象の型）
            OpCode.REF_NULL -> heapUse(ins.operand(0))
            OpCode.SELECT_T -> ins.operands().firstNotNullOfOrNull(::valTypeIdUse)
            OpCode.BLOCK, OpCode.LOOP, OpCode.IF, OpCode.TRY_TABLE -> {
                val type = ins.operand(0)
                if (BlockType.isValueType(type)) valTypeIdUse(BlockType.valueTypeId(type)) else null
            }
            OpCode.CALL_REF, OpCode.RETURN_CALL_REF, OpCode.REF_EQ, OpCode.REF_AS_NON_NULL, OpCode.BR_ON_NULL, OpCode.BR_ON_NON_NULL -> "命令 $op"
            // 0xFB の接頭辞の命令（struct・array・i31・キャスト）は全部 GC の提案のもの
            else -> if (op.opcode() ushr 8 == 0xFB) "命令 $op" else null
        }
    }

    private fun LongArray.firstNotNullOfOrNull(use: (Long) -> String?): String? {
        for (id in this) use(id)?.let { return it }
        return null
    }

    private fun valTypeIdUse(id: Long): String? {
        if (!ValType.isValid(id)) return null
        val type = try {
            ValType.builder().fromId(id).build()
        } catch (e: RuntimeException) {
            return null // 正しくない型は、後の検証が断る
        }
        return typeUse(type)
    }

    /** 値の型 [type] の使い方。具体的な型と GC の型（[heapTypeUse]）のほかに、null を許さない参照型も断る */
    private fun typeUse(type: ValType): String? =
        heapTypeUse(type) ?: if (type.isReference && !type.isNullable) "null を許さない参照の型 $type" else null

    /** 具体的な型かは `typeIdx()` でなく `resolvedFunctionTypeId()` で見る（抽象の型の短い形は `typeIdx()` が 0 になりうる） */
    private fun heapTypeUse(type: ValType): String? = when {
        type.resolvedFunctionTypeId() >= 0 -> "型 ${type.resolvedFunctionTypeId()} への参照"
        type.isGcReference -> "GC の参照の型 ${type.name()}"
        else -> null
    }

    private fun heapUse(heapType: Long): String? = when {
        heapType >= 0 -> "型 $heapType への参照"
        heapType in GC_HEAP_TYPES -> "GC のヒープの型の ref.null"
        else -> null
    }
}
