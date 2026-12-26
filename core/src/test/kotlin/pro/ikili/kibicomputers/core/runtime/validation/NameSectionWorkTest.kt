package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.component.ComponentLimits
import pro.ikili.kibicomputers.core.runtime.component.ComponentLoader
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import pro.ikili.kibicomputers.engine.endive.wasm.types.NameCustomSection
import java.util.zip.ZipInputStream
import kotlin.random.Random

/**
 * 名前のセクションの名前を並びに入れるときの写しの上限（#1128。[NameSectionWork]、[ModuleLimits.maxNameSectionWork]）。
 *
 * 数え方が Endive の `NameCustomSection` の実際の写しの上界になること（Endive の並びを写した模型と、ばらばらの番号の並べ方で比べる）、
 * 番号が降順の大きな名前のセクションを Endive の parse に入る前に既定の上限で断ること（時間の上限の時計を呼んだ回数で確かめる）、
 * 燃料なし・燃料あり・コンポーネントの経路で断ること、lua.wasm と標準 OS のコマンドが今までどおり通ることを確かめる。時間は assert しない
 */
class NameSectionWorkTest {
    private val runtime = EndiveRuntime()

    /** 部分セクション（id と中身）を並べた名前のセクションの中身 */
    private fun content(vararg subsections: Pair<Int, WasmBin>): WasmBin {
        val c = WasmBin()
        for ((id, body) in subsections) c.section(id, body)
        return c
    }

    /** 名前のセクションだけのモジュール */
    private fun nameModule(vararg subsections: Pair<Int, WasmBin>): ByteArray =
        WasmBin.module(0 to WasmBin().u(4).bytes("name".toByteArray()).bin(content(*subsections)))

    /** 1 段の部分セクションの中身（番号の並び。名前はどれも長さ 0） */
    private fun oneLevel(indices: List<Long>): WasmBin {
        val b = WasmBin().u(indices.size.toLong())
        for (i in indices) b.u(i).u(0)
        return b
    }

    /** 2 段の部分セクションの中身（組の番号と、その中の番号の並び） */
    private fun twoLevel(groups: List<Pair<Long, List<Long>>>): WasmBin {
        val b = WasmBin().u(groups.size.toLong())
        for ((g, names) in groups) {
            b.u(g).u(names.size.toLong())
            for (i in names) b.u(i).u(0)
        }
        return b
    }

    private fun descending(n: Int): List<Long> = (n - 1 downTo 0).map { it.toLong() }

    private fun assertNameWork(e: WasmLoadException, vararg parts: String) {
        val message = e.message!!
        assertTrue(message.startsWith("WASM の構造が上限を超える、または壊れている: 名前のセクション（name）の名前の番号が昇順に並んでいない"), message)
        for (part in parts) assertTrue(message.contains(part), message)
    }

    @Test
    fun `昇順・同じ番号の繰り返し・最大と同じ番号は写さないので0と数える`() {
        assertEquals(0L, NameSectionWork.estimate(nameModule(1 to oneLevel((0L until 1000L).toList()))))
        assertEquals(0L, NameSectionWork.estimate(nameModule(1 to oneLevel(listOf(0, 5, 5, 5, 9, 9)))))
        // 局所変数の名前: 組が昇順で、組の中も昇順
        assertEquals(0L, NameSectionWork.estimate(nameModule(2 to twoLevel(listOf(0L to listOf(0L, 1L), 3L to listOf(0L, 2L), 4L to listOf(7L))))))
        // 名前のセクションでないカスタムセクション・名前のないモジュール
        assertEquals(0L, NameSectionWork.estimate(WasmBin.module(0 to WasmBin().u(4).bytes("nam_".toByteArray()).bin(content(1 to oneLevel(descending(100)))))))
        assertEquals(0L, NameSectionWork.estimate(WasmBin.module()))
    }

