# 検証の今の決まり

領域の索引は [README.md](README.md)。確かめ方と進め方の決まりを置く。開発のコマンド・CI・完了の条件は `AGENTS.md`。

## 確かめ方の決まり

番号は [foundation-review.md](foundation-review.md) の「設計の原則」の表のもの。

- **テストは数えた値で比べる**（原則 12）。壁時計や tick の数に頼らず、燃料・回数・状態で比べる。順が正しさを決めるテストは、待ち時間でなくフック（`KernelTestHooks` など）か状態で順を作る。
- 直列の組（`core/build.gradle.kts` の `serialTestClasses`）に入れても落ちるテストは、数えた値に書き直す。直すまでは隔離し、Issue に期限を書く。
- **組み合わせで壊れる部品**（変換・保存・順番・カーネルの状態）は、組み合わせを機械で作る検査器を持つ。検査器には、一度も動かなかった入力を落とす下限と、わざと壊す確かめを付ける（原則 13）。
- 保存の規則・状態・事象を変える PR は、先に表（[persistence.md](persistence.md)）と、落ちる位置の列挙テストに行を足す（原則 10。列挙テストは P4 #1283 で作る）。
- Minecraft に依存しない振る舞いは core の単体テスト、依存するものは GameTest で確かめる。
- 同じ根の後追いが 3 件目になったら、単独の直しを止め、根の設計を先に直す（原則 14。根の番号と数え方は [roots.md](roots.md)）。

## 今ある検査器

クラスは `core/src/test` のもの（GameTest を除く）。

| 検査器 | 守ること | 空振りと壊れの確かめ |
| --- | --- | --- |
| `TransformComparator` と `WasmSpec*Test`（#1262） | 燃料の挿入と待機点への変換が、意味を変えない（下の「T2 の確かめ方」） | 一度も巻き戻さないファイルは落とす。`TransformComparatorTest` が、壊した変換を見つけることを確かめる |
| `ComponentSpecTest`（#263・#265・#705） | Component Model の仕様テスト（wast）を、燃料の計測なしと計測ありの両方で動かし、リンカーの振る舞いが仕様からずれない | 通った数が、どちらも 250 以上であることを確かめる |
| `InstrumentationDeterminismTest` | 挿入と変換の出力が、`Instrumentation.VERSION` を上げずに変わらない | 固定した出力の SHA-256 と比べる |
| `WasiTestsuiteTest`・`WasiTestsuiteRustTest`（#1202） | WASI p1 の準拠（下の「T2 の確かめ方」） | テストの数を、ちょうどの数で比べる |
| `RealModulesAcceptedTest`・`WasmSpecRejectionTest`（#1272） | T1・T2 の実物を読み込みで断らない。仕様テストで断るモジュールは一覧のとおり | 当てた core モジュールの数も確かめる |
| `KernelStateRoundTripTest`（#1263） | 保存の対象のカーネルの状態を、書き忘れない | 全フィールドが 2 通り以上の値で往復する。`StateTableTest` が、書き忘れで落ちることを確かめる |
| `runCrashRestartTestServer`（`CrashRestartGameTests`。#1264） | サーバーを強制終了して開き直すと、台が書けた世代から続く | 1 回目のサーバーを保存の途中で落とし、別の JVM で開き直す |
| `DesignDocTest`（#1181） | 設計書の数と名前が、コードと一致する | 印のない値、コードに対応のない印の両方で落ちる |
| `SyscallDocTest`（#79） | `docs/syscalls/` が、実装と WIT からずれない | |
| `InternalMarkerTest`（#366） | `api` 以外の公開の宣言に `@ApiStatus.Internal` がある | |
| `checkKotlinAbi`（#845） | 公開 API がダンプと一致する | |

検査器の「既知の差」は、テストの `KnownDifferences` に理由と Issue を付けて挙げる。挙げていない失敗と、挙げたのに失敗しなくなったものの、どちらでも落とす。

負荷試験の手順と今の基準は [load-test.md](../load-test.md) の「今の基準」。

## T2 の確かめ方

T2 の範囲は [stage1-basic-os.md](stage1-basic-os.md) の決定 2。確かめ方は 2 つ。

**WASM の機能**（#1262）: 公式の仕様テストのうち T2 の範囲（`core/src/test/resources/wasm-spec/`。版はその README に固定）を、変換の比較器（テストの `TransformComparator`）で動かす。

- 範囲の中にも、本番が読み込みで断る形を使うモジュールがある（`try_table.wast` の、具体的な型への参照を使うもの。#1272）。比較器は本番の構造の確認を通らないので、断られるモジュールの一覧と、ほかが断られないことは、テストの `WasmSpecRejectionTest` で確かめる。
- すべての関数を止まりうる関数の起点にして段1 で変換し、燃料 1 などで密に巻き戻しても、仕様の期待値と、変換なしのインタプリタの両方に一致すること。段2 に落ちたもの・変換を断ったものは、合格に数えない。
- 合わないものは「既知の差」の一覧（テストの `KnownDifferences`）に、理由と Issue を付けて挙げる。載っていない失敗と、載っているのに失敗しなくなったものの、どちらでも落とす。NaN のビットは、仕様が決めていない所では比べない。
- 挿入か変換の出力を変えたら `Instrumentation.VERSION` を上げる。上げ忘れは `InstrumentationDeterminismTest` が落とす。

**WASI p1**（#1202。ADR 1202）: 公開の wasi-testsuite の p1 のビルド済み（AssemblyScript・C・Rust）を、本番と同じ `Machine.exec` で全部動かす（テストの `WasiTestsuite`）。

- 版は `gradle/wasi-testsuite.properties` にコミットと SHA-256 で固定し、Gradle が取得する。バイナリはリポジトリに入れない。
- テストの数は、ちょうどの数で比べる（取得や絞り込みの誤りで 0 本が緑にならないように）。版を上げたら、数も直す。
- 通らないものは、同じ `KnownDifferences` にテスト名（`rust/readlink` など）で挙げ、理由と、決めた ADR か Issue を付ける。落ちる場所（失敗の文の一部。テストのソースの行と列など）も決め、別の所で落ちるようになったら落とす。テストを通すためだけに p1 の振る舞いを変えない。変えるのは ABI の変更なので、人に聞く。
- 自作のテスト（`WasiP1*Test`）は、テスト集の薄い所（`poll_oneoff` の誤りの返し方など）を補う。

## 設計書と ADR

- 今の決まりは `docs/design/` の領域ごとの文書だけに書く。ADR は決定 1 つで閉じ、後から足すのは「今の決まりは docs/design/ のここ」という注記だけ。測定の表は PR か Issue に置く（原則 11）。
- 設計書の数と名前（上限・状態・種類の数）は、`DesignDocTest` がコードの定数と突き合わせる（`SyscallDocTest` と同じ考え）。
  - `docs/design/` の全部の `.md` を読み、行の末尾の `<!-- check: <名前>=<値> -->` の印を確かめる。印の値は、その行の文にも出てくること。
  - 名前の並びの印は、文書をまたいで合わせたものが、コードの集合とちょうど一致し、重複しない。節を移すときは、印も一緒に移す（写しを残さない）。
- テストが読むので、`docs/design/**` はビルドに入るファイルとして扱う。
