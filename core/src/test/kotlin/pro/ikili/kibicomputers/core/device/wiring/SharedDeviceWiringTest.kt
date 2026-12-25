package pro.ikili.kibicomputers.core.device.wiring

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.api.device.Device
import pro.ikili.kibicomputers.api.device.DeviceContext
import pro.ikili.kibicomputers.api.device.DeviceMethods
import pro.ikili.kibicomputers.api.device.DeviceValue
import pro.ikili.kibicomputers.core.device.CallResult
import pro.ikili.kibicomputers.core.device.DeviceAddress
import pro.ikili.kibicomputers.core.device.DeviceDispatcher
import pro.ikili.kibicomputers.core.kernel.Harness
import pro.ikili.kibicomputers.core.kernel.Machine
import java.time.Duration
import java.util.Random
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * 複数の台で共有するデバイス（[DeviceHolder.shareable]）と、つなげなかった数（[MachineWiring.inUseCount]・
 * [MachineWiring.overLimitCount]）の結線（#1295）
 */
class SharedDeviceWiringTest {
    private val limit = Duration.ofSeconds(30)

    private class Holder(
        val name: String,
        override val shareable: Boolean = false,
        override val exclusionKey: Any? = null,
        var address: String = DeviceAddress.random(),
        private val methods: DeviceMethods = DeviceMethods.empty(),
    ) : DeviceHolder<String> {
        val log = ArrayList<String>()

        /** 次に作るデバイスの `onAttached` で投げる */
        var attachThrows = false
        var createThrows = false
        var disconnectThrows = false

        /** 今つながっているデバイスの数（[onConnected] で増え、[onDisconnected] で減る） */
        var live = 0

        override val deviceAddress: String get() = address

        override fun reassignDeviceAddress() {
            address = DeviceAddress.random()
            log += "reassigned"
        }

        override fun createDevice(): Device {
            if (createThrows) throw IllegalStateException("create boom")
            val throwsOnAttach = attachThrows
            return object : Device {
                override val kind: String = "test:$name"
                override val methods: DeviceMethods = this@Holder.methods

                override fun onAttached(context: DeviceContext) {
                    if (throwsOnAttach) throw IllegalStateException("attach boom")
                }
            }
        }

        override fun onConnected(device: Device) {
            live++
        }

        override fun onDisconnected(device: Device, removed: Boolean) {
            live--
            log += if (removed) "removed" else "disconnected"
            if (disconnectThrows) throw IllegalStateException("disconnect boom")
        }
    }

    private class TestHost(private val neighbors: List<String>) : MachineWiring.Host<String> {
        var scheduled = 0
        var attachFailed = 0
        var detachFailed = 0

        override fun neighborKeys(): List<String> = neighbors

        override fun scheduleRewire() {
            scheduled++
        }

        override fun onAttachFailed(entry: DeviceRegistry.Entry<String>, address: String?, error: Throwable) {
            attachFailed++
        }

        override fun onDetachFailed(entry: DeviceRegistry.Entry<String>, address: String, error: Throwable) {
            detachFailed++
        }
    }

    /** 結線1つと、その口とマシン（コンピューター1台） */
    private class Computer(registry: DeviceRegistry<String>, val neighbors: List<String>, val machine: Machine) {
        val host = TestHost(neighbors)
        val wiring = MachineWiring(registry, host)

        fun attach() = wiring.attach(machine)

        fun kinds(): List<String> = machine.devices.list().map { it.kind }

        /** (使用中, 上限) */
        fun counts(): Pair<Int, Int> = wiring.inUseCount to wiring.overLimitCount
    }

    private fun Harness.computer(registry: DeviceRegistry<String>, vararg neighbors: String, maxDevices: Int = 8) =
        Computer(registry, neighbors.toList(), machine(maxDevices = maxDevices))

    /** 頼まれた結線のつなぎ直しを、知らせが来なくなるまで回す（接続層の `DeviceWiring.flush` の代わり） */
    private fun settle(units: List<Computer>) {
        repeat(50) {
            val due = units.filter { it.host.scheduled > 0 }
            if (due.isEmpty()) return
            for (u in due) {
                u.host.scheduled = 0
                u.wiring.rewire()
            }
        }
        throw AssertionError("つなぎ直しの知らせが止まらない")
    }

