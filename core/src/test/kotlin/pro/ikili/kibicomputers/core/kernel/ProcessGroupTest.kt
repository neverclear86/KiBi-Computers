package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import pro.ikili.kibicomputers.core.kernel.fd.FdIo
import pro.ikili.kibicomputers.core.kernel.fd.FdReadiness
import pro.ikili.kibicomputers.core.kernel.fd.FdTable
import pro.ikili.kibicomputers.core.kernel.fd.IoResult
import pro.ikili.kibicomputers.core.kernel.process.KillResult
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ModuleHash
import pro.ikili.kibicomputers.core.kernel.process.Process
import pro.ikili.kibicomputers.core.kernel.process.ProcessContext
import pro.ikili.kibicomputers.core.kernel.process.ProcessDriver
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.ProcessTable
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.SpawnGroup
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.tty.Tty
import pro.ikili.kibicomputers.core.kernel.tty.TtyControl
import pro.ikili.kibicomputers.core.kernel.tty.TtyMode
import pro.ikili.kibicomputers.core.kernel.tty.TtySignal
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.kernel.wait.WaitCondition
import pro.ikili.kibicomputers.core.runtime.HostWork
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** プロセスグループと、前景グループのものになった端末（#1277。決まりは `docs/design/kibi-abi.md`） */
internal class ProcessGroupTest {
    private val limit = Duration.ofSeconds(60)

    // ---- 表の索引 ----

    @Suppress("UNCHECKED_CAST")
    private fun indexOf(table: ProcessTable): MutableMap<Int, Int> =
        ProcessTable::class.java.getDeclaredField("groupSizes").apply { isAccessible = true }.get(table) as MutableMap<Int, Int>

    private fun replaceIndex(table: ProcessTable, index: Map<Int, Int>) = indexOf(table).run {
        clear()
        putAll(index)
    }

    private fun assertIndex(table: ProcessTable, message: String) {
        val expected = table.all().groupingBy { it.groupId }.eachCount()
        assertEquals(expected, indexOf(table), message)
        for (group in expected.keys + 9_999) {
            assertEquals(group in expected, table.hasGroup(group), "$message: $group")
            assertEquals(table.all().filter { it.groupId == group }.map { it.pid }, table.membersOf(group), "$message: $group")
        }
    }

    private fun entry(pid: Int, groupId: Int = pid): Process =
        Process(pid, 0, ProcessKind.WAIT_POINT, ModuleHash.of(byteArrayOf(1)), unmetered = false, groupId = groupId)

    /** 索引を合わせる道。検査器の下限と、わざと壊す確かめの単位（原則 13） */
    internal enum class IndexOp { ADD_OWN, ADD_JOIN, REMOVE_LAST, REMOVE_MEMBER, CHANGE_GROUP, COPY, RESTORE, RESET }

