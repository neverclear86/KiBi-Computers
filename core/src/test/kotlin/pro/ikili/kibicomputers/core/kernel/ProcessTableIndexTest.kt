package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import pro.ikili.kibicomputers.core.kernel.process.ModuleHash
import pro.ikili.kibicomputers.core.kernel.process.Process
import pro.ikili.kibicomputers.core.kernel.process.ProcessKind
import pro.ikili.kibicomputers.core.kernel.process.ProcessState
import pro.ikili.kibicomputers.core.kernel.process.ProcessTable
import java.lang.reflect.Field
import kotlin.random.Random

/** [ProcessTable] が持つ索引。どれも中身から数え直せる（[expected]） */
internal enum class ProcessIndex(field: String, val expected: (Collection<Process>) -> Any) {
    GROUP_SIZES("groupSizes", { all -> all.groupingBy { it.groupId }.eachCount() }),
    LIVE("live", { all -> all.count { !it.state.isTerminal } }),
    LIMITED("limited", { all -> all.count { !it.state.isTerminal || it.parentPid != 0 } }),
    CHILDREN("children", { all -> all.filter { it.parentPid != 0 }.groupBy({ it.parentPid }, { it.pid }) }),
    ;

    private val field: Field = ProcessTable::class.java.getDeclaredField(field).apply { isAccessible = true }

    /** 今の値の写し（[expected] と同じ形） */
    fun read(table: ProcessTable): Any = when (val value = field.get(table)) {
        is Map<*, *> -> value.mapValues { (_, v) -> if (v is Collection<*>) v.toList() else v }
        else -> value
    }

    /** [read] で読んだ値に書き換える（わざと壊す確かめ用） */
    @Suppress("UNCHECKED_CAST")
    fun write(table: ProcessTable, value: Any) {
        if (value !is Map<*, *>) return field.set(table, value)
        val map = field.get(table) as MutableMap<Any?, Any?>
        map.clear()
        for ((k, v) in value) map[k] = if (v is Collection<*>) LinkedHashSet(v) else v
    }

    /** 何も入っていない表の値 */
    val empty: Any get() = expected(emptyList())
}

/**
 * [table] の索引が、中身から数え直した値と同じ（#1277・#1427）。並びは割り当ての順まで見る。カーネルロックの中か、止まった台の表に使う。
 * [Harness.close] が、作った台すべての表で確かめる
 */
internal fun assertProcessIndexes(table: ProcessTable, message: String) {
    val all = table.all()
    for (index in ProcessIndex.entries) assertEquals(index.expected(all), index.read(table), "$message: $index")
}

/** プロセス表の索引を合わせる道の検査器（#1277・#1427。原則 13） */
internal class ProcessTableIndexTest {
    private fun entry(pid: Int, parentPid: Int = 0, groupId: Int = pid): Process =
        Process(pid, parentPid, ProcessKind.WAIT_POINT, ModuleHash.of(byteArrayOf(1)), unmetered = false, groupId = groupId)

    private fun assertIndexes(table: ProcessTable, message: String) {
        assertProcessIndexes(table, message)
        val all = table.all().toList()
        assertEquals(ProcessIndex.LIVE.expected(all), table.liveCount(), message)
        assertEquals(ProcessIndex.LIMITED.expected(all), table.limitedCount(), message)
        for (group in all.map { it.groupId } + 9_999) {
            val members = all.filter { it.groupId == group }.map { it.pid }
            assertEquals(members.isNotEmpty(), table.hasGroup(group), "$message: $group")
            assertEquals(members, table.membersOf(group), "$message: $group")
        }
        for (pid in all.map { it.pid } + 9_999) {
            val children = all.filter { it.parentPid == pid }.map { it.pid }
            assertEquals(children, table.childrenOf(pid), "$message: $pid")
            assertEquals(children.size, table.childCount(pid), "$message: $pid")
        }
    }

