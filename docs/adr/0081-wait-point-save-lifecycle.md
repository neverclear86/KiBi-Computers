# 0081: 待機点保存のライフサイクル、マシンの ID と持ち主、世代のファイル

- 状態: 採用（追記（#1188）: 保存・復元・電源の「状態 × 事象 → 動作」は [ADR 1188](1188-save-power-state-table.md) の表に置き換えた。表の本体は #1281 で [docs/design/persistence.md](../design/persistence.md) に移した。この ADR の各節は経緯として残す）
- Issue: #81（task）。前提: ADR 0030（状態保存の PoC）、#339（燃料待ちの巻き戻し）、#358・#365（待機点の判定）、ADR 0124（内蔵ディスクの ID）
- 後続: #82（各節の中身）、#83・#84（差分保存・圧縮・書き込みのスレッド。ADR 0083・0084）、#564（残ったディレクトリの掃除）、#85（復元）、#86（殺したプロセスの通知。ADR 0086）、#88（MOD のバージョン違い）、#132（アンロード中の休止）、#251（仮の値の確定）
- 追記（#1282）: claim の判定順と、戻す世代・残す世代の今の決まりは、[docs/design/persistence.md](../design/persistence.md) の「保存の規則」。そこの ID の表の C12〜C14 は、この ADR の「`owner.bin` が読めない・壊れている → 新しい UUID」と違い、NBT の ID を保つ（#1312 で直すまで、コードはこの ADR のまま）

## 決めたこと（要約）

- **いつ取り出すか**: チャンクのアンロード（`ChunkEvent.Unload`）、サーバーの停止（`ServerStoppingEvent`）、MOD の自動保存（仮 6000 tick ごと。tick ごとの予算で回して書く）。`saveAdditional` の中では取り出さず、参照（`MachineId`・`SaveGeneration`・`OwnerEpoch`）を書くだけ
- **保存できる状態**（`SaveReadiness`）: `READY`（待機点）・`TRANSIENT`（`WAIT_POINT` 型の step の途中。待てば来る）・`UNSAVEABLE`（`BLOCKING` 型で待機点にいない）。マシンが起動中・再起動待ちなら全体を `TRANSIENT`
- **保存できないプロセスは写しの中でだけ殺す**（`KernelStateCopy.killInCopy`）。元のマシンは止めない。殺した pid と「冷えた起動が要る理由」を `KILLED` 節に書く
- **マシン1台だけを止める口** `Machine.quiesce()`（`QuiesceHandle`）。スケジューラが新しい step を割り当てなくなり、走っている step は待機点まで走る
- **マシンの ID** は UUID。最初の取り出しで振り、`<world>/kibicomputers/machines/<uuid>/owner.bin`（持ち主と epoch）を書く
- **世代のファイル** `<uuid>/<世代>.bin` を tmp → fsync → `ATOMIC_MOVE` で書く。チャンクの NBT が指す世代は `ChunkDataEvent.Save` で記録し（印）、印が進んだときだけ古い世代を消す
- 書き込みは #81 ではメインスレッドで同期して行う。#84 で書き込みのスレッドに移した（ADR 0084）。NBT の世代は書けた後に進める（自動保存・停止）が、アンロードでは書き終わりを待たずに予約の世代を採る（ADR 0084 の規則 4）

## 保存できる状態と写し

- `Machine.saveReadiness()` はプロセスごとの判定をまとめる（1つでも `UNSAVEABLE` なら `UNSAVEABLE`、次に `TRANSIENT`）。プロセスのないマシンは `READY`
- `Machine.captureSnapshot(policy)` はカーネルロックの中で `KernelStateCopy` を作り、`MachineSnapshotSource` を返す
  - `SKIP_IF_TRANSIENT`（自動保存）: `TRANSIENT` があれば `null`（前の世代を残す）。`UNSAVEABLE` は写しの中で殺す
  - `KILL_TRANSIENT`（アンロード・停止）: `TRANSIENT` も写しの中で殺す
  - マシン全体が `TRANSIENT`（起動中・再起動待ち）で `KILL_TRANSIENT` のときは、必ず写しを作り、理由を `REBOOT_PENDING`（優先）か `BOOTING` にする。殺す手順は走らせない
  - 追記（#698）: 状態が `CRASHED` の台は、どちらの方針でも `null`（写さない）。呼び手が電源を切って書く（ADR 0085 の追記（#698））
