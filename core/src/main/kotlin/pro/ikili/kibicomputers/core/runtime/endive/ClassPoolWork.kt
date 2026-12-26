package pro.ikili.kibicomputers.core.runtime.endive

import pro.ikili.kibicomputers.core.runtime.validation.CompileWork
import pro.ikili.kibicomputers.engine.endive.wasm.types.ExternalType
import pro.ikili.kibicomputers.engine.endive.wasm.types.Instruction
import pro.ikili.kibicomputers.engine.endive.wasm.types.OpCode
import pro.ikili.kibicomputers.engine.endive.wasm.WasmModule as EndiveModule

/**
 * Endive 1.3.1 のコンパイラが作るクラスの定数プール（JVM の上限 65,535）の見積もり（#1136）。
 *
 * Endive は関数を [DEFAULT_GROUP_SIZE] 個ずつのクラス（`FuncGroup_<k>`）にまとめて作る。どれかのクラスの定数プールが溢れる
 * （ASM の `ClassTooLargeException`）と、組の大きさを半分にして、それまでに作った組を捨てて全部を作り直す（`Compiler.loadChunkedClass`。
 * 12,288 → 6,144 → … → 1 の最大 14 回）。本体のクラス（`compileClass`）が溢れると、`call_indirect` を別のクラスに出して（bridge）
 * 全体をもう 1 回作る（`Compiler.compile`。2 回目も溢れれば例外を外に出す）。この作り直しは Endive の中で起き、途中で止められず
 * （ADR 0750）、KiBi のやり直し（[EndiveRuntime.compileWithFallback]）のたびに 12,288 から縮め直す。
 *
 * そこで、コンパイルの前に、関数ごとの定数プールの使い方の上界から、組 1 つが溢れない最大の大きさ（同じ半分ずつの列の上で）を求め、
 * それを Endive に渡す（[Plan.groupSize]。既定のままで収まるなら渡さない）。見積もりが上界なら、Endive の半減は起きない。
 * ただし、組のクラスの数が [MAX_GROUP_CLASSES] を超えるほど小さい組は渡さない（見積もりは多めなので、実物は大きな組に収まることがある。
 * クラスの数に比例して読み込みの時間とメタスペースが増える）。その場合は、クラスの数が収まる下限の大きさを渡し、Endive が自分で縮める
 * 回数を [Plan.rebuilds] に数える。
 *
 * 関数 1 つでも組が溢れうるなら、その関数は初めからインタプリタに回す（[Plan.tooLarge]。#1136 の前に `MethodTooLargeException` で
 * 1 つずつ回していたのと同じ）。判定は、関数 1 つの組で呼び先が全部組の外にある最悪の形で数えるので、同じ組の呼び先が枠を増やさない
 * ことは使わない。それでも、この判定で回す関数は、ほぼメソッドの上限（65,535 バイト）も超えていて、#1136 の前にもコンパイルされて
 * いなかった: 定数の多い形は、定数 1 つに 3 バイト以上の JVM の命令が要る。呼び先の多い形
 * （多数の初期化関数を呼ぶ `__wasm_call_ctors`、自動生成のディスパッチャなど）は、溢れうるのが異なる呼び先が約 10,580 個以上の
 * ときで、Endive 1.3.1 は引数も戻り値もない呼び出しでも 1 つに 7 バイトを超える命令を出す（実物で、異なる関数を 8,000 個呼ぶ関数は
 * コンパイルでき、9,000 個呼ぶ関数はメソッドの上限で断られる。`ClassPoolWorkTest` が 10,580 個で確かめる）。
 * 初めからインタプリタに回す関数（SIMD を使う関数と [Plan.tooLarge]）は、Endive が本体を出さず、定数も出ないので、基本の枠だけを数える。
 * 本体のクラスが溢れうるなら、1 回のコンパイルで全体を 2 回作るものとして数える（[Plan.rebuilds]）。
 *
 * 関数 1 つの上界（定数プールの枠の数）は、次の合計:
 * - [FUNCTION_BASE]: `func_<n>`・`call_<n>`・`call_with_refs_<n>` の名前と、`func_<n>` を呼ぶ Methodref など
 * - 関数の中の異なる `i64.const`・`f64.const`（0・1 を除く。Long・Double で 2 枠）、範囲外（short の外）の `i32.const`・それ以外の
 *   `f32.const`（0・1・2 を除く。1 枠）。ほかの命令の即値（メモリのオフセット、型・関数・グローバルの番号など）も、short の外の
 *   異なる値を 2 枠で数える（多めに数える）
 * - 型が 32,768 個以上あるモジュール（型の番号が short の外に出る）の `ref.test`・`ref.cast`（1 つにつき 1 枠）と `br_on_cast`・
 *   `br_on_cast_fail`（2 枠。多めに数える）: Endive は、スタックにある値の静的な型の番号を、命令の即値とは別にオペランドとして
 *   足す（`Emitters` の `iconst`）ので、即値からは数えられない。1 つの命令が足す異なる Integer の定数は 1 つ（多めに 2 つ）までなので、
 *   命令の数で抑える
 * - `call_indirect`・`call_ref`（末尾呼び出しも）の異なる型 × [CALL_ENTRIES]
 * - 異なる呼び先（`call`・`return_call`）× [CALL_ENTRIES]。ただし、同じ組の関数を呼ぶのは枠を増やさない（呼び先の `func_<n>` の
 *   Methodref は、その関数の定義で組の中にもうある）ので、組 1 つでは「組の外の関数の数」で抑える
 *
 * 組 1 つの上界は、その組の関数の上界の合計に、クラスごとの固定分 [CLASS_FIXED]（ランタイムの補助メソッドの参照など）と、
 * 関数の型の記述子（組の中の関数の数と関数の型の数（rec グループを平らにして数える。`typeCount()` は rec グループの数なので使わない）の
 * 小さい方 × [TYPE_ENTRIES]）を足したもの。
 * 同じ定数を使う関数どうしの重なりは数えない（多めに見積もる向き）。
 *
 * 本体のクラスの上界は、次の合計:
 * - [MAIN_FIXED] + 関数の型の数 × [MAIN_TYPE_ENTRIES]
 * - `call_indirect_<型>` が直に呼ぶ `func_<n>` の参照（関数ごとに 1 組で、クラスの中で共有される）: 直に呼ぶ型の一致の数の和と関数の数の
 *   小さい方 × [MAIN_FUNCTION_ENTRIES]
 * - 一致が多く、関数を直に呼ばずに apply クラスに分ける型ごとに、そのクラスの参照（[applyEntries]）
 * - 組のクラスの数 × [MAIN_GROUP_ENTRIES]（`func_<n>` の参照が指す Class とその名前）
 *
 * 型ごとの一致の数は、照合の手間の見積もり（[CompileWork.dispatch]）で求めたものを使う。
 *
 * 見積もりの手間は命令の数に比例する（関数ごとに即値を [LongArray] に集めて並べ替える。配列は関数をまたいで使い回す）。
 *
 * Endive を上げたら、compiler の `loadChunkedClass`・`DEFAULT_MAX_FUNCTIONS_PER_CLASS`・`compileCallIndirectBridgeClasses`・
 * `useBridgeClasses`・`emitFunctionGroup`・`compileClass`・`compileCallIndirect`（`MAX_CALL_INDIRECT_METHODS`・`CALL_INDIRECT_BLOCK_SIZE`）と、`Emitters` の `lconst`・`iconst`・`fconst`・`dconst`・`ldc` を
 * grep し直し、ここの定数と設計書（`docs/design/stage1-basic-os.md`）の 3.10 節の一覧を直す（`ClassPoolWorkTest` が、組ごと・本体のクラスの見積もりを実物の定数プールと比べる）。
 */
