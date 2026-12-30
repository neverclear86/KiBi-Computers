package pro.ikili.kibicomputers.core.persist

import pro.ikili.kibicomputers.core.kernel.sched.FairShareGroup
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

// 落ちる位置の列挙（SaveCrashEnumerationTest。#1283）の部品: ディスクの写し、時間線の台帳、復元の判定、接続層の手順をまねたサーバー。

/** 中身で比べるバイト列。世代のファイルなら、時間線の印を読める */
internal class Blob(val bytes: ByteArray) {
    private val hash = bytes.contentHashCode()

    /** [modelSource] が書いた世代なら、その印。読めなければ `null` */
    val mark: Int? by lazy { read()?.let(::markOf) }

    /** 差分の基準の世代。差分でないか、読めなければ `null` */
    val baseGeneration: Long? by lazy { read()?.deltaBase?.generation }

    /** 指すモジュール（16進のハッシュ） */
    val modules: Set<String> by lazy { read()?.let(::modulesOf).orEmpty().mapTo(HashSet(), ModuleStore::hex) }

    private fun read(): MachineSnapshot? = try {
        DataInputStream(bytes.inputStream()).use { MachineSnapshot.readFrom(it) }
    } catch (_: IOException) {
        null
    }

    override fun equals(other: Any?): Boolean = other is Blob && hash == other.hash && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = hash

    companion object {
        private val interned = ConcurrentHashMap<Blob, Blob>()

        /** 同じ中身なら同じもの（同じ世代のファイルを何千回も解釈しない） */
        fun of(bytes: ByteArray): Blob = Blob(bytes).let { interned.putIfAbsent(it, it) ?: it }
    }
}

/**
 * 置き場（`machines/`・`modules/`）のディスクの写し。[entries] は根からの相対パス → 中身（ディレクトリは `null`）。
 * モジュールの一時ファイルの乱数の名前は、比べられるようにそろえる
 */
internal data class DiskImage(val entries: Map<String, Blob?>) {
    fun writeTo(root: Path) {
        // 名前の順なので、親のディレクトリが先に来る
        for ((name, blob) in entries.toSortedMap()) {
            val path = root.resolve(name)
            if (blob == null) Files.createDirectory(path) else Files.write(path, blob.bytes)
        }
        age(root)
    }

    /** [id] の世代 → ファイル（小さい順。tmp は含めない） */
    fun generations(id: UUID): Map<Long, Blob> = entries.entries.mapNotNull { (name, blob) ->
        val generation = GENERATION.matchEntire(name)?.takeIf { it.groupValues[1] == id.toString() }?.groupValues?.get(2)?.toLong()
        if (generation == null || blob == null) null else generation to blob
    }.sortedBy { it.first }.toMap()

    /** ディスクにある世代の印の全部 */
    val marks: Set<Int> by lazy { entries.filterKeys(GENERATION::matches).values.mapNotNullTo(HashSet()) { it?.mark } }

    /** 置いてあるモジュール（16進のハッシュ） */
    val modules: Set<String> by lazy { entries.keys.mapNotNullTo(HashSet()) { MODULE.matchEntire(it)?.groupValues?.get(1) } }

    /** どれかの世代が指すモジュール */
    val referencedModules: Set<String> by lazy { entries.filterKeys(GENERATION::matches).values.flatMapTo(HashSet()) { it!!.modules } }

    /** 一時ファイル（[target] に置き換えるもの）を書いている途中（前半だけ書けた）の写し */
    fun torn(target: String): DiskImage? {
        val prefix = target.removeSuffix(".wasm") + "."
        val (name, blob) = entries.entries.lastOrNull { it.key.startsWith(prefix) && it.key.endsWith(".tmp") } ?: return null
        return DiskImage(entries + (name to Blob((blob ?: return null).bytes.copyOf(blob.bytes.size / 2))))
    }

    /** [next] までに変わった項目のうち、[announced]（口が知らせた変更）でないもの。空でなければ、口を通らない変更があった */
    fun unannounced(next: DiskImage, announced: Announced?): List<String> {
        val changed = (entries.keys + next.entries.keys).filter { (it in entries) != (it in next.entries) || entries[it] != next.entries[it] }
        return changed.filterNot { name ->
            when (announced?.change) {
                null -> false
                // 名前は作るまで決まらないので、知らせるのはディレクトリ。作るのは空のファイル（中身があれば、書き込みが口を通っていない）
                StoreChange.CREATE_TEMP ->
                    name.startsWith("${announced.name}/") && name.endsWith(".tmp") && name !in entries && next.entries[name]?.bytes?.size == 0
                // 置き換え元は、置き換え先と同じ中身の一時ファイル
                StoreChange.RENAME ->
                    name == announced.name || (name.endsWith(".tmp") && name !in next.entries && entries[name] == next.entries[announced.name])
                else -> name == announced.name
            }
        }
    }

    companion object {
        private val GENERATION = Regex("machines/([0-9a-f-]{36})/([0-9]+)\\.bin")
        private val MODULE = Regex("modules/([0-9a-f]{64})\\.wasm")
        private val MODULE_TEMP = Regex("(modules/[0-9a-f]{64})\\.\\d{4,}\\.tmp")

        /** [path] の、写しの中での名前。モジュールの一時ファイルの乱数の部分は、前に落ちたときに残ったものと重ならない番号にする */
        fun nameOf(root: Path, path: Path): String {
            val name = root.relativize(path).joinToString("/")
            val temp = MODULE_TEMP.matchEntire(name)?.groupValues?.get(1) ?: return name
            return generateSequence(0) { it + 1 }.map { "$temp.$it.tmp" }.first { !Files.exists(root.resolve(it)) }
        }

        fun of(root: Path): DiskImage {
            val entries = sortedMapOf<String, Blob?>()
            Files.walk(root).use { walk ->
                for (path in walk) {
                    if (path != root) entries[nameOf(root, path)] = if (Files.isDirectory(path)) null else Blob.of(Files.readAllBytes(path))
                }
            }
            return DiskImage(entries)
        }

        /** 掃除（`SaveCleanup`・モジュール）が比べる更新時刻を、置き場を開く前のものにそろえる */
        fun age(root: Path): Unit = Files.walk(root).use { walk -> walk.forEach { Files.setLastModifiedTime(it, FileTime.fromMillis(1000)) } }
    }
}

