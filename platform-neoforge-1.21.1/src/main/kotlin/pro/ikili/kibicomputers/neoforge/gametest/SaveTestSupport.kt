package pro.ikili.kibicomputers.neoforge.gametest

import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.gametest.framework.GameTestInfo
import net.minecraft.gametest.framework.GameTestListener
import net.minecraft.gametest.framework.GameTestRunner
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.Blocks
import pro.ikili.kibicomputers.core.persist.AutosaveRotation
import pro.ikili.kibicomputers.core.persist.CapturePolicy
import pro.ikili.kibicomputers.core.persist.MachineIdentity
import pro.ikili.kibicomputers.core.persist.MachineSaveConfig
import pro.ikili.kibicomputers.core.persist.MachineSaveStore
import pro.ikili.kibicomputers.core.persist.MachineSnapshot
import pro.ikili.kibicomputers.core.persist.SaveReadiness
import pro.ikili.kibicomputers.neoforge.computer.CaseBlockEntity
import pro.ikili.kibicomputers.neoforge.machine.ServerMachines
import pro.ikili.kibicomputers.neoforge.machine.WorldMachineSaves
import java.io.DataInputStream
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * GameTest 用: 離れたチャンク（強制読み込みを外したあと、だれも見ない場所）に置いたケースを、落とし物を出さずに片付ける（#746）。
 * `setBlock(AIR)` は `CaseBlock.onRemove` で部品を1スロットずつ落とす。そのまま強制読み込みを外すと、落とし物はチャンクと一緒に残り
 * （6000 tick）、あとで同じチャンクを読み込んだほかのテストの「落とし物を数える」確かめに出てくる。
 * 落とした後に探して消す方式は、エンティティのセクションがまだ見えない（チャンクの FULL への昇格が後からメインスレッドに積まれる）と
 * 落とし物が検索に出ず、消せないまま残る（実際に 0 件だった）。そのため、ブロックを消す前に部品を空にして、落とす物をなくす
 */
internal fun removeCaseWithoutDrops(level: ServerLevel, pos: BlockPos) {
    val be = checkNotNull(level.getBlockEntity(pos) as? CaseBlockEntity) { "there should be a case at $pos" }
    for (i in 0 until be.parts.slots) be.parts.setStackInSlot(i, ItemStack.EMPTY)
    level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3)
}

/**
 * GameTest 用: [be] を取り出して書き込みに回し、書き込みのスレッドが空になるのを待って完了を受け取る（#84 の前の同期の書き込みと同じに見える）
 *
 * @return 予約した書き込みの回数（世代のファイルと、振ったときの `owner.bin`）。取り出さなければ 0
 */
internal fun saveNow(be: CaseBlockEntity, policy: CapturePolicy): Int {
    val writes = be.captureAndSubmit(policy)?.writes ?: 0
    ServerMachines.drainSaves()
    return writes
}

/**
 * READY を待って書いた結果（#979）。[saveWhenReady] を `thenWaitUntil` の中で呼んで埋め、続く `thenExecute` の [take] で取り出す
 * （書いた後の確かめをやり直しの外に置き、本物の失敗をタイムアウトまで繰り返さない。PR #977 と同じ形）
 */
internal class ReadySave {
    var tag: CompoundTag? = null
    var failure: Throwable? = null

    /** READY の後の書き込みの回数（書くまでは null）。0 回以下は [take] が GameTest の失敗として落とす */
    var writes: Int? = null
    var identity: MachineIdentity? = null

    /**
     * 書けたケースの NBT を返す。READY の後の書き込みが失敗していれば落とす。READY で取り出したので、写しの中で殺したプロセスはない
     * （起こし直した sh が答えて復元を確かめたことにならない）ことを、世代のファイルの `killedPids` で確かめる
     */
    fun take(helper: GameTestHelper): CompoundTag {
        failure?.let { throw IllegalStateException("saving the machine at a wait point should not fail", it) }
        // 0 回は GameTestAssertException（assertTrue）で落とす。ほかの例外を投げるとサーバーごと落ちる
        helper.assertTrue(writes != null && writes!! > 0, "the case should be saved but wrote $writes")
        helper.assertTrue(tag != null && identity != null, "the case should be saved")
        val id = identity!!
        val file = WorldMachineSaves.current!!.generationFile(id.id, id.generation)
        val snapshot = DataInputStream(Files.newInputStream(file).buffered()).use { MachineSnapshot.readFrom(it) }
        helper.assertTrue(snapshot.killedPids.isEmpty(), "no process should be killed in the copy: ${snapshot.killedPids}")
        return tag!!
    }
}

