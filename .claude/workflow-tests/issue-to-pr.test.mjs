// issue-to-pr.js（保存済みの Workflow）の、Gradle を待たずに返した段階のやり直し（#904）、マージの段階が手元で Gradle を動かさないこと（#985）、
// マージの段階の push の後の CI の、不安定なテストの回し直し（#961）、結果を返さなかった段階の呼び直しと記録（#953）、
// 同じ area を同時に 2 件まで流す area のロック（#986）の検査。
// 偽の agent でスクリプト全体を流し、どの段階が何回呼ばれたか、最後の結果がどうなるかを見る。
// 実行: node --test .claude/workflow-tests/
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, mkdtempSync, rmSync, existsSync } from 'node:fs'
import { spawnSync } from 'node:child_process'
import { tmpdir } from 'node:os'
import { fileURLToPath } from 'node:url'
import { dirname, join } from 'node:path'

const here = dirname(fileURLToPath(import.meta.url))
const SOURCE = readFileSync(join(here, '..', 'workflows', 'issue-to-pr.js'), 'utf8').replace('export const meta =', 'const meta =')
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor

const PR = 906
// 偽の agent が返す根の番号の表（#1261）。docs/design/roots.md の写しではない（表に足しても、ここは直さなくてよい）
const ROOT_NUMBERS = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12]
// 同じ根の `根:` の行を持つ Issue と、根の設計の Issue（#1261）
const sibling = (number, createdAt = `2026-12-25T00:00:${String(number % 60).padStart(2, '0')}Z`) => ({ number, createdAt })
const openDesign = { number: 950, state: 'OPEN', stateReason: '', closedAt: null }
// root-check の結果。一覧には自分（#904）が入っている
const checked = (lines, extra = {}) => ({ lines, knownRoots: ROOT_NUMBERS, siblings: [sibling(904)], rootDesigns: [], ...extra })
const IMPL = {
  status: 'pr_opened', pr: PR, branch: 'issue-904-x', worktree: 'D:/w/issue-904', publicApiChanged: false,
  touchesConcurrency: false, summary: 'done', openQuestions: [], gradleStillRunning: false, runningLogs: [],
}
// pr・baseRef は null にして、実装の段階の偽の結果（IMPL など）の値を使う（実物はこの段階が作った PR を返す）
const CHECK_OK = { status: 'pr_opened', pr: null, baseRef: null, failure: null, summary: 'ok', gradleStillRunning: false, runningLogs: [] }
const checkFailed = failure => ({ status: 'check_failed', pr: null, baseRef: null, failure, summary: 'failed', gradleStillRunning: false, runningLogs: [] })
const OK_CI = { passed: true, failingChecks: [], failureLog: '', mergeable: 'MERGEABLE', noChecks: false }
const MERGED = {
  status: 'merged', reason: null, failedStep: null, gameTestFailedOnly: false, gradleStartupFailed: false, gameTestSeconds: 100, maxTicksBehind: 0,
  logPath: null, gradleStillRunning: false, runningLogs: [],
}
const fail = (failedStep, reason, extra = {}) => ({ ...MERGED, status: 'needs_human', failedStep, reason, ...extra })
const PENDING = { gradleStillRunning: true, runningLogs: ['merge-build-2.log'] }

// スタックでない PR の判定の結果（#936）
const NO_STACK = { baseRef: 'main', stackNumber: null, members: [] }

// CI の段階で main と衝突していた回と、取り込みの段階（mergeMain）の結果（#855）
const CONFLICT = { ...OK_CI, passed: false, mergeable: 'CONFLICTING', noChecks: true }
const CONFLICT_OK = { outcome: 'merged', pushed: true, summary: 'ok', gradleStillRunning: false, runningLogs: [] }
const buildFailed = summary => ({ outcome: 'build_failed', pushed: false, summary, gradleStillRunning: false, runningLogs: [] })
// 理由の文で Gradle の未完了を見分ける判定（#904）を、取り込みの段階で流す（build_failed の summary を見る）。
// 未完了と見れば conflict-wait（retry）に進み、取り込んでマージまで進む
const viaConflict = (text, retry = [CONFLICT_OK]) => run({ ci: [CONFLICT, OK_CI], conflict: [buildFailed(text)], 'conflict-wait': retry })

// overrides: ラベルの種類（'merge' など。`:` より前）→ 呼ばれる順の応答（なければ既定）。関数なら呼んで使う。
// 配列でなく関数を渡したら、毎回 (prompt, label) で呼んで応答にする（複数の Issue を流すときに、プロンプトで答えを分ける）
async function run(overrides = {}, args = { issues: [904] }) {
  const queues = Object.fromEntries(Object.entries(overrides).filter(([, v]) => Array.isArray(v)).map(([k, v]) => [k, [...v]]))
  const responders = Object.fromEntries(Object.entries(overrides).filter(([, v]) => typeof v === 'function'))
  const calls = []
  const prompts = []
  const logs = []
  const defaults = {
    select: () => ({ issues: [{ number: 904, title: 't', areas: ['tooling'], openDeps: [], blockedReason: null, needsPlan: false }] }),
    advise: () => 'advice',
    implement: () => IMPL,
    // 通しの確認と PR 作り（#1144）。既定は通って PR を作る
    'implement-check': () => CHECK_OK,
    ci: () => OK_CI,
    review: () => ({ findings: [] }),
    verify: () => ({ confirmed: [], notes: '' }),
    merge: () => MERGED,
    cleanup: () => ({ removed: true, note: '' }),
    // 報告と質問の投稿は文を返す（null なら 1 回だけ呼び直すので、既定で何か返す。#953）
    report: () => 'ok',
    ask: () => 'ok',
    'cross-check': prompt => ({ premiseSound: true, needsHuman: true, findings: prompt, question: 'q', guidance: null }),
    // Opus が「人が要る」としたときだけ呼ばれる Fable の確かめ直し（#1142）。既定は同じく人に聞く
    'cross-check-fable': prompt => ({ premiseSound: true, needsHuman: true, findings: prompt, question: 'q', guidance: null }),
    // スタック（#936）。既定はスタックでない PR
    'stack-detect': () => NO_STACK,
    'stack-check': () => NO_STACK,
    'stack-sync': () => ({ outcome: 'merged', pushed: true, headSha: 'abc', worktree: 'D:/w', summary: 'ok' }),
    'stack-merge': () => ({ ...MERGED, stackMergeOutcome: 'merged' }),
    'stack-note': () => 'ok',
    // 不具合の直しの PR の根の番号の確かめ（#1261）。後追いの Issue のときだけ呼ばれる
    'root-check': () => checked(['根: 5']),
    'root-fix': () => 'ok',
  }
  const agent = async (prompt, opts) => {
    const kind = opts.label.split(':')[0].replace(/~\d+$/, '')
    calls.push(kind)
    prompts.push({ kind, prompt, opts })
    const q = queues[kind]
    const next = responders[kind] ? responders[kind](prompt, opts.label, opts) : q && q.length ? q.shift() : (defaults[kind] ?? (() => undefined))(prompt)
    return typeof next === 'function' ? next() : next
  }
  const parallel = fns => Promise.all(fns.map(f => f()))
  const fn = new AsyncFunction('args', 'agent', 'parallel', 'log', 'phase', SOURCE)
  const result = await fn(args, agent, parallel, m => logs.push(m), () => {})
  const count = k => calls.filter(c => c === k).length
  const promptOf = k => prompts.find(p => p.kind === k)?.prompt
  const promptsOf = k => prompts.filter(p => p.kind === k)
  const schemaOf = k => prompts.find(p => p.kind === k)?.opts.schema
  return { result, calls, logs, count, promptOf, promptsOf, prompts, schemaOf, issue: result.results[0] }
}

test('既定の流れはマージまで進み、やり直しは呼ばれない', async () => {
  const r = await run()
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('merge-wait'), 0)
  assert.equal(r.count('merge'), 1)
})

// 理由の文で Gradle の未完了を見分ける判定（#904）は、マージの段階が Gradle を動かさなくなった（#985）ので、
// 取り込みの段階（outcome=build_failed の summary）で検査する
// PR #889 のマージの段階が実際に返した理由の文（切らずにそのまま）。1 回目の失敗の記述（「落ちたので」「落ちたわけではないが」）を含む
const PR889_REASON = 'マージは行っていない。main の取り込みは衝突なしで済んだ（コミット 65c5fb52。まだ push していない）。最初の `./gradlew build` は、maven.neoforged.net の名前解決の失敗（一時的なネットワークの不調）で落ちたので、同じ内容でやり直した（merge-build-2）。やり直しは返す時点で :core:test を実行中で、終了コードを読めていない。GameTest・CI・マージの段階には進んでいない。build が落ちたわけではないが、スキーマに「未完了」がないため needs_human で返す。この段階を最初からやり直してほしい。'

test('#889 の実際の文（申告は false、build_failed）で返った取り込みは、待つやり直しで進む', async () => {
  const r = await viaConflict(PR889_REASON)
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('conflict'), 1)
  assert.equal(r.count('conflict-wait'), 1)
  assert.ok(r.logs.some(l => l.includes('決まりに反した申告')))
})

// ネットワークの失敗を回し直し、その回し直しを待たずに返した回は、理由の文に 1 回目の失敗の記述が入る。それでも未完了と見る
for (const [name, text] of [
  ['強い手がかり（終了コード）と、1 回目の Could not HEAD', '1 回目は Could not HEAD https://maven.neoforged.net/... で落ちた。回し直しの build-2 は終了コードを確かめていない'],
  ['強い手がかり（.exit がない）と、1 回目の UnknownHost', '1 回目は UnknownHostException で落ちたので回し直した。build-2 の .exit がまだない'],
  ['弱い手がかりだけで、1 回目の失敗は別の一文', '1 回目は Read timed out で落ちた。回し直しの :core:test がまだ実行中'],
]) {
  test(`回し直しを待たずに返した文は、1 回目の失敗の記述があっても待つやり直しをする: ${name}`, async () => {
    const r = await viaConflict(text)
    assert.equal(r.issue.status, 'merged')
    assert.equal(r.count('conflict-wait'), 1)
  })
}

// 理由の文が、Gradle が終わったあとの本物の失敗を述べている回は、やり直さない
for (const [name, text] of [
  ['ロックの待ちの上限（Held by に別の worktree のタスク名）', 'GameTest のロックの待ちの上限（90 分）に達した。Held by: :platform-neoforge-1.21.1:runGameTestServer in .worktrees/issue-900 が実行中のまま'],
  ['GameTest のタイムアウト', 'GameTest が時間内に終わっていない（タイムアウト）'],
  ['サーバーが落ちた', 'テストが終わる前にサーバーが落ちた'],
  ['GameTest のテストの失敗（文は「実行中」を含む）', 'GameTest が実行中に 2 件失敗した（required tests failed）'],
  ['コンパイルの失敗', ':core:compileKotlin が失敗した（型の不一致）'],
  ['ロックの待ちの上限と、別の一文の「実行中」', 'GameTest のロックの待ちの上限に達した。Held by: runGameTestServer in .worktrees/issue-900。そのタスクはまだ実行中だった'],
  ['ネットワークの失敗が 2 回続いた', '依存の取得の失敗（ネットワーク）が 2 回続いた。2 回目も Could not HEAD で落ちた'],
]) {
  test(`本物の失敗は待つやり直しをしない: ${name}`, async () => {
    const r = await viaConflict(text)
    assert.equal(r.count('conflict-wait'), 0)
    assert.notEqual(r.issue.status, 'merged')
    assert.doesNotMatch(JSON.stringify(r.result), /2 回返した/)
  })
}

test('実装: 1 回目が未完了なら implement-wait で進む', async () => {
  const r = await run({ implement: [{ ...IMPL, ...PENDING }], 'implement-wait': [IMPL] })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('implement-wait'), 1)
})

test('実装: 2 回とも未完了なら、CI に進まず、PR を残して人に上がる', async () => {
  const r = await run({ implement: [{ ...IMPL, ...PENDING }], 'implement-wait': [{ ...IMPL, ...PENDING }] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.issue.pr, PR)
  assert.equal(r.count('ci'), 0)
  assert.equal(r.count('cross-check'), 1)
  assert.equal(r.count('ask'), 1)
  assert.ok(r.issue.question)
  assert.match(r.issue.reason, /2 回返した/)
})

test('実装: PR を作る前に 2 回とも未完了なら、Issue で人に上がる', async () => {
  const noPr = { ...IMPL, status: 'failed', pr: null, ...PENDING }
  const r = await run({ implement: [noPr], 'implement-wait': [noPr] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.issue.pr, null)
  assert.equal(r.count('ask'), 1)
})

test('実装: blocked なら、gradleStillRunning=true でも待つやり直しをせずに人の判断へ回る', async () => {
  const r = await run({ implement: [{ ...IMPL, status: 'blocked', pr: null, summary: 'decision が未決', ...PENDING }] })
  assert.equal(r.count('implement-wait'), 0)
  assert.equal(r.count('cross-check'), 1)
  assert.equal(r.issue.status, 'needs_human')
})

test('実装: やり直しが結果を返さなかったら failed で、「2 回返した」とは書かない', async () => {
  const r = await run({ implement: [{ ...IMPL, ...PENDING }], 'implement-wait': [null] })
  assert.equal(r.issue.status, 'failed')
  assert.doesNotMatch(r.issue.reason, /2 回返した/)
})

test('取り込み: 未完了ならやり直しで進む', async () => {
  const r = await run({
    ci: [CONFLICT, OK_CI],
    conflict: [{ outcome: 'build_failed', pushed: false, summary: 'build が実行中', ...PENDING }],
    'conflict-wait': [{ outcome: 'merged', pushed: true, summary: 'ok', gradleStillRunning: false, runningLogs: [] }],
  })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('conflict-wait'), 1)
})

test('取り込み: 2 回とも未完了なら、push せず build_failed 扱いで止まる（成功扱いにしない）', async () => {
  const r = await run({
    ci: [CONFLICT],
    conflict: [{ outcome: 'merged', pushed: true, summary: 'x', ...PENDING }],
    'conflict-wait': [{ outcome: 'merged', pushed: true, summary: 'y', ...PENDING }],
  })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('conflict-wait'), 1)
  assert.equal(r.count('merge'), 0)
})

test('取り込み: やり直しが結果を返さなかったら、「2 回返した」とは書かない', async () => {
  const r = await run({
    ci: [CONFLICT],
    conflict: [{ outcome: 'build_failed', pushed: false, summary: 'build が実行中', ...PENDING }],
    'conflict-wait': [null],
  })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('merge'), 0)
  assert.doesNotMatch(JSON.stringify(r.result), /2 回返した/)
})

const FAILED_CI = { passed: false, failingChecks: ['build'], failureLog: 'e', mergeable: 'MERGEABLE', noChecks: false }

test('CI の直し: 未完了ならやり直しで進む', async () => {
  const r = await run({
    ci: [FAILED_CI, OK_CI],
    'ci-fix': [{ pushed: true, summary: 'x', ...PENDING }],
    'ci-fix-wait': [{ pushed: true, summary: 'ok', gradleStillRunning: false, runningLogs: [] }],
  })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('ci-fix-wait'), 1)
})

test('CI の直し: 2 回とも未完了なら、直ったことにせず止まる（再待ちもマージもしない）', async () => {
  const r = await run({
    ci: [FAILED_CI],
    'ci-fix': [{ pushed: true, summary: 'x', ...PENDING }],
    'ci-fix-wait': [{ pushed: true, summary: 'y', ...PENDING }],
  })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('ci'), 1)
  assert.equal(r.count('merge'), 0)
  assert.match(r.issue.question, /2 回返した/)
})

test('CI の直し: 不安定なテストで回し直した（rerun=true）なら、gradleStillRunning=true が付いても待つやり直しはしない', async () => {
  const r = await run({
    ci: [FAILED_CI, OK_CI],
    'ci-fix': [{ pushed: false, rerun: true, summary: 'flaky #1', ...PENDING }],
    'ci-fix-wait': [{ pushed: false, rerun: true, summary: 'flaky #2', gradleStillRunning: false, runningLogs: [] }],
  })
  assert.equal(r.count('ci-fix'), 1)
  assert.equal(r.count('ci-fix-wait'), 0)
  assert.equal(r.count('ci'), 2)
  assert.equal(r.issue.status, 'merged')
})

test('CI の直し: push した直しの gradleStillRunning=true は、rerun が偽なら待つやり直しになる', async () => {
  const r = await run({
    ci: [FAILED_CI, OK_CI],
    'ci-fix': [{ pushed: true, rerun: false, summary: 'x', ...PENDING }],
    'ci-fix-wait': [{ pushed: true, summary: 'ok', gradleStillRunning: false, runningLogs: [] }],
  })
  assert.equal(r.count('ci-fix-wait'), 1)
})

const FINDING = { file: 'a.kt', line: 1, severity: 'should', problem: 'p' }

test('レビューの直し: 未完了ならやり直しで進む', async () => {
  const r = await run({
    review: [{ findings: [FINDING] }],
    verify: [{ confirmed: [0], notes: '' }],
    fix: [{ pushed: true, summary: 'x', ...PENDING }],
    'fix-wait': [{ pushed: true, summary: 'ok', gradleStillRunning: false, runningLogs: [] }],
  })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('fix-wait'), 1)
})

test('レビューの直し: 2 回とも未完了なら、マージせずに止まる', async () => {
  const r = await run({
    review: [{ findings: [FINDING] }],
    verify: [{ confirmed: [0], notes: '' }],
    fix: [{ pushed: true, summary: 'x', ...PENDING }],
    'fix-wait': [{ pushed: true, summary: 'y', ...PENDING }],
  })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('merge'), 0)
  assert.match(r.issue.question, /確かめられなかった/)
})

test('確認事項の反映: 2 回とも未完了なら、先へ進まず人に上がる', async () => {
  const r = await run({
    implement: [{ ...IMPL, openQuestions: ['q'] }],
    'cross-check': [{ premiseSound: true, needsHuman: false, findings: 'f', question: null, guidance: 'g' }],
    resolve: [{ pushed: true, summary: 'x', ...PENDING }],
    'resolve-wait': [{ pushed: true, summary: 'y', ...PENDING }],
  })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.issue.pr, PR)
  assert.equal(r.count('ci'), 0)
  assert.equal(r.count('ask'), 1)
  assert.match(r.issue.reason, /2 回返した/)
})

test('確認事項の反映: push しなくても、申告が false なら未完了とは見ない', async () => {
  const r = await run({
    implement: [{ ...IMPL, openQuestions: ['q'] }],
    'cross-check': [{ premiseSound: true, needsHuman: false, findings: 'f', question: null, guidance: 'g' }],
    resolve: [{ pushed: false, summary: '変更なし。build は実行中のものはない', gradleStillRunning: false, runningLogs: [] }],
  })
  assert.equal(r.count('resolve-wait'), 0)
  assert.equal(r.issue.status, 'merged')
})

// ---- マージの段階は手元で Gradle を動かさない（#985） ----
// 前は、マージの段階の Gradle の起動の失敗（#958）・過負荷の GameTest（#855）・Gradle を待たずに返した回（#904）を、
// スクリプトが 1 回だけやり直していた。手元の Gradle がなくなったので、どの形の結果でもやり直さずに止まる

const STARTUP = { gradleStartupFailed: true }
const OVERLOAD = { gameTestFailedOnly: true, maxTicksBehind: 5000, gameTestSeconds: 4000 }
// PR #951 のマージの段階が実際に返した理由の文（切らずにそのまま）
const PR951_REASON = 'main は取り込み済み（衝突なし、既に最新）。build は 1 回目が Forge の maven への DNS 失敗で落ち、2 回目で通った。GameTest は Gradle の起動時に「java.net.BindException: Address already in use: bind」で起動できず、サーバーは動いていない（テストの失敗ではない）。回し直しはこの段階では行わない決まりで、自動の再実行も拒否されたため止めた。マージ、push、CI の待ちはしていない。'
const RETRY_KINDS = ['merge-wait', 'merge-retry', 'merge-restart', 'merge-retry-wait', 'merge-restart-wait', 'merge-rerun-wait']

for (const [name, m] of [
  ['起動の失敗（build）', fail('build', 'Gradle could not start your build', STARTUP)],
  ['起動の失敗（gametest、#951 の文）', fail('gametest', PR951_REASON)],
  ['過負荷の GameTest', fail('gametest', 'GameTest が落ちた', OVERLOAD)],
  ['Gradle の未完了の申告', fail('build', 'build 実行中', PENDING)],
  ['Gradle の未完了の文（#889）', fail('build', PR889_REASON)],
]) {
  test(`マージの段階の結果が ${name} の形でも、やり直しは 1 回も呼ばず、人に上がる（#985）`, async () => {
    const r = await run({ merge: [m] })
    for (const k of RETRY_KINDS) assert.equal(r.count(k), 0, k)
    assert.equal(r.count('merge'), 1)
    assert.equal(r.count('merge-flaky'), 0)
    // マージしていない（レビューまでは通っているので、結果の status は ready のまま。人には聞く）
    assert.notEqual(r.issue.status, 'merged')
    assert.equal(r.count('cross-check'), 1)
    assert.equal(r.count('ask'), 1)
  })
}

test('マージの段階の CI の待ちの記述（「GameTest が実行中」）は、Gradle の未完了と取り違えず、merge-flaky に回る（#985）', async () => {
  const r = await run({ merge: [fail('ci', 'GameTest (NeoForge 1.21.1) が実行中のまま待ちの上限に達した')], 'merge-flaky': [{ outcome: 'pending', runId: '123', headSha: 'abc', issue: null, summary: 'まだ終わっていない', gradleStillRunning: false, runningLogs: [] }], 'merge-rerun': [MERGED] })
  for (const k of RETRY_KINDS) assert.equal(r.count(k), 0, k)
  assert.equal(r.count('merge-flaky'), 1)
  assert.equal(r.issue.status, 'merged')
})

test('取り込みが Already up to date で CI が通っていれば、マージの段階 1 回でマージまで進む（#985）', async () => {
  const r = await run({ merge: [{ ...MERGED, reason: 'Already up to date。HEAD は headRefOid と同じで push していない。先頭のコミットの CI は通っていた' }] })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('merge'), 1)
  for (const k of RETRY_KINDS) assert.equal(r.count(k), 0, k)
  const p = r.promptOf('merge')
  assert.match(p, /`git rev-parse HEAD` と `gh pr view 906 --json headRefOid` を比べる/)
  assert.match(p, /Already up to date で push もせず、先頭のコミットの CI がもう通っていれば、待たずにそのまま手順 4/)
})

// ---- PR のタイトルは英語の命令形（#1168。squash マージの件名になる） ----

test('PR のタイトルを英語の命令形にする決まりが、実装・PR 作りの段階のプロンプトに入っている（#1168）', async () => {
  const r = await run()
  for (const k of ['implement', 'implement-check']) {
    assert.match(r.promptOf(k), /PR のタイトルは英語の命令形にする（例: `Add VFS path normalization`。日本語にしない。squash マージの件名/, k)
  }
})

