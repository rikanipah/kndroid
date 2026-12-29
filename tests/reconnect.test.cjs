// 直接执行独立仓离线资源，用内存模拟原生桥在返回错误前已经落盘的情况。
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const vm = require('node:vm');
const script = new vm.Script(readFileSync(join(__dirname, '../app/src/main/assets/mobile/offline-engine.js'), 'utf8'));

function card(id) {
  return {
    id, title: id, kind: 'cloze', stage: 0, enabled: true, deckId: 'c', tags: [], revision: 1,
    content: '', answer: '', dueAt: 0, buriedUntil: 0, state: {}, readingEnabled: true, readingDueAt: 0,
  };
}

function fixture(mode = 'success', cards = [card('A'), card('B')], interval) {
  let saved = JSON.stringify({ decks: [{ id: 'c', title: '子组', parentId: null }], cards });
  const state = { read: () => JSON.parse(saved), ops: [], calls: [], unreadable: false };
  const bridge = {
    commitReview(next, raw) {
      saved = next;
      state.ops.push(...JSON.parse(raw));
      return true;
    },
    undoReview(next, raw) {
      const ids = JSON.parse(raw);
      if (!ids.every(id => state.ops.some(op => op.id === id))) return false;
      state.ops = state.ops.filter(op => !ids.includes(op.id));
      saved = next;
      return true;
    },
    commitReading(next, raw) { return this.commitReview(next, '[' + raw + ']'); },
    undoReading(next, id) { return this.undoReview(next, JSON.stringify([id])); },
    listLibraries() { return JSON.stringify({activeId:'local'}); },
    manageLibrary(action, library, value) {
      assert.equal(library,'local');
      const data = state.read();
      if (action === 'trashDays' || action === 'trashCleanup') {
        if(action === 'trashDays') data.settings = {trashRetentionDays:Number(value)};
        else {
          state.cleanups = (state.cleanups || 0) + 1;
          if (state.failCleanup) return JSON.stringify({error:'库暂时不可用'});
          delete data.offlineTrash;
        }
        saved=JSON.stringify(data);
        return JSON.stringify({changed:true});
      }
      if (action === 'trashMove') {
        const {id,folder,single} = JSON.parse(value);
        if (state.rejectMove) return JSON.stringify({error:'写入失败'});
        if(id==='folder:unfiled') {
          assert.equal(folder,true);
          assert.equal(single,false);
          state.cleared = true;
          return '{}';
        }
        assert.equal(folder,false);
        state.single = single;
        data.offlineTrash = data.cards.filter(c=>c.id===id);
        data.cards = data.cards.filter(c=>c.id!==id);
      } else {
        assert.equal(action,'trashRestore');
        assert.equal(data.offlineTrash[0].id,value);
        data.cards.push(...data.offlineTrash);
        delete data.offlineTrash;
      }
      saved = JSON.stringify(data);
      return '{}';
    },
    saveSnapshot(raw) { saved = raw; },
    loadSnapshot() { return state.unreadable ? '{}' : saved; },
    syncRun(full) {
      state.calls.push(full);
      const db = state.read();
      if (!db.cards.some(c => c.id === 'remote')) db.cards.push(card('remote'));
      db.extension = { key: 'future' };
      saved = JSON.stringify(db);
      if (mode === 'throw') throw Error('模拟传输中断');
      return JSON.stringify(mode === 'failure' ? { error: '断线' } : { sync: { failures: Number(mode === 'partial') } });
    },
  };
  const window = { setInterval: interval, KasaneriNative: bridge, fetch() { throw Error('禁止联网'); } };
  script.runInNewContext({
    window, document: { body: { dataset: {} } }, Date, Response, URLSearchParams, URL, TextEncoder, TextDecoder,
    setTimeout, clearTimeout, crypto: globalThis.crypto, structuredClone,
  });
  return { state, api: window.KasaneriOfflineApi };
}

