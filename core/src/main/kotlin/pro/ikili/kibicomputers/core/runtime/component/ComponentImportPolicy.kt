package pro.ikili.kibicomputers.core.runtime.component

import pro.ikili.kibicomputers.core.runtime.validation.UserReasons

/**
 * コンポーネントのトップレベルの import を許すかの判定（#262。#40 の「許可しない import の拒否」をコンポーネントに広げたもの）。
 *
 * ここで見るのは形だけ（種類と名前の文法、予約した名前）。インスタンスの型がホストの出す型に合うか（部分型か）の照合は、
 * リンク（#263）の仕事。`wasi:*` の版の受け付け方は ADR 0267（#267）で決めた: `@0.2.<n>` だけを受け、`<n>` は問わない
 * （[rejectWasiVersion]）。`wasi:*` の 0.3 は #268 で足す。`kibi:*` は `@0.1.<n>` を受ける（[rejectKibiVersion]。ADR 1328）。
 */
internal fun interface ComponentImportPolicy {
    /** [import] を断る理由。許すなら `null` */
    fun reject(import: ComponentImport): String?

    companion object {
        /** ホストが出している `kibi:*` の版。関数を足したリリースで n を上げる（`docs/design/kibi-abi.md`）。受ける版は [rejectKibiVersion] */
        const val KIBI_VERSION: String = "0.1.0"

        /** 画面に出す、ホストの `kibi:*` の版 */
        const val KIBI_SUPPORTED: String = "kibi 0.1"

        /**
         * `kibi:*` の名前 [name] の版を断る理由（#1328。ADR 1328）。受けるのは `@0.1.<n>` だけで、`<n>` は問わない（0.1 系は足すだけなので、
         * ホストより新しくても古くても同じ実装につなぐ。ゲストの使う関数がホストになければ、そこで断る）。版なし・pre-release・
         * `+build` 付き・ほかの版は断る。p1 の import（`KibiImportNames`）・p2 の読み込み・p2 のホストが、どれもこれで決める
         */
        fun rejectKibiVersion(name: InterfaceName): String? =
            if (name.version != null && KIBI_0_1.matches(name.version)) null else "kibi:* の版は @0.1.<n> だけ（${name.version ?: "版なし"}）"

        /** インターフェースの名前 [import] が、受ける版（[rejectKibiVersion]）のうち、ホスト（[KIBI_VERSION]）より新しい `kibi:*` か。知らない interface のとき、MOD が古いのかを見分ける */
        fun isNewerKibi(import: String): Boolean {
            val name = InterfaceName.parse(import) ?: return false
            if (name.namespace != "kibi" || rejectKibiVersion(name) != null) return false
            // <n> に上限はないので、数にせず、桁数・辞書順の順に比べる（先頭の 0 は受けない）
            val guest = checkNotNull(name.version).substringAfterLast('.')
            val host = KIBI_VERSION.substringAfterLast('.')
            return compareValuesBy(guest, host, { it.length }, { it }) > 0
        }

        private val KIBI_0_1 = Regex("""0\.1\.(0|[1-9][0-9]*)""")

        /**
         * `wasi:*` の名前 [name] の版を断る理由（ADR 0267）。受けるのは `@0.2.<n>` だけで、`<n>` は問わない（ホストの基準より
         * 新しくても古くてもよい。wasmtime の Linker と同じく semver の互換として扱う。ゲストが宣言した関数がホストになければ、
         * リンクが読み込みの失敗にする）。版なし・pre-release・`+build` 付き・`0.3.x`（#268 まで）・ほかの版は断る
         */
        fun rejectWasiVersion(name: InterfaceName): String? {
            val v = name.version ?: return "wasi:* には版が要る（@0.2.<n>）"
            return when {
                WASI_P2.matches(v) -> null
                v.contains('-') -> "wasi:* の pre-release の版は受け付けない（@$v）"
                v.contains('+') -> "wasi:* のビルドの付いた版は受け付けない（@$v）"
                v.startsWith("0.3.") -> "wasi:* の 0.3 は #268 まで受け付けない（@$v）"
                else -> "wasi:* の版は @0.2.<n> だけ（@$v）"
            }
        }

        private val WASI_P2 = Regex("""0\.2\.(0|[1-9][0-9]*)""")

        /** [DEFAULT] が断った [import] の、画面に出す理由（#1333） */
        fun userReason(import: ComponentImport): String {
            val name = InterfaceName.parse(import.name)
            if (import.desc !is ExternDesc.Instance || name == null) return UserReasons.notAvailable(import.name)
            return when (name.namespace) {
                "wasi" -> if (name.version?.startsWith("0.3.") == true) {
                    UserReasons.WASI_P3
                } else {
                    UserReasons.unsupportedVersion(import.name, "wasi 0.2")
                }
                "kibi" -> UserReasons.unsupportedVersion(import.name, KIBI_SUPPORTED)
                else -> UserReasons.notAvailable(import.name)
            }
        }

        /**
         * 既定の判定:
         *
         * - 種類はインスタンスだけ（core モジュール・関数・値・型・コンポーネントの import は断る。ホストはインターフェースの
         *   インスタンスだけを出す）
         * - 名前はインターフェースの名前（`<名前空間>:<パッケージ>/<インターフェース>[@<版>]`）
         * - 名前空間は `wasi` と `kibi` だけ（ほかはホストが出さない）
         * - `kibi:*` は `@0.1.<n>` だけ（[rejectKibiVersion]）。`wasi:*` は `@0.2.<n>` だけ（[rejectWasiVersion]。ADR 0267）
         */
        val DEFAULT: ComponentImportPolicy = ComponentImportPolicy { import ->
            if (import.desc !is ExternDesc.Instance) {
                return@ComponentImportPolicy "インスタンスでない import（${import.desc.sort.label}）"
            }
            val name = InterfaceName.parse(import.name)
                ?: return@ComponentImportPolicy "インターフェースの名前（名前空間:パッケージ/インターフェース@版）でない"
            when (name.namespace) {
                "wasi" -> rejectWasiVersion(name)
                "kibi" -> rejectKibiVersion(name)
                else -> "ホストが出さない名前空間 ${name.namespace}"
            }
        }
    }
}

