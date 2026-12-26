# 1182: 本番でスレッドを持つ待ちの決まり（段2の燃料待ち）と、BLOCKING をテスト専用にする

- 状態: 採用
- Issue: #1182（task）。方針は設計書（ステージ1の基本 OS。#1181 のオーナーのコメント、2026-12-05 承認）の「決定 3」と G1
- 前提: ADR 0043（カーネル。`BLOCKING` / `WAIT_POINT`）、0047（燃料のスライスと、スレッドを持つ待ち手の順番）、0316・0329（p1 の待機点化と燃料切れの待ち点・段2）、
  0738（持ち主ごとの公平）、0757（p2 の待機点と燃料切れの待ち点。燃料待ちのスレッドを枠に数えない理由）、0719（マシンごとの上限のコンフィグ）
- 後続: #251（仮の値の確定）
- **追記（#1266）**: 下の「専用の上限はない」「数える上限を足さない」「スレッドの数の持ち主ごとの枠は置かない」と、「採らなかったもの」の 1 つ目は
  改めた。スレッドを持つ待ちに枠（1 台・持ち主・サーバー全体・持ち主ごとの保証分）を置き、取れないプロセスだけを終える。「殺しても、スレッドの数を本当には
  減らせない」は誤りだった（終えればスタックを抜け、ワーカーはプールに戻る）。`maxBlockingProcesses` 系のフィールドは、テスト専用でなくこの枠の値になった
  （コンフィグのキーは新しい名前）。ワーカーのスタックは `scheduler.workerStackKiB` に分けた。今の決まりと値は設計書（`docs/design/resources.md`）の「スレッドを持つ待ちの枠」「ワーカーのスタック」。
  スレッドを持つ待ちの種類・`WorkerPool` に上限を付けないこと・公平と飢えの防ぎ方・段2を `NOEXEC` にしないことは変わらない
- 注記（#1198）: 下の「運用の見える化」の段2の理由のログは、読み込みでなく `exec`・復元で出す（`FuelYieldRejectionLog` はなくなった）。今の決まりは設計書の
  3.13 節
- 番号は Issue 番号にそろえている

## 背景

本番の `exec` は、待機点に変換できない作りを p1・p2 とも `NOEXEC` で断る（#367・#844）。`ProcessKind.BLOCKING` で動くのは、テストで変換をかけずに
読み込んだものだけになった。一方で、待機点型（`WAIT_POINT`）のプロセスでも、燃料切れを待ち点にできないところでは、スレッドを持ったまま燃料を待つ。
この「本番に残るスレッドを持つ待ち」の決まりが 1 か所になく、飢えの後追い（#737・#742・#956・#1085）が ADR 0047 の追記に積み重なった。
ADR 0043・0316・0329 の本文は、今も `BLOCKING` を本番の 1 種として書いている。

設定の `scheduler.maxBlockingProcesses`・`scheduler.maxBlockingProcessesPerOwner`・`machine.maxBlockingProcesses` が段2の燃料待ちに効くかを確かめた
（下の「確かめたこと」）。効いていなかった。

## 確かめたこと

- **3 つの設定が数えるのは `ProcessKind.BLOCKING` だけ。** 1 台の枠は `Machine` のプロセスを作るところ（`kind == BLOCKING` のときだけ数えて
  `MachineScheduler.reserveBlocking` を呼ぶ）、全体と持ち主ごとの枠は `reserveBlocking`・`releaseBlocking`、返すのは `ProcessRunner` の終わり。
  待機点型がスレッドを持って燃料を待っても、どれにも数えない（ADR 0757 の「選ばなかったもの」で、数えない形を選んでいる）。
- **本番の `exec` は `BLOCKING` を作らない。** `BLOCKING` になるのは、`SchedulerInternals.asyncifyExecutables = false`・`meterExecutables = false`
  （テストの設定。接続層は渡さず、`MachineScheduler(config)` は既定の `SchedulerInternals()` を使う）と、テストで `Program.load` などから直接
  読み込んだものだけ。止まりうる import を使わない p1（#384 の道）も待機点型になる。
