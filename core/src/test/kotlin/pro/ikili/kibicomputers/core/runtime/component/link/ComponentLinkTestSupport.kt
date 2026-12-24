package pro.ikili.kibicomputers.core.runtime.component.link

import pro.ikili.kibicomputers.core.kernel.SharedPrograms
import pro.ikili.kibicomputers.core.runtime.WasmRuntime
import pro.ikili.kibicomputers.core.runtime.WasmSharedFuel
import pro.ikili.kibicomputers.core.runtime.component.ComponentImportPolicy
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonFunction
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonType
import pro.ikili.kibicomputers.core.runtime.component.canon.CanonValue
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool

/** リンクのテストの道具（#263） */
internal object LinkTesting {
    /**
     * 親の `f`（`n` が 0 なら 100、そうでなければ子の `g` を `n - 1` で呼んで 1 足す）と、子の `g`（親の `f` を呼ぶだけ）の相互再帰。
     * 仕様は同期の再入をトラップにしない（ADR 0265）ので、深さに上限はなく、Java のスタックが尽きるまで続く
     */
    val MUTUAL_RECURSION: String = """
        (component
          (core module ${'$'}M1
            (type ${'$'}ft (func (param i32) (result i32)))
            (table (export "tbl") 1 1 funcref)
            (func (export "f") (param i32) (result i32)
              (if (result i32) (i32.eqz (local.get 0))
                (then (i32.const 100))
                (else (i32.add
                        (call_indirect (type ${'$'}ft) (i32.sub (local.get 0) (i32.const 1)) (i32.const 0))
                        (i32.const 1))))))
          (core instance ${'$'}m1 (instantiate ${'$'}M1))
          (func ${'$'}f (export "run") (param "n" u32) (result u32) (canon lift (core func ${'$'}m1 "f")))
          (component ${'$'}B
            (import "f" (func ${'$'}f (param "n" u32) (result u32)))
            (core func ${'$'}fl (canon lower (func ${'$'}f)))
            (core module ${'$'}MB
              (import "" "f" (func ${'$'}f (param i32) (result i32)))
              (func (export "g") (param i32) (result i32) (call ${'$'}f (local.get 0))))
            (core instance ${'$'}mb (instantiate ${'$'}MB (with "" (instance (export "f" (func ${'$'}fl))))))
            (func (export "g") (param "n" u32) (result u32) (canon lift (core func ${'$'}mb "g"))))
          (instance ${'$'}b (instantiate ${'$'}B (with "f" (func ${'$'}f))))
          (core func ${'$'}gl (canon lower (func ${'$'}b "g")))
          (core module ${'$'}M2
            (import "" "tbl" (table 1 1 funcref))
            (import "" "g" (func ${'$'}g (param i32) (result i32)))
            (elem (i32.const 0) func ${'$'}g))
          (core instance ${'$'}m2 (instantiate ${'$'}M2 (with "" (instance
            (export "tbl" (table ${'$'}m1 "tbl"))
            (export "g" (func ${'$'}gl)))))))
    """

    /** [instantiate] が渡す燃料の既定値 */
    const val DEFAULT_FUEL = 10_000_000L

    /** 名前の形を見ない import の判定（テストの名前空間 `test:*` を通す） */
    val ANY_IMPORT: ComponentImportPolicy = ComponentImportPolicy { null }

    val runtime: WasmRuntime by lazy { EndiveRuntime() }

    fun wat(text: String): ByteArray = WitTool.wat(text)

    fun load(
        text: String,
        host: ComponentHost = ComponentHost.NONE,
        metered: Boolean = false,
        runtime: WasmRuntime = this.runtime,
        validate: ((ByteArray) -> Unit)? = null,
    ): ComponentProgram {
        val bytes = wat(text)
        val load = { ComponentProgram.load(runtime, bytes, host, metered, policy = ANY_IMPORT, validate = validate) }
        // JVM の中の共有の表で覚えるのは、状態を持たないホストで、検証の差し込み（呼ばれること自体を確かめるテストがある）が
        // ないときだけ（#991）。テストのホストは、その回の状態（数えなど）を握っていることがある
        return if (host === ComponentHost.NONE && validate == null) SharedPrograms.component("link-any", runtime, bytes, host, metered, load) else load()
    }

    fun instantiate(program: ComponentProgram, env: LinkEnv = LinkEnv.NONE, fuel: Long = DEFAULT_FUEL): LinkedComponent =
        LinkedComponent.instantiate(program.plan, env, if (program.metered) WasmSharedFuel(fuel) else null)

    fun fn(params: List<CanonType>, result: CanonType?): CanonFunction = CanonFunction(params, result)

    fun host(name: String, vararg functions: Pair<String, HostFunction>, resources: Map<String, HostResource> = emptyMap()): HostInterface =
        HostInterface(name, functions.toMap(), resources)

    fun u32(v: Int): CanonValue = CanonValue.I32(v)

    fun LinkedComponent.call(vararg path: String, args: List<CanonValue> = emptyList()): CanonValue? =
        call(requireNotNull(function(*path)) { "export ${path.joinToString("/")} がない" }, args)
}
