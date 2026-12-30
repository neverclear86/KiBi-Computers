package pro.ikili.kibicomputers.core.wasi.p1

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.device.DeviceValueCodec
import pro.ikili.kibicomputers.core.kernel.Harness
import pro.ikili.kibicomputers.core.kernel.Machine
import pro.ikili.kibicomputers.core.kernel.TestDriver
import pro.ikili.kibicomputers.core.kernel.eventually
import pro.ikili.kibicomputers.core.kernel.fd.StdioSource
import pro.ikili.kibicomputers.core.kernel.fd.StdioSpec
import pro.ikili.kibicomputers.core.kernel.io.ByteStream
import pro.ikili.kibicomputers.core.kernel.obj.HandleRights
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.rt
import pro.ikili.kibicomputers.core.kernel.stateOf
import pro.ikili.kibicomputers.core.kernel.vfs.DevFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.kernel.vfs.fsError
import pro.ikili.kibicomputers.core.kernel.withLockValue
import pro.ikili.kibicomputers.core.runtime.CostedHostFunction
import pro.ikili.kibicomputers.core.runtime.FakeModule
import pro.ikili.kibicomputers.core.runtime.HostFuel
import pro.ikili.kibicomputers.core.runtime.WasmFunctionType
import pro.ikili.kibicomputers.core.runtime.WasmHostImport
import pro.ikili.kibicomputers.core.runtime.WasmMemory
import pro.ikili.kibicomputers.core.runtime.WasmValueType
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** p1 のホスト関数が、できた量でなく頼まれた量で燃料を払うことと、1 回の上限（#1268）。数えた燃料で比べる */
@Timeout(10, unit = TimeUnit.MINUTES) // 止まったときの保険（合否の基準ではない。#916）
class WasiP1HostCostTest {
    private val limit = Duration.ofSeconds(60)

    private val names = listOf("fd_read", "fd_write", "fd_pread", "fd_pwrite", "fd_readdir", "fd_sync", "random_get", "poll_oneoff", "sock_shutdown", "proc_exit")

    /** 仕様にあるがまだ実装していない関数（`NOSYS` を返す仮の関数）の型 */
    private val unimplemented = WasmFunctionType.of(listOf(WasmValueType.I32), listOf(WasmValueType.I32))

    /** 呼び出し 1 回の結果（errno）と、減った燃料 */
    private data class Paid(val errno: Int, val fuel: Long)

    /** プロセスの中で使う口 */
    private inner class Guest(val ctx: ProcessContext) {
        val mem: WasmMemory = ctx.instance.memory!!

        fun call(name: String, vararg args: Long): Paid {
            val before = ctx.fuelHolder.fuel
            val errno = ctx.instance.call(name, *args)[0].toInt()
            return Paid(errno, before - ctx.fuelHolder.fuel)
        }

        /** 戻り値のない関数（`kibi:*`）を呼んで、減った燃料を返す */
        fun paid(name: String, vararg args: Long): Long {
            val before = ctx.fuelHolder.fuel
            ctx.instance.call(name, *args)
            return before - ctx.fuelHolder.fuel
        }

        /** 番地 [IOVS] に、長さ [lens] の iovec を並べる（中身の番地は [BUF] から続き） */
        fun iov(vararg lens: Int): Long {
            var at = BUF
            lens.forEachIndexed { i, len ->
                mem.writeI32(IOVS + i * P1.IOVEC_SIZE, at)
                mem.writeI32(IOVS + i * P1.IOVEC_SIZE + 4, len)
                at += len
            }
            return IOVS.toLong()
        }
    }

    /** `fsync` が必ず失敗するファイルシステム */
    private class FailingSync(private val inner: FileSystem) : FileSystem by inner {
        override fun sync(node: Long): Boolean = fsError(Errno.IO)
    }

