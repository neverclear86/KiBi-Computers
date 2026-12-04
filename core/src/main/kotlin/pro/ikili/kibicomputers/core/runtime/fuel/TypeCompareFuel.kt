package pro.ikili.kibicomputers.core.runtime.fuel

import pro.ikili.kibicomputers.core.runtime.validation.TypeCosts
import pro.ikili.kibicomputers.core.runtime.validation.TypeShape
import run.endive.wasm.WasmModule
import run.endive.wasm.types.ExternalType
import run.endive.wasm.types.GlobalImport
import run.endive.wasm.types.Instruction
import run.endive.wasm.types.OpCode
import run.endive.wasm.types.ValType

/**
 * 実行時に具体的な型と比べる命令の、命令そのものの 1 に足す燃料（#1114。ADR 0028 の重みの一覧、ADR 0048 の「関数の型とサブタイプの比べ（#1038）」）。
 *
 * Endive 1.2.0 は、次の命令を実行するたびに、値の実際の型と即値の型を `ValType.heapTypeSubtype` で比べる（番号が同じなら比べない）。
 * 比べ 1 回の手間は、構造の確認（`ModulePrescan`）が [TypeCosts] の上界 `cmp`（段の数）で 10^5 段までに抑えているが、命令 1 つの燃料は 1 なので、
 * 1 つの命令でふつうの命令の数万倍の時間を使えた（手元の測定で、コンパイルしたコードの 1 段は約 2.3〜3 ns。燃料 1 は約 1.5〜2 ns）。
 *
 * - `ref.test`・`ref.cast`（`REF_TEST*`・`CAST_TEST*`）: 即値の型（期待する型）との比べ（`Instance.heapTypeMatch*`）
 * - `br_on_cast`・`br_on_cast_fail`: 2 つ目の型（ht2）との比べ
 * - `call_indirect`・`return_call_indirect`: テーブルの関数の型と、即値の関数の型との比べ（`Shaded.callIndirect` など）。段の数は下の「別のインスタンスの関数」
 *
 * 別のインスタンスの関数（#1154）: テーブルの関数が別のインスタンスのものだと、Endive 1.2.0 は `FunctionType.matches` で引数と戻り値を 1 つずつ
 * `ValType.matches` で比べ、具体的な型どうしなら要素ごとに `heapTypeSubtype` → `canonicallyEquivalent` が走る（実行で確かめた。引数 100 個・
 * フィールド 2,000 の双子の struct で、1 回約 0.5 ms）。比べには型の表を 1 つしか渡さず、相手の型の番号もその表で引く（インタプリタは呼ぶ側の表、
 * コンパイルありは呼ばれる側の表）ので、要素 1 つの手間は挿入のときには分からない。そこで、別のインスタンスの関数がテーブルに入りうるモジュール
 * （[foreignFuncs]）では、関数の型の段の数を、要素ごとの重み（[crossWeight]）の和と `cmp` の大きいほうで数える。
 * ほかのモジュールは、`cmp` と、引数と戻り値の数の大きいほう（コンポーネントの shim・fixup もテーブルを共有するので、前者に入る）。
 *
 * 待機点への変換（燃料の挿入のあとに入る）が巻き直しの入口で足す `ref.cast` は、ここでは数えない。変換が同じ式（[typeCompareFuel]）で
 * 関数ごとの定数にし、巻き戻しの出口でカーネルに渡して、マシンの燃料の借りにする（#1155。`Asyncify`、ADR 0329 の「巻き戻し・巻き直しの費用」）
 *
 * 足す燃料は、段の数のうち [FuelCosts.TYPE_COMPARE_SLACK] を超えた分 × [FuelCosts.TYPE_COMPARE_STEP]。slack 以下（親の鎖をたどるだけの比べ。
 * 鎖の深さの上限は 63）は数えない。実際の比べは上界よりずっと軽いことが多い（番号が同じなら比べない、親の鎖で当たればそこで止まる）ので、
 * 上界を全部燃料にすると、ふつうのプログラムを遅くするため。MVP のモジュール（lua.wasm と標準 OS のコマンド）と、型を 1 つの大きな rec グループに
 * まとめた GC の言語の出力は、どの型も slack 以下になり、挿入の出力は変わらない。
 *
 * 値は [TypeCosts.bounded] で、[ModuleLimits][pro.ikili.kibicomputers.core.runtime.validation.ModuleLimits] によらず決まった上限
 * （[FuelCosts.TYPE_COMPARE_MAX_STEPS]）で作る（挿入の出力がバイト列だけで決まるように）。型の表を 1 回なめて型ごとの値を作り、命令ごとには表を引くだけ。
 */
