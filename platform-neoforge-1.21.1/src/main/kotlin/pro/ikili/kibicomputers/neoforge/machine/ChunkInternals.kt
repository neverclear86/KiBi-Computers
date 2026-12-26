package pro.ikili.kibicomputers.neoforge.machine

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap
import net.minecraft.server.level.ChunkHolder
import net.minecraft.server.level.ServerChunkCache
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.chunk.LevelChunk
import java.util.Queue

/**
 * 保存が、チャンクの管理の内側（AT で開けたフィールド）に触る所（#1288）。版ごとの違いはここに集める。すべてメインスレッドで呼ぶ。
 *
 * チャンクの管理を差し替える MOD（Moonrise など）は、使わなくなったバニラのフィールドを `null` にする。Kotlin からは `null` を
 * 許さない型に見えるので、フィールドを読む所では `null` を許す型を明示する
 */
internal object ChunkInternals {
    /** [cache] の、アンロードの列（`ChunkMap.unloadQueue`）。差し替えられていてなければ `null` */
    fun unloadQueue(cache: ServerChunkCache): Queue<Runnable>? = cache.chunkMap.unloadQueue

    /**
     * チャンク [pos] の `ChunkHolder`。`visibleChunkMap`（見える holder）→ `updatingChunkMap`（チケットが戻って、まだ見える表に移っていない）→
     * `pendingUnloads`（アンロード待ち。アンロードの仕事がまだ走っていない）の順に引く（#761）
     */
    fun findHolder(level: ServerLevel, pos: Long): ChunkHolder? {
        val map = level.chunkSource.chunkMap
        val pending: Long2ObjectLinkedOpenHashMap<ChunkHolder>? = map.pendingUnloads
        return map.getVisibleChunkIfPresent(pos) ?: map.getUpdatingChunkIfPresent(pos) ?: pending?.get(pos)
    }

    /**
     * FULL でないままメモリに残る [chunk] に未保存の印を付ける（#761。ADR 0084 の規則 5）。`isUnsaved` を付け、そのチャンクを最新に持つ
     * `ChunkHolder` が見えれば、その `wasAccessibleSinceLastSave` も立て直す。
     * バニラの tick の保存（`ChunkMap.saveChunkIfNeeded`）と `saveAllChunks` は、このフラグが立った holder しか書かず、FULL でない holder の
     * フラグは一度保存を試すと偽になって、FULL に戻るまで立たない。立て直さないと、印がアンロードか停止までディスクに行かない。
     * 立て直した後は、FULL のチャンクの `setChanged` と同じく、tick の急ぎの保存（時間が残る tick に最大 20 チャンク）か自動保存が書く
     * （書いた後、フラグはまた偽になる）。
     *
     * アンロード待ちで `visibleChunkMap` から見えない holder（[findHolder]）のフラグも立てる。アンロードの仕事が走れば、
     * `ChunkMap.save` はフラグを見ずに印だけで書くので、立てても害はない。走る前にチケットが戻ると、バニラはその holder を
     * 使い直す（アンロードの仕事は何もせず終わる）。FULL でない段階で戻ったときは、フラグを立てておかないと、印が次の本物の
     * アンロードか停止までディスクに行かない（#761）。
     * holder の最新のチャンクが [chunk] でなければ（読み込み直した別のチャンク）フラグには触らない。どこにも holder が
     * なければ印だけ付ける。1 回につきハッシュを高々 3 回引くだけ（全 holder はなめない）
     */
    fun markDemotedChunkUnsaved(chunk: LevelChunk) {
        chunk.isUnsaved = true
        val level = chunk.level as? ServerLevel ?: return
        val holder = findHolder(level, chunk.pos.toLong()) ?: return
        // フィールドへの代入（AT で public にした）。同じ名前の public メソッド wasAccessibleSinceLastSave() は読み取り
        if (holder.latestChunk === chunk) holder.wasAccessibleSinceLastSave = true
    }
}
