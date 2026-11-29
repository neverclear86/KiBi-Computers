# 0048: 全プロセスのメモリ合計の管理

- 状態: 採用
- Issue: #48（task）。前提: #39（RAM の上限）、#45（プロセスの生成。ADR 0045）、#362（サーバー全体の勘定）、#370・#407（RAM の数え方）、#408（`kibi:memory`）
- 番号は Issue 番号にそろえている

## 決めたこと（要約）

- RAM の勘定は 3 段（プロセス → マシン → サーバー全体）。どれも実行時だけのもので、保存しない（復元のときは数え直す。ADR 0082・0085）
- 上限を超えたときの振る舞いは、確保の種類ごとに下の表のとおり。**プロセスの生成が RAM で失敗したときは、子を `CRASHED` にし、コンソールにメモリ不足と出す**（spawn の戻り値は変えない）
- どの段で断ったかを記録し、サーバー全体で断ったときは、マシンの RAM の上限ではなく `server memory limit reached` と書く
- ABI（`kibi:memory` の `remaining`・`commit`、spawn の戻り値）、保存形式、公開 API は変えない

## 3 段の勘定

| 段 | 持ち主 | 上限 | 数えるもの |
| --- | --- | --- | --- |
| プロセス | `ProcessMemory`（プロセスのすべてのインスタンスで共有） | `MachineConfig.maxProcessMemoryBytes`（既定は RAM と同じ） | 線形メモリ（初めて書き込んだ 4 KiB の区画。#407）、テーブルの要素（#361）、GC のオブジェクト（struct・array。#939。下の「GC のオブジェクト」） |
| マシン（RAM） | `Machine.memoryAccount`（`MemoryAccount`） | `MachineConfig.memoryBytes`（RAM のパーツの合計。仮の値。#251） | マシンのすべてのプロセスの分と、`/tmp` の中身（ADR 0053） |
| サーバー全体 | `MachineScheduler.memoryAccount`（`MemoryAccount`） | `SchedulerConfig.totalMemoryBytes`（既定はヒープの最大値の半分。仮。#251） | すべてのマシンの分 |

- 確保は「プロセス → マシン → サーバー」の順に、それぞれ 1 回の CAS で数える。上の段で断られたら、下の段の分を戻す。返すときは全段から引く。カーネルロックは使わない（`memory.grow` と初めての書き込みは、プロセスのスレッドからロックを持たずに来る）。段ごとに別の CAS なので、段の途中でスタックが尽きると、片方の段だけ数えたまま抜けてずれる（サーバー全体の勘定はサーバーを止めるまで戻らない）。そこで、ゲストのどの深さからでも入る確保の入口（`ProcessMemory.tryReserve`・`tryReserveBytes`）で、何も数えないうちにスタックの余裕を確かめる（`StackHeadroom.MEMORY_ACCOUNT_FRAMES`、32 段。ADR 0043。#856）。足りなければ何も数えずに `StackOverflowError` を投げ、プロセスだけが `call stack exhausted` で終わる。通れば、3 段の CAS・断られたときの戻し・呼び手の後処理は、確かめた余裕の中で動く。返す側では確かめない。この入口はホストの関数の本体からも入るので、包みの確かめを通った後に本体の途中で断られる深さがあるが、何も数えずに終わる（ADR 0043）。`/tmp`（`TmpFileSystem`）は `ProcessMemory` を通らずマシンの `MemoryAccount`（マシン → サーバー全体の 2 段）を直接呼ぶので、この確かめで覆えない。そこで `/tmp` の変える操作の入口で、同じ形の確かめ（32 段の `TMPFS_FRAMES`）を何も変える前に 1 回行う（#883。ADR 0053）。数える順を入れ替えたり、プロセスの終わりに残りから上の段を直したりはしない（どの段までずれたかが残りから分からず、断った段の記録も変わる）
- 合計はプロセスを走査して求めない（カウンターを持つだけ）。tick ごとの集計もしない。1,000 台規模でも、待っているだけの台には負荷を足さない
- 解放しても減らさない（最高値）。プロセスが終わったときにまとめて返す（#370）。OS や init も同じ枠で数える

