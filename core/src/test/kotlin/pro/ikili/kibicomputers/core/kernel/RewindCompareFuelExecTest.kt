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
import pro.ikili.kibicomputers.core.runtime.fuel.FuelCosts
import pro.ikili.kibicomputers.core.runtime.fuel.typeCompareFuel
import pro.ikili.kibicomputers.core.runtime.validation.TypeCosts
import pro.ikili.kibicomputers.core.runtime.validation.TypeShape
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import run.endive.wasm.Parser
import java.io.ByteArrayInputStream
import java.time.Duration
import org.junit.jupiter.api.assertTimeoutPreemptively as timeout

/**
 * `exec` の経路（挿入 → 待機点への変換 → コンパイルあり）で、巻き直しの入口の `ref.cast` の比べの燃料（#1155）を、巻き戻すたびに
 * マシンの燃料から借りとして引く。入出力の待ち（`poll_oneoff`。条件がまだそろっていない待ち）と燃料切れの巻き戻しの両方で確かめる。
 *
 * コマンドの `_start` は、宣言の型が `(ref null %a)` のローカル [K] 個に、同じ形の別の rec グループの型 %b の値を入れ、待ち点をまたいで読む
 * （巻き直しのたびに、ローカルごとに %b と %a の構造の比べが走る）
 */
class RewindCompareFuelExecTest {
    private val limit = Duration.ofSeconds(120)

    /** `true` の間は、テストの tick を進めない（待ちを登録する前のフックで待つあいだ。進めると借りが払われてしまう） */
    private val holdTicks = java.util.concurrent.atomic.AtomicBoolean()

    private fun command(poll: Boolean, count: Int): ByteArray {
        val locals = (0 until K).joinToString(" ") { "(local %v$it (ref null %a))" }
        val sets = (0 until K).joinToString(" ") { "(local.set %v$it (call %mk))" }
        val reads = (0 until K).joinToString(" ") { "(if (ref.is_null (local.get %v$it)) (then (unreachable)))" }
        val wait = if (poll) {
            "(drop (call %poll_oneoff (i32.const 48) (i32.const 256) (i32.const 1) (i32.const 512)))"
        } else {
            "(drop (call %fd_write (i32.const 1) (i32.const 0) (i32.const 1) (i32.const 8)))"
        }
        return WitTool.wat(
            """
            (module
              (rec (type %a (struct ${"(field i32) ".repeat(FIELDS)})))
              (rec (type %b (struct ${"(field i32) ".repeat(FIELDS)})))
              (import "wasi_snapshot_preview1" "fd_write" (func %fd_write (param i32 i32 i32 i32) (result i32)))
              (import "wasi_snapshot_preview1" "poll_oneoff" (func %poll_oneoff (param i32 i32 i32 i32) (result i32)))
              (import "wasi_snapshot_preview1" "proc_exit" (func %exit (param i32)))
              (memory (export "memory") 1)
              (func %mk (result (ref null %a)) (struct.new_default %b))
              (func (export "_start") (local %i i32) $locals
                (i32.store (i32.const 0) (i32.const 16))
                (i32.store (i32.const 4) (i32.const 1))
                (i32.store8 (i32.const 16) (i32.const 46))
                ;; 相対の単調時計（id 1）で 1 ms 待つ購読
                (i32.store (i32.const 64) (i32.const 1))
                (i64.store (i32.const 72) (i64.const 1000000))
                $sets
                (loop %l
                  $wait
                  $reads
                  (local.set %i (i32.add (local.get %i) (i32.const 1)))
                  (br_if %l (i32.lt_u (local.get %i) (i32.const $count))))
                (call %exit (i32.const 0))))
            """.trimIndent().replace('%', '$'),
        )
    }

    /** `_start` のフレーム 1 つの比べの燃料（ローカル [K] 個 × 型 %a（型 0）の比べ 1 回） */
    private fun perFrame(wasm: ByteArray): Long {
        val types = Parser.builder().withValidation(false).build().parse { ByteArrayInputStream(wasm) }.typeSection()
        return K * typeCompareFuel(TypeCosts.bounded(TypeShape.of(types, strict = false), FuelCosts.TYPE_COMPARE_MAX_STEPS).compareSteps(0))
    }

