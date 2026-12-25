# 検証の今の決まり

領域の索引は [README.md](README.md)。確かめ方と進め方の決まりを置く。開発のコマンド・CI・完了の条件は `AGENTS.md`。

## 確かめ方の決まり

番号は [foundation-review.md](foundation-review.md) の「設計の原則」の表のもの。

- **テストは数えた値で比べる**（原則 12）。壁時計や tick の数に頼らず、燃料・回数・状態で比べる。順が正しさを決めるテストは、待ち時間でなくフック（`KernelTestHooks` など）か状態で順を作る（落ちる形と書き方は、下の「順と時間に頼るテストの書き方」）。
- 直列の組（`core/build.gradle.kts` の `serialTestClasses`）に入れても落ちるテストは、数えた値に書き直す。直すまでは隔離し、Issue に期限を書く。
- **組み合わせで壊れる部品**（変換・保存・順番・カーネルの状態）は、組み合わせを機械で作る検査器を持つ。検査器には、一度も動かなかった入力を落とす下限と、わざと壊す確かめを付ける（原則 13）。
- 保存の規則・状態・事象を変える PR は、先に表（[persistence.md](persistence.md)）と、落ちる位置の列挙テスト（`SaveCrashEnumerationTest`）に行を足す（原則 10）。事象なら列を、規則なら不変条件を足し、穴を直したら既知の差の行を消す。
- 新しいカーネルのオブジェクト・デバイス・待ちを足す Issue は、`ShellSwapTest` に台本を 1 本足す（それで待つ・それを開いたまま進む）ことを完了の条件にする（#1286）。
- Minecraft に依存しない振る舞いは core の単体テスト、依存するものは GameTest で確かめる。
- 同じ根の後追いが 3 件目になったら、単独の直しを止め、根の設計を先に直す（原則 14。根の番号と数え方は [roots.md](roots.md)）。

## 順と時間に頼るテストの書き方（根 8。#1376）

原則 12 に反する落ち方は 4 つの形に分かれ、形ごとに正しい書き方を 1 つに決める。

| 形 | 落ちる書き方 | 正しい書き方 | 補助 | 検査 |
| --- | --- | --- | --- | --- |
| A. 実時間のかかる仕事を tick の数で打ち切る | GameTest で `runAfterDelay(1)` を数えて呼び直す。決まった回数の `tick()` の後で、別のスレッドが進んだことを確かめる | 状態を待つ。上限は tick の数を自分で数えない。GameTest は `thenWaitUntil`・`succeedWhen` と `timeoutTicks`、core は `eventually` | `GameTestTickFloor`、`FarChunks.generate`、`WallClockWait`、`eventually`・`tickUntilTrue` | `TestOrderRulesTest`（GameTest の、自分を呼び直す形） |
| B. 状態を見てから確かめるまでの間に、状態が変わる | ロックの中で待ちの条件を見て、ロックを放し、取り直して確かめる | 見たのと同じロックの区間で確かめて操作する。区間をまたぐなら、フックかラッチで状態を止める | `eventuallyLocked`、`KernelTestHooks` | なし |
| C. 別のスレッドが足すコレクションを、同期せずに辿る | `Collections.synchronized*` を作って `count`・`filter`・`map` で辿る（反復は呼ぶ側が同期しないと守られない） | `CopyOnWriteArrayList`、`ConcurrentHashMap`（集合は `ConcurrentHashMap.newKeySet()`） | JDK のもの | `TestOrderRulesTest` |
| D. 別のスレッドの進みを、待ち時間か「もう届いているはず」で決める | 決まった回数の tick や `sleep` の後で、届いたことを前提に次へ進む。状態が変わった後に返るもの（許可・CPU・枠）を、状態を見た直後に比べる。壁時計の短い期限で合否を決める | 進んだことを示す状態を待つ。順はフックか状態で作る。時間は手で進める | `eventually`・`eventuallyEquals`・`awaitOrFail`・`joinOrFail`・`getOrFail`、`KernelTestHooks`、`ManualClock`・`ManualTimerService` | なし |

形ごとの注意:

- **A（GameTest）**: GameTest のサーバーは tick の間で待たないので、`timeoutTicks` は壁時計では数秒で尽きうる。NeoForge 1.21.1 では `GameTestTickFloor` が、予算の半分を使った試験があるときの tick を 20 ms 以上にする。どの待ちにも壁時計で `timeoutTicks` × 10 ms 以上の猶予があるので、`timeoutTicks` はそれを見て決める（別のスレッドの仕事を待つなら 1200 以上）。新しいチャンクの生成は、待たずに `FarChunks.generate` で先に済ませる（エンティティが tick する段を待つなら `radius = 2`）。待ちの診断の値を出したいときだけ、専用のバッチで `WallClockWait` を使う。
- **A（測る区間）**: 決まった tick 数だけ測る試験で、別のスレッドの進みも確かめるなら、進むまで区間を延ばす。進まないことは、ほかの仕事が進んだ回数と比べて見分ける（例: `LoadRun.awaitsFirstGrants`）。
- **A（1.20.1 Forge）**: `GameTestTickFloor` はまだない。別のスレッドの仕事を待つ GameTest を足すときは、1.21.1 と同じ下限を移植する。
- **A（燃料の借りと燃料待ち）**: step の間に進んだ tick の数で、待ちに並ぶか・どの数え口に入るかが変わる（補充で借りを払い終えると、並ばずに続ける）。待つ条件の中で `tick()` を呼びながら、並んだことや `fuelUnwinds` の増え方を待たない。並ぶことを見るなら、先に借りを払い終えてから、tick を止めて待つ。巻き戻したことだけを見るなら、燃料待ちと譲りの両方を数える `Machine.fuelUnwindCount` を使う（#1386）。
- **B**: 自分で状態が変わるのは、燃料待ち（次の tick の補充で起こされたスレッドが、戻るまで `WAITING_FUEL` のまま）や、起こされて走る前のプロセスなど。
- **C**: 同一性で引く表（`IdentityHashMap`）のように、代わりがないものは、直前の行に `// 順の検査の例外: <理由>` を書く。辿らないこと。
- **D**: 「起きてはいけないこと」の確かめは、決まった回数の tick や短い待ちでよい（正しいコードでは落ちない）。ただし、起きる機会があったことを別の確かめで示せるなら、そうする。「1 回しか返さない」は、待たずに比べる（`eventuallyEquals` は一度でも合えば通る）。

