# 1199: ホストのファイルの守り（ディスクの FS の原則と、今の実装の場所）

- 状態: 採用
- Issue: #1199（task。ADR だけで、コードは変えない）。前提: ADR 0051（VFS の中核）、0052（ホストのディレクトリのディスク FS）、0124（内蔵ディスクの識別子と置き場所）
- 出どころ: 設計書 `docs/design/stage1-basic-os.md` の「決定 13　横断の決まり」の「ホストのファイルの守り」（2026-12-05 オーナー承認。#1181）。決まっているのは「1 つの ADR の原則としてまとめる」「今の実装を確かめて書く」の 2 つで、この ADR は決め直さない
- 後続: #1225（Windows のジャンクション）、#1226（`fd_sync` の費用）、#146（外部での変更の残り）、#204（アップロードの 1 ファイルの上限）、#224（1.20.1 への移植）、#251（仮の値の確定）
- 番号は Issue 番号にそろえている
- 追記（#1268）: 項目 6 の燃料の量と払い方（`CALL_FUEL`・`BYTES_PER_FUEL` はなくなった。fsync は失敗しても払う）を変えた。今の決まりは設計書（`docs/design/resources.md`）の「ホスト関数の費用と、1 回の上限」
- 追記（#1280）: 項目 6 の「守れている」は、ディレクトリの列挙とパスの深さを見落としていた。ホストに頼んだ量で燃料を払い、ディスクのパスを 128 段までにした。今の決まりは上と同じ節と、`docs/design/kibi-abi.md` の 5 節

## 決めたこと（要約）

- ディスクの FS（`DiskFileSystem`。ホストのフォルダが正で、キャッシュなし、書いたらその場で書く。ADR 0052 の方針はオーナーの回答で決まっていて変えない）について、ホストのファイルを守る原則を下の 7 項目にまとめ、項目ごとに今の実装の場所とテストを書く
- 守れていないものは、この ADR では直さずに Issue にした（#1225、#1226）。外部での変更の残りは既存の #146 のまま
- 対象は `core` のディスクの FS と、1.21.1 の置き場（`WorldDisks`。`<world>/kibicomputers/disks/<id>/`）。1.20.1 にはまだディスクがない（移植は #224）

## 脅威の前提

- **ゲスト（プレイヤーが動かす WASM）は信用しない。** ゲストの操作だけでディスクのフォルダの外に触れたり、サーバーを止めたりできてはならない
- **ホストのファイルシステムに触れる人（サーバーの管理者・外部のプログラム）は信用する。** 管理者がフォルダの中に置いたものは、ゲストに見せ方を誤らない範囲で守る（外へ出す道にならない）が、管理者の操作そのものとの排他はしない（CC と同じ。ADR 0052）
- **ゲストはリンクを作れない。** p1 の `path_symlink`・`path_link` は `NOTSUP`（`WasiP1Path.symlink`・`link`）、p2 の `symlink-at`・`link-at` は `unsupported`、`readlink-at` は `invalid`（`WasiP2Fs`。ADR 0051）。したがって、ホスト側のリンク・外部での変更は、どれも管理者か外部のプログラムが置いたものに当たる

## 7 項目

ファイルは `core/src/main/kotlin/pro/ikili/kibicomputers/core/` からの相対、テストは `core/src/test/kotlin/pro/ikili/kibicomputers/core/` からの相対。

