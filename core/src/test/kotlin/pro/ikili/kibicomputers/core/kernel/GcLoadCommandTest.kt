package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.fuel.FuelCosts
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import java.time.Duration
import org.junit.jupiter.api.assertTimeoutPreemptively as timeout

/**
 * 負荷試験の GC のコマンド（`gc-load.wat`。接続層の `image:loadtest-gc` の `/bin/gc`。#1063）を `exec` の経路
 * （挿入 → 待機点への変換 → コンパイルあり）で動かし、モードごとに、思った形（待機点型・燃料切れも待ち点にできる）で読み込まれ、
 * 思った道で数え直しが走り、累計でマシンの RAM の何倍作っても止まらないことを確かめる。負荷試験が静かに別のものを測らないための確かめ
 */
class GcLoadCommandTest {
    private val limit = Duration.ofSeconds(120)

    private val ram = 2L shl 20

    private val wasm: ByteArray by lazy {
        WitTool.wat(checkNotNull(javaClass.getResource("/kibicomputers/wat/gc-load.wat")) { "gc-load.wat がない" }.readText())
    }

    /** 動かしている間に数え口を見るもの（[until] が真になったら止める） */
    private class Run(val h: Harness, val m: Machine, val pid: Int) {
        val scheduler: MachineScheduler get() = h.scheduler

        /**
         * プロセスを動かしているワーカーがいない（カーネルロックの中で `RUNNING` でない）ときに、ロックを持ったまま [block] で数え口を読む。
         * ワーカーは数え直しの数え口（回数・手間）をロックの外で足し、燃料の数え口を後でロックを取ってから足す（`ProcessRunner.startGcRecount`・`continueGcRecount`）。
         * その間はずっと `RUNNING` のままで、`RUNNING` から出るのは燃料を足すのと同じロックの中なので、ここで読んだ数え口どうしは合っている。
         * tick は進めない（待ちに入ったプロセスは、次の tick まで起きない）
         */
        fun <T> settled(block: () -> T): T {
            var out: Result<T>? = null
            eventually(10_000, "プロセスを動かしているワーカーがいなくならない") {
                m.lock.withLockValue {
                    if (m.kernel.processes[pid]!!.state == ProcessState.RUNNING) {
                        false
                    } else {
                        out = runCatching(block)
                        true
                    }
                }
            }
            return out!!.getOrThrow()
        }
    }

