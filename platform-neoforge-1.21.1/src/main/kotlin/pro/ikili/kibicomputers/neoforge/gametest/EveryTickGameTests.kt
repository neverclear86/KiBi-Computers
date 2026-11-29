package pro.ikili.kibicomputers.neoforge.gametest

import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.gametest.framework.GameTestInfo
import net.neoforged.neoforge.gametest.GameTestHolder
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate
import pro.ikili.kibicomputers.core.KiBiComputers

/**
 * [EveryTick]（#1029）の GameTest。毎 tick ちょうど 1 回、抜けも重なりもなく呼ばれ、GameTest の予定の表に積むのは
 * いつも 1 項目だけで、止めたらそれ以上呼ばれず、予定の表と動いているものの一覧から外れることを確かめる。タイムアウトの境
 * （最後の呼び出しは `timeoutTicks - 1`）と、GameTest に回されなくなった（終わらないまま捨てられた）試験を捨てることも確かめる
 */
@GameTestHolder(KiBiComputers.MOD_ID)
@PrefixGameTestTemplate(false)
object EveryTickGameTests {
    private const val CALLS = 20

    /** 止めた後に、呼ばれないことを確かめるまで待つ tick */
    private const val AFTER_STOP = 5

    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = 200)
    fun callsOncePerTickWithOneScheduledEntry(helper: GameTestHelper) {
        val start = helper.tick
        val ticks = ArrayList<Long>()
        var every: EveryTick? = null
        // 止めた後に呼ばれないことを、ここで（表を回す前に）積んだ項目で確かめる。task の中では積まない（#874）
        helper.runAtTickTime(start + CALLS + AFTER_STOP) {
            val expected = (start until start + CALLS).toList()
            helper.assertTrue(ticks == expected, "EveryTick should run once per tick from $start: $ticks")
            // 止めた後に積み直し続けていないこと（呼び出しを抑えるだけでは、項目が表と一覧に残る）。表にあるのはこの確かめの項目だけ
            helper.assertTrue(scheduledCount(helper.testInfo) == 1, "A stopped EveryTick should leave the schedule")
            helper.assertTrue(!every!!.isActive(), "A stopped EveryTick should leave the active list")
            helper.succeed()
        }
        every = EveryTick.start(helper) {
            ticks += helper.tick
            // 確かめの項目と、今走っている自分の項目（走り終わってから表から外れる）だけ。onEachTick なら timeoutTicks 分ある
            val scheduled = scheduledCount(helper.testInfo)
            helper.assertTrue(scheduled <= 2, "EveryTick should keep one entry in the schedule, but it has ${scheduled - 1}")
            if (ticks.size == CALLS) every!!.stop()
        }
        // 1 回目は同じ tick に走る（start は試験の関数の中、表を回す前に呼ぶ）
        helper.assertTrue(ticks.isEmpty(), "EveryTick should not run synchronously")
        helper.assertTrue(scheduledCount(helper.testInfo) == 2, "EveryTick should add one entry")
    }

    /** タイムアウトの境: 最後の呼び出しは `timeoutTicks - 1` の tick で、その後は積まず、表にも一覧にも残らない */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = 20)
    fun lastCallIsOneTickBeforeTimeout(helper: GameTestHelper) {
        val start = helper.tick
        val timeout = helper.testInfo.timeoutTicks.toLong()
        val ticks = ArrayList<Long>()
        var every: EveryTick? = null
        // 確かめは timeout の tick（その tick のタイムアウトの判定は `tickCount > timeoutTicks` なので、まだ失敗にならない）
        helper.runAtTickTime(timeout) {
            val expected = (start until timeout).toList()
            helper.assertTrue(ticks == expected, "EveryTick should run from $start up to ${timeout - 1}: $ticks")
            helper.assertTrue(scheduledCount(helper.testInfo) == 1, "EveryTick should not add an entry at the timeout tick")
            helper.assertTrue(!every!!.isActive(), "EveryTick should leave the active list at the timeout")
            helper.succeed()
        }
        every = EveryTick.start(helper) { ticks += helper.tick }
    }

    /**
     * 終わらないまま捨てられた試験（バニラの `GameTestTicker.clear()` は `testInfos` を消すだけで done にしない）の EveryTick は、
     * ゲームの時間が進んだのに `helper.tick` が進まないので、外す。ここでは、試験が回されなくなった状態を、ゲームの時間を進めて見せる
     */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = 200)
    fun dropsEveryTickWhoseTestIsNoLongerTicked(helper: GameTestHelper) {
        var calls = 0
        var every: EveryTick? = null
        every = EveryTick.start(helper) {
            if (++calls == 3) {
                val server = helper.level.server
                val gameTime = helper.level.gameTime
                // 回されている間: 次の tick に積み直す（表を回している最中だが、自分の項目への上書きだけなので安全）
                helper.assertTrue(every!!.reschedule(server, gameTime), "A ticked EveryTick should be rescheduled")
                // 同じ helper.tick のままゲームの時間だけが進んだ: もう回されていない
                helper.assertTrue(!every!!.reschedule(server, gameTime + 1), "An EveryTick whose test is no longer ticked should be dropped")
                every!!.stop()
                helper.succeed()
            }
        }
    }

    /** `GameTestInfo.runAtTickTimeMap`（private）の項目の数。NeoForge 1.21.1 は実行時も Mojang の名前 */
    private fun scheduledCount(info: GameTestInfo): Int {
        val field = GameTestInfo::class.java.getDeclaredField("runAtTickTimeMap").apply { isAccessible = true }
        return (field.get(info) as Map<*, *>).size
    }
}
