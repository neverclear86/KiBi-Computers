package pro.ikili.kibicomputers.core.runtime.validation

import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.engine.endive.wasm.types.OpCode
import pro.ikili.kibicomputers.engine.endive.wasm.types.ValType
import pro.ikili.kibicomputers.engine.endive.wasm.types.WasmEncoding

/**
 * Endive 1.2.0 の parse（`Parser.parse`。検証の前）が使うヒープの見積もり（#1110）。
 *
 * Endive の parse は、関数の本体の命令 1 つごとに `Instruction`・即値の `long[]`・`AnnotatedInstruction` とその `Builder` を作り、
 * 本体の全部の命令を同時に持つ（`Builder` の並びと、組み立てた命令の並びの両方）。ローカルの宣言は個数ぶん並びに展開し、要素セグメントの
 * 関数の番号 1 つごとに命令を 2 つ作り、データセグメントと名前は宣言された大きさの配列を先に確保する（読む前に確保するので、
 * 残りのバイト数より大きな数を書くだけで、数バイトのモジュールが GB の確保をさせられる）。parse は途中で止められず、読み込み 1 回で
 * 5 回ほど走る（構造の確認の検証なしの parse、燃料の計測コードの挿入、待機点への変換の段1と段2、ランタイムの読み込み。コンポーネントは
 * `describe` で 1 回増える）ので、Endive の parse に入る前に、バイト列を自前で読んで見積もり、上限（[ModuleLimits.maxParseHeapBytes]）で断る。
 *
 * 数えるもの（単位はバイト。重みは手元の Endive 1.2.0 で、parse を通すのに要るヒープを測って、多めに丸めた値。ADR 0048 の「parse のヒープの上限（#1110）」）:
 *
 * - 関数の本体 1 つ [FUNCTION]、本体の命令 1 つ [INSTRUCTION]
 * - `br_table` の行き先 1 つ [VECTOR_ITEM]（即値の箱詰めの並び・行き先の表・コールバック）、型つきの `select` の値の型 1 つ [VALUE_TYPE]、
 *   `try_table` の catch 1 つ [CATCH]
 * - ローカル変数 1 つ [LOCAL]（宣言の組を個数ぶん展開する）
 * - 定数式（global の初期値、要素セグメントの offset と式、データセグメントの offset）の命令 1 つ [CONST_INSTRUCTION]
 * - 要素セグメントの初期値 1 つ [ELEMENT_INIT]（関数の番号の形は命令 2 つ）と、先に確保する初期値の並び 1 つ [SLOT]
 * - データセグメントの大きさ、import・export・カスタムセクションの名前の大きさ（宣言された値。読む前に確保する）
 * - カスタムセクションの中身（写し 1 バイトに 1）。名前のセクション（`name`）の中の名前は、import・export の名前と同じく宣言された大きさを足し、
 *   さらに名前 1 つに [NAME_ENTRY] と中身 1 バイトに [NAME_BYTE]（文字列と項目と並びの枠）、局所変数・ラベルの名前の組 1 つに [NAME_GROUP]
 *
 * 命令の読み方は Endive の `parseInstruction` と同じ（命令の即値の形は Endive の `OpCode.signature` から取り、自前の表は書かない）。
 * 関数の本体の境目も Endive と同じく、本体の大きさから決めた終わりの位置に届くまで命令を読み、次の本体の大きさを今の位置から読む
 * （本体の大きさで区切らない。ローカルの宣言もセクション全体で読む）。Endive がその場で止まるところ（知らない命令・読めない整数・
 * セクションの終わり・大きすぎるローカルの組）で、そこまでの分で数えるのをやめる（Endive もそこで止まり、その先は確保しない）。
 * Endive がそれより前で止まるところ（型の解決の失敗など）は読み進めるので、多めの見積もりになる。
 *
 * 型のセクション・関数・テーブル・メモリのセクションは数えない（型の数・フィールドの数・テーブルの数などは [ModuleLimits] の構造の上限で抑える。
 * 初期値の式を持つテーブルは構造の確認が断る）。結果はバイト列だけで決まる（時間で分岐しない）。数えに使う表は読み取りだけで、呼び出しの中で
 * 何も確保しない（16 MiB 弱の 1 バイトの命令を、上限で止めずに最後まで数えて約 0.1 秒。上限を超えたところで止める）。
 *
 * Endive を上げたら、`Parser.java` の `parseInstruction`・`parseCodeSection`・`parseCodeSectionLocalTypes`・`parseSingleElement`・
 * `parseDataSection`・`parseCustomSection`、`Encoding.readName`、`WasmEncoding` の値と、`new ArrayList<>(`・`new byte[` を grep し直し、
 * この一覧・重みと ADR 0048 の表を直す。名前のセクションの名前を並びに入れる時間（写しの数）は、ここでなく [NameSectionWork] で数える（#1128）。
 */