internal object ClassPoolWork {
    /** JVM のクラスの定数プールの枠の上限（ASM が `ClassTooLargeException` を投げる手前の最大） */
    const val POOL_LIMIT: Int = 65_535

    /** Endive 1.3.1 の 1 クラスあたりの関数の数の既定（`Compiler.DEFAULT_MAX_FUNCTIONS_PER_CLASS`） */
    const val DEFAULT_GROUP_SIZE: Int = 12_288

    /** 関数の組のクラスごとの固定分（補助メソッド（`ShadedRefs` の約 185 個）の Methodref・NameAndType・名前・記述子など） */
    const val CLASS_FIXED: Int = 2_048

    /** 関数 1 つの基本の枠（実物は 4〜5） */
    const val FUNCTION_BASE: Int = 6

    /** 関数の型 1 つの記述子などの枠 */
    const val TYPE_ENTRIES: Int = 4

    /** 組の外の呼び先・`call_indirect` の型 1 つの枠（Methodref・NameAndType・名前・記述子・Class・クラスの名前） */
    const val CALL_ENTRIES: Int = 6

    /** 本体のクラスの固定分 */
    const val MAIN_FIXED: Int = 2_048

    /** 本体のクラスの、関数の型 1 つの枠（`call_indirect_<型>` の名前・記述子、値を返すメソッド） */
    const val MAIN_TYPE_ENTRIES: Int = 8

