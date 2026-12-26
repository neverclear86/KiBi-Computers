package pro.ikili.kibicomputers.core.runtime.fuel

import pro.ikili.kibicomputers.core.runtime.WasmFuel
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.validation.LoadFailureMessages
import pro.ikili.kibicomputers.core.runtime.validation.UserReasons
import pro.ikili.kibicomputers.engine.endive.wasm.Parser
import pro.ikili.kibicomputers.engine.endive.wasm.types.AnnotatedInstruction
import pro.ikili.kibicomputers.engine.endive.wasm.types.ExternalType
import pro.ikili.kibicomputers.engine.endive.wasm.types.FunctionImport
import pro.ikili.kibicomputers.engine.endive.wasm.types.Import
import pro.ikili.kibicomputers.engine.endive.wasm.types.OpCode
import java.io.ByteArrayOutputStream

/**
 * 燃料の仮の重み（ADR 0028。確定は #251）。燃料 1 は、おおよそ WASM の命令 1 つ。
 *
 * ただし、待機点に変換した止まりうる関数（#329）では、セグメントの課金を [ASYNCIFY_NUMERATOR] / [ASYNCIFY_DENOMINATOR] 倍にする（今は 2 倍。#389）。
 * 変換が足したコードの CPU 時間を見込むためで、そのときの燃料 1 は、元の命令 1 つのおおよそ半分になる。ここで重みを確定するときは、この倍率も見る。
 *
 * 長さに比例する命令は、命令そのものの 1 に加えて、長さに応じた分を課す（1 命令で大量のメモリを動かせるため）。
 */
internal object FuelCosts {
    /** 命令 1 つ */
    const val INSTRUCTION: Long = 1

    /** `memory.copy`・`memory.fill`・`memory.init`: 長さ（バイト）を右にこれだけずらした分（8 バイトで 1） */
    const val MEMORY_BYTES_SHIFT: Int = 3

    /** `table.copy`・`table.fill`・`table.init`・`table.grow`: 要素の数を右にこれだけずらした分（1 要素で 1） */
    const val TABLE_ELEMENTS_SHIFT: Int = 0

    /**
     * `memory.grow`: 増えたページ数を左にこれだけずらした分（1 ページ = 64 KiB を `memory.fill` したのと同じ 8,192）。
     * `memory.grow`・`table.grow` は、実行した後に実際に増えた分だけを引く（失敗して -1 を返したら 0。#335）
     */
    const val MEMORY_GROW_PAGE_SHIFT: Int = 13

    /**
     * 巻き戻して待つとき（燃料切れ #339、入出力の待ち #1279）の、退避した値 1 つあたりの燃料（積む・取り出すの分。約 30〜75 ns）。
     * 巻き戻した時点で、[ASYNC_SITE] の分と合わせてマシンの燃料から引く。仮の値（確定は #251）
     */
    const val ASYNC_VALUE: Long = 8

    /**
     * 巻き直しで、止まった呼び出しに着くまでに確かめる待ち点 1 つあたりの燃料（#1279。約 10 ns）。変換が関数ごとに選んで埋める。
     * 大きな関数（変換した後の本体が [ASYNC_HUGE_BODY_BYTES] 以上）は [ASYNC_SITE_HUGE]。仮の値（確定は #251）。
     *
     * 変換の出力に入る値なので、変えるときは `Instrumentation.VERSION` も上げる（[ASYNC_SITE_HUGE]・[ASYNC_HUGE_BODY_BYTES]・[ASYNC_SITE_UNITS] も同じ）
     */
    const val ASYNC_SITE: Long = 2

    /**
     * [ASYNC_SITE] の、大きな関数の値（約 100〜280 ns。HotSpot は 8,000 バイトを超えるメソッドを JIT しないので、桁が変わる）。
     * 変換の出力に入るので、変えるときは `Instrumentation.VERSION` も上げる
     */
    const val ASYNC_SITE_HUGE: Long = 32

    /** [ASYNC_SITE_HUGE] にする、変換した後の関数の本体の大きさ（WASM のバイト数）。変えるときは `Instrumentation.VERSION` も上げる */
    const val ASYNC_HUGE_BODY_BYTES: Int = 4_096

    /**
     * 待ち点 1 つの重み（#1279）。巻き直しが通るほかの確かめと構造（ラン、待ち点を含む構造とその運ぶ値、参照の上書きの確かめ）は 1 つが重み 1。
     * フレームの燃料は、「止まった待ち点までの待ち点の数 × これ」と「その手前のほかの確かめと構造の数」の大きい方に、[ASYNC_SITE]（大きな関数は
     * [ASYNC_SITE_HUGE]）を掛けてこれで割ったもの。待ち点 1 つの単価は、手前のラン・構造 4 つまでを含み、超える分はランなどが 1 つで単価の 1/4。
     * lua.wasm の大きな関数は待ち点 1 つに約 5〜7 個で、その入れ子の限界の実測の時間（燃料 1 が約 6 ns）に合う。
     * 変えるときは `Instrumentation.VERSION` も上げる
     */
    const val ASYNC_SITE_UNITS: Long = 4

    /**
     * 1 回の巻き戻し・巻き直しの費用（燃料）の上限（#1279）。巻き直しは途中で止められないので、これを超える深さで待とうとしたプロセスは、
     * 巻き直す前に終わらせる。燃料 1 は約 4〜9 ns なので 10 ms 台。仮の値（確定は #251）
     */
    const val ASYNC_MAX_COST: Long = 2_000_000

    /**
     * GC のオブジェクトを作る命令（`struct.new*`・`array.new*`）1 つの、命令そのものの 1 に足す分（#939）。
     * 作る前に RAM に数えるホストの関数（`kibi.gc_alloc`）を呼ぶので、その呼び出しの重さを見込む。`struct.new` はさらにフィールドの数、
     * `array.new_fixed` は要素の数を足す
     */
    const val GC_ALLOCATION: Long = 4

    /**
     * 待ち点で GC のオブジェクトの勘定を生きている量で数え直すとき（#1002）の、辿った手間 1（参照のスロット 1 つ。オブジェクト 1 つは 4）あたりの燃料。
     * 巻き戻しの費用（[ASYNC_VALUE]）と同じく、マシンの燃料から借りとして引く。数え直しは確保した量が前回の生きている量に届くたびなので、
     * 確保 1 バイトあたりの課金は一定に収まる（16 バイトの確保につき、最大でおおよそ この値）。
     *
     * 値は負荷試験（#1063。`docs/load-test.md` の「#1063 の結果」）で測った重さの比から決めた仮の値（確定は #251）: 辿る手間 1 は
     * 約 45 ns、ふつうの命令の燃料 1 は約 1.5〜2.0 ns で、比は約 22〜30 倍。32 はその上端の 30 前後を 2 の冪に丸めた値。
     * 1 では約 30 倍安く課金され、RAM いっぱいの鎖を辿り続ける台が許可を占めた
     */
    const val GC_RECOUNT_WORK: Long = 32

    /**
     * `array.new`・`array.new_default`・`array.new_data`・`array.fill`・`array.copy`・`array.init_data`: 要素の数を右にこれだけずらした分（1 要素で 1。#939）。
     * Endive は要素を `long`（8 バイト）で持つので、`memory.fill` の 8 バイトで 1 と合う
     */
    const val ARRAY_ELEMENTS_SHIFT: Int = 0