/** 口（[StoreChangeHook]）が知らせた変更。[name] は [DiskImage] の中での名前 */
internal data class Announced(val change: StoreChange, val name: String)

/** ケースの NBT のうち、保存の規則が見るもの */
internal data class CaseNbt(val id: UUID?, val generation: Long, val epoch: Long, val poweredOn: Boolean)

/**
 * 時間線の台帳。写しを取るたびに新しい印を振るので、印 1 つが 1 つの時点を指す。
 *
 * @property parents 印 → 続いてきた前の印（新しい起動なら `null`）
 * @property machines 印 → 書いた ID
 * @property discarded 捨てた時間線の印 → 捨てた理由のマス（`docs/design/persistence.md` の「捨てた時間線」）
 * @property nextId 次に振る ID（UUID を決まった並びにする）
 * @property damaged ディスクの破損で戻せなくなったファイル（壊した世代と、それを基準にする差分。[SaveCrashServer.damage]）
 */
internal data class Ledger(
    val parents: Map<Int, Int?> = emptyMap(),
    val machines: Map<Int, UUID> = emptyMap(),
    val discarded: Map<Int, String> = emptyMap(),
    val nextId: Long = 1,
    val damaged: Set<Blob> = emptySet(),
) {
    fun discard(marks: Collection<Int>, cell: String): Ledger = copy(discarded = marks.associateWith { cell } + discarded)

    /** [id] の、これまでの時間線を全部捨てる */
    fun discardMachine(id: UUID, cell: String): Ledger = discard(machines.filterValues { it == id }.keys, cell)

    /** [id] が、新しい走りを始める前（X01・X02・X10）へ戻った。始めたこと自体がなかったことになる */
    fun undoNewRun(id: UUID): Ledger = copy(discarded = discarded.filterNot { (mark, by) -> by in NEW_RUN_CELLS && machines[mark] == id })

    /** [mark] へ戻った。その台の時間線は、戻った先に続くものになる */
    fun revive(mark: Int): Ledger = copy(discarded = discarded - generateSequence(mark) { parents[it] }.toSet())
}

/** 人が新しい走りを始めるマス（電源ボタンと、ゲストの再起動。再起動の途中の写しから続けた X10 も、その再起動の走りの始まり） */
private val NEW_RUN_CELLS = setOf("X01", "X02", "X10")

/**
 * 「そこで落ちた」時点。
 *
 * @property event 落ちた事象
 * @property chunks 位置 → ディスクの NBT の候補（書いた値、あればその 1 つ前。`null` はケースのないチャンク）
 * @property windows 「新しい起動の直後の窓」の中の ID（前の世代を消す仕事が、まだ終わっていない）
 * @property announced この直後に起きる変更（口が知らせたもの。事象や仕事の終わりなら `null`）
 * @property torn 一時ファイルを書いている途中（口が呼ばれた位置そのものではない）
 */
internal data class CrashPoint(
    val event: String,
    val image: DiskImage,
    val chunks: Map<MachineOwner, List<CaseNbt?>>,
    val ledger: Ledger,
    val windows: Set<UUID>,
    val announced: Announced? = null,
    val torn: Boolean = false,
) {
    /** 開き直した結果を決めるもの（落ちた事象と、ディスクにない印は入らない） */
    val key: Any
        get() = listOf(image, chunks, ledger.discarded.filterKeys { it in image.marks }, ledger.damaged.intersect(image.entries.values.toSet()), windows)

    /** NBT の候補を 1 つずつ選んだ組（チャンクごとに独立） */
    fun choices(): List<CrashPoint> = chunks.entries.fold(listOf(emptyMap<MachineOwner, List<CaseNbt?>>())) { combinations, (owner, history) ->
        combinations.flatMap { chosen -> history.map { chosen + (owner to listOf(it)) } }
    }.map { copy(chunks = it) }

    companion object {
        val EMPTY = CrashPoint("", DiskImage(mapOf("machines" to null, "modules" to null)), emptyMap(), Ledger(), emptySet())
    }
}

// ---- 保存データ ----

private const val ABI_HEAD = 8

/** 印 [mark] を持つ、小さな写し。モジュール [module] を参照する */
internal fun modelSource(mark: Int, module: SavedModule, base: DeltaBase?, coldBoot: ColdBootReason): MachineSnapshotSource =
    object : MachineSnapshotSource {
        override val deltaBase: DeltaBase? get() = base

        override val modules: List<SavedModule> get() = listOf(module)

        override fun build(id: UUID, generation: Long, modVersion: String): MachineSnapshot {
            val kernel = ByteBuffer.allocate(Int.SIZE_BYTES).putInt(mark).array()
            val abi = ByteArrayOutputStream()
            DataOutputStream(abi).use { out ->
                out.writeInt(1)
                out.writeShort(SnapshotSection.ABI_LAYER_P1)
                out.writeShort(SnapshotSection.P1_LAYER_VERSION)
                out.write(module.sha256)
            }
            return MachineSnapshot(
                id, generation, modVersion,
                listOf(
                    SnapshotSection(SnapshotSection.KERNEL, SnapshotSection.KERNEL_VERSION, kernel),
                    SnapshotSection(SnapshotSection.PROCESS_ABI, SnapshotSection.PROCESS_ABI_VERSION, abi.toByteArray()),
                ),
                coldBootCode = coldBoot.code,
                deltaBase = base,
            )
        }
    }

private fun markOf(snapshot: MachineSnapshot): Int =
    ByteBuffer.wrap(snapshot.sections.first { it.kind == SnapshotSection.KERNEL }.payload).getInt()

