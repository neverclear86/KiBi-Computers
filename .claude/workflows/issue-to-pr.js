export const meta = {
  name: 'issue-to-pr',
  description: 'Issue を worktree で実装して PR を作り、CI とレビューエージェントで確認・修正してマージする。人の確認が要るものは質問して止まる',
  whenToUse: 'KiBi Computers の Issue を自動で進めたいとき。args は Issue 番号・番号の配列・{ issues, window, merge }。省略するとエージェントが選ぶ。merge: false でマージしない。resume: [{ issue, pr }] で止まった PR を CI から続ける（issues と一緒に渡すと、新しい Issue も同じ実行で流す）。lightImplement: "opus"・advise: "all"・agentType: "default" で、軽い Issue の Sonnet 実装・助言の省略・段階のエージェントの種類（#1145・#1146）を戻せる。',
  phases: [
    { title: 'Select', detail: '対象の Issue と依存・area・プランの要否を調べる' },
    { title: 'Plan', detail: 'ABI・保存形式・公開 API に関わる Issue だけ、プランを書いてレビューする' },
    { title: 'Implement', detail: 'worktree で実装し、触ったものの手元の確認と /simplify を通してコミットする（Opus。軽い Issue の 1 回目は Sonnet）。別の段階（Sonnet）が build と両バージョンの GameTest を回し、通ったら push して PR を作る。落ちたら実装に戻す（最大 2 回）。ビルドに入らないファイルだけの差分なら、node --test だけ（#1144・#1145）' },
    { title: 'CI', detail: 'PR の CI を待つ（1 回の待ちは最大 60 分。接続の失敗が続いたら未完了として返す）。main と衝突していたら取り込む。落ちたら直す。3 回待ち直しても終わらなければ直さずに人に上げる。待ちの段階が結果を返さなければ 1 回だけ呼び直す' },
    { title: 'Review', detail: '正しさ・ルール違反のレビュー、公開 API の Java 相互運用レビュー、指摘の検証' },
    { title: 'Fix', detail: '確かな指摘を直して CI を待ち直す' },
    { title: 'Merge', detail: '1件ずつ main を取り込み、確認してからマージする。Stacked PRs は 1 つの単位にし、下の段から順に取り込んで全段の CI を待ち、gh stack merge でまとめてマージする（拒否されたら 1 回だけ聞く）。手元では Gradle を動かさず（#985）、取り込みで新しいコミットができたら push して、先頭のコミットの CI が通ってからマージする（取り込むものがなく CI が通っていれば、そのままマージする）。push の後の CI が不安定なテストで落ちたら、Issue に記録して 1 回だけ回し直す（スタックは全段を 1 回で確かめ、回し直しはスタック全体で 1 回。#974）（merge: false なら飛ばす）' },
    { title: 'Report', detail: 'PR に結果をまとめる。人の確認が要るものは、まず Opus が前提と推奨を確かめ、Opus が人が要るとしたときだけ Fable が確かめ直してから質問して needs-human を付ける（#1142）。マージ済みなら、Gradle が終わってから worktree を片付ける。報告と質問の投稿が結果を返さなければ 1 回だけ呼び直す。結果を返さなかった段階は、最後の結果の stalled に載る（止まったエージェントを /workflows でスキップすると、ここに載り、読むだけの段階なら呼び直される）' },
  ],
}

// 開発フロー（#242）。
// 選択 → (プラン) → 実装ループ → CI → レビュー → 修正 → マージ → 報告。最終確認の段階は置かない。
// 人の確認が要るものは、まず別のモデル（Opus。人が要るとしたときだけ Fable が確かめ直す。#1142）が前提と推奨を確かめ（escalate）、エージェントで直せるなら直して進む。
// それでも人の判断が要るものは Issue / PR にコメントで質問して needs-human ラベルを付け、返り値の questions にも入れる
// （起動したセッションがチャットでユーザーに聞く）。
// モデル: 判断の重い段階は Opus、定型の段階は Sonnet / Haiku。
const REPO = 'neverclear86/KiBi-Computers'
const MAX_CI_FIXES = 2
const MAX_REVIEW_ROUNDS = 2
// CI の段階で main との衝突を取り込む回数の上限（#855）
const MAX_CONFLICT_MERGES = 2
// マージの段階は手元で Gradle を動かさない（#985）。main を取り込んだ先頭のコミットは CI（build・両 GameTest・両 jar GameTest）が確かめる。
// なので、マージの段階の過負荷の回し直し（#855）・Gradle の起動の失敗のやり直し（#958）・Gradle を待たずに返した回のやり直し（#904）の分岐はない

// 待ち方（#962）。ワークフローの段階のエージェントは、ツールを呼ばない返事でターンを終えると、その場で返り値を求められて返ってしまう
// （PR #951 の fix:951#2 は、Monitor を張って「通知を待つ」とターンを終え、起動から約 30 秒で gradleStillRunning=true を返した。
// やり直しも同じ形で約 85 秒で返した）。返すとバックグラウンドのシェルが殺され、.exit は二度とできない（Gradle の java だけが孤児として走り切る）。
// 待ちを通せた回は、前景の Bash で有限のループを繰り返していた。前景の Bash の上限は 600 秒だが、ループは 270 秒以内に必ず抜ける形にする（#1143）。
// サブエージェントのプロンプトキャッシュの寿命は 5 分で、1 回の待ちがそれを超えると、戻ったときに会話全体（中央値で約 8 万トークン）を
// キャッシュに書き直す（10/31〜11/30 で約 $950、全体の約 13%）。5 分未満で区切れば、呼び直しは増えるが、1 回ごとは読み込みだけで済む（約 25 分の 1）。
// 余裕を見て 270 秒にする
const WAIT_LOOP_COUNT = 27
const WAIT_LOOP_SECONDS = 10
// 1 本の Gradle の起動から、終わりを待つ全体の上限（分）。build は 20〜25 分、-Pkibi.stackHeadroom の JVM は 45 分前後、
// GameTest はロックの待ち（既定の上限 90 分）を含めると 90 分を超えることがある。これを過ぎても java が生きていれば gradleStillRunning=true で返す
const GRADLE_WAIT_LIMIT_MINUTES = 150
// 1 回の待ちの長さ（秒）。CI を待つ `gh pr checks --watch` も、これで区切る（#1143）
const WAIT_SLICE_SECONDS = WAIT_LOOP_COUNT * WAIT_LOOP_SECONDS
// CI を待つ前景のコマンド（#1143）。`timeout` が切ると終了コード 124 で返るので、そのたびに状態を取り直して、同じ呼び出しを繰り返す
function ciWatch(pr) {
  return `timeout ${WAIT_SLICE_SECONDS} gh pr checks ${pr} --watch --interval 30`
}
const CI_WATCH_SLICE = `1 回の \`--watch\` は \`timeout ${WAIT_SLICE_SECONDS}\` で ${WAIT_SLICE_SECONDS} 秒に区切る（#1143。前景で 5 分を超えて待つと、戻ったときに会話全体のキャッシュを書き直すことになる）。\`timeout\` が切った終了コード 124 は失敗ではないので、状態を取り直して、終わるまで同じ呼び出しを繰り返す。`
// 待ち方の決まり（Gradle を動かす段階と、片付けの段階で共有する）
const WAIT_HOW = `**待っている間に、ツールを呼ばない返事（「通知を待つ」「Monitor が知らせる」など）でターンを終えない**（#962）。ワークフローの段階では、ターンを終えるとその場で返り値を求められて返ってしまい、バックグラウンドのシェルが殺されて \`.exit\` は二度とできない。Monitor の通知はターンを終えたあとには届かないので、待ちに Monitor を使わない。待つときは、前景の Bash（\`timeout: 600000\`）で、${WAIT_LOOP_SECONDS} 秒ごとに条件を確かめて ${WAIT_LOOP_COUNT * WAIT_LOOP_SECONDS} 秒以内に必ず抜けるループ（\`for i in $(seq 1 ${WAIT_LOOP_COUNT}); do <条件> && break; sleep ${WAIT_LOOP_SECONDS}; done\`）を実行し、条件が満たされるまで同じ呼び出しを何回でも繰り返す。先頭が \`sleep N\` のコマンドは止められるが、ループの中の \`sleep\` は動く。1 回ごとの出力は \`tail -n 1\` 程度に絞る。`
// .exit を待つ前景のループ（#962）
const EXIT_WAIT_LOOP = `e=<名前>.exit; for i in $(seq 1 ${WAIT_LOOP_COUNT}); do [ -e "$e" ] && break; sleep ${WAIT_LOOP_SECONDS}; done; [ -e "$e" ] && echo "exit=$(cat "$e")" || echo "running: $(tail -n 1 <名前>.log)"`
// Gradle を起動する直前の作業ツリーの木の hash を <名前>.tree に書くコマンド（#962）。本物の index は汚さず、追跡外のファイルも含む。
// 孤児のログの結果を採るとき、起動のあとにコードが変わっていないかをこれで確かめる
const TREE_RECORD = `t=$(mktemp -u); GIT_INDEX_FILE=$t git read-tree HEAD && GIT_INDEX_FILE=$t git add -A && GIT_INDEX_FILE=$t git write-tree > <名前>.tree; rm -f $t`

// 回し直しの前に置く待ち（#958・#966）。起動の失敗も依存の取得の失敗も、すぐ回すとまた落ちやすいので、
// 直前に落ちた回から 90 秒以上置く。待つのはエージェントが前景の Bash で行う（Monitor は使わない。#962。スクリプトのタイマーは使わない）
const RETRY_WAIT_SECONDS = 90
const RETRY_WAIT = `直前に落ちた回の \`.exit\` の最終更新（孤児のログで \`.exit\` がなければ \`.log\` の最終更新）から ${RETRY_WAIT_SECONDS} 秒以上置いてから、新しい連番で起動する。置く間は、前景の Bash で待つ（例: \`f=<落ちた回の名前>.exit; until [ $(( $(date +%s) - $(stat -c %Y "$f") )) -ge ${RETRY_WAIT_SECONDS} ]; do sleep 5; done\`。Monitor は使わず、ターンも終えない）。`

// 依存の取得の失敗の回し直しに --offline を付ける決まり（#985）。落ちるのは主に、Forge 1.20.1 の createMinecraftArtifacts の
// コンポーネントのメタデータのルールが、キャッシュの期限の切れた資源（mcp_config の zip、forge の userdev の jar）を取り直す HEAD で、
// --offline なら期限によらずキャッシュを使う。依存を変えた差分では、キャッシュにないものがあるので付けない
const DEPENDENCY_FILES = '`gradle/libs.versions.toml`、`**/build.gradle.kts`、`settings.gradle.kts`、`build-logic/**`、`gradle.properties`、`platform-*/gradle.properties`、`gradle/*.properties`、`gradle/wrapper/**`'
const OFFLINE_RETRY_RULE = `- **依存の取得の失敗の回し直しには \`--offline\` を付ける**（#985）。ただし、この段階の差分（実装の段階なら \`origin/main\` に対する PR の差分、直しの段階なら段階の始めのコミットからの自分の変更。main を取り込んだなら、main から入った分も含める）に ${DEPENDENCY_FILES} のどれかがあれば付けない（依存を変えたので、キャッシュにないものがある）。\`--offline\` の回し直しが \`No cached version available for offline mode\`・\`No cached version of\`・\`offline mode\` で落ちたら、それはコードの失敗でもネットワークの 2 回目でもないので、\`--offline\` を付けずに、上と同じく ${RETRY_WAIT_SECONDS} 秒以上置いてから、新しい連番でもう 1 回だけ回し直す（1 つのコマンドの走りは、最初の 1 本を入れて最大 3 本まで）。その回もネットワークで落ちたら、「依存の取得の失敗（ネットワーク）が 2 回続いた」として返す。`

// ビルドに入らないファイルだけの差分（#985）。Gradle を回さず、ワークフローの検査（node --test）だけを回す。
// docs/syscalls は SyscallDocTest（core/build.gradle.kts が :core:test の入力にしている）が実装・WIT と突き合わせ、
// docs/design は DesignDocTest（同じく入力）が設計書の数と名前をコードと突き合わせる（#1181）。
// */src/** の下の .md（core/src/test/resources/component-spec/README.md など）はリソースとしてビルドに入る。
// どれも対象にしない。os/man/** は .md ではないが同梱イメージに入るので、対象にしない（ビルドに入る）
const NON_BUILD_FILES = '`.claude/**`、`docs/**`（`docs/syscalls/**`・`docs/design/**` を除く）、どの `src/` の下でもない `*.md`（ルートの `README.md`・`AGENTS.md`・`CLAUDE.md`、`poc/*/results.md` など）'
// diffHow は段階ごとの差分の取り方（何と比べるか）
function nonBuildRule(diffHow) {
  return `ビルドに入らないファイルだけの差分（#985）:
- 差分の取り方: ${diffHow}
- 差分のファイルが ${NON_BUILD_FILES} と \`.github/**\` だけなら、\`./gradlew\` は起動しない（build も GameTest も回さない。CI の \`build\` が確かめる）。\`docs/syscalls/**\`・\`docs/design/**\` や \`src/\` の下の \`*.md\`、\`os/man/**\` はビルドに入るので、ほかのファイルと同じに扱う。
- そのときは、worktree の中で \`node --test .claude/workflow-tests/\` を前景で回す（1 秒かからない）。落ちたら直す。\`.github/**\` を含むときは、手元では確かめられないので、push の後の PR の CI の結果で確かめる（pull_request の run は PR 側の \`.github/workflows/build.yml\` で走る）。
- 返す値は \`gradleStillRunning=false\`・\`runningLogs=[]\`。summary には「Gradle は起動していない（差分が <ファイル> だけ）。node --test は N 件通った」の形で書く（Gradle について「実行中」「動いている」「終わっていない」のような言い回しは使わない）。
- ワークフローを変えた差分（\`.claude/workflows/\` か \`.claude/workflow-tests/\` のファイルを 1 つでも含む）は、ビルドに入るファイルと一緒でも、Gradle を回す前に worktree の中で \`node --test .claude/workflow-tests/\` を前景で回す（1 秒かからない。CI は回さない）。落ちたら直す。summary に、node --test を回したことと件数を書く`
}

// 直しの段階（レビューの直し fix・確認事項の反映 resolve・CI の直し ci-fix）の手元の確認（#985）。
// 通しの build と両 GameTest は push の後の CI（build・両 GameTest・両 jar GameTest の上位集合）に任せ、手元は触ったものだけを確かめる。
// 実装の段階の通しの確認は残す（変えない）
const FIX_BASE_DIFF = '段階の始めに worktree で `git rev-parse HEAD` を記録し、そのコミットから今の作業ツリーまでの自分の変更（`git diff --name-only <記録したコミット>` と `git status --porcelain`）で決める。PR 全体の差分では決めない'
// 接続層のコンパイル（両バージョン）。main だけでなく dev のソースセット（src/dev/。dev-driver を devCompileOnly で使い、
// associateWith で接続層の internal な型も使う）も入れる。core や dev-driver だけの直しでは GameTest も回らないので、
// compileDevKotlin を入れないと、src/dev/ の壊れが push の後の CI まで分からない
// レビューの直しと確認事項の反映の終わりに、push できなかったコミットが残っていないかを申告させる（#1007）。
// pushed=false には「直す必要がなかった」と「コミットしたが push できなかった」の 2 つの意味があるので、それを見分ける。
// ここは取り込みの続きの例外を持たない厳しい形のまま（`origin/<branch>..HEAD` が空でなければ申告。#1072 でも緩めない）。
// 申告されたコミットは、マージの段階の unpushedCheckStep（merge-tree の木で比べる確かめ）に届く前に、ここで止まる
function unpushedReportStep(branch) {
  return `最後に（push しなかったときも）、\`git fetch origin\` してから \`git rev-list origin/${branch}..HEAD\` を見る。空でなければ（コミットしたが push できなかったものが残っている）、unpushedCommits=true・pushed=false で、summary に残ったコミットの hash と push できなかった理由を書く（reset・stash で消さない）。空なら unpushedCommits=false。`
}
const PLATFORM_COMPILE_BOTH = '`:platform-neoforge-1.21.1:compileKotlin :platform-neoforge-1.21.1:compileDevKotlin :platform-forge-1.20.1:compileKotlin :platform-forge-1.20.1:compileDevKotlin`（main と、`src/dev/` の dev のソースセット）'
// 手元の確認の決まり（#985）。lead は「通しの確認をどこが行うか」、diffHow は差分の取り方、gameTest は接続層を触ったときにそのバージョンの GameTest を回すか
// （実装の段階は、次の通しの確認の段階が両バージョンを回すので回さない。#1144）
function localChecks(lead, diffHow, gameTest = true) {
  return `手元の確認（#985。${lead}）:
- 差分の取り方: ${diffHow}。
- 触ったファイルに合わせて、次のタスクを 1 本の \`./gradlew\` にまとめて回す（下の Gradle の決まりに従う）:
  - \`core/\` を触ったら \`:core:testClasses\`（\`:core:compileKotlin\` では足りない。processTestResources が \`core/src/test/wasm\` の C と同梱の OS イメージをビルドする）と、触ったクラスのテスト（\`:core:test --tests '<クラスの完全名か *クラス名>'\`）。\`core/src/main/\` を触ったら、接続層は core の内部の型を使うので、${PLATFORM_COMPILE_BOTH} も回す。
  - core にトップレベルの public な宣言を足した・変えたら \`:core:test --tests '*InternalMarkerTest'\`。WIT（\`*.wit\`）・\`WasiP1Kibi\`・\`docs/syscalls/**\` を触ったら \`:core:test --tests '*SyscallDocTest'\`。\`docs/design/**\`（設計書）や、設計書が数・名前を突き合わせる定数・列挙（\`MachineState\`・\`ColdBootCause\`・\`kibi:*\` の WIT・fd・イベントキュー・TTY の履歴の上限、標準 OS のコマンド）を触ったら \`:core:test --tests '*DesignDocTest'\`。
  - 公開 API（\`pro.ikili.kibicomputers.api\`、接続層の \`...api\`）か、そのダンプ（\`core/api/*.api\`・\`platform-*/api/*.api\`）を触ったら \`checkKotlinAbi\`（ダンプを直すなら \`updateKotlinAbi\` で作り直してコミットする。ダンプは手で直さない）。
  - \`dev-driver/\` を触ったら \`:dev-driver:compileKotlin\`（テストがあれば \`:dev-driver:test\` も）。\`dev-driver\` は各接続層の \`src/dev/\` から使われるので、公開の宣言を変えたら、${PLATFORM_COMPILE_BOTH} も回す。
  - \`platform-<ローダー>-<MC>/\` を触ったら、そのバージョンの \`:platform-<ローダー>-<MC>:compileKotlin :platform-<ローダー>-<MC>:compileDevKotlin\`${gameTest ? 'と、別の \`./gradlew\` で、そのバージョンの \`runGameTestServer\` だけを回す（触っていないバージョンの GameTest は回さない）。' : 'を回す（GameTest は、次の通しの確認の段階が両バージョンで回すので、ここでは回さない）。'}
  - \`os/\`・\`build-logic/\`・\`gradle/\`・\`*.gradle.kts\` を触ったら、影響の範囲が読みにくいので、通しの \`./gradlew build\` を回す。
  - **上のどの決まりにも当たらない、ビルドに入るファイル**（ルートの \`gradlew\`・\`gradlew.bat\`・\`.editorconfig\`・\`gradle.properties\`、\`poc/\`、そのほか上に挙げていない置き場所、など）を 1 つでも触ったら、手元で何も回さずに push してはいけない。影響の範囲が読めないので、通しの \`./gradlew build\` を回す（ビルドに入らないファイルだけの差分は、下の決まりに従う）。
  - \`--tests\` が 1 件にも当たらないと「No tests found for given includes」で落ちる。これはコードの失敗ではない（名前を直して回し直す）。
- summary には、手元で回したコマンド（\`./gradlew\` のタスクの一覧か「Gradle は起動していない」）を書く（報告とレビューで見えるように）。
${nonBuildRule(`${diffHow}。`)}`
}
const FIX_LOCAL_CHECKS = localChecks('通しの \`./gradlew build\` と両バージョンの \`runGameTestServer\` は、ここでは回さない。push の後の CI が確かめる', FIX_BASE_DIFF)

// Gradle を動かす段階に共通の決まり（#855）。ログは worktree の外（.worktrees/.logs/issue-<n>/）に残し、片付けで消えないようにする。
// GameTest の同時実行は Gradle の側（build-logic の kibicomputers.gametest-lock）で止めるので、ここでは待ち方だけを書く。
// Gradle の起動の失敗（#958）と依存の取得の失敗（#904）は、エージェントが段階の中で、直前に落ちた回から 90 秒置いて（#966）1 回だけ回し直す（マージの段階は Gradle を動かさないので、スクリプトの回し直しはない。#985）
function gradleRules(number, stage) {
  const logs = `.worktrees/.logs/issue-${number}`
  const startup = `**Gradle の起動の失敗**（#958。タスクが 1 つも動く前に、Gradle がロックの競合通知に使う UDP ソケットを bind できなかったもの）は、次をすべて満たすときだけに当てる: 終了コードが 0 以外、ログに \`FileLockContentionHandler\` と \`BindException: Address already in use\` の両方がある、見出しが \`Gradle could not start your build\` か \`Unable to start the daemon process\`（デーモンの起動の形。\`Could not parse daemon handshake response\` の下に同じ原因が出る）、ログに \`> Task :\` の行も \`BUILD FAILED in\` の行もない。タスクの中（テストや開発用の HTTP サーバーなど）の \`BindException\` は本物の失敗で、これに当たらない。`
  const startupRule = `- ${startup}これも同じ内容で 1 回だけ回し直す。すぐ回すとまた落ちやすい（6 秒後・14 秒後の回し直しが続けて落ちた実例がある）ので、${RETRY_WAIT}\`./gradlew --stop\` もプロセスの kill も OS の設定の変更もしない。2 回目も起動の失敗なら、それ以上は回さず、「Gradle の起動の失敗（BindException）が 2 回続いた」と理由に書いて、ビルドの失敗として返す。依存の取得の失敗とは別に数える（コマンドごとに、それぞれ 1 回まで）。`
  return `Gradle（\`./gradlew\`）の動かし方（#855。必ず守る）:
- \`./gradlew\` は Bash の \`run_in_background\` で起動する。出力はリポジトリのルートの \`${logs}/\`（worktree の外）に \`${stage}-<内容>-<連番>.log\` として書き、終わったら終了コードを同じ名前の \`.exit\` に書く。
- **ログの名前は、毎回まだ使っていないものにする（例の \`-1\` をそのまま使わない）。** 同じ Issue の中では段階の名前が重なる（CI の直しや衝突の取り込みは呼ばれるたびに同じ名前で、確かめのあとの再実装や resume でも同じ段階をもう一度通る）。前の回の \`.exit\` が残っている名前を使うと、「\`.exit\` ができるまで待つ」が動いている最中にすぐ満たされ、古い終了コードを読んでしまう。起動の前に前景で、\`.log\`・\`.exit\`・\`.tree\` のどれもない連番を選ぶ: \`d=<ルート>/${logs}; mkdir -p $d; n=1; while [ -e $d/${stage}-build-$n.log ] || [ -e $d/${stage}-build-$n.exit ] || [ -e $d/${stage}-build-$n.tree ]; do n=$((n+1)); done; echo $d/${stage}-build-$n\`。起動の直前に、worktree の中で前景で、作業ツリーの木の hash を \`<名前>.tree\` に書く（#962。孤児のログの結果を採るときに使う）: \`cd <worktree> && ${TREE_RECORD}\`。出た名前で起動する: \`cd <worktree> && (./gradlew build --console=plain > <名前>.log 2>&1; echo $? > <名前>.exit)\`。1 本のサブシェルに複数の \`./gradlew\` をつながない（返す羽目になったとき、後ろは起動しないまま残る）。
- **\`./gradlew\` は 10 分では終わらない。** \`build\` は 20〜25 分、\`-Pkibi.stackHeadroom\` の JVM は 45 分前後、GameTest はロックの待ちを含めると 90 分を超えることがある。\`--console=plain\` は \`> Task :core:test\` を出したあと 20 分ほど何も書かないことがあるが、止まってはいない。
- \`.exit\` ができるまで待つ。${WAIT_HOW}\`.exit\` を待つループの例: \`${EXIT_WAIT_LOOP}\`。**Gradle が終わって終了コードを読むまで、この段階を終えて返さない。** バックグラウンドで動かしたまま返さない。\`.exit\` は自分で書かない（シェルが書いたものだけを終了コードとして読む）。起動から ${GRADLE_WAIT_LIMIT_MINUTES} 分たっても \`.exit\` がなく、worktree のパスを含む java が生きているときだけ、待つのをやめて下の \`gradleStillRunning=true\` で返してよい。
- GameTest（\`runGameTestServer\`・\`runJarGameTestServer\`・\`runLoadTestServer\`）は、マシンの中で同時に 1 本だけ動く（Gradle がユーザーホームの \`kibicomputers/locks/gametest.lock\` を取る）。ほかが動いていれば「Waiting for the GameTest lock ... Held by: ...」を 30 秒ごとに出して待つので、止めずに待つ。待ちの時間は失敗ではない。
- GameTest が落ちたら、\`<worktree>/platform-*/run/logs/latest.log\` を \`${logs}/${stage}-<内容>-<連番>-<バージョン>-latest.log\` に写す（worktree を片付けても調べられるように）。
- \`./gradlew --stop\` は使わない（デーモンはほかの worktree と共有しているので、そちらのビルドまで止まる）。
- **依存の取得の失敗（コードと関係のない、ネットワークの層の失敗）は、同じ内容で 1 回だけ回し直す**（#904）。当たるのは、\`UnknownHostException\`、名前解決の失敗（Windows では「そのようなホストは不明です。 (maven.neoforged.net)」のように日本語で出る）、\`Connection refused\`・\`Connection reset\`、\`Read timed out\`・\`connect timed out\`、HTTP の 5xx、原因がこれらの \`Could not GET\`・\`Could not HEAD\`・\`Could not resolve\`。すぐ回すとまた落ちやすい（38〜43 秒後の回し直しが 4 例続けて落ち、88 秒後は通った。#966）ので、${RETRY_WAIT}この待ちは、下の \`--offline\` の回し直しにも、\`--offline\` を外したもう 1 回にも当てる（そのときは \`--offline\` の回の \`.exit\` から数える）。\`./gradlew --stop\` もプロセスの kill も OS・DNS の設定の変更もしない。回し直しの \`.exit\` を待つ。2 回目も同じように落ちたら、それ以上は回さず、「依存の取得の失敗（ネットワーク）が 2 回続いた」と理由に書いて、ビルドの失敗として返す。\`Could not find <座標>\`（404。版の誤り）、Zig・Lua・wasi-sdk などの SHA-256 の不一致、コンパイルやテストの失敗は、回し直さない（本物の失敗）。
${OFFLINE_RETRY_RULE}
${startupRule}
- **返す値の \`gradleStillRunning\` と \`runningLogs\`**（#904）: Gradle が終わって終了コードを読めたら、\`gradleStillRunning=false\`・\`runningLogs=[]\`。どうしても終わりを待てずに返すことになったら（決まりに反するので、本当に最後の手段）、失敗（needs_human・blocked・build_failed など）に見せかけず、\`gradleStillRunning=true\` にし、\`runningLogs\` に \`.exit\` のないログの名前を入れて返す。このスクリプトが、Gradle の終わりを待つ指示を付けてこの段階を 1 回だけやり直す。`
}

// Gradle を動かす段階のスキーマに足す項目（#904）。エージェントが Gradle の終わりを待たずに返した回を、スクリプトの側で見分ける
const GRADLE_PENDING_PROPS = {
  gradleStillRunning: { type: 'boolean', description: 'この段階で起動した Gradle のどれかが、終了コード（.exit）を読む前に返したなら true。すべて終わって終了コードを読めたら false' },
  runningLogs: { type: 'array', items: { type: 'string' }, description: 'gradleStillRunning のとき、.exit のないログの名前（.worktrees/.logs/issue-<n>/ の中のもの）。それ以外は空' },
}
function withGradlePending(schema) {
  return {
    ...schema,
    properties: { ...schema.properties, ...GRADLE_PENDING_PROPS },
    required: [...schema.required, 'gradleStillRunning', 'runningLogs'],
  }
}

// ---- ユーザーのメインのチェックアウトを守る（#1229） ----
// worktree で作業する段階（実装・直し・main の取り込み）が、誤ってユーザーのメインのチェックアウトのファイルを書き換えた実例がある
// （#1183 の文書 5 ファイル、#1199 の ADR 2 つ）。原因は、PowerShell から .NET の API（`[IO.File]::WriteAllText` など）に相対パスを渡したこと。
// .NET の相対パスは PowerShell の今の場所ではなく、プロセスの作業ディレクトリ（メインのチェックアウト）で解かれる。
// 防ぎ方は 2 つ。(1) プロンプトで、絶対パスを使わせる。(2) 段階の終わりに、メインのチェックアウトの追跡ファイルの差分が
// 段階の始めから増えていないかを、その段階のエージェントに確かめさせる（mainCheckoutDirty）。増えていたら、その段階の失敗として止め、
// 人に知らせる（勝手に戻さない。人の作業中の変更かもしれない）。スクリプトは、エージェントの返り値だけを見る（stepWithEntry）
const MAIN_CHECKOUT_RULES = `ユーザーのメインのチェックアウトを書き換えない（#1229）:
- 始めに、リポジトリのルート（\`.worktrees/\` の親。worktree の中ではない）で \`git status --porcelain --untracked-files=no\` を取って控える（人の作業中の変更や、ほかの流れが残した変更が入っていることがある。それは今回のものではない）。
- PowerShell から .NET の API（\`[IO.File]::WriteAllText\`・\`[IO.File]::ReadAllText\`・\`[IO.Directory]::CreateDirectory\`・\`[IO.Path]::GetFullPath\` など）に **相対パスを渡さない**。.NET の相対パスは、PowerShell の今の場所（\`Set-Location\`・\`cd\`）ではなく、プロセスの作業ディレクトリ（メインのチェックアウト）で解かれ、メインのチェックアウトのファイルを書き換える。いつも worktree の絶対パスを渡す（または \`Set-Content\`・\`Out-File\` のように PowerShell の場所で解くコマンドを使う）。Edit・Write・Read のツールも絶対パスで使う。
- 終わりに（push しなかったときも）、もう一度同じ \`git status --porcelain --untracked-files=no\` をルートで取り、始めの控えと比べる。始めになかった行（増えた・変わった追跡ファイル）があれば、その行の一覧を mainCheckoutDirty に書く。**戻さない**（\`git restore\`・\`git checkout\`・\`git stash\` で直さない。人の作業中の変更かもしれない。このスクリプトが人に知らせる）。始めから変わっていなければ、mainCheckoutDirty は null（省略でもよい）。`

// 段階のスキーマに足す項目（#1229）。省略可能（返さなければ、変わっていないものとして扱う）
function withMainCheckoutGuard(schema) {
  return {
    ...schema,
    properties: {
      ...schema.properties,
      mainCheckoutDirty: { type: ['string', 'null'], description: 'ユーザーのメインのチェックアウト（リポジトリのルート）で、段階の終わりの `git status --porcelain --untracked-files=no` に、始めになかった行（追跡ファイルの差分）があれば、その行の一覧。戻さない。変わっていなければ null（省略でもよい）' },
    },
  }
}

// 「変わっていない」を文字列で返したときの言い回し（null にしてほしいが、守られないことがある）
const MAIN_CHECKOUT_CLEAN = /^(?:null|none|なし|無し|変更なし|差分なし|変わっていない|clean|-|—)$/i
function dirtyMainCheckout(r) {
  const v = r?.mainCheckoutDirty
  if (typeof v !== 'string') return null
  const t = v.trim()
  // 1 行目の先頭の空白は porcelain の桁（` M`）なので残す。後ろの空白と改行だけを落とす
  return !t || MAIN_CHECKOUT_CLEAN.test(t) ? null : v.replace(/^\n+/, '').trimEnd()
}

// マージの段階（mergeOnce が呼ぶもの。CI の回し直しの後の呼び直し merge-rerun・stack-merge-rerun も同じスキーマ・プロンプトで、マージ・push まで進む）
const MERGE_STAGES = new Set(['merge', 'stack-merge', 'merge-rerun', 'stack-merge-rerun'])
// メインのチェックアウトに差分が見つかった段階（#1229）。投げて、その Issue の流れを止める（runIssue の呼び元が受け止めて、結果に載せる）
class MainCheckoutChanged extends Error {
  // pr: その段階の返り値が PR の番号を持っていたとき（実装の段階が決まりに反して PR まで作った回など）。まだ issuePr に登録される前に投げるので、ここで持つ
  constructor(label, changes, pr = null) {
    super(`段階 ${label} の終わりに、ユーザーのメインのチェックアウトの追跡ファイルに、段階の始めになかった差分が見つかった（#1229）`)
    this.stage = label.split(':')[0]
    this.changes = changes
    this.pr = Number.isInteger(pr) ? pr : null
  }
  get question() {
    // 続け方は段階で違う。resume は PR を前提にするので、実装の段階（PR がまだない、または番号が登録される前）は別の案内にする
    let next
    if (this.stage === 'implement') {
      next = this.pr != null
        ? `実装の段階が PR #${this.pr} まで作っていた（決まりに反する）。worktree とブランチに実装が残っているので、差分を確かめてから、PR #${this.pr} を resume で CI から続けられる`
        : 'PR はまだない。worktree とブランチに実装が残っているので、差分を確かめてから、この Issue をもう一度流す（PR を作る段階からやり直せるかは、worktree の状態を見て決める）'
    } else if (MERGE_STAGES.has(this.stage)) {
      next = 'マージの段階の返り値で見つかった。マージ・push が済んだかは PR の状態で確かめる（マージ済みなら何もしなくてよい。まだなら、差分を確かめてから resume で続けられる）'
    } else {
      next = 'worktree には直しが残っているので、確かめてから resume で続けられる'
    }
    return `${this.message}。段階の失敗として止めた。自動では戻していない（人の作業中の変更かもしれないため）。差分を確かめて、エージェントの書き込みなら戻してほしい（\`git -C <ルート> status\`・\`git restore\`）。原因の候補: PowerShell から .NET の API（\`[IO.File]::WriteAllText\` など）に相対パスを渡した（相対パスはメインのチェックアウトで解かれる）。ほかに、段階の途中で人が変えたファイルや、並列に動くほかの流れが書き換えたファイルも「始めになかった行」になる（検出の限界。下の差分がこの段階のエージェントの書き込みとは限らない）。${next}。\n差分（段階の終わりの \`git status --porcelain --untracked-files=no\` の、始めになかった行）:\n${this.changes}`
  }
}
// 見つかった差分の記録（バッチの最後の結果の mainCheckoutAlerts に載せる）。JS はシングルスレッドなので、並列の鎖から push してよい
const mainCheckoutAlerts = []
function guardMainCheckout(r, label) {
  const changes = dirtyMainCheckout(r)
  if (!changes) return
  const e = new MainCheckoutChanged(label, changes, r?.pr)
  mainCheckoutAlerts.push({ ...stallTarget(label), stage: e.stage, label, changes, ...(e.pr != null ? { openedPr: e.pr } : {}) })
  log(`段階 ${label}: メインのチェックアウトの追跡ファイルに差分が見つかった。この段階の失敗として止める（戻さない）: ${changes.split('\n')[0]}`)
  throw e
}