## 上限を超えたとき

| 確保 | 断ったときの振る舞い | コンソール |
| --- | --- | --- |
| 線形メモリへの初めての書き込み | トラップ（`OUT_OF_MEMORY`） | `crashed: out of memory (RAM limit 128 KiB)` |
| `memory.grow` | -1（増やした範囲の端の区画を数えられないとき） | その後に異常終了したら `(memory.grow was refused: out of memory, RAM limit 128 KiB)` を添える |
| `kibi:memory` の `commit` | false | 同上（`kibi:memory commit was refused`） |
| `table.grow` | -1 | 添えない（下の「決めないこと」） |
| GC のオブジェクトを作る命令（`struct.new*`・`array.new*`。#939） | 作る前にトラップ（`OUT_OF_MEMORY`） | `crashed: out of memory (RAM limit 128 KiB)` |
| `/tmp` への書き込み | `NOSPC`（書けた分があれば短い書き込み） | なし |
| プロセスの生成（最初のインスタンス。テーブルの最初の要素、定数式が作る GC のオブジェクトなど） | 子が `CRASHED` | `crashed: cannot instantiate module (out of memory, RAM limit 128 KiB)` |
| 実行中に作る 2 つ目以降のインスタンス（`ProcessContext.instantiate`） | `WasmLinkException`（ABI 層が扱える） | そのまま異常終了したら、生成と同じ文 |

- `RAM limit` に書くのは、プロセスが数えられる上限（プロセスの上限とマシンの RAM のうち小さい方）
- **サーバー全体の勘定で断ったとき**は、`RAM limit ...` の代わりに `server memory limit reached` と書く（例: `out of memory (server memory limit reached)`、`cannot instantiate module (out of memory, server memory limit reached)`）。マシンの RAM には余裕があるので、RAM の上限を書くと誤解を招く
- どの段で断ったかは、`ProcessMemory.lastRefusal`（最後に断った段）に記録する。マシンの勘定はプロセスで共有するので、記録はプロセスの側に置く。断ったときだけ書くので、確保の速い経路には何も足さない
  - トラップとインスタンスの生成の失敗は、断った直後に同じスレッドで読むので、`lastRefusal` で決める
  - `memory.grow`・`commit` の注記は、異常終了したときに後から書くので、`lastRefusal` を読むと後の別の確保（注記を付けない `table.grow` など）で上書きされた段になる。そこで、grow・commit を断った直後に、そのときの `lastRefusal` を `ProcessRuntime.memoryGrowRefusal`・`memoryCommitRefusal` に写し、注記はそれぞれの段で書く
  - grow と commit を違う段で断ったときは、別々に書く（例: `memory.grow was refused: out of memory, server memory limit reached; kibi:memory commit was refused: out of memory, RAM limit 128 KiB`）。同じ段なら、これまでどおり 1 つにまとめる
- `kibi:memory` の `remaining` は、プロセスの上限とマシンの RAM のうち小さい方の残りで、サーバー全体は入れない（#408 のまま）。`commit` の `keep` もサーバー全体にはかけない

## GC のオブジェクト（#939）

GC の提案の struct・array（#891 で p1 の製品の経路で動くようになった）は、Endive が JVM のヒープに `long[]`（参照の値ならさらに `Object[]`）で作り、線形メモリ・テーブルの包みを通らない。そこで、作る前にバイト数を見積もってプロセスの勘定（`ProcessMemory`。テーブルと同じ `WasmInstanceConfig.tableBudget`）に数え、断られたら Endive に作らせずにトラップで止める（失敗した確保は数えない。#335 と同じ）。