    /**
     * fd 0: 空のパイプ、fd 3: `/`、fd 4: `/dev/null`、fd 5: `/dev/random`、fd 6: `/a`（中身は [content]）。待たない設定（空のパイプは `AGAIN`）
     */
    private fun guest(content: ByteArray = ByteArray(0), blocking: Boolean = false, body: Guest.() -> Unit): Unit = timeout(limit) {
        Harness().use { h ->
            val m = h.machine(fuelPerTick = 100_000_000)
            m.vfs.mount(VfsPath.ROOT, FailingSync(TestMemoryFileSystem()), readOnly = false, source = "test:root")
            m.vfs.createDirectory(VfsPath.parse("/dev"))
            m.vfs.mount(VfsPath.parse("/dev"), DevFileSystem(), readOnly = false, source = "dev")
            val a = m.vfs.open(VfsPath.parse("/a"), OpenOptions(read = true, write = true, create = true))
            if (content.isNotEmpty()) m.vfs.write(a, content, 0, content.size)
            a.position = 0
            val files = listOf(
                m.vfs.open(VfsPath.ROOT, OpenOptions(read = true)),
                m.vfs.open(VfsPath.parse("/dev/null"), OpenOptions(read = true, write = true)),
                m.vfs.open(VfsPath.parse("/dev/random"), OpenOptions(read = true)),
                a,
            )
            val ids = m.lock.withLockValue { files.map { m.kernel.objects.add(it) } }
            val pipe = m.lock.withLockValue { m.kernel.objects.add(ByteStream(64)) }
            val b = FakeModule.builder().fuelMetered().memory(16)
            for (name in names) {
                val type = WasiP1.typeOf(name) ?: unimplemented
                b.import(P1.MODULE, name, type)
                b.export(name, type) { c, args -> c.callImport(P1.MODULE, name, *args) }
            }
            for ((from, name) in listOf(WasiP1Kibi.PROCESS to SPAWN, WasiP1Kibi.DEVICE to DEVICE_START)) {
                val type = WasiP1Kibi.typeOf(from, name)!!
                b.import(from, name, type)
                b.export(name, type) { c, args -> c.callImport(from, name, *args) }
            }
            val module = b.build()
            val failure = AtomicReference<Throwable>()
            val driver = TestDriver(ProcessKind.BLOCKING, onConfigure = { ctx, c -> WasiP1.register(ctx, c, module, blocking) }) { ctx ->
                try {
                    Guest(ctx).body()
                } catch (t: Throwable) {
                    failure.set(t)
                }
                StepResult.Exit(0)
            }
            val options = SpawnOptions(
                stdio = StdioSpec(StdioSource.Object(pipe, HandleRights.READ), StdioSource.Closed, StdioSource.Closed),
                fds = ids.withIndex().associate { (i, id) -> i + 3 to StdioSource.Object(id, HandleRights.ALL) },
            )
            finish(h, m, m.spawn(h.program(module), driver, options))
            failure.get()?.let { throw it }
            Unit
        }
    }

    private fun finish(h: Harness, m: Machine, pid: Int) {
        eventually(30_000) {
            h.scheduler.tick()
            m.stateOf(pid).isTerminal
        }
        assertEquals(ProcessState.EXITED, m.stateOf(pid), "${m.rt(pid).lastError}")
    }

    /** 読み書き 1 回の燃料: iovec [count] 個で、合わせて [bytes] バイトを頼んだ */
    private fun io(count: Int, bytes: Int): Long = HostFuel.CALL + count * HostFuel.IOVEC + HostFuel.bytes(bytes.toLong())

    // ---- 登録 ----

    @Test
    fun `登録するホスト関数はどれも費用を宣言し、基本料金を払う`() = timeout(limit) {
        Harness().use { h ->
            val b = FakeModule.builder().fuelMetered().memory(1)
            for (name in WasiP1.specFunctions) b.import(P1.MODULE, name, WasiP1.typeOf(name) ?: unimplemented)
            val module = b.build()
            val imports = AtomicReference<List<WasmHostImport>>()
            val driver = TestDriver(ProcessKind.BLOCKING, onConfigure = { ctx, c ->
                WasiP1.register(ctx, c, module, blocking = true)
                imports.set(c.hostImports.toList())
            }) { StepResult.Exit(0) }
            val m = h.machine()
            finish(h, m, m.spawn(h.program(module), driver, SpawnOptions()))
            assertEquals(WasiP1.specFunctions.size + WasiP1Kibi.functions.size, imports.get().size)
            for (i in imports.get()) {
                val f = i.function
                assertTrue(f is CostedHostFunction, "${i.module}.${i.name} が費用を宣言していない")
                assertEquals(HostFuel.CALL, (f as CostedHostFunction).cost.of(LongArray(16)), "${i.module}.${i.name} の、何も頼まないときの費用")
            }
        }
    }

