package pro.ikili.kibicomputers.core.device

import pro.ikili.kibicomputers.api.device.Device
import pro.ikili.kibicomputers.api.device.DeviceContext
import pro.ikili.kibicomputers.api.device.DeviceMethods
import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.core.kernel.Machine
import pro.ikili.kibicomputers.core.kernel.event.KernelEvent

/**
 * [DeviceBus] につないだデバイス1つ（#65）。つないだときに読んだ種類とメソッドの表を持ち、[DeviceContext] としてデバイスに渡す。
 * 変わらない値と、外れたかの印だけを持つ（どのスレッドから読んでもよい）。
 */
internal class AttachedDevice(
    val bus: DeviceBus,
    override val address: String,
    val kind: String,
    val device: Device,
    val methods: DeviceMethods,
) : DeviceContext {
    /** 一覧に載せる情報（[DeviceBus.list]・`info`） */
    val info: DeviceInfo = DeviceInfo(address, kind)

    /** メソッドの一覧（WIT の `methods`。登録した順）。メソッドの表は変わらないので、つないだときに1回だけ作る（#66） */
    val methodInfos: List<MethodInfo> = methods.names.map { name ->
        MethodInfo(name, checkNotNull(methods.find(name)).mainThread)
    }

    /** つないだマシン */
    val machine: Machine get() = bus.machine

    /** まだつないでいる（外したら `false`。戻らない） */
    @Volatile
    var attached: Boolean = true

    /**
     * 接続のイベント `device-attached` を出した（#67、ADR 0067）。立っているものだけ、外したときに `device-detached` を出す。
     * [DeviceBus] の書き込みのロックの中だけで読み書きする
     */
    var announced: Boolean = false

    override fun postEvent(kind: String, vararg values: DeviceValue): Boolean {
        if (!attached) return false
        if (DeviceLimits.utf8Length(kind) > DeviceLimits.MAX_EVENT_BYTES) return false
        val event = try {
            KernelEvent(kind, address, values.toList())
        } catch (e: IllegalArgumentException) {
            // 名前が空・値が多すぎる・大きすぎる・入れ子が深すぎる（EventLimits）
            return false
        }
        bus.machine.postEvent(event)
        return true
    }

    override fun toString(): String = "AttachedDevice($address, $kind)"
}
