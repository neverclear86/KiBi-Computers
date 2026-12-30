# 0094: Lua 向けの KiBi API（peripheral と os の拡張）

- 状態: 採用
- 注記（#1293）: Lua のテーブルをデバイスに渡せ、結果とイベントでも返る。引数と結果の上限と、結果の場所の見積もりも変わった。決めた理由と作りは [ADR 1293](1293-structured-values.md)、利用者向けの説明は man の peripheral(3)
- Issue: #94（task）。前提: ADR 0073（`kibi:*` の WIT と p1 の import）、0077（`kibi:device/bus`）、0072（`poll_oneoff`）、0329（待機点への変換）、0087（`restored`）、0067（接続・切断のイベント）、0306（電源）、0426（時計）、0106（man）
- 方針: オーナーのコメント（#94）「Lua での書き方はできるだけ CC: Tweaked に合わせる」。合わせられないところは man に違いと理由を書く。CC 本体には依存しない
- 後続: #95（コルーチンでイベントを待つ。ADR 0095）、#237（CC 互換ライブラリ。残る違いを埋める）、#251（仮の値の確定）

## 決めたこと（要約）

- ライブラリは CC の名前にする: グローバルの `peripheral`（`package.loaded.peripheral` にも入れる）と、標準の `os` に足す関数。Issue 本文の `device`・`event`・`computer` という名前は、方針のコメントより前に書かれたものなので使わない
- **新しい import・カーネルの口・保存形式・公開 API は足していない。** 使うのは既にある `kibi:device/bus@0.1.0`・`kibi:kernel/events@0.1.0`・`kibi:computer/clock@0.1.0`・`power@0.1.0`・`memory@0.1.0` と `poll_oneoff`・`clock_time_get` だけ
- `lua.wasm` はコマンド（`_start`）のまま（ADR 0073 の Q6-A）。待つのは `poll_oneoff` と `[method]device.invoke` だけで、待機点型の Lua は巻き戻ってスレッドを持たずに待つ
- C で書き、`lua.wasm` に組み込む（`core/src/main/wasm/lua/`）。Lua のソースは書き換えない。`linit.c` だけをビルドから外し、同じ形の `kibi_linit.c` に差し替える（`linit.c` はライブラリを足すときに差し替える前提のファイル）
- 起動のたびに Lua のコードを読まない（ライブラリは C の `luaL_newlib`）。イベントのキューは、初めて `os.pullEvent`/`pullEventRaw` を呼んだときに開く
- man は節 3（`peripheral(3)`・`os(3)`、英語と日本語）。`man` の既定の探す順を 1 → 8 → 3 → 5 → 7 にした（ADR 0106 に追記）
- 外部サイトは #220 がまだないので、man の Markdown をそのまま流用できる形にしておき、載せるのは別の Issue にした

## ファイル

| ファイル | 中身 |
| --- | --- |
| `kibi_linit.c` | `luaL_openlibs`。標準ライブラリを `linit.c` と同じ順に開き、`peripheral` を開いて、`os` に関数を足す |
| `kibi_lua_canon.c` | `cabi_realloc`、呼び出し1回分の確保の記録、RAM の見積もり、error-code の名前、UTF-8 の検査 |
| `kibi_lua_peripheral.c` | `peripheral` |
| `kibi_lua_os.c` | `os` の拡張 |
| `kibi_lua.h` | 上のファイルの間の宣言 |

## cabi_realloc と RAM

- 結果の場所は Lua と同じアロケーターの包み（`kibi_lua_realloc`。書く前に `kibi:computer/memory` の commit で数える）で取り、頭で前の確保につないで記録する。結果を Lua の値に写し終えたら `kibi_lua_arena_reset` でまとめて戻す。import を呼ぶ前にも戻す（写す途中の Lua のエラーで戻し損ねた分を回収するため）
- 確保できなければ線形メモリの外（`0xFFFFFFF8`。標準 OS の `canon.zig` と同じ）を返し、ホストにトラップさせる。0 は返さない（アドレス 0 から書かれてメモリを壊す）
- `cabi_realloc` の中では Lua の API・エラー・止まりうる import を呼ばない
- import の前に、結果の最大の大きさが入るかを見る（`kibi_lua_reserve`）。RAM の残りが十分ならそのまま進む。少なければ、その大きさの場所を先に取り（解放した穴に入れば新しく数えない）、`cabi_realloc` はそこから切り出す。取れなければ `not enough memory` の Lua のエラーにする（pcall で受けられる。トラップにしない）。RAM は解放しても減らないので、残りだけを見ると、一度上限に達した後は穴があっても断り続けるため
- 見積もり（仮の値）: `invoke` は値 32 個＋文字列 64 KiB＋失敗の文 1 KiB＋揃えの余り 1 KiB、`list-devices` は 256 台 × 116 バイト、`methods` は 256 個 × 76 バイト＋余り 1 KiB（`info` と合わせて取る）、`open`・`info` は 512 バイト、`take` は 8 件 × 約 4.8 KiB
- **見積もりはホスト側の上限が裏付ける**（超えるとトラップになるため）。`call-error` の `bad-arguments`・`failed` の message は、ホストが 1,024 バイト（UTF-8。文字の途中では切らない）に切り詰める（`DeviceLimits.MAX_ERROR_MESSAGE_BYTES`。デバイスの作者が自由に書ける文なので）。1つのデバイスのメソッドは 256 個までで、超えるデバイスは `DeviceBus.attach` が `IllegalArgumentException` で断る（`DeviceLimits.MAX_METHODS`。名前は 64 バイトまでなので 1 個 76 バイトで見積もれる）。どちらも仮の値（確定は #251）

