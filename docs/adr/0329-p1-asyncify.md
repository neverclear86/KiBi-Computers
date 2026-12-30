# 0329: p1 のコマンドを読み込み時の変換で待機点型にする

- 状態: 採用
- Issue: #329（task）。前提: ADR 0316（方式の選択。PoC は `poc/threadless-wait/`）、0028（燃料の計測）、0030（待機点での保存）、0043（カーネル）、0072（`poll_oneoff`）
- 後続: #81・#82（保存。退避した値などの書き出す形）、#251（仮の値の確定）、#338（変換の速さの改善）、#339（燃料切れの待ち点化。下の節）
- 番号は Issue 番号にそろえている
- 追記（#1182）: 変換できない作りは `exec` が `NOEXEC` で断る（#367）。`BLOCKING` はテスト専用（変換の比較用）。段2などのスレッドを持つ燃料待ちの決まりは ADR 1182
- 追記（#1262）: 変換が意味を変えないことの確かめ方（比較器・仕様テスト・版の上げ忘れの検査）の今の決まりは `docs/design/verification.md` の「T2 の確かめ方」
- 追記（#1271）: Endive を 1.3.1 に上げ、`none` の部分型の扱いが直ったので、下の「追記（#942）」の `valTypeMatches` は消した。今の決まりは `docs/design/stage1-basic-os.md` の 3.10 節
- 追記（#1272）: WasmGC・型付き関数参照を使うモジュールは読み込みで断るので、下の追記のうち、GC の型と命令、具体的な型への参照と null を許さない参照型を書く形、`call_ref` は、`exec` からは届かない。参照の退避のうち、funcref・externref・exnref のローカルとスタックの値の退避（#1059 の `kibi.async_push_ref`、#1090 の `kibi.async_push_func`、#1092 の死んでいる参照を null にする、#1174 の `kibi.async_push_exn`）と、`ref.func` の値を待ち点をまたいで `(ref null $t)` の一時ローカルに移して `ref.as_non_null` で戻す形（#1059）は、今も `exec` から届く（型付き参照のコードを消すときは残す）。今の決まりは設計書（`docs/design/stage1-basic-os.md`）の決定 2
- 追記（#1305）: 届かなくなった形（struct・array の命令、具体的な型と null を許さない参照の一時ローカル、`call_ref` の待ち点、`kibi.async_rewind_cost`）のコードを消した。上の「`(ref null $t)` の一時ローカルに移して `ref.as_non_null` で戻す形（#1059）」も、`ref.func` の値を funcref の一時ローカルに移す形に替えた（具体的な型を求める場所を書けないので、funcref で足りる）。下の「追記（#1003）」の `arrayBoundsTrap` は、Endive 1.3.1 の `table.copy` も同じ例外を漏らすので、その分だけを `tableCopyBoundsTrap`（`TABLE_OUT_OF_BOUNDS`、`out of bounds table access`）として残し、`NegativeArraySizeException` と配列の命令の分は消した。今の決まりは設計書（`docs/design/stage1-basic-os.md`）の決定 2
- 追記（#1279）: 退避した値の上限を超えたときの文と、巻き戻し・巻き直しの費用（値の単価、入出力の待ちでも引くこと、1 回の上限）は改めた。今の決まりは設計書（`docs/design/resources.md`）の「中断と再開の費用」

## 決めたこと（要約）

> 注記（#1281）: この要約の「変換できない作りのモジュールは `BLOCKING` で動かす」は、今の決まりと逆。`exec` は `NOEXEC` で断る（#367・#844）。今の決まりは `docs/design/stage1-basic-os.md` の 3.2 節。

- `Machine.exec` は、読み込むときに待機点への変換（`core.runtime.asyncify.Asyncify`、`internal`）をかける。順番は「構造の上限の確認 → 燃料の計測コードの挿入 → 変換 → パースと検証」で（#341 で入れ替えた。下の「#341 での変更」）、1つの `LoadDeadline`（#40）で全体を測る。順番は `core.runtime.Instrumentation` の1か所で決める
- 止まりうる import は ABI 層が決める（`ProcessDriverFactory.waitImports`）。p1 は `fd_read`・`fd_write`・`poll_oneoff`（`WasiP1.WAIT_IMPORTS`）
- 変換できたモジュールは `WAIT_POINT` のプロセスとして動かす。変換できない作りのモジュールは、変換せずに今の `BLOCKING` で動かす（理由は `Program.asyncRejection`）
- 公開 API（`pro.ikili.kibicomputers.api`）・p1 の ABI・保存のバイト形式は変えない。`core.runtime` に、変換したモジュールを動かすための型を足した（下記）

## 変換したモジュールとカーネルの取り決め（プログラムには見せない）

| もの | 名前 | 型 |
| --- | --- | --- |
| 値を積む import | `kibi.async_push` | `(i64) -> ()` |
| 値を取り出す import | `kibi.async_pop` | `() -> (i64)` |
| 状態のグローバル（export） | `kibi_async_state` | 可変の i32。0 = NORMAL、1 = UNWINDING、2 = REWINDING |
| 参照を積む・取り出す import（#1059。参照を待ち点をまたいで持つモジュールだけ） | `kibi.async_push_ref`・`kibi.async_pop_ref` | `(anyref) -> ()`・`() -> (anyref)` |
| 関数の参照を積む・取り出す import（#1090。関数の参照を待ち点をまたいで持つモジュールだけ） | `kibi.async_push_func`・`kibi.async_pop_func` | `(funcref) -> ()`・`() -> (funcref)` |

- モジュール名の `kibi` は燃料（`kibi.fuel`・`kibi_fuel`）と同じ予約の空間。プログラムがこの名前を import・export していたら読み込みを断る（`NOEXEC`）。変換済みのモジュールをもう一度変換しても断る
- 1つの関数が巻き戻しで積む値の並び: 退避するローカル（番号の小さい順。i32・f32・f64 は 64 ビットに広げる。参照型は null だけで、null でなければ trap）、最後に「どの呼び出しで止まったか」の番号。内側の関数から積み、巻き直しは外側（`_start`）から取り出す。退避するローカルは、#338 から生きているものだけ（下の「#338 での改善」）。PoC と #329 では、関数のローカルをすべて積んでいた
- ランタイム（`EndiveRuntime`）は燃料と同じ形で、2つの import を `WasmInstanceConfig.asyncStack` につなぎ、状態のグローバルを `WasmInstance.asyncState` で読み書きさせる。3つとも `imports`・`exports` に出さない。3つの一部しかない、型が違うモジュールは `WasmLoadException`

`core.runtime` に足した型（`explicitApi` の公開の型。他 MOD 向けの API ではない）:

- `WasmModule.isAsyncified`、`WasmInstance.asyncState`
- `enum class WasmAsyncState { NORMAL, UNWINDING, REWINDING }`
- `interface WasmAsyncStack { push(Long); pop(): Long }`（WASM の実行の中から呼ばれる。待たない・WASM を呼ばない）
- `object WasmAsync`（予約した名前と型の定数）
- `WasmInstanceConfig.asyncStack` と `Builder.asyncStack(stack)`。変換したモジュールを `null` のまま作ると `WasmLinkException`

## 動かし方

- p1 のドライバー（`WasiP1Driver`）は、`_start` から戻ったときに状態が `UNWINDING` なら `NORMAL` に戻して `StepResult.Wait(待つ key)` を返す。起こされたら状態を `REWINDING` にして `_start` を呼び直す
- 止まりうる import の入口（`WasiP1Suspend.enter`）: 状態が `REWINDING` なら、退避した値が空になっていることを確かめて（残っていれば `IllegalStateException` でそのプロセスだけ `CRASHED`）`NORMAL` に戻し、その呼び出しを最初からやり直す
- 出口（`WasiP1Suspend.unwind`）: 待つ key と `AsyncWait` を記録し、状態を `UNWINDING` にしてダミーの戻り値（errno 0）で戻る
- やり直しの扱い:
  - `fd_read`: 読む前に戻るので、もう一度読むだけ
  - `fd_write`: 1バイトも書けないときだけ巻き戻す。少しでも書けたら、書けるだけ書いてその数を返す（p1 では一部だけ書いてよい。wasi-libc は残りを書き直す）。途中まで書いた分の状態を持たない
  - `poll_oneoff`: 時計で待つときは、一時的なタイマーを開いたまま巻き戻し、`AsyncWait` に「タイマーの key」「相対の期限の基準にした単調時計と実時間の時刻」を記録する。やり直しは、記録した基準時刻で期限を計算し（呼び直すたびに相対の期限が先に延びない）、同じタイマーを引き継いで `resetWaitTimer` で期限を合わせ直す
- インスタンスを作っている途中（モジュールの start 関数の中）は巻き戻せないので、今と同じく `ctx.block` で待つ。fd に `NONBLOCK` があれば今と同じく `AGAIN`
- 退避した値が `AsyncStack.MAX_VALUES`（65,536 個 = 512 KiB。仮の値、確定は #251）を超えたら `AsyncStackOverflowException` でそのプロセスだけ `CRASHED`
- 変換したモジュールは、最初のインスタンスにしかできない（`ctx.instantiate` は断る）

## `KernelState` に持つもの（メモリの上。書き出す形は #81・#82）

- `Process.asyncStack`: 退避した値（`LongArray` と個数）。変換したプロセスだけ
- `Process.asyncWait`: 巻き戻しで待っている呼び出しを、やり直すときに要る値（待っている間だけ）。タイマーの key は参照するだけ
- `Process.waitTimers`: 開いている一時的なタイマーのオブジェクトIDの集合。**一時的なタイマーの持ち主はここだけ**（ブロッキング型の `sleep`・`poll_oneoff` も、待機点型の巻き戻しの `poll_oneoff` も）。`ProcessContext` は状態を持たず、`openWaitTimer`・`resetWaitTimer`・`closeWaitTimer` はこの集合を通す。プロセスが終わるとき（`finishLocked`）に残りを閉じる。不変条件: `asyncWait` のタイマーは `waitTimers` に入っている
- 状態のグローバルは、待っている間は常に `NORMAL`。再開が巻き直しかどうかは `asyncStack` が空かどうかで分かる
- 待っている key は今の `Process.wait`。待っている変換したプロセスは、今の待機点の判定（`WAIT_POINT`・`WAITING_EVENT`・スタックがない）をそのまま満たす

## 測ったこと

環境: Windows 10 / x86_64、Java 17（Gradle のテスト）、Endive のインタプリタ（core はまだランタイムコンパイラを使わない。#37）。

| | lua.wasm | prompt-wasi.wasm |
| --- | ---: | ---: |
| 変換した関数 / 全体 | 567 / 839 | 33 / 88 |
| 止まりうる呼び出し | 3,200 | 167 |
| コード | +80%（281 KB → 508 KB） | +38% |
| 変換の時間 | 134 ms | 14 ms |
| 読み込み全体（変換・挿入・パース・検証）。変換なし → あり | 222 → 578 ms | 29 → 62 ms |

- 待たない計算（Lua で数値のループと `table.sort`）の遅さ: インタプリタで 1.34〜1.43 倍（PoC はインタプリタで 1.16 倍、ランタイムコンパイラで 1.69 倍）。`fd_write` を止まりうる import に入れたので、PoC より変換する関数が少し多い
- 待っている間のスレッド: 0 本（テストで確かめた。`AsyncP1Test`・`LuaReplTest`）
- 読み込みが重くなった主な理由は、変換したコードに燃料の計測コードを挿入すると細かいセグメントが多く、大きさが倍になること（lua.wasm: 元 314 KB → 変換 540 KB → 挿入 1,070 KB。変換しないときは挿入で 485 KB）。
  その分ランタイムのパースと検証も遅くなる（温まった JVM で 125 → 296 ms）
- 温まっていない JVM（GameTest のサーバー）で lua.wasm を 4 台同時に読み込むと、1 台あたり CPU 時間で 2.5〜3.0 秒かかり、
  検証の時間の上限（#40。2 秒）を超えて `NOEXEC` になった。上限の仮の値を 8 秒にした（`ModuleLimits.DEFAULT_TIME_LIMIT_NANOS`。確定は #251）。
  読み込みを軽くするのは #338（変換の改善）と #37（読み込みの共有）

## 残したこと

- 変換の速さの改善（生きている一時ローカルだけを退避する、ランをまとめる、止まらない呼び出し先を外す解析）。#338
- 燃料切れの待ち（`kibi.fuel`）を待ち点にすること（ADR 0316 の最後の項目）。#339 で、止まりうる関数の中の燃料切れを待ち点にした（下の「燃料切れの待ち点化」）。葉の関数の中の燃料切れは、今もスレッドを持ったまま待つ
- カーネルロックを持たない呼び出しの待ち（`callOnMainThread`・`awaitHost`）は今のまま。p1 からは今のところ使わない
- 型・import・グローバル・export のセクションのどれかがないモジュールは、変換せずに `BLOCKING` で動かす（普通の C の CLI はどれも持つ）。#341 で燃料の計測コードを先に挿入するようにしたので、`exec` では挿入がこの4つを必ず作り、この理由で変換できないことはなくなった（注記（#1281）: 変換できない作りは、今は `BLOCKING` で動かさず `exec` が `NOEXEC` で断る。今の決まりは `docs/design/stage1-basic-os.md` の 3.2 節）
- ランタイムコンパイラでの速さ（#37）、Rust の CLI（手元に `wasm32-wasip1` のターゲットがない）は確かめていない

## #341 での変更（挿入と変換の順番）

変換の後に燃料の計測コードを挿入すると、変換で足した細かい `if`（ランと呼び出しを包むもの）の分だけ燃料のセグメントが増え、lua.wasm の `luaV_execute` が JVM のメソッドの上限（64 KB）を超えた。ASM は上限超えを見分けられずに落ち、例外処理を使うモジュールなのでモジュール全体がインタプリタで動いていた（#37）。

順番を「挿入 → 変換」に入れ替えた。

| lua.wasm | 変換 → 挿入（前） | 挿入 → 変換（今） |
| --- | ---: | ---: |
| `luaV_execute` の WASM の命令の数 | 29,148 | 21,356 |
| 生成した JVM のメソッドの大きさ | 上限超え（コンパイルできない） | 49,890 バイト（上限の 76%） |
| モジュールの大きさ | 1,070 KB | 737 KB |
| ランタイムコンパイラ | 使えない（全体をインタプリタ） | 使える |

（参考: 挿入だけで 15,761 命令・34,707 バイト。変換だけで 15,164 命令）

この順の性質:

- 燃料を引くコードは、変換で包んだ `if (state == NORMAL)` の中に入るので、巻き直しの間は引かない。変換が足したコード（退避・復元・状態の確かめ）も実行時には数えない。数えるのは元のプログラムの命令だけになった（前は巻き直しのたびに、通ったコードの分を引いていた）。#389 からは、変換の分を止まりうる関数の課金の定数で見込む（下の「#389: 変換が足すコードの見込み」）
- 燃料の残りを写したローカル変数（ADR 0028）は、呼び出しの前にグローバルへ書き戻し、戻った直後に読み直すので、待ち点の後では生きていない。#338 からは退避も復元もされない（巻き直しの後は、呼ばれたときの値か 0 のまま）。使う前にグローバルから読み直すので、古い値で数えることはない
- 燃料切れの import（`kibi.fuel`）は、変換のときには普通の import として見える。止まりうる import に加えれば待ち点にできる（#339）
- 識別子（`ModuleHash`）は書き換えた後のバイト列から作るので、同じプログラムでも前と値が変わる（v0.1.0 の前なので、互換は考えない）

`EndiveRuntime` が、例外処理を使うモジュールでインタプリタとコンパイルしたコードを関数ごとに混ぜない作り（#37）は残した（Endive の不具合と思われる。報告は別の Issue）。

## 燃料切れの待ち点化（#339）

step の途中で燃料が尽きたときも、止まりうる関数の中なら巻き戻して待ち点にし、燃料を待つ間ワーカーのスレッドを持たない。
公開 API（`pro.ikili.kibicomputers.api`）・p1 の ABI・保存のバイト形式は変えない。

### 決めたこと

- **燃料切れの import は、止まりうる関数の判定には使わない**。燃料の確かめ（`if (fuel < 0) fuel = kibi.fuel(fuel)`）はすべての関数の入口と loop の先頭にあるので、
  判定に使うと全関数が変換されてしまう。止まりうる関数の集合は今と同じ（`fd_read`・`fd_write`・`poll_oneoff` から決まる。lua.wasm で 567 / 839）
- **止まりうる関数の中の `call kibi.fuel` だけを待ち点にし、呼び先を新しい予約 import `kibi.async_fuel`（型は `kibi.fuel` と同じ `(i64) -> (i64)`）にする**
  （`Asyncify.transform` の `yieldImport`）。ホストは、どちらの import が呼ばれたかで巻き戻せるかを知る。葉の関数の `kibi.fuel` はそのまま残し、今と同じくスレッドを持ったまま次の tick を待つ（`WAITING_FUEL`）
- 挿入 → 変換の順（#341）なので、変換は挿入された `kibi.fuel` の呼び出しをそのまま見られる。燃料の確かめの `if` の条件は変換が一時ローカルに入れるので、巻き直しで同じ枝に入る（#338 からは確かめを 1 つの呼び出しの場所に畳み、条件は巻き直しの間は 1 にする。下の「ランをまとめる」）。
  止まった `kibi.async_fuel` の呼び出しは、巻き直しで着いたときに新しい残り（step が渡した grant）を返し、挿入したコードがそれを残りのローカル変数（`try_table` を含む関数ではグローバル）に入れる
- **2段の変換**（`Instrumentation.applyDetailed`）: 燃料切れも待ち点にする（段1）→ 変換できない作りで断られたら、同じ挿入の結果を燃料切れを待ち点にせずに変換する（段2。#329 と同じ）→ それも断られたら、段2の理由で `exec` が断る（#367）。
  段1だけで断られうるのは、loop の先頭の燃料の確かめが待ち点になるため、待ち点を含まなかった「引数を持つ loop」や「複数の結果を持つブロック」が止まりうる構造になるとき（段1だけの、null を許さない exnref の断りは「追記（#1059）」「追記（#1090）」「追記（#1152）」。#1174 で exnref を退避するようにして外した。「追記（#1174）」）。
  段1で断った理由は `Program.fuelYieldRejection` に残す（`Program.fuelYield` は段1で読み込んだか）
- **巻き戻したプロセスは `RUNNABLE`・スタックなしで、燃料待ちの列（スレッドを持たない側）に入る**（`StepResult.WaitFuel`）。`WAITING_FUEL` は「スレッドを持ったまま燃料を待つ」の意味のまま残す。
  イベントの後に燃料がないとき（#329 の `NO_FUEL`）と同じ形なので、待機点の判定（`Machine.isAtWaitPointLocked`）と一時停止・停止の仕組みにそのまま乗る
- **巻き戻し・巻き直しの費用**: 燃料が切れるたび（ふつう tick に1回）に巻き戻す。退避した値の数 × `FuelCosts.ASYNC_VALUE`（仮の値 2。確定は #251）を、巻き戻した時点でマシンの燃料から引く（借りになり、後の補充で返す）。
  再開のときの grant から引かないのは、費用が grant より大きいと、巻き直してすぐにまた切れて先へ進めないため。巻き直しの間は燃料を引かないので、grant が小さくても止まった呼び出しまで着く
  - 追記（#1155）: 巻き直しの入口で、退避した具体的な型の参照のローカル（struct・array・関数の型）を `ref.cast null <ローカルの型>` で戻す比べも足す。値の実際の型がローカルの型と同じ形の別の rec グループの型だと、Endive は比べ（`heapTypeSubtype` → `canonicallyEquivalent`）を cmp 段まで走らせる（実行で確かめた: フィールド 10,000 の双子の struct のローカル 100 個で、巻き直し 1 回が約 2.7 ms。同じ型の値なら約 0.05 ms）。
    変換が関数ごとに、退避する具体的な型の参照のローカルの比べの燃料（燃料の挿入と同じ式。段の数のうち 64 を超えた分 × 2。ADR 0048 の #1114。段の数は #1160 から燃料の挿入と同じ `TypeComparePlan.compareSteps`）の和を定数にし、それが 0 でない関数は、巻き戻しの出口で `kibi.async_rewind_cost`（`(i64) -> ()`。予約した import。そういう関数があるモジュールにだけ、関数の参照の退避の import の後に足す）に渡す。
    フレームごとの定数は上界（null の値や、宣言と同じ型の値は軽い）。カーネルは WASM を動かすスレッドで和を溜め（フレームごとにロックを取らない）、待ち点に着いたところで 1 回、マシンの燃料から借りとして引く（数え口は `MachineScheduler.rewindCompareFuel`）。
    燃料切れの巻き戻しだけでなく、**入出力の待ちの巻き戻しでも引く**（条件が最初からそろっていてその場で巻き直す道も、GC の数え直しで止める道も）。退避した値の数 × `ASYNC_VALUE` は、今までどおり燃料切れの巻き戻しでだけ引く。
    条件が最初からそろっていてその場で巻き直す道では、引いた後に、手持ちを返した後のマシンの燃料（`FuelAccount.afterGiveBack`）が 0 以下なら、手持ちを持ったまま巻き直さない。待ちの登録を残し、起こされた印を立てて（`Waiter.markWoken`。ほかの key のイベントで CPU の待ち行列に二重に入らない）、手持ちを返し、スレッドを持たない `RUNNABLE` で燃料待ちの列の後ろに並ぶ（数え口は `MachineScheduler.rewindCompareParks`）。燃料が正に戻ってから、起こされた step が巻き直す。燃料切れの巻き戻しと、待ちを登録して起こされる道は、燃料待ちの列で払い終えてから巻き直すので、3 つの道とも借りが巻き直しの重さを抑える（引いた後も正なら、そのまま続ける）。
    巻き直しの入口で燃料のグローバルを直に減らす形にしなかったのは、grant から引くことになる（上の理由で、大きな費用だと進めない）のと、燃料切れの巻き戻しでは書き戻されない計測コードのローカルが残りを持つため。
    `asyncStack` に積むものと順番は変えない（保存形式は変わらない）。出力が変わるモジュールがあるので `Instrumentation.VERSION` を 12 → 13 にした（lua.wasm・同梱の OS は参照のローカルを持たず、出力は変わらない）
