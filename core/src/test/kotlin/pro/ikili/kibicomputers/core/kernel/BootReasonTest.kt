package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.boot.BootVolume
import pro.ikili.kibicomputers.core.kernel.boot.BootVolumeOpener
import pro.ikili.kibicomputers.core.kernel.process.Shebang
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.kernel.vfs.fsError
import pro.ikili.kibicomputers.core.log.LogRecorder
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.validation.UserReasons
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** init を動かせない理由（#1387）: 画面には英語だけを書き、内部の診断の文は [MachineHost.onBootFailed] とサーバーのログに渡す */
class BootReasonTest {
    /**
     * @param reason 画面の 2 行目の理由（`null` なら 2 行目を出さない）
     * @param detail [MachineHost.onBootFailed] に渡る診断の文に含まれるもの
     */
    private class Case(val name: String, val fs: FileSystem, val errno: Errno, val reason: String?, val detail: String)

    private fun wat(source: String): ByteArray = WitTool.wat(source.replace('%', '$'))

    /** [import] を持つコマンド */
    private fun importing(import: String): ByteArray =
        wat("(module $import (memory (export \"memory\") 1) (func (export \"_start\")))")

    private fun disk(init: ByteArray, size: Int = init.size): TestMemoryFileSystem = TestMemoryFileSystem().also { fs ->
        fs.createDirectory(VfsPath.parse("/sbin"))
        val node = fs.createFile(VfsPath.parse(BootConfig.INIT_PATH))
        fs.write(node, 0, init, 0, init.size)
        fs.setSize(node, size.toLong())
    }

    /** init を読むと、ホストのパスの入った message で断るディスク（`DiskFileSystem` の `AccessDeniedException` と同じ形） */
    private fun unreadable(): FileSystem = object : FileSystem by disk(byteArrayOf(0)) {
        override fun read(node: Long, position: Long, dst: ByteArray, off: Int, len: Int): Int = fsError(Errno.ACCES, HOST_PATH)
    }

    @Test
    fun `動かせないinitの理由は、画面には英語だけを書き、診断の文はonBootFailedに渡す`() = timeout(Duration.ofSeconds(180)) {
        val magic = byteArrayOf(0, 'a'.code.toByte(), 's'.code.toByte(), 'm'.code.toByte())
        val simd = wat(
            """
            (module
              (import "wasi_snapshot_preview1" "fd_read" (func %read (param i32 i32 i32 i32) (result i32)))
              (memory (export "memory") 1)
              (func (export "_start") (local v128)
                (drop (call %read (i32.const 0) (i32.const 0) (i32.const 0) (i32.const 0)))))
            """,
        )
        val max = MachineLimits.MAX_EXECUTABLE_BYTES
        val cases = listOf(
            Case("text", disk("plain text".toByteArray()), Errno.NOEXEC, UserReasons.NOT_RUNNABLE, "WASM として読めない"),
            Case("broken", disk(magic + byteArrayOf(1, 0, 0, 0, 0x7F)), Errno.NOEXEC, UserReasons.NOT_RUNNABLE, "WASM として読めない"),
            Case("shebang-empty", disk("#!\n".toByteArray()), Errno.NOEXEC, UserReasons.SHEBANG_NO_INTERPRETER, "シバン"),
            Case(
                "shebang-long",
                disk("#!/${"a".repeat(Shebang.MAX_LINE_BYTES)}".toByteArray()),
                Errno.NOEXEC,
                "the #! line is too long (limit 256 bytes)",
                "シバン",
            ),
            Case("shebang-nul", disk("#!/bin/\u0000sh\n".toByteArray()), Errno.NOEXEC, UserReasons.SHEBANG_NUL, "シバン"),
            Case(
                "shebang-utf8",
                disk(byteArrayOf('#'.code.toByte(), '!'.code.toByte(), 0xFF.toByte(), '\n'.code.toByte())),
                Errno.NOEXEC,
                UserReasons.SHEBANG_NOT_UTF8,
                "シバン",
            ),
            Case(
                "import",
                disk(importing("""(import "env" "foo" (func))""")),
                Errno.NOEXEC,
                "import env.foo is not available on this computer",
                "許可していない import",
            ),
            // 端末の制御の文字（ESC・BEL）は消す
            Case(
                "control",
                disk(importing("""(import "env" "a\1b[31m\07b" (func))""")),
                Errno.NOEXEC,
                "import env.a[31mb is not available on this computer",
                "許可していない import",
            ),
            Case("simd", disk(simd), Errno.NOEXEC, UserReasons.UNSUSPENDABLE, "待機点に変換できない"),
            Case("large", disk(magic, max + 1), Errno.FBIG, "the file is too large (limit $max bytes)", "大きすぎる"),
            Case("unreadable", unreadable(), Errno.ACCES, null, HOST_PATH),
        )
        lateinit var machine: Machine
        val underLock = AtomicInteger()
        LogRecorder.capture("kibicomputers.guest") { if (machine.lock.isHeldByCurrentThread) underLock.incrementAndGet() }.use { log ->
            Harness(execRuntime = EndiveRuntime()).use { h ->
                val console = StringBuffer()
                val failures = CopyOnWriteArrayList<Pair<BootFailure, String>>()
                val host = object : MachineHost {
                    override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

                    override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
                        console.append(String(bytes, Charsets.UTF_8))
                    }

                    override fun onBootFailed(machine: Machine, failure: BootFailure, detail: String) {
                        failures += failure to detail
                    }
                }
                val disks = cases.associate { it.name to it.fs }
                h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> disks[id]?.let { BootVolume(it, readOnly = false) } }
                for (case in cases) {
                    console.setLength(0)
                    failures.clear()
                    // 詳しいログは 1 台につき 1 行なので、場合ごとに台を作る（本番のケースも、電源を入れるたびに台を作る）
                    val m = h.machine(fuelPerTick = 10_000_000, host = host)
                    machine = m
                    assertTrue(m.boot(BootConfig.builder().addBootDisk(case.name).build()), case.name)
                    val prefix = "マシン ${m.id} の起動に失敗した（${BootFailure.INIT_NOT_EXECUTABLE}）"
                    // ログは通知とは別に、起動用のスレッドがロックを放した後に出すので、両方がそろうまで待つ
                    eventually(30_000, "${case.name}: 失敗が届かない") {
                        h.scheduler.tick()
                        Thread.sleep(1)
                        failures.isNotEmpty() && log.messages().any { it.startsWith(prefix) }
                    }
                    val text = console.toString().replace("\r\n", "\n")
                    assertEquals(
                        "kibi: booting from disk ${case.name}\nkibi: cannot start /sbin/init: ${case.errno}\n" +
                            case.reason?.let { "kibi: $it\n" }.orEmpty(),
                        text,
                    )
                    assertTrue(text.all { it == '\n' || it in ' '..'~' }, "${case.name}: 印字できる ASCII だけでない: $text")
                    val (failure, detail) = failures.single()
                    assertEquals(BootFailure.INIT_NOT_EXECUTABLE, failure, case.name)
                    assertTrue(case.detail in detail, "${case.name}: $detail")
                    // onBootFailed の受け手が detail を捨てても、サーバーのログに残る。制御の文字はログでも生のまま出さない
                    val line = log.messages().single { it.startsWith(prefix) }
                    assertTrue(case.detail in line && line.none { it.isISOControl() }, "${case.name}: $line")
                }
            }
        }
        assertEquals(0, underLock.get(), "カーネルロックの中でログを出した")
    }

    private companion object {
        const val HOST_PATH = "C:\\サーバー\\world\\init"
    }
}
