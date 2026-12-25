package pro.ikili.kibicomputers.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.util.zip.ZipFile

/**
 * 配る MOD の jar を開いて、専用の名前の Endive と ASM（#1302）だけを同梱し、使っていることを確かめるタスク。
 *
 * 移し忘れた参照は、公式の Endive を同梱した別の MOD と並ぶと、そちらで解決されて通ってしまう。動かす試験では見落とすので、
 * クラスの中の名前で見る。
 */
@DisableCachingByDefault(because = "jar を読むだけ")
abstract class CheckBundledEngine : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val modJar: RegularFileProperty

    /** [RelocateEngineJar] が作った jar（1 つ）。同梱されたものがこれと同じバイト列であること */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val engineJar: ConfigurableFileCollection

    /** ローダーの ASM を使ってよいクラス（`/` 区切り。入れ子のクラスも含む） */
    @get:Input
    abstract val loaderAsmUsers: SetProperty<String>

    @TaskAction
    fun check() {
        val problems = problems(modJar.get().asFile, engineJar.singleFile.readBytes(), loaderAsmUsers.get())
        if (problems.isNotEmpty()) throw GradleException(problems.joinToString("\n", "${modJar.get().asFile.name} の同梱が正しくない:\n"))
    }

    internal companion object {
        fun problems(modJar: File, engine: ByteArray, loaderAsmUsers: Set<String>): List<String> = ZipFile(modJar).use { zip ->
            val problems = mutableListOf<String>()
            var engines = 0
            for (entry in zip.entries()) {
                val name = entry.name
                val nested = name.startsWith("META-INF/jarjar/") && name.endsWith(".jar")
                if (!nested && !name.endsWith(".class")) continue
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                if (nested) {
                    if (bytes.contentEquals(engine)) engines++ else problems += "知らない jar が入っている: $name"
                    continue
                }
                val owner = name.removeSuffix(".class").substringBefore('$')
                val names = EngineRelocation.originalNamesIn(bytes)
                    .filterNot { owner in loaderAsmUsers && it.replace('/', '.') == "org.objectweb.asm." }
                if (names.isNotEmpty()) problems += "$name が元の名前 $names を参照している"
            }
            if (engines != 1) problems += "専用の名前の Endive の jar が $engines 個入っている（1 個のはず）"
            problems
        }
    }
}
