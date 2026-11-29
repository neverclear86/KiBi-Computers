// #1071: 実際の GC 言語（Kotlin/Wasm の wasmWasi）で中くらいのモジュールを作り、GC の検証の手間の予算（ModulePrescan）に当てて測る。
//
// 本体のビルドには含めない独立したビルド（core に Kotlin Multiplatform の plugin を入れないため）。作り方はリポジトリのルートから:
//   ./gradlew -p poc/gc-languages/kotlin-wasm compileDevelopmentExecutableKotlinWasmWasi compileProductionExecutableKotlinWasmWasiOptimize
// 出力は build/compileSync/wasmWasi/main/{development,production}Executable/kotlin/ の .wasm と、binaryen の後の productionExecutable/optimized/ の .wasm。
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

rootProject.name = "gc-languages-kotlin-wasm"
