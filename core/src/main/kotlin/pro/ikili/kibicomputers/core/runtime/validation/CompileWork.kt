package pro.ikili.kibicomputers.core.runtime.validation

import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import run.endive.wasm.WasmModule
import run.endive.wasm.types.AnnotatedInstruction
import run.endive.wasm.types.BlockType
import run.endive.wasm.types.ExternalType
import run.endive.wasm.types.FunctionImport
import run.endive.wasm.types.FunctionType
import run.endive.wasm.types.GlobalImport
import run.endive.wasm.types.OpCode
import run.endive.wasm.types.TableImport
import run.endive.wasm.types.ValType

/**
 * Endive 1.2.0 のコンパイル（`WasmAnalyzer` と `Emitters`、ASM のフレームの計算）の手間の見積もり（#1079）。
 *
 * Endive のコンパイラは、関数ごとに命令を前から読んで（`WasmAnalyzer.analyze`）、オペランドのスタックの型を追う。そのとき、次の手間が
 * 命令の数に掛け算でかかる。どれも途中で止められず（ADR 0750）、1 回の読み込みでふつう最大 4 回（`EndiveRuntime.MAX_COMPILE_RETRIES` + 1）走る
 * （それを超えるやり直しは、1 回の手間 × 回数が `EndiveRuntime.MAX_RETRY_WORK` に収まるときだけ。1 回の手間は命令の数と、この見積もりの合計。#446・#1109）。
 *
 * - **型の大きさ（A）**: 具体的な型への参照の型を作り直すたび（`ValType.resolve`）に、参照先の `SubType.hashCode()` を取り直す（覚えない）。
 *   struct ならフィールドの数、関数の型なら引数と戻り値の数に比例する。`drop`・`select`・`local.tee`・`ref.is_null`・`ref.as_non_null`・
 *   `br_on_*`・`table.*`・`ref.null`・`ref.func`、`ref.test`・`ref.cast`（即値の型に加えて、スタックにある元の型も作り直す。
 *   `Emitters.isSourceGcRef`）、GC の命令、値の型のブロック（の入口と、そこへの分岐のたび）、分岐の `DROP_KEEP`・try_table の退避
 *   （スタックの値のぶん）で起きる
 * - **スタックの高さ（B）**: block・loop・if・try_table に入るたびにスタック全体を写し（`TypeStack.enterScope`。else のある if はもう 1 回）、
 *   値を運ぶ分岐は行き先より上の値を全部捨てる命令（`DROP_KEEP`。値ごとに JVM の pop を出す）を作り、try_table は下の値を全部退避する
 *   （`TRY_SAVE_STACK`・`TRY_RESTORE_STACK`、catch ごとの `DROP_KEEP`）。ラベルのたびに ASM がスタック全体のフレームを作る。GC の型と関係なく、
 *   i32 だけでも起きる
 * - **ローカル変数の数（C）**: JVM のフレームはスタックとローカルの両方を持つ。Endive は `ClassWriter.COMPUTE_FRAMES` で、関数の入口で
 *   全部のローカルを初期化するので、ブロック・分岐・if のたびに ASM の `Frame.merge` がローカルの数ぶん回る（`maxLocalsPerFunction` は
 *   50,000）。スタックの高さ 0 の i32 だけでも起きる
 *
 * ここでは、パースと検証を通った Endive のモジュールを、`WasmAnalyzer` と同じ順で読み（届かない場所の飛ばし方も同じ）、スタックの各段の
 * 「型を作り直す手間」を累積和で持つ。分岐・try_table の手間は累積和の差で O(1) に引くので、見積もり自体はふつう命令の数に比例し、
 * それより重いところ（ブロックの引数・戻り値を積み直すところ）も、足し上げる手間より軽い。上限を超えた時点でやめる。
 *
 * 単位は、手元（温まった JVM）の 1 単位がだいたい 1 ナノ秒になるように決めた（#1079 の設計メモに測った表がある）。正確な時間ではなく、
 * 多めに数える向きに丸めてある。型を追えない命令（SIMD など。SIMD を使う関数は Endive に渡す前にインタプリタに回すので、ふつうは来ない）が
 * あれば、その関数の残りを、命令の数の 2 乗で数える。
 *
 * Endive を上げたら、compiler の `.resolve(`・`valType(`・`new ArrayDeque<>(types())`・`DROP_KEEP`・`TRY_SAVE_STACK` を grep し直し、
 * ここの数え方と ADR 0048 の表を直す。
 */
