package pro.ikili.kibicomputers.neoforge.client

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.math.Axis
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.renderer.LightTexture
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.RenderType
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider
import net.minecraft.network.chat.Style
import net.minecraft.resources.ResourceLocation
import net.minecraft.util.FormattedCharSequence
import net.minecraft.world.phys.Vec3
import net.neoforged.neoforge.network.PacketDistributor
import org.joml.Matrix4f
import pro.ikili.kibicomputers.core.KiBiComputers
import pro.ikili.kibicomputers.core.display.Palette
import pro.ikili.kibicomputers.core.display.PixelBuffer
import pro.ikili.kibicomputers.core.display.ScreenCells
import pro.ikili.kibicomputers.core.display.ScreenDetail
import pro.ikili.kibicomputers.core.display.ScreenLayout
import pro.ikili.kibicomputers.core.display.TextBuffer
import pro.ikili.kibicomputers.neoforge.display.ScreenBlock
import pro.ikili.kibicomputers.neoforge.display.ScreenBlockEntity
import pro.ikili.kibicomputers.neoforge.display.ScreenResyncPayload

/**
 * 画面ブロックの正面に、画面バッファの中身を描く（#139）。
 *
 * 描く順（奥から）: 画面の地（パレットの既定の背景色。正面の枠の内側全体を塗り、中身の外の余白にテクスチャが透けないようにする。#714）→ ピクセル画面（3段目で、使われているときだけ）→ 文字の背景 → 文字。
 * 背景が既定のセル（反転していないもの）は描かず、ピクセル画面が透けて見える。セルの色は `core` の [ScreenCells] で求める（#1299）。
 *
 * 負荷を下げるために、次のことをする。
 * - カメラが画面の裏側にいるときは描かない。
 * - 距離に応じて文字を省く（[ScreenDetail]）。
 * - 背景は同じ色が続くセルを1つの矩形にまとめる（[ScreenCells]）。
 * - ピクセル画面はテクスチャにして、中身が変わったとき（[PixelBuffer.revision]）だけ送り直す。
 */
class ScreenRenderer(context: BlockEntityRendererProvider.Context) : BlockEntityRenderer<ScreenBlockEntity> {
    private val font: Font = context.font

    override fun render(
        be: ScreenBlockEntity,
        partialTick: Float,
        poseStack: PoseStack,
        bufferSource: MultiBufferSource,
        packedLight: Int,
        packedOverlay: Int,
    ) {
        val camera = Minecraft.getInstance().gameRenderer.mainCamera.position
        val detail = ScreenDetail.forDistance(Vec3.atCenterOf(be.blockPos).distanceToSqr(camera))
        if (detail == ScreenDetail.NONE) return
        requestKeyframeIfMissing(be)
        val text = be.text
        val palette = be.display.palette
        val layout = ScreenLayout.fit(text.width, text.height)

        poseStack.pushPose()
        moveToContent(poseStack, be, layout)
        val pose = poseStack.last().pose()
        val w = layout.contentWidth.toFloat()
        val h = layout.contentHeight.toFloat()

        val quads = bufferSource.getBuffer(RenderType.textBackground())
        quad(quads, pose, layout.innerLeft, layout.innerTop, layout.innerRight, layout.innerBottom, Z_BASE, palette.background)
        if (be.hasPixels) be.pixels?.let { drawPixels(be, it, pose, bufferSource, w, h) }
        // 別の描画の種類のバッファを取ると前のバッファは使えなくなるので、取り直す
        val backgrounds = bufferSource.getBuffer(RenderType.textBackground())
        ScreenCells.forEachBackgroundRun(text, palette) { x, y, length, rgb ->
            val x0 = (x * ScreenLayout.CELL_WIDTH).toFloat()
            val y0 = (y * ScreenLayout.CELL_HEIGHT).toFloat()
            quad(backgrounds, pose, x0, y0, x0 + length * ScreenLayout.CELL_WIDTH, y0 + ScreenLayout.CELL_HEIGHT, Z_BACKGROUND, rgb)
        }
        if (detail == ScreenDetail.FULL) drawGlyphs(text, palette, poseStack, bufferSource)
        poseStack.popPose()
    }

    // ブロックの原点から、正面の中身の左上（x は右、y は下、単位はフォントの単位）へ移す
    private fun moveToContent(poseStack: PoseStack, be: ScreenBlockEntity, layout: ScreenLayout) {
        val facing = be.blockState.getValue(ScreenBlock.FACING)
        poseStack.translate(0.5f, 0.5f, 0.5f)
        // 南向きのとき、正面は +z の面で、右が +x
        poseStack.mulPose(Axis.YP.rotationDegrees(-facing.toYRot()))
        poseStack.translate(-0.5f + layout.offsetX, 0.5f - layout.offsetY, 0.5f + FACE_OFFSET)
        poseStack.scale(layout.scale, -layout.scale, layout.scale)
    }