test('マージの段階は、タイトルが英語かを確かめて直し、件名を固定して squash マージする（#1168）', async () => {
  const p = (await run()).promptOf('merge')
  assert.match(p, /PR（#906）のタイトルが英語の命令形かを/)
  assert.match(p, /`gh pr edit <n> --title "<英語の件名>"`/)
  assert.match(p, /`gh pr merge 906 --squash --delete-branch --subject "<確かめたタイトル> \(#906\)"`/)
})

test('スタックのマージの段階は、gh stack merge の前に全段のタイトルを確かめて直す（#1168）', async () => {
  const r = await run({
    'stack-detect': [STACK2],
    'stack-check': [STACK2],
    'stack-sync': prompt => ({ outcome: 'merged', pushed: true, headSha: 'abc', worktree: prompt.includes('PR #900') ? 'D:/KiBi/.worktrees/issue-338' : 'D:/w/issue-904', summary: 'ok' }),
  })
  const m = r.promptOf('stack-merge')
  assert.match(m, /PR（#900・#906）のタイトルが英語の命令形かを/)
  assert.match(m, /`gh pr edit <n> --title "<英語の件名>"`/)
  assert.ok(m.indexOf('--title "<英語の件名>"') < m.indexOf(`\`${STACK_CMD}\` を 1 回だけ`))
})

test('マージの段階が結果を返さなければ、呼び直さずに人に上がる', async () => {
  const r = await run({ merge: [null] })
  assert.notEqual(r.issue.status, 'merged')
  assert.equal(r.count('ask'), 1)
  assert.equal(r.count('merge'), 1)
  assert.match(r.issue.mergeReason, /マージの段階が失敗した/)
})

// ---- マージの段階の push の後の CI の、不安定なテストの回し直し（#961） ----

const CI_FAIL = fail('ci', '先頭のコミットの CI が落ちた（sendableButUnsentChunkIsNotWatched）')
const FLAKY = { outcome: 'rerun', runId: '123', headSha: 'abc', issue: 934, summary: '#934 に記録して回し直した', gradleStillRunning: false, runningLogs: [] }
const NOT_FLAKY = { ...FLAKY, outcome: 'not_flaky', runId: null, issue: null, summary: 'PR の変更が原因' }

test('push の後の CI が不安定なテストで落ちたら、merge-flaky で回し直し、merge-rerun でマージまで進む', async () => {
  const r = await run({ merge: [CI_FAIL], 'merge-flaky': [FLAKY], 'merge-rerun': [MERGED] })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('merge'), 1)
  assert.equal(r.count('merge-flaky'), 1)
  assert.equal(r.count('merge-rerun'), 1)
  assert.equal(r.count('merge-flaky-wait'), 0)
  assert.match(r.issue.mergeReason, /不安定なテスト（#934）/)
  assert.match(r.issue.mergeReason, /run 123/)
  assert.equal(r.count('cross-check'), 0)
})

test('回し直しのあとも CI が落ちたら、もう回し直さずに止まって人に上がる', async () => {
  const r = await run({ merge: [CI_FAIL], 'merge-flaky': [FLAKY], 'merge-rerun': [fail('ci', '2 回目も落ちた')] })
  assert.notEqual(r.issue.status, 'merged')
  assert.ok(r.issue.question)
  assert.equal(r.count('merge-flaky'), 1)
  assert.equal(r.count('merge-rerun'), 1)
  assert.match(r.issue.mergeReason, /回し直しのあとの理由: 2 回目も落ちた/)
  assert.equal(r.count('cross-check'), 1)
  assert.equal(r.count('ask'), 1)
})

for (const [name, f] of [['not_flaky', NOT_FLAKY], ['結果なし', null]]) {
  test(`確かめが ${name} なら、merge-rerun を呼ばずに止まる`, async () => {
    const r = await run({ merge: [CI_FAIL], 'merge-flaky': [f] })
    assert.notEqual(r.issue.status, 'merged')
    assert.equal(r.count('merge-flaky'), 1)
    assert.equal(r.count('merge-rerun'), 0)
    assert.match(r.issue.mergeReason, /回し直していない/)
  })
}

test('CI がまだ終わっていなかった（pending）なら、merge-rerun で待ち直す', async () => {
  const r = await run({ merge: [CI_FAIL], 'merge-flaky': [{ ...FLAKY, outcome: 'pending', issue: null }], 'merge-rerun': [MERGED] })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('merge-rerun'), 1)
  assert.match(r.issue.mergeReason, /まだ終わっていなかった/)
  assert.doesNotMatch(r.promptOf('merge-rerun'), /不安定なテスト（Issue/)
})

const FLAKY_PENDING = { ...FLAKY, outcome: 'pending', issue: null }

test('待ったあと（pending → merge-rerun）に CI が不安定なテストで落ちたら、確かめ直して回し直し、もう 1 回呼び直す', async () => {
  const r = await run({ merge: [CI_FAIL], 'merge-flaky': [FLAKY_PENDING, FLAKY], 'merge-rerun': [fail('ci', '待ったあとに落ちた'), MERGED] })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('merge-flaky'), 2)
  assert.equal(r.count('merge-rerun'), 2)
  assert.match(r.issue.mergeReason, /不安定なテスト（#934）/)
})

test('待ったあとの確かめが not_flaky なら、回し直さずに止まる', async () => {
  const r = await run({ merge: [CI_FAIL], 'merge-flaky': [FLAKY_PENDING, NOT_FLAKY], 'merge-rerun': [fail('ci', '待ったあとに落ちた')] })
  assert.notEqual(r.issue.status, 'merged')
  assert.equal(r.count('merge-flaky'), 2)
  assert.equal(r.count('merge-rerun'), 1)
})

test('待ったあとの確かめがまた pending なら、もう待たずに止まる', async () => {
  const r = await run({ merge: [CI_FAIL], 'merge-flaky': [FLAKY_PENDING, FLAKY_PENDING], 'merge-rerun': [fail('ci', '待ったあとに落ちた')] })
  assert.notEqual(r.issue.status, 'merged')
  assert.equal(r.count('merge-flaky'), 2)
  assert.equal(r.count('merge-rerun'), 1)
})

test('待ったあとに 2 回目の回し直しまで落ちたら、それ以上は確かめない', async () => {
  const r = await run({ merge: [CI_FAIL], 'merge-flaky': [FLAKY_PENDING, FLAKY, FLAKY], 'merge-rerun': [fail('ci', 'a'), fail('ci', 'b')] })
  assert.notEqual(r.issue.status, 'merged')
  assert.equal(r.count('merge-flaky'), 2)
  assert.equal(r.count('merge-rerun'), 2)
})

for (const [name, m] of [
  ['test', fail('test', 'node --test が落ちた')],
  ['conflict', fail('conflict', '字面で解けない')],
  ['merge', fail('merge', 'base branch policy')],
]) {
  test(`failedStep=${name} なら merge-flaky を呼ばない`, async () => {
    const r = await run({ merge: [m] })
    assert.equal(r.count('merge-flaky'), 0)
    assert.notEqual(r.issue.status, 'merged')
  })
}

test('ふつうのマージ: PR に needs-human が付いていた（labeled）ら、新しく聞かず、回し直しもしない（#1008）', async () => {
  const r = await run({ merge: [fail('labeled', `PR #${PR} に needs-human が付いている（人の回答待ち）`)] })
  assert.notEqual(r.issue.status, 'merged')
  assert.equal(r.count('merge-flaky'), 0)
  assert.equal(r.count('cross-check'), 0)
  assert.equal(r.count('ask'), 0)
  assert.equal(r.count('stack-note'), 0)
  assert.equal(r.result.questions.length, 0)
  assert.equal(r.issue.question, null)
  assert.match(r.issue.mergeReason, /needs-human が付いていた/)
})

test('ふつうのマージ: 回し直しのあとのマージの段階で needs-human が付いていた（labeled）ときも、新しく聞かない（#1008）', async () => {
  const r = await run({ merge: [CI_FAIL], 'merge-flaky': [FLAKY], 'merge-rerun': [fail('labeled', '付いた')] })
  assert.notEqual(r.issue.status, 'merged')
  assert.equal(r.count('merge-rerun'), 1)
  assert.equal(r.count('cross-check'), 0)
  assert.equal(r.count('ask'), 0)
  assert.equal(r.result.questions.length, 0)
  assert.match(r.issue.mergeReason, /needs-human が付いていた/)
})

test('ふつうのマージの指示は、取り込みの前と gh pr merge の直前に needs-human を確かめる（#1008）', async () => {
  const r = await run()
  const p = r.promptOf('merge')
  const check = `gh pr view ${PR} --json labels`
  const first = p.indexOf(check)
  const second = p.indexOf(check, first + 1)
  assert.ok(first >= 0 && first < p.indexOf('git merge origin/main'))
  assert.ok(second > first && second < p.indexOf(`\`gh pr merge ${PR} --squash --delete-branch --subject`))
  assert.match(p, /failedStep=labeled/)
  assert.ok(r.schemaOf('merge').properties.failedStep.enum.includes('labeled'))
})

test('確かめが rerun で gradleStillRunning=true なら、merge-flaky-wait はせず、merge-rerun は Gradle を待たずに CI を待つ（#985）', async () => {
  const r = await run({ merge: [CI_FAIL], 'merge-flaky': [{ ...FLAKY, ...PENDING }], 'merge-rerun': [MERGED] })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('merge-flaky-wait'), 0)
  assert.equal(r.count('merge-rerun'), 1)
  // merge-rerun は Gradle を起動しないので、孤児の Gradle を待つ手順は要らない（残った Gradle は片付けの待ちが受け止める）
  assert.doesNotMatch(r.promptOf('merge-rerun'), /確かめの段階が残した Gradle を待つ/)
})

test('確かめが not_flaky で gradleStillRunning=true なら、merge-flaky-wait で待ってやり直す', async () => {
  const r = await run({ merge: [CI_FAIL], 'merge-flaky': [{ ...NOT_FLAKY, ...PENDING }], 'merge-flaky-wait': [FLAKY], 'merge-rerun': [MERGED] })
  assert.equal(r.count('merge-flaky-wait'), 1)
  assert.equal(r.issue.status, 'merged')
})

test('確かめが 2 回とも Gradle を待たずに返したら、回し直さずに止まる', async () => {
  const r = await run({ merge: [CI_FAIL], 'merge-flaky': [{ ...NOT_FLAKY, ...PENDING }], 'merge-flaky-wait': [{ ...NOT_FLAKY, ...PENDING }] })
  assert.notEqual(r.issue.status, 'merged')
  assert.equal(r.count('merge-rerun'), 0)
  assert.match(r.issue.mergeReason, /2 回返した/)
})

test('merge-rerun が Gradle の未完了・起動の失敗・過負荷の形で返っても、やり直しも確かめ直しもせずに止まる（#985）', async () => {
  for (const extra of [PENDING, { gradleStartupFailed: true }, { gameTestFailedOnly: true, maxTicksBehind: 5000 }]) {
    const r = await run({ merge: [CI_FAIL], 'merge-flaky': [FLAKY], 'merge-rerun': [fail('build', '終了コードを読めていない', extra)] })
    assert.notEqual(r.issue.status, 'merged')
    for (const k of ['merge-rerun-wait', 'merge-restart', 'merge-retry', 'merge-wait']) assert.equal(r.count(k), 0, k)
    assert.equal(r.count('merge-flaky'), 1)
  }
})

test('プロンプト: 確かめは CI の直しと同じ条件の文を使ってコードを直さず、merge-rerun は自分で回し直さない', async () => {
  const r = await run({ ci: [FAILED_CI, OK_CI], 'ci-fix': [{ pushed: false, rerun: true, summary: 'flaky' }], merge: [CI_FAIL], 'merge-flaky': [FLAKY], 'merge-rerun': [MERGED] })
  const flaky = r.promptOf('merge-flaky')
  const ciFix = r.promptOf('ci-fix')
  const criteria = 'PR が触っていない所のテストで、手元で繰り返しても再現しない、main でも同じテストが落ちたことがある'
  assert.ok(flaky.includes(criteria))
  assert.ok(ciFix.includes(criteria))
  for (const p of [flaky, ciFix]) {
    assert.match(p, /gh run rerun <run-id> --failed/)
    assert.match(p, /test-reports-attempt-<n>/)
    assert.match(p, /サブ Issue/)
  }
  assert.match(flaky, /コードは直さず、コミットも push もしない/)
  assert.match(r.promptOf('merge'), /CI は自分で回し直さない/)
  assert.match(flaky, /merge-flaky-build-\$n/)
  assert.match(flaky, /headRefOid/)
  const rerun = r.promptOf('merge-rerun')
  assert.doesNotMatch(rerun, /merge-rerun-build-\$n/)
  assert.match(rerun, /自分では `gh run rerun` しない/)
  assert.match(rerun, /先頭のコミットは abc のまま/)
  assert.match(rerun, /落ちたジョブを回し直した/)
})

test('プロンプト: 確かめが pending なら、merge-rerun は「回し直してはいない」と書く', async () => {
  const r = await run({ merge: [CI_FAIL], 'merge-flaky': [FLAKY_PENDING], 'merge-rerun': [MERGED] })
  const rerun = r.promptOf('merge-rerun')
  assert.match(rerun, /CI がまだ終わっていなかったと判断した（run 123。回し直してはいない）/)
  assert.doesNotMatch(rerun, /落ちたジョブを回し直した/)
})

test('確かめが headSha=null を返しても、merge-rerun に進む', async () => {
  const r = await run({ merge: [CI_FAIL], 'merge-flaky': [{ ...FLAKY, headSha: null }], 'merge-rerun': [MERGED] })
  assert.equal(r.issue.status, 'merged')
  assert.match(r.promptOf('merge-rerun'), /先頭のコミットが変わっていない/)
})

test('確かめが runId を数値で返しても、そのまま merge-rerun に進む', async () => {
  const r = await run({ merge: [CI_FAIL], 'merge-flaky': [{ ...FLAKY, runId: 123456 }], 'merge-rerun': [MERGED] })
  assert.equal(r.issue.status, 'merged')
  assert.match(r.promptOf('merge-rerun'), /run 123456 の落ちたジョブを回し直した/)
})

// ---- 長い Gradle の待ち方と、孤児のログの結果の扱い（#962） ----

// Gradle を動かす全段階のプロンプトを集める（段階の種類 → プロンプト）
async function gradleStagePrompts() {
  const out = {}
  const take = (r, kinds) => { for (const k of kinds) { const p = r.promptOf(k); if (p) out[k] = p } }
  take(await run({ ci: [CONFLICT, OK_CI], conflict: [CONFLICT_OK] }), ['implement', 'implement-check', 'conflict', 'merge', 'cleanup'])
  take(await run({ ci: [FAILED_CI, OK_CI], 'ci-fix': [{ pushed: true, summary: 'ok', gradleStillRunning: false, runningLogs: [] }] }), ['ci-fix'])
  take(await run({ review: [{ findings: [FINDING] }], verify: [{ confirmed: [0], notes: '' }], fix: [{ pushed: true, summary: 'ok', gradleStillRunning: false, runningLogs: [] }] }), ['fix'])
  take(await run({
    implement: [{ ...IMPL, openQuestions: ['q'] }],
    'cross-check': [{ premiseSound: true, needsHuman: false, findings: 'f', question: null, guidance: 'g' }],
    resolve: [{ pushed: true, summary: 'ok', gradleStillRunning: false, runningLogs: [] }],
  }), ['resolve'])
  take(await run({ merge: [CI_FAIL], 'merge-flaky': [FLAKY], 'merge-rerun': [MERGED] }), ['merge-flaky', 'merge-rerun'])
  // スタックのマージの段階の確かめ（#974）も Gradle を動かしうる
  take(await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2], 'stack-merge': [STACK_CI_FAIL], 'stack-merge-flaky': [S_FLAKY], 'stack-merge-rerun': [S_MERGED] }), ['stack-merge-flaky'])
  return out
}

// Gradle を動かす段階（マージの段階は #985 から入らない）
const GRADLE_KINDS = ['implement', 'implement-check', 'conflict', 'ci-fix', 'fix', 'resolve', 'merge-flaky', 'stack-merge-flaky']

test('プロンプト: Gradle を動かす全段階に、ターンを終えない待ち方（前景のループ）があり、Monitor で待てとは書かない', async () => {
  const prompts = await gradleStagePrompts()
  const kinds = [...GRADLE_KINDS, 'cleanup']
  for (const k of kinds) {
    const p = prompts[k]
    assert.ok(p, k)
    assert.match(p, /ツールを呼ばない返事[^。]*でターンを終えない/, k)
    assert.match(p, /timeout: 600000/, k)
    // 1 回の待ちは 270 秒以内（#1143。キャッシュの寿命の 5 分を超えない）
    assert.match(p, /seq 1 27\); do/, k)
    assert.match(p, /270 秒以内に必ず抜ける/, k)
    assert.match(p, /待ちに Monitor を使わない/, k)
    assert.doesNotMatch(p, /Monitor (など)?で待つ/, k)
    assert.doesNotMatch(p, /前景の `sleep` は使えない/, k)
  }
  for (const k of GRADLE_KINDS) {
    const p = prompts[k]
    assert.match(p, /20〜25 分/, k)
    assert.match(p, /\.exit` は自分で書かない/, k)
    assert.match(p, /<名前>\.tree/, k)
    assert.match(p, /GIT_INDEX_FILE=\$t git write-tree/, k)
    assert.match(p, /起動から 150 分/, k)
    // 起動の失敗は、どの段階でもエージェントが 90 秒置いて 1 回だけ回し直す（スクリプトの回し直しはもうない。#985）
    assert.match(p, /90 秒以上置いてから/, k)
    assert.doesNotMatch(p, /gradleStartupFailed=true で返す/, k)
  }
})

test('プロンプト: マージの段階（ふつう・CI の回し直しのあと）は、手元で Gradle を動かさず、node --test だけを条件つきで回す（#985）', async () => {
  const prompts = await gradleStagePrompts()
  for (const k of ['merge', 'merge-rerun']) {
    const p = prompts[k]
    assert.doesNotMatch(p, /\.\/gradlew (build|:)/, k)
    assert.doesNotMatch(p, /runGameTestServer/, k)
    assert.doesNotMatch(p, /gameTestFailedOnly|gradleStartupFailed|maxTicksBehind|gameTestSeconds/, k)
    assert.doesNotMatch(p, /\.worktrees\/\.logs\/issue-904\/merge/, k)
    assert.match(p, /`\.\/gradlew` は起動しない/, k)
    assert.match(p, /node --test \.claude\/workflow-tests\//, k)
    assert.match(p, /headRefOid/, k)
    assert.match(p, /pass か skipping/, k)
    assert.match(p, /Already up to date で push もせず、先頭のコミットの CI がもう通っていれば、待たずにそのまま手順 4/, k)
  }
  assert.match(prompts['merge-rerun'], /自分では `gh run rerun` しない/)
  assert.doesNotMatch(prompts['merge-rerun'], /確かめの段階が残した Gradle を待つ|飛ばしてよい/)
  // スキーマにも Gradle の項目がない
  const r = await run()
  const props = Object.keys(r.schemaOf('merge').properties)
  for (const k of ['gradleStillRunning', 'runningLogs', 'gameTestFailedOnly', 'gradleStartupFailed', 'gameTestSeconds', 'maxTicksBehind', 'logPath']) assert.ok(!props.includes(k), k)
})

test('プロンプト: 実装の段階は通しの build と両 GameTest を残し、直しの段階は触ったものだけを手元で確かめる（#985）', async () => {
  const prompts = await gradleStagePrompts()
  // 実装は 2 つの段階に分ける（#1144）: コードを書く段階は触ったものだけ（GameTest も回さない）、通しの確認の段階が build と両 GameTest を回す
  assert.match(prompts.implement, /手元の確認（#985。通しの `\.\/gradlew build` と両バージョンの `runGameTestServer` は、ここでは回さない。次の段階/)
  assert.match(prompts.implement, /GameTest は、次の通しの確認の段階が両バージョンで回す/)
  assert.doesNotMatch(prompts.implement, /そのバージョンの `runGameTestServer` だけ/)
  assert.match(prompts['implement-check'], /`\.\/gradlew build` を回し、通ったら別の `\.\/gradlew` で `:platform-neoforge-1\.21\.1:runGameTestServer :platform-forge-1\.20\.1:runGameTestServer`/)
  assert.match(prompts['implement-check'], /\*\*コードは直さない\*\*/)
  for (const k of ['fix', 'resolve', 'ci-fix']) {
    const p = prompts[k]
    assert.match(p, /手元の確認（#985。通しの `\.\/gradlew build` と両バージョンの `runGameTestServer` は、ここでは回さない/, k)
    assert.doesNotMatch(p, /`\.\/gradlew build` と両バージョンの `runGameTestServer` を通してから/, k)
    assert.match(p, /:core:testClasses/, k)
    // 接続層は main と dev のソースセット（src/dev/）の両方をコンパイルする。core や dev-driver だけの直しでも src/dev/ の壊れを手元で見つける
    assert.match(p, /:platform-neoforge-1\.21\.1:compileKotlin :platform-neoforge-1\.21\.1:compileDevKotlin :platform-forge-1\.20\.1:compileKotlin :platform-forge-1\.20\.1:compileDevKotlin/, k)
    assert.match(p, /:platform-<ローダー>-<MC>:compileKotlin :platform-<ローダー>-<MC>:compileDevKotlin/, k)
    assert.doesNotMatch(p, /接続層の `compileKotlin`（両バージョン）/, k)
    assert.match(p, /\*InternalMarkerTest/, k)
    assert.match(p, /\*SyscallDocTest/, k)
    assert.match(p, /\*DesignDocTest/, k)
    assert.match(p, /checkKotlinAbi/, k)
    assert.match(p, /そのバージョンの `runGameTestServer` だけ/, k)
    assert.match(p, /No tests found for given includes/, k)
    assert.match(p, /段階の始めに worktree で `git rev-parse HEAD` を記録し/, k)
    assert.match(p, /summary には、手元で回したコマンド/, k)
  }
  // CI の直しは、落ちたものを手元で再現する Gradle を許す（不安定なテストかの判断に要る）
  assert.match(prompts['ci-fix'], /落ちたものを手元で再現するための `\.\/gradlew`/)
  // 衝突の取り込みは build を残す（範囲外）。GameTest は回さない
  assert.match(prompts.conflict, /取り込んだ結果で `\.\/gradlew build` を通す/)
})

test('プロンプト: 直しの段階の手元の確認は、どの決まりにも当たらないビルド入力（dev-driver・ルートの gradlew・api のダンプ）を素通りさせない（#985）', async () => {
  const prompts = await gradleStagePrompts()
  for (const k of ['fix', 'resolve', 'ci-fix']) {
    const p = prompts[k]
    assert.match(p, /:dev-driver:compileKotlin/, k)
    assert.match(p, /core\/api\/\*\.api/, k)
    assert.match(p, /platform-\*\/api\/\*\.api/, k)
    assert.match(p, /上のどの決まりにも当たらない、ビルドに入るファイル/, k)
    assert.match(p, /gradlew/, k)
    assert.match(p, /\.editorconfig/, k)
    assert.match(p, /手元で何も回さずに push してはいけない/, k)
  }
})

test('プロンプト: ワークフローを変えた差分は、ビルドに入るファイルと一緒でも、実装・衝突の取り込み・直しの段階で node --test を回す（#985）', async () => {
  const prompts = await gradleStagePrompts()
  for (const k of ['implement', 'conflict', 'ci-fix', 'fix', 'resolve']) {
    const p = prompts[k]
    assert.match(p, /ワークフローを変えた差分（\`\.claude\/workflows\/\` か \`\.claude\/workflow-tests\/\` のファイルを 1 つでも含む）は、ビルドに入るファイルと一緒でも/, k)
    assert.match(p, /Gradle を回す前に worktree の中で \`node --test \.claude\/workflow-tests\/\` を前景で回す/, k)
  }
})

test('プロンプト: マージの段階の node --test は、Already up to date で新しいコミットができなくても、差分にワークフローがあれば回す（#985）', async () => {
  const prompts = await gradleStagePrompts()
  for (const k of ['merge', 'merge-rerun']) {
    assert.match(prompts[k], /取り込みの結果によらず（Already up to date で新しいコミットができなかったときも）/, k)
    assert.match(prompts[k], /git diff --name-only origin\/main\.\.\.HEAD/, k)
    assert.doesNotMatch(prompts[k], /取り込みで新しいコミットができ、/, k)
  }
})

test('プロンプト: 全段階に、ビルドに入らないファイルだけの差分の決まり（docs/syscalls・docs/design と src の下の .md を除く）がある（#985）', async () => {
  const prompts = await gradleStagePrompts()
  for (const k of ['implement', 'conflict', 'ci-fix', 'fix', 'resolve']) {
    const p = prompts[k]
    assert.match(p, /ビルドに入らないファイルだけの差分（#985）/, k)
    assert.match(p, /`\.claude\/\*\*`、`docs\/\*\*`（`docs\/syscalls\/\*\*`・`docs\/design\/\*\*` を除く）、どの `src\/` の下でもない `\*\.md`/, k)
    assert.match(p, /`\.github\/\*\*` を含むときは、手元では確かめられないので、push の後の PR の CI の結果で確かめる/, k)
    assert.match(p, /`node --test \.claude\/workflow-tests\/` を前景で回す/, k)
    assert.match(p, /Gradle は起動していない（差分が <ファイル> だけ）/, k)
    assert.match(p, /差分の取り方: /, k)
  }
  assert.match(prompts.implement, /git diff --name-only origin\/main\.\.\.HEAD/)
  assert.match(prompts.conflict, /git diff --name-only origin\/main\.\.\.HEAD/)
  assert.match(prompts.fix, /そのコミットから今の作業ツリーまでの自分の変更/)
})

test('プロンプト: 依存の取得の失敗の回し直しには、依存を変えていなければ --offline を付け、キャッシュにないときは付けずに戻す（#985）', async () => {
  const prompts = await gradleStagePrompts()
  for (const k of GRADLE_KINDS) {
    const p = prompts[k]
    assert.match(p, /依存の取得の失敗の回し直しには `--offline` を付ける/, k)
    assert.match(p, /`gradle\/libs\.versions\.toml`、`\*\*\/build\.gradle\.kts`/, k)
    assert.match(p, /`build-logic\/\*\*`/, k)
    assert.match(p, /`gradle\/wrapper\/\*\*`/, k)
    assert.match(p, /No cached version available for offline mode/, k)
    assert.match(p, /最大 3 本まで/, k)
  }
})

test('プロンプト: 依存の取得の失敗の回し直しは、直前に落ちた回の .exit から 90 秒置いてから、前景の Bash で待つ（#966）', async () => {
  const prompts = await gradleStagePrompts()
  for (const k of GRADLE_KINDS) {
    const lines = prompts[k].split('\n')
    // プロンプト全体には起動の失敗（#958）の「90 秒以上置いてから」もあるので、依存の取得の失敗の行だけを見る
    const dep = lines.filter((l) => l.startsWith('- **依存の取得の失敗（コードと関係のない'))
    assert.equal(dep.length, 1, k)
    assert.match(dep[0], /90 秒以上置いてから/, k)
    assert.match(dep[0], /stat -c %Y/, k)
    assert.match(dep[0], /Monitor は使わず/, k)
    assert.match(dep[0], /`--offline` の回し直しにも/, k)
    assert.doesNotMatch(dep[0], /Monitor (など)?で待つ/, k)
    // --offline を外したもう 1 回も置いてから回す
    const offline = lines.filter((l) => l.startsWith('- **依存の取得の失敗の回し直しには `--offline` を付ける'))
    assert.equal(offline.length, 1, k)
    assert.match(offline[0], /90 秒以上置いてから、新しい連番でもう 1 回だけ回し直す/, k)
    // 起動の失敗（#958）も同じ待ちを使う
    const startup = lines.filter((l) => l.startsWith('- **Gradle の起動の失敗**'))
    assert.equal(startup.length, 1, k)
    assert.match(startup[0], /90 秒以上置いてから/, k)
    assert.match(startup[0], /stat -c %Y/, k)
  }
})

test('ビルドに入らないファイルだけの直しの summary（Gradle は起動していない）では、待つやり直しに入らない（#985）', async () => {
  const summary = 'Gradle は起動していない（差分が .claude/workflows/issue-to-pr.js だけ）。node --test は 163 件通った'
  const fix = await run({
    review: [{ findings: [FINDING] }],
    verify: [{ confirmed: [0], notes: '' }],
    fix: [{ pushed: false, summary, gradleStillRunning: false, runningLogs: [] }],
  })
  assert.equal(fix.count('fix-wait'), 0)
  const conflict = await viaConflict(summary)
  assert.equal(conflict.count('conflict-wait'), 0)
})

test('プロンプト: 待つやり直しは、孤児のログを採る 3 つの条件と、起動していないログの扱いと、60 分の待ちを書く', async () => {
  const r = await run({ ci: [CONFLICT, OK_CI], conflict: [{ ...buildFailed('a'), ...PENDING }], 'conflict-wait': [CONFLICT_OK] })
  const p = r.promptOf('conflict-wait')
  assert.match(p, /最大 60 分待つ/)
  assert.match(p, /Win32_Process/)
  assert.match(p, /\^BUILD SUCCESSFUL in /)
  assert.match(p, /<名前>\.tree` があり、その中身が今の作業ツリーの木の hash/)
  assert.match(p, /java のプロセスがない/)
  assert.match(p, /`runningLogs` にあって `\.log` がないもの/)
  assert.match(p, /<名前>\.orphan/)
  assert.match(p, /孤児のログ <名前> を採った（BUILD SUCCESSFUL）/)
  assert.doesNotMatch(p, /参考にとどめる/)
  assert.doesNotMatch(p, /Monitor (など)?で待つ/)
})

const ORPHAN_SUCCESS = '孤児のログ conflict1-build-3 を採った（BUILD SUCCESSFUL、.exit はない）'

