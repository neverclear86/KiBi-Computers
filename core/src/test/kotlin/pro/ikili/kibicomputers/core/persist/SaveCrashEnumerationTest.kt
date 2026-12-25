package pro.ikili.kibicomputers.core.persist

import io.roastedroot.zerofs.Configuration
import io.roastedroot.zerofs.ZeroFs
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.testing.KnownDifferences
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger

/**
 * 名前を付けた、保存の事象の列。
 *
 * @property followed この列の写しから、2 回目の列を流すか。捨てた世代がディスクに残る列は流さない（同じ穴が 2 回目の列の名前で出て、
 *   その行に載せると、同じ名前の本物の後戻りが隠れる）
 */
internal class CrashSequence(val name: String, val start: CrashPoint = CrashPoint.EMPTY, val followed: Boolean = true, val run: SaveCrashServer.() -> Unit)

private val A = MachineOwner("minecraft:overworld", 0, 64, 0)
private val B = MachineOwner("minecraft:overworld", 16, 64, 0)

/** 自動保存を 1 回、NBT がディスクに行くまで */
private fun SaveCrashServer.saveToChunk(owner: MachineOwner, full: Boolean = false) {
    autosave(owner, full)
    runJobs()
    receive()
    chunkSave(owner)
}

/** 自動保存を 1 回、完了を受け取るまで（NBT はディスクに行かない） */
private fun SaveCrashServer.saveOnly(owner: MachineOwner, full: Boolean = false) {
    autosave(owner, full)
    runJobs()
    receive()
}

/** 置いて起動し、1 回保存した台 */
private fun SaveCrashServer.start(owner: MachineOwner) {
    place(owner)
    powerOn(owner)
    saveToChunk(owner)
}

private fun SaveCrashServer.unloadAndWrite(owner: MachineOwner) {
    unload(owner)
    runJobs()
    receive()
}

/** 保存を断らせた（[refuse]）ままアンロードと読み直しをして、[allow] の後にもう一度保存する */
private fun SaveCrashServer.refusedUnload(refuse: SaveCrashServer.() -> Unit, allow: SaveCrashServer.() -> Unit) {
    start(A)
    saveToChunk(A)
    refuse()
    saveOnly(A) // 自動保存は写さない
    unloadAndWrite(A) // NBT が予約の世代を指した後に断る
    load(A)
    unloadAndWrite(A) // 前の世代に戻した台の保存も断る
    load(A)
    allow()
    saveToChunk(A)
}

/**
 * 保存の手順の、落ちる位置を全部試す（#1283。原則 13）。
 *
 * 置き場のファイルを変える直前（[StoreChangeHook]）・書き込みの仕事の終わり・事象の終わりのたびにディスクを写し、写し 1 つを「そこで
 * 落ちたディスク」として開き直す。NBT は「書いた値」か「その 1 つ前」のどちらもありうる（チャンクごとに独立）。開き直した先から
 * 短い列（[SECOND]）をもう 1 回流し、2 回続けて落ちる場面も見る。電源断による書き込みの並べ替えは扱わない。
 *
 * 期待値は `docs/design/persistence.md` の「保存の規則」の「規則」、既知の差（[KNOWN]）は「今のコードとの差」。
 *
 * **保存の事象や規則を変える PR は、ここに 1 行足す**: 事象の列なら [FIRST] か [SECOND]、不変条件なら [Invariant] と
 * [SaveCrashServer] の復元の判定。穴を直した PR は、[KNOWN] の行を消す（直ったのに残っていると落ちる）
 */
class SaveCrashEnumerationTest {
    /**
     * 不変条件を確かめた 1 回。
     *
     * @property sequence 流した列（2 回目の列なら「→ 」が付く。1 回目がどれでも同じ名前にして、同じ原因を 1 行にまとめる）
     * @property crashedAt 落ちた事象。落ちずに同じサーバーで復元したなら `null`
     */
    private class Finding(val sequence: String, val crashedAt: String?, val check: RestoreCheck)