internal object ParseHeapWork {
    private const val SEC_CUSTOM = 0
    private const val SEC_IMPORT = 2
    private const val SEC_GLOBAL = 6
    private const val SEC_EXPORT = 7
    private const val SEC_ELEMENT = 9
    private const val SEC_CODE = 10
    private const val SEC_DATA = 11

    /** 関数の本体 1 つ（本体・命令の並び・ローカルの並び・制御の木の根。手元で約 300 バイト） */
    const val FUNCTION: Long = 400

    /**
     * 関数の本体の命令 1 つ（`Instruction`・即値の `long[]`・`AnnotatedInstruction` と `Builder`・並びの枠・ブロックなら制御の木）。
     * 手元で、1〜2 バイトの命令を 100 万個並べた関数の parse が、ヒープ 180〜230 MB で通り、それより小さいと `OutOfMemoryError` になった
     */
    const val INSTRUCTION: Long = 256

    /** `br_table` の行き先 1 つ（即値の箱詰めの並びと `long[]`、行き先の表の `Integer`、行き先を埋めるコールバック。手元で 50〜70 バイト） */
    const val VECTOR_ITEM: Long = 96

    /** 型つきの `select` の値の型 1 つ（即値の箱詰めの並びと `long[]`。手元で 40 バイトほど） */
    const val VALUE_TYPE: Long = 48

    /** `try_table` の catch 1 つ（即値と、catch の項目とコールバック。手元で 120〜150 バイト） */
    const val CATCH: Long = 192

    /** ローカル変数 1 つ（並びの参照 1 つと、伸ばすときの写し） */
    const val LOCAL: Long = 16

    /** 定数式の命令 1 つ（`Instruction`・`long[]`・並びの枠。本体の命令と違い、`AnnotatedInstruction` は作らない） */
    const val CONST_INSTRUCTION: Long = 96

    /** 要素セグメントの初期値 1 つ（関数の番号の形は命令 2 つと `long[]` と `List.of`。式の形は `List.of` と配列で、命令は [CONST_INSTRUCTION]） */
    const val ELEMENT_INIT: Long = 128

    /** 先に確保する並びの枠 1 つ（要素セグメントの `new ArrayList<>(数)`） */
    const val SLOT: Long = 8

    /**
     * 名前のセクション（`name`）の名前 1 つ（`String`・その中身の配列の頭・`NameEntry`・並びの枠と `List.copyOf` の写し）。手元で、
     * 長さ 0 の名前 100 万個（4 MB）の parse がヒープ 80 MB で、長さ 2 の名前 100 万個（6 MB）が 110 MB で通った（名前 1 つに 70〜100 バイト）
     */
    const val NAME_ENTRY: Long = 128

    /**
     * 名前のセクションの名前の中身 1 バイト（宣言された大きさの配列（別に 1 で数える）に加えて、`String` の中身と、検査の `chars()` の一時的な分）。
     * 手元で、長さ 32 の名前 30 万個（11 MB）の parse がヒープ 80 MB で、長さ 200 の名前 10 万個（20 MB）が 100 MB で通った
     */
    const val NAME_BYTE: Long = 4

    /** 名前のセクションの局所変数・ラベルの名前の組 1 つ（`ListEntry`（`ArrayList`）と並びの枠） */
    const val NAME_GROUP: Long = 64

    /** 見積もりの内訳（テストと計測のため。#1110） */
    internal class Breakdown {
        var functions = 0L
        var instructions = 0L
        var vectorItems = 0L
        var valueTypes = 0L
        var catches = 0L
        var locals = 0L
        var constInstructions = 0L
        var elementInits = 0L

