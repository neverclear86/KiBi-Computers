# 1188: 保存・復元・電源の状態表

- 状態: 採用（ADR 0081 の「ライフサイクル」と、0085 の「電源の状態の変わり方」「2 つの印」を、この表に置き換える。0081・0085 の各節は経緯として残す）
- Issue: #1188（task。Epic #80）。出どころは設計書 `docs/design/stage1-basic-os.md` の決定 10・原則 G10（2026-12-05 オーナー承認。#1181）。原則の節は決定 13
- 前提: ADR 0030（状態保存の PoC）、0049（起動）、0081（待機点保存のライフサイクル）、0082（節の中身）、0084（書き込みのスレッド）、0085（復元）、0086（殺したプロセスの通知）、0087（復元のイベント）、0088（MOD の版の違い）、0124（内蔵ディスク）、0131（プレイヤーの権限）、0306（`kibi:power`）、0564（掃除）、0635（起動ループの抑止）、0719（マシンの上限のコンフィグ）
- 後続: #1189（全マスのテスト。下の「テストの対応」）、#1248（その網羅の機械的な確かめ）、#132（チャンクの外での休止）、#128（電力）、#133（チャンクローダー）、#224（1.20.1 への移植）、#269（p2 の保存）、#1221・#1222・#1223（下の「今の実装と食い違うマス」）
- 番号は Issue 番号にそろえている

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

## 原則（決定 13）

**ディスクはその場で書き、プロセスは世代に戻る。異常終了の後は食い違いうる。**

- ディスク（`disk:<id>`・内蔵ディスク。ADR 0124）への書き込みは、ゲストが書いた時点でホストのファイルに入る。世代のファイルには入らない
- プロセスの状態（メモリ・fd の位置・待ち）は、最後に書けた世代に戻る（チャンクのアンロード・停止・自動保存の時点）
- そのため、サーバーが異常終了した後や、自動保存の前の世代に戻ったときは、「ディスクは新しく、プロセスは古い」ことがある（例: エディタが書き終えたファイルを、戻ったプロセスはまだ書く前だと思っている）
- 食い違いを防ぐ仕組みは、ステージ1では作らない。エディタの「保存の失敗で元を失わない」（#837）は、この前提の上にある。man への記載は決定 13 の別の作業

## スレッドとロック

表の「スレッド」の列は次の略号で書く。

| 略号 | スレッド |
| --- | --- |
| M | サーバーのメインスレッド（tick・チャンクのイベント・ブロックの操作・通知の配り（`MachineManager.tick`）） |
| B | 起動用のスレッド（`MachineScheduler.bootExecutor`。`BootSequence`・`MachineRestore`（前段）・`Machine.completeRestore`（後段）） |
| W | 書き込みのスレッド（`SaveWriter`。符号化・圧縮・fsync・`owner.bin`・削除・掃除の調べ） |
| P | プロセスのワーカー・専用スレッド（ゲストのシステムコール。`reboot`・`poweroff`・init の終了） |

「L」はカーネルロックの中、「外」はロックの外。メインスレッドの通知の受け手（`ComputerCase.host`）は、カーネルが通知の列に積んだもの（`Machine.postNotification`）を `MachineManager.tick` で受ける。通知の配り（`MachineScheduler.tick` の `deliverNotifications`）は、メインスレッドの予算（#356、ADR 0356）の半分で打ち切り、残りの台を次の tick 以降に持ち越す（`Machine.reboot` の KDoc にも「混んでいれば後の tick」とある）。そのため、カーネルで状態が変わってから、ケースが外すまでに、少なくとも次の tick まで、混んでいれば複数 tick の間がある（下の S11・S12）。

## 状態

| ID | 名前 | 定義となる印の組 | 書くスレッド |
| --- | --- | --- | --- |
| S01 | 電源オフ | マシンなし。`status` OFF、`poweredOn` 偽、`isRestorePending` 偽、claim の待ちでない | M |
| S02 | エラー表示 | マシンなし。`status` ERROR（`ComputerError` の `MISSING_PARTS`・`CRASHED`・`UNAVAILABLE`・`BOOT_FAILED`）。`poweredOn` は偽。ただし復元の用意・マシンを作る処理が投げた `UNAVAILABLE`（#808。`ComputerCase.abandonRestore`・`startRestore` の `load`）だけは真のまま | M |
| S03 | claim の待ち | `CaseBlockEntity.isClaimDeferred`（#869）。`identity` なし、索引に入っていない。`poweredOn` が真なら `isRestorePending` も真（`status` RUNNING の表示）だが、順番待ちの列には入っていない。claim の待ちは続くので、E02（印が下りて OFF）・E18（印と `poweredOn` が下りて ERROR の `MISSING_PARTS`）の後も S03 のまま（`status`・`poweredOn` は定義に含めない。`isClaimDeferred` が真の間は、E05 まで電源ボタンが効かない） | M |
| S04 | 復元の順番待ち | `isRestorePending` 真、マシンなし、`status` RUNNING。`RestoreQueue` に積んである | M |
| S05 | 復元の前段 | マシンあり、`MachineState.STOPPED`、`restoringValue` 真、`restoreHandle` あり（`isRestoring`） | B（`Machine.restore` は M） |
| S06 | 冷えた起動待ち | `coldBootPending` 真、`restoreHandle` あり、STOPPED。`restoringValue` は偽。COLD_BOOT の知らせを積んでから `coldBootAfterRestore` まで | B → M |
| S07 | 戻した後の知らせ待ち | RUNNING、`restoringValue` 偽、`restoreHandle` あり（quiesce で止まっている）。RESTORED の知らせが返るまで | B → M |
| S08 | 起動中 | `bootingValue` 真（`Machine.boot`・`coldBootAfterRestore` から、init を作るか失敗・取り消しまで） | M・B |
| S09 | 動作中 | RUNNING、上の印がどれもない。副列に `SaveReadiness`（READY・TRANSIENT・UNSAVEABLE） | P（判定はプロセスの状態で変わる） |
| S10 | 再起動待ち | `rebootRequested` か `rebootNotified`（STOPPING・STOPPED。`rebootDueTick` が 0 でなければ起動ループの抑止で遅らせている。ADR 0635）、CRASHED でない | P・M |
| S11 | ゲストが止めた | STOPPING か STOPPED で、起動中・復元の途中・再起動の途中でない（`poweroff`・init の終了）。ケースがまだ外していない | P → M |
| S12 | CRASHED | `MachineState.CRASHED`。ケースがまだ外していない | P・B（L） |
| S13 | 電力不足 | `status` NO_POWER（#128）。**空けておく行**（下の「空けておく行」） | — |
| S14 | 休止（FULL でないチャンクで電源が入っている） | マシンなし。`status` OFF、`poweredOn` 真、`isRestorePending` 偽、claim の待ちでない。入口は 2 つ: (a) FULL でなくなった（E02。`ComputerCase.chunkUnloaded` が印と `status` だけを下ろし、`poweredOn` は変えない）ケース、(b) claim の待ち（S03）が FULL でないチャンクで確定したケース（S03×E05・S03×E19。`offerRestoreAfterClaim` が `level.hasChunkAt` で偽を見て順番待ちに入れず、`poweredOn` 真・`status` OFF のまま残る）。どちらもブロックエンティティは残る。FULL に戻るまでマシンを作らない（E03 で S04 に入る）。#132 の「チャンクの外での休止」とは別物 | M |

直交の印:

| 印 | 定義 | どの状態に重なるか |
| --- | --- | --- |
| Q（取り出しの quiesce） | `MachineManager.beginQuiesce`（アンロード・FULL でなくなった・停止の `ComputerCase.prepareUnload`）か、自動保存の `AutosaveRotation` の handle。停止の後は「取り出し済み」（`ComputerCase.isCaptured`）も立つ | マシンのある S05〜S12（S05〜S07 は呼び手が先に外すので、実際に立つのは S08〜S12） |
| W（書き込み中） | `CaseBlockEntity.pendingSave`（最後の予約）と `MachineSaveStore.inFlight`（予約して完了を受け取っていない世代） | すべて（マシンを外した後も、完了を受け取るまで残る） |

### 読む順と書く順の不変条件

- **印と状態を読む順**: `bootingValue` → `stateValue` → `rebootRequested` → `rebootNotified`。書く側は「次の印を立ててから前の印を下ろす」（init を作るときは RUNNING にしてから起動中の印を下ろす、`reboot` は求めの印を立ててから止める、`maybePostRebootLocked` は通知の印を立ててから求めの印を下ろす）。`Machine.isRunningOrBooting`・`isRunningBootingOrRebooting`・`ComputerCase.settleStoppedMachine` がこの順で読む（#625・#626）
- `restoringValue` は `restoreHandle` より先に立たず、後に下りない。保存の判定は両方と `coldBootPending` を見る（`Machine.restoreTransient`。#589）
- CRASHED の台は、どの方針でも写さない（`Machine.captureCopyAttempt`。#698）。`Machine.isSettlingForSave` は CRASHED と `rebootNotified` のときに偽（待っても解けない。ADR 0635）
- `CaptureAttempt.Transient` は、カーネルロックの中の `SKIP_IF_TRANSIENT` の判定でだけ付ける。ほかの断りはすべて `Declined`（#1098）
- アンロードは書き込みの終わりを待たず、予約した世代を NBT に載せる（ADR 0084 の規則 4）。自動保存・停止・FULL でなくなったは、完了を受け取ってから `identity` を進める（規則 2・3・5）
- 戻す世代: NBT の世代 G のファイルがあれば G。なければ G より小さい世代のうちディスクにある最大のもの。それもなければ `NO_GENERATION`（規則 9）
- 前段の失敗は冷えた起動（`ColdBootCause`）、後段の失敗は CRASHED で知らせは出さない、取り消しは `CANCELLED` で `StateChanged` は出さない
- `setRemoved` ではディレクトリを消さない。消すのは `CaseBlock.playerWillDestroy`・`onBlockExploded` だけ

## 事象

| ID | 事象 | 入口 |
| --- | --- | --- |
| E01 | チャンクのアンロード | `ServerMachines.onChunkUnload` → `saveForUnload(adopt = true)` → `CaseBlockEntity.onChunkUnloaded` |
| E02 | チャンクが FULL でなくなった（#545） | `ServerMachines.onChunkTicketLevelUpdated` → `onServerTickPost` → `saveForDemotion` → `CaseBlockEntity.chunkDemoted` |
| E03 | チャンクが FULL に戻った | `ServerMachines.restorePromoted` → `restorePromotedCase` |
| E04 | ケースの読み込み・設置 | `CaseBlockEntity.loadAdditional`（`ComputerCase.loadPoweredOn`）→ `onLoad`（`claimIdentity` → `ComputerCase.beginRestore` → `ServerMachines.offerRestore`） |
| E05 | 待っていた claim の確定（#869） | `ServerMachines.processDeferredClaims` → `CaseBlockEntity.onDeferredClaim` |
| E06 | サーバーの停止 | `ServerMachines.onServerStopping`（`flushChangedLater` → `saveForStop` → `ChunkUnloadDrain.drainAll`）→ `onServerStopped` |
| E07 | 停止の後に来る `ChunkEvent.Unload` | `ServerMachines.saveForUnload` の `isCaptured` の枝 |
| E08 | 自動保存 | `ServerMachines.autosaveTick` → `AutosaveRotation.tick` → `ServerMachines.writeIfReady` → `AutosaveCapture.writeOrNotReady` |
| E09 | 書き込みの完了 | `ServerMachines.processCompletions` → `CaseBlockEntity.onSaveCompleted` |
| E10 | 電源ボタン | `CaseBlockEntity.pressPowerButton` → `ComputerCase.pressPowerButton`（`turnOn`・`turnOff`） |
| E11 | `reboot` の求め | `Machine.reboot`（ゲストの `kibi:power`。ADR 0306） |
| E12 | 再起動の通知と、起動ループの待ちの期限 | `Machine.maybePostRebootLocked`・`wakeDeferredReboot` → `MachineHost.onRebootRequested`（既定は `lastBootConfig` で `boot`） |
| E13 | init の終了・`poweroff` | `Machine.stop`（ゲスト）・`checkAllDoneLocked` → STOPPED の知らせ → `ComputerCase.onMachineStateChanged` |
| E14 | 起動の失敗 | `BootSequence` → `MachineHost.onBootFailed` → `ComputerCase.onMachineBootFailed` |
| E15 | カーネルの不整合 | `Machine.inconsistencyLocked` → CRASHED の知らせ → `ComputerCase.onMachineStateChanged` |
| E16 | プレイヤーがブロックを壊す・爆発 | `CaseBlock.playerWillDestroy`・`onBlockExploded` → `CaseBlockEntity.deleteSaves` → `setRemoved` |
| E17 | そのほかの `setRemoved`（置き換え・ブロックを運ぶ MOD） | `CaseBlockEntity.setRemoved` |
| E18 | 部品・ディスクを抜く・挿す | `CaseBlockEntity.onPartsChanged` → `ComputerCase.partsChanged`（→ `Machine.disksChanged`） |
| E19 | 持ち主の変更（`owner.bin` の epoch） | `MachineSaveStore.claim`・`claimOrDefer`（`ClaimResult`）、書く前の確かめ（`WriteResult.reassigned`） |
| E20 | 持ち主の変更（プレイヤーの権限。ADR 0131） | `CaseBlockEntity.playerAccess` の setter（`Machine.updateFairnessKey`） |
| E21 | 復元の順番が来た | `RestoreQueue.tick` → `CaseBlockEntity.startRestore` → `ComputerCase.startRestore` |
| E22 | 復元の前段の成否 | `MachineRestore.run`（成功は E23 へ、失敗は `Machine.restoreFellBack`、取り消しは `stopLocked`） |
| E23 | 復元の後段の成否 | `Machine.completeRestore` |
| E24 | 復元の終わりの知らせ | `Machine.postRestoreFinishedLocked` の Callback → `ComputerCase.startRestore` の `RestoreListener` |
| E25 | 異常終了の後の起動（書きかけの世代） | 読み込みは E04・E21 と同じ。差は置き場の側（ADR 0084 の規則 8・9） |
| E26 | 掃除（ADR 0564） | `SaveCleanups.start`・`tick` → `SaveCleanup.tick`・`judge` → `MachineSaveStore.deleteUnreferenced` |
| E27 | デバイスのつなぎ替え | `DeviceWiring.schedule` → `CaseWiring.rewire`（`wantsRewire`） |