- **数える口**: 燃料の計測コードの挿入（`FuelInjector`。ADR 0028）が、オブジェクトを作る命令の前に、隠した import `kibi.gc_alloc(i64 バイト数)` の呼び出しを足す（作る命令を持つモジュールにだけ足す。型は燃料の `kibi.fuel` と同じ `(i64) -> (i64)` で、戻り値は捨てる）。ホスト（`EndiveRuntime` の `GcAllocations`）が `ProcessMemory.tryReserveBytes` で数える（入口のスタックの確かめもそこで通る）。数えられなければ `WasmTrapKind.OUT_OF_MEMORY` のトラップで、コンソールの文は線形メモリへの書き込みと同じ。プレイヤーのプログラムは `kibi.gc_alloc` を import できない（挿入が予約名として断る）ので、負の値で勘定を減らすことはできない（ホストも負の値を断る）
- **見積もり（`GcCosts`。仮の値で、確定は #251）**: JVM の大きさで数える（WASM の大きさで数えると、i8 の配列を 8 倍少なく数える）。オブジェクト 1 つに 64 バイト（包みと配列 2 本のヘッダー）、struct のフィールドと配列の要素は、型に関係なく 16（`long` と参照）。長さは i32 を符号なしで読む（2^31 以上は必ず上限を超えるので、Endive に負の長さが届かない）
  - 参照でない要素の配列も 16 にする: Endive は struct と、定数式・`array.new_elem` で作る配列にはいつも `long[]` と `Object[]` の両方を作る。関数の本体で作る参照でない要素の配列は `long[]` だけだが、コンパイルありの経路の `array.copy` は、コピー元が `Object[]` を持つと、コピー先にも全長の `Object[]` を後から作る（`WasmArray.setRef`。コピーした長さではなく、コピー先の全長）。コピー先の全長は命令から分からず、別のインスタンスから渡された配列にも起きるので、作るときに両方の分を数えておく（参照でない要素の配列を最大 2 倍多めに数える）
  - i31ref: Endive は `ref.i31` のたびに `WasmI31Ref`（16 バイトと見込む）を作る。作るたびには数えず（数えると、i31ref を作っては捨てるプログラムが累計で RAM の上限に届く）、i31ref を入れられる場所（ヒープ型が any・eq・i31 と、`extern.convert_any` が i31ref をそのまま渡す extern）のフィールド・配列の要素・テーブルの要素に、1 つにつき 16 を足す。具体的な型（`(ref $t)`）・struct・array・func の場所には足さない。定数式（グローバルの初期値・要素の項目）の `ref.i31` は、その場で 1 つ数える（要素の項目の分は、上の「項目 1 つの最大」に入る）。ローカル変数・スタック・グローバルに置いた i31ref は数えない（数に上限がある）
  - 長さで決まるもの（`array.new`・`array.new_default`・`array.new_data`・`array.new_elem`）は「要素 1 つ × 長さ + 64」を実行時に計算して渡し、命令だけで決まるもの（`struct.new`・`struct.new_default`・`array.new_fixed`）は定数を渡す
  - 要素セグメントの式が作るオブジェクト（パッシブの要素は、`table.init`・`array.new_elem`・`array.init_elem` で使うたびに評価し直される）は、セグメントごとの項目 1 つの最大 × 使う数を、その命令の前に数える
  - インスタンスを作るときに評価する定数式（グローバルの初期値、アクティブの要素の式）の分は、読み込みのときに合計を出し（`ProgramCache` が共有する）、Endive にインスタンスを作らせる前に数える。断られたら `cannot instantiate module (out of memory, ...)`（作りかけの分は返す）。配列の長さを読み込みのときに決められない定数式（import したグローバルから読むなど）は、読み込みで断る
- **返すのは、インスタンスを閉じたとき**（作るのに失敗したときも）。オブジェクトが GC で要らなくなっても返さない（上の「解放しても減らさない（最高値）」と同じ）。GC のオブジェクトは状態の保存をまたがない（#891。`captureState` が断る）ので、作り直したインスタンスは 0 から数え直しても正しい
  - **制約**: 一時的なオブジェクトを作り続けるプログラム（GC のある言語の多く）は、生きている量が小さくても、累計で RAM の上限に届いて止まる。生きている量で数え直す方式は別の Issue（#1002）にした
  - `Cleaner`・`PhantomReference` でオブジェクトの解放を追う形は採らなかった。参照の処理が全台の GC の停止に乗って TPS に響き、勘定もサーバーの GC の時機で変わって決まらなくなるため