        /** 名前のセクションの名前の数 */
        var names = 0L

        /** データ・名前・カスタムセクションの中身など、大きさのまま数えるバイト数（名前のセクションの名前ごとの分は含まない） */
        var rawBytes = 0L

        /** いちばん多い関数の本体 1 つの命令の数 */
        var maxFunctionInstructions = 0L

        override fun toString(): String =
            "functions=$functions instructions=$instructions (max/function=$maxFunctionInstructions) vectorItems=$vectorItems " +
                "valueTypes=$valueTypes catches=$catches locals=$locals constInstructions=$constInstructions elementInits=$elementInits names=$names rawBytes=$rawBytes"
    }

    /**
     * [bytes]（WASM のコアモジュール）を Endive が parse するときのヒープの見積もり（バイト）。[max] を超えたところで数えるのをやめ、超えた値を返す
     */
    fun estimate(bytes: ByteArray, max: Long = Long.MAX_VALUE): Long = run(bytes, max).total

    private fun run(bytes: ByteArray, max: Long): Counter {
        val c = Counter(max, null)
        try {
            scan(bytes, c)
        } catch (e: Exceeded) {
            // 超えた値は c.total
        }
        return c
    }

    /** [bytes] の見積もりと内訳（上限なし）。テストと計測のための口 */
    fun breakdown(bytes: ByteArray): Pair<Long, Breakdown> {
        val b = Breakdown()
        val c = Counter(Long.MAX_VALUE, b)
        try {
            scan(bytes, c)
        } catch (e: Exceeded) {
            // 名前のセクションの部分セクションが読む位置を前へ戻す形（total は Long.MAX_VALUE）
        }
        return c.total to b
    }

    /**
     * [bytes] の見積もりが [max] を超えれば断る。[stage] は、どの段のバイト列か（元のバイト列なら空。燃料の計測コードの挿入の後なら、その旨）を
     * メッセージに足す
     */
    @Throws(WasmLoadException::class)
    fun check(bytes: ByteArray, max: Long, stage: String = "") {
        val counted = run(bytes, max)
        val at = if (stage.isEmpty()) "" else "（$stage）"
        if (counted.backward) throw WasmLoadException(BACKWARD_MESSAGE + at)
        if (counted.total <= max) return
        throw WasmLoadException(
            "WASM の構造が上限を超える、または壊れている: parse が使うヒープの見積もり（命令・ローカル変数・要素・データなどの数から）が" +
                "上限 $max バイトを超える$at。${cause(bytes, max)}",
        )
    }

    /**
     * 断ったときの、プレイヤー向けの原因（いちばん多く数えた種類）。断るときだけ、もう一度上限まで数える（上限で止まるので、手間は
     * 通るときの見積もりと同じ桁）
     */
    private fun cause(bytes: ByteArray, max: Long): String {
        val byKind = LongArray(KIND_COUNT)
        val b = Breakdown()
        val c = Counter(max, b, byKind)
        try {
            scan(bytes, c)
        } catch (e: Exceeded) {
            // 超えた 1 回の分も byKind に足してある
        }
        val code = byKind[KIND_FUNCTION] + byKind[KIND_INSTRUCTION] + byKind[KIND_VECTOR] + byKind[KIND_VALUE_TYPE] + byKind[KIND_CATCH]
        val locals = byKind[KIND_LOCAL]
        val elements = byKind[KIND_CONST] + byKind[KIND_ELEMENT] + byKind[KIND_OTHER]
        val data = byKind[KIND_RAW] + byKind[KIND_NAME] + byKind[KIND_NAME_GROUP]
        val top = maxOf(maxOf(code, locals), maxOf(elements, data))
        return when (top) {
            code ->
                "プログラムのコード（関数の命令）が多すぎる（命令 ${b.instructions} 個まで数えたところで超えた。命令 1 つを $INSTRUCTION バイトと見積もる。" +
                    "燃料の計測コードの挿入と待機点への変換で命令はおよそ 3 倍に増えるので、変換の前の命令がおよそ ${max / INSTRUCTION / 3} 個" +
                    "（コードにして 1 MB 前後）を超えるプログラムは読み込めない。プログラムを小さくするか、いくつかに分ける）"
            locals -> "関数のローカル変数が多すぎる（ローカル変数 ${b.locals} 個まで数えたところで超えた）"
            elements ->
                "要素セグメントの初期値か定数式が多すぎる（要素の初期値 ${b.elementInits} 個、定数式の命令 ${b.constInstructions} 個まで数えたところで超えた）"
            else -> "データセグメント・名前・カスタムセクションが大きすぎる（デバッグ情報を除いてビルドすると小さくなることがある）"
        }
    }