- **写しは、殺す手順が書き換えるものを元と共有しない**: プロセス表・`Process`（fd 表・待ちのタイマー・Asyncify のスタック）・`ProcessObject`・オブジェクト表（参照の数）を作り直す。オブジェクトの実体は `KernelObject.copyForSnapshot()` が返せば写したもの、返さなければ元の実体を指すだけ（#81 で写せるのは `ProcessObject` だけ）
- **写しの中の後始末の規則**: `WakeSink` は何もしない `NoopWakeSink`。写していない実体の参照が 0 になっても `onLastClose`・`releaseReferences` を呼ばず、ID を `closedInCopy` に記録するだけ（ファイルのチャネル・パイプ・タイマー・デバイスの呼び出しなど、ホストの資源を閉じない）
  - **#82 への申し送り**: 種類ごとに `copyForSnapshot` を足し、`closedInCopy` を「写した実体の側で閉じた後の状態」に置き換える。すべての種類を写せるまで、`KERNEL` 節の中身は書かない
  - 済み（#82）: すべての種類に `copyForSnapshot` を足し、写しはすべてのオブジェクトを写す（`closedInCopy` はなくした）。写しの中で殺す手順は写した実体の側で後始末まで走る。節の中身は ADR 0082
- 殺す手順の帳簿（終了状態・`pendingChildExits`・親なしのゾンビ・刈り取り）は `ExitBookkeeping` に分け、実行時の経路（`ProcessLifecycle`）と写しの経路（`killInCopy`）が同じものを通る
- init を写しの中で殺したら理由は `INIT_KILLED`

### `KILLED` 節の u8 を冷えた起動の理由にした理由

起動中・再起動待ちのマシンは init がないか終わっていて、「init を殺した」の印が立たない。印がないと、電源の切れたマシンと区別できない。
写しを書かずに前の世代を残す案は採らない（再起動の前の状態を蘇らせて再起動の意図に反するか、世代がなく電源が切れたものとして戻る）。
読むとき、知らない理由の値は「冷えた起動が要る」として扱う（`MachineSnapshot.requiresColdBoot`）。`KILLED` 節がない・読めないときも同じ。

**#85 への申し送り**: 理由が 0 以外なら状態を復元せず、電源は入っているものとして冷えた起動にする（起動の設定は接続層が渡し直す。ADR 0049）。
済み（#85）: ADR 0085。電源の状態はケースの NBT（`PoweredOn`）に書き、ID はあるが戻せる世代がないときも冷えた起動にする（ADR 0084 の規則 9・10）

## ライフサイクル

| 場面 | 手順 |
| --- | --- |
| アンロード | `ChunkEvent.Unload`（`LevelChunk`・`ServerLevel`）で、そのチャンクの全ケースを止める → 待つ（tick ごとの予算 `unloadWaitBudgetMillis` 仮 50 ms）→ `KILL_TRANSIENT` で取り出す → 書く → `chunk.setUnsaved(true)` → 続く `ChunkMap.save` が新しい世代を NBT に書く → `onChunkUnloaded` で捨てる |
| 停止 | `ServerStoppingEvent`（`saveAllChunks` の前）で全台を止める → まとめて最大 `stopQuiesceMillis`（仮 500 ms）待つ → 全台を `KILL_TRANSIENT` で取り出して書く → `setChanged`。止めた台は `ServerStoppedEvent` まで止めたまま。後で来る `ChunkEvent.Unload` は「取り出し済み」として、NBT が古い世代を指すときだけ `setUnsaved(true)` を付ける |
| 自動保存 | 周期（仮 6000 tick）ごとに、電源の入っている台の列を作り、tick ごとの予算で回して書く（下）。GameTest のサーバーでは切る（ほかのテストのケースを止めないように。負荷試験は試験の間だけ有効にする） |
| プレイヤーの破壊・爆発 | `CaseBlock.playerWillDestroy`・`onBlockExploded` で `<uuid>/` を消す。権限のない人の破壊は、その前の `BreakEvent` で止まる。持ち主のあるケースは爆発で壊れない（ADR 0131） |
| そのほかの `setRemoved` | 取り出さずに捨てる。ディレクトリは消さない |

