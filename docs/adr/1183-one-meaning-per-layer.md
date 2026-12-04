# 1183: 意味は 1 つ、表し方は層ごと（p1・p2・p3）

- 状態: 採用
- Issue: #1183（task。Epic #259）。出どころは設計書 `docs/design/stage1-basic-os.md` の決定 5・原則 G9（2026-12-05 オーナー承認。#1181）
- 前提: ADR 0054（`/dev`。fd とパスで種類が違う）、0073（`kibi:*` の WIT）、0264（Canonical ABI）、0267（`wasi:*` の p2 のホスト）、0616（Component Model の層の検査の順）、0685（`kibi:*` の p2）、0757（p2 の待機点）、0777（`kibi:computer/memory` の p2）
- 後続: #1202（p1 の準拠テストの「既知の差」。この ADR の差の表と対にする）、#1216（二重に持っている実装を 1 つにする）、#266・#268・#269（p3 と p2 の保存。ステージ2）
- 番号は Issue 番号にそろえている

## 背景

p1 と p2 の「同じ意味」を合わせる後追いが続いた（#760 の `PWD` → #794 の型のテスト → #795 の確認事項の取り下げ → #816 の `memory.commit` の `ptr` → #865 の descriptor の種類 → #885 の `metadata-hash`）。どれも「p2 が p1 と違って見える」を個別に直したもので、どちらに合わせるのか、どの差は残してよいのかが書かれていなかった。設計書の 3.8 の「ほころび」と 5 節の「後追いの連鎖」に挙げたもの。

## 決定

設計書の決定 5 のとおり。

1. **同じ操作は、p1・p2・p3 で同じカーネルの関数を通る。結果は、それぞれの仕様の言葉（errno・`error-code`・stream のエラー）に写す。**
2. **WASI の仕様が決めている差は、仕様に従う。** その差は syscall の文書の表（`docs/syscalls/{ja,en}/p2-p3.md` の「p1 との差」）に理由と一緒に書き、準拠テストの「既知の差」の一覧（#1202）と対にする。
3. **`kibi:*` は全層で同じ。** 同じ WIT・同じ `error-code` の表（`KibiErrors`。p1 の errno = 判別子 + 1）・同じ意味。層ごとに違うのは、ハンドルの持ち方（p1 は fd、p2 は resource）と待ち方（p1 は `poll_oneoff`、p2 は `*-poll` の pollable、p3 は async）だけで、そのために生じる差も表に書く。
4. **標準 OS は p1 のまま**（p2 は状態を保存できないため。#269）。**p3 と #269 はステージ2 で一緒に設計する。** この ADR は p3 の形（waitable-set への写し方など）を決めない。

### 「同じカーネルの関数」の例

今のコードで、p1 と p2 が同じ関数を通っているもの（これに合わせる）:

| 操作 | 共有している関数 | p1 | p2 |
| --- | --- | --- | --- |
| fd・descriptor の種類 | `kernel/fd` の `descriptorFileType`（#865） | `fd_fdstat_get`・`fd_filestat_get` | `descriptor.get-type`・`stat` |
| そろったかの判定 | `FdIo.pollEntryLocked` | `poll_oneoff` の `FD_READ`・`FD_WRITE` | stream・`*-poll` の pollable |
| 環境変数の `PWD` | `WasiP1Basic.p1Environment`（#760） | `environ_*` | `get-environment` |
| 新しいハンドルの置き場と検査の順 | `HandlePlacement`（`INVAL` → `NFILE` → `MFILE`。ADR 0685） | fd 表 | `HostResourceTable` |
| `kibi:*` の本体 | `wasi/kibi/Kibi*` | `WasiP1Kibi*` | `KibiP2*` |
| パスの操作・ディレクトリの読み出し | `Vfs` の `open`・`createDirectory`・`rename`・`readDirectory` など | `path_*`・`fd_readdir` | `open-at` など・`read-directory` |

### 差を見つけたときの扱い

p1 と p2・p3 で見え方の違うものを見つけたら、次のどれかに分け、差の表に行を足す（ID は変えない。#1202 の一覧はこの ID で引く）。

