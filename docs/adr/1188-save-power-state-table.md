# 1188: 保存・復元・電源の状態表

- 状態: 採用（ADR 0081 の「ライフサイクル」と、0085 の「電源の状態の変わり方」「2 つの印」を、この表に置き換える。0081・0085 の各節は経緯として残す）
- Issue: #1188（task。Epic #80）。出どころは設計書 `docs/design/stage1-basic-os.md` の決定 10・原則 G10（2026-12-05 オーナー承認。#1181）。原則の節は決定 13
- 前提: ADR 0030（状態保存の PoC）、0049（起動）、0081（待機点保存のライフサイクル）、0082（節の中身）、0084（書き込みのスレッド）、0085（復元）、0086（殺したプロセスの通知）、0087（復元のイベント）、0088（MOD の版の違い）、0124（内蔵ディスク）、0131（プレイヤーの権限）、0306（`kibi:power`）、0564（掃除）、0635（起動ループの抑止）、0719（マシンの上限のコンフィグ）
- 後続: #1189（全マスのテスト。下の「テストの対応」）、#1248（その網羅の機械的な確かめ）、#132（チャンクの外での休止）、#128（電力）、#133（チャンクローダー）、#224（1.20.1 への移植）、#269（p2 の保存）、#1221・#1222・#1223（下の「今の実装と食い違うマス」）
- 番号は Issue 番号にそろえている
- 追記（#1281）: 原則（ディスクとプロセス）・状態・事象・表・空けておく行・1.20.1・テストの対応は、[docs/design/persistence.md](../design/persistence.md) に移した。今の決まりはそこ。この ADR の「この表」「下の「テストの対応」」は移した先を指す
- 追記（#1282）: 残っているものからどう戻すかの今の決まりは、[docs/design/persistence.md](../design/persistence.md) の「保存の規則」。決定 5 の「#249 の後に人に聞く」は、公開の前に #1320 で 1 回だけ保存の形を上げる形に置き換わった（2026-12-24 承認）
- 追記（#1319）: サーバーの OS ごと落ちたときの逆向きの食い違いと、残る穴（rename の永続化）は、[docs/design/persistence.md](../design/persistence.md) の「原則（ディスクとプロセス）」

## 背景

保存・復元・電源の状態は、別々の印に散っている。

- マシンの `MachineState`（STOPPED・RUNNING・STOPPING・CRASHED）
- 起動・再起動の印（`bootingValue`・`rebootRequested`・`rebootNotified`・`rebootDueTick`）と、写しに書く冷えた起動の理由（`ColdBootReason`）
- ケースの電源（`ComputerCase.poweredOn`・NBT の `PoweredOn`）、表示（`ComputerStatus`・`ComputerError`）、復元の順番待ち（`isRestorePending`）、claim の待ち（`CaseBlockEntity.isClaimDeferred`）
- 復元の印（`restoringValue`・`restoreHandle`・`coldBootPending`）
- 保存の判定（`SaveReadiness`）、取り出しの quiesce、書き込み中（`CaseBlockEntity.pendingSave`・`MachineSaveStore.inFlight`）

全体の「状態 × 事象 → 動作」の表がなく、追記で継ぎ足された（#589・#640・#641・#671・#677・#696・#698・#808、#1020→#1035→#1098）。
ADR の文もコードからずれている（例: ADR 0085 の冷えた起動の表は 14 行で、`OVER_LIMIT`（#719）がない）。この ADR は今のコードを読んで表にし、これからはこの表を正とする。

## 決定

1. 状態は、印の直積ではなく、実際に起きる組に名前を付けた **13 の合成状態**（S01〜S12 と S14。S13 は電力不足のために取っておく行で、マスは書かない）にする。取り出しの quiesce と書き込み中は、どの状態にも重なる**直交の印**（Q・W）として別に書く。
2. 事象は **E01〜E27** にする。マスの ID は `S<状態>×E<事象>`（例: `S09×E01`）。#1189 のテストはこの ID で参照するので、**ID は振り直さない**。足すときは末尾に番号を足し、消すときは欠番にする。
3. 事象ごとに「状態 → 次の状態・動作」の表を置く。起きないマスも「起きない（理由）」と書き、空欄にしない。似た動作の状態は 1 行にまとめ、行の先頭に含むマスの ID を並べる。
4. 実装の場所は「クラス.メソッド」で書き、行番号は書かない。
5. **保存形式は変えない。** MOD の更新をまたぐ互換は、v0.1.0 までは今のまま（MOD の版が違えば冷えた起動。ADR 0088）にし、#249 の後に人に聞く（決定 10）。
6. 今の実装が表の想定と違うマスは、直さずに下の「今の実装と食い違うマス」に挙げ、Issue にした。
7. 自動保存が飛ばすのは、待てば着く `TRANSIENT` の台だけにする。`UNSAVEABLE` の台は、保存できないプロセスだけを写しの中で落として書く。init が `UNSAVEABLE` の台は書かない（#1274。下の「決めたこと（細部）」）。

