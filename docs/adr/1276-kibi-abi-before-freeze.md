# 1276: 凍結の前の `kibi:*` の ABI の改訂

- 状態: 採用（WIT の案の全文は、2026-12-26 に PR #1360 でオーナーが承認した）
- Issue: #1276（U2）。方針は 2026-12-24 のオーナーの回答（`docs/design/foundation-review.md` の質問 2 の 10 項目と、原則 9・19・20）
- **今の決まり**: 互換の規則・値の規則・上限は [`docs/design/kibi-abi.md`](../design/kibi-abi.md)（読み書き・iovec の数・乱数の 1 回の上限は [`docs/design/resources.md`](../design/resources.md)）。型と関数の形は WIT（`core/src/main/wit/`）と、まだ入れていない分の案（`core/src/main/wit-draft/v0.1/`）
- 注記（#1293）: 下の担当の表の #1293 の分（`value`）は `core/src/main/wit/` に入った。任せた `none` の扱いなどは [ADR 1293](1293-structured-values.md) で決めた
- 番号は Issue 番号にそろえている

## 問題

- v0.1.0 で `kibi:*` を公開すると、今ある型は変えられなくなる。p2 はリンクのときに record・variant・enum・flags の名前の並びの一致を求め（`CanonType` の `sameShape`）、p1 は core の関数型しか見ないので、retptr の先の配置が変わると気づけずに値が化ける。
- それなのに、公開の後にどう育てるかの規則がなく、足りないと分かっている形（グループ、落ちた理由、入れ子の値、デバイスの面など）が残っていた。別々に直すと、同じ所を何度も壊す。

## 決定

公開の前の改訂を 1 回にまとめ、案の全文を `core/src/main/wit-draft/v0.1/` に置く。実装は下の「担当」の Issue が分けて行う。版は `@0.1.0` のまま、`error-code` は変えない。case と欄は、すべて末尾に足す。

### 1. プロセスグループと端末（#1277・#1278）

- `spawn-options.group`（`inherit`・`new-group`・`new-foreground(fd)`・`join(番号)`）、`process-info.group`、`new-group`、`kill-group` を足す。グループの番号は先頭の pid。使用中のグループの番号は新しい pid に使わない。
- `new-foreground` は、子を表に入れるのと同じロックの中で前景も渡す。別の関数で渡すと、子の最初の `set-mode` が断られる競合が残る。
- `spawn-group` は `option` で包まず、`inherit` を case に持つ variant にする。`spawn-with-handles` の平らな引数がちょうど 16 個（Canonical ABI の上限）になり、1 つでも増えると引数がポインタ渡しに変わるため。
- 端末から読む・モードを変えるのは、前景グループの者か、前景が空のときだけ。`get-foreground`・`set-foreground` は型を変えずに、pid でなくグループの番号を扱う。
- **`set-foreground` は誰でも呼べるままにする。** シェルは、自分が前景でない時に、終わった子から前景を取り戻す。マシンの中では権限を分けない（原則 6）。「端末を変えてよいのは前面の組だけ」は、モードと読みの話。
- `kill-group` は init を飛ばす。init しかいなければ `not-permitted`。全員が無視していても成功（`kill-pid` と同じ）。
- セッションとジョブ制御（Ctrl+Z・fg・bg）は入れない。

### 2. シグナルと終わり方（#1277・#1329・#1330）

- `signal` に `hangup`・`stop`・`continue`・`user1`・`user2`、`process-state` に `stopped` を、番号だけ先に取る。送っても `set-signal-ignored` に渡しても `not-supported`。`stopped` は今は返らない。
- `crashed` に `crash-info`（`reason` と `memory-refused`）を持たせる。`memory-refused` は「終わる前に RAM の確保を断られたことがある」印。C・Zig・Rust は、断られた後に別のトラップで落ちるので、`reason` だけでは `trap` にしか見えない。`exit-status` は 8 バイトのまま。
- `killed(none)` は「シグナルでなくカーネルが止めた」。マシンの停止と、保存できずに失われたものを含む。
- 無視しているシグナルが届いたら、そのプロセス自身のキューのうち `signal` を受けるものに 1 件入れる。関数も保留ビットも足さない。キューがなければ今までどおり何も起きない。

### 3. 値（#1293）

- `kibi:kernel/types` に `value` を 1 つ置き、`event-value` とデバイスの `value` をこれにそろえる。`array(n)`・`table(n)` は見出しで、中身を続けて平らに並べる（WIT は再帰する型を書けない）。`list`・`map` は WIT の予約語なので使わない。
- 配列は、キーが 1..n の表と同じ値とする。Lua の表には区別がなく、区別すると `{[1], [2]}` と `{[1], [3]}` で受け取り方が変わる。
- イベントにも `none` が載る。今はカーネルが `none` を抜くので、後ろの値の位置がずれている。代わりに、イベントの値の判別子が 1 つずつずれる（`integer` は 0 → 1）。

