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
 *
 * 名前だけで挙げた差は、別の所の失敗に変わっても通る。失敗の文に場所が出る検査器は、[Builder.differAt] で場所まで決める。
 */
internal class KnownDifferences(build: Builder.() -> Unit = {}) {
    /** [issue] は、差をなくすか決めた Issue。直さないと決めた制限で、専用の Issue がなければ `null`（[reason] に決めた所を書く） */
    class Difference(val reason: String, val issue: Int?, val failure: String? = null) {
        override fun toString(): String = reason + if (issue == null) "" else "（#$issue）"
    }

    class Builder {
        internal val entries = LinkedHashMap<String, Difference>()
        internal val unstable = HashSet<String>()

        /** [names] を、同じ理由の既知の差として足す */
        fun differ(reason: String, issue: Int?, names: Collection<String>) {
            require(names.isNotEmpty()) { "名前がない: $reason" }
            for (n in names) add(n, Difference(reason, issue))
        }

        /**
         * [differ] と同じだが、失敗の文も決める。[failures] は「名前 → 失敗の文に含まれるはずの部分」。
         * 失敗していても、この部分を含まなければ（別の所で落ちるようになったら）落とす
         */
        fun differAt(reason: String, issue: Int?, failures: Map<String, String>) {
            require(failures.isNotEmpty()) { "名前がない: $reason" }
            for ((n, failure) in failures) {
                require(failure.isNotBlank()) { "既知の差 $n の失敗の文が空" }
                add(n, Difference(reason, issue, failure))
            }
        }

        private fun add(name: String, difference: Difference) {
            require(entries.put(name, difference) == null) { "既知の差 $name が 2 回ある" }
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

    /** 失敗の文を決めずに（[Builder.differAt] を使わずに）挙げた名前 */
    val unpinned: Set<String> get() = entries.filterValues { it.failure == null }.keys

    /** 失敗 [failures]（名前 → 何が違ったか）が、この一覧とちょうど同じでなければ、違いの文。同じなら `null` */
    fun mismatch(failures: Map<String, String>): String? {
        val unexpected = failures.filterKeys { it !in entries }
        val fixed = entries.filterKeys { it !in failures && it !in builder.unstable }
        val moved = failures.filter { (name, actual) -> entries[name]?.failure?.let { it !in actual } == true }
        if (unexpected.isEmpty() && fixed.isEmpty() && moved.isEmpty()) return null
        return "一覧にない失敗（${unexpected.size} 件）:\n" + unexpected.entries.joinToString("\n") { "  ${it.key}: ${it.value}" } +
            "\n失敗しなくなったもの（一覧から外す。${fixed.size} 件）:\n" + fixed.entries.joinToString("\n") { "  ${it.key}: ${it.value}" } +
            "\n一覧と違う所で失敗したもの（${moved.size} 件）:\n" +
            moved.entries.joinToString("\n") { "  ${it.key}: 期待する部分「${entries.getValue(it.key).failure}」がない: ${it.value}" }
    }

    fun assertMatches(failures: Map<String, String>) {
        val message = mismatch(failures)
        assertTrue(message == null) { message }
    }
}
