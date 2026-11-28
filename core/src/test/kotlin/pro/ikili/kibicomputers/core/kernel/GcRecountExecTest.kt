package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import java.time.Duration
import org.junit.jupiter.api.assertTimeoutPreemptively as timeout

/**
 * `exec` の経路（挿入 → 待機点への変換 → コンパイルあり）で、待ち点ごとに GC のオブジェクトの勘定を生きている量で数え直す（#1002）。
 *
 * コマンドは、止まらない葉の関数で 4 KiB の i8 の配列（64 + 16 × 4,096 バイトで数える）を作り、`fd_write` を呼ぶ（止まりうる `_start` にする）
 * のを 300 回繰り返す。累計は約 19 MiB で、マシンの RAM（2 MiB）の何倍にもなる。待ち点は燃料切れの巻き戻し（1 tick の燃料を小さくする）
 */
class GcRecountExecTest {
    private val limit = Duration.ofSeconds(120)

    private fun command(keep: Boolean): ByteArray = WitTool.wat(
        """
        (module
          (type %b (array (mut i8)))
          (type %c (struct (field anyref) (field anyref)))
          (import "wasi_snapshot_preview1" "fd_write" (func %fd_write (param i32 i32 i32 i32) (result i32)))
          (import "wasi_snapshot_preview1" "proc_exit" (func %exit (param i32)))
          (memory (export "memory") 1)
          (global %keep (mut anyref) (ref.null any))
          (func %make (result i32)
            (local %a (ref null %b))
            (local.set %a (array.new_default %b (i32.const 4096)))
            ${if (keep) "(global.set %keep (struct.new %c (local.get %a) (global.get %keep)))" else ""}
            (array.len (local.get %a)))
          (func (export "_start")
            (local %i i32)
            (i32.store (i32.const 0) (i32.const 16))
            (i32.store (i32.const 4) (i32.const 1))
            (i32.store8 (i32.const 16) (i32.const 46))
            (loop %l
              (drop (call %make))
              (drop (call %fd_write (i32.const 1) (i32.const 0) (i32.const 1) (i32.const 8)))
              (local.set %i (i32.add (local.get %i) (i32.const 1)))
              (br_if %l (i32.lt_u (local.get %i) (i32.const 300))))
            (call %exit (i32.const 0))))
        """.trimIndent().replace('%', '$'),
    )

    /** [command] を動かし、終わった状態と終了コードを返す */
    private fun run(command: ByteArray, check: (Harness, Machine, Int) -> Unit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val m = h.machine(fuelPerTick = 50_000, memoryBytes = 2L shl 20)
            m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
            val f = m.vfs.open(VfsPath.parse("/cmd"), OpenOptions(read = true, write = true, create = true, truncate = true))
            m.vfs.write(f, command, 0, command.size)
            val pid = m.exec("/cmd", KernelDrivers.DEFAULT, SpawnOptions())
            assertEquals(ProcessKind.WAIT_POINT, m.lock.withLockValue { m.kernel.processes[pid]!!.kind })
            eventually(60_000, "終わらない") {
                h.scheduler.tick()
                m.stateOf(pid).isTerminal
            }
            check(h, m, pid)
        }
    }

    @Test
    fun `捨てる配列を累計でRAMの何倍も作るコマンドは、待ち点で数え直して最後まで動く`() = timeout(limit) {
        run(command(keep = false)) { h, m, pid ->
            assertEquals(ProcessState.EXITED, m.stateOf(pid))
            assertEquals(0, m.lock.withLockValue { m.kernel.processes[pid]?.exitCode })
            assertTrue(h.scheduler.gcRecounts.get() > 0, "数え直していない")
            // 累計（約 19 MiB）のうち、RAM（2 MiB）を超える分は返している
            assertTrue(h.scheduler.gcRecountReleased.get() > (16L shl 20), "返した量 ${h.scheduler.gcRecountReleased.get()}")
        }
    }

    @Test
    fun `持ち続ける配列は数え直しても下がらず、RAMの上限で止まる`() = timeout(limit) {
        run(command(keep = true)) { h, m, pid ->
            assertEquals(ProcessState.CRASHED, m.stateOf(pid))
            assertTrue(h.scheduler.gcRecounts.get() > 0, "数え直していない")
        }
    }
}
