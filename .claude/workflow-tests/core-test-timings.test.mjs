// CI の core-test の組ごとのクラスの秒数を集めるスクリプト（.github/scripts/core-test-timings.mjs。#1000）の検査。
// CI はこのテストを回さないので、手元の `node --test .claude/workflow-tests/` で確かめる。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, mkdirSync, writeFileSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, dirname } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const here = dirname(fileURLToPath(import.meta.url))
const { parseSuites, summarize, timestampSeconds, main, aggregate } = await import(pathToFileURL(join(here, '..', '..', '.github', 'scripts', 'core-test-timings.mjs')).href)

const START = timestampSeconds('2026-11-29T10:00:00Z')
const suite = (name, time, timestamp, tests = 1) =>
  `<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="${name}" tests="${tests}" skipped="0" failures="0" errors="0" timestamp="${timestamp}" hostname="h" time="${time}">\n  <properties/>\n</testsuite>\n`

test('testsuite の名前・件数・秒数・時刻を読む', () => {
  const s = parseSuites(suite('pro.ikili.kibicomputers.core.kernel.ShellTest', '12.5', '2026-11-29T10:01:00.123Z', 7))
  assert.deepEqual(s, [{ name: 'pro.ikili.kibicomputers.core.kernel.ShellTest', tests: 7, time: 12.5, timestamp: '2026-11-29T10:01:00.123Z' }])
})

test('時刻は Z のない形も UTC として読む', () => {
  assert.equal(timestampSeconds('2026-11-29T10:00:00'), START)
  assert.equal(timestampSeconds('2026-11-29T10:00:00.999Z'), START)
  assert.equal(timestampSeconds(undefined), null)
  assert.equal(timestampSeconds('garbage'), null)
})

test('内部クラスは外側のクラスに足し、段の前に始まった（キャッシュから戻った）suite は秒数に入れない', () => {
  const r = summarize({
    test: [
      { name: 'a.Outer', tests: 2, time: 3, timestamp: '2026-11-29T10:00:05Z' },
      { name: 'a.Outer$Inner', tests: 1, time: 1.5, timestamp: '2026-11-29T10:00:09Z' },
      { name: 'a.Old', tests: 4, time: 99, timestamp: '2026-11-28T09:00:00Z' },
      { name: 'a.NoTime', tests: 1, time: 50, timestamp: undefined },
    ],
    testSerial: [{ name: 'a.Serial', tests: 1, time: 10, timestamp: '2026-11-29T10:00:00Z' }],
  }, START)
  assert.deepEqual(r.classes, { 'a.Outer': 4.5, 'a.Serial': 10 })
  assert.deepEqual(r.totals.test, { seconds: 4.5, tests: 3, suites: 2 })
  assert.deepEqual(r.stale.test, { suites: 2, tests: 5 })
  assert.deepEqual(r.totals.testSerial, { seconds: 10, tests: 1, suites: 1 })
  assert.deepEqual(r.stale.testSerial, { suites: 0, tests: 0 })
})

test('record は JSON を書き、Step Summary の Markdown を返す。ないディレクトリ（NO-SOURCE）は 0 件', t => {
  const d = mkdtempSync(join(tmpdir(), 'timings-'))
  t.after(() => rmSync(d, { recursive: true, force: true }))
  const testDir = join(d, 'test-results', 'test')
  mkdirSync(testDir, { recursive: true })
  writeFileSync(join(testDir, 'TEST-a.xml'), suite('pro.ikili.kibicomputers.core.kernel.ShellTest', '20', '2026-11-29T10:02:00Z', 3))
  writeFileSync(join(testDir, 'TEST-b.xml'), suite('pro.ikili.kibicomputers.core.kernel.BasicCommandsTest', '5', '2026-11-29T09:00:00Z', 2))
  const out = join(d, 'timings.json')
  const md = main(['record', '--start', String(START), '--shard', '2/4', '--out', out, testDir, join(d, 'test-results', 'testSerial')],
    { GITHUB_RUN_ID: '123', GITHUB_RUN_ATTEMPT: '1', GITHUB_SHA: 'abc' })
  const json = JSON.parse(readFileSync(out, 'utf8'))
  assert.equal(json.shard, '2/4')
  assert.equal(json.run, '123')
  assert.deepEqual(json.classes, { 'pro.ikili.kibicomputers.core.kernel.ShellTest': 20 })
  assert.deepEqual(json.totals.testSerial, { seconds: 0, tests: 0, suites: 0 })
  assert.match(md, /`:core:test`: 20\.0 秒（1 クラス・3 件）。キャッシュから戻った（この run で測っていない）1 クラス・2 件は除いた/)
  assert.match(md, /\| `kernel\.ShellTest` \| 20\.0 \|/)
})

test('record は引数が足りなければ投げる', () => {
  assert.throws(() => main(['record', '--shard', '1/4', '--out', 'x.json', 'dir']), /使い方/)
  assert.throws(() => main(['bogus']), /知らないモード/)
})

