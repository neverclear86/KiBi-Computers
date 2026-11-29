plugins {
    `kotlin-dsl`
}

dependencies {
    // Zig の配布アーカイブ（.tar.xz）を展開するため
    implementation(libs.commons.compress)
    implementation(libs.xz)
    // WAT を WASM にするタスク（WatToWasm。#1063）。Endive が JVM のバイトコードにした wasm-tools を、Endive の WASI p1 の上で動かす。
    // 仮想 FS の zerofs は使わない（一時ディレクトリを使う）
    implementation(libs.endive.wasm.tools) { exclude(group = "io.roastedroot", module = "zerofs") }
    implementation(libs.endive.wasi) { exclude(group = "io.roastedroot", module = "zerofs") }
    implementation(libs.endive.runtime)
    implementation(libs.endive.log)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}

gradlePlugin {
    plugins {
        register("wasm") {
            id = "kibicomputers.wasm"
            implementationClass = "pro.ikili.kibicomputers.buildlogic.WasmPlugin"
        }
        register("gametestLock") {
            id = "kibicomputers.gametest-lock"
            implementationClass = "pro.ikili.kibicomputers.buildlogic.GameTestLockPlugin"
        }
    }
}