    /**
     * `array.new_elem`・`array.init_elem`: 要素の数を左にこれだけずらした分（1 要素で 4。#939）。Endive は要素ごとに要素セグメントの式を
     * 評価し直す（スタックと結果のオブジェクトを作る）ので、ほかの配列の命令より重くする
     */
    const val ARRAY_ELEM_ITEMS_SHIFT: Int = -2

    /**
     * 具体的な型と比べる命令（`ref.test`・`ref.cast`・`br_on_cast*`・`call_indirect`・`return_call_indirect`。[TypeComparePlan]。#1114）の、
     * 比べ 1 段（`heapTypeSubtype` の 1 回、`canonicallyEquivalent` の要素 1 つ）あたりの燃料。手元（温まった JVM、コンパイルしたコード）で
     * 失敗する `ref.test` の 1 段が約 2.3〜3.1 ns、燃料 1 が約 1.5〜2.0 ns（#1063）で、比は約 1.2〜2。2 はその上端を 2 の冪に丸めた値（確定は #251）
     */
    const val TYPE_COMPARE_STEP: Long = 2

    /**
     * 比べの段の数のうち、数えない分（#1114）。親の鎖をたどるだけの比べ（鎖の深さの上限は 63。相手のいない型の比べは鎖の深さで決まる）は
     * 数えない。lua.wasm・標準 OS のコマンドと、型を 1 つの大きな rec グループにまとめた GC の言語の出力は、どの型もこれ以下
     */
    const val TYPE_COMPARE_SLACK: Long = 64

    /**
     * 抽象の型の戻り値 1 つの、別のインスタンスの関数との比べの段の数の上界（#1154）。相手の戻り値の型の親の鎖の段の数で、鎖の深さの上限
     * （`ModuleLimits.maxSubtypeDepth` の既定 63）に 1 を足した値。挿入の出力がバイト列だけで決まるよう、`ModuleLimits` からは読まない。
     * [TYPE_COMPARE_SLACK]（数えない分の調整用の仮の値。確定は #251）とは別の値で、今は同じ 64 だが、変えるときは `Instrumentation.VERSION` も上げる
     */
    const val TYPE_COMPARE_CHAIN_STEPS: Long = 64

    /**
     * 比べ 1 回の段の数を数える上限（#1114）。構造の確認の上限（`ModuleLimits.maxTypeComparisonWork` の既定）と同じ値だが、挿入の出力が
     * バイト列だけで決まるよう、`ModuleLimits` からは読まない。比べ 1 回に足す燃料は最大 (この値 − [TYPE_COMPARE_SLACK]) × [TYPE_COMPARE_STEP]（約 2 × 10^5）。
     * 別のインスタンスの関数との `call_indirect`（#1154）は、具体的な型の引数・戻り値 1 つごとにこの値を数えるので、命令 1 つで最大 約 4 × 10^8
     * （引数・戻り値の上限 1,000 ずつ）
     */
    const val TYPE_COMPARE_MAX_STEPS: Long = 100_000

    /**
     * 比べの段の数を字句（`EquivalenceWork`）で細かくするとき（#1160）の、字句の数の上限。超えたら細かくせず、`cmp` で数える。字句の計算は
     * 字句 N 個で O(N log N)（約 50 万個で約 0.2 秒）。`CompileWork.MAX_TOKENS` と同じ値だが、挿入の出力がバイト列だけで決まるよう、別に置く
     * （変えるときは `Instrumentation.VERSION` も上げる）
     */
    const val TYPE_COMPARE_MAX_TOKENS: Int = 1 shl 19

    /**
     * 待機点への変換（#329）が足したコードの見込み（#389。ADR 0329 の「#389: 変換が足すコードの見込み」）。
     * 変換は、止まりうる関数（変換した関数）のセグメントの課金を、[ASYNCIFY_NUMERATOR] / [ASYNCIFY_DENOMINATOR] 倍（切り上げ）にする。
     * 変換したモジュールは、同じ燃料でも CPU 時間が長い（足したコードと、JVM のコンパイルの効きの差）ので、燃料で tick あたりの CPU を抑える前提をそろえる。
     * 実行時の命令は増えない（課金の定数が大きくなるだけ）。葉の関数（止まりうる関数でない関数）は変えない。仮の値で、確定は #251
     */
    const val ASYNCIFY_NUMERATOR: Long = 2

    /** [ASYNCIFY_NUMERATOR] の分母 */
    const val ASYNCIFY_DENOMINATOR: Long = 1
}

/**
 * 挿入した燃料の計測コードの位置（#389）。待機点への変換が、止まりうる関数の課金の定数を差し替えるのに使う。
 *
 * @property charges 定義済みの関数ごと（コードセクションの並び）の、セグメントの課金（`fuel -= n`）の `i64.const n` の位置。
 *   関数の本体（ローカル変数の宣言を含む）の先頭からのバイトの位置で、小さい順
 * @property weight 止まりうる関数の課金の倍率（既定は [AsyncifyFuelWeight.DEFAULT]）
 * @property checks 定義済みの関数ごとの、残りの確かめ（`if (fuel < 0) fuel = kibi.fuel(fuel)`）の `if` の位置（#338）。
 *   位置の取り方は [charges] と同じ。待機点への変換が、燃料切れの待ち点を 1 つの呼び出しの場所に畳むのに使う。`null` なら畳まない（#338 のこの項目の前の形）
 */
internal class FuelSites(
    val charges: Array<IntArray>,
    val weight: AsyncifyFuelWeight = AsyncifyFuelWeight.DEFAULT,
    val checks: Array<IntArray>? = null,
) {
    /** 倍率だけを変えたもの（測るため） */
    fun withWeight(weight: AsyncifyFuelWeight): FuelSites = FuelSites(charges, weight, checks)

    /** 確かめの位置を渡さないもの（燃料切れの待ち点を畳まない、前の形。測って比べるため） */
    fun withoutChecks(): FuelSites = FuelSites(charges, weight, null)
}

/**
 * 止まりうる関数の課金の倍率（#389）: 課金 n を `ceil(n × numerator / denominator)` にする。
 * 整数だけで計算する（燃料の数がバイト列だけで決まるように）
 */
internal class AsyncifyFuelWeight(val numerator: Long, val denominator: Long) {
    init {
        require(denominator > 0 && numerator >= denominator) { "倍率は 1 以上: $numerator / $denominator" }
    }

    /** 課金 [cost] を見込んだ課金 */
    fun apply(cost: Long): Long = (cost * numerator + denominator - 1) / denominator

    override fun toString(): String = "$numerator/$denominator"

    companion object {
        /** 本番の倍率（[FuelCosts.ASYNCIFY_NUMERATOR]） */
        val DEFAULT: AsyncifyFuelWeight = AsyncifyFuelWeight(FuelCosts.ASYNCIFY_NUMERATOR, FuelCosts.ASYNCIFY_DENOMINATOR)

        /** 見込まない（#389 の前の形。測るため） */
        val NONE: AsyncifyFuelWeight = AsyncifyFuelWeight(1, 1)
    }
}

