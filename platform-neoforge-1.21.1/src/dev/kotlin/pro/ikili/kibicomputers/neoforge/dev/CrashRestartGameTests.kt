package pro.ikili.kibicomputers.neoforge.dev

import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTestAssertException
import net.minecraft.gametest.framework.GameTestGenerator
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.gametest.framework.TestFunction
import net.minecraft.world.level.ChunkPos
import net.neoforged.neoforge.gametest.GameTestHolder
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate
import pro.ikili.kibicomputers.core.KiBiComputers
import pro.ikili.kibicomputers.core.computer.ComputerStatus
import pro.ikili.kibicomputers.core.input.Key
import pro.ikili.kibicomputers.core.input.KeyboardEvent
import pro.ikili.kibicomputers.core.input.KeyboardEventCodec
import pro.ikili.kibicomputers.core.persist.ColdBootCause
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.neoforge.computer.CaseBlockEntity
import pro.ikili.kibicomputers.neoforge.gametest.LoadGameTests
import pro.ikili.kibicomputers.neoforge.gametest.LoadOs
import pro.ikili.kibicomputers.neoforge.gametest.LoadRun
import pro.ikili.kibicomputers.neoforge.gametest.ReadySave
import pro.ikili.kibicomputers.neoforge.gametest.SmokeGameTests
import pro.ikili.kibicomputers.neoforge.gametest.WallClockWait
import pro.ikili.kibicomputers.neoforge.gametest.saveWhenReady
import pro.ikili.kibicomputers.neoforge.input.KeyboardBlockEntity
import pro.ikili.kibicomputers.neoforge.machine.WorldMachineSaves
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * サーバーを強制終了して開き直す通しの試験（#1264。ステージ1の受け入れのシナリオ S10。#1205 の GameTest から分けた分）。
 * `runCrashRestartTestServer` が、同じワールドで GameTest のサーバーを 2 回起動する（1 回目は `runCrashTestServer`）。
 *
 * 1 回目（`crash`）: 標準 OS の台に行を数えさせ、世代 N を保存してチャンクの NBT をディスクに書く。もう 1 行数えさせて、世代 N+1 の
 * ファイルを置き換える直前にプロセスを落とす。2 回目（`restart`）: 別の JVM でワールドを開き直し、台が世代 N から続くことを確かめる
 * （モジュールは別の JVM で変換し直すので、変換の決定性の確かめも兼ねる）。
 *
 * 1.20.1 は移植（#224）で足す。
 */
@GameTestHolder(KiBiComputers.MOD_ID)
@PrefixGameTestTemplate(false)
object CrashRestartGameTests {
    // 下のシステムプロパティは build.gradle.kts の run の定義が渡す
    private const val PHASE_PROPERTY = "kibicomputers.crashTest.phase"
    private const val CRASH_MARKER_PROPERTY = "kibicomputers.crashTest.crashMarker"
    private const val RESTART_MARKER_PROPERTY = "kibicomputers.crashTest.restartMarker"
    private const val EXIT_CODE_PROPERTY = "kibicomputers.crashTest.exitCode"

    private const val NAMESPACE = "kibicomputers_crash"

    /** 1 回目が台を置く、テストの構造物の中の位置。構造物の位置は起動ごとに変わるので、2 回目へは目印で絶対位置を渡す */
    private val CASE = BlockPos(1, 1, 1)

    /**
     * 2 回目で、世代 N から続く代わりに認める冷えた起動の理由（理由は画面にも出ること）。今の規則では、NBT が指す世代はそろっているので
     * 必ず続くため、空。どの理由も落とすので、別の JVM の変換が一致しない（[ColdBootCause.MODULE_MISMATCH]）のもここで落ちる。
     * 保存の規則を変えてこの場面が冷えた起動になるなら（#1284）、その理由を足す
     */
    private val ACCEPTED_COLD_BOOTS: Set<ColdBootCause> = emptySet()

    /**
     * 入力の行を数える。数はシェルの変数で、メモリの状態からしか続きが出ない。次の行は `ready` が出てから打つ
     * （コマンドの行と同じ tick に打つと、シェルの行の編集に取られて `read` に届かない）
     */
    private const val COUNT_LINES = "n=0; echo ready; while read line; do n=\$((n+1)); echo \"line \$n: \$line\"; done"

