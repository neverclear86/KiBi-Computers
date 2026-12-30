package pro.ikili.kibicomputers.core.device

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.api.device.Device
import pro.ikili.kibicomputers.api.device.DeviceContext
import pro.ikili.kibicomputers.api.device.DeviceMethods
import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.core.display.DisplayDevice
import pro.ikili.kibicomputers.core.display.TextBuffer
import pro.ikili.kibicomputers.core.kernel.Machine

/**
 * 画面のデバイス（`kibicomputers:screen`。#65、ADR 0065・0355）。表示デバイス（[DisplayDevice]。#355）を中身に持ち、
 * つないだマシンのコンソールの出力を書く（ADR 0065）。
 *
 * - [DeviceBus] に最初につないだ画面（[DeviceBus.primaryScreen]）が、マシンのコンソールの出力を映す。書くのは `Console`（#1296）で、
 *   このデバイスは書く先（[display]）を持つだけ。マシンのコンソールの大きさは、その画面に合わせる
 * - 端末からの応答（カーソル位置の問い合わせへの答えなど）は、TTY に流す
 * - マシンから外すと、列に残った出力を、その tick の残りの上限まで書く（#381）。画面のブロックが外れたときは、外す前に
 *   [discardOutput] で、もう書かないようにする（接続層が画面の取り外しで呼ぶ。#397）
 *
 * メソッド: `get-size() -> integer, integer`（列・行。直接）。描画（GPU）は #137・#141。
 *
 * スレッド: メインスレッドからつなぐ・外す・呼ぶ。[display] には、そのロックを持って書く（ロックの順は「表示デバイス → カーネル」）。
 *
 * @property display 書き込む表示デバイス
 */
@ApiStatus.Internal
public class ScreenDevice(public val display: DisplayDevice) : Device {
    /** 文字画面（[DisplayDevice.text]）と色数 [maxColors] で、新しい表示デバイスを作る（テスト用） */
    public constructor(screen: TextBuffer, maxColors: Int) : this(DisplayDevice(screen, maxColors))

    override val kind: String get() = DeviceKind.SCREEN

    override val methods: DeviceMethods = DeviceMethods.builder()
        .direct("get-size") { _, _ -> arrayOf(DeviceValue.of(screen.width.toLong()), DeviceValue.of(screen.height.toLong())) }
        .build()

    override fun onAttached(context: DeviceContext) {
        val next = (context as AttachedDevice).machine
        // 前のマシンから外さずにつなぎ替えたら、前のマシンはもうここに書かない
        machine?.takeIf { it !== next }?.console?.abandon(display.consoleSink)
        machine = next
        display.replyTo = next
    }

    override fun onDetached(context: DeviceContext) {
        if (machine !== (context as AttachedDevice).machine) return
        machine = null
        display.replyTo = null
    }

    /** 書き込む文字画面（[DisplayDevice.text]） */
    public val screen: TextBuffer get() = display.text

    /** つないでいるマシン（端末の応答を流す先）。[DeviceBus] につなぐ・外すときに入れ替わる。`null` なら応答を捨てる */
    public var machine: Machine? = null
        private set

    /** この画面には、もうコンソールの出力を書かない（画面が外れて見えなくなるとき。#397）。この後で [DeviceBus.detach] する */
    public fun discardOutput() {
        machine?.console?.abandon(display.consoleSink)
    }

    override fun toString(): String = "ScreenDevice(${screen.width}x${screen.height}, $machine)"
}
