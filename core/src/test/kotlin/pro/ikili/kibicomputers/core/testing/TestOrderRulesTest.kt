package pro.ikili.kibicomputers.core.testing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * 順と時間に頼るテストの書き方（#1376。`docs/design/verification.md`）のうち、ソースから見分けられる形が増えたら落とす。
 * 読むのは core のテストと、接続層の GameTest のソース（`gametest/` の下か、名前に `GameTest` を含むファイル）。
 *
 * - `Collections.synchronized*`（形 C）: 反復は呼ぶ側が同期しないと守られない。どうしても要るときは、直前の行に
 *   `// 順の検査の例外: <理由>` を書く
 * - GameTest の関数が `runAfterDelay`・`runAtTickTime` で自分を呼び直す形（形 A）: 自分で数えた tick の数で待ちを打ち切ることになる
 */
class TestOrderRulesTest {
    private val synchronizedWrapper =
        Regex("""\bsynchronized(List|Set|Map|SortedSet|SortedMap|NavigableSet|NavigableMap|Collection)\s*[(<]""")
    private val exception = Regex("""//\s*順の検査の例外:\s*\S""")
    private val function = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?(\w+)\s*\(""")
    private val schedule = Regex("""\brun(?:AfterDelay|AtTickTime)\s*\(""")

    /**
     * [text] のコメントと文字列・文字のリテラルの中身を空白にする（改行は残すので、行と位置は変わらない）。
     * 文字列の中の `${'$'}{ }` の式はコードとして読む
     */
    private fun code(text: String): String {
        val out = StringBuilder(text)
        fun blank(from: Int, to: Int) {
            for (i in from until minOf(to, out.length)) if (out[i] != '\n' && out[i] != '\r') out.setCharAt(i, ' ')
        }

        fun endOf(from: Int, mark: String): Int = text.indexOf(mark, from).let { if (it < 0) text.length else it }

        /** [start] からコードを読む。[inTemplate] なら、対応する `}` の位置を返す */
        fun scan(start: Int, inTemplate: Boolean): Int {
            var i = start
            var depth = 0
            while (i < text.length) {
                when {
                    text.startsWith("//", i) -> {
                        val end = endOf(i, "\n")
                        blank(i, end)
                        i = end
                    }
                    text.startsWith("/*", i) -> {
                        val end = endOf(i + 2, "*/") + 2
                        blank(i, end)
                        i = end
                    }
                    text.startsWith("\"\"\"", i) -> {
                        val end = endOf(i + 3, "\"\"\"") + 3
                        blank(i + 3, end - 3)
                        i = end
                    }
                    text[i] == '"' -> {
                        var j = i + 1
                        while (j < text.length && text[j] != '"' && text[j] != '\n') {
                            when {
                                text[j] == '\\' -> {
                                    blank(j, j + 2)
                                    j += 2
                                }
                                text.startsWith("\${", j) -> j = scan(j + 2, inTemplate = true) + 1
                                else -> {
                                    blank(j, j + 1)
                                    j++
                                }
                            }
                        }
                        i = j + 1
                    }
                    text[i] == '\'' -> {
                        var j = i + 1
                        while (j < text.length && text[j] != '\'' && text[j] != '\n') j += if (text[j] == '\\') 2 else 1
                        blank(i + 1, j)
                        i = j + 1
                    }
                    text[i] == '{' -> {
                        depth++
                        i++
                    }
                    text[i] == '}' -> {
                        if (inTemplate && depth == 0) return i
                        depth--
                        i++
                    }
                    else -> i++
                }
            }
            return text.length
        }
        scan(0, inTemplate = false)
        return out.toString()
    }

    private fun lineOf(text: String, index: Int): Int = text.substring(0, index).count { it == '\n' } + 1

    /** `Collections.synchronized*` を使う行（例外の印のないもの） */
    private fun synchronizedLines(text: String): List<Int> {
        val raw = text.lines()
        return code(text).lines().withIndex().filter { (i, line) ->
            !line.trimStart().startsWith("import ") && synchronizedWrapper.containsMatchIn(line) &&
                !exception.containsMatchIn(raw[i]) && !(i > 0 && exception.containsMatchIn(raw[i - 1]))
        }.map { it.index + 1 }
    }

    /** [open]（`(` か `{`）に対応する閉じかっこの位置。なければ末尾 */
    private fun closing(code: String, open: Int): Int {
        val (from, to) = if (code[open] == '(') '(' to ')' else '{' to '}'
        var depth = 0
        for (i in open until code.length) {
            if (code[i] == from) depth++
            if (code[i] == to && --depth == 0) return i
        }
        return code.length
    }

    /** 関数が `runAfterDelay`・`runAtTickTime` で自分を呼び直す行 */
    private fun rescheduledLines(text: String): List<Int> {
        val code = code(text)
        val found = sortedSetOf<Int>()
        for (declaration in function.findAll(code)) {
            val name = declaration.groupValues[1]
            val parameters = closing(code, declaration.range.last)
            // 本体は、引数の後の最初の `{`（式の本体 `= …` の中の `{` でもよい。次の宣言より前に限る）
            val body = code.indexOf('{', parameters)
            val next = function.find(code, parameters)?.range?.first ?: code.length
            if (body < 0 || body > next) continue
            val end = closing(code, body)
            val call = Regex("""(?<![\w.])${Regex.escape(name)}\s*\(|::${Regex.escape(name)}\b""")
            var match = schedule.find(code, body)
            while (match != null && match.range.first < end) {
                val arguments = closing(code, match.range.last)
                var scheduled = code.substring(match.range.last, minOf(arguments + 1, code.length))
                var after = arguments + 1
                while (after < code.length && code[after].isWhitespace()) after++
                if (after < code.length && code[after] == '{') scheduled += code.substring(after, minOf(closing(code, after) + 1, code.length))
                if (call.containsMatchIn(scheduled)) found += lineOf(code, match.range.first)
                match = schedule.find(code, match.range.last)
            }
        }
        return found.toList()
    }

    private fun kotlinAndJava(dir: File): Sequence<File> =
        dir.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }

    private val coreTests: List<File> by lazy { kotlinAndJava(File("src/test")).sortedBy { it.path }.toList() }

    // 選び方は、core/build.gradle.kts の入力（gameTestSources）と同じ形にする（入力にないファイルを読むと、変えても検査が走らない）
    private val gameTests: List<File> by lazy {
        File("..").listFiles { f -> f.isDirectory && f.name.startsWith("platform-") }.orEmpty()
            .flatMap { kotlinAndJava(File(it, "src")).toList() }
            .filter { "/gametest/" in it.invariantSeparatorsPath || "GameTest" in it.name }
            .sortedBy { it.path }
    }

    private fun violations(files: List<File>, lines: (String) -> List<Int>): List<String> =
        files.flatMap { f -> lines(f.readText()).map { "${f.invariantSeparatorsPath}:$it" } }

    @Test
    fun `読むソースが見つかる`() {
        assertTrue(coreTests.size > 200, "core のテストが見つからない: ${coreTests.size}")
        assertTrue(gameTests.size > 20, "GameTest のソースが見つからない: ${gameTests.map { it.name }}")
    }

    @Test
    fun `テストは、同期していても反復が守られないコレクションを使わない`() {
        assertEquals(
            emptyList<String>(),
            violations(coreTests + gameTests, ::synchronizedLines),
            "CopyOnWriteArrayList・ConcurrentHashMap（newKeySet）を使う（docs/design/verification.md の形 C）",
        )
    }

    @Test
    fun `GameTestは、自分を呼び直して数えたtickで待ちを打ち切らない`() {
        assertEquals(
            emptyList<String>(),
            violations(gameTests, ::rescheduledLines),
            "thenWaitUntil・succeedWhen で状態を待ち、上限は timeoutTicks に任せる（docs/design/verification.md の形 A）",
        )
    }

    @Test
    fun `わざと悪い書き方を足すと、同期していないコレクションの検査が落ちる`() {
        val bad = """
            val a = java.util.Collections.synchronizedList(ArrayList<Int>())
            val b = Collections.synchronizedMap(HashMap<Int, Int>())
            // 順の検査の例外:
            val c = Collections.synchronizedSet(HashSet<Int>())
        """.trimIndent()
        assertEquals(listOf(1, 2, 4), synchronizedLines(bad), "理由のない例外の印は数えない")
        assertEquals(listOf(1), synchronizedLines("val s = \"${'$'}{Collections.synchronizedList(x)}\""), "文字列の中の式はコード")
        val good = """
            import java.util.Collections.synchronizedList
            // Collections.synchronizedList(x) は使わない
            /* synchronizedMap(x) */
            val s = "synchronizedList("
            // 順の検査の例外: 同一性で引く
            val m = Collections.synchronizedMap(IdentityHashMap<Any, Any>())
            val l = CopyOnWriteArrayList<Int>()
        """.trimIndent()
        assertEquals(emptyList<Int>(), synchronizedLines(good))
    }

    @Test
    fun `わざと悪い書き方を足すと、数えたtickで打ち切る待ちの検査が落ちる`() {
        val bad = """
            fun test(helper: GameTestHelper) {
                fun poll(left: Int) {
                    if (!ready()) {
                        helper.assertTrue(left > 0, "not ready (${'$'}{left})")
                        helper.runAfterDelay(1) { poll(left - 1) }
                    }
                }
                poll(200)
            }
            private fun again(helper: GameTestHelper) {
                helper.runAtTickTime(helper.tick + 1, ::again)
            }
        """.trimIndent()
        assertEquals(listOf(5, 11), rescheduledLines(bad))
        val good = """
            fun test(helper: GameTestHelper) {
                helper.runAfterDelay(1) { then(helper) }
                // helper.runAfterDelay(1) { test(helper) }
                helper.startSequence().thenWaitUntil { ready() }.thenSucceed()
            }
            fun then(helper: GameTestHelper) = helper.succeed()
        """.trimIndent()
        assertEquals(emptyList<Int>(), rescheduledLines(good))
    }
}
