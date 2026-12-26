package pro.ikili.kibicomputers.core.persist.snapshot

import pro.ikili.kibicomputers.core.kernel.process.AsyncStack
import pro.ikili.kibicomputers.core.kernel.process.AsyncWait
import pro.ikili.kibicomputers.core.kernel.process.ModuleHash
import pro.ikili.kibicomputers.core.kernel.process.ModuleSource
import pro.ikili.kibicomputers.core.kernel.wait.WaitKey
import pro.ikili.kibicomputers.core.persist.SnapshotFormatException
import pro.ikili.kibicomputers.core.persist.SnapshotVersionException
import pro.ikili.kibicomputers.core.persist.SnapshotSection
import pro.ikili.kibicomputers.core.runtime.WasmInstanceState

/** 読んだ p1 の層の中身（#82。#85 がプロセスに戻す） */
internal class DecodedP1Process(
    val moduleSource: ModuleSource,
    val loadedHash: ModuleHash,
    val entry: Int,
    val instance: WasmInstanceState?,
    val asyncStack: LongArray,
    val asyncWait: AsyncWait?,
)

/**
 * `PROCESS_ABI` 節の p1 の層（層 1。#82、ADR 0082 の 5.。版 2 は #83、ADR 0083 でインスタンスの状態の線形メモリの形を変えた）の中身。
 *
 * モジュールの参照（元のハッシュ 32 バイト・後のハッシュ 32 バイト・計測したか・止まりうる import の集合・変換器の版・段1で変換できたか）、
 * 入口（u8。[ENTRY_NO_INSTANCE]・[ENTRY_START]・[ENTRY_REWIND]）、インスタンスの状態（入口が 0 でないとき。[InstanceStateCodec]）、
 * 退避した値（u32 + i64）、`AsyncWait`（bool + タイマーの key（bool + objectId・条件）+ monotonicBase + realtimeBase（bool + i64））
 */
internal object P1SectionCodec {
    /** インスタンスがまだない（`CREATED`） */
    const val ENTRY_NO_INSTANCE: Int = 0

    /** `_start` をまだ呼んでいない（退避した値がない） */
    const val ENTRY_START: Int = 1

    /** 巻き直して再開する（退避した値がある） */
    const val ENTRY_REWIND: Int = 2

    /** import の名前のバイト数の上限（読むとき） */
    private const val MAX_IMPORT_NAME = 4096

    fun write(
        source: ModuleSource,
        loadedHash: ModuleHash,
        instance: WasmInstanceState?,
        asyncStack: LongArray,
        asyncWait: AsyncWait?,
    ): ByteArray {
        // 区画の中身は圧縮するので、番号の分だけ見込む（足りなければ伸びる）
        val out = SnapshotWriter(256 + (instance?.writtenChunkCount ?: 0) * 8)
        out.raw(source.originalHash)
        out.raw(loadedHash.bytes())
        out.bool(source.metered)
        out.count(source.waitImports.size)
        for (name in source.waitImports) out.string(name)
        out.i32(source.instrumentationVersion)
        out.bool(source.fuelYield)
        val entry = when {
            instance == null -> ENTRY_NO_INSTANCE
            asyncStack.isEmpty() -> ENTRY_START
            else -> ENTRY_REWIND
        }
        out.u8(entry)
        if (instance != null) InstanceStateCodec.write(out, instance)
        out.count(asyncStack.size)
        for (v in asyncStack) out.i64(v)
        out.bool(asyncWait != null)
        if (asyncWait != null) {
            val timer = asyncWait.timer
            out.bool(timer != null)
            if (timer != null) {
                out.i32(timer.objectId)
                out.u8(KernelSectionCodec.conditionCode(timer.condition))
            }
            out.i64(asyncWait.monotonicBase)
            val rb = asyncWait.realtimeBase
            out.bool(rb != null)
            if (rb != null) out.i64(rb)
        }
        return out.toByteArray()
    }

    /**
     * 層の版 [layerVersion]（1 か 2。書くのは [SnapshotSection.P1_LAYER_VERSION] だけ）で読む。
     * インスタンスの状態の区画の数は [budget] で数える（#83）
     */
    @Throws(SnapshotFormatException::class)
    fun read(
        payload: ByteArray,
        layerVersion: Int = SnapshotSection.P1_LAYER_VERSION,
        budget: ChunkReadBudget = ChunkReadBudget.unlimited(),
    ): DecodedP1Process {
        if (layerVersion != InstanceStateCodec.VERSION_1 && layerVersion != InstanceStateCodec.VERSION_2) {
            throw SnapshotVersionException("p1 の層の版 $layerVersion を知らない")
        }
        val input = SnapshotReader(payload)
        val (source, loaded) = readModuleReference(input)
        val entry = input.u8()
        if (entry > ENTRY_REWIND) throw SnapshotFormatException("入口 $entry が不正")
        val instance = if (entry == ENTRY_NO_INSTANCE) null else InstanceStateCodec.read(input, layerVersion, budget)
        val stackSize = input.count(AsyncStack.MAX_VALUES, 8)
        val stack = LongArray(stackSize) { input.i64() }
        if ((entry == ENTRY_REWIND) != stack.isNotEmpty()) {
            throw SnapshotFormatException("入口 $entry と退避した値の数 $stackSize が合わない")
        }
        val wait = if (input.bool()) {
            val timer = if (input.bool()) WaitKey(input.i32(), KernelSectionCodec.conditionOf(input.u8())) else null
            val monotonic = input.i64()
            val realtime = if (input.bool()) input.i64() else null
            AsyncWait(timer, monotonic, realtime)
        } else {
            null
        }
        input.expectEnd()
        return DecodedP1Process(source, loaded, entry, instance, stack, wait)
    }

    /**
     * 層の中身の先頭のモジュールの参照だけを読む（#577。復元の前段が、復号する前に読み込むモジュールを知るため）。
     * 後ろ（インスタンスの状態など）は読まないので、区画は展開しない。参照の形は層の版 1・2 で同じ
     */
    @Throws(SnapshotFormatException::class)
    fun readModuleSource(payload: ByteArray, layerVersion: Int): ModuleSource {
        if (layerVersion != InstanceStateCodec.VERSION_1 && layerVersion != InstanceStateCodec.VERSION_2) {
            throw SnapshotVersionException("p1 の層の版 $layerVersion を知らない")
        }
        return readModuleReference(SnapshotReader(payload)).first
    }

    /** 先頭のモジュールの参照（元のハッシュ・計測・止まりうる import・変換器の版・段1）と後のハッシュ */
    private fun readModuleReference(input: SnapshotReader): Pair<ModuleSource, ModuleHash> {
        val original = input.raw(ModuleHash.SIZE)
        val loaded = ModuleHash.fromBytes(input.raw(ModuleHash.SIZE))
        val metered = input.bool()
        val importCount = input.count(Int.MAX_VALUE, 4)
        val imports = List(importCount) { input.string(MAX_IMPORT_NAME) }
        if (imports.toSet().size != imports.size || imports != imports.sorted()) {
            throw SnapshotFormatException("止まりうる import の並びが不正")
        }
        val version = input.i32()
        if (version < 0) throw SnapshotFormatException("変換器の版 $version が不正")
        val fuelYield = input.bool()
        return ModuleSource(original, metered, imports, version, fuelYield) to loaded
    }
}
