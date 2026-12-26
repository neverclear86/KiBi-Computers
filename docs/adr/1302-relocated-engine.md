# 1302: Endive と ASM を専用の名前に移して同梱する

- 状態: 採用
- Issue: #1302（設計レビューの E2。根拠は `docs/design/foundation-review.md` の質問 5。2026-12-24 オーナー承認）
- 前提: #1271（Endive 1.3.1）、ADR 0029（ランタイムコンパイラ）、0088（Endive のログ）、0262（検証器の同梱）、0263
- 後続: #1303（メソッドの分割）、#1304（中断点の挿入）
- 番号は Issue 番号にそろえている
- 今の決まりは `docs/design/stage1-basic-os.md` の 3.10 節

## 背景

- Jar-in-Jar の版の範囲は、単一の版を渡すと「その版以上」になる。別の MOD が新しい Endive を同梱すると、部品ごとにそちらが選ばれる。KiBi の見積もりと検証器の写しは Endive の版に合わせてあるので、違う版では守りが外れうる。
- ASM はローダーのものを使っていた。NeoForge の 9.10.1 には、Endive がメソッドの分割で使う `ClassWriter.setComputeLimits` がない。

## 決定

公式の jar から、ビルドのたびに名前を移した 1 つの jar を作り、それを同梱する。ソースの差分は持たない。

| 元 | 移した先 |
| --- | --- |
| `run.endive`（runtime・wasm・compiler・wasi・wasm-tools・log） | `pro.ikili.kibicomputers.engine.endive` |
| `org.objectweb.asm`（asm・tree・analysis・commons・util） | `pro.ikili.kibicomputers.engine.asm` |
| ロガーの名前 `endive` | `kibicomputers.endive` |
| システムプロパティの鍵 `endive.*` | `kibicomputers.endive.*` |

- システムプロパティは JVM 全体で共有なので、鍵も移す。公式の名前のままだと、別の MOD やその起動引数の `endive.hugeMethodLimit` で KiBi のコンパイラの分け方だけが変わり、見積もりの定数と合わなくなる。
- 変換は build-logic の `RelocateEngineJar`・`EngineRelocation`、出力はサブプロジェクト `:engine`。変えるのは名前（クラスの参照、文字列、リソースの道）だけで、命令は変えない。
- `module-info.class` は落とし、`Automatic-Module-Name: pro.ikili.kibicomputers.engine` を付ける。
- ロガーは `kibicomputers` の下に入れる。元の名前のままだと、別の MOD の公式の Endive のログまで KiBi の経路が取り込む。`CoreLogRouting.ENDIVE_ROOT` は要らなくなったので消した。
- 変換の出力の WASM は変わらないので、`Instrumentation.VERSION` は上げない。保存形式・ABI・公開 API は変わらない。

## 比べた方式

- **公式の座標のまま、版の範囲を閉じる**: 相手の範囲と重ならないと、どちらかの MOD が起動しない。NeoForge の ASM の問題も残る。
- **ソースを取り込む（fork）**: 差分を持ち続けることになる。

## 検査

- 変換のタスクが失敗にするもの: jar のエントリの重なり、扱いを決めていない `META-INF/` のエントリ、変換の後に残った元の名前、書き換えた文字列の数の違い、同梱する ASM と Endive の compiler の pom が求める ASM の違い（部品と版）。
- `checkBundledLibraries`（`check` に入る）が、配る jar（Forge は reobf の後）を開いて見るもの: engine の jar が 1 つだけ入り、`:engine` の出力と同じバイト列であること。MOD のクラスに元の名前の参照がないこと（ローダーの ASM を正しく使うクラスだけ、名前を挙げて許す）。
- 公式の Endive を同梱した別の MOD と並べる試験だけでは足りない。移し忘れた参照が、相手の Endive で解決されて通ってしまう。

## ライセンス

表示は engine の jar の `META-INF/licenses/` に入れる（元は `engine/licenses/`）。Endive は Apache-2.0 と NOTICE、ASM は BSD-3-Clause の全文。wasm-tools は、1.256.0 の `Cargo.lock` で `wasm-tools` から届く Rust の部品を調べた（`RUST-THIRD-PARTY.txt`）。どれも再配布に寛容なライセンスだった。

## 確かめていないこと

インストーラーで入れた製品のサーバー・ランチャーでの起動。Minecraft の EULA への同意が要るので、人が行う。
