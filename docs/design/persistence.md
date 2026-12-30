# 保存の今の決まり

領域の索引は [README.md](README.md)。この文書が、保存・復元・電源の今の決まり。書き込みのスレッドの整合の規則（ADR 0084 の規則 1〜12）のように、まだ ADR にだけある細かい決まりは、本文から番号で引く。

- **状態表**（「状態」「事象」「表」）: 状態 × 事象 → 次の状態と動作。ADR 1188 から移した（#1281）。決めた理由と経緯は [ADR 1188](../adr/1188-save-power-state-table.md)
- **保存の規則**（「保存の規則」）: ディスクに何が残っていれば、どの ID で、どの世代から戻し、何を消すか（#1282）
- **方式と置き場**: 何を、どこに、いつ保存し、どう戻すか。[stage1-basic-os.md](stage1-basic-os.md) の 3.9 節と決定 10 から移した（#1282）

## 状態表の書き方

- 状態は、印の直積ではなく、実際に起きる組に名前を付けた **13 の合成状態**（S01〜S12 と S14。S13 は電力不足のために取っておく行で、マスは書かない）。取り出しの quiesce と書き込み中は、どの状態にも重なる**直交の印**（Q・W）として別に書く。
- 事象は **E01〜E27**。マスの ID は `S<状態>×E<事象>`（例: `S09×E01`）。テストはこの ID で参照するので、**ID は振り直さない**。足すときは末尾に番号を足し、消すときは欠番にする。
- 事象ごとに「状態 → 次の状態・動作」の表を置く。起きないマスも「起きない（理由）」と書き、空欄にしない。似た動作の状態は 1 行にまとめ、行の先頭に含むマスの ID を並べる。
- 実装の場所は「クラス.メソッド」で書き、行番号は書かない。
- 新しい遷移を足すときは表に行を足し、下の「テストの対応」にテストを足す。
- 表の中の D1〜D3 は、移す前の表で実装と食い違っていたマス（どれも解消。ADR 1188 の「今の実装と食い違うマス」）。

## 原則（ディスクとプロセス）

**ディスクはその場で書き、プロセスは世代に戻る。異常終了の後は食い違いうる。**

- ディスク（`disk:<id>`・内蔵ディスク。ADR 0124）への書き込みは、ゲストが書いた時点でホストのファイルに入る。世代のファイルには入らない
- プロセスの状態（メモリ・fd の位置・待ち）は、最後に書けた世代に戻る（チャンクのアンロード・停止・自動保存の時点）
- そのため、サーバーが異常終了した後や、自動保存の前の世代に戻ったときは、「ディスクは新しく、プロセスは古い」ことがある（例: エディタが書き終えたファイルを、戻ったプロセスはまだ書く前だと思っている）
- **伸びたファイル**: 保存の後に伸びたファイルでも、追記でない fd は保存した位置から上書きし、その後ろと長さは変えない。fd は無効にしない（決定的な出力や `cp` は、書き直して正しく終わるため。#1319）。追記の fd は末尾に書く
- **サーバーの OS ごと落ちたとき**（停電など）は、逆向き（プロセスが新しく、ディスクが古い）にも食い違いうる。ゲストの書き込みがまだホストのキャッシュにある間に、世代の fsync とチャンクの NBT の保存が終わり、その直後に OS ごと落ちたときだけ。サーバーのプロセスだけが落ちたときは起きない（#1319）
  - 世代の前に、ディスクの全ファイルを fsync することはしない（台とファイルの数だけ、書き込みが重くなる）
  - ディスクまで書き出すのは、ゲストが `fd_sync` などを呼んだときだけ。標準 OS では、nano と vi の保存が、書いた fd を閉じる前（置き換えるなら rename の前）に呼び、失敗は保存の失敗として見せる
  - **残る穴**: rename 自体は永続化しない（親のディレクトリを sync しない）。rename の直後の停電では、名前が元のファイルを指したままのことがある。そのときも、残るのは元の中身か、sync 済みの新しい中身のどちらか
- デバイスを通してワールドにしたこと（置いた・掘った・運んだ）も、同じ向き（ワールドが先、プロセスが古い）に食い違う。そのため、同じ呼び出しがもう一度実行されうる。繰り返すと変わる操作の守り方は [devices-screen.md](devices-screen.md) の「次の機能が守る約束」の約束 1
- 食い違いを防ぐ仕組みは、ステージ1では作らない。エディタの「保存の失敗で元を失わない」（#837）は、この前提の上にある。man では `intro(7)` の「保存とディスク」（#1195）

## 方式と置き場

- **方式は待機点保存**（ADR 0030）。待機点にいるプロセスの、線形メモリ・可変グローバル・テーブルと、カーネルの状態を保存する。同じモジュールにしか戻せない。
- **置き場**（ADR 0081〜0083）:
  - ケースの NBT は、ID・世代・持ち主の epoch・電源だけ。
  - 中身は `<world>/kibicomputers/machines/<uuid>/<世代>.bin`。外枠は `KIBS`、節は KERNEL・PROCESS\_ABI・KILLED・TMPFS・DELTA\_BASE。知らない節は読み飛ばす。
  - モジュールは、内容のハッシュで `modules/` に置く。世代が指したときにだけ書き、指す世代がなくなったら消す（下の「モジュールを書く時機・消す時機」）。
  - メモリは書き換えた区画だけを Deflate する。差分は、最後の全体保存からの累積。
- **時機**は、チャンクのアンロード・停止・自動保存（仮 6,000 tick）。メインスレッドはロックの中で写すだけで、圧縮と fsync はサーバーに 1 本の書き出しスレッドが受け持つ（ADR 0084）。
- **ディスクのフォルダ**（`<world>/kibicomputers/disks/<id>/`。ADR 0124）:
  - フォルダは、カーネルが初めて開くときに作る。識別子を付けてから初めて開くのでないディスクのフォルダを作ったら（消えた・置き場のドライブがつながっていないなど）、ID と絶対パスを WARN に出し、起動の途中ならコンソールにも `kibi: disk folder was missing, created empty: disks/<id>` を出す（#1319）。「初めて」は、このサーバーの起動の間に `DiskStore.newId` で付けて、まだ開いていないこと（メモリ上だけ。保存しない）
  - 復元でも今は空で作る（WARN だけ）。復元では作らない形にするのは #1312
  - 置き場全体の版の印は作らない。置き方を変える版は、古い版に触らせないために、**古い場所（`disks`）を普通のファイルで塞ぐ**。古い版はディスクを開けず、空のフォルダも作らない。印を足す版は、**印がなければ版 1（今の置き方）と読む**（#1319）
- **保存できるか**はプロセスごとに `READY`・`TRANSIENT`・`UNSAVEABLE` の 3 つ。
  - 自動保存は、TRANSIENT があれば前の世代を残す。待っても保存できない UNSAVEABLE（p2 など）と、取る前に中身を取れないと分かるもの（可変の v128 のグローバルを持つ p1、start 関数を持つモジュールなど）は、写しの中でだけ落として残りを書く。ただし init がこのどちらかなら書かない（前の世代を残す）。マスは E08。
  - アンロードと停止は、写しの中で殺す。殺した pid は KILLED 節に書き、戻ったときにコンソールへ出す（ADR 0086）。
- **復元**（ADR 0085）:
  - その台の書き込みが残っていれば、終わるまで始めない（期限はない。#1273）。2 秒を超えて待つ台は、隣の、どのマシンにもつながっていない画面に `kibi: waiting for a save to finish; keep power on` を、待ち 1 回につき 1 回だけ書く（#1351。復元が終わって画面をつなぐと消える）。書ける画面がなければ（画面がない・ほかのマシンにつながっている・隣のチャンクが FULL でない。読み込ませない）、待つ間は 2 秒を超える間を置いて探し直す。
  - 前段は、起動用のスレッドでロックの外で動く。版の比較 → モジュールの読み直し → 復号 → マウント → インスタンスの順。
  - 後段はロックの中で、表に入れて RUNNING にし、`restored` を出す。
  - 前段の失敗は**冷えた起動**（理由は E22）、後段の失敗は CRASHED。
- **MOD の版**が文字列で違えば、全台が冷えた起動になる（ADR 0088）。更新をまたいで続きから動かすために、公開の前に #1320 で 1 回だけ保存の形を上げる。
- **台の保存の状態の置き場所**（#1287）: ID・`claim`・書き込み中の予約・完了の採用・戻す世代（G）の判断は、core の `MachineResidence` が 1 台に 1 つ持つ。電源と部品は `ComputerCase`。
  - 宿主（今はケースのブロックエンティティ）は小さな口（`ResidenceHost`）で見せる: 今の位置、消えたか、動かしてよいか、未保存の印、復元の用意、結線。core はチャンクを知らない。サーバーに 1 つのもの（置き場・復元の列・後で付ける印・数え口）は、別の口（`ResidenceServices`）にする。
  - 全台の順序は core の `MachineResidences`（サーバーに 1 つ。#1288）が持つ。毎 tick は、完了 → claim の確定 → マシンの tick → 復元の順番待ち → 後で付ける印 → 自動保存 の順。取り出しの手順（そろえる → 止める → 待つ → 取り出す → もう一度そろえる）は共通で、入口は次の 3 つに分ける。台ごとの処理と完了 1 件ごとの配りは、例外を投げてもほかの台を続ける。自動保存の途中で投げた台は、止めていれば閉じて、次の周期の先頭に回す（`AutosaveRotation.tick`）。
    - `unload`（アンロード）: 待機点の待ちは `unloadWaitBudgetMillis` まで（同じ tick のアンロードと降格の全部で）。予約の世代をその場で載せる（規則 4）
    - `demote`（FULL でなくなった）: 待ちは同じ予算。世代は完了を受け取ってから進める（規則 5）
    - `saveForStop`（停止）: 待ちは全台で `stopQuiesceMillis` まで。書き終わりを待ち、完了を受け取って世代を進める（規則 3）
  - 接続層に残すのは、イベントの登録、FULL の出入り、チャンクと holder への印、チャンクの NBT から世代を拾う所。保存が Minecraft の内側のフィールドに触る所は `ChunkInternals` に集める（掃除の保存先の調べは `SaveCleanups`）。
  - 書き込みの完了・claim の確定・復元の知らせは、宿主でなく `MachineResidence` に届く。途中で同じ位置の宿主に替わっても（`replaceHost`）、新しい宿主に伝わる。位置の付け替えは #1321。
  - 宿主は、NBT を読ませて（`load`）から入れる（`enter`）。`enter` の後の `load` は `/data merge` と同じに扱い、待っていた claim が決まるときのほかは、復元の順番待ちに入れない。1.20.1 は `/setblock`・構造物で `onLoad` が NBT の読み込みより先に来るので、`enter` を次の tick に遅らせる。
  - 世代の印（`ChunkDataEvent.Save`）と掃除は、ブロックエンティティの種類でなく「その座標に、その `MachineId` のタグがあるか」で見る。
- **今も残る制限**: p2 のコンポーネントは保存できない（#269、依存 #266）。標準 OS は p1 なので、ステージ1には響かない。1.20.1 には保存の一式がない（下の「1.20.1」。#224）。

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

マシンの `MachineState`（STOPPED・RUNNING・STOPPING・CRASHED の 4 つ）と、下の印の組で状態を決める。 <!-- check: machine-states=4 --> <!-- check: machine-state-names=STOPPED,RUNNING,STOPPING,CRASHED -->