    /** 索引を合わせる道と、そこで動きうる索引 */
    internal enum class IndexOp(vararg val moves: ProcessIndex) {
        ADD_OWN(*ProcessIndex.entries.toTypedArray()),
        ADD_JOIN(*ProcessIndex.entries.toTypedArray()),
        REMOVE_LAST(*ProcessIndex.entries.toTypedArray()),
        REMOVE_MEMBER(*ProcessIndex.entries.toTypedArray()),
        CHANGE_GROUP(ProcessIndex.GROUP_SIZES),
        FINISH(ProcessIndex.LIVE, ProcessIndex.LIMITED),
        ORPHAN(ProcessIndex.LIMITED, ProcessIndex.CHILDREN),
        COPY(*ProcessIndex.entries.toTypedArray()),
        RESTORE(*ProcessIndex.entries.toTypedArray()),

        /** 終わっていないものがあると断るので、終わっていない数は動かない */
        RESET(ProcessIndex.GROUP_SIZES, ProcessIndex.LIMITED, ProcessIndex.CHILDREN),
    }

    /**
     * 乱数の操作の列を表に流し、毎回、索引を中身と突き合わせる。返すのは、道と索引の組ごとの、値が実際に動いた回数（写し・復元は、空でない値を
     * 入れた回数）。[sabotage] の組では、操作が合わせた値を捨てる（更新を書き忘れたのと同じ）
     */
    private fun runIndexOps(sabotage: Pair<IndexOp, ProcessIndex>? = null): Map<Pair<IndexOp, ProcessIndex>, Int> {
        val random = Random(1277)
        var table = ProcessTable(64)
        val counts = HashMap<Pair<IndexOp, ProcessIndex>, Int>()

        fun values(t: ProcessTable): Map<ProcessIndex, Any> = ProcessIndex.entries.associateWith { it.read(t) }

        /** [op] で [t] の索引が [before] から変わったのを数え、[sabotage] の組なら戻す */
        fun note(op: IndexOp, t: ProcessTable, before: Map<ProcessIndex, Any>) {
            for (index in ProcessIndex.entries) {
                if (index.read(t) == before[index]) continue
                counts.merge(op to index, 1, Int::plus)
                if (sabotage == op to index) index.write(t, before.getValue(index))
            }
        }
        val empty = ProcessIndex.entries.associateWith { it.empty }
        repeat(5_000) { i ->
            val pids = table.all().map { it.pid }
            var before = values(table)
            when (random.nextInt(26)) {
                in 0..8 -> {
                    val pid = table.allocatePid()
                    val joined = pids.randomOrNull(random)?.takeIf { random.nextBoolean() }?.let { table[it]!!.groupId }
                    val parent = pids.randomOrNull(random)?.takeIf { random.nextInt(4) != 0 } ?: 0
                    val process = entry(pid, parent, joined ?: pid)
                    // 復元は、もう終わったものも足す
                    if (random.nextInt(4) == 0) process.state = ProcessState.CRASHED
                    table.add(process)
                    note(if (joined == null) IndexOp.ADD_OWN else IndexOp.ADD_JOIN, table, before)
                }
                // 終わっていないものも外す（spawn の巻き戻し）
                in 9..14 -> pids.randomOrNull(random)?.let { pid ->
                    val last = table.membersOf(table[pid]!!.groupId).size == 1
                    table.remove(pid)
                    note(if (last) IndexOp.REMOVE_LAST else IndexOp.REMOVE_MEMBER, table, before)
                }
                in 15..17 -> pids.randomOrNull(random)?.let { pid ->
                    table.changeGroup(table[pid]!!, pid)
                    note(IndexOp.CHANGE_GROUP, table, before)
                }
                in 18..20 -> pids.randomOrNull(random)?.let { pid ->
                    table.finish(table[pid]!!, listOf(ProcessState.EXITED, ProcessState.KILLED, ProcessState.CRASHED).random(random))
                    note(IndexOp.FINISH, table, before)
                }
                in 21..22 -> pids.randomOrNull(random)?.let { pid ->
                    table.changeParent(table[pid]!!, 0)
                    note(IndexOp.ORPHAN, table, before)
                }
                23 -> {
                    val copy = table.copyForSnapshot()
                    note(IndexOp.COPY, copy, empty)
                    assertIndexes(copy, "$i: 写し")
                    // 写しを変えても、元は変わらない
                    for (pid in pids) {
                        val process = copy[pid]!!
                        when (random.nextInt(3)) {
                            0 -> copy.finish(process, ProcessState.KILLED)
                            1 -> copy.changeParent(process, 0)
                            else -> copy.remove(pid)
                        }
                    }
                    assertIndexes(copy, "$i: 変えた写し")
                    pids.forEach(copy::remove)
                    assertEquals(empty, values(copy), "$i: 空にした写し")
                }
                24 -> {
                    val back = ProcessTable(64)
                    val entries = table.all().toList()
                    // 断られた復元は、何も変えない
                    assertThrows<IllegalArgumentException> { back.restore(entries, listOf(99_999), table.nextPid) }
                    assertEquals(empty, values(back))
                    back.restore(entries, emptyList(), table.nextPid)
                    table = back
                    note(IndexOp.RESTORE, table, empty)
                }
                else -> if (random.nextInt(4) == 0) {
                    if (table.liveCount() > 0) assertThrows<IllegalStateException> { table.reset() }
                    table.all().forEach { table.finish(it, ProcessState.EXITED) }
                    before = values(table)
                    table.reset()
                    note(IndexOp.RESET, table, before)
                }
            }
            assertIndexes(table, "$i")
        }
        return counts
    }

