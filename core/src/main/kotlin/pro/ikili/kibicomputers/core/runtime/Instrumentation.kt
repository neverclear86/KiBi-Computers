package pro.ikili.kibicomputers.core.runtime

import pro.ikili.kibicomputers.core.runtime.asyncify.Asyncify
import pro.ikili.kibicomputers.core.runtime.asyncify.AsyncifyDebug
import pro.ikili.kibicomputers.core.runtime.asyncify.AsyncifyUnsupported
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector

/**
 * 読み込むときにかける書き換え（燃料の計測コードの挿入 #38 と、待機点への変換 #329）の順番を1か所で決める。
 *
 * 順番は「燃料の計測コードの挿入 → 待機点への変換」（#341）。逆にすると、変換で足した細かい `if` の分だけ燃料のセグメントが増え、
 * lua.wasm の `luaV_execute` が JVM のメソッドの上限（64 KB）を超えて、ランタイムコンパイラでコンパイルできなかった
 * （WASM の命令の数が約 29,100 → この順で約 21,400。生成したメソッドは約 50 KB）。この順には、次の性質もある:
 * - 燃料を引くコードは、変換で包んだ `if (state == NORMAL)` の中に入るので、巻き直しの間は引かない（同じ命令を二度数えない）。
 *   変換が足したコード（状態の確かめ、ランと呼び出しの包み、一時ローカルへの出し入れ）は、実行時には数えない。その分は、
 *   止まりうる関数のセグメントの課金の定数を倍にして見込む（#389。`FuelCosts.ASYNCIFY_NUMERATOR`。挿入の結果の課金の位置
 *   `FuelInjector.Result.sites` を変換に渡す）。葉の関数（止まりうる関数でない関数）の課金は変えない
 * - 燃料の残りを写したローカル変数は、待ち点の後では生きていない（呼び出しの前にグローバルへ書き戻し、戻った直後に読み直す）ので、
 *   退避も復元もされない（#338。巻き直しの後は、呼ばれたときの値か 0 のまま）。使う前にグローバルから読み直すので、古い値で数えることはない
 * - 燃料切れの import（`kibi.fuel`）は、変換のときには普通の import として見える。止まりうる関数の中のものは待ち点にする（#339。下記）
 *
 * 燃料切れの待ち点化（#339。ADR 0329 の「燃料切れの待ち点化」）: 変換は、次の2段で試す。
 * 1. 止まりうる関数の中の `kibi.fuel` も待ち点にする（`kibi.async_fuel` に書き換える）
 * 2. 1 を変換できない作りで断られたら（燃料の確かめで loop が待ち点になり、その中の SIMD の命令などに当たったとき）、
 *    同じ挿入の結果を、燃料切れを待ち点にせずに変換する（入力待ちだけが待ち点。#329 と同じ）
 * 2 も断られたら、2 の理由で断る
 */
internal object Instrumentation {
    /**
     * 挿入・変換の出力の版（#82、ADR 0082）。保存データはモジュールを元のバイト列で持ち、戻すときに挿入・変換をやり直して
     * 後のハッシュを照合する。そのため挿入・変換は決定的であること（同じ入力から同じバイト列。`InstrumentationDeterminismTest`）。
     * 出力を変える変更（燃料のセグメントの切り方、変換の形など）をしたら、この版を上げる
     */
    const val VERSION: Int = 15

    /**
     * [applyDetailed] の結果。
     *
     * @property bytes 書き換えた後の WASM
     * @property fuelYield 燃料切れも待ち点にした（段1）
     * @property fuelYieldRejection 段1を断られて段2で変換したときの、段1を断った理由。それ以外は `null`
     */
    class Applied(val bytes: ByteArray, val fuelYield: Boolean, val fuelYieldRejection: String?)

    /**
     * [wasm] に燃料の計測コードを挿入し、[waitImports] が空でなければ待機点への変換をかける。重いので、メインスレッドでは呼ばない。
     *
     * [checkpoint] は書き換えの途中で呼ぶ（検証の時間の上限。#40）。引数はどの段階か（エラーメッセージに使う）
     *
     * [afterFuel] は、待機点への変換にかける前（[waitImports] が空でないときだけ）に、燃料の計測コードを挿入した後のバイト列を渡して呼ぶ。
     * 変換は、このバイト列を Endive の parse に最大 2 回（段1と、断られたときの段2）かけるので、parse の前に確かめたいこと
     * （型の解決の手間の上限。#1042）をここで確かめられる。例外を投げれば、そのまま呼び出し元に出る
     *
     * @throws AsyncifyUnsupported 変換できない作り（段2で断られた理由）
     * @throws WasmLoadException WASM として読めない、予約した名前を使っている、時間の上限を超えた
     */
    @Throws(WasmLoadException::class)
    fun applyDetailed(
        wasm: ByteArray,
        waitImports: Set<String>,
        checkpoint: (stage: String) -> Unit = {},
        afterFuel: (ByteArray) -> Unit = {},
    ): Applied {
        val metered = FuelInjector.inject(wasm) { checkpoint(STAGE_FUEL) }
        if (waitImports.isEmpty()) return Applied(metered.bytes, false, null)
        afterFuel(metered.bytes)
        return try {
            val r = transformStage1(metered, waitImports) { checkpoint(STAGE_ASYNCIFY) }
            Applied(r.bytes, true, null)
        } catch (e: AsyncifyUnsupported) {
            val r = Asyncify.transform(metered.bytes, waitImports, null, metered::originalFunc, fuelSites = metered.sites) { checkpoint(STAGE_ASYNCIFY) }
            Applied(r.bytes, false, e.message ?: "理由不明")
        }
    }

    /**
     * 段1（燃料切れも待ち点にする）の変換だけをかける。[debug]・[extraRoots]（[Asyncify.transform]）は、同じ手順の出力を変換の比較器で
     * 確かめるためのテスト用（#1262）。本番は既定のまま
     */
    fun transformStage1(
        metered: FuelInjector.Result,
        waitImports: Set<String>,
        debug: AsyncifyDebug = AsyncifyDebug.NONE,
        extraRoots: ((definedIndex: Int) -> Boolean)? = null,
        checkpoint: () -> Unit = {},
    ): Asyncify.Result = Asyncify.transform(
        metered.bytes, waitImports, YIELD_IMPORT, metered::originalFunc,
        debug = debug, fuelSites = metered.sites, extraRoots = extraRoots, checkpoint = checkpoint,
    )

    /** [applyDetailed] の書き換えた後の WASM だけを返す */
    @Throws(WasmLoadException::class)
    fun apply(wasm: ByteArray, waitImports: Set<String>, checkpoint: (stage: String) -> Unit = {}): ByteArray =
        applyDetailed(wasm, waitImports, checkpoint).bytes

    /** 段1で待ち点にする燃料切れの import（コンポーネントの core モジュールにも同じものを使う。#803） */
    const val YIELD_IMPORT: String = "${WasmFuel.IMPORT_MODULE}.${WasmFuel.IMPORT_NAME}"

    /** [apply] の [checkpoint] に渡す段階の名前: 燃料の計測コードの挿入 */
    const val STAGE_FUEL: String = "燃料の計測コードの挿入"

    /** 同じく、待機点への変換 */
    const val STAGE_ASYNCIFY: String = "待機点への変換"
}