/**
 * 読み込み時に WASM へ燃料の計測コードを挿入する（#38。方式は ADR 0028、PoC は `poc/fuel-metering/`）。
 *
 * 入れるもの:
 * - 可変の i64 のグローバル（残りの燃料）。[WasmFuel.EXPORT_GLOBAL] という名前で export する
 * - import の関数 [WasmFuel.IMPORT_MODULE].[WasmFuel.IMPORT_NAME]（`(i64 残り) -> (i64 新しい残り)`）。
 *   燃料が負になったときに呼ぶ。カーネルはここでスレッドを止めて次の tick を待つ（#27）か、例外を投げて実行をやめさせる
 *
 * 数え方:
 * - 関数の本体を「途中で分岐の出入りがない命令の並び」（セグメント）に分け、各セグメントの先頭でその命令数を引く。
 *   `block`・`try_table` に入るところは分岐の行き先にならないので、前のセグメントとまとめる（挿入するコードを小さくする）
 * - 残りが負かを確かめて [WasmFuel.IMPORT_NAME] を呼ぶのは、関数の入口と `loop` の先頭だけ。
 *   終わらない実行は必ずどちらかを通るので、確かめる間に実行される命令は関数 1 つの長さで抑えられる
 * - 長さに比例する命令（[FuelCosts]）は、その命令の直前で、スタックの一番上にある長さを読んで引く
 *   （上限は設けない）。`memory.grow`・`table.grow` だけは、命令の後で実際に増えた分を引く（失敗したら引かない）
 *
 * 残りの置き場所: 関数の中ではローカル変数に写し、ほかの関数を呼ぶ前・戻る前・例外を投げる前にグローバルへ書き戻し、
 * 呼び出しから戻った後にグローバルから読み直す。ホストの関数（システムコール）は、呼ばれている間にグローバルを読み書きして燃料を課せる。
 * ただし `try_table` を含む関数は、ローカルに写さずグローバルを直接読み書きする（理由は ADR 0028）。
 *
 * GC のオブジェクト（struct・array）を作る命令（と、オブジェクトを作る式の要素セグメントを使う `table.init`・`array.init_elem`）があれば、
 * import の関数 [WasmFuel.IMPORT_MODULE].[WasmFuel.GC_ALLOC_NAME]（型は燃料と同じ）も足し、作る命令の前にそのバイト数（[GcPlan]）で呼ぶ。
 * ホストはそこで RAM に数え、数えられなければトラップで止める（#939。ADR 0048 の「GC のオブジェクト」）。
 *
 * import の関数を1つ（GC の確保の import も足すなら2つ）足すので、定義済みの関数の番号がその数だけずれる。`call`・`return_call`・`ref.func`、
 * export、start、要素セグメント、グローバルの初期値の番号を付け替える。名前のカスタムセクションは捨てる。
 *
 * 断るもの（[WasmLoadException]）: WASM として読めない、すでに [WasmFuel] の名前を import・export している
 * （プレイヤーが燃料・RAM の勘定を自分で書き換えられてしまう）、グローバルを import している、初期値の式を持つテーブル、
 * 作る GC のオブジェクトの大きさを読み込みのときに決められない定数式（[GcCosts.estimate]）。
 */
internal object FuelInjector {
    /**
     * 挿入の結果。
     *
     * @property bytes 挿入した後の WASM
     * @property checks 残りを確かめるところの数
     * @property charges 燃料を引くところの数
     * @property maxUnchecked 残りを確かめる間に引かれうるセグメントの課金の合計の最大（燃料の行き過ぎの上限の目安）。命令の数に、命令だけで決まる
     *   GC の分（#939）と型の比べの分（#1114）を足したもの。長さに比例する分は含まない。
     *   待機点への変換の倍率は含まない: 待機点に変換した止まりうる関数の中では課金を [FuelCosts.ASYNCIFY_NUMERATOR] / [FuelCosts.ASYNCIFY_DENOMINATOR] 倍にする（#389）ので、
     *   燃料で見た行き過ぎは、この値の最大でその倍率倍（今は 2 倍）になる
     * @property sizesBefore 定義済みの関数ごとの、挿入の前の本体の大きさ（バイト）
     * @property sizesAfter 同じく挿入の後
     * @property fuelFunc 足した [WasmFuel.IMPORT_NAME] の import の関数の番号（元の関数の import の数）。
     *   これ以上の番号の定義済みの関数は、元のモジュールより [addedFuncs] だけ大きい
     * @property sites 挿入した課金と残りの確かめの位置（#389・#338。待機点への変換に渡す）
     * @property gcFunc 足した [WasmFuel.GC_ALLOC_NAME] の import の関数の番号（[fuelFunc] + 1。#939）。GC のオブジェクトを作る命令がなく、足さなかったら -1
     */
    class Result(
        val bytes: ByteArray,
        val checks: Int,
        val charges: Int,
        val maxUnchecked: Long,
        val sizesBefore: IntArray,
        val sizesAfter: IntArray,
        val fuelFunc: Int,
        val sites: FuelSites,
        val gcFunc: Int = -1,
    ) {
        /** 足した import の関数の数（燃料の 1 つと、あれば GC の確保の 1 つ） */
        val addedFuncs: Int get() = if (gcFunc >= 0) 2 else 1

        /** 挿入した後の関数の番号 [index] を、元のモジュールの番号に戻す（足した import そのものは -1） */
        fun originalFunc(index: Int): Int = when {
            index < fuelFunc -> index
            index < fuelFunc + addedFuncs -> -1
            else -> index - addedFuncs
        }
    }

    /**
     * [wasm] に計測コードを挿入する。重いので（lua.wasm で数十 ms）、メインスレッドでは呼ばない。
     *
     * [checkpoint] は関数の本体を1つ書き換えるごとに呼ぶ（検証の時間の上限。#40）。投げた [WasmLoadException] はそのまま外に出る
     *
     * [sharedGlobal] なら、残りのグローバルを定義せずに [WasmFuel.IMPORT_MODULE].[WasmFuel.IMPORT_GLOBAL]（可変の i64）として
     * import し、それを [WasmFuel.EXPORT_GLOBAL] として export する（#263。コンポーネントの core インスタンスどうしで残りを共有する）。
     * import はグローバルの import の最後に足すので、定義済みのグローバルの番号が1つずれる。`global.get`・`global.set`、export、
     * 定数式（グローバル・要素・データの初期値）の番号を付け替える。このときは、ほかのグローバルの import も断らない
     */
    @Throws(WasmLoadException::class)
    fun inject(wasm: ByteArray, sharedGlobal: Boolean = false, checkpoint: () -> Unit = {}): Result = try {
        injectUnchecked(wasm, checkpoint, sharedGlobal)
    } catch (e: WasmLoadException) {
        throw e
    } catch (e: Exception) {
        throw WasmLoadException("燃料の計測コードを挿入できない: ${LoadFailureMessages.message(e)}", LoadFailureMessages.cause(e))
    } catch (e: StackOverflowError) {
        throw WasmLoadException("燃料の計測コードを挿入できない: 入れ子が深すぎる", e)
    }