    /**
     * 乱数の操作の列を表に流し、毎回、索引を中身と突き合わせる。返すのは、索引の中身が実際に動いた回数（空の表の写し・復元・
     * 作り直しのような、何も確かめない操作は数えない）。[sabotage] の道では、操作が合わせた索引を捨てる（更新を書き忘れたのと同じ）
     */
    private fun runIndexOps(sabotage: IndexOp? = null): Map<IndexOp, Int> {
        val random = Random(1277)
        var table = ProcessTable(64)
        val counts = HashMap<IndexOp, Int>()
        repeat(3_000) { i ->
            val pids = table.all().map { it.pid }
            val before = HashMap(indexOf(table))
            var op: IndexOp? = null
            when (random.nextInt(20)) {
                in 0..7 -> {
                    val pid = table.allocatePid()
                    val joined = pids.randomOrNull(random)?.takeIf { random.nextBoolean() }?.let { table[it]!!.groupId }
                    table.add(entry(pid, joined ?: pid))
                    op = if (joined == null) IndexOp.ADD_OWN else IndexOp.ADD_JOIN
                }
                in 8..13 -> pids.randomOrNull(random)?.let { pid ->
                    op = if (before[table[pid]!!.groupId] == 1) IndexOp.REMOVE_LAST else IndexOp.REMOVE_MEMBER
                    table.remove(pid)
                }
                in 14..16 -> pids.randomOrNull(random)?.let { pid ->
                    val process = table[pid]!!
                    if (process.groupId != pid) op = IndexOp.CHANGE_GROUP
                    table.changeGroup(process, pid)
                }
                17 -> {
                    // 写しを変えても、元は変わらない
                    val copy = table.copyForSnapshot()
                    if (pids.isNotEmpty()) op = IndexOp.COPY
                    if (op != null && op == sabotage) replaceIndex(copy, emptyMap())
                    assertIndex(copy, "$i: 写し")
                    pids.forEach(copy::remove)
                    assertIndex(copy, "$i: 空にした写し")
                    assertEquals(before, indexOf(table))
                }
                18 -> {
                    val back = ProcessTable(64)
                    val entries = table.all().toList()
                    // 断られた復元は、何も変えない
                    assertThrows<IllegalArgumentException> { back.restore(entries, listOf(99_999), table.nextPid) }
                    assertEquals(emptyMap<Int, Int>(), indexOf(back))
                    back.restore(entries, emptyList(), table.nextPid)
                    table = back
                    if (pids.isNotEmpty()) op = IndexOp.RESTORE
                    if (op != null && op == sabotage) replaceIndex(table, emptyMap())
                }
                else -> if (random.nextInt(5) == 0) {
                    table.all().forEach { it.state = ProcessState.EXITED }
                    table.reset()
                    if (pids.isNotEmpty()) op = IndexOp.RESET
                }
            }
            op?.let { counts.merge(it, 1, Int::plus) }
            // 写しと復元は、上で新しい表の索引を捨てた。ほかは、元の表の索引を操作の前の値に戻す
            if (op != null && op == sabotage && op != IndexOp.COPY && op != IndexOp.RESTORE) replaceIndex(table, before)
            assertIndex(table, "$i")
        }
        return counts
    }

    @Test
    fun `グループの人数の索引は、どの操作の後も中身から数え直した値と同じ`() {
        val counts = runIndexOps()
        // 一度も動かなかった道がないように、下限を置く
        for (op in IndexOp.entries) assertTrue((counts[op] ?: 0) >= 10, "$op が ${counts[op]} 回しか動かない: $counts")
    }

    @ParameterizedTest
    @EnumSource(IndexOp::class)
    fun `索引の更新を1か所でも抜くと、突き合わせが落ちる`(op: IndexOp) {
        assertThrows<AssertionError> { runIndexOps(sabotage = op) }
    }

    @Test
    fun `使用中のグループの番号は、先頭がいなくても新しいpidに使わない`() {
        val table = ProcessTable(64)
        table.add(entry(5))
        table.add(entry(6, groupId = 5))
        table.remove(5)
        table.setNextPidForTest(5)
        assertEquals(7, table.allocatePid())
        table.remove(6)
        table.setNextPidForTest(5)
        assertEquals(5, table.allocatePid())
    }

    @Test
    fun `端末の判定とhasGroupは、表を走査しない`() {
        val kernel = KernelState(64)
        val tty = Tty(16, 16).also(kernel.objects::add)
        for (pid in 1..50) kernel.processes.add(entry(pid))
        for (group in listOf(0, 50, 999)) {
            tty.foregroundGroup = group
            val before = kernel.processes.visited
            assertEquals(group != 50, kernel.mayUseTerminal(1, tty))
            assertTrue(kernel.mayUseTerminal(50, tty))
            assertEquals(if (group == 50) 50 else 0, kernel.foregroundOf(tty))
            assertEquals(emptyList<Int>(), kernel.processes.membersOf(999))
            assertEquals(before, kernel.processes.visited)
        }
    }

    // ---- マシンの上で ----