## peripheral

| 関数 | 中身 |
| --- | --- |
| `getNames()` | `list-devices` の address の並び |
| `isPresent(name)` | `open` できるか |
| `getType(name)` | kind。なければ nil |
| `hasType(name, type)` | kind が `type` と同じか、`:` の後ろが `type` と同じか（`type` に `:` がないとき）。なければ nil |
| `getMethods(name)` | メソッドの名前（ケバブケースのまま）。なければ nil |
| `call(name, method, ...)` | open → invoke → drop（コルーチンの中は start → take。ADR 0744） |
| `wrap(name)` | メソッドごとの関数を入れたテーブル。なければ nil |
| `find(type [, filter])` | kind が合う（`hasType` と同じ）ものを wrap して複数の値で返す |
| `getName(wrapped)` | wrap したテーブルの address |
| `bytes(s)` | bytes として渡す文字列を包む（KiBi だけ。CC にはない） |

- 名前は address。36 バイトなら大文字を小文字に直してから開く（カーネルは大文字を受けない）
- **fd を持ち続けない。** `call` も `wrap` の関数も、呼ぶたびに open → invoke → drop する（コルーチンの中のメインスレッドのメソッドは、待つ間だけ pending-call の fd を持つ。ADR 0744）。import の結果（`info`・`methods`・`invoke`）を読んだらすぐ drop してから Lua の値に写す（写す途中の Lua の確保でメモリ不足の longjmp が起きても、fd が漏れない。漏れると 256 個で `mfile` になり peripheral 全体が使えなくなる）。fd はプロセスあたり 256、デバイスは最大 256 なので、全部の fd を持つと `mfile` に当たる。`__gc` で閉じる形にすると、二重の drop（トラップ）と GC の遅れによる fd の枯渇を気にすることになる
- `wrap` は作ったときの kind を覚え、呼ぶたびに `info` で確かめる。違えば（同じ address に別の種類がつながったら）`No such peripheral`（fd を持つ場合に kind が変わると届かないのと同じ振る舞い）
- `wrap` のテーブルのメタテーブル: `__name = "peripheral"`・`name`・`type`。`getType`・`hasType`・`getMethods`・`getName` は wrap したテーブルも受ける（CC と同じ）
- メソッドの別名: ケバブケース（`get-size`）は Lua の識別子にならないので、`wrap` のテーブルにキャメルケース（`getSize`）も入れる。「`-`＋英小文字」を大文字にし、`-` の後が英小文字でないもの（`a-1`・`a--b`・末尾の `-`）には付けない。本来の名前は大文字を含まない（`[a-z][a-z0-9_-]*`）ので、ぶつからない。`call` は大文字を「`-`＋小文字」に直してから呼ぶ（両方の形を受ける）

### 値の写し方

| Lua → デバイス | |
| --- | --- |
| nil（と、引数の途中の nil） | none |
| boolean | boolean |
| 整数 | integer |
| 浮動小数 | float。ただし整数の値で int64 に入るもの（`10/2`）は integer（`getLong` のメソッドが受けられるように。`getDouble` は integer も受ける）。-0.0・NaN・±inf は float |
| 文字列 | text。正しい UTF-8（過長・サロゲート・U+10FFFF 超えなし）でなければ `bad argument #n (string is not valid UTF-8 ...)` |
| `peripheral.bytes(s)` | bytes |
| ほか（テーブル・関数など） | `bad argument #n (cannot pass a table to a device)` |