- **アンロードで `setChanged` が効かず、`setUnsaved(true)` を直接付ける理由**: MC 1.21.1 の `ChunkMap` は `setLoaded(false)` → `ChunkEvent.Unload` → `save(chunk)` → `level.unload` の順に走る。`Level.blockEntityChanged` は `hasChunkAt` を見るので、`setLoaded(false)` の後の `setChanged` はチャンクに届かない。`save` は `isUnsaved()` を見て保存するかを決めるので、イベントのチャンクに直接付ける
- **停止の取り出しを `ServerStoppingEvent` でする理由**: `saveAllChunks(true)` は `ChunkEvent.Unload` を通らずに保存し、チケットのあるチャンク（スポーンチャンク・`/forceload`・チャンクローダー）はアンロードされない。保存の前に全台を取り出して `setChanged` を付ければ、読み込み中の全チャンクの NBT が新しい世代を指す
- **停止の前にチャンクのアンロードの列を流しきる（#540）**: `ChunkMap.scheduleUnload` が積む仕事は、チャンクの保存の準備ができていないと（`isReadyForSaving` が偽）自分を積み直す。
  tick の時間が残らないと列は 2,000 件を超えるまで流れず、その間にチャンクが読み込み直されて、まわりの世代のタスク（`ChunkGenerationTask`）に参照されると、古い仕事が積み直され続ける。
  `stopServer` は `processUnloads(() -> true)` で列を流すので回り続けて抜けず、世代のタスクのメインスレッドの段も進まない（停止が終わらない）。
  そこで `ServerStoppingEvent` で全台を取り出した後に、列にある分を流す → ディメンションのメインスレッドの仕事（`ServerChunkCache.pollTask`）を進める、を列が空になるまで繰り返す
  （`ChunkUnloadDrain`。上限 30 秒。列は access transformer で開ける）。アンロードの書き込みで tick が重いと起きやすいので、#84 で軽くすれば起きにくくなるが、バニラの手順の穴なのでこの手当ては残す
- **`setRemoved` でディレクトリを消さない理由**: ブロックを運ぶ MOD の経路でも呼ばれ、運んだ先で同じ ID を引き取る（下の `TAKEN_OVER`）。ADR 0124 の内蔵ディスクと同じ考え。残ったディレクトリの掃除は #564

### 自動保存を回して書く理由と予算

fsync は中身の大きさによらず時間がかかる（開発機の D: ドライブで 1 回約 19 ms。SSD なら数 ms）。全台を数 tick に集めると、1,000 台で数秒止まる。
そこで `AutosaveRotation` が、tick ごとの書き込み（fsync）の回数の予算 `autosaveWritesPerTick` で回して書く。

