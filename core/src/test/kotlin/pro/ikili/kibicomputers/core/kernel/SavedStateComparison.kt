package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.fail
import pro.ikili.kibicomputers.core.kernel.process.ModuleHash
import pro.ikili.kibicomputers.core.kernel.process.ModuleSource
import pro.ikili.kibicomputers.core.kernel.time.ClockSnapshot
import pro.ikili.kibicomputers.core.kernel.vfs.TmpFileSystem
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.ColdBootReason
import pro.ikili.kibicomputers.core.persist.DeltaBase
import pro.ikili.kibicomputers.core.persist.FullSaveRule
import pro.ikili.kibicomputers.core.persist.MachineIdentity
import pro.ikili.kibicomputers.core.persist.MachineSnapshotSource
import pro.ikili.kibicomputers.core.runtime.StateCaptureMode
import pro.ikili.kibicomputers.core.runtime.WasmInstanceState
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 世代ファイルに入るものの一覧（#1263）。保存の対象を足したら（画面なら #1336）、ここに根を足す。
 * 保存した台・戻した台のどちらも、写しでなく生きた実体をたどる（写しどうしを比べると、`copyForSnapshot` で落としたものが両側から消える）
 */
internal object SavedStateRoots {
    /** 根の型（網羅の検査が、ここからフィールドを挙げる） */
    val types: List<Class<*>> = listOf(
        KernelState::class.java,
        TmpFileSystem::class.java,
        ModuleSource::class.java,
        ModuleHash::class.java,
        WasmInstanceState::class.java,
    )

    /** マシンに 1 つずつのもの: カーネルの状態（マウントの表を含む）と、マウントごとの `/tmp`（カーネルロックの中） */
    fun ofMachine(m: Machine): Map<String, StateNode> = buildMap {
        put("kernel", StateTable.of(m.kernel, "kernel"))
        for (mount in m.kernel.mounts.entries) {
            val fs = m.vfs.fileSystemLocked(mount.id) as? TmpFileSystem ?: continue
            put("tmpfs[${mount.id}]", StateTable.of(fs, "tmpfs"))
        }
    }

    /**
     * プロセスごとの p1 の層（退避した値と `AsyncWait` は `Process` にあるので `kernel` の側に出る。カーネルロックの中）。
     *
     * 限界: インスタンスの状態は `captureState` で取り出すので、`captureState` が取らないものはここでも見えない。
     * 実行時の側（[pro.ikili.kibicomputers.core.kernel.process.ProcessRuntime]。`wakeOnRestore` など）も見ない
     */
    fun ofProcess(m: Machine, pid: Int): Map<String, StateNode> {
        val rt = checkNotNull(m.runtime(pid)) { "pid $pid が動いていない" }
        val instance = rt.instances.singleOrNull()
        val metered = instance != null && instance.module.isFuelMetered
        // 燃料のグローバルは、戻すときに 0 にする（ADR 0082）ので、どちらの側も 0 にして取り出す
        val fuel = if (metered) instance!!.fuel else 0
        if (metered) instance!!.fuel = 0
        val state = try {
            instance?.captureState(StateCaptureMode.FULL)
        } finally {
            if (metered) instance!!.fuel = fuel
        }
        return mapOf(
            "p1[$pid].source" to StateTable.of(rt.program.moduleSource, "p1.source"),
            "p1[$pid].hash" to StateTable.of(rt.program.hash, "p1.hash"),
            "p1[$pid].instance" to StateTable.of(state, "p1.instance"),
        )
    }
}

/**
 * 保存した台と、そこから戻した台の状態を、世代ごとに突き合わせる（#1263）。
 *
 * 元の表は、写しと同じカーネルロックの区間で取る。戻した側の表は、復元の後段のフック（`duringRestoreInstall`・`afterRestoreAdopt`）で取る:
 * 受け手（`RestoreListener`）の中でもプロセスは 1 歩も進んでいないが、その前に `restored` のイベントが入り、プロセスが起こされ、
 * タイマーも鳴りうるので、カーネルの状態はもう変わっている
 */
internal class SavedStateComparison(private val coverage: StateCoverage? = null) {
    /** 写しと、同じ時点の元の台の表・時計 */
    class Captured(val source: MachineSnapshotSource, val state: StateNode, val clocks: ClockSnapshot)

