package pro.ikili.kibicomputers.neoforge.gametest

import net.minecraft.gametest.framework.GameTestHelper
import net.neoforged.bus.api.EventPriority
import net.neoforged.neoforge.common.NeoForge
import net.neoforged.neoforge.event.tick.ServerTickEvent

/**
 * 試験の [task] を毎 tick 1 回呼ぶ。GameTest の予定の表（`GameTestInfo.runAtTickTimeMap`）には、いつも 1 項目だけを積む（#1029）。
 *
 * バニラの `GameTestHelper.onEachTick` は、今の tick からタイムアウトまでの全 tick 分の項目を表に積み、`GameTestInfo.tickInternal` が
 * 毎 tick それを全部なめる。タイムアウトの長い試験（負荷試験の 200,000 tick）では、その走査が入力待ちのメインスレッドのサンプルの
 * 約 9 割になり、MSPT の底がほぼ試験の枠組みの費用になっていた（`docs/load-test.md` の「#965 の結果」）。
 *
 * ここでは、次の tick の項目を 1 つだけ積み、その tick の GameTest の後（[ServerTickEvent.Post]）で同じ Runnable を次の tick に積み直す。
 * 呼ばれる位置（`tickInternal` の表を回すところ）、例外の扱い（バニラの `catch (Exception)` が試験の失敗にする）、タイムアウトの
 * 扱い（最後の呼び出しは `timeoutTicks - 1` の tick）は `onEachTick` と同じ。
 *
 * - [task] の中（表を回している途中）では積み直さない。回している途中に足すと、同じ tick にもう一度走ることがある（#874。
 *   `ClaimIoGameTests` の `onEachTick` のコメント）
 * - 積む Runnable は 1 つのインスタンスを使い回し（表のキーは Runnable なので、同じものを積めば項目は増えずに上書きになる）、
 *   その tick に走ったときだけ積み直す（tick rate が止まっていて GameTest が回らなかった tick は、積んだ項目を残したままにする）
 * - 試験が終わった（成功・失敗・タイムアウト）か [stop] したら、次の [ServerTickEvent.Post] で外し、参照を残さない
 *
 * メインスレッドだけで使う
 */
internal class EveryTick private constructor(private val helper: GameTestHelper, task: Runnable) {
    private val runnable = Runnable {
        ranAt = helper.tick
        if (!stopped) task.run()
    }

    private var stopped = false

    /** 最後に走った tick（まだなら -1）。走っていない項目は表に残っているので、積み直さない */
    private var ranAt = -1L

    /** これ以上呼ばない（[task] の中から呼んでもよい） */
    fun stop() {
        stopped = true
    }

    /** 積み直す。外すなら false */
    private fun reschedule(): Boolean {
        if (stopped || helper.testInfo.isDone) return false
        // この tick に走っていない（tick rate が止まっていて GameTest が回らなかった）なら、積んだ項目がまだ残っている
        if (ranAt != helper.tick) return true
        val next = helper.tick + 1
        if (next >= helper.testInfo.timeoutTicks) return false
        helper.runAtTickTime(next, runnable)
        return true
    }

    companion object {
        private val active = ArrayList<EveryTick>()
        private var installed = false

        /**
         * [task] を、今の tick から試験のタイムアウトの前の tick まで毎 tick 呼ぶ。試験の関数の中（`startTest`。表を回す前）から呼ぶと、
         * 1 回目は同じ tick に走る（`onEachTick` と同じ）
         */
        fun start(helper: GameTestHelper, task: Runnable): EveryTick {
            installListener()
            val every = EveryTick(helper, task)
            if (helper.tick < helper.testInfo.timeoutTicks) {
                helper.runAtTickTime(helper.tick, every.runnable)
                active += every
            }
            return every
        }

        /** 1 回だけ登録する（外さない。動いているものがなければ何もしない） */
        private fun installListener() {
            if (installed) return
            installed = true
            NeoForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, ServerTickEvent.Post::class.java) {
                if (active.isNotEmpty()) active.removeIf { !it.reschedule() }
            }
        }
    }
}
