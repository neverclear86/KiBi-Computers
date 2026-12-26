package pro.ikili.kibicomputers.core.persist

import pro.ikili.kibicomputers.core.kernel.sched.FairShareGroup
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 世代の台帳（#1285。今の決まりは `docs/design/persistence.md` の「モジュールを書く時機・消す時機」「総量と空きの上限」）。
 *
 * - どの世代がどのモジュールを指すかを数え、このサーバーで新しく置いたモジュールは、指す世代がなくなったときに消す
 * - 持ち主（公平の組）ごとに、世代のファイルとモジュールの大きさの合計を数える。モジュールは持ち主の中で 1 回だけ、全量を数える
 *   （ほかの持ち主と共有していても按分しない）。同梱のものは 0
 *
 * 台帳に載るのは、このサーバーで世代を書いた台だけ（前のサーバーが残した世代は、その台で初めて書くときに [adopt] で読んで載せる）。
 * メモリの上だけに持ち、保存しない。
 *
 * スレッド: 書き込みのスレッドだけが使う。[bytesOf] だけは、どのスレッドから読んでもよい。
 */
internal class SaveLedger(private val modules: ModuleStore) {
    /** 世代 1 つ: ファイルの大きさと、指すモジュール（16進のハッシュ） */
    class Generation(val bytes: Long, val modules: Set<String>)

    private class MachineEntry(var owner: FairShareGroup) {
        val generations = HashMap<Long, Generation>()
    }

    /** モジュール 1 つ: 数えるバイト数、指す世代の数、このサーバーで新しく置いたか（指す世代がなくなったら消してよい） */
    private class ModuleEntry(val bytes: Long) {
        var generations = 0
        var added = false
    }

    private class OwnerEntry {
        /** モジュール → 持ち主の台の、指す世代の数 */
        val modules = HashMap<String, Int>()

        @Volatile
        var bytes = 0L
    }

    private val machines = HashMap<UUID, MachineEntry>()
    private val moduleEntries = HashMap<String, ModuleEntry>()
    private val owners = ConcurrentHashMap<FairShareGroup, OwnerEntry>()

    /** [owner] の台の、世代のファイルとモジュールの大きさの合計（どのスレッドから読んでもよい） */
    fun bytesOf(owner: FairShareGroup): Long = owners[owner]?.bytes ?: 0L

    /** [id] が台帳に載っているか */
    fun knows(id: UUID): Boolean = machines.containsKey(id)

    /** 前のサーバーが残した [id] の世代 [generations] を載せる（台を初めて書く前に 1 回） */
    fun adopt(id: UUID, owner: FairShareGroup, generations: Map<Long, Generation>) {
        val machine = machines.getOrPut(id) { MachineEntry(owner) }
        for ((number, generation) in generations) {
            if (machine.generations.putIfAbsent(number, generation) != null) continue
            for (hex in generation.modules) module(hex).generations++
            charge(owner, generation)
        }
    }

    /**
     * これから書く世代が指す [list] を置き場に置く（世代より先に）。
     * 世代を書かずに終わったら、呼び手が [discardUnused] で片付ける
     *
     * @return 新しく置いたバイト数
     * @throws IOException 置けないものがある（その世代は書かない）
     */
    @Throws(IOException::class)
    fun place(list: List<SavedModule>): Long {
        var written = 0L
        for (module in list) {
            when (modules.put(module.sha256, module.bytes)) {
                ModulePut.ADDED -> {
                    module(module.hex).added = true
                    written += module.bytes.size
                }
                ModulePut.PRESENT -> {}
                ModulePut.FAILED -> throw IOException("module ${module.hex} cannot be stored")
            }
        }
        return written
    }

    /** [list] のうち、どの世代も指していないものを片付ける（[place] の後で世代を書けなかったとき） */
    fun discardUnused(list: List<SavedModule>) {
        for (module in list) releaseIfUnused(module.hex)
    }

    /** [id] の世代 [number] を書いた。同じ番号の古い世代が載っていれば入れ替える。持ち主が変わっていれば、台ごと移す */
    fun add(id: UUID, owner: FairShareGroup, number: Long, generation: Generation) {
        val machine = machines.getOrPut(id) { MachineEntry(owner) }
        if (machine.owner != owner) {
            for (g in machine.generations.values) {
                discharge(machine.owner, g)
                charge(owner, g)
            }
            machine.owner = owner
        }
        // 新しい方を先に数える（同じモジュールを指すときに、0 になって消さないように）
        for (hex in generation.modules) module(hex).generations++
        charge(owner, generation)
        machine.generations.put(number, generation)?.let { drop(owner, it) }
    }

    /** [id] の世代 [number] のファイルが消えた（消えたと確かめた後にだけ呼ぶ）。載っていなければ何もしない */
    fun remove(id: UUID, number: Long) {
        val machine = machines[id] ?: return
        machine.generations.remove(number)?.let { drop(machine.owner, it) }
    }

    /** [id] のディレクトリが消えた */
    fun forget(id: UUID) {
        val machine = machines.remove(id) ?: return
        for (generation in machine.generations.values) drop(machine.owner, generation)
    }

    private fun drop(owner: FairShareGroup, generation: Generation) {
        discharge(owner, generation)
        for (hex in generation.modules) {
            moduleEntries.getValue(hex).generations--
            releaseIfUnused(hex)
        }
    }

    private fun module(hex: String): ModuleEntry =
        moduleEntries.getOrPut(hex) { ModuleEntry(SavedModule.countedBytes(hex) { modules.sizeOf(hex) }) }

    /** 指す世代がなければ、新しく置いたものはファイルを消して忘れる。消せなければ印を残す（次に 0 になったときに、もう一度試す） */
    private fun releaseIfUnused(hex: String) {
        val entry = moduleEntries[hex] ?: return
        if (entry.generations > 0) return
        if (!entry.added || modules.remove(hex)) moduleEntries.remove(hex)
    }

    private fun charge(owner: FairShareGroup, generation: Generation) {
        val entry = owners.getOrPut(owner) { OwnerEntry() }
        var bytes = generation.bytes
        for (hex in generation.modules) if (entry.modules.merge(hex, 1, Int::plus) == 1) bytes += module(hex).bytes
        entry.bytes += bytes
    }

    private fun discharge(owner: FairShareGroup, generation: Generation) {
        val entry = owners[owner] ?: return
        var bytes = generation.bytes
        for (hex in generation.modules) {
            if (entry.modules.compute(hex) { _, n -> if (n == null || n <= 1) null else n - 1 } == null) bytes += module(hex).bytes
        }
        entry.bytes -= bytes
        if (entry.bytes == 0L && entry.modules.isEmpty()) owners.remove(owner)
    }
}
