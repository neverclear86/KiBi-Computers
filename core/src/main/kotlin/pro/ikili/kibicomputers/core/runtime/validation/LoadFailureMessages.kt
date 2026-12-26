package pro.ikili.kibicomputers.core.runtime.validation

import pro.ikili.kibicomputers.engine.endive.wasm.InvalidException
import pro.ikili.kibicomputers.engine.endive.wasm.MalformedException

/**
 * 読み込みの失敗（Endive の parse・検証の例外）を [pro.ikili.kibicomputers.core.runtime.WasmLoadException] に包むときの、メッセージと原因の大きさの上限（#1037）。
 *
 * Endive 1.2.0 の検証は、関数 1 つの中の検証の失敗を全部 `" - "` でつないだ 1 つのメッセージにして投げる。[ModulePrescan] が先に断るので
 * ふつうは長くならないが、構造の確認を通らない読み込み（上限なしの `Program.load` など）や、Endive の別の例外では長くなりうる。
 * 包むたびにメッセージを写し（日本語が付くので UTF-16 になり、大きさが倍になる）、元の例外も原因として残すうえ、`ProgramCache` が
 * 失敗を少しのあいだ覚えるので、長いメッセージをそのまま持つと、ヒープに大きく残る。そこで、包む側は [message] で切った文面を使い、
 * 原因は [cause] で、型を保ったまま切った文面の例外に差し替える
 */
internal object LoadFailureMessages {
    /** メッセージに残す文字の数の上限。人が読む分には十分で、数百個覚えても小さい */
    const val MAX_CHARS: Int = 2_000

    /** [text] を [MAX_CHARS] で切る。切ったら、切った文字の数を後ろに付ける */
    fun shorten(text: String?): String {
        val s = text ?: return "null"
        if (s.length <= MAX_CHARS) return s
        return s.substring(0, MAX_CHARS) + "…（ほか ${s.length - MAX_CHARS} 文字を省いた）"
    }

    /** [e] のメッセージ（[Throwable.message]）を [shorten] したもの */
    fun message(e: Throwable): String = shorten(e.message)

    /**
     * [e] を原因として持たせるときの例外。メッセージが [MAX_CHARS] 以下なら [e] そのもの。長ければ、切った文面の同じ型の例外
     * （`InvalidException`・`MalformedException`。ほかの型は `RuntimeException`）に差し替える。スタックトレースは [e] のものを写す
     */
    fun cause(e: Throwable): Throwable {
        val text = e.message ?: return e
        if (text.length <= MAX_CHARS) return e
        val cut = shorten(text)
        val replacement = when (e) {
            is InvalidException -> InvalidException(cut)
            is MalformedException -> MalformedException(cut)
            else -> RuntimeException("${e.javaClass.name}: $cut")
        }
        replacement.stackTrace = e.stackTrace
        return replacement
    }
}
