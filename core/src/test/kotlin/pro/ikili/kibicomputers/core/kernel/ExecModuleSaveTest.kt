package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.kernel.boot.BootVolume
import pro.ikili.kibicomputers.core.kernel.boot.BootVolumeOpener
import pro.ikili.kibicomputers.core.kernel.fd.StdioSource
import pro.ikili.kibicomputers.core.kernel.fd.StdioSpec
import pro.ikili.kibicomputers.core.kernel.io.ByteStream
import pro.ikili.kibicomputers.core.kernel.obj.HandleRights
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.ColdBootCause
import pro.ikili.kibicomputers.core.persist.FileModuleStore
import pro.ikili.kibicomputers.core.persist.MachineIdIndex
import pro.ikili.kibicomputers.core.persist.MachineOwner
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.RestoreListener
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.RestoreRequest
import pro.ikili.kibicomputers.core.persist.RestoreSource
import pro.ikili.kibicomputers.core.persist.SaveRefusal
import pro.ikili.kibicomputers.core.runtime.WasmBinary
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** 実行したファイルは、保存の世代が指したときだけ置き場に書く（#1285。設計レビュー G037 の再現の裏返し）。1 台の量は exec で断る */
class ExecModuleSaveTest {
    @TempDir
    lateinit var dir: Path

    private val limit = Duration.ofSeconds(240)
    private val modules by lazy { FileModuleStore(dir.resolve("modules")) }
    private val saves by lazy { MachineSaveStore(dir.resolve("machines"), MachineIdIndex(), "test", modules = modules) }
    private val owner = MachineOwner("minecraft:overworld", 0, 64, 0)

    private fun stored(): Int = dir.resolve("modules").let { root -> if (Files.exists(root)) Files.list(root).use { it.count().toInt() } else 0 }

    /** 振る舞いは [base] と同じで、[size] バイトの詰め物と [salt] だけが違う WASM */
    private fun padded(base: ByteArray, size: Int, salt: Int): ByteArray {
        val body = byteArrayOf(1, 'p'.code.toByte()) + ByteArray(size) + byteArrayOf(salt.toByte(), (salt shr 8).toByte())
        return base + byteArrayOf(0) + WasmBinary.uleb(body.size.toLong()) + body
    }

    private val exit: ByteArray by lazy { LinkTesting.wat("(module (memory (export \"memory\") 1) (func (export \"_start\")))") }
    private val prompt: ByteArray by lazy { requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/prompt-wasi.wasm")).use { it.readBytes() } }

    private fun write(m: Machine, path: String, bytes: ByteArray) {
        val f = m.vfs.open(VfsPath.parse(path), OpenOptions(read = true, write = true, create = true, truncate = true))
        assertEquals(bytes.size, m.vfs.write(f, bytes, 0, bytes.size))
        m.vfs.close(f)
    }

    private fun machine(h: Harness): Machine = h.machine(fuelPerTick = 10_000_000, memoryBytes = 64L * 1024 * 1024).also { m ->
        m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "disk:root")
        m.vfs.createDirectory(VfsPath.parse("/bin"))
        m.vfs.createDirectory(VfsPath.parse("/tmp"))
        assertEquals(null, m.mountTmp())
    }

    // sharePrograms = false: 中身の違う多数の（大きな）プログラムを、JVM の中の共有の表に残さない
    private fun harness() = Harness(execRuntime = EndiveRuntime(), moduleStore = modules, sharePrograms = false).also {
        it.scheduler.hooks.retainedCodeLimit = Long.MAX_VALUE
    }

    /** 入力を待ち続ける `prompt` を、詰め物を変えて動かす */
    private fun startPrompt(m: Machine, path: String): Int {
        val (input, output) = m.lock.withLockValue {
            ByteStream(4096).also { m.kernel.objects.add(it) }.id to ByteStream(4096).also { m.kernel.objects.add(it) }.id
        }
        val stdio = StdioSpec(StdioSource.Object(input, HandleRights.READ), StdioSource.Object(output, HandleRights.WRITE), StdioSource.Closed)
        return m.exec(path, KernelDrivers.DEFAULT, SpawnOptions(args = listOf("prompt"), stdio = stdio))
    }

    private fun awaitWaiting(h: Harness, m: Machine, pids: List<Int>) = eventually(60_000, "入力を待たない") {
        h.scheduler.tick()
        pids.all { m.stateOf(it) == ProcessState.WAITING_EVENT } && m.isAtWaitPoint
    }

