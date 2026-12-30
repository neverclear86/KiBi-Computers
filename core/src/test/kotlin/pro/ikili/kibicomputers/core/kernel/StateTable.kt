package pro.ikili.kibicomputers.core.kernel

import org.junit.jupiter.api.fail
import pro.ikili.kibicomputers.core.kernel.io.ByteStream
import pro.ikili.kibicomputers.core.kernel.obj.HandleTable
import pro.ikili.kibicomputers.core.kernel.process.AsyncStack
import pro.ikili.kibicomputers.core.kernel.process.WaitTimerSet
import pro.ikili.kibicomputers.core.kernel.tty.TtyBytes
import pro.ikili.kibicomputers.core.kernel.tty.TtyLines
import pro.ikili.kibicomputers.core.kernel.wait.WakeSink
import pro.ikili.kibicomputers.core.persist.ModuleStore
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import java.util.HexFormat
import java.util.IdentityHashMap

/**
 * カーネルの状態をリフレクションでたどった木（#1263）。実体から [StateTable.of] で作り、[rows] で「場所 → 値」の平たい表にする。
 * 等しさは中身で比べる
 */
internal sealed interface StateNode {
    /** 番号・文字列・列挙・バイト列など */
    data class Leaf(val text: String) : StateNode

    /** クラスのインスタンス。[fields] は「型.フィールド名」（[StateTable.keyOf]）→ 値 */
    data class Obj(val type: String, val fields: Map<String, StateNode>) : StateNode

    /** 配列・コレクション・マップ。[entries] は添字かキー → 値、[order] は並びに意味があるマップのキーの並び */
    data class Items(val entries: Map<String, StateNode>, val order: List<String>?) : StateNode
}

/** [rows] の 1 行の中身。[field] はいちばん近い「型.フィールド名」 */
internal data class StateRow(val field: String, val value: String)

/** 「場所 → 値」の平たい表 */
internal fun StateNode.rows(path: String): Map<String, StateRow> = LinkedHashMap<String, StateRow>().also { addRows(path, "", it) }

private fun StateNode.addRows(path: String, field: String, out: MutableMap<String, StateRow>) {
    when (this) {
        is StateNode.Leaf -> out[path] = StateRow(field, text)
        is StateNode.Obj -> {
            // 型も行にする（フィールドのない object どうしの違いが見えるように）
            out[path] = StateRow(field, "<$type>")
            for ((key, node) in fields) node.addRows("$path.${key.substringAfterLast('.')}", key, out)
        }
        is StateNode.Items -> {
            out[path] = StateRow(field, "${entries.size} 個" + if (order == null) "" else "（並び $order）")
            for ((key, node) in entries) node.addRows("$path[$key]", field, out)
        }
    }
}

/** 表の違い（場所・フィールド名・両側の値。1 件 1 行）。なければ空 */
internal fun stateDifferences(saved: StateNode, restored: StateNode, path: String): List<String> {
    if (saved == restored) return emptyList()
    val a = saved.rows(path)
    val b = restored.rows(path)
    return (a.keys + b.keys).filter { a[it] != b[it] }.map { place ->
        "$place（${(a[place] ?: b[place])!!.field}）: 元 ${a[place]?.value ?: "なし"} → 戻した側 ${b[place]?.value ?: "なし"}"
    }
}

/** 違いがあれば、最初の数件を出して落とす */
internal fun assertSameState(saved: StateNode, restored: StateNode, path: String) {
    val differences = stateDifferences(saved, restored, path)
    if (differences.isEmpty()) return
    fail(
        "保存して戻した状態が元と違う（${differences.size} 件。保存の書き忘れか、違ってよい値なら SavedStateRules に理由を書く）:\n" +
            differences.take(MAX_SHOWN).joinToString("\n"),
    )
}

private const val MAX_SHOWN = 12

