package pro.ikili.kibicomputers.core.wasi.p1

import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.core.device.CallError
import pro.ikili.kibicomputers.core.device.CallResult
import pro.ikili.kibicomputers.core.device.DeviceInfo
import pro.ikili.kibicomputers.core.device.DeviceLimits
import pro.ikili.kibicomputers.core.device.MethodInfo
import pro.ikili.kibicomputers.core.kernel.event.EventBatch
import pro.ikili.kibicomputers.core.kernel.event.EventValue
import pro.ikili.kibicomputers.core.kernel.fd.PipeFds
import pro.ikili.kibicomputers.core.kernel.process.ExitStatus
import pro.ikili.kibicomputers.core.kernel.process.ProcessArgs
import pro.ikili.kibicomputers.core.kernel.tty.TtySizeInfo
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.kernel.vfs.fsError
import pro.ikili.kibicomputers.core.runtime.HostFuel
import pro.ikili.kibicomputers.core.runtime.HostWork
import pro.ikili.kibicomputers.core.runtime.WasmMemory
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmTrapKind
import pro.ikili.kibicomputers.core.wasi.WasiUtf8
import pro.ikili.kibicomputers.core.wasi.kibi.KibiAccess
import pro.ikili.kibicomputers.core.wasi.kibi.KibiErrors
import pro.ikili.kibicomputers.core.wasi.kibi.KibiFs
import pro.ikili.kibicomputers.core.wasi.kibi.KibiProcess
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * p1 向けの独自拡張の import（#73。ADR 0073 の Q2-B）に要る、Canonical ABI の最小限の lift・lower（`kibi:io` は #75）。
 * Component Model の層（#264。`runtime.component.canon`）とは、範囲外・UTF-8 の誤りを error-code で返す点などが意図して違うので、置き換えていない（ADR 0264）。
 *
 * 配置は Canonical ABI どおり（リトルエンディアン、wasm32）:
 * - `list<T>`・`string`: `{ ptr: i32 @0, len: i32 @4 }`（8 / 4）
 * - `result<own<_>, error-code>`・`result<u32, error-code>`: `{ tag: u8 @0, payload @4 }`（ok ならハンドル・値 i32、err なら判別子 u8。8 / 4）
 * - `result<_, error-code>`: `{ tag: u8 @0, err: u8 @1 }`（2 / 1）
 * - `result<u64, error-code>`: `{ tag: u8 @0, ok: u64 @8 | err: u8 @8 }`（16 / 8。#426）
 * - `result<pipe-ends, error-code>`: `{ tag: u8 @0, ok: { read: u32 @4, write: u32 @8 } | err: u8 @4 }`（12 / 4）
 * - `result<mode, error-code>`（8 個までのフラグ）: `{ tag: u8 @0, ok: u8 @1 | err: u8 @1 }`（2 / 1。#427）
 * - `result<size, error-code>`: `{ tag: u8 @0, ok: { columns: u32 @8, rows: u32 @12, generation: u64 @16 } | err: u8 @8 }`（24 / 8。#427）
 * - `result<event-batch, error-code>`: `{ tag: u8 @0, ok: { events.ptr @8, events.len @12, dropped: u64 @16 } | err: u8 @8 }`（24 / 8）
 * - `event`: `{ kind @0, source @8, values @16 }`（24 / 4）
 * - `event-value`: `{ tag: u8 @0, payload @8 }`（s64・f64 は 8 バイト、bool は u8、text・bytes は (ptr, len)。16 / 8）
 * - `tuple<string, string>`（`kibi:process` の env の要素）: `{ name.ptr @0, name.len @4, value.ptr @8, value.len @12 }`（16 / 4。#74）
 * - `fd-assign`: `{ fd: u32 @0, source.tag: u8 @4, source.parent: u32 @8 }`（12 / 4。#74）
 * - `result<option<exit-status>, error-code>`: `{ tag @0, ok: { opt_tag @4, status_tag @8, exited: u32 @12 | killed: { sig_is_some @12, sig @13 } }
 *   | err: u8 @4 }`（16 / 4。#74）
 * - `string` の結果（`get-cwd`）: `{ ptr @0, len @4 }`（8 / 4。`cabi_realloc` で場所を取る。#74）
 * - `list<process-info>` の結果（`list-processes`）: `{ ptr @0, len @4 }`（8 / 4）。`process-info` は
 *   `{ pid @0, parent-pid @4, state.tag: u8 @8, state.finished: exit-status @12, args.ptr @20, args.len @24, group @28 }`（32 / 4。#452・#1277）
 * - `list<mount-info>` の結果（`list-mounts`）: `{ ptr @0, len @4 }`（8 / 4）。`mount-info` は（72 / 8。#453）
 *   `{ point @0/@4, source @8/@12, kind: u8 @16, read-only @17, id @20, usage.tag @24, usage.some: fs-usage @32 }`、
 *   `fs-usage` は `{ total @0, used @8, available @16, total-entries.tag @24, total-entries.some @28, used-entries @32 }`（40 / 8）
 * - `list<disk-info>` の結果（`list-disks`）: `{ ptr @0, len @4 }`（8 / 4）。`disk-info` は
 *   `{ source @0/@4, capacity-bytes @8, max-entries @16, mount-point.tag @20, mount-point.ptr @24, mount-point.len @28 }`（32 / 8。#453）
 * - `kibi:device`（#77、ADR 0077）の `value`: `{ tag: u8 @0, payload @8 }`（16 / 8。判別子は none=0・integer=1・float=2・boolean=3・text=4・bytes=5 で、
 *   `event-value` とは番号が違う。ADR 0065）。`call-error`: `{ tag: u8 @0, payload @4 }`（12 / 4。`kernel` は error-code の u8、
 *   `bad-arguments`・`failed` は string）。`result<list<value>, call-error>`・`result<device, call-error>`・`result<pending-call, call-error>`:
 *   `{ tag @0, payload @4 }`（16 / 4）。`option<result<list<value>, call-error>>`: `{ tag @0, result @4 }`（20 / 4）。
 *   `device-info`: `{ address @0/@4, kind @8/@12 }`（16 / 4）。`method-info`: `{ name @0/@4, main-thread: u8 @8 }`（12 / 4）
 * - `kibi:computer/access`（#110、ADR 0110）の `result<access-info, error-code>`: `{ tag: u8 @0, ok: access-info @4 | err: u8 @4 }`（44 / 4）。
 *   `access-info` は `{ state: u8 @0, owner.tag: u8 @4, owner.some: player @8, members @24/@28, invites @32/@36 }`（40 / 4）、
 *   `player` は `{ name @0/@4, id @8/@12 }`（16 / 4）
 *
 * ゲストの引数の誤り（上限・UTF-8・範囲外）は [FsException]（`INVAL`・`FAULT`）で返し、呼んだ側が `error-code` にする。
 * 書き先（retptr）や `cabi_realloc` が返した場所の誤りは、書き先がないのでトラップ（Canonical ABI と同じ）。
 * 引数の `list`・`string` を読む関数は、要素の数（[HostFuel.LIST_ELEMENT]）と中身のバイト数（[HostFuel.bytes]）の燃料を、読む前に
 * [HostWork] に足す（#1268。上限を超えて読まずに断る分は足さない）。後の引数やハンドルの誤りで失敗しても、読んだ分は払う。
 * 引数の `list` の ptr が要素の align に揃っていないときもトラップ（Canonical ABI の lift と同じ。長さ 0 でも、その list のほかの検査より先に確かめる。#430）。
 * ただし list を複数取る関数（`spawn`）は引数の順に読むので、先に読む引数の誤り（error-code）が、あとの list の align のトラップより先に返ることがある（ADR 0073・0074）。
 */