| 項目 | 原則 | 今の実装 | テスト | 状態 |
| --- | --- | --- | --- | --- |
| 1. パスの抜け出し | ゲストのパスは、文字列としても、ホストのリンクをたどっても、ディスクのフォルダの外を指さない | `kernel/vfs/VfsPath.kt`（正規化済みで `..` を含まない。`walk`、名前 `MAX_NAME_BYTES` = 255・パス `MAX_PATH_BYTES` = 4096 バイト）、`kernel/vfs/DiskNames.kt` の `isValid`（`/`・`\`・`:` などを落とす）、`kernel/vfs/DiskFileSystem.kt` の `resolve`（根から 1 段ずつ `pickVisible` で確かめる）、`computer/DiskStore.kt` の `isValidId`・`directoryOf`（識別子は正規の小文字の UUID だけ。ADR 0124） | `kernel/vfs/VfsPathTest`（`beneathはbaseの外へ出さない`・`おかしなパスはエラー`）、`computer/DiskStoreTest`（`形の正しくない識別子はディレクトリを指さない`・`ディレクトリは根の直下`）、`kernel/vfs/DiskFileSystemTest`（`シンボリックリンクは見せず、辿って外へ出られない`） | 文字列としては守れている。リンクは項目 3 |
| 2. Windows の予約名 | どの OS のサーバーでも同じ名前の規則にし、Windows で使えない名前・別名に当たる名前は、作らせず、見せない | `kernel/vfs/DiskNames.kt` の `isValid`（予約名・使えない文字・末尾の `.`・空白）・`looksLikeShortName`（8.3 の形。#433）。`DiskFileSystem` の `visibleAttrs`（見せない）と作成・名前の変更の先の確かめ（`INVAL`）。ADR 0052 の「名前」 | `kernel/vfs/DiskFileSystemTest`（`Windowsで使えない名前はどのOSでもINVALで、引くとNOENT`・`外から置かれた使えない名前は一覧に出ない`・`Windowsの特殊な名前と8点3形式の短い名前の形は、どのOSでも使えない`・`Windowsの8点3形式の別名では引けず、作れない`） | 守れている |
| 3. ホスト側で作られたリンク | 普通のファイル・ディレクトリ以外のもの（シンボリックリンク、ジャンクション、デバイスなど）は無いものとして扱い、たどらず、数えない | `kernel/vfs/DiskFileSystem.kt` の `isShown`（`NOFOLLOW_LINKS` で読んだ属性のうち、`isOther` でない `isRegularFile` か `isDirectory` だけを通す。#1225）を、`attrsOf`（`visibleAttrs` から使う。根だけはディレクトリなら通す）と `countHost`（マウントのときの数え直し）の両方が使う。開くときの `FileChannel.open` の `NOFOLLOW_LINKS`（`openChannel`） | `kernel/vfs/DiskFileSystemTest`（`シンボリックリンクは見せず、辿って外へ出られない`・`大文字小文字だけ違う名前の先がシンボリックリンクなら、見せるほうを選ぶ`・`マウントのときの数え直しは、シンボリックリンクの先を数えない（#607）`・`大文字小文字だけ違う名前の先がシンボリックリンクなら、数え直しは見せるほうを数える（#607）`）。シンボリックリンクのテストは、シンボリックリンクを作れるホストだけで回る（CI は ubuntu。Windows では `assumeTrue` で飛ぶ）。ジャンクション（#1225）は `ジャンクションは見せず、辿って外へ出られない（#1225）`・`マウントのときの数え直しは、ジャンクションの先を数えない（#1225）`・`祖先を指すジャンクションがあっても、数え直しは潜り続けない（#1225）` ほか 3 本で、`mklink /J` を作れる Windows だけで回る（CI では飛ぶ） | 守れている（#1225 で直した。代償として、OneDrive などのほかの reparse point のディレクトリも見えない。ADR 0052） |
| 4. 外部での変更（#146） | ホストのファイルが正。外で書いたものはすぐ見え、開いたままの fd からも新しい中身が見える。外で消されたものは `STALE` | `kernel/vfs/DiskFileSystem.kt` の `identityOf`・`sameFile`・`refresh`（開いたままのものを使う前に、POSIX は `fileKey`、Windows は作成時刻と大きさで置き換えを見分けて開き直す）。`FileChannel` は削除の共有付きで開く（外で置き換え・削除ができる）。使用量はマウントのときに数え直し、減らす操作は 0 で止める（#607） | `kernel/vfs/DiskFileSystemTest`（`書いたものはすぐホストに見え、外で書いたものもすぐ見える`・`開いたままでも外での書き換えが見え、外で消すとSTALE`・`開いたままのファイルを外で消す・置き換えることができる`・`マウントのときに数え直し、外で上限を超えて置かれていても読める`・`外で書き足して使用量が容量を超えても、usageの空きは0で止まる`・`数えていないファイルを縮めても、使用量は0未満にならない（#607）` ほか #607 の 0 で止める 4 本） | **一部。** 中身の反映は済み。残り（使用量がマウントまで数え直されない、Windows のトンネリングで見分けられない置き換え。ADR 0052）は #146 |
| 5. 1 ファイルの大きさの上限 | 1 ファイルの上限は置かず、ディスクの容量（バイトと項目の数）で縛る。外で容量を超えて置かれたものも読める | `kernel/vfs/DiskFileSystem.kt` の `writeAt`（入る分だけの短い書き込み、1 バイトも入らなければ `NOSPC`。位置のあふれは `FBIG`）・`allocate`・`setSize`・作成（`NOSPC`）。容量は `DiskQuota`（ティアで 1〜8 MiB、`creative_storage` は 64 MiB。仮の値。ADR 0124）。実行ファイルだけは別に `MachineLimits.MAX_EXECUTABLE_BYTES`（16 MiB。`kernel/Machine.kt` の実行ファイルの読み込みが `FBIG`）、inittab は 8 KiB | `kernel/vfs/DiskFileSystemTest`（`容量は中身と項目ごとの分で数え、超えると短い書き込みとNOSPC`・`マウントのときに数え直し、外で上限を超えて置かれていても読める`・`容量を下げた後に開いたディスクは、読む・消す・縮める・上書きができ、増やす書き込みと作成だけを断る`）、`kernel/InitTest`（`inittabが8KiBを超えたら、FBIGと書いて既定のbin_shで動く`） | 守れている（容量で縛る）。アップロードの 1 ファイルの上限は別の話で #204 |
| 6. 書き込みの頻度 | 専用の頻度の制限は置かず、燃料で払わせる。1 つのディスクの I/O は 1 本ずつにする | 燃料: 呼び出しごとに `WasiP1Fd.CALL_FUEL`（100）、読み書き `BYTES_PER_FUEL`（64 バイト）ごとに 1（`wasi/p1/WasiP1.kt`・`WasiP1Fd.kt`、p2 は `wasi/p2/WasiP2.kt`・`WasiP2Fs.kt`。仮の値。確定は #251）。ホストの fsync（`force(true)`）をした `fd_sync`・`fd_datasync`・p2 の `sync`・`sync-data` には、加えて `WasiP1Fd.SYNC_FUEL`（250,000。仮の値。#1226。`FileSystem.sync` が書き出したかを返し、WASI の層がリースのロックを放した後に引く）。I/O はディスクごとのリースの `ReentrantLock` で直列（`kernel/vfs/HostFiles.kt` の `HostDiskLeases`。ADR 0052） | sync の燃料は `wasi/p1/WasiP1FdTest`（`ホストのディスクのファイルのfd_syncとfd_datasyncは重い燃料を払い、…（#1226）`）と `wasi/p2/WasiP2StreamTest`（`ホストのディスクのファイルのsyncとsync-dataは重い燃料を払い、…（#1226）`）。ほかの燃料の値の専用のテストはない。直列は `kernel/vfs/DiskFileSystemTest`（`追記とallocateは不可分で、allocateは縮めない`） | 守れている（#1226 で sync に fsync に見合う燃料を払わせた。普通の書き込みはページキャッシュに吸われて軽い） |
| 7. 同じ ID のディスクの複製（ADR 0124） | 防がない。2 台で同時に使えば、後から開いた側が勝ち、古い側の操作は `IO`。取り消された開き手は世代を進めない | `kernel/vfs/HostFiles.kt` の `HostDiskLeases.acquire`（`toRealPath` したフォルダごとに 1 つのリースと世代）、`DiskFileSystem.open`（世代を進める）。ADR 0052 の「排他とリース」、ADR 0124 の「同じ識別子のアイテムが2つあるとき」 | `kernel/vfs/DiskFileSystemTest`（`同じディレクトリを開き直すと古いほうはIOになり、revokeの後もIO`・`取り消された開き手は世代を進めず、今の持ち主を締め出さず、取った分を返す`） | 守れている |

