package pro.ikili.kibicomputers.core.wasi.p1

import org.junit.jupiter.api.Assertions.assertEquals
import pro.ikili.kibicomputers.core.kernel.Harness
import pro.ikili.kibicomputers.core.kernel.eventually
import pro.ikili.kibicomputers.core.kernel.fd.StdioSource
import pro.ikili.kibicomputers.core.kernel.fd.StdioSpec
import pro.ikili.kibicomputers.core.kernel.obj.HandleRights
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.stateOf
import pro.ikili.kibicomputers.core.kernel.vfs.DiskFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.kernel.withLockValue
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.testing.KnownDifferences
import pro.ikili.kibicomputers.core.testing.TestJson
import pro.ikili.kibicomputers.core.wasi.p2.P2Testing
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readBytes
import kotlin.io.path.readText

/** wasi-testsuite のテスト 1 本。`<名前>.json` の指定を読んだもの（JSON がなければ、どれも既定値） */
internal data class WasiTestCase(
    /** 言語を付けた名前（`rust/renumber` など）。既知の差の一覧はこの名前で引く */
    val name: String,
    val wasm: Path,
    /** プログラム名（argv0）を含まない引数 */
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    /** preopen の `/` にするディレクトリ。`null` なら preopen を渡さない */
    val root: Path? = null,
    val exitCode: Int = 0,
    /** 標準出力。`null` なら比べない */
    val stdout: String? = null,
)

/**
 * 公開の wasi-testsuite の、WASI p1 のビルド済みのテストを動かす（#1202、ADR 1202）。版は `gradle/wasi-testsuite.properties` で固定し、
 * Gradle の `downloadWasiTestsuiteSource` が取得して展開する。
 *
 * 本番と同じ `Machine.exec`（燃料の挿入・待機点への変換・読み込みの上限）で動かす。CI の組に分かれるよう、クラスを分ける
 * （[WasiTestsuiteTest]・[WasiTestsuiteRustTest]）
 */
internal object WasiTestsuite {
    /** 1 本の期限。ふつうは 1 秒かからない。止まったテストを、名前の分かる失敗にするためのもの */
    private const val LIMIT_MILLIS = 60_000L

    private val dir: Path by lazy {
        Path.of(requireNotNull(System.getProperty("kibi.test.wasiTestsuiteDir")) { "kibi.test.wasiTestsuiteDir がない（Gradle の :core:test から回す）" })
    }

    /** [language]（`assemblyscript`・`c`・`rust`）のすべてのテスト。`.wasm` から挙げるので、JSON のないものも入る */
    fun cases(language: String): List<WasiTestCase> =
        dir.resolve("tests/$language/testsuite/wasm32-wasip1").listDirectoryEntries("*.wasm").sorted().map { wasm ->
            val json = wasm.resolveSibling("${wasm.nameWithoutExtension}.json")
            parse("$language/${wasm.nameWithoutExtension}", wasm, if (json.exists()) json.readText() else "{}")
        }

    /** [json] の指定を読む。知らないキーは、見落として緑にしないように落とす */
    fun parse(name: String, wasm: Path, json: String): WasiTestCase {
        val spec = TestJson.parse(json) as Map<*, *>
        val unknown = spec.keys - setOf("args", "env", "root", "exit_code", "stdout")
        require(unknown.isEmpty()) { "$name の JSON に知らないキーがある: $unknown" }
        return WasiTestCase(
            name,
            wasm,
            args = (spec["args"] as List<*>?).orEmpty().map { it as String },
            env = (spec["env"] as Map<*, *>?).orEmpty().entries.associate { (k, v) -> k as String to v as String },
            root = (spec["root"] as String?)?.let { wasm.resolveSibling(it) },
            exitCode = (spec["exit_code"] as Double?)?.toInt() ?: 0,
            stdout = spec["stdout"] as String?,
        )
    }