| ID | 名前 | 定義となる印の組 | 書くスレッド |
| --- | --- | --- | --- |
| S01 | 電源オフ | マシンなし。`status` OFF、`poweredOn` 偽、`isRestorePending` 偽、claim の待ちでない | M |
| S02 | エラー表示 | マシンなし。`status` ERROR（`ComputerError` の `MISSING_PARTS`・`CRASHED`・`UNAVAILABLE`・`BOOT_FAILED`）。`poweredOn` は偽。ただし復元の用意・マシンを作る処理が投げた `UNAVAILABLE`（#808。`ComputerCase.abandonRestore`・`startRestore` の `load`）だけは真のまま | M |
| S03 | claim の待ち | `MachineResidence.isClaimDeferred`（#869）。`identity` なし、索引に入っていない。`poweredOn` が真なら `isRestorePending` も真（`status` RUNNING の表示）だが、順番待ちの列には入っていない。claim の待ちは続くので、E02（印が下りて OFF）・E18（印と `poweredOn` が下りて ERROR の `MISSING_PARTS`）の後も S03 のまま（`status`・`poweredOn` は定義に含めない。`isClaimDeferred` が真の間は、E05 まで電源ボタンが効かない） | M |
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
| W（書き込み中） | `MachineResidence.pendingSave`（最後の予約）と `MachineSaveStore.inFlight`（予約して完了を受け取っていない世代） | すべて（マシンを外した後も、完了を受け取るまで残る） |

### 読む順と書く順の不変条件