internal object CompileWork {
    /** ブロックに入るときに、スタックの値 1 つを写す手間（ラベルのフレームを含む）。else のある if は、もう 1 回 */
    const val COPY: Long = 5

    /** if に入るときに、[COPY] に足す、スタックの値 1 つあたりの手間（条件の分岐の行き先のフレーム） */
    const val IF_EXTRA: Long = 10

    /** 分岐の命令の、スタックの値 1 つあたりの手間（行き先のラベルのフレーム） */
    const val FRAME: Long = 5

    /** ブロック・loop・try_table に入るとき、ローカル変数 1 つあたりの ASM のフレームの手間（C） */
    const val LOCAL_ENTER: Long = 3

    /** if に入るとき、[LOCAL_ENTER] に足す、ローカル変数 1 つあたりの手間（条件の分岐の行き先のフレーム） */
    const val LOCAL_IF_EXTRA: Long = 7

    /** 分岐の命令（`br_table` は行き先ごと、try_table は catch ごと）の、ローカル変数 1 つあたりの手間（行き先のラベルのフレーム） */
    const val LOCAL_BRANCH: Long = 5

    /** 分岐の `DROP_KEEP`・try_table の退避で、運ぶ・捨てる値 1 つの手間（型を作り直す手間は別に足す） */
    const val UNWIND: Long = 50

    /** try_table に入るとき、下の値 1 つを扱う回数の目安（退避・戻し・型の作り直し）。catch ごとに 1 を足す */
    const val TRY_PASSES: Long = 6

    /** 具体的な型への参照を 1 回作り直す手間の、型の大きさによらない分 */
    const val RESOLVE_BASE: Long = 4

    /** struct のフィールド 1 つを `SubType.hashCode()` で走査する手間 */
    const val RESOLVE_FIELD: Long = 20

    /** 関数の型の引数・戻り値 1 つを走査する手間 */
    const val RESOLVE_PARAM: Long = 3

    /**
     * [module] の関数（[interpreted] は Endive に渡す前にインタプリタに回す関数の番号で、import を含めた番号。数えない）を
     * Endive がコンパイルする手間を見積もり、[limit] を超えれば [WasmLoadException] で断る
     */
    @Throws(WasmLoadException::class)
    fun check(module: WasmModule, interpreted: Set<Int>, limit: Long) {
        val work = estimate(module, interpreted, limit)
        if (work > limit) {
            throw WasmLoadException(
                "WASM の構造が上限を超える、または壊れている: コンパイルの手間（型の大きさ・スタックの高さ × 命令の数）が上限 $limit を超える（#1079）",
            )
        }
    }

    /** [check] の見積もり。[limit] を超えたところでやめ、そのときの値（[limit] より大きい）を返す */
    fun estimate(module: WasmModule, interpreted: Set<Int>, limit: Long): Long {
        val estimator = Estimator(module, limit)
        val imported = module.importSection().count(ExternalType.FUNCTION)
        val bodies = module.codeSection().functionBodies()
        for (i in bodies.indices) {
            if (i + imported in interpreted) continue
            estimator.function(i + imported, bodies[i].localTypes(), bodies[i].instructions())
            if (estimator.work > limit) break
        }
        return estimator.work
    }

    /** 型を追えない命令。見つけた関数の残りを重く数える */
    private class Untracked : RuntimeException(null, null, false, false)

