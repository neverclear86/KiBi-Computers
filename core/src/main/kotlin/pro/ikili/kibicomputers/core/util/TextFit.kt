package pro.ikili.kibicomputers.core.util

import org.jetbrains.annotations.ApiStatus

/**
 * 欄に収めた文。
 *
 * @property lines 描く行（上から順）
 * @property truncated 収まらない分を「...」に替えたか。`true` なら、呼び手は全文を出す手段（指したときの吹き出し）を付ける
 */
@ApiStatus.Internal
public class FittedText(public val lines: List<String>, public val truncated: Boolean)

/**
 * GUI の欄の文を、決まった幅と行の数に収める（#1443。根 21: 切れたことを見せずに消さない）。
 * 文字の幅は描く側のフォントが決めるので、呼び手が渡す。
 */
@ApiStatus.Internal
public object TextFit {
    internal const val ELLIPSIS: String = "..."

    /**
     * [text] を、幅 [maxWidth] の行を最大 [rows] 行に収める。行は空白で折り返し（空白のない長い語は途中で）、
     * 最後の行に入りきらなければ、末尾を [ELLIPSIS] に替える。[width] は文字列の幅
     */
    public fun fit(text: String, rows: Int, maxWidth: Int, width: (String) -> Int): FittedText {
        val lines = ArrayList<String>(rows)
        var rest = text
        while (lines.size < rows - 1 && width(rest) > maxWidth) {
            var end = prefixLength(rest, maxWidth, width)
            if (end == 0) end = Character.charCount(rest.codePointAt(0)) // 1 文字も入らない幅でも、先へ進む
            if (end < rest.length && rest[end] != ' ') {
                val space = rest.lastIndexOf(' ', end - 1)
                if (space > 0) end = space
            }
            lines.add(rest.substring(0, end).trimEnd())
            rest = rest.substring(end).trimStart()
        }
        if (width(rest) <= maxWidth) {
            lines.add(rest)
            return FittedText(lines, false)
        }
        lines.add(rest.substring(0, prefixLength(rest, maxWidth - width(ELLIPSIS), width)) + ELLIPSIS)
        return FittedText(lines, true)
    }

    /** 先頭から幅 [maxWidth] に入る長さ（サロゲートペアは分けない） */
    private fun prefixLength(text: String, maxWidth: Int, width: (String) -> Int): Int {
        var end = 0
        while (end < text.length) {
            val next = end + Character.charCount(text.codePointAt(end))
            if (width(text.substring(0, next)) > maxWidth) break
            end = next
        }
        return end
    }
}