## 確かめたこと

- **Windows のジャンクション**（#1225）: 手元の Windows（JDK 25.0.3）で `mklink /J disk\j outside`（管理者権限は要らない）で作ったジャンクションを `Files.readAttributes(..., NOFOLLOW_LINKS)` で読むと、`isDirectory=true`・`isRegularFile=false`・`isSymbolicLink=false`・`isOther=true` で、その先の `j\secret` は普通のファイルとして読めた。`attrsOf` は `isRegularFile || isDirectory` で通すので、引くとき・一覧・マウントのときの数え直しの 3 か所がジャンクションをディレクトリとして見せ、ゲストはディスクのフォルダの外を読み書きできる。祖先を指すジャンクションなら、数え直しがパスの長さの限界まで潜る。置けるのは管理者だけだが、ADR 0052 の「途中にリンクを置かれても外へ出ない」に反する。ADR 0052 と `DiskFileSystem` の KDoc の「ジャンクションは無いものとして扱う」は、当時の実装では成り立っていなかった。#1225 で、`isOther` のものを見せない判定（`isShown`）を 3 か所にそろえて直した（根は対象外。下の「ディスクの根はリンクをたどる」）
- **`fd_sync`**（#1226）: `WasiP1Fd.sync` → `Vfs.sync` → `DiskFileSystem.sync` → `FileChannel.force(true)`。燃料は呼び出しの 100 だけ。燃料の多い CPU（1 tick あたり 4,000,000）なら、理屈の上では 1 tick に数万回呼べる。ホストの I/O の間、そのスレッドは実行の許可（`PermitPool`）を持ったまま（ADR 0052）なので、fsync を繰り返す数台で許可を占め、ほかの台の計算を待たせうる。1,000 台の目標に関わる。#1226 で、ホストへ書き出した sync に `SYNC_FUEL`（250,000）を加えて引くようにした（値の根拠と、間引きを採らなかった理由は ADR 0052 の「追記（#1226）」）
- **ディスクの根はリンクをたどる**（意図した動き）: `DiskFileSystem.open` は根を `toRealPath` する。管理者が `disks/` や `<id>/` を別のドライブへのリンクにしても動く。リースもこの実際のパスを鍵にするので、2 つの ID が同じ場所を指せば、排他も 1 つになる
- 名前の規則・置き換えの見分け・リースは、ADR 0052・0124 の記述と実装が合っていた

