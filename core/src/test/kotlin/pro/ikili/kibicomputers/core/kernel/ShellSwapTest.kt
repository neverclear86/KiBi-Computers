package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.kernel.ShellFixture.Typed
import java.nio.file.Files
import java.nio.file.Path

/**
 * シェルの台本の途中で、台を何度も保存・復元して入れ替え、続きが入れ替えない実行と同じになることを確かめる検査器（#1286）。
 *
 * 期待値は、同じ前提（init としてのシェル、同じ根・燃料・RAM）で、入れ替えずに流した出力。入れ替えのたびに、保存した台と戻した台の
 * 状態も突き合わせる（[MachineSwapper]）。位置は種で決める。`-Pkibi.machineSwap.seed=<種>`・`-Pkibi.machineSwap.rounds=<回数>`
 * （回ごとに種を 1 つ進める）で変えられる。落ちたら、種・位置・世代のファイルを `core/build/machine-swap/` に残す（[SwapReport]）。
 *
 * 新しいカーネルのオブジェクト・デバイス・待ちを足したら、それで待つ・それを開いたまま進む台本を 1 本足す（`docs/design/verification.md`）
 */
class ShellSwapTest {
    @TempDir
    lateinit var dir: Path

    private val d = "$"
    private val firstSeed = System.getProperty("kibi.machineSwap.seed")?.toLong() ?: 1286L
    private val rounds = System.getProperty("kibi.machineSwap.rounds")?.toInt() ?: 1

    /**
     * [script] を `sh -c` で、入れ替えずに 1 回と、入れ替えながら流して、画面の全文と終了コードを比べる。
     * [minSwaps] は、入れ替えの回数の下限（空振りを落とす。全体と差分の両方の世代から戻したことも確かめる）。[verify] は台本ごとの追加の確かめ
     */
    private fun check(
        name: String,
        script: String,
        interval: IntRange = 3..7,
        minSwaps: Int = 4,
        plan: (Long) -> SwapPlan = { SwapPlan(it, interval) },
        fuelPerTick: Long = 10_000_000L,
        commands: List<String> = emptyList(),
        tmpfs: Boolean = false,
        freshPrograms: Int = 0,
        verify: (MachineSwapper) -> Unit = {},
    ) = rounds(name) { report, store, seed ->
        fun run(plan: SwapPlan?) =
            ShellFixture.run(listOf("-c", script.trimIndent()), swapping = ShellFixture.Swapping(plan, store, report, fuelPerTick, commands, tmpfs, freshPrograms))
        val expected = run(null)
        report.line("入れ替えない実行: 終了コード ${expected.exitCode}、画面の終わり:\n${expected.console.takeLast(2_000)}")
        val actual = run(plan(seed))
        assertEquals(expected.raw, actual.raw, "画面")
        assertEquals(expected.exitCode, actual.exitCode, "終了コード")
        assertEnough(actual, minSwaps)
        assertBothGenerations(actual)
        verify(actual.swapper!!)
    }

    private fun assertEnough(result: ShellFixture.Result, minSwaps: Int) =
        assertTrue(result.swapper!!.swaps >= minSwaps, "入れ替えが ${result.swapper.swaps} 回しかない（下限 $minSwaps）")

    private fun assertBothGenerations(result: ShellFixture.Result) = result.swapper!!.let {
        assertTrue(it.deltaSwaps >= 1 && it.fullSwaps >= 1, "全体と差分の両方から戻していない: 差分 ${it.deltaSwaps}・全体 ${it.fullSwaps}")
    }

    private fun rounds(name: String, body: (SwapReport, Path, Long) -> Unit) = repeat(rounds) { round ->
        val seed = firstSeed + round
        val store = dir.resolve("$name-$seed")
        val report = SwapReport("$name-$seed", store)
        report.guard { body(report, store, seed) }
        println("$name\n$report")
    }

