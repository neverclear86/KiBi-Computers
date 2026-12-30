package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.api.device.DeviceTable
import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.core.device.CallError
import pro.ikili.kibicomputers.core.device.CallResult
import pro.ikili.kibicomputers.core.device.DeviceHandle
import pro.ikili.kibicomputers.core.device.DeviceLimits
import pro.ikili.kibicomputers.core.device.DeviceValueCodec
import pro.ikili.kibicomputers.core.device.PendingDeviceCall
import pro.ikili.kibicomputers.core.kernel.event.EventFilter
import pro.ikili.kibicomputers.core.kernel.event.EventQueue
import pro.ikili.kibicomputers.core.kernel.event.KernelEvent
import pro.ikili.kibicomputers.core.kernel.io.ByteStream
import pro.ikili.kibicomputers.core.kernel.io.PipeEnd
import pro.ikili.kibicomputers.core.kernel.obj.KernelObject
import pro.ikili.kibicomputers.core.kernel.process.ExitReason
import pro.ikili.kibicomputers.core.kernel.process.ExitStatus
import pro.ikili.kibicomputers.core.kernel.process.HostCompletion
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ProcessObject
import pro.ikili.kibicomputers.core.kernel.time.Timer
import pro.ikili.kibicomputers.core.kernel.tty.Tty
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FileType
import pro.ikili.kibicomputers.core.kernel.vfs.OpenFile
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.kernel.wait.NoopWakeSink
import pro.ikili.kibicomputers.core.persist.snapshot.KernelObjectCodec
import pro.ikili.kibicomputers.core.persist.snapshot.SnapshotReader
import pro.ikili.kibicomputers.core.persist.snapshot.SnapshotWriter

/** カーネルオブジェクトの中身の形（#82）。全種類を書いて読み、もう一度書いて同じバイト列になるかで往復を確かめる */
class KernelObjectCodecTest {
    private fun bytesOf(obj: KernelObject, path: VfsPath? = null): ByteArray =
        SnapshotWriter(64).also { KernelObjectCodec.write(it, obj, path) }.toByteArray()

    /** 書いて読み、同じ種類で、もう一度書くと同じバイト列になる。読んだものを返す */
    private fun <T : KernelObject> roundTrip(obj: T, path: VfsPath? = null): T {
        val kind = KernelObjectCodec.kindOf(obj)
        val bytes = bytesOf(obj, path)
        val back = KernelObjectCodec.read(kind, SnapshotReader(bytes))
        assertEquals(obj.javaClass, back.obj.javaClass)
        assertEquals(path, back.filePath)
        assertArrayEquals(bytes, bytesOf(back.obj, back.filePath), "${obj.javaClass.simpleName} の往復")
        @Suppress("UNCHECKED_CAST")
        return back.obj as T
    }

    @Test
    fun `プロセス・パイプ・ストリーム・開いたファイル`() {
        val p = ProcessObject(5).apply {
            status = ExitStatus(5, ExitReason.KILLED, 0, KillSignal.KILL)
            pendingChildExits = 2
        }
        assertEquals(KillSignal.KILL, roundTrip(p).status!!.signal)
        roundTrip(ProcessObject(6))
        assertTrue(roundTrip(PipeEnd(9, true)).reading)

        // head がずれたストリーム
        val s = ByteStream(8)
        s.write("abcdefgh".toByteArray(), 0, 8, NoopWakeSink)
        s.read(ByteArray(5), 0, 5, NoopWakeSink)
        s.write("XY".toByteArray(), 0, 2, NoopWakeSink)
        s.closeWrite(NoopWakeSink)
        val back = roundTrip(s)
        assertArrayEquals("fghXY".toByteArray(), back.availableBytes())
        assertTrue(back.writeClosed)

        val f = OpenFile(3, 42, FileType.REGULAR_FILE, VfsPath.parse("/mnt/a.txt"), true, true, true).apply { position = 123 }
        val bf = roundTrip(f, VfsPath.parse("/renamed.txt"))
        assertEquals(123, bf.position)
        roundTrip(f)
    }

