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
import pro.ikili.kibicomputers.core.persist.SaveReadiness
import pro.ikili.kibicomputers.core.persist.StoreChange
import pro.ikili.kibicomputers.core.persist.StoreChangeHook
import pro.ikili.kibicomputers.core.persist.judgeRestore
import pro.ikili.kibicomputers.core.persist.modelCapture
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 落ちる位置の列挙（`SaveCrashEnumerationTest`。#1283）の復元の判定（[judgeRestore]）が、本物の [Machine.restore] とずれていないこと。
 *
 * 設計レビューで再現した場面（G061 の 5 つと、G070 の入れ直し）を本物のマシン（prompt）で流し、選んだ世代・戻せたか・冷えた起動の理由を
 * 比べる。`/tmp/mark` の中身で時間線を見分ける。異常終了は、置き場を閉じずに捨て、同じ根で開き直すことでまねる。
 * 期待値は今のコードの動き（直すのは #1284。直したら、列挙の既知の差と一緒に直す）
 */
class SaveCrashScenesRestoreTest {
    @TempDir
    lateinit var dir: Path

    private val owner = MachineOwner("minecraft:overworld", 0, 64, 0)

    private class Loaded(val m: Machine, val selected: Long?, val outcome: RestoreOutcome, val cause: ColdBootCause?, val mark: String?)

    private inner class World(val h: Harness) {
        fun openStore(manual: ManualSaveExecutor = ManualSaveExecutor()) = MachineSaveStore(dir, MachineIdIndex(), "test", manual)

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

        /** [nbt] を読み込んで戻し、[judgeRestore] の答えと同じになることを確かめる */
        fun load(store: MachineSaveStore, nbt: MachineIdentity): Loaded {
            assertEquals(nbt, store.claim(nbt.id.toString(), nbt.generation, nbt.epoch, owner).identity)
            val (selected, verdict) = judgeRestore(store, h.moduleStore, nbt.id, nbt.generation)
            val outcomes = CopyOnWriteArrayList<Pair<RestoreOutcome, ColdBootCause?>>()
            val m = h.machine(fuelPerTick = 10_000_000)
            val listener = RestoreListener { _, outcome, cause -> outcomes += outcome to cause }
            assertTrue(m.restore(RestoreRequest(RestoreSource(store, nbt.id, nbt.generation), BootConfig.builder().addBootDisk("none").build(), listener)))
            eventually(60_000, "知らせが来ない") {
                h.scheduler.tick()
                outcomes.isNotEmpty()
            }
            val (outcome, cause) = outcomes.single()
            assertEquals(verdict.cause, cause, "列挙の判定（世代 $selected、${verdict.detail}）と本物の復元が違う")
            assertEquals(verdict.cause == null, outcome == RestoreOutcome.RESTORED)
            return Loaded(m, selected, outcome, cause, if (outcome == RestoreOutcome.RESTORED) markOf(m) else null)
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
        Harness(execRuntime = EndiveRuntime(), moduleStore = MemoryModuleStore()).use { h -> World(h).block() }
    }

    /** NBT から戻した時間線 B が、次の世代を予約して NBT に載せ、書く前に落ちる。返すのはその NBT */
    private fun World.reserveOnly(nbt: MachineIdentity): MachineIdentity {
        val store = openStore()
        val b = load(store, nbt)
        assertEquals("T1", b.mark)
        mark(b.m, "B2")
        val pending = store.submit(nbt, owner, capture(b.m), null)
        assertEquals(2, pending.identity.generation, "ディスクに 2 があっても 2 を振る")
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
    fun `予約だけNBTに載せて落ちると、捨てた時間線の世代を戻す`() = world {
        val second = load(openStore(), reserveOnly(timelineA("A2" to false)))
        assertEquals("A2", second.mark)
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
    fun `書き込みの失敗だけでも、同じサーバーの読み込み直しで捨てた世代を戻す`() = world {
        val nbt = timelineA("A2" to false)
        val manual = ManualSaveExecutor()
        val store = openStore(manual)
        val first = load(store, nbt)
        mark(first.m, "B2")
        val pending = store.submit(nbt, owner, capture(first.m), null)
        first.m.close()
        store.changeHook = StoreChangeHook { change, path ->
            if (change == StoreChange.RENAME && path == store.generationFile(nbt.id, 2)) throw IOException("No space left on device")
        }
        manual.runAll()
        assertFalse(store.pollCompleted().single().succeeded)
        store.index.removeIfOwner(nbt.id, owner)
        val second = load(store, pending.identity)
        assertEquals("A2", second.mark)
        second.m.close()
    }

    /** 時間線 B が 2 を書き、3 は予約して NBT に載せただけで落ちる。返すのは（2 の NBT、3 の NBT） */
    private fun World.writeThenReserve(nbt: MachineIdentity): Pair<MachineIdentity, MachineIdentity> {
        val manual = ManualSaveExecutor()
        val store = openStore(manual)
        val b = load(store, nbt)
        mark(b.m, "B2")
        val two = store.submit(nbt, owner, capture(b.m), null).identity
        manual.runAll()
        assertTrue(store.pollCompleted().single().succeeded)
        val three = store.submit(two, owner, capture(b.m), null).identity
        assertEquals(3, three.generation)
        b.m.close()
        return two to three
    }

    @Test
    fun `書けた世代があるのに、捨てた差分の基準が合わずに冷えた起動になる`() = world {
        val (two, three) = writeThenReserve(timelineA("A2" to false, "A3" to true))
        val second = load(openStore(), three)
        assertEquals(RestoreOutcome.COLD_BOOT to ColdBootCause.UNREADABLE, second.outcome to second.cause)
        second.m.close()
        // 使えたはずの世代: 2 を指せば B の状態に戻る
        val possible = load(openStore(), two)
        assertEquals("B2", possible.mark)
        possible.m.close()
    }

    @Test
    fun `書けた世代より、捨てた時間線の全体の世代を選ぶ`() = world {
        val (_, three) = writeThenReserve(timelineA("A2" to false, "A3" to false))
        val second = load(openStore(), three)
        assertEquals("A3", second.mark)
        second.m.close()
    }

    @Test
    fun `入れ直した後に落ちると、入れ直す前の走りに戻る`() = world {
        val nbt = timelineA()
        val manual = ManualSaveExecutor()
        val store = openStore(manual)
        assertEquals(nbt, store.claim(nbt.id.toString(), nbt.generation, nbt.epoch, owner).identity)
        val b = boot("B2")
        store.submit(nbt, owner, capture(b), null)
        manual.runAll()
        b.close()
        // 世代 2 は書けたが、チャンクの NBT は 1 のまま落ちた
        val second = load(openStore(), nbt)
        assertEquals("T1", second.mark)
        second.m.close()
    }
}
