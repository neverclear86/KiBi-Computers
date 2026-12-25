package pro.ikili.kibicomputers.neoforge.gametest

import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.neoforged.neoforge.gametest.GameTestHolder
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate
import pro.ikili.kibicomputers.core.KiBiComputers

/** [GameTestTickFloor]（#1376）が取り付けられていて、予算の半分を過ぎた試験の tick が壁時計で下限を持つこと */
@GameTestHolder(KiBiComputers.MOD_ID)
@PrefixGameTestTemplate(false)
object GameTestTickFloorGameTests {
    private const val TIMEOUT = 40

    /** 下限を確かめる tick の数 */
    private const val MEASURED = 10

    /** ほかの試験の tick を遅くしないように、専用のバッチにする */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = TIMEOUT, batch = "kibicomputers_tick_floor")
    fun ticksHaveAWallClockFloorAfterHalfOfTheBudget(helper: GameTestHelper) {
        var start = 0L
        helper.startSequence()
            .thenExecuteAfter(TIMEOUT / 2 + 2) { start = System.nanoTime() }
            .thenExecuteAfter(MEASURED) {
                val millis = (System.nanoTime() - start) / 1_000_000
                // sleep は早く返ることがあるので、下限の半分で見る（下限がないと、空の tick は 1 ms もかからない）
                val expected = MEASURED * GameTestTickFloor.STEP_MILLIS / 2
                helper.assertTrue(millis >= expected, "$MEASURED ticks past half of the budget should take $expected ms or more but took $millis ms")
            }
            .thenSucceed()
    }
}
