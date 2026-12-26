package pro.ikili.kibicomputers.core.runtime.asyncify

import pro.ikili.kibicomputers.core.runtime.WasmAsync
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.fuel.FuelCosts
import pro.ikili.kibicomputers.core.runtime.fuel.FuelSites
import pro.ikili.kibicomputers.core.runtime.fuel.TypeComparePlan
import pro.ikili.kibicomputers.core.runtime.fuel.typeCompareFuel
import pro.ikili.kibicomputers.core.runtime.validation.LoadFailureMessages
import pro.ikili.kibicomputers.core.runtime.validation.UserReasons
import pro.ikili.kibicomputers.engine.endive.wasm.Parser
import pro.ikili.kibicomputers.engine.endive.wasm.WasmModule
import pro.ikili.kibicomputers.engine.endive.wasm.types.AnnotatedInstruction
import pro.ikili.kibicomputers.engine.endive.wasm.types.ExternalType
import pro.ikili.kibicomputers.engine.endive.wasm.types.FieldType
import pro.ikili.kibicomputers.engine.endive.wasm.types.FunctionImport
import pro.ikili.kibicomputers.engine.endive.wasm.types.GlobalImport
import pro.ikili.kibicomputers.engine.endive.wasm.types.OpCode
import pro.ikili.kibicomputers.engine.endive.wasm.types.TableImport
import pro.ikili.kibicomputers.engine.endive.wasm.types.TagImport
import pro.ikili.kibicomputers.engine.endive.wasm.types.ValType
import java.io.ByteArrayOutputStream

/**
 * 変換できない作りのモジュール（#329）。`Program.loadMetered` は、これを原因にした `WasmLoadException` で読み込みを断る
 * （`exec` は `NOEXEC`。#367）。
 *
 * [message] は断った理由（どの関数の、どの命令・どの機能か。`exec` のエラーメッセージに入る）。
 * 止まりうる関数がないモジュールは、止まりうる関数の中の作りでは断らない（#384）。グローバル・要素セグメントの定数式の
 * `v128.const` と GC の提案の命令は、定数式としてそのまま写し、これでは断らない（#851）。型付きの参照型（`(ref i31)`・`(ref $s)` など）と
 * GC の命令は、止まりうる関数の中でも型を追って変換する（#1059。前は型を追えずに断っていた）。結果が null を許さない参照型で、参照が取られうる
 * 止まりうる関数は断る（呼ぶ側と型が食い違うため）。
 * struct・array の型の定義（rec グループの中のものも）は、それだけでは断らない（止まりうる関数があっても。#891）。
 * 止まりうる関数の中の、止まりうる `call_ref`（外の型に当たるものも）は、`call_indirect` と同じく待ち点にして変換する（#1090。#923 では断っていた）。
 * 待ち点をまたぐ関数の参照（`ref.func` の値も）は、正確な型の一時ローカルに移して変換し（#1059）、巻き戻しでは関数の番号をホストの i64 の並びに退避する（#1090）。
 * 止まりうる関数への末尾呼び出し（`return_call_ref` も）は、今までどおり断る。
 * exnref を待ち点をまたいで持つ形は、段1（燃料切れも待ち点にする変換）でも断らない（#1174 で exnref を退避できるようにした。
 * #1059・#1152 では、null を許さない exnref を燃料切れで巻き戻りうる待ち点をまたいで持つ形を断っていた）。
 */
internal class AsyncifyUnsupported(message: String) : RuntimeException(message)

/** 変換のテスト用の切り替え（#338）。本番の読み込み（`Instrumentation`）は、いつも [NONE] */
internal enum class AsyncifyDebug {
    /** 生きているローカルだけを退避する（本番の形） */
    NONE,

    /** 今までの形: すべてのローカルを退避する（生存解析と出力を比べるため）。構造の引数・結果の専用ローカルは除く（巻き直しで書き直してから読む。#1059） */
    SAVE_ALL,

    /** 生きているローカルだけを退避し、巻き直しの入口で、戻さないローカル（参照型を除く）にごみを入れる（解析の漏れを見つけるため） */
    POISON_UNSAVED,

    /**
     * 生きているローカルだけを退避するが、待ち点ごとに死んでいる参照の元のローカルを、巻き戻しの出口で null にしない（#1092 の前の形。
     * 出力を比べるため）
     */
    KEEP_DEAD_REFS,
}

/**
 * 読み込み時にかける、待機点への変換（asyncify 相当。#329、方式は ADR 0316、PoC は `poc/threadless-wait/`）。
 *
 * 止まりうる import（[transform] の `waitImports`。p1 では `fd_read`・`fd_write`・`poll_oneoff`）の中でホストが状態を
 * [WasmAsyncState.UNWINDING][pro.ikili.kibicomputers.core.runtime.WasmAsyncState.UNWINDING] にして戻ると、呼んだ関数は
 * ローカル変数と「どの呼び出しで止まったか」をホストへ退避して戻り、それを export の入口まで繰り返す。
 * WASM のスタックが空になる（＝待機点になる）ので、スレッドを返せる。
 * 再開するときは、状態を `REWINDING` にして同じ export を呼ぶ。各関数は入口でローカル変数を戻し、止まった呼び出しまで、
 * ほかのコードを飛ばして進む。止まりうる import に着いたら、ホストが状態を `NORMAL` に戻して、その呼び出しをやり直す。
 *
 * binaryen はコードを平らにして（Flatten）からこれを行う。ここでは平らにせず、次の形にする:
 * - 止まりうる呼び出し（止まりうる import・止まりうる関数・`call_indirect`）と、それを含む構造（block・loop・if・try_table）を
 *   「待ち点」とする。待ち点の直前で、オペランドスタックに積まれている値をすべて一時ローカルに移し（スタックを空にする）、直後に戻す
 * - 待ち点の間の命令の並び（ラン）は `if (state == NORMAL)` で包む。巻き直し中は飛ばされる。ランの中の分岐は、包んだ分だけ深さを足す
 * - 呼び出しは `if (state == NORMAL || k == K)` で包む（K はその関数の中の呼び出しの番号）
 * - `if` の条件は一時ローカルに入れておく。巻き直し中は戻したローカルで同じ枝に入る
 * - 燃料の残りの確かめ（`if (fuel < 0) fuel = kibi.fuel(fuel)`。[transform] の `fuelSites` の `checks` の位置）が待ち点なら、
 *   待ち点の構造としては出さず、1 つの呼び出しの場所に畳む（#338）: 直前のランが条件を積み（NORMAL でなければ 1）、
 *   `if <条件> { if (state == NORMAL || k == K) { fuel を積む; call kibi.async_fuel; <巻き戻しの確かめ>; fuel に入れる } }`。
 *   条件は一時ローカルに移さず退避もしない。巻き直しでは条件が 1 なので中に入り、番号の合う呼び出しだけをやり直す
 * - ブロックの最後のランは `if (result T…) … else <ダミーの値> end` にする（巻き直し中に結果の型をそろえるため）
 * - 引数を持つ待ち点の構造（multi-value。#425）は、引数もほかの値と同じく一時ローカルに移しておき、構造の直前に積み直す。
 *   構造の中では、入口で引数を専用の一時ローカルに移す（巻き直しの間も。巻き直しでは止まった呼び出しより前の構造も通るので、
 *   ほかと共有するローカルに書くと、生きている値を壊す）。loop の先頭への分岐で渡された引数も、同じ入口で移る。
 *   不変条件（#447）: 止まった呼び出しを含む構造なら、巻き直しで構造の直前に積み直す値は、その構造に外から最後に入ったときの引数で、
 *   loop の2回目以降の繰り返しで止まったときは、今の繰り返しの値と違う（先頭への分岐は、構造の外の一時ローカルを書き直さない）。
 *   止まった呼び出しより前にあって、巻き直しで通るだけの構造では、引数の一時ローカルは構造の後で解放される（再利用されることもある）ので、
 *   積み直す値は引数ですらない別の値になりうる。どちらでも正しいのは、次の2つによる:
 *   (a) 専用の引数ローカルを読むのは、最初の待ち点より前のラン（`emitRun` の prefix と、畳んだ燃料の確かめの直前のラン `emitCondRun` の prefix。
 *   どちらも NORMAL のときだけ動く）と、待ち点のない枝の最後のランだけ。
 *   今の繰り返しの値は、最初の待ち点の直前に一時ローカルへ移って退避・復元され、その後は専用の引数ローカルを読まない。
 *   (b) 巻き直しの間（REWINDING のまま）に読まれるのは、中身が空の最後のラン（後ろに待ち点もコードもない。包みのない `local.get`）だけで、
 *   そこでは専用の引数ローカル（中身が空の枝）のほかに、共有の一時ローカル（keep・呼び出しの結果）と結果の専用ローカルも読まれ、
 *   構造の結果の専用ローカルへ送られる。その先がまた中身が空の最後のランなら、外側の構造へさらに送られる（例: 引数付きの `if` の枝が、
 *   待ち点の構造で終わる入れ子）。この連鎖の行き先は、NORMAL のときだけ動くランの prefix か、関数の `$body` の結果（NORMAL でしか届かない）
 *   だけなので、古い値が使われることはない。
 *   巻き直しの後の専用の引数ローカルの中身に頼る変換（読む場所を足す、退避を省いて直接使う、など）を入れるときは、これを崩さないこと
 * - 結果が2つ以上のブロック型（`$body` と最後のランの `if`）は、型セクションに `[] -> [T…]` の型を足して、その番号で書く。
 *   足す型は `async_push`・`async_pop`・`async_push_site` の型の後に並ぶ（同じ型は1つにまとめる）。そのため、コードセクションを先に書き換えてから型セクションを書く
 * - `call_indirect`・`call_ref` は、型が同じ（か宣言した部分型の）止まりうる関数のうち、参照が取られうるもの（要素セグメント・`ref.func`・export。#338）が
 *   あるときだけ止まりうる、と見る
 *
 * 足すもの（名前は [WasmAsync]。カーネルと変換したコードの間の取り決めで、プログラムには見せない）:
 * - import の関数 `kibi.async_push`（`(i64) -> ()`）・`kibi.async_pop`（`() -> (i64)`）。退避先はホスト（カーネル）で、
 *   線形メモリには書かない（モジュールのメモリの配置を変えない）。import の関数の最後に足す
 * - import の関数 `kibi.async_push_site`（`(i64, i64) -> ()`。#1279）。フレームの最後の値（止まった待ち点の番号）を積み、巻き直しでその関数の
 *   そのフレームを止まった待ち点まで巻き直す燃料（待ち点ごとの重み × 関数ごとの単価。[FunctionRewriter.siteFuel]）を知らせる。`async_pop` の後に並ぶので、
 *   定義済みの関数の番号は合わせて3つずれる
 * - 可変の i32 のグローバル（状態。0 = NORMAL、1 = UNWINDING、2 = REWINDING）。`kibi_async_state` という名前で export する
 *
 * 1つの関数が巻き戻しで積む値の並び: 退避するローカル（番号の小さい順。i32・f32・f64 は 64 ビットに広げる。
 * any・extern の階層の参照は、null なら 0、null でなければ 1 を積み、参照そのものは
 * `kibi.async_push_ref` でホストの参照の並びに積む。#1059。exnref も同じ印を積み、参照そのものは `kibi.async_push_exn` で同じ参照の並びに積む（#1174）。
 * noexn（いつも null）は何も積まない。func の階層の参照は `kibi.async_push_func` に渡し、ホストが関数の番号
 * （null なら 0、そうでなければ番号 + 1）を 1 つ積む。#1090）、最後に「どの呼び出しで止まったか」の番号。内側の関数から順に積み、巻き直しは外側から順に取り出す。
 * `kibi.async_push_ref`・`kibi.async_pop_ref` の import は、参照を積むローカルがあるモジュールにだけ、`async_push_site`（と `async_fuel`）の後に足す（定義済みの関数の番号がさらに 2 つずれる）。
 * `kibi.async_push_func`・`kibi.async_pop_func` の import も、関数の参照を積むローカルがあるモジュールにだけ、その後に足す（さらに 2 つずれる）。
 * 巻き直しの入口で具体的な型の参照のローカルを `ref.cast` で戻す比べは、燃料の挿入の後に入るので挿入では数えない（#1155）。関数ごとに、
 * 退避する具体的な型の参照のローカルの比べの燃料（段の数のうち slack を超えた分。`typeCompareFuel`）の和を定数にし、それが 0 でない関数は、
 * 巻き戻しの出口で `i64.const <和>; call kibi.async_rewind_cost` を出す（カーネルがマシンの燃料の借りにする）。その import は、そういう関数がある
 * モジュールにだけ、その後に足す（さらに 1 つずれる。型は `async_push` と同じ）。
 * `kibi.async_push_exn`・`kibi.async_pop_exn` の import は、exnref を積むローカルがあるモジュールにだけ、その後に足す（さらに 2 つずれる。#1174）。
 * 退避するローカルは関数ごとに決まった集合（#338）: 元のローカルのうち、どれかの待ち点の後で読まれうるもの（生存解析）と、
 * 巻き直しで読む一時ローカル（待ち点の前に移したオペランドスタック、待ち点の構造の引数、やり直す呼び出しに要る引数）。
 * 参照の一時ローカルは読んだ直後に null で上書きするので、その待ち点で使っていない一時ローカルの参照は退避しない（#1059）。
 * 元のローカルは待ち点ごとに分けない（並びの形は関数ごと）が、参照の元のローカルは、巻き戻しの出口で、止まった待ち点の後で死んでいるものを
 * null にしてから積む（#1092。印 0 だけになる）。型を替えていない関数の null を許さない引数は null にできないので、死んでいる待ち点では積む側が印 0 を選び、巻き直しの入口は印 0 なら戻さない（#1151。
 * 呼ぶ側が渡し直した値のまま）。生存解析が大きすぎる関数、大きさの上限を超えた関数では、
 * ある待ち点で生きている参照のローカルを、ほかの待ち点でも退避する（古い参照が残りうる）。
 * 退避しないローカルは、巻き直しの後は呼ばれたときの値（引数）か 0 のまま。巻き直しの道（止まった呼び出しより前の待ち点の構造を通る）で
 * それを読んでも、ランと呼び出しを飛ばすので害はない（`if` の条件は退避した一時ローカルから読む）。
 *
 * 燃料切れの待ち点化（#339。[transform] の `yieldImport`）: 止まりうる関数の中の `yieldImport`（燃料切れの `kibi.fuel`）の呼び出しも
 * 待ち点にし、呼び先を [WasmAsync.FUEL]（`kibi.async_fuel`）に書き換える。`yieldImport` は止まりうる関数の判定には使わない
 * （燃料の確かめはすべての関数にあるので、使うと全関数が変換されてしまう）。止まりうる関数でない関数の呼び出しはそのまま残す。
 * [WasmAsync.FUEL] の import は `async_push_site` の後に足すので、そのとき定義済みの関数の番号は4つずれる。
 *
 * 変換が足すコード（退避・復元・状態の確かめ）は、実行時には燃料を数えない（#341 と同じ。#339 で数える形を試したが、
 * かえって燃料 1 あたりの CPU 時間が増えたのでやめた。ADR 0329 の「燃料切れの待ち点化」）。代わりに、[transform] の `fuelSites`
 * （挿入した課金の位置）があれば、止まりうる関数のセグメントの課金の定数を `FuelSites.weight` 倍にして見込む（#389。
 * ADR 0329 の「#389: 変換が足すコードの見込み」）。課金は `if (state == NORMAL)` のランの中のままなので、巻き直しの間は引かない。
 * 止まりうる関数でない関数（番号の付け替えだけで写す）の課金は変えない。
 *
 * 名前のカスタムセクションは捨てる（燃料の計測コードの挿入と同じ）。
 *
 * 止まりうる関数がないモジュール（止まりうる import を使わない）も、関数の本体は書き換えずに（番号の付け替えだけで）同じ形にする
 * （#384）。足すもの（import 3つと状態のグローバル）はそろうので、カーネルは待機点型（`WAIT_POINT`）として動かせ、専用のスレッドを使わない。
 * 止まりうる関数の中でしか使わない型の情報（型付きの参照型など）で断ることはしない。
 *
 * ない型・import・グローバル・export のセクションは、空のセクションとして扱う（足すものを入れる新しいセクションを作る）。
 * import は関数・メモリ・テーブル・グローバル・タグのどれでもよい。グローバル・テーブル・タグの番号は、import したものが先に並ぶ。
 */
internal object Asyncify {
    /**
     * 変換の結果。
     *
     * @property bytes 変換後の WASM
     * @property functions 定義済みの関数の数
     * @property instrumented 変換した（止まりうる）関数の数
     * @property sites 止まりうる呼び出しの数
     * @property codeBefore コードセクションの大きさ（変換前）
     * @property codeAfter 同じく変換後
     * @property maxLocals 変換した関数の、退避するローカル変数の数の最大
     * @property yieldSites 待ち点にした燃料切れの呼び出しの数（`yieldImport` がないときは 0。[sites] に含む）
     * @property savedLocals 変換した関数の、退避するローカル変数の数の和（#338。生きているものだけ）
     * @property allLocals 同じく、変換した関数のローカル変数（足した一時ローカルを含み、呼び出しの番号を除く）の数の和（すべてを退避したときの [savedLocals] に、構造の引数・結果の専用ローカルの数を足したもの。#1059）
     * @property normalRuns 変換した関数に出した `if (state == NORMAL)` の包み（ラン）の数の和（#338。測るため）
     * @property foldedChecks 1 つの呼び出しの場所に畳んだ燃料切れの待ち点の数（#338。[yieldSites] に含む）
     * @property maxRewindCost 変換した関数の、巻き直しの型の比べの燃料（フレーム 1 つが巻き戻しの出口で [WasmAsync.REWIND_COST] に渡す値。#1155）の最大
     */
    class Result(
        val bytes: ByteArray,
        val functions: Int,
        val instrumented: Int,
        val sites: Int,
        val codeBefore: Int,
        val codeAfter: Int,
        val maxLocals: Int,
        val yieldSites: Int,
        val savedLocals: Int,
        val allLocals: Int,
        val normalRuns: Int = 0,
        val foldedChecks: Int = 0,
        val maxRewindCost: Long = 0,
    )

    private fun parse(wasm: ByteArray): WasmModule = try {
        Parser.parse(wasm)
    } catch (e: RuntimeException) {
        throw WasmLoadException("WASM として読めない: ${LoadFailureMessages.message(e)}", LoadFailureMessages.cause(e))
    } catch (e: StackOverflowError) {
        throw WasmLoadException("WASM を読み込めない: 入れ子が深すぎる", e)
    }

    /**
     * [wasm] を変換する。[waitImports] は止まりうる import（`"<module>.<name>"`）。重いので（lua.wasm で約 100 ms）、メインスレッドでは呼ばない。
     *
     * [checkpoint] は関数の本体を1つ書き換えるごとに呼ぶ（検証の時間の上限。#40）。投げた [WasmLoadException] はそのまま外に出る。
     *
     * [yieldImport]（`"<module>.<name>"`）があれば、止まりうる関数の中のその呼び出しも待ち点にし、[WasmAsync.FUEL] の呼び出しに書き換える（#339）。
     * その import の型は `(i64) -> (i64)` でなければならない。モジュールがその import を持たなければ、何もしない。
     *
     * [originalFunc] は、断る理由に書く関数の番号を、利用者の元のモジュールの番号に戻す（#398）。[wasm] が前の書き換え
     * （燃料の計測コードの挿入）で import を足した後のものなら、その番号の対応を渡す（`FuelInjector.Result.originalFunc`）。
     *
     * [fuelSites] は、[wasm] に挿入した燃料の課金の位置（#389。`FuelInjector.Result.sites`）。あれば、止まりうる関数の
     * セグメントの課金を `FuelSites.weight` 倍にして、変換が足したコードの分を見込む。`null` なら課金は変えない（#389 の前と同じ出力）。
     *
     * [typeOnlyIndirect] はテスト用（#338）: `call_indirect`・`call_ref` を型だけで絞る前の解析で変換する（測って比べるため）。本番は `false`
     *
     * [perSite] はテスト用（#338）: 渡すと、待ち点ごとに巻き直しで要るローカルを数えて入れる（[PerSiteLiveness]）。出力は変えない。本番は `null`
     *
     * [extraRoots] はテスト用（#1262）: 渡すと、止まりうる import を呼ばなくても、真を返した定義済みの関数（引数は import を除いた番号。0 から）を
     * 止まりうる関数の起点に足す（止まりうる import のないモジュールも変換する）。本番は `null`（出力は変わらない）
     *
     * @throws AsyncifyUnsupported 止まりうる関数を変換できない作り（その関数の中の SIMD（v128）のローカル変数や命令、
     *   結果が null を許さない参照型で参照が取られうる関数（#1059）、止まりうる関数への末尾呼び出しなど）。メッセージに、どの関数の、どの機能かを書く。`Program.loadMetered` は、これで読み込みを断る（#367）。
     *   止まりうる関数がないモジュールは、止まりうる関数の中の作りでは断らない（#384）。定数式の `v128.const`（グローバル・要素セグメント）は断らない（#851）
     * @throws WasmLoadException WASM として読めない（定数式に使えない命令を含む。グローバル・能動な要素セグメントのものは Endive の検証が、
     *   パッシブ・宣言の要素セグメントのものは定数式の写しが断る。#851）、予約した名前（[WasmAsync]）をすでに使っている、時間の上限を超えた。読み込み自体を断る
     */
    @Throws(WasmLoadException::class)
    fun transform(
        wasm: ByteArray,
        waitImports: Set<String>,
        yieldImport: String? = null,
        originalFunc: (Int) -> Int = { it },
        debug: AsyncifyDebug = AsyncifyDebug.NONE,
        fuelSites: FuelSites? = null,
        typeOnlyIndirect: Boolean = false,
        perSite: PerSiteLiveness? = null,
        extraRoots: ((definedIndex: Int) -> Boolean)? = null,
        checkpoint: () -> Unit = {},
    ): Result = prepare(wasm, checkpoint, fuelSites = fuelSites)
        .transform(waitImports, emptySet(), yieldImport, originalFunc, debug, typeOnlyIndirect, perSite, extraRoots, checkpoint)

    /**
     * 関数の型（引数と結果の値の型の並び。値の型は WASM のバイナリの型の番号）。コンポーネントの core モジュールをまたいで、
     * 止まりうる関数の型を集めるのに使う（#757。[Prepared.analyze]）
     */
    data class Signature(val params: List<Int>, val results: List<Int>)

    /**
     * [Prepared.analyze] の結果（#757）。
     *
     * @property suspendableExports 止まりうる関数の export の名前（import を export し直したものも含む）
     * @property suspendTypes 止まりうる関数（止まりうる import を含む）の型
     */
    class Analysis(val suspendableExports: Set<String>, val suspendTypes: Set<Signature>)

