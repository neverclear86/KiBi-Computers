package pro.ikili.kibicomputers.core.runtime.asyncify

import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.WasmAsyncState
import pro.ikili.kibicomputers.core.runtime.WasmExternKind
import pro.ikili.kibicomputers.core.runtime.WasmFuelHandler
import pro.ikili.kibicomputers.core.runtime.WasmFunctionType
import pro.ikili.kibicomputers.core.runtime.WasmHostFunction
import pro.ikili.kibicomputers.core.runtime.WasmInstance
import pro.ikili.kibicomputers.core.runtime.WasmInstanceConfig
import pro.ikili.kibicomputers.core.runtime.WasmLinkException
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.WasmModule
import pro.ikili.kibicomputers.core.runtime.WasmSharedFuel
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.WasmTrapKind
import pro.ikili.kibicomputers.core.runtime.WasmValueType
import pro.ikili.kibicomputers.core.runtime.endive.EndiveRuntime
import pro.ikili.kibicomputers.core.runtime.endive.callWithRefs
import pro.ikili.kibicomputers.core.runtime.endive.interpretedFunctions
import pro.ikili.kibicomputers.core.runtime.endive.isCompiled
import pro.ikili.kibicomputers.core.runtime.endive.rawInstance
import pro.ikili.kibicomputers.core.runtime.fuel.FuelInjector
import pro.ikili.kibicomputers.core.wasi.kibi.WitTool
import pro.ikili.kibicomputers.engine.endive.runtime.Instance
import pro.ikili.kibicomputers.engine.endive.wasm.Parser
import pro.ikili.kibicomputers.engine.endive.wasm.types.ExternalType
import pro.ikili.kibicomputers.engine.endive.wasm.types.ValType
import java.util.zip.CRC32

/**
 * [TransformComparator] の動かし方の 1 つ。[name] は失敗の名前に入る。
 *
 * @property compile ランタイムコンパイラでコンパイルして動かす（偽ならインタプリタだけ）
 * @property debug 変換の形。`null` なら、燃料の挿入も待機点への変換もしない
 * @property fuel 1 回に渡す燃料。1 なら、燃料の確かめのたびに切れて巻き戻す
 * @property suspendImports 待つ import（[HostImport]）も、呼ばれるたびに巻き戻す
 */
internal class RunForm(
    val name: String,
    val compile: Boolean,
    val debug: AsyncifyDebug?,
    val fuel: Long = AMPLE_FUEL,
    val suspendImports: Boolean = false,
) {
    companion object {
        /** 比べる並びの 1 回の呼び出しが使い切らないだけの燃料。これを使い切ったら、終わらないとみなして失敗にする */
        const val AMPLE_FUEL: Long = 1L shl 24

        /** 比べる相手: 変換なしのインタプリタ */
        val REFERENCE: RunForm = RunForm("基準", compile = false, debug = null)

        /** 変換なしのコンパイル。比べる対象ではなく、食い違ったときに Endive の誤りか変換の誤りかを見分けるために動かす */
        val PLAIN_COMPILED: RunForm = RunForm("変換なし・コンパイル", compile = true, debug = null)

        private fun form(compile: Boolean, debug: AsyncifyDebug, fuel: Long, suspendImports: Boolean = false) = RunForm(
            listOfNotNull(
                if (compile) "コンパイル" else "インタプリタ",
                debug.name.takeIf { debug != AsyncifyDebug.NONE },
                if (fuel == AMPLE_FUEL) "燃料 十分" else "燃料 $fuel",
                "import で待つ".takeIf { suspendImports },
            ).joinToString("・"),
            compile, debug, fuel, suspendImports,
        )

        /**
         * 本番の順（挿入 → 変換）の形を、インタプリタとコンパイルの両方で、燃料 1・小さい素数・切れない量で。戻さないローカルを壊す形は、
         * 変換の出力の誤り（生存解析の漏れ）を見つけるもので、動かす側によらないので、インタプリタだけで動かす（CI の時間を抑える）
         */
        val ALL: List<RunForm> = listOf(false, true).flatMap { compile -> listOf(1L, 13L, AMPLE_FUEL).map { form(compile, AsyncifyDebug.NONE, it) } } +
            form(false, AsyncifyDebug.POISON_UNSAVED, 1)

        /** [ALL] から、いちばん多く巻き戻す形だけを残したもの（分岐・ループのない計算だけの並びに使い、CI の時間を抑える） */
        val DENSE: List<RunForm> = listOf(form(true, AsyncifyDebug.NONE, 1), form(false, AsyncifyDebug.POISON_UNSAVED, 1))

        /** 待つ import でも巻き戻す形（燃料切れと合わせて） */
        val SUSPENDING: List<RunForm> = listOf(false, true).map { form(it, AsyncifyDebug.POISON_UNSAVED, 13, suspendImports = true) }
    }
}