// gradleStillRunning=false と申告しながら、理由の文が「Gradle がまだ終わっていない」を示す回を拾う（#904。PR #889 の実例:
// 「最初の ./gradlew build は、maven.neoforged.net の名前解決の失敗…で落ちたので、同じ内容でやり直した（merge-build-2）。
// やり直しは返す時点で :core:test を実行中で、終了コードを読めていない。…build が落ちたわけではないが、スキーマに「未完了」がないため needs_human で返す」）。
// 本物の失敗まで拾わないよう、失敗の理由として読む文（取り込みの build_failed、push しなかった修正）にだけ当てる
// （マージの段階は #985 から Gradle を動かさないので、もう見ない。CI の「実行中」の記述を取り違えないように）。
// 依存の取得の失敗を 1 回回し直す決まりがあるので、未完了の回の理由の文には、ふつう 1 回目の失敗（落ちた、Could not HEAD など）も書かれる。
// そのため、失敗の証拠が文のどこかにあるだけでは外さず、手がかりの強さで 2 つに分ける:
// - 強い手がかり（GRADLE_UNFINISHED_STRONG）: 終了コードを読めていない、.exit がない、スキーマに「未完了」がない。Gradle が終わって失敗したなら
//   終了コードは読めているので、失敗の証拠があっても未完了と見る
// - 弱い手がかり（GRADLE_UNFINISHED_WEAK）: 「<タスク> が実行中」「終わる前」など。本物の失敗の説明にも出るので、同じ一文（。・改行で区切る）に
//   失敗の証拠（GRADLE_FAILURE_EVIDENCE）がなく、文の全体に GameTest のロックの待ちの上限の証拠（GRADLE_LOCK_LIMIT_EVIDENCE）もないときだけ拾う
const GRADLE_UNFINISHED_STRONG = /終了コードを(まだ)?(読めて|読んで|確かめられて|確かめて|確認できて|確認して)いない|\.exit\s*(が|は)?(まだ)?(ない|できていない|書かれていない)|スキーマに「?未完了/i
const GRADLE_UNFINISHED_WEAK = /(gradle|ビルド|build|GameTest|テスト|test|:[\w.-]+:\w+)[^。\n]{0,30}?(を|が|は)?(まだ)?(実行中|動いている|走っている|終わっていない|終わる前)|still running|not (yet )?finished/i

// Gradle が終わったあとの本物の失敗の証拠。同じ一文にこれがあれば、弱い手がかりは未完了とは見ない
// （例: 「GameTest が時間内に終わっていない（タイムアウト）」、「testFoo が終わる前にサーバーが落ちた」、
// 「Held by: ...runGameTestServer in .worktrees/issue-900 が実行中のまま」）
const GRADLE_FAILURE_EVIDENCE = /Held by|Waiting for the GameTest lock|ロック|上限|タイムアウト|time[ds]? ?out|落ち(た|て)|クラッシュ|crash|required tests failed|BUILD FAILED|FAILED\b|Could not (GET|HEAD|resolve|find)|UnknownHost/i
// GameTest のロックの待ちの上限に達した証拠。これが文のどこかにあれば、弱い手がかりは見ない（「上限に達した。runGameTestServer が実行中のままだった」のように、
// ほかの worktree のタスクが実行中だと別の一文で添えた回）。依存の取得の失敗（1 回目の失敗の記述）は当たらないよう、ロックに限る
const GRADLE_LOCK_LIMIT_EVIDENCE = /Held by|Waiting for the GameTest lock|ロックの待ち|ロックを待/i

// 孤児のログの結果を採った句（#962。gradleWaitNote の手順 3 が決めた言い回し「孤児のログ <名前> を採った（BUILD SUCCESSFUL）」）。
// その孤児は終わっているので、この句（と直後のかっこ）の中の「.exit がない」などは未完了の手がかりとは見ない。
// 外すのはこの句だけで、一文まるごとは外さない（同じ一文に別のログの未完了が書かれていれば、それは今までどおり見る）。
// 名前のない「孤児のログを採ったかは分からない」のような文は採った句ではないので外さない（「を採った」の直後が「か」のものは当てない）。
// 名前は、連番を選ぶコマンドが出す完全なパス（`/`・`\`・`:` を含む）や、バッククォートで囲んだものでも当てる。
// 名前と名前の間には区切り（、,，と）を必ず挟む。区切りを省ける形（`(?:[\w.-]+\s*)*`）は入れ子の量指定子になり、
// 「を採った」が続かない文で指数的にバックトラックする（#972 のレビュー）
const ORPHAN_LOG_NAME = String.raw`(?:\x60[^\x60\n]+\x60|[\w.\-/\\:~]+)`
const ORPHAN_ADOPTED = new RegExp(
  String.raw`孤児のログ(?:\s*${ORPHAN_LOG_NAME}(?:\s*(?:[、,，]|と)\s*${ORPHAN_LOG_NAME})*)?\s*を採った(?!か)(?:（[^）\n]*）|\([^)\n]*\))?`,
  'g',
)

// 理由の文が、Gradle がまだ終わっていないことを示すか（#904）
function textSaysGradleUnfinished(text) {
  if (!text) return false
  text = text.replace(ORPHAN_ADOPTED, '')
  if (!text.trim()) return false
  if (GRADLE_UNFINISHED_STRONG.test(text)) return true
  if (GRADLE_LOCK_LIMIT_EVIDENCE.test(text)) return false
  return text.split(/[。\n]/).some(s => GRADLE_UNFINISHED_WEAK.test(s) && !GRADLE_FAILURE_EVIDENCE.test(s))
}

// 返り値が「Gradle を待たずに返した」か。textEligible のときだけ text も見る。当たらなければ null
function gradlePending(r, text, textEligible) {
  if (!r) return null
  const logs = Array.isArray(r.runningLogs) ? r.runningLogs : []
  if (r.gradleStillRunning === true) return { by: 'flag', logs, text: text ?? '' }
  if (textEligible && textSaysGradleUnfinished(text)) return { by: 'text', logs, text }
  return null
}

// コマンドラインに worktree のパスを含む java のプロセスを探す PowerShell のコマンド（#855）。
// 番号が前方一致する別の worktree（issue-<n>0 など）のものを数えないよう、番号の後ろに数字が続かないものだけを数える
function worktreeJavaQuery(number, dirName = `issue-${number}`) {
  return `Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.CommandLine -match '[\\\\/]\\.worktrees[\\\\/]${dirName}(?![0-9])' }`
}

// Gradle を待たずに返した段階を、もう 1 回だけ呼ぶときに付ける指示（#904）。
// 返したときにバックグラウンドのシェルが止まり、前の回の .exit は二度とできないことがある（Gradle の java だけが孤児として最後まで走る）。
// なので前の回の .exit は待たせず、孤児の Gradle が終わるのを待つ。終わった孤児のログは、条件を満たせばその結果を採る（#962）。
// 待ちの上限は、build の残り（最大 25 分）と -Pkibi.stackHeadroom の JVM（45 分前後）を収める長さにする（30 分では足りなかった）
const ORPHAN_WAIT_MINUTES = 60
// 同じ worktree で前の回の Gradle（孤児）が終わるのを待つ手順（#904・#961）。gradleWaitNote の手順 2 で使う
// （マージの段階の CI の回し直し（merge-rerun）は Gradle を動かさないので、もう使わない。#985）
function orphanWaitSteps(number, worktree) {
  const logs = `.worktrees/.logs/issue-${number}`
  // resume の `.worktrees/stack-pr-<PR>`（#936）なら、その名前で探す
  const dirName = STACK_WORKTREE_RE.exec(worktree ?? '')?.[1]
  return `自分の \`./gradlew\` を起動する前に、前の回の Gradle が終わるのを最大 ${ORPHAN_WAIT_MINUTES} 分待つ。終わったとみなすのは、次のどちらも満たすとき（主に見るのは java のプロセス。\`--console=plain\` は 20 分ほど何も書かないことがあるので、ログの最終更新だけで決めない）:
   - コマンドラインに worktree のパス（${worktree ?? `.worktrees/issue-${number}`}）を含む java のプロセスがない（PowerShell の \`${worktreeJavaQuery(number, dirName)}\`）。
   - \`${logs}/\` の \`.exit\` のないログ（\`-latest.log\` で終わるものは除く）が、どれも最終更新から ${STALE_LOG_MINUTES} 分以上たっている（\`date +%s\` と \`stat -c %Y <ログ>\` で測る）。
   待ち方: ${WAIT_HOW}java の有無は、前景の PowerShell（\`timeout: 600000\`）のループで確かめてよい（例: \`$q = { ${worktreeJavaQuery(number, dirName)} }; $end = (Get-Date).AddSeconds(${WAIT_LOOP_COUNT * WAIT_LOOP_SECONDS}); while ((Get-Date) -lt $end -and (& $q)) { Start-Sleep ${WAIT_LOOP_SECONDS} }; if (& $q) { 'running' } else { 'gone' }\`）。
   プロセスは殺さない。\`./gradlew --stop\` も使わない。同じ worktree で Gradle を 2 本動かすと、\`.gradle\` のロックや \`build/\`・\`run/\` の出力、GameTest のロックを取り合う。${ORPHAN_WAIT_MINUTES} 分たっても終わらなければ、自分の Gradle は起動せず、\`gradleStillRunning=true\` で返す。`
}

function gradleWaitNote(number, worktree, pending) {
  return `**やり直し（#904）**: 前回のこの段階は、Gradle の終わり（\`.exit\`）を待たずに返した（動いていたログ: ${pending.logs.length ? pending.logs.join(', ') : '申告なし'}。前回の理由: ${pending.text || '-'}）。この段階を手順の最初からもう 1 回だけやり直す。次を守る:
1. 前の回のログの \`.exit\` は待たない。返したときにバックグラウンドのシェルが止まるので、\`.exit\` は二度とできないことがある。
2. ${orphanWaitSteps(number, worktree)}
3. 孤児のログ（前の回に起動して \`.exit\` を残さずに終わったもの）の扱い（#962）。前の回に起動したログの 1 本ずつについて決める:
   - **成功を採ってよい**のは、次の 3 つをすべて満たすとき: (a) 手順 2 で、worktree のパスを含む java のプロセスがない、(b) ログの末尾 20 行に \`^BUILD SUCCESSFUL in \` の行がある、(c) 同じ名前の \`<名前>.tree\` があり、その中身が今の作業ツリーの木の hash（worktree の中で \`${TREE_RECORD.replace(' > <名前>.tree', '')}\` が出す値）と一致する。このときは、そのコマンドを新しい連番で回し直さず、そのログの結果をこの段階の結果として採る。
   - 末尾に \`BUILD FAILED\` がある孤児（(a) と (c) を満たすもの）は、非 0 の \`.exit\` を読んだのと同じに扱う（本物の失敗なら直す。依存の取得の失敗や起動の失敗なら、それを 1 回目と数えて、決まりどおり新しい連番で 1 回だけ回し直す）。
   - 末尾に BUILD の行がない、\`<名前>.tree\` がない（この決まりより前のログ）、hash が違う（起動のあとにコードが変わった）、のどれかなら、結果は採らず、新しい連番（\`.log\`・\`.exit\`・\`.tree\` のどれもない名前）で、この段階の手順どおりに起動し直し、その \`.exit\` を読むまで返さない。
   - \`runningLogs\` にあって \`.log\` がないもの（1 本のシェルにつないだ後ろのコマンドなど）は、起動していないので、手順どおりに新しい連番で起動する。
   - 採ったときは、\`.exit\` は書かない（\`.exit\` はシェルが書いたものだけにする）。代わりに \`<名前>.orphan\` に、採った結果と理由（例: \`BUILD SUCCESSFUL; no java; tree matches\`）を書く。summary・理由の文には「孤児のログ <名前> を採った（BUILD SUCCESSFUL）」の形で書き、同じ一文に「\`.exit\` がない」「終了コードを読めていない」とは書かない。採った分は Gradle が終わっているので、\`gradleStillRunning=false\` でよい。
4. 前の回の作業の続き（コミット済みで push していない取り込みや修正）は、そのまま使う（reset・force push はしない）。\`git merge origin/main\` をもう一度実行して「Already up to date」になっても問題ない。
5. 今回も Gradle を待たずに返すことになったら、\`gradleStillRunning=true\` で返す（このスクリプトはもうやり直さない。この段階は「確かめられなかった」失敗として扱われ、先へ進まずに止まって人に上がる。PR（まだなければ Issue）に確認のコメントと \`needs-human\` が付く）。`
}

// Gradle を動かす段階を呼び、Gradle を待たずに返したら、待つ指示を付けて 1 回だけ呼び直す（#904）。
// 呼び直すかどうかはスクリプトが決める（エージェントに任せない）。回数の上限は呼び出し 1 か所ごとに 1 回。
// run(note) は note（null か、やり直しの指示）を受けてエージェントを呼ぶ。pendingOf(r) は gradlePending の結果を返す。
// 返り値の stillPending は、やり直しでも待たずに返したとき true。呼ぶ側はこの結果を成功として先へ進めず、失敗として止め、
// escalate を通して人に上げる（pendingReason を理由に使う。gradleWaitNote の手順 5 がエージェントにそう伝えている）。
// やり直しの段階が結果を返さなかった（失敗した）ときは result=null・retryFailed=true で、stillPending=false（2 回待たずに返したのではない）。
// 呼ぶ側は、段階が失敗したときと同じに扱う
async function withGradleWait(what, number, worktree, run, pendingOf) {
  const first = await run(null)
  const p1 = pendingOf(first)
  if (!p1) return { result: first, waited: false, stillPending: false }
  const how = p1.by === 'text' ? 'gradleStillRunning=false と申告したが、理由の文が未完了を示す（決まりに反した申告）' : 'gradleStillRunning=true'
  log(`${what}: Gradle の終わりを待たずに返した（${how}。ログ: ${p1.logs.join(', ') || '-'}）。Gradle を待つ指示を付けて 1 回だけやり直す`)
  const second = await run(gradleWaitNote(number, worktree, p1))
  if (!second) {
    log(`${what}: Gradle を待つやり直しの段階が結果を返さなかった（段階の失敗として扱う）`)
    return { result: null, waited: true, stillPending: false, retryFailed: true, first: p1 }
  }
  const p2 = pendingOf(second)
  if (p2) log(`${what}: やり直しでも Gradle の終わりを待たずに返した（ログ: ${p2.logs.join(', ') || '-'}）。もうやり直さない`)
  return { result: second, waited: true, stillPending: !!p2, first: p1 }
}

// やり直しでも Gradle を待たずに返した（stillPending）ときの、理由に付ける文（#904）
function pendingReason(what, r) {
  const logs = Array.isArray(r?.runningLogs) && r.runningLogs.length ? `（動いていたログ: ${r.runningLogs.join(', ')}）` : ''
  return `${what}が、Gradle の終わりを待たずに 2 回返した${logs}（やり直しは 1 回まで）。ビルドとテストは確かめられていない`
}

// worktree が本物か（git worktree list に載っているか）を確かめる手順（#855）。壊れた残りに対して git -C を実行すると、
// 親のディレクトリをさかのぼって、ユーザーのチェックアウト（main）に対して走る
function worktreeCheck(number) {
  const dir = `.worktrees/issue-${number}`
  return `\`${dir}\` があるときは、使う前に本物の worktree か確かめる: (a) \`git worktree list --porcelain\` の \`worktree\` 行に、そのディレクトリの絶対パスがある（大文字小文字と \`/\`・\`\\\` をそろえて比べる）、(b) \`git -C ${dir} rev-parse --show-toplevel\` がそのディレクトリ自身を指す。どちらかが違えば、片付けの途中で壊れた残りなので使わない。\`${dir}.stale\`（もうあれば \`.stale2\`、\`.stale3\`…）に名前を変え、\`git worktree prune\` してから、ないときと同じ手順で作り直す（ブランチがもうあれば \`-b\` を付けずにそのブランチで作る）。名前を変えられない（使用中）なら、そこで止めて理由を返す。`
}

const OPTS = Array.isArray(args) || typeof args === 'number' || args == null
  ? { issues: args == null ? [] : [].concat(args) }
  : args
const WINDOW = OPTS.window ?? 3
const MERGE = OPTS.merge !== false
// resume: [{ issue, pr }] で、途中で止まった PR を CI → レビュー → マージの続きから進める（選択・助言・実装は飛ばす）
const RESUME = Array.isArray(OPTS.resume) ? OPTS.resume : []
// 既定では、着手前の助言は Opus、コードのレビューは1本、指摘の検証は Opus 1本。
// レビューの 1 回目は、壊れると重い PR で差分が FABLE_MIN_DIFF_LINES 行以上なら Fable、それ以外は Opus。
// 2 回目はいつも Opus で、直しの差分と前回の指摘だけを見る（#1142）。
// 壊れると重い PR = area が HEAVY_AREAS に入る Issue か、実装がスレッド・並行処理に触れたと答えた PR。
// （#576〜#579 での比較の結論。2本立ての費用の大半は Fable 側で、検証は Sonnet だと範囲外として外す指摘が多かった。
// #1142: Fable はサブスクの別枠で上限に何度も達した。10/31〜11/30 の Fable（約 $1,938）の 82% がレビューで、その半分が 2 回目。
// 差分が 200 行未満の重い PR で Fable の must は 2 回合わせて 1 件、2 回目は 35 回のうち 13 回が空振りだった）
// fable: true は比較用。助言・プランのレビュー・コードのレビュー・指摘の検証を Opus と Fable の両方で行い（指摘は両方の和を使う）、
// 人に聞く前の確かめには Opus を影として並べる。両者の判断は結果の comparison に残す
const FABLE = OPTS.fable === true
const HEAVY_AREAS = ['kernel', 'persistence', 'runtime', 'storage']
// 重い PR の 1 回目のレビューを Fable にする、差分の行数（additions + deletions）の下限（#1142）
const FABLE_MIN_DIFF_LINES = 200

const M = {
  select: { model: 'sonnet', effort: 'medium' },
  plan: { model: 'opus', effort: 'medium' },
  planReview: { model: 'opus', effort: 'high' },
  implement: { model: 'opus', effort: 'medium' },
  // 軽い Issue（area が HEAVY_AREAS に入らない）の実装の 1 回目（#1145。比べながら試す。args の lightImplement: 'opus' で戻せる）
  implementLight: { model: 'sonnet', effort: 'high' },
  // 通しの確認と PR 作り（#1144）。コードは直さず、Gradle を回して待ち、push して PR を作るだけ
  implementCheck: { model: 'sonnet', effort: 'medium' },
  ciWait: { model: 'haiku', effort: 'low' },
  fixFirst: { model: 'sonnet', effort: 'high' },
  fixAgain: { model: 'opus', effort: 'medium' },
  review: { model: 'opus', effort: 'medium' },
  javaApi: { model: 'sonnet', effort: 'high' },
  verify: { model: 'opus', effort: 'medium' },
  merge: { model: 'sonnet', effort: 'medium' },
  report: { model: 'haiku', effort: 'low' },
  // 人に聞く前の確かめは、まず Opus。Opus が「人が要る」としたときだけ Fable が確かめ直す（#1142）
  crossCheck: { model: 'opus', effort: 'high' },
  crossCheckFable: { model: 'fable', effort: 'high' },
  advise: { model: 'opus', effort: 'high' },
  // 壊れると重い PR のレビューと、fable: true のときに並べるもの
  fable: { model: 'fable', effort: 'high' },
  crossCheckShadow: { model: 'opus', effort: 'high' },
}

// Opus と Fable の判断の記録（target は「Issue #n」「PR #n」）
const comparisons = []
function record(target, entry) {
  if (FABLE) comparisons.push({ target, ...entry })
}

