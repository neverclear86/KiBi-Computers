package pro.ikili.kibicomputers.core.runtime.validation

import java.io.ByteArrayOutputStream

/** LEB128 と節を書く、WASM のバイナリの小さな書き手（#1042 のテスト用。大きなモジュールを WAT を通さずに組む） */
internal class WasmBin {
    val out = ByteArrayOutputStream()

    fun b(vararg bytes: Int) = apply { for (x in bytes) out.write(x) }

    fun u(value: Long) = apply {
        var v = value
        do {
            var x = (v and 0x7f).toInt()
            v = v ushr 7
            if (v != 0L) x = x or 0x80
            out.write(x)
        } while (v != 0L)
    }

    fun bytes(data: ByteArray) = apply { out.write(data, 0, data.size) }

    fun bin(other: WasmBin) = bytes(other.toByteArray())

    fun section(id: Int, content: WasmBin) = apply {
        b(id)
        u(content.out.size().toLong())
        bin(content)
    }

    fun toByteArray(): ByteArray = out.toByteArray()

    companion object {
        fun module(vararg sections: Pair<Int, WasmBin>): ByteArray {
            val m = WasmBin().b(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00)
            for ((id, content) in sections) m.section(id, content)
            return m.toByteArray()
        }
    }
}

/**
 * #1042 の重い形を組む。型 0 は [fields] 個の i32 のフィールドを持つ struct（重み 4 + 20 × [fields]）。
 * 型 1 は引数も戻り値もない関数の型
 */
internal object TypeResolveShapes {
    /** 型 0（大きな struct）と型 1（`() -> ()`）に、[extra] の型を続けた型のセクション */
    fun types(fields: Int, extra: Int = 0, extraType: (WasmBin) -> Unit = {}): WasmBin {
        val s = WasmBin().u(2L + extra)
        s.b(0x5F).u(fields.toLong())
        repeat(fields) { s.b(0x7F, 0x00) }
        s.b(0x60, 0x00, 0x00)
        repeat(extra) { extraType(s) }
        return s
    }

    /** 型のセクションの中で、型 0 を [perType] 回ずつ指す struct の型を [count] 個（参照は count × perType） */
    fun typeRefs(fields: Int, count: Int, perType: Int): ByteArray = WasmBin.module(
        1 to types(fields, count) { s ->
            s.b(0x5F).u(perType.toLong())
            repeat(perType) { s.b(0x63, 0x00, 0x00) }
        },
    )

    /** 関数 1 つの本体のローカルの宣言に、個数 0 の `(ref null 0)` の組を [groups] 個 */
    fun localGroups(fields: Int, groups: Int, count: Long = 0): ByteArray {
        val body = WasmBin().u(groups.toLong())
        repeat(groups) { body.u(count).b(0x63, 0x00) }
        body.b(0x0B)
        return WasmBin.module(
            1 to types(fields),
            3 to WasmBin().u(1).u(1),
            10 to WasmBin().u(1).u(body.out.size().toLong()).bin(body),
        )
    }

    /** `(global (ref null 0) (ref.null 0))` を [count] 個 */
    fun globals(fields: Int, count: Int): ByteArray {
        val s = WasmBin().u(count.toLong())
        repeat(count) { s.b(0x63, 0x00, 0x00, 0xD0, 0x00, 0x0B) }
        return WasmBin.module(1 to types(fields), 6 to s)
    }

    /** 型 0 を引数 [params] 個の関数の型にし、型 1〜[structs] の struct それぞれのフィールド [refs] 個から `(ref null 0)` で指す */
    fun funcTypeRefs(params: Int, refs: Int, structs: Int = 1): ByteArray {
        val s = WasmBin().u(1L + structs)
        s.b(0x60).u(params.toLong())
        repeat(params) { s.b(0x7F) }
        s.b(0x00)
        repeat(structs) {
            s.b(0x5F).u(refs.toLong())
            repeat(refs) { s.b(0x63, 0x00, 0x00) }
        }
        return WasmBin.module(1 to s)
    }
}
