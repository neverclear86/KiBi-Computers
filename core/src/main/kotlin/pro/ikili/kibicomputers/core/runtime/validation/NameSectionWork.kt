package pro.ikili.kibicomputers.core.runtime.validation

import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.validation.ParseHeapWork.Malformed
import pro.ikili.kibicomputers.core.runtime.validation.ParseHeapWork.Reader

/**
 * Endive 1.2.0 の parse が名前のセクション（`name`）の名前を並びに入れるときに写す量の見積もり（#1128）。
 *
 * Endive の parse は名前のセクションを既定で読み（`Parser` の `DEFAULT_CUSTOM_PARSERS`）、`NameCustomSection.parse` の `oneLevelStore`・
 * `twoLevelStore` が、名前を番号で並べた `ArrayList` に二分探索で入れる（`list.add(-idx - 1, …)`）。番号が並びの最後より小さい名前を入れると、
 * その位置より後ろを 1 つずつ写すので、番号が降順の名前を n 個並べると n^2 / 2 個の参照を写す（名前 1 つは 2 バイトから書けるので、
 * 100 万個の名前（約 3 MB）で 5 × 10^11 個、数分）。parse は途中で止められず、読み込み 1 回で 5 回ほど走るので、Endive の parse に入る前に、
 * バイト列を自前で読んで写す量の上界を数え、上限（[ModuleLimits.maxNameSectionWork]）で断る。
 *
 * 数え方（単位は写す参照 1 つ）: 並び（1 段の関数・テーブル・メモリ・global・要素・データ・タグの名前の 7 種と、2 段の局所変数・ラベルの名前の
 * 組の並び 2 種と、組の中の並び）ごとに、入れた数と今までの最大の番号（Endive と同じ符号付きの int で比べる）を持つ。
 *
 * - 番号が最大より大きい: 末尾に足すだけで写さない
 * - 番号が最大と同じ: その項目は必ずあるので置き換え（写さない）
 * - 番号が最大より小さい: 置き換えか挿入かは調べず、入れた数（並びの長さの上界）を写すと数え、入れた数も 1 つ増やす
 *
 * 直前の番号でなく最大と比べるのは、「大きな番号を昇順に並べてから、小さな番号を昇順に並べる」形（直前より小さくなるのは 1 回だけだが、
 * 後半の 1 つごとに前半の全部を写す）も上界に入れるため。2 段の組は、ふつう組の番号が昇順なので、新しい組の中の並びは空から数える。
 * 組の番号が最大と同じなら最後の組の続き、最大より小さい（前の組へ戻る）なら、組の並びへの挿入（組の数）に加えて、中の並びの長さが分からないので、
 * その組の名前 1 つごとに、その種類で入れた名前の数を写すと数える（多めに数える）。名前のない組（数 0）は Endive が組を作らないので数えない。
 *
 * 並びは名前のセクション 1 つごとに作り直す（Endive も `NameCustomSection.parse` を名前のセクションごとに呼ぶ）。同じ id の部分セクションが
 * 繰り返されたときは、同じ並びに足していく（Endive と同じ）。Endive がその場で止まるところ（部分セクションの大きさが残りを超える、
 * 部分セクションの大きさが負で、中身を読む id か、戻り先が名前のセクションの頭より前、名前の大きさが負、読み切れない、2 つ目のモジュールの名前）で
 * 数えるのをやめる。部分セクションの大きさが負（u32 で 2^31 以上）で、知らない id（4・10・12 以上）なら、Endive は止まらずに読む位置を `pos + size` へ
 * 戻して読み続ける（`NameCustomSection.slice` は `limit`・`position` を呼ぶだけ）。同じ名前を何度も読み直し、終わらないこともあるので、写しの数は
 * 上界にならない。この形は数えずに、[ParseHeapWork.BACKWARD_MESSAGE] で断る（正しいモジュールには現れない。[ParseHeapWork.nameSubsection]）。名前の大きさと中身のヒープは [ParseHeapWork] が数えるので、ここでは数えない。
 *
 * 結果はバイト列だけで決まる（時間で分岐しない）。数えに使う状態は呼び出しの中のローカルだけで、名前の数に比例する確保はしない。
 *
 * Endive を上げたら、`NameCustomSection.java` の `parse`・`slice`・`oneLevelParse`・`twoLevelParse`・`oneLevelStore`・`twoLevelStore`・`binarySearch` を
 * 読み直し、この数え方と ADR 0048 の「名前のセクションの写しの上限（#1128）」を直す。
 */
internal object NameSectionWork {
    private const val SEC_CUSTOM = 0

    /** 1 段の並びの部分セクションの id（関数・テーブル・メモリ・global・要素・データ・タグ） */
    private val ONE_LEVEL = intArrayOf(1, 5, 6, 7, 8, 9, 11)

    /**
     * [bytes]（WASM のコアモジュール）を Endive が parse するときに、名前のセクションの名前を並びに入れて写す参照の数の上界。
     * [max] を超えたところで数えるのをやめ、超えた値を返す
     */
    fun estimate(bytes: ByteArray, max: Long = Long.MAX_VALUE): Long = run(bytes, max).total

    private fun run(bytes: ByteArray, max: Long): Work {
        val w = Work(max)
        try {
            scan(bytes, w)
        } catch (e: Exceeded) {
            // 超えた値は w.total
        }
        return w
    }

