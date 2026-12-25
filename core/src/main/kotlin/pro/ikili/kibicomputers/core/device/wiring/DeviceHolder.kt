package pro.ikili.kibicomputers.core.device.wiring

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.api.device.Device

/**
 * 位置から引けるデバイスの持ち主（画面・キーボードのブロックなど。#129、ADR 0129）。接続層のブロックエンティティが実装し、
 * [DeviceRegistry] に位置のキー [K] で載せる。マシンの結線（[MachineWiring]）は、使うたびに登録表から引き直し、持ち主の参照を
 * 持ち続けない。
 *
 * スレッド: どれもサーバーのメインスレッドから呼ぶ。
 */
@ApiStatus.Internal
public interface DeviceHolder<K : Any> {
    /** 今の address（まだなければ作る。#65） */
    public val deviceAddress: String

    /**
     * address を新しく振り直す（同じマシンに同じ address のデバイスがもうつながっていたとき。ブロックの複製など）。
     * 振り直した値はセーブデータに書く（印を付ける）。[shareable] なら、先につないでいたマシンは新しい address でつなぎ直す
     */
    public fun reassignDeviceAddress()

    /** つなぐデバイスを作る。つなぐたびに新しく作る（満杯なら呼ばれない） */
    public fun createDevice(): Device

    /** [device] をマシンにつないだ（画面なら、その表示デバイスを映す） */
    public fun onConnected(device: Device) {}

    /**
     * [device] をマシンから外す（外す直前に呼ぶ。[device] はまだつながっている）。[removed] なら、持ち主が登録表から外れた
     * （壊れた・アンロードした）
     */
    public fun onDisconnected(device: Device, removed: Boolean) {}

    /**
     * このデバイスをつないだマシンが、続けて探す候補（画面の前のキーボードなど。決まった順）。中継で届いた候補は、
     * [relayable] なものだけつなぐ。中継は1段だけ（中継で届いたものの [relayKeys] は見ない）
     */
    public fun relayKeys(): List<K> = emptyList()

    /** 中継（ほかのデバイスの [relayKeys]）で届いたときもつなぐか（キーボードは `true`） */
    public val relayable: Boolean get() = false

    /**
     * 排他の単位（#153、ADR 0153）。同じもの（`===`）を返す登録どうしは1つのデバイスとみなし、どれか1つの登録を通して
     * 1台のマシンにだけつなぐ（[DeviceRegistry.Entry.owner] に加えて、同じ実体のほかの位置もふさぐ）。`null` なら実体ではまとめない
     * （内蔵のデバイス）。他 MOD のデバイスのアダプター（[ExternalDeviceHolder]）は、能力が返した生の `Device` を返す。
     * 登録表に載せるときに1回だけ読み、その登録の間は変えない
     */
    public val exclusionKey: Any? get() = null

    /**
     * 複数のマシンが同時につないでよいか（#1295）。既定は `false`（つながるマシンは1台。画面・キーボード・ドライブ・他 MOD の
     * デバイス）。`true` は、KiBi 自身の汎用のデバイス（在庫・エネルギー・センサー・レッドストーン。#154・#156・#158〜#161）の持ち主が返す。
     * 登録表に載せるときに1回だけ読み、その登録の間は変えない。`true` なら [exclusionKey] は `null`（[DeviceRegistry.register] が確かめる）
     *
     * 共有の持ち主の決まり:
     * - 持ち主は位置に1つ。デバイスはつなぐたびに作り（[createDevice]）、[onConnected]・[onDisconnected] はマシンごとに呼ばれる。
     *   持ち主は「今つないでいるデバイス」を1つだけ覚えない
     * - 機械の側の状態とセンサーの走査は位置で1つにし、つないでいる台数に比例させない
     * - 操作は後勝ちで、不可分なのは1回の呼び出しの中だけ。direct のメソッドは、複数のマシンのスレッドから同時に呼ばれる
     */
    public val shareable: Boolean get() = false

    /**
     * [host] の結線が、この持ち主をつないでよいか（#153、ADR 0153）。既定は `true`（内蔵は、隣に載っていればどの結線もつなぐ）。
     * 他 MOD のデバイスのアダプターは、その位置を [ExternalDeviceSlots.offer] した結線（能力をその面で出している結線）だけ `true` を返す。
     * 位置ごとに1つのアダプターを、面ごとの出し分け（上面にだけ出すなど）に関係なく、ほかの面のケースがつなぐのを防ぐ。
     * 手放された（`false` になった）持ち主は、結線が次のつなぎ直しで外す
     */
    public fun isOfferedTo(host: MachineWiring.Host<K>): Boolean = true
}
