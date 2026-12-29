import assert from 'node:assert/strict';
import test from 'node:test';
import vm from 'node:vm';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { join, resolve } from 'node:path';

if (!process.env.KASANERI_DESKTOP) throw Error('请设置 KASANERI_DESKTOP 指向桌面源码目录。');
const root = resolve(process.env.KASANERI_DESKTOP);
const requireDesktop = createRequire(join(root, 'package.json'));
const { buildSync } = requireDesktop('esbuild');

const script = new vm.Script(readFileSync(new URL('../../app/src/main/assets/mobile/offline-engine.js', import.meta.url), 'utf8'));

const desktop = {};
const shared = buildSync({
  stdin: {
    contents: "export { evaluateTodo, todoOrigin } from './src/core/todo-cycle'; export { actualTodoDue } from './src/reading/actual-due'; export { normalizeSettings, SYNC_SETTING_KEYS, DEFAULT_SETTINGS } from './src/core/settings';",
    resolveDir: root,
  }, bundle: true, write: false, format: 'cjs', platform: 'node',
});
new Function('module', shared.outputFiles[0].text)(desktop);
const { evaluateTodo, todoOrigin, actualTodoDue, normalizeSettings } = desktop.exports;
const date = (day, hour, minute = 0) => Date.UTC(2026, 2, day, hour, minute);
const card = (id, priority, extra = {}) => ({
  id, priority, kind: 'material', revision: 1, tags: [], title: id, content: '', answer: '', ...extra,
});
function engine(cards, settings = {}, readingLogs = []) {
  let data = JSON.stringify({ cards, settings, readingLogs });
  const state = { now: date(7, 5, 59), read: () => JSON.parse(data), fail: false, ops: [] };
  class Clock extends Date { static now() { return state.now; } }
  state.open = () => {
    const bridge = {
      loadSnapshot: () => data,
      commitReading(next, json) {
        if (state.rejectCommit) return false;
        const op = JSON.parse(json);
        this.saveSnapshot(next);
        state.ops.push(op);
        return true;
      },
      undoReading(next, id) {
        if (state.rejectUndo || !state.ops.some(op => op.id === id)) return false;
        this.saveSnapshot(next);
        state.ops = state.ops.filter(op => op.id !== id);
        return true;
      },
      saveSnapshot: next => {
        if (state.fail) throw Error('写入失败');
        data = next;
      },
    };
    const window = { KasaneriNative: bridge, fetch: () => { throw Error('禁止联网'); } };
    script.runInNewContext({ window, document: { body: { dataset: {} } }, Date: Clock, Response,
      URLSearchParams, URL, TextEncoder, TextDecoder, setTimeout, clearTimeout, crypto: globalThis.crypto });
    return window.KasaneriOfflineApi;
  };
  return state;
}
function grade(api, snapshot, action) {
  return api.todoAction({ sessionId: snapshot.sessionId, token: snapshot.item.token, revision: snapshot.item.revision, action });
}