- よって、本番では 3 つの設定は何も数えていなかった。テスト `AsyncFuelTest` の「#1182」の 2 本で、枠をすべて 0 にしても段2のモジュールを
  `exec` でき、燃料を待つ間も枠の数が 0 のままであることと、止まりうる import を使わない p1 が待機点型になることを確かめる。

## 決めたこと

### 本番でスレッドを持つ待ちは、次のものだけ

待機点型のプロセスは、入力・イベント・タイマー・ホスト呼び出しの待ちでも、燃料切れでも、ふつうはスタックを空にして戻り、スレッドを持たない
（ADR 0316・0329・0757）。例外は次の 3 種類だけで、**これ以外の待ちはスレッドを持たない**（不変条件）。1 と 3 は、同じ巻き戻せないところ
（`ProcessRunner.onFuelExhausted`）で、燃料の残りによって分かれる。

1. **巻き戻せないところでの燃料待ち**（状態は `WAITING_FUEL`、数え口は `fuelBlockingWaits`）。段2はその代表:
   - 段1（燃料切れも待ち点にする変換）を断られて段2（入力待ちだけの待ち点）に落ちたモジュールの中の燃料切れ（`Program.fuelYield` が偽。
     p1 は ADR 0329 の #339、p2 のコンポーネントはモジュールごとに ADR 0757 の #803）。
   - 段1のモジュールでも、止まりうる関数に戻らずに葉の関数で前借りの上限（`FUEL_OVERDRAFT_LIMIT` = 50,000）まで計算し続けたとき（#477、ADR 0047）。
   - モジュールの start 関数の中、インスタンスを作っている途中、ホスト関数の中から呼んだゲスト（`cabi_realloc`・コンポーネントの realloc・
     post-return。#73）、コンポーネントのゲストからゲストへの呼び出しの下で、前借りでも抜けられなかったとき（#803）。
2. **作っている途中（`rt.loading != null`）の待ち**: インスタンスを作っている間の `block`・`awaitHost`・デバイスの呼び出し（ADR 0757）。燃料待ちではない。
3. **巻き戻せないところでの、スライスを譲る待ち**（状態は変えない、数え口は `fuelYields`）: 上の 1 と同じところで燃料切れになったとき、
   マシンの燃料が残っていて譲る相手がいれば（`yieldingLocked` が真。スライスを使い切っただけ。ADR 0047・#47）、スレッドを持ったまま CPU と
   許可を返して、CPU の待ち行列（燃料待ちの列に並ぶ道では、その列。#956・#1085）で待つ。燃料がないのではないので、譲った時点では
   `WAITING_FUEL` にせず、`fuelYields` に 1 回数えるだけで `fuelBlockingWaits` には数えない。取り直したときにその tick の燃料がなかった
   （か一時停止だった）とき、または燃料待ちの列に並んだものを起こす側に燃料がなくて起こせなかったとき（#1085）は、1 に移り、
   `WAITING_FUEL` にして `fuelBlockingWaits` にも 1 回数える（`fuelYields` の 1 回は取り消さない）。つまりこの待ちは、2 つの数え口の
   両方に 1 回ずつ入る（どちらの数え口の中でも 1 回だけ）。

設計書の G1 は「例外は 1 つだけ（段2の燃料待ち）」と書いていた。この ADR はその例外の中身を正確にしたもので、決定 3 の中身（段2は本番に残す・
`BLOCKING` はテスト専用）は変えない。上の 1 と 3 の中身は、どれも「燃料切れを待ち点にできないところでの待ち」で、決まり（下の上限・公平・飢え）は同じ。

### 上限

