package pro.ikili.kibicomputers.buildlogic

import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Endive と ASM を専用の名前に移す変換と、同梱の検査（#1302） */
class EngineRelocationTest {
    @TempDir
    lateinit var dir: File

    /** `static void f()` が [strings] を積み、[calls] の `g()` を呼ぶだけのクラス */
    private fun classBytes(name: String, strings: List<String> = emptyList(), calls: List<String> = emptyList()): ByteArray {
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        writer.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
        writer.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "f", "()V", null, null).apply {
            visitCode()
            strings.forEach {
                visitLdcInsn(it)
                visitInsn(Opcodes.POP)
            }
            calls.forEach { visitMethodInsn(Opcodes.INVOKESTATIC, it, "g", "()V", false) }
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        writer.visitEnd()
        return writer.toByteArray()
    }

    private fun jar(name: String, vararg entries: Pair<String, ByteArray>): File = File(dir, name).also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((entry, bytes) in entries) {
                zip.putNextEntry(ZipEntry(entry))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    private fun relocate(out: String, strings: Int, vararg jars: File, requiredAsm: Set<String> = emptySet()): File {
        val licenses = File(dir, "licenses/endive").apply { mkdirs() }.also { File(it, "NOTICE").writeText("notice") }.parentFile
        val task = ProjectBuilder.builder().withProjectDir(File(dir, "project").apply { mkdirs() }).build()
            .tasks.register("relocate$out", RelocateEngineJar::class.java).get()
        task.upstream.from(*jars)
        task.licenses.set(licenses)
        task.upstreamVersion.set("test")
        task.expectedStrings.set(strings)
        task.requiredAsm.set(requiredAsm)
        task.outputJar.set(File(dir, "$out.jar"))
        task.relocate()
        return File(dir, "$out.jar")
    }

    @Test
    fun `クラスの名前と参照と文字列を移し、元の名前を残さない`() {
        val relocation = EngineRelocation()
        val strings = listOf("run.endive.\$gen.CompiledMachine", "run/endive/runtime/CallResult", "import org.objectweb.asm.Label;", "endive", "run.endives")
        val out = relocation.transform(classBytes("run/endive/compiler/A", strings, listOf("org/objectweb/asm/Type", "java/lang/Math")))
        assertEquals("pro/ikili/kibicomputers/engine/endive/compiler/A", out.name)
        assertEquals(3, relocation.rewrittenStrings)
        assertEquals(emptyList<String>(), EngineRelocation.originalNamesIn(out.bytes))
        val node = ClassNode().also { ClassReader(out.bytes).accept(it, 0) }
        assertEquals(Opcodes.V11, node.version)
        val code = node.methods.single().instructions
        assertEquals(
            listOf(
                "pro.ikili.kibicomputers.engine.endive.\$gen.CompiledMachine",
                "pro/ikili/kibicomputers/engine/endive/runtime/CallResult",
                "import pro.ikili.kibicomputers.engine.asm.Label;",
                "endive",
                "run.endives",
            ),
            code.filterIsInstance<LdcInsnNode>().map { it.cst },
        )
        assertEquals(listOf("pro/ikili/kibicomputers/engine/asm/Type", "java/lang/Math"), code.filterIsInstance<MethodInsnNode>().map { it.owner })
    }

    @Test
    fun `ロガーの名前は log のクラスの中だけで変える`() {
        val out = EngineRelocation().transform(classBytes("run/endive/log/SystemLogger", listOf("endive")))
        assertTrue("kibicomputers.endive" in String(out.bytes, Charsets.ISO_8859_1))
    }

    @Test
    fun `JVM 全体で共有のシステムプロパティの鍵を、KiBi の名前に移す`() {
        val relocation = EngineRelocation()
        val keys = listOf("endive.hugeMethodLimit", "endive.memCopyWorkaround", "java.version", "Endive: \u0001")
        val out = relocation.transform(classBytes("run/endive/compiler/A", keys))
        assertEquals(2, relocation.rewrittenStrings)
        val node = ClassNode().also { ClassReader(out.bytes).accept(it, 0) }
        assertEquals(
            listOf("kibicomputers.endive.hugeMethodLimit", "kibicomputers.endive.memCopyWorkaround", "java.version", "Endive: \u0001"),
            node.methods.single().instructions.filterIsInstance<LdcInsnNode>().map { it.cst },
        )
    }

    @Test
    fun `jar をまとめ、同じ入力から同じバイト列を作る`() {
        val a = jar(
            "wasm-1.0.jar",
            "module-info.class" to byteArrayOf(1),
            "META-INF/MANIFEST.MF" to byteArrayOf(1),
            "META-INF/maven/run.endive/wasm/pom.properties" to "version=1.0".toByteArray(),
            "THIRD-PARTY.txt" to "a".toByteArray(),
            "run/endive/wasm/A.class" to classBytes("run/endive/wasm/A", listOf("run.endive.wasm.X")),
            "run/endive/wasm/A.meta" to byteArrayOf(7),
        )
        val b = jar("log-1.0.jar", "THIRD-PARTY.txt" to "b".toByteArray(), "run/endive/log/L.class" to classBytes("run/endive/log/L"))
        val out = relocate("one", 1, a, b)
        assertArrayEquals(out.readBytes(), relocate("two", 1, b, a).readBytes())
        ZipFile(out).use { zip ->
            assertEquals(
                listOf(
                    "META-INF/MANIFEST.MF",
                    "META-INF/licenses/endive/NOTICE",
                    "META-INF/licenses/log/THIRD-PARTY.txt",
                    "META-INF/licenses/wasm/THIRD-PARTY.txt",
                    "META-INF/maven/run.endive/wasm/pom.properties",
                    "pro/ikili/kibicomputers/engine/endive/log/L.class",
                    "pro/ikili/kibicomputers/engine/endive/wasm/A.class",
                    "pro/ikili/kibicomputers/engine/endive/wasm/A.meta",
                ),
                zip.entries().asSequence().map { it.name }.toList(),
            )
        }
    }

    @Test
    fun `重なり・残った名前・文字列の数の違い・知らない META-INF で落ちる`() {
        val a = jar("a-1.0.jar", "run/endive/A.class" to classBytes("run/endive/A"))
        fun fails(message: String, strings: Int, vararg jars: File) {
            val e = assertThrows(GradleException::class.java) { relocate("bad", strings, *jars) }
            assertTrue(message in e.message!!) { e.message }
        }
        fails("重なった", 0, a, jar("b-1.0.jar", "run/endive/A.class" to classBytes("run/endive/A")))
        fails("残っている", 0, jar("c-1.0.jar", "run/endive/c.txt" to "run.endive.C".toByteArray()))
        fails("0 個（期待は 2 個）", 2, a)
        fails("扱いを決めていない", 0, jar("d-1.0.jar", "META-INF/services/x" to byteArrayOf()))
    }

    @Test
    fun `同梱する ASM の部品か版が、Endive の compiler の求めるものと違えば落ちる`() {
        val jars = arrayOf(jar("asm-9.11.1.jar"), jar("asm-commons-9.11.1.jar"), jar("log-1.0.jar"))
        val bundled = setOf("asm-9.11.1.jar", "asm-commons-9.11.1.jar")
        relocate("same", 0, *jars, requiredAsm = bundled)
        for (required in listOf(
            setOf("asm-9.12.jar", "asm-commons-9.12.jar"),
            bundled + "asm-util-9.11.1.jar",
            setOf("asm-9.11.1.jar"),
            emptySet(),
        )) {
            val e = assertThrows(GradleException::class.java) { relocate("bad", 0, *jars, requiredAsm = required) }
            assertTrue("ASM" in e.message!!) { e.message }
        }
    }

    @Test
    fun `配る jar の検査は、同梱の漏れと移し忘れた参照を見つける`() {
        val engine = byteArrayOf(1, 2, 3)
        val nested = "META-INF/jarjar/engine.jar" to engine
        val allowed = setOf("kibi/Loader")
        fun problems(vararg entries: Pair<String, ByteArray>) = CheckBundledEngine.problems(jar("mod.jar", *entries), engine, allowed)
        val asm = listOf("org/objectweb/asm/Type")
        assertEquals(
            emptyList<String>(),
            problems(nested, "kibi/Loader.class" to classBytes("kibi/Loader", calls = asm), "kibi/Loader\$1.class" to classBytes("kibi/Loader\$1", calls = asm)),
        )
        assertEquals(1, problems().size)
        assertEquals(1, problems(nested, "kibi/Other.class" to classBytes("kibi/Other", calls = asm)).size)
        assertEquals(1, problems(nested, "kibi/Loader.class" to classBytes("kibi/Loader", calls = listOf("run/endive/wasm/Parser"))).size)
        assertEquals(1, problems(nested, "META-INF/jarjar/runtime-1.3.1.jar" to byteArrayOf(9)).size)
    }
}
