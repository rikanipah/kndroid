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
const bundle = buildSync({
  stdin: { resolveDir: root, contents: `
    export { DeckProfiles, profileKey } from './src/folders/decks';
    export { normalizeSettings } from './src/core/settings';
    export { dailySlots } from './src/study/queue/quota';
    export { LoadBalancer, DeckSchedulerPool, calculateSingleGrade, defaultReviewIntervalDays } from './src/study/deck-scheduler';
  ` }, bundle: true, write: false, format: 'cjs', platform: 'node', loader: { '.md': 'text' },
});
new Function('require','module',bundle.outputFiles[0].text)(requireDesktop,desktop);
const { DeckProfiles, normalizeSettings, dailySlots, DeckSchedulerPool, calculateSingleGrade, defaultReviewIntervalDays } = desktop.exports;
const decks = [{ id: 'p', title: '父组', parentId: null }, { id: 'c', title: '子组', parentId: 'p' }];
const card = (id, extra = {}) => ({
  id, kind: 'cloze', stage: 0, enabled: true, deckId: 'c', tags: [], revision: 1,
  title: id, content: '', answer: '', dueAt: 0, buriedUntil: 0, state: {}, ...extra,
});
const data = value => JSON.parse(JSON.stringify(value));
function fixture(options = {}) {
  let saved = JSON.stringify({ decks, cards: [card('A'),card('B')], ...options });
  const state = { now: Date.UTC(2026, 2, 8, 5, 59), read: () => JSON.parse(saved), ops: [] };
  class Clock extends Date { static now() { return state.now; } }
  state.open = () => {
    const bridge = { loadSnapshot: () => saved, saveSnapshot: next => {
      if (state.fail) throw Error('模拟原生写入失败');
      saved = next;
    }, commitHold(next, json) {
      return this.commitReview(next, '[' + json + ']');
    }, undoHold(next, id) {
      return this.undoReview(next, JSON.stringify([id]));
    }, commitReading(next, json) {
      return this.commitReview(next, '[' + json + ']');
    }, undoReading(next, id) {
      return this.undoReview(next, JSON.stringify([id]));
    }, commitReview(next, json) {
      if (state.rejectCommit) return false;
      const ops = JSON.parse(json);
      this.saveSnapshot(next);
      state.ops.push(...ops);
      return true;
    }, undoReview(next, json) {
      const ids = JSON.parse(json);
      if (state.rejectUndo || !ids.every(id => state.ops.some(op => op.id === id))) return false;
      this.saveSnapshot(next);
      state.ops = state.ops.filter(op => !ids.includes(op.id));
      return true;
    } };
    const window = { KasaneriNative: bridge, fetch() { throw Error('禁止联网'); } };
    script.runInNewContext({ window, document: {body:{dataset:{}}}, Date: Clock, Response, URLSearchParams,
      URL, TextEncoder, TextDecoder, setTimeout, clearTimeout, crypto: globalThis.crypto, structuredClone });
    return window.KasaneriOfflineApi;
  };
  return state;
}
function profiles(db) {
  return new DeckProfiles({
    ascendingTodoPriority: true, folders: () => [], reviewDecks: () => decks,
    directory: { listDeckOverrides: () => Object.entries(db.deckSettings || {}).map(([folderId, value]) =>
      ({ folderId, rawOverrides: JSON.stringify(value) })) },
  }, normalizeSettings(db.settings));
}
test('安卓逐项对照桌面牌组全局、父组和子组覆盖，保存失败不污染生效值', async () => {
  const f = fixture({ settings: { desiredRetention: .85, newPerDay: 9 }, deckSettings: { p: { maximumInterval: 22, reviewPerDay: 3 } } });
  const api = f.open();
  for (const overrides of [{ desiredRetention: .93, learningSteps:['2m','8m'], newPerDay: 0 }, { fsrsVersion:'FSRS-6', reviewPerDay:null }, null]) {
    const result = await api.saveDeckConfig({ id:'c', overrides });
    const reference = profiles(f.read()).configuration('c');
    for (const key of ['inherited','effective','overrides','inheritedFrom']) assert.deepEqual(data(result[key]),reference[key]);
    assert.deepEqual(data(await f.open().deckConfig({id:'c'})),data(result));
  }
  f.fail = true;
  await assert.rejects(api.saveDeckConfig({id:'c', overrides:{ newPerDay:1 }}));
  assert.equal((await api.deckConfig({id:'c'})).effective.newPerDay,9);
});