/** 保存と復元の決まり。名前はどれも「型.フィールド名」（入れ子の型は `外側$内側`）で、値は理由 */
internal class SavedStateRules(
    /** 保存しない・戻すと違ってよいフィールド。表に出さない */
    val notSaved: Map<String, String> = emptyMap(),
    /** 比べるが、どの場面でも同じ値にしかならないフィールド（2 通りの値を求めない） */
    val fixed: Map<String, String> = emptyMap(),
    /** 写しの中で必ず別の型に変わる、戻した側に出てこない型 */
    val neverRestored: Map<String, String> = emptyMap(),
    /** 復元がフィールドを 1 つずつ手で入れる型。2 通りの値は、本物のマシンの経路で一致したものだけを数える */
    val installedByHand: Map<String, String> = emptyMap(),
) {
    companion object {
        val DEFAULT: SavedStateRules = SavedStateRules(
            notSaved = mapOf(
                "KernelClocks.monotonicOffsetNanos" to "今の JVM の時計に対するずれ。保存するのは snapshot の値（ADR 0064）。続くことは SavedStateComparison が確かめる",
                "KernelClocks.uptimeOffsetTicks" to "今の tick の番号に対するずれ（同上）",
                "ObjectTable.counts" to "中身から数え直す（ObjectTable.recount。#1290）",
                "ObjectTable.pathBytes" to "中身から数え直す（ObjectTable.recount。#1396）",
                "ObjectTable.visited" to "テスト用の数え口（#1290）",
                "ProcessTable.limit" to "戻す側の設定から来る（MachineConfig.maxProcesses）",
                "ProcessTable.groupSizes" to "中身から数え直す（ProcessTable.restore。#1277。合うことは ProcessTableIndexTest が確かめる）",
                "ProcessTable.live" to "同上（#1427）",
                "ProcessTable.limited" to "同上（#1427）",
                "ProcessTable.children" to "同上（#1427）",
                "ProcessTable.visited" to "テスト用の数え口（#1277）",
                "EventHub.maxQueues" to "戻す側の設定から来る（#719）",
                "EventHub.maxPendingBytes" to "戻す側の設定から来る（#719）",
                "Process.hostResources" to "p2 のホストの resource。#269 まで保存できず、写しの中で必ず殺す（ADR 0267）",
                "AsyncStack.refs" to "GC の参照を持つ間のプロセスは、写しの中で殺す（#1059）",
                "AsyncStack.refCount" to "GC の参照を持つ間のプロセスは、写しの中で殺す（#1059）",
                "MountTable.foldingIds" to "ファイルシステムをつなぐときに決め直す（#606、ADR 0051）",
                "MountTable.folds" to "ファイルシステムをつなぐときに作り直す（#606、ADR 0051）",
                "DeviceValue\$ContainerValue.hash" to "初めて求めたときに覚えるハッシュ。中身から求め直せる（#1293）",
                "OpenFile.retained" to "実行時だけの印（#52、ADR 0082）",
                "Tty.outputWritten" to "取り出す位置の目印。読み込んだ後は 0 から数え直す（#381）",
                "Tty.pending" to "入りきらなかった入力の待ちの列。実行時だけ（#609）",
                "Tty.pendingChunks" to "入りきらなかった入力の待ちの列。実行時だけ（#609）",
                "Tty.columnMarks" to "編集中の行から求め直せる桁の覚え（#1270）",
                "Tty.columnKnown" to "編集中の行から求め直せる桁の覚え（#1270）",
                "Tty.lineCharsExamined" to "テスト用の数え口（#1270）",
                "Tty.outputAdded" to "1 回の呼び出しの中だけで使う",
                "Tty.droppedInCall" to "1 回の呼び出しの中だけで使う",
                "TtyBytes.stableLength" to "桁の覚えを使い回せる範囲。桁の覚えと一緒に数え直す（#1270）",
                "TmpFileSystem.memory" to "実行時の RAM の勘定（戻すときに確保し直す。#53）",
                "TmpFileSystem.clock" to "実行時の時計の口",
            ),
            fixed = mapOf(
                "KernelState.clocks" to "中のずれ 2 つを除くと空（足したフィールドは、それぞれの名前で調べる）",
                "TtyHistory.maxEntries" to "いつも Tty.HISTORY_MAX_ENTRIES",
                "TtyHistory.maxBytes" to "いつも Tty.HISTORY_MAX_BYTES",
                "TmpFileSystem.revoked" to "外した /tmp はマウントの表になく、保存しない（#432）",
            ),
            neverRestored = mapOf(
                "PendingDeviceCall\$State\$Running" to "写しで Done(failed(\"interrupted\")) になる（ADR 0082）",
            ),
            installedByHand = mapOf(
                "KernelState" to "Machine.installRestoredLocked が直下を 1 つずつ入れる",
                "ProcessTable" to "同じく ProcessTable.restore に 1 つずつ渡す",
                "ObjectTable" to "同じく ObjectTable.restoreFrom が 1 つずつ移す",
                "EventHub" to "同じく EventHub.restoreIndex で索引を入れ直す",
                "MountTable" to "同じく MountTable.restore に 1 つずつ渡す",
            ),
        )
    }
}

