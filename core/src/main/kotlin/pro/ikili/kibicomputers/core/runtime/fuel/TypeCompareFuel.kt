package pro.ikili.kibicomputers.core.runtime.fuel

import pro.ikili.kibicomputers.core.runtime.validation.TypeCosts
import pro.ikili.kibicomputers.core.runtime.validation.TypeShape
import run.endive.wasm.WasmModule
import run.endive.wasm.types.Instruction
import run.endive.wasm.types.OpCode

/**
 * 実行時に具体的な型と比べる命令の、命令そのものの 1 に足す燃料（#1114。ADR 0028 の重みの一覧、ADR 0048 の「関数の型とサブタイプの比べ（#1038）」）。
 *
 * Endive 1.2.0 は、次の命令を実行するたびに、値の実際の型と即値の型を `ValType.heapTypeSubtype` で比べる（番号が同じなら比べない）。
 * 比べ 1 回の手間は、構造の確認（`ModulePrescan`）が [TypeCosts] の上界 `cmp`（段の数）で 10^5 段までに抑えているが、命令 1 つの燃料は 1 なので、
 * 1 つの命令でふつうの命令の数万倍の時間を使えた（手元の測定で、コンパイルしたコードの 1 段は約 2.3〜3 ns。燃料 1 は約 1.5〜2 ns）。
 *
 * - `ref.test`・`ref.cast`（`REF_TEST*`・`CAST_TEST*`）: 即値の型（期待する型）との比べ（`Instance.heapTypeMatch*`）
 * - `br_on_cast`・`br_on_cast_fail`: 2 つ目の型（ht2）との比べ
 * - `call_indirect`・`return_call_indirect`: テーブルの関数の型と、即値の関数の型との比べ（`Shaded.callIndirect` など）。
 *   テーブルの関数が別のインスタンスのもの（コンポーネントの shim・fixup のほか、core モジュールどうしがテーブルを通して渡したものも）のときは
 *   `FunctionType.matches` で引数と戻り値を 1 つずつ比べるので、段の数は `cmp` と、引数と戻り値の数の大きいほうで数える（引数・戻り値が数値だけのときの値）
 *
 * 数えていないもの（#1154・#1155。ADR 0048）: 別のインスタンスの関数の型が数値だけという前提（具体的な型の引数・戻り値なら、引数 + 戻り値の数 × `cmp` になりうる）と、
 * 待機点への変換（燃料の挿入のあとに入る）が巻き直しで足す `ref.cast`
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

    /** 足す燃料が 0 でない型があるか（なければ命令を見ない。lua.wasm・標準 OS のコマンドは false） */
    val active: Boolean = (0 until costs.count).any { extra(stepsOf(it)) > 0 }

    /** 関数の型 [t] との比べの段の数（`call_indirect`。`cmp` と、引数と戻り値の数の大きいほう） */
    private fun stepsOf(t: Int): Long = if (costs.isFunc(t)) maxOf(costs.compareSteps(t), (costs.paramCount(t) + costs.resultCount(t)).toLong()) else costs.compareSteps(t)

    private fun extra(steps: Long): Long = if (steps > FuelCosts.TYPE_COMPARE_SLACK) (steps - FuelCosts.TYPE_COMPARE_SLACK) * FuelCosts.TYPE_COMPARE_STEP else 0L

    /** 命令 [ins] の、命令そのものの 1 に足す燃料（比べのない命令と、抽象の型との比べは 0） */
    fun staticFuel(ins: Instruction): Long {
        if (!active) return 0L
        val heapType = when (ins.opcode()) {
            OpCode.REF_TEST, OpCode.REF_TEST_NULL, OpCode.CAST_TEST, OpCode.CAST_TEST_NULL -> ins.operand(0)
            OpCode.BR_ON_CAST, OpCode.BR_ON_CAST_FAIL -> ins.operand(3)
            OpCode.CALL_INDIRECT, OpCode.RETURN_CALL_INDIRECT -> return extra(funcSteps(ins.operand(0)))
            else -> return 0L
        }
        if (heapType < 0 || heapType >= costs.count) return 0L
        return extra(costs.compareSteps(heapType.toInt()))
    }

    private fun funcSteps(typeIdx: Long): Long = if (typeIdx in 0 until costs.count) stepsOf(typeIdx.toInt()) else 0L
}