- 回数で数える: `identity` のある台は 1、ID を振る（`owner.bin` を書く）台は 2。止める上限も同じ回数で数える（予算 × `autosaveQuiesceTicks`）
- 毎 tick「書く → 飛ばす → 止める」の順。書くのは止めた順で、`READY` の台を予算が尽きるまで。予算待ちの `READY` の台は飛ばさない（止めている間は新しい step が先へ進まないので、ふつうは `READY` のまま。ただし止めた後に起こされた待機点型が step を1回だけ始める一瞬は TRANSIENT になる。下の「追記（#1035）」）。前の台が `READY` でないときだけ追い越す
- `autosaveQuiesceTicks`（仮 4）は `READY` になるまでの待ちにだけ掛ける。過ぎたら飛ばし（前の世代を残す）、次の周期の先頭に回す
- 予算を超えた分（回数 2 の台で残りが 1 のとき、書く前の確かめで振り直したとき）は次の tick の予算から引く。1 tick の書き込みは最大で予算 + 1
- 台数で数えない理由: ID を振る初回に予算待ちが `autosaveQuiesceTicks` を超え、飛ばすか止める時間が延びるかのどちらかになるため
- **仮の値は 1 回**（プランの仮 16 から下げた）。開発機で測ると、予算 16 では 100 台の一巡の間の tick が平均 375 ms、2 回では 1,000 台の一巡の間の平均が 55 ms になった（fsync 約 19 ms × 回数）。1 回で平均約 34 ms（`docs/load-test.md` の「#81 の後の結果」）。1,000 台の一巡は、ID を振る初回で約 2,000 tick、2回目から約 1,000 tick で、周期 6000 tick より短い。確定は #251、書き込みのスレッド（#84）ができたら上げられる
- **CI の検査は書き込みを除いた MSPT で見る**（#84 で壁時計の MSPT に戻した。ADR 0084）: 書き込みは #84 までメインスレッドで同期して fsync するので、一巡の間の壁時計の MSPT は、ほぼディスクの fsync の時間になる（開発機で fsync が詰まり、100 台の一巡の平均が 78.91 ms・p50 1.76 ms・最大 664 ms になったことがある）。CI の負荷試験は、書き込みの時間を除いた tick の平均（50 ms 未満）、1 tick の書き込みの回数（予算 + 1 以下）、一巡の tick 数（`2 × 台数 ÷ 予算 + autosaveQuiesceTicks + 2` 以下）を確かめ、壁時計の値は表に出すだけにする
- **アンロードは延ばせない**: 1 tick の書き込みは「その tick にアンロードされるチャンクの台数 ×（1 か 2）」。`ChunkMap.processUnloads` は 1 tick に最低 200 チャンクをアンロードの列に積み、列の仕事（`ChunkEvent.Unload` と保存）は tick の時間が残っている間か、列が 2,000 件を超えた分を流す。最悪は 1 tick に全台（ふつうは 1 つのチャンクの書き込みで時間を使い切るので、1 tick に 1 チャンク分。#540 の測定）。#81 ではこれを受け入れて負荷試験で測り（`docs/load-test.md` の「#81 の後の結果」。1 tick に 48 台で 1.1 秒、90 台で 2.4 秒）、#84 で解く（メインスレッドは写しを作るだけにする）

#### 追記（#1035）: READY を見た後の取り出しの一瞬の TRANSIENT

上の括弧の「止めている間は `READY` のまま」は成り立たない（#1020）。止めた後に起こされた待機点型のプロセスは、ワーカーが step を1回だけ始め（`rt.thread` を登録）、CPU の許可が取れずに燃料待ちへ戻る。その間はスレッドを持つので待機点ではなく TRANSIENT（ADR 0043）。
接続層の `writeIfReady` が handle の `READY` を見てから `SKIP_IF_TRANSIENT` で取り出すまでにこの窓に当たると、取り出しは `null` を返す。前はこれを「書いた（0 回）」と数えたので、`AutosaveRotation` がその台を列から外し、その周期の保存が黙って抜けた。

