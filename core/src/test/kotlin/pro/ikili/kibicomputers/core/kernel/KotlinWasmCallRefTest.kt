package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.fd.StdioSource
import pro.ikili.kibicomputers.core.kernel.fd.StdioSpec
import pro.ikili.kibicomputers.core.kernel.io.ByteStream
import pro.ikili.kibicomputers.core.kernel.obj.HandleRights
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.SpawnOptions
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.WasmAsync
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.validation.ModuleLimits
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import java.security.MessageDigest
import java.time.Duration
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/**
 * Kotlin/Wasm（2.4.21 の `wasmWasi`）の実物の、入出力を仮想呼び出しの中でするプログラム（#1090。ソースは `poc/gc-languages/kotlin-wasm-io/`、
 * 作り方と SHA-256 は素材の隣の README.md）を、`exec` の経路（燃料の挿入 → 待機点への変換）で動かす。
 *
 * 標準入力の読み込み（fd_read）を interface のメソッドの中から、標準出力（println）を open のメソッドとラムダの中から、`call_ref` で呼ぶ。
 * #1090 の前は、止まりうる `call_ref` を断る（#923）ので `exec` が `NOEXEC` だった。
 */
class KotlinWasmCallRefTest {
    private val limit = Duration.ofSeconds(180)

    private class Fixture(val name: String, val sha256: String)

    private val production = Fixture("callref-io-production.wasm", "e8cb103e541dfeb876494e90907b2007f175df60eb012691c772735ba18b5c75")
    private val optimized = Fixture("callref-io-optimized.wasm", "6b85c0979231c649e718627394aa991c23bd29bf3bb4417b8373570c3aca0b5f")

    private fun bytes(f: Fixture): ByteArray {
        val b = javaClass.getResourceAsStream("/kibicomputers/realwasm/kotlin-wasm/${f.name}")!!.use { it.readBytes() }
        // README.md に書いた素材と同じもの（作り直したら、README.md とこの値を一緒に直す）
        val hash = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        assertTrue(hash == f.sha256, "${f.name} の SHA-256 が README.md と違う: $hash")
        return b
    }

    /** 入力 `numbered`・`hello`・空の行・`world wide web` に対する出力（ソースの main を手でたどったもの） */
    private val expected = listOf(
        "hook: mode=numbered",
        "1: [alpha]",
        "2: ",
        "hook: ",
        "3: ateb",
        "hook: ateb",
        "4: [hello]",
        "5: [world wide ...",
        "done: out=5 log=4 last=[world wide ...",
    ).joinToString("") { "$it\n" }

    @Test
    fun `Kotlin_Wasmの仮想呼び出しの中で入出力を待つプログラムは、燃料切れも待ち点にして読み込める`() {
        for (f in listOf(production, optimized)) {
            val program = Program.loadMetered(EndiveRuntime(), bytes(f), ModuleLimits.DEFAULT, WasiP1.WAIT_IMPORTS)
            assertTrue(program.module.isAsyncified, f.name)
            assertTrue(program.fuelYield, "${f.name}: ${program.fuelYieldRejection}")
            assertNull(program.fuelYieldRejection, f.name)
        }
    }

    @Test
    fun `Kotlin_Wasmの仮想呼び出しの中でfd_readを待って続きを動かし、出力が合う`() = timeout(limit) {
        for (f in listOf(production, optimized)) {
            // 1 tick の燃料を小さくした回は、仮想呼び出しの中からの燃料切れの巻き戻しも通る
            for (fuelPerTick in listOf(10_000_000L, 3_000L)) {
                assertEquals(expected, run(bytes(f), fuelPerTick, "${f.name} fuel=$fuelPerTick"), "${f.name} fuel=$fuelPerTick")
            }
        }
    }