    /**
     * 読んだモジュール（#757）。同じモジュールに、止まりうる import を変えて何度も解析（[analyze]）してから、最後に 1 回変換（[transform]）する。
     * コンポーネントの core モジュールは、止まりうる import がほかの core モジュールの解析の結果で決まるので、全体で答えが変わらなくなるまで
     * 解析を繰り返す（`ComponentAsyncify`）
     */
    class Prepared internal constructor(
        private val wasm: ByteArray,
        private val module: WasmModule,
        private val numbering: (Int) -> Int = { it },
        /** 挿入した燃料の計測コードの位置（#389。[Asyncify.transform] の `fuelSites`） */
        private val fuelSites: FuelSites? = null,
    ) {
        /**
         * 止まりうる関数を求めるだけで、書き換えない。[externalSuspendTypes] は、モジュールの外から止まりうるとみなす関数の型（[transform]）
         *
         * @throws AsyncifyUnsupported 解析できない作り
         */
        fun analyze(waitImports: Set<String>, externalSuspendTypes: Set<Signature>): Analysis =
            guard { Transformer(wasm, module, waitImports, null, numbering, {}, externalSuspendTypes).analysis() }

        /**
         * 変換する（[Asyncify.transform] と同じ）。[externalSuspendTypes] は、モジュールの外から止まりうるとみなす関数の型（#757）。
         * import・export したテーブルへの `call_indirect` と `call_ref` は、型がこのどれかと構造で合いうる（引数・結果の数が同じで、参照の位置は同じ階層。#937）なら止まりうるとみなす
         * （テーブルの中身や関数の参照は、ほかのモジュールが入れられるため）。止まりうる関数の中の、そうして止まりうるとみなした
         * `call_ref` も待ち点にする（#1090。#923 では断っていた）。空なら今までと同じ出力になる
         *
         * @throws AsyncifyUnsupported 止まりうる関数を変換できない作り（[Asyncify.transform]）
         * @throws WasmLoadException 時間の上限を超えた
         */
        @Throws(WasmLoadException::class)
        fun transform(
            waitImports: Set<String>,
            externalSuspendTypes: Set<Signature> = emptySet(),
            yieldImport: String? = null,
            originalFunc: (Int) -> Int = numbering,
            debug: AsyncifyDebug = AsyncifyDebug.NONE,
            /** テスト用（#338。[Asyncify.transform]） */
            typeOnlyIndirect: Boolean = false,
            /** テスト用（#338。[Asyncify.transform]） */
            perSite: PerSiteLiveness? = null,
            /** テスト用（#1262。[Asyncify.transform]） */
            extraRoots: ((definedIndex: Int) -> Boolean)? = null,
            checkpoint: () -> Unit = {},
        ): Result = guard {
            // 位置は挿入の結果から渡されたもの。合わなければ内部の誤り。ほかの変換の誤りと同じく、変換できない（[AsyncifyUnsupported]）として断る
            // （燃料の数を壊さないように、黙って続けない。p1 は段1 → 段2 と試して読み込みを断り、コンポーネントは待機点に変換せずに動く）
            fuelSites?.let { check(it.charges.size == module.codeSection().functionBodyCount()) { "燃料の計測コードの位置が、関数の数と合わない" } }
            fuelSites?.checks?.let { check(it.size == module.codeSection().functionBodyCount()) { "燃料の確かめの位置が、関数の数と合わない" } }
            Transformer(wasm, module, waitImports, yieldImport, originalFunc, checkpoint, externalSuspendTypes, debug, fuelSites, typeOnlyIndirect, perSite, extraRoots).run()
        }

        private inline fun <T> guard(block: () -> T): T = try {
            block()
        } catch (e: WasmLoadException) {
            throw e
        } catch (e: AsyncifyUnsupported) {
            throw e
        } catch (e: RuntimeException) {
            throw AsyncifyUnsupported("変換できない: $e").also { it.initCause(e) }
        } catch (e: StackOverflowError) {
            throw AsyncifyUnsupported("変換できない: 入れ子が深すぎる").also { it.initCause(e) }
        }
    }

    /**
     * [wasm] を読み、予約した名前を使っていないか確かめる（#757。解析と変換は [Prepared] で）。[checkpoint] は読んだ後に 1 回呼ぶ
     *
     * [originalFunc] は、断る理由に書く関数の番号を元のモジュールの番号に戻す（[transform] と同じ。#398）。[Prepared] の解析と変換の既定になる。
     * [fuelSites] は、挿入した燃料の計測コードの位置（[transform] と同じ。#389）
     *
     * @throws WasmLoadException WASM として読めない、予約した名前（[WasmAsync]）をすでに使っている、時間の上限を超えた
     */
    @Throws(WasmLoadException::class)
    fun prepare(wasm: ByteArray, checkpoint: () -> Unit = {}, originalFunc: (Int) -> Int = { it }, fuelSites: FuelSites? = null): Prepared {
        val module = parse(wasm)
        checkpoint()
        checkReserved(module)
        return Prepared(wasm, module, originalFunc, fuelSites)
    }

    /**
     * [wasm] の `call_indirect`・`call_ref` を、参照が取られうる関数で絞れるか（テスト用。#338）。絞れないときは、その理由。
     * 読めないときも黙って型だけの判定に戻る（変換の結果は正しいまま、絞り込みだけが効かなくなる）ので、テストで形ごとに確かめる
     */
    internal fun indirectNarrowing(wasm: ByteArray): IndirectNarrowing {
        val module = parse(wasm)
        return Transformer(wasm, module, emptySet(), null, { it }, {}, emptySet()).indirectNarrowing()
    }

    /** 予約した名前をすでに使っていたら断る（プレイヤーが退避した値や状態を自分で書き換えられてしまう） */
    private fun checkReserved(module: WasmModule) {
        val imports = module.importSection()
        for (i in 0 until imports.importCount()) {
            val imp = imports.getImport(i)
            if (imp.module() == WasmAsync.IMPORT_MODULE && imp.name() in WasmAsync.RESERVED_IMPORTS) {
                val name = "${imp.module()}.${imp.name()}"
                // 画面の理由は、燃料の挿入が断る予約名（FuelInjector）と同じにする（#1333）
                throw WasmLoadException("$name は予約された import", userReason = UserReasons.notAvailable(name))
            }
        }
        val exports = module.exportSection()
        for (i in 0 until exports.exportCount()) {
            if (exports.getExport(i).name() == WasmAsync.STATE_EXPORT) throw WasmLoadException("${WasmAsync.STATE_EXPORT} は予約された export")
        }
    }
}

/** 関数の参照を運べない参照型（i31ref と、null だけの none・nofunc・noextern・noexn。`Transformer.foreignFuncRefs`） */
private val NO_FUNC_REFS = setOf(0x6C, 0x71, 0x72, 0x73, 0x74)

/** [Asyncify.indirectNarrowing] の結果（#338） */
internal enum class IndirectNarrowing {
    /** 参照が取られうる関数で絞れる */
    NARROWED,

    /** 初期値の式を持つテーブルがあるので、すべての関数を取られうるとみなす */
    TABLE_INIT_EXPR,

    /** 要素・グローバル・テーブルのセクションを読めなかったので、すべての関数を取られうるとみなす */
    UNREADABLE,

    /** 関数の番号の範囲を超えた参照があるので、すべての関数を取られうるとみなす */
    OUT_OF_RANGE,
}

/**
 * 待ち点ごとに、巻き直しで要るローカルを数えたもの（テスト用。#338 の「待ち点ごとに退避する集合を分けるか」を測るため。ADR 0329）。
 * [Asyncify.transform] の `perSite` に渡すと、変換した関数ごとに [functions] へ足す。変換の出力は変えない。
 *
 * 待ち点 k で要るものは、元のローカルのうち k の直後で生きているもの（生存解析の値）と、一時ローカルのうち k で巻き直しに要るもの
 * （k の直前でスタックを移したもの（`keep`）、巻き直しでやり直す呼び出しの引数、k を囲む待ち点の構造すべての引数と、その構造の直前の `keep`）の和。
 * 今の変換は、関数ごとにこの和（の上位集合）を 1 つの並びで退避する
 */
internal class PerSiteLiveness {
    /**
     * 変換した関数 1 つ分。
     *
     * @property index 変換した後のモジュールでの、この関数の番号（足す import の分も数える。ランタイムコンパイラが出す JVM のメソッドの名前 `func_<番号>` と対応する）
     * @property instructions 元の命令の数
     * @property saved 今の変換で退避するローカルの数（関数ごとの和）
     * @property sites 待ち点（書き出した止まりうる呼び出しと、畳んだ燃料の確かめ）ごとの、要るローカルの数。書き出した順。
     *   解析が大きすぎて、すべてを退避する関数は `null`
     * @property yieldSite 同じく、その待ち点が燃料切れか
     * @property distinctSets 要るローカルの集合の異なるものの数（同じ集合の待ち点は、1 つの並びにまとめられる）
     * @property distinctValues 異なる集合ごとの大きさの和（分けたときに、積むコードと取り出すコードがそれぞれ出す値の数）
     */
    class Function(
        val index: Int,
        val instructions: Int,
        val saved: Int,
        val sites: IntArray?,
        val yieldSite: BooleanArray,
        val distinctSets: Int,
        val distinctValues: Int,
    )

    val functions: MutableList<Function> = ArrayList()
}

private const val UNWINDING = 1
private const val REWINDING = 2

/** いつも足す import の型の数（`async_push`・`async_pop`・`async_push_site`） */
private const val ADDED_TYPES = 3

/**
 * 生存解析（#338）の大きさの上限: 解析の頂点の数（基本ブロックと、`try_table` の catch 先の節）× ローカル変数の 64 個の組の数。
 * 超えた関数は、すべてのローカルを退避する（今までの形）。1 つのビット集合の配列が 8 MiB（3 本で 24 MiB）になる大きさ。
 * lua.wasm のいちばん大きい関数でも、この 1% 未満。
 *
 * ビット集合のほかに作る配列（頂点ごとの後続など）は、関数の命令の数とバイト数に比例する大きさ（命令ごとに、囲む catch 先の数に比例する配列は作らない）。
 * 基本ブロックの数が上限を超えると決まった時点で、後続の配列を作る前にやめる。組み立てのループでも [Transformer.checkpoint] を呼ぶ（時間の上限。#40）
 */
private const val LIVENESS_LIMIT_WORDS = 1L shl 20

/**
 * 待ち点ごとの参照のローカルの生存（#1092）の大きさの上限: 待ち点の数 × 候補（参照型の元のローカル）の 64 個の組の数。
 * 超えた関数は、待ち点ごとに死んでいる参照を null にしない（#1092 の前の形）。ビット集合で 512 KiB、詰める手間は 2^22 ビット。
 * 1 つの基本ブロックに待ち点がいくつあってもよいので、[LIVENESS_LIMIT_WORDS] の頂点の上限ではこの量は抑えられない
 */
private const val REF_LIVENESS_LIMIT_WORDS = 1L shl 16

/**
 * 巻き戻しの出口で null にするものの量の上限（#1092）: 集合ごとの大きさの和（同じ集合の待ち点はまとめる）と、待ち点 k の範囲の確かめの数 × [DEAD_REFS_RANGE_COST]。
 * 超えた関数は null にしない（#1092 の前の形）。
 *
 * この上限は wasm の大きさでなく、ランタイムコンパイラが出す JVM のメソッドの大きさ（上限 64 KB。超えた関数は Endive がインタプリタに回す。#446）から決める。
 * 1 つの値（`ref.null; local.set`）は wasm で約 4 バイト、JVM でも数バイトで、待ち点ごとに死んでいる集合が違う関数（参照が順に死んでいく直線的な形。集合の和は
 * およそ 待ち点の数² / 2）は、この和がそのまま足す量になる。手元の測定（`AsyncifyGcTest`）では、待ち点 200 個・参照のローカル 200 個（和 約 2 万）の関数が
 * #1092 の前はコンパイルできたのに、足した後は JVM のメソッドの上限を超えてインタプリタに回った（100 個・和 約 5 千は超えない）。
 * 元の関数の本体の分の余裕を見て、超えた形の 1/10 ほどの 2^11 にした。仮の値（#251）
 */
private const val DEAD_REFS_LIMIT = 1L shl 11

/**
 * 待ち点 k の範囲の確かめ 1 つ（`local.get k; i32.const; i32.sub; i32.const; i32.le_u` と分岐。wasm で約 10 バイト）を、
 * null にする値 1 つ（`ref.null; local.set`。約 4 バイト）の何個分と数えるか（#1092。[DEAD_REFS_LIMIT]）
 */
private const val DEAD_REFS_RANGE_COST = 2L

/** [AsyncifyDebug.POISON_UNSAVED] で、戻さないローカルに入れる値 */
private const val POISON = 0x5EADBEEF5EADBEEFL

private const val I32 = 0x7F
private const val I64 = 0x7E
private const val F32 = 0x7D
private const val F64 = 0x7C
private const val V128 = 0x7B
private const val BOT = -1

/** anyref（参照の退避の import の型。#1059） */
private const val ANYREF = 0x6E

/** 参照の退避先に積む抽象ヒープ型（any・eq・i31・struct・array・none と extern・noextern。#1059） */
private val STORED_HEAP_TYPES = setOf(0x6E, 0x6D, 0x6C, 0x6B, 0x6A, 0x71, 0x6F, 0x72)

/** funcref（関数の参照の退避の import の型。#1090） */
private const val FUNCREF = 0x70

/** 関数の参照の退避（[WasmAsync.PUSH_FUNC]）で i64 の並びに積む抽象ヒープ型（func・nofunc。#1090） */
private val FUNC_HEAP_TYPES = setOf(0x70, 0x73)

/** exnref（例外の参照の退避の import の型。#1174） */
private const val EXNREF = 0x69

private fun isRef(t: Int) = t != I32 && t != I64 && t != F32 && t != F64 && t != V128 && t != BOT

/*
 * 値の型の番号（#1059）。数値と、null を許す抽象ヒープ型の参照（略記のバイト。funcref = 0x70 など）は WASM のバイナリの 1 バイトの番号。
 * null を許さない抽象ヒープ型の参照（`(ref any)` など）は [NON_NULL_ABS] に略記のバイトを足したもの、型の番号の参照
 * （`(ref null? $t)`）は [TYPED] からの符号化（[typedRef]）。照合の鍵（[Asyncify.Signature]・[hierarchy]）には [coarse] で落とす
 */

/** null を許さない抽象ヒープ型の参照の印（下の 8 ビットが略記のバイト） */
private const val NON_NULL_ABS = 0x1000

/** 型の番号の参照の始まり（`TYPED + 型の番号 × 2 + null を許すなら 1`） */
private const val TYPED = 0x10000

private fun typedRef(idx: Int, nullable: Boolean): Int = TYPED + (idx shl 1) + if (nullable) 1 else 0

private fun isTyped(t: Int) = t >= TYPED

private fun typeIndexOf(t: Int) = (t - TYPED) ushr 1

private fun isNonNullAbs(t: Int) = t in NON_NULL_ABS until NON_NULL_ABS + 0x100

/** null を許さない参照か */
private fun isNonNull(t: Int) = isNonNullAbs(t) || (isTyped(t) && (t - TYPED) and 1 == 0)

/** 同じヒープ型の、null を許す参照（数値と、null を許すものはそのまま） */
private fun nullable(t: Int): Int = when {
    isNonNullAbs(t) -> t and 0xFF
    isTyped(t) -> t or 1
    else -> t
}

/** 同じヒープ型の、null を許さない参照（`ref.as_non_null`・`br_on_null`）。型を追えない値は変えない */
private fun nonNull(t: Int): Int = when {
    t == BOT -> t
    isTyped(t) -> t and 1.inv()
    t in 0x69..0x74 -> NON_NULL_ABS or t
    else -> t
}

/** 照合の鍵の型（#937）。型の番号の参照と null を許さない参照は、#1059 の前と同じく追えない型（[BOT]）にまとめる */
private fun coarse(t: Int): Int = if (t >= NON_NULL_ABS) BOT else t

private fun exact(v: ValType): Int {
    val op = v.opcode()
    // Endive は funcref などの略記を (ref null <抽象ヒープ型>) で持つ。抽象ヒープ型の番号は「略記のバイト - 0x80」
    if (op == 0x63 || op == 0x64) {
        val ti = v.typeIdx()
        return if (ti < 0) {
            val b = ti + 0x80
            if (op == 0x63) b else NON_NULL_ABS or b
        } else {
            typedRef(ti, op == 0x63)
        }
    }
    return op
}

/** ヒープ型（sleb の値。負なら抽象ヒープ型、0 以上なら型の番号）の参照の型 */
private fun heapRef(heapType: Long, nullable: Boolean): Int = if (heapType >= 0) {
    typedRef(heapType.toInt(), nullable)
} else {
    val b = (heapType + 0x80).toInt()
    if (nullable) b else NON_NULL_ABS or b
}

/** 値の型 [t] をバイナリに書く（ローカルの宣言・ブロックの型・足す型） */
private fun Sink.valType(t: Int) {
    when {
        isNonNullAbs(t) -> {
            u8(0x64)
            u8(t and 0xFF)
        }
        isTyped(t) -> {
            u8(if ((t - TYPED) and 1 == 1) 0x63 else 0x64)
            sleb(typeIndexOf(t).toLong())
        }
        t == BOT -> throw AsyncifyUnsupported("型を追えない値（内部の印 $t）の型は書けない")
        else -> u8(t)
    }
}

/** 参照の型 [t] のヒープ型をバイナリに書く（`ref.null`・`ref.cast`） */
private fun Sink.heapType(t: Int) {
    if (isTyped(t)) sleb(typeIndexOf(t).toLong()) else u8(t and 0xFF)
}

private class Sig(val params: List<Int>, val results: List<Int>)

/**
 * 待ち点ごとの、参照のローカルの直後の生存（#1092）。[cand] は候補（参照型の元のローカルの番号の小さい順）、[at] は待ち点の命令ごとの、
 * 候補の中の番号のビット集合（大きさの上限を超えたら `null`）
 */
private class RefLiveness(val cand: IntArray) {
    val words = (cand.size + 63) ushr 6
    var at: java.util.IdentityHashMap<AnnotatedInstruction, LongArray>? = java.util.IdentityHashMap()
}

/**
 * 巻き戻しの出口で null にするローカル（#1092）。[sets] の j 番の集合は、[ranges] の j 番の待ち点 k の範囲（`[lo0, hi0, lo1, hi1, …]`。両端を含む）で null にする
 */
private class DeadRefs(val sets: List<IntArray>, val ranges: List<IntArray>)

/** [hierarchy] で、どの参照の位置にも合うことを表す印（追えない参照型 [BOT] と、知らない参照型） */
private const val WILD_REF = -2

/**
 * 値の型を、構造の照合（#937。`Transformer.externalMatch`）の鍵にする。数値はそのまま、参照は階層の先頭
 * （anyref・funcref・externref・exnref）にまとめる。部分型は同じ階層の中にしかない（`ValType.heapTypeSubtype`）
 */
private fun hierarchy(t: Int): Int = when (t) {
    I32, I64, F32, F64, V128 -> t
    // any・eq・i31・struct・array・none
    0x6E, 0x6D, 0x6C, 0x6B, 0x6A, 0x71 -> 0x6E
    // func・nofunc
    0x70, 0x73 -> 0x70
    // extern・noextern
    0x6F, 0x72 -> 0x6F
    // exn・noexn
    0x69, 0x74 -> 0x69
    else -> WILD_REF
}

private fun Pair<List<Int>, List<Int>>.hasWild() = WILD_REF in first || WILD_REF in second

/**
 * [hierarchy] の鍵の形。参照の位置（階層と [WILD_REF]）をすべて [WILD_REF] にまとめ、引数・結果の数と数値の位置だけを残す。
 * [WILD_REF] は参照の位置にだけ合うので、形が同じことは、片方が [WILD_REF] を持つ鍵どうしが合いうるための必要条件になる
 */
private fun shape(k: Pair<List<Int>, List<Int>>): Pair<List<Int>, List<Int>> {
    fun refs(x: List<Int>) = x.map { if (isRefKey(it)) WILD_REF else it }
    return refs(k.first) to refs(k.second)
}

private fun isRefKey(t: Int) = t != I32 && t != I64 && t != F32 && t != F64 && t != V128

/** 関数の本体の木。葉は命令、枝は block・loop・if・try_table */
private sealed class Node

private class Leaf(val ins: AnnotatedInstruction) : Node()

private class Struct(
    val open: AnnotatedInstruction,
    val body: List<Node>,
    val els: List<Node>?,
) : Node()

private class TypeStack(initial: List<Int> = emptyList()) {
    val types = ArrayList(initial)
    var unreachable = false

    fun push(t: Int) {
        types += t
    }

    fun pop(): Int = if (types.isEmpty()) {
        if (!unreachable) throw AsyncifyUnsupported("命令の型を追えない（スタックが空なのに取り出した）")
        BOT
    } else {
        types.removeAt(types.size - 1)
    }

    fun pop(n: Int) = repeat(n) { pop() }

    fun kill() {
        types.clear()
        unreachable = true
    }
}