    /**
     * `gc <args>` を動かし、[until] が真になるまで tick を進める。途中でプロセスが終わったら失敗にする（どのモードも Ctrl+C まで終わらない）。
     * 終わったら [check] を呼び、プロセスを止める
     */
    private fun run(args: List<String>, fuelPerTick: Long, until: (Run) -> Boolean, check: (Run) -> Unit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val m = h.machine(fuelPerTick = fuelPerTick, memoryBytes = ram)
            m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
            val f = m.vfs.open(VfsPath.parse("/gc"), OpenOptions(read = true, write = true, create = true, truncate = true))
            m.vfs.write(f, wasm, 0, wasm.size)
            val pid = m.exec("/gc", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("gc") + args))
            m.lock.withLockValue {
                assertEquals(ProcessKind.WAIT_POINT, m.kernel.processes[pid]!!.kind)
                // 燃料切れも待ち点にできる（段1の変換）。断られると、燃料切れの巻き戻しの道の数え直しが起きない
                assertTrue(m.runtimes.getValue(pid).program.fuelYield, "燃料切れを待ち点にできない形で読み込まれた")
            }
            val r = Run(h, m, pid)
            var ticks = 0
            eventually(60_000, "条件がそろわない: $args") {
                h.scheduler.tick()
                ticks++
                if (m.stateOf(pid).isTerminal) throw endedEarly(h, m, pid, args, ticks)
                until(r)
            }
            check(r)
            assertEquals(0L, h.scheduler.gcRecountFailures.get())
            // 2 つの数え口は、ワーカーが続けて足す別々の原子変数なので、ワーカーが足している最中でないときに読む
            val (all, own) = r.settled { h.scheduler.gcRecounts.get() to m.gcRecountCount }
            assertEquals(all, own, "台ごとの数え口とサーバー全体の数え口が合わない")
            m.lock.withLockValue { m.killLocked(pid, KillSignal.KILL) }
            eventually(10_000, "止まらない") {
                h.scheduler.tick()
                m.stateOf(pid).isTerminal
            }
        }
    }

    /**
     * 途中で終わったプロセスの、終わり方の手がかりを集めた失敗（#1107）。CI で 1 回だけ `CRASHED` で落ち、理由が出なかったので、
     * カーネルが書いた理由（`crashReason`）・終了コード・メモリの断り・数え直しの数え口をメッセージに入れ、最後の例外（`lastError`）を cause に付ける。
     * `crashReason` は `internal error (…)` のように例外のメッセージを捨てるので、cause がないとカーネルの `check` の失敗やホストの
     * `OutOfMemoryError`・`StackOverflowError` を見分けられない。
     * プロセスの表と runtime（素の HashMap）はカーネルロックで守られているので、ロックの中で読む。`crashReason` も終わる前にロックの中で書かれるので、
     * 終わりを見た後にロックを取れば見える。`exec` で起こした親のないプロセスは自動では刈り取られないが、runtime がなくても失敗を作れるようにする
     */
    private fun endedEarly(h: Harness, m: Machine, pid: Int, args: List<String>, ticks: Int): AssertionError {
        val s = h.scheduler
        var cause: Throwable? = null
        val detail = m.lock.withLockValue {
            val p = m.kernel.processes[pid]
            val rt = m.runtimes[pid]
            cause = rt?.lastError
            buildString {
                append(p?.state ?: "プロセスなし（刈り取られた）")
                append("（終了コード: ").append(p?.exitCode)
                if (rt == null) {
                    append("、runtime なし（刈り取られた）")
                } else {
                    append("、理由: ").append(rt.crashReason)
                    append("、最後の例外: ").append(rt.lastError?.let { "${it.javaClass.name}: ${it.message}" })
                    append("、grow を断った段: ").append(rt.memoryGrowRefusal)
                    append("、commit を断った段: ").append(rt.memoryCommitRefusal)
                    append("、確保を最後に断った段: ").append(rt.memory.lastRefusal)
                    append("、プロセスの使用: ").append(rt.memory.usedBytes)
                    append("、プロセスの残り: ").append(rt.memory.remainingBytes)
                }
                append("、マシンの RAM の使用: ").append(m.memoryAccount.usedBytes).append(" / ").append(m.memoryAccount.limitBytes)
                append("、tick: ").append(ticks)
                append("、数え直し: ").append(s.gcRecounts.get()).append("（台: ").append(m.gcRecountCount).append("）")
                append("、手間: ").append(s.gcRecountWork.get())
                append("、放した量: ").append(s.gcRecountReleased.get())
                append("、失敗: ").append(s.gcRecountFailures.get())
                append("、見送り: ").append(s.gcRecountDeferrals.get())
                append("、返した: ").append(s.gcRecountParks.get())
                append("、区切り: ").append(s.gcRecountSlices.get())
                append("、燃料切れの巻き戻し: ").append(m.fuelUnwindCount)
                append("）")
            }
        }
        return AssertionError("gc ${args.joinToString(" ")} が終わった: $detail", cause)
    }

    @Test
    fun `作っては待つモードは、入出力の待ちのたびに数え直し、累計でRAMの何倍作っても止まらない`() = timeout(limit) {
        // 1 tick の燃料を大きくして、燃料切れの巻き戻しを起こさない（入出力の待ちの道だけ）
        run(listOf("c", "4096", "1"), fuelPerTick = 500_000_000, until = { it.scheduler.gcRecountReleased.get() > 8 * ram }) { r ->
            assertTrue(r.scheduler.gcRecounts.get() > 0)
            assertTrue(r.scheduler.gcRecountNanosTotal > 0, "数え直しの時間を測っていない")
            assertTrue(r.scheduler.takeGcRecountMaxNanos() > 0, "数え直し 1 回の時間の最大を測っていない")
            assertEquals(0L, r.scheduler.takeGcRecountMaxNanos(), "読んだら 0 に戻る")
        }
    }

    @Test
    fun `大きさ0の対照は、同じように待つが作らないので数え直さない`() = timeout(limit) {
        // 時間は最初の tick から数え（Harness の作成・exec のコンパイルを含めない）、入出力の待ちに入ったのを何度も見るまで続ける。
        // そうしないと、準備が遅いと最初の 1 tick で終わり、待ちに入る前の 0 回を見るだけで通る（引数の誤りで終わっても気付かない）
        var start = 0L
        var waits = 0
        run(
            listOf("c", "0", "1"),
            fuelPerTick = 500_000_000,
            until = { r ->
                if (start == 0L) start = System.nanoTime()
                if (r.m.stateOf(r.pid) == ProcessState.WAITING_EVENT) waits++
                waits >= 20 && System.nanoTime() - start > 300_000_000
            },
        ) { r ->
            assertEquals(0L, r.scheduler.gcRecounts.get())
        }
    }

    @Test
    fun `待たずに作り続けるモードは、燃料切れの巻き戻しで数え直す`() = timeout(limit) {
        run(listOf("f", "4096"), fuelPerTick = 50_000, until = { it.scheduler.gcRecountReleased.get() > 8 * ram }) { r ->
            assertTrue(r.scheduler.gcRecounts.get() > 0)
            assertTrue(r.m.fuelUnwindCount > 0, "巻き戻していない")
        }
    }

    @Test
    fun `鎖のモードは、RAMのほとんどまで鎖を伸ばし、待ちのたびにほぼ鎖の全部を辿る`() = timeout(limit) {
        // 鎖は RAM（2 MiB）から捨てる配列 2 個分（約 128 KiB）と線形メモリ（64 KiB）を除いた分で、約 2 万節（手間 1 節 5）
        val bigWork = 50_000L
        var lastRecounts = 0L
        var lastWork = 0L
        var bigRecounts = 0L
        run(
            listOf("l", "4096", "1"),
            fuelPerTick = 500_000_000,
            until = { r ->
                val n = r.scheduler.gcRecounts.get()
                val w = r.scheduler.gcRecountWork.get()
                if (n > lastRecounts && (w - lastWork) / (n - lastRecounts) >= bigWork) bigRecounts += n - lastRecounts
                lastRecounts = n
                lastWork = w
                bigRecounts >= 20 && r.scheduler.gcRecountReleased.get() > 4 * ram
            },
        ) { r ->
            // 辿った手間の平均は、鎖の全部（手間約 10 万）に近い（数え直しの多くが鎖を伸ばした後のもの）
            assertTrue(r.scheduler.gcRecountWork.get() / r.scheduler.gcRecounts.get() >= bigWork / 2, "手間 ${r.scheduler.gcRecountWork.get()}")
        }
    }

    @Test
    fun `鎖のモードの数え直しは区切って辿り、費用を手持ちから払って燃料を大きく借りない`() = timeout(limit) {
        // 鎖を辿る 1 回の手間（約 10 万）× GC_RECOUNT_WORK 32 で約 320 万は、1 tick の燃料（50 万）より大きい。
        // #1063 まではこれを 1 回で辿って借りにし、残高が約 −320 万まで下がった（負荷試験の「燃料の借りの最大」）。
        // #1095 では 1 スライス（12.5 万）で辿れる分ずつ区切り、続きは手持ちから払うので、借りは最初の区切りの分（1 スライス）までになる
        val bigWork = 50_000L
        var lowestBalance = 0L
        run(
            listOf("l", "4096", "1"),
            fuelPerTick = 500_000,
            until = { r ->
                lowestBalance = minOf(lowestBalance, r.m.fuelBalance)
                val n = r.scheduler.gcRecounts.get()
                n >= 5 && r.scheduler.gcRecountWork.get() / n >= bigWork
            },
        ) { r ->
            // 手間はロックの外、燃料はその後でロックの中で足すので、ワーカーが足している最中でないときに読む
            val (work, fuel) = r.settled { r.scheduler.gcRecountWork.get() to r.scheduler.gcRecountFuelTotal }
            assertEquals(work * FuelCosts.GC_RECOUNT_WORK, fuel, "数え直しの燃料が手間 × GC_RECOUNT_WORK と合わない")
            // 同じ tick の中でその場で次のスライスを足せるときは、返さずに続ける（返すのは tick が進んだ・燃料がなくなったとき）
            assertTrue(r.scheduler.gcRecountParks.get() > 0, "許可を返していない")
            assertTrue(r.scheduler.gcRecountSlices.get() > r.scheduler.gcRecounts.get() * 10, "区切りが少ない")
            // 補充は 1 tick に 50 万までで、借りは最初の区切りの 1 スライス（12.5 万）まで。1 回を借りにすると約 −320 万まで下がる
            assertTrue(lowestBalance > -1_000_000, "燃料を大きく借りた: 残高の最小 $lowestBalance")
        }
    }

    @Test
    fun `テーブルのモードは、ほぼ空の大きなテーブルを根として走査する`() = timeout(limit) {
        // 16 本 × 2,000 要素（1 要素 36 バイトで約 1.1 MiB）。null の要素は 8 個で手間 1 なので、1 回の手間は約 4,000
        run(listOf("t", "2000", "4096", "1"), fuelPerTick = 500_000_000, until = { it.scheduler.gcRecountReleased.get() > 8 * ram }) { r ->
            val avg = r.scheduler.gcRecountWork.get() / r.scheduler.gcRecounts.get()
            assertTrue(avg >= 3_000, "1 回の手間 $avg")
        }
    }
}
