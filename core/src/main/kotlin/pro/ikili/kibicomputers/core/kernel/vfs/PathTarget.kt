package pro.ikili.kibicomputers.core.kernel.vfs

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
         * 基点 [base] から [text] を辿る。ロックを持たない純粋な関数で、基点の取り方とそのエラー（p1 の `BADF`・`NOTDIR`、
         * p2 の descriptor の検査）は層が受け持つ。不正なパス・基点の外に出るパスのエラー（`NOENT`・`NOTCAPABLE` など）は
         * [VfsPath.resolveBeneath] のとおり
         */
        fun resolve(base: VfsPath, text: String): PathTarget {
            val path = VfsPath.resolveBeneath(base, text)
            val last = text.split('/').lastOrNull { it.isNotEmpty() } ?: ""
            return PathTarget(path, VfsPath.hasTrailingSlash(text), last)
        }
    }
}