test('新卡使用桌面真实排程，分钟步跨自定义日界线、复习到期与日志版本一致', async () => {
  for (const version of ['FSRS-6']) for (const rating of [1,2,3,4]) {
    const f = fixture({ settings: { dayStartHour:6, learningStepFuzz:false, reviewFuzz:false, loadBalance:false },
      deckSettings:{ p:{fsrsVersion:version, learningSteps:['3m','8m']}, c:{maximumInterval:8} } });
    const api=f.open();
    const { snapshot:s }=await api.startStudy('p');
    const profile=profiles(f.read()).resolve('c');
    const scheduler=await DeckSchedulerPool.createScheduler(profile);
    const want=calculateSingleGrade({
      node:{id:'A'}, reviewDeckId:'c', algorithmVersion:'ts-fsrs/6.0.0:'+version,
      stateJson:JSON.stringify({...scheduler.newCard({now:new Date(f.now)}),cardId:'A'}),
      beforeLearningStep:0, rating, now:f.now, settings:normalizeSettings(f.read().settings), profile, scheduler,
      reviewIntervalDays:(node,id,raw,min,max,now,reps)=>defaultReviewIntervalDays(node.id,raw,min,max,reps,false),
    }).scheduled;
    const {snapshot:next}=await api.grade({ sessionId:s.sessionId, rating });
    assert.equal(next.item.id,'B');
    const saved=f.read().cards[0];
    assert.equal(saved.dueAt,want.dueAtMs);
    assert.deepEqual(saved.state,JSON.parse(want.serializedState));
    assert.equal(f.ops[0].algorithmVersion,'ts-fsrs/6.0.0:'+version);
  }
});

test('父组新卡额度、撤销、重开与跨日恢复', async () => {
  const f=fixture({ settings:{dayStartHour:6}, deckSettings:{p:{newPerDay:1},c:{newPerDay:3}} });
  const api=f.open();
  const {snapshot:s}=await api.startStudy('c');
  assert.equal(s.counts.new,1);
  const {snapshot:done}=await api.grade({sessionId:s.sessionId,rating:4});
  assert.equal(done.item,null);
  assert.equal((await f.open().startStudy('c')).snapshot.item,null);
  const {snapshot:undo}=await api.undo(s.sessionId);
  assert.equal(undo.item.id,'A');
  await api.grade({sessionId:s.sessionId,rating:4});
  f.now+=60000;
  assert.equal((await f.open().startStudy('c')).snapshot.item.id,'B');
});