    private class Enumeration(
        private val newRoot: () -> Path,
        private val wrapModules: (FileModuleStore) -> ModuleStore = { it },
        private val sabotage: (MachineSaveStore, FileModuleStore) -> Unit = { _, _ -> },
    ) {
        val findings = ArrayList<Finding>()
        val events = HashSet<String>()
        val changes = HashSet<StoreChange>()
        val claims = HashSet<ClaimResult>()
        val images = HashSet<DiskImage>()
        var removedDirectories = 0
        var removedModules = 0
        var releasedModules = 0
        val refusals = HashSet<SaveRefusal>()

        /** 開き直した結果。同じディスク・NBT・捨てた時間線からは同じ結果になるので、1 回だけ開く */
        private val reopened = HashMap<Any, List<RestoreCheck>>()
        private val secondDone = HashSet<Any>()

        /**
         * 破った不変条件（列 / 落ちたか / 表のマス / 不変条件）→ 起きたことと、落ちた事象。
         * 落ちた事象は名前に入れない（同じ原因の、隣り合う多数の位置を 1 行にまとめる）
         */
        val failures: Map<String, String>
            get() = findings.flatMap { f ->
                f.check.violations.map { (invariant, violation) ->
                    val (cell, detail) = violation
                    failureName(f.sequence, f.crashedAt != null, cell, invariant) to (detail to f.crashedAt)
                }
                // 2 回目の列の始めの読み込み。1 回目の列の「落ちて」で数えてある
            }.filterNot { (name, _) -> name.contains(" / 落ちずに / $WINDOW_CELL / ") }.groupBy({ it.first }, { it.second }).mapValues { (_, all) ->
                val events = all.mapNotNull { it.second }.toSortedSet()
                all.map { it.first }.toSortedSet().joinToString("、") + if (events.isEmpty()) "" else events.joinToString("・", "（", "）")
            }

        /** [start] から [body] を流し、落ちる位置を全部返す */
        private fun crashPoints(name: String, start: CrashPoint, body: SaveCrashServer.() -> Unit): List<CrashPoint> {
            val points = ArrayList<CrashPoint>()
            val server = SaveCrashServer(newRoot(), start, points::add, { findings += Finding(name, null, it) }, sabotage, wrapModules)
            server.body()
            server.checkNoOrphanModules()
            events += server.events
            changes += server.changes
            claims += server.claims
            removedDirectories += server.removedDirectories
            removedModules += server.removedModules
            releasedModules += server.releasedModules
            refusals += server.refusals
            for ((before, after) in points.filterNot { it.torn }.zipWithNext()) {
                val unannounced = before.image.unannounced(after.image, before.announced)
                check(unannounced.isEmpty()) { "$name: 「${after.event}」で、口（${before.announced}）を通らずに変わった: $unannounced" }
            }
            return points
        }

        /**
         * [point] で落ちたディスクを、NBT の候補の組と、読み込む順の全部で開き直して確かめる。
         * 続けて 2 回目の列を流す組（ケースがあり、「窓」のほかに破ったものがない）を返す
         */
        private fun reopen(name: String, point: CrashPoint): List<CrashPoint> {
            images += point.image
            return point.choices().filter { choice ->
                val checks = reopened.getOrPut(choice.key) {
                    val owners = choice.chunks.filterValues { it.first() != null }.keys.toList()
                    listOf(owners, owners.reversed()).distinct().flatMap { order ->
                        val checks = ArrayList<RestoreCheck>()
                        val server = SaveCrashServer(newRoot(), choice, null, checks::add, sabotage, wrapModules)
                        order.forEach { server.load(it) }
                        claims += server.claims
                        checks
                    }
                }
                checks.mapTo(findings) { Finding(name, point.event, it) }
                choice.chunks.values.any { it.first() != null } && checks.all { c -> c.violations.values.all { it.first == WINDOW_CELL } }
            }
        }

        fun run(first: List<CrashSequence>, second: List<CrashSequence>): Enumeration = apply {
            for (sequence in first) {
                val starts = crashPoints(sequence.name, sequence.start, sequence.run).flatMap { reopen(sequence.name, it) }
                for (next in second.takeIf { sequence.followed }.orEmpty()) {
                    for (start in starts) {
                        if (!secondDone.add(next.name to start.key)) continue
                        for (point in crashPoints("→ ${next.name}", start, next.run)) reopen("→ ${next.name}", point)
                    }
                }
            }
        }

        fun any(sequence: String, crashed: Boolean, condition: (RestoreCheck) -> Boolean): Boolean =
            findings.any { it.sequence == sequence && (it.crashedAt != null) == crashed && condition(it.check) }
    }

    private fun RestoreCheck.cell(invariant: Invariant): String? = violations[invariant]?.first

    @Test
    fun `落ちる位置を全部試しても、既知の差のほかに不変条件を破らない`() {
        val run = Enumeration(memory()).run(FIRST, SECOND)
        println("落ちたディスク ${run.images.size} 通り、不変条件の確かめ ${run.findings.size} 回、戻せた ${run.findings.count { it.check.restored }} 回")
        KNOWN.assertMatches(run.failures)
        assertCovered(run)
        assertScenesFound(run)
    }