    private inner class Env(val h: Harness, val m: Machine, val program: Program) {
        val gate = Gate(m)

        fun spawn(driver: ProcessDriver, group: SpawnGroup = SpawnGroup.Inherit, parent: Int = 0): Int =
            m.spawn(program, driver, SpawnOptions(group = group), parent)

        /** [gate] が開くまで待つプロセス */
        fun sleeper(group: SpawnGroup = SpawnGroup.Inherit, parent: Int = 0, kind: ProcessKind = ProcessKind.WAIT_POINT): Int =
            spawn(gated(gate, kind = kind), group, parent).also(::awaitWaiting)

        fun awaitWaiting(pid: Int) = h.tickUntilTrue("$pid が待たない: ${m.processState(pid)}") { m.stateOf(pid) == ProcessState.WAITING_EVENT }

        fun awaitEnd(pid: Int) = h.tickUntilTrue("$pid が終わらない: ${m.processState(pid)}") { m.stateOf(pid).isTerminal }

        fun groupOf(pid: Int): Int = m.process(pid)!!.groupId

        /** 前景を、前の値から順に [groups] に移す（1 回のロックの中で） */
        fun foreground(vararg groups: Int) = m.lock.withLockValue { for (g in groups) m.kernel.setForeground(m.consoleTtyLocked(), g, m.wakeSink) }

        fun effectiveForeground(): Int = m.lock.withLockValue { m.kernel.foregroundOf(m.consoleTtyLocked()) }

        fun mayUse(pid: Int): Boolean = m.lock.withLockValue { m.kernel.mayUseTerminal(pid, m.consoleTtyLocked()) }

        fun killGroup(group: Int, signal: KillSignal = KillSignal.TERMINATE): Pair<KillResult, Long> = m.lock.withLockValue {
            val work = HostWork()
            m.lifecycle.killGroupLocked(group, signal, work) to work.take()
        }

        fun reap(pid: Int) = m.lock.withLockValue { m.reapLocked(pid) }

        val tableSize: Int get() = m.lock.withLockValue { m.kernel.processes.size }
    }

    private fun env(block: Env.() -> Unit) = timeout(limit) {
        Harness().use { h ->
            val m = h.machine(fuelPerTick = 1_000_000)
            Env(h, m, h.program(emptyModule())).block()
            m.stop()
            m.awaitTerminationOrFail()
        }
    }

    private fun errno(block: () -> Unit): Errno? = try {
        block()
        null
    } catch (e: FsException) {
        e.errno
    }

    /** 標準入力を 1 回読んで終わる。結果は [result] */
    private class Reader(kind: ProcessKind) {
        val result = AtomicReference<IoResult>()
        private val buffer = ByteArray(16)

        val driver: ProcessDriver = when (kind) {
            ProcessKind.BLOCKING -> TestDriver(kind) { ctx ->
                result.set(FdIo.readBlocking(ctx, 0, buffer, 0, buffer.size))
                StepResult.Exit(0)
            }
            ProcessKind.WAIT_POINT -> TestDriver(kind, onResume = { ctx, _ -> step(ctx) }) { step(it) }
        }

        private fun step(ctx: ProcessContext): StepResult = when (val r = FdIo.read(ctx, 0, buffer, 0, buffer.size)) {
            is IoResult.WouldBlock -> StepResult.Wait(listOf(r.key))
            else -> {
                result.set(r)
                StepResult.Exit(0)
            }
        }
    }

    @Test
    fun `子のグループは4通りで決まり、親のないプロセスは自分が先頭`() = env {
        val leader = sleeper()
        assertEquals(leader, groupOf(leader))
        val other = sleeper(SpawnGroup.NewGroup, leader)
        assertEquals(other, groupOf(other))
        val child = sleeper(parent = leader)
        assertEquals(leader, groupOf(child))
        // 孫も継ぐ
        assertEquals(leader, groupOf(sleeper(parent = child)))
        assertEquals(other, groupOf(sleeper(SpawnGroup.Join(other), leader)))
        // 親のないものも、新しいグループ・あるグループを選べる
        assertEquals(other, groupOf(sleeper(SpawnGroup.Join(other))))
        assertEquals(0, effectiveForeground())
        val front = sleeper(SpawnGroup.NewForeground(1), leader)
        assertEquals(front, groupOf(front))
        assertEquals(front, effectiveForeground())
    }

    @Test
    fun `joinとnew-foregroundの誤りでは子を作らず、表も前景も変えない`() = env {
        val leader = sleeper()
        val fds = m.lock.withLockValue { FdTable(m.kernel.processes[leader]!!, m.kernel.objects, m.wakeSink).pipe() }
        foreground(leader)
        val size = tableSize
        val driver = gated(gate, kind = ProcessKind.WAIT_POINT)
        assertEquals(Errno.SRCH, errno { spawn(driver, SpawnGroup.Join(9_999), leader) })
        assertEquals(Errno.BADF, errno { spawn(driver, SpawnGroup.NewForeground(200), leader) })
        assertEquals(Errno.NOTTY, errno { spawn(driver, SpawnGroup.NewForeground(fds.read), leader) })
        // 親がなければ、指せる fd もない
        assertEquals(Errno.BADF, errno { spawn(driver, SpawnGroup.NewForeground(1)) })
        assertEquals(size, tableSize)
        assertEquals(leader, effectiveForeground())
    }

