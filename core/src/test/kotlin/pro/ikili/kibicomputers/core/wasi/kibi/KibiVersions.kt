package pro.ikili.kibicomputers.core.wasi.kibi

/** `kibi:*` の版違いのテスト用の道具（#1328） */
internal object KibiVersions {
    /**
     * WASM（core モジュールでもコンポーネントでも）の中の `<[prefix] で始まる名前>@0.1.0` を、すべて `@0.1.[patch]` に書き換える。
     * 長さの変わらない 1 桁の版だけなので、セクションの大きさは直さなくてよい
     */
    fun relabel(wasm: ByteArray, patch: Int, prefix: String = "kibi:"): ByteArray {
        require(patch in 1..9)
        val text = String(wasm, Charsets.ISO_8859_1)
        val name = Regex(Regex.escape(prefix) + "[a-z:/-]*@0\\.1\\.0")
        check(name.containsMatchIn(text)) { "$prefix の import がない" }
        return name.replace(text) { it.value.dropLast(1) + patch }.toByteArray(Charsets.ISO_8859_1)
    }
}
