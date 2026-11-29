package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import run.endive.compiler.InterpreterFallback
import run.endive.compiler.internal.Compiler
import run.endive.wasm.Parser

/**
 * 待ち点ごとに退避する集合を分けるかを測る数え口（[PerSiteLiveness]。#338。ADR 0329 の「待ち点ごとに退避する集合を分けるか」）。
 *
 * 数え口を渡しても変換の出力が変わらないこと、待ち点ごとに要るローカルが今の関数ごとの和を超えないことを確かめ、
 * lua.wasm と同梱の標準 OS について、分けたときの値の数とコードの見積もりを出す（ADR の表の元）
 */
class AsyncifyPerSiteTest {
    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/$name")) { "$name がリソースにない" }.use { it.readBytes() }

    /** 本番と同じ形（段1。燃料の確かめを畳む）で変換する */
    private fun transform(wasm: ByteArray, perSite: PerSiteLiveness?, debug: AsyncifyDebug = AsyncifyDebug.NONE): Asyncify.Result {
        val metered = FuelInjector.inject(wasm)
        return Asyncify.transform(
            metered.bytes, WasiP1.WAIT_IMPORTS, Instrumentation.YIELD_IMPORT, metered::originalFunc, debug = debug, fuelSites = metered.sites, perSite = perSite,
        )
    }

    /** [wasm] をランタイムコンパイラ（Endive）でコンパイルしたときの、いちばん大きい JVM のメソッドの code の大きさ（バイト） */
    private fun maxJvmMethod(wasm: ByteArray): Int {
        val result = Compiler.builder(Parser.parse(wasm)).withInterpreterFallback(InterpreterFallback.FAIL).build().compile()
        return result.classBytes().values.maxOf(::maxCodeLength)
    }

    /** クラスファイルの、メソッドの Code 属性の code_length の最大 */
    private fun maxCodeLength(c: ByteArray): Int {
        val b = java.nio.ByteBuffer.wrap(c)
        b.position(8)
        val cpCount = b.short.toInt() and 0xFFFF
        val utf8 = arrayOfNulls<String>(cpCount)
        var i = 1
        while (i < cpCount) {
            when (val tag = b.get().toInt()) {
                1 -> {
                    val len = b.short.toInt() and 0xFFFF
                    val bytes = ByteArray(len).also { b.get(it) }
                    utf8[i] = String(bytes, Charsets.UTF_8)
                }
                3, 4, 9, 10, 11, 12, 17, 18 -> b.position(b.position() + 4)
                5, 6 -> {
                    b.position(b.position() + 8)
                    i++
                }
                7, 8, 16, 19, 20 -> b.position(b.position() + 2)
                15 -> b.position(b.position() + 3)
                else -> error("知らない定数の tag $tag")
            }
            i++
        }
        b.position(b.position() + 6)
        val interfaces = b.short.toInt() and 0xFFFF
        b.position(b.position() + 2 * interfaces)
        fun skipAttributes() = repeat(b.short.toInt() and 0xFFFF) {
            b.short
            val len = b.int
            b.position(b.position() + len)
        }
        repeat(b.short.toInt() and 0xFFFF) {
            b.position(b.position() + 6)
            skipAttributes()
        }
        var max = 0
        repeat(b.short.toInt() and 0xFFFF) {
            b.position(b.position() + 6)
            repeat(b.short.toInt() and 0xFFFF) {
                val name = utf8[b.short.toInt() and 0xFFFF]
                val len = b.int
                val start = b.position()
                if (name == "Code") max = maxOf(max, b.getInt(start + 4))
                b.position(start + len)
            }
        }
        return max
    }

    private class Totals(val label: String) {
        var functions = 0
        var fallback = 0
        var sites = 0L
        var yieldSites = 0L

        /** 今の形で、待ち点ごとに積む値の数の和（関数ごとの和 × 待ち点の数） */
        var unionValues = 0L

        /** 分けたときの、待ち点ごとに積む値の数の和 */
        var perSiteValues = 0L
        var yieldUnionValues = 0L
        var yieldPerSiteValues = 0L

        /** 積むコード・取り出すコードの値の数（今: 関数ごとの和の大きさ。分けると: 異なる集合ごとの大きさの和） */
        var unionCode = 0L
        var perSiteCode = 0L
        var distinctSets = 0L

        fun add(f: PerSiteLiveness.Function) {
            functions++
            val s = f.sites
            if (s == null) {
                fallback++
                return
            }
            sites += s.size
            unionValues += s.size.toLong() * f.saved
            perSiteValues += s.sum()
            for (j in s.indices) {
                if (!f.yieldSite[j]) continue
                yieldSites++
                yieldUnionValues += f.saved
                yieldPerSiteValues += s[j]
            }
            unionCode += f.saved
            perSiteCode += f.distinctValues
            distinctSets += f.distinctSets
        }

        private fun avg(v: Long, n: Long) = if (n == 0L) "-" else "%.1f".format(v.toDouble() / n)

        private fun pct(after: Long, before: Long) = if (before == 0L) "-" else "%+.0f%%".format((after - before) * 100.0 / before)

