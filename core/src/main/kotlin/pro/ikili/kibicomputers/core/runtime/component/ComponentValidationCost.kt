package pro.ikili.kibicomputers.core.runtime.component

import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import java.util.IdentityHashMap

/**
 * wasm-tools の検証にかかる時間の見積もり（#262）。検証は、見張り（`ValidationWatchdog`）が時間の上限（`LoadDeadline`）で
 * 割り込んで止める（#666）が、それでも1件でコンパイル用のスレッドを上限の時間まで占有できる。わかっている、時間が膨らむ形は、
 * 始める前に見積もりで、すぐ決定的に断る（見張りの前の、最初の防御）。
 *
 * 検証が、入力の大きさに対して大きく膨らむ形のうち、確かめて分かっているのは次の1つ:
 * 型の確認（渡す値の型が、受ける側の型の部分型か）を、同じ大きな型について何度もさせる。型の確認は、型を展開した
 * 大きさ（record のフィールド、関数の引数、インスタンス型の export を、参照している型の中までたどった数）に比例する。
 * 確認の回数は宣言の数で決まり、型の大きさは参照で掛け合わせられるので、宣言の数の上限（[ComponentLimits]）では
 * 抑えられない（例: export が 2,000 個のインスタンス型を受ける引数 100 個 × インスタンス化 100 回の 98 KB で CPU 約 22 秒、
 * フィールド 4,000 個の record を `(type (eq ..))` で受ける引数 100 個 × 100 回で約 13 秒）。そこで、ここで別に抑える。
 *
 * 見積もりは、型の確認ごとの、確かめる型の大きさの合計と、インスタンス化ごとの型の写し直しの大きさの合計と、
 * 覚えない型のたどり（自由変数と名前の確かめ）の大きさの合計（#955。[Info.scan]）と、インスタンスの export ごとの resource のパスの写し（#964）。
 *
 * - 型の確認: コンポーネントのインスタンス化の引数（種類を問わない）と、型を付けた export（`(export "x" (func $f) (func (type $t)))`）。
 *   インスタンス化の引数は、渡すものの型の大きさを足す（受ける側の型に合うなら、確認はその大きさまでで終わる）。
 *   型を付けた export は、渡すもの（export するもの）と付けた型の両方の大きさを足す。コンポーネント型の部分型は import が反変で、
 *   wasmparser の `component_type` は、渡す側の import が空でも受ける側（付けた型）の import を全部写して集めるので、確認の手間は
 *   付けた型の大きさにも比例する（コンポーネント型がインスタンス型の export や `(type (eq ..))` の中にあっても同じなので、種類で
 *   分けない。#963）。インスタンス化の引数の受ける側の import は、インスタンス化ごとの写し直し（受ける側のコンポーネントの import の
 *   型を宣言ごとに数える）が覆うので、確認には足さない（足すと wac で合成した形の見積もりがほぼ倍になる）。渡す側がコンポーネント
 *   （型）なら、その import・export のインスタンス型の explicit な resource の表の写しは数える（下の「写し直しでの resource のパスの写し」。#1075）。
 *   wasmparser は型の確認を覚えない（同じ型の対でも、引数ごと・インスタンス化ごとに確かめ直す）ので、回数で掛ける。
 *   確かめる型がコンポーネント（型）を入れ子に持つと、wasmparser は入れ子の段ごとに、その下の部分木を新しい `Remapping` で
 *   写し直してたどり直す（`component_type`・`open_instance_type`）ので、段ごとの部分木の大きさの和（[Info.nested]）も足す（#1023。
 *   型を付けた export は両方の側、インスタンス化の引数は渡す側と、受ける側のコンポーネントの import の型の分。[Estimate.nestedCost]）
 * - 型の大きさ: wasmparser の `TypeInfo`（展開した大きさ）にならって、参照している型の大きさを足して数える。
 *   確かめる型の大きさには、100 万で止めない展開した大きさ（[Info.remapBound]）を使う。`MAX_WASM_TYPE_SIZE` = 100 万を超える型は
 *   wasmparser が型を定義したときに断るが、enum・flags の名前の数は wasmparser の型の大きさに入らず、型の確認は名前を1つずつ比べる
 *   （確認は覚えない）ので、名前の多い型を何段か入れ子にすると、wasmparser が断らないまま確認の手間が 100 万を超える
 *   （名前 6,000 個の enum を 300 個ずつ 2 段の tuple にして、record で受ける型を1回インスタンス化する 71 KB で CPU 約 27 秒。#935 のレビュー）。
 *   型の大きさの最大（[Estimate.maxTypeWeight]）は、今までどおり 100 万で止める。添字空間をなぞって参照を引き、
 *   引けないもの（入れ子のコンポーネントのインスタンスの export など）は、それまでに見た型の大きさの最大とする
 *   （参照できる型は、バイナリの中でそれより前に定義されているので、実際より小さくならない）。
 *   インスタンス化で作ったインスタンスの型は、そのコンポーネントの export だけ（import は引数で置き換わる。#751）。
 *   export し直したもの・alias で引いたもの・import したもの（コンポーネント型）のコンポーネントも同じ
 *   （export だけの型を引けないときは、import も含めたコンポーネントの型にする。大きい側）。
 *   型を付けた export は、wasmparser にならって、付けた型（渡した実物ではなく）を、その export の型とする
 * - 写し直し: wasmparser はインスタンス化のたびに、そのコンポーネントの import と export の型を写し直す（resource の置き換え。
 *   import は、引数ごとに受ける側の import の型を写し直すのにも使う）。
 *   写し直しは1回のインスタンス化の中で型ごとに覚える（`Remapping` の `types`）ので、展開した大きさではなく、
 *   import・export からたどれる、違う型の宣言の大きさ（[Info.local]）の合計で数える（#751）。wasmparser が型を新しく作り直す
 *   ところ（import・export したインスタンス・コンポーネント・型（`(type (eq ..))` を含む。型宣言の中のものも）、
 *   インスタンス化、インスタンスの export の alias）は、同じ宣言から来ても別の型として数える（[Info.content]。
 *   重なりを除かないので、実際より小さくならない）。展開した大きさ（[Info.remapBound]）は超えない。
 *   この展開した大きさは 100 万で止めない。enum・flags の名前の数は wasmparser の型の大きさに入らない（見積もりは
 *   1 + 名前の数で数える）ので、wasmparser が断らないまま、写し直す手間は 100 万を超えられる（名前 6,000 個の enum を
 *   6,000 回 eq で export する 100 KB の型で CPU 約 7 秒。#935 のレビュー）
 *   resource を定義するインスタンス型・コンポーネント型は、import・export の宣言のたびにも（インスタンス化とは別に）その型の
 *   export を新しい `Remapping` で全部写し直す（`prepare_instance_import`・`prepare_instance_export`）ので、宣言ごとに 1 回数える
 *
 * - 型のたどり（#955）: wasmparser は、次の 3 か所で、型を覚えずに（同じ宣言を共有していても、展開した大きさの分）たどる。
 *   どれも、インスタンス化も型の確認もないまま、宣言を共有して膨らむ型（`(tuple $t(k-1) $t(k-1))` を 17 段。展開すると
 *   約 52 万、宣言は 18 個）で検証を秒単位にできた（入れ子のコンポーネントごとに、その tuple を引数に持つ関数を import する
 *   120 個・6 KB で CPU 3.9 秒、入れ子のコンポーネントから `alias outer` で 480 回引く 2 KB で 2.8 秒。#935 のレビュー）。
 *   - コンポーネントの境界をまたぐ型の `alias outer`（`alias_type`）は、引いた型の自由変数（resource）をたどる
 *     （`free_variables_any_type_id`）。境界をまたぐのは、count 段外側の 1 つ内側がコンポーネントのとき（[Walker.aliasScan]）
 *   - コンポーネントとコンポーネント型の import・export は、宣言ごとに名前の確かめ（`validate_and_register_named_types`）と、
 *     終わりの自由変数のたどり（`finish`）で 2 回たどる（インスタンス型の中の export はどちらもしない。[Walker.externScan]）
 *   - canon は、型を覚えずにたどる（[Walker.canonScan]。canon の宣言ごとに、関数・値の型のたどる大きさを上限として数える）。
 *     lift・lower は core の関数の型を作るとき（`push_wasm_types`）に、variant・option・result の型のある case を case ごとに
 *     覚えずにたどる（型のある case を共有して入れ子にした variant は、flat の数がほとんど増えないまま展開した大きさの分。
 *     `realloc`・`memory` の指定によらない）。`realloc` がなければ、さらに ptr を含むか（`contains_ptr`）を、lift は引数で、
 *     lower は結果で、tuple・record・variant を `any` でたどって確かめる（中が全部 u32 でも打ち切られない）。
 *     `task.return`（結果の型。`memory` がなければ `contains_ptr` も）、`stream.read`・`future.read`（`realloc` がなければ要素の型）、
 *     `stream.write`・`future.write`（`memory` がなければ。確かめていない、大きい側）も数える
 *
 *   たどる大きさ [Info.scan] は展開した大きさだが、enum・flags の名前を数えない（wasmparser のたどりも名前を見ない）。
 *   variant は全 case を回るので、型を持たない case も 1 と数える（型の大きさ（`TypeInfo`）には入らないので、100 万の上限は抑えない）。
 *   インスタンス型・インスタンスは export だけ、コンポーネント型・コンポーネントは import と export をたどる。
 *   1 ノードの手間は、見積もりの単位（写し直し・型の確認）よりずっと小さいので、[SCAN_NODES_PER_UNIT] ノードを 1 と数える
 *   （切り上げ。ADR 0262 の「検証の時間の見積もり」の測定）
 *
 * - resource のパスの写し（#964。[Estimate.explicitCost]）: wasmparser は、インスタンスを export するたびに（export の並び
 *   （[InstanceExpr.FromExports]）の `instantiate_component_exports`、コンポーネントの export と型宣言の中のインスタンスの export の
 *   `prepare_instance_export`）、そのインスタンスの型の explicit な resource（`explicit_resources`）を 1 件ずつ、パスを 1 つ長くして写す。
 *   型の確認もインスタンス化もないので、resource を多く export するインスタンスを並びで何度も export する形は、前は見積もりが
 *   ほぼ 0 のまま検証が時間の上限に届いた（`(sub resource)` 2,000 個のインスタンスを 499 回 export する並び 40 個・174 KB。#935 のレビュー）。
 *   1 件を見積もりの 1（約 0.5 µs）と数え、パスの要素の写しは型のたどりのノードとして数える。インスタンスが持つ件数 [Info.explicit] は、
 *   export する resource の型と、export するインスタンスの件数の合計。wasmparser の表は resource の id を鍵にするので、同じ resource の
 *   集まり（[Info.explicitKey]）のインスタンスは 1 回だけ足す（並びを並びで何度も export しても掛け算にしない）。
 *   resource を新しく作るところ（resource を定義する型の宣言、インスタンス化）と、インスタンスの export の alias は、別の集まりとする（大きい側）
 * - 写し直しでの resource のパスの写し（#964。[Info.explicitSelf]。数は [Estimate.remapCost] に入る）: wasmparser の `remap_component_instance_type_id`
 *   （`prepare_instance_import`・`prepare_instance_export`・インスタンス化の `remap_component_entity` から呼ばれる）は、写し直しのたびに、
 *   たどれるインスタンス型を 1 つずつ、explicit な resource の表（全件とパスの Vec）を丸ごと写して作り直す。export が 1 つで explicit な
 *   resource が n 件のインスタンス型を d 段つないだ型を、resource を定義する型の宣言（[Info.defines]）が受けると、宣言 1 回で d × n 件を写す
 *   （n = 2,000・d = 64 の型を持つ import を 300 個並べた 70 KB で、見積もり約 195 万のまま検証が CPU 14.7 秒）。写し直しの大きさ（[Info.local]）の
 *   たどりと同じ道で、たどれるインスタンス型（インスタンス）の [Info.explicitSelf] を足して数える（上限は [Info.explicitBound]。
 *   [Info.remapBound] では抑えない。重なりは同じ写し直しの中で 1 回だけ。インスタンス化でできるインスタンスの型も同じ）。
 *   resource を定義しない型の宣言は、写し直しもこの分も数えない。型を付けたコンポーネントの export
 *   （`(export "x" (component $c) (component (type $ct)))`）の部分型の確認も、確かめるたびに両方のコンポーネント型の
 *   import・export のインスタンス型を同じく写し直す（`SubtypeCx::component_type` → `open_instance_type`）ので、
 *   渡す側と付けた型の両方の表の件数を数える（[Walker.remapExplicit]。resource を定義しない型でも数える）。
 *   コンポーネント型を export に持つインスタンス型を付けた export（`component_instance_type`）や、`(type (eq ..))` で付けた
 *   export（`component_any_type_id`）も同じ確認に入るので、範囲は型の確認（[Walker.checkAscribed]）と同じにして種類で分けない
 *   （中にコンポーネント型を持たない型も数える。大きい側。#1032）。付けた型が export を複数持つインスタンス型のときは、export ごとに
 *   渡す側の export を写し直すので、名前ごとの分も足す（[Walker.remapPerExport]。渡す側が同じコンポーネントを複数の名前で export した並びも数える。
 *   入れ子のインスタンスの中も、段ごとに同じく数える（深さでは打ち切らない）。名前を見る手数も [Walker.spend] で数え、見積もりが上限を
 *   超えたら見ない。名前が 2 つ以上合う段は、渡す側の写し直しの大きさをたどり直すので、手数が見積もりの値より多くなりうる。#1077 のレビュー）。
 *   インスタンス化の引数の確認も、引数がコンポーネント・コンポーネント型なら同じく渡す側の表を写し直すので、引数ごとに渡す側の表の件数を
 *   足す（[Walker.remapArgExplicit]。#1075）。インスタンスの引数は、中のコンポーネント（型）の段の表を [Info.nested] がもう数えているので足さない
 *
 * 引けない型を最大とするので、実際より大きい側にずれる。
 * #666 で探した形（core のインスタンス化の引数、resource と canon）は、入力の大きさに比例するだけだった（ADR 0262）。
 * ただし canon は、型を共有して膨らむ型をたどる（lift・lower・`task.return`・stream・future の read・write）ので、上の 3 つ目として数える。
 * 型の確認（型を付けた export とインスタンス化の引数）も、コンポーネント型を入れ子にした形では、wasmparser が段ごとに下の
 * 部分木を写し直してたどり直す（`component_type`・`open_instance_type`）ので、手間が「段数 × 葉の大きさ」になる。
 * 付けた型の大きさを 1 回しか数えていなかったときは、見積もりが上限未満のまま検証が時間の上限に届いた（export 2,000 個の型を
 * 16 段包んで 240 回 export する形・約 33 KB。#963 のレビュー）ので、型の確認の 2 つ目の項（[Info.nested]）として数える（#1023）。
 * 見積もりにない形は、見張りが時間の上限で止める。
 *
 * 見積もりそのものの手間も抑える。写し直しの大きさをたどる手数（積んだ参照の数）を数え、見積もりの上限の [WORK_FACTOR] 倍を
 * 超えたら、たどるのをやめて断る（[Walker.flatOf]。同じ宣言の連なりを参照する、写して作った型が多い形は、
 * 型ごとにたどり直すので、見積もりを抑えないと入力の大きさの 2 乗の手間になる。N=C=49,000 の 1.29 MB で 270 秒。#935 のレビュー）。
 * 見積もりは見張りの外（`LoadDeadline` なし）で動くので、手数で決定的に止める。
 * `alias outer` の count は、入れ子の深さと比べずに読んだ値なので、添字空間を外にたどるのは入れ子の深さまでにする（[Scope.outer]）。
 */
