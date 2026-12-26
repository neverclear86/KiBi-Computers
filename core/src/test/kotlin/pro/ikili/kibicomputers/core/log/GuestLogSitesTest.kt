package pro.ikili.kibicomputers.core.log

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * [GuestLogLimiter] を通さずにログを出す所（#1198、ADR 1198）は、ファイルごとの数を [ALLOWED] に書いたものだけにする。
 * 一覧より増えても減っても落とす。台の分かるログを直に足して、ゲストが行数を決められる出口がまた増えるのを止める。
 *
 * 見るのは [PACKAGES]（台・ゲストの操作が届く所）のソースの行のうち、ロガーの `log`、`PermitPool.logSafely`、`MachineErrorListener` への
 * `report(errors, …)`。見ないのは、保存と運用の `persist` と、間引く側の `log`。
 *
 * 見つけられないもの: 数を変えずに 1 つを別の 1 つに置き換える直し、ここに書いた形でない出し方（新しい包みの関数）。
 */
class GuestLogSitesTest {
    private val root = File("src/main/kotlin/pro/ikili/kibicomputers/core")

    private fun sitesIn(text: String): Int = text.lines().map { it.trim() }
        .filter { !it.startsWith("*") && !it.startsWith("//") && !it.startsWith("/*") && !DECLARATION.containsMatchIn(it) }
        .sumOf { CALL.findAll(it).count() }

    @Test
    fun `GuestLogLimiterを通さないログの数は、ファイルごとの一覧とちょうど一致する`() {
        val files = PACKAGES.flatMap { p -> File(root, p).walkTopDown().filter { it.extension == "kt" }.toList() }
        assertTrue(files.size > 150, "ソースが見つからない: ${files.size}")
        val found = files.associate { it.relativeTo(root).invariantSeparatorsPath to sitesIn(it.readText()) }.filterValues { it > 0 }
        assertEquals(
            ALLOWED.toSortedMap().entries.joinToString("\n"),
            found.toSortedMap().entries.joinToString("\n"),
            "ログを足すときは、ゲストの操作がきっかけで台の分かるものは GuestLogLimiter に種類を足して通す。" +
                "通さないものは、行数が抑えられる理由を ADR 1198 の「そのままにしたもの」に書いて、この一覧の数を直す",
        )
    }

    @Test
    fun `わざとログの呼び出しを足すと、数える`() {
        val bad = """
            LOG.log(System.Logger.Level.WARNING, "a")
            GC_RECOUNT_LOG.log(
            if (t == null) log.log(level, msg) else log.log(level, msg, t)
            logger?.log(level) { "b" }
            logSafely(System.Logger.Level.INFO, null) {
            report(errors, "c", t)
        """.trimIndent()
        assertEquals(7, sitesIn(bad))
        val good = """
            // LOG.log(level, "a")
             * `LOG.log(` を直に呼ばない
            private inline fun logSafely(level: System.Logger.Level, failure: Throwable?, message: () -> String) {
            internal fun report(errors: MachineErrorListener, message: String, error: Throwable) {
            reportGuestLog(GuestLogLimiter.Kind.AUTO_MOUNT) { "d" }
            val x = Math.log(2.0)
        """.trimIndent()
        assertEquals(0, sitesIn(good))
    }

    private companion object {
        val PACKAGES = listOf("computer", "device", "display", "input", "kernel", "machine", "runtime", "wasi")

        val CALL = Regex("""(?<!\bMath)\??\.log\s*[(\{]|\blogSafely\s*[(\{]|\breport\(errors\b""")

        /** 包みの宣言の行は数えない */
        val DECLARATION = Regex("""\bfun\s+(?:logSafely|report)\(""")

        /** 「ファイル → 数」。行数を抑えている理由は、ADR 1198 の表にある */
        val ALLOWED: Map<String, Int> = mapOf(
            // DeviceFailureLog が間引く（#679）
            "device/DeviceFailureLog.kt" to 5,
            // 接続層の例外（reportHostFailure。4）、インタプリタの DEBUG、ディスクの挿し抜き、フォルダの作り直し、復元の後段の失敗
            "kernel/Machine.kt" to 8,
            // 復元（台を戻すときだけ）
            "kernel/boot/MachineRestore.kt" to 6,
            // 起動時の 1 回
            "kernel/process/BundledModules.kt" to 1,
            // Dispatcher.noteFailure が 1,200 tick に 1 回に間引く
            "kernel/sched/Dispatcher.kt" to 1,
            // PermitPool が間引く（#870）
            "kernel/sched/PermitPool.kt" to 5,
            // 接続層の MachineErrorListener へ: tick の例外、止められなかった、CRASHED
            "machine/MachineManager.kt" to 3,
            // 段階ごとに、最初と通算が 10 倍になるたび
            "runtime/component/ValidatorFailureLog.kt" to 2,
            // 直接の読み込み（テスト）の道だけ
            "runtime/component/link/ComponentProgram.kt" to 1,
            // インタプリタに回した理由ごとに間引く
            "runtime/endive/CompileFallbackLog.kt" to 2,
            // GC の数え直しの失敗（インスタンスごとに 1 回）
            "runtime/endive/EndiveRuntime.kt" to 1,
        )
    }
}