    private fun scan(bytes: ByteArray, c: Counter) {
        if (bytes.size < 8) return
        val r = Reader(bytes, 8, bytes.size)
        try {
            while (r.pos < r.end) {
                val id = r.u8()
                val size = r.u32()
                if (size > r.end - r.pos) return // Endive も読めずに止まる
                val s = Reader(bytes, r.pos, r.pos + size.toInt())
                r.pos = s.end
                when (id) {
                    SEC_CUSTOM -> custom(s, c)
                    SEC_IMPORT -> repeatCount(s.u32()) { import(s, c) }
                    SEC_GLOBAL -> repeatCount(s.u32()) {
                        s.valType()
                        s.u8() // 可変か（0・1 でなければ Endive は止まるが、多めに数える向きなので読み進める）
                        constExpr(s, c)
                    }
                    SEC_EXPORT -> repeatCount(s.u32()) {
                        name(s, c)
                        s.u8()
                        s.u32()
                    }
                    SEC_ELEMENT -> repeatCount(s.u32()) { element(s, c) }
                    SEC_CODE -> code(s, c)
                    SEC_DATA -> repeatCount(s.u32()) { data(s, c) }
                    else -> Unit
                }
            }
        } catch (e: Malformed) {
            // Endive もここで止まり、その先は parse しない（ここまでの分は確保している）
        }
    }

    /** Endive の `for (int i = 0; i < count; i++)`（count は long） */
    private inline fun repeatCount(count: Long, body: () -> Unit) {
        var i = 0L
        while (i < count) {
            body()
            i++
        }
    }

    /** Endive の `readName`: 大きさを int にして（負なら確保せずに止まる）、その大きさの配列を確保してから読む */
    private fun name(s: Reader, c: Counter) {
        val n = s.u32().toInt()
        if (n < 0) throw Malformed()
        c.raw(n.toLong())
        s.skip(n.toLong())
    }

    private fun custom(s: Reader, c: Counter) {
        val n = s.u32().toInt()
        if (n < 0) throw Malformed()
        c.raw(n.toLong())
        if (n > s.end - s.pos) throw Malformed()
        val isName = n == 4 && s.bytes[s.pos] == 'n'.code.toByte() && s.bytes[s.pos + 1] == 'a'.code.toByte() &&
            s.bytes[s.pos + 2] == 'm'.code.toByte() && s.bytes[s.pos + 3] == 'e'.code.toByte()
        s.pos += n
        // 中身は写す（1 バイトに 1）。名前のセクションは、さらに名前ごとに文字列と項目を作る（nameSection）
        c.raw((s.end - s.pos).toLong())
        if (isName) nameSection(Reader(s.bytes, s.pos, s.end), c)
        s.pos = s.end
    }