internal object ComponentValidationCost {
    /** 型の大きさの上限。wasmparser は、これ（`MAX_WASM_TYPE_SIZE`）を超える型を、型を定義したときに断る */
    private const val MAX_TYPE_SIZE = 1_000_000L

    /** 写し直しの大きさをたどる入れ子の深さの上限。超えたら展開した大きさで数える（大きい側） */
    private const val MAX_FLAT_DEPTH = 64

    private const val SATURATED = Long.MAX_VALUE / 2

    /**
     * 写し直しの大きさをたどる手数の上限は、見積もりの上限のこの倍。手数は参照を 1 本ずつ積む数で、積むのは足した宣言の
     * 大きさ（[Info.local]）の中の参照だけなので、ふつうは見積もりの写し直しの分に収まる。入れ子の写して作った型が、
     * たどりの上限（展開した大きさ）をまたぐときだけ、その中をたどった分が見積もりに入りきらないので、余裕を持たせる
     */
    private const val WORK_FACTOR = 4L

    /**
     * 型のたどり（[Info.scan]）の、見積もりの 1 にあたるノードの数（#955）。wasmparser の自由変数・名前のたどりは 1 ノードが
     * 見積もりの単位（写し直し・型の確認）の十数分の 1 ほどの手間なので、この数のノードを 1 とする（ADR 0262 の測定）
     */
    private const val SCAN_NODES_PER_UNIT = 16L

    /**
     * 見積もり。[checkCount] は型の確認の回数、[maxTypeWeight] は型の大きさの最大、[cost] は見積もりの値（確かめる型の大きさと、
     * 写し直しの大きさと、型のたどりと、resource のパスの写しの合計）、[remapCost] はそのうちの写し直しの分、[scanCost] は
     * 型のたどりの分（#955）、[explicitCost] は resource のパスの写しの件数（#964。パスの要素の写しは [scanCost] に入る）。
     * [nestedCost] は、型の確認のうち、入れ子のコンポーネント（型）の段ごとの写し直しの分（#1023。[remapCost] には入れない。
     * 型の確認の分（[cost] から [remapCost]・[scanCost]・[explicitCost] を引いた残り）に入る）。
     * [work] は、写し直しの大きさをたどった手数（積んだ参照の数。見積もりそのものの手間）。[check] は、これが見積もりの上限の
     * [WORK_FACTOR] 倍を超えたら、[cost] によらず手数で断る（そのときの [cost] は途中までの値）
     */
    class Estimate(
        val checkCount: Long,
        val maxTypeWeight: Long,
        val cost: Long,
        val remapCost: Long,
        val work: Long,
        val scanCost: Long,
        val explicitCost: Long,
        val nestedCost: Long,
    )

    private fun maxWorkOf(budget: Long): Long = if (budget > SATURATED / WORK_FACTOR) SATURATED else budget * WORK_FACTOR

