# 順と時間に頼るテストの書き方（根 8。#1376）

テストは数えた値で比べる。順が正しさを決めるテストは、待ち時間でなくフックか状態で順を作る（原則 12）。落ち方は 4 つの形に分かれ、形ごとに正しい書き方を 1 つに決める。

| 形 | 落ちる書き方 | 正しい書き方 | 補助 | 検査 |
| --- | --- | --- | --- | --- |
| A. 実時間のかかる仕事を tick の数で打ち切る | GameTest で `runAfterDelay(1)` を数えて呼び直す。決まった回数の `tick()` の後で、別のスレッドが進んだことを確かめる | 状態を待つ。上限は tick の数を自分で数えない。GameTest は `thenWaitUntil`・`succeedWhen` と `timeoutTicks`、core は `eventually` | `GameTestTickFloor`、`FarChunks.generate`、`WallClockWait`、`eventually`・`tickUntilTrue` | `TestOrderRulesTest`（GameTest の、自分を呼び直す形） |
| B. 状態を見てから確かめるまでの間に、状態が変わる | ロックの中で待ちの条件を見て、ロックを放し、取り直して確かめる | 見たのと同じロックの区間で確かめて操作する。区間をまたぐなら、フックかラッチで状態を止める | `eventuallyLocked`、`KernelTestHooks` | なし |
| C. 別のスレッドが足すコレクションを、同期せずに辿る | `Collections.synchronized*` を作って `count`・`filter`・`map` で辿る（反復は呼ぶ側が同期しないと守られない） | `CopyOnWriteArrayList`、`ConcurrentHashMap`（集合は `ConcurrentHashMap.newKeySet()`） | JDK のもの | `TestOrderRulesTest` |
| D. 別のスレッドの進みを、待ち時間か「もう届いているはず」で決める | 決まった回数の tick や `sleep` の後で、届いたことを前提に次へ進む。状態が変わった後に返るもの（許可・CPU・枠）を、状態を見た直後に比べる。壁時計の短い期限で合否を決める | 進んだことを示す状態を待つ。順はフックか状態で作る。時間は手で進める | `eventually`・`eventuallyEquals`・`awaitOrFail`・`joinOrFail`・`getOrFail`、`KernelTestHooks`、`ManualClock`・`ManualTimerService` | なし |

## 形ごとの注意

- **A（GameTest）**: GameTest のサーバーは tick の間で待たないので、`timeoutTicks` は壁時計では数秒で尽きうる。NeoForge 1.21.1 では `GameTestTickFloor` が、予算の半分を使った試験があるときの tick を 20 ms 以上にする。どの待ちにも壁時計で `timeoutTicks` × 10 ms 以上の猶予があるので、`timeoutTicks` はそれを見て決める（別のスレッドの仕事を待つなら 1200 以上）。新しいチャンクの生成は、待たずに `FarChunks.generate` で先に済ませる（エンティティが tick する段を待つなら `radius = 2`）。待ちの診断の値を出したいときだけ、専用のバッチで `WallClockWait` を使う。
- **A（1.20.1 Forge）**: `GameTestTickFloor` はまだない。別のスレッドの仕事を待つ GameTest を足すときは、1.21.1 と同じ下限を移植する。
- **B**: 自分で状態が変わるのは、燃料待ち（次の tick の補充で起こされたスレッドが、戻るまで `WAITING_FUEL` のまま）や、起こされて走る前のプロセスなど。
- **C**: 同一性で引く表（`IdentityHashMap`）のように、代わりがないものは、直前の行に `// 順の検査の例外: <理由>` を書く。辿らないこと。
- **D**: 「起きてはいけないこと」の確かめは、決まった回数の tick や短い待ちでよい（正しいコードでは落ちない）。ただし、起きる機会があったことを別の確かめで示せるなら、そうする。「1 回しか返さない」は、待たずに比べる（`eventuallyEquals` は一度でも合えば通る）。

## 検査

`core` の `TestOrderRulesTest` が、core のテストと接続層の GameTest のソースを読み、見分けられる形（C と、A の自分を呼び直す形）が増えたら落とす。B と D はソースから正しく見分けられないので、検査にせず、レビューで上の表と突き合わせる。