- 取り出しの `null` は core の `AutosaveCapture.writeOrNotReady` で受け止める: handle の判定を読み直し、`READY` でなければ `NOT_READY`（次の tick に取り直す）。`READY` なら、その場で1回だけ取り直し、また `null` なら、もう一度読んで `READY` でなければ `NOT_READY`、`READY` なら今までどおり 0（書いたものとして数える）
- **`NOT_READY` は、返す時点で handle が `READY` でないときだけ返す**: `READY` のまま `NOT_READY` を返すと、`tick` はその台を書きも飛ばしもせず（飛ばすのは `READY` でない台だけ）、周期が終わらない。待っても写せない台（ID の確定待ち・保存の場所がない・持ち主がない・CRASHED・復元の途中など。理由は接続層と core に散っている）は `READY` のまま `null` を返すので、0 で外す。`null` の理由を列挙して残りを `NOT_READY` にする形は、理由が増えたときに周期が止まるので採らない
- **判定は handle（止めたときの台）で読む**: 取り出しは slot の今の台から取るので、電源を入れ直した直後は別の台（起動中で TRANSIENT）になりうる。今の台の判定で決めると `tick` の判定（handle）と食い違う
- **取り直しは1回だけで、写しが取れたら取り直さない**: 窓は数ロック分の長さで、読み直しの前に閉じることがある（そのときに 0 にすると直らない）ので1回取り直す。`null` の取り出しはロックの中で何も変えずに返るので、もう一度呼んでも安全。写しを返した取り出しは差分の基準などを進めているので、二度は取らない
- 窓は1回の起こしにつき1度で閉じる（止めている間は燃料待ちの起こしがない）。`NOT_READY` は予算を使わないので、1 tick の書き込みが予算 + 1 以下で、一巡の tick 数の検査の式も変わらない
- **止めてからの tick 数が上限の台が窓に当たったとき**: `Quiesced.age` は予算待ちの間も進むので、定常状態（列が `autosaveQuiesceTicks` tick の間に書ききれない。止める上限は `autosaveQuiesceTicks × 予算` 回で、既定（`autosaveQuiesceTicks` 4・`autosaveWritesPerTick` 4。ADR 0084）なら 16 回なので、回数 1 の台で 16 台超、ID を振る回数 2 の台で 8 台超）の列の後ろの台は、書く番が来た時点で `age == autosaveQuiesceTicks` になる。その台が窓に当たって `NOT_READY` を返すと、同じ tick の「飛ばす」段（`age >= autosaveQuiesceTicks` かつ READY でない）にそのまま掛かり、次の tick に取り直せない。そこで、その tick の「書く」段で `NOT_READY` を返した台には `hitWindow` を立て、「飛ばす」段はそれを見て外さず、次の tick に取り直させる。延ばすのは窓に当たるたびに 1 tick で、1 台につき合計 `autosaveQuiesceTicks` tick まで（窓に当たり続ける台でも周期は終わり、飛ばした台は次の周期の先頭に回る）。書く段の前に READY でなかった台（本当に待っている台）は延ばさない
- 待機点・スケジューラの判定は変えない（窓をなくすのは熱い道の変更で、PR #1036 が採らなかった）。取り直した回数は `ServerMachines.Stats.autosaveTransientRetries`（負荷試験の出力にも出す）
- 1.20.1 には今この自動保存の経路がない。移植のときに同じ `AutosaveCapture` を通す

#### 追記（#1098）: 断った理由を取り出しの結果で分ける

上の追記（#1035）の「`null` を受けて handle を読み直す」形を改める。プロセスが複数ある台では、2 回の取り出しがそれぞれ別の一瞬の TRANSIENT に当たり、どちらの後の読み直しまでにも `READY` へ戻ることがある。そのとき写しがないのに 0（書いた）を返し、その周期の保存が黙って抜けた（#1035 で塞いだ形の 2 回目）。読み直しや取り直しの回数を増やしても確率が下がるだけで直らない。