internal object P1Canonical {
    /** ゲストの `cabi_realloc(0, 0, align, size)`。p1 の層が `ctx.callGuest { }` の中で呼ぶ */
    fun interface Realloc {
        fun alloc(align: Int, size: Int): Int
    }

    /** `result<own<_>, error-code>` の大きさ・align */
    const val HANDLE_RESULT_SIZE: Int = 8
    const val HANDLE_RESULT_ALIGN: Int = 4

    /** `result<_, error-code>` の大きさ・align */
    const val UNIT_RESULT_SIZE: Int = 2
    const val UNIT_RESULT_ALIGN: Int = 1

    /** `result<u64, error-code>`（`kibi:kernel/timers` の `read`）の大きさ・align */
    const val U64_RESULT_SIZE: Int = 16
    const val U64_RESULT_ALIGN: Int = 8

    /** `result<pipe-ends, error-code>`（`kibi:io/pipe.create`）の大きさ・align */
    const val PIPE_RESULT_SIZE: Int = 12
    const val PIPE_RESULT_ALIGN: Int = 4

    /** `result<flags, error-code>`（フラグが 8 個まで。`kibi:io/tty.get-mode`）の大きさ・align */
    const val U8_RESULT_SIZE: Int = 2
    const val U8_RESULT_ALIGN: Int = 1

    /** `result<size, error-code>`（`kibi:io/tty.get-size`）の大きさ・align */
    const val TTY_SIZE_RESULT_SIZE: Int = 24
    const val TTY_SIZE_RESULT_ALIGN: Int = 8

    /** `result<event-batch, error-code>` の大きさ・align */
    const val BATCH_RESULT_SIZE: Int = 24
    const val BATCH_RESULT_ALIGN: Int = 8

    /** `event` の大きさ・align */
    const val EVENT_SIZE: Int = 24
    const val EVENT_ALIGN: Int = 4

    /** `event-value` の大きさ・align */
    const val VALUE_SIZE: Int = 16
    const val VALUE_ALIGN: Int = 8

    /** `result<option<exit-status>, error-code>`（`kibi:process` の `status`）の大きさ・align */
    const val STATUS_RESULT_SIZE: Int = 16
    const val STATUS_RESULT_ALIGN: Int = 4

    /** `string` の結果（`get-cwd`）の大きさ・align */
    const val STRING_RESULT_SIZE: Int = 8
    const val STRING_RESULT_ALIGN: Int = 4

    /** `list<T>` の結果（`list-processes`）の大きさ・align */
    const val LIST_RESULT_SIZE: Int = 8
    const val LIST_RESULT_ALIGN: Int = 4

    /** `process-info`（`kibi:process` の `list-processes` の要素。#452）の大きさ・align */
    const val PROCESS_INFO_SIZE: Int = 32
    const val PROCESS_INFO_ALIGN: Int = 4

    /** `mount-info`（`kibi:fs/mounts` の `list-mounts` の要素。#453）の大きさ・align（u64 を含むので 8） */
    const val MOUNT_INFO_SIZE: Int = 72
    const val MOUNT_INFO_ALIGN: Int = 8

    /** `disk-info`（`kibi:fs/mounts` の `list-disks` の要素。#453）の大きさ・align */
    const val DISK_INFO_SIZE: Int = 32
    const val DISK_INFO_ALIGN: Int = 8

    /** `string`（`list<string>` の要素）の大きさ */
    private const val STRING_SIZE: Int = 8

    /** 引数の `list` の要素（`string`・`tuple<string, string>`・`fd-assign`）の align。どれも 4 */
    private const val LIST_ELEMENT_ALIGN: Int = 4

    /** `tuple<string, string>`（env の要素）の大きさ */
    const val ENV_ENTRY_SIZE: Int = 16

    /** `fd-assign` の大きさ */
    const val FD_ASSIGN_SIZE: Int = 12

    /** `event-value` の判別子 */
    const val VALUE_INTEGER: Int = 0
    const val VALUE_FLOAT: Int = 1
    const val VALUE_BOOLEAN: Int = 2
    const val VALUE_TEXT: Int = 3
    const val VALUE_BYTES: Int = 4

    /** `kibi:device/types` の `value` の判別子（`event-value` の [VALUE_INTEGER] などとは番号が違う。ADR 0065） */
    const val DEVICE_VALUE_NONE: Int = 0
    const val DEVICE_VALUE_INTEGER: Int = 1
    const val DEVICE_VALUE_FLOAT: Int = 2
    const val DEVICE_VALUE_BOOLEAN: Int = 3
    const val DEVICE_VALUE_TEXT: Int = 4
    const val DEVICE_VALUE_BYTES: Int = 5

    /** `kibi:device/types` の `value` の大きさ・align */
    const val DEVICE_VALUE_SIZE: Int = 16
    const val DEVICE_VALUE_ALIGN: Int = 8

    /** `kibi:device/types` の `call-error` の判別子 */
    const val CALL_ERROR_KERNEL: Int = 0
    const val CALL_ERROR_DETACHED: Int = 1
    const val CALL_ERROR_NO_SUCH_METHOD: Int = 2
    const val CALL_ERROR_BAD_ARGUMENTS: Int = 3
    const val CALL_ERROR_FAILED: Int = 4

    /** `result<T, call-error>`（`T` は `list<value>`・`device`・`pending-call`）の大きさ・align */
    const val CALL_RESULT_SIZE: Int = 16
    const val CALL_RESULT_ALIGN: Int = 4

    /** `option<result<list<value>, call-error>>`（`take`）の大きさ・align */
    const val TAKE_RESULT_SIZE: Int = 20
    const val TAKE_RESULT_ALIGN: Int = 4

    /** `device-info` の大きさ・align */
    const val DEVICE_INFO_SIZE: Int = 16
    const val DEVICE_INFO_ALIGN: Int = 4

    /** `method-info` の大きさ・align */
    const val METHOD_INFO_SIZE: Int = 12
    const val METHOD_INFO_ALIGN: Int = 4

    /** `result<access-info, error-code>` の大きさと align（#110） */
    const val ACCESS_RESULT_SIZE: Int = 44
    const val ACCESS_RESULT_ALIGN: Int = 4

    /** `player` の大きさと align（#110） */
    const val PLAYER_SIZE: Int = 16
    const val PLAYER_ALIGN: Int = 4