    /** 本体のクラスの、関数 1 つの枠（`call_indirect_<型>` が呼ぶ `func_<n>` の Methodref・NameAndType・名前。実物は約 3） */
    const val MAIN_FUNCTION_ENTRIES: Int = 3

    /** 本体のクラスの、apply クラス 1 つの参照の枠（Methodref・Class・クラスの名前。`apply` の名前と記述子は [MAIN_TYPE_ENTRIES] に入る） */
    const val MAIN_APPLY_ENTRIES: Int = 3

    /** 本体のクラスの、関数の組のクラス 1 つの枠（`func_<n>` の Methodref が指す Class とその名前） */
    const val MAIN_GROUP_ENTRIES: Int = 2

    /** 組のクラスの数の目安の上限。これを超えるほど小さな組は Endive に渡さない（読み込みの時間とメタスペースがクラスの数に比例する） */
    const val MAX_GROUP_CLASSES: Int = 1_024

    /**
     * 見積もりの結果。[groupSize] は Endive に渡す 1 クラスあたりの関数の数（[DEFAULT_GROUP_SIZE] なら渡さない）。[rebuilds] は、
     * 1 回のコンパイルでモジュール全体を作る回数の上界（組が溢れない大きさが [MAX_GROUP_CLASSES] で決まる下限より小さいときは、
     * Endive が自分で縮めうる回数だけ増え、本体のクラスが溢れうるなら（bridge への切り替え）さらに 2 倍）。
     * [tooLarge] は、関数 1 つでも組が溢れうるので、初めからインタプリタに回す関数（import を含めた番号）。
     * [fitSize] は、見積もりで組がどれも溢れない最大の大きさ（[groupSize] は、これを [MAX_GROUP_CLASSES] の下限まで持ち上げたもの）
     */
    class Plan(val groupSize: Int, val rebuilds: Int, val tooLarge: Set<Int> = emptySet(), val fitSize: Int = groupSize)

    /** 関数ごとの上界の累積。ここから組・本体のクラスの上界を出す */
    class Analysis internal constructor(
        val functions: Int,

        /** 関数の型の数（struct・array の型は数えない） */
        val types: Int,
        private val pool: LongArray,
        private val calls: LongArray,
        val tooLarge: Set<Int>,
        private val dispatch: CompileWork.Dispatch,
    ) {
        /** 関数 [start] 以上 [end] 未満を 1 つの組にしたクラスの定数プールの上界 */
        fun groupTotal(start: Int, end: Int): Long {
            val size = end - start
            val outside = calls[end] - calls[start]
            return CLASS_FIXED.toLong() + (pool[end] - pool[start]) + minOf(size, types).toLong() * TYPE_ENTRIES +
                minOf(outside, (functions - size).toLong()) * CALL_ENTRIES
        }

        /** 関数を [g] 個ずつの組にしたとき、どの組も [POOL_LIMIT] に収まるか */
        fun fits(g: Int): Boolean {
            var start = 0
            while (start < functions) {
                val end = minOf(start + g, functions)
                if (groupTotal(start, end) > POOL_LIMIT) return false
                start = end
            }
            return true
        }

        /** 関数を [g] 個ずつの組にしたときの、本体のクラスの定数プールの上界 */
        fun mainTotal(g: Int): Long =
            MAIN_FIXED.toLong() + types.toLong() * MAIN_TYPE_ENTRIES + minOf(dispatch.direct, functions.toLong()) * MAIN_FUNCTION_ENTRIES +
                dispatch.applied * applyEntries(functions.toLong()) + groups(functions, g) * MAIN_GROUP_ENTRIES
    }