- **取り出しの結果を `CaptureAttempt` にする**（core の `persist`。内部の型）: `Captured`（写せた）・`Transient`（待てば写せる）・`Declined`（待っても写せない）。`Transient` は `Machine.captureCopyAttempt` の中、カーネルロックの中の `SKIP_IF_TRANSIENT` の判定が TRANSIENT だった 1 か所だけで付ける。ロックの外で判定を読み直して決めない（同じ競合がまた入る）。ほかの断り（復元の途中・冷えた起動待ち・CRASHED、マシンや entry がない・取り出し済み、接続層の claim の待ち（#869）・置き場がない・持ち主がない）はすべて `Declined`。理由が増えても、待てば写せると分かるもの以外は `Declined` に落ちるので、上の追記で退けた「`null` の理由を列挙して残りを `NOT_READY` にする」形にはならない
- 差分の基準が使えず全体を取り直す経路（`MachineSaveStore.captureAndSubmitAttempt`）でも、取り直しの断りの理由をそのまま返す（1 回目の写しは差分の写しで入れていない。差分の写しは基準を進めないので、次の tick に最初からやり直してよい）
- **`AutosaveCapture.writeOrNotReady` は結果だけで決める**: `Captured` はその回数、`Transient` は `NOT_READY`（その場で取り直さない）、`Declined` は 0。handle は読まない（引数からも外した）。今までの `captureSnapshot`・`captureCopy`・`capture`・`recapture`・`captureAndSubmit` は、結果型の関数の上の薄い包み（`valueOrNull`）として残す
- **「`NOT_READY` は handle が `READY` でないときだけ」の決まりをやめ、周期が有限で終わることは飛ばす段の上限で保つ**: `Transient` を返した時点で handle が `READY` に戻っていることは普通にある（窓が閉じた後、電源を入れ直した直後で handle が止めたときの台・取り出しが起動中の今の台を見ているとき、再起動を繰り返す台）。`AutosaveRotation` の飛ばす段は、`hitWindow` の台を readiness によらず延ばす tick（合計 `autosaveQuiesceTicks`）で数え、使い切ったら `READY` でも `close` して飛ばす（次の周期の先頭に回す。書いたものには数えない）。`hitWindow` でない `READY` の台（予算待ち）は今までどおり飛ばさない。1 台を止めておくのは最長 `2 × autosaveQuiesceTicks` tick
- 電源を入れ直した直後の台は、前は handle が `READY` なので 0（書いた）として外していた。今は延ばした後に飛ばし、次の周期に回す（その周期の保存は前の世代のまま。書いた数ではなく飛ばした数に出る）
- `NOT_READY` は予算を使わないので、1 tick の書き込みの上限（予算 + 1）と一巡の tick 数の検査の式は変わらない。`ServerMachines.Stats.autosaveTransientRetries` は `Transient` で `NOT_READY` を返したときに増やす。待機点とスケジューラの判定は変えない

## マシンの ID と持ち主（epoch 方式）

- BE の NBT に `MachineId`（UUID の正規の小文字。`CanonicalUuid` で検査）・`SaveGeneration`・`OwnerEpoch`（0 以上 2^62 以下）。外れた値は「ID なし」
- BE は「NBT から読んだ生の値」と「確定した ID」（`identity`）を分けて持ち、`saveAdditional` は確定した ID があればそれを、なければ生の値を書き戻す
- `owner.bin`: magic `KIBO`、版 u16 = 1、epoch（i64）、持ち主のディメンション（`writeUTF`）と座標（3×i32）
- **索引**（`MachineIdIndex`。UUID → 持ち主）: `claim` に通った・ID を振った、**読み込み済みの BE** を入れ、`onChunkUnloaded`・`setRemoved` で外す。マシンが動いているかは問わない（`onLoad` の時点ではまだ復元を始めていない。復元は順番待ちから次の tick 以降に始める。ADR 0085。複製の検出に要るのは「同じ UUID の BE が2つ読み込まれていること」）
- `claim`（サーバーの `onLoad`、まだ ID のない読み込み済みの BE の `loadAdditional`）の判定順:
  1. 値の検査に通らない → 新しい UUID（`NEW_ID_INVALID`）
  2. 索引に同じ UUID の別の持ち主 → 新しい UUID（`NEW_ID_DUPLICATE_LOADED`）
  3. `owner.bin` がない → 自分を持ち主にする（`KEPT`）
  4. 持ち主が自分 → `KEPT`（NBT の epoch が古ければ直す）
  5. 持ち主が別で、NBT の epoch が記録以上 → epoch + 1 で引き取る（`TAKEN_OVER`）
  6. 持ち主が別で、NBT の epoch が記録より古い → 古い写し。新しい UUID（`NEW_ID_STALE`）
  - `owner.bin` が読めない・壊れている → 新しい UUID（`NEW_ID_UNREADABLE`）。例外はチャンクの読み込みの外に出さない
  - `owner.bin` の読み書き（#585、ADR 0084 の規則 7a）: 判定はメインスレッドでその場で決めるが、`owner.bin` はメインスレッドで書かない。引き取り（5.）は書き込みのスレッドの列に入れ、
    `owner.bin` がなかった（3.）・新しい UUID は、その ID の最初の世代の前に書く。読むのは、覚えておらず、先読み・開いたときの根の名前でも分からない ID だけ。
    書く前に落ちても、次の読み込みで同じ判定に戻る（ADR 0084「失う場面」）
  - 読みの要る claim の待ち（#869、ADR 0084 の「読みの要る claim の待ち」）: サーバーのメインスレッドは読まない（マシンのある台が `/data merge` で ID を得たときだけ例外。ADR 0084 の規則 7a）。読みが要るときは claim を待ちにし、
    先読みのスレッドか書き込みのスレッドが読んだ後の tick に、ID ごとに来た順で、この判定順のまま確定する。待つ間の BE は索引に入れない
    （索引に入るのは確定してから。同じ ID の写しが同じ tick に待てば、先の台が通り、後の台が 2. になる）