/** [snapshot] の `PROCESS_ABI` 節が指すモジュール（元のハッシュ） */
private fun modulesOf(snapshot: MachineSnapshot): List<ByteArray> = snapshot.sections.filter { it.kind == SnapshotSection.PROCESS_ABI }
    .map { it.payload.copyOfRange(ABI_HEAD, ABI_HEAD + 32) }

// ---- 復元の判定 ----

/**
 * 世代 1 つを戻せるか。[cause] が `null` なら戻せる。
 *
 * @property broken 中身が壊れている・基準がない・合わない（V09 で前へ進む理由）
 */
internal class GenerationVerdict(
    val cause: ColdBootCause?,
    val coldBoot: ColdBootReason? = null,
    val broken: Boolean = false,
    val detail: String = "",
)

/**
 * [id] の世代 [generation] を戻せるか。`MachineRestore` の順（読む → 冷えた起動の印 → 基準 → モジュール）の写しで、基準の照合は
 * `SnapshotDecoder.decode` と同じ条件。写しがずれていないことは `SaveCrashScenesRestoreTest` が本物の `Machine.restore` で確かめる
 */
internal fun judgeGeneration(store: MachineSaveStore, modules: ModuleStore, id: UUID, generation: Long): GenerationVerdict {
    fun broken(detail: String) = GenerationVerdict(ColdBootCause.UNREADABLE, broken = true, detail = detail)
    fun unreadable(e: IOException, detail: String) = GenerationVerdict(ColdBootCause.UNREADABLE, broken = e.isBrokenSnapshot, detail = detail)
    val snapshot = try {
        store.readGeneration(id, generation).snapshot
    } catch (e: IOException) {
        return unreadable(e, "世代が読めない")
    }
    if (snapshot.isKilledSectionBroken) return broken("KILLED 節が読めない")
    if (snapshot.requiresColdBoot) {
        val reason = snapshot.coldBootReason
        return GenerationVerdict(if (reason == null) ColdBootCause.UNREADABLE else ColdBootCause.KILLED_SECTION, coldBoot = reason)
    }
    snapshot.deltaBase?.let { ref ->
        if (ref.generation !in store.listGenerations(id)) return broken("差分の基準がない")
        val base = try {
            store.readGeneration(ref.id, ref.generation)
        } catch (e: IOException) {
            return unreadable(e, "差分の基準が読めない")
        }
        if (base.asDeltaBase() != ref) return broken("差分の基準が合わない")
        if (base.snapshot.deltaBase != null || base.snapshot.requiresColdBoot) return broken("差分の基準が基準にならない")
    }
    // 節の版が違うものは、壊れているとは言えない（X13）
    if (snapshot.sections.any { it.kind == SnapshotSection.KERNEL && it.version != SnapshotSection.KERNEL_VERSION }) {
        return GenerationVerdict(ColdBootCause.UNREADABLE, detail = "KERNEL 節の版が違う")
    }
    if (modulesOf(snapshot).any { modules.get(it) == null }) return GenerationVerdict(ColdBootCause.MODULE_MISSING, detail = "モジュールがない")
    return GenerationVerdict(null)
}

/**
 * 台 1 つの復元の判定。
 *
 * @property selected 選んだ世代。世代がない・どれも壊れているなら `null`
 * @property verdict [selected] を戻せるか（どれも壊れているなら、最後に見た世代のもの）
 * @property skipped 壊れていて飛ばした世代 → 壊れ方（大きい順）
 */
internal class RestoreVerdict(val selected: Long?, val verdict: GenerationVerdict, val skipped: Map<Long, String>)

/** 今の世代が [g] の台 [id] の復元: 候補（[SaveRules.planRestore]）を順に見て、壊れているものだけ飛ばす（V09・V10） */
internal fun judgeRestore(store: MachineSaveStore, modules: ModuleStore, id: UUID, g: Long): RestoreVerdict {
    val skipped = LinkedHashMap<Long, String>()
    var verdict = GenerationVerdict(ColdBootCause.NO_GENERATION)
    for (generation in SaveRules.planRestore(store.generationsOnDisk(id), g).candidates) {
        verdict = judgeGeneration(store, modules, id, generation)
        if (!verdict.broken) return RestoreVerdict(generation, verdict, skipped)
        skipped[generation] = verdict.detail
    }
    return RestoreVerdict(null, verdict, skipped)
}

// ---- 不変条件 ----

/** 列挙が確かめる不変条件（#1283） */
internal enum class Invariant(val title: String) {
    /** 捨てた時間線に戻らない */
    NO_DISCARDED("捨てた時間線に戻らない"),

    /** 戻せる世代と基準があれば冷えた起動にしない（中身が壊れている世代からは、前へ進む） */
    NO_NEEDLESS_COLD_BOOT("戻せるなら冷えた起動にしない"),

    /** 同じ ID を 2 台が持たない */
    UNIQUE_ID("同じIDを2台が持たない"),

    /** 復元が選ぶ世代の、基準とモジュールがある。掃除は、NBT が指す台の世代を消さない */
    REFERENCES_EXIST("基準とモジュールがある"),

    /** どの世代も指さない、このサーバーで書いたモジュールが、落ちていない流れの終わりに残らない（#1285） */
    NO_ORPHAN_MODULE("指されないモジュールを残さない"),
}

/** 復元（か読み込み）1 回の結果。[violations] は、破った不変条件 → 表のマスと、何が起きたか */
internal class RestoreCheck(
    /** ケースの今の世代（表の G） */
    val g: Long,
    /** 選んだ世代。なければ `null` */
    val selected: Long?,
    val restored: Boolean,
    val selectedIsDelta: Boolean,
    val violations: Map<Invariant, Pair<String, String>>,
    /** 選んだ世代の、冷えた起動の印（`KILLED` 節。なければ `null`） */
    val coldBoot: ColdBootReason? = null,
    /** 壊れていて飛ばした世代の数（V09・V10） */
    val skipped: Int = 0,
)

/** 「新しい起動の直後の窓」のマスの代わりの名前。#1284 の後も残る、許す唯一の後戻り */
internal const val WINDOW_CELL = "新しい起動の直後の窓"

