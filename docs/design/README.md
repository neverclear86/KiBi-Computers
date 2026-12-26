# 設計書の索引

今の決まりは、このディレクトリの領域ごとの文書に書く（[foundation-review.md](foundation-review.md) の原則 11。#1281）。一次情報は Issue のまま（読む順は「該当 Issue → 設計書の節 → 親 Epic → `decision` の Issue」）。

## 領域

文書の列の「3.x」「決定 n」は [stage1-basic-os.md](stage1-basic-os.md) の節。

| 領域 | 今の決まりの文書 | 根拠の ADR（主なもの） | 親 Epic |
| --- | --- | --- | --- |
| 実行（プログラムの読み込みと実行、プロセス、待ち） | `execution.md`（まだない）。今は 3.2 の実行、3.3、3.5、3.10 の Endive の版、決定 2〜5 | [0029](../adr/0029-player-wasm-execution.md)・[0329](../adr/0329-p1-asyncify.md)・[1182](../adr/1182-thread-holding-fuel-wait.md)・[1183](../adr/1183-one-meaning-per-layer.md) | #33・#42・#259 |
| 資源（メモリ・スレッド・CPU の分け方、上限と守り、設定） | [resources.md](resources.md) | [0047](../adr/0047-fuel-slice-scheduling.md)・[0048](../adr/0048-memory-total.md)・[0202](../adr/0202-config.md)・[0738](../adr/0738-owner-fair-scheduling.md) | #1342・#201 |
| 保存（保存・復元・電源、台の一生） | [persistence.md](persistence.md) | [0081](../adr/0081-wait-point-save-lifecycle.md)・[0085](../adr/0085-restore-on-load.md)・[1188](../adr/1188-save-power-state-table.md) | #80・#1342 |
| 端末と OS（起動、端末、ファイル、システムコール、標準 OS と Lua） | `terminal-os.md`（まだない）。今は 3.1、3.4（画面の同期を除く。fd 表・パイプ・出力の道を含む）、3.6、3.8、3.11、3.13、決定 6〜8・11〜13 | [0060](../adr/0060-tty.md)・[0073](../adr/0073-kibi-wit.md)・[0101](../adr/0101-shell.md)・[0461](../adr/0461-standard-os-boot-path.md) | #57・#68・#90・#97 |
| デバイスと画面 | [devices-screen.md](devices-screen.md) | [0031](../adr/0031-screen-sync.md)・[0065](../adr/0065-device-model.md)・[0355](../adr/0355-display-device.md)・[1187](../adr/1187-drive-media-path.md) | #62・#119・#134・#152 |
| 検証（確かめ方と進め方） | [verification.md](verification.md) | [1202](../adr/1202-wasi-p1-testsuite.md) | #1 |
| `kibi:*` の ABI（互換の規則、値の形、呼び出しの失敗と上限、端末と前景グループの条件） | [kibi-abi.md](kibi-abi.md) | [1276](../adr/1276-kibi-abi-before-freeze.md)・[0073](../adr/0073-kibi-wit.md) | #68 |

`kibi:*` の ABI は、上の領域をまたぐ。ゲストから見える約束（値の形、デバイスの呼び出しの失敗、端末と前景グループの条件など）は `kibi-abi.md` に書き、端末と OS・デバイスと画面の文書には中の作りを書く。読み書き・iovec の数・乱数の 1 回の上限は [resources.md](resources.md)。利用者向けの [syscalls の kibi-abi.md](../syscalls/ja/kibi-abi.md) は、同じ名前の別の文書（今動いている p1 向けの import の共通の規則）。

網と大型サーバーには領域の文書がないので、次の機能が守る約束は、[devices-screen.md](devices-screen.md) の「次の機能が守る約束」に置く（約束 2 と 5）。

## 領域の文書の作り方

- 領域の文書がまだない所は、stage1-basic-os.md の節が今の決まり。
- 領域の文書を最初に書く PR が、stage1-basic-os.md から自分の節を移す（元の所には移した先だけを残す）。先にまとめて清書しない（消える仕組みを書かないため）。ファイル名は上の表のもの。
- 数と名前の印（`DesignDocTest`。[verification.md](verification.md) の「設計書と ADR」）は、節と一緒に移す。

## そのほかの文書

| 文書 | 中身 |
| --- | --- |
| [stage1-basic-os.md](stage1-basic-os.md) | ステージ1の線と受け入れのシナリオ。まだ領域の文書に移していない節 |
| [foundation-review.md](foundation-review.md) | 2026-12-24 に承認した改訂案。全体の順番・原則・決定と、直しと Issue の対応。まだ直していない所は、今の作りと違う |
| [roots.md](roots.md) | 後追いの根の番号 |
| [../syscalls/](../syscalls/ja/index.md) | システムコールの仕様（`SyscallDocTest` が実装と突き合わせる） |
| [../terminal.md](../terminal.md)・[../device-api.md](../device-api.md) | ANSI 端末、他 MOD 向けのデバイスの API |
| [../load-test.md](../load-test.md) | 負荷試験の手順と今の基準 |
| [../dev-flow.md](../dev-flow.md) | 開発フローの細則 |