    /** 空振りの下限（原則 13）: 一度も動かなかった列・事象・変更の種類・claim の判定があれば落とす */
    private fun assertCovered(run: Enumeration) {
        val names = run.findings.map { it.sequence }.toSet()
        assertEquals(emptyList<String>(), (FIRST.map { it.name } + SECOND.map { "→ ${it.name}" }).filter { it !in names }, "復元まで届かなかった列")
        assertEquals(emptySet<String>(), EVENTS - run.events, "一度も起きなかった事象")
        assertEquals(StoreChange.entries.toSet(), run.changes, "口が呼ばれた変更の種類")
        val claims = setOf(ClaimResult.KEPT, ClaimResult.TAKEN_OVER, ClaimResult.NEW_ID_DUPLICATE_LOADED, ClaimResult.NEW_ID_STALE)
        assertEquals(emptySet<ClaimResult>(), claims - run.claims, "一度も出なかった claim の判定")
        assertTrue(run.images.size > 500, "違う写しが少なすぎる: ${run.images.size}")
        assertTrue(run.findings.count { it.check.restored } > 5_000, "戻せた回数が少なすぎる")
        assertTrue(run.removedDirectories > 0, "掃除が台のディレクトリを1つも消していない")
        assertTrue(run.removedModules > 0, "掃除がモジュールを1つも消していない")
        assertTrue(run.releasedModules > 0, "指す世代がなくなったモジュールを1つも消していない")
        assertEquals(SaveRefusal.entries.toSet(), run.refusals, "保存を断った理由")
        // 掃除の後に、読み込んでいなかった台を戻せている（残すべきディレクトリとモジュールが残っている）
        assertTrue(run.any("掃除の後に読み込む", crashed = false) { it.restored }, "掃除の後に戻せた台がない")
        // 再起動を待つ台は、アンロード・FULL でなくなる・停止が写し、自動保存は写さない
        val rebootPending = run.findings.filter { it.check.coldBoot == ColdBootReason.REBOOT_PENDING && it.crashedAt == null }
            .map { it.sequence }.toSet()
        val expected = setOf("再起動を求めてアンロード", "再起動を求めてFULLでなくなる", "再起動を求めて停止")
        assertEquals(emptySet<String>(), expected - rebootPending, "再起動待ちの写しを読まなかった列")
        assertEquals(false, run.any("再起動", crashed = true) { it.coldBoot == ColdBootReason.REBOOT_PENDING }, "自動保存が再起動待ちの台を写した")
    }

    /**
     * 設計レビューの再現（G061 の 5 つの場面と、G070 の入れ直し）を通る列が、直した後（#1284）の結果で列挙に入っている。
     * 期待どおりなら破った不変条件に出ないので、その場面を本当に通ったことをここで確かめる
     */
    private fun assertScenesFound(run: Enumeration) {
        fun RestoreCheck.fellBack() = restored && selected!! < g && violations.isEmpty()
        val scenes = mapOf(
            "予約だけNBTに載せて落ちると、直下の世代に戻す" to run.any("→ アンロードの予約だけ", crashed = true) { it.fellBack() },
            "書き込みの失敗の後の、同じサーバーの読み込み直しでも、直下の世代に戻す" to
                run.any("→ 書き込みの失敗と読み直し", crashed = false) { it.fellBack() },
            "書けた世代の次を予約だけして落ちると、書けた世代に戻す" to
                run.any("→ 書いてからアンロードの予約", crashed = true) { it.fellBack() && it.selected == it.g - 1 },
            "混雑で冷えた起動になった後に落ちても、前の世代に戻れる" to
                run.any("→ 混雑で冷えた起動の後にアンロードの予約", crashed = true) { it.fellBack() },
            "入れ直した直後、消す仕事の前に落ちると、入れ直す前の走りに戻る（許す窓）" to
                run.any("入れ直し", crashed = true) { it.cell(Invariant.NO_DISCARDED) == WINDOW_CELL },
            "入れ直して、消す仕事が済んだ後に落ちると、冷えた起動になる" to
                run.any("入れ直し", crashed = true) { !it.restored && it.selected == null && it.g > 0 && it.violations.isEmpty() },
            "壊れた基準と差分を飛ばして、前の世代に戻す（V09）" to
                run.any("差分の基準が壊れる", crashed = false) { it.restored && it.skipped == 2 && it.violations.isEmpty() },
            "飛ばした世代を消す途中で落ちても、前の世代に戻す（V09）" to
                run.any("差分の基準が壊れる", crashed = true) { it.restored && it.skipped == 1 && it.violations.isEmpty() },
            "どの落ちた位置から開き直しても、壊れた世代を飛ばす（V09）" to
                run.any("→ 世代が壊れてから読み込んでアンロードの予約", crashed = false) { it.restored && it.skipped > 0 },
            "どの世代も壊れていれば、冷えた起動になる（V10）" to
                run.any("どの世代も壊れる", crashed = false) { !it.restored && it.selected == null && it.skipped > 1 && it.violations.isEmpty() },
            "全部消す途中で落ちても、また冷えた起動になる（V10）" to
                run.any("どの世代も壊れる", crashed = true) { !it.restored && it.selected == null && it.skipped == 1 && it.violations.isEmpty() },
            "遅れた完了で NBT が消した番号を指しても、前の走りに戻らず冷えた起動になる" to
                run.any("書き込みが残ったまま入れ直し", crashed = true) { !it.restored && it.selected == null && it.g == 2L && it.violations.isEmpty() },
            "空きが足りずに断った番号を NBT が指しても、前の世代に戻す" to
                run.any("空きが足りない間のアンロードと読み直し", crashed = false) { it.fellBack() },
            "総量の上限で断った番号を NBT が指しても、前の世代に戻す" to
                run.any("総量の上限を超えた間のアンロードと読み直し", crashed = false) { it.fellBack() },
            "最初の世代を断られた台は、冷えた起動になる" to
                run.any("空きが足りないまま最初の保存", crashed = false) { !it.restored && it.g == 1L && it.violations.isEmpty() },
            // owner.bin を書かずに断ると、新しい ID になって戻らない
            "引き取った台の保存を断っても、前の世代に戻す" to run.any("引き取りの後の保存を断る", crashed = false) { it.fellBack() },
        )
        assertEquals(emptySet<String>(), scenes.filterValues { !it }.keys, "列挙が見つけなかった場面")
    }

