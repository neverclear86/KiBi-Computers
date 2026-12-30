package pro.ikili.kibicomputers.core.kernel.vfs

import pro.ikili.kibicomputers.core.runtime.HostFuel
import pro.ikili.kibicomputers.core.runtime.HostWork

/**
 * ホストのディスク（[DiskFileSystem]）に頼んだ仕事の累計（#1280）。リースのロックの中だけで増やす。
 * 頼む直前に増やすので、失敗した呼び出し（`NOENT` など）の分も入る。保存しない
 */
internal class HostIoCount {
    /** パスを渡したホスト呼び出し */
    var calls: Long = 0

    /** 一覧で見た名前（見せないものも） */
    var names: Long = 0

    /** 渡したパスの、ディスクの根からの段 */
    var segments: Long = 0

    /** ここまでの燃料 */
    val fuel: Long
        get() = calls * HostFuel.HOST_PATH_CALL + names * HostFuel.HOST_NAME + segments * HostFuel.HOST_PATH_SEGMENT
}

/**
 * 今のスレッドの、ホストのディスクの I/O を払うプロセス（#1280）。プロセスのスレッドの入口（`ProcessRunner` の `runStep`・`runBlocking`）が入れる。
 * [DiskFileSystem] は台に 1 つで、どのプロセスのスレッドからも・起動用のスレッドからも使うので、払う相手は FS でなくスレッドで決める。
 * 払う者のいないスレッド（起動・復元・後片付け）の分は、その場で捨てる
 */
internal object HostIoPayer {
    private val current = ThreadLocal<HostWork>()

    /** 今のスレッドの I/O を払う先。いなければ `null` */
    val work: HostWork? get() = current.get()

    /** [block] の間、このスレッドの I/O を [work] に払わせる。スレッドは使い回すので、抜けるときに必ず前の値へ戻す */
    fun <T> with(work: HostWork, block: () -> T): T {
        val before = current.get()
        current.set(work)
        try {
            return block()
        } finally {
            if (before == null) current.remove() else current.set(before)
        }
    }
}