test('孤児のログを採った文は、同じ一文に「.exit はない」があっても、待つやり直しに入らない', async () => {
  const conflict = await viaConflict(`${ORPHAN_SUCCESS}。:core:test が落ちた`)
  assert.equal(conflict.count('conflict-wait'), 0)
  const fix = await run({
    review: [{ findings: [FINDING] }],
    verify: [{ confirmed: [0], notes: '' }],
    fix: [{ pushed: false, summary: `${ORPHAN_SUCCESS}。直すものはなかった`, gradleStillRunning: false, runningLogs: [] }],
  })
  assert.equal(fix.count('fix-wait'), 0)
})

test('孤児のログを採った文と一緒でも、別の一文が未完了を示せば（#889 の文）、待つやり直しに入る', async () => {
  const r = await viaConflict(`${ORPHAN_SUCCESS}。${PR889_REASON}`)
  assert.equal(r.count('conflict-wait'), 1)
  assert.equal(r.issue.status, 'merged')
})

test('孤児のログを採った句と、別のログの未完了が同じ一文に入っていても、待つやり直しに入る（#962）', async () => {
  const mixed = '孤児のログ conflict1-build-3 を採ったが（BUILD SUCCESSFUL）、conflict1-build-4 は .exit がなく終了コードを読めていない'
  const r = await viaConflict(mixed)
  assert.equal(r.count('conflict-wait'), 1)
  assert.equal(r.issue.status, 'merged')
  const paren = await viaConflict(`${ORPHAN_SUCCESS}、conflict1-build-4 は終了コードを読めていない`)
  assert.equal(paren.count('conflict-wait'), 1)
})

test('「孤児のログを採ったかは分からない」のような文は、採った句ではないので、未完了の手がかりを外さない（#962）', async () => {
  const r = await viaConflict('孤児のログを採ったかは分からない。.exit がなく、終了コードを読めていない')
  assert.equal(r.count('conflict-wait'), 1)
  const same = await viaConflict('孤児のログを採ったかは分からず、.exit がない')
  assert.equal(same.count('conflict-wait'), 1)
})

test('孤児のログの名前が完全なパスやバッククォートで囲んだものでも、採った句として外す（#972 のレビュー）', async () => {
  const names = [
    'D:/Projects/KiBi-Computers/.worktrees/.logs/issue-962/conflict1-build-3',
    String.raw`D:\Projects\KiBi-Computers\.worktrees\.logs\issue-962\conflict1-build-3`,
    '`conflict1-build-3`',
    '`conflict1-build-3` と `ci-fix1-gametest-neoforge-1.21.1-2`',
    'conflict1-build-3、ci-fix1-gametest-2',
  ]
  for (const n of names) {
    const r = await viaConflict(`孤児のログ ${n} を採った（BUILD SUCCESSFUL、.exit はない）。:core:test が落ちた`)
    assert.equal(r.count('conflict-wait'), 0, n)
  }
})

test('「を採った」が続かない長い名前の文でも、すぐに判定が終わる（入れ子の量指定子のバックトラックがない。#972 のレビュー）', async () => {
  const long = 'fix2-gametest-neoforge-1.21.1-3'.repeat(20)
  const texts = [
    `孤児のログ ${long} は採らなかった。.exit がなく、終了コードを読めていない`,
    `孤児のログ ${'a、'.repeat(500)}b は採らなかった。.exit がない`,
    `孤児のログ ${'a '.repeat(500)}は採らなかった。.exit がない`,
  ]
  for (const t of texts) {
    const t0 = Date.now()
    const r = await viaConflict(t)
    assert.ok(Date.now() - t0 < 2000, `${Date.now() - t0} ms`)
    assert.equal(r.count('conflict-wait'), 1)
  }
})

// ---- 結果を返さなかった段階（#953） ----

test('CI 待ちが 1 回結果を返さなければ、1 回だけ呼び直して進み、stalled に回復として載る', async () => {
  const r = await run({ ci: [null, OK_CI] })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('ci'), 2)
  assert.equal(r.result.stalled.length, 1)
  assert.deepEqual(
    { stage: r.result.stalled[0].stage, issue: r.result.stalled[0].issue, retried: r.result.stalled[0].retried, recovered: r.result.stalled[0].recovered },
    { stage: 'ci', issue: 904, retried: true, recovered: true },
  )
  assert.equal(r.issue.stalledStages.length, 1)
  assert.match(r.promptOf('report'), /結果を返さなかった段階.*ci:#904/)
})

test('CI 待ちが 2 回とも結果を返さなければ、ci-fix にもマージにも進まず人に上がり、stalled に未回復として載る', async () => {
  const r = await run({ ci: [null, null] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('ci'), 2)
  assert.equal(r.count('ci-fix'), 0)
  assert.equal(r.count('merge'), 0)
  assert.equal(r.count('ask'), 1)
  assert.match(r.issue.question, /結果を返さなかった/)
  assert.equal(r.result.stalled.length, 1)
  assert.equal(r.result.stalled[0].retried, true)
  assert.equal(r.result.stalled[0].recovered, false)
})

// #887（PR #948）の CI 待ちが返そうとした形。noChecks が failureLog の文字列に紛れ込んで欠けていた
const PR948_CI = { mergeable: 'MERGEABLE', passed: false, failingChecks: [], failureLog: 'まだ終わっていない（state IN_PROGRESS, bucket pending）。接続エラーで途中終了を繰り返し</failureLog>\n<parameter name="noChecks">false' }

test('必須でない欄を欠いた CI の結果でも例外にならず、待ち直して進む', async () => {
  const r = await run({ ci: [PR948_CI, { passed: true, mergeable: 'MERGEABLE' }] })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('ci'), 2)
  assert.equal(r.count('ci-fix'), 0)
})

test('CI 待ちが 3 回とも未完了（unfinished）で返ったら、ci-fix に回さず人に上がる', async () => {
  const u = { passed: false, mergeable: 'MERGEABLE', unfinished: true }
  const r = await run({ ci: [u, u, u] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('ci'), 3)
  assert.equal(r.count('ci-fix'), 0)
  assert.match(r.issue.question, /CI が終わらなかった/)
})

test('unfinished=true でも落ちたチェックの名前があれば、待ち直さず ci-fix に回り、名前が残る', async () => {
  const u = { passed: false, mergeable: 'MERGEABLE', unfinished: true, failingChecks: ['build', 'gametest (in_progress)'], runId: 456, attempt: 2, failureLog: 'boom' }
  const r = await run({ ci: [u, OK_CI], 'ci-fix': [{ pushed: true, rerun: false, summary: 'fixed', gradleStillRunning: false, runningLogs: [] }] })
  assert.equal(r.count('ci-fix'), 1)
  assert.match(r.promptOf('ci-fix'), /build/)
  assert.doesNotMatch(r.promptOf('ci-fix'), /CI が終わらなかった|gametest \(in_progress\)/)
  assert.match(r.promptOf('ci-fix'), /run 456（試行 2）/)
  assert.equal(r.issue.status, 'merged')
})

test('unfinished=true で終わっていないチェックの名前だけなら、今までどおり待ち直す', async () => {
  const u = { passed: false, mergeable: 'MERGEABLE', unfinished: true, failingChecks: ['build (pending)'] }
  const r = await run({ ci: [u, u, u] })
  assert.equal(r.count('ci'), 3)
  assert.equal(r.count('ci-fix'), 0)
  assert.match(r.issue.question, /CI が終わらなかった/)
})

test('落ちたチェックの名前がない結果が 3 回続いても、ci-fix に回さない', async () => {
  const r = await run({ ci: [PR948_CI, PR948_CI, PR948_CI] })
  assert.equal(r.count('ci-fix'), 0)
  assert.equal(r.issue.status, 'needs_human')
})

test('未完了のあとに本物の失敗が返れば、今までどおり ci-fix に回る', async () => {
  const failed = { passed: false, mergeable: 'MERGEABLE', failingChecks: ['build'], runId: 123, attempt: 1, failureLog: 'boom' }
  const r = await run({ ci: [{ passed: false, mergeable: 'MERGEABLE', unfinished: true }, failed, OK_CI], 'ci-fix': [{ pushed: true, rerun: false, summary: 'fixed', gradleStillRunning: false, runningLogs: [] }] })
  assert.equal(r.count('ci-fix'), 1)
  assert.match(r.promptOf('ci-fix'), /run 123（試行 1）/)
  assert.equal(r.issue.status, 'merged')
})

test('報告の投稿が 1 回結果を返さなければ、重複を避ける指示を付けて 1 回だけ呼び直す', async () => {
  const r = await run({ report: [null, 'ok'] })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('report'), 2)
  assert.equal(r.result.stalled[0].stage, 'report')
  assert.equal(r.result.stalled[0].recovered, true)
})

test('質問の投稿が 1 回結果を返さなければ、1 回だけ呼び直す', async () => {
  const r = await run({ ci: [null, null], ask: [null, 'ok'] })
  assert.equal(r.count('ask'), 2)
  assert.ok(r.result.stalled.some(x => x.stage === 'ask' && x.retried && x.recovered))
})

test('Gradle を動かす段階（マージ）が結果を返さなくても呼び直さず、stalled に呼び直していないとして載る', async () => {
  const r = await run({ merge: [null] })
  assert.notEqual(r.issue.status, 'merged')
  assert.equal(r.count('merge'), 1)
  const s = r.result.stalled.find(x => x.stage === 'merge')
  assert.ok(s)
  assert.equal(s.retried, false)
  assert.equal(s.pr, PR)
  assert.equal(s.issue, 904)
})

test('プロンプト: CI 待ちとマージの段階に、待ちの上限と接続の失敗の扱いが入る', async () => {
  const r = await run()
  for (const k of ['ci', 'merge']) {
    assert.match(r.promptOf(k), /date \+%s/)
    assert.match(r.promptOf(k), /最大 60 分/)
    assert.match(r.promptOf(k), /続けて 5 回/)
  }
  assert.match(r.promptOf('ci'), /unfinished=true/)
})

test('プロンプト: 待ちの上限は CI を待ち始めた時点から測り、段階の開始からではない（マージの段階の build・GameTest は数えない）', async () => {
  const r = await run()
  for (const k of ['ci', 'merge']) {
    assert.match(r.promptOf(k), /CI を待ち始める時点/)
    assert.match(r.promptOf(k), /段階の開始からではない/)
    assert.match(r.promptOf(k), /GameTest のロックの待ちなど、CI を待つ前の作業の時間は数えない/)
    assert.doesNotMatch(r.promptOf(k), /この段階を始めたら、最初に/)
  }
})

test('CI 待ちのスキーマ: runId・attempt は数でも文字列でも null でも受ける（必須は passed と mergeable だけ）', async () => {
  const r = await run()
  const schema = r.schemaOf('ci')
  assert.deepEqual(schema.required, ['passed', 'mergeable'])
  for (const k of ['runId', 'attempt']) {
    for (const t of ['integer', 'string', 'null']) assert.ok(schema.properties[k].type.includes(t), `${k} は ${t} を受ける`)
  }
})

test('runId・attempt を文字列で返した CI 待ちの結果も、失敗の抜粋に run の ID と試行が入る', async () => {
  const failed = { passed: false, mergeable: 'MERGEABLE', failingChecks: ['build'], runId: '123', attempt: '2', failureLog: 'boom' }
  const r = await run({ ci: [failed, OK_CI], 'ci-fix': [{ pushed: true, rerun: false, summary: 'fixed', gradleStillRunning: false, runningLogs: [] }] })
  assert.match(r.promptOf('ci-fix'), /run 123（試行 2）/)
})

// ---- Stacked PRs（#936） ----
// 下の段 PR #900（Issue #338。この実行にない）、上の段 PR #906（この実行の Issue #904）の 2 段のスタック
// 下の段のレビューの記録の材料（#1010）。レビューした先頭 R の後に、main を取り込んだ衝突のないマージ M が 1 つだけある形
const sha = c => c.repeat(40)
const LOWER_HEAD = sha('a')
const REVIEWED_AT = sha('b')
const MAIN_TIP = sha('c')
const CLEAN_MERGE = { sha: LOWER_HEAD, parentCount: 2, secondParent: MAIN_TIP, secondParentInBase: true, mergeTreeClean: true, mergeTreeMatches: true }
const REVIEW_OK = {
  commentFound: true, commentUrl: 'https://example.invalid/c/1', conclusionOk: true, reviewedSha: REVIEWED_AT,
  headRefOid: LOWER_HEAD, baseRefOid: MAIN_TIP, objectsPresent: true, reviewedIsAncestor: true, laterCount: 1, laterCommits: [CLEAN_MERGE],
}
const LOWER = { pr: 900, branch: 'issue-338-lower', baseRef: 'main', position: 1, state: 'OPEN', draft: false, needsHuman: false, reviewed: true, headSha: LOWER_HEAD, review: REVIEW_OK }
const TOP = { pr: PR, branch: IMPL.branch, baseRef: LOWER.branch, position: 2, state: 'OPEN', draft: false, needsHuman: false, reviewed: false, headSha: sha('d'), review: null }
const stackOf = (...members) => ({ baseRef: members.find(m => m.pr === PR)?.baseRef ?? 'main', stackNumber: 925, members })
const STACK2 = stackOf(LOWER, TOP)
const STACK_CMD = `gh stack merge ${PR} --yes --squash`
const TWO_ISSUES = [
  { number: 904, title: 'a', areas: ['a'], openDeps: [], blockedReason: null, needsPlan: false },
  { number: 905, title: 'b', areas: ['b'], openDeps: [], blockedReason: null, needsPlan: false },
]
const UPPER_IMPL = { ...IMPL, pr: 907, branch: 'issue-905-y', worktree: 'D:/w/issue-905', baseRef: 'issue-904-x' }

test('スタック: 上の段は、下の段から順に取り込み、手元で Gradle を動かさずに全段の CI を待って gh stack merge でマージする', async () => {
  const r = await run({
    'stack-detect': [STACK2],
    'stack-check': [STACK2],
    'stack-sync': prompt => ({ outcome: 'merged', pushed: true, headSha: 'abc', worktree: prompt.includes('PR #900') ? 'D:/KiBi/.worktrees/issue-338' : 'D:/w/issue-904', summary: 'ok' }),
  })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('merge'), 0)
  assert.equal(r.count('stack-merge'), 1)
  const syncs = r.promptsOf('stack-sync')
  assert.deepEqual(syncs.map(p => p.opts.label), ['stack-sync:900', 'stack-sync:906'])
  assert.match(syncs[0].prompt, /`origin\/main` を取り込んで/)
  assert.match(syncs[1].prompt, /`origin\/issue-338-lower` を取り込んで/)
  // 取り込みは通常の push だけ。force を使うコマンドは使わないと書く
  for (const p of syncs) {
    assert.match(p.prompt, /force push はしない/)
    assert.match(p.prompt, /`gh stack sync`・`gh stack rebase`・`gh stack push`・`gh stack submit` は force-with-lease で push するので使わない/)
    assert.match(p.prompt, /Gradle は動かさない/)
  }
  const m = r.promptOf('stack-merge')
  assert.ok(m.includes(STACK_CMD))
  assert.match(m, /#900・#906/)
  assert.match(m, /`git merge origin\/issue-338-lower`/)
  // node --test を回すかは、一つ下の段との差分でなく、スタック全体（main との差分）で決める。下の段だけがワークフローを変えた組み合わせも拾う
  assert.match(m, /スタック全体の差分（`git diff --name-only origin\/main\.\.\.HEAD`）/)
  assert.doesNotMatch(m, /git diff --name-only origin\/issue-338-lower/)
  assert.doesNotMatch(m, /`gh pr merge \d+/)
  // 手元の build と GameTest はやめた（#985）。push してから全段の先頭のコミットの CI を待つ
  assert.doesNotMatch(m, /\.\/gradlew (build|:)|runGameTestServer/)
  assert.match(m, /headRefOid/)
  assert.match(m, /pass か skipping/)
  // この実行にない下の段は、上の段の流れが片付けと報告をする
  assert.equal(r.count('cleanup'), 2)
  assert.ok(r.promptsOf('cleanup').some(p => p.prompt.includes('.worktrees/issue-338')))
  assert.ok(r.promptsOf('stack-note').some(p => p.opts.label === 'stack-note:900'))
  assert.equal(r.count('cross-check'), 0)
  assert.deepEqual(r.issue.stack, { number: 925, prs: [900, 906], position: 2 })
})

test('スタック: gh stack merge が権限の判定で拒否されたら、確かめのあとで 1 回だけ聞き、下の段にはその PR を指す案内を付ける', async () => {
  const denied = fail('merge', 'head t2。build と両 GameTest は通った。CI: #900 run 1 pass、#906 run 2 pass', { stackMergeOutcome: 'permission_denied' })
  const r = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2], 'stack-merge': [denied] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-merge'), 1)
  assert.equal(r.count('cross-check'), 1)
  assert.equal(r.count('ask'), 1)
  assert.equal(r.result.questions.length, 1)
  assert.equal(r.result.questions[0].pr, PR)
  const check = r.promptOf('cross-check')
  assert.match(check, /権限の判定で拒否された/)
  assert.match(check, /回避の手段/)
  assert.ok(check.includes(STACK_CMD))
  assert.match(check, /スタックごとマージしてよいか/)
  // 権限の拒否のあとで、ほかの口（gh pr merge・merge-async）を試す段階はない
  assert.equal(r.count('merge'), 0)
  assert.equal(r.count('merge-flaky'), 0)
  const note = r.promptsOf('stack-note').find(p => p.opts.label === 'stack-note:900')
  assert.ok(note)
  assert.match(note.prompt, /論点は PR #906 で扱う/)
  // 案内のためだけに needs-human を付けない（人が論点の PR のラベルだけを外して resume したとき、互いを指し合って止まるため）
  assert.doesNotMatch(note.prompt, /--add-label/)
  assert.match(note.prompt, /ラベルは付けない/)
  assert.match(note.prompt, /needs-human を付けていない/)
  assert.equal(r.issue.stackPointer, PR)
})

test('スタック: 下の段に needs-human があれば、取り込みも確かめもせず、新しく聞かずに下の段の論点を指す', async () => {
  const waiting = stackOf({ ...LOWER, needsHuman: true }, TOP)
  const r = await run({ 'stack-detect': [waiting], 'stack-check': [waiting] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-sync'), 0)
  assert.equal(r.count('stack-merge'), 0)
  assert.equal(r.count('cross-check'), 0)
  assert.equal(r.count('ask'), 0)
  assert.equal(r.result.questions.length, 0)
  const note = r.promptsOf('stack-note').find(p => p.opts.label === `stack-note:${PR}`)
  assert.ok(note)
  assert.match(note.prompt, /論点は PR #900 で扱う/)
  assert.equal(r.issue.stackPointer, 900)
})

test('スタック: 一番上の段（この流れの PR）だけに needs-human があっても、取り込みもマージもせず、新しく聞かない（#1008）', async () => {
  const waiting = stackOf(LOWER, { ...TOP, needsHuman: true })
  const r = await run({ 'stack-detect': [waiting], 'stack-check': [waiting] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-sync'), 0)
  assert.equal(r.count('stack-merge'), 0)
  assert.equal(r.count('cross-check'), 0)
  assert.equal(r.count('ask'), 0)
  assert.equal(r.result.questions.length, 0)
  assert.equal(r.issue.stackPointer, PR)
  // この実行にない下の段には、一番上の段を指す案内を付ける。論点の PR そのものには案内を付けない
  const lower = r.promptsOf('stack-note').find(p => p.opts.label === 'stack-note:900')
  assert.ok(lower)
  assert.match(lower.prompt, new RegExp(`論点は PR #${PR} で扱う`))
  assert.ok(!r.promptsOf('stack-note').some(p => p.opts.label === `stack-note:${PR}`))
  assert.match(r.issue.mergeReason, new RegExp(`PR #${PR} に needs-human`))
  assert.doesNotMatch(r.issue.mergeReason, /下の段/)
})

test('スタック: 両方の段に needs-human があれば、一番下の段を指し、新しく聞かない（#1008）', async () => {
  const waiting = stackOf({ ...LOWER, needsHuman: true }, { ...TOP, needsHuman: true })
  const r = await run({ 'stack-detect': [waiting], 'stack-check': [waiting] })
  assert.equal(r.count('stack-sync'), 0)
  assert.equal(r.count('ask'), 0)
  assert.equal(r.issue.stackPointer, 900)
  assert.match(r.issue.mergeReason, /PR #900・PR #906/)
})

test('スタック: gh stack merge の直前に needs-human が付いていたら（labeled）、新しく聞かずに付いた段を指す（#1008）', async () => {
  const r = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2], 'stack-merge': [fail('labeled', 'PR #900 に needs-human', { labeledPr: 900 })] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('cross-check'), 0)
  assert.equal(r.count('ask'), 0)
  assert.equal(r.result.questions.length, 0)
  assert.equal(r.issue.stackPointer, 900)
  // スタックのマージの指示は、gh stack merge の前に全段のラベルを見る
  const p = r.promptOf('stack-merge')
  assert.ok(p.indexOf('--json labels') >= 0 && p.indexOf('--json labels') < p.indexOf(`\`gh stack merge ${PR} --yes --squash\` を 1 回だけ実行する`))
})

test('スタック: labeled の labeledPr がスタックの段でなければ、一番上の段を指す（#1008）', async () => {
  const r = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2], 'stack-merge': [fail('labeled', '付いていた', { labeledPr: null })] })
  assert.equal(r.count('ask'), 0)
  assert.equal(r.issue.stackPointer, PR)
})

