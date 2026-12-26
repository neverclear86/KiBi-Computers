package pro.ikili.kibicomputers.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.time.LocalDateTime
import java.util.TreeMap
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * 公式の Endive と ASM の jar を、KiBi 専用の名前（[EngineRelocation]）に移して 1 つの jar にまとめるタスク（#1302。ADR 1302）。
 *
 * 同じ入力からは同じバイト列ができる（エントリの順と時刻を固定する）。次のどれかなら失敗する: 違う jar のエントリが重なる、
 * 知らない `META-INF/` のエントリがある、元の名前が残る、書き換えた文字列の数が [expectedStrings] と違う、
 * 同梱する ASM が [requiredAsm] と違う。
 */
@CacheableTask
abstract class RelocateEngineJar : DefaultTask() {
    /** 元の jar。ファイル名（`<部品>-<版>.jar`）からライセンスの置き場所を決める */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val upstream: ConfigurableFileCollection

    /** `META-INF/licenses/` に入れるライセンスと変更の表示 */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val licenses: DirectoryProperty

    /** マニフェストに書く、元の部品の版 */
    @get:Input
    abstract val upstreamVersion: Property<String>

    /** 名前を書き換える文字列の定数の数 */
    @get:Input
    abstract val expectedStrings: Property<Int>

    /**
     * Endive の compiler の pom が求める ASM の jar の名前（`<部品>-<版>.jar`）。[upstream] の ASM の jar と部品も版も
     * 同じであること。同梱する版は `libs.versions.toml` に手で書くので、Endive を上げたときの上げ忘れをここで止める
     */
    @get:Input
    abstract val requiredAsm: SetProperty<String>

    @get:OutputFile
    abstract val outputJar: RegularFileProperty

    @TaskAction
    fun relocate() {
        val bundledAsm = upstream.files.map { it.name }.filter(ASM_JAR::matches).toSortedSet()
        val required = requiredAsm.get().toSortedSet()
        if (bundledAsm != required) {
            throw GradleException(
                "同梱する ASM が、Endive の compiler の求めるものと違う（同梱: $bundledAsm、求めるもの: $required）。" +
                    "gradle/libs.versions.toml の asm と engine の部品の一覧を、compiler の pom にそろえる",
            )
        }
        val relocation = EngineRelocation()
        val entries = TreeMap<String, ByteArray>()
        fun put(name: String, bytes: ByteArray) {
            if (entries.put(name, bytes) != null) throw GradleException("jar のエントリが重なった: $name")
        }
        for (jar in upstream.files.sortedBy { it.name }) readJar(jar, relocation, ::put)
        val licenseRoot = licenses.get().asFile
        licenseRoot.walkTopDown().filter { it.isFile }.forEach {
            put("META-INF/licenses/${it.relativeTo(licenseRoot).invariantSeparatorsPath}", it.readBytes())
        }

        if (relocation.rewrittenStrings != expectedStrings.get()) {
            throw GradleException(
                "名前を書き換えた文字列が ${relocation.rewrittenStrings} 個（期待は ${expectedStrings.get()} 個）。" +
                    "上流の版を上げたなら、名前を文字列で持つ箇所を見直してから期待の数を直す",
            )
        }
        // META-INF/ の中（pom.xml、ライセンスの表示）は、元の名前を出どころとして残す
        val left = entries.filterKeys { !it.startsWith("META-INF/") }.mapValues { EngineRelocation.originalNamesIn(it.value) }.filterValues { it.isNotEmpty() }
        if (left.isNotEmpty()) throw GradleException("元の名前が残っている: $left")

        write(entries)
        logger.info("{} entries, {} rewritten strings", entries.size, relocation.rewrittenStrings)
    }

    private fun readJar(jar: File, relocation: EngineRelocation, put: (String, ByteArray) -> Unit) = ZipFile(jar).use { zip ->
        val part = jar.name.replace(Regex("""-\d.*\.jar$"""), "")
        for (entry in zip.entries().asSequence().filterNot { it.isDirectory }) {
            val name = entry.name
            // 名前が合わなくなる。モジュール名はマニフェストの Automatic-Module-Name で決める
            if (name == "META-INF/MANIFEST.MF" || name == "module-info.class") continue
            val bytes = zip.getInputStream(entry).use { it.readBytes() }
            when {
                name == "THIRD-PARTY.txt" -> put("META-INF/licenses/$part/$name", bytes)
                name.startsWith("META-INF/maven/") -> put(name, bytes)
                name.startsWith("META-INF/") -> throw GradleException("${jar.name} の $name の扱いを決めていない")
                name.endsWith(".class") -> relocation.transform(bytes).let { put("${it.name}.class", it.bytes) }
                else -> put(EngineRelocation.relocatePath(name), bytes)
            }
        }
    }

    private fun write(entries: Map<String, ByteArray>) {
        val manifest = listOf(
            "Manifest-Version: 1.0",
            "Automatic-Module-Name: ${EngineRelocation.ENGINE_PACKAGE}",
            "Implementation-Title: KiBi Computers engine",
            "Implementation-Version: ${upstreamVersion.get()}",
        ).joinToString("") { "$it\r\n" } + "\r\n"
        ZipOutputStream(outputJar.get().asFile.outputStream().buffered()).use { zip ->
            zip.setLevel(Deflater.BEST_COMPRESSION)
            fun add(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name).apply { timeLocal = ENTRY_TIME })
                zip.write(bytes)
                zip.closeEntry()
            }
            // マニフェストは先頭に置く（JarInputStream は先頭でないと読まない）
            add("META-INF/MANIFEST.MF", manifest.toByteArray())
            entries.forEach(::add)
        }
    }

    private companion object {
        /** Gradle の再現できるアーカイブと同じ、zip で表せる固定の時刻 */
        val ENTRY_TIME: LocalDateTime = LocalDateTime.of(1980, 2, 1, 0, 0)

        val ASM_JAR = Regex("""asm(-[a-z]+)?-\d.*\.jar""")
    }
}
