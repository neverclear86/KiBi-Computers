package pro.ikili.kibicomputers.neoforge.dev

import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.world.level.block.Blocks
import net.neoforged.neoforge.gametest.GameTestHolder
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate
import pro.ikili.kibicomputers.core.KiBiComputers
import pro.ikili.kibicomputers.core.computer.ComputerStatus
import pro.ikili.kibicomputers.core.persist.AutosaveRotation
import pro.ikili.kibicomputers.core.persist.ColdBootReason
import pro.ikili.kibicomputers.core.persist.MachineIdentity
import pro.ikili.kibicomputers.core.persist.MachineSnapshot
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.SaveReadiness
import pro.ikili.kibicomputers.neoforge.computer.CaseBlockEntity
import pro.ikili.kibicomputers.neoforge.gametest.LoadGameTests
import pro.ikili.kibicomputers.neoforge.gametest.LoadOs
import pro.ikili.kibicomputers.neoforge.gametest.SmokeGameTests
import pro.ikili.kibicomputers.neoforge.gametest.clearRotationWhenDone
import pro.ikili.kibicomputers.neoforge.machine.ServerMachines
import pro.ikili.kibicomputers.neoforge.machine.WorldMachineSaves

/**
 * 保存できない実物の p2 のプロセスが常駐する台の自動保存（#1274）の GameTest。
 * p2 のコマンドの入った起動ディスク（[LoadOs.STANDARD_P2]）が dev のリソースにしかないので、dev ソースセットに置く
 */
@GameTestHolder(KiBiComputers.MOD_ID)
@PrefixGameTestTemplate(false)
object AutosaveP2GameTests {
    private val CASE = BlockPos(1, 1, 1)

    /** `Machine.describeProcesses` の中の、動いている `spin` の pid */
    private val SPIN = Regex("""(\d+):spin=""")

