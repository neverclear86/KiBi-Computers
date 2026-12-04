// #1090 の素材: 標準入力の読み込み（fd_read）と標準出力（println → fd_write）を、open・interface のメソッドと
// インラインでないラムダ（List に入れたもの・fun interface）の中から、仮想呼び出し（call_ref）で呼ぶ。
// どの実装を使うかを入力で決めるので、binaryen が仮想呼び出しを直接の呼び出しに替えられない。
//
// 入力: 1 行目がモード（"numbered" を含めば行番号つきの出力）。続く行を 1 行ずつ読み、変換して書く。入力の終わりで、集計を書いて終わる。

@file:OptIn(kotlin.wasm.unsafe.UnsafeWasmMemoryApi::class, kotlin.wasm.ExperimentalWasmInterop::class)

import kotlin.wasm.WasmImport
import kotlin.wasm.unsafe.withScopedMemoryAllocator

@WasmImport("wasi_snapshot_preview1", "fd_read")
private external fun wasiFdRead(fd: Int, iovs: Int, iovsLen: Int, nread: Int): Int

/** 標準入力を 1 行ずつ読む（fd_read を 64 バイトずつ） */
object Stdin {
    private val buf = ByteArray(64)
    private var len = 0
    private var pos = 0
    private var eof = false

    private fun fill(): Boolean {
        if (eof) return false
        val n = withScopedMemoryAllocator { a ->
            val data = a.allocate(buf.size)
            val iov = a.allocate(8)
            val nread = a.allocate(4)
            iov.storeInt(data.address.toInt())
            (iov + 4).storeInt(buf.size)
            if (wasiFdRead(0, iov.address.toInt(), 1, nread.address.toInt()) != 0) {
                -1
            } else {
                val k = nread.loadInt()
                for (i in 0 until k) buf[i] = (data + i).loadByte()
                k
            }
        }
        if (n <= 0) {
            eof = true
            return false
        }
        len = n
        pos = 0
        return true
    }

    fun readLine(): String? {
        val out = ArrayList<Byte>()
        while (true) {
            if (pos >= len && !fill()) return if (out.isEmpty()) null else out.toByteArray().decodeToString()
            val b = buf[pos++]
            if (b == '\n'.code.toByte()) return out.toByteArray().decodeToString()
            out += b
        }
    }
}

// ---- 行の出どころ（interface の仮想呼び出しの中で fd_read を待つ） ----

interface LineSource {
    fun next(): String?
}

class StdinSource : LineSource {
    override fun next(): String? = Stdin.readLine()
}

class ListSource(private val items: List<String>) : LineSource {
    private var i = 0

    override fun next(): String? = items.getOrNull(i++)
}

/** 空の行を飛ばす（中の出どころを仮想呼び出しで読む） */
class SkipBlank(private val inner: LineSource) : LineSource {
    override fun next(): String? {
        while (true) {
            val line = inner.next() ?: return null
            if (line.isNotBlank()) return line
        }
    }
}

// ---- 書き先（open のメソッドの仮想呼び出しの中で println） ----

abstract class Output {
    var count = 0
        protected set

    abstract fun write(line: String)
}

open class StdoutOutput : Output() {
    override fun write(line: String) {
        count++
        println(line)
    }
}

class NumberedOutput : StdoutOutput() {
    override fun write(line: String) = super.write("${count + 1}: $line")
}

class CollectOutput : Output() {
    val lines = mutableListOf<String>()

    override fun write(line: String) {
        count++
        lines += line
    }
}

// ---- 変換（ラムダ・fun interface） ----

fun interface Transform {
    fun apply(text: String): String
}

class Pipeline(private val steps: List<Transform>) {
    fun run(text: String): String = steps.fold(text) { acc, step -> step.apply(acc) }
}

fun main() {
    val mode = Stdin.readLine() ?: return
    val out: Output = if ("numbered" in mode) NumberedOutput() else StdoutOutput()
    val log = CollectOutput()
    // ラムダを List に入れて呼ぶ（println を呼ぶものもある）
    val hooks: List<(String) -> Unit> = listOf(
        { println("hook: $it") },
        { log.write(it) },
    )
    val pick: List<(String) -> String> = listOf({ it.uppercase() }, { it.reversed() }, { "[$it]" })
    val pipeline = Pipeline(
        listOf(
            Transform { pick[it.length % pick.size](it) },
            Transform { text -> if (text.length > 12) text.take(12) + "..." else text },
        ),
    )
    hooks.forEach { it("mode=$mode") }
    val sources: List<LineSource> = listOf(ListSource(listOf("alpha", "", "beta")), SkipBlank(StdinSource()))
    for (src in sources) {
        while (true) {
            val line = src.next() ?: break
            val shown = pipeline.run(line)
            out.write(shown)
            hooks[shown.length % hooks.size](shown)
        }
    }
    println("done: out=${out.count} log=${log.count} last=${log.lines.lastOrNull()}")
}