private class Transformer(
    private val wasm: ByteArray,
    private val module: WasmModule,
    private val asyncImports: Set<String>,
    yieldImport: String?,
    private val originalFunc: (Int) -> Int,
    private val checkpoint: () -> Unit,
    /** モジュールの外から止まりうるとみなす関数の型（#757。[Asyncify.Prepared.transform]） */
    private val externalSuspendTypes: Set<Asyncify.Signature> = emptySet(),
    private val debug: AsyncifyDebug = AsyncifyDebug.NONE,
    /** 挿入した燃料の計測コードの位置（#389）。`null` なら課金を変えない */
    private val fuelSites: FuelSites? = null,
    /** テスト用（#338）: `call_indirect`・`call_ref` を、参照が取られうるかを見ずに型だけで絞る（前の解析。測って比べるため）。本番は `false` */
    private val typeOnlyIndirect: Boolean = false,
    /** テスト用（#338）: 待ち点ごとに巻き直しで要るローカルを数える。出力は変えない */
    private val perSite: PerSiteLiveness? = null,
    /** テスト用（#1262）: 止まりうる関数の起点に足す定義済みの関数（import を除いた番号）。本番は `null` */
    private val extraRoots: ((definedIndex: Int) -> Boolean)? = null,
) {
    private val importedFuncs: Int
    private val funcSigs = ArrayList<Sig>()

    /** 関数の番号 → その型の番号（import は宣言した型。#937。宣言した上位の型をたどるのに使う） */
    private val funcTypeIdx = ArrayList<Int>()
    /**
     * 型の番号（rec グループを平らにした番号）→ 関数の型。struct・array の型（GC の提案）は `null`（#891）。
     * 型そのものでは断らない（止まりうる関数がなければ、型は使わない）。関数の型として引いたときだけ断る（[typeSig]）
     */
    private val typeSigs = ArrayList<Sig?>()

    /** [typeSigs] の、型を [coarse] に落とす前のもの（#1059。型の追跡と、書き出す型に使う） */
    private val exactTypeSigs = ArrayList<Sig?>()

    /** 関数の番号 → その型（[exactTypeSigs] の。#1059） */
    private val exactFuncSigs = ArrayList<Sig>()

    /**
     * 型の番号 → struct のフィールドの型（`struct.get` が積む型。i8・i16 は i32）。struct の型でなければ `null`（#1059）。
     * 命令ごとに Endive の型を引き直さないよう、型のセクションから 1 回だけ作る
     */
    private val structFields = ArrayList<IntArray?>()

    /** 型の番号 → array の要素の型（`array.get` が積む型。i8・i16 は i32）。array の型でなければ [BOT]（#1059） */
    private val arrayElems = ArrayList<Int>()

    /** 関数の型として番号 [idx] の型を引く。関数の型でなければ断る（正しいモジュールでは起きない。検証が先に断る） */
    private fun typeSig(idx: Int): Sig =
        typeSigs.getOrNull(idx) ?: throw AsyncifyUnsupported(
            if (idx in typeSigs.indices) "型 $idx は関数の型でない（GC の提案の struct・array の型）" else "型 $idx がない",
        )

    /** [typeSig] の、型を落とす前のもの（#1059） */
    private fun exactSig(idx: Int): Sig =
        exactTypeSigs.getOrNull(idx) ?: throw AsyncifyUnsupported(
            if (idx in exactTypeSigs.indices) "型 $idx は関数の型でない（GC の提案の struct・array の型）" else "型 $idx がない",
        )

    private fun Sig.coarse() = Sig(params.map(::coarse), results.map(::coarse))
    private val globalTypes = ArrayList<Int>()
    private val tableTypes = ArrayList<Int>()
    private val tagSigs = ArrayList<Sig>()
    private val asyncFuncs = HashSet<Int>()

    /**
     * 参照の退避先（[WasmAsync.PUSH_REF]）に積める参照の型か（#1059）。any の階層（struct・array・eq・i31・any・none と、struct・array の型の番号）と
     * extern の階層（`any.convert_extern` で anyref にして積む。Endive では同じ Object のまま）。関数の参照（long で運ぶので、この口では運べない）は
     * [storesFunc] の口で、exnref は [storesExn] の口で退避する
     */
    private fun storesRef(t: Int): Boolean = if (isTyped(t)) {
        typeIndexOf(t) in exactTypeSigs.indices && exactTypeSigs[typeIndexOf(t)] == null
    } else {
        isRef(t) && (t and 0xFF) in STORED_HEAP_TYPES
    }

    /**
     * 関数の参照の退避（[WasmAsync.PUSH_FUNC]・[WasmAsync.POP_FUNC]。#1090）で退避する参照の型か。func の階層（funcref・nofunc と、関数の型の番号）。
     * ホストが関数の番号を i64 の並びに積む（0 = null、番号 + 1）ので、参照の並び（[storesRef]）にも GC の数え直しの根にも入らない
     */
    private fun storesFunc(t: Int): Boolean = if (isTyped(t)) {
        typeIndexOf(t) in exactTypeSigs.indices && exactTypeSigs[typeIndexOf(t)] != null
    } else {
        isRef(t) && (t and 0xFF) in FUNC_HEAP_TYPES
    }

    /**
     * 例外の参照の退避（[WasmAsync.PUSH_EXN]・[WasmAsync.POP_EXN]。#1174）で退避する参照の型か。exnref（`(ref null exn)`・`(ref exn)`）。
     * exn の階層は any の階層に変えられない（`any.convert_extern` に当たる命令がない）ので、[storesRef] の口には通せず、別の import にする。
     * 参照そのものは [storesRef] と同じホストの参照の並びに積む。noexn（いつも null）は今までどおり null だけを退避する
     */
    private fun storesExn(t: Int): Boolean = !isTyped(t) && isRef(t) && (t and 0xFF) == EXNREF

    /** i64 の並びに印（0 = null、1 = 参照の並びに積んだ）を積んで退避する参照の型か（[storesRef] と [storesExn]） */
    private fun storesMarked(t: Int): Boolean = storesRef(t) || storesExn(t)

    /** [t] を印で積む import を足すと決めたか（[refStack]・[exnStack]。1 回目の書き換えでは `false`） */
    private fun markedStack(t: Int): Boolean = if (storesExn(t)) exnStack else refStack && storesRef(t)

    /** extern の階層の参照か（積むときに `any.convert_extern`、戻すときに `extern.convert_any` を挟む） */
    private fun isExternRef(t: Int): Boolean = !isTyped(t) && isRef(t) && ((t and 0xFF) == 0x6F || (t and 0xFF) == 0x72)

    /** ストレージの型（struct のフィールド・array の要素）を、取り出したときの値の型にする（i8・i16 は i32） */
    private fun storage(f: FieldType): Int = f.storageType().valType()?.let(::exact) ?: I32

    /** 止まりうる関数（元の番号） */
    private val suspendable = HashSet<Int>()

    private val pushFunc: Int
    private val popFunc: Int
    private val pushSiteFunc: Int
    private val stateGlobal: Int

    /** 燃料切れの import（`yieldImport`）の番号。なければ -1 */
    private val yieldFunc: Int

    /** 足す [WasmAsync.FUEL] の import の番号（[yieldFunc] がなければ -1） */
    private val asyncFuelFunc: Int

    /** [yieldFunc] の型の番号（足す import に使う） */
    private val yieldType: Int

    /** いつも足す import（`async_push`・`async_pop`・`async_push_site` と、あれば `async_fuel`）の数 */
    private val baseShift: Int

    /** 定義済みの関数の番号のずれ（足す import の数。参照・関数の参照の退避の import を足すと決めたら、それぞれ 2 増える。[run]） */
    private var shift: Int

    /**
     * 参照の退避の import（[WasmAsync.PUSH_REF]・[WasmAsync.POP_REF]。#1059）を足すか。止まりうる関数が、any・extern の階層の参照のローカルを
     * 退避するときだけ足す（[run] が、足さずに書き換えてみて決める）。足さないモジュール（lua.wasm・標準 OS など）の出力は変わらない
     */
    private var refStack = false

    /**
     * 関数の参照の退避の import（[WasmAsync.PUSH_FUNC]・[WasmAsync.POP_FUNC]。#1090）を足すか。[refStack] と同じく、止まりうる関数が func の階層の
     * 参照のローカルを退避するときだけ足す。参照の退避の import の後に並ぶ
     */
    private var funcStack = false

    /** [WasmAsync.PUSH_REF] の import の番号（[refStack] のときだけ使う）。[WasmAsync.POP_REF] は次の番号 */
    private val pushRefFunc: Int

    /** [WasmAsync.PUSH_FUNC] の import の番号（[funcStack] のときだけ使う）。[WasmAsync.POP_FUNC] は次の番号。import の番号の付け方は、ここと [shift] だけで決める */
    private val pushFuncFunc: Int get() = pushRefFunc + if (refStack) 2 else 0

    /**
     * 巻き直しの型の比べの燃料の import（[WasmAsync.REWIND_COST]。#1155）を足すか。巻き直しの入口の `ref.cast` の比べの燃料
     * （[FunctionRewriter.rewrite] の `rewindCost`）が 0 でない関数があるときだけ足す。そういう関数は具体的な型の参照のローカルを退避するので、
     * 参照・関数の参照の退避の import と同じ 2 回目の書き換えで決まる。関数の参照の退避の import の後に並ぶ
     */
    private var rewindCostImport = false

    /** [WasmAsync.REWIND_COST] の import の番号（[rewindCostImport] のときだけ使う） */
    private val rewindCostFunc: Int get() = pushFuncFunc + if (funcStack) 2 else 0

    /**
     * 例外の参照の退避の import（[WasmAsync.PUSH_EXN]・[WasmAsync.POP_EXN]。#1174）を足すか。[refStack] と同じく、止まりうる関数が exnref の
     * ローカルを退避するときだけ足す。巻き直しの型の比べの燃料の import の後に並ぶ（足さないモジュールの import の番号を変えない）
     */
    private var exnStack = false

    /** [WasmAsync.PUSH_EXN] の import の番号（[exnStack] のときだけ使う）。[WasmAsync.POP_EXN] は次の番号 */
    private val pushExnFunc: Int get() = rewindCostFunc + if (rewindCostImport) 1 else 0

    /**
     * 型の比べの段の数（#1155。巻き直しの入口の `ref.cast` の見込み）。燃料の挿入と同じ [TypeComparePlan.compareSteps]（#1160。`cmp` を字句で
     * 細かくした、失敗する比べも抑える上界。燃料の挿入の `ref.cast` と同じ式にそろえる）で、
     * `ModuleLimits` によらない上限でバイト列だけから作る。変換の入力（挿入の後）の型の表で作る（変換が足す型は後ろに並ぶので、元の型の番号は変わらない）。
     * 具体的な型の参照のローカルを退避する関数があるときだけ作る（lua.wasm・標準 OS の読み込みを重くしない）
     */
    private val typeCompare: TypeComparePlan by lazy { TypeComparePlan(module) }

    /** テーブルの番号 → import か export したテーブルか（#757。中身をほかのモジュールが入れられる） */
    private val sharedTables = ArrayList<Boolean>()

    init {
        val types = module.typeSection()
        // 型の番号は rec グループを平らにした番号なので、rec グループの数（typeCount）ではなく、平らにした数まで読む（#891）
        for (i in 0 until types.subTypeCount()) {
            val comp = types.getSubType(i).compType()
            val t = comp.funcType()
            val exactSig = t?.let { Sig(it.params().map(::exact), it.returns().map(::exact)) }
            exactTypeSigs += exactSig
            typeSigs += exactSig?.coarse()
            structFields += comp.structType()?.let { s -> s.fieldTypes().let { f -> IntArray(f.size) { storage(f[it]) } } }
            arrayElems += comp.arrayType()?.let { storage(it.fieldType()) } ?: BOT
        }
        val imports = module.importSection()
        var nf = 0
        var yf = -1
        var yt = -1
        for (i in 0 until imports.importCount()) {
            val imp = imports.getImport(i)
            // 関数でない import は、番号の空間（グローバル・テーブル・タグ）に先に並ぶ。メモリは型の追跡に関わらない（#384）
            when (imp) {
                is GlobalImport -> globalTypes += exact(imp.type())
                is TableImport -> {
                    tableTypes += exact(imp.entryType())
                    sharedTables += true
                }
                is TagImport -> tagSigs += exactSig(imp.tagType().typeIdx())
            }
            if (imp !is FunctionImport) continue
            val full = "${imp.module()}.${imp.name()}"
            if (full in asyncImports) asyncFuncs += nf
            if (full == yieldImport) {
                val s = typeSig(imp.typeIndex())
                if (s.params != listOf(I64) || s.results != listOf(I64)) throw AsyncifyUnsupported("燃料切れの import $full の型が (i64) -> (i64) でない")
                yf = nf
                yt = imp.typeIndex()
            }
            funcSigs += typeSig(imp.typeIndex())
            exactFuncSigs += exactSig(imp.typeIndex())
            funcTypeIdx += imp.typeIndex()
            nf++
        }
        importedFuncs = nf
        yieldFunc = if (yf in asyncFuncs) -1 else yf
        yieldType = yt
        val fs = module.functionSection()
        for (i in 0 until fs.functionCount()) {
            funcSigs += typeSig(fs.getFunctionType(i))
            exactFuncSigs += exactSig(fs.getFunctionType(i))
            funcTypeIdx += fs.getFunctionType(i)
        }
        val gs = module.globalSection()
        for (i in 0 until gs.globalCount()) globalTypes += exact(gs.getGlobal(i).valueType())
        val ts = module.tableSection()
        for (i in 0 until ts.tableCount()) {
            tableTypes += exact(ts.getTable(i).elementType())
            sharedTables += false
        }
        val es = module.exportSection()
        for (i in 0 until es.exportCount()) {
            val e = es.getExport(i)
            val t = e.index()
            if (e.exportType() == ExternalType.TABLE && t < sharedTables.size) sharedTables[t] = true
        }
        module.tagSection().ifPresent { tags -> tags.types().forEach { tagSigs += exactSig(it.typeIdx()) } }
        pushFunc = importedFuncs
        popFunc = importedFuncs + 1
        pushSiteFunc = importedFuncs + 2
        asyncFuelFunc = if (yieldFunc >= 0) importedFuncs + 3 else -1
        baseShift = if (yieldFunc >= 0) 4 else 3
        shift = baseShift
        pushRefFunc = importedFuncs + baseShift
        stateGlobal = globalTypes.size
    }

    /**
     * 止まりうる関数の型（引数と結果の並び）と、その型が宣言した上位の型（`sub`）を推移的にたどった型の並び（#937）。
     * Endive の `call_indirect` は、表の関数が同じインスタンスのものなら、関数の型が呼び出しの型と同じか、宣言した部分型
     * （上位の型をたどる各段で、rec グループをまたいだ構造の同値も含む）のときに呼ぶ（`ValType.heapTypeSubtype`）。
     * `call_ref` の参照も、静的な型の部分型の関数を指す。そのため、呼び出しの型が、止まりうる関数の型か、その上位の型の
     * どれかと並びが同じなら止まりうるとみなす（並びの一致は構造の同値より粗いので、安全側に含まれる）。
     * import した関数も、表には自分のインスタンスの関数として入り、宣言した import の型で照合されるので、同じ扱いにする
     *
     * 入れるのは、参照が取られうる止まりうる関数（[referencedFuncs]）の型だけ（#338）。参照が取られない関数は、テーブルにも
     * 関数の参照にも入らないので、`call_indirect`・`call_ref` からは呼ばれない
     */
    private val suspendTypes = HashSet<Pair<List<Int>, List<Int>>>()

    /** [suspendTypes] に入れた型の番号（同じ型と上位の型を何度もたどらない） */
    private val suspendTypeIdx = HashSet<Int>()

    /** 型の番号 [idx] と、その宣言した上位の型をすべて [suspendTypes] に入れる（#937）。新しく入った並びごとに [added] を呼ぶ */
    private inline fun addSuspendType(idx: Int, added: (Pair<List<Int>, List<Int>>) -> Unit) {
        val types = module.typeSection()
        val pending = ArrayList<Int>()
        pending += idx
        while (pending.isNotEmpty()) {
            val i = pending.removeAt(pending.size - 1)
            // 上位の型の非循環は、読み込みの前の ModulePrescan（TypeCosts）が「親は自分より前の型」で保証する（#1038。Endive 1.2.0 の検証は
            // 同じ rec グループの前向きの親・自分自身も受け付けるので保証しない）。上限なしの読み込みでも止まるよう、同じ型を 2 度たどらない集合で守る
            if (!suspendTypeIdx.add(i)) continue
            // 関数の型の上位は関数の型（検証が保証する）。struct・array（null）は飛ばす
            typeSigs.getOrNull(i)?.let { t -> (t.params to t.results).let { if (suspendTypes.add(it)) added(it) } }
            if (i in 0 until types.subTypeCount()) types.getSubType(i).typeIdx().forEach { pending += it }
        }
    }

    /**
     * 型の番号 → 外の型（[externalSuspendTypes]）のどれかと構造で合いうるか（#937）。
     * 表の関数がほかのインスタンスのものなら、Endive は構造で照合する（`FunctionType.matches`。引数は反変、結果は共変で、
     * 参照の位置は部分型で比べる。`sub` の宣言は要らない）。ここでは保守的に、引数・結果の数が同じで、数値の位置は同じ型、
     * 参照の位置は同じ階層（any・func・extern・exn）なら合いうるとみなす（[hierarchy]）。追えない参照型（[BOT]）と知らない参照型は、
     * どの参照の位置にも合う。外の型は解析の間に変わらないので、最初に引いたときに 1 回だけ作る
     *
     * 照合は、型ごとに集合を 1、2 回引くだけにする（型の数 + 外の型の数に比例。型の数の上限はモジュールごとに 100,000）。
     * 追えない参照型を、呼び出し側か外の型のどちらかが持つときは、階層を比べずに形（[shape]。数と数値の位置）だけで合いうるとみなす。
     * 階層まで比べると、追えない側の型の 1 つごとに相手をすべてなめることになり、最悪で両者の数の積になるため。
     * 形だけの照合は階層の照合より粗いので、安全側（止まりうる側）に含まれる
     */
    private val externalMatch: BooleanArray by lazy {
        val exact = HashSet<Pair<List<Int>, List<Int>>>()
        // 外の型の形。追えない参照型を含むものと、すべての外の型
        val wildShapes = HashSet<Pair<List<Int>, List<Int>>>()
        val allShapes = HashSet<Pair<List<Int>, List<Int>>>()
        for (s in externalSuspendTypes) {
            val k = s.params.map(::hierarchy) to s.results.map(::hierarchy)
            if (k.hasWild()) wildShapes += shape(k) else exact += k
            allShapes += shape(k)
        }
        BooleanArray(typeSigs.size) { i ->
            val t = typeSigs[i]
            if (t == null) {
                false
            } else {
                val k = t.params.map(::hierarchy) to t.results.map(::hierarchy)
                if (k.hasWild()) shape(k) in allShapes else k in exact || shape(k) in wildShapes
            }
        }
    }

    private fun indirectMaySuspend(ins: AnnotatedInstruction): Boolean {
        val sig = typeSig(ins.operand(0).toInt())
        return sig.params to sig.results in suspendTypes || externallyMaySuspend(ins)
    }

    /** `call_indirect`・`call_ref` が、外の型（[externalSuspendTypes]）に当たって止まりうるか（#757・#937）。解析の途中で変わらない */
    private fun externallyMaySuspend(ins: AnnotatedInstruction): Boolean {
        val idx = ins.operand(0).toInt()
        if (externalSuspendTypes.isEmpty() || !externalMatch[idx]) return false
        // 外の型は、中身をほかのモジュールが入れられるもの（import・export したテーブル、関数の参照）にだけ当てる（#757）。
        // ほかのモジュールの関数の参照が入りうる形のモジュールでは、import も export もしていないテーブルにも入れられる
        // （[foreignFuncRefs]）ので、どのテーブルにも当てる
        return when (ins.opcode()) {
            OpCode.CALL_INDIRECT, OpCode.RETURN_CALL_INDIRECT -> foreignFuncRefs || sharedTables.getOrElse(ins.operand(1).toInt()) { true }
            else -> true
        }
    }

    /**
     * ほかのモジュールの関数の参照が、モジュールの中に入りうる形か（#757）。次のどれかなら `true`:
     * import・export したテーブルがある（`table.get`・`table.copy` で、import も export もしていないテーブルに移せる）、
     * funcref のグローバルを import・export している、import・export した関数の引数・結果に funcref がある（`table.set` で入れられる）、
     * funcref を運ぶタグがある（例外の値で渡せる）。型を追えない参照型（[BOT]）は funcref かもしれないので、同じく `true` にする。
     * funcref 以外の参照型（anyref・eqref・structref・arrayref・externref・exnref）も、funcref のフィールドを持つ struct・array
     * （externref は `any.convert_extern` で戻したもの、exnref は `try_table` で取り出した例外の値）を運べる（`ref.cast` → `struct.get` →
     * `table.set` で、import も export もしていないテーブルに入れられる）ので `true` にする（#338。参照が取られない関数を外したので、
     * 外から入る参照はここで全部拾う必要がある）。中身を持てない i31ref と、null だけの型（none・nofunc・noextern・noexn）だけは外す。
     * 参照が入りうるかだけを見る（テーブルへの命令の流れは追わない）ので、実際には入らなくても `true` になることがある
     * （そのときは止まりうるとみなす関数が増えるだけで、変換は正しい）
     */
    private val foreignFuncRefs: Boolean by lazy {
        fun mayHoldFunc(t: Int) = t == BOT || (isRef(t) && t !in NO_FUNC_REFS)
        fun sigMayHoldFunc(s: Sig) = s.params.any(::mayHoldFunc) || s.results.any(::mayHoldFunc)
        if (sharedTables.any { it }) return@lazy true
        if (tagSigs.any(::sigMayHoldFunc)) return@lazy true
        // import したグローバルは、グローバルの番号の先頭に並ぶ
        var importedGlobals = 0
        for (i in 0 until module.importSection().importCount()) {
            if (module.importSection().getImport(i) is GlobalImport) importedGlobals++
        }
        if ((0 until importedGlobals).any { mayHoldFunc(globalTypes[it]) }) return@lazy true
        // import した関数の型
        if ((0 until importedFuncs).any { sigMayHoldFunc(funcSigs[it]) }) return@lazy true
        val es = module.exportSection()
        (0 until es.exportCount()).map { es.getExport(it) }.any { e ->
            when (e.exportType()) {
                ExternalType.GLOBAL -> mayHoldFunc(globalTypes[e.index()])
                ExternalType.FUNCTION -> sigMayHoldFunc(funcSigs[e.index()])
                else -> false
            }
        }
    }

    /** 止まりうる関数を求め、export の名前と型を返す（書き換えない。#757） */
    fun analysis(): Asyncify.Analysis {
        analyze(bodies())
        val es = module.exportSection()
        val names = LinkedHashSet<String>()
        for (i in 0 until es.exportCount()) {
            val e = es.getExport(i)
            if (e.exportType() == ExternalType.FUNCTION && e.index() in suspendable) names += e.name()
        }
        val types = suspendable.mapTo(LinkedHashSet()) { Asyncify.Signature(funcSigs[it].params, funcSigs[it].results) }
        return Asyncify.Analysis(names, types)
    }

    private fun remap(idx: Long): Long = if (idx >= importedFuncs) idx + shift else idx

    private fun bodies(): List<List<AnnotatedInstruction>> =
        (0 until module.codeSection().functionBodyCount()).map { module.codeSection().getFunctionBody(it).instructions() }

    /**
     * 止まりうる関数（[suspendable]）を求める。止まりうる import から、呼ぶ側へ逆向きにたどる（#338）:
     * 直接の呼び出し（`call`・`return_call`）は呼ばれる側から呼ぶ側への辺で、`call_indirect`・`call_ref` とその末尾呼び出しは、
     * 呼び出しの型の並びが [suspendTypes] に入ったときに止まりうる。外の型に当たるもの（[externallyMaySuspend]）は最初から止まりうる。
     * 各関数は一度だけ作業リストに入り、各辺は一度だけたどるので、命令の数と関数の数に比例する時間で終わる
     * （前は答えが変わらなくなるまで全部の本体をなめ直したので、呼び出しの鎖が長いと「関数の数 × 命令の数」になった）。
     * 本体をなめる間は、関数ごとに [checkpoint] を呼ぶ（時間の上限。#40）。
     * 答え（最小の不動点）はたどる順に依らないので、出力は決定的
     */
    private fun analyze(bodies: List<List<AnnotatedInstruction>>) {
        if (asyncFuncs.isEmpty() && externalSuspendTypes.isEmpty() && extraRoots == null) return
        val referenced = if (typeOnlyIndirect) null else referencedFuncs(bodies)
        referencedSet = referenced
        // 呼ばれる関数 → 呼ぶ関数。呼び出しの型の並び → その型の `call_indirect`・`call_ref` を持つ関数
        val callers = HashMap<Int, ArrayList<Int>>()
        val indirect = HashMap<Pair<List<Int>, List<Int>>, ArrayList<Int>>()
        val work = ArrayDeque<Int>()
        fun mark(f: Int) {
            if (suspendable.add(f)) work += f
        }
        asyncFuncs.forEach(::mark)
        if (extraRoots != null) for (i in bodies.indices) if (extraRoots.invoke(i)) mark(importedFuncs + i)
        for ((i, body) in bodies.withIndex()) {
            checkpoint()
            val f = importedFuncs + i
            for (ins in body) {
                when (ins.opcode()) {
                    OpCode.CALL, OpCode.RETURN_CALL -> callers.getOrPut(ins.operand(0).toInt()) { ArrayList() } += f
                    OpCode.CALL_INDIRECT, OpCode.CALL_REF, OpCode.RETURN_CALL_INDIRECT, OpCode.RETURN_CALL_REF -> {
                        if (externallyMaySuspend(ins)) {
                            mark(f)
                        } else {
                            val sig = typeSig(ins.operand(0).toInt())
                            indirect.getOrPut(sig.params to sig.results) { ArrayList() } += f
                        }
                    }
                    else -> {}
                }
            }
        }
        while (work.isNotEmpty()) {
            val g = work.removeFirst()
            callers.remove(g)?.forEach(::mark)
            if (referenced == null || referenced[g]) {
                addSuspendType(funcTypeIdx[g]) { key -> indirect.remove(key)?.forEach(::mark) }
            }
        }
    }

    /**
     * 参照が取られうる関数（関数の番号 → 取られうるか。#338）。`call_indirect`・`call_ref` で呼ばれうるのは、これらの関数だけ:
     * 要素セグメント（能動・パッシブ・宣言のすべての形の、関数の番号の並びと式の `ref.func`）、グローバルの初期値の `ref.func`、
     * 関数の本体の `ref.func`（Endive の検証が「宣言済みの関数だけ」を確かめていると決めつけず、すべて集める）、export した関数
     * （ほかのモジュールが import して、共有するテーブルや関数の参照に入れられる）。import した関数も、同じ規則で入る。
     * ここで集めるのは、このモジュールの中で作る参照だけ。コンポーネントでほかのモジュールから入る関数の参照（このモジュールが import していて
     * 参照を取っていない関数のものも含む）は、外の型（[externallyMaySuspend]）で止まりうるとみなす。入りうる経路は [foreignFuncRefs] が
     * 型で網羅する（p1 は外の型が空で、ホストは関数の参照を作らない）。
     * 初期値の式を持つテーブル（関数参照の提案）があるとき、または要素・グローバル・テーブルのセクションを読めなければ `null`（すべての関数を取られうるとみなす。前と同じ判定。読めないものは、変換の写しが同じく断る）
     */
    private fun referencedFuncs(bodies: List<List<AnnotatedInstruction>>): BooleanArray? {
        narrowing = IndirectNarrowing.NARROWED
        val referenced = BooleanArray(funcSigs.size)
        var outOfRange = false
        fun mark(idx: Long): Long {
            if (idx in 0 until referenced.size) referenced[idx.toInt()] = true else outOfRange = true
            return idx
        }
        val es = module.exportSection()
        for (i in 0 until es.exportCount()) {
            val e = es.getExport(i)
            if (e.exportType() == ExternalType.FUNCTION) mark(e.index().toLong())
        }
        for (body in bodies) for (ins in body) if (ins.opcode() == OpCode.REF_FUNC) mark(ins.operand(0))
        try {
            for (s in scanSections()) {
                val r = Reader(wasm, s.start, s.end)
                when (s.id) {
                    // 初期値の式を持つテーブル（関数参照の提案の `0x40 0x00` の形）は、式の `ref.func` を追わず、すべてを取られうるとみなす
                    4 -> repeat(r.leb().toInt()) {
                        if (r.u8() == 0x40) {
                            narrowing = IndirectNarrowing.TABLE_INIT_EXPR
                            return null
                        }
                        r.pos--
                        r.copyValType(Sink())
                        val flags = r.u8()
                        r.leb()
                        if (flags and 1 != 0) r.leb()
                    }
                    6 -> repeat(r.leb().toInt()) {
                        val sink = Sink()
                        r.copyValType(sink)
                        r.u8()
                        r.copyConstExpr(sink, ::mark)
                    }
                    9 -> rewriteElements(r, ::mark)
                }
            }
        } catch (e: Exception) {
            narrowing = IndirectNarrowing.UNREADABLE
            return null
        }
        if (outOfRange) {
            narrowing = IndirectNarrowing.OUT_OF_RANGE
            return null
        }
        return referenced
    }

    /** [analyze] が求めた、参照が取られうる関数（`null` ならすべて。#1059 の結果の型の付け替えに使う） */
    private var referencedSet: BooleanArray? = null

    /** 最後の [referencedFuncs] の結果の形（テスト用。#338） */
    private var narrowing = IndirectNarrowing.NARROWED

    /** 参照が取られうる関数で絞れるか、絞れないならその理由（テスト用。#338。[Asyncify.indirectNarrowing]） */
    fun indirectNarrowing(): IndirectNarrowing {
        referencedFuncs(bodies())
        return narrowing
    }

    fun run(): Asyncify.Result {
        val bodies = bodies()
        analyze(bodies)
        // 型を追うのは、書き換える（定義済みの）止まりうる関数だけ。止まりうる import を持っていても、呼ぶ関数がなければ断らない
        val sections = withRequiredSections(scanSections())
        // コードセクションを先に書き換える（multi-value のブロック型に使う型を、型セクションに足すため。#425）
        val codeSection = sections.firstOrNull { it.id == 10 }
        var code = codeSection?.let { rewriteCode(it, bodies) }
        // any・extern の階層の参照（#1059）か func の階層の参照（#1090）を退避する関数があれば、その退避の import を足して書き換え直す
        // （番号がずれるので、全部をやり直す。1 回目の集計と足した型も捨てる）。2 回目でも要るものは変わらない（足すかどうかで出力の形は変わるが、
        // どのローカルを退避するかは変わらない）
        // 巻き直しの型の比べの燃料の import（#1155）と、例外の参照の退避の import（#1174）も、同じ 2 回目の書き換えで足す
        if (needsRefStack || needsFuncStack || needsRewindCost || needsExnStack) {
            refStack = needsRefStack
            funcStack = needsFuncStack
            rewindCostImport = needsRewindCost
            exnStack = needsExnStack
            shift = baseShift + (if (refStack) 2 else 0) + (if (funcStack) 2 else 0) + (if (rewindCostImport) 1 else 0) + (if (exnStack) 2 else 0)
            resetRewriteStats()
            code = rewriteCode(codeSection!!, bodies)
            check(needsRefStack == refStack && needsFuncStack == funcStack && needsRewindCost == rewindCostImport && needsExnStack == exnStack) {
                "2 回目の書き換えで、退避の import の要否が変わった"
            }
        }
        val out = Sink()
        out.bytes(wasm, 0, 8)
        fun emit(id: Int, body: Sink) {
            out.u8(id)
            out.leb(body.size().toLong())
            out.append(body)
        }
        for (s in sections) {
            val r = Reader(wasm, s.start, s.end)

            // 足した空のセクション（[withRequiredSections]）は、要素の数が 0 で中身がない
            fun count(): Long = if (s.empty) 0 else r.leb()
            when (s.id) {
                0 -> if (Reader(wasm, s.start, s.end).name() != "name") emit(0, Sink().also { it.bytes(wasm, s.start, s.end - s.start) })
                1 -> {
                    val n = count()
                    val body = Sink()
                    body.leb(n + ADDED_TYPES + blockTypes.size)
                    body.bytes(wasm, r.pos, s.end - r.pos)
                    // (i64) -> () と () -> (i64) と (i64, i64) -> ()
                    body.u8(0x60); body.leb(1); body.u8(I64); body.leb(0)
                    body.u8(0x60); body.leb(0); body.leb(1); body.u8(I64)
                    body.u8(0x60); body.leb(2); body.u8(I64); body.u8(I64); body.leb(0)
                    // 変換で足した、multi-value のブロック型
                    for (t in blockTypes) {
                        body.u8(0x60)
                        body.leb(t.params.size)
                        t.params.forEach { body.valType(it) }
                        body.leb(t.results.size)
                        t.results.forEach { body.valType(it) }
                    }
                    emit(1, body)
                }
                2 -> {
                    val n = count()
                    val body = Sink()
                    body.leb(n + shift)
                    body.bytes(wasm, r.pos, s.end - r.pos)
                    body.name(WasmAsync.IMPORT_MODULE); body.name(WasmAsync.PUSH); body.u8(0); body.leb(newTypePush)
                    body.name(WasmAsync.IMPORT_MODULE); body.name(WasmAsync.POP); body.u8(0); body.leb(newTypePush + 1)
                    body.name(WasmAsync.IMPORT_MODULE); body.name(WasmAsync.PUSH_SITE); body.u8(0); body.leb(newTypePush + 2)
                    if (asyncFuelFunc >= 0) {
                        body.name(WasmAsync.IMPORT_MODULE); body.name(WasmAsync.FUEL); body.u8(0); body.leb(yieldType)
                    }
                    if (refStack) {
                        body.name(WasmAsync.IMPORT_MODULE); body.name(WasmAsync.PUSH_REF); body.u8(0); body.leb(pushRefType)
                        body.name(WasmAsync.IMPORT_MODULE); body.name(WasmAsync.POP_REF); body.u8(0); body.leb(popRefType)
                    }
                    if (funcStack) {
                        body.name(WasmAsync.IMPORT_MODULE); body.name(WasmAsync.PUSH_FUNC); body.u8(0); body.leb(pushFuncType)
                        body.name(WasmAsync.IMPORT_MODULE); body.name(WasmAsync.POP_FUNC); body.u8(0); body.leb(popFuncType)
                    }
                    if (rewindCostImport) {
                        // 型は async_push と同じ (i64) -> ()
                        body.name(WasmAsync.IMPORT_MODULE); body.name(WasmAsync.REWIND_COST); body.u8(0); body.leb(newTypePush)
                    }
                    if (exnStack) {
                        body.name(WasmAsync.IMPORT_MODULE); body.name(WasmAsync.PUSH_EXN); body.u8(0); body.leb(pushExnType)
                        body.name(WasmAsync.IMPORT_MODULE); body.name(WasmAsync.POP_EXN); body.u8(0); body.leb(popExnType)
                    }
                    emit(2, body)
                }
                6 -> {
                    val n = count()
                    val body = Sink()
                    body.leb(n + 1)
                    repeat(n.toInt()) {
                        r.copyValType(body)
                        body.u8(r.u8())
                        r.copyConstExpr(body, ::remap)
                    }
                    body.u8(I32); body.u8(1); body.u8(0x41); body.sleb(0); body.u8(0x0B)
                    emit(6, body)
                }
                7 -> {
                    val n = count()
                    val body = Sink()
                    body.leb(n + 1)
                    repeat(n.toInt()) {
                        val ns = r.pos
                        r.name()
                        body.bytes(wasm, ns, r.pos - ns)
                        val kind = r.u8()
                        body.u8(kind)
                        val idx = r.leb()
                        body.leb(if (kind == 0) remap(idx) else idx)
                    }
                    body.name(WasmAsync.STATE_EXPORT); body.u8(3); body.leb(stateGlobal)
                    emit(7, body)
                }
                3 -> emit(3, if (retypedFuncs.isEmpty()) Sink().also { it.bytes(wasm, s.start, s.end - s.start) } else rewriteFunctionSection(r))
                8 -> emit(8, Sink().also { it.leb(remap(r.leb())) })
                9 -> emit(9, rewriteElements(r))
                10 -> emit(10, code!!)
                else -> emit(s.id, Sink().also { it.bytes(wasm, s.start, s.end - s.start) })
            }
        }
        return Asyncify.Result(
            out.toByteArray(), bodies.size, instrumented, sites, codeBefore, codeAfter, maxLocals, yieldSites, savedTotal, localsTotal,
            normalRuns, foldedChecks, maxRewindCost,
        )
    }

    /**
     * 結果の型を、null を許す型に替えた関数（#1059。定義済みの関数の番号 → 足した型の番号）。結果が null を許さない参照の止まりうる関数は、
     * 巻き戻しで返すダミーの値を作れないので、参照が取られない（直接の `call` からしか呼ばれない）ものに限って型を替える
     */
    private val retypedFuncs = HashMap<Int, Int>()

    /**
     * 結果の型を null を許す型に替える関数（定義済みの関数の番号。#1059）。止まりうる関数で、結果に null を許さない参照があるもの
     * （参照が取られうるものは書き換えで断る）。書き換える順番に依らず、呼ぶ側が知れるように最初に決める
     */
    private val retypedResultFuncs: Set<Int> by lazy {
        suspendable.filter { it >= importedFuncs && exactFuncSigs[it].results.any(::isNonNull) }.mapTo(HashSet()) { it - importedFuncs }
    }

    /**
     * 引数の型を、null を許す型に替える関数（定義済みの関数の番号。#1059）。止まりうる関数で、引数に null を許さない参照があり、参照が取られないもの
     * （直接の `call` からしか呼ばれない）。巻き直しでは、呼ぶ側が引数を退避せずに null を渡す（呼ばれた側は自分の生きているローカルを戻すので、
     * 引数を読まない）。参照が取られうる関数は替えられないので、呼ぶ側がその引数を退避する（関数の参照も退避できる。#1090）
     */
    private val retypedParamFuncs: Set<Int> by lazy {
        val referenced = referencedSet ?: return@lazy emptySet<Int>()
        suspendable.filter { it >= importedFuncs && !referenced[it] && exactFuncSigs[it].params.any(::isNonNull) }.mapTo(HashSet()) { it - importedFuncs }
    }

    /** 書き換えた止まりうる関数のどれかが、any・extern の階層の参照のローカルを退避する（#1059。[refStack] が `false` の書き換えで数える） */
    private var needsRefStack = false

    /** 書き換えた止まりうる関数のどれかが、func の階層の参照のローカルを退避する（#1090。[funcStack] が `false` の書き換えで数える） */
    private var needsFuncStack = false

    /** 書き換えた止まりうる関数のどれかが、巻き直しの型の比べの燃料を持つ（#1155。[rewindCostImport] が `false` の書き換えで数える） */
    private var needsRewindCost = false

    /** 書き換えた止まりうる関数のどれかが、exnref のローカルを退避する（#1174。[exnStack] が `false` の書き換えで数える） */
    private var needsExnStack = false

    /** [WasmAsync.PUSH_EXN]・[WasmAsync.POP_EXN] の型の番号（[exnStack] のときだけ） */
    private var pushExnType = -1
    private var popExnType = -1

    /** [WasmAsync.PUSH_REF]・[WasmAsync.POP_REF] の型の番号（[refStack] のときだけ） */
    private var pushRefType = -1
    private var popRefType = -1

    /** [WasmAsync.PUSH_FUNC]・[WasmAsync.POP_FUNC] の型の番号（[funcStack] のときだけ） */
    private var pushFuncType = -1
    private var popFuncType = -1

    /** 関数のセクションを写し、型を替えた関数（[retypedFuncs]）の型の番号を差し替える */
    private fun rewriteFunctionSection(r: Reader): Sink {
        val body = Sink()
        val n = r.leb().toInt()
        body.leb(n)
        for (i in 0 until n) {
            val t = r.leb()
            body.leb(retypedFuncs[i]?.toLong() ?: t)
        }
        return body
    }

    /** 書き換え直す前に、1 回目の書き換えの集計と足した型を捨てる（[run]） */
    private fun resetRewriteStats() {
        savedTotal = 0
        localsTotal = 0
        codeBefore = 0
        codeAfter = 0
        instrumented = 0
        sites = 0
        maxLocals = 0
        yieldSites = 0
        normalRuns = 0
        foldedChecks = 0
        maxRewindCost = 0
        perSite?.functions?.clear()
        blockTypes.clear()
        blockTypeIndex.clear()
        retypedFuncs.clear()
        needsRefStack = false
        needsFuncStack = false
        needsRewindCost = false
        needsExnStack = false
        if (refStack) {
            pushRefType = blockTypeIdx(listOf(ANYREF), emptyList())
            popRefType = blockTypeIdx(emptyList(), listOf(ANYREF))
        }
        if (funcStack) {
            pushFuncType = blockTypeIdx(listOf(FUNCREF), emptyList())
            popFuncType = blockTypeIdx(emptyList(), listOf(FUNCREF))
        }
        if (exnStack) {
            pushExnType = blockTypeIdx(listOf(EXNREF), emptyList())
            popExnType = blockTypeIdx(emptyList(), listOf(EXNREF))
        }
    }

    // 変換の集計（[rewriteCode] が数える）
    private var savedTotal = 0
    private var localsTotal = 0
    private var codeBefore = 0
    private var codeAfter = 0
    private var instrumented = 0
    private var sites = 0
    private var maxLocals = 0
    private var yieldSites = 0
    private var normalRuns = 0
    private var maxRewindCost = 0L
    private var foldedChecks = 0

    /** 型セクションの、変換の前からある型の数。足す型の番号はこの後に続く */
    private val typeBase = module.typeSection().subTypeCount()

    /** 足す import（`async_push`・`async_pop`・`async_push_site`）の型の番号。この順に並ぶ（[ADDED_TYPES] 個） */
    private val newTypePush = typeBase

    /** 変換で足す、複数の結果を持つブロック型（multi-value。#425）。足す import の型の後に並ぶ */
    private val blockTypes = ArrayList<Sig>()
    private val blockTypeIndex = HashMap<Pair<List<Int>, List<Int>>, Int>()

    /** 引数が [params]・結果が [results] のブロック型の、型の番号（まだ足していなければ足す） */
    private fun blockTypeIdx(params: List<Int>, results: List<Int>): Int = blockTypeIndex.getOrPut(params to results) {
        blockTypes += Sig(params, results)
        typeBase + ADDED_TYPES + blockTypes.size - 1
    }

    /** コードセクションの中身を書き換える。止まりうる関数は [FunctionRewriter] で、それ以外は番号の付け替えだけ */
    private fun rewriteCode(s: Section, bodies: List<List<AnnotatedInstruction>>): Sink {
        val r = Reader(wasm, s.start, s.end)
        val n = r.leb().toInt()
        val body = Sink()
        body.leb(n)
        for (i in 0 until n) {
            val size = r.leb().toInt()
            val start = r.pos
            val end = start + size
            val f = importedFuncs + i
            checkpoint()
            val fn = Sink()
            if (f in suspendable) {
                val rw: FunctionRewriter
                val stats = try {
                    rw = FunctionRewriter(f, bodies[i], start, end)
                    rw.rewrite(fn)
                } catch (e: AsyncifyUnsupported) {
                    throw AsyncifyUnsupported("止まりうる関数 ${describe(f)} の中: ${e.message}").also { it.initCause(e) }
                }
                instrumented++
                sites += stats.first
                maxLocals = maxOf(maxLocals, stats.second)
                yieldSites += rw.yieldSites
                normalRuns += rw.normalRuns
                foldedChecks += rw.foldedChecks
            } else {
                copyPlainFunction(bodies[i], start, end, fn)
            }
            codeBefore += size
            codeAfter += fn.size()
            body.leb(fn.size())
            body.append(fn)
            r.pos = end
        }
        return body
    }

    /** エラーメッセージ用の関数の呼び方（元のモジュールの番号（[originalFunc]）と、あれば export の名前） */
    private fun describe(f: Int): String {
        val exports = module.exportSection()
        val names = (0 until exports.exportCount()).map { exports.getExport(it) }
            .filter { it.exportType() == ExternalType.FUNCTION && it.index() == f }
            .map { it.name() }
        val n = originalFunc(f)
        return if (names.isEmpty()) "#$n" else "#$n（export ${names.joinToString("、")}）"
    }

    /** [empty] は、元のモジュールになく、足した空のセクション（[start]・[end] は使わない） */
    private class Section(val id: Int, val start: Int, val end: Int, val empty: Boolean = false)

    /**
     * 足すものを入れる型・import・グローバル・export のセクション（1・2・6・7）がなければ、空のセクションとして正しい位置に足す（#384）。
     * セクションの並び順は 1, 2, 3, 4, 5, 13（タグ）, 6, 7, 8, 9, 12, 10, 11。カスタムセクション（0）はどこにあってもよい
     */
    private fun withRequiredSections(sections: List<Section>): List<Section> {
        val order = listOf(1, 2, 3, 4, 5, 13, 6, 7, 8, 9, 12, 10, 11)
        fun rank(id: Int) = order.indexOf(id).let { if (it < 0) order.size else it }
        val list = ArrayList(sections)
        for (id in listOf(1, 2, 6, 7)) {
            if (list.any { it.id == id }) continue
            val at = list.indexOfFirst { it.id != 0 && rank(it.id) > rank(id) }.let { if (it < 0) list.size else it }
            list.add(at, Section(id, 0, 0, empty = true))
        }
        return list
    }

    private fun scanSections(): List<Section> {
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

    /** 要素のセクションを写し、関数の番号を [map] で付け替える（[referencedFuncs] は、集めるだけに使う） */
    private fun rewriteElements(r: Reader, map: (Long) -> Long = ::remap): Sink {
        val body = Sink()
        val n = r.leb()
        body.leb(n)
        repeat(n.toInt()) {
            val flag = r.leb().toInt()
            body.leb(flag.toLong())
            fun funcIdxVec() {
                val m = r.leb()
                body.leb(m)
                repeat(m.toInt()) { body.leb(map(r.leb())) }
            }
            fun exprVec() {
                val m = r.leb()
                body.leb(m)
                repeat(m.toInt()) { r.copyConstExpr(body, map) }
            }
            when (flag) {
                0 -> {
                    r.copyConstExpr(body, map)
                    funcIdxVec()
                }
                1, 3 -> {
                    body.u8(r.u8())
                    funcIdxVec()
                }
                2 -> {
                    body.leb(r.leb())
                    r.copyConstExpr(body, map)
                    body.u8(r.u8())
                    funcIdxVec()
                }
                4 -> {
                    r.copyConstExpr(body, map)
                    exprVec()
                }
                5, 7 -> {
                    r.copyValType(body)
                    exprVec()
                }
                6 -> {
                    body.leb(r.leb())
                    r.copyConstExpr(body, map)
                    r.copyValType(body)
                    exprVec()
                }
                else -> throw AsyncifyUnsupported("知らない要素セグメントの形式（$flag）")
            }
        }
        return body
    }

    private fun insEnd(list: List<AnnotatedInstruction>, i: Int, bodyEnd: Int) = if (i + 1 < list.size) list[i + 1].address() else bodyEnd

    /** 変換しない関数: 関数の番号だけ付け替えて写す */
    private fun copyPlainFunction(list: List<AnnotatedInstruction>, start: Int, end: Int, out: Sink) {
        val first = list.first().address()
        out.bytes(wasm, start, first - start)
        for (i in list.indices) {
            val ins = list[i]
            when (ins.opcode()) {
                OpCode.CALL, OpCode.RETURN_CALL, OpCode.REF_FUNC -> {
                    out.u8(ins.opcode().opcode())
                    out.leb(remap(ins.operand(0)))
                }
                else -> out.bytes(wasm, ins.address(), insEnd(list, i, end) - ins.address())
            }
        }
    }

    // ---- 止まりうる関数の書き換え ----

    private inner class FunctionRewriter(
        private val func: Int,
        private val list: List<AnnotatedInstruction>,
        private val bodyStart: Int,
        private val bodyEnd: Int,
    ) {
        private val sig = exactFuncSigs[func]
        private val localTypes = ArrayList<Int>()
        private val origLocals: Int
        private val newLocals = ArrayList<Int>()
        private val free = HashMap<Int, ArrayDeque<Int>>()
        private val endOf = java.util.IdentityHashMap<AnnotatedInstruction, Int>()
        private var siteCount = 0
        private val kLocal: Int

        /** 止まった待ち点までの巻き直しの重み（i32。#1279。[siteUnits]）を入れるローカル。[kLocal] と同じく、巻き戻しの出口へ跳ぶ直前に書く（退避しない） */
        private val unitsLocal: Int

        /**
         * ここまでに書いたもののうち、後ろの待ち点への巻き直しが通る、待ち点の確かめのほかの手間の数（#1279）: ラン（`if (state == NORMAL)`）と
         * 参照の上書きの確かめは 1、待ち点を含む構造は 1 に運ぶ値の数を足したもの
         */
        private var passes = 0L

        /** 待ち点にした燃料切れの呼び出しの数 */
        var yieldSites = 0
            private set

        /** 燃料の課金の `i64.const` の位置（#389。[fuelSites] がなければ空。差し替えない） */
        private val chargeAt = HashSet<Int>()

        /** 課金の `i64.const` を出した、$body の中の位置と元の命令の長さ・元の課金（[rewrite] が定数を差し替える） */
        private val holes = ArrayList<LongArray>()

        /** 燃料の残りの確かめの `if` の位置（#338。`FuelSites.checks`。なければ空で、畳まない） */
        private val checkAt = HashSet<Int>()

        /** 出した `if (state == NORMAL)` の包み（ランの数。#338 の測定用） */
        var normalRuns = 0
            private set

        /** 1 つの呼び出しの場所に畳んだ燃料切れの待ち点の数（#338） */
        var foldedChecks = 0
            private set

        init {
            localTypes += sig.params
            module.codeSection().getFunctionBody(func - importedFuncs).localTypes().forEach { localTypes += exact(it) }
            origLocals = localTypes.size
            for (i in list.indices) endOf[list[i]] = insEnd(list, i, bodyEnd)
            if (localTypes.any { it == V128 }) throw AsyncifyUnsupported("SIMD（v128）のローカル変数には対応していない")
            kLocal = newLocal(I32)
            unitsLocal = newLocal(I32)
            fuelSites?.let { sites ->
                val starts = HashSet<Int>(list.size * 2)
                for (ins in list) starts += ins.address()
                for (c in sites.charges[func - importedFuncs]) {
                    val at = bodyStart + c
                    // 位置は挿入の結果から渡されたもの。ずれていたら内部の誤り（燃料の数を壊さないように、黙って続けない）
                    check(at in starts && wasm[at].toInt() == 0x42) { "燃料の課金の位置 $at が i64.const でない" }
                    chargeAt += at
                }
                sites.checks?.let { checks ->
                    for (c in checks[func - importedFuncs]) {
                        val at = bodyStart + c
                        // 課金と同じく、ずれていたら内部の誤り
                        check(at in starts && wasm[at].toInt() == 0x04) { "燃料の確かめの位置 $at が if でない" }
                        checkAt += at
                    }
                }
            }
        }

        /** [body] を [out] に写し、課金の定数を、見込んだ値（[FuelSites.weight]）に差し替える（#389） */
        private fun appendPatched(out: Sink, body: Sink) {
            val weight = fuelSites?.weight
            check(holes.size == chargeAt.size) { "燃料の課金を ${chargeAt.size} 個のうち ${holes.size} 個しか写していない" }
            if (holes.isEmpty() || weight == null) {
                out.append(body)
                return
            }
            val bytes = body.toByteArray()
            var at = 0
            for (h in holes) {
                val pos = h[0].toInt()
                out.bytes(bytes, at, pos - at)
                out.u8(0x42)
                out.sleb(weight.apply(h[2]))
                at = pos + h[1].toInt()
            }
            out.bytes(bytes, at, bytes.size - at)
        }

        private fun newLocal(t: Int): Int {
            if (t == V128) throw AsyncifyUnsupported("SIMD（v128）のローカル変数には対応していない")
            // 型を追えない値（BOT）は、宣言できる型がない（到達できるところでは届かない。保険）
            if (t == BOT) throw AsyncifyUnsupported("型を追えない値を持ったまま待つことには対応していない")
            newLocals += t
            localTypes += t
            return localTypes.size - 1
        }

        // `ref.func` の値も、正確な型（`(ref $t)`）の一時ローカルに移す（#1059。型を保つので、どの使い方でも検証に通る）
        private fun alloc(type: Int): Int = free[type]?.removeFirstOrNull() ?: newLocal(type)

        /** この関数の引数の型を、null を許す型に替えたか（[retypedParamFuncs]。#1059） */
        private val paramsRetyped: Boolean get() = func - importedFuncs in retypedParamFuncs

        /**
         * 待ち点を含む構造（と関数の本体）の、囲んでいるラベルの型。外側から積む（[labelTypes]）。loop は引数、それ以外は結果。
         * 元のコードの型で、null を許さない参照が入っていれば、そのラベルは null を許す型に替えて書いている（#1059）
         */
        private val labelStack = ArrayList<List<Int>>()

        /** 共有しない一時ローカル（構造の結果） */
        private val dedicated = HashSet<Int>()

        private fun release(idx: Int) {
            if (idx in dedicated) return
            free.getOrPut(localTypes[idx]) { ArrayDeque() }.addLast(idx)
        }

        /**
         * 巻き戻しで退避する一時ローカル（#338）。待ち点の直前でオペランドスタックを移した一時ローカル（`keep`）、
         * 待ち点の構造の引数（`if` の条件を含む。巻き直しで構造に入る直前に積み直す）、巻き直しで同じ呼び出しをやり直すのに要る
         * 呼び出しの引数（止まりうる import は最初からやり直す。`call_indirect` の表の番号と `call_ref` の関数の参照は、同じ関数を呼ぶのに要る。#1090）。
         * 定義済みの関数への直接の `call` の引数（呼ばれた側が自分の生きているローカルを戻す）と、燃料切れの呼び出しの引数（巻き直しでは使わない）は退避しない。
         * ただし、呼ばれる側の引数の型が null を許さない参照（引数の型を替えられない、参照が取られうる関数。[retypedParamFuncs]）なら、
         * 巻き直しでも null でない値を渡す（`ref.as_non_null`）ので、その引数だけは退避する（#1059）。
         * 一時ローカルは使い回すので、どこかの待ち点でこれに当たったものの和を取る。退避する集合は関数ごとに決まっているので、
         * 参照の一時ローカルは、読んだ直後に null で上書きする（[clearTemp]。使い終わった参照を、後の待ち点で退避しないため）。
         * ただし、巻き直しで使う呼び出しの引数は、呼び出しの前には上書きせず、止まらずに戻ってから上書きする（止まったときに元の参照で退避するため）。
         * 巻き直しの間にも読まれる場所（待ち点の構造の引数・中身が空の最後のラン）の上書きは、NORMAL のときだけにする
         * （使い回した一時ローカルを、巻き直しで通る前の構造が null にしないため）
         */
        private val savedTemps = HashSet<Int>()

        /** テスト用（#338。[PerSiteLiveness]）: 書き出した待ち点ごとの（待ち点の呼び出しの命令, 巻き直しで要る一時ローカル, 燃料切れか） */
        private val siteTemps = if (perSite == null) null else ArrayList<Triple<AnnotatedInstruction, List<Int>, Boolean>>()

        /** テスト用（#338）: 開いている待ち点の構造ごとの、巻き直しで要る一時ローカル（構造の直前の `keep` と構造の引数） */
        private val enclosingTemps = ArrayList<List<Int>>()

        /**
         * 書き出した待ち点の命令（k の順。#1092）。生存解析の待ち点の命令（[RefLiveness.at] の鍵）と同じもの。
         * 畳んだ燃料の確かめでは、中の燃料切れの呼び出し
         */
        private val siteIns = ArrayList<AnnotatedInstruction>()

        private fun recordSite(ins: AnnotatedInstruction, own: List<Int>) {
            siteIns += ins
            val sites = siteTemps ?: return
            sites += Triple(ins, enclosingTemps.flatten() + own, isYieldCall(ins))
        }

        /** (呼び出しの数, 退避するローカルの数) */
        fun rewrite(out: Sink): Pair<Int, Int> {
            // 結果が null を許さない参照の関数は、巻き戻しで返すダミーの値を作れない。直接の `call` からしか呼ばれないなら、
            // 結果を null を許す型に替える（呼ぶ側は、結果を一時ローカルに移してから `ref.as_non_null` で戻す）。参照が取られうるなら断る（#1059）
            if (sig.results.any(::isNonNull) && referencedSet?.get(func) != false) {
                throw AsyncifyUnsupported("結果が null を許さない参照型で、参照が取られうる（export・表・ref.func）止まりうる関数には対応していない（巻き戻しで返す値を作れない）")
            }
            // 引数が null を許さない参照の、参照が取られない関数は、引数も null を許す型に替える（巻き直しで呼ぶ側が null を渡せる。[retypedParamFuncs]）
            if (sig.results.any(::isNonNull) || paramsRetyped) {
                retypedFuncs[func - importedFuncs] = blockTypeIdx(if (paramsRetyped) sig.params.map(::nullable) else sig.params, sig.results.map(::nullable))
            }
            val (nodes, _) = buildTree(0)
            val body = Sink()
            labelStack += sig.results
            emitSuspendBody(body, nodes, sig.results, 0)
            labelStack.removeAt(labelStack.size - 1)
            check(siteIns.size == siteCount) { "記録した待ち点（${siteIns.size}）と、振った番号（$siteCount）が合わない" }
            val liveAt = if (perSite == null) null else java.util.IdentityHashMap<AnnotatedInstruction, LongArray>()
            // 待ち点ごとに死んでいる参照を null にする候補（#1092）: 参照型の元のローカル。型を替えていない関数の null を許さない引数は
            // null を入れられないので、死んでいる待ち点では null にする代わりに印 0 だけを積む（#1151。[isNonNullParam]）。
            // そのうち印で積まないもの（関数の参照は番号で積むので GC の根にならない）は候補にしない。exnref は印で積む（#1174）
            val refLive = if (debug == AsyncifyDebug.SAVE_ALL || debug == AsyncifyDebug.KEEP_DEAD_REFS) {
                null
            } else {
                val cand = (0 until origLocals).filter { isRef(localTypes[it]) && (!isNonNullParam(it) || storesMarked(localTypes[it])) }
                if (cand.isEmpty()) null else RefLiveness(cand.toIntArray())
            }
            val live = if (debug == AsyncifyDebug.SAVE_ALL) null else liveAcrossWaitPoints(liveAt, refLive)
            // 退避するローカル（番号の小さい順に積み、逆の順に取り出す。積むものと取り出すものは、いつもこの1つの並びから作る）。
            // 構造の引数・結果の専用ローカル（[dedicated]）は、解析が大きすぎてすべてを退避する道（`live == null`。SAVE_ALL も）でも退避しない。
            // 巻き直しで書き直してから読む（#447）ので要らず、[clearTemp] が上書きしないので、退避すると使い終わった参照が後の待ち点で積まれる（#1059）
            val saved = localTypes.indices.filter { i ->
                when {
                    i == kLocal || i == unitsLocal || i in dedicated -> false
                    live == null -> true
                    i < origLocals -> live[i]
                    else -> i in savedTemps
                }
            }
            val isSaved = BooleanArray(localTypes.size).also { a -> saved.forEach { a[it] = true } }
            val deadRefs = if (live == null) null else deadRefsAtSites(refLive, isSaved)
            // exnref も退避できる（#1174）ので、段1 でも退避するローカルの型では断らない（#1059・#1152 の null を許さない exnref の断りは外した）。
            // 印でも番号でも積まない参照は null だけの型（noexn）で、値を持てないので巻き戻しで trap しない
            // 巻き直しの入口で、退避した具体的な型の参照のローカルを ref.cast で元の型に戻す比べの燃料（#1155）。値の実際の型がローカルの型と
            // 同じ形の別の rec グループの型だと、比べが cmp 段まで走る。null の値（印 0）や同じ型の値は軽いが、フレームごとの定数（上界）にして、
            // 巻き戻しの出口でカーネルに渡す（マシンの燃料の借りになる。変換が足すコードは燃料を引かないので、巻き直しの入口では数えない）
            val rewindCost = saved.sumOf { i -> localTypes[i].let { t -> if (isTyped(t)) typeCompareFuel(typeCompare.compareSteps(typeIndexOf(t))) else 0L } }
            if (rewindCost > 0) {
                needsRewindCost = true
                maxRewindCost = maxOf(maxRewindCost, rewindCost)
            }
            // 死んでいる待ち点のある、null を許さない引数ごとの印のローカル（#1151。i32）。巻き戻しの出口で 1 にし、積む側がそれを見て印 0 を積む。
            // [saved]・[isSaved] を作った後に足すので退避しない。巻き戻しの出口でしか書かないので、呼び出しのフレームごとに既定の 0 から始まる
            val deadFlag = HashMap<Int, Int>()
            deadRefs?.sets?.forEach { set -> for (x in set) if (isNonNullParam(x) && x !in deadFlag) deadFlag[x] = newLocal(I32) }
            savedTotal += saved.size
            if (perSite != null) countPerSite(perSite, saved.size, if (live == null) null else liveAt)
            localsTotal += localTypes.size - 2

            // ローカル変数の宣言
            val r = Reader(wasm, bodyStart, list.first().address())
            val groups = r.leb()
            val runs = ArrayList<Pair<Int, Int>>()
            for (t in newLocals) if (runs.isNotEmpty() && runs.last().second == t) runs[runs.size - 1] = runs.last().first + 1 to t else runs += 1 to t
            out.leb(groups + runs.size)
            if ((sig.params.size until origLocals).none { isNonNull(localTypes[it]) }) {
                out.bytes(wasm, r.pos, list.first().address() - r.pos)
            } else {
                // null を許さない参照のローカルは、null を許す型で宣言し直す（#1059）。ローカルの初期化の状態はブロックの終わりで戻るので、
                // ランの `if` の中で書いて別のランで読む形が検証に通らないため。元の `local.get`・`local.tee` の後に `ref.as_non_null` を足す（[emitPlain]）
                var at = sig.params.size
                repeat(groups.toInt()) {
                    val n = r.leb()
                    r.skipValType()
                    out.leb(n)
                    out.valType(nullable(localTypes[at]))
                    at += n.toInt()
                }
            }
            for ((n, t) in runs) {
                out.leb(n)
                out.valType(nullable(t))
            }

            // 入口: 巻き直し中ならローカルを戻す
            out.u8(0x23); out.leb(stateGlobal); out.u8(0x41); out.sleb(REWINDING.toLong()); out.u8(0x46)
            out.u8(0x04); out.u8(0x40)
            out.u8(0x10); out.leb(popFunc); out.u8(0xA7); out.u8(0x21); out.leb(kLocal)
            for (i in saved.reversed()) {
                val t = localTypes[i]
                if (isRef(t)) {
                    if (markedStack(t)) {
                        // 印（0 = null、1 = 参照の退避先に積んだ）で分け、積んだものは取り出して元の型に戻す（#1059。順番が食い違っても、型の混ざりを trap で止める。
                        // exnref は例外の参照の退避の import で取り出す。#1174）
                        out.u8(0x10); out.leb(popFunc); out.u8(0xA7)
                        if (i in deadFlag) {
                            // 死んでいる待ち点のある null を許さない引数（#1151）: 印 0（死んでいる待ち点で積まなかった）なら戻さず、呼ぶ側が渡し直した値の
                            // ままにする（その待ち点の後では読まれない）
                            out.u8(0x04); out.u8(0x40)
                            emitPopRef(out, t)
                            out.u8(0xD4)
                            out.u8(0x21); out.leb(i)
                            out.u8(0x0B)
                            continue
                        }
                        out.u8(0x04); out.valType(nullable(t))
                        emitPopRef(out, t)
                        out.u8(0x05)
                        out.u8(0xD0); out.heapType(t)
                        out.u8(0x0B)
                    } else if (funcStack && storesFunc(t)) {
                        // ホストが i64 の並びから関数の番号を取り出して funcref で返す（#1090。0 なら null）。funcref でない型（関数の型の番号・nofunc）は
                        // ref.cast で元の型に戻す（変換したコードは型を検証で確かめないので、いつも戻す。番号の範囲はホストが確かめる）
                        out.u8(0x10); out.leb(pushFuncFunc + 1)
                        if (nullable(t) != FUNCREF) { out.u8(0xFB); out.u8(0x17); out.heapType(t) }
                    } else {
                        out.u8(0xD0); out.heapType(t)
                    }
                    // null を許さない引数（型を替えていない関数）。退避したなら null でない
                    if (isNonNullParam(i)) out.u8(0xD4)
                } else {
                    out.u8(0x10); out.leb(popFunc)
                    when (t) {
                        I32 -> out.u8(0xA7)
                        F32 -> { out.u8(0xA7); out.u8(0xBE) }
                        F64 -> out.u8(0xBF)
                    }
                }
                out.u8(0x21); out.leb(i)
            }
            if (debug == AsyncifyDebug.POISON_UNSAVED) {
                // テスト用: 戻さないローカルにごみを入れる（生存の解析の漏れを、0 で初期化された値がたまたま合うことで見逃さないため）
                for (i in localTypes.indices) {
                    // 印のローカル（#1151。isSaved の後に足した）も 0 のままにする（ごみが入ると、生きている引数を積まなくなる）
                    if (i == kLocal || i == unitsLocal || i >= isSaved.size || isSaved[i]) continue
                    when (localTypes[i]) {
                        I32 -> { out.u8(0x41); out.sleb(POISON.toInt().toLong()) }
                        I64 -> { out.u8(0x42); out.sleb(POISON) }
                        F32 -> { out.u8(0x41); out.sleb(POISON.toInt().toLong()); out.u8(0xBE) }
                        F64 -> { out.u8(0x42); out.sleb(POISON); out.u8(0xBF) }
                        else -> continue
                    }
                    out.u8(0x21); out.leb(i)
                }
            }
            out.u8(0x0B)

            out.u8(0x02); out.u8(0x40) // $unwind
            out.u8(0x02); blockType(out, sig.results) // $body
            appendPatched(out, body)
            out.u8(0x0B)
            out.u8(0x0F) // return
            out.u8(0x0B)

            // 巻き戻し: 止まった待ち点の後で死んでいる参照の元のローカルを null にしてから（#1092）、ローカルと k を積んで、ダミーの値で戻る
            if (deadRefs != null) emitClearDeadRefs(out, deadRefs, deadFlag)
            if (rewindCost > 0 && rewindCostImport) {
                out.u8(0x42); out.sleb(rewindCost)
                out.u8(0x10); out.leb(rewindCostFunc)
            }
            for (i in saved) {
                val t = localTypes[i]
                out.u8(0x20); out.leb(i)
                if (isRef(t)) {
                    if (storesMarked(t)) {
                        if (storesExn(t)) needsExnStack = true else needsRefStack = true
                        if (markedStack(t)) {
                            // null なら印 0、null でなければ参照の退避先に積んで印 1（#1059。null だけのプロセスは、今までどおり保存できる）。
                            // null を許さない引数は、止まった待ち点の後で死んでいれば（印のローカルが 1）印 0（#1151）。exnref は例外の参照の退避の import に渡す（#1174）
                            out.u8(0xD1)
                            deadFlag[i]?.let { out.u8(0x20); out.leb(it); out.u8(0x72) } // i32.or
                            out.u8(0x04); out.u8(I64)
                            out.u8(0x42); out.u8(0)
                            out.u8(0x05)
                            out.u8(0x20); out.leb(i)
                            if (isExternRef(t)) { out.u8(0xFB); out.u8(0x1A) }
                            out.u8(0x10); out.leb(if (storesExn(t)) pushExnFunc else pushRefFunc)
                            out.u8(0x42); out.u8(1)
                            out.u8(0x0B)
                            out.u8(0x10); out.leb(pushFunc)
                            continue
                        }
                    } else if (storesFunc(t)) {
                        needsFuncStack = true
                        if (funcStack) {
                            // 関数の参照（#1090）: ホストが関数の番号を i64 の並びに積む（null なら 0、そうでなければ番号 + 1）
                            out.u8(0x10); out.leb(pushFuncFunc)
                            continue
                        }
                    }
                    out.u8(0xD1); out.u8(0x45); out.u8(0x04); out.u8(0x40); out.u8(0x00); out.u8(0x0B)
                    continue
                }
                when (t) {
                    I32 -> out.u8(0xAD)
                    F32 -> { out.u8(0xBC); out.u8(0xAD) }
                    F64 -> out.u8(0xBD)
                }
                out.u8(0x10); out.leb(pushFunc)
            }
            val price = siteFuel(out.size())
            out.u8(0x20); out.leb(kLocal); out.u8(0xAD)
            // 重み × 待ち点の単価 ÷ 待ち点の重み
            out.u8(0x20); out.leb(unitsLocal); out.u8(0xAD); out.u8(0x42); out.sleb(price); out.u8(0x7E)
            out.u8(0x42); out.sleb(FuelCosts.ASYNC_SITE_UNITS); out.u8(0x80)
            out.u8(0x10); out.leb(pushSiteFunc)
            dummies(out, sig.results)
            out.u8(0x0B)
            return siteCount to saved.size
        }

        /** 巻き直しで待ち点 1 つを確かめる燃料（#1279）。[bodyBytes] は、書き換えた後の本体の大きさ */
        private fun siteFuel(bodyBytes: Int): Long =
            if (bodyBytes >= FuelCosts.ASYNC_HUGE_BODY_BYTES) FuelCosts.ASYNC_SITE_HUGE else FuelCosts.ASYNC_SITE

        /**
         * 待ち点 [k] まで巻き直す重み（#1279）。巻き直しは頭から順に通るので、[k] までの待ち点の確かめと、それより前に書いたランと構造（[passes]）を数える。
         * 待ち点 1 つの重みは、手前のラン・構造の [FuelCosts.ASYNC_SITE_UNITS] 個分までを含むので、大きい方を取る。待ち点の数だけだと、ランを挟んで
         * 深く入れ子にした構造の底の待ち点が、ほぼただになる。`if` の通らない側の分も数える（多めに見積もる）
         */
        private fun siteUnits(k: Int): Long = maxOf(FuelCosts.ASYNC_SITE_UNITS * (k + 1L), passes).coerceAtMost(Int.MAX_VALUE.toLong())

        /** 待ち点の呼び出しの後で、巻き戻し中なら k = [k] と重みを置いて `$unwind` へ跳ぶ。[depth] は `$unwind` のラベル */
        private fun emitUnwindBranch(out: Sink, k: Int, depth: Int) {
            out.u8(0x23); out.leb(stateGlobal); out.u8(0x41); out.sleb(UNWINDING.toLong()); out.u8(0x46)
            out.u8(0x04); out.u8(0x40)
            out.u8(0x41); out.sleb(k.toLong()); out.u8(0x21); out.leb(kLocal)
            out.u8(0x41); out.sleb(siteUnits(k)); out.u8(0x21); out.leb(unitsLocal)
            out.u8(0x0C); out.leb(depth)
            out.u8(0x0B)
        }

        /** [i] が、型を替えていない関数の null を許さない参照の引数か（ローカルの型が関数の型で決まり、null を入れられない。#1059・#1151） */
        private fun isNonNullParam(i: Int): Boolean = i < sig.params.size && !paramsRetyped && isNonNull(localTypes[i])

        /**
         * 参照の退避先から 1 つ取り出し、[t] の null を許す型にする（#1059）。externref は extern.convert_any の結果がそのまま元の型なので cast しない。
         * Endive 1.2.0 のインタプリタでは、取り出した参照に extern.convert_any → ref.cast null extern をかけると null になった（#1059 で確かめた）。
         * noextern は null だけで積まれないが、型を合わせるために cast する。
         * exnref は例外の参照の退避の import で取り出す（結果がそのまま exnref。型の食い違いはホストが止める。#1174）
         */
        private fun emitPopRef(out: Sink, t: Int) {
            if (storesExn(t)) {
                out.u8(0x10); out.leb(pushExnFunc + 1)
                return
            }
            out.u8(0x10); out.leb(pushRefFunc + 1)
            if (isExternRef(t)) { out.u8(0xFB); out.u8(0x1B) }
            if (!isExternRef(t) || (t and 0xFF) == 0x72) { out.u8(0xFB); out.u8(0x17); out.heapType(t) }
        }

        /**
         * 待ち点ごとに、その直後で死んでいる、退避する参照の元のローカル（#1092）。[RefLiveness.at] がない（解析が大きすぎる・上限を超えた）か、
         * どの待ち点でも死んでいるものがないなら `null`（何も出さない）。生存の値のない待ち点は、null にしない（保守的）。
         * 同じ集合の待ち点は、初めに出た順にまとめる（決定的）。同じ集合が続く待ち点 k は 1 つの範囲にまとめる。
         * 集合の大きさの和と、範囲の数 × [DEAD_REFS_RANGE_COST] の和が [DEAD_REFS_LIMIT] を超えたら `null`
         */
        private fun deadRefsAtSites(refLive: RefLiveness?, isSaved: BooleanArray): DeadRefs? {
            val at = refLive?.at ?: return null
            val cand = refLive.cand
            val js = cand.indices.filter { isSaved[cand[it]] }
            if (js.isEmpty()) return null
            val groups = LinkedHashMap<List<Int>, Int>()
            val ranges = ArrayList<ArrayList<Int>>()
            var total = 0L
            var prev = -1 // 1 つ前の待ち点の集合の番号（なければ -1）
            for (k in siteIns.indices) {
                if ((k and 0x3FF) == 0x3FF) checkpoint()
                val bits = at[siteIns[k]]
                val dead = if (bits == null) emptyList() else js.filter { j -> bits[j ushr 6] and (1L shl (j and 63)) == 0L }.map { cand[it] }
                if (dead.isEmpty()) {
                    prev = -1
                    continue
                }
                val g = groups[dead] ?: groups.size.also {
                    total += dead.size
                    groups[dead] = it
                    ranges += ArrayList<Int>()
                }
                val r = ranges[g]
                if (g == prev) {
                    r[r.size - 1] = k
                } else {
                    total += DEAD_REFS_RANGE_COST
                    r += k
                    r += k
                }
                if (total > DEAD_REFS_LIMIT) return null
                prev = g
            }
            if (groups.isEmpty()) return null
            return DeadRefs(groups.keys.map { it.toIntArray() }, ranges.map { it.toIntArray() })
        }

        /**
         * 巻き戻しの出口（`$unwind` の後。巻き戻しのときにしか通らない）で、止まった待ち点 k の [DeadRefs.sets] のローカルを null にする（#1092）。
         * 集合ごとに、k がその集合の範囲のどれかに入るかを確かめ（`(k - lo) <= (hi - lo)` を符号なしで）、入れば null にして `$done` へ抜ける。
         * 待ち点の数だけ行き先を持つ `br_table` にしないのは、JVM の `tableswitch`（行き先 1 つに 4 バイト）が待ち点の数に比例して足され、
         * #1092 の前はコンパイルできた待ち点の多い関数が JVM のメソッドの上限を超えてインタプリタに回るため（ADR 0329 の「追記（#1092）」）。
         * 足す量は範囲の数と集合の大きさの和だけで、[DEAD_REFS_LIMIT] で抑える。
         * 退避するローカルはどれかの待ち点の後で生きているので、すべての待ち点で同じ集合が死んでいることはなく、分けない形は要らない。
         * 退避の並びの形は変えない（null にしたローカルは、積む側が印 0 だけを積む）
         */
        private fun emitClearDeadRefs(out: Sink, d: DeadRefs, flags: Map<Int, Int>) {
            out.u8(0x02); out.u8(0x40) // $done
            for ((set, ranges) in d.sets.zip(d.ranges)) {
                for (i in ranges.indices step 2) {
                    val lo = ranges[i]
                    val hi = ranges[i + 1]
                    out.u8(0x20); out.leb(kLocal)
                    if (lo != 0) { out.u8(0x41); out.sleb(lo.toLong()); out.u8(0x6B) } // i32.sub
                    if (hi == lo) out.u8(0x45) else { out.u8(0x41); out.sleb((hi - lo).toLong()); out.u8(0x4D) } // i32.eqz・i32.le_u
                    if (i > 0) out.u8(0x72) // i32.or
                }
                out.u8(0x04); out.u8(0x40)
                for (x in set) {
                    // null を許さない引数は null を入れられないので、印のローカルを 1 にする（#1151。積む側が印 0 を積む）
                    val f = flags[x]
                    if (f != null) {
                        out.u8(0x41); out.u8(1); out.u8(0x21); out.leb(f)
                    } else {
                        out.u8(0xD0); out.heapType(localTypes[x]); out.u8(0x21); out.leb(x)
                    }
                }
                out.u8(0x0C); out.leb(1)
                out.u8(0x0B)
            }
            out.u8(0x0B)
        }

        /**
         * テスト用（#338）: 待ち点ごとに巻き直しで要るローカルを数えて [into] に足す（[PerSiteLiveness]）。[liveAt] が `null` ならすべてを退避した関数。
         * 書き出した待ち点の命令と、生存解析が値を入れた待ち点の命令は、同じ集合でなければならない。食い違うと、待ち点ごとの値を少なく数えて
         * 黙って狂うので、ここで断る
         */
        private fun countPerSite(into: PerSiteLiveness, saved: Int, liveAt: Map<AnnotatedInstruction, LongArray>?) {
            val sites = siteTemps!!
            val yields = BooleanArray(sites.size) { sites[it].third }
            val index = func + shift
            if (liveAt == null) {
                into.functions += PerSiteLiveness.Function(index, list.size, saved, null, yields, 1, saved)
                return
            }
            val recorded = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<AnnotatedInstruction, Boolean>())
            for ((ins, _, _) in sites) check(recorded.add(ins)) { "待ち点の命令が重なって記録された（関数 $index）" }
            check(recorded.size == liveAt.size && liveAt.keys.all { it in recorded }) {
                "書き出した待ち点（${recorded.size}）と、生存解析の待ち点（${liveAt.size}）の命令が合わない（関数 $index）"
            }
            val distinct = HashSet<List<Int>>()
            val sizes = IntArray(sites.size) { j ->
                val (ins, temps, _) = sites[j]
                val bits = checkNotNull(liveAt[ins]) { "待ち点の生存の値がない（関数 $index）" }
                val set = java.util.TreeSet<Int>()
                for (x in 0 until origLocals) if ((x ushr 6) < bits.size && bits[x ushr 6] and (1L shl (x and 63)) != 0L) set += x
                for (t in temps) if (t != kLocal && t !in dedicated) set += t
                distinct += set.toList()
                set.size
            }
            into.functions += PerSiteLiveness.Function(index, list.size, saved, sizes, yields, distinct.size, distinct.sumOf { it.size })
        }

        /**
         * 元のローカル（引数と宣言したもの）のうち、どれかの待ち点（止まりうる呼び出し）の後で読まれうるもの（#338）。
         * 巻き直しの道（ランと呼び出しを飛ばして止まった呼び出しまで進む）は元のローカルを読まない（一時ローカルだけを読む）ので、
         * 戻す必要があるのは、止まった呼び出しから戻った後に元のプログラムが読むものだけ。
         * 例外は畳んだ燃料の確かめ（[emitFoldedCheck]）で、巻き直しで番号の合う確かめに着いたとき、`kibi.async_fuel` の引数として
         * fuel のローカル（挿入が足したもの。変換から見ると元のローカル。`try_table` を含む関数ではグローバルなので当たらない）を読む。退避していないので値は古いが、巻き直しの `kibi.async_fuel` は引数を見ない
         * （[needsArgsOnRewind]）ので、戻さなくてよい（この解析はその読みを数えなくてよい）。
         *
         * 関数の本体の制御フロー（分岐・loop の後ろ向きの辺・`br_table`・`try_table` の catch 先への辺）で後ろ向きの生存解析をする。
         * catch 先への辺は、`try_table` の中の投げうる命令（呼び出しと `throw`・`throw_ref`）から、囲むすべての `try_table` の catch 先へ張る
         * （止まった呼び出しが、再開した後で投げうる）。囲むものすべてへ命令ごとに辺を張ると、確保が「命令の数 × 入れ子の深さ」になるので、
         * `try_table` ごとに「自分の catch 先と外側の節」を持つ節の頂点を 1 つ作り、命令からは内側の節 1 つへだけ辺を張る（頂点は命令の数に比例）。
         *
         * GC の条件付きの分岐（`br_on_null`・`br_on_non_null`・`br_on_cast`・`br_on_cast_fail`）は `br_if` と同じ辺にする（#1059）。
         *
         * 解析が大きすぎる（頂点の数 × ローカルの数が [LIVENESS_LIMIT_WORDS] の 64 倍を超える）と `null`（すべてを退避する）。
         * どちらに切り替えるかは入力だけで決まる（決定的。`Instrumentation.VERSION`）
         *
         * [liveAt] はテスト用（#338。[PerSiteLiveness]）: 渡すと、待ち点の命令ごとの直後の生存を入れる。
         * [refLive] を渡すと、待ち点の命令ごとの直後の、候補の参照のローカルの生存を入れる（#1092。本番でも使う）。
         * 待ち点の数 × 候補の組の数が [REF_LIVENESS_LIMIT_WORDS] を超えたら [RefLiveness.at] を `null` にする。
         * 戻り値が `null` のときは [RefLiveness.at] を使わない
         */
        private fun liveAcrossWaitPoints(liveAt: MutableMap<AnnotatedInstruction, LongArray>? = null, refLive: RefLiveness? = null): BooleanArray? {
            val n = list.size
            val nl = origLocals
            if (n == 0 || list[n - 1].opcode() != OpCode.END) return null
            val ops = Array(n) { list[it].opcode() }
            // 構造の開き → 対応する end。else → その if
            val match = IntArray(n) { -1 }
            val ifOfElse = IntArray(n) { -1 }
            val elseOfIf = IntArray(n) { -1 }
            run {
                val st = ArrayList<Int>()
                for (i in 0 until n) when (ops[i]) {
                    OpCode.BLOCK, OpCode.LOOP, OpCode.IF, OpCode.TRY_TABLE -> st += i
                    OpCode.ELSE -> {
                        ifOfElse[i] = st.last()
                        elseOfIf[st.last()] = i
                    }
                    OpCode.END -> if (st.isNotEmpty()) match[st.removeAt(st.size - 1)] = i
                    else -> Unit
                }
            }
            fun structural(op: OpCode) = op == OpCode.BLOCK || op == OpCode.LOOP || op == OpCode.IF || op == OpCode.TRY_TABLE ||
                op == OpCode.ELSE || op == OpCode.END

            fun mayThrow(op: OpCode) = op == OpCode.CALL || op == OpCode.CALL_INDIRECT || op == OpCode.CALL_REF ||
                op == OpCode.THROW || op == OpCode.THROW_REF

            val words = (nl + 63) ushr 6
            if (words == 0) return BooleanArray(0)

            // 基本ブロックに分け、それぞれの後続を求める。後続は、0 以上なら命令の番号（その命令のあるブロック）、負なら catch 先の節 `-(k + 1)`。
            // 投げうる命令から囲むすべての catch 先への辺は、命令ごとに配列を作らず、`try_table` ごとの節（自分の catch 先と、外側の節）を
            // 1 つ作って、そこを通して張る（確保する量を、命令の数に比例する大きさに抑える）
            val blockOf = IntArray(n)
            val starts = ArrayList<Int>()
            val succIns = ArrayList<IntArray>()
            val labels = ArrayList<Int>() // 開いている構造（内側が最後）
            val handlerStack = ArrayList<Int>() // 開いている構造ごとの、いちばん内側の囲む節（なければ -1）
            val handlerTargets = ArrayList<IntArray>() // 節ごとの、自分の catch 先（命令の番号）
            val handlerOuter = ArrayList<Int>() // 節ごとの、外側の節（なければ -1）
            var prevEnder = true
            val empty = IntArray(0)

            fun target(l: Long): Int {
                if (l >= labels.size) return n - 1
                val s = labels[labels.size - 1 - l.toInt()]
                return if (ops[s] == OpCode.LOOP) s else match[s]
            }
            for (i in 0 until n) {
                // 大きな関数でも、時間の上限（#40）が効くようにする
                if ((i and 0x3FF) == 0x3FF) checkpoint()
                val op = ops[i]
                if (prevEnder || structural(op)) {
                    if (starts.isNotEmpty() && succIns.size < starts.size) succIns += intArrayOf(i)
                    starts += i
                    // 上限を超えると決まったら、後続の配列などを作る前にやめる
                    if (starts.size.toLong() * words > LIVENESS_LIMIT_WORDS) return null
                }
                blockOf[i] = starts.size - 1
                val handler = if (handlerStack.isEmpty()) -1 else handlerStack.last()
                val end = endOf[list[i]]!!
                var succ: IntArray? = null
                when (op) {
                    OpCode.BLOCK, OpCode.LOOP, OpCode.TRY_TABLE, OpCode.IF -> {
                        var own = handler
                        if (op == OpCode.TRY_TABLE) {
                            val r = Reader(wasm, blockSig(list[i]).third, end)
                            val c = r.leb().toInt()
                            if (c > 0) {
                                val t = IntArray(c) {
                                    val kind = r.u8()
                                    if (kind == 0 || kind == 1) r.leb()
                                    target(r.leb())
                                }
                                handlerTargets += t
                                handlerOuter += handler
                                own = handlerTargets.size - 1
                            }
                        }
                        succ = if (op == OpCode.IF) {
                            intArrayOf(i + 1, if (elseOfIf[i] >= 0) elseOfIf[i] + 1 else match[i])
                        } else {
                            intArrayOf(i + 1)
                        }
                        labels += i
                        handlerStack += own
                    }
                    OpCode.ELSE -> succ = intArrayOf(match[ifOfElse[i]])
                    OpCode.END -> {
                        if (labels.isNotEmpty()) {
                            labels.removeAt(labels.size - 1)
                            handlerStack.removeAt(handlerStack.size - 1)
                        }
                        succ = if (i + 1 < n) intArrayOf(i + 1) else empty
                    }
                    OpCode.BR -> succ = intArrayOf(target(Reader(wasm, list[i].address() + 1, end).leb()))
                    OpCode.BR_IF -> succ = intArrayOf(i + 1, target(Reader(wasm, list[i].address() + 1, end).leb()))
                    OpCode.BR_TABLE -> {
                        val r = Reader(wasm, list[i].address() + 1, end)
                        val c = r.leb().toInt()
                        succ = IntArray(c + 1) { target(r.leb()) }
                    }
                    OpCode.RETURN, OpCode.UNREACHABLE, OpCode.RETURN_CALL, OpCode.RETURN_CALL_INDIRECT, OpCode.RETURN_CALL_REF -> succ = empty
                    OpCode.THROW, OpCode.THROW_REF -> succ = if (handler >= 0) intArrayOf(-(handler + 1)) else empty
                    // GC の条件付きの分岐（#1059）: br_if と同じく、落ちる側と分岐先
                    OpCode.BR_ON_NULL, OpCode.BR_ON_NON_NULL -> succ = intArrayOf(i + 1, target(list[i].operand(0)))
                    OpCode.BR_ON_CAST, OpCode.BR_ON_CAST_FAIL -> succ = intArrayOf(i + 1, target(list[i].operand(1)))
                    else -> if (handler >= 0 && mayThrow(op)) succ = intArrayOf(i + 1, -(handler + 1))
                }
                prevEnder = succ != null
                if (succ != null) succIns += succ
            }
            if (succIns.size < starts.size) succIns += empty
            val blocks = starts.size
            val nodes = blocks + handlerTargets.size
            if (nodes.toLong() * words > LIVENESS_LIMIT_WORDS) return null
            fun nodeOf(x: Int) = if (x >= 0) blockOf[x] else blocks - x - 1

            // 節の後続は、自分の catch 先と外側の節
            val succ = Array(nodes) { v ->
                val raw = if (v < blocks) {
                    succIns[v]
                } else {
                    val k = v - blocks
                    val outer = handlerOuter[k]
                    val t = handlerTargets[k]
                    if (outer >= 0) t + (-(outer + 1)) else t
                }
                distinctNodes(IntArray(raw.size) { nodeOf(raw[it]) })
            }
            fun blockEnd(b: Int) = if (b + 1 < blocks) starts[b + 1] else n

            // ブロックごとの gen（先に読む）と kill（先に書く）
            val gen = LongArray(nodes * words)
            val kill = LongArray(nodes * words)
            for (b in 0 until blocks) {
                val base = b * words
                for (i in blockEnd(b) - 1 downTo starts[b]) {
                    val x = localOperand(i, ops[i]) ?: continue
                    val w = base + (x ushr 6)
                    val bit = 1L shl (x and 63)
                    if (ops[i] == OpCode.LOCAL_GET) {
                        gen[w] = gen[w] or bit
                    } else {
                        gen[w] = gen[w] and bit.inv()
                        kill[w] = kill[w] or bit
                    }
                }
            }
            // 不動点まで（後ろのブロックから）
            val liveIn = LongArray(nodes * words)
            val tmp = LongArray(words)
            var changed = true
            while (changed) {
                checkpoint()
                changed = false
                for (b in nodes - 1 downTo 0) {
                    tmp.fill(0)
                    for (s in succ[b]) for (w in 0 until words) tmp[w] = tmp[w] or liveIn[s * words + w]
                    val base = b * words
                    for (w in 0 until words) {
                        val v = gen[base + w] or (tmp[w] and kill[base + w].inv())
                        if (v != liveIn[base + w]) {
                            liveIn[base + w] = v
                            changed = true
                        }
                    }
                }
            }
            // 待ち点の直後で生きているものの和
            val result = LongArray(words)
            for (b in 0 until blocks) {
                if ((starts[b] until blockEnd(b)).none { isWaitInstruction(ops[it], it) }) continue
                tmp.fill(0)
                for (s in succ[b]) for (w in 0 until words) tmp[w] = tmp[w] or liveIn[s * words + w]
                for (i in blockEnd(b) - 1 downTo starts[b]) {
                    if (isWaitInstruction(ops[i], i)) {
                        for (w in 0 until words) result[w] = result[w] or tmp[w]
                        liveAt?.put(list[i], tmp.copyOf())
                        if (refLive != null) packRefLiveness(refLive, list[i], tmp)
                    }
                    val x = localOperand(i, ops[i]) ?: continue
                    val bit = 1L shl (x and 63)
                    val w = x ushr 6
                    tmp[w] = if (ops[i] == OpCode.LOCAL_GET) tmp[w] or bit else tmp[w] and bit.inv()
                }
            }
            return BooleanArray(nl) { result[it ushr 6] and (1L shl (it and 63)) != 0L }
        }

        /** 待ち点の命令 [ins] の直後の生存 [live]（元のローカルの番号のビット集合）を、候補の中の番号に詰めて [refLive] に入れる（#1092） */
        private fun packRefLiveness(refLive: RefLiveness, ins: AnnotatedInstruction, live: LongArray) {
            val at = refLive.at ?: return
            if ((at.size + 1).toLong() * refLive.words > REF_LIVENESS_LIMIT_WORDS) {
                refLive.at = null
                return
            }
            if ((at.size and 0x3FF) == 0x3FF) checkpoint()
            val cand = refLive.cand
            val packed = LongArray(refLive.words)
            for (j in cand.indices) {
                val x = cand[j]
                if (live[x ushr 6] and (1L shl (x and 63)) != 0L) packed[j ushr 6] = packed[j ushr 6] or (1L shl (j and 63))
            }
            at[ins] = packed
        }

        /** [a] の重複を除く（順番は問わない。箱に入れずに、小さな配列のまま） */
        private fun distinctNodes(a: IntArray): IntArray {
            if (a.size < 2) return a
            a.sort()
            var m = 1
            for (j in 1 until a.size) if (a[j] != a[j - 1]) a[m++] = a[j]
            return if (m == a.size) a else a.copyOf(m)
        }

        /** `local.get`・`local.set`・`local.tee` の元のローカルの番号。それ以外は `null` */
        private fun localOperand(i: Int, op: OpCode): Int? = when (op) {
            OpCode.LOCAL_GET, OpCode.LOCAL_SET, OpCode.LOCAL_TEE -> list[i].operand(0).toInt().takeIf { it < origLocals }
            else -> null
        }

        /** 待ち点になりうる呼び出し（[isSuspendCall]。末尾呼び出しは除く。到達できないところのものも含む） */
        private fun isWaitInstruction(op: OpCode, i: Int): Boolean =
            (op == OpCode.CALL || op == OpCode.CALL_INDIRECT || op == OpCode.CALL_REF) && isSuspendCall(list[i])

        private fun buildTree(from: Int): Pair<List<Node>, Int> {
            val nodes = ArrayList<Node>()
            var i = from
            while (true) {
                val ins = list[i]
                when (ins.opcode()) {
                    OpCode.END, OpCode.ELSE -> return nodes to i
                    OpCode.BLOCK, OpCode.LOOP, OpCode.IF, OpCode.TRY_TABLE -> {
                        val (body, stop) = buildTree(i + 1)
                        var els: List<Node>? = null
                        var j = stop
                        if (list[stop].opcode() == OpCode.ELSE) {
                            val (e, stop2) = buildTree(stop + 1)
                            els = e
                            j = stop2
                        }
                        nodes += Struct(ins, body, els)
                        i = j + 1
                    }
                    else -> {
                        nodes += Leaf(ins)
                        i++
                    }
                }
            }
        }

        private fun isYieldCall(ins: AnnotatedInstruction): Boolean = yieldFunc >= 0 && ins.opcode() == OpCode.CALL && ins.operand(0).toInt() == yieldFunc

        // --- 判定 ---

        private fun isSuspendCall(ins: AnnotatedInstruction): Boolean = when (ins.opcode()) {
            OpCode.CALL -> ins.operand(0).toInt() in suspendable || isYieldCall(ins)
            // call_ref も call_indirect と同じく、型が止まりうる関数の型（と外の型）に合えば待ち点（#1090。関数の参照は、巻き直しで同じ関数を
            // 呼び直すのに要るので、ほかの引数と一緒に退避する。[needsArgsOnRewind]・[storesFunc]）
            OpCode.CALL_INDIRECT, OpCode.CALL_REF -> indirectMaySuspend(ins)
            OpCode.RETURN_CALL -> if (ins.operand(0).toInt() in suspendable) throw AsyncifyUnsupported("止まりうる関数への末尾呼び出し（${ins.opcode()}。末尾呼び出しの提案）には対応していない") else false
            OpCode.RETURN_CALL_INDIRECT, OpCode.RETURN_CALL_REF ->
                if (indirectMaySuspend(ins)) throw AsyncifyUnsupported("止まりうる関数への末尾呼び出し（${ins.opcode()}。末尾呼び出しの提案）には対応していない") else false
            else -> false
        }

        /**
         * 巻き直しで、止まった呼び出しをやり直すときに引数が要るか。定義済みの関数への直接の `call` は、呼ばれた側が入口で
         * 自分の生きているローカルを戻す（引数のローカルも、要るものは退避している）ので要らない。燃料切れの呼び出し（[WasmAsync.FUEL]）は、
         * 巻き直しで着いたときに引数を見ない（`onFuelExhaustedUnwindable`）
         */
        private fun needsArgsOnRewind(ins: AnnotatedInstruction): Boolean = when {
            isYieldCall(ins) -> false
            ins.opcode() == OpCode.CALL -> ins.operand(0).toInt() < importedFuncs
            else -> true
        }

        private val suspendMemo = HashMap<Node, Boolean>()

        private fun hasSuspend(n: Node): Boolean = suspendMemo.getOrPut(n) {
            when (n) {
                is Leaf -> isSuspendCall(n.ins)
                is Struct -> n.body.any(::hasSuspend) || (n.els?.any(::hasSuspend) ?: false)
            }
        }

        // --- ブロックの型 ---

        /** (params, results, ブロック型のバイト列の終わり) */
        private fun blockSig(ins: AnnotatedInstruction): Triple<List<Int>, List<Int>, Int> {
            val r = Reader(wasm, ins.address() + 1, bodyEnd)
            val b = wasm[r.pos].toInt() and 0xFF
            return when {
                b == 0x40 -> {
                    r.pos++
                    Triple(emptyList(), emptyList(), r.pos)
                }
                b == 0x63 || b == 0x64 -> {
                    r.pos++
                    val ht = r.sleb()
                    Triple(emptyList(), listOf(heapRef(ht, b == 0x63)), r.pos)
                }
                b in 0x60..0x7F -> {
                    r.pos++
                    Triple(emptyList(), listOf(b), r.pos)
                }
                else -> {
                    val idx = r.sleb().toInt()
                    val s = exactSig(idx)
                    Triple(s.params, s.results, r.pos)
                }
            }
        }

        /**
         * 引数のない、結果が [results] のブロック型。結果が2つ以上なら、足した型の番号で書く（multi-value。#425）。
         * 参照は null を許す型にする（#1059。変換が足す `$body`・最後のランの `if` は、巻き直しの間にダミーの null を通す）
         */
        private fun blockType(out: Sink, results: List<Int>) {
            when (results.size) {
                0 -> out.u8(0x40)
                1 -> out.valType(nullable(results[0]))
                else -> out.sleb(blockTypeIdx(emptyList(), results.map(::nullable)).toLong())
            }
        }

        private fun dummies(out: Sink, types: List<Int>) {
            for (t in types) when (t) {
                I32 -> { out.u8(0x41); out.u8(0) }
                I64 -> { out.u8(0x42); out.u8(0) }
                F32 -> { out.u8(0x43); repeat(4) { out.u8(0) } }
                F64 -> { out.u8(0x44); repeat(8) { out.u8(0) } }
                // ref.null 0x7B は正しくない。v128 を結果に持つものは、ローカル変数と同じく断る（ADR 0316。#851）
                V128 -> throw AsyncifyUnsupported("SIMD（v128）の値を結果に持つ関数・ブロックには対応していない")
                else -> { out.u8(0xD0); out.heapType(t) }
            }
        }

        // --- 型の追跡 ---

        /**
         * 囲んでいるラベルの型（[l] は内側から数える。#1059）。関数の本体、待ち点を含む構造の順に、外側から積んでいる。
         * loop は引数、それ以外は結果。型は元のコードのもの（null を許さない参照も、そのまま）
         */
        private fun labelTypes(l: Int): List<Int>? = labelStack.getOrNull(labelStack.size - 1 - l)

        /** `br`・`br_if` のラベル */
        private fun branchLabel(ins: AnnotatedInstruction): Int = Reader(wasm, ins.address() + 1, endOf[ins]!!).leb().toInt()

        private fun effect(ins: AnnotatedInstruction, st: TypeStack) {
            val op = ins.opcode().opcode()
            when (op) {
                0x00, 0x0C, 0x0E, 0x0F, 0x12, 0x13 -> st.kill()
                0x15 -> {
                    st.pop()
                    st.kill()
                }
                0x01 -> Unit
                0x08 -> {
                    st.pop(tagSigs[ins.operand(0).toInt()].params.size)
                    st.kill()
                }
                0x0A -> {
                    st.pop()
                    st.kill()
                }
                // br_if: 落ちる側に残るのは、ラベルの型の値（検証もそう積む。分岐に運ぶ値が部分型でも、ラベルの型になる。#1059）
                0x0D -> {
                    st.pop()
                    labelTypes(branchLabel(ins))?.let { labelTypes ->
                        st.pop(labelTypes.size)
                        labelTypes.forEach(st::push)
                    }
                }
                0x10 -> call(st, exactFuncSigs[ins.operand(0).toInt()])
                0x11 -> {
                    st.pop()
                    call(st, exactSig(ins.operand(0).toInt()))
                }
                0x14 -> {
                    st.pop()
                    call(st, exactSig(ins.operand(0).toInt()))
                }
                0x1A -> st.pop()
                0x1B -> {
                    st.pop()
                    val a = st.pop()
                    val b = st.pop()
                    st.push(if (a == BOT) b else a)
                }
                0x1C -> {
                    st.pop()
                    st.pop(2)
                    // 型付きの select の注釈は vec(valtype)（数は 1 なので 1 バイト）。(ref null <ヒープ型>)・(ref <ヒープ型>) は
                    // 先頭のバイト（0x63・0x64）の後にヒープ型の sleb が続く。結果の型は [heapRef] で正確に積む（#1059）
                    val r = Reader(wasm, ins.address() + 2, endOf[ins]!!)
                    val t = r.u8()
                    st.push(if (t == 0x63 || t == 0x64) heapRef(r.sleb(), t == 0x63) else t)
                }
                0x20 -> st.push(localTypes[ins.operand(0).toInt()])
                0x21 -> st.pop()
                0x22 -> {
                    st.pop()
                    st.push(localTypes[ins.operand(0).toInt()])
                }
                0x23 -> st.push(globalTypes[ins.operand(0).toInt()])
                0x24 -> st.pop()
                0x25 -> {
                    st.pop()
                    st.push(tableTypes[ins.operand(0).toInt()])
                }
                0x26 -> st.pop(2)
                in 0x28..0x35 -> {
                    st.pop()
                    st.push(
                        when (op) {
                            0x28, in 0x2C..0x2F -> I32
                            0x2A -> F32
                            0x2B -> F64
                            else -> I64
                        },
                    )
                }
                in 0x36..0x3E -> st.pop(2)
                0x3F -> st.push(I32)
                0x40 -> {
                    st.pop()
                    st.push(I32)
                }
                0x41 -> st.push(I32)
                0x42 -> st.push(I64)
                0x43 -> st.push(F32)
                0x44 -> st.push(F64)
                0x45, 0x50 -> un(st, I32)
                in 0x46..0x4F, in 0x51..0x66 -> bin(st, I32)
                in 0x67..0x69 -> un(st, I32)
                in 0x6A..0x78 -> bin(st, I32)
                in 0x79..0x7B -> un(st, I64)
                in 0x7C..0x8A -> bin(st, I64)
                in 0x8B..0x91 -> un(st, F32)
                in 0x92..0x98 -> bin(st, F32)
                in 0x99..0x9F -> un(st, F64)
                in 0xA0..0xA6 -> bin(st, F64)
                in 0xA7..0xAB, 0xBC -> un(st, I32)
                in 0xAC..0xB1, 0xBD -> un(st, I64)
                in 0xB2..0xB6, 0xBE -> un(st, F32)
                in 0xB7..0xBB, 0xBF -> un(st, F64)
                0xC0, 0xC1 -> un(st, I32)
                in 0xC2..0xC4 -> un(st, I64)
                0xD0 -> {
                    // ref.null のヒープ型は sleb。抽象ヒープ型（func・struct・any など）は 1 バイトの負の数で、略記のバイトと同じ番号になる。
                    // 型の番号（0 以上。`ref.null $s`）も、[heapRef] で正確な型にする（#1059）
                    st.push(heapRef(Reader(wasm, ins.address() + 1, endOf[ins]!!).sleb(), true))
                }
                0xD1 -> un(st, I32)
                // ref.func: 関数の型の、null でない参照（#1059。前は funcref と同じに扱う印で、待ち点をまたぐと型を失った）
                0xD2 -> st.push(typedRef(funcTypeIdx[ins.operand(0).toInt()], false))
                0xD3 -> bin(st, I32)
                // ref.as_non_null
                0xD4 -> st.push(nonNull(st.pop()))
                // br_on_null: 落ちる側は、ラベルの型の値の上に null でない参照（br_if と同じく、ラベルの型で積む）
                0xD5 -> {
                    val ref = nonNull(st.pop())
                    labelTypes(ins.operand(0).toInt())?.let { labelTypes ->
                        st.pop(labelTypes.size)
                        labelTypes.forEach(st::push)
                    }
                    st.push(ref)
                }
                // br_on_non_null: 落ちる側は、ラベルの型の最後（分岐が運ぶ参照）を除いた値
                0xD6 -> {
                    st.pop()
                    labelTypes(ins.operand(0).toInt())?.let { labelTypes ->
                        val carried = labelTypes.subList(0, maxOf(labelTypes.size - 1, 0))
                        st.pop(carried.size)
                        carried.forEach(st::push)
                    }
                }
                in 0xFB00..0xFBFF -> gcEffect(ins, op, st)
                in 0xFC00..0xFC03 -> un(st, I32)
                in 0xFC04..0xFC07 -> un(st, I64)
                0xFC08, 0xFC0A, 0xFC0B, 0xFC0C, 0xFC0E, 0xFC11 -> st.pop(3)
                0xFC09, 0xFC0D -> Unit
                0xFC0F -> {
                    st.pop(2)
                    st.push(I32)
                }
                0xFC10 -> st.push(I32)
                else -> throw AsyncifyUnsupported("命令 ${ins.opcode()}（SIMD・アトミック・GC などの拡張）には対応していない")
            }
        }

        /** GC の命令（`0xFB` の接頭辞。#1059）の型の働き。結果の型は即値と型のセクション（[structFields]・[arrayElems]）から引く */
        private fun gcEffect(ins: AnnotatedInstruction, op: Int, st: TypeStack) {
            fun ti() = ins.operand(0).toInt()
            when (op and 0xFF) {
                // struct.new: フィールドの数だけ取り出す
                0x00 -> {
                    st.pop(structFields.getOrNull(ti())?.size ?: throw AsyncifyUnsupported("型 ${ti()} は struct の型でない"))
                    st.push(typedRef(ti(), false))
                }
                0x01 -> st.push(typedRef(ti(), false))
                0x02 -> {
                    st.pop()
                    val f = structFields.getOrNull(ti()) ?: throw AsyncifyUnsupported("型 ${ti()} は struct の型でない")
                    st.push(f.getOrNull(ins.operand(1).toInt()) ?: throw AsyncifyUnsupported("struct の型 ${ti()} にフィールド ${ins.operand(1)} がない"))
                }
                0x03, 0x04 -> un(st, I32)
                0x05 -> st.pop(2)
                // array.new・array.new_data・array.new_elem
                0x06, 0x09, 0x0A -> {
                    st.pop(2)
                    st.push(typedRef(ti(), false))
                }
                0x07 -> {
                    st.pop()
                    st.push(typedRef(ti(), false))
                }
                0x08 -> {
                    st.pop(ins.operand(1).toInt())
                    st.push(typedRef(ti(), false))
                }
                0x0B -> {
                    st.pop(2)
                    st.push(arrayElems.getOrNull(ti())?.takeIf { it != BOT } ?: throw AsyncifyUnsupported("型 ${ti()} は array の型でない"))
                }
                0x0C, 0x0D -> bin(st, I32)
                0x0E -> st.pop(3)
                0x0F -> un(st, I32)
                // array.fill・array.init_data・array.init_elem
                0x10, 0x12, 0x13 -> st.pop(4)
                0x11 -> st.pop(5)
                // ref.test・ref.test null
                0x14, 0x15 -> un(st, I32)
                // ref.cast・ref.cast null
                0x16, 0x17 -> {
                    st.pop()
                    st.push(heapRef(ins.operand(0), op == 0xFB17))
                }
                // br_on_cast（落ちる側は rt1 から rt2 を引いた型）・br_on_cast_fail（落ちる側は rt2）。flags の bit 0 が rt1、bit 1 が rt2 の null を許すか
                0x18, 0x19 -> {
                    st.pop()
                    val flags = ins.operand(0).toInt()
                    val rt1 = heapRef(ins.operand(2), flags and 1 != 0)
                    val rt2 = heapRef(ins.operand(3), flags and 2 != 0)
                    // 落ちる側は、ラベルの型の最後を除いた値の上に、引いた型（br_if と同じく、ラベルの型で積む）
                    labelTypes(ins.operand(1).toInt())?.let { labelTypes ->
                        val carried = labelTypes.subList(0, maxOf(labelTypes.size - 1, 0))
                        st.pop(carried.size)
                        carried.forEach(st::push)
                    }
                    st.push(if (op == 0xFB18) (if (flags and 2 != 0) nonNull(rt1) else rt1) else rt2)
                }
                // any.convert_extern・extern.convert_any（null を許すかは引き継ぐ）
                0x1A -> st.push(if (isNonNull(st.pop())) NON_NULL_ABS or 0x6E else 0x6E)
                0x1B -> st.push(if (isNonNull(st.pop())) NON_NULL_ABS or 0x6F else 0x6F)
                0x1C -> {
                    st.pop()
                    st.push(NON_NULL_ABS or 0x6C)
                }
                0x1D, 0x1E -> un(st, I32)
                else -> throw AsyncifyUnsupported("命令 ${ins.opcode()}（GC の提案）には対応していない")
            }
        }

        private fun call(st: TypeStack, s: Sig) {
            st.pop(s.params.size)
            s.results.forEach(st::push)
        }

        private fun un(st: TypeStack, r: Int) {
            st.pop()
            st.push(r)
        }

        private fun bin(st: TypeStack, r: Int) {
            st.pop(2)
            st.push(r)
        }

        private fun structEffect(n: Struct, st: TypeStack) {
            val (params, results, _) = blockSig(n.open)
            if (n.open.opcode() == OpCode.IF) st.pop()
            st.pop(params.size)
            results.forEach(st::push)
        }

        // --- 出力 ---

        /**
         * 待ち点を含むブロックの中身。入るとき、スタックにはブロックの引数 [params] だけがある。[m] は $body の中で開いている待ち点の構造の数。
         *
         * 引数は入口で専用の一時ローカルに移す（#425）。巻き直しの間も移す。止まった呼び出しを含む構造なら、ブロックの直前に、
         * 戻したローカルから「外から最後に入ったときの引数」を積んでいる（loop の2回目以降で止まったなら、今の繰り返しの値ではない）。
         * 止まった呼び出しより前の構造なら、移した値は使わない。loop の先頭への分岐で積まれた引数も、同じ入口で移す。
         *
         * 専用の引数ローカルを読むのは、最初の待ち点より前のラン（`emitRun` の prefix と、畳んだ燃料の確かめ（#338）の直前のラン `emitCondRun` の
         * prefix。どちらも `if (state == NORMAL)` の中で、NORMAL のときだけ動く）と、待ち点のない最後のランだけ（#447 の不変条件。クラスの KDoc を参照）。最初の待ち点の後の `pending` は退避する一時ローカルと結果の
         * 専用ローカルに替わるので、巻き直しで入口に書いた古い値は読まれない。中身が空の最後のラン（`!hasCode`）は包みのない
         * `local.get` で `pending`（専用の引数ローカル・共有の一時ローカル・結果の専用ローカル）を積み、REWINDING のままでも読まれて
         * 外側の構造の結果の専用ローカルへ送られる。古い値でも害がないのは、その連鎖の行き先が NORMAL のときだけ動くランの prefix か、
         * `$body` の結果（NORMAL でしか届かない）だけだから
         */
        private fun emitSuspendBody(out: Sink, nodes: List<Node>, results: List<Int>, m: Int, params: List<Int> = emptyList()) {
            // 専用のローカルに（巻き直しで、止まった呼び出しより前の構造を通るときにも書かれるので、ほかと共有しない）。
            // 巻き直しでは古い値で上書きする。読む場所と、古い値でも害がない理由は KDoc とクラスの KDoc を参照（#447）
            var pending: List<Int> = params.map { newLocal(it).also(dedicated::add) }
            for (p in pending.reversed()) {
                out.u8(0x21); out.leb(p)
            }
            var st = TypeStack(params)
            val run = ArrayList<Node>()
            for (node in nodes) {
                if (st.unreachable || !hasSuspend(node)) {
                    run += node
                    when (node) {
                        is Leaf -> effect(node.ins, st)
                        is Struct -> structEffect(node, st)
                    }
                    continue
                }
                if (node is Struct && node.open.address() in checkAt) {
                    // 燃料の残りの確かめ（#338）: 1 つの呼び出しの場所に畳む（[emitFoldedCheck]）
                    val (get, set) = checkShape(node)
                    check(st.types.lastOrNull() == I32) { "燃料の確かめの条件が i32 でない" }
                    val keep = st.types.subList(0, st.types.size - 1).map(::alloc)
                    // 条件をよけておく一時ローカル（条件の下に移す値があるときだけ。退避しない）
                    val cond = if (keep.isEmpty()) -1 else alloc(I32)
                    pending.forEach(::release)
                    emitCondRun(out, pending, run, keep, cond)
                    if (cond >= 0) release(cond)
                    run.clear()
                    savedTemps += keep
                    recordSite((node.body[1] as Leaf).ins, keep)
                    emitFoldedCheck(out, get, set, m + 1)
                    pending = keep
                    st = TypeStack(pending.map { localTypes[it] })
                    continue
                }
                val consumed: Int
                val callSig: Sig?
                when (node) {
                    is Leaf -> {
                        callSig = when (node.ins.opcode()) {
                            OpCode.CALL -> exactFuncSigs[node.ins.operand(0).toInt()]
                            else -> exactSig(node.ins.operand(0).toInt())
                        }
                        consumed = callSig.params.size + if (node.ins.opcode() == OpCode.CALL) 0 else 1
                    }
                    is Struct -> {
                        callSig = null
                        // 引数を持つブロック（multi-value）は、引数も一時ローカルに移し、ブロックの直前に積み直す（#425）
                        val (params, _, _) = blockSig(node.open)
                        consumed = params.size + if (node.open.opcode() == OpCode.IF) 1 else 0
                    }
                }
                // 前のランを閉じる: スタックをすべて一時ローカルに移す
                val spill = st.types.map(::alloc)
                pending.forEach(::release)
                emitRun(out, pending, run, spill)
                run.clear()
                val keep = spill.subList(0, spill.size - consumed)
                val args = spill.subList(spill.size - consumed, spill.size)
                // 巻き直しで読む一時ローカル（[savedTemps]）
                savedTemps += keep
                // 呼ばれる側の引数が null を許さない参照なら、巻き直しでやり直す呼び出しにも null でない値が要る（`ref.as_non_null` で積む。#1059）ので、退避する
                val argNonNull = if (node is Leaf) {
                    val p = calleeParams(node.ins, callSig!!)
                    args.indices.map { isNonNull(localTypes[args[it]]) && isNonNull(p[it]) }
                } else {
                    emptyList()
                }
                // 呼び出しの後まで残す引数: 止まったとき（巻き戻し）に、呼び出しの前に読んだ値のまま退避される（上書きは呼び出しが戻ってから）
                val keepArgs = if (node is Leaf) {
                    val all = needsArgsOnRewind(node.ins)
                    args.indices.map { all || argNonNull[it] }
                } else {
                    emptyList()
                }
                if (node is Struct) savedTemps += args else args.forEachIndexed { j, a -> if (keepArgs[j]) savedTemps += a }
                val resultTemps: List<Int>
                when (node) {
                    is Leaf -> {
                        recordSite(node.ins, keep + args.filterIndexed { j, _ -> keepArgs[j] })
                        resultTemps = emitCallSite(out, node.ins, args, argNonNull, keepArgs, callSig!!.results, m)
                    }
                    is Struct -> {
                        val (params, res, btEnd) = blockSig(node.open)
                        // 巻き直しが通る: 見出し 1 つと、積み直す引数（`if` は条件も）・受け取る結果（#1279）
                        passes += 1 + args.size + res.size
                        for (a in args) {
                            out.u8(0x20); out.leb(a)
                            clearTemp(out, a, normalOnly = true)
                        }
                        // 見出し（try_table の catch のラベルは外側から数えるので、そのままでよい）
                        val headerEnd = if (node.open.opcode() == OpCode.TRY_TABLE) endOf[node.open]!! else btEnd
                        if ((params + res).none(::isNonNull)) {
                            out.bytes(wasm, node.open.address(), headerEnd - node.open.address())
                        } else {
                            // null を許さない参照の引数・結果を持つ構造は、null を許す型に替える（#1059。巻き直しの間は、引数に古い値・null が、
                            // 結果にダミーの null が通る。元のコードの分岐が運ぶ値は部分型なので通る。中身へ積み戻すところで `ref.as_non_null` する）
                            out.u8(node.open.opcode().opcode())
                            val np = params.map(::nullable)
                            val nr = res.map(::nullable)
                            if (np.isEmpty() && nr.size <= 1) blockType(out, nr) else out.sleb(blockTypeIdx(np, nr).toLong())
                            out.bytes(wasm, btEnd, headerEnd - btEnd)
                        }
                        labelStack += if (node.open.opcode() == OpCode.LOOP) params else res
                        if (siteTemps != null) enclosingTemps += keep + args
                        emitSuspendBody(out, node.body, res, m + 1, params)
                        if (node.els != null) {
                            out.u8(0x05)
                            emitSuspendBody(out, node.els, res, m + 1, params)
                        }
                        if (siteTemps != null) enclosingTemps.removeAt(enclosingTemps.size - 1)
                        labelStack.removeAt(labelStack.size - 1)
                        out.u8(0x0B)
                        args.forEach(::release)
                        // 結果は専用のローカルに（巻き直し中にも書かれるので、ほかと共有しない）
                        resultTemps = res.map { newLocal(it).also(dedicated::add) }
                        for (t in resultTemps.reversed()) {
                            out.u8(0x21); out.leb(t)
                        }
                    }
                }
                pending = keep + resultTemps
                st = TypeStack(pending.map { localTypes[it] })
            }
            // 最後のラン
            val hasCode = run.isNotEmpty()
            if (!hasCode) {
                for (p in pending) {
                    out.u8(0x20); out.leb(p)
                    clearTemp(out, p, normalOnly = true)
                }
            } else {
                normalRuns++
                passes++
                out.u8(0x23); out.leb(stateGlobal); out.u8(0x45)
                out.u8(0x04); blockType(out, results)
                for (p in pending) getForCode(out, p)
                for (n in run) emitPlain(out, n, 0)
                out.u8(0x05)
                dummies(out, results)
                out.u8(0x0B)
            }
            pending.forEach(::release)
        }

        /**
         * 一時ローカル [t] を、元のコード（ラン・呼び出し）が使う値として積む。[nonNull] なら `ref.as_non_null` を足す
         * （一時ローカルは null を許す型で宣言している。#1059）。中身が空の最後のラン（巻き直しの間にも読まれる）には使わない
         */
        private fun getForCode(out: Sink, t: Int, nonNull: Boolean = isNonNull(localTypes[t]), clear: Boolean = true) {
            out.u8(0x20); out.leb(t)
            if (nonNull) out.u8(0xD4)
            if (clear) clearTemp(out, t)
        }

        /**
         * 読み終えた参照の一時ローカル [t] を null で上書きする（#1059）。退避するローカルは関数ごとに決まった集合（[savedTemps]）なので、
         * 使い終わった参照が残ると、後の待ち点で退避される（保存の写しで殺される・GC の数え直しの根になる。exnref なら GC の数え直しをやめさせる）。
         * 一時ローカルは、書いてから一度だけ読む。構造の結果の専用ローカル（退避しない）と、数値は変えない
         */
        private fun clearTemp(out: Sink, t: Int, normalOnly: Boolean = false) {
            val type = localTypes[t]
            if (t in dedicated || !isRef(type)) return
            if (normalOnly) {
                // 巻き直しの間にも読まれる場所（待ち点の構造の引数・中身が空の最後のラン）では、NORMAL のときだけ上書きする。
                // 一時ローカルは使い回すので、止まった呼び出しより前の構造を巻き直しで通るときに上書きすると、入口で戻したばかりの
                // 後ろの待ち点の keep（同じ一時ローカル）が null になってしまう。値が読まれたあとに残る分は、巻き戻しの時点で
                // すでに null にしてあった値の写しなので、そのままでよい
                passes++
                out.u8(0x23); out.leb(stateGlobal); out.u8(0x45)
                out.u8(0x04); out.u8(0x40)
            }
            out.u8(0xD0); out.heapType(type)
            out.u8(0x21); out.leb(t)
            if (normalOnly) out.u8(0x0B)
        }

        /**
         * 待ち点の呼び出しの、呼ばれる側の引数の型（引数の型を替えた関数は null を許す型）。`call_indirect` は最後に表の番号（i32）、
         * `call_ref` は最後に関数の参照（`(ref null $t)`。#1090。null を許す型なので、参照の一時ローカルに `ref.as_non_null` を足さない）
         */
        private fun calleeParams(ins: AnnotatedInstruction, callSig: Sig): List<Int> = when (ins.opcode()) {
            OpCode.CALL -> if (ins.operand(0).toInt() - importedFuncs in retypedParamFuncs) callSig.params.map(::nullable) else callSig.params
            OpCode.CALL_REF -> callSig.params + typedRef(ins.operand(0).toInt(), true)
            else -> callSig.params + I32
        }

        /** ランを `if (state == NORMAL)` で包んで出す。[prefix] を積んでから始め、最後にスタックを [suffix] に移す */
        private fun emitRun(out: Sink, prefix: List<Int>, nodes: List<Node>, suffix: List<Int>) {
            if (prefix.isEmpty() && nodes.isEmpty() && suffix.isEmpty()) return
            normalRuns++
            passes++
            out.u8(0x23); out.leb(stateGlobal); out.u8(0x45)
            out.u8(0x04); out.u8(0x40)
            for (p in prefix) getForCode(out, p)
            for (n in nodes) emitPlain(out, n, 0)
            for (s in suffix.reversed()) {
                out.u8(0x21); out.leb(s)
            }
            out.u8(0x0B)
        }

        /**
         * 燃料の確かめの直前のラン（#338）。[emitRun] と同じく `if (state == NORMAL)` で包むが、結果を i32 にして、ランの最後に
         * スタックの一番上にある確かめの条件（`fuel < 0`）を残す。巻き直し・巻き戻しの間（NORMAL でない）は 1 を残す
         * （畳んだ確かめに入り、止まった呼び出しかを番号で見る。[emitFoldedCheck]）。条件の下の値は [suffix] に移す。
         * そのときは条件を [cond]（退避しない一時ローカル）によけてから移し、積み直す
         */
        private fun emitCondRun(out: Sink, prefix: List<Int>, nodes: List<Node>, suffix: List<Int>, cond: Int) {
            normalRuns++
            passes++
            out.u8(0x23); out.leb(stateGlobal); out.u8(0x45)
            out.u8(0x04); out.u8(I32)
            for (p in prefix) getForCode(out, p)
            for (n in nodes) emitPlain(out, n, 0)
            if (suffix.isNotEmpty()) {
                out.u8(0x21); out.leb(cond)
                for (s in suffix.reversed()) {
                    out.u8(0x21); out.leb(s)
                }
                out.u8(0x20); out.leb(cond)
            }
            out.u8(0x05)
            out.u8(0x41); out.sleb(1)
            out.u8(0x0B)
        }

        /**
         * 燃料の確かめ `if (fuel < 0) { fuel = kibi.fuel(fuel) }`（挿入が `FuelSites.checks` の位置に出したもの）を、
         * 1 つの呼び出しの場所に畳んで出す（#338。ADR 0329 の「ランをまとめる」）。条件は直前のラン（[emitCondRun]）が積む。
         *
         * `if <条件> { if (state == NORMAL || k == K) { fuel を積む; call kibi.async_fuel; <巻き戻しなら k = K で $unwind へ>; fuel に入れる } }`
         *
         * 待ち点の構造として出す形（条件を一時ローカルに移して退避し、`if` の中に引数と結果のランを 2 つ持つ）より小さく、
         * 待たない道では条件の出し入れがない。巻き直しの間は、条件が 1 なので中に入り、番号が合う呼び出しだけをやり直す。
         * そのとき積む fuel は退避していない古い値（か、テスト用のごみ）だが、巻き直しで着いた `kibi.async_fuel` は引数を見ない
         * （[needsArgsOnRewind]）ので害はない。[m] は $body の中で開いている待ち点の構造の数（畳んだ `if` を含む）
         */
        private fun emitFoldedCheck(out: Sink, get: Leaf, set: Leaf, m: Int) {
            val k = siteCount++
            foldedChecks++
            out.u8(0x04); out.u8(0x40)
            out.u8(0x23); out.leb(stateGlobal); out.u8(0x45)
            out.u8(0x20); out.leb(kLocal); out.u8(0x41); out.sleb(k.toLong()); out.u8(0x46)
            out.u8(0x72)
            out.u8(0x04); out.u8(0x40)
            emitPlain(out, get, 0)
            out.u8(0x10); out.leb(asyncFuelFunc)
            yieldSites++
            emitUnwindBranch(out, k, m + 3)
            emitPlain(out, set, 0)
            out.u8(0x0B)
            out.u8(0x0B)
        }

        /**
         * 燃料の確かめの `if`（`FuelSites.checks` の位置）の中身が、挿入の出す形（残りを読む、燃料切れの呼び出し、残りに書く）かを確かめ、
         * 読む命令と書く命令を返す。位置は挿入の結果から渡されたもので、命令の形を真似て探してはいない（#389 と同じ方針）。
         * 合わなければ内部の誤りとして、変換できない（`AsyncifyUnsupported`）として断る
         */
        private fun checkShape(n: Struct): Pair<Leaf, Leaf> {
            val b = n.body
            val (params, results, _) = blockSig(n.open)
            val ok = n.els == null && params.isEmpty() && results.isEmpty() && b.size == 3 && b.all { it is Leaf } && run {
                val get = (b[0] as Leaf).ins
                val set = (b[2] as Leaf).ins
                isYieldCall((b[1] as Leaf).ins) && get.operand(0) == set.operand(0) && (
                    (get.opcode() == OpCode.LOCAL_GET && set.opcode() == OpCode.LOCAL_SET) ||
                        (get.opcode() == OpCode.GLOBAL_GET && set.opcode() == OpCode.GLOBAL_SET)
                    )
            }
            check(ok) { "燃料の確かめの位置 ${n.open.address()} の中身が、確かめの形でない" }
            return b[0] as Leaf to b[2] as Leaf
        }

        private fun emitCallSite(out: Sink, ins: AnnotatedInstruction, args: List<Int>, argNonNull: List<Boolean>, keepArgs: List<Boolean>, results: List<Int>, m: Int): List<Int> {
            val k = siteCount++
            // if (state == NORMAL || k == K)
            out.u8(0x23); out.leb(stateGlobal); out.u8(0x45)
            out.u8(0x20); out.leb(kLocal); out.u8(0x41); out.sleb(k.toLong()); out.u8(0x46)
            out.u8(0x72)
            out.u8(0x04); out.u8(0x40)
            // 呼ばれる側の引数が null を許す型なら `ref.as_non_null` を足さない（巻き直しでは、退避していない null を渡す）。
            // 巻き直しで使う引数（[keepArgs]）は、呼び出しの前には上書きしない（止まったときに、元の参照のまま退避するため）
            args.forEachIndexed { j, a -> getForCode(out, a, argNonNull[j], clear = !keepArgs[j]) }
            if (isYieldCall(ins)) {
                // 止まりうる関数の中の燃料切れ: 巻き戻せる燃料切れの import を呼ぶ（#339）
                out.u8(0x10); out.leb(asyncFuelFunc)
                yieldSites++
            } else if (ins.opcode() == OpCode.CALL) {
                out.u8(0x10); out.leb(remap(ins.operand(0)))
            } else {
                out.bytes(wasm, ins.address(), endOf[ins]!! - ins.address())
            }
            args.forEach(::release)
            // 巻き戻し中なら k = K として $unwind へ
            emitUnwindBranch(out, k, m + 3)
            // 止まらずに戻ってきたら、使い終わった引数の参照を上書きする
            args.forEachIndexed { j, a -> if (keepArgs[j]) clearTemp(out, a) }
            val temps = results.map(::alloc)
            for (t in temps.reversed()) {
                out.u8(0x21); out.leb(t)
            }
            out.u8(0x0B)
            return temps
        }

        /** 命令が [inner] 個の構造の中にあるとき、そこから見たラベル [l] が、囲む待ち点を含む構造（と関数の本体）なら、その元の型。中の構造なら `null`（変えていない） */
        private fun outerLabelTypes(l: Long, inner: Int): List<Int>? = if (l < inner) null else labelTypes((l - inner).toInt())

        /**
         * 条件付きの分岐の落ちる側で、スタックの上の [carried]（分岐が運ぶ値。ラベルの型）のうち、元の型が null を許さない参照のものを
         * `ref.as_non_null` で戻す（#1059）。null を許す型に替えたラベルへの分岐は、落ちる側もラベルの型（null を許す型）で積むので、
         * 後ろの命令（null を許さない参照を取る呼び出しなど）が検証に通らなくなる。一番下の対象から上を一時ローカルに移して積み直す
         * （移すだけで待ち点はまたがないので、巻き直しで読まない。退避しない）
         */
        private fun restoreCarried(out: Sink, carried: List<Int>?) {
            if (carried == null) return
            val low = carried.indexOfFirst(::isNonNull)
            if (low < 0) return
            if (low == carried.size - 1) {
                out.u8(0xD4)
                return
            }
            val temps = ArrayList<Int>()
            for (i in carried.size - 1 downTo low) {
                val t = alloc(carried[i])
                out.u8(0x21); out.leb(t)
                temps += t
            }
            for (i in low until carried.size) {
                val t = temps[carried.size - 1 - i]
                out.u8(0x20); out.leb(t)
                if (isNonNull(carried[i])) out.u8(0xD4)
                clearTemp(out, t)
            }
            temps.forEach(::release)
        }

        /**
         * 落ちる側の上に新しい値（`br_on_null` の参照・`br_on_cast` の型）が積まれる分岐では、その下の運ぶ値 [carried] に
         * null を許さない参照があると、積み直せない（上の値の型を追っていない）ので断る（#1059）
         */
        private fun rejectCarried(carried: List<Int>?, what: String) {
            if (carried != null && carried.any(::isNonNull)) {
                throw AsyncifyUnsupported("null を許さない参照を運ぶラベルへの $what には対応していない（落ちる側で、運ぶ値を null を許さない型に戻せない）")
            }
        }

        /** 変えない命令を写す。[inner] はラン（`if` で包んだ）の中で開いている構造の数。それより外への分岐は 1 深くする */
        private fun emitPlain(out: Sink, node: Node, inner: Int) {
            fun label(l: Long) = if (l >= inner) l + 1 else l
            when (node) {
                is Leaf -> {
                    val ins = node.ins
                    val end = endOf[ins]!!
                    // 燃料の課金: 後で定数を差し替える（#389。課金はいつもランの中にあり、ここから出る）
                    if (ins.address() in chargeAt) holes += longArrayOf(out.size().toLong(), (end - ins.address()).toLong(), ins.operand(0))
                    when (ins.opcode()) {
                        OpCode.BR, OpCode.BR_IF -> {
                            val l = Reader(wasm, ins.address() + 1, end).leb()
                            out.u8(ins.opcode().opcode())
                            out.leb(label(l))
                            // 落ちる側に残る値は、ラベルの型（null を許す型に替えたもの）になる。元のコードが null を許さない型で使うので戻す（#1059）
                            if (ins.opcode() == OpCode.BR_IF) restoreCarried(out, outerLabelTypes(l, inner))
                        }
                        OpCode.BR_TABLE -> {
                            val r = Reader(wasm, ins.address() + 1, end)
                            val n = r.leb()
                            out.u8(0x0E)
                            out.leb(n)
                            repeat(n.toInt() + 1) { out.leb(label(r.leb())) }
                        }
                        OpCode.CALL, OpCode.RETURN_CALL, OpCode.REF_FUNC -> {
                            if (ins.opcode() == OpCode.CALL && ins.operand(0).toInt() - importedFuncs in retypedResultFuncs) {
                                // 結果の型を替えた関数（#1059）は、待ち点（emitCallSite）でしか呼ばない。ここに来るのは到達できないところだけなので、
                                // 結果の型が合わない呼び出しの代わりに unreachable を置く（後ろの命令の型は、到達できない分だけ何でも通る）
                                out.u8(0x00)
                            } else {
                                out.u8(ins.opcode().opcode())
                                out.leb(remap(ins.operand(0)))
                            }
                        }
                        OpCode.LOCAL_GET, OpCode.LOCAL_TEE -> {
                            out.bytes(wasm, ins.address(), end - ins.address())
                            // null を許す型で宣言し直したローカル（#1059。[rewrite]。引数の型を替えた関数では引数も）は、元の型に戻す。
                            // 到達できるところでは、元のプログラムが書いた後（引数は、呼ぶ側が null でない値を渡した後）でしか読まない
                            val x = ins.operand(0).toInt()
                            if (x in (if (paramsRetyped) 0 else sig.params.size) until origLocals && isNonNull(localTypes[x])) out.u8(0xD4)
                        }
                        OpCode.BR_ON_NULL, OpCode.BR_ON_NON_NULL -> {
                            val l = ins.operand(0)
                            out.u8(ins.opcode().opcode())
                            out.leb(label(l))
                            val labelTypes = outerLabelTypes(l, inner)
                            if (ins.opcode() == OpCode.BR_ON_NON_NULL) {
                                restoreCarried(out, labelTypes?.dropLast(1))
                            } else {
                                rejectCarried(labelTypes, "br_on_null")
                            }
                        }
                        OpCode.BR_ON_CAST, OpCode.BR_ON_CAST_FAIL -> {
                            // 0xFB、sub、flags、ラベル、ヒープ型 2 つ。ラベルの後ろはそのまま写す
                            val r = Reader(wasm, ins.address(), end)
                            r.u8()
                            r.leb()
                            r.u8()
                            out.bytes(wasm, ins.address(), r.pos - ins.address())
                            val l = r.leb()
                            out.leb(label(l))
                            out.bytes(wasm, r.pos, end - r.pos)
                            rejectCarried(outerLabelTypes(l, inner)?.dropLast(1), if (ins.opcode() == OpCode.BR_ON_CAST) "br_on_cast" else "br_on_cast_fail")
                        }
                        else -> out.bytes(wasm, ins.address(), end - ins.address())
                    }
                }
                is Struct -> {
                    val (_, _, btEnd) = blockSig(node.open)
                    out.bytes(wasm, node.open.address(), btEnd - node.open.address())
                    if (node.open.opcode() == OpCode.TRY_TABLE) {
                        val r = Reader(wasm, btEnd, endOf[node.open]!!)
                        val n = r.leb()
                        out.leb(n)
                        repeat(n.toInt()) {
                            val kind = r.u8()
                            out.u8(kind)
                            if (kind == 0 || kind == 1) out.leb(r.leb())
                            out.leb(label(r.leb()))
                        }
                    }
                    for (c in node.body) emitPlain(out, c, inner + 1)
                    if (node.els != null) {
                        out.u8(0x05)
                        for (c in node.els) emitPlain(out, c, inner + 1)
                    }
                    out.u8(0x0B)
                }
            }
        }
    }
}

