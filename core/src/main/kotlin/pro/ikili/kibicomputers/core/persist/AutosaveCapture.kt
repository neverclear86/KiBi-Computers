package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus

/**
 * 自動保存の取り出しの受け止め（#1035、#1098）。接続層の [AutosaveTarget.writeIfReady] が、取り出せる判定（[SaveReadiness.isCapturable]）を見た後に呼ぶ。
 *
 * 取り出せる判定を見てから取り出すまでの間に、止めた後に起こされた待機点型が step を1回だけ始めて燃料待ちへ戻る一瞬
 * （#1020。その間はスレッドを持つので TRANSIENT）に当たると、`SKIP_IF_TRANSIENT` の取り出しは写さずに断る。
 * これを「書いた（0 回）」と数えると、[AutosaveRotation] がその台を列から外し、その周期の保存が黙って抜ける（#1035）。
 *
 * 決まり（#1098。断った理由は、取り出しがカーネルロックの中の判定で付けた [CaptureAttempt] で分け、readiness は読み直さない）:
 * - [CaptureAttempt.Captured]: その回数を返す。取り直さない（写しを返した取り出しは取り出しの番号や差分の基準を進めている）
 * - [CaptureAttempt.Transient]: [AutosaveTarget.NOT_READY]（その場で取り直さず、次の tick に取り直す）。返す時点で handle が
 *   取り出せる判定に戻っていることがある（窓は短い）。その台が周期を止めないよう、[AutosaveRotation] は窓に当たった台を
 *   止めてからの上限の後も合計 `autosaveQuiesceTicks` tick まで延ばし、それでも写せなければ飛ばす（書いたものには数えない）
 * - [CaptureAttempt.Declined]: 0（待っても写せない台: ID の確定待ち・保存の場所がない・復元の途中・CRASHED・init が保存できない（#1274）など。
 *   今までどおり書いたものとして数え、周期を終わらせる）
 *
 * 前（#1035）は断りを `null` ひとつで受け、readiness を読み直して分けていた。2回の取り出しがそれぞれ別の一瞬の TRANSIENT に
 * 当たり、どちらも読み直しまでに READY へ戻ると、写しがないのに 0 を返していた（#1098）
 */
@ApiStatus.Internal
public object AutosaveCapture {
    /** 取り出して書き込みの回数を返す（取り出しの時に TRANSIENT なら [AutosaveTarget.NOT_READY]、待っても写せないなら 0） */
    @JvmStatic
    public fun writeOrNotReady(capture: Capture): Int = when (val attempt = capture.capture()) {
        is CaptureAttempt.Captured -> attempt.value
        CaptureAttempt.Transient -> AutosaveTarget.NOT_READY
        CaptureAttempt.Declined -> 0
    }

    /** 1回の取り出し。写して書き込みに回したらその回数、写さなかったら断った理由 */
    public fun interface Capture {
        public fun capture(): CaptureAttempt<Int>
    }
}
