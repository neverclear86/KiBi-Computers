package pro.ikili.kibicomputers.core.wasi.p2

import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.core.device.CallError
import pro.ikili.kibicomputers.core.device.CallResult
import pro.ikili.kibicomputers.core.device.DeviceCallException
import pro.ikili.kibicomputers.core.device.DeviceInfo
import pro.ikili.kibicomputers.core.device.DeviceLimits
import pro.ikili.kibicomputers.core.device.DeviceValueCodec
import pro.ikili.kibicomputers.core.kernel.ResourceLimitException
import pro.ikili.kibicomputers.core.kernel.process.ComponentSuspend
import pro.ikili.kibicomputers.core.kernel.process.DeviceInvokeStart
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.kernel.vfs.fsError
import pro.ikili.kibicomputers.core.runtime.HostCost
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonValue
import pro.ikili.kibicomputers.core.wasi.kibi.KibiDevice
import pro.ikili.kibicomputers.core.wasi.kibi.KibiErrors
import pro.ikili.kibicomputers.core.wasi.p2.P2.body

/**
 * `kibi:device/bus`・`kibi:device/bus-poll` の p2 の実装（#685。ADR 0685）。意味は p1 と同じ（ADR 0077）:
 *
 * - `open`: 36 バイトでない address は `detached`。[ResourceLimitException] は `kernel(nfile)`、[FsException] はその errno のまま `kernel(…)`（表が満杯なら `mfile`）
 * - `invoke`・`start` の引数は p1 の lift と同じ順・同じコード（method が 64 バイトを超えたら `name-too-long`、引数の並びは [DeviceValueCodec]）
 * - `invoke` は待ちうる関数（[WasiP2Io.waiting]。#800）。待機点型では p1 の UNWIND と同じく巻き戻して待ち、ブロッキング型（と作っている途中）は
 *   `ctx.invokeDevice` で待つ。待機点型で、メインスレッドのメソッドを呼んだときにホストの表が満杯なら `kernel(mfile)`（`pending-call` を置けない。
 *   ブロッキング型では置かないのでならない。p1 の待機点型と同じ差）
 * - `start` の `pending-call` の数（`MAX_PENDING_CALLS`）は fd 表と p2 の表を合わせて数え、超えたら `kernel(again)`。1 台の合計（`MAX_PENDING_CALLS_PER_MACHINE`。#1396）も同じ
 * - 燃料は p1 と同じ（`list-devices`・`methods` は件数分、`invoke`・`start`・`take` はカーネルが払う）
 */
internal object KibiP2Device {
    const val BUS: String = "kibi:device/bus"
    const val BUS_POLL: String = "kibi:device/bus-poll"
    const val TYPES: String = "kibi:device/types"

    const val DEVICE: String = "device"
    const val PENDING_CALL: String = "pending-call"

    // call-error の判別子（宣言の順）
    private const val CALL_ERROR_KERNEL = 0
    private const val CALL_ERROR_DETACHED = 1
    private const val CALL_ERROR_NO_SUCH_METHOD = 2
    private const val CALL_ERROR_BAD_ARGUMENTS = 3
    private const val CALL_ERROR_FAILED = 4

    fun functions(t: WasiP2Types): Map<String, Map<String, P2Function>> {
        val bus = mapOf(
            "list-devices" to body(HostCost.CALL) { ctx, _ ->
                val entries = ctx.listDevices()
                ctx.hostWork.add(entries.size * KibiDevice.DEVICE_LIST_FUEL_PER_ENTRY)
                CanonValue.Items(entries.map(::deviceInfo))
            },
            "[static]device.open" to body(HostCost.CALL) { ctx, a ->
                callResult {
                    val address = P2.str(a[0])
                    if (address.toByteArray(Charsets.UTF_8).size != KibiDevice.ADDRESS_LENGTH) throw DeviceCallException(CallError.Detached)
                    CanonValue.Handle(ctx.openDevice(address, KibiP2.placement(ctx, DEVICE)))
                }
            },
            "[method]device.info" to body(HostCost.CALL) { ctx, a -> deviceInfo(ctx.deviceInfo(KibiP2.handle(ctx, a[0], DEVICE))) },
            "[method]device.methods" to body(HostCost.CALL) { ctx, a ->
                val list = ctx.deviceMethods(KibiP2.handle(ctx, a[0], DEVICE))
                ctx.hostWork.add(list.size * KibiDevice.DEVICE_LIST_FUEL_PER_ENTRY)
                CanonValue.Items(list.map { CanonValue.Fields(listOf(CanonValue.str(it.name), CanonValue.Bool(it.mainThread))) })
            },
            "[method]device.invoke" to WasiP2Io.waiting(HostCost.CALL) { ctx, w, a -> invoke(ctx, w, a) },
            "[method]device.start" to body(HostCost.CALL) { ctx, a ->
                callResult {
                    val (method, args) = callArgs(a[1], a[2])
                    CanonValue.Handle(ctx.startDeviceCall(KibiP2.handle(ctx, a[0], DEVICE), method, args, KibiP2.placement(ctx, PENDING_CALL)))
                }
            },
            "[method]pending-call.take" to body(HostCost.CALL) { ctx, a ->
                val result = try {
                    ctx.takeDeviceCall(KibiP2.handle(ctx, a[0], PENDING_CALL))
                } catch (e: FsException) {
                    CallResult.Error(KibiDevice.kernelError(e))
                }
                when (result) {
                    null -> CanonValue.NONE
                    is CallResult.Values -> CanonValue.some(CanonValue.ok(KibiP2.values(result.values)))
                    is CallResult.Error -> CanonValue.some(CanonValue.err(callError(result.error)))
                }
            },
        )
        val busPoll = mapOf("subscribe" to body(HostCost.CALL) { ctx, a -> KibiP2.subscribe(ctx, a[0], PENDING_CALL) })
        return mapOf(TYPES to emptyMap(), BUS to bus, BUS_POLL to busPoll)
    }