デバイス → Lua: none → nil、integer → 整数、float → 浮動小数、boolean、text と bytes → 文字列。

上限は先に Lua 側で確かめる（分かりやすいエラーにするため。値は `DeviceLimits` と同じ）: 引数 33 個以上 `too many arguments (max 32)`、文字列の合計 64 KiB 超 `arguments too large`、メソッドの名前 64 バイト超 `method name too long`。

### エラー（Lua の `error`。位置は呼んだ Lua の行）

| call-error | 文 |
| --- | --- |
| `detached` | `No such peripheral` |
| `no-such-method` | `No such method <名前>` |
| `bad-arguments(m)`・`failed(m)` | `m`（保存の後に戻した実行中の呼び出しは `interrupted`） |
| `kernel(e)` | `device call failed: <error-code の名前>` |

## os の拡張

足したもの: `pullEvent`・`pullEventRaw`・`queueEvent`・`startTimer`・`cancelTimer`・`sleep`・`epoch`・`day`・`shutdown`・`reboot`。

**標準の `os.time`・`os.clock`・`os.date`・`os.exit` は上書きしない。** CC の `os.time()`（ゲーム内の時刻）・`os.clock()`（起動からの経過）は標準の Lua と意味が違い、上書きすると標準の Lua のスクリプトが壊れる。CC と同じにする上書きは #237 に回す。

### イベント

- キュー（種類を絞らない、件数は既定の 64）は、初めて `pullEvent`/`pullEventRaw` を呼んだときに開き、閉じない。起動時に開かないのは、読まないプロセスが同報のイベントを溜め込み、マシン全体の 256 KiB とキューの 64 個を食うのを避けるため（REPL を 1,000 台動かしてもキューを作らない）。開く前のイベントは受け取れない（man に書いた）
- Lua の中に FIFO を持つ（レジストリのテーブル）。`pullEventRaw(filter)` の流れ: FIFO から取り出す（filter に合わないものは捨てる。CC と同じ）→ 空なら、期限の来たタイマーと、待たずに取れるカーネルのイベント（`take` を 8 件ずつ、取れなくなるまで）を FIFO に移す → それでも空なら `poll_oneoff`（キューの fd の `FD_READ` と、いちばん早いタイマーの期限）で待つ。busy loop にならない
- `pullEvent` は `terminate` で `Terminated` のエラー（CC と同じ。今は `terminate` を出すものはない）
- `queueEvent(name, ...)`: その時点で届いているもの（期限の来たタイマー、開いていればキューのイベント）を先に FIFO に移してから、後ろに積む（CC と同じ順）。値はどの Lua の値でもよい。ほかのプロセスには届かない（ゲストがイベントを出す import はない）
- `take` の `dropped` は黙って捨てず、`events_dropped`（捨てた数）のイベントにする
- 取り出したイベントを FIFO に移す途中で Lua の確保がメモリ不足になったら、移せなかった数を C の変数（`events_lost`）に数え、次に確保できたときに `events_dropped` にする（取り出し済みのイベントはカーネルのキューに戻せないので、せめて「失った」と知らせる）。FIFO の末尾は積み終えてから進める（確保に失敗しても穴ができない）。タイマーも、イベントを積んでから表から外す（積む途中で失敗しても次に鳴る）

イベントの名前の写し方:

| カーネル（種類・source） | Lua |
| --- | --- |
| `device-attached`・`""` | `peripheral`, address |
| `device-detached`・`""` | `peripheral_detach`, address |
| `tty-resize`・`"console"` | `term_resize`（値なし。CC と同じ） |
| `restored`・`""` | `restored`, 実時間の飛び（ns）, ゲーム内時間の飛び（tick） |
| ほか | 種類のまま, source（空でなければ）, 値… |

- 写すのは、種類と source の両方が決まった形のものだけ。デバイスが同じ種類の名前のイベントを出しても（ADR 0067 は拒まない）、source が address なので写さずにそのまま渡す
- 一律に「source があれば第 1 引数」とすると、`tty-resize` の source `console` が `term_resize` の引数に入って CC と合わないので、表で写す

### タイマー

