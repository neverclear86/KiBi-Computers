package pro.ikili.kibicomputers.neoforge.dev

import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTestAssertException
import net.minecraft.gametest.framework.GameTestHelper
import pro.ikili.kibicomputers.core.input.Key
import pro.ikili.kibicomputers.core.input.KeyboardEvent
import pro.ikili.kibicomputers.core.input.KeyboardEventCodec
import pro.ikili.kibicomputers.neoforge.computer.CaseBlockEntity
import pro.ikili.kibicomputers.neoforge.gametest.LoadGameTests
import pro.ikili.kibicomputers.neoforge.gametest.LoadRun
import pro.ikili.kibicomputers.neoforge.gametest.WallClockWait
import pro.ikili.kibicomputers.neoforge.input.KeyboardBlockEntity
import java.util.UUID

// dev ソースセットの GameTest が共通で使うもの。台は [LoadGameTests.Layout] の置き方（ケースの上に画面、南にキーボード）で置く

/** 待ちの上限（壁時計）。GameTest のサーバーは tick の間で待たないので、tick の数では打ち切らない（[WallClockWait]） */
private const val WAIT_LIMIT_MILLIS = 300_000L
private const val WAIT_STEP_MILLIS = 10L

/** [WAIT_LIMIT_MILLIS] / [WAIT_STEP_MILLIS] より十分大きくして、壁時計の上限が先に来るようにする */
internal const val PACED_TIMEOUT_TICKS = 100_000

/** [paced] の待ちを始める */
internal fun pacedWait() = WallClockWait(WAIT_LIMIT_MILLIS, WAIT_STEP_MILLIS)

internal fun caseAt(helper: GameTestHelper, pos: BlockPos): CaseBlockEntity {
    val case = helper.level.getBlockEntity(pos) as? CaseBlockEntity
    helper.assertTrue(case != null, "there should be a case at $pos")
    return case!!
}

/** [casePos] の台のキーボードから 1 行打つ */
internal fun typeLine(helper: GameTestHelper, casePos: BlockPos, line: String) {
    val keyboard = helper.level.getBlockEntity(casePos.south()) as KeyboardBlockEntity
    val events = listOf(KeyboardEvent.Text(line), KeyboardEvent.KeyDown(Key.ENTER, 0, false))
    for (packet in KeyboardEventCodec.encode(events)) {
        helper.assertTrue(keyboard.receive(UUID(0, 1), packet) == 2, "keyboard should accept the input")
    }
}

/** [casePos] の台の画面の各行（画面がつながっていなければ空） */
internal fun screenLines(helper: GameTestHelper, casePos: BlockPos): List<String> =
    caseAt(helper, casePos).wiring.connectedScreen?.let { LoadRun.lines(it.text) }.orEmpty()

/** [casePos] の台の画面に [expected] の行が出ている */
internal fun assertLine(helper: GameTestHelper, casePos: BlockPos, expected: String) {
    val lines = screenLines(helper, casePos)
    helper.assertTrue(expected in lines, "the screen should show \"$expected\": $lines")
}

/**
 * [check] が落ちた tick は少し眠り、待ちを壁時計で数える。上限を過ぎたらテストを落とす。
 * `thenWaitUntil` は検査の例外を飲み込んで次の tick も回すので、投げるだけでは落ちない。
 * 落としたあとも例外は投げて、後ろの段に進ませない
 */
internal inline fun paced(helper: GameTestHelper, wait: WallClockWait, check: () -> Unit) {
    try {
        check()
    } catch (e: GameTestAssertException) {
        if (!wait.pace()) helper.testInfo.fail(GameTestAssertException("waited $wait: ${e.message}"))
        throw e
    }
}