    @Test
    fun `共有のデバイスは2台が同時につなぎ、同時に呼べる`() = timeout(limit) {
        Harness().use { h ->
            val total = AtomicLong()
            // 2つの呼び出しが同時に処理の中にいなければ、待ちが時間切れになって呼び出しが失敗する
            val bothInside = CyclicBarrier(2)
            val methods = DeviceMethods.builder()
                .direct("add") { _, args ->
                    bothInside.await(10, TimeUnit.SECONDS)
                    arrayOf(DeviceValue.of(total.addAndGet(args.getLong(0))))
                }
                .build()
            val registry = DeviceRegistry<String>()
            val store = Holder("store", shareable = true, methods = methods)
            val entry = registry.register("s", store)
            val a = h.computer(registry, "s")
            val b = h.computer(registry, "s")
            a.attach()
            b.attach()
            assertEquals(listOf("test:store"), a.kinds())
            assertEquals(listOf("test:store"), b.kinds())
            assertEquals(2, entry.users.size)
            assertNull(entry.owner, "共有のデバイスに持ち主はいない")
            assertEquals(2, store.live)
            assertTrue(a.wiring.deviceOf(store) !== b.wiring.deviceOf(store), "デバイスはつなぐたびに作る")
            assertEquals(0 to 0, a.counts())
            assertEquals(0 to 0, b.counts())
            val results = ConcurrentLinkedQueue<CallResult>()
            val threads = listOf(a, b).map { u ->
                thread {
                    val started = u.machine.devices.dispatcher.start(0, store.address, "add", listOf(DeviceValue.of(1L)))
                    results += DeviceDispatcher.resultOf(started.future)
                }
            }
            threads.forEach { it.join() }
            assertEquals(
                setOf<CallResult>(CallResult.Values(listOf(DeviceValue.of(1L))), CallResult.Values(listOf(DeviceValue.of(2L)))),
                results.toSet(),
            )
            a.wiring.disconnect()
            assertEquals(listOf("test:store"), b.kinds(), "片方が手放しても、もう片方はつないだまま")
            assertEquals(1, entry.users.size)
            assertEquals(0, b.host.scheduled, "共有のデバイスを手放しても、ほかの台はふさがっていないので知らせない")
            b.wiring.disconnect()
            assertEquals(0, entry.users.size)
            assertEquals(0, store.live)
            assertEquals(0, registry.watchedKeys)
        }
    }

    @Test
    fun `排他のデバイスは後の台で使用中に数え、先の台を止めると数が消える`() = timeout(limit) {
        Harness().use { h ->
            val registry = DeviceRegistry<String>()
            registry.register("screen", Holder("screen"))
            registry.register("sensor", Holder("sensor", shareable = true))
            val a = h.computer(registry, "screen", "sensor")
            val b = h.computer(registry, "screen", "sensor")
            val units = listOf(a, b)
            a.attach()
            b.attach()
            assertEquals(0 to 0, a.counts())
            assertEquals(1 to 0, b.counts())
            assertEquals(listOf("test:sensor"), b.kinds(), "共有のものは後の台もつなぐ")
            a.wiring.disconnect()
            assertEquals(0 to 0, a.counts(), "止めた台の数は消える")
            settle(units)
            assertEquals(0 to 0, b.counts())
            assertEquals(listOf("test:sensor", "test:screen"), b.kinds())
            b.wiring.disconnect()
        }
    }

