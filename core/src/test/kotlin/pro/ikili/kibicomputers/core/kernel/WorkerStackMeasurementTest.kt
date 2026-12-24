package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import pro.ikili.kibicomputers.core.kernel.fd.StdioSource
import pro.ikili.kibicomputers.core.kernel.fd.StdioSpec
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.process.StepResult
import pro.ikili.kibicomputers.core.kernel.vfs.ImageFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.WasmBinary
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonValue
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentHost
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting.call
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.p2.P2Testing
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory

/**
 * ワーカーのスタック（`SchedulerConfig.workerStackBytes`。#1266）の仮の値を決める測定。測るだけで、合否は付けない。
 * `./gradlew :core:workerStackDefaultJdk17Test -Pkibi.workerStack=true` のように動かす（`Xint`・`C1` と、`Jdk21` もある）。
 * 結果は標準出力の「#1266」で始まる行
 */
@EnabledIfSystemProperty(named = "kibi.workerStack", matches = "true")
class WorkerStackMeasurementTest {
    private val jvm = "JDK ${Runtime.version().feature()} ${ManagementFactory.getRuntimeMXBean().inputArguments.filter { it == "-Xint" || "Tiered" in it }}"

    /** 比べる大きさ: 前の値（16 MiB）、既定、1 つ下の候補 */
    private val stacks = listOf(16L shl 20, SchedulerConfig.DEFAULT_WORKER_STACK_BYTES, 4L shl 20)

    private fun out(line: String) = println("#1266 [$jvm] $line")

    private fun config(stack: Long): SchedulerConfig = SchedulerConfig.builder().maxConcurrentMachines(4).workerStackBytes(stack).build()

    private fun Machine.put(path: String, bytes: ByteArray) {
        val f = vfs.open(VfsPath.parse(path), OpenOptions(read = true, write = true, create = true, truncate = true))
        vfs.write(f, bytes, 0, bytes.size)
    }

    // ---- 必要量 ----

    private class Console : MachineHost {
        private val out = ByteArrayOutputStream()

        override fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?) = Unit

        override fun onConsoleOutput(machine: Machine, bytes: ByteArray) = synchronized(out) { out.write(bytes, 0, bytes.size) }

