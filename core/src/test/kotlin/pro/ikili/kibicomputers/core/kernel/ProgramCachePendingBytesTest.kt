package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.kernel.process.PendingBytesLimits
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.process.ProgramCache
import pro.ikili.kibicomputers.core.kernel.process.ProgramLoadBusyException
import pro.ikili.kibicomputers.core.kernel.sched.FairShareGroup
import pro.ikili.kibicomputers.core.runtime.TestModules
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/**
 * 読み込みを待つ実行ファイルのバイト数の、台・持ち主・全体の上限（#1267）。
 * [tasks] に積まれた読み込みを手で 1 つずつ動かし、始まる前・始まった後を順で作る
 */
class ProgramCachePendingBytesTest {
    private val runtime = EndiveRuntime()
    private val a = FairShareGroup.of(UUID(0, 1))
    private val b = FairShareGroup.of(UUID(0, 2))
    private val tasks = ArrayDeque<Runnable>()

    private fun cache(owner: Long = Long.MAX_VALUE, group: Long = Long.MAX_VALUE, total: Long = Long.MAX_VALUE) = ProgramCache(
        100,
        Long.MAX_VALUE,
        Executor { tasks.addLast(it) },
        pendingBytesLimits = PendingBytesLimits({ owner }, { group }, { total }),
    )

    private fun runAll() {
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
    }

    /** 大きさ [size] で、中身が [n] ごとに 1 バイトだけ違う実行ファイル */
    private fun bytes(n: Int, size: Int = 100): ByteArray = ByteArray(size).also { it[0] = n.toByte() }

    private fun ProgramCache.load(
        owner: Long,
        group: FairShareGroup,
        bytes: ByteArray,
        refusable: Boolean = true,
        loader: (ByteArray) -> Program = { Program.load(runtime, TestModules.ADD) },
    ): CompletableFuture<Program> = load(owner, group, refusable, bytes, true, emptySet(), loader)

    private fun assertBusy(stage: String, future: CompletableFuture<Program>) {
        assertTrue(future.isCompletedExceptionally, "断らない")
        val cause = runCatching { future.get() }.exceptionOrNull()?.cause
        assertTrue(cause is ProgramLoadBusyException && stage in cause.message!!, "$cause")
    }

    private fun ProgramCache.assertEmpty() {
        assertEquals(0L, pendingBytes)
        assertEquals(0, loadingCount)
        assertEquals(0, pendingGroupCount)
        for (owner in 1L..4L) assertEquals(0L, pendingBytesOf(owner))
        for (group in listOf(a, b)) assertEquals(0L, pendingBytesOfGroup(group))
    }

    @Test
    fun `1バイトずつ違うWASMは、台・持ち主・全体の各段の上限で断り、終われば0に戻ってまた受け付ける`() {
        val cache = cache(owner = 250, group = 350, total = 450)
        // 台 1（持ち主 a）: 2 件まで
        assertFalse(cache.load(1, a, bytes(1)).isDone)
        assertFalse(cache.load(1, a, bytes(2)).isDone)
        assertBusy("この台", cache.load(1, a, bytes(3)))
        // 持ち主 a: 3 件まで
        assertFalse(cache.load(2, a, bytes(3)).isDone)
        assertBusy("この持ち主", cache.load(2, a, bytes(4)))
        // 全体: 4 件まで
        assertFalse(cache.load(3, b, bytes(4)).isDone)
        assertBusy("サーバー全体", cache.load(3, b, bytes(5)))
        assertEquals(400L, cache.pendingBytes)
        assertEquals(300L, cache.pendingBytesOfGroup(a))
        assertEquals(200L, cache.pendingBytesOf(1))
        // 相乗りは増やさず、断りもしない
        assertFalse(cache.load(3, b, bytes(1)).isDone)
        assertEquals(400L, cache.pendingBytes)
        // init・復元は、どの段が埋まっていても断らずに数える
        assertFalse(cache.load(1, a, bytes(6), refusable = false).isDone)
        assertEquals(500L, cache.pendingBytes)
        assertEquals(300L, cache.pendingBytesOf(1))
        runAll()
        cache.assertEmpty()
        assertFalse(cache.load(1, a, bytes(7)).isDone)
    }

    @Test
    fun `空の段では上限より大きい1件を許し、ほかの段の判定は飛ばさない`() {
        val cache = cache(owner = 10, group = 50, total = 1_000)
        assertFalse(cache.load(1, a, bytes(1, 900)).isDone)
        // 台 2 は空だが、持ち主 a と全体は空でない
        assertBusy("この持ち主", cache.load(2, a, bytes(2, 1)))
        assertBusy("サーバー全体", cache.load(3, b, bytes(2, 900)))
        assertFalse(cache.load(3, b, bytes(2, 100)).isDone)
        runAll()
        cache.assertEmpty()
    }

    @Test
    fun `始まる前に取り消すと3段とも戻り、相乗りした台が残っていればその台と持ち主へ移す`() {
        val cache = cache(owner = 100, group = 100)
        val alone = cache.load(1, a, bytes(1))
        alone.cancel(false)
        cache.assertEmpty()
        val mine = cache.load(1, a, bytes(2))
        val riding = cache.load(3, b, bytes(2))
        cache.load(3, b, bytes(3))
        mine.cancel(false)
        assertEquals(0L, cache.pendingBytesOf(1))
        assertEquals(0L, cache.pendingBytesOfGroup(a))
        // 移した分は、上限を超えても数える
        assertEquals(200L, cache.pendingBytesOf(3))
        assertEquals(200L, cache.pendingBytesOfGroup(b))
        assertEquals(200L, cache.pendingBytes)
        runAll()
        assertTrue(riding.isDone)
        cache.assertEmpty()
    }

    @Test
    fun `始まった後に取り消すと台と持ち主の分は戻り、全体の分は終わるまで残る`() {
        val cache = cache()
        lateinit var ticket: CompletableFuture<Program>
        var during = -1L
        ticket = cache.load(1, a, bytes(1)) {
            ticket.cancel(false)
            assertEquals(0L, cache.pendingBytesOf(1))
            assertEquals(0L, cache.pendingBytesOfGroup(a))
            during = cache.pendingBytes
            Program.load(runtime, TestModules.ADD)
        }
        runAll()
        assertEquals(100L, during)
        cache.assertEmpty()
    }

    @Test
    fun `読み込みの失敗と、読み込み中のcloseの後も0に戻り、二重に引かない`() {
        val failing = cache()
        failing.load(1, a, bytes(1)) { throw WasmLoadException("だめ") }
        failing.load(1, a, bytes(2)) { throw IllegalStateException("一時的") }
        runAll()
        failing.assertEmpty()
        val closing = cache()
        closing.load(1, a, bytes(1)) {
            closing.close()
            closing.assertEmpty()
            Program.load(runtime, TestModules.ADD)
        }
        closing.load(2, b, bytes(2))
        runAll()
        closing.assertEmpty()
    }

    @Test
    fun `同梱のWASMは0バイトと数え、どの段が埋まっていても断らない`() {
        val cache = cache(owner = 1, group = 1, total = 1)
        cache.load(1, a, bytes(1))
        val lua = requireNotNull(javaClass.getResourceAsStream("/kibicomputers/wasm/lua.wasm")) { "lua.wasm がない" }.use { it.readBytes() }
        assertFalse(cache.load(1, a, lua).isDone)
        assertEquals(100L, cache.pendingBytes)
        assertEquals(2, cache.pendingOf(1))
        assertBusy("この台", cache.load(1, a, lua + 0))
        runAll()
        cache.assertEmpty()
    }
}