- **印と状態を読む順**: `bootingValue` → `stateValue` → `rebootRequested` → `rebootNotified`。書く側は「次の印を立ててから前の印を下ろす」（init を作るときは RUNNING にしてから起動中の印を下ろす、`reboot` は求めの印を立ててから止める、`maybePostRebootLocked` は通知の印を立ててから求めの印を下ろす）。`Machine.isRunningOrBooting`・`isRunningBootingOrRebooting`・`ComputerCase.settleStoppedMachine` がこの順で読む（#625・#626）
- `restoringValue` は `restoreHandle` より先に立たず、後に下りない。保存の判定は両方と `coldBootPending` を見る（`Machine.restoreTransient`。#589）
- CRASHED の台は、どの方針でも写さない（`Machine.captureCopyAttempt`。#698）。`Machine.isSettlingForSave` は CRASHED と `rebootNotified` のときに偽（待っても解けない。ADR 0635）
- `CaptureAttempt.Transient` は、カーネルロックの中の `SKIP_IF_TRANSIENT` の判定でだけ付ける。ほかの断りはすべて `Declined`（#1098）
- アンロードは書き込みの終わりを待たず、予約した世代を NBT に載せる（ADR 0084 の規則 4）。自動保存・停止・FULL でなくなったは、完了を受け取ってから `identity` を進める（規則 2・3・5）
- 戻す世代: G のファイルがあれば G。G は復元の順番が来たときのケースの今の世代で、NBT の世代と違うことがある（定義は[世代の表](#世代の表)）。なければ G より小さい世代のうちディスクにある最大のもの。それもなければ `NO_GENERATION`（規則 9。[世代の表](#世代の表)の V03〜V08）
- 前段の失敗は冷えた起動（`ColdBootCause`）、後段の失敗は CRASHED で知らせは出さない、取り消しは `CANCELLED` で `StateChanged` は出さない
- `setRemoved` ではディレクトリを消さない。消すのは `CaseBlock.playerWillDestroy`・`onBlockExploded` だけ

## 事象

| ID | 事象 | 入口 |
| --- | --- | --- |
| E01 | チャンクのアンロード | `ServerMachines.onChunkUnload` → `MachineResidences.unload` → `CaseBlockEntity.onChunkUnloaded` |
| E02 | チャンクが FULL でなくなった（#545） | `ServerMachines.onChunkTicketLevelUpdated` → `onServerTickPost` → `saveForDemotion` → `MachineResidences.demote` → `CaseBlockEntity.chunkDemoted` |
| E03 | チャンクが FULL に戻った | `ServerMachines.restorePromoted` → `MachineResidences.promote` |
| E04 | ケースの読み込み・設置 | `CaseBlockEntity.loadAdditional`（`ComputerCase.loadPoweredOn`、`MachineResidence.load`）→ `onLoad` → `MachineResidence.enter`（`claimIdentity` → `ComputerCase.beginRestore` → `MachineResidences.offerRestore`） |
| E05 | 待っていた claim の確定（#869） | `MachineResidences.processDeferredClaims` → `MachineResidence.onDeferredClaim` |
| E06 | サーバーの停止 | `ServerMachines.onServerStopping` → `MachineResidences.stop`（`flushMarks` → `saveForStop` → `ChunkUnloadDrain.drainAll`）→ `onServerStopped` |
| E07 | 停止の後に来る `ChunkEvent.Unload` | `MachineResidences.unload` の `isCaptured` の枝 |
| E08 | 自動保存 | `MachineResidences.autosaveTick` → `AutosaveRotation.tick` → `MachineResidences.writeIfReady` → `AutosaveCapture.writeOrNotReady` |
| E09 | 書き込みの完了 | `MachineResidences.processCompletions` → `MachineResidence.onSaveCompleted` |
| E10 | 電源ボタン | `CaseBlockEntity.pressPowerButton` → `ComputerCase.pressPowerButton`（`turnOn`・`turnOff`） |
| E11 | `reboot` の求め | `Machine.reboot`（ゲストの `kibi:power`。ADR 0306） |
| E12 | 再起動の通知と、起動ループの待ちの期限 | `Machine.maybePostRebootLocked`・`wakeDeferredReboot` → `MachineHost.onRebootRequested`（既定は `lastBootConfig` で `boot`） |
| E13 | init の終了・`poweroff` | `Machine.stop`（ゲスト）・`checkAllDoneLocked` → STOPPED の知らせ → `ComputerCase.onMachineStateChanged` |
| E14 | 起動の失敗 | `BootSequence` → `MachineHost.onBootFailed` → `ComputerCase.onMachineBootFailed` |
| E15 | カーネルの不整合 | `Machine.inconsistencyLocked` → CRASHED の知らせ → `ComputerCase.onMachineStateChanged` |
| E16 | プレイヤーがブロックを壊す・爆発 | `CaseBlock.playerWillDestroy`・`onBlockExploded` → `MachineResidence.deleteSaves` → `CaseBlockEntity.setRemoved` |
| E17 | そのほかの `setRemoved`（置き換え・ブロックを運ぶ MOD） | `CaseBlockEntity.setRemoved` |
| E18 | 部品・ディスクを抜く・挿す | `CaseBlockEntity.onPartsChanged` → `ComputerCase.partsChanged`（→ `Machine.disksChanged`） |
| E19 | 持ち主の変更（`owner.bin` の epoch） | `MachineSaveStore.claim`・`claimOrDefer`（`ClaimResult`）、書く前の確かめ（`WriteResult.reassigned`） |
| E20 | 持ち主の変更（プレイヤーの権限。ADR 0131） | `CaseBlockEntity.playerAccess` の setter（`Machine.updateFairnessKey`） |
| E21 | 復元の順番が来た | `RestoreQueue.tick` → `MachineResidence.startRestore`（用意は `ResidenceHost.prepareRestore`）→ `ComputerCase.startRestore` |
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
| S01×E01, S02×E01, S14×E01 | 外すものはない。`onChunkUnloaded` で OFF、索引・追跡から外す。S14 は NBT の `PoweredOn` が真のまま、次の読み込みで戻す。W があれば予約の世代を NBT に載せる（規則 4） | — | しない | `CaseBlockEntity.onChunkUnloaded`、`MachineResidence.leave`・`adoptPendingSave` |
| S03×E01 | claim の待ちを取り消す（`cancelDeferredClaim`）。OFF | — | しない（ID が未確定） | `CaseBlockEntity.onChunkUnloaded`、`MachineResidence.leave`（`cancelDeferredClaim`） |
| S04×E01 | 順番待ちから外し（`untrack` の中の `restoreQueue.remove`）、印を下ろして OFF。NBT は前の世代と `PoweredOn` 真のまま、次の読み込みで戻す | — | しない（マシンなし） | `CaseBlockEntity.onChunkUnloaded`（`leaveServer`）、`MachineResidences.untrack`、`ComputerCase.chunkUnloaded` |
| S05×E01, S06×E01, S07×E01 | 取り出さない（`isRestoring`）。外すと `close` → `stopLocked` が復元を取り消す（S05 は CANCELLED、S06 は配るときに CANCELLED、S07 は RESTORED の知らせが届いても今のマシンでないので何もしない）。NBT は前の世代のまま | — | しない | `MachineResidences.unload`、`Machine.stopLocked` |
| S08×E01 | Q を立てて待つ（`isSettlingForSave` が真。予算 `unloadWaitBudgetMillis`）。起動が終われば S09 の行。終わらなければ `KILL_TRANSIENT` で写し、理由 `BOOTING`（次は冷えた起動） | — | `KILL_TRANSIENT` → `Captured`（`BOOTING`） | `MachineResidences.unload`・`anySettling`、`Machine.captureCopyAttempt` |
| S09×E01 | Q を立て、TRANSIENT なら予算まで待ち、`KILL_TRANSIENT` で写す（TRANSIENT・UNSAVEABLE のプロセスは写しの中で殺し、`KILLED` 節に書く。ADR 0086）。予約の世代を NBT に載せて `isUnsaved`。外して OFF | —（真のまま） | `KILL_TRANSIENT` → `Captured` | `MachineResidences.unload`、`MachineResidence.captureAndSubmitAttempt`・`adoptPendingSave` |
| S10×E01 | `rebootRequested` だけなら待つ。`rebootNotified`（遅らせている間を含む）なら待たない。写しの理由は `REBOOT_PENDING`（次は冷えた起動） | — | `KILL_TRANSIENT` → `Captured`（`REBOOT_PENDING`） | 同上、`Machine.isSettlingForSave` |
| S11×E01 | 写す前に知らせを待たずにそろえる: 外して OFF（`quiet`。`setChanged` を呼ばずチャンクに `isUnsaved`） | 偽 | しない | `ResidenceHost.settleStoppedQuietly`、`ComputerCase.settleStoppedMachine` |
| S12×E01 | 同じくそろえる: 原因を出し（`MachineSlot.reportCrash`）、外して ERROR（CRASHED） | 偽 | しない（`Declined`） | 同上 |

待ち・取り出しの間に S11・S12 になった台は、取り出しの後にもう一度そろえる（`MachineResidences.capture` の終わり）。自動保存の Q は、アンロードが引き継ぐ（`AutosaveRotation.remove` → `close`）。

### E02 チャンクが FULL でなくなった

スレッド: M（`ServerTickEvent.Post`。1 tick に最低 1 チャンク、あとは時間のある間）。E01 と同じ手順を `adopt = false` で回し、その後に `chunkDemoted` で外す。ブロックエンティティは残るので、索引・追跡には残す。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E02, S02×E02, S14×E02 | 何もしない（マシンも順番待ちもない。S02 は `chunkDemoted` を呼ばないので、`poweredOn` 真の #808 の台も S02 のまま） | — | しない | `ServerMachines.saveForDemotion` |
| S03×E02 | `poweredOn` が真（`isRestorePending` 真）なら、`chunkDemoted` で印を下ろして OFF。claim の待ちは続くので S03 のまま。確定しても FULL でなければ順番待ちに入れず（`offerRestoreAfterClaim`。E05）、FULL に戻ったときに E03。`isRestorePending` 偽（電源オフ）の S03 は何もしない | — | しない | `CaseBlockEntity.chunkDemoted`、`MachineResidence.offerRestoreAfterClaim` |
| S04×E02 | 順番待ちから外して OFF（FULL でないチャンクにマシンを作らない）→ S14 | —（真のまま） | しない | `ServerMachines.saveForDemotion`、`CaseBlockEntity.chunkDemoted` |
| S05×E02〜S10×E02 | E01 と同じ（S05〜S07 は取り出さずに外して取り消す、S08〜S10 は写す）。外して OFF → S14。違いは、書いた世代を NBT に載せるのは**完了を受け取ってから**（E09。規則 5）で、チャンクの印は `markDemotedChunkUnsaved`（holder の `wasAccessibleSinceLastSave` も立て直す。#761） | —（真のまま） | E01 と同じ | `MachineResidences.demote`、`ChunkInternals.markDemotedChunkUnsaved`、`CaseBlockEntity.chunkDemoted` |
| S11×E02, S12×E02 | E01 と同じにそろえて電源を切る（`settleStoppedQuietly`）。続く `chunkDemoted` が OFF にするので、S12 も ERROR（CRASHED）の表示は残らず → S01（原因は先に出す） | 偽 | しない（`Declined`） | `ResidenceHost.settleStoppedQuietly`、`CaseBlockEntity.chunkDemoted` |

#132 の「チャンクの外での休止」とは別物（今はマシンを外す。空けておく行）。

### E03 チャンクが FULL に戻った

スレッド: M（`ServerTickEvent.Post` の先頭）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E03 | 何もしない（電源が切れている） | — | しない | `ComputerCase.beginRestore` |
| S02×E03 | `poweredOn` が真（#808 の UNAVAILABLE）なら S04。偽なら何もしない | — | しない | `MachineResidences.promote` |
| S14×E03 | 順番待ちに入れて `status` を RUNNING にする → S04（読み込み直したのと同じ。順番が来たら復元する。#545・#85） | — | しない | `MachineResidences.promote`、`ComputerCase.beginRestore`、`MachineResidences.offerRestore` |
| S03×E03 | 何もしない（確定のときに `offerRestoreAfterClaim` が入れる） | — | しない | `MachineResidences.promote`（`isClaimDeferred`） |
| S04×E03 | 何もしない（もう順番待ち） | — | しない | `ComputerCase.beginRestore` |
| `onLoad` の前のケース（全状態） | 何もしない。`onLoad`（E04）が入れる（#653） | — | しない | `MachineResidences.promote`（`MachineResidence.isEntered`） |
| S05×E03〜S12×E03 | 起きない（FULL でなくなったときに E02 がマシンを外している。下がって同じ tick に戻ったときは、E02 の側が FULL を見て何もしない。S01・S02 の電源オフは上の行どおり何もしない） | — | — | `ServerMachines.saveForDemotion` |

### E04 ケースの読み込み・設置

スレッド: M。読み込まれた直後のケースにはマシンがないので、元の状態は「アンロード済み」か「新しく置いた」だけ。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E04 | 新しく置いた・`PoweredOn` 偽のケース。claim（ID があれば）を通し、S01 のまま | NBT の値（偽） | しない | `CaseBlockEntity.onLoad`、`MachineResidence.enter`・`claimIdentity` |
| S04×E04（読み込みの結果） | `PoweredOn` 真で、claim がその場で決まった（`KEPT`・`TAKEN_OVER`・`NEW_ID_*`）。順番待ちに積む | NBT の値（真） | しない | `ComputerCase.loadPoweredOn`・`beginRestore`、`MachineResidences.offerRestore` |
| S03×E04（読み込みの結果） | claim が `owner.bin` の読みを待つ。`poweredOn` が真なら順番待ちの印（RUNNING の表示）だけ立て、列には積まない | NBT の値 | しない | `MachineResidence.resolveClaim`（`claimOrDefer`） |
| S05×E04〜S12×E04, S14×E04 | 起きない（読み込んだばかりのケースにマシンはない。S14 は E02 か、FULL でないチャンクでの claim の確定（S03×E05・S03×E19）でできる台で、どちらもブロックエンティティが残ったまま。動いている台が `/data merge` で ID を得たときの claim は E19） | — | — | — |

### E05 待っていた claim の確定

スレッド: M（tick の始め、`processCompletions` の後）。読みは W か先読みのスレッド。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S03×E05 | claim を当てる（`identity`・`lastClaim`）。`poweredOn` が真でチャンクが FULL なら S04。真で FULL でなければ S14（FULL に戻ったときに E03）。偽なら、そのときの `status` のまま S01（OFF）か S02（E18 で ERROR の `MISSING_PARTS`） | — | しない | `MachineResidence.onDeferredClaim`・`applyClaim`・`offerRestoreAfterClaim` |
| 待ちでなくなった・消えた・アンロード済みのケース | 索引から外して捨てる | — | しない | `MachineResidence.onDeferredClaim` |
| S01×E05, S02×E05, S04×E05〜S12×E05, S14×E05 | 起きない（claim を待っているのは S03 だけ） | — | — | — |

### E06 サーバーの停止

スレッド: M。`ServerStoppingEvent` は `saveAllChunks` の前。待ちは全台でまとめて最大 `stopQuiesceMillis`、書き込みは W で、`drainSaves` が列の空くのを最大 `writerFlushMillis` 待つ（規則 3）。取り出した台は `ServerStoppedEvent` まで Q のまま（取り出し済み）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E06, S02×E06, S14×E06 | 何もしない（S14 は NBT の `PoweredOn` 真のまま、次の起動で戻す）。claim の予約した印（`markUnsavedLater`）があれば先に流す（#762） | — | しない | `MachineResidences.flushMarks` |
| S03×E06 | 何もしない（取り出すと新しい ID を振って元の状態を失う。#869） | — | しない（`Declined`） | `MachineResidence.captureAndSubmitAttempt` |
| S04×E06 | 何もしない。NBT は前の世代と `PoweredOn` 真のまま、次の起動で戻す | — | しない | `MachineResidences.saveForStop` |
| S05×E06, S06×E06, S07×E06 | 取り出さない。NBT は前の世代を指したまま。`onServerStopped` の `MachineManager.shutdown` で閉じる（復元は取り消し） | — | しない | `MachineResidences.saveForStop` |
| S08×E06 | Q を立てて待ち、終わらなければ `BOOTING` で写す | — | `KILL_TRANSIENT` → `Captured` | `MachineResidences.saveForStop` |
| S09×E06 | Q を立てて待ち、`KILL_TRANSIENT` で写す。書き終わってから世代を進め、チャンクに印（FULL なら `setChanged`、FULL でなければ `isUnsaved`。#653） | — | `KILL_TRANSIENT` → `Captured` | `MachineResidences.saveForStop`・`drainSaves`、`ServerMachines.markChunkUnsaved` |
| S10×E06 | `REBOOT_PENDING` で写す（`rebootNotified` なら待たない） | — | `KILL_TRANSIENT` → `Captured` | 同上 |
| S11×E06, S12×E06 | 写す前と後にそろえる（`settleStoppedForStop`。FULL なら `setChanged`、FULL でなければ `quiet` と `markChunkUnsaved`） | 偽 | しない | `ResidenceHost.settleStoppedForStop` |

取り出しの後に `ChunkUnloadDrain.drainAll` がアンロードの列を流す（#540。流れたアンロードは E07）。印を流す・台を保存する・列を流すの 3 段は、前の段が例外を投げても次へ進む（`Error` は捕まえない）。列がない環境（チャンクの管理を差し替える MOD）では、流すものがないとして終える（#1288）。

### E07 停止の後に来る `ChunkEvent.Unload`

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S08×E07〜S10×E07（取り出し済み） | 取り出し直さない。NBT がまだ古い世代を指していれば `isUnsaved` を付ける | — | しない | `MachineResidences.unload`（`isCaptured`） |
| S01×E07〜S07×E07, S11×E07, S12×E07, S14×E07 | E01 と同じ（取り出し済みでない台。S11・S12 は E06 でそろえ済みなので外すだけ） | E01 と同じ | E01 と同じ | `MachineResidences.unload` |

### E08 自動保存

スレッド: M（周期は仮 6,000 tick。tick ごとの書き込みの予算 `autosaveWritesPerTick`）。取り出しは L、書き込みは W。周期に入れるのは、マシンがあって `isRestoring` でない台だけ。GameTest のサーバーでは切る。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E08〜S04×E08, S14×E08 | 周期に入れない（マシンなし） | — | しない | `MachineResidences.autosaveTick` |
| S05×E08, S06×E08, S07×E08 | 周期に入れない（`isRestoring`）。周期の途中でこの状態の台が来ても、取り出しは `Declined`（0 として外す） | — | `Declined` | `MachineResidences.autosaveTick`、`Machine.captureCopyAttempt` |
| S08×E08 | Q を立てても READY にならず、`autosaveQuiesceTicks` を過ぎて飛ばす（前の世代を残す。次の周期の先頭へ） | — | 写さない | `AutosaveRotation.tick` |
| S09×E08（READY） | 予算の中で `SKIP_IF_TRANSIENT` で写す。完了を受け取ってから世代を進め `setChanged`（E09） | — | `Captured` | `MachineResidences.writeIfReady`、`AutosaveCapture.writeOrNotReady` |
| S09×E08（取り出せると見た後の一瞬の TRANSIENT） | 取り出しが `Transient` → `NOT_READY`、`hitWindow` を立てて次の tick に取り直す。延ばすのは合計 `autosaveQuiesceTicks` まで、使い切ったら飛ばす（#1035・#1098） | — | `Transient` | `AutosaveCapture.writeOrNotReady`、`AutosaveRotation.tick` |
| S09×E08（TRANSIENT） | `autosaveQuiesceTicks` を過ぎても TRANSIENT のままなら飛ばす（前の世代を残す。次の周期の先頭へ） | — | 写さない | `AutosaveRotation.tick` |
| S09×E08（UNSAVEABLE。init 以外） | 待たずに `SKIP_IF_TRANSIENT` で写す。保存できないプロセスは写しの中でだけ落とし、`KILLED` 節に書く（元の台では動き続ける。ADR 0086）。落とすプロセスは差分の勘定に入れない。判定が READY でも中身を取れないと分かるプロセス（null でない externref・exnref を持ったまま待つ p1 など。`SnapshotCapableDriver.captureBlocker`）も同じ扱いで、init なら下の行（#1274） | — | `Captured` | `MachineResidences.writeIfReady`、`Machine.captureCopyAttempt` |
| S09×E08（UNSAVEABLE。init） | 写さず、前の世代を残す（0 として外す。#1274） | — | `Declined` | `Machine.captureCopyAttempt` |
| S09×E08（総量か空きの上限に当たっている） | 写さず、前の世代を残す（0 として外す。ほかの台は同じ周期で書く。[総量と空きの上限](#総量と空きの上限)） | — | `Declined` | `MachineResidence.captureAndSubmitAttempt`、`MachineSaveStore.refusalFor` |
| S10×E08 | TRANSIENT のまま飛ばす | — | 写さない | 同上 |
| S11×E08, S12×E08 | 知らせがケースに届いて外すまでは、周期に入りうる（`machine != null && !isRestoring`。知らせの配りは予算の半分で打ち切って持ち越すので、S11・S12 は複数 tick 続きうる）。S11 は TRANSIENT でなく、init が UNSAVEABLE でもなければ写しうる、S12 は `Declined`。知らせが届いたら、ケースが外して電源を切る（周期に入っていた台は、外した後は `quiesce` がマシンなしで `null` を返し、取り出せない） | 知らせが届いた tick に偽 | S11: 写しうる、S12: `Declined` | `MachineResidences.autosaveTick`、`ComputerCase.onMachineStateChanged` |

### E09 書き込みの完了

スレッド: M（tick の始めと `drainSaves`）。書き込みは W。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| 全状態 × E09（W あり） | 完了の ID が今の ID でなければ採らない。ID が違う（振り直し）なら世代を比べずに採る。同じ ID なら大きい世代だけ採る（ADR 0084 の「完了の扱い」）。採ったら `setChanged`、FULL でないチャンクなら `isUnsaved`。失敗なら NBT は前の世代のまま（warn。総量か空きの上限で断ったなら、台のコンソールに理由を出す）。最後の予約なら W を下ろす | — | — | `MachineResidences.processCompletions`、`MachineResidence.onSaveCompleted` |
| 壊したケース × E09 | 数えるだけ | — | — | `MachineResidences.processCompletions` |

### E10 電源ボタン

スレッド: M。電力の有無は今は常に「ある」（#128）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E10, S02×E10 | `turnOn`: 部品がそろっていればマシンを作り、前の走りの世代を全部消す仕事を W に入れ（X01。#1284）、結線してから `boot` → S08。足りなければ S02（`MISSING_PARTS`）。マシンを作れなければ S02（`UNAVAILABLE`）。起動するプレイヤーの言語を覚える（#661） | 作れたら真、部品不足なら偽 | — | `ComputerCase.turnOn`・`load`、`MachineSaveStore.beginNewRun`、`CaseWiring.connect` |
| S14×E10 | `status` が OFF なので S01 と同じ `turnOn`（復元はせず、新しく起動する → S08）。FULL でないチャンクのブロックは、ふつうはプレイヤーが触れない | 真のまま（部品不足なら偽） | — | `ComputerCase.turnOn` |
| S03×E10 | 効かない（ID のないまま動かさない。#869） | — | — | `CaseBlockEntity.pressPowerButton` |
| S04×E10 | `status` が RUNNING なので `turnOff`: 印を下ろして OFF。印が下りたので列からも外す（#1222 で D2 を解消） | 偽 | — | `ComputerCase.turnOff`、`CaseBlockEntity.pressPowerButton`（`leaveRestoreQueueIfDropped` → `MachineResidences.cancelRestore`） |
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
| S10×E12 | 全プロセスが止まったら `rebootNotified` を立て、遅らせなければ通知を積む。遅らせるなら `rebootDueTick` を置き、期限に `wakeDeferredReboot` が積む。配ると `onRebootRequested` → 前の走りの世代を全部消す仕事を W に入れる（X02。#1284）→ `boot(lastBootConfig)` → S08（戻した台の再起動・冷えた起動も、復元の求めの `BootConfig`） | — | — | `Machine.maybePostRebootLocked`・`wakeDeferredReboot`、`ComputerCase.host`（`onRebootRequested`）、`MachineSaveStore.beginNewRun` |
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
| S01×E16, S02×E16, S04×E16〜S12×E16, S14×E16 | 今の ID（`currentIdentity`。W があれば予約の ID）のディレクトリを消す。続く `setRemoved` で外して閉じる（S05〜S07 は復元を取り消す） | —（ブロックごと消える） | しない | `CaseBlock.playerWillDestroy`・`onBlockExploded`、`MachineResidence.deleteSaves`、`CaseBlockEntity.setRemoved` |
| S03×E16 | 待ちを「確定したら消す待ち」に変える（#1223。D3 は解消）。確定して自分の ID（`KEPT`・`TAKEN_OVER`）ならディレクトリを消す。新しい ID（古い写し・重複・読めない・時間切れ）なら消さない（掃除が拾う） | — | しない | `MachineResidence.deleteSaves`、`MachineSaveStore.deleteWhenClaimed` |

### E17 そのほかの `setRemoved`

スレッド: M。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| 全状態 × E17 | 取り出さずに外して閉じる（復元の途中なら取り消す）。ディレクトリは消さない（運んだ先が `TAKEN_OVER` で引き取る。残りは E26）。順番待ち・claim の待ちを外す | — | しない | `CaseBlockEntity.setRemoved`、`MachineResidence.leave`、`ComputerCase.removed` |

### E18 部品・ディスクを抜く・挿す

スレッド: M（`Machine.disksChanged` は L）。`status` が RUNNING のときだけ見る。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E18, S02×E18, S14×E18, S03×E18（`status` が RUNNING でない。電源オフ・E02 の後） | 何もしない（足りない部品の表示も変えない） | — | — | `ComputerCase.partsChanged` |
| S03×E18（電源あり。`status` RUNNING） | マシンがないので部品だけを見る。起動に要る部品が抜けたら `isRestorePending` を下ろし、`status` を ERROR（`MISSING_PARTS`）、`poweredOn` を偽にする。`isClaimDeferred` は立ったままなので **S03 のまま**（電源ボタンは claim が確定する E05 まで効かない）。E05 では `poweredOn` 偽なので順番待ちに入らず S02。S03 は列に積まれていないので、列から外す話（D2）は当たらない | 抜けたら偽 | — | `ComputerCase.partsChanged`、`CaseBlockEntity.pressPowerButton`（`isClaimDeferred`） |
| S04×E18 | マシンがないので部品だけを見る。起動に要る部品が抜けたら印を下ろして S02（`MISSING_PARTS`）にし、列からも外す（#1222 で D2 を解消）。部品がそろったままの変更では印も列もそのまま。ディスクは見ない（順番が来たときの用意で決まる） | 抜けたら偽 | — | `ComputerCase.partsChanged`、`CaseBlockEntity.onPartsChanged`（`leaveRestoreQueueIfDropped` → `MachineResidences.cancelRestore`） |
| S05×E18〜S07×E18 | 復元が頼るディスクが抜けたら止める → S02（`MISSING_PARTS`、`STORAGE` を含む）。そのほかは予約に記録して続ける（ADR 0056） | 止めたら偽 | — | `Machine.disksChanged` |
| S08×E18〜S10×E18 | 起動に要る部品・`/`・`/home` のディスク（起動の途中ならそれが頼るディスク）が抜けたら止めて S02（`MISSING_PARTS`）。そのほかのディスクは `/mnt` から外す・挿したら自動マウント。同じディスクの挿し直しでは止めない | 止めたら偽 | — | 同上、`ComputerCase.partsChanged` |
| S11×E18, S12×E18 | ケースがまだ外していなければ同じ判定（止めると表示は `MISSING_PARTS`） | 止めたら偽 | — | 同上 |

### E19 持ち主の変更（`owner.bin` の epoch）

ここでの「持ち主」は `owner.bin` の持ち主（位置）と epoch（ADR 0081 の「マシンの ID と持ち主」）。どの結果になるかは [ID の表](#id-の表)（C01〜C14）。スレッド: 判定は M、`owner.bin` の読み書きは W（規則 7a）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| 読み込み（E04・E05）× `KEPT`・`TAKEN_OVER` | その ID の世代から戻す（`TAKEN_OVER` は epoch + 1 の `owner.bin` を W に積む。待たない） | — | — | `MachineSaveStore.claim`・`claimOrDefer`（判定は `SaveRules.precheckClaim`・`decideClaim`） |
| 読み込み × `NEW_ID_*` | 新しい UUID。振った直後（世代 0）に順番が来たら冷えた起動（E21）。その後に書いた世代があれば戻す | — | — | `MachineResidence.startRestore`（`lastClaim.isNewId`） |
| S05×E19〜S12×E19（ID のない台に `/data merge` で ID を足した。マシンがある台） | その場で同期の claim（規則 7a の例外。復元の途中の台も同じ）。マシンは止めない | — | — | `MachineResidence.resolveClaim`（`computer.machine != null`） |
| S01×E19, S02×E19, S04×E19, S14×E19（ID のない台に `/data merge` で ID を足した。マシンがない台） | `claimOrDefer`。その場で決まれば `identity` を当てて、状態は変えない（S04 はすでに列にいる）。`owner.bin` の読みを待つなら `isClaimDeferred` を立て、列にいれば `MachineResidences.cancelRestore` で外す → S03 | — | — | `MachineResidence.load`・`claimIdentity`・`resolveClaim`（`claimOrDefer`） |
| S03×E19（`/data merge` で生の値が変わった） | `cancelDeferredClaim` で待ちを取り消してから出し直す。待ちが解けてその場で決まれば（`wasDeferred && !isClaimDeferred`）`offerRestoreAfterClaim`: `poweredOn` 真で FULL なら S04、FULL でなければ S14、`poweredOn` 偽なら S01・S02。また待ちになれば S03 のまま | — | — | `MachineResidence.claimIdentity`・`cancelDeferredClaim`・`offerRestoreAfterClaim` |
| `identity` のある台 × `/data merge` | 確定した ID は変えない（debug でログ）。次の `saveAdditional` が上書き | — | — | `MachineResidence.load` |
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
| S04×E21（保存元あり） | マシンを作り、今の基準を忘れ（消す世代かもしれないため。#1284）、`Machine.restore` → S05 | 真 | — | `MachineResidence.startRestore`、`ComputerCase.startRestore`、`MachineSaveStore.prepareRestore`、`Machine.restore` |
| S04×E21（保存元なし: ID がない・新しい ID の世代 0、または `restore` が断った） | マシンの復元の経路は通さず（`quiesce` を取らない）、`onReady` で結線 → `boot` → `finished`（COLD_BOOT。理由は `NO_IDENTITY`・`NEW_ID`、`restore` が断ったときは `RESTORE_FAILED`）→ S08。順は E24 にそろえ、`startRestore` の中から同期で知らせる。どれかが投げても後の手順は走らせる（#677。#1221 で D1 を解消） | 真 | — | `MachineResidence.startRestore`（理由は `ColdBootCause.forColdStart`）、`ComputerCase.startRestore` |
| S04×E21（部品が足りない） | S02（`MISSING_PARTS`） | 偽 | — | `ComputerCase.load` |
| S04×E21（用意・マシンを作る処理が投げた） | 印を下ろして S02（`UNAVAILABLE`）。積み直さない（#785・#808） | —（真のまま） | — | `ComputerCase.abandonRestore`・`load`、`RestoreQueue.tick` |
| 順番待ちでない台（S14 を含む）× E21 | 何もしない（印を下ろす経路は列からも外す（#1222）ので、ふつうは来ない。守りとして残す） | — | — | `MachineResidence.startRestore`（`isRestorePending`） |

### E22 復元の前段の成否

スレッド: B（外）。モジュールの読み込みと、G より大きい世代を消す仕事（W。#1284）は、起動用のスレッドを持たずに待つ（#577）。大きい世代がない普通の台では、消す仕事を入れない。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S05×E22（成功） | 後段へ（E23） | — | — | `MachineRestore.run` |
| S05×E22（失敗） | 作ったものを返し、`restoringValue` を下ろして `coldBootPending` を立て、COLD_BOOT（理由つき）を積む → S06。世代を全部捨てると決めたか（X10・V10）も覚える（`coldBootDiscardsSaves`） | — | — | `Machine.restoreFellBack` |
| S05×E22（取り消し: `stop`・`close`） | 作ったものを返す。CANCELLED を積む（`StateChanged` は出さない）。台は外された後 | — | — | `Machine.stopLocked` |
| S06×E22（配る前の取り消し） | 配るときに CANCELLED に替える（#576） | — | — | `Machine.postRestoreFinishedLocked` |

前段の失敗の理由（`ColdBootCause`。コードの順。E21 の場面の 2 つを含めて 14 種。規則の列は[冷えた起動の理由の表](#冷えた起動の理由の表)のマスで、前の世代を消すかはそちら）: <!-- check: cold-boot-causes=14 -->

| 理由 | 場面 | 出す場所 | 規則 |
| --- | --- | --- | --- |
| `NO_IDENTITY` | 電源は入っていたが ID がない（ID を確かめる置き場がないときも） | E21（`ColdBootCause.forColdStart`。#1221） | X03 |
| `NEW_ID` | claim が新しい ID を振った直後 | E21（同上） | X04 |
| `NO_GENERATION` | 戻せる世代がない（規則 9）。世代を列挙できない | `MachineRestore` | X05・X06 |
| `MOD_VERSION` | MOD の版が違う（ADR 0088。要約のログ） | `MachineRestore` | X07 |
| `KILLED_SECTION` | `KILLED` 節の理由が 0 以外（`BOOTING`・`REBOOT_PENDING`・`INIT_KILLED`） | `MachineRestore` | X08〜X10 |
| `UNREADABLE` | 読めない・G 以下の世代が全部壊れている（差分の基準がないのを含む）・版が違う | `MachineRestore` | X11〜X13 |
| `MODULE_MISSING` | モジュールが置き場にない | `MachineRestore` | X14・X15 |
| `MODULE_MISMATCH` | モジュールのハッシュ・変換器の版が合わない・読み込めない（時間切れは 2 回やり直し、使い切ったとき。#1214） | `MachineRestore` | X16・X17 |
| `UNSUPPORTED_PROCESS` | 戻せないプロセス（p1 でない層・入口と状態の組・BLOCKING のドライバー。p2 は #269） | `MachineRestore` | X18 |
| `NO_LIVE_INIT` | init が終わっている・表にない | `MachineRestore` | X19 |
| `MOUNT` | 根・`/home`・イメージが開けない、`/tmp` の節がない | `MachineRestore` | X20・X21 |
| `NO_MEMORY` | RAM の勘定が断った | `MachineRestore` | X22・X23 |
| `RESTORE_FAILED` | そのほか（インスタンスを作り直せない・内部の例外・読み込みが混み続けた・大きい世代を消せない）。E21 で `restore` が断ったとき（スケジューラが閉じたなど）も | `MachineRestore`、E21（`ComputerCase.startRestore`。#1221） | X24・X25（今は X15 の IO 失敗も） |
| `OVER_LIMIT` | 設定・部品で上限（プロセスの数・RAM）を下げた後で、保存データが収まらない（#719。要約のログ） | `MachineRestore` | X26 |

### E23 復元の後段の成否

スレッド: B（L）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S05×E23（成功） | 表に入れ、RUNNING、`restored` イベント（ADR 0087）、RESTORED を積み、写しの TTY に残っていた出力があればその後に配る → S07 | — | — | `Machine.completeRestore`・`installRestoredLocked` |
| S05×E23（失敗） | CRASHED にし、知らせは送らない。作ったものは B が外で `discard`。半端な表は巻き戻さない（#671・#696）→ S12 | 知らせが届いたときに偽 | 以後は `Declined` | `Machine.completeRestore`・`endUnadoptedRestoredProcessesLocked` |
| S05×E23（取り消し済み） | 表に入れない（`false`） | — | — | `Machine.completeRestore` |

### E24 復元の終わりの知らせ

スレッド: M（通知の列）。知らせは `close` の後も配られるので、受け手は今のマシンかを確かめる。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S07×E24（RESTORED、今のマシン） | `onReady` で結線（画面の大きさがコンソールに入る）→ 実行していないデバイスの呼び出しを回し直す → `finished` → `restoreHandle` を閉じて S09。表にない挿さったディスクを自動マウント | — | — | `ComputerCase.startRestore`（`RestoreListener`）、`Machine.redispatchRestoredDeviceCalls`・`postRestoreFinishedLocked` |
| S06×E24（COLD_BOOT、今のマシン） | `onReady` で結線 → 世代を全部捨てると決めていれば（X10・V10）、消す仕事を W に入れる（#1284）→ `coldBootAfterRestore`（`INIT_KILLED` ならコンソールに知らせ。ADR 0086）→ S08 | — | — | `ComputerCase.startRestore`、`MachineSaveStore.beginNewRun`、`Machine.coldBootAfterRestore` |
| `onReady` が投げた | 後の手順（回し直し・冷えた起動・`finished`）は必ず走らせ、例外は `Machine` が受け手の失敗としてログに出す（#677） | — | — | `ComputerCase.RestoreSteps` |
| 今のマシンでない・CANCELLED | 何もしない（`finished` だけ） | — | — | `ComputerCase.startRestore` |

### E25 異常終了の後の起動（書きかけの世代）

スレッド: 読み込みは E04・E21 と同じ。置き場の判定は B（前段）と W。何が残っていればどう戻すかは [ID の表](#id-の表)と[世代の表](#世代の表)。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S04×E25（NBT の世代のファイルがある） | ふつうの復元（E21）。V03・V04。中身が壊れていれば V09・V10 | — | — | `MachineRestore`（選ぶのは `SaveRules.planRestore`） |
| S04×E25（NBT の世代のファイルがない。アンロードで予約を載せた後に落ちたなど） | それより小さい世代のうちディスクにある最大のものから戻す（warn）。なければ `NO_GENERATION` で冷えた起動。V05〜V08 | — | — | 同上（規則 9） |
| S04×E25（`owner.bin` を書く前に落ちた） | 次の読み込みで同じ claim の判定に戻る | — | — | `MachineSaveStore.claim`（判定は `SaveRules.decideClaim`） |
| 全状態 × E25（残った `*.tmp`） | このサーバーで初めて書くディレクトリで、書く前に消す（W で） | — | — | `MachineSaveStore.prepareDirectory`（→ `StoreFiles.deleteStaleTemps`）（規則 8） |
| S01×E25・S04×E25・S14×E25（`PoweredOn` が古い） | 電源を切った後のチャンクの NBT がディスクに行く前に落ちると、前の値（真）と前の世代に戻る（許す。範囲は[電源を切った記録が届く前の後戻り](#電源を切った記録が届く前の後戻り)） | 前の値 | — | `CaseBlockEntity.loadAdditional` |
| 全状態 × E25（ディスクの中身） | ディスクはその場で書いたもの、プロセスは世代に戻る（上の「原則」） | — | — | — |

### E26 掃除（ADR 0564）

スレッド: 判定は M（サーバーの起動から仮 600 tick 後に 1 回と、OP のコマンド）、調べと削除は W。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S01×E26〜S12×E26, S14×E26 | 読み込まれたケースの ID は「このサーバーで見た ID」（S03 は claim の待ちの表で見る）なので候補にならない。状態は変えない | — | — | `SaveCleanup.judge`（`seenThisSession`） |
| 読み込まれていない台 | `owner.bin` の座標に、同じ ID の `MachineId` のタグがなければ（ブロックエンティティの種類は見ない。#1287）、猶予（仮 7 日）と安全の上限の後に消す | — | — | `SaveCleanup.judge`、`MachineSaveStore.deleteUnreferenced` |

### E27 デバイスのつなぎ替え

スレッド: M（tick の終わり）。

| マス | 次・動作 | PoweredOn | 写す | 実装の場所 |
| --- | --- | --- | --- | --- |
| S08×E27, S09×E27, S10×E27 | 隣と中継の候補を引き直してつなぐ（`isRunningBootingOrRebooting`。#626） | — | — | `CaseWiring.rewire`・`wantsRewire` |
| S05×E27, S06×E27, S07×E27 | 見送る（結線はまだマシンにつないでいない）。知らせの `onReady` で `CaseWiring.attach` がつなぐ（E24） | — | — | `CaseWiring.wantsRewire`、`ComputerCase.startRestore` |
| S11×E27, S12×E27 | 見送る（止まっている。外したら結線も外す） | — | — | `CaseWiring.wantsRewire` |
| S01×E27〜S04×E27, S14×E27 | 見送る（マシンがない） | — | — | `CaseWiring.rewire` |

## 保存の規則

ディスクに何が残っていれば、どう戻すか（#1282）。上の状態表は「状態 × 事象」、ここは「残っているもの → ID・世代・消すもの」で、同じことを二重に書かない（E19・E22・E25 からここを引く）。

- 表は 3 つに分ける。claim は世代ファイルを見ず、世代の選択は `owner.bin` を見ないので、ID と世代は独立に決まる。冷えた起動の理由は、前の世代を消すかどうかだけを決める。
- マスの ID は `C`（ID）・`V`（世代）・`X`（冷えた起動の理由）で、**振り直さない**。足すときは末尾に足し、消すときは欠番にする。
- 各マスに**規則**と、**今のコードとの差**（直す Issue）を並べて書く。差が「なし」でないマスは、まだ規則どおりに動かない。落ちる位置を全部試すテスト（`SaveCrashEnumerationTest`。#1283）は、規則を期待値に、差を既知の差に使う。
- `C`・`V` を足したら `SaveRulesTest` に足す（足し忘れるとこのテストが落ちる）。

根拠は [foundation-review.md](foundation-review.md) の原則 17: 状態を捨てるのは、中身が戻せないと確かめたときと、人が電源を切ったときだけ。戻すのは、NBT の世代以下で読める最大のもの。下の表は、この「NBT の世代」を G（[世代の表](#世代の表)）として当てる。読み込んだ直後はふつう同じ値で、FULL でなくなって戻った台などでは、G は NBT にまだ載っていない予約の世代になる。

**最新のファイルを勝たせる案は採らない**（G070）。プロセスがワールドより新しくなる向きのずれが増え、写したケースが本物の状態を取る害も増える。挙げられた害は #1284・#1316 で直る。残るのは、異常終了のとき最大 1 周期ぶん新しく戻れたはずの分だけ。

### ID の表

NBT の ID・世代・epoch と、索引（読み込み済みの台）、`owner.bin` から、ID と epoch を決める。上から順に当てはめる。**どのマスも、元の ID のディレクトリは消さない。** 「新しい ID の分」は、新しい ID の `owner.bin` を次の世代の前に書くこと。

| ID | 条件 | 結果と ID・epoch | `owner.bin` | 今のコードとの差 | 実装の場所 |
| --- | --- | --- | --- | --- | --- |
| C01 | NBT に ID がない | claim しない。ID なし | 書かない | なし | `MachineResidence.claimIdentity` |
| C02 | ID・世代・epoch のどれかが不正 | `NEW_ID_INVALID` | 新しい ID の分 | なし | `SaveRules.precheckClaim` |
| C03 | 同じ ID の別の台が読み込み済み | `NEW_ID_DUPLICATE_LOADED` | 新しい ID の分 | ID の扱いは同じ。写した台の電源を切るのは #1315 | `SaveRules.precheckClaim` |
| C04 | 記録がない | `KEPT`、epoch は NBT の値 | 次の世代の前に書く | なし | `SaveRules.decideClaim` |
| C05 | 記録があるか確かめられない | 読み直し、だめなら C04 と同じ | 次の世代の前に書く | 今は読み直さずに「ない」になる（`Files.exists` が偽。判定に届くときは C04 と見分けがつかない）。#1312 | `OwnerRecord.read` |
| C06 | 自分、NBT の epoch = 記録 | `KEPT`、記録の epoch | 前の書き込みの仕事か失敗が残っていれば書き直す | 今は NBT の世代をそのまま返す。規則は下の「予約の世代」。#1315 | `SaveRules.decideClaim` |
| C07 | 自分、NBT の epoch < 記録 | C06 と同じ（記録の epoch に直す） | C06 と同じ | なし | `SaveRules.decideClaim` |
| C08 | 自分、NBT の epoch > 記録 | C06 と同じ（記録の epoch に直す） | C06 と同じ | なし | `SaveRules.decideClaim` |
| C09 | 他人、NBT の epoch が記録以上 | `TAKEN_OVER`、記録の epoch + 1 | すぐ列に積む | 今は NBT の世代をそのまま返す。規則は下の「予約の世代」。#1315 | `SaveRules.decideClaim` |
| C10 | C09 で、記録の epoch が上限 | `NEW_ID_INVALID` | 新しい ID の分 | なし | `SaveRules.decideClaim` |
| C11 | 他人、NBT の epoch < 記録 | `NEW_ID_STALE` | 新しい ID の分 | C03 と同じ（#1315） | `SaveRules.decideClaim` |
| C12 | 記録が壊れている・知らない版 | NBT の ID を保つ | 次の世代の前に書き直す | 今は `NEW_ID_UNREADABLE`。#1312 | `SaveRules.decideClaim` |
| C13 | 記録の読みが IO で失敗 | 読み直し、だめなら C12 と同じ | C12 と同じ | 今は `NEW_ID_UNREADABLE`。#1312 | `SaveRules.decideClaim` |
| C14 | 時間内に読めない（列の待ち切れ・待ちの上限） | C13 と同じ | C12 と同じ | 今は `NEW_ID_UNREADABLE`。#1312 | `MachineSaveStore.lookupOwner`・`timedOut` |

**予約の世代**（C06・C09。#1315）: 同じサーバーの中で、NBT の epoch が記録と同じで、予約した最大の世代が NBT の世代より大きければ、claim はその世代を返す（外して同じ位置に戻した台が C06、別の位置に戻した台が C09）。

- C07・C08 と、NBT の epoch が記録より大きい C09 は、epoch が記録と違うので当たらない。
- 掃除の印（`marks`）は NBT の世代のまま変えない。ディスクのチャンクが指す世代を、掃除で消さないため。

### 世代の表

電源と世代ファイルから、戻す世代と消すものを決める。書き込みの仕事が残っていれば、先に終わりを待つ（E21）。

**G は、復元の順番が来たとき（E21）の、ケースの今の世代**（`MachineResidence.currentIdentity` の世代。`RestoreSource.generation` に渡る値）。claim が返した世代（ID を持たずに動き出した台は、最初の取り出しで置き場が振った世代）から始まり、書き込みの完了（E09）・アンロードの予約の採用・新しい予約で進む。

- 読み込んだ直後（E04・E05。異常終了の後の読み込みも同じ）: claim が返した世代に等しい。ふつうは NBT の世代で、#1315 の後は C06・C09 で予約の世代に進むことがある。
- FULL でなくなって戻った台（E02 → S14 → E03 → E21）: claim は呼び直さない。最後の予約の世代が G になる（完了を受け取る前でも同じ。ADR 0084 の規則 5、#575）。書けずに失敗の完了を受け取った後は、前に書けた世代に戻る。

V03〜V08 は、列挙の結果だけで決まる「選び方」。V09〜V12 は、その後の列挙・読みの失敗と中身で決まる。

| ID | 条件 | 戻す世代 | 消すもの | 今のコードとの差 | 実装の場所 |
| --- | --- | --- | --- | --- | --- |
| V01 | 電源が切れている | 戻さない | なし。次に電源ボタンで始めるときは X01。切った記録が NBT に載る前に落ちたときは、V03 以降を通る（[電源を切った記録が届く前の後戻り](#電源を切った記録が届く前の後戻り)） | X01 と同じ | `ComputerCase.beginRestore` |
| V02 | 電源が入っていて、ID がない（X03）。または、今のサーバーで claim が新しい ID を振り、G が 0（X04） | 冷えた起動（X03・X04） | なし | なし。新しい ID でも、保存や予約の後に FULL に戻った台は G が 1 以上なので V03 以降を通る。サーバーの再起動の後に世代 0 のまま読み込んだ台は `KEPT` なので V07・V08 | `ColdBootCause.forColdStart` |
| V03 | G があり、より大きい世代はない | G | なし | なし | `SaveRules.planRestore` |
| V04 | G と、より大きい世代がある | G | 大きい世代を、動き出す前に全部 | なし | `SaveRules.planRestore`、`MachineRestore.begin`、`MachineSaveStore.discardNewer` |
| V05 | G がなく、小さい世代がある。同じサーバーの中でも、FULL でなくなったときの予約が書けず、失敗の完了を受け取る前に順番が来たときは、ここを通る | G より小さい最大の世代 | なし | なし | `SaveRules.planRestore` |
| V06 | V05 で、大きい世代もある | V05 と同じ | 大きい世代を、動き出す前に全部 | なし | V04 と同じ |
| V07 | G も、それより小さい世代もなく、大きい世代だけがある（G が 0 の `KEPT`・`TAKEN_OVER` も含む） | 冷えた起動（X05） | 大きい世代を、動き出す前に全部 | なし | V04 と同じ |
| V08 | 世代が 1 つもない（G が 0 の `KEPT`・`TAKEN_OVER` も含む） | 冷えた起動（X05） | なし | なし | `SaveRules.planRestore` |
| V09 | 選んだ世代が壊れているか、差分の基準がない・合わない。前に読める世代がある | 1 つずつ前へ進み、読めて基準もそろう最大の世代 | 選んだ世代より大きいもの（壊れたものを含む） | なし | `MachineRestore.advancing`・`prepare`、`MachineSaveStore.discardNewer` |
| V10 | V09 で、読める世代がない | 冷えた起動（X11） | 全部。候補がどれも**中身の理由で**戻せないと確かめたときだけ | 全部消す仕事が IO で失敗すると残る（下の「全部消す仕事が失敗したとき」）。#1312 | `MachineRestore.step`、`MachineSaveStore.beginNewRun` |
| V11 | 列挙・読み・大きい世代を消す仕事のどれかが IO で失敗 | 決めずに、間隔を空けてやり直す | G 以下の世代は消さない | 今はやり直さずに冷えた起動にする: 列挙なら X06、読みなら X12、消す仕事なら X27。#1312 | `MachineSaveStore.listGenerations`・`discardNewer`、`MachineRestore.read` |
| V12 | 選んだ世代は読めるが、ほかの理由で戻せない | 下の理由の表のとおり。前の世代へは進まない | 理由の表のとおり | 理由の表のとおり | `MachineRestore` |

**G より大きい世代を先に消す**（V04・V06・V07）:

- G より大きい世代は、[捨てた時間線](#捨てた時間線)のもの。列挙が成功したら、世代を読む前・動き出す前に、書き込みの列の仕事で消し終える。この後にどの理由で冷えた起動になっても同じ。
- 引き取り（C09）の `owner.bin` を書く仕事が先に並んでいるので、消すのはその後になる。その ID が「使えない」（ADR 0084 の規則 7b）なら消さない。
- 今の走りの予約の世代は消す対象に入らない。#1315 の予約の世代は、C06・C09 で claim が先に G を進める。FULL に戻った台の予約の世代は、それ自体が G。
- 進めた G のファイルがあれば V03、書けていなければ V05（小さい世代もなければ V08）になる。#1315 が入るまでは、C06・C09 は NBT の世代を返すので、同じサーバーの中で書けていた、それより大きい世代は消える（戻る先は #1284 の前と同じ）。
- 復元が取り消されていたら（電源を切ったなど）、仕事は何も消さない。後から始まった新しい走りの世代を消さないため。見るのは仕事が走り始めるとき（`MachineSaveStore.discardNewer`）。

**V07 で消す理由。** 新しい台の NBT が世代 0 のまま、自動保存が 1.bin を書き、チャンクの保存の前に落ちたとする。次の起動は `KEPT`・世代 0 で、V07 の冷えた起動になる。ここで 1.bin を残して次の番号を 2 にしても、アンロードが予約の世代 2 を NBT に載せ、書く前に落ちるか書けなければ、V05 で 1.bin（前の走り）に戻る。番号を上から振るだけではこの道は閉じず、消せば閉じる。1.bin は NBT が一度も指していないので、残しても戻す先にならない。

**壊れているときの順**（V09・V10）: 先に前の世代へ進み、候補のどれも中身の理由で戻せないと確かめたときだけ全部消す。1 つでも IO で読めなければ、消さずにやり直す（V11）。前へ進むのは壊れているときだけで、版違いや上限超えでは進まない（V12）。

「壊れている」のは、途中で切れた・magic・節の中身・pid 表・`KILLED` 節がないか読めない・差分の基準が列挙にないか合わないとき（`isBrokenSnapshot` と `MachineRestore.broken`）。版を知らない（X13）・上限超え（X26）・そのほかの I/O の失敗（X12）は、壊れているとは言えないので、消さない側に置く。`KILLED` 節の版や理由の値を知らないときも X13。

**全部消す順**: 番号の小さい順に消し、1 つ失敗したら止める（`MachineSaveStore.beginNewRun`）。途中で落ちても、残るのは新しい側だけなので、もっと古い、とうに捨てた世代には戻らない。ブロックを壊したときのディレクトリの削除は逆に大きい順で、差分より先に基準を消さない。

**全部消す仕事が失敗したとき**（X01・X02・X10・V10）: 削除か列挙が IO で失敗した、または書き込みの列が閉じていて走らなかったときは、WARNING を出すだけで、新しい走りはそのまま動き出す。前の走りの世代が残るので、新しい走りの世代を指す NBT がディスクに届く前に落ちると、前の走りに戻る。消す仕事が終わった後でも起きるので、「新しい起動の直後の窓」には当たらず、許さない。#1312 で、消し終えるまでやり直す（列挙のテストの既知の差）。

掃除（印が進んだときの間引き。ADR 0084 の規則 10）が残す世代も、V03〜V08 と同じ選び方（`SaveRules.generationToRestore`）で選ぶ。

### モジュールを書く時機・消す時機

実行しただけのファイルはディスクに書かない（#1285）。どれも W の仕事で、参照の数え方は `SaveLedger`。

- **書く**: 世代のファイルを書く直前に、写しに残ったプロセスのモジュール（`KernelStateCopy` が、元のバイト列ごと渡す）を置く。写しの中で殺したものと、冷えた起動の写しの分は書かない。順は**モジュール → 世代**。1 つでも置けなければ、その世代は書かない。
- **消す**: このサーバーで新しく置いたものだけを、指す世代が 1 つもなくなったときに消す。順は**世代 → モジュール**で、世代のファイルが消えたと確かめた分だけ数を引く。世代を書けなかったときは、そのために新しく置いたものをその場で片付ける。消せなければ残す。
- **ここで消さないもの**: 置き場を開いたときにあったもの（書き直しても同じ）。まだ読んでいない台の世代が指しているかもしれないので、掃除（ADR 0564）だけが消す。落ちて残ったものも、次の起動の掃除が消す。
- 参照の数はメモリだけに持ち、保存しない。前のサーバーが残した世代は、その台で初めて書くときに読む（起動のときに全部は読まない）。
- **1 台の量の上限**は、保存のときでなく、`exec`・`spawn` のときに断る（[resources.md](resources.md) の「実行ファイルのバイト列と、読み込んだプログラムの枠」）。動き出したものは必ず保存する。

### 総量と空きの上限

サーバーのディスクを守る上限が 2 つある（#1285）。当たった世代は書かず、**前の世代をそのまま残す**。ID の振り直しも冷えた起動もしない（原則 17）。値はどれも仮（確定は #251）。

| 上限 | 断るもの | 値 | 戻る条件 |
| --- | --- | --- | --- |
| 持ち主ごとの総量（`SaveRefusal.OWNER_LIMIT`） | その持ち主の台の、新しい世代 | `save.maxSavedMiBPerOwner` = 2,048 MiB（0 は上限なし） | 持ち主の量が減る。電源の入れ直し（前の世代を全部消す）か、台を壊す |
| ディスクの空き（`SaveRefusal.LOW_DISK`） | 全台の新しい世代と、ゲストのディスクの伸び（`NOSPC`） | 2 GiB か、ディスク全体の 5% の大きい方 | 空きが、下限より 1/8 多く戻る |

- **数え方**: 持ち主は公平の組（プレイヤー。`owner.bin` の位置とは別）で、持ち主なしの台はまとめて 1 組。世代のファイルの大きさと、指すモジュールの大きさを足す。モジュールは持ち主の中で 1 回だけ、全量を数え、ほかの持ち主と共有していても按分しない。同梱の WASM は 0。
- **判定は、書く前の量だけで決める**（符号化の前に決めるため）。はみ出すのは 1 世代の分まで。
- **数えない分がある**: このサーバーでまだ書いていない台の量は入らない（誰の台かは保存データにないため）。サーバー全体を守るのは、空きの下限の側。
- **空きを測る**のは、前に測ってから 5 秒か 64 MiB を過ぎたときに、書こうとした 1 本のスレッドだけ（`DiskSpaceGuard`）。バイト数に入れるのは、断らずに足す分だけ。足りない間は何も足させないので、5 秒ごとにだけ測る。M では測らない。測れなければ断らない。
- **ゲストのディスク**で断るのは伸びだけ。上書き・縮小・名前の変更・削除は通す（空きを作る操作を塞がない）。
- **判定の場所**: 自動保存は、写す前に分かれば写さない（`Declined`）。アンロードと停止は最後の機会なので必ず写し、W が、`owner.bin` を書いた後・符号化の前に決める。
- **知らせ**: 台のコンソールに、断られ始めたときに 1 回（離れると前の世代へ戻りうる）。サーバーのログは、持ち主・ディスクごとに、始まりと終わりだけ。空きが足りない・戻ったことは、いる OP にチャットでも知らせる。

### 冷えた起動の理由の表

E22 の理由を、答えが分かれる所で枝に割る。「前の世代」は G 以下の世代のこと。G より大きい世代は、理由に関係なく V04・V06・V07 で先に消える（列挙できなかった X06 を除く）。

「消す」のは、書き込みの列に入れる 1 つの仕事（`MachineSaveStore.beginNewRun`。#1284）で、`owner.bin` と番号の続きは残す。「消さない」の世代も、NBT が新しい走りを指した後は、印が進んだときの間引き（ADR 0084 の規則 10・11）が消す。

| ID | 理由と枝 | 前の世代を消すか（規則） | 直す Issue | 実装の場所 |
| --- | --- | --- | --- | --- |
| X01 | 電源ボタンで新しい走りを始める（`ColdBootCause` ではない） | 消す（電源を切った時点でなく、新しい走りの始まりで） | #1312（消す仕事の失敗） | `ComputerCase.turnOn` |
| X02 | ゲストの再起動（`ColdBootCause` ではない） | 消す（再起動を求めた時点でなく、新しい走りの始まりで） | #1312（消す仕事の失敗） | `ComputerCase.host`（`onRebootRequested`） |
| X03 | `NO_IDENTITY` | 消すものがない | — | `ColdBootCause.forColdStart` |
| X04 | `NEW_ID` | 元の ID の分は消さない | — | `ColdBootCause.forColdStart` |
| X05 | `NO_GENERATION`: 列挙は成功し、G 以下にない | 大きい世代があれば消す（V07）。なければ消すものがない（V08） | — | `MachineRestore.begin`・`tryCandidate` |
| X06 | `NO_GENERATION`: 列挙の IO 失敗 | 消さない（何が残っているか分からない）。やり直す | #1312 | `MachineRestore.begin` |
| X07 | `MOD_VERSION` | 消さない | #1320 | `MachineRestore.checkModVersion` |
| X08 | `KILLED_SECTION`: `BOOTING` | 消さない | — | `MachineRestore.tryCandidate` |
| X09 | `KILLED_SECTION`: `INIT_KILLED` | 消さない | — | `MachineRestore.tryCandidate` |
| X10 | `KILLED_SECTION`: `REBOOT_PENDING` | 消す（ゲストの再起動の途中） | #1312（消す仕事の失敗） | `MachineRestore.step` |
| X11 | `UNREADABLE`: 中身が壊れている（途中で切れた・節や pid 表が不正・基準がない・`KILLED` 節が読めない） | 前へ進み、V10 と確かめたら消す | — | `MachineRestore.tryCandidate`・`prepare`・`validate` |
| X12 | `UNREADABLE`: IO 失敗 | 消さない。やり直す | #1312 | `MachineRestore.peekModVersion`・`read` |
| X13 | `UNREADABLE`: 外枠・節の版が違う、`KILLED` 節の版か理由の値を知らない | 消さない | #1320 | `MachineRestore.peekModVersion`・`read`・`prepare` |
| X14 | `MODULE_MISSING`: ファイルがない・中身のハッシュが違う | 消さない | — | `MachineRestore.startLoad` |
| X15 | `MODULE_MISSING`: 確かめられない（読みの IO 失敗は、今は `RESTORE_FAILED`） | 消さない。やり直す | #1312 | `MachineRestore.startLoad` |
| X16 | `MODULE_MISMATCH`: ハッシュ・変換器の版が違う、読み込めない | 消さない | — | `MachineRestore.startLoad`・`loaded`・`prepare` |
| X17 | `MODULE_MISMATCH`: 時間切れを使い切った | 消さない。回数に上限を付けてやり直す | #1312 | `MachineRestore.loaded` |
| X18 | `UNSUPPORTED_PROCESS` | 消さない | — | `MachineRestore.validate`・`prepare` |
| X19 | `NO_LIVE_INIT` | 消さない | — | `MachineRestore.validate` |
| X20 | `MOUNT`: ディスクが開けない | 消さない。やり直す | #1312 | `MachineRestore.openMounts` |
| X21 | `MOUNT`: 知らないマウント・起動部品がない・`/tmp` の節がない | 消さない | — | `MachineRestore.openMounts` |
| X22 | `NO_MEMORY`: サーバー全体の RAM 不足 | 消さない。やり直す | #1312 | `MachineRestore.openMounts`・`restoreInstanceFailureCause` |
| X23 | `NO_MEMORY`: 総枠か自分の上限を超える | 消さない | — | `MachineRestore.openMounts`・`restoreInstanceFailureCause` |
| X24 | `RESTORE_FAILED`: 読み込みの混雑 | 消さない。やり直す（60 秒の上限をなくす） | #1312 | `MachineRestore.loaded` |
| X25 | `RESTORE_FAILED`: インスタンスを作り直せない・内部の例外・復元を受け付けない | 消さない | — | `MachineRestore.prepare`・`step`、`ComputerCase.startRestore` |
| X26 | `OVER_LIMIT` | 消さない | — | `MachineRestore.tryCandidate`・`prepare` |
| X27 | `RESTORE_FAILED`: 大きい世代か、飛ばした壊れた世代を消せない | 消さない。やり直す | #1312 | `MachineRestore.discardNewer` |

`ColdBootCause` の値は枝ごとには割らない。枝を見分けるコードは、使う側で足す（#1284 は `RestoreFallbackException.broken`。#1312 が続ける）。

### 状態を捨てる・前の状態に戻る、残っている道

#### 捨てた時間線

次の 3 つを「捨てた時間線」と呼ぶ。ここへ戻ってはいけない（許す例外は「新しい起動の直後の窓」だけ）。

1. 人が捨てた走り。捨てたと数えるのは、電源ボタン（X01）・ゲストの再起動（X02・X10）で**新しい走りを始めた時点から**。電源を切っただけ・再起動を求めただけでは、まだ数えない。
2. 中身が全部戻せないと確かめた世代（V10・X11）。
3. G より大きい世代（V04・V06・V07）。今の走りが予約・書き込みした世代は G 以下なので、当たらない（書けずに失敗の完了を受け取った予約は G より大きくなるが、世代ファイルが残らない）。

#### 名前を付ける道

- **保存できないプロセス**: 待っても保存できないものを、写しの中で落とす。古さの上限は #1311。
- **アンロード・停止の時間切れ**: 予算の中で待機点に着かなかったプロセスを、写しの中で落とす。#1314 で消す。停止で書き込みが時間切れになった台も、続くアンロード（E07）で予約の世代が NBT に載る。書けなければ V05 になる（固定するテストは #1316）。
- **新しい起動の直後の窓**: 電源ボタン（X01）かゲストの再起動（X02、再起動の途中の写しから続けた X10）で新しい走りを始めた直後、前の世代を消す仕事の前に落ちると、前の走りに戻る。捨てた時間線に戻るのを許すのはこれだけ（`SaveCrashEnumerationTest` が名前を付けて許す）。
  - X10 は、NBT が同じ写しを指していれば、消す前に落ちてもまた X10 になるので当たらない。当たるのは、写しを指す NBT がディスクに届いておらず、1 つ前の NBT から開き直したときだけ。
  - 切る → 入れる → 消す仕事が済んだ後に落ちて NBT が古いままなら、G 以下に世代がないので V07・V08 の冷えた起動になる。
- **電源を切った記録が届く前の後戻り**と、**消さない冷えた起動の後戻り**: 許す。下に範囲を書く。
- ほかの道は Issue を見る: 混雑・RAM・IO（#1312）、運搬（#1315）、運んだ台を書く前に落ちた後の、元の位置の古いケース（#1407）、停止の 30 秒（#1316）、MOD の版（#1320）。

#### 電源を切った記録が届く前の後戻り

電源を切った・再起動を求めた後、新しい走りを始める前に落ちると、切る前の走りに戻る。

| 項目 | 内容 |
| --- | --- |
| 起き方 1 | `poweredOn` が偽になった後、チャンクの NBT がディスクに行く前に落ちる。NBT は「電源が真・世代 G」のまま。偽にする道は、上の表の PoweredOn の列が「偽」のマス全部（電源ボタンの `turnOff`、ゲストの `poweroff`・init の終了、部品やディスクが抜けた、CRASHED、起動の失敗、電力切れ） |
| 起き方 2 | ゲストが再起動を求めてから、新しい走りの `boot` を始める前に落ちる（起動ループの待ちを含む）。`REBOOT_PENDING` の写しを NBT が指していれば X10 なので当たらない |
| 通るマス | 電源の入った台として V03〜V12 をふつうに通る。戻せれば（V03〜V06・V09）、切る前の走りの、NBT が指す時点から続く。戻せなければ、その理由の冷えた起動になる |
| 扱い | 許す。表の期待値どおりの動きで、既知の差には載せない。直す Issue はない |
| 理由 | まだ新しい走りを始めていないので、前の走りがその台の唯一の時間線のまま（ADR 0085 の「失う場面」）。もう一度切れば抜けられる |
| 退けた案 | 電源を切った時点で世代を消す。切った直後に落ちると NBT は電源が真のままなので、切った台が冷えた起動で動き出すだけになる |

#### 消さない冷えた起動の後戻り

前の世代を消さずに冷えた起動をした台が、冷えた起動の前の世代に戻る。「電源を切った記録が届く前の後戻り」とは別の道（あちらは冷えた起動をしていない）。

| 組 | X の ID | 後戻りした先で起きること | 扱い |
| --- | --- | --- | --- |
| (ア) 待てば直る理由 | X06・X12・X15・X17・X20・X22・X24・X27 | 原因が消えていれば、冷えた起動の前の状態から続く | 許す（[foundation-review.md](foundation-review.md) で承認済み）。#1312 で冷えた起動そのものがほぼなくなる（残るのは回数の上限を使い切った X17） |
| (イ) 待っても直らない理由 | X07・X08・X09・X13・X14・X16・X18・X19・X21・X23・X25・X26 | ふつうは同じ理由でまた冷えた起動になる。人が原因を直していれば（MOD の版・上限・モジュールを戻したなど）、冷えた起動の前の状態から続く | 許す。直す Issue はない |

起き方は次の 4 つで、どれも (ア)・(イ) の両方で許す。冷えた起動の前の世代を P と書く（落ちた後の読み込みでは、G は claim が返す世代なので、b・c では N になる）。

| 起き方 | 通るマス |
| --- | --- |
| a. 新しい走りの世代を NBT が一度も指さないうちに落ちる | V03・V05（新しい走りの世代がもう書けていれば、それを消す V04・V06）。残した目的そのもの（混雑で冷えた起動になった直後に落ちても戻れる） |
| b. 新しい走りの最初の世代 N を NBT が指し、N が壊れている | V09。N から前へ進んで P に着く |
| c. アンロード・停止で予約の世代 N を NBT に載せ、書く前に落ちるか、書けない | V05。N がないので P に着く。#1315 の後は、claim が返した予約の世代が書けていない場合も同じ |
| d. 落ちない場合: 冷えた起動の後、P より新しい世代が 1 つも書けないうちに FULL でなくなり、そのときの保存が書けない | 失敗の完了を受け取った後なら V03（G = P。冷えた起動のときの G のファイルがなく、V05 で P を選んでいた台は、受け取った後も V05）、受け取る前なら V05 |

- 許す理由は (ア)・(イ) とも同じで、P は捨てた時間線の 3 つのどれでもない（d も同じ）。失うのは、冷えた起動の後の新しい走りの分だけ。
- 続く期間は、新しい走りの読める世代ができるまで。できた後は V03・V05・V09 がそちらを先に選ぶ。P のファイルは、印が進むと今の間引き（今の印・前の印 2 つ・それらの基準を残す）が消す。
- 起きない理由: X01・X02・X10・X11 は全部消す。X03・X04 は前の世代を持たない。X05 は G 以下に世代がなく、大きい世代は V07 で消える。

#### 落ちる位置のテストでの数え方

#1283 の不変条件「捨てた時間線に戻らない」は、上の 3 つの定義（始まりの時点つき）で数える。

- 2 つの後戻り（許すもの）はどちらも 3 つに当たらず、表の期待値どおりの動きなので、既知の差には載せない。
- 直さずに残してよい既知の差は「新しい起動の直後の窓」の 1 つ。
- 例外は、列挙（X06）か消す仕事（X27）が IO で失敗した後の冷えた起動。大きい世代が残ったまま動き出すので、捨てた時間線に戻りうる。これは許さず、#1312 の既知の差にする（V11 のやり直しで直る）。
- もう 1 つの例外は、新しい走りの始まり（X01・X02・X10・V10）の全部消す仕事が失敗した後（[世代の表](#世代の表)の「全部消す仕事が失敗したとき」）。同じく許さず、#1312 の既知の差にする。
- 3 つ目の例外は、ブロックごと運んだ台の `owner.bin` と世代を、運んだ先で書く前に落ちた後。`owner.bin` は元の位置のままなので、元の位置の古いケースが `KEPT`（C06）で同じ ID を保ち、運んだ先の台が続きの元にする世代を、大きい世代として消し始める（V04）。その途中でまた落ちると、運んだ先の台が引き取り（C09）、消し残った世代に戻る。許さず、#1407 の既知の差にする。

### Issue ごとの、変える規則と増える欄

保存の Issue が変えるマスと、NBT・`owner.bin`・世代ファイルに足す欄。ここにない欄を足す・原則 17 に反する規則にする必要が出たら、人に聞く。

| Issue | 変える規則 | 増える欄 |
| --- | --- | --- |
| #1283 | なし（この表を期待値に引き、差の列を既知の差に載せる） | なし |
| #1284 | V04・V06・V07・V09・V10、X01・X02・X05・X10・X11・X13 | なし |
| #1285 | モジュールを書く時機、総量と空きの上限で新しい世代を断る | なし |
| #1287 | 世代の印と、E26 の「読み込まれていない台」は、ブロックエンティティの種類を見ず、その座標の `MachineId` のタグで判定する（ほかは置き場所と写し方だけ） | なし |
| #1288・#1313 | なし（置き場所と写し方だけ） | なし |
| #1311・#1314 | 自動保存の古さの上限、時間切れの引き渡し | なし |
| #1312 | C05・C12〜C14、V10・V11、X01・X02・X10（消す仕事の失敗）、X06・X12・X15・X17・X20・X22・X24・X27 | なし |
| #1315 | C03・C11 の電源、C06・C09 の予約の世代 | なし |
| #1316・#1317・#1318 | 停止の打ち切り、復元を始めない設定、掃除の「判定できない」 | なし |
| #1320 | X07・X13、台が動くときの epoch | 承認済みの 5 つ: 外枠の番号 2 つ、節の「知らなければ戻さない」の印、同梱ファイルの長さと CRC、`owner.bin` 版 2 の種類、末尾の CRC32C |
| #1336 | 画面の節がない・壊れているときは空の画面で続ける | 画面の節 1 つ（承認済み） |
| #1407 | 運んだ台を書く前に落ちたときの、C06・C09 の claim か、V04 の消す条件（どちらで直すかは #1407 で決める） | なし |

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

## テストの対応

表の行ごとに、振る舞いを確かめるテストを挙げる。決めたこと:

- **行（とその枝）ごとに対応付ける。** マスの数だけテストを作らない。範囲の行（`S05×E02〜S10×E02` など）は、代表の状態を確かめるテストを挙げ、代表にした状態を書く。
- **置き場は「実装の場所」で分ける**（全部のマスを、core の分（カーネル・保存）と GameTest の分（ケース・チャンク）に分けて回す）。`ComputerCase`・`Machine`・`AutosaveRotation`・`RestoreQueue`・`MachineSaveStore`・`MachineResidence`・`MachineResidences`・`SaveCleanup` が答えを出すものは core の単体テスト（`MachineResidence` のマスは `MachineResidenceTest` が偽の宿主と本物の置き場・マシンで確かめる: S03×E01・E05・E16・E19、S04×E21、S09×E08、E09、宿主の差し替え。`MachineResidences` の順序は `MachineResidencesTest` が確かめる: S08・S09・S11 の E01・E02・E06、E03、E05、E07、E08、E09、停止の 3 段。下の表の、#1287 より前からの GameTest も残す）、`CaseBlockEntity`・`ServerMachines`・`CaseBlock`・`CaseWiring` が答えを出すものは GameTest（1.21.1 NeoForge の `platform-neoforge-1.21.1/src/main/kotlin/.../gametest/`）。
- 書き方: core のテストは `クラス`「メソッド名」、GameTest は `クラス.メソッド`。**（#1189）** は、この対応を作った #1189 で足したテスト（足したテストの KDoc にもマスの ID を書いた）。
- **「起きない」の行**: コードに守りがあるものは守りのテストを挙げる。構造上起きない（マシンがない台への `reboot` など）ものは「テストなし」と理由を書く。
- **網羅の機械的な確かめ**（上の表の ID とこの節の ID の突き合わせ）はまだない（#1248）。

### E01 チャンクのアンロード

| マス | テスト |
| --- | --- |
| S01×E01, S02×E01, S14×E01 | `ComputerCaseTest`「アンロード・破壊でマシンを外してOFFにする」、`ComputerCaseTest`「電源の状態は表のとおりに変わり、変わったら知らせる」（アンロードで `poweredOn` を変えない）、`AsyncSaveGameTests.unloadDuringWriteAdoptsTheReservation`（W の予約を NBT に載せる） |
| S03×E01 | `ClaimIoGameTests.deferredClaimCaseIsInertAndUnloadCancelsIt` |
| S04×E01 | `MachineRestoreGameTests.unloadWhileQueuedLeavesTheRestoreQueue`（`onChunkUnloaded` → `MachineResidences.untrack` が列から外す。印を下ろして OFF・`poweredOn` は真のまま。#1189）、`ComputerCaseTest`「FULLでないチャンクで休止した台は、電源ボタンで復元せずに新しく起動し、部品が足りなければ電源を切る」（印を下ろして OFF・`poweredOn` は真のまま。#1189） |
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
| 停止の 3 段の例外、列がない環境 | `MachineResidencesTest`「停止の前の段が投げても、次の段へ進む」「列がなくても、停止の保存は終わる」「1台の取り出しが投げても、残りの台を書く」（#1288） |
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
| S05×E23（成功） | `MachineRestoreTest`「戻したプロセスは知らせが返るまで動かない」、`RestoreEventTest`「成功した復元で、実時間とゲーム内時間の飛びを1件ずつ届ける」、`StandardOsRestoreTest`「保存したときにTTYに残っていた出力は、誰も書かなくても戻した画面に出る」・「保存したときにTTYが満杯で書き込みを待つプロセスは、戻ると起きて書き終える」 |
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
| 保存の手順のどこかで落ちた（S01・S04 × E25 の全部。2 回続けて落ちる場面も） | `SaveCrashEnumerationTest`「落ちる位置を全部試しても、既知の差のほかに不変条件を破らない」 |
| S04×E25（`owner.bin` を書く前に落ちた） | `MachineClaimTest`「引き取りのowner_binを書く前に落ちても、次の起動で引き取り直し、原本は古い写しになる」、「KEPTや新しいIDのowner_binを書く前に落ちても、次の起動でまたKEPTになる」 |
| 全状態 × E25（残った `*.tmp`） | `MachineSaveStoreAsyncTest`「初めて書くディレクトリの残ったtmpを片付け、世代のファイルは消さない」、`MachineSaveStoreTest`「tmpが残っても世代として読まない」 |
| S01×E25・S04×E25・S14×E25（`PoweredOn` が古い） | `MachineClaimTest`「引き取った後、チャンクの保存の前に落ちたとき（NBTのepochが古く持ち主が自分）はKEPTで直す」（チャンクの NBT が前の値のまま読まれる場面の代表）。`PoweredOn` そのものは E04 の行のテスト |
| 全状態 × E25（ディスクの中身） | `MachineRestoreBranchesTest`「保存の後に伸びたファイルにも、保存した位置から上書きし、その後ろと長さは変えない（#1319）」。OS ごと落ちたときの逆向きの食い違いはテストなし（上の「原則」の説明） |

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

### 保存の規則

`SaveRulesTest` は、上の C・V の ID が「テストした ID」と「純粋な関数の外で決まる ID」にちょうど分かれることも確かめる。期待値は**今のコードの動き**で、規則との差は上の表の「今のコードとの差」。

| マス | テスト |
| --- | --- |
| C02〜C04・C06〜C13 | `SaveRulesTest`（マスごとに 1 件以上）。適用の側（読んだ記録で `KEPT` になった台を、次の `submit` が振り直さない）は `MachineClaimTest`「再起動の後にKEPTになった台は、3つの読み方のどれでも、次の書き込みで振り直さず、印も進む」 |
| C03（記録を取り出さない） | `MachineClaimTest`「重複で決まるclaimは、先読みの値を使わず、読みも起こさない」 |
| C05 | テストなし（`OwnerRecord.read` が「ない」にするので C04 と同じ。#1312） |
| C14 | `MachineDeferredClaimTest`（待ちの上限）、`MachineSaveStoreAsyncTest`（列の待ち切れ） |
| V01・V02 | E04 の S01 の行、`ColdBootCauseTest` |
| V03〜V08（選び方） | `SaveRulesTest`。置き場を通すものは `MachineSaveStoreAsyncTest`「NBTの世代がないときは直下の世代に戻し、再起動の後の掃除でも残す」 |
| V03（FULL に戻った台の G） | `MachineRestoreGameTests.restoresTheDemotionSaveWhenTheChunkIsFullAgain`（完了を受け取った後。新しい ID の台が V02 でなく V03 を通ることも見る）、`restoresTheReservedGenerationBeforeTheCompletionArrives`（受け取る前）、`waitsForTheWriteAndRestoresTheReservedGeneration`（書き込みを待った後） |
| V03〜V10、X01・X02・X06・X10・X24（落ちた後に、どの世代へ戻るか） | `SaveCrashEnumerationTest`。今のコードとの差は、その既知の差の一覧（マスごと）にある。本物の `Machine.restore` では `SaveCrashScenesRestoreTest` |
| V04・V06・V07（消す仕事） | `MachineRunBoundaryTest`「大きい世代だけを消し、消し終えたことを知らせる」、「復元が取り消された後に走る仕事は、新しい走りの世代を消さない」。普通の台で仕事が 0 件なことは `SaveCrashScenesRestoreTest`「大きい世代のない普通の復元では、書き込みの列に仕事を入れない」 |
| V09・V10、X11 | `SaveCrashScenesRestoreTest`「壊れた世代は飛ばし、読めて基準もそろう最大の世代に戻して、壊れたものを消す」、「差分の基準がなければ、前の世代に戻す」、「どの世代も壊れていれば、冷えた起動の前に全部捨てる」 |
| X12・X13（消さない） | `SaveCrashScenesRestoreTest`「壊れているとは言えない世代では、前へ進まず、1つも消さない」 |
| X01・X02・X08〜X10（消すか） | `ComputerCaseTest`「新しい走りの始まりを、電源を入れてマシンを作った後と、今のマシンの再起動でだけ知らせる」、`ComputerCaseRestoreStepsTest`「前の世代を全部捨てる冷えた起動でだけ、起動の前に新しい走りの始まりを知らせる」、`MachineRunBoundaryTest`（消す仕事）、`MachineRestoreGameTests.powerCycledCaseDoesNotReturnToTheDiscardedRun` |
| X27 | `SaveCrashScenesRestoreTest`「大きい世代を消せなければ、今の世代は残して冷えた起動にする」、`MachineRunBoundaryTest`「列挙か削除に失敗した、または列が閉じていれば、例外で終わる」 |
| V11・V12、そのほかの X | 冷えた起動になることは E22 の行。やり直しは、まだ規則どおりでない（#1312） |
| モジュールを書く時機・消す時機 | `SaveCrashEnumerationTest`（X14 と、「指されないモジュールを残さない」）、`SaveModulesAndLimitsTest`、`ExecModuleSaveTest`「保存しなければ、中身の違うファイルを200回execしても置き場は0個」 |
| 総量と空きの上限 | `SaveCrashEnumerationTest`（断った世代の番号を NBT が指す列）、`SaveModulesAndLimitsTest`、`DiskSpaceGuardTest`、`DiskFileSystemTest`「ホストの空きが足りない間は、伸ばす操作だけをNOSPCで断る」・「容量で断る伸びは、空きの番人が足した量に数えない」、`MachineRestoreGameTests.refusedSavesTellTheConsoleAndKeepThePreviousGeneration`、`DiskSpaceGameTests.lowDiskIsAnnouncedToOperatorsOnly` |
