package pro.ikili.kibicomputers.buildlogic

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper

/**
 * Endive と ASM のクラスを、KiBi 専用の名前に移す（#1302。ADR 1302）。変えるのは名前だけで、命令は変えない。
 *
 * クラスごとの変換は [transform] の 1 か所に置く（中断点の挿入（#1304）もここに段を足す）。
 */
internal class EngineRelocation {
    /** 名前を書き換えた文字列の定数の数。上流の版を上げて増減したら気づけるよう、[RelocateEngineJar] が数を確かめる */
    var rewrittenStrings: Int = 0
        private set

    /** 変換したクラスの新しい名前（`/` 区切り）と中身 */
    class Relocated(val name: String, val bytes: ByteArray)

    fun transform(original: ByteArray): Relocated {
        val reader = ClassReader(original)
        // reader を渡さない。渡すと元の定数プールが写り、古い名前が残る
        val writer = ClassWriter(0)
        val inLog = reader.className.startsWith("$ENDIVE_PATH/log/")
        reader.accept(ClassRemapper(writer, NameRemapper(inLog)), 0)
        return Relocated(relocatePath(reader.className), writer.toByteArray())
    }

    private inner class NameRemapper(private val inLog: Boolean) : Remapper(Opcodes.ASM9) {
        override fun map(internalName: String): String = relocatePath(internalName)

        override fun mapValue(value: Any?): Any? {
            if (value !is String) return super.mapValue(value)
            val mapped = when {
                inLog && value == ENDIVE_LOGGER -> RELOCATED_LOGGER
                value.startsWith("$ENDIVE_LOGGER.") -> "$RELOCATED_LOGGER.${value.removePrefix("$ENDIVE_LOGGER.")}"
                else -> relocateText(value)
            }
            if (mapped != value) rewrittenStrings++
            return mapped
        }
    }

    companion object {
        /** 移した先のパッケージ。この下に KiBi のクラスを置かない（MOD の本体とパッケージが割れると、モジュールの解決で落ちる） */
        const val ENGINE_PACKAGE = "pro.ikili.kibicomputers.engine"

        private const val ENDIVE_PATH = "run/endive"
        private const val ENDIVE_LOGGER = "endive"

        /**
         * Endive のロガーの名前。`kibicomputers` の下に置き、接続層のログの経路（`CoreLogRouting.ROOT`）に乗せる。
         *
         * Endive が読むシステムプロパティの鍵（`endive.hugeMethodLimit` など）の頭も、同じ名前に移す。プロパティは JVM 全体で共有なので、
         * 公式の名前のままだと、別の MOD やその起動引数の設定で KiBi の分け方が変わり、見積もり（`CompileWork`）の定数と合わなくなる
         */
        private const val RELOCATED_LOGGER = "kibicomputers.endive"

        private val PACKAGES = listOf("run.endive." to "$ENGINE_PACKAGE.endive.", "org.objectweb.asm." to "$ENGINE_PACKAGE.asm.")
            .flatMap { (from, to) -> listOf(from to to, from.replace('.', '/') to to.replace('.', '/')) }

        /** 元の名前。変換した後のどこにも残っていてはいけない */
        val ORIGINAL_NAMES: List<String> = PACKAGES.map { it.first }

        /** クラスの内部名か、クラスと同じ場所のリソースの道を移す。ほかの名前はそのまま */
        fun relocatePath(path: String): String =
            PACKAGES.firstOrNull { path.startsWith(it.first) }?.let { (from, to) -> to + path.removePrefix(from) } ?: path

        /** 文字列の中の名前を移す（生成するクラスの名前、ASMifier の import 文など） */
        fun relocateText(text: String): String = PACKAGES.fold(text) { s, (from, to) -> s.replace(from, to) }

        /** [bytes] に含まれる元の名前。クラスの定数プールの文字列は ASCII の範囲ならそのまま現れる */
        fun originalNamesIn(bytes: ByteArray): List<String> {
            val text = String(bytes, Charsets.ISO_8859_1)
            return ORIGINAL_NAMES.filter { it in text }
        }
    }
}
