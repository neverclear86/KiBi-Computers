package pro.ikili.kibicomputers.core.kernel.obj

/** ホストの確保の置き場の種類（原則 4。#1290。表は `docs/design/resources.md`）。「数えない」という種類は作らない */
internal enum class HeapPlace {
    /** A: ゲストの RAM の勘定（`MemoryAccount`）に数える */
    GUEST_RAM,

    /** B: 使用中の Program の勘定（`RetainedCodeBudget`）に数える */
    PROGRAM,

    /** C: 同時の数 × 1 件の上限で抑える */
    CONCURRENT,

    /** D: 個数の上限で抑える */
    COUNT,
}

/** 1 つの項目の数を抑えている上限（#1290） */
internal enum class ObjectQuota(
    /** 1 台の [ObjectTable] に置ける数。`null` なら、数は表に入れる前に別の所が抑える（[where]） */
    val perMachine: Int?,
    /** 数を抑えている所（`docs/design/resources.md` の表の「上限」の列と同じ） */
    val where: String,
) {
    /** 1 台のパイプの数（仮の値。確定は #251）。片端だけ閉じても中身は残るので、端や fd でなく中身（`ByteStream`）を数える */
    PIPES(512, "Pipes.create"),

    /** プロセスの fd 表と、p2 のホストの resource の表。開いたファイルは、パスの重さの合計も 1 台で抑える（#1396） */
    HANDLES(null, "DEFAULT_HANDLE_LIMIT・HostResourceTable.LIMIT・MachineLimits.OPEN_PATH_BYTES"),

    /** p2 のホストの resource の表 */
    HOST_RESOURCES(null, "HostResourceTable.LIMIT"),

    /** 1 台のプロセスの数と、終わったプロセスを指すハンドル */
    PROCESSES(null, "MachineConfig.maxProcesses"),

    /** 1 台のイベントキューの数 */
    EVENT_QUEUES(null, "MachineConfig.maxEventQueues"),

    /**
     * 待たずに積んだデバイスの呼び出し。1 プロセスと 1 台の両方に上限がある（#1396）。[perMachine] に書かないのは、
     * [ObjectTable.add] で断ると、上限と関係なく通す `invoke` の待ちまで断るため
     */
    DEVICE_CALLS(null, "DeviceLimits.MAX_PENDING_CALLS・DeviceLimits.MAX_PENDING_CALLS_PER_MACHINE"),

    /** 1 台に 1 つのコンソール */
    CONSOLE(null, "Machine"),

    /** プロセスが同時に出せる、終わりを待つホスト側の処理（待っている間は次を出せない） */
    HOST_WAITS(null, "ProcessContext.submitHostCall"),
}

/**
 * [KernelObject]・`HostResourceEntry` 1 つが使うホストのヒープ（#1290）。書かない型はコンパイルできない。既定の値は置かない。
 *
 * @property maxBytes 今の量でなく、容量・文字列の長さの上限から決まる最悪の見積もり（バイト。JVM のオブジェクトの固定の分を含む概数）
 */
internal class HostFootprint(val place: HeapPlace, val quota: ObjectQuota, val maxBytes: Long) {
    init {
        require(maxBytes > 0) { "見積もりは 1 以上（$maxBytes）" }
    }

    companion object {
        /** 固定の大きさのオブジェクト 1 つと、表の中の場所の見積もり */
        const val OBJECT_BYTES: Long = 128

        /** 個数で抑える、[content] バイトまでの中身を持つオブジェクト */
        fun counted(quota: ObjectQuota, content: Long = 0): HostFootprint = HostFootprint(HeapPlace.COUNT, quota, OBJECT_BYTES + content)
    }
}