    /**
     * `[method]device.invoke`。巻き戻せるとき（#800）は、デバイスを 1 回だけ引いて始め（`ctx.beginDeviceInvoke`）、メインスレッドのメソッドは
     * `pending-call` をホストの表の隠れた項目に置いて巻き戻す。巻き直して着いたら、引数を確かめ直さずにその結果を受け取って閉じる
     * （メソッドは 1 回だけ走る）。巻き戻せないとき（ブロッキング型・作っている途中）は `ctx.invokeDevice` でスレッドを持って待つ。
     * 巻き戻したら `null`（戻り値は捨てられる）
     */
    private fun invoke(ctx: ProcessContext, w: WasiP2Io.Waiter, a: List<CanonValue>): CanonValue? {
        val s = w.suspend
        if (w.resumed) {
            // 巻き直して着いたのに待ちがない（コンポーネントは保存できないので起きないはず）: やり直すとメソッドが二重に走りうるので、やり直さない
            val pending = s.pendingInvoke ?: return CanonValue.err(callError(CallError.INTERRUPTED))
            return takeOrUnwind(ctx, w, pending)
        }
        s.pendingInvoke?.let {
            // 新しい呼び出しなのに前の呼び出しが残っている（起きないはず）。閉じてから最初から行う
            s.pendingInvoke = null
            KibiP2.discard(ctx, it.slot)
        }
        if (!w.canUnwind()) {
            return callResult {
                val (method, args) = callArgs(a[1], a[2])
                KibiP2.values(ctx.invokeDevice(KibiP2.handle(ctx, a[0], DEVICE), method, args))
            }
        }
        return callFailure {
            val (method, args) = callArgs(a[1], a[2])
            val device = KibiP2.handle(ctx, a[0], DEVICE)
            when (val started = ctx.beginDeviceInvoke(device, method, args, mayWait = true, KibiP2.placement(ctx, PENDING_CALL))) {
                is DeviceInvokeStart.Done -> fromResult(started.result)
                is DeviceInvokeStart.Waiting -> {
                    val p = ComponentSuspend.PendingInvoke(started.callFd, started.key)
                    s.pendingInvoke = p
                    takeOrUnwind(ctx, w, p)
                }
            }
        }
    }

    /** [pending] の結果があれば受け取って表から外し、なければその key で巻き戻して `null` */
    private fun takeOrUnwind(ctx: ProcessContext, w: WasiP2Io.Waiter, pending: ComponentSuspend.PendingInvoke): CanonValue? {
        val s = w.suspend
        val interrupted = CanonValue.err(callError(CallError.INTERRUPTED))
        val handle = ctx.withKernelLock { (P2.tableLocked(ctx)[pending.slot] as? KernelEntry)?.takeIf { it.label == PENDING_CALL }?.handle }
        if (handle == null) {
            // 表の項目がもうない（起きないはず）
            s.pendingInvoke = null
            return interrupted
        }
        val result = try {
            ctx.takeDeviceCall(handle)
        } catch (e: FsException) {
            // 項目がもう pending-call でない（起きないはず）
            s.pendingInvoke = null
            KibiP2.discard(ctx, pending.slot)
            return interrupted
        }
        if (result == null) {
            w.unwind(listOf(pending.key), null)
            return null
        }
        s.pendingInvoke = null
        KibiP2.discard(ctx, pending.slot)
        return fromResult(result)
    }

