package pro.ikili.kibicomputers.core.persist

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.OptionalLong
import java.util.UUID
import java.util.stream.Stream

/**
 * 台の走りの区切り（#1284）: 新しい走りの始まり（[MachineSaveStore.beginNewRun]）と、復元の前に大きい世代を消す仕事
 * （[MachineSaveStore.discardNewer]）・基準を忘れること（[MachineSaveStore.prepareRestore]）
 */
class MachineRunBoundaryTest {
    @TempDir
    lateinit var dir: Path

    private val p = MachineOwner("minecraft:overworld", 0, 64, 0)
    private val q = MachineOwner("minecraft:overworld", 16, 64, 0)
    private val manual = ManualSaveExecutor()
    private val store by lazy { MachineSaveStore(dir, MachineIdIndex(), "test", manual) }

    private fun src(base: DeltaBase? = null): MachineSnapshotSource = object : MachineSnapshotSource {
        override val deltaBase: DeltaBase? get() = base

        override fun build(id: UUID, generation: Long, modVersion: String): MachineSnapshot =
            MachineSnapshot(id, generation, modVersion, listOf(SnapshotSection(SnapshotSection.KERNEL, 1, ByteArray(16))), deltaBase = base)
    }

    /** 全体の世代を [count] 個書いた台 */
    private fun written(count: Int): MachineIdentity {
        var identity = store.assignNewId(p)!!
        repeat(count) { identity = store.write(identity, p, src()).identity }
        return identity
    }

    private fun onDisk(identity: MachineIdentity) = store.generationsOnDisk(identity.id)

    @Test
    fun `新しい走りは前の世代を全部消し、owner_binと番号の続きは残す`() {
        val identity = written(3)
        // 前の走りの、まだ書き終わっていない世代
        val old = store.submit(identity, p, src(), null)
        assertTrue(store.beginNewRun(old.identity, p))
        assertNull(store.currentBase(identity.id))
        manual.runAll()
        assertEquals(emptyList<Long>(), onDisk(identity), "書き込み中だった前の走りの世代も消える")
        assertEquals(OwnerRecord(0, p), OwnerRecord.read(store.directoryOf(identity.id).resolve(OwnerRecord.FILE_NAME)))

        // 遅れて届いた前の走りの完了は、最新の世代・基準を進めない（進めると、次の保存が消した基準を指す差分になる）
        assertTrue(store.pollCompleted().single().succeeded)
        assertNull(store.deltaBaseFor(old.identity, p))
        assertEquals(OptionalLong.empty(), store.latestGeneration(identity.id))

        val next = store.submit(old.identity, p, src(), null)
        assertEquals(5, next.identity.generation, "番号は使い回さない")
        assertEquals(1, next.writes, "owner.bin は書き直さない")
        manual.runAll()
        assertTrue(store.pollCompleted().single().succeeded)
        assertEquals(listOf(5L), onDisk(identity))
        assertEquals(5, store.deltaBaseFor(next.identity, p)!!.generation)
    }

    @Test
    fun `持ち主かepochが合わなければ、何も消さない`() {
        val identity = written(2)
        assertFalse(store.beginNewRun(identity, q))
        assertFalse(store.beginNewRun(identity.copy(epoch = 1), p))
        assertFalse(store.beginNewRun(MachineIdentity(UUID.randomUUID(), 1, 0), p))
        assertEquals(0, manual.size)
        assertEquals(listOf(1L, 2L), onDisk(identity))
    }

    @Test
    fun `全部消すときは番号の小さい順に消し、1つ失敗したら止める`() {
        val identity = written(11)
        store.changeHook = StoreChangeHook { change, path ->
            if (change == StoreChange.DELETE && path == store.generationFile(identity.id, 10)) throw IOException("Permission denied")
        }
        store.beginNewRun(identity, p)
        manual.runAll()
        assertEquals(listOf(10L, 11L), onDisk(identity), "残るのは新しい側だけ")
    }

    @Test
    fun `ディレクトリの削除は、世代を番号の大きい順に消す（差分より先に基準を消さない）`() {
        val identity = written(10)
        val deleted = ArrayList<String>()
        store.changeHook = StoreChangeHook { change, path -> if (change == StoreChange.DELETE) deleted += path.fileName.toString() }
        store.delete(identity.id)
        manual.runAll()
        assertEquals((10 downTo 1).map { "$it.bin" } + OwnerRecord.FILE_NAME + identity.id.toString(), deleted)
    }