    @Test
    fun `未実装の関数とproc_exitも基本料金を払う`() = guest {
        assertEquals(Paid(Errno.NOSYS.code, HostFuel.CALL), call("sock_shutdown", 0))
        val before = ctx.fuelHolder.fuel
        assertThrows<WasiP1Exit> { ctx.instance.call("proc_exit", 3) }
        assertEquals(HostFuel.CALL, before - ctx.fuelHolder.fuel)
    }

    // ---- iovec ----

    @Test
    fun `iovecは1024個まで通り、1025個は番地を見ずにINVALで基本料金だけ`() = guest {
        for (name in listOf("fd_read", "fd_write")) {
            // どれも長さ 0（書いていないメモリ）。燃料は個数に比例する
            for (n in listOf(0, 1, 10, 1024)) assertEquals(Paid(0, io(n, 0)), call(name, 4, IOVS.toLong(), n.toLong(), RESULT.toLong()), "$name $n 個")
            for (at in listOf(IOVS.toLong(), 0xffff_fff0L)) {
                assertEquals(Paid(Errno.INVAL.code, HostFuel.CALL), call(name, 4, at, 1025, RESULT.toLong()), name)
                assertEquals(Paid(Errno.INVAL.code, HostFuel.CALL), call(name, 4, at, -1, RESULT.toLong()), name)
            }
            assertEquals(Paid(Errno.FAULT.code, io(1024, 0)), call(name, 4, 0xffff_fff0L, 1024, RESULT.toLong()), name)
        }
        for (name in listOf("fd_pread", "fd_pwrite")) {
            assertEquals(Paid(0, io(1024, 0)), call(name, 4, IOVS.toLong(), 1024, 0, RESULT.toLong()), name)
            assertEquals(Paid(Errno.INVAL.code, HostFuel.CALL), call(name, 4, IOVS.toLong(), 1025, 0, RESULT.toLong()), name)
        }
    }

    // ---- 失敗でも頼んだ量 ----

    @Test
    fun `読みの燃料は、終わり・AGAIN・BADF・FAULTでも頼んだ量に比例する`() = guest {
        for (len in listOf(0, 1, 16, 17, 1_600, 65_536)) {
            val iovs = iov(len)
            val fuel = io(1, len)
            assertEquals(Paid(0, fuel), call("fd_read", 4, iovs, 1, RESULT.toLong()), "/dev/null の終わり $len")
            assertEquals(0, mem.readI32(RESULT))
            if (len > 0) assertEquals(Paid(Errno.AGAIN.code, fuel), call("fd_read", 0, iovs, 1, RESULT.toLong()), "空のパイプ $len")
            assertEquals(Paid(Errno.BADF.code, fuel), call("fd_read", 99, iovs, 1, RESULT.toLong()), "ない fd $len")
            assertEquals(Paid(Errno.FAULT.code, fuel), call("fd_read", 4, iovs, 1, 0xffff_fff0L), "結果の番地が範囲外 $len")
            assertEquals(Paid(0, fuel), call("fd_pread", 4, iovs, 1, 0, RESULT.toLong()), "fd_pread の終わり $len")
            assertEquals(Paid(Errno.BADF.code, fuel), call("fd_write", 99, iovs, 1, RESULT.toLong()), "ない fd への書き $len")
            assertEquals(Paid(Errno.BADF.code, fuel), call("fd_pwrite", 99, iovs, 1, 0, RESULT.toLong()), "ない fd への fd_pwrite $len")
        }
    }

    // ---- 64 KiB ----