    @Test
    fun `保存しなければ、中身の違うファイルを200回execしても置き場は0個`() = timeout(limit) {
        harness().use { h ->
            val m = machine(h)
            repeat(200) { i ->
                write(m, "/tmp/x", padded(exit, 1024, i))
                val pid = m.exec("/tmp/x", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("x")))
                eventually(60_000, "終わらない") {
                    h.scheduler.tick()
                    m.stateOf(pid).isTerminal
                }
                assertEquals(ProcessState.EXITED, m.stateOf(pid))
            }
            assertEquals(0, stored())
            m.close()
        }
    }

    @Test
    fun `標準OSのシェルのループで中身を変えながら実行しても増えない`() = timeout(limit) {
        val image = requireNotNull(ImageFileSystem.bundled("os")) { "os.zip がリソースにない" }
        fun file(path: String): ByteArray {
            val stat = image.stat(VfsPath.parse(path))
            return ByteArray(stat.size.toInt()).also { image.read(stat.node, 0, it, 0, it.size) }
        }
        harness().use { h ->
            val m = machine(h)
            for (name in listOf("sh", "cat")) write(m, "/bin/$name", file("/bin/$name"))
            m.vfs.createDirectory(VfsPath.parse("/work"))
            write(m, "/work/x", exit)
            write(m, "/work/sec", padded(ByteArray(0), 64, 1))
            val pid = m.exec(
                "/bin/sh",
                KernelDrivers.DEFAULT,
                SpawnOptions(
                    args = listOf("sh", "-c", "cd /work; for i in 1 2 3 4 5 6 7 8 9 10; do cat sec >>x; ./x || exit 1; done"),
                    env = mapOf("PATH" to "/bin"), cwd = "/", fds = SpawnOptions.ROOT_PREOPEN,
                ),
            )
            val rt = m.rt(pid)
            eventually(120_000, "終わらない") {
                h.scheduler.tick()
                rt.process.state.isTerminal
            }
            assertEquals(0, rt.process.exitCode)
            assertTrue(m.vfs.stat(VfsPath.parse("/work/x")).size > 10 * 64, "中身が変わっていない")
            assertEquals(0, stored())
            m.close()
        }
    }

    @Test
    fun `動いているモジュールの合計の上限は、超えるexecだけをAGAINで断り、上限の近くで保存しても全部戻る`() = timeout(limit) {
        val size = 15 * 1024 * 1024
        harness().use { h ->
            val m = machine(h)
            write(m, "/bin/init", prompt)
            val init = startPrompt(m, "/bin/init")
            m.lock.withLockValue { m.kernel.initPid = init }
            val live = mutableListOf(init)
            for (i in 1..3) write(m, "/bin/big$i", padded(prompt, size, i))
            live += startPrompt(m, "/bin/big1")
            live += startPrompt(m, "/bin/big2")
            awaitWaiting(h, m, live)
            val before = m.lock.withLockValue { m.kernel.processes.size }
            assertEquals(Errno.AGAIN, assertThrows<FsException> { startPrompt(m, "/bin/big3") }.errno)
            assertEquals(before, m.lock.withLockValue { m.kernel.processes.size }, "何も作らずに断る")
            // もう動いているものと同じ中身なら、増えないので断らない
            live += startPrompt(m, "/bin/big2")
            awaitWaiting(h, m, live)

            val source = m.captureSnapshot(CapturePolicy.SKIP_IF_TRANSIENT)!!
            assertEquals(3, source.modules.size)
            val identity = saves.write(saves.assignNewId(owner)!!, owner, source).identity
            assertEquals(3, stored())
            assertEquals(emptyList<Int>(), saves.readGeneration(identity.id, identity.generation).snapshot.killedPids)
            m.close()

            h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "root") BootVolume(TestMemoryFileSystem(), readOnly = false) else null }
            val outcomes = CopyOnWriteArrayList<Pair<RestoreOutcome, ColdBootCause?>>()
            val restored = h.machine(fuelPerTick = 10_000_000, memoryBytes = 64L * 1024 * 1024)
            val listener = RestoreListener { _, outcome, cause -> outcomes += outcome to cause }
            val config = BootConfig.builder().addBootDisk("none").build()
            assertTrue(restored.restore(RestoreRequest(RestoreSource(saves, identity.id, identity.generation), config, listener)))
            eventually(120_000, "知らせが来ない") {
                h.scheduler.tick()
                outcomes.isNotEmpty()
            }
            assertEquals(listOf(RestoreOutcome.RESTORED to null), outcomes.toList())
            awaitWaiting(h, restored, live)
            restored.close()

            // 台を消すと、モジュールも消える
            saves.delete(identity.id)
            assertEquals(0, stored())
        }
    }

    @Test
    fun `保存を断られた理由は、断られ始めたときに1回だけコンソールに出る`() = timeout(limit) {
        val console = StringBuffer()
        val host = object : MachineHost {
            override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

            override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
                console.append(String(bytes))
            }
        }
        harness().use { h ->
            val m = h.machine(host = host)
            fun count(refusal: SaveRefusal): Int {
                repeat(3) { h.scheduler.tick() }
                return console.toString().split(refusal.consoleNotice).size - 1
            }
            repeat(3) { m.noteSaveRefused(SaveRefusal.OWNER_LIMIT) }
            assertEquals(1, count(SaveRefusal.OWNER_LIMIT))
            m.noteSaveRefused(SaveRefusal.LOW_DISK)
            assertEquals(1, count(SaveRefusal.LOW_DISK))
            // 一度保存できたら、次に断られたときにまた出す
            m.noteSaveRefused(null)
            m.noteSaveRefused(SaveRefusal.LOW_DISK)
            assertEquals(2, count(SaveRefusal.LOW_DISK))
            assertFalse(console.contains("null"))
            m.close()
        }
    }
}