    /** 待ちの上限（壁時計）。GameTest のサーバーは tick の間で待たないので、tick の数では打ち切らない（[WallClockWait]） */
    private const val WAIT_LIMIT_MILLIS = 300_000L
    private const val WAIT_STEP_MILLIS = 10L

    /** [WAIT_LIMIT_MILLIS] / [WAIT_STEP_MILLIS] より十分大きくして、壁時計の上限が先に来るようにする */
    private const val TIMEOUT_TICKS = 100_000

    @JvmStatic
    @GameTestGenerator
    fun crashRestartTests(): Collection<TestFunction> {
        val phase = System.getProperty(PHASE_PROPERTY) ?: return emptyList()
        val body: (GameTestHelper) -> Unit = when (phase) {
            "crash" -> ::crash
            "restart" -> ::restart
            else -> error("unknown $PHASE_PROPERTY: $phase")
        }
        return listOf(
            TestFunction(
                "${NAMESPACE}_$phase", "crashrestartgametests.$phase", "$NAMESPACE:${SmokeGameTests.EMPTY}", TIMEOUT_TICKS, 0, true,
            ) { body(it) },
        )
    }

    private fun crash(helper: GameTestHelper) {
        val marker = pathProperty(CRASH_MARKER_PROPERTY)
        val exitCode = System.getProperty(EXIT_CODE_PROPERTY).toInt()
        LoadGameTests.Layout.placeComputer(helper, CASE, LoadOs.STANDARD)
        val pos = helper.absolutePos(CASE)
        val case = caseAt(helper, pos)
        helper.assertTrue(case.pressPowerButton() == ComputerStatus.RUNNING, "case should run but was ${case.computer}")

        val wait = WallClockWait(WAIT_LIMIT_MILLIS, WAIT_STEP_MILLIS)
        val first = ReadySave()
        val second = ReadySave()
        helper.startSequence()
            .thenWaitUntil { paced(helper, wait) { assertLine(helper, pos, "$") } }
            .thenExecute { typeLine(helper, pos, COUNT_LINES) }
            .thenWaitUntil { paced(helper, wait) { assertLine(helper, pos, "ready") } }
            .thenExecute { typeLine(helper, pos, "a") }
            .thenWaitUntil { paced(helper, wait) { assertLine(helper, pos, "line 1: a") } }
            .thenWaitUntil { paced(helper, wait) { saveWhenReady(helper, case, first) } }
            .thenExecute {
                first.take(helper)
                // 世代 N を指すチャンクの NBT を、ディスクまで書く（flush）
                helper.level.server.saveAllChunks(true, true, true)
                typeLine(helper, pos, "b")
            }
            .thenWaitUntil { paced(helper, wait) { assertLine(helper, pos, "line 2: b") } }
            .thenExecute { haltBeforeNextGeneration(helper, case, marker, exitCode) }
            .thenWaitUntil { paced(helper, wait) { saveWhenReady(helper, case, second) } }
            .thenExecute { helper.fail("the process should have halted before renaming the next generation (writes=${second.writes})") }
    }

    /** 次の世代のファイルを置き換える直前に、目印を残してプロセスを落とすようにする */
    private fun haltBeforeNextGeneration(helper: GameTestHelper, case: CaseBlockEntity, marker: Path, exitCode: Int) {
        val pos = case.blockPos
        val store = WorldMachineSaves.current!!
        val saved = case.identity
        helper.assertTrue(saved != null, "the case should have saved an identity")
        val next = store.generationFile(saved!!.id, saved.generation + 1)
        store.beforeRename = { file ->
            if (file == next) {
                Files.writeString(marker, "${saved.id} ${saved.generation} ${pos.asLong()}")
                // 停止の手順もシャットダウンフックも走らせない（強制終了と同じ）
                Runtime.getRuntime().halt(exitCode)
            }
        }
    }