test('待办限额按学习日按卡去重，树上评价和已撤销历史不占额度', async () => {
  const f=fixture({settings:{readingPerDay:1,dayStartHour:6}, cards:['A','B'].map(id=>card(id,{kind:'material',enabled:false}))});
  const api=f.open();
  const {snapshot:s}=await api.startTodo(null);
  const {snapshot:done}=await api.todoAction({sessionId:s.sessionId,token:s.item.token,revision:1,action:'read'});
  assert.equal(done.item,null);
  assert.equal((await f.open().startTodo(null)).snapshot.item,null);
  assert.equal((await api.todoUndo(s.sessionId)).snapshot.item.id,'A');
});
import { DatabaseSync } from 'node:sqlite';
test('对照桌面真实配额 SQL，复习和跨日学习消耗、日内步骤豁免、新卡联动及当日追加', async t => {
  const sql=new DatabaseSync(':memory:');
  t.after(()=>sql.close());
  sql.exec(`
    CREATE TABLE review_log(node_id TEXT,reviewed_at INTEGER,undone_at INTEGER,before_stage INTEGER,before_state TEXT,details TEXT);
    CREATE TABLE review_cards(node_id TEXT,review_deck_id TEXT);
    CREATE TABLE nodes(id TEXT,folder_id TEXT);
    CREATE TABLE reading_log(node_id TEXT,reviewed_at INTEGER,undone_at INTEGER,action TEXT,after_state TEXT);
  `);
  const now=Date.UTC(2026,2,8,7), start=Date.UTC(2026,2,8,6);
  const logs=[
    {nodeId:'a',reviewedAt:start,beforeStage:0},
    {nodeId:'a',reviewedAt:now,beforeStage:2,shortTermRepeat:true},
    {nodeId:'a',reviewedAt:now,beforeStage:1,beforeDayLearning:0},
    {nodeId:'a',reviewedAt:now,beforeStage:3,beforeDayLearning:1},
    {nodeId:'a',reviewedAt:now,beforeStage:2},
    {nodeId:'a',reviewedAt:start-1,beforeStage:2},
    {nodeId:'a',reviewedAt:now,beforeStage:0,undoneAt:now},
  ];
  sql.exec("INSERT INTO review_cards VALUES('a','c')");
  for (const l of logs) sql.prepare('INSERT INTO review_log VALUES (?,?,?,?,?,?)').run(
    l.nodeId,l.reviewedAt,l.undoneAt??null,l.beforeStage,JSON.stringify({dayLearning:l.beforeDayLearning??0}),JSON.stringify({shortTermRepeat:l.shortTermRepeat}));
  const readingLogs = [
    {nodeId:'a',reviewedAt:start,action:'read'}, {nodeId:'a',reviewedAt:now,action:'later'},
    {nodeId:'b',reviewedAt:now,action:'read',source:'tree'},
    {nodeId:'c',reviewedAt:now,action:'read',undoneAt:now}, {nodeId:'d',reviewedAt:now,action:'soon'},
  ];
  for(const l of readingLogs) sql.prepare('INSERT INTO reading_log VALUES(?,?,?,?,?)').run(
    l.nodeId,l.reviewedAt,l.undoneAt??null,l.action,JSON.stringify({source:l.source||'push'}));
  for(const ignore of [true,false]) for(const extra of [0,1]) {
    const settings=normalizeSettings({dayStartHour:6,newPerDay:4,reviewPerDay:3,readingPerDay:1+extra,
      newCardsIgnoreReviewLimit:ignore,todayExtraDay:start,todayExtraNew:extra,todayExtraReview:extra});
    const f=fixture({settings,logs,readingLogs,cards:[card('a',{enabled:false}),
      ...Array.from({length:6},(_,i)=>card('N'+i)),card('todo',{kind:'topic',enabled:false})]});
    f.now=now;
    const slots=dailySlots({settings,profiles:profiles(f.read()),now:()=>now,
      repository:{query:q=>sql.prepare(q)},active:()=>({mode:'cards',folderId:null})},'all');
    const api=f.open();
    assert.equal((await api.decks()).totals.new,slots.get('c').new);
    assert.equal((await api.startTodo(null)).snapshot.remaining,slots.get(null).reading);
  }
});

test('四类留存来源均退出两个队列，重开后取消只恢复原队列，保留排程和优先度', async () => {
  for (const [source, kind, enabled, readingEnabled, stage] of [
    ['review','cloze',true,false,2], ['pausedTodo','cloze',false,true,2],
    ['todo','topic',false,true,0], ['completed','material',false,false,0],
  ]) {
    const original=card('A',{kind,enabled,readingEnabled,stage,priority:0,readingDueAt:123,readingReps:3,
      readingIntervalMs:12345,dueAt:456,state:{stability:22},tags:['tag']});
    const f=fixture({cards:[original]});
    const api=f.open();
    await api.setHold({id:'A',hold:true});
    assert.equal(f.read().cards[0].retentionSource,source);
    assert.equal((await api.startTodo(null)).snapshot.item,null);
    assert.equal((await api.startStudy(null)).snapshot.item,null);
    await assert.rejects(api.setCardPaused('A',{enabled:true}));
    await assert.rejects(api.saveCard('A',{tagsText:'tag'}));
    const reopened=f.open();
    await reopened.setHold({id:'A',hold:true});
    await reopened.setHold({id:'A',hold:false});
    assert.deepEqual(f.read().cards[0],{...original,revision:3});
    assert.equal((await reopened.startTodo(null)).snapshot.remaining,Number(readingEnabled));
  }
});
test('旧留存缺少来源拒绝猜测，写失败保留可重试现场，复习中撤销留存恢复卡片', async () => {
  const old=fixture({cards:[card('A',{tags:['hold'],enabled:false})]});
  await assert.rejects(old.open().setHold({id:'A',hold:false}),/缺失或冲突/);
  assert.deepEqual(old.read().cards[0].tags,['hold']);
  const f=fixture();
  const api=f.open();
  const {snapshot:s}=await api.startStudy(null);
  f.fail=true;
  await assert.rejects(api.setHold({id:'A',hold:true,sessionId:s.sessionId}));
  assert.equal((await api.cardDetail('A')).card.state.hold,false);
  f.fail=false;
  await api.setHold({id:'A',hold:true,sessionId:s.sessionId});
  assert.equal((await api.undo(s.sessionId)).snapshot.item.id,'A');
  assert.deepEqual(f.read().cards[0],card('A'));
});