- カーネルのタイマーは作らない。Lua の中に id → 期限（単調時計の絶対時刻）の表を持ち、いちばん早い期限を `poll_oneoff` の時計（`MONOTONIC`・`ABSTIME`）で待つ。巻き直しで期限が延びず、保存・復元をまたいでも単調時計は続く（ADR 0064・0329）。`startTimer` を呼ぶたびに fd を作らないので、CC の書き方（ループのたびに `startTimer` して `cancel` しない）でも fd が漏れない
- 期限の来たものは、期限の早い順（同じなら id の小さい順）に `timer` のイベントにする
- 最短は 1 tick（50 ms。仮の値）。`sleep(0)`・`startTimer(0)` で `poll_oneoff(0)` を連打しないため（CC も 1 tick に丸める）
- `sleep(seconds)`: 時計だけを待ち、イベントは取り出さない（**CC と違う**: CC の `sleep` は待つ間のイベントを捨てる）。待つ間に来たイベントはキューに残る（キューの上限を超えたものは `events_dropped` になる）
- マシン全体の動いているタイマーが上限のとき、`poll_oneoff` は `AGAIN` を返す（ADR 0072）。そのときは `cannot wait for events: again` の Lua のエラーにする（滅多に起きない。待たずにやり直すと busy loop になるため）

### 時刻と電源

- `epoch([kind])`: ミリ秒の整数。`ingame`（既定）は `world-ticks` × 3600（1 tick = 3.6 秒）、`utc` は `clock_time_get(REALTIME)`、`local` は utc と同じ（タイムゾーンがない）
- `day([kind])`: `ingame` は `world-ticks` ÷ 24000、`utc`・`local` は 1970-01-01 からの日数
- **CC と値が違う**（man の違いに書いた）: CC の `ingame` は、ワールドの時刻（`Level.getDayTime()`。`/time set` で変わる）に 6000 tick を足して、日を 1 から数える（`os.day` = (dayTime + 6000) ÷ 24000 + 1、`os.epoch` = (dayTime + 30000) × 3600 ms）。CC の `utc` の日数も 1 から（1970-01-01 が 1）。KiBi は `world-ticks`（ゲーム内時間。進む一方）を 0 から数える。時間を測る用途には、`/time set` で飛ばない後者が向くため。CC に値を合わせる上書きは #237 に回す
- グローバルの `sleep`（CC の bios が定義する）は足さない。標準のグローバルは変えない方針（`os.sleep` はある）。#237 で足す
- `shutdown()`: `fflush(NULL)` してから `kibi:computer/power.shutdown`（戻らない）
- `reboot()`: `fflush(NULL)` してから `reboot`。断られたら（`not-supported`）`false, "not-supported"` を返す

### #95 との境目

#95 で、コルーチンの中の `pullEventRaw`・`pullEvent`・`sleep` を CC と同じく yield する形にし、`parallel` を足した（ADR 0095）。メインスレッドでは、ここに書いたとおりその場で待つ。メインスレッドの `pullEvent`・`pullEventRaw` のフィルターは、#95 から `terminate` を素通りさせる。

### RAM の上限の近くのテスト（#729）

RAM の上限の近くの経路は、Lua が `os.sleep` で待っている間に、テストの側でマシンの RAM を予約して、残りをバイト単位で狙った値に合わせて確かめる（`LuaKibiApiTest`。`sleep` は時計だけを待ち、起きるときに確保しないので、起きた後の残りが決まる）。埋めながら試す形は、残りが 4 KiB 単位で減り、スレッドの動き方で結果が変わるので使わない。

- 上限の近くで、表に足す・`queueEvent`・`pullEventRaw` をくり返しても、トラップ（CRASHED）にならない（残り 8〜40 KiB）
- import の結果を読んだ後の Lua の確保だけが失敗する経路: 取り出したイベントは、受け取った件数と `events_dropped` の数の合計が、出した件数になる。60 KiB の結果を写す確保が断られる呼び出しを、fd の上限（256）より多く続けても呼べる（fd を先に閉じている）

#729 で見つけたトラップは、包み（`kibi_lua_realloc`）を通らない C のスタックの書き込みだった。スタックは線形メモリの先頭の 256 KiB に置かれて下へ伸び、上限の近くで初めて深くなったスタック（上端から 8〜12 KiB。`pullEventRaw` → `take` → `lua_pcall` の入れ子など）への書き込みが上限を超えていた。`memory.grow` が増やした所の両端に先に数える 2 区画（keep をかけない）が残りを食った後に起きやすい。直し方は、残りが `KIBI_LUA_KEEP` ＋ 16 KiB より少ないときだけ、確保の前に今のスタックポインターから下 16 KiB を `commit` で数えさせ（後に `KIBI_LUA_MIN` を残す）、数えられなければ `NULL`（`not enough memory`）を返す形（`kibi_wasi.c`）。数えた深さを覚えておき、それより浅い所では import を呼ばないので、普段の道と、待っているだけの台の負荷は変わらない。起動時の RAM も変わらない。