    /** [bytes] の見積もりが [max] を超えれば断る。[stage] は、どの段のバイト列か（元のバイト列なら空）をメッセージに足す */
    @Throws(WasmLoadException::class)
    fun check(bytes: ByteArray, max: Long, stage: String = "") {
        val w = run(bytes, max)
        val at = if (stage.isEmpty()) "" else "（$stage）"
        if (w.backward) throw WasmLoadException(ParseHeapWork.BACKWARD_MESSAGE + at)
        if (w.total <= max) return
        throw WasmLoadException(
            "WASM の構造が上限を超える、または壊れている: 名前のセクション（name）の名前の番号が昇順に並んでいない。名前を 1 つ入れるたびに並びを写すので、" +
                "写す量の見積もりが上限 $max を超える$at（名前の数の 2 乗に比例する。デバッグ情報を除いてビルドするか、名前を番号の順に並べる）",
        )
    }

    private fun scan(bytes: ByteArray, w: Work) {
        if (bytes.size < 8) return
        val r = Reader(bytes, 8, bytes.size)
        try {
            while (r.pos < r.end) {
                val id = r.u8()
                val size = r.u32()
                if (size > r.end - r.pos) return // Endive も読めずに止まる
                val s = Reader(bytes, r.pos, r.pos + size.toInt())
                r.pos = s.end
                if (id == SEC_CUSTOM && isNameSection(s)) nameSection(s, w)
            }
        } catch (e: Malformed) {
            // Endive もここで止まり、その先は parse しない
        }
    }

    /** カスタムセクションの名前を読み、`name` なら true（[s] は中身の頭に進む） */
    private fun isNameSection(s: Reader): Boolean {
        val n = s.u32().toInt()
        if (n < 0 || n > s.end - s.pos) throw Malformed()
        val b = s.bytes
        val p = s.pos
        s.pos += n
        return n == 4 && b[p] == 'n'.code.toByte() && b[p + 1] == 'a'.code.toByte() && b[p + 2] == 'm'.code.toByte() && b[p + 3] == 'e'.code.toByte()
    }

    /** 名前のセクション 1 つ（Endive の `NameCustomSection.parse`）。並びの状態はここで作り、このセクションの中だけで使う */
    private fun nameSection(s: Reader, w: Work) {
        val start = s.pos
        val oneLevel = Array(ONE_LEVEL.size) { Sorted() }
        val locals = Groups()
        val labels = Groups()
        var moduleName = false
        while (s.pos < s.end) {
            val id = s.u8()
            val sub = ParseHeapWork.nameSubsection(s, start, id) ?: w.backward()
            when (id) {
                0 -> {
                    if (moduleName) throw Malformed() // duplicate module name
                    moduleName = true
                    skipName(sub)
                }
                2 -> locals.parse(sub, w)
                3 -> labels.parse(sub, w)
                else -> {
                    val i = ONE_LEVEL.indexOf(id)
                    if (i >= 0) {
                        val list = oneLevel[i]
                        val count = sub.u32().toInt()
                        for (j in 0 until count) {
                            val idx = sub.u32().toInt()
                            skipName(sub)
                            list.store(idx, w)
                        }
                    }
                    // 知らない部分セクション（4・10 など）は Endive も読み飛ばす
                }
            }
        }
    }

    /** Endive の `readName`（大きさが負なら止まる） */
    private fun skipName(s: Reader) {
        val n = s.u32().toInt()
        if (n < 0) throw Malformed()
        s.skip(n.toLong())
    }

    /** 番号で並べた並び 1 つ（Endive の `oneLevelStore` の並び）。[size] は入れた数（並びの長さの上界）、[max] は今までの最大の番号 */
    private class Sorted {
        var size = 0L
        var max = 0

        fun clear() {
            size = 0
            max = 0
        }

        fun store(idx: Int, w: Work) {
            if (size == 0L || idx > max) {
                max = idx
            } else if (idx == max) {
                return // 置き換え（写さない）
            } else {
                w.add(size)
            }
            size++
        }
    }

    /** 2 段の並び（Endive の `twoLevelParse`・`twoLevelStore`。局所変数かラベルの名前） */
    private class Groups {
        /** 組の並び */
        val groups = Sorted()

        /** 番号が最大の組の中の並び */
        val last = Sorted()

        /** この種類で入れた名前の数（どの組の中の並びの長さの上界にもなる） */
        var names = 0L

        fun parse(sub: Reader, w: Work) {
            val count = sub.u32().toInt()
            for (i in 0 until count) {
                val group = sub.u32().toInt()
                val entries = sub.u32().toInt()
                // 名前のない組は、Endive が組（ListEntry）を作らない
                if (entries <= 0) continue
                // 組の中の並び。前の組へ戻ったときは長さが分からないので null（名前 1 つごとに、この種類で入れた名前の数を写すと数える）
                val inner: Sorted? = when {
                    groups.size == 0L || group > groups.max -> {
                        groups.store(group, w)
                        last.clear()
                        last
                    }
                    group == groups.max -> last
                    else -> {
                        groups.store(group, w)
                        null
                    }
                }
                for (j in 0 until entries) {
                    val idx = sub.u32().toInt()
                    skipName(sub)
                    if (inner != null) inner.store(idx, w) else w.add(names)
                    names++
                }
            }
        }
    }

    /** 数えた写しの数。[max] を超えたら [Exceeded] で止める（桁あふれさせない） */
    private class Work(val max: Long) {
        var total = 0L

        /** 部分セクションの大きさが負で、Endive が読む位置を前へ戻した（[ParseHeapWork.nameSubsection]）。写しの数は上界にならないので、超えた値にして止める */
        var backward = false

        fun backward(): Nothing {
            backward = true
            total = if (max == Long.MAX_VALUE) Long.MAX_VALUE else max + 1
            throw Exceeded()
        }

        fun add(n: Long) {
            if (n <= 0) return
            if (n > max - total) {
                total = if (max == Long.MAX_VALUE) Long.MAX_VALUE else max + 1
                throw Exceeded()
            }
            total += n
        }
    }

    private class Exceeded : RuntimeException(null, null, false, false)
}