for (const mode of ['success', 'partial', 'failure', 'throw']) {
  test('全量及增量重连后拒绝旧会话，保留新卡及扩展字段 ' + mode, async () => {
    const { state, api } = fixture(mode);
    const { snapshot: { sessionId } } = await api.startStudy('c');
    await api.grade({ sessionId, rating: 4 });
    for (const full of [true, true, false]) {
      if (mode === 'failure' || mode === 'throw') await assert.rejects(api.syncRun(full), /断线|模拟传输中断/);
      else assert.equal((await api.syncRun(full)).sync.failures, Number(mode === 'partial'));
    }
    assert.deepEqual(state.calls, [true, true, false]);
    const expected = state.read();
    await assert.rejects(api.undo(sessionId), /撤销/);
    await assert.rejects(api.grade({ sessionId, rating: 2 }), /会话/);
    await assert.rejects(api.saveCard('A', { sessionId, title: '过期' }), /会话/);
    await assert.rejects(api.setCardPaused('A', { sessionId, enabled: false }), /会话/);
    await assert.rejects(api.setHold({ id: 'A', sessionId, hold: true }), /会话/);
    assert.equal(state.ops.length, 1);
    assert.deepEqual(state.read(), expected);
    await api.saveCard('A', { title: '新标题' });
    assert.equal(state.read().cards[0].title, '新标题');
    assert.deepEqual(state.read().cards.map(x => x.id), ['A', 'B', 'remote']);
    assert.deepEqual(state.read().extension, { key: 'future' });
    const { snapshot: next } = await api.startStudy('c');
    const before = state.read();
    await api.grade({ sessionId: next.sessionId, rating: 3 });
    await assert.rejects(api.undo(sessionId), /撤销/);
    await api.undo(next.sessionId);
    assert.deepEqual(state.read(), before);
  });
}

test('旧待办撤销、过期令牌和修订号不能消耗新会话的撤销记录', async () => {
  const todo = id => ({ ...card(id), enabled: false, kind: 'topic' });
  const { state, api } = fixture('success', [todo('A'), todo('B')]);
  const payload = s => ({ sessionId: s.sessionId, token: s.item.token, revision: s.item.revision, action: 'read' });
  const { snapshot: first } = await api.startTodo(null);
  await api.todoAction(payload(first));
  await api.syncRun(false);
  const { snapshot: next } = await api.startTodo(null);
  const before = state.read();
  await assert.rejects(api.todoAction(payload(first)), /会话/);
  await assert.rejects(api.todoAction({ ...payload(next), token: first.item.token }), /会话/);
  await assert.rejects(api.todoAction({ ...payload(next), revision: -1 }), /会话/);
  const { snapshot: after } = await api.todoAction(payload(next));
  assert.equal(after.canUndo, true);
  assert.notDeepEqual(state.read(), before);
  await assert.rejects(api.todoUndo(first.sessionId), /撤销/);
  await assert.rejects(api.undo(after.sessionId), /撤销/);
  await api.todoUndo(after.sessionId);
  assert.deepEqual(state.read(), before);
});

test('多次移动父卡后还原子卡沿用最终目录，不改回收站排程', async () => {
  const {state, api} = fixture('success', [card('A'), {...card('B'), parentId:'A'}]);
  const one = await api.zoneCreate({zone:'todo', title:'物理'});
  const two = await api.zoneCreate({zone:'todo', title:'光学'});
  const {undoToken} = await api.removeCard('B');
  const before = state.read().offlineTrash[0];
  for (const target of [one.id,two.id]) {
    await api.moveNode({zone:'todo',id:'A',folder:false,target});
    assert.deepEqual(state.read().offlineTrash[0],{...before,folderId:target});
  }
  await api.zoneUndo({token:undoToken});
  const child = state.read().cards.find(c=>c.id==='B');
  assert.equal(child.parentId,'A');
  assert.equal(child.folderId,two.id);
});

test('回收站清理后再编辑不写回旧批次，拒绝旧库请求', async () => {
  const {state,api}=fixture();
  await api.trashMaintenance('trashDays','30','local');
  const {undoToken}=await api.removeCard('B');
  await assert.rejects(api.trashMaintenance('trashCleanup','','other'),/切换/);
  assert.equal(state.read().offlineTrash.length,1);
  await api.trashMaintenance('trashCleanup','','local');
  await assert.rejects(api.zoneUndo({token:undoToken}),/撤销/);
  await api.saveCard('A',{title:'保留'});
  assert.equal(state.read().offlineTrash,undefined);
  assert.equal(state.read().settings.trashRetentionDays,30);
});

test('本地删除失败不改快照，单项与整枝都可撤销', async () => {
  const {state,api}=fixture();
  const before=state.read();
  state.rejectMove=true;
  await assert.rejects(api.removeCard('B'),/写入失败/);
  assert.deepEqual(state.read(),before);
  state.rejectMove=false;
  for(const single of [false,true]){
    const {undoToken}=await api.removeCard(single?{id:'B',single}:'B');
    assert.equal(state.single,single);
    assert.equal(state.read().cards.length,1);
    await api.zoneUndo({token:undoToken});
    assert.deepEqual(state.read(),before);
    await assert.rejects(api.zoneUndo({token:undoToken}),/撤销/);
  }
});

test('待办默认目录仅允许整枝删除，体系默认目录仍受保护', async () => {
  const {state,api}=fixture();
  const id='folder:unfiled';
  await assert.rejects(api.zoneRemove({zone:'todo',id,single:true}),/默认/);
  await assert.rejects(api.zoneRemove({zone:'system',id:'system-folder:default'}),/默认/);
  assert.equal(state.cleared,undefined);
  const result=await api.zoneRemove({zone:'todo',id});
  assert.ok(result.undoToken);
  assert.equal(state.cleared,true);
});