    /**
     * `list<string>` を読む。[ptr] が align 4 に揃っていなければトラップ、[len] が [maxCount] を超えたら要素を読まずに `INVAL`、要素のバイト数が [maxBytes] の外なら中身を読まずに `INVAL`、
     * 中身が正しい UTF-8 でなければ `INVAL`、配列・要素が線形メモリの外なら `FAULT`。
     * 確かめる順は ptr の align → len → 配列の範囲 → 各要素について（バイト数 → 範囲 → UTF-8）。ホストが読むのは最大で maxCount × (8 + maxBytes.last) バイト
     */
    @Throws(FsException::class)
    fun liftStringList(work: HostWork, memory: WasmMemory, ptr: Int, len: Int, maxCount: Int, maxBytes: IntRange): List<String> {
        checkListAlign(ptr, LIST_ELEMENT_ALIGN)
        val count = u32(len)
        if (count > maxCount) fsError(Errno.INVAL, "要素は $maxCount 個まで（$count）")
        work.add(count * HostFuel.LIST_ELEMENT)
        if (!P1.inBounds(memory, ptr, count * 8)) fsError(Errno.FAULT, "list の範囲が線形メモリの外")
        if (count == 0L) return emptyList()
        val out = ArrayList<String>(count.toInt())
        for (i in 0 until count.toInt()) {
            val base = ptr + i * 8
            val sp = memory.readI32(base)
            val sl = u32(memory.readI32(base + 4))
            if (sl < maxBytes.first || sl > maxBytes.last) fsError(Errno.INVAL, "文字列は ${maxBytes.first}..${maxBytes.last} バイト（$sl）")
            work.add(HostFuel.bytes(sl))
            if (!P1.inBounds(memory, sp, sl)) fsError(Errno.FAULT, "文字列の範囲が線形メモリの外")
            out += decodeUtf8(memory.read(sp, sl.toInt()))
        }
        return out
    }

    /**
     * `string`（引数の (ptr, len)）を読む。バイト数が [maxBytes] を超えたら中身を読まずに [tooLong]、範囲外なら `FAULT`、
     * 正しい UTF-8 でなければ `INVAL`
     */
    @Throws(FsException::class)
    fun liftString(work: HostWork, memory: WasmMemory, ptr: Int, len: Int, maxBytes: Int, tooLong: Errno): String {
        val n = u32(len)
        if (n > maxBytes) fsError(tooLong, "文字列は $maxBytes バイトまで（$n）")
        work.add(HostFuel.bytes(n))
        if (!P1.inBounds(memory, ptr, n)) fsError(Errno.FAULT, "文字列の範囲が線形メモリの外")
        return decodeUtf8(memory.read(ptr, n.toInt()))
    }

    /**
     * 引数と環境変数の合計の大きさの残り（[ProcessArgs.MAX_BYTES] から。数え方も [ProcessArgs.check] と同じ: 文字列のバイト数と終わりの NUL、
     * 環境変数は `名前=値`）。中身を読む前に [take] で引き、足りなければ `TOOBIG`
     */
    class ArgBudget(var remaining: Long = ProcessArgs.MAX_BYTES.toLong()) {
        @Throws(FsException::class)
        fun take(bytes: Long) {
            if (bytes > remaining) fsError(Errno.TOOBIG, "引数と環境変数が大きすぎる（上限 ${ProcessArgs.MAX_BYTES} バイト）")
            remaining -= bytes
        }
    }

    /**
     * `kibi:process` の `args`（`list<string>`）を読む。[ptr] が align 4 に揃っていなければトラップ、[len] が [maxCount] を超えたら要素を読まずに `TOOBIG`、配列・要素が範囲外なら `FAULT`、
     * 要素の中身を読む前に [budget] から引き（足りなければ `TOOBIG`）、正しい UTF-8 でなければ `INVAL`
     */
    @Throws(FsException::class)
    fun liftArgList(work: HostWork, memory: WasmMemory, ptr: Int, len: Int, maxCount: Int, budget: ArgBudget): List<String> {
        checkListAlign(ptr, LIST_ELEMENT_ALIGN)
        val count = u32(len)
        if (count > maxCount) fsError(Errno.TOOBIG, "引数は $maxCount 個まで（$count）")
        work.add(count * HostFuel.LIST_ELEMENT)
        if (!P1.inBounds(memory, ptr, count * 8)) fsError(Errno.FAULT, "list の範囲が線形メモリの外")
        val out = ArrayList<String>(count.toInt())
        for (i in 0 until count.toInt()) {
            val base = ptr + i * 8
            val sp = memory.readI32(base)
            val sl = u32(memory.readI32(base + 4))
            budget.take(sl + 1)
            work.add(HostFuel.bytes(sl))
            if (!P1.inBounds(memory, sp, sl)) fsError(Errno.FAULT, "文字列の範囲が線形メモリの外")
            out += decodeUtf8(memory.read(sp, sl.toInt()))
        }
        return out
    }

    /**
     * `kibi:process` の `env`（`list<tuple<string, string>>`）を読む。[ptr] が align 4 に揃っていなければトラップ、[len] が [maxCount] を超えたら要素を読まずに `TOOBIG`、
     * 配列・要素が範囲外なら `FAULT`、組の中身を読む前に [budget] から引き（足りなければ `TOOBIG`）、正しい UTF-8 でなければ `INVAL`
     */
    @Throws(FsException::class)
    fun liftEnvList(work: HostWork, memory: WasmMemory, ptr: Int, len: Int, maxCount: Int, budget: ArgBudget): List<Pair<String, String>> {
        checkListAlign(ptr, LIST_ELEMENT_ALIGN)
        val count = u32(len)
        if (count > maxCount) fsError(Errno.TOOBIG, "環境変数は $maxCount 組まで（$count）")
        work.add(count * HostFuel.LIST_ELEMENT)
        if (!P1.inBounds(memory, ptr, count * ENV_ENTRY_SIZE)) fsError(Errno.FAULT, "list の範囲が線形メモリの外")
        val out = ArrayList<Pair<String, String>>(count.toInt())
        for (i in 0 until count.toInt()) {
            val base = ptr + i * ENV_ENTRY_SIZE
            val np = memory.readI32(base)
            val nl = u32(memory.readI32(base + 4))
            val vp = memory.readI32(base + 8)
            val vl = u32(memory.readI32(base + 12))
            budget.take(nl + 1 + vl + 1)
            work.add(HostFuel.bytes(nl + vl))
            if (!P1.inBounds(memory, np, nl) || !P1.inBounds(memory, vp, vl)) fsError(Errno.FAULT, "文字列の範囲が線形メモリの外")
            out += decodeUtf8(memory.read(np, nl.toInt())) to decodeUtf8(memory.read(vp, vl.toInt()))
        }
        return out
    }

