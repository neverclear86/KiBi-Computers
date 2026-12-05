package pro.ikili.kibicomputers.neoforge.input

import net.minecraft.core.BlockPos
import net.minecraft.core.GlobalPos
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.neoforged.neoforge.common.NeoForge
import net.neoforged.neoforge.event.entity.player.PlayerEvent
import net.neoforged.neoforge.event.server.ServerStoppedEvent
import net.neoforged.neoforge.event.tick.ServerTickEvent
import net.neoforged.neoforge.network.PacketDistributor
import pro.ikili.kibicomputers.core.config.KiBiConfig
import pro.ikili.kibicomputers.core.input.KeyboardInputBudget
import pro.ikili.kibicomputers.core.input.KeyboardSession
import pro.ikili.kibicomputers.neoforge.config.KiBiConfigs
import java.util.Optional
import java.util.UUID

/**
 * キーボードへの入力のセッション（#360）を、サーバーで管理する。サーバーのメインスレッドからだけ使う。
 *
 * - 入力 GUI はサーバーが開く。キーボードか画面の右クリックがサーバーに届いたら（保護 MOD が右クリックのイベントを
 *   取り消したなら届かない）、距離を確かめてセッションを作り、クライアントに開かせる（[open]）
 * - 持ち主と権限（#131、ADR 0131）: キーボードがケースにつながっていれば、そのケースの権限で確かめる。開くとき（アクセスに数え、
 *   保留を昇格する）と、入力のたび・tick ごと（[isValid]）に見るので、つながっていない間に開いたセッションも、持ち主のあるケースに
 *   つながったら閉じる。つながっていないキーボードは誰でも開ける（入力の届く先がない）。キーボード自体は持ち主を持たない
 * - 入力のパケットは、そのプレイヤーの開いているセッションからだけ受け付ける（[receive]）。セッションは1人に1つ
 * - 同じキーボードのセッションを持てるのは、同時に1人だけ（#1200、ADR 0326 の追記）。後から開こうとした人には、使用中と
 *   actionbar に出して開かない。持ち主が続けられない状態なら（[isValid]）、閉じて譲る。画面は全員に同じものを送る（今のまま）
 * - 距離を外れた・キーボードが壊れた・別のディメンションに移った・ログアウトした、などで閉じる（tick ごとに見る。
 *   開いているセッションは GUI を開いている人の数だけなので、待っているだけのコンピューターには負荷がかからない）
 * - 閉じるときに、押したままのキーの離しを合成してキーボードに配る（イベント `key-released` になる。#326、ADR 0326）。
 *   キーボードがマシンから外れるとき（ブロックが壊れた、チャンクのアンロード、つなぎ替え）は、外れる前に閉じるので、
 *   離しは `device-detached` の前に届く（[KeyboardBlockEntity] の `onDisconnected`・`setRemoved` から [closeFor]）
 * - 受け取る量の上限（[KeyboardInputBudget]）は、プレイヤーとキーボードの組ごと。開き直しても戻らないように、
 *   使い切っていない分はログアウトまで覚えておく（満タンに戻ったものは、次に開くときに捨てる）。
 *   値はコンフィグ（#202）から作る。コンフィグを変えた後に開くとき、覚えている予算の値が古ければ作り直す（使った分は戻る）
 */
object KeyboardSessions {
    private class Open(
        val player: ServerPlayer,
        val level: ServerLevel,
        val pos: BlockPos,
        val keyboard: KeyboardBlockEntity,
        val session: KeyboardSession,
    )

    /** プレイヤーの UUID から、開いているセッション */
    private val sessions = HashMap<UUID, Open>()

    /** プレイヤーの UUID から、キーボードごとの受け取る量の上限 */
    private val budgets = HashMap<UUID, HashMap<GlobalPos, KeyboardInputBudget>>()

    private var nextId = 1

