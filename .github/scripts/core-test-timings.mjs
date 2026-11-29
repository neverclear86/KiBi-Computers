// CI の core-test の組ごとに、クラスごとのテストの秒数を集める（#1000）。
//
// 組分けの目安 heavyTestClassSeconds（core/build.gradle.kts）を、CI（Linux）の実測で直すための測る口。
// 今までは、テスト結果の XML が落ちたときにしか artifact に残らず、成功した run の秒数が取れなかった。
//
// 使い方:
//   node core-test-timings.mjs record --start <段の前の epoch 秒> --shard <k/N> --out <JSON> <XML のディレクトリ>...
//     XML（Gradle の JUnit 形式）の testsuite の time を、トップレベルのクラス（`$` の前）ごとに足す。
//     testsuite の timestamp が --start より前のものは、ビルドキャッシュから戻った（この run で測っていない）古い結果とみなし、
//     秒数に入れずに数だけ数える（core を変えない run では、組 1 の :core:test がキャッシュから戻るため）。
//     JSON を --out に書き、Step Summary 向けの Markdown を標準出力に出す。
//   node core-test-timings.mjs aggregate <JSON か、JSON を含むディレクトリ>...
//     record の JSON（いくつもの run・組）を読み、クラスごとの秒数の中央値と平均、run ごとの組の合計を Markdown で出す。
//     `gh run download <id> -p 'test-timings-core-*' -D <作業ツリーの外>` で取った artifact をまとめて渡す。
//
// 依存なし（Node の標準ライブラリだけ。ubuntu-latest のランナーにある Node で動く）。
import { readFileSync, readdirSync, statSync, writeFileSync, existsSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'

const ATTR = /([A-Za-z_:][\w:.-]*)="([^"]*)"/g

/** XML の本文から testsuite の開きタグの属性を読む（Gradle の JUnit XML は 1 ファイル 1 testsuite） */
export function parseSuites(xml) {
  const suites = []
  for (const m of xml.matchAll(/<testsuite\s([^>]*)>/g)) {
    const attrs = {}
    for (const a of m[1].matchAll(ATTR)) attrs[a[1]] = a[2]
    if (attrs.name === undefined) continue
    suites.push({
      name: attrs.name,
      tests: Number(attrs.tests ?? 0),
      time: Number(attrs.time ?? 0),
      timestamp: attrs.timestamp,
    })
  }
  return suites
}

/** 内部クラス（`Foo$Bar`）は外側のクラスと同じ組に入るので、外側の名前で足す（core/build.gradle.kts の topLevelClassName と同じ） */
export const topLevelClassName = name => name.split('$')[0]

/** timestamp（UTC。`Z` のない形も UTC として読む）を epoch 秒にする。読めなければ null */
export function timestampSeconds(ts) {
  if (!ts) return null
  const ms = Date.parse(/[zZ]|[+-]\d\d:?\d\d$/.test(ts) ? ts : `${ts}Z`)
  return Number.isNaN(ms) ? null : Math.floor(ms / 1000)
}

/**
 * タスクごとの testsuite を集める。
 * @param tasks `{ <タスク名>: [suite...] }`
 * @param startEpoch この段の前の時刻（epoch 秒）。これより前に始まった suite は古い（キャッシュから戻った）とみなす
 */
export function summarize(tasks, startEpoch) {
  const classes = {}
  const totals = {}
  const stale = {}
  for (const [task, suites] of Object.entries(tasks)) {
    totals[task] = { seconds: 0, tests: 0, suites: 0 }
    stale[task] = { suites: 0, tests: 0 }
    for (const s of suites) {
      const started = timestampSeconds(s.timestamp)
      // timestamp が読めないものは、測ったかどうか分からないので古い側に数える（秒数に混ぜない）
      if (started === null || started < startEpoch) {
        stale[task].suites++
        stale[task].tests += s.tests
        continue
      }
      const cls = topLevelClassName(s.name)
      classes[cls] = round3((classes[cls] ?? 0) + s.time)
      totals[task].seconds = round3(totals[task].seconds + s.time)
      totals[task].tests += s.tests
      totals[task].suites++
    }
  }
  return { classes, totals, stale }
}