- **1,000 台規模の負荷**: 確保のたびに 3 段の CAS を回さないよう、インスタンスごとにホストの側で 64 KiB ずつ前借りし（`WasmTableBudget.tryPrefetchBytes`。断られても `lastRefusal` を書かない）、前借りできなければ要る分だけを数える。前借りの残りはプロセスの勘定に入る（`kibi:memory` の `remaining` から見ると、インスタンスごとに最大 64 KiB 早く減る）。WASM のグローバルには置かない（状態の保存が可変のグローバルを写すので、戻したときに勘定と食い違う）。tick ごとの処理と、待っているだけの台のコストは増えない
- 閉じた後の確保は数えない（kill などで `close()` と確保が別のスレッドで重なっても、二度と返らない分を作らない。`BudgetedTable` と同じ）
- **検証の手間の上限（#1009）**: Endive 1.2.0 の検証は、`struct.new`・`struct.new_default` 1 つごとに型の全フィールドを、`array.new_fixed` 1 つごとに即値の数だけオペランドを確かめる（届かない場所でも）。型の大きさにも即値にも上限がないので、数百 KB のモジュールで検証を何時間にも延ばせ、検証は途中で止められない（`LoadDeadline` の確かめは検証の後）。そこで、Endive の parse に入る前の構造の確認（`ModulePrescan`。燃料ありの読み込み・燃料なしの読み込み・コンポーネントの core モジュールの全部が通る）で、次を断る（どれも `ModuleLimits` の仮の値。確定は #251）
  - struct の型 1 つのフィールドの数（10,000）と、全部の struct の型のフィールドの数の合計（10^6）。型の数（10^5）は、rec グループの中の型も 1 つずつ数える
  - 型 1 つの親の型の数は 1 つまで（WebAssembly の仕様（GC）の決まり。Endive 1.2.0 は 2 つ以上も断らず、親の数だけ型の検証・`SubType.hashCode()`・`ValType.heapTypeSubtype`（親が 2 つずつの深さ n の鎖では 1 回の比較が 2^n 回の再帰になる）が走るので、仕様どおり断る。これで array の型と `hashCode()` の大きさも決まる）
  - Endive 1.2.0 が検証の中で `ValType.resolve` を呼ぶ場所は `Validator.valType(long)`（型つきの `select`・`getReturns` のブロックの型）と `Validator.valType(opcode, typeIdx)`（`ref.null`・`ref.func`・struct と array の命令・`br_on_*`・`ref.as_non_null`）の 2 つだけ。Endive を上げたら `.resolve(` と `valType(` を grep し直して、この一覧と `ModulePrescan` の数え方を合わせる
  - `array.new_fixed` 1 つの要素の数（10,000。V8・Endive の `WasmLimits` と同じ値）
  - 関数の本体と全部の定数式（グローバルの初期値、要素の式と offset、データの offset、テーブルの初期値）の、具体的な struct の型を使う命令の型のフィールドの数と、`array.new_fixed` の要素の数の合計（10^6）。Endive は `struct.new` でフィールドを 1 つずつ確かめるほか、具体的な型を指す参照の型を作るたびに参照先の `SubType.hashCode()`（struct なら全フィールドの走査）を取り直すので、型を名指しする命令（`struct.new`・`struct.new_default`・`struct.get`・`struct.get_s`・`struct.get_u`・`struct.set`・`ref.null`・`ref.test`・`ref.cast`。`br_on_cast`・`br_on_cast_fail` は 1 つ目の型を 2 回と 2 つ目の型を 1 回）と、値の型を即値に持つ命令（型つきの `select`、ブロックの型が値の型の `block`・`loop`・`if`・`try_table`。Endive の `getReturns` が `ValType.resolve` する。parse はブロックの型を resolve しない）の長い形の `(ref null? 具体的な型)` は、その型のフィールドの数（短い形の抽象の型は、型の番号が 0 でも Endive が resolve しないので 0）、スタックの型を作り直す命令（`ref.as_non_null`・`br_on_null`・`br_on_non_null`。即値がない）はいちばん大きな struct の型のフィールドの数で数える。array の型は大きさが決まっているので数えない（関数の型は #1038）。正しいモジュールなら検証 1 回で約 0.15 秒（読み込みで最大 4 回走る）、オペランドが足りない正しくないモジュールなら 1 回目で断るが約 1.3 秒・800 MB のヒープを使う
  - GC の型（struct・array）がないモジュール（lua.wasm、標準 OS、wasi-sdk のコンポーネント）は、型のセクションを読むだけで、命令は見ない。ある場合は、Endive の検証なしの parse（型・テーブル・グローバル・要素・コード・データのセクションだけ）で命令を読んで数える（parse に失敗するものは通し、後のランタイムの parse がいつもの理由で断る）
  - 挿入の側（`GcPlan`）も、struct の型ごとのバイト数を最初の 1 回だけ計算して覚える（命令ごとに全フィールドを走査しない）。挿入の出力は変わらない（`Instrumentation.VERSION` は上げない）
  - 上限を超える GC のプログラムを動かしていた保存データは、戻すときの読み込みで断られる（保存形式は変わらない）
  - この予算が抑えるのは Endive の検証の手間だけ。検証の後のコンパイル（`MachineFactoryCompiler`。`Emitters.valType` が `resolve` する）と `WasmAnalyzer` には、予算が 0 と数えるふつうの命令（`drop`・`local.tee`・`select`・`ref.is_null`・値を運ぶ分岐・`table.get`・`table.set`・`table.grow`・`table.fill`）で、同じ「struct の型の大きさ × 命令の数」の手間が残る（10,000 フィールドの struct で `local.get; drop` を 2 万回並べた 80 KB のモジュールのコンパイルが約 3.4 秒。#1079 で扱う）。parse の中の `ValType.resolve` は #1042、関数の型とサブタイプの鎖は #1038