    /**
     * 関数が [functions] 個のモジュールで、apply クラスに分けうる型 1 つの `call_indirect_<型>` が参照に使う枠の上界。一致の数は上界なので、
     * 実際は分けずに [CompileWork.MAX_DIRECT_MATCHES] 個までを直に呼ぶこともある。その大きい方
     */
    fun applyEntries(functions: Long): Long = maxOf(
        CompileWork.applyClasses(functions) * MAIN_APPLY_ENTRIES,
        CompileWork.MAX_DIRECT_MATCHES * MAIN_FUNCTION_ENTRIES,
    )

    private fun groups(functions: Int, g: Int): Long = (functions.toLong() + g - 1) / g

    /**
     * [module] の関数ごとの上界を数える。[interpreted] は初めからインタプリタに回す関数（import を含めた番号。SIMD を使う関数）で、
     * 基本の枠だけを数える。[dispatch] は、呼んだ側が求めた照合の見積もり（同じモジュール）
     */
    fun analyze(module: EndiveModule, interpreted: Set<Int> = emptySet(), dispatch: CompileWork.Dispatch = CompileWork.dispatch(module)): Analysis {
        val imported = module.importSection().count(ExternalType.FUNCTION)
        val bodies = module.codeSection().functionBodies()
        val n = imported + bodies.size
        // 型の番号は rec グループを平らにしたもの（typeCount() は rec グループの数）。記述子や call_indirect_<型> は関数の型の分だけ要る
        val typeSection = module.typeSection()
        val allTypes = typeSection.subTypeCount()
        var types = 0
        for (i in 0 until allTypes) if (typeSection.getSubType(i).compType().funcType() != null) types++
        // 関数ごとの上界（呼び先を除く）と、異なる呼び先の数の累積和
        val pool = LongArray(n + 1)
        val calls = LongArray(n + 1)
        val counter = Counter(wideTypes = allTypes > Short.MAX_VALUE)
        var tooLarge: MutableSet<Int>? = null
        for (i in 0 until n) {
            var own = FUNCTION_BASE.toLong()
            var callees = 0L
            if (i >= imported && i !in interpreted) {
                val (o, c) = counter.function(bodies[i - imported].instructions())
                // その関数 1 つだけの組でも溢れるなら、インタプリタに回す（本体も定数も出ない）
                val alone = CLASS_FIXED.toLong() + o + TYPE_ENTRIES + minOf(c, (n - 1).toLong()) * CALL_ENTRIES
                if (alone > POOL_LIMIT) {
                    (tooLarge ?: LinkedHashSet<Int>().also { tooLarge = it }) += i
                } else {
                    own = o
                    callees = c
                }
            }
            pool[i + 1] = pool[i] + own
            calls[i + 1] = calls[i] + callees
        }
        return Analysis(n, types, pool, calls, tooLarge ?: emptySet(), dispatch)
    }

    /** [module] をコンパイルするときの組の大きさと作り直しの回数を見積もる。[interpreted]・[dispatch] は [analyze] と同じ */
    fun plan(module: EndiveModule, interpreted: Set<Int> = emptySet(), dispatch: CompileWork.Dispatch = CompileWork.dispatch(module)): Plan {
        val analysis = analyze(module, interpreted, dispatch)
        var g = DEFAULT_GROUP_SIZE
        // 溢れる関数は [Analysis.tooLarge] に除いてあるので、1 つずつの組（g = 1）には必ず収まる
        while (g > 1 && !analysis.fits(g)) g = g shr 1
        // 小さすぎる組（クラスが多すぎる）は渡さない。足りなければ Endive が自分で縮めるものとして、その回数を数える
        val floor = floorGroupSize(analysis.functions)
        var passed = g
        var shrinks = 0
        if (g < floor) {
            passed = floor
            var h = floor
            while (h > g) {
                h = h shr 1
                shrinks++
            }
        }
        val bridge = if (analysis.mainTotal(g) > POOL_LIMIT) 2 else 1
        return Plan(passed, (1 + shrinks) * bridge, analysis.tooLarge, g)
    }