const round3 = x => Math.round(x * 1000) / 1000
const fmt = x => x.toFixed(1)
const short = name => name.replace(/^pro\.ikili\.kibicomputers\.core\./, '')

/** record の結果を Step Summary 向けの Markdown にする */
export function recordMarkdown(result, top = 30) {
  const lines = [`### core のテストの秒数（組 ${result.shard}）`, '']
  for (const [task, t] of Object.entries(result.totals)) {
    const st = result.stale[task]
    const parts = [`\`:core:${task}\`: ${fmt(t.seconds)} 秒（${t.suites} クラス・${t.tests} 件）`]
    if (st.suites > 0) parts.push(`キャッシュから戻った（この run で測っていない）${st.suites} クラス・${st.tests} 件は除いた`)
    lines.push(`- ${parts.join('。')}`)
  }
  const sorted = Object.entries(result.classes).sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))
  if (sorted.length === 0) {
    lines.push('', 'この run で測ったクラスはない。')
    return lines.join('\n') + '\n'
  }
  lines.push('', `上位 ${Math.min(top, sorted.length)} クラス（全 ${sorted.length} クラスは artifact \`test-timings-core-*\` の JSON）:`, '', '| クラス | 秒 |', '| --- | ---: |')
  for (const [cls, sec] of sorted.slice(0, top)) lines.push(`| \`${short(cls)}\` | ${fmt(sec)} |`)
  return lines.join('\n') + '\n'
}

const median = xs => {
  const s = [...xs].sort((a, b) => a - b)
  const m = s.length >> 1
  return s.length % 2 ? s[m] : (s[m - 1] + s[m]) / 2
}

/**
 * record の JSON をいくつも読み、クラスごとの中央値・平均と、run ごとの組の合計（測ったものだけ）を出す。
 * 同じクラスが同じ run の 2 つの組に出たら（組分けの誤り）、そのことを書く。
 */
export function aggregate(records) {
  const perClass = {}
  const runs = {}
  const duplicates = []
  for (const r of records) {
    const runKey = `${r.run ?? '?'}#${r.attempt ?? '?'}`
    const run = (runs[runKey] ??= { shards: {}, seen: {}, expected: null })
    // 組の名前は `k/N`。N（組の総数）を覚えて、その run（attempt）に組がそろっているかを後で見る
    const total = Number(/\/(\d+)$/.exec(String(r.shard))?.[1])
    if (Number.isFinite(total) && total > 0) run.expected = Math.max(run.expected ?? 0, total)
    const measured = Object.values(r.totals).reduce((s, t) => s + t.seconds, 0)
    const staleSuites = Object.values(r.stale).reduce((s, t) => s + t.suites, 0)
    run.shards[r.shard] = { seconds: round3(measured), staleSuites }
    for (const [cls, sec] of Object.entries(r.classes)) {
      if (run.seen[cls] !== undefined && run.seen[cls] !== r.shard) duplicates.push(`${cls}（run ${runKey} の組 ${run.seen[cls]} と ${r.shard}）`)
      run.seen[cls] = r.shard
      ;(perClass[cls] ??= []).push(sec)
    }
  }
  // 組が欠けた run（落ちた組・記録の段の失敗・failed だけの回し直しで attempt ごとに組が欠けたもの）は、差を出さない
  for (const run of Object.values(runs)) run.complete = run.expected !== null && Object.keys(run.shards).length === run.expected
  const classes = Object.entries(perClass)
    .map(([cls, xs]) => ({ cls, n: xs.length, median: round3(median(xs)), mean: round3(xs.reduce((a, b) => a + b, 0) / xs.length) }))
    .sort((a, b) => b.median - a.median || a.cls.localeCompare(b.cls))
  return { classes, runs, duplicates }
}

