package pro.ikili.kibicomputers.core.wasi.p1

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.kernel.Harness
import pro.ikili.kibicomputers.core.kernel.TestDriver
import pro.ikili.kibicomputers.core.kernel.eventually
import pro.ikili.kibicomputers.core.kernel.fd.StdioSource
import pro.ikili.kibicomputers.core.kernel.fd.StdioSpec
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.stateOf
import pro.ikili.kibicomputers.core.kernel.vfs.DiskFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.FakeModule
import pro.ikili.kibicomputers.core.runtime.HostFuel
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** ホストのディスクの操作が、ホストに頼んだ量（呼び出し・見た名前・段）で燃料を払うこと（#1280）。数えた燃料で比べる */
@Timeout(10, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
class WasiP1DiskCostTest {
    @TempDir
    lateinit var dir: Path

    private data class Paid(val errno: Int, val fuel: Long)

    private class Guest(val ctx: ProcessContext) {
        val mem = ctx.instance.memory!!

        fun call(name: String, vararg args: Long): Paid {
            val before = ctx.fuelHolder.fuel
            val errno = ctx.instance.call(name, *args)[0].toInt()
            return Paid(errno, before - ctx.fuelHolder.fuel)
        }

        /** fd [fd]（3 は `/disk`、4 は `/mem`）から [path] の `path_filestat_get` */
        fun stat(path: String, fd: Long = 3): Paid {
            val bytes = path.toByteArray()
            mem.write(PATH, bytes)
            return call("path_filestat_get", fd, 0, PATH.toLong(), bytes.size.toLong(), RESULT.toLong())
        }

        /** `/disk` の `fd_readdir`。書き出したバイト数は [RESULT] */
        fun readdir(bufLen: Int): Paid = call("fd_readdir", 3, BUF.toLong(), bufLen.toLong(), 0, RESULT.toLong())
    }

    /** `/disk` がホストのディレクトリ [host] の台で、待機点型・ブロッキング型のプロセスのそれぞれから [body] を動かす */
    private fun guest(host: Path, body: Guest.(DiskFileSystem) -> Unit): Unit = timeout(Duration.ofMinutes(2)) {
        for (kind in listOf(ProcessKind.WAIT_POINT, ProcessKind.BLOCKING)) {
            Harness().use { h ->
                val m = h.machine(fuelPerTick = 100_000_000)
                val disk = DiskFileSystem.open(host)
                m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
                m.vfs.createDirectory(VfsPath.parse("/mem"))
                m.vfs.mount(VfsPath.parse("/disk"), disk, readOnly = false, source = "test:disk")
                val b = FakeModule.builder().fuelMetered().memory(8)
                for (name in listOf("path_filestat_get", "fd_readdir")) {
                    val type = WasiP1.typeOf(name)!!
                    b.import(P1.MODULE, name, type)
                    b.export(name, type) { c, args -> c.callImport(P1.MODULE, name, *args) }
                }
                val module = b.build()
                val failure = AtomicReference<Throwable>()
                val driver = TestDriver(kind, onConfigure = { ctx, c -> WasiP1.register(ctx, c, module, kind == ProcessKind.BLOCKING) }) { ctx ->
                    try {
                        Guest(ctx).body(disk)
                    } catch (t: Throwable) {
                        failure.set(AssertionError("$kind", t))
                    }
                    StepResult.Exit(0)
                }
                val fds = mapOf(3 to StdioSource.Directory("/disk"), 4 to StdioSource.Directory("/mem"))
                val pid = m.spawn(h.program(module), driver, SpawnOptions(stdio = StdioSpec.CLOSED, fds = fds))
                eventually(60_000) {
                    h.scheduler.tick()
                    m.stateOf(pid).isTerminal
                }
                failure.get()?.let { throw it }
                assertEquals(ProcessState.EXITED, m.stateOf(pid))
                disk.retire()
            }
        }
    }

    private fun files(n: Int): Path = Files.createDirectories(dir.resolve("n$n")).also { d -> for (i in 1..n) Files.createFile(d.resolve("f$i")) }

    /** `/disk` から [depth] 段の `path_filestat_get` 1 回: パスの段（基点の 1 段を含む）と、ホストの呼び出し・名前・段 */
    private fun stat(depth: Int, calls: Int, names: Int, segments: Int): Long =
        HostFuel.CALL + (1 + depth) * HostFuel.PATH_SEGMENT + host(calls, names, segments)

    private fun host(calls: Int, names: Int, segments: Int): Long =
        calls * HostFuel.HOST_PATH_CALL + names * HostFuel.HOST_NAME + segments * HostFuel.HOST_PATH_SEGMENT

    @Test
    fun `statの燃料は、一覧で見た名前の数に比例し、ないパスでも払い、2回目は項目の数によらない`() {
        for (n in listOf(10, 100, 1_000)) {
            val host = files(n)
            guest(host) {
                assertEquals(Paid(0, stat(1, calls = 3, names = n, segments = 1)), stat("f1"), "$n 項目の 1 回目")
                assertEquals(Paid(0, stat(1, calls = 2, names = 0, segments = 1)), stat("f1"), "$n 項目の 2 回目")
                repeat(2) { assertEquals(Paid(Errno.NOENT.code, stat(1, calls = 2, names = n, segments = 0)), stat("none"), "$n 項目の、ないパス") }
            }
        }
    }

    @Test
    fun `statの燃料は段の数に従い、129段はホストに触らずにNAMETOOLONGで、ディスクでなければ上限がない`() {
        val max = DiskFileSystem.MAX_DEPTH
        val host = dir.resolve("deep")
        Files.createDirectories(host.resolve(path(max)))
        guest(host) { disk ->
            for (depth in listOf(1, 16, max)) {
                stat(path(depth))
                assertEquals(Paid(0, stat(depth, calls = depth + 1, names = 0, segments = depth * (depth + 1) / 2)), stat(path(depth)), "$depth 段")
            }
            val before = disk.ioCount.fuel
            assertEquals(Paid(Errno.NAMETOOLONG.code, stat(max + 1, 0, 0, 0)), stat(path(max + 1)))
            assertEquals(before, disk.ioCount.fuel)
            assertEquals(Paid(Errno.NOENT.code, stat(max + 1, 0, 0, 0)), stat(path(max + 1), fd = 4))
        }
    }

    private fun path(depth: Int): String = List(depth) { "d" }.joinToString("/")

    @Test
    fun `fd_readdirはバッファが0でも全項目の分を払い、一覧と全項目のstatの合計に上限がある`() {
        for (n in listOf(10, 1_000)) {
            val host = files(n)
            guest(host) {
                val listing = HostFuel.CALL + host(calls = 2, names = n, segments = 0) + n * HostFuel.DIRECTORY_ENTRY
                assertEquals(Paid(0, listing), readdir(0), "$n 項目")
                // ls -l と同じ形: 1 回で読み切る一覧と、全項目の stat
                val list = readdir(100_000)
                assertEquals(Paid(0, listing + HostFuel.bytes(mem.readI32(RESULT))), list)
                val total = list.fuel + (1..n).sumOf { stat("f$it").also { r -> assertEquals(0, r.errno) }.fuel }
                assertTrue(total <= 10_000 + n * 4_500L, "$n 項目の合計 $total")
            }
        }
    }

    private companion object {
        const val RESULT = 1_024
        const val PATH = 2_048
        const val BUF = 65_536
    }
}