「設定で上限を下げた後の復元（`OVER_LIMIT`）」は E22、「書き出しの遅れ」は E21 の行にある。

## 表

列の意味: **次**は次の状態、**PoweredOn** は `ComputerCase.poweredOn` の変化（「—」は変えない）、**写す**は取り出しの方針と結果、**スレッド**は上の略号。

### E01 チャンクのアンロード

スレッド: M（`ChunkMap` の順は `setLoaded(false)` → `ChunkEvent.Unload` → `save` → `level.unload`。ADR 0081）。取り出しは L の中、書き込みは W。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E01, S02×E01, S14×E01 | 外すものはない。`onChunkUnloaded` で OFF、索引・追跡から外す。S14 は NBT の `PoweredOn` が真のまま、次の読み込みで戻す。W があれば予約の世代を NBT に載せる（規則 4） | — | しない | `CaseBlockEntity.onChunkUnloaded`・`adoptPendingSave` |
| S03×E01 | claim の待ちを取り消す（`cancelDeferredClaim`）。OFF | — | しない（ID が未確定） | `CaseBlockEntity.onChunkUnloaded`・`cancelDeferredClaim` |
| S04×E01 | 順番待ちから外し（`cancelRestore`）、印を下ろして OFF。NBT は前の世代と `PoweredOn` 真のまま、次の読み込みで戻す | — | しない（マシンなし） | `ServerMachines.cancelRestore`、`ComputerCase.chunkUnloaded` |
| S05×E01, S06×E01, S07×E01 | 取り出さない（`isRestoring`）。外すと `close` → `stopLocked` が復元を取り消す（S05 は CANCELLED、S06 は配るときに CANCELLED、S07 は RESTORED の知らせが届いても今のマシンでないので何もしない）。NBT は前の世代のまま | — | しない | `ServerMachines.saveForUnload`、`Machine.stopLocked` |
| S08×E01 | Q を立てて待つ（`isSettlingForSave` が真。予算 `unloadWaitBudgetMillis`）。起動が終われば S09 の行。終わらなければ `KILL_TRANSIENT` で写し、理由 `BOOTING`（次は冷えた起動） | — | `KILL_TRANSIENT` → `Captured`（`BOOTING`） | `ServerMachines.saveForUnload`・`anySettling`、`Machine.captureCopyAttempt` |
| S09×E01 | Q を立て、TRANSIENT なら予算まで待ち、`KILL_TRANSIENT` で写す（TRANSIENT・UNSAVEABLE のプロセスは写しの中で殺し、`KILLED` 節に書く。ADR 0086）。予約の世代を NBT に載せて `isUnsaved`。外して OFF | —（真のまま） | `KILL_TRANSIENT` → `Captured` | `ServerMachines.saveForUnload`、`CaseBlockEntity.captureAndSubmit`・`adoptPendingSave` |
| S10×E01 | `rebootRequested` だけなら待つ。`rebootNotified`（遅らせている間を含む）なら待たない。写しの理由は `REBOOT_PENDING`（次は冷えた起動） | — | `KILL_TRANSIENT` → `Captured`（`REBOOT_PENDING`） | 同上、`Machine.isSettlingForSave` |
| S11×E01 | 写す前に知らせを待たずにそろえる: 外して OFF（`quiet`。`setChanged` を呼ばずチャンクに `isUnsaved`） | 偽 | しない | `ServerMachines.settleStopped`、`ComputerCase.settleStoppedMachine` |
| S12×E01 | 同じくそろえる: 原因を出し（`MachineSlot.reportCrash`）、外して ERROR（CRASHED） | 偽 | しない（`Declined`） | 同上 |

待ち・取り出しの間に S11・S12 になった台は、取り出しの後にもう一度そろえる（`saveForUnload` の後ろの `settleStopped`）。自動保存の Q は、アンロードが引き継ぐ（`AutosaveRotation.remove` → `close`）。

### E02 チャンクが FULL でなくなった

スレッド: M（`ServerTickEvent.Post`。1 tick に最低 1 チャンク、あとは時間のある間）。E01 と同じ手順を `adopt = false` で回し、その後に `chunkDemoted` で外す。ブロックエンティティは残るので、索引・追跡には残す。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E02, S02×E02, S14×E02 | 何もしない（マシンも順番待ちもない。S02 は `chunkDemoted` を呼ばないので、`poweredOn` 真の #808 の台も S02 のまま） | — | しない | `ServerMachines.saveForDemotion` |
| S03×E02 | `poweredOn` が真（`isRestorePending` 真）なら、`chunkDemoted` で印を下ろして OFF。claim の待ちは続くので S03 のまま。確定しても FULL でなければ順番待ちに入れず（`offerRestoreAfterClaim`。E05）、FULL に戻ったときに E03。`isRestorePending` 偽（電源オフ）の S03 は何もしない | — | しない | `CaseBlockEntity.chunkDemoted`・`offerRestoreAfterClaim` |
| S04×E02 | 順番待ちから外して OFF（FULL でないチャンクにマシンを作らない）→ S14 | —（真のまま） | しない | `ServerMachines.saveForDemotion`、`CaseBlockEntity.chunkDemoted` |
| S05×E02〜S10×E02 | E01 と同じ（S05〜S07 は取り出さずに外して取り消す、S08〜S10 は写す）。外して OFF → S14。違いは、書いた世代を NBT に載せるのは**完了を受け取ってから**（E09。規則 5）で、チャンクの印は `markDemotedChunkUnsaved`（holder の `wasAccessibleSinceLastSave` も立て直す。#761） | —（真のまま） | E01 と同じ | `ServerMachines.saveForUnload`・`markDemotedChunkUnsaved`、`CaseBlockEntity.chunkDemoted` |
| S11×E02, S12×E02 | E01 と同じにそろえて電源を切る（`settleStopped`）。続く `chunkDemoted` が OFF にするので、S12 も ERROR（CRASHED）の表示は残らず → S01（原因は先に出す） | 偽 | しない（`Declined`） | `ServerMachines.settleStopped`、`CaseBlockEntity.chunkDemoted` |

#132 の「チャンクの外での休止」とは別物（今はマシンを外す。空けておく行）。

### E03 チャンクが FULL に戻った

スレッド: M（`ServerTickEvent.Post` の先頭）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E03 | 何もしない（電源が切れている） | — | しない | `ComputerCase.beginRestore` |
| S02×E03 | `poweredOn` が真（#808 の UNAVAILABLE）なら S04。偽なら何もしない | — | しない | `ServerMachines.restorePromotedCase` |
| S14×E03 | 順番待ちに入れて `status` を RUNNING にする → S04（読み込み直したのと同じ。順番が来たら復元する。#545・#85） | — | しない | `ServerMachines.restorePromotedCase`、`ComputerCase.beginRestore`、`ServerMachines.offerRestore` |
| S03×E03 | 何もしない（確定のときに `offerRestoreAfterClaim` が入れる） | — | しない | `ServerMachines.restorePromotedCase`（`isClaimDeferred`） |
| S04×E03 | 何もしない（もう順番待ち） | — | しない | `ComputerCase.beginRestore` |
| `onLoad` の前のケース（全状態） | 何もしない。`onLoad`（E04）が入れる（#653） | — | しない | `ServerMachines.restorePromotedCase`（`isLoadedOnServer`） |
| S05×E03〜S12×E03 | 起きない（FULL でなくなったときに E02 がマシンを外している。下がって同じ tick に戻ったときは、E02 の側が FULL を見て何もしない。S01・S02 の電源オフは上の行どおり何もしない） | — | — | `ServerMachines.saveForDemotion` |

### E04 ケースの読み込み・設置

スレッド: M。読み込まれた直後のケースにはマシンがないので、元の状態は「アンロード済み」か「新しく置いた」だけ。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E04 | 新しく置いた・`PoweredOn` 偽のケース。claim（ID があれば）を通し、S01 のまま | NBT の値（偽） | しない | `CaseBlockEntity.onLoad`・`claimIdentity` |
| S04×E04（読み込みの結果） | `PoweredOn` 真で、claim がその場で決まった（`KEPT`・`TAKEN_OVER`・`NEW_ID_*`）。順番待ちに積む | NBT の値（真） | しない | `ComputerCase.loadPoweredOn`・`beginRestore`、`ServerMachines.offerRestore` |
| S03×E04（読み込みの結果） | claim が `owner.bin` の読みを待つ。`poweredOn` が真なら順番待ちの印（RUNNING の表示）だけ立て、列には積まない | NBT の値 | しない | `CaseBlockEntity.resolveClaim`（`claimOrDefer`） |
| S05×E04〜S12×E04, S14×E04 | 起きない（読み込んだばかりのケースにマシンはない。S14 は E02 か、FULL でないチャンクでの claim の確定（S03×E05・S03×E19）でできる台で、どちらもブロックエンティティが残ったまま。動いている台が `/data merge` で ID を得たときの claim は E19） | — | — | — |

### E05 待っていた claim の確定

スレッド: M（tick の始め、`processCompletions` の後）。読みは W か先読みのスレッド。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S03×E05 | claim を当てる（`identity`・`lastClaim`）。`poweredOn` が真でチャンクが FULL なら S04。真で FULL でなければ S14（FULL に戻ったときに E03）。偽なら、そのときの `status` のまま S01（OFF）か S02（E18 で ERROR の `MISSING_PARTS`） | — | しない | `CaseBlockEntity.onDeferredClaim`・`applyClaim`・`offerRestoreAfterClaim` |
| 待ちでなくなった・消えた・アンロード済みのケース | 索引から外して捨てる | — | しない | `CaseBlockEntity.onDeferredClaim` |
| S01×E05, S02×E05, S04×E05〜S12×E05, S14×E05 | 起きない（claim を待っているのは S03 だけ） | — | — | — |

### E06 サーバーの停止