test('轻松日、高负载与关联偏移逐卡对照桌面 LoadBalancer，已评卡在到期前不重发', async t => {
  const { LoadBalancer, profileKey }=desktop.exports;
  const sql=new DatabaseSync(':memory:');
  t.after(()=>sql.close());
  sql.exec(`
    CREATE TABLE review_cards(node_id TEXT,review_deck_id TEXT,due_at INTEGER,stage INTEGER,enabled INTEGER,eligible INTEGER);
    CREATE TABLE card_relations(parent_id TEXT,child_id TEXT);
    CREATE TABLE nodes(id TEXT,parent_id TEXT,deleted_at INTEGER);
    CREATE TABLE card_dependency_overrides(prerequisite_id TEXT,dependent_id TEXT,mode TEXT);
  `);
  const settings=normalizeSettings({dayStartHour:6, loadBalance:true, reviewFuzz:true, learningStepFuzz:false});
  const deckSettings={ c:{ easyDays:[1,.1,.4,1,.01,.3,1] } };
  const ps=profiles({settings,deckSettings});
  const profile=ps.resolve('c');
  const scheduler=await DeckSchedulerPool.createScheduler(profile);
  const insert=sql.prepare('INSERT INTO review_cards VALUES(?,?,?,?,?,?)');
  const day=n=>Date.UTC(2026,2,8+n,6);
  const cards=[], relations=[];
  const balancer=new LoadBalancer({db:sql,query:q=>sql.prepare(q)},()=>settings,
    id=>profileKey(ps.resolve(id)), id=>ps.resolve(id).easyDays);
  for(let n=1;n<=35;n++) {
    for(let j=0;j<(n%4===0 ? 70 : 2);j++) {
      const id='load-'+n+'-'+j;
      const stage=j===0 && n%2===0 ? 1 : 2;
      cards.push(card(id,{stage,dueAt:day(n)}));
      insert.run(id,'c',day(n),stage,1,1);
      if(j===0){
        relations.push({parentId:'A',childId:id,kind:'related'});
        sql.prepare('INSERT INTO card_relations VALUES(?,?)').run('A',id);
      }
    }
  }
  cards.find(c=>c.id==='load-2-1').parentId='A';
  sql.exec("INSERT INTO nodes VALUES('load-2-1','A',NULL); INSERT INTO card_dependency_overrides VALUES('A','load-3-1','require')");
  const f=fixture({cards:[card('A'),...cards],relations,prerequisites:[{prerequisiteId:'A',dependentId:'load-3-1'}],settings,deckSettings});
  f.now=day(0)+3600000;
  const api=f.open();
  const s=(await api.startStudy('c')).snapshot;
  const stateJson=JSON.stringify({...scheduler.newCard({now:new Date(f.now)}),cardId:'A'});
  const expected=calculateSingleGrade({node:{id:'A'},reviewDeckId:'c',algorithmVersion:'ts-fsrs/6.0.0:FSRS-6',
    stateJson,beforeLearningStep:0,rating:4,now:f.now,settings,profile,scheduler,
    reviewIntervalDays:(...args)=>balancer.reviewIntervalDays(...args)}).scheduled;
  await api.grade({sessionId:s.sessionId,rating:4});
  const saved=f.read().cards[0];
  assert.equal(saved.dueAt,expected.dueAtMs);
  assert.deepEqual(saved.state,JSON.parse(expected.serializedState));
  const only=fixture({cards:[saved],settings,deckSettings});
  only.now=saved.dueAt-1;
  assert.equal((await only.open().startStudy(null)).snapshot.item,null);
  only.now=saved.dueAt;
  assert.equal((await only.open().startStudy(null)).snapshot.item.id,'A');
  const broken=fixture({cards:[card('A',{stage:2,state:{stability:9}})]});
  await assert.rejects(broken.open().startStudy(null),/缺少原复习排程/);
  assert.equal(broken.ops.length,0);
});
const at = Date.UTC(2026,2,8,5,59);
function mature(id,dueAt=at) {
  return card(id,{stage:2,dueAt,state:{cardId:id,state:2,scheduleStatus:'review',stability:8,stabilityFast:8,
    difficulty:5,reps:4,lapses:0,scheduledDays:8,finalIntervalDays:8,learningStep:0,
    lastReviewAt:new Date(at-8*86400000).toISOString(),dueAt:new Date(dueAt).toISOString()}});
}
const dep=(prerequisiteId,dependentId)=>({prerequisiteId,dependentId});
test('手动先修同日先子后父，子卡搁置逐级回锁，跨学习日重开解锁', async ()=>{
  const f=fixture({cards:[card('A'),mature('B'),mature('D')],prerequisites:[dep('D','B'),dep('B','A')],settings:{dayStartHour:6}});
  const api=f.open(), {snapshot:s}=await api.startStudy(null);
  assert.equal(s.item.id,'D');
  await api.buryActive({sessionId:s.sessionId});
  const locks=async()=>data((await f.open().deckCards('c')).cards.filter(c=>c.blocked).map(c=>c.id)).sort();
  assert.deepEqual(await locks(),['A','B']);
  f.now+=60000;
  assert.deepEqual(await locks(),[]);
});
test('子卡达标仅搁置直接新父卡，服从开关，可撤销',async()=>{
  for(const buryNew of [true,false]){
    const f=fixture({cards:[card('A'),card('B'),mature('D')],prerequisites:[dep('D','B'),dep('B','A')],settings:{buryNew,dayStartHour:6}});
    const api=f.open(),{snapshot:s}=await api.startStudy(null);
    await api.grade({sessionId:s.sessionId,rating:4});
    assert.deepEqual(f.read().cards.map(c=>c.buriedUntil),[0,buryNew?at+60000:0,0]);
    await api.undo(s.sessionId);
    assert.deepEqual(f.read().cards.map(c=>c.buriedUntil),[0,0,0]);
  }
});
test('整体短期先清部分再回父，重复选择已完成子卡不重复扣减，重复提交及保存失败无副作用',async()=>{
  const f=fixture({cards:[mature('B'),mature('D',at+86400000),mature('E',at+86400000)],
    prerequisites:[dep('D','B'),dep('E','B')],settings:{dayStartHour:4,relearningSteps:['1m'],learningStepFuzz:false}});
  const api=f.open(),{snapshot:s}=await api.startStudy(null);
  const sessionId=s.sessionId, choices=async()=> (await api.againDependents({sessionId})).choices;
  const grade=async (rating,againChildren)=>(await api.grade({sessionId,rating,againChildren})).snapshot.item?.id;
  const [d]=await choices();
  await assert.rejects(grade(1,[d,d]));
  f.fail=true;
  await assert.rejects(grade(1,[d]),/模拟/);
  f.fail=false;
  assert.equal(f.ops.length,0);
  assert.equal(await grade(1,[d]),'D');
  assert.equal(await grade(3),'B');
  const before=f.read().cards[1].state;
  assert.equal(await grade(1,await choices()),'D');
  assert.equal(await grade(3),'E');
  assert.deepEqual(f.read().cards[1].state,before);
  assert.equal(await grade(3),'B');
  assert.equal(await grade(3),undefined);
});