## プロセスの生成が RAM で失敗したとき

spawn（`kibi:process spawn`・`Machine.exec`）は、読み込み（コンパイル）が終わるまでしか待たない（ADR 0074）。インスタンスは子のスレッドが作るので、RAM の不足はその後で分かる。

- 子は `CRASHED` で終わり、親は終了待ち（`status`）で `crashed` を見る。spawn の戻り値（ok と pid）は変えない
- 判定: `WasmLinkException` で終わり、かつ、失敗した core インスタンスを作る前後で断った回数（`ProcessMemory.refusalCount`）が増えたこと。
  最初のインスタンス（`load`）、コンポーネントの各 core インスタンス（`loadComponent`。作り始めるたびに数え直す）、実行中に作る 2 つ目以降（`ProcessContext.instantiate`）のどれも同じ
  - 「それまでに一度でも断ったか」では見ない。コンポーネントは core インスタンスを順に作り、先に作ったものの start 関数が `memory.grow` などを断って続行した後に、別の理由で後のインスタンスが作れないことがあるため
- RAM と関係のない失敗（import がない、型が違う、start 関数のトラップ）には、メモリ不足と書かない。前に別の確保を断っていても、判定は作る前後の回数で見るので混ざらない
- 作りかけのインスタンスのメモリ・テーブルの分は、全段に返る（ランタイムが失敗のときもまとめて返す。#318）。スタックの底の近くの `ctx.instantiate` では、その返す道（と作り終えた後に `rt.instances` へつなぐまで）を、入口の確かめ（`StackHeadroom.INSTANTIATE_FRAMES`。#884）でまかなう
- init（pid 1）でも同じ文が `kibi: init crashed: ...` に出る

### 採らなかったもの

- spawn を、子のインスタンスができるまで待たせる / 生成の前に残りを比べて spawn で `no-memory` を返す: ABI（ADR 0074 の spawn の返すエラー）と待機点の保存に関わる。事前の確認は競合で必ずすり抜けるので、子の `CRASHED` の経路は残る
- 宣言したページ数で事前に予約する: #370 の数え方（書いた区画だけ）に反し、小さい RAM で Lua が起動しなくなる
  - これは区画（4 KiB）を予約しないということで、線形メモリの区画の表（1 ページ 128 バイト。#753 の追記）を数えることとは別。表は区画の 1/512 なので、小さい RAM でも起動を妨げない