    /** [root]（入れ子を含む）の見積もり */
    fun estimate(root: ParsedComponent): Estimate = estimate(root, SATURATED)

    /** [budget] を超えたら、写し直しの大きさをたどるのをやめる（見積もりは [budget] を超えたままになる） */
    fun estimate(root: ParsedComponent, budget: Long): Estimate {
        val walker = Walker(budget, maxWorkOf(budget))
        walker.component(root, null)
        return Estimate(
            walker.checks, walker.maxSize, walker.cost, walker.remapCost, walker.work, walker.scanCost, walker.explicitCost,
            walker.nestedCost,
        )
    }

    /** 見積もりが [limits] の上限を超えていたら [WasmLoadException] */
    @Throws(WasmLoadException::class)
    fun check(root: ParsedComponent, limits: ComponentLimits) {
        val e = estimate(root, limits.maxValidationCost)
        val maxWork = maxWorkOf(limits.maxValidationCost)
        if (e.work > maxWork) {
            // 手数で止めたときは、見積もりの値は途中までのもの（上限を超えたかは分からない）なので、数字は手数を出す
            throw WasmLoadException(
                "コンポーネントの検証が重すぎる見込み（見積もりのために型をたどる手数が上限 $maxWork を超えた。" +
                    "見積もりの上限 ${limits.maxValidationCost}）",
            )
        }
        if (e.cost > limits.maxValidationCost) {
            throw WasmLoadException(
                "コンポーネントの検証が重すぎる見込み（型の確認 ${e.checkCount} 回、確かめる型の大きさと写し直しと型のたどりの合計 " +
                    "${e.cost}（型の大きさの最大 ${e.maxTypeWeight}、写し直し ${e.remapCost}、型のたどり ${e.scanCost}、" +
                    "resource のパスの写し ${e.explicitCost}、入れ子のコンポーネントの段ごとの写し直し ${e.nestedCost}）。" +
                    "上限 ${limits.maxValidationCost}）",
            )
        }
    }

    /**
     * 型（またはインスタンス・コンポーネント）の情報。[size] は展開した大きさ（コンポーネントは import も含む）。
     * インスタンス型・コンポーネント型と、インスタンス・コンポーネントは、export の名前ごとの情報 [exports] も持つ（alias で引くため）。
     *
     * 写し直しの大きさのために、宣言そのものの大きさ [local]（参照を 1 と数えたもの）と、参照している型 [refs]
     * （コンポーネントとインスタンス型・コンポーネント型は import と export の両方）を持つ。
     * [content] があるものは、wasmparser が [content] を写して新しく作る型（import・インスタンス化など）。
     * 同じ [content] から作ったものどうしでも、重なりを除かない
     */
    private class Info(
        val size: Long,
        val exports: Map<String, Info>? = null,
        val local: Long = size,
        val refs: List<Info> = emptyList(),
        val content: Info? = null,
        /**
         * 写し直しの大きさの上限（展開した大きさ。コンポーネントは import と export の両方）。[size] と違い、100 万で止めない
         * （enum・flags の名前の数は wasmparser の型の大きさに入らないので、wasmparser が断らないまま 100 万を超えられる。#935 のレビュー）
         */
        val remapBound: Long = size,
        /** コンポーネントだけ: インスタンス化でできるインスタンスの型（export だけ。import は引数で置き換わる） */
        val instanceView: Info? = null,
        /** resource を定義する宣言を含むか（`(sub resource)` を export・import するインスタンス型・コンポーネント型など） */
        val res: Boolean = false,
        /**
         * wasmparser が覚えずにたどる大きさ（#955）。展開した大きさだが、enum・flags の名前は数えない。インスタンス型・インスタンスは
         * export だけ、コンポーネント型・コンポーネントは import と export の合計。100 万で止めない
         */
        val scan: Long = 1,
        /**
         * インスタンス（インスタンス型）として export したときに、wasmparser が写す explicit な resource の数の上限
         * （`explicit_resources`。#964）。export する resource の型と、export するインスタンスの [explicit] の合計
         * （同じ [explicitKey] のものは 1 回だけ）。コンポーネント・コンポーネント型は、インスタンス化でできるインスタンスの分
         */
        val explicit: Long = 0,
        /** [explicit] のパスの長さの最大（#964） */
        val explicitDepth: Long = 0,
        /** resource の型か（`(sub resource)`・`(resource ..)` と、それを `eq`・alias・export で引いたもの。#964） */
        val isResource: Boolean = false,
        /**
         * [explicit] の resource の集まりの同一性（#964）。`null` なら [content]（なければ自分）。wasmparser が resource を
         * 新しく作るところ（resource を定義する型の import・export の宣言、インスタンス化）と、引き方で同じと言い切れないところ
         * （インスタンスの export の alias）は、新しいものにする（重なりを除かない。大きい側）
         */
        val resourceKey: Any? = null,
        /**
         * resource を新しく定義するか（`(sub resource)` を import・export する型、それを含む型。#964）。[res] と違い、resource の型を
         * `eq`・alias で引いただけのものは入らない。wasmparser が宣言のたびに写し直す（[declared]）のはこちらの型
         */
        val defines: Boolean = false,
        /**
         * インスタンス型（インスタンス）として写されるときの、explicit な resource の表の大きさ（#964）。wasmparser の
         * `remap_component_instance_type_id` は、たどれるインスタンス型を 1 つずつ、表を丸ごと写して作り直す。コンポーネントは入らない
         * （インスタンス化でできるインスタンスの型は、その export だけの型 [instanceView]）
         */
        val explicitSelf: Long = 0,
        /** [explicitSelf] を、参照している型の分まで、重なりを除かずに足した上限（写し直しの [remapBound] にあたる。#964） */
        val explicitBound: Long = sumBound(explicitSelf, refs),
        /**
         * コンポーネント・コンポーネント型か（それを写したもの、`(type (eq ..))` で引いたものも。#1023）。wasmparser の型の確認は、
         * この種類の段でだけ、下の部分木を新しい `Remapping` で写し直す（[nested]）。インスタンス化でできるインスタンスは入らない
         */
        val component: Boolean = false,
        /**
         * 型の確認で、この型の下の段のコンポーネント（型）を確かめ直すたびの写し直しの大きさの上限（#1023）。参照している型のうち、
         * [component] のものは、その展開した大きさ（[remapBound]）と explicit な resource の表（[explicitBound]）とその [nested]、
         * そうでないものはその [nested] の合計（[nestedOf]）。この型そのものの段の分は入らない（呼ぶ側が [remapBound] で数える）
         */
        val nested: Long = nestedOf(refs),
        /** コンポーネント・コンポーネント型だけ: import の型の [nested] の合計（インスタンス化の引数の受ける側。#1023） */
        val importNested: Long = 0,
    ) {
        /** [explicit] の重なりを除く鍵 */
        val explicitKey: Any get() = resourceKey ?: content ?: this

        /** 写し直しの大きさ（まだなら -1） */
        var flat = -1L

        /** [flat] と同時に決まる、explicit な resource の表を写す件数（#964） */
        var flatExplicit = 0L
    }

    /** [Info.nested] の既定の値（[refs] の分の合計。飽和させる） */
    private fun nestedOf(refs: List<Info>): Long {
        var n = 0L
        for (r in refs) n = minOf(n + nestedStep(r), SATURATED)
        return n
    }

    /** 参照している型 [r] が、確かめる型の [Info.nested] に足す分 */
    private fun nestedStep(r: Info): Long =
        if (r.component) minOf(minOf(r.remapBound + r.explicitBound, SATURATED) + r.nested, SATURATED) else r.nested

    private fun sumBound(self: Long, refs: List<Info>): Long {
        var n = self
        for (r in refs) n = minOf(n + r.explicitBound, SATURATED)
        return n
    }

    /**
     * インスタンス・インスタンス型の export の、explicit な resource の数とパスの長さを積む（#964）。同じ鍵
     * （[Info.explicitKey]）のインスタンスは 1 回だけ足す（wasmparser の `explicit_resources` は resource の id を鍵にした表なので、
     * 同じ resource を何度入れても増えない。除かないと、並びを並びで何度も export する形で掛け算になり、断る側に大きく外れる）
     */
    private class ExplicitAcc {
        var count = 0L
        var depth = 0L
        private val seen = IdentityHashMap<Any, Unit>()

        /** export したもの [info]（種類 [sort]）を足す。インスタンスはその [Info.explicit]、resource の型は 1 件 */
        fun add(info: Info, sort: Sort) {
            if (sort == Sort.INSTANCE) {
                if (info.explicit == 0L || seen.put(info.explicitKey, Unit) != null) return
                count = minOf(count + info.explicit, SATURATED)
                depth = maxOf(depth, minOf(info.explicitDepth + 1, SATURATED))
            } else if (sort == Sort.TYPE && info.isResource) {
                count = minOf(count + 1, SATURATED)
                depth = maxOf(depth, 1)
            }
        }
    }

    /** 添字空間の持ち主の種類（wasmparser の `ComponentKind`） */
    private enum class ScopeKind { COMPONENT, COMPONENT_TYPE, INSTANCE_TYPE }

