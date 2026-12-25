package pro.ikili.kibicomputers.core.runtime

import org.jetbrains.annotations.ApiStatus
import pro.ikili.kibicomputers.core.kernel.process.BundledModules
import pro.ikili.kibicomputers.core.kernel.process.KernelDrivers
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.Program
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.persist.ModuleStore
import pro.ikili.kibicomputers.core.runtime.component.ComponentLoader
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonValue
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentHost
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentProgram
import pro.ikili.kibicomputers.core.runtime.component.link.LinkEnv
import pro.ikili.kibicomputers.core.runtime.component.link.LinkedComponent
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.endive.interpretedFunctions
import pro.ikili.kibicomputers.core.runtime.endive.isCompiled
import pro.ikili.kibicomputers.core.runtime.validation.ModuleLimits
import pro.ikili.kibicomputers.core.wasi.p1.WasiP1
import pro.ikili.kibicomputers.core.wasi.p2.WasiP2Driver
import pro.ikili.kibicomputers.core.wasi.p2.WasiP2Host
import pro.ikili.kibicomputers.engine.asm.ClassTooLargeException
import pro.ikili.kibicomputers.engine.asm.MethodTooLargeException

/**
 * WASMランタイム（Endive）が読み込めて実行できるかを確かめる最小のチェック。
 *
 * 起動時のログ出力と、開発環境・配布 jar で依存が正しく同梱されているかの確認に使う。
 */
@ApiStatus.Internal
public object RuntimeSelfCheck {
    /**
     * `(module (func (export "add") (param i32 i32) (result i32) local.get 0 local.get 1 i32.add))`
     */
    private val ADD_MODULE: ByteArray = byteArrayOf(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
        // type section: (i32, i32) -> i32
        0x01, 0x07, 0x01, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f,
        // function section
        0x03, 0x02, 0x01, 0x00,
        // export section: "add"
        0x07, 0x07, 0x01, 0x03, 0x61, 0x64, 0x64, 0x00, 0x00,
        // code section
        0x0a, 0x09, 0x01, 0x07, 0x00, 0x20, 0x00, 0x20, 0x01, 0x6a, 0x0b,
    )

    /** WASMの `add` 関数で [a] + [b] を計算して返す。 */
    @JvmStatic
    public fun add(a: Int, b: Int): Int {
        // ランタイムの抽象（#34）を通して呼ぶ
        val module = EndiveRuntime().load(ADD_MODULE)
        return module.instantiate(WasmInstanceConfig.EMPTY).use { it.call("add", a.toLong(), b.toLong())[0].toInt() }
    }

    /**
     * 同梱の `lua.wasm`（大きいモジュール）に、`exec` と同じく燃料の計測コードの挿入と p1 の待機点への変換をかけて読み込み、
     * ランタイムコンパイラでコンパイルできた（インタプリタに切り替わらなかった）なら `true`（#344・#341）。
     *
     * コンパイラは MOD に同梱した ASM（#1302）でクラスを作る。同梱の漏れや名前の移し忘れがあると大きい関数で落ち、
     * 黙ってインタプリタに切り替わりうる（ログに警告が出るだけ）。それを GameTest で確かめるために使う。重い（1 秒ほど）。
     * 同梱の WASM の一覧（[BundledModules]。#1267）が読めて `lua.wasm` が載っていることも、ここで確かめる（製品の jar でも読めるか）。
     *
     * @throws WasmLoadException 読み込めない
     * @throws IllegalStateException `lua.wasm` が同梱されていない・一覧に載っていない
     */
    @JvmStatic
    @Throws(WasmLoadException::class)
    public fun compilesBundledLua(): Boolean {
        val lua = checkNotNull(RuntimeSelfCheck::class.java.getResourceAsStream(LUA_RESOURCE)) { "$LUA_RESOURCE が同梱されていない" }
            .use { it.readBytes() }
        check(BundledModules.contains(ModuleStore.hex(ModuleStore.sha256(lua)))) { "$LUA_RESOURCE が同梱の WASM の一覧（${BundledModules.RESOURCE}）にない" }
        return isCompiled(EndiveRuntime().load(Instrumentation.apply(lua, WasiP1.WAIT_IMPORTS)))
    }