    /**
     * `kibi:process` の `fds`（`list<fd-assign>`）を読む。[ptr] が align 4 に揃っていなければトラップ、[len] が [maxCount] を超えたら要素を読まずに `INVAL`、配列が範囲外なら `FAULT`、
     * `fd-source` の判別子が 0（`parent`）・1（`closed`）でなければ `INVAL`。値は符号なしで広げる
     */
    @Throws(FsException::class)
    fun liftFdAssigns(work: HostWork, memory: WasmMemory, ptr: Int, len: Int, maxCount: Int): List<KibiProcess.FdAssign> {
        checkListAlign(ptr, LIST_ELEMENT_ALIGN)
        val count = u32(len)
        if (count > maxCount) fsError(Errno.INVAL, "fds は $maxCount 個まで（$count）")
        work.add(count * HostFuel.LIST_ELEMENT)
        if (!P1.inBounds(memory, ptr, count * FD_ASSIGN_SIZE)) fsError(Errno.FAULT, "list の範囲が線形メモリの外")
        val out = ArrayList<KibiProcess.FdAssign>(count.toInt())
        for (i in 0 until count.toInt()) {
            val base = ptr + i * FD_ASSIGN_SIZE
            val fd = u32(memory.readI32(base))
            out += when (val tag = memory.readU8(base + 4)) {
                0 -> KibiProcess.FdAssign(fd, u32(memory.readI32(base + 8)))
                1 -> KibiProcess.FdAssign(fd, null)
                else -> fsError(Errno.INVAL, "fd-source の判別子が不正（$tag）")
            }
        }
        return out
    }

    /** `option<u32>`（平らにした判別子と値）。値は符号なしで広げる。判別子が 0・1 でなければ `INVAL` */
    @Throws(FsException::class)
    fun liftOptionU32(isSome: Int, value: Int): Long? = when (isSome) {
        0 -> null
        1 -> u32(value)
        else -> fsError(Errno.INVAL, "option の判別子が不正（$isSome）")
    }

    /** `option<T>` の平らにした判別子。0 なら `false`（none）、1 なら `true`（some）、ほかは `null`（呼んだ側が `INVAL` にする） */
    fun liftOptionDisc(isSome: Int): Boolean? = when (isSome) {
        0 -> false
        1 -> true
        else -> null
    }

    /**
     * `flags`（[count] 個。32 個まで）の引数（平らにした i32）。宣言した下位 [count] ビットだけを読み、上のビットは捨てる
     * （Canonical ABI の lift と同じ。エラーにしない）
     */
    fun liftFlags(value: Int, count: Int): Int {
        require(count in 1..32) { "flags は 1..32 個（$count）" }
        return if (count == 32) value else value and ((1 shl count) - 1)
    }

    /** `u64` の引数（core の i64 のビット列）を 0..`Long.MAX_VALUE` にする。2^63 以上（`Long` で負）は `Long.MAX_VALUE` に頭打ち */
    fun u64Arg(v: Long): Long = if (v < 0) Long.MAX_VALUE else v

    /** `result<u64, error-code>` を [retPtr] に書く。[value] が `null` なら err（[error] は判別子）。使わない所は 0 にする */
    fun lowerU64Result(memory: WasmMemory, retPtr: Int, value: Long?, error: Int) {
        checkStore(memory, retPtr, U64_RESULT_SIZE, U64_RESULT_ALIGN)
        memory.write(retPtr, ByteArray(U64_RESULT_SIZE))
        if (value != null) {
            memory.writeI64(retPtr + 8, value)
        } else {
            memory.writeU8(retPtr, 1)
            memory.writeU8(retPtr + 8, error)
        }
    }

    /**
     * 1 バイトの ok を持つ `result<T, error-code>`（`T` は 8 個までの `flags` など）を [retPtr] に書く。
     * [value] が `null` なら err（[error] は判別子）。ok も err もオフセット 1
     */
    fun lowerU8Result(memory: WasmMemory, retPtr: Int, value: Int?, error: Int) {
        checkStore(memory, retPtr, U8_RESULT_SIZE, U8_RESULT_ALIGN)
        memory.writeU8(retPtr, if (value == null) 1 else 0)
        memory.writeU8(retPtr + 1, value ?: error)
    }

    /** `result<size, error-code>`（`kibi:io/tty.get-size`）を [retPtr] に書く。[info] が `null` なら err（[error] は判別子）。使わない所は 0 にする */
    fun lowerTtySizeResult(memory: WasmMemory, retPtr: Int, info: TtySizeInfo?, error: Int) {
        checkStore(memory, retPtr, TTY_SIZE_RESULT_SIZE, TTY_SIZE_RESULT_ALIGN)
        memory.write(retPtr, ByteArray(TTY_SIZE_RESULT_SIZE))
        if (info != null) {
            memory.writeI32(retPtr + 8, info.size.columns)
            memory.writeI32(retPtr + 12, info.size.rows)
            memory.writeI64(retPtr + 16, info.generation)
        } else {
            memory.writeU8(retPtr, 1)
            memory.writeU8(retPtr + 8, error)
        }
    }

    /** `result<own<_>, error-code>` を [retPtr] に書く。[handle] が `null` なら err（[error] は判別子） */
    fun lowerHandleResult(memory: WasmMemory, retPtr: Int, handle: Int?, error: Int) {
        checkStore(memory, retPtr, HANDLE_RESULT_SIZE, HANDLE_RESULT_ALIGN)
        if (handle != null) {
            memory.writeU8(retPtr, 0)
            memory.writeI32(retPtr + 4, handle)
        } else {
            memory.writeU8(retPtr, 1)
            memory.writeU8(retPtr + 4, error)
        }
    }

    /**
     * `result<option<exit-status>, error-code>` を [retPtr] に書く。[error] が `null` でなければ err（判別子）、そうでなければ ok で、
     * [status] が `null` なら none。使わない所は 0 にする
     */
    fun lowerStatusResult(memory: WasmMemory, retPtr: Int, status: ExitStatus?, error: Int?) {
        checkStore(memory, retPtr, STATUS_RESULT_SIZE, STATUS_RESULT_ALIGN)
        memory.write(retPtr, ByteArray(STATUS_RESULT_SIZE))
        if (error != null) {
            memory.writeU8(retPtr, 1)
            memory.writeU8(retPtr + 4, error)
            return
        }
        if (status == null) return
        memory.writeU8(retPtr + 4, 1)
        writeExitStatus(memory, retPtr + 8, status)
    }

    /**
     * `exit-status`（8 / 4）を [at] に書く: 判別子 u8 @0、`exited` は u32 @4、`killed` は `is_some` @4・`sig` @5。
     * 詰め物と使わない payload は書かないので、呼ぶ側が先に 0 で埋めておく
     */
    private fun writeExitStatus(memory: WasmMemory, at: Int, status: ExitStatus) {
        val tag = KibiProcess.statusTag(status)
        memory.writeU8(at, tag)
        when (tag) {
            0 -> memory.writeI32(at + 4, status.code)
            1 -> status.signal?.let {
                memory.writeU8(at + 4, 1)
                memory.writeU8(at + 5, KibiProcess.SIGNALS.indexOf(it))
            }
        }
    }

