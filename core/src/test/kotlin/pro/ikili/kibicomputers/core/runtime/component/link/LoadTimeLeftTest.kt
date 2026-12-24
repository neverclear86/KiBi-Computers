package pro.ikili.kibicomputers.core.runtime.component.link

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.runtime.WasmLoadTimeoutException
import pro.ikili.kibicomputers.core.runtime.WasmModule
import pro.ikili.kibicomputers.core.runtime.WasmModuleShape
import pro.ikili.kibicomputers.core.runtime.WasmRuntime
import pro.ikili.kibicomputers.core.runtime.component.ComponentLimits
import pro.ikili.kibicomputers.core.runtime.validation.LoadDeadline
import pro.ikili.kibicomputers.core.runtime.validation.ModuleLimits

/**
 * 読み込みの時間の上限の残りを、ランタイムに渡す（#446。Endive のコンパイルのやり直しを、その残りに収める）。
 * コンポーネントは、残りをまだ読み込んでいない core モジュールで等分して渡す。
 * 時間の上限は、ランタイムに渡す直前に確かめ、渡した後は超えても結果を使う（#1214）
 */
class LoadTimeLeftTest {
    /** 渡された残りを覚えるランタイム。[burnNanos] なら、読み込みのたびにこのスレッドの時間（[LoadDeadline] の時計）をそれだけ使い切る */
    private class RecordingRuntime(private val inner: WasmRuntime = LinkTesting.runtime, private val burnNanos: Long = 0) : WasmRuntime {
        val timeLefts = ArrayList<Long>()
        override val name: String get() = "recording-" + inner.name

        override fun load(bytes: ByteArray): WasmModule = throw AssertionError("残りを渡さずに読み込んだ")

        override fun load(bytes: ByteArray, timeLeftNanos: Long): WasmModule {
            timeLefts += timeLeftNanos
            // 上限は CPU 時間で測るので、眠るのではなく CPU を使う
            if (burnNanos > 0) LoadDeadline(burnNanos).let { while (it.remainingNanos >= 0) Thread.onSpinWait() }
            return inner.load(bytes, timeLeftNanos)
        }

        override fun describe(bytes: ByteArray): WasmModuleShape = inner.describe(bytes)
    }

    /** core モジュールが 2 つのコンポーネント */
    private val twoModules = """
        (component
          (core module ${'$'}a (func (export "f") (result i32) (i32.const 1)))
          (core module ${'$'}b
            (import "a" "f" (func ${'$'}f (result i32)))
            (func (export "g") (result i32) (call ${'$'}f)))
          (core instance ${'$'}ia (instantiate ${'$'}a))
          (core instance ${'$'}ib (instantiate ${'$'}b (with "a" (instance ${'$'}ia))))
          (func (export "g") (result u32) (canon lift (core func ${'$'}ib "g")))
        )
    """.trimIndent()

    private val oneFunction: ByteArray by lazy { LinkTesting.wat("(module (func (export \"f\") (result i32) (i32.const 1)))") }

    /** 途中の段（小さいモジュールなので数 ms）では届かない、短い上限 */
    private val shortLimit = ModuleLimits(timeLimitNanos = 1_000_000_000)

    private fun loadComponent(runtime: WasmRuntime, bytes: ByteArray, limits: ModuleLimits = ModuleLimits.DEFAULT): ComponentProgram =
        ComponentProgram.load(runtime, bytes, ComponentHost.NONE, limits = ComponentLimits(moduleLimits = limits))

    @Test
    fun `コンポーネントは、時間の上限の残りを core モジュールで等分して渡す`() {
        val runtime = RecordingRuntime()
        LinkTesting.load(twoModules, runtime = runtime)
        val limit = ModuleLimits.DEFAULT_TIME_LIMIT_NANOS
        assertEquals(2, runtime.timeLefts.size, "${runtime.timeLefts}")
        val (first, second) = runtime.timeLefts
        // 1つ目は残りの半分（2 つで等分）、2つ目は残りのすべて
        assertTrue(first in 1..limit / 2, "$first")
        assertTrue(second in (first + 1)..limit, "$first, $second")
    }

    @Test
    fun `p1 のモジュールは、時間の上限の残りを渡す`() {
        val bytes = oneFunction
        val limited = RecordingRuntime()
        Program.loadMetered(limited, bytes, ModuleLimits.DEFAULT)
        Program.load(limited, bytes, ModuleLimits.DEFAULT)
        assertEquals(2, limited.timeLefts.size)
        assertTrue(limited.timeLefts.all { it in 1..ModuleLimits.DEFAULT_TIME_LIMIT_NANOS }, "${limited.timeLefts}")
        // 上限がなければ、残りは無限
        val unlimited = RecordingRuntime()
        Program.load(unlimited, bytes)
        assertEquals(listOf(Long.MAX_VALUE), unlimited.timeLefts)
    }

    @Test
    fun `ランタイムの読み込みの中で時間の上限を超えても、できた結果を使う`() {
        Program.loadMetered(LinkTesting.runtime, oneFunction, ModuleLimits.DEFAULT) // 初回のクラスの読み込みを、短い上限に数えない
        val runtime = RecordingRuntime(burnNanos = shortLimit.timeLimitNanos)
        Program.load(runtime, oneFunction, shortLimit)
        Program.loadMetered(runtime, oneFunction, shortLimit)
        assertEquals(2, runtime.timeLefts.size)
    }

    @Test
    fun `コンポーネントは、最後の core モジュールの中で時間の上限を超えても成功する`() {
        val oneModule = LinkTesting.wat(
            """
            (component
              (core module ${'$'}a (func (export "f") (result i32) (i32.const 1)))
              (core instance ${'$'}ia (instantiate ${'$'}a))
              (func (export "f") (result u32) (canon lift (core func ${'$'}ia "f")))
            )
            """.trimIndent(),
        )
        loadComponent(LinkTesting.runtime, oneModule) // 初回のクラスの読み込みを、短い上限に数えない
        val runtime = RecordingRuntime(burnNanos = shortLimit.timeLimitNanos)
        loadComponent(runtime, oneModule, shortLimit)
        assertEquals(1, runtime.timeLefts.size)
    }

    @Test
    fun `コンポーネントは、次の core モジュールの前に時間の上限を超えていれば、読み込まずに断る`() {
        val bytes = LinkTesting.wat(twoModules)
        loadComponent(LinkTesting.runtime, bytes) // 初回のクラスの読み込みを、短い上限に数えない
        val runtime = RecordingRuntime(burnNanos = shortLimit.timeLimitNanos)
        assertThrows<WasmLoadTimeoutException> { loadComponent(runtime, bytes, shortLimit) }
        assertEquals(1, runtime.timeLefts.size, "2 つ目のモジュールも読み込んだ")
    }

    @Test
    fun `p1 のモジュールは、時間の上限を超えていれば、ランタイムに渡さずに断る`() {
        // 途中の段だけで、CPU 時間の時計の刻み（Windows では約 16 ms）より長くかかる大きさのモジュールで確かめる
        val lua = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")).use { it.readBytes() }
        val runtime = RecordingRuntime()
        val limits = ModuleLimits(timeLimitNanos = 1)
        assertThrows<WasmLoadTimeoutException> { Program.load(runtime, lua, limits) }
        assertThrows<WasmLoadTimeoutException> { Program.loadMetered(runtime, lua, limits) }
        assertEquals(0, runtime.timeLefts.size, "上限を超えた後にランタイムに渡した")
    }
}