test('スタック: 下の段が MERGED（部分マージのあと）なら、取り込まずに 1 回だけ聞く', async () => {
  const partial = stackOf({ ...LOWER, state: 'MERGED' }, TOP)
  const r = await run({ 'stack-detect': [partial], 'stack-check': [partial] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-sync'), 0)
  assert.equal(r.count('cross-check'), 1)
  assert.match(r.issue.mergeReason, /rebase（force push）が要る/)
})

test('スタック: マージの直前にスタックの形が変わっていたら、取り込まずに止まる', async () => {
  const third = { ...TOP, pr: 999, branch: 'issue-999-x', baseRef: TOP.branch, position: 3 }
  const r = await run({ 'stack-detect': [STACK2], 'stack-check': [stackOf(LOWER, TOP, third)] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-sync'), 0)
  assert.equal(r.count('stack-merge'), 0)
  assert.match(r.issue.mergeReason, /形が変わっていた/)
})

test('スタック: 取り込みが字面で解けない衝突なら、上の段に進まず止まる', async () => {
  const r = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2], 'stack-sync': [{ outcome: 'conflict', pushed: false, headSha: null, worktree: null, summary: 'Foo.kt' }] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-sync'), 1)
  assert.equal(r.count('stack-merge'), 0)
  assert.match(r.issue.mergeReason, /1 段目 PR #900 に main を取り込めなかった/)
})

// ---- スタックのマージの段階の CI の、不安定なテストの回し直し（#974） ----
// 下の段 PR #900 の CI が落ち、上の段 PR #906 は通っている形。回し直すのは落ちた段の run だけ
const STACK_CI_FAIL = fail('ci', 'PR #900 の build が落ちた（run 11）。PR #906 は通った')
const sstage = (pr, ci, extra = {}) => ({ pr, headSha: pr === 900 ? 'l2' : 't2', runId: ci === 'passed' ? null : (pr === 900 ? '11' : '12'), ci, issue: null, ...extra })
const S_FLAKY = { outcome: 'rerun', runId: '11', headSha: 't2', issue: 1100, summary: '#1100 に記録して回し直した', stages: [sstage(900, 'rerun', { issue: 1100 }), sstage(PR, 'passed')], gradleStillRunning: false, runningLogs: [] }
const S_NOT_FLAKY = { ...S_FLAKY, outcome: 'not_flaky', runId: null, issue: null, summary: 'PR #900 の変更が原因', stages: [sstage(900, 'failed'), sstage(PR, 'passed')] }
const S_PENDING = { ...S_FLAKY, outcome: 'pending', issue: null, summary: 'まだ終わっていない', stages: [sstage(900, 'pending'), sstage(PR, 'passed')] }
const S_MERGED = { ...MERGED, stackMergeOutcome: 'merged' }
const STACK_SYNC_AT = prompt => ({ outcome: 'merged', pushed: true, headSha: 'abc', worktree: prompt.includes('PR #900') ? 'D:/KiBi/.worktrees/issue-338' : 'D:/w/issue-904', summary: 'ok' })
const stackRun = over => run({ 'stack-detect': [STACK2], 'stack-check': [STACK2], 'stack-sync': STACK_SYNC_AT, 'stack-merge': [STACK_CI_FAIL], ...over })

test('スタック: 全段の CI のどれかが不安定なテストで落ちたら、stack-merge-flaky で回し直し、stack-merge-rerun でまとめてマージする（取り込みはやり直さない）', async () => {
  const r = await stackRun({ 'stack-merge-flaky': [S_FLAKY], 'stack-merge-rerun': [S_MERGED] })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('stack-merge'), 1)
  assert.equal(r.count('stack-merge-flaky'), 1)
  assert.equal(r.count('stack-merge-flaky-wait'), 0)
  assert.equal(r.count('stack-merge-rerun'), 1)
  // ふつうの PR の段階とは数えたものが混ざらない
  for (const k of ['merge', 'merge-flaky', 'merge-rerun']) assert.equal(r.count(k), 0, k)
  // 取り込み（stack-sync）は段の数のまま。呼び直しでやり直さない
  assert.equal(r.count('stack-sync'), 2)
  // この実行にない下の段の片付けと報告は残る
  assert.equal(r.count('cleanup'), 2)
  assert.ok(r.promptsOf('stack-note').some(p => p.opts.label === 'stack-note:900'))
  assert.equal(r.count('cross-check'), 0)
  assert.match(r.issue.mergeReason, /#1100/)
  assert.match(r.issue.mergeReason, /PR #900 の run 11/)
  assert.match(r.issue.mergeReason, /gh stack merge 906 --yes --squash/)
  assert.equal(r.promptsOf('stack-merge-rerun')[0].opts.label, `stack-merge-rerun:${PR}`)
})

test('スタック: 確かめの指示は、全段の PR を段ごとの先頭のコミットで見て、累積の差分で判断し、全段が不安定なときだけ回し直す', async () => {
  const r = await stackRun({ 'stack-merge-flaky': [S_FLAKY], 'stack-merge-rerun': [S_MERGED] })
  const p = r.promptOf('stack-merge-flaky')
  assert.match(p, /PR #900（ブランチ issue-338-lower、base main）/)
  assert.match(p, /PR #906（ブランチ issue-904-x、base issue-338-lower）/)
  assert.match(p, /\*\*その段の\*\* headRefOid/)
  assert.match(p, /一番上の段の worktree の HEAD で全段を引かない/)
  assert.ok(p.includes('git diff --name-only origin/main...origin/<その段のブランチ>'))
  assert.match(p, /CI が落ちた段が\*\*すべて\*\*/)
  assert.match(p, /1 段でも、PR の変更（累積の差分）が原因か、原因が分からないなら、どの段も回し直さず/)
  assert.match(p, /同じテストが 2 つの段で落ちたなら、記録の Issue は 1 つにする/)
  assert.match(p, /\*\*コードは直さず、コミットも push もしない\*\*/)
  // 条件と記録・回し直しは、ふつうの PR と同じ文
  const single = (await run({ merge: [CI_FAIL], 'merge-flaky': [FLAKY], 'merge-rerun': [MERGED] })).promptOf('merge-flaky')
  const criteria = /PR の変更と関係のない不安定なテスト（[^）]*）/.exec(single)[0]
  assert.ok(p.includes(criteria))
  assert.ok(p.includes('`gh run rerun <run-id> --failed` で落ちたジョブを回し直し'))
  assert.match(p, /stack-merge-flaky-build-\$n/)
  assert.doesNotMatch(p, /`gh stack merge \d+/)
  // 手元の再現は、落ちた段の先頭のコミットの木で見る。下の段の失敗は一番上の段の worktree で見ない
  assert.match(p, /\*\*落ちた段の先頭のコミット（その段の headSha）の木\*\*/)
  assert.match(p, /下の段の失敗を D:\/w\/issue-904 で確かめない/)
  assert.ok(p.includes('git worktree add --detach <リポジトリのルート>/.worktrees/stack-flaky-pr-<その段の PR> <その段の headSha>'))
  assert.match(p, /一番上の段の worktree の HEAD もブランチも変えずに/)
  // スキーマは段ごとの配列を持つ
  const schema = r.schemaOf('stack-merge-flaky')
  assert.ok(schema.required.includes('stages'))
  assert.ok(schema.required.includes('gradleStillRunning'))
  // 呼び直しの指示は、段ごとの run を並べ、自分では回し直さず、Gradle も取り込みのやり直しもない
  const rr = r.promptOf('stack-merge-rerun')
  assert.match(rr, /自分では `gh run rerun` しない/)
  assert.match(rr, /PR #900（先頭のコミット l2）: run 11 を回し直した/)
  assert.match(rr, /PR #906（先頭のコミット t2）: CI は通っていた/)
  assert.match(rr, /もう通っている段は待たない/)
  assert.match(rr, /下の段からの取り込みはやり直さない/)
  assert.ok(rr.includes(STACK_CMD))
  assert.doesNotMatch(rr, /\.\/gradlew (build|:)|runGameTestServer/)
})

for (const [name, f] of [['not_flaky', S_NOT_FLAKY], ['結果なし', null]]) {
  test(`スタック: 確かめが ${name} なら、stack-merge-rerun を呼ばずに止まって 1 回だけ聞く`, async () => {
    const r = await stackRun({ 'stack-merge-flaky': [f] })
    assert.equal(r.issue.status, 'needs_human')
    assert.equal(r.count('stack-merge-flaky'), 1)
    assert.equal(r.count('stack-merge-rerun'), 0)
    assert.equal(r.count('merge-flaky'), 0)
    assert.equal(r.count('cross-check'), 1)
    assert.equal(r.count('ask'), 1)
    assert.match(r.issue.mergeReason, /CI は回し直していない/)
  })
}

test('スタック: 回し直しのあとも CI が落ちたら、もう確かめずに止まる', async () => {
  const r = await stackRun({ 'stack-merge-flaky': [S_FLAKY], 'stack-merge-rerun': [fail('ci', '2 回目も PR #900 が落ちた')] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-merge-flaky'), 1)
  assert.equal(r.count('stack-merge-rerun'), 1)
  assert.equal(r.count('cross-check'), 1)
  assert.match(r.issue.mergeReason, /回し直しのあとの理由: 2 回目も PR #900 が落ちた/)
})

test('スタック: 2 つの段が両方とも落ちて両方を回し直すとき、run と Issue を段ごとに並べ、同じ Issue は 1 つにまとめる', async () => {
  const both = (i900, i906) => ({ ...S_FLAKY, issue: i900, stages: [sstage(900, 'rerun', { issue: i900 }), sstage(PR, 'rerun', { issue: i906 })] })
  // 別々のテスト（Issue が 2 つ）
  let r = await stackRun({ 'stack-merge-flaky': [both(1100, 1101)], 'stack-merge-rerun': [S_MERGED] })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('stack-merge-flaky'), 1)
  assert.equal(r.count('stack-merge-rerun'), 1)
  assert.match(r.issue.mergeReason, /PR #900 の run 11・PR #906 の run 12/)
  assert.match(r.issue.mergeReason, /#1100・#1101/)
  const rr = r.promptOf('stack-merge-rerun')
  assert.match(rr, /Issue #1100・#1101/)
  assert.match(rr, /PR #900（先頭のコミット l2）: run 11 を回し直した、PR #906（先頭のコミット t2）: run 12 を回し直した/)
  // 同じテスト（同じ Issue）は 1 つだけ
  r = await stackRun({ 'stack-merge-flaky': [both(1100, 1100)], 'stack-merge-rerun': [S_MERGED] })
  assert.equal(r.issue.status, 'merged')
  assert.match(r.issue.mergeReason, /PR #900 の run 11・PR #906 の run 12/)
  assert.match(r.issue.mergeReason, /#1100/)
  assert.doesNotMatch(r.issue.mergeReason, /#1100・#1100/)
  assert.match(r.promptOf('stack-merge-rerun'), /Issue #1100）/)
  assert.doesNotMatch(r.promptOf('stack-merge-rerun'), /#1100・#1100/)
})

test('スタック: pending → 待ったあとに不安定なテストで落ちたら、確かめ直して回し直し、マージまで進む', async () => {
  const r = await stackRun({ 'stack-merge-flaky': [S_PENDING, S_FLAKY], 'stack-merge-rerun': [fail('ci', '待ったあとに落ちた'), S_MERGED] })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('stack-merge-flaky'), 2)
  assert.equal(r.count('stack-merge-rerun'), 2)
  assert.equal(r.count('stack-sync'), 2)
  assert.doesNotMatch(r.promptsOf('stack-merge-rerun')[0].prompt, /不安定なテスト（Issue/)
  assert.match(r.promptsOf('stack-merge-rerun')[0].prompt, /PR #900（先頭のコミット l2）: run 11 がまだ終わっていなかった/)
})

test('スタック: pending → 待ったあとの確かめがまた pending なら、もう待たずに止まる', async () => {
  const r = await stackRun({ 'stack-merge-flaky': [S_PENDING, S_PENDING], 'stack-merge-rerun': [fail('ci', '待ったあとに落ちた')] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-merge-flaky'), 2)
  assert.equal(r.count('stack-merge-rerun'), 1)
})

test('スタック: 待ったあとに 2 回目の回し直しまで落ちたら、それ以上は確かめない（回し直しはスタック全体で 1 回）', async () => {
  const r = await stackRun({ 'stack-merge-flaky': [S_PENDING, S_FLAKY, S_FLAKY], 'stack-merge-rerun': [fail('ci', 'a'), fail('ci', 'b')] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-merge-flaky'), 2)
  assert.equal(r.count('stack-merge-rerun'), 2)
})

test('スタック: 回し直しのあとの stack-merge が権限の判定で拒否されたら、1 回だけ聞き、下の段に案内を付ける', async () => {
  const denied = fail('merge', 'CI: #900 run 11 pass（試行 2）、#906 run 12 pass', { stackMergeOutcome: 'permission_denied' })
  const r = await stackRun({ 'stack-merge-flaky': [S_FLAKY], 'stack-merge-rerun': [denied] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('cross-check'), 1)
  assert.equal(r.count('ask'), 1)
  const check = r.promptOf('cross-check')
  assert.match(check, /権限の判定で拒否された/)
  assert.match(check, /回避の手段/)
  assert.match(check, /#1100/)
  for (const k of ['merge', 'merge-flaky', 'merge-rerun']) assert.equal(r.count(k), 0, k)
  const note = r.promptsOf('stack-note').find(p => p.opts.label === 'stack-note:900')
  assert.ok(note)
  assert.match(note.prompt, /論点は PR #906 で扱う/)
  assert.equal(r.issue.stackPointer, PR)
})

test('スタック: 回し直しのあとの stack-merge で needs-human が付いていた（labeled）ら、新しく聞かずに付いた段を指す', async () => {
  const r = await stackRun({ 'stack-merge-flaky': [S_FLAKY], 'stack-merge-rerun': [fail('labeled', 'PR #900 に needs-human', { labeledPr: 900 })] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('cross-check'), 0)
  assert.equal(r.issue.stackPointer, 900)
})

test('スタック: 確かめが not_flaky で gradleStillRunning=true なら、stack-merge-flaky-wait で待ってやり直す', async () => {
  const r = await stackRun({ 'stack-merge-flaky': [{ ...S_NOT_FLAKY, ...PENDING }], 'stack-merge-flaky-wait': [S_FLAKY], 'stack-merge-rerun': [S_MERGED] })
  assert.equal(r.count('stack-merge-flaky-wait'), 1)
  assert.equal(r.count('merge-flaky-wait'), 0)
  assert.equal(r.issue.status, 'merged')
  assert.match(r.promptOf('stack-merge-flaky-wait'), /stack-merge-flaky-wait-build-\$n/)
})

test('スタック: 確かめが rerun で gradleStillRunning=true なら、待つやり直しをせずに stack-merge-rerun に進む', async () => {
  const r = await stackRun({ 'stack-merge-flaky': [{ ...S_FLAKY, ...PENDING }], 'stack-merge-rerun': [S_MERGED] })
  assert.equal(r.count('stack-merge-flaky-wait'), 0)
  assert.equal(r.count('stack-merge-rerun'), 1)
  assert.equal(r.issue.status, 'merged')
})

test('スタック: 回し直しのあとの stack-merge-rerun が結果を返さなければ、呼び直さずに止まり、取り込みの記述と下の段への案内が残る', async () => {
  const r = await stackRun({ 'stack-merge-flaky': [S_FLAKY], 'stack-merge-rerun': [null] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-merge-flaky'), 1)
  assert.equal(r.count('stack-merge-rerun'), 1)
  assert.equal(r.count('stack-sync'), 2)
  for (const k of ['merge', 'merge-flaky', 'merge-rerun']) assert.equal(r.count(k), 0, k)
  // mergeStackTop の最後の return に流れ、取り込みの記述（prefix）と回し直しの記述が並ぶ
  assert.match(r.issue.mergeReason, /下の段から順に取り込んだ/)
  assert.match(r.issue.mergeReason, /#1100/)
  assert.match(r.issue.mergeReason, /回し直しのあとのマージの段階が失敗した/)
  // マージしていないので、下の段は片付けず、論点（一番上の段）を指す案内だけを付ける
  assert.equal(r.count('cleanup'), 0)
  assert.equal(r.count('cross-check'), 1)
  assert.equal(r.count('ask'), 1)
  const note = r.promptsOf('stack-note').find(p => p.opts.label === 'stack-note:900')
  assert.ok(note)
  assert.match(note.prompt, /論点は PR #906 で扱う/)
  assert.match(note.prompt, /回し直しのあとのマージの段階が失敗した/)
  assert.equal(r.issue.stackPointer, PR)
})

test('スタック: stack-merge-flaky-wait でも Gradle を待たずに返したら、回し直さずに止まり、取り込みの記述と下の段への案内が残る', async () => {
  const r = await stackRun({ 'stack-merge-flaky': [{ ...S_NOT_FLAKY, ...PENDING }], 'stack-merge-flaky-wait': [{ ...S_NOT_FLAKY, ...PENDING }] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-merge-flaky'), 1)
  assert.equal(r.count('stack-merge-flaky-wait'), 1)
  assert.equal(r.count('stack-merge-rerun'), 0)
  assert.equal(r.count('merge-flaky-wait'), 0)
  assert.equal(r.count('stack-sync'), 2)
  assert.match(r.issue.mergeReason, /下の段から順に取り込んだ/)
  assert.match(r.issue.mergeReason, /不安定なテストかの確かめの段階が、Gradle の終わりを待たずに 2 回返した（動いていたログ: merge-build-2\.log）/)
  assert.match(r.issue.mergeReason, /CI は回し直していない/)
  assert.equal(r.count('cleanup'), 0)
  assert.equal(r.count('cross-check'), 1)
  assert.equal(r.count('ask'), 1)
  const note = r.promptsOf('stack-note').find(p => p.opts.label === 'stack-note:900')
  assert.ok(note)
  assert.match(note.prompt, /論点は PR #906 で扱う/)
  assert.equal(r.issue.stackPointer, PR)
})

test('スタック: CI 以外の失敗（failedStep=merge・conflict）では、確かめに回さない', async () => {
  for (const step of ['merge', 'conflict']) {
    const r = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2], 'stack-merge': [fail(step, 'x', { stackMergeOutcome: step === 'merge' ? 'github_rejected' : null })] })
    assert.equal(r.count('stack-merge-flaky'), 0, step)
    assert.equal(r.count('stack-merge-rerun'), 0, step)
  }
})

test('スタック: 同じ実行の 2 つの Issue のスタックで回し直しても、上の段の流れが 1 回でまとめてマージし、両方 merged になる', async () => {
  const low = { ...LOWER, pr: 906, branch: 'issue-904-x' }
  const up = { ...TOP, pr: 907, branch: 'issue-905-y', baseRef: 'issue-904-x' }
  const members = [low, up]
  const r = await run({
    select: [{ issues: TWO_ISSUES }],
    implement: prompt => prompt.includes('Issue #904') ? IMPL : UPPER_IMPL,
    'stack-detect': prompt => ({ stackNumber: 925, members, baseRef: prompt.includes('PR #907') ? 'issue-904-x' : 'main' }),
    'stack-check': () => ({ stackNumber: 925, members, baseRef: 'issue-904-x' }),
    'stack-merge': [fail('ci', 'PR #906 の build が落ちた')],
    'stack-merge-flaky': [{ ...S_FLAKY, stages: [sstage(906, 'rerun', { issue: 1100 }), sstage(907, 'passed')] }],
    'stack-merge-rerun': [S_MERGED],
  }, { issues: [904, 905] })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(byIssue[904].status, 'merged')
  assert.equal(byIssue[905].status, 'merged')
  assert.equal(r.count('stack-merge-flaky'), 1)
  assert.equal(r.promptsOf('stack-merge-flaky')[0].opts.label, 'stack-merge-flaky:907')
  assert.equal(r.count('stack-merge-rerun'), 1)
  assert.equal(r.count('stack-sync'), 2)
  assert.equal(r.count('cross-check'), 0)
})

test('スタック: base が main でなく、スタックにも属さない PR はマージせずに聞く', async () => {
  const r = await run({ 'stack-detect': [{ baseRef: 'issue-338-lower', stackNumber: null, members: [] }] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('merge'), 0)
  assert.equal(r.count('stack-merge'), 0)
  assert.equal(r.count('cross-check'), 1)
  assert.match(r.promptOf('cross-check'), /gh stack link/)
})

test('スタック: 下の段で、上の段がこの実行にないなら、この PR だけではマージせず、聞かない', async () => {
  const lower = { ...LOWER, pr: PR, branch: IMPL.branch }
  const upper = { ...TOP, pr: 950, branch: 'issue-950-up', baseRef: IMPL.branch }
  const r = await run({ 'stack-detect': [{ baseRef: 'main', stackNumber: 925, members: [lower, upper] }] })
  assert.equal(r.issue.status, 'ready')
  assert.equal(r.count('merge'), 0)
  assert.equal(r.count('stack-merge'), 0)
  assert.equal(r.count('cross-check'), 0)
  assert.equal(r.issue.question, null)
  assert.match(r.issue.mergeReason, /上の段 PR #950 と一緒に/)
})

test('スタック: ふつうのマージの手順は、gh pr merge の前にスタックになっていないかを確かめる', async () => {
  const r = await run()
  assert.equal(r.count('stack-detect'), 1)
  assert.match(r.promptOf('merge'), /\.stack/)
  assert.match(r.promptOf('merge'), /スタックの PR になっている/)
})

test('スタック: 実装の指示に、base を main 以外にしたら gh stack link で紐づけることが入る', async () => {
  // base は実装の段階が選び（baseRef）、PR を作る通しの確認の段階が紐づける（#1144）
  const r = await run({ implement: [{ ...IMPL, status: 'implemented', pr: null, baseRef: 'issue-338-lower' }], 'implement-check': [{ ...CHECK_OK, pr: PR }] })
  assert.match(r.promptOf('implement'), /baseRef にそのブランチ名を入れる/)
  assert.match(r.promptOf('implement-check'), /--base issue-338-lower/)
  assert.match(r.promptOf('implement-check'), /gh stack link <下の PR の番号> <この PR の番号>/)
  const main = await run({ implement: [{ ...IMPL, status: 'implemented', pr: null, baseRef: 'main' }], 'implement-check': [{ ...CHECK_OK, pr: PR }] })
  assert.match(main.promptOf('implement-check'), /--base main/)
  assert.doesNotMatch(main.promptOf('implement-check'), /gh stack link/)
})

test('スタック: CI の段階の衝突は、上の段では main ではなく base（下の段のブランチ）を取り込む', async () => {
  const r = await run({
    implement: [{ ...IMPL, baseRef: 'issue-338-lower' }],
    ci: [CONFLICT, OK_CI],
    conflict: [{ outcome: 'merged', pushed: true, summary: 'ok', gradleStillRunning: false, runningLogs: [] }],
    'stack-detect': [STACK2],
    'stack-check': [STACK2],
  })
  const p = r.promptOf('conflict')
  assert.match(p, /`git merge origin\/issue-338-lower`/)
  assert.doesNotMatch(p, /`git merge origin\/main`/)
  assert.equal(r.issue.status, 'merged')
})

test('スタック: base が main の PR の衝突の取り込みは、今までどおり main を取り込む', async () => {
  const r = await run({
    ci: [CONFLICT, OK_CI],
    conflict: [{ outcome: 'merged', pushed: true, summary: 'ok', gradleStillRunning: false, runningLogs: [] }],
  })
  assert.match(r.promptOf('conflict'), /`git merge origin\/main`/)
})

// 同じ実行の中で、Issue #904（PR #906。下の段）と Issue #905（PR #907。上の段）がスタックになる
test('スタック: 同じ実行の 2 つの Issue が下と上の段なら、詰まらずに上の段の流れが 1 回でまとめてマージし、両方 merged になる', async () => {
  const low = { ...LOWER, pr: 906, branch: 'issue-904-x' }
  const up = { ...TOP, pr: 907, branch: 'issue-905-y', baseRef: 'issue-904-x' }
  const members = [low, up]
  const r = await run({
    select: [{ issues: TWO_ISSUES }],
    implement: prompt => prompt.includes('Issue #904') ? IMPL : UPPER_IMPL,
    'stack-detect': prompt => ({ stackNumber: 925, members, baseRef: prompt.includes('PR #907') ? 'issue-904-x' : 'main' }),
    'stack-check': () => ({ stackNumber: 925, members, baseRef: 'issue-904-x' }),
  }, { issues: [904, 905] })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(byIssue[904].status, 'merged')
  assert.equal(byIssue[905].status, 'merged')
  assert.equal(r.count('stack-merge'), 1)
  assert.equal(r.promptsOf('stack-merge')[0].opts.label, 'stack-merge:907')
  assert.equal(r.count('merge'), 0)
  assert.deepEqual(r.promptsOf('stack-sync').map(p => p.opts.label), ['stack-sync:906', 'stack-sync:907'])
  // 下の段の worktree は、この実行の実装の結果のものを使う
  assert.match(r.promptsOf('stack-sync')[0].prompt, /worktree D:\/w\/issue-904 で作業する/)
  // 片付けは、それぞれの流れが自分の worktree に 1 回ずつ
  assert.equal(r.count('cleanup'), 2)
  assert.equal(r.count('cross-check'), 0)
})

test('スタック: 同じ実行の下の段がマージしてよいところまで進まなければ、上の段は確かめずに止まり、新しく聞かない', async () => {
  const low = { ...LOWER, pr: 906, branch: 'issue-904-x' }
  const up = { ...TOP, pr: 907, branch: 'issue-905-y', baseRef: 'issue-904-x' }
  const r = await run({
    select: [{ issues: TWO_ISSUES }],
    implement: prompt => prompt.includes('Issue #904') ? IMPL : UPPER_IMPL,
    // 下の段（PR #906）の CI だけが落ち続ける
    ci: prompt => prompt.includes('PR #906') ? { passed: false, mergeable: 'MERGEABLE', failingChecks: ['build'], failureLog: 'boom' } : OK_CI,
    'ci-fix': () => ({ pushed: false, rerun: false, summary: '直せない', gradleStillRunning: false, runningLogs: [] }),
    'stack-detect': () => ({ stackNumber: 925, baseRef: 'issue-904-x', members: [low, up] }),
  }, { issues: [904, 905] })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(byIssue[905].status, 'needs_human')
  assert.equal(byIssue[905].stackPointer, 906)
  assert.equal(r.count('stack-sync'), 0)
  assert.equal(r.count('stack-merge'), 0)
  // 人への質問は、下の段の自分の論点の 1 つだけ
  assert.equal(r.count('cross-check'), 1)
  assert.equal(r.result.questions.length, 1)
  assert.equal(r.result.questions[0].pr, 906)
  assert.ok(r.promptsOf('stack-note').some(p => p.opts.label === 'stack-note:907' && /論点は PR #906 で扱う/.test(p.prompt)))
})

test('スタック: 同じ実行の上の段が止まったら、下の段は上の段の論点を指し、新しく聞かない', async () => {
  const low = { ...LOWER, pr: 906, branch: 'issue-904-x' }
  const up = { ...TOP, pr: 907, branch: 'issue-905-y', baseRef: 'issue-904-x' }
  const members = [low, up]
  const denied = fail('merge', '拒否', { stackMergeOutcome: 'permission_denied' })
  const r = await run({
    select: [{ issues: TWO_ISSUES }],
    implement: prompt => prompt.includes('Issue #904') ? IMPL : UPPER_IMPL,
    'stack-detect': () => ({ stackNumber: 925, members, baseRef: 'main' }),
    'stack-check': () => ({ stackNumber: 925, members, baseRef: 'issue-904-x' }),
    'stack-merge': [denied],
  }, { issues: [904, 905] })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(byIssue[904].status, 'needs_human')
  assert.equal(byIssue[905].status, 'needs_human')
  assert.equal(r.count('cross-check'), 1)
  assert.equal(r.result.questions.length, 1)
  assert.equal(r.result.questions[0].pr, 907)
  assert.ok(r.promptsOf('stack-note').some(p => p.opts.label === 'stack-note:906' && /論点は PR #907 で扱う/.test(p.prompt)))
})

test('スタック: 同じ実行で上の段の Issue が下の段に依存していたら、互いに待たずに終わる', async () => {
  const low = { ...LOWER, pr: PR, branch: IMPL.branch }
  const up = { ...TOP, pr: 907, branch: 'issue-905-y', baseRef: IMPL.branch }
  const r = await run({
    select: [{ issues: [TWO_ISSUES[0], { ...TWO_ISSUES[1], openDeps: [904] }] }],
    implement: prompt => prompt.includes('Issue #904') ? IMPL : UPPER_IMPL,
    'stack-detect': () => ({ stackNumber: 925, baseRef: 'main', members: [low, up] }),
  }, { issues: [904, 905] })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(byIssue[904].status, 'ready')
  assert.equal(byIssue[905].status, 'blocked')
  // 「この実行にない」の分岐ではなく、依存の分岐で待たずに終わる（上の段の流れは、依存先の終わりを待っていて、PR をまだ登録していない）
  assert.match(byIssue[904].mergeReason, /「依存: #904」/)
  assert.doesNotMatch(byIssue[904].mergeReason, /この実行にない|と一緒に/)
  assert.ok(r.logs.some(l => l.includes('上の段の Issue #905 がこの Issue に依存している')))
})

test('スタック: 推移的な依存（上の段 → 別の Issue → 下の段）でも、下の段は上の段を待たない', async () => {
  const low = { ...LOWER, pr: PR, branch: IMPL.branch }
  const up = { ...TOP, pr: 907, branch: 'issue-905-y', baseRef: IMPL.branch }
  const mid = { number: 903, title: 'm', areas: ['c'], openDeps: [904], blockedReason: null, needsPlan: false }
  const r = await run({
    select: [{ issues: [TWO_ISSUES[0], mid, { ...TWO_ISSUES[1], openDeps: [903] }] }],
    implement: prompt => prompt.includes('Issue #904') ? IMPL : UPPER_IMPL,
    'stack-detect': () => ({ stackNumber: 925, baseRef: 'main', members: [low, up] }),
  }, { issues: [904, 903, 905] })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(byIssue[904].status, 'ready')
  assert.match(byIssue[904].mergeReason, /「依存: #904」/)
})

test('スタック: 下の段の Issue が一番上の段の Issue に依存していたら、上の段は待たずに止まる（互いに待たない）', async () => {
  const low = { ...LOWER, pr: PR, branch: IMPL.branch }
  const up = { ...TOP, pr: 907, branch: 'issue-905-y', baseRef: IMPL.branch }
  const r = await run({
    select: [{ issues: [{ ...TWO_ISSUES[0], openDeps: [905] }, TWO_ISSUES[1]] }],
    implement: prompt => prompt.includes('Issue #905') ? UPPER_IMPL : IMPL,
    'stack-detect': () => ({ stackNumber: 925, baseRef: 'main', members: [low, up] }),
    'stack-check': () => ({ stackNumber: 925, baseRef: 'main', members: [low, up] }),
  }, { issues: [904, 905] })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(byIssue[905].status, 'needs_human')
  assert.match(byIssue[905].mergeReason, /「依存: #905」/)
  assert.equal(r.count('stack-sync'), 0)
  assert.equal(byIssue[904].status, 'blocked')
})

// ---- 同じ実行の 2 段が、同じ area・window が埋まっているなどで、片方の流れが PR を登録する前に、もう片方がマージの段階に来る形 ----
const SAME_AREA = [
  { number: 904, title: 'a', areas: ['tooling'], openDeps: [], blockedReason: null, needsPlan: false },
  { number: 905, title: 'b', areas: ['tooling'], openDeps: [], blockedReason: null, needsPlan: false },
]
const lowStep = { ...LOWER, pr: 906, branch: 'issue-904-x' }
const upStep = { ...TOP, pr: 907, branch: 'issue-905-y', baseRef: 'issue-904-x' }
const SAME_AREA_BASE = {
  implement: prompt => prompt.includes('Issue #904') ? IMPL : UPPER_IMPL,
  'stack-detect': () => ({ stackNumber: 925, baseRef: 'issue-904-x', members: [lowStep, upStep] }),
  'stack-check': () => ({ stackNumber: 925, baseRef: 'issue-904-x', members: [lowStep, upStep] }),
}
const LOWER_CI_FAILS = {
  ci: prompt => prompt.includes('PR #906') ? { passed: false, mergeable: 'MERGEABLE', failingChecks: ['build'], failureLog: 'boom' } : OK_CI,
  'ci-fix': () => ({ pushed: false, rerun: false, summary: '直せない', gradleStillRunning: false, runningLogs: [] }),
}

test('スタック: 上の段が先にロックを取り（同じ area・window: 1）、下の段が未登録でも、上の段は下の段の知らせを待ってから取り込む', async () => {
  const r = await run({ ...SAME_AREA_BASE, select: [{ issues: [SAME_AREA[1], SAME_AREA[0]] }] }, { issues: [905, 904], window: 1 })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(byIssue[904].status, 'merged')
  assert.equal(byIssue[905].status, 'merged')
  assert.equal(r.count('stack-merge'), 1)
  // 下の段（PR #906）の CI が済んでから、取り込みが始まる
  const lastLowerCi = Math.max(...r.prompts.map((p, i) => p.kind === 'ci' && p.prompt.includes('PR #906') ? i : -1))
  const firstSync = r.prompts.findIndex(p => p.kind === 'stack-sync')
  assert.ok(lastLowerCi >= 0 && firstSync > lastLowerCi, `下の段の CI(${lastLowerCi}) の後に取り込み(${firstSync})`)
  assert.equal(r.count('cleanup'), 2)
  assert.equal(r.count('cross-check'), 0)
})

test('スタック: 上の段が先にロックを取り、下の段の CI が落ち続けるなら、上の段は取り込みも確かめもマージもしない', async () => {
  const r = await run({ ...SAME_AREA_BASE, ...LOWER_CI_FAILS, select: [{ issues: [SAME_AREA[1], SAME_AREA[0]] }] }, { issues: [905, 904], window: 1 })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(byIssue[905].status, 'needs_human')
  assert.equal(byIssue[905].stackPointer, 906)
  assert.equal(r.count('stack-sync'), 0)
  assert.equal(r.count('stack-merge'), 0)
  assert.equal(r.count('cross-check'), 1)
})

test('スタック: 下の段が先にロックを取り、上の段が未登録でも、下の段は上の段の結果を待ち、上の段がスタックごとマージして両方 merged になる', async () => {
  const r = await run({ ...SAME_AREA_BASE, select: [{ issues: SAME_AREA }] }, { issues: [904, 905], window: 1 })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(byIssue[904].status, 'merged')
  assert.equal(byIssue[905].status, 'merged')
  assert.equal(r.count('stack-merge'), 1)
  assert.equal(r.promptsOf('stack-merge')[0].opts.label, 'stack-merge:907')
  assert.equal(r.count('merge'), 0)
  // どちらも自分の worktree を片付ける（下の段が「マージせず」で返して片付けない形にならない）
  assert.equal(r.count('cleanup'), 2)
  assert.doesNotMatch(byIssue[904].mergeReason, /この実行にない/)
})

test('スタック: resume の 2 段（同じ area・window: 1）も、PR を登録する前から、この実行の段として扱う', async () => {
  const resume = prompt => {
    const isLow = prompt.includes('PR #906')
    return { ok: true, title: 't', areas: ['tooling'], branch: isLow ? 'issue-904-x' : 'issue-905-y', worktree: isLow ? 'D:/w/issue-904' : 'D:/w/issue-905', publicApiChanged: false, touchesConcurrency: false, summary: 's', baseRef: isLow ? 'main' : 'issue-904-x' }
  }
  const r = await run({ ...SAME_AREA_BASE, ...LOWER_CI_FAILS, resume }, { resume: [{ issue: 905, pr: 907 }, { issue: 904, pr: 906 }], window: 1 })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(byIssue[905].status, 'needs_human')
  assert.equal(r.count('stack-sync'), 0)
  assert.equal(r.count('stack-merge'), 0)
})

// ---- 下の段の論点の案内（needs-human を付けない） ----
test('スタック: 上の段が止まって質問したら、下の段には案内だけでラベルを付けず、人が上の段のラベルだけを外せば続けられる', async () => {
  const denied = fail('merge', '拒否', { stackMergeOutcome: 'permission_denied' })
  const first = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2], 'stack-merge': [denied] })
  assert.equal(first.issue.status, 'needs_human')
  const notes = first.promptsOf('stack-note')
  assert.ok(notes.length >= 1)
  for (const n of notes) assert.doesNotMatch(n.prompt, /add-label/, n.opts.label)
  // 続き: 上の段の needs-human だけが外れた状態（下の段には付いていない）。取り込み・確かめ・マージまで進む
  const second = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2] })
  assert.equal(second.issue.status, 'merged')
  assert.equal(second.count('stack-sync'), 2)
})

// ---- この実行にない下の段のレビュー（#936） ----
test('スタック: この実行にない下の段が、自動レビューを通った記録がなければ、取り込みも確かめもせず、一番上の段で 1 回だけ聞く', async () => {
  const unreviewed = stackOf({ ...LOWER, reviewed: false }, TOP)
  const r = await run({ 'stack-detect': [unreviewed], 'stack-check': [unreviewed] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-sync'), 0)
  assert.equal(r.count('stack-merge'), 0)
  assert.equal(r.count('cross-check'), 1)
  assert.equal(r.count('ask'), 1)
  assert.match(r.issue.mergeReason, /レビューなしで main に入る/)
  assert.match(r.promptOf('stack-detect'), /reviewed/)
  assert.match(r.promptOf('stack-detect'), /## 自動レビューの結果/)
})

test('スタック: レビューの記録（reviewed）はスキーマの必須で、この実行の流れがレビューする下の段には求めない', async () => {
  const r = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2] })
  assert.ok(r.schemaOf('stack-detect').properties.members.items.required.includes('reviewed'))
  const low = { ...LOWER, pr: 906, branch: 'issue-904-x', reviewed: false }
  const up = { ...TOP, pr: 907, branch: 'issue-905-y', baseRef: 'issue-904-x', reviewed: false }
  const same = await run({
    select: [{ issues: TWO_ISSUES }],
    implement: prompt => prompt.includes('Issue #904') ? IMPL : UPPER_IMPL,
    'stack-detect': () => ({ stackNumber: 925, baseRef: 'issue-904-x', members: [low, up] }),
    'stack-check': () => ({ stackNumber: 925, baseRef: 'issue-904-x', members: [low, up] }),
  }, { issues: [904, 905] })
  assert.equal(same.result.results.find(x => x.issue === 905).status, 'merged')
})

// ---- 下の段のレビューの記録を、コミットの親と木で確かめる（#1010） ----
const withReview = (review, extra = {}) => stackOf({ ...LOWER, ...extra, review: review === null ? null : { ...REVIEW_OK, ...review } }, TOP)
for (const [name, st, why] of [
  ['件名が「Merge …」でも親が 1 つのコミット', withReview({ laterCommits: [{ ...CLEAN_MERGE, parentCount: 1, secondParent: null, secondParentInBase: false, mergeTreeClean: false, mergeTreeMatches: false }] }), /取り込みのマージ（親が 2 つ）でない/],
  ['衝突を解いたマージ（merge-tree が衝突）', withReview({ laterCommits: [{ ...CLEAN_MERGE, mergeTreeClean: false, mergeTreeMatches: false }] }), /衝突の解消か余分な変更を含む/],
  ['木が自動マージと違うマージ（片側を丸ごと採った解消・-s ours・余分な変更）', withReview({ laterCommits: [{ ...CLEAN_MERGE, mergeTreeMatches: false }] }), /衝突の解消か余分な変更を含む/],
  ['3 つ以上の親のマージ', withReview({ laterCommits: [{ ...CLEAN_MERGE, parentCount: 3 }] }), /親が 2 つ）でない（親 3 個）/],
  ['2 つ目の親が base から辿れないマージ', withReview({ laterCommits: [{ ...CLEAN_MERGE, secondParent: sha('9'), secondParentInBase: false }] }), /2 つ目の親が、base から辿れない/],
  ['先頭のコミットを書いていない古いコメント', withReview({ reviewedSha: null, objectsPresent: false, reviewedIsAncestor: false, laterCount: null, laterCommits: [] }), /先頭のコミットが書かれていない/],
  ['先頭のコミットが「不明」', withReview({ reviewedSha: '不明' }), /先頭のコミットが書かれていない/],
  ['書かれた先頭のコミットが今の head の祖先でない（force push など）', withReview({ reviewedIsAncestor: false }), /今の head の祖先でない/],
  ['数えたコミットの数と、載せたコミットの数が合わない', withReview({ laterCount: 2 }), /コミットの数（2）と、材料に載ったコミットの数（1）が合わない/],
  ['材料の head が段の先頭のコミットと違う', withReview({ headRefOid: sha('9') }), /段の先頭のコミット/],
  ['コミットが手元になく確かめられない', withReview({ objectsPresent: false }), /確かめられなかった/],
  ['結論が「人の確認が必要」', withReview({ conclusionOk: false }), /結論が「マージ可能」でない/],
  ['コメントがない', withReview({ commentFound: false }), /コメントがない/],
  ['材料がない（エージェントの reviewed=true だけ）', withReview(null), /判定の材料（review）がない/],
  ['材料は揃っているが、エージェントが reviewed=false を返した', withReview({}, { reviewed: false }), /reviewed=false を返した/],
]) {
  test(`#1010 スタック: この実行にない下の段は、${name}なら、レビュー済みにせず取り込みも確かめもせずに止まる`, async () => {
    const r = await run({ 'stack-detect': [st], 'stack-check': [st] })
    assert.equal(r.issue.status, 'needs_human')
    assert.equal(r.count('stack-sync'), 0)
    assert.equal(r.count('stack-merge'), 0)
    assert.match(r.issue.mergeReason, /レビューなしで main に入る/)
    assert.match(r.issue.mergeReason, why)
  })
}

test('#1010 スタック: レビューの後が衝突のない取り込みのマージだけなら（合わせ直しのマージが続いても、後のコミットがなくても）、今までどおりマージする', async () => {
  const m2 = sha('f')
  // 2 つ目の親が同じ集合の中（push が断られて origin/<branch> を合わせ直したマージ）も通す
  const chained = withReview({ laterCount: 2, laterCommits: [{ ...CLEAN_MERGE, secondParent: m2, secondParentInBase: false }, { ...CLEAN_MERGE, sha: m2 }] })
  const none = withReview({ headRefOid: REVIEWED_AT, laterCount: 0, laterCommits: [] }, { headSha: REVIEWED_AT })
  for (const st of [STACK2, chained, none]) {
    const r = await run({ 'stack-detect': [st], 'stack-check': [st] })
    assert.equal(r.issue.status, 'merged')
    assert.equal(r.count('stack-merge'), 1)
  }
})

test('#1010 判定の指示: 件名・作った時刻でなく、書かれた先頭のコミットからの親と、衝突のない自動マージの木で確かめ、base の分を除いて数える', async () => {
  const r = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2] })
  const p = r.promptOf('stack-detect')
  assert.match(p, /git merge-tree --write-tree <c>\^1 <c>\^2/)
  assert.match(p, /git merge-base --is-ancestor <reviewedSha> <headRefOid>/)
  assert.match(p, /git rev-list <headRefOid> \^<reviewedSha> \^<baseRefOid>/)
  assert.match(p, /git rev-list --count <headRefOid> \^<reviewedSha> \^<baseRefOid>/)
  assert.match(p, /git cat-file -e/)
  assert.match(p, /`git diff-tree --cc` で代えない/)
  assert.match(p, /件名・`committedDate`・コメントの `createdAt` は判定に使わない/)
  assert.doesNotMatch(p, /headline が `Merge ` で始まる/)
  assert.doesNotMatch(p, /--json [^`]*commits/)
  // 読むだけの段階のまま（fetch で参照を更新するだけ）
  assert.match(p, /checkout・merge・reset・commit・push はしない/)
  const schema = r.schemaOf('stack-detect').properties.members.items
  assert.ok(schema.properties.review)
  assert.ok(!schema.required.includes('review'))
  assert.ok(schema.properties.review.properties.laterCommits.items.required.includes('mergeTreeMatches'))
})

test('#1010 報告: 「## 自動レビューの結果」に、CI 待ちが前後で同じと確かめた先頭のコミットを書く（なければ「不明」）', async () => {
  const head = sha('1')
  const r = await run({ ci: [{ ...OK_CI, headSha: head.toUpperCase() }] })
  assert.ok(r.promptOf('report').includes(`- 先頭のコミット: \`${head}\``))
  assert.match(r.promptOf('report'), /投稿するときの `headRefOid` を読んで書き直さない/)
  for (const bad of [undefined, null, 'abc', '不明']) {
    const x = await run({ ci: [{ ...OK_CI, headSha: bad }] })
    assert.ok(x.promptOf('report').includes('- 先頭のコミット: `不明`'), String(bad))
  }
  // CI 待ちには、チェックの前後で headRefOid を取り、同じときだけ入れるよう指示する。スキーマの必須は増やさない
  assert.match(r.promptOf('ci'), /直前と直後に 1 回ずつ `gh pr view \d+ --json headRefOid`/)
  assert.deepEqual(r.schemaOf('ci').required, ['passed', 'mergeable'])
})

test('#1010 報告: CI が通っていなければ、先頭のコミットは「不明」と書く（結論も「人の確認が必要」）', async () => {
  const failed = { ...OK_CI, passed: false, failingChecks: ['build'], headSha: sha('2') }
  const r = await run({ ci: [failed, failed, failed], 'ci-fix': () => ({ pushed: false, rerun: false, summary: 'x', gradleStillRunning: false, runningLogs: [] }) })
  assert.ok(r.promptOf('report').includes('- 先頭のコミット: `不明`'))
  assert.match(r.promptOf('report'), /結論: 人の確認が必要/)
})

// PUSHED は下（#1204 以外のテストでも使う）で宣言している
const MUST_FINDING = { ...FINDING, severity: 'must', problem: 'new must' }

test('#1204 最後のラウンドの直しのあとも、直しの差分だけを見る確認のレビューを 1 回回し、新しい指摘がなければマージの段階へ進む', async () => {
  const r = await run({
    ci: [{ ...OK_CI, headSha: sha('1') }, { ...OK_CI, headSha: sha('2') }, { ...OK_CI, headSha: sha('3') }],
    review: [{ findings: [FINDING] }, { findings: [FINDING] }],
    verify: [{ confirmed: [0], notes: '' }, { confirmed: [0], notes: '' }],
    fix: [PUSHED, PUSHED],
  })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('review'), 3)
  assert.equal(r.count('fix'), 2)
  assert.equal(r.issue.reviewRounds, 3)
  assert.deepEqual(r.issue.fixedUnreviewedFindings, [])
  // 3 回目も 2 回目と同じ範囲（前回の指摘と、前回のレビューの先頭からの直しの差分）で、同じ Opus
  const third = r.promptsOf('review')[2]
  assert.match(third.prompt, /これは 3 回目のレビュー/)
  assert.ok(third.prompt.includes(sha('2')))
  assert.deepEqual(third.opts.model, r.promptsOf('review')[1].opts.model)
  // 最後の直しをレビューしたので、そのときの先頭を書く
  assert.ok(r.promptOf('report').includes(`- 先頭のコミット: \`${sha('3')}\``))
})

test('#1204 確認のレビューが新しい must を挙げたら、直さずにマージせず人に聞く（直しの上限は今のまま）', async () => {
  const r = await run({
    review: [{ findings: [FINDING] }, { findings: [FINDING] }, { findings: [MUST_FINDING] }],
    verify: [{ confirmed: [0], notes: '' }, { confirmed: [0], notes: '' }, { confirmed: [0], notes: '' }],
    fix: [PUSHED, PUSHED],
  })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('review'), 3)
  assert.equal(r.count('fix'), 2)
  assert.equal(r.count('merge'), 0)
  assert.equal(r.count('ask'), 1)
  assert.deepEqual(r.issue.remainingFindings.map(f => f.problem), ['new must'])
  assert.deepEqual(r.issue.fixedUnreviewedFindings, [])
})

test('#1204 確認のレビューの指摘が should だけなら、今までの should と同じに、マージを止めない', async () => {
  const r = await run({
    review: [{ findings: [FINDING] }, { findings: [FINDING] }, { findings: [FINDING] }],
    verify: [{ confirmed: [0], notes: '' }, { confirmed: [0], notes: '' }, { confirmed: [0], notes: '' }],
    fix: [PUSHED, PUSHED],
  })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('fix'), 2)
})

test('#1204 確認のレビューが返らなければ（やり直しも）、レビューなしでマージせず止める', async () => {
  const r = await run({
    // 3 回目の review だけ返さない
    review: (() => { let n = 0; return () => (++n <= 2 ? { findings: [FINDING] } : null) })(),
    'review-retry': [null],
    verify: [{ confirmed: [0], notes: '' }, { confirmed: [0], notes: '' }],
    fix: [PUSHED, PUSHED],
  })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('merge'), 0)
})

