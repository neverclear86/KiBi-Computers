package pro.ikili.kibicomputers.core.kernel.event

import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.api.device.wellFormedText
import pro.ikili.kibicomputers.core.device.DeviceLimits

/**
 * カーネルのイベント（変更できない値。保存の対象）。キューへの同報では、同じものを共有する。
 *
 * [type] は種類（例: タイマーなら #64 が決める名前）。[source] は出したもの（デバイスの識別子など。なければ ""）。
 * 値はデバイスの値と同じ型（#1293）。`none` も、そのままの位置で運ぶ。
 * 大きさは [EventLimits] の範囲まで（種類は 1..`MAX_TYPE_BYTES`、出したものは `MAX_SOURCE_BYTES` まで、値は配列・表の見出しと中身も数えて
 * `MAX_VALUES` 個まで、text と bytes の中身の合計は `MAX_PAYLOAD_BYTES` まで）。入れ子は [DeviceLimits.MAX_DEPTH] 段まで。
 * 超えたら [IllegalArgumentException]。
 */
internal class KernelEvent(
    type: String,
    val source: String = "",
    values: List<DeviceValue> = emptyList(),
) {
    /** 種類。対になっていないサロゲートは `?` にして持つ（大きさに数えるバイト数と、ゲストへ書くバイト数をそろえる。#1293） */
    val type: String = wellFormedText(type)

    /** 値の並び（作るときに写す） */
    val values: List<DeviceValue> = if (values.isEmpty()) emptyList() else values.toList()

    /**
     * マシン全体で溜める量に数える見積もり（バイト）。作るときに求めて持つ。
     *
     * `EVENT_OVERHEAD_BYTES` + 種類（`OBJECT_OVERHEAD_BYTES` + UTF-8 のバイト数）+ 出したもの（空でなければ同じく）
     * + 値ごと（入れ子の中とキーも）に `EVENT_VALUE_OVERHEAD_BYTES`（text・bytes はさらに `OBJECT_OVERHEAD_BYTES` + 中身のバイト数、
     * 配列は `OBJECT_OVERHEAD_BYTES`、表は `OBJECT_OVERHEAD_BYTES` × 2）
     */
    val footprint: Int

    init {
        val typeBytes = DeviceLimits.utf8Length(type).toInt()
        require(typeBytes in 1..EventLimits.MAX_TYPE_BYTES) { "イベントの種類は 1..${EventLimits.MAX_TYPE_BYTES} バイト（$typeBytes）" }
        val sourceBytes = DeviceLimits.utf8Length(source).toInt()
        require(sourceBytes <= EventLimits.MAX_SOURCE_BYTES) { "出したものは ${EventLimits.MAX_SOURCE_BYTES} バイトまで（$sourceBytes）" }
        require(DeviceLimits.fits(this.values, EventLimits.MAX_VALUES, EventLimits.MAX_PAYLOAD_BYTES)) {
            "値は（見出し・入れ子の中も数えて）${EventLimits.MAX_VALUES} 個、${DeviceLimits.MAX_DEPTH} 段、文字列とバイト列の合計 ${EventLimits.MAX_PAYLOAD_BYTES} バイトまで"
        }
        var size = EventLimits.EVENT_OVERHEAD_BYTES + EventLimits.OBJECT_OVERHEAD_BYTES + typeBytes
        if (sourceBytes > 0) size += EventLimits.OBJECT_OVERHEAD_BYTES + sourceBytes
        // 上限を確かめた後なので、たどる数も段も小さい
        size += this.values.sumOf(::valueFootprint)
        footprint = size
    }

    override fun equals(other: Any?): Boolean =
        other is KernelEvent && type == other.type && source == other.source && values == other.values

    override fun hashCode(): Int = (type.hashCode() * 31 + source.hashCode()) * 31 + values.hashCode()

    /** [v] と、入れ子の中の値の見積もり */
    private fun valueFootprint(v: DeviceValue): Int = EventLimits.EVENT_VALUE_OVERHEAD_BYTES + when (v.type) {
        DeviceValue.Type.TEXT, DeviceValue.Type.BYTES -> EventLimits.OBJECT_OVERHEAD_BYTES + v.payloadBytes().toInt()
        DeviceValue.Type.ARRAY -> EventLimits.OBJECT_OVERHEAD_BYTES + v.elementsUnsafe().sumOf(::valueFootprint)
        DeviceValue.Type.TABLE ->
            2 * EventLimits.OBJECT_OVERHEAD_BYTES + v.keysUnsafe().sumOf(::valueFootprint) + v.elementsUnsafe().sumOf(::valueFootprint)
        else -> 0
    }

    override fun toString(): String = "KernelEvent(type=$type, source=$source, values=$values)"
}