    @Test
    fun `降順はn(n-1)÷2、大きい番号の昇順の後に小さい番号の昇順は(n÷2)の2乗以上と数える`() {
        val n = 1000
        assertEquals(n.toLong() * (n - 1) / 2, NameSectionWork.estimate(nameModule(1 to oneLevel(descending(n)))))
        // 直前より小さくなるのは 1 回だけだが、後半の 1 つごとに前半の全部を写す
        val half = n / 2
        val highThenLow = (half until n).map { it.toLong() } + (0 until half).map { it.toLong() }
        assertTrue(NameSectionWork.estimate(nameModule(1 to oneLevel(highThenLow))) >= half.toLong() * half)
        // どの 1 段の部分セクションも同じに数える
        for (id in intArrayOf(5, 6, 7, 8, 9, 11)) {
            assertEquals(n.toLong() * (n - 1) / 2, NameSectionWork.estimate(nameModule(id to oneLevel(descending(n)))), "id $id")
        }
        // 知らない部分セクションは Endive も読まない
        assertEquals(0L, NameSectionWork.estimate(nameModule(4 to oneLevel(descending(n)), 10 to oneLevel(descending(n)))))
    }

    @Test
    fun `番号はEndiveと同じ符号付きのintで比べる`() {
        // 0x7FFFFFFF の後の 0x80000000 は int で負になり、前に入る（写す）
        assertEquals(1L, NameSectionWork.estimate(nameModule(1 to oneLevel(listOf(0x7FFF_FFFFL, 0x8000_0000L)))))
        assertEquals(0L, NameSectionWork.estimate(nameModule(1 to oneLevel(listOf(0x8000_0000L, 0xFFFF_FFFFL, 0L, 0x7FFF_FFFFL)))))
    }

    @Test
    fun `同じidの部分セクションの繰り返しは同じ並びに足し、名前のセクションごとに並びを作り直す`() {
        // 2 つ目の部分セクションが 1 つ目より小さい番号を入れる
        val a = (500L until 1000L).toList()
        val b = (0L until 500L).toList()
        assertTrue(NameSectionWork.estimate(nameModule(1 to oneLevel(a), 1 to oneLevel(b))) >= 500L * 500)
        // 別の種類の並びは別に数える
        assertEquals(0L, NameSectionWork.estimate(nameModule(1 to oneLevel(a), 7 to oneLevel(b))))
        // 名前のセクションが 2 つなら、Endive はそれぞれを別に parse する
        val two = WasmBin.module(
            0 to WasmBin().u(4).bytes("name".toByteArray()).bin(content(1 to oneLevel(a))),
            0 to WasmBin().u(4).bytes("name".toByteArray()).bin(content(1 to oneLevel(b))),
        )
        assertEquals(0L, NameSectionWork.estimate(two))
    }

    @Test
    fun `2段の組は、昇順の組・同じ組の続き・前の組へ戻る形を数える`() {
        // 組が昇順で、組の中が降順: 組ごとに n(n-1)/2
        val inner = descending(100)
        assertEquals(3L * 100 * 99 / 2, NameSectionWork.estimate(nameModule(2 to twoLevel(listOf(0L to inner, 1L to inner, 2L to inner)))))
        // 同じ組の続き（組の番号が最大と同じ）は、前の状態を引き継ぐ（後ろの組の 0 は前の 5 より小さいので、入れた数 1 を写す）
        assertEquals(1L, NameSectionWork.estimate(nameModule(3 to twoLevel(listOf(0L to listOf(5L), 0L to listOf(0L))))))
        // 前の組へ戻る: 組の並びへの挿入（組の数）と、名前 1 つごとにこの種類で入れた名前の数
        val back = NameSectionWork.estimate(nameModule(2 to twoLevel(listOf(5L to listOf(0L, 1L), 6L to listOf(0L), 1L to listOf(0L, 1L)))))
        assertEquals(2L + 3 + 4, back)
        // 名前のない組は作らない（数えない）
        assertEquals(0L, NameSectionWork.estimate(nameModule(2 to twoLevel(listOf(5L to emptyList(), 1L to emptyList(), 0L to listOf(0L))))))
        // 組を降順に並べると、組の並びの写しで 2 乗になる
        val groups = (999L downTo 0L).map { it to listOf(0L) }
        assertTrue(NameSectionWork.estimate(nameModule(2 to twoLevel(groups))) >= 1000L * 999 / 2)
    }

    /** Endive の `NameCustomSection` の並び（番号で並べた `ArrayList` への二分探索の挿入）を写した模型。写した参照の数を返す */
    private class EndiveModel {
        var copies = 0L
        val oneLevel = HashMap<Int, MutableList<Int>>()
        val twoLevel = HashMap<Int, MutableList<Pair<Int, MutableList<Int>>>>()