test('安卓回溯全局学习字段、默认值与桌面同步范围一致', () => {
  const { SYNC_SETTING_KEYS, DEFAULT_SETTINGS } = desktop.exports;
  const source = readFileSync(new URL('../../app/src/main/java/com/incremental/reading/StudyProfiles.kt', import.meta.url), 'utf8');
  const native = JSON.parse(source.match(/val defaults = JSONObject\("""([\s\S]*?)"""/)[1]);
  const local = source.match(/val local = setOf\(([\s\S]*?)\)/)[1];
  assert.deepEqual(native, Object.fromEntries(SYNC_SETTING_KEYS.map(key => [key, DEFAULT_SETTINGS[key]])));
  assert.deepEqual(JSON.parse('[' + local + ']').sort(),
    Object.keys(DEFAULT_SETTINGS).filter(key => !SYNC_SETTING_KEYS.includes(key)).sort());
});

test('优先度 0 到 10 连续读完与稍后，预览、实际到期、算法周期与重开逐次对照桌面', async () => {
  const settings = normalizeSettings({ dayStartHour: 6, readingFuzz: true, readingInitialDays: 3, readingLaterDays: 2 });
  for (let p = 0; p <= 10; p++) {
    const state = engine([card('a', p, { readingReps: 17, readingIntervalMs: 86400000 * 18 })], settings);
    let prev = null;
    for (const action of ['read', 'read', 'read', 'later', 'later', 'later', 'read']) {
      const api = state.open();
      const { snapshot } = await api.startTodo(null);
      const expected = evaluateTodo(todoOrigin(settings), prev, action, p, state.now, 6);
      const due = actualTodoDue({ settings, repository: { reading: { readingLoads: () => [] } } }, 'a', expected.result);
      assert.equal(snapshot.item.priority, p);
      assert.equal(snapshot.item.pushPreview[action], due);
      await grade(api, snapshot, action);
      const { cards: [saved], readingLogs } = state.read();
      assert.equal(saved.readingDueAt, due);
      assert.equal(saved.readingReps, expected.result.count);
      assert.equal(saved.readingIntervalMs, Math.round(expected.result.days[p] * 86400000));
      assert.deepEqual(readingLogs.at(-1).todo, expected);
      prev = expected;
      state.now = due - 1;
      assert.equal((await api.todoTree()).totals.due, 0);
      state.now = due;
      assert.equal((await api.todoTree()).totals.due, 1);
    }
  }
});

test('出卡按优先度与卡型，失效令牌和写入失败不推进，撤销只恢复本次待办', async () => {
  const state = engine([card('zero', 0), card('topic', 10, { kind: 'topic' }), card('first', 10),
    card('hidden', 10, { readingEnabled: true, kind: 'cloze', enabled: true })], { dayStartHour: 6 });
  const api = state.open();
  const { snapshot } = await api.startTodo(null);
  assert.equal(snapshot.item.id, 'first');
  assert.equal(snapshot.item.pushPreview.read, date(7, 6));
  assert.equal(snapshot.remaining, 3);
  state.fail = true;
  await assert.rejects(grade(api, snapshot, 'read'), /写入失败/);
  assert.equal((await api.todoTree()).totals.due, 3);
  state.fail = false;
  const { snapshot: next } = await grade(api, snapshot, 'read');
  assert.equal(next.item.id, 'topic');
  assert.equal(next.completed, 1);
  await assert.rejects(grade(api, snapshot, 'later'));
  await assert.rejects(api.todoUndo('wrong'));
  state.fail = true;
  await assert.rejects(api.todoUndo(next.sessionId), /写入失败/);
  assert.equal(state.read().readingLogs.length, 1);
  state.fail = false;
  const { snapshot: undo } = await api.todoUndo(next.sessionId);
  assert.equal(undo.item.id, 'first');
  assert.equal(undo.canUndo, false);
  assert.equal(state.read().readingLogs.length, 0);
  await grade(api, undo, 'bury');
  assert.equal(state.read().cards[2].readingBuriedUntil, date(7, 6));
  state.now = date(7, 6);
  assert.equal((await api.startTodo(null)).snapshot.item.pushPreview.later, date(8, 6));
});

test('跨学习日按 UTC 日历落日，错峰仅移动实际日期，不改变算法周期', async () => {
  const settings = { dayStartHour: 6, readingFuzz: true, readingInitialDays: 3 };
  const state = engine([
    card('target', 5),
    card('busy2', 1, { readingDueAt: date(9, 6) }),
    card('busy3', 1, { readingDueAt: date(10, 6) }),
    card('disabled', 10, { readingEnabled: false, readingDueAt: date(11, 6) }),
  ], settings);
  state.now = date(7, 6);
  const api = state.open();
  const { snapshot } = await api.startTodo(null);
  assert.equal(snapshot.item.pushPreview.read, date(11, 6));
  assert.equal(snapshot.item.pushPreview.readDays, 4);
  await grade(api, snapshot, 'read');
  const { cards, readingLogs } = state.read();
  assert.equal(cards[0].readingDueAt, date(11, 6));
  assert.equal(cards[0].readingIntervalMs, 3 * 86400000);
  assert.equal(readingLogs[0].todo.result.due, date(10, 6));
});

test('读完和稍后按桌面事件协议原子保存，拒绝后可重试，已发送不可撤销', async () => {
  for (const action of ['read','later']) {
    const state = engine([card('a', 7, {readingOrigin:{read:4,later:2,sort:1,paused:false}})]);
    const api = state.open(), {snapshot} = await api.startTodo(null);
    const before = state.read();
    state.rejectCommit = true;
    await assert.rejects(grade(api,snapshot,action), /写入失败/);
    assert.deepEqual(state.read(),before);
    assert.deepEqual(state.ops,[]);
    state.rejectCommit = false;
    await grade(api,snapshot,action);
    const saved = state.read(), [op] = state.ops, [log] = saved.readingLogs;
    assert.equal(state.ops.length,1);
    assert.equal(op.kind,'reading');
    assert.equal(op.action,action);
    assert.equal(op.id,log.eventId);
    assert.equal(op.nodeId,'a');
    assert.equal(op.reviewedAt,state.now);
    assert.equal(op.undoneAt,null);
    const prev = JSON.parse(op.beforeState), after = JSON.parse(op.afterState);
    assert.equal(prev.last_read_at,null);
    assert.equal(after.last_read_at,state.now);
    assert.equal(after.source,'push');
    assert.equal(after.enabled,1);
    assert.equal(after.due_at,saved.cards[0].readingDueAt);
    assert.equal(after.interval_ms,saved.cards[0].readingIntervalMs);
    assert.equal(after.reps,saved.cards[0].readingReps);
    assert.deepEqual(after.todo,log.todo);
    assert.deepEqual(after.todo.origin,before.cards[0].readingOrigin);
    assert.ok(!('reading_position' in prev) && !('reading_position' in after));
    state.rejectUndo = true;
    await assert.rejects(api.todoUndo(snapshot.sessionId), /撤销写入失败/);
    assert.deepEqual(state.read(),saved);
    assert.deepEqual(state.ops,[op]);
    state.rejectUndo = false;
    const {snapshot:undo} = await api.todoUndo(snapshot.sessionId);
    assert.deepEqual(state.ops,[]);
    assert.deepEqual(state.read().cards,before.cards);
    await grade(api,undo,action);
    assert.notEqual(state.ops[0].id,op.id);
    state.ops.length = 0;
    const sent = state.read();
    await assert.rejects(api.todoUndo(snapshot.sessionId), /撤销写入失败/);
    assert.deepEqual(state.read(),sent);
  }
});

test('暂停按完成入队和撤销，搁置仅写本地快照', async () => {
  for (const action of ['pause','bury']) {
    const state = engine([card('a', 5)]), api = state.open(), {snapshot} = await api.startTodo(null);
    state.rejectCommit = state.rejectUndo = action === 'bury';
    await grade(api,snapshot,action);
    assert.equal(state.read().readingLogs.length,action==='pause'?1:0);
    if(action==='pause') {
      assert.equal(state.ops.length,1);
      assert.equal(state.ops[0].action,'dismiss');
      assert.equal(JSON.parse(state.ops[0].afterState).enabled,0);
    } else assert.deepEqual(state.ops,[]);
    assert.equal((await api.todoUndo(snapshot.sessionId)).snapshot.item.id,'a');
    assert.deepEqual(state.ops,[]);
    assert.deepEqual(state.read().readingLogs,[]);
  }
});

test('乱序补入旧历史、同刻冲突或更新但已撤销的记录不替换当前周期', async () => {
  const settings = normalizeSettings({dayStartHour:6,readingInitialDays:3});
  const now = date(7,5,59), at = date(1,10);
  const origin = todoOrigin(settings);
  const current = evaluateTodo(origin,null,'read',6,at,6);
  const log = {eventId:'first',nodeId:'a',reviewedAt:at,action:'read',todo:current};
  for (const offset of [-1,0,1]) {
    const other = {...log,eventId:'other',reviewedAt:at+offset,action:'later',
      todo:evaluateTodo(origin,null,'later',6,at+offset,6),undoneAt:offset>0?now:null};
    const state = engine([card('a',6,{readingLastAt:at,readingReps:1,readingDueAt:date(6,6)})],settings,[log,other]);
    const api = state.open(), {snapshot} = await api.startTodo(null);
    await grade(api,snapshot,'read');
    const expected = evaluateTodo(origin,current,'read',6,now,6);
    assert.deepEqual(state.read().readingLogs.at(-1).todo,expected);
    assert.equal(JSON.parse(state.ops[0].beforeState).last_read_at,at);
  }
});

test('撤销后恢复原周期，不让补录的中间冲突占用基线，已撤销的今日评价不占额度', async () => {
  const settings = normalizeSettings({dayStartHour:6,readingPerDay:1});
  const at = date(1,10), now = date(7,5,59), origin = todoOrigin(settings);
  const event = (eventId,time,action) => ({
    eventId,nodeId:'a',reviewedAt:time,action,todo:evaluateTodo(origin,null,action,6,time,6),
  });
  const first = event('A',at,'read'), conflict = event('B',at+1000,'later');
  const cancelled = {...event('C',now-1000,'later'),undoneAt:now};
  for (const logs of [[first,cancelled],[first,cancelled,conflict]]) {
    const state = engine([card('a',6,{readingLastAt:at,readingReps:1,readingDueAt:now})],settings,logs);
    const api = state.open(), {snapshot} = await api.startTodo(null);
    assert.equal(snapshot.item.id,'a');
    await grade(api,snapshot,'read');
    const actual = state.read().readingLogs.at(-1).todo;
    assert.equal(actual.result.count,2);
    assert.deepEqual(actual,evaluateTodo(origin,first.todo,'read',6,now,6));
  }
});
