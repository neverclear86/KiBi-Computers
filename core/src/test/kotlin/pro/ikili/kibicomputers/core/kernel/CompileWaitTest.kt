package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.boot.BootVolume
import pro.ikili.kibicomputers.core.kernel.boot.BootVolumeOpener
import pro.ikili.kibicomputers.core.kernel.process.ExecWait
import pro.ikili.kibicomputers.core.kernel.process.KillSignal
import pro.ikili.kibicomputers.core.kernel.process.ProcessDriverFactory
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.ProgramCache
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.sched.FairShareGroup
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.FakeModule
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import java.time.Duration
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** 実行ファイルの読み込み（コンパイル）を待つ起動・プロセスと、停止・取り消し（#344） */
class CompileWaitTest {
    private val limit = Duration.ofSeconds(30)

    /** 読み込むスレッドが1本のスケジューラ。[Harness.runtime] の読み込みは [gate] が開くまで止まる */
    private class Env(val h: Harness) {
        companion object {
            const val PREFIX: String = "fake-compile-"
        }

        val gate = CountDownLatch(1)

        /** 読み込みに入ったバイト列 */
        val loading: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        private var counter = 0

        init {
            h.runtime.beforeLoad = { bytes ->
                // exec で読み込むものだけ止める（Harness.program はテストのスレッドで読み込む）
                val text = String(bytes)
                if (text.startsWith(PREFIX)) {
                    loading += text
                    gate.await()
                }
            }
        }

        /** [module] を実行ファイルのバイト列にする（[register] が `false` なら読み込みは失敗する） */
        fun exe(module: FakeModule = emptyModule(), register: Boolean = true): ByteArray =
            "$PREFIX${counter++}".toByteArray().also { if (register) h.runtime.define(it, module) }

        fun tickUntil(message: String = "条件がそろわない", condition: () -> Boolean) = eventually(10_000, message) {
            h.scheduler.tick()
            Thread.sleep(1)
            condition()
        }
    }

    private fun env(maxConcurrentMachines: Int = 4, maxPendingLoadsPerGroup: Int? = null, block: Env.() -> Unit) = timeout(limit) {
        val config = SchedulerConfig.builder().maxConcurrentMachines(maxConcurrentMachines).maxBlockingProcesses(64).compilerThreads(1)
            .apply { maxPendingLoadsPerGroup?.let { maxPendingLoadsPerGroup(it) } }
            .build()
        Harness(config).use { h ->
            val env = Env(h)
            try {
                env.block()
            } finally {
                env.gate.countDown()
            }
        }
    }

    private fun Machine.mountRoot(vararg files: Pair<String, ByteArray>) = run {
        vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
        vfs.createDirectory(VfsPath.parse("/bin"))
        for ((path, bytes) in files) {
            val f = vfs.open(VfsPath.parse(path), OpenOptions(read = true, write = true, create = true))
            vfs.write(f, bytes, 0, bytes.size)
        }
    }

    /** `/sbin/init` に [bytes] を置いたディスク */
    private fun initDisk(bytes: ByteArray): TestMemoryFileSystem = TestMemoryFileSystem().also { fs ->
        fs.createDirectory(VfsPath.parse("/sbin"))
        val node = fs.createFile(VfsPath.parse(BootConfig.INIT_PATH))
        fs.write(node, 0, bytes, 0, bytes.size)
    }

    /** すぐ終わる init */
    private fun exitingInit(): FakeModule = FakeModule.builder().fuelMetered().export("_start", VOID) { _, _ -> LongArray(0) }.build()

    /** 起動の失敗を記録するホスト */
    private class FailureHost : MachineHost {
        val failures: MutableList<Pair<BootFailure, String>> = CopyOnWriteArrayList()

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) {}