    /** 添字空間（型・関数・インスタンス・コンポーネント・core の型だけ。関数は、その型の情報）。引けないものは `null` */
    private class Scope(val parent: Scope?, val kind: ScopeKind) {
        val types = ArrayList<Info?>()
        val funcs = ArrayList<Info?>()
        val instances = ArrayList<Info?>()
        val components = ArrayList<Info?>()
        val coreTypes = ArrayList<Info?>()

        /**
         * [count] 段外側の添字空間（なければ `null`）。count は入れ子の深さと比べずに読んだ値（Int.MAX_VALUE まで）で、
         * 見積もりは wasm-tools の検証（深さを超える count を断る）より前に見張りの外で動くので、親が尽きたらすぐやめる
         * （入れ子の深さまでしかたどらない。count のまま回すと、count = 0x7fffffff の `alias outer` 1 つで約 90 ms、
         * 200 個・1.6 KB で 17 秒かかった。#935 のレビュー）
         */
        fun outer(count: Int): Scope? {
            var s: Scope? = this
            var i = 0
            while (i < count && s != null) {
                s = s.parent
                i++
            }
            return s
        }

        fun space(sort: Sort): ArrayList<Info?>? = when (sort) {
            Sort.TYPE -> types
            Sort.FUNC -> funcs
            Sort.INSTANCE -> instances
            Sort.COMPONENT -> components
            Sort.CORE_TYPE -> coreTypes
            else -> null
        }

        fun lookup(target: SortIdx): Info? = space(target.sort)?.getOrNull(target.index)

        /** [sort] の空間に [info] を足す（ほかの空間はなぞらない） */
        fun push(sort: Sort, info: Info?) {
            space(sort)?.add(info)
        }
    }

    /** [budget] は写し直しの大きさをたどるのをやめる見積もりの値、[maxWork] はたどる手数の上限 */
    private class Walker(private val budget: Long, private val maxWork: Long) {
        var checks = 0L

        /** 見積もりの値（確かめる型の大きさと、写し直しの大きさの合計） */
        var cost = 0L

        /** そのうちの写し直しの分 */
        var remapCost = 0L

        /** そのうちの型のたどりの分（[scanNodes] を [SCAN_NODES_PER_UNIT] で割って切り上げたもの。#955） */
        var scanCost = 0L

        /** 型のたどりのノードの数の合計 */
        private var scanNodes = 0L

        /** それまでに見た型の、たどる大きさの最大（引けない型の代わり） */
        private var maxScan = 1L

        private fun noteScan(n: Long): Long = n.also { if (it > maxScan) maxScan = it }

        /** wasmparser が覚えずにたどるノードを [nodes] 数える（[cost] には、[SCAN_NODES_PER_UNIT] で割って切り上げた分が入る） */
        private fun scanned(nodes: Long) {
            scanNodes = add(scanNodes, nodes)
            val units = (scanNodes + SCAN_NODES_PER_UNIT - 1) / SCAN_NODES_PER_UNIT
            if (units > scanCost) {
                cost = add(cost, units - scanCost)
                scanCost = units
            }
        }

        /**
         * コンポーネント・コンポーネント型の import・export の宣言 1 つ（型 [info]）。wasmparser は名前の確かめ
         * （`validate_and_register_named_types`。名前のない型だけ）と、終わりの自由変数のたどり（`finish`。全部）で、その型を
         * 2 回たどる。上限として 2 × [Info.scan] で数える。インスタンス型の中の export は、どちらもしない
         */
        fun externScan(s: Scope, info: Info) {
            if (s.kind != ScopeKind.INSTANCE_TYPE) scanned(add(info.scan, info.scan))
        }

        /**
         * 型の `alias outer` [a] で引いた型 [info]。count 段外側の 1 つ内側がコンポーネントなら（コンポーネントの境界をまたぐ）、
         * wasmparser は引いた型の自由変数をたどる（`alias_type`）。count = 0 と、型宣言から包んでいるものを引くとき
         * （1 つ内側が型宣言）はたどらない。深さを超える count は wasm-tools の検証が断るので数えない
         */
        fun aliasScan(s: Scope, a: Alias.Outer, info: Info?) {
            if (a.sort != Sort.TYPE || a.count < 1) return
            val inner = s.outer(a.count - 1) ?: return
            if (inner.kind != ScopeKind.COMPONENT || inner.parent == null) return
            scanned(info?.scan ?: maxScan)
        }

        /**
         * canon の定義 [item] で、wasmparser が覚えずにたどる型を数える（#955）。どれも、関数・値の型のたどる大きさ（[Info.scan]）を
         * 上限として、canon ごとに数える（引けない型は、それまでの最大）。
         * - lift・lower は、core の関数の型を作るとき（`ComponentFuncType::lower` の `push_wasm_types`）に、引数と結果の型をたどる。
         *   variant・option・result は、型のある case を case ごとに新しい `LoweredTypes` で覚えずにたどるので、型のある case を共有して
         *   入れ子にした variant は、flat の数がほとんど増えないまま展開した大きさの分たどる。`realloc`・`memory` の指定によらないので、
         *   いつも 1 回数える（tuple・record は flat の数の上限で打ち切られるが、ここでは区別しない。大きい側）
         * - そのうえ `realloc` がなければ、ptr を含むか（`contains_ptr`）を、lift は引数ごとに、lower は結果で、覚えずにたどって
         *   確かめる（variant は型のない case も全部回り、中が全部 u32 でも打ち切られない）。もう 1 回数える
         * - `task.return` は、結果の型で core の関数の型を作り（1 回）、`memory` がなければ `contains_ptr` でもたどる（もう 1 回）
         * - `stream.read`・`future.read` は、`realloc` がなければ要素の型を `contains_ptr` でたどる（stream・future の型で数える）。
         *   `stream.write`・`future.write` は wasmparser を読んで確かめていないが、`memory` がなければ同じ形の確かめがありうるので、
         *   同じに数える（大きい側）
         */
        private fun canonScan(s: Scope, item: Canon) {
            fun scanOf(info: Info?): Long = info?.scan ?: maxScan
            fun List<CanonOption>.noRealloc() = none { it is CanonOption.Realloc }
            fun List<CanonOption>.noMemory() = none { it is CanonOption.Memory }
            fun lowered(scan: Long, twice: Boolean) = scanned(if (twice) add(scan, scan) else scan)
            when (item) {
                is Canon.Lift -> lowered(scanOf(s.types.getOrNull(item.typeIndex)), item.options.noRealloc())
                is Canon.Lower -> lowered(scanOf(s.funcs.getOrNull(item.func)), item.options.noRealloc())
                is Canon.Builtin -> when (item.op) {
                    CanonBuiltin.TASK_RETURN -> when (val r = item.result) {
                        null -> Unit
                        is ValType.Primitive -> lowered(1, item.options.noMemory())
                        is ValType.Ref -> lowered(scanOf(s.types.getOrNull(r.typeIndex)), item.options.noMemory())
                    }
                    CanonBuiltin.STREAM_READ, CanonBuiltin.FUTURE_READ ->
                        if (item.options.noRealloc()) scanned(scanOf(item.typeIndex?.let { s.types.getOrNull(it) }))
                    CanonBuiltin.STREAM_WRITE, CanonBuiltin.FUTURE_WRITE ->
                        if (item.options.noMemory()) scanned(scanOf(item.typeIndex?.let { s.types.getOrNull(it) }))
                    else -> Unit
                }
                is Canon.ResourceNew, is Canon.ResourceDrop, is Canon.ResourceRep -> Unit
            }
        }

        private fun add(a: Long, b: Long): Long = minOf(a + b, SATURATED)

        /**
         * インスタンス化での、コンポーネント [target] の import と export の型の写し直しを数える（型の確認の回数には入れない）。
         * 引けなければ、それまでの最大
         */
        private fun remap(target: Info?, explicit: Boolean = true) {
            var n = if (target == null) maxFull else flatOf(target, 0)
            // たどれるインスタンス型の explicit な resource の表も、1 件ずつ写す（#964。[Info.explicitSelf]）
            if (explicit) n = add(n, if (target == null) maxExplicit else explicitOf(target))
            cost = add(cost, n)
            remapCost = add(remapCost, n)
        }

        /**
         * 型を付けた export の確認（とインスタンス化の引数の確認。[remapArgExplicit]、#1075）での、[target] のたどれるインスタンス型の
         * explicit な resource の表の写しを数える（#964 のレビュー、#1032）。
         * wasmparser のコンポーネントの部分型の確認（`SubtypeCx::component_type`）は、確かめるたびに import・export の
         * インスタンス型を `remap_component_instance_type_id` で写し直す（表を丸ごと写す）。付けた型がコンポーネント型のほか、
         * インスタンス型（export の中のコンポーネント型）や `(type (eq ..))` でも同じ確認に入るので、種類で分けずに数える
         * （中にコンポーネント型を持たない型も数える。大きい側）。写し直しの大きさ（[Info.local]）は
         * 型を付けた export の確認の大きさ（[checkAscribed]。渡す側と付けた型の両方）に入っているので、表の件数だけを足す。引けなければ、それまでの最大
         */
        private fun remapExplicit(target: Info?) {
            val n = if (target == null) {
                maxExplicit
            } else {
                flatOf(target, 0)
                explicitOf(target)
            }
            cost = add(cost, n)
            remapCost = add(remapCost, n)
        }