    /**
     * 名前のセクション（`name`）の中身。Endive の `NameCustomSection.parse` と同じに、部分セクション（id・大きさ・中身）を読み、
     * 中の名前（`readName`）ごとに、宣言された大きさを数える（読む前に `new byte[大きさ]` を確保するので、数バイトで GB になる）。
     * 読めないところ（大きさが残りより大きい・負の名前の大きさなど）は [Malformed]（Endive もそこで例外を投げて止まる）。
     * 部分セクションの大きさが負（u32 で 2^31 以上）で、Endive が止まらずに読む位置を前へ戻す形（[nameSubsection]）は、数えずに断る
     */
    private fun nameSection(s: Reader, c: Counter) {
        val start = s.pos
        while (s.pos < s.end) {
            val id = s.u8()
            val sub = nameSubsection(s, start, id) ?: c.backward()
            when (id) {
                0 -> sectionName(sub, c) // モジュールの名前
                1, 5, 6, 7, 8, 9, 11 -> { // 番号と名前の並び
                    val count = sub.u32().toInt()
                    for (i in 0 until count) {
                        sub.u32()
                        sectionName(sub, c)
                    }
                }
                2, 3 -> { // 番号の並びごとの、番号と名前の並び
                    val groups = sub.u32().toInt()
                    for (i in 0 until groups) {
                        sub.u32()
                        val count = sub.u32().toInt()
                        // 組（ListEntry）は最初の名前を入れるときに作る（多めに、名前を読む前に数える）
                        if (count > 0) c.add(1, NAME_GROUP, KIND_NAME_GROUP)
                        for (j in 0 until count) {
                            sub.u32()
                            sectionName(sub, c)
                        }
                    }
                }
                else -> Unit // 知らない部分セクションは読み飛ばす
            }
        }
    }

    /** 名前のセクションの部分セクションのうち、Endive が中身を読むものの id（モジュール名・関数・局所変数・ラベル・テーブル・メモリ・global・要素・データ・タグ） */
    private val NAME_SUBSECTION_IDS = intArrayOf(0, 1, 2, 3, 5, 6, 7, 8, 9, 11)

    /**
     * 名前のセクションの部分セクション 1 つの大きさを、Endive の `NameCustomSection.slice` と同じに読み、中身の [Reader] を返す（[id] は読んだ後。
     * [s] は中身の後ろに進む。[start] は名前のセクションの中身の頭）。[NameSectionWork] も使う。
     *
     * 大きさは int にして（u32 で 2^31 以上は負になる）、`slice` は `buf.limit(pos + size)`・`buf.position(pos + size)` を呼ぶだけなので:
     * - 0 以上で残りを超えれば、`limit` が `IllegalArgumentException` で止まる（[Malformed]）
     * - 負で `pos + size` が頭より前なら、同じく止まる（[Malformed]）
     * - 負で頭以降なら、例外にならずに位置が `pos + size` へ戻り、中身は空の slice になる。id がモジュール名・関数など中身を読むものなら、
     *   空の slice を読んで `BufferUnderflowException` で止まる（[Malformed]）が、知らない id（4・10・12 以上）は何も読まずに、戻った位置から
     *   読み続ける（同じところを何度も読み直して終わらないことがある。前に読んだ名前を読み直すので、数えた量が実際の上界にならない）。
     *   この形は null を返す（呼び出し側が断る）
     */
    internal fun nameSubsection(s: Reader, start: Int, id: Int): Reader? {
        val size = s.u32().toInt()
        if (size >= 0) {
            if (size > s.end - s.pos) throw Malformed()
            val sub = Reader(s.bytes, s.pos, s.pos + size)
            s.pos += size
            return sub
        }
        if (s.pos.toLong() + size < start) throw Malformed()
        if (id in NAME_SUBSECTION_IDS) throw Malformed()
        return null
    }

    /** 名前のセクションの部分セクションの大きさが負で、読む位置が前へ戻る形を断る理由（[nameSubsection]） */
    internal const val BACKWARD_MESSAGE: String =
        "WASM の構造が上限を超える、または壊れている: 名前のセクション（name）の部分セクションの大きさが負（2^31 以上）で、" +
            "知らない id の部分セクションが読む位置を前へ戻す（Endive が同じ名前を読み直し続ける）"

    /**
     * 名前のセクションの中の名前 1 つ。[name] と同じく宣言された大きさの配列を先に数え、読めたら（Endive が文字列と項目を作るので）
     * [NAME_ENTRY] と中身 1 バイトに [NAME_BYTE] を足す
     */
    private fun sectionName(s: Reader, c: Counter) {
        val n = s.u32().toInt()
        if (n < 0) throw Malformed()
        c.raw(n.toLong())
        s.skip(n.toLong())
        c.add(1, NAME_ENTRY + NAME_BYTE * n, KIND_NAME)
    }