    @Test
    fun `64KiBを超える読みは部分で返り、繰り返せば全部読める`() {
        val content = ByteArray(65_536 + 100) { (it * 31 + it / 251).toByte() }
        guest(content) {
            // 2 つに分けた iovec の、後ろの途中で切れる
            val iovs = iov(65_000, 5_000)
            assertEquals(Paid(0, io(2, 65_536)), call("fd_read", 6, iovs, 2, RESULT.toLong()))
            assertEquals(65_536, mem.readI32(RESULT))
            assertArrayEquals(content.copyOf(65_536), mem.read(BUF, 65_536))
            assertEquals(0, call("fd_read", 6, iovs, 2, RESULT.toLong()).errno)
            assertEquals(100, mem.readI32(RESULT))
            assertArrayEquals(content.copyOfRange(65_536, content.size), mem.read(BUF, 100))
            assertEquals(Paid(0, io(2, 65_536)), call("fd_pread", 6, iovs, 2, 0, RESULT.toLong()))
            assertEquals(65_536, mem.readI32(RESULT))
        }
    }

    @Test
    fun `64KiBを超える書きは部分で返り、繰り返せば全部書ける`() = guest {
        val content = ByteArray(65_536 + 100) { (it * 17 + 1).toByte() }
        mem.write(BUF, content)
        assertEquals(Paid(0, io(1, 65_536)), call("fd_write", 6, iov(content.size), 1, RESULT.toLong()))
        assertEquals(65_536, mem.readI32(RESULT))
        mem.writeI32(IOVS, BUF + 65_536)
        mem.writeI32(IOVS + 4, 100)
        assertEquals(Paid(0, io(1, 100)), call("fd_write", 6, IOVS.toLong(), 1, RESULT.toLong()))
        assertEquals(100, mem.readI32(RESULT))
        // 書いたものを、別の番地に 2 回で読み戻す
        val back = BUF + 200_000
        for ((offset, len) in listOf(0 to 65_536, 65_536 to 100)) {
            mem.writeI32(IOVS, back + offset)
            mem.writeI32(IOVS + 4, len)
            assertEquals(0, call("fd_pread", 6, IOVS.toLong(), 1, offset.toLong(), RESULT.toLong()).errno)
            assertEquals(len, mem.readI32(RESULT))
        }
        assertArrayEquals(content, mem.read(back, content.size))
        assertEquals(Paid(0, io(1, 65_536)), call("fd_pwrite", 6, iov(content.size), 1, 0, RESULT.toLong()))
        assertEquals(65_536, mem.readI32(RESULT))
    }

    // ---- 乱数 ----

    @Test
    fun `random_getは1MiBまでで、長さの分を払い、超えたらINVALで基本料金だけ`() = guest {
        for (len in listOf(0L, 1L, 256L, 1L shl 20)) {
            assertEquals(Paid(0, HostFuel.CALL + len * HostFuel.RANDOM_BYTE), call("random_get", 0, len), "$len")
        }
        assertEquals(Paid(Errno.FAULT.code, HostFuel.CALL + 100), call("random_get", 0xffff_fff0L, 100))
        for (len in listOf((1L shl 20) + 1, 0xffff_ffffL)) {
            assertEquals(Paid(Errno.INVAL.code, HostFuel.CALL), call("random_get", 0, len), "$len")
        }
    }

    @Test
    fun `dev_randomは1回256バイトまでで、頼んだ量を払い、繰り返せば全部読める`() = guest {
        var done = 0
        val sizes = ArrayList<Int>()
        while (done < 600) {
            assertEquals(Paid(0, io(1, 600 - done)), call("fd_read", 5, iov(600 - done), 1, RESULT.toLong()))
            sizes += mem.readI32(RESULT)
            done += sizes.last()
        }
        assertEquals(listOf(256, 256, 88), sizes)
    }

    // ---- poll_oneoff ----

    @Test
    fun `poll_oneoffは、知らないタグやFAULTで失敗しても、購読の数の分を払う`() = guest {
        val parse = HostFuel.LIST_ELEMENT + HostFuel.bytes(P1.SUBSCRIPTION_SIZE)
        // 0 で埋まった購読は、すぐそろう時計。読んで解く分に、判定の分が加わる
        assertEquals(
            Paid(0, HostFuel.CALL + 2 * parse + 2 * WasiP1Poll.SUBSCRIPTION_FUEL),
            call("poll_oneoff", SUBS.toLong(), EVENTS.toLong(), 2, RESULT.toLong()),
        )
        for (n in listOf(1, 1024)) {
            // 最後の 1 つだけ知らないタグ
            mem.writeU8(SUBS + (n - 1) * P1.SUBSCRIPTION_SIZE + 8, 99)
            val fuel = HostFuel.CALL + n * parse
            assertEquals(Paid(Errno.INVAL.code, fuel), call("poll_oneoff", SUBS.toLong(), EVENTS.toLong(), n.toLong(), RESULT.toLong()), "$n")
            assertEquals(Paid(Errno.FAULT.code, fuel), call("poll_oneoff", SUBS.toLong(), EVENTS.toLong(), n.toLong(), 0xffff_fff0L), "$n")
        }
        for (n in listOf(0L, 1025L, 0xffff_ffffL)) {
            assertEquals(Paid(Errno.INVAL.code, HostFuel.CALL), call("poll_oneoff", SUBS.toLong(), EVENTS.toLong(), n, RESULT.toLong()), "$n")
        }
    }