    @Test
    fun `プロセス表の索引は、どの操作の後も中身から数え直した値と同じ`() {
        val counts = runIndexOps()
        // 一度も動かなかった組がないように、下限を置く
        for (op in IndexOp.entries) {
            for (index in op.moves) assertTrue((counts[op to index] ?: 0) >= 10, "$op で $index が ${counts[op to index]} 回しか動かない: $counts")
        }
        assertEquals(IndexOp.entries.flatMap { op -> op.moves.map { op to it } }.toSet(), counts.keys, "動くはずのない索引が動いた")
    }

    @ParameterizedTest
    @MethodSource("sabotages")
    fun `索引の更新を1か所でも抜くと、突き合わせが落ちる`(op: IndexOp, index: ProcessIndex) {
        assertThrows<AssertionError> { runIndexOps(sabotage = op to index) }
    }

    @Test
    fun `表にいないプロセスを終わりにしても、親を変えても、投げず、索引は変わらない`() {
        val table = ProcessTable(64)
        table.add(entry(1))
        table.add(entry(2, parentPid = 1))
        // 同じ pid の別のプロセス（外した後に、終わりの途中の処理が触るもの）
        val other = entry(2, parentPid = 1)
        table.finish(other, ProcessState.KILLED)
        table.changeParent(other, 0)
        assertEquals(ProcessState.KILLED to 0, other.state to other.parentPid)
        assertFalse(table[2]!!.state.isTerminal)
        assertIndexes(table, "表にいないもの")
    }

    @Test
    fun `終わっていない数・上限に数える数・子の数は表を走査せず、子の一覧は子だけを見る`() {
        val table = ProcessTable(64)
        for (pid in 1..50) table.add(entry(pid, parentPid = if (pid in 11..13) 5 else 0))
        val before = table.visited
        table.liveCount()
        table.limitedCount()
        table.childCount(5)
        table.finish(table[20]!!, ProcessState.EXITED)
        table.changeParent(table[12]!!, 0)
        table.remove(30)
        assertEquals(before, table.visited)
        assertEquals(listOf(11, 13), table.childrenOf(5))
        assertEquals(before + 2, table.visited)
        // 親なしの一覧は持たない
        assertEquals(emptyList<Int>(), table.childrenOf(0))
        assertEquals(0, table.childCount(0))
        assertEquals(before + 2, table.visited)
    }

    private companion object {
        @JvmStatic
        fun sabotages(): List<Arguments> = IndexOp.entries.flatMap { op -> op.moves.map { Arguments.of(op, it) } }
    }
}
