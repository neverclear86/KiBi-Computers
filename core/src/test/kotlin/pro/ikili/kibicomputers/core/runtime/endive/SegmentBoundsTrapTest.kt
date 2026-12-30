package pro.ikili.kibicomputers.core.runtime.endive

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.runtime.WasmFunctionType
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool

/**
 * 表・メモリ・セグメントの範囲の外（符号付きで負になるオフセット・長さ、桁あふれする和）が、JVM の例外を漏らさずトラップになる（#1305）。
 * `EndiveRuntime` は、漏れた `IndexOutOfBoundsException` をトラップに変えない（前は GC の配列の命令のために変えていた。#1003）ので、
 * 残る命令でここが漏れないことを、コンパイルありとインタプリタだけ、計測ありとなしで確かめる
 */
class SegmentBoundsTrapTest {
    private val runtimes = listOf("コンパイルあり" to EndiveRuntime(), "インタプリタだけ" to EndiveRuntime(compile = false))

    private val config = WasmInstanceConfig.builder().fuel(1L shl 50, null).build()

    @Test
    fun `範囲の外のオフセットと長さは、どの命令でもトラップになる`() {
        val three = "(param i32 i32 i32)"
        val args = "(local.get 0) (local.get 1) (local.get 2)"
        val wasm = WitTool.wat(
            """
            (module
              (memory 1)
              (table 10 funcref)
              (table 10 externref)
              (data "0123456789")
              (elem func 0 0 0 0 0 0 0 0 0 0)
              (func)
              (func (export "table.init") $three (table.init 0 0 $args))
              (func (export "table.copy") $three (table.copy 0 0 $args))
              (func (export "table.copy externref") $three (table.copy 1 1 $args))
              (func (export "table.fill") $three (table.fill 0 (local.get 0) (ref.null func) (local.get 2)))
              (func (export "table.fill externref") $three (table.fill 1 (local.get 0) (ref.null extern) (local.get 2)))
              (func (export "table.get") $three (drop (table.get 0 (local.get 0))))
              (func (export "table.set") $three (table.set 0 (local.get 0) (ref.null func)))
              (func (export "call_indirect") $three (call_indirect (local.get 0)))
              (func (export "memory.init") $three (memory.init 0 $args))
              (func (export "memory.copy") $three (memory.copy $args))
              (func (export "memory.fill") $three (memory.fill $args)))
            """.trimIndent(),
        )
        val min = Int.MIN_VALUE.toLong()
        val max = Int.MAX_VALUE.toLong()
        val destinations = listOf(listOf(-1L, 0L, 2L), listOf(min, 0L, 2L), listOf(max, 0L, 2L), listOf(-1L, 0L, 1L))
        val sources = listOf(listOf(0L, -1L, 2L), listOf(0L, min, 2L), listOf(0L, max, 2L))
        val lengths = listOf(listOf(0L, 0L, -1L), listOf(1L, 1L, max), listOf(0L, 0L, min))
        val cases = mapOf(
            "table.init" to destinations + sources + lengths,
            "table.copy" to destinations + sources + lengths,
            "table.copy externref" to destinations + sources + lengths,
            "table.fill" to destinations + lengths,
            // 長さが 2^31 以上のものは、Endive 1.3.1 が何も書かずに成功する（JVM の例外は漏れない。燃料は長さの分だけ引く。上流の誤り。#1452）
            "table.fill externref" to destinations + listOf(listOf(1L, 0L, max)),
            "table.get" to destinations,
            "table.set" to destinations,
            "call_indirect" to destinations,
            "memory.init" to destinations + sources + lengths,
            "memory.copy" to destinations + sources + lengths,
            "memory.fill" to destinations + lengths,
        )
        val bad = ArrayList<String>()
        for ((name, runtime) in runtimes) {
            for ((kind, bytes) in listOf("計測なし" to wasm, "計測あり" to FuelInjector.inject(wasm).bytes)) {
                val module = runtime.load(bytes)
                for ((function, arguments) in cases) {
                    for (a in arguments) {
                        module.instantiate(config).use { instance ->
                            val thrown = runCatching { instance.call(function, *a.toLongArray()) }.exceptionOrNull()
                            if (thrown !is WasmTrapException) bad += "$name・$kind $function$a: $thrown"
                        }
                    }
                }
            }
        }
        assertEquals(emptyList<String>(), bad)
    }

    @Test
    fun `ホストの関数が投げたIndexOutOfBoundsExceptionは、トラップに変えずにそのまま投げる`() {
        val bytes = WitTool.wat("(module (import \"host\" \"f\" (func)) (func (export \"run\") (call 0)))")
        for ((name, runtime) in runtimes) {
            val original = ArrayIndexOutOfBoundsException("ホストの不具合")
            val host = WasmInstanceConfig.builder().hostFunction("host", "f", WasmFunctionType.of(emptyList(), emptyList())) { _, _ -> throw original }.build()
            runtime.load(bytes).instantiate(host).use { assertSame(original, runCatching { it.call("run") }.exceptionOrNull(), name) }
        }
    }
}