## 決めないこと

- `table.grow` を断った後の異常終了に、メモリ不足の注記を添えること（今は `memory.grow`・`commit` だけ）
- RAM・サーバー全体の上限の最終値: #251・#20・#123
- インスタンスをまたぐ燃料と上限の残り: #270
  - 追記（#270）: 線形メモリ・テーブルは、core インスタンスごとに同じ `ProcessMemory` に数える（#263 から）。#270 で、コンポーネントの core インスタンス 1 つあたりの固定費（`CORE_INSTANCE_OVERHEAD_BYTES`。仮に 4 KiB、確定は #251）を、作る前に 3 段に数えるようにした（断られたら作れず、メモリ不足と出る）。返すのはプロセスの終わりにまとめて。p1 の単体のモジュールには数えない。ホスト側の一時的な確保（lift した値）と、線形メモリのページの表は #753 に残す
  - 追記（#753）: 線形メモリの区画の表（`WrittenPagesMemory` が 4 KiB の区画ごとに持つ参照）を、1 ページあたり `TABLE_BYTES_PER_PAGE`（区画 16 個 × 参照 8 バイト = 128 バイト。テーブルの要素の見積もり #361 と同じく圧縮しない参照の前提。仮の値で、確定は #251）で 3 段に数える。p1 とコンポーネントで同じ規則。
  - 追記（#777）: p2 のコンポーネントの `kibi:computer/memory` の `commit` も、p1 と同じ `ProcessContext.commitMemory` を通り、同じ `ProcessMemory` に数える。区画を数えるメモリは lower した `commit` を import した core インスタンスの線形メモリ。RAM の上限で断ったら `memoryCommitRefusal` に残し、異常終了の理由に添える（p1 と同じ文。ADR 0777）
    - 作るとき: 最初のページ数の分を、作る前に数える。断られたら作れず（`WasmLinkException`）、メモリ不足（`cannot instantiate module (out of memory, …)`）と出る。追記（#946）: 数えた後に表の確保（`OutOfMemoryError` など）や、作ったメモリを閉じるときに返す相手としての登録が失敗したら、数えた分を返してから同じ例外を投げ直す（数える順番は変えない。先に確保すると、断られる道でも最大 2^20 要素の表を作って捨てることになる）。テーブル・ページ数で数えるメモリの登録も同じ。
    - `memory.grow`: 増やしたページ数の分を、増やした所の端の区画と 1 回の CAS で一緒に数える（片方だけ数えた状態を作らない）。断られたら今までどおり -1 と `onGrowRefused`。カーネルロックは使わない（メモリのモニターの中で数え、閉じた後は数えない）。
    - 戻すとき（`restorePages`）: 増やしたページ数の分だけ数える（端の区画は写しから `restoreChunk` で数える）。生きている間の勘定と、戻した後の勘定は同じになる。断られたら戻せず `NO_MEMORY`。
    - 返すのは、区画の分と一緒にインスタンスを閉じるとき。区画の数（`writtenChunks`・`countedBytes`。保存・計測で使う）には混ぜない。
    - 数えないもの: 保存のために作る `parked` の表（保存の待機点で作り、そこでは断れない。保存できるのは p1 だけ）と、grow のときに古い表と新しい表が一瞬並ぶ分（一時的なもの）。テスト用のダミー（`FakeMemory`）は表を数えない。
  - 追記（#753）: lift・lower の一時的な値（ホストの JVM ヒープ）は、RAM の 3 段には数えない。この勘定は解放しても減らない最高値なので、大きな呼び出し 1 回（最大 16 MiB）がプロセスの終わりまで RAM を引き、今は通る小さい RAM の呼び出しがメモリ不足になるため。代わりに、ホストが同時に持つ量を 1 段分に抑える（ADR 0264「予算」の追記）