- **変換が足すコードの燃料は、実行時には数えない**（#341 のまま。#389 で、課金の定数で見込むようにした。下の「#389: 変換が足すコードの見込み」）。プランでは、変換が NORMAL の道筋で毎回実行する命令（入口の確かめ、ランの包み、呼び出しの包み、引数・結果の一時ローカルの出し入れ）を数えて、
  NORMAL のときだけ通るところ（入口の `else`、ランの終わり）で引く形を作って測った。燃料 1 あたりの CPU 時間をそろえるのが目的だったが、結果は逆になった（下の表）。
  数えた分は元の命令の 0.8〜2.2 倍になり、引くコードそのものも重く、Lua の数値のループは 7 倍遅く、燃料 1 あたりの時間も 3.9 → 8.5 ns に増えた。TPS を最優先にすると、数えない今の形のほうがよい。
  燃料の重みで変換の分を見込むことは、#389 で入れた（止まりうる関数のセグメントの課金を 2 倍にする。値の確定は #251）

### カーネルの中の取り決め（メモリの上。書き出す形は #81・#82）

| もの | 内容 |
| --- | --- |
| `WasmAsync.FUEL`（`kibi.async_fuel`） | 止まりうる関数の中の燃料切れ。ランタイムは `WasmFuelHandler.onFuelExhaustedUnwindable` につなぐ。燃料を計測し、変換もしたモジュールだけが持てる（そうでなければ `WasmLoadException`）。`imports` には出さない |
| `WasmFuelHandler.onFuelExhaustedUnwindable` | 既定は `onFuelExhausted` と同じ（巻き戻さない）。カーネルは、巻き戻せる（`WAIT_POINT`・作っている途中でない）なら状態を `UNWINDING` にして戻る。巻き直し（`REWINDING`）で呼ばれたら `NORMAL` に戻して今の手持ちを返す |
| `StepResult.WaitFuel` | ドライバーが `_start` から `UNWINDING` で戻ったとき、`ProcessContext.takeFuelUnwind()` が真なら返す。補充されたら `resume(ctx, emptyList())` で巻き直す |
| 燃料待ちで巻き戻したプロセス | `state = RUNNABLE`、`Process.wait = null`、`Process.asyncWait = null`、`Process.asyncStack` が空でない、状態のグローバルは `NORMAL`、燃料のグローバルは 0 |

- 「`wait` がなく、退避した値がある」なら燃料待ちから巻き直して再開する、という不変条件にした（印を `Process` に足さないので、保存する値も増えない）。#81・#82 で復元するときは、燃料待ちの列に入れ直せばよい
- `ProcessRuntime.fuelUnwound`・`fuelUnwindRemaining`・`rewindingForFuel` は実行時だけの印（step の中でだけ立ち、待っている間はすべて消えている）
- 数え口（テスト・測定用）: `MachineScheduler.fuelUnwinds`（巻き戻した燃料切れ）、`fuelBlockingWaits`（スレッドを持って待った燃料切れ）

### 測ったこと（#339）

環境: Windows 10 / x86_64、Java 17（Gradle のテスト）、ランタイムコンパイラ。

| lua.wasm | 今まで（#341） | 燃料切れも待ち点（今） | 参考: 変換の分も数える形（やめた） |
| --- | ---: | ---: | ---: |
| 待ち点にした燃料切れの呼び出し | 0 | 1,093（止まりうる呼び出し 4,293 のうち） | 1,093 |
| モジュールの大きさ | 739 KB | 814 KB | 919 KB |
| `luaV_execute` の WASM の命令の数 | 21,356 | 21,827 | 24,992 |
| ランタイムコンパイラ | 使える | 使える | 使える |
| 数値のループ（100 万回）の時間 | 2,375 ms | 2,381 ms | 16,558 ms |
| `table.sort`（20 万要素）の時間 | 3,730 ms | 3,749 ms | 8,171 ms |

- 待たない計算の遅さは、今までと変わらない（測った差は 1% 未満）
- Lua の計算（数値のループ・`table.sort`・文字列の処理。`fuelPerTick` 50,000）で、燃料切れ 530 回のうち 490 回（92%）を巻き戻した。残りは葉の関数（止まりうる関数を呼ばない関数）の中
- 燃料を待つ間のスレッド: 0 本（`AsyncFuelTest`）

## 追記（#851）: 定数式の `v128.const` と GC の命令

グローバル・要素セグメントの初期値の式（定数式）に `v128.const` があると、止まりうる関数がなくても、燃料の計測コードの挿入（`FuelInjector`）と変換（`Asyncify`）が断っていた。#851 で次のようにした。

- **定数式の写しが受け付ける命令を、Endive が定数式として認めるものにそろえる。** 今までの `i32/i64/f32/f64.const`・`i32/i64.add/sub/mul`・`ref.null`・`ref.func`・`global.get` に、`v128.const`（`0xFD 12` と即値の 16 バイト）と、GC の提案の 8 つ（`0xFB` の `struct.new`・`struct.new_default`・`array.new`・`array.new_default`（型の番号）、`array.new_fixed`（型の番号と数）、`any.convert_extern`・`extern.convert_any`・`ref.i31`）を足す。`FuelInjector` と `Asyncify` で集合は同じにする。どれもバイト列をそのまま写す（サブの opcode が正規でない LEB でも、そのまま）。型の番号は、2 つの書き換えが型を最後に足すのでずれない。今まで受け付けていた入力の出力は変わらないので、`Instrumentation.VERSION` は上げない。
- **定数式に使えない命令は、正しくない WASM として `WasmLoadException` で断る。断る場所と文面は、定数式がどこにあるかで違う。** `FuelInjector.inject` と `Asyncify.prepare` は、どちらも最初に Endive の `Parser.parse`（検証あり）を通す。ただし Endive 1.2.0 の検証が定数式を確かめるのは、グローバルの初期値と能動な要素セグメント（flag 0・2・4・6）の式だけで、パッシブ・宣言の要素セグメント（flag 5・7）の初期値は確かめない（Endive 1.2.0 で確かめた）。
  - グローバル・能動な要素セグメントの定数式に使えない命令（グローバルの初期値の `i8x16.shuffle` など）は、写しに届く前に Endive の検証が断る。利用者に出る文面は、挿入では「燃料の計測コードを挿入できない: constant expression required, but non-constant instruction encountered」（原因は Endive の `InvalidException`）、変換では「WASM として読めない: …」。即値の途中で切れたものは `MalformedException` が原因になる。
  - パッシブ・宣言の要素セグメントの初期値の、定数式に使えない命令（`(elem funcref (item (i32.const 0) (drop) (ref.null func)))` に当たるもの、`0xFD 14` など）は、検証を通って定数式の写しに届き、写しが「定数式の命令 0x1A は定数式に使えない」「定数式の命令 0xFD 14 は定数式に使えない」で断る（原因なし。挿入でも変換でも同じ文面）。命令としては定数式で型だけが合わないもの（funcref の要素の `v128.const`）は、写しも断らずにそのまま写す（型の検証は写しの役目ではない。Endive が確かめない穴は #893）。その後の読み込みで `EndiveRuntime.parseModule` が「WASM の検証に通らない」で断る（#893 の追記）。
  - どれも `WasmLoadException` で、`AsyncifyUnsupported`（`Program.unsuspendableReason`）の形にはならない（`ConstExprInstrumentationTest`。モジュール全体を通したときの文面と例外の型まで確かめる。即値の 16 バイトの範囲の確かめなど、検証が先に断る形しかない分岐は、写しを直接呼ぶテストで確かめる）。
  - 計測なしの変換（`Asyncify.transform` だけ）の挙動は、形で違う。グローバル・能動な要素セグメントの正しくない定数式は、この変更の前から Endive の検証で `WasmLoadException` だった（この変更の効果ではない）。パッシブ・宣言の要素セグメントの正しくない定数式は、この変更の前は写しが `AsyncifyUnsupported`（`BLOCKING` に落ちる・`unsuspendableReason` で取れる）で断っていたのが、`WasmLoadException` に変わった。正しくない WASM を「変換できない作り」と報告しないための、意図した変更。
- **止まりうる関数の中の v128 は、今までどおり断る**（ADR 0316 の「断るもの: SIMD」）。止まりうる関数・待ち点を含むブロックが v128 を結果に持つと、巻き戻しの後のダミーの値として正しくない命令（`ref.null 0x7B`）を出していたので、`AsyncifyUnsupported` で断るように直した（この形の出力は検証で落ちていたので、正しかった出力は変わらない）。
- **可変の v128 のグローバルは、今までどおり保存できない**（ADR 0082）。そうしたプロセスは、保存の写しの中で殺す（元のプロセスは動き続ける）。`EndiveRuntime.captureState` は、取り出せない型の可変のグローバルを、メモリの区画を写す前に確かめて断る（保存のたびに、捨てる区画を写さない）。保存形式は変えない。
- **GC のオブジェクト（struct・array）を初期値に持つグローバル・要素セグメントは、不変でも保存の写しを取れない。** 定数式を通すようになって、不変のグローバル（と要素セグメントの項目）が、中身を書き換えられる GC のオブジェクトを待ち点をまたいで持てる形が初めてできる。`captureState` は可変のグローバルだけを見て、オブジェクトの中身を写さないので、戻すと `struct.set`・`array.set` で書いた値が黙って初期値に戻る。そこで `EndiveRuntime.gcObjectInitializer` が、`struct.new`・`struct.new_default`・`array.new`・`array.new_default`・`array.new_fixed` を初期値に持つグローバル・要素セグメントを見つけ、`captureState` は `WasmStateException` で断る（保存の写しの中でそのプロセスを殺す。可変の v128 のグローバルと同じ扱い）。`ref.i31`・`any.convert_extern`・`extern.convert_any` はオブジェクトを作らないので断らない。今は、struct・array の型を持つモジュールが製品の経路の読み込みで落ちる（#891。`Asyncify` だけでなく `EndiveRuntime.load` のコンパイル（`simdFunctions`）も同じ NPE）ので、この形は製品では届かない。分岐そのものは、コンパイルしないランタイム（`EndiveRuntime(compile = false)`）なら struct・array の型と `struct.new` などのグローバル・要素セグメントを持つモジュールを読めるので、実際のインスタンスで `captureState` が断ることを確かめる（`ConstExprInstrumentationTest`）。保存できないものの一次情報の ADR 0082 にも足した。
- **止まりうる関数があるときの GC の命令。** 型を持たない参照（anyref・externref・i31ref）のグローバル・要素セグメントなら、止まりうる関数があっても GC の定数式の命令をそのまま写し、巻き戻しと巻き直しで正しく動く（`ConstExprInstrumentationTest`）。`(ref i31)` のような型付きの参照型のグローバルを持つモジュールは、定数式とは別に、止まりうる関数があれば型を追えないので断る（#384 の `untypedReason`）。型の番号を持つ命令（`struct.new` など）は、struct・array の型を持つモジュールが #891 で断られるため、`Asyncify` 経由のテストはなく、写しを直接呼ぶテストだけ。
- **不変の v128 のグローバルだけを持つプロセス**は、保存の写しの中で殺されず（`captureState` は不変のグローバルを写さず、戻すときにインスタンスを作り直す）、戻した後も `global.get` で初期値を読める（`MachineRestoreBranchesTest`）。
- struct・array の型の定義を持つモジュールは、止まりうる関数がなくても、待機点への変換が別の理由で断る（型のセクションを関数の型として読むため）。#851 の範囲の外なので、別の Issue（#891）にした。`EndiveRuntime.load` も同じ原因で NPE になるので、#891 を直すときは両方を直す。

### 追記（#891）: struct・array の型を持つモジュール

上の #851 の追記の「今は、struct・array の型を持つモジュールが製品の経路の読み込みで落ちる」「型の番号を持つ命令は … 写しを直接呼ぶテストだけ」「struct・array の型の定義を持つモジュールは … 別の理由で断る」は、#891 で次のように変わった（#851 の追記の本文はそのまま残す）。

- **`Asyncify` の型の表は、rec グループを平らにした番号で、すべての型を読む。** 今までは rec グループの数（`typeCount`）までを関数の型（`getType`）として読んでいたので、struct・array の型で NPE、rec グループの後ろの番号で IndexOutOfBounds になり、`guard` が `AsyncifyUnsupported` に包んでいた。今は `subTypeCount` まで読み、struct・array の型は「関数の型でない」（`null`）として持つ。型そのものでは断らない（止まりうる関数があっても）。関数の型として引いたとき（`call_indirect`・`call_ref`・ブロック型・import・タグの型）だけ「型 N は関数の型でない（GC の提案の struct・array の型）」で断るが、正しいモジュールでは起きない（最初の `Parser.parse` の検証が先に断る）。
- **Issue の本文は「`untypedReason` と同じ扱い」としたが、struct・array の型だけでは `untypedReason` を立てない。** 立てると、止まりうる関数があるときに `struct.new` などを型を持たない参照（structref・anyref・arrayref・eqref）のグローバルに入れるモジュールまで断ってしまい、#891 で足すテスト（止まりうる関数があるときに型の番号を持つ定数式を写す）が書けないため。型付きの参照型（`(ref $s)` など）は今までどおり `untypedReason` で、止まりうる関数があるときだけ断る。
- 出力は変わらない（型の表は解析と断りの判定にしか使わない）ので、`Instrumentation.VERSION` は上げない。ただし、今まで読まれていなかった rec グループの後ろの型も読むようになったので、型付きの参照型を引数に持つ関数の型を rec グループの後ろに持ち、止まりうる関数があるモジュールは、新しく `untypedReason` で断られる。そうしたモジュールは関数も型付きの参照型を使うのが普通で、今も断られていたはず。
- **`EndiveRuntime.simdFunctions` も直す。** 型のセクションの `types()` は struct・array の型の位置が `null` なので NPE だった。平らにした番号で型を読み、関数の型の引数・結果に加えて、struct のフィールド・array の要素に v128 があっても `null`（モジュール全体をインタプリタ）を返す（`struct.get`・`array.get` は SIMD の命令なしに v128 を生むので、SIMD の関数だけを選ぶ前提が崩れる）。
- これで、struct・array の型を持つモジュールが製品の経路（コンパイルあり）で読める。GC のオブジェクトを初期値に持つグローバル・要素セグメントの `captureState` の断りに、製品の経路から届く（そうしたプロセスは `exec` で待機点型で動き、保存の写しの中でだけ殺す。`AsyncP1Test`）。
- **止まりうる関数の本体の GC の命令**: 待ち点を含むブロックの直下にある GC の命令（`struct.new`・`struct.get`・`array.*` など）は、型の追跡（`effect`）が対応していない命令として `AsyncifyUnsupported`（「命令 …（SIMD・アトミック・GC などの拡張）には対応していない」）で断る。待ち点を含まない入れ子のブロックの中の GC の命令は、`emitPlain` がそのまま写すので動く（`br_on_cast` などの分岐は断る）。structref・anyref などの値が待ち点をまたぐと、一時ローカルに移され、巻き戻しで null でなければ `unreachable` で止まる（参照は保存できない。null なら巻き直せる）。
- **`ref.null` の型の番号**: `effect` は `ref.null` のヒープ型を、抽象ヒープ型（1 バイトの負の数。略記のバイトと同じ番号）なら型として積み、型の番号（`ref.null $s`）は型を追えない参照（`BOT`）として積む。後者の値が待ち点をまたぐ（一時ローカルに移す）と、`newLocal` が「型付きの参照型 … の値を持ったまま待つことには対応していない」で `AsyncifyUnsupported` にする。今までは型の番号の先頭のバイトをそのまま型として積んでいたので、型 0x00 のローカルを宣言した正しくない出力になり、読み込みの検証の失敗（`unsuspendableReason` が `null`）になっていた。関数の型の番号の `ref.null $f` では前からある形で、struct・array の型でも届くようになった。待ち点をまたがない `ref.null $s` は今までどおり動く。
- **型付きの `select`（0x1C）の注釈**も `ref.null` と同じに扱う。注釈の型が `(ref null <抽象ヒープ型>)` なら略記のバイト（`(ref null struct)` は structref）にし、`(ref null $s)`・`(ref $s)`・`(ref struct)`（型の番号のもの、null を許さないもの）は `BOT` にして、待ち点をまたぐと同じ文言で `AsyncifyUnsupported` にする。今までは注釈の先頭のバイト（0x63・0x64）をそのまま型として積んでいたので、ヒープ型のない 0x63 のローカルを宣言した正しくない出力になっていた（`ref.null` と同じく読み込みの検証の失敗）。型付きの参照型は関数の型・グローバル・テーブルになくても本体の中で作れるので、`untypedReason` では届かない。出力が変わるのは今まで正しくない出力になっていた形だけなので、`Instrumentation.VERSION` は上げない（`ref.null` の直しと同じ）。
- **GC のオブジェクトの確保は、RAM にも燃料にも数えない**（#939 で数えるようにした。下の「追記（#939）」）。Endive 1.2.0 の `array.new`・`array.new_default` は長さそのままで JVM のヒープに確保し（`BudgetedMemory`・`BudgetedTable` を通らない）、`FuelInjector` の長さに比例する課金は `memory.*`・`table.*` だけで、`array.new*`・`array.fill`・`array.copy` は燃料 1。この変更で、p1 のプログラムがコンピューターの RAM の上限と無関係に JVM のヒープを取れるようになる（ソースを読んだもので、動かして測っていない）。別の Issue（#939）にした。

### 追記（#939）: GC のオブジェクトの確保を RAM と燃料に数える

上の #891 の追記の最後の項目（「GC のオブジェクトの確保は、RAM にも燃料にも数えない」）は、#939 で次のように変わった（方式の一次情報は ADR 0048 の「GC のオブジェクト」と ADR 0028 の「実装（#38）」の重み）。

- `FuelInjector` が、GC のオブジェクトを作る命令の前に、隠した import `kibi.gc_alloc` でバイト数を RAM に数える呼び出しを足し、`array.new*`・`array.fill`・`array.copy`・`array.init_data`・`array.init_elem` の燃料を長さに比例させる。作る命令を持つモジュールだけ import が 2 つ（`kibi.fuel`・`kibi.gc_alloc`）になり、定義済みの関数の番号が 2 つずれる（`FuelInjector.Result.originalFunc` が戻す）。待機点への変換は、`kibi.gc_alloc` を止まらない import として扱う（待つ import の集合に入れない）。足すコードは MVP の命令（`local.tee`・`i64.*`・`call`・`drop`）だけなので、止まりうる関数の断りの条件は変わらない。待ち点を含まない入れ子のブロックで作るオブジェクトが、巻き戻しと巻き直しで正しく動くことを確かめた（`GcAllocationTest`）
- 出力が変わる（GC のオブジェクトを作る命令を持つモジュールだけ）ので、`Instrumentation.VERSION` を 4 → 5 にした。保存済みの計測ありのプロセスは一度だけ `MODULE_MISMATCH` の冷えた起動になる（保存形式は変えない。#924 と同じ手順）
- 確保した分は、インスタンスを閉じるまで返さない。GC のオブジェクトは待ち点の保存をまたがない（上の #851・#891 の追記の `captureState` の断り）ので、作り直したインスタンスは 0 から数え直す
- #1002 で、待ち点に入るときに、グローバルとテーブルから辿れる生きている量まで勘定を下げるようにした（ADR 0048 の「生きている量で数え直す」）。挿入するコードは変えないので、`Instrumentation.VERSION` は上げない
- 作業中に見つけた、配列の命令の負のオフセットで JVM の例外が漏れる件は、別の Issue（#1003）にした（下の「追記（#1003）」）