    /** 囲んでいるブロック（`WasmAnalyzer` の scope） */
    private class Frame(
        /** 入ったときのスタックの高さ（引数を含む。`TypeStack.enterScope` の `scopes` と同じ） */
        val entry: Int,
        val loop: Boolean,
        val params: List<ValType>,
        val results: List<ValType>,
        /** ブロックの型を作り直す手間（値の型のブロックだけ。`WasmAnalyzer.blockType` が呼ばれるたびにかかる） */
        val typeWork: Long,
        /** else のある if の、入ったときの引数の手間（else で戻す） */
        val savedParams: LongArray?,
    )

    private class Estimator(private val module: WasmModule, private val limit: Long) {
        var work = 0L
            private set

        private val types = module.typeSection()

        /** 平らな型の番号ごとの、その型への参照を作り直す手間 */
        private val typeCost = LongArray(types.subTypeCount()) { i ->
            val comp = types.getSubType(i).compType()
            val struct = comp.structType()
            val func = comp.funcType()
            when {
                struct != null -> RESOLVE_BASE + RESOLVE_FIELD * struct.fieldTypes().size
                func != null -> RESOLVE_BASE + RESOLVE_PARAM * (func.params().size + func.returns().size)
                else -> RESOLVE_BASE
            }
        }

        private val funcTypes: IntArray
        private val globalTypes: List<ValType>
        private val tableTypes: List<ValType>

        init {
            val imports = module.importSection()
            val funcs = ArrayList<Int>()
            val globals = ArrayList<ValType>()
            val tables = ArrayList<ValType>()
            for (i in 0 until imports.importCount()) {
                when (val imp = imports.getImport(i)) {
                    is FunctionImport -> funcs += imp.typeIndex()
                    is GlobalImport -> globals += imp.type()
                    is TableImport -> tables += imp.entryType()
                    else -> Unit
                }
            }
            val section = module.functionSection()
            for (i in 0 until section.functionCount()) funcs += section.getFunctionType(i)
            for (g in module.globalSection().globals()) globals += g.valueType()
            val tableSection = module.tableSection()
            for (i in 0 until tableSection.tableCount()) tables += tableSection.getTable(i).elementType()
            funcTypes = funcs.toIntArray()
            globalTypes = globals
            tableTypes = tables
        }

        /** 型の番号（ヒープの型。抽象の型は負）[heapType] への参照を作り直す手間 */
        private fun heapCost(heapType: Long): Long = if (heapType >= 0 && heapType < typeCost.size) typeCost[heapType.toInt()] else 0L

        /** 値の型 [t] を作り直す手間（具体的な型への参照だけ。ほかは 0） */
        private fun cost(t: ValType?): Long {
            if (t == null || !t.isReference) return 0L
            return heapCost(t.typeIdx().toLong())
        }

        /** 値の型の id [id]（`select` の即値など）を作り直す手間 */
        private fun idCost(id: Long): Long = try {
            cost(ValType.builder().fromId(id).build())
        } catch (e: RuntimeException) {
            0L
        }

        private fun funcType(typeIdx: Int): FunctionType? = try {
            types.getType(typeIdx)
        } catch (e: RuntimeException) {
            null
        }

        // --- スタック（値ごとの、型を作り直す手間と、その累積和） ---
        private var weights = LongArray(64)
        private var prefix = LongArray(65)
        private var height = 0

        private fun push(w: Long) {
            if (height == weights.size) {
                weights = weights.copyOf(height * 2)
                prefix = prefix.copyOf(height * 2 + 1)
            }
            weights[height] = w
            prefix[height + 1] = prefix[height] + w
            height++
        }

        private fun pop(): Long {
            // 検証を通ったモジュールの届く場所では空にならない。ずれても止まらないよう 0 と数える
            if (height == 0) return 0L
            height--
            return weights[height]
        }

        private fun pop(n: Int) {
            height = maxOf(0, height - n)
        }

        private fun top(): Long = if (height == 0) 0L else weights[height - 1]

        /** 上の [k] 個の値の、型を作り直す手間の合計 */
        private fun topCost(k: Int): Long = prefix[height] - prefix[height - minOf(k, height)]

        private fun pushAll(list: List<ValType>) {
            for (t in list) push(cost(t))
        }

        private fun add(w: Long) {
            work += w
            if (work < 0) work = Long.MAX_VALUE
        }

