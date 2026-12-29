const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const vm = require('node:vm');

const source = readFileSync(join(__dirname, '../app/src/main/assets/mobile/app.js'), 'utf8');
function openPage() {
  const root = { querySelectorAll: () => [], querySelector: () => null };
  const document = { getElementById: id => id === 'overlay-root' ? root : null, body: { dataset: {} } };
  const pending = () => new Promise(() => {});
  const window = { KasaneriOfflineApi: { decks: pending, todoTree: pending, systemTree: pending } };
  const ctx = vm.createContext({ window, document, requestAnimationFrame() {}, console });
  vm.runInContext(source, ctx);
  const app = ctx.KasaneriMobileApp;
  return { root, ctx: Object.assign(ctx, app), state: app.state, settings: app.zoneNode.settings };
}

test('旧牌组改上限后保留显式版本、权重和其他未展示的设置', () => {
  const { ctx, settings } = openPage();
  const inherited = {
    desiredRetention: 0.9, maximumInterval: 36500, learningSteps: ['1m'], relearningSteps: ['10m'],
    enableShortTerm: true, fsrsVersion: 'FSRS-6', newPerDay: 5, reviewPerDay: null,
  };
  const overrides = { fsrsVersion: 'FSRS-6', fsrsWeights: Array(17).fill(0.3), newPerDay: 9 };
  ctx.applyDeckConfig({ inherited, effective: { ...inherited, ...overrides }, overrides });
  assert.equal(ctx.collectDeckOverrides().dirty, false);
  assert.ok(ctx.activeDeckFields().some(field => field.key === 'newPerDay'));
  settings.fields.newPerDay = '0';
  settings.fields.reviewPerDay = '11';
  const result = ctx.collectDeckOverrides();
  assert.deepEqual(JSON.parse(JSON.stringify(result.overrides)), { ...overrides, newPerDay: 0, reviewPerDay: 11 });
});

test('卡片留存时只保留取消与删除，普通卡片和牌组菜单仍可操作', () => {
  const { root, state, ctx } = openPage();
  state.zoneNodeMenu = { zone: 'review', title: '复习牌组' };
  ctx.renderOverlays();
  assert.match(root.innerHTML, /data-zone-node="settings"/);
  state.zoneNodeMenu = null;
  state.cardNodeMenu = { zone: 'review', kind: 'cloze', card: { state: { hold: true } } };
  ctx.renderOverlays();
  const actions = () => Array.from(root.innerHTML.matchAll(/data-card-node="([^"]+)"/g), match => match[1]);
  assert.deepEqual(actions(), ['hold', 'remove']);
  assert.match(root.innerHTML, /取消留存判断/);
  state.cardNodeMenu.card.state.hold = false;
  ctx.renderOverlays();
  assert.ok(actions().includes('edit') && actions().includes('pause'));
});

test('待办选中卡片后先选类型与关系，编辑页只显示归属与类型', () => {
  const { ctx, root, state } = openPage();
  state.todoData.folders = [{ id: 'f', title: '学科' }];
  state.todoData.cards = [{ id: 'a', title: '物理', folderId: 'f' }];
  state.deckData.decks = [{ id: 'd', title: '力学' }];
  ctx.handleQuickCreateCard('todo', { id: 'a' });
  assert.match(root.innerHTML, /学科 \/ 物理/);
  assert.doesNotMatch(root.innerHTML, /新建卡片|create-title/);
  assert.equal(root.innerHTML.match(/data-plan-mode=/g).length, 3);
  assert.equal(root.innerHTML.match(/data-plan-kind=/g).length, 3);
  for (const kind of ['topic','material','cloze']) assert.ok(root.innerHTML.includes('data-tone="' + kind + '"'));
  const plan = state.createPlan;
  state.createPlan = null;
  ctx.openCreateSheet({ ...plan, kind: 'cloze', mode: 'parent' });
  assert.match(root.innerHTML, /归属 学科/);
  assert.match(root.innerHTML, /牌组 力学/);
  assert.match(root.innerHTML, /检测卡/);
  assert.doesNotMatch(root.innerHTML, /data-plan-|data-pick|父级|子级|同级/);
});

test('选文件夹隐藏关系，体系与复习固定类型，关系树入口只显示图标', () => {
  const { ctx, root, state } = openPage();
  for (const zone of ['todo', 'system', 'review']) {
    ctx.handleQuickCreateCard(zone, { id: 'f', folder: true });
    assert.doesNotMatch(root.innerHTML, /data-plan-mode/);
    if (zone !== 'todo') {
      assert.doesNotMatch(root.innerHTML, /data-plan-kind/);
      assert.equal(state.createPlan.kind, zone === 'system' ? 'material' : 'cloze');
    }
  }
  for (const html of [ctx.renderTodoScreen(), ctx.renderSystemScreen(), ctx.renderDecksScreen()]) {
    assert.match(html, /id="btn-\w+-add"[\s\S]*id="btn-relation-tree"[^>]*><svg[\s\S]*id="btn-zone-switch"/);
  }
});

test('编辑路径按区域回溯，遇到环停止，超过三十个汉字时保留原文', () => {
  const { ctx, state } = openPage();
  const title = '很长的名字'.repeat(9);
  state.todoData.folders = [{id:'a',title:'一级',parentId:'b'},{id:'b',title,parentId:'a'}];
  assert.deepEqual(Array.from(ctx.editorPath('todo','b')),['一级',title]);
  const html = ctx.editorLocation({zone:'todo',containerId:'b',kind:'topic'},true);
  assert.ok(html.includes(title));
  assert.ok(html.includes(title.slice(0,29)+'…'));
});

test('待办建卡选检测卡不显示牌组选择，同弹窗重绘不重复触发入场动画', () => {
  const { ctx, root, state } = openPage();
  state.todoData.folders = [{ id: 'f', title: '学科' }];
  state.deckData.decks = [{ id: 'review-deck:default', title: '默认牌组' }, { id: 'd', title: '力学' }];
  ctx.handleQuickCreateCard('todo', { id: 'f', folder: true });
  assert.match(root.innerHTML, /class="sheet create-plan is-entering"/);
  assert.doesNotMatch(root.innerHTML, /data-pick="deck"|<span>牌组<\/span>/);
  state.createPlan.kind = 'cloze';
  root.querySelector = sel => sel === '.create-plan[data-plan-sheet="createPlan"]' ? {} : null;
  ctx.renderOverlays();
  assert.doesNotMatch(root.innerHTML, /data-pick="deck"|<span>牌组<\/span>/);
  assert.doesNotMatch(root.innerHTML, /class="sheet create-plan is-entering"/);
  state.createPlan = null;
  root.querySelector = () => null;
  ctx.handleQuickCreateCard('review', { id: 'd', folder: true });
  assert.match(root.innerHTML, /data-pick="deck"/);
  assert.match(root.innerHTML, /<span>牌组<\/span>/);
});
