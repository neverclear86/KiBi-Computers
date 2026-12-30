package pro.ikili.kibicomputers.core.kernel

import org.jetbrains.annotations.ApiStatus

/**
 * カーネル → 接続層の口（#44）。[MachineScheduler.createMachine] に渡す。
 *
 * どの通知も [MachineScheduler.tick] の中で、メインスレッドから、マシンごとに起きた順に呼ばれる。
 * 呼ばれるとき、カーネルはロックも CPU も許可も持っていない。中から `stop()`・`close()`・`createMachine` を呼んでよい。
 * 中で投げた例外は、ログに出して捨てる（ほかのマシンと、同じマシンの後の通知には伝えない）。JVM の致命的なエラー
 * （`StackOverflowError` 以外の `VirtualMachineError`）は捨てずに `tick()` の外へ投げる（#674）。
 *
 * [onStateChanged] だけが必須。ほかは何もしない既定の実装を持つ（Java からはラムダでも、クラスでも実装できる）。
 */
@ApiStatus.Internal
public fun interface MachineHost {
    /**
     * マシンの状態が変わった。停止（[MachineState.STOPPED]・[MachineState.CRASHED]）もここで知らせる。
     *
     * @param cause [MachineState.CRASHED] になったときの原因。それ以外は `null`
     */
    public fun onStateChanged(machine: Machine, state: MachineState, cause: Throwable?)

    /**
     * 画面のデバイスがないときのコンソールの出力を、[onConsoleOutput] で受け取るか。`false` なら、カーネルがその場で捨てる
     * （プロセスは、受け手のない出力のために次の tick を待たない。#1296）。どのスレッドからも呼ぶ（カーネルロックは持たない）ので、
     * 待たずに答える。投げた例外は、ログに出して、受け取らないとして扱う
     */
    public fun receivesConsoleOutput(): Boolean = true

    /**
     * 画面のデバイスがないときのコンソールの出力（起動のログ、カーネルのメッセージ、標準出力など。[receivesConsoleOutput] のときだけ）。
     * 画面のデバイス（`Machine.devices` の `primaryScreen`。#65）をつないでいる間は、そこへ書き、ここには渡さない。
     * 中身はコンソールの TTY を通ったバイト列（#60）。改行はいつも CR LF になっている（TTY の出力も、カーネルのメッセージも）。
     * エスケープシーケンスなど、端末としての解釈は受け取る側が行う（#61）。続けて積まれた出力は、1回にまとめて渡す。
     * 渡した配列はカーネルがもう使わないので、持っていてよい
     */
    public fun onConsoleOutput(machine: Machine, bytes: ByteArray) {}

    /**
     * 起動（[Machine.boot]）に失敗した（#49）。マシンは [MachineState.STOPPED] のまま。
     * コンソールには、カーネルが固定の英語のメッセージをこの通知の前に書いている。翻訳した表示が要るときは、ここで出す。
     *
     * @param detail 失敗の詳しい理由（ログ向け。決まった形ではない）
     */
    public fun onBootFailed(machine: Machine, failure: BootFailure, detail: String) {}

    /**
     * 再起動（[Machine.reboot]）を求められ、プロセスがすべて止まった（#49）。
     * 既定の実装は、前回の設定（[Machine.lastBootConfig]）でもう一度 [Machine.boot] する。
     * 上書きすると、その時点のディスクで [BootConfig] を作り直して起動できる（起動しないこともできる）。
     * 短い間に再起動を繰り返したマシンでは、止まってから少し遅れて呼ぶ（起動ループの抑止。#635、ADR 0635）
     */
    public fun onRebootRequested(machine: Machine) {
        machine.lastBootConfig?.let { machine.boot(it) }
    }
}