- **専用の上限はない。** スレッドを持って燃料を待つプロセスは、step の途中のワーカー（`KiBi-worker-*`）を 1 本ずつ持ち続ける。
  上界は「step の途中にいる（生きている）プロセスの数」で、1 台は `machine.maxProcesses`（仮 64）まで、サーバー全体には上限がない
  （最悪 64 × 台数。スタックは `scheduler.threadStackKiB`（仮 16 MiB）を予約するだけで、使った分しかメモリを取らない）。
- **ワーカーのプールに上限を付けない**（`WorkerPool`）。燃料待ち・ホスト呼び出し待ちのワーカーが仕事を塞いで、燃料を配る側や起こす側の step が
  動けなくなる（デッドロックする）ため。
- **数える上限を足さない。** 計算の途中のプロセスは上限を超えても止められず、できるのは「数えずに待つ」か「殺す・トラップする」だけで、
  スレッドの数を本当には減らせない（ADR 0757）。`exec` のときに段2のモジュールを断るのは、ゲストに見える新しい失敗になり、下の「段2を
  `NOEXEC` にしない」とも合わない。
- 燃料は台ごとに `fuelPerTick` までしか配らないので、スレッドを持つ待ち手が増えても、1 tick に動く量は増えない。同時に WASM を動かすのは
  許可（`scheduler.maxConcurrentMachines`）の数まで（ADR 0047・#350）。持ち続けるのは、待っているスレッドのスタックの予約と、コンポーネントの realloc・post-return の中で待つときに渡している途中の値だけ（値は RAM に数える。#1269。今の決まりは `docs/design/resources.md` の「CPU と RAM の勘定」の「メモリ」）。

### 持ち主ごとの公平

- 公平の順は「持ち主 → マシン → プロセス」で、優先度は入れない（ADR 0738・0047）。スレッドを持つ待ち手も、CPU を動かすときは許可
  （`PermitPool`）の巡回と組ごとの上限（`scheduler.maxConcurrentMachinesPerOwner`）を通るので、持ち主の間の順番はスレッドを持たない待ち手と同じ。
- スレッドの数の持ち主ごとの枠は置かない（上の「数える上限を足さない」と同じ理由）。

### 飢えの防ぎ方

正は ADR 0047 の「tick をまたぐ順番」以下の節。要点だけを書く（写さない）。

- スライスを使い切った側を燃料待ちの列の後ろに置く（`acquireCpu` の `afterSlice`。#742）。
- 起こす側が CPU の待ち行列の位置を予約する（`MachineCpu.reserve`・`cancelReservation`。#742・#737）。止められたスレッドには予約を入れない。
- スレッドがまだ付いているスレッドを持たない待ち手で、起こすのを止める（`Machine.fuelWakeBlockedBy`・`fuelWaiterThreadDetachedLocked`。#956）。
- 譲った時点で、燃料待ちの列の位置を決める（`acquireCpu` の `queued`。#1085）。

### 保存との関係

スレッドを持って燃料を待つ待機点型は、待機点にいない（`Machine.isAtWaitPointLocked` が偽）。保存の判定は `TRANSIENT`（待てば写せる。
`UNSAVEABLE` ではない）で、自動保存は前の世代を残し、`KILL_TRANSIENT` の取り出し（サーバーの停止など）は写しの中でだけ殺す。燃料が配られて
止まりうる関数の待ち点まで進めば `READY` になる。

### BLOCKING はテスト専用

- `ProcessKind.BLOCKING` は、変換をかけた道とかけない道を比べるテストの道具（`asyncifyExecutables = false`・`meterExecutables = false`・直接の読み込み）。
  `ProcessKind`・`SchedulerInternals`・`SchedulerConfig.maxBlockingProcesses`・`maxBlockingProcessesPerGroup`・`MachineConfig.maxBlockingProcesses`・
  `reserveBlocking` の KDoc にそう書いた。名前は変えない（テストの 35 ファイルに広がり、得るものが KDoc の印と変わらない）。