## 決めたこと（細部）

- **「持ち主の変更」は 2 つに分けた**: `owner.bin` の epoch（E19。マシンの ID が変わりうる）とプレイヤーの権限の持ち主（E20。状態を変えない）。Issue の「持ち主の変更」はどちらとも読めるため
- **自動保存が飛ばすのは TRANSIENT の台だけ**（#1274。ADR 0081・0086 の決定に戻した）: `AutosaveRotation` は、handle の判定が TRANSIENT でない（`SaveReadiness.isCapturable`）台を書く。UNSAVEABLE は待っても変わらない（本番では主に p2 のコンポーネント。保存は #269）ので、飛ばすと、そのプロセスが常駐する台は自動保存が一度も書かれず、異常終了でいくらでも古い状態に戻る。そこで、そのプロセスだけを写しの中で落として残りを書く。init が UNSAVEABLE の台は、周期ごとに冷えた起動の世代を書くだけになるので、`Machine.captureCopyAttempt` が `SKIP_IF_TRANSIENT` を `Declined` で断る（アンロード・停止の `KILL_TRANSIENT` は今までどおり `INIT_KILLED` の世代を書く）
- **CRASHED と S11 の間（知らせが届くまで）**: 知らせは通知の列に積まれ、`MachineScheduler.tick` の配りが予算の半分で打ち切って持ち越すので、ケースには次の tick 以降（混んでいれば複数 tick 後）に届く。その間は S11・S12 のまま周期に入りうる。自動保存では、S12 は `Declined`、S11 は TRANSIENT でなく、init が UNSAVEABLE でもなければ写しうる。電源は知らせが届いた tick に切れ（`poweredOnChanged` が `setChanged` を呼ぶ）、そのあとの保存には `PoweredOn` 偽が入る。アンロード・FULL でなくなった・停止は `settleStoppedMachine` で先にそろえる（知らせを待たない）
- `ComputerStatus`・`ComputerError` は保存しない。S02 はアンロードで OFF に戻る（`PoweredOn` が真の #808 の台だけは、次の読み込みで復元し直す）

## 今の実装と食い違うマス

直さずに一覧にし、Issue にした（どれも「依存: #1188」。保存形式は変えない）。

| ID | マス | 今の振る舞い | 表の想定 | Issue |
| --- | --- | --- | --- | --- |
| D1 | S04×E21（保存元なし） | ID がない・新しい ID の世代 0・書き込みの期限切れで冷えた起動にするとき、接続層は `ComputerCase.startRestore` で直に `boot` する。`ColdBootCause` の `NO_IDENTITY`・`NEW_ID`・`WRITES_PENDING` はどこからも出ず、`RestoreListener` も呼ばれない（数え口は `restoreFallbacks` でなく `restoresColdStart`） | ADR 0085 の表どおり、この 3 つも冷えた起動の理由として知らせ・ログ・数え口に出る | #1221（解消。E21 の「保存元なし」の行。数え口は `restoresColdStart` と `restoreFallbacks` の両方に入り、`Cold-booting ...` の行は DEBUG に下げて INFO は知らせの 1 行だけ） |
| D2 | S04×E10、S04×E18 | `turnOff`・`partsChanged`（と `powerLost`）は `isRestorePending` を下ろすが、`RestoreQueue` から外さない。残った台は順番が来たとき何もしないが、その tick の `restoresPerTick` の枠を 1 つ使う | 印を下ろす経路は、列からも外す（`RestoreQueue.remove` の KDoc の「電源を切った」） | #1222（解消。電源ボタン・部品の変更の後に、印が下りていれば `ServerMachines.cancelRestore` で外す。`powerLost` は #128 で呼び手を足すときに同じ処理を通す） |
| D3 | S03×E16 | claim の待ちの間に壊すと、ID が未確定（`currentIdentity` が `null`）なのでディレクトリを消さない（後で掃除が拾う） | プレイヤーの破壊・爆発は、そのケースのディレクトリを消す（ADR 0081） | #1223（解消。`deleteSaves` は待ちを取り消さず、置き場の `deleteWhenClaimed` で「確定したら消す待ち」に変える。`pollDeferredClaims` が確定の順のまま判定し、`KEPT`・`TAKEN_OVER` なら索引から外して `delete`、それ以外は索引から外すだけ。後ろに並ぶ同じ ID の写しの判定より前に片付けるので、写しは重複にならない。生の ID だけでは消さない） |

## 比べた案

- **状態の直積の表**: `MachineState` 4 × 旗 × 電源 × 復元の段 × 保存の段は、起きない組がほとんどで読めず、#1189 で全マスを回せない。採らない
- **20 列近い 1 枚の表**: 事象ごとの小さな表のほうが、マスごとに実装の場所と根拠を書ける。採らない
- **ADR 0081・0085 の本文を書き換える**: 追記の多い ADR に要約を書き足さない（決定 11）。冒頭からこの ADR にリンクするだけにした
