package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus

/**
 * 1回の取り出しの結果（#1098）。写せたか、一時的な TRANSIENT で断ったか、それ以外の理由で断ったかを分ける。
 *
 * `null` ひとつで断ったことを表すと、「待てば写せる（TRANSIENT の一瞬に当たった）」と「待っても写せない（ID の確定待ち・保存の場所がない・
 * 復元の途中・CRASHED など）」を見分けられない（#1098）。[Transient] は、[CapturePolicy.SKIP_IF_TRANSIENT] の取り出しが
 * カーネルロックの中の判定で TRANSIENT を見て断った、その場所でだけ付ける。それ以外の断り（今の理由も、将来増える理由も）は [Declined]。
 *
 * 断りの2つは使い回しの `object`（取り出しのたびに割り当てない）
 *
 * @param T 写したもの
 */
@ApiStatus.Internal
public sealed interface CaptureAttempt<out T : Any> {
    /** 写せたら、その写し。断ったら `null` */
    public val valueOrNull: T?

    /** 写せた */
    public class Captured<out T : Any>(public val value: T) : CaptureAttempt<T> {
        override val valueOrNull: T get() = value

        override fun toString(): String = "Captured($value)"
    }

    /** [CapturePolicy.SKIP_IF_TRANSIENT] で、取り出しの時に TRANSIENT だった（待てば写せる。何も変えていない） */
    public object Transient : CaptureAttempt<Nothing> {
        override val valueOrNull: Nothing? get() = null

        override fun toString(): String = "Transient"
    }

    /** それ以外の理由で写さなかった（待っても写せない。何も変えていない） */
    public object Declined : CaptureAttempt<Nothing> {
        override val valueOrNull: Nothing? get() = null

        override fun toString(): String = "Declined"
    }
}

/** 写せたら [transform] した写しに、断ったらそのまま */
@ApiStatus.Internal
public inline fun <T : Any, R : Any> CaptureAttempt<T>.map(transform: (T) -> R): CaptureAttempt<R> = when (this) {
    is CaptureAttempt.Captured -> CaptureAttempt.Captured(transform(value))
    CaptureAttempt.Transient -> CaptureAttempt.Transient
    CaptureAttempt.Declined -> CaptureAttempt.Declined
}
