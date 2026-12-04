package pro.ikili.kibicomputers.core.runtime.endive

import run.endive.wasm.types.ExternalType
import run.endive.wasm.types.Instruction
import run.endive.wasm.types.OpCode
import run.endive.wasm.WasmModule as EndiveModule

/**
 * Endive 1.2.0 のコンパイラが作るクラスの定数プール（JVM の上限 65,535）の見積もり（#1136）。
 *
 * Endive は関数を [DEFAULT_GROUP_SIZE] 個ずつのクラス（`FuncGroup_<k>`）にまとめて作る。どれかのクラスの定数プールが溢れる
 * （ASM の `ClassTooLargeException`）と、組の大きさを半分にして、それまでに作った組を捨てて全部を作り直す（`Compiler.loadChunkedClass`。
 * 12,288 → 6,144 → … → 1 の最大 14 回）。本体のクラス（`compileClass`）が溢れると、`call_indirect` を別のクラスに出して（bridge）
 * 全体をもう 1 回作る（`Compiler.compile`。2 回目も溢れれば例外を外に出す）。この作り直しは Endive の中で起き、途中で止められず
 * （ADR 0750）、KiBi のやり直し（[EndiveRuntime.compileWithFallback]）のたびに 12,288 から縮め直す。
 *
 * そこで、コンパイルの前に、関数ごとの定数プールの使い方の上界から、組 1 つが溢れない最大の大きさ（同じ半分ずつの列の上で）を求め、
 * それを Endive に渡す（[Plan.groupSize]。既定のままで収まるなら渡さない）。見積もりが上界なら、Endive の半減は起きない。
 * 本体のクラスが溢れうるなら、1 回のコンパイルで全体を 2 回作るものとして数える（[Plan.rebuilds]）。
 *
 * 関数 1 つの上界（定数プールの枠の数）は、次の合計:
 * - [FUNCTION_BASE]: `func_<n>`・`call_<n>`・`call_with_refs_<n>` の名前と、`func_<n>` を呼ぶ Methodref など
 * - 関数の中の異なる `i64.const`・`f64.const`（0・1 を除く。Long・Double で 2 枠）、範囲外（short の外）の `i32.const`・それ以外の
 *   `f32.const`（0・1・2 を除く。1 枠）。ほかの命令の即値（メモリのオフセット、型・関数・グローバルの番号など）も、short の外の
 *   異なる値を 2 枠で数える（多めに数える）
 * - `call_indirect`・`call_ref`（末尾呼び出しも）の異なる型 × [CALL_ENTRIES]
 * - 異なる呼び先（`call`・`return_call`）× [CALL_ENTRIES]。ただし、同じ組の関数を呼ぶのは枠を増やさない（呼び先の `func_<n>` の
 *   Methodref は、その関数の定義で組の中にもうある）ので、組 1 つでは「組の外の関数の数」で抑える
 *
 * 組 1 つの上界は、その組の関数の上界の合計に、クラスごとの固定分 [CLASS_FIXED]（ランタイムの補助メソッドの参照など）と、
 * 関数の型の記述子（組の中の関数の数と型の数の小さい方 × [TYPE_ENTRIES]）を足したもの。同じ定数を使う関数どうしの重なりは
 * 数えない（多めに見積もる向き）。
 *
 * 本体のクラスの上界は、[MAIN_FIXED] + 型の数 × [MAIN_TYPE_ENTRIES] + 関数の数 × [MAIN_FUNCTION_ENTRIES]（`call_indirect_<型>` が
 * 呼ぶ `func_<n>` の参照は、関数ごとに 1 組でクラスの中で共有される）。
 *
 * 見積もりの手間は命令の数に比例する（関数ごとに即値を [LongArray] に集めて並べ替える。配列は関数をまたいで使い回す）。
 *
 * Endive を上げたら、compiler の `loadChunkedClass`・`DEFAULT_MAX_FUNCTIONS_PER_CLASS`・`compileCallIndirectBridgeClasses`・
 * `useBridgeClasses`・`emitFunctionGroup`・`compileClass` と、`Emitters` の `lconst`・`iconst`・`fconst`・`dconst`・`ldc` を
 * grep し直し、ここの定数と ADR 0048 の一覧を直す（`ClassPoolWorkTest` が実物の定数プールと比べる）。
 */
internal object ClassPoolWork {
    /** JVM のクラスの定数プールの枠の上限（ASM が `ClassTooLargeException` を投げる手前の最大） */
    const val POOL_LIMIT: Int = 65_535