これで、「上限に達した後に続けられるかは、穴の使い回しができるか次第」（#370）の振る舞いは弱まる。まだ数えていないスタックの区画があり、数えた後に `KIBI_LUA_MIN` を残せないとき（残りが約 22 KiB 以下）は、解放した穴に収まる確保も含めて、すべての確保が `NULL`（`not enough memory`）になる。穴だけで続けさせると、守れていないスタックが深くなったときにトラップになるので、続けられることより CRASHED にしないことを選んだ。残りが一度にその線より下まで落ちる（大きな確保、`memory.grow` の端の 2 区画、同じマシンのほかのプロセスや `/tmp` が RAM を食う）と、それまで穴を使い回して続けられた Lua も、ほかが RAM を返すまで何も確保できない。スタックがその深さまで一度数えてあれば、穴の使い回しは今までどおり使える。`LuaKibiApiTest` で、残り 8〜20 KiB のとき、穴に収まる確保が断られ、イベントを読み続けても CRASHED にならないことを確かめている。

追記（#753）: `memory.grow` は、増やしたページ数の分の区画の表（1 ページ 128 バイト。ADR 0048）も、端の区画と一緒に keep なしで数えるようになった。大きな確保 1 回（`string.rep` で数 MiB〜数十 MiB など）では、アドレス空間の上限（1,024 ページ）までで最大 128 KiB が一度に残りから引かれ、上の「8 KiB だけ」の前提が崩れる。そこで `kibi_lua_realloc` は、malloc が実際に `memory.grow` したとき（線形メモリのページ数が malloc の前後で変わったとき）だけ、malloc の後で残りを見直し、スタックを数える線（`KEEP + STACK_GUARD`）を割っていれば、その場で C のスタックを数えさせる。数えられないか、数えた後に `MIN` を残せなければ、確保を取り消して `NULL` を返す。grow の間に書かれるのは、確保の前に書いた malloc の内側の浅いフレームと、grow が先に数える両端の区画だけなので、見直しは malloc の後で間に合う。確保の前の線は今までと同じなので、grow しない確保（解放した穴や、もう増やしたページの空きに収まるもの）は、大きさにかかわらず、残りが `MIN` 以上なら今までどおり穴を使い回せる（確保の大きさから表の分を見積もって前の線に足す形は、grow しない大きな穴の使い回しまで断るので取らなかった）。失敗した大きな確保が grow を通した場合、その表の分はページが縮まないのでプロセスの終わりまで残るが、解放した区画は同じ大きさの確保で使い回されて再び grow しないので、全体でもアドレス空間の分（最大 128 KiB）で頭打ちになる。

あわせて、取り消しと解放でトラップになる所をふさいだ。Lua が使う malloc は Zig の libc のもの（`std.heap.BrkAllocator`。dlmalloc ではない）で、確保を 2 のべき乗の大きさの区画に置き、free のときに区画の最後の 4 バイト（`size_t`。#784 で「8 バイト」から訂正）に空きリストの次を書く。8〜32 KiB の区画では、そこが確保した所の外の、数えていない 4 KiB の区画に残りうる。grow で残りが一度に落ちた後の緊急の GC がその区画を free すると、そこでトラップになっていた（上の線だけでは防げない）。`kibi_lua_realloc` は、その番地（`free_node`）も確保した所と一緒に数えさせ、数えられなければ確保を断る。取り消すときにも数えられなければ、解放せずに捨てる（`discard`。その区画は使い回されないが、数えた RAM は増えない）。起動時の RAM は、Lua の最初の線形メモリの表の分（#753）だけ増える。p1 で Lua が小さい RAM で起動することは、`LuaMemoryLimitTest`（RAM 192 KiB など）が確かめている。`LuaMemoryLimitTest` に、RAM 512 KiB で残りを 1 KiB ずつ細かく減らしてから 1・4・16 MiB の `string.rep` をし、その後も確保と GC を続けても、CRASHED にならず `not enough memory`（pcall で受けるか、Lua のエラーで終わる）になる試験を足した（この変更の前は、1〜3 MiB で残りが線の近くになる組で CRASHED になった）。

追記（#784）: 包みの前提を、dlmalloc から実際の malloc（Zig 0.17 の libc の `lib/c/malloc.zig` が包む `std.heap.BrkAllocator`）の振る舞いに合わせた。区画の計算は `kibi_brk.h` に 1 か所にまとめ（`kibi_brk_slot_bytes`・`kibi_brk_in_place`）、`free_node` と縮めの判定の両方から使う。

