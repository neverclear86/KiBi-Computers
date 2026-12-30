package pro.ikili.kibicomputers.core.kernel.tty

import pro.ikili.kibicomputers.core.kernel.wait.WakeSink

/** たまった出力を全部取り出す（空なら `null`）。`Console` が覗いてから除くのを、1 度に行う */
internal fun Tty.drainOutput(sink: WakeSink): ByteArray? =
    peekOutput(Int.MAX_VALUE).also { consumeOutput(it.size, sink) }.takeIf { it.isNotEmpty() }