/** 比較器が渡すホストの関数。値は引数だけで決まること（動かし方で呼ぶ回数・順が同じなら、同じ値になる）。止まりうる import として変換する */
internal class HostImport(val module: String, val name: String, val type: WasmFunctionType, val value: (LongArray) -> LongArray = { LongArray(0) }) {
    companion object {
        /** 仕様のテストの `spectest` モジュールの関数（何も返さない） */
        val SPECTEST: List<HostImport> = listOf(
            "print" to emptyList(),
            "print_i32" to listOf(WasmValueType.I32),
            "print_i64" to listOf(WasmValueType.I64),
            "print_f32" to listOf(WasmValueType.F32),
            "print_f64" to listOf(WasmValueType.F64),
            "print_i32_f32" to listOf(WasmValueType.I32, WasmValueType.F32),
            "print_f64_f64" to listOf(WasmValueType.F64, WasmValueType.F64),
        ).map { (name, params) -> HostImport("spectest", name, WasmFunctionType.of(params, emptyList())) }
    }
}

/**
 * 変換をわざと壊す口（比較器が壊れた変換を見つけることを確かめる）。本番のコードには壊す口を置かず、出力と退避した値をここで変える
 *
 * @property metered 燃料の計測コードを挿入した後のバイト列を変える（長さは変えない。位置の表がずれるため）
 * @property transformed 待機点に変換した後のバイト列を変える
 * @property saved 巻き戻した直後の退避先を変える
 */
internal class Breakage(
    val metered: (ByteArray) -> ByteArray = { it },
    val transformed: (ByteArray) -> ByteArray = { it },
    val saved: (SaveStack) -> Unit = {},
)

/** 比べた中身がどれだけ動いたか（空振りを見つけるための数）。[plus] で足し合わせる */
internal data class CompareStats(
    /** 変換した形で読もうとしたモジュールの数（モジュール × 変換の形）と、そのうち段1 で変換できた数 */
    val modules: Int = 0,
    val stage1: Int = 0,
    /** 変換の前の関数の数と、そのうち書き換えた（止まりうる関数にした）数 */
    val functions: Int = 0,
    val rewritten: Int = 0,
    /** コンパイルして動かす形で読んだモジュールの数と、そのうち全部の関数をコンパイルできた数 */
    val compileTried: Int = 0,
    val compiled: Int = 0,
    /** 仕様・基準と比べた命令の数と、モジュールを作れずに動かせなかった命令の数（どちらも命令 × 動かし方） */
    val checked: Int = 0,
    val skipped: Int = 0,
    /** 燃料切れで巻き戻した回数、待つ import で巻き戻した回数 */
    val fuelUnwinds: Int = 0,
    val importUnwinds: Int = 0,
    /** 巻き戻せない所（start 関数の中、つながった複数のインスタンス）で切れて、巻き戻さずに補充した回数 */
    val held: Int = 0,
    /** 1 回の呼び出しの巻き戻しが [TransformComparator.MAX_ROUNDS] を超えて、配る燃料を増やした回数 */
    val raised: Int = 0,
) {
    operator fun plus(o: CompareStats): CompareStats = CompareStats(
        modules + o.modules, stage1 + o.stage1, functions + o.functions, rewritten + o.rewritten, compileTried + o.compileTried, compiled + o.compiled,
        checked + o.checked, skipped + o.skipped, fuelUnwinds + o.fuelUnwinds, importUnwinds + o.importUnwinds, held + o.held, raised + o.raised,
    )
}

/** 比べた結果。[failures] の鍵は `<命令の key> [<動かし方>]`（最後の状態の食い違いは `<並びの名前>:end [<動かし方>]`） */
internal class CompareReport(val failures: Map<String, String>, val stats: CompareStats)

