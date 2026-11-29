package pro.ikili.kibicomputers.core.runtime.validation

import pro.ikili.kibicomputers.core.runtime.WasmLoadException

/**
 * Endive 1.2.0 の parse（`Parser.parse`。検証の前）の中の、型の解決（`ValType.resolve`）の手間の見積もり（#1042）。
 *
 * Endive の parse は、具体的な型への参照（`(ref null? $t)`。型の番号が 0 以上の長い形）を読むたびに `ValType.resolve` を呼び、
 * 参照先の `SubType.hashCode()` を取り直す（覚えない）。struct ならフィールドの数、関数の型なら引数と戻り値の数に比例するので、
 * 「型の大きさ × 具体的な型への参照の数」の手間が、途中で止められない parse の中にかかる（読み込み 1 回で、構造の確認・燃料の計測コードの挿入・
 * 待機点への変換・ランタイムの読み込みと、parse は 4 回ほど走る）。Endive 1.2.0 の `Parser.java` で `resolve` が起きる場所は、次で全部:
 *
 * - 型のセクション: 関数の型の引数と戻り値、array の要素、struct のフィールドの全部（`parseTypeSection` の解決の段）
 * - import の table と global の型
 * - table の型（初期値つき・なし）
 * - global の型
 * - 要素セグメントの型（flag 5・6・7。1 セグメントに 1 回）
 * - 関数の本体のローカルの宣言（組 1 つに 1 回。個数 0 の組も）
 *
 * 命令の parse（ブロックの型・型つきの `select`・`ref.null` など）は型の番号を読むだけで、resolve しない（検証とコンパイルの分は
 * 構造の確認の GC の検証の手間（`ModulePrescan.checkGcWork`）と [CompileWork] が数える）。
 *
 * ここでは Endive の parse より前に、バイト列を自前で読んで（型のセクションは 2 回。1 回目で型ごとの大きさを、2 回目で型のセクションの中の参照を数える）、
 * 具体的な型への参照 1 つを「[RESOLVE_BASE] + struct のフィールド 1 つ [RESOLVE_FIELD]（関数の型の引数・戻り値 1 つ [RESOLVE_PARAM]、array は 0）」で
 * 数える（単位は [CompileWork] と同じで、温まった JVM でだいたい 1 ナノ秒。測った値は [ModuleLimits.maxTypeResolveWork]）。読む手間はバイト数に比例する。
 * 型の番号の読み方は Endive と同じ（型のコードは `readVarUInt32`、ヒープの型は `readVarSInt32`。どちらも最短でない符号化を受ける）。
 * 負の番号（抽象の型）と、型の数以上の番号（Endive がその場で `unknown type` で止まる）は 0 と数える。型のセクションより前の参照も
 * 0（Endive は空の型の表で解決して止まる）。
 *
 * global と要素セグメントは、型の後ろに定数式があるので、定数式に使える命令（`*.const`・`v128.const`・`ref.null`・`ref.func`・`global.get`・
 * 拡張定数の加減乗・`struct.new*`・`array.new*`・`array.new_fixed`・`any.convert_extern`・`extern.convert_any`・`ref.i31`）を読み飛ばす。
 * 知らない命令や読めないところがあれば、そのセクションの残りの項目（import・table・global・要素セグメント）の全部を、いちばん重い型への参照 1 つと
 * 数える（項目 1 つの resolve は 1 回までなので、多めの見積もりになる。正しいモジュールは正確に数え、定数式の正しくないモジュールの
 * 断る理由は、今までどおりランタイムの検証のものになる）。関数の本体のローカルの宣言が読めなければ、
 * コードのセクションの残りのバイト数の半分（参照 1 つは 2 バイト以上）を同じく数えて止める（Endive 1.2.0 の `parseCodeSectionLocalTypes` は
 * セクション全体のバッファで読み、本体の大きさで区切らないので、宣言がはみ出せば後ろの本体の分も resolve する。本体の残りだけでは少なめになる）。
 *
 * 結果はバイト列だけで決まる（時間で分岐しない）。数えに使う表は呼び出しの中のローカルで、残さない。
 * Endive を上げたら `Parser.java` の `.resolve(` を grep し直し、この一覧と ADR 0048 の表を直す。
 */