/** インターフェースの名前（`ns:pkg/iface@version`）。入れ子の名前（`cm-nested-names`）には対応していない */
internal data class InterfaceName(val namespace: String, val pkg: String, val iface: String, val version: String?) {
    companion object {
        private val WORD = Regex("[a-z][a-z0-9]*|[A-Z][A-Z0-9]*")

        // 名前は WASM の中身で、長さを信用できない。繰り返しは戻らない形（`*+`）にする（`*` だと、`.a.a.a…` の長い版で正規表現が再帰し、スタックを使い切る）
        private val SEMVER = Regex(
            "(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)" +
                "(-[0-9A-Za-z-]+(\\.[0-9A-Za-z-]+)*+)?(\\+[0-9A-Za-z-]+(\\.[0-9A-Za-z-]+)*+)?",
        )

        /** [text] を読む。インターフェースの名前でなければ `null` */
        fun parse(text: String): InterfaceName? {
            val at = text.indexOf('@')
            val body = if (at < 0) text else text.substring(0, at)
            val version = if (at < 0) null else text.substring(at + 1)
            if (version != null && !SEMVER.matches(version)) return null
            val colon = body.indexOf(':')
            val slash = body.indexOf('/')
            if (colon <= 0 || slash <= colon + 1 || slash == body.length - 1) return null
            val ns = body.substring(0, colon)
            val pkg = body.substring(colon + 1, slash)
            val iface = body.substring(slash + 1)
            if (!isLabel(ns) || !isLabel(pkg) || !isLabel(iface)) return null
            return InterfaceName(ns, pkg, iface, version)
        }

        /** ケバブケースのラベル（`word(-word)*`） */
        private fun isLabel(s: String): Boolean = s.isNotEmpty() && s.split('-').all { WORD.matches(it) }
    }
}
