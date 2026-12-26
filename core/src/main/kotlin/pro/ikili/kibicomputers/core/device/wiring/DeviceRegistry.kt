package pro.ikili.kibicomputers.core.device.wiring

import org.jetbrains.annotations.ApiStatus
import java.util.IdentityHashMap

/**
 * 位置のキー [K]（接続層では、ディメンションと座標）から、デバイスの持ち主（[DeviceHolder]）を引く登録表（#129、ADR 0129）。
 *
 * - 持ち主は、読み込まれたら [register]、壊れた・アンロードしたら [unregister] する。登録のたびに新しい世代（[Entry.generation]）を
 *   振るので、壊して同じ座標に置き直したものは別の登録になる。世代は実行時だけの値で、保存しない
 * - 1つのデバイスがつながるマシンは1台だけ（[Entry.owner]。#360・#129 の排他）。持ち主の結線が手放すまで、ほかの結線はつながない。
 *   持ち主が [DeviceHolder.shareable] なら、複数の結線が同時につなぐ（#1295）。どちらも、つないでいる結線は登録（[Entry.users]）が持ち、
 *   登録が外れたら全員を外す
 * - 同じ実体（[DeviceHolder.exclusionKey]）の登録は、まとめて1つのデバイスとみなす（#153、ADR 0153）。どれか1つの登録を通して
 *   つないでいる間（[Group.ownerEntry]）は、同じ実体のほかの登録もつながない（他 MOD の1台が複数の位置で能力を出すとき）
 * - 結線は、つなぎたい候補のキーを見張る（[MachineWiring] が出し入れする）。キーにデバイスが載った・手放されたときだけ、見張っている
 *   結線に知らせる（[MachineWiring.requestRewire]）。tick ごとの巡回はしない
 * - 外れた登録をつないでいた結線には、すぐに知らせる（[MachineWiring] がマシンから外す。#67 の `device-detached` が出る）。
 *   見張っているだけの結線にも知らせる（つなげなかった数の数え直し。#1295）
 *
 * 引くのは `HashMap` を1回だけで、割り当てない。スレッド: サーバーのメインスレッドからだけ使う。
 */
@ApiStatus.Internal
public class DeviceRegistry<K : Any> {
    /** 登録1つ。[key] の位置に、[generation] 番目に載った [holder] */
    public class Entry<K : Any> internal constructor(
        /** 位置のキー */
        public val key: K,
        /** デバイスの持ち主 */
        public val holder: DeviceHolder<K>,
        /** 登録の世代（登録のたびに増える。実行時だけ） */
        public val generation: Long,
        /** 同じ実体の登録の組（[DeviceHolder.exclusionKey] が `null` なら `null`） */
        internal val group: Group<K>?,
        /** 複数の結線が同時につなげる（登録のときに読んだ [DeviceHolder.shareable]） */
        public val shareable: Boolean,
    ) {
        /** このデバイスをつないでいる結線（つないだ順）。[shareable] でなければ1つまで */
        internal val users = LinkedHashSet<MachineWiring<K>>(1)

        /** このデバイスを1台だけでつないでいる結線。いなければ、または [shareable] なら `null` */
        public val owner: MachineWiring<K>? get() = if (shareable) null else users.firstOrNull()

        // 「つなげなかったデバイス」を数える単位（同じ実体の複数の位置は1つ）
        internal val unit: Any get() = group ?: this

        /** まだ登録表に載っている（[unregister] で `false`） */
        public var registered: Boolean = true
            internal set

        override fun toString(): String = "Entry($key#$generation, users=${users.size})"
    }

    /**
     * 同じ実体（[DeviceHolder.exclusionKey]）の登録の組（実行時だけ。保存しない）。[ownerEntry] は、組の中で今つないでいる登録
     * （[Entry.users] に結線を入れる・抜くのと一緒に立てて、一緒に下ろす）
     */
    internal class Group<K : Any>(
        /** 組の実体（[DeviceHolder.exclusionKey]）。空になったときに、表から直接外すためのキー */
        val key: Any,
    ) {
        val entries = ArrayList<Entry<K>>(1)
        var ownerEntry: Entry<K>? = null
    }

    private val entries = HashMap<K, Entry<K>>()
    private val watchers = HashMap<K, ArrayList<MachineWiring<K>>>()

    // 実体（exclusionKey）→ 組。同一性で引く（他 MOD の equals を呼ばない）
    private val groups = IdentityHashMap<Any, Group<K>>()
    private var lastGeneration = 0L

    /** 載っている持ち主の数 */
    public val size: Int get() = entries.size

    /** 見張られているキーの数（テスト用） */
    public val watchedKeys: Int get() = watchers.size

    /** 実体の組の数（テスト用。外し忘れの確かめ） */
    public val groupCount: Int get() = groups.size

    /** [key] の位置の登録。なければ `null` */
    public operator fun get(key: K): Entry<K>? = entries[key]