        /**
         * インスタンス化の引数（種類 [sort]、情報 [info]）の型の確認での、渡す側の explicit な resource の表の写しを数える（#1075）。
         * wasmparser の `open_instance_type(args, target, Import)` は、引数ごとに `component_entity_type` を呼び、引数がコンポーネントか
         * コンポーネント型（型の引数を `(type (eq ..))` で受ける形）なら `component_type` → `open_instance_type` で、渡す側の import・export の
         * インスタンス型を `remap_component_instance_type_id` で表ごと写し直す。部分型では、渡す側は受ける側より多く export してよいので、
         * 渡す側にだけ explicit の多いインスタンス型の鎖を持たせられる（r = 1,000・d = 64 の鎖のインスタンスを export するコンポーネントを、
         * 空のコンポーネントの import 50 個に渡して 2 回インスタンス化する 27 KB で、前は見積もり 54 万のまま検証が CPU 2.7 秒。1 件あたり約 0.4 µs）。
         * 受ける側の import は、インスタンス化ごとの写し直し（[remap]）が覆うので数えない（ADR 0262）。
         *
         * 数えるのは、種類がコンポーネントの引数（引けなければ、それまでの最大）と、型の引数のうちコンポーネント型（[Info.component]）か
         * 引けない型（[unknown] の代わり。[Info.isResource] で見分ける。本物の resource の型は表を持たないので 0）のもの。
         * インスタンスの引数は数えない。wasmparser の `component_instance_type` はインスタンス型の段では写し直さず、中のコンポーネント（型）の
         * 段の表は、確かめる型の [Info.nested]（[nestedStep] の [Info.explicitBound]）がもう数えている（足すと 2 重に数え、wac で合成した形の
         * 引数がどれもインスタンスなので、その余裕も削る）。core module などほかの種類は、コンポーネント型に入らないので数えない
         */
        private fun remapArgExplicit(sort: Sort, info: Info?) {
            val counted = when (sort) {
                Sort.COMPONENT -> true
                Sort.TYPE -> info == null || info.component || info.isResource
                else -> false
            }
            if (counted) remapExplicit(info)
        }

        /**
         * 型を付けた export の確認で、付けた型 [ascribed] の export ごとに、渡す側 [found] の同じ名前の export を写し直す分を数える
         * （#1032 のレビュー）。wasmparser の `component_instance_type` は、受ける側の export ごとに `component_entity_type` →
         * `component_type` を呼び直し、そのたびに新しい `import_mapping` で渡す側のコンポーネントの export を全部写す。渡す側が同じ
         * コンポーネントを N 個の名前で export した並びは、[Info.refs] が同じ [Info] を 1 つにまとめる（[flatOf] は重なりを 1 回だけ数える）ので、
         * 付けた型が N 個の export を持つと、[remapExplicit] だけでは 1 回分にしかならない。名前ごとに、渡す側の export の写し直しの大きさと
         * 表の件数を足し、1 回分（渡す側そのものの写し直しの大きさと表の件数）を超える分だけを足す（名前が重ならない形で 2 重に数えない）。
         * 付けた型の export の種類は区別しない（コンポーネント型を持たない export も数える。大きい側）。
         * 入れ子のインスタンスも、wasmparser は `component_entity_type` → `component_instance_type` で同じく export ごとに確かめるので、
         * 名前の合う export どうしで段ごとに同じく数える（その段の 1 回分は、1 つ上の段の写し直しの大きさに入っている。#1077 のレビュー）。
         *
         * 入れ子の深さでは打ち切らない（#1077 のレビュー）。段ごとに呼び出しを重ねず、渡す側と付けた型の組を積んで 1 つずつ
         * 取り出して回すので、何段包んでも数え漏れない。[flatOf] の深さの上限は展開した大きさで数える大きい側だが、ここで
         * 打ち切ると名前ごとの分を数えない小さい側にずれるので、使わない。段数は、名前を見る手数（下）で抑える。
         *
         * 見積もりそのものの手間も抑える（#1077 のレビュー）。名前を見るごとに手数（[work]）を数え（[spend]）、見積もりが上限を
         * 超えたら（断るのは決まっている）、それ以上は見ない。付けた型の名前のうち渡す側にもあるのが 1 つだけの段は、その export の
         * 写し直しの大きさが渡す側そのものの 1 回分を超えないので、足す分は 0 と決まる。写し直しの大きさをたどらずに下の段へ進む
         * （段数 × 渡す側の大きさの手数がかからない）。2 つ以上ある段は、名前ごとに渡す側の export の写し直しの大きさをたどる
         * （[flatOf] は、呼ばれた型の下を別にたどり直す）ので、手数が見積もりの値より多くなりうる。足す分が小さいまま、段ごとに
         * 下の大きい部分木をたどる形は、見積もりが上限に収まっても、手数が [WORK_FACTOR] 倍を超えれば断る（大きい側）
         */
        private fun remapPerExport(found: Info?, ascribed: Info?) {
            if (found == null || ascribed == null) return
            // 渡す側と付けた型の組を積む（深さで打ち切らず、再帰もしない）
            val stack = ArrayList<Info>()
            stack.add(found)
            stack.add(ascribed)
            while (stack.isNotEmpty()) {
                if (cost > budget) return
                val a = stack.removeAt(stack.size - 1)
                val f = stack.removeAt(stack.size - 1)
                val names = a.exports ?: continue
                val foundExports = f.exports ?: continue
                if (names.isEmpty() || foundExports.isEmpty()) continue
                if (!spend(names.size)) return
                val matched = ArrayList<Info>()
                val matchedAscribed = ArrayList<Info>()
                for ((name, na) in names) {
                    val e = foundExports[name] ?: continue
                    matched.add(e)
                    matchedAscribed.add(na)
                }
                if (matched.size >= 2) {
                    val once = add(flatOf(f, 0), explicitOf(f))
                    var sum = 0L
                    for (e in matched) {
                        if (cost > budget) return
                        val before = sum
                        sum = add(sum, add(flatOf(e, 0), explicitOf(e)))
                        // 1 回分を超えた分だけを足す
                        val extra = maxOf(sum - once, 0L) - maxOf(before - once, 0L)
                        if (extra > 0) {
                            cost = add(cost, extra)
                            remapCost = add(remapCost, extra)
                        }
                    }
                }
                for (i in matched.indices) {
                    stack.add(matched[i])
                    stack.add(matchedAscribed[i])
                }
            }
        }

        /** [flatOf] で数えた、[info] の explicit な resource の表を写す件数（たどらなかったときは上限） */
        private fun explicitOf(info: Info): Long {
            val target = info.content ?: info
            return if (target.flat >= 0) target.flatExplicit else target.explicitBound
        }

        /** 型の確認を 1 回数える。確かめるのは [info] の型（引けなければ、それまでの最大） */
        private fun check(info: Info?) {
            checks++
            // 確かめる手間は、型を展開した大きさ。enum・flags の名前は wasmparser の型の大きさに入らない（確かめるときは
            // 1 つずつ比べる）ので、100 万で止めた [Info.size] ではなく、止めていない [Info.remapBound] で数える（#935 のレビュー）
            cost = add(cost, info?.remapBound ?: maxFull)
            // 入れ子のコンポーネント（型）の段ごとの写し直し（#1023）
            nestedChecked(info?.nested ?: maxNested)
        }

        /**
         * 型の確認で、入れ子のコンポーネント（型）の段ごとに下の部分木を写し直す分 [n] を数える（#1023。[Info.nested]）。
         * wasmparser の `component_type`（`component_types.rs` 3213 行）は、呼ばれるたびに新しい `Remapping` で、渡す側の import
         * （最初の `open_instance_type` の中で写す。受ける側の import は 3272 行で浅く集めるだけで、写し直さない）と渡す側の export
         * （3286 行付近）と受ける側の export（2 つ目の `open_instance_type`）を写し直し、`open_instance_type`（3527 行）は
         * entity を 1 つごとに写し直して対応表を消す（3644 行）。見積もりは両方の側の [Info.nested] を全部足すので、大きい側になる。
         * 写し直し（`remap_component_type_id`、2870 行）は対応表が空でも型を全部たどるので、入れ子の段ごとに、
         * その下の部分木を全部たどり直す。比べる中に入れ子のコンポーネント（型）があれば `component_type` が再帰する
         */
        private fun nestedChecked(n: Long) {
            cost = add(cost, n)
            nestedCost = add(nestedCost, n)
        }

        /** そのうちの、入れ子のコンポーネント（型）の段ごとの写し直しの分（#1023。[Info.nested]） */
        var nestedCost = 0L

        /**
         * それまでに見た型の [Info.nested] の最大（コンポーネント型は、その段も含めた [nestedStep]。引けない型の代わり。#1023）。
         * 実物の入れ子のコンポーネントは、その段の分（[nestedStep]）を入れない（[noteNested] の [step]）。引けない参照の代わりに使うのは、
         * core module の引数・export のような、コンポーネントを入れ子に持てない参照で、実物のコンポーネントの大きさは
         * それらの確認の手間ではない。そのため、コンポーネント型を型の中に持たず、インスタンスにコンポーネントを入れてもいない形は、
         * 入れ子の実物のコンポーネントがあっても 0 のまま。コンポーネント型がある形では、core module を引数・export に使う
         * 合成は、引けない確認ごとに最大の入れ子のコンポーネント型の分が足される（大きい側。その形の見積もりは測っていない）
         */
        private var maxNested = 0L