### 追記（#893）: パッシブ・宣言の要素セグメントの式の検証

Endive 1.2.0 の `Validator.validateElements` は、アクティブの要素の式しか `validateConstantExpression` に通さない（上流の main も同じ）。パッシブ・宣言の要素セグメントの式は、定数式に使えない命令・型の合わない値でも検証を通っていた。#893 で次のようにした。

- **判定の場所**: `EndiveRuntime.parseModule` の、`Parser.parse` の直後で、#706 の判定（`foreignFuncRefInitializer`）より先（`invalidPassiveElementInitializer`。#942 で `invalidConstExpr` に広げた）。`load`・`describe`・`Program.load`・`Program.loadMetered`（挿入・変換の後の読み込み）は、どれもここを通る。#706 より先に置くのは、正しくない WASM を「対応していない作り」と報告しないため。
- **規則**: 定数式の命令だけで、スタックにちょうど 1 つの値が残り、その型が要素の型に合う（`ValType.matches`。#942 で、`none` の穴をふさいだ `valTypeMatches` にした。下の「追記（#942）」）。`global.get` は不変のグローバルだけ、`ref.func` は関数の総数の範囲、`ref.null` のヒープ型は型の番号の範囲か抽象ヒープ型（範囲の外は `ValType` の解決が場所のない `InvalidException` を投げるので、先に見て場所を付けて断る）。**命令が取る値の型も確かめる**（Endive はアクティブの要素・グローバルの式でも、取る値の型を確かめない）: 算術は同じ型の数、`ref.i31` は i32、`struct.new` はフィールドの型（i8・i16 は i32）、`array.new`・`array.new_fixed` は要素の型と長さ（i32）、`*.new_default` は既定値が作れる型（null を持てない参照のフィールド・要素は断る）、変換は externref・anyref。最初の版は数だけを確かめたが、`(elem (ref null $SF) (struct.new $SF (i32.const -5)))`（`$SF` は funcref のフィールド 1 つの struct）が通り、`table.init` → `struct.get` → `table.set` → `call_indirect` で、インタプリタでは `ArrayIndexOutOfBoundsException` がそのまま漏れ、コンパイルありでは関数 0 が呼べる値（`(i32.const 0)`）まで作れたので、取る値の型も確かめることにした。`any.convert_extern`・`extern.convert_any` の結果が null を持てるかは、取った値に従う（仕様）。最初の版は常に null を持てる型で積んで、正しい WASM（`(elem (ref extern) (extern.convert_any (ref.i31 (i32.const 0))))` など）を断っていた。
- **文面**: `WASM の検証に通らない: 要素セグメント i（パッシブ|宣言）の項目 j: …`（番号はセクションの中の番号）。原因なしの `WasmLoadException` で、`AsyncifyUnsupported` にはしない。
- **Endive がもう断っている形**: 式の先頭の `ref.func` の範囲（flag 1・3 の関数の番号の並びを含む）は、`Validator` のコンストラクター（`declaredFunctions`）が `InvalidException` で断る。この判定に届くのは先頭でない `ref.func` だけ。
- **probe の結果**（修正の前。funcref の表に `table.init` で置いて `call_indirect`）: `v128.const` の下位 32 ビットが関数の番号として表に入る。0 なら関数 0 が呼べ、関数の数ちょうどならインタプリタで「unknown function」のトラップ、-5 ならインタプリタで `ArrayIndexOutOfBoundsException` がそのまま漏れた（コンパイルありでは「indirect call type mismatch」のトラップ）。`ref.null extern` は null として入った。`drop` の項目は `table.init`・`array.new_elem` で `MalformedException` のトラップになった。
- **残っていたこと（#893 の範囲の外）**: グローバルの初期値とアクティブの要素の式は、Endive が式の結果の型だけを確かめ、命令が取る値の型を確かめない。同じ形（`(global (ref $SF) (struct.new $SF (i32.const -5)))`）で、正しくない値・JVM の例外に届く。#942 で、上の判定をグローバル・表の初期値・アクティブの要素・データのオフセットにも使うようにした（下の「追記（#942）」）。Endive のアクティブの要素・表の初期値の型の規則は、`any.convert_extern`・`extern.convert_any` の結果の null の可否が違うので、正しい WASM を断る（上流への報告は #940）。
- Endive が直ったら、この判定とテスト（`PassiveElementValidationTest`）を外す。

### 追記（#942）: グローバル・表・アクティブの要素・データの定数式の検証

#893 の判定（`EndiveRuntime.invalidPassiveElementInitializer`）を `EndiveRuntime.invalidConstExpr` に広げ、Endive 1.2.0 が命令が取る値の型を確かめない（`Validator.validateConstantExpression` は `pop()` するだけ）残りの場所の定数式も、同じ規則で確かめるようにした。判定の場所（`parseModule` の `Parser.parse` の直後、#706 より先）、文面の形（`WASM の検証に通らない: <場所>: <理由>`。原因なしの `WasmLoadException`）、場所の番号（セクションの中の番号。グローバルは import を数えない）は #893 と同じ。

| 場所 | 期待する型 | `global.get` で読めるグローバル | 文面の場所 |
| --- | --- | --- | --- |
| グローバルの初期値 | グローバルの型 | import したものと、自分より前のグローバル | `グローバル i の初期値` |
| 表の初期値 | 表の要素の型 | import したものだけ | `表 i の初期値` |
| 要素セグメントのオフセット（アクティブ） | i32 | 全グローバル | `要素セグメント i（アクティブ）のオフセット` |
| 要素セグメントの項目（アクティブ・パッシブ・宣言） | 要素の型 | 全グローバル | `要素セグメント i（<種類>）の項目 j` |
| データセグメントのオフセット（アクティブ） | i32 | 全グローバル | `データセグメント i のオフセット` |

- **表の初期値は import したグローバルだけ**: Issue の本文は「要素・表の初期値は全グローバル」としていたが、仕様では表のセクションはグローバルのセクションより前にあり、表の初期値から見えるのは import したグローバルだけ。`wasm-tools validate` も `(global $gd funcref (ref.func $f)) (table 1 funcref (global.get $gd))` を断る（`ConstExprValidationTest` で確かめている）。Endive の検証は全グローバルで通すが、インスタンスを作るときに表の初期値をグローバルの初期化より前に評価する（`Instance` のコンストラクター）ので、定義したグローバルを読む形は動かない。仕様どおり import したものだけにした。文面は `global.get が読むグローバル n（import を数えた番号）はここでは読めない（import したものだけ）`（n は `global.get` の番号で import を数える。場所の `グローバル i の初期値` の i はセクションの中の番号で import を数えないので、書き分ける。`ConstExprValidationTest` が import ありのモジュールで確かめている）。
- **データのオフセットも含めた**: Issue のチェックリストにはなかったが、Endive の `validateData` も同じ `validateConstantExpression` を使うので、`(data (i32.add (i64.const 0) (i64.const 0)) "a")` が通っていた。同じ関数・同じ場所で直せるので含めた。
- **オフセットは i32 に固定**（Endive の `validateConstantExpression` と同じ）。table64・memory64 のモジュールは、Endive 1.2.0 の `Parser.parse` が定数式の検証より前に `MalformedException`（`(memory i64 1)` なら `invalid memory limit: 4`）で断るので、今は i32 に固定しても新しく断るものはない。Endive が memory64・table64 を読めるようになったら、i64 の表・メモリのオフセットを i64 で確かめるように直す（そのままでは正しいモジュールを断る）。アクティブの要素の項目の期待する型は要素の型（要素の型が表の型に合うことは Endive が確かめる）。
- **文面の期待する型の呼び名**: 結果の型が合わないときの文面を、場所ごとに `要素の型`・`グローバルの型`・`表の要素の型`・`オフセットの型` にした（パッシブ・宣言の要素の文面は変わらない）。ただし読み込みから見えるのは `要素の型`（アクティブの要素の項目。表の型には合うが要素の型には合わない形で、`ConstExprValidationTest` が確かめている）だけ。ほかの 3 つ（と、グローバルの初期値の「import したものか前のグローバルだけ」の範囲）は、Endive の `validateConstantExpression` が結果の型と後ろのグローバルを先に断るので、今は届かない。Endive が直って判定が先に届くようになったときのための呼び名で、仕様として検査はしていない。
- **Endive が先に断る形には届かない**: 後ろのグローバルを読む初期値、スタックが足りない式、結果の型が合わない式は、Endive の `Parser.parse` が断る。正しい WASM のうち、`(global (ref any) (any.convert_extern <null を持てない extern>))` のように Endive の規則で断られるもの（#940）は、こちらでは直せない。
- **計測ありの経路**: `Program.loadMetered` では、正しくない式が挿入・変換を通ってから、最後の `runtime.load` でこの判定に断られる（`FuelInjector`・`Asyncify` の定数式の写しには型の検査を足さない。#893 と同じ理由）。初期値の式を持つ表は `FuelInjector` が「初期値の式を持つテーブルには対応していない」で、グローバルを import するモジュールは「グローバルの import には対応していない」で、この判定より先に断る（前からの制約）。そのため、表の初期値の判定は、計測ありの経路では今は届かない。`ConstExprValidationTest` は計測ありの経路の文面も見て、この判定に届く形では `WASM の検証に通らない: <場所>` で断ること、先に挿入が断る形ではその文面であることを固定している。
- **`none` の部分型**: 型が合うかの判定に Endive 1.2.0 の `ValType.matches` をそのまま使うと、`heapTypeSubtype` が `none` を any と番号の struct・array の型の部分型としか扱わない（仕様では any の階層の全部の型の部分型）ので、`(struct.new $X (ref.null none) …)`（`$X` のフィールドが `eqref`・`structref`・`arrayref`・`i31ref`）や `array.new`・`array.new_fixed` の同じ形、パッシブの `(elem eqref (ref.null none))` のような正しい WASM を、グローバル・表の初期値・要素の項目のどこでも断っていた（`ref.null none` は Binaryen が any の階層の null に出す標準の形。パッシブ・宣言の要素の分は #893 から）。`EndiveRuntime.valTypeMatches` で、取った値が `none` の参照のときだけ、目的の型が any の階層（any・eq・i31・struct・array・none と、番号の struct・array の型）で null の可否が合えば通すようにした。`nofunc`・`noextern`・`noexn` と、宣言した部分型・別の rec グループの同じ形の型は、Endive の判定が正しく扱うので任せる。`ConstExprValidationTest` が、正しい形が全部の読み込みの経路で通って動くことと、階層・null の可否が違う形を断ることを確かめる。Endive 自身の検証（関数の本体と、定数式の結果の型）も同じ穴で、`(global eqref (ref.null none))` などの正しい WASM を断るが、こちらでは直せない（上流への報告と後始末は #1013）。
- **`Instrumentation.VERSION` は上げない**: 挿入・変換の出力は変わらず、断るものが増えるだけ（#851・#893 と同じ）。保存形式も変えない。今まで読み込めた正しくない WASM を保存したプロセスは、復元のときに `WasmLoadException` で失敗するようになるが、対象は正しくない WASM だけなので許容する（上の `none` の穴を直したので、新しく断るのは `wasm-tools validate` も断る形だけ。正しい WASM のうち、この判定が新しく断るものはないことを、`ConstExprValidationTest` の正しい式の側のテストで確かめている）。
- **負荷**: 判定は読み込みのときに 1 回だけ（関数の型とグローバルの一覧は 1 回だけ作り、場所ごとには読める数の上限だけを変える）。共有の状態を持たない。コストは「命令が取る値の数（式の長さの和に比例）× 型の照合 1 回のコスト」で、式の長さだけには比例しない。型の照合（`valTypeMatches` → Endive 1.2.0 の `ValType.matches` → `heapTypeSubtype`）は、取った値と期待する型の番号が違うと上位の型を 1 段ずつたどり、各段で `TypeSection.canonicallyEquivalent`（`crossModuleCanonicallyEquivalent`）に入る。これは rec グループの全部の型を毎回構造で比べ（グループの大きさに比例）、グループの外の型への参照は結果を覚えずに再帰で比べ直す（`refIdxCanonicallyEquals`。同じ形の型の鎖を 2 系列作ると、深さに対して倍々に増える）ので、型セクションの形しだいで大きくなる（Endive のソースを読んで確かめた。実行しての計測はしていない）。同じ照合は Endive 自身の検証（関数の本体と、定数式の結果の型）も 1 命令・1 式ごとに呼ぶので、この判定が新しい最悪の場合を足すわけではない（照合の回数が、定数式の取る値の分だけ増える）。Endive の型の照合の最悪の場合を抑えるのは、この判定の範囲の外。
- Endive が直ったら、この判定とテスト（`ConstExprValidationTest`・`PassiveElementValidationTest`）を外す。

### 追記（#937）: 関数の型の部分型を使う間接呼び出し

今までは、間接呼び出し（`call_indirect`・`call_ref`）が止まりうるかを、止まりうる関数の型との完全一致（引数と結果の並び）で決めていた。Endive 1.2.0 の `call_indirect` は型の違う関数も呼ぶので、関数の型の部分型（GC・関数参照の提案の `sub`）を使うモジュールでは、止まりうる関数が、止まりうるとみなさない間接呼び出しから呼ばれ、呼んだ側を書き換えないので巻き戻しが壊れていた（例: `$s (sub $t (func (param anyref)))` の止まりうる関数を `call_indirect (type $t)`（`$t` は `(param eqref)`）で呼ぶ）。#937 で次のようにした。

- **Endive の照合は 2 通り**（`InterpreterMachine` の `CALL_INDIRECT`）。表の関数が同じインスタンスのものなら、型の番号が同じか、宣言した部分型（上位の型を推移的にたどり、各段で rec グループをまたいだ構造の同値も見る。`ValType.heapTypeSubtype`）。ほかのインスタンスのものなら、構造の部分型（`FunctionType.matches`。引数は反変、結果は共変、参照の位置は部分型。`sub` の宣言は要らない）。`call_ref` には実行時の確かめがなく、参照は静的な型の部分型の関数を指す。
- **同じインスタンスの照合**（`Transformer.suspendTypes`）: 止まりうる関数の型に加えて、その型が宣言した上位の型を推移的にたどった型の並びも入れる（`addSuspendType`）。呼び出しの型の並びがこのどれかと同じなら止まりうる。並びの一致は構造の同値より粗い（型付きの参照はどれも `BOT`）ので、正規の同値は安全側に含まれる。止まりうる import も、表には自分のインスタンスの関数として入り（要素セグメントは持ち主を自分のインスタンスにする）、宣言した import の型で照合されるので、同じ扱い。`sub` で上位の型を宣言しないモジュール（MVP・参照型の提案のもの。lua.wasm・同梱の OS・C の CLI を含む）は、今までと同じ出力になる。
- **外の型の照合**（`externalSuspendTypes`。#757 のコンポーネントのほかのモジュールの止まりうる関数の型。`Transformer.externalMatch`）: 構造で保守的に比べる。引数・結果の数が同じで、数値の位置は同じ型、参照の位置は同じ階層（any・eq・i31・struct・array・none / func・nofunc / extern・noextern / exn・noexn）なら合いうるとみなす。反変・共変の向きまでは見ない（階層が同じなら合うとするので、より広い）。型を追えない参照（`BOT`）と知らない参照型は、どの参照の位置にも合い、数値の位置には合わない。呼び出し側か外の型のどちらかが `BOT` を含むときは、階層を比べずに形（引数・結果の数と数値の位置）だけで合いうるとみなす（より広いので安全側。階層まで比べると、`BOT` を含む型の 1 つごとに相手をすべてなめ、最悪で型の数と外の型の数の積になる。型の上限はモジュールごとに 100,000）。外の型は解析の間に変わらないので、型の番号ごとの真偽の配列を 1 回だけ作り、命令ごとには配列を引くだけにする（参照を階層の先頭にまとめた鍵の集合と、参照の位置をまとめた形の集合を、型ごとに 1、2 回引く。型の数と外の型の数の和に比例する）。共有のテーブルと `foreignFuncRefs` で絞る今の分岐（#757）は変えない。`Analysis.suspendTypes` は今までどおり止まりうる関数の正確な型を返し、広げる照合は受け取る側でする（コンポーネントの不動点の回し方は変わらない）。
- **断りが増える**: 止まりうるとみなす間接呼び出しが増えるので、上位の型の `return_call_indirect`・`return_call_ref` は「止まりうる関数への末尾呼び出し」で断るようになる。正しい向き（今までは巻き戻しが壊れていた）。
- **`Instrumentation.VERSION` を 3 → 4 にした。** #851・#891 の直しは「正しくない出力（検証に通らない）だった形だけが変わる」ので上げなかったが、この直しは、検証に通る出力だった形（上位の型を宣言したモジュール、GC の抽象参照や型付きの参照を引数に持つコンポーネント）の出力を変えうる。ADR 0082 の規則どおり上げ、保存済みの計測ありのプロセスは一度だけ `MODULE_MISMATCH` の冷えた起動になる（保存形式は変えない。#389 と同じ手順）。
- 参照は null しか退避できないのは変わらない。待ち点に着いたときに、間接呼び出しの anyref・eqref などの引数（巻き直しで要る一時ローカル）が null でなければ、巻き戻しで `unreachable` で止まる。
- テスト: `AsyncifySubtypeTest`（Issue の例と、2 段の上位の型・結果の共変を巻き戻して巻き直す、部分型の import・`call_ref` の解析、上位の型の `return_call_indirect` の断り、`sub` のない並び違いの型は止まりうるとみなさない、外の型の階層の照合）。

### 追記（#1003）: GC の配列の命令の範囲の外で漏れる JVM の例外

#939 の作業中に、Endive 1.2.0 の GC の配列の命令が、オフセットと長さを符号付きの `int` のまま足して範囲を確かめる（`offset + len > arr.length()` の形）ことを見つけた。インタプリタ（`InterpreterMachine`）もコンパイルあり（`compiler/internal/Shaded`）も同じ形。#1003 で次のようにした。

- **probe の結果**（修正の前。コンパイルありとインタプリタだけ、計測ありと計測なしの 4 通りで、どれも同じ結果。配列の長さは 10、データ・要素のセグメントの長さも 10）:

  | 形 | 結果 |
  | --- | --- |
  | `array.fill`（数値・参照の要素）のオフセット -1・`INT_MIN`・`0x7FFFFFFF`、長さ 2 | `ArrayIndexOutOfBoundsException` が漏れる |
  | `array.fill` のオフセット 1、長さ `0x7FFFFFFF` | 漏れる（1〜9 を書いてから） |
  | `array.copy`（数値・参照）の宛先か元のオフセットが -1・`INT_MIN`・`0x7FFFFFFF`、長さ 2 | 漏れる |
  | `array.init_data` の宛先のオフセットが負・`0x7FFFFFFF`、元のオフセットが負 | 漏れる（元の `0x7FFFFFFF` は Endive が `out of bounds memory access` のトラップにする） |
  | `array.init_elem` の宛先か元のオフセットが負・`0x7FFFFFFF` | 漏れる |
  | `array.new_data`・`array.new_elem` のオフセットが負（`array.new_elem` は `0x7FFFFFFF` も）、長さ 2 | 漏れる |
  | `array.new_data`・`array.new_elem` の長さ -1 | 計測ありは `kibi.gc_alloc`（#939）の `OUT_OF_MEMORY`、計測なしは `NegativeArraySizeException` が漏れる |
  | `array.new`・`array.new_default`（数値・参照）の長さ -1 | 同上（計測ありは `OUT_OF_MEMORY`、計測なしは `NegativeArraySizeException` が漏れる） |
  | `elem.drop` した後の `array.init_elem`、元のオフセットが負で、元のオフセット + 長さが 0 以下（長さ 1 以上。例: 宛先 0・元 -1・長さ 1） | **`NullPointerException` が漏れる**（落としたセグメントは null になり、確かめが「元のオフセット + 長さ > 0」だけなので通る）。`data.drop` 後の `array.init_data`・落とした後の `array.new_data`・`array.new_elem` は、同じ組でも Endive のトラップか漏れる `IndexOutOfBoundsException` で、NPE にはならない |
  | 長さが `0x7FFFFFFF` で和が桁あふれしない組（`array.copy`・`init_*` のオフセット 1） | Endive のトラップ（正しい） |
  | 長さ 0 で負のオフセット、負の長さ（`fill`・`copy`・`init_*`）、`new_*` の長さ 0 で負のオフセット | **何もせずに成功する**（仕様ではトラップ） |

