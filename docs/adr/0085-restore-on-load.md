# 0085: ワールド・チャンク読み込み時の復元

- 状態: 採用
- Issue: #85（task）。前提: ADR 0081（待機点保存のライフサイクル）、ADR 0082（節の中身）、ADR 0083（差分）、ADR 0084（書き込みのスレッド）、ADR 0049（起動）
- 後続: #86（殺したプロセスへの通知。ADR 0086）、#87（止まっていた時間のイベント・画面の再描画）、#88（MOD のバージョン違い）、#132（アンロード中の休止）、#251（仮の値の確定）
- 追記（#1282）: 冷えた起動の理由ごとに前の世代を消すかと、「失う場面」の「電源を切った直後に落ちた」の今の決まりは、[docs/design/persistence.md](../design/persistence.md) の「保存の規則」（後者は[「電源を切った記録が届く前の後戻り」](../design/persistence.md#電源を切った記録が届く前の後戻り)）

## 決めたこと（要約）

- **電源の状態をケースの NBT に書く**（`PoweredOn`。回答 A）。電源の状態の判断は `core` の `ComputerCase`（`poweredOn`）に置き、接続層は読み書きするだけ。タグのない古いセーブデータは電源が切れている
- 電源が入っていたケースは、サーバーでの読み込み（`onLoad`）・チャンクが FULL に戻ったときに**復元の順番待ち**（`RestoreQueue`）に入り、tick ごとに仮 16 台まで始める。その ID の書き込みが終わっていない台は終わるまで後回しにする（#1273。待ちに期限はない。書けなければ ADR 0084 の規則 9 で直下の世代に戻す。10 秒を超えて待つ台があれば、1 分に 1 本まで WARN に出す。メインスレッドは待たない。運んだ先の引き取りの `owner.bin` だけを書く仕事は待たない。#585）
- 復元は **前段（カーネルを変えない）→ 後段（ロックの中で表に入れる）** の2段。前段は起動用のスレッド（`bootExecutor`）で動き、読み・復号・モジュールの読み込み・マウントの開き直し・インスタンスの作り直しをする。どこかで失敗したら作ったものをすべて返し、表は空のまま冷えた起動にする
- 前段は**モジュールの読み込みを、起動用のスレッドを持たずに待つ**（#577）。読み込みが終わったら続きを起動用のスレッドに積み直し、混んでいたらタイマーで少し後に積み直す（時間の上限に当たったときも、2 回まで。#1214）。待つ間に持つのは、圧縮のままの写しと読み込んだモジュールだけで、前段が終われば（戻した・冷えた起動にした・取り消した）どれも持たない（#587）
- 戻したマシンは、**終わりの知らせ（`RestoreListener`）が返るまで `quiesce` で止めたまま**にする。受け手（`ComputerCase`）はその中でデバイスをつなぎ、まだ実行していないデバイスの呼び出しを回し直す。知らせが返ってから step を割り当てる
- 保存データの読み手は `SnapshotDecoder` 1つにし、`SnapshotInspection.inspect` と復元で共有する

## 電源の状態（`PoweredOn`）の変わり方

追記（#1188）: この節と「2 つの印」は、[docs/design/persistence.md](../design/persistence.md) の状態表（各表の PoweredOn の列。#1281 で ADR 1188 から移した）を正とする。ここは経緯として残す。

| 出来事 | `poweredOn` |
| --- | --- |
| 電源を入れてマシンを作った（`turnOn`）・復元でマシンを作った（`startRestore`） | 真 |
| 電源を切った（`turnOff`）・起動に要る部品・`/`・`/home` のディスクが抜けて止めた（ADR 0056）（`partsChanged`）・電力が尽きた（`powerLost`） | 偽 |
| マシンが CRASHED になった・ゲストが止めた（再起動の途中でない STOPPED。`poweroff`・init の終了）・起動に失敗した（`onBootFailed`） | 偽 |
| 部品が足りない・電力がないので作れなかった | 偽 |
| チャンクのアンロード・FULL でなくなった・`setRemoved`・マシンを作れなかった（サーバーの停止の途中など。作る処理・復元の前の用意が投げた。#808） | 変えない |

変わったら `setChanged` する（チャンクの NBT に載る）。

追記（#640）: ゲストが止めたとき（再起動の途中でも起動の途中でもない STOPPED）は、`poweredOn` を偽にするだけでなく、状態の表示も OFF にしてマシンを外す（`turnOff` と同じ後始末。接続層は結線も外す）。#85 のときは表示を変えなかったが、その理由はこの ADR にも ADR 0049 にもなく、ゲストが自分から止められる（#306）ようになって、GUI に「動作中」と出たままになり、電源ボタンの1回目が空振りに見えていた。外したマシンは自動保存・アンロード・停止の取り出しの対象から外れる。reboot・起動の途中の STOPPED は今までどおり（表示も `poweredOn` も変えない）。`PoweredOn` の意味と NBT は変えない。

