const test = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const vm = require('node:vm');
const source = readFileSync(join(__dirname, '../app/src/main/assets/mobile/offline-engine.js'), 'utf8');
const app = readFileSync(join(__dirname, '../app/src/main/assets/mobile/app.js'), 'utf8');

function selection(key = 'cardEdit') {
  const pending = () => new Promise(() => {});
  const tokens = [], messages = [], released = [];
  const window = {
    KasaneriOfflineApi: { decks: pending, todoTree: pending, systemTree: pending },
    CardImages: { pick: token => tokens.push(token), releaseDraft: token => released.push(token) },
  };
  let dialog;
  const document = {
    getElementById: id => id === 'discard-edit' ? dialog : null,
    body: { dataset: {}, append(el) { dialog = el; } },
    createElement() {
      return {
        buttons: [{}, {}], querySelectorAll() { return this.buttons; }, setAttribute() {}, showModal() {},
        close() { this.onclose(); }, remove() { dialog = null; },
      };
    },
  };
  let clock = 1000;
  const ctx = vm.createContext({ window, document, requestAnimationFrame() {}, console, Event });
  vm.runInContext(app, ctx);
  const appApi = ctx.KasaneriMobileApp;
  appApi.uiHooks.showToast = text => messages.push(text);
  ctx.Date = { now: () => ++clock };
  const state = appApi.state;
  const prior = '![[asset:' + 'a'.repeat(64) + ']]';
  const draft = state[key] = { card: {id: 'example', kind: 'cloze'}, content: prior, answer: '选中答案' };
  appApi.rememberDraft(draft);
  appApi.uiHooks.render = appApi.uiHooks.renderOverlays = () => {};
  const field = {
    value: draft.answer, isConnected: true, selectionStart: 0, selectionEnd: 2, edits: 0,
    focus() {},
    setRangeText(text, start, end) { this.value = this.value.slice(0, start) + text + this.value.slice(end); },
    dispatchEvent(event) {
      assert.equal(event.type, 'input');
      this.edits++;
      draft.answer = this.value;
    },
  };
  // 走页面实际绑定的回形针，防止新建页误取 cardEdit。
  const clips = [];
  const get = document.getElementById;
  document.getElementById = id => id === 'format-bar' ? { querySelector: () => ({}) } : get(id);
  document.querySelector = () => ({ before: clip => clips.push(clip) });
  field.addEventListener = () => {};
  appApi.bindMarkdownTools({ addEventListener() {} }, field, draft);
  assert.equal(clips.length, 2);
  return { state, draft, field, prior, messages, released,
    close(leave) {
      appApi.closeDraft(key);
      dialog?.buttons[leave ? 0 : 1].onclick();
    },
    save(success) {
      window.KasaneriOfflineApi.saveCard = async () => {
        if (!success) throw Error('保存失败');
        return { card: draft.card };
      };
      return appApi.saveCardEdit();
    },
    async create(success) {
      ctx.fetch = async () => ({ ok: success, json: async () => ({}) });
      appApi.uiHooks.loadDecks = async () => {};
      return appApi.submitCreateSheet('plain');
    },
    pick() { clips[1].onclick(); return tokens.at(-1); },
    reply: window.cardImageResult };
}

test('附件被拒读或取消后原件引用与答案不变，重选成功只插入一次', () => {
  const f = selection(), id = 'b'.repeat(64);
  const failed = f.pick();
  f.reply(failed, 'error', '旧文件');
  assert.match(f.messages.at(-1), /无法添加附件/);
  f.reply(f.pick(), 'cancel');
  const next = f.pick();
  f.reply(failed, id, '迟到文件');
  assert.equal(f.field.edits, 0);
  assert.equal(f.field.value, '选中答案');
  assert.equal(f.draft.content, f.prior);
  const name = "测 试+!~'()%.pdf";
  f.reply(next, id, name);
  f.reply(next, id, name);
  assert.equal(f.field.edits, 1);
  assert.deepEqual(f.released, []);
  f.close(false);
  assert.deepEqual(f.released, []);
  assert.equal(f.state.cardEdit, f.draft);
  f.close(true);
  assert.equal(f.state.cardEdit, null);
  assert.deepEqual(f.released, [next]);
  assert.equal(f.draft.answer, '![[asset:' + id + '|ir-name=' + encodeURIComponent(name) + ']]答案');
  assert.equal(f.draft.content, f.prior);
});

test('保存失败保留手选附件，成功后释放本次编辑的所有临时引用', async () => {
  const f = selection(), first = f.pick();
  f.reply(first, 'b'.repeat(64), '附件一');
  f.field.selectionStart = f.field.selectionEnd = f.field.value.length;
  const second = f.pick();
  f.reply(second, 'c'.repeat(64), '附件二');
  await f.save(false);
  assert.equal(f.messages.at(-1), '保存失败');
  assert.deepEqual(f.released, []);
  assert.equal(f.state.cardEdit, f.draft);
  const beforeSave = f.messages.length;
  await f.save(true);
  assert.equal(f.messages.length, beforeSave, '编辑保存成功不弹提示');
  assert.equal(f.state.cardEdit, null);
  assert.deepEqual(f.released, [first, second]);
});