/** 復元のときに差し込む一時的な失敗 */
internal enum class Transient {
    NONE,

    /** 世代の列挙が IO で失敗する（X06） */
    LISTING,

    /** 読み込みが混んでいる（X24。モジュールの読み込みの段の失敗なので、世代は選べている） */
    BUSY,
}

/** ディスクの破損で壊す世代（[SaveCrashServer.damage]） */
internal enum class Damage {
    /** NBT の世代以下で最大の世代の基準（差分でなければ、その世代） */
    BASE,

    /** NBT の世代以下で最大の世代 */
    NEWEST,

    /** ディスクにある世代の全部 */
    ALL,
}

// ---- 取り出し ----

/**
 * [policy] の取り出しが、再起動を求めて待っている（[rebooting]）かもしれない台を写すときの、冷えた起動の印。`null` なら写さない。
 * 接続層は、自動保存が [CapturePolicy.SKIP_IF_TRANSIENT]、アンロード・FULL でなくなる・停止が [CapturePolicy.KILL_TRANSIENT]。
 * 条件は `Machine.captureCopyAttempt` の写しで、ずれていないことは `SaveCrashScenesRestoreTest` が本物の `Machine` で確かめる
 */
internal fun modelCapture(policy: CapturePolicy, rebooting: Boolean): ColdBootReason? = when {
    !rebooting -> ColdBootReason.NONE
    policy == CapturePolicy.SKIP_IF_TRANSIENT -> null
    else -> ColdBootReason.REBOOT_PENDING
}

// ---- わざと壊した置き場 ----

/** モジュールを、世代を書く仕事が終わってから書く（順が逆の置き場。[SaveCrashServer] が仕事の終わりに [flush] を呼ぶ） */
internal class LateModuleStore(private val inner: ModuleStore) : ModuleStore by inner {
    private val late = ArrayList<SavedModule>()

    override fun put(sha256: ByteArray, bytes: ByteArray): ModulePut {
        late += SavedModule(sha256, bytes)
        return ModulePut.ADDED
    }

    fun flush() {
        for (module in late) inner.put(module.sha256, module.bytes)
        late.clear()
    }
}

// ---- サーバー ----

/**
 * [MachineResidence] と [MachineResidences] の保存の手順をまねたサーバー 1 回分。置き場・索引・判定
 * （`claim`・`adoptsCompletion`・`ColdBootCause.forColdStart`・`SaveRules`・走りの区切り・掃除）は本物を呼び、ここが持つのは
 * ケースの印（`identity`・`pendingSave`・`poweredOn`・`lastClaim`）と NBT の履歴、時間線の台帳だけ。
 * 書き込みの列は溜めて [runJobs] で進める。ディスクの空き（[lowDisk]）と持ち主ごとの総量の上限（[limitOwner]）で、保存を断らせられる。
 *
 * @param start 開くディスク（NBT の候補は 1 つずつに決めてあること）
 * @param onPoint 落ちる位置ごとに呼ぶ（変更の直前・仕事と事象の終わり）。`null` なら写しを取らない
 * @param onCheck 読み込み・復元ごとの不変条件の結果
 * @param sabotage 開いた置き場（マシンとモジュール）をわざと壊す（検査器の確かめ用）
 * @param wrapModules マシンの置き場に渡すモジュールの置き場を、わざと壊したもので包む（検査器の確かめ用）
 */