    /**
     * [language] のテストがちょうど [count] 本あり、通らないものが [known] とちょうど同じことを確かめる。[temp] は空のディレクトリ。
     * 既知の差は、失敗の文まで決める（[KnownDifferences.Builder.differAt]）。名前だけだと、そのテストの別の崩れが隠れる
     */
    fun check(language: String, count: Int, temp: Path, known: KnownDifferences) {
        require(known.unpinned.isEmpty()) { "失敗の文を決めていない既知の差がある: ${known.unpinned}" }
        val cases = cases(language)
        // 取得や絞り込みの誤りで 0 本が緑にならないように、ちょうどの数で比べる
        assertEquals(count, cases.size, "$language のテストの数")
        val failures = LinkedHashMap<String, String>()
        for (case in cases) run(case, temp.resolve(case.wasm.nameWithoutExtension))?.let { failures[case.name] = it }
        known.assertMatches(failures)
    }

    /**
     * [case] を動かす。通れば `null`、通らなければ理由（状態・終了コード・標準出力の違いと、標準エラーの先頭）。
     * [disk] は根のディスクにするディレクトリ（まだないもの）で、[WasiTestCase.root] の中身を写してから使う
     */
    fun run(case: WasiTestCase, disk: Path): String? {
        Files.createDirectories(disk)
        case.root?.toFile()?.copyRecursively(disk.toFile())
        // メモリの FS は時刻と rename の扱いが本物のディスクと違い、偽の失敗になる
        val fs = DiskFileSystem.open(disk)
        return try {
            // 共有しない: 1 本ずつ違うプログラムなので使い回しがなく、共有の表（SharedPrograms）からほかのテストのプログラムを追い出すだけになる
            Harness(execRuntime = EndiveRuntime(), sharePrograms = false).use { h -> run(case, fs, h) }
        } finally {
            fs.retire()
        }
    }

    private fun run(case: WasiTestCase, fs: DiskFileSystem, h: Harness): String? {
        val m = h.machine(fuelPerTick = 50_000_000)
        m.vfs.mount(VfsPath.ROOT, fs, readOnly = false, source = "test:root")
        // プログラムは別のマウントに置く（Rust のものは 1 本約 2.2 MB で、ディスクの既定の容量に入らない）
        m.vfs.mount(VfsPath.parse("/prog"), TestMemoryFileSystem(), readOnly = false, source = "test:prog")
        val program = "/prog/${case.wasm.name}"
        val bytes = case.wasm.readBytes()
        val file = m.vfs.open(VfsPath.parse(program), OpenOptions(write = true, create = true))
        m.vfs.write(file, bytes, 0, bytes.size)
        m.vfs.close(file)

        // 0〜2 は全部つなぐ（閉じていると、プログラムの開いたファイルがその番号になる）
        val (stdin, stdout, stderr) = List(3) { P2Testing.outputStream(m) }
        val options = SpawnOptions(
            args = listOf(case.wasm.name) + case.args,
            env = case.env,
            stdio = StdioSpec(
                StdioSource.Object(stdin, HandleRights.READ),
                StdioSource.Object(stdout, HandleRights.WRITE),
                StdioSource.Object(stderr, HandleRights.WRITE),
            ),
            fds = if (case.root != null) SpawnOptions.ROOT_PREOPEN else emptyMap(),
        )
        val pid = try {
            m.exec(program, KernelDrivers.DEFAULT, options)
        } catch (e: FsException) {
            return "起動できない: ${e.errno} ${e.message}"
        }
        // eventually は期限が過ぎても待ち続ける（#916）ので、ここで打ち切って、名前の付いた失敗として返す
        val deadline = System.nanoTime() + LIMIT_MILLIS * 1_000_000
        eventually(LIMIT_MILLIS, "${case.name} が終わらない") {
            h.scheduler.tick()
            m.stateOf(pid).isTerminal || System.nanoTime() > deadline
        }

        val state = m.stateOf(pid)
        val exitCode = m.lock.withLockValue { m.kernel.processes[pid]?.exitCode }
        val out = P2Testing.drain(m, stdout)
        val problems = listOfNotNull(
            "状態が $state".takeIf { state != ProcessState.EXITED },
            "終了コードが $exitCode（期待 ${case.exitCode}）".takeIf { exitCode != case.exitCode },
            "標準出力が「$out」（期待「${case.stdout}」）".takeIf { case.stdout != null && out != case.stdout },
        )
        if (problems.isEmpty()) return null
        return problems.joinToString("、") + "。標準エラー: " + P2Testing.drain(m, stderr).trim().replace('\n', ' ').take(400)
    }
}