追記（#641）: 起動に失敗したとき（`onBootFailed`。電源を入れた後・reboot の後・復元できずに冷えた起動にした後のどれも）は、`poweredOn` を偽にするだけでなく、マシンを外して状態の表示をエラー（`ComputerError.BOOT_FAILED`）にする（CRASHED と同じ後始末。接続層は結線も外す）。起動の失敗では状態の通知が出ない（ADR 0049）ので、ケースは `onBootFailed` で拾う。OFF でなくエラーにするのは、ゲストが自分で止めた正常な停止（#640）と区別し、画面をつないでいない台でも GUI で失敗が分かるようにするため。理由の詳細（`BootFailure`）はメニューに同期せず、画面のコンソールの1行に任せる。知らせが届くまでに同じマシンがもう起動し直していたら（`isRunningOrBooting`）外さない。`stop()` で取り消した起動は知らせが出ないので対象外（本番で外から `stop()` を呼ぶ道はない）。`PoweredOn` の意味と NBT は変えない（`ComputerStatus`・`ComputerError` は保存しない）。

追記（#698）: CRASHED の知らせはケースに次の `MachineManager.tick` で届くので、CRASHED になってからケースが外すまでの間に保存の経路が走りうる（自動保存は同じ tick の `tick` の後、アンロード・FULL でなくなった・停止はいつでも。停止では tick が回らないので、最後の tick の後や停止の待ちの間に CRASHED になった台は必ずこの間に入る）。#671 の後段の失敗の台は `restoreHandle` を下ろすので「復元の途中」の除外にもかからない。これまでは CRASHED の台をそのまま写して書いていた（読み込むと `NO_LIVE_INIT` などの冷えた起動になり、壊れた台が電源の入ったまま動き出す）。さらに、アンロード・停止では外した後の知らせが捨てられるので、`PoweredOn` が真のまま残っていた。ゲストが止めた・起動に失敗した STOPPED の台も、電源の状態について同じだった。そこで次のようにした。

- `Machine.captureCopy` は CRASHED の台を、どちらの方針でも断る（`null`。取り出しの番号・差分の基準に触らない）。#696 の「直さずにこの形」（後段の失敗の崩れた表）が置き場に書かれないことは、これで成り立つ。STOPPED は断らない（再起動の途中の `REBOOT_PENDING` の規則を守る）。`Machine.isSettlingForSave` は CRASHED で偽（再起動を求めた後に CRASHED になると `saveReadiness` が `TRANSIENT` のまま残り、解けない待ちで予算を使い切るため。ADR 0635）
- `ComputerCase.settleStoppedMachine()` は、今のマシンが CRASHED か、ゲストが止めた・起動に失敗した STOPPED（復元の途中・起動の途中・再起動の途中でない）か、ゲストが止めた直後でプロセスのスレッドが終わり切る前の STOPPING（同じく再起動の途中でない。待てば必ずゲストが止めた STOPPED になる）なら、知らせを待たずに同じ後始末をする（外す・表示・`poweredOn` を偽・`events` に中継して結線も外す）。状態は、起動中の印を先に、状態を後に読む（`Machine.isRunningOrBooting` と同じ順番。逆に読むと、起動用のスレッドが init を作る区間で「止まっていて起動中でもない」に見え、起動し終えたばかりの台の電源を切る）。STOPPING を通すのは、ブロッキング型のプロセスが残る台では `saveReadiness` が `UNSAVEABLE` で保存の待ち（`isSettlingForSave`）が待たず、そのまま写すと、写しの中で init を殺した冷えた起動の世代と `PoweredOn=true` が書かれるため（STOPPING の台がケースに付いたままなのは、ゲストが止めたときと再起動の途中だけ。ケースが自分で止めるときは先に外し、スケジューラを閉じるのは保存の経路の後）。外す CRASHED の原因は、外す前に `MachineManager` のエラーの出し先に出す（`MachineSlot.reportCrash`）。`ManagedHost` は CRASHED の原因をマシン1台につき1回だけ出すので、tick が回るアンロード・FULL でなくなった経路で後から CRASHED の知らせが届いても（外した後の知らせは `released` で捨てるが、原因のログはその前に出す）重ねて出さず、tick が回らない停止の経路でも原因が残る。起動に失敗した台は、ここを通ると表示が BOOT_FAILED でなく OFF になる（見分ける印は足さない。この経路の直後に、どちらもマシンを外して表示が OFF になるため）
- 1.21.1 の `ServerMachines` は、アンロード・FULL でなくなった（`saveForUnload`）と停止（`saveForStop`）で、取り出す台を絞る前と、取り出した後に `settleStoppedMachine` を呼ぶ。アンロード・FULL でなくなったでは、`setChanged` を呼ばずに（`CaseBlockEntity.settleStopped(quiet = true)`。`setChanged` は隣のブロックの `onNeighborChange` を呼び、アンロード中・FULL でないチャンクを読み直しうる）、変わったらチャンクに `setUnsaved(true)` を付ける（ADR 0084 の規則 4・5）。停止では `setChanged` → `saveAllChunks` で NBT に載る。CRASHED の台の原因は、どの経路でもマネージャーのエラーの出し先（`ServerMachines` のログ）に1回だけ出る。写した後に CRASHED になった台は、写した世代が残るが、電源が切れているので戻されない。自動保存では呼ばない（次の tick で知らせが届き、チャンクは FULL なので `setChanged` が効く）
- 保存形式（NBT のタグ・世代ファイル・`KernelStateCopy` の符号化）は変えない。変わるのは写すかどうかと、`PoweredOn=false` を書く時点だけ

