package pro.ikili.kibicomputers.neoforge.gametest

import com.mojang.authlib.GameProfile
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.contents.TranslatableContents
import net.minecraft.server.level.ClientInformation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.neoforged.neoforge.gametest.GameTestHolder
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate
import pro.ikili.kibicomputers.core.KiBiComputers
import pro.ikili.kibicomputers.neoforge.machine.ServerMachines
import java.util.UUID

/** ワールドのディスクの空きの知らせ（#1285）。判定は core の `DiskSpaceGuardTest`・`SaveModulesAndLimitsTest` が確かめる */
@GameTestHolder(KiBiComputers.MOD_ID)
@PrefixGameTestTemplate(false)
object DiskSpaceGameTests {
    /** チャットを拾うだけのプレイヤー（サーバーには入れない） */
    private class Listener(level: ServerLevel, name: String, private val op: Boolean) :
        ServerPlayer(level.server, level, GameProfile(UUID.randomUUID(), name), ClientInformation.createDefault()) {
        val keys = ArrayList<String>()

        override fun hasPermissions(permissionLevel: Int): Boolean = op

        override fun sendSystemMessage(component: Component) {
            (component.contents as? TranslatableContents)?.let { keys += it.key }
        }
    }

    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY)
    fun lowDiskIsAnnouncedToOperatorsOnly(helper: GameTestHelper) {
        val op = Listener(helper.level, "DiskOp", op = true)
        val other = Listener(helper.level, "DiskPlayer", op = false)
        ServerMachines.announceDiskSpace(listOf(op, other), low = true)
        ServerMachines.announceDiskSpace(listOf(op, other), low = false)
        helper.assertTrue(op.keys == listOf(ServerMachines.LOW_DISK_KEY, ServerMachines.DISK_RECOVERED_KEY), "the operator should be told: ${op.keys}")
        helper.assertTrue(other.keys.isEmpty(), "other players should not be told: ${other.keys}")
        helper.succeed()
    }
}