    private fun drawGlyphs(text: TextBuffer, palette: Palette, poseStack: PoseStack, bufferSource: MultiBufferSource) {
        poseStack.pushPose()
        poseStack.translate(0f, 0f, Z_GLYPH)
        val pose = poseStack.last().pose()
        ScreenCells.forEachGlyph(text, palette) { x, y, codePoint, foreground, cells ->
            val glyph = FormattedCharSequence.codepoint(codePoint, STYLE)
            // フォントの文字は幅がまちまちなので、セルの真ん中に置く
            val advance = font.width(glyph)
            val cellWidth = cells * ScreenLayout.CELL_WIDTH
            val gx = x * ScreenLayout.CELL_WIDTH + (cellWidth - (advance - 1)) / 2f
            val gy = (y * ScreenLayout.CELL_HEIGHT).toFloat()
            font.drawInBatch(
                glyph, gx, gy, OPAQUE or foreground, false, pose, bufferSource,
                Font.DisplayMode.POLYGON_OFFSET, 0, LightTexture.FULL_BRIGHT,
            )
        }
        poseStack.popPose()
    }

    private fun drawPixels(
        be: ScreenBlockEntity,
        pixels: PixelBuffer,
        pose: Matrix4f,
        bufferSource: MultiBufferSource,
        w: Float,
        h: Float,
    ) {
        val texture = PixelTexture.forScreen(be, pixels)
        val consumer = bufferSource.getBuffer(RenderType.text(texture.location))
        consumer.addVertex(pose, 0f, 0f, Z_PIXELS).setColor(-1).setUv(0f, 0f).setLight(LightTexture.FULL_BRIGHT)
        consumer.addVertex(pose, 0f, h, Z_PIXELS).setColor(-1).setUv(0f, 1f).setLight(LightTexture.FULL_BRIGHT)
        consumer.addVertex(pose, w, h, Z_PIXELS).setColor(-1).setUv(1f, 1f).setLight(LightTexture.FULL_BRIGHT)
        consumer.addVertex(pose, w, 0f, Z_PIXELS).setColor(-1).setUv(1f, 0f).setLight(LightTexture.FULL_BRIGHT)
    }

    // 文字の四角形と同じ頂点の順（左上・左下・右下・右上）で描く
    private fun quad(consumer: VertexConsumer, pose: Matrix4f, x0: Float, y0: Float, x1: Float, y1: Float, z: Float, rgb: Int) {
        val color = OPAQUE or rgb
        consumer.addVertex(pose, x0, y0, z).setColor(color).setLight(LightTexture.FULL_BRIGHT)
        consumer.addVertex(pose, x0, y1, z).setColor(color).setLight(LightTexture.FULL_BRIGHT)
        consumer.addVertex(pose, x1, y1, z).setColor(color).setLight(LightTexture.FULL_BRIGHT)
        consumer.addVertex(pose, x1, y0, z).setColor(color).setLight(LightTexture.FULL_BRIGHT)
    }

    override fun getViewDistance(): Int = ScreenDetail.COLORS_DISTANCE.toInt()

    // 画面の裏側からは見えないので描かない
    override fun shouldRender(be: ScreenBlockEntity, cameraPos: Vec3): Boolean {
        if (!super.shouldRender(be, cameraPos)) return false
        val facing = be.blockState.getValue(ScreenBlock.FACING)
        val face = Vec3.atCenterOf(be.blockPos).add(facing.stepX * 0.5, 0.0, facing.stepZ * 0.5)
        val toCamera = cameraPos.subtract(face)
        return toCamera.x * facing.stepX + toCamera.z * facing.stepZ > 0
    }

    internal companion object {
        /** 画面に使うフォント（`assets/kibicomputers/font/terminal.json`）。入力 GUI（[KeyboardInputScreen]）も使う。 */
        val FONT: ResourceLocation = ResourceLocation.fromNamespaceAndPath(KiBiComputers.MOD_ID, "terminal")
        val STYLE: Style = Style.EMPTY.withFont(FONT)

        /** 画面を描こうとするたびに呼ぶ。サーバーから中身が届いていない画面は、送り直しをお願いする（#1300）。 */
        fun requestKeyframeIfMissing(be: ScreenBlockEntity) {
            if (!be.takeResyncRequestOnDraw()) return
            val connection = Minecraft.getInstance().connection ?: return
            val payload = ScreenResyncPayload(be.blockPos)
            if (connection.hasChannel(payload)) PacketDistributor.sendToServer(payload)
        }

        private const val OPAQUE = 0xFF000000.toInt()

        // ブロックの面から少し浮かせて、面と重ならないようにする（ブロックの単位）
        private const val FACE_OFFSET = 0.002f

        // 層ごとの手前へのずれ（フォントの単位。scale を掛けるとブロックの単位になる）
        private const val Z_BASE = 0f
        private const val Z_PIXELS = 0.25f
        private const val Z_BACKGROUND = 0.5f
        private const val Z_GLYPH = 0.75f
    }
}