// ---- 結果を返さなかった段階（#953） ----
// agent() が null（undefined）で決着した段階を記録し、バッチの最後の結果（stalled）と各 Issue の結果（stalledStages）に載せる。
// null になるのは、人が /workflows で止まったエージェントをスキップしたときと、API の終端エラーのとき。
// 決着しない（返らない）エージェントには、スクリプトは気づけない（agent() に時間の上限はなく、Date.now() も使えない）。
// なので、返らないことへの本命の対策は、段階の中の待ちの上限（CI 待ちとマージのプロンプトの ciWaitRules）で、
// 止まったエージェントを人がスキップすれば null で決着し、ここで記録され、読むだけの段階なら 1 回だけ呼び直される（手での回復の道）。
// 時間切れのタイマー（Promise.race）は使わない。時間切れでも裏のエージェントは止まらず、Gradle・push・マージの段階では呼び直した回とぶつかる。
// JS はシングルスレッドなので、並列の鎖から push してよい
const stalls = []
// PR の番号 → Issue の番号（ラベルに PR の番号しかない段階を、Issue に結び付ける）
const prIssue = new Map()
function stallTarget(label) {
  const rest = label.split(':')[1] ?? ''
  const m = rest.match(/^(?:(pr|issue))?#(\d+)/) ?? rest.match(/^()(\d+)/)
  if (!m) return { issue: null, pr: null }
  const n = Number(m[2])
  if (m[1] === 'pr' || (!m[1] && !rest.startsWith('#'))) return { issue: prIssue.get(n) ?? null, pr: n }
  return { issue: n, pr: null }
}
// agent() を呼び、null なら記録する（呼び直しはしない）。記録の retried・recovered は、呼び直す側（stepRetrying）が書き込む
async function step(prompt, opts) {
  return (await stepWithEntry(prompt, opts)).r
}
// 段階のエージェントの種類（#1146）。既定は `.claude/agents/workflow-worker.md`（道具を段階に要るものに絞り、毎回の前置きを小さくする）。
// 10/31〜11/30 では、段階の最初の 1 回の前置き（約 62k トークン。道具の定義と AGENTS.md）の書き込みが $1,226 で、その 8 割がキャッシュに当たらなかった。
// args の agentType で変える（'default' なら指定しない = ワークフローの既定のエージェント）。種類を指定した段階（Java 相互運用のレビュー）はそのまま。
// 種類を解決できず agent() が投げたら、その実行の残りは指定せずに呼ぶ（エージェントの定義を読み直す前のセッションなど）
let workerType = OPTS.agentType === 'default' ? null : (OPTS.agentType ?? 'workflow-worker')
async function callAgent(prompt, opts) {
  if (opts.agentType || !workerType) return agent(prompt, opts)
  try {
    return await agent(prompt, { ...opts, agentType: workerType })
  } catch (e) {
    log(`エージェントの種類 ${workerType} で ${opts.label} を呼べなかった（${e?.message ?? e}）。この実行の残りは既定のエージェントで呼ぶ（#1146）`)
    workerType = null
    return agent(prompt, opts)
  }
}
async function stepWithEntry(prompt, opts) {
  const r = await callAgent(prompt, opts)
  if (r != null) {
    guardMainCheckout(r, opts.label)
    return { r, entry: null }
  }
  const entry = { ...stallTarget(opts.label), stage: opts.label.split(':')[0], label: opts.label, retried: false, recovered: false }
  stalls.push(entry)
  log(`段階 ${opts.label} が結果を返さなかった`)
  return { r, entry }
}
// 読むだけの段階か、重ねても害の小さい段階（CI 待ち・報告・質問の投稿）だけに使う。null なら 1 回だけ呼び直す（上限は呼び出し 1 か所ごとに 1 回）。
// Gradle を動かす段階（実装・取り込み・直し・マージ）には使わない（PR の二重作成や、マージ・push の衝突が起きうる）。
// retryNote は呼び直しのプロンプトの先頭に付ける（1 回目が途中まで進んでいたときの重複を避ける指示など）
async function stepRetrying(prompt, opts, retryNote) {
  const { r, entry } = await stepWithEntry(prompt, opts)
  if (r != null) return { result: r, retried: false }
  entry.retried = true
  log(`段階 ${opts.label} を 1 回だけ呼び直す`)
  const again = await callAgent(`${STALL_RETRY_NOTE}${retryNote ? `\n${retryNote}` : ''}\n\n${prompt}`, { ...opts, label: `${opts.label}~stall` })
  entry.recovered = again != null
  if (again == null) log(`段階 ${opts.label} は呼び直しでも結果を返さなかった`)
  return { result: again, retried: true }
}
function stallText(x) {
  return `${x.label}（${x.retried ? (x.recovered ? '呼び直して回復した' : '呼び直しても返さなかった') : '呼び直していない'}）`
}
const STALL_RETRY_NOTE = '（呼び直し: 前の回のこの段階は結果を返さずに終わった（#953）。途中まで進んでいたかもしれないので、手順を始める前に今の状態を確かめ、済んでいるものは繰り返さない。）'

const VERDICT_RANK = { approve: 0, revise: 1, needs_human: 2 }
// 2つのプランのレビューを合わせる（重い方の判定、指摘は和）
function combinePlanReviews(opus, fable) {
  if (!opus || !fable) return opus ?? fable
  return {
    verdict: VERDICT_RANK[fable.verdict] > VERDICT_RANK[opus.verdict] ? fable.verdict : opus.verdict,
    must: [...opus.must, ...fable.must.map(m => `（Fable）${m}`)],
    undecided: [...opus.undecided, ...fable.undecided.map(u => `（Fable）${u}`)],
  }
}

// ---- 並行制御 ----

function semaphore(n) {
  let active = 0
  const queue = []
  return {
    async acquire() {
      if (active < n) { active++; return }
      await new Promise(resolve => queue.push(resolve))
    },
    release() {
      const next = queue.shift()
      if (next) next()
      else active--
    },
  }
}

function deferred() {
  let resolve
  const promise = new Promise(r => { resolve = r })
  return { promise, resolve }
}

const slots = semaphore(WINDOW)
const mergeLock = semaphore(1)
// 同じ area の Issue を同時に流す数（#986）。同じ area の PR どうしの衝突は、CI の段階の取り込みとマージの段階で受け止める
const AREA_WINDOW = 2
const areaLocks = new Map()
function areaLock(area) {
  if (!areaLocks.has(area)) areaLocks.set(area, semaphore(AREA_WINDOW))
  return areaLocks.get(area)
}
// area の名前の表記ゆれ（`area: runtime`・`Runtime`・前後の空白）で別のロックにならないよう、そろえてから使う（#986）
function normArea(a) {
  return String(a ?? '').trim().replace(/^area:\s*/i, '').trim().toLowerCase()
}
// ロックを取る area の一覧。そろえた名前で重複を除き、全部の流れで同じ順（ソート順）に取る（デッドロックを防ぐ）
function lockAreas(areas) {
  return [...new Set((areas ?? []).map(normArea).filter(a => a))].sort()
}

// ---- 後追いの根（原則 14。#1261） ----
// 同じ根の後追いは 3 件目から単独で直さず、設計から直す。根の固定の番号は ROOTS_FILE の表。
// エージェントは事実（本文の行・Issue の一覧・表の番号）を返すだけで、止めるかどうかはこのスクリプトが決める
const ROOT_LIMIT = 3
const ROOTS_FILE = 'docs/design/roots.md'
const ROOT_NUMBERS_COMMAND = `grep -oE '^\\| *[0-9]+ *\\|' | tr -dc '0-9\\n'`
// 本文の「根:」「根の設計:」の行を持つ Issue を出す（GitHub の検索は、日本語の行を正確には引けない）。root を渡すと、その根のものだけを出す。
// このリポジトリは公開なので、作者がオーナーか共同作業者の Issue の行だけを数える（外部の投稿で件数を増やしたり、根の後追いを止めたりできないように）。
// REST の一覧は PR も返すので除き、state と state_reason は大文字にそろえる
const rootScanCommand = root => `gh api --paginate 'repos/${REPO}/issues?state=all&per_page=100' --jq '.[] | select(.pull_request == null and (.author_association == "OWNER" or .author_association == "MEMBER" or .author_association == "COLLABORATOR")) | . as $i | (.body // "") | split("\\n")[] | match("^(根の設計|根)[:：][ \\t]*([0-9]+)") | {kind: .captures[0].string, root: (.captures[1].string|tonumber), number: $i.number, state: ($i.state|ascii_upcase), stateReason: (($i.state_reason // "")|ascii_upcase), createdAt: $i.created_at, closedAt: $i.closed_at}${root == null ? '' : ` | select(.root == ${Number(root)})`}'`
const FOLLOW_UP_DEF = '後追い（実装・レビュー・テスト・利用のあとで見つかった不具合や取りこぼしを直す Issue。Epic の計画のタスク、`docs/design/foundation-review.md` の改訂案の項目、本文に `根の設計:` の行がある Issue は、後追いではない）'
// 段階のエージェントが別の Issue を作るときの決まり
const FOLLOW_UP_ISSUE_RULE = `作る Issue が不具合の後追いなら、本文に行の頭から \`根: <番号>\` を書く（番号は \`${ROOTS_FILE}\` の表。合う根がなければ、表の末尾に次の番号で足して、この PR に含める）。`
const ROOT_NOT_SCANNED = '根の行の一覧にこの Issue が入っていない。作者が OWNER / MEMBER / COLLABORATOR でないか、行の頭に `根: <番号>` がないか、一覧を集める段階の失敗'

// 同じ根の後追いの何件目かと、根の設計の Issue が開いているか。facts は段階が集めた siblings・rootDesigns。
// scanned は一覧に自分が入っているか。入っていなければ集め損ねているので、件数を信じない
function rootCount(number, facts) {
  const designs = facts.rootDesigns ?? []
  // 根の設計が完了で閉じたら、その後に作った Issue から数え直す（閉じた時刻は ISO 8601 の文字列なので、文字列で比べられる）
  const since = designs.filter(d => d.state === 'CLOSED' && d.stateReason === 'COMPLETED').map(d => d.closedAt).sort().pop() ?? ''
  const siblings = facts.siblings ?? []
  const earlier = new Set(siblings.filter(s => s.number < number && s.createdAt > since).map(s => s.number))
  return { scanned: siblings.some(s => s.number === number), ordinal: earlier.size + 1, designOpen: designs.some(d => d.state === 'OPEN') }
}

// 選択の段階の結果の 1 件に、後追いの関門を当てる。止めるときは blockedReason を入れて返す。
// needsRootDesign は、安全の例外で先に直すときに、根の設計の Issue を同時に作る必要があること
function rootGate(issue, knownRoots) {
  if (issue.blockedReason || !issue.followUp) return issue
  const root = issue.root
  const stop = blockedReason => ({ ...issue, blockedReason })
  if (root == null) return stop(`後追いの Issue に根の番号がない。本文に \`根: <番号>\` の行を書く（番号は ${ROOTS_FILE}。原則 14）`)
  if (!knownRoots.includes(root)) return stop(`根 ${root} は ${ROOTS_FILE} にない番号（原則 14）。番号を直すか、表に根を足す`)
  const { scanned, ordinal, designOpen } = rootCount(issue.number, issue)
  if (!scanned) return stop(`根 ${root} の後追いの件数を数えられない: ${ROOT_NOT_SCANNED}`)
  if (ordinal < ROOT_LIMIT && !designOpen) return issue
  const why = designOpen ? `根 ${root} の根の設計の Issue が開いている` : `根 ${root} の後追いの ${ordinal} 件目`
  if (!issue.safety) return stop(`${why}ので、単独では直さない（原則 14）。根の設計の Issue（本文に \`根の設計: ${root}\`）にまとめて、設計から直す`)
  log(`#${issue.number}: ${why}が、安全に関わるので先に直す${designOpen ? '' : '（根の設計の Issue を同時に作る）'}`)
  return { ...issue, needsRootDesign: !designOpen }
}

// 不具合の直しの実装の指示に足す文
function followUpNote(info) {
  if (!info.followUp) return ''
  const design = info.needsRootDesign
    ? `\n安全に関わる例外として直す（根 ${info.root} は、単独の直しを止める件数に達している）。同時に、根の設計の Issue を作る（本文に行の頭から \`根の設計: ${info.root}\` を書き、適切な Epic のサブ Issue にする。AGENTS.md の「Issue の扱い」）。開いたものがもうあれば作らない。番号を PR の本文に書く。`
    : ''
  return `\n\nこの Issue は不具合の後追い（根 ${info.root}。${ROOTS_FILE}。原則 14）。直す前に、同じ根の別の形が残っていないかを確かめる。PR の本文には、次の 3 行を行の頭から書く（マージの前に、このスクリプトが番号を確かめる）:
根: ${info.root}
守る不変条件: <この直しが守る不変条件>
検査器に足した形: <検査器（テスト）に足した入力の形。足せなければ「なし（理由）」>${design}`
}

// 件数に達した後追いを直しているのに、開いた根の設計の Issue がないか。選択の段階で安全の例外にしたもの（needsRootDesign）と、
// ここで数えて 3 件目からのもの（resume は選択の関門を通らない）。閉じた設計は数えない（完了なら数え直しになり、取りやめなら設計がないのと同じ）
function rootDesignMissing(info, c) {
  if (info.root == null) return false
  const { ordinal, designOpen } = rootCount(info.number, c)
  return !designOpen && (info.needsRootDesign === true || ordinal >= ROOT_LIMIT)
}

// PR の本文の根の行の確かめの結果から、マージを止める理由を作る（問題がなければ null）
function rootLineProblem(info, c) {
  if (!c) return 'PR の本文の根の番号を確かめる段階が結果を返さなかった'
  const nums = (c.lines ?? []).map(l => /^根[:：]\s*(\d+)/.exec(String(l).trim())?.[1]).filter(Boolean).map(Number)
  if (!nums.length) return 'PR の本文に `根: <番号>` の行がない'
  const known = (c.knownRoots ?? []).map(Number)
  const unknown = nums.filter(n => !known.includes(n))
  if (unknown.length) return `PR の本文の根の番号 ${unknown.join(', ')} が ${ROOTS_FILE} にない`
  // Issue に根の行がないのは、この決まりより前の Issue の PR を resume したときだけ。件数に数えないので、表にある番号があれば足りる
  if (info.root == null) return null
  if (!nums.includes(info.root)) return `PR の本文の根の番号 ${nums.join(', ')} が、Issue の根 ${info.root} と違う`
  if (!rootCount(info.number, c).scanned) return `根 ${info.root} の後追いの件数を数えられない: ${ROOT_NOT_SCANNED}`
  if (rootDesignMissing(info, c)) return `根 ${info.root} の開いた根の設計の Issue（本文に \`根の設計: ${info.root}\`）がない`
  return null
}

// ---- スキーマ ----

// 根の行を持つ Issue の一覧（選択の段階と、マージの前の確かめで使う）
const ROOT_SIBLINGS_SCHEMA = {
  type: 'array',
  description: '同じ番号の `根:` の行を持つ Issue（一覧に入っていれば、自分と閉じたものも含む）。調べないときは []',
  items: { type: 'object', properties: { number: { type: 'integer' }, createdAt: { type: 'string' } }, required: ['number', 'createdAt'] },
}

const ROOT_DESIGNS_SCHEMA = {
  type: 'array',
  description: '同じ番号の `根の設計:` の行を持つ Issue。なければ []',
  items: {
    type: 'object',
    properties: { number: { type: 'integer' }, state: { type: 'string' }, stateReason: { type: ['string', 'null'] }, closedAt: { type: ['string', 'null'] } },
    required: ['number', 'state', 'stateReason', 'closedAt'],
  },
}

const ROOT_CHECK_SCHEMA = {
  type: 'object',
  properties: {
    lines: { type: 'array', items: { type: 'string' }, description: 'PR の本文の「根:」で始まる行（そのまま）。なければ []' },
    knownRoots: { type: 'array', items: { type: 'integer' }, description: `${ROOTS_FILE} の表の番号の列` },
    siblings: ROOT_SIBLINGS_SCHEMA,
    rootDesigns: ROOT_DESIGNS_SCHEMA,
  },
  required: ['lines', 'knownRoots', 'siblings', 'rootDesigns'],
}

const SELECT_SCHEMA = {
  type: 'object',
  properties: {
    issues: {
      type: 'array',
      items: {
        type: 'object',
        properties: {
          number: { type: 'integer' },
          title: { type: 'string' },
          areas: { type: 'array', items: { type: 'string' }, description: '`area: ` を除いた名前' },
          openDeps: { type: 'array', items: { type: 'integer' }, description: '「依存: #n」のうち閉じていないもの' },
          blockedReason: { type: ['string', 'null'], description: '着手できない理由（未決の decision、needs-human、human-task、担当者あり、進行中の PR など）。閉じていない依存先は含めない（openDeps で扱う）。着手できるなら null' },
          needsPlan: { type: 'boolean', description: 'システムコールの ABI、保存形式、公開 API に関わるなら true' },
          // 後追いの関門（#1261）の材料。止めるかどうかは rootGate が決める
          followUp: { type: 'boolean', description: '後追い（不具合を直す Issue）なら true' },
          root: { type: ['integer', 'null'], description: '本文の `根: <番号>` の行の番号。行がなければ null' },
          safety: { type: 'boolean', description: 'サーバーを落とす・隔離や型の安全を破る・保存を壊す不具合の直しなら true' },
          siblings: ROOT_SIBLINGS_SCHEMA,
          rootDesigns: ROOT_DESIGNS_SCHEMA,
        },
        required: ['number', 'title', 'areas', 'openDeps', 'blockedReason', 'needsPlan', 'followUp', 'root', 'safety', 'siblings', 'rootDesigns'],
      },
    },
    knownRoots: { type: 'array', items: { type: 'integer' }, description: `${ROOTS_FILE} の表の番号の列` },
  },
  required: ['issues', 'knownRoots'],
}

const PLAN_SCHEMA = {
  type: 'object',
  properties: {
    status: { type: 'string', enum: ['planned', 'blocked'] },
    plan: { type: 'string', description: 'Issue に投稿したプランの本文' },
    reason: { type: ['string', 'null'] },
  },
  required: ['status', 'plan', 'reason'],
}

const PLAN_REVIEW_SCHEMA = {
  type: 'object',
  properties: {
    verdict: { type: 'string', enum: ['approve', 'revise', 'needs_human'] },
    must: { type: 'array', items: { type: 'string' } },
    undecided: { type: 'array', items: { type: 'string' }, description: '既存の decision で決まっていない設計の選択' },
  },
  required: ['verdict', 'must', 'undecided'],
}

// 実装の段階（#1144 からはコードを書く側だけ）。implemented: コミットまで済んだ（push と PR は次の段階）。
// pr_opened は決まりに反して PR まで作った回で、そのときも通しの確認の段階を通す
const IMPLEMENT_SCHEMA = withMainCheckoutGuard(withGradlePending({
  type: 'object',
  properties: {
    status: { type: 'string', enum: ['implemented', 'pr_opened', 'blocked', 'already_done'] },
    pr: { type: ['integer', 'null'], description: 'PR はこの段階では作らないので、ふつう null' },
    // 省略可能（#1144）。次の段階（通しの確認と PR 作り）が使う
    prTitle: { type: ['string', 'null'], description: 'PR のタイトル' },
    prBodyFile: { type: ['string', 'null'], description: 'PR の本文を書いたファイルの絶対パス（.worktrees/.logs/issue-<番号>/ の中）' },
    simplify: { type: ['string', 'null'], description: '/simplify を呼べたか、何を変えたか（呼べなかったなら、代わりに自分で見直した結果）' },
    branch: { type: ['string', 'null'] },
    worktree: { type: ['string', 'null'], description: 'worktree の絶対パス' },
    publicApiChanged: { type: 'boolean' },
    touchesConcurrency: { type: 'boolean' },
    summary: { type: 'string' },
    openQuestions: { type: 'array', items: { type: 'string' }, description: 'PR を作ったが、人の確認が要るかもしれない点（PR 本文の「確認してほしいこと」と同じもの）。なければ空' },
    // 省略可能（#936）。上の段の PR（base が別の PR のブランチ）の、CI の段階の衝突の取り込み先に使う。省略は main
    baseRef: { type: ['string', 'null'], description: 'PR の base のブランチ（`gh pr view --json baseRefName`）。ふつうは main' },
  },
  required: ['status', 'pr', 'branch', 'worktree', 'publicApiChanged', 'touchesConcurrency', 'summary', 'openQuestions'],
}))

// 通しの確認と PR 作りの段階（#1144）。コードは直さない。落ちたら、落ちた内容を failure に書いて返し、スクリプトが実装に戻す
const IMPLEMENT_CHECK_SCHEMA = withGradlePending({
  type: 'object',
  properties: {
    status: { type: 'string', enum: ['pr_opened', 'check_failed'] },
    pr: { type: ['integer', 'null'], description: 'pr_opened のとき、PR の番号' },
    failure: { type: ['string', 'null'], description: 'check_failed のとき、落ちたタスク・テストの名前と、原因が分かるエラーの抜粋（3,000 文字まで）とログのパス。それ以外は null' },
    baseRef: { type: ['string', 'null'], description: 'PR の base のブランチ（ふつう main）' },
    summary: { type: 'string', description: '回したコマンドと結果' },
  },
  required: ['status', 'pr', 'failure', 'summary'],
})

// 必須は passed と mergeable だけ（#953）。CI 待ちは Haiku なので、長い自由記述の欄に別の欄を紛れ込ませて必須の欄が欠け、
// スキーマの検査で断られたまま止まった実例がある（#887 の PR #948）。ほかの欄は省略可能にし、normalizeCi で既定値を補う
const CI_SCHEMA = {
  type: 'object',
  properties: {
    passed: { type: 'boolean' },
    mergeable: { type: 'string', enum: ['MERGEABLE', 'CONFLICTING', 'UNKNOWN'], description: '`gh pr view --json mergeable` の値' },
    unfinished: { type: 'boolean', description: '待ちの上限に達した、または接続の失敗が続いて、CI が終わる前に待つのをやめたら true（passed=false にする）。省略は false' },
    failingChecks: { type: 'array', items: { type: 'string' }, description: '終わって落ちたチェックの名前。省略は []' },
    failureLog: { type: 'string', description: '失敗の原因が分かるログの短い抜粋（2,000 文字まで。プレーンな文字列で、XML・タグを貼らない）。通ったら省略' },
    noChecks: { type: 'boolean', description: '待っても PR にチェックが 1 つも出なかったら true。省略は false' },
    // 数でも文字列でも受ける（モデルは run の ID を文字列で返すことがある。断られる理由を増やさない）
    runId: { type: ['integer', 'string', 'null'], description: '落ちた run の ID（分かれば）' },
    attempt: { type: ['integer', 'string', 'null'], description: '落ちた run の試行の番号（分かれば）' },
    // 省略可能（#1010）。「## 自動レビューの結果」に、レビューと CI が見た先頭のコミットとして書く（報告のエージェントに投稿時の headRefOid を読ませない）
    headSha: { type: ['string', 'null'], description: 'チェックの結果を読む前と後に取った `gh pr view --json headRefOid` が同じなら、その 40 桁の値。違う・取れなければ省略か null' },
    // 省略可能（#1142）。レビューのモデルを決める（重い PR で FABLE_MIN_DIFF_LINES 行以上なら Fable）
    diffLines: { type: ['integer', 'string', 'null'], description: '`gh pr view --json additions,deletions` の additions と deletions の合計。取れなければ省略か null' },
  },
  required: ['passed', 'mergeable'],
}

// 40 桁の 16 進のコミットの hash（#1010）
const SHA40 = /^[0-9a-f]{40}$/
const sha40 = v => (typeof v === 'string' && SHA40.test(v.trim().toLowerCase()) ? v.trim().toLowerCase() : null)
// 差分の行数（#1142）。数でも数字の文字列でも受け、それ以外は null（分からない）
const diffLinesOf = v => {
  const n = typeof v === 'string' && /^\s*\d+\s*$/.test(v) ? Number(v) : v
  return Number.isInteger(n) && n >= 0 ? n : null
}

// CI 待ちの結果の欄の既定値を補う（#953）。noChecks の既定は false（true にすると、衝突していないのにチェックが出ない扱いに化ける）
function normalizeCi(raw) {
  const failureLog = typeof raw.failureLog === 'string' ? raw.failureLog : ''
  const head = raw.runId ? `run ${raw.runId}${raw.attempt ? `（試行 ${raw.attempt}）` : ''}\n` : ''
  return {
    ...raw,
    passed: raw.passed === true,
    mergeable: raw.mergeable ?? 'UNKNOWN',
    unfinished: raw.unfinished === true,
    failingChecks: Array.isArray(raw.failingChecks) ? raw.failingChecks : [],
    failureLog: head && !failureLog.includes(String(raw.runId)) ? `${head}${failureLog}` : failureLog,
    noChecks: raw.noChecks === true,
    headSha: sha40(raw.headSha),
    diffLines: diffLinesOf(raw.diffLines),
  }
}

// must には直し方を書かせない（説明と修正案を同時に求めると誤判定が増える）
const FINDINGS_SCHEMA = {
  type: 'object',
  properties: {
    findings: {
      type: 'array',
      items: {
        type: 'object',
        properties: {
          file: { type: 'string' },
          line: { type: ['integer', 'null'] },
          severity: { type: 'string', enum: ['must', 'should'] },
          problem: { type: 'string' },
        },
        required: ['file', 'line', 'severity', 'problem'],
      },
    },
  },
  required: ['findings'],
}

const VERDICT_SCHEMA = {
  type: 'object',
  properties: {
    confirmed: { type: 'array', items: { type: 'integer' }, description: '本当に直すべき指摘の番号' },
    notes: { type: 'string' },
  },
  required: ['confirmed', 'notes'],
}

const FIX_SCHEMA = withMainCheckoutGuard(withGradlePending({
  type: 'object',
  properties: {
    pushed: { type: 'boolean' },
    // CI の直し（ci-fix）だけが使う。PR と関係のない不安定なテストと判断し、push せずに落ちたジョブを回し直した
    // （マージの段階の同じ確かめは、FLAKY_SCHEMA の outcome で返す。#961）
    rerun: { type: 'boolean' },
    // レビューの直しと確認事項の反映が使う（#1007）。省略可能。段階の終わりに `git rev-list origin/<branch>..HEAD` が空でない
    // （コミットしたが push できなかった）。pushed=false の「直す必要がなかった」と見分ける
    unpushedCommits: { type: 'boolean', description: '段階の終わりに `git rev-list origin/<ブランチ>..HEAD` が空でない（コミットしたが push できなかったコミットが残っている）なら true' },
    summary: { type: 'string' },
  },
  required: ['pushed', 'summary'],
}))

// main の取り込み（CI の段階の衝突）の結果。取り込むものがなかった・字面で解けない・build が直せない、を分ける（#855）
const MERGE_MAIN_SCHEMA = withMainCheckoutGuard(withGradlePending({
  type: 'object',
  properties: {
    outcome: { type: 'string', enum: ['merged', 'up_to_date', 'conflict', 'build_failed'] },
    pushed: { type: 'boolean' },
    summary: { type: 'string' },
  },
  required: ['outcome', 'pushed', 'summary'],
}))

// マージの段階は手元で Gradle を動かさない（#985）ので、Gradle の終わり・過負荷・起動の失敗の項目はない
const MERGE_SCHEMA = withMainCheckoutGuard({
  type: 'object',
  properties: {
    status: { type: 'string', enum: ['merged', 'needs_human'] },
    reason: { type: ['string', 'null'] },
    failedStep: { type: ['string', 'null'], enum: ['conflict', 'test', 'ci', 'merge', 'labeled', null], description: '止まった手順（マージしたら null）。test は、取り込んだ結果のワークフローの検査（node --test）が落ちたとき。labeled は、PR（スタックならどれかの段）に needs-human が付いていた（人の回答待ち。実行の途中で人が付けたもの。#1008）とき' },
    // needs-human で止まった（failedStep=labeled）スタックのマージだけが使う。省略可能（#1008）
    labeledPr: { type: ['integer', 'null'], description: 'スタックのマージの段階で failedStep=labeled のときだけ: needs-human が付いていた段のうち、一番下の段の PR の番号。それ以外は null' },
    // スタックのマージ（#936）だけが使う。省略可能
    stackMergeOutcome: { type: ['string', 'null'], enum: ['merged', 'permission_denied', 'github_rejected', null], description: 'スタックのマージ（`gh stack merge`）の段階だけ: merged（全段が MERGED になった）、permission_denied（ツールの権限の判定で拒否された）、github_rejected（GitHub が断った、または全段が MERGED にならなかった）。手順 4 まで進まなかったら null' },
  },
  required: ['status', 'reason', 'failedStep'],
})

// スタックの判定（#936）。読むだけの段階が返す。スタックでなければ stackNumber=null・members=[]
const STACK_SCHEMA = {
  type: 'object',
  properties: {
    baseRef: { type: 'string', description: 'PR の base のブランチ' },
    stackNumber: { type: ['integer', 'null'], description: '`gh api repos/<repo>/pulls/<n> --jq .stack.number`。スタックに属していなければ null' },
    members: {
      type: 'array',
      description: 'スタックの全段（下から順）。スタックでなければ空',
      items: {
        type: 'object',
        properties: {
          pr: { type: 'integer' },
          branch: { type: 'string', description: 'head のブランチ' },
          baseRef: { type: 'string' },
          position: { type: 'integer', description: '下から数えた段（1 が一番下）' },
          state: { type: 'string', enum: ['OPEN', 'MERGED', 'CLOSED'] },
          draft: { type: 'boolean' },
          needsHuman: { type: 'boolean', description: 'PR に needs-human ラベルが付いている' },
          reviewed: { type: 'boolean', description: 'この自動の流れ（issue-to-pr）のレビューを通っているか（手順 4 の f）。スクリプトは review の材料でも判定し、両方が true のときだけ通す（#1010）' },
          headSha: { type: ['string', 'null'] },
          // 省略可能（#1010）。判定の材料。スクリプトが reviewedFromEvidence で reviewed を決め直す。欠けた・確かめられない欄は false 側に倒れる
          review: {
            type: ['object', 'null'],
            description: 'レビューの記録の材料（手順 4）。この PR より下の段だけ。それ以外は null',
            properties: {
              commentFound: { type: 'boolean', description: '対象の「## 自動レビューの結果」のコメントがあった' },
              commentUrl: { type: ['string', 'null'] },
              conclusionOk: { type: 'boolean', description: 'そのコメントに「結論: マージ可能」がある' },
              reviewedSha: { type: ['string', 'null'], description: 'そのコメントの「先頭のコミット」の 40 桁。ない・不明なら null' },
              headRefOid: { type: ['string', 'null'] },
              baseRefOid: { type: ['string', 'null'] },
              objectsPresent: { type: 'boolean', description: 'reviewedSha・headRefOid・baseRefOid のコミットが手元にある（`git cat-file -e`）' },
              reviewedIsAncestor: { type: 'boolean', description: '`git merge-base --is-ancestor <reviewedSha> <headRefOid>` が真' },
              laterCount: { type: ['integer', 'null'], description: '`git rev-list --count <headRefOid> ^<reviewedSha> ^<baseRefOid>`' },
              laterCommits: {
                type: 'array',
                description: '`git rev-list <headRefOid> ^<reviewedSha> ^<baseRefOid>` の全部のコミット（省かない）',
                items: {
                  type: 'object',
                  properties: {
                    sha: { type: 'string' },
                    parentCount: { type: 'integer' },
                    secondParent: { type: ['string', 'null'] },
                    secondParentInBase: { type: 'boolean', description: '`git merge-base --is-ancestor <c>^2 <baseRefOid>` が真' },
                    mergeTreeClean: { type: 'boolean', description: '`git merge-tree --write-tree <c>^1 <c>^2` の終了コードが 0（衝突なし）' },
                    mergeTreeMatches: { type: 'boolean', description: 'その出力の 1 行目の木が `git rev-parse <c>^{tree}` と同じ' },
                  },
                  required: ['sha', 'parentCount', 'secondParent', 'secondParentInBase', 'mergeTreeClean', 'mergeTreeMatches'],
                },
              },
            },
            required: ['commentFound', 'conclusionOk', 'reviewedSha', 'headRefOid', 'baseRefOid', 'objectsPresent', 'reviewedIsAncestor', 'laterCount', 'laterCommits'],
          },
        },
        required: ['pr', 'branch', 'baseRef', 'position', 'state', 'draft', 'needsHuman', 'reviewed', 'headSha'],
      },
    },
  },
  required: ['baseRef', 'stackNumber', 'members'],
}

// スタックの 1 段に、下の段（一番下なら main）を取り込んで push した結果（#936）。Gradle は動かさない
const STACK_SYNC_SCHEMA = {
  type: 'object',
  properties: {
    outcome: { type: 'string', enum: ['merged', 'up_to_date', 'conflict', 'failed'], description: 'merged: 取り込みのコミット（と、前の回の取り込みの続きのマージのコミット）を push した。up_to_date: 取り込むものも push するものもなかった。conflict: 字面で解けない衝突（取り込みは戻した）。failed: 作業ツリーが汚れている、push していないローカルのコミットの確かめで外れたもの（`NG` の行）がある、push が断られ続けた、など' },
    pushed: { type: 'boolean' },
    // #1007・#1072。省略可能。push していないローカルのコミットの確かめで外れたものがあって止めた
    unpushedCommits: { type: 'boolean', description: 'push していないローカルのコミットの確かめで `NG` の行が 1 つでも出たので、取り込みも push もせずに止めた（outcome=failed）なら true。外れ方は、ふつうのコミット、取り込み元でないものとのマージ、3 つ以上の親のマージ、親は取り込みの続きの形でも衝突の解消や余分な編集を含むマージ（conflict-or-error rc=1・tree-differs）、エラーのどれでも同じく true。ただし `NG - list-failed rc=<n>`（コミットの列挙そのものの失敗。外れたコミットではない）だけのときは false（outcome=failed にして summary に書く）' },
    headSha: { type: ['string', 'null'] },
    worktree: { type: ['string', 'null'], description: '作業した worktree の絶対パス' },
    summary: { type: 'string' },
  },
  required: ['outcome', 'pushed', 'headSha', 'worktree', 'summary'],
}

// マージの段階の push の後の CI が落ちたとき、不安定なテストかを確かめた結果（#961）。コードは変えない
const FLAKY_SCHEMA = withGradlePending({
  type: 'object',
  properties: {
    outcome: { type: 'string', enum: ['rerun', 'pending', 'not_flaky'], description: 'rerun: 不安定なテストと判断し、Issue に記録して落ちたジョブを回し直した。pending: 先頭のコミットの CI がまだ終わっていなかった（回し直していない）。not_flaky: PR の変更が原因か、原因が分からない、main と衝突している、回し直す run がない、など' },
    runId: { type: ['string', 'integer', 'null'], description: '回し直した（pending なら、待っている）run の ID（`gh run list` の databaseId。数値のままでも文字列でもよい）。なければ null' },
    headSha: { type: ['string', 'null'], description: '`gh pr view --json headRefOid` の先頭のコミット' },
    issue: { type: ['integer', 'null'], description: 'outcome=rerun のとき、不安定なテストを記録した Issue の番号' },
    summary: { type: 'string' },
  },
  required: ['outcome', 'runId', 'headSha', 'issue', 'summary'],
})

// スタックのマージの段階（#974）の確かめの結果。段ごとの先頭のコミット・run・状態を stages に返す（落ちた段を理由の文から読まない）
const FLAKY_STACK_SCHEMA = {
  ...FLAKY_SCHEMA,
  properties: {
    ...FLAKY_SCHEMA.properties,
    outcome: { type: 'string', enum: ['rerun', 'pending', 'not_flaky'], description: 'スタック全体の結果。rerun: CI が落ちた段がすべて不安定なテストと判断し、落ちた段ごとに Issue に記録して落ちたジョブを回し直した。pending: どれかの段の先頭のコミットの CI がまだ終わっていなかった（どの段も回し直していない）。not_flaky: 1 段でも PR の変更が原因か原因が分からない、どれかの段が衝突している、回し直す run がない、など（どの段も回し直していない）' },
    runId: { type: ['string', 'integer', 'null'], description: '回し直した（pending なら、待っている）run の ID のうち 1 つ（全部は stages に書く）。なければ null' },
    headSha: { type: ['string', 'null'], description: '一番上の段の `gh pr view --json headRefOid` の先頭のコミット' },
    issue: { type: ['integer', 'null'], description: 'outcome=rerun のとき、不安定なテストを記録した Issue の番号（複数なら 1 つ目。全部は stages に書く）' },
    stages: {
      type: 'array',
      description: '全段（下の段から順）の状態',
      items: {
        type: 'object',
        properties: {
          pr: { type: 'integer' },
          headSha: { type: ['string', 'null'], description: 'その段の `gh pr view <n> --json headRefOid`' },
          runId: { type: ['string', 'integer', 'null'], description: 'その段の先頭のコミットの、落ちた（回し直した・待っている）run の ID。通っている段は null でよい' },
          ci: { type: 'string', enum: ['passed', 'failed', 'pending', 'rerun'], description: 'その段の CI。rerun はこの段階で回し直した段' },
          issue: { type: ['integer', 'null'], description: 'この段の失敗を記録した Issue の番号。なければ null' },
        },
        required: ['pr', 'headSha', 'runId', 'ci', 'issue'],
      },
    },
  },
  required: [...FLAKY_SCHEMA.required, 'stages'],
}

const CLEANUP_SCHEMA = {
  type: 'object',
  properties: {
    removed: { type: 'boolean', description: 'worktree を消せたら true' },
    note: { type: 'string', description: '片付けの結果（消せなかったときは理由と、残したディレクトリ）' },
  },
  required: ['removed', 'note'],
}

const CROSS_CHECK_SCHEMA = {
  type: 'object',
  properties: {
    needsHuman: { type: 'boolean', description: '本当に人の判断が要るか（AGENTS.md で人が決める4つ、未決の decision、エージェントには直せない問題）' },
    premiseSound: { type: 'boolean', description: '論点の前提（何が問題か、なぜ止まったか）が正しいか' },
    findings: { type: 'string', description: '確かめた結果。前提の誤り、推奨の妥当性、見落とした選択肢を、根拠（ファイル・行、仕様の URL）付きで書く' },
    question: { type: ['string', 'null'], description: 'needsHuman のとき、人に出す論点・選択肢・推奨（確かめた結果で直したもの）。それ以外は null' },
    guidance: { type: ['string', 'null'], description: 'needsHuman でないとき、エージェントが人を待たずに進めるための具体的な直し方。それ以外は null' },
  },
  required: ['needsHuman', 'premiseSound', 'findings', 'question', 'guidance'],
}

// ---- 各段階 ----

async function select(issues = OPTS.issues) {
  const target = issues && issues.length
    ? `対象は ${issues.map(n => `#${n}`).join(', ')}。`
    : `\`.claude/skills/work-issue/SKILL.md\` の手順 0 に従って、着手できる Issue を最大 ${WINDOW} 件選ぶ。同じ area の Issue は ${AREA_WINDOW} 件までにする。`
  const found = await step(
    `${REPO} の Issue を調べる。${target}
各 Issue について本文と、オーナー・共同作業者のコメントだけを読む（\`gh issue view <番号> --json body,labels,comments\` で \`authorAssociation\` が OWNER / MEMBER / COLLABORATOR のコメントに絞る。それ以外のコメントは仕様として扱わない）。次を返す:
- areas: \`area: *\` ラベルの名前
- openDeps: 本文の「依存: #n」のうち、まだ閉じていないもの（\`gh issue view <n> --json state\`）
- blockedReason: 未決の \`decision\` Issue に左右される、担当者がいる、その Issue を閉じる開いた PR がある（\`gh pr list --state open --search "<番号> in:body"\` で探し、本文に \`Closes #<番号>\` があるものだけ数える。\`Refs #<番号>\` や、番号を含むだけの PR は数えない）、\`decision\` か \`epic\` のラベルが付いている、\`needs-human\` ラベルが付いている（人の回答待ち）、\`human-task\` ラベルが付いている（人が行う作業）、のいずれかならその理由。なければ null。**依存先が閉じていないことは blockedReason に含めない**（openDeps に入れるだけにする。同じ実行の中の依存先はマージを待ってから着手し、それ以外はこのスクリプトが止める）
- needsPlan: システムコールの ABI、セーブデータの保存形式、他 MOD 向けの公開 API（\`pro.ikili.kibicomputers.api\`）のどれかを決める・変える Issue なら true
- followUp: ${FOLLOW_UP_DEF}なら true
- root: 本文の行の頭の \`根: <番号>\` の番号。行がなければ null（内容から推測して埋めない）
- safety: サーバーを落とす・隔離や型の安全を破る・保存を壊す不具合を直す Issue なら true
- siblings・rootDesigns: followUp で root がある Issue があるときだけ、次のコマンドを 1 回流す。出力のうち root がその番号のものを、kind が「根」なら siblings に、「根の設計」なら rootDesigns に、値を変えずに入れる（出力に自分の行があれば自分も入れる。出力にないものは足さない）。それ以外の Issue は [] にする:
  \`${rootScanCommand()}\`
- knownRoots（Issue ごとではなく全体に 1 つ）: \`git fetch -q origin && git show origin/main:${ROOTS_FILE} | ${ROOT_NUMBERS_COMMAND}\` の出力の番号
コードやリポジトリは変更しない。`,
    { label: 'select', phase: 'Select', schema: SELECT_SCHEMA, ...M.select },
  )
  // 後追いの関門（#1261）。resume はもう始めた流れの続きでここを通らないので、当たらない
  const knownRoots = (found?.knownRoots ?? []).map(Number)
  return found && { ...found, issues: (found.issues ?? []).map(i => rootGate(i, knownRoots)) }
}

// 着手の前に設計の助言を書かせる。既定は Opus だけ。fable: true なら Fable の助言を使い、比べるために Opus にも同じことをさせる。
// 軽い Issue（area が HEAVY_AREAS に入らない）は助言を省く（#1145。10/31〜11/30 の助言 $138 の多くが軽い Issue で、実装の質の差は見えなかった）。
// args の advise: 'all' で、軽い Issue にも助言を書かせる
async function advise(info) {
  if (!FABLE && OPTS.advise !== 'all' && isLight(info)) {
    log(`Issue #${info.number}: 軽い Issue なので、着手前の助言を省く（#1145）`)
    return null
  }
  const prompt = `${REPO} の Issue #${info.number}「${info.title}」に着手する前に、設計の助言を書く。コードとリポジトリは変更せず、Issue・PR にも書き込まない。
Issue の本文、オーナー・共同作業者のコメント（\`authorAssociation\` が OWNER / MEMBER / COLLABORATOR）、依存先の Issue・PR、関連する設計書（\`docs/design/\`）の節・ADR（\`docs/adr/\`）・\`decision\` Issue・既存のコードを実際に読んで、次を箇条書きで書く（根拠のファイル・行や Issue 番号を付ける）:
1. 守らなければならない前提（オーナーの回答、設計書の決まり、ADR の決定、既存の不変条件）
2. 間違えやすい点・壊しやすいところ（スレッド、境界条件、保存形式の互換、1000 台規模の負荷など）
3. 勧める進め方と、避けるべき進め方
4. 人の判断が要りそうな論点（AGENTS.md の4つ・未決の decision）。なければ「なし」
すべて日本語で、実装者がそのまま使える具体さで書く。`
  if (!FABLE) return (await step(prompt, { label: `advise:#${info.number}`, phase: 'Plan', ...M.advise })) || null
  const [fable, opus] = await parallel([
    () => step(prompt, { label: `advise-fable:#${info.number}`, phase: 'Plan', ...M.fable }),
    () => step(prompt, { label: `advise-opus:#${info.number}`, phase: 'Plan', ...M.crossCheckShadow }),
  ])
  record(`Issue #${info.number}`, { stage: 'advice', opus: opus ?? null, fable: fable ?? null })
  return fable || null
}

async function plan(info, advice) {
  let prev = null
  // 人に聞く前の確かめ（crossCheck）が「エージェントで直せる」と返したときの直し方。
  // 使うたびにプランのラウンドを1つ足す。MAX_GUIDED 回まで
  let guidance = null
  let guidedCount = 0
  const MAX_PLAN_ROUNDS = 2
  const MAX_GUIDED = 2
  for (let round = 1; round <= MAX_PLAN_ROUNDS + guidedCount; round++) {
    const fixes = [
      ...(advice && round === 1 ? [`着手前の設計の助言（別のモデル。鵜呑みにせず、コードと突き合わせて使う）:\n${advice}`] : []),
      ...(prev ? [`前回のレビューで直すよう求められた点:\n${prev.must.map(m => `- ${m}`).join('\n')}`] : []),
      ...(guidance ? [`人に聞く前の確かめで示された直し方（これに従う）:\n${guidance}`] : []),
    ]
    guidance = null
    const p = await step(
      `${REPO} の Issue #${info.number}「${info.title}」の実装プランを書き、Issue にコメントとして投稿する。コードは変更しない。
プランには、変更するファイル、公開する型とシグネチャ（Java から見た形を含む）、データ形式、テスト方針、そして「このプランで決めること」を明記する。
ABI・保存形式・公開 API について、\`decision\` Issue で決まっていない選択が必要なら、勝手に決めずに status=blocked とし、reason に論点・選択肢・推奨を書く（Issue には質問をコメントしない。このスクリプトが確かめてから聞く）。それ以外の細かい設計はプランの中で決めてよい。${fixes.length ? `\n${fixes.join('\n')}` : ''}`,
      { label: `plan:#${info.number}#${round}`, phase: 'Plan', schema: PLAN_SCHEMA, ...M.plan },
    )
    if (!p) return { ok: false, reason: 'プランを作れなかった' }
    if (p.status !== 'planned') {
      const e = await escalate('issue', info.number, p.reason ?? 'プランを作れなかった', 'プランを書く段階で、決まっていない選択に当たって止まった', guidedCount < MAX_GUIDED)
      if (e.guidance) { guidance = e.guidance; guidedCount++; continue }
      return { ok: false, reason: e.question }
    }
    const reviewPrompt = `${REPO} の Issue #${info.number} のプランをレビューする。AGENTS.md のルール、関連する \`decision\` Issue の結論、既存のコードと突き合わせる。コードは変更しない。
- must: このままでは実装してはいけない問題
- undecided: システムコールの ABI・保存形式・公開 API について、\`decision\` Issue で決まっていない選択をプランが決めているもの（それ以外の細かい設計の選択は含めない）
undecided があれば verdict=needs_human。must だけなら revise。どちらもなければ approve。
プラン:
${p.plan}`
    const [ro, rf] = await parallel([
      () => step(reviewPrompt, { label: `plan-review:#${info.number}#${round}`, phase: 'Plan', schema: PLAN_REVIEW_SCHEMA, ...M.planReview }),
      ...(FABLE ? [() => step(reviewPrompt, { label: `plan-review-fable:#${info.number}#${round}`, phase: 'Plan', schema: PLAN_REVIEW_SCHEMA, ...M.fable })] : []),
    ])
    record(`Issue #${info.number}`, { stage: 'plan-review', round, opus: ro, fable: rf ?? null })
    const r = combinePlanReviews(ro, FABLE ? rf : null)
    if (!r) return { ok: false, reason: 'プランのレビューに失敗した' }
    if (r.verdict === 'approve') return { ok: true, plan: p.plan }
    if (r.verdict === 'needs_human') {
      const question = `次の設計の選択は decision で決まっていないため、判断してほしい:\n${r.undecided.map(u => `- ${u}`).join('\n')}`
      const e = await escalate('issue', info.number, question, `プランのレビューが、決まっていない選択を見つけた。プラン:\n${p.plan}`, guidedCount < MAX_GUIDED)
      if (e.guidance) { guidance = e.guidance; guidedCount++; prev = r.must.length ? r : null; continue }
      return { ok: false, reason: e.question }
    }
    prev = r
    if (round >= MAX_PLAN_ROUNDS + guidedCount) {
      const question = `プランが${round}ラウンドで承認されなかった。残った問題:\n${r.must.map(m => `- ${m}`).join('\n')}`
      const e = await escalate('issue', info.number, question, `プランのレビューの must が直らなかった。最後のプラン:\n${p.plan}`, true)
      if (e.guidance && guidedCount < MAX_GUIDED) { guidance = e.guidance; guidedCount++; continue }
      // 直す回数を使い切っても、人の判断が要らない must なら、実装で直すこととしてプランに付けて進む
      if (e.guidance) {
        return {
          ok: true,
          plan: `${p.plan}\n\n## プランのレビューで残った点（実装で直す）\n${r.must.map(m => `- ${m}`).join('\n')}\n\n直し方:\n${e.guidance}`,
        }
      }
      return { ok: false, reason: e.question }
    }
  }
  return { ok: false, reason: 'プランが承認されなかった' }
}

// 人に聞く前に、別のモデル（Opus。人が要るとしたときだけ Fable。#1142）が論点を確かめる。前提が間違っていないか、推奨が妥当か、
// そもそも人の判断が要るものか。エージェントで直せるなら直し方（guidance）を返し、人には聞かない。
// 人に聞くときは、確かめた結果で直した論点を投稿する
async function escalate(kind, number, question, context, canResolve) {
  const label = `${kind === 'pr' ? 'PR' : 'Issue'} #${number}`
  const checkPrompt = `${REPO} の ${label} で、自動の開発フローが人に質問して止まろうとしている。質問を出す前に、別の目で確かめる。コードとリポジトリは変更せず、Issue・PR にも書き込まない。
${label} の本文と、オーナー・共同作業者のコメント（\`authorAssociation\` が OWNER / MEMBER / COLLABORATOR）、関連する設計書（\`docs/design/\`）の節・ADR（\`docs/adr/\`）・\`decision\` Issue・コードを実際に読んで、次を確かめる:
1. 前提: 「何が問題で、なぜ止まったか」は事実として正しいか。指摘が既存のコードや仕様の読み違い、命題の立て方そのものの誤り（問題の切り分けが違う、別の名前・別の設計なら論点が消える、など）になっていないか。
2. 推奨: 示された選択肢と推奨は妥当か。見落とした選択肢はないか。外部の仕様（WASI・Component Model など）や、リポジトリの既存の決まり（ADR）と食い違っていないか。
3. 人の判断が要るか: AGENTS.md で人が決めるもの（システムコールの ABI、保存形式、公開 API、ゲームバランスの最終値）や未決の \`decision\` に当たるか。オーナーがすでに回答している内容で決まらないか。プランや実装の書き漏れ・作業の誤りのように、エージェントが直せるものではないか。
needsHuman=false なら guidance に、エージェントが人を待たずに進めるための具体的な直し方を書く。needsHuman=true なら question に、確かめた結果で直した論点・選択肢・推奨を書く（前提に誤りがあれば、その旨と正しい前提も書く）。すべて日本語で書く。

止まった段階: ${context}

出そうとしている質問:
${question}`
  // まず Opus が確かめる。Opus が「人が要る」としたときだけ、Fable が確かめ直して、その結論を使う（#1142。
  // 10/31〜11/30 の確かめ 103 回のうち 85% は「人は要らない」だった）。Fable が返らなければ（利用上限など）、Opus の結論で進める。
  // fable: true（比較用）なら、今までどおり両方を並べて Fable の結論を使う
  let c = null
  let by = null
  let fableFailed = false
  if (FABLE) {
    const [fable, opus] = await parallel([
      () => step(checkPrompt, { label: `cross-check-fable:${kind}#${number}`, phase: 'Report', schema: CROSS_CHECK_SCHEMA, ...M.crossCheckFable }),
      () => step(checkPrompt, { label: `cross-check:${kind}#${number}`, phase: 'Report', schema: CROSS_CHECK_SCHEMA, ...M.crossCheck }),
    ])
    record(label, { stage: 'cross-check', context, question, opus: opus ?? null, fable: fable ?? null })
    c = fable ?? opus ?? null
    by = fable ? 'Fable' : opus ? 'Opus' : null
    fableFailed = !fable
  } else {
    const opus = await step(checkPrompt, { label: `cross-check:${kind}#${number}`, phase: 'Report', schema: CROSS_CHECK_SCHEMA, ...M.crossCheck })
    c = opus
    by = opus ? 'Opus' : null
    if (!opus || opus.needsHuman) {
      const fable = await step(
        `${checkPrompt}${opus ? `\n\n別のモデル（Opus）の確かめは「人の判断が要る」とした。その結果（鵜呑みにせず、自分で確かめ直す）:\n${opus.findings}${opus.question ? `\n\n直した論点:\n${opus.question}` : ''}` : ''}`,
        { label: `cross-check-fable:${kind}#${number}`, phase: 'Report', schema: CROSS_CHECK_SCHEMA, ...M.crossCheckFable },
      )
      if (fable) { c = fable; by = 'Fable' } else fableFailed = true
    }
  }
  if (c && !c.needsHuman && c.guidance && canResolve) {
    log(`${label}: 人に聞く前の確かめ（${by}）で、エージェントが直せると判断した（${c.premiseSound ? '前提は正しい' : '前提に誤りあり'}）`)
    return { guidance: c.guidance }
  }
  const fableNote = fableFailed && c ? '\n- Fable による確かめ直しは、結果を返さなかった（利用上限など）。この確かめは Opus だけのもの' : ''
  const checked = c
    ? `${c.question ?? question}\n\n### 別のモデル（${by}）による確かめ\n- 前提: ${c.premiseSound ? '正しい' : '誤りあり'}\n- 人の判断が要るか: ${c.needsHuman ? '要る' : '要らないと判断したが、もう直す機会がないため聞く'}${fableNote}\n\n${c.findings}${!c.needsHuman && c.guidance ? `\n\n直し方の案:\n${c.guidance}` : ''}`
    : `${question}\n\n（人に聞く前の確かめに失敗した）`
  await askHuman(kind, number, checked)
  return { question: checked }
}

// 人の確認が要るとき、Issue か PR にコメントで質問し、needs-human ラベルを付ける。直接は呼ばず、escalate を通す
// 結果を返さなかったら 1 回だけ呼び直す（#953）。1 回目が投稿まで進んでいたときに二重に投稿しないよう、呼び直しでは先に確かめさせる
async function askHuman(kind, number, question) {
  const cmd = kind === 'pr' ? 'pr' : 'issue'
  const { result } = await stepRetrying(
    `${REPO} の ${kind === 'pr' ? 'PR' : 'Issue'} #${number} に、次の内容を日本語のコメントで投稿する（\`gh ${cmd} comment ${number} --body-file <ファイル>\`）。見出しは「## 確認してほしいこと」。内容は書き換えずにそのまま載せる（論点・選択肢・推奨と、別のモデルによる確かめの結果を含む）。投稿したら \`gh ${cmd} edit ${number} --add-label needs-human\` を実行する。\n\n${question}`,
    { label: `ask:${cmd}#${number}`, phase: 'Report', ...M.report },
    `投稿の前に \`gh ${cmd} view ${number} --json comments,labels\` で確かめ、見出しが「## 確認してほしいこと」で同じ内容のコメントがもう付いていれば、投稿しない（\`needs-human\` ラベルが無ければ付ける）。`,
  )
  return result
}

// 実装の段階（#1144）は 2 つに分ける。
// 1. コードを書く（implementOnce。Opus、軽い Issue の 1 回目は Sonnet。#1145）: 実装 → 触ったものの手元の確認 → /simplify → コミット。push と PR は作らない。
// 2. 通しの確認と PR 作り（implementCheckOnce。Sonnet）: 新しい小さな会話で、通しの build と両バージョンの GameTest を回し、通ったら push して PR を作る。
// 10/31〜11/30 の実装の段階（Opus、$2,290）のうち約 $770 は、Gradle の待ち・起動と git・PR の操作のターンで、大きくなった Opus の会話を毎回読み直していた。
// 通しの確認が落ちたら、落ちた内容を添えて実装に戻す（最大 MAX_CHECK_RETURNS 回。戻した回はいつも Opus）。
// どちらの段階も、Gradle を待たずに返したら（gradleStillRunning）、待つ指示を付けて 1 回だけ呼び直す（#904。worktree はそのまま続けて使う）。
// already_done（着手の前に閉じていた）と blocked（人の判断が要る）は、ビルドの結果に関係なく止まるので、待つやり直しをしない
const MAX_CHECK_RETURNS = 2

// 軽い Issue（area が HEAVY_AREAS に入らない）か（#1145）
function isLight(info) {
  return !lockAreas(info.areas ?? []).some(a => HEAVY_AREAS.includes(a))
}

// 実装のモデル（#1145）。軽い Issue の 1 回目だけ Sonnet（args の lightImplement: 'opus' で戻せる）。通しの確認から戻した回はいつも Opus
function implementModel(info, attempt) {
  return attempt === 0 && isLight(info) && OPTS.lightImplement !== 'opus' ? M.implementLight : M.implement
}

async function implement(info, approvedPlan, guidance, advice) {
  // 比べるための記録（#1145）。最後の結果の trial に載せる
  const trial = { light: isLight(info), models: [], checkReturns: 0 }
  let failure = null
  let code = null
  for (let attempt = 0; attempt <= MAX_CHECK_RETURNS; attempt++) {
    const model = implementModel(info, attempt)
    trial.models.push(model.model)
    code = await implementCode(info, approvedPlan, guidance, advice, failure, attempt, model)
    if (!code) return null
    if (code.status === 'already_done' || code.status === 'blocked' || code.status === 'gradle_pending') return { ...code, trial }
    const chk = await implementCheck(info, code, attempt)
    if (!chk) return { ...code, status: 'failed', pr: null, summary: `通しの確認と PR 作りの段階が結果を返さなかった。最後の実装の報告: ${code.summary}`, trial }
    if (chk.status === 'gradle_pending') return { ...code, status: 'gradle_pending', pr: chk.pr ?? code.pr ?? null, summary: chk.summary, trial }
    // PR の番号は通しの確認の段階のもの（前の回に作った PR を使い回したときも、その段階が返す）
    const pr = chk.pr ?? code.pr
    if (chk.status === 'pr_opened' && pr) {
      return { ...code, status: 'pr_opened', pr, baseRef: chk.baseRef ?? code.baseRef ?? 'main', checkSummary: chk.summary, trial }
    }
    failure = chk.failure || chk.summary
    if (attempt < MAX_CHECK_RETURNS) {
      trial.checkReturns++
      log(`Issue #${info.number}: 通しの確認が落ちた。落ちた内容を添えて実装に戻す（${attempt + 1}/${MAX_CHECK_RETURNS}）`)
    }
  }
  return {
    ...code,
    status: 'check_failed',
    pr: null,
    summary: `通しの確認が ${MAX_CHECK_RETURNS + 1} 回落ちた（実装に戻したのは ${MAX_CHECK_RETURNS} 回。ブランチ ${code.branch ?? '-'} は push していない）。最後の失敗: ${failure}`,
    trial,
  }
}

async function implementCode(info, approvedPlan, guidance, advice, failure, attempt, model) {
  const what = attempt ? `Issue #${info.number} の実装の直し（${attempt}）` : `Issue #${info.number} の実装`
  const { result, stillPending } = await withGradleWait(
    what, info.number, null,
    note => implementOnce(info, approvedPlan, guidance, advice, note, failure, attempt, model),
    r => r && r.status !== 'already_done' && r.status !== 'blocked' ? gradlePending(r, r.summary, false) : null,
  )
  // やり直しでも待たずに返したら、ビルドを確かめていない実装を先に進めない。
  // status=gradle_pending（このスクリプトの中だけのもの）で返し、呼ぶ側が人に上げる
  if (result && stillPending) {
    return { ...result, status: 'gradle_pending', summary: `${pendingReason('実装の段階', result)}。最後の報告: ${result.summary}${result.pr ? `（PR #${result.pr} は作られている）` : ''}` }
  }
  return result
}

async function implementCheck(info, code, attempt) {
  const { result, stillPending } = await withGradleWait(
    `Issue #${info.number} の通しの確認${attempt ? `（${attempt + 1}）` : ''}`, info.number, code.worktree,
    note => implementCheckOnce(info, code, note, attempt),
    r => r ? gradlePending(r, r.summary, r.status === 'check_failed') : null,
  )
  if (result && stillPending) {
    return { ...result, status: 'gradle_pending', summary: `${pendingReason('通しの確認の段階', result)}。最後の報告: ${result.summary}` }
  }
  return result
}

// Gradle の終わりを待つやり直しでも待たずに返した段階を、人に上げる（#904）。PR があれば PR に、なければ Issue に聞く。
// もう直す機会がないので、確かめた結果を添えて聞く
async function escalateUnverified(info, pr, reason, context) {
  const question = `自動では、ビルドとテストの結果を確かめられなかった（Gradle の終わりを待たずに返した）。どう進めるか判断してほしい（このまま続ける、やり直す、PR を閉じる など）:\n- ${reason}\n- ログ: リポジトリのルートの \`.worktrees/.logs/issue-${info.number}/\``
  const e = await escalate(pr ? 'pr' : 'issue', pr ?? info.number, question, context, false)
  return { issue: info.number, status: 'needs_human', pr: pr ?? null, reason, question: e.question }
}

// 実装の段階の手元の確認（#1144）。差分は origin/main からの全部。通しの build と両 GameTest は、次の段階が回す
const IMPLEMENT_BASE_DIFF = 'worktree で `git fetch origin` したあとの `git diff --name-only origin/main...HEAD` と、まだコミットしていない変更（`git status --porcelain`）を合わせたもの'
const IMPLEMENT_LOCAL_CHECKS = localChecks('通しの \`./gradlew build\` と両バージョンの \`runGameTestServer\` は、ここでは回さない。次の段階（通しの確認と PR 作り）が回す', IMPLEMENT_BASE_DIFF, false)

function implementOnce(info, approvedPlan, guidance, advice, waitNote, failure, attempt, model) {
  const stage = attempt ? 'implement-fix' : 'implement'
  const logStage = `${stage}${waitNote ? '-wait' : ''}`
  const bodyFile = `.worktrees/.logs/issue-${info.number}/pr-body.md`
  return step(
    `${REPO} の Issue #${info.number}「${info.title}」を実装する。この段階は、コードを書いて、触ったものの手元の確認と /simplify を通し、コミットするまで（#1144）。通しの \`./gradlew build\`・両バージョンの GameTest・push・PR の作成は、次の段階（別のエージェント）が行うので、ここではしない。${waitNote ? `
${waitNote}
` : ''}${failure ? `
**通しの確認が落ちたので、実装に戻された（${attempt} 回目）。** worktree の今のコミットから続けて、原因を直す（作り直さない。reset・force push はしない）。落ちた内容:
${failure}
` : ''}
手順は \`.claude/skills/work-issue/SKILL.md\` の 1〜4 に従う（ただし push と PR の作成はしない）。作業場所は、ユーザーのチェックアウトとは別の worktree にする:

1. リポジトリのルートで \`git fetch origin\` し、\`git worktree add .worktrees/issue-${info.number} -b issue-${info.number}-<短い英語名> origin/main\` を実行する（\`.worktrees/issue-${info.number}\` がもうあれば、それを続けて使う）。${worktreeCheck(info.number)}
2. 以降の編集・ビルド・テスト・コミットはすべてその worktree の中で行う（絶対パスで操作する）。\`git stash\` は使わない。
3. 実装ループ: 実装 → 下の「手元の確認」を、通るまで繰り返す。通しの \`./gradlew build\` と \`runGameTestServer\` は回さない（次の段階が回し、落ちたらこの段階に戻ってくる）。
4. **/simplify（#1144）**: 手元の確認が通ったら、\`Skill\` ツールで \`simplify\` を呼ぶ。args には「origin/main からの差分（\`git diff origin/main...HEAD\` と、まだコミットしていない変更）を対象にする」と書く。呼べない（ツールがない・中で失敗する）ときは、同じ観点（使い回せる既存のコードがないか、もっと簡単に書けないか、無駄な処理がないか、置き場所が合っているか）で自分で差分を見直して直す。どちらでも、コードを変えたら手元の確認をもう一度通す。どうしたか（呼べたか、何を変えたか）を simplify に書く。${attempt ? '戻された回は、直した差分だけを対象にしてよい。' : ''}
5. コミットする（英語の命令形のメッセージ）。**push はしない。PR も作らない。** 1 つの Issue を複数の PR に分けない（分けるべき残りがあれば、新しい Issue にして適切な Epic のサブ Issue にし、本文に番号を書く。${FOLLOW_UP_ISSUE_RULE}）。PR の base は main にする。まだマージされていない別の PR の変更が要るときだけ、そのブランチから worktree を作り、baseRef にそのブランチ名を入れる（次の段階が、その base で PR を作って Stacked PRs として紐づける。#936）。main なら baseRef=main。
6. PR のタイトルを prTitle に入れ（${PR_TITLE_RULE}）、本文をリポジトリのルートの \`${bodyFile}\`（worktree の外）に書いて、その絶対パスを prBodyFile に入れる。本文の書き方は SKILL の手順 4 に従う（\`Closes #${info.number}\`、「概要」に実装中に決めた細かい設計（設計メモ）、テスト）。${attempt ? '戻された回は、前の回の本文を、直したことに合わせて書き直す。' : ''}
7. 仮素材（テクスチャ・モデル・GUI 画像）を追加したら、#250 の「仮素材の一覧」に追記する。
8. Issue のコメント（オーナー・共同作業者のもの）に再現テストのパッチがあれば、数えた値（燃料・回数・状態）で比べる部分だけを取り込む。壁時計・CPU 時間の測定は取り込まない。${followUpNote(info)}

${MAIN_CHECKOUT_RULES}

${IMPLEMENT_LOCAL_CHECKS}

${gradleRules(info.number, logStage)}

着手する前に \`gh issue view ${info.number} --json state,closedByPullRequestsReferences\` で Issue の状態を取り直す。もう閉じていたら（同じ実行の別の PR が一緒に閉じた、など）、worktree・ブランチを作らず、コメントもせずに status=already_done で終え、summary に閉じた PR を書く。

未決の \`decision\` に左右される論点や、AGENTS.md で人に聞くと決めた4つ（ABI・保存形式・公開 API・ゲームバランスの最終値）に当たったら、実装を止めて status=blocked で終える。summary に論点・選択肢・推奨を書く（Issue には質問をコメントしない。このスクリプトが確かめてから聞く）。
コミットまで済んだら status=implemented・pr=null で返す。branch と worktree（絶対パス）を入れる。人に確かめてほしい点が残る（PR 本文に「確認してほしいこと」を書いた）なら、論点・選択肢・推奨を1件ずつ openQuestions に入れる。なければ空にする（PR ができたあと、このスクリプトが確かめる）。
publicApiChanged には、\`public\` な宣言（特に \`pro.ikili.kibicomputers.api\` 以下）を追加・変更したかを入れる。touchesConcurrency には、スレッド・ロック・非同期の完了待ちなど、並行して動く処理の振る舞いを変えたかを入れる。${approvedPlan ? `\n\n承認済みのプラン（これに従う。従えない点があれば PR 本文に理由を書く）:\n${approvedPlan}` : ''}${guidance ? `\n\n前に止まった論点について、人に聞く前の確かめで示された進め方（これに従う）:\n${guidance}` : ''}${advice ? `\n\n着手前の設計の助言（別のモデル。鵜呑みにせず、コードと突き合わせて使う）:\n${advice}` : ''}`,
    { label: `${logStage}:#${info.number}${attempt ? `#${attempt}` : ''}`, phase: 'Implement', schema: IMPLEMENT_SCHEMA, ...model },
  )
}

// 通しの確認と PR 作り（#1144）。コードは直さない
function implementCheckOnce(info, code, waitNote, attempt) {
  const stage = `implement-check${waitNote ? '-wait' : ''}`
  const wt = code.worktree ?? `.worktrees/issue-${info.number}`
  const branch = code.branch ?? `issue-${info.number}-<短い英語名>`
  const base = code.baseRef || 'main'
  const stackNote = base === 'main' ? '' : `base が main でないので、作ったら必ず \`gh stack link <下の PR の番号> <この PR の番号>\` でスタックとして紐づける（#936。PR の番号を渡す。ブランチ名を渡すと push が走る。base を向けただけの PR はスタックとして扱えず、マージの段階で止まる）。\`gh stack sync\`・\`gh stack rebase\`・\`gh stack push\`・\`gh stack submit\` は force-with-lease で push するので使わない。`
  const title = code.prTitle ? `「${code.prTitle}」` : '（実装の段階が返さなかった。コミットの件名から作る）'
  const body = code.prBodyFile ? `\`${code.prBodyFile}\`` : `（実装の段階が返さなかった。コミットと差分から、\`Closes #${info.number}\` と概要を書いて作る）`
  return step(
    `${REPO} の Issue #${info.number}「${info.title}」の実装（ブランチ ${branch}、worktree ${wt}）を通しで確かめ、通ったら push して PR を作る（#1144）。**コードは直さない**（直すのは前の段階の実装のエージェント。落ちたら、落ちた内容を返せば、このスクリプトが実装に戻す）。${waitNote ? `
${waitNote}
` : ''}
1. worktree で \`git fetch origin\` し、\`git status --porcelain\` が空で、\`git log --oneline origin/main..HEAD\` にコミットがあることを確かめる。まだコミットしていない変更が残っていれば、直さずに status=check_failed で、failure に「コミットしていない変更が残っている: <ファイル>」と書いて返す。コミットが 1 つもなければ、同じく check_failed で「実装のコミットがない」と書く。
2. 通しの確認（実装の段階の完了の条件。縮めない）: \`./gradlew build\` を回し、通ったら別の \`./gradlew\` で \`:platform-neoforge-1.21.1:runGameTestServer :platform-forge-1.20.1:runGameTestServer\` を回す。例外は、下の「ビルドに入らないファイルだけの差分」に当たるときだけ。
3. どれかが落ちたら（依存の取得の失敗・起動の失敗の決まりどおりの回し直しのあとも落ちたら）、直さずに status=check_failed で返す。failure には、落ちたタスク、落ちたテストの名前、原因が分かるエラーの抜粋（コンパイルのエラー、テストの assertion、GameTest の失敗の行。3,000 文字まで）、ログのパスを書く。
4. 全部通ったら、\`git -C ${wt} push -u origin HEAD\` で push する。PR がもうあれば（\`gh pr list --head <ブランチ> --state open --json number\`）作らずに、その番号を使う。なければ \`gh pr create --base ${base} --head <ブランチ> --title <タイトル> --body-file <本文のファイル>\` で作る。${stackNote}タイトルは${title}、本文のファイルは ${body}。${PR_TITLE_RULE}。上のタイトルが日本語や命令形でない英語なら、コミットの件名から英語の命令形に直して付ける。作る前に、本文の末尾に「## 通しの確認（#1144）」として、回したコマンドと結果を足す。マージはしない。
5. status=pr_opened・pr に番号・baseRef に PR の base のブランチ（${base}）を入れて返す。

${gradleRules(info.number, stage)}

${nonBuildRule(IMPLEMENT_BASE_DIFF + '。')}`,
    { label: `${stage}:#${info.number}${attempt ? `#${attempt}` : ''}`, phase: 'Implement', schema: IMPLEMENT_CHECK_SCHEMA, ...M.implementCheck },
  )
}

// CI の結果を待つ。passed が偽なのに落ちたチェックの名前がない結果や、まだ終わっていないチェックを落ちたものに入れた結果は、
// まだ走っている間に返したものとみなして待ち直す（ランナーの待ちが長いと、途中で返すことがある）。
// ただし main と衝突している（mergeable が CONFLICTING）なら、GitHub は CI を動かさないので、待ち直さずに返す（#855）
const UNFINISHED_CHECK = /in[_ ]?progress|pending|queued|waiting|not finished|still running|未完了|実行中/i
// チェックが 1 つも出ないまま、これだけ待ったら衝突を疑って返す（分）
const NO_CHECKS_MINUTES = 10
// 片付けの前に、.exit のない Gradle のログを「終わった（殺された）」とみなす、最終更新からの時間（分）
const STALE_LOG_MINUTES = 5
// CI 待ちとマージの段階の CI の待ちに共通の、待ちの上限と接続の失敗の扱い（#953）。
// 段階が返らないと、その Issue の鎖（と、マージの段階なら mergeLock を待つほかの PR のマージ）が止まったままになる。
// スクリプトは時間を測れない（Date.now() は使えない）ので、エージェントが date +%s で測り、上限で決まりどおりに返す
const CI_WAIT_MINUTES = 60
const CI_NET_FAILURES = 5
const CI_NET_MINUTES = 15
function ciWaitRules(pr, onGiveUp) {
  return `CI の待ちの上限（#953。必ず守る）:
- 上限を測り始めるのは、CI を待ち始める時点（\`gh pr checks ${pr}\` や \`gh pr view ${pr}\` で CI の状態を見るのを始める直前）からで、段階の開始からではない。その直前に \`date +%s\` で時刻を記録する。main の取り込み・build・GameTest・GameTest のロックの待ちなど、CI を待つ前の作業の時間は数えない。CI を待つのは、記録した時刻から合わせて最大 ${CI_WAIT_MINUTES} 分にする。超えたら、待つのをやめて${onGiveUp}
- ${CI_WATCH_SLICE}
- \`gh pr checks ${pr} --watch\` が終了コード 0 以外で終わったら、そのたびに \`gh pr checks ${pr} --json name,state,bucket\` を取り直して判断する（\`--watch\` は、チェックが落ちたときも、接続が切れたときも 0 以外で終わる）。
- 接続の失敗（\`api.github.com\`・\`error connecting\`・\`dial tcp\`・\`connection\`・\`timeout\`・\`EOF\`・HTTP の 5xx など）なら、前景の Bash で 30 秒ほど間を空けてから回し直す（Monitor は使わず、ターンも終えない。例: \`for i in 1 2 3; do sleep 10; done\`）。接続の失敗が続けて ${CI_NET_FAILURES} 回になるか、接続の失敗が続いている時間が ${CI_NET_MINUTES} 分を超えたら、あきらめて${onGiveUp}
- 待ちをあきらめたときも、決まりに沿って結果を返す（返さずに止まらない）。`
}

async function waitCi(pr, label) {
  let ci = null
  let stallRetried = false
  for (let attempt = 0; attempt < 3; attempt++) {
    const prompt = `${REPO} の PR #${pr} の CI が終わるまで待ち、結果を返す。コードは変更しない。
1. 先に \`gh pr view ${pr} --json mergeable,mergeStateStatus\` で main との衝突を確かめる。\`mergeable\` は計算が終わるまで UNKNOWN を返すので、UNKNOWN の間は 30 秒ほどおいて 5 回まで取り直す（前景の \`sleep\` は使えないので、\`gh pr checks ${pr} --watch --interval 30\` を 1 回はさむなどで間を空ける）。CONFLICTING なら、GitHub は衝突している PR の CI を動かさないので、待たずに passed=false・mergeable=CONFLICTING・noChecks=true で返す。
2. \`${ciWatch(pr)}\` で待つ（区切られたら、もう一度実行する）。pending・queued・in_progress のチェックが残っている間は、下の待ちの上限までは返さない。チェックが 1 つも出ないまま（「no checks reported」など）${NO_CHECKS_MINUTES} 分ほどたったら、待つのをやめ、もう一度 \`mergeable\` を取って、passed=false・noChecks=true で返す。
3. 終わったら \`gh pr checks ${pr} --json name,state,bucket\` で全部のチェックの結果を確かめ、passed は「すべて pass か skipping」のときだけ true にする。failingChecks に入れるのは、終わって bucket が fail・cancel になったチェックだけ（終わっていないものは入れない）。失敗したら failingChecks に落ちたチェックの名前を入れ、runId と attempt に落ちた run の ID と試行の番号（\`gh run view <run-id> --json attempt\`）を入れ、\`gh run view <run-id> --log-failed\` の末尾から原因が分かる部分を failureLog に抜き出す（CI は、落ちた run に artifact \`test-reports-attempt-<試行の番号>\` としてテスト結果の XML と GameTest のログを残す）。
   headSha（#1010）: この手順の \`gh pr checks ${pr} --json\` の直前と直後に 1 回ずつ \`gh pr view ${pr} --json headRefOid\` を取り、2 回が同じなら、その 40 桁の値を headSha に入れる（違えば、チェックの結果がどの先頭のコミットのものか分からないので入れない）。
   diffLines（#1142）: \`gh pr view ${pr} --json additions,deletions\` の additions と deletions の合計を入れる（取れなければ入れない）。
${ciWaitRules(pr, 'passed=false・unfinished=true で返す（failingChecks には何も入れない）。')}
返し方:
- mergeable には、最後に取った \`mergeable\` の値を入れる。必須は passed と mergeable だけで、ほかの欄は当てはまるときだけ入れる。
- failureLog は 2,000 文字までの短い抜粋にする。テストの XML・HTML・タグ（\`<...>\`）は貼らない。どの値もプレーンな文字列・真偽値・数で入れ、1 つの欄の文字列の中にほかの欄を書かない。`
    const opts = { label: attempt ? `${label}~${attempt}` : label, phase: 'CI', schema: CI_SCHEMA, ...M.ciWait }
    // 結果を返さなかった（null）なら、1 回の waitCi の中で 1 回だけ呼び直す（読むだけの段階なので、重ねても害がない。#953）
    let raw
    if (stallRetried) raw = await step(prompt, opts)
    else {
      const s = await stepRetrying(prompt, opts)
      stallRetried = s.retried
      raw = s.result
    }
    if (raw == null) {
      // ci-fix に回さず（直すものがない）、報告の段階で人に聞く
      return { passed: false, mergeable: 'UNKNOWN', unfinished: false, noChecks: false, stalled: true, failingChecks: ['CI 待ちの段階が結果を返さなかった'], failureLog: `PR #${pr} の CI 待ちの段階が、呼び直しても結果を返さなかった（#953）` }
    }
    ci = normalizeCi(raw)
    if (ci.mergeable === 'CONFLICTING') return ci
    // 終わっていないチェックの名前を除いた、本当に落ちたチェック。unfinished=true でも、名前があれば落ちたものとして扱う
    // （プロンプトでは上限で返すとき入れないよう指示しているが、守られないことがある。捨てると本物の失敗が ci-fix に回らない。#953）
    const failed = ci.failingChecks.filter(c => !UNFINISHED_CHECK.test(c))
    if (ci.passed) return ci
    if (failed.length) return { ...ci, failingChecks: failed }
    const unfinished = ci.unfinished || ci.failingChecks.length > 0
    log(`PR #${pr}: ${ci.unfinished ? 'CI が終わる前に待ちの上限か接続の失敗で返した' : unfinished ? 'まだ終わっていないチェックを落ちたものとして返した' : ci.noChecks ? 'チェックが出ない（衝突はしていない）' : 'CI の結果に落ちたチェックの名前がない'}。待ち直す（${attempt + 1}/3）`)
  }
  // 衝突していないのに、待ち直してもチェックが出ないなら、コードで直せる失敗ではない（ci-fix に回さず、報告の段階で人に聞く。#855）
  if (!ci.passed && ci.noChecks && !ci.failingChecks.length) {
    return { ...ci, noChecksOnly: true, failingChecks: ['チェックが出ない'], failureLog: ci.failureLog || `main との衝突はないが、3 回待ち直しても PR #${pr} にチェックが出なかった` }
  }
  // 3 回待ち直しても、CI が終わらない（未完了・終わっていないチェックの名前・落ちたチェックの名前がない）なら、
  // 直すべき失敗が分からないので ci-fix に回さず、報告の段階で人に聞く（#953）
  return { ...ci, unfinishedOnly: true, failingChecks: ['CI が終わらなかった'], failureLog: ci.failureLog || `3 回待ち直しても PR #${pr} の CI の結果が決まらなかった` }
}

// CI の段階で main と衝突していたら、worktree に main を取り込む（#855）。字面で解けないものは取り込まずに返す
// Gradle を待たずに返したら、待つ指示を付けて 1 回だけ呼び直す（#904）。やり直しでも待たずに返したら、取り込みの失敗（build_failed・push していない）として返す
async function mergeMain(info, impl, n) {
  const { result, stillPending } = await withGradleWait(
    `PR #${impl.pr} の main の取り込み（${n}）`, info.number, impl.worktree,
    note => mergeMainOnce(info, impl, n, note),
    r => gradlePending(r, r?.summary, r?.outcome === 'build_failed'),
  )
  if (result && stillPending) {
    return { ...result, outcome: 'build_failed', pushed: false, summary: `${pendingReason('main の取り込みの段階', result)}。最後の報告: ${result.summary}` }
  }
  return result
}

function mergeMainOnce(info, impl, n, waitNote) {
  // スタックの上の段（base が下の段のブランチ）は、main ではなく base を取り込む（#936）。上の段の mergeable は base に対する値で、
  // main を上の段にだけ取り込むと、下の段との衝突は直らず、差分に main の分が混ざる（#924 の実例）
  const base = impl.baseRef && impl.baseRef !== 'main' ? impl.baseRef : 'main'
  const stackNote = base === 'main'
    ? `
始める前に \`gh pr view ${impl.pr} --json baseRefName\` で base を確かめる。base が main でない（スタックの上の段）なら、下の手順の \`origin/main\` を \`origin/<base>\` に読み替える（main は取り込まない。main の取り込みはマージの段階で下の段から順に行う。#936）。`
    : `\nこの PR はスタックの上の段で、base は下の段のブランチ ${base}。GitHub の衝突は base に対するものなので、main ではなく \`origin/${base}\` を取り込む（main は取り込まない。main の取り込みはマージの段階で下の段から順に行う）。`
  return step(
    `${REPO} の PR #${impl.pr}（ブランチ ${impl.branch}、worktree ${impl.worktree}）が ${base} と衝突していて、CI が動かない。worktree で ${base} を取り込む。${stackNote}${waitNote ? `
${waitNote}` : ''}
返す outcome は次のどれか1つ（pushed は outcome=merged のときだけ true）。
1. worktree で \`git fetch origin\` し、\`git merge origin/${base}\` する（rebase と force push はしない）。
   - Already up to date（取り込むものがない。衝突の読み違いや、GitHub の \`mergeable\` が古い値だった、ほかの段階がもう取り込んでいた、など）なら、何もせず outcome=up_to_date・pushed=false で返す。ローカルにまだ push していないコミットがあれば push してから返す。
2. 衝突が字面の解消で済む（両方の変更を残せば済む、など）なら解いてコミットする。ロジックの判断が要るなら \`git merge --abort\` で戻し、push せず outcome=conflict・pushed=false で、summary に衝突したファイルと、判断が要る理由を書く。
3. 取り込んだ結果で \`./gradlew build\` を通す（GameTest は push の後の CI が回すので、ここでは回さない。マージの段階も手元では回さない。#985）。build が落ちたら、取り込みで壊れた分を直す。直せなければ push せず outcome=build_failed・pushed=false で、summary に理由を書く。
4. 通ったら push して outcome=merged・pushed=true で返す。
${MAIN_CHECKOUT_RULES}
${gradleRules(info.number, `conflict${n}${waitNote ? '-wait' : ''}`)}
${nonBuildRule(`取り込んだあとの PR の差分（\`git diff --name-only origin/${base}...HEAD\`。取り込んだ ${base} の分は入らない）と、衝突を解いた変更。`)}`,
    { label: `conflict${waitNote ? '-wait' : ''}:${impl.pr}#${n}`, phase: 'CI', schema: MERGE_MAIN_SCHEMA, ...M.fixFirst },
  )
}

// 衝突していたら取り込んでから待ち直す。取り込めなければ、衝突を落ちたチェックとして返す（報告の段階で、確かめてから人に聞く）
async function waitCiResolvingConflicts(info, impl, label, conflictState) {
  let ci = await waitCi(impl.pr, label)
  while (ci && ci.mergeable === 'CONFLICTING') {
    if (conflictState.count >= MAX_CONFLICT_MERGES) {
      return { ...ci, passed: false, failingChecks: ['main との衝突'], failureLog: `main との衝突を ${MAX_CONFLICT_MERGES} 回取り込んだが、まだ衝突している` }
    }
    conflictState.count++
    log(`PR #${impl.pr}: main と衝突していて CI が動かない。main を取り込む（${conflictState.count}/${MAX_CONFLICT_MERGES}）`)
    const merged = await mergeMain(info, impl, conflictState.count)
    // 取り込むものがなかった（CONFLICTING の読み違いや、GitHub の mergeable が古い値だった）なら、衝突として止めずに待ち直す。
    // 待ち直してもまだ CONFLICTING なら、上限に達したところで「まだ衝突している」として返る
    if (merged && merged.outcome === 'up_to_date') {
      log(`PR #${impl.pr}: main に取り込むものがなかった（衝突の読み違いか、mergeable が古い値）。待ち直す`)
    } else if (!merged || !merged.pushed) {
      const reason = merged?.outcome === 'build_failed'
        ? 'main を取り込んだ後の build（直せなかった）'
        : merged?.outcome === 'conflict' ? 'main との衝突（字面で解けない）' : 'main の取り込みに失敗した'
      return { ...ci, passed: false, failingChecks: [reason], failureLog: merged?.summary ?? 'main の取り込みのエージェントが結果を返さなかった' }
    }
    ci = await waitCi(impl.pr, `${label}+m${conflictState.count}`)
  }
  return ci
}

// 落ちた run の artifact を worktree の外に取る手順（#394）。CI の直し（ci-fix）とマージの段階の不安定なテストの確かめ（merge-flaky・stack-merge-flaky）で使う
function ciReportsStep(number) {
  return `落ちた run の artifact \`test-reports-attempt-<試行の番号>\`（テスト結果の XML と GameTest のログ）を、worktree の外に取る: \`gh run download <run-id> -n test-reports-attempt-<n> -D <ルート>/.worktrees/.logs/issue-${number}/ci-reports-<run-id>-<n>\`（中のパスは手元のビルド出力と同じなので、worktree の中に展開しない）。artifact が無いとき（コンパイルで落ちた、upload の段まで進まなかったなど）は、\`gh run view <run-id> --log-failed\` から原因を探す。`
}

// PR と関係のない不安定なテストと見なす条件と、そのときの記録・回し直しの手順（#961）。
// CI の直し（ci-fix）とマージの段階の確かめ（merge-flaky・スタックの stack-merge-flaky。#974）で同じ文を使う（2 か所に写して別々に直すことにならないように）。
// 返し方（pushed=false・rerun=true、outcome=rerun など）は呼ぶ側が続けて書く
const FLAKY_CRITERIA = 'PR の変更と関係のない不安定なテスト（PR が触っていない所のテストで、手元で繰り返しても再現しない、main でも同じテストが落ちたことがある、など）'
const FLAKY_RECORD_AND_RERUN = 'コードは直さない。落ちたテストの `<testcase>` の抜粋（`<failure>` と関係する system-out。XML の全文は GitHub のコメントの上限 65,536 文字を超えることがあるので貼らない）と run の URL を添えて新しい Issue を作り（同じテストの Issue がもうあれば、そこにコメントする）、AGENTS.md の手順で適切な Epic のサブ Issue にする。新しく作る Issue は不具合の後追いなので、本文に行の頭から `根: <番号>` を書く（番号は `docs/design/roots.md` の表。不安定なテストはふつう 8 = 壁時計と tick の数に頼るテスト。原因が表の別の根だと分かれば、その番号。当たる根がないと分かれば、行を書かずに本文にそう書く。表は変えない）。PR にその Issue の番号をコメントしてから、`gh run rerun <run-id> --failed` で落ちたジョブを回し直し、`gh run view <run-id> --json status` で queued か in_progress になったのを確かめる'

// CI が通るまで待つ。落ちたら最大 MAX_CI_FIXES 回直す（1回目は Sonnet、2回目は Opus）。
// main との衝突は直しの回数に数えず、先に取り込む（衝突のまま ci-fix に回すと、名前のない失敗を直そうとする）
async function untilGreen(info, impl, tag) {
  const conflictState = { count: 0 }
  let ci = await waitCiResolvingConflicts(info, impl, `ci:${tag}`, conflictState)
  for (let i = 1; ci && !ci.passed && ci.mergeable !== 'CONFLICTING' && !ci.noChecksOnly && !ci.unfinishedOnly && !ci.stalled && i <= MAX_CI_FIXES; i++) {
    log(`PR #${impl.pr}: CI 失敗（${ci.failingChecks.join(', ')}）。修正 ${i}/${MAX_CI_FIXES}`)
    // 実装のモデルを比べる記録（#1145）。CI の直しに回った回数
    impl.ciFixCount = (impl.ciFixCount ?? 0) + 1
    const failing = ci.failingChecks.join(', ')
    const failureLog = ci.failureLog
    const { result: fixed, stillPending } = await withGradleWait(
      `PR #${impl.pr} の CI の修正（${i}）`, info.number, impl.worktree,
      note => step(
        `${REPO} の PR #${impl.pr}（ブランチ ${impl.branch}、worktree ${impl.worktree}）の CI が失敗した。原因を調べ、PR の変更が原因なら worktree の中で直し、下の「手元の確認」を通してから、コミットして push する（通しの確認は push の後の CI が行う。不安定なテストのときの扱いは下に書く）。落ちたものを手元で再現するための \`./gradlew\`（落ちたテストの \`--tests\`、落ちたバージョンの \`runGameTestServer\`・\`runJarGameTestServer\` など）は、手元の確認とは別に回してよい（不安定なテストかの判断に要る）。${note ? `
${note}` : ''}
${MAIN_CHECKOUT_RULES}
${FIX_LOCAL_CHECKS}
${gradleRules(info.number, `ci-fix${i}${note ? '-wait' : ''}`)}
失敗したチェック: ${failing}
まず、${ciReportsStep(info.number)}run の ID と試行の番号は、下のログ抜粋の先頭にある（無ければ \`gh pr checks ${impl.pr} --json name,state,bucket,link\` と \`gh run list --branch ${impl.branch} --json databaseId,attempt,conclusion,headSha\` から、落ちた run を探す。ログ抜粋も原因を探すのに使う）。そのうえで、次のどれかで返す。
- PR の変更が原因なら、直して push し、pushed=true で返す。
- ${FLAKY_CRITERIA}と判断したときは、${FLAKY_RECORD_AND_RERUN}。そのうえで pushed=false・rerun=true で返す（summary に Issue の番号を書く）。
- 直せず、回し直す理由もないときは、pushed=false・rerun=false で返し、summary に理由を書く。
ログ抜粋:
${failureLog}`,
        { label: `ci-fix${note ? '-wait' : ''}:${tag}#${i}`, phase: 'CI', schema: FIX_SCHEMA, ...(i === 1 ? M.fixFirst : M.fixAgain) },
      ),
      // 不安定なテストとして回し直した（pushed=false・rerun=true）ときは、コードを変えておらず、ビルドも確かめなくてよい。
      // gradleStillRunning=true が一緒に返っても待つやり直しはしない（やり直しは手順の最初からなので、不安定なテストの Issue と run の回し直しがもう1回起きる）。
      // 待つやり直しをするのは、push した（確かめていない変更がある）か、直せず回し直しもしない（理由の文が未完了を示す）ときだけ
      r => (r?.rerun === true && r?.pushed !== true) ? null : gradlePending(r, r?.summary, r?.pushed === false && r?.rerun !== true),
    )
    if (fixed && stillPending) {
      // 直しのビルドを確かめていないので、直ったことにして先へ進めない。落ちたまま、理由を添えて返す
      ci = { ...ci, failingChecks: [...ci.failingChecks, pendingReason(`CI の修正（${i}）の段階`, fixed)] }
      break
    }
    // 不安定なテストで回し直したとき（rerun）も、push したときと同じく CI を待ち直す
    if (!fixed || !(fixed.pushed || fixed.rerun)) break
    ci = await waitCiResolvingConflicts(info, impl, `ci:${tag}#${i}`, conflictState)
  }
  return ci
}

// 1 回目のレビューを Fable にするか（#1142）。壊れると重い PR で、差分が FABLE_MIN_DIFF_LINES 行以上のときだけ。
// 行数が分からない（CI 待ちが返さなかった）ときは、重い PR を軽く見ないよう Fable に倒す
function reviewByFable(info, impl, diffLines) {
  const heavy = lockAreas(info.areas).some(a => HEAVY_AREAS.includes(a)) || impl.touchesConcurrency === true
  return heavy && (diffLines == null || diffLines >= FABLE_MIN_DIFF_LINES)
}

// 2 回目からのレビュー（#1142）の範囲。PR 全体を見直さず、前回の指摘が直ったかと、直しの差分が新しい問題を持ち込んでいないかだけを見る
function followUpScope(impl, prev) {
  const listed = prev.findings.map((f, i) => `${i + 1}. [${f.severity}] ${f.file}:${f.line ?? '-'} ${f.problem}`).join('\n')
  const range = prev.headSha
    ? `\`git -C ${impl.worktree} diff ${prev.headSha}..HEAD\`（前回のレビューの時点の先頭のコミット ${prev.headSha} から、今の先頭まで）`
    : `前回のレビューの時点の先頭のコミットは分からない。\`gh pr view ${impl.pr} --json commits\` から、下の指摘を直したコミット（前回のレビューのあとのもの）を見つけ、その範囲の差分`
  return `これは ${prev.round + 1} 回目のレビュー（#1142）。前回のレビューで認められた指摘を直したコミットが push されている。見る範囲は次の 2 つに絞り、PR 全体を最初から見直さない:
1. 前回の指摘が、それぞれ正しく直っているか。直っていない・直し方が新しい問題を生んだものは、指摘として挙げ直す。
2. 直しの差分 ${range} が、新しい問題（バグ、境界条件、スレッド安全性、エラー処理、足りないテスト、設計書の節・PR 本文とのずれ）を持ち込んでいないか。直しの差分の外の、前回から変わっていないコードは見ない。
前回の指摘:
${listed}`
}

async function review(info, impl, round, ctx = {}) {
  const base = `${REPO} の PR #${impl.pr}（Issue #${info.number}）をレビューする。差分は \`gh pr diff ${impl.pr}\`、コードは worktree ${impl.worktree} で読める。コードは変更しない。CI（build と両バージョンの GameTest）は通っているので、その再現はしない。
must は「このままマージすると壊れる・ルールに反する」と確信できるものだけ。推測や好みは should にする。直し方は書かない。`
  const correctness = `${base}
観点: 同じ根の別の形が残っていないか（不具合の直しなら、根は何か、ほかの場所・ほかの形で同じ原因が残っていないか、検査器の入力を広げたか）、正しさ（バグ、境界条件、スレッド安全性、エラー処理）、AGENTS.md のルール違反（core に Minecraft を持ち込む、Kotlin 2.2 より新しい API、片方のバージョンだけ壊れる変更）、Issue の要件の取りこぼし、足りないテスト、設計書（\`docs/design/\`）の節・PR 本文と実装のずれ。`
  // 2 回目からは Opus 1 本で、直しの差分と前回の指摘だけを見る（#1142）。fable: true（比較用）は今までどおり両方で全体を見る
  const followUp = !FABLE && round > 1 && ctx.prev?.findings?.length
  const prompt = followUp ? `${correctness}\n${followUpScope(impl, ctx.prev)}` : correctness
  // 1 回目は 1 本。壊れると重い PR で FABLE_MIN_DIFF_LINES 行以上なら Fable、それ以外は Opus（2 回目からはいつも Opus）。fable: true なら両方
  const heavy = round === 1 && reviewByFable(info, impl, ctx.diffLines ?? null)
  const reviewers = FABLE || !heavy
    ? [() => step(prompt, { label: `review:${impl.pr}#${round}`, phase: 'Review', schema: FINDINGS_SCHEMA, ...M.review })
      .then(r => r && { by: 'opus', findings: r.findings })]
    : []
  if (FABLE || heavy) {
    reviewers.push(() => step(correctness, { label: `review-fable:${impl.pr}#${round}`, phase: 'Review', schema: FINDINGS_SCHEMA, ...M.fable })
      .then(r => r && { by: 'fable', findings: r.findings }))
  }
  if (impl.publicApiChanged) {
    reviewers.push(() => step(
      `${base}
公開 API（public 宣言、特に pro.ikili.kibicomputers.api 以下）が Java から自然に使えるかを確認する。`,
      { label: `java-api:${impl.pr}#${round}`, phase: 'Review', schema: FINDINGS_SCHEMA, agentType: 'java-api-reviewer', ...M.javaApi },
    ).then(r => r && { by: 'java-api', findings: r.findings }))
  }
  const results = (await parallel(reviewers)).filter(Boolean)
  // 正しさのレビューが 1 本も返らなかったら（利用上限などでエージェントが失敗した）、Opus でやり直す。
  // 返らなかったのを「指摘なし」と同じに扱うと、レビューなしでマージに進んでしまう
  if (!results.some(r => r.by === 'opus' || r.by === 'fable')) {
    log(`PR #${impl.pr}: 正しさのレビューが返らなかった。Opus でやり直す（${round > MAX_REVIEW_ROUNDS ? '確認のレビュー' : `${round}/${MAX_REVIEW_ROUNDS}`}）`)
    const retry = await step(prompt, { label: `review-retry:${impl.pr}#${round}`, phase: 'Review', schema: FINDINGS_SCHEMA, ...M.review })
    if (!retry) {
      log(`PR #${impl.pr}: やり直しのレビューも返らなかった。マージしない`)
      record(`PR #${impl.pr}`, { stage: 'review', round, reviewFailed: true })
      return [{ file: '-', line: null, severity: 'must', problem: 'レビューのエージェントが失敗し、この PR をレビューできなかった（やり直しも失敗）', by: 'workflow', reviewFailed: true }]
    }
    results.push({ by: 'opus', findings: retry.findings })
  }
  const findings = results.flatMap(r => r.findings.map(f => ({ ...f, by: r.by })))
  if (!findings.length) {
    record(`PR #${impl.pr}`, { stage: 'review', round, findings: [] })
    return []
  }

  // 指摘は別のエージェントが懐疑的に検証し、本当に直すべきものだけ残す（fable: true なら Opus と Fable の両方で検証し、和を残す）。
  // 残ったものは must・should を問わず直す
  const listed = findings.map((f, i) => `${i}. [${f.severity}] ${f.file}:${f.line ?? '-'} ${f.problem}`).join('\n')
  const verifyPrompt = `${REPO} の PR #${impl.pr} へのレビュー指摘を検証する。コード（worktree ${impl.worktree}）を実際に読み、各指摘が本当に問題か確かめる。疑わしいもの、好みの問題、PR の範囲外のものは外す。ただし、この PR の作業で見つけた別の問題を Issue にし忘れたこと、この PR が直す不具合と同じ根の別の形が残っていること、設計書（\`docs/design/\`）の節・PR 本文と実装のずれ、Issue の要件に対するテストの穴は、範囲内として扱う。直すべきものの番号だけを返す（must・should を問わず、残したものはこの PR で直す）。コードは変更しない。
${listed}`
  const [vo, vf] = await parallel([
    () => step(verifyPrompt, { label: `verify:${impl.pr}#${round}`, phase: 'Review', schema: VERDICT_SCHEMA, ...M.verify }),
    ...(FABLE ? [() => step(verifyPrompt, { label: `verify-fable:${impl.pr}#${round}`, phase: 'Review', schema: VERDICT_SCHEMA, ...M.fable })] : []),
  ])
  const byOpus = new Set(vo?.confirmed ?? [])
  const byFable = new Set(vf?.confirmed ?? [])
  record(`PR #${impl.pr}`, {
    stage: 'review',
    round,
    findings: findings.map((f, i) => ({ ...f, confirmedByOpus: vo ? byOpus.has(i) : null, confirmedByFable: vf ? byFable.has(i) : null })),
    verifyNotes: { opus: vo?.notes ?? null, fable: vf?.notes ?? null },
  })
  if (!vo && !vf) {
    // 検証が返らなかった（エージェントの失敗）。黙って捨てずに、指摘をすべて直す側に倒す
    log(`PR #${impl.pr}: 指摘の検証が返らなかった。指摘 ${findings.length} 件をすべて直す`)
    return findings
  }
  return findings.filter((f, i) => byOpus.has(i) || byFable.has(i))
}

// 不具合の直しの PR の本文の根の番号と、根の設計の Issue を確かめる（原則 14。#1261）。エージェントは行と一覧を読むだけで、判定は rootLineProblem。
// 通らなければ 1 回だけ本文（と、件数に達した根の設計の Issue）を整えさせて、確かめ直す。通れば null、通らなければ理由を返す
async function checkRootLines(info, impl) {
  // 件数は resume の PR（選択の関門を通らない）でも数える。根の行がない Issue は数えないので、調べない
  const scanStep = info.root == null
    ? 'siblings と rootDesigns は [] にする。'
    : `siblings と rootDesigns には、次のコマンドの出力を、kind が「根」のものは siblings に、「根の設計」のものは rootDesigns に、値を変えずに入れる（出力にないものは足さない）:
\`${rootScanCommand(info.root)}\``
  const read = async () => (await stepRetrying(
    `${REPO} の PR #${impl.pr} の本文の根の行を読む（#1261）。読むだけで、何も書き換えない。
lines には \`gh pr view ${impl.pr} --json body --jq .body | tr -d '\\r' | grep -E '^根(:|：)'\` の出力の行をそのまま入れる（出力がなければ []。自分で行を作らない）。
knownRoots には worktree ${impl.worktree} で \`${ROOT_NUMBERS_COMMAND} < ${ROOTS_FILE}\` の出力の番号を入れる。
${scanStep}`,
    { label: `root-check:${impl.pr}`, phase: 'Review', schema: ROOT_CHECK_SCHEMA, ...M.report },
  )).result
  const facts = await read()
  const problem = rootLineProblem(info, facts)
  if (!problem) return null
  log(`PR #${impl.pr}: ${problem}。1 回だけ整えて確かめ直す`)
  const rootLine = info.root == null
    ? `\`根: <番号>\`（Issue の本文に \`根:\` の行がないので、番号は \`${ROOTS_FILE}\` の表から、この不具合の根に当たるものを選ぶ。当たる根がなければこの行は書かず、表も変えない）`
    : `\`根: ${info.root}\`（Issue の根。違う番号の行は直す）`
  const needsDesign = facts ? rootDesignMissing(info, facts) : info.needsRootDesign
  await step(
    `${REPO} の PR #${impl.pr}（Issue #${info.number}）は、不具合の直しの PR の決まり（原則 14。AGENTS.md の「設計の原則」）を満たしていない: ${problem}。
\`gh pr view ${impl.pr}\` で本文と差分を読み、本文の行の頭から次の 3 行がそろうように直す（\`gh pr edit ${impl.pr} --body-file <ファイル>\`。ほかの部分は変えない）: ${rootLine}、\`守る不変条件: ...\`、\`検査器に足した形: ...\`。${needsDesign ? `開いた根の設計の Issue（本文に行の頭から \`根の設計: ${info.root}\`）がまだなければ（閉じたものは数えない）、作って適切な Epic のサブ Issue にする。` : ''}コード・コミット・push は触らない。`,
    { label: `root-fix:${impl.pr}`, phase: 'Fix', ...M.implementCheck },
  )
  return rootLineProblem(info, await read())
}

// マージの段階で手元で確かめるのは、ワークフローの検査（node --test。1 秒かからない）だけ（#985）。CI は node --test を回さないので、
// 両側が issue-to-pr.js を直した組み合わせの壊れを、main に入れる前にここで止める。ふつうのマージとスタックのマージで同じ文を使う
// スタックでは、一番上の段の木と main の差分（全段の変更）で決める。一つ下の段との差分だと、下の段だけがワークフローを変えた組み合わせで
// 一度も node --test が回らない（stack-sync は node も Gradle も動かさない）
function mergeNodeTestStep(ref, scope = 'この PR') {
  return `取り込みの結果によらず（Already up to date で新しいコミットができなかったときも）、${scope}の差分（\`git diff --name-only origin/${ref}...HEAD\`）に \`.claude/workflows/\` か \`.claude/workflow-tests/\` のファイルがあるときは、worktree の中で \`node --test .claude/workflow-tests/\` を前景で回す（1 秒かからない）。落ちたら push もマージもせず status=needs_human・failedStep=test で、落ちたテストの名前を理由に書く。差分にワークフローがなければ回さない。**\`./gradlew\` は起動しない**（build・GameTest は手元では回さない。先頭のコミットの CI が確かめる。#985）。`
}

// 先頭のコミット（HEAD）を PR に載せる手順（#985）。Already up to date でも、push していないコミットが残っていることがある（前の回の続きなど）。
// push していないコミットの確かめ（unpushedCheckStep）は、この段階の取り込みより前に済ませてある（#1072）
function mergePushStep(pr, branch) {
  return `\`git rev-parse HEAD\` と \`gh pr view ${pr} --json headRefOid\` を比べる。違えば（この回の取り込みのコミットや、手順 1 の確かめを通った、前の回の取り込みの続きのマージのコミットがある）、通常の \`git push origin ${branch}\` で push する（force push はしない）。同じなら push しない。`
}

// 衝突のない自動マージの木と比べるときの注意（#1010・#1072）。detectStack の手順 e と unpushedCheckStep で同じ文を使う
const MERGE_TREE_NOTE = '`git diff-tree --cc` で代えない（片側を丸ごと採った衝突の解消や `git merge -s ours` は、`--cc` では空になって見落とす）。PowerShell では `"<c>^{tree}"` を引用符で囲む。'

// push していないローカルのコミットを 1 つずつ見るループ（#1007・#1072）。Git Bash で流す。外れたコミットごとに `NG <hash> <種類>` を 1 行出す。
// 種類: parents=<n>（親がちょうど 2 つでない）、second-parent（2 つ目の親が取り込み元からも push 済みの先頭からも辿れない）、
// conflict-or-error rc=<n>（merge-tree が 0 以外。1 は衝突の解消を含む、128 などはエラー。どちらも外れ）、tree-differs（衝突はないが木が違う＝余分な編集）。
// 列挙そのもの（`git rev-list`）の失敗（origin/<branch> の remote-tracking ref がない、など）は、先に変数に取って終了コードを見て、
// `NG - list-failed rc=<n>` を 1 行出す（コマンド置換を `for` に直に書くと、失敗が「対象 0 件」に見えて通ってしまう。#1121）。
// テスト（issue-to-pr.test.mjs）が、プロンプトからこのループを取り出して、本物の git の使い捨てのリポジトリで流す
function unpushedCheckLoop(branch, srcRef) {
  return `list=$(git rev-list HEAD ^origin/${branch} ^origin/${srcRef}); rc=$?
if [ $rc -ne 0 ]; then echo "NG - list-failed rc=$rc"; list=; fi
for c in $list; do
  set -- $(git rev-list --parents -n 1 $c)
  if [ $# -ne 3 ]; then echo "NG $c parents=$(($#-1))"; continue; fi
  if ! git merge-base --is-ancestor $3 origin/${srcRef} && ! git merge-base --is-ancestor $3 origin/${branch}; then echo "NG $c second-parent"; continue; fi
  t=$(git merge-tree --write-tree $2 $3 2>/dev/null); rc=$?
  if [ $rc -ne 0 ]; then echo "NG $c conflict-or-error rc=$rc"; continue; fi
  [ "$(printf '%s\\n' "$t" | head -n1)" = "$(git rev-parse "$c^{tree}")" ] || echo "NG $c tree-differs"
done`
}

// push していないローカルのコミットのうち、前の回の取り込みの続きのマージで、中身が衝突のない自動マージと同じものだけを通す確かめ（#1007・#1072）。
// レビューは GitHub 上の差分（`gh pr diff`）しか読まないので、ローカルにしかないコミットはレビューを通っていない。
// `origin/<branch>..HEAD` だけで数えると、push していない取り込みで入った取り込み元の普通のコミットまで数えてしまうので、取り込み元も除く。
// 例外の判定は件名（`Merge ` で始まる、など）でなく親で行い（件名は任意に書ける）、親が同じでも中身に余分な編集や衝突の解消が混ざったものは
// 通さないよう、`git merge-tree --write-tree` の木と比べる（#1072）。
// この確かめは、どの段階でも、その段階が取り込みのマージを作る前に置く（範囲は「この段階を始める前からあった、push していないコミット」）。
// この回に字面で解いた衝突は確かめずに push する（#1033・#1083 からの割り切り。detectStack は、この実行にない段のレビューの後のマージを同じ木で比べる。#1010）
function unpushedCheckStep(branch, srcRef) {
  return `push していないローカルのコミットを確かめる（#1007・#1072。レビューは GitHub 上の差分しか読まないので、ローカルにしかないコミットはレビューを通っていない）。対象は \`git rev-list HEAD ^origin/${branch} ^origin/${srcRef}\` の各コミット \`<c>\` で、通すのは、\`git rev-list --parents -n 1 <c>\` で親がちょうど 2 つ（3 つ以上のマージは不可）、かつ \`git merge-base --is-ancestor <c>^2 origin/${srcRef}\` か \`git merge-base --is-ancestor <c>^2 origin/${branch}\` のどちらかが真（2 つ目の親が取り込み元か、このブランチの push 済みの先頭から辿れる。取り込みの続きのマージ。後者は、push が断られて取り込み直したときの、origin/${branch} を合わせるマージ）、かつ \`git merge-tree --write-tree <c>^1 <c>^2\` の終了コードが 0（1 の衝突も、128 などのエラーも、0 以外はすべて外れ）で、出力の 1 行目（木の hash）が \`git rev-parse "<c>^{tree}"\` と同じ（衝突のない自動マージと中身が同じ。衝突の解消も余分な編集も含まない）ものだけ。${MERGE_TREE_NOTE}件名や作った時刻では決めない。worktree の中で、Git Bash（Bash ツール）で次をそのまま流す（自分で書き換えない）:
\`\`\`bash
${unpushedCheckLoop(branch, srcRef)}
\`\`\`
\`NG\` の行が 1 つでも出たら（ふつうのコミット、取り込み元でないものとのマージ、衝突の解消を含むマージ（\`conflict-or-error rc=1\`）、衝突はないが木が違うマージ（\`tree-differs\`）、エラー）、**push しない**。外れたコミットの説明には、\`NG\` の行（hash と種類）と件名（\`git log -1 --format=%s <c>\`）を書く。
ただし \`NG - list-failed rc=<n>\` は別（コミットの列挙そのものの失敗。origin/${branch} や origin/${srcRef} の remote-tracking ref がない、\`git fetch origin\` の失敗、など）。これは外れたコミットではない（hash がなく、push していないコミットがあるとは限らない）ので、「push していないローカルのコミットがある」とは書かず、件名も調べず、列挙が失敗したこと（rc と、remote-tracking ref の有無）を書く。ref の有無は、\`git rev-parse --verify --quiet origin/${branch}\` と \`git rev-parse --verify --quiet origin/${srcRef}\` を 1 本ずつ流し、それぞれの終了コード（0 ならある）で決める（\`--verify\` は引数を 1 つしか取らず、2 つ渡すと ref があっても \`fatal: Needed a single revision\` で落ちるので、まとめて渡さない）。この行が出たときは、ほかの \`NG\` の行は出ない。**push しない**のは同じ。`
}

// push していないコミットで止まったときに、理由に書く案内（#1007・#1072）。Fable の確かめが「push して進めればよい」と勧めないように事実を書く
// 衝突の解消を含むマージや、前の回の流れ自身が字面で解いて push できなかったマージも、今はここで人に上がる。人を介さずにレビューへ戻す形は #1104
const UNPUSHED_GUIDANCE = 'push するとレビューなしで main に入る。ローカルのコミットは reset・stash・revert で消さない。人が中身を確かめ、残すなら PR のブランチに push してから resume すると、CI とレビューを通ってからマージする（push せずに resume しただけでは、また同じ確かめで止まる）。捨てるかどうかも人が決める'

// マージの段階（ふつうの PR とスタック）の、push していないコミットの確かめと止まり方（#1007・#1072）。failedStep=ci にしない（不安定なテストの回し直しに入る）
function unpushedMergeStop(branch, srcRef) {
  return `${unpushedCheckStep(branch, srcRef)}外れたコミットがあれば、取り込みも push もマージもせず status=needs_human・failedStep=merge で、理由に「レビューを通っていない、push していないローカルのコミットがある（push すると main に入る）」と、外れたコミットの \`NG\` の行（hash と種類）と件名、「${UNPUSHED_GUIDANCE}」を書く（reset・stash・revert で消さない。人が判断する）。\`NG - list-failed rc=<n>\` だけが出たときは、これに当たらない（外れたコミットではなく、列挙の失敗）。取り込みも push もマージもせず status=needs_human・failedStep=merge で、理由に「push していないコミットの確かめで、コミットの列挙に失敗した（rc=<n>。remote-tracking ref がないか fetch の失敗が原因のことが多い）」と書く（UNPUSHED_GUIDANCE は書かない）。`
}

// PR のタイトルの決まり（#1168）。squash マージの件名には PR のタイトルが入る（ふつうのマージの段階は、確かめたタイトルを
// `gh pr merge --squash --subject "<タイトル> (#<pr>)"` で件名に固定する）ので、
// コミットメッセージと同じに英語の命令形にする（AGENTS.md の「Git」）。本文は日本語のまま
const PR_TITLE_RULE = 'PR のタイトルは英語の命令形にする（例: `Add VFS path normalization`。日本語にしない。squash マージの件名がそのまま main の履歴に入るため。本文は日本語）'

// マージの前に PR のタイトルが英語かを確かめ、違えば直す手順（#1168）。prs は PR の番号の配列（スタックは全段）。
// 英語の件名は、その PR の実装のコミットの件名から取る
function prTitleStep(prs) {
  const list = prs.map(n => `#${n}`).join('・')
  return `PR（${list}）のタイトルが英語の命令形かを、それぞれ \`gh pr view <n> --json title --jq .title\` で確かめる（#1168。squash マージの件名になる）。日本語（ひらがな・カタカナ・漢字）を含むか、命令形の英語でなければ、その PR の一番古い実装のコミットの件名（\`git log --format=%s origin/<base>..<ブランチ> | tail -n 1\`。日本語なら、内容を英語の命令形にまとめる）から \`gh pr edit <n> --title "<英語の件名>"\` で直し、取り直して確かめる（PR にコメントはしない）。もう英語なら何もしない`
}

// PR に needs-human が付いていないかを確かめる手順（#1008）。実行の途中（CI 待ち・レビューのあいだ）に人が付けたラベルで止まる。
// 入口（選択の段階・prepareResume）では見ているので、穴は途中で付いたものだけ。読むだけなので、確かめてからマージするまでの数秒の窓は残る
function labelCheckStep(pr, what) {
  return `\`gh pr view ${pr} --json labels --jq '[.labels[].name]'\` で PR のラベルを確かめる。\`needs-human\` が付いていれば（人の回答待ち）、${what}、status=needs_human・failedStep=labeled で、理由に「PR #${pr} に needs-human が付いている（人の回答待ち）」と書いて返す（質問のコメントもラベルの付け外しもしない）`
}

// note は CI の回し直しのあと（#961）の指示。ログの名前は使わない（Gradle を動かさないので）
function mergePrompt(info, impl, note) {
  return `${REPO} の PR #${impl.pr}（ブランチ ${impl.branch}、worktree ${impl.worktree}）をマージする。他の PR のマージとは直列に行っている。${note ? `\n${note}` : ''}
0. ${labelCheckStep(impl.pr, '取り込み・push・マージをせず')}。
1. worktree で \`git fetch origin\` する。main を取り込む前に（この回の取り込みのマージを作る前に）、${unpushedMergeStop(impl.branch, 'main')}外れたコミットがなければ、\`git merge origin/main\` で main を取り込む（rebase と force push はしない）。衝突が字面の解消で済まない（ロジックの判断が要る）なら、\`git merge --abort\` で戻し、マージせず status=needs_human・failedStep=conflict で理由を返す。${mergeNodeTestStep('main')}
2. ${mergePushStep(impl.pr, impl.branch)}
3. \`${ciWatch(impl.pr)}\` で、先頭のコミットの CI がすべて終わって通るのを待つ（pending が残っている間はマージしない。${CI_WATCH_SLICE}）。「通った」は、\`gh pr checks ${impl.pr} --json name,state,bucket\` の全チェックが pass か skipping のとき（必須の \`build\` だけでは決めない）。取り込みが Already up to date で push もせず、先頭のコミットの CI がもう通っていれば、待たずにそのまま手順 4 に進む。通らなければ status=needs_human・failedStep=ci で、落ちたチェックと run の ID を理由に書く。**CI は自分で回し直さない**（\`gh run rerun\` はしない。不安定なテストかどうかは、このスクリプトが別の段階で確かめて、回し直すかを決める）。
   CI の待ちには、下の「CI の待ちの上限」を当てる。待ちをあきらめたら、マージせず status=needs_human・failedStep=ci で、理由に「CI が終わる前に待ちの上限（または接続の失敗）で待つのをやめた」と、まだ終わっていないチェックと run の ID を書く（このスクリプトが別の段階で CI を確かめ直す）。
4. マージの前に \`gh api repos/${REPO}/pulls/${impl.pr} --jq '{base: .base.ref, stack: .stack}'\` を確かめる。stack が null でないか、base が main でなければ（実装の後でスタックに積まれた、など。#936）、\`gh pr merge\` を実行せず status=needs_human・failedStep=merge で「スタックの PR になっている」と返す。続けて、もう 1 回 ${labelCheckStep(impl.pr, 'マージせず')}（手順 3 の CI の待ちの間に付いたもの）。${prTitleStep([impl.pr])}。そのうえで \`gh pr merge ${impl.pr} --squash --delete-branch --subject "<確かめたタイトル> (#${impl.pr})"\` でマージする（件名を固定する。#1168）。「base branch policy prohibits the merge」で断られたら、\`gh pr view ${impl.pr} --json mergeStateStatus,statusCheckRollup\` で理由を確かめ、CI の待ちが理由なら 3 からもう1回やり直す。2回目も断られたら status=needs_human・failedStep=merge で理由を返す。マージできたら status=merged・failedStep=null。

${MAIN_CHECKOUT_RULES}

${ciWaitRules(impl.pr, 'マージせずに返す（手順 3）。')}`
}

// マージの段階。CI の回し直しの間も mergeLock を持ったままにする（main を動かさないため。ほかのマージは待つ）。
// マージの段階は手元で Gradle を動かさない（#985）ので、待たずに返した回・起動の失敗・過負荷の回し直しはない。マージの段階を 1 回呼び、
// その結果が push の後の CI の失敗（failedStep=ci）なら、不安定なテストの回し直し（#961）を 1 回だけ見る
// （CI がまだ終わっていなかった待ちのあとの CI の失敗だけ、確かめをもう 1 回する。回し直しは合わせて 1 回）
async function mergePr(info, impl) {
  await mergeLock.acquire()
  try {
    const res = await mergeOnce(info, impl, null, 'merge')
    if (!res) return { status: 'needs_human', failedStep: null, reason: 'マージの段階が失敗した' }
    if (res.status !== 'needs_human' || res.failedStep !== 'ci') return labeledStop(impl, res)
    return labeledStop(impl, await rerunFlakyCi(info, impl, res))
  } finally {
    mergeLock.release()
  }
}

// PR に needs-human が付いていて止まった（failedStep=labeled。#1008）結果は、新しく聞かない（論点は人が付けたこの PR にある）。
// 回し直しのあとのマージの段階（merge-rerun）で見つけた分も拾うよう、mergePr の最後の結果で変える
function labeledStop(impl, res) {
  if (res?.status !== 'needs_human' || res.failedStep !== 'labeled') return res
  log(`PR #${impl.pr}: マージの直前に needs-human が付いていた。新しく聞かずに止まる`)
  return { ...res, noQuestion: true, pointerPr: impl.pr, reason: `PR #${impl.pr} に needs-human が付いていた（人の回答待ち。実行の途中で付いたもの）ので、マージせずに止まった。新しい質問はしていない。${res.reason ?? '-'}` }
}

// マージの段階の push の後の CI の失敗を、CI の直しの段と同じ条件で不安定なテストか確かめ、そうなら記録して 1 回だけ回し直す（#961）。
// 回し直すかどうか・回数はスクリプトが決める（マージの段階のエージェントは回し直さない）。確かめの段階はコードを変えず、push しない
// （ここで push すると、レビューを通っていないコードがそのままマージされる）。回し直し（rerun）は 1 回だけ。
// CI がまだ終わっていなかった（pending）ときは、待つためにマージの段階を呼び直す。その待ちのあとに CI が落ちたら、
// もう 1 回だけ確かめ直す（待ちは回し直しの回数に数えない。確かめも、マージの段階の呼び直しも、最大 2 回）。
// 回し直したあとも CI が落ちたら、今までどおり needs_human・failedStep=ci で止まる
// stack（stackPlan の結果）があれば、スタックのマージの段階（#974）の CI の失敗として、全段を 1 回の確かめで見る。
// 上限（回し直しは合わせて 1 回、確かめと呼び直しは最大 2 回）は、スタック全体に当てる（段ごとに数えない）
async function rerunFlakyCi(info, impl, res, stack = null) {
  const first = await rerunFlakyOnce(info, impl, res, false, stack)
  if (!first.waitedForCi) return first.result
  // 待ったあとの CI が落ちた（failedStep=ci のまま）。待ちの前には見られなかった落ち方なので、確かめ直す
  log(`PR #${impl.pr}: CI の待ちのあとも CI が通らなかった。不安定なテストかを確かめ直す`)
  return (await rerunFlakyOnce(info, impl, first.result, true, stack)).result
}

// 確かめの結果の run の書き方。スタック（#974）なら、回し直した（pending なら待っている）段ごとに PR と run を並べる
function flakyRuns(f) {
  const want = f.outcome === 'rerun' ? 'rerun' : 'pending'
  const st = Array.isArray(f.stages) ? f.stages.filter(x => x?.ci === want && x.runId != null) : []
  if (!st.length) return `run ${f.runId ?? '-'}`
  return st.map(x => `PR #${x.pr} の run ${x.runId}`).join('・')
}

// 不安定なテストを記録した Issue の書き方（スタックでは段ごとに付きうる。同じテストなら同じ Issue）
function flakyIssues(f) {
  const nums = [...new Set([f.issue, ...(Array.isArray(f.stages) ? f.stages.map(x => x?.issue) : [])].filter(n => n != null))]
  return nums.map(n => `#${n}`).join('・')
}

// 確かめと呼び直しを 1 回。last=true の回は、pending でももう待たない。
// waitedForCi: pending で待ち直した結果、また failedStep=ci で止まった（もう 1 回確かめてよい）とき true
async function rerunFlakyOnce(info, impl, res, last, stack = null) {
  log(`PR #${impl.pr}: ${stack ? 'スタックの' : ''}マージの段階の push の後の CI が通らなかった。不安定なテストかを確かめる`)
  // スタックの段階は stack- を付けた別のラベルにする（ふつうの PR の merge-flaky と数えたものが混ざらないように）
  const kind = `${stack ? 'stack-' : ''}merge-flaky`
  // 確かめの段階は、手元で再現を見るために Gradle を動かしうるので、Gradle を待たずに返した回のやり直し（#904）を残す
  const { result: f, stillPending } = await withGradleWait(
    `PR #${impl.pr} の CI の不安定なテストの確かめ`, info.number, impl.worktree,
    note => step(flakyPrompt(info, impl, res, note, stack), { label: `${kind}${note ? '-wait' : ''}:${impl.pr}`, phase: 'Merge', schema: stack ? FLAKY_STACK_SCHEMA : FLAKY_SCHEMA, ...M.merge }),
    // 回し直した（または CI を待つだけの）回は、コードを変えておらず、ビルドも確かめなくてよい。gradleStillRunning=true が付いても
    // 待つやり直しはしない（CI の直しの rerun と同じ理由。やり直すと Issue と run の回し直しがもう 1 回起きる）。
    // 残った Gradle は、merge-rerun が Gradle を動かさないので、片付け（cleanupWorktree の待ち）が受け止める
    r => (r?.outcome === 'rerun' || r?.outcome === 'pending') ? null : gradlePending(r, r?.summary, false),
  )
  const before = res.reason ?? '-'
  if (!f) return { result: { ...res, reason: `${before}。不安定なテストかの確かめの段階が失敗した（CI は回し直していない）` } }
  if (stillPending) return { result: { ...res, reason: `${before}。${pendingReason('不安定なテストかの確かめの段階', f)}（CI は回し直していない）` } }
  if (f.outcome !== 'rerun' && !(f.outcome === 'pending' && !last)) {
    log(`PR #${impl.pr}: 不安定なテストとは判断しなかった。回し直さない`)
    const why = f.outcome === 'pending' ? `待ったあとも CI が終わっていなかった（${flakyRuns(f)}）` : `不安定なテストとは判断しなかった: ${f.summary ?? '-'}`
    return { result: { ...res, reason: `${before}。${why}（CI は回し直していない）` } }
  }
  const what = f.outcome === 'rerun'
    ? `push の後の CI が PR と関係のない不安定なテスト${flakyIssues(f) ? `（${flakyIssues(f)}）` : ''}で落ちたので、${flakyRuns(f)} の落ちたジョブを 1 回だけ回し直した`
    : `push の後の CI がまだ終わっていなかった（${flakyRuns(f)}）ので、CI を待つためにマージの段階を 1 回だけ呼び直した`
  log(`PR #${impl.pr}: ${what}`)
  // スタックでは、呼び直すのはマージの段階（stack-merge-rerun）だけ。下の段からの取り込み（stack-sync）はやり直さない（push が増えて CI が走り直す）
  const r = await mergeOnce(info, impl, rerunNote(f, stack), 'merge-rerun', stack)
  const prefix = `${before}。${what}`
  if (!r) return { result: { ...res, retried: true, reason: `${prefix}。回し直しのあとのマージの段階が失敗した` } }
  const result = { ...r, retried: true, reason: r.status === 'merged' ? prefix : `${prefix}。回し直しのあとの理由: ${r.reason ?? '-'}` }
  const waitedForCi = f.outcome === 'pending' && r.status === 'needs_human' && r.failedStep === 'ci'
  return { result, waitedForCi }
}

// 不安定なテストかを確かめる段階（merge-flaky）の指示（#961）。条件と記録・回し直しの手順は、CI の直しの段と同じ文（FLAKY_*）を使う
// stack があれば、スタックのマージの段階（stack-merge-flaky。#974）の指示にする（stackFlakyPrompt）
function flakyPrompt(info, impl, res, waitNote, stack = null) {
  const kind = `${stack ? 'stack-' : ''}merge-flaky${waitNote ? '-wait' : ''}`
  const tail = `手元で再現するかを確かめるために Gradle を動かすときは、worktree の中で動かし、次の決まりに従う（動かさずに判断できるなら、動かさなくてよい）。
${gradleRules(info.number, kind)}`
  if (stack) return stackFlakyPrompt(info, impl, res, waitNote, stack, tail)
  return `${REPO} の PR #${impl.pr}（ブランチ ${impl.branch}、worktree ${impl.worktree}）のマージの段階で、main を取り込んだ先頭のコミットの CI が通らず、マージせずに止まった（理由: ${res.reason ?? '-'}）。マージの段階のエージェントは CI を回し直さない。ここで、CI の直しの段と同じ条件で不安定なテストかを確かめ、そうなら記録して 1 回だけ回し直す。**コードは直さず、コミットも push もしない**（マージの段階で push すると、レビューを通っていないコードがそのままマージされる。PR の変更が原因なら outcome=not_flaky で返す）。${waitNote ? `\n${waitNote}` : ''}
1. \`gh pr view ${impl.pr} --json headRefOid,mergeable,statusCheckRollup\` で先頭のコミットと check を取り、headSha に入れる。\`mergeable\` が CONFLICTING なら、回し直さずに outcome=not_flaky で返す（summary に main との衝突と書く）。
2. 先頭のコミットの run を \`gh run list --commit <headRefOid> --json databaseId,status,conclusion,attempt,headSha,workflowName\` で引く。headSha が先頭のコミットと同じ run だけを扱う（前のコミットの落ちた run を回し直しても意味がない）。queued・in_progress・pending の check が残っていれば、回し直さずに outcome=pending で返す（runId に待っている run）。先頭のコミットの run が 1 つもない、または落ちた run が cancel されたもの（conclusion が cancelled）なら、不安定なテストとは別なので outcome=not_flaky で返し、summary に書く。
3. 落ちた run（conclusion が failure）について、${ciReportsStep(info.number)}試行の番号は \`gh run view <run-id> --json attempt\` で取る。
4. ${FLAKY_CRITERIA}と判断したときは、${FLAKY_RECORD_AND_RERUN}。\`gh run rerun\` は 1 回だけ実行する。そのうえで outcome=rerun で返す（issue に Issue の番号、runId に回し直した run の ID）。
5. それ以外（PR の変更が原因、原因が分からない、など）は、回し直さずに outcome=not_flaky で返し、summary に理由を書く。
${tail}`
}

// スタックのマージの段階の確かめ（#974）。全段を 1 回で見て、CI が落ちた段がすべて不安定なテストのときだけ、その全部を 1 回ずつ回し直す
// （一部の段だけを回し直しても、残りの段の失敗でまた止まるだけなので）。run は段ごとの先頭のコミットで引く（一番上の段の木の HEAD では
// 下の段の run が見つからない）。「PR が触っていない所」は、その段の base との差分でなく main からその段までの累積の差分で比べる
// （上の段の CI は下の段の変更も含んで回る）。条件と記録・回し直しの手順は、ふつうの PR と同じ文（FLAKY_*）を使う
function stackFlakyPrompt(info, impl, res, waitNote, plan, tail) {
  const list = plan.members.map((m, i) => `${i + 1} 段目 PR #${m.pr}（ブランチ ${m.branch}、base ${i === 0 ? 'main' : plan.members[i - 1].branch}）`).join('、')
  const bt = '`'
  return `${REPO} の${stackLabel(plan)}のマージの段階（一番上の段 PR #${impl.pr}、ブランチ ${impl.branch}、worktree ${impl.worktree}）で、どれかの段の先頭のコミットの CI が通らず、マージせずに止まった（理由: ${res.reason ?? '-'}）。マージの段階のエージェントは CI を回し直さない。ここで、CI の直しの段と同じ条件で不安定なテストかを全段について確かめ、そうなら記録して 1 回だけ回し直す。**コードは直さず、コミットも push もしない**（マージの段階で push すると、レビューを通っていないコードがスタックごとマージされる。PR の変更が原因なら outcome=not_flaky で返す）。${bt}gh pr merge${bt}・${bt}gh stack merge${bt} などのマージもしない。${waitNote ? `\n${waitNote}` : ''}
段（下から）: ${list}。stages には全段を下の段から順に入れる（pr・headSha・runId・ci・issue）。
1. 全段について、それぞれ ${bt}gh pr view <n> --json headRefOid,mergeable,statusCheckRollup${bt} で先頭のコミットと check を取り、その段の headSha に入れる（一番上の段 PR #${impl.pr} のものは、返す値の headSha にも入れる）。どれかの段の ${bt}mergeable${bt} が CONFLICTING なら（一番下の段は main と、上の段は一つ下の段のブランチと）、どの段も回し直さずに outcome=not_flaky で返す（summary に衝突した段を書く）。
2. 各段の先頭のコミットの run を、**その段の** headRefOid で ${bt}gh run list --commit <その段の headRefOid> --json databaseId,status,conclusion,attempt,headSha,workflowName${bt} と引く（一番上の段の worktree の HEAD で全段を引かない）。headSha がその段の先頭のコミットと同じ run だけを扱う（前のコミットの落ちた run を回し直しても意味がない）。全チェックが pass か skipping の段は ci=passed。どれかの段に queued・in_progress・pending の check が残っていれば、どの段も回し直さずに outcome=pending で返す（その段を ci=pending にし、runId に待っている run）。CI が落ちた段（ci=failed）に、先頭のコミットの run が 1 つもない、または落ちた run が cancel されたもの（conclusion が cancelled）なら、不安定なテストとは別なので outcome=not_flaky で返し、summary に書く。
3. CI が落ちた段の落ちた run（conclusion が failure）について、それぞれ ${ciReportsStep(info.number)}試行の番号は ${bt}gh run view <run-id> --json attempt${bt} で取る。
4. 判断は落ちた段ごとに行う。「PR が触っていない所」は、その段の base との差分ではなく、main からその段までの累積の差分（${bt}git diff --name-only origin/main...origin/<その段のブランチ>${bt}）と比べる（上の段の CI は下の段の変更も含んで回るので、その段だけの差分で比べると、下の段の変更が原因の失敗を「触っていない」と取り違える）。CI が落ちた段が**すべて**、${FLAKY_CRITERIA}と判断したときだけ、落ちた段ごとに次を行う: ${FLAKY_RECORD_AND_RERUN}。コメントする PR は、その run が落ちた段の PR。同じテストが 2 つの段で落ちたなら、記録の Issue は 1 つにする（2 つ目の段では、その Issue にコメントして同じ番号を使う）。${bt}gh run rerun${bt} は落ちた run ごとに 1 回だけ実行する。そのうえで outcome=rerun で返す（回し直した段は ci=rerun・runId に回し直した run・issue に記録した Issue の番号。返す値の issue と runId には、そのうちの 1 つ）。
5. 1 段でも、PR の変更（累積の差分）が原因か、原因が分からないなら、どの段も回し直さずに outcome=not_flaky で返し、summary に段ごとの理由を書く（一部の段だけを回し直しても、残りの段の失敗でまた止まる）。
「手元で繰り返しても再現しない」は、**落ちた段の先頭のコミット（その段の headSha）の木**で確かめる（その段の CI が回したのと同じコード）。一番上の段 PR #${impl.pr} の失敗なら、worktree ${impl.worktree} をそのまま使う（HEAD がその段の headSha と同じことを ${bt}git rev-parse HEAD${bt} で確かめる）。下の段の失敗を ${impl.worktree} で確かめない（一番上の段の木には上の段の変更も入っているので、その段の CI とは違うコードで判断することになる）。下の段の失敗を手元で確かめるときは、一番上の段の worktree の HEAD もブランチも変えずに、${bt}git worktree add --detach <リポジトリのルート>/.worktrees/stack-flaky-pr-<その段の PR> <その段の headSha>${bt} で別の作業場所を作り（もうあれば、${bt}git -C <そこ> rev-parse HEAD${bt} がその headSha のときだけ使い、違えば ${bt}git worktree remove${bt} してから作り直す）、そこで Gradle を動かす（下の決まりの「worktree」は、この作業場所に読み替える。ログの名前の内容にその段の PR の番号を入れる）。その Gradle の ${bt}.exit${bt} を読んだあとで ${bt}git worktree remove <そこ>${bt} で片付ける（Gradle の終わりを待てずに gradleStillRunning=true で返すときは片付けない）。手元で確かめずに判断できるなら、作らなくてよい。summary に、どの段をどの木（コミット）で確かめたかを書く。
${tail}`
}

// 不安定なテストの回し直しのあとに、マージの段階をもう 1 回呼ぶときの指示（#961）。マージの段階は Gradle を動かさない（#985）ので、
// 前は要った「同じ先頭のコミットなら build と GameTest を飛ばす」「確かめの段階が残した Gradle を待つ」の手順はない
// stack（#974）があれば、段ごとの先頭のコミットと run を並べ、回し直した段の次の試行を待つよう書く
function rerunNote(f, stack = null) {
  const issues = flakyIssues(f)
  const did = f.outcome === 'rerun'
    ? `PR と関係のない不安定なテスト${issues ? `（Issue ${issues}）` : ''}と判断して、${flakyRuns(f)} の落ちたジョブを回し直した`
    : `CI がまだ終わっていなかったと判断した（${flakyRuns(f)}。回し直してはいない）`
  if (stack) {
    const st = Array.isArray(f.stages) ? f.stages : []
    const rows = stack.members.map(m => {
      const x = st.find(y => y?.pr === m.pr)
      const what = !x ? '状態は不明' : x.ci === 'rerun' ? `run ${x.runId ?? '-'} を回し直した` : x.ci === 'pending' ? `run ${x.runId ?? '-'} がまだ終わっていなかった` : x.ci === 'passed' ? 'CI は通っていた' : `CI が落ちていた（run ${x.runId ?? '-'}）`
      return `PR #${m.pr}（先頭のコミット ${x?.headSha ?? '-'}）: ${what}`
    }).join('、')
    return `**CI の回し直しのあとのやり直し（#961・#974）**: 前回のスタックのマージの段階では、どれかの段の先頭のコミットの CI が通らなかった。不安定なテストかを確かめる段階が、${did}（${f.summary ?? '-'}）。段ごとの状態: ${rows}。次を守って、手順 1 からもう 1 回だけやり直す:
1. 手順 1 の取り込みは「Already up to date」でよい（一番上の段の先頭のコミット${f.headSha ? `は ${f.headSha} のまま` : 'が変わっていない'}なら、手順 2 で push するものもない）。下の段からの取り込みはやり直さない（この段階の前に済んでいる）。
2. 手順 3 では全段の CI を確かめる。回し直した段は、同じ run の次の試行が終わるまで待つ。まだ終わっていなかった段は、その run が終わるまで待つ。もう通っている段は待たない。**自分では \`gh run rerun\` しない。今回もどれかの段の CI が通らなければ、回し直さずに status=needs_human・failedStep=ci で返す。**`
  }
  return `**CI の回し直しのあとのやり直し（#961）**: 前回のマージの段階では、push の後の先頭のコミットの CI が通らなかった。不安定なテストかを確かめる段階が、${did}（${f.summary ?? '-'}）。次を守って、手順 1 からもう 1 回だけやり直す:
1. 手順 1 の取り込みは「Already up to date」でよい（先頭のコミット${f.headSha ? `は ${f.headSha} のまま` : 'が変わっていない'}なら、手順 2 で push するものもない）。
2. 手順 3 では、回し直した CI（同じ run の次の試行。main を取り込んで push したなら新しい run）が終わるまで待つ。**自分では \`gh run rerun\` しない。今回も CI が通らなければ、回し直さずに status=needs_human・failedStep=ci で返す。**`
}

// マージの段階を 1 回呼ぶ（#985。Gradle を動かさないので、待たずに返した回のやり直しはない）。結果を返さなければ null。
// stack があれば、スタックのマージ（#936）の指示で呼び、段階の名前（ラベル）に stack- を付ける
function mergeOnce(info, impl, stageNote, stage, stack = null) {
  const name = `${stack ? 'stack-' : ''}${stage}`
  return step(
    stack ? stackMergePrompt(info, impl, stageNote, stack) : mergePrompt(info, impl, stageNote),
    { label: `${name}:${impl.pr}`, phase: 'Merge', schema: MERGE_SCHEMA, ...M.merge },
  )
}

// ---- Stacked PRs（#936） ----
// スタック（gh stack）の PR は、1 つの単位としてマージする（PR #924 へのオーナーの回答）:
// 下の段から順に取り込み（一番下は main、上の段は一つ下の段のブランチ。通常の push だけ。手元で Gradle は動かさない。#985）→
// 全段の先頭のコミットの CI → `gh stack merge <一番上> --yes --squash`。ツールの権限の判定で拒否されたら、確かめを済ませたうえで
// 「スタックごとマージしてよいか」を 1 回だけ聞く（回避の手段は使わない）。人への新しい質問は、スタックにつき 1 つまで。
// どれかの段（一番上の段も。#1008）の論点（needs-human）がもう聞かれているなら、新しく聞かず、その PR を指す短い報告だけを付ける（needs-human は付けない。付けると、人が論点の PR のラベルだけを外して resume したとき、案内のラベルで止まって互いを指し合う）。
// 段の担当: 一番上の段の Issue の流れがまとめてマージする。下の段の Issue の流れは、上の段がこの実行の中にあれば、その結果（done）を待つ。
// 待つ前に slots と area のロックを放す（上の段がそれを取れずに詰まらないように）。上の段は下の段の「マージしてよい」（readySignals）を、
// mergeLock の外で待つ（下の段は、マージの段階に入る前に、それを出す）

// Issue の番号 → 「マージしてよいところまで進んだか」（{ ready, reason }）。どの道でも 1 回は解決する（実行の部分が最後に解決する）
const readySignals = new Map()
// PR の番号 → { info, impl }（この実行で流している PR）
const prImpl = new Map()
// Issue の番号 → info（この実行で流している Issue）
const infoByNumber = new Map()
// Issue の番号 → その流れが登録した PR の番号（prIssue の逆引き。流れが slots と area のロックを取って PR を登録するまでは載らない）
const issuePr = new Map()
// resume で渡された PR の番号 ⇄ Issue の番号（流れが PR を登録する前から、この実行の PR と分かるように。起動のときに入れる）
const resumePrs = new Map()
const resumePrOf = new Map()

function issueOfBranch(branch) {
  const m = /^issue-(\d+)-/.exec(branch ?? '')
  return m ? Number(m[1]) : null
}

// スタックの段 PR を担当している、この実行の Issue の流れ（なければ null。#936）。
// 流れが PR を登録する（prIssue・prImpl に入れる）のは、slots と area のロックを取ったあとなので、登録だけを頼りにすると、
// ロック待ち・依存待ち・実装中の流れを「この実行にない」と取り違える（同じ area の 3 段以上や、window が埋まっているとき。同じ area でも 2 段までは同時に動く。#986）。
// 登録済み → resume で渡された PR → まだ PR を登録していない流れのブランチ名（issue-<番号>-）の順に見る。
// 同じ Issue がもう別の PR を登録している（1 つの Issue を複数の PR に分けた形）なら、その段はこの実行の流れの PR ではない
function flowOfPr(pr, branch) {
  if (prIssue.has(pr)) return prIssue.get(pr)
  if (resumePrs.has(pr)) return resumePrs.get(pr)
  const n = issueOfBranch(branch)
  if (n == null || !infoByNumber.has(n) || issuePr.has(n) || resumePrOf.has(n)) return null
  return n
}

// Issue a が Issue b に（推移的に）依存しているか。依存先の流れが終わるまで a は始まらない（runIssue の依存の待ち）
function dependsOn(a, b, seen = new Set()) {
  if (seen.has(a)) return false
  seen.add(a)
  const deps = infoByNumber.get(a)?.openDeps ?? []
  return deps.includes(b) || deps.some(d => dependsOn(d, b, seen))
}

// スタックの中で、この実行の段の Issue どうしが（推移的に）依存しているか（#936）。どの向きでも互いに待つ形になる:
// 下の段の流れは一番上の段の done を待ち、一番上の段は下の段の readySignals を待ち、依存を書いた流れは依存先の done を待ってから始まる
// （例: 下から X・A・B で A が「依存: #X」なら、X は B を、B は A を、A は X を待つ）。当たった組 { a, b }（a が b に依存）を返す。なければ null
function stackDepPair(plan) {
  const flows = [...new Set(plan.members.filter(m => m.inRun).map(m => m.flow))]
  for (const a of flows) for (const b of flows) if (a !== b && dependsOn(a, b)) return { a, b }
  return null
}

// 読むだけの段階で、PR がスタックに属するかと、全段の状態を取る。gh stack view はローカルで追跡しているスタックしか見えないので使わない
// レビューの記録（#1010）は、件名・作った時刻（committedDate）・コメントの時刻（createdAt）でなく、コメントに書いた先頭のコミットからの
// コミットの親と木で確かめる。材料を集めさせ、判定はスクリプト（reviewedFromEvidence）が行う
function detectStack(pr, label) {
  return stepRetrying(
    `${REPO} の PR #${pr} が Stacked PRs（GitHub のスタック）に属するかを調べる（#936）。コード・作業ツリー・ブランチ・index は変更せず（checkout・merge・reset・commit・push はしない。手順 4 の \`git fetch\` で remote-tracking の参照を更新するのと、\`git merge-tree --write-tree\` がオブジェクトを書くのだけはよい）、Issue・PR にも書き込まない。
1. \`gh api repos/${REPO}/pulls/${pr} --jq '{base: .base.ref, stack: .stack}'\` を読む。baseRef に base を入れる。stack が null なら、stackNumber=null・members=[] で返す（base が main でなくても、スタックでなければ members は空）。
2. stack があれば stackNumber に \`.stack.number\` を入れ、\`gh api repos/${REPO}/stacks/<stack の number>\` の \`pull_requests[]\` を読む（下の段から順）。\`gh stack view\` は使わない（ローカルで追跡しているスタックしか見えない）。
3. 各段について \`gh pr view <n> --json number,state,isDraft,labels,headRefName,baseRefName,headRefOid,baseRefOid,comments\` を読み、members に下から順に入れる（position は 1 から。needsHuman は needs-human ラベルが付いているか。headSha は headRefOid）。
4. レビューの記録（#1010）: PR #${pr} より下の段（position が小さい段）だけ、材料を review に入れる。PR #${pr} とそれより上の段は review=null・reviewed=false にする。材料は確かめたとおりに入れ、確かめられない欄は false か null にする（推測で埋めない。判定はスクリプトも材料から行う）。コミットの件名・\`committedDate\`・コメントの \`createdAt\` は判定に使わない（件名は任意に書け、作った時刻は push した時刻ではない）。
   a. \`comments\` のうち、投稿者の \`authorAssociation\` が OWNER・MEMBER・COLLABORATOR で、本文が「## 自動レビューの結果」で始まる最後のコメントを選ぶ。commentFound（見つけたか）、commentUrl、conclusionOk（本文に「結論: マージ可能」があるか）、reviewedSha（本文の「先頭のコミット: \`<sha>\`」の 40 桁の 16 進。その行がない・「不明」・40 桁でないなら null。ほかの所から補わない）を入れる。コメントがないか reviewedSha が null なら、b 以降は確かめずに objectsPresent=false・reviewedIsAncestor=false・laterCount=null・laterCommits=[] にする。
   b. headRefOid・baseRefOid に、手順 3 の \`headRefOid\`・\`baseRefOid\` を入れる（\`origin/<ブランチ>\` の名前で比べない。fetch が古いとずれる）。
   c. リポジトリのルートで \`git fetch origin <その段の headRefName> <その段の baseRefName>\` する（remote-tracking の参照を更新するだけ）。ほかの流れが同時に fetch して \`cannot lock ref\` などで落ちたら、1 回だけやり直す。\`git cat-file -e "<sha>^{commit}"\` で reviewedSha・headRefOid・baseRefOid の 3 つのコミットが手元にあるかを確かめ、objectsPresent に入れる。false なら、d 以降は確かめずに reviewedIsAncestor=false・laterCount=null・laterCommits=[] にする。
   d. reviewedIsAncestor: \`git merge-base --is-ancestor <reviewedSha> <headRefOid>\` の終了コードが 0 か。
   e. レビューの後のコミット: \`git rev-list <headRefOid> ^<reviewedSha> ^<baseRefOid>\`（base から辿れるもの＝取り込んだ main や下の段のコミットは除く。\`<reviewedSha>..<headRefOid>\` で数えない。base の分が混ざる）。laterCount に \`git rev-list --count <headRefOid> ^<reviewedSha> ^<baseRefOid>\`、laterCommits にそのコミットを全部、1 つずつ入れる（省かない。数が laterCount と合わないと通らない）。各コミット \`<c>\` について:
      - sha、parentCount（\`git rev-list --parents -n 1 <c>\` の親の数）、secondParent（2 つ目の親の 40 桁。親が 1 つなら null）
      - secondParentInBase: 親が 2 つ以上のとき \`git merge-base --is-ancestor <c>^2 <baseRefOid>\` の終了コードが 0 か（親が 1 つなら false）
      - mergeTreeClean・mergeTreeMatches: 親がちょうど 2 つのときだけ \`git merge-tree --write-tree <c>^1 <c>^2\` を実行する。終了コードが 0（衝突なし）なら mergeTreeClean=true で、そのときの出力の 1 行目（木の hash）が \`git rev-parse "<c>^{tree}"\` と同じなら mergeTreeMatches=true。終了コードが 1（衝突）か、親が 2 つでないなら、両方 false。${MERGE_TREE_NOTE}
   f. reviewed は、a で conclusionOk=true・reviewedSha がある、c・d が真、e のコミットがどれも親がちょうど 2 つで、2 つ目の親が base から辿れる（か e のコミットの 1 つ）、mergeTreeClean・mergeTreeMatches がどちらも true（衝突の解消も余分な変更も含まない取り込みのマージ）のときだけ true。どれかが欠けたら false。`,
    { label, phase: 'Merge', schema: STACK_SCHEMA, ...M.select },
  ).then(x => x.result)
}

// 下の段のレビューの記録の材料（detectStack の手順 4）から、レビュー済みかを決める（#1010）。エージェントの reviewed とは AND を取る。
// 通すのは、最後の「## 自動レビューの結果」が「マージ可能」で、そこに書かれた先頭のコミットが今の head の祖先で、その後の
// （base から辿れない）コミットがどれも、衝突のない自動マージと木が同じ 2 親のマージ（取り込み）だけのとき。材料が欠けたら通さない。
// 2 つ目の親は、base から辿れるか、同じ集合の中（push が断られて origin/<branch> を合わせ直したマージ）なら通す。
// 集合を「head から辿れて、レビューした先頭からも base からも辿れないもの」にしているので、どのコミットも中身は
// 「レビューした木と base の自動マージ」の積み重ねになる。返り値は { ok, why }（why は通さなかった理由。人への質問の文に載せる）
function reviewedFromEvidence(m) {
  const e = m?.review
  if (m?.reviewed !== true) return { ok: false, why: '判定の段階が reviewed=false を返した' }
  if (!e || typeof e !== 'object') return { ok: false, why: '判定の材料（review）がない' }
  if (e.commentFound !== true) return { ok: false, why: '「## 自動レビューの結果」のコメントがない' }
  if (e.conclusionOk !== true) return { ok: false, why: '最後の「## 自動レビューの結果」の結論が「マージ可能」でない' }
  const reviewedSha = sha40(e.reviewedSha)
  if (!reviewedSha) return { ok: false, why: '最後の「## 自動レビューの結果」に、レビューした先頭のコミットが書かれていない（古い形式か「不明」）' }
  const head = sha40(e.headRefOid)
  const base = sha40(e.baseRefOid)
  if (!head || !base) return { ok: false, why: 'head か base のコミットを読めなかった' }
  if (sha40(m.headSha) !== head) return { ok: false, why: `判定の材料の head（${head}）が段の先頭のコミット（${m.headSha ?? '-'}）と違う` }
  if (e.objectsPresent !== true) return { ok: false, why: 'コミットが手元になく、確かめられなかった' }
  if (e.reviewedIsAncestor !== true) return { ok: false, why: `レビューした先頭のコミット ${reviewedSha} が、今の head の祖先でない` }
  const later = Array.isArray(e.laterCommits) ? e.laterCommits : null
  if (!later || !Number.isInteger(e.laterCount) || later.length !== e.laterCount) {
    return { ok: false, why: `レビューの後のコミットの数（${e.laterCount ?? '-'}）と、材料に載ったコミットの数（${later ? later.length : '-'}）が合わない` }
  }
  const shas = new Set(later.map(c => sha40(c?.sha)))
  if (shas.has(null) || shas.size !== later.length) return { ok: false, why: 'レビューの後のコミットの hash が読めない（か重なっている）' }
  for (const c of later) {
    const sha = sha40(c.sha)
    if (c.parentCount !== 2) return { ok: false, why: `レビューの後のコミット ${sha} が、取り込みのマージ（親が 2 つ）でない（親 ${c.parentCount ?? '-'} 個）` }
    const second = sha40(c.secondParent)
    if (!second || !(c.secondParentInBase === true || shas.has(second))) return { ok: false, why: `レビューの後のマージ ${sha} の 2 つ目の親が、base から辿れない` }
    if (c.mergeTreeClean !== true || c.mergeTreeMatches !== true) return { ok: false, why: `レビューの後のマージ ${sha} が、衝突の解消か余分な変更を含む（衝突のない自動マージと木が違う）` }
  }
  return { ok: true, why: null }
}

// 判定の結果を、この実行の情報と合わせる。ok=false はスタックとして扱えない（理由を reason に）
function stackPlan(st, selfPr) {
  const members = [...(st.members ?? [])]
    .sort((a, b) => a.position - b.position)
    .map(m => {
      const flow = flowOfPr(m.pr, m.branch)
      // レビューの記録はエージェントの申告だけで決めず、材料から決め直す（#1010）
      const rv = reviewedFromEvidence(m)
      // flow: この段を担当する、この実行の Issue の流れ（なければ null）。issue: ブランチ名などから分かる Issue（この実行にないものも）
      return { ...m, reviewed: rv.ok, reviewedWhy: rv.why, flow, issue: flow ?? issueOfBranch(m.branch), inRun: flow != null }
    })
  // 理由の文は人への質問と Fable の確かめの前提になるので、当たった形ごとに事実どおりに書く（#936）
  if (st.stackNumber == null && st.baseRef && st.baseRef !== 'main') {
    return { ok: false, members, reason: `PR #${selfPr} の base が main でない（${st.baseRef}）のに、GitHub のスタックに属していない。base を別の PR のブランチに向けただけの PR は、スタックとして扱えない（AGENTS.md。\`gh pr merge\` すると、main ではなく base のブランチに squash され、Issue も閉じない）。\`gh stack link <下の PR の番号> ${selfPr}\` でスタックにするか、base を main に向け直してから続ける` }
  }
  if (st.stackNumber == null) {
    return { ok: false, members, reason: `PR #${selfPr} は、取り直したときには GitHub のスタックに属していなかった（base は ${st.baseRef ?? '不明'}）。スタックから外された（\`gh stack unstack\` など）か、判定の段階の読み違いなので、スタックとしては扱わない。ふつうの PR としてマージするなら、resume でもう 1 回流す` }
  }
  if (!members.length) {
    return { ok: false, members, reason: `PR #${selfPr} はスタック #${st.stackNumber} に属しているが、判定の段階がスタックの段の一覧（\`gh api repos/${REPO}/stacks/${st.stackNumber}\` の \`pull_requests\`）を読めなかった（members が空）。段が分からないので、スタックとしてもふつうの PR としてもマージしない` }
  }
  const idx = members.findIndex(m => m.pr === selfPr)
  if (idx < 0) return { ok: false, members, reason: `スタック #${st.stackNumber} の段の一覧に PR #${selfPr} がない` }
  return { ok: true, number: st.stackNumber, members, self: members[idx], top: members[members.length - 1], isTop: idx === members.length - 1, lowers: members.slice(0, -1) }
}

function stackLabel(plan) {
  return `スタック #${plan.number}（下から ${plan.members.map(m => `PR #${m.pr}`).join(' → ')}）`
}

// PR に短い報告を付ける（論点の置き場所の案内や、まとめてマージした報告）。needs-human は付けない:
// 案内のためだけに付けると、人が論点の PR のラベルだけを外して resume したとき、案内のラベルを「人の回答待ち」と取り違えて止まる
// （互いを指し合って進まない）。ラベルは、本当に人へ質問した PR（論点の PR）にだけ付く。重ねても害の小さい段階なので、呼び直す
async function stackNote(pr, body) {
  const { result } = await stepRetrying(
    `${REPO} の PR #${pr} に、次の内容を日本語のコメントで投稿する（\`gh pr comment ${pr} --body-file <ファイル>\`）。見出しは「## スタックの状態」。内容は書き換えずにそのまま載せる。ラベルは付けない（\`needs-human\` を付けたり外したりしない）。\n\n${body}`,
    { label: `stack-note:${pr}`, phase: 'Report', ...M.report },
    `投稿の前に \`gh pr view ${pr} --json comments\` で確かめ、見出しが「## スタックの状態」で同じ内容のコメントがもう付いていれば、投稿しない。`,
  )
  return result
}

// スタックの 1 段に下の段（一番下なら main）を取り込んで push する指示。Gradle は動かさない（確かめは一番上の段の木で 1 回）
function stackSyncPrompt(plan, i) {
  const m = plan.members[i]
  const src = i === 0 ? 'main' : plan.members[i - 1].branch
  const known = prImpl.get(m.pr)?.impl.worktree
  // この実行にない段の作業場所。ブランチ名の Issue がこの実行の Issue と同じ（1 つの Issue を複数の PR に分けた形。上の段の worktree が
  // `.worktrees/issue-<番号>` にある）か、この実行で流している Issue なら、`.worktrees/issue-<番号>` は別のブランチ（この実行の流れ）のものなので使わず、
  // PR の番号の場所にする（別のブランチを開いた worktree でブランチを切り替えると、その流れの前提が崩れる）
  const shared = m.issue != null && (infoByNumber.has(m.issue) || [...prImpl.values()].some(x => x.info.number === m.issue))
  const dir = m.issue != null && !shared ? `.worktrees/issue-${m.issue}` : `.worktrees/stack-pr-${m.pr}`
  const prDir = `.worktrees/stack-pr-${m.pr}`
  const where = known
    ? `worktree ${known} で作業する。`
    : `作業場所: このブランチをもうチェックアウトしている worktree があれば（\`git worktree list --porcelain\` の \`branch refs/heads/${m.branch}\`）、そこで作業する（同じブランチは 2 つの worktree で開けない）。なければリポジトリのルートで \`git worktree add ${dir} ${m.branch}\`（ローカルにブランチがなければ \`git worktree add -b ${m.branch} ${dir} origin/${m.branch}\`）で作る。${dir !== prDir ? `\`${dir}\` がもうあって、ほかのブランチを開いた worktree なら、それは別の流れのものなので触らず、ブランチも切り替えず、\`${prDir}\` に同じ手順で作る。` : ''}${m.issue != null && !shared ? worktreeCheck(m.issue) : ''}`
  return `${REPO} の${stackLabel(plan)}の ${i + 1}/${plan.members.length} 段目、PR #${m.pr}（ブランチ ${m.branch}）に、\`origin/${src}\` を取り込んで push する（#936。取り込みは下の段から順に行い、この段階はスクリプトが段ごとに呼ぶ）。**Gradle は動かさない**（確かめは、全段の取り込みのあとの各段の先頭のコミットの CI が行う。#985）。${where}
1. \`git status --porcelain\` で作業ツリーが汚れていたら（コミットしていない変更がある）、何もせず outcome=failed・pushed=false で、summary に残っているファイルを書く。reset・stash・checkout で消さない。
2. \`git fetch origin\` する。手順 3 の取り込みより前に（ここで合わせるマージを作る前に）、${unpushedCheckStep(m.branch, src)}外れたコミットがあれば、取り込みもせず outcome=failed・pushed=false・unpushedCommits=true で、summary に「レビューを通っていない、push していないローカルのコミット（push すると main に入る）」と、外れたコミットの \`NG\` の行（hash と種類）と件名を書く（reset・stash・revert で消さない。人が判断する）。\`NG - list-failed rc=<n>\` だけが出たときは、外れたコミットではなく列挙の失敗なので、取り込みもせず outcome=failed・pushed=false・**unpushedCommits=false**（省略でもよい）で、summary に「push していないコミットの確かめで、コミットの列挙に失敗した（rc=<n>）」を書く。外れたコミットがなければ、ローカルのブランチが \`origin/${m.branch}\` より遅れていれば \`git merge --ff-only origin/${m.branch}\`、分かれていれば \`git merge origin/${m.branch}\` で合わせる（push していない取り込みの続きは捨てない。reset しない）。
3. \`git merge origin/${src}\` する。rebase はしない。衝突が字面の解消で済む（両方の変更を残せば済む、など）なら解いてコミットする。ロジックの判断が要るなら \`git merge --abort\` で戻し、push せず outcome=conflict・pushed=false で、summary に衝突したファイルと判断が要る理由を書く。
4. push するもの（取り込みのコミットや、手順 2 の確かめで残った、前の回の取り込みの続きのマージのコミット）があれば、通常の \`git push origin ${m.branch}\` で push し、outcome=merged・pushed=true。なければ何もせず outcome=up_to_date・pushed=false。push が non-fast-forward で断られたら、\`git fetch origin\` して \`git merge origin/${m.branch}\` してから 1 回だけ push し直す。それでも断られたら outcome=failed。
5. headSha に \`git rev-parse HEAD\`、worktree に作業した worktree の絶対パスを入れる。
**force push はしない**（\`--force\`・\`--force-with-lease\` を付けない）。\`gh stack sync\`・\`gh stack rebase\`・\`gh stack push\`・\`gh stack submit\` は force-with-lease で push するので使わない。`
}

// スタックのマージの段階の指示。取り込み（stack-sync）は済んでいる。一番上の段の木で取り込みを確かめ、全段の CI を待ち、gh stack merge でまとめてマージする。
// 手元で Gradle は動かさない（#985。確かめは全段の先頭のコミットの CI）
function stackMergePrompt(info, impl, note, plan) {
  const belowRef = plan.lowers.length ? plan.lowers[plan.lowers.length - 1].branch : 'main'
  const prs = plan.members.map(m => `#${m.pr}`).join('・')
  const cmd = `gh stack merge ${impl.pr} --yes --squash`
  return `${REPO} の${stackLabel(plan)}を、一番上の段 PR #${impl.pr}（ブランチ ${impl.branch}、worktree ${impl.worktree}）の木で取り込みを確かめ、全段の CI を待ってから、スタックごとマージする（#936）。他の PR のマージとは直列に行っている。下の段から順の取り込み（一番下の段は main、上の段は一つ下の段のブランチ）は、この段階の前に済ませて push してある。${note ? `\n${note}` : ''}
1. worktree で \`git fetch origin\` する。取り込む前に（ここで取り込みのマージを作る前に）、${unpushedMergeStop(impl.branch, belowRef)}外れたコミットがなければ、\`git merge origin/${belowRef}\` する（ふつうは Already up to date）。${belowRef === 'main' ? '' : 'main は直接取り込まない（下の段を通して入っている）。'}rebase と force push はしない。\`gh stack sync\`・\`gh stack rebase\`・\`gh stack push\`・\`gh stack submit\` は force-with-lease で push するので使わない。衝突が字面の解消で済まないなら、\`git merge --abort\` で戻し、マージせず status=needs_human・failedStep=conflict で理由を返す。${mergeNodeTestStep('main', 'スタック全体')}
2. ${mergePushStep(impl.pr, impl.branch)}
3. 全段の PR（${prs}）について、それぞれ \`${ciWatch('<n>')}\` で、先頭のコミットの CI がすべて終わって通るのを待つ（${CI_WATCH_SLICE}下の段に push すると下の段の CI、上の段に push すると上の段の CI が走る。どの段も、pending が残っている間はマージしない。「通った」は、\`gh pr checks <n> --json name,state,bucket\` の全チェックが pass か skipping のとき）。もう通っている段は待たなくてよい。どれかが通らなければ status=needs_human・failedStep=ci で、PR の番号・落ちたチェック・run の ID を理由に書く。**CI は自分で回し直さない**（\`gh run rerun\` はしない）。
   CI の待ちには、下の「CI の待ちの上限」を当てる（\`<n>\` は各段の PR の番号。上限は全段を合わせて測る）。待ちをあきらめたら、マージせず status=needs_human・failedStep=ci で、理由に「CI が終わる前に待ちの上限（または接続の失敗）で待つのをやめた」と、まだ終わっていない PR・チェック・run の ID を書く。
4. 実行の前に、${prTitleStep(plan.members.map(m => m.pr))}（\`gh stack merge\` は件名を指定できないので、全段のタイトルを先に直す）。続けて、全段（${prs}）について \`gh pr view <n> --json labels --jq '[.labels[].name]'\` でラベルを確かめる（手順 3 の CI の待ちの間に人が付けたもの。#1008）。どれかの段に \`needs-human\` が付いていれば（人の回答待ち）、マージせず、status=needs_human・failedStep=labeled・labeledPr=<付いていた段のうち一番下の段の PR の番号> で、理由に付いていた段の PR の番号を書いて返す（質問のコメントもラベルの付け外しもしない）。
   付いていなければ、\`${cmd}\` を 1 回だけ実行する（\`--squash\` は必ず付ける。\`--yes\` だけだと前回の方式でマージする）。**\`gh pr merge\`、\`gh api\` の \`PUT .../pulls/<n>/merge\`・\`merge-async\` など、別の口では試さない**（スタックの PR は \`gh pr merge\` では入らず、別の口で通すのは権限の判定の回避になる）。下の段だけの部分マージ（\`gh stack merge <下の段>\`）もしない。
   - ツールの権限の判定で拒否された（コマンドが実行されなかった）ら、ほかの手段を試さず、status=needs_human・failedStep=merge・stackMergeOutcome=permission_denied で返す。reason には、確かめた事実（この木の先頭のコミット、各段の CI の run の ID と結果）を書く。
   - GitHub が断ったら（rebase が要る、チェックが終わっていない、など）、メッセージを確かめる。CI の待ちが理由なら 3 からもう 1 回だけやり直す。それ以外（rebase が要る、など）は、rebase も force push もせず、status=needs_human・failedStep=merge・stackMergeOutcome=github_rejected で、メッセージを理由に書く。
   - 通ったら、マージは非同期なので、全段（${prs}）の \`gh pr view <n> --json state,mergeCommit\` が MERGED になるまで、最大 10 分、\`gh pr checks ${impl.pr} --watch --interval 30\` を挟むなどで間を空けて取り直す。全段が MERGED なら status=merged・failedStep=null・stackMergeOutcome=merged。ならなければ status=needs_human・failedStep=merge・stackMergeOutcome=github_rejected で、各段の状態を理由に書く。

${MAIN_CHECKOUT_RULES}

${ciWaitRules('<n>', 'マージせずに返す（手順 3）。')}

返す値の stackMergeOutcome: 手順 4 の \`${cmd}\` の結果。実行しなかったら（ラベルで止まったときも）null。labeledPr: failedStep=labeled のときだけ番号、それ以外は null。`
}

// スタックの上の段がまとめてマージするのを待つ（下の段の Issue の流れ）。上の段がこの実行にないなら、下の段だけではマージしない
async function waitStackTop(info, plan) {
  const label = stackLabel(plan)
  // 上の段を担当する流れ。上の段の流れがまだ PR を登録していなくても（ロック待ち・依存待ち）、この実行の流れとして見つかる（flowOfPr）
  const topIssue = plan.top.flow
  const command = `\`gh stack merge ${plan.top.pr} --yes --squash\``
  if (topIssue == null || !done.has(topIssue)) {
    log(`PR #${plan.self.pr}: ${label}の下の段。上の段 PR #${plan.top.pr} はこの実行にないので、この PR だけではマージしない`)
    return { status: 'stack_lower', noQuestion: true, pointerPr: null, reason: `${label}の下の段（${plan.self.position}/${plan.members.length}）。上の段 PR #${plan.top.pr} と一緒に、上の段の流れ（issue-to-pr の resume など）で ${command} によりまとめてマージする。この PR だけではマージしない（部分マージのあとは、上の段に rebase が要る）` }
  }
  // 上の段の Issue がこの Issue に依存していると、上の段はこの Issue の終わりを待つので、ここで上の段を待つと互いに待って詰まる
  // （依存を書いた Issue の流れは、依存先の done を待ってから始まるので、上の段の PR がまだ登録されていない間にここへ来る）
  // 3 段以上では、中の段どうしの依存でも詰まる（stackDepPair）。上の段の流れは同じ組を見て止まり、人に聞く（mergeStackTop）
  const pair = stackDepPair(plan)
  if (pair) {
    if (pair.a === topIssue && pair.b === info.number) {
      log(`PR #${plan.self.pr}: 上の段の Issue #${topIssue} がこの Issue に依存しているので、上の段を待たない`)
      return { status: 'stack_lower', noQuestion: true, pointerPr: null, reason: `${label}の下の段。上の段の Issue #${topIssue} が「依存: #${info.number}」でこの Issue の終わりを待つため、この実行ではスタックをマージしない。上の段を resume で流すと、まとめてマージする` }
    }
    log(`PR #${plan.self.pr}: ${label}の段の Issue #${pair.a} が Issue #${pair.b} に依存しているので、上の段を待たない`)
    return { status: 'stack_lower', noQuestion: true, pointerPr: null, reason: `${label}の下の段。スタックの段の Issue #${pair.a} が「依存: #${pair.b}」で Issue #${pair.b} の終わりを待つため、段どうしが互いに待つ形になる。この実行ではスタックをマージしない（上の段の流れが、依存の向きとスタックの積み方の食い違いとして聞く）` }
  }
  log(`PR #${plan.self.pr}: ${label}の下の段。上の段 PR #${plan.top.pr}（Issue #${topIssue}）の流れがまとめてマージするのを待つ`)
  const t = await done.get(topIssue).promise
  if (t?.status === 'merged') {
    return { status: 'merged', retried: true, reason: `${label}を、上の段 PR #${plan.top.pr} の流れで ${command} によりまとめてマージした` }
  }
  const why = t?.mergeReason ?? t?.reason ?? t?.status ?? '-'
  // 論点を指すのは、上の段の流れが本当に人に聞いた（question）か、論点の置き場所を示した（stackPointer）ときだけ。
  // 上の段が質問なしで終わった（依存が閉じていない blocked、failed、例外、skipped など）なら、ここで聞く（指すだけだと、どの PR にも論点が残らない）
  const where = t?.stackPointer ?? (t?.question ? plan.top.pr : null)
  if (where == null) {
    log(`PR #${plan.self.pr}: 上の段 PR #${plan.top.pr} の流れは、質問を残さずに終わった（${t?.status ?? '-'}）。この PR で聞く`)
    return { status: 'needs_human', failedStep: 'merge', reason: `${label}は、上の段 PR #${plan.top.pr}（Issue #${topIssue}）の流れでマージしなかった（${t?.status ?? '-'}: ${why}）。上の段の流れは人への質問を残していないので、スタックの論点としてこの PR で聞く。この PR だけではマージしない（部分マージのあとは、上の段に rebase が要る）` }
  }
  return { status: 'needs_human', failedStep: 'merge', noQuestion: true, pointerPr: where, reason: `${label}は、上の段 PR #${plan.top.pr} の流れでマージしなかった（${why}）。論点は PR #${where} で扱う` }
}

// スタックの一番上の段の流れが、スタックごとマージする
async function mergeStackTop(info, impl, plan) {
  const label = stackLabel(plan)
  // a. この実行で流している下の段が、マージしてよいところまで進むのを待つ（mergeLock の外で待つ。下の段は mergeLock を取らずに知らせる）
  // 下の段の流れが PR をまだ登録していなくても（ロック待ち・実装中）、この実行の流れとして待つ（flowOfPr）。待たずに進むと、
  // その段のレビューと直しを待たずに、確かめている最中の worktree へ取り込みを入れ、一緒にマージしてしまう
  // 段の Issue どうしが依存していると（下の段が一番上の段に、3 段以上なら中の段が別の段に）、依存を書いた流れは依存先の終わりを待って始まらず、
  // 下の段は一番上の段を、一番上の段は下の段の知らせを待つので、互いに待って詰まる（実行全体が返らない）。待たずに止まって聞く
  const pair = stackDepPair(plan)
  if (pair) {
    const prOf = n => plan.members.find(m => m.flow === n)?.pr
    log(`PR #${impl.pr}: ${label}の段の Issue #${pair.a}（PR #${prOf(pair.a)}）が Issue #${pair.b}（PR #${prOf(pair.b)}）に依存している。互いに待つので、スタックはマージしない`)
    const who = pair.b === info.number ? `下の段 PR #${prOf(pair.a)} の Issue #${pair.a} が「依存: #${info.number}」でこの Issue の終わりを待つため、下の段の流れが始まらず` : `段 PR #${prOf(pair.a)} の Issue #${pair.a} が「依存: #${pair.b}」で段 PR #${prOf(pair.b)} の Issue #${pair.b} の終わりを待つため、段の流れどうしが`
    return { status: 'needs_human', failedStep: 'merge', reason: `${label}の${who}、互いに待つ。依存の向きとスタックの積み方が合っていない。スタックは確かめもマージもしていない` }
  }
  for (const m of plan.lowers.filter(m => m.inRun)) {
    const sig = readySignals.get(m.flow)
    const r = sig ? await sig.promise : { ready: false, reason: '知らせの置き場所がない' }
    if (!r.ready) {
      // 論点を指すのは、下の段の流れが本当に人に聞いた（question）か、論点の置き場所を示したときだけ。下の段の流れは、知らせを出したあとは
      // 上の段を待たずに終わる（マージの段階に入らない）ので、その結果を待っても詰まらない
      const lr = await done.get(m.flow)?.promise
      const where = lr?.stackPointer ?? (lr?.question ? m.pr : null)
      log(`PR #${impl.pr}: ${label}の下の段 PR #${m.pr} がマージしてよいところまで進まなかった。スタックはマージしない`)
      if (where == null) {
        return { status: 'needs_human', failedStep: 'merge', reason: `${label}の下の段 PR #${m.pr}（Issue #${m.flow}）が、マージしてよいところまで進まなかった（${r.reason ?? '-'}。下の段の流れの結果: ${lr?.status ?? '-'}: ${lr?.reason ?? lr?.mergeReason ?? '-'}）。下の段の流れは人への質問を残していないので、スタックの論点としてこの PR で聞く。スタックは確かめもマージもしていない` }
      }
      return { status: 'needs_human', failedStep: 'merge', noQuestion: true, pointerPr: where, reason: `${label}の下の段 PR #${m.pr} が、マージしてよいところまで進まなかった（${r.reason ?? '-'}）。論点は PR #${where} で扱う。スタックは確かめもマージもしていない` }
    }
  }
  await mergeLock.acquire()
  try {
    // b. マージの直前に、全段の状態を取り直す（実装の後で積まれた・外された、どれかの段（一番上の段も。#1008）に人の論点が付いた、など）
    const st = await detectStack(impl.pr, `stack-check:${impl.pr}`)
    if (!st) return { status: 'needs_human', failedStep: 'merge', reason: `${label}: マージの直前にスタックの状態を取り直せなかった（読むだけの段階が結果を返さなかった）。確かめもマージもしていない` }
    const now = stackPlan(st, impl.pr)
    const same = now.ok && now.members.map(m => m.pr).join(',') === plan.members.map(m => m.pr).join(',')
    if (!same || !now.isTop) {
      return { status: 'needs_human', failedStep: 'merge', reason: `${label}: マージの直前に取り直したスタックの形が変わっていた（${now.ok ? `今は下から ${now.members.map(m => `PR #${m.pr}`).join(' → ')}` : now.reason}）。確かめもマージもしていない` }
    }
    // 止まる論点を、取り込み・確かめより先に集める（答えで下の段のコードが変わると、確かめが無駄になる。#924 の轍）
    const broken = now.members.filter(m => m.state !== 'OPEN' || m.draft)
    if (broken.length) {
      return { status: 'needs_human', failedStep: 'merge', reason: `${label}: ${broken.map(m => `PR #${m.pr} が ${m.state !== 'OPEN' ? m.state : 'draft'}`).join('、')}。スタックの一部だけがマージ・クローズされた形は、残りに rebase（force push）が要るので、自動では進めない。確かめもマージもしていない` }
    }
    // どの段（一番上の段 = この流れの PR も）に付いていても止まる（#1008）。論点は付いている段のうち一番下の段に置く
    const waiting = now.members.filter(m => m.needsHuman)
    if (waiting.length) {
      log(`PR #${impl.pr}: ${label}の ${waiting.map(m => `PR #${m.pr}`).join('・')} に needs-human が付いている。取り込みも確かめもせずに止まる`)
      return { status: 'needs_human', failedStep: 'merge', noQuestion: true, pointerPr: waiting[0].pr, reason: `${label}の段 ${waiting.map(m => `PR #${m.pr}`).join('・')} に needs-human が付いている（人の回答待ち）。スタックはまとめてマージするので、スタックの論点として PR #${waiting[0].pr} の回答を待つ。取り込み・確かめ・マージはしていない` }
    }
    // この実行にない下の段は、このフローのレビュー（AGENTS.md の開発フローの 5）を通ったものだけ、一緒にマージする。
    // 一番上の段のレビューは base が下の段のブランチの差分なので、下の段のコードは見ない。通っていない段は、別の流れ
    // （その PR の issue-to-pr の resume）でレビューしてから、まとめてマージする。新しい論点なので、一番上の段で 1 回だけ聞く
    const unreviewed = now.lowers.filter(m => !m.inRun && !m.reviewed)
    if (unreviewed.length) {
      const whys = unreviewed.map(m => `PR #${m.pr}: ${m.reviewedWhy ?? '-'}`).join('。')
      log(`PR #${impl.pr}: ${label}の下の段 ${unreviewed.map(m => `PR #${m.pr}`).join('・')} は、この実行にないうえに、自動レビューを通った記録がない（${whys}）。取り込みも確かめもせずに止まる`)
      return { status: 'needs_human', failedStep: 'merge', reason: `${label}の下の段 ${unreviewed.map(m => `PR #${m.pr}`).join('・')} は、この実行の流れではなく、自動レビュー（issue-to-pr のレビュー。最後のコメント「## 自動レビューの結果」の結論が「マージ可能」で、そこに書かれた先頭のコミットから後が、衝突の解消も余分な変更も含まない取り込みのマージだけのもの。#1010）を通った記録もない（${whys}）。取り込みのマージでも、衝突を解いたもの（この流れの取り込みが字面で解いたものも）は、レビューを通っていない変更として数える。一番上の段のレビューは下の段の差分を見ないので、このままスタックごとマージすると、下の段がレビューなしで main に入る。取り込み・確かめ・マージはしていない。進め方は次のどちらか（どちらも、この PR の needs-human を外してから）:
(a) レビューしてから続ける: issue-to-pr の resume で、下の段の PR を 1 つずつ、上の段とは別の起動で流す（resume には 1 つの Issue につき PR を 1 つだけ渡す。同じ Issue の PR を 2 つ渡すと、どちらも流さない）。下の段の流れは、レビューを通ると「## 自動レビューの結果」（結論: マージ可能）を付け、上の段がその実行にないので、その段だけではマージせずに終わる。そのあと一番上の段 PR #${impl.pr} を resume すると、スタックごとマージする。
(b) レビューなしでマージしてよい: 人がそのまま \`gh stack merge ${impl.pr} --yes --squash\` を実行する。この流れには、レビューの記録のない段を一緒にマージする道はない（一番上の段だけを resume しても、同じところで止まる）` }
    }
    // c. 下の段から順に取り込んで push する（段ごとに 1 回ずつ。順はこのループで決める）
    const synced = []
    const syncedWorktrees = {}
    for (let i = 0; i < now.members.length; i++) {
      const m = now.members[i]
      const s = await step(stackSyncPrompt(now, i), { label: `stack-sync:${m.pr}`, phase: 'Merge', schema: STACK_SYNC_SCHEMA, ...M.merge })
      if (s && s.outcome === 'failed' && s.unpushedCommits === true) {
        // 取り込みの失敗と読み違えないように、別の文にする（#1007）。push して進めればよい、と読まれないよう事実を書く
        const done_ = synced.length ? `（${synced.join('、')} は取り込んで push 済み）` : ''
        return { status: 'needs_human', failedStep: 'merge', reason: `${label}: ${i + 1} 段目 PR #${m.pr}（ブランチ ${m.branch}）の作業場所（${s.worktree ?? '-'}）に、レビューを通っていない、push していないローカルのコミットがある（取り込みの続きのマージでないか、取り込みのマージでも衝突の解消や余分な編集を含み、衝突のない自動マージと木が違う。#1072）。push・取り込み・確かめ・マージはしていない${done_}。${UNPUSHED_GUIDANCE}。${m.inRun ? '' : 'この段はこの実行の流れにないので、push したあとは、その段を先に resume してレビューを通してから、一番上の段を resume する。'}詳細: ${s.summary}` }
      }
      if (!s || s.outcome === 'conflict' || s.outcome === 'failed') {
        const why = !s ? '取り込みの段階が結果を返さなかった' : s.outcome === 'conflict' ? `字面で解けない衝突: ${s.summary}` : s.summary
        const done_ = synced.length ? `（${synced.join('、')} は取り込んで push 済み）` : ''
        return { status: 'needs_human', failedStep: 'conflict', reason: `${label}: ${i + 1} 段目 PR #${m.pr} に ${i === 0 ? 'main' : now.members[i - 1].branch} を取り込めなかった（${why}）${done_}。確かめもマージもしていない` }
      }
      synced.push(`PR #${m.pr}（${s.outcome === 'merged' ? '取り込んで push' : '取り込むものなし'}）`)
      // 実際に作業した場所。この実行にない下の段の片付けは、決め打ちの名前でなく、これを使う（runStack）
      if (s.worktree) syncedWorktrees[m.pr] = s.worktree
    }
    log(`PR #${impl.pr}: ${label}の取り込みが済んだ（${synced.join('、')}）。全段の CI を待ってマージする`)
    // d. 一番上の段の木で取り込みを確かめ、全段の CI を待ち、gh stack merge する（手元で Gradle は動かさない。#985）。
    // 全段の CI のどれかが落ちたら（failedStep=ci）、ふつうの PR と同じ上限で、全段を 1 回の確かめで見て、不安定なテストなら
    // 落ちた段の run を回し直し、スタックのマージの段階だけを呼び直す（#974。回し直しはスタック全体で 1 回。mergeLock は持ったまま）。
    // 呼び直しの結果にも、下の分岐（labeled・merged・permission_denied・github_rejected）をそのまま当てる
    const first = await mergeOnce(info, impl, null, 'merge', now)
    const flaky = first?.status === 'needs_human' && first.failedStep === 'ci'
    const res = (flaky ? await rerunFlakyCi(info, impl, first, now) : first) ?? { status: 'needs_human', failedStep: null, reason: 'スタックのマージの段階が失敗した' }
    const prefix = `${label}: 下の段から順に取り込んだ（${synced.join('、')}）。`
    if (res.status === 'needs_human' && res.failedStep === 'labeled') {
      // CI の待ちの間に人がどれかの段に needs-human を付けた（#1008）。新しく聞かず、付いた段（分からなければ一番上の段）を指す
      const pointerPr = now.members.some(m => m.pr === res.labeledPr) ? res.labeledPr : impl.pr
      log(`PR #${impl.pr}: ${label}の \`gh stack merge\` の直前に needs-human が付いていた。新しく聞かずに止まる`)
      return { ...res, syncedWorktrees, noQuestion: true, pointerPr, reason: `${prefix}全段の CI は待ったが、\`gh stack merge\` の直前に needs-human が付いていた（人の回答待ち。論点は PR #${pointerPr}）ので、マージしていない。新しい質問はしていない。${res.reason ?? '-'}` }
    }
    if (res.status === 'merged') return { ...res, syncedWorktrees, retried: true, reason: `${prefix}${flaky ? `${res.reason ?? '-'}。` : ''}全段の CI を確かめ、\`gh stack merge ${impl.pr} --yes --squash\` でまとめてマージした` }
    if (res.stackMergeOutcome === 'permission_denied') {
      return {
        ...res,
        reason: `${prefix}確かめ（全段の CI）は済んだが、\`gh stack merge ${impl.pr} --yes --squash\` がツールの権限の判定で拒否された（ほかの口での回避はしていない）。スタックごとマージしてよいか判断してほしい。よければ、人がそのまま \`gh stack merge ${impl.pr} --yes --squash\` を実行する（\`.claude/settings.json\` で許可するかも人が決める）。確かめた事実: ${res.reason ?? '-'}`,
        escalateContext: `スタックのマージの段階（${label}）。確かめは済んだが、\`gh stack merge\` がツールの権限の判定で拒否された。回避の手段（\`gh api\` の merge-async や \`PUT /pulls/<n>/merge\` など）は使わない。設定（\`.claude/settings.json\`）は人が変える（Issue #936）。エージェントが直せる問題ではない`,
      }
    }
    return { ...res, reason: `${prefix}${res.stackMergeOutcome === 'github_rejected' ? 'GitHub が `gh stack merge` を断った（rebase・force push はしていない）。' : ''}${res.reason ?? '-'}` }
  } finally {
    mergeLock.release()
  }
}

// スタックに属する PR（か、base が main でない PR）のマージと報告。runIssue がロックを放してから呼ぶ
async function runStack(info, d) {
  const { impl, ci, rounds, ready, unverified, unpushed, stack: st } = d
  const plan = stackPlan(st, impl.pr)
  let merge
  if (!plan.ok) merge = { status: 'needs_human', failedStep: 'merge', reason: plan.reason }
  else if (!plan.isTop) merge = await waitStackTop(info, plan)
  else merge = await mergeStackTop(info, impl, plan)
  const question = await report(info, { impl, ci, rounds, merge, ready, unverified, unpushed, escalateContext: merge.escalateContext })
  const merged = merge.status === 'merged'
  // 人に聞いた（か、論点を別の PR に置いた）場所。下の段の Issue の流れは、これを見て案内を付ける
  const pointer = merged ? null : (merge.pointerPr ?? (question ? impl.pr : null))
  if (plan.ok && plan.isTop) {
    // この実行で流していない下の段は、上の段の流れが報告と片付けをする（この実行で流している段は、それぞれの流れが行う）
    for (const m of plan.lowers.filter(m => !m.inRun)) {
      if (merged) {
        // 片付けるのは、取り込みの段階が実際に作業した場所（stack-sync の worktree）。決め打ちの名前にしない（#936）
        const kept = await cleanupStackLower(m, merge.syncedWorktrees?.[m.pr])
        await stackNote(m.pr, `${stackLabel(plan)}を、上の段 PR #${impl.pr} の流れで \`gh stack merge ${impl.pr} --yes --squash\` によりまとめてマージした。${kept ? `\n\nworktree: ${kept}` : ''}`)
      } else if (pointer != null && pointer !== m.pr) {
        await stackNote(m.pr, `${stackLabel(plan)}はマージしていない。論点は PR #${pointer} で扱う（上の段をマージすると下の段も一緒に入るので、スタック全体で 1 つの論点にまとめている）。この PR には needs-human を付けていない。回答と \`needs-human\` を外す操作は PR #${pointer} だけでよい。理由: ${merge.reason ?? '-'}`)
      }
    }
  }
  const { remaining, fixedUnreviewed } = lastFindings(rounds)
  return {
    issue: info.number,
    status: merged ? 'merged' : merge.status === 'stack_lower' ? 'ready' : 'needs_human',
    pr: impl.pr,
    summary: impl.summary,
    ciPassed: ci?.passed ?? null,
    reviewRounds: rounds.length,
    remainingFindings: remaining,
    fixedUnreviewedFindings: fixedUnreviewed,
    mergeReason: merge.reason ?? null,
    question,
    stack: plan.ok ? { number: plan.number, prs: plan.members.map(m => m.pr), position: plan.self.position } : null,
    stackPointer: pointer,
  }
}

// この実行にない下の段の worktree を、stack-sync が返した実際の場所で片付ける（#936）。片付けたら null、残したら理由の文を返す。
// 片付けるのは `.worktrees/issue-<番号>`・`.worktrees/stack-pr-<PR>` の形のものだけ（それ以外は人の作業場所かもしれない）で、
// この実行の流れの worktree（ブランチ名の Issue が同じ段が、その流れの場所を使った場合など）は、その流れが片付けるので触らない
const STACK_WORKTREE_RE = /[\\/]\.worktrees[\\/](issue-\d+|stack-pr-\d+)[\\/]?$/
const normPath = p => String(p).replace(/\\/g, '/').replace(/\/+$/, '').toLowerCase()
async function cleanupStackLower(m, worktree) {
  if (!worktree) return '片付けなかった（取り込みの段階が worktree の場所を返さなかった）'
  const dirName = STACK_WORKTREE_RE.exec(worktree)?.[1]
  if (!dirName) return `片付けなかった（${worktree} は \`.worktrees/issue-<番号>\`・\`.worktrees/stack-pr-<PR>\` の形ではない）`
  if ([...prImpl.values()].some(x => normPath(x.impl.worktree) === normPath(worktree))) return null
  const own = dirName.startsWith('stack-pr-')
  const cleanup = await cleanupWorktree(
    { number: own ? m.pr : Number(dirName.slice('issue-'.length)) },
    { pr: m.pr, worktree, dirName, ...(own ? { logsDir: `.worktrees/.logs/${dirName}` } : {}) },
  )
  log(`PR #${m.pr}: この実行にない下の段の worktree の片付け（${worktree}）: ${cleanup ? (cleanup.removed ? '消した' : `残した（${cleanup.note}）`) : '片付けの段階が失敗した'}`)
  return cleanup?.removed ? null : `片付けなかった（${worktree}。${cleanup ? cleanup.note : '片付けの段階が失敗した'}）`
}

// 最後のラウンドの指摘を、直せなかったもの（remaining）と、直して push したがレビューし直していないもの（fixedUnreviewed）に分ける。
// 最後の直しのあとは、CI が通れば確認のレビューを回す（#1204）ので、その結果の指摘は remaining になる。fixedUnreviewed が残るのは、
// 最後の直しのあとに確認のレビューが回らなかったとき（CI が通らなかったなど）だけ。直したかどうかは修正のエージェントの申告（pushed）で分ける
function lastFindings(rounds) {
  const last = rounds.length ? rounds[rounds.length - 1] : null
  if (!last) return { all: [], remaining: [], fixedUnreviewed: [] }
  return last.fixed
    ? { all: last.confirmed, remaining: [], fixedUnreviewed: last.confirmed }
    : { all: last.confirmed, remaining: last.confirmed, fixedUnreviewed: [] }
}

// マージ済みの PR の worktree を片付ける（#855）。そこで動いている Gradle・GameTest のサーバーが終わってから消す。
// 終わる前に git worktree remove --force を実行すると、.gradle のロックで途中で止まり、.git だけ消えた壊れたディレクトリが残る
// impl.dirName・impl.logsDir は、Issue の番号の名前でない worktree（この実行にないスタックの下の段の `stack-pr-<PR>`。#936）のときだけ付く
function cleanupWorktree(info, impl) {
  // resume で `.worktrees/stack-pr-<PR>` を使った流れ（1 つの Issue を分けたスタックの段。prepareResume）は、その名前で java を探す
  const dirName = impl.dirName ?? STACK_WORKTREE_RE.exec(impl.worktree ?? '')?.[1] ?? `issue-${info.number}`
  const logs = impl.logsDir ?? `.worktrees/.logs/issue-${info.number}`
  return step(
    `${REPO} の PR #${impl.pr} はマージ済み。worktree ${impl.worktree} を片付ける。リポジトリのルートで作業する。
1. その worktree の Gradle と GameTest のサーバーが終わっているのを確かめる。最大 15 分待つ。${WAIT_HOW}終わったとみなすのは、次をすべて満たすとき:
   - \`${logs}/\` の \`.log\` のうち、\`-latest.log\` で終わらないものすべてに、同じ名前の \`.exit\` がある（Gradle が終わった）。
   - コマンドラインに worktree のパス（\`.worktrees/${dirName}\`）を含む java のプロセスがない。番号が前方一致する別の worktree（例: ${dirName}0 や ${dirName}4）のものを数えないよう、番号の後ろに数字が続かないものだけを数える（PowerShell の \`${worktreeJavaQuery(info.number, dirName)}\`。\`/\`・\`\\\` のどちらの書き方でも当たる）。
   - ただし \`.exit\` のない \`.log\` でも、上の java のプロセスがなく、そのログの最終更新から ${STALE_LOG_MINUTES} 分以上たっていれば、終わった（ジョブが殺されて \`.exit\` を書けなかった）とみなす。最終更新との差は \`date +%s\` と \`stat -c %Y <ログ>\` で測る。そうみなしたログの名前は note に書く。
   15 分たっても終わらなければ、消さずに removed=false で、残っているもの（ログの名前・プロセスの ID とコマンドラインの先頭）を note に書いて返す。プロセスは殺さない。\`./gradlew --stop\` は使わない（ほかの worktree のビルドまで止まる）。
2. 終わっていたら \`git worktree remove --force ${impl.worktree}\` を実行する。
3. 失敗したら、\`git worktree list --porcelain\` に載っているかを確かめる。登録が外れてディレクトリだけ残った（消えかけ）なら、\`${impl.worktree}.stale\`（もうあれば \`.stale2\`、\`.stale3\`…）に名前を変え、\`git worktree prune\` する。名前を変えられなければそのまま残す。どちらも removed=false で、残したディレクトリと理由を note に書く。
\`${logs}/\` のログは消さない。`,
    { label: `cleanup:${impl.pr}`, phase: 'Report', schema: CLEANUP_SCHEMA, ...M.report },
  )
}

// PR に結果をまとめる。自動でマージできなかったときは質問を返す。
// worktree はマージ済みのときだけ片付ける（needs_human や merge: false のときは、resume で続けるために残す。#855）
async function report(info, r) {
  const { remaining, fixedUnreviewed } = lastFindings(r.rounds)
  const ciState = !r.ci ? 'CI の確認に失敗' : r.ci.passed ? 'CI 通過' : `CI 失敗（${r.ci.failingChecks.join(', ')}）`
  // レビューと CI が見た先頭のコミット（#1010）。最後に CI が通った先頭（CI 待ちがチェックの前後で同じと確かめた値）だけを書く。
  // 投稿のときに読むと、その間に上の段の取り込み（stack-sync。字面で解いた衝突を含みうる）や人の push が入った先頭まで「レビュー済み」になる
  // 最後のラウンドの指摘を直して push したとき（fixedUnreviewed）の先頭は、その直しをレビューし直していないので「不明」にする
  // （書くと、後の下の段の判定が、レビューしていない直しのコミットまでレビュー済みとして通す）
  const reviewedHead = (r.ci?.passed && !fixedUnreviewed.length && sha40(r.ci.headSha)) || '不明'
  const ready = r.ready
  const merged = r.merge?.status === 'merged'
  const mergeState = r.merge
    ? (merged ? `マージ済み${r.merge.retried ? `（${r.merge.reason}）` : ''}` : `マージせず（${r.merge.reason}）`)
    : MERGE ? 'マージせず（確認が必要）' : 'マージは人が行う（merge: false）'
  let cleanup = null
  if (merged) {
    cleanup = await cleanupWorktree(info, r.impl)
    log(`PR #${r.impl.pr}: worktree の片付け: ${cleanup ? (cleanup.removed ? '消した' : `残した（${cleanup.note}）`) : '片付けの段階が失敗した'}`)
  }
  const cleanupState = merged
    ? (cleanup ? (cleanup.removed ? '片付けた' : `片付けなかった（${cleanup.note}）`) : '片付けの段階が失敗した（worktree が残っている）')
    : `残した（${r.impl.worktree}。続きの作業に使う）`
  // 結果を返さなかったら 1 回だけ呼び直す（#953）。呼び直しでは、同じ見出しのコメントがもう付いていれば投稿しない
  const stalledHere = stalls.filter(x => x.issue === info.number || (x.pr != null && x.pr === r.impl.pr))
  await stepRetrying(
    `${REPO} の PR #${r.impl.pr} に、自動レビューの結果を日本語のコメントで投稿する（\`gh pr comment ${r.impl.pr} --body-file <ファイル>\`）。見出しは「## 自動レビューの結果」。内容（「先頭のコミット」の行は下の値をそのまま書く。投稿するときの \`headRefOid\` を読んで書き直さない。#1010）:
- 先頭のコミット: \`${reviewedHead}\`
- CI: ${ciState}
- レビューの回数: ${r.rounds.length}
- 最後のレビューで残った指摘（直せなかったもの）: ${remaining.length ? remaining.map(f => `[${f.severity}] ${f.file}:${f.line ?? '-'} ${f.problem}`).join(' / ') : 'なし'}
- 最後のレビューの指摘で、直して push したがレビューし直していないもの: ${fixedUnreviewed.length ? fixedUnreviewed.map(f => `[${f.severity}] ${f.file}:${f.line ?? '-'} ${f.problem}`).join(' / ') : 'なし'}
- 結論: ${ready ? 'マージ可能' : '人の確認が必要'}
- マージ: ${mergeState}
- worktree: ${cleanupState}
- 結果を返さなかった段階（#953）: ${stalledHere.length ? stalledHere.map(stallText).join(' / ') : 'なし'}
- ログ: リポジトリのルートの \`.worktrees/.logs/issue-${info.number}/\`
worktree は消さない（片付けはこのスクリプトが別に行う）。`,
    { label: `report:${r.impl.pr}`, phase: 'Report', ...M.report },
    `投稿の前に \`gh pr view ${r.impl.pr} --json comments\` で確かめ、見出しが「## 自動レビューの結果」のコメントがこの実行でもう付いていれば（内容が下と同じなら）、投稿しない。`,
  )
  if (merged || (!MERGE && ready)) return null
  // スタック（#936）で、論点がもう別の PR にある（か、上の段の流れがまとめてマージする）ときは、新しく聞かない（スタックにつき質問は 1 つ）
  if (r.merge?.noQuestion) {
    if (r.merge.pointerPr != null && r.merge.pointerPr !== r.impl.pr) {
      await stackNote(r.impl.pr, `この PR はマージしていない。論点は PR #${r.merge.pointerPr} で扱う（スタック全体で 1 つの論点にまとめている）。この PR には needs-human を付けていない。回答と \`needs-human\` を外す操作は PR #${r.merge.pointerPr} だけでよい。理由: ${r.merge.reason ?? '-'}`)
    }
    return null
  }

  const reasons = []
  if (!r.ci || !r.ci.passed) reasons.push(`CI が通らない: ${ciState}`)
  for (const f of remaining.filter(f => f.severity === 'must')) {
    reasons.push(`レビューの指摘が直らなかった: ${f.file}:${f.line ?? '-'} ${f.problem}`)
  }
  for (const f of fixedUnreviewed.filter(f => f.severity === 'must')) {
    reasons.push(`最後のラウンドで直して push したが、レビューし直していない must の指摘: ${f.file}:${f.line ?? '-'} ${f.problem}`)
  }
  if (r.unverified) reasons.push(`直しを確かめられなかった: ${r.unverified}`)
  if (r.unpushed) reasons.push(`レビューの直しを push できなかった: ${r.unpushed}`)
  if (r.rootProblem) reasons.push(`根の番号の確かめ（原則 14）に通らなかった: ${r.rootProblem}`)
  if (r.merge && r.merge.status !== 'merged') reasons.push(`マージできなかった: ${r.merge.reason}`)
  const question = `自動ではマージできなかった。どう進めるか判断してほしい（直し方の指示、このままマージ、PR を閉じる など）:\n${reasons.map(x => `- ${x}`).join('\n')}`
  // この段階ではもう直す機会がないので、確かめた結果を添えて聞く
  const e = await escalate('pr', r.impl.pr, question, r.escalateContext ?? `PR の CI・レビュー・マージの段階（ブランチ ${r.impl.branch}）`, false)
  return e.question
}

// ---- 1 Issue の流れ ----

const done = new Map()

async function runIssue(info) {
  // 同じ実行の中の依存先はマージを待つ。それ以外の閉じていない依存があれば着手しない
  for (const dep of info.openDeps) {
    const d = done.get(dep)
    if (!d) return { issue: info.number, status: 'blocked', reason: `依存 #${dep} が閉じていない` }
    const res = await d.promise
    if (res.status !== 'merged') return { issue: info.number, status: 'blocked', reason: `依存 #${dep} がマージされていない` }
  }
  const core = await runIssueLocked(info)
  // スタック（#936）のマージは、slots と area のロックを放してから行う（下の段は上の段の結果を待ち、上の段は下の段の知らせを待つので、
  // ロックを持ったまま待つと、相手やほかの Issue が進めない）
  if (core && core.stackDeferred) return runStack(info, core.stackDeferred)
  return core
}

async function runIssueLocked(info) {
  // area のロックを先に取り、そのあとで slots を取る（#986）。slots を先に取ると、area を待つ流れが slot を持ったまま止まり、
  // 別の area の Issue が slot を取れない。全部の流れが「area をソートした順 → slots」の同じ順で取るので、詰まらない
  const areas = lockAreas(info.areas)
  for (const a of areas) await areaLock(a).acquire()
  await slots.acquire()
  try {
    // 止まった PR の続き（resume）は、助言・プラン・実装を飛ばして CI から進める
    let impl = info.resumeImpl ?? null
    const advice = impl ? null : await advise(info)
    let approvedPlan = null
    if (!impl && info.needsPlan) {
      const p = await plan(info, advice)
      if (!p.ok) return { issue: info.number, status: 'needs_human', reason: p.reason, question: p.reason }
      approvedPlan = p.plan
    }

    if (!impl) impl = await implement(info, approvedPlan, null, advice)
    // 着手の前に閉じていた Issue は、人に聞かずに飛ばす
    if (impl && impl.status === 'already_done') return { issue: info.number, status: 'skipped', reason: impl.summary, question: null }
    if (impl && impl.status === 'blocked') {
      const e = await escalate('issue', info.number, impl.summary, '実装の段階で、人が決めることか未決の decision に当たって止まった', true)
      if (!e.guidance) return { issue: info.number, status: 'needs_human', reason: e.question, question: e.question }
      impl = await implement(info, approvedPlan, e.guidance, advice)
      if (impl && impl.status === 'blocked') {
        const again = await escalate('issue', info.number, impl.summary, '実装の段階で、確かめの進め方に従ってもまた止まった', false)
        return { issue: info.number, status: 'needs_human', reason: again.question, question: again.question }
      }
    }
    if (impl && impl.status === 'gradle_pending') {
      return escalateUnverified(info, impl.pr ?? null, impl.summary, '実装の段階（Gradle の終わりを待つやり直しのあと）')
    }
    if (!impl || impl.status !== 'pr_opened' || !impl.pr) {
      return { issue: info.number, status: 'failed', reason: impl?.summary ?? '実装の段階が失敗した', question: null }
    }
    prIssue.set(impl.pr, info.number)
    issuePr.set(info.number, impl.pr)
    prImpl.set(impl.pr, { info, impl })

    // 実装のエージェントが PR に残した確認事項は、マージの前に確かめる。人の判断が要るならマージせずに止まる
    if (impl.openQuestions?.length) {
      const listed = impl.openQuestions.map(x => `- ${x}`).join('\n')
      const q = `実装のエージェントが PR に確認事項を残した:\n${listed}`
      const e = await escalate('pr', impl.pr, q, `実装の段階で PR を作ったあと（ブランチ ${impl.branch}）`, true)
      if (!e.guidance) return { issue: info.number, status: 'needs_human', pr: impl.pr, reason: e.question, question: e.question }
      // push しないのが正しい回もある（コードを変える必要がない）ので、理由の文は見ずに申告だけで見分ける（#904）
      const { result: applied, stillPending: appliedPending } = await withGradleWait(
        `PR #${impl.pr} の確認事項の反映`, info.number, impl.worktree,
        note => step(
          `${REPO} の PR #${impl.pr}（ブランチ ${impl.branch}、worktree ${impl.worktree}）に、実装のエージェントが確認事項を残した。人に聞く前の確かめ（別のモデル）が、人を待たずに進められると判断し、次の進め方を示した。これに従う。${note ? `\n${note}` : ''}
コードを変える必要があれば worktree の中で直し、下の「手元の確認」を通してからコミットして push する（通しの確認は push の後の CI が行う）。変える必要がなければ push しない（Gradle も起動しない）。
${MAIN_CHECKOUT_RULES}
${FIX_LOCAL_CHECKS}
${gradleRules(info.number, note ? 'resolve-wait' : 'resolve')}
どちらの場合も、PR 本文の「確認してほしいこと」を、確かめた結果と結論（決めたこととその根拠）に書き換える（\`gh pr edit ${impl.pr} --body-file <ファイル>\`）。
${unpushedReportStep(impl.branch)}

確認事項:
${listed}

進め方:
${e.guidance}`,
          { label: `${note ? 'resolve-wait' : 'resolve'}:${impl.pr}`, phase: 'Fix', schema: FIX_SCHEMA, ...M.fixFirst },
        ),
        r => gradlePending(r, r?.summary, false),
      )
      if (!applied) return { issue: info.number, status: 'failed', pr: impl.pr, reason: '確認事項の反映に失敗した', question: null }
      if (appliedPending) {
        return escalateUnverified(info, impl.pr, `${pendingReason('確認事項の反映の段階', applied)}。最後の報告: ${applied.summary}`, `確認事項の反映の段階（ブランチ ${impl.branch}。Gradle の終わりを待つやり直しのあと）`)
      }
      if (applied.unpushedCommits === true) {
        // 直しを PR に載せられていない。CI もレビューも GitHub 上の差分しか見ないので、このまま進めると、ローカルにしかない直しを
        // マージの段階が押し出してしまう（#1007）。マージの段階の確かめでも止まるが、その前の CI・レビューを無駄に回さない
        const reason = `確認事項の反映の段階で、コミットしたが push できなかったコミットが worktree ${impl.worktree} に残っている（レビューも CI も通っていない）。最後の報告: ${applied.summary}`
        const question = `確認事項の反映を PR に載せられなかった。どう進めるか判断してほしい（人が push してから resume する、ローカルのコミットを捨てる など）:\n- ${reason}`
        const e2 = await escalate('pr', impl.pr, question, `確認事項の反映の段階（ブランチ ${impl.branch}）。push できなかったコミットが残った`, false)
        return { issue: info.number, status: 'needs_human', pr: impl.pr, reason, question: e2.question }
      }
    }

    const tag = `#${info.number}`
    let ci = await untilGreen(info, impl, tag)
    const rounds = []
    let unverified = null
    let unpushed = null
    // レビューのモデルと 2 回目の範囲を決める材料（#1142）。行数は最初に分かった値を使い、前回の指摘と、そのレビューの時点の先頭のコミットを渡す
    let diffLines = ci?.diffLines ?? null
    let prevReview = null
    // 直しの上限は MAX_REVIEW_ROUNDS 回。最後の直しのあとにも、その差分だけを見る確認のレビューを 1 回回す（#1204。round が MAX_REVIEW_ROUNDS + 1 の回。
    // 直しは付けない）。ここで新しい指摘が出たら直さずに残し（must ならマージせず人に聞く）、出なければ最後の直しもレビュー済みとしてマージの段階に進む
    for (let round = 1; ci && ci.passed && round <= MAX_REVIEW_ROUNDS + 1; round++) {
      diffLines = diffLines ?? ci.diffLines ?? null
      const reviewedHead = ci.headSha ?? null
      const confirmed = await review(info, impl, round, { diffLines, prev: prevReview })
      prevReview = { round, headSha: reviewedHead, findings: confirmed }
      // 検証で残った指摘は must・should を問わず直す（should をマージ前に止めるため）
      const toFix = confirmed
      const entry = { round, confirmed, fixed: false }
      rounds.push(entry)
      // レビューできなかったときは、直すものがない。must として残し、マージを止める
      if (confirmed.some(f => f.reviewFailed)) break
      if (!toFix.length) break
      // 確認のレビューの指摘は直さない（直しの上限は今のまま。直しても、またレビューし直さない直しが残るだけ）
      if (round > MAX_REVIEW_ROUNDS) break
      log(`PR #${impl.pr}: 指摘 ${toFix.length} 件を修正（${round}/${MAX_REVIEW_ROUNDS}）`)
      const { result: fixed, stillPending: fixPending } = await withGradleWait(
        `PR #${impl.pr} のレビュー指摘の修正（${round}）`, info.number, impl.worktree,
        note => step(
          `${REPO} の PR #${impl.pr}（ブランチ ${impl.branch}、worktree ${impl.worktree}）へのレビュー指摘を直す。worktree の中で修正し、下の「手元の確認」を通してから、コミットして push する（通しの確認は push の後の CI が行う）。${note ? `\n${note}` : ''}
Issue にし忘れた別の問題は、コードを直す代わりに新しい Issue にして適切な Epic のサブ Issue にし（AGENTS.md の手順）、PR 本文に番号を書く。${FOLLOW_UP_ISSUE_RULE}
${MAIN_CHECKOUT_RULES}
${FIX_LOCAL_CHECKS}
${gradleRules(info.number, `fix${round}${note ? '-wait' : ''}`)}
${unpushedReportStep(impl.branch)}
${toFix.map((f, i) => `${i + 1}. [${f.severity}] ${f.file}:${f.line ?? '-'} ${f.problem}`).join('\n')}`,
          { label: `fix${note ? '-wait' : ''}:${impl.pr}#${round}`, phase: 'Fix', schema: FIX_SCHEMA, ...(round === 1 ? M.fixFirst : M.fixAgain) },
        ),
        r => gradlePending(r, r?.summary, r?.pushed === false),
      )
      if (fixed && fixPending) {
        // 直しのビルドを確かめていないので、直ったことにせず、マージを止める
        unverified = pendingReason(`レビュー指摘の修正（${round}）の段階`, fixed)
        break
      }
      if (fixed && fixed.unpushedCommits === true) {
        // コミットしたが push できなかった（#1007）。直しは PR に載っておらず、レビューも CI も通っていない。前の回の CI で ready にすると、
        // 「マージ可能」の記録が付き、後の実行のマージの段階や stack-sync がそのコミットを押し出す
        unpushed = `レビュー指摘の修正（${round}）の段階で、コミットしたが push できなかったコミットが worktree ${impl.worktree} に残っている（レビューも CI も通っていない）。最後の報告: ${fixed.summary}`
        break
      }
      if (!fixed || !fixed.pushed) break
      entry.fixed = true
      ci = await untilGreen(info, impl, `${tag}-r${round}`)
    }

    // マージの条件は変えない: 最後のレビューの must は止める（確認のレビューで新しい must が出たとき。最後の直しを push したあとに
    // CI が通らず確認のレビューが回らなかったときは、直して push した must も、レビューし直していないので止める。直しを確かめられなかった・
    // push できなかったときは entry.fixed に届かないので、その回の指摘は remaining のまま止まる）
    const { all: lastConfirmed, remaining, fixedUnreviewed } = lastFindings(rounds)
    const reviewed = ci && ci.passed && !unverified && !unpushed && !lastConfirmed.some(f => f.severity === 'must')
    // 不具合の直しの PR は、本文に根の番号がなければマージしない（原則 14。#1261）。直しで本文が変わるので、直しがすべて終わってから見る
    const rootProblem = reviewed && info.followUp ? await checkRootLines(info, impl) : null
    const ready = reviewed && !rootProblem
    // スタックの上の段が待つ「マージしてよいところまで進んだか」は、マージの段階に入る前（mergeLock を取る前）に知らせる（#936）
    const signal = (ok, reason) => readySignals.get(info.number)?.resolve({ ready: ok, reason: ok ? null : reason })
    const notReady = ci && !ci.passed ? 'CI が通っていない' : unverified ? '直しを確かめられなかった' : unpushed ? 'レビューの直しを push できなかった' : rootProblem ?? 'レビューの must が残った'
    let stackUnknown = null
    if (MERGE && ready) {
      // マージの前に、スタックの PR か（base が main でないか）を確かめる（実装の後で積まれることがあるので、実装のときの値は使わない）。
      // 判定の段階が結果を返さなかったら（呼び直しも）、マージしない。ふつうのマージの段階は、手順 4 で .stack を確かめる前に
      // main を取り込んで push・CI まで進むので、上の段なら main を上の段にだけ入れてしまう（#924 の形）
      const st = await detectStack(impl.pr, `stack-detect:${impl.pr}`)
      if (!st) {
        stackUnknown = `マージの前に、PR #${impl.pr} がスタック（Stacked PRs）に属するかを確かめられなかった（判定の段階が、呼び直しでも結果を返さなかった）。スタックの段なら、ふつうのマージの段階は main をこの段にだけ取り込んで push してしまうので、取り込みもマージもしていない。resume でもう 1 回流す`
        log(`PR #${impl.pr}: スタックの判定が結果を返さなかった。マージしない`)
      } else if (st.stackNumber != null || (st.baseRef && st.baseRef !== 'main')) {
        signal(true)
        return { stackDeferred: { impl, ci, rounds, ready, unverified, unpushed, stack: st } }
      }
    }
    // 判定できなかった段は「マージしてよい」と知らせない（同じ実行の上の段がスタックごとマージし、この流れの結果と食い違わないように）
    signal(!!ready && !stackUnknown, stackUnknown ? 'スタックの判定ができなかった' : notReady)
    const merge = MERGE && ready
      ? (stackUnknown ? { status: 'needs_human', failedStep: 'merge', reason: stackUnknown } : await mergePr(info, impl))
      : null

    const result = { impl, ci, rounds, merge }
    const question = await report(info, { ...result, ready, unverified, unpushed, rootProblem })
    return {
      issue: info.number,
      status: merge?.status === 'merged' ? 'merged' : ready ? 'ready' : 'needs_human',
      pr: impl.pr,
      summary: impl.summary,
      ciPassed: ci?.passed ?? null,
      reviewRounds: rounds.length,
      remainingFindings: remaining,
      fixedUnreviewedFindings: fixedUnreviewed,
      mergeReason: merge?.reason ?? null,
      // 実装のモデルを比べる記録（#1145）。軽い Issue を Sonnet で実装した回と、Opus の回の後工程の手間を比べる
      trial: impl.trial ? { ...impl.trial, reviewConfirmed: rounds.map(r => r.confirmed.length), fixRounds: rounds.filter(r => r.fixed).length, ciFixes: impl.ciFixCount ?? 0 } : null,
      question,
    }
  } finally {
    slots.release()
    for (const a of areas.reverse()) areaLock(a).release()
  }
}

// ---- 実行 ----

const RESUME_SCHEMA = {
  type: 'object',
  properties: {
    ok: { type: 'boolean', description: 'PR が開いていて、worktree を用意できたら true' },
    title: { type: 'string', description: 'Issue のタイトル' },
    areas: { type: 'array', items: { type: 'string' }, description: '`area: ` を除いた名前' },
    branch: { type: ['string', 'null'] },
    worktree: { type: ['string', 'null'], description: 'worktree の絶対パス' },
    publicApiChanged: { type: 'boolean' },
    touchesConcurrency: { type: 'boolean' },
    summary: { type: 'string' },
    baseRef: { type: ['string', 'null'], description: 'PR の base のブランチ（`baseRefName`）。省略は main（#936）' },
    // 根の番号の確かめ（#1261）に使う。続きの流れは選択の段階を通らないので、ここで調べる
    followUp: { type: 'boolean', description: '後追い（不具合を直す Issue）なら true' },
    root: { type: ['integer', 'null'], description: 'Issue の本文の `根: <番号>` の行の番号。行がなければ null' },
  },
  required: ['ok', 'title', 'areas', 'branch', 'worktree', 'publicApiChanged', 'touchesConcurrency', 'summary', 'followUp', 'root'],
}

// 止まった PR の続きのために、worktree を用意して実装の結果と同じ形にする。
// needs-human のラベルは触らない（外すのは人の指示を受けた起動側）
async function prepareResume({ issue, pr }) {
  const r = await step(
    `${REPO} の PR #${pr}（Issue #${issue}）を、途中で止まったところから自動の流れで続けるために用意する。
1. \`gh pr view ${pr} --json state,headRefName,baseRefName,body,labels\`（baseRef に \`baseRefName\` を入れる）と \`gh issue view ${issue} --json title,labels,body\` を読む。PR が OPEN でないか、PR か Issue に \`needs-human\` ラベルが付いていれば ok=false にして、理由を summary に書く。followUp には、Issue が${FOLLOW_UP_DEF}かを入れ、root には Issue の本文の行の頭の \`根: <番号>\` の番号（なければ null）を入れる。
2. リポジトリのルートで \`git fetch origin\` し、作業する worktree を次の順に決める（#936。1 つの Issue を複数の PR に分けたスタックでは、\`.worktrees/issue-${issue}\` が別の段のブランチを開いていることがある。そこで続けると、レビューは別のブランチの木を読み、直しは別の段のブランチに push される）:
   a. \`git worktree list --porcelain\` に \`branch refs/heads/<headRefName>\` を開いた worktree があれば、それを使う（同じブランチは 2 つの worktree で開けない）。
   b. なければ \`.worktrees/issue-${issue}\`。なければ \`git worktree add .worktrees/issue-${issue} <headRefName>\`（ローカルのブランチがなければ \`origin/<headRefName>\` から作る）。あれば、${worktreeCheck(issue)} 本物の worktree で、開いているブランチ（\`git -C .worktrees/issue-${issue} branch --show-current\`）が <headRefName> なら使う。
   c. \`.worktrees/issue-${issue}\` が別のブランチを開いた本物の worktree なら、それは別の段（別の流れ）のものなので触らず、ブランチも切り替えず、\`.worktrees/stack-pr-${pr}\` を使う（なければ \`git worktree add .worktrees/stack-pr-${pr} <headRefName>\`。あれば、本物の worktree か・<headRefName> を開いているかを同じように確かめ、違えば ok=false で理由を返す）。
   使う worktree で \`git -C <worktree> pull --ff-only\` して先頭に合わせ、worktree にその絶対パス、branch に <headRefName> を入れる。
3. 差分（\`gh pr diff ${pr}\`）から、publicApiChanged（\`public\` な宣言、特に \`pro.ikili.kibicomputers.api\` 以下を足した・変えた）と touchesConcurrency（スレッド・ロック・非同期の完了待ちの振る舞いを変えた）を判断する。summary には PR 本文の要約を書く。
コードは変更しない。`,
    { label: `resume:#${issue}`, phase: 'Select', schema: RESUME_SCHEMA, ...M.select },
  )
  if (!r || !r.ok) {
    log(`PR #${pr}（#${issue}）は続けられない: ${r?.summary ?? '用意に失敗した'}`)
    return null
  }
  return {
    number: issue,
    title: r.title,
    areas: r.areas,
    openDeps: [],
    blockedReason: null,
    needsPlan: false,
    followUp: r.followUp === true,
    root: r.root ?? null,
    resumeImpl: {
      status: 'pr_opened', pr, branch: r.branch, worktree: r.worktree,
      publicApiChanged: r.publicApiChanged, touchesConcurrency: r.touchesConcurrency, summary: r.summary, baseRef: r.baseRef ?? null,
      // 止まった PR の確認事項は、人が回答して needs-human を外してから続けるので、ここでは確かめ直さない
      openQuestions: [],
    },
  }
}

phase('Select')
// resume に同じ Issue の PR が 2 つ以上あると（1 つの Issue を複数の PR に分けたスタックの段など）、どれも流さない（#936）。
// 流れの状態（done・readySignals・infoByNumber・resumePrOf）は Issue の番号で引くので、2 つの流れが同じ知らせを共有し、
// 上の段が自分の出した知らせを下の段のものと読んで、下の段の CI・レビューを待たずにスタックごとマージしてしまう。worktree も同じ場所を取り合う
const resumeCount = new Map()
for (const x of RESUME) resumeCount.set(x.issue, (resumeCount.get(x.issue) ?? 0) + 1)
const resumeDup = [...resumeCount].filter(([, n]) => n > 1).map(([issue]) => {
  const prs = RESUME.filter(x => x.issue === issue).map(x => x.pr)
  log(`resume に Issue #${issue} の PR が複数ある（${prs.map(p => `PR #${p}`).join('・')}）。どれも流さない`)
  return {
    number: issue, title: null, areas: [], openDeps: [], needsPlan: false, prs,
    blockedReason: `resume に Issue #${issue} の PR が複数ある（${prs.map(p => `PR #${p}`).join('・')}）。1 回の resume では、1 つの Issue につき PR を 1 つだけ渡す（流れの状態を Issue の番号で引くため、2 つを同時に流すと、上の段が下の段の CI・レビューを待たずにマージしうる）。どれも流していない。1 つの Issue を分けたスタックなら、下の段の PR を 1 つずつ別の起動で resume してレビューを通し（「## 自動レビューの結果」が付く。上の段がその実行にないので、その段だけではマージしない）、最後に一番上の段の PR を resume すると、スタックごとマージする`,
  }
})
// resume と issues を一緒に渡したら、止まった PR の続きと新しい Issue を 1 回の実行で流す。
// resume だけなら選択の段階は呼ばない（今までどおり）。resume に入っている Issue は、issues から外す
const freshIssues = (OPTS.issues ?? []).filter(n => !RESUME.some(x => x.issue === n))
const resumed = RESUME.length
  ? [...resumeDup, ...(await parallel(RESUME.filter(x => resumeCount.get(x.issue) === 1).map(x => () => prepareResume(x)))).filter(Boolean)]
  : []
const picked = !RESUME.length || freshIssues.length ? await select(freshIssues) : null
const selected = RESUME.length ? { issues: [...resumed, ...(picked?.issues ?? [])] } : picked
const infos = (selected?.issues ?? []).filter(i => {
  if (i.blockedReason) log(`#${i.number} は着手しない: ${i.blockedReason}`)
  return !i.blockedReason
})
if (!infos.length) {
  log('着手できる Issue がない')
  return { results: [], skipped: selected?.issues ?? [], stalled: stalls }
}
for (const i of infos) {
  done.set(i.number, deferred())
  readySignals.set(i.number, deferred())
  infoByNumber.set(i.number, i)
  // resume の PR は、流れが登録する前から、この実行の PR と分かるようにする（スタックの段の判定。flowOfPr）
  if (i.resumeImpl?.pr != null) {
    resumePrs.set(i.resumeImpl.pr, i.number)
    resumePrOf.set(i.number, i.resumeImpl.pr)
  }
}

const results = await parallel(infos.map(info => async () => {
  let r
  try {
    r = await runIssue(info)
  } catch (e) {
    // メインのチェックアウトの書き換え（#1229）は、段階の失敗として止め、question で人に知らせる（戻さない）
    r = e instanceof MainCheckoutChanged
      ? { issue: info.number, status: 'failed', pr: issuePr.get(info.number) ?? e.pr ?? null, reason: e.message, question: e.question, mainCheckoutDirty: e.changes, stage: e.stage }
      : { issue: info.number, status: 'failed', reason: String(e) }
  }
  // 結果を返さなかった段階（#953）。PR の番号しか分からない段階（取り込み・マージなど）も、PR で結び付ける
  r = { ...r, stalledStages: stalls.filter(x => x.issue === info.number || (r.pr != null && x.pr === r.pr)) }
  // マージしてよいところまで進む前に終わった道でも、スタックの上の段が待ち続けないように知らせる（もう知らせていれば何も起きない）
  readySignals.get(info.number).resolve({ ready: false, reason: r.reason ?? r.status })
  done.get(info.number).resolve(r)
  return r
}))

const finished = results.filter(Boolean)
return {
  results: finished,
  // 起動したセッションは、これをチャットでユーザーに聞く
  questions: finished.filter(r => r.question).map(r => ({ issue: r.issue, pr: r.pr ?? null, question: r.question })),
  skipped: (selected?.issues ?? []).filter(i => i.blockedReason),
  // 結果を返さなかった段階（#953）。retried: 1 回だけ呼び直したか、recovered: 呼び直しで結果が返ったか
  stalled: stalls,
  // ユーザーのメインのチェックアウトに、段階の始めになかった差分が見つかった段階（#1229）。各 Issue の結果にも question として載る
  mainCheckoutAlerts,
  ...(FABLE ? { comparison: comparisons } : {}),
}
