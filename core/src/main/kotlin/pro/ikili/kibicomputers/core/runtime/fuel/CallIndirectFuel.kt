package pro.ikili.kibicomputers.core.runtime.fuel

import pro.ikili.kibicomputers.engine.endive.wasm.types.Instruction
import pro.ikili.kibicomputers.engine.endive.wasm.types.OpCode
import pro.ikili.kibicomputers.engine.endive.wasm.types.TypeSection

/**
 * `call_indirect`・`return_call_indirect` の関数の型の照合に、命令そのものの 1 のほかに足す燃料（#1114・#1305。ADR 0028 の重みの一覧）。
 *
 * Endive は、テーブルの関数の型と即値の型の番号が違えば、2 つの型の rec グループを位置 0 からグループの全部の型について構造で比べる
 * （`TypeSection.canonicallyEquivalent`）。命令 1 つの燃料は 1 なので、大きな関数の型だけの rec グループを 2 つ並べると、1 つの命令で
 * ふつうの命令の数万倍の時間を使えた。そこで、即値の型の rec グループの全部の型の（1 + 引数の数 + 戻り値の数）の和を段の数とする。
 * 具体的な型への参照・親のある型・struct・array は読み込みで断る（#1272）ので、1 つの要素の比べは 1 段で終わる。別のインスタンスの関数との
 * 比べ（`FunctionType.matches`。引数と戻り値を 1 つずつ比べる）も、この和を超えない。相手の型がいるかは見ない（多めに数えるだけ）。
 *
 * 足す燃料は、段の数のうち [FuelCosts.TYPE_COMPARE_SLACK] を超えた分 × [FuelCosts.TYPE_COMPARE_STEP]。lua.wasm・標準 OS のコマンドは、
 * どの型も slack 以下で 0。型の表を 1 回なめて型ごとの燃料を作り、命令ごとには表を引くだけ。バイト列だけで決まる
 */
internal class CallIndirectFuel(types: TypeSection) {
    /** 平らな型の番号ごとの足す燃料（全部 0 なら `null`。命令の即値を読まない） */
    private val fuel: LongArray?

    init {
        val perType = LongArray(types.subTypeCount())
        var t = 0
        for (g in 0 until types.typeCount()) {
            val group = types.getRecType(g).subTypes()
            val steps = group.sumOf { sub -> 1L + (sub.compType().funcType()?.let { it.params().size + it.returns().size } ?: 0) }
            perType.fill(fuelOf(steps), t, t + group.size)
            t += group.size
        }
        fuel = perType.takeIf { all -> all.any { it > 0 } }
    }

    /** 命令 [ins] に足す燃料（`call_indirect`・`return_call_indirect` のほかは 0） */
    fun extraFuel(ins: Instruction): Long {
        val perType = fuel ?: return 0L
        val op = ins.opcode()
        return if (op == OpCode.CALL_INDIRECT || op == OpCode.RETURN_CALL_INDIRECT) perType[ins.operand(0).toInt()] else 0L
    }

    private fun fuelOf(steps: Long): Long =
        (minOf(steps, FuelCosts.TYPE_COMPARE_MAX_STEPS) - FuelCosts.TYPE_COMPARE_SLACK).coerceAtLeast(0L) * FuelCosts.TYPE_COMPARE_STEP
}