    /** Endive 1.2.0 の 1 クラスあたりの関数の数の既定（`Compiler.DEFAULT_MAX_FUNCTIONS_PER_CLASS`） */
    const val DEFAULT_GROUP_SIZE: Int = 12_288

    /** 関数の組のクラスごとの固定分（補助メソッド（`ShadedRefs` の約 185 個）の Methodref・NameAndType・名前・記述子など） */
    const val CLASS_FIXED: Int = 2_048

    /** 関数 1 つの基本の枠（実物は 4〜5） */
    const val FUNCTION_BASE: Int = 6

    /** 関数の型 1 つの記述子などの枠 */
    const val TYPE_ENTRIES: Int = 4

    /** 組の外の呼び先・`call_indirect` の型 1 つの枠（Methodref・NameAndType・名前・Class・クラスの名前） */
    const val CALL_ENTRIES: Int = 5

    /** 本体のクラスの固定分 */
    const val MAIN_FIXED: Int = 2_048

    /** 本体のクラスの、関数の型 1 つの枠（`call_indirect_<型>` の名前・記述子、値を返すメソッド） */
    const val MAIN_TYPE_ENTRIES: Int = 8

    /** 本体のクラスの、関数 1 つの枠（`call_indirect_<型>` が呼ぶ `func_<n>` の Methodref・NameAndType・名前。実物は約 3） */
    const val MAIN_FUNCTION_ENTRIES: Int = 4

    /**
     * 見積もりの結果。[groupSize] は Endive に渡す 1 クラスあたりの関数の数（[DEFAULT_GROUP_SIZE] なら渡さない）。0 なら、関数 1 つでも
     * 組が溢れうる（Endive は 1 まで縮めても作れない）。[rebuilds] は、1 回のコンパイルでモジュール全体を作る回数の上界
     * （本体のクラスが溢れうるなら 2。bridge への切り替え）
     */
    class Plan(val groupSize: Int, val rebuilds: Int) {
        /** どの大きさでも組が溢れうる（コンパイルに入っても `ClassTooLargeException` で落ちる） */
        val overflows: Boolean get() = groupSize == 0
    }

    /** [module] をコンパイルするときの組の大きさと作り直しの回数を見積もる */
    fun plan(module: EndiveModule): Plan {
        val imported = module.importSection().count(ExternalType.FUNCTION)
        val bodies = module.codeSection().functionBodies()
        val n = imported + bodies.size
        val types = module.typeSection().typeCount()
        // 関数ごとの上界（呼び先を除く）と、異なる呼び先の数の累積和
        val pool = LongArray(n + 1)
        val calls = LongArray(n + 1)
        val counter = Counter()
        for (i in 0 until n) {
            val (own, callees) = if (i < imported) FUNCTION_BASE.toLong() to 0L else counter.function(bodies[i - imported].instructions())
            pool[i + 1] = pool[i] + own
            calls[i + 1] = calls[i] + callees
        }
        var g = DEFAULT_GROUP_SIZE
        while (g > 0 && !fits(n, g, types, pool, calls)) g = g shr 1
        val main = MAIN_FIXED.toLong() + types.toLong() * MAIN_TYPE_ENTRIES + n.toLong() * MAIN_FUNCTION_ENTRIES
        return Plan(g, if (main > POOL_LIMIT) 2 else 1)
    }

    /** 関数を [g] 個ずつの組にしたとき、どの組も [POOL_LIMIT] に収まるか */
    private fun fits(n: Int, g: Int, types: Int, pool: LongArray, calls: LongArray): Boolean {
        var start = 0
        while (start < n) {
            val end = minOf(start + g, n)
            val size = end - start
            val outside = calls[end] - calls[start]
            val total = CLASS_FIXED.toLong() + (pool[end] - pool[start]) + minOf(size, types).toLong() * TYPE_ENTRIES +
                minOf(outside, (n - size).toLong()) * CALL_ENTRIES
            if (total > POOL_LIMIT) return false
            start = end
        }
        return true
    }

    /** 関数ごとの即値を数える。配列は関数をまたいで使い回す */
    private class Counter {
        private val wide = Values()
        private val doubles = Values()
        private val ints = Values()
        private val floats = Values()
        private val others = Values()
        private val callees = Values()
        private val callTypes = Values()

        /** 関数の (呼び先を除く上界, 異なる呼び先の数) */
        fun function(instructions: List<Instruction>): Pair<Long, Long> {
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
                CALL_ENTRIES.toLong() * callTypes.distinct()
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
