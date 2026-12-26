package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.engine.endive.wasm.Parser
import pro.ikili.kibicomputers.engine.endive.wasm.types.TypeSection
import java.io.ByteArrayInputStream

/**
 * 構造で等しい別の型を持たない型の見分け（[TypeClasses]。#1118）。Endive の `TypeSection.canonicallyEquivalent` を正解として、
 * Endive が等しいとみなす型を「等しい別の型がない」と数えないこと（少なく見積もる向きの誤りがないこと）と、比べる情報が違う型を分けることを確かめる。
 */
class TypeClassesTest {
    private fun types(wasm: ByteArray): TypeSection = Parser.builder().withValidation(false).build().parse { ByteArrayInputStream(wasm) }.typeSection()

    private fun wat(source: String): TypeSection = types(WitTool.wat(source.replace('%', '$')))

    /** Endive が等しいとみなす別の型がある型は、どれも「等しい別の型がない」にならない */
    private fun assertSound(t: TypeSection): BooleanArray {
        val unique = requireNotNull(TypeClasses.uniqueTypes(t)) { "同値類を作れる表" }
        val n = t.subTypeCount()
        assertEquals(n, unique.size)
        for (i in 0 until n) {
            for (j in 0 until n) {
                if (i != j && t.canonicallyEquivalent(i, j)) assertTrue(!unique[i] && !unique[j], "型 $i と $j は Endive が等しいとみなす")
            }
        }
        return unique
    }

    @Test
    fun `構造で等しい別のグループの型は、等しい別の型がある`() {
        val t = wat(
            """
            (module
              (type %a (struct (field i32) (field (mut i64))))
              (type %b (struct (field i32) (field (mut i64))))
              (type %c (struct (field (ref null %a))))
              (type %d (struct (field (ref null %b))))
              (rec (type %r0 (struct (field (ref null %r1)))) (type %r1 (struct (field (ref null %r0)))))
              (rec (type %s0 (struct (field (ref null %s1)))) (type %s1 (struct (field (ref null %s0))))))
            """.trimIndent(),
        )
        val unique = assertSound(t)
        // %c と %d は、グループの外の参照先（%a と %b）が等しいので等しい。rec のグループはグループの中の相対の位置で等しい
        assertTrue(unique.none { it }, unique.contentToString())
    }

    @Test
    fun `比べる情報が違う型は、等しい別の型がない`() {
        val t = wat(
            """
            (module
              (type (struct (field i32)))
              (type (struct (field (mut i32))))
              (type (struct (field i8)))
              (type (struct (field i16)))
              (type (struct (field i64)))
              (type (struct (field anyref)))
              (type (struct (field eqref)))
              (type (sub (struct (field funcref))))
              (type (sub final (struct (field funcref))))
              (type (array i32))
              (type (func (param i32)))
              (type (func (result i32)))
              (rec (type %p0 (struct (field (ref null %p0)))) (type %p1 (struct)))
              (rec (type %q0 (struct (field (ref null %q1)))) (type %q1 (struct))))
            """.trimIndent(),
        )
        val unique = assertSound(t)
        // %p0 は自分（グループの中の位置 0）、%q0 は位置 1 を指すので違う。%p1 と %q1 も、グループが違えば等しくない
        assertTrue(unique.all { it }, unique.contentToString())
    }

    @Test
    fun `参照の短い形と長い形はEndiveの比べと同じに扱う`() {
        // 0x6E（anyref）と 0x63 0x6E（(ref null any)）。Endive がどちらに読んでも、等しいとみなすなら分けない
        val t = types(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 1, 10, 2, 0x5F, 1, 0x6E, 0, 0x5F, 1, 0x63, 0x6E, 0))
        assertSound(t)
    }

    @Test
    fun `グループの外の後ろを指す参照があれば、同値類を作らない`() {
        // 型 0（グループ 0）のフィールドが型 1（後ろのグループ）を指す。Endive の validateTypes が断る形
        val t = types(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 1, 8, 2, 0x5F, 1, 0x63, 1, 0, 0x5F, 0))
        assertNull(TypeClasses.uniqueTypes(t))
    }
}