test('#1010 報告: 最後のラウンドの指摘を直して push したが、レビューし直していない先頭は「不明」と書く（最後の直しの後に CI が通らず確認のレビューが回らないとき。途中のラウンドの直しは、次のラウンドでレビューするので書く。#1204）', async () => {
  const failed = { ...OK_CI, passed: false, failingChecks: ['build'], headSha: sha('3') }
  const last = await run({
    ci: [{ ...OK_CI, headSha: sha('1') }, { ...OK_CI, headSha: sha('2') }, failed, failed, failed],
    review: [{ findings: [FINDING] }, { findings: [FINDING] }],
    verify: [{ confirmed: [0], notes: '' }, { confirmed: [0], notes: '' }],
    fix: [PUSHED, PUSHED],
    'ci-fix': () => ({ pushed: false, rerun: false, summary: 'x', gradleStillRunning: false, runningLogs: [] }),
  })
  assert.equal(last.count('review'), 2)
  const p = last.promptOf('report')
  assert.ok(p.includes('- 先頭のコミット: `不明`'))
  assert.ok(!p.includes(sha('3')))
  // 1 回目の直しのあとのラウンドでレビューして指摘がなければ、そのときの先頭を書く
  const mid = await run({
    ci: [{ ...OK_CI, headSha: sha('1') }, { ...OK_CI, headSha: sha('2') }],
    review: [{ findings: [FINDING] }, { findings: [] }],
    verify: [{ confirmed: [0], notes: '' }],
    fix: [PUSHED],
  })
  assert.ok(mid.promptOf('report').includes(`- 先頭のコミット: \`${sha('2')}\``))
})

test('#1010 スタック: 遅らせた報告（下の段が waitStackTop を待った後）にも、CI 待ちの時点の先頭を書き、その間に進んだ先頭（stack-detect の headRefOid）は書かない', async () => {
  const later = sha('9')
  const low = { ...LOWER, pr: 906, branch: 'issue-904-x', headSha: later }
  const up = { ...TOP, pr: 907, branch: 'issue-905-y', baseRef: 'issue-904-x', headSha: later }
  const members = [low, up]
  const r = await run({
    select: [{ issues: TWO_ISSUES }],
    implement: prompt => prompt.includes('Issue #904') ? IMPL : UPPER_IMPL,
    ci: prompt => ({ ...OK_CI, headSha: prompt.includes('906') ? sha('1') : sha('2') }),
    'stack-detect': prompt => ({ stackNumber: 925, members, baseRef: prompt.includes('PR #907') ? 'issue-904-x' : 'main' }),
    'stack-check': () => ({ stackNumber: 925, members, baseRef: 'issue-904-x' }),
  }, { issues: [904, 905] })
  const reports = Object.fromEntries(r.promptsOf('report').map(x => [x.opts.label, x.prompt]))
  const lower = reports['report:906']
  const upper = reports['report:907']
  assert.ok(lower && upper)
  assert.ok(lower.includes(`- 先頭のコミット: \`${sha('1')}\``))
  assert.ok(upper.includes(`- 先頭のコミット: \`${sha('2')}\``))
  assert.ok(!lower.includes(later) && !upper.includes(later))
})

// ---- 作業場所と片付け（#936） ----
const SAME_ISSUE_UPPER = { ...IMPL, pr: 907, branch: 'issue-904-up', worktree: 'D:/KiBi/.worktrees/issue-904', baseRef: 'issue-904-low' }
const SAME_ISSUE_STACK = stackOf({ ...LOWER, pr: 900, branch: 'issue-904-low' }, { ...TOP, pr: 907, branch: 'issue-904-up', baseRef: 'issue-904-low' })
const syncAt = (lowerWorktree, upperWorktree = 'D:/w/issue-904') => prompt => ({
  outcome: 'merged', pushed: true, headSha: 'abc', worktree: prompt.includes('PR #900') ? lowerWorktree : upperWorktree, summary: 'ok',
})

test('スタック: 1 つの Issue を 2 つの PR に分けた形では、下の段の作業場所を上の段の worktree と同じにせず、PR の番号の場所にする', async () => {
  const r = await run({
    implement: [SAME_ISSUE_UPPER],
    'stack-detect': [SAME_ISSUE_STACK],
    'stack-check': [SAME_ISSUE_STACK],
    'stack-sync': syncAt('D:/KiBi/.worktrees/stack-pr-900', 'D:/KiBi/.worktrees/issue-904'),
  })
  assert.equal(r.issue.status, 'merged')
  const lower = r.promptsOf('stack-sync')[0].prompt
  assert.match(lower, /git worktree add \.worktrees\/stack-pr-900 issue-904-low/)
  assert.doesNotMatch(lower, /git worktree add \.worktrees\/issue-904 /)
  // 片付けは、取り込みが返した場所（stack-pr-900）。上の段の worktree（issue-904）は上の段の流れが 1 回だけ片付ける
  const cleanups = r.promptsOf('cleanup').map(p => p.prompt)
  assert.equal(cleanups.length, 2)
  assert.ok(cleanups.some(p => p.includes('worktree D:/KiBi/.worktrees/stack-pr-900 を片付ける') && p.includes('stack-pr-900(?![0-9])') && p.includes('.worktrees/.logs/stack-pr-900')))
  assert.equal(cleanups.filter(p => p.includes('worktree D:/KiBi/.worktrees/issue-904 を片付ける')).length, 1)
})

test('スタック: この実行にない下の段の取り込みが、この実行の流れの worktree を返したら、片付けない（その流れが片付ける）', async () => {
  const r = await run({
    implement: [SAME_ISSUE_UPPER],
    'stack-detect': [SAME_ISSUE_STACK],
    'stack-check': [SAME_ISSUE_STACK],
    'stack-sync': syncAt('D:\\KiBi\\.worktrees\\issue-904', 'D:/KiBi/.worktrees/issue-904'),
  })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('cleanup'), 1)
})

test('スタック: この実行にない下の段の worktree が .worktrees/ の標準の形でなければ、片付けずに報告に残す', async () => {
  const r = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2], 'stack-sync': syncAt('D:/Users/me/work/KiBi') })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('cleanup'), 1)
  const note = r.promptsOf('stack-note').find(p => p.opts.label === 'stack-note:900')
  assert.match(note.prompt, /片付けなかった（D:\/Users\/me\/work\/KiBi/)
})

test('スタック: ブランチ名が issue-<番号>- でない下の段は、stack-pr-<PR> の場所で作業し、同じ場所を片付ける', async () => {
  const odd = stackOf({ ...LOWER, branch: 'feature-lower' }, { ...TOP, baseRef: 'feature-lower' })
  const r = await run({ 'stack-detect': [odd], 'stack-check': [odd], 'stack-sync': syncAt('D:/KiBi/.worktrees/stack-pr-900') })
  assert.equal(r.issue.status, 'merged')
  assert.match(r.promptsOf('stack-sync')[0].prompt, /git worktree add \.worktrees\/stack-pr-900 feature-lower/)
  assert.ok(r.promptsOf('cleanup').some(p => p.prompt.includes('worktree D:/KiBi/.worktrees/stack-pr-900 を片付ける')))
})

test('スタック: 下の段がこの実行にない別の Issue なら、その Issue の場所を使う', async () => {
  const r = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2] })
  assert.match(r.promptsOf('stack-sync')[0].prompt, /git worktree add \.worktrees\/issue-338 issue-338-lower/)
})