- **漏れたときの行き先**（修正の前）: `EndiveWasmInstance.call` の `rethrow` が、知らない例外をそのまま投げ、`ProcessRunner.exceptionExit` がそのプロセスだけを `CRASHED` にしていた（理由は `internal error (ArrayIndexOutOfBoundsException)`）。マシンとほかのプロセスは止まらない。ゲストの `try_table` は、Endive が `WasmException` しか捕まえないので捕まえない。start 関数で漏れたときも、`translateInstantiateFailure` の `else -> rethrow(e)` に届いて同じ扱い。
- **方式: ランタイムの例外の変換**（`EndiveRuntime.rethrow` の `arrayBoundsTrap`）。`hostThrowable` の外しの後に、`IndexOutOfBoundsException`（その下の `ArrayIndexOutOfBoundsException` も）と `NegativeArraySizeException` を、`WasmTrapKind.OTHER` の `out of bounds array or segment access` のトラップにする。コンソールの理由は `trap`（`OTHER` の文）。読み込みのときの書き換え（`FuelInjector` の前に符号なしの確かめを足す）と比べて選んだ:
  - サーバーへの負荷: 変換は例外の道だけを通り、普段の命令は変わらない。書き換えは配列の命令ごとに確かめが増える。
  - 状態保存との相性: 変換は出力を変えないので `Instrumentation.VERSION` を上げず、保存済みのプロセスが冷えた起動にならない。書き換えは上げる。
  - 実装の単純さ: `array.fill`（スタックが [ref, off, val, len]）と `array.copy`（[dref, doff, sref, soff, len]）は、オフセットを読むのに参照か任意の型の値をローカルに逃がす必要がある。型付きの参照型のローカルは止まりうる関数の断り（#384 の `untypedReason`、`Asyncify` の `newLocal`）に新しく当たり、#939 の「足すコードは MVP の命令だけ」の不変条件が崩れる。計測なしのモジュール（`load` を直に使う道）も守れない。
- **見分け方は型だけ。** 同じ場所で何度も起きた暗黙の例外は、HotSpot の `OmitStackTraceInFastThrow` でメッセージもスタックもなくなるので、メッセージやスタックの先頭のクラスでは見分けない。文も固定。`NullPointerException`・`ClassCastException` などには広げない。Endive が包まずに直に呼ぶ自前のコード（`WrittenPagesMemory`・`BudgetedTable` など）の範囲外の不具合も、この変換でトラップに見えるが、どちらもそのプロセスだけを `CRASHED` で終えるのは変わらない（#41）。ホストの関数が投げた `IndexOutOfBoundsException` は `HostThrowable` に包まれているので、今までどおりそのまま投げる。
- **種類は `OTHER` にそろえる。** Endive 自身の配列の範囲外（`out of bounds array access`）も `trapKind` で `OTHER` になるので、同じ命令の範囲外がオフセットの符号で種類を変えない。要素のセグメントの範囲外は、Endive 自身のトラップなら `TABLE_OUT_OF_BOUNDS`、変換したものは `OTHER` で、変換した例外からはどちらの範囲外かが分からない。新しい列挙値は足さない。
- **変換する範囲が広がる命令**: 計測なしのモジュールの負の長さの `array.new`・`array.new_default` も `NegativeArraySizeException` になるので、この変換で `internal error` から `OTHER` のトラップに変わる（計測ありは今までどおり `OUT_OF_MEMORY`。`ArrayBoundsTrapTest` が 4 通りで確かめる）。
- **残っていること**（変換では直らない。上流への報告と後始末は #1057）:
  - 落とした要素セグメントへの `array.init_elem`（上の表の `NullPointerException` の行）。`NullPointerException` は型だけでは Endive の範囲の確かめの漏れと自前のコードの不具合を見分けられないので、変換しない（広げると関係ないバグがトラップに見える）。今までどおり `internal error (NullPointerException)` でそのプロセスだけが `CRASHED` になり、マシンとほかのプロセスは止まらない。`ArrayBoundsTrapTest` が今の振る舞いを固定する。
  - 何もせずに成功する形（上の表の最後の行）。漏れも状態の破壊もないので塞いでいない（`ArrayBoundsTrapTest` が今の振る舞いを固定する）。塞ぐなら `FuelInjector` で長さが負のときにトラップさせる形になり、`VERSION` が上がる。
  - 部分的な書き込み（`array.fill` のオフセット 1、長さ `0x7FFFFFFF` は 1〜9 を書いてから漏れる）。トラップはゲストに捕まらずプロセスが終わるので、外からは見えない。
- テスト: `ArrayBoundsTrapTest`（上の表の組が 4 通りでトラップになる、範囲の中と Endive がもう断っていた形は今までどおり、何もせずに成功する形の固定、`try_table` で捕まえない、start 関数、ホストの関数の例外は変えない。コンパイルありの経路でインタプリタに落ちていないことも確かめる）、`ArrayBoundsCrashTest`（`exec` の p1 のコマンドで、そのプロセスだけが `crashed: trap` になり、ほかのプロセスが動き続ける）。
- Endive が直ったら、`arrayBoundsTrap` の枝とテストの固定した振る舞いを外す。

## #338 での改善

#338（変換の速さの改善）は、Issue の 3 つの項目を別々の PR で入れ、それぞれで `Instrumentation.VERSION` を上げて、ここに測った表を足した。待ち点ごとに退避する集合を分けるかは、測って分けないことにした（下の「待ち点ごとに退避する集合を分けるか」）。3 つをまとめて戻した形との比べは、下の「#338 の前と今（まとめ）」。待たない計算に効くランのまとめ方は #1091 に移した

### 生きているローカルだけを退避する（`Instrumentation.VERSION` 1 → 2）

- **退避する集合は関数ごとに 1 つ**（待ち点ごとには分けない）。積むコードと取り出すコードは、同じ 1 つの並び（番号の小さい順）から作る。待ち点ごとに分けると、`br_table` で分ける分だけ `luaV_execute` が大きくなり、JVM のメソッドの上限（上の「#341 での変更」）に近づく。まず関数ごとの和にした。待ち点ごとに分けるかは、測って分けないことにした（下の「待ち点ごとに退避する集合を分けるか」）
- **元のローカル（引数と宣言したもの）**: どれかの待ち点（止まりうる呼び出し）の直後で生きているものの和。関数の本体の制御フロー（分岐・loop の後ろ向きの辺・`br_table`・`try_table` の catch 先への辺）で、基本ブロック単位の後ろ向きの生存解析をする。catch 先への辺は、`try_table` の中の投げうる命令（呼び出し・`throw`・`throw_ref`）から、囲むすべての `try_table` の catch 先へ張る（止まった呼び出しが、再開した後で投げうる。Lua の `error` は例外で、catch の先でローカルを読む）。実装は、`try_table` ごとに「自分の catch 先と外側の節」を持つ節の頂点を 1 つ作り、命令からは内側の節 1 つへだけ辺を張る（命令ごとに囲むすべての catch 先の配列を作ると、確保が「命令の数 × 入れ子の深さ」になり、小さな入力で大きな確保をさせられるため。#40）。巻き直しの道は元のローカルを読まない（ランと呼び出しを飛ばす）ので、これで足りる
- **一時ローカル**: 巻き直しで読むものだけ。待ち点の直前でオペランドスタックを移したもの（`keep`）、待ち点の構造の引数（`if` の条件を含む）、やり直す呼び出しに要る引数（止まりうる import・`call_indirect`。止まりうる `call_ref` は断る（#923）ので、`call_ref` の参照は退避しない）。次のものは退避しない
  - 定義済みの関数への直接の `call` の引数（呼ばれた側が自分の生きているローカルを戻す）
  - 燃料切れ（`kibi.async_fuel`）の引数（巻き直しでは見ない）
  - 構造の引数・結果の専用の一時ローカル（巻き直しの途中で書かれる）
  一時ローカルは使い回すので、どこかの待ち点で当たったものの和を取る
- 退避しないローカルは、巻き直しの後は呼ばれたときの値か 0 のまま。止まった呼び出しより前の待ち点の構造も巻き直しで通るが、ランと呼び出しを飛ばすので、そこで古い値を読んでも害はない
- **決定性**: 解析は入力のバイト列だけで決まる。解析の頂点（基本ブロックと catch 先の節）の数 × ローカルの 64 個の組の数が 2^20 を超える関数は、すべてを退避する（今までの形）。時間・メモリの余裕では切り替えない。上限を超えるかは、後続の配列を作る前に基本ブロックの数で調べる。追えない分岐（GC の `br_on_*`）を持つ止まりうる関数は、解析まで届かず、変換が断る（`AsyncifyUnsupported`。`emitPlain`。解析にも保険の `null` を残している）
- **確かめ方**: テスト用の切り替え（`AsyncifyDebug`）で、すべてを退避する形と、退避しないローカルに巻き直しの入口でごみ（`0x5EADBEEF…`）を入れる形を作れる。lua.wasm で、燃料 20,000 ごとに巻き戻しながら（約 1,900 回）、例外（`pcall`・`error`）・コルーチン・コールバック・文字列の処理を通る式を動かし、3 つの形の出力が巻き戻さないときと同じことを確かめる（`AsyncifyLivenessTest`）。lua.wasm にない形（引数を持つ block・loop・if・try_table、引数のある止まりうる import、定義済みの関数への直接の `call`・`call_indirect`、外の型（`externalSuspendTypes`）の、export したテーブルへの `call_indirect`）は、手で書いたモジュールで、入力待ちと燃料切れの両方で 3 つの形の結果が同じことを確かめる。止まりうる `call_ref` は、変換の出力が検証に通らなかった（参照を funcref の一時ローカルに移す。#922 の前からある）。#923 で変換せずに断ることにした（下の「追記（#923）」）
- 生きていない参照型のローカル（死んだ exnref など）は、null でなくても積まないので trap しなくなった。生きている、null でない参照は今までどおり trap する（どちらも `AsyncifyLivenessTest`）

測ったこと（`AsyncifyBenchmarkTest`。`-Pkibi.asyncifyBenchmark=true`）。環境: Windows 10 / x86_64、Java 17（Gradle のテスト）。lua.wasm（燃料の計測コードを挿入し、燃料切れも待ち点にする段1）。時間は 5 回の中央値。括弧は「挿入だけ」（変換しない）との比。

| lua.wasm | すべて退避（前） | 生きているものだけ（後） |
| --- | ---: | ---: |
| 変換した関数 / 全体 | 745 / 1,064 | 745 / 1,064 |
| 止まりうる呼び出し（うち燃料切れ） | 5,403（1,333） | 5,403（1,333） |
| 退避するローカル（変換した関数の和） | 8,134 | 4,301（-47%） |
| 関数あたりの最大 | 50 | 47 |
| 退避した値の数の最大（`AsyncifyLivenessTest` の式、巻き戻し約 1,900 回） | 509 | 362 |
| コード（変換前 526,074 バイト） | 933,306 バイト | 898,146 バイト（-3.8%） |
| いちばん大きい関数（`luaV_execute`）の命令の数（挿入だけで 15,761） | 21,827 | 21,797 |
| 変換の時間 | 219 ms | 277 ms |
| 読み込み（ランタイムコンパイラ。挿入だけで 423 ms） | 826 ms | 779 ms |
| 数値のループ（100 万回）。インタプリタ（挿入だけで 14,067 ms） | 16,380 ms（1.16 倍） | 15,972 ms（1.14 倍） |
| 同じく、ランタイムコンパイラ（挿入だけで 1,415 ms） | 2,187 ms（1.55 倍） | 2,166 ms（1.53 倍） |
| `table.sort`（20 万要素）。インタプリタ（挿入だけで 48,790 ms） | 70,834 ms（1.45 倍） | 70,920 ms（1.45 倍） |
| 同じく、ランタイムコンパイラ（挿入だけで 1,081 ms） | 1,631 ms（1.51 倍） | 1,603 ms（1.48 倍） |
| 文字列（3 万回）。インタプリタ（挿入だけで 9,229 ms） | 12,047 ms（1.31 倍） | 12,011 ms（1.30 倍） |
| 同じく、ランタイムコンパイラ（挿入だけで 467 ms） | 1,071 ms（2.29 倍） | 1,067 ms（2.28 倍） |

- 退避する値は、およそ半分から 3 分の 2 になった。巻き戻しの費用（退避した値の数 × `FuelCosts.ASYNC_VALUE`）と、待っている間の `Process.asyncStack` の大きさ（保存する量）が、その分減る
- 待たない計算の速さは、ほとんど変わらない（1〜2%）。待たない道で払っているのは、退避ではない。ランと呼び出しを包む `if (state == NORMAL)` と、待ち点の前後でスタックを一時ローカルに移すコードの分。これは次の PR（ランをまとめる）で扱う
- 変換の時間は、解析の分だけ増えた（+58 ms）。出力が小さくなった分、パースと検証（読み込み）は軽くなった

### 解析を細かくする: 間接呼び出しを、参照が取られうる関数で絞る（`Instrumentation.VERSION` 5 → 6）

- **`call_indirect`・`call_ref`（とその末尾呼び出し）は、型が同じ（か宣言した上位の型の）止まりうる関数のうち、参照が取られうるものがあるときだけ止まりうるとみなす。** 参照が取られない関数は、テーブルにも関数の参照にも入らないので、間接呼び出しからは呼ばれない。参照が取られうる関数（`Transformer.referencedFuncs`）は、次のすべて。どれかを読めなければ、すべての関数を取られうるとみなす（前と同じ判定）
  - 要素セグメントのすべての形（能動・パッシブ・宣言。関数の番号の並びと、式の `ref.func` の両方）
  - グローバルの初期値の `ref.func`
  - 関数の本体の `ref.func`（Endive の検証が「宣言済みの関数だけ」を確かめていると決めつけず、自分で集める。#893 の穴の前例）
  - export した関数（ほかのモジュールが import して、共有するテーブルや関数の参照に入れられる）
  - import した関数も同じ規則で入る（止まりうる import `fd_read` などを表に入れたもの）
  - 初期値の式を持つテーブル（関数参照の提案の形）があるモジュールは、式を追わずに、すべての関数を取られうるとみなす（型だけの判定に戻る。挿入（`FuelInjector`）がこの形を断るので、本番の読み込みでは届かない保険）
- 集めるのは、このモジュールの中で作る参照だけ。コンポーネントでほかのモジュールから入る関数の参照（このモジュールが import していて参照を取っていない関数のものも含む）は、外の型（`externalSuspendTypes`。#757・#937）で止まりうるとみなす。閉じた（import も export もしていない）テーブルに外の参照が入りうるか（`Transformer.foreignFuncRefs`）は、#757 では funcref と追えない参照型だけを見ていたが、funcref のフィールドを持つ struct・array は anyref・eqref・structref・arrayref・externref（`any.convert_extern` で戻す）・exnref（例外の値）でも運べて、`ref.cast` → `struct.get` → `table.set` で閉じたテーブルに入れられる。前は同じ型の止まりうる関数がモジュールにあれば（参照が取られなくても）偶然ふさがっていた形なので、これらの参照型を import・export した関数の引数・結果、グローバル、タグに持つモジュールも、入りうるとみなすようにした（外すのは、中身を持てない i31ref と、null だけの none・nofunc・noextern・noexn）。p1 は外の型が空で、ホストは関数の参照を作らないので、この前提に頼らない
- 外の型に当たる間接呼び出しは、今までどおり最初から止まりうる（中身をほかのモジュールが入れられる）。`Analysis.suspendTypes`（コンポーネントの全体の不動点に渡す型）は、今までどおり止まりうる関数すべての型で、参照で狭めない（ほかのモジュールへの伝わりを変えない）
- **解析を作業リストにした。** 前は、答えが変わらなくなるまで全部の本体をなめ直したので、呼び出しの鎖を呼ばれる側ほど後ろに並べたモジュールでは「関数の数 × 命令の数」になった（#40 の時間の上限に当たりうる）。今は、本体を 1 回なめて、呼ばれる関数 → 呼ぶ関数の逆向きの辺と、呼び出しの型 → その型の間接呼び出しを持つ関数の表を作り、止まりうる import から作業リストで一度ずつ伝える（命令の数と関数の数に比例）。なめる間は関数ごとに `checkpoint` を呼ぶ。答え（最小の不動点）はたどる順に依らないので、出力は決定的
- テスト用の切り替え `typeOnlyIndirect`（型だけで絞る前の判定）を残し、測って比べる（本番は使わない）
- 読めずに戻ったときも、変換は正しいまま絞り込みだけが黙って効かなくなるので、戻った理由をテスト用の `Asyncify.indirectNarrowing` で返し、形ごとに確かめる
- テスト: `AsyncifyIndirectTest`（型が同じでも参照の取られない止まりうる関数は間接呼び出しを止まりうるにしない、参照を取る 7 つの形と止まりうる import を表に入れた形、初期値の式を持つテーブル（戻った理由まで）、上限つき・型付きの要素型・複数のテーブル、funcref を運べる参照型を import・export した閉じたテーブル、参照の取られない関数を経由する鎖、逆順の長い鎖と `checkpoint`）

測ったこと（`AsyncifyBenchmarkTest`。環境は上と同じ。Java 17、5 回の中央値。括弧は「挿入だけ」との比）。

| lua.wasm | 型だけで絞る（前） | 参照で絞る（後） |
| --- | ---: | ---: |
| 変換した関数 / 全体 | 745 / 1,064 | 745 / 1,064 |
| 止まりうる呼び出し（うち燃料切れ） | 5,403（1,333） | 5,403（1,333） |
| 退避するローカル | 4,301 | 4,301 |
| コード（変換前 526,074 バイト） | 898,413 バイト | 898,413 バイト |
| いちばん大きい関数（`luaV_execute`）の命令の数 | 21,797 | 21,797 |
| 変換の時間 | 241 ms | 275 ms |
| 読み込み（ランタイムコンパイラ。挿入だけで 403 ms） | 804 ms | 715 ms |
| 数値のループ。インタプリタ / ランタイムコンパイラ | 0.99 倍 / 1.55 倍 | 0.99 倍 / 1.55 倍 |
| `table.sort`。インタプリタ / ランタイムコンパイラ | 1.33 倍 / 1.54 倍 | 1.35 倍 / 1.51 倍 |
| 文字列。インタプリタ / ランタイムコンパイラ | 1.22 倍 / 2.29 倍 | 1.21 倍 / 2.29 倍 |

同梱の標準 OS（`os.zip` のコマンド）とテスト用の p1 の WASM の 76 モジュールの合計: 変換した関数 1,837 → 1,836、コード 3,082,855 → 3,079,533 バイト。変わったのは `prompt-wasi.wasm`（33 → 32 関数）だけ。

- **lua.wasm と同梱の OS には効かなかった。** 出力が同じなので、lua.wasm の間接呼び出しの型には、どれも参照が取られうる止まりうる関数がある（Lua の C 関数は `io.read` と同じ型 `(i32) -> i32` で、すべて表に入る。ADR 0316 の「分かったこと」）。#389 の「文字列の処理だけ R が残るのは、確保などの小さな関数が型の一致で変換されるから」という見込みは、この絞り方では確かめられなかった（型の一致で変換される関数は、どれも参照の取られる関数の型と一致する）。速さ・読み込みの差は、測るたびの揺れの幅（同じ出力のものどうしで数 % 〜 10%）
- 入れた理由: 正しく絞れる形（関数ポインターの型が、表に入る止まりうる関数の型と違うもの。C++ の仮想関数を持たない C のプログラムなど）で変換が減る。解析が線形になり、悪意のある並べ方のモジュールで読み込みの時間の上限に当たらなくなる。どちらも出力の正しさを変えない
- 出力が変わりうるので `Instrumentation.VERSION` を 5 → 6 にした（lua.wasm・同梱の OS の出力は変わらないが、ADR 0082 の規則どおり上げる。保存データは一度だけ `MODULE_MISMATCH` の冷えた起動になる。保存形式は変えない）

### ランをまとめる: 燃料の確かめを 1 つの呼び出しの場所に畳む（`Instrumentation.VERSION` 6 → 7）

止まりうる関数の燃料の確かめ（`if (fuel < 0) fuel = kibi.fuel(fuel)`。挿入が関数の入口と loop の先頭ごとに入れる）は、段1では中の `kibi.async_fuel` が待ち点なので、今までは待ち点の構造（`if`）として出していた。条件を一時ローカルに移して退避し、`if` の中に「引数を一時ローカルへ移すラン」「呼び出し」「結果を fuel に入れるラン（`else` 付き）」を持つ形で、lua.wasm の止まりうる呼び出し 5,403 のうち 1,333 がこれだった。#338 の「ランをまとめる」の最初の形として、これを 1 つの呼び出しの場所に畳んだ。