    @Test
    fun `joinの相手がゾンビだけでも入れ、刈り取られた後は入れない`() = env {
        val parent = sleeper()
        val zombie = spawn(exiting(0), SpawnGroup.NewGroup, parent)
        awaitEnd(zombie)
        val joined = sleeper(SpawnGroup.Join(zombie), parent)
        assertEquals(zombie, groupOf(joined))
        // 先頭が刈り取られても、グループは残る
        reap(zombie)
        assertEquals(zombie, groupOf(sleeper(SpawnGroup.Join(zombie), parent)))
        val lone = spawn(exiting(0), SpawnGroup.NewGroup, parent)
        awaitEnd(lone)
        reap(lone)
        assertEquals(Errno.SRCH, errno { spawn(exiting(0), SpawnGroup.Join(lone), parent) })
    }

    @Test
    fun `new-groupは自分を先頭にし、前景は変えず、もう先頭なら何も変えない`() = env {
        val leader = sleeper()
        val got = CopyOnWriteArrayList<Int>()
        foreground(leader)
        val pid = spawn(doing { ctx -> repeat(2) { got += ctx.newGroup() } }, parent = leader)
        awaitEnd(pid)
        assertEquals(listOf(pid, pid), got.toList())
        assertEquals(pid, groupOf(pid))
        assertEquals(leader, effectiveForeground())
    }

    @Test
    fun `new-foregroundの子の最初のset-modeは通り、前景でない者は読みとset-modeだけが断られる`() = env {
        val results = CopyOnWriteArrayList<Any?>()
        val childSet = AtomicReference<Errno?>(Errno.NOSYS)
        val pid = spawn(doing { ctx ->
            TtyControl.setForeground(ctx, 0, ctx.pid)
            m.offerConsoleInput("typed\n".toByteArray())
            val child = ctx.spawn(program, TestDriver(ProcessKind.WAIT_POINT, onResume = { _, _ -> StepResult.Exit(0) }) { c ->
                childSet.set(errno { TtyControl.setMode(c, 0, TtyMode.RAW) })
                StepResult.Wait(listOf(gate.key))
            }, SpawnOptions(group = SpawnGroup.NewForeground(0)))
            // 前景はもう子のもの（子はまだ動いていないかもしれない）
            results += TtyControl.foreground(ctx, 0) == child
            results += errno { TtyControl.setMode(ctx, 0, TtyMode.COOKED) }
            results += FdIo.read(ctx, 0, ByteArray(8), 0, 8)
            results += ctx.withKernelLock { FdIo.pollLocked(ctx.kernel, ctx.vfs, ctx.pid, 0, WaitCondition.READABLE) }
            // 出力・get-*・set-foreground は誰でもできる
            results += FdIo.write(ctx, 1, "out".toByteArray(), 0, 3)
            results += errno {
                TtyControl.mode(ctx, 0)
                TtyControl.sizeInfo(ctx, 0)
                // fd の検査が先
                assertEquals(Errno.BADF, errno { TtyControl.setMode(ctx, 200, TtyMode.RAW) })
                TtyControl.setForeground(ctx, 0, ctx.pid)
            }
            // たまった入力は減っていない
            results += FdIo.read(ctx, 0, ByteArray(8), 0, 8)
            TtyControl.setForeground(ctx, 0, child)
            ctx.block(listOf(gate.key))
        })
        h.tickUntilTrue("子が動かない") { childSet.get() != Errno.NOSYS }
        awaitWaiting(pid)
        assertEquals(null, childSet.get())
        assertEquals(
            listOf(true, Errno.PERM, IoResult.Error(Errno.IO), FdReadiness.Error(Errno.IO), IoResult.Bytes(3), null, IoResult.Bytes(6)),
            results.toList(),
        )
    }