## 冷えた起動にする場面（`ColdBootCause`）

| 場面 | 理由 |
| --- | --- |
| 電源は入っていたが ID がない（取り出す前に落ちた・`owner.bin` が書けない） | `NO_IDENTITY` |
| `claim` が新しい ID を振った（`NEW_ID_*`） | `NEW_ID` |
| 戻せる世代がない（`restorableGeneration` が空。ADR 0084 の規則 9・10） | `NO_GENERATION` |
| 保存データを書いた MOD のバージョンが今のものと違う（差分の基準のものを含む。`KILLED` 節より先に比べる。#88、ADR 0088） | `MOD_VERSION` |
| `KILLED` 節の理由が 0 以外（起動中・再起動の待ち・init を殺した写し） | `KILLED_SECTION` |
| 読めない・壊れている・`KILLED` 節が読めない（`0xFF`）・差分の基準がない・合わない・pid 表が不正 | `UNREADABLE` |
| モジュールが置き場にない | `MODULE_MISSING` |
| 読み込み直したモジュールのハッシュが保存データと合わない・読み込めない・計測ありのモジュールの変換器の版が今のものと違う（読み込まない。ADR 0088）・読み込みの時間切れのやり直しを使い切った（#1214） | `MODULE_MISMATCH` |
| 戻せないプロセス（ABI 層が p1 でない・入口と状態の組み合わせが下の表にない・BLOCKING のドライバー） | `UNSUPPORTED_PROCESS` |
| init が終わっている・表にない | `NO_LIVE_INIT` |
| 根・`/home` のディスク・イメージが開けない・`/tmp` の `TMPFS` 節がない・知らないマウント（それ以外のディスクが開けなければ、そのマウントだけ落とす。ADR 0056） | `MOUNT` |
| RAM が足りない（インスタンスの区画・テーブル・`/tmp`）。インスタンスは、プロセスの RAM の勘定（`ProcessMemory`）が確保を断ったときだけ（#576） | `NO_MEMORY` |
| そのほか（インスタンスを作り直せない（状態が合わない・start 関数を持つ・リンクできない）・内部の例外・モジュールの読み込みが混み続けた） | `RESTORE_FAILED` |

「ID はあるが世代がない」は ADR 0084 の規則 9・10 にそろえた（NBT が欠番を指していれば直下の世代に戻し、それもなければ `NO_GENERATION`）。

## 入口と状態の組み合わせ

前段はプロセスごとに、保存した状態・p1 の層の入口（`ENTRY_*`）・`wait` が次のどれかであることを確かめる。

| 状態 | 入口 | `wait` | 戻し方（後段） |
| --- | --- | --- | --- |
| `CREATED` | `NO_INSTANCE` | `null` | CPU の待ち行列に入れる（最初の step で読み込み直して start する） |
| `WAITING_EVENT` | `REWIND` | 空でない | 待ちを登録し直す。そろっていれば（か `wakeOnRestore`）起こす |
| `WAITING_EVENT` | `REWIND` | 空（`wakeOnRestore` のときだけ） | `restoreWake` を立てて起こす（そろいを見ずに resume） |
| `RUNNABLE` | `REWIND` | `null`（燃料待ちの巻き戻し）・空でない・空（`wakeOnRestore`） | 待ちがあれば登録し直し、燃料待ちの列に入れる |

`wakeOnRestore`（ADR 0082。ホスト側の処理の待ちを写しから外した）は、実行時の印 `ProcessRuntime.restoreWake` にし、最初の step で使うまで残す。
使う前にもう一度保存したら、写しにも `wakeOnRestore` を立てる。

## 前段と後段

前段（`MachineRestore`。起動用のスレッド、カーネルロックの外）:

