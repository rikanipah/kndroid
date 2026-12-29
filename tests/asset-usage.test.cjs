const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const source = require('node:fs').readFileSync(require('node:path').join(__dirname, '../app/src/main/assets/mobile/app.js'), 'utf8');

function open(independent, pending) {
  const dialogs = [], calls = [];
  const noopEl = () => ({ textContent: '', hidden: true, classList: { add() {}, remove() {} }, appendChild() {}, addEventListener() {}, querySelector: () => null, querySelectorAll: () => [] });
  const pendingPromise = () => new Promise(() => {});
  const window = { KasaneriOfflineApi: { decks: pendingPromise, todoTree: pendingPromise, systemTree: pendingPromise } };
  const document = { getElementById: () => noopEl(), body: { dataset: {} }, createElement: () => noopEl() };
  const ctx = vm.createContext({ window, document, requestAnimationFrame() {}, console });
  vm.runInContext(source, ctx);
  const app = ctx.KasaneriMobileApp;
  app.uiHooks.libraryAdmin = (action, id) => {
    calls.push([action, id]);
    return { live: 2, trashOnly: 1, originals: 1, cached: 1, missing: ['a'.repeat(64)], bytes: 1024, independent, pending };
  };
  app.uiHooks.libraryDialog = (html) => {
    const controls = {};
    const dialog = { html, close() { this.closed = true; }, querySelectorAll() { return []; }, querySelector(selector) {
      if (selector === '[data-retry]' && !html.includes('data-retry')) return null;
      return controls[selector] ||= { addEventListener(type, fn) { this[type] = fn; } };
    }};
    dialogs.push(dialog);
    return dialog;
  };
  app.libraryAssets({ id: 'lib', name: 'QA' });
  return { dialogs, calls };
}

test('附件管理展示缺失 ID 和占用，绑定库或无任务时隐藏重试', () => {
  for (const [independent, pending] of [[false, 1], [true, 0]]) {
    const { dialogs: [dlg], calls } = open(independent, pending);
    assert.match(dlg.html, /1.0 KiB/);
    assert.equal(dlg.querySelector('pre').textContent, 'a'.repeat(64));
    assert.equal(dlg.querySelector('[data-retry]'), null);
    assert.deepEqual(calls, [['assetUsage', 'lib']]);
  }
});

test('取消不清理，二次确认后仅重试当前库', () => {
  const { dialogs, calls } = open(true, 1);
  const retry = dialogs[0].querySelector('[data-retry]');
  retry.click();
  dialogs[1].querySelector('.btn-flat').onclick();
  assert.equal(calls.length, 1);
  retry.click();
  dialogs[2].querySelector('.lib-create-btn').onclick();
  assert.deepEqual(calls, [['assetUsage', 'lib'], ['assetRetry', 'lib']]);
  assert.ok(dialogs[0].closed);
});