スレッド: M。`ServerStoppingEvent` は `saveAllChunks` の前。待ちは全台でまとめて最大 `stopQuiesceMillis`、書き込みは W で、`drainSaves` が列の空くのを最大 `writerFlushMillis` 待つ（規則 3）。取り出した台は `ServerStoppedEvent` まで Q のまま（取り出し済み）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E06, S02×E06, S14×E06 | 何もしない（S14 は NBT の `PoweredOn` 真のまま、次の起動で戻す）。claim の予約した印（`markChangedLater`）があれば先に流す（#762） | — | しない | `ServerMachines.flushChangedLater` |
| S03×E06 | 何もしない（取り出すと新しい ID を振って元の状態を失う。#869） | — | しない（`Declined`） | `CaseBlockEntity.captureAndSubmitAttempt` |
| S04×E06 | 何もしない。NBT は前の世代と `PoweredOn` 真のまま、次の起動で戻す | — | しない | `ServerMachines.saveForStop` |
| S05×E06, S06×E06, S07×E06 | 取り出さない。NBT は前の世代を指したまま。`onServerStopped` の `MachineManager.shutdown` で閉じる（復元は取り消し） | — | しない | `ServerMachines.saveForStop` |
| S08×E06 | Q を立てて待ち、終わらなければ `BOOTING` で写す | — | `KILL_TRANSIENT` → `Captured` | `ServerMachines.saveForStop` |
| S09×E06 | Q を立てて待ち、`KILL_TRANSIENT` で写す。書き終わってから世代を進め、チャンクに印（FULL なら `setChanged`、FULL でなければ `isUnsaved`。#653） | — | `KILL_TRANSIENT` → `Captured` | `ServerMachines.saveForStop`・`drainSaves`・`markChunkUnsaved` |
| S10×E06 | `REBOOT_PENDING` で写す（`rebootNotified` なら待たない） | — | `KILL_TRANSIENT` → `Captured` | 同上 |
| S11×E06, S12×E06 | 写す前と後にそろえる（`settleStoppedForStop`。FULL なら `setChanged`、FULL でなければ `quiet` と `markChunkUnsaved`） | 偽 | しない | `ServerMachines.settleStoppedForStop` |

取り出しの後に `ChunkUnloadDrain.drainAll` がアンロードの列を流す（#540。流れたアンロードは E07）。

### E07 停止の後に来る `ChunkEvent.Unload`

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S08×E07〜S10×E07（取り出し済み） | 取り出し直さない。NBT がまだ古い世代を指していれば `isUnsaved` を付ける | — | しない | `ServerMachines.saveForUnload`（`isCaptured`） |
| S01×E07〜S07×E07, S11×E07, S12×E07, S14×E07 | E01 と同じ（取り出し済みでない台。S11・S12 は E06 でそろえ済みなので外すだけ） | E01 と同じ | E01 と同じ | `ServerMachines.saveForUnload` |

### E08 自動保存

スレッド: M（周期は仮 6,000 tick。tick ごとの書き込みの予算 `autosaveWritesPerTick`）。取り出しは L、書き込みは W。周期に入れるのは、マシンがあって `isRestoring` でない台だけ。GameTest のサーバーでは切る。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E08〜S04×E08, S14×E08 | 周期に入れない（マシンなし） | — | しない | `ServerMachines.autosaveTick` |
| S05×E08, S06×E08, S07×E08 | 周期に入れない（`isRestoring`）。周期の途中でこの状態の台が来ても、取り出しは `Declined`（0 として外す） | — | `Declined` | `ServerMachines.autosaveTick`、`Machine.captureCopyAttempt` |
| S08×E08 | Q を立てても READY にならず、`autosaveQuiesceTicks` を過ぎて飛ばす（前の世代を残す。次の周期の先頭へ） | — | 写さない | `AutosaveRotation.tick` |
| S09×E08（READY） | 予算の中で `SKIP_IF_TRANSIENT` で写す。完了を受け取ってから世代を進め `setChanged`（E09） | — | `Captured` | `ServerMachines.writeIfReady`、`AutosaveCapture.writeOrNotReady` |
| S09×E08（取り出せると見た後の一瞬の TRANSIENT） | 取り出しが `Transient` → `NOT_READY`、`hitWindow` を立てて次の tick に取り直す。延ばすのは合計 `autosaveQuiesceTicks` まで、使い切ったら飛ばす（#1035・#1098） | — | `Transient` | `AutosaveCapture.writeOrNotReady`、`AutosaveRotation.tick` |
| S09×E08（TRANSIENT） | `autosaveQuiesceTicks` を過ぎても TRANSIENT のままなら飛ばす（前の世代を残す。次の周期の先頭へ） | — | 写さない | `AutosaveRotation.tick` |
| S09×E08（UNSAVEABLE。init 以外） | 待たずに `SKIP_IF_TRANSIENT` で写す。保存できないプロセスは写しの中でだけ落とし、`KILLED` 節に書く（元の台では動き続ける。ADR 0086）。落とすプロセスは差分の勘定に入れない。判定が READY でも中身を取れないと分かるプロセス（GC の参照を持つ p1 など。`SnapshotCapableDriver.captureBlocker`）も同じ扱いで、init なら下の行（#1274） | — | `Captured` | `ServerMachines.writeIfReady`、`Machine.captureCopyAttempt` |
| S09×E08（UNSAVEABLE。init） | 写さず、前の世代を残す（0 として外す。#1274） | — | `Declined` | `Machine.captureCopyAttempt` |
| S10×E08 | TRANSIENT のまま飛ばす | — | 写さない | 同上 |
| S11×E08, S12×E08 | 知らせがケースに届いて外すまでは、周期に入りうる（`machine != null && !isRestoring`。知らせの配りは予算の半分で打ち切って持ち越すので、S11・S12 は複数 tick 続きうる）。S11 は TRANSIENT でなく、init が UNSAVEABLE でもなければ写しうる、S12 は `Declined`。知らせが届いたら、ケースが外して電源を切る（周期に入っていた台は、外した後は `quiesce` がマシンなしで `null` を返し、取り出せない） | 知らせが届いた tick に偽 | S11: 写しうる、S12: `Declined` | `ServerMachines.autosaveTick`、`ComputerCase.onMachineStateChanged` |

### E09 書き込みの完了

スレッド: M（tick の始めと `drainSaves`）。書き込みは W。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| 全状態 × E09（W あり） | 完了の ID が今の ID でなければ採らない。ID が違う（振り直し）なら世代を比べずに採る。同じ ID なら大きい世代だけ採る（ADR 0084 の「完了の扱い」）。採ったら `setChanged`、FULL でないチャンクなら `isUnsaved`。失敗なら NBT は前の世代のまま（warn）。最後の予約なら W を下ろす | — | — | `ServerMachines.processCompletions`、`CaseBlockEntity.onSaveCompleted` |
| 壊したケース × E09 | 数えるだけ | — | — | `ServerMachines.processCompletions` |

### E10 電源ボタン

スレッド: M。電力の有無は今は常に「ある」（#128）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E10, S02×E10 | `turnOn`: 部品がそろっていればマシンを作り、結線してから `boot` → S08。足りなければ S02（`MISSING_PARTS`）。マシンを作れなければ S02（`UNAVAILABLE`）。起動するプレイヤーの言語を覚える（#661） | 作れたら真、部品不足なら偽 | — | `ComputerCase.turnOn`・`load`、`CaseWiring.connect` |
| S14×E10 | `status` が OFF なので S01 と同じ `turnOn`（復元はせず、新しく起動する → S08）。FULL でないチャンクのブロックは、ふつうはプレイヤーが触れない | 真のまま（部品不足なら偽） | — | `ComputerCase.turnOn` |
| S03×E10 | 効かない（ID のないまま動かさない。#869） | — | — | `CaseBlockEntity.pressPowerButton` |
| S04×E10 | `status` が RUNNING なので `turnOff`: 印を下ろして OFF。印が下りたので列からも外す（#1222 で D2 を解消） | 偽 | — | `ComputerCase.turnOff`、`CaseBlockEntity.pressPowerButton`（`leaveRestoreQueueIfDropped` → `ServerMachines.cancelRestore`） |
| S05×E10〜S10×E10 | `turnOff`: 外して閉じる（`stop` が起動・再起動・復元を取り消す）、結線を外す、OFF | 偽 | — | `ComputerCase.turnOff`、`MachineSlot.removed` |
| S11×E10, S12×E10 | ケースがまだ外していなければ `status` は RUNNING なので `turnOff`（S12 も ERROR でなく OFF になる。後で届く知らせは外したマシンのもので捨てる） | 偽 | — | 同上、`ManagedHost`（`released`） |

### E11 `reboot` の求め

スレッド: P（L の中）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S09×E11 | 求めの印を立てて止める（STOPPING）→ S10。init が動いた時間を数える（ADR 0635） | — | — | `Machine.reboot` |
| S10×E11 | 重ねた求め。予定は変えず、借りも増やさない | — | — | `Machine.maybePostRebootLocked` |
| S11×E11 | まれ（止まりかけのプロセスが割り込みの前に呼んだ）。受け付けて S10（STOPPED の知らせを受けても、`isRebootPending` なので外さない） | — | — | `Machine.reboot`、`ComputerCase.onMachineStateChanged` |
| S12×E11 | 断る（CRASHED） | — | — | `Machine.reboot` |
| S01×E11〜S08×E11, S14×E11 | 起きない（マシンがない（S01〜S04・S14）、`quiesce` で止まっている（S05〜S07）、ゲストのプロセスがまだない（S08）） | — | — | — |

### E12 再起動の通知と、起動ループの待ちの期限

スレッド: 通知の印は P か B（L）、配りと期限は M。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S10×E12 | 全プロセスが止まったら `rebootNotified` を立て、遅らせなければ通知を積む。遅らせるなら `rebootDueTick` を置き、期限に `wakeDeferredReboot` が積む。配ると `onRebootRequested` → `boot(lastBootConfig)` → S08（戻した台の再起動・冷えた起動も、復元の求めの `BootConfig`） | — | — | `Machine.maybePostRebootLocked`・`wakeDeferredReboot`、`MachineHost.onRebootRequested` |
| S10×E12（外した後） | 外したマシンの通知は捨てる（起動し直さない） | — | — | `ManagedHost.onRebootRequested` |
| そのほかの状態 × E12 | 起きない（`stop`・`boot`・`coldBootAfterRestore` が印と期限を下ろす） | — | — | `Machine.stop`・`boot` |

### E13 init の終了・`poweroff`

スレッド: P（L）→ 知らせは M。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S09×E13 | 全プロセスを止めて STOPPED → S11。知らせが届いたとき（次の tick 以降。配りが混んでいれば複数 tick 後）に、ケースが外して OFF・結線を外す（#640）→ S01 | 偽 | — | `Machine.checkAllDoneLocked`、`ComputerCase.onMachineStateChanged` |
| S11×E13（保存の経路が先に来た） | 知らせを待たずに `settleStoppedMachine` が同じ後始末をする（STOPPING も通す）。後で届く知らせは捨てる | 偽 | しない | `ComputerCase.settleStoppedMachine` |
| S10×E13 | `reboot` の後に init が自分で終わっただけなら、求めの印が残り再起動が続く（外さない） | — | — | `ComputerCase.onMachineStateChanged`（`isRebootPending`） |
| S05×E13〜S07×E13 | 起きない（`quiesce` でプロセスが動かない。復元は STOPPED からしか受け付けず、その間 `setStateLocked` を呼ばないので、STOPPED の知らせは出ない） | — | — | `Machine.restore`・`stopLocked` |
| S01×E13〜S04×E13, S08×E13, S12×E13, S14×E13 | 起きない（init が動いていない・CRASHED は抜けない） | — | — | — |

`onMachineStateChanged` は STOPPED で `isBooting`・`isRebootPending` だけを見て、`settleStoppedMachine` は加えて `isRestoring` を見る。上の S05〜S07 のとおり、復元の途中に STOPPED の知らせは出ないので、結果は同じ。

### E14 起動の失敗

スレッド: B → 知らせは M。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S08×E14 | コンソールに理由を書き、STOPPED のまま知らせる。ケースが外して ERROR（`BOOT_FAILED`）、結線を外す（#641）→ S02。電源ボタンの起動・再起動・冷えた起動のどれでも同じ | 偽 | — | `BootSequence`、`ComputerCase.onMachineBootFailed` |
| S08×E14（知らせの前に保存の経路） | `settleStoppedMachine` が「ゲストが止めた」と同じに外し、表示は OFF になる（見分ける印は足さない。ADR 0085 の追記（#698）） | 偽 | しない | `ComputerCase.settleStoppedMachine` |
| S08×E14（知らせの前にもう起動し直した） | 外さない | — | — | `ComputerCase.onMachineBootFailed`（`isRunningOrBooting`） |
| `stop` で取り消した起動 | 知らせは出ない | — | — | `BootSequence` |
| そのほかの状態 × E14 | 起きない（起動中でない） | — | — | — |

### E15 カーネルの不整合（CRASHED）

スレッド: P か B（L）→ 知らせは M。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S05×E15 | 後段の失敗だけがここに来る（E23） | 偽 | — | `Machine.completeRestore` |
| S07×E15〜S11×E15 | CRASHED → S12。知らせが届いたとき（次の tick 以降。配りが混んでいれば複数 tick 後）に、ケースが外して ERROR（CRASHED）→ S02。原因は 1 台につき 1 回だけ出す | 偽 | 以後は `Declined` | `Machine.inconsistencyLocked`、`ComputerCase.onMachineStateChanged` |
| S12×E15（知らせの前に保存の経路） | `settleStoppedMachine` が先に外す（`MachineSlot.reportCrash`） | 偽 | しない | `ComputerCase.settleStoppedMachine` |
| S01×E15〜S04×E15, S06×E15, S14×E15 | 起きない（マシンがない・表が空） | — | — | — |

