package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.core.kernel.process.BundledModules

/**
 * 世代が指すモジュール（#1285）: 元のハッシュと、元のバイト列（`Program` が持つものと同じ配列。書き換えない）。
 *
 * @property sha256 元のバイト列の SHA-256
 * @property bytes 元のバイト列
 */
@ApiStatus.Internal
public class SavedModule(public val sha256: ByteArray, public val bytes: ByteArray) {
    /** [sha256] の16進小文字 */
    public val hex: String = ModuleStore.hex(sha256)

    /** 量の上限（1 台・持ち主・書き込み待ち）に数えるバイト数。同梱のもの（[BundledModules]）は 0（全台で共有し、種類が決まっているため） */
    public val countedBytes: Long = countedBytes(hex) { bytes.size.toLong() }

    override fun toString(): String = "SavedModule($hex, ${bytes.size} bytes)"

    internal companion object {
        /** ハッシュ [hex] のモジュールを数えるバイト数。同梱なら 0、違えば [size] */
        inline fun countedBytes(hex: String, size: () -> Long): Long = if (BundledModules.contains(hex)) 0 else size()
    }
}
