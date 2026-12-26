package pro.ikili.kibicomputers.neoforge.client

import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.ComponentUtils
import net.minecraft.util.FormattedCharSequence
import net.minecraft.world.entity.player.Inventory
import pro.ikili.kibicomputers.core.KiBiComputers
import pro.ikili.kibicomputers.core.computer.ComputerError
import pro.ikili.kibicomputers.core.computer.ComputerStatus
import pro.ikili.kibicomputers.core.computer.PartKind
import pro.ikili.kibicomputers.neoforge.computer.CaseMenu

/**
 * ケースの GUI（#121）。部品スロット・電源ボタン・状態の表示。
 *
 * 背景は画像を使わず、ティアのスロットの数に合わせてコードで描く（仮の見た目。正式なデザインは #250）。
 * 空の部品スロットには種類の略号を薄く描き、指すと種類の名前を出す。
 */
class CaseScreen(menu: CaseMenu, playerInventory: Inventory, title: Component) :
    AbstractContainerScreen<CaseMenu>(menu, playerInventory, title) {

    init {
        imageWidth = CaseMenu.IMAGE_WIDTH
        imageHeight = CaseMenu.IMAGE_HEIGHT
        inventoryLabelY = CaseMenu.INVENTORY_LABEL_Y
    }

    override fun init() {
        super.init()
        addRenderableWidget(
            Button.builder(Component.translatable(POWER_KEY)) {
                minecraft?.gameMode?.handleInventoryButtonClick(menu.containerId, CaseMenu.POWER_BUTTON)
            }.bounds(leftPos + POWER_X, topPos + POWER_Y, POWER_WIDTH, 20).build(),
        )
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        super.render(graphics, mouseX, mouseY, partialTick)
        renderTooltip(graphics, mouseX, mouseY)
    }

    override fun renderTooltip(graphics: GuiGraphics, x: Int, y: Int) {
        // 冷えた起動の理由（#1197）・つなげないデバイスの数（#1295）が欄に収まらないときは、指すと全文を出す。
        // 理由は状態の行と合わせた2行、数はその下の1行を指す
        val cut = if (x < leftPos + 8 || x >= leftPos + imageWidth - 8) {
            null
        } else {
            when (y - topPos - CaseMenu.STATUS_Y) {
                in 0 until DEVICES_LINE -> coldBootText()
                in DEVICES_LINE until DEVICES_LINE + LINE_HEIGHT -> devicesText()
                else -> null
            }
        }
        if (cut != null && font.width(cut.string) > STATUS_WIDTH) {
            graphics.renderTooltip(font, font.split(cut, TOOLTIP_WIDTH), x, y)
            return
        }
        val slot = hoveredSlot
        if (menu.carried.isEmpty && slot != null && !slot.hasItem() && slot.index < menu.partSlotCount) {
            graphics.renderTooltip(font, partName(menu.tier.kindOf(slot.index)), x, y)
            return
        }
        super.renderTooltip(graphics, x, y)
    }

    override fun renderBg(graphics: GuiGraphics, partialTick: Float, mouseX: Int, mouseY: Int) {
        val x = leftPos
        val y = topPos
        bevel(graphics, x, y, imageWidth, imageHeight, PANEL, LIGHT, DARK)
        for (slot in menu.slots) {
            bevel(graphics, x + slot.x - 1, y + slot.y - 1, 18, 18, SLOT, DARK, LIGHT)
        }
        // 空の部品スロットの略号（半分の大きさ）
        for (i in 0 until menu.partSlotCount) {
            val slot = menu.slots[i]
            if (slot.hasItem()) continue
            val label = Component.translatable(shortKey(menu.tier.kindOf(i)))
            graphics.pose().pushPose()
            graphics.pose().translate((x + slot.x + 8).toFloat(), (y + slot.y + 6).toFloat(), 0f)
            graphics.pose().scale(0.5f, 0.5f, 1f)
            graphics.drawString(font, label, -font.width(label) / 2, 0, SLOT_LABEL, false)
            graphics.pose().popPose()
        }
        // 状態のランプ
        bevel(graphics, x + 8, y + CaseMenu.STATUS_Y, 8, 8, statusColor(menu.status), DARK, LIGHT)
    }

    override fun renderLabels(graphics: GuiGraphics, mouseX: Int, mouseY: Int) {
        super.renderLabels(graphics, mouseX, mouseY)
        val color = statusTextColor(menu.status)
        val cold = coldBootText()
        if (cold == null) {
            // 2行まで折り返す
            font.split(statusText(), STATUS_WIDTH).take(2).forEachIndexed { i, line ->
                graphics.drawString(font, line, 19, CaseMenu.STATUS_Y + i * LINE_HEIGHT, color, false)
            }
        } else {
            // 冷えた起動で動いているときは、1行目に状態、2行目に理由を出す（#1197）。理由が長くて幅に収まらないときは、
            // 2行目を「…」で切り、全文は状態の欄を指したときの吹き出しに出す（折り返すと理由の行が欄の外に出る）
            val status = statusText()
            graphics.drawString(font, font.split(status, STATUS_WIDTH).firstOrNull() ?: FormattedCharSequence.EMPTY, 19, CaseMenu.STATUS_Y, color, false)
            graphics.drawString(font, fitToWidth(cold), 19, CaseMenu.STATUS_Y + LINE_HEIGHT, color, false)
        }
        // つなげないデバイスがあれば、その下の1行に数を出す（#1295）
        devicesText()?.let { graphics.drawString(font, fitToWidth(it), 19, CaseMenu.STATUS_Y + DEVICES_LINE, LABEL, false) }
    }

    /** [text] を幅 [STATUS_WIDTH] に収める。収まらなければ、末尾を「...」に替える */
    private fun fitToWidth(text: Component): String {
        val full = text.string
        if (font.width(full) <= STATUS_WIDTH) return full
        return font.plainSubstrByWidth(full, STATUS_WIDTH - font.width(ELLIPSIS)) + ELLIPSIS
    }

    /** 状態の行（エラーの理由・足りない部品を含む） */
    private fun statusText(): Component = when (menu.status) {
        ComputerStatus.ERROR -> when (menu.error) {
            ComputerError.MISSING_PARTS ->
                Component.translatable("$PREFIX.error.missing_parts", joined(menu.missingParts.map { partName(it) }))
            ComputerError.CRASHED -> Component.translatable("$PREFIX.error.crashed")
            ComputerError.BOOT_FAILED -> menu.bootFailure
                ?.let { Component.translatable("$PREFIX.error.boot_failed.${it.name.lowercase()}") }
                ?: Component.translatable("$PREFIX.error.boot_failed")
            ComputerError.UNAVAILABLE, null -> Component.translatable("$PREFIX.error.unavailable")
        }
        else -> Component.translatable(statusKey(menu.status))
    }

    /** 冷えた起動で動いているときの、理由の行（#1197）。動いていない・戻せたときは `null` */
    private fun coldBootText(): Component? {
        if (menu.status != ComputerStatus.RUNNING) return null
        val cause = menu.coldBootCause ?: return null
        return Component.translatable("$PREFIX.cold_boot", Component.translatable("$PREFIX.cold_boot.${cause.name.lowercase()}"))
    }

    /** つなげないデバイスの数の行（#1295）。どちらも 0 なら `null`（電源が入っていなければ 0） */
    private fun devicesText(): Component? {
        val reasons = listOf("in_use" to menu.inUseDevices, "over_limit" to menu.overLimitDevices)
            .filter { (_, count) -> count > 0 }
            .map { (reason, count) -> Component.translatable("$PREFIX.devices.$reason", count) }
        if (reasons.isEmpty()) return null
        return Component.translatable("$PREFIX.devices", joined(reasons))
    }

    private companion object {
        const val PREFIX = "gui.${KiBiComputers.MOD_ID}.case"
        const val POWER_KEY = "$PREFIX.power"

        /** 状態の行の幅（ランプの右から右の余白まで） */
        const val STATUS_WIDTH = CaseMenu.IMAGE_WIDTH - 19 - 8
        const val TOOLTIP_WIDTH = 160
        const val ELLIPSIS = "..."

        /** 状態の欄の1行の高さと、数の行の位置（状態の欄の上から） */
        const val LINE_HEIGHT = 9
        const val DEVICES_LINE = LINE_HEIGHT * 2

        const val POWER_X = 124
        const val POWER_Y = 18
        const val POWER_WIDTH = 44

        const val PANEL = 0xFFC6C6C6.toInt()
        const val LIGHT = 0xFFFFFFFF.toInt()
        const val DARK = 0xFF555555.toInt()
        const val SLOT = 0xFF8B8B8B.toInt()
        const val SLOT_LABEL = 0xFF5A5A5A.toInt()
        const val LABEL = 0xFF404040.toInt()

        /** [names] を「, 」でつなぐ */
        fun joined(names: List<Component>): Component = ComponentUtils.formatList(names, Component.literal(", ")) { it }

        fun statusKey(status: ComputerStatus): String = "$PREFIX.status.${status.name.lowercase()}"

        fun partName(kind: PartKind): Component =
            Component.translatable("gui.${KiBiComputers.MOD_ID}.part.${kind.name.lowercase()}")

        fun shortKey(kind: PartKind): String = "gui.${KiBiComputers.MOD_ID}.part.${kind.name.lowercase()}.short"

        fun statusColor(status: ComputerStatus): Int = when (status) {
            ComputerStatus.OFF -> 0xFF3A3A3A.toInt()
            ComputerStatus.RUNNING -> 0xFF3FD13F.toInt()
            ComputerStatus.ERROR -> 0xFFE03A3A.toInt()
            ComputerStatus.NO_POWER -> 0xFFE0C03A.toInt()
        }

        fun statusTextColor(status: ComputerStatus): Int = when (status) {
            ComputerStatus.ERROR -> 0xFFA01010.toInt()
            else -> LABEL
        }

        /** 枠つきの四角。左上を [topLeft]、右下を [bottomRight] の色にして、立体に見せる */
        fun bevel(graphics: GuiGraphics, x: Int, y: Int, w: Int, h: Int, fill: Int, topLeft: Int, bottomRight: Int) {
            graphics.fill(x, y, x + w, y + h, fill)
            graphics.fill(x, y, x + w - 1, y + 1, topLeft)
            graphics.fill(x, y, x + 1, y + h - 1, topLeft)
            graphics.fill(x + 1, y + h - 1, x + w, y + h, bottomRight)
            graphics.fill(x + w - 1, y + 1, x + w, y + h, bottomRight)
        }
    }
}