        fun text(): String = synchronized(out) { out.toString(Charsets.UTF_8) }
    }

    /** 測るもの。[run] は、ワーカーのスタックの大きさを受け取って動かし、終わり方と出力を返す（16 MiB のときと同じなら足りている） */
    private class Workload(val name: String, val run: (Long) -> String)

    private val image: ImageFileSystem by lazy { requireNotNull(ImageFileSystem.bundled("os")) { "os.zip がリソースにない" } }

    /** 読み込んだプログラム。`-Xint` では `exec` の読み込みの時間の上限（8 秒）を超えるので、上限なしで直接読む */
    private val programs = HashMap<String, Program>()

    private fun program(path: String, files: Map<String, ByteArray>): Program = programs.getOrPut(path + files.keys) {
        val bytes = files[path] ?: image.stat(VfsPath.parse(path)).let { s -> ByteArray(s.size.toInt()).also { image.read(s.node, 0, it, 0, it.size) } }
        Program.loadExecutable(EndiveRuntime(), bytes, null, metered = true, KernelDrivers.DEFAULT.waitImports, KernelDrivers.COMPONENT_HOST)
    }

    /** 燃料切れの巻き戻し・巻き直しが深い所でも起きるよう、1 tick の燃料は製品の既定（1,000,000）にする */
    private fun command(name: String, args: List<String>, files: Map<String, ByteArray> = emptyMap(), input: List<String> = emptyList()) = Workload(name) { stack ->
        Harness(config(stack), execRuntime = EndiveRuntime()).use { h ->
            val host = Console()
            val m = h.machine(fuelPerTick = 1_000_000, host = host)
            m.vfs.mount(VfsPath.ROOT, image, readOnly = true, source = "disk:image:os")
            for (d in listOf("/home", "/tmp")) m.vfs.mount(VfsPath.parse(d), TestMemoryFileSystem(), readOnly = false, source = "test:$d")
            for ((path, bytes) in files) m.put(path, bytes)
            val program = program(args[0], files)
            val options = SpawnOptions(args = args, env = mapOf("PATH" to "/bin"), cwd = "/home", fds = SpawnOptions.ROOT_PREOPEN)
            val rt = m.rt(m.spawn(program, KernelDrivers.DEFAULT.create(program), options))
            input.forEach { m.offerConsoleInput("$it\n".toByteArray()) }
            eventually(600_000, "$name が終わらない: ${host.text()}") {
                h.scheduler.tick()
                Thread.sleep(1)
                rt.process.state.isTerminal
            }
            repeat(3) { h.scheduler.tick() }
            "${rt.process.state} ${rt.process.exitCode} ${rt.crashReason ?: ""}\n${host.text()}"
        }
    }

    /** Lua の C の呼び出しの上限（`LUAI_MAXCCALLS` = 200）まで重ねる。底で計算して、深い所で燃料を切らす */
    private fun lua(name: String, script: String) =
        command("lua $name", listOf("/bin/lua", "/home/t.lua"), mapOf("/home/t.lua" to ("local function burn() for i = 1, 400000 do end end\n" + script.trimIndent()).toByteArray()))

    private fun sh(name: String, script: String) = command("sh $name", listOf("/bin/sh", "/home/t.sh"), mapOf("/home/t.sh" to (script.trimIndent() + "\n").toByteArray()))

    private fun resource(name: String): ByteArray = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/$name")).use { it.readBytes() }

    /** 深さに仕様上の上限がないものは、[depth] 段で測る（届く深さは [recursionDepths]） */
    private fun mutualRecursion(depth: Int) = Workload("p2 ゲストどうしの相互再帰 $depth 段") { stack ->
        Harness(config(stack)).use { h ->
            val m = h.machine(fuelPerTick = 50_000_000)
            var result = -1
            val program = Program.component(LinkTesting.load(LinkTesting.MUTUAL_RECURSION, ComponentHost.NONE, metered = true))
            val rt = m.spawnRt(program, TestDriver(ProcessKind.WAIT_POINT) { ctx ->
                result = (ctx.component!!.call("run", args = listOf(CanonValue.I32(depth))) as CanonValue.I32).value
                StepResult.Exit(0)
            })
            eventually(600_000, "終わらない") { h.scheduler.tick(); Thread.sleep(1); rt.process.state.isTerminal }
            "${rt.process.state} $result"
        }
    }

    private fun workloads(): List<Workload> {
        val nestedIf = "if true; then ".repeat(100) + "echo deep; " + "fi; ".repeat(100)
        val expansion = "\${x:-".repeat(60) + "deep" + "}".repeat(60)
        val prompt = resource("prompt-wasi.wasm")
        return listOf(
            lua("pcall", "local d = 0 local function f() d = d + 1 local ok, e = pcall(f) if d > 0 then burn() print(d, e) d = -1 end return ok, e end f()"),
            lua("gsub の入れ子", "local d = 0 local function f() d = d + 1 return (('a'):gsub('a', f)) end local ok, e = pcall(f) burn() print(d, ok, e)"),
            lua("gsub の底で計算", "local function f(n) if n == 0 then burn() return 'x' end return (('a'):gsub('a', function() return f(n - 1) end)) end print(pcall(f, 180))"),
            lua("メタメソッド", "local t = setmetatable({}, {__index = function(t, k) if k == 0 then burn() return 0 end return t[k - 1] + 1 end}) print(t[150]) print(pcall(function() return t[1e6] end))"),
            lua("コルーチン", "local function c(n) return coroutine.wrap(function() if n == 0 then burn() return 0 end return c(n - 1) + 1 end)() end print(c(150)) print(pcall(c, 1e6))"),
            lua("パターン", "print(#(('a'):rep(190):match(('a?'):rep(190)))) print(pcall(string.match, ('a'):rep(400), ('a?'):rep(400)))"),
            lua("構文", "print(load('return ' .. ('('):rep(180) .. '1' .. (')'):rep(180))()) print(load(('do '):rep(180) .. ('end '):rep(180))) print(#load('return ' .. ('{'):rep(180) .. ('}'):rep(180))())"),
            lua("GC と比較関数", "for i = 1, 300 do setmetatable({}, {__gc = function() local t = {} for j = 1, 50 do t[j] = {j % 7} end table.sort(t, function(a, b) return a[1] < b[1] end) end}) end collectgarbage() print('ok')"),
            sh("関数の再帰", "f() { f; }; f; echo \$?"),
            sh("関数の中の if の再帰", "f() { if true; then f; fi; }; f; echo \$?"),
            sh("関数と入れ子の構文の再帰", "n=0; f() { n=\$((n + 1)); if true; then while true; do for i in 1; do case x in x) { f; } ;; esac; done; break; done; fi; }; f; echo \$? \$n"),
            // シェルが自分のスタック（線形メモリの 256 KiB）の残りを見て、誤りにして止まる所まで（#514。ShellTest と同じ形）
            sh("eval の入れ子を止まるまで", "f() { " + "eval ".repeat(20) + "f; }; f; echo after \$?"),
            sh("関数の中の {} の 20 重を止まるまで", "f() { eval 'if true; then " + "{ ".repeat(20) + "f; " + "}; ".repeat(20) + "fi'; }; f; echo after \$?"),
            sh("関数の中の if の 20 重を止まるまで", "f() { " + "if true; then ".repeat(20) + "f; " + "fi; ".repeat(20) + "}; f; echo after \$?"),
            // 読みの所で止まると構文の誤りで戻るので、回り続けないように抜ける
            sh("関数の中の while の 20 重を止まるまで", "f() { " + "while true; do ".repeat(20) + "f; " + "break; done; ".repeat(20) + "}; f; echo after \$?"),
            sh("関数の中の for の 20 重を止まるまで", "f() { " + "for i in 1; do ".repeat(20) + "f; " + "done; ".repeat(20) + "}; f; echo after \$?"),
            sh("関数の中の case の 20 重を止まるまで", "f() { " + "case x in x) ".repeat(20) + "f; " + ";; esac; ".repeat(20) + "}; f; echo after \$?"),
            sh("関数の中の && と ! の 20 重を止まるまで", "f() { " + "true && ! { ".repeat(20) + "f; " + "}; ".repeat(20) + "}; f; echo after \$?"),
            sh("関数の中の、並びに 2 つある if の 20 重を止まるまで", "f() { " + ":; if true; then :; ".repeat(20) + "f; " + "fi; ".repeat(20) + "}; f; echo after \$?"),
            sh(". の入れ子を止まるまで", "echo '. /tmp/s' > /tmp/s; . /tmp/s; echo after \$?"),
            sh("( ) の入れ子を止まるまで", "( ".repeat(900) + "echo x" + " )".repeat(900)),
            sh("算術式の括弧を止まるまで", "echo \$((" + "(".repeat(5000) + "1" + ")".repeat(5000) + ")); echo after"),
            sh("算術式の ! を止まるまで", "echo \$((" + "!".repeat(5000) + "1)); echo after"),
            sh("構文の {} を止まるまで", "{ ".repeat(3000) + "echo x; " + "}; ".repeat(3000)),
            sh("コマンド置換を止まるまで", "echo " + "\$(echo ".repeat(5000) + "x" + ")".repeat(5000)),
            sh("\${} の入れ子を止まるまで", "echo " + "\${u:-\"".repeat(5000) + "x" + "\"}".repeat(5000)),
            sh("算術式の代入を止まるまで", "echo \$((" + "x=".repeat(5000) + "1))"),
            sh("算術式の ?: を止まるまで", "echo \$((" + "1?".repeat(5000) + "1" + ":0".repeat(5000) + "))"),
            sh("test の ! を止まるまで", "[ " + "! ".repeat(4000) + "x ]"),
            sh("コマンド置換の入れ子 100 段", "echo " + "\$(echo ".repeat(100) + "x" + ")".repeat(100)),
            sh("コマンド置換の入れ子を動かして止まるまで", "echo " + "\$(echo ".repeat(200) + "x" + ")".repeat(200)),
            sh("コマンド置換の再帰", "f() { if test \$1 -gt 0; then echo \$(f \$((\$1 - 1)))x; fi; }; f 60; echo \$?"),
            sh("入れ子の if", nestedIf),
            sh("入れ子の展開", "echo $expansion \$((" + "(".repeat(60) + "1" + ")".repeat(60) + "))"),
            command("find の深い木", listOf("/bin/sh", "-c", "p=/home/a; for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25 26 27 28 29 30; do mkdir \$p; p=\$p/a; done; find /home/a | wc -l; rm -r /home/a; echo \$?")),
            command("grep・sort・diff", listOf("/bin/sh", "-c", "seq 1 3000 > /tmp/a; sort -r /tmp/a | grep '^[12][0-9]*5\$' | wc -l; seq 2 2900 > /tmp/b; diff /tmp/a /tmp/b | wc -l")),
            command("p1 の C の再帰 100 段の底で入力待ち", listOf("/home/prompt", "deep", "100"), mapOf("/home/prompt" to prompt), listOf("a", "exit")),
            command("p2 hello", listOf("/home/hello"), mapOf("/home/hello" to P2Testing.wrap("hello-wasi"))),
            command("p2 の C の再帰 100 段の底で入力待ち", listOf("/home/prompt", "deep", "100"), mapOf("/home/prompt" to P2Testing.wrap("prompt-wasi")), listOf("a", "exit")),
            mutualRecursion(50),
        )
    }

    /** それぞれが 16 MiB のときと同じ結果になる、最小のワーカーのスタック */
    @Test
    fun `必要なスタック`() {
        val sizes = listOf(256, 384, 512, 640, 768, 1024, 1280, 1536, 2048, 2560, 3072, 4096, 4608, 5120, 6144, 8192, 12288)
        for (w in workloads()) {
            val baseline = w.run(16L shl 20)
            // 揺れ（JIT の進み方で 1 段の大きさが変わる）を見るため、足りた大きさは 3 回続けて足りることを求める
            val need = sizes.firstOrNull { kib -> (1..3).all { w.run(kib * 1024L) == baseline } }
            out("必要なスタック | ${w.name} | ${need ?: "12288 でも足りない"} KiB | ${baseline.replace(Regex("\\s+"), " ").take(160)}")
        }
    }

    // ---- 深い再帰の底で待つスレッド ----

    /** [depth] 段再帰した底の葉の関数で、空の loop を回し続ける（呼ばない `poll_oneoff` で段1 の変換にする） */
    private fun deepModule(depth: Int): ByteArray {
        val i32 = WasmBinary.I32
        val b = WasmBinary()
        val poll = b.importFunc("wasi_snapshot_preview1", "poll_oneoff", listOf(i32, i32, i32, i32), listOf(i32))
        b.memory(1)
        val self = poll + 1
        val rec = b.func(
            listOf(i32),
            listOf(i32),
            WasmBinary.code(0x20, 0, 0x45, 0x04, 0x40, 0x03, 0x40, 0x0C, 0, 0x0B, 0x0B, 0x20, 0, 0x41, 1, 0x6B, 0x10, self, 0x41, 1, 0x6A),
        )
        check(rec == self)
        val body = WasmBinary.code(
            0x41, WasmBinary.sleb(depth.toLong()), 0x10, rec, 0x1A,
            0x41, 0, 0x04, 0x40, 0x41, 0, 0x41, 0, 0x41, 0, 0x41, 0, 0x10, poll, 0x1A, 0x0B,
        )
        b.exportFunc("_start", b.func(emptyList(), emptyList(), body))
        return b.build()
    }

    private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean

    /** ヒープと非ヒープを除いたコミット（バイト） */
    private fun nativeBytes(): Long = ManagementFactory.getMemoryMXBean().let { os.committedVirtualMemorySize - it.heapMemoryUsage.committed - it.nonHeapMemoryUsage.committed }

    private fun young() = ManagementFactory.getGarbageCollectorMXBeans().filter { "Young" in it.name }.let { g -> g.sumOf { it.collectionCount } to g.sumOf { it.collectionTime } }

    @Volatile
    private var sink: Any? = null

    /** ごみを作って若い世代の GC を [count] 回以上起こし、1 回あたりの停止（ms） */
    private fun youngPause(count: Int = 20): Double {
        val (c0, t0) = young()
        while (young().first - c0 < count) sink = ByteArray(256 * 1024)
        val (c1, t1) = young()
        return (t1 - t0).toDouble() / (c1 - c0)
    }

    private class Held(val depth: Int, val nativeBytes: Long, val pause: Double, val pauseAfter: Double)

    /** [machines] 台 x 8 本を [depth] 段の底で待たせて測る。待ちに着く前に終わったものがあれば `null` */
    private fun hold(stack: Long, machines: Int, depth: Int): Held? =
        Harness(config(stack), execRuntime = EndiveRuntime(), workerIdleMillis = 300).use { h ->
            val bytes = deepModule(depth)
            val ms = List(machines) {
                h.machine(fuelPerTick = 1_000_000, maxBlockingProcesses = 8).also { m ->
                    m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
                    m.put("/deep", bytes)
                }
            }
            val closed = StdioSpec(StdioSource.Closed, StdioSource.Closed, StdioSource.Closed)
            val rts = ms.flatMap { m -> List(8) { m.rt(m.exec("/deep", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("deep"), stdio = closed))) } }
            eventually(600_000, "待ちに着かない") {
                h.scheduler.tick()
                Thread.sleep(2)
                rts.any { it.process.state.isTerminal } || ms.all { it.threadHolds == 8 }
            }
            // 枠を取るのは最初に譲ったときなので、どれも底に着くだけの燃料（1 段 40 未満）を受け取るまで進める
            val slices = 3 + depth * 40L / 250_000
            eventually(600_000, "底に着かない") {
                h.scheduler.tick()
                Thread.sleep(2)
                rts.all { it.process.state.isTerminal || it.fuelGrants > slices }
            }
            val ok = rts.none { it.process.state.isTerminal }
            val during = if (ok) youngPause() to nativeBytes() else null
            ms.forEach { it.stop() }
            ms.forEach { it.awaitTerminationOrFail() }
            eventually(60_000, "ワーカーが減らない") { h.scheduler.workers.poolSize == 0 }
            if (during == null) return null
            Thread.sleep(300)
            Held(depth, during.second - nativeBytes(), during.first, youngPause())
        }

    /** [stacks] ごとに、その大きさで届くいちばん深い所に、1 台の枠いっぱい（8 本）と持ち主の枠いっぱい（64 本）を待たせる */
    @Test
    fun `深い再帰の底で待つスレッドのメモリとGCの停止`() {
        hold(16L shl 20, 1, 1_000) // クラスの読み込みと JIT の分を先に済ませる
        for (machines in listOf(1, 8)) {
            for (stack in stacks) {
                val held = generateSequence(400_000) { it * 4 / 5 }.takeWhile { it > 100 }.firstNotNullOf { hold(stack, machines, it) }
                val n = machines * 8
                out(
                    "底で待つ | スタック ${stack shr 10} KiB | $n 本 | 深さ ${held.depth} | 実メモリ ${held.nativeBytes shr 20} MiB（1 本 ${held.nativeBytes / n / 1024} KiB）" +
                        " | 若い世代の GC ${"%.1f".format(held.pause)} ms（止めた後 ${"%.1f".format(held.pauseAfter)} ms）",
                )
            }
        }
    }

    /** 深さに上限のない再帰が届く深さ（5 段刻みの割合で探す） */
    @Test
    fun `届く再帰の深さ`() {
        for (stack in stacks) {
            val p2 = generateSequence(20_000) { it * 9 / 10 }.takeWhile { it > 10 }.firstOrNull { mutualRecursion(it).run(stack).startsWith(ProcessState.EXITED.name) }
            val prompt = resource("prompt-wasi.wasm")
            val c = generateSequence(60_000) { it * 9 / 10 }.takeWhile { it > 10 }.firstOrNull {
                command("deep", listOf("/home/prompt", "deep", "$it"), mapOf("/home/prompt" to prompt), listOf("a", "exit")).run(stack).startsWith("EXITED 0")
            }
            out("届く深さ | スタック ${stack shr 10} KiB | p2 の相互再帰 $p2 段 | p1 の C の再帰（底で入力待ち） $c 段")
        }
    }
}
