import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

// #1090 の素材: Kotlin/Wasm（wasmWasi）の、入出力を仮想呼び出しの中でするプログラム。リポジトリの Kotlin（gradle/libs.versions.toml の kotlin）と同じ版でビルドする。
// 版はカタログ（settings.gradle.kts で libs として読み込む）から取るので、libs.versions.toml の kotlin を上げると付いてくる
plugins {
    kotlin("multiplatform") version libs.versions.kotlin.get()
}

kotlin {
    @OptIn(ExperimentalWasmDsl::class)
    wasmWasi {
        binaries.executable()
    }
}
