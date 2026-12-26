package pro.ikili.kibicomputers.core.runtime.asyncify

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector
import pro.ikili.kibicomputers.engine.endive.compiler.Cache
import pro.ikili.kibicomputers.engine.endive.compiler.InterpreterFallback
import pro.ikili.kibicomputers.engine.endive.compiler.MachineFactoryCompiler
import pro.ikili.kibicomputers.engine.endive.wasm.Parser
import pro.ikili.kibicomputers.engine.endive.wasm.types.ExternalType

/**
 * 待ち点ごとに退避する集合を分けるかを測る（#338。ADR 0329 の「待ち点ごとに退避する集合を分けるか」の表の元）。ふつうの `:core:test` では
 * 動かさない（`-Pkibi.asyncifyBenchmark=true` のときだけ。lua.wasm を何度も変換し、ランタイムコンパイラで 3 回コンパイルし、同梱の OS の
 * 全モジュールを変換するので重い）。数え口の検査は [AsyncifyPerSiteTest]。
 *
 * lua.wasm と同梱の標準 OS について、分けたときの値の数とコードの見積もりを出す
 */
@EnabledIfSystemProperty(named = "kibi.asyncifyBenchmark", matches = "true")
class AsyncifyPerSiteBenchmarkTest {
    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/$name")) { "$name がリソースにない" }.use { it.readBytes() }

    /**
     * [wasm] をランタイムコンパイラ（Endive の公開の口 [MachineFactoryCompiler]）でコンパイルしたときの、関数の番号ごとの JVM のメソッドの
     * code の大きさ（バイト）。メソッド名は `func_<番号>`。コンパイル結果は、キャッシュの口に渡される jar のクラスファイルから読む
     */
    private fun jvmMethodSizes(wasm: ByteArray): Map<Int, Int> {
        val module = Parser.parse(wasm)
        var jar: ByteArray? = null
        val cache = object : Cache {
            override fun get(key: String): ByteArray? = null

            override fun putIfAbsent(key: String, data: ByteArray) {
                jar = data
            }
        }
        MachineFactoryCompiler.builder(module).withInterpreterFallback(InterpreterFallback.FAIL).withCache(cache).compile()
        val sizes = HashMap<Int, Int>()
        val name = Regex("""func_(\d+)""")
        java.util.zip.ZipInputStream(requireNotNull(jar) { "コンパイル結果がキャッシュの口に渡されなかった（モジュールの digest がない？）" }.inputStream()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (!e.name.endsWith(".class")) continue
                for ((methodName, length) in codeLengths(z.readBytes())) {
                    val m = name.matchEntire(methodName) ?: continue
                    sizes[m.groupValues[1].toInt()] = length
                }
            }
        }
        return sizes
    }

    /** クラスファイルの、メソッドごとの Code 属性の code_length（メソッド名 → バイト） */
    private fun codeLengths(c: ByteArray): Map<String, Int> {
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
        val lengths = HashMap<String, Int>()
        repeat(b.short.toInt() and 0xFFFF) {
            b.short
            val methodName = utf8[b.short.toInt() and 0xFFFF]!!
            b.short
            repeat(b.short.toInt() and 0xFFFF) {
                val name = utf8[b.short.toInt() and 0xFFFF]
                val len = b.int
                val start = b.position()
                if (name == "Code") lengths[methodName] = b.getInt(start + 4)
                b.position(start + len)
            }
        }
        return lengths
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
    fun `lua_wasmの待ち点ごとの値の数を数える`() {
        val perSite = PerSiteLiveness().also { transformForPerSite(resource("lua.wasm"), it) }
        val totals = Totals("lua.wasm").also { t -> perSite.functions.forEach(t::add) }
        println(totals)
        // 元の命令の数が最大の関数（lua.wasm では luaV_execute。名前の節がないので、この条件で選ぶ。JVM のメソッドの大きさの測定も同じ関数）
        val big = perSite.functions.maxBy { it.instructions }
        println(
            "#338 待ち点ごと lua.wasm の命令数が最大の関数（命令 ${big.instructions}）: " +
                Totals("").also { it.add(big) }.toString().substringAfter("待ち点 "),
        )
        big.sites?.let { s ->
            println("#338 待ち点ごと 命令数が最大の関数: 和 ${big.saved}、待ち点ごとの最小 ${s.minOrNull()}・中央 ${s.sorted()[s.size / 2]}・最大 ${s.maxOrNull()}")
        }
    }

    /**
     * 命令数が最大の関数（lua.wasm では `luaV_execute`）の、生成した JVM のメソッドの大きさ。すべてを退避する形と比べて、退避する値 1 つあたりの
     * 大きさ（積むコードと取り出すコードの両方）を出し、待ち点ごとに分けたときの増え方を見積もる（JVM のメソッドの上限 65,535 バイト。ADR 0329 の「#341 での変更」）。
     * 関数は、数え口が持つ変換後の番号で選ぶ（クラス全体の最大のメソッドは、その関数とは限らないので取らない）
     */
    @Test
    fun `命令数が最大の関数のJVMのメソッドの大きさから、分けたときの増え方を見積もる`() {
        val lua = resource("lua.wasm")
        val metered = FuelInjector.inject(lua).bytes
        val nowCounter = PerSiteLiveness()
        val nowBytes = transformForPerSite(lua, nowCounter).bytes
        val allCounter = PerSiteLiveness()
        val allBytes = transformForPerSite(lua, allCounter, AsyncifyDebug.SAVE_ALL).bytes
        val now = nowCounter.functions.maxBy { it.instructions }
        val all = allCounter.functions.maxBy { it.instructions }
        assertEquals(now.instructions, all.instructions, "同じ関数を選べていない")
        assertEquals(now.index, all.index, "同じ関数を選べていない")
        // 挿入だけのモジュールでの番号は、変換が足した import の数だけ前
        fun functionImports(bytes: ByteArray) = Parser.parse(bytes).importSection().count(ExternalType.FUNCTION)
        val meteredIndex = now.index - (functionImports(nowBytes) - functionImports(metered))
        fun size(bytes: ByteArray, index: Int) = requireNotNull(jvmMethodSizes(bytes)[index]) { "JVM のメソッド func_$index がない" }
        val jvmMetered = size(metered, meteredIndex)
        val jvmNow = size(nowBytes, now.index)
        val jvmAll = size(allBytes, all.index)
        assertTrue(jvmNow <= 65_535, "JVM のメソッドの上限（code_length 65,535）を超えた")
        val perValue = (jvmAll - jvmNow).toDouble() / (all.saved - now.saved)
        val split = jvmNow + perValue * (now.distinctValues - now.saved)
        println(
            "#338 待ち点ごと JVM（命令数が最大の関数）: 挿入だけ $jvmMetered、今（退避 ${now.saved}）$jvmNow、すべて退避（${all.saved}）$jvmAll バイト。" +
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
                    transformForPerSite(bytes, perSite)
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