    @Test
    fun `上限で断った数を数え、断ったものが外れたり自分の枠が空いたら数え直す`() = timeout(limit) {
        Harness().use { h ->
            val registry = DeviceRegistry<String>()
            val ea = registry.register("a", Holder("a", shareable = true))
            registry.register("b", Holder("b"))
            val ec = registry.register("c", Holder("c", shareable = true))
            val u = h.computer(registry, "a", "b", "c", maxDevices = 1)
            u.attach()
            assertEquals(0 to 2, u.counts())
            // 断ったものが外れた（つないでいないので、見張りの知らせだけで数え直す）
            registry.unregister(ec)
            assertEquals(1, u.host.scheduled)
            settle(listOf(u))
            assertEquals(0 to 1, u.counts())
            registry.unregister(ea)
            settle(listOf(u))
            assertEquals(listOf("test:b"), u.kinds())
            assertEquals(0 to 0, u.counts())
            u.wiring.disconnect()
        }
    }

    @Test
    fun `使用中で数えていたデバイスが外れたら、待っている台は数え直す`() = timeout(limit) {
        Harness().use { h ->
            val registry = DeviceRegistry<String>()
            val entry = registry.register("s", Holder("screen"))
            val a = h.computer(registry, "s")
            val b = h.computer(registry, "s")
            a.attach()
            b.attach()
            assertEquals(1 to 0, b.counts())
            registry.unregister(entry)
            settle(listOf(a, b))
            assertEquals(0 to 0, b.counts())
            a.wiring.disconnect()
            b.wiring.disconnect()
        }
    }

    @Test
    fun `同じ実体を2つの位置で出すものは1つに数え、自分がつないでいる実体は数えない`() = timeout(limit) {
        Harness().use { h ->
            val registry = DeviceRegistry<String>()
            val instance = Any()
            registry.register("p1", Holder("p1", exclusionKey = instance))
            registry.register("p2", Holder("p2", exclusionKey = instance))
            val a = h.computer(registry, "p1", "p2")
            val b = h.computer(registry, "p1", "p2")
            a.attach()
            b.attach()
            assertEquals(0 to 0, a.counts())
            assertEquals(1 to 0, b.counts())
            a.wiring.disconnect()
            b.wiring.disconnect()
            // 空いていても満杯なら、上限に1つと数える
            registry.register("own", Holder("own"))
            val full = h.computer(registry, "own", "p1", "p2", maxDevices = 1)
            full.attach()
            assertEquals(0 to 1, full.counts())
            full.wiring.disconnect()
            assertEquals(0 to 0, full.counts())
        }
    }

    @Test
    fun `アンロードは全員を外し、電源断と例外はその台だけを外し、外し忘れがない`() = timeout(limit) {
        Harness().use { h ->
            val registry = DeviceRegistry<String>()
            val store = Holder("store", shareable = true)
            val entry = registry.register("s", store)
            val units = List(3) { h.computer(registry, "s") }
            units.forEach { it.attach() }
            assertEquals(3, entry.users.size)

            // 電源断: その台だけ
            units[0].wiring.disconnect()
            assertEquals(2, entry.users.size)
            assertEquals(2, store.live)

            // アンロード: 全員。持ち主の onDisconnected が投げても、残りの台も外れる
            store.disconnectThrows = true
            registry.unregister(entry)
            assertEquals(0, entry.users.size)
            assertEquals(0, store.live)
            assertEquals(listOf(0, 0, 0), units.map { it.machine.devices.size })
            assertEquals(listOf(0, 1, 1), units.map { it.host.detachFailed })
            assertEquals(listOf("disconnected", "removed", "removed"), store.log)
            store.disconnectThrows = false

            // 読み込み直すと、動いている台だけがつなぎ直す
            val fresh = registry.register("s", store)
            settle(units)
            assertEquals(2, fresh.users.size)
            units.forEach { it.wiring.disconnect() }
            assertEquals(0, fresh.users.size)
            assertEquals(0, store.live)

            // 例外: デバイスを作るときや onAttached で投げた台は持たない。先につないだ台はつないだまま
            units[0].attach()
            store.createThrows = true
            units[1].attach()
            store.createThrows = false
            store.attachThrows = true
            units[2].attach()
            assertEquals(1, fresh.users.size)
            assertEquals(listOf(1, 0, 0), units.map { it.machine.devices.size })
            assertEquals(listOf(0, 1, 1), units.map { it.host.attachFailed })
            assertEquals(1, store.live)
            assertEquals(0 to 0, units[1].counts(), "投げてつなげなかったものは数えない")
            units.forEach { it.wiring.disconnect() }
            assertEquals(0, fresh.users.size)
            assertEquals(0, store.live)
            assertEquals(0, registry.watchedKeys)
        }
    }