    /**
     * コンパイルの失敗の例外から、JVM のメソッドの上限を超えた関数の番号を読む処理（#446）が、実行環境で動くなら `true`。
     * この処理は ASM の `MethodTooLargeException` を直接参照するが、参照は SIMD を使う関数と大きすぎる関数があるモジュールの
     * コンパイルが失敗したときにしか解決されず、ふつうの GameTest は通らない。同梱の ASM（#1302）から解決できることを、ここで確かめる
     * （解決できないと `NoClassDefFoundError`。本番では特定できない失敗として扱われ、黙って別の経路になる）。
     * クラスの定数プールの溢れ（ASM の `ClassTooLargeException`。#1136）を見分ける処理も、同じく確かめる。
     */
    @JvmStatic
    public fun readsTooLargeFunction(): Boolean {
        val failure = RuntimeException(MethodTooLargeException("Machine", "func_7", "()I", 70_000))
        val classFailure = RuntimeException(ClassTooLargeException("Machine", 70_000))
        return EndiveRuntime.readTooLargeFunction(failure, 0..9) == 7 && EndiveRuntime.readClassTooLarge(classFailure) &&
            !EndiveRuntime.readClassTooLarge(failure)
    }

    /**
     * JVM のメソッドの上限を超える関数を1つだけ持つモジュール（[TOO_LARGE_GROUPS] 回 1 を足して返す `big`）を読み込み、
     * その関数だけがインタプリタに回り（モジュールはコンパイルしたまま）、正しく動いたなら `true`（#680）。
     * SIMD のないモジュールの経路（#1109 の前は Endive の自動の切り替え `InterpreterFallback.SILENT`。今は `FAIL` の失敗から読み取ってやり直す）で、GameTest はこの間に標準エラーに
     * 何も出ないことを見る。重い（0.5 秒ほど）ので、起動時には呼ばない。
     *
     * @throws WasmLoadException 読み込めない
     */
    @JvmStatic
    @Throws(WasmLoadException::class)
    public fun compilesTooLargeFunction(): Boolean {
        val module = EndiveRuntime().load(tooLargeModule())
        if (!isCompiled(module) || interpretedFunctions(module) != setOf(0)) return false
        return module.instantiate(WasmInstanceConfig.EMPTY).use { it.call("big")[0] } == TOO_LARGE_GROUPS.toLong()
    }

    /** JVM のメソッドの上限を超えるよう、`local.get 0; i32.const 1; i32.add; local.set 0` を並べる組の数 */
    private const val TOO_LARGE_GROUPS: Int = 30_000

    /** `(func (export "big") (result i32) (local i32) [local += 1 を TOO_LARGE_GROUPS 回] local.get 0)` */
    private fun tooLargeModule(): ByteArray {
        fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
        fun java.io.ByteArrayOutputStream.uleb(v: Int) {
            var x = v
            do {
                var b = x and 0x7F
                x = x ushr 7
                if (x != 0) b = b or 0x80
                write(b)
            } while (x != 0)
        }
        val out = java.io.ByteArrayOutputStream()
        fun section(id: Int, content: ByteArray) {
            out.write(id)
            out.uleb(content.size)
            out.write(content)
        }
        out.write(bytes(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00))
        // 型 () -> i32、関数 1 つ、export "big"
        section(1, bytes(0x01, 0x60, 0x00, 0x01, 0x7f))
        section(3, bytes(0x01, 0x00))
        section(7, bytes(0x01, 0x03, 'b'.code, 'i'.code, 'g'.code, 0x00, 0x00))
        val body = java.io.ByteArrayOutputStream()
        body.write(bytes(0x01, 0x01, 0x7f))
        val group = bytes(0x20, 0x00, 0x41, 0x01, 0x6a, 0x21, 0x00)
        repeat(TOO_LARGE_GROUPS) { body.write(group) }
        body.write(bytes(0x20, 0x00, 0x0b))
        val code = java.io.ByteArrayOutputStream()
        code.write(0x01)
        code.uleb(body.size())
        code.write(body.toByteArray())
        section(10, code.toByteArray())
        return out.toByteArray()
    }