    /** [command] を `exec` で動かし、仮想呼び出しの中で入力を待つところで確かめてから、残りの入力を渡して終わるまで動かし、標準出力を返す */
    private fun run(command: ByteArray, fuelPerTick: Long, label: String): String = Harness(execRuntime = EndiveRuntime()).use { h ->
        val m = h.machine(fuelPerTick = fuelPerTick)
        m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
        val file = m.vfs.open(VfsPath.parse("/kio"), OpenOptions(read = true, write = true, create = true, truncate = true))
        m.vfs.write(file, command, 0, command.size)
        val (input, output) = m.lock.withLockValue {
            ByteStream(4096).also { m.kernel.objects.add(it) }.id to ByteStream(64 * 1024).also { m.kernel.objects.add(it) }.id
        }
        val out = StringBuilder()
        fun drain(): String {
            m.lock.withLockValue {
                val s = m.kernel.objects[output] as ByteStream
                val buf = ByteArray(s.available)
                s.read(buf, 0, buf.size, m.wakeSink)
                out.append(String(buf, Charsets.UTF_8))
            }
            return out.toString()
        }
        fun send(text: String) = m.lock.withLockValue {
            val b = text.toByteArray()
            (m.kernel.objects[input] as ByteStream).write(b, 0, b.size, m.wakeSink)
            Unit
        }
        val stdio = StdioSpec(StdioSource.Object(input, HandleRights.READ), StdioSource.Object(output, HandleRights.WRITE), StdioSource.Closed)
        val pid = m.exec("/kio", KernelDrivers.DEFAULT, SpawnOptions(args = listOf("kio"), stdio = stdio))
        val process = { m.lock.withLockValue { m.kernel.processes[pid]!! } }
        assertEquals(ProcessKind.WAIT_POINT, process().kind, label)
        // 1 行目（モード）は main から直接読む
        eventually(60_000, "$label: 入力を待たない: ${drain()}") {
            h.scheduler.tick()
            m.stateOf(pid) == ProcessState.WAITING_EVENT && m.isAtWaitPoint
        }
        send("numbered\n")
        // ListSource の行を書いたあと、SkipBlank → StdinSource の仮想呼び出しの中で fd_read を待つ
        eventually(60_000, "$label: 仮想呼び出しの中で待たない: ${drain()}") {
            h.scheduler.tick()
            drain().contains("hook: ateb\n") && m.stateOf(pid) == ProcessState.WAITING_EVENT && m.isAtWaitPoint
        }
        assertTrue(h.scheduler.dedicatedThreads.isEmpty(), "$label: 専用スレッドがある")
        val stackSize = m.lock.withLockValue { process().asyncStack!!.size }
        assertTrue(stackSize > 0, "$label: 退避した値がない")
        // Kotlin/Wasm のモジュールは GC の参照の可変のグローバルを持つので、待ち点でも保存できない（ADR 0082）。写しの中でだけ殺す
        val copy = m.captureCopy(pro.ikili.kibicomputers.core.persist.CapturePolicy.KILL_TRANSIENT)!!
        assertTrue(pid in copy.killedPids, "$label: 写しの中で殺していない")
        send("hello\n\nworld wide web\n")
        m.lock.withLockValue { (m.kernel.objects[input] as ByteStream).closeWrite(m.wakeSink) }
        eventually(60_000, "$label: 終わらない: ${drain()}") {
            h.scheduler.tick()
            drain()
            m.stateOf(pid).isTerminal
        }
        assertEquals(ProcessState.EXITED, m.stateOf(pid), "$label: ${m.rt(pid).lastError}")
        assertEquals(0, process().exitCode, label)
        drain()
    }

    @Test
    fun `仮想呼び出しの先の関数の参照を待ち点をまたいで持つので、変換の出力に関数の参照の退避のimportが付く`() {
        for (f in listOf(production, optimized)) {
            val out = pro.ikili.kibicomputers.core.runtime.Instrumentation.applyDetailed(bytes(f), WasiP1.WAIT_IMPORTS).bytes
            val parsed = run.endive.wasm.Parser.parse(out)
            val names = (0 until parsed.importSection().importCount()).map { parsed.importSection().getImport(it).name() }
            assertTrue(WasmAsync.PUSH_FUNC in names && WasmAsync.POP_FUNC in names, "${f.name}: $names")
            // production には待ち点をまたいで exnref を持つ関数があるので、例外の参照の退避の import も付く（#1174 の調べ。#1174 の前は、null でない
            // exnref を持ったまま燃料切れで巻き戻すと trap しうる形だった。上の実行（段1）は、この import で動いている）。optimized にはない
            val exn = WasmAsync.PUSH_EXN in names && WasmAsync.POP_EXN in names
            assertEquals(f === production, exn, "${f.name}: $names")
        }
    }
}