    private fun import(s: Reader, c: Counter) {
        name(s, c) // モジュールの名前
        name(s, c) // 名前
        when (s.u8()) {
            0x00 -> s.u32() // 関数: 型の番号
            0x01 -> { // table: 値の型と limits
                s.valType()
                val kind = s.u8()
                s.u32()
                when (kind) {
                    0x00 -> Unit
                    0x01, 0x03 -> s.u32()
                    else -> throw Malformed()
                }
            }
            0x02 -> { // メモリ: limits
                val kind = s.u8()
                s.u32()
                when (kind) {
                    0x00 -> Unit
                    0x01, 0x03 -> s.u32()
                    else -> throw Malformed()
                }
            }
            0x03 -> { // global: 値の型と可変か
                s.valType()
                s.u8()
            }
            0x04 -> { // タグ: 属性と型の番号
                s.u8()
                s.u32()
            }
            else -> throw Malformed()
        }
    }

    /** 要素セグメント 1 つ。読み方は Endive の `parseSingleElement` と同じ（flags は int にして、下位 3 ビットで分ける） */
    private fun element(s: Reader, c: Counter) {
        val flags = s.u32().toInt()
        val active = flags and 1 == 0
        val hasTableIdx = active && flags and 2 != 0
        val alwaysFuncRef = active && !hasTableIdx
        val exprInit = flags and 4 != 0
        val hasElemKind = !exprInit && !alwaysFuncRef
        if (active) {
            if (hasTableIdx && s.u32() > Int.MAX_VALUE) throw Malformed() // Math.toIntExact
            constExpr(s, c)
        }
        if (!alwaysFuncRef) {
            if (hasElemKind) {
                if (s.u32() != 0L) throw Malformed()
            } else {
                s.valType()
            }
        }
        val n = s.u32()
        if (n > Int.MAX_VALUE) throw Malformed() // Math.toIntExact
        // 初期値の並びは、読む前に数のぶん確保する
        c.add(n, SLOT, KIND_OTHER)
        repeatCount(n) {
            c.elementInit()
            if (exprInit) constExpr(s, c) else s.u32()
        }
    }

    private fun data(s: Reader, c: Counter) {
        when (s.u32()) {
            0L -> constExpr(s, c)
            1L -> Unit
            2L -> {
                s.u32()
                constExpr(s, c)
            }
            else -> throw Malformed()
        }
        // `new byte[(int) 大きさ]` を読む前に確保する（負なら確保せずに止まる）
        val n = s.u32().toInt()
        if (n < 0) throw Malformed()
        c.raw(n.toLong())
        s.skip(n.toLong())
    }

    /** 定数式（Endive の `parseExpression`）。`end` まで命令を読む（入れ子を見ない） */
    private fun constExpr(s: Reader, c: Counter) {
        while (true) {
            c.constInstruction()
            if (instruction(s, null) == OpCode.END) return
        }
    }

    private fun code(s: Reader, c: Counter) {
        val n = s.u32()
        repeatCount(n) {
            c.function()
            val funcEnd = s.u32() + s.pos
            // ローカルの宣言（Endive の `parseCodeSectionLocalTypes`。セクション全体で読み、本体の大きさで区切らない）
            repeatCount(s.u32()) {
                val locals = s.u32()
                if (locals > MAX_FUNCTION_LOCALS) throw Malformed()
                s.valType()
                c.add(locals, LOCAL, KIND_LOCAL)
            }
            var count = 0L
            var last: Boolean
            do {
                c.instruction()
                count++
                val op = instruction(s, c)
                last = s.pos >= funcEnd
                // 終わりの位置に届いた命令が end でなければ、Endive はそこで止まる（END opcode expected）
                if (last && op != OpCode.END) throw Malformed()
            } while (!last)
            c.maxFunction(count)
        }
    }

