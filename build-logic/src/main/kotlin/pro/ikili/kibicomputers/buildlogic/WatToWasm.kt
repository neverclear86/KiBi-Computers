package pro.ikili.kibicomputers.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import run.endive.log.Logger
import run.endive.log.SystemLogger
import run.endive.runtime.ByteArrayMemory
import run.endive.runtime.ImportValues
import run.endive.runtime.Instance
import run.endive.tools.wasm.WasmToolsModule
import run.endive.wasi.WasiExitException
import run.endive.wasi.WasiOptions
import run.endive.wasi.WasiPreview1
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files

/**
 * WAT のテキストを WASM のバイナリにするタスク（`wasm-tools parse`。#1063）。C（zig cc・wasi-sdk）では書けない GC の命令を持つ
 * 試験用のプログラム（負荷試験のイメージの `/bin/gc`）を、ソースからビルドするために使う。
 *
 * wasm-tools は、Endive が WASM から JVM のバイトコードにしたもの（`run.endive:wasm-tools`。core のテストの `WitTool` と同じ）を、
 * Gradle の JVM の中で Endive の WASI p1 の上で動かす。外のツールは要らない。作業ディレクトリは一時ディレクトリで、
 * ゲストには `work` として見せる
 */
@CacheableTask
abstract class WatToWasm : DefaultTask() {
    /** WAT のソース */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val source: RegularFileProperty

    /** 出力する WASM のファイル */
    @get:OutputFile
    abstract val output: RegularFileProperty

    @TaskAction
    fun parse() {
        val dir = Files.createTempDirectory(temporaryDir.toPath(), "wat")
        try {
            Files.copy(source.get().asFile.toPath(), dir.resolve("m.wat"))
            val stderr = ByteArrayOutputStream()
            val options = WasiOptions.builder()
                .withStdin(ByteArrayInputStream(ByteArray(0)), false)
                .withStdout(ByteArrayOutputStream(), false)
                .withStderr(stderr, false)
                .withDirectory(GUEST_DIR, dir)
                .withArguments(listOf("wasm-tools", "parse", "$GUEST_DIR/m.wat", "-o", "$GUEST_DIR/m.wasm"))
                .build()
            val quiet = object : SystemLogger() {
                override fun isLoggable(level: Logger.Level): Boolean = false
            }
            var exit = 0
            WasiPreview1.builder().withLogger(quiet).withOptions(options).build().use { wasi ->
                try {
                    Instance.builder(WasmToolsModule.load())
                        .withMachineFactory(WasmToolsModule::create)
                        .withMemoryFactory(::ByteArrayMemory)
                        .withImportValues(ImportValues.builder().addFunction(*wasi.toHostFunctions()).build())
                        .build()
                } catch (e: WasiExitException) {
                    exit = e.exitCode()
                }
            }
            val wasm = dir.resolve("m.wasm")
            if (exit != 0 || !Files.isRegularFile(wasm)) {
                throw GradleException("${source.get().asFile.name} を WASM にできない（終了コード $exit）: ${stderr.toString(Charsets.UTF_8)}")
            }
            val out = output.get().asFile
            out.parentFile.mkdirs()
            Files.copy(wasm, out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private companion object {
        /** ゲストから見た作業ディレクトリ */
        const val GUEST_DIR = "work"
    }
}