        /**
         * [info] の [Info.nested] を [maxNested] に反映する。コンポーネント（型）は、その段の分を含めた [nestedStep] で数えるが、
         * 実物の入れ子のコンポーネントは [step] を false にして、段の分を入れない
         */
        private fun noteNested(info: Info, step: Boolean = true): Info = info.also {
            val n = if (it.component && step) nestedStep(it) else it.nested
            if (n > maxNested) maxNested = n
        }

        /**
         * 型を付けた export の型の確認を 1 回数える。確かめる手間は、渡すもの [found] の型と、付けた型 [ascribed] の両方の大きさ
         * （引けなければ、それまでの最大）。コンポーネント型の部分型は import が反変で、wasmparser の `component_type` は
         * 渡す側の import が空でも、受ける側（付けた型）の import を全部写して集めてから比べるので、付けた型の大きさに比例する
         * （コンポーネント型がインスタンス型の export や `(type (eq ..))` の中にあっても同じ経路になるので、種類で分けずに足す。#963）
         */
        private fun checkAscribed(found: Info?, ascribed: Info?) {
            checks++
            cost = add(cost, add(found?.remapBound ?: maxFull, ascribed?.remapBound ?: maxFull))
            // 入れ子のコンポーネント（型）の段ごとの写し直しも、両方の側で起きる（#1023）
            nestedChecked(add(found?.nested ?: maxNested, ascribed?.nested ?: maxNested))
        }

        /** それまでに見た型の大きさの最大 */
        var maxSize = 1L

        /** それまでに見た型の、100 万で止めない展開した大きさの最大（引けない型の写し直しの上限） */
        private var maxFull = 1L

        private fun noteFull(full: Long): Long = full.also { if (it > maxFull) maxFull = it }

        /**
         * 大きさを記録する（上限で止める）。[maxFull] も [maxSize] を下回らないようにする（core の型（モジュール型など）は
         * これだけを通るので、引けない引数（core モジュールの引数は、添字空間をなぞらないので必ず引けない）の確認が、
         * それまでの型の大きさの最大より小さくならないように。#935 のレビュー）
         */
        private fun note(size: Long): Long {
            val s = minOf(size, MAX_TYPE_SIZE)
            if (s > maxSize) maxSize = s
            if (s > maxFull) maxFull = s
            return s
        }

        private fun sizeOf(info: Info?): Long = info?.size ?: maxSize

        private fun sum(a: Long, b: Long): Long = minOf(a + b, MAX_TYPE_SIZE)

        /** 引けない参照の代わり（それまでの最大の大きさの、中を持たない型） */
        private fun unknown(): Info =
            Info(
                maxSize, remapBound = maxFull, scan = maxScan, explicit = maxExplicit, explicitDepth = maxExplicitDepth,
                isResource = true, explicitSelf = maxExplicit,
                // コンポーネント（型）だったかもしれないので、その段も含めた最大（#1023）
                nested = maxNested,
            )

        /** それまでに見た [Info.explicit] の最大（引けないインスタンスの代わり。#964） */
        private var maxExplicit = 0L

        /** それまでに見た [Info.explicitDepth] の最大 */
        private var maxExplicitDepth = 0L

        /** そのうちの resource のパスの写しの分（#964。パスの要素の写しは [scanCost] に入る） */
        var explicitCost = 0L

        private fun noteExplicit(acc: ExplicitAcc) {
            if (acc.count > maxExplicit) maxExplicit = acc.count
            if (acc.depth > maxExplicitDepth) maxExplicitDepth = acc.depth
        }

        /**
         * インスタンス [info] を export する（export の並び・コンポーネントの export・型宣言の中のインスタンスの export）。
         * wasmparser は、そのたびにインスタンスの型の explicit な resource を 1 件ずつ、パスを 1 つ長くして写す
         * （`instantiate_component_exports`・`prepare_instance_export`。#964）。1 件を見積もりの 1 と数え（約 0.5 µs）、
         * パスの要素の写しを型のたどりのノードとして数える。引けなければ、それまでの最大
         */
        private fun exportInstance(info: Info?) {
            val n = info?.explicit ?: maxExplicit
            if (n == 0L) return
            val depth = info?.explicitDepth ?: maxExplicitDepth
            cost = add(cost, n)
            explicitCost = add(explicitCost, n)
            scanned(mul(n, depth))
        }

        private fun mul(a: Long, b: Long): Long = if (a != 0L && b > SATURATED / a) SATURATED else minOf(a * b, SATURATED)

        /** wasmparser が [info] を写して新しく作る型（コンポーネントは、インスタンス化でできるインスタンスの型も引き継ぐ） */
        private fun copied(info: Info?, fresh: Boolean = false): Info? = info?.let {
            Info(
                it.size, it.exports, content = it.content ?: it, remapBound = it.remapBound, instanceView = it.instanceView, res = it.res,
                scan = it.scan, explicit = it.explicit, explicitDepth = it.explicitDepth, isResource = it.isResource,
                resourceKey = if (fresh) Any() else it.explicitKey,
                // resource の型を写しても、resource を新しく定義したことにはならない
                defines = it.defines && !it.isResource, explicitSelf = it.explicitSelf, explicitBound = it.explicitBound,
                // 写した型は refs を持たないので、元の値を引き継ぐ（#1023）
                component = it.component, nested = it.nested, importNested = it.importNested,
            )
        }

        /**
         * [info] を、新しい写し直しの中で写すときの大きさ。export からたどれる、違う宣言の [Info.local] の合計
         * （写して作った型は、その中を別に数えて足す）。展開した大きさ [Info.remapBound] は超えない。
         * 見積もりが上限を超えた後や、入れ子が深すぎるときは、たどらずに展開した大きさにする
         */
        private fun flatOf(info: Info, depth: Int): Long {
            val target = info.content ?: info
            if (target.flat >= 0) return target.flat
            if (cost > budget || depth > MAX_FLAT_DEPTH) return target.remapBound
            var total = target.local
            // explicit な resource の表を写す件数（#964）。[Info.remapBound] とは別の上限で、両方に届くまでたどる
            var explicitTotal = target.explicitSelf
            val seen = IdentityHashMap<Info, Unit>()
            if (!spend(target.refs.size)) return target.remapBound
            val stack = ArrayList<Info>(target.refs)
            while (stack.isNotEmpty() && (total < target.remapBound || explicitTotal < target.explicitBound)) {
                // 積むときに数えたので、取り出すときは数えない（参照 1 本で 1 手）
                val n = stack.removeAt(stack.size - 1)
                if (seen.put(n, Unit) != null) continue
                if (n.content != null) {
                    total = add(total, flatOf(n, depth + 1))
                    explicitTotal = add(explicitTotal, explicitOf(n))
                    // 中で手数が尽きたら、たどり直さずに止める
                    if (exhausted) return target.remapBound
                } else {
                    total = add(total, n.local)
                    explicitTotal = add(explicitTotal, n.explicitSelf)
                    // 上限に届いたら、その先は積まない（積んでも足さない）
                    if (total >= target.remapBound && explicitTotal >= target.explicitBound) break
                    if (!spend(n.refs.size)) return target.remapBound
                    stack.addAll(n.refs)
                }
            }
            val result = minOf(total, target.remapBound)
            target.flat = result
            target.flatExplicit = minOf(explicitTotal, target.explicitBound)
            return result
        }

        /** 写し直しの大きさをたどった手数（積んだ [Info.refs] の1つずつと、[remapPerExport] で付けた型の名前を見た数） */
        var work = 0L

        /** 手数が上限 [maxWork] を超えたか */
        private var exhausted = false

        /**
         * 写し直しの大きさをたどる手数を [steps] 数える。見積もりそのものの手間を、手数の上限 [maxWork]（見積もりの上限の
         * [WORK_FACTOR] 倍）で抑える（写して作った型が多く、どれも同じ宣言の連なりを参照する形は、写して作った型ごとに
         * その連なりをたどり直すので、入力の大きさの 2 乗になる。#935 のレビュー）。手数が上限を超えたら、これ以上たどらない
         * （false。[check] は手数で断ったと分かるメッセージで断る）。
         * 手数は積んだ参照の数で、積むのは足した宣言の [Info.local]（参照を 1 と数える）の中の参照だけ（たどりの上限に届いた
         * 宣言の参照は積まない）なので、写し直しの見積もりにほぼ収まり、はみ出るのは入れ子の写して作った型がたどりの上限を
         * またぐ分だけ。上限を見積もりの上限の数倍にしているので、見積もりが上限に収まる形を手数で断ることはまずない
         * （[remapPerExport] で名前が 2 つ以上合う段は別で、渡す側の export の写し直しの大きさを段ごとに別にたどるので、
         * 手数が見積もりの値より多くなり、見積もりが上限に収まっても断ることがある。大きい側）
         * （同じ型への参照が多い宣言を、取り出すときにも数えていたときは、見積もりの約 2 倍になり、断っていた。#935 のレビュー）
         */
        private fun spend(steps: Int): Boolean {
            work += steps
            if (work <= maxWork) return true
            exhausted = true
            // これ以上たどらない（flatOf は cost > budget を見て、たどらずに展開した大きさを返す）
            cost = maxOf(cost, add(budget, 1))
            return false
        }

