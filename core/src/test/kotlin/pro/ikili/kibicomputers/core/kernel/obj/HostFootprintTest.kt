package pro.ikili.kibicomputers.core.kernel.obj

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.device.DeviceHandle
import pro.ikili.kibicomputers.core.device.PendingDeviceCall
import pro.ikili.kibicomputers.core.kernel.MachineLimits
import pro.ikili.kibicomputers.core.kernel.ResourceLimitException
import pro.ikili.kibicomputers.core.kernel.StateTable
import pro.ikili.kibicomputers.core.kernel.event.EventFilter
import pro.ikili.kibicomputers.core.kernel.event.EventLimits
import pro.ikili.kibicomputers.core.kernel.event.EventQueue
import pro.ikili.kibicomputers.core.kernel.io.ByteStream
import pro.ikili.kibicomputers.core.kernel.io.PipeEnd
import pro.ikili.kibicomputers.core.kernel.io.Pipes
import pro.ikili.kibicomputers.core.kernel.process.HostCompletion
import pro.ikili.kibicomputers.core.kernel.process.HostResourceEntry
import pro.ikili.kibicomputers.core.kernel.process.ProcessObject
import pro.ikili.kibicomputers.core.kernel.time.Timer
import pro.ikili.kibicomputers.core.kernel.tty.Tty
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FileType
import pro.ikili.kibicomputers.core.kernel.vfs.OpenFile
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.kernel.wait.WaitCondition
import pro.ikili.kibicomputers.core.wasi.p2.DescriptorEntry
import pro.ikili.kibicomputers.core.wasi.p2.DirectoryStreamEntry
import pro.ikili.kibicomputers.core.wasi.p2.ErrorEntry
import pro.ikili.kibicomputers.core.wasi.p2.KernelEntry
import pro.ikili.kibicomputers.core.wasi.p2.MarkerEntry
import pro.ikili.kibicomputers.core.wasi.p2.PollableEntry
import pro.ikili.kibicomputers.core.wasi.p2.StreamEntry
import java.io.File

/** カーネルのオブジェクトと p2 の resource の費用の宣言（#1290）が、設計書の表（`docs/design/resources.md`）と合っていること */
class HostFootprintTest {
    private val handle = HandleEntry(1)
    private val document = File("../docs/design/resources.md")

    /** 具象の型ごとに、既定の設定でいちばん大きい例を 1 つ */
    private val declared: Map<String, HostFootprint> = listOf(
        ByteStream(Pipes.DEFAULT_CAPACITY),
        PipeEnd(1, reading = true),
        OpenFile(0, 0, FileType.DIRECTORY, VfsPath.ROOT, readable = true, writable = false, append = false),
        Timer(),
        EventQueue(EventFilter.ALL, EventLimits.MAX_CAPACITY),
        Tty(MachineLimits.CONSOLE_INPUT_BYTES, MachineLimits.CONSOLE_OUTPUT_BYTES),
        HostCompletion(),
        ProcessObject(1),
        DeviceHandle("a", "k"),
        PendingDeviceCall(PendingDeviceCall.State.Running),
    ).associate { StateTable.nameOf(it.javaClass) to it.footprint } + listOf<HostResourceEntry>(
        StreamEntry(handle, input = true),
        DescriptorEntry(handle, 0),
        DirectoryStreamEntry(1),
        KernelEntry(handle, "timer"),
        PollableEntry.Deadline(0),
        PollableEntry.Object(1, WaitCondition.READABLE),
        PollableEntry.Ready(1),
        ErrorEntry(Errno.IO),
        MarkerEntry("network"),
    ).associate { StateTable.nameOf(it.javaClass) to it.footprint }

    @Test
    fun `具象の型はどれも設計書の表に行があり、種類・最悪値・上限が宣言と一致する`() {
        val concrete = listOf(KernelObject::class.java, HostResourceEntry::class.java).flatMap { StateTable.concreteSubclasses(it) }
        assertEquals(concrete.map { StateTable.nameOf(it) }.toSortedSet(), declared.keys.toSortedSet(), "例を作っていない型がある")

        val row = Regex("""^\| `([\w$]+)` \| ([A-D]) \| (\d+) \| `(\w+)` \|""")
        val listed = document.readLines().mapNotNull { row.find(it.replace(",", ""))?.destructured }
            .map { (type, place, bytes, quota) -> type to "$place $bytes $quota" }
        assertEquals(listed.size, listed.toMap().size, "同じ型の行が 2 つある")
        val expected = declared.mapValues { (_, f) -> "${LETTERS.getValue(f.place)} ${f.maxBytes} ${f.quota}" }
        assertEquals(expected.toSortedMap(), listed.toMap().toSortedMap())
    }

    @Test
    fun `数の上限はどれも設計書に行があり、抑えている所の名前が書いてある`() {
        val rows = document.readLines()
        val missing = ObjectQuota.entries.filter { q ->
            val line = rows.singleOrNull { it.startsWith("| `$q` | ") } ?: return@filter true
            q.where.split("・").any { "`$it`" !in line } || (q.perMachine != null && "1 台 ${q.perMachine} 本" !in line)
        }
        assertEquals(emptyList<ObjectQuota>(), missing)
    }

    @Test
    fun `表に入れる口が、1台の数の上限を超えるものを断る`() {
        val table = ObjectTable()
        val limit = checkNotNull(ObjectQuota.PIPES.perMachine)
        repeat(limit) { table.add(ByteStream(1)) }
        val extra = ByteStream(1)
        assertThrows<ResourceLimitException> { table.add(extra) }
        assertEquals(0, extra.id)
        assertEquals(limit, table.size)
        assertTrue(table.add(Timer()) > 0, "ほかの種類は入る")
    }

    private companion object {
        val LETTERS = mapOf(HeapPlace.GUEST_RAM to "A", HeapPlace.PROGRAM to "B", HeapPlace.CONCURRENT to "C", HeapPlace.COUNT to "D")
    }
}
