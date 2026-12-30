package pro.ikili.kibicomputers.core.kernel.process

import pro.ikili.kibicomputers.core.kernel.vfs.DirEntry

/**
 * p2 の `read-directory-entry` の先読み（#1280）。1 件ごとにディレクトリ全体を読み直さないよう、続きの [LIMIT] 件までを持つ。
 *
 * プロセスに 1 つだけで（[ProcessContext.directoryReadAhead]）、別の stream が読めば入れ替わる。stream ごとに持つと、stream の数だけ
 * 中身の写しがホストのヒープに留まるため。保存しない（stream は最後に返した名前を持つので、なくても続きから読める）
 *
 * @property owner 読んだ stream の実体（rep の番号は使い回されるので、`===` で見分ける）
 * @property end [entries] がディレクトリの終わりまであるか
 */
internal class DirectoryReadAhead(val owner: HostResourceEntry, private val entries: List<DirEntry>, val end: Boolean) {
    private var next = 0

    /** まだ返していないものがあるか */
    val hasNext: Boolean get() = next < entries.size

    /** 次の 1 件。なければ `null` */
    fun poll(): DirEntry? = entries.getOrNull(next)?.also { next++ }

    companion object {
        /** 1 回に先読みする件数 */
        const val LIMIT: Int = 256
    }
}