    private fun run(command: ByteArray, fuelPerTick: Long, setup: (Harness) -> Unit = {}, check: (Harness, Machine, Int) -> Unit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            setup(h)
            val m = h.machine(fuelPerTick = fuelPerTick)
            m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
            val f = m.vfs.open(VfsPath.parse("/cmd"), OpenOptions(read = true, write = true, create = true, truncate = true))
            m.vfs.write(f, command, 0, command.size)
            val pid = m.exec("/cmd", KernelDrivers.DEFAULT, SpawnOptions())
            assertEquals(ProcessKind.WAIT_POINT, m.lock.withLockValue { m.kernel.processes[pid]!!.kind })
            eventually(60_000, "終わらない") {
                if (!holdTicks.get()) h.scheduler.tick()
                m.stateOf(pid).isTerminal
            }
            assertEquals(ProcessState.EXITED, m.stateOf(pid))
            assertEquals(0, m.lock.withLockValue { m.kernel.processes[pid]?.exitCode })
            check(h, m, pid)
        }
    }

    @Test
    fun `入出力の待ちで巻き戻すたびに、比べの燃料をマシンの燃料から引く`() = timeout(limit) {
        val count = 20
        val wasm = command(poll = true, count = count)
        val frame = perFrame(wasm)
        assertTrue(frame > 0)
        // 1 tick の燃料を大きくして、燃料切れの巻き戻しを起こさない。巻き戻しは poll_oneoff の待ちだけ（どれも _start のフレーム 1 つ）。
        // 1 ms の時計が呼ぶ前に過ぎていれば、poll_oneoff は待たずに返る（巻き戻さない）ことがあるので、回数はちょうど count とは限らない
        run(wasm, fuelPerTick = 500_000_000) { h, _, _ ->
            assertEquals(0L, h.scheduler.fuelUnwinds.get() + h.scheduler.fuelYields.get(), "燃料切れで巻き戻した")
            assertEquals(0L, h.scheduler.rewindCompareParks.get(), "燃料が足りるのに止めた")
            val charged = h.scheduler.rewindCompareFuel.get()
            assertEquals(0L, charged % frame, "フレームの定数の倍でない: $charged（フレーム $frame）")
            assertTrue(charged / frame in (count / 2)..count, "巻き戻した回数 ${charged / frame}")
            assertTrue(h.scheduler.fuelConsumed.get() >= charged, "使った燃料 ${h.scheduler.fuelConsumed.get()}")
        }
    }

    @Test
    fun `入出力の待ちの条件が登録の時点でそろっていても、比べの燃料の借りが残るあいだは巻き直さずに燃料待ちへ並ぶ`() = timeout(limit) {
        val count = 6
        val wasm = command(poll = true, count = count)
        val frame = perFrame(wasm)
        val fuelPerTick = 1_000L
        assertTrue(frame > fuelPerTick, "フレームの定数 $frame が 1 tick の燃料より大きくない")
        run(
            wasm,
            fuelPerTick = fuelPerTick,
            setup = { h ->
                // 判定のときは待つ（1 ms の時計）が、待ちを登録する前に鳴り終わる: 登録の時点でそろっている道（その場で巻き直す道）を作る
                h.scheduler.hooks.beforeWaitRegister = { _, _ ->
                    holdTicks.set(true)
                    try {
                        Thread.sleep(30)
                    } finally {
                        holdTicks.set(false)
                    }
                }
            },
        ) { h, _, _ ->
            val parks = h.scheduler.rewindCompareParks.get()
            assertTrue(parks > 0, "借りがあるのに、巻き直しを止めなかった（比べの燃料 ${h.scheduler.rewindCompareFuel.get()}、燃料切れ ${h.scheduler.fuelUnwinds.get()}）")
            val charged = h.scheduler.rewindCompareFuel.get()
            assertEquals(0L, charged % frame, "フレームの定数の倍でない: $charged（フレーム $frame）")
            assertTrue(parks <= charged / frame, "止めた回数 $parks が巻き戻した回数 ${charged / frame} より多い")
        }
    }

    @Test
    fun `燃料切れで巻き戻すたびに、比べの燃料を巻き戻しの費用と一緒に引く`() = timeout(limit) {
        val wasm = command(poll = false, count = 2_000)
        val frame = perFrame(wasm)
        run(wasm, fuelPerTick = 50_000) { h, _, _ ->
            val unwinds = h.scheduler.fuelUnwinds.get() + h.scheduler.fuelYields.get()
            assertTrue(unwinds > 0, "燃料切れで巻き戻していない")
            // fd_write（標準出力は閉じている）はその場で返り、待たない。巻き戻しは燃料切れのものだけで、どれも _start のフレーム 1 つ
            assertEquals(unwinds * frame, h.scheduler.rewindCompareFuel.get())
            assertTrue(h.scheduler.fuelConsumed.get() >= unwinds * frame, "使った燃料 ${h.scheduler.fuelConsumed.get()}")
        }
    }

    private companion object {
        /** 待ち点をまたぐ、具体的な型の参照のローカルの数 */
        const val K = 16

        /** 双子の struct のフィールドの数（比べの段の数が slack を十分に超える） */
        const val FIELDS = 300
    }
}