test('スタック: どのプロンプトも、force を使う gh stack のコマンドや merge-async を実行させない', async () => {
  const r = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2] })
  const banned = '`gh stack sync`・`gh stack rebase`・`gh stack push`・`gh stack submit` は force-with-lease で push するので使わない'
  for (const p of r.prompts) {
    const text = p.prompt.split(banned).join('')
    assert.doesNotMatch(text, /gh stack (sync|rebase|push|submit)\b/, p.opts.label)
    assert.doesNotMatch(text, /git push[^`]*--force/, p.opts.label)
  }
  // merge-async は「別の口では試さない」の文の中にだけ出る
  for (const p of r.promptsOf('stack-merge')) {
    for (const line of p.prompt.split('\n').filter(l => l.includes('merge-async'))) assert.match(line, /試さない/)
  }
})

// ---- レビュー指摘（PR #976）への直し ----
// 1. resume に同じ Issue の PR を 2 つ渡すと、どちらも流さない（同じ知らせを共有して、下の段を待たずにマージしうるため）
test('スタック: resume に同じ Issue の PR が 2 つあれば、どちらも流さず、理由を skipped に残す', { timeout: 5000 }, async () => {
  const r = await run({ 'stack-detect': [SAME_ISSUE_STACK], 'stack-check': [SAME_ISSUE_STACK] }, { resume: [{ issue: 904, pr: 907 }, { issue: 904, pr: 900 }] })
  assert.equal(r.count('resume'), 0)
  assert.equal(r.count('stack-merge'), 0)
  assert.equal(r.count('stack-sync'), 0)
  assert.equal(r.count('review'), 0)
  assert.deepEqual(r.result.results, [])
  assert.equal(r.result.skipped.length, 1)
  assert.equal(r.result.skipped[0].number, 904)
  assert.deepEqual(r.result.skipped[0].prs, [907, 900])
  assert.match(r.result.skipped[0].blockedReason, /1 つの Issue につき PR を 1 つだけ/)
})

test('スタック: resume の同じ Issue の重なりは、その Issue だけを外し、ほかの PR は流す', async () => {
  const resume = () => ({ ok: true, title: 't', areas: ['tooling'], branch: 'issue-905-y', worktree: 'D:/w/issue-905', publicApiChanged: false, touchesConcurrency: false, summary: 's', baseRef: 'main' })
  const r = await run({ resume }, { resume: [{ issue: 904, pr: 907 }, { issue: 904, pr: 900 }, { issue: 905, pr: 911 }] })
  assert.equal(r.count('resume'), 1)
  assert.match(r.promptOf('resume'), /PR #911/)
  assert.deepEqual(r.result.results.map(x => x.issue), [905])
  assert.deepEqual(r.result.skipped.map(x => x.number), [904])
})

// 2. resume の用意は、別のブランチを開いた `.worktrees/issue-<番号>` を使わない
test('スタック: resume の用意は、ブランチを開いた worktree を探し、別のブランチの issue-<番号> なら stack-pr-<PR> を使う', async () => {
  const resume = () => ({ ok: true, title: 't', areas: ['tooling'], branch: 'issue-904-low', worktree: 'D:/KiBi/.worktrees/stack-pr-900', publicApiChanged: false, touchesConcurrency: false, summary: 's', baseRef: 'main' })
  const r = await run({ resume, 'stack-detect': [SAME_ISSUE_STACK] }, { resume: [{ issue: 904, pr: 900 }] })
  const p = r.promptOf('resume')
  assert.match(p, /branch refs\/heads\/<headRefName>/)
  assert.match(p, /branch --show-current/)
  assert.match(p, /git worktree add \.worktrees\/stack-pr-900 <headRefName>/)
  assert.match(p, /ブランチも切り替えず/)
  // 1 つの Issue を分けたスタックの下の段だけを resume すると、上の段がこの実行にないので、その段だけではマージせず、質問もしない
  assert.equal(r.issue.status, 'ready')
  assert.equal(r.issue.question, null)
  assert.equal(r.count('stack-merge'), 0)
  assert.match(r.promptOf('report'), /結論: マージ可能/)
})

test('片付けと孤児の待ちは、worktree が stack-pr-<PR> なら、その名前で java を探す', async () => {
  const resume = () => ({ ok: true, title: 't', areas: ['tooling'], branch: 'issue-904-low', worktree: 'D:/KiBi/.worktrees/stack-pr-900', publicApiChanged: false, touchesConcurrency: false, summary: 's', baseRef: 'main' })
  const r = await run({ resume, ci: [CONFLICT, OK_CI], conflict: [{ ...buildFailed('a'), ...PENDING }], 'conflict-wait': [CONFLICT_OK] }, { resume: [{ issue: 904, pr: 900 }] })
  assert.equal(r.issue.status, 'merged')
  assert.ok(r.promptOf('cleanup').includes('stack-pr-900(?![0-9])'))
  assert.ok(r.promptOf('conflict-wait').includes('stack-pr-900(?![0-9])'))
})

// 3. レビューの記録のない下の段の質問は、回答で進める道だけを挙げ、その続きで進む
test('スタック: レビューの記録のない下の段の質問は、下の段だけの resume か人の gh stack merge を挙げ、下の段のレビューのあとの resume でマージする', async () => {
  const unreviewed = stackOf({ ...LOWER, reviewed: false }, TOP)
  const first = await run({ 'stack-detect': [unreviewed], 'stack-check': [unreviewed] })
  assert.equal(first.issue.status, 'needs_human')
  const reason = first.issue.mergeReason
  assert.match(reason, /1 つの Issue につき PR を 1 つだけ/)
  assert.ok(reason.includes(`人がそのまま \`${STACK_CMD}\` を実行する`))
  assert.match(reason, /一番上の段だけを resume しても、同じところで止まる/)
  assert.doesNotMatch(reason, /レビューなしでマージしてよいか判断してほしい/)
  // 続き 1: 下の段だけを resume する。上の段はこの実行にないので、その段だけではマージせずに「マージ可能」を残す
  const lowerRun = await run({
    resume: () => ({ ok: true, title: 't', areas: ['x'], branch: LOWER.branch, worktree: 'D:/KiBi/.worktrees/issue-338', publicApiChanged: false, touchesConcurrency: false, summary: 's', baseRef: 'main' }),
    'stack-detect': [{ ...unreviewed, baseRef: 'main' }],
  }, { resume: [{ issue: 338, pr: 900 }] })
  assert.equal(lowerRun.issue.status, 'ready')
  assert.equal(lowerRun.issue.question, null)
  assert.equal(lowerRun.count('stack-merge'), 0)
  assert.match(lowerRun.promptOf('report'), /結論: マージ可能/)
  // 続き 2: 一番上の段を resume する。下の段にレビューの記録があるので、スタックごとマージする
  const topRun = await run({
    resume: () => ({ ok: true, title: 't', areas: ['x'], branch: TOP.branch, worktree: 'D:/w/issue-904', publicApiChanged: false, touchesConcurrency: false, summary: 's', baseRef: LOWER.branch }),
    'stack-detect': [STACK2], 'stack-check': [STACK2],
  }, { resume: [{ issue: 904, pr: PR }] })
  assert.equal(topRun.issue.status, 'merged')
  assert.equal(topRun.count('stack-merge'), 1)
})

// 4. スタックの判定が結果を返さなければ、ふつうのマージ（main の取り込みから始まる）に進まない
test('スタック: 判定が呼び直しでも結果を返さなければ、ふつうのマージに進まず、取り込まずに止まる', async () => {
  const r = await run({ implement: [{ ...IMPL, baseRef: 'issue-338-lower' }], 'stack-detect': [undefined, undefined] })
  assert.equal(r.count('stack-detect'), 2)
  assert.equal(r.count('merge'), 0)
  assert.equal(r.count('stack-merge'), 0)
  assert.notEqual(r.issue.status, 'merged')
  assert.match(r.issue.mergeReason, /スタック（Stacked PRs）に属するかを確かめられなかった/)
  assert.equal(r.count('cross-check'), 1)
})

test('スタック: 同じ実行の下の段の判定が返らなければ、上の段もマージせず、下の段の質問を指す', { timeout: 5000 }, async () => {
  const members = [lowStep, upStep]
  const r = await run({
    select: [{ issues: TWO_ISSUES }],
    implement: prompt => prompt.includes('Issue #904') ? IMPL : UPPER_IMPL,
    'stack-detect': prompt => prompt.includes('PR #906') ? undefined : { stackNumber: 925, baseRef: 'issue-904-x', members },
    'stack-check': () => ({ stackNumber: 925, baseRef: 'issue-904-x', members }),
  }, { issues: [904, 905] })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(r.count('merge'), 0)
  assert.equal(r.count('stack-merge'), 0)
  assert.equal(r.count('stack-sync'), 0)
  assert.notEqual(byIssue[904].status, 'merged')
  assert.equal(byIssue[905].status, 'needs_human')
  assert.equal(byIssue[905].stackPointer, 906)
  assert.equal(r.result.questions.length, 1)
  assert.equal(r.result.questions[0].pr, 906)
})

// 5. 3 段のスタックで、中の段の Issue が一番下の段の Issue に依存しても、詰まらずに終わる
test('スタック: 3 段で中の段が下の段に依存していても、互いに待たずに終わり、上の段で 1 回だけ聞く', { timeout: 5000 }, async () => {
  const x = { ...LOWER, pr: 906, branch: 'issue-904-x' }
  const a = { ...LOWER, pr: 908, branch: 'issue-903-m', baseRef: 'issue-904-x', position: 2 }
  const b = { ...TOP, pr: 907, branch: 'issue-905-y', baseRef: 'issue-903-m', position: 3 }
  const st = { stackNumber: 925, baseRef: 'main', members: [x, a, b] }
  const mid = { number: 903, title: 'm', areas: ['c'], openDeps: [904], blockedReason: null, needsPlan: false }
  const r = await run({
    select: [{ issues: [TWO_ISSUES[0], mid, TWO_ISSUES[1]] }],
    implement: prompt => prompt.includes('Issue #904') ? IMPL : prompt.includes('Issue #905') ? UPPER_IMPL : { ...IMPL, pr: 908, branch: 'issue-903-m', worktree: 'D:/w/issue-903' },
    'stack-detect': () => st,
    'stack-check': () => st,
  }, { issues: [904, 903, 905] })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(byIssue[904].status, 'ready')
  assert.match(byIssue[904].mergeReason, /「依存: #904」/)
  assert.equal(byIssue[903].status, 'blocked')
  assert.equal(byIssue[905].status, 'needs_human')
  assert.match(byIssue[905].mergeReason, /Issue #903 が「依存: #904」/)
  assert.equal(r.count('stack-sync'), 0)
  assert.equal(r.count('stack-merge'), 0)
  assert.equal(r.result.questions.length, 1)
  assert.equal(r.result.questions[0].pr, 907)
})

// 6. 相手の流れが質問を残さずに終わったら、指すだけにせず、自分で聞く
test('スタック: 同じ実行の上の段が質問なしで止まった（実行の外の依存で blocked）なら、下の段が自分の PR で聞く', { timeout: 5000 }, async () => {
  const r = await run({
    ...SAME_AREA_BASE,
    select: [{ issues: [TWO_ISSUES[0], { ...TWO_ISSUES[1], openDeps: [999] }] }],
  }, { issues: [904, 905] })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(byIssue[905].status, 'blocked')
  assert.equal(byIssue[904].status, 'needs_human')
  assert.ok(byIssue[904].question)
  assert.equal(byIssue[904].stackPointer, 906)
  assert.equal(r.result.questions.length, 1)
  assert.equal(r.result.questions[0].pr, 906)
  assert.match(byIssue[904].mergeReason, /質問を残していない/)
  assert.ok(!r.promptsOf('stack-note').some(p => /論点は PR #907 で扱う/.test(p.prompt)))
  assert.equal(r.count('stack-merge'), 0)
})

test('スタック: 同じ実行の下の段が質問なしで終わった（実装の失敗）なら、上の段が自分の PR で聞く', { timeout: 5000 }, async () => {
  const r = await run({
    ...SAME_AREA_BASE,
    implement: prompt => prompt.includes('Issue #904') ? null : UPPER_IMPL,
    select: [{ issues: TWO_ISSUES }],
  }, { issues: [904, 905] })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(byIssue[904].status, 'failed')
  assert.equal(byIssue[905].status, 'needs_human')
  assert.ok(byIssue[905].question)
  assert.equal(r.result.questions.length, 1)
  assert.equal(r.result.questions[0].pr, 907)
  assert.match(byIssue[905].mergeReason, /質問を残していない/)
  assert.equal(r.count('stack-sync'), 0)
})

// 7. stackPlan の理由の文は、当たった形どおりに書く
test('スタック: 段の一覧が空なら、「スタックに属していない」とは書かずに止まる', async () => {
  const r = await run({ 'stack-detect': [{ baseRef: 'issue-338-lower', stackNumber: 925, members: [] }] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('merge'), 0)
  assert.match(r.issue.mergeReason, /スタック #925 に属しているが、.*段の一覧.*を読めなかった/)
  assert.doesNotMatch(r.issue.mergeReason, /スタックに属していない/)
})

test('スタック: 取り直したときにスタックから外れていた（base は main）なら、「base が main でない」とは書かない', async () => {
  const r = await run({ 'stack-detect': [STACK2], 'stack-check': [{ baseRef: 'main', stackNumber: null, members: [] }] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-sync'), 0)
  assert.match(r.issue.mergeReason, /GitHub のスタックに属していなかった（base は main）/)
  assert.doesNotMatch(r.issue.mergeReason, /main でない/)
})

// 8. テストのなかった分岐
test('スタック: GitHub が gh stack merge を断ったら、rebase せずに理由を添えて 1 回だけ聞く', async () => {
  const rejected = fail('merge', 'rebase が要る（Pull request is not mergeable）', { stackMergeOutcome: 'github_rejected' })
  const r = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2], 'stack-merge': [rejected] })
  assert.equal(r.issue.status, 'needs_human')
  assert.match(r.issue.mergeReason, /GitHub が `gh stack merge` を断った（rebase・force push はしていない）。rebase が要る/)
  assert.equal(r.count('stack-merge'), 1)
  assert.equal(r.count('merge'), 0)
  assert.equal(r.count('cross-check'), 1)
  assert.equal(r.count('ask'), 1)
  assert.equal(r.result.questions[0].pr, PR)
  assert.match(r.promptOf('cross-check'), /GitHub が `gh stack merge` を断った/)
})

test('スタック: 段が draft なら、取り込まずに止まって聞く', async () => {
  const drafted = stackOf({ ...LOWER, draft: true }, TOP)
  const r = await run({ 'stack-detect': [drafted], 'stack-check': [drafted] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-sync'), 0)
  assert.equal(r.count('stack-merge'), 0)
  assert.match(r.issue.mergeReason, /PR #900 が draft/)
  assert.equal(r.count('cross-check'), 1)
})

test('スタック: マージの直前の取り直し（stack-check）が呼び直しでも返らなければ、取り込まずに止まる', async () => {
  const r = await run({ 'stack-detect': [STACK2], 'stack-check': [undefined, undefined] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-check'), 2)
  assert.equal(r.count('stack-sync'), 0)
  assert.equal(r.count('stack-merge'), 0)
  assert.match(r.issue.mergeReason, /取り直せなかった/)
})

test('スタック: 取り込みが failed なら、上の段に進まず止まる', async () => {
  const r = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2], 'stack-sync': [{ outcome: 'failed', pushed: false, headSha: null, worktree: null, summary: '作業ツリーが汚れている: Foo.kt' }] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-sync'), 1)
  assert.equal(r.count('stack-merge'), 0)
  assert.match(r.issue.mergeReason, /1 段目 PR #900 に main を取り込めなかった（作業ツリーが汚れている: Foo\.kt）/)
})

test('スタック: 2 段目の取り込みが結果を返さなければ、呼び直さずに止まり、1 段目は push 済みと書く', async () => {
  const r = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2], 'stack-sync': [{ outcome: 'merged', pushed: true, headSha: 'a', worktree: 'D:/KiBi/.worktrees/issue-338', summary: 'ok' }, null] })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-sync'), 2)
  assert.equal(r.count('stack-merge'), 0)
  assert.ok(r.issue.mergeReason.includes('2 段目 PR #906 に issue-338-lower を取り込めなかった（取り込みの段階が結果を返さなかった）（PR #900（取り込んで push） は取り込んで push 済み）'), r.issue.mergeReason)
})

test('スタック: 確かめが過負荷・起動の失敗・Gradle の未完了の形で返っても、やり直しは呼ばずに止まる（#985。手元で Gradle を動かさない）', async () => {
  for (const extra of [{ gameTestFailedOnly: true, maxTicksBehind: 5000 }, { gradleStartupFailed: true }, PENDING]) {
    const r = await run({
      'stack-detect': [STACK2], 'stack-check': [STACK2],
      'stack-merge': [fail('build', 'Gradle could not start your build。build 実行中。終了コードを読めていない', extra)],
    })
    assert.equal(r.issue.status, 'needs_human')
    for (const k of ['stack-merge-retry', 'stack-merge-restart', 'stack-merge-wait', 'merge-retry', 'merge-restart', 'merge-wait']) assert.equal(r.count(k), 0, k)
    assert.equal(r.count('stack-merge'), 1)
  }
})

test('スタック: merge: false なら、スタックの判定も知らせ待ちもせず、同じ実行の 2 段がどちらも詰まらずに終わる', { timeout: 5000 }, async () => {
  const single = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2] }, { issues: [904], merge: false })
  assert.equal(single.count('stack-detect'), 0)
  assert.equal(single.count('stack-check'), 0)
  assert.equal(single.count('stack-merge'), 0)
  assert.equal(single.issue.status, 'ready')
  const pair = await run({ ...SAME_AREA_BASE, select: [{ issues: SAME_AREA }] }, { issues: [904, 905], merge: false, window: 1 })
  assert.deepEqual(pair.result.results.map(x => x.status).sort(), ['ready', 'ready'])
  assert.equal(pair.count('stack-detect'), 0)
  assert.equal(pair.count('stack-sync'), 0)
  assert.equal(pair.count('stack-merge'), 0)
})

test('スタック: 3 段のスタックは、下の段から順に一つ下の段のブランチを取り込み、一番上の木は一つ下の段を取り込む', async () => {
  const midHead = sha('e')
  const mid = {
    ...LOWER, pr: 901, branch: 'issue-339-mid', baseRef: LOWER.branch, position: 2, headSha: midHead,
    review: { ...REVIEW_OK, headRefOid: midHead, baseRefOid: LOWER_HEAD, laterCommits: [{ ...CLEAN_MERGE, sha: midHead, secondParent: LOWER_HEAD }] },
  }
  const top = { ...TOP, baseRef: mid.branch, position: 3 }
  const st = stackOf(LOWER, mid, top)
  const r = await run({ 'stack-detect': [st], 'stack-check': [st] })
  assert.equal(r.issue.status, 'merged')
  const syncs = r.promptsOf('stack-sync')
  assert.deepEqual(syncs.map(p => p.opts.label), ['stack-sync:900', 'stack-sync:901', 'stack-sync:906'])
  assert.match(syncs[0].prompt, /1\/3 段目.*`origin\/main` を取り込んで/)
  assert.match(syncs[1].prompt, /2\/3 段目.*`origin\/issue-338-lower` を取り込んで/)
  assert.match(syncs[2].prompt, /3\/3 段目.*`origin\/issue-339-mid` を取り込んで/)
  const m = r.promptOf('stack-merge')
  assert.match(m, /`git merge origin\/issue-339-mid`/)
  assert.match(m, /#900・#901・#906/)
  assert.ok(r.promptsOf('stack-note').some(p => p.opts.label === 'stack-note:901'))
})

// ---- area のロック（#986）: 同じ area は同時に 2 件まで。area のロックを取ってから slots を取る ----
// 実装の段階で同時に動いた数を数える。area は重い area（HEAVY_AREAS。Fable のレビューに回る）を避ける。Issue ごとに PR・ブランチ・worktree を分ける（PR の番号が重なると prIssue が壊れる）
async function runAreas(issues, window, extraArgs = {}, overrides = {}) {
  let active = 0
  let max = 0
  const enter = []
  const implement = async prompt => {
    const n = issues.find(i => prompt.includes(`Issue #${i.number}`)).number
    active++
    max = Math.max(max, active)
    enter.push({ n, activeOnEnter: active })
    await new Promise(r => setTimeout(r, 10))
    active--
    return { ...IMPL, pr: 2000 + n, branch: `issue-${n}-x`, worktree: `D:/w/issue-${n}` }
  }
  const r = await run({ select: [{ issues }], implement, ...overrides }, { issues: issues.map(i => i.number), window, ...extraArgs })
  return { ...r, max: () => max, enter }
}
const areaIssue = (number, areas) => ({ number, title: 't', areas, openDeps: [], blockedReason: null, needsPlan: false })
const allMerged = r => r.result.results.every(x => x.status === 'merged')

test('area のロック: window 3 で同じ area の 3 件は、同時に 2 件まで動く', async () => {
  const r = await runAreas([areaIssue(911, ['gui']), areaIssue(912, ['gui']), areaIssue(913, ['gui'])], 3)
  assert.equal(r.max(), 2)
  assert.ok(allMerged(r))
  assert.equal(r.count('merge'), 3)
})

test('area のロック: window 3 で area が別の 3 件は、3 件とも同時に動く', async () => {
  const r = await runAreas([areaIssue(911, ['gui']), areaIssue(912, ['network']), areaIssue(913, ['tooling'])], 3)
  assert.equal(r.max(), 3)
  assert.ok(allMerged(r))
})

test('area のロック: 複数の area を持つ Issue（[a,b]・[a]・[b]・[b,a]）が混ざっても、詰まらずに全部マージまで進む', async () => {
  const r = await runAreas([areaIssue(911, ['network', 'gui']), areaIssue(912, ['network']), areaIssue(913, ['gui']), areaIssue(914, ['gui', 'network']), areaIssue(915, ['gui'])], 3)
  assert.ok(allMerged(r))
  assert.equal(r.result.results.length, 5)
  assert.ok(r.max() <= 3)
})

test('area のロック: 同じ area の 3 件が先に並んでも、別の area の Issue は slot を取って 3 件目より先に進む', async () => {
  const r = await runAreas([areaIssue(911, ['gui']), areaIssue(912, ['gui']), areaIssue(913, ['gui']), areaIssue(914, ['tooling'])], 3)
  assert.equal(r.max(), 3)
  const order = r.enter.map(e => e.n)
  assert.ok(order.indexOf(914) < order.indexOf(913), `実装に入った順: ${order.join(', ')}`)
  assert.ok(allMerged(r))
})

test('area のロック: 表記ゆれ（`area: ` の接頭辞・大文字・空白）は同じ area として数え、1 件の中の重複で 2 つ取らない', async () => {
  const r = await runAreas([areaIssue(911, ['GUI', 'gui']), areaIssue(912, ['area: gui ']), areaIssue(913, [' Gui'])], 3)
  assert.equal(r.max(), 2)
  assert.ok(allMerged(r))
})

test('area のロック: 対象を指定しない選択のプロンプトは、同じ area を 2 件までと指示する', async () => {
  const r = await run({}, { issues: [] })
  assert.match(r.promptOf('select'), /同じ area の Issue は 2 件までにする/)
  assert.doesNotMatch(r.promptOf('select'), /1件まで/)
})

for (const [name, order] of [['下の段が先', [904, 905]], ['上の段が先', [905, 904]]]) {
  test(`スタック: 同じ area・window: 2 で 2 段が同時に動いても（${name}）、上の段がスタックごとマージして両方 merged になる`, async () => {
    const sel = order.map(n => SAME_AREA.find(i => i.number === n))
    const r = await run({ ...SAME_AREA_BASE, select: [{ issues: sel }] }, { issues: order, window: 2 })
    const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
    assert.equal(byIssue[904].status, 'merged')
    assert.equal(byIssue[905].status, 'merged')
    assert.equal(r.count('stack-merge'), 1)
    assert.equal(r.promptsOf('stack-merge')[0].opts.label, 'stack-merge:907')
    assert.equal(r.count('merge'), 0)
    assert.equal(r.count('cleanup'), 2)
  })
}

// 重い PR の判定（HEAVY_AREAS）も、ロックと同じそろえ方（lockAreas）で見る（#986）。重い area の表記ゆれでも Fable のレビューに回る
for (const [name, areas] of [
  ['`area: ` の接頭辞', ['area: runtime']],
  ['大文字', ['Runtime']],
  ['前後の空白', [' kernel ']],
]) {
  test(`重い PR の判定: 重い area の表記ゆれ（${name}）でも Fable のレビューに回り、Opus のレビューは呼ばれない`, async () => {
    const r = await runAreas([areaIssue(911, areas)], 1, {}, { 'review-fable': () => ({ findings: [] }) })
    assert.ok(allMerged(r))
    assert.ok(r.count('review-fable') >= 1)
    assert.equal(r.count('review'), 0)
  })
}

test('重い PR の判定: 重くない area は Opus のレビューだけが呼ばれる（Fable は呼ばれない）', async () => {
  const r = await runAreas([areaIssue(911, ['GUI'])], 1)
  assert.ok(allMerged(r))
  assert.ok(r.count('review') >= 1)
  assert.equal(r.count('review-fable'), 0)
})

// ---- push していないローカルのコミット（#1007） ----

test('#1007 スタック: 取り込みの続きでない push していないコミットがあれば、確かめもマージもせず、取り込みの失敗と別の文で止まる', async () => {
  const r = await run({
    'stack-detect': [STACK2],
    'stack-check': [STACK2],
    'stack-sync': [{ outcome: 'failed', pushed: false, unpushedCommits: true, headSha: 'abc', worktree: 'D:/KiBi/.worktrees/stack-pr-900', summary: 'push していないコミット abc1234 Fix foo' }],
  })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-sync'), 1)
  assert.equal(r.count('stack-merge'), 0)
  assert.equal(r.count('merge'), 0)
  assert.match(r.issue.mergeReason, /push していないローカルのコミットがある/)
  assert.match(r.issue.mergeReason, /abc1234/)
  assert.doesNotMatch(r.issue.mergeReason, /取り込めなかった/)
})

test('#1007 スタック: unpushedCommits の申告がない failed は、今までどおり取り込みの失敗として止まる', async () => {
  const r = await run({
    'stack-detect': [STACK2],
    'stack-check': [STACK2],
    'stack-sync': [{ outcome: 'failed', pushed: false, headSha: null, worktree: null, summary: '作業ツリーが汚れている: a.kt' }],
  })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-merge'), 0)
  assert.match(r.issue.mergeReason, /取り込めなかった/)
})

test('#1007 プロンプト: stack-sync とマージの段階は、push の前に取り込みの続きだけを通す確かめをする', async () => {
  const stack = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2] })
  const [lowerSync, topSync] = stack.promptsOf('stack-sync').map(p => p.prompt)
  // 一番下の段は main、上の段は一つ下の段のブランチを取り込み元として除く
  assert.match(lowerSync, new RegExp(`git rev-list HEAD \\^origin/${LOWER.branch} \\^origin/main`))
  assert.match(topSync, new RegExp(`git rev-list HEAD \\^origin/${TOP.branch} \\^origin/${LOWER.branch}`))
  for (const p of [lowerSync, topSync]) {
    assert.match(p, /merge-base --is-ancestor <c>\^2/)
    // 取り込み直した合わせるマージ（2 つ目の親が origin/<branch> の古い先頭）も通す
    assert.match(p, /merge-base --is-ancestor <c>\^2 origin\/issue-/)
    assert.match(p, /rev-list --parents -n 1/)
    assert.match(p, /\*\*push しない\*\*/)
    assert.match(p, /unpushedCommits=true/)
    // 確かめは、手順 2 で合わせるマージを作る前に置く
    assert.ok(p.indexOf('rev-list HEAD') < p.indexOf('git merge --ff-only'))
  }
  const stackMerge = stack.promptOf('stack-merge')
  assert.match(stackMerge, new RegExp(`git rev-list HEAD \\^origin/${TOP.branch} \\^origin/${LOWER.branch}`))
  const plain = await run()
  const merge = plain.promptOf('merge')
  assert.match(merge, new RegExp(`git rev-list HEAD \\^origin/${IMPL.branch} \\^origin/main`))
  assert.match(merge, /merge-base --is-ancestor <c>\^2 origin\/main/)
  assert.match(merge, /failedStep=merge/)
})

test('#1007 レビューの直し: コミットしたが push できなかったら ready にならず、マージもせず人に上がる', async () => {
  const r = await run({
    review: [{ findings: [FINDING] }],
    verify: [{ confirmed: [0], notes: '' }],
    fix: [{ pushed: false, unpushedCommits: true, summary: 'push が断られた。def5678 が残っている', gradleStillRunning: false, runningLogs: [] }],
  })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('merge'), 0)
  assert.equal(r.count('stack-detect'), 0)
  assert.match(r.promptOf('report'), /結論: 人の確認が必要/)
  assert.match(r.issue.question, /push できなかった/)
  assert.match(r.promptOf('fix'), new RegExp(`git rev-list origin/${IMPL.branch}\\.\\.HEAD`))
})

test('#1007 レビューの直し: 直す必要がなく push しなかった（unpushedCommits=false）なら、今までどおりマージまで進む', async () => {
  const r = await run({
    review: [{ findings: [FINDING] }],
    verify: [{ confirmed: [0], notes: '' }],
    fix: [{ pushed: false, unpushedCommits: false, summary: '直す必要がなかった', gradleStillRunning: false, runningLogs: [] }],
  })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('merge'), 1)
})