test('多卡评价与撤销整批提交，拒绝时可重试，再评不外发旧事件', async () => {
  const f = fixture({cards:[mature('B'), mature('D',at+86400000), mature('E',at+86400000)],
    prerequisites:[dep('D','B'),dep('E','B')]});
  const api = f.open(), {snapshot:{sessionId}} = await api.startStudy(null);
  const {choices} = await api.againDependents({sessionId});
  const grade = () => api.grade({sessionId,rating:1,againChildren:choices});
  const before = f.read();
  f.rejectCommit = true;
  await assert.rejects(grade(), /评价保存失败/);
  assert.deepEqual(f.read(), before);
  assert.deepEqual(f.ops, []);
  f.rejectCommit = false;
  const first = grade();
  await assert.rejects(grade(), /稍后重试/);
  await first;
  assert.deepEqual(f.ops.map(op => op.nodeId), ['B','D','E']);
  const after = f.read(), batch = f.ops.slice();
  const logKeys = logs => logs.map(({eventId,nodeId,reviewedAt,rating}) => ({eventId,nodeId,reviewedAt,rating}));
  const opKeys = ops => ops.map(({id:eventId,nodeId,reviewedAt,rating}) => ({eventId,nodeId,reviewedAt,rating}));
  assert.deepEqual(logKeys(after.logs), opKeys(batch));
  f.rejectUndo = true;
  await assert.rejects(api.undo(sessionId), /撤销失败/);
  assert.deepEqual(f.read(), after);
  assert.deepEqual(f.ops, batch);
  f.rejectUndo = false;
  const {snapshot} = await api.undo(sessionId);
  assert.equal(snapshot.item.id, 'B');
  assert.deepEqual(f.read().cards, before.cards);
  assert.deepEqual(f.read().logs, []);
  assert.deepEqual(f.ops, []);
  await grade();
  assert.deepEqual(f.ops.map(op => op.nodeId), ['B','D','E']);
  assert.equal(new Set([...batch,...f.ops].map(op => op.id)).size, 6);
  assert.deepEqual(logKeys(f.read().logs), opKeys(f.ops));
});