    @Test
    fun `タイマーはキューの番号をそのまま持つ（閉じたキューを指していても0に直さない）`() {
        val t = Timer(4242, -9)
        t.arm(1_000, 500)
        val back = roundTrip(t)
        assertEquals(4242, back.eventQueueId)
        assertTrue(back.sendsEvents)
        assertTrue(back.armed)
        assertEquals(1_000, back.deadlineNanos)
        assertEquals(500, back.intervalNanos)
        assertEquals(t.generation, back.generation)
        roundTrip(Timer())
    }

    @Test
    fun `イベントキューは全種類の値とあふれた数を持つ`() {
        val q = EventQueue(EventFilter(setOf("a", "b")), 2)
        val values = listOf(
            DeviceValue.of(-1), DeviceValue.of(1.5), DeviceValue.none(), DeviceValue.of(true), DeviceValue.of("日本語"), DeviceValue.of(byteArrayOf(1, 2)),
            nested, DeviceValue.of(emptyList()),
        )
        q.offer(KernelEvent("a", "src", values), NoopWakeSink)
        q.offer(KernelEvent("b"), NoopWakeSink)
        q.offer(KernelEvent("a"), NoopWakeSink)
        val back = roundTrip(q)
        assertEquals(1, back.dropped)
        assertEquals(2, back.size)
        assertEquals(values, back.pendingEvents()[0].values)
        assertEquals(setOf("a", "b"), back.filter.types)
    }

    /** 表と配列と none の入れ子 */
    private val nested = DeviceValue.of(DeviceTable.builder().put("name", DeviceValue.of("石")).put(-3, DeviceValue.none()).put("list", DeviceValue.of(listOf(DeviceValue.of(1), DeviceValue.none()))).build())

    @Test
    fun `対になっていないサロゲートのキーと文字を持つ値も、保存して戻せ、ゲストに同じ並びが届く`() {
        val table = DeviceValue.of(DeviceTable.builder().put("\uD800", DeviceValue.of(1)).put("\uD801", DeviceValue.of("a\uDC00")).build())
        val q = EventQueue(EventFilter.ALL, 2).also { it.offer(KernelEvent("a", "", listOf(table)), NoopWakeSink) }
        val done = PendingDeviceCall(PendingDeviceCall.State.Done(CallResult.Values(listOf(table))))
        val sent = DeviceValueCodec.flatten(listOf(table))
        assertEquals(listOf(DeviceValue.of("?"), DeviceValue.of("a?")), sent.drop(1))
        assertEquals(sent.drop(1), DeviceValueCodec.flatten(roundTrip(q).pendingEvents()[0].values).drop(1))
        val result = (roundTrip(done).snapshot() as PendingDeviceCall.Snapshot.Done).result as CallResult.Values
        assertEquals(sent.drop(1), DeviceValueCodec.flatten(result.values).drop(1))
    }