    private fun injectUnchecked(wasm: ByteArray, checkpoint: () -> Unit, shared: Boolean): Result {
        val module = Parser.parse(wasm)
        checkpoint()
        val importSection = module.importSection()
        // 断る import は、画面の理由では「このコンピューターにない import」にする（#1333）
        fun refuseImport(imp: Import, message: String): Nothing =
            throw WasmLoadException(message, userReason = UserReasons.notAvailable("${imp.module()}.${imp.name()}"))
        for (i in 0 until importSection.importCount()) {
            val imp = importSection.getImport(i)
            if (imp is FunctionImport && imp.module() == WasmFuel.IMPORT_MODULE && imp.name() == WasmFuel.IMPORT_NAME) {
                refuseImport(imp, "${WasmFuel.IMPORT_MODULE}.${WasmFuel.IMPORT_NAME} は予約された import")
            }
            if (imp.module() == WasmFuel.IMPORT_MODULE && imp.name() == WasmFuel.IMPORT_GLOBAL) {
                refuseImport(imp, "${WasmFuel.IMPORT_MODULE}.${WasmFuel.IMPORT_GLOBAL} は予約された import")
            }
            if (imp.module() == WasmFuel.IMPORT_MODULE && imp.name() == WasmFuel.GC_ALLOC_NAME) {
                refuseImport(imp, "${WasmFuel.IMPORT_MODULE}.${WasmFuel.GC_ALLOC_NAME} は予約された import")
            }
        }
        val exportSection = module.exportSection()
        for (i in 0 until exportSection.exportCount()) {
            if (exportSection.getExport(i).name() == WasmFuel.EXPORT_GLOBAL) throw WasmLoadException("${WasmFuel.EXPORT_GLOBAL} は予約された export")
        }
        val importedGlobals = importSection.count(ExternalType.GLOBAL)
        if (importedGlobals > 0 && !shared) {
            val first = (0 until importSection.importCount()).map(importSection::getImport).first { it.importType() == ExternalType.GLOBAL }
            refuseImport(first, "グローバルの import には対応していない")
        }

        val sections = scanSections(wasm)
        val importedFuncs = importSection.count(ExternalType.FUNCTION)
        val definedGlobals = module.globalSection().globalCount()
        val newTypeIdx = module.typeSection().subTypeCount()
        val fuelFunc = importedFuncs
        // GC のオブジェクトを作る命令（と、オブジェクトを作る式の要素セグメントを使う命令）があれば、作る前に RAM に数える import を足す（#939）
        val gc = GcPlan(module, checkpoint)
        // 具体的な型と比べる命令の燃料（#1114）
        val compare = TypeComparePlan(module)
        val gcFunc = if (gc.needed) fuelFunc + 1 else -1
        val addedFuncs = if (gc.needed) 2L else 1L
        // 共有するなら、グローバルの import の最後に足す（定義済みのグローバルが1つずれる）。しないなら、定義済みの最後に足す
        val fuelGlobal = if (shared) importedGlobals else importedGlobals + definedGlobals
        val remap = { idx: Long -> if (idx >= fuelFunc) idx + addedFuncs else idx }
        val globalRemap = if (shared) { idx: Long -> if (idx >= importedGlobals) idx + 1 else idx } else { idx: Long -> idx }

        var checks = 0
        var charges = 0
        var maxUnchecked = 0L
        var sizesBefore = IntArray(0)
        var sizesAfter = IntArray(0)
        var chargeSites = emptyArray<IntArray>()
        var checkSites = emptyArray<IntArray>()
        val out = Sink()
        out.bytes(wasm, 0, 8)

        fun has(id: Int) = sections.any { it.id == id }
        fun emit(id: Int, body: Sink) {
            out.u8(id)
            out.leb(body.size().toLong())
            out.append(body)
        }

        // セクションの並び順を保ったまま、無いセクション（型・import・グローバル・export）は決まった位置に作る
        val order = listOf(SEC_TYPE, SEC_IMPORT, 3, SEC_TABLE, 5, SEC_TAG, SEC_GLOBAL, SEC_EXPORT, SEC_START, SEC_ELEMENT, 12, SEC_CODE, 11)
        val created = HashSet<Int>()
        fun insertMissingBefore(id: Int) {
            val pos = if (id == Int.MAX_VALUE) Int.MAX_VALUE else order.indexOf(id)
            for (missing in listOf(SEC_TYPE, SEC_IMPORT, SEC_GLOBAL, SEC_EXPORT)) {
                if (has(missing) || order.indexOf(missing) >= pos || !created.add(missing)) continue
                // 共有するなら、残りのグローバルは import するので、グローバルのセクションは作らない
                if (missing == SEC_GLOBAL && shared) continue
                val body = Sink()
                body.leb(if (missing == SEC_IMPORT) 1L + (if (gc.needed) 1 else 0) + (if (shared) 1 else 0) else 1L)
                when (missing) {
                    SEC_TYPE -> body.fuelType()
                    SEC_IMPORT -> {
                        body.fuelImport(newTypeIdx)
                        if (gc.needed) body.gcImport(newTypeIdx)
                        if (shared) body.fuelGlobalImport()
                    }
                    SEC_GLOBAL -> body.fuelGlobal()
                    SEC_EXPORT -> body.fuelExport(fuelGlobal)
                }
                emit(missing, body)
            }
        }

        for (s in sections) {
            if (s.id != SEC_CUSTOM) insertMissingBefore(s.id)
            val r = Reader(wasm, s.start, s.end)
            when (s.id) {
                SEC_CUSTOM -> {
                    // 名前のセクションは関数の番号がずれるので捨てる
                    if (Reader(wasm, s.start, s.end).name() != "name") emit(s.id, Sink().also { it.bytes(wasm, s.start, s.end - s.start) })
                }
                SEC_TYPE -> {
                    val n = r.leb()
                    val body = Sink()
                    body.leb(n + 1)
                    body.bytes(wasm, r.pos, s.end - r.pos)
                    body.fuelType()
                    emit(s.id, body)
                }
                SEC_IMPORT -> {
                    val n = r.leb()
                    val body = Sink()
                    body.leb(n + 1 + (if (gc.needed) 1 else 0) + (if (shared) 1 else 0))
                    body.bytes(wasm, r.pos, s.end - r.pos)
                    body.fuelImport(newTypeIdx)
                    if (gc.needed) body.gcImport(newTypeIdx)
                    if (shared) body.fuelGlobalImport()
                    emit(s.id, body)
                }
                SEC_GLOBAL -> {
                    val n = r.leb()
                    val body = Sink()
                    body.leb(if (shared) n else n + 1)
                    repeat(n.toInt()) {
                        r.copyValType(body)
                        body.u8(r.u8()) // mut
                        r.copyConstExpr(body, remap, globalRemap)
                    }
                    if (!shared) body.fuelGlobal()
                    emit(s.id, body)
                }
                SEC_DATA -> emit(s.id, if (shared) rewriteData(r, remap, globalRemap) else Sink().also { it.bytes(wasm, s.start, s.end - s.start) })
                SEC_EXPORT -> {
                    val n = r.leb()
                    val body = Sink()
                    body.leb(n + 1)
                    repeat(n.toInt()) {
                        val nameStart = r.pos
                        r.name()
                        body.bytes(wasm, nameStart, r.pos - nameStart)
                        val kind = r.u8()
                        body.u8(kind)
                        val idx = r.leb()
                        body.leb(
                            when (kind) {
                                0 -> remap(idx)
                                3 -> globalRemap(idx)
                                else -> idx
                            },
                        )
                    }
                    body.fuelExport(fuelGlobal)
                    emit(s.id, body)
                }
                SEC_START -> emit(s.id, Sink().also { it.leb(remap(r.leb())) })
                SEC_ELEMENT -> emit(s.id, rewriteElements(r, remap, globalRemap))
                SEC_TABLE -> {
                    val n = r.leb()
                    repeat(n.toInt()) {
                        if (wasm[r.pos].toInt() == 0x40) throw WasmLoadException("初期値の式を持つテーブルには対応していない")
                        r.skipTable()
                    }
                    emit(s.id, Sink().also { it.bytes(wasm, s.start, s.end - s.start) })
                }
                SEC_CODE -> {
                    val n = r.leb().toInt()
                    sizesBefore = IntArray(n)
                    sizesAfter = IntArray(n)
                    chargeSites = Array(n) { IntArray(0) }
                    checkSites = Array(n) { IntArray(0) }
                    val body = Sink()
                    body.leb(n.toLong())
                    for (i in 0 until n) {
                        val size = r.leb().toInt()
                        val bodyStart = r.pos
                        val bodyEnd = bodyStart + size
                        val fb = module.codeSection().getFunctionBody(i)
                        val params = module.functionSection().getFunctionType(i, module.typeSection()).params().size
                        val ctx = BodyContext(fuelFunc, fuelGlobal, remap, params + fb.localTypes().size, if (shared) globalRemap else null, gcFunc, gc, compare)
                        val fn = Sink()
                        val stats = rewriteBody(wasm, bodyStart, bodyEnd, fb.instructions(), ctx, fn)
                        checks += stats.checks
                        charges += stats.charges
                        maxUnchecked = maxOf(maxUnchecked, stats.maxUnchecked)
                        chargeSites[i] = stats.chargeSites
                        checkSites[i] = stats.checkSites
                        sizesBefore[i] = size
                        sizesAfter[i] = fn.size()
                        body.leb(fn.size().toLong())
                        body.append(fn)
                        r.pos = bodyEnd
                        checkpoint()
                    }
                    emit(s.id, body)
                }
                else -> emit(s.id, Sink().also { it.bytes(wasm, s.start, s.end - s.start) })
            }
        }
        insertMissingBefore(Int.MAX_VALUE)
        return Result(out.toByteArray(), checks, charges, maxUnchecked, sizesBefore, sizesAfter, fuelFunc, FuelSites(chargeSites, checks = checkSites), gcFunc)
    }