- **形**: 直前のランを `if (state == NORMAL) (result i32) { …; fuel < 0 } else { 1 }` にして条件を積み、`if <条件> { if (state == NORMAL || k == K) { fuel を積む; call kibi.async_fuel; <巻き戻しなら k = K で $unwind へ>; fuel に入れる } }` にする。条件の下にスタックの値がある（引数を持つ loop の先頭）ときは、条件を退避しない一時ローカルによけてから下の値を移し、積み直す
  - 待たない道（燃料が残っている）では、条件の一時ローカルへの出し入れがなくなり、`if` の中のランの包み 2 つと、引数・結果の一時ローカルがなくなる
  - 巻き直しでは条件が 1 なので中に入り、番号の合う呼び出しだけをやり直す。そのとき積む fuel は退避していない古い値（か、テスト用のごみ）だが、巻き直しで着いた `kibi.async_fuel` は引数を見ない（`onFuelExhaustedUnwindable`）ので害はない。fuel のローカル（と `try_table` を含む関数のグローバル）の扱いは今までと同じ（巻き直しで着いた呼び出しの結果を入れる）
  - 条件は退避しない（今までは `if` の引数として一時ローカルに入れて退避していた）
- **見分け方**: 挿入（`FuelInjector`）が、確かめの `if` の位置を `FuelSites.checks` として返し、変換に渡す（#389 の課金の位置と同じ方針で、命令の形を真似て探さない）。変換は、その位置の `if` が待ち点を含む（段1の止まりうる関数の中）ときだけ畳む。中身が挿入の出す形（fuel を読む・燃料切れの呼び出し・fuel に書く）でない、位置が `if` でない、関数の数と合わないときは、内部の誤りとして変換できない（`AsyncifyUnsupported`）として断る。段2（燃料切れが待ち点でない）と葉の関数では、確かめはランの中の普通の命令のままで、出力は変わらない
- 位置を渡さなければ（`FuelSites.withoutChecks()`、`fuelSites = null`）今までと同じ出力（測って比べるため。本番の `Instrumentation` はいつも渡す）
- 燃料の課金は今までどおり `if (state == NORMAL)` のランの中にあり、巻き直しの間は引かない（`AsyncifyFuelEstimateTest`。燃料をグローバルで数える `try_table` の関数でも確かめた）
- テスト: `AsyncifyLivenessTest`（lua.wasm を燃料 20,000 ごとに巻き戻しながら、畳む形の 3 つのデバッグの形と、畳まない形で出力が同じ）、`AsyncifyMultiValueTest`（引数を持つ loop の先頭の確かめ。燃料 3 ごとに巻き戻す）、`AsyncifyFuelEstimateTest`（位置の誤りで断る、使う燃料が同じ）

測ったこと（`AsyncifyBenchmarkTest`・`AsyncifyFuelBenchmarkTest`。環境: Windows 10 / x86_64、Java 17（Gradle のテスト）、5 回の中央値。括弧は「挿入だけ」との比）。

| lua.wasm | 畳まない（前） | 畳む（後） |
| --- | ---: | ---: |
| 変換した関数 / 全体 | 745 / 1,064 | 745 / 1,064 |
| 止まりうる呼び出し（うち燃料切れ） | 5,403（1,333） | 5,403（1,333。すべて畳んだ） |
| `if (state == NORMAL)` の包み（ラン） | 14,517 | 11,851（-18%） |
| 退避するローカル（変換した関数の和） | 4,301 | 3,531（-18%） |
| 関数あたりの最大 | 47 | 42 |
| 退避した値の数の最大（`AsyncifyLivenessTest` の式、燃料 20,000 ごとに巻き戻し約 3,800 回。#389 の重みで燃料が増えたので、#922 の約 1,900 回より多い） | 372 | 331（-11%） |
| コード（変換前 526,074 バイト） | 898,413 バイト | 858,751 バイト（-4.4%） |
| いちばん大きい関数（`luaV_execute`）の命令の数（挿入だけで 15,761） | 21,797 | 21,630 |
| 変換の時間 | 283 ms | 241 ms |
| 読み込み（ランタイムコンパイラ。挿入だけで 412 ms） | 749 ms | 709 ms |
| 数値のループ。インタプリタ / ランタイムコンパイラ | 1.11 倍 / 1.57 倍 | 1.11 倍 / 1.59 倍 |
| `table.sort`。インタプリタ / ランタイムコンパイラ | 1.48 倍 / 1.54 倍 | 1.49 倍 / 1.55 倍 |
| 文字列。インタプリタ / ランタイムコンパイラ | 1.30 倍 / 2.18 倍 | 1.29 倍 / 2.11 倍 |
| R（#389。燃料 1 あたりの CPU 時間の比。本番の重み 2 倍） 数値のループ / `table.sort` / 文字列 | 0.76 / 0.80 / 1.34（#389 の表） | 0.80 / 0.79 / 1.36 |

- **待たない計算の速さは変わらなかった**（差は測るたびの揺れの幅。同じ出力どうしで数 %）。燃料が残っているときの確かめは、前も「条件の出し入れと `if` 1 つ」で、`if` の中は通らない。畳んで減ったのは、燃料が切れたときだけ通るコードと、ローカルの出し入れ 1 組だけで、待たない道の命令はほとんど変わらない。R も #389 の値と同じ幅で、重み（#251）を見直す理由にはならない
- 効いたのは大きさと退避の量: 包みのラン・退避するローカル・コードが減った。退避するローカルの減りは、燃料切れの巻き戻し（ふつう tick ごとに 1 回）で積む値と、待っている台の `Process.asyncStack`（メモリと保存の量）に比例して効く（台数に比例する費用）。コードが小さいと、パース・検証・コンパイル（読み込み）も軽くなる
- 入れた理由: TPS（待たない計算の速さ）は同じで、状態保存（退避する値）と読み込みが軽くなる。出力の正しさの取り決め（積む値の並び、燃料の課金、#447 の不変条件）は変えない
- **残り**: 待たない道に効くランのまとめ方は、この形では見つからなかった。待ち点（呼び出し）はランの中に入れられない（巻き直しはランを飛ばすので、中の呼び出しに着けない）ので、残る包みは呼び出しと待ち点の構造の前後のもの。構造をまたいでランを動かす（引数のない `block` の中へ移す）ことや、状態をローカルに写すことは、分岐の深さと catch 先での写しの扱いが要るので、この PR には入れなかった。ランタイムコンパイラで文字列の処理だけ 2.1〜2.3 倍遅い理由（#389 の見込みは小さな関数の JVM のインライン化）は、まだ確かめていない。これらは新しい Issue #1091 で続ける（#338 のチェックリストにも足した）
- 出力が変わるので `Instrumentation.VERSION` を 6 → 7 にした（保存データは一度だけ `MODULE_MISMATCH` の冷えた起動になる。保存形式は変えない）

### 待ち点ごとに退避する集合を分けるか: 分けない（出力は変えない。`Instrumentation.VERSION` はそのまま）

#922 は、退避する集合を関数ごとに 1 つ（どれかの待ち点の直後で生きているものの和）にし、待ち点ごとに分けるかは測ってから決めることにした。分けるなら、巻き戻しの出口と巻き直しの入口を k の `br_table` で分け、異なる集合ごとに積む並びと取り出す並びを作る（同じ集合の待ち点は 1 つにまとめる）。測ってから決めたので、出力を変える試作は本番のコードに入れていない。

**測り方**: テスト用の数え口 `PerSiteLiveness`（`Asyncify.transform` の `perSite`。出力は変えない）が、待ち点（書き出した止まりうる呼び出しと、畳んだ燃料の確かめ）ごとに、巻き直しで要るローカルを数える。要るものは、元のローカルのうちその待ち点の直後で生きているもの（今の生存解析の、命令ごとの値）と、一時ローカルのうちその待ち点の巻き直しで読むもの（直前でスタックを移した `keep`、やり直す呼び出しの引数、囲む待ち点の構造すべての引数と、その構造の直前の `keep`）の和。今の関数ごとの和を超えないこと、数え口を渡しても出力が同じこと、書き出した待ち点の命令と生存解析の待ち点の命令が同じ集合であること（食い違うと数え口が断る）を、`AsyncifyPerSiteTest`（ふつうの `:core:test` で回る軽い検査）で確かめた。値を出す測定は `AsyncifyPerSiteBenchmarkTest`（`-Pkibi.asyncifyBenchmark=true` のときだけ。lua.wasm を何度も変換してコンパイルし、同梱の OS の全モジュールを変換するので重い）。JVM のメソッドの大きさは、Endive の公開の口（`MachineFactoryCompiler` のキャッシュの口に渡るクラスファイル）の `Code` 属性から、メソッド名 `func_<関数の番号>` で読んだ（クラス全体の最大のメソッドではなく、数え口が持つ変換後の関数の番号で選んだ関数のもの）。

| 本番の形（段1） | lua.wasm | 同梱の標準 OS（47 モジュール） |
| --- | ---: | ---: |
| 変換した関数 / 待ち点（うち燃料切れ） | 745 / 5,403（1,333） | 1,306 / 9,022（2,690） |
| 待ち点あたりの積む値（関数ごとの和 → 分けたとき） | 8.8 → 4.0（-55%） | 10.0 → 4.2（-58%） |
| 同じく、燃料切れの待ち点 | 9.0 → 5.0（-45%） | 10.4 → 5.4（-48%） |
| 異なる集合の数 | 3,230 | 5,525 |
| 積むコード・取り出すコードの値の数（関数ごとの和の大きさ → 異なる集合ごとの大きさの和） | 3,531 → 13,383（+279%） | 6,861 → 24,917（+263%） |

元の命令の数が最大の関数（lua.wasm では `luaV_execute`。名前の節がないので命令の数で選ぶ。元の命令 15,761）:

| `luaV_execute` | 関数ごとの和（今） | 分けたとき（見積もり） |
| --- | ---: | ---: |
| 待ち点（うち燃料切れ） | 151（11） | 151（11） |
| 待ち点あたりの積む値 | 19 | 平均 7.2、中央 7、最大 15（燃料切れの待ち点は平均 7.9） |
| 積むコード・取り出すコードの値の数 | 19 | 254（異なる集合 30） |
| 生成した JVM のメソッドの大きさ（上限 65,535 バイト。挿入だけで 34,708） | 50,649 バイト（77%） | 約 56,000 バイト（85%）。`br_table` 2 つの分を除く |

JVM の見積もりは、すべてを退避する形（`AsyncifyDebug.SAVE_ALL`。`luaV_execute` で 29 個、50,878 バイト）との差から出した、値 1 つあたり 22.9 バイト（積む側と取り出す側の両方）に、増える値の数（254 - 19）を掛けたもの。

**決めたこと: 分けない。** AGENTS.md の優先順（TPS → 状態保存 → 実装の単純さ → 速度）で比べた。

- **TPS**: 分けて減るのは、巻き戻しと巻き直しで `kibi.async_push`・`async_pop` を呼ぶ回数だけ。燃料切れの巻き戻しは、忙しい台でふつう tick ごとに 1 回で、積む値は lua.wasm で最大でも 331（上の「ランをまとめる」の表）。ホストの呼び出し 1 回を 100 ns と多めに見積もっても（測っていない）、1 台・1 tick で 70 µs 未満。tier の 1 tick の燃料（`cpuFuelPerTick` 4,000,000）で動かす計算（燃料 1 を 1 ns 前後とみて数 ms）の 1〜2% にあたり、分けて減るのはその半分。半分にしても、台数をかけた負荷はほとんど変わらない。待たない計算の速さは、巻き戻しのコードを通らないので変わらない（関数が大きくなる分、悪くなる向きはある）。一方で、`luaV_execute` の JVM のメソッドの余裕が約 14,900 バイトから約 9,500 バイトに減る（`br_table` の分を除いても 36% 減）。上限を超えると、例外処理を使う lua.wasm はモジュール全体がインタプリタで動き（#37・#341）、ランタイムコンパイラの約 10 倍遅くなる。#1091 のランのまとめ方や、今後の変換・挿入の変更で、この余裕を使う見込みがある。得るものが小さく、失うと TPS に直に効くので、分けない側が勝つ
- **状態保存**: 待っている台の `Process.asyncStack` は、積む値の数に比例する（1 値 8 バイト）。最大の 331 値でも 2.6 KiB で、半分になっても 1 台あたり 1 KiB 強。入力待ち（`fd_read`・`poll_oneoff`）で止まる台の積む値も同じ程度で、1,000 台で 1 MiB 余り。差は小さい
- **実装の単純さ**: 分けると、k ごとの並びの対（i64 の並びと参照の並びの両方。#1059）、k ごとの POISON_UNSAVED のごみの入れ方、段1 の参照の断り方（どの集合で判定するか）、関数の大きさに入力だけで決まる上限を置いてそこで今の和に戻す道（`LIVENESS_LIMIT_WORDS` と同じ考え方）が要り、#447 の不変条件を確かめる形も増える。今の形のほうがはっきり単純
- **速度**: 待たない計算は変わらない。巻き戻しと巻き直しが少し速くなるだけ

数値のローカルを分けないので、#1092（待ち点ごとに死んでいる参照のローカルを退避しない）は、Issue の案どおり、退避の並びを変えずに巻き戻しの出口で参照だけを null にする形で進める。数え口が使う、待ち点の命令ごとの生存の値（`liveAcrossWaitPoints` の `liveAt`）は、そのときの解析の土台に使える（#1092 で済み。下の「追記（#1092）」）。

前提が変わったら測り直す: `luaV_execute` の JVM のメソッドの余裕が大きく増えた（Endive が大きな関数を分けてコンパイルするようになったなど）、巻き戻しの回数が tick あたり 1 回より大きく増えた、待っている台の `asyncStack` が保存の量の大きな部分を占めるようになった、のどれか。数え口 `AsyncifyPerSiteBenchmarkTest`（`./gradlew :core:test --tests '*AsyncifyPerSiteBenchmarkTest' -Pkibi.asyncifyBenchmark=true`）が、表の値をそのまま出す。

### #338 の前と今（まとめ）

3 つの改善（#922 生きているローカルだけを退避、#1026 間接呼び出しを参照で絞る、#1089 燃料の確かめを畳む）を、テスト用の切り替え（`AsyncifyDebug.SAVE_ALL`・`typeOnlyIndirect`・`FuelSites.withoutChecks()`）ですべて戻した形と、本番の形を、同じ実行で並べた（`AsyncifyBenchmarkTest`。`-Pkibi.asyncifyBenchmark=true`）。環境: Windows 10 / x86_64、Java 17（Gradle のテスト。Java 21 は #251 で測る）、5 回の中央値。ほかの worktree のビルドと CPU を分け合っていたので、時間は同じ実行の中の比で読む。括弧は「挿入だけ」（変換しない）との比。燃料の重み（#389）は、どちらにも本番と同じものをかけている。

| lua.wasm | #338 の前 | 今（本番） |
| --- | ---: | ---: |
| 変換した関数 / 全体 | 745 / 1,064 | 745 / 1,064 |
| 止まりうる呼び出し（うち燃料切れ） | 5,403（1,333） | 5,403（1,333。すべて畳んだ） |
| `if (state == NORMAL)` の包み（ラン） | 14,517 | 11,851（-18%） |
| 退避するローカル（変換した関数の和） | 8,132 | 3,531（-57%） |
| 関数あたりの最大 | 50 | 42 |
| コード（変換前 526,074 バイト） | 933,553 バイト | 858,751 バイト（-8.0%） |
| いちばん大きい関数（`luaV_execute`）の命令の数（挿入だけで 15,761） | 21,827 | 21,630 |
| 変換の時間 | 218 ms | 300 ms |
| 読み込み。インタプリタ（挿入だけで 137 ms） | 300 ms | 272 ms |
| 同じく、ランタイムコンパイラ（挿入だけで 384 ms） | 799 ms | 680 ms |
| 数値のループ（100 万回）。インタプリタ / ランタイムコンパイラ | 1.10 倍 / 1.58 倍 | 1.10 倍 / 1.59 倍 |
| `table.sort`（20 万要素）。インタプリタ / ランタイムコンパイラ | 1.43 倍 / 1.52 倍 | 1.44 倍 / 1.55 倍 |
| 文字列（3 万回）。インタプリタ / ランタイムコンパイラ | 1.27 倍 / 2.28 倍 | 1.22 倍 / 2.27 倍 |

- **効いたのは、大きさと退避の量。** 退避するローカルは半分以下、コードは 8% 小さく、読み込みも 1 割前後軽くなった。巻き戻しで積む値の最大は、#922 で 509 → 362、#1089 で 372 → 331（それぞれの表。燃料の重みが違うので、そのまま続けては比べない）。巻き戻しの費用（`FuelCosts.ASYNC_VALUE`）と待っている台の `asyncStack`（メモリと保存の量）は、これに比例して減る
- **変換の時間だけは増えた（218 → 300 ms、+38%）。** 理由は、改善が足した解析の分。「#338 の前」の形は、生存解析（`liveAcrossWaitPoints`。`SAVE_ALL` は呼ばない）と、`call_indirect` を参照で絞る解析（`typeOnlyIndirect` は呼ばない）を通らない。本番はどちらも通る（関数の大きさに応じた不動点の計算）。表の「読み込み」は、変換した後のバイト列を `runtime.load` した時間で、変換の時間を含まない。読み込みが減ったのは、変換の出力が小さくなった分（パース・検証・コンパイル）。変換の費用は、読み込みと同じく内容のハッシュで 1 つのプログラムにつき 1 回で（#37）、台数には比例しない。2 つの解析のどちらにどれだけかかっているかの内訳は測っていない（温めの違いではない: どちらの形も 3 回温めてから、同じ実行の中で測った）。
- **待たない計算の速さは、ほとんど変わらなかった。** インタプリタで 1.1〜1.4 倍、ランタイムコンパイラで 1.5〜2.3 倍のまま（差は測るたびの揺れの幅）。待たない道で払っているのは、退避ではなく、ランと呼び出しを包む `if (state == NORMAL)` と、待ち点の前後でスタックを一時ローカルに移すコード。これを減らすまとめ方と、ランタイムコンパイラで文字列の処理だけ遅い理由は、#1091（`scope: future`）で続ける
- #338 の Issue のときの表（変換の時間 134 ms・インタプリタで 1.34〜1.43 倍）は、#341（挿入と変換の順）・#389（燃料の重み）の前のもので、ここの「#338 の前」とは形が違う

## #389: 変換が足すコードの見込み（`Instrumentation.VERSION` 2 → 3）

変換したモジュールは、同じ燃料でも CPU 時間が長い（燃料 1 あたりの CPU 時間が、挿入だけのものの 1.5〜2.3 倍。下の表）。燃料で tick あたりの CPU を抑える前提が、変換したプロセスでだけ緩んでいた。#339 で、足したコードを実行時に数える形は、かえって遅くなるので退けた（上の「燃料切れの待ち点化」）。#389 では、実行時の命令を増やさずに、読み込み時に決まる課金の定数だけで見込む。

### 決めたこと

- **止まりうる関数（変換した関数）のセグメントの課金を 2 倍にする**（`FuelCosts.ASYNCIFY_NUMERATOR` / `ASYNCIFY_DENOMINATOR` = 2 / 1。仮の値で、確定は #251）。`fuel -= n` の `n` を `ceil(n × 2 / 1)` にするだけで、命令は増えない。葉の関数（止まりうる関数でない関数。番号の付け替えだけで写す）と、止まりうる関数のないモジュール（#384）の課金は変えない
- 段1・段2 のどちらにも、コンポーネントの core モジュール（燃料を共有する形。#263）にも同じくかける
- **課金の見分け方**: 挿入（`FuelInjector`）が、関数ごとに、セグメントの課金の `i64.const` の位置（関数の本体の先頭からのバイトの位置）を `FuelInjector.Result.sites`（`FuelSites`）として返し、変換に渡す（`Asyncify.transform`・`Asyncify.prepare` の `fuelSites`）。変換は、止まりうる関数の本体を写すとき、その位置の `i64.const` だけを差し替える。命令の形を真似て探さない（長さに比例する分の `i64.const shift` や、確かめの `i64.const 0` と取り違えないため。挿入の形が変わっても黙って壊れない）。位置が `i64.const` でなかったり、関数の数と合わなかったり、写さなかった課金があったりしたら、内部の誤りとして、ほかの変換の誤りと同じく変換できない（`AsyncifyUnsupported`「変換できない: ...」）として断る（黙って課金を壊さない）。p1 は段1 → 段2 と試して「待機点に変換できない」で読み込みを断り、コンポーネントは待機点に変換せずに動き（`BLOCKING`。理由はログ）、`exec` の道は読み込みを断る。定数は sleb で長さが変わるので、本体（`$body`）を出し終えてから、記録した位置で差し替えて写す（2 回は変換しない）
- `fuelSites` を渡さなければ、今までと同じ出力（テストの多くはこの形で変換だけを試す）
- 課金は今までどおり `if (state == NORMAL)` のランの中にあるので、巻き直しの間は引かない。燃料切れで何度巻き戻しても、使う燃料は切れないときと同じ（`AsyncifyFuelEstimateTest`）
- 燃料の数はバイト列だけで決まる（整数の計算だけ。JIT・時間・ランタイムで変えない。ADR 0028）。出力が変わるので `Instrumentation.VERSION` を 2 → 3 にした（保存データは `MODULE_MISMATCH` の冷えた起動になる。ADR 0082・0088 の手順どおりで、保存形式は変えない）

