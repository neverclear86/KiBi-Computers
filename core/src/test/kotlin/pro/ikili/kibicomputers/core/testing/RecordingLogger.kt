package pro.ikili.kibicomputers.core.testing

import java.util.ResourceBundle
import java.util.concurrent.CopyOnWriteArrayList

/** 出したものを拾う [System.Logger] */
internal class RecordingLogger : System.Logger {
    data class Line(val level: System.Logger.Level, val message: String, val thrown: Throwable?)

    val lines: MutableList<Line> = CopyOnWriteArrayList()

    override fun getName(): String = "test"

    override fun isLoggable(level: System.Logger.Level): Boolean = true

    override fun log(level: System.Logger.Level, bundle: ResourceBundle?, msg: String?, thrown: Throwable?) {
        lines += Line(level, msg ?: "", thrown)
    }

    // 既定の log(level, msg) は params に null の配列を渡して、下の vararg の Kotlin の実装が NPE になるので、ここで受ける
    override fun log(level: System.Logger.Level, msg: String?) {
        lines += Line(level, msg ?: "", null)
    }

    override fun log(level: System.Logger.Level, bundle: ResourceBundle?, format: String?, vararg params: Any?) {
        lines += Line(level, format ?: "", null)
    }

    fun of(level: System.Logger.Level): List<Line> = lines.toList().filter { it.level == level }
}
