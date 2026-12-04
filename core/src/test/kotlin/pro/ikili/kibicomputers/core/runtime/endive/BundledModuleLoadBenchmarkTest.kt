package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.component.WasmBinaryHeader
import pro.ikili.kibicomputers.core.runtime.component.WasmBinaryKind
import pro.ikili.kibicomputers.core.runtime.validation.ModuleLimits
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * 同梱の WASM（標準 OS の `os.zip` の全コマンドと `lua.wasm`）を、`Machine.exec` と同じ読み方（燃料の計測コードの挿入 → 待機点への変換 →
 * パース・検証・コンパイル。[Program.loadMetered]、上限は [ModuleLimits.DEFAULT]）で 1 つずつ読み込み、CPU 時間・経過時間・Metaspace を測る
 * （#1203。ビルド時 AOT（#36・#92）が要るかの材料。`-Pkibi.moduleLoadBenchmark=true` のときだけ動く。結果は `docs/load-test.md` の「#1203 の結果」）。
 *
 * - 1 巡目: 新しい JVM（この起動でほかのテストを回さない）で、起動の順（init・sh、ほかのコマンド、`lua.wasm`）に読む。サーバーを再起動した後、
 *   冷えた `ProgramCache` に全部の台を戻すときの、コンパイル用のスレッド 1 本の仕事の合計の上界になる
 * - 2 巡目: 同じものを温まった JVM でもう一度（[Program.loadMetered]）。1 巡目との差が、JIT の温まりの分
 * - 3 巡目: 温まった JVM で、変換（[Instrumentation.applyDetailed]）とランタイムの読み込み（パース・検証・コンパイル）を分けて測る。
 *   ビルド時 AOT はこの両方をビルドに移す（ADR 0028）
 *
 * 読み込むスレッドは、コンパイル用のスレッド（`ProgramCache.compilerExecutor`）と同じスタックの大きさ（16 MiB）にする
 */
@EnabledIfSystemProperty(named = "kibi.moduleLoadBenchmark", matches = "true")
class BundledModuleLoadBenchmarkTest {
    private val threads = ManagementFactory.getThreadMXBean()

    private class Sample(val cpuNanos: Long, val wallNanos: Long)

    private fun <T> measure(block: () -> T): Pair<T, Sample> {
        val cpu0 = threads.currentThreadCpuTime
        val wall0 = System.nanoTime()
        val r = block()
        return r to Sample(threads.currentThreadCpuTime - cpu0, System.nanoTime() - wall0)
    }

    private fun metaspaceBytes(): Long = ManagementFactory.getMemoryPoolMXBeans()
        .filter { it.type == MemoryType.NON_HEAP && it.name == "Metaspace" }
        .sumOf { it.usage.used }

    /** 起動の順（init・sh が先、`lua.wasm` が最後）に並べた、同梱の core モジュール（同じ中身は 1 つ） */
    private fun bundled(): List<Pair<String, ByteArray>> {
        val zip = requireNotNull(javaClass.getResourceAsStream("${ImageFileSystem.RESOURCE_DIR}/os.zip")) { "os.zip がない" }
        val commands = LinkedHashMap<String, ByteArray>()
        ZipInputStream(zip).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val name = e.name.trimStart('/')
                if (e.isDirectory || !(name.startsWith("bin/") || name.startsWith("sbin/"))) continue
                val b = z.readBytes()
                if (WasmBinaryHeader.kindOf(b) == WasmBinaryKind.CORE_MODULE) commands[name] = b
            }
        }
        val first = listOf("sbin/init", "bin/sh").filter { it in commands }
        val lua = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")) { "lua.wasm がない" }.use { it.readBytes() }
        val all = first.map { it to commands.getValue(it) } + commands.filterKeys { it !in first }.toList()
        // 標準 OS の /bin/lua は lua.wasm と同じ中身（ProgramCache では 1 つ）。同じなら 1 回だけ数える
        return all.map { (n, b) -> (if (b.contentEquals(lua)) "$n（= lua.wasm）" else n) to b } +
            (if (all.none { it.second.contentEquals(lua) }) listOf("lua.wasm" to lua) else emptyList())
    }

    @Test
    fun `同梱のWASMを1つずつ読み込む時間を測る`() {
        var failure: Throwable? = null
        val t = Thread(null, {
            try {
                run()
            } catch (e: Throwable) {
                failure = e
            }
        }, "bundled-module-load-benchmark", 16L * 1024 * 1024)
        t.start()
        t.join()
        failure?.let { throw it }
    }

    private fun run() {
        val modules = bundled()
        assertTrue(modules.size > 2, "${modules.map { it.first }}")
        val limitNanos = ModuleLimits.DEFAULT.timeLimitNanos
        val cold = ArrayList<Sample>()
        val metaspaceBefore = metaspaceBytes()
        for ((_, b) in modules) {
            val (p, s) = measure { Program.loadMetered(EndiveRuntime(), b, ModuleLimits.DEFAULT, WasiP1.WAIT_IMPORTS) }
            assertEquals(0L, p.retainedCodeBytes, "インタプリタに落ちていない")
            cold += s
        }
        val metaspaceAfter = metaspaceBytes()
        val warm = modules.map { (_, b) -> measure { Program.loadMetered(EndiveRuntime(), b, ModuleLimits.DEFAULT, WasiP1.WAIT_IMPORTS) }.second }
        val split = modules.map { (_, b) ->
            val (applied, inst) = measure { Instrumentation.applyDetailed(b, WasiP1.WAIT_IMPORTS) }
            val (_, load) = measure { EndiveRuntime().load(applied.bytes) }
            inst to load
        }
        fun ms(n: Long) = n / 1e6
        val sb = StringBuilder()
        sb.append(String.format(Locale.ROOT, "#1203 同梱の WASM の読み込み（%d 個、Java %s、上限 %.0f ms の CPU 時間）\n\n", modules.size, Runtime.version(), ms(limitNanos)))
        sb.append("| モジュール | 大きさ | 1 巡目 CPU / 経過（ms） | 上限との比 | 2 巡目 CPU（ms） | 3 巡目 変換 / 読み込み CPU（ms） |\n")
        sb.append("| --- | --: | --: | --: | --: | --: |\n")
        for (i in modules.indices) {
            sb.append(
                String.format(
                    Locale.ROOT, "| %s | %d | %.1f / %.1f | %.3f | %.1f | %.1f / %.1f |\n",
                    modules[i].first, modules[i].second.size, ms(cold[i].cpuNanos), ms(cold[i].wallNanos), cold[i].cpuNanos.toDouble() / limitNanos,
                    ms(warm[i].cpuNanos), ms(split[i].first.cpuNanos), ms(split[i].second.cpuNanos),
                ),
            )
        }
        sb.append(
            String.format(
                Locale.ROOT, "| 合計 | %d | %.1f / %.1f | 最大 %.3f | %.1f | %.1f / %.1f |\n",
                modules.sumOf { it.second.size }, ms(cold.sumOf { it.cpuNanos }), ms(cold.sumOf { it.wallNanos }),
                cold.maxOf { it.cpuNanos }.toDouble() / limitNanos, ms(warm.sumOf { it.cpuNanos }),
                ms(split.sumOf { it.first.cpuNanos }), ms(split.sumOf { it.second.cpuNanos }),
            ),
        )
        sb.append(String.format(Locale.ROOT, "\n1 巡目の Metaspace の増え: %.1f MiB（GC で回収される前の値）\n", (metaspaceAfter - metaspaceBefore) / 1024.0 / 1024.0))
        println(sb)
    }
}
