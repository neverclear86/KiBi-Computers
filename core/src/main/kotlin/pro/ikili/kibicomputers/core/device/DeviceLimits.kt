package pro.ikili.kibicomputers.core.device

import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.api.device.wellFormedText

/** デバイスの呼び出しの上限と費用（#65。どれも仮の値。確定は #251） */
internal object DeviceLimits {
    /** 1回の呼び出しの引数の数・結果の数の最大（配列・表の見出しと、入れ子の中の値・キーも 1 個ずつ数える。#1293） */
    const val MAX_VALUES: Int = 1024

    /**
     * 入れ子の段の最大（#1293）。並びの直下にある配列・表を 1 段目とする（中が空でも 1 段）。イベントの値にも当てる
     * （受け手の復号が、どちらも同じ段で済むように）
     */
    const val MAX_DEPTH: Int = 8

    /** 1回の呼び出しの text・bytes の中身の合計の最大（バイト。引数と結果それぞれ） */
    const val MAX_PAYLOAD_BYTES: Int = 64 * 1024

    /** メソッドの名前の最大（バイト） */
    const val MAX_METHOD_BYTES: Int = 64

    /** 1つのデバイスが持てるメソッドの数の最大（つなぐときに確かめる。`list-methods` の結果の大きさをゲストが見積もれるように） */
    const val MAX_METHODS: Int = 256

    /** `call-error` の `bad-arguments`・`failed` の message の最大（バイト。超えたら末尾を切る。ゲストが結果の大きさを見積もれるように） */
    const val MAX_ERROR_MESSAGE_BYTES: Int = 1024

    /** イベントの名前の最大（バイト） */
    const val MAX_EVENT_BYTES: Int = 64

    /** 1プロセスが同時に持てる、待たずに積んだ呼び出し（`pending-call`）の数 */
    const val MAX_PENDING_CALLS: Int = 16

    /** 1 台が同時に持てる、待たずに積んだ呼び出しの数（#1396）。待っている `invoke` も数に入るが、`invoke` は断らない */
    const val MAX_PENDING_CALLS_PER_MACHINE: Int = 64

    /** 呼び出し1回の基本の燃料 */
    const val CALL_FUEL: Long = 1000

    /** 引数・結果の text・bytes 1 バイトあたりの燃料 */
    const val FUEL_PER_BYTE: Long = 1

    /** 引数・結果の値 1 個（見出し・キーも数える）あたりの燃料。ゲストのメモリの上の 16 バイトの分（#1293） */
    const val FUEL_PER_VALUE: Long = 16

    /**
     * 値 1 個が使うホストのヒープの見積もり（text・bytes の中身を除く。#1293）。JVM の圧縮参照（オブジェクトの頭 12 バイト、配列の頭
     * 16 バイト、8 バイト揃え）で、親の中の参照 4 バイトを含めて数える:
     *
     * - integer・float: 24 + 4 = 28
     * - text: 値 16 + `String` 24 + `byte[]` の頭と揃え 22 + 4 = 66（中身は 1 バイトにつき 2 バイトで別に数える。22 は、いちばん重い
     *   1 バイトの text の `byte[]` 24 から、その 2 バイトを引いた値）
     * - 配列: 本体 32 + 要素の配列の頭と揃え 20 まで + 4 = 56
     * - 表: 本体 40 + キーと値の配列の頭と揃え 20 まで × 2 + 4 = 84
     *
     * 空でない表には必ずキーがあるので、表の見出しとキー 1 個を組にすると (84 + 66) ÷ 2 = 75。残りはどれも 66 以下なので、どんな形でも
     * 平均は 75 を超えない。8 の倍数に切り上げて 80。値の型の欄を変えたら求め直す（`DeviceValueFootprintTest` が見張る）
     */
    const val VALUE_FOOTPRINT_BYTES: Long = 80

    /** [values] の text（UTF-8）と bytes の中身の合計のバイト数（入れ子の中も。[DeviceValue.payloadBytes]） */
    fun payloadBytes(values: List<DeviceValue>): Long = values.sumOf { it.payloadBytes() }

    /** [values] の値の数（見出し・キー・入れ子の中も数える） */
    fun totalValues(values: List<DeviceValue>): Long = values.sumOf { it.totalValues().toLong() }

    /** [values] が、数（既定は [MAX_VALUES]）・段（[MAX_DEPTH]）・中身のバイト数（既定は [MAX_PAYLOAD_BYTES]）の上限に収まるか */
    fun fits(values: List<DeviceValue>, maxValues: Int = MAX_VALUES, maxPayloadBytes: Int = MAX_PAYLOAD_BYTES): Boolean =
        totalValues(values) <= maxValues && values.all { it.depth() <= MAX_DEPTH } && payloadBytes(values) <= maxPayloadBytes

    /** 引数 [args] の呼び出し 1 回の燃料（直接のメソッドが使った分と結果の分は別） */
    fun callFuel(args: List<DeviceValue>): Long = CALL_FUEL + resultFuel(args)

    /** 結果 [values] を受け取る燃料 */
    fun resultFuel(values: List<DeviceValue>): Long = payloadBytes(values) * FUEL_PER_BYTE + totalValues(values) * FUEL_PER_VALUE

    /**
     * [message] を [MAX_ERROR_MESSAGE_BYTES]（UTF-8）以下に収める。超えるときは、文字（サロゲートの対）の途中で切らずに末尾を落とす。
     * 対になっていないサロゲートは `?` にする。[utf8Length] はそれを 1 バイトと数え、ゲストへ書く側は U+FFFD（3 バイト）にするので、
     * そろえないと上限より多く書く（#1293）
     */
    fun truncateMessage(message: String): String {
        if (utf8Length(message) <= MAX_ERROR_MESSAGE_BYTES) return wellFormedText(message)
        var bytes = 0L
        var i = 0
        while (i < message.length) {
            val c = message[i]
            val pair = Character.isHighSurrogate(c) && i + 1 < message.length && Character.isLowSurrogate(message[i + 1])
            val n = when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                pair -> 4
                Character.isSurrogate(c) -> 1
                else -> 3
            }
            if (bytes + n > MAX_ERROR_MESSAGE_BYTES) break
            bytes += n
            i += if (pair) 2 else 1
        }
        return wellFormedText(message.substring(0, i))
    }

    /** UTF-8 にしたときのバイト数（対になっていないサロゲートは 1 バイト） */
    fun utf8Length(s: String): Long {
        var n = 0L
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c.code < 0x80 -> n += 1
                c.code < 0x800 -> n += 2
                Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> {
                    n += 4
                    i++
                }
                Character.isSurrogate(c) -> n += 1
                else -> n += 3
            }
            i++
        }
        return n
    }
}
