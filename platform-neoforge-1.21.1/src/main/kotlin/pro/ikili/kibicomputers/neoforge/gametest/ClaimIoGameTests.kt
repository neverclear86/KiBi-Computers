package pro.ikili.kibicomputers.neoforge.gametest

import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.GameType
import net.minecraft.world.level.block.Blocks
import net.neoforged.neoforge.gametest.GameTestHolder
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate
import pro.ikili.kibicomputers.core.KiBiComputers
import pro.ikili.kibicomputers.core.computer.CaseTier
import pro.ikili.kibicomputers.core.computer.ComputerError
import pro.ikili.kibicomputers.core.computer.ComputerStatus
import pro.ikili.kibicomputers.core.computer.PartKind
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.ClaimResult
import pro.ikili.kibicomputers.core.persist.MachineOwner
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.OwnerRecord
import pro.ikili.kibicomputers.neoforge.computer.CaseBlockEntity
import pro.ikili.kibicomputers.neoforge.machine.ServerMachines
import pro.ikili.kibicomputers.neoforge.machine.WorldMachineSaves
import pro.ikili.kibicomputers.neoforge.registry.KiBiBlocks
import java.nio.file.Files
import java.util.UUID

/**
 * claim のメインスレッドの I/O（#585、ADR 0084 の規則 7a）: 写しと知らない ID の NBT をまとめて貼っても、claim は `owner.bin` を
 * 読み書きせず、ディレクトリも作らない（`owner.bin` は最初の世代の前に書き込みのスレッドで書く）
 */
@GameTestHolder(KiBiComputers.MOD_ID)
@PrefixGameTestTemplate(false)
object ClaimIoGameTests {
    private val ORIGINAL = BlockPos(1, 1, 1)
    private val COPIES = listOf(BlockPos(0, 1, 0), BlockPos(1, 1, 0), BlockPos(2, 1, 0), BlockPos(0, 1, 1))
    private val UNKNOWN = listOf(BlockPos(2, 1, 1), BlockPos(0, 1, 2), BlockPos(1, 1, 2), BlockPos(2, 1, 2))

    /** [id] を NBT の生の値に持つケースを置く（`null` なら ID なし）。[poweredOn] なら電源が入っていた台（復元の順番待ちに入る） */
    private fun place(helper: GameTestHelper, pos: BlockPos, id: UUID?, poweredOn: Boolean = false): CaseBlockEntity {
        helper.setBlock(pos, KiBiBlocks.CASES.getValue(CaseTier.BASIC).get())
        val be = helper.getBlockEntity<CaseBlockEntity>(pos)
        be.loadWithComponents(rawTag(helper, be, id?.toString(), poweredOn), helper.level.registryAccess())
        return be
    }

    /** [be] の NBT の ID・電源を [id]・[poweredOn] に書き換えたもの（`/data merge` と同じ。[id] が `null` なら ID なし） */
    private fun rawTag(helper: GameTestHelper, be: CaseBlockEntity, id: String?, poweredOn: Boolean) =
        be.saveWithoutMetadata(helper.level.registryAccess()).also { tag ->
            if (id != null) {
                tag.putString(CaseBlockEntity.MACHINE_ID_TAG, id)
                tag.putLong(CaseBlockEntity.SAVE_GENERATION_TAG, 0)
                tag.putLong(CaseBlockEntity.OWNER_EPOCH_TAG, 0)
            } else {
                tag.remove(CaseBlockEntity.MACHINE_ID_TAG)
                tag.remove(CaseBlockEntity.SAVE_GENERATION_TAG)
                tag.remove(CaseBlockEntity.OWNER_EPOCH_TAG)
            }
            tag.putBoolean(CaseBlockEntity.POWERED_ON_TAG, poweredOn)
        }

