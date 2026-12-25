package pro.ikili.kibicomputers.neoforge.machine

import pro.ikili.kibicomputers.core.persist.CaptureSubmitResult
import pro.ikili.kibicomputers.core.persist.ColdBootCause
import pro.ikili.kibicomputers.core.persist.MachineResidence
import pro.ikili.kibicomputers.core.persist.MachineSaveConfig
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.ResidenceServices
import pro.ikili.kibicomputers.core.persist.RestoreOutcome
import pro.ikili.kibicomputers.neoforge.computer.CaseBlockEntity

/**
 * [MachineResidence] に、サーバーに 1 つのもの（置き場・復元の列・印・数え口）を見せる（#1287）。[ServerMachines]・[WorldMachineSaves] に
 * 渡すだけ。状態を持たないので、クライアントのブロックエンティティが参照しても何も起きない
 */
internal object CaseResidenceServices : ResidenceServices {
    override val store: MachineSaveStore? get() = WorldMachineSaves.current

    override val saveConfig: MachineSaveConfig get() = ServerMachines.saveConfig

    override fun offerRestore(residence: MachineResidence) {
        residence.case?.let(ServerMachines::offerRestore)
    }

    override fun cancelRestore(residence: MachineResidence) {
        residence.case?.let(ServerMachines::cancelRestore)
    }

    override fun markUnsavedLater(residence: MachineResidence) {
        residence.case?.let(ServerMachines::markChangedLater)
    }

    override fun recordSubmit(submitted: CaptureSubmitResult): Unit = ServerMachines.recordSubmit(submitted)

    override fun recordRestoreStart(fromSave: Boolean): Unit = ServerMachines.recordRestoreStart(fromSave)

    override fun recordRestoreFinished(residence: MachineResidence, outcome: RestoreOutcome, cause: ColdBootCause?) {
        residence.case?.let { ServerMachines.recordRestoreFinished(it.blockPos, outcome, cause) }
    }
}

/** 今の宿主のケース。ケースでなければ `null` */
internal val MachineResidence.case: CaseBlockEntity? get() = (host as? CaseBlockEntity.Host)?.case
