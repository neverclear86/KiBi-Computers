# 0262: コンポーネントのバイナリの読み込みと検証

- 状態: 採用
- Issue: #262（Epic #259）。前提は ADR 0260（Component Model は `core` に自前で実装）、ADR 0261（layer で p1 とコンポーネントを見分ける）、#40（読み込むモジュールの検証）
- 番号は Issue 番号にそろえている

## 背景

#260 で、コンポーネントは `core` の自前のパーサーで読み、検証は Endive の `run.endive:wasm-tools`（wasm-tools を WASM にしたもの）の `validate` を使うと決めた。jar が約 5.4 MiB 増えるので、自前の検証に置き換えるかは #262 で大きさを見て決めることになっていた。あわせて、#40 の検証（大きさ・構造の上限、時間の上限、許可しない import の拒否）をコンポーネントにも広げる。

## 決定

### 置き場所と流れ

`core` の内部（`pro.ikili.kibicomputers.core.runtime.component`。すべて `internal`。公開 API には出さない）に置く。`ComponentLoader.load` が次の順で確かめ、失敗はすべて `WasmLoadException` にする（検証中にスレッドが割り込まれたときだけは、内容の失敗ではないので `WasmTrapException`（`INTERRUPTED`））。各段の後で時間の上限（`LoadDeadline`。読み込むスレッドの CPU 時間で 8 秒。`ModuleLimits.timeLimitNanos`）を確かめる。

1. 大きさの上限（16 MiB。`ModuleLimits.maxBytes`、実行ファイルの上限と同じ）
2. ヘッダー: layer を先に見て、layer 1 でなければ断る（layer 0 は core モジュール。ADR 0261）。そのあと version が `0x0d` と完全に一致するかを見て、違えば「対応していないコンポーネントの版」で断る
3. 自前のパーサー（`ComponentParser`）で、構造の上限（`ComponentLimits`）を確かめながら読む
4. 中の各 core モジュールに、p1 と同じ構造の確認（`ModulePrescan`、`ModuleLimits`）を当てる
5. wasm-tools で検証する（`ComponentValidator`）。検証の間は、見張り（`ValidationWatchdog`）が同じ時間の上限で見て、超えたら割り込んで止め、時間の上限を超えた `WasmLoadException` にする（#666。ADR 0666）。わかっている、時間が膨らむ形は、始める前に見積もりで断る（`ComponentValidationCost`）。core モジュールの関数の本体は除いた写し（`ValidationImage`）を渡し、失敗のメッセージの位置は元のバイト列の位置に直す
6. トップレベルの import の形（`ComponentImportPolicy`）と、core モジュールが予約したモジュール名 `kibi` を import していないこと
7. 入れ子を展開した後の、core モジュールとコンポーネントのインスタンスの数（`ComponentExpansion`）

結果（`LoadedComponent`）は、元のバイト列、その SHA-256、宣言の順の木（`ParsedComponent`）、すべての core モジュールの範囲、展開後のインスタンスの数（core とコンポーネントの両方）を持つ。

### パーサー

- Component Model のバイナリ形式（version `0x0d`）を、wasm-tools 1.256.0 の wasmparser と同じ読み方で読む。対象は core module・core instance・core type・component・instance・alias・type・canon・import・export・custom
- セクションは宣言の順のまま持ち、並べ替えたりまとめたりしない。添字空間（core func〜instance の 13 種類）の番号は出てくる順に振られ、export も新しい番号を足す（#263 のリンクと #269 の保存データが番号で指すため、決定的にする）。各コンポーネントの添字空間の大きさも数えて持つ
- 型・import・export・alias・canon・インスタンスはデコードする。core モジュールは写さず、元のバイト列の中の範囲（オフセットと長さ）で持つ（キャッシュで元のバイト列と二重に持たないため。#263 で Endive に渡すときに写す）
- 型の正しさ（添字の範囲、型の一致、部分型）は確かめない（wasm-tools の検証に任せる）
- 値（`cm-values`）・start・オプション付きの名前（`cm-implements`）・スレッドの canon（`cm-threading`）・GC の core の型は、符号の時点で断る

### 構造の上限（仮の値。確定は #251）

数はバイナリ全体（入れ子を含む）の合計。どれも「上限以下」と「残りのバイト数以下」を確かめてから確保する。ただし、種類ごとの上限を掛け合わせると、1 バイトの要素ごとにオブジェクトができるので、16 MiB の入力でも木が数百 MiB になる（実測: bool 10 万個の tuple を 160 個並べた 16 MB で約 305 MiB。名前が空の引数 5 万個の関数型を 160 個で約 519 MiB）。そこで、ベクターを読む前に、その要素の数を足して総数の上限（500,000）を確かめる。セクションそのものにも数の上限（100,000）を置き、要素の総数にも数える。要素が 0 個のセクションは 3 バイト（例: `07 01 00`）なので、これがないと 16 MiB に約 559 万個並び、木が約 408 MiB になり、wasm-tools の検証（途中で止められない）に CPU で約 20 秒かかった（レビューでの実測）。木のメモリは 1 要素あたり 20〜100 バイトほどなので、両方の上限で最悪でも数十 MiB に収まる。名前は UTF-8 として正しいかも確かめる。

| 上限 | 値 |
| --- | --- |
| core モジュールの数 | 1,000 |
| 入れ子のコンポーネントの数 | 1,000 |
| 入れ子の深さ | 16 |
| 型（core の型を含む）の数 | 100,000 |
| import の数 / export の数 | 10,000 / 10,000 |
| alias の数 / canon の数 | 100,000 / 100,000 |
| インスタンス（コンポーネントと core）の宣言の数 | 10,000 |
| セクションの数（バイナリ全体） | 100,000 |
| 1 つのベクターの要素の数 | 100,000 |
| デコードする要素の総数（ベクターの要素とセクションの合計。バイナリ全体） | 500,000 |
| 名前のバイト数 | 4,096 |
| 型の入れ子の深さ | 32 |
| 展開した後の core モジュールのインスタンスの数 | 1,000 |
| 展開した後のコンポーネントのインスタンスの数 | 1,000 |
| 展開を数える手間（見る宣言の数。型・canon も 1 つずつ） | 1,000,000 |
| 検証の手間の見積もり（インスタンス化の引数の総数 × 型の重さの最大。下の「検証の時間の見積もり」） | 2,000,000 |

中の core モジュールには、それぞれ `ModuleLimits`（関数の数、本体の大きさ、ローカル変数など）を当てる。

### 展開後のインスタンスの数