internal object TypeResolveWork {
    private const val SEC_TYPE = 1
    private const val SEC_IMPORT = 2
    private const val SEC_TABLE = 4
    private const val SEC_GLOBAL = 6
    private const val SEC_ELEMENT = 9
    private const val SEC_CODE = 10

    /** 具体的な型への参照 1 つの、型の大きさによらない分（[CompileWork.RESOLVE_BASE] と同じ） */
    const val RESOLVE_BASE: Long = CompileWork.RESOLVE_BASE

    /** 参照先の struct のフィールド 1 つの手間（`Arrays.hashCode` のフィールドの `Objects.hash`。[CompileWork.RESOLVE_FIELD] と同じ。parse の中で測ると 1 つ約 18 ns（1 単位約 0.9 ns）） */
    const val RESOLVE_FIELD: Long = CompileWork.RESOLVE_FIELD

    /**
     * 参照先の関数の型の引数・戻り値 1 つの手間（`List.hashCode`）。parse の中で測ると 1 つ約 5 ns で、[CompileWork.RESOLVE_PARAM]（3）の
     * ままでは 1 単位が約 1.7 ns になるので、1 単位がだいたい 1 ns になるように大きくした
     */
    const val RESOLVE_PARAM: Long = 6

    /** 型のセクションを読めない（Endive も読めずに止まるので、手間はかからない） */
    const val UNREADABLE_TYPES: Long = -1

    /**
     * [bytes]（WASM のコアモジュール）を Endive が parse するときの型の解決の手間を数える。[max] を超えたところで数えるのをやめ、超えた値を返す。
     * 型のセクションを読めなければ [UNREADABLE_TYPES]
     */
    fun estimate(bytes: ByteArray, max: Long = Long.MAX_VALUE): Long {
        val counter = Counter(max)
        try {
            scan(bytes, counter)
        } catch (e: Exceeded) {
            return counter.work
        } catch (e: UnreadableTypes) {
            return UNREADABLE_TYPES
        }
        return counter.work
    }

    /**
     * [bytes] の見積もりが [max] を超えれば断る。[stage] は、どの段のバイト列か（元のバイト列なら空。待機点への変換の後なら、その旨）を
     * メッセージに足す
     */
    @Throws(WasmLoadException::class)
    fun check(bytes: ByteArray, max: Long, stage: String = "") {
        val work = estimate(bytes, max)
        val at = if (stage.isEmpty()) "" else "（$stage）"
        if (work == UNREADABLE_TYPES) {
            throw WasmLoadException("WASM の構造が上限を超える、または壊れている: 型のセクションを読めない$at")
        }
        if (work > max) {
            throw WasmLoadException(
                "WASM の構造が上限を超える、または壊れている: parse の中の型の解決の手間（具体的な型への参照の数 × 参照先の型の大きさ）が" +
                    "上限 $max を超える$at",
            )
        }
    }

    private fun scan(bytes: ByteArray, c: Counter) {
        if (bytes.size < 8) return
        val r = Reader(bytes, 8, bytes.size)
        while (r.pos < r.end) {
            val id: Int
            val size: Long
            try {
                id = r.u8()
                size = r.u32()
            } catch (e: Malformed) {
                return // Endive もセクションの頭を読めずに止まる
            }
            if (size > r.end - r.pos) return // Endive も読めずに止まる
            val s = Reader(bytes, r.pos, r.pos + size.toInt())
            r.pos = s.end
            when (id) {
                SEC_TYPE -> types(s, c)
                SEC_IMPORT -> items(s, c) { imp(s, c) }
                SEC_TABLE -> items(s, c) { table(s, c) }
                SEC_GLOBAL -> items(s, c) {
                    s.valType(c)
                    s.u8() // 可変か
                    s.constExpr()
                }
                SEC_ELEMENT -> items(s, c) { element(s, c) }
                SEC_CODE -> code(s, c)
                else -> Unit
            }
        }
    }