- **書く前の確かめ**: `MachineSaveStore.write` は、覚えている `owner.bin` の持ち主と epoch が BE と合うかを確かめ、合わなければ新しい UUID に振り直して書く（`WriteResult.reassigned`）
- **持ち主の欄1つでは足りず、一覧でなく epoch にした理由**（回答 A）: ブロックを運ぶ・`/clone` で写すと、同じ UUID を持つ NBT が複数できる。持ち主の座標だけだと「運んだ先の正しい引き取り」と「古い写しの読み込み」を区別できない。持ち主の一覧（運んだ履歴）は増え続け、どれが最新かも分からない。epoch は引き取るたびに 1 上がり、運んだ BE 自身が最新の epoch を持つので、運び戻しは何度でも引き取れ、引き取りの前に写された NBT は古い写しとして新しい UUID になる（取り違えは各写しにつき最大1回）
- **確定した ID は `loadAdditional` で変えない理由**: `/data merge` で `MachineId` を書き換えると `claim` を飛ばして他のマシンのディレクトリを指せるため。変化は debug でログに残して無視し、次の `saveAdditional` が確定した値で上書きする。取り出し（ID を振る）が `onLoad` より先に来たとき（置いた直後の tick）も、`onLoad` の `claim` は確定した ID を変えない

## 世代のファイルとチャンクの印

- `<uuid>/<世代>.bin`（10進。`0` か先頭が 0 でない19桁まで）。次の世代は「BE の世代 + 1」と「このサーバーが書いた最新 + 1」の大きい方。2^62 を超えるなら新しい UUID に振り直す
- **NBT が指す世代を `ChunkDataEvent.Save` で決める理由**: `saveAdditional` は `/data get block`・`/clone`・ピックブロック・ストラクチャーの保存からも呼ばれ、呼び元を区別できない。チャンクの保存は遅れることがある。`ChunkDataEvent.Save` の `getData()` はチャンクのファイルに書く `CompoundTag` そのもの
- **印を持ち主の位置のタグだけで動かす理由**: `getBlockEntityNbtForSaving` は BE がなければ `pendingBlockEntities` の生のタグを返すので、worldgen のストラクチャーや読み込まれていない BE の、持ち主でない写しのタグもチャンクの NBT に入る。これで印が戻ると、NBT が指す世代を消してしまう。タグの座標とイベントのディメンションが覚えている `owner.bin` の持ち主と合うときだけ動かし、合わなければ `NOT_OWNER`・`UNKNOWN_ID`（debug でログ）。戻す向き（`MOVED_BACK`）・同じ値（`UNCHANGED`）ではファイルを消さないのも同じ理由
- **残す世代**: 印が進んだ（`ADVANCED`）ときだけ、「今の印」「前の印」「2つ前の印」「覚えている最新」と、印より大きい世代を残して、ほかを消す
  - **「印より小さいもののうち最大」で選ばない理由**: `ChunkMap.save`（ChunkMap.java 790〜796）は `ChunkDataEvent.Save` を投げてから `this.write`（IOWorker の非同期の書き込み）を呼び、メインスレッドが書き終わりを待つのは `flushWorker`（停止の `saveAllChunks(true)`）だけ。印が進んだ時点では、ディスクのチャンクはまだ前の印を指している。「印より小さい最大」では、戻す向きの後（g7 → g5 → g8 で g5 が消える）や、チャンクの保存の間に2回書いたとき（印 g7 で g8・g9 を書き、印が g9 に進むと g7 が消える）に、ディスクのチャンクが指す世代を消しうる
  - **差分の世代の基準も残す（#83、ADR 0083）**: 残す世代（と印より大きい世代）が差分の世代なら、それが指す全体の世代と、置き場が覚えている今の基準も残す。
    基準はファイルの先頭の `DELTA_BASE` 節から引く（覚えていなければ頭だけ読む）。頭を読めなければ、その回はその UUID の世代を1つも消さない（最大 3 回で掃除が再開する）
  - **巻き戻しの世代と書き込み待ちの世代も残す（#84、ADR 0084 の規則 10・11）**: 残す候補のうちディスクにない世代があれば、それより小さい世代のうちディスクにある最大のもの（と、その基準）も残す。
    予約して完了を受け取っていない世代と、その基準も残す。NBT が指す世代のファイルがないときは、それより小さい世代のうちディスクにある最大のものに戻す（ADR 0084 の規則 9。「ファイルがなければ冷えた起動」を改めた）
  - **前の印を2つ覚える案を採った**: IOWorker は同じチャンクの未処理の書き込みの `data` を差し替える（IOWorker.java 132〜133）ので、同じチャンクの保存が短時間に2回起きると、間の NBT は一度もディスクに載らず、ディスクは2つ前の印を指していることがある。ファイルが1つ増えるだけで形式は変わらない。前の印はメモリの上だけに持ち、保存しない（再起動後は `claim` で読んだ世代が印になる）

