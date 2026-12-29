// 用独立内存表对照桌面实际 SQL、共享 Rust 核心（core-rs）FSRS-6 参数优化与留存度测算。只使用合成复习记录。
import assert from 'node:assert/strict';
import test from 'node:test';
import { existsSync, readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { join, resolve } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { fileURLToPath } from 'node:url';

if (!process.env.KASANERI_DESKTOP) throw Error('请设置 KASANERI_DESKTOP 指向桌面源码目录。');
const root = resolve(process.env.KASANERI_DESKTOP);
const desktop = createRequire(join(root, 'package.json'));
const kndroidRoot = fileURLToPath(new URL('../..', import.meta.url));

// 确认 Stage 2a 已彻底移除 2.19 MB WASM optimizer.js
assert.equal(existsSync(join(kndroidRoot, 'app', 'src', 'main', 'assets', 'mobile', 'optimizer.js')), false);

const bundledDesktop = desktop('esbuild').buildSync({
  stdin: {
    resolveDir: root,
    contents: `
      export { optimizeParameters, retentionReport } from './src/study/analytics/optimizer';
      export { normalizeSettings } from './src/core/settings';
      export { isRustCoreLoaded } from './src/core/rust-core';
    `,
  },
  bundle: true,
  format: 'cjs',
  platform: 'node',
  write: false,
  loader: { '.md': 'text' },
});
const desktopMod = {};
new Function('require', 'module', '__filename', '__dirname', bundledDesktop.outputFiles[0].text)(
  desktop,
  desktopMod,
  join(root, 'package.json'),
  root,
);
const { optimizeParameters, retentionReport, normalizeSettings, isRustCoreLoaded } = desktopMod.exports;

// 直接打包移动端 offline-optimizer.ts（与安卓实际运行同一份 Rust core-rs 管线）
const mobileOptSrc = readFileSync(join(kndroidRoot, 'tools', 'mobile', 'engine', 'offline-optimizer.ts'), 'utf8')
  .replaceAll('../src/', './src/');
const bundledMobile = desktop('esbuild').buildSync({
  stdin: {
    resolveDir: root,
    contents: mobileOptSrc,
    loader: 'ts',
  },
  bundle: true,
  format: 'cjs',
  platform: 'node',
  write: false,
});
const mobileMod = {};
new Function('require', 'module', '__filename', '__dirname', bundledMobile.outputFiles[0].text)(
  desktop,
  mobileMod,
  join(root, 'package.json'),
  root,
);
const { runOptimizer } = mobileMod.exports;

function train(input, rows) {
  return runOptimizer(input, rows, new AbortController().signal);
}

function fixture(t) {
  const sql = new DatabaseSync(':memory:');
  t.after(() => sql.close());
  sql.exec(`
    CREATE TABLE nodes(id TEXT PRIMARY KEY,kind TEXT,deleted_at INTEGER);
    CREATE TABLE review_cards(node_id TEXT PRIMARY KEY,review_deck_id TEXT);
    CREATE TABLE review_decks(id TEXT PRIMARY KEY,deleted_at INTEGER);
    CREATE TABLE review_log(event_id TEXT PRIMARY KEY,node_id TEXT,reviewed_at INTEGER,rating INTEGER,before_state TEXT,after_state TEXT,details TEXT,undone_at INTEGER);
    INSERT INTO review_decks VALUES ('d',NULL);
  `);
  const add = sql.prepare("INSERT INTO review_log VALUES(?,?,?,?,?,'{}',?,NULL)");
  let n = 0;
  for (let i = 1; i <= 100; i++) {
    const id = 'sample-' + i;
    sql.prepare("INSERT INTO nodes VALUES(?,'cloze',NULL)").run(id);
    sql.prepare("INSERT INTO review_cards VALUES(?,'d')").run(id);
    for (let j = 0; j < 8; j++) {
      const time = 1700000000000 + i * 5000 + (j * j + j) * 86400000;
      const details = i === 2 ? { anki: { type: j ? 1 : 0, time: 1024 }, training: { segmentStart: 1700200000000 } } : { durationMs: 1234 };
      add.run('event-' + ++n, id, time, (i + j * 3) % 13 === 0 ? 1 : 3, JSON.stringify({ state: j ? 2 : 0 }), JSON.stringify(details));
    }
  }
  for (const detail of [{ shortTermRepeat: true }, { anki: { type: 4 } }, { anki: { type: '5' } }, { anki: { type: 3, factor: 0 } }])
    add.run('event-' + ++n, 'sample-1', 1700000000000, 1, '{}', JSON.stringify(detail));
  for (const value of ['[1]', '{', '{"state":"bad"}'])
    add.run('event-' + ++n, 'sample-1', 1700000000000, 1, value, '{}');
  const rows = sql.prepare('SELECT * FROM review_log ORDER BY reviewed_at DESC,event_id DESC').all();
  return { repo: { query: s => sql.prepare(s) }, rows };
}

test('FSRS-6 本机 Rust 核心训练与桌面同源输入、拟合、权重和采用资格完全一致', async t => {
  assert.equal(isRustCoreLoaded(), true);
  const { repo, rows } = fixture(t);
  const profile = normalizeSettings({ fsrsVersion: 'FSRS-6' });
  const input = {
    folderId: null,
    modelVersion: 'FSRS-6',
    enableShortTerm: profile.enableShortTerm,
    currentWeights: null,
    comparisonProfile: profile,
    nextDayStartsAt: 4,
    timezone: 'Asia/Shanghai',
  };
  const pc = await optimizeParameters(repo, input);
  const mobile = await train(input, rows);
  for (const k of ['reviewCount', 'trainingItemCount', 'cardCount']) assert.equal(mobile[k], pc[k]);
  assert.equal(pc.reviewCount, 800);
  assert.equal(mobile.weights.length, 21);
  assert.equal(mobile.weights.length, pc.weights.length);
  for (const [i, w] of pc.weights.entries()) assert.ok(Math.abs(w - mobile.weights[i]) < 0.00001, '参数 ' + i);
  for (const k of ['eligibility', 'reason', 'healthChecked', 'healthStatus', 'fitImproved'])
    assert.equal(mobile.assessment[k], pc.assessment[k]);
  assert.equal(mobile.comparison.status, 'compared');
  for (const kind of ['current', 'candidate'])
    for (const k of ['logLoss', 'rmseBins'])
      assert.ok(Math.abs(mobile.comparison[kind][k] - pc.comparison[kind][k]) < 0.00001);
  await assert.rejects(train({ ...input, ignoreRevlogsBefore: 1800000000000 }, rows), /至少 50 条/);
  await assert.rejects(train(input, rows.slice(0, 49)), /至少 50 条/);
  await assert.rejects(train({ ...input, modelVersion: 'FSRS-7' }, rows), /仅支持 FSRS-6/);
});

test('测算留存度按时间段、复习间隔和难度逐桶对照桌面（共用 Rust core-rs）', async t => {
  const { repo } = fixture(t);
  const now = 1708000000000;
  repo.query('DELETE FROM review_log').run();
  const add = repo.query('INSERT INTO review_log VALUES(?,?,?,?,?,?,?,NULL)');
  const day = 86400000;
  for (const age of [0, 1, 8, 20, 31, 370]) {
    for (const gap of [0.5, 1, 20, 21, 42]) {
      const at = now - age * day;
      add.run(
        age + '-' + gap,
        'sample-1',
        at,
        gap === 21 ? 1 : 3,
        JSON.stringify({ lastReviewAt: new Date(at - gap * day).toISOString() }),
        JSON.stringify({ difficulty: gap > 10 ? 6 : 4 }),
        '{}',
      );
    }
  }
  add.run('anki', 'sample-2', now, 2, 'null', '{}', '{"anki":{"type":1,"lastIvl":-86400}}');
  add.run('skip', 'sample-2', now, 2, 'null', '{}', '{"anki":{"type":4,"lastIvl":23}}');
  const rows = repo.query("SELECT *,json_extract(after_state,'$.difficulty') difficulty FROM review_log").all();
  const pc = retentionReport(repo, { now });
  const mobile = await train({ report: true, now }, rows);
  for (const k of ['overall', 'byDifficulty', 'byInterval', 'periods']) assert.deepEqual(mobile[k], pc[k]);
  assert.equal(mobile.overall.total, 25);
  const boundary = new Date(now);
  boundary.setHours(6,0,0,0);
  const at=boundary.getTime()+1;
  for(const hour of [0,6,9]){
    const pcWindow=retentionReport(repo,{now:at},hour);
    const androidWindow=await train({report:true,now:at,dayStartHour:hour},rows);
    assert.deepEqual(androidWindow.periods,pcWindow.periods);
  }
});