        /**
         * コンポーネント [c] をなぞり、その情報を返す。[Info.size] と [Info.remapBound] は import も含む。
         * export だけの型（インスタンス化でできるインスタンスの型）は [Info.instanceView]
         */
        fun component(c: ParsedComponent, parent: Scope?): Info {
            val s = Scope(parent, ScopeKind.COMPONENT)
            val exports = HashMap<String, Info>()
            // import と export の両方（コンポーネントを export・インスタンス化すると、wasmparser は import の型も写し直す）
            val refs = ArrayList<Info>()
            // export だけ（インスタンス化でできるインスタンスの型）
            val exportRefs = ArrayList<Info>()
            var size = 1L
            var exportSize = 1L
            // 100 万で止めない展開した大きさ（写し直しの上限）
            var full = 1L
            var exportFull = 1L
            // たどる大きさ（#955）
            var scan = 1L
            var exportScan = 1L
            // export の explicit な resource（#964）
            val explicitAcc = ExplicitAcc()
            // import の型の、段ごとの写し直し（#1023）
            var importNested = 0L
            for (section in c.sections) {
                when (section) {
                    is ComponentSection.Nested -> s.components += component(section.component, s)
                    is ComponentSection.CoreTypes -> for (t in section.items) s.coreTypes += Info(coreType(t))
                    is ComponentSection.Types -> for (t in section.items) s.types += defType(t, s)
                    // import の型も、このコンポーネントの型の大きさに入る（コンポーネントを引数に渡すと、import も逆向きに比べる）
                    is ComponentSection.Imports -> for (item in section.items) {
                        val info = extern(s, item.desc)
                        refs += info
                        size = sum(size, 1 + info.size)
                        full = add(full, 1 + info.remapBound)
                        scan = add(scan, info.scan)
                        importNested = add(importNested, info.nested)
                        externScan(s, info)
                    }
                    is ComponentSection.Aliases -> for (item in section.items) alias(s, item)
                    is ComponentSection.Instances -> for (item in section.items) {
                        s.instances += when (item) {
                            is InstanceExpr.Instantiate -> {
                                for ((_, arg) in item.args) {
                                    val info = s.lookup(arg)
                                    check(info)
                                    // 渡す側のコンポーネント（型）の import・export のインスタンス型の表の写し（#1075。[remapArgExplicit]）
                                    remapArgExplicit(arg.sort, info)
                                }
                                val target = s.components.getOrNull(item.component)
                                // 受ける側の import の型の、入れ子のコンポーネント（型）の段ごとの写し直し（#1023）。一番上の段は
                                // 写し直し（remap）が覆うが、その下の段は確かめるたびにたどり直す。引数ごとには引けないので、
                                // import はインスタンス化ごとに 1 回ずつ確かめられるものとして、import 全部の分を足す
                                nestedChecked(target?.importNested ?: maxNested)
                                // 引数がなくても、インスタンス化のたびに export の型を写し直す（resource の置き換え）
                                remap(target)
                                // できるインスタンスの型は、そのコンポーネントの export だけ（写して新しく作る）。
                                // export だけの型を引けないコンポーネントは、import も含めた型にする（大きい側）
                                val view = target?.let { it.instanceView ?: it.content ?: it }
                                // インスタンス化のたびに resource は新しくなる（#964。重なりを除かない）
                                view?.let {
                                    Info(
                                        it.size, it.exports, content = it.content ?: it, remapBound = it.remapBound, res = it.res,
                                        scan = it.scan, explicit = it.explicit, explicitDepth = it.explicitDepth, resourceKey = Any(),
                                        explicitSelf = it.explicitSelf, explicitBound = it.explicitBound,
                                        // インスタンスはコンポーネントではないが、下の段の分は export の型のもの（#1023）
                                        nested = it.nested,
                                    )
                                }
                            }
                            is InstanceExpr.FromExports -> fromExports(s, item.exports)
                        }
                    }
                    is ComponentSection.Exports -> for (item in section.items) {
                        val found = s.lookup(item.target)
                        // 型を付けた export は、付けた型の部分型かを確かめ、付けた型をその export の型にする（wasmparser と同じ）。
                        // 実物は同じ宣言を共有していても、付けた型は `(type (eq ..))` ごとに別の型になることがあるので、実物では数えない
                        val desc = item.desc
                        // 関数のほかは、export するときに型を写して新しく作る
                        val info = when {
                            desc != null -> descInfo(s, desc)
                            item.target.sort == Sort.FUNC -> found
                            else -> copied(found)
                        }
                        // 型を付けた export の確認（wasmparser の `export_to_entity_type` → `SubtypeCx::component_entity_type`）は、
                        // コンポーネント型に入ると（直に付けた形のほか、インスタンス型の export（`component_instance_type`）や
                        // `(type (eq ..))`（`component_any_type_id`）の中のものも）、確かめるたびに `component_type` →
                        // `open_instance_type` でインスタンスの import・export を表ごと写し直すので、explicit な resource の表の写しを数える
                        // （#964 のレビュー、#1032。渡す側と付けた型の両方。範囲は [checkAscribed] と同じで種類で分けない。
                        // 中にコンポーネント型を持たない型も数えるので、大きい側）
                        if (desc != null) {
                            checkAscribed(found, info)
                            remapExplicit(found)
                            remapExplicit(info)
                            remapPerExport(found, info)
                        }
                        val ref = info ?: unknown()
                        // インスタンスの export は、その explicit な resource をこのコンポーネントの表に写す（#964）
                        val instance = item.target.sort == Sort.INSTANCE
                        if (instance) exportInstance(info)
                        explicitAcc.add(ref, item.target.sort)
                        if (info != null) exports[item.name] = info
                        refs += ref
                        exportRefs += ref
                        size = sum(size, 1 + sizeOf(info))
                        exportSize = sum(exportSize, 1 + sizeOf(info))
                        full = add(full, 1 + ref.remapBound)
                        exportFull = add(exportFull, 1 + ref.remapBound)
                        scan = add(scan, ref.scan)
                        exportScan = add(exportScan, ref.scan)
                        // 型を付けた export は、付けた型（wasmparser が entity にするもの）をたどる
                        externScan(s, ref)
                        // export も、その種類の添字空間に新しい番号を足す
                        s.push(item.target.sort, info)
                    }
                    // canon lift は関数を足す（その型）。ほかの canon は core の関数を足す
                    is ComponentSection.Canons -> for (item in section.items) {
                        // wasmparser が canon ごとに覚えずにたどる型を数える（#955。[canonScan]）
                        canonScan(s, item)
                        if (item is Canon.Lift) s.funcs += s.types.getOrNull(item.typeIndex)
                    }
                    // core のインスタンスとモジュールは、型の確認の見積もりには使わない
                    is ComponentSection.CoreInstances,
                    is ComponentSection.CoreModule, is ComponentSection.Custom,
                    -> Unit
                }
            }
            val res = refs.any { it.res }
            noteExplicit(explicitAcc)
            val view = Info(
                exportSize, exports, local = 1L + exportRefs.size, refs = exportRefs, remapBound = exportFull,
                res = exportRefs.any { it.res }, scan = exportScan, explicit = explicitAcc.count, explicitDepth = explicitAcc.depth,
                defines = exportRefs.any { it.defines }, explicitSelf = explicitAcc.count,
            )
            return noteNested(
                Info(
                    size, exports, local = 1L + refs.size, refs = refs, remapBound = full, instanceView = view, res = res,
                    defines = refs.any { it.defines },
                    scan = noteScan(scan), explicit = explicitAcc.count, explicitDepth = explicitAcc.depth,
                    component = true, importNested = importNested,
                ),
                // 実物のコンポーネントの段の分は、引けない参照の代わり（[maxNested]）には入れない
                step = false,
            )
        }

        private fun fromExports(s: Scope, items: List<Pair<String, SortIdx>>): Info {
            val exports = HashMap<String, Info>()
            val refs = ArrayList<Info>()
            var size = 1L
            var full = 1L
            var scan = 1L
            val explicitAcc = ExplicitAcc()
            for ((name, idx) in items) {
                val info = s.lookup(idx)
                if (info != null) exports[name] = info
                val ref = info ?: unknown()
                refs += ref
                size = sum(size, 1 + sizeOf(info))
                full = add(full, 1 + ref.remapBound)
                scan = add(scan, ref.scan)
                // インスタンスの export は、そのたびに explicit な resource を全部写す（`instantiate_component_exports`。#964）
                val instance = idx.sort == Sort.INSTANCE
                if (instance) exportInstance(info)
                explicitAcc.add(ref, idx.sort)
            }
            noteExplicit(explicitAcc)
            return noteNested(
                Info(
                    size, exports, local = 1L + refs.size, refs = refs, remapBound = full, res = refs.any { it.res }, scan = noteScan(scan),
                    explicit = explicitAcc.count, explicitDepth = explicitAcc.depth,
                    defines = refs.any { it.defines }, explicitSelf = explicitAcc.count,
                ),
            )
        }

        private fun alias(s: Scope, a: Alias) {
            val info = when (a) {
                // インスタンスの export は、インスタンスごとに写した型なので、別の型として数える
                // resource の同一性は、引いたインスタンスによって違いうるので、新しいものにする（#964。大きい側）
                is Alias.InstanceExport -> copied(s.instances.getOrNull(a.instance)?.exports?.get(a.name), fresh = true)
                is Alias.Outer -> s.outer(a.count)?.lookup(SortIdx(a.sort, a.index)).also { aliasScan(s, a, it) }
                is Alias.CoreInstanceExport -> null
            }
            // 引けない型は、それまでの最大とする
            s.push(a.sort, info ?: if (a.sort == Sort.TYPE || a.sort == Sort.CORE_TYPE) unknown() else null)
        }