/**
 * `thenWaitUntil` の中で呼ぶ: 止めてから保存の判定を見て、READY なら止めたまま書き、ケースの NBT を [save] に入れる。
 * READY でなければ放して落とし、次の tick にやり直させる（止めたままだと燃料待ちが起こされず、READY に近づかないことがある）。
 * 止めた後は新しい step が始まらないので、確かめた判定のまま写しが取られる。READY の後の書き込みの失敗（0 回か例外）は
 * [save] に覚えて落とさない（やり直すと世代が tick ごとに増える）。[ReadySave.take] が落とす。
 * 書く tick のうちに続く `thenExecute` も走る（成功した event は同じ tick に続けて走る）ので、置き直しを `onLoad` の前に行える
 */
internal fun saveWhenReady(helper: GameTestHelper, be: CaseBlockEntity, save: ReadySave) {
    if (save.tag != null || save.failure != null || save.writes != null) return
    be.computer.prepareUnload()
    try {
        val readiness = be.computer.saveReadiness()
        helper.assertTrue(readiness == SaveReadiness.READY, "the machine should be at a wait point but was $readiness")
        try {
            val writes = saveNow(be, CapturePolicy.KILL_TRANSIENT)
            save.writes = writes
            if (writes <= 0) return
        } catch (e: Exception) {
            save.failure = e
            return
        }
    } finally {
        be.computer.endQuiesce()
    }
    save.identity = be.identity
    save.tag = be.saveWithFullMetadata(helper.level.registryAccess())
}

/**
 * GameTest 用: 書き込みのスレッドを止めておく仕事を差し込む（#84）。[close] で放す。
 *
 * [helper] を渡さないときは、同じ tick の中で放すこと（ほかのテストの [ServerMachines.drainSaves] がメインスレッドで待つため。`use {}` で囲む）。
 * 放し忘れても、壁時計の [SHORT_LIMIT_SECONDS] で書き込みのスレッドが動き出す。
 *
 * [helper] を渡すと、tick をまたいで止めてよい（#854）。テストが終わったとき（成功・失敗・タイムアウト）に必ず放すので、
 * 上限は、重いマシンで tick の待ちより先に切れない長さ（[HELD_LIMIT_SECONDS]）にする。tick を待つ間に壁時計の上限でゲートが勝手に開くと、
 * 完了が先に届いて「止めている間は完了しない」の確かめが落ちる。ほかのテストと同じバッチにしない（並ぶテストの [ServerMachines.drainSaves] が待つ）
 */
internal class WriterGate(helper: GameTestHelper? = null) : AutoCloseable {
    private val latch = CountDownLatch(1)

    init {
        val writer = checkNotNull(WorldMachineSaves.writer) { "the server should have a save writer" }
        val limit = if (helper == null) SHORT_LIMIT_SECONDS else HELD_LIMIT_SECONDS
        check(writer.execute(UUID.randomUUID()) { latch.await(limit, TimeUnit.SECONDS) }) { "the save writer should accept a task" }
        helper?.testInfo?.addListener(
            object : GameTestListener {
                override fun testStructureLoaded(info: GameTestInfo) {}

                override fun testPassed(info: GameTestInfo, runner: GameTestRunner) = close()

                override fun testFailed(info: GameTestInfo, runner: GameTestRunner) = close()

                override fun testAddedForRerun(old: GameTestInfo, new: GameTestInfo, runner: GameTestRunner) {}
            },
        )
    }

    override fun close() {
        latch.countDown()
    }

    private companion object {
        /** 同じ tick の中で放すゲートを、放し忘れても書き込みのスレッドが止まりきらない上限 */
        const val SHORT_LIMIT_SECONDS = 30L

        /** テストの終わりに必ず放すゲートの、念のための上限 */
        const val HELD_LIMIT_SECONDS = 1_800L
    }
}

/**
 * GameTest 用: [ServerMachines.saveConfig] を、テストが終わったとき（成功・失敗・タイムアウト）に [original] へ戻す（#872）。
 * 設定を変えたテストが途中で落ちると、成功の経路の戻しを通らず、後のバッチの復元のテストが変えた値のまま走って連鎖して落ちる。
 * 成功の経路で途中に戻すテストは、その戻しも残してよい（同じ値をもう一度入れるだけ）
 */
