package pro.ikili.kibicomputers.core.runtime.validation

/**
 * 動かせない WASM（とシバン付きのスクリプト）の、画面に出す理由（英語。#1333）。内部の診断の文（例外の message。日本語）とは別に持つ（`docs/design/roots.md` の根 15）。
 * 断る所で、作り手が直せるものにだけ付ける。import の名前などは WASM の中身なので信用せず、[printable] を通す
 */
internal object UserReasons {
    /** 理由の文に入れる名前 1 つの長さの上限（コードポイント） */
    private const val MAX_NAME_CHARS = 80

    private const val MAX_PATH_CHARS = 128

    /** 1 行に入れる理由の長さの上限（名前は [MAX_NAME_CHARS] で切ってあるので、ふつうは届かない） */
    private const val MAX_REASON_CHARS = 240

    const val WASI_P3: String = "WASI 0.3 (p3) is not supported yet"

    const val GC: String = "WasmGC and typed function references are not supported"

    const val UNSUSPENDABLE: String = "it cannot be paused while it waits (e.g. SIMD or tail calls in a function that waits for input)"

    const val NO_START: String = "no _start export (not a command)"

    const val NO_RUN: String = "no wasi:cli/run@0.2 export (not a command)"

    /** 理由が付いていない `NOEXEC`（壊れている・上限を超える、など） */
    const val NOT_RUNNABLE: String = "not a runnable WebAssembly program"

    const val SHEBANG_NUL: String = "the #! line contains a NUL byte"

    const val SHEBANG_NO_INTERPRETER: String = "the #! line has no interpreter"

    const val SHEBANG_NOT_UTF8: String = "the #! line is not valid UTF-8"

    /** シバンの行が [limitBytes] バイトに収まらない */
    fun shebangTooLong(limitBytes: Int): String = "the #! line is too long (limit $limitBytes bytes)"

    fun notAvailable(import: String): String = "import ${printable(import)} is not available on this computer"

    /** 出しているパッケージ・インターフェースに、その関数がない（#1328） */
    fun notInThisVersion(import: String): String = "import ${printable(import)} is not in this version of the mod (the mod may be outdated)"

    fun wrongType(import: String): String = "import ${printable(import)} has the wrong type"

    fun needsRealloc(import: String): String = "import ${printable(import)} needs an exported cabi_realloc"

    /** [name] の版が違う。[supported] はこのコンピューターが出しているもの（ホストの持つ文字列） */
    fun unsupportedVersion(name: String, supported: String): String = "unsupported version ${printable(name)} (this computer has $supported)"

    /** 実行ファイルが [limitBytes] バイトを超える */
    fun tooLarge(limitBytes: Int): String = "the file is too large (limit $limitBytes bytes)"

    /** ゲストの `spawn` の失敗でコンソールに書く 1 行（改行なし） */
    fun consoleLine(path: String, reason: String?): String =
        "kibi: cannot run ${printable(path, MAX_PATH_CHARS)}: ${printable(reason ?: NOT_RUNNABLE, MAX_REASON_CHARS)}"

    /** init を動かせないとき、`kibi: cannot start …` の次の行に書く理由（改行なし。#1387） */
    fun bootLine(reason: String): String = "kibi: ${printable(reason, MAX_REASON_CHARS)}"

    /**
     * 信用できない [text] を画面に出せる形にする: 端末の制御文字・表示の向きを変える書式の文字・行の区切り・対になっていないサロゲートを消し、
     * [max] コードポイントで切る（切ったら `...` を付ける）。長い [text] も、残す分より先は読まない
     */
    fun printable(text: String, max: Int = MAX_NAME_CHARS): String {
        val out = StringBuilder()
        var i = 0
        var count = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            val hidden = when (Character.getType(cp).toByte()) {
                Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true
                else -> false
            }
            if (hidden) continue
            if (count == max) return out.append("...").toString()
            out.appendCodePoint(cp)
            count++
        }
        return out.toString()
    }
}