test('重连前的分区删除不能再撤销', async () => {
  const { state, api } = fixture();
  const { undoToken } = await api.removeCard({ id: 'B' });
  await api.syncRun(false);
  const before = state.read();
  await assert.rejects(api.zoneUndo({ token: undoToken }), /撤销/);
  assert.deepEqual(state.read(), before);
});

test('快照回读失败时阻止旧数据写回，重新同步成功后允许写入', async () => {
  const { state, api } = fixture();
  state.unreadable = true;
  await assert.rejects(api.syncRun(true), /无法读取/);
  const before = state.read();
  await assert.rejects(api.startStudy('c'), /重新同步/);
  await assert.rejects(api.startTodo(null), /重新同步/);
  await assert.rejects(api.saveCard('A', { title: '过期' }), /无法读取/);
  assert.deepEqual(state.read(), before);
  state.unreadable = false;
  await api.syncRun(false);
  await api.saveCard('B', { title: '生效' });
  assert.equal(state.read().cards[0].title, 'A');
  assert.equal(state.read().cards[1].title, '生效');
  assert.deepEqual(state.read().extension, { key: 'future' });
});

test('评分前重绘主页面和浮层不占写锁，重复评分仍只落盘一次', async () => {
  const { state, api } = fixture();
  const { snapshot } = await api.startStudy('c');
  const { token, revision } = snapshot.item;
  const payload = { sessionId: snapshot.sessionId, token, revision, rating: 3 };
  const root = { querySelectorAll: () => [] };
  api.fitAppbars(root);
  api.fitAppbars(root);
  const grading = api.grade(payload);
  await assert.rejects(api.grade(payload), /本机操作进行中/);
  const result = await grading;
  assert.equal(result.snapshot.completed, 1);
  assert.equal(state.ops.length, 1);
  assert.equal(state.ops[0].nodeId, snapshot.item.id);
});

test('评分尚未落盘时不允许同步覆盖，结束后可以重试', async () => {
  const { state, api } = fixture();
  const { snapshot: { sessionId } } = await api.startStudy('c');
  const grading = api.grade({ sessionId, rating: 4 });
  await assert.rejects(api.syncRun(false), /正在评分/);
  await grading;
  assert.deepEqual(state.calls, []);
  await api.syncRun(false);
  assert.deepEqual(state.calls, [false]);
});

test('复习中的检测卡不重复进入待办，暂停后留存、取消保留原来源', async () => {
  const { state, api } = fixture();
  assert.equal((await api.startTodo(null)).snapshot.item, null);
  const { snapshot } = await api.startStudy('c');
  const id = snapshot.item.id;
  await api.pauseActive({ sessionId: snapshot.sessionId });
  assert.equal((await api.startTodo(null)).snapshot.item.id, id);
  await api.setHold({ id, hold: true });
  assert.equal(state.read().cards.find(c => c.id === id).retentionSource, 'pausedTodo');
  assert.equal((await api.startTodo(null)).snapshot.item, null);
  await api.setHold({ id, hold: false });
  assert.equal((await api.startTodo(null)).snapshot.item.id, id);
  await api.setCardPaused(id, { enabled: true });
  assert.equal((await api.startTodo(null)).snapshot.item, null);
});

test('待办三种卡片的父同子分别继承位置和来源，检测卡写入选中牌组', async () => {
  for (const mode of ['parent', 'sibling', 'child']) {
    for (const kind of ['topic', 'material', 'cloze']) {
      const { state, api } = fixture('success', [
        { ...card('A'), folderId: 'folder:unfiled', parentId: 'folder:unfiled' },
        { ...card('B'), folderId: 'folder:unfiled', parentId: 'A' },
      ]);
      const { id } = await api.zoneCreate({ zone: 'review', title: '物理' });
      const created = await api.createRelative({ zone: 'todo', cardId: 'A', kind, mode, deckId: id });
      const [a, b, next] = state.read().cards;
      assert.equal(next.id, created.card.id);
      assert.equal(next.kind, kind);
      assert.equal(next.sourceId, 'A');
      assert.equal(next.parentId, mode === 'child' ? 'A' : 'folder:unfiled');
      assert.equal(a.parentId, mode === 'parent' ? next.id : 'folder:unfiled');
      assert.equal(b.parentId, 'A');
      if (kind === 'cloze') assert.equal(next.deckId, id);
    }
  }
});