    /**
     * `list<process-info>` の結果（`list-processes`。#452、ADR 0452）を [retPtr] に書く。retptr の範囲と align を先に確かめ、
     * 場所は Canonical ABI の lower の順に [realloc] で取る: 外側の配列（align 4、32 × 件数）→ 要素ごとに `args` の配列
     * （align 4、8 × 個数）→ その各文字列（align 1）。0 件・0 バイトでも呼ぶ。
     * `process-info` の配置: `pid` @0、`parent-pid` @4、`state` の判別子 u8 @8、`finished` の `exit-status` @12（8 バイト）、
     * `args.ptr` @20、`args.len` @24、`group` @28。詰め物と使わない payload は 0
     */
    fun lowerProcessListResult(memory: WasmMemory, realloc: Realloc, retPtr: Int, entries: List<KibiProcess.Entry>) {
        checkStore(memory, retPtr, LIST_RESULT_SIZE, LIST_RESULT_ALIGN)
        val listPtr = alloc(memory, realloc, PROCESS_INFO_ALIGN, allocSize(entries.size, PROCESS_INFO_SIZE))
        for ((i, e) in entries.withIndex()) {
            val at = listPtr + i * PROCESS_INFO_SIZE
            memory.write(at, ByteArray(PROCESS_INFO_SIZE))
            memory.writeI32(at, e.pid)
            memory.writeI32(at + 4, e.parentPid)
            memory.writeU8(at + 8, e.state.ordinal)
            e.exit?.let { writeExitStatus(memory, at + 12, it) }
            val argsPtr = alloc(memory, realloc, LIST_ELEMENT_ALIGN, allocSize(e.args.size, STRING_SIZE))
            for ((j, arg) in e.args.withIndex()) {
                val (p, l) = lowerBytes(memory, realloc, arg)
                memory.writeI32(argsPtr + j * STRING_SIZE, p)
                memory.writeI32(argsPtr + j * STRING_SIZE + 4, l)
            }
            memory.writeI32(at + 20, argsPtr)
            memory.writeI32(at + 24, e.args.size)
            memory.writeI32(at + 28, e.group)
        }
        memory.writeI32(retPtr, listPtr)
        memory.writeI32(retPtr + 4, entries.size)
    }

    /**
     * `list<mount-info>` の結果（`list-mounts`。#453、ADR 0453）を [retPtr] に書く。retptr の範囲と align を先に確かめ、
     * 場所は Canonical ABI の lower の順に [realloc] で取る: 外側の配列（align 8、72 × 件数）→ 要素ごとに `point` → `source`
     * （どちらも align 1）。0 件・0 バイトでも呼ぶ。詰め物と使わない payload は 0。u32 を超える項目の数は u32 の最大で止める
     */
    fun lowerMountListResult(memory: WasmMemory, realloc: Realloc, retPtr: Int, entries: List<KibiFs.MountInfo>) {
        checkStore(memory, retPtr, LIST_RESULT_SIZE, LIST_RESULT_ALIGN)
        val listPtr = alloc(memory, realloc, MOUNT_INFO_ALIGN, allocSize(entries.size, MOUNT_INFO_SIZE))
        for ((i, e) in entries.withIndex()) {
            val at = listPtr + i * MOUNT_INFO_SIZE
            memory.write(at, ByteArray(MOUNT_INFO_SIZE))
            val (pp, pl) = lowerBytes(memory, realloc, utf8(e.point))
            memory.writeI32(at, pp)
            memory.writeI32(at + 4, pl)
            val (sp, sl) = lowerBytes(memory, realloc, utf8(e.source))
            memory.writeI32(at + 8, sp)
            memory.writeI32(at + 12, sl)
            memory.writeU8(at + 16, e.kind.ordinal)
            memory.writeU8(at + 17, if (e.readOnly) 1 else 0)
            memory.writeI32(at + 20, e.id)
            val u = e.usage ?: continue
            memory.writeU8(at + 24, 1)
            val ua = at + 32
            memory.writeI64(ua, u.totalBytes)
            memory.writeI64(ua + 8, u.usedBytes)
            memory.writeI64(ua + 16, u.availableBytes)
            u.totalEntries?.let {
                memory.writeU8(ua + 24, 1)
                memory.writeI32(ua + 28, u32Clamp(it))
            }
            memory.writeI32(ua + 32, u32Clamp(u.usedEntries))
        }
        memory.writeI32(retPtr, listPtr)
        memory.writeI32(retPtr + 4, entries.size)
    }

    /**
     * `list<disk-info>` の結果（`list-disks`。#453、ADR 0453）を [retPtr] に書く。場所は外側の配列（align 8、32 × 件数）→
     * 要素ごとに `source` → `mount-point`（some のときだけ。align 1）の順に [realloc] で取る。詰め物と使わない payload は 0
     */
    fun lowerDiskListResult(memory: WasmMemory, realloc: Realloc, retPtr: Int, entries: List<KibiFs.DiskInfo>) {
        checkStore(memory, retPtr, LIST_RESULT_SIZE, LIST_RESULT_ALIGN)
        val listPtr = alloc(memory, realloc, DISK_INFO_ALIGN, allocSize(entries.size, DISK_INFO_SIZE))
        for ((i, e) in entries.withIndex()) {
            val at = listPtr + i * DISK_INFO_SIZE
            memory.write(at, ByteArray(DISK_INFO_SIZE))
            val (sp, sl) = lowerBytes(memory, realloc, utf8(e.source))
            memory.writeI32(at, sp)
            memory.writeI32(at + 4, sl)
            memory.writeI64(at + 8, e.capacityBytes)
            memory.writeI32(at + 16, e.maxEntries)
            val point = e.mountPoint ?: continue
            memory.writeU8(at + 20, 1)
            val (mp, ml) = lowerBytes(memory, realloc, utf8(point))
            memory.writeI32(at + 24, mp)
            memory.writeI32(at + 28, ml)
        }
        memory.writeI32(retPtr, listPtr)
        memory.writeI32(retPtr + 4, entries.size)
    }

    /**
     * `result<access-info, error-code>`（`get-access`。#110、ADR 0110）を [retPtr] に書く。[info] が `null` なら err（[error] は判別子）。
     * retptr の範囲と align を先に確かめ、場所は Canonical ABI の lower の順（record の項目の順）に [realloc] で取る:
     * `owner`（some なら name → id）→ `members` の配列（align 4、16 × 件数）→ 各メンバーの name → id → `invites` の配列（align 4、8 × 件数）
     * → 各文字列。配列は 0 件でも呼ぶ。詰め物と使わない payload（none の owner、err のときの ok 側）は 0。結果の 44 バイトは最後に書く
     */
    fun lowerAccessInfoResult(memory: WasmMemory, realloc: Realloc, retPtr: Int, info: KibiAccess.AccessInfo?, error: Int) {
        checkStore(memory, retPtr, ACCESS_RESULT_SIZE, ACCESS_RESULT_ALIGN)
        val out = ByteBuffer.allocate(ACCESS_RESULT_SIZE).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        if (info == null) {
            out.put(0, 1.toByte())
            out.put(4, error.toByte())
            memory.write(retPtr, out.array())
            return
        }
        out.put(4, info.state.ordinal.toByte())
        val owner = info.owner
        if (owner != null) {
            val (np, nl) = lowerBytes(memory, realloc, utf8(owner.name))
            val (ip, il) = lowerBytes(memory, realloc, utf8(owner.id))
            out.put(8, 1.toByte())
            out.putInt(12, np).putInt(16, nl).putInt(20, ip).putInt(24, il)
        }
        val membersPtr = alloc(memory, realloc, PLAYER_ALIGN, allocSize(info.members.size, PLAYER_SIZE))
        for ((i, m) in info.members.withIndex()) {
            val at = membersPtr + i * PLAYER_SIZE
            memory.write(at, ByteArray(PLAYER_SIZE))
            val (np, nl) = lowerBytes(memory, realloc, utf8(m.name))
            memory.writeI32(at, np)
            memory.writeI32(at + 4, nl)
            val (ip, il) = lowerBytes(memory, realloc, utf8(m.id))
            memory.writeI32(at + 8, ip)
            memory.writeI32(at + 12, il)
        }
        val invitesPtr = alloc(memory, realloc, LIST_ELEMENT_ALIGN, allocSize(info.invites.size, STRING_SIZE))
        for ((i, name) in info.invites.withIndex()) {
            val at = invitesPtr + i * STRING_SIZE
            val (p, l) = lowerBytes(memory, realloc, utf8(name))
            memory.writeI32(at, p)
            memory.writeI32(at + 4, l)
        }
        out.putInt(28, membersPtr).putInt(32, info.members.size).putInt(36, invitesPtr).putInt(40, info.invites.size)
        memory.write(retPtr, out.array())
    }

