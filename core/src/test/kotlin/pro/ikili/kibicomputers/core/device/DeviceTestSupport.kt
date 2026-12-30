package pro.ikili.kibicomputers.core.device

import org.junit.jupiter.api.Assertions.assertEquals
import pro.ikili.kibicomputers.core.display.DisplayDevice
import pro.ikili.kibicomputers.core.kernel.Machine
import pro.ikili.kibicomputers.core.kernel.io.WriteResult
import kotlin.concurrent.withLock

/** テストで使う画面の address */
internal const val SCREEN_ADDRESS: String = "00000000-0000-4000-8000-000000000001"

/** テストで使うキーボードの address */
internal const val KEYBOARD_ADDRESS: String = "00000000-0000-4000-8000-000000000002"

/** テストで使うスピーカーの address */
internal const val SPEAKER_ADDRESS: String = "00000000-0000-4000-8000-000000000003"

/** 画面 [screen] と、あればキーボード [keyboard] を、このマシンにつなぐ（結線と同じ。メインスレッドから呼ぶ） */
internal fun Machine.attachConsole(screen: ScreenDevice, keyboard: KeyboardDevice? = null) {
    devices.attach(SCREEN_ADDRESS, screen)
    if (keyboard != null) devices.attach(KEYBOARD_ADDRESS, keyboard)
}

/** コンソールの TTY に、書き手のいない出力 [text] を積む（書いたプロセスが書けなかった分と同じ。全部入る量にする） */
internal fun Machine.writeTty(text: String) = lock.withLock {
    val bytes = text.toByteArray()
    assertEquals(WriteResult.Bytes(bytes.size), consoleTtyLocked().write(bytes, 0, bytes.size, wakeSink))
}

/** 画面の行（右の空白を除く）。書いている途中を読まないように、表示デバイスのロックを取る */
internal fun DisplayDevice.lines(): List<String> = lock.withLock {
    (0 until text.height).map { y ->
        val sb = StringBuilder()
        for (x in 0 until text.width) sb.appendCodePoint(text.getCodePoint(x, y))
        sb.toString().trimEnd()
    }
}