    @Test
    fun `大きい世代だけを消し、消し終えたことを知らせる`() {
        val identity = written(4)
        val done = store.discardNewer(identity.id, 2) { false }
        assertFalse(done.isDone)
        manual.runAll()
        assertTrue(done.isDone && !done.isCompletedExceptionally)
        assertEquals(listOf(1L, 2L), onDisk(identity))
    }

    @Test
    fun `復元が取り消された後に走る仕事は、新しい走りの世代を消さない`() {
        val identity = written(2)
        var cancelled = false
        store.discardNewer(identity.id, 1) { cancelled }
        cancelled = true
        manual.runAll()
        assertEquals(listOf(1L, 2L), onDisk(identity))
    }

    @Test
    fun `列挙か削除に失敗した、または列が閉じていれば、例外で終わる`() {
        val identity = written(2)
        val lister = store.generationLister
        val failures = listOf<(Path) -> Stream<Path>>(
            { throw IOException("Input/output error") },
            // 列挙の途中の失敗
            { Stream.of(it).map { throw UncheckedIOException(IOException("Input/output error")) } },
        )
        for (failure in failures) {
            store.generationLister = failure
            val done = store.discardNewer(identity.id, 1) { false }
            manual.runAll()
            assertTrue(done.isCompletedExceptionally)
            assertEquals(emptyList<Long>(), store.generationsOnDisk(identity.id))
        }
        store.generationLister = lister

        store.changeHook = StoreChangeHook { _, _ -> throw IOException("Permission denied") }
        val undeletable = store.discardNewer(identity.id, 1) { false }
        manual.runAll()
        assertTrue(undeletable.isCompletedExceptionally)

        manual.close()
        assertTrue(store.discardNewer(identity.id, 1) { false }.isCompletedExceptionally, "待っている復元を残さない")
        assertEquals(listOf(1L, 2L), onDisk(identity))
    }

    @Test
    fun `引き取りのowner_binが書けない台では消さず、IDを外して次の保存で振り直す`() {
        val identity = written(2)
        store.index.removeIfOwner(identity.id, p)
        val taken = store.claim(identity.id.toString(), identity.generation, identity.epoch, q)
        assertEquals(ClaimResult.TAKEN_OVER, taken.result)
        store.changeHook = StoreChangeHook { change, path ->
            if (change == StoreChange.RENAME && path.fileName.toString() == OwnerRecord.FILE_NAME) throw IOException("No space left on device")
        }
        assertTrue(store.beginNewRun(taken.identity!!, q))
        manual.runAll()
        store.changeHook = null
        store.pollCompleted()
        assertEquals(listOf(1L, 2L), onDisk(identity), "使えない ID のディレクトリは触らない")
        assertNull(store.ownerOf(identity.id), "登録を新しくしても、失敗を受け取れば ID は外れる")
        assertNotEquals(identity.id, store.submit(taken.identity, q, src(), null).identity.id)
    }

    @Test
    fun `引き取りのowner_binが列に残っていても、新しい走りの世代はowner_binの後に書かれる`() {
        val identity = written(2)
        store.index.removeIfOwner(identity.id, p)
        val taken = store.claim(identity.id.toString(), identity.generation, identity.epoch, q).identity!!
        assertTrue(store.beginNewRun(taken, q))
        val next = store.submit(taken, q, src(), null)
        manual.runAll()
        assertTrue(store.pollCompleted().single().succeeded)
        assertEquals(OwnerRecord(1, q), OwnerRecord.read(store.directoryOf(identity.id).resolve(OwnerRecord.FILE_NAME)))
        assertEquals(listOf(next.identity.generation), onDisk(identity))
    }

    @Test
    fun `復元の前に、まだ受け取っていない完了の分も含めて基準を忘れる`() {
        val identity = written(1)
        val pending = store.submit(identity, p, src(), null)
        manual.runAll()
        store.prepareRestore(identity.id)
        assertNull(store.currentBase(identity.id))
        assertEquals(OptionalLong.of(2), store.latestGeneration(identity.id))
        // 完了は捨てずに、次の受け取りで返す
        assertNotNull(store.pollCompleted().single { it.pending === pending }.result)
        assertNull(store.currentBase(identity.id))
    }

    @Test
    fun `ディレクトリがないのと、列挙できないのを分ける`() {
        assertEquals(emptyList<Long>(), store.listGenerations(UUID.randomUUID()))
        val id = UUID.randomUUID()
        Files.write(store.directoryOf(id), byteArrayOf(1))
        assertEquals(emptyList<Long>(), store.generationsOnDisk(id))
        org.junit.jupiter.api.assertThrows<IOException> { store.listGenerations(id) }
    }
}