test('#1007 スタック: 同じ実行の下の段のレビューの直しが push できなければ、上の段はスタックごとマージしない', async () => {
  const low = { ...LOWER, pr: 906, branch: 'issue-904-x' }
  const up = { ...TOP, pr: 907, branch: 'issue-905-y', baseRef: 'issue-904-x' }
  const r = await run({
    select: [{ issues: TWO_ISSUES }],
    implement: prompt => prompt.includes('Issue #904') ? IMPL : UPPER_IMPL,
    review: prompt => prompt.includes('PR #906') ? { findings: [FINDING] } : { findings: [] },
    verify: [{ confirmed: [0], notes: '' }],
    fix: [{ pushed: false, unpushedCommits: true, summary: 'push できなかった', gradleStillRunning: false, runningLogs: [] }],
    'stack-detect': () => ({ stackNumber: 925, baseRef: 'issue-904-x', members: [low, up] }),
  }, { issues: [904, 905] })
  const byIssue = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.notEqual(byIssue[904].status, 'ready')
  assert.notEqual(byIssue[904].status, 'merged')
  assert.equal(byIssue[905].status, 'needs_human')
  assert.equal(r.count('stack-sync'), 0)
  assert.equal(r.count('stack-merge'), 0)
})

test('#1007 確認事項の反映: コミットしたが push できなかったら、CI にもレビューにも進まず人に上がる', async () => {
  const r = await run({
    implement: [{ ...IMPL, openQuestions: ['q'] }],
    'cross-check': [{ premiseSound: true, needsHuman: false, findings: 'f', question: null, guidance: 'g' }],
    resolve: [{ pushed: false, unpushedCommits: true, summary: 'push が断られた', gradleStillRunning: false, runningLogs: [] }],
  })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('ci'), 0)
  assert.equal(r.count('merge'), 0)
  assert.match(r.issue.reason, /push できなかったコミット/)
  assert.match(r.promptOf('resolve'), new RegExp(`git rev-list origin/${IMPL.branch}\\.\\.HEAD`))
})

// ---- push していないマージコミットの中身（#1072） ----

