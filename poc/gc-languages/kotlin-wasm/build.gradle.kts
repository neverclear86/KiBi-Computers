import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

// #1071 の素材: Kotlin/Wasm（wasmWasi）の中くらいのプログラム。リポジトリの Kotlin（gradle/libs.versions.toml の kotlin）と同じ版でビルドする
plugins {
    kotlin("multiplatform") version "2.4.21"
}

kotlin {
    @OptIn(ExperimentalWasmDsl::class)
    wasmWasi {
        binaries.executable()
    }
}