### E16 プレイヤーがブロックを壊す・爆発

スレッド: M。削除は W の列の仕事（同じ ID の書き込みの後に走る。規則 7）。権限のない人の破壊は `BreakEvent` で止まり、持ち主のあるケースは爆発で壊れない（ADR 0131）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E16, S02×E16, S04×E16〜S12×E16, S14×E16 | 今の ID（`currentIdentity`。W があれば予約の ID）のディレクトリを消す。続く `setRemoved` で外して閉じる（S05〜S07 は復元を取り消す） | —（ブロックごと消える） | しない | `CaseBlock.playerWillDestroy`・`onBlockExploded`、`CaseBlockEntity.deleteSaves`・`setRemoved` |
| S03×E16 | 待ちを「確定したら消す待ち」に変える（#1223。D3 は解消）。確定して自分の ID（`KEPT`・`TAKEN_OVER`）ならディレクトリを消す。新しい ID（古い写し・重複・読めない・時間切れ）なら消さない（掃除が拾う） | — | しない | `CaseBlockEntity.deleteSaves`、`MachineSaveStore.deleteWhenClaimed` |

### E17 そのほかの `setRemoved`

スレッド: M。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| 全状態 × E17 | 取り出さずに外して閉じる（復元の途中なら取り消す）。ディレクトリは消さない（運んだ先が `TAKEN_OVER` で引き取る。残りは E26）。順番待ち・claim の待ちを外す | — | しない | `CaseBlockEntity.setRemoved`、`ComputerCase.removed` |

### E18 部品・ディスクを抜く・挿す

スレッド: M（`Machine.disksChanged` は L）。`status` が RUNNING のときだけ見る。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E18, S02×E18, S14×E18, S03×E18（`status` が RUNNING でない。電源オフ・E02 の後） | 何もしない（足りない部品の表示も変えない） | — | — | `ComputerCase.partsChanged` |
| S03×E18（電源あり。`status` RUNNING） | マシンがないので部品だけを見る。起動に要る部品が抜けたら `isRestorePending` を下ろし、`status` を ERROR（`MISSING_PARTS`）、`poweredOn` を偽にする。`isClaimDeferred` は立ったままなので **S03 のまま**（電源ボタンは claim が確定する E05 まで効かない）。E05 では `poweredOn` 偽なので順番待ちに入らず S02。S03 は列に積まれていないので、列から外す話（D2）は当たらない | 抜けたら偽 | — | `ComputerCase.partsChanged`、`CaseBlockEntity.pressPowerButton`（`isClaimDeferred`） |
| S04×E18 | マシンがないので部品だけを見る。起動に要る部品が抜けたら印を下ろして S02（`MISSING_PARTS`）にし、列からも外す（#1222 で D2 を解消）。部品がそろったままの変更では印も列もそのまま。ディスクは見ない（順番が来たときの用意で決まる） | 抜けたら偽 | — | `ComputerCase.partsChanged`、`CaseBlockEntity.onPartsChanged`（`leaveRestoreQueueIfDropped` → `ServerMachines.cancelRestore`） |
| S05×E18〜S07×E18 | 復元が頼るディスクが抜けたら止める → S02（`MISSING_PARTS`、`STORAGE` を含む）。そのほかは予約に記録して続ける（ADR 0056） | 止めたら偽 | — | `Machine.disksChanged` |
| S08×E18〜S10×E18 | 起動に要る部品・`/`・`/home` のディスク（起動の途中ならそれが頼るディスク）が抜けたら止めて S02（`MISSING_PARTS`）。そのほかのディスクは `/mnt` から外す・挿したら自動マウント。同じディスクの挿し直しでは止めない | 止めたら偽 | — | 同上、`ComputerCase.partsChanged` |
| S11×E18, S12×E18 | ケースがまだ外していなければ同じ判定（止めると表示は `MISSING_PARTS`） | 止めたら偽 | — | 同上 |

### E19 持ち主の変更（`owner.bin` の epoch）

ここでの「持ち主」は `owner.bin` の持ち主（位置）と epoch（ADR 0081 の「マシンの ID と持ち主」）。スレッド: 判定は M、`owner.bin` の読み書きは W（規則 7a）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| 読み込み（E04・E05）× `KEPT`・`TAKEN_OVER` | その ID の世代から戻す（`TAKEN_OVER` は epoch + 1 の `owner.bin` を W に積む。待たない） | — | — | `MachineSaveStore.claim`・`claimOrDefer` |
| 読み込み × `NEW_ID_*` | 新しい UUID。振った直後（世代 0）に順番が来たら冷えた起動（E21）。その後に書いた世代があれば戻す | — | — | `CaseBlockEntity.startRestore`（`lastClaim.isNewId`） |
| S05×E19〜S12×E19（ID のない台に `/data merge` で ID を足した。マシンがある台） | その場で同期の claim（規則 7a の例外。復元の途中の台も同じ）。マシンは止めない | — | — | `CaseBlockEntity.resolveClaim`（`computer.machine != null`） |
| S01×E19, S02×E19, S04×E19, S14×E19（ID のない台に `/data merge` で ID を足した。マシンがない台） | `claimOrDefer`。その場で決まれば `identity` を当てて、状態は変えない（S04 はすでに列にいる）。`owner.bin` の読みを待つなら `isClaimDeferred` を立て、列にいれば `ServerMachines.cancelRestore` で外す → S03 | — | — | `CaseBlockEntity.loadAdditional`・`claimIdentity`・`resolveClaim`（`claimOrDefer`） |
| S03×E19（`/data merge` で生の値が変わった） | `cancelDeferredClaim` で待ちを取り消してから出し直す。待ちが解けてその場で決まれば（`wasDeferred && !isClaimDeferred`）`offerRestoreAfterClaim`: `poweredOn` 真で FULL なら S04、FULL でなければ S14、`poweredOn` 偽なら S01・S02。また待ちになれば S03 のまま | — | — | `CaseBlockEntity.claimIdentity`・`cancelDeferredClaim`・`offerRestoreAfterClaim` |
| `identity` のある台 × `/data merge` | 確定した ID は変えない（debug でログ）。次の `saveAdditional` が上書き | — | — | `CaseBlockEntity.loadAdditional` |
| 書くとき × 持ち主・epoch が合わない | 新しい UUID に振り直して書く（`reassigned`）。完了は E09 の「ID が違う」で採る | — | — | `MachineSaveStore.write`・`submit` |

マシンの状態（S05〜S12）は、どれでも変えない。マシンのない台（S01・S02・S04・S14）が `/data merge` で ID を得ると、待ちになる場合だけ S03 になる（ADR 0084 の規則 7a）。S03 への入口は、E04（読み込みの結果）とここだけ。

### E20 持ち主の変更（プレイヤーの権限）

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| 全状態 × E20 | 状態は変えない。マシンがあれば公平の組を差し替える（ADR 0738）。`setChanged` | — | — | `CaseBlockEntity.playerAccess`（setter）、`Machine.updateFairnessKey` |

### E21 復元の順番が来た

スレッド: M（tick の始め。1 tick に `restoresPerTick` 台まで）。書き込みの終わりは待たずに確かめる（`MachineSaveStore.awaitRestorable(id, 0)`）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S04×E21（その ID の書き込みが終わっていない） | 後回しにして S04 のまま。期限はなく、書き込みが成功・失敗・断りのどれで終わっても、次に順番が来たときに始める（書けなければ規則 9 で直下の世代。#1273）。10 秒を超えて待つ台があれば、台数・最長の秒数・列が進んでいるかを 1 分に 1 本まで WARN に出す。2 秒を超えて待つ台は、隣の空いている画面に知らせを待ち 1 回につき 1 回書く（書ける画面がなければ間を置いて探し直す。#1351） | — | — | `RestoreQueue.tick`、`CaseBlockEntity.noticeWaitingForSave` |
| S04×E21（保存元あり） | マシンを作り `Machine.restore` → S05 | 真 | — | `CaseBlockEntity.startRestore`、`ComputerCase.startRestore`、`Machine.restore` |
| S04×E21（保存元なし: ID がない・新しい ID の世代 0、または `restore` が断った） | マシンの復元の経路は通さず（`quiesce` を取らない）、`onReady` で結線 → `boot` → `finished`（COLD_BOOT。理由は `NO_IDENTITY`・`NEW_ID`、`restore` が断ったときは `RESTORE_FAILED`）→ S08。順は E24 にそろえ、`startRestore` の中から同期で知らせる。どれかが投げても後の手順は走らせる（#677。#1221 で D1 を解消） | 真 | — | `CaseBlockEntity.startRestore`（理由は `ColdBootCause.forColdStart`）、`ComputerCase.startRestore` |
| S04×E21（部品が足りない） | S02（`MISSING_PARTS`） | 偽 | — | `ComputerCase.load` |
| S04×E21（用意・マシンを作る処理が投げた） | 印を下ろして S02（`UNAVAILABLE`）。積み直さない（#785・#808） | —（真のまま） | — | `ComputerCase.abandonRestore`・`load`、`RestoreQueue.tick` |
| 順番待ちでない台（S14 を含む）× E21 | 何もしない（印を下ろす経路は列からも外す（#1222）ので、ふつうは来ない。守りとして残す） | — | — | `CaseBlockEntity.startRestore`（`isRestorePending`） |

### E22 復元の前段の成否

スレッド: B（外）。モジュールの読み込みは起動用のスレッドを持たずに待つ（#577）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S05×E22（成功） | 後段へ（E23） | — | — | `MachineRestore.run` |
| S05×E22（失敗） | 作ったものを返し、`restoringValue` を下ろして `coldBootPending` を立て、COLD_BOOT（理由つき）を積む → S06 | — | — | `Machine.restoreFellBack` |
| S05×E22（取り消し: `stop`・`close`） | 作ったものを返す。CANCELLED を積む（`StateChanged` は出さない）。台は外された後 | — | — | `Machine.stopLocked` |
| S06×E22（配る前の取り消し） | 配るときに CANCELLED に替える（#576） | — | — | `Machine.postRestoreFinishedLocked` |

前段の失敗の理由（`ColdBootCause`。コードの順。E21 の場面の 2 つを含めて 14 種）:

| 理由 | 場面 | 出す場所 |
| --- | --- | --- |
| `NO_IDENTITY` | 電源は入っていたが ID がない（ID を確かめる置き場がないときも） | E21（`ColdBootCause.forColdStart`。#1221） |
| `NEW_ID` | claim が新しい ID を振った直後 | E21（同上） |
| `NO_GENERATION` | 戻せる世代がない（規則 9） | `MachineRestore` |
| `MOD_VERSION` | MOD の版が違う（ADR 0088。要約のログ） | `MachineRestore` |
| `KILLED_SECTION` | `KILLED` 節の理由が 0 以外（`BOOTING`・`REBOOT_PENDING`・`INIT_KILLED`） | `MachineRestore` |
| `UNREADABLE` | 読めない・壊れている・差分の基準がない | `MachineRestore` |
| `MODULE_MISSING` | モジュールが置き場にない | `MachineRestore` |
| `MODULE_MISMATCH` | モジュールのハッシュ・変換器の版が合わない・読み込めない（時間切れは 2 回やり直し、使い切ったとき。#1214） | `MachineRestore` |
| `UNSUPPORTED_PROCESS` | 戻せないプロセス（p1 でない層・入口と状態の組・BLOCKING のドライバー。p2 は #269） | `MachineRestore` |
| `NO_LIVE_INIT` | init が終わっている・表にない | `MachineRestore` |
| `MOUNT` | 根・`/home`・イメージが開けない、`/tmp` の節がない | `MachineRestore` |
| `NO_MEMORY` | RAM の勘定が断った | `MachineRestore` |
| `RESTORE_FAILED` | そのほか（インスタンスを作り直せない・内部の例外・読み込みが混み続けた）。E21 で `restore` が断ったとき（スケジューラが閉じたなど）も | `MachineRestore`、E21（`ComputerCase.startRestore`。#1221） |
| `OVER_LIMIT` | 設定・部品で上限（プロセスの数・RAM）を下げた後で、保存データが収まらない（#719。要約のログ） | `MachineRestore` |

### E23 復元の後段の成否