    /**
     * 型のセクション。1 回目で平らな番号ごとの重み（参照 1 つの手間）を作り、2 回目で型の中の参照を数える
     * （前方の参照もあるので、大きさを全部知ってから数える）
     */
    private fun types(s: Reader, c: Counter) {
        val start = s.pos
        val weights = try {
            typeSection(s, null).toArray()
        } catch (e: Malformed) {
            throw UnreadableTypes()
        }
        c.weights = weights
        c.maxWeight = weights.maxOrNull() ?: 0L
        s.pos = start
        typeSection(s, c)
    }

    /** 型のセクションを読み、重みを返す。[c] があれば、型の中の具体的な型への参照を数える（重みは前の回のもの） */
    private fun typeSection(s: Reader, c: Counter?): LongList {
        val weights = LongList()
        fun field() {
            val code = s.u32()
            if (code != 0x78L && code != 0x77L) s.valTypeFrom(code, c) // i8・i16 でなければ値の型
            s.u8() // 可変か
        }
        fun subType(head: Long) {
            var form = head
            if (form == 0x50L || form == 0x4FL) {
                val supers = s.u32()
                for (i in 0 until supers) s.u32()
                form = s.u32()
            }
            when (form) {
                0x5EL -> {
                    field()
                    weights.add(RESOLVE_BASE)
                }
                0x5FL -> {
                    val n = s.u32()
                    for (i in 0 until n) field()
                    weights.add(RESOLVE_BASE + RESOLVE_FIELD * n)
                }
                0x60L -> {
                    val params = s.u32()
                    for (i in 0 until params) s.valType(c)
                    val returns = s.u32()
                    for (i in 0 until returns) s.valType(c)
                    weights.add(RESOLVE_BASE + RESOLVE_PARAM * (params + returns))
                }
                else -> throw Malformed()
            }
        }
        val groups = s.u32()
        for (g in 0 until groups) {
            val head = s.u32()
            if (head == 0x4EL) {
                val n = s.u32()
                for (i in 0 until n) subType(s.u32())
            } else {
                subType(head)
            }
        }
        return weights
    }

    /**
     * 項目の並びのセクション（項目 1 つの resolve は 1 回まで）。読めないところがあれば、残りの項目（読めなかった項目を含む）を、
     * いちばん重い型への参照 1 つずつと数える
     */
    private inline fun items(s: Reader, c: Counter, item: () -> Unit) {
        val n = try {
            s.u32()
        } catch (e: Malformed) {
            return
        }
        var i = 0L
        try {
            while (i < n) {
                item()
                i++
            }
        } catch (e: Malformed) {
            c.addTimes(n - i, c.maxWeight)
        }
    }

    private fun imp(s: Reader, c: Counter) {
        s.skip(s.u32()) // モジュールの名前
        s.skip(s.u32()) // 名前
        when (s.u8()) {
            0x00 -> s.u32() // 関数: 型の番号
            0x01 -> { // table: 値の型と limits
                s.valType(c)
                when (s.u8()) {
                    0x00 -> s.u32()
                    0x01, 0x03 -> {
                        s.u32()
                        s.u32()
                    }
                    else -> throw Malformed()
                }
            }
            0x02 -> memoryLimits(s)
            0x03 -> { // global: 値の型と可変か
                s.valType(c)
                s.u8()
            }
            0x04 -> { // タグ: 属性と型の番号
                s.u8()
                s.u32()
            }
            else -> throw Malformed()
        }
    }

    private fun memoryLimits(s: Reader) {
        when (s.u8()) {
            0x00 -> s.u32()
            0x01, 0x03 -> {
                s.u32()
                s.u32()
            }
            else -> throw Malformed()
        }
    }