### 比べた方式

どちらも実行時の命令は増えない。

- **A: 一律の倍率**（入れた形）: 止まりうる関数のセグメントの課金を k 倍にする
- **B: 足した命令の数 × w**: セグメントごとに、NORMAL の道で毎回通る足した命令（入口の確かめ、`$unwind`・`$body`、ランと呼び出しの包み、一時ローカルへの出し入れ）を数え、w 倍して課金に足す。足した命令は、その後に写す元の命令のセグメントに入れ、燃料の確かめの `if` の中（燃料切れのときだけ通る）と、巻き戻し・巻き直しのときだけ通るコードは除く

B は、足した命令の数が遅さに比例しなかった。数値のループは数えた分が元の 13%（w = 1）なのに 1.5 倍遅く、`table.sort` は 71% なのに 1.5 倍で、ひとつの w ではそろわない（数値のループに合わせると `table.sort` を大きく数えすぎ、`table.sort` に合わせると数値のループが 1.4 倍のまま）。遅さは、足した命令そのものより、関数が大きく複雑になって JVM のコンパイル（インライン化など）が効きにくくなる分が大きいと見られる。それは命令の数からは静的に決まらない。A は「変換した関数かどうか」で効くので、こちらのほうが合った。単純さでも A がよい。

倍率は、TPS（燃料 1 あたりの CPU 時間の比 R の最大を小さくする）を優先して 2 にした。数値のループと `table.sort` は 1.5 倍でほぼそろうが、文字列の処理が 1.74 倍のまま残る。2 倍で文字列は 1.34 倍、数値のループと `table.sort` は 0.76〜0.80（その分、数えすぎ）。2.5 倍にすると文字列は 1.09 倍になるが、数値のループは 0.62 で、仕事が 4 割近く減るので取らなかった。文字列の処理だけが残る理由は確かめていない（見込み: メモリの確保などの小さな関数が、関数ポインターの型の一致で止まりうる関数になって変換され、JVM のインライン化が効かなくなる）。変換の形を軽くする #338 の残りの項目で小さくなるかを、そこで測る。

### 測ったこと（#389）

`AsyncifyFuelBenchmarkTest`（`-Pkibi.asyncifyFuelBenchmark=true`）。環境: Windows 10 / x86_64、Java 17（Gradle のテスト）、ランタイムコンパイラ（本番と同じ `EndiveRuntime()`）。lua.wasm。温めてから 5 回の、スレッドの CPU 時間の中央値。R = 燃料 1 あたりの CPU 時間の、挿入だけ（変換しない）との比。

| lua.wasm（段1） | 燃料（挿入だけとの比） 数値のループ / `table.sort` / 文字列 | R 数値のループ | R `table.sort` | R 文字列 |
| --- | --- | ---: | ---: | ---: |
| 挿入だけ（基準。2.31 / 0.71 / 1.59 ns） | 1.00 / 1.00 / 1.00 | 1.00 | 1.00 | 1.00 |
| 見込まない（#389 の前） | 1.00 / 1.00 / 1.01 | 1.54 | 1.49 | 2.30 |
| B w = 1/3 | 1.05 / 1.25 / 1.15 | 1.47 | 1.31 | 1.97 |
| B w = 2/3 | 1.09 / 1.48 / 1.29 | 1.41 | 1.04 | 1.79 |
| B w = 1 | 1.13 / 1.71 / 1.42 | 1.37 | 0.91 | 1.63 |
| A ×1.5 | 1.51 / 1.48 / 1.35 | 1.01 | 1.01 | 1.74 |
| A ×1.75 | 1.76 / 1.71 / 1.52 | 0.88 | 0.88 | 1.49 |
| **A ×2（入れた形）** | 2.00 / 1.91 / 1.67 | **0.76** | **0.80** | **1.34** |
| A ×2.5 | 2.51 / 2.38 / 2.03 | 0.62 | 0.64 | 1.09 |
| 段2 + A ×2 | 2.00 / 1.91 / 1.68 | 0.78 | 0.79 | 1.21 |

（B の行は、試しに作った B の実装で測った。入れたのは A だけ）

- 待たない計算の CPU 時間は変わらない（数値のループ 2,125〜2,203 ms、`table.sort` 1,578〜1,687 ms、文字列 1,000〜1,062 ms で、見込まないときと同じ幅）。実行時の命令が増えていないことの確かめ
- 変換の時間（221〜283 ms）とモジュールの大きさ（944,603 → 944,870 バイト。定数の sleb が伸びた分の +267 バイト）は、ほとんど変わらない。読み込みは内容のハッシュで共有する（#37）ので、台数に比例する費用はない
- Java 21（1.21.1 の本番）では測っていない。JVM のコンパイルの効き方で R が変わりうるので、#251 で値を確定するときに測り直す
- 影響: 変換したプログラム（Lua・シェルなど、ほぼすべての p1・p2）は、同じ `fuelPerTick` でする仕事が、止まりうる関数で使う燃料の分だけ減る（上の表で燃料が 1.7〜2.0 倍）。TPS を守るための意図した変化。CPU のティアの `fuelPerTick` と、止まりうる関数の確かめる点の間の行き過ぎ（2 倍になる）は、#251 で見直す

## 追記（#923）: 止まりうる `call_ref` は断る

止まりうる関数の中の `call_ref` の変換が、検証に通らない出力になっていた（`ref.func` の型を funcref として追い、待ち点の直前に参照を funcref の一時ローカルに移してから `call_ref` に渡す。`call_ref` は型付きの参照を要る）。

- **止まりうる `call_ref`（待ち点になるもの。外の型（#757）に当たるものも）は、変換で `AsyncifyUnsupported` で断る。** 到達できないところのものも、デバッグの切り替え（`AsyncifyDebug`）・引数やローカルの数にかかわらず断る。呼ばれる経路（構造の再帰、保存するローカルの解析、変換の本体）ごとに断るかどうかがばらつくので、変換の最初に命令を全部見て断る（`rejectSuspendingCallRef`）。`isSuspendCall` は `call_ref` を待ち点にしない。 理由は「止まりうる call_ref（関数の参照の提案）には対応していない」。p1 の `exec` は `NOEXEC`、コンポーネントの `exec` も `NOEXEC`（直接読み込んだものは `BLOCKING`）で、`Program.unsuspendableReason` に理由が出る。
  - 一時ローカルの型を `(ref null $t)` にすれば検証には通るが、動かない。`call_ref` を巻き直しでやり直すには参照を退避する必要があり（呼び出しの引数。`needsArgsOnRewind`）、参照は null しか退避できない（上の「1つの関数が巻き戻しで積む値の並び」）。`call_ref` の参照は待ちに着いた時点で必ず null でないので、初めて巻き戻した時点で必ず trap する。
  - 参照を保存する（表とグローバルを足して `table.set`・`table.get` で退避する、`kibi.async_push_ref` のような import を足す）案は、型ごとの表、退避の後の掃除、ほかのインスタンスの関数の参照の保存（`captureState` が断る）、積む値の並びの変更を伴う。保存との相性と単純さで劣るので採らない。ADR 0316 の「GC・型付きの参照型は断る」とも合う。
  - 同梱の OS・lua.wasm は `call_ref` を使わない。`call_ref` を出すツールチェーン（WasmGC を使うもの）は、型付きの参照型も使うので、今も #384 の理由で断られる。
- **止まりうる型でない `call_ref` でも、待ち点をまたいで持った関数の参照を渡すもの（`ref.func` → 待ち点 → `call_ref`）は断る。** 同じ原因で、検証に通らない出力になるため。型の追跡で、`ref.func` の値に内部の印（`REF_FUNC`）を付け、一時ローカルに移すと funcref になる（宣言する型は今までと同じ funcref）。`call_ref`・`return_call_ref` が funcref の値を取り出したら、待ち点をまたいだ参照なので断る（正しいモジュールでは、ほかに funcref は届かない。`return_call_ref` は止まりうる型でも `call_ref` と違い変換の最初では断らない（止まりうる関数への末尾呼び出しとして、`isSuspendCall` が断る）ので、参照の型の検査だけを足した）。型付きの `select` は、入力に funcref があって結果の型が funcref でない（型の番号の `(ref null $t)` など）ときに断る（結果が `(ref null $t)` になるので、後ろの `call_ref` の検査では funcref が見つからない）。待ち点をまたがない `call_ref` と、待ち点をまたいだ参照を `call_ref`・`return_call_ref`・そうした `select` 以外（`table.set` など）に渡す形は、今までどおり変換する。
- **`Instrumentation.VERSION` は上げない。** 出力が変わる（断るように変わる）のは、今まで検証に通らなかった形と、止まりうる型の `call_ref` が到達できないところにだけある形（今までは到達できないコードとしてそのまま写していた。実際のツールチェーンが出す見込みは低い）。それ以外の、今変換できる入力の出力は、1 バイトも変わらない（#891 の前例と同じ）。
  - 保存データは元のバイト列を持ち、復元のときに挿入・変換をやり直す（`MachineRestore.startLoad` → `Program.loadExecutable`）ので、今までの出力が保存データに残ることはない。断るようになった形（止まりうる型の `call_ref` が到達できないところにだけある関数）のモジュールは、復元でやり直した変換が `AsyncifyUnsupported` → `WasmLoadException` になり、そのモジュールを使うプロセスがいる台は `MODULE_MISMATCH` の冷えた起動になる。版を上げると、変わらない全モジュールが冷えた起動になるので、この形の入力だけが冷えた起動に落ちるほうを取る。
  - 燃料の段1（`Instrumentation.applyDetailed` の燃料切れも待ち点にする変換）では、`loop` の先頭の燃料の確かめも待ち点になるので、`ref.func` → 止まらない `loop` → `call_ref` の形は、待ち点をまたいだ参照として段1だけ断られ、段2（入力待ちだけの待ち点）で読み込む（`fuelYield` が false、`fuelYieldRejection` に理由）。この PR の前は、段1が検証に通らない出力を例外なしで返し、読み込み自体が `WasmLoadException` で落ちていた。
- 断るのは変換（`FunctionRewriter`）の中だけ。解析（`Prepared.analyze`）は断らない（コンポーネントの不動点の回し方を変えない）。止まりうる関数がないモジュールは断らない（#384）。
- Issue のやること 2・3（`call_ref` の待ち点を巻き戻して巻き直すテスト）は、断る方針にしたので「断ることのテスト」に置き換えた（`AsyncifyLivenessTest` の call_ref のテスト: Issue の例、`Program.loadMetered` の経路、外の型、待ち点をまたいだ参照（`call_ref`・`return_call_ref`）、到達できない `call_ref`、型付きの `select`、またがない `call_ref` の巻き戻し・巻き直し（`Program.loadMetered` の段1で燃料切れの巻き戻しも）、燃料の確かめを入れた `loop` をまたぐ形が段1だけ断られて段2で動くこと、`table.set` に渡す形）。

## 追記（#1059）: 止まりうる関数の GC の命令と、参照の退避

上の #891 の追記の「止まりうる関数の本体の GC の命令」「`ref.null` の型の番号」「型付きの `select`」の断り、#851 の追記の「型付きの参照型のグローバルを持つモジュールは … 断る（#384 の `untypedReason`）」、#923 の追記の「`kibi.async_push_ref` のような import を足す案は採らない」は、#1059 で次のように変わった（各追記の本文はそのまま残す）。Kotlin/Wasm・dart2wasm の出力（止まりうる関数の中で `struct.new` を使い、型付きの参照を待ち点をまたいで持つ）を `exec` で動かすため。

- **型の追跡（`effect`）は、値の型を正確に持つ。** 数値型と null を許す抽象ヒープ型は今までどおり 1 バイトの番号、null を許さない抽象ヒープ型（`(ref struct)` など）は `0x1000 | バイト`、型の番号つきの参照型（`(ref null $s)`・`(ref $s)`）は `0x10000 + 番号 × 2 + null を許すか` で表す。#937 などの照合に使う粗い鍵（`coarse`）は、0x1000 以上を `BOT` にして今までと同じにする。GC の命令（0xFB00〜0xFB1E のすべて。`struct.*`・`array.*`・`ref.test`・`ref.cast`・`br_on_cast*`・`any.convert_extern`・`extern.convert_any`・`ref.i31`・`i31.get_*`）、`ref.as_non_null`・`br_on_null`・`br_on_non_null`、`call_ref` を追う（`gcEffect`）。`untypedReason` はなくした（関数の型・グローバル・テーブル・タグの型付きの参照型も、正確な型で追う）。
- **一時ローカル・退避するローカルは、null を許す型で宣言する。** null を許さない参照型は、巻き直しの入口で（まだ戻していない）ローカルが既定値を持てないため。元の関数が null を許さないローカルを持つときは、ローカルの宣言を null を許す型で書き直し、元のコードの `local.get`・`local.tee` の後に `ref.as_non_null`（0xD4）を足す（元のコードは検証で初期化を確かめているので、トラップしない）。待ち点の呼び出しの引数・`emitRun` の前置き・最後の並びの値で null を許さない値を一時ローカルから戻すときも同じ。null を許さない参照型の引数・結果を持つブロック型（待ち点を含むもの）は、null を許す型で書き直す。
- **null を許さない参照型を返す止まりうる関数**: 直接の `call` だけで呼ばれるなら、結果の型を null を許す型に書き換えた関数の型を新しく足し（関数のセクションを書き直す）、呼び出しの後に `ref.as_non_null` を足す。参照が取られうる（export・テーブル・`ref.func`）関数は、型を変えると呼ぶ側と食い違うので `AsyncifyUnsupported`（「結果が null を許さない参照型で、参照が取られうる …」）で断る。
- **参照の退避（`kibi.async_push_ref`・`kibi.async_pop_ref`）**: 巻き戻しで、any・extern の階層の参照（anyref・eqref・i31ref・structref・arrayref・externref・none・noextern と、型の番号つきの struct・array の型）のローカルは、null なら i64 の並びに 0 だけを積み、null でなければ i64 の並びに 1 を積んで、参照を `kibi.async_push_ref`（`(anyref) -> ()`。externref は `any.convert_extern` で包む）に渡す。巻き直しでは 1 なら `kibi.async_pop_ref`（`() -> (anyref)`）で取り出し、`ref.cast`（externref は `extern.convert_any` の後）で元の型に戻す（変換したコードは型を検証で確かめないので、いつも戻す）。funcref・exnref は今までどおり null だけ（null でなければ巻き戻しで `unreachable`）。関数の参照の退避は、保存（`captureState` はほかのインスタンスの関数の参照を写せない）と `call_ref` の型の扱いがからむので、#923 の判断を変えない（関数の参照は #1090 で退避するようにした。下の「追記（#1090）」）。
  - **import は、参照を退避するローカルがあるモジュールにだけ足す**（2 回書き直す。足すと定義済みの関数の番号が 2 つずれるので、要るかどうかを 1 回目で調べ、要れば番号をずらして書き直す）。lua.wasm と標準 OS のすべてのコマンドには足さず、変換の出力が検証に通ることを `AsyncifyGcTest` で確かめる（燃料の挿入あり・なしの両方）。出力のバイト列を #1059 の前の変換と比べるテストはない。#1059 で足した出力（`br_if` などの落ちる側の積み直し、参照の一時ローカルの上書き、型を替えた関数）はどれも、null を許さない参照か参照の一時ローカルがあるときだけ出すので、参照を待ち点をまたいで持たないモジュールの出力は変わらないはずだが、それはコードの読みで、前の版と並べて比べてはいない。
  - ホストの側は、`WasmAsyncStack.pushRef`・`popRef`（`AsyncStack` の値とは別の後入れ先出しの並び。上限は値と同じく `MAX_VALUES`）。Endive の `WasmFunctionHandle.applyWithRefs` で、参照を Endive の Object のまま受け渡す。読み込みは、2 つの import が組で、型が合い、待機点に変換したモジュールにだけあることを確かめる（予約した名前なので、プログラムは自分で import できない。`WasmAsync.RESERVED_IMPORTS`）。
  - **保存**: 参照は保存できない（GC のオブジェクトは保存をまたがない。#851）ので、参照を積んだまま待つプロセスは、保存の写しの中で殺す（`WasiP1Driver.capturePayload` が `WasmStateException`。v128 の可変のグローバルと同じ扱い）。null だけを持つプロセスは、i64 の並びに印しかないので今までどおり保存でき、保存の写しから戻すと、巻き直しが印 0 を `ref.null` に戻して続きから動く（`AsyncP1Test`。参照の退避の import を持つモジュールの `instantiateForRestore` の道）。ただし、ある待ち点で生きている参照の元のローカルは、ほかの待ち点でも退避する（下の「残る制約」）。`AsyncStack.copyForSnapshot` は参照を写さない（数だけ。写しがオブジェクトを生かさない）。保存形式（i64 の並び）は変えない。
  - **GC の数え直し（ADR 0048 の「生きている量で数え直す」）**: 待ち点で退避した参照も根にする（`WasmAsyncStack.refRoots()`。i31ref は数えない）。根を足さないと、ローカルにしかないオブジェクトを捨てたものとして勘定を下げてしまう。
- **liveness と写し**: `br_on_null`・`br_on_non_null`・`br_on_cast`・`br_on_cast_fail` は、`br_if` と同じく分岐の辺として扱い（#891 では断っていた）、ラベルを付け替えて写す。
- **`Instrumentation.VERSION` を 7 → 8 にした**（main の #1089 が 6 → 7 にしたあと、この変更でさらに出力が変わる）。今まで断っていた形を変換するようになったうえ、型の追跡の直しで、待ち点をまたぐ値の一時ローカルの型が変わる形（型の番号の `ref.null`・型付きの `select` など）がある。保存済みの計測ありのプロセスは一度だけ `MODULE_MISMATCH` の冷えた起動になる（保存形式は変えない。#924・#939 と同じ手順）。
- **Kotlin/Wasm（`wasm-wasi`）の出力**: 手元で作った hello world 相当（標準入力を読む）は、変更の前は `untypedReason`（型付きの参照型）で断られ（`ModulePrescan` は通る）、変更の後は待機点型として読み込める。dart2wasm は、手元の Dart（3.1）が WASI に対応しておらず確かめていない（#1090 の追記を見よ）。

### #1059 の直し（レビュー）と、残る制約

- **ラベルの型を替えたとき、条件付きの分岐の落ちる側も合わせる。** null を許さない参照を運ぶラベル（待ち点を含む `block`・`loop`・`if`・`try_table`、止まりうる関数の本体 `$body`）は、巻き直しでダミーの null を通すために null を許す型に替える。検証では `br_if`・`br_on_*` の落ちる側にラベルの型の値が残る（`popVals(labelTypes); pushVals(labelTypes)`）ので、替えると落ちる側の値も null を許す型になり、元のコードが null を許さない型で使うと検証に通らない出力になる。今は、囲むラベルの元の型を `labelStack` に持ち、(1) 型の追跡（`effect`）は、落ちる側にラベルの型を積む（分岐に運ぶ値が部分型でも、落ちる側はラベルの型。`br_on_null`・`br_on_non_null`・`br_on_cast*` は、ラベルの型のうち運ぶ値の分）、(2) 出力（`emitPlain`）は、`br_if`・`br_on_non_null` の後で、運ぶ値のうち null を許さないものを一時ローカルに移して `ref.as_non_null` で積み直す（一番上の 1 つだけなら移さずに `ref.as_non_null`）。`br_on_null`・`br_on_cast`・`br_on_cast_fail` は、運ぶ値の上にその命令が積む値（型を追っていない）があるので、運ぶ値に null を許さない参照があるときは `AsyncifyUnsupported` で断る（運ぶ値がない形は今までどおり変換する）。
- **待ち点をまたぐ関数の参照（`ref.func` の値）は、正確な型の一時ローカルに移す。** #923 は、`ref.func` の値を funcref の一時ローカルに移して型を失うので、使う側（`call_ref`・`return_call_ref`・結果が funcref でない型付きの `select`）を断っていた。型付きの参照型が届くようになった（#1059）ので、型付きの引数・ローカル・struct のフィールドに渡す形も同じく検証に通らなくなる。今は、型の追跡が `ref.func $f` を `(ref <$f の型>)` として積み、一時ローカルを `(ref null <$f の型>)` で宣言する（ほかの null を許さない参照と同じく、使うところで `ref.as_non_null`）。どの使い方でも検証に通るので、#923 の使う側の断りはなくした。関数の参照は今までどおり退避できない（null だけを退避し、null でなければ巻き戻しで trap する）。`ref.as_non_null` が funcref を `(ref func)` にするようにもした。
  - 一度は「移す所（`alloc`）で断る」形にしたが、待ち点をまたいで持つのではなく、止まりうる関数への直接の `call` の引数にするだけの形（`(call $h (ref.func $one))`。引数は巻き直しで読まれない）まで読み込めなくなった（入力待ちの待ち点なので段2 でも断られる）ので、やめた。
  - **止まりうる関数への直接の `call` の引数は、関数の参照でも退避しない。** 呼ばれた側が自分の生きているローカルを戻すので、巻き直しでは引数を読まない。呼ばれる側の引数が null を許さない参照（`(param (ref $ft))` など）なら、巻き直しでも null でない値を渡す必要があり、前の版は引数を退避していた（関数の参照なら必ず trap した）。今は、参照が取られない止まりうる関数は、引数の型も null を許す型に替える（結果と同じく関数の型を足して付け替える。呼ばれた側の `local.get` の後に `ref.as_non_null`）。呼ぶ側は、呼ばれる側の引数が null を許す型なら `ref.as_non_null` を足さず、その引数を退避しない。参照が取られうる関数は型を替えられないので、今までどおり引数を退避する（関数の参照なら、その待ち点で巻き戻すと trap する）。
  - **燃料切れも待ち点にする変換（段1）は、null を許さない関数の参照（と exnref）を退避するローカルがあれば断る。** 燃料切れはどこでも起きうるので、退避できない参照を持つと、巻き戻すたびに trap しうる。断れば段2（燃料切れを待ち点にしない）に落ち、入力待ちで実際に巻き戻したときだけ trap する（今までの funcref と同じ）。null を許す funcref のローカルは今までどおり（null なら退避できる）。前は、`ref.func` を持ったまま燃料の確かめを入れた `loop` をまたぐ形が、型の断り（#923）で段1 から落ちていた。