/**
 * 変換の比較器（#1262）: 燃料の挿入と待機点への変換が、プログラムの意味を変えないことを確かめる。
 *
 * [script] を、変換なしのインタプリタ（[RunForm.REFERENCE]）と、本番と同じ手順（`FuelInjector.inject` → `Instrumentation.transformStage1`）で
 * 変換した [forms] のそれぞれで動かし、次を比べる: 戻り値・トラップの種類・import の呼び出しの列（名前と引数）・最後のメモリ・グローバル・テーブル・
 * drop したセグメント。あわせて、呼び出しのたびに、状態が NORMAL で、退避した値と参照が残っていないことも確かめる。
 * Endive 自身も誤る（#1271）ので、仕様の期待値があれば、基準も含めたすべての動かし方をそれとも比べる（基準が仕様と違うときは、基準とは比べない）。
 *
 * - 止まりうる関数の起点は [roots]（既定はすべての関数）。燃料の確かめがどれも待ち点になり、少ない燃料で密に巻き戻せる
 * - 段1 で変換できなかったモジュールは失敗にする（段2 に落とさない。設計書の決定 2 の T2 の条件）
 * - 巻き戻さずに補充だけで続ける所: インスタンスを作っている間（start 関数。本番と同じ）と、関数・テーブル・グローバルでつながった複数の
 *   インスタンス（状態がインスタンスごとにあり、呼んだ側が巻き戻しを知らないため。本番の p1 はインスタンスが 1 つ）
 * - グローバルを import するモジュールは、燃料を共有する形（p2 の core モジュールの形）で計測する（共有しない形は断るため）
 */