### 4. デバイス（#1294）

- `device-info.attributes`（今のキーは `side` だけ。`interface` は名前を予約し、中身は #156）、`method-info.effect`、`device.describe`、`call-error.interrupted` を足す。
- 「実行したか」を `call-error` の case で分ける。今は、実行した**後**に結果が大きすぎると `kernel(too-big)` が返り（`DeviceDispatcher` の `checkResult` と、後で返す呼び出しの `complete`）、この分け方に合わない。#1293 で `failed` に変えることを前提にする。
- 効果の種類は後から足せない。宣言がないもの・当てはまらないものは、安全な側の `non-idempotent` で受ける。

### 5. 入力（#1331）

- 打った文字の `text-entered` と、貼り付けの `text-pasted` を足す。
- 前景に絞るのは「その端末に入力をつないだデバイス」のイベントだけ。デバイスの種類では決めない。端末につながっていない画面のタッチと、他 MOD のイベントは同報のまま（絞ると、後ろで動く表示盤が作れない）。

### 6. 時刻とカーソル（#1332）

- `clock.world-day-ticks`（寝る・`/time set` で飛ぶ昼夜の時刻）と `tty.get-cursor` を足す。
- `get-cursor` は、文字カーソルの位置を待たずに返す。いつも画面の左上から数える（原点モードの間は、`ESC[6n` だけが行をスクロール範囲の上端から数える）。画面を一度もつないでいない台では `no-device`。

### 7. 1 回の上限と WASI p1 の 2 つの動き（#1268・#1280・#1202）

- 上限の値は設計書の表（読み書き・iovec の数・乱数は `docs/design/resources.md` の「1 回の上限」、ほかは `docs/design/kibi-abi.md` の 5 節）。途中で止められない 1 回の仕事に上限がないと、安い呼び出しで 57〜288 ms を取られる（測定は #1268・#1280）。
- パスの 128 段は、ホストのディスクの中だけに掛け、マウントの根から数える。費用が掛かるのはその段だけで、絶対パスで数えると、同じディスクがマウントの位置によって通ったり通らなかったりする。
- `fd_renumber` の閉じた番号への付け替えは `BADF`。`kibi:io/fd.dup-to` は閉じた先を許すまま。
- 書く権利なしの `TRUNC` を通す。検査は p1・p2 が共有する `Vfs.open` にあるので、p2 の `open-at` も同じになる（ADR 1183）。`Vfs` の `ROFS` の検査は `write` だけでなく `truncate` も見る（#1202 で入れた）。そうしないと、読み取り専用のマウントの中身を消せてしまう。

### 8. p3 の仮置きと版（#1328）

- 動かしていない `*-async` の 5 つと `world imports-p3` を `kibi:*` から外す（`wit-draft/p3/` に移す）。凍らせると、試していない形を守ることになる。#266 が、実際に動かしてから戻す。
- ホストは 0.1 系を n を問わず受ける。最初に配る MOD が `@0.1.0` しか受けないと、後で n を上げたとき、配った古い MOD は直せない。
- 公開の後は足すだけにする。形を閉じるのは #1335 で、GPU・在庫・ロボット・通信で使った後。先に閉じると、不足が見つかった PR が自分たちのテストで落ちる。

### 9. spawn の新しい設定の出し方

`spawn-options` に欄を足すと、`spawn` を使う p2 のプログラムがすべて動かなくなる。後から設定を足すときは、設定を足していく resource を新しく作る。形の例（使う機能がないので、案には入れない）:

```wit
resource spawn-builder {
    create: static func(path: string, options: spawn-options) -> spawn-builder;
    set-memory-limit: func(bytes: u64) -> result<_, error-code>;   // 設定ごとに関数を足す
    spawn: func() -> result<process, error-code>;
}
```

## 配置（Canonical ABI）の変化

| 型・関数 | 今 → 案 |
| --- | --- |
| `exit-status` | 8 バイトのまま（`crash-info` は 2 バイト） |
| `process-info` | 28 → 32 バイト（`group` は @28） |
| `value` | 16 バイトのまま。イベントの値は判別子が 1 つずれる |
| `device-info` | 16 → 24 バイト |
| `method-info`・`call-error` | 12 バイトのまま |
| `spawn` の平らな引数 | 12 → 14 個 |
| `spawn-with-handles` の平らな引数 | 14 → 16 個（上限ちょうど） |