test('附件选择期间切卡、离开编辑页或修改答案不覆盖草稿', () => {
  for (const change of ['switch', 'detach', 'edit']) {
    const f = selection(), token = f.pick();
    if (change === 'switch') f.state.cardEdit = { ...f.draft };
    if (change === 'detach') f.field.isConnected = false;
    if (change === 'edit') f.field.value = '修改后的答案';
    f.reply(token, 'b'.repeat(64), '资料.pdf');
    assert.equal(f.field.edits, 0);
    assert.equal(f.field.value, change === 'edit' ? '修改后的答案' : '选中答案');
    assert.equal(f.state.cardEdit.content, f.prior);
    assert.match(f.messages.at(-1), /未插入附件/);
    assert.deepEqual(f.released, [token]);
  }
});

test('新建检测卡选择附件使用当前草稿，保存失败可重试，成功后释放临时文件', async () => {
  const f = selection('createSheet');
  Object.assign(f.draft, { zone: 'review', kind: 'cloze' });
  const token = f.pick();
  f.reply(token, 'c'.repeat(64), 'a.pdf');
  assert.equal(f.draft.answer, '![[asset:' + 'c'.repeat(64) + '|ir-name=a.pdf]]答案');
  assert.equal(f.draft.content, f.prior);
  await f.create(false);
  assert.equal(f.state.createSheet, f.draft);
  assert.deepEqual(f.released, []);
  await f.create(true);
  assert.equal(f.state.createSheet, null);
  assert.deepEqual(f.released, [token]);
});

test('新建时取消或拒读不改草稿，取消放弃保留附件，确认放弃释放附件', () => {
  const f = selection('createSheet');
  for (const result of ['error', 'cancel']) f.reply(f.pick(), result);
  assert.equal(f.draft.answer, '选中答案');
  assert.equal(f.draft.content, f.prior);
  const token = f.pick();
  f.reply(token, 'b'.repeat(64), 'a.wav');
  f.close(false);
  assert.equal(f.state.createSheet, f.draft);
  assert.deepEqual(f.released, []);
  f.close(true);
  assert.equal(f.state.createSheet, null);
  assert.deepEqual(f.released, [token]);
});

test('选择附件后更换新建草稿，旧回调不能改写新卡', () => {
  const f = selection('createSheet'), token = f.pick();
  f.state.createSheet = { ...f.draft };
  f.reply(token, 'd'.repeat(64), 'a.png');
  assert.equal(f.field.edits, 0);
  assert.equal(f.state.createSheet.answer, '选中答案');
  assert.deepEqual(f.released, [token]);
});

test('同一附件语法按本地内容渲染，文件名只作为文字，遮挡标记不泄露原图', async () => {
  const ids = ['a','b','c','d'].map(c => c.repeat(64));
  const window = {
    fetch: () => { throw Error('offline'); },
    KasaneriNative: { loadSnapshot: () => '{"cards":[],"priorityScale":"ascending-v1"}', saveSnapshot() {} },
    CardImages: { kind: id => ['image','audio','video','file'][ids.indexOf(id)] ?? 'missing' },
  };
  vm.runInNewContext(source, { window, document: { body: { dataset: {} } }, Response, URL, URLSearchParams,
    TextEncoder, TextDecoder, setTimeout, clearTimeout, crypto: globalThis.crypto });
  const token = (id, name) => '![[asset:' + id + '|ir-name=' + encodeURIComponent(name) + ']]';
  const front = ids.map(id => token(id, '资料 <img src=x>.pdf')).join('\n');
  const answer = '![[asset:' + ids[0] + '|ir-mask=rect_v1]]\n' + token('e'.repeat(64), '待补.pdf');
  const {contentHtml,answerHtml} = await window.KasaneriOfflineApi.renderMd(front, answer);
  for (const tag of ['img','audio','video']) assert.match(contentHtml, new RegExp('<' + tag + ' '));
  assert.equal(contentHtml.match(/controls=/g).length, 2);
  assert.match(contentHtml, /文件 · 资料 &lt;img src=x&gt;.pdf/);
  assert.doesNotMatch(answerHtml, /<img /);
  assert.match(answerHtml, /data-asset-mask="rect_v1"/);
  assert.match(answerHtml, /本机缺少附件 · 待补.pdf/);
});

test('离线渲染支持 \\(...\\)、\\[...\\]、$$...$$ 与 $...$ 公式分隔符', async () => {
  const window = {
    fetch: () => { throw Error('offline'); },
    KasaneriNative: { loadSnapshot: () => '{"cards":[],"priorityScale":"ascending-v1"}', saveSnapshot() {} },
  };
  vm.runInNewContext(source, { window, document: { body: { dataset: {} } }, Response, URL, URLSearchParams,
    TextEncoder, TextDecoder, setTimeout, clearTimeout, crypto: globalThis.crypto });
  const { contentHtml, answerHtml } = await window.KasaneriOfflineApi.renderMd(
    '行内 \\(a^2+b^2=c^2\\) 与 $x+y$',
    '块 \\[\\frac{1}{2}\\] 与 $$z^2$$',
  );
  for (const html of [contentHtml, answerHtml]) {
    assert.match(html, /class="katex"/);
    assert.doesNotMatch(html, /\\\(|\\\)|\\\[|\\\]/);
  }
  assert.match(contentHtml, /<span class="katex"><span class="katex-mathml">/);
  assert.doesNotMatch(contentHtml, /katex-display/);
  assert.match(answerHtml, /katex-display/);
});