        fun store(list: MutableList<Int>, idx: Int) {
            val i = list.binarySearch(idx)
            if (i >= 0) return
            val at = -i - 1
            copies += list.size - at
            list.add(at, idx)
        }

        fun storeTwo(listList: MutableList<Pair<Int, MutableList<Int>>>, group: Int, idx: Int) {
            var fi = listList.binarySearch { it.first.compareTo(group) }
            if (fi < 0) {
                fi = -fi - 1
                copies += listList.size - fi
                listList.add(fi, group to ArrayList())
            }
            store(listList[fi].second, idx)
        }
    }

    @Test
    fun `ばらばらの番号の並べ方で、見積もりはEndiveの写しの数以上になり、Endiveのparseも通る`() {
        val random = Random(1128)
        repeat(300) { round ->
            val model = EndiveModel()
            val subsections = ArrayList<Pair<Int, WasmBin>>()
            // 番号の幅を狭くして、同じ番号・同じ組がよく出るようにする
            val range = 1 + random.nextInt(50)
            fun idx(): Long = if (random.nextInt(20) == 0) 0x7FFF_FFF0L + random.nextLong(32) else random.nextLong(range.toLong())
            repeat(1 + random.nextInt(4)) {
                val id = intArrayOf(1, 2, 3, 7)[random.nextInt(4)]
                if (id == 2 || id == 3) {
                    val listList = model.twoLevel.getOrPut(id) { ArrayList() }
                    val groups = List(random.nextInt(6)) { idx() to List(random.nextInt(6)) { idx() } }
                    for ((g, names) in groups) for (i in names) model.storeTwo(listList, g.toInt(), i.toInt())
                    subsections += id to twoLevel(groups)
                } else {
                    val list = model.oneLevel.getOrPut(id) { ArrayList() }
                    val indices = List(random.nextInt(30)) { idx() }
                    for (i in indices) model.store(list, i.toInt())
                    subsections += id to oneLevel(indices)
                }
            }
            val bytes = content(*subsections.toTypedArray()).toByteArray()
            val estimate = NameSectionWork.estimate(nameModule(*subsections.toTypedArray()))
            assertTrue(estimate >= model.copies, "回 $round: 見積もり $estimate、Endive の写し ${model.copies}")
            // 模型が Endive と同じ並びを作る（関数の名前の数が同じ）
            assertEquals(model.oneLevel[1]?.size ?: 0, NameCustomSection.parse(bytes).functionNameCount(), "回 $round")
        }
    }

    @Test
    fun `上限ちょうどで通り、1小さい上限で断り、上限を超えたところで数えるのをやめる`() {
        val wasm = nameModule(1 to oneLevel(descending(100)))
        val estimate = NameSectionWork.estimate(wasm)
        assertEquals(4950L, estimate)
        assertDoesNotThrow { ModulePrescan.check(wasm, ModuleLimits(maxNameSectionWork = estimate), null) }
        assertNameWork(assertThrows { ModulePrescan.check(wasm, ModuleLimits(maxNameSectionWork = estimate - 1), null) }, "上限 ${estimate - 1}")
        assertEquals(1001L, NameSectionWork.estimate(wasm, 1000))
    }

    /** 名前のセクションの中身を、Endive の `NameCustomSection.parse` に渡す（止まれば例外） */
    private fun endiveParse(content: WasmBin): NameCustomSection = NameCustomSection.parse(content.toByteArray())

    private fun assertEndiveStops(content: WasmBin, message: String) {
        assertThrows<RuntimeException>(message) { endiveParse(content) }
    }

    /** 名前のセクションの中身（部分セクションに分けていないバイト列）だけのモジュール */
    private fun rawNameModule(content: WasmBin): ByteArray = WasmBin.module(0 to WasmBin().u(4).bytes("name".toByteArray()).bin(content))

    /** u32 で、int の -[k] になる値 */
    private fun negative(k: Int): Long = 0x1_0000_0000L - k

    /** id と大きさだけの（中身のない）部分セクション。[size] は u32 の値 */
    private fun rawSub(id: Int, size: Long): WasmBin = WasmBin().b(id).u(size)