internal class SaveCrashServer(
    private val root: Path,
    start: CrashPoint,
    private val onPoint: ((CrashPoint) -> Unit)?,
    private val onCheck: (RestoreCheck) -> Unit,
    private val sabotage: (MachineSaveStore, FileModuleStore) -> Unit = { _, _ -> },
    private val wrapModules: (FileModuleStore) -> ModuleStore = { it },
) {
    /** 動いているマシン。[last] は最後に写した（戻した）印、[module] は実行中のモジュール */
    private class ModelMachine(var last: Int?, val module: SavedModule) {
        var rebooting = false
    }

    private class Case(val owner: MachineOwner) {
        var identity: MachineIdentity? = null
        var pendingSave: PendingSave? = null
        var poweredOn = false
        var lastClaim: ClaimResult? = null
        var machine: ModelMachine? = null

        val currentIdentity: MachineIdentity? get() = pendingSave?.identity ?: identity

        fun toNbt() = CaseNbt(identity?.id, identity?.generation ?: 0, identity?.epoch ?: 0, poweredOn)
    }

    private val cases = LinkedHashMap<MachineOwner, Case>()
    private val chunks = LinkedHashMap<MachineOwner, List<CaseNbt?>>(start.chunks)
    private var ledger = start.ledger

    /** 「新しい起動の直後の窓」の中の ID。[reopenedInWindow] は、窓の中で落ちて開き直し、まだ復元していないもの */
    private var windows = emptySet<UUID>()
    private var reopenedInWindow = start.windows
    private var event = "開く"

    private lateinit var jobs: ManualSaveExecutor
    private lateinit var index: MachineIdIndex
    private lateinit var store: MachineSaveStore
    private lateinit var modules: FileModuleStore
    private lateinit var wrapped: ModuleStore
    private lateinit var space: DiskSpaceGuard

    /** ディスクの空きが下限を割っている（[lowDisk]。サーバーを開き直しても変わらない） */
    private var isDiskLow = false

    /** 断られた完了の理由（断る枝を通ったかを確かめる） */
    val refusals = HashSet<SaveRefusal>()

    /** サーバーを開いたときにあったモジュール（消すのは掃除だけ） */
    private var oldModules = emptySet<String>()

    /** 起きた事象の名前・口が呼ばれた変更の種類・claim の判定（列挙が空振りしていないかを確かめる） */
    val events = LinkedHashSet<String>()
    val changes = HashSet<StoreChange>()
    val claims = HashSet<ClaimResult>()

    /** 掃除が消した台のディレクトリとモジュールの数（前後のディスクの差。掃除が空振りしていないかを確かめる） */
    var removedDirectories = 0
        private set
    var removedModules = 0
        private set

    /** 指す世代がなくなって、掃除を待たずに消えたモジュールの数（#1285） */
    var releasedModules = 0
        private set

    /** ブロックがなくなって、まだチャンクを保存していない位置（停止のチャンクの保存に含める） */
    private val removedBlocks = HashSet<MachineOwner>()

    private var failure: ((StoreChange, Path) -> Boolean)? = null

    /** NBT にケースがある位置 */
    val placed: List<MachineOwner> get() = chunks.filterValues { it.first() != null }.keys.toList()

    init {
        start.image.writeTo(root)
        open()
    }

    private fun open() {
        jobs = ManualSaveExecutor()
        index = MachineIdIndex()
        modules = FileModuleStore(root.resolve("modules"))
        oldModules = DiskImage.of(root).modules
        wrapped = wrapModules(modules)
        // 時計は止める。空きは [lowDisk] が測り直させる
        val total = 10 * DiskSpaceGuard.MIN_FREE_BYTES
        space = DiskSpaceGuard({ DiskSpace(if (isDiskLow) 0 else total, total) }, { 0L })
        store = MachineSaveStore(root.resolve("machines"), index, "test", jobs, modules = wrapped, space = space)
        store.uuidSource = { UUID(1, ledger.nextId).also { ledger = ledger.copy(nextId = ledger.nextId + 1) } }
        val hook = StoreChangeHook(::beforeChange)
        store.changeHook = hook
        modules.changeHook = hook
        sabotage(store, modules)
    }

    private fun beforeChange(change: StoreChange, path: Path) {
        changes += change
        if (change == StoreChange.DELETE && event != "掃除" && path.parent == root.resolve("modules") && path.toString().endsWith(".wasm")) releasedModules++
        snap(change, path)
        if (failure?.invoke(change, path) == true) throw IOException("No space left on device")
    }

    /** 今のディスクを「そこで落ちた」位置として渡す。口から呼ぶときは、これから起きる変更を添える */
    private fun snap(change: StoreChange? = null, path: Path? = null) {
        val sink = onPoint ?: return
        val announced = if (change != null && path != null) Announced(change, DiskImage.nameOf(root, path)) else null
        val point = CrashPoint(event, DiskImage.of(root), LinkedHashMap(chunks), ledger, windows + reopenedInWindow, announced)
        // 置き換えの直前なら、その一時ファイルを書いている途中で落ちた位置も渡す
        if (change == StoreChange.RENAME) point.image.torn(announced!!.name)?.let { sink(point.copy(image = it, torn = true)) }
        sink(point)
    }

    private inline fun event(name: String, body: () -> Unit) {
        event = name
        events += name
        body()
        snap()
    }

    /** 書き込みの列の仕事を 1 つ進める。列が空なら `false` */
    private fun runJob(): Boolean {
        if (!jobs.runNext()) return false
        (wrapped as? LateModuleStore)?.flush()
        return true
    }

    /**
     * 流れの終わりに、どの世代も指さない、このサーバーで書いたモジュールが残っていないかを確かめる。
     * わざと壊した世代（[damage]）は、指すモジュールが読めないので、その流れでは見ない
     */
    fun checkNoOrphanModules() {
        if (ledger.damaged.isNotEmpty()) return
        val image = DiskImage.of(root)
        if ((image.modules - oldModules - image.referencedModules).isEmpty()) return
        onCheck(RestoreCheck(0, null, false, false, mapOf(Invariant.NO_ORPHAN_MODULE to ("モジュール" to "指す世代のないモジュールが残った"))))
    }

    private fun caseAt(owner: MachineOwner): Case = checkNotNull(cases[owner]) { "$owner に読み込んだケースがない" }

    fun isRunning(owner: MachineOwner): Boolean = cases[owner]?.machine != null

    // ---- 事象 ----

    fun place(owner: MachineOwner): Unit = event("置く") { cases[owner] = Case(owner) }

    /** 電源ボタンで入れる（X01） */
    fun powerOn(owner: MachineOwner): Unit = event("電源を入れる") {
        val case = caseAt(owner)
        case.poweredOn = true
        startRun(case, "X01")
    }

    /** ディスクの空きが下限を割る・戻る（[SaveRefusal.LOW_DISK]。#1285） */
    fun lowDisk(low: Boolean): Unit = event(if (low) "空きが足りなくなる" else "空きが戻る") {
        isDiskLow = low
        space.measure()
    }

    /** 持ち主ごとの総量の上限（バイト。0 は上限なし。[SaveRefusal.OWNER_LIMIT]。#1285）。開き直すと、なしに戻る */
    fun limitOwner(bytes: Long): Unit = event("総量の上限を変える") { store.maxSavedBytesPerOwner = bytes }

    fun powerOff(owner: MachineOwner): Unit = event("電源を切る") {
        val case = caseAt(owner)
        case.poweredOn = false
        case.machine = null
    }

    /** ゲストが再起動を求める（新しい走りはまだ始まらない） */
    fun requestReboot(owner: MachineOwner): Unit = event("再起動を求める") { caseAt(owner).machine!!.rebooting = true }

    /** 求められた再起動で起動する（X02） */
    fun reboot(owner: MachineOwner): Unit = event("再起動する") { startRun(caseAt(owner), "X02") }

    /**
     * 新しい走りを始める。[cell] があれば、それまでの時間線を捨て、前の世代を消す仕事を入れる（本物の `beginNewRun`）。
     * 人が捨てた走り（[NEW_RUN_CELLS]）では、その仕事が終わるまでを「窓」にする
     */
    private fun startRun(case: Case, cell: String?) {
        val identity = case.currentIdentity
        if (cell != null && identity != null) {
            if (identity.id in ledger.machines.values) {
                ledger = ledger.discardMachine(identity.id, cell)
                if (cell in NEW_RUN_CELLS) windows = windows + identity.id
            }
            store.beginNewRun(identity, case.owner)
        }
        // 走りごとに別のモジュールを使う（前の走りのモジュールは、その世代が消えたら掃除の対象になる）
        val bytes = "module-${ledger.machines.size}-${case.owner.x}".toByteArray()
        case.machine = ModelMachine(null, SavedModule(ModuleStore.sha256(bytes), bytes))
    }

    /** 自動保存の取り出しと予約（再起動を待つ台は写さない）。[full] なら、基準があっても全体の写しにする */
    fun autosave(owner: MachineOwner, full: Boolean = false): Unit =
        event("自動保存") { submit(caseAt(owner), CapturePolicy.SKIP_IF_TRANSIENT, full) }

    private fun submit(case: Case, policy: CapturePolicy, full: Boolean = false) {
        val machine = case.machine ?: return
        val coldBoot = modelCapture(policy, machine.rebooting) ?: return
        // 自動保存は、断られると分かっている台を写さない（[MachineResidence.captureAndSubmitAttempt]）。モデルの台は持ち主なし
        if (policy == CapturePolicy.SKIP_IF_TRANSIENT && store.refusalFor(FairShareGroup.NONE) != null) return
        val mark = ledger.parents.size + 1
        val capturer = SnapshotCapturer { base, _ -> CaptureAttempt.Captured(modelSource(mark, machine.module, base.takeUnless { full }, coldBoot)) }
        val pending = store.captureAndSubmit(case.currentIdentity, case.owner, capturer, case)!!.pending
        case.pendingSave = pending
        ledger = ledger.copy(parents = ledger.parents + (mark to machine.last), machines = ledger.machines + (mark to pending.identity.id))
        machine.last = mark
    }

    /** 書き込みの列の仕事を全部進める。[fail] に当たる変更は失敗する */
    fun runJobs(name: String = "書き込みの仕事", fail: ((StoreChange, Path) -> Boolean)? = null): Unit = event(name) {
        failure = fail
        while (runJob()) snap()
        failure = null
        windows = emptySet()
    }

    /** 世代のファイルの書き込み（置き換え）を失敗させて、列を進める */
    fun failGenerationWrites(): Unit = runJobs("書き込みの失敗") { change, path ->
        change == StoreChange.RENAME && path.fileName.toString().let { it.endsWith(".bin") && it != OwnerRecord.FILE_NAME }
    }

    fun failOwnerWrites(): Unit = runJobs("書き込みの失敗") { change, path ->
        change == StoreChange.RENAME && path.fileName.toString() == OwnerRecord.FILE_NAME
    }

    /** 削除を失敗させて、列を進める */
    fun failDeletes(): Unit = runJobs("削除の失敗") { change, _ -> change == StoreChange.DELETE }

    /**
     * [owner] の NBT が指す台の世代のファイルを、途中で切って壊す（ディスクの破損）。口（[StoreChangeHook]）を通らない変更なので、
     * 変わるファイルはここで知らせる。壊した世代を基準にする差分も、戻せなくなったものとして台帳に覚える
     */
    fun damage(owner: MachineOwner, damage: Damage): Unit = event("世代が壊れる") {
        val nbt = chunks.getValue(owner).first()
        val id = nbt?.id ?: return@event
        val onDisk = DiskImage.of(root).generations(id)
        val newest = onDisk.keys.lastOrNull { it <= nbt.generation } ?: return@event
        val targets = when (damage) {
            Damage.BASE -> listOf(onDisk.getValue(newest).baseGeneration ?: newest)
            Damage.NEWEST -> listOf(newest)
            Damage.ALL -> onDisk.keys.toList()
        }
        for (generation in targets) {
            val blob = onDisk[generation] ?: continue
            val file = store.generationFile(id, generation)
            snap(StoreChange.WRITE_TEMP, file)
            val cut = blob.bytes.copyOf(blob.bytes.size / 2)
            Files.write(file, cut)
            val dependents = onDisk.values.filter { it.baseGeneration == generation }
            ledger = ledger.copy(damaged = ledger.damaged + Blob.of(cut) + dependents)
        }
    }

    /** 完了を受け取る */
    fun receive(): Unit = event("完了の受け取り") {
        for (completion in store.pollCompleted()) {
            val case = completion.pending.tag as Case
            completion.result?.let { if (adoptsCompletion(case.identity, case.currentIdentity, it.identity)) case.identity = it.identity }
            completion.refusal?.let { refusals += it }
            if (case.pendingSave === completion.pending) case.pendingSave = null
        }
    }

    /** チャンクを保存する: 印を付けて（`ChunkDataEvent.Save`）から、NBT がディスクに行く */
    fun chunkSave(owner: MachineOwner): Unit = event("チャンクの保存") { saveChunk(owner) }

    private fun saveChunk(owner: MachineOwner) {
        removedBlocks -= owner
        val nbt = cases[owner]?.toNbt()
        if (nbt?.id != null) store.markChunkGeneration(nbt.id, nbt.generation, owner)
        chunks[owner] = listOf(nbt) + chunks[owner].orEmpty().ifEmpty { listOf(null) }.take(1)
    }

    /** アンロード: 取り出して予約 → 予約の世代を NBT に載せる → チャンクの保存。書き終わりは待たない（ADR 0084 の規則 4） */
    fun unload(owner: MachineOwner) {
        event("アンロードの予約") {
            val case = caseAt(owner)
            submit(case, CapturePolicy.KILL_TRANSIENT)
            case.pendingSave?.let { case.identity = it.identity }
        }
        event("アンロードのチャンクの保存") { saveChunk(owner) }
        event("アンロード") { leave(caseAt(owner)) }
    }

    private fun leave(case: Case) {
        case.currentIdentity?.let { index.removeIfOwner(it.id, case.owner) }
        cases.remove(case.owner)
    }

    /** ディスクの NBT から読み込む。電源が入っていれば復元する */
    fun load(owner: MachineOwner, transient: Transient = Transient.NONE): Unit = event("読み込み") {
        val nbt = checkNotNull(chunks.getValue(owner).first())
        enter(owner, nbt, transient)
    }

    private fun enter(owner: MachineOwner, nbt: CaseNbt, transient: Transient = Transient.NONE) {
        val case = Case(owner)
        cases[owner] = case
        if (nbt.id != null) {
            val claim = store.claim(nbt.id.toString(), nbt.generation, nbt.epoch, owner)
            case.identity = claim.identity
            case.lastClaim = claim.result
            claims += claim.result
        }
        case.poweredOn = nbt.poweredOn
        val id = case.currentIdentity?.id
        if (id != null && cases.values.count { it.currentIdentity?.id == id } > 1) {
            onCheck(RestoreCheck(0, null, false, false, mapOf(Invariant.UNIQUE_ID to ("C03" to "$id を 2 台が持つ"))))
        }
        if (case.poweredOn) restore(case, transient)
    }

    /** FULL でなくなった: 取り出して予約し、マシンを外す。NBT には載せない（規則 5） */
    fun demote(owner: MachineOwner): Unit = event("FULLでなくなる") {
        val case = caseAt(owner)
        submit(case, CapturePolicy.KILL_TRANSIENT)
        case.machine = null
    }

    /** FULL に戻った: claim は呼び直さず、今の ID から復元する */
    fun promote(owner: MachineOwner): Unit = event("FULLに戻る") { restore(caseAt(owner), Transient.NONE) }

    /** プレイヤーが壊す */
    fun breakBlock(owner: MachineOwner): Unit = event("壊す") {
        val case = caseAt(owner)
        case.currentIdentity?.let { store.delete(it.id) }
        leave(case)
        removedBlocks += owner
    }

    /** ブロックが NBT ごと [to] へ動く（E17。取り出さずに外し、動いた先が引き取る） */
    fun carry(from: MachineOwner, to: MachineOwner): Unit = event("引き取り") {
        val case = caseAt(from)
        leave(case)
        removedBlocks += from
        enter(to, case.toNbt())
    }

    /** [from] の NBT を写したブロックを [to] に置く */
    fun paste(from: MachineOwner, to: MachineOwner): Unit = event("写し") { enter(to, checkNotNull(cases[from]?.toNbt() ?: chunks.getValue(from).first())) }

    /** ほかの MOD などがブロックを消した（保存データは残り、掃除が拾う） */
    fun vanish(owner: MachineOwner): Unit = event("ブロックだけ消える") {
        leave(caseAt(owner))
        removedBlocks += owner
    }

    /** わざと壊す: 読み込んだ台を索引が忘れる */
    fun forgetIndex(owner: MachineOwner): Unit = index.removeIfOwner(caseAt(owner).currentIdentity!!.id, owner)

    /** 掃除（ADR 0564）を最後まで進める。[blindProbe] はわざと壊す確かめ用（ケースのある位置も「ない」と答える） */
    fun cleanUp(blindProbe: Boolean = false): Unit = event("掃除") {
        val before = DiskImage.of(root)
        val probe = MachineReferenceProbe { _, owner, answer ->
            val present = !blindProbe && chunks[owner]?.first() != null
            answer.accept(if (present) MachineReference.PRESENT else MachineReference.ABSENT)
        }
        val cleanup = SaveCleanup(store, modules, probe) { CLEANUP_NOW }
        var ticks = 0
        while (!cleanup.finished) {
            check(++ticks < 1_000) { "掃除が終わらない" }
            cleanup.tick()
            while (runJob()) snap()
        }
        store.pollCompleted()

        val after = DiskImage.of(root)
        val removed = before.entries.keys - after.entries.keys
        removedDirectories += removed.count(MACHINE_DIRECTORY::matches)
        removedModules += removed.count(MODULE_FILE::matches)
        for (id in chunks.values.mapNotNull { it.first()?.id }) {
            val lost = before.generations(id).keys - after.generations(id).keys
            if (lost.isEmpty()) continue
            val detail = "NBT が指す $id の世代 $lost を掃除が消した"
            onCheck(RestoreCheck(0, null, false, false, mapOf(Invariant.REFERENCES_EXIST to ("E26" to detail))))
        }
    }

    /** サーバーを正しく止めて開き直す。読み込みはしない */
    fun restart() {
        // 停止は、再起動を待つ台も写す。読み込まれていないチャンクの NBT は変わらない
        for (owner in cases.keys.toList()) event("停止の取り出し") { submit(caseAt(owner), CapturePolicy.KILL_TRANSIENT) }
        event("停止") {
            while (runJob()) snap()
        }
        receive()
        for (owner in (cases.keys + removedBlocks).toList()) chunkSave(owner)
        runJobs()
        cases.clear()
        chunks.replaceAll { _, history -> history.take(1) }
        DiskImage.age(root)
        open()
    }

    // ---- 復元 ----

    /** 復元の順番が来た（[MachineResidence.startRestore]）。G は [Case.currentIdentity] の世代 */
    private fun restore(case: Case, transient: Transient) {
        val id = case.currentIdentity
        // その ID の書き込みの仕事が終わるまで、順番は来ない（#1273）
        while (id != null && !store.awaitRestorable(id.id, 0)) {
            check(runJob())
            snap()
        }
        if (ColdBootCause.forColdStart(true, id != null, case.lastClaim?.isNewId == true && id?.generation == 0L) != null) {
            startRun(case, null)
            return
        }
        id!!
        store.prepareRestore(id.id)
        val g = id.generation
        val onDisk = DiskImage.of(root).generations(id.id)
        // その ID の仕事は終わったので、このサーバーで始めた走りの窓は閉じている。残るのは、窓の中で落ちて開き直したときだけで、
        // 新しい走りを始めたことはどこにも残っていないので、前の走りがその台の時間線に戻る
        windows = windows - id.id
        val inWindow = id.id in reopenedInWindow
        reopenedInWindow = reopenedInWindow - id.id
        val before = ledger
        if (inWindow) {
            ledger = ledger.undoNewRun(id.id)
            // 全部消す途中で落ちて基準を失った差分は、始めなかったことにはならない（もう戻せない）
            for ((generation, blob) in onDisk) {
                val mark = blob.mark ?: continue
                val cell = before.discarded[mark] ?: continue
                if (judgeGeneration(store, modules, id.id, generation).broken) ledger = ledger.discard(listOf(mark), cell)
            }
        }
        val larger = onDisk.filterKeys { it > g }.values.mapNotNull { it.mark }
        val largerCell = when {
            transient == Transient.LISTING -> "X06"
            g in onDisk -> "V04"
            onDisk.keys.any { it < g } -> "V06"
            else -> "V07"
        }
        ledger = ledger.discard(larger, largerCell)
        // 大きい世代は、読む前に消し終える。列挙できなければ何も消さない
        val hasNewer = transient != Transient.LISTING && onDisk.keys.any { it > g }
        var cleared = !hasNewer || finish(store.discardNewer(id.id, g) { false })
        // 大きい世代を消せなければ、候補を 1 つも読まずに冷えた起動にする（X27。`MachineRestore.discardNewer`）
        val judged = if (cleared) {
            withTransient(transient) { judgeRestore(store, modules, id.id, g) }
        } else {
            RestoreVerdict(null, GenerationVerdict(ColdBootCause.RESTORE_FAILED), emptyMap())
        }
        val selected = judged.selected
        val verdict = judged.verdict
        // 壊れていて飛ばした世代は、動き出す前に消し終える。消せなければ、これも X27（`MachineRestore.prepare`）
        if (verdict.cause == null && transient != Transient.BUSY && judged.skipped.isNotEmpty()) {
            cleared = finish(store.discardNewer(id.id, selected!!) { false })
        }
        val mark = selected?.let { onDisk.getValue(it).mark }
        val cause = if (cleared) verdict.cause ?: ColdBootCause.RESTORE_FAILED.takeIf { transient == Transient.BUSY } else ColdBootCause.RESTORE_FAILED
        val restored = cause == null

        val violations = LinkedHashMap<Invariant, Pair<String, String>>()
        if (restored) {
            before.discarded[mark]?.let { cell ->
                violations[Invariant.NO_DISCARDED] = (if (inWindow && cell in NEW_RUN_CELLS) WINDOW_CELL else cell) to "捨てた世代に戻した"
            }
        } else {
            val expected = expectedGeneration(id.id, onDisk, g)
            if (expected != null) {
                val cell = when {
                    !cleared -> "X27"
                    transient == Transient.LISTING -> "X06"
                    transient == Transient.BUSY -> "X24"
                    verdict.cause == ColdBootCause.MODULE_MISSING -> "X14"
                    else -> "V09"
                }
                violations[Invariant.NO_NEEDLESS_COLD_BOOT] = cell to "冷えた起動にした（$cause）"
            }
        }
        // 捨てた時間線の世代は、全部消す途中で落ちると、基準を失って壊れて見える。戻してはいけないものなので、数えない。
        // わざと壊した世代（[damage]）も、壊れていて当然なので数えない
        val lost = judged.skipped.entries.firstOrNull { (generation, _) ->
            val blob = onDisk.getValue(generation)
            blob.mark !in before.discarded && blob !in before.damaged
        }
        if (lost != null) {
            violations[Invariant.REFERENCES_EXIST] = "V09" to lost.value
        } else if (verdict.cause == ColdBootCause.MODULE_MISSING) {
            violations[Invariant.REFERENCES_EXIST] = "X14" to verdict.detail
        }
        val isDelta = selected != null && onDisk.getValue(selected).baseGeneration != null
        onCheck(RestoreCheck(g, selected, restored, isDelta, violations, verdict.coldBoot, judged.skipped.size))

        if (restored) {
            if (before.discarded[mark] in NEW_RUN_CELLS) ledger = before.undoNewRun(id.id).discard(larger, largerCell)
            ledger = ledger.revive(mark!!)
            val hash = modulesOf(store.readGeneration(id.id, selected!!).snapshot).single()
            case.machine = ModelMachine(mark, SavedModule(hash, modules.get(hash)!!))
            return
        }
        // 冷えた起動。再起動の途中の写し（X10）と、中身が全部戻せないと確かめた世代（V10）は、捨てた時間線になる
        val cell = when {
            verdict.coldBoot == ColdBootReason.REBOOT_PENDING -> "X10"
            verdict.broken -> "V10"
            else -> null
        }
        startRun(case, cell)
    }

    /** 復元が待つ仕事 [work] が終わるまで、書き込みの列を進める。成功したら `true` */
    private fun finish(work: CompletableFuture<Unit>): Boolean {
        while (!work.isDone) {
            check(runJob())
            snap()
        }
        return !work.isCompletedExceptionally
    }

    private fun <T> withTransient(transient: Transient, body: () -> T): T {
        val lister = store.generationLister
        if (transient == Transient.LISTING) store.generationLister = { throw IOException("Input/output error") }
        return try {
            body()
        } finally {
            store.generationLister = lister
        }
    }

    /**
     * 規則（V03〜V09）が戻す世代: G 以下を大きい順に見て、中身が壊れているものだけ前へ進む。戻せる世代がない・捨てた時間線のものなら `null`。
     * 読めるがほかの理由で戻せない（V12）なら、前へ進まずに `null`
     */
    private fun expectedGeneration(id: UUID, onDisk: Map<Long, Blob>, g: Long): Long? {
        for (generation in onDisk.keys.filter { it <= g }.sortedDescending()) {
            val verdict = judgeGeneration(store, modules, id, generation)
            if (verdict.broken) continue
            return generation.takeIf { verdict.cause == null && onDisk.getValue(it).mark !in ledger.discarded }
        }
        return null
    }

    private companion object {
        const val CLEANUP_NOW = 100L * 24 * 60 * 60 * 1000
        val MACHINE_DIRECTORY = Regex("machines/[0-9a-f-]{36}")
        val MODULE_FILE = Regex("modules/[0-9a-f]{64}\\.wasm")
    }
}