        override fun onBootFailed(machine: Machine, failure: BootFailure, detail: String) {
            failures += failure to detail
        }
    }

    private val exitDrivers = ProcessDriverFactory { TestDriver(ProcessKind.BLOCKING) { StepResult.Exit(0) } }

    /**
     * プロセスから [path] を exec し、結果（pid か例外）を [out] に入れて終わるドライバー。
     * 待機点型は、読み込みの終わりをスレッドを持たずに待つ（beginExec → StepResult.Wait → finishExec。#358）
     */
    private fun execer(path: String, out: AtomicReference<Any>, kind: ProcessKind = ProcessKind.BLOCKING): TestDriver {
        if (kind == ProcessKind.WAIT_POINT) {
            val pending = AtomicReference<ExecWait>()
            return TestDriver(
                kind,
                onResume = { ctx, _ ->
                    out.set(
                        try {
                            ctx.finishExec(pending.get())
                        } catch (e: FsException) {
                            e
                        },
                    )
                    StepResult.Exit(0)
                },
            ) { ctx ->
                try {
                    val w = ctx.beginExec(path, exitDrivers)
                    pending.set(w)
                    StepResult.Wait(listOf(w.key))
                } catch (e: FsException) {
                    out.set(e)
                    StepResult.Exit(0)
                }
            }
        }
        return TestDriver(kind) { ctx ->
            out.set(
                try {
                    ctx.exec(path, exitDrivers)
                } catch (e: FsException) {
                    e
                },
            )
            StepResult.Exit(0)
        }
    }

    /** 読み込みを待っている（ブロッキング型は WAITING_HOST、待機点型はスレッドを持たずに待機点で WAITING_EVENT） */
    private fun Machine.awaitingLoad(pid: Int): Boolean = lock.withLockValue {
        val rt = runtime(pid) ?: return@withLockValue false
        when (rt.process.kind) {
            ProcessKind.BLOCKING -> rt.process.state == ProcessState.WAITING_HOST
            ProcessKind.WAIT_POINT -> rt.process.state == ProcessState.WAITING_EVENT && rt.thread == null && !rt.stackActive
        }
    }

    @Test
    fun `読み込み待ちの起動とプロセスがあってもスケジューラの停止で全部戻る`() = env {
        val failures = CopyOnWriteArrayList<BootFailure>()
        val host = object : MachineHost {
            override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) {}

            override fun onBootFailed(machine: Machine, failure: BootFailure, detail: String) {
                failures += failure
            }
        }
        // 別々の init を持つ 3 台の起動（読み込むスレッドは 1 本なので、2 つは待ち行列に残る）
        val disks = (0 until 3).associate { "d$it" to initDisk(exe()) }
        h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> disks[id]?.let { BootVolume(it, readOnly = false) } }
        val booting = disks.keys.map { id -> h.machine(host = host).also { assertTrue(it.boot(BootConfig.builder().bootDisks(listOf(id)).build())) } }
        // プロセスからの exec（ブロッキング型と、スレッドを持たない待機点型）
        val m = h.machine(fuelPerTick = 1_000_000)
        val blockingExe = exe()
        val waitPointExe = exe()
        m.mountRoot("/bin/a" to blockingExe, "/bin/b" to waitPointExe)
        val outA = AtomicReference<Any>()
        val outB = AtomicReference<Any>()
        val a = m.spawnTest(h.program(emptyModule()), execer("/bin/a", outA))
        val b = m.spawnTest(h.program(emptyModule()), execer("/bin/b", outB, ProcessKind.WAIT_POINT))
        tickUntil("読み込みを待たない") {
            h.scheduler.programs.loadingCount == 5 && loading.isNotEmpty() && m.awaitingLoad(a) && m.awaitingLoad(b)
        }
        assertEquals(1, loading.size, "読み込むスレッドは 1 本")
        assertTrue(booting.all { it.isBooting })

        // 読み込みは門で止めたまま（テストの finally まで開けない）なので、close が読み込みを待つなら停止は終わらず、保険のタイムアウトが落とす。
        // 経過時間の上限で合否を決めない（#980）
        h.scheduler.close()
        h.scheduler.awaitTerminationOrFail("読み込みを待つものが残っている")
        eventually { booting.none { it.isBooting } }
        assertEquals(0, h.scheduler.programs.loadingCount)
        // 止めた起動は失敗を知らせない。プロセスは止められて終わる
        assertTrue(failures.isEmpty(), failures.toString())
        assertTrue(booting.all { it.state == MachineState.STOPPED })
        assertTrue(booting.all { it.bootCancelSignal.numberOfDependents == 0 }, "取り消しの登録が残っている")
        assertEquals(ProcessState.KILLED, m.stateOf(a))
        assertEquals(ProcessState.KILLED, m.stateOf(b))
        assertEquals(1, loading.size, "待ち行列の読み込みは始めない")
    }

    @Test
    fun `起動の途中のstopで、initの読み込みを待たずに起動をやめる`() = env {
        val disk = initDisk(exe())
        h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "d") BootVolume(disk, readOnly = false) else null }
        val m = h.machine()
        assertTrue(m.boot(BootConfig.builder().bootDisks(listOf("d")).build()))
        eventually { loading.isNotEmpty() }
        eventually { m.bootCancelSignal.numberOfDependents == 1 }
        m.stop()
        eventually { !m.isBooting }
        assertEquals(MachineState.STOPPED, m.state)
        assertEquals(0, m.bootCancelSignal.numberOfDependents, "取り消しの登録が残っている")
        // 読み込みは続き、終われば共有される
        assertEquals(1, h.scheduler.programs.loadingCount)
        gate.countDown()
        eventually { h.scheduler.programs.loadingCount == 0 }
        assertEquals(1L, h.scheduler.programs.loads.get())
    }

    @Test
    fun `プロセスはexecの読み込みを待つ間CPUと許可を返し、ほかのプロセスが動く`() = env(maxConcurrentMachines = 1) {
        val m = h.machine(fuelPerTick = 1_000_000)
        m.mountRoot("/bin/x" to exe())
        val out = AtomicReference<Any>()
        val pid = m.spawnTest(h.program(emptyModule()), execer("/bin/x", out))
        tickUntil { m.stateOf(pid) == ProcessState.WAITING_HOST }
        eventuallyEquals(1, "許可を返していない") { h.scheduler.permits.availablePermits() }
        // 同じマシンのほかのプロセスが CPU を使える
        val progress = AtomicInteger()
        val other = m.spawnTest(h.program(spinForever(progress)), runDriver())
        tickUntil("ほかのプロセスが動かない") { progress.get() > 100 }
        m.lock.withLockValue { m.killLocked(other, KillSignal.KILL) }
        tickUntil { m.stateOf(other).isTerminal }
        gate.countDown()
        tickUntil { m.stateOf(pid).isTerminal }
        assertEquals(ProcessState.EXITED, m.stateOf(pid))
        val child = out.get() as Int
        tickUntil { m.stateOf(child).isTerminal }
        assertEquals(ProcessState.EXITED, m.stateOf(child))
        m.stop()
        m.awaitTerminationOrFail()
    }

    @Test
    fun `execの読み込みが待った後に失敗したらNOEXEC`() = env {
        val m = h.machine(fuelPerTick = 1_000_000)
        m.mountRoot("/bin/bad" to exe(register = false))
        val out = AtomicReference<Any>()
        val pid = m.spawnTest(h.program(emptyModule()), execer("/bin/bad", out))
        tickUntil { m.stateOf(pid) == ProcessState.WAITING_HOST }
        gate.countDown()
        tickUntil { m.stateOf(pid).isTerminal }
        assertEquals(ProcessState.EXITED, m.stateOf(pid))
        assertEquals(Errno.NOEXEC, (out.get() as FsException).errno)
        m.stop()
        m.awaitTerminationOrFail()
    }

    @Test
    fun `execの読み込みを待つ間にkillされたら止まる`() = env {
        val m = h.machine(fuelPerTick = 1_000_000)
        val x = exe()
        m.mountRoot("/bin/x" to x, "/bin/y" to exe())
        val outA = AtomicReference<Any>()
        val outB = AtomicReference<Any>()
        val a = m.spawnTest(h.program(emptyModule()), execer("/bin/x", outA))
        val b = m.spawnTest(h.program(emptyModule()), execer("/bin/y", outB, ProcessKind.WAIT_POINT))
        // 1 本目の読み込みが始まってから止める（始まっていなければ、どちらも取り消されて「読み込みは続き」を確かめられない）
        tickUntil { loading.size == 1 && m.awaitingLoad(a) && m.awaitingLoad(b) }
        m.lock.withLockValue {
            m.killLocked(a, KillSignal.KILL)
            m.killLocked(b, KillSignal.KILL)
        }
        tickUntil("止まらない") { m.stateOf(a).isTerminal && m.stateOf(b).isTerminal }
        assertFalse(m.stateOf(a) == ProcessState.EXITED)
        assertFalse(m.stateOf(b) == ProcessState.EXITED)
        assertEquals(null, outA.get())
        assertEquals(null, outB.get())
        // 始まっていない読み込みは取り消し、始まっていた読み込みは、待つ側がいなくなっても続ける
        assertEquals(1, h.scheduler.programs.loadingCount)
        // 読み込みは続き、終われば共有される（子は作らない）
        val started = if (loading.single() == String(x)) "/bin/x" else "/bin/y"
        gate.countDown()
        eventually { h.scheduler.programs.loadingCount == 0 }
        // 同じ実行ファイルの exec は、読み込み直さずに子を作る
        val again = AtomicReference<Any>()
        val c = m.spawnTest(h.program(emptyModule()), execer(started, again))
        tickUntil { m.stateOf(c).isTerminal }
        assertTrue(again.get() is Int, again.get().toString())
        assertEquals(1L, h.scheduler.programs.loads.get(), "続いた読み込みの結果が残っていない")
        m.stop()
        m.awaitTerminationOrFail()
    }

    @Test
    fun `1台の読み込みが上限に達したらexecはAGAINになり、別の台の読み込みは受け付ける`() = env {
        val limit = ProgramCache.DEFAULT_MAX_PENDING_PER_OWNER
        val m = h.machine(fuelPerTick = 1_000_000)
        val files = (0..limit).map { "/bin/p$it" to exe() }
        m.mountRoot(*files.toTypedArray())
        val outs = files.map { AtomicReference<Any>() }
        val pids = files.indices.take(limit).map { i -> m.spawnTest(h.program(emptyModule()), execer(files[i].first, outs[i])) }
        tickUntil { h.scheduler.programs.loadingCount == limit && pids.all { m.stateOf(it) == ProcessState.WAITING_HOST } }
        // 上限を超えた分は待たずに AGAIN
        val over = m.spawnTest(h.program(emptyModule()), execer(files[limit].first, outs[limit]))
        tickUntil { m.stateOf(over).isTerminal }
        assertEquals(Errno.AGAIN, (outs[limit].get() as FsException).errno)
        // 別の台は受け付ける
        val other = h.machine(fuelPerTick = 1_000_000)
        other.mountRoot("/bin/q" to exe())
        val otherOut = AtomicReference<Any>()
        val otherPid = other.spawnTest(h.program(emptyModule()), execer("/bin/q", otherOut))
        tickUntil { other.stateOf(otherPid) == ProcessState.WAITING_HOST }
        assertEquals(limit + 1, h.scheduler.programs.loadingCount)
        gate.countDown()
        tickUntil { pids.all { m.stateOf(it).isTerminal } && other.stateOf(otherPid).isTerminal }
        assertTrue(outs.take(limit).all { it.get() is Int }, outs.toString())
        assertTrue(otherOut.get() is Int)
        m.stop()
        other.stop()
        m.awaitTerminationOrFail()
        other.awaitTerminationOrFail()
    }

    @Test
    fun `組の読み込みの上限で断るのはゲストのexecだけで、同じ組のinitは断らず、別の持ち主は受け付ける`() = env(maxPendingLoadsPerGroup = 2) {
        val a = FairShareGroup.of(UUID(0, 1))
        val b = FairShareGroup.of(UUID(0, 2))
        val envA = MachineEnvironment.builder().fairnessKey(UUID(0, 1)).build()
        val envB = MachineEnvironment.builder().fairnessKey(UUID(0, 2)).build()
        val programs = h.scheduler.programs
        val host = FailureHost()
        val disk = initDisk(exe(exitingInit()))
        h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "d") BootVolume(disk, readOnly = false) else null }
        val m = h.machine(fuelPerTick = 1_000_000, environment = envA)
        val files = (0..2).map { "/bin/p$it" to exe() }
        m.mountRoot(*files.toTypedArray())
        val outs = files.map { AtomicReference<Any>() }
        // 組 A の読み込みが上限（2）まで積まれる（読み込みはゲートで止まる）
        val pids = (0 until 2).map { i -> m.spawnTest(h.program(emptyModule()), execer(files[i].first, outs[i])) }
        tickUntil { programs.pendingOfGroup(a) == 2 && pids.all { m.stateOf(it) == ProcessState.WAITING_HOST } }
        // ゲストの exec（親のあるもの）は、組の上限で待たずに AGAIN
        val over = m.spawnTest(h.program(emptyModule()), execer(files[2].first, outs[2]))
        tickUntil { m.stateOf(over).isTerminal }
        assertEquals(Errno.AGAIN, (outs[2].get() as FsException).errno)
        assertEquals(2, programs.pendingOfGroup(a))
        // 同じ持ち主の別の台の init（parentPid = 0）は断らず、組の数に入れる
        val booting = h.machine(fuelPerTick = 1_000_000, host = host, environment = envA)
        assertTrue(booting.boot(BootConfig.builder().bootDisks(listOf("d")).build()))
        tickUntil("init の読み込みが組の数に入らない") { programs.pendingOfGroup(a) == 3 }
        // 別の持ち主の台は受け付ける
        val other = h.machine(fuelPerTick = 1_000_000, environment = envB)
        other.mountRoot("/bin/q" to exe())
        val otherOut = AtomicReference<Any>()
        val otherPid = other.spawnTest(h.program(emptyModule()), execer("/bin/q", otherOut))
        tickUntil { other.stateOf(otherPid) == ProcessState.WAITING_HOST }
        assertEquals(1, programs.pendingOfGroup(b))
        gate.countDown()
        tickUntil { !booting.isBooting && pids.all { m.stateOf(it).isTerminal } && other.stateOf(otherPid).isTerminal }
        // 起動の失敗の通知は tick() で配られる
        repeat(5) { h.scheduler.tick() }
        assertEquals(emptyList<Pair<BootFailure, String>>(), host.failures.toList(), "init を断って起動が失敗した")
        assertTrue(outs.take(2).all { it.get() is Int }, outs.toString())
        assertTrue(otherOut.get() is Int)
        eventually { programs.pendingGroupCount == 0 }
        for (machine in listOf(m, booting, other)) {
            machine.stop()
            machine.awaitTerminationOrFail()
        }
    }

    @Test
    fun `同じ中身を待つ48プロセスで、元のバイト列はProgramの1個だけ`() = env {
        // どのプロセスも、VFS から自分で読んだ写しを作ってから頼む（待つ間、その写しを持たない）
        val programs = CopyOnWriteArrayList<Program>()
        val recording = ProcessDriverFactory { p ->
            programs += p
            TestDriver(ProcessKind.BLOCKING) { StepResult.Exit(0) }
        }
        val m = h.machine(fuelPerTick = 1_000_000, maxProcesses = 128)
        val bytes = exe()
        m.mountRoot("/bin/x" to bytes)
        val pids = List(48) {
            val pending = AtomicReference<ExecWait>()
            val driver = TestDriver(
                ProcessKind.WAIT_POINT,
                onResume = { ctx, _ ->
                    ctx.finishExec(pending.get())
                    StepResult.Exit(0)
                },
            ) { ctx ->
                val w = ctx.beginExec("/bin/x", recording)
                pending.set(w)
                StepResult.Wait(listOf(w.key))
            }
            m.spawnTest(h.program(emptyModule()), driver)
        }
        tickUntil { pids.all { m.awaitingLoad(it) } }
        // 読み込みは 1 件で、待ちのバイト数も 1 個分
        assertEquals(1, h.scheduler.programs.loadingCount)
        assertEquals(bytes.size.toLong(), h.scheduler.programs.pendingBytes)
        gate.countDown()
        tickUntil { pids.all { m.stateOf(it).isTerminal } }
        assertEquals(48, programs.size)
        assertArrayEquals(bytes, programs.first().sourceBytes)
        assertTrue(programs.all { it.sourceBytes === programs.first().sourceBytes }, "元のバイト列が 1 個でない")
        assertEquals(1L, h.scheduler.programs.loads.get())
        assertEquals(0L, h.scheduler.programs.pendingBytes)
        m.stop()
        m.awaitTerminationOrFail()
    }

    @Test
    fun `待ちのバイト数と使用中のプログラムの枠が埋まっていると、ゲストのexecはAGAINで、initは起動する`() = env {
        val programs = h.scheduler.programs
        val host = FailureHost()
        val disk = initDisk(exe(exitingInit()))
        h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "d") BootVolume(disk, readOnly = false) else null }
        h.scheduler.hooks.pendingLoadBytesLimit = 20
        h.scheduler.hooks.retainedCodeLimit = 1
        val filler = Any()
        assertTrue(h.scheduler.retainedCode.tryAcquire(filler, 1_000))
        // 他人の読み込みが全体の枠を使っている（空なら上限より大きくても 1 件は通る）
        programs.load(Long.MIN_VALUE, "${Env.PREFIX}held".toByteArray() + ByteArray(100), true, emptySet()) {
            gate.await()
            throw WasmLoadException("held")
        }
        val held = programs.pendingBytes
        assertTrue(held > 20)
        val m = h.machine(fuelPerTick = 1_000_000)
        m.mountRoot("/bin/x" to exe())
        val out = AtomicReference<Any>()
        // spawn したプロセスは「使用中」の枠で断られないよう、同梱の WASM のハッシュを借りる
        val pid = m.spawnTest(bundledProgram(h), execer("/bin/x", out))
        tickUntil { m.stateOf(pid).isTerminal }
        assertEquals(Errno.AGAIN, (out.get() as FsException).errno)
        assertEquals(held, programs.pendingBytes)
        // init は、どちらの枠でも断らずに数える
        val booting = h.machine(fuelPerTick = 1_000_000, host = host)
        assertTrue(booting.boot(BootConfig.builder().bootDisks(listOf("d")).build()))
        tickUntil("init の読み込みが数に入らない") { programs.pendingBytes > held }
        h.scheduler.takeRetainedCodeMaxBytes()
        gate.countDown()
        tickUntil { !booting.isBooting }
        repeat(5) { h.scheduler.tick() }
        eventually(10_000, "init を使用中に数えない") {
            h.scheduler.tick()
            h.scheduler.takeRetainedCodeMaxBytes() > 1_000L
        }
        assertEquals(emptyList<Pair<BootFailure, String>>(), host.failures.toList(), "init を断って起動が失敗した")
        assertEquals(0L, h.scheduler.retainedCodeRefusalCount)
        eventually { programs.pendingBytes == 0L }
        for (machine in listOf(m, booting)) {
            machine.stop()
            machine.awaitTerminationOrFail()
        }
    }

    /** 同梱の WASM（重さ 0）として扱われる、何もしないプログラム */
    private fun bundledProgram(h: Harness): Program {
        val lua = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")) { "lua.wasm がない" }.use { it.readBytes() }
        h.runtime.define(lua, emptyModule())
        return Program.load(h.runtime, lua)
    }

    @Test
    fun `execの読み込みを待つプロセスが止められたら、始まっていない読み込みは取り消す`() = env {
        val m = h.machine(fuelPerTick = 1_000_000)
        m.mountRoot("/bin/x" to exe(), "/bin/y" to exe())
        val outA = AtomicReference<Any>()
        val outB = AtomicReference<Any>()
        val a = m.spawnTest(h.program(emptyModule()), execer("/bin/x", outA))
        tickUntil { loading.size == 1 }
        val b = m.spawnTest(h.program(emptyModule()), execer("/bin/y", outB))
        tickUntil { m.stateOf(b) == ProcessState.WAITING_HOST && h.scheduler.programs.loadingCount == 2 }
        m.lock.withLockValue { m.killLocked(b, KillSignal.KILL) }
        tickUntil("止まらない") { m.stateOf(b).isTerminal }
        // 待ち行列にあった /bin/y の読み込みは外れる
        eventually { h.scheduler.programs.loadingCount == 1 }
        gate.countDown()
        tickUntil { m.stateOf(a).isTerminal }
        eventually { h.scheduler.programs.loadingCount == 0 }
        assertEquals(1L, h.scheduler.programs.loads.get())
        assertEquals(1, loading.size)
        m.stop()
        m.awaitTerminationOrFail()
    }
    @Test
    fun `持ち主の台が止まったら相乗りされた読み込みは数から外れ、次の起動のinitが通る`() = env {
        val limit = ProgramCache.DEFAULT_MAX_PENDING_PER_OWNER
        val programs = h.scheduler.programs
        val host = FailureHost()
        val disk = initDisk(exe(exitingInit()))
        h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "d") BootVolume(disk, readOnly = false) else null }
        val a = h.machine(fuelPerTick = 1_000_000, host = host)
        val b = h.machine(fuelPerTick = 1_000_000)
        val files = (0 until limit).map { "/bin/p$it" to exe() }
        a.mountRoot(*files.toTypedArray())
        b.mountRoot(*files.toTypedArray())
        // 台 A が上限まで積み、台 B が同じものを exec して全部に相乗りする
        val pidsA = files.map { (path, _) -> a.spawnTest(h.program(emptyModule()), execer(path, AtomicReference())) }
        // 数は、読み込みが始まる前にもそろう。始まる前に A を止めると、1 本目も B の数に移る（#1419）
        tickUntil { loading.size == 1 && programs.pendingOf(a.id) == limit && pidsA.all { a.stateOf(it) == ProcessState.WAITING_HOST } }
        val outsB = files.map { AtomicReference<Any>() }
        val pidsB = files.mapIndexed { i, (path, _) -> b.spawnTest(h.program(emptyModule()), execer(path, outsB[i])) }
        tickUntil { pidsB.all { b.stateOf(it) == ProcessState.WAITING_HOST } }
        assertEquals(limit, programs.loadingCount)
        assertEquals(0, programs.pendingOf(b.id))
        // 台 A を止める。A の数は 0 に戻り、始まっていない分は B の数に移る（読み込み中の 1 つは誰の数にも入れない）
        a.stop()
        tickUntil("A の数が戻らない") { a.state == MachineState.STOPPED && programs.pendingOf(a.id) == 0 }
        assertEquals(limit - 1, programs.pendingOf(b.id))
        assertEquals(limit, programs.loadingCount)
        // 次の起動の init は AGAIN にならずに待ち行列に入る
        assertTrue(a.boot(BootConfig.builder().bootDisks(listOf("d")).build()))
        tickUntil("init の読み込みが積まれない") { programs.pendingOf(a.id) == 1 }
        gate.countDown()
        tickUntil { !a.isBooting && pidsB.all { b.stateOf(it).isTerminal } }
        // 起動の失敗の通知は tick() で配られる
        repeat(5) { h.scheduler.tick() }
        assertEquals(emptyList<Pair<BootFailure, String>>(), host.failures.toList())
        assertTrue(outsB.all { it.get() is Int }, outsB.toString())
        eventually { programs.loadingCount == 0 }
        assertEquals(0, programs.pendingOf(b.id))
        a.stop()
        b.stop()
        a.awaitTerminationOrFail()
        b.awaitTerminationOrFail()
    }

    @Test
    fun `覚えた読み込みの失敗は、別の台のexecでも読み込み直さずにNOEXEC`() = env {
        gate.countDown()
        val bad = exe(register = false)
        val first = h.machine(fuelPerTick = 1_000_000)
        val second = h.machine(fuelPerTick = 1_000_000)
        first.mountRoot("/bin/bad" to bad)
        second.mountRoot("/bin/bad" to bad)
        for (m in listOf(first, second)) {
            val out = AtomicReference<Any>()
            val pid = m.spawnTest(h.program(emptyModule()), execer("/bin/bad", out))
            tickUntil { m.stateOf(pid).isTerminal }
            assertEquals(Errno.NOEXEC, (out.get() as FsException).errno)
        }
        // 2 回目は覚えた失敗を返し、読み込まない
        assertEquals(1L, h.scheduler.programs.loads.get())
        assertEquals(1, loading.size)
        first.stop()
        second.stop()
        first.awaitTerminationOrFail()
        second.awaitTerminationOrFail()
    }

    @Test
    fun `台の読み込みが上限に達していたら起動のinitはAGAINで失敗し、空けばまた起動できる`() = env {
        val limit = ProgramCache.DEFAULT_MAX_PENDING_PER_OWNER
        val programs = h.scheduler.programs
        val host = FailureHost()
        val disk = initDisk(exe(exitingInit()))
        h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "d") BootVolume(disk, readOnly = false) else null }
        val m = h.machine(host = host)
        // この台の読み込みが上限まで残っている（読み込みはゲートで止まり、失敗で終わる）
        val held = (0 until limit).map { i ->
            programs.load(m.id, "held-$i".toByteArray(), true, emptySet()) { gate.await(); throw WasmLoadException("held") }
        }
        assertEquals(limit, programs.pendingOf(m.id))
        assertTrue(m.boot(BootConfig.builder().bootDisks(listOf("d")).build()))
        tickUntil("起動が失敗しない") { host.failures.isNotEmpty() }
        assertEquals(1, host.failures.size, host.failures.toString())
        assertEquals(BootFailure.INIT_START_FAILED, host.failures[0].first)
        assertTrue(host.failures[0].second.contains("多すぎる"), host.failures.toString())
        assertEquals(MachineState.STOPPED, m.state)
        assertEquals(0, m.bootCancelSignal.numberOfDependents, "取り消しの登録が残っている")
        // 読み込みが終われば数が空き、また起動できる
        gate.countDown()
        held.forEach { f -> runCatching { f.get() } }
        eventually { programs.pendingOf(m.id) == 0 }
        host.failures.clear()
        assertTrue(m.boot(BootConfig.builder().bootDisks(listOf("d")).build()))
        tickUntil { !m.isBooting }
        repeat(5) { h.scheduler.tick() }
        assertEquals(emptyList<Pair<BootFailure, String>>(), host.failures.toList())
        m.stop()
        m.awaitTerminationOrFail()
    }

    @Test
    fun `起動に成功したら、initの読み込みの取り消しの登録は外れる`() = env {
        val host = FailureHost()
        // 終わらない init（動いている間も登録が残らないことを見る）
        val running = FakeModule.builder().fuelMetered().export("_start", VOID) { ctx, _ ->
            while (true) {
                ctx.step(1)
                Thread.sleep(1)
            }
            @Suppress("UNREACHABLE_CODE")
            LongArray(0)
        }.build()
        val disk = initDisk(exe(running))
        h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "d") BootVolume(disk, readOnly = false) else null }
        val m = h.machine(fuelPerTick = 1_000_000, host = host)
        assertTrue(m.boot(BootConfig.builder().bootDisks(listOf("d")).build()))
        // 読み込みを待つ間は、取り消しの登録が付いている
        eventually { loading.isNotEmpty() && m.bootCancelSignal.numberOfDependents == 1 }
        gate.countDown()
        // RUNNING → 印を下ろす → 取り消しの登録を外す、の順なので、ロックなしで読むときは、その順に読んで全部そろうまで待つ（#625）
        tickUntil("起動しない") { m.state == MachineState.RUNNING && !m.isBooting && m.bootCancelSignal.isDone }
        assertEquals(0, m.bootCancelSignal.numberOfDependents, "取り消しの登録が残っている")
        assertTrue(m.bootCancelSignal.isDone)
        // 登録は何もしない（起動を終え直さない・失敗を知らせない）
        repeat(5) { h.scheduler.tick() }
        assertEquals(MachineState.RUNNING, m.state)
        assertEquals(emptyList<Pair<BootFailure, String>>(), host.failures.toList())
        m.stop()
        m.awaitTerminationOrFail()
    }

    @Test
    fun `読み込みの後にinitを作れず起動に失敗したら、取り消しの登録は外れ、失敗は1回だけ知らせる`() = env {
        val host = FailureHost()
        val disk = initDisk(exe(register = false))
        h.scheduler.hooks.bootVolumes = BootVolumeOpener { id -> if (id == "d") BootVolume(disk, readOnly = false) else null }
        val m = h.machine(host = host)
        assertTrue(m.boot(BootConfig.builder().bootDisks(listOf("d")).build()))
        eventually { loading.isNotEmpty() && m.bootCancelSignal.numberOfDependents == 1 }
        gate.countDown()
        tickUntil("起動が失敗しない") { host.failures.isNotEmpty() }
        assertFalse(m.isBooting)
        assertEquals(MachineState.STOPPED, m.state)
        assertEquals(0, m.bootCancelSignal.numberOfDependents, "取り消しの登録が残っている")
        repeat(5) { h.scheduler.tick() }
        assertEquals(1, host.failures.size, host.failures.toString())
        assertEquals(BootFailure.INIT_NOT_EXECUTABLE, host.failures[0].first)
    }
}
