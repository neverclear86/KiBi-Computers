package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.KillResult
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.time.Duration
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * コンポーネントの間で渡す値を持ったまま、realloc か post-return が戻らない形（#1269。設計レビューの G076）。
 * 値は RAM に予約されるので、小さな台では「メモリ不足」で終わり、大きな台では勘定に載ったまま待つ。本物の Endive と `Machine.exec` で動かす
 */
class CanonHeldValuesTest {
    private val limit = Duration.ofSeconds(120)
    private val d = "$"
    /** 1 要素の tuple を [depth] 段重ねた u8 */
    private fun nested(depth: Int): String = "(tuple ".repeat(depth) + "u8" + ")".repeat(depth)

    private val spin = "(loop ${d}l (br ${d}l)) unreachable"

    private fun command(body: String) = LinkTesting.wat(
        """
        (component
          $body
          (func ${d}run (result (result)) (canon lift (core func ${d}o "run")))
          (instance ${d}run_i (export "run" (func ${d}run)))
          (export "wasi:cli/run@0.2.12" (instance ${d}run_i)))
        """.trimIndent(),
    )

    /** コンポーネント A が B の `f(v: list<[element]>)` を [count] 個の list で呼び、B の realloc が無限ループする。[data] は A の線形メモリの頭 */
    private fun argument(element: String, count: Int, pages: Int = 1, data: String = ""): ByteArray = command(
        """
          (component ${d}B
            (core module ${d}m
              (memory (export "mem") 1)
              (func (export "realloc") (param i32 i32 i32 i32) (result i32) $spin)
              (func (export "f") (param i32 i32)))
            (core instance ${d}i (instantiate ${d}m))
            (func (export "f") (param "v" (list $element))
              (canon lift (core func ${d}i "f") (memory ${d}i "mem") (realloc (func ${d}i "realloc")))))
          (instance ${d}b (instantiate ${d}B))
          (core module ${d}libc (memory (export "mem") $pages) $data)
          (core instance ${d}lc (instantiate ${d}libc))
          (core func ${d}f_lower (canon lower (func ${d}b "f") (memory ${d}lc "mem")))
          (core instance ${d}fe (export "f" (func ${d}f_lower)))
          (core module ${d}main (import "b" "f" (func ${d}f (param i32 i32)))
            (func (export "run") (result i32) (call ${d}f (i32.const 0) (i32.const $count)) (i32.const 0)))
          (core instance ${d}o (instantiate ${d}main (with "b" (instance ${d}fe))))
        """,
    )

    /** B の `f() -> list<[element]>` が [count] 個を返し、A への写しは済むが、B の post-return が無限ループする */
    private fun result(element: String, count: Int): ByteArray {
        val len = (0..3).joinToString("") { "\\%02x".format((count ushr (8 * it)) and 0xff) }
        return command(
            """
          (component ${d}B
            (core module ${d}m
              (memory (export "mem") 1)
              (data (i32.const 8) "\00\10\00\00$len")
              (func (export "f") (result i32) (i32.const 8))
              (func (export "post") (param i32) $spin))
            (core instance ${d}i (instantiate ${d}m))
            (func (export "f") (result (list $element))
              (canon lift (core func ${d}i "f") (memory ${d}i "mem") (post-return (func ${d}i "post")))))
          (instance ${d}b (instantiate ${d}B))
          (core module ${d}libc (memory (export "mem") 1)
            (func (export "realloc") (param i32 i32 i32 i32) (result i32) (i32.const 4096)))
          (core instance ${d}lc (instantiate ${d}libc))
          (core func ${d}f_lower (canon lower (func ${d}b "f") (memory ${d}lc "mem") (realloc (func ${d}lc "realloc"))))
          (core instance ${d}fe (export "f" (func ${d}f_lower)))
          (core module ${d}main (import "b" "f" (func ${d}f (param i32)))
            (func (export "run") (result i32) (call ${d}f (i32.const 0)) (i32.const 0)))
          (core instance ${d}o (instantiate ${d}main (with "b" (instance ${d}fe))))
            """,
        )
    }