A が B を2回、B が C を2回…とインスタンス化する作りを重ねると、宣言は少ないまま実際のインスタンスが 2^深さ に増える。`ComponentExpansion` はインスタンス化をなぞり（どのコンポーネント・インスタンスがどこに渡るかだけを追い、関数や値は追わない）、`core instance (instantiate ...)` の数と `instance (instantiate ...)` の数を、それぞれ数える。core のインスタンスを持たないコンポーネント（resource の型を export するだけ、など）でも、インスタンスごとに型ができるので、コンポーネントのインスタンスも数える（数えないと、約 1 KB の入力で十数万個のインスタンスが残った）。なぞる手間は、型・canon も 1 つずつ数えるので、展開した後の宣言の総数の上限にもなる。コンポーネントは、インスタンス化の引数・export・alias（outer を含む）で渡されるので、それも追う。ホストから来るもの（トップレベルの import）は中身のないものとして扱う。検証に通った後で行う（型があるので、自分自身をインスタンス化し続ける作りはない）が、深さ（64）と手間にも上限を置く。

### 検証（wasm-tools）

- Endive の `Validate` は使わず、`WasmToolsModule` と Endive の `WasiPreview1` で `wasm-tools validate --features=<明示> -` を動かす薄い包みを書いた。`Validate` は呼ぶたびにログを出し、ゲストのメモリの上限と機能を外から決められないため
- 入力は標準入力だけで渡し、ディレクトリは渡さない（ゲストからホストのファイルは見えない）。ログは出さない。乱数は固定する（結果を決定的にする）。標準出力・標準エラー出力は先頭 4 KiB だけ取っておく
- 有効にする機能（`ComponentValidator.FEATURES`）: `-all,wasm2,tail-call,exceptions,extended-const,call-indirect-overlong,bulk-memory-opt,component-model,cm-async`。`all` や wasm-tools の既定は使わない（GC・スレッド・memory64 や、値の import・start、Component Model のスレッドまで通ってしまうため）。stackful の非同期（`cm-async-stackful`）は #266 で決めるまで断る。`cm-error-context` も今は入れない
- ゲストの線形メモリの上限は 2,048 ページ（128 MiB。仮の値）
- 失敗は `WasmLoadException` にし、メッセージに標準エラー出力の先頭（500 文字まで）を入れる。wasm-tools は検証に失敗すると、DWARF の読み直しに失敗したログ（`[<時刻> WARN ] ...`）を先に出すことがあるので、環境変数 `RUST_LOG=off` でログを止め、念のためログの行（`ComponentValidator.reason`）も除く。時刻が入ると同じバイナリでもメッセージが変わり、先頭の 500 文字をログが使ってしまう
- **検証器そのものの失敗（`LinkageError`、wasm-tools のモジュールの読み込みの失敗など）も `WasmLoadException` に包むが、メッセージに「内部の失敗」と書き、ログ（ERROR）にも出す。** 包まないと、読み込みの呼び出し元（`Machine.loadedProgram`）が想定していない例外が上がるため。`ComponentValidator` 自身のクラスの初期化で失敗したもの（Endive のクラスが見えないとき）は中では包めないので、`ComponentLoader` が検証器を呼ぶところで包む。`ComponentValidator` は初期化で Endive のクラスに触れない（ログを黙らせるものも初めて使うときに作る）。`OutOfMemoryError` などの `VirtualMachineError` は包まない
- ゲストのトラップ（メモリの上限で確保に失敗して abort したときなど）は、内容の失敗として扱う。入力を読み込みきれないときは、wasm-tools が「out of memory」で終わる（これも内容の失敗）
- **検証中にスレッドが割り込まれたら（`Thread.interrupt`。Endive が `WasmInterruptedException` で止める）、内容の失敗ではないので `WasmTrapException`（`INTERRUPTED`）にし、割り込みの印は立てたままにする。** コンパイル用のスレッドはスケジューラの停止（`compilerExecutor.shutdownNow()`）で割り込まれるので、`WasmLoadException` にすると、止めただけの読み込みが壊れたコンポーネントとして報告され、`ProgramCache` に失敗として覚えられる（`ProgramCache` は `WasmLoadException` だけを覚える。p1 の実行側の `EndiveRuntime` が `INTERRUPTED` を分けるのと同じ）。今の `Machine.loadedProgram` は `WasmLoadException` と `ProgramLoadBusyException` しか受けないので、#687 で `ComponentLoader` を exec につなぐときに、`WasmTrapException`（`INTERRUPTED`）も受ける
- **時間の上限で止めたもの（見張りの割り込み）は、停止の割り込みと分けて、内容の失敗（`WasmLoadException`。メッセージは `LoadDeadline.check` と同じ「時間の上限を超えた（コンポーネントの検証、… ms）」）にする**（#666。ADR 0666）。`ProgramCache` が失敗として覚えるので、同じ重い入力を何度出されても、検証は1回で済む。見分けは割り込みの印ではなく、見張りの状態（時間切れにしたか）で行い、時間切れのときは印を下ろしてから返す
- 失敗のメッセージに入る wasm-tools の位置（`at offset 0x..`）は検証用の写しの中の位置なので、元のバイト列の位置に直す（`ValidationImage.Image.originalOffset`）。そのまま写した部分は元と同じ位置に、書き直した部分（セクションの長さ、`unreachable` の本体）は元のセクションの先頭に対応させる

### 同梱

検証器が使う `wasi`・`wasm-tools` と、その両方が依存する `log`（`run.endive:log`。`wasi` の module-info が `requires run.endive.log`）を、各接続層の Jar-in-Jar に入れる。jarJar は推移的な依存を入れず、開発環境では `additionalRuntimeClasspath` が推移的に載せるので、漏れても GameTest では気づけない。そこで各接続層の `checkBundledLibraries`（`check` に含む）が、実行時のクラスパスにある `run.endive` のライブラリがすべて Jar-in-Jar に入っていることを確かめる。

### 検証の時間の見積もり

wasm-tools の検証は、それ自身では時間の上限を確かめない。#262 の時点では時間で割り込む仕組みがなく、「各段の後で時間の上限を確かめる」だけでは、検証の間は読み込みのスレッドを占有されたままになった。今は見張り（`ValidationWatchdog`。#666、ADR 0666）が時間の上限で割り込んで止めるが、それでも1件で上限の時間（8 秒）まではコンパイル用のスレッドを占有できるので、わかっている膨らむ形は、ここで始める前に決定的に断る。構造の上限（`ComponentLimits`）に収まる小さな入力でも、検証が大きく膨らむ形がある。

