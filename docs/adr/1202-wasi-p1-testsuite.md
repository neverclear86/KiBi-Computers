# 1202: WASI p1 の準拠を、公開の wasi-testsuite で確かめる

- 状態: 採用
- Issue: #1202（task。基盤の設計レビューの Q11）。ABI の 2 件は 2026-12-24 のオーナーの回答
- 前提: ADR 0051（VFS）、0058（fd 表）、0070（p1 の `fd_*`）、0071（p1 の `path_*`）、0332（`PWD`）、1183（意味は 1 つ）
- 番号は Issue 番号にそろえている

## 背景

p1 のテストは自作だけだった。実装とテストが同じ人の同じ読み方で書かれるので、仕様の読み違いは両方を通る。実際に、自作の `fd_wasi.c` は、閉じた番号への `fd_renumber` が成功することを正解にしていた（wasi-testsuite は `BADF` を求める）。

## 決定

1. **公開の wasi-testsuite の p1 のビルド済み（AssemblyScript・C・Rust の 72 本）を、`:core:test` で必ず全部動かす。** 自作のテストは、テスト集の薄い所（`poll_oneoff` の誤りの返し方など）を補う。
2. 版はコミットと SHA-256 で固定し（`gradle/wasi-testsuite.properties`）、Gradle が取得する。バイナリはリポジトリに入れない。
3. 本番と同じ `Machine.exec` を通す（燃料の挿入・待機点への変換・読み込みの上限がかかる）。T2 の約束は「段1 の変換で動く」なので、`WasiP1Driver` を直に動かす形では確かめたことにならない。
4. 通らないものは `KnownDifferences` に、テスト名・理由・決めた ADR か Issue を並べる。一覧にない失敗と、一覧にあるのに通ったものの、どちらでも落とす。テストを通すために、`PWD`・`sock_*` の errno・リンク・権利・preopen の動きは変えない。
5. ABI を 2 つ、テスト集に合わせる。

| 操作 | 前 | 今 |
| --- | --- | --- |
| `fd_renumber(from, to)` で `to` が閉じている | `from` を `to` に移して成功 | `BADF`。fd 表も参照の数も変えない |
| `path_open` で `TRUNC` あり、`FD_WRITE` なし | `INVAL` | 中身を空にして開く。その fd では書けない（`BADF`） |

- `renumber` の確かめはカーネルの `FdTable.renumber` に置く（使うのは p1 の `fd_renumber` だけ）。`dup2`（`kibi:io/fd` の `dup-to`）は、閉じた番号へも複製できるまま。
- `TRUNC` は `Vfs.open` で直すので、p2 の `open-at` も同じになる（ADR 1183）。**読み取り専用のマウントは、書く権利を求めない `TRUNC` でも、開く前に `ROFS`** にする。マウントだけが読み取り専用のファイルシステムでは、切り詰めを断る所がここしかない。
- 書く権利なしの `APPEND` は `INVAL`、ディレクトリへの `TRUNC` は `ISDIR` のまま。

今の決まりは `docs/syscalls/{ja,en}/wasi-p1.md`（振る舞い）と `docs/design/stage1-basic-os.md` の決定 2「T2 の確かめ方」（確かめ方）。

## 採らなかったもの

- 付属の Python の実行器: カーネルを外から動かす口が要り、CI の道具も増える。JSON の指定は 5 項目だけなので、テストの中で読む。
- 既知の差を、p1 と p2・p3 の差の表（ADR 1183）の ID で引く: あの表は層どうしの差で、p1 の実装とテスト集の差（リンク・`sock_*`・権利）に当たる行がない。テスト名で引く。
- PR では代表だけを動かす: 全部でも 1 分に収まる見込みなので、絞る仕組みを先に作らない。

## 読むときの注意

- `dangling_symlink`・`symlink_loop`・`fd_fdstat_set_rights` は、機能がないと途中で抜けて通る。通ったことは、対応していることを意味しない。
- `truncation_rights` は、`TRUNC` の後の `fd_fdstat_set_rights` で落ちるので既知の差に残る。`TRUNC` の決まりを守るのは自作のテスト（`VfsTest`・`DiskFileSystemTest`・`WasiP1PathTest`・`WasiP2StreamTest`）。
- 既知の差は名前だけで照合するので、別の理由の失敗に変わっても落ちない。