    @Test
    fun `数・段・キー・中身が上限から外れた値の並びは、壊れたデータとして断る`() {
        fun u32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun text(s: String) = byteArrayOf(4) + u32(s.length) + s.toByteArray()
        val none = byteArrayOf(0)
        val one = byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0, 1)
        fun nestedArrays(depth: Int) = (1..depth).fold(none) { v, _ -> byteArrayOf(6) + u32(1) + v }
        fun repeated(n: Int, v: ByteArray) = (1..n).fold(ByteArray(0)) { all, _ -> all + v }
        fun read(vararg values: ByteArray) = SnapshotReader(values.fold(u32(values.size)) { a, b -> a + b }).let { r -> KernelObjectCodec.readDeviceValues(r).also { r.expectEnd() } }
        // 上限ちょうど
        assertEquals(1, read(nestedArrays(DeviceLimits.MAX_DEPTH)).size)
        val full = DeviceLimits.MAX_VALUES - 1
        assertEquals(full, read(byteArrayOf(6) + u32(full) + repeated(full, none))[0].asList().size)
        val broken = mapOf(
            "9 段" to nestedArrays(DeviceLimits.MAX_DEPTH + 1),
            "とても深い" to nestedArrays(20_000),
            "多すぎる要素" to byteArrayOf(6) + u32(full + 1) + repeated(full + 1, none),
            "負に見える数" to byteArrayOf(6) + u32(-1) + none,
            "2 倍であふれる組の数" to byteArrayOf(7) + u32(Int.MIN_VALUE) + none + none,
            "重複したキー" to byteArrayOf(7) + u32(2) + text("a") + none + text("a") + one,
            "重複した整数のキー" to byteArrayOf(7) + u32(2) + one + none + one + none,
            "none のキー" to byteArrayOf(7) + u32(1) + none + none,
            "配列のキー" to byteArrayOf(7) + u32(1) + nestedArrays(1) + none,
            "足りない" to byteArrayOf(6) + u32(2) + none,
            "知らない印" to byteArrayOf(8),
        )
        for ((name, bytes) in broken) assertThrows<SnapshotFormatException>(name) { read(bytes) }
        val half = text("x".repeat(DeviceLimits.MAX_PAYLOAD_BYTES / 2))
        assertEquals(2, read(half, half).size)
        assertThrows<SnapshotFormatException> { read(half, half, text("x")) }
        assertThrows<SnapshotFormatException> { read(byteArrayOf(7) + u32(1) + text("k") + half, half) }
        // 総数は並び全体で数える
        val list = byteArrayOf(6) + u32(600) + repeated(600, none)
        assertThrows<SnapshotFormatException> { read(list, list) }
    }

    @Test
    fun `端末は入力の途中と出力を持つ`() {
        val tty = Tty(64, 64)
        val first = "echo hi\n".toByteArray()
        tty.input(first, 0, first.size, NoopWakeSink)
        val typing = "ls -l\u001b[".toByteArray()
        tty.input(typing, 0, typing.size, NoopWakeSink)
        tty.write("out".toByteArray(), 0, 3, NoopWakeSink)
        roundTrip(tty)
    }

    @Test
    fun `ホストの処理・デバイス・デバイスの呼び出し`() {
        assertTrue(roundTrip(HostCompletion().apply { done = true }).done)
        assertEquals("addr", roundTrip(DeviceHandle("addr", "screen")).address)

        val args = listOf(DeviceValue.none(), DeviceValue.of(1L), DeviceValue.of(2.5), DeviceValue.of(true), DeviceValue.of("s"), DeviceValue.of(byteArrayOf(3)), nested)
        roundTrip(PendingDeviceCall(PendingDeviceCall.State.Queued("addr", "m", args)))
        // 実行し始めたものは interrupted で失敗したことにする
        val running = PendingDeviceCall(PendingDeviceCall.State.Queued("addr", "m", emptyList())).apply { markRunning() }
        val failed = roundTrip(running).snapshot() as PendingDeviceCall.Snapshot.Done
        assertEquals(CallResult.Error(CallError.Failed("interrupted")), failed.result)
        val errors = listOf(
            CallError.Kernel(Errno.ACCES),
            CallError.Detached,
            CallError.NoSuchMethod,
            CallError.BadArguments("bad"),
            CallError.Failed("x".repeat(70_000)),
        )
        for (e in errors) {
            val done = PendingDeviceCall(PendingDeviceCall.State.Done(CallResult.Error(e)))
            roundTrip(done)
        }
        val values = PendingDeviceCall(PendingDeviceCall.State.Done(CallResult.Values(args)))
        assertEquals(CallResult.Values(args), (roundTrip(values).snapshot() as PendingDeviceCall.Snapshot.Done).result)
    }

    @Test
    fun `知らない種類と、中身の余りはSnapshotFormatException`() {
        assertThrows<SnapshotFormatException> { KernelObjectCodec.read(99, SnapshotReader(ByteArray(0))) }
        val bytes = bytesOf(HostCompletion()) + byteArrayOf(0)
        assertThrows<SnapshotFormatException> { KernelObjectCodec.read(KernelObjectCodec.HOST_COMPLETION, SnapshotReader(bytes)) }
    }
}
