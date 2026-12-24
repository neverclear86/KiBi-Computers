package pro.ikili.kibicomputers.core.runtime.component.link

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pro.ikili.kibicomputers.core.runtime.HostCost
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmTrapKind
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonType
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonValue
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting.fn
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting.host
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting.instantiate
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting.load
import pro.ikili.kibicomputers.core.runtime.component.link.LinkTesting.u32

/** コンポーネントの間で渡す値の予約（#1269）を、いつ取り、いつ返すか。カーネルを通さず、[LinkEnv] の口で数える */
class ComponentHoldTest {
    private val d = "$"

    /** 予約の合計と、口が呼ばれた回数を数える場所 */
    private class CountingEnv(private val limit: Long = Long.MAX_VALUE) : LinkEnv {
        var held = 0L
        var peak = 0L
        var calls = 0

        override fun tryHold(bytes: Long): Boolean {
            calls++
            if (bytes > limit - held) return false
            held += bytes
            peak = maxOf(peak, held)
            return true
        }

        override fun releaseHold(bytes: Long) {
            calls++
            held -= bytes
        }
    }

    private val env = CountingEnv()

    /** `mark` が呼ばれたときの予約の合計 */
    private val marks = ArrayList<Long>()

    /** `echo` の本体の中での予約の合計 */
    private val inBody = ArrayList<Long>()

    /** `echo` の最初の呼び出しで巻き戻すか */
    private var unwindFirst = false

    private val listU8 = CanonType.ListOf(CanonType.U8)

    private fun host(wait: HostWait = HostWait.NONE) = ComponentHost.of(
        host(
            "test:host/x",
            "echo" to HostFunction(fn(listOf(listU8), CanonType.Result(listU8, null)), HostCost.CALL, wait) { call, args ->
                inBody += env.held
                if (unwindFirst && inBody.size == 1) {
                    call.component.requestUnwind()
                    null
                } else {
                    CanonValue.ok(args[0])
                }
            },
            "mark" to HostFunction(fn(emptyList(), null), HostCost.CALL) { _, _ ->
                marks += env.held
                null
            },
        ),
    )

    /** `run` が [run] を実行するコンポーネント。[realloc] は `echo` の結果を受ける realloc の本体、[tail] は main のモジュールに足す宣言 */
    private fun echoing(run: String, realloc: String = "(i32.const 1048576)", tail: String = "") = """
        (component
          (import "test:host/x" (instance ${d}h
            (export "echo" (func (param "v" (list u8)) (result (result (list u8)))))
            (export "mark" (func))))
          (core module ${d}libc (memory (export "mem") 40)
            (func (export "realloc") (param i32 i32 i32 i32) (result i32) $realloc))
          (core instance ${d}lc (instantiate ${d}libc))
          (core func ${d}echo_l (canon lower (func ${d}h "echo") (memory ${d}lc "mem") (realloc (func ${d}lc "realloc"))))
          (core func ${d}mark_l (canon lower (func ${d}h "mark")))
          (core instance ${d}hi (export "echo" (func ${d}echo_l)) (export "mark" (func ${d}mark_l)))
          (core module ${d}main
            (import "h" "echo" (func ${d}echo (param i32 i32 i32)))
            (import "h" "mark" (func ${d}mark))
            (func ${d}run (export "run") (result i32) $run (i32.const 7))
            $tail)
          (core instance ${d}m (instantiate ${d}main (with "h" (instance ${d}hi))))
          (func (export "run") (result u32) (canon lift (core func ${d}m "run"))))
    """

    private fun echo(bytes: Int) = "(call ${d}echo (i32.const 0) (i32.const $bytes) (i32.const 16))"

    private val mark = "(call ${d}mark)"

    @Test
    fun `64 KiB までの読み書きでは、勘定に一度も触らない`() {
        instantiate(load(echoing(echo(65_536) + echo(65_536)), host()), env).use { c ->
            assertEquals(u32(7), c.call(c.function("run")!!, emptyList()))
        }
        assertEquals(2, inBody.size)
        assertEquals(0, env.calls)
    }

    @Test
    fun `ホストの関数の引数と結果の分は、プロセスが生きている間の次の呼び出しの前に戻る`() {
        instantiate(load(echoing(echo(200_000) + mark + echo(200_000) + mark), host()), env).use { c ->
            assertEquals(u32(7), c.call(c.function("run")!!, emptyList()))
            assertEquals(listOf(0L, 0L), marks)
            // 200,000 + 値 1 つから 64 KiB を引いて、64 KiB 刻みに切り上げ
            assertEquals(listOf(196_608L, 196_608L), inBody)
            assertEquals(196_608L, env.peak, "引数の分を返してから結果の分を取る")
            assertEquals(0L, env.held)
        }
    }

