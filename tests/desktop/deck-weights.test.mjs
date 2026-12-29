import assert from 'node:assert/strict';
import test from 'node:test';
import vm from 'node:vm';
import { readFileSync } from 'node:fs';

const script = new vm.Script(readFileSync(new URL('../../app/src/main/assets/mobile/offline-engine.js', import.meta.url), 'utf8'));

const weights = length => Array.from({ length }, (_, index) => (index + 1) / 100);
const decks = [
  { id: 'p', parentId: null, title: '父' },
  { id: 'c', parentId: 'p', title: '子' },
  { id: 'g', parentId: 'c', title: '孙' },
  { id: 'other', parentId: null, title: '另一组' },
];
const cards = [{
  id: 'text', kind: 'topic', content: '正文', answer: '', deckId: 'c', readingPointsProtected: true,
  readingPoints: [{ id: 'mark', name: '原点', section: 'question', ranges: [{ start: 0, end: 1 }] }],
}];

function fixture(deckSettings = {}, initialCards = cards) {
  let raw = JSON.stringify({ decks, cards: initialCards, settings: { fsrsVersion: 'FSRS-6' }, deckSettings });
  let writes = 0;
  function open() {
    const window = {
      KasaneriNative: {
        loadSnapshot: () => raw,
        saveSnapshot(value) { writes++; raw = value; },
      },
      fetch() { throw Error('禁止联网'); },
    };
    script.runInNewContext({ window, document: { body: { dataset: {} } }, Response, URLSearchParams,
      URL, TextEncoder, TextDecoder, setTimeout, clearTimeout, crypto: globalThis.crypto, structuredClone });
    return window.KasaneriOfflineApi;
  }
  return { open, read: () => JSON.parse(raw), writes: () => writes };
}

test('安卓新写显式权重按桌面模型验长，拒绝不写快照，保留阅读点保护', async () => {
  const f = fixture();
  const api = f.open();
  for (const [fsrsVersion, length] of [['FSRS-6', 17], ['FSRS-6', 19], ['FSRS-6', 21], ['FSRS-6', 0]]) {
    const fsrsWeights = weights(length);
    await api.saveDeckConfig({ id: 'c', overrides: { fsrsVersion, fsrsWeights } });
    assert.deepEqual(f.read().deckSettings.c, { fsrsVersion, fsrsWeights });
  }
  const before = f.read();
  const writes = f.writes();
  for (const overrides of [
    { fsrsVersion: 'FSRS-6', fsrsWeights: [1] },
    { fsrsVersion: 'unsupported', fsrsWeights: weights(21) },
    { fsrsVersion: 'unsupported', fsrsWeights: [] },
    { fsrsWeights: weights(34) },
    { fsrsWeights: [...weights(16), NaN] },
    { fsrsWeights: new Array(17) },
  ]) await assert.rejects(api.saveDeckConfig({ id: 'c', overrides }), /FSRS/);
  await assert.rejects(api.saveSettings({ fsrsVersion: 'unsupported', fsrsWeights: [] }), /FSRS/);
  assert.equal(f.writes(), writes);
  assert.deepEqual(f.read(), before);
  assert.equal((await api.deckConfig({ id: 'c' })).effective.fsrsVersion, 'FSRS-6');
  // 引擎读取快照时为缺省 tags 的卡片补空数组，比较时按同一归一化口径
  assert.deepEqual(f.read().cards, cards.map(card => ({ ...card, tags: card.tags || [] })));
  await assert.rejects(f.open().saveCard('text', { content: '修改正文' }), /阅读点/);
});

test('安卓父组切换及恢复继承均核验孙组权重，显式指定版本的子树独立', async () => {
  const f = fixture({ p: { fsrsVersion: 'FSRS-7' }, g: { fsrsWeights: weights(17) } });
  const api = f.open();
  await assert.rejects(api.saveDeckConfig({ id: 'p', overrides: { fsrsVersion: 'unsupported' } }), /FSRS/);
  assert.equal(f.writes(), 0);
  await api.saveDeckConfig({ id: 'c', overrides: { fsrsVersion: 'FSRS-6' } });
  const before = f.read();
  await assert.rejects(api.saveDeckConfig({ id: 'c', overrides: null }), /FSRS/);
  assert.deepEqual(f.read(), before);
  assert.equal((await f.open().deckConfig({ id: 'g' })).effective.fsrsVersion, 'FSRS-6');
  await api.saveDeckConfig({ id: 'p', overrides: { fsrsVersion: 'FSRS-6' } });
  await api.saveDeckConfig({ id: 'c', overrides: null });
  assert.equal((await f.open().deckConfig({ id: 'g' })).effective.fsrsVersion, 'FSRS-6');
});

test('旧版异常权重只读保留，不妨碍其他树保存，用户显式恢复继承才能清除', async () => {
  const legacy = { fsrsVersion: 'FSRS-6', fsrsWeights: [1] };
  const f = fixture({ other: legacy });
  const api = f.open();
  assert.equal((await api.deckConfig({ id: 'other' })).effective.fsrsWeights.length, 1);
  assert.equal(f.writes(), 0);
  await api.saveDeckConfig({ id: 'p', overrides: { fsrsVersion: 'FSRS-6' } });
  assert.deepEqual(f.read().deckSettings.other, legacy);
  await api.saveDeckConfig({ id: 'other', overrides: null });
  assert.equal(f.read().deckSettings.other, undefined);
});

test('本地阅读点随正文迁移，答案独立，整段消失时拒绝写入', async () => {
  const f = fixture({}, [{ ...cards[0], revision: 1, tags: [], readingPointsProtected: false }]);
  await f.open().saveCard('text', { content: '新增正文', answer: '答案' });
  assert.deepEqual(f.read().cards[0].readingPoints, [{ ...cards[0].readingPoints[0], ranges: [{ start: 2, end: 3 }] }]);
  const saved = f.read();
  await assert.rejects(f.open().saveCard('text', { content: '新增' }), /阅读点/);
  assert.deepEqual(f.read(), saved);
});
