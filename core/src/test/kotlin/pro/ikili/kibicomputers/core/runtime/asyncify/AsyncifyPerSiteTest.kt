package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1

/** 本番と同じ形（段1。燃料の確かめを畳む）で変換する。[perSite] を渡すと、待ち点ごとの数え口が入る（[PerSiteLiveness]） */
internal fun transformForPerSite(wasm: ByteArray, perSite: PerSiteLiveness?, debug: AsyncifyDebug = AsyncifyDebug.NONE): Asyncify.Result {
    val metered = FuelInjector.inject(wasm)
    return Asyncify.transform(
        metered.bytes, WasiP1.WAIT_IMPORTS, Instrumentation.YIELD_IMPORT, metered::originalFunc, debug = debug, fuelSites = metered.sites, perSite = perSite,
    )
}

/**
 * 待ち点ごとに退避する集合を分けるかを測る数え口（[PerSiteLiveness]。#338。ADR 0329 の「待ち点ごとに退避する集合を分けるか」）の検査。
 *
 * 数え口を渡しても変換の出力が変わらないこと、待ち点ごとに要るローカルが今の関数ごとの和を超えないこと、記録した待ち点と生存解析の待ち点が
 * 同じ命令の集合であること（食い違いは数え口が断る）を確かめる。値を出す重い測定は [AsyncifyPerSiteBenchmarkTest]
 * （`-Pkibi.asyncifyBenchmark=true` のときだけ）
 */
class AsyncifyPerSiteTest {
    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/$name")) { "$name がリソースにない" }.use { it.readBytes() }

    @Test
    fun `数え口を渡しても出力は変わらず、待ち点ごとの集合は関数ごとの和を超えない`() {
        val lua = resource("lua.wasm")
        val perSite = PerSiteLiveness()
        val counted = transformForPerSite(lua, perSite)
        val plain = transformForPerSite(lua, null)
        assertArrayEquals(plain.bytes, counted.bytes)
        assertEquals(plain.instrumented, perSite.functions.size)
        assertEquals(plain.sites, perSite.functions.sumOf { it.yieldSite.size })
        assertEquals(plain.yieldSites, perSite.functions.sumOf { f -> f.yieldSite.count { it } })
        assertEquals(plain.savedLocals, perSite.functions.sumOf { it.saved })
        for (f in perSite.functions) {
            val s = requireNotNull(f.sites) { "解析が大きすぎて、すべてを退避した関数がある" }
            assertEquals(f.yieldSite.size, s.size)
            assertTrue(s.all { it <= f.saved }, "待ち点ごとの集合が、関数ごとの和を超えた")
            assertTrue(f.distinctSets in (if (s.isEmpty()) 0 else 1)..s.size)
            assertTrue(f.distinctValues >= (s.maxOrNull() ?: 0))
        }
    }
}