    @Test
    fun `多段パイプと、パイプとTTYの容量を超える出力`() = check(
        "pipes",
        """
        seq 1 6000 | cat | cat
        seq 1 3000 | grep 7 | sort -r | cat | head -n 5
        seq 1 2000 | tee /tmp/t | wc -l
        cat /tmp/t | { read a; read b; echo first ${d}a ${d}b; } | cat
        false | true | exitwith 4; echo st ${d}?
        """,
        commands = listOf("seq", "grep", "sort", "head", "tee", "wc"),
    )

    @Test
    fun `大小のヒアドキュメント`() {
        val body = (1..600).joinToString("\n") { "line $it of the large document ${d}x" }
        val script = "x=42\ncat <<E1\nsmall ${d}x ${d}(echo sub)\nE1\n" +
            "cat <<E2 | cat | tail -n 3\n$body\nE2\n" +
            "cat <<'E3' >/tmp/o\n$body\nE3\n" +
            "wc -l </tmp/o\n" +
            "while read l; do echo \"<${d}l>\"; done <<E4\na\nb ${d}x\nc\nE4\n" +
            "{ cat; echo after; } <<E5 | cat\ngroup\nE5\n" +
            "y=${d}(cat <<E6\nin a substitution\nE6\n); echo \"${d}y\"\n"
        check("heredocs", script, commands = listOf("tail", "wc"))
    }

    @Test
    fun `fdの付け替え`() = check(
        "fds",
        """
        for r in 1 2 3; do
        errout one 2>&1 | cat
        exec 3>/tmp/three
        echo to three >&3; errout err three 2>&3
        { echo out; errout err; } >/tmp/both 2>&1
        exec 4</tmp/both
        read a <&4; echo "read ${d}a"; read b <&4; echo "read ${d}b"
        exec 4<&-
        { echo swapped; errout to out; } 3>&1 1>&2 2>&3 | cat
        echo more >&3; exec 3>&-
        cat /tmp/three
        ( echo sub; errout suberr ) 2>/dev/null >/tmp/s || echo nodev
        for i in 1 2 3; do echo loop ${d}i; errout e ${d}i 2>&1; done >/tmp/loop
        cat </tmp/loop
        done
        """,
    )

    @Test
    fun `入れ子のコマンド置換と、燃料が尽きる計算`() = check(
        "substitutions",
        """
        a=${d}(echo one ${d}(echo two ${d}(echo three | cat)) | cat); echo "${d}a"
        fact() { if [ ${d}1 -le 1 ]; then echo 1; else r=${d}(fact ${d}((${d}1 - 1))); echo ${d}((r * ${d}1)); fi; }
        fact 5
        n=0; s=0; while [ ${d}n -lt 1500 ]; do n=${d}((n + 1)); s=${d}(( (s * 31 + n) % 1000003 )); done; echo ${d}s
        z=${d}(seq 1 1200); echo ${d}{#z}
        """,
        fuelPerTick = 400_000L,
        commands = listOf("seq"),
    )

    @Test
    fun `背景ジョブとwait`() = check(
        "jobs",
        """
        for r in 1 2; do
        exitwith 3 & a=${d}!; exitwith 4 & b=${d}!
        wait ${d}a; echo a ${d}?; wait ${d}b; echo b ${d}?
        ( echo in; cat /tmp/none 2>/tmp/e; exitwith 5 ) >/tmp/bg & wait ${d}!; echo sub ${d}?; cat /tmp/bg /tmp/e
        for i in 1 2 3 4; do nap >/tmp/n${d}i & done; wait; cat /tmp/n1 /tmp/n2 /tmp/n3 /tmp/n4
        seq 1 1500 | cat >/tmp/big & wait; tail -n 1 /tmp/big
        done
        """,
        commands = listOf("seq", "tail"),
    )

    @Test
    fun `killの直後`() = check(
        "kills",
        // 組み込みの kill は起こした直後に届くので、nap で hang が動き出すのを待ってから送る
        """
        for i in 1 2; do
        hang & h=${d}!; nap; kill ${d}h; wait ${d}h; echo builtin ${d}?
        hang & h=${d}!; /bin/kill -9 ${d}h; wait ${d}h; echo outer ${d}?
        ( hang ) & h=${d}!; nap; kill ${d}h; wait ${d}h; echo paren ${d}?
        hang & nap; kill %1; wait ${d}!; echo job ${d}?
        ( hang; true ) & h=${d}!; nap; kill -- -${d}h; wait ${d}h; echo group ${d}?
        done
        """,
        plan = { SwapPlan(it, 3..7, afterKill = true) },
        verify = { assertTrue(it.killSwaps >= 3, "kill の直後の入れ替えが ${it.killSwaps} 回") },
    )