    /**
     * 命令 1 つを、Endive の `parseInstruction` と同じに読み、命令を返す。[c] があれば（関数の本体なら）、即値の並びの分を数える。
     * 知らない命令・読めない即値は [Malformed]（Endive もそこで止まる）
     */
    private fun instruction(s: Reader, c: Counter?): OpCode {
        var b = s.u8()
        if (b in 0xFB..0xFE) b = ((b.toLong() shl 8) + s.u32()).toInt()
        val op = opcode(b)
        // drop と select は、即値を読まない（検証のための枠だけを作る）
        if (op == OpCode.DROP || op == OpCode.SELECT) return op
        for (encoding in SIGNATURES[op.ordinal]) {
            when (encoding) {
                WasmEncoding.BYTE -> s.u8()
                WasmEncoding.VARUINT -> s.u32()
                WasmEncoding.VARSINT32 -> s.s32()
                WasmEncoding.VARSINT64 -> s.s64()
                WasmEncoding.FLOAT64 -> s.skip(8)
                WasmEncoding.FLOAT32 -> s.skip(4)
                WasmEncoding.V128 -> s.skip(16)
                WasmEncoding.VEC_VARUINT -> {
                    // 数は int にする（負なら 1 つも読まない。Endive と同じ）
                    val n = s.u32().toInt()
                    for (j in 0 until n) {
                        c?.add(1, VECTOR_ITEM, KIND_VECTOR)
                        s.u32()
                    }
                }
                WasmEncoding.VEC_VALUE_TYPE -> {
                    val n = s.u32().toInt()
                    for (j in 0 until n) {
                        c?.add(1, VALUE_TYPE, KIND_VALUE_TYPE)
                        s.valType()
                    }
                }
                WasmEncoding.VEC_CATCH -> repeatCount(s.u32()) {
                    c?.add(1, CATCH, KIND_CATCH)
                    when (s.u8()) {
                        0x00, 0x01 -> { // catch・catch_ref: タグと行き先
                            s.u32()
                            s.u32()
                        }
                        0x02, 0x03 -> s.u32() // catch_all・catch_all_ref: 行き先
                        else -> throw Malformed()
                    }
                }
                WasmEncoding.BLOCK_TYPE -> s.blockType()
                WasmEncoding.MEMARG -> {
                    val flags = s.u32()
                    if (flags shr 6 != 0L) s.u32()
                    s.u32()
                }
                else -> throw Malformed()
            }
        }
        return op
    }

    /** Endive の `OpCode.byOpCode`。表の外と、ない命令は [Malformed] */
    private fun opcode(b: Int): OpCode {
        val op = try {
            OpCode.byOpCode(b)
        } catch (e: RuntimeException) {
            null
        }
        return op ?: throw Malformed()
    }

    /** Endive の `WasmLimits.MAX_FUNCTION_LOCALS`（宣言の組 1 つの個数の上限。超えると Endive はその場で止まる） */
    private const val MAX_FUNCTION_LOCALS = 50_000L

    /** 命令（`OpCode.ordinal`）ごとの即値の形（Endive の `OpCode.signature`） */
    private val SIGNATURES: Array<Array<WasmEncoding>> = OpCode.values().map { OpCode.signature(it).toTypedArray() }.toTypedArray()

    private const val KIND_OTHER = 0
    private const val KIND_VECTOR = 1
    private const val KIND_VALUE_TYPE = 2
    private const val KIND_CATCH = 3
    private const val KIND_LOCAL = 4
    private const val KIND_RAW = 5
    private const val KIND_FUNCTION = 6
    private const val KIND_INSTRUCTION = 7
    private const val KIND_CONST = 8
    private const val KIND_ELEMENT = 9
    private const val KIND_NAME = 10
    private const val KIND_NAME_GROUP = 11
    private const val KIND_COUNT = 12

    /**
     * 数えた見積もり。[max] を超えたら [Exceeded] で止める（桁あふれさせない）。[breakdown] があれば、種類ごとの数も数える。
     * [byKind] があれば、種類ごとのバイト数を足す（超えた 1 回の分も、[Long.MAX_VALUE] で頭打ちにして足す）
     */
    private class Counter(val max: Long, val breakdown: Breakdown?, val byKind: LongArray? = null) {
        var total = 0L

        /** 名前のセクションの部分セクションが読む位置を前へ戻した（[nameSubsection]）。見積もりは上界にならないので、[total] を超えた値にして止める */
        var backward = false

        fun backward(): Nothing {
            backward = true
            total = if (max == Long.MAX_VALUE) Long.MAX_VALUE else max + 1
            throw Exceeded()
        }

