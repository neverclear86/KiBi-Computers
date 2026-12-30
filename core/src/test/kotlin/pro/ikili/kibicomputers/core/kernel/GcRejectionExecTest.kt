package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.vfs.Errno
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.kernel.vfs.OpenOptions
import pro.ikili.kibicomputers.core.kernel.vfs.TestMemoryFileSystem
import pro.ikili.kibicomputers.core.kernel.vfs.VfsPath
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import java.time.Duration
import pro.ikili.kibicomputers.core.testing.bodyTimeout as timeout

/** WasmGC・型付き関数参照を使う実行ファイルの `exec` が `NOEXEC` になり、対応していないという理由が出ること（#1272） */
class GcRejectionExecTest {
    private val limit = Duration.ofSeconds(120)

    private fun wat(source: String): ByteArray = WitTool.wat(source.replace('%', '$'))

    private fun kotlinWasm(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/kibicomputers/realwasm/kotlin-wasm/$name.wasm")) { "$name.wasm がない" }.use { it.readBytes() }

    /** [command] の `exec` が NOEXEC で、GC・型付き関数参照の理由が [use] になり、プロセスを残さない */
    private fun assertNoexec(command: ByteArray, use: String) = assertNoexecReason(command, "WasmGC・型付き関数参照には対応していない: $use")

    private fun assertNoexecReason(command: ByteArray, reason: String) = timeout(limit) {
        Harness(execRuntime = EndiveRuntime()).use { h ->
            val m = h.machine(fuelPerTick = 10_000_000)
            m.vfs.mount(VfsPath.ROOT, TestMemoryFileSystem(), readOnly = false, source = "test:root")
            val f = m.vfs.open(VfsPath.parse("/cmd"), OpenOptions(read = true, write = true, create = true, truncate = true))
            m.vfs.write(f, command, 0, command.size)
            val e = assertThrows<FsException> { m.exec("/cmd", KernelDrivers.DEFAULT) }
            assertEquals(Errno.NOEXEC, e.errno)
            assertTrue(e.message!!.contains(reason), e.message)
            assertEquals(emptyList<Int>(), m.lock.withLockValue { m.kernel.processes.all().map { it.pid } })
        }
    }

    @Test
    fun `Kotlin_Wasmの実物`() {
        for (name in listOf("callref-io-production", "callref-io-optimized")) assertNoexec(kotlinWasm(name), "型 ")
    }

    @Test
    fun `ほかのインスタンスの表から取り出した参照をcall_refで呼ぶコンポーネント（#1170）`() = assertNoexec(
        wat(
            """
            (component
              (core module %Shim
                (func %two (result i32) (i32.const 2))
                (table (export "tbl") 1 1 funcref)
                (elem (i32.const 0) func %two))
              (core module %Main
                (type %t (func (result i32)))
                (import "shim" "tbl" (table %tbl 1 1 funcref))
                (func (export "run") (result i32)
                  (i32.add (i32.const 40) (call_ref %t (ref.cast (ref %t) (table.get %tbl (i32.const 0)))))))
              (core instance %shim (instantiate %Shim))
              (core instance %main (instantiate %Main (with "shim" (instance %shim)))))
            """,
        ),
        "関数の本体 0: 命令 CAST_TEST",
    )

    @Test
    fun `具体的な型を引数に持つ関数の型で、ほかのインスタンスの表をcall_indirectするコンポーネント（#1175）`() = assertNoexec(
        wat(
            """
            (component
              (core module %Callee
                (type %a (func))
                (type %f (func (param (ref null %a))))
                (func %g (type %f))
                (table (export "tbl") 1 1 funcref)
                (elem (i32.const 0) func %g))
              (core module %Caller
                (type (func (result i64)))
                (type %a (func))
                (type %f (func (param (ref null %a))))
                (import "callee" "tbl" (table 1 1 funcref))
                (func (export "run") (call_indirect (type %f) (ref.null %a) (i32.const 0))))
              (core instance %callee (instantiate %Callee))
              (core instance %caller (instantiate %Caller (with "callee" (instance %callee)))))
            """,
        ),
        "型 1 の関数の型: 型 0 への参照",
    )

    @Test
    fun `範囲の外のarray_fill（#1057）`() = assertNoexec(
        wat(
            """
            (module
              (type %b (array (mut i8)))
              (memory (export "memory") 1)
              (func (export "_start")
                (array.fill %b (array.new_default %b (i32.const 10)) (i32.const -1) (i32.const 7) (i32.const 2))))
            """,
        ),
        "型 0 が array",
    )

    /** 消した変換と勘定の import の名前（#1305）。今は予約した名前でなく、ホストにない import として断る */
    @Test
    fun `GCの勘定に使っていたimportの名前`() {
        for ((name, type) in listOf("gc_alloc" to "(param i64) (result i64)", "async_rewind_cost" to "(param i64)")) {
            assertNoexecReason(
                wat("(module (import \"kibi\" \"$name\" (func $type)) (memory (export \"memory\") 1) (func (export \"_start\")))"),
                "kibi.$name",
            )
        }
    }
}