    @Test
    fun `開いたままのファイルを読み書きするループと、メモリのtmp`() = check(
        "loops",
        """
        for i in 1 2 3 4 5 6 7 8; do echo line ${d}i; done >/tmp/in
        exec 5>>/home/log
        while read w n; do echo "${d}n ${d}w"; echo ${d}n >>/tmp/out; echo log ${d}n >&5; args ${d}n; done </tmp/in | cat
        exec 5>&-
        cat /tmp/out /home/log
        mv /tmp/in /tmp/moved; wc -l /tmp/moved; rm /tmp/moved; ls /tmp
        """,
        commands = listOf("mv", "rm", "wc", "ls"),
        tmpfs = true,
    )

    @Test
    fun `子のプログラムの読み込みを待つ間に入れ替えても、続きは同じ`() = check(
        "loading",
        """
        for i in 1 2 3 4 5 6 7 8; do /home/fresh${d}i/args ${d}i | cat; echo ${d}?; done
        """,
        minSwaps = 2,
        plan = { SwapPlan(it, 3..3, maxSwaps = 4, throughHostWaits = true) },
        freshPrograms = 8,
    )

    @Test
    fun `stepの終わりの知らせが遅れても、台本が終わる前に入れ替わる`() = check(
        "late-step-ends",
        """
        for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16; do echo line ${d}i | cat; done
        """,
        plan = { SwapPlan(it, 3..4, dropStepEnds = true) },
    )

    /** [typing] を会話的なシェルに打つ。画面は、復元の後の描き直しの分だけを除いて比べる。[Typed.swap] の入力の直後は、すべて入れ替える */
    private fun converse(name: String, typing: List<Typed>, minSwaps: Int, plan: (Long) -> SwapPlan) = rounds(name) { report, store, seed ->
        fun run(plan: SwapPlan?) = ShellFixture.run(emptyList(), swapping = ShellFixture.Swapping(plan, store, report, typing = typing))
        val expected = run(null)
        val actual = run(plan(seed))
        val expectedRows = ShellFixture.Screen(expected.raw).rows
        assertEquals(expectedRows, withoutRedraws(expectedRows), "台本の画面に、描き直しと見分けられない行がある")
        val rows = ShellFixture.Screen(actual.raw).rows
        val joined = withoutRedraws(rows)
        assertEquals(expectedRows.joinToString("\n"), joined.joinToString("\n"), "画面（描き直しを除いたもの）")
        assertTrue(rows.size - joined.size <= actual.swapper!!.redraws, "描き直しが、戻した回数（${actual.swapper.redraws}）より多い:\n${rows.joinToString("\n")}")
        assertEquals(expected.exitCode, actual.exitCode, "終了コード")
        assertEnough(actual, minSwaps)
        assertBothGenerations(actual)
        assertEquals(typing.count { it.swap }, actual.swapper.inputSwaps, "入力（Ctrl+C）の直後の入れ替えの回数")
    }

    /**
     * 復元の後の描き直しを除く。会話的なシェルは、戻ると次の行に、プロンプトと入力中の行を出し直して続ける（ADR 0087）ので、
     * プロンプトで始まり、次の行がその続きになっている行が、描き直す前の行
     */
    private fun withoutRedraws(rows: List<String>): List<String> = rows.filterIndexed { i, row ->
        val prompt = row == "$" || row == ">" || row.startsWith("$ ") || row.startsWith("> ")
        !(prompt && rows.getOrNull(i + 1)?.startsWith(row) == true)
    }