    /**
     * p2 のコマンドをバックグラウンドで動かし続ける台も、自動保存で世代が進み、2 回目は差分になる。写しの中で落とすのは p2 だけで、
     * 元の台では動き続ける。置き直すと sh は 2 回目に書いた状態から続き、p2 だけが落とされたと画面に出る。
     *
     * GameTest のサーバーでは本番の自動保存が切れているので、自前の [AutosaveRotation] を本物の [ServerMachines.autosaveTarget] で回す。
     * [paced] がメインスレッドを眠らせるので、専用のバッチにする
     */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = PACED_TIMEOUT_TICKS, batch = "autosave_p2")
    fun autosaveDropsOnlyTheResidentP2Process(helper: GameTestHelper) {
        LoadGameTests.Layout.placeComputer(helper, CASE, LoadOs.STANDARD_P2)
        val pos = helper.absolutePos(CASE)
        val case = caseAt(helper, pos)
        helper.assertTrue(case.pressPowerButton() == ComputerStatus.RUNNING, "case should run but was ${case.computer}")
        val rotation = AutosaveRotation<CaseBlockEntity>(ServerMachines.saveConfig)
        clearRotationWhenDone(helper, rotation)

        val wait = pacedWait()
        var spin = -1
        var first: MachineIdentity? = null
        var second: MachineIdentity? = null
        helper.startSequence()
            .thenWaitUntil { paced(helper, wait) { assertLine(helper, pos, "$") } }
            .thenExecute { typeLine(helper, pos, "${LoadOs.STANDARD_P2.computeCommand} > /dev/null &") }
            .thenWaitUntil {
                paced(helper, wait) {
                    val machine = case.computer.machine!!
                    val processes = machine.describeProcesses()
                    spin = SPIN.find(processes)?.groupValues?.get(1)?.toInt() ?: -1
                    helper.assertTrue(spin > 0, "the p2 command should be running: $processes")
                    val readiness = machine.saveReadiness()
                    helper.assertTrue(readiness == SaveReadiness.UNSAVEABLE, "only the p2 command should block saving but was $readiness: $processes")
                    helper.assertTrue(screenLines(helper, pos).lastOrNull { it.isNotEmpty() } == "$", "the shell should wait for input")
                }
            }
            .thenExecute { rotation.startCycle(listOf(case)) }
            .thenWaitUntil { paced(helper, wait) { first = autosaved(helper, rotation, case, null) } }
            .thenExecute {
                val snapshot = read(first!!)
                helper.assertTrue(snapshot.deltaBase == null, "the first autosave should be full but was ${snapshot.deltaBase}")
                assertOnlySpinKilled(helper, snapshot, spin)
                // 2 回目の世代にだけ入る状態（シェルの変数。メモリにしかない）
                typeLine(helper, pos, "n=41; echo set")
            }
            .thenWaitUntil { paced(helper, wait) { assertLine(helper, pos, "set") } }
            .thenExecute { rotation.startCycle(listOf(case)) }
            .thenWaitUntil { paced(helper, wait) { second = autosaved(helper, rotation, case, first) } }
            .thenExecute {
                val base = first!!
                val snapshot = read(second!!)
                helper.assertTrue(second.id == base.id, "the id should not change: $base -> $second")
                helper.assertTrue(
                    snapshot.deltaBase?.generation == base.generation,
                    "the second autosave should be a delta against $base but was ${snapshot.deltaBase}",
                )
                assertOnlySpinKilled(helper, snapshot, spin)
                val processes = case.computer.machine!!.describeProcesses()
                helper.assertTrue(SPIN.find(processes)?.groupValues?.get(1) == "$spin", "the p2 command should keep running in the original: $processes")

                // 置き直して、書いた世代から戻す（起動ディスクは onLoad の前に入れる）
                val tag = case.saveWithFullMetadata(helper.level.registryAccess())
                helper.setBlock(CASE, Blocks.AIR)
                LoadGameTests.Layout.placeComputer(helper, CASE, LoadOs.STANDARD_P2)
                caseAt(helper, pos).loadWithComponents(tag, helper.level.registryAccess())
            }
            .thenWaitUntil {
                paced(helper, wait) {
                    val copy = caseAt(helper, pos)
                    helper.assertTrue(
                        copy.lastRestoreOutcome != null && copy.computer.machine?.isRestoring == false && copy.wiring.connectedScreen != null,
                        "the case should finish restoring: ${copy.computer}",
                    )
                }
            }
            .thenExecute {
                val copy = caseAt(helper, pos)
                helper.assertTrue(
                    copy.lastRestoreOutcome == RestoreOutcome.RESTORED && copy.lastRestoreSource?.generation == second!!.generation,
                    "the computer should continue from $second but was ${copy.lastRestoreOutcome} (${copy.lastColdBootCause}) from ${copy.lastRestoreSource}",
                )
                typeLine(helper, pos, "echo \$((n+1))")
            }
            .thenWaitUntil { paced(helper, wait) { assertLine(helper, pos, "42") } }
            .thenExecute {
                val lines = screenLines(helper, pos)
                val notices = lines.filter { "was killed: could not be" in it }
                helper.assertTrue(
                    notices.size == 1 && "spin (pid $spin)" in notices.single(),
                    "the restored console should report only the p2 command: $lines",
                )
                caseAt(helper, pos).pressPowerButton()
                for (p in listOf(CASE, CASE.above(), CASE.south())) helper.setBlock(p, Blocks.AIR)
            }
            .thenSucceed()
    }

    /**
     * [rotation] の周期を 1 tick 進め、[previous] の次の世代がディスクに届いていれば返す（まだなら落とす）。
     * シェルが step の途中で台が飛ばされた周期は、もう 1 周する
     */
    private fun autosaved(
        helper: GameTestHelper,
        rotation: AutosaveRotation<CaseBlockEntity>,
        case: CaseBlockEntity,
        previous: MachineIdentity?,
    ): MachineIdentity {
        if (rotation.isCycleDone && rotation.writtenInCycle == 0) rotation.startCycle(listOf(case))
        rotation.tick(ServerMachines.autosaveTarget)
        val identity = case.identity
        helper.assertTrue(identity != null && identity != previous, "the autosave should write the next generation of $previous: $rotation")
        return identity!!
    }

    private fun read(identity: MachineIdentity): MachineSnapshot =
        WorldMachineSaves.current!!.readGeneration(identity.id, identity.generation).snapshot

    private fun assertOnlySpinKilled(helper: GameTestHelper, snapshot: MachineSnapshot, spin: Int) {
        helper.assertTrue(snapshot.killedPids == listOf(spin), "only the p2 command ($spin) should be killed in the copy: ${snapshot.killedPids}")
        helper.assertTrue(snapshot.coldBootReason == ColdBootReason.NONE, "the copy should not need a cold boot: ${snapshot.coldBootReason}")
    }
}
