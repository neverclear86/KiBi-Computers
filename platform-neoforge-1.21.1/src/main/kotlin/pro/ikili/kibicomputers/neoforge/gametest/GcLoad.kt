package pro.ikili.kibicomputers.neoforge.gametest

import pro.ikili.kibicomputers.core.kernel.MachineScheduler
import pro.ikili.kibicomputers.neoforge.machine.ServerMachines
import java.lang.management.ManagementFactory
import java.util.Locale

/**
 * GC のオブジェクトの数え直し（#1002）が走る台の負荷試験（#1063。`-PloadTestOs=standard-gc`）の設定。標準 OS のシェルから
 * `/bin/gc`（`image:loadtest-gc`。core のテストの `gc-load.wat`）を動かす。
 *
 * @property machines 作らずに待つ対照（[LoadPhase.GC_CONTROL]）と、作っては待つ段階（[LoadPhase.GC_CHURN]）の台数（`-PloadTestGcMachines`。
 *   0 なら全台）。先頭から取る
 * @property elements 作っては待つ段階・待たずに作り続ける段階の、1 回に作って捨てる i8 の配列の要素の数（`-PloadTestGcElements`。
 *   RAM には 64 + 16 × 要素 バイトで数える。既定 4,096 で約 64 KiB。数え直すきっかけの下限（64 KiB）を 1 回で超える）
 * @property waitMillis 1 回作ってから待つ時間（ミリ秒。`-PloadTestGcWaitMillis`。既定 50 = 1 tick）
 * @property heavyMachines 最悪の手間の段階（[LoadPhase.GC_CHAIN]・[LoadPhase.GC_TABLES]）の台数（`-PloadTestGcHeavyMachines`。0 なら
 *   計算させる台数（busy）と、サーバー全体の RAM の勘定の残りの半分に収まる台数の小さい方）
 */
internal data class GcLoadSettings(
    val machines: Int,
    val elements: Int,
    val waitMillis: Int,
    val heavyMachines: Int,
    /** マシンの RAM の差し替え（MiB。`-PloadTestMachineRam`。#1095 の RAM を大きくした回。0 なら既定のまま） */
    val machineRamMiB: Int = 0,
) {
    companion object {
        const val MACHINES_PROPERTY: String = "kibicomputers.loadTest.gcMachines"
        const val ELEMENTS_PROPERTY: String = "kibicomputers.loadTest.gcElements"
        const val WAIT_MILLIS_PROPERTY: String = "kibicomputers.loadTest.gcWaitMillis"
        const val HEAVY_MACHINES_PROPERTY: String = "kibicomputers.loadTest.gcHeavyMachines"
        const val MACHINE_RAM_PROPERTY: String = "kibicomputers.loadTest.machineRam"

        /** 鎖・テーブルの段階で、待ちごとに作って捨てる配列の要素の数（約 64 KiB。鎖のコマンドは RAM の残りをこの 2 個分にする） */
        const val HEAVY_GARBAGE_ELEMENTS: Int = 4096

        /** テーブルの段階のテーブルの本数（`gc-load.wat`）と、1 本の要素の上限（`ModuleLimits.maxTableElements`） */
        const val TABLES: Int = 16
        const val MAX_TABLE_ELEMENTS: Int = 100_000

        /** anyref のテーブルの要素 1 つを RAM に数える大きさ（#361。参照 20 + i31ref 16） */
        const val TABLE_ELEMENT_BYTES: Long = 36

        fun fromProperties(count: Int): GcLoadSettings = GcLoadSettings(
            machines = LoadSettings.intProperty(MACHINES_PROPERTY).takeIf { it > 0 }?.coerceAtMost(count) ?: count,
            elements = LoadSettings.intProperty(ELEMENTS_PROPERTY).takeIf { it > 0 } ?: 4096,
            waitMillis = LoadSettings.intProperty(WAIT_MILLIS_PROPERTY).takeIf { it > 0 } ?: 50,
            heavyMachines = LoadSettings.intProperty(HEAVY_MACHINES_PROPERTY).coerceAtMost(count),
            machineRamMiB = LoadSettings.intProperty(MACHINE_RAM_PROPERTY).coerceAtLeast(0),
        )

        /** テーブルの段階の 1 本の要素の数: テーブルの要素の RAM が、マシンの RAM の半分に収まる数（[MAX_TABLE_ELEMENTS] まで） */
        fun tableElements(memoryBytes: Long): Int = (memoryBytes / 2 / TABLES / TABLE_ELEMENT_BYTES).coerceIn(1, MAX_TABLE_ELEMENTS.toLong()).toInt()
    }
}