    @Test
    fun `Endiveが止まるところで数えるのをやめ、止まることをEndiveで確かめる`() {
        val n = 100
        val tail = 1 to oneLevel(descending(n))
        val all = n.toLong() * (n - 1) / 2
        // 2 つ目のモジュールの名前（duplicate module name）の後は読まない
        assertEndiveStops(content(0 to WasmBin().u(0), 0 to WasmBin().u(0), tail), "2 つ目のモジュールの名前")
        assertEquals(0L, NameSectionWork.estimate(nameModule(0 to WasmBin().u(0), 0 to WasmBin().u(0), tail)))
        assertEquals(all, NameSectionWork.estimate(nameModule(0 to WasmBin().u(0), tail)))
        // 名前の大きさが負なら止まる（そこまでの分だけ）
        val negativeName = WasmBin().u(3).u(2).u(0).u(1).u(0).u(0).u(0xFFFF_FFFFL)
        assertEndiveStops(content(1 to negativeName, tail), "名前の大きさが負")
        assertEquals(1L, NameSectionWork.estimate(nameModule(1 to negativeName, tail)))
        // 部分セクションの大きさが残りを超えれば止まる
        val broken = content(tail).b(1).u(1000)
        assertEndiveStops(broken, "大きさが残りを超える")
        assertEquals(all, NameSectionWork.estimate(rawNameModule(broken)))
    }

    @Test
    fun `部分セクションの大きさが負で、中身を読むidか、戻り先が頭より前なら、Endiveも止まるので、そこで数えるのをやめて断らない`() {
        val n = 100
        val tail = 1 to oneLevel(descending(n))
        val all = n.toLong() * (n - 1) / 2
        // 中身を読む id（空の slice を読んで止まる）。戻り先は頭より後ろ
        for (id in intArrayOf(0, 1, 2, 3, 5, 6, 7, 8, 9, 11)) {
            val c = content(tail).bin(rawSub(id, negative(3))).bin(content(tail))
            assertEndiveStops(c, "id $id")
            val module = rawNameModule(c)
            assertEquals(all, NameSectionWork.estimate(module), "id $id")
            assertDoesNotThrow("id $id") { NameSectionWork.check(module, all) }
            assertDoesNotThrow("id $id") { ParseHeapWork.check(module, ModuleLimits.DEFAULT.maxParseHeapBytes) }
        }
        // 戻り先が名前のセクションの中身の頭より前なら、知らない id でも `limit` が止まる
        for (id in intArrayOf(4, 10, 12, 255)) {
            val c = rawSub(id, negative(100)).bin(content(tail))
            assertEndiveStops(c, "頭より前 id $id")
            val module = rawNameModule(c)
            assertEquals(0L, NameSectionWork.estimate(module), "id $id")
            assertDoesNotThrow("id $id") { NameSectionWork.check(module, 0) }
            assertDoesNotThrow("id $id") { ParseHeapWork.check(module, ModuleLimits.DEFAULT.maxParseHeapBytes) }
        }
    }

    /**
     * 知らない id（[id]）の部分セクションの中に、名前 [n] 個の降順の部分セクションを置き、その後ろに、大きさが負で中の部分セクションの頭へ戻る
     * 同じ id の部分セクション（6 バイト）を置いた、名前のセクションの中身。戻った先の部分セクションの大きさは末尾まで（戻り先から先は 1 回で読み終わる）
     */
    private fun backwardContent(id: Int, n: Int): WasmBin {
        val body = oneLevel(descending(n)).toByteArray()
        val trailer = 6
        val inner = WasmBin().b(1).u((body.size + trailer).toLong()).bytes(body)
        val innerSize = inner.toByteArray().size
        return WasmBin().b(id).u(innerSize.toLong()).bin(inner).bin(rawSub(id, negative(innerSize + trailer)))
    }

