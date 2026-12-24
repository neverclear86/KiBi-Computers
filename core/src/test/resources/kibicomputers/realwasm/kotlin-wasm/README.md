# Kotlin/Wasm の実物（#1071・#1090）

実際の GC 言語のツールチェーンで作ったモジュール。WasmGC と型付き関数参照を使うので、読み込みで断る（#1272。`callref-io-*` の `exec` が `NOEXEC` になることを `GcRejectionExecTest` が、`exprcalc-*` を構造の確認が断ることを `RealGcModuleTest` が確かめる）。

断るまでは、GC の検証の手間の予算（`ModuleLimits.maxGcValidationWork`。#1009）などの見積もりが、正しい実物を断らないかを確かめるのに使っていた（見積もりのコードは #1305 で消すまで残るので、`RealGcModuleTest` が見積もりを直に呼ぶ。測った値は ADR 0048 の「実物での計測（#1071）」）。`callref-io-*` は、止まりうる `call_ref` の変換（#1090）で、`exec` の経路（燃料の挿入 → 待機点への変換）で待機点型として動くことを確かめるのに使っていた（測った値は ADR 0329 の「追記（#1090）」）。

リポジトリの中の、外部のツールチェーンで作ってコミットした `.wasm` はここだけ（ほかのテストの WASM は、ビルドのときに `zig cc` か WAT から作る）。メインのビルドと CI は Kotlin/Wasm のツールチェーンに依存しない。

## 作り方

### exprcalc（#1071）

ソースは `poc/gc-languages/kotlin-wasm/`（メインのビルドに入らない独立したビルド。式の言語の字句解析・構文解析・評価と在庫の集計をする、クラスの階層・interface・コレクション・ラムダ・例外・文字列テンプレートを使う約 400 行）。リポジトリのルートから:

```sh
./gradlew -p poc/gc-languages/kotlin-wasm compileDevelopmentExecutableKotlinWasmWasi compileProductionExecutableKotlinWasmWasiOptimize
```

| ファイル | 元 | SHA-256 |
| --- | --- | --- |
| `exprcalc-development.wasm`（789,009 バイト） | `build/compileSync/wasmWasi/main/developmentExecutable/kotlin/gc-languages-kotlin-wasm.wasm`（最適化なし） | `1385ad0b02048ad32ee02eaeeb210127eb40bc4b459fe127eb84d1d8b9ff7d60` |
| `exprcalc-production.wasm`（284,146 バイト） | `build/compileSync/wasmWasi/main/productionExecutable/kotlin/gc-languages-kotlin-wasm.wasm`（binaryen の前） | `389a739e73b852dcfb2afa13dbc4af2222889548bdf80845f14995cfcefe1edd` |
| `exprcalc-optimized.wasm`（76,146 バイト） | `build/compileSync/wasmWasi/main/productionExecutable/optimized/gc-languages-kotlin-wasm.wasm`（binaryen の後。ふつうの production の配布物） | `d0fad2b0fc7c9cb728e13e9e330815fcd87fcf8b1c42fddf81b6aeca77833f61` |

- ツールチェーン: Kotlin 2.4.21（`gradle/libs.versions.toml` の `kotlin` と同じ）の Kotlin Multiplatform plugin、`wasmWasi { binaries.executable() }`。binaryen は plugin が取得する既定の版。Windows 10 で作った。
- 作り直したら、この表、`RealGcModuleTest` の SHA-256、ADR 0048 の表を一緒に直す。

### callref-io（#1090）

ソースは `poc/gc-languages/kotlin-wasm-io/`（同じく独立したビルド。標準入力を `fd_read` で読み、interface・open のクラスの仮想呼び出し（`call_ref`）とラムダで行を変えて標準出力に書く。仮想呼び出しの先が入力待ち・出力の待ち点を持つ）。リポジトリのルートから:

```sh
./gradlew -p poc/gc-languages/kotlin-wasm-io compileProductionExecutableKotlinWasmWasiOptimize
```

| ファイル | 元 | SHA-256 |
| --- | --- | --- |
| `callref-io-production.wasm`（135,361 バイト） | `build/compileSync/wasmWasi/main/productionExecutable/kotlin/gc-languages-kotlin-wasm-io.wasm`（binaryen の前） | `e8cb103e541dfeb876494e90907b2007f175df60eb012691c772735ba18b5c75` |
| `callref-io-optimized.wasm`（31,864 バイト） | `build/compileSync/wasmWasi/main/productionExecutable/optimized/gc-languages-kotlin-wasm-io.wasm`（binaryen の後） | `6b85c0979231c649e718627394aa991c23bd29bf3bb4417b8373570c3aca0b5f` |

- ツールチェーンは exprcalc と同じ。作り直したら、この表を一緒に直す。

## ライセンス

出力には Kotlin の標準ライブラリ（Apache License 2.0。`LICENSE-APACHE`）が入っている。ソース（`poc/gc-languages/kotlin-wasm/`・`poc/gc-languages/kotlin-wasm-io/`）はこのリポジトリのもの。
