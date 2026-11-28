package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * p1 のコマンドの GC の配列の命令が範囲の外を指したとき、そのプロセスだけがトラップで CRASHED になる（#1003）。
 * 修正の前は `ArrayIndexOutOfBoundsException` が漏れて、理由が `internal error (ArrayIndexOutOfBoundsException)` だった
 */
class ArrayBoundsCrashTest {
    private val limit = Duration.ofSeconds(60)

    @Test
    fun `負のオフセットのarray_fillを実行したコマンドだけが、トラップの理由でCRASHEDになる`() = timeout(limit) {
        val command = WitTool.wat(
            """
            (module
              (type ${'$'}b (array (mut i8)))
              (import "wasi_snapshot_preview1" "proc_exit" (func ${'$'}exit (param i32)))
              (memory (export "memory") 1)
              (func (export "_start")
                (array.fill ${'$'}b (array.new_default ${'$'}b (i32.const 10)) (i32.const -1) (i32.const 7) (i32.const 2))
                (call ${'$'}exit (i32.const 0))))
            """.trimIndent(),
        )
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val console = StringBuffer()
            val host = object : MachineHost {
                override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) {}

                override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
                    console.append(String(bytes, Charsets.UTF_8).replace("\r\n", "\n"))
                }
            }
            val m = h.machine(fuelPerTick = 10_000_000, host = host)
            val progress = AtomicInteger()
            val spinner = m.spawn(h.program(spinForever(progress)), runDriver(), SpawnOptions(args = listOf("/bin/spin")))
            m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
            val f = m.vfs.open(VfsPath.parse("/cmd"), OpenOptions(read = true, write = true, create = true, truncate = true))
            m.vfs.write(f, command, 0, command.size)
            val pid = m.exec("/cmd", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("/cmd")))
            // 説明は待ちが遅れた・割り込まれた時点のコンソールで作る（退行したときに何が出ていたかを残す）
            eventuallyDescribe(30_000, { "コンソールに理由が出ない: $console" }) {
                h.scheduler.tick()
                Thread.sleep(1)
                console.contains("kibi: /cmd (pid $pid) crashed: trap\n")
            }
            assertEquals(ProcessState.CRASHED, m.stateOf(pid))
            assertTrue(m.rt(pid).lastError is WasmTrapException, "${m.rt(pid).lastError}")
            assertFalse(console.contains("internal error"), console.toString())
            // 同じマシンのほかのプロセスは動き続ける
            val before = progress.get()
            eventually(10_000, "ほかのプロセスが止まった") {
                h.scheduler.tick()
                Thread.sleep(1)
                progress.get() > before + 2
            }
            assertEquals(MachineState.RUNNING, m.state)
            assertFalse(m.stateOf(spinner).isTerminal)
            m.stop()
            m.awaitTerminationOrFail()
        }
    }
}
