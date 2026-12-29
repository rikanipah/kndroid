import assert from 'node:assert/strict';
import test from 'node:test';
import { createRequire } from 'node:module';
import { join, resolve } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { fileURLToPath } from 'node:url';

if (!process.env.KASANERI_DESKTOP) throw Error('请设置 KASANERI_DESKTOP 指向桌面源码目录。');
const root = resolve(process.env.KASANERI_DESKTOP);
const requireDesktop = createRequire(join(root, 'package.json'));
const { build, buildSync } = requireDesktop('esbuild');
const androidReviewPath = fileURLToPath(new URL('../../tools/mobile/engine/offline-review.ts', import.meta.url));

const desktopMod = {};
const desktopBundle = buildSync({
  stdin: {
    resolveDir: root,
    contents: `
      export { DeckProfiles } from './src/folders/decks';
      export { normalizeSettings } from './src/core/settings';
      export { buildQueue } from './src/study/queue';
      export { DeckSchedulerPool, parseReviewCardState } from './src/study/deck-scheduler';
    `,
  },
  bundle: true,
  write: false,
  format: 'cjs',
  platform: 'node',
  loader: { '.md': 'text' },
});
new Function('require', 'module', desktopBundle.outputFiles[0].text)(requireDesktop, desktopMod);
const { DeckProfiles, normalizeSettings, buildQueue, DeckSchedulerPool, parseReviewCardState } = desktopMod.exports;