    /** 別のバッチにして、ほかのテストの claim（読み）を数え口に混ぜない */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = 100, batch = "kibicomputers_claim_io")
    fun pastedCopiesDoNotTouchTheDisk(helper: GameTestHelper) {
        val store: MachineSaveStore = WorldMachineSaves.current ?: run {
            helper.fail("no machine save store")
            return
        }
        val originalId = UUID.randomUUID()
        val original = place(helper, ORIGINAL, originalId)
        helper.runAfterDelay(2) {
            helper.assertTrue(original.lastClaim == ClaimResult.KEPT, "the original should keep its id but was ${original.lastClaim}")
            val reads = store.mainOwnerReads
            // 同じ tick に、写しと知らない ID をまとめて貼る
            val copies = COPIES.map { place(helper, it, originalId) }
            val unknownIds = UNKNOWN.map { UUID.randomUUID() }
            val unknown = UNKNOWN.mapIndexed { i, pos -> place(helper, pos, unknownIds[i]) }
            helper.runAfterDelay(2) {
                for (c in copies) {
                    helper.assertTrue(c.lastClaim == ClaimResult.NEW_ID_DUPLICATE_LOADED, "a copy should get a new id but was ${c.lastClaim}")
                    val id = c.identity!!.id
                    helper.assertTrue(!Files.exists(store.directoryOf(id)), "claim should not create the directory of the new id $id")
                }
                for ((i, c) in unknown.withIndex()) {
                    helper.assertTrue(c.lastClaim == ClaimResult.KEPT, "an unknown id should be kept but was ${c.lastClaim}")
                    helper.assertTrue(c.identity?.id == unknownIds[i], "the unknown id should stay")
                    helper.assertTrue(!Files.exists(store.directoryOf(unknownIds[i])), "claim should not write owner.bin of ${unknownIds[i]}")
                }
                helper.assertTrue(!Files.exists(store.directoryOf(originalId)), "claim should not write owner.bin of the original")
                helper.assertTrue(store.mainOwnerReads == reads, "claim should not read owner.bin: ${store.mainOwnerReads - reads} reads")
                for (pos in COPIES + UNKNOWN + ORIGINAL) helper.setBlock(pos, Blocks.AIR)
                helper.succeed()
            }
        }
    }

    /**
     * 読みの要る claim（#869）: 覚えていない ID（再起動の後と同じ）の台は、`onLoad` で claim を待ちにし、メインスレッドで `owner.bin` を
     * 読まない。待つ間は ID も判定もなく、索引にも入らない。後の tick に、同じ ID の写しは来た順に確定し（先の台が KEPT、後の台が重複）、
     * 待っている間に外した台は索引に残らない。覚えている ID の台は、同じ tick でもその場で決まる（動かした先なので引き取る）
     */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = CLAIM_DECIDE_TIMEOUT_TICKS, batch = "kibicomputers_claim_io")
    fun claimsThatNeedAReadWaitOffTheMainThread(helper: GameTestHelper) {
        val store: MachineSaveStore = WorldMachineSaves.current ?: run {
            helper.fail("no machine save store")
            return
        }
        val forgotten = UUID.randomUUID()
        val removedId = UUID.randomUUID()
        val knownId = UUID.randomUUID()
        val seeds = listOf(place(helper, COPIES[0], forgotten), place(helper, COPIES[1], removedId), place(helper, COPIES[2], knownId))
        val start = helper.tick
        var phase = 0
        var wait: WallClockWait? = null
        var reads = 0L
        var deferredBefore = 0L
        var placed: List<CaseBlockEntity> = emptyList()
        // onEachTick は最初に1回だけ登録する（runAfterDelay の中で登録すると、GameTest の予定の表を回している途中に足すことになり、
        // 外側の予定がもう一度走ることがある）
        helper.onEachTick {
            when (phase) {
                0 -> {
                    if (helper.tick < start + 2) return@onEachTick
                    helper.assertTrue(seeds.all { it.lastClaim == ClaimResult.KEPT }, "the seeds should keep their ids: ${seeds.map { it.lastClaim }}")
                    // 外して、覚えている owner.bin を忘れる（再起動の後と同じ。knownId は覚えたまま）
                    for (pos in COPIES.take(3)) helper.setBlock(pos, Blocks.AIR)
                    store.forgetOwnerForTest(forgotten)
                    store.forgetOwnerForTest(removedId)
                    reads = store.mainOwnerReads
                    deferredBefore = store.deferredClaims
                    placed = listOf(
                        place(helper, UNKNOWN[0], forgotten),
                        place(helper, UNKNOWN[1], forgotten),
                        place(helper, UNKNOWN[2], removedId),
                        place(helper, UNKNOWN[3], knownId),
                    )
                    phase = 1
                }
                1 -> {
                    val (first, second, removed, known) = placed
                    if (!first.isLoadedOnServer) return@onEachTick
                    // onLoad の tick（決まるのは次の tick の始め）
                    for (be in listOf(first, second, removed)) {
                        helper.assertTrue(be.isClaimDeferred, "the claim at ${be.blockPos} should wait for owner.bin")
                        helper.assertTrue(be.lastClaim == null && be.identity == null, "a waiting case has no id yet: ${be.lastClaim}, ${be.identity}")
                    }
                    helper.assertTrue(store.index.ownerOf(forgotten) == null, "waiting claims should not be indexed")
                    // 数え口は置き場で共有で、同じバッチのほかのテストの待ちも入りうるので、少なくとも 3 を見る（台ごとの待ちは上で見た）
                    helper.assertTrue(store.deferredClaims - deferredBefore >= 3L, "three claims should wait: ${store.deferredClaims - deferredBefore}")
                    helper.assertTrue(known.lastClaim == ClaimResult.TAKEN_OVER && !known.isClaimDeferred, "a remembered id is decided at once: ${known.lastClaim}")
                    // 待っている間に外す
                    helper.setBlock(UNKNOWN[2], Blocks.AIR)
                    wait = claimDecideWait()
                    phase = 2
                }
                2 -> {
                    val (first, second, removed) = placed
                    if (first.isClaimDeferred || second.isClaimDeferred) {
                        val w = wait!!
                        if (!w.pace()) helper.fail("the waiting claims should be decided: ${claimDecideDiagnostics(store, w, listOf(first, second))}")
                        return@onEachTick
                    }
                    phase = 3
                    helper.assertTrue(first.lastClaim == ClaimResult.KEPT, "the first case should keep the id but was ${first.lastClaim}")
                    helper.assertTrue(first.identity?.id == forgotten, "the first case should keep $forgotten: ${first.identity}")
                    helper.assertTrue(
                        second.lastClaim == ClaimResult.NEW_ID_DUPLICATE_LOADED,
                        "the second copy should get a new id but was ${second.lastClaim}",
                    )
                    helper.assertTrue(store.index.ownerOf(forgotten) == first.owner, "the first case should be indexed")
                    helper.assertTrue(!removed.isClaimDeferred && store.index.ownerOf(removedId) == null, "a removed waiting case should not be indexed")
                    helper.assertTrue(store.mainOwnerReads == reads, "claim should not read owner.bin on the main thread: ${store.mainOwnerReads - reads} reads")
                    for (pos in UNKNOWN) helper.setBlock(pos, Blocks.AIR)
                    helper.succeed()
                }
            }
        }
    }

    /**
     * 待つ間の台（#869）: 取り出さず（`captureAndSubmit` が `null`）、電源ボタンも効かない（状態が変わらない）。アンロード
     * （`onChunkUnloaded`）で待ちを取り消し、読みが終わっても確定しない（索引に入らない・ID がつかない・順番待ちに入らない）。
     *
     * 「読みが終わった」は tick の数ではなく、取り消した後に置いた対照の台の確定で見る（#912）。GameTest のサーバーは全速で tick を回すので、
     * 数 tick 待つだけでは読みが終わる前に確かめてしまう。取り消した読みは、`forgetReads` が読み手の列（`sideQueue`）から外すので、読み手が開く前に消えて読み手の口を
     * 呼ばないことがあり、「口が呼ばれた」も終わりの印にできない。そこで、取り消した台の読みが列の外の読み手に回ったことを数え口
     * （`sideOwnerReadRequests`）で見てから、仕事のない別の ID（対照の台）の読みを同じ読み手に頼む。読み手は置き場に 1 本で、頼みも結果も
     * 来た順に流す（FIFO）ので、対照の台が確定した tick には、取り消した読みは読み手を過ぎていて、結果があれば同じかそれより前の
     * `pollDeferredClaims` で捨てられている。その tick に「確定しない」を確かめる。
     *
     * この論拠（取り消した読みと対照の読みが同じ 1 本の読み手を通る）を数え口で確かめるには、ほかのテストの読みが数え口に混ざらないことが
     * 要る（数え口は置き場で共有）。そこで専用のバッチにして（同じバッチのテストは同時に走るが、別のバッチは直列）、増えた数を
     * ちょうど 1（取り消す台）・2（対照の台を足した後）で見る。対照の読みが書き込みのスレッドの列に回ると数え口は増えないので落ちる
     */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = CLAIM_DECIDE_TIMEOUT_TICKS, batch = "claim_io_cancel")
    fun deferredClaimCaseIsInertAndUnloadCancelsIt(helper: GameTestHelper) {
        val store: MachineSaveStore = WorldMachineSaves.current ?: run {
            helper.fail("no machine save store")
            return
        }
        val id = UUID.randomUUID()
        store.forgetOwnerForTest(id)
        val sideBefore = store.sideOwnerReadRequests
        val be = place(helper, ORIGINAL, id, poweredOn = true)
        val controlId = UUID.randomUUID()
        var control: CaseBlockEntity? = null
        var wait: WallClockWait? = null
        var phase = 0
        helper.onEachTick {
            when (phase) {
                0 -> {
                    if (!be.isLoadedOnServer) return@onEachTick
                    helper.assertTrue(be.isClaimDeferred, "the claim should wait for owner.bin")
                    // 仕事のない ID なので、読みは列の外の読み手に回る（専用のバッチなので、数え口の増えはこの台の 1 件だけ）
                    helper.assertTrue(
                        store.sideOwnerReadRequests - sideBefore == 1L,
                        "the read should go to the side reader: ${store.sideOwnerReadRequests - sideBefore}",
                    )
                    helper.assertTrue(be.computer.isRestorePending, "a powered-on case shows the restore wait: ${be.computer}")
                    helper.assertTrue(!ServerMachines.isRestoreQueued(be), "a waiting case should not be offered to the restore queue")
                    // 状態表の S03×E08: マシンがないので、自動保存の周期に入れない
                    helper.assertTrue(be !in ServerMachines.autosaveCandidates(), "a waiting case should not join the autosave cycle")
                    val status = be.computer.status
                    for (policy in CapturePolicy.entries) {
                        helper.assertTrue(be.captureAndSubmit(policy) == null, "a waiting case should not be captured ($policy)")
                    }
                    helper.assertTrue(be.currentIdentity == null, "capturing should not assign a new id: ${be.currentIdentity}")
                    helper.assertTrue(be.pressPowerButton() == status, "the power button should not work while the claim waits")
                    helper.assertTrue(
                        be.computer.machine == null && be.computer.isRestorePending && be.isClaimDeferred,
                        "the power button should change nothing: ${be.computer}",
                    )
                    // チャンクのアンロード
                    be.onChunkUnloaded()
                    helper.assertTrue(!be.isClaimDeferred && !store.isClaimDeferred(be.residence), "unloading should cancel the waiting claim")
                    // 対照の台: 取り消した読みより後に、同じ読み手に読みを頼む（onLoad は取り消しより後に来る）
                    store.forgetOwnerForTest(controlId)
                    control = place(helper, COPIES[0], controlId)
                    phase = 1
                }
                1 -> {
                    val c = control!!
                    if (!c.isLoadedOnServer) return@onEachTick
                    helper.assertTrue(c.isClaimDeferred, "the control claim should wait for owner.bin")
                    helper.assertTrue(
                        store.sideOwnerReadRequests - sideBefore == 2L,
                        "both reads (and only those) should go to the side reader: ${store.sideOwnerReadRequests - sideBefore}",
                    )
                    wait = claimDecideWait()
                    phase = 2
                }
                2 -> {
                    val c = control!!
                    if (c.isClaimDeferred) {
                        val w = wait!!
                        if (!w.pace()) helper.fail("the control claim should be decided: ${claimDecideDiagnostics(store, w, listOf(c), helper)}")
                        return@onEachTick
                    }
                    phase = 3
                    helper.assertTrue(
                        c.lastClaim == ClaimResult.KEPT && c.identity?.id == controlId,
                        "the control should keep its id: ${c.lastClaim}, ${c.identity}",
                    )
                    // 取り消した待ちは、読みが終わっても確定しない
                    helper.assertTrue(be.identity == null && be.lastClaim == null, "a cancelled claim should not be decided: ${be.identity}, ${be.lastClaim}")
                    helper.assertTrue(store.index.ownerOf(id) == null, "a cancelled claim should not be indexed")
                    helper.assertTrue(!store.isClaimDeferred(be.residence), "a cancelled claim should not wait again")
                    helper.assertTrue(!ServerMachines.isRestoreQueued(be), "a cancelled claim should not join the restore queue")
                    helper.setBlock(ORIGINAL, Blocks.AIR)
                    helper.setBlock(COPIES[0], Blocks.AIR)
                    helper.succeed()
                }
            }
        }
    }

    /**
     * `onLoad` で待ちになって、順番待ちへの offer を見送った台（印だけ立てた）が、待つ間の `loadAdditional`（`/data merge`）でメモリで
     * 決まる値（形の合わない ID）に出し直されると、その場で確定して順番待ちに入る（`onDeferredClaim` は来ないので、見送った offer を
     * ここで出す。入らないと、FULL の出入りかアンロードまで復元されない）。ID を消した（生の値がなくなった）ときも同じ
     */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = 100, batch = "kibicomputers_claim_io")
    fun reclaimDuringTheWaitOffersTheSkippedRestore(helper: GameTestHelper) {
        val store: MachineSaveStore = WorldMachineSaves.current ?: run {
            helper.fail("no machine save store")
            return
        }
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        store.forgetOwnerForTest(first)
        store.forgetOwnerForTest(second)
        val invalid = place(helper, COPIES[0], first, poweredOn = true)
        val removed = place(helper, COPIES[1], second, poweredOn = true)
        helper.onEachTick {
            if (!invalid.isLoadedOnServer || !removed.isLoadedOnServer) return@onEachTick
            for (be in listOf(invalid, removed)) {
                helper.assertTrue(be.isClaimDeferred && be.computer.isRestorePending, "the claim should wait: ${be.computer}")
                helper.assertTrue(!ServerMachines.isRestoreQueued(be), "a waiting case should not be offered yet")
            }
            // 生の値が、メモリで決まる値（形の合わない ID・ID なし）に変わる
            invalid.loadWithComponents(rawTag(helper, invalid, "not-a-uuid", true), helper.level.registryAccess())
            removed.loadWithComponents(rawTag(helper, removed, null, true), helper.level.registryAccess())
            helper.assertTrue(
                !invalid.isClaimDeferred && invalid.lastClaim == ClaimResult.NEW_ID_INVALID,
                "the invalid id should be decided at once: ${invalid.lastClaim}",
            )
            helper.assertTrue(!removed.isClaimDeferred, "a case without an id should not wait")
            for (be in listOf(invalid, removed)) {
                helper.assertTrue(!store.isClaimDeferred(be.residence), "the old wait should be cancelled")
                helper.assertTrue(ServerMachines.isRestoreQueued(be), "the skipped restore should be offered when the claim is decided: ${be.computer}")
            }
            helper.setBlock(COPIES[0], Blocks.AIR)
            helper.setBlock(COPIES[1], Blocks.AIR)
            helper.succeed()
        }
    }

    /**
     * ID のないまま復元の順番待ちに入っている台が、`/data merge` で（読みの要る）ID を得て待ちになると、順番待ちから外れる
     * （ID のないまま順番が来ると冷えた起動になる）。確定したら、その ID で順番待ちに入り直す
     */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = CLAIM_DECIDE_TIMEOUT_TICKS, batch = "kibicomputers_claim_io")
    fun claimDeferredWhileQueuedLeavesTheRestoreQueue(helper: GameTestHelper) {
        val store: MachineSaveStore = WorldMachineSaves.current ?: run {
            helper.fail("no machine save store")
            return
        }
        val id = UUID.randomUUID()
        store.forgetOwnerForTest(id)
        val be = place(helper, ORIGINAL, null, poweredOn = true)
        var phase = 0
        var wait: WallClockWait? = null
        helper.onEachTick {
            when (phase) {
                0 -> {
                    if (!be.isLoadedOnServer) return@onEachTick
                    helper.assertTrue(!be.isClaimDeferred && ServerMachines.isRestoreQueued(be), "a case without an id should be queued: ${be.computer}")
                    be.loadWithComponents(rawTag(helper, be, id.toString(), true), helper.level.registryAccess())
                    helper.assertTrue(be.isClaimDeferred, "the new id should need a read")
                    helper.assertTrue(!ServerMachines.isRestoreQueued(be), "a waiting case should leave the restore queue")
                    helper.assertTrue(be.computer.isRestorePending, "the restore wait should stay visible: ${be.computer}")
                    wait = claimDecideWait()
                    phase = 1
                }
                1 -> {
                    if (be.isClaimDeferred) {
                        val w = wait!!
                        if (!w.pace()) helper.fail("the waiting claim should be decided: ${claimDecideDiagnostics(store, w, listOf(be))}")
                        return@onEachTick
                    }
                    helper.assertTrue(be.identity?.id == id, "the case should keep the merged id: ${be.identity}, ${be.lastClaim}")
                    helper.assertTrue(
                        ServerMachines.isRestoreQueued(be) || be.restoreStarts == 1,
                        "the case should join the restore queue after the claim is decided: ${be.computer}",
                    )
                    helper.setBlock(ORIGINAL, Blocks.AIR)
                    helper.succeed()
                }
            }
        }
    }

    /**
     * 状態表の S03×E18 → S03×E05: 電源の入っていた台が claim の待ちの間に起動に要る部品を抜かれると、印と `poweredOn` を下ろして
     * ERROR（`MISSING_PARTS`）にするが、claim の待ちは続く（S03 のまま）。部品を戻して電源ボタンを押しても効かない
     * （`pressPowerButton` の `isClaimDeferred` の守り。部品が足りないままだと、守りがなくても MISSING_PARTS で同じに見えるので、
     * 戻してから押す）。確定しても `poweredOn` が偽なので
     * 順番待ちに入らず、ERROR のまま（S02）
     */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = CLAIM_DECIDE_TIMEOUT_TICKS, batch = "kibicomputers_claim_io")
    fun pullingAPartWhileTheClaimWaitsKeepsTheWait(helper: GameTestHelper) {
        val store: MachineSaveStore = WorldMachineSaves.current ?: run {
            helper.fail("no machine save store")
            return
        }
        val id = UUID.randomUUID()
        store.forgetOwnerForTest(id)
        // 部品を挿してから NBT を読ませる（読み込む前の電源は OFF なので、部品の変更は何もしない）
        helper.setBlock(ORIGINAL, KiBiBlocks.CASES.getValue(CaseTier.BASIC).get())
        val be = helper.getBlockEntity<CaseBlockEntity>(ORIGINAL)
        for (kind in PartKind.entries.filter { it.required && it != PartKind.BOOT }) {
            be.parts.setStackInSlot(be.tier.firstSlot(kind), ItemStack(Items.IRON_INGOT))
        }
        be.loadWithComponents(rawTag(helper, be, id.toString(), true), helper.level.registryAccess())
        var phase = 0
        var wait: WallClockWait? = null
        helper.onEachTick {
            when (phase) {
                0 -> {
                    if (!be.isLoadedOnServer) return@onEachTick
                    helper.assertTrue(be.isClaimDeferred && be.computer.isRestorePending, "the claim should wait: ${be.computer}")
                    helper.assertTrue(
                        be.computer.status == ComputerStatus.RUNNING && be.computer.error == null &&
                            be.computer.missingParts.isEmpty() && be.computer.poweredOn,
                        "the parts should be complete: ${be.computer}",
                    )
                    be.parts.setStackInSlot(be.tier.firstSlot(PartKind.CPU), ItemStack.EMPTY)
                    helper.assertTrue(
                        be.computer.status == ComputerStatus.ERROR && be.computer.error == ComputerError.MISSING_PARTS,
                        "pulling the CPU should show the missing parts: ${be.computer}",
                    )
                    helper.assertTrue(!be.computer.poweredOn && !be.computer.isRestorePending, "the power should be off: ${be.computer}")
                    helper.assertTrue(be.isClaimDeferred, "the claim should keep waiting")
                    // 部品を戻して、電源ボタンが起動できる形にしてから押す。待ちの守り（isClaimDeferred）がなければ、ここで turnOn が
                    // 部品がそろったと見てマシンを作る（部品が足りないままでは、守りがなくても MISSING_PARTS になって見分けがつかない）
                    be.parts.setStackInSlot(be.tier.firstSlot(PartKind.CPU), ItemStack(Items.IRON_INGOT))
                    helper.assertTrue(
                        be.computer.status == ComputerStatus.ERROR && be.computer.machine == null,
                        "putting the part back should not start anything: ${be.computer}",
                    )
                    helper.assertTrue(be.pressPowerButton() == ComputerStatus.ERROR, "the power button should not work while the claim waits")
                    helper.assertTrue(
                        be.computer.machine == null && be.computer.status == ComputerStatus.ERROR && !be.computer.poweredOn,
                        "the power button should create no machine: ${be.computer}",
                    )
                    helper.assertTrue(be.isClaimDeferred, "the claim should keep waiting")
                    wait = claimDecideWait()
                    phase = 1
                }
                1 -> {
                    if (be.isClaimDeferred) {
                        val w = wait!!
                        if (!w.pace()) helper.fail("the waiting claim should be decided: ${claimDecideDiagnostics(store, w, listOf(be))}")
                        return@onEachTick
                    }
                    phase = 2
                    helper.assertTrue(be.lastClaim == ClaimResult.KEPT && be.identity?.id == id, "the case should keep its id: ${be.lastClaim}")
                    helper.assertTrue(!ServerMachines.isRestoreQueued(be), "a powered-off case should not be queued: ${be.computer}")
                    helper.assertTrue(
                        be.computer.status == ComputerStatus.ERROR && be.computer.error == ComputerError.MISSING_PARTS && be.computer.machine == null,
                        "the case should stay in the error: ${be.computer}",
                    )
                    removeCaseWithoutDrops(helper.level, helper.absolutePos(ORIGINAL))
                    helper.succeed()
                }
            }
        }
    }

    /**
     * 確定を受け取ったときに、もう待ちでない台（#869。`onDeferredClaim` の守り）: 置き場が入れた索引の項を外して捨て、ID も判定もつけない。
     * 消えた台（`setRemoved` の後）に届いたときも同じ。ふつうは取り消しが置き場の待ちも外すので来ないが、来ても索引に残らない
     */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = 100, batch = "kibicomputers_claim_drop")
    fun deferredClaimForACaseNoLongerWaitingIsDropped(helper: GameTestHelper) {
        val store: MachineSaveStore = WorldMachineSaves.current ?: run {
            helper.fail("no machine save store")
            return
        }
        val idle = place(helper, COPIES[0], null)
        val removed = place(helper, COPIES[1], null)
        var done = false
        helper.onEachTick {
            if (done || !idle.isLoadedOnServer || !removed.isLoadedOnServer) return@onEachTick
            done = true
            // 待っていない台: 置き場が確定して索引に入れた（のと同じ）結果が届く
            val idleId = UUID.randomUUID()
            val idleOwner = idle.owner!!
            val idleClaim = store.claim(idleId.toString(), 0, 0, idleOwner)
            helper.assertTrue(store.index.ownerOf(idleId) == idleOwner, "the store should index the decided claim")
            helper.assertTrue(!idle.isClaimDeferred, "the case should not wait")
            idle.onDeferredClaim(idleClaim)
            helper.assertTrue(idle.identity == null && idle.lastClaim == null, "a case not waiting should ignore it: ${idle.identity}, ${idle.lastClaim}")
            helper.assertTrue(store.index.ownerOf(idleId) == null, "the dropped claim should leave the index")
            helper.assertTrue(!ServerMachines.isRestoreQueued(idle), "a dropped claim should not offer a restore")
            // 消えた台
            val removedOwner = removed.owner!!
            helper.setBlock(COPIES[1], Blocks.AIR)
            helper.assertTrue(removed.isRemoved, "the case should be removed")
            val removedId = UUID.randomUUID()
            val removedClaim = store.claim(removedId.toString(), 0, 0, removedOwner)
            helper.assertTrue(store.index.ownerOf(removedId) == removedOwner, "the store should index the decided claim")
            removed.onDeferredClaim(removedClaim)
            helper.assertTrue(removed.identity == null, "a removed case should ignore it: ${removed.identity}")
            helper.assertTrue(store.index.ownerOf(removedId) == null, "the claim of a removed case should leave the index")
            helper.setBlock(COPIES[0], Blocks.AIR)
            helper.succeed()
        }
    }

    /**
     * claim が `owner.bin` の読みを待つ間にプレイヤーが壊した台（#1223。状態表の S03×E16）: 待ちは確定したら消す待ちになり、
     * その ID が自分のもの（ここでは運んだ先の引き取り。`TAKEN_OVER`）に決まると、ディレクトリを消す。壊した台は索引に残らず、
     * 同じ tick に置いた同じ ID の写しは、重複でなく、消した ID の持ち主として `KEPT` になる
     */
    @JvmStatic
    @GameTest(template = SmokeGameTests.EMPTY, timeoutTicks = CLAIM_DECIDE_TIMEOUT_TICKS + 20)
    fun breakingADeferredClaimDeletesTheSavesOnceOwned(helper: GameTestHelper) {
        val store: MachineSaveStore = WorldMachineSaves.current ?: run {
            helper.fail("no machine save store")
            return
        }
        val id = UUID.randomUUID()
        val dir = store.directoryOf(id)
        // 前の位置（運ぶ前）の持ち主の owner.bin と世代。覚えていない ID にする（再起動の後と同じ）
        OwnerRecord.write(dir.resolve(OwnerRecord.FILE_NAME), OwnerRecord(0, MachineOwner("minecraft:overworld", 0, -1000, 0)))
        Files.write(dir.resolve("1.gen"), byteArrayOf(1))
        store.forgetOwnerForTest(id)
        val broken = place(helper, ORIGINAL, id)
        var copy: CaseBlockEntity? = null
        var wait: WallClockWait? = null
        var phase = 0
        helper.onEachTick {
            when (phase) {
                0 -> {
                    if (!broken.isLoadedOnServer) return@onEachTick
                    helper.assertTrue(broken.isClaimDeferred, "the claim should wait for owner.bin")
                    val abs = helper.absolutePos(ORIGINAL)
                    val state = helper.level.getBlockState(abs)
                    state.block.playerWillDestroy(helper.level, abs, state, helper.makeMockPlayer(GameType.SURVIVAL))
                    helper.setBlock(ORIGINAL, Blocks.AIR)
                    helper.assertTrue(!broken.isClaimDeferred && !store.isClaimDeferred(broken.residence), "the broken case should not wait as itself")
                    helper.assertTrue(Files.exists(dir), "the directory should stay until the claim is decided")
                    helper.assertTrue(store.seenThisSession(id), "the id should stay seen while the claim waits")
                    // 同じ ID の写しは、壊した台の待ちの後ろに並ぶ
                    copy = place(helper, COPIES[0], id)
                    wait = claimDecideWait()
                    phase = 1
                }
                1 -> {
                    val c = copy!!
                    val w = wait!!
                    if (c.isClaimDeferred || Files.exists(dir)) {
                        if (!w.pace()) {
                            helper.fail(
                                "the claim should be decided and the directory deleted (exists=${Files.exists(dir)}): " +
                                    claimDecideDiagnostics(store, w, listOf(c), helper),
                            )
                        }
                        return@onEachTick
                    }
                    phase = 2
                    helper.assertTrue(
                        c.lastClaim == ClaimResult.KEPT && c.identity?.id == id,
                        "the copy should keep the deleted id, not be a duplicate: ${c.lastClaim}, ${c.identity}",
                    )
                    helper.assertTrue(store.index.ownerOf(id) == c.owner, "only the copy should be indexed: ${store.index.ownerOf(id)}")
                    helper.assertTrue(broken.identity == null && broken.lastClaim == null, "the broken case should get nothing")
                    helper.setBlock(COPIES[0], Blocks.AIR)
                    helper.succeed()
                }
            }
        }
    }
}