確かめて分かっているのは、インスタンス化の引数ごとの部分型の確認。export の宣言が N 個のインスタンス型を、k 個の引数で、M 回のインスタンス化に渡すと、検証の時間は M × k × N にほぼ比例する（同梱と同じ wasm-tools 1.2.0 を `ComponentValidator` と同じ設定で動かした測定。Windows・JDK 25、暖めた後。どれも正しいコンポーネントで、wasm-tools は成功する）。

| N | k | M | バイト数 | CPU |
| --- | --- | --- | --- | --- |
| 2,000 | 100 | 100 | 97,841 | 22.1 秒 |
| 2,000 | 200 | 200 | 298,143 | 57.4 秒 |
| 200 | 100 | 100 | - | 2.9 秒 |
| 2,000 | 100 | 1 | - | 0.7 秒 |
| 2,000 | 1 | 100 | - | 0.4 秒 |

98 KB のものは、構造の上限のどれにも大きく届かない（デコードする要素 約 1.4 万 / 50 万、インスタンスの宣言 100 / 1 万）。展開後の数（1,000）の確認も検証の後なので、見積もりがないと検証が最後まで走る。

インスタンス型に限らない。型の引数（`(import "i" (type (eq $rb)))` に `(with "i" (type $ra))`）で、フィールド 4,000 個の record を 100 個 × 100 回渡すもの（114 KB）は約 13 秒、引数 1,000 個の関数型を 100 個 × 100 回渡すもの（72 KB）は約 2 秒かかった（PR #647 のレビューでの測定）。

`ComponentValidationCost` が、検証の前に、パースした木から見積もりを出す。見積もりは「型の確認ごとの、確かめる型の大きさの合計」と「インスタンス化ごとの、型の写し直しの大きさの合計」を足したもの（#751）。