    @Test
    fun `本物のディスクでも、メモリの中と同じ結果になる`(@TempDir dir: Path) {
        var count = 0
        val first = FIRST.filter { it.name in setOf("自動保存", "引き取り", "削除") }
        fun results(root: () -> Path) = Enumeration(root).run(first, emptyList()).findings.map { f ->
            "${f.sequence} ${f.crashedAt} ${f.check.g} ${f.check.selected} ${f.check.restored} ${f.check.violations}"
        }
        assertEquals(results(memory()), results { Files.createDirectory(dir.resolve("${count++}")) })
    }

    @Test
    fun `わざと壊す - 掃除が差分の基準を見落とすと落ちる`() {
        val run = Enumeration(memory()) { store, _ -> store.deltaBaseReader = { null } }
            .run(pick(FIRST, "自動保存"), pick(SECOND, "自動保存をNBTに載せる"))
        assertTrue(run.any("→ 自動保存をNBTに載せる", crashed = true) { it.cell(Invariant.REFERENCES_EXIST) == "V09" }) { "${run.failures}" }
        assertThrows<AssertionError> { KNOWN.assertMatches(run.failures) }
    }

    @Test
    fun `わざと壊す - 前の走りの世代を消さないと落ちる`() {
        val run = Enumeration(memory()) { store, _ ->
            val hook = store.changeHook!!
            store.changeHook = StoreChangeHook { change, path ->
                if (change == StoreChange.DELETE) throw IOException("Permission denied")
                hook.beforeChange(change, path)
            }
        }.run(pick(FIRST, "入れ直し"), emptyList())
        assertTrue(run.any("入れ直し", crashed = true) { it.cell(Invariant.NO_DISCARDED) == "X01" }) { "${run.failures}" }
        assertTrue(run.any("入れ直し", crashed = true) { it.cell(Invariant.NO_NEEDLESS_COLD_BOOT) == "X27" }) { "${run.failures}" }
    }

    @Test
    fun `わざと壊す - 掃除がモジュールの参照を見落とすと落ちる`() {
        val sequence = "掃除の後に読み込む"
        val run = Enumeration(memory()) { store, _ -> store.moduleReferenceReader = { emptySet() } }.run(pick(FIRST, sequence), emptyList())
        assertTrue(run.any(sequence, crashed = false) { it.cell(Invariant.REFERENCES_EXIST) == "X14" }) { "${run.failures}" }
    }

    @Test
    fun `わざと壊す - 世代をモジュールより先に書くと落ちる`() {
        val sequence = "起動してすぐアンロード"
        val run = Enumeration(memory(), wrapModules = ::LateModuleStore).run(pick(FIRST, sequence), emptyList())
        assertTrue(run.any(sequence, crashed = true) { it.cell(Invariant.REFERENCES_EXIST) == "X14" }) { "${run.failures}" }
    }

