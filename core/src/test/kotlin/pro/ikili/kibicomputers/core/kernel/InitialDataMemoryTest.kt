package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.endive.romChunks
import pro.ikili.kibicomputers.core.runtime.endive.writtenChunks
import java.time.Duration
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** プログラムの初期データ（能動データセグメントで書く区画）を、本物の Endive と `Machine.exec` を通して確かめる（#1265） */
class InitialDataMemoryTest {
    private val limit = Duration.ofSeconds(120)

    private class ConsoleHost : MachineHost {
        private val console = StringBuffer()

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

        override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
            console.append(String(bytes, Charsets.UTF_8).replace("\r\n", "\n"))
        }

        fun text(): String = console.toString()
    }

    private fun Machine.install(wasm: ByteArray) {
        vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
        val f = vfs.open(VfsPath.parse("/x"), OpenOptions(read = true, write = true, create = true, truncate = true))
        vfs.write(f, wasm, 0, wasm.size)
    }

    private fun Machine.start(): Int = exec("/x", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("x")))

    private fun Harness.tickUntil(describe: () -> String, condition: () -> Boolean) = eventuallyDescribe(60_000, describe) {
        scheduler.tick()
        Thread.sleep(1)
        condition()
    }

    /** 1 時間の時計を `poll_oneoff` で待つだけの p1 のコマンド。2 バイトのデータセグメントを [offsets] に置く */
    private fun sleeper(pages: Int, offsets: List<Int>): ByteArray = LinkTesting.wat(
        """
        (module
          (import "wasi_snapshot_preview1" "poll_oneoff" (func %poll (param i32 i32 i32 i32) (result i32)))
          (memory (export "memory") $pages)
          ${offsets.joinToString("\n") { "(data (i32.const $it) \"\\01\\02\")" }}
          (func (export "_start")
            (i64.store (i32.const 16) (i64.const 1))
            (i64.store (i32.const 24) (i64.const 3600000000000))
            (drop (call %poll (i32.const 0) (i32.const 256) (i32.const 1) (i32.const 512)))))
        """.replace('%', '$'),
    )

    /** [wasm] が、RAM [ramBytes] の台で初期データの分を断られて作れず、メモリ不足と表示し、勘定が 0 に戻る */
    private fun assertRefused(wasm: ByteArray, ramBytes: Long, ramText: String) = Harness(execRuntime = EndiveRuntime()).use { h ->
        val host = ConsoleHost()
        val m = h.machine(fuelPerTick = 1_000_000, host = host, memoryBytes = ramBytes)
        m.install(wasm)
        val pid = m.start()
        val message = "kibi: x (pid $pid) crashed: cannot instantiate module (out of memory, RAM limit $ramText)\n"
        h.tickUntil({ "断られない: ${m.stateOf(pid)} ${m.rt(pid).lastError} ${host.text()}" }) { m.stateOf(pid).isTerminal && message in host.text() }
        assertEquals(ProcessState.CRASHED, m.stateOf(pid))
        assertEquals(0L, m.memoryAccount.usedBytes)
        assertEquals(0L, h.scheduler.memoryAccount.usedBytes)
    }

    @Test
    fun `小さなデータを 4 KiB ごとに 8000 個置くモジュールは、RAM 1 MiB の台で断られる`() = timeout(limit) {
        assertRefused(sleeper(512, List(8_000) { it * 4096 + 1024 }), 1024L * 1024, "1 MiB")
    }

    @Test
    fun `区画の境目をまたぐデータを 8192 個置くモジュールは、RAM 32 MiB の台で断られる`() = timeout(limit) {
        // 82 KB ほどの WASM で、16,384 区画（64 MiB）
        assertRefused(sleeper(1024, List(8_192) { it * 8192 + 4095 }), 32L * 1024 * 1024, "32 MiB")
    }

    @Test
    fun `同じ core モジュールを並べたコンポーネントも、RAM の上限で断られる`() = timeout(limit) {
        // 1 個 256 区画（1 MiB）を 64 個。import したメモリではなく、それぞれが自分のメモリを持つ
        val data = List(128) { "(data (i32.const ${it * 8192 + 4095}) \"\\01\\02\")" }.joinToString("\n")
        val wasm = runComponent(
            """
            (core module %rom (memory 16) $data)
            ${"(core instance (instantiate %rom))\n".repeat(64)}
            (core module %m (func (export "run") (result i32) (i32.const 0)))
            (core instance %main (instantiate %m))
            """,
        )
        assertRefused(wasm, 16L * 1024 * 1024, "16 MiB")
    }

    @Test
    fun `プロセスを増やしても、初期データを含めた使用量は RAM の上限を超えず、止めると 0 に戻る`() = timeout(limit) {
        // 1 プロセス 256 区画（1 MiB）。RAM 8 MiB なので、16 個のうち半分ほどは作れない
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val m = h.machine(fuelPerTick = 1_000_000, memoryBytes = 8L * 1024 * 1024)
            m.install(sleeper(16, List(128) { it * 8192 + 4095 }))
            val pids = List(16) { m.start() }
            h.tickUntil({ "落ち着かない: ${pids.map { m.stateOf(it) }}" }) {
                pids.all { m.stateOf(it) == ProcessState.WAITING_EVENT || m.stateOf(it).isTerminal }
            }
            val waiting = pids.filter { m.stateOf(it) == ProcessState.WAITING_EVENT }
            val memories = waiting.map { pid -> m.rt(pid).instances.mapNotNull { it.memory }.single() }
            // 待つための 1 区画だけを書いた。その区画は初期データの区画なので、合わせて 256 区画のまま
            for (memory in memories) assertEquals(256, romChunks(memory) + writtenChunks(memory))
            assertEquals(7, waiting.size, "1 つ 1 MiB と少しなので、8 MiB に入るのは 7 個")
            assertTrue(m.memoryAccount.usedBytes in 7L * 1024 * 1024..m.memoryAccount.limitBytes, "${m.memoryAccount.usedBytes}")
            m.stop()
            h.tickUntil({ "止まらない: ${m.state}" }) { m.state == MachineState.STOPPED && m.memoryAccount.usedBytes == 0L }
        }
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
        assertSucceeds(wasm)
    }

    @Test
    fun `メモリの持ち主と import したモジュールが、それぞれ自分のデータを memory_init で読める`() = timeout(limit) {
        // #1346: b にデータがない形、大きさが同じ形（取り違えると、黙って別のデータを読む）、b が先に data.drop する形
        fun init(body: String) = "(func (export \"init\") (param i32) $body)"
        val copyData = "(memory.init 0 (local.get 0) (i32.const 0) (i32.const 1))"
        for ((name, b) in listOf(
            "データなし" to init("(i32.store8 (local.get 0) (i32.const 66))"),
            "同じ大きさ" to "(data \"B\") ${init(copyData)}",
            "data.drop" to "(data \"B\") ${init("$copyData (data.drop 0)")}",
        )) {
            val wasm = runComponent(
                """
                (core module %a (memory (export "mem") 1) (data "A") ${init(copyData)})
                (core module %b (import "a" "mem" (memory 1)) $b)
                (core module %m (import "a" "mem" (memory 1))
                  (import "a" "init" (func %a (param i32)))
                  (import "b" "init" (func %b (param i32)))
                  (func (export "run") (result i32)
                    (call %b (i32.const 1))
                    (call %a (i32.const 0))
                    (i32.ne (i32.load16_u (i32.const 0)) (i32.const 0x4241))))
                (core instance %ai (instantiate %a))
                (core instance %bi (instantiate %b (with "a" (instance %ai))))
                (core instance %main (instantiate %m (with "a" (instance %ai)) (with "b" (instance %bi))))
                """,
            )
            assertSucceeds(wasm, name)
        }
    }

    /** [wasm] が、終了コード 0 で終わる */
    private fun assertSucceeds(wasm: ByteArray, label: String = "") = Harness(execRuntime = EndiveRuntime()).use { h ->
        val m = h.machine(fuelPerTick = 1_000_000)
        m.install(wasm)
        val pid = m.start()
        h.tickUntil({ "終わらない: $label ${m.stateOf(pid)}" }) { m.stateOf(pid).isTerminal }
        assertEquals(ProcessState.EXITED, m.stateOf(pid), "$label ${m.rt(pid).lastError}")
        assertEquals(0, m.lock.withLockValue { m.kernel.processes[pid]!!.exitCode }, label)
    }
}