test('#1072 プロンプト: 確かめは merge-tree の木で比べ、0 以外の終了コードを外れにし、取り込みのマージを作る前に置く', async () => {
  const stack = await run({ 'stack-detect': [STACK2], 'stack-check': [STACK2] })
  const plain = await run()
  const syncs = stack.promptsOf('stack-sync').map(p => p.prompt)
  const merge = plain.promptOf('merge')
  const stackMerge = stack.promptOf('stack-merge')
  for (const p of [...syncs, merge, stackMerge]) {
    assert.match(p, /git merge-tree --write-tree <c>\^1 <c>\^2/)
    assert.match(p, /"<c>\^\{tree\}"/)
    assert.match(p, /0 以外はすべて外れ/)
    assert.match(p, /`git diff-tree --cc` で代えない/)
    // そのまま流すループ（外れ方の 4 種類を出し分ける）
    assert.match(p, /```bash\nlist=\$\(git rev-list HEAD \^origin\//)
    for (const kind of ['parents=', 'second-parent', 'conflict-or-error', 'tree-differs', 'list-failed']) assert.ok(p.includes(kind), kind)
    assert.match(p, /push すると ?(レビューなしで )?main に入る/)
    // list-failed は外れたコミットではない（#1121）: 「push していないコミットがある」とも件名の調べ方も当てはめない
    assert.match(p, /`NG - list-failed rc=<n>` は別/)
    assert.match(p, /外れたコミットではない/)
    // ref の有無は 1 本ずつ確かめる（--verify は引数を 1 つしか取らない）
    assert.match(p, /`git rev-parse --verify --quiet origin\/[^`\s]+`(?= と `git rev-parse --verify --quiet origin\/[^`\s]+` を 1 本ずつ)/)
    assert.doesNotMatch(p, /git rev-parse --verify(?: --quiet)? origin\/\S+ origin\//)
  }
  // マージ・取り込みの段階は、list-failed だけのときの止め方を別にする（unpushedCommits=false。UNPUSHED_GUIDANCE は書かない）
  assert.match(merge, /`NG - list-failed rc=<n>` だけが出たときは、これに当たらない/)
  for (const p of syncs) assert.match(p, /`NG - list-failed rc=<n>` だけが出たときは[^]*unpushedCommits=false/)
  // マージの段階の確かめは、この回の取り込み（git merge origin/<取り込み元>）より前（#1072）
  assert.ok(merge.indexOf('git rev-list HEAD ^origin/') < merge.indexOf('`git merge origin/main`'))
  assert.ok(stackMerge.indexOf('git rev-list HEAD ^origin/') < stackMerge.indexOf(`\`git merge origin/${LOWER.branch}\``))
  for (const p of syncs) assert.ok(p.indexOf('git rev-list HEAD ^origin/') < p.indexOf('git merge --ff-only'))
  // 止まったときの案内: 人が確かめて push してから resume する
  assert.match(merge, /PR のブランチに push してから resume/)
  assert.match(merge, /failedStep=merge/)
  // レビューの直し・確認事項の反映の申告は、例外なしの厳しい形のまま
  const fix = await run({ review: [{ findings: [FINDING] }], verify: [{ confirmed: [0], notes: '' }] })
  assert.match(fix.promptOf('fix'), new RegExp(`git rev-list origin/${IMPL.branch}\\.\\.HEAD`))
  assert.doesNotMatch(fix.promptOf('fix'), /merge-tree/)
})

test('#1072 ふつうの PR: 衝突の解消を含む push していないマージで止まったら、不安定なテストの確かめに回さずに人に上がる', async () => {
  const r = await run({ merge: [fail('merge', 'レビューを通っていない、push していないローカルのコミットがある（push すると main に入る）: NG abc1234 conflict-or-error rc=1 Merge origin/main')] })
  assert.notEqual(r.issue.status, 'merged')
  assert.equal(r.count('ask'), 1)
  assert.equal(r.count('merge'), 1)
  assert.equal(r.count('merge-flaky'), 0)
  assert.equal(r.count('merge-rerun'), 0)
  assert.match(r.issue.mergeReason, /abc1234/)
  assert.match(r.issue.mergeReason, /conflict-or-error/)
})

test('#1072 スタック: 同じ 2 つの親で木だけが違う push していないマージで止まったら、マージせず、push してから resume する案内を付ける', async () => {
  const r = await run({
    'stack-detect': [STACK2],
    'stack-check': [STACK2],
    'stack-sync': [{ outcome: 'failed', pushed: false, unpushedCommits: true, headSha: 'abc', worktree: 'D:/KiBi/.worktrees/stack-pr-900', summary: 'NG abc1234 tree-differs Merge origin/main' }],
  })
  assert.equal(r.issue.status, 'needs_human')
  assert.equal(r.count('stack-merge'), 0)
  assert.match(r.issue.mergeReason, /tree-differs/)
  assert.match(r.issue.mergeReason, /衝突のない自動マージと木が違う/)
  assert.match(r.issue.mergeReason, /PR のブランチに push してから resume/)
  // この実行にない下の段は、先にその段を resume してレビューを通す
  assert.match(r.issue.mergeReason, /その段を先に resume/)
})

// プロンプトのループそのものを、本物の git の使い捨てのリポジトリで流す（#1072）。bash がないか git が 2.38 より古ければ飛ばす。
// git の起動の数を抑えるため（Windows では 1 回が重い）、履歴は git fast-import で 1 回で作り、HEAD を差し替えてループを 2 回だけ流す
function findBash() {
  if (process.platform !== 'win32') {
    // bash がない環境では spawnSync が失敗する（status=null）ので、起動できるかを確かめて、なければ飛ばす
    const v = spawnSync('bash', ['--version'], { encoding: 'utf8' })
    return v.status === 0 ? 'bash' : null
  }
  // Windows の PATH の bash は WSL のことがあるので、Git for Windows の bash を使う
  const exec = spawnSync('git', ['--exec-path'], { encoding: 'utf8' })
  if (exec.status !== 0) return null
  for (const rel of [['..', '..', '..', 'bin', 'bash.exe'], ['..', '..', '..', 'usr', 'bin', 'bash.exe']]) {
    const p = join(exec.stdout.trim(), ...rel)
    if (existsSync(p)) return p
  }
  return null
}

function gitTooOld() {
  const v = spawnSync('git', ['--version'], { encoding: 'utf8' })
  const m = v.status === 0 && v.stdout.match(/(\d+)\.(\d+)/)
  return !m || Number(m[1]) < 2 || (Number(m[1]) === 2 && Number(m[2]) < 38)
}

// fast-import の流れ。files は木の中身を丸ごと（deleteall のあとに全部書く）。merge は 2 つ目の親
function fastImport(commits) {
  let n = 0
  const out = []
  for (const c of commits) {
    n++
    out.push(`commit refs/heads/${c.ref}`, `mark :${c.mark}`, `committer t <t@example.invalid> ${1700000000 + n} +0000`)
    const msg = Buffer.from(c.msg, 'utf8')
    out.push(`data ${msg.length}`, c.msg)
    if (c.from) out.push(`from :${c.from}`)
    if (c.merge) out.push(`merge :${c.merge}`)
    out.push('deleteall')
    for (const [name, text] of Object.entries(c.files)) {
      out.push(`M 100644 inline ${name}`, `data ${Buffer.byteLength(text)}`, text)
    }
    out.push('')
  }
  return out.join('\n') + '\n'
}

const BASH = findBash()
test('#1072 本物の git: 衝突のない取り込みと合わせ直しは通り、親 1 つ・取り込み元でない親・-s ours・衝突の解消・余分な編集は外れる', { skip: !BASH || gitTooOld() ? 'bash か git 2.38 以上がない' : false }, async () => {
  const loop = (await run()).promptOf('merge').match(/```bash\n([\s\S]*?)\n```/)[1]
  const branch = IMPL.branch
  const dir = mkdtempSync(join(tmpdir(), 'kibi-1072-'))
  const env = { ...process.env, GIT_CONFIG_NOSYSTEM: '1', GIT_CONFIG_GLOBAL: join(dir, 'none'), GIT_TERMINAL_PROMPT: '0' }
  const repo = join(dir, 'r.git')
  const git = (args, input) => {
    const r = spawnSync('git', args, { cwd: repo, env, encoding: 'utf8', input })
    assert.equal(r.status, 0, `git ${args.join(' ')}: ${r.stderr}`)
    return r.stdout
  }
  const check = () => {
    const r = spawnSync(BASH, ['-c', loop], { cwd: repo, env, encoding: 'utf8' })
    assert.equal(r.status, 0, r.stderr)
    return r.stdout.trim().split('\n').filter(Boolean).sort()
  }
  const A = '1\n2\n3\n'
  const base = { a: A, b: 'b\n' }
  // main: base → m1（b を変える）→ m2（f を足す）→ m3（a の 1 行目を変える。ブランチと衝突する）→ m4（g を足す）
  const m1 = { ...base, b: 'B\n' }
  const m2 = { ...m1, f: 'f\n' }
  const m3 = { ...m2, a: 'uno\n2\n3\n' }
  const m4 = { ...m3, g: 'g\n' }
  const pushed = { ...base, a: 'one\n2\n3\n' }
  const l1 = { ...pushed, b: 'B\n' }
  const l2 = { ...l1, d: 'd\n' }
  const l4 = { ...l2, a: 'one uno\n2\n3\n' }
  const l5 = { ...l4, g: 'g\n', c: 'extra\n' }
  const l6 = { ...l5, h: 'h\n' }
  const commits = [
    { mark: 1, ref: 'main', msg: 'base', files: base },
    { mark: 2, ref: 'main', msg: 'm1', from: 1, files: m1 },
    { mark: 3, ref: 'main', msg: 'm2', from: 2, files: m2 },
    { mark: 4, ref: 'main', msg: 'm3', from: 3, files: m3 },
    { mark: 5, ref: 'main', msg: 'm4', from: 4, files: m4 },
    { mark: 10, ref: 'pushed', msg: 'branch work', from: 1, files: pushed },
    { mark: 20, ref: 'unrelated', msg: 'x', from: 1, files: { ...base, h: 'h\n' } },
    // 1 本目の HEAD: 前の回の push していないコミットの並び
    { mark: 11, ref: 'case1', msg: 'Merge m1（衝突なし）', from: 10, merge: 2, files: l1 },
    { mark: 12, ref: 'case1', msg: "Merge remote-tracking branch 'origin/main'（件名だけ。親は 1 つ）", from: 11, files: l2 },
    { mark: 13, ref: 'case1', msg: 'Merge m2（-s ours）', from: 12, merge: 3, files: l2 },
    { mark: 14, ref: 'case1', msg: 'Merge m3（衝突を字面で解いた）', from: 13, merge: 4, files: l4 },
    { mark: 15, ref: 'case1', msg: 'Merge m4（余分な編集を足した）', from: 14, merge: 5, files: l5 },
    { mark: 16, ref: 'case1', msg: 'Merge x（取り込み元でない）', from: 15, merge: 20, files: l6 },
    // 2 本目の HEAD: 衝突のない取り込みと、push が断られて origin/<branch> を合わせ直したマージ
    { mark: 30, ref: 'remote', msg: 'pushed elsewhere', from: 10, files: { ...pushed, e: 'e\n' } },
    { mark: 31, ref: 'case2', msg: 'Merge m1', from: 10, merge: 2, files: l1 },
    { mark: 32, ref: 'case2', msg: 'Merge origin/branch', from: 31, merge: 30, files: { ...l1, e: 'e\n' } },
  ]
  try {
    assert.equal(spawnSync('git', ['init', '-q', '--bare', repo], { env }).status, 0)
    const marksFile = join(dir, 'marks')
    git(['fast-import', '--quiet', `--export-marks=${marksFile}`], fastImport(commits))
    const marks = Object.fromEntries(readFileSync(marksFile, 'utf8').trim().split('\n').map(l => l.split(' ')).map(([m, s]) => [m.slice(1), s]))
    const refs = (head, branchTip) => git(['update-ref', '--stdin'], [
      `update refs/remotes/origin/main ${marks[5]}`,
      `update refs/remotes/origin/${branch} ${marks[branchTip]}`,
      `update refs/heads/work ${marks[head]}`,
    ].join('\n') + '\n')
    git(['symbolic-ref', 'HEAD', 'refs/heads/work'])

    refs(16, 10)
    assert.deepEqual(check(), [
      `NG ${marks[12]} parents=1`,
      `NG ${marks[13]} tree-differs`,
      `NG ${marks[14]} conflict-or-error rc=1`,
      `NG ${marks[15]} tree-differs`,
      `NG ${marks[16]} second-parent`,
      // 取り込み元でない親そのもの（push していない、ふつうのコミット）も数える
      `NG ${marks[20]} parents=1`,
    ].sort())

    refs(32, 30)
    assert.deepEqual(check(), [])

    // 列挙そのものの失敗（#1121）: remote-tracking ref がないと rev-list がエラーになる。「対象 0 件」として通さず、NG の行を出す
    git(['update-ref', '-d', `refs/remotes/origin/${branch}`])
    assert.deepEqual(check(), ['NG - list-failed rc=128'])
    refs(32, 30)
    git(['update-ref', '-d', 'refs/remotes/origin/main'])
    assert.deepEqual(check(), ['NG - list-failed rc=128'])
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

// ---- #1142〜#1146: Fable の配分・CI の待ちの区切り・実装の分割・軽い Issue・エージェントの種類 ----

const heavyIssue = (areas = ['kernel']) => ({ select: [{ issues: [{ number: 904, title: 't', areas, openDeps: [], blockedReason: null, needsPlan: false }] }] })
const HEAD1 = 'a'.repeat(40)
const PUSHED = { pushed: true, summary: 'ok', gradleStillRunning: false, runningLogs: [] }
const IMPLEMENTED = { ...IMPL, status: 'implemented', pr: null, baseRef: 'main', prTitle: 'Add x', prBodyFile: 'D:/l/pr-body.md', simplify: 'called' }

test('#1142 レビュー: 重い PR で 200 行以上なら 1 回目だけ Fable、2 回目は Opus で前回の指摘と直しの差分だけを見る', async () => {
  const r = await run({
    ...heavyIssue(),
    ci: [{ ...OK_CI, diffLines: 350, headSha: HEAD1 }, OK_CI],
    'review-fable': [{ findings: [FINDING] }],
    verify: [{ confirmed: [0], notes: '' }],
    fix: [PUSHED],
    review: [{ findings: [] }],
  })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('review-fable'), 1)
  assert.equal(r.count('review'), 1)
  const second = r.promptOf('review')
  assert.match(second, /2 回目のレビュー（#1142）/)
  assert.match(second, /\[should\] a\.kt:1 p/)
  assert.match(second, new RegExp(`diff ${HEAD1}\\.\\.HEAD`))
  assert.equal(r.promptsOf('review')[0].opts.model, 'opus')
})

test('#1142 レビュー: 重い PR でも 200 行未満なら Opus だけ。行数が分からなければ Fable に倒す。軽い PR はいつも Opus', async () => {
  const small = await run({ ...heavyIssue(), ci: [{ ...OK_CI, diffLines: 120 }] })
  assert.equal(small.count('review-fable'), 0)
  assert.equal(small.count('review'), 1)
  const unknown = await run({ ...heavyIssue(), ci: [OK_CI] })
  assert.equal(unknown.count('review-fable'), 1)
  assert.equal(unknown.count('review'), 0)
  const light = await run({ ci: [{ ...OK_CI, diffLines: 900 }] })
  assert.equal(light.count('review-fable'), 0)
  // 前回の先頭のコミットが分からないときは、PR のコミットから直しの範囲を探させる
  const noHead = await run({ ...heavyIssue(), ci: [{ ...OK_CI, diffLines: 50 }, OK_CI], review: [{ findings: [FINDING] }, { findings: [] }], verify: [{ confirmed: [0], notes: '' }], fix: [PUSHED] })
  assert.match(noHead.promptsOf('review')[1].prompt, /gh pr view 906 --json commits/)
})

test('#1142 確かめ: Opus が「人は要らない」なら Fable を呼ばずに進める', async () => {
  const r = await run({
    implement: [{ ...IMPL, openQuestions: ['q'] }],
    'cross-check': [{ premiseSound: true, needsHuman: false, findings: 'f', question: null, guidance: 'g' }],
    resolve: [PUSHED],
  })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('cross-check'), 1)
  assert.equal(r.count('cross-check-fable'), 0)
})

test('#1142 確かめ: Opus が「人が要る」なら Fable が確かめ直し、その結論（人は要らない）で進める', async () => {
  const r = await run({
    implement: [{ ...IMPL, openQuestions: ['q'] }],
    'cross-check': [{ premiseSound: true, needsHuman: true, findings: 'opus-f', question: 'opus-q', guidance: null }],
    'cross-check-fable': [{ premiseSound: true, needsHuman: false, findings: 'fable-f', question: null, guidance: 'fable-g' }],
    resolve: [PUSHED],
  })
  assert.equal(r.issue.status, 'merged')
  assert.match(r.promptOf('cross-check-fable'), /別のモデル（Opus）の確かめは「人の判断が要る」とした/)
  assert.match(r.promptOf('cross-check-fable'), /opus-f/)
  assert.match(r.promptOf('resolve'), /fable-g/)
  assert.equal(r.promptsOf('cross-check-fable')[0].opts.model, 'fable')
  assert.equal(r.promptsOf('cross-check')[0].opts.model, 'opus')
})

test('#1142 確かめ: Fable が返らなければ、Opus の結論で人に聞き、そう書き添える', async () => {
  const r = await run({
    implement: [{ ...IMPL, status: 'blocked', summary: 's' }],
    'cross-check': [{ premiseSound: true, needsHuman: true, findings: 'opus-f', question: 'opus-q', guidance: null }],
    'cross-check-fable': [null],
  })
  assert.equal(r.issue.status, 'needs_human')
  assert.match(r.issue.question, /別のモデル（Opus）による確かめ/)
  assert.match(r.issue.question, /この確かめは Opus だけのもの/)
})

test('#1143 CI 待ちとマージの段階は、gh pr checks --watch を 270 秒で区切る', async () => {
  const r = await run()
  assert.match(r.promptOf('ci'), /timeout 270 gh pr checks 906 --watch --interval 30/)
  assert.match(r.promptOf('merge'), /timeout 270 gh pr checks 906 --watch --interval 30/)
  assert.match(r.promptOf('ci'), /終了コード 124 は失敗ではない/)
})

test('#1144 実装: コードの段階は /simplify とコミットまでで push も PR も作らず、通しの確認の段階（Sonnet）が PR を作る', async () => {
  const r = await run({ implement: [IMPLEMENTED], 'implement-check': [{ ...CHECK_OK, pr: PR, baseRef: 'main' }] })
  assert.equal(r.issue.status, 'merged')
  const at = r.calls.indexOf('implement')
  assert.deepEqual(r.calls.slice(at, at + 3), ['implement', 'implement-check', 'ci'])
  const p = r.promptOf('implement')
  assert.match(p, /`Skill` ツールで `simplify` を呼ぶ/)
  assert.match(p, /\*\*push はしない。PR も作らない。\*\*/)
  assert.match(p, /status=implemented/)
  const c = r.promptOf('implement-check')
  assert.match(c, /--title <タイトル> --body-file <本文のファイル>/)
  assert.match(c, /「Add x」/)
  assert.match(c, /`D:\/l\/pr-body\.md`/)
  assert.equal(r.promptsOf('implement-check')[0].opts.model, 'sonnet')
  assert.equal(r.schemaOf('implement-check').properties.status.enum.join(','), 'pr_opened,check_failed')
})

test('#1144 実装: 通しの確認が落ちたら、落ちた内容を添えて Opus の実装に戻し、2 回戻しても落ちたら CI に進まず失敗で止まる', async () => {
  const r = await run({
    implement: [IMPLEMENTED],
    'implement-fix': [IMPLEMENTED, IMPLEMENTED],
    'implement-check': [checkFailed('fail-1'), checkFailed('fail-2'), checkFailed('fail-3')],
  })
  assert.equal(r.issue.status, 'failed')
  assert.match(r.issue.reason, /通しの確認が 3 回落ちた/)
  assert.match(r.issue.reason, /fail-3/)
  assert.equal(r.count('implement'), 1)
  assert.equal(r.count('implement-fix'), 2)
  assert.equal(r.count('implement-check'), 3)
  assert.equal(r.count('ci'), 0)
  const fixes = r.promptsOf('implement-fix')
  assert.match(fixes[0].prompt, /通しの確認が落ちたので、実装に戻された（1 回目）/)
  assert.match(fixes[0].prompt, /fail-1/)
  assert.match(fixes[1].prompt, /fail-2/)
  assert.deepEqual(fixes.map(f => f.opts.model), ['opus', 'opus'])
  assert.deepEqual(fixes.map(f => f.opts.label), ['implement-fix:#904#1', 'implement-fix:#904#2'])
})

test('#1144 実装: 1 回戻して通れば PR を作って先へ進み、記録に戻した回数が残る', async () => {
  const r = await run({
    implement: [IMPLEMENTED],
    'implement-fix': [IMPLEMENTED],
    'implement-check': [checkFailed('fail-1'), { ...CHECK_OK, pr: PR }],
  })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.issue.trial.checkReturns, 1)
  assert.deepEqual(r.issue.trial.models, ['sonnet', 'opus'])
})

test('#1144 実装: 通しの確認の段階が返らなければ失敗で止まり、Gradle を待たずに返し続けたら人に上がる', async () => {
  const none = await run({ implement: [IMPLEMENTED], 'implement-check': [null] })
  assert.equal(none.issue.status, 'failed')
  assert.match(none.issue.reason, /通しの確認と PR 作りの段階が結果を返さなかった/)
  const pend = { ...checkFailed('x'), gradleStillRunning: true, runningLogs: ['implement-check-1.log'] }
  const pending = await run({ implement: [IMPLEMENTED], 'implement-check': [pend], 'implement-check-wait': [pend] })
  assert.equal(pending.count('implement-check-wait'), 1)
  assert.equal(pending.issue.status, 'needs_human')
  assert.equal(pending.count('ci'), 0)
})

test('#1145 軽い Issue: 実装の 1 回目は Sonnet で、着手前の助言を省く。記録（trial）を結果に載せる', async () => {
  const r = await run()
  assert.equal(r.count('advise'), 0)
  assert.equal(r.promptsOf('implement')[0].opts.model, 'sonnet')
  assert.deepEqual(r.issue.trial, { light: true, models: ['sonnet'], checkReturns: 0, reviewConfirmed: [0], fixRounds: 0, ciFixes: 0 })
  assert.ok(r.logs.some(l => /着手前の助言を省く/.test(l)))
})

test('#1145 重い Issue: 実装は Opus で、助言を書かせる', async () => {
  const r = await run(heavyIssue(['storage']))
  assert.equal(r.count('advise'), 1)
  assert.equal(r.promptsOf('implement')[0].opts.model, 'opus')
  assert.equal(r.issue.trial.light, false)
})

test('#1145 args: lightImplement: opus で軽い Issue も Opus、advise: all で軽い Issue にも助言', async () => {
  const r = await run({}, { issues: [904], lightImplement: 'opus', advise: 'all' })
  assert.equal(r.promptsOf('implement')[0].opts.model, 'opus')
  assert.equal(r.count('advise'), 1)
})

test('#1145 記録: CI の直しの回数を数える', async () => {
  const r = await run({ ci: [{ ...OK_CI, passed: false, failingChecks: ['build'] }, OK_CI], 'ci-fix': [PUSHED] })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.issue.trial.ciFixes, 1)
})

test('#1146 エージェントの種類: 全段階を workflow-worker で呼び、Java 相互運用のレビューだけは専用の種類を使う', async () => {
  const r = await run({ implement: [{ ...IMPL, publicApiChanged: true }], 'java-api': [{ findings: [] }] })
  assert.equal(r.issue.status, 'merged')
  for (const p of r.prompts) {
    assert.equal(p.opts.agentType, p.kind === 'java-api' ? 'java-api-reviewer' : 'workflow-worker', p.kind)
  }
  const plain = await run({}, { issues: [904], agentType: 'default' })
  assert.ok(plain.prompts.every(p => p.opts.agentType === undefined))
})

test('#1146 エージェントの種類: 種類を解決できず投げたら、その実行の残りは既定のエージェントで呼ぶ', async () => {
  const r = await run({
    select: (prompt, label, opts) => {
      if (opts.agentType) throw new Error('unknown agent type')
      return { issues: [{ number: 904, title: 't', areas: ['tooling'], openDeps: [], blockedReason: null, needsPlan: false }] }
    },
  })
  assert.equal(r.issue.status, 'merged')
  assert.ok(r.logs.some(l => /workflow-worker で select を呼べなかった/.test(l)))
  assert.equal(r.prompts[0].opts.agentType, 'workflow-worker')
  assert.ok(r.prompts.slice(1).every(p => p.opts.agentType === undefined))
})

test('#1146 エージェントの定義: workflow-worker は段階に要る道具（Skill を含む）に絞る', () => {
  const def = readFileSync(join(here, '..', 'agents', 'workflow-worker.md'), 'utf8')
  assert.match(def, /^name: workflow-worker$/m)
  assert.match(def, /^tools: Bash, PowerShell, Read, Edit, Write, Grep, Glob, Skill$/m)
})

test('resume と issues を一緒に渡すと、止まった PR の続きと新しい Issue を 1 回の実行で流す（resume の Issue は選択に渡さない）', async () => {
  const resume = () => ({ ok: true, title: 't', areas: ['tooling'], branch: 'issue-904-x', worktree: 'D:/w/issue-904', publicApiChanged: false, touchesConcurrency: false, summary: 's', baseRef: 'main' })
  const r = await run({
    resume,
    select: [{ issues: [{ number: 905, title: 'u', areas: ['infra'], openDeps: [], blockedReason: null, needsPlan: false }] }],
    implement: [{ ...IMPL, pr: 908, branch: 'issue-905-y', worktree: 'D:/w/issue-905' }],
  }, { resume: [{ issue: 904, pr: 907 }], issues: [904, 905] })
  assert.equal(r.count('resume'), 1)
  assert.equal(r.count('select'), 1)
  assert.match(r.promptOf('select'), /対象は #905。/)
  assert.equal(r.count('implement'), 1)
  assert.deepEqual(r.result.results.map(x => x.issue).sort(), [904, 905])
  assert.ok(r.result.results.every(x => x.status === 'merged'))
  // resume の Issue だけを issues に渡したら、選択は呼ばない
  const only = await run({ resume }, { resume: [{ issue: 904, pr: 907 }], issues: [904] })
  assert.equal(only.count('select'), 0)
  assert.deepEqual(only.result.results.map(x => x.issue), [904])
})

// ---- ユーザーのメインのチェックアウトを守る（#1229） ----
// 実装・直し（fix・ci-fix・resolve）・main の取り込み（conflict）の段階は、終わりにメインのチェックアウトの追跡ファイルの差分を確かめ、
// 始めになかった差分を返したら、その段階の失敗として止めて人に知らせる（戻さない）。

const DIRTY = ' M docs/adr/0052-x.md\n M docs/adr/0124-y.md'
const GUARD_KINDS = [
  ['implement', 'implement'],
  ['conflict', 'conflict'],
  ['ci-fix', 'ci-fix'],
  ['fix', 'fix'],
  ['resolve', 'resolve'],
]

test('#1229 プロンプト: 実装・直し・取り込みの段階に、.NET の相対パスを渡さないことと、終わりの確かめを書く', async () => {
  const r = await run({
    implement: [{ ...IMPL, openQuestions: ['q'] }],
    'cross-check': [{ premiseSound: true, needsHuman: false, findings: 'f', question: null, guidance: 'g' }],
    resolve: [PUSHED],
    ci: [CONFLICT, FAILED_CI, OK_CI],
    conflict: [CONFLICT_OK],
    'ci-fix': [PUSHED],
    review: [{ findings: [FINDING] }, { findings: [] }],
    verify: [{ confirmed: [0], notes: '' }],
    fix: [PUSHED],
  })
  for (const [kind] of GUARD_KINDS) {
    const p = r.promptOf(kind)
    assert.ok(p, `${kind} が呼ばれた`)
    assert.match(p, /\[IO\.File\]::WriteAllText/, kind)
    assert.match(p, /相対パスを渡さない/, kind)
    assert.match(p, /絶対パス/, kind)
    assert.match(p, /git status --porcelain --untracked-files=no/, kind)
    assert.match(p, /mainCheckoutDirty/, kind)
    assert.match(p, /戻さない/, kind)
    assert.ok(r.schemaOf(kind).properties.mainCheckoutDirty, `${kind} のスキーマに mainCheckoutDirty がある`)
    // 省略可能（返さなければ、変わっていない）
    assert.ok(!r.schemaOf(kind).required.includes('mainCheckoutDirty'), kind)
  }
})

for (const [kind, label] of GUARD_KINDS) {
  test(`#1229 ${label} の段階がメインのチェックアウトの差分を返したら、その段階の失敗として止め、人に知らせる（戻さない）`, async () => {
    const dirty = { ...IMPL, mainCheckoutDirty: DIRTY }
    const overrides = {
      implement: [IMPL],
      'cross-check': [{ premiseSound: true, needsHuman: false, findings: 'f', question: null, guidance: 'g' }],
    }
    if (kind === 'implement') overrides.implement = [dirty]
    if (kind === 'resolve') { overrides.implement = [{ ...IMPL, openQuestions: ['q'] }]; overrides.resolve = [{ ...PUSHED, mainCheckoutDirty: DIRTY }] }
    if (kind === 'conflict') { overrides.ci = [CONFLICT, OK_CI]; overrides.conflict = [{ ...CONFLICT_OK, mainCheckoutDirty: DIRTY }] }
    if (kind === 'ci-fix') { overrides.ci = [FAILED_CI, OK_CI]; overrides['ci-fix'] = [{ ...PUSHED, mainCheckoutDirty: DIRTY }] }
    if (kind === 'fix') {
      overrides.review = [{ findings: [FINDING] }]
      overrides.verify = [{ confirmed: [0], notes: '' }]
      overrides.fix = [{ ...PUSHED, mainCheckoutDirty: DIRTY }]
    }
    const r = await run(overrides)
    assert.equal(r.issue.status, 'failed')
    assert.match(r.issue.reason, /メインのチェックアウト/)
    assert.equal(r.issue.mainCheckoutDirty, DIRTY)
    assert.equal(r.issue.stage, kind)
    // 人に知らせる（実行を起動したセッションがチャットで聞く questions に載る）。自動では戻さない
    assert.ok(r.issue.question.includes(DIRTY))
    assert.match(r.issue.question, /戻していない/)
    assert.ok(r.result.questions.some(q => q.issue === 904 && q.question === r.issue.question))
    assert.equal(r.result.mainCheckoutAlerts.length, 1)
    assert.equal(r.result.mainCheckoutAlerts[0].stage, kind)
    assert.equal(r.result.mainCheckoutAlerts[0].changes, DIRTY)
    // 先へ進まない
    assert.equal(r.count('merge'), 0)
    assert.equal(r.count('report'), 0)
    // Issue・PR にラベルを付けて質問する流れ（確かめと投稿）には回さない
    assert.equal(r.count('ask'), 0)
    assert.equal(r.count('cross-check') - (kind === 'resolve' ? 1 : 0), 0)
  })
}

test('#1229 実装の段階が差分を返したら、通しの確認と PR 作りには進まない', async () => {
  const r = await run({ implement: [{ ...IMPL, status: 'implemented', pr: null, mainCheckoutDirty: DIRTY }] })
  assert.equal(r.issue.status, 'failed')
  assert.equal(r.count('implement-check'), 0)
  assert.equal(r.count('ci'), 0)
})

test('#1229 PR ができたあとの段階の差分は、結果に PR の番号を載せる', async () => {
  const r = await run({ ci: [FAILED_CI, OK_CI], 'ci-fix': [{ ...PUSHED, mainCheckoutDirty: DIRTY }] })
  assert.equal(r.issue.status, 'failed')
  assert.equal(r.issue.pr, PR)
  assert.equal(r.result.mainCheckoutAlerts[0].issue, 904)
})

for (const clean of [undefined, null, '', '  \n', 'null', 'なし', 'None', '変更なし', 'clean', '-']) {
  test(`#1229 差分がない返し方（${JSON.stringify(clean)}）は、止めずに先へ進む`, async () => {
    const r = await run({
      implement: [{ ...IMPL, mainCheckoutDirty: clean }],
      ci: [FAILED_CI, OK_CI],
      'ci-fix': [{ ...PUSHED, mainCheckoutDirty: clean }],
    })
    assert.equal(r.issue.status, 'merged')
    assert.deepEqual(r.result.mainCheckoutAlerts, [])
  })
}

test('#1229 差分がなければ、結果に mainCheckoutAlerts は空で載る', async () => {
  const r = await run()
  assert.deepEqual(r.result.mainCheckoutAlerts, [])
  assert.equal(r.issue.status, 'merged')
})

test('#1229 複数の Issue のうち 1 件の段階だけが差分を返したら、その Issue だけ止まり、ほかは進む', async () => {
  const two = {
    select: () => ({ issues: [
      { number: 904, title: 't', areas: ['tooling'], openDeps: [], blockedReason: null, needsPlan: false },
      { number: 905, title: 'u', areas: ['docs'], openDeps: [], blockedReason: null, needsPlan: false },
    ] }),
    implement: (prompt) => (prompt.includes('Issue #904') ? { ...IMPL, mainCheckoutDirty: DIRTY } : { ...IMPL, pr: 907, branch: 'issue-905-x', worktree: 'D:/w/issue-905' }),
  }
  const r = await run(two, { issues: [904, 905] })
  const by = Object.fromEntries(r.result.results.map(x => [x.issue, x]))
  assert.equal(by[904].status, 'failed')
  assert.equal(by[905].status, 'merged')
  assert.equal(r.result.mainCheckoutAlerts.length, 1)
  assert.equal(r.result.mainCheckoutAlerts[0].issue, 904)
})

test('#1229 マージの段階のプロンプトとスキーマにも、守りがある（main の取り込みで worktree のファイルを書く）', async () => {
  const r = await run()
  const p = r.promptOf('merge')
  assert.match(p, /相対パスを渡さない/)
  assert.match(p, /mainCheckoutDirty/)
  assert.ok(r.schemaOf('merge').properties.mainCheckoutDirty)
  assert.ok(!r.schemaOf('merge').required.includes('mainCheckoutDirty'))
})

test('#1229 マージの段階が差分を返したら、止めて人に知らせる。マージの段階の案内になる', async () => {
  const r = await run({ merge: [{ ...MERGED, mainCheckoutDirty: DIRTY }] })
  assert.equal(r.issue.status, 'failed')
  assert.equal(r.issue.stage, 'merge')
  assert.equal(r.issue.pr, PR)
  assert.ok(r.issue.question.includes(DIRTY))
  assert.match(r.issue.question, /マージの段階の返り値/)
  assert.equal(r.result.mainCheckoutAlerts.length, 1)
  assert.equal(r.result.mainCheckoutAlerts[0].stage, 'merge')
})

for (const [stage, over] of [
  ['merge-rerun', () => run({ merge: [CI_FAIL], 'merge-flaky': [FLAKY], 'merge-rerun': [{ ...MERGED, mainCheckoutDirty: DIRTY }] })],
  ['stack-merge', () => run({ 'stack-detect': [STACK2], 'stack-check': [STACK2], 'stack-sync': STACK_SYNC_AT, 'stack-merge': [{ ...S_MERGED, mainCheckoutDirty: DIRTY }] })],
  ['stack-merge-rerun', () => stackRun({ 'stack-merge-flaky': [S_FLAKY], 'stack-merge-rerun': [{ ...S_MERGED, mainCheckoutDirty: DIRTY }] })],
]) {
  test(`#1229 ${stage}（マージの段階の呼び直しなど）が差分を返したときも、マージの段階の案内になる`, async () => {
    const r = await over()
    assert.equal(r.issue.status, 'failed')
    assert.equal(r.issue.stage, stage)
    assert.ok(r.issue.question.includes(DIRTY))
    assert.match(r.issue.question, /マージの段階の返り値/)
    assert.match(r.issue.question, /PR の状態で確かめる/)
    assert.equal(r.result.mainCheckoutAlerts.length, 1)
    assert.equal(r.result.mainCheckoutAlerts[0].stage, stage)
  })
}

test('#1229 実装の段階が PR まで作って差分を返したら、結果に PR の番号を載せ、resume の案内を PR 付きにする', async () => {
  const r = await run({ implement: [{ ...IMPL, mainCheckoutDirty: DIRTY }] })
  assert.equal(r.issue.status, 'failed')
  assert.equal(r.issue.pr, PR)
  assert.match(r.issue.question, new RegExp(`PR #${PR} まで作っていた`))
  assert.equal(r.result.mainCheckoutAlerts[0].openedPr, PR)
})

test('#1229 PR がない実装の段階の差分は、resume ではなく流し直しを案内する。検出の限界も書く', async () => {
  const r = await run({ implement: [{ ...IMPL, status: 'implemented', pr: null, mainCheckoutDirty: DIRTY }] })
  assert.equal(r.issue.pr, null)
  assert.match(r.issue.question, /PR はまだない/)
  assert.doesNotMatch(r.issue.question, /resume で続けられる/)
  assert.match(r.issue.question, /並列に動くほかの流れ/)
})

// ---- 同じ根の後追いを 3 件目で止める（原則 14。#1261） ----

const followIssue = (extra = {}) => ({
  number: 904, title: 't', areas: ['tooling'], openDeps: [], blockedReason: null, needsPlan: false,
  followUp: true, root: 5, safety: false, siblings: [sibling(904)], rootDesigns: [], ...extra,
})
const followRun = (extra = {}, overrides = {}) => run({ select: () => ({ issues: [followIssue(extra)], knownRoots: ROOT_NUMBERS }), ...overrides })
const THIRD = { siblings: [sibling(901), sibling(902), sibling(904)] }
const stopped = (r, reason) => {
  assert.equal(r.count('implement'), 0)
  assert.equal(r.result.results.length, 0)
  assert.match(r.result.skipped[0].blockedReason, reason)
}
const RESUMED = { ok: true, title: 't', areas: ['tooling'], branch: 'issue-904-x', worktree: 'D:/w/issue-904', publicApiChanged: false, touchesConcurrency: false, summary: 's', followUp: true, root: 5 }
const resumeRun = (extra = {}, overrides = {}) => run({ resume: () => ({ ...RESUMED, ...extra }), ...overrides }, { resume: [{ issue: 904, pr: PR }] })

test('#1261 根の一覧（docs/design/roots.md）の番号は、重複せず、増える順に並ぶ（欠番はよい）', () => {
  const text = readFileSync(join(here, '..', '..', 'docs', 'design', 'roots.md'), 'utf8')
  const numbers = text.split('\n').map(l => /^\| *([0-9]+) *\|/.exec(l)?.[1]).filter(Boolean).map(Number)
  assert.ok(numbers.length > 0)
  assert.deepEqual(numbers, [...new Set(numbers)].sort((a, b) => a - b))
})

test('#1261 3 件目の後追いは、選択の段階で止まる', async () => {
  stopped(await followRun(THIRD), /根 5 の後追いの 3 件目/)
})

test('#1261 2 件目までの後追いは実装に進み、実装の指示に根の番号と 3 行が入る', async () => {
  const r = await followRun({ siblings: [sibling(901), sibling(904), sibling(905)] })
  assert.equal(r.issue.status, 'merged')
  const p = r.promptOf('implement')
  for (const line of ['根: 5\n', '守る不変条件:', '検査器に足した形:']) assert.ok(p.includes(line), line)
  assert.doesNotMatch(p, /根の設計: 5/)
  assert.equal(r.count('root-check'), 1)
  assert.equal(r.count('root-fix'), 0)
})

test('#1261 根の番号がない後追いは、選択の段階で止まる', async () => {
  stopped(await followRun({ root: null, siblings: [] }), /根の番号がない/)
})

test('#1261 一覧にない根の番号の後追いは、選択の段階で止まる', async () => {
  stopped(await followRun({ root: 99 }), /根 99 は docs\/design\/roots\.md にない番号/)
})

test('#1261 一覧が読めなければ（knownRoots が空）、後追いは止まる', async () => {
  stopped(await run({ select: () => ({ issues: [followIssue()], knownRoots: [] }) }), /にない番号/)
})

test('#1261 根の行の一覧に自分が入っていなければ（集め損ね・外部の作者）、件数を信じずに止まる', async () => {
  stopped(await followRun({ siblings: [] }), /件数を数えられない/)
  stopped(await followRun({ siblings: [sibling(901), sibling(902)] }), /件数を数えられない/)
})

test('#1261 安全に関わる例外は 3 件目でも直し、根の設計の Issue を同時に作らせて、マージの前に確かめる', async () => {
  const r = await followRun({ ...THIRD, safety: true }, { 'root-check': () => checked(['根: 5'], { ...THIRD, rootDesigns: [openDesign] }) })
  assert.equal(r.issue.status, 'merged')
  assert.match(r.promptOf('implement'), /同時に、根の設計の Issue を作る（本文に行の頭から `根の設計: 5`/)
  assert.equal(r.count('root-fix'), 0)
})

test('#1261 安全の例外で根の設計の Issue が作られていなければ、1 回整えさせて、それでもなければマージしない', async () => {
  const r = await followRun({ ...THIRD, safety: true }, { 'root-check': () => checked(['根: 5'], THIRD) })
  assert.equal(r.count('root-fix'), 1)
  assert.match(r.promptOf('root-fix'), /開いた根の設計の Issue（本文に行の頭から `根の設計: 5`）がまだなければ/)
  assert.equal(r.count('merge'), 0)
  assert.equal(r.issue.status, 'needs_human')
})

for (const stateReason of ['COMPLETED', 'NOT_PLANNED']) {
  test(`#1261 安全の例外は、閉じた古い根の設計の Issue（${stateReason}）では通らない`, async () => {
    const closed = { number: 800, state: 'CLOSED', stateReason, closedAt: '2026-12-24T00:00:00Z' }
    const r = await followRun({ ...THIRD, safety: true, rootDesigns: [closed] }, { 'root-check': () => checked(['根: 5'], { ...THIRD, rootDesigns: [closed] }) })
    assert.equal(r.count('root-fix'), 1)
    assert.equal(r.count('merge'), 0)
    assert.match(r.promptOf('cross-check'), /開いた根の設計の Issue/)
  })
}

test('#1261 根の設計の Issue が開いている間は、1 件目でも単独で直さない', async () => {
  stopped(await followRun({ rootDesigns: [openDesign] }), /根の設計の Issue が開いている/)
})

test('#1261 根の設計が完了で閉じたら、その後の Issue から数え直す。取りやめ（NOT_PLANNED）では数え直さない', async () => {
  const design = stateReason => [{ number: 800, state: 'CLOSED', stateReason, closedAt: '2026-12-26T00:00:00Z' }]
  const siblings = [sibling(901), sibling(902), sibling(904, '2026-12-27T00:00:00Z')]
  const facts = { siblings, rootDesigns: design('COMPLETED') }
  const reset = await followRun(facts, { 'root-check': () => checked(['根: 5'], facts) })
  assert.equal(reset.issue.status, 'merged')
  stopped(await followRun({ siblings, rootDesigns: design('NOT_PLANNED') }), /3 件目/)
})

test('#1261 後追いでない Issue（計画のタスク）は、根の番号がなくても止めず、番号も確かめない', async () => {
  const r = await followRun({ followUp: false, root: null, siblings: [] })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('root-check'), 0)
})

test('#1261 選択の指示に、後追いの定義と、根の行を集めるコマンドと、一覧の番号の読み方が入る', async () => {
  const r = await run()
  const p = r.promptOf('select')
  assert.match(p, /followUp: 後追い/)
  assert.match(p, /gh api --paginate 'repos\/neverclear86\/KiBi-Computers\/issues\?state=all&per_page=100'/)
  assert.match(p, /git show origin\/main:docs\/design\/roots\.md/)
  assert.ok(r.schemaOf('select').required.includes('knownRoots'))
})

test('#1261 根の行を集めるコマンドは、オーナー・共同作業者の Issue だけを数え、マージの前の確かめでは根で絞る', async () => {
  const r = await followRun()
  const check = r.promptOf('root-check')
  for (const who of ['OWNER', 'MEMBER', 'COLLABORATOR']) assert.ok(check.includes(`.author_association == "${who}"`), who)
  assert.match(check, /select\(\.pull_request == null and /)
  assert.match(check, /\| select\(\.root == 5\)'/)
})

for (const [name, lines, reason] of [
  ['番号の行がない', [], /`根: <番号>` の行がない/],
  ['番号が書いていない', ['根: <番号>'], /`根: <番号>` の行がない/],
  ['一覧にない番号', ['根: 99'], /根の番号 99 が/],
  ['Issue の根と違う番号', ['根: 3'], /根の番号 3 が、Issue の根 5 と違う/],
]) {
  test(`#1261 不具合の直しの PR に${name}なら、1 回整えさせて、直らなければマージしない`, async () => {
    const r = await followRun({}, { 'root-check': () => checked(lines) })
    assert.equal(r.count('root-check'), 2)
    assert.equal(r.count('root-fix'), 1)
    assert.match(r.promptOf('root-fix'), /`根: 5`（Issue の根/)
    assert.equal(r.count('merge'), 0)
    assert.equal(r.issue.status, 'needs_human')
    assert.match(r.promptOf('cross-check'), reason)
  })
}

test('#1261 整えたあとで番号の行があれば、マージする', async () => {
  const r = await followRun({}, { 'root-check': [checked([]), checked(['根：5（保存の状態）'])] })
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('root-fix'), 1)
})

test('#1261 根の番号の確かめが結果を返さなければ、マージしない', async () => {
  const r = await followRun({}, { 'root-check': () => null })
  assert.equal(r.count('merge'), 0)
  assert.equal(r.issue.status, 'needs_human')
})

test('#1261 マージの前の確かめで件数の一覧に自分が入っていなければ、マージしない', async () => {
  const r = await followRun({}, { 'root-check': () => checked(['根: 5'], { siblings: [] }) })
  assert.equal(r.count('merge'), 0)
  assert.match(r.promptOf('cross-check'), /件数を数えられない/)
})

test('#1261 resume した後追いの PR も、マージの前に根の番号を確かめる', async () => {
  const r = await resumeRun()
  assert.equal(r.issue.status, 'merged')
  assert.equal(r.count('root-check'), 1)
})

test('#1261 resume した 3 件目の PR は、開いた根の設計の Issue がなければ整えさせて、それでもなければマージしない', async () => {
  const r = await resumeRun({}, { 'root-check': () => checked(['根: 5'], THIRD) })
  assert.equal(r.count('root-fix'), 1)
  assert.match(r.promptOf('root-fix'), /根の設計: 5/)
  assert.equal(r.count('merge'), 0)
  assert.equal(r.issue.status, 'needs_human')
  const open = await resumeRun({}, { 'root-check': () => checked(['根: 5'], { ...THIRD, rootDesigns: [openDesign] }) })
  assert.equal(open.issue.status, 'merged')
})

test('#1261 resume した PR の Issue に根の行がなければ、表の番号を選んで書かせ（`根: null` にしない）、あれば通る', async () => {
  const r = await resumeRun({ root: null }, { 'root-check': [checked([], { siblings: [] }), checked(['根: 3'], { siblings: [] })] })
  assert.equal(r.issue.status, 'merged')
  const fix = r.promptOf('root-fix')
  assert.doesNotMatch(fix, /null/)
  assert.match(fix, /`docs\/design\/roots\.md` の表から、この不具合の根に当たるものを選ぶ/)
  assert.match(r.promptOf('root-check'), /siblings と rootDesigns は \[\] にする/)
})

test('#1261 レビューの最初の観点は「同じ根の別の形が残っていないか」で、ずれは設計書の節と PR 本文で見る', async () => {
  const finding = { file: 'a.kt', line: 1, severity: 'should', problem: 'p' }
  const r = await run({ review: () => ({ findings: [finding] }) })
  assert.match(r.promptOf('review'), /観点: 同じ根の別の形が残っていないか/)
  assert.match(r.promptOf('review'), /設計書（`docs\/design\/`）の節・PR 本文と実装のずれ/)
  assert.match(r.promptOf('verify'), /同じ根の別の形が残っていること、設計書（`docs\/design\/`）の節・PR 本文と実装のずれ/)
  assert.doesNotMatch(SOURCE, /ADR・KDoc/)
})

test('#1261 別の Issue を作りうる段階の指示に、後追いの Issue は根の番号を書く決まりが入る', async () => {
  const finding = { file: 'a.kt', line: 1, severity: 'must', problem: 'p' }
  const r = await run({ review: [{ findings: [finding] }], verify: [{ confirmed: [0], notes: '' }], fix: [{ pushed: true, summary: 'ok', gradleStillRunning: false, runningLogs: [] }] })
  for (const kind of ['implement', 'fix']) assert.match(r.promptOf(kind), /不具合の後追いなら、本文に行の頭から `根: <番号>` を書く/, kind)
  assert.match(r.promptOf('implement'), /再現テストのパッチがあれば、数えた値/)
})

test('#1261 不安定なテストの Issue を作りうる段階の指示にも、根の番号を書く決まりが入る', async () => {
  const rule = /本文に行の頭から `根: <番号>` を書く（番号は `docs\/design\/roots\.md` の表。不安定なテストはふつう 8/
  const single = await run({ ci: [FAILED_CI, OK_CI], 'ci-fix': [{ pushed: false, rerun: true, summary: 'flaky' }], merge: [CI_FAIL], 'merge-flaky': [FLAKY], 'merge-rerun': [MERGED] })
  for (const kind of ['ci-fix', 'merge-flaky']) assert.match(single.promptOf(kind), rule, kind)
  const stacked = await stackRun({ 'stack-merge-flaky': [S_FLAKY], 'stack-merge-rerun': [S_MERGED] })
  assert.match(stacked.promptOf('stack-merge-flaky'), rule)
})
