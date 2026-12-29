// Load the independent Android asset with a local, offline bridge.
const test = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const vm = require('node:vm');
const source = readFileSync(join(__dirname, '../app/src/main/assets/mobile/app.js'), 'utf8');

function fixture(key, tags = []) {
  let dialog, toolbar;
  const root = {
    querySelector() { return null; },
    querySelectorAll(selector) {
      if (selector !== '[data-close-overlay]') return [];
      return [{ getAttribute: () => key, addEventListener: (_, handler) => { toolbar = handler; } }];
    },
  };
  const document = {
    getElementById: id => (id === 'overlay-root' || id === 'app') ? root : id === 'discard-edit' ? dialog : null,
    body: { dataset: {}, append(el) { dialog = el; } },
    createElement(type) {
      assert.equal(type, 'dialog');
      return {
        buttons: [{}, {}], querySelectorAll() { return this.buttons; }, setAttribute() {}, showModal() {},
        close() { this.onclose(); }, remove() { dialog = null; },
      };
    },
  };
  const pending = () => new Promise(() => {});
  const window = { KasaneriOfflineApi: { decks: pending, todoTree: pending, systemTree: pending } };
  const ctx = vm.createContext({ window, document, requestAnimationFrame() {}, console });
  vm.runInContext(source, ctx);
  const app = ctx.KasaneriMobileApp;
  const state = app.state;
  const open = () => key === 'cardEdit'
    ? app.openCardEdit({id:'a', title:'卡', kind:'cloze', content:'原文', answer:'答案', tags})
    : app.openCreateSheet({zone:'todo'});
  open();
  return { state, open, toolbar: () => toolbar(), back: window.__kasaneriHandleBack, prompt: () => dialog };
}

for (const key of ['cardEdit', 'createSheet']) {
  for (const path of ['toolbar', 'back']) test(key + ' ' + path + ' only discards on confirmation', () => {
    const f = fixture(key), draft = f.state[key];
    const before = draft.content;
    draft.content = '输入中的中文';
    f[path]();
    assert.equal(f.state[key], draft);
    assert.match(f.prompt().innerHTML, /放弃未保存的修改？.*>确认<.*autofocus>取消</);
    f.prompt().buttons[1].onclick();
    assert.equal(f.state[key].content, '输入中的中文');
    f[path]();
    assert.equal(f.back(), true);
    assert.equal(f.prompt(), null);
    assert.equal(f.state[key], draft);
    draft.content = before;
    f[path]();
    assert.equal(f.state[key], null);
    f.open();
    f.state[key][key === 'cardEdit' ? 'tagsText' : 'kind'] = 'changed';
    f[path]();
    f.prompt().buttons[0].onclick();
    assert.equal(f.state[key], null);
  });
  test(key + ' blocks back while saving and rejects stale confirmations', () => {
    const f = fixture(key), draft = f.state[key];
    draft.answer = '新答案';
    draft.saving = true;
    assert.equal(f.back(), true);
    f.toolbar();
    assert.equal(f.state[key], draft);
    assert.ok(!f.prompt());
    draft.saving = false;
    f.state.busy = true;
    f.back();
    assert.ok(!f.prompt());
    f.state.busy = false;
    f.back();
    const prompt = f.prompt();
    f.open();
    const newer = f.state[key];
    prompt.buttons[0].onclick();
    assert.equal(f.state[key], newer);
  });
}

test('编辑只去掉难记标签的显示次数，保留普通标签的数字后缀', () => {
  const f = fixture('cardEdit', [
    { raw: 'leech', label: 'leech(3)' },
    { raw: '章节(1)', label: '章节(1)' },
    { raw: 'leech(2)', label: 'leech(2)' },
  ]);
  assert.equal(f.state.cardEdit.tagsText, 'leech 章节(1) leech(2)');
});