        override fun toString(): String =
            "#338 待ち点ごと $label: 関数 $functions（すべて退避 $fallback）、待ち点 $sites（燃料切れ $yieldSites）、" +
                "待ち点あたりの値 ${avg(unionValues, sites)} → ${avg(perSiteValues, sites)}（${pct(perSiteValues, unionValues)}）、" +
                "燃料切れの待ち点あたり ${avg(yieldUnionValues, yieldSites)} → ${avg(yieldPerSiteValues, yieldSites)}（${pct(yieldPerSiteValues, yieldUnionValues)}）、" +
                "異なる集合 $distinctSets、積む・取り出すコードの値 $unionCode → $perSiteCode（${pct(perSiteCode, unionCode)}）"
    }

    @Test
    fun `数え口を渡しても出力は変わらず、待ち点ごとの集合は関数ごとの和を超えない`() {
        val lua = resource("lua.wasm")
        val perSite = PerSiteLiveness()
        val counted = transform(lua, perSite)
        val plain = transform(lua, null)
        assertArrayEquals(plain.bytes, counted.bytes)
        assertEquals(plain.instrumented, perSite.functions.size)
        assertEquals(plain.sites, perSite.functions.sumOf { it.yieldSite.size })
        assertEquals(plain.yieldSites, perSite.functions.sumOf { f -> f.yieldSite.count { it } })
        assertEquals(plain.savedLocals, perSite.functions.sumOf { it.saved })
        for (f in perSite.functions) {
            val s = requireNotNull(f.sites) { "解析が大きすぎて、すべてを退避した関数がある" }
            assertTrue(s.all { it <= f.saved }, "待ち点ごとの集合が、関数ごとの和を超えた")
            assertTrue(f.distinctSets in (if (s.isEmpty()) 0 else 1)..s.size)
            assertTrue(f.distinctValues >= (s.maxOrNull() ?: 0))
        }
        val totals = Totals("lua.wasm").also { t -> perSite.functions.forEach(t::add) }
        println(totals)
        val big = perSite.functions.maxBy { it.instructions }
        println(
            "#338 待ち点ごと lua.wasm のいちばん大きい関数（luaV_execute。命令 ${big.instructions}）: " +
                Totals("").also { it.add(big) }.toString().substringAfter("待ち点 "),
        )
        big.sites?.let { s ->
            println("#338 待ち点ごと luaV_execute: 和 ${big.saved}、待ち点ごとの最小 ${s.minOrNull()}・中央 ${s.sorted()[s.size / 2]}・最大 ${s.maxOrNull()}")
        }
    }

    /**
     * いちばん大きい関数（`luaV_execute`）の、生成した JVM のメソッドの大きさ。すべてを退避する形と比べて、退避する値 1 つあたりの
     * 大きさ（積むコードと取り出すコードの両方）を出し、待ち点ごとに分けたときの増え方を見積もる（JVM のメソッドの上限 65,535 バイト。ADR 0329 の「#341 での変更」）
     */
    @Test
    fun `luaV_executeのJVMのメソッドの大きさから、分けたときの増え方を見積もる`() {
        val lua = resource("lua.wasm")
        val metered = FuelInjector.inject(lua).bytes
        val now = PerSiteLiveness().also { transform(lua, it) }.functions.maxBy { it.instructions }
        val all = PerSiteLiveness().also { transform(lua, it, AsyncifyDebug.SAVE_ALL) }.functions.maxBy { it.instructions }
        val jvmMetered = maxJvmMethod(metered)
        val jvmNow = maxJvmMethod(transform(lua, null).bytes)
        val jvmAll = maxJvmMethod(transform(lua, null, AsyncifyDebug.SAVE_ALL).bytes)
        assertTrue(jvmNow < 65_535)
        val perValue = (jvmAll - jvmNow).toDouble() / (all.saved - now.saved)
        val split = jvmNow + perValue * (now.distinctValues - now.saved)
        println(
            "#338 待ち点ごと JVM: 挿入だけ $jvmMetered、今（退避 ${now.saved}）$jvmNow、すべて退避（${all.saved}）$jvmAll バイト。" +
                "値 1 つあたり %.1f バイト。分けたとき（値 ${now.distinctValues}、集合 ${now.distinctSets}）の見積もり %.0f バイト（上限の %.0f%%。br_table の分を除く）"
                    .format(perValue, split, split * 100 / 65_535),
        )
    }

    @Test
    fun `同梱の標準OSで、待ち点ごとに分けたときの値の数を数える`() {
        val zip = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/images/os.zip")) { "os.zip がリソースにない" }
        val totals = Totals("標準 OS")
        var modules = 0
        java.util.zip.ZipInputStream(zip).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val bytes = z.readBytes()
                if (e.isDirectory || bytes.size < 4 || bytes[0] != 0.toByte() || bytes[1] != 'a'.code.toByte()) continue
                val perSite = PerSiteLiveness()
                try {
                    transform(bytes, perSite)
                } catch (_: AsyncifyUnsupported) {
                    continue
                }
                modules++
                perSite.functions.forEach(totals::add)
            }
        }
        assertTrue(modules > 0)
        println("$totals（$modules モジュール）")
    }
}