1. `restorableGeneration` で戻す世代を決め（NBT の世代と違えば warn）、読み（差分なら基準も）、`KILLED` 節を見る。`SnapshotDecoder.moduleSources` で、`PROCESS_ABI` 節の p1 の層の先頭にあるモジュールの参照だけを読む（区画は展開しない。読み手は `SnapshotDecoder` のまま）。ここで断るのは `decode` も必ず断るものだけ（節の版・p1 の層の版、節の数が `KERNEL` 節の表のプロセスの数の上限 `KernelLimits.maxTableProcesses`（`maxProcesses * 2 + 64`）を超える。#587）。そのため、先に読んでも冷えた起動の理由は変わらない
2. 別々のモジュールを**順に1つずつ**、置き場の元のバイト列から、保存したときと同じ読み込み方（燃料の計測・待ち合わせる import）で `ProgramCache` を通して読み込む（#577）。
   - 読み込みが終わっていなければ、終わったときに続きを起動用のスレッドに積み直し、スレッドを返す（共有済みならその場で次へ進む）
   - 読み込みの待ち行列が上限（`ProgramLoadBusyException`）なら、`TimerService` で仮 20 ms 後に起動用のスレッドへ積み直す。最初に混んでいたときから仮 60 秒を過ぎたら `RESTORE_FAILED`
   - 読み込みが時間の上限（`ModuleLimits.timeLimitNanos`）に当たったら（`WasmLoadTimeoutException`。`LoadDeadline` だけが作る）、中身の失敗と分けて、モジュールごとに 2 回（仮。#251）までやり直す（#1214）。重い再起動の直後の冷えた JVM では、多数の台が同じ失敗を受けて一斉に状態を失いうるため
     - 間隔は、失敗を受け取ってから `ProgramCache` が失敗を覚えている時間（30 秒）。失敗は覚えてから配られるので、やり直すときには必ず忘れられていて、本当に読み込み直す。同じモジュールの台は相乗りするので、読み込みは台数分には増えない
     - `ProgramCache` が失敗を覚えて全員に同じ失敗を返すこと（ADR 0262・0666）と、`Machine.exec` の扱いは変えない
     - 待つ間はスレッドを持たない。取り消されたらタイマーも外す（30 秒の間、写しと `Program` をつかんだままにしない。#587）。混雑の 60 秒は、時間切れの待ちをまたいで数えない
     - 使い切ったら、読み込めないモジュールとして覚える（下の `MODULE_MISMATCH`）
   - 並べて頼まない（モジュールが 9 個以上ある台が、自分の読み込みで上限に当たるため）
   - 置き場にない・読み込めないモジュールは覚えておき、3. でそれを使う終わっていないプロセスに当たったときに `MODULE_MISSING`・`MODULE_MISMATCH` にする（読み込みを復号より先にしても、冷えた起動の理由の優先は前と同じ。使わないモジュールで落とさない）
   - 読み込み完了・タイマー・取り消しのスレッドでは、積み直す・読み込みを取り消す以外のことをしない。起動用のスレッドが受け付けなければ（スケジューラの停止後）何もしない（停止は先に全台を止めるので、取り消し済み）
3. `SnapshotDecoder.decode` で復号・検査し（`inspect` と同じ確かめ。`TMPFS` 節も読む）、上の表と init・pid 表を確かめ、読み込んだモジュールの後のハッシュを照らす
4. マウントを開き直す（`disk:<id>` は起動と同じ口 `BootVolumeOpener`、`tmp` は `TMPFS` 節から、`dev` は新しく作る。`/` の `firmware` は復元の求めの `BootConfig` の起動部品のプログラムから作り直し、プログラムがなければ `MOUNT`。#99、ADR 0099）。ディスクの持ち主の移し替え（lease）は開くだけで済む。ただし、開くときに `isRestoreCancelled` を渡し、取り消された前段は世代を進めない（リースのロックの中で見る。ADR 0052「排他とリース」。#588）。開けなかったときは、まず `checkCancelled()` してから `MOUNT` にする（取り消された前段を冷えた起動に流さない）。#56 からは、開く前に予約（ADR 0056）を取り、根・`/home` 以外のディスクが開けなければ `MOUNT` にせず、そのマウントだけを落として戻し、`disk-removed` を出す
5. 開いたファイルの node を、まだマウントしていないディスクに登録する（`DiskFileSystem.adoptNode`。ホストの I/O はしない）。消えていれば、使ったときに `STALE`
6. インスタンスを作り直す（`load` と同じ設定。燃料 0。退避した値を戻す）

後段（`Machine.completeRestore`。カーネルロックの中）: 表（プロセス・オブジェクト・イベントの索引・マウント・燃料（1 tick 分で頭打ち）・コンソール・init・時計）に入れ、
ファイルシステムをつなぎ、上の表のとおりに実行時の部分（待ちの登録・燃料待ち・CPU の待ち行列）を作って RUNNING にする。

- **後段で失敗したら**（表に入れかけた後）、カーネルの不整合として CRASHED にする（`inconsistencyLocked`）。知らせ（`RestoreListener`）は送らない。ケースは CRASHED の規則（マシンを外して ERROR、電源を切る）で受ける。
  `completeRestore` は `false` を返し、前段で作ったもの（インスタンス・ファイルシステム）は起動用のスレッドが**ロックの外で全部** `discard` する（#576。ロックの中で I/O をしない ADR 0052 の規則）。
  表に入れ終えて `stopLocked` が閉じたものにも重ねて呼ぶが、`WasmInstance.close`・`FileSystem.retire`・`TmpFileSystem.onUnmounted` は2回目に何もしない。
  失敗の位置によらず、サーバー全体の RAM の勘定（マシンを閉じても戻らない）・表のプロセスが持ったままの `/tmp`・ディスクのリースが返る。半端な表は巻き戻さない。
  追記（#671）: `stopLocked` が `runtimes` のプロセスを終えた後に、表にあって `runtimes` に入っていない終わっていないプロセスを KILLED にする（状態と待ちを書き換えるだけ。表から外さず、fd・オブジェクトは片付けない）。
  先に KILLED にすると、採用済みの親の終わりが終わった子を刈り取る（表から外し、オブジェクトの参照を返す）ので、後にする。
  `stopLocked` は `runtimes` のプロセスしか止めないので、これがないと `awaitTermination` が返らない。`/tmp` は `stopLocked` の `checkAllDoneLocked` が外す（2回目の `onUnmounted` は何もしないので二重に返らない）。
  `stopLocked` の一般の掃除にしないのは、spawn の途中（表に足した後、`runtimes` に足す前）のプロセスを巻き込まないため。
  追記（#696）: 上の KILLED は終わりの記録（`ExitBookkeeping.recordExit`）を通さないので、そのプロセスについて表の不変条件が崩れたまま残る。
  `ProcessObject.status` は null のまま（終了コード・`termSignal` も入らない）、親のないものも `orphanZombies` に入らない（古い順の刈り取りにもかからない）、
  親に知らせない（`pendingChildExits`・`CHILD_EXITED`）、子の付け替えも子のゾンビの刈り取りもしない、init でも `kernel.initPid` を下ろさない、
  fd・`waitTimers`・オブジェクトの参照を返さない（前段で作ったものは discard が返す）。
  `runtimes` は pid の昇順で作るので、混ざる位置は2通りある。採用済みの親と未採用の子なら、子は親の終わりで親なしに付け替えられ、表に残ったまま KILLED になる。
  採用済みの子と未採用の親（pid の使い回しで、子の pid が親より小さい）なら、子は先に終わって親に知らせ（`pendingChildExits` が増える）、
  終わった親を指す親付きのゾンビとして残る。親の `status` は null のまま。どちらもテストで固定している（`MachineRestoreTest`）。
  台は CRASHED のまま使い続けない（`boot`・`reboot` は断り、ケースは CRASHED の知らせでマシンを外して閉じる）ので、直さずにこの形にしておく