internal fun restoreSaveConfigWhenDone(helper: GameTestHelper, original: MachineSaveConfig) {
    helper.testInfo.addListener(
        object : GameTestListener {
            override fun testStructureLoaded(info: GameTestInfo) {}

            override fun testPassed(info: GameTestInfo, runner: GameTestRunner) {
                ServerMachines.saveConfig = original
            }

            override fun testFailed(info: GameTestInfo, runner: GameTestRunner) {
                ServerMachines.saveConfig = original
            }

            override fun testAddedForRerun(old: GameTestInfo, new: GameTestInfo, runner: GameTestRunner) {}
        },
    )
}

/** GameTest 用: テストが終わったとき（成功・失敗・タイムアウト）に、[rotation] が止めている台を放す（忘れると台が止まったまま残る） */
internal fun clearRotationWhenDone(helper: GameTestHelper, rotation: AutosaveRotation<CaseBlockEntity>) {
    helper.testInfo.addListener(
        object : GameTestListener {
            override fun testStructureLoaded(info: GameTestInfo) {}

            override fun testPassed(info: GameTestInfo, runner: GameTestRunner) = rotation.clear()

            override fun testFailed(info: GameTestInfo, runner: GameTestRunner) = rotation.clear()

            override fun testAddedForRerun(old: GameTestInfo, new: GameTestInfo, runner: GameTestRunner) {}
        },
    )
}

/**
 * GameTest 用: 列の外の `owner.bin` の読み手（#877）を止めておく。[WriterGate] は書き込みのスレッドだけを止めるので、列の外の読み手に回る claim
 * （その ID の仕事が列にない ID）の読みは止まらない。claim の確定を tick をまたいで待たせたいテストが、[WriterGate] と並べて使う。
 * 読み手は、差し込んだ読みの口で [close] まで待つ（読みはそのあとで走る）。[close] で放して、口を元に戻す。放し忘れても、
 * テストが終わったとき（成功・失敗・タイムアウト）に放す
 */
internal class SideReaderGate(helper: GameTestHelper, private val store: MachineSaveStore) : AutoCloseable {
    private val latch = CountDownLatch(1)
    private val original = store.sideOwnerReader

    init {
        store.sideOwnerReader = { path ->
            latch.await(HELD_LIMIT_SECONDS, TimeUnit.SECONDS)
            original(path)
        }
        helper.testInfo.addListener(
            object : GameTestListener {
                override fun testStructureLoaded(info: GameTestInfo) {}

                override fun testPassed(info: GameTestInfo, runner: GameTestRunner) = close()

                override fun testFailed(info: GameTestInfo, runner: GameTestRunner) = close()

                override fun testAddedForRerun(old: GameTestInfo, new: GameTestInfo, runner: GameTestRunner) {}
            },
        )
    }

    override fun close() {
        latch.countDown()
        // 差し込んだままにしない（ほかのテストの読みが、放した後の口を通るだけで済むように、元に戻す）
        store.sideOwnerReader = original
    }

    private companion object {
        /** テストの終わりに必ず放すゲートの、念のための上限（[WriterGate] と同じ） */
        const val HELD_LIMIT_SECONDS = 1_800L
    }
}

/**
 * GameTest 用: [level] のチャンクのアンロードの列（`ChunkMap.unloadQueue`）に今ある仕事を1回ずつ流す（#854）。
 * バニラの `processUnloads` は、tick に時間が残らないと列を流さない（2,000 件を超えるまで溜める）ので、重いマシンではアンロードを待つテストが
 * 何 tick 待っても進まない。tick に時間が残っていたのと同じことを、テストの中で起こす。
 * 積み直された仕事（#540）は流さずに次の呼び出しに回し、メインスレッドの仕事（`pollTask`）も進めない（ほかの仕事は tick に任せる）。
 * 列の仕事はそのディメンションの全部のチャンクのものなので、並ぶほかのテストのアンロードも早まる（tick に時間が残っていたときと同じで、バニラの範囲の振る舞い）
 */
internal fun runQueuedUnloads(level: ServerLevel) {
    val queue = level.chunkSource.chunkMap.unloadQueue
    repeat(queue.size) { (queue.poll() ?: return).run() }
}

