package pro.ikili.kibicomputers.core.persist

import org.jetbrains.annotations.ApiStatus
import java.io.IOException

/** 新しい世代を断る理由（#1285。`docs/design/persistence.md` の「総量と空きの上限」）。前の世代は残る */
@ApiStatus.Internal
public enum class SaveRefusal(
    /** 台のコンソールに出す 1 行 */
    public val consoleNotice: String,
) {
    /** ディスクの空きが下限を割っている（[DiskSpaceGuard]） */
    LOW_DISK("kibi: not saving: the server disk is almost full; this computer may go back to its last save"),

    /** 持ち主の保存データの総量が上限を超えている（[MachineSaveStore.maxSavedBytesPerOwner]） */
    OWNER_LIMIT("kibi: not saving: the owner's computers use too much save space; this computer may go back to its last save"),
}

/** [refusal] のために、世代を書かなかった（書けなかったのではない） */
@ApiStatus.Internal
public class SaveRefusedException(public val refusal: SaveRefusal, message: String) : IOException(message)
