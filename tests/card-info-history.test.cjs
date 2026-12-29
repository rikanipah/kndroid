const test = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const vm = require('node:vm');

const source = readFileSync(join(__dirname, '../app/src/main/assets/mobile/offline-engine.js'), 'utf8');

function boot(initialSnapshot, extraBridge = {}) {
  let snapshot = JSON.stringify({
    decks: [{ id: 'review-deck:default', parentId: null, title: '默认牌组', position: -999999 }],
    folders: [{ id: 'folder:unfiled', parentId: null, title: '默认', position: -999999 }],
    systemFolders: [{ id: 'system-folder:default', parentId: null, title: '默认体系', position: -999999 }],
    cards: [],
    relations: [],
    prerequisites: [],
    logs: [],
    readingLogs: [],
    operationLogs: [],
    settings: { fsrsVersion: 'FSRS-6', enableShortTerm: false },
    deckSettings: {},
    ...initialSnapshot,
  });
  const bridge = {
    loadSnapshot: () => snapshot,
    saveSnapshot(raw) { snapshot = raw; },
    syncStatus: () => JSON.stringify({ sync: { enabled: false, independent: true } }),
    listLibraries: () => JSON.stringify({ activeId: 'lib:test', libraries: [{ id: 'lib:test', name: '测试库' }] }),
    ...extraBridge,
  };
  const win = { fetch: () => { throw Error('offline'); }, KasaneriNative: bridge, location: { href: 'https://appassets.androidplatform.net/assets/mobile/index.html' } };
  vm.runInNewContext(source, {
    window: win,
    self: win,
    document: { body: { dataset: {} } },
    console,
    Date,
    Math,
    Response,
    URL,
    URLSearchParams,
    TextEncoder,
    TextDecoder,
    setTimeout,
    clearTimeout,
    crypto: globalThis.crypto,
  });
  return { api: win.KasaneriOfflineApi, read: () => JSON.parse(snapshot) };
}

