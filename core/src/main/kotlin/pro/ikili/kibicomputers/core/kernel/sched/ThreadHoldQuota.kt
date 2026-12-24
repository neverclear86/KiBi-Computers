package pro.ikili.kibicomputers.core.kernel.sched

/**
 * スレッドを持つ待ちの枠（#1266、ADR 1182 の追記）。サーバーに 1 つ。
 *
 * 巻き戻せないところで待つプロセスは、OS のスレッドを 1 本ずつ持ち続ける。本数に上限がないと、スレッドを作れなくなって無関係の台まで
 * 止まるので、1 台・持ち主（[FairShareGroup]）・サーバー全体の順に数える。サーバー全体の段だけは、持ち主が [guarantee] 本に届くまで断らない
 * （ほかの持ち主が全体を埋めても、次の持ち主の計算が動く）。そのため [held] は [totalLimit] を超えることがある。
 *
 * 実行時だけの状態で、保存しない。1 台の数はマシンが持ち、呼ぶときに渡す。カーネルロックの中から呼ぶ末端で、ほかのロックは取らない。
 *
 * @param groupLimit 1 つの組の上限（0 は上限なし）
 * @param guarantee 全体が埋まっていても断らない、組ごとの数（[totalLimit] より大きければ [totalLimit] まで）
 */
internal class ThreadHoldQuota(private val groupLimit: Int, private val totalLimit: Int, guarantee: Int) {
    /** 断った段。[label] はプロセスが終わった理由に出す（英語） */
    enum class Stage(val label: String) { MACHINE("machine"), OWNER("owner"), SERVER("server") }

    /** 断ったときの、当たった段とその上限 */
    data class Refusal(val stage: Stage, val limit: Int)

    private val guarantee = minOf(guarantee, totalLimit)
    private val lock = Any()

    /** 組ごとの数。上限がなくても保証分の判定に使うので、いつも数える。0 になった組は消す（見た持ち主をすべては溜めない） */
    private val byGroup = HashMap<FairShareGroup, Int>()
    private var total = 0
    private var max = 0
    private val refused = LongArray(Stage.entries.size)

    /**
     * 組 [group] の枠を 1 つ取る。取れたら `null`、取れなければ何も変えずに当たった段を返す。
     * [machineHeld] はその台が今持っている数、[machineLimit] は 1 台の上限（保証分の中でも効く）
     */
    fun tryAcquire(group: FairShareGroup, machineHeld: Int, machineLimit: Int): Refusal? = synchronized(lock) {
        val held = byGroup[group] ?: 0
        val refusal = when {
            machineHeld >= machineLimit -> Refusal(Stage.MACHINE, machineLimit)
            groupLimit in 1..held -> Refusal(Stage.OWNER, groupLimit)
            total >= totalLimit && held >= guarantee -> Refusal(Stage.SERVER, totalLimit)
            else -> null
        }
        if (refusal != null) {
            refused[refusal.stage.ordinal]++
        } else {
            byGroup[group] = held + 1
            total++
            max = maxOf(max, total)
        }
        refusal
    }

    /** [tryAcquire] で取った枠を、取ったときの組 [group] に 1 つ返す */
    fun release(group: FairShareGroup): Unit = synchronized(lock) {
        val held = byGroup[group] ?: return
        if (held == 1) byGroup.remove(group) else byGroup[group] = held - 1
        total--
    }

    /** 今の本数（サーバー全体） */
    val held: Int get() = synchronized(lock) { total }

    /** 組 [group] の今の本数 */
    fun heldBy(group: FairShareGroup): Int = synchronized(lock) { byGroup[group] ?: 0 }

    /** 枠を持っている組の数 */
    val groupCount: Int get() = synchronized(lock) { byGroup.size }

    /** [stage] で断った回数の累計 */
    fun refusals(stage: Stage): Long = synchronized(lock) { refused[stage.ordinal] }

    /** 断った回数の累計（全部の段） */
    val refusalCount: Long get() = synchronized(lock) { refused.sum() }

    /** 前に読んでからの本数の最大を読み、今の本数に戻す */
    fun takeMaxHeld(): Int = synchronized(lock) { max.also { max = total } }
}
