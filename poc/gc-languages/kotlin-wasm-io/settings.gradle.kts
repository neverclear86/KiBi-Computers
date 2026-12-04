// #1090: Kotlin/Wasm（wasmWasi）で、標準入力の読み込み（fd_read）と標準出力（println → fd_write）を、open・interface のメソッドと
// インラインでないラムダの中から仮想呼び出し（call_ref）で呼ぶプログラムを作り、exec の経路（燃料の挿入 → 待機点への変換）で読み込めるかを確かめる。
//
// 本体のビルドには含めない独立したビルド（core に Kotlin Multiplatform の plugin を入れないため。#1071 の kotlin-wasm と同じ形）。作り方はリポジトリのルートから:
//   ./gradlew -p poc/gc-languages/kotlin-wasm-io compileProductionExecutableKotlinWasmWasiOptimize
// 出力は build/compileSync/wasmWasi/main/productionExecutable/kotlin/ の .wasm（binaryen の前）と、binaryen の後の productionExecutable/optimized/ の .wasm。
// できたものは core のテストの素材（core/src/test/resources/kibicomputers/realwasm/kotlin-wasm/）に写してコミットする（README.md に手順と SHA-256）。

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
    versionCatalogs {
        create("libs") {
            from(files("../../../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "gc-languages-kotlin-wasm-io"