    /** ホストの `get-random-bytes` の結果（1 MiB）を持ったまま、呼び手の realloc が無限ループする */
    private fun hostResult(): ByteArray = command(
        """
          (import "wasi:random/random@0.2.12" (instance ${d}r (export "get-random-bytes" (func (param "len" u64) (result (list u8))))))
          (core module ${d}libc (memory (export "mem") 1)
            (func (export "realloc") (param i32 i32 i32 i32) (result i32) $spin))
          (core instance ${d}lc (instantiate ${d}libc))
          (core func ${d}f_lower (canon lower (func ${d}r "get-random-bytes") (memory ${d}lc "mem") (realloc (func ${d}lc "realloc"))))
          (core instance ${d}fe (export "f" (func ${d}f_lower)))
          (core module ${d}main (import "b" "f" (func ${d}f (param i64 i32)))
            (func (export "run") (result i32) (call ${d}f (i64.const 1048576) (i32.const 0)) (i32.const 0)))
          (core instance ${d}o (instantiate ${d}main (with "b" (instance ${d}fe))))
        """,
    )

    /**
     * コンポーネント A が B の `f(v: list<u8>) -> list<u8>` に 200,000 バイトを [calls] 回渡して受け取り、正常に終わる。
     * 1 回の呼び出しで、引数と結果の分をそれぞれ 196,608 バイト予約する
     */
    private fun repeated(calls: Int): ByteArray = command(
        """
          (component ${d}B
            (core module ${d}m
              (memory (export "mem") 40)
              (func (export "realloc") (param i32 i32 i32 i32) (result i32) (i32.const 1048576))
              (func (export "f") (param i32 i32) (result i32)
                (i32.store (i32.const 8) (local.get 0))
                (i32.store (i32.const 12) (local.get 1))
                (i32.const 8)))
            (core instance ${d}i (instantiate ${d}m))
            (func (export "f") (param "v" (list u8)) (result (list u8))
              (canon lift (core func ${d}i "f") (memory ${d}i "mem") (realloc (func ${d}i "realloc")))))
          (instance ${d}b (instantiate ${d}B))
          (core module ${d}libc (memory (export "mem") 40)
            (func (export "realloc") (param i32 i32 i32 i32) (result i32) (i32.const 1048576)))
          (core instance ${d}lc (instantiate ${d}libc))
          (core func ${d}f_lower (canon lower (func ${d}b "f") (memory ${d}lc "mem") (realloc (func ${d}lc "realloc"))))
          (core instance ${d}fe (export "f" (func ${d}f_lower)))
          (core module ${d}main (import "b" "f" (func ${d}f (param i32 i32 i32)))
            (func (export "run") (result i32) (local i32)
              (local.set 0 (i32.const $calls))
              (loop ${d}l
                (call ${d}f (i32.const 0) (i32.const 200000) (i32.const 16))
                (br_if ${d}l (local.tee 0 (i32.sub (local.get 0) (i32.const 1)))))
              (i32.const 0)))
          (core instance ${d}o (instantiate ${d}main (with "b" (instance ${d}fe))))
        """,
    )

