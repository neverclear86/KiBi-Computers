package pro.ikili.kibicomputers.core.runtime.asyncify

import pro.ikili.kibicomputers.core.runtime.WasmBinary
import pro.ikili.kibicomputers.core.runtime.WasmBinary.Companion.I32
import pro.ikili.kibicomputers.core.runtime.WasmBinary.Companion.code
import pro.ikili.kibicomputers.core.runtime.WasmBinary.Companion.sleb

/**
 * 引数を持つブロックからの分岐の 4 つの形（#1262・#1271）。Endive 1.2.0 は、これを誤る（上流の #349）。
 *
 * @property expected 仕様から手で求めた `f` の結果
 */
internal class MultiValueBranch(val name: String, val wasm: ByteArray, val args: List<Int>, val expected: Int) {
    companion object {
        private fun branch(name: String, args: List<Int>, expected: Int, locals: List<Int> = emptyList(), body: (WasmBinary) -> ByteArray): MultiValueBranch {
            val b = WasmBinary()
            val code = body(b)
            b.exportFunc("f", b.func(args.map { I32 }, listOf(I32), code, locals))
            return MultiValueBranch(name, b.build(), args, expected)
        }

        /** 引数の i32 を 1 つ取り、[results] を返すブロックの型 */
        private fun WasmBinary.blockType(vararg results: Int): ByteArray = sleb(typeIndex(listOf(I32), results.toList()).toLong())

        val ALL: List<MultiValueBranch> = listOf(
            // i32.const 7; i32.const 1; block (param i32) drop; i32.const 99; br 0 end
            branch("block + br", emptyList(), 7) { b ->
                code(0x41, 7, 0x41, 1, 0x02, b.blockType(), 0x1A, 0x41, sleb(99), 0x0C, 0, 0x0B)
            },
            // i32.const 7; i32.const 1; block (param i32) drop; i32.const 99; local.get 0; br_if 0; drop end
            branch("block + br_if", listOf(1), 7) { b ->
                code(0x41, 7, 0x41, 1, 0x02, b.blockType(), 0x1A, 0x41, sleb(99), 0x20, 0, 0x0D, 0, 0x1A, 0x0B)
            },
            // i32.const 7; i32.const 1; local.get 0; if (param i32) drop; i32.const 99; br 0 else drop end
            branch("if + br", listOf(1), 7) { b ->
                code(0x41, 7, 0x41, 1, 0x20, 0, 0x04, b.blockType(), 0x1A, 0x41, sleb(99), 0x0C, 0, 0x05, 0x1A, 0x0B)
            },
            // i32.const 7; i32.const 0; loop (param i32) (result i32) で 3 まで数え、余分な 1000 を積んだまま先頭に戻る; i32.add
            branch("結果つき loop + br_if", emptyList(), 10, listOf(I32)) { b ->
                code(
                    0x41, 7, 0x41, 0, 0x03, b.blockType(I32), 0x21, 0, 0x41, sleb(1000), 0x20, 0, 0x41, 1, 0x6A, 0x22, 0, 0x20, 0, 0x41, 3, 0x49, 0x0D, 0,
                    0x21, 0, 0x1A, 0x20, 0, 0x0B, 0x6A,
                )
            },
        )
    }
}