/** バイト列の書き出し（core の `FuelInjector` と同じもの。core のものは internal なので写した。テストが [Reader] に渡すので internal） */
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

    fun leb(value: Int) = leb(value.toLong())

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

/** バイト列の読み込み（定数式の写しをテストが直接呼ぶので internal。#851） */
internal class Reader(val buf: ByteArray, var pos: Int, val end: Int) {
    fun u8(): Int {
        if (pos >= end) throw AsyncifyUnsupported("セクションの終わりを超えて読んだ")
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
        }
    }

    fun sleb(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            val b = u8()
            result = result or ((b and 0x7F).toLong() shl shift)
            shift += 7
            if (b and 0x80 == 0) {
                if (shift < 64 && b and 0x40 != 0) result = result or (-1L shl shift)
                return result
            }
        }
    }

    fun skipLeb() {
        while (u8() and 0x80 != 0) Unit
    }

    fun name(): String {
        val len = leb().toInt()
        val s = String(buf, pos, len, Charsets.UTF_8)
        pos += len
        return s
    }

    fun skipValType() {
        val t = u8()
        if (t == 0x63 || t == 0x64) skipLeb()
    }

    fun copyValType(out: Sink) {
        val start = pos
        val t = u8()
        if (t == 0x63 || t == 0x64) skipLeb()
        out.bytes(buf, start, pos - start)
    }

    /** 定数式を写す。`ref.func` の番号だけ付け替える */
    fun copyConstExpr(out: Sink, remap: (Long) -> Long) {
        while (true) {
            val start = pos
            when (val op = u8()) {
                0x0B -> {
                    out.u8(op)
                    return
                }
                0x41, 0x42, 0x23 -> {
                    skipLeb()
                    out.bytes(buf, start, pos - start)
                }
                0x43 -> {
                    pos += 4
                    out.bytes(buf, start, pos - start)
                }
                0x44 -> {
                    pos += 8
                    out.bytes(buf, start, pos - start)
                }
                0xD0 -> {
                    skipLeb()
                    out.bytes(buf, start, pos - start)
                }
                0xD2 -> {
                    out.u8(op)
                    out.leb(remap(leb()))
                }
                0x6A, 0x6B, 0x6C, 0x7C, 0x7D, 0x7E -> out.u8(op)
                // 受け付ける命令は `FuelInjector` の定数式と同じ（#851）。以下の「定数式に使えない」で断る分岐は、変換できない作りではなく、
                // WASM として正しくないものとして断る（原因なしの WasmLoadException）。`prepare` は最初に Endive の `Parser.parse`（検証あり）を通すが、
                // Endive 1.2.0 の検証はパッシブ・宣言の要素セグメント（flag 5・7）の初期値を確かめないので、その形ではここに届く
                // （型の合わないものは、変換の後の読み込みで EndiveRuntime.parseModule が断る。#893。命令が取る値の型も同じ。#942）
                0xFD -> { // v128.const
                    val sub = leb()
                    if (sub != 12L) throw WasmLoadException("定数式の命令 0xFD %d は定数式に使えない".format(sub))
                    if (end - pos < 16) throw WasmLoadException("セクションの終わりを超えて読んだ")
                    pos += 16
                    out.bytes(buf, start, pos - start)
                }
                0xFB -> { // GC の提案の定数式の命令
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