- 取り消し（`stop()`・`close()`）は前段のどこでも効き、作ったものを返す。読み込みを待っている間なら、`restoreCancelSignal` に復元1回につき1つ付けた登録が、待っている読み込みを取り消す（始まっていなければ読み込まない。#363）。登録は待っている読み込みの入れ物だけを持ち、`restoreCancelSignal` は取り消し（`stopLocked`）に加えて前段の終わり（`completeRestore`・`restoreFellBack`）でも終えるので、終わった台に登録は残らない（#587）。後段に入る前に取り消されたら入れない。知らせは `CANCELLED`。
  前段が冷えた起動待ちに切り替えた（`COLD_BOOT` を積んだ）後、配る前に取り消したときも、配るときに `CANCELLED` に替える（`stopLocked` は前段の途中のときだけ `CANCELLED` を積む）。
  知らせは復元1回につき1回で、取り消した台を冷えた起動に数えない（#576）
- 取り消したマシンの `restore()` は断る（`restoreCancelled` は下ろさない。#576）。取り消された古い前段がまだ起動用スレッドで走っていても、その印で止まり、古い prepared を表に入れない。ケースは毎回新しいマシンを作るので、呼び手は変わらない

## 2 つの印

追記（#1188）: 印の組と状態は [docs/design/persistence.md](../design/persistence.md) の状態（S05〜S07。#1281 で ADR 1188 から移した）を正とする。

| 印 | 立つ | 下りる | 効き目 |
| --- | --- | --- | --- |
| `restoringValue` | `restore` を受け付けた | 後段を終えた・前段が冷えた起動に切り替えた・取り消した | コンソールの入力・大きさの変更を断り、コンソールの TTY を作らない（表を空のまま保つ） |
| `restoreHandle`（`quiesce`。`isRestoring`） | `restore` を受け付けた | 終わりの知らせが返った後・取り消した（`stopLocked`）・`coldBootAfterRestore` | step を割り当てない。保存しない（`TRANSIENT`）。`boot` を断る |

冷えた起動待ち（`coldBootPending`）の間も保存せず `boot` を断り、`coldBootAfterRestore` が印を下ろして起動を始める（同じロックの中で `bootingValue` を立てる）。
画面のデバイスは知らせの中でつなぐので、そのときにはもう `restoringValue` が下りていて、画面の大きさがコンソールに入る（冷えた起動でも残る）。

**知らせが返るまで保存しない**（#589）: 後段が `restoringValue` を下ろしてから、知らせ（`RESTORED`）が返って `restoreHandle` を閉じるまでの間も、
保存しない（`saveReadiness` は `TRANSIENT`、`isAtWaitPoint` は偽、`captureSnapshot` はどちらの方針でも `null`）。`Machine` の
`restoreTransient` は `restoringValue || restoreHandle != null || coldBootPending` で、「`isRestoring` の間は保存しない」が core の中で1つの印で成り立つ。

- 実装を ADR に合わせた（ADR を「知らせの中では保存できる」に書き直さなかった）理由: 知らせの中で保存できると困る経路は、今のコードには見つからなかった
  （写しにデバイスは入らず、回し直す前の呼び出しは `Queued` のまま写り、`quiesce` で止まっているので写すのは戻したのと同じ状態）。
  それでも、呼び手が `isRestoring` の1つの印に頼れるほうが、`MachineManager.capture` の呼び手や 1.20.1 への移植（#224）がフィルタを忘れても安全で、
  受け手（`redispatchRestoredDeviceCalls` など）が知らせの中で状態を動かし始めても、その途中を写さない。保存しなくても失うものは、ほとんどない
  （NBT は戻したばかりの世代を指している。アンロードの扱いと同じ）。保存形式は変わらない
- 失うものが「ない」わけではない窓: 後段が `restoringValue` を下ろしてから知らせが返るまでは、入力（`offerConsoleInput`）と画面の大きさの変更
  （`resizeConsole`）が `restoringValue` だけを見て受け付けられ、知らせの中の `redispatchRestoredDeviceCalls` もカーネルの状態を動かす。
  その間に進んだ分は、知らせが返った後の最初の保存で拾う（高々 1 tick。接続層は以前から `isRestoring` の台を保存していない）