        // --- 関数 ---
        private val frames = ArrayList<Frame>()
        private var locals = LongArray(0)

        fun function(funcIdx: Int, bodyLocals: List<ValType>, instructions: List<AnnotatedInstruction>) {
            val type = funcType(funcTypes.getOrElse(funcIdx) { -1 }) ?: FunctionType.empty()
            height = 0
            frames.clear()
            val params = type.params()
            locals = LongArray(params.size + bodyLocals.size)
            for (i in params.indices) locals[i] = cost(params[i])
            for (i in bodyLocals.indices) locals[params.size + i] = cost(bodyLocals[i])
            // 関数の暗黙のブロック（`FUNCTION_SCOPE`。入口の高さは 0、型を作り直さない）
            frames += Frame(0, false, emptyList(), type.returns(), 0L, null)
            var exitDepth = -1
            var idx = 0
            try {
                while (idx < instructions.size) {
                    val ins = instructions[idx]
                    // 無条件に飛んだ後の命令は飛ばす（`WasmAnalyzer.analyze` と同じ条件）
                    if (exitDepth >= 0) {
                        if (ins.depth() > exitDepth || (ins.opcode() != OpCode.ELSE && ins.opcode() != OpCode.END)) {
                            idx++
                            continue
                        }
                        exitDepth = -1
                        if (ins.opcode() == OpCode.END) restoreScope()
                    }
                    idx = instruction(ins, idx, instructions) { exitDepth = ins.depth() }
                    if (work > limit) return
                }
            } catch (e: RuntimeException) {
                // 型を追えない（[Untracked]。検証を通ったモジュールでは、ほかの例外は起きないはず）。残りの命令ごとに、関数の命令の数ぶんの高さがあるものとして数える
                val n = instructions.size.toLong()
                add((n - idx) * n * UNWIND)
            }
        }

        /** 届かない場所の後のブロックの終わりで、スタックを「入ったときの引数を除いた高さ + 戻り値」にする（`TypeStack.scopeRestore`） */
        private fun restoreScope() {
            val frame = frames.last()
            height = maxOf(0, frame.entry - frame.params.size)
            add(COPY * frame.results.size)
            pushAll(frame.results)
        }

        /** ブロックの型 [blockType]（`BLOCK` などの即値）の引数・戻り値と、型を作り直す手間 */
        private fun blockType(blockType: Long): Triple<List<ValType>, List<ValType>, Long> = when {
            BlockType.isEmpty(blockType) -> Triple(emptyList(), emptyList(), 0L)
            BlockType.isValueType(blockType) -> {
                val t = ValType.builder().fromId(BlockType.valueTypeId(blockType)).build()
                Triple(emptyList(), listOf(t), cost(t))
            }
            else -> {
                val f = funcType(BlockType.typeIndex(blockType).toInt()) ?: throw Untracked()
                Triple(f.params(), f.returns(), 0L)
            }
        }

        private fun enter(ins: AnnotatedInstruction, loop: Boolean, saveParams: Boolean) {
            val (params, results, typeWork) = blockType(ins.operand(0))
            add(COPY * height + typeWork + LOCAL_ENTER * locals.size)
            val saved = if (saveParams && params.isNotEmpty()) {
                add(COPY * params.size)
                LongArray(params.size) { weights[height - params.size + it] }
            } else {
                null
            }
            frames += Frame(height, loop, params, results, typeWork, saved)
        }

        /** 外から数えて [depth] 番目のブロックへの分岐（`WasmAnalyzer.unwindStack`）。スタックは分岐が運ぶ値を積んだ形で呼ぶ */
        private fun branch(depth: Long) {
            add(FRAME * height + LOCAL_BRANCH * locals.size)
            val frame = frames.getOrNull(frames.size - 1 - depth.toInt()) ?: return
            add(frame.typeWork)
            val keep = if (frame.loop) frame.params.size else frame.results.size
            val drop = height - frame.entry - if (frame.loop) 0 else keep
            if (drop <= 0) return
            val k = drop + keep
            add(UNWIND * minOf(k, height) + topCost(k))
        }