    @Test
    fun `わざと壊す - 指す世代がなくなったモジュールを消し忘れると落ちる`() {
        val forgetful = { store: FileModuleStore ->
            object : ModuleStore by store {
                override fun remove(hex: String): Boolean = true
            }
        }
        for (sequence in listOf("入れ直し", "削除", "最初の書き込みの失敗")) {
            val run = Enumeration(memory(), wrapModules = forgetful).run(pick(FIRST, sequence), emptyList())
            assertTrue(run.any(sequence, crashed = false) { Invariant.NO_ORPHAN_MODULE in it.violations }) { "$sequence: ${run.failures}" }
        }
    }

    @Test
    fun `わざと壊す - 掃除がケースのある台を消すと落ちる`() {
        val broken = CrashSequence("ケースを見ない掃除") {
            start(A)
            unloadAndWrite(A)
            restart()
            cleanUp(blindProbe = true)
        }
        val run = Enumeration(memory()).run(listOf(broken), emptyList())
        assertTrue(run.any(broken.name, crashed = false) { it.cell(Invariant.REFERENCES_EXIST) == "E26" }) { "${run.failures}" }
    }

    @Test
    fun `わざと壊す - 索引が忘れると、同じIDを2台が持つ`() {
        val broken = CrashSequence("索引が忘れる") {
            start(A)
            forgetIndex(A)
            paste(A, B)
        }
        val run = Enumeration(memory()).run(listOf(broken), emptyList())
        assertTrue(run.any(broken.name, crashed = false) { Invariant.UNIQUE_ID in it.violations }) { "${run.failures}" }
    }

    @Test
    fun `わざと壊す - 口を通らない変更があると落ちる`() {
        fun without(hook: StoreChangeHook, missing: StoreChange) =
            StoreChangeHook { change, path -> if (change != missing) hook.beforeChange(change, path) }
        fun assertFails(label: String, sequence: String, sabotage: (MachineSaveStore, FileModuleStore) -> Unit) {
            val enumeration = Enumeration(memory(), sabotage = sabotage)
            val error = assertThrows<IllegalStateException>(label) { enumeration.run(pick(FIRST, sequence), emptyList()) }
            assertTrue("口" in error.message!!, error.message)
        }
        for (missing in listOf(StoreChange.CREATE_DIRECTORY, StoreChange.WRITE_TEMP, StoreChange.RENAME, StoreChange.DELETE)) {
            assertFails("マシンの置き場の $missing", "削除") { store, _ -> store.changeHook = without(store.changeHook!!, missing) }
        }
        // モジュールの置き場のディレクトリは初めからあるので、CREATE_DIRECTORY は呼ばれない。消すのは掃除だけ
        val modules = mapOf(
            StoreChange.CREATE_TEMP to "削除",
            StoreChange.WRITE_TEMP to "削除",
            StoreChange.RENAME to "削除",
            StoreChange.DELETE to "掃除",
        )
        for ((missing, sequence) in modules) {
            assertFails("モジュールの置き場の $missing", sequence) { _, store -> store.changeHook = without(store.changeHook!!, missing) }
        }
    }

    private fun pick(sequences: List<CrashSequence>, name: String) = listOf(sequences.single { it.name == name })

