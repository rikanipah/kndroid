const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const vm = require('node:vm');

const source = readFileSync(join(__dirname, '../app/src/main/assets/mobile/app.js'), 'utf8');
function openPage() {
  const root = { querySelectorAll: () => [], querySelector: () => null };
  const document = { getElementById: id => ['app','overlay-root'].includes(id) ? root : null, body: { dataset: {} } };
  const pending = () => new Promise(() => {});
  const window = { KasaneriOfflineApi: { decks: pending, todoTree: pending, systemTree: pending } };
  const ctx = vm.createContext({ window, document, requestAnimationFrame() {}, console });
  vm.runInContext(source, ctx);
  return { root, ctx, state: vm.runInContext('state', ctx) };
}

test('旧配置分开显示配对与原同步编号，新配置只显示一次', () => {
  const {ctx, state} = openPage();
  const pairingId = '00000000-1234-1234-1234-0123456789ab';
  state.sync = { pairingId, deviceId: 'android-12345678', peers: [], deviceName: '手机', port: 38641 };
  const old = ctx.renderSyncScreen();
  assert.ok(old.includes('配对 ID') && old.includes(pairingId));
  assert.ok(old.includes('原同步 ID') && old.includes('android-12345678'));
  state.sync.deviceId = pairingId;
  const fresh = ctx.renderSyncScreen();
  assert.equal(fresh.split(pairingId).length, 2);
  assert.ok(!fresh.includes('原同步 ID'));
  delete state.sync.pairingId;
  state.sync.deviceId = 'android-12345678';
  const preview = ctx.renderSyncScreen();
  assert.ok(preview.includes('本机 ID') && !preview.includes('配对 ID'));
});

test('回溯仅在同步受阻且有原生入口时显示，草稿与文件选择阻止确认', () => {
  const {ctx, state} = openPage();
  state.sync = {peers: [], restoreBlocked: true};
  state.screen = 'sync';
  const shown = () => ctx.renderSyncScreen().includes('btn-review-restore');
  assert.equal(shown(), false);
  let requests = 0;
  ctx.window.KasaneriRecovery = {request() { requests++; }};
  state.sync.restoreBlocked = false;
  assert.equal(shown(), false);
  state.sync.restoreBlocked = true;
  assert.equal(shown(), true);
  const ready = ctx.window.__kasaneriRecoveryReady;
  assert.equal(ready(), true);
  for (const key of ['cardEdit','createSheet','memorySheet','renameSheet','childSheet','busy',
    'syncFullConfirm','syncNewPeerAddr','syncNewPeerName']) {
    const prior = state[key];
    state[key] = true;
    assert.equal(ready(), false, key);
    state[key] = prior;
  }
  vm.runInContext('pendingAttachment = {}', ctx);
  assert.equal(ready(), false);
  vm.runInContext('pendingAttachment = null', ctx);
  state.screen = 'decks';
  assert.equal(ready(), false);
  state.screen = 'sync';
  assert.equal(ready(), true);
  assert.equal(requests, 0);
  let click;
  const root = ctx.document.getElementById('app');
  root.querySelector = selector => selector === '#btn-review-restore' ?
    {addEventListener(type, handler) { if (type === 'click') click = handler; }} : null;
  ctx.showToast = () => {};
  ctx.bindSyncEvents();
  state.cardEdit = {content: '未保存'};
  click();
  assert.equal(requests, 0);
  state.cardEdit = null;
  click();
  assert.equal(requests, 1);
});

test('接收邀请和确认回溯分开，首次共享也能核对快照', async () => {
  const {ctx, state} = openPage();
  state.screen = 'sync';
  state.sync = {peers: [], restoreBlocked: false};
  const show = () => ctx.renderSyncScreen();
  assert.ok(!show().includes('btn-invitation'));
  let invited = 0, restored = 0;
  ctx.window.KasaneriInvitations = {request() { invited++; }};
  ctx.window.KasaneriRecovery = {request() { restored++; }};
  const clicks = {};
  const root = ctx.document.getElementById('app');
  root.querySelector = selector => ({addEventListener(type, fn) {
    if (type === 'click') clicks[selector] = fn;
  }});
  ctx.showToast = () => {};
  ctx.bindSyncEvents();
  assert.ok(show().includes('btn-invitation'));
  assert.ok(!show().includes('btn-review-restore'));
  state.syncNewPeerAddr = '未提交';
  clicks['#btn-invitation']();
  assert.equal(invited, 0);
  state.syncNewPeerAddr = '';
  clicks['#btn-invitation']();
  assert.equal(invited, 1);
  assert.equal(restored, 0);
  state.sync.sharedRestore = true;
  assert.ok(show().includes('已确认资料库共享'));
  assert.ok(show().includes('btn-review-restore'));
  assert.equal(restored, 0);
  clicks['#btn-review-restore']();
  assert.equal(restored, 1);
  state.sync.sharedRestore = false;
  assert.ok(!show().includes('btn-review-restore'));
});