const rec = (run, shard, classes, staleSuites = 0, attempt = '1') => ({
  run, attempt, shard,
  classes,
  totals: { test: { seconds: Object.values(classes).reduce((a, b) => a + b, 0), tests: 1, suites: 1 } },
  stale: { test: { suites: staleSuites, tests: staleSuites } },
})

test('aggregate は組が欠けた run（落ちた組・attempt ごとに欠けた run）の差を出さず、そろった run と区別する', () => {
  const md = main(['aggregate', ...writeRecords([
    // run 1: 4 組そろう
    rec('1', '1/4', { 'a.A': 10 }), rec('1', '2/4', { 'a.B': 30 }), rec('1', '3/4', { 'a.C': 20 }), rec('1', '4/4', { 'a.D': 25 }),
    // run 2: 組 3 が落ちて 3 組しかない
    rec('2', '1/4', { 'a.A': 11 }), rec('2', '2/4', { 'a.B': 31 }), rec('2', '4/4', { 'a.D': 26 }),
    // run 3: attempt 1 は組 1・2 だけ、failed だけを回し直した attempt 2 は組 3・4 だけ
    rec('3', '1/4', { 'a.A': 12 }, 0, '1'), rec('3', '2/4', { 'a.B': 32 }, 0, '1'),
    rec('3', '3/4', { 'a.C': 22 }, 0, '2'), rec('3', '4/4', { 'a.D': 27 }, 0, '2'),
  ])])
  assert.match(md, /\| 1#1 \| 10\.0 \| 30\.0 \| 20\.0 \| 25\.0 \| 20\.0 \|/)
  assert.match(md, /\| 2#1（組が欠けた: 3\/4） \| 11\.0 \| 31\.0 \| - \| 26\.0 \| - \|/)
  assert.match(md, /\| 3#1（組が欠けた: 2\/4） \| 12\.0 \| 32\.0 \| - \| - \| - \|/)
  assert.match(md, /\| 3#2（組が欠けた: 2\/4） \| - \| - \| 22\.0 \| 27\.0 \| - \|/)
})

test('aggregate は全部がキャッシュから戻った組（測ったクラスのない組）を差から外し、組の数にはそのまま数える', () => {
  const allCached = { run: '1', attempt: '1', shard: '1/4', classes: {}, totals: { test: { seconds: 0, tests: 0, suites: 0 } }, stale: { test: { suites: 5, tests: 9 } } }
  const records = [allCached, rec('1', '2/4', { 'a.B': 30 }), rec('1', '3/4', { 'a.C': 20 }), rec('1', '4/4', { 'a.D': 25 })]
  const agg = aggregate(records)
  assert.equal(agg.runs['1#1'].complete, true)
  assert.deepEqual(agg.classes.map(c => c.cls).sort(), ['a.B', 'a.C', 'a.D'])
  const md = main(['aggregate', ...writeRecords(records)])
  assert.match(md, /\| 1#1 \| 0\.0（キャッシュ 5） \| 30\.0 \| 20\.0 \| 25\.0 \| 10\.0 \|/)
})

test('aggregate は組の名前から総数が読めない記録だけの run を、そろった run として扱わない', () => {
  const agg = aggregate([rec('1', 'x', { 'a.A': 1 }), rec('1', 'y', { 'a.B': 2 })])
  assert.equal(agg.runs['1#1'].complete, false)
})

test('aggregate はクラスごとの中央値と、キャッシュの組を除いた組の差を出し、同じ run の 2 組に出たクラスを書く', () => {
  const agg = aggregate([
    rec('1', '1/4', { 'a.X': 10 }, 3),
    rec('1', '2/4', { 'a.Y': 30 }),
    rec('1', '3/4', { 'a.Z': 20 }),
    rec('1', '4/4', { 'a.W': 25 }),
    rec('2', '1/4', { 'a.X': 14 }),
    rec('2', '2/4', { 'a.Y': 20, 'a.X': 1 }),
    rec('3', '1/4', { 'a.X': 40 }),
  ])
  assert.deepEqual(agg.classes.find(c => c.cls === 'a.X'), { cls: 'a.X', n: 4, median: 12, mean: 16.25 })
  assert.deepEqual(agg.duplicates, ['a.X（run 2#1 の組 1/4 と 2/4）'])
  assert.equal(agg.runs['1#1'].complete, true)
  assert.equal(agg.runs['2#1'].complete, false)
  const md = main(['aggregate', ...writeRecords([rec('1', '1/4', { 'a.X': 10 }, 3), rec('1', '2/4', { 'a.Y': 30 }), rec('1', '3/4', { 'a.Z': 20 }), rec('1', '4/4', { 'a.W': 25 })])])
  // 組 1 はキャッシュから戻ったので、差は組 2・3・4 だけ（30 − 20）
  assert.match(md, /\| 1#1 \| 10\.0（キャッシュ 3） \| 30\.0 \| 20\.0 \| 25\.0 \| 10\.0 \|/)
})

function writeRecords(records) {
  const d = mkdtempSync(join(tmpdir(), 'timings-agg-'))
  process.on('exit', () => rmSync(d, { recursive: true, force: true }))
  records.forEach((r, i) => writeFileSync(join(d, `r${i}.json`), JSON.stringify(r)))
  return [d]
}
