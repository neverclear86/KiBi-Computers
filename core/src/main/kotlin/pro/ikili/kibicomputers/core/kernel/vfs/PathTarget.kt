package pro.ikili.kibicomputers.core.kernel.vfs

import pro.ikili.kibicomputers.core.runtime.HostFuel
import pro.ikili.kibicomputers.core.runtime.HostWork

/**
 * 基点のディレクトリから辿ったパスの先（#1216。p1 の `WasiP1Path` と p2 の `WasiP2Fs` が共有する）。
 *
 * @property path 正規化した絶対パス（基点の下から出ない。[VfsPath.resolveBeneath]）
 * @property trailingSlash 文字列が `/` で終わっていたか（[VfsPath.hasTrailingSlash]）
 * @property lastName 文字列の最後の名前（`.`・`..` を見分けるため。正規化の前）。名前がなければ空
 */
internal class PathTarget(val path: VfsPath, val trailingSlash: Boolean, val lastName: String) {
    /** 最後の名前が `.` か `..` か */
    val lastIsDot: Boolean get() = lastName == "." || lastName == ".."

    companion object {
        /**
         * 基点 [base] から [text] を辿る。段の分の燃料を、解く前に [work] に足す（[addPath]）。ロックは要らず、基点の取り方とそのエラー（p1 の `BADF`・`NOTDIR`、
         * p2 の descriptor の検査）は層が受け持つ。不正なパス・基点の外に出るパスのエラー（`NOENT`・`NOTCAPABLE` など）は
         * [VfsPath.resolveBeneath] のとおり
         */
        fun resolve(base: VfsPath, text: String, work: HostWork): PathTarget {
            work.addPath(base, text)
            val path = VfsPath.resolveBeneath(base, text)
            val last = text.split('/').lastOrNull { it.isNotEmpty() } ?: ""
            return PathTarget(path, VfsPath.hasTrailingSlash(text), last)
        }
    }
}

/**
 * 基点 [base] から文字列 [text] を解く分（[HostFuel.PATH_SEGMENT] × 基点の段と文字列の段）を足す（#1280）。解く前に呼ぶ（断られるパスも払う）。
 * 文字列は [VfsPath.MAX_PATH_BYTES] 文字で頭打ち（それより長いパスは、分けずに断る）
 */
internal fun HostWork.addPath(base: VfsPath, text: String) {
    var segments = base.depth + 1L
    for (i in 0 until minOf(text.length, VfsPath.MAX_PATH_BYTES)) if (text[i] == '/') segments++
    add(segments * HostFuel.PATH_SEGMENT)
}