test('卡片信息四类记录分栏：总记录/复习记录/待办记录/操作记录、已撤销标记与复合操作串联', async () => {
  const now = Date.now();
  const { api } = boot({
    cards: [
      {
        id: 'c1',
        kind: 'cloze',
        folderId: 'folder:unfiled',
        parentId: 'folder:unfiled',
        deckId: 'review-deck:default',
        title: '检测卡1',
        content: '正面',
        answer: '背面',
        revision: 1,
        enabled: false,
        stage: 2,
        dueAt: now,
        buriedUntil: 0,
        state: { state: 2, stability: 4.5, difficulty: 5.1, reps: 2, lapses: 0, dueAt: new Date(now).toISOString(), lastReviewAt: new Date(now - 86400000).toISOString() },
        tags: [],
        lapses: 0,
        priority: 5,
        readingEnabled: true,
        readingDueAt: now,
      },
      {
        id: 'c2',
        kind: 'topic',
        folderId: 'folder:unfiled',
        parentId: 'folder:unfiled',
        deckId: 'review-deck:default',
        title: '另一张卡',
        content: '',
        answer: '',
        revision: 1,
        enabled: false,
        stage: 0,
        dueAt: now,
        buriedUntil: 0,
        state: {},
        tags: [],
        lapses: 0,
      },
    ],
    logs: [
      { eventId: 'rev-1', nodeId: 'c1', reviewedAt: now - 30000, rating: 3, ivl: 5 },
      { eventId: 'rev-2', nodeId: 'c1', reviewedAt: now - 20000, rating: 1, ivl: 1, undoneAt: now - 19000 },
      { eventId: 'rev-other', nodeId: 'c2', reviewedAt: now - 15000, rating: 4, ivl: 10 },
    ],
    readingLogs: [
      { eventId: 'rd-1', nodeId: 'c1', reviewedAt: now - 25000, action: 'read' },
      { eventId: 'rd-2', nodeId: 'c1', reviewedAt: now - 24000, action: 'soon' }, // 置于末尾不入历史
      { eventId: 'rd-3', nodeId: 'c1', reviewedAt: now - 23000, action: 'later', undoneAt: now - 22000 },
    ],
  });

  // 复合操作：从带记忆的待办暂停检测卡选「重置卡片复习数据并加入复习」
  await api.setCardPaused('c1', { enabled: true, memoryMode: 'new' });
  await api.setCardPriority('c1', { priority: 2 });
  await api.setCardBuried('c1', { buried: true });
  await api.setCardBuried('c1', { buried: false });

  const all = await api.cardHistory('c1', 'all');
  assert.equal(all.counts.review, 3); // rev-1, rev-2(undone), 加入复习
  assert.equal(all.counts.todo, 2); // read, later(undone); soon excluded
  assert.equal(all.counts.operation, 4); // 重置卡片复习数据, 修改优先度, 搁置, 取消搁置
  assert.equal(all.counts.all, 9);

  // 已撤销标记保留
  assert.equal(all.rows.find((r) => r.id === 'rev-2')?.undone, true);
  assert.equal(all.rows.find((r) => r.id === 'rd-3')?.undone, true);
  // 置于末尾绝不写入
  assert.equal(all.rows.some((r) => r.id === 'rd-2'), false);
  // 复合操作共享 groupId
  const resetRow = all.rows.find((r) => r.label === '重置卡片复习数据');
  const enrollRow = all.rows.find((r) => r.label === '加入复习');
  assert.ok(resetRow && enrollRow && resetRow.groupId && resetRow.groupId === enrollRow.groupId);

  // 分栏过滤精确
  const revOnly = await api.cardHistory('c1', 'review');
  assert.equal(revOnly.rows.every((r) => r.category === 'review'), true);
  assert.equal(revOnly.rows.length, 3);
  const todoOnly = await api.cardHistory('c1', 'todo');
  assert.equal(todoOnly.rows.every((r) => r.category === 'todo'), true);
  assert.equal(todoOnly.rows.length, 2);
  const opOnly = await api.cardHistory('c1', 'operation');
  assert.equal(opOnly.rows.every((r) => r.category === 'operation'), true);
  assert.equal(opOnly.rows.length, 4);

  // 归零清空此前全部三类记录，仅留 1 条归零记录；重复归零仍只留 1 条，不影响其他卡片
  await api.clearCardAlgorithm('c1');
  const afterClear1 = await api.cardHistory('c1', 'all');
  assert.equal(afterClear1.counts.all, 1);
  assert.equal(afterClear1.counts.review, 0);
  assert.equal(afterClear1.counts.todo, 0);
  assert.equal(afterClear1.counts.operation, 1);
  assert.equal(afterClear1.rows[0].label, '归零卡片所有算法历史');

  await api.clearCardAlgorithm('c1');
  const afterClear2 = await api.cardHistory('c1', 'all');
  assert.equal(afterClear2.counts.all, 1);
  assert.equal(afterClear2.rows[0].label, '归零卡片所有算法历史');

  // 其他卡片记录不受影响
  const c2Hist = await api.cardHistory('c2', 'all');
  assert.equal(c2Hist.counts.review, 1);
});

test('卡片信息四类记录分栏：兼容原生桥接返回（大库 Scale 模式零整库快照依赖）', async () => {
  const now = Date.now();
  const { api } = boot(
    {},
    {
      scaleInfo: () => JSON.stringify({ relational: true, streaming: true, cardCount: 2000, rev: 'r1' }),
      cardHistory: (id) =>
        JSON.stringify({
          reviews: [{ id: 'nr1', at: now - 5000, rating: 4, intervalDays: 12, stability: 12.4, difficulty: 4.1, undone: false }],
          readings: [{ id: 'nt1', at: now - 4000, action: 'dismiss', undone: false }],
          operations: [
            { id: 'no1', kind: 'schedule', at: now - 3000, action: 'state', details: JSON.stringify({ operation: 'reset-todo' }), undone: false },
            { id: 'no2', kind: 'clear', at: now - 1000, action: '', details: '{}', undone: false },
          ],
        }),
    },
  );
  const res = await api.cardHistory('card-scale', 'all');
  assert.equal(res.counts.review, 1);
  assert.equal(res.counts.todo, 1);
  assert.equal(res.counts.operation, 2);
  assert.equal(res.rows[0].label, '归零卡片所有算法历史');
  assert.equal(res.rows.some((r) => r.label === '重置卡片待办数据'), true);
  assert.equal(res.rows.some((r) => r.label === '完成'), true);
  assert.equal(res.rows.some((r) => r.label === '简单' && r.stability === 12.4), true);
});