- **参照の一時ローカルは、読んだ直後に null で上書きする。** 退避するローカルは関数ごとに決まった集合（#338）で、一時ローカルは使い回すので、ある待ち点で退避した一時ローカルは、ほかの待ち点でも退避する。数値では害がなかったが、参照では、使い終わったものが残ると、後の待ち点で参照の並びに積まれ（`heldRefs > 0` で保存の写しで殺される）、#1002 の数え直しの根になり、関数の参照なら trap する。一時ローカル（構造の結果の専用ローカルは除く。退避しない）は書いてから一度だけ読むので、読んだ直後に `ref.null; local.set` で上書きする（`clearTemp`）。数値の一時ローカルは変えない。
  - **巻き直しの間にも読まれる場所の上書きは、NORMAL のときだけ。** 待ち点の構造の引数と、中身が空の最後のランの値は、包み（`if (state == NORMAL)`）の外で読まれるので、巻き直しでも上書きが走る。一時ローカルは使い回すので、止まった呼び出しより前の構造を巻き直しで通るときに上書きすると、入口で戻したばかりの後ろの待ち点の keep が null になり、再開後に null を読んでいた（レビューの指摘。`AsyncifyGcTest`）。今は `if (state == NORMAL)` の中で上書きする。
  - **巻き直しで使う呼び出しの引数は、呼び出しの前に上書きしない。** 呼び出しの前に上書きすると、止まったときの退避は null になり、巻き直しで呼ぶ側が null を渡していた（null を許さない引数の `ref.as_non_null` の trap、null を許す引数に元の参照が渡らない）。今は、巻き直しで使う引数（止まりうる import・`call_indirect` の引数と、null を許さない引数を取る関数への引数）だけは、呼び出しが止まらずに戻ってから上書きする。
- **解析が大きすぎてすべてを退避する道でも、構造の引数・結果の専用ローカルは退避しない。** 生存解析が大きすぎる関数（`liveAcrossWaitPoints` が `null`。テスト用の `SAVE_ALL` も同じ道）は呼び出しの番号以外のすべてを退避していたので、上書きしない専用ローカル（`clearTemp` が除く）に残った使い終わった参照（待ち点を含む `(result (ref $ft))` のブロックの結果など）が後の待ち点で退避され、関数の参照なら trap し、struct なら保存の写しで殺され数え直しの根になっていた。専用ローカルは巻き直しで書き直してから読む（#447）ので、どの道でも退避から外す（`AsyncifyGcTest`）。本番の生存解析の道の出力は変わらない（専用ローカルはもともと `savedTemps` に入らない）。
- **残る制約: 元のローカルは、待ち点ごとに分けて退避しない。** 生存解析は「どれかの待ち点の後で読まれうる」ローカルを退避するので、待ち点 A で生きているが待ち点 B では死んでいる参照のローカルは、B で巻き戻すときも退避する（保存の写しで殺される・数え直しの根になる・関数の参照なら trap する）。#1092 で追う。
  - 追記（#1092）: 参照のローカルは、巻き戻しの出口で、止まった待ち点の後で死んでいるものを null にしてから積むようにした（下の「追記（#1092）」）。退避の並びの形は変えない。残るのは、そこに書いた場合だけ。
- **残る制約: 止まりうる `call_ref`。**（#1090 で変換するようにした。下の「追記（#1090）」。この項は #1059 の時点のまま残す）#923 の断りは変わらない。参照が取られうる止まりうる関数（`ref.func` をグローバルの初期値・要素に持つ、vtable に入るものなど）の型と粗い鍵が合う `call_ref` を持つ関数が 1 つでもあれば、モジュール全体を断る（`rejectSuspendingCallRef`）。`fd_write` などは止まりうる import なので、`println` を呼ぶ open・interface のメソッドやインラインでないラムダを `call_ref` で仮想呼び出しする Kotlin/Wasm のプログラムは、この変更の後も読み込めない見込み（Kotlin の実物では確かめていない。`call_ref` の型が止まりうる関数の型と合う WAT で同じ断りが出ることは確かめた）。手元で確かめた hello world 相当（標準入力を読む）の wasm はテストの素材として残っていないので、変換できなくなっても検知できない。dart2wasm は未確認。これらは別の Issue で追う（止まりうる `call_ref` の変換、Kotlin/Wasm・dart2wasm の実物の確認とテストの素材の追加）。

## 追記（#1090）: 止まりうる `call_ref` と、関数の参照の退避

#923 の断り（止まりうる `call_ref` は変換しない）と、#1059 の「関数の参照は null だけを退避する」を、#1090 で次のように変えた（#923・#1059 の追記の本文はそのまま残す）。Kotlin/Wasm の open・interface のメソッドやインラインでないラムダは `call_ref` で呼ばれ、中で `fd_read`・`fd_write` を呼ぶので、止まりうる `call_ref` を変換しないと、実物の多くを待機点型で読み込めない（下の「測ったこと」。この PR の前は 2 つの実物とも断られていた）。

### 決めたこと

- **止まりうる `call_ref` を待ち点にする。** 止まりうるかの判定は `call_indirect` と同じ（#937 の型の照合と、#338 の「参照が取られうる関数で絞る」。`indirectMaySuspend`）。巻き直しでは `call_ref` をやり直すので、引数と参照（最後の引数）を退避する（`needsArgsOnRewind`。参照の一時ローカルは `(ref null <型>)`）。`rejectSuspendingCallRef` はなくした。止まりうる関数への `return_call_ref` は、ほかの末尾呼び出しと同じく今までどおり断る。
- **関数の参照は、i64 の並びに「インスタンスの中の関数の番号 + 1」（null は 0）で退避する。** 隠した import `kibi.async_push_func`（`(funcref) -> ()`）と `kibi.async_pop_func`（`() -> (funcref)`）を足し、巻き戻しで funcref の階層の参照（funcref・nofunc と、型の番号つきの関数の型）のローカルを `async_push_func` に渡す。ホスト（`EndiveRuntime.funcStackFunction`）は、Endive 1.2.0 の funcref の表し方（同じインスタンスの関数の番号の int。null は -1）のまま受け取り、番号 + 1 を i64 の並び（`WasmAsyncStack.push`）に積む。巻き直しでは `async_pop_func` が i64 を取り出し、関数の数（import を含む）の範囲を確かめて（外れたら `HostThrowable` で実行を止める。保存データを書き換えられたとき）、番号を funcref に戻す。元の型が funcref でなければ、`ref.cast null`（0xFB 0x17）で元の型に戻す（#1059 の参照の退避と同じく、変換したコードの型を検証で確かめないので、いつも戻す）。
  - **import は、関数の参照を退避するローカルがあるモジュールにだけ足す**（#1059 の参照の import と同じく、1 回目で要るかを調べ、要れば番号をずらして書き直す。両方要れば、参照の 2 つの後ろに関数の参照の 2 つ）。lua.wasm と標準 OS のすべてのコマンドには足さない（`AsyncifyGcTest`）。
  - 読み込み（`EndiveRuntime`）は、2 つの import が組で、型が funcref で、待機点に変換したモジュールにだけあることを確かめる（予約した名前。`WasmAsync.RESERVED_IMPORTS`）。`imports` には出さない。
  - **保存**: 関数の参照は i64 の並びの値になるので、参照の並び（`heldRefs`）に積まず、GC の根にもならない。GC のオブジェクトを待ち点をまたいで持たないモジュールは、関数の参照を持ったまま待っていても、今までどおり保存の写しに残り、戻すと続きから動く（`AsyncP1Test`）。保存の形（i64 の並び）は変えない。並びの値の意味が 1 つ増えるだけ（AGENTS.md の「既に決まった形の中の小さな追加」に当たるので、人には聞かずにここに書く）。番号はモジュールのバイト列（`Instrumentation.VERSION` と元のバイト列で決まる変換の出力）に対するものなので、復元で同じ出力を作れないとき（版が変わったとき）は今までどおり `MODULE_MISMATCH` の冷えた起動になり、ずれた番号を使うことはない。
  - 関数の参照はほかのインスタンスの関数を指しうる（テーブルの import・関数を返す import）が、Endive 1.2.0 は funcref を自分のインスタンスの番号で表し、import した表からの `table.get` や import した funcref のグローバルの `global.get` で運ぶ参照は、渡した側のインスタンスでの番号のまま運ぶ（ADR 0263 の「追記（#706）」と `EndiveRuntime.foreignFuncRefInitializer` の KDoc。#932）。**そうした参照を待ち点をまたいで持つと、退避する番号は自分のインスタンスの番号として扱われる。** 番号が自分の関数の数以上なら `async_push_func` の確かめが `IllegalStateException` を投げ、プロセスは trap でなく internal error で終わる。範囲の中なら、別の関数の番号として保存データに残る。この PR の前も、巻き戻しで trap していた形なので悪化ではない。Endive が `call_ref` でも同じ番号で別の関数を呼ぶ形なので、待たなくても正しく動かず、#932 で追う。この道を通すテストはない（自分のインスタンスの関数の参照だけを確かめている）。
- exnref は今までどおり null だけ（null でなければ巻き戻しで trap。段 1 は、null を許さない exnref を燃料切れの待ち点をまたいで持つ関数を断る）。#1174 で exnref も退避するようにした（「追記（#1174）」）。

### 比べた方式

`call_ref` の参照（と、待ち点をまたいで持つ関数の参照）の退避の仕方。#242 の順（TPS → 保存との相性 → 単純さ → 速さ）で比べた。

| 方式 | TPS・メモリ | 保存との相性 | 単純さ | 結論 |
| --- | --- | --- | --- | --- |
| A. 関数の番号を i64 の並びに積む（隠した import 2 つ） | 待ち点ごとに import の呼び出しが 1 つ増えるだけ。参照の並びも GC の根も増えない | 並びは i64 のままで、保存できる | import 2 つと、読み込みの確かめ | **採る** |
| B. #1059 の参照の並び（`async_push_ref`）に Object として積む | 同じくらい | 参照の並びに積んだプロセスは保存の写しの中で殺す（#1059）ので、関数の参照を持つだけで保存できなくなる | funcref は any の階層の参照でなく `(anyref)` の import に渡せない。別の型の import が要る | 採らない |
| C. 番号をモジュールの中で求める（`ref.func` と比べる表を変換で作る） | 待ち点ごとに表を引く（関数の数に比例） | i64 の並びで保存できる | WASM に funcref から番号を得る命令がなく、`ref.eq` は funcref に使えない。作れない | 採れない |
| D. 隠したテーブルに退避する（`table.set`・`table.get`） | テーブルの大きさと掃除 | テーブルの中身の保存が要る（`captureState` の外） | 型ごとのテーブル、退避の後の掃除（#923 で採らなかった理由） | 採らない |
| E. 今までどおり断る | — | — | — | Kotlin/Wasm の実物を待機点型で動かせない（Issue の目的に合わない） |

### 測ったこと（#1090）

Kotlin 2.4.21 の `wasmWasi` で作った 2 組の実物（式の言語 `exprcalc-*`（#1071）と、標準入力を読んで interface の仮想呼び出しとラムダで行を変える `callref-io-*`（`poc/gc-languages/kotlin-wasm-io/`））を、`Asyncify.transform`（燃料の挿入なし）と `Program.loadMetered`（燃料の挿入 → 変換、既定の上限）にかけた。Windows 10、手元の JVM。時間は 3 回のうち最後。

| ファイル | 関数 | 書き換えた関数 | 待ち点 | コード（バイト。前 → 後） | 退避するローカル | 変更の前の `loadMetered` | 変更の後 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `exprcalc-optimized` | 352 | 3 | 13 | 48,668 → 50,284 | 27 | 待機点型（`fuelYield`） | 同じ（451 ms） |
| `exprcalc-production` | 1,113 | 6 | 16 | 90,271 → 92,115 | 30 | 待機点型 | 同じ（298 ms） |
| `callref-io-optimized` | 116 | 52 | 198 | 17,777 → 38,987 | 203 | 断る（止まりうる `call_ref`） | 待機点型（135 ms） |
| `callref-io-production` | 523 | 154 | 390 | 37,134 → 84,756 | 544 | 断る | 待機点型（145 ms） |

挿入と変換の後の見積もり（上限は `ModuleLimits` の既定）:

| ファイル | 型の解決の手間（元 → 後。上限 1 億） | コンパイルの手間（元 → 後。上限 4 億） |
| --- | --- | --- |
| `exprcalc-optimized` | 106,860 → 108,548 | 624,199 → 1,094,730 |
| `exprcalc-production` | 459,338 → 460,770 | 1,568,762 → 1,778,762 |
| `callref-io-optimized` | 39,016 → 62,748 | 164,120 → 853,059 |
| `callref-io-production` | 203,866 → 250,644 | 604,114 → 1,871,344 |

- `callref-io` は仮想呼び出しの先がすべて止まりうる（標準入力を読むか標準出力に書く）ので、書き換える関数と待ち点が多い（optimized で関数の 45%）。どれも上限の 1% に届かない。
- `exprcalc` は仮想呼び出しの先が止まらないので、書き換えはこの変更の前と同じ（止まりうる `call_ref` がないので、出力は変わらない）。
- `KotlinWasmCallRefTest` が、`callref-io` の 2 つを `exec` で動かし（燃料 1,000 万と 3,000 の 2 通り。3,000 では仮想呼び出しの中の燃料切れで何度も巻き戻す）、入力待ちの待ち点が仮想呼び出しの中にあること、専用のスレッドを使わないこと、待っている間の保存の写しの中で殺されることを確かめる（Kotlin/Wasm のモジュールは GC の参照の可変のグローバルを持つので、待ち点でも保存できない。ADR 0082。関数の参照を持ったまま保存の写しに残って戻せるのは、GC のオブジェクトを持たないモジュールで、`AsyncP1Test` が確かめる）。素材は `core/src/test/resources/kibicomputers/realwasm/kotlin-wasm/`（README に作り方と SHA-256）。

### Instrumentation.VERSION

止まりうる `call_ref` を持つモジュールと、関数の参照を待ち点をまたいで持つモジュール（今までは null でなければ trap する出力）の出力が変わるので、`Instrumentation.VERSION` を上げた（main の #1092 が 8 → 9 にしたあとなので、9 → 10）。保存済みの計測ありのプロセスは一度だけ `MODULE_MISMATCH` の冷えた起動になる（保存形式は変えない。#924・#939 と同じ手順）。

### dart2wasm

手元の Dart（3.1.0 stable）の `dart compile wasm` は JS の埋め込み向けだけで、WASI 向けに出力できない。Dart の WASI への対応を待つので、#1135 で追う。

## 追記（#1092）: 待ち点ごとに死んでいる参照の元のローカルを、巻き戻しの出口で null にする（`Instrumentation.VERSION` 8 → 9）

退避するローカルは関数ごとに 1 つの集合（#338 で「分けない」と決めた）なので、待ち点 A の後で生きているが待ち点 B の後では死んでいる参照の元のローカルも、B で巻き戻すときに参照の並びに積んでいた。積むと `heldRefs > 0` で保存の写しで殺され（`WasiP1Driver.capturePayload`）、#1002 の数え直しの根になり、関数の参照なら trap する。一時ローカルは #1059 の `clearTemp` で済んでいるので、残るのは元のローカルだけ。

- **方式: 巻き戻しの出口で、止まった待ち点の後で死んでいる参照の元のローカルを null にしてから積む。** `$unwind` の後（巻き戻しのときにしか通らない）、積むループの前に、`block $done; <集合ごとに: k がその集合の待ち点 k の範囲のどれかに入るか（(k - lo) <= (hi - lo) を符号なしで。範囲どうしは i32.or）; if; <集合のローカルに ref.null; local.set>; br $done; end>; end` を出す。同じ集合が続く待ち点 k は 1 つの範囲にまとめる。null にしたローカルは、積む側の今のコードが印 0 だけを積む。**退避の並びの形（どのローカルをどの順に積むか）は変えない**ので、保存形式・巻き直しの入口・`needsRefStack`（参照の退避の import を足すか）は変わらない。`NORMAL` の道には何も足さないので、待たない計算の速さと #389 の課金、積む値の数（`FuelCosts.ASYNC_VALUE`）も変わらない。
- **待ち点ごとの生存**: `liveAcrossWaitPoints` の最後のループ（待ち点の命令ごとの直後の生存。`try_table` の catch 先・loop の後ろ向きの辺・`br_table`・`br_on_*` を含む）で、候補のローカルだけのビット集合に詰めて、待ち点の命令ごとに持つ（`RefLiveness`）。待ち点の番号 k から命令への対応は、書き出しのときに k の順に記録する（`siteIns`。畳んだ燃料の確かめは中の燃料切れの呼び出し）。生存の値のない待ち点は null にしない（保守的）。「直後で死んでいる」から null にしてよいのは、巻き直しの道が元のローカルを読まないため（燃料の確かめが読む fuel のローカルは数値で対象外）。
- **候補**: 退避する元のローカルのうち参照型のもの。ただし、**型を替えていない（参照が取られうる）関数の、null を許さない参照の引数は除く**（ローカルの型が null を許さないので null を入れられず、巻き直しの入口も `ref.as_non_null` で戻す）。追記（#1151）: この引数も、any・extern の階層のものは候補に入れ、null にする代わりに印 0 だけを積むようにした（下の「追記（#1151）」）。参照の取られない関数の引数（#1059 で型を null を許す型に替えたもの）と、null を許さない宣言のローカル（null を許す型で宣言し直している）は null にできる。数値のローカルは変えない（lua.wasm・標準 OS の出力は 1 バイトも変わらない。`AsyncifyGcTest` で `KEEP_DEAD_REFS`（#1092 の前の形）と比べる）。候補がないか、どの待ち点でも死んでいるものがなければ、何も出さず、追加の確保もしない。
- **大きさの上限（決定的。入力だけで決まる）**: 1 つの基本ブロックに待ち点がいくつあってもよいので、`LIVENESS_LIMIT_WORDS`（頂点の数 × 組の数）では、待ち点ごとの生存の量は抑えられない。待ち点の数 × 候補の 64 個の組の数が `REF_LIVENESS_LIMIT_WORDS`（2^16。512 KiB）を超えたら、待ち点ごとの生存を持たない。null にする集合は、同じ集合の待ち点を初めに出た順にまとめ、集合の大きさの和と、範囲の数 × 2（`DEAD_REFS_RANGE_COST`。範囲の確かめ 1 つは wasm で約 10 バイト、null にする値 1 つは約 4 バイト）の和が `DEAD_REFS_LIMIT`（2^11）を超えたら出さない（出力が「待ち点の数 × 参照のローカルの数」に膨らまないように）。どちらも超えたら、その関数は #1092 の前の形（null にしない）になる。
- **`DEAD_REFS_LIMIT` は JVM のメソッドの上限から決めた（レビューで 2^16 から下げた）。** 待ち点ごとに死んでいる集合が違う関数（参照が順に死んでいく直線的な形）では、集合の和がおよそ「待ち点の数の 2 乗の半分」になり、1 つの値（`ref.null; local.set`）は wasm で約 4 バイト、これが JVM のメソッドに載る。`AsyncifyGcTest` の `manyDeadRefs`（待ち点 n 個・参照のローカル n 個）をコンパイルありで測ったところ、n = 100（和 約 5 千。変換後の wasm 約 29 KB。#1092 の前は約 9 KB）はコンパイルできたが、n = 200（和 約 2 万。約 103 KB）は JVM のメソッドの上限（64 KB）を超えて、#1092 の前はコンパイルできた関数がインタプリタに回った（n = 300・360 も同じ）。インタプリタに回る遅さは、死んでいる参照を積む今までの形より悪いので、上限は、超えた n = 200 の 1/10 ほどの 2^11 にした（出力は 1 万バイトほど）。
- **待ち点 k から集合へは `br_table` で飛ばず、範囲の確かめにした（レビューで直した）。** 初めの形は、待ち点の数だけ行き先を持つ `br_table` で集合のブロックへ飛んでいた。Endive はこれを JVM の `tableswitch`（行き先 1 つに 4 バイト）にするので、死んでいる参照が 1 つでもあれば、`DEAD_REFS_LIMIT` の内でも待ち点の数に比例して足される（待ち点は `REF_LIVENESS_LIMIT_WORDS` の分、候補が 64 個以下なら 2^16 個まで）。参照のローカル 1 つを待ち点 0 の後でだけ読む形（ほかの待ち点ではすべてで死ぬ。集合 1 つ）をコンパイルありで測ると、#1092 の前の形は待ち点 980 個までコンパイルできたのに、`br_table` の形は 925 個までで、926 から 980 個はインタプリタに回った（参照のローカル 64 個の同じ形でも 864 個と 814 個）。待ち点ごとの巻き直しのコード（1 つにおよそ 70 バイト）に比べて小さいが、上限の近くの関数を押し出す。範囲の確かめは、足す量が範囲の数と集合の大きさの和だけで待ち点の数に比例せず、`DEAD_REFS_LIMIT` で抑えられる（同じ集合が続く待ち点はまとめるので、直線的な形でも範囲は集合の数ほど）。`AsyncifyGcTest` で、足すバイト数が待ち点 100 個と 900 個で同じこと、コンパイルできる最大の待ち点の数（テストが探して決める）が #1092 の前の形から 2 個より多く減らないこと（範囲の確かめの形では 980 個が 979 個になった）を確かめる。上限の内でも、元の関数がメソッドの上限のぎりぎりなら、足した分（最大で 1 万バイトほど）で押し出されうる（足すものがある限りなくせない。上限の見直しは #1153）。GC を使う実物のモジュール（Kotlin/Wasm・dart2wasm）では測っていない（#1153）。lua.wasm と標準 OS は参照のローカルを持たないので当たらない。
- **`Instrumentation.VERSION` を 8 → 9 にした。** 参照のローカルを待ち点をまたいで持つモジュールの出力が変わる。保存済みの計測ありのプロセスは一度だけ `MODULE_MISMATCH` の冷えた起動になる（保存形式は変えない。#924・#939・#1059 と同じ手順）。コンポーネントの core モジュールも同じ変換を通るので、同時に変わる。
- **テスト**: `AsyncifyGcTest`（Issue の例で B だけで巻き戻すと参照の並びが空、A では積む。関数の参照が B で死んでいれば trap しない。型を替えた引数は null にし、型を替えていない引数は今までどおり積む。catch 先・loop の次の周・`br_table` の先で読む参照は null にしない。上限を超える関数は今の形に戻り、同じ入力から同じ出力。上限の内の直線的な形と、待ち点の多い形が、コンパイルありでもインタプリタに回らない）、`AsyncP1Test`（同じ p1 のコマンドが、A では保存の写しで殺され、B では保存して戻して最後まで動く）。
- **残る制約**: 次の場合は、死んでいる参照も今までどおり積む。(1) 生存解析が大きすぎる関数（`liveAcrossWaitPoints` が `null`。すべてを退避する道）、(2) 型を替えていない関数の、null を許さない参照の引数、(3) 上の 2 つの上限を超えた関数。(2) は #1151、上限の見直しは #1153 で追う（(2) は #1151 で済み。下の「追記（#1151）」。呼ぶ側の一時ローカルの分は #1172）。また、段1（燃料切れも待ち点）の断りは、待ち点ごとの生存を見ていない（燃料切れの待ち点ではすべて死んでいれば緩められるが、段1 と段2 の選び方が変わる別の変更なので、ここでは変えない。#1152 で追う。#1152 で済み。下の「追記（#1152）」）。断る対象は、#1090 から、退避するローカルにある null を許さない exnref だけになった（関数の参照は番号で退避するので、段2 に落とさない。`AsyncifyLivenessTest`）。

