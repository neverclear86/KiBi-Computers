package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.persist.CaptureAttempt
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.ColdBootCause
import pro.ikili.kibicomputers.core.persist.DeltaBase
import pro.ikili.kibicomputers.core.persist.FullSaveRule
import pro.ikili.kibicomputers.core.persist.MachineIdIndex
import pro.ikili.kibicomputers.core.persist.MachineIdentity
import pro.ikili.kibicomputers.core.persist.MachineOwner
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.MachineSnapshotSource
import pro.ikili.kibicomputers.core.persist.ManualSaveExecutor
import pro.ikili.kibicomputers.core.persist.RestoreListener
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.core.persist.RestoreRequest
import pro.ikili.kibicomputers.core.persist.RestoreSource
import pro.ikili.kibicomputers.core.persist.SnapshotSection
import pro.ikili.kibicomputers.core.persist.SaveReadiness
import pro.ikili.kibicomputers.core.persist.StoreChange
import pro.ikili.kibicomputers.core.persist.StoreChangeHook
import pro.ikili.kibicomputers.core.persist.judgeRestore
import pro.ikili.kibicomputers.core.persist.modelCapture
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 落ちる位置の列挙（`SaveCrashEnumerationTest`。#1283）の復元の判定（[judgeRestore]）が、本物の [Machine.restore] とずれていないこと。
 *
 * 設計レビューで再現した場面（G061 の 5 つと、G070 の入れ直し）を本物のマシン（prompt）で流し、選んだ世代・戻せたか・冷えた起動の理由を
 * 比べる。`/tmp/mark` の中身で時間線を見分ける。異常終了は、置き場を閉じずに捨て、同じ根で開き直すことでまねる。
 * 壊れた世代・版の違い・I/O の失敗で、前へ進むか・消すか（V09・V10、X11〜X13）も、ここで本物の [Machine.restore] で確かめる
 */
class SaveCrashScenesRestoreTest {
    @TempDir
    lateinit var dir: Path

    /** スケジューラと保存の置き場で共有する、モジュールの置き場（#1285） */
    private val modules = MemoryModuleStore()

    private val owner = MachineOwner("minecraft:overworld", 0, 64, 0)

    private class Loaded(val m: Machine, val selected: Long?, val outcome: RestoreOutcome, val cause: ColdBootCause?, val mark: String?)