- インスタンス化での写し直し: wasmparser は、インスタンス化のたびに、そのコンポーネントの import と export の型を写し直す（resource の置き換え。import は、引数ごとに受ける側の import の型を写し直すのにも使う）。引数がなくても、インスタンス化ごとに足す（型の確認の回数には入れない）。写し直しは1回のインスタンス化の中で型ごとに覚える（wasmparser の `Remapping` の `types`）ので、展開した大きさではなく、import・export からたどれる違う宣言の大きさ（参照を 1 と数えた宣言そのものの大きさ）の合計で数える（#751）。wasmparser が型を写して新しく作るところ（import・export したインスタンス・コンポーネント・型（型宣言の中の `(type (eq ..))` の import・export も1つずつ別の型。wasmparser が `with_unique` で別の id を作る）、インスタンス化で作ったインスタンス、インスタンスの export の alias）は、同じ宣言から来ても別の型として数える（重なりを除かないので、実際より小さくならない）。展開した大きさは超えない。この展開した大きさは、型の大きさと違って 100 万で止めない（enum・flags の名前の数は wasmparser の型の大きさに入らないので、wasmparser が断らないまま写し直す手間が 100 万を超えられる。名前 6,000 個の enum を 6,000 回 eq で export し、resource を 1 つ export するインスタンス型を 1 回 import するだけの 100 KB で CPU 約 7 秒。#935 のレビュー）。resource を定義するインスタンス型・コンポーネント型は、import・export の宣言のたびにも、その型の export を新しい `Remapping` で全部写し直す（`prepare_instance_import`・`prepare_instance_export`）ので、宣言ごとに 1 回数える（インスタンス化とは別。resource がなければ写し直さない）
- 型の確認: コンポーネントのインスタンス化の引数（種類を問わない）と、型を付けた export。インスタンス化の引数は、渡すものの型の大きさを足す（受ける側の型に合うなら、確認はその大きさまでで終わる）。型を付けた export は、渡すもの（export するもの）と付けた型の両方の大きさを足す（#963）。コンポーネント型の部分型は import について反変（受ける側の import は渡す側より多くてよい）で、wasmparser（v1.256.0 の `component_types.rs` の `component_type`）は、渡す側の import が空でも、受ける側（付けた型）の import を全部写して集めてから比べるので、確認の手間は付けた型の import の数に比例する。この経路は、コンポーネント型がインスタンス型の export に入っていても（`component_instance_type` が export ごとに `component_entity_type` を呼ぶ）、`(type (eq ..))` で付けた型でも（`component_any_type_id`）通るので、種類で分けずに、すべての型を付けた export に付けた型の大きさを足す。足すのはコンポーネント型の import も含めた展開した大きさで、付けた型の情報から O(1) で引ける（見積もりの手数を使わない）。インスタンス化の引数のコンポーネントの受ける側の import は、インスタンス化ごとの写し直しが、受ける側のコンポーネントの import の型を宣言ごとに数えて覆う（wasmparser が引数ごとにたどる受ける側の浅い import の数を下回らない）ので、確認には足さない（足すと、wac で合成した形の見積もりがほぼ倍になり、20 × 20 を断る）。wasmparser は型の確認を覚えない（上の表の M=1・k=1 の行のとおり、同じ型の対でも、引数ごと・インスタンス化ごとに確かめ直す）ので、同じ対でも数え直す。入れ子を含め、宣言の数で数える（展開後ではない。検証は宣言を 1 回ずつ見る）。最大の型の大きさを回数に掛けると、ツールチェーンが作るコンポーネント（関数ごとに引数と export がある）で、関数の数 × いちばん大きなインターフェースの大きさになって大きく外れるので、確認ごとに引く
- 型のたどり（#955）: wasmparser は、型を覚えずに（同じ宣言を共有していても、展開した大きさの分）たどるところが 3 つある。(1) コンポーネントの境界をまたぐ型の `alias outer`（`alias_type`）で、引いた型の自由変数（resource）をたどる（`free_variables_any_type_id`）。境界をまたぐのは、count 段外側の 1 つ内側の状態がコンポーネントのとき（入れ子のコンポーネントの直下から `outer 1`、その中の型宣言から `outer 2` など。`outer 0` と、型宣言から包んでいるものを引く `outer 1` はたどらない。型のほかの sort の alias もたどらない）。(2) コンポーネントとコンポーネント型の import・export は、宣言ごとに名前の確かめ（`validate_and_register_named_types`。名前のない型を record・variant・enum・flags まで）と、終わりの自由変数のたどり（`finish`。全部）で 2 回たどる（インスタンス型の中の export は、どちらもしない）。(3) canon。lift・lower は、core の関数の型を作るとき（`ComponentFuncType::lower` の `push_wasm_types`）に、variant・option・result の型のある case を case ごとに新しい `LoweredTypes` で覚えずにたどる（型のある case を共有して入れ子にした variant は、flat の数がほとんど増えないので flat 16 の上限にかからず、展開した大きさの分回る。`realloc`・`memory` の指定によらない）。そのうえ `realloc` を指定しないと、ptr を含むか（`contains_ptr`）を、lift は引数ごとに、lower は結果で、tuple・record・variant を覚えずにたどって確かめる（中が全部 u32 だと打ち切られない。variant は型のない case も全部回る。case 1,000 個（型なし）の variant を case 1,000 個に持つ variant は flat 2・`TypeInfo` 約 2,000 で、`contains_ptr` は 100 万回回る）。cm-async の `task.return` は結果の型で core の関数の型を作り、`memory` がなければ `contains_ptr` でもたどる。`stream.read`・`future.read` は、`realloc` がなければ要素の型を `contains_ptr` でたどる。上限として、関数（lift・lower）・結果（`task.return`）・stream と future（read）の型のたどる大きさを、canon ごとに 1 回（`push_wasm_types`）と、`realloc`（`task.return` は `memory`）がなければもう 1 回数える。`stream.write`・`future.write` は wasmparser を読んで確かめていないが、`memory` がなければ同じ形の確かめがありうるので、read と同じに数える（大きい側）。tuple・record の `push_wasm_types` は flat の数の上限で打ち切られるので、展開した大きさで数えるのは大きい側にずれる（宣言を共有して膨らむ tuple を引数に持つ関数を lift・lower するのは、ふつうのツールチェーンの形ではない）。(3) は wasmparser v1.256.0 の `component_types.rs`・`component.rs` を読んで確かめたもので、実測はしていない。どれも、インスタンス化も型の確認もないまま、宣言を共有して膨らむ型（`(tuple $t(k-1) $t(k-1))` を 17 段。展開すると約 52 万、宣言は 18 個）で検証が秒単位になった（入れ子のコンポーネントごとに、その tuple を引数に持つ関数を import する 120 個・7.6 KB で CPU 3.4 秒、入れ子のコンポーネントから `alias outer 1` で 480 回引く 2.1 KB で 2.8 秒。1 つのコンポーネントに import を並べると wasmparser が型の大きさの合計（100 万）で断るが、入れ子に分けると断らない。#935 のレビュー）。そこで、型ごとにたどる大きさ（展開した大きさだが、enum・flags の名前を数えない。wasmparser のたどりも名前を見ない。一方 variant は全 case を回るので、型を持たない case も 1 と数える。型を持たない case は wasmparser の型の大きさ（`TypeInfo`）に入らないので、100 万の上限は case の数を抑えない（上限は 1 つの variant の case 10,000 個だけ）。case 10,000 個の variant を 10,000 個並べた tuple を 99 個並べた型を入れ子から 1 回引くだけで、wasmparser は case を約 99 億回回る見込み。ソースを読んで確かめたもので、実測はしていない。インスタンス型・インスタンスは export だけ、コンポーネント型・コンポーネントは import と export）を、定義のときに参照先の値を足して持ち（alias・import のたびにたどり直さない）、(1) は alias ごとに 1 回、(2) は宣言ごとに 2 回（名前の確かめは名前のない型だけだが、上限として全部）足す。たどりの 1 ノードは 11〜18 ns（下の測定）で、見積もりの単位（写し直し・型の確認。下の測定で 0.38 μs）よりずっと小さいので、16 ノードを 1 と数える（切り上げ）。測定（CPU 時間。Windows・Java 17、暖めた後）: alias 30 回（見積もり 98 万）が 171 ms・120 回（393 万）が 671 ms・480 回（1,573 万）が 2.8 秒、入れ子の import 30 個（295 万）が 843 ms・120 個（1,180 万）が 3.4 秒、写し直しだけの形（フィールド 1,990 個の record を export するコンポーネントを 1,000 回インスタンス化。199 万）が 750 ms で、見積もり 1 あたり 0.17〜0.38 μs にそろう。上限（200 万）の内側の形は、どれも CPU 1 秒未満。型宣言の中の `outer 1`（数えない側）を 480 回引くものは 15 ms、名前 6,000 個の enum を 480 回 `alias outer 1` で引くものも 15 ms（見積もり 30）だった。ツールチェーンが作る形・wac で合成した形の増え方は小さい（ADR 0666 の表）
- resource のパスの写し（#964）: wasmparser v1.256.0 は、インスタンスを export するたびに、そのインスタンスの型の explicit な resource（`explicit_resources`。export した resource の型と、export したインスタンスのもの）を 1 件ずつ、パスの先頭に export の番号を 1 つ足して写す。export の並びで作るインスタンス（`instantiate_component_exports`。`component.rs` 3551〜3668 行。型の export は resource なら 1 件だけ入れる）と、コンポーネントの export・型宣言の中のインスタンスの export（`prepare_instance_export`。1103〜1166 行）の両方。表は resource の id を鍵にするので、同じインスタンスを 499 回 export しても並びの表は 2,000 件のままだが、写す手間は export の回数 × 件数になる。型の確認もインスタンス化もないので、前は見積もりが import の写し直しの分（4,001）だけだった。インスタンス（インスタンス型）ごとに件数とパスの長さの最大を持ち、インスタンスの export ごとに件数を見積もりの 1 として足し、件数 × パスの長さを型のたどりのノードとして足す。インスタンスの件数は、export した resource の型の数と、export したインスタンスの件数の合計で、同じ resource の集まりのインスタンスは 1 回だけ足す（除かないと、並びを並びで何度も export する形で掛け算になり、断る側に大きく外れる）。resource を新しく作るところ（resource を定義する型の import・export の宣言、インスタンス化）は宣言ごとに別の集まりとし、インスタンスの export の alias は、引いたインスタンスで違いうるので、いつも別の集まりとする（大きい側）。インスタンス化での写し（3483〜3492 行）の分は、下の「写し直しでの resource の表の写し」に含める。測定（CPU 時間。Windows・Java 17、暖めた後。resource 2,000 個のインスタンスを 499 回 export する並びを K 個）: K=1（見積もり 106 万）が 0.81 秒、K=2（213 万）が 1.1 秒、K=4（425 万）が 2.0 秒で、1 件あたり約 0.5 µs（見積もりの単位とそろう）。K=2 からは断る（#964 の前は K=10 の 5.0 秒も見積もり 4,001 で通していた）。コンポーネントの直下の export は、wasmparser が型の大きさ（100 万）で 500 回ほどまでに抑える（resource 2,000 個 × 500 回で 0.9 秒）が、入れ子のコンポーネントに分けると抑えないので、同じに数える。ツールチェーンが作る形・wac で合成した形は、export するインターフェースの resource の分（数件から数十件）しか増えない（ADR 0666 の表の注記）
- 写し直しでの resource の表の写し（#964 のレビュー）: wasmparser v1.256.0 の `remap_component_instance_type_id`（`component_types.rs` 2966〜2982 行）は、写し直しのたびに、たどれるインスタンス型を 1 つずつ `self[*id].clone()` で丸ごと（explicit な resource の表と、パスの Vec を含めて）写し、`map_map` で全件を入れ直す。`prepare_instance_import`（`component.rs` 1091 行）・`prepare_instance_export`（1145 行）・インスタンス化（3480 行）の `remap_component_entity` から呼ばれる。export が 1 つで explicit な resource が n 件のインスタンス型を d 段つなぐと、宣言 1 回で d × n 件を写す（写し直しの大きさ `Info.local` や、export のたびの写しには入らない）。測定（CPU 時間。Windows・Java 25、暖めた後。n = 2,000、d = 64 の鎖を `eq` で export し、resource を定義する型を import する宣言を K 個）: K=1 が 0.38 秒（見積もり 63.9 万）、K=100 が 5.4 秒、K=300（70 KB）が 14.7 秒で、見積もりは K=300 でも約 195 万のまま上限（200 万）を超えなかった。1 件あたり約 0.4 µs で、見積もりの 1 にそろう。写し直しの大きさのたどり（`flatOf`）で、たどれるインスタンス型（インスタンス）の explicit の件数（`Info.explicitSelf`）を、別の上限（`Info.explicitBound`。参照している型の分まで足した上限）まで一緒に足し、写し直し（`remapCost`）に入れる。足すのは、resource を新しく定義する型の宣言（`Info.defines`。`(sub resource)` を含む型）と、インスタンス化の写し直しと、型を付けたコンポーネントの export の確認。コンポーネントの部分型の確認（`SubtypeCx::component_type` → `open_instance_type` の `remap_component_entity`。`component_types.rs` 3288・3643 行）も、確かめるたびに import・export のインスタンス型を同じく写すので、型を付けたコンポーネントの export（`(export "x" (component $c) (component (type $ct)))`）ごとに、渡す側と付けた型の両方の表の件数を写し直しに足す（resource を定義しない型でも数える。確かめる型の大きさは型の確認の分に入っているので、表の件数だけ。`Walker.remapExplicit`）。測定（レビューの実測。CPU 時間。Windows・Java 25、暖めた後。n = 2,000・d = 64 の鎖のインスタンスを import するだけのコンポーネント型を付けた export を K 個）: K=0 が 0.25 秒（見積もり 64.3 万）、K=20 が 1.66 秒、K=155 が 7.72 秒で、前は見積もりが export 1 つあたり約 8,500（K=155 で 196 万）のまま上限を超えなかった。1 つあたり約 64 ms で、表の 2 × d × n = 25.6 万件（1 件あたり約 0.25 µs）にそろう（両方を数えるのは大きい側）。今は export 1 つあたり約 26 万になり、K=6 ほどから断る。（#1032）型を付けた export の確認は、付けた型がコンポーネント型のときに限らず、同じ経路に入る: `export_to_entity_type`（`component.rs` 2941〜2983 行）は、どの種類でも `SubtypeCx::component_entity_type`（`component_types.rs` 3179〜3207 行）を呼び、インスタンス型は `component_instance_type`（3298〜3330 行。受ける側の export ごとに `component_entity_type` を呼び直す）、型は `component_any_type_id`（3452〜3500 行。インスタンス型・コンポーネント型の対はそれぞれ `component_instance_type`・`component_type` に進む）を通って、中のコンポーネント型で `component_type`（3213〜3293 行）→ `open_instance_type`（3527〜3672 行。entity ごとに `remap_component_entity` を呼び、そのあと `mapping.types` を消す）に入る。そこで、コンポーネント型を export に持つインスタンス型を付けた export（`(export "x" (instance $i) (instance (type $it)))`）と、`(type (eq $ct))` で付けた export も、範囲を型の確認（`checkAscribed`）と同じにして、種類を問わず渡す側と付けた型の両方の表の件数を足す。中にコンポーネント型を持たないインスタンス型・関数の型も数える（wasmparser は写し直さないので大きい側。関数の型は表を持たないので 0）。付けたインスタンス型が export を N 個持つときは、`component_instance_type` が export ごとに `component_entity_type` → `component_type` を呼び直し、そのたびに渡す側のコンポーネントの export を表ごと写す（`mapping.types` は呼び出しごとに別）ので、渡す側が同じコンポーネントを N 個の名前で export した並び（`(instance $bag (export "c0" (component $c)) …)`。見積もりの参照は同じ `Info` を 1 つにまとめる）は、`remapExplicit` だけでは 1 回分（d × r）しか数えず、実際の写しは N × d × r 件になる（r = 1,000・d = 64・N = 600 で 3,840 万件。実測は下）。`Walker.remapPerExport` が、付けた型の export の名前ごとに、渡す側の同じ名前の export の写し直しの大きさと表の件数を足し、`remapExplicit` で数えた 1 回分を超える分だけを写し直しに足す（export の種類は区別しない。大きい側）。入れ子のインスタンスも、`component_entity_type` が `component_instance_type` を呼び直して export ごとに同じく確かめるので、名前の合う export どうしで段ごとに同じく数える（その段の 1 回分は 1 つ上の段の写し直しの大きさに入っているので、段ごとに 1 回分を超える分だけ。並びを `(instance $outer (export "x" (instance $bag)))` で 1 段包んだ形は、前は n = 600 で見積もり約 167 万のまま通っていた。#1077 のレビュー）。見積もりそのものの手間も、名前を 1 つ見るごとに手数（`work`）を 1 つ数え、見積もりが上限を超えたらそれ以上見ないことで抑える（前は、export の名前が約 10 万個の型を付けた export 1 万個で、見積もりそのものが 40 秒を超えた。名前が 1 つだけ合う段は、その export の写し直しの大きさが渡す側の 1 回分を超えないので足す分は 0 と決まり、写し直しの大きさをたどらずに下の段へ進む。名前が 2 つ以上合う段は、名前ごとに渡す側の export の写し直しの大きさをたどり直す（`flatOf` は export の並びのインスタンスの下を、親のたどりの中では覚えない）ので、手数が見積もりの値より多くなりうる。足す分が小さいまま段ごとに大きい部分木をたどる形は、見積もりが上限に収まっても手数が上限（`WORK_FACTOR` 倍）を超えれば断る（大きい側。ツールチェーンが作る形ではない）。入れ子の深さでは打ち切らない（`flatOf` の深さの上限は展開した大きさで数える大きい側だが、ここで打ち切ると名前ごとの分を数えない小さい側にずれる。型の入れ子は `alias outer` の参照でつなぐので、入れ子の深さの上限にかからず、65 段以上包むだけで数え漏れていた）。再帰せず、積んだ組を 1 つずつ取り出して回すので、段数は名前を見る手数で抑える。#1077 のレビュー）。名前ごとの分と段ごとの数え方は、実測と合う（#1077 のレビューの実測。`ComponentLoaderTest` の `heavyBagTypedExports` と同じ形、r = 1,000・d = 64 を wasm-tools の検証に通した。CPU 時間。Windows・Java 25、3 回の最小）: 包まない形は名前 n = 1・10・20・40 で 140・312・562・1,078 ms、1 段包んだ形は 93・328・546・1,078 ms、3 段包んだ形は 93・328・562・1,062 ms で、名前 1 つあたり約 26 ms（d × r = 6.4 万件。1 件あたり約 0.4 µs で、見積もりの 1 にそろう）。型を付けない n = 40 は 46〜62 ms。1 回分を超える分だけを足すこと（渡す側に共有がない形で 2 重に数えないこと。鎖 r = 1,000・d = 64 の `$CT` を n = 10 個 export するインスタンス型を付けた export 1 つの増分が約 2 × n × d × r で、3 倍にならない。入れ子の段も同じ）、同じ鎖を包んだ形の見積もりが export 1 つあたり 2 × d × n 増えること、r = 1,000・d = 64・K = 20 を検証の前に断ることは `ComponentLoaderTest` で確かめる。`Info.explicitDepth` の引き継ぎ（export し直したもの・alias で引いたもの・import の宣言で写したものと、引けない参照の代わり）も、深さ 2 以上の形で `ComponentLoaderTest` が確かめる。resource の型を `eq`・alias で引いただけの型（鎖）の宣言は、wasmparser が resource を定義しないので足さない（resource を含むかの `res` とは別にした。鎖の宣言を数えると、K=1 の形の見積もりが約 400 万になる）。同じ写し直しの中の重なりは 1 回。インスタンス化でできたインスタンス・alias で引いたインスタンス・import したコンポーネントのインスタンス化・入れ子のコンポーネントの export の alias の 4 つの形で、export の並びが写す件数（`explicitCost`）が引き継がれることは、`ComponentLoaderTest` で確かめる
- 見積もりそのものの手間: 写し直しの大きさをたどる手数（積んだ参照の数）を数え、見積もりの上限（既定 200 万）の 4 倍を超えたら、たどるのをやめて断る（メッセージは手数で断ったことを示し、途中までの見積もりの値は出さない）。写して作った型が C 個あり、どれも同じ N 個の宣言の連なりを参照する形は、写して作った型ごとにその連なりをたどり直すので C × N の手間になる（N = C = 20,000 の約 500 KB で CPU 30 秒以上、49,000 の 1.29 MB で 270 秒。main の見積もりは 30 ms）。見積もりは見張り（`LoadDeadline`）の外で動くので、時間ではなく手数で決定的に止める。手数は参照 1 本につき 1 で、積むのは足した宣言の大きさ（参照を 1 と数えたもの）の中の参照だけ（たどりの上限に届いた宣言の参照は積まない）なので、写し直しの見積もりにほぼ収まり、はみ出るのは入れ子の写して作った型がたどりの上限をまたぐ分だけ。そこで手数の上限を見積もりの上限の 4 倍にして、見積もりが上限に収まる形を手数で断らないようにした。はじめは参照を積むときと取り出すときの両方で数え、手数の上限を見積もりの上限と同じにしていたので、同じ型への参照が多い宣言（`(list u32)` への参照 5,000 個の tuple を 50 個の record で受けて eq で export するインスタンス型 5 つ。9 KB、見積もり約 125 万、検証は CPU 0.3 秒）を断っていた（#935 のレビュー）。`alias outer` の count は、入れ子の深さと比べずに読んだ値（Int.MAX_VALUE まで）で、深さを超える count は wasm-tools の検証が断るが、見積もりはその前に動く。添字空間を外にたどるのを count 回まわしていた（親が尽きた後も）ので、count = 0x7fffffff の alias 200 個・1.6 KB で、見積もりだけで CPU 17 秒かかった。外にたどるのは入れ子の深さまでにした（#935 のレビュー）
- 型の大きさ: wasmparser の `TypeInfo` にならい、参照している型の中までたどった大きさ（record のフィールド、variant の場合、関数の引数と結果、インスタンス型・コンポーネント型の import・export の型の大きさの合計など）。型の参照で掛け合わせられる（フィールド 1,000 個の record を 1,000 個のフィールドに持つ record は約 100 万）ので、宣言の数ではなく、添字空間をなぞって参照を引いて数える。引けないもの（入れ子のコンポーネントのインスタンスの export、core モジュールの引数など）は、それまでに見た型の大きさの最大とする（参照できる型はバイナリの中でそれより前に定義されているので、実際より小さくならない）。確認に足す大きさは 100 万で止めない展開した大きさなので、引けないものはその最大で数え、そこには core の型（モジュール型など）の大きさも含める（含めないと、モジュール型が最大のとき core モジュールの引数の確認が小さくなり、export 2,000 個のモジュール型を受ける引数 100 個 × 10 回の 40 KB を通していた。#935 のレビュー）。インスタンス化で作ったインスタンスの型は、そのコンポーネントの export だけの大きさ（import は引数で置き換わる。wasmparser もインスタンスの `TypeInfo` を export だけから作る。#751）。export し直したもの・インスタンスの export の alias で引いたもの・import したもの（コンポーネント型）のコンポーネントも同じで、export だけの型を引けないときは import も含めた型にする（大きい側）。型を付けた export（`(export "x" (instance $i) (instance (type $t)))`）は、wasmparser と同じく付けた型をその export の型とする（実物が同じ宣言を共有していても、付けた型は `(type (eq ..))` ごとに別の型のことがあるので、実物で数えると写し直しが小さくなる。#751 のレビュー）。wasmparser は大きさが 100 万（`MAX_WASM_TYPE_SIZE`）を超える型を定義のときに断るので、大きさは 100 万で止める（型の大きさの最大の記録と、型の中の宣言の大きさの合計）。ただし、型の確認のために足す大きさは、100 万で止めない展開した大きさにする。enum・flags の名前の数は wasmparser の型の大きさに入らず、型の確認は名前を1つずつ比べる（確認は覚えない）ので、名前の多い型を入れ子にすると、wasmparser が断らないまま確認の手間が 100 万を超える（名前 6,000 個の enum を 150 個ずつ 2 段の tuple にして、record で型を付けた export を確認する 80 KB で、見積もりは 100 万の上限未満のまま通り、検証は秒単位。#935 のレビュー）