/** 状態をたどる口（#1263）。[of] が実体から木を作り、[fieldsOf] が型から「保存されるはずのフィールド」を挙げる */
internal object StateTable {
    /**
     * 中身が同じでも、確保の大きさや先頭の位置が違いうる器の、ならした見せ方。[covers] のフィールドだけを受け持ち、同じ型のほかのフィールドは
     * 普通にたどる（新しいフィールドを隠さない）
     */
    private class View(val type: Class<*>, val covers: List<String>, val value: (Any) -> Any?) {
        val key: String = "${nameOf(type)}.${covers.joinToString("+")}"

        init {
            covers.forEach(type::getDeclaredField) // 名前が変わったら、ここで NoSuchFieldException になる
        }
    }

    private val tmpNode: Class<*> = Class.forName("pro.ikili.kibicomputers.core.kernel.vfs.TmpFileSystem\$Node")
    private val tmpNodeId: Field = tmpNode.getDeclaredField("id")
    private val tmpNodeChildren: Field = tmpNode.getDeclaredField("children")

    private val views: List<View> = listOf(
        View(ByteStream::class.java, listOf("buffer", "head")) { (it as ByteStream).availableBytes() },
        View(TtyBytes::class.java, listOf("buffer", "head")) { (it as TtyBytes).toByteArray() },
        View(TtyLines::class.java, listOf("lengths", "head")) { (it as TtyLines).toIntArray() },
        View(HandleTable::class.java, listOf("slots")) { (it as HandleTable<*>).entries() },
        View(AsyncStack::class.java, listOf("values", "count")) { (it as AsyncStack).toLongArray() },
        View(WaitTimerSet::class.java, listOf("ids")) { (it as WaitTimerSet).toIntArray() },
        // 子は node の番号で書く（中身は TmpFileSystem.nodes の側に出る）
        View(tmpNode, listOf("children")) { node ->
            (read(tmpNodeChildren, node) as Map<*, *>?)?.mapValues { read(tmpNodeId, it.value!!) }
        },
    )

    /** `null` と空を同じに扱うフィールド（使うときに作る表・使い切ったら手放す表） */
    private val emptyIsNull: Set<String> = setOf(
        "ObjectTable.entries",
        "EventHub.queues",
        "EventHub.all",
        "EventHub.byType",
        "EventQueue.events",
        // 終わったプロセス・まだ巻き戻していないプロセスは、元が空の実体で、戻した側が null
        "Process.asyncStack",
    )

    private val leafTypes: Set<Class<*>> = setOf(
        String::class.java, java.lang.Integer::class.java, java.lang.Long::class.java, java.lang.Boolean::class.java,
        java.lang.Byte::class.java, java.lang.Double::class.java, java.lang.Short::class.java, java.lang.Character::class.java,
    )