    @Test
    fun `共有の持ち主は排他の単位を持てない`() {
        val registry = DeviceRegistry<String>()
        val previous = registry.register("s", Holder("old"))
        assertThrows<IllegalStateException> { registry.register("s", Holder("bad", shareable = true, exclusionKey = Any())) }
        assertSame(previous, registry["s"], "断ったときは、前の登録を外さない")
        assertEquals(0, registry.groupCount)
    }

    @Test
    fun `共有のデバイスのaddressを振り直したら、先につないでいた台も新しいaddressでつなぎ直す`() = timeout(limit) {
        Harness().use { h ->
            val registry = DeviceRegistry<String>()
            val duplicated = DeviceAddress.random()
            registry.register("original", Holder("original", address = duplicated))
            val copy = Holder("copy", shareable = true, address = duplicated)
            val entry = registry.register("copy", copy)
            val a = h.computer(registry, "copy")
            val b = h.computer(registry, "original", "copy")
            a.attach()
            b.attach()
            assertEquals(listOf("reassigned", "disconnected"), copy.log)
            settle(listOf(a, b))
            assertEquals(listOf(copy.address), a.machine.devices.list().map { it.address })
            assertEquals(listOf(duplicated, copy.address), b.machine.devices.list().map { it.address })
            assertEquals(2, entry.users.size)
            assertEquals(2, copy.live)
            a.wiring.disconnect()
            b.wiring.disconnect()
        }
    }

    @Test
    fun `つなぐ順と上限に残るものは、登録の順でなく位置の順で決まる`() = timeout(limit) {
        Harness().use { h ->
            val keys = listOf("down", "up", "north", "south")
            val random = Random(1295)
            repeat(12) {
                val registry = DeviceRegistry<String>()
                val order = keys.toMutableList().apply { java.util.Collections.shuffle(this, random) }
                for (key in order) registry.register(key, Holder(key, shareable = key == "north"))
                val u = h.computer(registry, *keys.toTypedArray(), maxDevices = 3)
                u.attach()
                assertEquals(listOf("test:down", "test:up", "test:north"), u.kinds(), "登録の順: $order")
                assertEquals(0 to 1, u.counts())
                u.wiring.disconnect()
            }
        }
    }

    @Test
    fun `満杯の台に前の順の位置が後から載っても外さず、入れ直すと位置の順で選ぶ`() = timeout(limit) {
        Harness().use { h ->
            val registry = DeviceRegistry<String>()
            registry.register("up", Holder("up"))
            val u = h.computer(registry, "down", "up", maxDevices = 1)
            u.attach()
            assertEquals(listOf("test:up"), u.kinds())
            // 前の順の位置に、後から載る（置いた・チャンクを後で読み込んだ）
            val down = Holder("down")
            registry.register("down", down)
            assertEquals(1, u.host.scheduled)
            settle(listOf(u))
            assertEquals(listOf("test:up"), u.kinds())
            assertEquals(0 to 1, u.counts())
            assertEquals(0, down.live)
            // 電源の入れ直しでは、全部が載っているので位置の順になる
            u.wiring.disconnect()
            u.attach()
            assertEquals(listOf("test:down"), u.kinds())
            assertEquals(0 to 1, u.counts())
            u.wiring.disconnect()
        }
    }