    private fun exec(m: Machine, wasm: ByteArray): Int {
        m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
        val f = m.vfs.open(VfsPath.parse("/x"), OpenOptions(read = true, write = true, create = true, truncate = true))
        m.vfs.write(f, wasm, 0, wasm.size)
        return m.exec("/x", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("x")))
    }

    /** RAM 1 MiB の台で、[wasm] のプロセスがメモリ不足で終わり、勘定が 0 に戻ることを確かめる */
    private fun assertRefused(wasm: ByteArray) = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val m = h.machine(fuelPerTick = 1_000_000, memoryBytes = 1L shl 20)
            val pid = exec(m, wasm)
            val rt = m.rt(pid)
            eventuallyDescribe(60_000, { "終わらない: ${rt.process.state}、勘定 ${m.memoryAccount.usedBytes}" }) {
                h.scheduler.tick()
                rt.process.state.isTerminal
            }
            m.lock.withLockValue {
                assertEquals(ProcessState.CRASHED, rt.process.state, "${rt.lastError}")
                assertEquals("out of memory (RAM limit 1 MiB)", rt.crashReason, "${rt.lastError}")
                assertEquals(0L, m.memoryAccount.usedBytes, "終わった後に勘定が残った")
                assertEquals(0L, rt.canonHoldBytes)
            }
        }
    }

    /** RAM の大きな台で、[wasm] のプロセスが [minHeld] バイト以上を勘定に載せたまま燃料を待ち、kill すると 0 に戻ることを確かめる */
    private fun assertHeldUntilKilled(wasm: ByteArray, minHeld: Long) = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val m = h.machine(fuelPerTick = 1_000_000, memoryBytes = 64L shl 20)
            val pid = exec(m, wasm)
            val rt = m.rt(pid)
            eventuallyDescribe(60_000, { "ゲストの中の燃料待ちにならない: ${rt.process.state} ${rt.lastError}" }) {
                val inGuest = m.lock.withLockValue {
                    assertFalse(rt.process.state.isTerminal, "燃料待ちの前に終わった: ${rt.process.state} ${rt.lastError}")
                    // 前の tick の補充で起こされて、RUNNING に戻る途中の燃料待ちかもしれない（#1365）。
                    // 戻すのも同じロックの中なので、見たのと同じ区間で確かめて kill する
                    if (rt.guestCallDepth > 0 && rt.process.state == ProcessState.WAITING_FUEL) {
                        assertTrue(rt.canonHoldBytes >= minHeld, "予約が足りない: ${rt.canonHoldBytes}")
                        assertTrue(m.memoryAccount.usedBytes >= rt.canonHoldBytes)
                        assertEquals(KillResult.DELIVERED, m.killLocked(pid, KillSignal.KILL))
                        return@eventuallyDescribe true
                    }
                    rt.guestCallDepth > 0
                }
                // tick は、realloc・post-return に入るまで（読み込みなどの燃料待ち）だけ進める。
                // 中でも進めると、使い切る前に補充され続けて、燃料待ちにならないことがある
                if (!inGuest) h.scheduler.tick()
                false
            }
            eventuallyDescribe(60_000, { "kill で終わらない: ${rt.process.state}" }) {
                h.scheduler.tick()
                rt.process.state.isTerminal
            }
            m.lock.withLockValue {
                assertEquals(ProcessState.KILLED, rt.process.state)
                assertEquals(0L, m.memoryAccount.usedBytes, "kill の後に勘定が残った")
            }
        }
    }

    @Test
    fun `深い tuple の引数は、RAM 1 MiB の台では断られる`() = assertRefused(argument(nested(90), 10_000))

    @Test
    fun `同じ領域を指す入れ子の list は、RAM 1 MiB の台では断られる`() {
        // 4 つの要素がみな同じ領域（場所 0、4 MiB - 1 KiB）を指す
        val pair = "\\00\\00\\00\\00\\00\\fc\\3f\\00"
        assertRefused(argument("(list u8)", 4, pages = 64, data = "(data (i32.const 0) \"${pair.repeat(4)}\")"))
    }

    @Test
    fun `終わらない post-return が持つ結果は、RAM 1 MiB の台では断られる`() = assertRefused(result(nested(90), 5_000))

    @Test
    fun `大きな乱数の結果は、RAM 1 MiB の台では断られる`() = assertRefused(hostResult())

    @Test
    fun `正常に済んだ呼び出しの分は、プロセスが生きている間に勘定へ返る`() = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            // 返らなければ、数回の呼び出しで予約が積み上がって RAM の上限を超える（finishLocked の保険は終わった後にしか効かない）
            val m = h.machine(fuelPerTick = 1_000_000, memoryBytes = 2L shl 20)
            val pid = exec(m, repeated(30))
            val rt = m.rt(pid)
            eventuallyDescribe(60_000, { "終わらない: ${rt.process.state}、勘定 ${m.memoryAccount.usedBytes}" }) {
                h.scheduler.tick()
                rt.process.state.isTerminal
            }
            m.lock.withLockValue {
                assertEquals(ProcessState.EXITED, rt.process.state, "${rt.lastError}")
                assertEquals(0, rt.process.exitCode)
                assertEquals(0L, m.memoryAccount.usedBytes, "終わった後に勘定が残った")
            }
        }
    }

    @Test
    fun `realloc が戻らない間は引数の分を勘定に載せ、kill で戻る`() =
        assertHeldUntilKilled(argument(nested(90), 2_000), minHeld = 2_000L * 91 * 96 - 65_536)

    @Test
    fun `post-return が戻らない間は結果の分を勘定に載せ、kill で戻る`() =
        assertHeldUntilKilled(result(nested(90), 2_000), minHeld = 2_000L * 91 * 96 - 65_536)

    @Test
    fun `ホストの結果を受ける realloc が戻らない間は結果の分を勘定に載せ、kill で戻る`() =
        assertHeldUntilKilled(hostResult(), minHeld = (1L shl 20) - 65_536)
}