    /** `core.kernel` の外にある、保存できる値だけの型（入れ子の型を含む） */
    private val savedOutsideKernel: Set<String> = setOf(
        "pro.ikili.kibicomputers.core.device.DeviceHandle",
        "pro.ikili.kibicomputers.core.device.DeviceInfo",
        "pro.ikili.kibicomputers.core.device.PendingDeviceCall",
        "pro.ikili.kibicomputers.core.device.CallResult",
        "pro.ikili.kibicomputers.core.device.CallError",
        "pro.ikili.kibicomputers.api.device.DeviceValue",
        "pro.ikili.kibicomputers.core.runtime.WasmInstanceState",
    )

    private fun isStateType(c: Class<*>): Boolean =
        c.name.startsWith("pro.ikili.kibicomputers.core.kernel.") || c.name.substringBefore('$') in savedOutsideKernel

    private fun isEnum(c: Class<*>): Boolean = c.isEnum || c.superclass?.isEnum == true

    /** 型の短い名前（パッケージを除く。入れ子の型は `外側$内側`） */
    fun nameOf(c: Class<*>): String = c.name.substringAfterLast('.')

    private fun read(field: Field, target: Any): Any? {
        field.isAccessible = true
        return field.get(target)
    }

    private fun instanceFields(c: Class<*>): List<Field> =
        generateSequence(c) { it.superclass }.takeWhile { it != Any::class.java }
            .flatMap { it.declaredFields.asSequence() }.filter { !Modifier.isStatic(it.modifiers) }.toList()

    private fun viewOf(field: Field): View? = views.firstOrNull { it.type == field.declaringClass && field.name in it.covers }

    private fun keyOf(field: Field): String = viewOf(field)?.key ?: "${nameOf(field.declaringClass)}.${field.name}"

    /**
     * [value] をたどって木にする。番号・列挙・バイト列と、それをまとめるカーネルの型・コレクション以外（実行時だけのもの）を参照していたら落とす。
     * [rules] の [SavedStateRules.notSaved] は出さない（空の決まりを渡せば、全部たどる）
     */
    fun of(value: Any?, path: String, rules: SavedStateRules = SavedStateRules.DEFAULT): StateNode =
        walk(value, path, rules, IdentityHashMap())

    private fun walk(value: Any?, path: String, rules: SavedStateRules, parents: IdentityHashMap<Any, Unit>): StateNode {
        leaf(value)?.let { return it }
        value!!
        if (parents.put(value, Unit) != null) fail("$path が自分の親を参照している")
        val node = when {
            value is Array<*> -> items(value.asList(), path, rules, parents)
            value is Map<*, *> -> {
                val entries = value.entries.map { (k, v) ->
                    val key = (leaf(k) as? StateNode.Leaf ?: fail("$path のキーが番号や文字列でない")).text
                    key to walk(v, "$path[$key]", rules, parents)
                }
                // HashMap（LinkedHashMap などの、それ以外でないもの）の並びには意味がない
                if (value.javaClass == HashMap::class.java) {
                    StateNode.Items(entries.toMap().toSortedMap(), null)
                } else {
                    StateNode.Items(entries.toMap(), entries.map { it.first })
                }
            }
            value.javaClass == HashSet::class.java -> StateNode.Items(
                (value as Set<*>).map { walk(it, "$path{}", rules, parents) }.sortedBy { it.toString() }.withIndex().associate { "${it.index}" to it.value },
                null,
            )
            value is Collection<*> -> items(value, path, rules, parents)
            isStateType(value.javaClass) -> {
                if (value is WakeSink) fail("$path が WakeSink を参照している")
                val fields = LinkedHashMap<String, StateNode>()
                for (f in instanceFields(value.javaClass)) {
                    val key = keyOf(f)
                    if (key in rules.notSaved || key in fields) continue
                    val view = viewOf(f)
                    val child = if (view != null) view.value(value) else read(f, value)
                    val empty = key in emptyIsNull && (child == null || isEmpty(child))
                    fields[key] = if (empty) StateNode.Leaf("空") else walk(child, "$path.${key.substringAfterLast('.')}", rules, parents)
                }
                StateNode.Obj(nameOf(value.javaClass), fields)
            }
            else -> fail("$path が書き出せない型 ${value.javaClass.name} を参照している")
        }
        parents.remove(value)
        return node
    }