test('已发送的评价禁止快照回退', async () => {
  const f = fixture(), api = f.open(), {snapshot:{sessionId}} = await api.startStudy(null);
  await api.grade({sessionId,rating:4});
  const after = f.read();
  f.ops.length = 0;
  await assert.rejects(api.undo(sessionId), /撤销失败/);
  assert.deepEqual(f.read(), after);
});

test('同卡同刻新评价单独绑定事件，保留无 ID 旧历史，已撤销项不计次数和配额', async () => {
  const reviewedAt = fixture().now;
  const old = {nodeId:'A', reviewedAt, rating:4};
  const logs = [old, {...old, eventId:'undone', beforeStage:0, undoneAt:reviewedAt}];
  const f = fixture({logs, settings:{newPerDay:1}});
  const checkCounts = async (api, count) => {
    const stats = await api.stats({days:7});
    assert.deepEqual(data(stats.ratings), [0,0,0,count]);
    assert.equal(stats.daily.reduce((n,day) => n + day.answers, 0), count);
  };
  const api = f.open(), {snapshot:s} = await api.startStudy(null);
  assert.equal(s.item.id, 'A');
  await checkCounts(api, 1);
  await api.grade({sessionId:s.sessionId,rating:4});
  const saved = f.read().logs;
  assert.equal(saved.length,3);
  assert.deepEqual(saved.slice(0,2), logs);
  assert.equal(f.ops.length,1);
  assert.ok(f.ops[0].id);
  assert.equal(saved[2].eventId, f.ops[0].id);
  const {nodeId, rating, reviewedAt:at} = saved[2];
  assert.deepEqual({nodeId, rating, reviewedAt:at}, old);
  await checkCounts(f.open(), 2);
  assert.equal((await f.open().startStudy(null)).snapshot.item,null);
  await api.undo(s.sessionId);
  assert.deepEqual(f.read().logs,logs);
  assert.deepEqual(f.ops,[]);
  await checkCounts(f.open(), 1);
  assert.equal((await f.open().startStudy(null)).snapshot.item.id,'A');
});

test('牌组页共用索引但各组独立计费，评价、撤销、配置变更与跨日重算', async () => {
  const f = fixture({ settings: { dayStartHour: 6 }, deckSettings: { p: { newPerDay: 1 } } });
  const api = f.open();
  async function check(expected) {
    const { totals, decks } = await api.decks();
    assert.deepEqual([totals.new, ...decks.map(d => d.counts.new)], [expected, expected, expected]);
  }
  await check(1);
  const { snapshot: s } = await api.startStudy('c');
  await api.grade({ sessionId: s.sessionId, rating: 4 });
  await check(0);
  await api.undo(s.sessionId);
  await check(1);
  await api.saveDeckConfig({ id: 'p', overrides: { newPerDay: 2 } });
  await check(2);
  await api.saveDeckConfig({ id: 'p', overrides: { newPerDay: 1 } });
  await api.grade({ sessionId: s.sessionId, rating: 4 });
  await check(0);
  f.now += 60000;
  await check(1);
});

test('跨组先修关系和暂停变更不沿用上一轮计数', async () => {
  const f = fixture({ cards: [card('A', { deckId: 'p' }), card('B')],
    prerequisites: [{ prerequisiteId: 'A', dependentId: 'B' }] });
  const api = f.open();
  const counts = async () => Array.from((await api.decks()).decks, d => d.counts.new);
  assert.deepEqual(await counts(), [1, 0]);
  await api.setCardPaused('A', { enabled: false });
  assert.deepEqual(await counts(), [0, 0]);
  await api.setCardPaused('A', { enabled: true });
  assert.deepEqual(await counts(), [1, 0]);
});

