package pro.ikili.kibicomputers.core.kernel.process

import pro.ikili.kibicomputers.core.kernel.fd.StdioSource
import pro.ikili.kibicomputers.core.kernel.fd.StdioSpec
import pro.ikili.kibicomputers.core.kernel.vfs.FsException
import pro.ikili.kibicomputers.core.persist.SavedModule
import pro.ikili.kibicomputers.core.runtime.DeclaredKibiImports
import pro.ikili.kibicomputers.core.runtime.Instrumentation
import pro.ikili.kibicomputers.core.runtime.InterpreterUse
import pro.ikili.kibicomputers.core.runtime.KibiImportNames
import pro.ikili.kibicomputers.core.runtime.WasmLoadException
import pro.ikili.kibicomputers.core.runtime.WasmModule
import pro.ikili.kibicomputers.core.runtime.WasmRuntime
import pro.ikili.kibicomputers.core.runtime.WasmTrapException
import pro.ikili.kibicomputers.core.runtime.asyncify.AsyncifyUnsupported
import pro.ikili.kibicomputers.core.runtime.component.ComponentLimits
import pro.ikili.kibicomputers.core.runtime.component.WasmBinaryHeader
import pro.ikili.kibicomputers.core.runtime.component.WasmBinaryKind
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentHost
import pro.ikili.kibicomputers.core.runtime.component.link.ComponentProgram
import pro.ikili.kibicomputers.core.runtime.validation.LoadDeadline
import pro.ikili.kibicomputers.core.runtime.validation.ModuleLimits
import pro.ikili.kibicomputers.core.runtime.validation.ModulePrescan
import pro.ikili.kibicomputers.core.runtime.validation.NameSectionWork
import pro.ikili.kibicomputers.core.runtime.validation.ParseHeapWork
import pro.ikili.kibicomputers.core.runtime.validation.TypeResolveWork
import java.security.MessageDigest

/**
 * インスタンスを作ったモジュールの識別子。[WasmRuntime.load] に渡したバイト列（挿入があれば挿入の後）の SHA-256（32 バイト）。
 *
 * 保存する可変のグローバル・テーブルは挿入の後のモジュールに依存するので、復元のときにこれで照合する（#30 の結論 4）。
 */
internal class ModuleHash private constructor(private val digest: ByteArray) {
    /** 32 バイトのハッシュの写し */
    fun bytes(): ByteArray = digest.copyOf()

    override fun equals(other: Any?): Boolean = other is ModuleHash && digest.contentEquals(other.digest)

    override fun hashCode(): Int = digest.contentHashCode()

    override fun toString(): String = digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        /** ハッシュのバイト数 */
        const val SIZE: Int = 32

        fun of(loadedBytes: ByteArray): ModuleHash = ModuleHash(MessageDigest.getInstance("SHA-256").digest(loadedBytes))

        /** 保存したハッシュ（[SIZE] バイト）から作る（#82） */
        fun fromBytes(digest: ByteArray): ModuleHash {
            require(digest.size == SIZE) { "ハッシュは $SIZE バイト" }
            return ModuleHash(digest.copyOf())
        }
    }
}

/**
 * モジュールの出どころ（#82、ADR 0082）。保存データはこれでモジュールを指し、戻すとき（#85）にストア（`ModuleStore`）の元のバイト列から
 * 同じ読み込み方でやり直す（後のハッシュは [Program.hash] と照合する）。
 *
 * @property originalHash 元のバイト列（挿入・変換の前）の SHA-256（32 バイト。ストアのキー）
 * @property metered 燃料の計測コードを挿入したか
 * @property waitImports 止まりうる import（名前の順）
 * @property instrumentationVersion 挿入・変換の版（[Instrumentation.VERSION]。計測しないなら 0）
 * @property fuelYield 段1で変換できたか（[Program.fuelYield]）
 */