`core` の `TestOrderRulesTest` が、core のテストと接続層の GameTest のソース（`gametest/` の下か、名前に `GameTest` を含むファイル。GameTest はそこに置く）を読み、見分けられる形（C と、A の自分を呼び直す形）が増えたら落とす。B と D はソースから正しく見分けられないので、検査にせず、レビューで上の表と突き合わせる。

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
| `ShellSwapTest`（#1286） | シェルの台本の途中で台を何度も保存・復元して入れ替えても（`MachineSwapper`）、画面の全文と終了コードが、入れ替えない実行と同じ（会話の台本は、復元の後の描き直しの行を除いた画面の行で比べる）。カーネルの状態は、入れ替えのたびに、保存した台と戻した台で突き合わせる（入れ替えない実行とは比べない。子のプログラムの読み込みを待つ位置で入れ替える台本は、写しがその待ちを正しく変えるので突き合わせない）。位置は step の番号で、種で決める（`-Pkibi.machineSwap.seed`・`-Pkibi.machineSwap.rounds`）。kill・入力の直後にも入れ替える | 台本ごとに入れ替えの回数の下限と、全体・差分の両方の世代から戻したことを確かめる。kill の直後の入れ替えの回数の下限と、会話の台本では打った入力（Ctrl+C を含む）の直後がすべて入れ替わったことも確かめる。古い台を画面から切らない・TTY に残った出力を捨てる、の 2 つの壊した入れ替えを見つけることを確かめる。落ちたら、種・位置・世代のファイルを `core/build/machine-swap/` に残す（CI は artifact に載せる） |
| `DescriptorOperationParityTest`（#1220・#1388） | 開いた descriptor への操作の結果が、p1 の `fd_*` と p2 の `descriptor.*` で同じ。パスの操作の結果が、p1 の `path_*` と p2 の `*-at` で同じ（ADR 1183） | 対象 × 権利のどの組が開けるかを固定し、開けた組は全部の操作が動いたことを確かめる。パスの操作は、基点 × パス × 操作のすべての組が動いたことを確かめる。片方の層の結果を壊した表と、両方の層で組が動かなくなった表を、検査が落とすことを確かめる |
| `SaveCrashEnumerationTest`（#1283） | 保存の手順のどこで（2 回続けて）落ちても、[persistence.md](persistence.md) の「保存の規則」どおりに戻る: 捨てた時間線に戻らない・戻せるなら冷えた起動にしない・同じ ID を 2 台が持たない・選ぶ世代の基準とモジュールがある（掃除は NBT が指す台の世代を消さない） | 全部の列・事象・変更の種類が動いたこと、掃除がディレクトリとモジュールを消したこと、違う写しと戻せた回数の下限を確かめる。間引き（差分の基準）・掃除（モジュールの参照と、ケースの有無）・索引・口の付け忘れ（マシンとモジュールの置き場）をわざと壊して落ちることを確かめる。復元の判定と、再起動を待つ台の取り出しの規則は `SaveCrashScenesRestoreTest` が本物の `Machine` と比べる |
| `StoreFilesTest`（#1283） | 置き場のファイルを変える呼び出しが、口（`StoreChangeHook`）を通る `StoreFiles` の外にない | 読んだソースの数の下限を確かめる。悪い例で落ちることを確かめる |
| `runCrashRestartTestServer`（`CrashRestartGameTests`。#1264） | サーバーを強制終了して開き直すと、台が書けた世代から続く | 1 回目のサーバーを保存の途中で落とし、別の JVM で開き直す |
| `TestOrderRulesTest`（#1376） | 順と時間に頼るテストの、ソースから見分けられる形が増えない（上の形 A・C） | 読むソースの数の下限を確かめる。悪い書き方の例で落ちることを確かめる |
| `HostFunctionWorkTest`（#1290） | どのホスト関数も、最大の引数・満杯の表で呼んだときの確保と触った項目が、払った燃料に見合う（[resources.md](resources.md) の「確保の置き場」） | 登録の側から挙げた関数と例が、ちょうど一致する。見合わない関数をわざと足して落ちることを確かめる |
| `HeapAllocationSitesTest`（#1290） | 大きさが変数の配列を作る所が、抑えている上限を書いた一覧とちょうど一致する | 読んだソースと見つけた確保の数の下限を確かめる。悪い例で落ちることを確かめる |
| `HostFootprintTest`（#1290） | カーネルのオブジェクトと p2 の resource の費用の宣言が、[resources.md](resources.md) の表と一致する | 具象の型を全部クラスファイルから挙げ、例のない型も落とす |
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