    private fun isEmpty(value: Any): Boolean = when (value) {
        is Collection<*> -> value.isEmpty()
        is Map<*, *> -> value.isEmpty()
        is AsyncStack -> value.isEmpty
        else -> fail("空かどうかの見方を知らない型 ${value.javaClass.name}")
    }

    private fun items(values: Collection<*>, path: String, rules: SavedStateRules, parents: IdentityHashMap<Any, Unit>): StateNode =
        StateNode.Items(values.withIndex().associate { (i, v) -> "$i" to walk(v, "$path[$i]", rules, parents) }, null)

    /** 木の葉（それ以上たどらない値）。葉でなければ `null` */
    private fun leaf(value: Any?): StateNode? = when {
        value == null -> StateNode.Leaf("null")
        value is Enum<*> -> StateNode.Leaf(value.name)
        value.javaClass in leafTypes -> StateNode.Leaf(value.toString())
        // 長いバイト列（線形メモリの区画・/tmp の塊）は、長さとハッシュにする
        value is ByteArray -> StateNode.Leaf("${value.size} バイト " + HexFormat.of().formatHex(if (value.size <= 64) value else ModuleStore.sha256(value)))
        value is IntArray -> StateNode.Leaf(value.contentToString())
        value is LongArray -> StateNode.Leaf(value.contentToString())
        value is BooleanArray -> StateNode.Leaf(value.contentToString())
        else -> null
    }

    // ---- 型から挙げる ----

    /**
     * [roots] から、フィールドの宣言の型を静的にたどって届く具象の型と、そのフィールドの名前（[keyOf]）。
     * 抽象の型は、main のクラスファイルから挙げた具象の型すべてに開く（実体からだけ集めると、いつも `null` のフィールドの先が抜けるため）。
     * [rules] の [SavedStateRules.notSaved] のフィールドは名前だけを挙げ、その先はたどらない
     */
    fun fieldsOf(roots: Collection<Class<*>>, rules: SavedStateRules = SavedStateRules.DEFAULT): Map<Class<*>, Set<String>> {
        val out = LinkedHashMap<Class<*>, Set<String>>()
        val queue = ArrayDeque(roots)
        while (queue.isNotEmpty()) {
            val c = queue.removeFirst()
            if (c in out || !isStateType(c) || isEnum(c)) continue
            if (Modifier.isAbstract(c.modifiers)) {
                val concrete = concreteSubclasses(c)
                if (concrete.isEmpty()) fail("${c.name} の具象クラスが見つからない")
                queue += concrete.filter { it !in out }
                continue
            }
            val fields = instanceFields(c)
            out[c] = fields.map { keyOf(it) }.toSet()
            for (f in fields) if (keyOf(f) !in rules.notSaved) queue += classesIn(f.genericType)
        }
        val duplicated = out.keys.groupBy { nameOf(it) }.filterValues { it.size > 1 }
        if (duplicated.isNotEmpty()) fail("短い名前が重なる型がある: ${duplicated.values}")
        return out
    }

    /** ジェネリクスの引数・配列の要素を含む、型に出てくるクラス */
    private fun classesIn(type: Type): List<Class<*>> = when (type) {
        is Class<*> -> if (type.isArray) classesIn(type.componentType) else listOf(type)
        is ParameterizedType -> classesIn(type.rawType) + type.actualTypeArguments.flatMap { classesIn(it) }
        is WildcardType -> type.upperBounds.flatMap { classesIn(it) }
        is GenericArrayType -> classesIn(type.genericComponentType)
        else -> emptyList()
    }

    /**
     * main のクラスのうち、[base] に代入できる抽象でないもの。ソースの文字列でなくコンパイルしたクラスを見る（宣言が何行に分かれていても、
     * 間の抽象クラスを通した継承でも拾える。テスト用の子クラスは入らない）
     */
    fun concreteSubclasses(base: Class<*>): List<Class<*>> =
        mainClasses.filter { base.isAssignableFrom(it) && !Modifier.isAbstract(it.modifiers) }