- 知らせはメインスレッドで配る（通知の列）。メインスレッドで READY を待つ呼び手（停止・アンロードの待ち、自動保存）は、`isRestoring` の台を先に外す
  （外さないと、知らせが配られないまま期限いっぱい待つ）。接続層は今もそうしている
- `restoringValue` を下ろす時点は、知らせの後に遅らせない（上のとおり、知らせの中で画面の大きさをコンソールに入れるため）

**止めている間のプロセス**: 起こされたプロセスはワーカーで step に入るが、`tryGrantLocked` が燃料を渡さない（`quiesce` の間は `tryActivate` が偽）ので、
`NO_FUEL` で燃料待ちの列に入る。`driver.start`・`resume` は呼ばれず、`CREATED` は `CREATED` のまま、`restoreWake` は残る。`quiesce` を閉じると燃料待ちを起こす。

**知らせは `close()` の後も配られる**（通知の列。ADR 0044）。受け手は、そのマシンが今の自分のマシン（`slot.machine`）かを確かめてから、デバイスをつなぐ・
呼び出しを回し直す・冷えた起動を始める。電源を切った・アンロードした後に届いた知らせでは何もしない。

追記（#677）: デバイスをつなぐ（`RestoreReady.onReady`。接続層の `CaseWiring.attach`）が投げても、後の手順（RESTORED なら呼び出しの回し直し、COLD_BOOT なら冷えた起動、どちらでも `finished`）は必ず走らせる。これまでは飛ばされ、COLD_BOOT では冷えた起動待ち（`coldBootPending`）が残って保存の判定が TRANSIENT のまま居座り、アンロード・停止で `settleStoppedMachine` が「ゲストが止めた」と見て電源を切って書いていた（接続層の不具合が `PoweredOn` に残る）。マシンを外して CRASHED・電源断にする案は取らない: CRASHED は「カーネルの不整合」の意味で、接続層の一時的な不具合で台が次の読み込みから止まったままになり、受け手が投げてもマシンは続ける（ADR 0044、#674）方針とも合わない。つなぎかけのまま続けても、つながらなかったデバイスへの呼び出しは `detached` で終わる（デバイスがないときと同じ）。例外は捨てずに投げ直し、`Machine` が「復元の受け手」として間引き付きでログに出す（ケースは自分では出さない）。2つ目からの例外は最初の例外の suppressed に入れる。JVM の致命的なエラー（`isFatal`）は後の手順を走らせずにそのまま投げる（tick の外へ届く）。`onReady` の後にマシンが今のものでなくなっていたら、回し直し・冷えた起動はしない。知らせを待たずに起動する経路（ソースがない・受け付けられない）も同じく、`onReady` が投げても起動してから、例外を `startRestore` の呼び手へ投げる。

## 接続層（1.21.1 NeoForge）

- `CaseBlockEntity`: `PoweredOn` を読み書きし、`onLoad` で順番待ちに入る。順番が来たら（`startRestore`）ID・`claim` の判定から
  `RestoreSource` を決めて `ComputerCase.startRestore` に渡す。ID は今の ID（`currentIdentity`。書き込み中なら予約の世代）を使う（#575）。
  FULL でなくなったときの取り出しは完了を受け取るまで `identity` を進めないので、`identity` を使うと、書き込みが `processCompletions` の後に
  終わったときに1つ前の世代から戻ってしまう。予約の世代が書けていなければ、規則 9 で直下の世代に落ちる。
  `claim` が `NEW_ID_*` の台を冷えた起動にするのは、振った直後（世代 0）だけ。その後に書いた世代があれば（FULL に戻ったときなど）戻す。
  デバイスは知らせの中で `TestComputerWiring.attach`（起動しない）でつなぐ
  - 追記（#129）: `CaseWiring.attach` になった。後から読み込まれたデバイスは、登録表の知らせで tick の終わりにつなぐ（ADR 0129）