        /** 命令 [ins]（[idx] 番目）の手間を足し、スタックを進める。次に読む番号を返す。無条件に飛ぶ命令なら [exit] を呼ぶ */
        private inline fun instruction(ins: AnnotatedInstruction, idx: Int, list: List<AnnotatedInstruction>, exit: () -> Unit): Int {
            val op = ins.opcode()
            when (op) {
                OpCode.NOP -> Unit
                OpCode.UNREACHABLE, OpCode.THROW, OpCode.THROW_REF -> exit()
                OpCode.BLOCK -> enter(ins, loop = false, saveParams = false)
                OpCode.LOOP -> enter(ins, loop = true, saveParams = false)
                OpCode.IF -> {
                    pop()
                    val hasElse = list.getOrNull(ins.labelFalse() - 1)?.opcode() == OpCode.ELSE
                    enter(ins, loop = false, saveParams = hasElse)
                    // if は block より重い（手元で、スタックの値 1 つあたり、else がなければ約 15 ナノ秒、あれば約 20 ナノ秒。block は約 2.5）。
                    // 条件の分岐の行き先のラベルのフレームと、else のある if は両方の側のためにスタックをもう 1 回写す（`TypeStack.pushTypes`）
                    add(IF_EXTRA * height + LOCAL_IF_EXTRA * locals.size)
                    if (hasElse) add(COPY * height)
                }
                OpCode.ELSE -> {
                    // then の側を捨て、入ったときのスタックに戻す（`TypeStack.popTypes`）
                    val frame = frames.last()
                    height = frame.entry
                    val saved = frame.savedParams
                    if (saved != null) {
                        height -= saved.size
                        for (w in saved) push(w)
                    }
                }
                OpCode.TRY_TABLE -> {
                    // 中身のない try_table は、Endive が END ごと飛ばす
                    if (list.getOrNull(idx + 1)?.opcode() == OpCode.END) return idx + 2
                    val catches = ins.catches()?.size ?: 0
                    add((TRY_PASSES + catches) * (UNWIND * height + prefix[height]) + LOCAL_BRANCH * catches * locals.size)
                    enter(ins, loop = false, saveParams = false)
                }
                OpCode.END -> {
                    // 関数の終わり
                    if (frames.size <= 1) return list.size
                    frames.removeAt(frames.size - 1)
                }
                OpCode.BR -> {
                    branch(ins.operand(0))
                    exit()
                }
                OpCode.BR_IF -> {
                    pop()
                    branch(ins.operand(0))
                }
                OpCode.BR_TABLE -> {
                    pop()
                    val seen = HashSet<Long>()
                    for (d in ins.operands()) if (seen.add(d)) branch(d)
                    exit()
                }
                OpCode.RETURN -> {
                    add(topCost(frames[0].results.size))
                    exit()
                }
                OpCode.CALL -> call(funcType(funcTypes.getOrElse(ins.operand(0).toInt()) { -1 }))
                OpCode.CALL_INDIRECT -> {
                    pop()
                    call(funcType(ins.operand(0).toInt()))
                }
                OpCode.CALL_REF -> {
                    pop()
                    call(funcType(ins.operand(0).toInt()))
                }
                OpCode.RETURN_CALL, OpCode.RETURN_CALL_INDIRECT, OpCode.RETURN_CALL_REF -> exit()
                OpCode.DROP -> add(pop())
                OpCode.SELECT, OpCode.SELECT_T -> {
                    pop()
                    val w = top()
                    if (op == OpCode.SELECT_T) for (id in ins.operands()) add(idCost(id))
                    add(w)
                    pop(2)
                    push(w)
                }
                OpCode.LOCAL_GET -> push(locals.getOrElse(ins.operand(0).toInt()) { 0L })
                OpCode.LOCAL_SET -> pop()
                OpCode.LOCAL_TEE -> {
                    val w = maxOf(pop(), locals.getOrElse(ins.operand(0).toInt()) { 0L })
                    add(w)
                    push(w)
                }
                OpCode.GLOBAL_GET -> push(cost(globalTypes.getOrNull(ins.operand(0).toInt())))
                OpCode.GLOBAL_SET -> pop()
                OpCode.TABLE_GET -> {
                    pop()
                    val w = cost(tableTypes.getOrNull(ins.operand(0).toInt()))
                    add(w)
                    push(w)
                }
                OpCode.TABLE_SET -> {
                    add(pop())
                    pop()
                }
                OpCode.TABLE_GROW -> {
                    pop()
                    add(pop())
                    push(0L)
                }
                OpCode.TABLE_FILL -> {
                    pop()
                    add(pop())
                    pop()
                }
                OpCode.TABLE_SIZE -> push(0L)
                OpCode.TABLE_COPY, OpCode.TABLE_INIT, OpCode.MEMORY_INIT, OpCode.MEMORY_COPY, OpCode.MEMORY_FILL -> pop(3)
                OpCode.ELEM_DROP, OpCode.DATA_DROP, OpCode.ATOMIC_FENCE -> Unit
                OpCode.MEMORY_SIZE -> push(0L)
                OpCode.REF_NULL -> {
                    val w = heapCost(ins.operand(0))
                    add(w)
                    push(w)
                }
                OpCode.REF_FUNC -> {
                    val w = heapCost(funcTypes.getOrElse(ins.operand(0).toInt()) { -1 }.toLong())
                    add(w)
                    push(w)
                }
                OpCode.REF_IS_NULL -> {
                    add(pop())
                    push(0L)
                }
                OpCode.REF_EQ -> {
                    pop(2)
                    push(0L)
                }
                OpCode.REF_AS_NON_NULL -> {
                    val w = pop()
                    add(2 * w)
                    push(w)
                }
                OpCode.BR_ON_NULL -> {
                    val w = pop()
                    add(3 * w)
                    branch(ins.operand(0))
                    push(w)
                }
                OpCode.BR_ON_NON_NULL -> {
                    // 分岐は参照を運ぶ（積んだまま数える）。落ちる側では参照が消える
                    val w = top()
                    add(2 * w)
                    branch(ins.operand(0))
                    pop()
                }
                OpCode.BR_ON_CAST, OpCode.BR_ON_CAST_FAIL -> {
                    pop()
                    val w1 = heapCost(ins.operand(2))
                    val w2 = heapCost(ins.operand(3))
                    add(w1 + w2)
                    val cast = op == OpCode.BR_ON_CAST
                    push(if (cast) w2 else w1)
                    branch(ins.operand(1))
                    pop()
                    push(if (cast) w1 else w2)
                }
                OpCode.CAST_TEST, OpCode.CAST_TEST_NULL -> {
                    // Endive は、即値の型に加えて、スタックにある元の型も作り直す（`Emitters.isSourceGcRef`）。即値が抽象の型（none）でも 0 ではない
                    val source = pop()
                    val w = heapCost(ins.operand(0))
                    add(source + w)
                    push(w)
                }
                OpCode.REF_TEST, OpCode.REF_TEST_NULL -> {
                    val source = pop()
                    add(source + heapCost(ins.operand(0)))
                    push(0L)
                }
                OpCode.STRUCT_NEW -> {
                    val t = ins.operand(0)
                    pop(types.getSubType(t.toInt()).compType().structType()?.fieldTypes()?.size ?: throw Untracked())
                    val w = heapCost(t)
                    add(w)
                    push(w)
                }
                OpCode.STRUCT_NEW_DEFAULT -> {
                    val w = heapCost(ins.operand(0))
                    add(w)
                    push(w)
                }
                OpCode.STRUCT_GET, OpCode.STRUCT_GET_S, OpCode.STRUCT_GET_U -> {
                    pop()
                    val t = ins.operand(0)
                    add(heapCost(t))
                    val field = types.getSubType(t.toInt()).compType().structType()?.fieldTypes()?.getOrNull(ins.operand(1).toInt())
                    push(if (op == OpCode.STRUCT_GET) cost(field?.storageType()?.valType()) else 0L)
                }
                OpCode.STRUCT_SET -> {
                    pop(2)
                    add(heapCost(ins.operand(0)))
                }
                OpCode.ARRAY_NEW, OpCode.ARRAY_NEW_DATA, OpCode.ARRAY_NEW_ELEM -> newArray(ins, 2)
                OpCode.ARRAY_NEW_DEFAULT -> newArray(ins, 1)
                OpCode.ARRAY_NEW_FIXED -> newArray(ins, (ins.operand(1) and 0xFFFF_FFFFL).toInt())
                OpCode.ARRAY_GET, OpCode.ARRAY_GET_S, OpCode.ARRAY_GET_U -> {
                    pop(2)
                    val t = ins.operand(0)
                    add(heapCost(t))
                    val elem = types.getSubType(t.toInt()).compType().arrayType()?.fieldType()?.storageType()?.valType()
                    push(if (op == OpCode.ARRAY_GET) cost(elem) else 0L)
                }
                OpCode.ARRAY_SET -> {
                    pop(3)
                    add(heapCost(ins.operand(0)))
                }
                OpCode.ARRAY_LEN -> {
                    pop()
                    push(0L)
                }
                OpCode.ARRAY_FILL, OpCode.ARRAY_INIT_DATA, OpCode.ARRAY_INIT_ELEM -> {
                    pop(4)
                    add(heapCost(ins.operand(0)))
                }
                OpCode.ARRAY_COPY -> {
                    pop(5)
                    add(heapCost(ins.operand(0)) + heapCost(ins.operand(1)))
                }
                OpCode.ANY_CONVERT_EXTERN, OpCode.EXTERN_CONVERT_ANY, OpCode.REF_I31, OpCode.I31_GET_S, OpCode.I31_GET_U -> {
                    pop()
                    push(0L)
                }
                OpCode.I32_CONST, OpCode.I64_CONST, OpCode.F32_CONST, OpCode.F64_CONST -> push(0L)
                else -> numeric(op.opcode())
            }
            return idx + 1
        }