        /** import・export の記述 [desc] の型の情報。[s] の添字空間に番号を足す */
        private fun extern(s: Scope, desc: ExternDesc): Info {
            val info = descInfo(s, desc)
            s.push(desc.sort, info)
            return info
        }

        /**
         * import・export の宣言で、インスタンス型・コンポーネント型 [type] を写して作る。resource を定義する型は、wasmparser が
         * 宣言のたびにその型の export を新しい `Remapping` で全部写し直す（`prepare_instance_import`・`prepare_instance_export`）ので、
         * その分を数える（型宣言の中の宣言も、コンポーネントのインスタンス化とは別に 1 回ずつ。resource がなければ写し直さない）
         */
        private fun declared(type: Info?): Info? = copied(type, fresh = type?.res == true)?.also { if (it.res) remap(it, explicit = it.defines) }

        /** 記述 [desc] の型の情報（添字空間には足さない） */
        private fun descInfo(s: Scope, desc: ExternDesc): Info =
            when (desc) {
                // `(sub resource)` は新しい resource（大きさ 1）。`(eq $t)` は、wasmparser が別の型の id を作る（同じ型を何度 eq で
                // import・export しても、別々に写し直す）ので、同じ型への参照ではなく写して作った別の型として数える
                is ExternDesc.Type ->
                    if (desc.eqTypeIndex == null) Info(1, res = true, isResource = true, defines = true) else copied(s.types.getOrNull(desc.eqTypeIndex))
                is ExternDesc.Func -> s.types.getOrNull(desc.typeIndex)
                // インスタンス・コンポーネントは、import・export するときに型を写して新しく作る
                is ExternDesc.Instance -> declared(s.types.getOrNull(desc.typeIndex))
                is ExternDesc.Component -> declared(s.types.getOrNull(desc.typeIndex))
                is ExternDesc.Module -> s.coreTypes.getOrNull(desc.coreTypeIndex)
            } ?: unknown()

        /**
         * インスタンス型・コンポーネント型。大きさは import・export の型の大きさの合計。
         * コンポーネント型（[component]）は、インスタンス化でできるインスタンスの型（export だけ）も [Info.instanceView] に持つ
         */
        private fun declType(decls: List<TypeDecl>, parent: Scope, component: Boolean): Info {
            val s = Scope(parent, if (component) ScopeKind.COMPONENT_TYPE else ScopeKind.INSTANCE_TYPE)
            val exports = HashMap<String, Info>()
            val refs = ArrayList<Info>()
            val exportRefs = ArrayList<Info>()
            var size = 1L
            var exportSize = 1L
            var full = 1L
            var exportFull = 1L
            var scan = 1L
            var exportScan = 1L
            val explicitAcc = ExplicitAcc()
            var importNested = 0L
            for (d in decls) {
                when (d) {
                    is TypeDecl.CoreType -> s.coreTypes += Info(coreType(d.type))
                    is TypeDecl.Type -> s.types += defType(d.type, s)
                    is TypeDecl.AliasDecl -> alias(s, d.alias)
                    is TypeDecl.Import -> {
                        val info = extern(s, d.desc)
                        refs += info
                        size = sum(size, 1 + info.size)
                        full = add(full, 1 + info.remapBound)
                        scan = add(scan, info.scan)
                        importNested = add(importNested, info.nested)
                        externScan(s, info)
                    }
                    is TypeDecl.Export -> {
                        val info = extern(s, d.desc)
                        // インスタンスの export の宣言も、その explicit な resource をこの型の表に写す（`prepare_instance_export`。#964）
                        val instance = d.desc is ExternDesc.Instance
                        if (instance) exportInstance(info)
                        explicitAcc.add(info, d.desc.sort)
                        exports[d.name] = info
                        refs += info
                        exportRefs += info
                        size = sum(size, 1 + info.size)
                        exportSize = sum(exportSize, 1 + info.size)
                        full = add(full, 1 + info.remapBound)
                        exportFull = add(exportFull, 1 + info.remapBound)
                        scan = add(scan, info.scan)
                        exportScan = add(exportScan, info.scan)
                        externScan(s, info)
                    }
                }
            }
            noteExplicit(explicitAcc)
            val view = if (component) {
                Info(
                    exportSize, exports, local = 1L + exportRefs.size, refs = exportRefs, remapBound = exportFull,
                    res = exportRefs.any { it.res }, scan = exportScan, explicit = explicitAcc.count, explicitDepth = explicitAcc.depth,
                    defines = exportRefs.any { it.defines }, explicitSelf = explicitAcc.count,
                )
            } else {
                null
            }
            return noteNested(
                Info(
                    note(size), exports, local = 1L + refs.size, refs = refs, remapBound = noteFull(full), instanceView = view,
                    res = refs.any { it.res },
                    // インスタンス型は export だけ（import はない）、コンポーネント型は import と export
                    scan = noteScan(scan), explicit = explicitAcc.count, explicitDepth = explicitAcc.depth,
                    defines = refs.any { it.defines }, explicitSelf = if (component) 0 else explicitAcc.count,
                    component = component, importNested = importNested,
                ),
            )
        }

        private fun defType(def: DefType, s: Scope): Info = when (def) {
            is InstanceTypeDef -> declType(def.decls, s, component = false)
            is ComponentTypeDef -> declType(def.decls, s, component = true)
            else -> valueType(def, s)
        }

        /** 値の型・関数型・resource。大きさは参照している型の中まで数え、宣言そのものの大きさは参照を 1 と数える */
        private fun valueType(def: DefType, s: Scope): Info {
            val refs = ArrayList<Info>()
            // 100 万で止めない展開した大きさ（写し直しの上限）。参照は、その先の展開した大きさを足す
            var full = 1L
            // たどる大きさ（#955）。enum・flags の名前は数えない
            var scan = 1L
            fun v(t: ValType?): Long = when (t) {
                null -> 0L
                is ValType.Primitive -> {
                    full = add(full, 1)
                    scan = add(scan, 1)
                    1L
                }
                is ValType.Ref -> {
                    val info = s.types.getOrNull(t.typeIndex) ?: unknown()
                    refs += info
                    full = add(full, info.remapBound)
                    scan = add(scan, info.scan)
                    info.size
                }
            }
            var n = 1L
            var local = 1L
            when (def) {
                is DefValType.Record -> for (f in def.fields) n = sum(n, v(f.type))
                is DefValType.Variant -> for (c in def.cases) {
                    full = add(full, 1)
                    // wasmparser のたどりは全 case を回す。型を持たない case も 1 と数える（型の大きさ（`TypeInfo`）には入らない）
                    scan = add(scan, 1)
                    n = sum(n, 1 + v(c.type))
                }
                is DefValType.Tuple -> for (t in def.types) n = sum(n, v(t))
                is DefValType.Flags -> {
                    full = add(full, def.names.size.toLong())
                    n = sum(n, def.names.size.toLong())
                }
                is DefValType.Enum -> {
                    full = add(full, def.names.size.toLong())
                    n = sum(n, def.names.size.toLong())
                }
                is DefValType.ListOf -> n = sum(n, v(def.element))
                is DefValType.MapOf -> n = sum(n, sum(v(def.key), v(def.value)))
                is DefValType.Option -> n = sum(n, v(def.type))
                is DefValType.Result -> n = sum(n, sum(v(def.ok), v(def.err)))
                is DefValType.Stream -> n = sum(n, v(def.element))
                is DefValType.Future -> n = sum(n, v(def.element))
                is FuncType -> {
                    for (p in def.params) n = sum(n, v(p.type))
                    n = sum(n, v(def.result))
                }
                // own・borrow・resource は resource の同一性を比べるだけ
                is DefValType.Primitive, is DefValType.Own, is DefValType.Borrow, is ResourceType -> Unit
                is InstanceTypeDef, is ComponentTypeDef -> Unit
            }
            // 宣言そのものの大きさは、参照を 1 と数えたもの（参照の先は refs でたどる）
            when (def) {
                is DefValType.Record -> local += def.fields.size
                is DefValType.Variant -> local += def.cases.size
                is DefValType.Tuple -> local += def.types.size
                is DefValType.Flags -> local += def.names.size
                is DefValType.Enum -> local += def.names.size
                is FuncType -> local += def.params.size + 1
                else -> local += refs.size
            }
            val size = note(n)
            return noteNested(
                Info(
                    size, local = minOf(local, full).coerceAtLeast(1), refs = refs, remapBound = noteFull(full), scan = noteScan(scan),
                    isResource = def is ResourceType,
                ),
            )
        }

        /** core の型の大きさ（関数は引数と結果の数、モジュール型は宣言の数） */
        private fun coreType(t: CoreDefType): Long = note(
            when (t) {
                is CoreDefType.Func -> 1L + t.params.size + t.results.size
                is CoreDefType.Module -> {
                    var n = 1L
                    for (d in t.decls) n = sum(n, if (d is CoreModuleDecl.Type) coreType(d.type) else 1L)
                    n
                }
            },
        )
    }
}