| 分類 | 中身 | 扱い |
| --- | --- | --- |
| 仕様 | WASI・Canonical ABI・WIT の約束が決めるもの（エラーの case が少ない、エラーを返す道がない、lift でトラップ、など） | 仕様に従い、表に書いて残す |
| 層の作り | ハンドルの持ち方・待ち方が層ごとに違うために生じるもの | 表に書いて残す。p2・p3 の側の形はエージェントが決めて ADR に残してよい（2026-11-05 の回答。ADR 0685 の「委任の範囲」） |
| 実装の選択 | 上限などの仮の値と、仕様が許す範囲でホストが選んだ方式 | 表に書く。値をそろえるかは #251 で、方式をそろえるかは決めた ADR で決める |
| 実装が 2 つ | 今は差がないが、同じ操作のロジックを層ごとに 2 か所に持っている | 表に書き、1 つにまとめる Issue を立てる |
| 未実装 | まだ作っていないもの | 表に書き、Issue を指す |
| 直した | 上のどれにも当たらない差で、p2・p3 を p1 にそろえたもの | 経緯として表に残す |

- 上のどれにも当たらない差は、**p2・p3 を p1 にそろえる**（p1 の ABI はオーナーが決めたもの。#73・#74・#75）。そろえるのはエージェントの判断でよい（委任の範囲）。
- **p1 の側を変えないとそろわない差**は、システムコールの ABI に当たるので、人に聞いて止まる（AGENTS.md の 1）。
- ADR 0054 の「fd とパスで種類が違う」「ABI 層は `/dev` を知らない」は、層の差ではなく、全層で同じ規則。表には載せない（#865・#885 の根拠）。

### 置き場所

- 差の表は `docs/syscalls/{ja,en}/p2-p3.md` の「p1 との差」。`SyscallDocTest` が、行があること、ID が重ならないこと、分類が上の 6 つのどれかであること、日本語と英語で ID の集合と各 ID の分類が同じことを確かめる。
- 同じページの errno → `wasi:filesystem` の `error-code` の表は、`WasiP2Errors.TABLE` とちょうど一致することを `SyscallDocTest` が確かめる（差のうち、コードで守れる部分）。
- 差の表を正とする。ADR 0685 の「既知の違い」、ADR 0267 の「カーネルへの写し方」の各節（差が散らばっている）、`kibi-abi.md` の「Component Model の層（p2）との違い」は、経緯としてそのまま残す。ADR 0267 と 0685 には、表を正とする追記を入れた。

## 調べて見つけたもの

表を作るときに、p1 と p2 の層を突き合わせた（`WasiP1Fd`・`WasiP1Path`・`WasiP1Poll`・`WasiP1Basic` と `WasiP2Fs`・`WasiP2Io`・`WasiP2Cli`）。

- 直すべき振る舞いの差が 1 つあった: ファイル以外の descriptor（`open-at` で開いた `/dev/tty`・`/dev/device/<address>`）への `sync`・`set-size`・`set-times`・`advise`・`read`・`write` は、p1 が `INVAL`・`NOTSUP`・`SPIPE` を返すのに、p2 はどれも `bad-descriptor` になる（`WasiP2Errors.TABLE` で写せば `invalid`・`unsupported`・`invalid-seek` になるので、`d-errno-narrowing` では説明できない）。ADR の方針では p2 を p1 にそろえる差で、このタスクは文書とテストだけなので、表に `d-nonfile-ops`（未実装）として載せ、#1220 で直す。
- 仕様で決まる差のうち、見落としていたものを表に足した: ディレクトリの読み出しで、p1 の `fd_readdir` は `.`・`..` を足し、p2 の `read-directory-entry` は返さない（`d-readdir-dot`）。`kibi:*` 以外の `wasi:*` の resource を作る関数が、表の満杯でエラーを返さずトラップになる差も、仕様ではなくホストの選択として載せた（`d-resource-full-wasi`）。
- 同じ操作のロジックを 2 か所に持っているものが 2 つあった（一時的なタイマーを開いて待つ輪と、基点からパスを辿る `resolve`）。今は差がないが、片方だけ直すと後追いが起きるので、表に「実装が 2 つ」として載せ、#1216 で 1 つにする。
- p1 の側を変えるべき差（ABI に当たるもの）はなかった。

## 状態・負荷

文書とテストだけで、コードの振る舞い・ABI・保存形式・公開 API は変えない。状態も I/O も足さないので、1,000 台規模の負荷には響かない。