    // ---- kibi:device（#77、ADR 0077） ----

    /**
     * `kibi:device` の引数の `list<value>` を読む。確かめる順は: [ptr] の align 8（違えば長さ 0 でもトラップ。#430）→ [len] が
     * [DeviceLimits.MAX_VALUES] を超えたら要素を読まずに `TOOBIG` → 配列の範囲（外なら `FAULT`）→ 各要素の判別子（0..5 の外なら `INVAL`）と
     * text・bytes の長さの合計（[DeviceLimits.MAX_PAYLOAD_BYTES] を超えたら中身を読まずに `TOOBIG`）→ 各要素の中身（範囲外なら `FAULT`、
     * text が正しい UTF-8 でなければ `INVAL`）。`boolean` は 0 でなければ true（Canonical ABI の lift と同じ）。
     * 上限の値と返すコードは `DeviceDispatcher.start` と同じ。ホストが読むのは最大で 32 × 16 + 64 KiB バイト
     */
    @Throws(FsException::class)
    fun liftDeviceValues(work: HostWork, memory: WasmMemory, ptr: Int, len: Int): List<DeviceValue> {
        checkListAlign(ptr, DEVICE_VALUE_ALIGN)
        val count = u32(len)
        if (count > DeviceLimits.MAX_VALUES) fsError(Errno.TOOBIG, "引数は ${DeviceLimits.MAX_VALUES} 個まで（$count）")
        work.add(count * HostFuel.LIST_ELEMENT)
        if (!P1.inBounds(memory, ptr, count * DEVICE_VALUE_SIZE)) fsError(Errno.FAULT, "list の範囲が線形メモリの外")
        val n = count.toInt()
        var payload = 0L
        for (i in 0 until n) {
            val at = ptr + i * DEVICE_VALUE_SIZE
            when (val tag = memory.readU8(at)) {
                DEVICE_VALUE_TEXT, DEVICE_VALUE_BYTES -> payload += u32(memory.readI32(at + 12))
                DEVICE_VALUE_NONE, DEVICE_VALUE_INTEGER, DEVICE_VALUE_FLOAT, DEVICE_VALUE_BOOLEAN -> {}
                else -> fsError(Errno.INVAL, "value の判別子が不正（$tag）")
            }
        }
        if (payload > DeviceLimits.MAX_PAYLOAD_BYTES) {
            fsError(Errno.TOOBIG, "text・bytes の合計は ${DeviceLimits.MAX_PAYLOAD_BYTES} バイトまで（$payload）")
        }
        work.add(HostFuel.bytes(payload))
        val out = ArrayList<DeviceValue>(n)
        for (i in 0 until n) {
            val at = ptr + i * DEVICE_VALUE_SIZE
            val tag = memory.readU8(at)
            out += when (tag) {
                DEVICE_VALUE_NONE -> DeviceValue.none()
                DEVICE_VALUE_INTEGER -> DeviceValue.of(memory.readI64(at + 8))
                DEVICE_VALUE_FLOAT -> DeviceValue.of(java.lang.Double.longBitsToDouble(memory.readI64(at + 8)))
                DEVICE_VALUE_BOOLEAN -> DeviceValue.of(memory.readU8(at + 8) != 0)
                else -> {
                    val p = memory.readI32(at + 8)
                    val l = u32(memory.readI32(at + 12))
                    if (!P1.inBounds(memory, p, l)) fsError(Errno.FAULT, "value の中身が線形メモリの外")
                    val bytes = memory.read(p, l.toInt())
                    if (tag == DEVICE_VALUE_TEXT) DeviceValue.of(decodeUtf8(bytes)) else DeviceValue.of(bytes)
                }
            }
        }
        return out
    }

    /**
     * `result<list<value>, call-error>`（`invoke`）を [retPtr] に書く。ok なら、場所を Canonical ABI の lower の順に [realloc] で取る:
     * 外側の配列（align 8、16 × 個数）→ 各要素の text・bytes の中身（align 1）を前から。0 個でも呼ぶ。
     * err の `bad-arguments`・`failed` は、その文字列の場所を取る。使わない所と詰め物は 0
     */
    fun lowerCallResult(memory: WasmMemory, realloc: Realloc, retPtr: Int, result: CallResult) {
        checkStore(memory, retPtr, CALL_RESULT_SIZE, CALL_RESULT_ALIGN)
        memory.write(retPtr, ByteArray(CALL_RESULT_SIZE))
        writeCallResult(memory, realloc, retPtr, result)
    }

    /** `option<result<list<value>, call-error>>`（`take`）を [retPtr] に書く。[result] が `null` なら none（中の書き方は [lowerCallResult]） */
    fun lowerTakeResult(memory: WasmMemory, realloc: Realloc, retPtr: Int, result: CallResult?) {
        checkStore(memory, retPtr, TAKE_RESULT_SIZE, TAKE_RESULT_ALIGN)
        memory.write(retPtr, ByteArray(TAKE_RESULT_SIZE))
        if (result == null) return
        memory.writeU8(retPtr, 1)
        writeCallResult(memory, realloc, retPtr + 4, result)
    }

    /** `result<device, call-error>`・`result<pending-call, call-error>` を [retPtr] に書く。[error] が `null` なら ok で [handle]（fd） */
    fun lowerCallHandleResult(memory: WasmMemory, realloc: Realloc, retPtr: Int, handle: Int, error: CallError?) {
        checkStore(memory, retPtr, CALL_RESULT_SIZE, CALL_RESULT_ALIGN)
        memory.write(retPtr, ByteArray(CALL_RESULT_SIZE))
        if (error == null) {
            memory.writeI32(retPtr + 4, handle)
        } else {
            memory.writeU8(retPtr, 1)
            writeCallError(memory, realloc, retPtr + 4, error)
        }
    }