スレッド: B（L）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S05×E23（成功） | 表に入れ、RUNNING、`restored` イベント（ADR 0087）、RESTORED を積む → S07 | — | — | `Machine.completeRestore`・`installRestoredLocked` |
| S05×E23（失敗） | CRASHED にし、知らせは送らない。作ったものは B が外で `discard`。半端な表は巻き戻さない（#671・#696）→ S12 | 知らせが届いたときに偽 | 以後は `Declined` | `Machine.completeRestore`・`endUnadoptedRestoredProcessesLocked` |
| S05×E23（取り消し済み） | 表に入れない（`false`） | — | — | `Machine.completeRestore` |

### E24 復元の終わりの知らせ

スレッド: M（通知の列）。知らせは `close` の後も配られるので、受け手は今のマシンかを確かめる。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S07×E24（RESTORED、今のマシン） | `onReady` で結線（画面の大きさがコンソールに入る）→ 実行していないデバイスの呼び出しを回し直す → `finished` → `restoreHandle` を閉じて S09。表にない挿さったディスクを自動マウント | — | — | `ComputerCase.startRestore`（`RestoreListener`）、`Machine.redispatchRestoredDeviceCalls`・`postRestoreFinishedLocked` |
| S06×E24（COLD_BOOT、今のマシン） | `onReady` で結線 → `coldBootAfterRestore`（`INIT_KILLED` ならコンソールに知らせ。ADR 0086）→ S08 | — | — | `Machine.coldBootAfterRestore` |
| `onReady` が投げた | 後の手順（回し直し・冷えた起動・`finished`）は必ず走らせ、例外は `Machine` が受け手の失敗としてログに出す（#677） | — | — | `ComputerCase.RestoreSteps` |
| 今のマシンでない・CANCELLED | 何もしない（`finished` だけ） | — | — | `ComputerCase.startRestore` |

### E25 異常終了の後の起動（書きかけの世代）

スレッド: 読み込みは E04・E21 と同じ。置き場の判定は B（前段）と W。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S04×E25（NBT の世代のファイルがある） | ふつうの復元（E21） | — | — | `MachineSaveStore.restorableGeneration` |
| S04×E25（NBT の世代のファイルがない。アンロードで予約を載せた後に落ちたなど） | それより小さい世代のうちディスクにある最大のものから戻す（warn）。なければ `NO_GENERATION` で冷えた起動 | — | — | `MachineSaveStore.restorableGeneration`（規則 9） |
| S04×E25（`owner.bin` を書く前に落ちた） | 次の読み込みで同じ claim の判定に戻る | — | — | `MachineSaveStore.claim` |
| 全状態 × E25（残った `*.tmp`） | このサーバーで初めて書くディレクトリで、書く前に消す（W で） | — | — | `MachineSaveStore.prepareDirectory`（→ `deleteStaleTemps`。`OwnerRecord.kt`）（規則 8） |
| S01×E25・S04×E25・S14×E25（`PoweredOn` が古い） | 電源を切った後のチャンクの NBT がディスクに行く前に落ちると、前の値（真）と前の世代に戻る（ADR 0085 の「失う場面」） | 前の値 | — | `CaseBlockEntity.loadAdditional` |
| 全状態 × E25（ディスクの中身） | ディスクはその場で書いたもの、プロセスは世代に戻る（上の「原則」） | — | — | — |

### E26 掃除（ADR 0564）

スレッド: 判定は M（サーバーの起動から仮 600 tick 後に 1 回と、OP のコマンド）、調べと削除は W。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E26〜S12×E26, S14×E26 | 読み込まれたケースの ID は「このサーバーで見た ID」（S03 は claim の待ちの表で見る）なので候補にならない。状態は変えない | — | — | `SaveCleanup.judge`（`seenThisSession`） |
| 読み込まれていない台 | `owner.bin` の位置のチャンクに同じ ID のケースがなければ、猶予（仮 7 日）と安全の上限の後に消す | — | — | `SaveCleanup.judge`、`MachineSaveStore.deleteUnreferenced` |

### E27 デバイスのつなぎ替え

スレッド: M（tick の終わり）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S08×E27, S09×E27, S10×E27 | 隣と中継の候補を引き直してつなぐ（`isRunningBootingOrRebooting`。#626） | — | — | `CaseWiring.rewire`・`wantsRewire` |
| S05×E27, S06×E27, S07×E27 | 見送る（結線はまだマシンにつないでいない）。知らせの `onReady` で `CaseWiring.attach` がつなぐ（E24） | — | — | `CaseWiring.wantsRewire`、`ComputerCase.startRestore` |
| S11×E27, S12×E27 | 見送る（止まっている。外したら結線も外す） | — | — | `CaseWiring.wantsRewire` |
| S01×E27〜S04×E27, S14×E27 | 見送る（マシンがない） | — | — | `CaseWiring.rewire` |

## 決めたこと（細部）

- **「持ち主の変更」は 2 つに分けた**: `owner.bin` の epoch（E19。マシンの ID が変わりうる）とプレイヤーの権限の持ち主（E20。状態を変えない）。Issue の「持ち主の変更」はどちらとも読めるため
- **自動保存が飛ばすのは TRANSIENT の台だけ**（#1274。ADR 0081・0086 の決定に戻した）: `AutosaveRotation` は、handle の判定が TRANSIENT でない（`SaveReadiness.isCapturable`）台を書く。UNSAVEABLE は待っても変わらない（本番では主に p2 のコンポーネント。保存は #269）ので、飛ばすと、そのプロセスが常駐する台は自動保存が一度も書かれず、異常終了でいくらでも古い状態に戻る。そこで、そのプロセスだけを写しの中で落として残りを書く。init が UNSAVEABLE の台は、周期ごとに冷えた起動の世代を書くだけになるので、`Machine.captureCopyAttempt` が `SKIP_IF_TRANSIENT` を `Declined` で断る（アンロード・停止の `KILL_TRANSIENT` は今までどおり `INIT_KILLED` の世代を書く）
- **CRASHED と S11 の間（知らせが届くまで）**: 知らせは通知の列に積まれ、`MachineScheduler.tick` の配りが予算の半分で打ち切って持ち越すので、ケースには次の tick 以降（混んでいれば複数 tick 後）に届く。その間は S11・S12 のまま周期に入りうる。自動保存では、S12 は `Declined`、S11 は TRANSIENT でなく、init が UNSAVEABLE でもなければ写しうる。電源は知らせが届いた tick に切れ（`poweredOnChanged` が `setChanged` を呼ぶ）、そのあとの保存には `PoweredOn` 偽が入る。アンロード・FULL でなくなった・停止は `settleStoppedMachine` で先にそろえる（知らせを待たない）
- `ComputerStatus`・`ComputerError` は保存しない。S02 はアンロードで OFF に戻る（`PoweredOn` が真の #808 の台だけは、次の読み込みで復元し直す）

## 空けておく行

ステージ1の外で状態や事象を足すもの。今は行の ID だけを取っておき、マスは書かない。

| ID | 何 | 今あるコードの断片 |
| --- | --- | --- |
| S13・E28 | 電力不足（#128）。状態 S13（`ComputerStatus.NO_POWER`）と、事象 E28「電力が尽きた」 | `ComputerStatus.NO_POWER`、`ComputerCase.powerLost`（動いていれば外して `poweredOn` 偽）、`ComputerCase.load` の `hasPower`。接続層は `hasPower` を常に `true` で渡し、`powerLost` を呼ばない |
| E29 | チャンクの外での休止（#132） | なし。今は E01・E02 でマシンを外す |
| E30 | チャンクローダー（#133） | なし。強制読み込みのチャンクは E01・E02 が来ないので、停止（E06）と自動保存（E08）だけが書く |

## 1.20.1

1.20.1（Forge）には、ケースのブロックも、マシン・電源・保存の一式もない（`platform-forge-1.20.1/src/main` は設定・ログの橋渡し・スモークテストだけ）。この表の全マスは 1.21.1 NeoForge のもの。
#224 で移植するときは、この表と同じ経路（`ComputerCase`・`AutosaveCapture`・`RestoreQueue`・`MachineSaveStore`）を通し、表のマスごとに同じ振る舞いにする（ADR 0081 の追記（#1035）と同じ）。

## 今の実装と食い違うマス

直さずに一覧にし、Issue にした（どれも「依存: #1188」。保存形式は変えない）。

| ID | マス | 今の振る舞い | 表の想定 | Issue |
| --- | --- | --- | --- | --- |
| D1 | S04×E21（保存元なし） | ID がない・新しい ID の世代 0・書き込みの期限切れで冷えた起動にするとき、接続層は `ComputerCase.startRestore` で直に `boot` する。`ColdBootCause` の `NO_IDENTITY`・`NEW_ID`・`WRITES_PENDING` はどこからも出ず、`RestoreListener` も呼ばれない（数え口は `restoreFallbacks` でなく `restoresColdStart`） | ADR 0085 の表どおり、この 3 つも冷えた起動の理由として知らせ・ログ・数え口に出る | #1221（解消。E21 の「保存元なし」の行。数え口は `restoresColdStart` と `restoreFallbacks` の両方に入り、`Cold-booting ...` の行は DEBUG に下げて INFO は知らせの 1 行だけ） |
| D2 | S04×E10、S04×E18 | `turnOff`・`partsChanged`（と `powerLost`）は `isRestorePending` を下ろすが、`RestoreQueue` から外さない。残った台は順番が来たとき何もしないが、その tick の `restoresPerTick` の枠を 1 つ使う | 印を下ろす経路は、列からも外す（`RestoreQueue.remove` の KDoc の「電源を切った」） | #1222（解消。電源ボタン・部品の変更の後に、印が下りていれば `ServerMachines.cancelRestore` で外す。`powerLost` は #128 で呼び手を足すときに同じ処理を通す） |
| D3 | S03×E16 | claim の待ちの間に壊すと、ID が未確定（`currentIdentity` が `null`）なのでディレクトリを消さない（後で掃除が拾う） | プレイヤーの破壊・爆発は、そのケースのディレクトリを消す（ADR 0081） | #1223（解消。`deleteSaves` は待ちを取り消さず、置き場の `deleteWhenClaimed` で「確定したら消す待ち」に変える。`pollDeferredClaims` が確定の順のまま判定し、`KEPT`・`TAKEN_OVER` なら索引から外して `delete`、それ以外は索引から外すだけ。後ろに並ぶ同じ ID の写しの判定より前に片付けるので、写しは重複にならない。生の ID だけでは消さない） |

## テストの対応（#1189）

表の行ごとに、振る舞いを確かめるテストを挙げる。決めたこと:

- **行（とその枝）ごとに対応付ける。** マスの数だけテストを作らない。範囲の行（`S05×E02〜S10×E02` など）は、代表の状態を確かめるテストを挙げ、代表にした状態を書く。
- **置き場は「実装の場所」で分ける**（決定 10）。`ComputerCase`・`Machine`・`AutosaveRotation`・`RestoreQueue`・`MachineSaveStore`・`SaveCleanup` が答えを出すものは core の単体テスト、`CaseBlockEntity`・`ServerMachines`・`CaseBlock`・`CaseWiring` が答えを出すものは GameTest（1.21.1 NeoForge の `platform-neoforge-1.21.1/src/main/kotlin/.../gametest/`）。
- 書き方: core のテストは `クラス`「メソッド名」、GameTest は `クラス.メソッド`。**（#1189）** は、この Issue で足したテスト（足したテストの KDoc にもマスの ID を書いた）。
- **「起きない」の行**: コードに守りがあるものは守りのテストを挙げる。構造上起きない（マシンがない台への `reboot` など）ものは「テストなし」と理由を書く。
- **網羅の機械的な確かめ**（ADR の表の ID とこの節の ID の突き合わせ）は、この Issue では作らない。ADR をビルドの入力にし、ワークフローの「ビルドに入らないファイル」の一覧も直す必要があり、テストの追加とは別の変更になるため（#1248 に回した）。
- 表と振る舞いの新しい食い違いは、この対応付けでは見つからなかった（D4 以降はない）。

### E01 チャンクのアンロード