    private fun restart(helper: GameTestHelper) {
        val (rawId, rawGeneration, rawPos) = Files.readString(pathProperty(CRASH_MARKER_PROPERTY)).split(' ')
        val id = UUID.fromString(rawId)
        val generation = rawGeneration.toLong()
        val pos = BlockPos.of(rawPos.toLong())
        // 1 回目は狙った位置で落ちた: 世代 N はあり、N+1 は tmp のまま
        val store = WorldMachineSaves.current!!
        val next = store.generationFile(id, generation + 1)
        helper.assertTrue(Files.exists(store.generationFile(id, generation)), "generation $generation of $id should be on disk")
        helper.assertTrue(
            !Files.exists(next) && Files.exists(next.resolveSibling("${next.fileName}.tmp")),
            "the first run should have halted before renaming generation ${generation + 1} of $id",
        )
        // 台のチャンクを読み込む（台があれば onLoad から復元が始まる）
        val chunk = ChunkPos(pos)
        helper.level.setChunkForced(chunk.x, chunk.z, true)

        val wait = WallClockWait(WAIT_LIMIT_MILLIS, WAIT_STEP_MILLIS)
        var expectedLine = ""
        helper.startSequence()
            .thenWaitUntil {
                paced(helper, wait) {
                    val case = caseAt(helper, pos)
                    helper.assertTrue(
                        case.lastRestoreOutcome != null && case.computer.machine?.isRestoring == false,
                        "the case should finish restoring: starts=${case.restoreStarts}, ${case.computer}",
                    )
                }
            }
            .thenExecute {
                val case = caseAt(helper, pos)
                val source = case.lastRestoreSource
                val cause = case.lastColdBootCause
                if (case.lastRestoreOutcome == RestoreOutcome.RESTORED) {
                    helper.assertTrue(
                        source != null && source.id == id && source.generation == generation,
                        "the computer should continue from generation $generation of $id but restored from $source",
                    )
                    expectedLine = "line 2: c"
                    typeLine(helper, pos, "c")
                } else {
                    helper.assertTrue(
                        cause != null && cause in ACCEPTED_COLD_BOOTS,
                        "the computer should continue from generation $generation of $id but was ${case.lastRestoreOutcome} ($cause)",
                    )
                    expectedLine = cause!!.consoleNotice
                }
            }
            .thenWaitUntil { paced(helper, wait) { assertLine(helper, pos, expectedLine) } }
            .thenExecute { Files.writeString(pathProperty(RESTART_MARKER_PROPERTY), expectedLine) }
            .thenSucceed()
    }

    private fun pathProperty(name: String): Path = Path.of(System.getProperty(name))

    private fun caseAt(helper: GameTestHelper, pos: BlockPos): CaseBlockEntity {
        val case = helper.level.getBlockEntity(pos) as? CaseBlockEntity
        helper.assertTrue(case != null, "there should be a case at $pos")
        return case!!
    }

    /** [casePos] の台のキーボード（[LoadGameTests.Layout] の置き方で、ケースの南）から 1 行打つ */
    private fun typeLine(helper: GameTestHelper, casePos: BlockPos, line: String) {
        val keyboard = helper.level.getBlockEntity(casePos.south()) as KeyboardBlockEntity
        val events = listOf(KeyboardEvent.Text(line), KeyboardEvent.KeyDown(Key.ENTER, 0, false))
        for (packet in KeyboardEventCodec.encode(events)) {
            helper.assertTrue(keyboard.receive(UUID(0, 1), packet) == 2, "keyboard should accept the input")
        }
    }

    /** [casePos] の台の画面に [expected] の行が出ている */
    private fun assertLine(helper: GameTestHelper, casePos: BlockPos, expected: String) {
        val lines = caseAt(helper, casePos).wiring.connectedScreen?.let { LoadRun.lines(it.text) }.orEmpty()
        helper.assertTrue(expected in lines, "the screen should show \"$expected\": $lines")
    }

    /**
     * [check] が落ちた tick は少し眠り、待ちを壁時計で数える。上限を過ぎたらテストを落とす。
     * `thenWaitUntil` は検査の例外を飲み込んで次の tick も回すので、投げるだけでは落ちない。
     * 落としたあとも例外は投げて、後ろの段に進ませない
     */
    private inline fun paced(helper: GameTestHelper, wait: WallClockWait, check: () -> Unit) {
        try {
            check()
        } catch (e: GameTestAssertException) {
            if (!wait.pace()) helper.testInfo.fail(GameTestAssertException("waited $wait: ${e.message}"))
            throw e
        }
    }
}