    @Test
    fun `予約できなければメモリ不足のトラップになり、取った分は戻る`() {
        val small = CountingEnv(limit = 100_000)
        instantiate(load(echoing(echo(200_000)), host()), small).use { c ->
            val e = assertThrows<WasmTrapException> { c.call(c.function("run")!!, emptyList()) }
            assertEquals(WasmTrapKind.OUT_OF_MEMORY, e.kind)
            assertEquals(0, inBody.size, "ホストの関数を呼ぶ前に断る")
        }
        assertEquals(0L, small.held)
    }

    @Test
    fun `realloc がトラップしても戻る`() {
        instantiate(load(echoing(echo(200_000), realloc = "unreachable"), host()), env).use { c ->
            assertThrows<WasmTrapException> { c.call(c.function("run")!!, emptyList()) }
        }
        assertTrue(env.peak > 0)
        assertEquals(0L, env.held)
    }

    @Test
    fun `start 関数の中の呼び出しがトラップしても戻る`() {
        val p = load(echoing(echo(200_000), realloc = "unreachable", tail = "(func ${d}s (drop (call ${d}run))) (start ${d}s)"), host())
        assertThrows<WasmTrapException> { instantiate(p, env) }
        assertTrue(env.peak > 0)
        assertEquals(0L, env.held)
    }

    @Test
    fun `巻き戻すと戻り、巻き直しで取り直す`() {
        unwindFirst = true
        val p = load(echoing(echo(200_000)), host(HostWait.UNWIND))
        assertTrue(p.waitPoints, "変換していない: ${p.waitPointRejection}")
        instantiate(p, env).use { c ->
            val run = c.function("run")!!
            c.call(run, emptyList())
            assertTrue(c.unwound, "巻き戻していない")
            assertEquals(0L, env.held, "待っている間は持たない")
            c.beginRewind()
            assertEquals(u32(7), c.call(run, emptyList()))
            assertEquals(listOf(196_608L, 196_608L), inBody)
            assertEquals(0L, env.held)
        }
    }

    @Test
    fun `コンポーネントの間では、引数の分は写し終えたら、結果の分は呼び出しの終わりに返す`() {
        // mark を呼ぶのは、B の f に入った所（引数を写し終えた後）と、A に戻った後。post-return の間も持つことは CanonHeldValuesTest で確かめる
        val text = """
        (component
          (import "test:host/x" (instance ${d}h (export "mark" (func))))
          (alias export ${d}h "mark" (func ${d}mark))
          (core func ${d}mark_l (canon lower (func ${d}mark)))
          (core instance ${d}hi (export "mark" (func ${d}mark_l)))
          (component ${d}B
            (import "mark" (func ${d}mark))
            (core func ${d}mark_l (canon lower (func ${d}mark)))
            (core instance ${d}hi (export "mark" (func ${d}mark_l)))
            (core module ${d}m
              (import "h" "mark" (func ${d}mark))
              (memory (export "mem") 40)
              (func (export "realloc") (param i32 i32 i32 i32) (result i32) (i32.const 1048576))
              (func (export "f") (param i32 i32) (result i32)
                (call ${d}mark)
                (i32.store (i32.const 8) (local.get 0))
                (i32.store (i32.const 12) (local.get 1))
                (i32.const 8)))
            (core instance ${d}i (instantiate ${d}m (with "h" (instance ${d}hi))))
            (func (export "f") (param "v" (list u8)) (result (list u8))
              (canon lift (core func ${d}i "f") (memory ${d}i "mem") (realloc (func ${d}i "realloc")))))
          (instance ${d}b (instantiate ${d}B (with "mark" (func ${d}mark))))
          (core module ${d}libc (memory (export "mem") 40)
            (func (export "realloc") (param i32 i32 i32 i32) (result i32) (i32.const 1048576)))
          (core instance ${d}lc (instantiate ${d}libc))
          (core func ${d}f_l (canon lower (func ${d}b "f") (memory ${d}lc "mem") (realloc (func ${d}lc "realloc"))))
          (core instance ${d}bi (export "f" (func ${d}f_l)))
          (core module ${d}main
            (import "h" "mark" (func ${d}mark))
            (import "b" "f" (func ${d}f (param i32 i32 i32)))
            (func (export "run") (result i32)
              (call ${d}f (i32.const 0) (i32.const 200000) (i32.const 16))
              (call ${d}mark)
              (i32.const 7)))
          (core instance ${d}m (instantiate ${d}main (with "h" (instance ${d}hi)) (with "b" (instance ${d}bi))))
          (func (export "run") (result u32) (canon lift (core func ${d}m "run"))))
        """
        instantiate(load(text, host()), env).use { c ->
            assertEquals(u32(7), c.call(c.function("run")!!, emptyList()))
            assertEquals(listOf(0L, 0L), marks, "callee が動いている間と、呼び出しの後")
            assertEquals(4, env.calls, "引数と結果で 1 回ずつ取って返す")
            assertEquals(196_608L, env.peak)
        }
    }
}