| マス | テスト |
| --- | --- |
| S01×E01, S02×E01, S14×E01 | `ComputerCaseTest`「アンロード・破壊でマシンを外してOFFにする」、`ComputerCaseTest`「電源の状態は表のとおりに変わり、変わったら知らせる」（アンロードで `poweredOn` を変えない）、`AsyncSaveGameTests.unloadDuringWriteAdoptsTheReservation`（W の予約を NBT に載せる） |
| S03×E01 | `ClaimIoGameTests.deferredClaimCaseIsInertAndUnloadCancelsIt` |
| S04×E01 | `MachineRestoreGameTests.unloadWhileQueuedLeavesTheRestoreQueue`（`onChunkUnloaded` が列から外す `cancelRestore`。印を下ろして OFF・`poweredOn` は真のまま。#1189）、`ComputerCaseTest`「FULLでないチャンクで休止した台は、電源ボタンで復元せずに新しく起動し、部品が足りなければ電源を切る」（印を下ろして OFF・`poweredOn` は真のまま。#1189） |
| S05×E01, S06×E01, S07×E01 | `ComputerCaseTest`「知らせが届く前に電源を切ったら、古いマシンにはつながない」（外すと取り消し、CANCELLED が 1 回）、`MachineRestoreTest`「後段の後も、知らせ（RESTORED）が返るまでは保存しない」（取り出さない） |
| S08×E01 | `KilledOnSaveNoticeTest`「起動の途中・再起動の待ちの写しの冷えた起動では、initを殺した1行を出さない」（`BOOTING` で写す）、`RebootBackoffMachineTest`「起動の途中と、rebootを受け付けて止まり切る前は、保存を待つ価値がある」（`isSettlingForSave`） |
| S09×E01 | `MachineSaveGameTests.chunkUnloadSavesTheMachine`、`AsyncSaveGameTests.unloadDuringWriteAdoptsTheReservation`、`KilledOnSaveNoticeTest`「写しの中で殺したブロッキング型の子は、戻すとKILLEDのゾンビで親に数えてあり、受け手の後にコンソールへ1行ずつ出る」 |
| S10×E01 | `BootTest`「再起動の求めを配る前の写しは、REBOOT_PENDINGの理由」、`TestComputerGameTests.deferredRebootIsNotWaitedForOnSave`（`rebootNotified` は待たない） |
| S11×E01 | `MachineSaveGameTests.unloadSaveSettlesAStoppedMachine`、`MachineSaveGameTests.unloadSaveSettlesAMachineStoppedAfterCapture`（取り出しの後のそろえ）、`ComputerCaseTest`「止まったSTOPPEDの台は、知らせの前にそろえるとOFFにして電源を切る」 |
| S12×E01 | `ComputerCaseTest`「CRASHEDの知らせの前にそろえると、エラーにして電源を切り、後の知らせで二重にならない」、`ComputerCaseTest`「写した後にCRASHEDになった台も、そろえると電源が切れる」（GameTest からは本物のマシンを CRASHED にできないので core で確かめる） |

### E02 チャンクが FULL でなくなった

| マス | テスト |
| --- | --- |
| S01×E02, S02×E02, S14×E02 | `MachineRestoreGameTests.demotionLeavesCasesWithoutAMachineOrARestoreWaitAlone`（マシンも順番待ちの印もない台は、`saveForDemotion` の `chunkDemoted` に乗らず、表示も電源の状態も変わらない。S01 は ERROR のまま、S02 は #808 の ERROR と `poweredOn` 真のまま、S14 は OFF のまま。#1189） |
| S03×E02 | `MachineRestoreGameTests.deferredClaimWhileTheChunkLeavesFull`（確定しても FULL でなければ順番待ちに入れない → S14） |
| S04×E02 | `MachineRestoreGameTests.demotedChunkDropsAPendingRestore` |
| S05×E02〜S10×E02 | 代表は S09: `MachineSaveGameTests.demotedChunkSavesAndStopsTheMachine`、`demotedChunkIsMarkedUnsavedOnCompletion`（完了を受け取ってから載せる。規則 5）、`demotedChunkCompletionReachesDiskWhileInMemory`、`demotionOfACapturedMachineRaisesTheHolderFlag`（#761）。S05〜S08・S10 の取り出しの判定は E01 と同じ（上の行） |
| S11×E02, S12×E02 | `MachineSaveGameTests.demotedChunkSettlesAMachineStoppedAfterCapture`、`demotionSettleOfAStoppedMachineRaisesTheHolderFlag`（S11）。S12 のそろえは E01 の S12 の行 |

### E03 チャンクが FULL に戻った

| マス | テスト |
| --- | --- |
| S01×E03 | `ComputerCaseTest`「電源が入っていたら復元の順番待ちになり、IDがなければつないでから冷えた起動する」（電源が切れていれば `beginRestore` は偽） |
| S02×E03 | `ComputerCaseLoadFailureTest`「復元でマシンを作る処理が投げたら順番待ちを抜けてエラーにし電源は残す」（#808 の台は次の `beginRestore` でまた順番待ち） |
| S14×E03 | `MachineRestoreGameTests.restoresTheDemotionSaveWhenTheChunkIsFullAgain` |
| S03×E03 | `MachineRestoreGameTests.deferredClaimWhileTheChunkLeavesFull` |
| S04×E03 | `RestoreQueueTest`「積んだ順にtickごとの上限まで始め、重ねて積まない」 |
| `onLoad` の前のケース | `MachineSaveGameTests.promotedChunkWaitsForOnLoadBeforeRestoring`、`MachineRestoreGameTests.restoresAPromotedChunkCaseAfterOnLoad` |
| S05×E03〜S12×E03 | 起きない・テストなし（FULL でなくなったときに E02 が外している。E02 の行のテストが外すことを確かめる） |

### E04 ケースの読み込み・設置

| マス | テスト |
| --- | --- |
| S01×E04 | `MachineRestoreGameTests.poweredOffCaseIsNotRestored`（`PoweredOn` 偽のタグを読み込んで claim を通し、OFF のまま。タグのない古いセーブデータも同じ） |
| S04×E04 | `MachineRestoreGameTests.restoresARunningComputerOnLoad` |
| S03×E04 | `ClaimIoGameTests.claimsThatNeedAReadWaitOffTheMainThread`、`ClaimIoGameTests.deferredClaimCaseIsInertAndUnloadCancelsIt`（電源ありは印だけで列に積まない） |
| S05×E04〜S12×E04, S14×E04 | 起きない・テストなし（読み込んだばかりのケースにマシンはない） |

### E05 待っていた claim の確定

| マス | テスト |
| --- | --- |
| S03×E05 | `MachineRestoreGameTests.restoresACaseWhoseClaimWaitedForARead`（S04 へ）、`MachineRestoreGameTests.deferredClaimWhileTheChunkLeavesFull`（S14 へ）、`ClaimIoGameTests.pullingAPartWhileTheClaimWaitsKeepsTheWait`（`poweredOn` 偽 → S02。#1189）、`MachineDeferredClaimTest`「同じIDの写しは来た順に確定し、先の台がKEPT、後の台が重複になる」 |
| 待ちでなくなった・消えた・アンロード済み | `ClaimIoGameTests.deferredClaimForACaseNoLongerWaitingIsDropped`、`MachineDeferredClaimTest`「取り消した待ちは確定せず、索引にも残らない」 |
| S01×E05, S02×E05, S04×E05〜S12×E05, S14×E05 | 起きない（`onDeferredClaim` の守り。上の「待ちでなくなった」の行のテスト） |

### E06 サーバーの停止

停止の本物の入口（`onServerStopping`）はサーバーを止めるので、GameTest は `ServerMachines.saveForStop` を直に呼ぶ。

| マス | テスト |
| --- | --- |
| S01×E06, S02×E06, S14×E06 | `MachineSaveGameTests.flushingTheClaimMarksReachesTheDisk`、`flushingTheClaimMarksAChunkThatJustLeftFull`（#762 の `flushChangedLater`） |
| S03×E06 | `ClaimIoGameTests.deferredClaimCaseIsInertAndUnloadCancelsIt`（どの方針でも取り出さない） |
| S04×E06 | `MachineRestoreGameTests.stopSaveLeavesAQueuedRestoreAlone`（マシンがないので `saveForStop` の取り出しに乗らず、列も印も ID もそのまま。#1189）。読み込み直しは `MachineRestoreGameTests.restoresARunningComputerOnLoad` |
| S05×E06, S06×E06, S07×E06 | `MachineRestoreTest`「後段の後も、知らせ（RESTORED）が返るまでは保存しない」（`Machine.captureCopyAttempt` が `restoreTransient` で `Declined`） |
| S08×E06, S10×E06 | E01 の S08・S10 の行と同じ判定（`BOOTING`・`REBOOT_PENDING` の写し）。停止の手順の待ちは `MachineSaveGameTests.stopSaveSettlesAMachineStoppedAfterCapture` |
| S09×E06 | `MachineSaveGameTests.identityGenerationsAndMarks`（書き終わってから世代を進め、チャンクの保存で印）、`stopMarksAChunkThatJustLeftFull`（FULL でなければ `isUnsaved`。#653） |
| S11×E06, S12×E06 | `MachineSaveGameTests.stopSaveSettlesAStoppedMachine`、`stopSaveSettlesAMachineStoppedAfterCapture`、`stopMarksAChunkThatJustLeftFullForAStoppedMachine`。S12 のそろえは E01 の S12 の行 |
| 取り出しの後のアンロードの列 | `ChunkUnloadDrainGameTests.drainRunsMainThreadTasksBetweenRequeues`、`requeueingTaskLeavesQueueWhenDrainTimesOut` |

### E07 停止の後に来る `ChunkEvent.Unload`

| マス | テスト |
| --- | --- |
| S08×E07〜S10×E07（取り出し済み） | `MachineSaveGameTests.unloadAfterTheStopSaveMarksTheChunkOfACapturedMachine`（`saveForUnload(adopt = true)` の `isCaptured` の枝。NBT が古い世代を指していればチャンクに `isUnsaved`、取り直さない。#1189）。代表は S09。同じ枝の FULL でなくなった側は `demotionOfACapturedMachineRaisesTheHolderFlag` |
| S01×E07〜S07×E07, S11×E07, S12×E07, S14×E07 | E01 の各行のテスト（同じ経路）。アンロード待ちで holder が見えない台の印を、続くアンロードが付ける（#653）のは `MachineSaveGameTests.unloadMarksACaseWhoseChunkHolderWasGone`（マシンのない台に `markChunkUnsaved` で覚えさせた印） |

### E08 自動保存

GameTest のサーバーでは自動保存を切っているので、GameTest は自前の `AutosaveRotation` を回す。

| マス | テスト |
| --- | --- |
| S01×E08, S02×E08, S04×E08, S14×E08 | `MachineRestoreGameTests.autosaveCycleTakesOnlyCasesWithAMachine`（`autosaveCandidates` は `machine != null` で復元の途中でない台だけ。マシンのない台は入らず、対照の動いている台は入る。#1189） |
| S03×E08 | `ClaimIoGameTests.deferredClaimCaseIsInertAndUnloadCancelsIt`（待つ間の台は周期に入らない。#1189） |
| S05×E08, S06×E08, S07×E08 | `AutosaveRotationTest`「READYのまま待っても写せない台（取り出しがDeclined）は書いたものとして数え、周期が終わる」、`MachineRestoreTest`「後段の後も、知らせ（RESTORED）が返るまでは保存しない」 |
| S08×E08 | `AutosaveRotationTest`「4 tick経ってもREADYにならない台は飛ばされ、次の周期の先頭に来る。3 tick目にREADYになった台は書かれる」 |
| S09×E08（READY） | `AutosaveRotationTest`「2回目から相当 - 1000台・回数1は64 tickで一巡し、飛ばす台はない」、`AutosaveCaptureTest`「写しが取れたらその回数を返し、取り直さない」 |
| S09×E08（一瞬の TRANSIENT） | `MachineQuiesceTest`「自動保存の取り出しがstepの始めの一瞬に当たるとNOT_READYで、READYに戻れば写す」、`AutosaveRotationTest`「READYを見た後の取り出しの時に一瞬TRANSIENTだった台は、同じ周期の次のtickに書かれる」、「handleがREADYのまま窓に当たり続ける台は、2倍のautosaveQuiesceTicksまでに飛ばされ、周期は終わる」、`MachineSaveGameTests.autosaveRetriesACaseCaughtInATransientWindow` |
| S09×E08（TRANSIENT） | `AutosaveRotationTest`「4 tick経ってもREADYにならない台は飛ばされ、…」、`MachineQuiesceTest`「stepの途中の待機点型はTRANSIENTで、SKIP_IF_TRANSIENTは写さない」、「stepの途中の待機点型と保存できないプロセスがいる台はTRANSIENTで、SKIP_IF_TRANSIENTの取り出しは断る」 |
| S09×E08（UNSAVEABLE。init 以外） | `AutosaveRotationTest`「UNSAVEABLEの台は待たずに次のtickに書き、飛ばさない」、「予算待ちでageが上限を過ぎたUNSAVEABLEの台も飛ばさずに書く」、「UNSAVEABLEのまま窓に当たり続ける台も、2倍のautosaveQuiesceTicksまでに飛ばされ、周期は終わる」、`MachineQuiesceTest`「待機点にいないブロッキング型はUNSAVEABLEで、自動保存の写しでも殺す」、`MachineDeltaCaptureTest`「写しの中で落とすプロセスの区画は、全体か差分かの勘定に入れない」、「中身を取れないと分かるREADYのプロセスの区画も、全体か差分かの勘定に入れない」、`AutosaveP2GameTests.autosaveDropsOnlyTheResidentP2Process`（#1274） |
| S09×E08（UNSAVEABLE。init） | `MachineDeltaCaptureTest`「initが保存できない台は、自動保存の方針では何も変えずにDeclined、アンロードの方針ではINIT_KILLED」、「initの中身を取れないと分かる台も、自動保存の方針ではDeclined、アンロードの方針ではINIT_KILLED」（#1274） |
| S10×E08 | `RebootBackoffMachineTest`「起動の途中と、rebootを受け付けて止まり切る前は、保存を待つ価値がある」（TRANSIENT のまま）と S08 の行（飛ばす） |
| S11×E08 | `BootTest`「ゲストが止めた台は、ケースが外す前なら自動保存の方針でも写せる」（#1189） |
| S12×E08 | `CaptureCrashedTest`「CRASHEDの台は、知らせを配る前でもどちらの方針でも写さない」 |