        private fun call(type: FunctionType?) {
            if (type == null) throw Untracked()
            pop(type.params().size)
            add(COPY * type.returns().size)
            pushAll(type.returns())
        }

        private fun newArray(ins: AnnotatedInstruction, operands: Int) {
            pop(operands)
            val w = heapCost(ins.operand(0))
            add(w)
            push(w)
        }

        /** 数値・メモリ・アトミックの命令（どれも具体的な型の参照を扱わない）。スタックの値の数だけ進める */
        private fun numeric(code: Int) {
            val (pops, pushes) = when (code) {
                in 0x28..0x35 -> 1 to 1 // load
                in 0x36..0x3E -> 2 to 0 // store
                0x40 -> 1 to 1 // memory.grow
                0x45, 0x50 -> 1 to 1 // eqz
                in 0x46..0x4F, in 0x51..0x66 -> 2 to 1 // 比較
                in 0x67..0x69, in 0x79..0x7B -> 1 to 1 // clz・ctz・popcnt
                in 0x6A..0x78, in 0x7C..0x8A -> 2 to 1
                in 0x8B..0x91, in 0x99..0x9F -> 1 to 1
                in 0x92..0x98, in 0xA0..0xA6 -> 2 to 1
                in 0xA7..0xC4 -> 1 to 1 // 変換・拡張
                in 0xFC00..0xFC07 -> 1 to 1 // trunc_sat
                0xFE00 -> 2 to 1 // memory.atomic.notify
                0xFE01, 0xFE02 -> 3 to 1 // memory.atomic.wait
                in 0xFE10..0xFE16 -> 1 to 1 // atomic load
                in 0xFE17..0xFE1D -> 2 to 0 // atomic store
                in 0xFE1E..0xFE47 -> 2 to 1 // atomic rmw
                in 0xFE48..0xFE4E -> 3 to 1 // atomic cmpxchg
                else -> throw Untracked()
            }
            pop(pops)
            repeat(pushes) { push(0L) }
        }
    }
}