p1 に足す import は、ADR 0073 の規則のとおり: `new-group () -> i32`、`kill-group (group, sig, ret_ptr)`、`get-cursor (fd, ret_ptr)`、`world-day-ticks () -> i64`、`[method]device.describe (self, ptr, len, ret_ptr)`（`cabi_realloc` が要る）。

保存形式と公開 API（`pro.ikili.kibicomputers.api`）は、この ADR では変えない。後続の Issue が、承認の範囲で足す。

## 閉じた型の見直し

公開すると変えられない型を 1 つずつ見て、「今足す」か「後から関数で足せる」かを決めた。

### 今ある 27 型

| 型 | 足しそうな物 | 判断 | 理由 |
| --- | --- | --- | --- |
| kernel `error-code` | 新しい失敗 | 足さない | p1 の errno と 1 対 1。今の 76 個から選ぶ |
| kernel `event-value` | 配列・表 | 消す | `value` にそろえる |
| kernel `event` | 時刻 | 足さない | 要る種類だけ、値の末尾に足せる |
| kernel `event-batch` | 続きがある印 | 足さない | もう一度 `take` すれば分かる |
| process `signal` | 一時停止・再開・端末切れ・自由な用途 | **今足す**（5 個） | case は後から足せない |
| process `exit-status` | 落ちた理由 | **今足す**（`crash-info`） | 親が理由で動きを変える（#1233） |
| process `process-state` | 一時停止中 | **今足す**（`stopped`） | `stop` と組で要る |
| process `process-info` | グループ、メモリ量、CPU 時間 | **グループだけ今足す** | 残りは、pid を渡す関数で後から足せる |
| process `fd-source` | 新しい渡し方 | 足さない | 後から spawn の resource で |
| process `fd-assign` | 権利の指定 | 足さない | 同上 |
| process `spawn-options` | グループ、上限、優先度 | **グループだけ今足す** | 残りは spawn の resource で |
| process `handle-source` | ソケットなど | 足さない | 後から spawn の resource で |
| process `handle-assign` | 権利の指定 | 足さない | 同上 |
| io `pipe-ends` | — | 足さない | 端は 2 つ。大きさの指定は、別の `create` で |
| io `mode`（flags） | 貼り付け・矢印のモード | 足さない | 端末の制御列で扱う（#1337）。要るなら別の関数で |
| io `size` | 画素の大きさ | 足さない | 別の関数で |
| fs `fs-kind` | ネットワークなど | **今足す**（`other`） | 後から増える種類の受け皿。中身は `source` で見分ける |
| fs `fs-usage` | 予約した量など | 足さない | `source` か位置を渡す関数で |
| fs `mount-info` | マウントの設定 | 足さない | 同上 |
| fs `disk-info` | ラベル | 足さない | `source` を渡す関数で |
| computer `access-state` | — | 足さない | 持ち主の有無と「読めない」で尽きる。役割は別の関数で |
| computer `player` | — | 足さない | 名前と UUID で足りる |
| computer `access-info` | 役割、期限 | 足さない | 別の関数で |
| device `value` | 配列・表 | **今足す** | 一覧を 1 回で返せない |
| device `device-info` | 面、標準の型 | **今足す**（`attributes`） | 以後はキーで増やせる |
| device `method-info` | 効果、説明、署名 | **効果だけ今足す** | 説明と署名は `describe` の文 |
| device `call-error` | 中断 | **今足す**（`interrupted`） | 今は文の一致でしか見分けられない |

### 新しい 5 型

| 型 | 足しそうな物 | 判断 | 理由 |
| --- | --- | --- | --- |
| process `crash-reason` | 新しい理由 | `other` を置く | 後から増える理由は `other` で受け、詳しくは別の関数で |
| process `crash-info` | 番地、文 | 足さない | 別の関数で |
| process `spawn-group` | セッション | 足さない | spawn の resource で |
| io `cursor-position` | 形、表示の有無 | 足さない | 別の関数で |
| device `method-effect` | 別の種類 | 足さない | 当てはまらないものは `non-idempotent` で受ける |

## 案の寿命

1. 案は、オーナーが承認した全文のまま置く。**部分的には消さない。** 6 パッケージがそろっているので、いつでも案どうしだけで解析できる。
2. 各 Issue は、`src/main/wit` の自分の担当分を案の形に合わせる。案は触らない。ほかの Issue の分は入れない。
3. **案は #1335（U14）が `wit-draft/v0.1/` ごと消す。** 担当の Issue のすべてに、直接か間接に依存しているのは #1335 だけ。
4. #1335 は消す前に、案と `src/main/wit` を、コメントを除いた `wasm-tools component wit` の出力で比べ、同じことを確かめる。凍結の写しは `src/main/wit` から作る。
5. 途中で `src/main/wit` の型・関数を変える PR は、担当の分を入れるだけのものを除き、同じ変更を同じ PR で案にも入れる。案と違う形にする・新しく足すときは、先にオーナーの承認を受ける。説明文だけの違いは案に写さない。関数の写し忘れは `KibiWitTableTest` が落とす（型の形の違いは見ない。4 で比べる）。

