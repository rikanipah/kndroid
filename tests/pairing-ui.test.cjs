const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const vm = require('node:vm');

const source = readFileSync(join(__dirname, '../app/src/main/assets/mobile/app.js'), 'utf8');
function openPage() {
  const root = { querySelectorAll: () => [], querySelector: () => null, innerHTML: '' };
  const document = { getElementById: id => ['app','overlay-root'].includes(id) ? root : null, body: { dataset: {} } };
  const pending = () => new Promise(() => {});
  const window = { KasaneriOfflineApi: { decks: pending, todoTree: pending, systemTree: pending } };
  const ctx = vm.createContext({ window, document, requestAnimationFrame() {}, console, CSS: { supports: () => true } });
  vm.runInContext(source, ctx);
  const app = ctx.KasaneriMobileApp;
  app.uiHooks.showToast = () => {};
  app.uiHooks.renderOverlays = () => {};
  return { root, ctx: Object.assign(ctx, app), state: app.state };
}

// 测试夹具必须包含活动库，否则「前往确认」无法定位活动库并打开强制同步页。
function syncFixture(extra = {}) {
  return {
    pairingId: '00000000-1234-1234-1234-0123456789ab',
    deviceId: 'android-12345678',
    deviceName: '手机',
    port: 38641,
    peers: [],
    shares: [],
    restoreBlocked: false,
    ...extra,
  };
}
function activeLibraryFixture() {
  return { activeId: 'lib-active', items: [{ id: 'lib-active', name: '活动库', path: '/data/test' }] };
}
function bindClicks(ctx, root) {
  const clicks = {};
  root.querySelector = selector => ({ addEventListener(type, fn) {
    if (type === 'click') clicks[selector] = fn;
  }});
  ctx.bindSyncEvents();
  return clicks;
}

test('同步管理统一显示设备标识：旧配置取配对 ID，新配置只显示一次，无配对 ID 回落原同步 ID', () => {
  const {ctx, state} = openPage();
  const pairingId = '00000000-1234-1234-1234-0123456789ab';
  state.sync = { pairingId, deviceId: 'android-12345678', peers: [], deviceName: '手机', port: 38641 };
  const old = ctx.renderSyncScreen();
  // 对齐桌面同步管理：只保留「设备标识」一行；旧配置以配对 ID 为准，不再单列「配对 ID / 原同步 ID」。
  assert.ok(old.includes('设备标识') && old.includes(pairingId));
  assert.match(old, /id="btn-sync-copy-self-id">00000000-1234-1234-1234-0123456789ab<\/button>/);
  assert.ok(!old.includes('android-12345678'));
  assert.ok(!old.includes('原同步 ID') && !old.includes('配对 ID'));
  state.sync.deviceId = pairingId;
  const fresh = ctx.renderSyncScreen();
  assert.equal(fresh.split('btn-sync-copy-self-id').length - 1, 1);
  assert.equal(fresh.split(`id="btn-sync-copy-self-id">${pairingId}<`).length - 1, 1);
  delete state.sync.pairingId;
  state.sync.deviceId = 'android-12345678';
  const preview = ctx.renderSyncScreen();
  assert.match(preview, /id="btn-sync-copy-self-id">android-12345678<\/button>/);
  assert.ok(!preview.includes('配对 ID'));
});

test('回溯仅在同步受阻且有原生入口时显示，草稿与文件选择阻止确认', () => {
  const {ctx, state, root} = openPage();
  state.sync = syncFixture({restoreBlocked: true});
  state.libraries = activeLibraryFixture();
  state.screen = 'sync';
  const shown = () => ctx.renderSyncScreen().includes('btn-review-restore');
  assert.equal(shown(), false);
  let requests = 0;
  ctx.window.KasaneriRecovery = {request() { requests++; }};
  state.sync.restoreBlocked = false;
  assert.equal(shown(), false);
  state.sync.restoreBlocked = true;
  assert.equal(shown(), true);
  assert.match(ctx.renderSyncScreen(), /id="btn-review-restore"[^>]*>前往确认</);
  const ready = ctx.window.__kasaneriRecoveryReady;
  assert.equal(ready(), true);
  for (const key of ['cardEdit','createSheet','memorySheet','renameSheet','childSheet','busy',
    'syncFullConfirm','syncNewPeerAddr','syncNewPeerName']) {
    const prior = state[key];
    state[key] = true;
    assert.equal(ready(), false, key);
    state[key] = prior;
  }
  ctx.runtime.pendingAttachment = {};
  assert.equal(ready(), false);
  ctx.runtime.pendingAttachment = null;
  state.screen = 'decks';
  assert.equal(ready(), false);
  state.screen = 'sync';
  assert.equal(ready(), true);
  assert.equal(requests, 0);
  const clicks = bindClicks(ctx, root);
  state.cardEdit = {content: '未保存'};
  clicks['#btn-review-restore']();
  assert.equal(requests, 0);
  assert.equal(state.syncModal, null);
  state.cardEdit = null;
  clicks['#btn-review-restore']();
  assert.equal(requests, 0);
  // 设备请求只做提醒：打开活动库 editLib tab='force'，不触发原生核对，也不覆盖。
  assert.equal(state.syncModal?.type, 'editLib');
  assert.equal(state.syncModal?.tab, 'force');
  assert.equal(state.syncModal?.libraryId, state.libraries.activeId);
  assert.match(ctx.renderSyncScreen(), /id="btn-review-restore-adv"[^>]*>以对端为准</);
  clicks['#btn-review-restore-adv']();
  assert.equal(requests, 1);
});