### E09 書き込みの完了

| マス | テスト |
| --- | --- |
| 全状態 × E09（W あり） | `AsyncSaveGameTests.identityAdvancesOnCompletion`、`overlappingReservationsCompleteInOrder`（大きい世代だけ採る）、`reassignedIdIsAdopted`（ID が違えば比べずに採る）、`MachineSaveGameTests.demotedChunkIsMarkedUnsavedOnCompletion`（FULL でなければ `isUnsaved`）、`MachineSaveStoreAsyncTest`「全体の書き込みの完了を受け取るまでは前の基準、失敗なら基準もcommittedも変わらない」 |
| 壊したケース × E09 | `AsyncSaveGameTests.breakDuringWriteDeletesTheSaves` |

### E10 電源ボタン

| マス | テスト |
| --- | --- |
| S01×E10, S02×E10 | `ComputerCaseTest`「部品がそろえば電源でマシンが作られ、もう一度押すと止まる」、「部品が足りなければエラーで、マシンを作らない」、`ComputerCaseLoadFailureTest`「電源を入れてマシンを作る処理が投げたらエラーにして投げ直し電源は入れない」、`CaseBlockGameTests.powerButtonStartsAndStopsMachine`、`powerWithoutPartsShowsError`、`BootLanguageGameTests`（#661 の言語） |
| S14×E10 | `ComputerCaseTest`「FULLでないチャンクで休止した台は、電源ボタンで復元せずに新しく起動し、部品が足りなければ電源を切る」（#1189） |
| S03×E10 | `ClaimIoGameTests.deferredClaimCaseIsInertAndUnloadCancelsIt`、`ClaimIoGameTests.pullingAPartWhileTheClaimWaitsKeepsTheWait`（#1189） |
| S04×E10 | `MachineRestoreGameTests.powerButtonWhileQueuedLeavesTheRestoreQueue`、`ComputerCaseTest`「復元の順番待ちの間に電源を切ると、始めない」 |
| S05×E10〜S10×E10 | S05・S06: `ComputerCaseTest`「知らせが届く前に電源を切ったら、古いマシンにはつながない」、`MachineRestoreGameTests.turningOffWhileRestoringDoesNotWireTheOldMachine`。S07: `ComputerCaseRestoreStepsTest`「戻せたときにonReadyの中で電源を切ったら、外したマシンの呼び出しは配り直さず、finishedは呼ぶ」。S09: `CaseBlockGameTests.powerButtonStartsAndStopsMachine`。S08・S10 は `turnOff` が呼ぶ `stop`: `BootTest`「rebootの後にstopすると再起動しない」、`RebootBackoffMachineTest`「待つ間にstopすると再起動せず、借りも返す」 |
| S11×E10, S12×E10 | `ComputerCaseTest`「止まった・CRASHEDの知らせが届く前に電源を切ると、どちらもOFFにして後の知らせは捨てる」（#1189） |

### E11 `reboot` の求め

| マス | テスト |
| --- | --- |
| S09×E11 | `BootTest`「rebootはすべて止まってからonRebootRequestedを1回呼び、既定の実装でもう一度起動する」、`WasiP1PowerTest`「rebootは受け付けたら戻らず、すべて止めてから起動し直す」、`RebootBackoffMachineTest`「動いたtick数だけ借りが減る」 |
| S10×E11 | `RebootBackoffMachineTest`「待つ間に重ねてrebootしても、期限も借りも列の項目も起動し直す回数も変わらない」、「通知を積んだ後、配る前に重ねてrebootしても、借りも起動し直す回数も変わらない」 |
| S11×E11 | `BootTest`「再起動の通知を積んで配る前も止まっていない扱いで、stopで取り消すと止まった扱い」（STOPPED の台が受け付ける）、`ComputerCaseTest`「再起動を待つ間はSTOPPEDが先に届いても電源を切らず、期限の後に同じマシンが起動し直す」 |
| S12×E11 | `BootTest`「再起動の途中でもCRASHEDなら止まった扱い」（最後に `reboot` を断ることを確かめる。#1189） |
| S01×E11〜S08×E11, S14×E11 | 起きない・テストなし（マシンがない・`quiesce` で止まっている・ゲストのプロセスがまだない）。一度も起動していない台が断ることは `BootTest`「rebootはすべて止まってから…」の先頭 |

### E12 再起動の通知と、起動ループの待ちの期限

| マス | テスト |
| --- | --- |
| S10×E12 | `RebootBackoffMachineTest`「繰り返す再起動は期限のtickまで遅らせ、期限のtickで1回だけ起動し直す」、`BootTest`「rebootはすべて止まってから…」、`MachineRestoreTest`「戻したマシンでもプロセスの再起動の求めを受け付け、戻した表を片付けて最後のBootConfigで起動し直す」 |
| S10×E12（外した後） | `MachineManagerTest`「起動の失敗と再起動の求めを転送し、外した後は捨てる」 |
| そのほかの状態 × E12 | `RebootBackoffMachineTest`「待つ間にstopすると再起動せず、借りも返す」、「待つ間にbootすると受け付け、古い期限では起動し直さない」 |

### E13 init の終了・`poweroff`

| マス | テスト |
| --- | --- |
| S09×E13 | `ComputerCaseTest`「initが自分で終わったら電源が切れて表示もOFFになる」、「ゲストがkibi_computer_powerで止めたら電源が切れる」 |
| S11×E13（保存の経路が先） | `ComputerCaseTest`「止まったSTOPPEDの台は、知らせの前にそろえるとOFFにして電源を切る」、「ゲストが止めた直後のSTOPPINGの台も、そろえると写す前に電源を切る」 |
| S10×E13 | `ComputerCaseTest`「ゲストがkibi_computer_powerで再起動しても電源は切れない」、「再起動を待つ間はSTOPPEDが先に届いても電源を切らず、…」 |
| S05×E13〜S07×E13 | `MachineRestoreTest`「戻したプロセスは知らせが返るまで動かない」、`ComputerCaseTest`「復元の途中の台は、STOPPEDでもそろえても何もしない」 |
| S01×E13〜S04×E13, S08×E13, S12×E13, S14×E13 | 起きない・テストなし（init が動いていない・CRASHED は抜けない） |

### E14 起動の失敗

| マス | テスト |
| --- | --- |
| S08×E14 | `ComputerCaseTest`「起動に失敗したらエラーにしてマシンを外し、電源ボタン1回でまた起動する」、「再起動の後に起動に失敗してもエラーにして外す」、「戻せずに冷えた起動をして失敗したらエラーにして外す」、`TestComputerGameTests.bootFailureShowsErrorAndDisconnectsWiring`、`BootGameTests.bootWithoutDiskFails` |
| S08×E14（知らせの前に保存の経路） | `ComputerCaseTest`「起動に失敗したSTOPPEDの台は、知らせの前にそろえるとBOOT_FAILEDでなくOFFになる」 |
| S08×E14（もう起動し直した） | `ComputerCaseTest`「古いマシンや動いているマシンの起動の失敗は無視する」 |
| `stop` で取り消した起動（知らせは出ない） | `BootTest`「起動の途中のstopではinitを作らず、何も知らせない」（`host.failures` が空）、`CompileWaitTest`「起動の途中のstopで、initの読み込みを待たずに起動をやめる」、`ComputerCaseTest`「起動を待たせる口で止めた台は、閉じなくてもstopで待ちが解けて止まる」（ケースの `error` が空。#1189）。取り消しでなく失敗した起動は `CompileWaitTest`「読み込みの後にinitを作れず起動に失敗したら、取り消しの登録は外れ、失敗は1回だけ知らせる」 |
| そのほかの状態 × E14 | 起きない・テストなし（起動中でない台には `BootSequence` がない） |

### E15 カーネルの不整合（CRASHED）

| マス | テスト |
| --- | --- |
| S05×E15 | `MachineRestoreTest`「表に入れる途中で失敗したらCRASHEDにし、知らせは送らず、作ったものを返す」 |
| S07×E15〜S11×E15 | 代表は S09: `ComputerCaseTest`「マシンがCRASHEDになるとエラーにして外す」、「CRASHEDになると、画面に理由を書いてからマシンを外す」、「そろえずにCRASHEDの知らせが届いた台の原因も、マネージャーの出し先に1回だけ出る」、`TestComputerGameTests.crashedMachineDisconnectsWiring`。S10: `BootTest`「再起動の途中でもCRASHEDなら止まった扱い」、`RebootBackoffMachineTest`「rebootを受け付けて止まり切る前にCRASHEDになった台は、保存を待たず、写さない」 |
| S12×E15（知らせの前に保存の経路） | `ComputerCaseTest`「CRASHEDの知らせの前にそろえると、…」、「CRASHEDでそろえた台の原因は、マネージャーの出し先に1回だけ出て、後の知らせで重ならない」 |
| S01×E15〜S04×E15, S06×E15, S14×E15 | 起きない・テストなし（マシンがない・表が空） |

### E16 プレイヤーがブロックを壊す・爆発

| マス | テスト |
| --- | --- |
| S01×E16, S02×E16, S04×E16〜S12×E16, S14×E16 | `MachineSaveGameTests.identityGenerationsAndMarks`（プレイヤーの破壊）、`MachineSaveGameTests.explosionDeletesTheSaves`、`AsyncSaveGameTests.breakDuringWriteDeletesTheSaves`（W があれば予約の ID）、`PlayerAccessGameTests.strangersCannotBreakOwnedCases`・`ownedCasesSurviveExplosions`（ADR 0131）。代表は S09 |
| S03×E16 | `ClaimIoGameTests.breakingADeferredClaimDeletesTheSavesOnceOwned`、`MachineDeferredClaimTest`「待つ間に壊した台は、確定してKEPTならディレクトリを消し、…」ほか 2 件 |

### E17 そのほかの `setRemoved`

| マス | テスト |
| --- | --- |
| 全状態 × E17 | `MachineSaveGameTests.identityGenerationsAndMarks`（`setRemoved` だけではディレクトリを消さない）、`MachineManagerGameTests.slotFollowsBlockEntityLifecycle`（外して閉じる）、`MachineManagerTest`「MachineSlotはアンロードと破壊を区別し、自分のマシンだけ外す」、`ComputerCaseTest`「アンロード・破壊でマシンを外してOFFにする」 |

### E18 部品・ディスクを抜く・挿す