引けない型を最大とするので、実際より大きい側にずれる。上限は 2,000,000（測定では 1 単位あたり 0.2〜3.5 マイクロ秒なので、最悪でも数秒）。上の N=2,000・k=100・M=100 は約 4,000 万で、N=200 のもの（約 400 万）も、record・関数型のものも上限を超えて断る。

実際のツールチェーンのコンポーネント（関数ごとに引数と export がある形。テストの「ツールチェーンが作る形」）は、見積もりが上限の 10 分の 1 未満に収まる。wac で合成した、インスタンスの引数が多いコンポーネントでは、余裕が小さい（#666 で確かめ、#751 で数え方を直した。ADR 0666 の「wac で合成した形」。インターフェース 20 個 × 20 段の合成で、見積もり約 183 万（#955・#963・#964 の後）に対し、実際の検証は CPU 0.5 秒）。合成の見積もりのほとんどは段ごとの引数の確認（引数 400 個 × 3,620）で、wasmparser が実際に毎回たどる分なので、割り引かない。写し直しの数え方を直した後も、写し直しだけで上限に近い形（フィールド 1,990 個の record を export するコンポーネントを 1,000 回インスタンス化。見積もり約 199 万）の検証は CPU 0.8 秒だった（Windows・Java 17、暖めた後）。見積もりにない形は、見張りが時間の上限で止める。#666 で探した形（core のインスタンス化の引数、resource と canon）は、どれも入力の大きさに比例するだけだった（ADR 0666）。ただし canon は、#955 のレビューで見つかった 3 つ目のたどり（lift・lower の `push_wasm_types` と、`realloc` がないときの `contains_ptr`、cm-async の `task.return`・stream と future の read・write）として、上の「型のたどり」に数える（`(import "f" (func (result $t17)))` 1 つに `(canon lower (func $f) (memory $m))` を 1 万個で約 52 億ノード。型のある case を共有して入れ子にした variant を引数に持つ関数の `canon lift` は、`realloc` を指定していても膨らむ。ソースを読んで確かめたもので、実測はしていない）。canon は入力の大きさに比例するだけ、とは言えない。ただし #935 のレビューで、インスタンス化も型の確認もなく見積もりが 0 のまま検証が秒単位になる形が 2 つ見つかった（宣言を共有して膨らむ tuple（17 段で展開約 52 万、宣言 18 個）を、入れ子のコンポーネントごとに関数の引数として import する形（入れ子 120 個・6 KB で CPU 3.9 秒）と、入れ子のコンポーネントから `alias outer` で何度も引く形（480 回・2 KB で 2.8 秒））。#955 で、上の「型のたどり」として見積もりに足した（どちらも検証の前に断る）。もう1つ、型を付けた export（コンポーネント）の確認は、渡す側の大きさしか数えていなかったので、受ける側の型の import が多いと、見積もりがごく小さいまま検証が時間の上限に届いた（import 4,000 個のコンポーネント型を付けた export が 5,000 個で、見積もり 5,000・検証は上限の 8 秒に当たって見張りが止めた。#935 のレビューで実測。#935 の退行ではなく main も同じ）。#963 で、付けた型の大きさを確認に足した（上の「型の確認」。export 1,000 個・73 KB の形は見積もりが 400 万を超え、検証の前に断る）。さらに、resource を多く export するインスタンスを、export の並びで作るインスタンス（`(instance (export "a0" (instance $i)) ...)`）で何度も export する形も、型の確認もインスタンス化もないので、見積もりがほぼ 0（import の宣言の写し直しの分だけ）のまま検証が時間の上限に届いた（`(sub resource)` 2,000 個のインスタンスを 499 回 export する並び 10 個・58 KB で CPU 5.0 秒、40 個・174 KB で上限の 8 秒に当たって見張りが止めた。見積もりは 4,001。#935 のレビューで実測。main も同じ）。#964 で、上の「resource のパスの写し」として見積もりに足した（並び 10 個は見積もり約 1,060 万で、検証の前に断る）。型の確認にも、#963 の後に残る形がある。コンポーネント型を入れ子にすると、wasmparser は段ごとに下の部分木を写し直してたどり直す（`component_type` は呼ばれるたびに新しい `Remapping` で渡す側の export を写し直し、`open_instance_type` は受ける側の export を 1 つごとに写し直す。写し直しは対応表が空でも型を全部たどる）ので、確認の手間は「段数 × 葉の大きさ」になるが、見積もりは付けた型の展開した大きさを 1 回しか数えない（`(func)` の export 2,000 個の型を 16 段包んだコンポーネント型を付けた export 240 個・約 33 KB で、見積もり約 194 万・検証は上限の 8 秒に当たって見張りが止めた。1 段なら 2.4 秒。インスタンス化の引数でも同じ。#963 のレビューで実測。main も同じ）。#1023 で見積もりに足す。
見つけたら、同じ方法で見積もりに足す。