    private class BodyStats(val checks: Int, val charges: Int, val maxUnchecked: Long, val chargeSites: IntArray, val checkSites: IntArray)

    /** 分岐の出入りがあり、次の命令から新しいセグメントにする命令 */
    private val SEGMENT_END = setOf(
        OpCode.LOOP, OpCode.IF, OpCode.ELSE, OpCode.END,
        OpCode.BR, OpCode.BR_IF, OpCode.BR_TABLE, OpCode.RETURN, OpCode.UNREACHABLE,
        OpCode.THROW, OpCode.THROW_REF, OpCode.RETURN_CALL, OpCode.RETURN_CALL_INDIRECT, OpCode.RETURN_CALL_REF,
        OpCode.BR_ON_NULL, OpCode.BR_ON_NON_NULL, OpCode.BR_ON_CAST, OpCode.BR_ON_CAST_FAIL,
    )

    /** ほかの関数を呼ぶ命令（前に書き戻し、戻ったら読み直す） */
    private val CALLS = setOf(OpCode.CALL, OpCode.CALL_INDIRECT, OpCode.CALL_REF)

    /** 関数から抜ける命令（前に書き戻す） */
    private val EXITS = setOf(
        OpCode.RETURN, OpCode.RETURN_CALL, OpCode.RETURN_CALL_INDIRECT, OpCode.RETURN_CALL_REF,
        OpCode.THROW, OpCode.THROW_REF,
    )

    /**
     * 長さに比例する命令と、長さを燃料にする変換（正なら右シフト、負なら左シフトの量）。
     * どれもスタックの一番上が長さ（i32）で、命令の前に引く。Endive は memory64・table64 に対応していないので、i32 だけを扱う。
     * GC の配列の命令（#939）も、どれもスタックの一番上が長さ（`array.new*` は要素の数、`array.fill`・`array.copy`・`array.init_*` は書く要素の数）
     */
    private val BULK: Map<OpCode, Int> = mapOf(
        OpCode.MEMORY_COPY to FuelCosts.MEMORY_BYTES_SHIFT,
        OpCode.MEMORY_FILL to FuelCosts.MEMORY_BYTES_SHIFT,
        OpCode.MEMORY_INIT to FuelCosts.MEMORY_BYTES_SHIFT,
        OpCode.TABLE_COPY to FuelCosts.TABLE_ELEMENTS_SHIFT,
        OpCode.TABLE_FILL to FuelCosts.TABLE_ELEMENTS_SHIFT,
        OpCode.TABLE_INIT to FuelCosts.TABLE_ELEMENTS_SHIFT,
        // GC の配列（#939）。Endive は要素の数だけ回る
        OpCode.ARRAY_NEW to FuelCosts.ARRAY_ELEMENTS_SHIFT,
        OpCode.ARRAY_NEW_DEFAULT to FuelCosts.ARRAY_ELEMENTS_SHIFT,
        OpCode.ARRAY_NEW_DATA to FuelCosts.ARRAY_ELEMENTS_SHIFT,
        OpCode.ARRAY_FILL to FuelCosts.ARRAY_ELEMENTS_SHIFT,
        OpCode.ARRAY_COPY to FuelCosts.ARRAY_ELEMENTS_SHIFT,
        OpCode.ARRAY_INIT_DATA to FuelCosts.ARRAY_ELEMENTS_SHIFT,
        OpCode.ARRAY_NEW_ELEM to FuelCosts.ARRAY_ELEM_ITEMS_SHIFT,
        OpCode.ARRAY_INIT_ELEM to FuelCosts.ARRAY_ELEM_ITEMS_SHIFT,
    )

    /**
     * 大きさを増やす命令と、増えた分を燃料にする変換（[BULK] と同じ向き）。失敗すると -1 を返して何も増えないので、
     * 命令の前に大きさを控え、後で増えた分（失敗なら 0）だけを引く（#335）
     */
    private val GROW: Map<OpCode, Int> = mapOf(
        OpCode.MEMORY_GROW to -FuelCosts.MEMORY_GROW_PAGE_SHIFT,
        OpCode.TABLE_GROW to FuelCosts.TABLE_ELEMENTS_SHIFT,
    )

    private class BodyContext(
        val fuelFunc: Int,
        val global: Int,
        val remap: (Long) -> Long,
        /** 足すローカル変数の最初の番号（引数とローカル変数の後ろ） */
        val firstNewLocal: Int,
        /** グローバルの番号の付け替え（燃料を共有するとき。#263）。付け替えないなら `null` */
        val globalRemap: ((Long) -> Long)?,
        /** 足した [WasmFuel.GC_ALLOC_NAME] の import の関数の番号（#939）。足さなかったら -1 */
        val gcFunc: Int,
        /** GC のオブジェクトの見積もり（#939） */
        val gc: GcPlan,
        /** 具体的な型と比べる命令の燃料（#1114） */
        val compare: TypeComparePlan,
    ) {
        /** 残りをローカルに写すか（`try_table` を含まない関数） */
        var cached: Boolean = false

        /** 残りを写すローカル（i64）の番号 */
        var fuelLocal: Int = -1

        /** 長さを控えるローカル（i32）の番号 */
        var lengthLocal: Int = -1
    }