    /**
     * [holder] を [key] の位置に載せ、[key] を見張っている結線に知らせる（すぐにはつながない。結線が次の機会に引き直す）。
     * 同じ位置に別の持ち主が載っていたら、それを先に外す。同じ持ち主がもう載っていれば、その登録を返す。
     * [DeviceHolder.exclusionKey]・[DeviceHolder.shareable] はここで1回だけ読む
     *
     * @throws IllegalStateException [DeviceHolder.shareable] なのに [DeviceHolder.exclusionKey] を持つ（共有の登録は排他の単位を持たない）
     */
    public fun register(key: K, holder: DeviceHolder<K>): Entry<K> {
        val previous = entries[key]
        if (previous != null && previous.holder === holder) return previous
        val exclusionKey = holder.exclusionKey
        val shareable = holder.shareable
        check(!shareable || exclusionKey == null) { "共有できる持ち主は排他の単位を持たない: $key" }
        previous?.let(::remove)
        val group = exclusionKey?.let { groups.getOrPut(it) { Group(it) } }
        val entry = Entry(key, holder, ++lastGeneration, group, shareable)
        group?.entries?.add(entry)
        entries[key] = entry
        notifyWatchers(key, except = null)
        return entry
    }

    /** [entry] を外す（今の登録でなければ何もしない）。つないでいた結線は、すぐにマシンから外す */
    public fun unregister(entry: Entry<K>) {
        if (entries[entry.key] !== entry) return
        remove(entry)
    }

    /** すべて忘れる（サーバーが止まったとき。結線には知らせない） */
    public fun clear() {
        for (e in entries.values) {
            e.registered = false
            e.users.clear()
        }
        entries.clear()
        watchers.clear()
        groups.clear()
    }

    private fun remove(entry: Entry<K>) {
        entries.remove(entry.key)
        entry.registered = false
        val group = entry.group
        if (group != null) {
            group.entries.removeIf { it === entry }
            if (group.ownerEntry === entry) {
                group.ownerEntry = null
                // 同じ実体のほかの位置が空いた（見張っている結線に知らせる。持ち主の結線には下の onEntryRemoved が頼む）
                for (other in group.entries) notifyWatchers(other.key, except = entry.owner)
            }
            // 実体のキーで直接外す（表をなめない。一斉アンロードで N 台が外れても、1つずつ O(1)）
            if (group.entries.isEmpty() && groups[group.key] === group) groups.remove(group.key)
        }
        // 見張っているだけの結線には、つなげなかった数を数え直させる（つないでいた結線には下の onEntryRemoved が頼む）
        notifyWatchers(entry.key, except = entry.owner)
        val users = entry.users.toTypedArray()
        entry.users.clear()
        for (user in users) user.onEntryRemoved(entry)
    }

    /**
     * [entry] を通してつないでよければ `true`（[by] の結線から見て、ほかの結線が占有していない。同じ実体のほかの登録を
     * 通して、誰か（[by] を含む）がつないでいない）。共有の登録は、ほかの結線がつないでいてもよい
     */
    internal fun isFreeFor(entry: Entry<K>, by: MachineWiring<K>): Boolean {
        if (isHeldByOther(entry, by)) return false
        val held = entry.group?.ownerEntry
        return held == null || held === entry
    }

    /** [by] でない結線が、[entry]（か、同じ実体のほかの登録）を占有している */
    internal fun isHeldByOther(entry: Entry<K>, by: MachineWiring<K>): Boolean {
        val owner = entry.owner
        if (owner != null && owner !== by) return true
        val held = entry.group?.ownerEntry ?: return false
        return held.owner !== by
    }

    /** [by] が [entry] を通してつなぐ（[Entry.users] に入れて、[Group.ownerEntry] を立てる） */
    internal fun claim(entry: Entry<K>, by: MachineWiring<K>) {
        entry.users.add(by)
        entry.group?.ownerEntry = entry
    }

    /**
     * [by] が [entry] を手放した（[Entry.users] から抜いて、[Group.ownerEntry] を下ろす）。[notify] なら、まだ載っていれば
     * [entry] のキーと、同じ実体のほかのキーを見張っているほかの結線に知らせる（空いたら次へ）。共有の登録は、ほかの結線を
     * ふさいでいないので知らせない
     */
    internal fun drop(entry: Entry<K>, by: MachineWiring<K>, notify: Boolean) {
        entry.users.remove(by)
        val group = entry.group
        val heldGroup = group != null && group.ownerEntry === entry
        if (heldGroup) group!!.ownerEntry = null
        if (!notify || entry.shareable) return
        if (entries[entry.key] === entry) notifyWatchers(entry.key, except = by)
        if (heldGroup) for (other in group!!.entries) if (other !== entry) notifyWatchers(other.key, except = by)
    }

    internal fun watch(key: K, wiring: MachineWiring<K>) {
        val list = watchers.getOrPut(key) { ArrayList(1) }
        if (list.none { it === wiring }) list.add(wiring)
    }

    internal fun unwatch(key: K, wiring: MachineWiring<K>) {
        val list = watchers[key] ?: return
        list.removeIf { it === wiring }
        if (list.isEmpty()) watchers.remove(key)
    }

    private fun notifyWatchers(key: K, except: MachineWiring<K>?) {
        val list = watchers[key] ?: return
        // requestRewire は頼むだけで、見張りの表を変えない
        for (w in list) if (w !== except) w.requestRewire()
    }
}