    private inner class World(val h: Harness) {
        /**
         * 開いた置き場ごとの、書き込みの列。進めるのは渡した置き場の列だけ: 後から開いた置き場の列には、走らせてはいけない仕事
         * （落ちて書けなかった予約）が残っていることがある
         */
        private val executors = HashMap<MachineSaveStore, ManualSaveExecutor>()

        val MachineSaveStore.manual: ManualSaveExecutor get() = executors.getValue(this)

        fun openStore(): MachineSaveStore {
            val executor = ManualSaveExecutor()
            return MachineSaveStore(dir, MachineIdIndex(), "test", executor, modules = modules).also { executors[it] = executor }
        }

        /** 新しく起動した台（入力を待つ prompt） */
        fun boot(mark: String): Machine {
            h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "root") BootVolume(TestMemoryFileSystem(), readOnly = false) else null }
            val m = h.machine(fuelPerTick = 10_000_000)
            val bytes = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/prompt-wasi.wasm")).use { it.readBytes() }
            m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "disk:root")
            m.vfs.createDirectory(VfsPath.parse("/bin"))
            m.vfs.createDirectory(VfsPath.parse("/tmp"))
            assertEquals(null, m.mountTmp())
            put(m, "/bin/prompt", bytes)
            val (input, output) = m.lock.withLockValue {
                ByteStream(4096).also { m.kernel.objects.add(it) }.id to ByteStream(64 * 1024).also { m.kernel.objects.add(it) }.id
            }
            val stdio = StdioSpec(StdioSource.Object(input, HandleRights.READ), StdioSource.Object(output, HandleRights.WRITE), StdioSource.Closed)
            val pid = m.exec("/bin/prompt", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("prompt"), stdio = stdio))
            m.lock.withLockValue { m.kernel.initPid = pid }
            eventually(60_000, "入力を待たない") {
                h.scheduler.tick()
                m.stateOf(pid) == ProcessState.WAITING_EVENT && m.isAtWaitPoint
            }
            mark(m, mark)
            return m
        }

        private fun put(m: Machine, path: String, bytes: ByteArray) {
            val f = m.vfs.open(VfsPath.parse(path), OpenOptions(read = true, write = true, create = true, truncate = true))
            m.vfs.write(f, bytes, 0, bytes.size)
            m.vfs.close(f)
        }

        fun mark(m: Machine, text: String) = put(m, "/tmp/mark", text.toByteArray())

        private fun markOf(m: Machine): String {
            val f = m.vfs.open(VfsPath.parse("/tmp/mark"), OpenOptions(read = true, write = false))
            val buf = ByteArray(64)
            val n = m.vfs.read(f, buf, 0, buf.size)
            m.vfs.close(f)
            return String(buf, 0, n)
        }

        fun capture(m: Machine, base: DeltaBase? = null): MachineSnapshotSource {
            var source: MachineSnapshotSource? = null
            eventually(10_000, "写しが取れない") {
                source = m.captureSnapshot(CapturePolicy.SKIP_IF_TRANSIENT, base, FullSaveRule(1.0))
                source != null
            }
            return source!!
        }

        /** [nbt] の世代から新しいマシンに戻し、終わりの知らせを待つ */
        fun restore(store: MachineSaveStore, nbt: MachineIdentity): Pair<Machine, Pair<RestoreOutcome, ColdBootCause?>> {
            val outcomes = CopyOnWriteArrayList<Pair<RestoreOutcome, ColdBootCause?>>()
            val m = h.machine(fuelPerTick = 10_000_000)
            val listener = RestoreListener { _, outcome, cause -> outcomes += outcome to cause }
            assertTrue(m.restore(RestoreRequest(RestoreSource(store, nbt.id, nbt.generation), BootConfig.builder().addBootDisk("none").build(), listener)))
            eventually(60_000, "知らせが来ない") {
                // 大きい世代を消す仕事を、復元が待つ（#1284）
                store.manual.runAll()
                h.scheduler.tick()
                outcomes.isNotEmpty()
            }
            return m to outcomes.single()
        }

        /** [nbt] を読み込んで戻し、[judgeRestore] の答えと同じになることを確かめる */
        fun load(store: MachineSaveStore, nbt: MachineIdentity): Loaded {
            assertEquals(nbt, store.claim(nbt.id.toString(), nbt.generation, nbt.epoch, owner).identity)
            val judged = judgeRestore(store, h.moduleStore, nbt.id, nbt.generation)
            val verdict = judged.verdict
            val (m, finished) = restore(store, nbt)
            val (outcome, cause) = finished
            assertEquals(verdict.cause, cause, "列挙の判定（世代 ${judged.selected}、${verdict.detail}）と本物の復元が違う")
            assertEquals(verdict.cause == null, outcome == RestoreOutcome.RESTORED)
            return Loaded(m, judged.selected, outcome, cause, if (outcome == RestoreOutcome.RESTORED) markOf(m) else null)
        }

        /**
         * 時間線 A: 世代 1（`T1`）を書き、チャンクの NBT は 1。その後 [later]（印 → 差分か）を順に書き、NBT が保存される前に落ちる。
         * 返すのはディスクに残った NBT
         */
        fun timelineA(vararg later: Pair<String, Boolean>): MachineIdentity {
            val store = openStore()
            val m = boot("T1")
            val nbt = store.write(store.assignNewId(owner)!!, owner, capture(m)).identity
            var identity = nbt
            for ((mark, delta) in later) {
                mark(m, mark)
                val result = store.write(identity, owner, capture(m, if (delta) store.deltaBaseFor(identity, owner)!! else null))
                assertEquals(delta, result.delta)
                identity = result.identity
            }
            m.close()
            return nbt
        }
    }

    private fun world(block: World.() -> Unit) = timeout(Duration.ofSeconds(240)) {
        Harness(execRuntime = EndiveRuntime(), moduleStore = modules).use { h -> World(h).block() }
    }

    /** NBT から戻した時間線 B が、次の世代を予約して NBT に載せ、書く前に落ちる。返すのはその NBT */
    private fun World.reserveOnly(nbt: MachineIdentity): MachineIdentity {
        val store = openStore()
        val b = load(store, nbt)
        assertEquals("T1", b.mark)
        mark(b.m, "B2")
        val pending = store.submit(nbt, owner, capture(b.m), null)
        assertEquals(2, pending.identity.generation, "動き出す前に 2 を消したので、2 を振る")
        b.m.close()
        return pending.identity
    }

    @Test
    fun `列挙の取り出しの規則は、再起動を求めた本物の台の取り出しと同じ`() = world {
        val nbt = timelineA()
        val m = load(openStore(), nbt).m
        eventually(60_000, "保存できる状態にならない") {
            h.scheduler.tick()
            m.saveReadiness() == SaveReadiness.READY
        }
        for (rebooting in listOf(false, true)) {
            // tick を回さないので、再起動の通知は配られず、待っているまま
            if (rebooting) assertTrue(m.reboot())
            for (policy in CapturePolicy.entries) {
                val expected = modelCapture(policy, rebooting)
                val attempt = m.captureSnapshotAttempt(policy)
                if (expected == null) {
                    assertSame(CaptureAttempt.Transient, attempt, "$policy（再起動待ち $rebooting）")
                } else {
                    val source = requireNotNull(attempt.valueOrNull) { "$policy（再起動待ち $rebooting）で写せない: $attempt" }
                    assertEquals(expected, source.build(nbt.id, 9, "test").coldBootReason, "$policy（再起動待ち $rebooting）")
                }
            }
        }
        m.close()
    }

    @Test
    fun `予約だけNBTに載せて落ちても、捨てた時間線の世代でなく直下の世代に戻す`() = world {
        val second = load(openStore(), reserveOnly(timelineA("A2" to false)))
        assertEquals("T1", second.mark)
        second.m.close()
    }

    @Test
    fun `対照 残りがなければ、直下の世代に戻す`() = world {
        val second = load(openStore(), reserveOnly(timelineA()))
        assertEquals("T1", second.mark)
        assertEquals(1, second.selected)
        second.m.close()
    }

    @Test
    fun `書き込みの失敗の後の、同じサーバーの読み込み直しでも、捨てた世代に戻さない`() = world {
        val nbt = timelineA("A2" to false)
        val store = openStore()
        val first = load(store, nbt)
        mark(first.m, "B2")
        val pending = store.submit(nbt, owner, capture(first.m), null)
        first.m.close()
        store.changeHook = StoreChangeHook { change, path ->
            if (change == StoreChange.RENAME && path == store.generationFile(nbt.id, 2)) throw IOException("No space left on device")
        }
        store.manual.runAll()
        assertFalse(store.pollCompleted().single().succeeded)
        store.index.removeIfOwner(nbt.id, owner)
        val second = load(store, pending.identity)
        assertEquals("T1", second.mark)
        second.m.close()
    }

    /** 時間線 B が 2 を書き、3 は予約して NBT に載せただけで落ちる。返すのは 3 の NBT */
    private fun World.writeThenReserve(nbt: MachineIdentity): MachineIdentity {
        val store = openStore()
        val b = load(store, nbt)
        mark(b.m, "B2")
        val two = store.submit(nbt, owner, capture(b.m), null).identity
        store.manual.runAll()
        assertTrue(store.pollCompleted().single().succeeded)
        val three = store.submit(two, owner, capture(b.m), null).identity
        assertEquals(3, three.generation)
        b.m.close()
        return three
    }

    @Test
    fun `捨てた時間線が差分の世代を残していても、書けた世代に戻す`() = world {
        val second = load(openStore(), writeThenReserve(timelineA("A2" to false, "A3" to true)))
        assertEquals("B2", second.mark)
        second.m.close()
    }

    @Test
    fun `捨てた時間線が全体の世代を残していても、書けた世代に戻す`() = world {
        val second = load(openStore(), writeThenReserve(timelineA("A2" to false, "A3" to false)))
        assertEquals("B2", second.mark)
        second.m.close()
    }

    @Test
    fun `入れ直して前の世代を消した後に落ちると、入れ直す前の走りに戻らず冷えた起動になる`() = world {
        val nbt = timelineA()
        val store = openStore()
        assertEquals(nbt, store.claim(nbt.id.toString(), nbt.generation, nbt.epoch, owner).identity)
        assertTrue(store.beginNewRun(nbt, owner))
        val b = boot("B2")
        store.submit(nbt, owner, capture(b), null)
        store.manual.runAll()
        b.close()
        // 世代 2 は書けたが、チャンクの NBT は 1 のまま落ちた
        val second = load(openStore(), nbt)
        assertEquals(RestoreOutcome.COLD_BOOT to ColdBootCause.NO_GENERATION, second.outcome to second.cause)
        assertFalse(second.m.coldBootDiscardsSaves, "消すものはない")
        second.m.close()
    }

    @Test
    fun `入れ直した直後、前の世代を消す仕事の前に落ちると、入れ直す前の走りに戻る（許す窓）`() = world {
        val nbt = timelineA()
        val store = openStore()
        assertEquals(nbt, store.claim(nbt.id.toString(), nbt.generation, nbt.epoch, owner).identity)
        assertTrue(store.beginNewRun(nbt, owner))
        val second = load(openStore(), nbt)
        assertEquals("T1", second.mark)
        second.m.close()
    }

    // ---- 壊れた世代・読めない世代（V09・V10、X11〜X13） ----

    @Test
    fun `大きい世代のない普通の復元では、書き込みの列に仕事を入れない`() = world {
        val nbt = timelineA("A2" to false).copy(generation = 2)
        val store = openStore()
        val second = load(store, nbt)
        assertEquals("A2", second.mark)
        assertEquals(0, store.finishedCount + store.pendingCount, "復元のための仕事")
        assertEquals(listOf(1L, 2L), store.generationsOnDisk(nbt.id))
        second.m.close()
    }

    /** 世代 [generation] のファイルを [change] で書き換える */
    private fun MachineSaveStore.corrupt(id: UUID, generation: Long, change: (ByteArray) -> ByteArray) {
        val file = generationFile(id, generation)
        Files.write(file, change(Files.readAllBytes(file)))
    }

    @Test
    fun `壊れた世代は飛ばし、読めて基準もそろう最大の世代に戻して、壊れたものを消す`() = world {
        // 3 は 2 を基準にした差分。2 が途中で切れると、3 も基準が合わない
        val nbt = timelineA("A2" to false, "A3" to true).copy(generation = 3)
        val store = openStore()
        store.corrupt(nbt.id, 2) { it.copyOf(it.size / 2) }
        val second = load(store, nbt)
        assertEquals("T1", second.mark)
        assertEquals(1, second.selected)
        assertEquals(listOf(1L), store.generationsOnDisk(nbt.id), "選んだ世代より大きいものは、壊れたものも消す")
        second.m.close()
    }

    @Test
    fun `差分の基準がなければ、前の世代に戻す`() = world {
        val nbt = timelineA("A2" to false, "A3" to true).copy(generation = 3)
        val store = openStore()
        Files.delete(store.generationFile(nbt.id, 2))
        val second = load(store, nbt)
        assertEquals("T1", second.mark)
        second.m.close()
    }

    @Test
    fun `どの世代も壊れていれば、冷えた起動の前に全部捨てる`() = world {
        val nbt = timelineA("A2" to false).copy(generation = 2)
        val store = openStore()
        for (generation in 1L..2L) store.corrupt(nbt.id, generation) { it.copyOf(it.size / 2) }
        val second = load(store, nbt)
        assertEquals(ColdBootCause.UNREADABLE, second.cause)
        assertTrue(second.m.coldBootDiscardsSaves)
        second.m.close()
    }

    /** 世代ファイルの先頭の節（`KERNEL`）の版を [version] にする。外枠は magic・版（u16）・MOD の版（writeUTF）・UUID・世代、節は種類（u16）・版（u16）から始まる */
    private fun ByteArray.withKernelVersion(version: Int): ByteArray = also {
        val buf = ByteBuffer.wrap(it)
        val section = 8 + buf.getShort(6) + 16 + 8
        check(buf.getShort(section).toInt() == SnapshotSection.KERNEL && buf.getShort(section + 2).toInt() == SnapshotSection.KERNEL_VERSION) { "KERNEL 節が先頭にない" }
        buf.putShort(section + 2, version.toShort())
    }

    @Test
    fun `壊れているとは言えない世代では、前へ進まず、1つも消さない`() = world {
        // KILLED 節はファイルの末尾にあり、殺した pid がなければ 種類 2・版 2・長さ 4・個数 4・理由 1 の 13 バイト
        val cases: List<Pair<String, MachineSaveStore.(UUID) -> Unit>> = listOf(
            "形式の版を知らない" to { id -> corrupt(id, 2) { b -> b.also { it[5]++ } } },
            "KILLED 節の版を知らない" to { id -> corrupt(id, 2) { b -> b.also { it[b.size - 10]++ } } },
            // 前のビルド（版 2）と、後のビルド（版 4）の保存（#1293、ADR 0088）
            "KERNEL 節の版が古い" to { id -> corrupt(id, 2) { it.withKernelVersion(SnapshotSection.KERNEL_VERSION - 1) } },
            "KERNEL 節の版が新しい" to { id -> corrupt(id, 2) { it.withKernelVersion(SnapshotSection.KERNEL_VERSION + 1) } },
            "KILLED 節の理由を知らない" to { id -> corrupt(id, 2) { b -> b.also { it[b.size - 1] = 9 } } },
            "ファイルを開けない" to { id ->
                Files.delete(generationFile(id, 2))
                Files.createDirectory(generationFile(id, 2))
            },
            // 1 つでも読めるか分からなければ、壊れたものが混ざっていても全部は捨てない
            "壊れた世代の前が開けない" to { id ->
                corrupt(id, 2) { it.copyOf(it.size / 2) }
                Files.delete(generationFile(id, 1))
                Files.createDirectory(generationFile(id, 1))
            },
        )
        for ((name, damage) in cases) {
            val nbt = timelineA("A2" to false).copy(generation = 2)
            val store = openStore()
            store.damage(nbt.id)
            val second = load(store, nbt)
            assertEquals(ColdBootCause.UNREADABLE, second.cause, name)
            assertFalse(second.m.coldBootDiscardsSaves, name)
            assertEquals(listOf(1L, 2L), store.generationsOnDisk(nbt.id), name)
            second.m.close()
        }
    }

    @Test
    fun `大きい世代を消せなければ、今の世代は残して冷えた起動にする`() = world {
        // 候補が壊れていても、読む前にやめるので、全部は捨てない（列挙の模型も同じ）
        for (brokenCandidate in listOf(false, true)) {
            val nbt = timelineA("A2" to false)
            val store = openStore()
            if (brokenCandidate) store.corrupt(nbt.id, 1) { it.copyOf(it.size / 2) }
            store.changeHook = StoreChangeHook { change, _ -> if (change == StoreChange.DELETE) throw IOException("Permission denied") }
            val (m, finished) = restore(store, nbt)
            assertEquals(RestoreOutcome.COLD_BOOT to ColdBootCause.RESTORE_FAILED, finished, "壊れた候補 $brokenCandidate")
            assertFalse(m.coldBootDiscardsSaves, "壊れた候補 $brokenCandidate")
            assertEquals(listOf(1L, 2L), store.generationsOnDisk(nbt.id), "壊れた候補 $brokenCandidate")
            m.close()
        }
    }

    // ---- 消す仕事を待つ間の取り消し ----

    /**
     * [nbt] の復元が、世代を消す仕事を列に入れて起動用のスレッドを返すまで待ってから止める。遅れて走る仕事は何も消さず、
     * CANCELLED が 1 回だけ届く
     */
    private fun World.stopWhileWaitingForDiscard(store: MachineSaveStore, nbt: MachineIdentity) {
        val before = store.generationsOnDisk(nbt.id)
        val outcomes = CopyOnWriteArrayList<Pair<RestoreOutcome, ColdBootCause?>>()
        val m = h.machine(fuelPerTick = 10_000_000)
        val listener = RestoreListener { _, outcome, cause -> outcomes += outcome to cause }
        assertTrue(m.restore(RestoreRequest(RestoreSource(store, nbt.id, nbt.generation), BootConfig.builder().addBootDisk("none").build(), listener)))
        val boot = h.scheduler.bootExecutor
        eventually(60_000, "消す仕事を待たない") {
            h.scheduler.tick()
            store.manual.size == 1 && boot.activeCount == 0 && boot.queue.isEmpty()
        }
        assertTrue(m.isRestoring)
        m.stop()
        store.manual.runAll()
        eventually(10_000, "知らせが来ない") {
            h.scheduler.tick()
            outcomes.isNotEmpty() && boot.activeCount == 0 && boot.queue.isEmpty()
        }
        repeat(5) { h.scheduler.tick() }
        assertEquals(listOf(RestoreOutcome.CANCELLED to null), outcomes.toList())
        assertEquals(before, store.generationsOnDisk(nbt.id), "取り消した後の仕事は何も消さない")
        assertEquals(MachineState.STOPPED, m.state)
        assertEquals(0, m.lock.withLockValue { m.kernel.processes.size })
        m.close()
    }

    @Test
    fun `大きい世代を消すのを待つ間に止めると、何も消さず、CANCELLEDが1回だけ届く`() = world {
        val nbt = timelineA("A2" to false)
        stopWhileWaitingForDiscard(openStore(), nbt)
    }

    @Test
    fun `飛ばした壊れた世代を消すのを待つ間に止めると、何も消さず、CANCELLEDが1回だけ届く`() = world {
        // NBT より大きい世代はないので、仕事は復号の後（前段の終わり）の 1 つだけ
        val nbt = timelineA("A2" to false).copy(generation = 2)
        val store = openStore()
        store.corrupt(nbt.id, 2) { it.copyOf(it.size / 2) }
        stopWhileWaitingForDiscard(store, nbt)
    }
}
