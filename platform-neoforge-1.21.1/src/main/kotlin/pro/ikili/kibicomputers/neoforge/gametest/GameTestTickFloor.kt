package pro.ikili.kibicomputers.neoforge.gametest

import net.minecraft.gametest.framework.GameTestInfo
import net.minecraft.gametest.framework.GameTestServer
import net.minecraft.gametest.framework.GameTestTicker
import net.neoforged.neoforge.common.NeoForge
import net.neoforged.neoforge.event.tick.ServerTickEvent

/**
 * GameTest の `timeoutTicks` に、壁時計の下限を付ける（#1376。`docs/design/verification.md` の形 A）。
 *
 * GameTest のサーバーは tick の間で待たないので、`timeoutTicks` は壁時計では数秒で尽きうる。起動用のスレッド・書き込みのスレッド・
 * チャンクの I/O は tick の数に比例して進まないので、重いマシンでは正しく動いていても待ちが尽きる（#934・#1374）。
 * そこで、動いている試験のどれかが `timeoutTicks` の半分を使ったら、その間の tick を 1 回 [STEP_MILLIS] ms 以上にする。
 * どの待ちも、壁時計で少なくとも「`timeoutTicks` の半分 × [STEP_MILLIS] ms」の猶予を持つ。半分を使う前に終わる試験は何も変わらない。
 *
 * GameTest のサーバーでだけ働く。負荷試験（`runLoadTestServer`）は tick の時間を測るので働かせない
 */
internal object GameTestTickFloor {
    /** 予算の半分を過ぎた試験があるときの、1 tick の下限（ミリ秒） */
    const val STEP_MILLIS = 20L

    /** `GameTestTicker.testInfos` と `GameTestInfo.getTick`（どちらも見えない。NeoForge 1.21.1 は実行時も Mojang の名前） */
    private val testInfos by lazy { GameTestTicker::class.java.getDeclaredField("testInfos").apply { isAccessible = true } }
    private val getTick by lazy { GameTestInfo::class.java.getDeclaredMethod("getTick").apply { isAccessible = true } }

    fun register() {
        if (System.getProperty("kibicomputers.loadTest.counts") != null) return
        NeoForge.EVENT_BUS.addListener<ServerTickEvent.Post> {
            if (it.server is GameTestServer && anyTestPastHalf()) Thread.sleep(STEP_MILLIS)
        }
    }

    private fun anyTestPastHalf(): Boolean = (testInfos.get(GameTestTicker.SINGLETON) as Collection<*>).any { isPastHalf(it as GameTestInfo) }

    private fun isPastHalf(test: GameTestInfo): Boolean = !test.isDone && (getTick.invoke(test) as Long) > test.timeoutTicks / 2
}