        fun add(times: Long, each: Long, kind: Int) {
            if (times <= 0) return
            if (times > (max - total) / each) {
                total = if (max == Long.MAX_VALUE) Long.MAX_VALUE else max + 1
                byKind?.let {
                    val bytes = if (times > Long.MAX_VALUE / each) Long.MAX_VALUE else times * each
                    it[kind] = if (it[kind] > Long.MAX_VALUE - bytes) Long.MAX_VALUE else it[kind] + bytes
                }
                throw Exceeded()
            }
            total += times * each
            byKind?.let { it[kind] += times * each }
            val b = breakdown ?: return
            when (kind) {
                KIND_VECTOR -> b.vectorItems += times
                KIND_VALUE_TYPE -> b.valueTypes += times
                KIND_CATCH -> b.catches += times
                KIND_LOCAL -> b.locals += times
                KIND_RAW -> b.rawBytes += times * each
                KIND_FUNCTION -> b.functions += times
                KIND_INSTRUCTION -> b.instructions += times
                KIND_CONST -> b.constInstructions += times
                KIND_ELEMENT -> b.elementInits += times
                KIND_NAME -> b.names += times
                else -> Unit
            }
        }

        fun raw(n: Long) = add(n, 1, KIND_RAW)

        fun function() = add(1, FUNCTION, KIND_FUNCTION)

        fun instruction() = add(1, INSTRUCTION, KIND_INSTRUCTION)

        fun constInstruction() = add(1, CONST_INSTRUCTION, KIND_CONST)

        fun elementInit() = add(1, ELEMENT_INIT, KIND_ELEMENT)

        fun maxFunction(count: Long) {
            breakdown?.let { if (count > it.maxFunctionInstructions) it.maxFunctionInstructions = count }
        }
    }

    private class Exceeded : RuntimeException(null, null, false, false)

    internal class Malformed : RuntimeException(null, null, false, false)

    /** [bytes] の [pos]〜[end] を読む。読めなければ [Malformed]。整数の読み方は Endive の `Encoding` と同じ（[NameSectionWork] も使う） */
    internal class Reader(val bytes: ByteArray, var pos: Int, val end: Int) {
        fun u8(): Int {
            if (pos >= end) throw Malformed()
            return bytes[pos++].toInt() and 0xff
        }

        fun skip(n: Long) {
            if (n > end - pos) throw Malformed()
            pos += n.toInt()
        }

        /** `readVarUInt32`: 最大 5 バイト（最短でない符号化も受ける）で、32 ビットに収まる */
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

        /** `readVarSInt32`: 最大 5 バイトで、int の範囲の外は読めない */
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

        /** `readVarSInt64`: 最大 10 バイト。10 バイト目は 0 か 0x7F だけ */
        fun s64() {
            var i = 0
            var b: Int
            do {
                i++
                b = u8()
                if (b and 0x80 != 0 && i >= 10) throw Malformed()
            } while (b and 0x80 != 0)
            if (i >= 10 && b != 0 && b < 0x7F) throw Malformed()
        }

        /** `readBlockType`（s33、最大 5 バイト）。値の型なら、参照の型のヒープの型まで読む */
        fun blockType() {
            var result = 0L
            var shift = 0
            var i = 0
            while (true) {
                if (i >= 5) throw Malformed()
                val b = u8()
                val payload = b and 0x7f
                if (i == 4 && payload > 0x0f && payload < 0x70) throw Malformed()
                result = result or (payload.toLong() shl shift)
                shift += 7
                i++
                if (b and 0x80 == 0) {
                    if (b and 0x40 != 0) result = result or (-1L shl shift)
                    break
                }
            }
            if (result >= 0 || result == -0x40L) return
            if (result < -0x40L) throw Malformed()
            val code = (result + 0x80).toInt()
            if (!ValType.ID.isValidOpcode(code)) throw Malformed()
            valTypeFrom(code.toLong())
        }

        /** 値の型（`readValueTypeBuilder`）。型のコードは `readVarUInt32`、0x63・0x64 のときだけヒープの型（`readVarSInt32`）が付く */
        fun valType() = valTypeFrom(u32())

        fun valTypeFrom(code: Long) {
            if (code == 0x63L || code == 0x64L) s32()
        }
    }
}