## 追記（#1151）: null を許さない参照の引数は、死んでいる待ち点では印 0 だけを積む（`Instrumentation.VERSION` 10 → 11）

#1092 の残る制約 (2)。型を替えていない（参照が取られうる。`retypedParamFuncs` に入らない）関数の、null を許さない参照の引数は、ローカルの型が関数の型で決まっていて null を入れられないので、#1092 の候補から外し、死んでいる待ち点でも積んでいた。

- **方式: 引数のローカルは書き換えず、死んでいる待ち点では積む側が印 0 を選ぶ。** 引数ごとに印のローカル（i32）を 1 つ足し、#1092 の巻き戻しの出口の集合の `if` の中で、null にする代わりに印のローカルを 1 にする（`i32.const 1; local.set`。null にする値 1 つと同じに `DEAD_REFS_LIMIT` に数える）。積むループでは、その引数だけ `ref.is_null` に印のローカルを `i32.or` し、真なら印 0 を積む（参照は積まない）。
- **巻き直しの入口**: その引数だけ、印 1 のときだけ参照の並びから取り出して `ref.as_non_null` で戻し、印 0 なら `local.set` しない（`pop; i32.wrap_i64; if; <取り出して元の型に戻す>; ref.as_non_null; local.set; end`）。印 0 で戻さない引数のローカルは、呼ぶ側が巻き直しで渡し直した値のままで、型は null を許さないまま検証に通る。死んでいる待ち点なので、その値は読まれない。待ち点の前に引数を書き換えていても、生きている待ち点では印 1 で書き換えた値を戻す。
- **退避の並びの形は変えない**（#338。関数ごとに 1 つの集合で、どのローカルをどの順に積むかは同じ）。保存形式も変えない。印 0 の意味が「null」から「null、または戻さない（呼ぶ側が渡した値のまま）」に広がるだけ（既に決まった形の中の小さな追加）。`NORMAL` の道には何も足さない。
- **印のローカル**は、死んでいる待ち点のある引数にだけ、退避する集合（`saved`）を作った後に足す（退避しない）。巻き戻しの出口でしか書かないので、呼び出しのフレームごとに既定の 0 から始まる。テスト用の `POISON_UNSAVED` は、このローカルにはごみを入れない（入れると生きている引数を積まなくなる）。
- **対象は any・extern の階層の参照だけ。** 関数の参照（#1090）は番号で i64 の並びに積むので GC の根にも `heldRefs` にも入らず、変えても得るものがない。exnref は退避できないので、今までどおり候補にしない（#1174 から exnref も印で退避するので、候補にする。「追記（#1174）」）。`KEEP_DEAD_REFS`・`SAVE_ALL` では今までどおり（#1092 の前の形）。
- **`heldRefs` は 0 にならない（残る制約）。** 同じ参照を呼ぶ側も持っている: 型を替えていない関数への直接の `call` は、null を許さない引数の一時ローカルを退避し（#1059。巻き直しで null でない値を渡し直すため）、`call_indirect`・`call_ref` は引数をすべて退避する（#1090）。そのため、モジュールの中から呼ばれる限り、呼ばれた側が積まなくなっても、呼ぶ側の一時ローカルが同じ struct を参照の並びに積み、保存の写しで殺されうる（減るのは引数の 1 個だけ）。0 になるのは、ホストが直接呼ぶ export の場合だけ（p1 の `_start`・コンポーネントの core の export は参照の引数を持たないので、実際には当たらない）。呼ぶ側の対策（参照が取られうる関数への直接の `call` を、引数の型を替えた複製に向けるなど）は #1172 で追う。
- **`Instrumentation.VERSION` を 10 → 11 にした。** 型を替えていない関数の null を許さない参照の引数を、待ち点をまたいで持ち、ある待ち点の後で死んでいるモジュールの出力が変わる。保存済みの計測ありのプロセスは一度だけ `MODULE_MISMATCH` の冷えた起動になる（#924・#939・#1059・#1092 と同じ手順）。lua.wasm と標準 OS は参照の引数を持たないので出力は変わらない（`AsyncifyGcTest` が `KEEP_DEAD_REFS` と比べる）。
- **テスト**: `AsyncifyGcTest`（直接の `call`・`call_ref`・`call_indirect` で呼ぶ参照が取られうる関数の null を許さない引数を、B だけで巻き戻すと `KEEP_DEAD_REFS` よりちょうど 1 個少なく積み、結果は同じ。A でも、すべての待ち点でも正しく終わる。待ち点の前に書き換えた引数は、A で巻き戻すと書き換えた値を戻し、B・C では積まずに正しく終わる。どれも `NONE` と `POISON_UNSAVED` で、変換の出力が検証に通る）。

## 追記（#1152）: 段1 の exnref の断りを、燃料切れで巻き戻りうる待ち点ごとの生存で緩める（`Instrumentation.VERSION` 13 → 14）

#1092 の残る制約の最後の文。Issue は「null を許さない関数の参照」を前提にしていたが、#1090 で関数の参照は番号で退避するようになったので、段1 だけの断りの対象は **退避するローカルにある、null を許さない exnref** だけになっていた。この追記はその範囲だけを緩める。

- **方式: 断りの判定を、#1092 の巻き戻しの出口の null 化（`deadRefsAtSites`）を作った後に移し、「燃料切れで巻き戻りうる待ち点のすべてで、出口で null にされる」exnref は断らない**（`Asyncify` の `clearedAtFuelSites`）。死んでいても値は null でないので、「死んでいる」だけでなく「実際に null にされる」ことを確かめる。出力を作る側（`emitClearDeadRefs`・積むループ・巻き直しの入口）は変えない: 宣言した exnref のローカルは null を許す型で宣言し直してあり（#1059）、#1092 の候補にもう入っているので、通った関数では、死んでいる待ち点で null にしてから積む形（`ref.is_null` の確かめを通る）がすでに出ている。巻き直しでは `ref.null exn` に戻り、その待ち点の後では読まれない。
- **燃料切れで巻き戻りうる待ち点**: 止まりうる import への直接の `call` **以外のすべて**。燃料切れの呼び出し（`kibi.async_fuel`。畳んだ確かめの中のものも）だけでなく、定義済みの止まりうる関数への `call`・`call_indirect`・`call_ref` も、呼ばれた側の中の燃料切れで巻き戻りうる（燃料切れの呼び出しの場所だけを見ると、定義済みの関数の呼び出しをまたいで生きている exnref を通してしまい、燃料切れのたびに trap する。`call_indirect`・`call_ref` は表に import しかなくても保守的に含める）。止まりうる import への直接の `call` を除けるのは、燃料切れの巻き戻しが `kibi.async_fuel`（`ProcessRunner.onFuelExhaustedUnwindable`・`onComponentFuelExhaustedUnwindable`）からしか始まらず、ホストの関数は入力待ちでだけ巻き戻すため。そこで生きている exnref は、段2 と同じく、実際にその待ち点で巻き戻したときだけ trap する。
- **今までどおり断るもの（残る制約）**: (1) 一時ローカル（オペランドスタックの `keep`・構造の引数・呼び出しの引数。本番では待ち点ごとの一時ローカルの生存を持たない）、(2) 型を替えていない関数の null を許さない exnref の引数（null を入れられない。#1151 の印の方式は、exnref が何も積まないので当てはまらない）、(3) 待ち点ごとの生存がない関数（`liveAcrossWaitPoints` が `null`、`REF_LIVENESS_LIMIT_WORDS`・`DEAD_REFS_LIMIT` を超えた）と、生存の値のない待ち点。どれも入力だけで決まる（決定的）。断りの文面は変えない。
- **退避の並びの形は変えない**（#338。関数ごとに 1 つの集合）。保存形式も変えない。`NORMAL` の道（待たない計算）にも何も足さない。読み込みの追加の走査は、退避する null を許さない exnref のある関数でだけ、待ち点の数に比例して行う（1024 ごとに `checkpoint`）。
- **`Instrumentation.VERSION` を 13 → 14 にした**（main の #1177・#1178 が 11 → 12 → 13 にしたあとなので、13 → 14）。段1 に通るようになるモジュールは、元のバイト列が同じでも変換の出力が変わる（段2 → 段1）。保存済みの計測ありのプロセスは、版の違いで一度だけ `MODULE_MISMATCH` の冷えた起動になる（#924・#939・#1059・#1092・#1151 と同じ手順）。
- **効果（実物）**: lua.wasm・標準 OS のすべてのコマンド・`realwasm/kotlin-wasm` の 5 つは、この変更の前から段1 で読み込めていた（`AsyncifyGcTest`・`KotlinWasmCallRefTest` が `fuelYield` を確かめる）ので、`fuelYield` も出力も変わらない（変えたのは断るかどうかだけで、断らなかった関数の出力を作る道は同じ）。緩めた形（null を許さない exnref を、止まりうる import の呼び出しだけをまたいで持つ）は、手元の実物では当たらなかった。WAT で書いた形で確かめた。
- **null を許す exnref**（LLVM の新しい EH のローカルの型）は、今も段1 で断らない。null でない値のまま燃料切れで巻き戻りうる待ち点をまたぐと、巻き戻しのたびに trap する。締めると lua などが段2 に落ちうるので、この変更では触らず #1174 で追う（#1174 で済み。exnref を退避するようにし、この追記の断りと `clearedAtFuelSites` は外した。下の「追記（#1174）」）。
- **テスト**: `AsyncifyLivenessTest`（止まりうる import だけをまたぐ形が段1 で読み込め、`NONE`・`POISON_UNSAVED` の出力が検証に通り、少ない燃料で巻き戻しても結果が同じ。`SAVE_ALL`・`KEEP_DEAD_REFS` では断る。定義済みの関数への `call`・`call_indirect` をまたぐ形と、オペランドスタックの exnref が loop をまたぐ形は、段1 だけ断られて段2 で動く）、`AsyncifyGcTest`（lua.wasm と標準 OS が段1 で読み込める）。

## 追記（#1174）: exnref を退避する（`Instrumentation.VERSION` 14 → 15）

#1152 の残りの「null を許す exnref」と、#1059・#1152 の段1 の断り。null を許す exnref（`(ref null exn)`。LLVM の新しい EH、wasi-sdk の C++ の例外が後片付けのブロックに出すローカルの型）は、段1 でも断らずに退避の集合に入り、積む側は `ref.is_null; i32.eqz; if unreachable end` だった。null でない例外の値を持ったまま燃料切れで巻き戻りうる待ち点（燃料の確かめを入れた loop、定義済みの止まりうる関数への `call`・`call_indirect`・`call_ref`）をまたぐと、そこで巻き戻すたびに trap した（段2 でも、入力待ちで実際に巻き戻せば trap した）。

- **調べたこと（オーナーの指示で先に行った）**: lua.wasm（`-wasm-enable-sjlj`、新しい EH）と標準 OS のすべてのコマンドは、段1・段2 のどちらでも、退避する exnref のローカル・一時ローカルが 1 つもない（例外の参照の退避の import が付かず、出力は変わらない。`AsyncifyGcTest`）。lua.wasm は exnref を使うが、待ち点をまたいで持たない。`realwasm/kotlin-wasm` は、production に段1 で exnref を退避する関数があり、この変更で import が付く（optimized にはない）（`KotlinWasmCallRefTest`。#1174 の前は、null でない exnref を持ったまま燃料切れで巻き戻すと trap しうる形だった。T3 だが、この変更で直る）。wasi-sdk の C++ の例外を使う実物はリポジトリにない（`wasiSdkModule` は C だけで、p1 の eh の sysroot もない）ので、LLVM の形（`try_table (catch_all_ref)` で null を許す exnref のローカルに取り出し、デストラクタに当たる止まりうる `call_indirect` を呼んでから `throw_ref`）を WAT で再現して確かめた。この形は、仮想デストラクタの `call_indirect` が同じ型の止まりうる関数（出力の flush → `fd_write` など）に当たるだけで待ち点になるので、C++ の T2 のプログラムで当たりやすいと見込む。
- **方式: (b) exnref を退避する。** import `kibi.async_push_exn`（`(exnref) -> ()`）・`kibi.async_pop_exn`（`() -> (exnref)`）を足し、i64 の並びに印（0 = null、1 = 参照の並びに積んだ）を積む。参照そのものは any・extern の階層の参照（#1059）と同じホストの参照の並び（`WasmAsyncStack.pushRef`・`popRef`）に積む。exn の階層は any の階層に変えられない（`any.convert_extern` に当たる命令がない）ので、`async_push_ref` の口は使えず、別の import にした。import は、exnref を積むローカルがあるモジュールにだけ、`async_rewind_cost` の後に足す（足さないモジュールの出力は変わらない）。要否は #1059 と同じ 1 回目の書き換えで決め、2 回目で同じになることを `check` で確かめる。`noexn`（いつも null）は今までどおり何も積まない。
- **比べた案**: (a) null を許す exnref も、燃料切れで巻き戻りうる待ち点で生きていれば段1 で断る。段2 に落ちたプロセスは燃料を待つ間スレッドを持つので TPS に響き、C++ の例外を使う T2 のプログラムをモジュールごと段2 に落とす見込みが高い。段2 の入力待ちの trap も直らない。(c) 今のまま（trap の条件を ADR に書く）は、T2 の C++ で trap が残る。(b) は段1 に留まり（スレッドを持たない）、巻き戻しのときにだけホストを 1 回呼んで参照を 1 つ持つだけ。保存は #1059 の参照と同じ（null でない間だけ写しの中で殺す。null なら印 0 で保存できる）。TPS → 保存との相性 → 単純さの順で (b) を採った。
- **Endive 1.2.0 の確かめ**: exnref を引数・結果に持つホスト関数は、`applyWithRefs` の道（`ValType.isObjectRef`）で Endive の例外のオブジェクト（`run.endive.runtime.WasmException`）のまま受け渡せる。インタプリタとコンパイルありの両方で、燃料 1 ずつで巻き戻しながら `throw_ref` で投げ直した例外が正しい `catch` に届くことを確かめた（`AsyncifyLivenessTest`）。
- **型の食い違い**: ホストは、`async_pop_exn` で取り出したものが例外のオブジェクトでなければ、`async_pop_ref` で取り出したものが例外のオブジェクトなら、実行を止める（`IllegalStateException`。順番の食い違いは内部の誤りで、合わない参照が `throw_ref`・`ref.cast` に届くと Endive の中で JVM の例外が漏れる。#1003 と同じ種類）。
- **#1152 の断りを外した**: null を許さない exnref も退避できるので、段1 の断り（`rewrite` の中）と `clearedAtFuelSites` は外した。#1152 の残る制約 (1)〜(3)（一時ローカル、型を替えていない関数の null を許さない exnref の引数、待ち点ごとの生存がない関数）も、どれも段1 で読み込める。(2) の引数は、#1151 の印の方式を exnref にも当てる（死んでいる待ち点では印のローカルで印 0 を積み、生きている待ち点では参照の並びに積む）。#1092 の巻き戻しの出口の null 化の候補にも、印で積む型として入れる。
- **1,000 台規模**: null でない exnref を持って待っている間は、GC の数え直しは `WasmException` に当たってやめる（ADR 0048。勘定は下がらない）。保存の写しでは殺される（ADR 0082）。どちらも前の trap よりよい。`NORMAL` の道（待たない計算）には何も足さない。退避の並びの形は関数ごとに 1 つのまま（#338）。
- **保存**: i64 の並びに exnref の印 0/1 が増えるのは、「追記（#1090）」の関数の参照の番号の追加と同じ、決まった形の中の小さな追加。参照そのものは保存しない（写しで殺す）。
- **`Instrumentation.VERSION` を 14 → 15 にした**。exnref を退避するモジュールは、元のバイト列が同じでも変換の出力が変わる（段2 → 段1 と、import の追加）。保存済みの計測ありのプロセスは、版の違いで一度だけ `MODULE_MISMATCH` の冷えた起動になる。
- **テスト**: `AsyncifyLivenessTest`（null を許す・許さない exnref が、燃料の確かめ・定義済みの関数への `call`・`call_indirect`・`call_ref`・オペランドスタックで待ち点をまたぐ形、LLVM の後片付けの形、参照が取られうる関数の null を許さない exnref の引数、死んでいる参照の集合が上限を超えた関数。どれも段1 で読み込み、すべての `AsyncifyDebug` で検証に通り、同じ入力から同じ出力で、コンパイルあり・インタプリタの両方で燃料 1 ずつ巻き戻して結果が同じ。入力待ちで巻き戻す形（段2）も trap しない。取り出した参照の種類が合わなければ止まる）、`AsyncifyGcTest`（lua.wasm・標準 OS に import が付かない）、`KotlinWasmCallRefTest`（kotlin-wasm の production に import が付き、段1 で動く。optimized には付かない）。