    private val written = HashMap<MachineIdentity, Captured>()

    /**
     * [m] の写しと表を取る（step の途中なら `null`）。写しの中でプロセスを殺す場面は、元と正しく違うので使えない（落とす）。
     * [prepare] は、同じロックの区間で写しの前に呼ぶ
     */
    fun capture(
        m: Machine,
        deltaBase: DeltaBase? = null,
        fullSaveRule: FullSaveRule = FullSaveRule.DEFAULT,
        prepare: () -> Unit = {},
    ): Captured? = m.lock.withLockValue {
        prepare()
        val copy = m.captureCopy(CapturePolicy.SKIP_IF_TRANSIENT, deltaBase, fullSaveRule) ?: return@withLockValue null
        assertEquals(emptyList<Int>(), copy.killedPids, "写しの中で殺した")
        assertEquals(ColdBootReason.NONE, copy.coldBootReason)
        // 閉じたキューの ID は、写しの索引から外して書く（KernelSectionCodec）。元の索引も、次に使うときにする掃除を先に済ませる
        m.kernel.events.sweep(m.kernel.objects)
        val parts = LinkedHashMap(SavedStateRoots.ofMachine(m))
        for (p in m.kernel.processes.all()) if (!p.state.isTerminal) parts += SavedStateRoots.ofProcess(m, p.pid)
        Captured(copy.toSource(), StateNode.Items(parts, null), copy.clocks)
    }

    /** [captured] を [identity] の世代として書いた */
    fun written(identity: MachineIdentity, captured: Captured) {
        written[identity] = captured
    }

    /** [h] で [identity] の世代から 1 台を戻す [restore] の間に表を取り、戻した後（このスレッドで）元の表と比べる */
    fun <T> restoring(h: Harness, identity: MachineIdentity, restore: () -> T): T {
        val saved = written[identity] ?: fail("世代 $identity の元の表がない")
        val hooks = h.scheduler.hooks
        check(hooks.beforeRestoreInstall == null && hooks.duringRestoreInstall == null && hooks.afterRestoreAdopt == null) { "フックがもう使われている" }
        val parts = Collections.synchronizedMap(LinkedHashMap<String, StateNode>())
        val installs = AtomicInteger()
        val problem = AtomicReference<Throwable>()
        val startNanos = AtomicLong()
        val startTick = h.scheduler.now

        // フックで投げると台が CRASHED になるので、失敗は後で投げる
        fun inHook(block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                problem.compareAndSet(null, t)
            }
        }
        hooks.beforeRestoreInstall = { m -> startNanos.set(m.environment.clock.monotonicNanos()) }
        hooks.duringRestoreInstall = { m ->
            inHook {
                installs.incrementAndGet()
                parts += SavedStateRoots.ofMachine(m)
                assertClocksContinue(saved.clocks, m.captureClocks(), m.environment.clock.monotonicNanos() - startNanos.get(), h.scheduler.now - startTick)
            }
        }
        hooks.afterRestoreAdopt = { m, pid -> inHook { parts += SavedStateRoots.ofProcess(m, pid) } }
        val result = try {
            restore()
        } finally {
            hooks.beforeRestoreInstall = null
            hooks.duringRestoreInstall = null
            hooks.afterRestoreAdopt = null
        }
        problem.get()?.let { throw AssertionError("戻した側の表を取れない", it) }
        assertEquals(1, installs.get(), "戻した台は 1 つ")
        val restored = StateNode.Items(LinkedHashMap(parts), null)
        if (coverage != null) coverage.roundTripped(saved.state, restored, "", throughMachine = true) else assertSameState(saved.state, restored, "")
        return result
    }

    /** 単調時計と経過 tick は、保存した値から続く（ずれそのものは比べない。`SavedStateRules`）。進んでよいのは、戻し始めてからの分だけ */
    private fun assertClocksContinue(saved: ClockSnapshot, now: ClockSnapshot, elapsedNanos: Long, elapsedTicks: Long) {
        assertTrue(now.monotonicNanos - saved.monotonicNanos in 0..elapsedNanos, "単調時計が続かない: $saved → $now（$elapsedNanos ns の間）")
        assertTrue(now.uptimeTicks - saved.uptimeTicks in 0..elapsedTicks, "経過 tick が続かない: $saved → $now（$elapsedTicks tick の間）")
    }
}