    @Test
    fun `部分セクションの大きさが負で、知らないidなら、Endiveは位置を戻して読み続けるので、数えずに断る`() {
        for (id in intArrayOf(4, 10, 12, 255)) {
            // Endive は止まらずに、戻った先の名前を読む（外側の知らない id の部分セクションの中は読み飛ばしているので、戻らなければ名前は 0 個）
            assertEquals(10, endiveParse(backwardContent(id, 10)).functionNameCount(), "id $id")
            val module = rawNameModule(backwardContent(id, 10))
            assertEquals(Long.MAX_VALUE, NameSectionWork.estimate(module), "id $id")
            assertEquals(1001L, NameSectionWork.estimate(module, 1000), "id $id")
            val limits = ModuleLimits.DEFAULT
            for (stage in listOf("", "燃料の計測コードの挿入の後")) {
                val at = if (stage.isEmpty()) "" else "（$stage）"
                val e1 = assertThrows<WasmLoadException> { NameSectionWork.check(module, limits.maxNameSectionWork, stage) }
                assertEquals(ParseHeapWork.BACKWARD_MESSAGE + at, e1.message, "id $id")
                val e2 = assertThrows<WasmLoadException> { ParseHeapWork.check(module, limits.maxParseHeapBytes, stage) }
                assertEquals(ParseHeapWork.BACKWARD_MESSAGE + at, e2.message, "id $id")
            }
            assertThrows<WasmLoadException> { ModulePrescan.check(module, ModuleLimits.DEFAULT, null) }
        }
    }

    @Test
    fun `名前の降順の部分セクションを知らないidで包み、負の大きさで戻る形は、parseに入る前に断る`() {
        // 名前 40 万個（約 1.6 MB）。包まない同じ並びは写しの見積もりが 8 × 10^10 で断られる。包んでも、Endive が戻って読む名前の分の見積もりと
        // 写しの見積もりのどちらも上界にならないので、数えずに断る（parse に入れば数秒かかる）
        val n = 400_000
        val module = rawNameModule(backwardContent(4, n))
        assertTrue(module.size <= ModuleLimits.DEFAULT_MAX_BYTES, "${module.size} バイト")
        assertEquals(ParseHeapWork.BACKWARD_MESSAGE, assertThrows<WasmLoadException> { ModulePrescan.check(module, ModuleLimits.DEFAULT, null) }.message)
        val plain = nameModule(1 to oneLevel(descending(n)))
        assertEquals(n.toLong() * (n - 1) / 2, NameSectionWork.estimate(plain))
    }

    @Test
    fun `自分の頭へ戻る21バイトのモジュールは、構造の確認が断る（Endiveのparseは終わらない）`() {
        // 名前のセクションの中身は `04 FA FF FF FF 0F`（id 4、大きさ -6）。読んだ後の位置 6 から 6 戻って 0 に戻り、同じ部分セクションを読み続ける
        val module = rawNameModule(rawSub(4, negative(6)))
        assertEquals(21, module.size)
        assertEquals(ParseHeapWork.BACKWARD_MESSAGE, assertThrows<WasmLoadException> { ModulePrescan.check(module, ModuleLimits.DEFAULT, null) }.message)
    }

    /** 呼ばれた回数を数える時計（時間切れにはしない） */
    private class CountingClock {
        var calls = 0
        fun deadline() = LoadDeadline(
            1_000_000_000_000L,
            cpuClock = {
                calls++
                0L
            },
        )
    }

    /** [wasm] を既定の上限の構造の確認にかけ、Endive の parse の前（セクションを読み終えた後の 1 回の確かめの後）に断った例外を返す */
    private fun rejectedBeforeParse(name: String, wasm: ByteArray): WasmLoadException {
        assertTrue(wasm.size <= ModuleLimits.DEFAULT_MAX_BYTES, "$name: ${wasm.size} バイト")
        val atCreation = CountingClock().also { it.deadline() }.calls
        val clock = CountingClock()
        val e = assertThrows<WasmLoadException>(name) { ModulePrescan.check(wasm, ModuleLimits.DEFAULT, clock.deadline()) }
        assertEquals(atCreation + 1, clock.calls, name)
        return e
    }