    private fun fromResult(r: CallResult): CanonValue = when (r) {
        is CallResult.Values -> CanonValue.ok(KibiP2.values(r.values))
        is CallResult.Error -> CanonValue.err(callError(r.error))
    }

    /** `result<T, call-error>`。[FsException] はその errno のまま `kernel(error-code)`、[ResourceLimitException] は `kernel(nfile)` */
    private inline fun callResult(block: () -> CanonValue): CanonValue = checkNotNull(callFailure { CanonValue.ok(block()) })

    /** [block] の失敗を `err(call-error)` にする（[callResult] と同じ書き換え。[block] は結果の値をそのまま返す） */
    private inline fun callFailure(block: () -> CanonValue?): CanonValue? = try {
        block()
    } catch (e: FsException) {
        CanonValue.err(callError(KibiDevice.kernelError(e)))
    } catch (e: DeviceCallException) {
        CanonValue.err(callError(e.error))
    } catch (e: ResourceLimitException) {
        CanonValue.err(callError(CallError.Kernel(Errno.NFILE)))
    }

    /** `invoke`・`start` の method と args を、p1 の lift と同じ順・同じ上限で確かめる */
    @Throws(FsException::class)
    private fun callArgs(methodValue: CanonValue, argsValue: CanonValue): Pair<String, List<DeviceValue>> {
        val method = P2.str(methodValue)
        KibiP2.checkBytes(method, DeviceLimits.MAX_METHOD_BYTES, Errno.NAMETOOLONG, "method")
        return method to liftValues((argsValue as CanonValue.Items).items)
    }

    /** 引数の `list<value>` を読む。上限と誤りは p1 の `P1Canonical.liftDeviceValues` と同じ */
    @Throws(FsException::class)
    fun liftValues(items: List<CanonValue>): List<DeviceValue> {
        if (items.size > DeviceLimits.MAX_VALUES) fsError(Errno.TOOBIG, "引数は ${DeviceLimits.MAX_VALUES} 個まで（${items.size}）")
        return DeviceValueCodec.lift(CanonValues(items))
    }

    /** 汎用の lift が読んだ `list<value>`。中身の燃料は、汎用の lift がもう払っている */
    private class CanonValues(private val items: List<CanonValue>) : DeviceValueCodec.Source {
        override val size: Int get() = items.size

        private fun case(index: Int): CanonValue.Case = items[index] as CanonValue.Case

        override fun tag(index: Int): Int = case(index).index

        override fun count(index: Int): Long = (case(index).payload as CanonValue.I32).value.toLong() and 0xffff_ffffL

        override fun length(index: Int): Long {
            val c = case(index)
            return if (c.index == DeviceValueCodec.TEXT) {
                DeviceLimits.utf8Length(P2.str(checkNotNull(c.payload)))
            } else {
                (c.payload as CanonValue.Bytes).bytes.size.toLong()
            }
        }

        override fun onPayload(bytes: Long) = Unit

        override fun read(index: Int): DeviceValue {
            val c = case(index)
            return when (c.index) {
                DeviceValueCodec.NONE -> DeviceValue.none()
                DeviceValueCodec.INTEGER -> DeviceValue.of((c.payload as CanonValue.I64).value)
                DeviceValueCodec.FLOAT -> DeviceValue.of((c.payload as CanonValue.F64).value)
                DeviceValueCodec.BOOLEAN -> DeviceValue.of((c.payload as CanonValue.Bool).value)
                DeviceValueCodec.TEXT -> DeviceValue.of(P2.str(checkNotNull(c.payload)))
                else -> DeviceValue.of((c.payload as CanonValue.Bytes).bytes)
            }
        }
    }

    private fun deviceInfo(d: DeviceInfo): CanonValue = CanonValue.Fields(listOf(CanonValue.str(d.address), CanonValue.str(d.kind)))

    private fun callError(e: CallError): CanonValue = when (e) {
        is CallError.Kernel -> CanonValue.Case(CALL_ERROR_KERNEL, CanonValue.Case(KibiErrors.code(e.errno), null))
        CallError.Detached -> CanonValue.Case(CALL_ERROR_DETACHED, null)
        CallError.NoSuchMethod -> CanonValue.Case(CALL_ERROR_NO_SUCH_METHOD, null)
        is CallError.BadArguments -> CanonValue.Case(CALL_ERROR_BAD_ARGUMENTS, CanonValue.str(e.message))
        is CallError.Failed -> CanonValue.Case(CALL_ERROR_FAILED, CanonValue.str(e.message))
    }
}