- 縮める realloc: BrkAllocator の realloc は、区画の大きさ（大きな区画はページの数）が変わると、縮めでも新しい区画を取って `min(新, 旧)` バイトを写し、古い区画を free する。今までは縮めをそのまま `realloc` に渡していたので、新しい区画の頭と写し（大きな区画なら memory.grow で増やした、数えていない所への数十 KiB）を数えないまま書き、上限の近くでトラップになった（`LuaShrinkReallocTest`。表の配列を 4096 から 2048 に縮める組で、直す前は残り 28〜40 KiB で CRASHED）。今は、その場で済む縮め（`kibi_brk_in_place`）だけをそのまま渡し、区画が変わる縮めは広げるときと同じ「数えて確保する」道（`counted_alloc`。スタックの線、grow の後の見直し、`free_node`、失敗したら `discard`）を通してから写す。新しい区画を数えられなければ、`NULL` ではなく元のブロックをそのまま返す（要求より大きいので realloc として正しく、新しい所を書かない。頭は元の大きさのままなので、以後の free・realloc もその区画で正しく扱われる）。`NULL` を返すと、パーサーの `luaM_shrinkvector` や表の配列の縮めが `not enough memory` になる。
- 採らなかった案: 縮めを全部確保し直す（その場で済む縮めまで、数える RAM と import の呼び出しが増える）。縮めを全部動かさない（大きな区画が使い回されず、小さい RAM で穴の使い回しが効かなくなる。失敗したときの退路としてだけ使う）。
- `KIBI_LUA_TAIL`（確保した所の後ろ 16 バイト。dlmalloc の次のチャンクの頭）を外した。BrkAllocator は確保した所の後ろに頭を書かない。`KIBI_LUA_LOOKAHEAD`（確保した所の後ろ 8 KiB を keep をかけて先に数える）は、根拠を BrkAllocator に合わせて書き直して残した。小さい区画は大きさごとのページから順に切り出すので、同じ大きさの次の確保は区画の直後に頭を書く（commit の前に、keep をかけずに数えられる）。外してみると、同じ大きさの文字列を作り続けるループで、頭の書き込みだけで残りが KEEP を割っても commit が一度も断られず（頭の区画はもう数えてあり、新しく数える所がない）、MIN の線で黙って `NULL` になって、プロセスが終わったときの「メモリ不足だった」の注記（`kibi:memory commit was refused`）が出なくなった（`LuaMemoryLimitTest`）。採らなかった案として記録する。ただし、先に数えるのは確保した所の終わり（区画の先頭 + 頭 + 使える大きさ）から 8 KiB で、同じ大きさの次の頭は区画の終わりにあるので、この効き目があるのは、その差が 8 KiB に収まる区画だけ（8 KiB 以下の区画では常に、16 KiB の区画ではほぼ常に、32 KiB の区画では 24 KiB ほど以上を使うときだけ）。それより埋まりが少ない 32 KiB の区画や 64 KiB 以上の大きな区画では、次の頭は数えた範囲の外になり、頭の書き込みは keep なしで数えられて `MIN` で受ける（トラップにはならないが、注記は出ないことがある）。`KIBI_LUA_HEAD`（16）は malloc の頭（`alignment_bytes`）に合っていたので、`KIBI_BRK_HEAD` として残した。`KEEP`・`MIN`・`STACK_GUARD` は変えない。
- Zig を上げて malloc の作りが変わったときに気づけるよう、`brk-slots-wasi`（`core/src/test/wasm/brk_slots_wasi.c`）が、区画の境目の前後の大きさで、区画の揃え・free が書く所・realloc がその場で済むかを実際の malloc と突き合わせる（`LuaShrinkReallocTest`）。
- `lua.wasm` が変わるので、古い `lua.wasm` で保存した Lua のプロセスは、戻すときに冷えた起動になる（ADR 0085・0088。v0.1.0 の前なので互換は取らない）。BrkAllocator の状態は線形メモリの中なので、スナップショットの形は変わらない。待っているだけの台の負荷は変わらない。

追記（#802）: 上限の近くのテスト 3 つが、`lua.wasm` の、テストでは実行されないコード（`kibi_lua_term.c` の `add_sgr`）の形だけで落ちた。原因は待機点への変換ではなく、静的な変数の配置だった。