internal class ModuleSource(
    originalHash: ByteArray,
    val metered: Boolean,
    waitImports: Collection<String>,
    val instrumentationVersion: Int,
    val fuelYield: Boolean,
) {
    private val hash = originalHash.copyOf()

    init {
        require(hash.size == ModuleHash.SIZE) { "ハッシュは ${ModuleHash.SIZE} バイト" }
    }

    /** 止まりうる import（名前の順） */
    val waitImports: List<String> = waitImports.sorted()

    /** 元のバイト列の SHA-256（写し） */
    val originalHash: ByteArray get() = hash.copyOf()

    /** 元のバイト列の SHA-256 の16進小文字 */
    val originalHex: String get() = hash.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    override fun equals(other: Any?): Boolean = other is ModuleSource && hash.contentEquals(other.hash) && metered == other.metered &&
        waitImports == other.waitImports && instrumentationVersion == other.instrumentationVersion && fuelYield == other.fuelYield

    override fun hashCode(): Int = hash.contentHashCode()

    companion object {
        fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}

/**
 * 読み込んだモジュールと、その識別子の組。
 *
 * [fuelYield] は、燃料切れも待ち点にして読み込んだか（#339。[loadMetered] の段1）。[fuelYieldRejection] は、段1を断られて
 * 入力待ちだけの待ち点にした（段2）ときの、段1を断った理由（ログと調べもの用）。段2に落ちたモジュールは、止まりうる関数の中の
 * 燃料切れでもスレッドを持ったまま燃料を待つので、使う側（`exec` と復元）が理由をログに出す（`Machine.reportFuelYieldRejection`）。
 * コンポーネントなら、[fuelYield] は中の core モジュールに燃料切れの待ち点を作ったか、[fuelYieldRejection] は段2に落ちたモジュールの理由
 * （#803。[ComponentProgram.fuelYield]。保存しないので [moduleSource] には入れない）
 */
internal class Program private constructor(
    val hash: ModuleHash,
    private val coreModule: WasmModule?,
    /** モジュールの出どころ（#82。保存データがモジュールを指すのに使う） */
    val moduleSource: ModuleSource,
    val fuelYield: Boolean = false,
    val fuelYieldRejection: String? = null,
    /** コンポーネント（#263）なら、読み込んでリンクの計画まで済ませたもの。core モジュールなら `null` */
    val component: ComponentProgram? = null,
    /**
     * [ProgramCache] で強い参照で持つときの重さ（#687）。core モジュールは読み込む前のバイト数 ＋ 残る関数の本体の見積もり
     * （[WasmModule.retainedCodeBytes]。インタプリタで動く関数の命令の列。#1129）、コンポーネントは
     * [ComponentProgram.cacheWeight]（中の core モジュールの数と計画の大きさ、残る関数の本体を足した見積もり）
     */
    val cacheWeight: Long,
    /**
     * 使っている間に持ち続ける命令の列の見積もり（バイト。#1164）。core モジュールは [WasmModule.retainedCodeBytes]、コンポーネントは
     * [ComponentProgram.retainedCodeBytes]（中の core モジュールの合計）。読み込みのスレッドで決めた値で、プロセスを作るたびに読む（O(1)。
     * カーネルロックの中で lazy の数えを初めて動かさないように）
     */
    val retainedCodeBytes: Long = 0,
    /**
     * 検証を通った元のバイト列（挿入・変換の前。#1267）。サーバーの中で、読み込んだ後の元のバイト列を持つのはここだけで、モジュールの置き場
     * （`ModuleStore`）にも、保存のときにここから書く（[savedModule]）。書き換えない。コンポーネントは、保存できず置き場に要らないので `null`
     */
    val sourceBytes: ByteArray? = null,
    /** 読み込みの入口で版を直した `kibi:*` の import の、元の名前（#1328。断る文に出す）。コンポーネントは直さないので空 */
    val declaredImports: DeclaredKibiImports = DeclaredKibiImports.NONE,
) {
    /** 保存データが指すモジュール（[sourceBytes] と、そのハッシュ。#1285）。保存できないコンポーネントは `null` */
    val savedModule: SavedModule? = sourceBytes?.let { SavedModule(moduleSource.originalHash, it) }

    /**
     * 使っている間に、サーバー全体の勘定（`MachineScheduler.retainedCode`）に数えるヒープの重さ（バイト。#1164・#1267）:
     * [retainedCodeBytes] ＋ [sourceBytes] の大きさ。同梱の WASM（[BundledModules]）は 0 で、勘定に触らない
     */
    val heapWeight: Long =
        if (BundledModules.contains(moduleSource.originalHex)) 0 else retainedCodeBytes + (sourceBytes?.size ?: 0)

    /**
     * core モジュール（p1 のプログラム）。
     *
     * @throws IllegalStateException コンポーネントの Program（[component]）
     */
    val module: WasmModule
        get() = coreModule ?: throw IllegalStateException("コンポーネントの Program に core モジュールはない")

    /** 燃料を計測するか（コンポーネントなら、中の core モジュールに計測コードを挿入したか） */
    val isFuelMetered: Boolean get() = component?.metered ?: module.isFuelMetered

    /**
     * インタプリタで動くコードを持つなら、その理由と数（#931。[WasmModule.interpreterUse]）。コンポーネントなら中の core モジュールの和
     * （[ComponentProgram.interpreterUse]）。読み込みのときに決めた値で、プロセスを作るたびに読む（O(1)）
     */
    val interpreterUse: InterpreterUse? = component?.interpreterUse ?: coreModule?.interpreterUse

    /**
     * 運用者に見せるプログラムの名前（#931）: [hash] の16進の先頭 16 桁。core モジュールなら、読み込みのログ（`EndiveRuntime.moduleLabel`。
     * ランタイムに渡したバイト列の SHA-256）の先頭と同じ値になる。コンポーネントは元のバイト列の SHA-256（中の core モジュールのログの名前とは別）
     */
    val label: String get() = hash.toString().take(LABEL_HEX_DIGITS)

    companion object {
        /** [label] の桁数（`EndiveRuntime.moduleLabel` と同じ） */
        const val LABEL_HEX_DIGITS: Int = 16

        /**
         * 読み込んだコンポーネント [component] の Program（#263）。識別子は元のバイト列の SHA-256。
         * コンポーネントのプロセスは保存できない（`Machine` が保存できないものとして扱う。保存の形は #269）
         */
        fun component(component: ComponentProgram): Program {
            val sha = component.sha256
            val source = ModuleSource(sha, component.metered, emptyList(), if (component.metered) Instrumentation.VERSION else 0, false)
            return Program(
                ModuleHash.fromBytes(sha),
                null,
                source,
                component.fuelYield,
                component.fuelYieldRejection,
                component = component,
                cacheWeight = component.cacheWeight,
                retainedCodeBytes = component.retainedCodeBytes,
            )
        }

        /** [bytes] が Component Model のコンポーネント（layer 1）か（ヘッダーだけを見る。[loadExecutable] の見分けと同じ） */
        fun isComponent(bytes: ByteArray): Boolean = WasmBinaryHeader.kindOf(bytes) == WasmBinaryKind.COMPONENT

        /**
         * 実行ファイル [bytes] を読み込む（#687）。`Machine.exec` と復元（`MachineRestore`）の `ProgramCache` の loader はどちらもこれを使う
         * （同じキーで別の読み方をしないように、見分けをここ 1 か所に置く）。ヘッダーで見分け（[isComponent]）、
         *
         * - コンポーネント: [ComponentProgram.load] で読み込んでリンクの計画まで作る（ホストは [host]。[waitImports] は使わず、コンポーネント全体の解析で決めて、常に待機点への変換をかける（#757）。
         *   キャッシュのキーでも空にそろえる: [cacheWaitImports]）。待機点に変換できない作り（asyncify が扱えない命令、ゲストからゲストへの呼び出しの
         *   下の待ち、resource の dtor の中の待ち）は、`BLOCKING` で動かさずに [WasmLoadException] で断る（#844。#801 の結論。p1 の [loadMetered] と同じく、
         *   原因は [AsyncifyUnsupported] で [unsuspendableReason] で取り出せる。失敗は `ProgramCache` が覚える）。断る判断はここで渡す
         *   `requireWaitPoints` で、中のコンパイルの前に止める。止まりうる関数がないものは、止まりうる関数の中の作り（v128 のローカルなど）では断らない（#384 と同じ）。
         *   グローバル・要素セグメントの定数式の `v128.const` も断らない（p1 と同じ。#851）。WasmGC・型付き関数参照を使う core モジュールは、p1 でもコンポーネントでも [ModulePrescan] が断る（#1272）。上限は [limits]（`null` なら [ModuleLimits.DEFAULT]）を
         *   中の core モジュールに当てる。上限を外す道は作らない（検証の時間の上限と見張りの前提。ADR 0666）
         * - core モジュール: [metered] なら [loadMetered]、でなければ [load]（今までどおり）
         *
         * 重いので、コンパイル用のスレッド（`ProgramCache` の loader）から呼ぶ
         *
         * @throws WasmLoadException 読めない・検証に通らない・ホストにない import・上限を超えた・待機点に変換できない
         * @throws WasmTrapException コンポーネントの検証の途中でスレッドが割り込まれた（`INTERRUPTED`。読み込みの失敗として覚えない）
         */
        @Throws(WasmLoadException::class, WasmTrapException::class)
        fun loadExecutable(
            runtime: WasmRuntime,
            bytes: ByteArray,
            limits: ModuleLimits?,
            metered: Boolean,
            waitImports: Set<String>,
            host: ComponentHost,
        ): Program {
            if (isComponent(bytes)) {
                val componentLimits = ComponentLimits(moduleLimits = limits ?: ModuleLimits.DEFAULT)
                return component(ComponentProgram.load(runtime, bytes, host, metered, componentLimits, requireWaitPoints = true))
            }
            return if (metered) loadMetered(runtime, bytes, limits, waitImports) else load(runtime, bytes, limits)
        }

        /**
         * [bytes] を [loadExecutable] で読むときの、`ProgramCache` のキーに入れる止まりうる import。コンポーネントは、ドライバーが
         * 渡す [waitImports] や `asyncifyExecutables` に関係なく、常にコンポーネント全体で止まりうる import を決めて待機点への変換をかける
         * （#757。ADR 0757）ので、空にそろえる（ドライバーの集合や設定ごとに別のキーになって、同じコンポーネントを二重に読み込まないように）
         */
        fun cacheWaitImports(bytes: ByteArray, waitImports: Set<String>): Set<String> = if (isComponent(bytes)) emptySet() else waitImports

        /**
         * [bytes] を [runtime] に読み込ませ、読み込んだバイト列からハッシュを作る（読み込んだものと識別子がずれない）。
         * 変えるのは `kibi:*` の import の版の綴りだけ（[KibiImportNames]。#1328）。[moduleSource] と [sourceBytes] は元の [bytes] のもの。
         *
         * [limits] があれば、読み込む前に構造の上限を確かめ、時間の上限を守る（#40。[ModulePrescan]・[LoadDeadline]）。
         * 時間は [runtime] に渡す直前まで確かめ、渡した後は超えても結果を使う（#1214）
         */
        @Throws(WasmLoadException::class)
        fun load(runtime: WasmRuntime, bytes: ByteArray, limits: ModuleLimits? = null): Program {
            val copy = bytes.copyOf()
            val deadline = limits?.let { LoadDeadline(it.timeLimitNanos) }
            if (limits != null) ModulePrescan.check(copy, limits, deadline)
            val normalized = KibiImportNames.normalize(copy)
            deadline?.check("パース・検証・コンパイルの前")
            val module = runtime.load(normalized.bytes, deadline?.remainingNanos ?: Long.MAX_VALUE, limits?.maxCompileWork ?: Long.MAX_VALUE)
            val hash = ModuleHash.of(normalized.bytes)
            val originalHash = if (normalized.bytes === copy) hash.bytes() else ModuleSource.sha256(copy)
            val retained = module.retainedCodeBytes
            return Program(
                hash,
                module,
                ModuleSource(originalHash, false, emptyList(), 0, false),
                cacheWeight = copy.size + retained,
                retainedCodeBytes = retained,
                sourceBytes = copy,
                declaredImports = normalized.declared,
            )
        }

        /**
         * [bytes] に燃料の計測コードを挿入してから（`FuelInjector`、#38）[runtime] に読み込ませる。識別子は挿入した後のバイト列から作る。
         * すでに計測の名前を使っている WASM などは [WasmLoadException] で断る。重いので、メインスレッドでは呼ばない。
         *
         * [limits] があれば、挿入する前に構造の上限を確かめ、変換・挿入の全体で時間の上限を守る（#40）。
         * 時間は [runtime] に渡す直前まで確かめ、渡した後（パース・検証・コンパイル）は超えても結果を使う（#1214）
         *
         * 挿入の前に、`kibi:*` の import の版の綴りを基準の版に直す（[KibiImportNames]。#1328）。[waitImports] は基準の版で書いた名前。
         * [moduleSource] のハッシュ・[sourceBytes]・[cacheWeight] は、直す前の [bytes] のもの。
         *
         * [waitImports] が空でなければ、挿入の後に待機点への変換（`Asyncify`、#329）をかける。順番は
         * 「構造の上限の確認 → 燃料の計測コードの挿入 → 変換 → パースと検証」（理由は [Instrumentation]。#341）。変換できない作り（v128 のローカル、末尾呼び出しなど）は、
         * 変換せずに（`BLOCKING` のプロセスとして）読み込むことはせず、[WasmLoadException] で断る（#364・#367）。
         * そのときの原因（`cause`）は [AsyncifyUnsupported] で、どの命令・どの機能で断ったかは [unsuspendableReason] で取り出せる。
         * 断るのは止まりうる関数を変換できないときだけで、止まりうる関数がない（[waitImports] を使わない）モジュールは、
         * 関数の本体を書き換えずに待機点型として読み込む（#384）。
         * 変換は2段で試す（#339。[Instrumentation]）: 燃料切れも待ち点にする（段1。[fuelYield]）→ 断られたら入力待ちだけの待ち点（段2）→
         * それも断られたら上のとおり断る（理由は段2のもの）。段2に落ちたら、段1を断った理由を [fuelYieldRejection] に残す。
         * 予約した名前（`kibi.async_push` など）を使っている WASM も [WasmLoadException] で断る。
         * [bytes] は写さずに [sourceBytes] として持つので、呼んだ後に書き換えない（#1267）
         */
        @Throws(WasmLoadException::class)
        fun loadMetered(runtime: WasmRuntime, bytes: ByteArray, limits: ModuleLimits? = null, waitImports: Set<String> = emptySet()): Program {
            val deadline = limits?.let { LoadDeadline(it.timeLimitNanos) }
            if (limits != null) ModulePrescan.check(bytes, limits, deadline)
            val normalized = KibiImportNames.normalize(bytes)
            // 待機点への変換（Asyncify.transform）は、燃料の計測コードを挿入した後のバイト列を Endive の parse に最大 2 回（段1と、断られたときの段2）かけるので、
            // 変換にかける前にも数える（#1042）。変換しない（[waitImports] が空の）ときは、このバイト列がそのまま下の確かめに渡るので、ここでは数えない
            val afterFuel: (ByteArray) -> Unit = { metered ->
                if (limits != null) {
                    TypeResolveWork.check(metered, limits.maxTypeResolveWork, "燃料の計測コードの挿入の後")
                    ParseHeapWork.check(metered, limits.maxParseHeapBytes, "燃料の計測コードの挿入の後")
                    NameSectionWork.check(metered, limits.maxNameSectionWork, "燃料の計測コードの挿入の後")
                }
            }
            val applied = try {
                Instrumentation.applyDetailed(normalized.bytes, waitImports, checkpoint = { stage -> deadline?.check(stage) }, afterFuel = afterFuel)
            } catch (e: AsyncifyUnsupported) {
                throw WasmLoadException("待機点に変換できない: ${e.message ?: "理由不明"}", e)
            }
            val injected = applied.bytes
            // 待機点への変換はローカルの宣言の組と関数の型を足す（具体的な型への参照が増えうる）ので、ランタイムが parse する前のバイト列でも数える（#1042）。
            // 変換の中の parse が読むのは上の挿入の後のバイト列、ランタイムの parse が読むのはここのバイト列。
            // [waitImports] が空なら変換はかけない（燃料の挿入だけ）ので、断る理由の段の名前も変換に触れない
            val stage = if (waitImports.isEmpty()) "燃料の計測コードの挿入の後" else "燃料の計測コードの挿入と待機点への変換の後"
            if (limits != null) {
                TypeResolveWork.check(injected, limits.maxTypeResolveWork, stage)
                // 挿入と変換は命令を足すので、parse が使うヒープも数え直す（#1110）
                ParseHeapWork.check(injected, limits.maxParseHeapBytes, stage)
                // 今の挿入と変換は名前のセクションを捨てるので 0 だが、残すように変えても漏れないよう、同じ段で数える（#1128）
                NameSectionWork.check(injected, limits.maxNameSectionWork, stage)
            }
            deadline?.check("パース・検証・コンパイルの前")
            val module = runtime.load(injected, deadline?.remainingNanos ?: Long.MAX_VALUE, limits?.maxCompileWork ?: Long.MAX_VALUE)
            val hash = ModuleHash.of(injected)
            val source = ModuleSource(ModuleSource.sha256(bytes), true, waitImports, Instrumentation.VERSION, applied.fuelYield)
            val retained = module.retainedCodeBytes
            return Program(
                hash,
                module,
                source,
                applied.fuelYield,
                applied.fuelYieldRejection,
                cacheWeight = bytes.size + retained,
                retainedCodeBytes = retained,
                sourceBytes = bytes,
                declaredImports = normalized.declared,
            )
        }

        /**
         * [e] が、待機点に変換できない作りのために断ったもの（p1 の [loadMetered]、コンポーネントの [loadExecutable]（`requireWaitPoints`））なら、その理由。
         * p1 では、どの関数の、どの命令・どの機能か。コンポーネントでは、それに加えて、ゲストからゲストへの呼び出しの下の待ち・dtor の中の待ちなど、
         * コンポーネントのリンクに関わる理由も入る。違えば `null`
         */
        fun unsuspendableReason(e: WasmLoadException): String? = (e.cause as? AsyncifyUnsupported)?.let { it.message ?: "理由不明" }
    }
}

/** 子を入れるプロセスグループ（#1277。`kibi:process` の `spawn-group`） */
internal sealed interface SpawnGroup {
    /** 親と同じグループ（親がなければ、自分を先頭とする新しいグループ） */
    data object Inherit : SpawnGroup

    /** 子を先頭とする新しいグループ。前景は変えない */
    data object NewGroup : SpawnGroup

    /**
     * 子を先頭とする新しいグループを作り、親の fd [fd] の TTY の前景にする（子を表に入れるのと同じカーネルロックの中なので、子が動き出す前に移る）。
     * 開いていない fd は `BADF`、TTY でなければ `NOTTY`
     */
    data class NewForeground(val fd: Int) : SpawnGroup

    /** グループ [group]。刈り取られていないプロセスが 1 つも入っていなければ `SRCH` */
    data class Join(val group: Int) : SpawnGroup
}

/**
 * プロセスを作るときの指定（#45）。
 *
 * 引数・環境変数・作業ディレクトリ・fd は、プロセスを作るときに1回だけ決める（fork はない）。
 * 引数・環境変数の検査と上限は [ProcessArgs]。
 */
internal data class SpawnOptions(
    /** 燃料を計測しないモジュールを動かす。テスト専用（`Machine.exec` は読み込むときに計測コードを挿入する。#38） */
    val allowUnmetered: Boolean = false,
    /** 標準入出力（fd 0/1/2）の割り当て。既定は親から引き継ぐ（親がなければコンソール） */
    val stdio: StdioSpec = StdioSpec.INHERIT,
    /**
     * 引数（argv）。最初の要素はプログラムの名前（argv[0]）。`Machine.exec` で空なら、渡したパスの文字列1つにする。
     * `Machine.spawn` はそのまま使う（空のままでもよい）
     */
    val args: List<String> = emptyList(),
    /** 環境変数（名前 → 値。並びを保つ）。`null` なら親から引き継ぐ（親がなければ空） */
    val env: Map<String, String>? = null,
    /** 作業ディレクトリ。`null` なら親と同じ（親がなければ `/`）。相対パスは親の作業ディレクトリから辿る。ディレクトリでなければ失敗 */
    val cwd: String? = null,
    /**
     * fd 3 以降に割り当てるもの（fd → 割り当て）。標準入出力と同じ [StdioSource] で指定する。
     * [StdioSource.Inherit] は親の同じ番号（親がない・閉じていれば割り当てない）、[StdioSource.Console] はコンソールの出力、
     * [StdioSource.Directory] はディレクトリ（WASI の preopen。[ROOT_PREOPEN]）。
     * fd が 3 未満・上限以上なら `BADF`
     */
    val fds: Map<Int, StdioSource> = emptyMap(),
    /** 子を入れるプロセスグループ（#1277） */
    val group: SpawnGroup = SpawnGroup.Inherit,
) {
    companion object {
        /** fd 3 に根 `/` を preopen として置く（WASI p1 のプログラムがパスで辿る起点。#71）。起動の手順が init に渡す */
        val ROOT_PREOPEN: Map<Int, StdioSource> = mapOf(3 to StdioSource.Directory("/"))
    }
}

/** 実行ファイルの [Program] から、そのプロセスの [ProcessDriver] を作る（ABI 層。p1 か Component Model かを見分ける）。 */
internal fun interface ProcessDriverFactory {
    /**
     * 待機点への変換（#329）で止まりうるとみなす import（`"<module>.<name>"`）。空なら変換しない。
     * カーネルは ABI の名前を直接知らないまま、どの import で止まるかをここから受け取る（`Machine.exec` が `Program.loadMetered` に渡す）
     */
    val waitImports: Set<String> get() = emptySet()

    /** [program] を動かすドライバーを作る。動かせない形なら `FsException(NOEXEC)` を投げる */
    @Throws(FsException::class)
    fun create(program: Program): ProcessDriver
}