    private val mainClasses: List<Class<*>> by lazy {
        val root = File(KernelState::class.java.protectionDomain.codeSource.location.toURI())
        check(root.isDirectory) { "main のクラスのディレクトリでない: $root" }
        root.walkTopDown().filter { it.isFile && it.extension == "class" }
            .map { it.relativeTo(root).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.') }
            .filter { it.startsWith("pro.ikili.kibicomputers.") }.sorted()
            .map { Class.forName(it, false, KernelState::class.java.classLoader) }.toList()
    }
}

/**
 * 往復で一致した値を、フィールドごとに集める（#1263）。書き忘れたフィールドは戻すといつも同じ値になるので、
 * 2 通りの値がどちらも一致したフィールドだけを「保存されている」と認める（既定値どうしの一致では、忘れたことが見えないため）。
 * [SavedStateRules.installedByHand] の型は、書き出しの往復で一致しても復元の入れ忘れが見えないので、本物のマシンの経路の値だけを数える
 */
internal class StateCoverage(private val rules: SavedStateRules = SavedStateRules.DEFAULT) {
    private val values = HashMap<String, MutableSet<StateNode>>()

    /** [values] のうち、本物のマシンの経路で一致したもの */
    private val machineValues = HashMap<String, MutableSet<StateNode>>()

    /** 往復で一致した型の名前 */
    val types: MutableSet<String> = HashSet()

    /** 元と戻した側が同じことを確かめ、元の値を足す。[throughMachine] は、本物のマシンの保存と復元を通した往復 */
    fun roundTripped(saved: StateNode, restored: StateNode, path: String, throughMachine: Boolean = false) {
        assertSameState(saved, restored, path)
        collect(saved, throughMachine)
    }

    private fun collect(node: StateNode, throughMachine: Boolean) {
        when (node) {
            is StateNode.Leaf -> Unit
            is StateNode.Items -> node.entries.values.forEach { collect(it, throughMachine) }
            is StateNode.Obj -> {
                types += node.type
                for ((key, value) in node.fields) {
                    values.getOrPut(key) { HashSet() } += value
                    if (throughMachine) machineValues.getOrPut(key) { HashSet() } += value
                    collect(value, throughMachine)
                }
            }
        }
    }

    /** [roots] から届く型のうち、往復に一度も出なかった型・2 通りの値を取らなかったフィールドと、[rules] の古くなった名前。なければ空 */
    fun problems(roots: Collection<Class<*>>): List<String> {
        val fields = StateTable.fieldsOf(roots, rules)
        val typeNames = fields.keys.map { StateTable.nameOf(it) }.toSet()
        val skippedTypes = fields.keys.filter { StateTable.nameOf(it) in rules.neverRestored }.toSet()
        val names = fields.filterKeys { it !in skippedTypes }.values.flatten().toSortedSet()
        val problems = ArrayList<String>()
        for (type in typeNames - types - rules.neverRestored.keys) problems += "$type: 往復した場面に一度も出ていない"
        for (name in names - rules.notSaved.keys) {
            if (name in rules.fixed) {
                if (values[name].orEmpty().size > 1) problems += "$name: 動いたので、SavedStateRules.fixed から外す"
                continue
            }
            val byHand = name.substringBeforeLast('.') in rules.installedByHand
            val seen = (if (byHand) machineValues else values)[name].orEmpty().size
            if (seen < 2) {
                problems += "$name: 往復で一致した値が $seen 通りしかない（2 通り要る。保存を忘れていても見えない）" +
                    if (byHand) "。復元が手で入れる型なので、本物のマシンの経路だけを数える" else ""
            }
        }
        for (name in rules.notSaved.keys + rules.fixed.keys - names) problems += "$name: SavedStateRules にあるのに、そのフィールドがない"
        for (name in rules.neverRestored.keys + rules.installedByHand.keys - typeNames) problems += "$name: SavedStateRules にあるのに、その型がない"
        return problems
    }
}