/**
 * 数え直しと許可の待ちの数え口（サーバー全体の累計。#1063）と JVM の GC。段階の測る区間の始めと終わりで差を取る。
 * 最大（数え直し 1 回の時間・許可の列で 1 回に待った時間）は累計でないので、区間の始めに読み捨て（[MachineScheduler.takeGcRecountMaxNanos]）、
 * 終わりに読む
 */
internal data class GcCounters(
    val recounts: Long,
    val work: Long,
    val released: Long,
    val fuel: Long,
    val failures: Long,
    val nanos: Long,
    val permitQueued: Long,
    val permitWaitNanos: Long,
    val jvmGcCount: Long,
    val jvmGcMillis: Long,
    /** 数え直しの区切りの数（#1095） */
    val slices: Long = 0,
    /** 数え直しを区切って許可と CPU を返した回数（#1095） */
    val parks: Long = 0,
    /** 途中の状態のヒープの上限に当たって、数え直しをすぐに始められず待った回数（#1095。待ち点ごとに 1 回） */
    val deferrals: Long = 0,
) {
    operator fun minus(o: GcCounters): GcCounters = GcCounters(
        recounts - o.recounts, work - o.work, released - o.released, fuel - o.fuel, failures - o.failures, nanos - o.nanos,
        permitQueued - o.permitQueued, permitWaitNanos - o.permitWaitNanos, jvmGcCount - o.jvmGcCount, jvmGcMillis - o.jvmGcMillis,
        slices - o.slices, parks - o.parks, deferrals - o.deferrals,
    )

    companion object {
        private val gcBeans = ManagementFactory.getGarbageCollectorMXBeans()

        fun read(s: MachineScheduler): GcCounters = GcCounters(
            s.gcRecountCount, s.gcRecountWorkTotal, s.gcRecountReleasedTotal, s.gcRecountFuelTotal, s.gcRecountFailureCount, s.gcRecountNanosTotal,
            s.permitQueuedGrantCount, s.permitWaitNanosTotal,
            gcBeans.sumOf { it.collectionCount.coerceAtLeast(0) }, gcBeans.sumOf { it.collectionTime.coerceAtLeast(0) },
            s.gcRecountSliceCount, s.gcRecountParkCount, s.gcRecountDeferralCount,
        )
    }
}

/**
 * 1 つの段階の、測った区間の数え直しと許可の待ち（#1063）。
 *
 * @property machines GC のコマンドを動かした台の数（GC の段階でなければ 0）
 * @property command 打ち込んだコマンド（GC の段階でなければ空）
 * @property counters 測った区間の数え口の増分
 * @property maxRecountNanos 測った区間の数え直し 1 回の時間の最大
 * @property maxPermitWaitNanos 測った区間の、許可の列で 1 回に待った時間の最大
 * @property peakPermitWaiting 10 tick ごとに数えた、許可の列に並んでいる待ち手の数の最大
 * @property peakFuelDebt 10 tick ごとに数えた、GC の台のマシンの燃料の借り（負の燃料の深さ）の最大（GC の段階でなければ -1）
 * @property minMachineRecounts GC の台ごとの、測った区間（測りはじめから終わりまで）の数え直しの回数の最小（GC の段階でなければ -1）
 * @property maxMachineRecounts [minMachineRecounts] の最大
 * @property maxSliceNanos 測った区間の、数え直しの区切り 1 つの時間の最大（#1095。許可を持って辿った時間）
 * @property peakWalks 測った区間の、途中の状態を同時に持った数え直しの数の最大（#1095）
 */