    /** 他の人が使っているキーボードを開こうとしたときの、actionbar の文言（引数は使っている人の名前） */
    internal const val IN_USE_KEY = "gui.kibicomputers.keyboard.in_use"

    /**
     * 使用中の通知を [player] に出す先（#1200）。既定は actionbar。GameTest の偽のプレイヤーは接続を持たないことがあり、
     * actionbar に出した内容は見えないので、GameTest が差し替えて、拒否のとき通知が出たこととその中身を確かめる
     */
    internal var inUseNotifier: (ServerPlayer, Component) -> Unit = { player, message ->
        if (player.connection != null) player.displayClientMessage(message, true)
    }

    internal fun register() {
        NeoForge.EVENT_BUS.addListener<ServerTickEvent.Post> { tick() }
        NeoForge.EVENT_BUS.addListener<PlayerEvent.PlayerLoggedOutEvent> { event ->
            (event.entity as? ServerPlayer)?.let(::loggedOut)
        }
        NeoForge.EVENT_BUS.addListener<ServerStoppedEvent> {
            sessions.clear()
            budgets.clear()
        }
    }

    /**
     * [player] に、キーボード [keyboardPos] への入力のセッションを開き、クライアントに入力 GUI を開かせる。
     * 前のセッションがあれば閉じる。GUI に中身を出す画面は、キーボードがつながったコンピューターの画面（[KeyboardInput.connectedScreen]）、
     * つながっていなければ [screenPos]（右クリックした画面。なければ null）。
     *
     * @return 開いたセッション。届く距離にない、キーボードがない、つながったケースを使えないなら null
     */
    fun open(player: ServerPlayer, keyboardPos: BlockPos, screenPos: BlockPos?): KeyboardSession? {
        close(player.uuid, notifyClient = true)
        val level = player.serverLevel()
        if (!level.isLoaded(keyboardPos) || !KeyboardInput.canReach(player, keyboardPos)) return null
        val keyboard = level.getBlockEntity(keyboardPos) as? KeyboardBlockEntity ?: return null
        if (keyboard.wiredTo?.mayUse(player, touch = true) == false) return null
        if (!claimable(player, keyboard)) return null
        val tick = tickOf(player)
        val mine = budgets.getOrPut(player.uuid) { HashMap() }
        mine.values.removeIf { it.available(tick) >= it.capacity }
        // 使いかけの予算が古い値（コンフィグを変える前のためておける量・戻る量）なら、今の値で作り直す（#202）
        val budgetKey = GlobalPos.of(level.dimension(), keyboardPos)
        val budget = KiBiConfig.keyboardInputBudget(KiBiConfigs.server, mine[budgetKey])
        mine[budgetKey] = budget
        val session = KeyboardSession(nextId++, player.uuid, budget)
        if (nextId <= 0) nextId = 1
        sessions[player.uuid] = Open(player, level, keyboardPos.immutable(), keyboard, session)
        // GUI に出す画面は、キーボードがつながったコンピューターのコンソールの画面（#129）。つながっていなければ右クリックした画面
        val shown = KeyboardInput.connectedScreen(keyboard) ?: screenPos
        send(player, KeyboardOpenPayload(session.id, keyboardPos, Optional.ofNullable(shown)))
        return session
    }

    /**
     * [keyboard] のセッションを [player] が持てるか（#1200）。同じキーボードのセッションを持てるのは同時に 1 人だけ。
     * 別の人が持っていて、続けられる（[isValid]）なら、[player] に使用中と知らせて false を返す。持ち主が続けられない状態
     * （距離を外れた・権限を失った、など。tick が閉じる前）なら、閉じて譲る。[player] 自身のセッションは [open] の最初に閉じてある
     */
    private fun claimable(player: ServerPlayer, keyboard: KeyboardBlockEntity): Boolean {
        val holder = sessions.values.firstOrNull { it.keyboard === keyboard } ?: return true
        if (!isValid(holder)) {
            close(holder.player.uuid, notifyClient = true)
            return true
        }
        inUseNotifier(player, Component.translatable(IN_USE_KEY, holder.player.gameProfile.name))
        return false
    }

