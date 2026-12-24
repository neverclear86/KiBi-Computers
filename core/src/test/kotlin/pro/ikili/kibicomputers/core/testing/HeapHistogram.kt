package pro.ikili.kibicomputers.core.testing

import java.lang.management.ManagementFactory
import javax.management.ObjectName

/** 生きているオブジェクトの量（`GC.class_histogram`。数える前に full GC が走る）。読み取った後の差で比べる */
internal object HeapHistogram {
    private val ROW = Regex("""^\s*\d+:\s+\d+\s+(\d+)\s+\S""")

    /** 生きているオブジェクトの合計（バイト） */
    fun liveBytes(): Long {
        val text = ManagementFactory.getPlatformMBeanServer().invoke(
            ObjectName("com.sun.management:type=DiagnosticCommand"),
            "gcClassHistogram",
            arrayOf<Any>(emptyArray<String>()),
            arrayOf("[Ljava.lang.String;"),
        ) as String
        val rows = text.lineSequence().mapNotNull { ROW.find(it) }.map { it.groupValues[1].toLong() }.toList()
        check(rows.isNotEmpty()) { "ヒストグラムを読めない: ${text.take(300)}" }
        return rows.sum()
    }
}