internal class TypeComparePlan(module: WasmModule) {
    private val types = module.typeSection()
    private val costs: TypeCosts = TypeCosts.bounded(TypeShape.of(types, strict = false), FuelCosts.TYPE_COMPARE_MAX_STEPS)

    /**
     * 別のインスタンスの関数がテーブルに入りうるか（#1154。バイト列だけで決まる）。funcref の値はインスタンスを持たず、テーブルが要素ごとに
     * 書いた側のインスタンスを覚えるので、入る道は、インスタンスどうしで共有したテーブル（import・export。そこから `table.copy` で自分のテーブルに
     * 写したものも）と、import した参照の型のグローバルをアクティブの要素・テーブルの初期値に置く形（持ち主のインスタンスを引いて置く。#706）だけ
     */
    private val foreignFuncs: Boolean = module.importSection().stream().anyMatch {
        it.importType() == ExternalType.TABLE || (it is GlobalImport && it.type().isReference)
    } || (0 until module.exportSection().exportCount()).any { module.exportSection().getExport(it).exportType() == ExternalType.TABLE }

    /** 即値の型ごとの比べの段の数（`call_indirect` の関数の型は [funcSteps]） */
    private val callSteps = LongArray(costs.count) { t -> if (costs.isFunc(t)) funcSteps(t) else costs.compareSteps(t) }

    /** 足す燃料が 0 でない型があるか（なければ命令を見ない。lua.wasm・標準 OS のコマンドは false） */
    val active: Boolean = callSteps.any { typeCompareFuel(it) > 0 }

    /** 関数の型 [t] との比べ（`call_indirect`）の段の数。`cmp` と、別のインスタンスの関数との `FunctionType.matches` の手間の大きいほう */
    private fun funcSteps(t: Int): Long {
        val f = if (foreignFuncs) types.getSubType(t).compType()?.funcType() else null
        val matches = if (f != null) {
            f.params().sumOf { crossWeight(it, result = false) } + f.returns().sumOf { crossWeight(it, result = true) }
        } else {
            (costs.paramCount(t) + costs.resultCount(t)).toLong()
        }
        return maxOf(costs.compareSteps(t), matches)
    }

    /**
     * 別のインスタンスの関数との比べの、要素 [v] 1 つの段の数の上界（#1154）。具体的な型の参照は、どのモジュールの型も構造の確認で比べ 1 回を
     * 10^5 段までに抑えているので [FuelCosts.TYPE_COMPARE_MAX_STEPS]。抽象の型の戻り値は、相手の戻り値の型の親の鎖をたどる
     * （`heapTypeSubtype(相手, 期待)`）ので [FuelCosts.TYPE_COMPARE_CHAIN_STEPS]（鎖の深さの上限 63 の次）。抽象の型の引数（`heapTypeSubtype(期待, 相手)` は
     * 1 つ目が抽象の型なら鎖をたどらない）と数値は 1
     */
    private fun crossWeight(v: ValType, result: Boolean): Long = when {
        !v.isReference -> 1L
        v.typeIdx() >= 0 -> FuelCosts.TYPE_COMPARE_MAX_STEPS
        result -> FuelCosts.TYPE_COMPARE_CHAIN_STEPS
        else -> 1L
    }

    /** 命令 [ins] の、命令そのものの 1 に足す燃料（比べのない命令と、抽象の型との比べは 0） */
    fun staticFuel(ins: Instruction): Long {
        if (!active) return 0L
        val heapType = when (ins.opcode()) {
            OpCode.REF_TEST, OpCode.REF_TEST_NULL, OpCode.CAST_TEST, OpCode.CAST_TEST_NULL -> ins.operand(0)
            OpCode.BR_ON_CAST, OpCode.BR_ON_CAST_FAIL -> ins.operand(3)
            OpCode.CALL_INDIRECT, OpCode.RETURN_CALL_INDIRECT -> {
                val t = ins.operand(0)
                return if (t in 0 until costs.count) typeCompareFuel(callSteps[t.toInt()]) else 0L
            }
            else -> return 0L
        }
        if (heapType < 0 || heapType >= costs.count) return 0L
        return typeCompareFuel(costs.compareSteps(heapType.toInt()))
    }
}

/**
 * 段の数 [steps] の比べ 1 回に足す燃料（#1114）: [FuelCosts.TYPE_COMPARE_SLACK] を超えた分 × [FuelCosts.TYPE_COMPARE_STEP]。
 * 燃料の挿入（[TypeComparePlan]）と、待機点への変換が巻き直しで足す `ref.cast` の見込み（#1155。`Asyncify`）が使う
 */
internal fun typeCompareFuel(steps: Long): Long =
    if (steps > FuelCosts.TYPE_COMPARE_SLACK) (steps - FuelCosts.TYPE_COMPARE_SLACK) * FuelCosts.TYPE_COMPARE_STEP else 0L
