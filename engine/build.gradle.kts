import pro.ikili.kibicomputers.buildlogic.RelocateEngineJar

// 同梱する WASM ランタイム（#1302。ADR 1302）。公式の Endive と ASM の jar から、名前を `pro.ikili.kibicomputers.engine` の下に
// 移した 1 つの jar を作る。ソースは持たない（変換は build-logic の RelocateEngineJar）。
// Java のプラグインは適用しない: クラスのディレクトリの variant ができると、使う側のコンパイルがそちら（空）を選びうる
plugins {
    base
    `jvm-ecosystem`
}

val upstream = configurations.dependencyScope("upstream")
val upstreamJars = configurations.resolvable("upstreamJars") {
    extendsFrom(upstream.get())
    // 部品は下に全部並べる。仮想 FS の zerofs は使わないので入れない
    isTransitive = false
    attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME)) }
}

dependencies {
    for (
        lib in listOf(
            libs.endive.runtime, libs.endive.wasm, libs.endive.compiler, libs.endive.wasi, libs.endive.wasm.tools, libs.endive.log,
            libs.asm, libs.asm.tree, libs.asm.analysis, libs.asm.commons, libs.asm.util,
        )
    ) {
        upstream(lib)
    }
}

// Endive の compiler の pom が指す ASM（推移的に解く）。上の手で書いた版と違えば relocateEngine が落ちる
val endiveCompiler = configurations.dependencyScope("endiveCompiler")
val endiveCompilerJars = configurations.resolvable("endiveCompilerJars") {
    extendsFrom(endiveCompiler.get())
    attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME)) }
}
dependencies { endiveCompiler(libs.endive.compiler) }

val relocateEngine = tasks.register<RelocateEngineJar>("relocateEngine") {
    group = "build"
    description = "Moves the Endive and ASM classes to the KiBi package and merges them into one jar."
    upstream.from(upstreamJars)
    licenses = layout.projectDirectory.dir("licenses")
    upstreamVersion = "endive-${libs.versions.endive.get()}+asm-${libs.versions.asm.get()}"
    // 名前を持つ文字列が 22 個、ロガーの名前（log の BasicLogger・SystemLogger）が 2 個、システムプロパティの鍵（`endive.*`）が
    // 4 個（Endive 1.3.1・ASM 9.11.1）
    expectedStrings = 28
    requiredAsm.set(
        endiveCompilerJars.flatMap { it.incoming.artifacts.resolvedArtifacts }.map { artifacts ->
            artifacts.filter { (it.id.componentIdentifier as? ModuleComponentIdentifier)?.group == "org.ow2.asm" }.map { it.file.name }
        },
    )
    outputJar = layout.buildDirectory.file("libs/engine.jar")
}
tasks.assemble { dependsOn(relocateEngine) }

for ((name, usage) in listOf("apiElements" to Usage.JAVA_API, "runtimeElements" to Usage.JAVA_RUNTIME)) {
    configurations.consumable(name) {
        attributes {
            attribute(Usage.USAGE_ATTRIBUTE, objects.named(usage))
            attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
            attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
            attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
            attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 11)
        }
        outgoing.artifact(relocateEngine.flatMap { it.outputJar })
    }
}