### 関数の本体を除いた写しで検証する

wasm-tools の検証の時間は、ほとんどが core モジュールの関数の本体の検証で、大きさにほぼ比例した（下の測定）。関数の本体は、p1 と同じく Endive が読み込むとき（#263 の「パース → コンパイル」。#29 の一本道）に検証するので、wasm-tools には、関数の本体を `unreachable` だけにし、core モジュールのカスタム セクションを除いた写しを渡す。関数の数と型、import・export、テーブル・メモリ・グローバル・要素・データは元のままなので、コンポーネントとしての検証の結果は変わらない。関数の本体の誤りは、#262 の時点では見つからない（#263 で Endive が断る）。

見逃すのは関数の本体だけではない。写しが落とす・読まない、core モジュールの次の部分の誤りも、wasm-tools には届かない（変異ファジングで、`load` が通るのに元のバイナリは wasm-tools が断るものを調べた。19,500 個のうち `load` が通った 5,445 個で出たもの）:

- core モジュールのカスタム セクションの壊れ（「malformed UTF-8 encoding」「unexpected end-of-file」。写しが落とす）
- コードセクションの本体の後ろの余り（「trailing bytes at end of section」。`ModulePrescan` が見ず、写しが捨てる）

どれも実行されるバイトではないので、#262 の時点での害はない。ただし `LoadedComponent` を「wasm-tools の検証に通ったもの」として使う側（#263）が当てにできるのは、コンポーネントの層（型・import・export・canon・alias・インスタンス化）までで、core モジュールの中身は、元のバイト列を Endive が読んで初めて確かめられる。コンポーネントの層での食い違いと、`WasmLoadException` 以外の例外は、ファジングで 1 件も出なかった。