    /** `result<list<value>, call-error>` を [at] に書く（0 で埋めてあること） */
    private fun writeCallResult(memory: WasmMemory, realloc: Realloc, at: Int, result: CallResult) {
        when (result) {
            is CallResult.Values -> {
                val values = result.values
                val listPtr = alloc(memory, realloc, DEVICE_VALUE_ALIGN, allocSize(values.size, DEVICE_VALUE_SIZE))
                for ((i, v) in values.withIndex()) writeDeviceValue(memory, realloc, listPtr + i * DEVICE_VALUE_SIZE, v)
                memory.writeI32(at + 4, listPtr)
                memory.writeI32(at + 8, values.size)
            }
            is CallResult.Error -> {
                memory.writeU8(at, 1)
                writeCallError(memory, realloc, at + 4, result.error)
            }
        }
    }

    /** `call-error` を [at] に書く（0 で埋めてあること）。`bad-arguments`・`failed` の文字列の場所は [realloc] で取る */
    private fun writeCallError(memory: WasmMemory, realloc: Realloc, at: Int, error: CallError) {
        when (error) {
            is CallError.Kernel -> {
                memory.writeU8(at, CALL_ERROR_KERNEL)
                memory.writeU8(at + 4, KibiErrors.code(error.errno))
            }
            CallError.Detached -> memory.writeU8(at, CALL_ERROR_DETACHED)
            CallError.NoSuchMethod -> memory.writeU8(at, CALL_ERROR_NO_SUCH_METHOD)
            is CallError.BadArguments -> writeTaggedString(memory, realloc, at, CALL_ERROR_BAD_ARGUMENTS, error.message)
            is CallError.Failed -> writeTaggedString(memory, realloc, at, CALL_ERROR_FAILED, error.message)
        }
    }

    private fun writeTaggedString(memory: WasmMemory, realloc: Realloc, at: Int, tag: Int, value: String) {
        val (p, l) = lowerBytes(memory, realloc, utf8(value))
        memory.writeU8(at, tag)
        memory.writeI32(at + 4, p)
        memory.writeI32(at + 8, l)
    }

    /** `value` を [at] に書く（詰め物も 0 にする） */
    private fun writeDeviceValue(memory: WasmMemory, realloc: Realloc, at: Int, v: DeviceValue) {
        memory.write(at, ByteArray(DEVICE_VALUE_SIZE))
        when (v.type) {
            DeviceValue.Type.NONE -> memory.writeU8(at, DEVICE_VALUE_NONE)
            DeviceValue.Type.INTEGER -> {
                memory.writeU8(at, DEVICE_VALUE_INTEGER)
                memory.writeI64(at + 8, v.asLong())
            }
            DeviceValue.Type.FLOAT -> {
                memory.writeU8(at, DEVICE_VALUE_FLOAT)
                memory.writeI64(at + 8, java.lang.Double.doubleToRawLongBits(v.asDouble()))
            }
            DeviceValue.Type.BOOLEAN -> {
                memory.writeU8(at, DEVICE_VALUE_BOOLEAN)
                memory.writeU8(at + 8, if (v.asBoolean()) 1 else 0)
            }
            DeviceValue.Type.TEXT -> {
                val (p, l) = lowerBytes(memory, realloc, utf8(v.asText()))
                memory.writeU8(at, DEVICE_VALUE_TEXT)
                memory.writeI32(at + 8, p)
                memory.writeI32(at + 12, l)
            }
            DeviceValue.Type.BYTES -> {
                val (p, l) = lowerBytes(memory, realloc, v.bytesUnsafe())
                memory.writeU8(at, DEVICE_VALUE_BYTES)
                memory.writeI32(at + 8, p)
                memory.writeI32(at + 12, l)
            }
        }
    }

    /** `device-info`（`info`）を [retPtr] に書く。address → kind の順に [realloc] で場所を取る */
    fun lowerDeviceInfo(memory: WasmMemory, realloc: Realloc, retPtr: Int, info: DeviceInfo) {
        checkStore(memory, retPtr, DEVICE_INFO_SIZE, DEVICE_INFO_ALIGN)
        writeDeviceInfo(memory, realloc, retPtr, info)
    }

    private fun writeDeviceInfo(memory: WasmMemory, realloc: Realloc, at: Int, info: DeviceInfo) {
        val (ap, al) = lowerBytes(memory, realloc, utf8(info.address))
        memory.writeI32(at, ap)
        memory.writeI32(at + 4, al)
        val (kp, kl) = lowerBytes(memory, realloc, utf8(info.kind))
        memory.writeI32(at + 8, kp)
        memory.writeI32(at + 12, kl)
    }

    /** `list<device-info>`（`list-devices`）を [retPtr] に書く。外側の配列（align 4、16 × 件数）→ 要素ごとに address → kind の順に場所を取る */
    fun lowerDeviceInfoList(memory: WasmMemory, realloc: Realloc, retPtr: Int, entries: List<DeviceInfo>) {
        checkStore(memory, retPtr, LIST_RESULT_SIZE, LIST_RESULT_ALIGN)
        val listPtr = alloc(memory, realloc, DEVICE_INFO_ALIGN, allocSize(entries.size, DEVICE_INFO_SIZE))
        for ((i, e) in entries.withIndex()) writeDeviceInfo(memory, realloc, listPtr + i * DEVICE_INFO_SIZE, e)
        memory.writeI32(retPtr, listPtr)
        memory.writeI32(retPtr + 4, entries.size)
    }

    /** `list<method-info>`（`methods`）を [retPtr] に書く。外側の配列（align 4、12 × 件数）→ 要素ごとに name の場所を取る。詰め物は 0 */
    fun lowerMethodInfoList(memory: WasmMemory, realloc: Realloc, retPtr: Int, entries: List<MethodInfo>) {
        checkStore(memory, retPtr, LIST_RESULT_SIZE, LIST_RESULT_ALIGN)
        val listPtr = alloc(memory, realloc, METHOD_INFO_ALIGN, allocSize(entries.size, METHOD_INFO_SIZE))
        for ((i, e) in entries.withIndex()) {
            val at = listPtr + i * METHOD_INFO_SIZE
            memory.write(at, ByteArray(METHOD_INFO_SIZE))
            val (p, l) = lowerBytes(memory, realloc, utf8(e.name))
            memory.writeI32(at, p)
            memory.writeI32(at + 4, l)
            memory.writeU8(at + 8, if (e.mainThread) 1 else 0)
        }
        memory.writeI32(retPtr, listPtr)
        memory.writeI32(retPtr + 4, entries.size)
    }

    /** 0 以上の [v] を u32 の範囲で止めて、`Int` のビット列にする */
    private fun u32Clamp(v: Long): Int = v.coerceIn(0L, 0xffff_ffffL).toInt()

    /** 配列の大きさ（[count] × [elementSize]）。`Long` で計算し、`Int` を超えるならトラップ（黙って小さく取らない） */
    private fun allocSize(count: Int, elementSize: Int): Int {
        val size = count.toLong() * elementSize
        if (size > Int.MAX_VALUE) throw WasmTrapException(WasmTrapKind.OTHER, "結果の配列が大きすぎる（$size バイト）")
        return size.toInt()
    }

    /** `string` の結果を [retPtr] に書く（中身の場所は [realloc] で取る。大きさ 0 でも呼ぶ） */
    fun lowerStringResult(memory: WasmMemory, realloc: Realloc, retPtr: Int, value: String) {
        checkStore(memory, retPtr, STRING_RESULT_SIZE, STRING_RESULT_ALIGN)
        val (p, l) = lowerBytes(memory, realloc, utf8(value))
        memory.writeI32(retPtr, p)
        memory.writeI32(retPtr + 4, l)
    }