    @Test
    fun `前景の最後の者が刈り取られたら空になり、ゾンビが残る間は空でない`() = env {
        val parent = sleeper()
        val front = spawn(exiting(0), SpawnGroup.NewForeground(1), parent)
        awaitEnd(front)
        assertFalse(mayUse(parent))
        assertEquals(front, effectiveForeground())
        reap(front)
        assertTrue(mayUse(parent))
        assertEquals(0, effectiveForeground())
    }

    // ---- 読み待ち ----

    @ParameterizedTest
    @EnumSource(ProcessKind::class)
    fun `読んで待っている間に前景が移るとioで終わる`(kind: ProcessKind) = env {
        val other = sleeper()
        val reader = Reader(kind)
        val pid = spawn(reader.driver)
        foreground(pid)
        awaitWaiting(pid)
        foreground(other)
        awaitEnd(pid)
        assertEquals(IoResult.Error(Errno.IO), reader.result.get())
    }

    @ParameterizedTest
    @EnumSource(ProcessKind::class)
    fun `前景がすぐ戻るか空になるなら待ち続け、打たれた行を読む`(kind: ProcessKind) = env {
        val other = sleeper()
        val reader = Reader(kind)
        val pid = spawn(reader.driver)
        foreground(pid)
        awaitWaiting(pid)
        foreground(other, pid)
        repeat(20) { h.scheduler.tick() }
        awaitWaiting(pid)
        // 空と、誰もいないグループ
        foreground(0)
        foreground(9_999)
        repeat(20) { h.scheduler.tick() }
        awaitWaiting(pid)
        m.offerConsoleInput("ok\n".toByteArray())
        awaitEnd(pid)
        assertEquals(IoResult.Bytes(3), reader.result.get())
    }

    @Test
    fun `待ちを登録する直前に前景が移っても、取りこぼさない`() = env {
        val other = sleeper()
        val reader = Reader(ProcessKind.WAIT_POINT)
        h.scheduler.hooks.beforeWaitRegister = { _, _ -> foreground(other) }
        val pid = spawn(reader.driver)
        awaitEnd(pid)
        h.scheduler.hooks.beforeWaitRegister = null
        assertEquals(IoResult.Error(Errno.IO), reader.result.get())
    }

    @Test
    fun `前もって前景に入れた空のグループに人が入ると、ほかのグループの読み待ちはioで終わる`() = env {
        val leader = sleeper()
        // new-group で埋まる
        val go = Gate(m)
        val mover = spawn(doing { ctx ->
            ctx.block(listOf(go.key))
            ctx.newGroup()
            ctx.block(listOf(gate.key))
        }, parent = leader)
        foreground(mover)
        val first = Reader(ProcessKind.WAIT_POINT)
        val a = spawn(first.driver)
        awaitWaiting(a)
        go.open()
        awaitEnd(a)
        assertEquals(IoResult.Error(Errno.IO), first.result.get())
        // spawn で埋まる
        val second = Reader(ProcessKind.WAIT_POINT)
        foreground(0)
        val b = spawn(second.driver)
        awaitWaiting(b)
        foreground(m.lock.withLockValue { m.kernel.processes.nextPid })
        awaitWaiting(b)
        val filler = sleeper(SpawnGroup.NewGroup, leader)
        assertEquals(filler, effectiveForeground())
        awaitEnd(b)
        assertEquals(IoResult.Error(Errno.IO), second.result.get())
    }

    // ---- グループへのシグナル ----

    @ParameterizedTest
    @EnumSource(ProcessKind::class)
    fun `kill-groupは親子・孫を含む全員に届き、ほかのグループには届かない`(kind: ProcessKind) = env {
        val outside = sleeper()
        val leader = sleeper(SpawnGroup.NewGroup, outside, kind)
        val child = sleeper(parent = leader, kind = kind)
        val grandchild = sleeper(parent = child, kind = kind)
        val moved = sleeper(SpawnGroup.NewGroup, leader, kind)
        val size = tableSize
        val (result, fuel) = killGroup(leader, KillSignal.INTERRUPT)
        assertEquals(KillResult.DELIVERED, result)
        assertEquals((size + 3L * 2 * size) * ProcessTable.VISIT_FUEL, fuel)
        for (pid in listOf(leader, child, grandchild)) {
            h.tickUntilTrue("$pid が残る") { m.processState(pid)?.isTerminal != false }
        }
        assertEquals(KillSignal.INTERRUPT, m.process(leader)!!.termSignal)
        assertFalse(m.stateOf(outside).isTerminal)
        assertFalse(m.stateOf(moved).isTerminal)
        // 親なしになっても、グループは変わらない
        assertEquals(moved, groupOf(moved))
    }

