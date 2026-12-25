package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.computer.DiskStore
import pro.ikili.kibicomputers.core.computer.PartTier
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.FullSaveRule
import pro.ikili.kibicomputers.core.persist.MachineIdIndex
import pro.ikili.kibicomputers.core.persist.MachineOwner
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.MachineSnapshotSource
import pro.ikili.kibicomputers.core.persist.RestoreListener
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.RestoreRequest
import pro.ikili.kibicomputers.core.persist.RestoreSource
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

/** あるはずのディスクのフォルダがなく、空のフォルダを作ったときの知らせ（#1319）。コンソールに出すのは起動の途中だけ */
class DiskFolderMissingTest {
    @TempDir
    lateinit var dir: Path

    private val limit = Duration.ofSeconds(180)

    private val store by lazy { DiskStore(dir.resolve("disks")) }

    /** コンソールの出力をためる受け手 */
    private class Console : MachineHost {
        val text = StringBuffer()

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

        override fun onConsoleOutput(machine: Machine, bytes: ByteArray) {
            text.append(String(bytes, Charsets.UTF_8))
        }

        /** フォルダの知らせの行 */
        fun notices(): List<String> = text.lines().filter { "disk folder" in it }
    }

    /** [body] の間に出た、ディスク [id] についての WARN を返す */
    private fun warningsOf(id: String, body: () -> Unit): List<String> {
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
            body()
        } finally {
            logger.removeHandler(handler)
        }
        return warnings.toList()
    }

    private fun environment(store: DiskStore, vararg ids: String): MachineEnvironment =
        MachineEnvironment.builder().disks(store.snapshot(ids.associateWith { PartTier.TIER_1 })).build()

    /** 本番と同じ候補の順（ディスク [id] → 同梱 OS）で、[id] を `/home` にする */
    private fun bootConfig(id: String): BootConfig = BootConfig.builder().bootDisks(listOf(id, "image:os")).homeDisk(id).build()

    /** [store] のディスク [id] を挿して起動し、同梱 OS が動くまで待つ */
    private fun Harness.booted(store: DiskStore, id: String, console: Console): Machine {
        val m = machine(fuelPerTick = 10_000_000, host = console, environment = environment(store, id))
        assertTrue(m.boot(bootConfig(id)))
        eventually(60_000, "起動しない: ${console.text}") {
            scheduler.tick()
            m.state == MachineState.RUNNING && !m.isBooting && "kibi: booting from disk image:os" in console.text
        }
        return m
    }

    /** ここまでに積んだコンソールの出力が届くまで回す（知らせは積んだ順に配るので、出ていないことをこの後で確かめられる） */
    private fun Harness.drainConsole(m: Machine, console: Console) {
        m.writeConsoleLine("kibi: end of test")
        eventually(60_000, "コンソールに届かない: ${console.text}") {
            scheduler.tick()
            "kibi: end of test" in console.text
        }
    }

    /**
     * [store] のディスク [id] を挿して起動する。起動の候補として開くのが先で、`/home` にマウントするときにはもうフォルダがある。
     * 起動のたびの、WARN とコンソールの知らせの行を返す
     */
    private fun boot(store: DiskStore, id: String): Pair<List<String>, List<String>> {
        val console = Console()
        val warnings = warningsOf(id) {
            Harness(execRuntime = EndiveRuntime()).use { h -> h.booted(store, id, console).close() }
        }
        assertTrue(Files.isDirectory(store.directoryOf(id)!!), "フォルダを作る振る舞いは変えない")
        return warnings to console.notices()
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

    @Test
    fun `復元でフォルダを作ったときは、WARNだけでコンソールには出さない`() = timeout(limit) {
        val id = store.newId()
        val modules = MemoryModuleStore()
        val saves = MachineSaveStore(Files.createDirectories(dir.resolve("saves")), MachineIdIndex(), "test", modules = modules)
        val owner = MachineOwner("minecraft:overworld", 0, 64, 0)
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h ->
            val m = h.booted(store, id, Console())
            var source: MachineSnapshotSource? = null
            eventually(60_000, "写しが取れない") {
                h.scheduler.tick()
                source = m.captureSnapshot(CapturePolicy.SKIP_IF_TRANSIENT, null, FullSaveRule(1.0))
                source != null
            }
            val identity = saves.write(saves.assignNewId(owner)!!, owner, source!!).identity
            m.close()
            Files.delete(store.directoryOf(id)!!)

            val console = Console()
            val outcomes = CopyOnWriteArrayList<RestoreOutcome>()
            val warnings = warningsOf(id) {
                // 開き直したサーバーの形: 置き場は、前に付けた識別子を覚えていない
                val restored = h.machine(fuelPerTick = 10_000_000, host = console, environment = environment(DiskStore(store.root), id))
                val from = RestoreSource(saves, identity.id, identity.generation)
                assertTrue(restored.restore(RestoreRequest(from, bootConfig(id), RestoreListener { _, outcome, _ -> outcomes += outcome })))
                eventually(60_000, "知らせが来ない") {
                    h.scheduler.tick()
                    outcomes.isNotEmpty()
                }
                assertEquals(listOf(RestoreOutcome.RESTORED), outcomes.toList())
                h.drainConsole(restored, console)
                restored.close()
            }
            assertTrue(Files.isDirectory(store.directoryOf(id)!!), "復元でも今は空で作る")
            assertEquals(1, warnings.size, "$warnings")
            assertEquals(emptyList<String>(), console.notices())
        }
    }

    @Test
    fun `動いている間に挿したディスクのフォルダを作ったときは、WARNだけでコンソールには出さない`() = timeout(limit) {
        val home = store.newId()
        // 前のサーバーの起動で付けた識別子（この置き場は覚えていない）
        val added = DiskStore(store.root).newId()
        val console = Console()
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val m = h.booted(store, home, console)
            val warnings = warningsOf(added) {
                assertFalse(m.disksChanged(store.snapshot(mapOf(home to PartTier.TIER_1, added to PartTier.TIER_1))))
                eventually(60_000, "挿したディスクをマウントしない") {
                    h.scheduler.tick()
                    m.lock.withLockValue { m.kernel.mounts.bySource("disk:$added") != null }
                }
                h.drainConsole(m, console)
            }
            assertEquals(1, warnings.size, "$warnings")
            assertEquals(emptyList<String>(), console.notices())
            m.close()
        }
    }
}