export function aggregateMarkdown(agg, top = 40) {
  const lines = ['## run ごとの組の秒数（XML の time の合計。キャッシュから戻ったクラスは除く。組がそろわない run は差を出さない）', '']
  const shardNames = [...new Set(Object.values(agg.runs).flatMap(r => Object.keys(r.shards)))].sort()
  lines.push(`| run | ${shardNames.join(' | ')} | 最大 − 最小 |`, `| --- | ${shardNames.map(() => '---:').join(' | ')} | ---: |`)
  for (const [key, r] of Object.entries(agg.runs).sort()) {
    const cells = shardNames.map(s => {
      const v = r.shards[s]
      if (!v) return '-'
      return v.staleSuites > 0 ? `${fmt(v.seconds)}（キャッシュ ${v.staleSuites}）` : fmt(v.seconds)
    })
    // キャッシュから戻ったクラスのある組は、差の計算から外す
    const full = shardNames.map(s => r.shards[s]).filter(v => v && v.staleSuites === 0).map(v => v.seconds)
    // 組の数がそろわない run は、残った組だけの差が 4 組そろった run の差と区別できないので、差を出さない
    const spread = r.complete && full.length >= 2 ? fmt(Math.max(...full) - Math.min(...full)) : '-'
    const label = r.complete ? key : `${key}（組が欠けた: ${Object.keys(r.shards).length}/${r.expected ?? '?'}）`
    lines.push(`| ${label} | ${cells.join(' | ')} | ${spread} |`)
  }
  lines.push('', `## クラスごとの秒数（上位 ${Math.min(top, agg.classes.length)}。中央値の降順）`, '', '| クラス | 回数 | 中央値 | 平均 |', '| --- | ---: | ---: | ---: |')
  for (const c of agg.classes.slice(0, top)) lines.push(`| \`${short(c.cls)}\` | ${c.n} | ${fmt(c.median)} | ${fmt(c.mean)} |`)
  if (agg.duplicates.length > 0) lines.push('', '## 同じ run の 2 つの組に出たクラス（組分けの誤り）', '', ...agg.duplicates.map(d => `- ${d}`))
  return lines.join('\n') + '\n'
}

function readXmlDir(dir) {
  if (!existsSync(dir)) return []
  return readdirSync(dir)
    .filter(f => f.endsWith('.xml'))
    .sort()
    .flatMap(f => parseSuites(readFileSync(join(dir, f), 'utf8')))
}

function collectJson(path) {
  if (statSync(path).isDirectory()) return readdirSync(path).sort().flatMap(f => collectJson(join(path, f)))
  return path.endsWith('.json') ? [JSON.parse(readFileSync(path, 'utf8'))] : []
}

function parseArgs(argv) {
  const opts = {}
  const rest = []
  for (let i = 0; i < argv.length; i++) {
    if (argv[i].startsWith('--')) opts[argv[i].slice(2)] = argv[++i]
    else rest.push(argv[i])
  }
  return { opts, rest }
}

export function main(argv, env = process.env) {
  const [mode, ...args] = argv
  const { opts, rest } = parseArgs(args)
  if (mode === 'record') {
    const start = Number(opts.start)
    if (!Number.isFinite(start) || !opts.shard || !opts.out || rest.length === 0) {
      throw new Error('使い方: record --start <epoch 秒> --shard <k/N> --out <JSON> <XML のディレクトリ>...')
    }
    // タスク名はディレクトリの最後の名前（core/build/test-results/test → test、testSerial → testSerial）
    const tasks = Object.fromEntries(rest.map(d => [d.replace(/[\\/]+$/, '').split(/[\\/]/).pop(), readXmlDir(d)]))
    const result = {
      shard: opts.shard,
      run: env.GITHUB_RUN_ID ?? null,
      attempt: env.GITHUB_RUN_ATTEMPT ?? null,
      sha: env.GITHUB_SHA ?? null,
      start,
      ...summarize(tasks, start),
    }
    writeFileSync(opts.out, JSON.stringify(result, null, 2) + '\n')
    return recordMarkdown(result)
  }
  if (mode === 'aggregate') {
    if (rest.length === 0) throw new Error('使い方: aggregate <JSON か、JSON を含むディレクトリ>...')
    return aggregateMarkdown(aggregate(rest.flatMap(collectJson)))
  }
  throw new Error(`知らないモード: ${mode}（record か aggregate）`)
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  try {
    process.stdout.write(main(process.argv.slice(2)))
  } catch (e) {
    process.stderr.write(`${e.message}\n`)
    process.exit(2)
  }
}