    /**
     * 登録・取り外し・電源の入り切りを乱数で組み合わせ、知らせが止まるたびに、持ち主の表とマシンの表と数が食い違わないかを確かめる。
     * 中継と例外は、ここでは混ぜない
     */
    @Test
    fun `操作をどう組み合わせても、外し忘れがなく、数が登録表と合う`() = timeout(Duration.ofMinutes(2)) {
        Harness().use { h ->
            var sharedByMany = 0
            var removedFromMany = 0
            var sawInUse = 0
            var sawOverLimit = 0
            val machines = listOf(h.machine(maxDevices = 8), h.machine(maxDevices = 8), h.machine(maxDevices = 2))
            val keys = listOf("s1", "s2", "x", "g1", "g2")
            repeat(20) { seed ->
                val random = Random(seed.toLong())
                val registry = DeviceRegistry<String>()
                val instance = Any()
                val made = ArrayList<Holder>()
                fun make(key: String) = Holder(
                    key,
                    shareable = key.startsWith("s"),
                    exclusionKey = if (key.startsWith("g")) instance else null,
                ).also { made += it }
                val units = machines.map { m ->
                    Computer(registry, keys.toMutableList().apply { java.util.Collections.shuffle(this, random) }, m)
                }
                repeat(200) { step ->
                    val key = keys[random.nextInt(keys.size)]
                    val u = units[random.nextInt(units.size)]
                    when (random.nextInt(4)) {
                        0 -> registry.register(key, make(key))
                        1 -> registry[key]?.let {
                            if (it.users.size >= 2) removedFromMany++
                            registry.unregister(it)
                        }
                        2 -> u.attach()
                        else -> u.wiring.disconnect()
                    }
                    settle(units)
                    check(registry, units, keys, "seed=$seed step=$step")
                    if (keys.any { (registry[it]?.users?.size ?: 0) >= 2 }) sharedByMany++
                    if (units.any { it.wiring.inUseCount > 0 }) sawInUse++
                    if (units.any { it.wiring.overLimitCount > 0 }) sawOverLimit++
                }
                units.forEach { it.wiring.disconnect() }
                assertEquals(0, registry.watchedKeys)
                for (key in keys) assertEquals(0, registry[key]?.users?.size ?: 0, "seed=$seed $key")
                for (holder in made) assertEquals(0, holder.live, "seed=$seed ${holder.name}")
                for (m in machines) assertEquals(0, m.devices.size, "seed=$seed")
            }
            // 一度も起きない組み合わせばかりにならないことの下限
            assertTrue(sharedByMany > 100, "sharedByMany=$sharedByMany")
            assertTrue(removedFromMany > 20, "removedFromMany=$removedFromMany")
            assertTrue(sawInUse > 100, "sawInUse=$sawInUse")
            assertTrue(sawOverLimit > 100, "sawOverLimit=$sawOverLimit")
        }
    }

    private fun check(registry: DeviceRegistry<String>, units: List<Computer>, keys: List<String>, at: String) {
        val entries = keys.mapNotNull { registry[it] }
        for (e in entries) {
            if (!e.shareable) assertTrue(e.users.size <= 1, "$at: 排他のデバイスを2台が持つ $e")
        }
        assertTrue(entries.filter { it.holder.exclusionKey != null }.sumOf { it.users.size } <= 1, "$at: 同じ実体を2つの位置でつなぐ")
        for (u in units) {
            val mine = entries.filter { u.wiring in it.users }
            assertEquals(mine.size, u.wiring.size, "$at: 登録の使い手と結線の表が違う")
            assertEquals(u.wiring.size, u.machine.devices.size, "$at: 結線とマシンの表が違う")
            if (u.wiring.machine == null) {
                assertEquals(0 to 0, u.counts(), at)
                assertEquals(0, u.wiring.size, at)
                continue
            }
            fun unitOf(e: DeviceRegistry.Entry<String>): Any = e.holder.exclusionKey ?: e
            val held = mine.map(::unitOf).toSet()
            val blocked = u.neighbors.mapNotNull { registry[it] }.filter { unitOf(it) !in held }.distinctBy(::unitOf)
            assertEquals(blocked.size, u.wiring.inUseCount + u.wiring.overLimitCount, "$at: つなげなかった数")
            if (u.machine.devices.size < u.machine.devices.limit) {
                assertEquals(0, u.wiring.overLimitCount, "$at: 満杯でないのに上限で断ったまま")
                for (e in blocked) {
                    val taken = entries.any { unitOf(it) == unitOf(e) && it.owner != null }
                    assertTrue(taken, "$at: 空いているのにつないでいない $e")
                }
            }
        }
    }
}