| マス | テスト |
| --- | --- |
| S01×E18, S02×E18, S14×E18, S03×E18（電源オフ） | `ComputerCaseTest`「ゲストが止めた後は電源が切れていて、根のディスクを抜いても何も起きない」 |
| S03×E18（電源あり） | `ClaimIoGameTests.pullingAPartWhileTheClaimWaitsKeepsTheWait`（#1189） |
| S04×E18 | `MachineRestoreGameTests.removingARequiredPartWhileQueuedLeavesTheRestoreQueue`、`swappingAPartWhileQueuedKeepsTheRestoreQueue` |
| S05×E18〜S07×E18 | `MachineRestoreBranchesTest`「復元の途中で予約の後に頼るディスクを抜くと止めるべきと答え、…」、「復元の途中で予約の前に頼るディスクを抜いても止めるべきと答え、…」 |
| S08×E18〜S10×E18 | `ComputerCaseTest`「動いている間に必須の部品を抜くと止まる。拡張カードは止めない」、「動いている間に根のディスクを抜くと止まり、足りない部品はSTORAGE」、「根でないディスクを抜いても、ディスクを足しても止めない」、`DiskHotplugTest`「起動の途中に挿して根に選ばれたディスクを、initを作る前に抜くと止めるべきと答える」（S08）、`DiskHotplugTest`「再起動の待ちとゲストが止めた後に根以外を抜いても止めず、イベントも出さない」（S10） |
| S11×E18, S12×E18 | `ComputerCaseTest`「止まった・CRASHEDの知らせが届く前に必須の部品を抜くと、MISSING_PARTSにして後の知らせは捨てる」（`partsChanged` が止める。S11 と S12。#1189）、`DiskHotplugTest`「再起動の待ちとゲストが止めた後に根以外を抜いても止めず、イベントも出さない」（S11 の `Machine.disksChanged` の戻り値） |

### E19 持ち主の変更（`owner.bin` の epoch）

| マス | テスト |
| --- | --- |
| 読み込み × `KEPT`・`TAKEN_OVER` | `MachineClaimTest`「アンロードした後に同じUUIDを別の位置で読み込むと引き取る」、「AからBへ運び、Aへ運び戻しても状態が残る」 |
| 読み込み × `NEW_ID_*` | `MachineClaimTest`「同時に読み込まれた重複は、後から来た方が新しいUUID」、`ColdBootCauseTest`「新しいIDを振った直後なら NEW_ID」、`MachineSaveGameTests.identityGenerationsAndMarks`（写したタグ） |
| S05×E19〜S12×E19 | `MachineRestoreGameTests.runningCaseClaimsAMergedIdSynchronously`。代表は S09 |
| S01×E19, S02×E19, S04×E19, S14×E19 | `ClaimIoGameTests.claimDeferredWhileQueuedLeavesTheRestoreQueue`（S04 → S03）、`ClaimIoGameTests.pastedCopiesDoNotTouchTheDisk`（その場で決まる） |
| S03×E19 | `ClaimIoGameTests.reclaimDuringTheWaitOffersTheSkippedRestore` |
| `identity` のある台 × `/data merge` | `MachineSaveGameTests.identityGenerationsAndMarks` |
| 書くとき × 持ち主・epoch が合わない | `MachineSaveStoreTest`「書く前の確かめ - owner_binの持ち主・epochが違えば元のディレクトリに書かず振り直す」、`MachineSaveStoreAsyncTest`「持ち主が合わないsubmitは新しいIDの世代1、続く予約は新しいIDの世代2」、`AsyncSaveGameTests.reassignedIdIsAdopted` |

### E20 持ち主の変更（プレイヤーの権限）

| マス | テスト |
| --- | --- |
| 全状態 × E20 | `PlayerAccessGameTests.machinesFollowTheOwnersFairShareGroup`、`accessIsSavedInTheBlockEntity`、`FairShareWiringTest`「待機点型のstepは、並んだときの組で許可を借り、持ち主が変わっても借りた組へ返す」 |

### E21 復元の順番が来た

| マス | テスト |
| --- | --- |
| S04×E21（書き込みが終わっていない） | `RestoreQueueTest`「書き込みの終わっていない台は何分たっても始めず、書き終わった次のtickに始める」、「書き込みが失敗しても断られても、待ちは終わる」、「書き込みを10秒より長く待つ台があれば、台数と最長の秒数と列の進みを1分に1本までWARNINGに出す」、「書き込みを2秒より長く待つ台を、待ち1回につき1回だけ知らせる」、「知らせる先がなかった台は、2秒より後にもう一度渡し、知らせられたら止める」、`MachineRestoreGameTests.waitsForTheWriteAndRestoresTheReservedGeneration`、`shortWaitForTheWriteShowsNoNotice`、`waitNoticeSkipsScreensOfOtherComputers`、`waitNoticeDoesNotLoadTheNeighborChunk`、`powerCyclingWhileWaitingForTheWriteBootsFresh` |
| S04×E21（保存元あり） | `MachineRestoreGameTests.restoresARunningComputerOnLoad`、`restoreFromSaveIsCounted` |
| S04×E21（保存元なし） | `ComputerCaseTest`「電源が入っていたら復元の順番待ちになり、IDがなければつないでから冷えた起動する」、`ComputerCaseRestoreStepsTest`「保存元があってもrestoreが断ったら、同期でonReady、起動、RESTORE_FAILEDのfinishedを1回だけ届ける」、`ColdBootCauseTest`（3 件）、`MachineRestoreGameTests.coldBootsWithoutIdentityReportsNoIdentity`、`restoreStatsCountEachOutcome` |
| S04×E21（部品が足りない） | `ComputerCaseTest`「復元で部品が足りなければエラーにして電源を切る」 |
| S04×E21（用意・マシンを作る処理が投げた） | `ComputerCaseLoadFailureTest`「復元でマシンを作る処理が投げたら…」、「復元の前の用意が投げたら…」、`RestoreQueueTest`「1台が投げても残りの台を始め、投げた台は積み直さない」、`MachineRestoreGameTests.failedRestorePreparationLeavesAnErrorNotRunning` |
| 順番待ちでない台 × E21 | `ComputerCaseTest`「復元の順番待ちの間に電源を切ると、始めない」、`ComputerCaseLoadFailureTest`「順番待ちでなければ復元をやめても表示を変えない」 |

### E22 復元の前段の成否

| マス | テスト |
| --- | --- |
| S05×E22（成功） | `MachineRestoreTest`「入力を待っていたp1のプロセスを戻し、続きの入力に答える」 |
| S05×E22（失敗） | `MachineRestoreTest`「戻せる世代がなければ冷えた起動待ちになり、受け手が始める」、`MachineRestoreBranchesTest` の冷えた起動の各件（理由ごと）、`LimitLoweredRestoreTest`「RAMを下げて写しが収まらなければ、上限の理由で冷えた起動になる」（`OVER_LIMIT`）、`RestoreVersionTest`（`MOD_VERSION`） |
| S05×E22（取り消し） | `MachineRestoreTest`「表に入れる前にstopすると取り消し、マシンは止まったまま」、`RestoreModuleWaitTest`「読み込みを待つ間にstopすると、読み込みを取り消してCANCELLEDが1回だけ届く」・「時間切れのやり直しを待つ間にstopすると、タイマーを外してCANCELLEDが1回だけ届く」 |
| S06×E22（配る前の取り消し） | `MachineRestoreTest`「冷えた起動待ちで知らせを配る前にstopすると、CANCELLEDが1回だけ届く」 |

### E23 復元の後段の成否

| マス | テスト |
| --- | --- |
| S05×E23（成功） | `MachineRestoreTest`「戻したプロセスは知らせが返るまで動かない」、`RestoreEventTest`「成功した復元で、実時間とゲーム内時間の飛びを1件ずつ届ける」 |
| S05×E23（失敗） | `MachineRestoreTest`「表に入れる途中で失敗したらCRASHEDにし、…」、「採用済みの親と未採用の子が混ざる位置で後段が失敗しても、…」、`MachineRestoreBranchesTest`「表に入れた後に後段が失敗しても、…」 |
| S05×E23（取り消し済み） | `MachineRestoreTest`「取り消した後のrestoreは断り、古い前段のものは返す」 |

### E24 復元の終わりの知らせ

| マス | テスト |
| --- | --- |
| S07×E24 | `ComputerCaseRestoreStepsTest`「戻せたときにonReadyが投げても、積んだ呼び出しを配り直してdetachedで終え、finishedを呼ぶ」、`MachineRestoreBranchesTest`「復元の後に、保存した表にない挿さっているディスクを自動でマウントしてdisk-insertedを出す」、`MachineRestoreGameTests.restoredShellRedrawsThePrompt` |
| S06×E24 | `ComputerCaseTest`「戻せなければ知らせの後につないで冷えた起動する」、`KilledOnSaveNoticeTest`「initを写しの中で殺した写しは、冷えた起動の前に1行出し、…」 |
| `onReady` が投げた | `ComputerCaseRestoreStepsTest`「冷えた起動でonReadyが投げても、…」、「onReadyとfinishedの両方が投げても、…」 |
| 今のマシンでない・CANCELLED | `ComputerCaseTest`「知らせが届く前に電源を切ったら、古いマシンにはつながない」、`ComputerCaseRestoreStepsTest`「冷えた起動でonReadyの中で電源を切ったら、外したマシンは起動せず、finishedは呼ぶ」 |

### E25 異常終了の後の起動（書きかけの世代）

| マス | テスト |
| --- | --- |
| S04×E25（NBT の世代のファイルがある） | `MachineRestoreGameTests.restoresARunningComputerOnLoad` |
| S04×E25（NBT の世代のファイルがない） | `MachineSaveStoreAsyncTest`「NBTの世代がないときは直下の世代に戻し、再起動の後の掃除でも残す」、`MachineRestoreGameTests.restoresTheReservedGenerationBeforeTheCompletionArrives` |
| S04×E25（`owner.bin` を書く前に落ちた） | `MachineClaimTest`「引き取りのowner_binを書く前に落ちても、次の起動で引き取り直し、原本は古い写しになる」、「KEPTや新しいIDのowner_binを書く前に落ちても、次の起動でまたKEPTになる」 |
| 全状態 × E25（残った `*.tmp`） | `MachineSaveStoreAsyncTest`「初めて書くディレクトリの残ったtmpを片付け、世代のファイルは消さない」、`MachineSaveStoreTest`「tmpが残っても世代として読まない」 |
| S01×E25・S04×E25・S14×E25（`PoweredOn` が古い） | `MachineClaimTest`「引き取った後、チャンクの保存の前に落ちたとき（NBTのepochが古く持ち主が自分）はKEPTで直す」（チャンクの NBT が前の値のまま読まれる場面の代表）。`PoweredOn` そのものは E04 の行のテスト |
| 全状態 × E25（ディスクの中身） | テストなし（原則（決定 13）の説明で、振る舞いを足さない） |

### E26 掃除（ADR 0564）

| マス | テスト |
| --- | --- |
| S01×E26〜S12×E26, S14×E26 | `SaveCleanupTest`「このサーバーで見たIDは問わずに残す」、`ClaimIoGameTests.breakingADeferredClaimDeletesTheSavesOnceOwned`（S03 の待つ間も見た ID） |
| 読み込まれていない台 | `SaveCleanupTest`「指されていないディレクトリだけを消し、ある・判定できないものは残す」、「猶予の中のディレクトリは残す」、「安全の上限に当たれば1つも消さず、forceなら消す」、`SaveCleanupGameTests.cleanupDeletesOnlyUnreferencedDirectories` |

### E27 デバイスのつなぎ替え

| マス | テスト |
| --- | --- |
| S08×E27, S09×E27, S10×E27 | `DeviceWiringGameTests.screenChunkReloadReconnects`（S09）、`TestComputerGameTests.screenPlacedWhileRebootingIsReconnected`（S10）、`BootTest`「再起動の途中は止まっていない扱いで、…」・「initを作る区間の途中でも、ロックなしの読み手には止まって見えない」（S08。`isRunningBootingOrRebooting`） |
| S05×E27, S06×E27, S07×E27 | `MachineRestoreGameTests.turningOffWhileRestoringDoesNotWireTheOldMachine`（結線は `onReady` までマシンにつながない）、`ComputerCaseTest`「電源が入っていたら復元の順番待ちになり、…」（`onReady` でつなぐ） |
| S11×E27, S12×E27 | `TestComputerGameTests.replacingScreenDoesNotReconnectStoppedMachine`、`screenPlacedAfterCancelledRebootIsNotReconnected`、`BootTest`「再起動の通知を積んで配る前も止まっていない扱いで、…」（ゲストが止めた台は偽）、「再起動の途中でもCRASHEDなら止まった扱い」 |
| S01×E27〜S04×E27, S14×E27 | `DeviceWiringGameTests.rewireSkipsWhenCaseHasNoMachine` |

## 比べた案

- **状態の直積の表**: `MachineState` 4 × 旗 × 電源 × 復元の段 × 保存の段は、起きない組がほとんどで読めず、#1189 で全マスを回せない。採らない
- **20 列近い 1 枚の表**: 事象ごとの小さな表のほうが、マスごとに実装の場所と根拠を書ける。採らない
- **ADR 0081・0085 の本文を書き換える**: 追記の多い ADR に要約を書き足さない（決定 11）。冒頭からこの ADR にリンクするだけにした