    @Test
    fun `降順の大きな名前のセクションは、Endiveのparseに入る前に既定の上限で断る`() {
        // parse のヒープの上限（#1110）は通る大きさ（長さ 0 の名前 100 万個。約 3 MB）
        val million = nameModule(1 to oneLevel(descending(1_000_000)))
        assertTrue(ParseHeapWork.estimate(million) <= ModuleLimits.DEFAULT.maxParseHeapBytes)
        assertNameWork(rejectedBeforeParse("名前 100 万個", million))
        // 局所変数の名前で、組を降順に並べた形
        val groups = nameModule(2 to twoLevel((499_999L downTo 0L).map { it to listOf(0L) }))
        assertTrue(ParseHeapWork.estimate(groups) <= ModuleLimits.DEFAULT.maxParseHeapBytes)
        assertNameWork(rejectedBeforeParse("組 50 万個", groups))
        // 16 MiB 近くまで並べた形（番号は 3〜4 バイトなので 350 万個で約 15 MB）は、parse のヒープの上限か、この上限のどちらかで parse の前に断る
        val near16MiB = nameModule(1 to oneLevel(descending(3_500_000)))
        val e = rejectedBeforeParse("16 MiB", near16MiB)
        assertTrue(e.message!!.startsWith("WASM の構造が上限を超える、または壊れている:"), e.message)
    }

    @Test
    fun `燃料なし・燃料ありの読み込みとコンポーネントのcoreモジュールで断る`() {
        val wasm = nameModule(1 to oneLevel(descending(100)))
        val tight = ModuleLimits(maxNameSectionWork = 4949)
        assertNameWork(assertThrows { Program.load(runtime, wasm, tight) })
        assertNameWork(assertThrows { Program.loadMetered(runtime, wasm, tight) })
        assertDoesNotThrow { Program.load(runtime, wasm, ModuleLimits(maxNameSectionWork = 4950)) }

        // core モジュール 1 つだけのコンポーネント（component の version 0x0d と layer 1、core module の section 1）
        val component = WasmBin().b(0x00, 0x61, 0x73, 0x6D, 0x0D, 0x00, 0x01, 0x00).section(1, WasmBin().bytes(wasm)).toByteArray()
        assertDoesNotThrow { ComponentLoader.load(component, ComponentLimits(moduleLimits = ModuleLimits(maxNameSectionWork = 4950))) }
        assertNameWork(assertThrows { ComponentLoader.load(component, ComponentLimits(moduleLimits = tight)) })
    }

    @Test
    fun `燃料の計測コードの挿入と待機点への変換は名前のセクションを残さない`() {
        // 挿入と変換の後の段でも数えるが、今は名前のセクションを捨てるので 0（残すように変えたら、その段で数える）
        val wasm = nameModule(1 to oneLevel(descending(100)))
        assertEquals(0L, NameSectionWork.estimate(Instrumentation.applyDetailed(wasm, emptySet()).bytes))
        assertEquals(0L, NameSectionWork.estimate(Instrumentation.applyDetailed(wasm, WasiP1.WAIT_IMPORTS).bytes))
    }

    @Test
    fun `luaと標準OSのコマンドは0と数える`() {
        val lua = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")) { "lua.wasm がない" }.use { it.readBytes() }
        assertEquals(0L, NameSectionWork.estimate(lua), "lua.wasm")
        val zip = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/images/os.zip")) { "os.zip がない" }
        var commands = 0
        ZipInputStream(zip).use { z ->
            while (true) {
                val entry = z.nextEntry ?: break
                val b = z.readBytes()
                if (b.size < 4 || b[0] != 0.toByte() || b[1] != 'a'.code.toByte()) continue
                commands++
                assertEquals(0L, NameSectionWork.estimate(b), entry.name)
            }
        }
        assertTrue(commands > 0, "標準 OS のコマンドがない")
    }

    /**
     * 上限の根拠の計測（#1128。assert しない）: 番号が降順の名前の `NameCustomSection.parse` の時間を、写した参照 1 つあたりで出す
     */
    @Test
    fun `計測 降順の名前のparseの時間`() {
        for (n in intArrayOf(10_000, 20_000)) {
            val bytes = content(1 to oneLevel(descending(n))).toByteArray()
            repeat(2) { NameCustomSection.parse(bytes) }
            val start = System.nanoTime()
            NameCustomSection.parse(bytes)
            val nanos = System.nanoTime() - start
            val copies = n.toLong() * (n - 1) / 2
            println("#1128 降順の名前 $n 個の NameCustomSection.parse: ${nanos / 1000} µs、写し $copies、1 つあたり ${"%.3f".format(nanos.toDouble() / copies)} ns")
        }
    }
}
