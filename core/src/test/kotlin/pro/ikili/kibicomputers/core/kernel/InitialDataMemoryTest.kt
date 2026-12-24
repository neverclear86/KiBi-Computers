package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.time.Duration
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** プログラムの初期データ（能動データセグメントで書く区画）を、本物の Endive と `Machine.exec` を通して確かめる（#1265） */
class InitialDataMemoryTest {
    private val limit = Duration.ofSeconds(120)

    private fun Machine.start(wasm: ByteArray): Int {
        vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
        val f = vfs.open(VfsPath.parse("/x"), OpenOptions(read = true, write = true, create = true, truncate = true))
        vfs.write(f, wasm, 0, wasm.size)
        return exec("/x", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("x")))
    }

    private fun Harness.tickUntil(describe: () -> String, condition: () -> Boolean) = eventuallyDescribe(60_000, describe) {
        scheduler.tick()
        Thread.sleep(1)
        condition()
    }

    /** `$main` の core の関数 `run`（結果は 0 が成功）を `wasi:cli/run` として出すコンポーネント。[body] は `$main` を作るまで */
    private fun runComponent(body: String): ByteArray = LinkTesting.wat(
        """
        (component
          $body
          (func %run (result (result)) (canon lift (core func %main "run")))
          (instance %run_i (export "run" (func %run)))
          (export "wasi:cli/run@0.2.12" (instance %run_i)))
        """.replace('%', '$'),
    )

    @Test
    fun `import したメモリの同じ区画に 2 つのモジュールが置いたデータが、両方読める`() = timeout(limit) {
        // メモリを持つ a が 0 番地に、import する b が同じ 4 KiB の 16 番地に置く。main（データなし）が両方を読む
        val wasm = runComponent(
            """
            (core module %a (memory (export "mem") 1) (data (i32.const 0) "A"))
            (core module %b (import "a" "mem" (memory 1)) (data (i32.const 16) "B"))
            (core module %m (import "a" "mem" (memory 1))
              (func (export "run") (result i32)
                (i32.or
                  (i32.ne (i32.load8_u (i32.const 0)) (i32.const 65))
                  (i32.ne (i32.load8_u (i32.const 16)) (i32.const 66)))))
            (core instance %ai (instantiate %a))
            (core instance %bi (instantiate %b (with "a" (instance %ai))))
            (core instance %main (instantiate %m (with "a" (instance %ai))))
            """,
        )
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val m = h.machine(fuelPerTick = 1_000_000)
            val pid = m.start(wasm)
            h.tickUntil({ "終わらない: ${m.stateOf(pid)}" }) { m.stateOf(pid).isTerminal }
            assertEquals(ProcessState.EXITED, m.stateOf(pid), "${m.rt(pid).lastError}")
            assertEquals(0, m.lock.withLockValue { m.kernel.processes[pid]!!.exitCode })
        }
    }
}