- `ServerMachines`: 順番待ちを tick の始めに回す。チャンクが FULL に戻ったら（チケットの段階が 33 以下に上がった。`fullStatus` はチケットの段階から
  その場で決まる）、次の tick の終わりに順番待ちに入れる。ただし `onLoad` の済んでいないケース（ディスクから読み込んで FULL になったばかりのチャンク。`onLoad` は次の tick の
  ブロックエンティティの処理で来る）は入れない（`claim` の前に順番が来ると、ID がないとして冷えた起動になる。#653）。そのケースは `onLoad` が入れる。
  claim が `owner.bin` の読みを待っている台（#869）も同じ理由で入れず、`onLoad` も順番待ちの印だけを立てて offer は確定してからにする（確定のときにチャンクが FULL なら入れる。ADR 0084 の「読みの要る claim の待ち」）。アンロード・FULL でなくなった・停止の取り出しは、復元の途中の台を飛ばす（NBT は前の世代と電源の状態を
  指したまま。外すと復元を取り消し、次に読み込んだときに戻し直す）。数え口（`Stats`）に戻した数・冷えた起動の数を足す
  - 追記（#785）: 順番待ち（`RestoreQueue.tick`）は、始める処理（`Starter`。`CaseBlockEntity.startRestore` → `ComputerCase.startRestore`）が
    投げても、残りの台を始める（ADR 0044 と同じ考え方）。1台ずつ `try` で包み、例外はログに出して捨てる。JVM の致命的なエラー（`isFatal`。
    `StackOverflowError` 以外の `VirtualMachineError`）は捨てずに投げ、その tick にまだ始めていない台を、積んだ時刻（書き込み待ちの長さの起点）の
    まま列に戻す（投げた台は途中まで始めたので戻さない。始める処理の中で積み直された台は上書きしない）。tick の戻り値（始めた台数）には投げた台も数える（上限の枠は使った）。
    - **投げた台は積み直さない。** 同期の経路（ソースがない・受け付けない）で `RestoreReady.onReady` が投げたときは、マシンはもう起動していて
      `isRestorePending` は偽なので、積み直しても何もしない。`ComputerCase.startRestore` の前（`prepareDisks` など）で投げたときは、決まって起きる
      不具合であることが多く、積み直すと毎 tick 上限の枠を食いながら投げ続ける（1,000 台なら TPS を落とす）。間を置いて回数を限るやり直しは、
      状態と費用のわりに得るものが少ない。後者の台は、表示は RUNNING（`beginRestore` のまま）、マシンなし、`isRestorePending` が真で残る。
      自動保存・アンロードの取り出しはマシンのある台だけを選ぶので対象外で、`PoweredOn` は真のまま NBT に書かれ、次の読み込みでもう一度復元される。
      電源ボタン（RUNNING なので切る）・アンロード（`chunkUnloaded` が印を下ろす）・FULL でなくなる（`chunkDemoted`）で抜けられる
      - 追記（#808）: 「表示は RUNNING、マシンなし」のまま残さないようにした。後者の台は印を下ろして ERROR にする（下の #808 の追記）
    - ログ: 列全体で、投げた場所（`Machine` と同じ規則。種類・例外のクラス・標準ライブラリを除くスタックの上3段。`hostFailureSite`）ごとに最初の
      1回だけ WARNING とスタックトレースにし、同じ場所の繰り返しは DEBUG（スタックトレースなし）。覚える場所は 64 個まで（`MachineScheduler` と同じ値）。
      超えたら、スタックトレースなしの WARNING を1回出し、以後の新しい場所は DEBUG。`clear`（サーバーの開始・停止）で記録を消すので、サーバーの起動ごとに
      最初の WARNING がまた出る。ロガーは `kibicomputers.persist`。ログに出す処理が投げても捨てる（致命的なエラーは投げる）
    - ログの台の書き方: `RestoreQueue` のコンストラクターに渡す `describe` で書く。接続層（`ServerMachines`）はディメンション・位置・ID
      （`MachineOwner.toString` と `currentIdentity`）を渡す（`BlockEntity` の `toString` は位置を含まず、どの台が残ったか分からないため）。
      `describe` が投げたら `toString`、それも投げたらクラス名にする。台を書いた WARNING を省いた台（同じ場所の繰り返し・場所の上限の後の新しい場所・
      ログに出す処理が投げた台）があれば、投げた台数・詳しい WARNING の数・省いた台の内訳を書いた WARNING（数の報告）を足す（1,000 台が同じ場所で
      投げたとき、既定のログレベルでも何台が残ったか分かる。台の特定は DEBUG）。数の報告は時間で間引く: まだ出していなければすぐ1本、以後は前の1本から
      1分過ぎるまで足し合わせて待ち、過ぎた tick（列が空でも）でまとめて出す。`clear` は待たずに残りを出す。tick ごとに1本にすると、本数が
      台数 ÷ `restoresPerTick`（下限の 1 なら1台ごとに1本）になり、チャンクが少しずつ読み込まれるときも投げた台のある tick ごとに出るため
  - 追記（#808）: 始める処理が途中で投げた台は、表示を RUNNING のまま残さず、ERROR（`ComputerError.UNAVAILABLE`。GUI は「起動できない」）にする。
    `PoweredOn` は真のまま（表の「マシンを作れなかった → 変えない」。`poweredOnChanged` も呼ばない）なので、次の読み込みで復元し直す。
    電源を切る形（`setPoweredOn(false)`）・CRASHED にする形は取らない（#677 と同じく、接続層の一時的な不具合で台が止まったままになるため）。
    `ComputerStatus`・`ComputerError` は保存しないので、保存形式は変わらない
    - `ComputerCase.load`（`turnOn`・`startRestore` の共通）で `MachineSlot.load` が投げたら、UNAVAILABLE にして投げ直す。
      `MachineSlot.load` が握って `null` にするのは、確かめた後に `MachineManager` が閉じたことによる `IllegalStateException` だけにする
      （閉じていなければ、マシンのコンストラクターの `check`・`error` などが投げたものなので投げ直す。握ったままだとどこにもログが出ないため）。JVM の致命的なエラー（`isFatal`）は状態を触らずにそのまま投げる。
      `startRestore` は `load` の前に印を下ろすので、順番待ちも抜けている
    - `ComputerCase.startRestore` の前の用意（1.21.1 の `CaseBlockEntity.startRestore` の `prepareDisks`・`MachineSpecs.configOf` など）が投げたら、
      `finally` で、まだ順番待ちなら `ComputerCase.abandonRestore`（印を下ろして UNAVAILABLE にする。順番待ちでなければ何もしない）を呼ぶ。
      `ComputerCase.startRestore` は順番待ちなら必ず最初に印を下ろすので、`finally` で印が残っていれば前の用意で投げたと分かる。
      同じ `finally` で、マシンがなければデバイスを外す。例外はどちらも `RestoreQueue.tick` に返し、場所ごとに間引いたログに任せる
      （ケース・接続層ではログに出さない）。積み直さない（#785 のとおり）
    - 抜け道が変わる: ERROR なので、電源ボタンは切るのでなく起動し直し（`turnOn`）になる（RUNNING でないので `prepareDisks` を呼ぶ。決まって投げる
      不具合なら、ボタンでも起動できず投げる）。電源を切りたければ、不具合が直った後に起動してから切る。アンロード・FULL でなくなる→戻る・読み込み直しで
      `beginRestore` がまた順番待ちに入れる（出来事ごとに1回で、tick ごとには回らない）
    - 数え口: `ServerMachines.recordRestoreStart` は `ComputerCase.startRestore` の前で数えるので、その中の `load` が投げた台は「始めた」だけ増え、
      「終わった」は来ない（失敗の経路だけ数が合わない。位置は動かさない）