const androidMod = {};
const androidBundle = await build({
  entryPoints: [androidReviewPath],
  bundle: true,
  write: false,
  format: 'cjs',
  platform: 'node',
  nodePaths: [join(root, 'node_modules')],
  plugins: [
    {
      name: 'resolve-desktop-src',
      setup(b) {
        b.onResolve({ filter: /^\.\.\/src\// }, args =>
          b.resolve('./src/' + args.path.slice('../src/'.length), {
            resolveDir: root,
            kind: args.kind,
          }),
        );
      },
    },
  ],
});
new Function('require', 'module', androidBundle.outputFiles[0].text)(requireDesktop, androidMod);
const { reviewQueue, gradePlan } = androidMod.exports;

const DAY_MS = 86400000;
const BASE_NOW = Date.UTC(2026, 2, 15, 10, 0, 0);

// 仅使用 FSRS-6 参数（21 维自定义参数 + 19 维 FSRS-5 迁移参数）
const CUSTOM_FSRS6_WEIGHTS = [
  0.25, 1.4, 2.5, 8.5, 6.2, 0.85, 3.1, 0.005, 1.9, 0.12, 0.88, 1.5, 0.02, 0.35, 1.6, 0.55, 1.9, 0.48, 0.08, 0.14,
  0.32,
];
const FSRS5_MIGRATED_WEIGHTS = [
  0.4, 1.18, 3.04, 15.24, 7.14, 0.64, 1.0, 0.001, 1.54, 0.11, 1.01, 1.93, 0.11, 0.29, 2.27, 0.23, 2.98, 0.51, 0.66,
];

const NESTED_DECKS = [
  { id: 'review-deck:root', title: '根组', parentId: null, position: 0 },
  { id: 'review-deck:alpha', title: '甲组', parentId: 'review-deck:root', position: 1 },
  { id: 'review-deck:alpha-sub', title: '甲子组', parentId: 'review-deck:alpha', position: 2 },
  { id: 'review-deck:beta', title: '乙组', parentId: 'review-deck:root', position: 3 },
  { id: 'review-deck:gamma', title: '丙组', parentId: null, position: 4 },
];

function makeCard(id, extra = {}) {
  return {
    id,
    kind: 'cloze',
    parentId: null,
    title: id,
    content: '',
    answer: '',
    revision: 1,
    deckId: 'review-deck:alpha',
    enabled: true,
    reviewEligible: true,
    stage: 0,
    dueAt: BASE_NOW - 1000,
    buriedUntil: 0,
    state: {},
    tags: [],
    lapses: 0,
    createdAt: new Date(BASE_NOW - 30 * DAY_MS).toISOString(),
    ...extra,
  };
}

function makeReviewCard(id, opts) {
  const {
    deckId = 'review-deck:alpha',
    stability = 10,
    difficulty = 5,
    elapsedDays = 10,
    scheduledDays = 10,
    finalIntervalDays,
    algorithmIntervalDays,
    algorithmRoundedDays,
    algorithmDueAt,
    dueAt = BASE_NOW - DAY_MS,
    lastReviewAt = BASE_NOW - elapsedDays * DAY_MS,
    includeLastReview = true,
    createdAt = new Date(BASE_NOW - 40 * DAY_MS).toISOString(),
    reps = 4,
    lapses = 0,
  } = opts;
  const state = {
    cardId: id,
    state: 2,
    scheduleStatus: 'review',
    stability,
    stabilityFast: stability,
    difficulty,
    reps,
    lapses,
    scheduledDays,
    learningStep: 0,
    dayLearning: 0,
    dueAt: new Date(dueAt).toISOString(),
    ...(includeLastReview ? { lastReviewAt: new Date(lastReviewAt).toISOString() } : {}),
    ...(finalIntervalDays !== undefined ? { finalIntervalDays } : {}),
    ...(algorithmIntervalDays !== undefined ? { algorithmIntervalDays } : {}),
    ...(algorithmRoundedDays !== undefined ? { algorithmRoundedDays } : {}),
    ...(algorithmDueAt !== undefined ? { algorithmDueAt: new Date(algorithmDueAt).toISOString() } : {}),
  };
  return makeCard(id, {
    deckId,
    stage: 2,
    dueAt,
    createdAt,
    lapses,
    state,
  });
}

function makeLearningCard(id, opts = {}) {
  const {
    deckId = 'review-deck:alpha',
    stage = 1,
    dayLearning = 0,
    dueAt = BASE_NOW - 5000,
    reps = 1,
    learningStep = 0,
    scheduledDays = dayLearning ? 1 : 0,
    lastReviewAt = BASE_NOW - (dayLearning ? DAY_MS : 60000),
    createdAt = new Date(BASE_NOW - 20 * DAY_MS).toISOString(),
  } = opts;
  return makeCard(id, {
    deckId,
    stage,
    dueAt,
    createdAt,
    state: {
      cardId: id,
      state: stage,
      scheduleStatus: 'learning',
      stability: 2,
      difficulty: 5,
      reps,
      lapses: stage === 3 ? 1 : 0,
      scheduledDays,
      finalIntervalDays: dayLearning ? 1 : 0.01,
      learningStep,
      dayLearning,
      lastReviewAt: new Date(lastReviewAt).toISOString(),
      dueAt: new Date(dueAt).toISOString(),
    },
  });
}

async function runPcBuildQueue({
  decks = NESTED_DECKS,
  cards,
  logs = [],
  settings = {},
  deckSettings = {},
  now = BASE_NOW,
  folderId = null,
}) {
  const sql = new DatabaseSync(':memory:');
  try {
    sql.exec(`
      CREATE TABLE review_decks(id TEXT PRIMARY KEY, parent_id TEXT, title TEXT, deleted_at INTEGER);
      CREATE TABLE nodes(id TEXT PRIMARY KEY, kind TEXT, folder_id TEXT, created_at TEXT, deleted_at INTEGER);
      CREATE TABLE review_cards(
        node_id TEXT PRIMARY KEY,
        review_deck_id TEXT,
        folder_id TEXT,
        enabled INTEGER,
        eligible INTEGER,
        stage INTEGER,
        day_learning INTEGER,
        due_at INTEGER,
        buried_until INTEGER,
        scheduled_days REAL,
        difficulty REAL,
        last_review_at INTEGER,
        state TEXT,
        algorithm_version TEXT,
        reps INTEGER,
        learning_step INTEGER
      );
      CREATE TABLE review_log(node_id TEXT, reviewed_at INTEGER, undone_at INTEGER, before_stage INTEGER, before_state TEXT, details TEXT);
      CREATE TABLE reading_log(node_id TEXT, reviewed_at INTEGER, undone_at INTEGER, action TEXT, after_state TEXT);
      CREATE TABLE card_dependency_overrides(prerequisite_id TEXT, dependent_id TEXT, mode TEXT);
    `);
    const insDeck = sql.prepare('INSERT INTO review_decks VALUES(?,?,?,NULL)');
    for (const d of decks) insDeck.run(d.id, d.parentId ?? null, d.title);

    const insNode = sql.prepare('INSERT INTO nodes VALUES(?,?,?,?,NULL)');
    const insCard = sql.prepare('INSERT INTO review_cards VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)');
    for (const c of cards) {
      const created = c.createdAt === undefined ? null : String(c.createdAt);
      insNode.run(c.id, c.kind ?? 'cloze', c.folderId ?? null, created);
      const state = c.state ?? {};
      const lastReviewMs =
        state.lastReviewAt != null && Number.isFinite(Date.parse(String(state.lastReviewAt)))
          ? Date.parse(String(state.lastReviewAt))
          : typeof state.lastReviewAt === 'number'
            ? state.lastReviewAt
            : null;
      insCard.run(
        c.id,
        c.deckId,
        c.folderId ?? null,
        c.enabled === false ? 0 : 1,
        c.reviewEligible === false ? 0 : 1,
        c.stage,
        Number(state.dayLearning || 0),
        c.dueAt ?? 0,
        c.buriedUntil ?? 0,
        Number(state.scheduledDays ?? 0),
        Number(state.difficulty ?? 0),
        lastReviewMs,
        JSON.stringify(state),
        c.algorithmVersion ?? 'ts-fsrs/6.0.0:FSRS-6',
        Number(state.reps ?? 0),
        Number(state.learningStep ?? 0),
      );
    }

    const insLog = sql.prepare('INSERT INTO review_log VALUES(?,?,?,?,?,?)');
    for (const l of logs) {
      insLog.run(
        l.nodeId,
        l.reviewedAt,
        l.undoneAt ?? null,
        l.beforeStage ?? null,
        JSON.stringify({ dayLearning: l.beforeDayLearning ?? 0 }), JSON.stringify({shortTermRepeat:l.shortTermRepeat}),
      );
    }

    const normalized = normalizeSettings({ fsrsVersion: 'FSRS-6', ...settings });
    const profiles = new DeckProfiles(
      {
        ascendingTodoPriority: true,
        folders: () => [],
        reviewDecks: () => decks,
        directory: {
          listDeckOverrides: () =>
            Object.entries(deckSettings).map(([id, value]) => ({
              folderId: id,
              rawOverrides: JSON.stringify(value),
            })),
        },
      },
      normalized,
    );

    const schedulerCache = new Map();
    for (const id of [null, ...decks.map(d => d.id)]) {
      const profile = profiles.resolve(id);
      const key = JSON.stringify(profile);
      if (!schedulerCache.has(key)) {
        schedulerCache.set(key, await DeckSchedulerPool.createScheduler(profile));
      }
    }

    const repository = { query: q => sql.prepare(q) };
    return buildQueue({
      repository,
      settings: normalized,
      profiles,
      now: () => now,
      active: () => ({ mode: 'cards', folderId }),
      blockedJson: () => '[]',
      card: row => parseReviewCardState(String(row.algorithm_version), String(row.state)),
      deckScheduler: deckId => schedulerCache.get(JSON.stringify(profiles.resolve(deckId))),
    });
  } finally {
    sql.close();
  }
}

function runAndroidReviewQueue({
  decks = NESTED_DECKS,
  cards,
  logs = [],
  settings = {},
  deckSettings = {},
  now = BASE_NOW,
  scope = null,
}) {
  const db = {
    decks,
    folders: [],
    systemFolders: [],
    cards,
    relations: [],
    prerequisites: [],
    logs,
    readingLogs: [],
    settings: { fsrsVersion: 'FSRS-6', ...settings },
    deckSettings,
  };
  const due = cards.filter(c => {
    if (c.kind !== 'cloze' || c.enabled === false || c.reviewEligible === false) return false;
    if ((c.buriedUntil ?? 0) > now) return false;
    if (scope && !scope.has(c.deckId)) return false;
    return (c.dueAt ?? 0) <= now;
  });
  return reviewQueue(db, now, scope, due).map(c => c.id);
}

function buildRichCards() {
  return [
    // 日内学习卡（stage 1 / stage 3, dayLearning = 0）
    makeLearningCard('L-intra-1', { deckId: 'review-deck:alpha', stage: 1, dayLearning: 0, dueAt: BASE_NOW - 120000 }),
    makeLearningCard('L-intra-2', { deckId: 'review-deck:beta', stage: 3, dayLearning: 0, dueAt: BASE_NOW - 60000 }),
    // 跨日学习卡（stage 1 / stage 3, dayLearning = 1）
    makeLearningCard('L-inter-1', { deckId: 'review-deck:alpha-sub', stage: 1, dayLearning: 1, dueAt: BASE_NOW - 3 * DAY_MS }),
    makeLearningCard('L-inter-2', { deckId: 'review-deck:gamma', stage: 3, dayLearning: 1, dueAt: BASE_NOW - DAY_MS }),
    // 三层间隔复习卡（含实际到期日与算法到期日分离，用于拉开 relative / due / intervals）
    makeReviewCard('R-3layer-A', {
      deckId: 'review-deck:alpha',
      stability: 4.5,
      difficulty: 7.2,
      elapsedDays: 9,
      scheduledDays: 4.4,
      finalIntervalDays: 7,
      algorithmIntervalDays: 4.4,
      algorithmRoundedDays: 4,
      algorithmDueAt: BASE_NOW - 5 * DAY_MS,
      dueAt: BASE_NOW - 2 * DAY_MS,
      createdAt: new Date(BASE_NOW - 50 * DAY_MS).toISOString(),
    }),
    makeReviewCard('R-3layer-B', {
      deckId: 'review-deck:alpha-sub',
      stability: 22,
      difficulty: 3.1,
      elapsedDays: 25,
      scheduledDays: 20.2,
      finalIntervalDays: 24,
      algorithmIntervalDays: 20.2,
      algorithmRoundedDays: 20,
      algorithmDueAt: BASE_NOW - 5 * DAY_MS,
      dueAt: BASE_NOW - DAY_MS,
      createdAt: new Date(BASE_NOW - 15 * DAY_MS).toISOString(),
    }),
    // 同 dueAt、同 difficulty、同 intervalDays 测试 tie-break 与 deck 排序
    makeReviewCard('R-tie-1', {
      deckId: 'review-deck:beta',
      stability: 12,
      difficulty: 6.0,
      elapsedDays: 14,
      scheduledDays: 12,
      finalIntervalDays: 12,
      algorithmIntervalDays: 12,
      algorithmRoundedDays: 12,
      algorithmDueAt: BASE_NOW - 2 * DAY_MS,
      dueAt: BASE_NOW - 2 * DAY_MS,
      createdAt: new Date(BASE_NOW - 30 * DAY_MS).toISOString(),
    }),
    makeReviewCard('R-tie-2', {
      deckId: 'review-deck:alpha',
      stability: 12,
      difficulty: 6.0,
      elapsedDays: 14,
      scheduledDays: 12,
      finalIntervalDays: 12,
      algorithmIntervalDays: 12,
      algorithmRoundedDays: 12,
      algorithmDueAt: BASE_NOW - 2 * DAY_MS,
      dueAt: BASE_NOW - 2 * DAY_MS,
      createdAt: new Date(BASE_NOW - 30 * DAY_MS).toISOString(),
    }),
    // 传统旧状态复习卡（无 finalIntervalDays 和 algorithm*，走 relativeOverdue 回退口径）
    makeReviewCard('R-legacy-1', {
      deckId: 'review-deck:gamma',
      stability: 6,
      difficulty: 8.5,
      elapsedDays: 12,
      scheduledDays: 6,
      dueAt: BASE_NOW - 6 * DAY_MS,
      createdAt: new Date(BASE_NOW - 60 * DAY_MS).toISOString(),
    }),
    // 传统旧状态且无 lastReviewAt（覆盖 elapsed = (now - dueAt)/DAY_MS + days 回退）
    makeReviewCard('R-legacy-nolast', {
      deckId: 'review-deck:root',
      stability: 8,
      difficulty: 4.2,
      scheduledDays: 5,
      includeLastReview: false,
      dueAt: BASE_NOW - 3 * DAY_MS,
      createdAt: new Date(BASE_NOW - 25 * DAY_MS).toISOString(),
    }),
    // 传统旧状态且 scheduledDays = 0（relativeOverdue = +Infinity）
    makeReviewCard('R-legacy-zero', {
      deckId: 'review-deck:beta',
      stability: 3,
      difficulty: 9.1,
      scheduledDays: 0,
      includeLastReview: false,
      dueAt: BASE_NOW - DAY_MS,
      createdAt: new Date(BASE_NOW - 10 * DAY_MS).toISOString(),
    }),
    // 新卡（覆盖不同牌组和创建时间）
    makeCard('N-1', { deckId: 'review-deck:gamma', dueAt: BASE_NOW - 5000, createdAt: new Date(BASE_NOW - 45 * DAY_MS).toISOString() }),
    makeCard('N-2', { deckId: 'review-deck:alpha-sub', dueAt: BASE_NOW - 4000, createdAt: new Date(BASE_NOW - 12 * DAY_MS).toISOString() }),
    makeCard('N-3', { deckId: 'review-deck:beta', dueAt: BASE_NOW - 3000, createdAt: new Date(BASE_NOW - 25 * DAY_MS).toISOString() }),
    makeCard('N-4', { deckId: 'review-deck:alpha', dueAt: BASE_NOW - 2000, createdAt: new Date(BASE_NOW - 25 * DAY_MS).toISOString() }),
  ];
}

test('全部 14 种 reviewOrder 与桌面 buildQueue 逐卡完全一致（含三层间隔、旧状态回退及牌组 FSRS-6 权重）', async () => {
  const reviewOrders = [
    'forgetting',
    'relative',
    'intervals',
    'intervalsDesc',
    'ease',
    'easeDesc',
    'retrievability',
    'retrievabilityDesc',
    'due',
    'dueThenDeck',
    'deckThenDue',
    'added',
    'addedDesc',
    'random',
  ];
  const cards = buildRichCards();
  const deckSettings = {
    'review-deck:alpha': { fsrsVersion: 'FSRS-6', fsrsWeights: CUSTOM_FSRS6_WEIGHTS, maximumInterval: 180 },
    'review-deck:gamma': { fsrsVersion: 'FSRS-6', fsrsWeights: FSRS5_MIGRATED_WEIGHTS },
  };
  const seenOrders = new Set();
  for (const reviewOrder of reviewOrders) {
    const settings = {
      reviewOrder,
      dayStartHour: 4,
      directoryDispersion: true,
      interdayLearningMix: 'mixed',
      newReviewOrder: 'mixed',
    };
    const pcIds = await runPcBuildQueue({ cards, settings, deckSettings });
    const androidIds = runAndroidReviewQueue({ cards, settings, deckSettings });
    assert.deepEqual(androidIds, pcIds, `reviewOrder=${reviewOrder} 与桌面不一致`);
    seenOrders.add(JSON.stringify(androidIds));
  }
  assert.ok(seenOrders.size >= 8, `预期不同 reviewOrder 产生多样排序，实际仅 ${seenOrders.size} 种`);
});

test('全部 6 种 newCardGatherOrder × 2 种 newOrder 与桌面 buildQueue 逐卡完全一致', async () => {
  const gatherOrders = ['position', 'deck', 'deckThenRandom', 'lowest', 'highest', 'random'];
  const newOrders = ['position', 'random'];
  const cards = [
    makeCard('N-a1', { deckId: 'review-deck:alpha-sub', createdAt: new Date(BASE_NOW - 5 * DAY_MS).toISOString() }),
    makeCard('N-a2', { deckId: 'review-deck:alpha-sub', createdAt: new Date(BASE_NOW - 20 * DAY_MS).toISOString() }),
    makeCard('N-b1', { deckId: 'review-deck:beta', createdAt: new Date(BASE_NOW - 10 * DAY_MS).toISOString() }),
    makeCard('N-b2', { deckId: 'review-deck:beta', createdAt: new Date(BASE_NOW - 10 * DAY_MS).toISOString() }),
    makeCard('N-g1', { deckId: 'review-deck:gamma', createdAt: new Date(BASE_NOW - 30 * DAY_MS).toISOString() }),
    makeCard('N-r1', { deckId: 'review-deck:root', createdAt: undefined }),
  ];
  for (const newCardGatherOrder of gatherOrders) {
    for (const newOrder of newOrders) {
      const settings = { newCardGatherOrder, newOrder, directoryDispersion: true };
      const pcIds = await runPcBuildQueue({ cards, settings });
      const androidIds = runAndroidReviewQueue({ cards, settings });
      assert.deepEqual(androidIds, pcIds, `gather=${newCardGatherOrder}, newOrder=${newOrder} 与桌面不一致`);
    }
  }
});

test('全部 3 种 interdayLearningMix × 3 种 newReviewOrder 与桌面 buildQueue 逐卡完全一致', async () => {
  const mixes = ['mixed', 'before', 'after'];
  const orders = ['mixed', 'newFirst', 'reviewFirst'];
  const cards = buildRichCards();
  for (const interdayLearningMix of mixes) {
    for (const newReviewOrder of orders) {
      const settings = {
        interdayLearningMix,
        newReviewOrder,
        reviewOrder: 'due',
        newCardGatherOrder: 'deck',
      };
      const pcIds = await runPcBuildQueue({ cards, settings });
      const androidIds = runAndroidReviewQueue({ cards, settings });
      assert.deepEqual(
        androidIds,
        pcIds,
        `interdayLearningMix=${interdayLearningMix}, newReviewOrder=${newReviewOrder} 与桌面不一致`,
      );
    }
  }
});

test('directoryDispersion 开关在多层嵌套牌组中与桌面 buildQueue 逐卡完全一致', async () => {
  const cards = [
    makeReviewCard('D-a1', { deckId: 'review-deck:alpha', stability: 4, elapsedDays: 8 }),
    makeReviewCard('D-a2', { deckId: 'review-deck:alpha', stability: 4.1, elapsedDays: 8 }),
    makeReviewCard('D-a3', { deckId: 'review-deck:alpha-sub', stability: 4.2, elapsedDays: 8 }),
    makeReviewCard('D-a4', { deckId: 'review-deck:alpha-sub', stability: 4.3, elapsedDays: 8 }),
    makeReviewCard('D-b1', { deckId: 'review-deck:beta', stability: 6, elapsedDays: 8 }),
    makeReviewCard('D-g1', { deckId: 'review-deck:gamma', stability: 7, elapsedDays: 8 }),
    makeCard('DN-a1', { deckId: 'review-deck:alpha' }),
    makeCard('DN-a2', { deckId: 'review-deck:alpha' }),
    makeCard('DN-a3', { deckId: 'review-deck:alpha-sub' }),
    makeCard('DN-b1', { deckId: 'review-deck:beta' }),
    makeCard('DN-g1', { deckId: 'review-deck:gamma' }),
  ];
  const results = {};
  for (const directoryDispersion of [true, false]) {
    const settings = {
      directoryDispersion,
      reviewOrder: 'forgetting',
      newCardGatherOrder: 'position',
      newOrder: 'position',
      newReviewOrder: 'reviewFirst',
    };
    const pcIds = await runPcBuildQueue({ cards, settings });
    const androidIds = runAndroidReviewQueue({ cards, settings });
    assert.deepEqual(androidIds, pcIds, `directoryDispersion=${directoryDispersion} 与桌面不一致`);
    results[String(directoryDispersion)] = androidIds;
  }
  assert.notDeepEqual(results.true, results.false, '开启与关闭目录打散应当产生不同顺序');
});

test('stableHash 跨 UTC 午夜与本地午夜保持不变，按本库学习日切换且双端一致', async t => {
  const old=process.env.TZ;
  process.env.TZ='Asia/Shanghai';
  t.after(()=>{if(old===undefined)delete process.env.TZ;else process.env.TZ=old;});
  const cards = Array.from({ length: 12 }, (_, i) =>
    makeReviewCard(`H-R-${i}`, {
      deckId: NESTED_DECKS[i % NESTED_DECKS.length].id,
      stability: 10,
      elapsedDays: 10,
      dueAt: BASE_NOW - DAY_MS,
    }),
  ).concat(
    Array.from({ length: 8 }, (_, i) =>
      makeCard(`H-N-${i}`, { deckId: NESTED_DECKS[i % NESTED_DECKS.length].id, dueAt: BASE_NOW - DAY_MS }),
    ),
  );
  const t1 = Date.UTC(2026,2,15,6);
  const t3 = Date.UTC(2026,2,16,6);
  const t2 = t3-1;
  assert.notEqual(new Date(t1).getUTCDate(),new Date(t2).getUTCDate());
  const settings = { dayStartHour: 6, reviewOrder: 'random', newCardGatherOrder: 'random', newReviewOrder: 'reviewFirst' };

  const pc1 = await runPcBuildQueue({ cards, settings, now: t1 });
  const pc2 = await runPcBuildQueue({ cards, settings, now: t2 });
  const pc3 = await runPcBuildQueue({ cards, settings, now: t3 });
  const and1 = runAndroidReviewQueue({ cards, settings, now: t1 });
  const and2 = runAndroidReviewQueue({ cards, settings, now: t2 });
  const and3 = runAndroidReviewQueue({ cards, settings, now: t3 });

  assert.deepEqual(and1, pc1);
  assert.deepEqual(and2, pc2);
  assert.deepEqual(and3, pc3);
  assert.deepEqual(and1, and2, '同一学习日内随机排序必须稳定一致');
  assert.notDeepEqual(and1, and3, '跨学习日切点后随机排序应变化');
});

test('配额扣减、作用域隔离、无 500 卡截断及不修改调用方 due 数组', async () => {
  const cards = [
    makeLearningCard('Q-inter-1', { deckId: 'review-deck:alpha', stage: 1, dayLearning: 1, dueAt: BASE_NOW - 5000 }),
    makeReviewCard('Q-rev-1', { deckId: 'review-deck:alpha', dueAt: BASE_NOW - 4000, stability: 5, elapsedDays: 6 }),
    makeReviewCard('Q-rev-2', { deckId: 'review-deck:alpha-sub', dueAt: BASE_NOW - 3000, stability: 8, elapsedDays: 10 }),
    makeReviewCard('Q-rev-3', { deckId: 'review-deck:beta', dueAt: BASE_NOW - 2000, stability: 12, elapsedDays: 12 }),
    makeCard('Q-new-1', { deckId: 'review-deck:alpha', dueAt: BASE_NOW - 5000 }),
    makeCard('Q-new-2', { deckId: 'review-deck:alpha-sub', dueAt: BASE_NOW - 4000 }),
    makeCard('Q-new-3', { deckId: 'review-deck:beta', dueAt: BASE_NOW - 3000 }),
    makeCard('Q-new-4', { deckId: 'review-deck:alpha', dueAt: BASE_NOW - 2000 }),
  ];
  const logs = [
    { nodeId: 'Q-rev-1', reviewedAt: BASE_NOW - 60000, beforeStage: 2 },
    { nodeId: 'Q-new-1', reviewedAt: BASE_NOW - 30000, beforeStage: 0 },
  ];
  for (const newCardsIgnoreReviewLimit of [false, true]) {
    const settings = {
      dayStartHour: 4,
      newPerDay: 4,
      reviewPerDay: 3,
      newCardsIgnoreReviewLimit,
      reviewOrder: 'due',
      newCardGatherOrder: 'deck',
    };
    const deckSettings = { 'review-deck:alpha': { newPerDay: 3, reviewPerDay: 3 } };
    const pcGlobal = await runPcBuildQueue({ cards, logs, settings, deckSettings, folderId: null });
    const andGlobal = runAndroidReviewQueue({ cards, logs, settings, deckSettings, scope: null });
    assert.deepEqual(andGlobal, pcGlobal, `全局配额 ignore=${newCardsIgnoreReviewLimit} 与桌面不一致`);

    const alphaScope = new Set(['review-deck:alpha', 'review-deck:alpha-sub']);
    const pcScoped = await runPcBuildQueue({ cards, logs, settings, deckSettings, folderId: 'review-deck:alpha' });
    const andScoped = runAndroidReviewQueue({ cards, logs, settings, deckSettings, scope: alphaScope });
    assert.deepEqual(andScoped, pcScoped, `子牌组配额 ignore=${newCardsIgnoreReviewLimit} 与桌面不一致`);
  }

  // 验证不修改调用方传入的 due 数组，且不设 500 卡上限（保证 countsForScope 计数完整）
  const many = Array.from({ length: 520 }, (_, i) =>
    makeCard(`M-${String(520 - i).padStart(3, '0')}`, { deckId: 'review-deck:alpha', dueAt: BASE_NOW - i * 1000 }),
  );
  const originalOrder = many.map(c => c.id);
  const db = {
    decks: NESTED_DECKS,
    folders: [],
    systemFolders: [],
    cards: many,
    relations: [],
    prerequisites: [],
    logs: [],
    readingLogs: [],
    settings: { fsrsVersion: 'FSRS-6', reviewOrder: 'forgetting', newCardGatherOrder: 'position' },
    deckSettings: {},
  };
  const out = reviewQueue(db, BASE_NOW, null, many);
  assert.equal(out.length, 520, '不应截断 500 张以上候选卡');
  assert.deepEqual(many.map(c => c.id), originalOrder, 'reviewQueue 不应原地修改调用方 due 数组');
});

test('learnAhead 分区排在 dueNow 之后，按 (reps===0), dueAt, learningStep, id 排序', () => {
  const cards = [
    makeReviewCard('R-now', { deckId: 'review-deck:alpha', dueAt: BASE_NOW - 1000, stability: 5, elapsedDays: 6 }),
    makeCard('N-now', { deckId: 'review-deck:alpha', dueAt: BASE_NOW - 500 }),
    makeLearningCard('LA-reps0-early', { dueAt: BASE_NOW + 30_000, reps: 0, learningStep: 0 }),
    makeLearningCard('LA-reps2-late', { dueAt: BASE_NOW + 90_000, reps: 2, learningStep: 0 }),
    makeLearningCard('LA-reps1-step1', { dueAt: BASE_NOW + 60_000, reps: 1, learningStep: 1 }),
    makeLearningCard('LA-reps1-step0-b', { dueAt: BASE_NOW + 60_000, reps: 1, learningStep: 0 }),
    makeLearningCard('LA-reps1-step0-a', { dueAt: BASE_NOW + 60_000, reps: 1, learningStep: 0 }),
  ];
  const db = {
    decks: NESTED_DECKS,
    folders: [],
    systemFolders: [],
    cards,
    relations: [],
    prerequisites: [],
    logs: [],
    readingLogs: [],
    settings: { fsrsVersion: 'FSRS-6', newReviewOrder: 'reviewFirst' },
    deckSettings: {},
  };
  const ids = reviewQueue(db, BASE_NOW, null, cards).map(c => c.id);
  assert.deepEqual(ids, [
    'R-now',
    'N-now',
    'LA-reps1-step0-a',
    'LA-reps1-step0-b',
    'LA-reps1-step1',
    'LA-reps2-late',
    'LA-reps0-early',
  ]);
});

test('缺失 createdAt 回退 0 且损坏的 stage=2 卡片不导致 reviewQueue 崩溃（仍由 gradePlan 报错）', async () => {
  const importedCards = [
    makeReviewCard('I-missing', { deckId: 'review-deck:alpha', createdAt: undefined, dueAt: BASE_NOW - DAY_MS }),
    makeReviewCard('I-empty', { deckId: 'review-deck:alpha', createdAt: '', dueAt: BASE_NOW - DAY_MS }),
    makeReviewCard('I-valid', {
      deckId: 'review-deck:alpha',
      createdAt: new Date(BASE_NOW - 10 * DAY_MS).toISOString(),
      dueAt: BASE_NOW - DAY_MS,
    }),
    makeCard('IN-missing', { deckId: 'review-deck:beta', createdAt: undefined }),
    makeCard('IN-valid', { deckId: 'review-deck:beta', createdAt: new Date(BASE_NOW - 5 * DAY_MS).toISOString() }),
  ];
  for (const [reviewOrder, newCardGatherOrder] of [
    ['added', 'lowest'],
    ['addedDesc', 'highest'],
  ]) {
    const settings = { reviewOrder, newCardGatherOrder, newReviewOrder: 'reviewFirst' };
    const pcIds = await runPcBuildQueue({ cards: importedCards, settings });
    const androidIds = runAndroidReviewQueue({ cards: importedCards, settings });
    assert.deepEqual(androidIds, pcIds, `缺失 createdAt 在 ${reviewOrder}/${newCardGatherOrder} 下与桌面不一致`);
  }

  // 回归：缺少 state.dueAt / lastReviewAt / stability 的 stage=2 卡片不能让 reviewQueue 崩溃，应由 gradePlan 拦截
  const brokenDueMissing = makeCard('Broken-A', { stage: 2, dueAt: BASE_NOW - 1000, state: { stability: 9 } });
  const brokenEmptyState = makeCard('Broken-B', { stage: 2, dueAt: BASE_NOW - 1000, state: {} });
  const db = {
    decks: NESTED_DECKS,
    folders: [],
    systemFolders: [],
    cards: [brokenDueMissing, brokenEmptyState],
    relations: [],
    prerequisites: [],
    logs: [],
    readingLogs: [],
    settings: { fsrsVersion: 'FSRS-6', reviewOrder: 'forgetting' },
    deckSettings: {},
  };
  const queued = reviewQueue(db, BASE_NOW, null, [brokenDueMissing, brokenEmptyState]);
  assert.equal(queued.length, 2);
  const scheduler = await DeckSchedulerPool.createScheduler(normalizeSettings({ fsrsVersion: 'FSRS-6' }));
  assert.throws(() => gradePlan(db, brokenDueMissing, scheduler, BASE_NOW), /缺少原复习排程/);
});
