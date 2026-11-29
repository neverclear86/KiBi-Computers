package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus

/**
 * 自動保存の取り出しの受け止め（#1035）。接続層の [AutosaveTarget.writeIfReady] が、[SaveReadiness.READY] を見た後に呼ぶ。
 *
 * [SaveReadiness.READY] を見てから取り出すまでの間に、止めた後に起こされた待機点型が step を1回だけ始めて燃料待ちへ戻る一瞬
 * （#1020。その間はスレッドを持つので TRANSIENT）に当たると、`SKIP_IF_TRANSIENT` の取り出しは `null` を返す。
 * これを「書いた（0 回）」と数えると、[AutosaveRotation] がその台を列から外し、その周期の保存が黙って抜ける。
 *
 * 決まり:
 * - 写しが取れたら（`null` でない）、その回数を返す。取り直さない（写しを返した取り出しは差分の基準などを進めている）
 * - `null` なら [QuiesceHandle.readiness] を読み直す。READY でなければ [AutosaveTarget.NOT_READY]（次の tick に取り直す。
 *   止めてからの tick 数が上限の台でも、[AutosaveRotation] は窓に当たった tick の飛ばす段で外さず、次の tick に取り直させる。
 *   READY にならない台は、[AutosaveRotation] が `autosaveQuiesceTicks` の後に飛ばす）
 * - READY なら、窓が読み直しの前に閉じた場合に備えて、その場で1回だけ取り直す（`null` の取り出しは何も変えないので安全）
 * - 取り直しも `null` なら、もう一度読み、READY でなければ [AutosaveTarget.NOT_READY]、READY なら 0（待っても写せない台:
 *   ID の確定待ち・保存の場所がない・CRASHED など。今までどおり書いたものとして数える）
 *
 * [AutosaveTarget.NOT_READY] を返すのは、返す時点で [QuiesceHandle.readiness] が READY でないときだけ。READY のまま
 * NOT_READY を返すと、[AutosaveRotation] はその台を書きも飛ばしもせず、周期が終わらない（台も止まったまま）。
 * 読むのは今の台の判定ではなく [handle]（止めたときの台）のもの。電源を入れ直した直後は両者が別の台になりうる
 */
@ApiStatus.Internal
public object AutosaveCapture {
    /** 取り出して書き込みの回数を返す（取り出しの時に TRANSIENT なら [AutosaveTarget.NOT_READY]） */
    @JvmStatic
    public fun writeOrNotReady(handle: QuiesceHandle, capture: Capture): Int {
        capture.capture()?.let { return it }
        if (handle.readiness != SaveReadiness.READY) return AutosaveTarget.NOT_READY
        capture.capture()?.let { return it }
        return if (handle.readiness != SaveReadiness.READY) AutosaveTarget.NOT_READY else 0
    }

    /** 1回の取り出し。写して書き込みに回したらその回数、写さなかったら `null` */
    public fun interface Capture {
        public fun capture(): Int?
    }
}