- 追記（#661）: ケースの NBT に文字列タグ `BootLanguage` を足した（既に決まった形の中の小さな追加）。中身は OS の既定の言語の POSIX の形
  （`ja_JP.UTF-8` など。init に渡す `LANG` の値そのもの）。言語がなければ書かない。読み込みで `BootLanguage.isValid` に合わないもの・
  文字列でないものは捨てる（言語なし＝英語）。タグのない古いセーブも言語なし。`startRestore` はこの値を復元の求めの `BootConfig` に入れるので、
  戻したマシンの再起動と、冷えた起動に落ちたときも同じ言語で起動する。スナップショット・世代ファイルの中身は変えない（動いているプロセスの
  `LANG` は `Process.env` として既に保存の対象）。決め方は ADR 0661

## 比べた案

- **B. 電源の状態を保存データ（世代のファイル）の側に持つ**: 電源を切っただけで世代を書く必要があり、書き込みの失敗・欠番で電源の状態が巻き戻る。NBT なら `setChanged` で済む
- **C. 状態を持たず、ID と世代があれば戻す**: 電源を切った台も次の読み込みで動き出す（切った後に書いた世代が残る）。切ったときにディレクトリを消すと、運んだ BE の写しと区別できない
- **D. 前段と後段を分けず、ロックの中で表を作りながら戻す**: 失敗したときに表が半端に残り、冷えた起動にできない（CRASHED にするしかない）。モジュールの読み込み・ファイルシステムの I/O をロックの中でしない規則（ADR 0052）にも反する

## 失う場面

- **電源を切った直後に落ちた**: `PoweredOn` が偽になったチャンクの NBT がディスクに行く前にクラッシュすると、前の NBT（真）と前の世代が残り、次に読み込んだときに電源を切る前の状態に戻る。
  電源ボタンは `setChanged` するだけで、すぐには書かない（チャンクの保存を待つ）。プレイヤーがもう一度切ればよい
- 戻した直後の画面は、OS が描き直すまで空（画面の中身は保存しない。描き直しの合図は #87）
- 止まっていた間の時間のイベントは出さない（#87）
  - 追記（#87）: 後段の成功の経路（`completeRestore`。RUNNING にした後、RESTORED の知らせを積む前、同じロックの中）で `restored` イベント（値は実時間・ゲーム内時間の飛び）を出すようにした。冷えた起動・取り消し・CRASHED では出さない。起きたプロセスは知らせの受け手が返るまで動かないので、標準 OS の `sh`・`nano` は画面をつないだ後で描き直す（ADR 0087）

## コスト

- メインスレッド: 順番待ちを見る（書き込みの終わりは待たずに見る）・マシンを作る・知らせでデバイスをつなぐだけ。読み・復号・コンパイル・インスタンスの作り直しは起動用のスレッド
- 読み込んだ台が多いときは tick ごとの上限（仮 16 台。`MachineSaveConfig.restoresPerTick`）で均す。モジュールのコンパイルは `ProgramCache` で同じモジュールを1回にする（サーバー全体）
- コンパイルを待つ台は、起動用のスレッドを持たない（#577）。待っている台が多くても、ほかの台の起動・復元・冷えた起動は起動用のスレッドの本数で進む。待つ間のヒープは台ごとに圧縮のままの写し（標準 OS の 1 台で約 6.4 KB）だけで（前段が終われば残らない。#587）、復号（区画の展開。約 93 KB）は読み込みが終わってから起動用のスレッドで行う。相乗りした台の続きは読み込みの完了でまとめて積まれるが、起動用のスレッドの本数で均される

## 申し送り

- 戻したことを画面・プロセスに知らせる（再描画・止まっていた時間）: #87
  - 追記（#87）: ADR 0087。「接続が切れた」は #164・#174・#175 に申し送った。画面の中身の保存は #630
- 1.20.1 への移植: #224
- 仮の値（`restoresPerTick`・読み込みが混んだときのやり直しの上限 60 秒）の確定: #251