    private fun table(s: Reader, c: Counter) {
        val head = s.u32()
        val withInit = head == 0x40L
        if (withInit) {
            if (s.u32() != 0L) throw Malformed()
            s.valType(c)
        } else {
            s.valTypeFrom(head, c)
        }
        when (s.u8()) {
            0x00 -> s.u32()
            0x01 -> {
                s.u32()
                s.u32()
            }
            else -> throw Malformed()
        }
        if (withInit) s.constExpr()
    }

    /**
     * 要素セグメント 1 つ。読み方は Endive の `parseSingleElement` と同じ。
     * flags は u32 で読み、下位 3 ビットだけで分岐する（Endive と同じく、8 以上の値も断らない）
     */
    private fun element(s: Reader, c: Counter) {
        val f = (s.u32() and 7L).toInt()
        val active = f and 1 == 0
        val hasTableIdx = active && f and 2 != 0
        val alwaysFuncRef = active && !hasTableIdx
        val exprInit = f and 4 != 0
        if (active) {
            if (hasTableIdx) s.u32()
            s.constExpr()
        }
        if (!alwaysFuncRef) {
            if (exprInit) s.valType(c) else s.u32() // 参照の型か、要素の種類
        }
        val n = s.u32()
        for (i in 0 until n) if (exprInit) s.constExpr() else s.u32()
    }

    /** 関数の本体のローカルの宣言。組 1 つに 1 回 resolve する（個数 0 の組も）。読めなければ、セクションの残りの半分を数えて止める */
    private fun code(s: Reader, c: Counter) {
        val n = try {
            s.u32()
        } catch (e: Malformed) {
            return
        }
        for (i in 0 until n) {
            val size: Long
            try {
                size = s.u32()
            } catch (e: Malformed) {
                c.addTimes(halfOf(s.end - s.pos), c.maxWeight)
                return
            }
            if (size > s.end - s.pos) {
                c.addTimes(halfOf(s.end - s.pos), c.maxWeight)
                return
            }
            val body = Reader(s.bytes, s.pos, s.pos + size.toInt())
            s.pos = body.end
            try {
                val groups = body.u32()
                for (g in 0 until groups) {
                    body.u32()
                    body.valType(c)
                }
            } catch (e: Malformed) {
                // Endive 1.2.0 の `parseCodeSectionLocalTypes` はセクション全体のバッファで読み、本体の大きさで区切らないので、
                // 宣言が後ろの本体やセクションの残りにはみ出すと、その分も resolve する。本体の残りでなく、セクションの残りの半分を数えて止める
                // （後ろの本体の分も含むので、多めの見積もりになる）
                c.addTimes(halfOf(s.end - body.pos), c.maxWeight)
                return
            }
        }
    }

    /** 残り [bytes] バイトに置ける、具体的な型への参照の数の上限（参照 1 つは 2 バイト以上）。読めなかった項目の分の 1 つを足す */
    private fun halfOf(bytes: Int): Long = bytes / 2L + 1

    /** 数えた手間。[max] を超えたら [Exceeded] で止める（桁あふれさせない） */
    private class Counter(val max: Long) {
        var work = 0L
        var weights: LongArray? = null
        var maxWeight = 0L

        fun add(n: Long) {
            if (n > max - work) {
                work = if (max == Long.MAX_VALUE) Long.MAX_VALUE else max + 1
                throw Exceeded()
            }
            work += n
        }

        fun addTimes(times: Long, each: Long) {
            if (times <= 0 || each <= 0) return
            if (times > (max - work) / each) {
                work = if (max == Long.MAX_VALUE) Long.MAX_VALUE else max + 1
                throw Exceeded()
            }
            work += times * each
        }

        /** ヒープの型 [heap]（0x63・0x64 の後ろの番号）の参照を、Endive が resolve するときの手間を足す。型の表の外と負の番号は 0 */
        fun ref(heap: Long) {
            val w = weights ?: return
            if (heap in 0 until w.size) add(w[heap.toInt()])
        }
    }

    private class Exceeded : RuntimeException(null, null, false, false)