internal class TransformComparator(
    private val script: WasmScript,
    private val forms: List<RunForm>,
    private val roots: (definedIndex: Int) -> Boolean = { true },
    private val hosts: List<HostImport> = HostImport.SPECTEST,
    private val breakage: Breakage = Breakage(),
) {
    private var stats = CompareStats()

    /** 元のモジュールの形（比べるときに、変換で足した関数・グローバルの分の番号を戻す） */
    private class Shape(wasm: ByteArray) {
        private val module = Parser.parse(wasm)
        val importedFunctions = module.importSection().count(ExternalType.FUNCTION)
        val functions = importedFunctions + module.functionSection().functionCount()
        val importedGlobals = module.importSection().count(ExternalType.GLOBAL)
        val globals = importedGlobals + module.globalSection().globalCount()
        val hasMemory = module.importSection().count(ExternalType.MEMORY) + module.memorySection().map { it.memoryCount() }.orElse(0) > 0
    }

    private val shapes = HashMap<ScriptCommand.Module, Shape>()

    /** 読んだモジュール（命令と、変換の形・コンパイルの有無ごと）。燃料の量だけが違う動かし方で使い回す。変換・読み込みの失敗も残す */
    private val loaded = HashMap<Triple<ScriptCommand.Module, AsyncifyDebug?, Boolean>, Result<WasmModule>>()
    private val transformed = HashMap<Pair<ScriptCommand.Module, AsyncifyDebug>, Result<ByteArray>>()

    private fun shape(c: ScriptCommand.Module): Shape = shapes.getOrPut(c) { Shape(c.wasm) }

    /** 本番と同じ手順で書き換える（`Instrumentation.applyDetailed` の段1。グローバルの import があれば、共有の燃料） */
    private fun transform(c: ScriptCommand.Module, debug: AsyncifyDebug): ByteArray = transformed.getOrPut(c to debug) {
        stats += CompareStats(modules = 1)
        runCatching {
            val metered = FuelInjector.inject(c.wasm, sharedGlobal = shape(c).importedGlobals > 0).let {
                FuelInjector.Result(breakage.metered(it.bytes), it.checks, it.charges, it.maxUnchecked, it.sizesBefore, it.sizesAfter, it.fuelFunc, it.sites, it.gcFunc)
            }
            val r = Instrumentation.transformStage1(metered, hosts.mapTo(HashSet()) { "${it.module}.${it.name}" }, debug, roots)
            stats += CompareStats(stage1 = 1, functions = r.functions, rewritten = r.instrumented)
            breakage.transformed(r.bytes)
        }
    }.getOrThrow()

    private fun load(c: ScriptCommand.Module, form: RunForm): WasmModule = loaded.getOrPut(Triple(c, form.debug, form.compile)) {
        runCatching {
            val bytes = if (form.debug == null) c.wasm else transform(c, form.debug)
            val module = EndiveRuntime(compile = form.compile).load(bytes)
            if (form.compile && form.debug != null) {
                stats += CompareStats(compileTried = 1, compiled = if (isCompiled(module) && interpretedFunctions(module).isEmpty()) 1 else 0)
            }
            module
        }
    }.getOrThrow()

    /** 命令を 1 つ動かした結果。[text] は比べる形にそろえた文（NaN はどれも同じ。関数の番号は元の番号） */
    private data class Outcome(
        val kind: Kind,
        val text: String,
        /** 仕様の期待値と比べる値（[Kind.RETURNED] のときだけ） */
        val values: List<Any?> = emptyList(),
        val trap: WasmTrapKind? = null,
        /** 呼び出しの後の、状態か退避先の誤り */
        val leftover: String? = null,
        val imports: List<String> = emptyList(),
    ) {
        enum class Kind { RETURNED, TRAPPED, INSTANTIATED, UNLINKABLE, FAILED, SKIPPED }

        override fun toString(): String = text + (leftover?.let { "、$it" } ?: "") + if (imports.isEmpty()) "" else "、import $imports"
    }

    fun compare(): CompareReport = onLargeStack {
        val failures = LinkedHashMap<String, String>()
        val reference = Run(RunForm.REFERENCE).also { it.run() }
        val plain by lazy { Run(RunForm.PLAIN_COMPILED).also { it.run() } }
        fun fail(i: Int, form: RunForm, message: String) {
            failures["${script.commands[i].key} [${form.name}]"] = "$message（基準: ${reference.outcomes[i]}、変換なし・コンパイル: ${plain.outcomes[i]}）"
        }
        val referenceWrong = BooleanArray(script.commands.size)
        for ((i, c) in script.commands.withIndex()) {
            val problem = specProblem(c, reference.outcomes[i]) ?: continue
            referenceWrong[i] = true
            fail(i, RunForm.REFERENCE, problem)
        }
        for (form in forms) {
            val run = Run(form).also { it.run() }
            for ((i, c) in script.commands.withIndex()) {
                val got = run.outcomes[i]
                if (got.kind == Outcome.Kind.SKIPPED) {
                    stats += CompareStats(skipped = 1)
                    continue
                }
                stats += CompareStats(checked = 1)
                val problem = specProblem(c, got) ?: got.leftover ?: if (referenceWrong[i]) null else referenceProblem(reference.outcomes[i], got)
                if (problem != null) fail(i, form, problem)
            }
            // 片方でしかできなかったインスタンスは、作る命令の失敗として出ている
            val differences = reference.finalState.keys.filter { it in run.finalState && reference.finalState[it] != run.finalState[it] }
            if (differences.isNotEmpty()) {
                failures["${script.name}:end [${form.name}]"] = differences.take(5).joinToString("、") {
                    "$it が ${run.finalState[it]}（基準: ${reference.finalState[it]}、変換なし・コンパイル: ${plain.finalState[it]}）"
                }
            }
            stats += CompareStats(fuelUnwinds = run.fuelUnwinds, importUnwinds = run.importUnwinds, held = run.held, raised = run.raised)
        }
        CompareReport(failures, stats)
    }

    /** 仕様の期待と違えば、その文。動かせなかったもの（[Outcome.Kind.SKIPPED]）は、元のモジュールの失敗だけを数える */
    private fun specProblem(c: ScriptCommand, got: Outcome): String? {
        if (got.kind == Outcome.Kind.SKIPPED) return null
        val ok = when (c) {
            is ScriptCommand.Register -> true
            is ScriptCommand.Module -> when (c.expected) {
                ModuleExpected.INSTANTIATES -> got.kind == Outcome.Kind.INSTANTIATED
                ModuleExpected.UNLINKABLE -> got.kind == Outcome.Kind.UNLINKABLE
                // 能動のセグメントが範囲の外の形は、Endive ではトラップでなく、インスタンスを作れない失敗になる
                ModuleExpected.UNINSTANTIABLE -> got.kind == Outcome.Kind.TRAPPED || got.kind == Outcome.Kind.UNLINKABLE
            }
            is ScriptCommand.Action -> when (val e = c.expected) {
                Expected.Completes -> got.kind == Outcome.Kind.RETURNED
                is Expected.Returns -> got.kind == Outcome.Kind.RETURNED && got.values.size == e.values.size && e.values.indices.all { matches(e.values[it], got.values[it]) }
                is Expected.Traps -> got.trap == e.kind
                Expected.Exhausts -> got.trap == WasmTrapKind.STACK_OVERFLOW
                Expected.Throws -> got.trap == WasmTrapKind.UNCAUGHT_EXCEPTION
            }
        }
        if (ok) return null
        val want = when (c) {
            is ScriptCommand.Module -> c.expected
            is ScriptCommand.Action -> when (val e = c.expected) {
                is Expected.Returns -> e.values
                is Expected.Traps -> e.kind
                else -> e
            }
            is ScriptCommand.Register -> ""
        }
        return "仕様と違う: $got（値: ${got.values}、仕様: $want）"
    }

    private fun referenceProblem(reference: Outcome, got: Outcome): String? =
        if (reference.kind == got.kind && reference.text == got.text && reference.imports == got.imports) null else "基準と違う: $got"

    private fun matches(want: ScriptValue, got: Any?): Boolean = when (want) {
        is ScriptValue.Num -> got == want
        is ScriptValue.Nan -> got is ScriptValue.Num && got.type == want.type && isNan(got)
        is ScriptValue.Extern -> got == want
        is ScriptValue.Func -> got is FuncRef && (got.name == null) == want.isNull
    }

    private fun isNan(v: ScriptValue.Num): Boolean = when (v.type) {
        "f32" -> java.lang.Float.intBitsToFloat(v.bits.toInt()).isNaN()
        "f64" -> java.lang.Double.longBitsToDouble(v.bits).isNaN()
        else -> false
    }

    /** 壊れた変換で終わらなくなった呼び出しを止める */
    private class DidNotFinish : RuntimeException()

    /** 関数の参照。[name] は、どのインスタンスの、元の何番の関数か（null の参照なら `null`） */
    private data class FuncRef(val name: String?)

    /** 並びの中で作ったインスタンス 1 つ。[wasm] は、作るのに失敗したら `null` */
    private inner class Live(val ordinal: Int, val shape: Shape) {
        val stack = SaveStack()
        var wasm: WasmInstance? = null

        /** 関数・テーブル・グローバルでつながったインスタンスの組（同じ組なら同じオブジェクト） */
        var group: HashSet<Live> = hashSetOf(this)
        val raw: Instance get() = rawInstance(checkNotNull(wasm))

        fun link(other: Live) {
            if (group === other.group) return
            val merged = group
            merged += other.group
            for (l in other.group) l.group = merged
        }
    }

    /** [script] を [form] で最初から最後まで動かす */
    private inner class Run(private val form: RunForm) {
        val outcomes = ArrayList<Outcome>()
        val finalState = LinkedHashMap<String, String>()
        var fuelUnwinds = 0
        var importUnwinds = 0
        var held = 0
        var raised = 0

        private val all = ArrayList<Live>()
        private val named = HashMap<String, Live?>()
        private val registered = HashMap<String, Live?>()
        private var current: Live? = null
        private val shared = WasmSharedFuel(form.fuel)
        private val spectest = SPECTEST.instantiate(WasmInstanceConfig.EMPTY)
        private var spectestTableUser: Live? = null

        /** 今の呼び出しで 1 回に渡す燃料と、巻き戻してよいか */
        private var grant = form.fuel
        private var mayUnwind = false
        private var calls = ArrayList<String>()

        /** 今の命令で、巻き戻さずに補充した回数 */
        private var refills = 0

        fun run() {
            try {
                for (c in script.commands) {
                    calls = ArrayList()
                    refills = 0
                    outcomes += when (c) {
                        is ScriptCommand.Module -> module(c)
                        is ScriptCommand.Register -> Outcome(Outcome.Kind.RETURNED, "登録").also { registered[c.alias] = if (c.name == null) current else named[c.name] }
                        is ScriptCommand.Action -> action(c)
                    }
                }
                for (l in all) if (l.wasm != null) snapshot(l)
                finalState["spectest のメモリ"] = memory(rawInstance(spectest))
            } finally {
                all.forEach { it.wasm?.close() }
                spectest.close()
            }
        }

        private fun module(c: ScriptCommand.Module): Outcome {
            val live = Live(all.size, shape(c))
            all += live
            val outcome = try {
                val module = load(c, form)
                live.wasm = module.instantiate(config(module, live))
                Outcome(Outcome.Kind.INSTANTIATED, "インスタンスを作れた")
            } catch (e: WasmLinkException) {
                Outcome(Outcome.Kind.UNLINKABLE, "インスタンスを作れない")
            } catch (e: WasmTrapException) {
                Outcome(Outcome.Kind.TRAPPED, "トラップ ${e.kind}", trap = e.kind)
            } catch (e: AsyncifyUnsupported) {
                Outcome(Outcome.Kind.FAILED, "段1 で変換できない: ${e.message}")
            } catch (e: WasmLoadException) {
                Outcome(Outcome.Kind.FAILED, "読み込めない: ${e.message}")
            } catch (e: DidNotFinish) {
                Outcome(Outcome.Kind.FAILED, "start 関数が終わらない")
            }
            if (c.expected == ModuleExpected.INSTANTIATES) {
                current = live
                if (c.name != null) named[c.name] = live
            }
            return outcome.copy(imports = calls)
        }

        private fun config(module: WasmModule, live: Live): WasmInstanceConfig {
            val builder = WasmInstanceConfig.builder().asyncStack(live.stack).fuel(form.fuel, handler).sharedFuel(shared)
            mayUnwind = false
            grant = form.fuel
            // 同じ名前の import が 2 つあっても、渡すのは 1 回
            for (imp in module.imports.distinctBy { it.module to it.name }) {
                val host = hosts.firstOrNull { it.module == imp.module && it.name == imp.name }
                if (host != null) {
                    builder.hostFunction(host.module, host.name, host.type, hostFunction(host, live))
                } else if (imp.module == "spectest") {
                    builder.importExtern(imp.module, imp.name, spectest.extern(imp.name) ?: continue)
                    if (imp.kind == WasmExternKind.TABLE) spectestTableUser?.link(live) ?: run { spectestTableUser = live }
                } else {
                    val owner = registered[imp.module] ?: continue
                    builder.importExtern(imp.module, imp.name, owner.wasm?.extern(imp.name) ?: continue)
                    if (imp.kind != WasmExternKind.MEMORY && imp.kind != WasmExternKind.TAG) owner.link(live)
                }
            }
            return builder.build()
        }

        private val handler = object : WasmFuelHandler {
            override fun onFuelExhausted(instance: WasmInstance, remaining: Long): Long {
                if (grant >= RunForm.AMPLE_FUEL || ++refills > MAX_STEPS) throw DidNotFinish()
                held++
                return grant
            }

            override fun onFuelExhaustedUnwindable(instance: WasmInstance, remaining: Long): Long {
                if (instance.asyncState == WasmAsyncState.REWINDING) {
                    instance.asyncState = WasmAsyncState.NORMAL
                    return instance.fuel
                }
                if (!mayUnwind) return onFuelExhausted(instance, remaining)
                if (grant >= RunForm.AMPLE_FUEL) throw DidNotFinish()
                fuelUnwinds++
                instance.asyncState = WasmAsyncState.UNWINDING
                return remaining
            }
        }

        private fun hostFunction(host: HostImport, live: Live) = WasmHostFunction { instance, args ->
            if (form.suspendImports && mayUnwind && instance.asyncState == WasmAsyncState.NORMAL) {
                importUnwinds++
                instance.asyncState = WasmAsyncState.UNWINDING
                LongArray(host.type.results.size)
            } else {
                if (instance.module.isAsyncified && instance.asyncState == WasmAsyncState.REWINDING) {
                    check(live.stack.isEmpty) { "巻き直しで着いたのに、退避した値が残っている" }
                    instance.asyncState = WasmAsyncState.NORMAL
                }
                if (calls.size >= MAX_STEPS) throw DidNotFinish()
                calls += args.withIndex().joinToString(", ", "${host.name}(", ")") { (i, a) -> text(num(host.type.params[i].name.lowercase(), a)) }
                host.value(args)
            }
        }

        private fun action(c: ScriptCommand.Action): Outcome {
            val live = if (c.name == null) current else named[c.name]
            val instance = live?.wasm ?: return Outcome(Outcome.Kind.SKIPPED, "インスタンスがない")
            if (c.global) {
                val g = live.raw.exports().global(c.field)
                return returned(listOf(value(live.raw, g.type, g.valueLow, g.refValue)))
            }
            val type = live.raw.exportType(c.field)
            val args = LongArray(c.args.size) { i ->
                when (val a = c.args[i]) {
                    is ScriptValue.Num -> if (a.type == "i32") a.bits.toInt().toLong() else a.bits
                    is ScriptValue.Func -> if (a.isNull) NULL_FUNC else error("${c.key}: null でない関数の参照は渡せない")
                    else -> 0
                }
            }
            val refs = Array<Any?>(c.args.size) { (c.args[it] as? ScriptValue.Extern)?.id }
            val exhausts = c.expected == Expected.Exhausts
            grant = if (exhausts) RunForm.AMPLE_FUEL else form.fuel
            mayUnwind = form.debug != null && !exhausts && live.group.size == 1
            val outcome = try {
                if (form.debug != null) instance.fuel = grant
                val result = instance.rewinding({ grant }, { round -> beforeRewind(live, round) }) { callWithRefs(instance, c.field, args, refs) }
                val types = type.returns()
                returned(types.indices.map { value(live.raw, types[it], result.longs()?.getOrNull(it) ?: 0, result.refs()?.getOrNull(it)) })
            } catch (e: WasmTrapException) {
                Outcome(Outcome.Kind.TRAPPED, "トラップ ${e.kind}", trap = e.kind)
            } catch (e: DidNotFinish) {
                Outcome(Outcome.Kind.FAILED, "終わらない（燃料 ${RunForm.AMPLE_FUEL} か、import か補充の $MAX_STEPS 回を使い切った）")
            } catch (e: RuntimeException) {
                Outcome(Outcome.Kind.FAILED, "想定外の例外 $e")
            }
            return outcome.copy(leftover = leftover(live), imports = calls)
        }

        private fun beforeRewind(live: Live, round: Int) {
            breakage.saved(live.stack)
            // 少ない燃料では、深い再帰や長いループの巻き直しが長くなりすぎるので、途中から配る量を増やす
            if (round % MAX_ROUNDS == 0) {
                grant = minOf(grant * 16, RunForm.AMPLE_FUEL)
                raised++
            }
        }

        /** 呼び出しが終わったのに、状態が NORMAL でないか、退避した値が残っていれば、その文（後の命令のために元に戻す） */
        private fun leftover(live: Live): String? {
            if (form.debug == null) return null
            val instance = checkNotNull(live.wasm)
            val state = instance.asyncState
            if (state == WasmAsyncState.NORMAL && live.stack.isEmpty) return null
            val message = "呼び出しの後に状態が $state で、値 ${live.stack.values.size} 個と参照 ${live.stack.refs.size} 個が残っている"
            instance.asyncState = WasmAsyncState.NORMAL
            live.stack.values.clear()
            live.stack.refs.clear()
            return message
        }

        private fun returned(values: List<Any?>): Outcome = Outcome(Outcome.Kind.RETURNED, values.joinToString(", ", "(", ")", transform = ::text), values)

        /** Endive の値（[bits] か参照 [ref]。関数の参照は [owner] の番号）を、動かし方によらない形にする */
        private fun value(owner: Instance, type: ValType, bits: Long, ref: Any?): Any = when {
            type == ValType.I32 -> num("i32", bits)
            type == ValType.I64 -> num("i64", bits)
            type == ValType.F32 -> num("f32", bits)
            type == ValType.F64 -> num("f64", bits)
            type.isObjectRef -> if (ref == null || ref is Int) ScriptValue.Extern(ref as Int?) else ref.javaClass.simpleName
            else -> func(owner, bits)
        }

        /** [owner] の関数 [index] の参照を、変換で足した import の分を除いた元の番号にする */
        private fun func(owner: Instance, index: Long): FuncRef {
            if (index == NULL_FUNC) return FuncRef(null)
            // 作るのに失敗したインスタンスの関数（共有のテーブルに残る）は、番号を戻せない
            val live = all.firstOrNull { it.wasm != null && it.raw === owner } ?: return FuncRef("ほかの関数")
            val added = owner.functionCount() - live.shape.functions
            val original = when {
                index < live.shape.importedFunctions -> index
                index < live.shape.importedFunctions + added -> return FuncRef("変換が足した関数 $index")
                else -> index - added
            }
            return FuncRef("${live.ordinal}.$original")
        }

        /** [live] の最後の状態（変換で足したものは除く） */
        private fun snapshot(live: Live) {
            val raw = live.raw
            val name = "インスタンス ${live.ordinal}"
            // 共有の燃料のグローバルは import の最後に、ほかの足したグローバルは定義の最後に並ぶ
            val sharedFuel = checkNotNull(live.wasm).module.sharesFuel
            for (i in 0 until live.shape.globals) {
                val g = raw.global(if (sharedFuel && i >= live.shape.importedGlobals) i + 1 else i)
                finalState["$name のグローバル $i"] = text(value(g.instance ?: raw, g.type, g.valueLow, g.refValue))
            }
            for (t in 0 until raw.tableCount()) {
                val table = raw.table(t)
                finalState["$name のテーブル $t"] = (0 until table.size()).joinToString(" ") { i ->
                    if (table.elementType().isObjectRef) text(value(raw, table.elementType(), 0, table.objRef(i))) else text(func(table.instance(i) ?: raw, table.ref(i).toLong()))
                }
            }
            if (live.shape.hasMemory) finalState["$name のメモリ"] = memory(raw)
            finalState["$name の drop した要素のセグメント"] = (0 until raw.elementCount()).filter { raw.element(it) == null }.toString()
            finalState["$name の drop したデータのセグメント"] = raw.module().dataSection().dataSegments().indices.filter { raw.dataSegmentData(it).isEmpty() }.toString()
        }

        private fun memory(raw: Instance): String {
            val memory = raw.memory()
            val pages = memory.pages()
            val crc = CRC32()
            var used = 0
            for (p in 0 until minOf(pages, MAX_COMPARED_PAGES)) {
                val bytes = memory.readBytes(p * PAGE, PAGE)
                if (bytes.all { it == 0.toByte() }) continue
                used++
                crc.update(p)
                crc.update(bytes)
            }
            return "$pages ページ（0 でない $used ページ、CRC ${crc.value.toString(16)}）"
        }

        private fun num(type: String, bits: Long): ScriptValue.Num = ScriptValue.Num(type, if (type == "i32" || type == "f32") bits and 0xFFFFFFFFL else bits)

        /** 比べる文。NaN のビットは仕様が決めないので、どれも同じにする */
        private fun text(v: Any?): String = when (v) {
            is ScriptValue.Num -> if (isNan(v)) "${v.type}:NaN" else "${v.type}:${v.bits.toString(16)}"
            is ScriptValue.Extern -> "extern:${v.id}"
            is FuncRef -> "func:${v.name}"
            else -> v.toString()
        }
    }

    companion object {
        /** 1 回の呼び出しで、これだけ巻き戻すたびに、配る燃料を 16 倍にする */
        const val MAX_ROUNDS: Int = 64

        /** 1 つの命令で、import を呼ぶ回数と、巻き戻さずに補充する回数の、それぞれの上限 */
        private const val MAX_STEPS = 100_000

        private const val NULL_FUNC = -1L
        private const val PAGE = 65536

        /** 中身を比べるメモリのページ数の上限（大きさは、いつも比べる） */
        private const val MAX_COMPARED_PAGES = 1024

        /** 仕様のテストが import する `spectest` の、関数でないもの（仕様のリポジトリの `interpreter/host/spectest.ml` と同じ値） */
        private val SPECTEST: WasmModule by lazy {
            EndiveRuntime(compile = false).load(
                WitTool.wat(
                    """
                    (module
                      (global (export "global_i32") i32 (i32.const 666))
                      (global (export "global_i64") i64 (i64.const 666))
                      (global (export "global_f32") f32 (f32.const 666.6))
                      (global (export "global_f64") f64 (f64.const 666.6))
                      (table (export "table") 10 20 funcref)
                      (memory (export "memory") 1 2))
                    """.trimIndent(),
                ),
            )
        }

        /** 深い再帰のテストが、呼んだスレッドのスタックの大きさに左右されないように、決まった大きさのスレッドで動かす */
        private fun <T> onLargeStack(block: () -> T): T {
            var result: Result<T>? = null
            Thread(null, { result = runCatching(block) }, "transform-comparator", 4L * 1024 * 1024).apply { start() }.join()
            return checkNotNull(result).getOrThrow()
        }
    }
}