    private fun rewriteBody(
        wasm: ByteArray,
        bodyStart: Int,
        bodyEnd: Int,
        instructions: List<AnnotatedInstruction>,
        ctx: BodyContext,
        out: Sink,
    ): BodyStats {
        val first = instructions.first().address()
        // try_table を含む関数は、ローカルに写さずグローバルで数える（理由は ADR 0028）
        ctx.cached = instructions.none { it.opcode() == OpCode.TRY_TABLE }
        val hasBulk = instructions.any { it.opcode() in BULK || it.opcode() in GROW }
        var next = ctx.firstNewLocal
        if (ctx.cached) ctx.fuelLocal = next++
        if (hasBulk) ctx.lengthLocal = next

        // ローカル変数の宣言に (1, i64)・(1, i32) を足す
        val r = Reader(wasm, bodyStart, first)
        val groups = r.leb()
        val added = (if (ctx.cached) 1 else 0) + (if (hasBulk) 1 else 0)
        out.leb(groups + added)
        out.bytes(wasm, r.pos, first - r.pos)
        if (ctx.cached) {
            out.leb(1)
            out.u8(I64)
        }
        if (hasBulk) {
            out.leb(1)
            out.u8(I32)
        }

        val n = instructions.size
        val segStart = BooleanArray(n)
        segStart[0] = true
        for (i in 0 until n - 1) if (instructions[i].opcode() in SEGMENT_END) segStart[i + 1] = true

        var checks = 0
        var charges = 0
        var maxUnchecked = 0L
        var sinceCheck = 0L
        val chargeSites = IntArray(segStart.count { it })
        val checkSites = ArrayList<Int>()
        var depth = 0 // 開いているブロックの数（関数そのものは数えない）
        for (i in 0 until n) {
            val ins = instructions[i]
            val op = ins.opcode()
            if (ctx.cached && i == 0) out.loadLocal(ctx)
            if (segStart[i]) {
                var j = i
                var cost = 0L
                while (true) {
                    cost += FuelCosts.INSTRUCTION + ctx.gc.staticFuel(instructions[j]) + ctx.compare.staticFuel(instructions[j])
                    if (j == n - 1 || segStart[j + 1]) break
                    j++
                }
                chargeSites[charges] = out.charge(ctx, cost)
                charges++
                if (i == 0 || instructions[i - 1].opcode() == OpCode.LOOP) {
                    checkSites += out.check(ctx)
                    checks++
                    sinceCheck = 0
                }
                sinceCheck += cost
                maxUnchecked = maxOf(maxUnchecked, sinceCheck)
            }

            BULK[op]?.let { shift ->
                // 長さを控えてから、GC のオブジェクトの RAM（#939）→ 燃料 → 元の命令の順。RAM で断ったら燃料は引かない
                out.saveLength(ctx)
                ctx.gc.dynamicBytes(ins)?.let { (perElement, fixed) -> out.gcAllocDynamic(ctx, perElement, fixed) }
                out.chargeSaved(ctx, shift)
                // 要素セグメントの式が長いときは、要素 1 つごとに長い分を足して引く（Endive は要素ごとに式を全部評価し直す）
                ctx.gc.elementFuel(ins)?.let { extra -> out.chargeSavedTimes(ctx, extra) }
            }
            ctx.gc.staticBytes(ins)?.let { bytes -> out.gcAllocStatic(ctx, bytes) }
            if (op in GROW) out.saveSize(ctx, op, ins.operand(0))

            val leaves = when (op) {
                in CALLS, in EXITS -> true
                // 関数そのもののラベルへの分岐は、戻るのと同じ
                OpCode.BR, OpCode.BR_IF, OpCode.BR_ON_NULL, OpCode.BR_ON_NON_NULL -> ins.operand(0).toInt() == depth
                // br_on_cast 系は、オペランドの先頭がフラグで、ラベルは 2 番目
                OpCode.BR_ON_CAST, OpCode.BR_ON_CAST_FAIL -> ins.operand(1).toInt() == depth
                // オペランドの並びに個数も入るが、余分に書き戻すだけなので害はない
                OpCode.BR_TABLE -> ins.operands().any { it.toInt() == depth }
                OpCode.END -> i == n - 1
                else -> false
            }
            if (ctx.cached && leaves) out.storeLocal(ctx)

            val start = ins.address()
            val end = if (i + 1 < n) instructions[i + 1].address() else bodyEnd
            when (op) {
                OpCode.CALL, OpCode.RETURN_CALL, OpCode.REF_FUNC -> {
                    out.u8(op.opcode())
                    out.leb(ctx.remap(ins.operand(0)))
                }
                OpCode.GLOBAL_GET, OpCode.GLOBAL_SET -> {
                    val g = ctx.globalRemap
                    if (g == null) {
                        out.bytes(wasm, start, end - start)
                    } else {
                        out.u8(op.opcode())
                        out.leb(g(ins.operand(0)))
                    }
                }
                else -> out.bytes(wasm, start, end - start)
            }

            // 呼び出しから戻ったら読み直す（呼んだ先・ホストの関数が使った分がグローバルにある）
            if (ctx.cached && op in CALLS) out.loadLocal(ctx)
            GROW[op]?.let { shift -> out.chargeGrown(ctx, op, ins.operand(0), shift) }

            when (op) {
                OpCode.BLOCK, OpCode.LOOP, OpCode.IF, OpCode.TRY_TABLE -> depth++
                OpCode.END -> depth--
                else -> Unit
            }
        }
        return BodyStats(checks, charges, maxUnchecked, chargeSites, checkSites.toIntArray())
    }

    /** データセグメントの初期値の式（オフセット）の番号を付け替える（#263。燃料を共有するとき） */
    private fun rewriteData(r: Reader, remap: (Long) -> Long, globalRemap: (Long) -> Long): Sink {
        val body = Sink()
        val n = r.leb()
        body.leb(n)
        repeat(n.toInt()) {
            val flag = r.leb().toInt()
            body.leb(flag.toLong())
            when (flag) {
                0 -> r.copyConstExpr(body, remap, globalRemap)
                1 -> Unit
                2 -> {
                    body.leb(r.leb())
                    r.copyConstExpr(body, remap, globalRemap)
                }
                else -> throw WasmLoadException("データセグメントの形式 $flag には対応していない")
            }
            val len = r.leb()
            body.leb(len)
            if (len < 0 || r.pos + len > r.end) throw WasmLoadException("データセグメントが範囲を超える")
            body.bytes(r.buf, r.pos, len.toInt())
            r.pos += len.toInt()
        }
        return body
    }

    private fun rewriteElements(r: Reader, remap: (Long) -> Long, globalRemap: (Long) -> Long): Sink {
        val body = Sink()
        val n = r.leb()
        body.leb(n)
        repeat(n.toInt()) {
            val flag = r.leb().toInt()
            body.leb(flag.toLong())
            fun funcIdxVec() {
                val m = r.leb()
                body.leb(m)
                repeat(m.toInt()) { body.leb(remap(r.leb())) }
            }
            fun exprVec() {
                val m = r.leb()
                body.leb(m)
                repeat(m.toInt()) { r.copyConstExpr(body, remap, globalRemap) }
            }
            when (flag) {
                0 -> {
                    r.copyConstExpr(body, remap, globalRemap)
                    funcIdxVec()
                }
                1, 3 -> {
                    body.u8(r.u8())
                    funcIdxVec()
                }
                2 -> {
                    body.leb(r.leb())
                    r.copyConstExpr(body, remap, globalRemap)
                    body.u8(r.u8())
                    funcIdxVec()
                }
                4 -> {
                    r.copyConstExpr(body, remap, globalRemap)
                    exprVec()
                }
                5, 7 -> {
                    r.copyValType(body)
                    exprVec()
                }
                6 -> {
                    body.leb(r.leb())
                    r.copyConstExpr(body, remap, globalRemap)
                    r.copyValType(body)
                    exprVec()
                }
                else -> throw WasmLoadException("要素セグメントの形式 $flag には対応していない")
            }
        }
        return body
    }