## 対象外（防がない）

- **ハードリンク・Linux の bind mount**: `NOFOLLOW_LINKS` では見分けられず、普通のファイル・ディレクトリに見える。作れるのはホスト側の人だけ（ゲストは `path_link`・`link-at` を使えない）なので防がない
- **途中の段の差し替え（TOCTOU）**: パスは根から 1 段ずつ確かめるが、確かめた後の `Files.newDirectoryStream`・`Files.move`・`FileChannel.open` はホストのフルパスを渡し、`NOFOLLOW_LINKS` が効くのは最後の段だけ。確かめてから使うまでの間に、途中の段をリンクに差し替えられると外へ出うる。差し替えられるのはホスト側の人だけなので防がない（ゲストの操作では起きない）
- **外のプログラムとの排他**: 属性を読んでから読み書きするまでの間に外で置き換えられると、その 1 回は古いファイルに対して行われる（ADR 0052。CC と同じ）
- **ディスク以外のホストのファイル**（保存の世代ファイル、コンフィグなど）: ゲストはパスで触れないので、この ADR の対象にしない
- **保存とディスクの食い違い**（ディスクはその場で書き、プロセスは保存した世代に戻る）: 決定 13 の別の項目で、この ADR では扱わない

## 採らなかったもの

- **この ADR でジャンクションと `fd_sync` を直す**: #1199 の「守れていないものは直さずに Issue にする」に従った。ジャンクションの直し（`isOther` のものを見せない）は、Windows の OneDrive などの別の reparse point のディレクトリも見えなくなる代償があり、直しの Issue で決める（#1225 で、代償を受け入れて直した。ADR 0052）。`fd_sync` は #1226 で、燃料で払わせる形に直した（この表の項目 6 の原則のまま。頻度の上限は足していない）
- **1 ファイルの大きさの上限を別に置く**: 容量で縛れば足り、外で置かれた大きなファイルも読めるほうが「ホストのファイルが正」（ADR 0052）に合う。実行ファイルだけは読み込みでメモリに載せるので別の上限がある
