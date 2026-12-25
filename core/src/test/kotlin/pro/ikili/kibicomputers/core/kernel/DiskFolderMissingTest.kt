package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.computer.DiskStore
import pro.ikili.kibicomputers.core.computer.PartTier
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** あるはずのディスクのフォルダがなく、起動で空のフォルダを作ったときの知らせ（#1319） */
class DiskFolderMissingTest {
    @TempDir
    lateinit var dir: Path

    private val limit = Duration.ofSeconds(180)

    private val store by lazy { DiskStore(dir.resolve("disks")) }

    /**
     * [store] のディスク [id] を挿し、本番と同じ候補の順（ディスク → 同梱 OS）で起動する。起動の候補として開くのが先で、`/home` に
     * マウントするときにはもうフォルダがある。起動のたびの、WARN とコンソールの知らせの行を返す
     */
    private fun boot(store: DiskStore, id: String): Pair<List<String>, List<String>> {
        val console = StringBuffer()
        val host = object : MachineHost {
            override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

            override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
                console.append(String(bytes, Charsets.UTF_8))
            }
        }
        // JUL のロガーは弱参照で持たれるので、ここで持ったままにする
        val logger = Logger.getLogger("kibicomputers.machine")
        val warnings = CopyOnWriteArrayList<String>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                if (record.level == Level.WARNING && id in record.message) warnings += record.message
            }

            override fun flush() = Unit

            override fun close() = Unit
        }
        logger.addHandler(handler)
        try {
            Harness(execRuntime = EndiveRuntime()).use { h ->
                val disks = store.snapshot(mapOf(id to PartTier.TIER_1))
                val m = h.machine(fuelPerTick = 10_000_000, host = host, environment = MachineEnvironment.builder().disks(disks).build())
                assertTrue(m.boot(BootConfig.builder().bootDisks(listOf(id, "image:os")).homeDisk(id).build()))
                eventually(60_000, "起動しない: $console") {
                    h.scheduler.tick()
                    m.state == MachineState.RUNNING && !m.isBooting && "kibi: booting from disk image:os" in console
                }
                m.close()
            }
        } finally {
            logger.removeHandler(handler)
        }
        assertTrue(Files.isDirectory(store.directoryOf(id)!!), "フォルダを作る振る舞いは変えない")
        return warnings.toList() to console.lines().filter { "disk folder" in it }
    }

    private val none = emptyList<String>() to emptyList<String>()

    private fun assertNotified(store: DiskStore, id: String) {
        val (warnings, console) = boot(store, id)
        assertEquals(1, warnings.size, "$warnings")
        assertTrue(store.directoryOf(id)!!.toAbsolutePath().toString() in warnings[0], warnings[0])
        assertEquals(listOf("kibi: disk folder was missing, created empty: disks/$id"), console)
    }

    @Test
    fun `付けたばかりの識別子では知らせず、一度開いたフォルダが消えていたら1回だけ知らせる`() = timeout(limit) {
        val id = store.newId()
        // 識別子だけ付けて、開かないまま表を作り直しても（部品が足りないまま電源を押した形）、まだ新しいディスク
        store.snapshot(mapOf(id to PartTier.TIER_1))
        assertEquals(none, boot(store, id))
        assertEquals(none, boot(store, id), "フォルダがある")
        Files.delete(store.directoryOf(id)!!)
        assertNotified(store, id)
        assertEquals(none, boot(store, id), "作った後はもう知らせない")
    }

    @Test
    fun `前のサーバーの起動で付けた識別子のフォルダがなければ知らせる`() = timeout(limit) {
        val id = store.newId()
        assertNotified(DiskStore(store.root), id)
    }
}