- ブロッキング型の枠（1 台・全体・組ごと）の実装はテストのために残す（`FairShareBlockingTest`・`ComponentExecTest` などが使う）。
- 保存形式は変えない。`KernelSectionCodec` の `BLOCKING` ↔ 1 の表は残す（古い世代のファイルを読めるように）。`BLOCKING` の復元は今も冷えた起動。

### 設定の 3 項目を外した

- `scheduler.maxBlockingProcesses`・`scheduler.maxBlockingProcessesPerOwner`・`machine.maxBlockingProcesses` を `KiBiConfig` から外し、1.21.1 の lang
  （`en_us`・`ja_jp`）の名前と説明も消した。本番では何も数えていなかったので、名前を変えて残すより外すほうが、設定が何を数えるかとコードが合う。
  `KiBiConfig.schedulerConfig`・`machineProfile` は、ブロッキング型の枠を設定せず `SchedulerConfig`・`MachineConfig` の既定（2,048・256・8）のままにする。
- **古い設定ファイル**（`kibicomputers-server.toml` に 3 つのキーが残っているもの）: NeoForge 21.1 の `ModConfigSpec.correct` は、spec にないキーを
  消して（`CorrectionAction.REMOVE`）書き直す（`neoforge-21.1.265-universal.jar` のバイトコードで、余ったキーを `Iterator.remove` で消す道を確かめた）。
  読み込みは落ちず、残ったキーは次の保存で消える。1.20.1 の `ForgeConfigSpec.correct` も同じ作り（NeoForge の `ModConfigSpec` はこれを引き継いだもの）で、
  1.20.1 はまだマシンが動かない（#224）。どちらも実際のファイルで読ませる確かめはしていない。
- ADR 0738 の「4つの上限」の表のブロッキング型の行と、ADR 0719 の (B) の `maxBlockingProcesses` は、コンフィグの項目としては、この ADR で外した。

### 段2を `NOEXEC` にしない

段2に落ちるのは、SIMD など段1の変換が扱えない作りを、止まりうる関数の中に持つモジュール。断ると、設計書の決定 2 の T2（変換して動くものは動かす）
の約束を狭めるので採らない（決定 3）。

### 運用の見える化

- 段2に落ちたモジュールは、読み込んだときに理由をログに出す（p1 は `FuelYieldRejectionLog`、コンポーネントは `ComponentProgram` の
  `FuelYieldRejectionLog`。同じモジュールで 1 回だけ）。
- 回数の数え口 `MachineScheduler.fuelBlockingWaitCount`（スレッドを持って燃料を待った回数。負荷試験が読む。#821。上の 1 で、
  3 から 1 に移った待ちも含む）、`fuelYieldCount`（燃料が残っていてスライスを譲った回数。#740）と、ワーカーの数
  （`WorkerPool.poolSize`・`activeSteps`）がある。`fuelYieldCount` は上の 3 だけの数ではない: 待ち点で巻き戻して譲った回（スレッドを
  持たない。`ProcessRunner` の巻き戻しの道）も足し、3 から 1 に移った待ちは `fuelBlockingWaitCount` と両方に数える。このため、
  上の 3 の回数を `fuelYieldCount` から、1 と 3 の合計を 2 つの和から読み取ることはできない（区別が要るなら数え口を分けて足す）。**今スレッドを持って燃料を待っている本数の数え口はない**（必要になったら足す）。

## 採らなかったもの

- 3 つの設定を「スレッドを持つ燃料待ちの数」に付け替えて、本番の新しい上限にすること（上の「数える上限を足さない」）。
- ワーカーのプールに上限を付けること（デッドロック）。
- `ProcessKind.BLOCKING` を `TEST_BLOCKING` などに名前を変えること（KDoc の印で足りる。テストの差分が大きい）。
- ADR 0043・0316・0329・0047・0757 の本文を書き換えること（冒頭か末尾の注記と、この ADR へのリンクにとどめた）。