    /** `result<_, error-code>` を [retPtr] に書く。[error] が `null` なら ok（err の場所は 0 にする）、そうでなければ err（判別子） */
    fun lowerUnitResult(memory: WasmMemory, retPtr: Int, error: Int?) {
        checkStore(memory, retPtr, UNIT_RESULT_SIZE, UNIT_RESULT_ALIGN)
        memory.writeU8(retPtr, if (error == null) 0 else 1)
        memory.writeU8(retPtr + 1, error ?: 0)
    }

    /** `result<pipe-ends, error-code>` を [retPtr] に書く。[ends] が `null` なら err（[error] は判別子） */
    fun lowerPipeResult(memory: WasmMemory, retPtr: Int, ends: PipeFds?, error: Int) {
        checkStore(memory, retPtr, PIPE_RESULT_SIZE, PIPE_RESULT_ALIGN)
        if (ends != null) {
            memory.writeU8(retPtr, 0)
            memory.writeI32(retPtr + 4, ends.read)
            memory.writeI32(retPtr + 8, ends.write)
        } else {
            memory.writeU8(retPtr, 1)
            memory.writeU8(retPtr + 4, error)
        }
    }

    /**
     * `result<event-batch, error-code>` を [retPtr] に書く。[batch] が `null` なら err（[error] は判別子）。
     * ok なら、リストと文字列の場所を [realloc] で取ってから書く（Canonical ABI の順: 先にイベントの配列、続けて各イベントの中身）
     */
    fun lowerBatchResult(memory: WasmMemory, realloc: Realloc, retPtr: Int, batch: EventBatch?, error: Int) {
        checkStore(memory, retPtr, BATCH_RESULT_SIZE, BATCH_RESULT_ALIGN)
        if (batch == null) {
            memory.writeU8(retPtr, 1)
            memory.writeU8(retPtr + 8, error)
            return
        }
        val events = batch.events
        val listPtr = alloc(memory, realloc, EVENT_ALIGN, events.size * EVENT_SIZE)
        for ((i, e) in events.withIndex()) {
            val at = listPtr + i * EVENT_SIZE
            val (kp, kl) = lowerBytes(memory, realloc, utf8(e.type))
            memory.writeI32(at, kp)
            memory.writeI32(at + 4, kl)
            val (sp, sl) = lowerBytes(memory, realloc, utf8(e.source))
            memory.writeI32(at + 8, sp)
            memory.writeI32(at + 12, sl)
            val valuesPtr = alloc(memory, realloc, VALUE_ALIGN, e.values.size * VALUE_SIZE)
            for ((j, v) in e.values.withIndex()) lowerValue(memory, realloc, valuesPtr + j * VALUE_SIZE, v)
            memory.writeI32(at + 16, valuesPtr)
            memory.writeI32(at + 20, e.values.size)
        }
        memory.writeU8(retPtr, 0)
        memory.writeI32(retPtr + 8, listPtr)
        memory.writeI32(retPtr + 12, events.size)
        memory.writeI64(retPtr + 16, batch.dropped)
    }

    private fun lowerValue(memory: WasmMemory, realloc: Realloc, at: Int, v: EventValue) {
        // 判別子の後ろの詰め物も 0 にする（ゲストが読まない所でも、前の中身を残さない）
        memory.write(at, ByteArray(VALUE_SIZE))
        when (v) {
            is EventValue.Integer -> {
                memory.writeU8(at, VALUE_INTEGER)
                memory.writeI64(at + 8, v.value)
            }
            is EventValue.Float -> {
                memory.writeU8(at, VALUE_FLOAT)
                memory.writeI64(at + 8, java.lang.Double.doubleToRawLongBits(v.value))
            }
            is EventValue.Boolean -> {
                memory.writeU8(at, VALUE_BOOLEAN)
                memory.writeU8(at + 8, if (v.value) 1 else 0)
            }
            is EventValue.Text -> {
                val (p, l) = lowerBytes(memory, realloc, utf8(v.value))
                memory.writeU8(at, VALUE_TEXT)
                memory.writeI32(at + 8, p)
                memory.writeI32(at + 12, l)
            }
            is EventValue.Bytes -> {
                val (p, l) = lowerBytes(memory, realloc, v.toByteArray())
                memory.writeU8(at, VALUE_BYTES)
                memory.writeI32(at + 8, p)
                memory.writeI32(at + 12, l)
            }
        }
    }

    /** [bytes] の場所を取って書き、(ptr, len) を返す */
    private fun lowerBytes(memory: WasmMemory, realloc: Realloc, bytes: ByteArray): Pair<Int, Int> {
        val p = alloc(memory, realloc, 1, bytes.size)
        if (bytes.isNotEmpty()) memory.write(p, bytes)
        return p to bytes.size
    }

    /** `cabi_realloc` で場所を取る。返した場所が線形メモリの外・align に揃っていなければトラップ */
    private fun alloc(memory: WasmMemory, realloc: Realloc, align: Int, size: Int): Int {
        val p = realloc.alloc(align, size)
        if (u32(p) % align != 0L) throw WasmTrapException(WasmTrapKind.OTHER, "cabi_realloc が align $align に揃っていない場所を返した（$p）")
        if (!P1.inBounds(memory, p, size.toLong())) throw WasmTrapException(WasmTrapKind.MEMORY_OUT_OF_BOUNDS, "cabi_realloc が線形メモリの外を返した（$p）")
        return p
    }

    /**
     * 引数の `list` の [ptr] が要素の [align] に揃っているか確かめる（違えばトラップ。Canonical ABI の lift と同じ）。
     * 長さ 0 でも確かめる。メモリは読まない
     */
    private fun checkListAlign(ptr: Int, align: Int) {
        if (u32(ptr) % align != 0L) throw WasmTrapException(WasmTrapKind.OTHER, "list の場所が align $align に揃っていない（$ptr）")
    }

    /** 書き先 [ptr] が範囲の中で align に揃っているか確かめる（違えばトラップ） */
    private fun checkStore(memory: WasmMemory, ptr: Int, size: Int, align: Int) {
        if (u32(ptr) % align != 0L) throw WasmTrapException(WasmTrapKind.OTHER, "結果の書き先が align $align に揃っていない（$ptr）")
        if (!P1.inBounds(memory, ptr, size.toLong())) throw WasmTrapException(WasmTrapKind.MEMORY_OUT_OF_BOUNDS, "結果の書き先が線形メモリの外（$ptr）")
    }

    /** UTF-8 として読む。正しくなければ `INVAL`（置き換えない） */
    @Throws(FsException::class)
    private fun decodeUtf8(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (e: CharacterCodingException) {
        fsError(Errno.INVAL, "文字列が正しい UTF-8 でない")
    }

    /** UTF-8 にする。対になっていないサロゲートは U+FFFD にする（[WasiUtf8.encode]） */
    fun utf8(s: String): ByteArray = WasiUtf8.encode(s)

    private fun u32(v: Int): Long = v.toLong() and 0xffff_ffffL
}