### 初期化とスレッド

- wasm-tools のモジュールは初めて使うときに1回だけ読む。初回の重い初期化（クラスの読み込み・初期化）は、時間の上限を測り始める前に `ComponentValidator.warmUp`（空のコンポーネントを1回検証する）で済ませる。初回の遅さで時間切れになり、失敗として覚えられないようにするため
- サーバーの起動時（`RuntimeSelfCheck`）には暖めない。コンポーネントを読まないサーバーの起動を遅くしないため
- 検証もパースも状態を持たず、どのスレッドから同時に呼んでもよい（呼び出しごとに WASI とインスタンスを作って閉じる）。重いので、コンパイル用のスレッド（#29・#37）から呼ぶ。メインスレッドと tick からは呼ばない

### import の確認（`ComponentImportPolicy`）

形だけを見る。インスタンスの型がホストの型に合うか（部分型か）の照合は、リンク（#263）の仕事。

- トップレベルの import の種類はインスタンスだけ（core モジュール・関数・値・型・コンポーネントは断る）
- 名前はインターフェースの名前（`<名前空間>:<パッケージ>/<インターフェース>[@<版>]`）。名前空間は `wasi` と `kibi` だけ
- `kibi:*` は版 `@0.1.0` の完全一致だけ（ADR 0073 の Q5-A）
- `wasi:*` は版 `@0.2.<n>`（pre-release・build なし）だけを受け、どの `0.2.<n>` も同じホストのインターフェースに写す（追記（#267）: ADR 0267）。`0.3.x` は #268
- core モジュールが、カーネルが予約したモジュール名 `kibi`（燃料 `kibi.fuel` と待機点 `kibi.async_*`。追記（#270）: コンポーネントでは挿入が共有のグローバル `kibi.fuel_global` を import する。ADR 0263）を自分で import していたら、ここで断る（燃料の計測をすり抜けたり、カーネルの状態を壊したりできるため。早く断るほうが理由が分かりやすい）

