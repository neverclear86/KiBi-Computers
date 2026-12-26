package pro.ikili.kibicomputers.core.runtime.component

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.engine.endive.log.SystemLogger
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader

/**
 * 検証器のクラスが足りない（製品の環境で jar の同梱が漏れた）ときも、[ComponentLoader.load] は
 * [pro.ikili.kibicomputers.core.runtime.WasmLoadException] を投げる（#262）。
 *
 * 同梱の jar（#1302）の Endive のログのクラスだけが見つからないクラスローダーで、core のクラスを読み直して確かめる。
 */
class ComponentValidatorLinkageTest {
    @Test
    fun `検証器のクラスが読めなくてもWasmLoadExceptionになる`() {
        val entries = System.getProperty("java.class.path").split(File.pathSeparator).filter { it.isNotEmpty() }
        WithoutEndiveLog(entries).use { loader ->
            val loaderClass = loader.loadClass(ComponentLoader::class.java.name)
            assertTrue(loaderClass.classLoader === loader)
            val instance = loaderClass.getField("INSTANCE").get(null)
            val load = loaderClass.declaredMethods.single { it.name == "load\$default" }
            val empty = byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00)
            // 1 回目はクラスの読み込みの失敗、2 回目以降は初期化に失敗したクラスの再利用。どちらも包む
            repeat(2) {
                val e = try {
                    load.invoke(null, instance, empty, null, null, null, null, null, 0b111110, null)
                    null
                } catch (e: InvocationTargetException) {
                    e.targetException
                }
                assertEquals("pro.ikili.kibicomputers.core.runtime.WasmLoadException", e?.javaClass?.name) { "包まれていない: $e" }
                assertTrue(e!!.message!!.contains("内部の失敗")) { e.message }
                assertTrue(e.cause is LinkageError) { "原因: ${e.cause}" }
            }
            assertTrue(loader.hidden.isNotEmpty()) { "Endive のログのクラスを引いていない" }
        }
    }

    private class WithoutEndiveLog(entries: List<String>) :
        URLClassLoader(entries.map { File(it).toURI().toURL() }.toTypedArray(), getPlatformClassLoader()) {
        val hidden = mutableSetOf<String>()

        override fun findClass(name: String): Class<*> {
            if (!name.startsWith(LOG_PACKAGE)) return super.findClass(name)
            hidden += name
            throw ClassNotFoundException(name)
        }
    }

    private companion object {
        val LOG_PACKAGE: String = SystemLogger::class.java.packageName + "."
    }
}
