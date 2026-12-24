package pro.ikili.kibicomputers.core.testing

/** テストのための小さな JSON の読み手（json-from-wast の出力だけを読む） */
internal object TestJson {
    fun parse(text: String): Any? = Reader(text).run { value().also { ws(); require(i == s.length) { "JSON の後ろに余り" } } }

    private class Reader(val s: String) {
        var i = 0

        fun ws() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        fun value(): Any? {
            ws()
            return when (s[i]) {
                '{' -> {
                    i++
                    val m = LinkedHashMap<String, Any?>()
                    ws()
                    if (s[i] == '}') {
                        i++
                        return m
                    }
                    while (true) {
                        ws()
                        val k = string()
                        ws()
                        require(s[i++] == ':')
                        m[k] = value()
                        ws()
                        if (s[i++] == '}') return m
                    }
                    @Suppress("UNREACHABLE_CODE")
                    m
                }
                '[' -> {
                    i++
                    val l = ArrayList<Any?>()
                    ws()
                    if (s[i] == ']') {
                        i++
                        return l
                    }
                    while (true) {
                        l += value()
                        ws()
                        if (s[i++] == ']') return l
                    }
                    @Suppress("UNREACHABLE_CODE")
                    l
                }
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> {
                    val start = i
                    while (i < s.length && (s[i] == '-' || s[i] == '+' || s[i] == '.' || s[i] == 'e' || s[i] == 'E' || s[i].isDigit())) i++
                    s.substring(start, i).toDouble()
                }
            }
        }

        private fun literal(word: String, v: Any?): Any? {
            require(s.startsWith(word, i))
            i += word.length
            return v
        }

        fun string(): String {
            require(s[i++] == '"')
            val sb = StringBuilder()
            while (true) {
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> when (val e = s[i++]) {
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        'r' -> sb.append('\r')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000c')
                        'u' -> {
                            sb.append(s.substring(i, i + 4).toInt(16).toChar())
                            i += 4
                        }
                        else -> sb.append(e)
                    }
                    else -> sb.append(c)
                }
            }
        }
    }
}
