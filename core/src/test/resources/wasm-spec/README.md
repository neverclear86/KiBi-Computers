# WebAssembly の仕様のテスト

変換の比較器（`WasmSpec*Test`、`TransformComparator`。#1262）が動かす、[WebAssembly/spec](https://github.com/WebAssembly/spec) の `.wast`。
範囲は設計書（`docs/design/stage1-basic-os.md`）の決定 2 の T2（固定幅 SIMD を除く WASM 2.0 の中身と exnref）。

- `throw.wast`・`throw_ref.wast`・`try_table.wast`: タグ `wg-3.0`（コミット `9d36019973201a19f9c9ebb0f10828b2fe2374aa`）の `test/core/exceptions/`。
- `try_table-no-tail-call.wast`: `try_table.wast` から、末尾呼び出し（T2 の外で、変換が断る）を使う関数 2 つとその確かめだけを抜いた写し。書き換えたのはこれだけ。
- ほか: タグ `wg-2.0`（コミット `fffc6e12fa454e475455a7b58d3b5dc343980c10`）の `test/core/`。

`try_table.wast`・`try_table-no-tail-call.wast` の一部のモジュールは、タグの引数に具体的な型への参照（`(ref $t)`）を使う。これは型付き関数参照の提案で、
本番の `exec` は読み込みで断る（#1272）。比較器は `EndiveRuntime` を直に呼ぶので、ここでは動く。#1305 で型付き参照のコードを消すときに、外す候補。
どのモジュールが断られ、ほかが断られないことは `WasmSpecRejectionTest` が確かめる（断られるものが変わったら、そのテストの一覧を直す）。

入れていないもの:

- `simd/`: SIMD は T3（決定 2）。
- `utf8-*.wast`・`obsolete-keywords.wast`・`unreached-invalid.wast`・`table-sub.wast`: 読み込みを断ることだけを確かめるもので、動かす命令がない。
- `skip-stack-guard-page.wast`: JVM のスタックを使い切る深さだけを確かめるもの（同じ種類の確かめは `call`・`call_indirect`・`fac` にある）。
- `exceptions/tag.wast`: タグの型の照合だけで、動かす命令がなく、T3 の `rec` を使う。

ライセンスは Apache License 2.0（`LICENSE-APACHE`。元のリポジトリの `test/LICENSE` のとおり）。