internal data class GcPhaseStats(
    val machines: Int,
    val command: String,
    val counters: GcCounters,
    val maxRecountNanos: Long,
    val maxPermitWaitNanos: Long,
    val peakPermitWaiting: Int,
    val peakFuelDebt: Long,
    val minMachineRecounts: Long,
    val maxMachineRecounts: Long,
    val maxSliceNanos: Long = 0,
    val peakWalks: Int = 0,
)

/**
 * GC の負荷試験の回の条件（#1063。結果に書く）。
 *
 * @property machineMemoryBytes マシンの RAM（設定の値。実行時に読んだもの）
 * @property serverMemoryLimitBytes サーバー全体の RAM の勘定の上限（`SchedulerConfig.totalMemoryBytes`。既定は JVM の最大ヒープの半分）
 * @property serverMemoryUsedBytes 最悪の手間の段階に入る前の、サーバー全体の勘定の数えている量
 * @property heavyMachines 最悪の手間の段階の台数
 * @property tableElements テーブルの段階の 1 本の要素の数
 */
internal data class GcRunInfo(
    val settings: GcLoadSettings,
    val machineMemoryBytes: Long,
    val serverMemoryLimitBytes: Long,
    val serverMemoryUsedBytes: Long,
    val heavyMachines: Int,
    val tableElements: Int,
)