/**
 * GameTest 用: tick をまたぐ待ちを壁時計で打ち切る（#881）。GameTest のサーバーは tick の間で待たない
 * （`GameTestServer.waitUntilNextTick` は積まれた仕事を回すだけ）ので、tick はいつも全速で進み、`timeoutTicks` は壁時計では
 * 1 秒もかからずに尽きうる。そこで、条件が偽の tick ごとに [pace] で最大 [stepMillis] だけ眠り、壁時計の [limitMillis] で打ち切る。
 * 待つ tick は 1 回あたり [stepMillis] 以上かかるので、`timeoutTicks` を `limitMillis / stepMillis` より十分大きくしておけば、
 * 壁時計の上限が必ず先に来る（失敗の文言が「間に合わなかった」理由を出せる）。
 *
 * 眠るのはメインスレッドなので、待つ相手（書き込みのスレッド・列の外の読み手など）がメインスレッドを要しないときだけ使う。
 * 作った時点から測る（待ちに入ったところで作る）
 */
internal class WallClockWait(private val limitMillis: Long, private val stepMillis: Long) {
    private val startNanos = System.nanoTime()

    /** [pace] を呼んだ（待った）tick の数 */
    var ticks: Int = 0
        private set

    /** 作ってからの経過（ミリ秒） */
    val elapsedMillis: Long get() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

    /** 上限を過ぎていれば `false`。過ぎていなければ、残りと [stepMillis] の小さい方だけ眠って `true` */
    fun pace(): Boolean {
        val left = limitMillis - elapsedMillis
        if (left <= 0) return false
        ticks++
        Thread.sleep(minOf(stepMillis, left))
        return true
    }

    override fun toString(): String = "${elapsedMillis}ms over $ticks ticks (limit ${limitMillis}ms)"
}

/**
 * 待ちにした claim の確定を待つ上限（壁時計。#881・#912）。読みは列の外の読み手か、その ID の仕事が残っていれば書き込みのスレッドの列の
 * 後ろで行う（#877）。GameTest のサーバーは tick の間で待たず全速で回すので、tick の数では読みが終わるまでの時間を保証できない。そのため
 * 待つ tick ごとに [CLAIM_DECIDE_STEP_MILLIS] まで眠り（[WallClockWait]）、壁時計で打ち切る。
 * 置き場の待ちの上限 `claimWaitMillis`（既定 30 秒）より短く保つ（長いと、置き場が先に新しい ID にして、原因の分かりにくい失敗になる）
 */
internal const val CLAIM_DECIDE_LIMIT_MILLIS = 20_000

/** 確定を待つ tick に眠る上限（ミリ秒） */
internal const val CLAIM_DECIDE_STEP_MILLIS = 50

/**
 * 確定の待ちに取っておく GameTest の tick の数。待つ tick は 1 回 [CLAIM_DECIDE_STEP_MILLIS] 以上かかるので、この数の tick は壁時計では
 * [CLAIM_DECIDE_LIMIT_MILLIS] の 3 倍（60 秒）より前に尽きない。待ちに入った時点で少なくともこれだけ tick が残っていれば、壁時計の上限が
 * 必ず先に来て、診断の値つきで落ちる（確定の待ちの前に tick を使うテストは、`timeoutTicks` にこの数を足す）
 */
internal const val CLAIM_DECIDE_TIMEOUT_TICKS = CLAIM_DECIDE_LIMIT_MILLIS / CLAIM_DECIDE_STEP_MILLIS * 3

/** 確定の待ちを始める（待ちに入った tick に作る） */
internal fun claimDecideWait() = WallClockWait(CLAIM_DECIDE_LIMIT_MILLIS.toLong(), CLAIM_DECIDE_STEP_MILLIS.toLong())

/** 確定しなかったときの診断（遅れたのか止まったのかを 1 行で見分ける。#852）。[helper] があれば、tick の進みも出す */
internal fun claimDecideDiagnostics(
    store: MachineSaveStore,
    wait: WallClockWait,
    cases: List<CaseBlockEntity>,
    helper: GameTestHelper? = null,
) = "waited $wait; deferred in store=${cases.map { store.isClaimDeferred(it.residence) }}, waitingClaims=${store.waitingClaims}, " +
    "sideOwnerReadRequests=${store.sideOwnerReadRequests}, sideOwnerReadRetries=${store.sideOwnerReadRetries}, " +
    "writerOwnerReadRequests=${store.writerOwnerReadRequests}, deferredClaimTimeouts=${store.deferredClaimTimeouts}, " +
    "claimWaitMillis=${store.claimWaitMillis}" + (helper?.let { ", tick=${it.tick}" } ?: "")