    @Test
    fun `入力待ちと行の途中`() = converse(
        "typing",
        listOf(
            Typed("echo par"),
            Typed("tial line\n", line = "$ echo par", swap = true),
            Typed("x=1; read v; echo got ${d}v\n"),
            Typed("typed for read\n", line = "", swap = true),
            Typed("for i in 1 2 3; do"),
            Typed("\n", line = "$ for i in 1 2 3; do"),
            Typed("args ${d}i ${d}x | cat\n", line = "> ", swap = true),
            Typed("done\n", line = "> "),
            Typed("cat <<E\n"),
            Typed("here ${d}x\n", line = "> "),
            Typed("E\n", line = "> ", swap = true),
            Typed("exit 7\n"),
        ),
        minSwaps = 5,
    ) { SwapPlan(it, 3..7, maxSwaps = 10) }

    @Test
    fun `Ctrl+Cの直後`() = converse(
        "interrupts",
        listOf(
            Typed("hang\n"),
            Typed(CTRL_C, line = "", foreground = "hang", swap = true),
            Typed("echo st ${d}?\n"),
            Typed("while true; do hang; done; echo not reached\n"),
            Typed(CTRL_C, line = "", foreground = "hang", swap = true),
            Typed("echo st ${d}?\n"),
            Typed("echo thrown away"),
            Typed(CTRL_C, line = "$ echo thrown away", swap = true),
            Typed("exit 3\n"),
        ),
        minSwaps = 3,
    ) { SwapPlan(it, 3..7) }

    @Test
    fun `描き直しの除き方は、続きになる行の前の、プロンプトの行だけを消す`() {
        assertEquals(
            listOf("$ echo a", "a", "$ echo ab", "b", "$"),
            withoutRedraws(listOf("$", "$ ec", "$ echo a", "a", "$ echo a", "$ echo ab", "b", "$")),
        )
        // 出力が二重に出た・違う行を打ったものは消さない
        for (rows in listOf(listOf("$ echo a", "a", "a", "$"), listOf("$ echo a", "$ echo b", "b"))) assertEquals(rows, withoutRedraws(rows))
    }

    /** [sabotage] で壊した入れ替えの、画面と期待値の組 */
    private fun sabotaged(sabotage: SwapPlan.Sabotage): Pair<String, String> {
        val store = dir.resolve("$sabotage")
        val script = "n=0; while [ ${d}n -lt 400 ]; do n=${d}((n + 1)); /bin/echo line ${d}n; done"
        fun run(plan: SwapPlan?) = ShellFixture.run(listOf("-c", script), swapping = ShellFixture.Swapping(plan, store, SwapReport("$sabotage", store)))
        val actual = run(SwapPlan(firstSeed, 3..5, maxSwaps = 2, sabotage = sabotage))
        assertEnough(actual, 1)
        return run(null).raw to actual.raw
    }

    @Test
    fun `わざと壊すと落ちる（閉じた台の出力が二重に出る・残った出力が欠ける）`() {
        val (once, twice) = sabotaged(SwapPlan.Sabotage.KEEP_OLD_SCREEN)
        assertNotEquals(once, twice, "二重に出た出力を見つけない")
        assertTrue(twice.length > once.length, "二重に出ていない")
        val (whole, lacking) = sabotaged(SwapPlan.Sabotage.DROP_PENDING_OUTPUT)
        assertNotEquals(whole, lacking, "欠けた出力を見つけない")
        assertTrue(lacking.length < whole.length, "欠けていない")
    }

    @Test
    fun `落ちたら、記録と世代のファイルを残す`() {
        val store = Files.createDirectories(dir.resolve("store/id"))
        Files.write(store.resolve("1.bin"), byteArrayOf(1, 2))
        val report = SwapReport("failed", dir.resolve("store"), dir.resolve("reports"))
        report.line("step 12 の後")
        assertThrows<IllegalStateException> { report.guard { error("比べて違った") } }
        val text = Files.readString(dir.resolve("reports/failed/report.txt"))
        assertTrue("step 12 の後" in text && "比べて違った" in text, text)
        assertTrue(Files.exists(dir.resolve("reports/failed/machines/id/1.bin")))
    }

    private companion object {
        const val CTRL_C = "\u0003"
    }
}