- 書き換えた版では `.rodata` が 16 バイト伸び、`.bss` の最後（`kibi_lua_tty.c` の `state` など。フィルターなしの `pullEventRaw` で初めて書くもの）が、それまで何も置かれていなかった 4 KiB の区画（`__heap_base` = 307,200 → 307,216）にはみ出した。BrkAllocator は `memory.grow` で取ったページだけを使うので、その区画はそれまで誰も書いていなかった。
- 絞った後に初めてその変数を書くと、包みの外で 4 KiB が数えられる（KEEP が受け持つ書き込みの1つ）。残りが、スタックの計数の線（数える 16 KiB ＋ `MIN` の 8 KiB = 24 KiB）ちょうどのテストでは、これで計数が断られるか、数えた後に `MIN` を割った。
- 区画への一時的なログ（絞った後に初めて書いた区画と、`commit` の範囲・結果）を、落ちる版と通る版で比べて確かめた。最初に違ったのは、落ちる版だけが絞った直後に区画 75（`.bss` の最後）を wasm の store で書いたこと。3 つのテストのどれでも同じだった（`pullEventRaw` のテストでは、書いたのは `pull` の中の呼び出し。関数の番号から `kibi_lua_tty_keys` と見ている）。

直したこと:

- `LuaMemoryLimitTest`（RAM 192 KiB）で注記が出なかったのは、`memory.grow` の後の見直しで、スタックはもう数えてあり、残りが `MIN` を割っていて、`commit` を一度も呼ばずに `NULL` を返す道だった（確保の前の `MIN` の線も同じ）。この 2 か所で、スタックの下端（深い再帰でしか書かれない区画）の 1 バイトを keep `KEEP` で `commit` させ（`note_refusal`）、断られた記録を残すようにした。残りが `MIN` 未満なら、まだ数えていない区画は必ず断られ、何も数えない。失敗の道だけで呼ぶので、普段の道の import と起動時の RAM は変わらない。スタックが下端まで深くなった後は何も数えずに通るので、そのときは注記が出ないことがある。上の #784 の「注記は出ないことがある」は、この場合だけになる。
- 「取り出した後の確保だけが失敗する」テストは、絞る前に C のスタックを深くまで書いておき（`string.gsub` のコールバックの入れ子）、起きた後と同じ形（フィルターなし）の `pullEventRaw` を一度通しておく。スタックの計数と、その道が初めて書く静的な変数が、残りを動かさなくなる。そのうえで残りを 20・24・28・32 KiB の 4 点で回し、どの点でも件数の合計が 40 で、`dropped > 0` になることを確かめる。20 KiB では、前提が崩れると見積もりから断られるので、テストが落ちて気づける。
- 「イベントを読み続ける」テストは、続けられること（ループが回り、`pullEventRaw` が通る）を確かめる値を 28 KiB 以上にした。24 KiB ちょうどは余裕が 0 で、包みの外の書き込みが 1 区画あれば、確保がすべて断られる。そうなると pcall の外の確保（CallInfo など）も `not enough memory` になり、Lua のエラーで終わる（落ちる版で、ループの中でそう終わることを確かめた）。線の前後（22・24・26 KiB）は、CRASHED にならない（EXITED で終わる）ことだけを確かめる別のテストにした。その下の帯（8〜20 KiB）のテストは今までのまま。
- 2 か所の `note_refusal` のうち、確保の前の `MIN` の線は `LuaKibiApiTest`（残り 2・4・7 KiB）で、`memory.grow` の後の見直しは `LuaAllocProgramTest` で確かめる。後者は Lua から通すと、緊急の GC のやり直しが確保の前の線で断って注記を出すので、どちらの道の注記かが分からない。そこで、包み（`kibi_wasi.c`）を直接リンクしたテストのプログラム（`lua-alloc-wasi`。`core/src/test/wasm/lua_alloc_wasi.c`）が、スタックを先に書き、残りを 20〜24 KiB にしてから、64 ページの grow を起こす確保を 1 回だけ呼ぶ（grow が数える 16 KiB で、残りが `MIN` を割る）。grow の後の `note_refusal` を外すと、このテストが落ちることを確かめた。
- 確かめた揺らし方: `b04673bc13` を逆に当てた `snprintf` の版、その版の `add_sgr` に呼ばれない `__builtin_trap()` を足した版、`add_sgr` から読む呼ばれない 1,000 バイト・3,000 バイトの定数を足して `.bss` を 1,000・3,000 バイトずらした版。どの版でも 3 つのテストと新しいテストが通る。
- 採らなかった案: `.data`・`.bss` の区画を起動時にまとめて数える。wasm-ld が `.data` の始まりの記号を出さないので、範囲が決まらない。`.rodata` まで含めると、起動時の RAM が約 40 KiB 増える。境目の値をずらすだけの直しや、検査をゆるめる直しも取らなかった。`KEEP`・`MIN`・`STACK_GUARD` は変えない。

