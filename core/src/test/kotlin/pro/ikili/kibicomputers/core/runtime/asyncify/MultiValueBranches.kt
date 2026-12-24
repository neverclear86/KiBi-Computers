package pro.ikili.kibicomputers.core.runtime.asyncify

import pro.ikili.kibicomputers.core.runtime.WasmBinary
import pro.ikili.kibicomputers.core.runtime.WasmBinary.Companion.I32
import pro.ikili.kibicomputers.core.runtime.WasmBinary.Companion.code
import pro.ikili.kibicomputers.core.runtime.WasmBinary.Companion.sleb
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool

/**
 * 引数を持つブロックからの分岐の形（#1262・#1271）。Endive 1.2.0 は、分岐で余分な値を捨てる数を誤った（上流の #349。1.3.1 で直った）。
 * 上流が見ていた 4 つの形（[ALL] の先頭）に、`br_table`・catch からの分岐と、下に別の値が残る形・引数と結果の両方を持つ形、block・if・loop の組で
 * 抜けていた形を足している。同じ数え方（`WasmAnalyzer.unwindStack`）を通る `br_on_null`・`br_on_non_null`・`br_on_cast`・`br_on_cast_fail` も足している。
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

        /** `%` を `$` に直した WAT の関数 `f`（tag `%t` は i32 を 1 つ運ぶ） */
        private fun wat(name: String, args: List<Int>, expected: Int, body: String): MultiValueBranch {
            val params = args.joinToString("") { "(param i32) " }
            val wasm = WitTool.wat("(module (tag %t (param i32)) (func (export \"f\") $params(result i32) (local %y i32) $body))".replace('%', '$'))
            return MultiValueBranch(name, wasm, args, expected)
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
        ) + listOf(0 to 7 + 5, 1 to 7).map { (to, expected) ->
            // 引数つきの block を 2 つ重ね、内（0）か外（1）へ、98・99 を積んだまま飛ぶ。内へ飛んだときだけ、残りの 5 を足す
            wat(
                "block + br_table $to", listOf(to), expected,
                """
                i32.const 7 i32.const 1
                (block %outer (param i32) drop i32.const 98 i32.const 1
                  (block %inner (param i32) drop i32.const 99 (br_table %inner %outer (local.get 0)))
                  drop (local.set %y (i32.const 5)))
                (i32.add (local.get %y))
                """,
            )
        } + listOf(0 to 100 + 55, 1 to 100 + 5).map { (taken, expected) ->
            // 結果も持つ block。下の 100 を残し、55・66 を捨てて 5 を運ぶ。飛ばなければ 55 が残る
            wat(
                "結果つき block + br_if $taken", listOf(taken), expected,
                """
                i32.const 100 i32.const 5
                (block %b (param i32) (result i32) local.set %y i32.const 55 i32.const 66 local.get %y (br_if %b (local.get 0)) drop drop)
                i32.add
                """,
            )
        } + listOf(0 to 100 + 5 * 2, 1 to 100 + 5 + 1).map { (then, expected) ->
            // else の側だけが、55 を捨てて飛ぶ
            wat(
                "結果つき if else + br $then", listOf(then), expected,
                """
                i32.const 100 i32.const 5 local.get 0
                (if %i (param i32) (result i32)
                  (then i32.const 1 i32.add)
                  (else local.set %y i32.const 55 (i32.mul (local.get %y) (i32.const 2)) br %i))
                i32.add
                """,
            )
        } + listOf(0 to 100 + 55, 1 to 100 + 5 + 1).map { (thrown, expected) ->
            // catch が、try_table の下の 55 を捨て、tag の値を引数つきの block の外へ運ぶ。投げなければ 55 が残る
            wat(
                "結果つき block + catch $thrown", listOf(thrown), expected,
                """
                i32.const 100 i32.const 5
                (block %b (param i32) (result i32) local.set %y i32.const 55
                  (try_table (catch %t %b) (if (local.get 0) (then i32.const 66 (throw %t (i32.add (local.get %y) (local.get 0)))))))
                i32.add
                """,
            )
        } + wat(
            // catch が、55 を捨てて引数つきの loop の先頭へ戻る（3 まで数える）
            "結果つき loop + catch", emptyList(), 100 + 3,
            """
            i32.const 100 i32.const 0
            (loop %l (param i32) (result i32) local.set %y i32.const 55
              (try_table (catch %t %l)
                (if (i32.lt_u (local.get %y) (i32.const 3)) (then i32.const 66 (throw %t (i32.add (local.get %y) (i32.const 1))))))
              drop local.get %y)
            i32.add
            """,
        ) + listOf(0 to 100 + 55, 1 to 100 + 5).map { (taken, expected) ->
            // 引数つきの if の then から、55・66 を捨てて飛ぶ。飛ばなければ 55 が残る
            wat(
                "結果つき if + br_if $taken", listOf(taken), expected,
                """
                i32.const 100 i32.const 5 i32.const 1
                (if %i (param i32) (result i32)
                  (then local.set %y i32.const 55 i32.const 66 local.get %y (br_if %i (local.get 0)) drop drop)
                  (else unreachable))
                i32.add
                """,
            )
        } + listOf(0 to 100 + 1000 + 5, 1 to 100 + 5).map { (to, expected) ->
            // 引数つきの if の then から、55 を捨てて、if（0）か外の block（1）へ飛ぶ。if へ飛んだときだけ 1000 を足す
            wat(
                "結果つき if + br_table $to", listOf(to), expected,
                """
                i32.const 100 i32.const 5
                (block %outer (param i32) (result i32)
                  i32.const 1
                  (if %i (param i32) (result i32)
                    (then local.set %y i32.const 55 local.get %y (br_table %i %outer (local.get 0)))
                    (else unreachable))
                  i32.const 1000 i32.add)
                i32.add
                """,
            )
        } + listOf(0 to 100 + 55, 1 to 100 + 5 + 1).map { (thrown, expected) ->
            // catch が、try_table の下の 55 を捨て、tag の値を引数つきの if の外へ運ぶ
            wat(
                "結果つき if + catch $thrown", listOf(thrown), expected,
                """
                i32.const 100 i32.const 5 i32.const 1
                (if %i (param i32) (result i32)
                  (then local.set %y i32.const 55
                    (try_table (catch %t %i) (if (local.get 0) (then i32.const 66 (throw %t (i32.add (local.get %y) (local.get 0)))))))
                  (else unreachable))
                i32.add
                """,
            )
        } + wat(
            // 55 を捨てて引数つきの loop の先頭へ br で戻る（3 まで数える）
            "結果つき loop + br", emptyList(), 100 + 3,
            """
            i32.const 100 i32.const 0
            (loop %l (param i32) (result i32) local.set %y
              (if (i32.lt_u (local.get %y) (i32.const 3)) (then i32.const 55 (i32.add (local.get %y) (i32.const 1)) br %l))
              local.get %y)
            i32.add
            """,
        ) + wat(
            // 55 を捨てて、引数つきの loop の先頭（0）へ戻る。3 回戻ったら外の block（1）へ抜ける
            "結果つき loop + br_table", emptyList(), 100 + 4,
            """
            i32.const 100 i32.const 0
            (block %exit (param i32) (result i32)
              (loop %l (param i32) (result i32) local.set %y
                i32.const 55 (i32.add (local.get %y) (i32.const 1))
                (br_table %l %exit (i32.ge_u (local.get %y) (i32.const 3)))))
            i32.add
            """,
        ) + listOf(0 to 100 + 55, 1 to 100 + 5).map { (isNull, expected) ->
            // null なら、55・66 を捨てて 5 を運ぶ。null でなければ参照が残り、55 が残る
            wat(
                "結果つき block + br_on_null $isNull", listOf(isNull), expected,
                """
                i32.const 100 i32.const 5
                (block %b (param i32) (result i32) local.set %y i32.const 55 i32.const 66 local.get %y
                  (select (result anyref) (ref.null any) (ref.i31 (i32.const 3)) (local.get 0))
                  br_on_null %b drop drop drop)
                i32.add
                """,
            )
        } + listOf(0 to 100 + 5, 1 to 100 + 3).map { (nonNull, expected) ->
            // null でなければ、55・66 を捨てて参照を運ぶ。null なら落ちて、引数の 5 を参照にする
            wat(
                "結果つき block + br_on_non_null $nonNull", listOf(nonNull), expected,
                """
                i32.const 100 i32.const 5
                (block %b (param i32) (result (ref i31)) local.set %y i32.const 55 i32.const 66
                  (select (result (ref null i31)) (ref.i31 (i32.const 3)) (ref.null i31) (local.get 0))
                  br_on_non_null %b drop drop (ref.i31 (local.get %y)))
                i31.get_s i32.add
                """,
            )
        } + listOf(0 to 100 + 5, 1 to 100 + 3).map { (castable, expected) ->
            // 型の変換に成功すれば、55・66 を捨てて参照を運ぶ
            wat(
                "結果つき block + br_on_cast $castable", listOf(castable), expected,
                """
                i32.const 100 i32.const 5
                (block %b (param i32) (result (ref i31)) local.set %y i32.const 55 i32.const 66
                  (select (result anyref) (ref.i31 (i32.const 3)) (ref.null any) (local.get 0))
                  br_on_cast %b anyref (ref i31)
                  drop drop drop (ref.i31 (local.get %y)))
                i31.get_s i32.add
                """,
            )
        } + listOf(0 to 100 + 5, 1 to 100 + 1).map { (castable, expected) ->
            // 型の変換に失敗すれば、55・66 を捨てて、5 と参照を運ぶ
            wat(
                "結果つき block + br_on_cast_fail $castable", listOf(castable), expected,
                """
                i32.const 100 i32.const 5
                (block %b (param i32) (result i32 anyref) local.set %y i32.const 55 i32.const 66 local.get %y
                  (select (result anyref) (ref.i31 (i32.const 3)) (ref.null any) (local.get 0))
                  br_on_cast_fail %b anyref (ref i31)
                  drop drop drop drop i32.const 1 ref.null any)
                drop i32.add
                """,
            )
        }
    }
}