    private const val SEC_CUSTOM = 0
    private const val SEC_TYPE = 1
    private const val SEC_IMPORT = 2
    private const val SEC_TABLE = 4
    private const val SEC_GLOBAL = 6
    private const val SEC_EXPORT = 7
    private const val SEC_START = 8
    private const val SEC_ELEMENT = 9
    private const val SEC_CODE = 10
    private const val SEC_DATA = 11
    private const val SEC_TAG = 13

    private class Section(val id: Int, val start: Int, val end: Int)

    private fun scanSections(wasm: ByteArray): List<Section> {
        val r = Reader(wasm, 8, wasm.size)
        val list = ArrayList<Section>()
        while (r.pos < wasm.size) {
            val id = r.u8()
            val size = r.leb().toInt()
            list += Section(id, r.pos, r.pos + size)
            r.pos += size
        }
        return list
    }

    // --- 挿入するコード ---

    private const val I32: Int = 0x7F
    private const val I64: Int = 0x7E

    /** 型 `(i64) -> (i64)` */
    private fun Sink.fuelType() {
        u8(0x60)
        leb(1)
        u8(I64)
        leb(1)
        u8(I64)
    }

    private fun Sink.fuelImport(typeIdx: Int) {
        name(WasmFuel.IMPORT_MODULE)
        name(WasmFuel.IMPORT_NAME)
        u8(0x00)
        leb(typeIdx.toLong())
    }

    /** `(global (mut i64) (i64.const 0))` */
    private fun Sink.fuelGlobal() {
        u8(I64)
        u8(0x01)
        u8(0x42)
        sleb(0)
        u8(0x0B)
    }

    /** `(import "kibi" "fuel_global" (global (mut i64)))`（#263。燃料を共有するとき） */
    private fun Sink.fuelGlobalImport() {
        name(WasmFuel.IMPORT_MODULE)
        name(WasmFuel.IMPORT_GLOBAL)
        u8(0x03)
        u8(I64)
        u8(0x01)
    }

    private fun Sink.fuelExport(globalIdx: Int) {

        name(WasmFuel.EXPORT_GLOBAL)
        u8(0x03)
        leb(globalIdx.toLong())
    }

    private fun Sink.get(ctx: BodyContext) {
        if (ctx.cached) {
            u8(0x20) // local.get
            leb(ctx.fuelLocal.toLong())
        } else {
            u8(0x23) // global.get
            leb(ctx.global.toLong())
        }
    }

    private fun Sink.set(ctx: BodyContext) {
        if (ctx.cached) {
            u8(0x21) // local.set
            leb(ctx.fuelLocal.toLong())
        } else {
            u8(0x24) // global.set
            leb(ctx.global.toLong())
        }
    }

    /** `local = global` */
    private fun Sink.loadLocal(ctx: BodyContext) {
        u8(0x23)
        leb(ctx.global.toLong())
        u8(0x21)
        leb(ctx.fuelLocal.toLong())
    }

    /** `global = local` */
    private fun Sink.storeLocal(ctx: BodyContext) {
        u8(0x20)
        leb(ctx.fuelLocal.toLong())
        u8(0x24)
        leb(ctx.global.toLong())
    }

    /** `fuel -= cost`。`i64.const` の位置を返す（[FuelSites.charges]） */
    private fun Sink.charge(ctx: BodyContext, cost: Long): Int {
        get(ctx)
        val at = size()
        u8(0x42) // i64.const
        sleb(cost)
        u8(0x7D) // i64.sub
        set(ctx)
        return at
    }

    /** スタックの一番上の長さ（i32。そのまま残す）を、長さのローカルに控える（[chargeSaved]・[gcAllocDynamic] が読む） */
    private fun Sink.saveLength(ctx: BodyContext) {
        u8(0x22) // local.tee
        leb(ctx.lengthLocal.toLong())
    }

    /**
     * 控えた長さ `len`（i32、符号なし）の GC のオブジェクトを、作る前に RAM に数える（#939）: `kibi.gc_alloc(u64(len) * perElement + fixed)`。
     * [perElement] は [GcPlan.MAX_PER_ELEMENT] 以下なので、i64 で桁あふれしない。数えられなければ、ホストがトラップで止める
     */
    private fun Sink.gcAllocDynamic(ctx: BodyContext, perElement: Long, fixed: Long) {
        u8(0x20) // local.get
        leb(ctx.lengthLocal.toLong())
        u8(0xAD) // i64.extend_i32_u
        u8(0x42)
        sleb(perElement)
        u8(0x7E) // i64.mul
        if (fixed != 0L) {
            u8(0x42)
            sleb(fixed)
            u8(0x7C) // i64.add
        }
        gcCall(ctx)
    }

    /** 大きさが命令だけで決まる GC のオブジェクト（[bytes] バイト）を、作る前に RAM に数える（#939） */
    private fun Sink.gcAllocStatic(ctx: BodyContext, bytes: Long) {
        u8(0x42)
        sleb(bytes)
        gcCall(ctx)
    }

    /** スタックの一番上のバイト数（i64）で `kibi.gc_alloc` を呼び、戻り値を捨てる。燃料の残りは読み書きしないホストの関数なので、書き戻さない */
    private fun Sink.gcCall(ctx: BodyContext) {
        check(ctx.gcFunc >= 0) { "GC の確保の import を足していない" }
        u8(0x10) // call
        leb(ctx.gcFunc.toLong())
        u8(0x1A) // drop
    }

    /** `(import "kibi" "gc_alloc" (func (type fuel)))`（#939） */
    private fun Sink.gcImport(typeIdx: Int) {
        name(WasmFuel.IMPORT_MODULE)
        name(WasmFuel.GC_ALLOC_NAME)
        u8(0x00)
        leb(typeIdx.toLong())
    }

    /** `memory.size`・`table.size` で、[op] が増やすメモリ・テーブル [index] の今の大きさを積む */
    private fun Sink.size(op: OpCode, index: Long) {
        if (op == OpCode.MEMORY_GROW) {
            u8(0x3F) // memory.size
        } else {
            u8(0xFC)
            leb(16) // table.size
        }
        leb(index)
    }

    /** `memory.grow`・`table.grow` の前: 今の大きさを控える（スタックはそのまま） */
    private fun Sink.saveSize(ctx: BodyContext, op: OpCode, index: Long) {
        size(op, index)
        u8(0x21) // local.set
        leb(ctx.lengthLocal.toLong())
    }

    /** `memory.grow`・`table.grow` の後: 増えた分（失敗なら 0）を [shift] で燃料にして引く（スタックの戻り値はそのまま） */
    private fun Sink.chargeGrown(ctx: BodyContext, op: OpCode, index: Long, shift: Int) {
        size(op, index)
        u8(0x20) // local.get
        leb(ctx.lengthLocal.toLong())
        u8(0x6B) // i32.sub
        u8(0x21) // local.set
        leb(ctx.lengthLocal.toLong())
        chargeSaved(ctx, shift)
    }