    /**
     * キーボード [keyboard] への、開いているセッションをすべて閉じる（キーボードがマシンから外れたとき。#129）。
     * 押したままのキーの離しは、外れる前の相手に届ける（ADR 0326）。ブロックが壊れたときは、`isRemoved` が立つ前に呼ばれる
     */
    internal fun closeFor(keyboard: KeyboardBlockEntity) {
        if (sessions.isEmpty()) return
        val ids = sessions.entries.filter { it.value.keyboard === keyboard }.map { it.key }
        for (id in ids) close(id, notifyClient = true)
    }

    /** [player] の開いているセッション。なければ null。 */
    fun sessionOf(player: ServerPlayer): KeyboardSession? = sessions[player.uuid]?.session

    /**
     * [player] から届いた [payload] を、セッションのキーボードに渡す。セッションがない・番号が違う・届く距離にない、
     * つながったケースを使えない、量の上限を超えた、形が崩れている、などのときは捨てる（距離を外れた・使えなくなったなら、セッションも閉じる）。
     *
     * @return 配った入力の数。捨てたなら -1
     */
    fun receive(player: ServerPlayer, payload: KeyboardInputPayload): Int {
        val open = sessions[player.uuid] ?: return -1
        if (open.session.id != payload.session || open.player !== player) return -1
        if (!isValid(open)) {
            close(player.uuid, notifyClient = true)
            return -1
        }
        val events = open.session.receive(payload.data, tickOf(player)) ?: return -1
        open.keyboard.deliver(player.uuid, events)
        return events.size
    }

    /** クライアントが GUI を閉じた。[session] が開いているものなら閉じる（古い番号なら何もしない）。 */
    fun closeFromClient(player: ServerPlayer, session: Int) {
        if (sessions[player.uuid]?.session?.id == session) close(player.uuid, notifyClient = false)
    }

    /** ログアウトした。セッションを閉じ、受け取る量の上限も捨てる。 */
    internal fun loggedOut(player: ServerPlayer) {
        close(player.uuid, notifyClient = false)
        budgets.remove(player.uuid)
    }

    /** 開いているセッションのうち、続けられないもの（[isValid]）を閉じる。サーバーの tick ごとに呼ぶ。 */
    internal fun tick() {
        if (sessions.isEmpty()) return
        val stale = sessions.entries.filter { !isValid(it.value) }.map { it.key }
        for (id in stale) close(id, notifyClient = true)
    }

    private fun isValid(open: Open): Boolean {
        val player = open.player
        if (player.isRemoved || player.serverLevel() !== open.level || open.keyboard.isRemoved) return false
        if (!open.level.isLoaded(open.pos) || open.level.getBlockEntity(open.pos) !== open.keyboard) return false
        if (!KeyboardInput.canReach(player, open.pos)) return false
        // つながった先のケースの権限（#131）。副作用のない確かめ
        return open.keyboard.wiredTo?.mayUse(player, touch = false) != false
    }

    private fun close(playerId: UUID, notifyClient: Boolean) {
        val open = sessions.remove(playerId) ?: return
        val ups = open.session.close()
        if (!open.keyboard.isRemoved) open.keyboard.deliver(playerId, ups)
        if (notifyClient && !open.player.hasDisconnected()) send(open.player, KeyboardClosePayload(open.session.id))
    }

    private fun tickOf(player: ServerPlayer): Long = player.server.tickCount.toLong()

    // GameTest の偽のプレイヤーは、MOD のチャンネルを持たない
    private fun send(player: ServerPlayer, payload: CustomPacketPayload) {
        if (player.connection?.hasChannel(payload) == true) PacketDistributor.sendToPlayer(player, payload)
    }
}