`src/main/wit` が正で、案は「これからこの形にする」という目標。残りは、両方を比べれば分かる。

### 担当

| ファイル | 型・関数 | 担当 |
| --- | --- | --- |
| `kibi-kernel/types.wit` | `value` を足す | #1293 |
| `kibi-kernel/events.wit` | `event-value` を消し、`event.values` を `list<value>` にする | #1293 |
| 〃（説明だけ） | イベント `signal` | #1330 |
| 〃（説明だけ） | イベント `text-entered`・`text-pasted`、前景への絞り込み | #1331 |
| `kibi-process/process.wit` | `spawn-group`、`spawn-options.group`、`process-info.group`、`new-group`、`kill-group` | #1277 |
| 〃 | `signal` の `hangup`・`stop`・`continue`・`user1`・`user2`、`process-state.stopped` | #1277 |
| 〃 | `crash-reason`、`crash-info`、`exit-status.crashed` の中身 | #1329 |
| `kibi-io/tty.wit` | `get-foreground`・`set-foreground` の意味と引数名 | #1277 |
| 〃 | `cursor-position`、`get-cursor` | #1332 |
| `kibi-computer/clock.wit` | `world-day-ticks` | #1332 |
| `kibi-fs/mounts.wit` | `fs-kind.other` | #1328 |
| `kibi-device/types.wit` | `value` の定義を `use kibi:kernel/types` に替える | #1293 |
| 〃 | `device-info.attributes`、`method-effect`、`method-info.effect`、`call-error.interrupted` | #1294 |
| `kibi-device/bus.wit` | `value` を使う関数（書き方は変わらず、型の中身だけ変わる） | #1293 |
| 〃 | `describe` | #1294 |
| 全パッケージ | `*-async.wit` の 5 つと `world imports-p3` を外す | #1328 |
| 上にないもの | 今と同じ。担当なし | — |

#1268・#1280・#1202 は WIT の型・関数を変えない。C のヘッダ・Zig の束縛・`docs/syscalls` は、それぞれの担当の Issue が一緒に直す。

## 改めた前の決定

2026-12-24 の回答で改めた。それぞれの ADR には、ここを指す注記だけを足した。動きが変わるのは、担当の Issue が入ったとき。

| ADR | 前の決定 | 改めた後 |
| --- | --- | --- |
| 0046・0074（Q3-A） | `crashed` に中身がない。`killed(none)` はマシンの停止だけ | `crash-info` を持つ。`killed(none)` はカーネルが止めたもの全般 |
| 0060・0427 | 前景は pid 1 つ。どのプロセスでもモードを変えられる | 前景はグループ。モードと読みは前景グループだけ |
| 0063 | `EventValue` に配列・表・`none` がない | `value` にそろえる |
| 0065（Q2・Q6） | デバイスの値は入れ子なし。中断は `failed("interrupted")` | `array`・`table` を持つ。中断は `interrupted` |
| 0073（Q5-A）・0685 | 版の完全一致 | 0.1 系を n を問わず受ける |
| 0056・0073・0074・0075・0077・0426・0427 | p3 の仮置き（`*-async`・`imports-p3`）を `kibi:*` に置く | 外す |
| 0077 | `device-info`・`method-info`・`call-error`・`value` の配置 | 上の配置の表 |
| 0326 | キーは同報。文字と貼り付けはイベントにしない | 端末につないだ入力は前景グループだけ。文字と貼り付けのイベントを足す |
| 0426 | `clock` は `uptime-ticks` と `world-ticks` | `world-day-ticks` を足す |
| 0452（Q4-A） | `process-info` は 4 欄・28 バイト。`process-state` は 4 つ | `group` と `stopped` を足し、32 バイト |
| 0453 | `fs-kind` は 4 種 | `other` を足す |
| 0798 | Lua がモードを戻すかを、前景の推測で決める | カーネルが前景グループで決める |

## 決めていないこと

- 値が `none` の表の組を「キーがない」と見分けるか、配列の中の `none` を Lua の表にどう写すか（#1293）。
- 属性と説明が上限を超えたときの断り方（#1294。作者向けの公開 API の側）。
- 仮の上限の確定（#251）。
- `interface` の属性の中身（#156）、p3 の形（#266）。
