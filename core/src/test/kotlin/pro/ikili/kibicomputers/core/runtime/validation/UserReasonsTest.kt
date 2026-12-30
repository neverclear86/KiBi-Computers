package pro.ikili.kibicomputers.core.runtime.validation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** 画面に出す理由に入れる、信用できない文字列の整え方（#1333） */
class UserReasonsTest {
    @Test
    fun `端末の制御・向きを変える書式・行の区切り・対にならないサロゲートを消す`() {
        assertEquals("ab[31mc", UserReasons.printable("a\u0000b\u001b[31m\u009b\u007f\nc"))
        assertEquals("abcd", UserReasons.printable("a\u202eb\u2028c\ud800d"))
        assertEquals("日本😀", UserReasons.printable("日本😀"))
    }

    @Test
    fun `長い名前はコードポイントで切る（消した文字は数えない）`() {
        assertEquals("😀😀...", UserReasons.printable("😀\u001b😀😀", max = 2))
        assertEquals("ab", UserReasons.printable("ab\u001b", max = 2))
        assertEquals(
            "import ${"x".repeat(80)}... has the wrong type",
            UserReasons.wrongType("x".repeat(100_000)),
        )
    }

    @Test
    fun `起動の理由の行も、制御の文字を消して長さを切る`() {
        assertEquals("kibi: a[31mb", UserReasons.bootLine("a\u001b[31m\nb"))
        assertEquals("kibi: ${"x".repeat(240)}...", UserReasons.bootLine("x".repeat(100_000)))
    }
}