決まった形で再現した経路はふさいだが、どの書き込みもトラップにならないとは約束しない（規則はトラップで、`not enough memory` は努力目標。#370）。マシンの RAM はほかのプロセスや `/tmp` と共有するので、見積もりが守れるのは、その台で RAM を食っているのが自分だけのとき。

## 範囲に入れなかったもの

- `term`・`fs`・`colors`・`keys`（#326 が要る）・`parallel`（#95。ADR 0095）: 別の Issue（Epic #90 の下、「依存: #94」）
- `os.getComputerID`・`getComputerLabel`・`setComputerLabel`: 返す import がない。足すならシステムコールの ABI（ラベルの保存は保存形式）の判断になる
- ほかのプロセスに届く `queueEvent`: ゲストがイベントを出す import がない（ABI の判断）
- `key`・`char` のイベント: #326 がまだ
  - 追記（#326）: カーネルの `key-pressed`・`key-released` はできた（ADR 0326）。今は `os.pullEvent` に名前のまま（`"key-pressed", address, キー名, 修飾キー, 繰り返し`）届く。CC の `key`・`key_up` に写すのは #724 で、名前のままの形は約束しない
  - 追記（#724）: `term`・`colors`・`colours`・`keys`・`fs` を足し、`key-pressed`・`key-released` を CC の `"key", 番号, 繰り返し`・`"key_up", 番号` に写した（ADR 0724）。上の「イベントの名前の写し方」の表に、この 2 行が加わる。`char` はまだない
- 外部サイトのページ: #220（構築）の後。別の Issue にした

## 規模（1,000 台）

- tick ごとの処理は足さない。イベントを待たないプログラム（REPL など）はキューを開かない
- 待つ台は `poll_oneoff` か `invoke` の中で巻き戻り、スレッドを持たない
- 起動時に足すのは C のテーブル作り（`peripheral` の表と、`os` の表が広がる分。約 1.5 KiB）だけ。FIFO・タイマーの表と `bytes` のメタテーブルは、初めて使うときに作る
- この 1.5 KiB で、起動の RAM が 128 KiB（WASM の 2 ページ。上限は 64 KiB 単位）に収まらなくなった（アロケーターが残す 16 KiB に届かない）。
  起動の目安のテスト（`WrittenMemoryTest`・`LuaMemoryLimitTest`）は 192 KiB にした。ゲームの RAM は MiB 単位（`PartTier`。既定 32 MiB）なので、実際の影響はない

## テスト

- `LuaKibiApiTest`（実際の Endive・`lua.wasm`・カーネル）: peripheral の各関数（直接とメインスレッドのメソッド、大文字の address、別名）、`wrap`・`find`・`getName`、wrap の後の kind の付け替え、値の写し方の境界（整数の値の float、-0.0・NaN・inf・2^63、不正な UTF-8、bytes、途中の nil、32/33 個、64 KiB）、エラーの写し方、接続・切断・デバイスのイベント、タイマーと `queueEvent` の順・フィルター・`sleep` がイベントを捨てないこと、`pcall`・コルーチン・`gsub` の中で待つこと、`reboot` の断り、`shutdown`、キューを遅れて開くこと、RAM の上限の近くで `not enough memory` になり CRASHED にならないこと
- `LuaShrinkReallocTest`（#784）: 上限の近くで区画が変わる縮め（表の配列、Lua のスタック、パーサーのベクター）をしても CRASHED にならないこと。包みが写した区画の計算が、実際の malloc と合うこと
- `LuaKibiApiRestoreTest`: `pullEvent` で待つ間に保存して戻すと `restored` を受ける。`startTimer`・`sleep` で待つ間に保存して戻すと、同じ期限で続く（Lua の中のタイマーの表・FIFO と、C の静的変数が戻した後もそろっている）。`peripheral.call` の実行中に保存して戻すと `interrupted` のエラーで、メソッドは1回だけ走る
- `LuaWasmTest`: 素の Endive で動かすため、足した import のスタブを足した
- `ManCommandTest`: man3 のページがあること
- `StandardOsRestoreTest`: `cabi_realloc` を export するプログラムに `/bin/lua` が加わった
- `TestWasiP1`（`EndiveProgramTest` など）と PoC（`poc/fuel-metering`・`player-exec`・`wait-point-save`・`endive-bench`）: 足した import のスタブ
- GameTest（NeoForge 1.21.1 `StandardOsGameTests.luaListsAndCallsAdjacentDevices`）: 標準 OS のシェルから `lua -e` で、ケースのスピーカーと隣の画面・キーボードを列挙し、画面の `getSize` を呼ぶ