    /**
     * コンポーネントの検証器（wasm-tools を WASM にしたもの。#262）を、最小のコンポーネント（ヘッダーだけ）に当てて、
     * 読み込んで動かせたなら `true`。検証器のクラス（同梱の jar の Endive の WASI と wasm-tools）が実行環境から見えるかを GameTest で確かめるために使う。
     * 重い（初回は 1 秒ほど）ので、起動時には呼ばない。
     *
     * @throws WasmLoadException 検証器を読み込めない、または最小のコンポーネントが通らない
     */
    @JvmStatic
    @Throws(WasmLoadException::class)
    public fun validatesComponent(): Boolean {
        val empty = byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00)
        return ComponentLoader.load(empty).root.sections.isEmpty()
    }

    /**
     * 2 つの core インスタンス（`n` が `m` の `add` を import する）をつなぎ、`twice(a, b) = (a + b) + b` を lift したコンポーネント。
     * `wasm-tools parse` で次から作った: `(core module ${'$'}m (func (export "add") ...)) (core instance ${'$'}i (instantiate ${'$'}m))
     * (core module ${'$'}n (import "m" "add" ...) (func (export "twice") ...)) (core instance ${'$'}j (instantiate ${'$'}n (with "m" (instance ${'$'}i))))
     * (func (export "twice") (param "a" u32) (param "b" u32) (result u32) (canon lift (core func ${'$'}j "twice")))`
     */
    private val TWICE_COMPONENT: ByteArray = intArrayOf(
        0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00, 0x01, 0x34, 0x00, 0x61, 0x73, 0x6d, 0x01, 0x00,
        0x00, 0x00, 0x01, 0x07, 0x01, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f, 0x03, 0x02, 0x01, 0x00, 0x07,
        0x07, 0x01, 0x03, 0x61, 0x64, 0x64, 0x00, 0x00, 0x0a, 0x09, 0x01, 0x07, 0x00, 0x20, 0x00, 0x20,
        0x01, 0x6a, 0x0b, 0x00, 0x09, 0x04, 0x6e, 0x61, 0x6d, 0x65, 0x00, 0x02, 0x01, 0x6d, 0x02, 0x04,
        0x01, 0x00, 0x00, 0x00, 0x01, 0x4e, 0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x07,
        0x01, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f, 0x02, 0x09, 0x01, 0x01, 0x6d, 0x03, 0x61, 0x64, 0x64,
        0x00, 0x00, 0x03, 0x02, 0x01, 0x00, 0x07, 0x09, 0x01, 0x05, 0x74, 0x77, 0x69, 0x63, 0x65, 0x00,
        0x01, 0x0a, 0x0e, 0x01, 0x0c, 0x00, 0x20, 0x00, 0x20, 0x01, 0x10, 0x00, 0x20, 0x01, 0x10, 0x00,
        0x0b, 0x00, 0x11, 0x04, 0x6e, 0x61, 0x6d, 0x65, 0x00, 0x02, 0x01, 0x6e, 0x01, 0x06, 0x01, 0x00,
        0x03, 0x61, 0x64, 0x64, 0x02, 0x08, 0x01, 0x00, 0x01, 0x01, 0x01, 0x6d, 0x12, 0x00, 0x07, 0x0b,
        0x01, 0x40, 0x02, 0x01, 0x61, 0x79, 0x01, 0x62, 0x79, 0x00, 0x79, 0x06, 0x0b, 0x01, 0x00, 0x00,
        0x01, 0x01, 0x05, 0x74, 0x77, 0x69, 0x63, 0x65, 0x08, 0x06, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x0b, 0x0b, 0x01, 0x00, 0x05, 0x74, 0x77, 0x69, 0x63, 0x65, 0x01, 0x00, 0x00, 0x00, 0x25, 0x0e,
        0x63, 0x6f, 0x6d, 0x70, 0x6f, 0x6e, 0x65, 0x6e, 0x74, 0x2d, 0x6e, 0x61, 0x6d, 0x65, 0x01, 0x09,
        0x00, 0x11, 0x02, 0x00, 0x01, 0x6d, 0x01, 0x01, 0x6e, 0x01, 0x09, 0x00, 0x12, 0x02, 0x00, 0x01,
        0x69, 0x01, 0x01, 0x6a,
    ).let { ints -> ByteArray(ints.size) { ints[it].toByte() } }

    /**
     * コンポーネントを読み込み、リンクして（燃料の計測コードを共有の形で挿入し、core インスタンスどうしをつなぐ。#263）、
     * `twice(40, 1)` が 42 なら `true`。検証器とランタイムコンパイラ・リンカーが実行環境で動くかを GameTest で確かめるために使う。
     * 重い（初回は 1 秒ほど）ので、起動時には呼ばない。
     *
     * @throws WasmLoadException 読み込めない
     * @throws WasmTrapException 実行がトラップした
     */
    @JvmStatic
    @Throws(WasmLoadException::class, WasmTrapException::class)
    public fun linksComponent(): Boolean {
        val program = ComponentProgram.load(EndiveRuntime(), TWICE_COMPONENT, ComponentHost.NONE, metered = true)
        return LinkedComponent.instantiate(program.plan, LinkEnv.NONE, WasmSharedFuel(1_000_000)).use { c ->
            val twice = checkNotNull(c.function("twice")) { "twice がない" }
            c.call(twice, listOf(CanonValue.I32(40), CanonValue.I32(1))) == CanonValue.I32(42)
        }
    }

    /**
     * 何もせずに `ok` を返す p2 のコマンド（`wasi:cli/run@0.2.0` の `run: func() -> result`）。`wasm-tools parse` で次から作った:
     * `(core module ${'$'}m (func (export "run") (result i32) i32.const 0)) (core instance ${'$'}i (instantiate ${'$'}m))
     * (func ${'$'}run (result (result)) (canon lift (core func ${'$'}i "run"))) (instance ${'$'}inst (export "run" (func ${'$'}run)))
     * (export "wasi:cli/run@0.2.0" (instance ${'$'}inst))`
     */
    internal val RUN_COMMAND_COMPONENT: ByteArray = intArrayOf(
        0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00, 0x01, 0x2f, 0x00, 0x61, 0x73, 0x6d, 0x01, 0x00,
        0x00, 0x00, 0x01, 0x05, 0x01, 0x60, 0x00, 0x01, 0x7f, 0x03, 0x02, 0x01, 0x00, 0x07, 0x07, 0x01,
        0x03, 0x72, 0x75, 0x6e, 0x00, 0x00, 0x0a, 0x06, 0x01, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x00, 0x09,
        0x04, 0x6e, 0x61, 0x6d, 0x65, 0x00, 0x02, 0x01, 0x6d, 0x02, 0x04, 0x01, 0x00, 0x00, 0x00, 0x07,
        0x08, 0x02, 0x6a, 0x00, 0x00, 0x40, 0x00, 0x00, 0x00, 0x06, 0x09, 0x01, 0x00, 0x00, 0x01, 0x00,
        0x03, 0x72, 0x75, 0x6e, 0x08, 0x06, 0x01, 0x00, 0x00, 0x00, 0x00, 0x01, 0x05, 0x0a, 0x01, 0x01,
        0x01, 0x00, 0x03, 0x72, 0x75, 0x6e, 0x01, 0x00, 0x0b, 0x18, 0x01, 0x00, 0x12, 0x77, 0x61, 0x73,
        0x69, 0x3a, 0x63, 0x6c, 0x69, 0x2f, 0x72, 0x75, 0x6e, 0x40, 0x30, 0x2e, 0x32, 0x2e, 0x30, 0x05,
        0x00, 0x00, 0x00, 0x32, 0x0e, 0x63, 0x6f, 0x6d, 0x70, 0x6f, 0x6e, 0x65, 0x6e, 0x74, 0x2d, 0x6e,
        0x61, 0x6d, 0x65, 0x01, 0x06, 0x00, 0x11, 0x01, 0x00, 0x01, 0x6d, 0x01, 0x06, 0x00, 0x12, 0x01,
        0x00, 0x01, 0x69, 0x01, 0x07, 0x01, 0x01, 0x00, 0x03, 0x72, 0x75, 0x6e, 0x01, 0x08, 0x05, 0x01,
        0x00, 0x04, 0x69, 0x6e, 0x73, 0x74,
    ).let { ints -> ByteArray(ints.size) { ints[it].toByte() } }

    /**
     * p2 のコマンドのコンポーネントを、`exec` と同じ読み方（`Program.loadExecutable`。`wasi:*` のホスト `KernelDrivers.COMPONENT_HOST` を
     * 渡し、燃料の計測コードを挿入する）で読み込み、`exec` の既定のドライバーの選び方（`KernelDrivers.DEFAULT`）で p2 のドライバーを選べて、
     * インスタンス化して `run` を呼ぶと `ok` が返れば `true`（#687）。あわせて、`wasi:*` のホストを実際に組み立てる
     * （`WasiP2Host.interfaceOf` で WIT の読み取りと、各インターフェースの実装との照合を走らせる）。
     * このコンポーネントは import を持たないので、リンクのときにはホストの組み立ては走らない。ここで明示的に呼んで、
     * 検証器・リンカー・`wasi:*` のホストのクラスが実行環境で読めるかを GameTest で確かめる。
     * 重い（初回は 1 秒ほど）ので、起動時には呼ばない。
     *
     * @throws WasmLoadException 読み込めない
     * @throws WasmTrapException 実行がトラップした
     * @throws FsException p2 のドライバーを選べない（`NOEXEC`）
     */
    @JvmStatic
    @Throws(WasmLoadException::class, WasmTrapException::class, FsException::class)
    public fun loadsComponentCommand(): Boolean {
        val program = Program.loadExecutable(EndiveRuntime(), RUN_COMMAND_COMPONENT, ModuleLimits.DEFAULT, true, emptySet(), KernelDrivers.COMPONENT_HOST)
        val driver = KernelDrivers.DEFAULT.create(program)
        val component = program.component ?: return false
        // import のない最小のコマンドは待機点に変換でき、待機点型で動く（#757）
        if (!component.waitPoints || driver.kind != ProcessKind.WAIT_POINT) return false
        // import のないコンポーネントではホストを引かないので、ここで組み立てる（WIT の読み取りと実装の照合）
        if (WasiP2Host.interfaceOf("wasi:cli/stdout@0.2.0") == null) return false
        val run = WasiP2Driver.runOf(component.plan)
        return LinkedComponent.instantiate(component.plan, LinkEnv.NONE, WasmSharedFuel(1_000_000)).use { c ->
            (c.call(run, emptyList()) as? CanonValue.Case)?.index == 0
        }
    }

    private const val LUA_RESOURCE: String = "/kibicomputers/wasm/lua.wasm"

    /** ランタイムが動くなら `true`。例外は呼び出し側に伝えず `false` を返す。 */
    @JvmStatic
    public fun isWorking(): Boolean = runCatching { add(1, 2) == 3 }.getOrDefault(false)
}
