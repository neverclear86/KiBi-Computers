package pro.ikili.kibicomputers.core.testing

import org.junit.jupiter.api.Assertions.assertTrue

/**
 * 検査器（仕様のテスト・変換の比べなど）の「既知の差」の一覧（#1262）。鍵は検査器が決める名前（例: `block:12 [燃料 1]`）で、
 * 理由と Issue を付けて挙げる。挙げていない失敗と、挙げたのに失敗しなくなったものの、どちらでも落とす（[assertMatches]）。
 *
 * ```kotlin
 * val known = KnownDifferences {
 *     differ("Endive の誤り", 1271, listOf("block + br [基準]"))
 * }
 * ```
 */
internal class KnownDifferences(build: Builder.() -> Unit = {}) {
    /** [issue] は、差をなくすか決めた Issue。直さないと決めた制限で、専用の Issue がなければ `null`（[reason] に決めた所を書く） */
    class Difference(val reason: String, val issue: Int?) {
        override fun toString(): String = reason + if (issue == null) "" else "（#$issue）"
    }

    class Builder {
        internal val entries = LinkedHashMap<String, Difference>()
        internal val unstable = HashSet<String>()

        /** [names] を、同じ理由の既知の差として足す */
        fun differ(reason: String, issue: Int?, names: Collection<String>) {
            require(names.isNotEmpty()) { "名前がない: $reason" }
            for (n in names) require(entries.put(n, Difference(reason, issue)) == null) { "既知の差 $n が 2 回ある" }
        }

        /**
         * [differ] と同じだが、起きるかどうかが実行する環境（JVM の版、JIT のコンパイルの進み方）で決まる差。失敗しなくなっても落とさないので、
         * 同じ環境でも結果が変わりうるものにだけ使う
         */
        fun mayDiffer(reason: String, issue: Int?, names: Collection<String>) {
            differ(reason, issue, names)
            unstable += names
        }
    }

    private val builder = Builder().apply(build)
    private val entries: Map<String, Difference> get() = builder.entries

    /** 失敗 [failures]（名前 → 何が違ったか）が、この一覧とちょうど同じでなければ、違いの文。同じなら `null` */
    fun mismatch(failures: Map<String, String>): String? {
        val unexpected = failures.filterKeys { it !in entries }
        val fixed = entries.filterKeys { it !in failures && it !in builder.unstable }
        if (unexpected.isEmpty() && fixed.isEmpty()) return null
        return "一覧にない失敗（${unexpected.size} 件）:\n" + unexpected.entries.joinToString("\n") { "  ${it.key}: ${it.value}" } +
            "\n失敗しなくなったもの（一覧から外す。${fixed.size} 件）:\n" + fixed.entries.joinToString("\n") { "  ${it.key}: ${it.value}" }
    }

    fun assertMatches(failures: Map<String, String>) {
        val message = mismatch(failures)
        assertTrue(message == null) { message }
    }
}
