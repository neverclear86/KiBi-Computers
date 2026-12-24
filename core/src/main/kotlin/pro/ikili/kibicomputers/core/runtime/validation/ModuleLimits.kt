package pro.ikili.kibicomputers.core.runtime.validation

/**
 * サーバーで読み込む WASM モジュールの構造の上限（#40）。値はどれも仮の値（確定は #251）。
 *
 * 小さなバイト列で大きな確保や長い処理をさせる（「数が 40 億のベクター」「40 億個のローカル変数」など）のを、
 * ランタイムに渡す前（[ModulePrescan]）に断る。数の上限は、V8 や wasmtime が使う上限より小さめにしてある
 * （1,000 台のコンピューターが同時に読み込んでも困らない大きさ）。
 *
 * Endive の parse そのものが使うヒープ（命令の数などに比例する）は、[maxParseHeapBytes] の見積もりで parse の前に抑える（#1110）。
 * 名前のセクションの名前を並びに入れる時間（番号が降順なら名前の数の 2 乗）は、[maxNameSectionWork] で抑える（#1128）。
 *
 * 線形メモリのページ数は、ここではなくインスタンスを作るときに #39 の上限で守る。テーブルの要素の分も、
 * インスタンスを作るときに RAM に数える（#361）。
 */
internal class ModuleLimits(
    /** モジュールのバイト数 */
    val maxBytes: Int = DEFAULT_MAX_BYTES,
    /** 型の数。rec グループの数と、rec グループの中の型を 1 つずつ数えた数の両方に当てる */
    val maxTypes: Int = 100_000,
    /** struct の型 1 つのフィールドの数（仮の値。確定は #251。V8・Endive の `WasmLimits` と同じ値。#1009） */
    val maxStructFields: Int = 10_000,
    /**
     * 全部の struct の型のフィールドの数の合計（仮の値。確定は #251。#1009）。型の検証・サブタイプの比較は型の大きさに比例するので、
     * 型の数とは別に抑える
     */
    val maxTotalStructFields: Int = 1_000_000,
    /** `array.new_fixed` 1 つの要素の数（即値。仮の値、確定は #251。V8・Endive の `WasmLimits` と同じ値。#1009） */
    val maxArrayNewFixed: Int = 10_000,
    /**
     * ランタイムの検証の手間のうち、型の大きさ・即値に比例する分の上限（仮の値。確定は #251。#1009）。関数の本体と全部の定数式の、
     * 具体的な struct の型を使う命令（`struct.new`・`struct.get`・`ref.null`・`ref.cast`、値の型が `(ref null? 具体的な型)` の型つき `select` と
     * `block`・`loop`・`if`・`try_table` など。スタックの型を作り直す `ref.as_non_null` などは
     * いちばん大きな struct の型）のフィールドの数と、`array.new_fixed` の要素の数の合計で数える（[ModulePrescan]）。
     *
     * Endive 1.2.0 の検証は、正しいモジュールで 1 単位あたり約 0.15 µs（読み込みで最大 4 回走るので、合わせて約 0.6 µs）、
     * オペランドが足りない正しくないモジュールでは 1 回目で断るが、1 単位あたり約 1.3 µs と約 800 バイトのヒープを使う。
     * 10^6 で、最悪でも約 1.3 秒（検証の時間の上限 [timeLimitNanos] の中）。手元では、10,000 フィールドの struct の `struct.new_default` を
     * 100 個（ちょうど 10^6）並べたモジュールの燃料ありの読み込みが、全体で約 0.4 秒だった。正しくないモジュールのヒープは、
     * Endive の検証が足りないオペランドのたびに例外を積むので 800 MB 近く使いえたが、構造の確認が Endive の検証を最初の失敗まで
     * なぞって先に断る（#1037）ので、今は積ませない。
     *
     * #1071 で測り直すと、温まった JVM の正しいモジュールで、`struct.new` 系の 1 単位が約 66 ns、`ValType.resolve` の分（`struct.get`・`ref.cast` など）が
     * 約 16 ns だった。実際の GC 言語のモジュール（Kotlin/Wasm の development・production・optimized の出力）は、どれもこの上限の 0.08 以下
     * （ADR 0048 の「実物での計測（#1071）」）。
     *
     * 抑えるのは検証の手間だけで、検証の後のコンパイルに残る同じ形の手間（`drop`・`local.tee` など、ここで数えない命令）は
     * [maxCompileWork] で抑える（#1079）
     */
    val maxGcValidationWork: Long = 1_000_000,
    /** 関数の型 1 つの引数の数（仮の値。確定は #251。V8・Endive の `WasmLimits` と同じ値。#1038） */
    val maxFunctionParams: Int = 1_000,
    /** 関数の型 1 つの戻り値の数（仮の値。確定は #251。V8・Endive の `WasmLimits` と同じ値。#1038） */
    val maxFunctionResults: Int = 1_000,
    /**
     * サブタイプの鎖の深さ（親をたどる段の数。仮の値、確定は #251。V8・Endive の `WasmLimits.MAX_SUBTYPE_DEPTH` と同じ値。#1038）。
     * Endive 1.2.0 の `ValType.heapTypeSubtype` は鎖を再帰でたどり、段ごとに型の構造の比べを呼ぶ
     */
    val maxSubtypeDepth: Int = 63,
    /**
     * 具体的な型との比べ 1 回の手間の上界（[TypeCosts]。仮の値、確定は #251。#1038）。Endive 1.2.0 の `canonicallyEquivalent` は、同じ大きさの
     * rec グループどうしを構造で比べ、グループの外への参照は結果を覚えずに比べ直すので、型のセクションだけで指数の手間にできる。
     * 検証のほか、実行時の `ref.test`・`ref.cast`・`call_indirect` の 1 回もこれで抑える。フィールドが上限（[maxStructFields]）の struct を
     * 1 つずつの rec グループに置いた正しい形（比べ 1 回が約 10^4）を通すよう、その 10 倍にした。
     * 1 回の手間 × 実行の回数は燃料（`TypeComparePlan`。比べる命令の重みに足す）で、× 命令の数はコンパイルの見積もり（[CompileWork]）で数える（#1114）。
     * どちらもこの値は読まない（燃料はバイト列だけで決まるよう、同じ値の定数 `FuelCosts.TYPE_COMPARE_MAX_STEPS` で止める）
     */
    val maxTypeComparisonWork: Long = 100_000,
    /**
     * 具体的な型との比べの、グループの外への参照をたどる再帰の深さ（仮の値、確定は #251。#1038）。Endive の比べは 1 段に 7 フレームほどの
     * 再帰（256 段で 2,000 フレーム弱・200 KB ほどのスタック）なので、スレッドのスタックで結果が変わらないよう、数えた深さで断る
     */
    val maxTypeComparisonDepth: Int = 256,
    /**
     * ランタイムの検証の手間のうち、関数の型の引数・戻り値の数とサブタイプの比べに比例する分の上限（仮の値。確定は #251。#1038）。
     * 呼び出し・ブロックの型・分岐・`return`・`throw`・`try_table` の catch・関数の入口など、値の並びを確かめる 1 回（[ModulePrescan] の「確かめ」）
     * ごとに、値の重み（値 1 つで 1、期待する型が具体的な型なら比べの重み [TypeCosts.compareUnits] を足す）の合計のうち
     * [signatureValidationSlack] を超えた分を足し上げる。
     *
     * 1 単位は値 1 つの確かめで、[maxGcValidationWork] と同じく、オペランドが足りない正しくないモジュールでも約 1.3 µs・約 800 バイトのヒープ
     * （Endive が足りないオペランドのたびに例外を積む）なので、10^6 で最悪 約 1.3 秒・800 MB 弱
     */
    val maxSignatureValidationWork: Long = 1_000_000,
    /**
     * [maxSignatureValidationWork] で数えない、確かめ 1 回あたりの重み（仮の値、確定は #251。#1038）。確かめ 1 回は命令の 1 バイト以上に当たるので、
     * これ以下の分はバイト数に比例する（`i32.add` の 1 バイトで 2 つと同じ桁）。WASI p1 の `path_open`（引数 9・戻り値 1）を含む、
     * ふつうのモジュールは全部これ以下に収まり、命令を読まずに済む
     */
    val signatureValidationSlack: Int = 16,
    /**
     * Endive のコンパイルの手間の上限（仮の値。確定は #251。#1079）。パースと検証の後、コンパイルに入る前に [CompileWork] で見積もる
     * （型の大きさ × 型を作り直す命令の数と、スタックの高さ × ブロック・分岐の数）。単位は、温まった JVM でだいたい 1 ナノ秒。
     *
     * コンパイルは途中で止められず、1 回の読み込みでふつう最大 4 回走る（大きすぎる関数のやり直し。それを超えるやり直しは、1 回の手間（命令の数と
     * この見積もりの合計）× 回数が `EndiveRuntime.MAX_RETRY_WORK` に収まるときだけ。`EndiveRuntime.compileWithFallback`、#446・#1109）ので、温まっていない JVM（2〜3 倍遅い）でも
     * 4 回が読み込みの時間の上限（[timeLimitNanos] の既定の 8 秒）の半分ほどに収まるようにした（1 回 0.4 秒ほど）。
     * lua.wasm（燃料の計測コードと待機点への変換の後）の見積もりは、これの 2 % ほど（6.1 × 10^6。ローカル変数の数の軸を足した後）
     */
    val maxCompileWork: Long = 400_000_000,
    /**
     * Endive の parse の中の型の解決（`ValType.resolve`）の手間の上限（仮の値。確定は #251。#1042）。具体的な型への参照（型のセクションの中、
     * import・table・global・要素セグメントの型、ローカルの宣言の組）1 つを、参照先の型の大きさで重みを付けて数える（[TypeResolveWork]。
     * 単位は [maxCompileWork] と同じ）。parse は途中で止められないので、Endive の parse の前（構造の確認と、燃料の計測コードの挿入・
     * 待機点への変換の後のバイト列）で数えて断る。
     *
     * 手元（温まった JVM）で Endive 1.2.0 の検証なしの parse を測ると、1 単位あたり約 0.9 ns（関数の型への参照は約 1 ns）。上限がないと、
     * 50 KB のモジュール（10,000 フィールドの struct を 10,000 回指す: 型のセクションの中・ローカルの宣言の組・global のどれでも 2 × 10^9 単位）で
     * parse 1 回が約 1.7 秒、型のセクションの中で全部のフィールドが指す約 3 MB の形（今の型の上限の中で 2 × 10^11 単位）では数分かかった。
     * 読み込み 1 回で parse は 4 回ほど走り、温まっていない JVM では 2〜3 倍遅いので、parse 1 回が 0.1 秒ほど（合わせて読み込みの時間の上限
     * [timeLimitNanos] の既定の 8 秒の 1〜2 割）に収まるようにした。lua.wasm（燃料の計測コードの挿入・待機点への変換の後も）と標準 OS のコマンドは 0、
     * 負荷試験の GC のコマンド（`gc-load.wat`）は 4
     */
    val maxTypeResolveWork: Long = 100_000_000,
    /**
     * Endive の parse 1 回が使うヒープの見積もりの上限（バイト。仮の値、確定は #251。#1110）。関数の本体の命令・`br_table` の行き先・catch・
     * ローカル変数・定数式の命令・要素の初期値・データと名前の大きさに重みを付けて数える（[ParseHeapWork]）。parse は途中で止められず、
     * 命令 1 つに 200 バイトほどのヒープを使う（1〜2 バイトの命令を並べた 16 MiB のモジュールでは、parse 1 回で 3〜4 GB）ので、
     * Endive の parse の前（構造の確認と、燃料の計測コードの挿入・待機点への変換の後のバイト列）で数えて断る。
     *
     * 256 MiB は、命令にしておよそ 100 万個（1 バイトの命令なら約 1 MB のコード）。parse 1 回のピークがこれに収まり、コンパイル用のスレッドの数だけ
     * 同時に走りうる（既定 1 本）。lua.wasm は燃料の計測コードの挿入と待機点への変換で命令が 14 万個から 46 万個に増え、その見積もりは
     * 約 1.2 × 10^8（これの 45 % ほど）なので、それより小さくはしなかった。時間は、手元（温まった JVM）で parse 1 回が命令 1 つあたり
     * 検証なしで 0.1〜0.4 µs、検証ありで 0.5〜1 µs で、上限ちょうどのモジュールの 5 回ほどの parse が合わせて 2〜3 秒。温まっていない JVM では
     * その 2〜3 倍になり、読み込みの時間の上限 [timeLimitNanos]（ランタイムに渡す前の parse の後に見る。#1214）で断られうる。時間はこの上限では抑えず、
     * 抑えるのはヒープ（ADR 0048 の「parse のヒープの上限（#1110）」）。
     *
     * この上限は燃料の計測コードの挿入と待機点への変換の後のバイト列にも当たり、そこでは命令がおよそ 3 倍になるので、実際の制約は
     * 「変換の前の命令がおよそ 35 万個（コードにして 1 MB 前後）まで」で、[maxBytes] の 16 MiB よりずっと厳しい（lua.wasm の 2 倍ほどで断られる）。
     * 断るときのメッセージには、原因の種類（コードの命令・ローカル変数・要素・データと名前）と、この目安を書く。確定の値は #251 で、
     * 時間の上限（温まっていない JVM では上限ちょうどのモジュールで 8 秒に近い）と合わせて決める
     */
    val maxParseHeapBytes: Long = DEFAULT_MAX_PARSE_HEAP_BYTES,
    /**
     * Endive の parse が名前のセクション（`name`）の名前を番号の順の並びに入れるときに写す参照の数の上限（仮の値。確定は #251。#1128）。
     * 番号が最大より小さい名前 1 つごとに、その並びに入れた数を足す（[NameSectionWork]）。番号が降順の名前を n 個並べると n^2 / 2 になり、
     * parse は途中で止められないので、Endive の parse の前（構造の確認と、燃料の計測コードの挿入・待機点への変換の後のバイト列）で数えて断る。
     *
     * 手元（温まった JVM）で Endive 1.2.0 の `NameCustomSection.parse` に降順の名前を入れると、写す参照 1 つあたり 0.08〜0.16 ns
     * （名前 1 万個〜20 万個。20 万個で 2 × 10^10 個・約 1.6 秒）。上限がないと、名前 100 万個（約 3 MB。parse のヒープの上限 [maxParseHeapBytes] は通る）で
     * parse 1 回が 40 秒ほどになり、読み込み 1 回で 5 回ほど走る。[maxTypeResolveWork] と同じく、遅い機械や温まっていない JVM でも parse 1 回が
     * 0.1 秒ほどに収まるようにした（降順の名前にしておよそ 2.4 万個）。lua.wasm・標準 OS のコマンドは 0（名前が番号の順に並んでいる）
     */
    val maxNameSectionWork: Long = 300_000_000,
    /** import の数 */
    val maxImports: Int = 10_000,
    /** 定義する関数の数 */
    val maxFunctions: Int = 100_000,
    /** 関数1つの本体のバイト数 */
    val maxFunctionBodyBytes: Int = 4 * 1024 * 1024,
    /** 関数1つで宣言するローカル変数の数（引数は含まない） */
    val maxLocalsPerFunction: Int = 50_000,
    /** 定義するテーブルの数 */
    val maxTables: Int = 16,
    /**
     * テーブル1つの要素数。読み込むときは最初の要素数を確かめ、カーネルはインスタンスを作るときに、
     * これを `table.grow` で増やせる上限にもする（#361。宣言した上限がこれより大きければ縮める）
     */
    val maxTableElements: Int = 100_000,
    /** 定義するメモリの数 */
    val maxMemories: Int = 1,
    /** 定義するグローバルの数 */
    val maxGlobals: Int = 10_000,
    /** export の数 */
    val maxExports: Int = 10_000,
    /** 要素のセグメントの数 */
    val maxElementSegments: Int = 10_000,
    /** データのセグメントの数 */
    val maxDataSegments: Int = 10_000,
    /** 例外のタグの数 */
    val maxTags: Int = 10_000,
    /**
     * 検証（構造の確認・燃料の計測コードの挿入・待機点への変換など）にかけてよい時間（ナノ秒）。ランタイムの読み込み（パース・検証・コンパイル）に
     * 入る直前まで確かめ、入った後は超えても断らない（#1214）。
     * 読み込むスレッドの CPU 時間で測る（測れない JVM では経過時間）。詳しくは [LoadDeadline]
     */
    val timeLimitNanos: Long = DEFAULT_TIME_LIMIT_NANOS,
) {
    init {
        require(maxBytes > 0) { "maxBytes は正: $maxBytes" }
        require(maxGcValidationWork >= 0) { "maxGcValidationWork は 0 以上: $maxGcValidationWork" }
        require(maxCompileWork >= 0) { "maxCompileWork は 0 以上: $maxCompileWork" }
        require(maxTypeResolveWork >= 0) { "maxTypeResolveWork は 0 以上: $maxTypeResolveWork" }
        require(maxParseHeapBytes >= 0) { "maxParseHeapBytes は 0 以上: $maxParseHeapBytes" }
        require(maxNameSectionWork >= 0) { "maxNameSectionWork は 0 以上: $maxNameSectionWork" }
        require(maxSubtypeDepth >= 0) { "maxSubtypeDepth は 0 以上: $maxSubtypeDepth" }
        require(maxTypeComparisonWork in 0..Int.MAX_VALUE) { "maxTypeComparisonWork は 0〜Int.MAX_VALUE: $maxTypeComparisonWork" }
        require(maxSignatureValidationWork >= 0) { "maxSignatureValidationWork は 0 以上: $maxSignatureValidationWork" }
        require(signatureValidationSlack >= 0) { "signatureValidationSlack は 0 以上: $signatureValidationSlack" }
        require(timeLimitNanos > 0) { "timeLimitNanos は正: $timeLimitNanos" }
    }

    companion object {
        /** モジュールのバイト数の既定の上限（16 MiB。実行ファイルの大きさの上限と同じ） */
        const val DEFAULT_MAX_BYTES: Int = 16 * 1024 * 1024

        /**
         * 検証の時間の既定の上限（8 秒。仮の値、確定は #251）。lua.wasm の読み込み（待機点への変換・燃料の計測コードの挿入・
         * パースと検証。#329）は、温まった JVM で約 0.6 秒、温まっていない JVM で 4 台を同時に読み込むと 1 台あたり約 3 秒かかる
         */
        const val DEFAULT_TIME_LIMIT_NANOS: Long = 8_000_000_000L

        /** [maxParseHeapBytes] の既定（256 MiB。仮の値、確定は #251。#1110） */
        const val DEFAULT_MAX_PARSE_HEAP_BYTES: Long = 256L * 1024 * 1024

        /** 既定の上限 */
        val DEFAULT: ModuleLimits = ModuleLimits()
    }
}
