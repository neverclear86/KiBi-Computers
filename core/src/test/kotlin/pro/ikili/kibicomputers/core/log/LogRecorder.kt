package pro.ikili.kibicomputers.core.log

import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * ログに出したものを拾う（core のテストでは System.Logger が JUL に流れる）。[fresh] はテストごとに別の名前のロガー、
 * [capture] は本番の名前のロガーから拾う。[onPublish] は、出したスレッドでその場で呼ぶ
 */
internal class LogRecorder private constructor(name: String, private val onPublish: () -> Unit) : AutoCloseable {
    // JUL のロガーは弱参照で持たれるので、ここで持ったままにする
    private val jul: Logger = Logger.getLogger(name)
    private val oldLevel: Level? = jul.level
    private val oldUseParent = jul.useParentHandlers
    private val records: MutableList<LogRecord> = Collections.synchronizedList(ArrayList())
    val logger: System.Logger = System.getLogger(name)

    private val handler = object : Handler() {
        override fun publish(record: LogRecord) {
            records += record
            onPublish()
        }

        override fun flush() = Unit

        override fun close() = Unit
    }

    init {
        jul.useParentHandlers = false
        jul.level = Level.ALL
        jul.addHandler(handler)
    }

    fun records(): List<LogRecord> = synchronized(records) { records.toList() }

    fun messages(): List<String> = records().map { it.message }

    override fun close() {
        jul.removeHandler(handler)
        jul.level = oldLevel
        jul.useParentHandlers = oldUseParent
    }

    companion object {
        private val seq = AtomicInteger()

        fun fresh(): LogRecorder = LogRecorder("kibicomputers.test.recorder-${seq.incrementAndGet()}") {}

        fun capture(name: String, onPublish: () -> Unit = {}): LogRecorder = LogRecorder(name, onPublish)
    }
}
