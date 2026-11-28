package pro.ikili.kibicomputers.neoforge.gametest

import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.gametest.framework.GameTestInfo
import net.neoforged.neoforge.gametest.GameTestHolder
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate
import pro.ikili.kibicomputers.core.KiBiComputers

/**
 * [EveryTick]（#1029）の GameTest。毎 tick ちょうど 1 回、抜けも重なりもなく呼ばれ、GameTest の予定の表に積むのは
 * いつも 1 項目だけで、止めたらそれ以上呼ばれないことを確かめる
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

    /** `GameTestInfo.runAtTickTimeMap`（private）の項目の数。NeoForge 1.21.1 は実行時も Mojang の名前 */
    private fun scheduledCount(info: GameTestInfo): Int {
        val field = GameTestInfo::class.java.getDeclaredField("runAtTickTimeMap").apply { isAccessible = true }
        return (field.get(info) as Map<*, *>).size
    }
}