### wasm-tools を使い続ける（自前の検証にしない）

jar は約 5.5 MiB 増える（`wasm-tools-1.2.0.jar` 5,635,996 バイト、`wasi-1.2.0.jar` 59,028 バイト）。自前の検証（部分型・resource・Canonical ABI の型の検査。wasmparser の component の検証は数万行）を書く手間と、それを Component Model の変化に合わせて保つ手間に比べて小さいので、wasm-tools を使い続ける。Endive の `wasi` は、wasm-tools を動かすためだけに使う（プレイヤーのプログラムは今どおり自前の p1 で動かす。ADR 0261）。wasm-tools の推移的な依存の `zerofs`（仮想 FS）は validate で使わないので、同梱しない。

### 実行（exec）にはまだつながない

`Machine.beginExec` の読み込み（`Program.load*`・`ProgramCache`）は変えない。コンポーネントを exec したときは、`ModulePrescan` がヘッダーで見分けて、重い検証をせずにすぐ「Component Model のコンポーネントは、まだ実行できない」で断る（`NOEXEC`。exec の経路を通すテストは `ComponentExecTest`）。`Program` は #263 で扱った（`Program.component`）。`ProgramCache` は #687、保存データ（`ModuleSource`・スナップショットの節）は #269 で扱う。

追記（#687）: exec につないだ。`ModulePrescan` のコンポーネントの分岐は外し、`Program.loadExecutable` がヘッダーで見分けて `ComponentProgram.load` で読む（ADR 0263 の追記）。`Machine.loadedProgram` は `WasmTrapException`（`INTERRUPTED`）を `AGAIN` にする。

## 測定

Windows・Java 17（Gradle のテスト。温まっていない JVM）。

| 対象 | 時間 |
| --- | --- |
| 初回の暖め（`warmUp`。新しい JVM の最初の呼び出し。2回目は 0 ms） | 約 1.06 秒 |
| 空のコンポーネントの `load`（暖めた後の1回目 / 2回目以降） | 約 37 ms / 9 ms |
| lua.wasm（316 KiB）を core モジュールとして持つもの（本体ごと検証 / 本体を除く） | 約 120 ms / 約 20 ms |
| 15.4 MiB（関数 10 万個、データ 5 MiB）。core モジュールが大きいだけの形（本体ごと検証 / 本体を除く） | CPU 約 4.8〜5.0 秒 / 約 0.63〜0.82 秒 |
| 同じものを 4 スレッドで同時に（本体ごと / 本体を除く） | 4 本とも時間の上限（8 秒）を超えた / 4 本で約 1.0 秒 |

ヒープの増え方（15.4 MiB のもの、本体を除く）: 1 本で約 52 MiB、4 本同時で約 144 MiB。同時に動く検証はコンパイル用のスレッドの数までなので、その本数に比例する。

## 測っていないこと

- 実際のツールチェーンのコンポーネント（Rust の `wasm32-wasip2`・`wasm32-wasip3`）。ツールチェーンのものは #263 で用意して、読み込みと実行を確かめた（`ToolchainComponentTest`）。検証の時間はそれでは測っていない
- Component Model の仕様のテスト（component-model の `test/` の wast）の取り込み（#263 で取り込んだ。`ComponentSpecTest`。検証の時間はそれでは測っていない）
- Java 21（NeoForge）での測定と、製品の環境（jarJar で同梱した jar をモジュールとして読む）で検証器のクラスが読めること（製品のサーバーの起動は試していない）。同梱の漏れは `checkBundledLibraries` で確かめ、クラスが足りないときに `WasmLoadException` になることは単体テスト（`ComponentValidatorLinkageTest`）で確かめた（開発環境の GameTest は `additionalRuntimeClasspath` から読むので、jarJar の読み込みは確かめられない）。検証器はまだ実行（exec）からは呼ばれない（#687 でつなぐ）。開発環境の実行時クラスパスの配線は、GameTest `componentValidatorWorksOnServer`（両バージョン。`RuntimeSelfCheck.validatesComponent`）で確かめる
- 追記（#775）: 製品の jar（Jar-in-Jar で同梱し、FML がモジュールとして読む）で検証器・リンカー・`wasi:*` のホストのクラスが読めることは、両バージョンの `runJarGameTestServer`（GameTest `bundledLibrariesComeFromJarInJar` と、jar に入った GameTest 全部）で確かめた（ADR 0263 の「追記（#775）」）。ネイティブのツールチェーンのコンポーネントは、Rust ではなく wasi-sdk 34（C）の `wasm32-wasip2`・`wasm32-wasip3` で確かめた（`NativeToolchainComponentTest`。p2 の hello は読み込みから終了まで約 80〜140 ms。Java 17 の温まっていない JVM で、検証器の暖めを含み、実行ごとにばらつく。条件は ADR 0263 の「追記（#775）」）。検証の時間だけを分けては測っていない