    /** 組のクラスの数が [MAX_GROUP_CLASSES] に収まる、半分ずつの列の上の最小の大きさ */
    private fun floorGroupSize(functions: Int): Int {
        var f = DEFAULT_GROUP_SIZE
        while (f > 1 && groups(functions, f shr 1) <= MAX_GROUP_CLASSES) f = f shr 1
        return f
    }

    /** 関数ごとの即値を数える。配列は関数をまたいで使い回す */
    private class Counter(private val wideTypes: Boolean) {
        private val wide = Values()
        private val doubles = Values()
        private val ints = Values()
        private val floats = Values()
        private val others = Values()
        private val callees = Values()
        private val callTypes = Values()

        /** 関数の (呼び先を除く上界, 異なる呼び先の数) */
        fun function(instructions: List<Instruction>): Pair<Long, Long> {
            var refCasts = 0L
            for (ins in instructions) {
                when (ins.opcode()) {
                    OpCode.I64_CONST -> ins.operand(0).let { if (it != 0L && it != 1L) wide.add(it) }
                    OpCode.F64_CONST -> ins.operand(0).let { if (it != ZERO_D && it != ONE_D) doubles.add(it) }
                    OpCode.I32_CONST -> ins.operand(0).toInt().let { if (it !in Short.MIN_VALUE..Short.MAX_VALUE) ints.add(it.toLong()) }
                    OpCode.F32_CONST -> (ins.operand(0) and 0xFFFF_FFFFL).let { if (it != ZERO_F && it != ONE_F && it != TWO_F) floats.add(it) }
                    OpCode.CALL, OpCode.RETURN_CALL -> callees.add(ins.operand(0))
                    else -> {
                        when (ins.opcode()) {
                            OpCode.CALL_INDIRECT, OpCode.RETURN_CALL_INDIRECT, OpCode.CALL_REF, OpCode.RETURN_CALL_REF -> callTypes.add(ins.operand(0))
                            OpCode.REF_TEST, OpCode.REF_TEST_NULL, OpCode.CAST_TEST, OpCode.CAST_TEST_NULL -> refCasts += 1
                            OpCode.BR_ON_CAST, OpCode.BR_ON_CAST_FAIL -> refCasts += 2
                            else -> {}
                        }
                        for (k in 0 until ins.operandCount()) {
                            val v = ins.operand(k)
                            if (v !in Short.MIN_VALUE..Short.MAX_VALUE) others.add(v)
                        }
                    }
                }
            }
            val own = FUNCTION_BASE + 2L * (wide.distinct() + doubles.distinct() + others.distinct()) + ints.distinct() + floats.distinct() +
                CALL_ENTRIES.toLong() * callTypes.distinct() + if (wideTypes) refCasts else 0L
            return own to callees.distinct().toLong()
        }
    }

    /** 異なる値の数を数える、使い回す配列 */
    private class Values {
        private var values = LongArray(16)
        private var size = 0

        fun add(v: Long) {
            if (size == values.size) values = values.copyOf(size * 2)
            values[size++] = v
        }

        /** 異なる値の数。数えたら空にする */
        fun distinct(): Int {
            if (size == 0) return 0
            values.sort(0, size)
            var count = 1
            for (i in 1 until size) if (values[i] != values[i - 1]) count++
            size = 0
            return count
        }
    }

    private val ZERO_D = 0.0.toRawBits()
    private val ONE_D = 1.0.toRawBits()
    private val ZERO_F = 0.0f.toRawBits().toLong()
    private val ONE_F = 1.0f.toRawBits().toLong()
    private val TWO_F = 2.0f.toRawBits().toLong()
}