    @Test
    fun `自分を含むkill-groupは、全員に送ってから自分が止まる`() = env {
        val thrown = AtomicReference<Throwable>()
        val children = CopyOnWriteArrayList<Int>()
        val pid = spawn(doing { ctx ->
            repeat(3) { children += ctx.spawn(program, gated(gate, kind = ProcessKind.WAIT_POINT)) }
            try {
                ctx.killGroup(ctx.pid, KillSignal.TERMINATE)
            } catch (t: Throwable) {
                thrown.set(t)
                throw t
            }
        })
        awaitEnd(pid)
        assertTrue(thrown.get() is ProcessKilledException, "${thrown.get()}")
        assertEquals(ProcessState.KILLED, m.stateOf(pid))
        assertEquals(3, children.size)
        for (child in children) assertFalse(m.processState(child)?.isTerminal == false, "$child が残る")
    }

    @Test
    fun `kill-groupはinitを飛ばし、initしかいなければ断る`() = env {
        val init = sleeper()
        m.lock.withLockValue { m.kernel.initPid = init }
        assertEquals(KillResult.NOT_PERMITTED, killGroup(init).first)
        val child = sleeper(parent = init)
        assertEquals(KillResult.DELIVERED, killGroup(init).first)
        awaitEnd(child)
        assertFalse(m.stateOf(init).isTerminal)
        // ゾンビが残っていれば、init だけではない
        assertEquals(KillResult.IGNORED, killGroup(init).first)
        m.lock.withLockValue { m.kernel.initPid = 0 }
    }

    @Test
    fun `全員が無視・ゾンビだけのkill-groupは成功し、一覧を作る分だけを払う。誰もいなければ何も払わない`() = env {
        val pid = spawn(doing { ctx ->
            ctx.setSignalIgnored(KillSignal.INTERRUPT, true)
            ctx.block(listOf(gate.key))
        })
        awaitWaiting(pid)
        assertEquals(KillResult.IGNORED to tableSize * ProcessTable.VISIT_FUEL, killGroup(pid, KillSignal.INTERRUPT))
        assertFalse(m.stateOf(pid).isTerminal)
        val zombie = spawn(exiting(0), SpawnGroup.NewGroup, pid)
        awaitEnd(zombie)
        assertEquals(KillResult.IGNORED to tableSize * ProcessTable.VISIT_FUEL, killGroup(zombie))
        for (group in listOf(0, 9_999, Int.MAX_VALUE)) assertEquals(KillResult.NOT_FOUND to 0L, killGroup(group))
    }

    @Test
    fun `Ctrl+Cは前景グループの全員に届き、無視する者とほかのグループは残る`() = env {
        val shell = sleeper()
        val front = sleeper(SpawnGroup.NewForeground(1), shell)
        val stage = sleeper(SpawnGroup.Join(front), shell)
        val child = sleeper(parent = stage)
        val ignoring = spawn(doing { ctx ->
            ctx.setSignalIgnored(KillSignal.INTERRUPT, true)
            ctx.block(listOf(gate.key))
        }, SpawnGroup.Join(front), shell)
        awaitWaiting(ignoring)
        val background = sleeper(SpawnGroup.NewGroup, shell)
        m.offerConsoleInput(byteArrayOf(3))
        for (pid in listOf(front, stage, child)) h.tickUntilTrue("$pid が残る") { m.processState(pid)?.isTerminal != false }
        for (pid in listOf(shell, ignoring, background)) assertFalse(m.stateOf(pid).isTerminal, "$pid")
    }

    @Test
    fun `1回の入力に同じシグナルが並んでも、届くのは1回`() = env {
        val got = CopyOnWriteArrayList<TtySignal>()
        m.ttySignalHandler = TtySignalHandler { _, signal, _ -> got += signal }
        assertEquals(1_000, m.offerConsoleInput(ByteArray(1_000) { if (it % 2 == 0) 0x03 else 0x1C }))
        assertEquals(listOf(TtySignal.INTERRUPT, TtySignal.QUIT), got.toList())
    }
}
