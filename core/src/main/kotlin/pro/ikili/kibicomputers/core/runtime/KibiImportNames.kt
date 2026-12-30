package pro.ikili.kibicomputers.core.runtime

import pro.ikili.kibicomputers.core.runtime.asyncify.Sink
import pro.ikili.kibicomputers.core.runtime.component.ComponentImportPolicy
import pro.ikili.kibicomputers.core.runtime.component.CoreImportReader
import pro.ikili.kibicomputers.core.runtime.component.InterfaceName
import pro.ikili.kibicomputers.core.runtime.component.WasmBinaryHeader

/**
 * p1 のモジュールの `kibi:*` の import の版を、読み込みの入口で基準の版に直す（#1328。ADR 1328）。
 *
 * ホストは `kibi:*@0.1.<n>` を n を問わず同じ実装で受ける（[ComponentImportPolicy.rejectKibiVersion]）。p1 では、import の検査・ホスト関数の
 * 登録とリンク・待つ import（待機点への変換）のどれもモジュール名の文字列で引くので、先に 1 つの綴りにそろえてから渡す。
 * コンポーネントと、その中の core モジュールには使わない（中の import の名前は `instantiate` の引数の名前と対になっている）
 */
internal object KibiImportNames {
    /**
     * 直した後の版。**ホストの版（[ComponentImportPolicy.KIBI_VERSION]）を上げても、これは変えない。** 保存データの `waitImports` に
     * `kibi:device/bus@0.1.0.[method]device.invoke` の形で残るので、変えると、古い保存を戻すときに待つ import が合わず、
     * 変換した後のハッシュも変わって、続きから動かせなくなる
     */
    const val CANONICAL_VERSION: String = "0.1.0"

    private const val PREFIX = "kibi:"

    private const val SEC_IMPORT = 2

    /** 直した後のバイト列と、直した import の元の名前 */
    class Result(val bytes: ByteArray, val declared: DeclaredKibiImports)

    /**
     * core モジュール [wasm] の import のうち、`kibi:<パッケージ>/<インターフェース>@0.1.<n>` のモジュール名を [CANONICAL_VERSION] の版に直す。
     * インターフェースをホストが知っているかは見ない。受けない版の名前には触らない（後の検査が断る）。
     *
     * 直すものがなければ、[wasm] をそのまま（同じ配列で）返す。読めない形のときも例外を出さずに [wasm] を返し、後の検証に任せる。
     * 直したバイト列は [wasm] より長くならない（基準の版は 0.1 系で最も短い）ので、先に数えた上限を超えない
     */
    fun normalize(wasm: ByteArray): Result = try {
        rewrite(wasm)
    } catch (e: WasmLoadException) {
        null
    } ?: Result(wasm, DeclaredKibiImports.NONE)

    private fun rewrite(wasm: ByteArray): Result? {
        val r = CoreImportReader(wasm, WasmBinaryHeader.SIZE, wasm.size)
        while (r.pos < r.end) {
            val start = r.pos
            val id = r.u8()
            val size = r.u32()
            if (size > r.end - r.pos) r.bad()
            val end = r.pos + size.toInt()
            // import のセクションは 1 つだけ（2 つあるモジュールは検証が断る）
            if (id == SEC_IMPORT) return rewriteSection(wasm, start, CoreImportReader(wasm, r.pos, end))
            r.pos = end
        }
        return null
    }

    /** [start] から始まる import のセクション（中身は [r]）を直す。直すものがなければ `null` */
    private fun rewriteSection(wasm: ByteArray, start: Int, r: CoreImportReader): Result? {
        val renamed = HashMap<Pair<String, String>, String>()
        val body = Sink()
        var copied = r.pos
        for (i in 0 until r.u32()) {
            val moduleStart = r.pos
            val module = r.name()
            val moduleEnd = r.pos
            val name = r.name()
            r.skipImportDesc()
            val canonical = canonicalOf(module) ?: continue
            // 直した後に同じ名前になる import が並んでもよい（WASM は同じ名前の import を許す）。元の名前は先のものを残す
            renamed.putIfAbsent(canonical to name, module)
            body.write(wasm, copied, moduleStart - copied)
            body.name(canonical)
            copied = moduleEnd
        }
        if (renamed.isEmpty()) return null
        body.write(wasm, copied, r.end - copied)
        val out = Sink()
        out.write(wasm, 0, start)
        out.u8(SEC_IMPORT)
        out.leb(body.size())
        out.append(body)
        out.write(wasm, r.end, wasm.size - r.end)
        return Result(out.toByteArray(), DeclaredKibiImports(renamed))
    }

    /** モジュール名 [module] を直した名前。直さなくてよい・直さないものなら `null` */
    private fun canonicalOf(module: String): String? {
        if (!module.startsWith(PREFIX)) return null
        val name = InterfaceName.parse(module) ?: return null
        if (name.version == CANONICAL_VERSION || ComponentImportPolicy.rejectKibiVersion(name) != null) return null
        return "${module.substringBefore('@')}@$CANONICAL_VERSION"
    }
}

/** [KibiImportNames] が直した import の、元のモジュール名の表（変わらない。`Program` が持ち、全マシンで共有する） */
internal class DeclaredKibiImports(private val modules: Map<Pair<String, String>, String>) {
    /** 直した後の import [module].[name] の、元のモジュール名。直していなければ [module] */
    fun moduleOf(module: String, name: String): String = modules[module to name] ?: module

    companion object {
        /** 直した import がない */
        val NONE: DeclaredKibiImports = DeclaredKibiImports(emptyMap())
    }
}