test('复习区只建检测卡，失效牌组不能静默改投默认组', async () => {
  const { api, state } = fixture();
  await api.createCard({ zone: 'review', containerId: 'c', kind: 'topic' });
  const before = state.read();
  assert.equal(before.cards.at(-1).kind, 'cloze');
  assert.equal(before.cards.at(-1).deckId, 'c');
  await assert.rejects(api.createCard({ zone: 'review', deckId: 'missing' }), /归属/);
  await assert.rejects(api.createRelative({ zone: 'todo', cardId: 'A', kind: 'cloze', deckId: 'missing' }), /归属/);
  assert.deepEqual(state.read(), before);
});

test('三个区移动目录保留下级，拒绝环和无效目标，支持移至顶层', async () => {
  for (const zone of ['todo', 'review', 'system']) {
    const { api, state } = fixture();
    const { id } = await api.zoneCreate({ zone, title: '父' });
    const child = await api.zoneCreate({ zone, title: '子', parentId: id });
    const other = await api.zoneCreate({ zone, title: '另一个' });
    const list = () => state.read()[{ todo: 'folders', system: 'systemFolders', review: 'decks' }[zone]];
    const move = target => api.moveNode({ zone, id, target, folder: true });
    for (const target of [id, child.id, 'missing']) await assert.rejects(move(target));
    await move(other.id);
    assert.equal(list().find(f => f.id === id).parentId, other.id);
    assert.equal(list().find(f => f.id === child.id).parentId, id);
    await move(null);
    assert.equal(list().find(f => f.id === id).parentId, null);
  }
});

test('体系建父卡和移动子树不改待办层级', async () => {
  const { api, state } = fixture('success', [
    { ...card('A'), systemFolderId: 'system-folder:default', parentId: 'B' }, card('B'),
  ]);
  const { card: parent } = await api.createRelative({ zone: 'system', cardId: 'A', mode: 'parent', kind: 'cloze' });
  assert.equal(parent.kind, 'material');
  const { id } = await api.zoneCreate({ zone: 'system', title: '新位置' });
  await api.moveNode({ zone: 'system', id: parent.id, target: id, folder: false });
  const a = state.read().cards[0];
  assert.equal(a.parentId, 'B');
  assert.equal(a.systemParentId, parent.id);
  assert.equal(a.systemFolderId, id);
  assert.equal((await api.memoryTree('A', 'system')).tree.rows[0].id, parent.id);
  assert.equal((await api.memoryTree('A', 'todo')).tree.rows[0].id, 'B');
});

test('回收站六小时定时清理失败后下轮重试，保留用户修改且旧批次不复活', async t => {
  t.mock.timers.enable({apis:['setInterval']});
  const sixHours = 6 * 3600 * 1000;
  const cards = ['A','B'].map(id=>({...card(id),kind:'topic',enabled:false}));
  const {state,api}=fixture('success',cards,setInterval);
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(state.cleanups,undefined);
  const {undoToken}=await api.removeCard('B');
  state.failCleanup=true;
  t.mock.timers.tick(sixHours-1);
  assert.equal(state.cleanups,undefined);
  t.mock.timers.tick(1);
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(state.cleanups,1);
  assert.equal(state.read().offlineTrash[0].id,'B');
  await api.saveCard('A',{title:'保留修改'});
  state.failCleanup=false;
  t.mock.timers.tick(sixHours);
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(state.cleanups,2);
  assert.equal(state.read().cards[0].title,'保留修改');
  await assert.rejects(api.zoneUndo({token:undoToken}),/撤销/);
  await api.saveCard('A',{title:'再次编辑'});
  assert.equal(state.read().offlineTrash,undefined);
  t.mock.timers.tick(sixHours);
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(state.cleanups,2);
});

test('待办完成保留周期，待发送可撤销，已发送不覆盖', async () => {
  for (const sent of [false, true]) {
    const { state, api } = fixture('success', [{ ...card('A'), enabled:false, kind:'topic', readingIntervalMs:1234, readingReps:2 }]);
    const {snapshot:s} = await api.startTodo(null);
    await api.todoAction({sessionId:s.sessionId, token:s.item.token, revision:s.item.revision, action:'dismiss'});
    assert.equal(state.ops.length,1);
    const op=state.ops[0], after=JSON.parse(op.afterState);
    assert.equal(op.action,'dismiss');
    assert.equal(after.enabled,0);
    assert.equal(after.due_at,0);
    assert.equal(after.interval_ms,1234);
    assert.equal(after.reps,2);
    assert.equal(after.last_read_at,op.reviewedAt);
    assert.equal('todo' in after,false);
    if(sent) {
      state.ops.length=0;
      await assert.rejects(api.todoUndo(s.sessionId),/待办撤销/);
      assert.equal(state.read().cards[0].readingEnabled,false);
    } else {
      await api.todoUndo(s.sessionId);
      assert.equal(state.ops.length,0);
      assert.equal(state.read().cards[0].readingEnabled,true);
    }
  }
});