    /** 控えた長さ `len`（i32、符号なし）を [shift] で燃料にして引く: `fuel -= u64(len) >> shift`（負なら `<< -shift`） */
    private fun Sink.chargeSaved(ctx: BodyContext, shift: Int) {
        get(ctx)
        u8(0x20) // local.get
        leb(ctx.lengthLocal.toLong())
        u8(0xAD) // i64.extend_i32_u
        if (shift != 0) {
            u8(0x42)
            sleb(if (shift > 0) shift.toLong() else (-shift).toLong())
            u8(if (shift > 0) 0x88 else 0x86) // i64.shr_u / i64.shl
        }
        u8(0x7D) // i64.sub
        set(ctx)
    }

    /** 控えた長さ `len`（i32、符号なし）に [weight] を掛けて燃料にして引く: `fuel -= u64(len) * weight`（[weight] は 2^25 まで。i64 で桁あふれしない） */
    private fun Sink.chargeSavedTimes(ctx: BodyContext, weight: Long) {
        get(ctx)
        u8(0x20) // local.get
        leb(ctx.lengthLocal.toLong())
        u8(0xAD) // i64.extend_i32_u
        u8(0x42)
        sleb(weight)
        u8(0x7E) // i64.mul
        u8(0x7D) // i64.sub
        set(ctx)
    }

    /** `if (fuel < 0) fuel = kibi.fuel(fuel)`。`if` の位置を返す（[FuelSites.checks]。#338） */
    private fun Sink.check(ctx: BodyContext): Int {
        get(ctx)
        u8(0x42)
        sleb(0)
        u8(0x53) // i64.lt_s
        val at = size()
        u8(0x04) // if (空のブロック型)
        u8(0x40)
        get(ctx)
        u8(0x10) // call
        leb(ctx.fuelFunc.toLong())
        set(ctx)
        u8(0x0B) // end
        return at
    }

    // --- バイト列の読み書き ---

    internal class Sink : ByteArrayOutputStream() {
        fun u8(b: Int) = write(b and 0xFF)

        fun bytes(src: ByteArray, off: Int, len: Int) = write(src, off, len)

        fun append(other: Sink) = other.writeTo(this)

        fun leb(value: Long) {
            var v = value
            while (true) {
                val b = (v and 0x7F).toInt()
                v = v ushr 7
                if (v == 0L) {
                    u8(b)
                    return
                }
                u8(b or 0x80)
            }
        }

        fun sleb(value: Long) {
            var v = value
            while (true) {
                val b = (v and 0x7F).toInt()
                v = v shr 7
                val done = (v == 0L && b and 0x40 == 0) || (v == -1L && b and 0x40 != 0)
                if (done) {
                    u8(b)
                    return
                }
                u8(b or 0x80)
            }
        }

        fun name(s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            leb(b.size.toLong())
            write(b)
        }
    }

    /** テストが定数式の写しを直接呼ぶので internal（#851） */
    internal class Reader(val buf: ByteArray, var pos: Int, val end: Int) {
        fun u8(): Int {
            if (pos >= end) throw WasmLoadException("セクションの終わりを超えて読んだ")
            return buf[pos++].toInt() and 0xFF
        }

        fun leb(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val b = u8()
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
                if (shift > 63) throw WasmLoadException("LEB128 が長すぎる")
            }
        }

        fun skipLeb() {
            while (u8() and 0x80 != 0) Unit
        }

        fun name(): String {
            val len = leb().toInt()
            if (len < 0 || pos + len > end) throw WasmLoadException("名前が範囲を超える")
            val s = String(buf, pos, len, Charsets.UTF_8)
            pos += len
            return s
        }

        /** 値の型（参照型のヒープ型を含む）をそのまま写す */
        fun copyValType(out: Sink) {
            val start = pos
            val t = u8()
            if (t == 0x63 || t == 0x64) skipLeb()
            out.bytes(buf, start, pos - start)
        }

        fun skipTable() {
            val t = u8()
            if (t == 0x63 || t == 0x64) skipLeb()
            val flags = u8()
            skipLeb()
            if (flags and 1 != 0) skipLeb()
        }

        /**
         * 定数式を写す。`ref.func`（[remap]）と `global.get`（[globalRemap]）の番号を付け替える。
         *
         * 「定数式に使えない」で断る分岐は、正しくない WASM として断る（原因なしの [WasmLoadException]。#851）。[inject] は最初に
         * Endive の `Parser.parse`（検証あり）を通すが、Endive 1.2.0 の検証は、グローバルの初期値と能動な要素セグメント（flag 0・2・4・6）の
         * 定数式しか確かめない。パッシブ・宣言の要素セグメント（flag 5・7）の初期値は検証されずにここへ届くので、この分岐は届く経路がある
         * （`drop` などの命令で断る。型が合わないだけの `v128.const` は、命令としては定数式なので写す。型の合わないものは、挿入の後の読み込みで
         * `EndiveRuntime.parseModule` が断る。#893。命令が取る値の型も、挿入の後の読み込みで断る。#942）
         */
        fun copyConstExpr(out: Sink, remap: (Long) -> Long, globalRemap: (Long) -> Long) {
            while (true) {
                val start = pos
                when (val op = u8()) {
                    0x0B -> {
                        out.u8(op)
                        return
                    }
                    0x41, 0x42 -> {
                        skipLeb()
                        out.bytes(buf, start, pos - start)
                    }
                    0x23 -> { // global.get
                        out.u8(op)
                        out.leb(globalRemap(leb()))
                    }
                    0x43 -> {
                        pos += 4
                        out.bytes(buf, start, pos - start)
                    }
                    0x44 -> {
                        pos += 8
                        out.bytes(buf, start, pos - start)
                    }
                    0xD0 -> { // ref.null
                        skipLeb()
                        out.bytes(buf, start, pos - start)
                    }
                    0xD2 -> { // ref.func
                        out.u8(op)
                        out.leb(remap(leb()))
                    }
                    0x6A, 0x6B, 0x6C, 0x7C, 0x7D, 0x7E -> out.u8(op) // 拡張定数式
                    0xFD -> { // v128.const（#851）
                        val sub = leb()
                        if (sub != 12L) throw WasmLoadException("定数式の命令 0xFD %d は定数式に使えない".format(sub))
                        if (end - pos < 16) throw WasmLoadException("セクションの終わりを超えて読んだ")
                        pos += 16
                        out.bytes(buf, start, pos - start)
                    }
                    0xFB -> { // GC の提案の定数式の命令（#851）
                        when (val sub = leb()) {
                            0L, 1L, 6L, 7L -> skipLeb() // struct.new・struct.new_default・array.new・array.new_default（型の番号）
                            8L -> { // array.new_fixed（型の番号と数）
                                skipLeb()
                                skipLeb()
                            }
                            0x1AL, 0x1BL, 0x1CL -> Unit // any.convert_extern・extern.convert_any・ref.i31
                            else -> throw WasmLoadException("定数式の命令 0xFB %d は定数式に使えない".format(sub))
                        }
                        out.bytes(buf, start, pos - start)
                    }
                    else -> throw WasmLoadException("定数式の命令 0x%02X は定数式に使えない".format(op))
                }
            }
        }
    }
}