test('接收邀请和确认回溯分开，首次共享也能核对快照', async () => {
  const {ctx, state, root} = openPage();
  state.screen = 'sync';
  state.sync = syncFixture();
  state.libraries = activeLibraryFixture();
  const show = () => ctx.renderSyncScreen();
  let restored = 0;
  ctx.window.KasaneriRecovery = {request() { restored++; }};
  // 对齐桌面同步管理：没有强制覆盖请求时不出现回溯按钮；首次共享（sharedRestore）也不会触发强制覆盖。
  assert.ok(!show().includes('btn-review-restore'));
  state.sync.sharedRestore = true;
  assert.ok(!show().includes('btn-review-restore'));
  state.sync.sharedRestore = false;
  // 接收共享邀请走设备请求面板的接受/拒绝，与回溯入口分开。
  state.sync.shares = [{direction: 'in', status: 'pending', inviteId: 'inv-1', sharedId: 'lib-9', name: '共享库', targetId: 'peer-1'}];
  const invited = show();
  assert.ok(invited.includes('请求共享资料库') && invited.includes('共享库'));
  assert.match(invited, /data-share-accept="inv-1"/);
  assert.match(invited, /data-share-reject="inv-1"/);
  assert.ok(!invited.includes('btn-review-restore'));
  // 对端发起强制同步时只提醒「前往确认」；打开活动库强制同步页后才由「以对端为准」触发原生核对。
  state.sync.shares = [];
  state.sync.restoreBlocked = true;
  const blocked = show();
  assert.ok(blocked.includes('待确认强制同步'));
  assert.match(blocked, /id="btn-review-restore"[^>]*>前往确认</);
  assert.ok(!blocked.includes('btn-review-restore-adv'));
  const clicks = bindClicks(ctx, root);
  state.cardEdit = {content: '未保存'};
  clicks['#btn-review-restore']();
  assert.equal(restored, 0);
  assert.equal(state.syncModal, null);
  state.cardEdit = null;
  clicks['#btn-review-restore']();
  assert.equal(state.syncModal?.type, 'editLib');
  assert.equal(state.syncModal?.tab, 'force');
  assert.equal(state.syncModal?.libraryId, state.libraries.activeId);
  assert.equal(restored, 0);
  // 强制同步页的「以对端为准」先关闭对话并触发原生核对，仍受草稿保护。
  state.cardEdit = {content: '未保存'};
  clicks['#btn-review-restore-adv']();
  assert.equal(restored, 0);
  assert.equal(state.syncModal, null);
  state.cardEdit = null;
  clicks['#btn-review-restore']();
  clicks['#btn-review-restore-adv']();
  assert.equal(state.syncModal, null);
  assert.equal(restored, 1);
  state.sync.restoreBlocked = false;
  assert.ok(!show().includes('btn-review-restore'));
});

test('手输地址被类别校验拒绝时，弹窗保留地址和原因且不登记设备', async () => {
  const { ctx, state, root } = openPage();
  state.screen = 'sync';
  state.libraries = activeLibraryFixture();
  state.sync = syncFixture({ port: 38643, defaultPort: 38643 });
  const reason = '测试版与正式版不能配对或同步，请确认两端为同类应用并已更新。';
  const address = '192.168.1.5:38641';
  state.syncModal = { type: 'editPeer', index: null, tab: 0, name: 'PC', deviceId: '11111111-1234-1234-1234-0123456789ab', addresses: [], newAddr: address };
  ctx.window.KasaneriOfflineApi.syncConfig = async () => ({ error: reason });
  bindClicks(ctx, root)['#btn-sync-peer-save']();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(state.syncModal.error, reason);
  assert.equal(state.syncModal.addresses[0], address);
  assert.equal(state.sync.peers.length, 0);
  assert.match(ctx.renderSyncScreen(), /id="sync-peer-error"[^>]*role="alert"[^>]*>测试版与正式版不能配对或同步/);
});