/** GC の負荷試験の節（#1063。[LoadReport.toMarkdown]）。[phases] は測る区間のある段階（GC の数え口を読んだもの） */
internal fun gcSection(info: GcRunInfo?, phases: List<PhaseResult>, fuelPerTick: Long): String {
    val withGc = phases.filter { it.gc != null }
    if (withGc.isEmpty()) return ""
    val mib = 1024.0 * 1024.0
    val sb = StringBuilder("\nGC の数え直しと許可の待ち（#1063。測った区間の増分。サーバー全体）:\n\n")
    val permits = (ServerMachines.schedulerConfig)?.maxConcurrentMachines
    sb.append(
        String.format(
            Locale.ROOT, "- JVM の最大ヒープ %.0f MiB、許可の数（maxConcurrentMachines）%s、fuelPerTick %d\n",
            Runtime.getRuntime().maxMemory() / mib, permits?.toString() ?: "?", fuelPerTick,
        ),
    )
    info?.let {
        sb.append(
            String.format(
                Locale.ROOT,
                "- マシンの RAM %.0f MiB、サーバー全体の RAM の勘定 %.0f MiB（最悪の手間の段階の前に数えていた量 %.0f MiB）、" +
                    "作っては待つ台 %d（%d 要素 = %d バイトを作っては %d ms 待つ）、最悪の手間の段階の台 %d、テーブル %d 本 × %d 要素\n",
                it.machineMemoryBytes / mib, it.serverMemoryLimitBytes / mib, it.serverMemoryUsedBytes / mib,
                it.settings.machines, it.settings.elements, 64 + 16L * it.settings.elements, it.settings.waitMillis,
                it.heavyMachines, GcLoadSettings.TABLES, it.tableElements,
            ),
        )
    }
    val idle = phases.firstOrNull { it.phase == LoadPhase.IDLE }?.tick?.avg
    sb.append("\n| 段階 | GC の台 | MSPT 平均 / p95 / 最大（入力待ちとの差） | 数え直し（回 / 台・秒） | 手間 / 回 | 時間 合計 / 最大 | ns / 手間 | 返した量 | 数え直しの燃料 | 失敗 | 台ごとの回数（最小 / 最大） |\n")
    sb.append("| --- | --: | --: | --: | --: | --: | --: | --: | --: | --: | --: |\n")
    for (p in withGc) {
        val g = p.gc!!
        val c = g.counters
        val seconds = p.tick.ticks / 20.0
        val perMachineSecond = if (g.machines > 0 && seconds > 0) c.recounts / (g.machines * seconds) else 0.0
        sb.append(
            String.format(
                Locale.ROOT, "| %s | %d | %.2f / %.2f / %.2f%s | %d（%.2f） | %s | %.0f / %.2f ms | %s | %.0f MiB | %d | %d | %s |\n",
                p.phase.label, g.machines, p.tick.avg, p.tick.p95, p.tick.max,
                idle?.let { String.format(Locale.ROOT, "（%+.2f）", p.tick.avg - it) } ?: "",
                c.recounts, perMachineSecond,
                if (c.recounts > 0) String.format(Locale.ROOT, "%.0f", c.work.toDouble() / c.recounts) else "-",
                c.nanos / 1e6, g.maxRecountNanos / 1e6,
                if (c.work > 0) String.format(Locale.ROOT, "%.1f", c.nanos.toDouble() / c.work) else "-",
                c.released / mib, c.fuel, c.failures,
                if (g.minMachineRecounts >= 0) "${g.minMachineRecounts} / ${g.maxMachineRecounts}" else "-",
            ),
        )
    }
    sb.append("\n| 段階 | 区切り（回 / 数え直し 1 回あたり） | 区切り 1 つの最大 | 区切って返した | 上限で待った | 途中の状態の同時の最大 |\n")
    sb.append("| --- | --: | --: | --: | --: | --: |\n")
    for (p in withGc) {
        val g = p.gc!!
        val c = g.counters
        sb.append(
            String.format(
                Locale.ROOT, "| %s | %d（%s） | %.2f ms | %d | %d | %d |\n",
                p.phase.label, c.slices,
                if (c.recounts > 0) String.format(Locale.ROOT, "%.1f", c.slices.toDouble() / c.recounts) else "-",
                g.maxSliceNanos / 1e6, c.parks, c.deferrals, g.peakWalks,
            ),
        )
    }
    sb.append("\n| 段階 | 許可の列で受け取った回数 | 待ち 平均 / 最大 | 列の長さの最大 | 燃料の借りの最大 | スレッドを持って燃料を待った | JVM の GC（回 / ms） | CPU 時間 | 燃料 1 あたりの CPU 時間 |\n")
    sb.append("| --- | --: | --: | --: | --: | --: | --: | --: | --: |\n")
    for (p in withGc) {
        val g = p.gc!!
        val c = g.counters
        val consumed = p.fuel?.consumed ?: 0
        sb.append(
            String.format(
                Locale.ROOT, "| %s | %d | %s / %.2f ms | %d | %s | %s | %d / %d | %s | %s |\n",
                p.phase.label, c.permitQueued,
                if (c.permitQueued > 0) String.format(Locale.ROOT, "%.1f µs", c.permitWaitNanos / 1e3 / c.permitQueued) else "-",
                g.maxPermitWaitNanos / 1e6, g.peakPermitWaiting,
                if (g.peakFuelDebt >= 0) g.peakFuelDebt.toString() else "-",
                p.fuel?.blockingWaits?.toString() ?: "-",
                c.jvmGcCount, c.jvmGcMillis,
                if (p.cpuNanos >= 0) String.format(Locale.ROOT, "%.1f s", p.cpuNanos / 1e9) else "-",
                if (p.cpuNanos > 0 && consumed > 0) String.format(Locale.ROOT, "%.1f ns", p.cpuNanos.toDouble() / consumed) else "-",
            ),
        )
    }
    sb.append("\nGC の段階のコマンド: ")
    sb.append(withGc.filter { it.gc!!.command.isNotEmpty() }.joinToString("、") { "${it.phase.label} `${it.gc!!.command}`" })
    sb.append('\n')
    return sb.toString()
}