    // ---- kibi:* の引数の list ----

    @Test
    fun `kibiの引数のlistを読む関数は、後で失敗しても読んだ分を払う`() = guest(blocking = true) {
        mem.write(BUF, ByteArray(17) { 'a'.code.toByte() })
        mem.write(EVENTS, "/nope".toByteArray())
        // args は 17 バイトと 16 バイト
        for ((i, len) in listOf(17, 16).withIndex()) {
            mem.writeI32(IOVS + i * 8, BUF)
            mem.writeI32(IOVS + i * 8 + 4, len)
        }
        val elements = 2 * HostFuel.LIST_ELEMENT
        val bytes = HostFuel.bytes(17) + HostFuel.bytes(16)
        // ないパス: (path, args, env なし, cwd なし, fds なし, group は inherit, 結果)
        val spawned = paid(SPAWN, EVENTS.toLong(), 5, IOVS.toLong(), 2, 0, 0, 0, 0, 0, 0, IOVS.toLong(), 0, 0, 0, RESULT.toLong())
        assertEquals(HostFuel.CALL + HostFuel.bytes(5) + elements + bytes + 2 * HostFuel.PATH_SEGMENT, spawned)
        assertEquals(1, mem.readU8(RESULT), "err でない")
        // 値は text 17 バイトと bytes 16 バイト。ハンドルは不正
        for ((i, len) in listOf(17, 16).withIndex()) {
            val at = SUBS + i * P1Canonical.VALUE_SIZE
            mem.writeU8(at, if (i == 0) DeviceValueCodec.TEXT else DeviceValueCodec.BYTES)
            mem.writeI32(at + 8, BUF)
            mem.writeI32(at + 12, len)
        }
        val started = paid(DEVICE_START, 99, EVENTS.toLong(), 5, SUBS.toLong(), 2, RESULT.toLong())
        assertEquals(HostFuel.CALL + HostFuel.bytes(5) + elements + HostFuel.bytes(33), started)
        assertEquals(1, mem.readU8(RESULT), "err でない")
    }

    // ---- ほか ----

    @Test
    fun `fd_readdirは1回の上限がなく、列挙した項目と書き出した量を払う`() = guest {
        // 中身は a と dev。書き出さなくても（長さ 0）、列挙した分は払う（#1280）
        val listed = 2 * HostFuel.DIRECTORY_ENTRY
        for (len in listOf(0L, 10L, 100_000L)) {
            val paid = call("fd_readdir", 3, BUF.toLong(), len, 0, RESULT.toLong())
            assertEquals(Paid(0, HostFuel.CALL + listed + HostFuel.bytes(mem.readI32(RESULT).toLong())), paid, "$len")
        }
    }

    @Test
    fun `fsyncがIOで失敗しても、fsyncの燃料を払う`() = guest {
        assertEquals(Paid(Errno.IO.code, HostFuel.CALL + WasiP1Fd.SYNC_FUEL), call("fd_sync", 6))
        assertEquals(Paid(Errno.BADF.code, HostFuel.CALL), call("fd_sync", 99))
    }

    private companion object {
        /** 結果の番地・iovec の並びの番地・中身の番地 */
        const val RESULT = 8
        const val IOVS = 1_024
        const val BUF = 65_536

        /** `poll_oneoff` の購読と結果の番地 */
        const val SUBS = 300_000
        const val EVENTS = 400_000

        const val SPAWN = "[static]process.spawn"
        const val DEVICE_START = "[method]device.start"
    }
}