test('留存与事件同事务，已确认的事件不可通过旧快照撤回',async()=>{
  const f=fixture();
  const api=f.open();
  const {snapshot:s}=await api.startStudy(null);
  const payload={id:s.item.id,hold:true,sessionId:s.sessionId};
  const original=f.read();
  f.rejectCommit=true;
  await assert.rejects(api.setHold(payload),/留存写入失败/);
  assert.deepEqual(f.read(),original);
  assert.equal(f.ops.length,0);
  f.rejectCommit=false;
  await api.setHold(payload);
  assert.equal(f.ops.length,1);
  const held=f.read();
  f.ops=[];
  await assert.rejects(api.undo(s.sessionId),/留存已发送/);
  assert.deepEqual(f.read(),held);
});

test('四类来源发送桌面排程快照，重复留存不多记事件，重开后按相反方向退出',async()=>{
  for(const [source,kind,enabled,readingEnabled] of [
    ['review','cloze',true,false],['pausedTodo','cloze',false,true],
    ['todo','topic',false,true],['completed','material',false,false],
  ]){
    const original=card('A',{kind,enabled,readingEnabled,readingDueAt:123,readingReps:0,
      readingIntervalMs:86400000,dueAt:456,readingOrigin:{paused:source==='pausedTodo'}});
    const f=fixture({cards:[original]});
    await f.open().setHold({id:'A',hold:true});
    await f.open().setHold({id:'A',hold:true});
    const [op]=f.ops;
    assert.equal(op.kind,'schedule');
    assert.match(op.id,/^schedule:[0-9a-f-]{36}$/);
    const before=JSON.parse(op.beforeState),after=JSON.parse(op.afterState);
    assert.equal(before.hold,false);
    assert.equal(after.hold,true);
    assert.equal(before.reading.enabled,Number(readingEnabled));
    assert.equal(after.reading.enabled,0);
    assert.equal(JSON.parse(op.details).operation,source==='completed'?'hold-disabled':'schedule');
    assert.deepEqual(after.reading,{...before.reading,enabled:0});
    if(kind==='cloze')assert.deepEqual(after.review,{...before.review,enabled:0});
    await f.open().setHold({id:'A',hold:false});
    assert.equal(f.ops.length,2);
    assert.equal(f.ops[1].beforeState,op.afterState);
    assert.equal(f.ops[1].afterState,op.beforeState);
  }
});

test('留存检测卡改为主题后按当前设置新建待办，发送前后来源并保留旧复习历史',async()=>{
  const previous={read:2,later:5,sort:7,paused:false};
  const state={cardId:'A',state:2,reps:3,stability:8,dayLearning:0};
  const original=card('A',{kind:'topic',enabled:false,readingEnabled:false,tags:['hold'],
    retentionSource:'convertedReview',readingOrigin:previous,state,stage:2,dueAt:456,
    readingDueAt:123,readingReps:0,readingIntervalMs:86400000});
  const f=fixture({cards:[original],settings:{readingInitialDays:3,readingLaterDays:4,readingPendingDays:6}});
  await f.open().setHold({id:'A',hold:false});
  const [op]=f.ops;
  const c=f.read().cards[0];
  assert.deepEqual(c.state,state);
  assert.equal(c.readingEnabled,true);
  assert.equal(c.enabled,false);
  assert.equal(c.readingIntervalMs,0);
  assert.equal(c.readingOrigin.read,3);
  assert.equal(c.readingOrigin.pending,6);
  assert.deepEqual(JSON.parse(op.details).todoShift,{
    previous:{origin:previous,pending:null},next:{origin:c.readingOrigin,pending:null},
  });
  const after=JSON.parse(op.afterState);
  assert.deepEqual(after.review,JSON.parse(op.beforeState).review);
  assert.deepEqual(JSON.parse(after.review.state),state);
  assert.equal(after.reading.due_at,c.readingDueAt);
  await f.open().setHold({id:'A',hold:true});
  assert.equal(f.read().cards[0].retentionSource,'todo');
  assert.deepEqual(JSON.parse(f.ops[1].beforeState),after);
});