    companion object {
        private val persistLogger: Logger = Logger.getLogger("kibicomputers.persist")
        private var level: Level? = null

        /** 開き直すたびに置き場が INFO・WARNING を出すので、列挙の間だけ黙らせる */
        @JvmStatic
        @BeforeAll
        fun quiet() {
            level = persistLogger.level
            persistLogger.level = Level.OFF
        }

        @JvmStatic
        @AfterAll
        fun restore() {
            persistLogger.level = level
        }

        /** 呼ぶたびに、メモリの中のファイルシステムの空のディレクトリを返す */
        private fun memory(): () -> Path = {
            val fs = ZeroFs.newFileSystem(Configuration.unix())
            Files.createDirectory(fs.getPath("/world"))
        }

        /** 列に必ず入っているはずの事象（Issue #1283 の一覧） */
        private val EVENTS = setOf(
            "自動保存", "完了の受け取り", "チャンクの保存", "アンロードの予約", "電源を入れる", "引き取り", "写し", "壊す", "書き込みの失敗", "読み込み",
            "電源を切る", "再起動を求める", "再起動する", "FULLでなくなる", "FULLに戻る", "掃除", "停止", "世代が壊れる", "削除の失敗",
            "空きが足りなくなる", "空きが戻る", "総量の上限を変える",
        )

        private fun failureName(sequence: String, crashed: Boolean, cell: String, invariant: Invariant) =
            "$sequence / ${if (crashed) "落ちて" else "落ちずに"} / $cell / ${invariant.title}"

        /** [cells] の [invariant] を、[sequences] のどれもが破る差。失敗の文は [failure] を含む */
        private fun rows(invariant: Invariant, failure: String, crashed: Boolean, cells: List<String>, vararg sequences: String): Map<String, String> =
            sequences.flatMap { s -> cells.map { failureName(s, crashed, it, invariant) to failure } }.toMap()

        /** 規則（`persistence.md` の「保存の規則」）と、今のコードとの差。マスごとに、直す Issue を分ける */
        private val KNOWN = KnownDifferences {
            val back = "捨てた世代に戻した"
            differAt(
                "許す（persistence.md の「名前を付ける道」）。前の世代を消す仕事の前に落ちた", null,
                rows(
                    Invariant.NO_DISCARDED, back, crashed = true, listOf(WINDOW_CELL),
                    "入れ直し", "再起動", "掃除", "→ 入れ直してアンロードの予約", "再起動を求めてアンロード", "再起動を求めてFULLでなくなる",
                    "書き込みが残ったまま入れ直し", "入れ直しで前の世代を消せない",
                    "→ 世代が壊れてから読み込んでアンロードの予約",
                ),
            )
            differAt(
                "新しい走りの始まりで前の世代を消せないと、そのまま動き出す", 1312,
                rows(Invariant.NO_DISCARDED, back, crashed = true, listOf("X01"), "入れ直しで前の世代を消せない"),
            )
            differAt(
                "列挙の失敗で、やり直さずに冷えた起動にする", 1312,
                rows(
                    Invariant.NO_NEEDLESS_COLD_BOOT, "冷えた起動にした（NO_GENERATION）", crashed = false, listOf("X06"),
                    "列挙の失敗で冷えた起動", "→ 列挙の失敗で冷えた起動の後にアンロードの予約",
                ),
            )
            differAt(
                "列挙の失敗の後の冷えた起動では、大きい世代が残ったまま動き出す", 1312,
                rows(Invariant.NO_DISCARDED, back, crashed = true, listOf("V04", "X06"), "→ 列挙の失敗で冷えた起動の後にアンロードの予約"),
            )
            differAt(
                "運んだ台を書く前に落ちると、元の位置の古いケースが、運んだ先の続きの世代を大きい世代として消せる", 1407,
                rows(
                    Invariant.NO_DISCARDED, back, crashed = true, listOf("V04"),
                    "→ アンロードの予約だけ", "→ 書いてからアンロードの予約", "→ 書き込みの失敗と読み直し", "→ 入れ直してアンロードの予約",
                    "→ 自動保存をNBTに載せる", "→ 空きが足りない間のアンロードと読み直し", "→ 混雑で冷えた起動の後にアンロードの予約",
                ),
            )
            differAt(
                "読み込みの混雑で、やり直さずに冷えた起動にする", 1312,
                rows(
                    Invariant.NO_NEEDLESS_COLD_BOOT, "冷えた起動にした（RESTORE_FAILED）", crashed = false, listOf("X24"),
                    "混雑で冷えた起動", "→ 混雑で冷えた起動の後にアンロードの予約",
                ),
            )
        }

        /** 世代の番号の桁が上がる境目から始める（ディレクトリの削除は名前の順なので、9 と 10 の順が番号の順と違う） */
        private val BEFORE_TEN_GENERATIONS =
            CrashPoint.EMPTY.copy(chunks = mapOf(A to listOf(CaseNbt(UUID(2, 1), 8, 0, poweredOn = false))))

        /** 1 回目の列 */
        internal val FIRST: List<CrashSequence> = listOf(
            CrashSequence("自動保存") {
                start(A)
                saveToChunk(A)
                saveToChunk(A)
                saveOnly(A)
            },
            CrashSequence("自動保存（NBTの前に全体と差分）") {
                start(A)
                saveOnly(A, full = true)
                saveOnly(A)
            },
            CrashSequence("自動保存（NBTの前に全体と全体）") {
                start(A)
                saveOnly(A, full = true)
                saveOnly(A, full = true)
            },
            CrashSequence("アンロードと読み直し") {
                start(A)
                saveToChunk(A)
                unload(A)
                load(A)
                receive()
                unloadAndWrite(A)
            },
            CrashSequence("入れ直し") {
                start(A)
                saveToChunk(A)
                powerOff(A)
                powerOn(A)
                runJobs()
                saveToChunk(A)
                unloadAndWrite(A)
            },
            // 前の走りの書き込みが列に残ったまま入れ直す。遅れた完了は、ケースの世代を消した番号に進める
            CrashSequence("書き込みが残ったまま入れ直し") {
                start(A)
                autosave(A)
                powerOff(A)
                powerOn(A)
                runJobs()
                receive()
                chunkSave(A)
                saveToChunk(A)
            },
            CrashSequence("入れ直しで前の世代を消せない", followed = false) {
                start(A)
                saveToChunk(A)
                powerOff(A)
                powerOn(A)
                failDeletes()
                saveToChunk(A)
            },
            CrashSequence("差分の基準が壊れる") {
                start(A)
                saveToChunk(A, full = true)
                unloadAndWrite(A)
                damage(A, Damage.BASE)
                load(A)
                saveToChunk(A)
            },
            CrashSequence("どの世代も壊れる") {
                start(A)
                saveToChunk(A, full = true)
                unloadAndWrite(A)
                damage(A, Damage.ALL)
                load(A)
                saveToChunk(A)
            },
            CrashSequence("切って入れ直さない") {
                start(A)
                saveToChunk(A)
                powerOff(A)
                chunkSave(A)
            },
            CrashSequence("再起動") {
                start(A)
                requestReboot(A)
                saveToChunk(A)
                reboot(A)
                runJobs()
                saveToChunk(A)
                unloadAndWrite(A)
            },
            CrashSequence("再起動を求めて起動の前に落ちる") {
                start(A)
                saveToChunk(A)
                requestReboot(A)
            },
            CrashSequence("再起動を求めてアンロード") {
                start(A)
                saveToChunk(A)
                requestReboot(A)
                unloadAndWrite(A)
                load(A)
                runJobs()
                saveToChunk(A)
            },
            CrashSequence("再起動を求めてFULLでなくなる") {
                start(A)
                requestReboot(A)
                demote(A)
                runJobs()
                receive()
                chunkSave(A)
                promote(A)
                runJobs()
                saveToChunk(A)
            },
            CrashSequence("再起動を求めて停止") {
                start(A)
                requestReboot(A)
                restart()
                load(A)
                runJobs()
                saveToChunk(A)
            },
            CrashSequence("引き取り") {
                start(A)
                saveToChunk(A)
                autosave(A)
                carry(A, B)
                runJobs()
                receive()
                chunkSave(B)
                chunkSave(A)
                saveToChunk(B)
            },
            CrashSequence("引き取りのowner.binの失敗") {
                start(A)
                carry(A, B)
                failOwnerWrites()
                receive()
                saveToChunk(B)
                chunkSave(A)
            },
            CrashSequence("写し") {
                start(A)
                paste(A, B)
                chunkSave(B)
                saveToChunk(B)
                saveToChunk(A)
            },
            CrashSequence("写しが先に読み込まれる") {
                start(A)
                unloadAndWrite(A)
                paste(A, B)
                load(A)
                saveToChunk(A)
                saveToChunk(B)
            },
            CrashSequence("削除") {
                start(A)
                saveToChunk(A)
                saveToChunk(A)
                breakBlock(A)
                runJobs()
                chunkSave(A)
            },
            CrashSequence("書き込みの失敗") {
                start(A)
                autosave(A)
                failGenerationWrites()
                receive()
                chunkSave(A)
                unload(A)
                failGenerationWrites()
                receive()
                load(A)
                saveToChunk(A)
            },
            // 総量か空きの上限で、世代を書かずに断る（owner.bin は書く。#1285）
            CrashSequence("空きが足りない間のアンロードと読み直し") { refusedUnload({ lowDisk(true) }) { lowDisk(false) } },
            CrashSequence("総量の上限を超えた間のアンロードと読み直し") { refusedUnload({ limitOwner(1) }) { limitOwner(0) } },
            CrashSequence("空きが足りないまま最初の保存") {
                lowDisk(true)
                place(A)
                powerOn(A)
                unloadAndWrite(A)
                load(A)
                unloadAndWrite(A)
                lowDisk(false)
                load(A)
                saveToChunk(A)
            },
            CrashSequence("引き取りの後の保存を断る") {
                start(A)
                saveToChunk(A)
                lowDisk(true)
                carry(A, B)
                unloadAndWrite(B)
                chunkSave(A)
                load(B)
                lowDisk(false)
                saveToChunk(B)
            },
            // 新しいモジュールの最初の世代を、NBT が予約だけ指している間に書く（モジュール → 世代の順が見える）
            CrashSequence("起動してすぐアンロード") {
                place(A)
                powerOn(A)
                unloadAndWrite(A)
                load(A)
            },
            // 新しく置いたモジュールを、どの世代も指さないまま終わる
            CrashSequence("最初の書き込みの失敗") {
                place(A)
                powerOn(A)
                unload(A)
                failGenerationWrites()
                receive()
                load(A)
            },
            CrashSequence("混雑で冷えた起動") {
                start(A)
                unloadAndWrite(A)
                load(A, Transient.BUSY)
                saveToChunk(A)
                unloadAndWrite(A)
                load(A)
            },
            CrashSequence("列挙の失敗で冷えた起動") {
                start(A)
                unloadAndWrite(A)
                load(A, Transient.LISTING)
                saveToChunk(A)
                unloadAndWrite(A)
                load(A)
            },
            CrashSequence("FULLでなくなって戻る（完了の後）") {
                start(A)
                demote(A)
                runJobs()
                receive()
                chunkSave(A)
                promote(A)
                saveToChunk(A)
            },
            CrashSequence("FULLでなくなって戻る（完了の前）") {
                start(A)
                demote(A)
                runJobs()
                promote(A)
                receive()
                saveToChunk(A)
            },
            CrashSequence("FULLでなくなって戻る（書けなかった完了の後）") {
                start(A)
                demote(A)
                failGenerationWrites()
                receive()
                promote(A)
                saveToChunk(A)
            },
            CrashSequence("FULLでなくなって戻る（書けなかった完了の前）") {
                start(A)
                demote(A)
                failGenerationWrites()
                promote(A)
                receive()
                saveToChunk(A)
            },
            CrashSequence("世代の桁の境目", BEFORE_TEN_GENERATIONS) {
                load(A)
                powerOn(A)
                saveToChunk(A)
                saveToChunk(A)
                saveToChunk(A)
                breakBlock(A)
                runJobs()
                chunkSave(A)
            },
            CrashSequence("掃除") {
                start(A)
                start(B)
                powerOff(A)
                powerOn(A)
                runJobs()
                repeat(4) { saveToChunk(A, full = true) }
                vanish(B)
                restart()
                load(A)
                cleanUp()
                saveToChunk(A)
            },
            // 読み込んでいない台の掃除。世代が指すモジュールは、このサーバーで使っていないので、参照だけが守る
            CrashSequence("掃除の後に読み込む") {
                start(A)
                unloadAndWrite(A)
                restart()
                cleanUp()
                load(A)
                saveToChunk(A)
            },
        )

        /** 開き直した先の全部の台を読み込んでから、台ごとに [body] を流す。[evenOff] なら、電源が切れている台にも流す */
        private fun second(
            name: String,
            transient: Transient = Transient.NONE,
            evenOff: Boolean = false,
            body: SaveCrashServer.(MachineOwner) -> Unit,
        ) = CrashSequence(name) {
            val owners = placed
            owners.forEach { load(it, transient) }
            for (owner in owners) if (evenOff || isRunning(owner)) body(owner)
        }

        /** 2 回目の列 */
        internal val SECOND: List<CrashSequence> = listOf(
            second("アンロードの予約だけ") { unload(it) },
            second("書いてからアンロードの予約") {
                saveOnly(it)
                unload(it)
            },
            second("書き込みの失敗と読み直し") {
                unload(it)
                failGenerationWrites()
                receive()
                load(it)
            },
            second("入れ直してアンロードの予約", evenOff = true) {
                powerOff(it)
                powerOn(it)
                runJobs()
                unload(it)
            },
            second("自動保存をNBTに載せる") {
                saveToChunk(it, full = true)
                saveToChunk(it)
            },
            second("空きが足りない間のアンロードと読み直し") {
                lowDisk(true)
                unloadAndWrite(it)
                load(it)
            },
            second("混雑で冷えた起動の後にアンロードの予約", Transient.BUSY) { unload(it) },
            second("列挙の失敗で冷えた起動の後にアンロードの予約", Transient.LISTING) { unload(it) },
            // 読み込む前に壊すので、[second] を使わない
            CrashSequence("世代が壊れてから読み込んでアンロードの予約") {
                val owners = placed
                owners.forEach { damage(it, Damage.NEWEST) }
                owners.forEach { load(it) }
                for (owner in owners) if (isRunning(owner)) unload(owner)
            },
        )
    }
}