    private class Malformed : RuntimeException(null, null, false, false)

    private class UnreadableTypes : RuntimeException(null, null, false, false)

    /** 伸びる [Long] の並び（型の数は前もって分からない。rec グループの中の型も 1 つずつ） */
    private class LongList {
        private var a = LongArray(16)
        var size = 0
            private set

        fun add(v: Long) {
            if (size == a.size) a = a.copyOf(a.size * 2)
            a[size++] = v
        }

        fun toArray(): LongArray = a.copyOf(size)
    }

    /** [bytes] の [pos]〜[end] を読む。読めなければ [Malformed] */
    private class Reader(val bytes: ByteArray, var pos: Int, val end: Int) {
        fun u8(): Int {
            if (pos >= end) throw Malformed()
            return bytes[pos++].toInt() and 0xff
        }

        fun skip(n: Long) {
            if (n > end - pos) throw Malformed()
            pos += n.toInt()
        }

        /** Endive の `readVarUInt32`: 最大 5 バイト（最短でない符号化も受ける）で、32 ビットに収まる */
        fun u32(): Long {
            var result = 0L
            var shift = 0
            var i = 0
            while (true) {
                i++
                val b = u8()
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) break
                if (i >= 5) throw Malformed()
                shift += 7
            }
            if (result > 0xffff_ffffL) throw Malformed()
            return result
        }

        /** Endive の `readVarSInt32`: 最大 5 バイトで、符号を広げ、int の範囲の外は読めない */
        fun s32(): Long {
            var result = 0L
            var shift = 0
            var i = 0
            var b: Int
            do {
                i++
                b = u8()
                if (b and 0x80 != 0 && i >= 5) throw Malformed()
                result = result or ((b and 0x7f).toLong() shl shift)
                shift += 7
            } while (b and 0x80 != 0)
            if (b and 0x40 != 0) result = result or -(1L shl shift)
            if (result < Int.MIN_VALUE || result > Int.MAX_VALUE) throw Malformed()
            return result
        }

        /** 符号つき LEB128 を最大 [maxBytes] バイトまで読み飛ばす */
        fun skipLeb(maxBytes: Int) {
            var i = 0
            while (u8() and 0x80 != 0) {
                if (++i >= maxBytes) throw Malformed()
            }
        }

        /** 値の型を読み、具体的な型への参照なら [c] に数える */
        fun valType(c: Counter?) = valTypeFrom(u32(), c)

        /** 型のコード [code] を読んだあとの、値の型の残り。0x63・0x64 のときだけヒープの型が付く */
        fun valTypeFrom(code: Long, c: Counter?) {
            if (code == 0x63L || code == 0x64L) {
                val heap = s32()
                c?.ref(heap)
            }
        }

        /** 定数式を、最初の `end` まで読み飛ばす（Endive の `parseExpression` と同じく、入れ子を見ない）。知らない命令は [Malformed] */
        fun constExpr() {
            while (true) {
                when (u8()) {
                    0x0B -> return
                    0x41 -> skipLeb(5) // i32.const
                    0x42 -> skipLeb(10) // i64.const
                    0x43 -> skip(4) // f32.const
                    0x44 -> skip(8) // f64.const
                    0xD0 -> s32() // ref.null
                    0xD2, 0x23 -> u32() // ref.func・global.get
                    0x6A, 0x6B, 0x6C, 0x7C, 0x7D, 0x7E -> Unit // 拡張定数の加減乗
                    0xFB -> when (u32()) {
                        0L, 1L, 6L, 7L -> u32() // struct.new・struct.new_default・array.new・array.new_default
                        8L -> { // array.new_fixed
                            u32()
                            u32()
                        }
                        0x1AL, 0x1BL, 0x1CL -> Unit // any.convert_extern・extern.convert_any・ref.i31
                        else -> throw Malformed()
                    }
                    0xFD -> if (u32() == 12L) skip(16) else throw Malformed() // v128.const
                    else -> throw Malformed()
                }
            }
        }
    }
}