## 保存データの外枠

- magic `KIBS`、形式の版（u16 = 1）、MOD のバージョン（`writeUTF`）、UUID（2つの i64）、世代（i64）、続いてファイルの終わりまで節の並び
- 節は「種類（u16）・節の版（u16）・長さ（u32）・中身」。知らない節・版の違う節は読み飛ばす（中身は残す）。節の数は書かず、節の始まりでファイルが終わったら終わり
- 種類: `KERNEL`（1）・`PROCESS_ABI`（2）の中身は #82。`DELTA_BASE`（5、版 1）は #83（ADR 0083。差分の世代の先頭に1つだけ）。`KILLED`（3、版 1）は u32 の個数 + i32 の pid の並び + u8 の理由（0 `NONE`、1 `INIT_KILLED`、2 `BOOTING`、3 `REBOOT_PENDING`）

## プランからの違い

- `MachineSnapshotSource.build` に MOD のバージョンの引数を足した（外枠に書くため。写しの側が MOD のバージョンを知らない）
- `MachineSnapshot.coldBootReason` は、知らない理由の値で `null` を返す（値そのものは `coldBootCode`）。判定は `requiresColdBoot`
- 外枠に節の数を書かず、ファイルの終わりまで節を読む（足すときに数を直さなくてよい）
- 写しそのもの（`captureCopy`）は `internal`。接続層には `captureSnapshot` だけを出す
- `autosaveWritesPerTick` の仮の値を 16 から 1 に下げた（上の「自動保存を回して書く理由と予算」）
- 前の印を2つ覚える案を採った（プランは実装に任せていた）

## 決めていないこと

- 各節の中身、プロセス以外のカーネルオブジェクトの写し（#82）
- 残ったディレクトリ（ID のない・印のない台）の掃除（#564）。書き込みのスレッド・圧縮・差分は #83・#84 で決めた（ADR 0083・0084）
  - 追記（#564）: ADR 0564 で決めた。`owner.bin` の位置のチャンクにその ID のケースがあるかで判定し、起動の後とコマンドで走らせる（猶予・安全の上限つき）
- 復元と冷えた起動へのフォールバック（#85）、殺したプロセスへの通知（#86）、MOD のバージョン違い（#88）
  - 追記（#88）: MOD のバージョン違いは ADR 0088 で決めた。外枠の形は変えず、書いてある MOD のバージョンを戻すときに比べる
- 仮の値（周期・予算・待ちの上限）の確定（#251）
