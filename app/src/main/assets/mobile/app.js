// 本文件由 mobile/build-app.mjs 按 src/ 模块顺序拼接生成，修改请改 src/ 下的源文件。

// 手机端图标：取自桌面端 src/ui/primitives/icons.ts 的 Lucide 同一套，统一 24 网格描边
const MOBILE_ICONS = {
  menu: '<path d="M4 6h16M4 12h16M4 18h16"/>',
  'relation-tree':
    '<circle cx="12" cy="5" r="2.75"/><path d="M12 8v3.5M5 16v-2.5a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2V16"/><circle cx="5" cy="19" r="2.75"/><circle cx="19" cy="19" r="2.75"/>',
  plus: '<path d="M5 12h14M12 5v14"/>',
  'corner-up-left': '<path d="m9 14-5-5 5-5"/><path d="M20 20v-7a4 4 0 0 0-4-4H4"/>',
  x: '<path d="M18 6 6 18"/><path d="m6 6 12 12"/>',
  'chevrons-in': '<path d="m7 3 5 5 5-5M7 21l5-5 5 5"/>',
  'more-vertical':
    '<circle cx="12" cy="5" r="1"/><circle cx="12" cy="12" r="1"/><circle cx="12" cy="19" r="1"/>',
  pencil:
    '<path d="M21.174 6.812a1 1 0 0 0-3.986-3.987L3.842 16.174a2 2 0 0 0-.5.83l-1.321 4.352a.5.5 0 0 0 .623.622l4.353-1.32a2 2 0 0 0 .83-.497z"/><path d="m15 5 4 4"/>',
  layers:
    '<path d="m12.83 2.18a2 2 0 0 0-1.66 0L2.6 6.08a1 1 0 0 0 0 1.83l8.58 3.91a2 2 0 0 0 1.66 0l8.58-3.9a1 1 0 0 0 0-1.83Z"/><path d="m22 17.65-9.17 4.16a2 2 0 0 1-1.66 0L2 17.65"/><path d="m22 12.65-9.17 4.16a2 2 0 0 1-1.66 0L2 12.65"/>',
  undo: '<path d="M9 14 4 9l5-5"/><path d="M4 9h10.5a5.5 5.5 0 0 1 0 11H11"/>',
};

/** 取一个 24 网格的描边图标；name 不在表里时返回空串，调用方可回落到文字。 */
function svgIcon(name, size = 18) {
  const body = MOBILE_ICONS[name];
  if (!body) return '';
  return `<svg viewBox="0 0 24 24" width="${size}" height="${size}" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${body}</svg>`;
}

// 手机端共享状态、DOM 句柄与通用展示辅助

const appEl = document.getElementById('app');
const overlayRoot = document.getElementById('overlay-root');
const toastEl = document.getElementById('toast');
// 安卓离线引擎在 app.js 之前就把 env 写好了，这里读到的是最终值
const ANDROID_APP = document.body.dataset.env === 'android';

/** 通知原生侧状态栏 / 导航栏跟随主题；预览环境没有桥，静默跳过。 */
function syncSystemBars() {
  const theme = document.body.dataset.theme === 'dark' ? 'dark' : 'light';
  try {
    window.KasaneriNative?.setTheme?.(theme);
  } catch {
    // 预览环境无原生桥
  }
}

let toastTimer = null;
/** 提示条：默认 2.2 秒；带动作时留 6 秒并渲染一个按钮。 */
function showToast(msg, options = {}) {
  const { actionLabel = '', onAction = null, duration = 0 } = options;
  clearTimeout(toastTimer);
  toastEl.textContent = '';
  const text = document.createElement('span');
  text.className = 'toast-text';
  text.textContent = msg;
  toastEl.appendChild(text);
  if (actionLabel && onAction) {
    toastEl.classList.add('has-action');
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'toast-action';
    btn.textContent = actionLabel;
    btn.addEventListener('click', () => {
      clearTimeout(toastTimer);
      toastEl.hidden = true;
      onAction();
    });
    toastEl.appendChild(btn);
  } else {
    toastEl.classList.remove('has-action');
  }
  toastEl.hidden = false;
  toastTimer = setTimeout(() => { toastEl.hidden = true; }, duration || (actionLabel ? 6000 : 2200));
}

const state = {
  screen: 'decks', // 'todo' | 'todo-study' | 'decks' | 'overview' | 'browse' | 'review' | 'system' | 'sync'
  deckData: { totals: { new: 0, learning: 0, review: 0, total: 0 }, decks: [] },
  collapsedDecks: new Set(),

  // 待办区（Todo）状态
  todoData: { totals: { due: 0, total: 0, folders: 0 }, folders: [], cards: [] },
  collapsedTodoFolders: new Set(),
  todoSnapshot: null,
  todoFolderId: '__all__',
  selectedTodoId: null,
  selectedSystemId: null,
  systemRowLimit: 300,
  librarySheetOpen: false,
  libraries: { activeId: '', items: [] },
  todoRowLimit: 300,
  zoneMenuOpen: false,

  // 体系区（System）状态
  systemData: { totals: { folders: 0, cards: 0 }, containers: [], cards: [] },
  collapsedSystemFolders: new Set(),

  selectedDeckId: '__all__',
  selectedDeckTitle: '全部牌组',

  // AnkiDroid CardBrowser 状态
  browseDeckId: '__all__',
  browseReturnScreen: 'decks',
  browseCards: [],
  browseSearchOpen: false,
  browseQuery: '',
  browseCol1: 'title',
  browseCol2: 'due',
  browseSort: 'default',
  browseFilter: 'all',
  browsePopup: null, // null | 'deck' | 'col1' | 'col2' | 'sort' | 'filter'

  // 同步设置页状态
  sync: null,
  syncFullConfirm: false,
  syncNewPeerName: '',
  syncNewPeerAddr: '',

  // Reviewer 状态
  snapshot: null,
  answerShown: false,
  busy: false,

  // 浮层
  drawerOpen: false,
  overflowOpen: false,
  viewOverflowOpen: false,
  editOverflowOpen: false,
  memorySheet: null,
  againSheet: null,
  createSheet: null,
  zoneNodeMenu: null,
  renameSheet: null,
  revealNodeId: null,
  childSheet: null,
  removeSheet: null,
  cardView: null,
  cardNodeMenu: null,
  cardEdit: null,
};

function esc(str) {
  return String(str ?? '')
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;');
}

function kindLabel(kind) {
  if (kind === 'topic') return '主题';
  if (kind === 'material') return '提取';
  return '检测';
}

function ankiCounts(c) {
  return `
    <span class="anki-counts">
      <span class="${c.new ? 'c-new' : 'c-zero'}">${c.new}</span>
      <span class="${c.learning ? 'c-learn' : 'c-zero'}">${c.learning}</span>
      <span class="${c.review ? 'c-rev' : 'c-zero'}">${c.review}</span>
    </span>
  `;
}

// 编辑页工具只改当前字段，不重绘整页，保留输入法焦点和光标。
function bindMarkdownTools(body, answer) {
  const bar = document.getElementById('format-bar');
  if (!body || !bar) return;
  const key = 'kasaneri.markdown-tools';
  let custom = [];
  try {
    const saved = JSON.parse(localStorage.getItem(key));
    if (Array.isArray(saved)) custom = saved.filter(item =>
      Array.isArray(item) && item.length === 3 && item.every(s => typeof s === 'string')).slice(0, 12);
  } catch {}
  const row = bar.querySelector('.format-buttons');
  const choices = bar.querySelector('.format-options');
  const fields = [body, answer].filter(Boolean);
  let current = state.cardEdit.activeField === 'answer' && answer ? answer : body;
  const builtins = [
    ['bold','粗体','<b>B</b>','**','**'], ['italic','斜体','<i>I</i>','*','*'],
    ['strike','删除线','<s>S</s>','~~','~~'], ['heading','标题','H'],
    ['list','列表与引用','☷'], ['code','行内代码','&lt;/&gt;','`','`'],
    ['math','公式','∑','$','$'], ['rule','分隔线','―']
  ];
  function refresh() {
    row.innerHTML = builtins.map(([id,name,icon]) =>
      '<button type="button" data-format="'+id+'" aria-label="'+name+'" title="'+name+'">'+icon+'</button>').join('') +
      custom.map(([label],i) => '<button type="button" data-custom="'+i+'" title="长按编辑">'+esc(label)+'</button>').join('') +
      '<button type="button" data-format="add" aria-label="自定义按钮">'+svgIcon('plus',18)+'</button>';
  }
  function hide() { choices.hidden = true; choices.replaceChildren(); }
  function target() {
    if (current.hidden) current = fields.find(field => !field.hidden) || body;
    return current;
  }
  function insert(prefix, suffix, line = false) {
    hide();
    const field = target();
    if (field.hidden) return;
    const value = field.value;
    let a = field.selectionStart, b = field.selectionEnd;
    const empty = a === b;
    let text, caret;
    if (line) {
      a = a ? value.lastIndexOf('\n', a - 1) + 1 : 0;
      const end = value.indexOf('\n', b > a && value[b-1] === '\n' ? b-1 : b);
      b = end === -1 ? value.length : end;
      const lines = value.slice(a,b).split('\n');
      const off = prefix && lines.every(s => s.startsWith(prefix));
      text = lines.map(s => (off ? '' : prefix) + s.replace(/^(?:#{1,6} |- \[[ xX]\] |[-*+] |\d+\. |> )/, '')).join('\n');
      caret = Math.max(a, field.selectionStart + text.length - (b-a));
    } else {
      text = prefix + value.slice(a,b) + suffix;
      caret = a + prefix.length;
    }
    field.focus({preventScroll:true});
    field.setSelectionRange(a,b);
    if (!document.execCommand('insertText',false,text)) {
      field.setRangeText(text,a,b,'end');
      field.dispatchEvent(new Event('input',{bubbles:true}));
    }
    field.setSelectionRange(empty ? caret : a, empty ? caret : a + text.length);
  }
  function selectOptions(type, items) {
    if (!choices.hidden && choices.dataset.type === type) return hide();
    choices.dataset.type = type;
    choices.replaceChildren();
    for (const [name,prefix,suffix,line] of items) {
      const button = document.createElement('button');
      button.type = 'button';
      button.textContent = name;
      button.onclick = () => insert(prefix,suffix,line);
      choices.append(button);
    }
    choices.hidden = false;
  }
  function customize(index) {
    hide();
    if (index < 0 && custom.length >= 12) return showToast('最多 12 个按钮，长按已有按钮可修改');
    const dialog = document.createElement('dialog');
    dialog.id = 'format-dialog';
    dialog.innerHTML = '<form><strong>自定义格式按钮</strong>' +
      ['按钮名称','选区前','选区后'].map((label,i) =>
        '<label>'+label+'<input class="text-input" maxlength="'+(i ? 120 : 8)+'"></label>').join('') +
      '<div>'+(index >= 0 ? '<button type="button" data-remove>移除</button>' : '')+
      '<button type="button" data-cancel>取消</button><button type="submit">保存</button></div></form>';
    const inputs = [...dialog.querySelectorAll('input')];
    inputs.forEach((input,i) => input.value = custom[index]?.[i] || '');
    function save(next) {
      try { localStorage.setItem(key, JSON.stringify(next)); }
      catch { return showToast('无法保存工具栏设置'); }
      custom = next;
      refresh();
      dialog.close();
      row.scrollLeft = row.scrollWidth;
    }
    dialog.querySelector('[data-cancel]').onclick = () => dialog.close();
    dialog.querySelector('[data-remove]')?.addEventListener('click', () => save(custom.filter((_,i) => i !== index)));
    dialog.querySelector('form').onsubmit = event => {
      event.preventDefault();
      const item = inputs.map(input => input.value);
      item[0] = item[0].trim();
      if (!item[0] || !(item[1] || item[2])) {
        const invalid = !item[0] ? inputs[0] : inputs[1];
        invalid.setCustomValidity('请填写名称和至少一侧标记');
        invalid.reportValidity();
        return;
      }
      const next = custom.slice();
      next[index < 0 ? next.length : index] = item;
      save(next);
    };
    dialog.oninput = () => inputs.forEach(input => input.setCustomValidity(''));
    dialog.onclose = () => dialog.remove();
    overlayRoot.append(dialog);
    dialog.showModal();
  }
  for (const field of fields) {
    field.addEventListener('focus', () => { current = field; bar.hidden = false; });
    field.addEventListener('input', hide);
    const button = document.querySelector('[aria-controls="'+field.id+'"]');
    if (window.CardImages?.pick) {
      const clip = document.createElement('button');
      clip.type = 'button';
      clip.className = 'image-picker';
      clip.setAttribute('aria-label', field === body ? '正文添加附件' : '答案添加附件');
      clip.innerHTML = '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"><path d="M21 11 12 20a6 6 0 0 1-8.5-8.5L13 2a4 4 0 0 1 5.7 5.7L9 17.4a2 2 0 0 1-2.8-2.8L15 5.8"/></svg>';
      clip.onclick = () => chooseAttachment(field, button);
      button.before(clip);
    }
    button.onclick = () => {
      hide();
      field.hidden = !field.hidden;
      button.setAttribute('aria-expanded',String(!field.hidden));
      bar.hidden = fields.every(f => f.hidden);
    };
  }
  for (const id of ['edit-title','edit-tags']) {
    document.getElementById(id)?.addEventListener('focus', () => { hide(); bar.hidden = true; });
  }
  bar.onmousedown = e => e.preventDefault();
  let timer, held;
  function cancel() { clearTimeout(timer); }
  row.onpointerdown = e => {
    held = null;
    const btn = e.target.closest('[data-custom],[data-format="math"]');
    if (!btn) return;
    timer = setTimeout(() => {
      held = btn;
      if (btn.dataset.custom != null) customize(Number(btn.dataset.custom));
      else selectOptions('math',[['行内公式','$','$'],['独立公式','\n$$\n','\n$$\n']]);
    },550);
  };
  row.onpointerup = row.onpointercancel = row.onscroll = cancel;
  row.oncontextmenu = e => e.preventDefault();
  row.onclick = e => {
    const btn = e.target.closest('button');
    if (!btn || held === btn) return;
    if (btn.dataset.custom != null) return insert(...custom[Number(btn.dataset.custom)].slice(1));
    const id = btn.dataset.format;
    if (id === 'add') return customize(-1);
    if (id === 'heading') return selectOptions(id,[['正文','', '',true], ...[1,2,3,4,5,6].map(i=>['H'+i,'#'.repeat(i)+' ','',true])]);
    if (id === 'list') return selectOptions(id,[['无序','- ','',true],['有序','1. ','',true],['引用','> ','',true],['任务','- [ ] ','',true]]);
    if (id === 'rule') return insert('\n\n---\n\n','');
    const tool = builtins.find(t=>t[0]===id);
    if (tool) insert(tool[3],tool[4]);
  };
  refresh();
}

// 选择器返回时核对草稿、字段和原始选区，避免切卡后误插入。
let pendingAttachment;
const attachmentTokens = new WeakMap();
function releaseAttachments(draft) {
  for (const token of attachmentTokens.get(draft) || []) window.CardImages?.releaseDraft?.(token);
  attachmentTokens.delete(draft);
}
function chooseAttachment(field, fold) {
  if (pendingAttachment) return showToast('正在添加附件');
  const token = String(Date.now());
  pendingAttachment = { field, fold, token, draft: state.cardEdit, value: field.value,
    start: field.selectionStart, end: field.selectionEnd };
  try { window.CardImages.pick(token); }
  catch { window.cardImageResult(token, 'error'); }
}

window.cardImageResult = (token, id, name) => {
  if (!pendingAttachment || pendingAttachment.token !== token) return;
  const { draft, field, fold, value, start, end } = pendingAttachment;
  pendingAttachment = null;
  if (id === 'cancel') return;
  if (!/^[a-f0-9]{64}$/.test(id)) return showToast('无法添加附件，请检查文件类型和大小（最多 200 MB）');
  if (state.cardEdit !== draft || !field.isConnected || field.value !== value) {
    window.CardImages?.releaseDraft?.(token);
    return showToast('编辑内容已变化，未插入附件');
  }
  if (!attachmentTokens.has(draft)) attachmentTokens.set(draft, []);
  attachmentTokens.get(draft).push(token);
  let suffix = '';
  if (name) {
    const clean = String(name || '附件').replace(/[\u0000-\u001f\u007f/\\]/g,'').trim();
    let encoded = '';
    for (const ch of clean) {
      const part = encodeURIComponent(/^[\ud800-\udfff]$/.test(ch) ? '_' : ch);
      if (encoded.length + part.length > 255) break;
      encoded += part;
    }
    suffix = '|ir-name=' + (encoded || 'file');
  }
  if (field.hidden) fold.click();
  field.focus();
  field.setRangeText('![[asset:' + id + suffix + ']]', start, end, 'end');
  field.dispatchEvent(new Event('input', { bubbles: true }));
  showToast('保存卡片后可在同步时核对附件');
};

// 手机端数据接口层：预览后端 HTTP 接口与安卓离线引擎接口的统一封装

const httpApi = {
  async req(path, opts = {}) {
    const res = await fetch(path, {
      headers: { 'Content-Type': 'application/json' },
      ...opts,
    });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(data.error || `请求失败 (${res.status})`);
    return data;
  },
  decks: () => httpApi.req('/api/decks'),
  deckCards: (deckId) => httpApi.req(`/api/decks/${encodeURIComponent(deckId)}/cards`),
  startStudy: (deckId) => httpApi.req('/api/study/start', { method: 'POST', body: JSON.stringify({ deckId }) }),
  againDependents: (payload) => httpApi.req('/api/study/again-dependents', { method: 'POST', body: JSON.stringify(payload) }),
  grade: (payload) => httpApi.req('/api/study/grade', { method: 'POST', body: JSON.stringify(payload) }),
  pauseActive: (payload) => httpApi.req('/api/study/pause', { method: 'POST', body: JSON.stringify(payload) }),
  buryActive: (payload) => httpApi.req('/api/study/bury', { method: 'POST', body: JSON.stringify(payload) }),
  setHold: (payload) => httpApi.req('/api/study/hold', { method: 'POST', body: JSON.stringify(payload) }),
  undo: (sessionId) => httpApi.req('/api/study/undo', { method: 'POST', body: JSON.stringify({ sessionId }) }),
  cardDetail: (id) => httpApi.req(`/api/cards/${encodeURIComponent(id)}`),
  saveCard: (id, payload) => httpApi.req(`/api/cards/${encodeURIComponent(id)}/save`, { method: 'POST', body: JSON.stringify(payload) }),
  setCardPaused: (id, payload) => httpApi.req(`/api/cards/${encodeURIComponent(id)}/pause`, { method: 'POST', body: JSON.stringify(payload) }),
  memoryTree: (id, branch) => httpApi.req(`/api/cards/${encodeURIComponent(id)}/memory-tree?branch=${encodeURIComponent(branch)}`),
  renderMd: (content, answer) => httpApi.req('/api/render', { method: 'POST', body: JSON.stringify({ content, answer }) }),
  syncStatus: () => httpApi.req('/api/sync/status'),
  syncConfig: (payload) => httpApi.req('/api/sync/config', { method: 'POST', body: JSON.stringify(payload) }),
  syncRun: (full = false) => httpApi.req('/api/sync/run', { method: 'POST', body: JSON.stringify({ full }) }),
  resetDemo: () => httpApi.req('/api/reset', { method: 'POST' }),
  todoTree: () => httpApi.req('/api/todo/tree'),
  startTodo: (folderId) => httpApi.req('/api/todo/start', { method: 'POST', body: JSON.stringify({ folderId }) }),
  todoAction: (payload) => httpApi.req('/api/todo/action', { method: 'POST', body: JSON.stringify(payload) }),
  todoUndo: (sessionId) => httpApi.req('/api/todo/undo', { method: 'POST', body: JSON.stringify({ sessionId }) }),
  systemTree: () => httpApi.req('/api/system/tree'),
  createCard: (payload) => httpApi.req('/api/cards/create', { method: 'POST', body: JSON.stringify(payload) }),
  removeCard: (id) => httpApi.req('/api/cards/remove', { method: 'POST', body: JSON.stringify({ id }) }),
};

const api = window.KasaneriOfflineApi || httpApi;

// 待办/体系共用的目录树行渲染与区域切换浮层

const FOLDER_ICON =
  '<svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M20 20a2 2 0 0 0 2-2V8a2 2 0 0 0-2-2h-7.9a2 2 0 0 1-1.69-.9L9.6 3.9A2 2 0 0 0 7.93 3H4a2 2 0 0 0-2 2v13a2 2 0 0 0 2 2Z"/></svg>';

/** 与桌面待办树一致的行：折叠方块 + 类型徽标 + 标题 + 计数 + 树脊线。 */
function renderTreeRow(node, depth, kids, collapsed, selected, last, ancestors) {
  const rails = [];
  for (let level = 1; level < depth; level += 1) {
    if (ancestors[level]) continue;
    rails.push(`<span class="tree-rail" style="left:${level * 20 - 7}px"></span>`);
  }
  const elbow = depth
    ? `<span class="tree-elbow${last ? ' is-last' : ''}" style="left:${depth * 20 - 7}px"></span>`
    : '';
  const toggle = kids
    ? `<button type="button" class="tree-toggle" data-toggle-node="${esc(node.id)}" aria-expanded="${!collapsed}">${collapsed ? '+' : '−'}</button>`
    : '<button type="button" class="tree-toggle" disabled></button>';
  const badge =
    node.kind === 'folder'
      ? `<span class="tree-type tree-type-folder">${FOLDER_ICON}</span>`
      : `<span class="tree-type tree-type-${esc(node.kind)}">${node.kind === 'cloze' ? 'L' : 'T'}</span>`;
  const counts =
    node.trailing !== undefined
      ? node.trailing
      : node.kind === 'folder'
        ? `<span class="folder-counts"><span>${node.total}</span></span>`
        : '';
  return `<div class="tree-row${selected ? ' is-active' : ''}" style="padding-left:${depth * 20 + 3}px"
    data-tree-node="${esc(node.id)}" data-kind="${esc(node.kind)}" data-has-kids="${kids ? '1' : '0'}">
    ${rails.join('')}${elbow}${toggle}
    <button type="button" class="tree-label" title="${esc(node.title)}">${badge}<span class="tree-name">${esc(node.title)}</span>${counts}</button>
  </div>`;
}

/** 只拼接当前页的行。需要展示页外新节点时，第二次遍历仅补到该行。 */
function treePage(children, collapsedIds, selectedId, limit) {
  const shown = [];
  let revealEnd = 0;
  const walk = (drawEnd, stop = Infinity) => {
    const stack = [{ list: children.get(null) || [], index: 0 }];
    const ancestors = [];
    let count = 0;
    while (stack.length && count < stop) {
      const depth = stack.length - 1;
      const frame = stack[depth];
      if (frame.index === frame.list.length) {
        stack.pop();
        continue;
      }
      const node = frame.list[frame.index++];
      const last = frame.index === frame.list.length;
      const kids = children.get(node.id);
      const collapsed = collapsedIds.has(node.id);
      if (count === shown.length && count < drawEnd) {
        shown.push(renderTreeRow(node, depth, !!kids?.length, collapsed, selectedId === node.id, last, ancestors));
      }
      count += 1;
      if (state.revealNodeId === node.id) revealEnd = count;
      if (kids?.length && !collapsed) {
        ancestors[depth] = last;
        stack.push({ list: kids, index: 0 });
      }
    }
    return count;
  };
  const total = walk(limit);
  if (revealEnd > shown.length) walk(revealEnd, revealEnd);
  return { shown, remaining: total - shown.length };
}

/** 区域切换浮层：三个区共用同一份。 */
function renderZoneSheet() {
  if (!state.zoneMenuOpen) return '';
  const current = state.screen === 'decks' ? 'decks' : state.screen;
  return `<div class="sheet-mask" data-sheet-close="1"></div>
    <div class="zone-switch-sheet">
      <div class="sheet-title">切换区域</div>
      <button type="button" class="sheet-item ${current === 'todo' ? 'is-active' : ''}" data-zone="todo">待办区</button>
      <button type="button" class="sheet-item ${current === 'decks' ? 'is-active' : ''}" data-zone="decks">复习区</button>
      <button type="button" class="sheet-item ${current === 'system' ? 'is-active' : ''}" data-zone="system">体系区</button>
      <button type="button" class="sheet-cancel" data-sheet-close="1">取消</button>
    </div>`;
}

/** 区域对应的折叠集合与选中字段：三区各有一份，未选中即全局视角。 */
function treeZone() {
  if (state.screen === 'system') return { collapsed: state.collapsedSystemFolders, selection: 'selectedSystemId' };
  if (state.screen === 'decks') return { collapsed: state.collapsedDecks, selection: 'selectedDeckId' };
  return { collapsed: state.collapsedTodoFolders, selection: 'selectedTodoId' };
}

/** 展开/收起一个树节点，两个区各自记在自己的折叠集合里。 */
function toggleTreeNode(id) {
  const { collapsed } = treeZone();
  if (collapsed.has(id)) collapsed.delete(id);
  else collapsed.add(id);
  render();
}

/** 目录树行的单击选中、双击展开收起与长按钩子。 */
function bindTreeRows() {
  const { selection } = treeZone();
  appEl.querySelectorAll('[data-toggle-node]').forEach((btn) => {
    btn.addEventListener('click', (ev) => {
      ev.stopPropagation();
      toggleTreeNode(btn.getAttribute('data-toggle-node'));
    });
  });
  appEl.querySelectorAll('[data-tree-node]').forEach((row) => {
    const id = row.getAttribute('data-tree-node');
    let pressTimer = null;
    let longPressed = false;
    const cancelPress = () => {
      if (pressTimer) {
        clearTimeout(pressTimer);
        pressTimer = null;
      }
    };
    row.addEventListener('pointerdown', () => {
      longPressed = false;
      cancelPress();
      if (treePicker) return;
      pressTimer = setTimeout(() => {
        longPressed = true;
        const title = row.querySelector('.tree-name')?.textContent || '';
        const zone = state.screen === 'system' ? 'system' : state.screen === 'decks' ? 'review' : 'todo';
        const kind = row.getAttribute('data-kind');
        // 文件夹与牌组长按出节点操作菜单，卡片长按是新建浮层
        if (kind === 'folder') {
          state.zoneNodeMenu = { zone, id, kind, title };
          renderOverlays();
          return;
        }
        void openCardMenu({ id, title, kind, zone });
      }, 550);
    });
    // WebView 会把长按松手合成为对新弹出菜单的点击，不能让它误选指下的操作。
    row.addEventListener('touchend', (ev) => {
      if (longPressed && ev.cancelable) ev.preventDefault();
    }, { passive: false });
    row.addEventListener('pointerup', cancelPress);
    row.addEventListener('pointercancel', cancelPress);
    row.addEventListener('pointerleave', cancelPress);
    row.addEventListener('click', (ev) => {
      if (longPressed) {
        longPressed = false;
        return;
      }
      if (ev.target.closest('[data-toggle-node]')) return;
      state[selection] = state[selection] === id ? null : id;
      appEl.querySelectorAll('[data-tree-node]').forEach((el) => {
        el.classList.toggle('is-active', el.getAttribute('data-tree-node') === state[selection]);
      });
    });
    // 双击只负责展开 / 收起；打开卡片与牌组概览一律走底部「查看」键，避免误触
    row.addEventListener('dblclick', (ev) => {
      if (ev.target.closest('[data-toggle-node]')) return;
      if (row.getAttribute('data-has-kids') === '1') toggleTreeNode(id);
    });
  });
}


// 选归属和移动共用当前树。移动结束后回到上一级选择，不会提交新卡。
let treePicker = null;

function selectedNode() {
  const id = state[treeZone().selection];
  const row = [...appEl.querySelectorAll('[data-tree-node]')].find(el => el.dataset.treeNode === id);
  return row && { id, title: row.querySelector('.tree-name').textContent, folder: row.dataset.kind === 'folder' };
}

function pickOwner(deck) {
  const plan = state.createPlan;
  const screen = state.screen;
  state.createPlan = null;
  if (deck) state.screen = 'decks';
  const key = treeZone().selection;
  treePicker = { screen, plan, deck, previous: state[key] };
  state[key] = deck ? plan.deckId : plan.refId || plan.containerId;
  const folders = deck ? state.deckData.decks : state.screen === 'system' ? state.systemData.containers : state.todoData.folders;
  const parents = new Map(folders.map(f => [f.id, f.parentId]));
  let parent = parents.get(state[key]);
  const visited = new Set();
  while (parent && !visited.has(parent)) {
    visited.add(parent);
    treeZone().collapsed.delete(parent);
    parent = parents.get(parent);
  }
  render();
}

function beginMove() {
  const node = selectedNode();
  if (!node) return showToast('请先选中卡片或文件夹');
  treePicker = { outer: treePicker, node, previous: node.id, screen: state.screen };
  state[treeZone().selection] = null;
  render();
}

function leavePicker() {
  if (treePicker.busy) return;
  const { previous, screen, plan, outer } = treePicker;
  state[treeZone().selection] = previous;
  state.screen = screen;
  if (plan) state.createPlan = plan;
  treePicker = outer || null;
  render();
}

async function acceptPicker(top = false) {
  const picker = treePicker;
  if (!picker || picker.busy) return;
  const target = top ? null : selectedNode();
  if (!top && !target) return showToast('请先选中目标');
  const { plan, deck, node } = picker;
  if (plan) {
    if (deck) {
      plan.deckId = target.id;
      plan.deckTitle = target.title;
    } else Object.assign(plan, locationOf(plan.zone, target));
    return leavePicker();
  }
  if (target && !target.folder) return showToast('请选择目标文件夹');
  picker.busy = true;
  try {
    const zone = state.screen === 'decks' ? 'review' : state.screen;
    await api.moveNode({ zone, id: node.id, folder: node.folder, target: target?.id || null });
    if (target) treeZone().collapsed.delete(target.id);
    if (zone === 'review') state.deckData = await api.decks();
    else if (zone === 'todo') state.todoData = await api.todoTree();
    else state.systemData = await api.systemTree();
    const pending = picker.outer?.plan;
    if (pending?.refId && zone === pending.zone) {
      Object.assign(pending, locationOf(zone, { id: pending.refId, title: pending.refTitle }));
    }
    picker.busy = false;
    leavePicker();
    showToast('已移动');
  } catch (err) {
    picker.busy = false;
    showToast(err.message);
  }
}

function bindPicker() {
  const { node, deck } = treePicker;
  const title = node ? '移至 · ' + node.title : deck ? '选择牌组' : '选择归属';
  appEl.querySelector('.appbar').innerHTML = '<div class="appbar-title">' + esc(title) + '</div>';
  const bar = appEl.querySelector('.todo-toolbar');
  bar.setAttribute('aria-label', title);
  bar.innerHTML = '<button data-accept>' + (node ? '确认移至' : '确认') + '</button>' +
    (!node ? '<button data-move>移至</button>' : node.folder ? '<button data-top>移至顶层</button>' : '<span></span>') +
    '<button data-cancel>取消</button>';
  bar.querySelector('[data-accept]').onclick = () => acceptPicker();
  bar.querySelector('[data-move]')?.addEventListener('click', beginMove);
  bar.querySelector('[data-top]')?.addEventListener('click', () => acceptPicker(true));
  bar.querySelector('[data-cancel]').onclick = leavePicker;
}

// 手机端页面动作：区切换、会话开始、评分、卡片查看与编辑保存

async function loadDecks() {
  state.deckData = await api.decks();
  render();
}

async function loadLibraries() {
  try {
    const res = await fetch('/api/libraries');
    const data = await res.json();
    if (!res.ok) return;
    state.libraries = { activeId: data.activeId || '', items: data.libraries || [] };
  } catch {
    // 预览后端未就绪时保持默认库名，不阻塞界面
  }
}

async function loadTodo() {
  state.todoData = await api.todoTree();
  render();
}

async function loadSystem() {
  state.systemData = await api.systemTree();
  render();
}

async function switchZone(zone) {
  state.drawerOpen = false;
  state.revealNodeId = null;
  state.todoRowLimit = 300;
  state.systemRowLimit = 300;
  state.screen = zone;
  render();
  try {
    if (zone === 'todo') await loadTodo();
    else if (zone === 'system') await loadSystem();
    else await loadDecks();
  } catch (err) {
    showToast(err.message);
  }
}

async function startTodoStudy(folderId = '__all__') {
  if (state.busy) return;
  state.busy = true;
  state.todoFolderId = folderId || '__all__';
  try {
    const res = await api.startTodo(folderId === '__all__' ? null : folderId);
    state.todoSnapshot = res.snapshot;
    state.screen = 'todo-study';
    render();
  } catch (err) {
    showToast(err.message);
  } finally {
    state.busy = false;
  }
}

async function handleTodoAction(action) {
  const snap = state.todoSnapshot;
  if (state.busy || !snap?.item) return;
  state.busy = true;
  try {
    const res = await api.todoAction({
      sessionId: snap.sessionId,
      token: snap.item.token,
      revision: snap.item.revision,
      action,
    });
    state.todoSnapshot = res.snapshot;
    render();
  } catch (err) {
    showToast(err.message);
  } finally {
    state.busy = false;
  }
}

async function handleTodoUndo() {
  const snap = state.todoSnapshot;
  if (state.busy || !snap?.canUndo) return;
  state.busy = true;
  try {
    const res = await api.todoUndo(snap.sessionId);
    if (res.snapshot) {
      state.todoSnapshot = res.snapshot;
      showToast('已撤销');
      render();
    }
  } catch (err) {
    showToast(err.message);
  } finally {
    state.busy = false;
  }
}

/** 打开新建卡片浮层：带 refId 时是相对某张卡建直属/关联卡，否则在指定区与容器里建卡。 */
function openCreateSheet(payload) {
  const zone = payload.zone === 'review' ? 'review' : payload.zone === 'system' ? 'system' : 'todo';
  state.createSheet = {
    title: '',
    content: '',
    answer: '',
    mode: 'child',
    kind: zone === 'review' ? 'cloze' : zone === 'system' ? 'material' : 'topic',
    ...payload,
  };
  rememberDraft(state.createSheet);
  renderOverlays();
  requestAnimationFrame(() => document.getElementById('create-title')?.focus());
}

async function submitCreateSheet(kind) {
  const sheet = state.createSheet;
  if (!sheet || sheet.saving) return;
  sheet.saving = true;
  const title = (sheet.title || '').trim();
  const zone = sheet.zone === 'system' ? 'system' : sheet.zone === 'review' ? 'review' : 'todo';
  const body = {
    zone,
    containerId: sheet.containerId,
    deckId: sheet.deckId,
    title: title || '新建卡片',
    kind: sheet.kind,
    content: sheet.content || '',
    answer: sheet.answer || '',
  };
  let path = '/api/cards/create';
  if (sheet.refId && kind === 'relative') {
    path = '/api/cards/create-relative';
    body.cardId = sheet.refId;
    body.mode = sheet.mode || 'child';
  } else if (sheet.refId && kind === 'related') {
    path = '/api/cards/create-related';
    body.cardId = sheet.refId;
  }
  try {
    const res = await fetch(path, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify(body),
    });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(data.error || '新建失败');
    if (state.createSheet !== sheet) return;
    state.createSheet = null;
    if (zone !== 'review' && data.card?.id) {
      state[treeZone().selection] = data.card.id;
      state.revealNodeId = data.card.id;
      if (kind === 'relative' && sheet.mode === 'child') {
        const collapsed = zone === 'system' ? state.collapsedSystemFolders : state.collapsedTodoFolders;
        collapsed.delete(sheet.refId);
      }
    }
    if (zone === 'system') await loadSystem();
    else if (zone === 'review') await loadDecks();
    else await loadTodo();
    showToast(kind === 'related' ? '已新建关联卡片' : '已新建卡片');

  } catch (err) {
    showToast(String(err.message || err));
  } finally {
    sheet.saving = false;
  }
}

function locationOf(zone, node) {
  const system = zone === 'system';
  const data = system ? state.systemData : state.todoData;
  const folders = system ? data.containers : data.folders;
  const ref = node && !node.folder ? data.cards.find(c => c.id === node.id) : null;
  const byId = new Map(data.cards.map(c => [c.id, c]));
  let id = ref ? system ? ref.containerId : ref.folderId : node?.id;
  const seen = new Set();
  while (system && byId.has(id) && !seen.has(id)) {
    seen.add(id);
    id = byId.get(id).containerId;
  }
  const folder = folders.find(f => f.id === id) ||
    folders.find(f => f.id === (system ? 'system-folder:default' : 'folder:unfiled')) || folders[0];
  return { containerId: folder?.id, containerTitle: folder?.title, refId: ref?.id, refTitle: ref?.title };
}

function handleQuickCreateCard(zone, node = selectedNode()) {
  const review = zone === 'review';
  const decks = state.deckData.decks;
  const deck = (review && decks.find(d => d.id === node?.id)) ||
    decks.find(d => d.id === 'review-deck:default') || decks[0];
  state.createPlan = {
    zone, kind: review ? 'cloze' : zone === 'system' ? 'material' : 'topic',
    mode: 'child', deckId: deck?.id, deckTitle: deck?.title,
    ...(!review ? locationOf(zone, node) : {}),
  };
  renderOverlays();
}

async function openOverview(deckId, title) {
  state.selectedDeckId = deckId;
  state.selectedDeckTitle = title;
  state.screen = 'overview';
  render();
  try {
    state.deckData = await api.decks();
    render();
  } catch (err) {
    showToast(err.message);
  }
}

async function openBrowse(deckId, returnScreen = 'decks') {
  state.browseDeckId = deckId || '__all__';
  state.browseReturnScreen = returnScreen;
  state.drawerOpen = false;
  state.browsePopup = null;
  state.screen = 'browse';
  render();
  try {
    const [decksRes, cardsRes] = await Promise.all([api.decks(), api.deckCards(state.browseDeckId)]);
    state.deckData = decksRes;
    state.browseCards = cardsRes.cards;
    render();
  } catch (err) {
    showToast(err.message);
  }
}

async function reloadBrowseCards() {
  const cardsRes = await api.deckCards(state.browseDeckId);
  state.browseCards = cardsRes.cards;
}

async function openSyncScreen() {
  state.drawerOpen = false;
  state.syncFullConfirm = false;
  state.screen = 'sync';
  render();
  try {
    const res = await api.syncStatus();
    state.sync = res.sync;
    render();
  } catch (err) {
    showToast(err.message);
  }
}

async function startReview(deckId) {
  if (state.busy) return;
  state.busy = true;
  try {
    const res = await api.startStudy(deckId === '__all__' ? null : deckId);
    state.snapshot = res.snapshot;
    state.answerShown = false;
    state.screen = 'review';
    render();
  } catch (err) {
    showToast(err.message);
  } finally {
    state.busy = false;
  }
}

async function handleGrade(rating, againChildren) {
  const snap = state.snapshot;
  if (state.busy || !snap?.item) return;
  const sub = {
    sessionId: snap.sessionId,
    token: snap.item.token,
    revision: snap.item.revision,
  };
  state.busy = true;
  try {
    if (rating === 1 && !againChildren) {
      const { choices } = await api.againDependents(sub);
      if (choices && choices.length > 0) {
        state.againSheet = { choices, selected: new Set() };
        renderOverlays();
        return;
      }
    }
    const res = await api.grade({
      ...sub,
      rating,
      ...(againChildren ? { againChildren } : {}),
    });
    state.snapshot = res.snapshot;
    state.answerShown = false;
    state.againSheet = null;
    render();
  } catch (err) {
    showToast(err.message);
  } finally {
    state.busy = false;
  }
}

async function handleUndo() {
  if (state.busy || !state.snapshot?.canUndo) return;
  state.busy = true;
  try {
    const res = await api.undo(state.snapshot.sessionId);
    if (res.snapshot) {
      state.snapshot = res.snapshot;
      state.answerShown = false;
      showToast('已撤销');
      render();
    }
  } catch (err) {
    showToast(err.message);
  } finally {
    state.busy = false;
  }
}

async function handleReviewAction(action) {
  const snap = state.snapshot;
  if (state.busy || !snap?.item) return;
  state.overflowOpen = false;
  state.busy = true;
  try {
    const sub = {
      sessionId: snap.sessionId,
      token: snap.item.token,
      revision: snap.item.revision,
    };
    if (action === 'pause') {
      const res = await api.pauseActive(sub);
      state.snapshot = res.snapshot;
      state.answerShown = false;
      showToast('已待办暂停');
    } else if (action === 'bury') {
      const res = await api.buryActive(sub);
      state.snapshot = res.snapshot;
      state.answerShown = false;
      showToast('已记忆搁置');
    } else if (action === 'hold') {
      const isHold = Boolean(snap.item.card?.state?.hold);
      const res = await api.setHold({ id: snap.item.id, hold: !isHold, sessionId: snap.sessionId });
      if (res.snapshot) {
        state.snapshot = res.snapshot;
        state.answerShown = false;
      }
      showToast(!isHold ? '已标记留存判断' : '已取消留存判断');
    }
    render();
  } catch (err) {
    showToast(err.message);
  } finally {
    state.busy = false;
  }
}

async function openMemoryTree(cardId, cardTitle, branch = 'prerequisite') {
  try {
    const { tree } = await api.memoryTree(cardId, branch);
    if (branch === 'memory' && tree.rows.length === 1 && state.memorySheet == null) {
      const directory = state.screen === 'system' ? 'system' : 'todo';
      const result = await api.memoryTree(cardId, directory);
      if (result.tree.rows.length > 1) {
        state.memorySheet = { cardId, cardTitle, branch: directory, tree: result.tree };
        renderOverlays();
        return;
      }
    }
    state.memorySheet = { cardId, cardTitle, branch, tree };
    renderOverlays();
  } catch (err) {
    showToast(err.message);
  }
}

/** 卡片长按菜单：先取详情拿到暂停 / 留存状态，再渲染。 */
async function openCardMenu({ id, title, kind, zone }) {
  try {
    const { card } = await api.cardDetail(id);
    state.cardNodeMenu = { id, title, kind, zone, card };
    renderOverlays();
  } catch (err) {
    showToast(err.message);
  }
}

/** 长按菜单里切暂停 / 留存：复用同一套接口，改完就地刷新树。 */
async function toggleCardPauseFromMenu(menu, enabled) {
  try {
    await api.setCardPaused(menu.id, { enabled });
    state.cardNodeMenu = null;
    showToast(enabled ? '已恢复复习' : '已待办暂停');
    if (state.screen === 'browse') await reloadBrowseCards();
    else if (state.screen === 'system') await loadSystem();
    else if (state.screen === 'todo') await loadTodo();
    else await loadDecks();
  } catch (err) {
    showToast(err.message);
  }
}

async function toggleCardHoldFromMenu(menu, hold) {
  try {
    await api.setHold({ id: menu.id, hold });
    state.cardNodeMenu = null;
    showToast(hold ? '已标记留存判断' : '已取消留存判断');
    if (state.screen === 'browse') await reloadBrowseCards();
    else if (state.screen === 'system') await loadSystem();
    else if (state.screen === 'todo') await loadTodo();
    else await loadDecks();
  } catch (err) {
    showToast(err.message);
  }
}

/** 从长按菜单删卡：删完给撤销入口。 */
async function removeCardFromMenu() {
  const menu = state.cardNodeMenu;
  if (!menu) return;
  state.cardNodeMenu = null;
  renderOverlays();
  try {
    const res = await api.removeCard(menu.id);
    showToast('已删除', res.undoToken ? { actionLabel: '撤销', onAction: () => void undoZoneRemove(res.undoToken) } : {});
    if (state.screen === 'browse') await reloadBrowseCards();
    else if (state.screen === 'system') await loadSystem();
    else if (state.screen === 'todo') await loadTodo();
    else await loadDecks();
  } catch (err) {
    showToast(err.message);
  }
}

async function openCardView(cardId) {
  try {
    const { card } = await api.cardDetail(cardId);
    state.cardView = card;
    renderOverlays();
  } catch (err) {
    showToast(err.message);
  }
}

async function openCardEditById(cardId) {
  try {
    const { card } = await api.cardDetail(cardId);
    openCardEdit(card);
  } catch (err) {
    showToast(err.message);
  }
}

function openCardEdit(card) {
  if (card.state?.hold) return showToast('请先取消留存判断');
  state.overflowOpen = false;
  state.editOverflowOpen = false;
  state.cardEdit = {
    card,
    title: card.title,
    content: card.content || '',
    answer: card.answer || '',
    tagsText: (card.tags || []).map((t) => t.raw === 'leech' ? t.raw : t.label).join(' '),
    previewMode: false,
    previewHtml: { contentHtml: card.contentHtml, answerHtml: card.answerHtml },
    activeField: 'content',
  };
  rememberDraft(state.cardEdit);
  renderOverlays();
}

async function saveCardEdit() {
  const edit = state.cardEdit;
  if (!edit || state.busy) return;
  state.busy = true;
  try {
    const res = await api.saveCard(edit.card.id, {
      title: edit.title,
      content: edit.content,
      answer: edit.card.kind === 'cloze' ? edit.answer : '',
      tagsText: edit.tagsText,
      sessionId: state.screen === 'review' ? state.snapshot?.sessionId : undefined,
    });
    if (res.snapshot) state.snapshot = res.snapshot;
    if (state.cardView?.id === edit.card.id) state.cardView = res.card;
    if (state.screen === 'todo' || state.screen === 'system') {
      const tree = state.screen === 'todo' ? state.todoData : state.systemData;
      const row = tree.cards.find((item) => item.id === edit.card.id);
      if (row) row.title = res.card.title;
    }
    if (state.screen === 'browse') await reloadBrowseCards();
    releaseAttachments(edit);
    if (state.cardEdit === edit) state.cardEdit = null;
    showToast('已保存');
    render();
  } catch (err) {
    showToast(err.message);
  } finally {
    state.busy = false;
  }
}

// 待办区：目录树建树、首页渲染、阅读会话与底部功能键交互

function buildTodoTree() {
  const { folders, cards } = state.todoData;
  const nodes = new Map();
  for (const f of folders) {
    nodes.set(f.id, {
      id: f.id,
      kind: 'folder',
      title: f.title,
      parentId: f.parentId || null,
      position: Number(f.position ?? 0),
      due: Number(f.due || 0),
      total: Number(f.total || 0),
    });
  }
  for (const c of cards) {
    nodes.set(c.id, {
      id: c.id,
      kind: c.kind,
      title: c.title,
      parentId: c.parentId || c.folderId || null,
      position: Number(c.position ?? 0),
      due: c.due ? 1 : 0,
      total: 1,
    });
  }
  for (const node of nodes.values()) {
    if (node.parentId && !nodes.has(node.parentId)) node.parentId = null;
  }
  const children = new Map();
  for (const node of nodes.values()) {
    const list = children.get(node.parentId) || [];
    list.push(node);
    children.set(node.parentId, list);
  }
  for (const list of children.values()) {
    list.sort((a, b) => a.position - b.position || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));
  }
  return { nodes, children };
}

function renderTodoScreen() {
  const { totals, folders } = state.todoData;
  const { children } = buildTodoTree();
  const { shown, remaining } = treePage(children, state.collapsedTodoFolders, state.selectedTodoId, state.todoRowLimit);
  const more = remaining
    ? `<button type="button" class="tree-more" data-todo-more="1">还有 ${remaining} 项，点击继续展开</button>`
    : '';

  const zoneSheet = renderZoneSheet();
  return `
    <div class="appbar">
      <button type="button" class="ab-btn" id="btn-drawer" title="菜单">${svgIcon('menu', 20)}</button>
      <div class="ab-title">待办</div>
      <div class="abbar-right">
        <button type="button" class="ab-btn" id="btn-todo-add" title="新建待办卡片">${svgIcon('plus', 20)}</button>
        <button type="button" class="ab-btn" id="btn-relation-tree" title="关系树" aria-label="关系树">${svgIcon('relation-tree', 20)}</button>
        <button type="button" class="ab-btn ab-btn-zone" id="btn-zone-switch" title="切换区域">
          <svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m12.83 2.18a2 2 0 0 0-1.66 0L2.6 6.08a1 1 0 0 0 0 1.83l8.58 3.91a2 2 0 0 0 1.66 0l8.58-3.9a1 1 0 0 0 0-1.83Z"/><path d="m22 17.65-9.17 4.16a2 2 0 0 1-1.66 0L2 17.65"/><path d="m22 12.65-9.17 4.16a2 2 0 0 1-1.66 0L2 12.65"/></svg>
        </button>
      </div>
    </div>
    <div class="scroll-area has-toolbar">
      <div class="tree-header">
        <span class="tree-header-title">待办树</span>
        <button type="button" class="tree-header-btn" id="btn-todo-collapse" title="全部折叠">${svgIcon('chevrons-in', 17)}</button>
      </div>
      <div class="zone-tree-list mobile-tree">
        ${shown.length ? shown.join('') + more : '<div class="empty-hint">暂无待办卡片</div>'}
      </div>
    </div>
    <nav class="todo-toolbar" aria-label="待办操作">
      <button type="button" data-todo-bar="view">查看</button>
      <button type="button" data-todo-bar="move">移至</button>
      <button type="button" data-todo-bar="study">待办</button>
    </nav>
    ${zoneSheet}
  `;
}

/* ===== 0.5 待办阅读界面（Todo Study） ===== */
function renderTodoStudyScreen() {
  const snap = state.todoSnapshot;
  const item = snap?.item;
  if (!item) {
    return `
      <div class="appbar">
        <button type="button" class="ab-btn" id="btn-todo-back" title="返回待办">${svgIcon('corner-up-left', 20)}</button>
        <div class="ab-title">待办阅读</div>
      </div>
      <div class="scroll-area">
        <div class="done-card">
          <div class="done-icon">✓</div>
          <div class="done-title">当前待办队列已完成</div>
          <div class="done-sub">已处理 ${snap?.completed ?? 0} 张卡片</div>
          <button type="button" class="primary-btn" id="btn-todo-back-main">返回待办</button>
        </div>
      </div>
    `;
  }
  const card = item.card || item;
  const readDays = item.pushPreview?.readDays;
  const laterDays = item.pushPreview?.laterDays;
  return `
    <div class="appbar">
      <button type="button" class="ab-btn" id="btn-todo-back" title="返回待办">${svgIcon('corner-up-left', 20)}</button>
      <div class="ab-title">待办阅读（剩 ${snap.remaining ?? 1}）</div>
      ${snap.canUndo ? `<button type="button" class="ab-btn" id="btn-todo-undo" title="撤销">${svgIcon('undo', 18)}</button>` : ''}
      <button type="button" class="ab-btn" id="btn-todo-memory" title="记忆树">${svgIcon('layers', 18)}</button>
      <button type="button" class="ab-btn" id="btn-todo-edit" title="编辑卡片">${svgIcon('pencil', 18)}</button>
    </div>
    <div class="scroll-area review-scroll">
      <div class="review-card-body">
        <div class="todo-study-head">
          <span class="zone-kind-tag kind-${esc(card.kind)}">${kindLabel(card.kind)}</span>
          <h2 class="todo-study-title">${esc(card.title)}</h2>
        </div>
        <div class="md-content">${item.contentHtml || ''}</div>
        ${item.answerHtml ? `<hr class="anki-answer-hr" /><div class="md-content">${item.answerHtml}</div>` : ''}
      </div>
    </div>
    <div class="todo-action-bar">
      <button type="button" class="todo-act-btn" data-todo-act="later">
        <span class="todo-act-label">稍后</span>
        ${laterDays ? `<span class="todo-act-sub">${laterDays}天</span>` : ''}
      </button>
      <button type="button" class="todo-act-btn" data-todo-act="bury">
        <span class="todo-act-label">搁置</span>
        <span class="todo-act-sub">次日</span>
      </button>
      <button type="button" class="todo-act-btn is-primary" data-todo-act="read">
        <span class="todo-act-label">已读</span>
        ${readDays ? `<span class="todo-act-sub">${readDays}天</span>` : ''}
      </button>
    </div>
  `;
}

/** 待办区与待办阅读页的交互绑定。 */
function bindTodoEvents() {
  // 待办区交互
  appEl.querySelector('#btn-todo-add')?.addEventListener('click', () => {
    handleQuickCreateCard('todo');
  });
  appEl.querySelectorAll('[data-todo-start]').forEach((btn) => {
    btn.addEventListener('click', (ev) => {
      ev.stopPropagation();
      void startTodoStudy(btn.getAttribute('data-todo-start'));
    });
  });
  appEl.querySelector('#btn-todo-back')?.addEventListener('click', () => void switchZone('todo'));
  appEl.querySelector('#btn-todo-back-main')?.addEventListener('click', () => void switchZone('todo'));
  appEl.querySelector('#btn-todo-undo')?.addEventListener('click', () => void handleTodoUndo());
  appEl.querySelector('#btn-todo-memory')?.addEventListener('click', () => {
    const card = state.todoSnapshot?.item?.card || state.todoSnapshot?.item;
    if (card?.id) openMemoryTree(card.id, card.title, 'prerequisite');
  });
  appEl.querySelector('#btn-todo-edit')?.addEventListener('click', () => {
    const card = state.todoSnapshot?.item?.card || state.todoSnapshot?.item;
    if (card?.id) openCardEditById(card.id);
  });
  appEl.querySelectorAll('[data-todo-act]').forEach((btn) => {
    btn.addEventListener('click', () => void handleTodoAction(btn.getAttribute('data-todo-act')));
  });

  appEl.querySelectorAll('[data-todo-bar]').forEach((btn) => {
    btn.addEventListener('click', () => {
      const action = btn.getAttribute('data-todo-bar');
      const id = state.selectedTodoId;
      if (action === 'view') {
        if (!id) return showToast('先选中一张卡片');
        if (appEl.querySelector(`[data-tree-node="${id}"]`)?.getAttribute('data-kind') === 'folder')
          return showToast('文件夹请双击展开或收起');
        void openCardView(id);
        return;
      }
      if (action === 'move') return beginMove();
      if (action === 'study') {
        const selectedIsFolder =
          id && appEl.querySelector(`[data-tree-node="${id}"]`)?.getAttribute('data-kind') === 'folder';
        void startTodoStudy(selectedIsFolder ? id : '__all__');
      }
    });
  });
  appEl.querySelector('[data-todo-more]')?.addEventListener('click', () => {
    state.todoRowLimit += 300;
    render();
  });

  appEl.querySelector('#btn-todo-collapse')?.addEventListener('click', () => {
    const { children } = buildTodoTree();
    const all = [];
    const walkAll = (parentId) => {
      for (const node of children.get(parentId) || []) {
        if ((children.get(node.id) || []).length) all.push(node.id);
        walkAll(node.id);
      }
    };
    walkAll(null);
    const collapseAll = all.some((id) => !state.collapsedTodoFolders.has(id));
    state.collapsedTodoFolders = new Set(collapseAll ? all : []);
    render();
  });
}

// 体系区：提取卡目录树渲染与选中/移动交互

/* ===== 0.8 体系区首页（System） ===== */
function renderSystemScreen() {
  const { totals, containers, cards } = state.systemData;
  const nodes = new Map();
  for (const c of containers) {
    nodes.set(c.id, { id: c.id, kind: 'folder', title: c.title, parentId: c.parentId || null, position: Number(c.position ?? 0), total: Number(c.count || 0) });
  }
  for (const card of cards) {
    nodes.set(card.id, { id: card.id, kind: card.kind, title: card.title, parentId: card.containerId || null, position: Number(card.position ?? 0), total: 0 });
  }
  for (const node of nodes.values()) if (node.parentId && !nodes.has(node.parentId)) node.parentId = null;
  const children = new Map();
  for (const node of nodes.values()) {
    const list = children.get(node.parentId) || [];
    list.push(node);
    children.set(node.parentId, list);
  }
  for (const list of children.values()) list.sort((a, b) => a.position - b.position || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));

  const { shown, remaining } = treePage(children, state.collapsedSystemFolders, state.selectedSystemId, state.systemRowLimit);
  const more = remaining
    ? `<button type="button" class="tree-more" data-system-more="1">还有 ${remaining} 项，点击继续展开</button>`
    : '';
  return `
    <div class="appbar">
      <button type="button" class="ab-btn" id="btn-drawer" title="菜单">${svgIcon('menu', 20)}</button>
      <div class="ab-title">体系</div>
      <div class="abbar-right">
        <button type="button" class="ab-btn" id="btn-system-add" title="新建体系卡片">${svgIcon('plus', 20)}</button>
        <button type="button" class="ab-btn" id="btn-relation-tree" title="关系树" aria-label="关系树">${svgIcon('relation-tree', 20)}</button>
        <button type="button" class="ab-btn ab-btn-zone" id="btn-zone-switch" title="切换区域">
          <svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m12.83 2.18a2 2 0 0 0-1.66 0L2.6 6.08a1 1 0 0 0 0 1.83l8.58 3.91a2 2 0 0 0 1.66 0l8.58-3.9a1 1 0 0 0 0-1.83Z"/><path d="m22 17.65-9.17 4.16a2 2 0 0 1-1.66 0L2 17.65"/><path d="m22 12.65-9.17 4.16a2 2 0 0 1-1.66 0L2 12.65"/></svg>
        </button>
      </div>
    </div>
    <div class="scroll-area has-toolbar">
      <div class="tree-header">
        <span class="tree-header-title">体系树</span>
        <button type="button" class="tree-header-btn" id="btn-system-collapse" title="全部折叠">${svgIcon('chevrons-in', 17)}</button>
      </div>
      <div class="zone-tree-list mobile-tree">
        ${shown.length ? shown.join('') + more : '<div class="empty-hint">暂无体系卡片</div>'}
      </div>
    </div>
    <nav class="todo-toolbar" aria-label="体系操作">
      <button type="button" data-system-bar="view">查看</button>
      <button type="button" data-system-bar="move">移至</button>
      <button type="button" data-system-bar="graph">图谱</button>
    </nav>
    ${renderZoneSheet()}
  `;
}

/** 体系区的折叠、底部功能键与移动浮层绑定。 */
function bindSystemEvents() {
  appEl.querySelector('#btn-system-collapse')?.addEventListener('click', () => {
    const all = (state.systemData.containers || []).map((c) => c.id);
    const collapseAll = all.some((id) => !state.collapsedSystemFolders.has(id));
    state.collapsedSystemFolders = new Set(collapseAll ? all : []);
    render();
  });
  appEl.querySelectorAll('[data-system-bar]').forEach((btn) => {
    btn.addEventListener('click', () => {
      const action = btn.getAttribute('data-system-bar');
      const id = state.selectedSystemId;
      // 图谱在没选中卡片时就是全库图谱
      if (action === 'graph') return void openGraph(id || null);
      if (!id) return showToast('先选中一张卡片');
      if (action === 'view') {
        if (appEl.querySelector(`[data-tree-node="${id}"]`)?.getAttribute('data-kind') === 'folder')
          return showToast('文件夹请双击展开或收起');
        return void openCardView(id);
      }
      if (action === 'move') return beginMove();
    });
  });
  appEl.querySelector('[data-system-more]')?.addEventListener('click', () => {
    state.systemRowLimit += 300;
    render();
  });
  // 体系区交互
  appEl.querySelector('#btn-system-add')?.addEventListener('click', () => {
    handleQuickCreateCard('system');
  });
}

// 体系区图谱：本地力导向布局画布、拖动与双指缩放、点击节点查看卡片

const graph = {
  data: null,
  loading: false,
  error: '',
  scope: 'global',
  centerId: null,
  folderId: null,
  view: { scale: 1, x: 0, y: 0 },
  points: [],
  raf: 0,
  laidFor: null,
};

/** folderId 有值时只看该文件夹的子树图谱，centerId 有值时看某张卡的邻域。 */
async function openGraph(centerId = null, folderId = null) {
  graph.scope = centerId ? 'local' : 'global';
  graph.centerId = centerId;
  graph.folderId = centerId ? null : folderId;
  graph.data = null;
  graph.error = '';
  state.screen = 'graph';
  state.drawerOpen = false;
  render();
  try {
    const params = new URLSearchParams({ scope: graph.scope, depth: '2' });
    if (centerId) params.set('centerId', centerId);
    if (graph.folderId) params.set('folderId', graph.folderId);
    const data = await fetch(`/api/graph?${params.toString()}`).then(async (res) => {
      const body = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(body.error || `加载失败 (${res.status})`);
      return body;
    });
    graph.data = data;
    graph.view = { scale: 1, x: 0, y: 0 };
    render();
  } catch (err) {
    graph.error = String(err.message || err);
    render();
  }
}

/** 屏幕坐标换算：图坐标以画布中心为原点，先乘缩放再加平移。 */
function graphToScreen(point, width, height) {
  return {
    x: point.x * graph.view.scale + width / 2 + graph.view.x,
    y: point.y * graph.view.scale + height / 2 + graph.view.y,
  };
}

function renderGraphScreen() {
  const data = graph.data;
  const counts = data ? `${data.nodes.length} 张 · ${data.edges.length} 条关系` : '';
  return `
    <div class="appbar">
      <button type="button" class="ab-btn" id="btn-graph-back" title="返回体系">${svgIcon('corner-up-left', 20)}</button>
      <div class="ab-title">图谱</div>
      <div class="abbar-right">
        <button type="button" class="ab-btn" id="btn-graph-scope" title="切换全库 / 局部">
          ${graph.folderId ? '子集' : graph.scope === 'local' ? '局部' : '全库'}
        </button>
        <button type="button" class="ab-btn" id="btn-graph-reset" title="重新布局">↻</button>
      </div>
    </div>
    <div class="graph-stage" id="graph-stage">
      <canvas id="graph-canvas"></canvas>
      ${
        graph.error
          ? `<div class="graph-hint">${esc(graph.error)}</div>`
          : data && data.nodes.length === 0
            ? '<div class="graph-hint">这个范围内还没有关联的卡片</div>'
            : graph.loading || !data
              ? '<div class="graph-hint">正在计算布局…</div>'
              : ''
      }
    </div>
    <div class="graph-legend">
      <span><i class="g-dot g-nested"></i>直属</span>
      <span><i class="g-dot g-related"></i>关联</span>
      <span><i class="g-dot g-memory"></i>记忆</span>
      <span class="graph-counts">${counts}</span>
    </div>
  `;
}

const GRAPH_COLORS = { nested: '#9aa0a6', related: '#3f7fdc', memory: '#8a5cf5' };

/** 布局结束后把整张图缩放平移到视口中央，保证一屏能看到全貌。 */
function fitGraphView() {
  const stage = document.getElementById('graph-stage');
  if (!stage || !graph.points.length) return;
  const width = stage.clientWidth;
  const height = stage.clientHeight;
  let minX = Infinity;
  let maxX = -Infinity;
  let minY = Infinity;
  let maxY = -Infinity;
  for (const point of graph.points) {
    minX = Math.min(minX, point.x);
    maxX = Math.max(maxX, point.x);
    minY = Math.min(minY, point.y);
    maxY = Math.max(maxY, point.y);
  }
  const spanX = Math.max(1, maxX - minX);
  const spanY = Math.max(1, maxY - minY);
  const k = Math.min(1, Math.min((width - 150) / spanX, (height - 70) / spanY));
  const cx = (minX + maxX) / 2;
  const cy = (minY + maxY) / 2;
  // 直接把坐标压进视口，视图缩放保持 1，用户还能在此基础上放大
  for (const point of graph.points) {
    point.x = (point.x - cx) * k;
    point.y = (point.y - cy) * k;
  }
  graph.view = { scale: 1, x: 0, y: 0 };
}

function layoutGraph() {
  const data = graph.data;
  const stage = document.getElementById('graph-stage');
  const width = stage?.clientWidth || 360;
  const height = stage?.clientHeight || 560;
  const nodes = data?.nodes || [];
  const index = new Map(nodes.map((node, i) => [node.id, i]));
  const radius = Math.min(width, height) * 0.34;

  graph.points = nodes.map((node, i) => {
    const angle = (i / Math.max(1, nodes.length)) * Math.PI * 2;
    return {
      ...node,
      x: Math.cos(angle) * radius * (0.4 + 0.6 * Math.random()),
      y: Math.sin(angle) * radius * (0.4 + 0.6 * Math.random()),
      vx: 0,
      vy: 0,
    };
  });

  const edges = (data?.edges || [])
    .map((edge) => ({ ...edge, a: index.get(edge.source), b: index.get(edge.target) }))
    .filter((edge) => edge.a !== undefined && edge.b !== undefined);

  let step = 0;
  const tick = () => {
    step += 1;
    const points = graph.points;
    for (let i = 0; i < points.length; i += 1) {
      const p = points[i];
      for (let j = i + 1; j < points.length; j += 1) {
        const q = points[j];
        let dx = p.x - q.x;
        let dy = p.y - q.y;
        const dist2 = dx * dx + dy * dy || 0.01;
        if (dist2 > 64000) continue;
        const force = 2600 / dist2;
        dx *= force;
        dy *= force;
        p.vx += dx;
        p.vy += dy;
        q.vx -= dx;
        q.vy -= dy;
      }
    }
    for (const edge of edges) {
      const p = points[edge.a];
      const q = points[edge.b];
      const dx = q.x - p.x;
      const dy = q.y - p.y;
      const dist = Math.hypot(dx, dy) || 0.01;
      const force = (dist - 72) * 0.02;
      const ux = (dx / dist) * force;
      const uy = (dy / dist) * force;
      p.vx += ux;
      p.vy += uy;
      q.vx -= ux;
      q.vy -= uy;
    }
    for (const p of points) {
      p.vx -= p.x * 0.012;
      p.vy -= p.y * 0.012;
      p.x = Math.max(-2400, Math.min(2400, p.x + Math.max(-12, Math.min(12, p.vx))));
      p.y = Math.max(-2400, Math.min(2400, p.y + Math.max(-12, Math.min(12, p.vy))));
      p.vx *= 0.82;
      p.vy *= 0.82;
    }
    drawGraph();
    if (step < 260) {
      graph.raf = requestAnimationFrame(tick);
      return;
    }
    fitGraphView();
    drawGraph();
  };
  cancelAnimationFrame(graph.raf);
  graph.raf = requestAnimationFrame(tick);
}

function drawGraph() {
  const canvas = document.getElementById('graph-canvas');
  const data = graph.data;
  if (!canvas || !data) return;
  const stage = canvas.parentElement;
  const width = stage.clientWidth;
  const height = stage.clientHeight;
  const ratio = window.devicePixelRatio || 1;
  if (canvas.width !== Math.round(width * ratio) || canvas.height !== Math.round(height * ratio)) {
    canvas.width = Math.round(width * ratio);
    canvas.height = Math.round(height * ratio);
    canvas.style.width = `${width}px`;
    canvas.style.height = `${height}px`;
  }
  const ctx = canvas.getContext('2d');
  ctx.setTransform(ratio, 0, 0, ratio, 0, 0);
  ctx.clearRect(0, 0, width, height);

  const pos = graph.points.map((point) => graphToScreen(point, width, height));
  const index = new Map(graph.points.map((point, i) => [point.id, i]));

  ctx.lineWidth = 1;
  for (const edge of data.edges) {
    const a = index.get(edge.source);
    const b = index.get(edge.target);
    if (a === undefined || b === undefined) continue;
    ctx.strokeStyle = GRAPH_COLORS[edge.kind] || GRAPH_COLORS.related;
    ctx.globalAlpha = 0.55;
    ctx.beginPath();
    ctx.moveTo(pos[a].x, pos[a].y);
    ctx.lineTo(pos[b].x, pos[b].y);
    ctx.stroke();
  }
  ctx.globalAlpha = 1;

  const dark = document.body.dataset.theme === 'dark';
  for (let i = 0; i < graph.points.length; i += 1) {
    const point = graph.points[i];
    const r = Math.min(11, 4 + Math.sqrt(point.degree || 0) * 1.6);
    const isCenter = data.centerId === point.id;
    ctx.beginPath();
    ctx.arc(pos[i].x, pos[i].y, r, 0, Math.PI * 2);
    ctx.fillStyle = isCenter ? '#8a5cf5' : dark ? '#c9ccd1' : '#6f7378';
    ctx.fill();
    if (isCenter || (point.degree || 0) >= 5 || graph.view.scale > 1.6) {
      ctx.fillStyle = dark ? '#d6d9dd' : '#3c4043';
      ctx.font = '11px system-ui, sans-serif';
      ctx.textAlign = 'center';
      ctx.fillText(point.title.slice(0, 8), pos[i].x, pos[i].y + r + 12);
    }
  }
}

function bindGraphEvents() {
  const stage = document.getElementById('graph-stage');
  if (!stage) return;
  // 数据到齐或重新渲染时先重算布局；事件按当前 DOM 重新绑定（每次渲染都是新节点）
  if (graph.data && graph.laidFor !== graph.data) {
    graph.laidFor = graph.data;
    graph.view = { scale: 1, x: 0, y: 0 };
    layoutGraph();
  }
  if (graph.data && !graph.points.length) layoutGraph();

  let dragging = false;
  let lastX = 0;
  let lastY = 0;
  let moved = 0;
  let pinch = 0;

  stage.addEventListener('pointerdown', (ev) => {
    dragging = true;
    moved = 0;
    lastX = ev.clientX;
    lastY = ev.clientY;
    stage.setPointerCapture(ev.pointerId);
  });
  stage.addEventListener('pointermove', (ev) => {
    if (!dragging) return;
    const dx = ev.clientX - lastX;
    const dy = ev.clientY - lastY;
    moved += Math.abs(dx) + Math.abs(dy);
    graph.view.x += dx;
    graph.view.y += dy;
    lastX = ev.clientX;
    lastY = ev.clientY;
    drawGraph();
  });
  stage.addEventListener('pointerup', (ev) => {
    dragging = false;
    if (moved > 6 || !graph.data) return;
    const rect = stage.getBoundingClientRect();
    const px = ev.clientX - rect.left;
    const py = ev.clientY - rect.top;
    const width = stage.clientWidth;
    const height = stage.clientHeight;
    let hit = null;
    for (const point of graph.points) {
      const screen = graphToScreen(point, width, height);
      const r = Math.min(11, 4 + Math.sqrt(point.degree || 0) * 1.6) + 10;
      if (Math.hypot(screen.x - px, screen.y - py) <= r) {
        hit = point;
        break;
      }
    }
    if (hit) openCardView(hit.id);
  });
  stage.addEventListener('wheel', (ev) => {
    ev.preventDefault();
    graph.view.scale = Math.max(0.4, Math.min(3, graph.view.scale * (ev.deltaY > 0 ? 0.92 : 1.08)));
    drawGraph();
  }, { passive: false });
  stage.addEventListener('touchmove', (ev) => {
    if (ev.touches.length !== 2) return;
    ev.preventDefault();
    const [a, b] = ev.touches;
    const dist = Math.hypot(a.clientX - b.clientX, a.clientY - b.clientY);
    if (pinch) graph.view.scale = Math.max(0.4, Math.min(3, graph.view.scale * (dist / pinch)));
    pinch = dist;
    drawGraph();
  }, { passive: false });
  stage.addEventListener('touchend', () => { pinch = 0; });

  appEl.querySelector('#btn-graph-back')?.addEventListener('click', () => void switchZone('system'));
  appEl.querySelector('#btn-graph-reset')?.addEventListener('click', () => {
    graph.view = { scale: 1, x: 0, y: 0 };
    layoutGraph();
    fitGraphView();
    drawGraph();
  });
  appEl.querySelector('#btn-graph-scope')?.addEventListener('click', () => {
    const next = graph.scope === 'local' ? null : graph.centerId || state.selectedSystemId;
    cancelAnimationFrame(graph.raf);
    void openGraph(next || null, null);
  });
}

// 复习区：牌组列表与牌组概览

function renderDecksScreen() {
  const { totals, decks } = state.deckData;
  const { children } = buildDeckTree();

  const rows = [];
  const walk = (parentId, depth, ancestors) => {
    const list = children.get(parentId) || [];
    list.forEach((node, index) => {
      const kids = children.get(node.id) || [];
      const collapsed = state.collapsedDecks.has(node.id);
      const last = index === list.length - 1;
      rows.push(renderTreeRow(node, depth, kids.length > 0, collapsed, state.selectedDeckId === node.id, last, ancestors));
      if (!collapsed) walk(node.id, depth + 1, [...ancestors, last]);
    });
  };
  walk(null, 0, []);

  return `
    <div class="appbar">
      <button type="button" class="ab-btn" id="btn-drawer" title="菜单">${svgIcon('menu', 20)}</button>
      <div class="ab-title">复习</div>
      <div class="abbar-right">
        <button type="button" class="ab-btn" id="btn-deck-add" title="新建复习卡片">${svgIcon('plus', 20)}</button>
        <button type="button" class="ab-btn" id="btn-relation-tree" title="关系树" aria-label="关系树">${svgIcon('relation-tree', 20)}</button>
        <button type="button" class="ab-btn ab-btn-zone" id="btn-zone-switch" title="切换区域">
          <svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m12.83 2.18a2 2 0 0 0-1.66 0L2.6 6.08a1 1 0 0 0 0 1.83l8.58 3.91a2 2 0 0 0 1.66 0l8.58-3.9a1 1 0 0 0 0-1.83Z"/><path d="m22 17.65-9.17 4.16a2 2 0 0 1-1.66 0L2 17.65"/><path d="m22 12.65-9.17 4.16a2 2 0 0 1-1.66 0L2 12.65"/></svg>
        </button>
      </div>
    </div>
    <div class="scroll-area">
      <div class="tree-header">
        <span class="tree-header-title">记忆树</span>
        <button type="button" class="tree-header-btn" id="btn-deck-collapse" title="全部折叠">${svgIcon('chevrons-in', 17)}</button>
      </div>
      <div class="zone-tree-list mobile-tree">
        ${rows.length ? rows.join('') : '<div class="empty-hint">暂无牌组</div>'}
      </div>
    </div>
    <nav class="todo-toolbar" aria-label="复习操作">
      <button type="button" data-deck-bar="view">查看</button>
      <button type="button" data-deck-bar="move">移至</button>
      <button type="button" data-deck-bar="study">复习</button>
    </nav>
    ${renderZoneSheet()}
  `;
}

/** 牌组层级：按 parentId 归树，顺序沿用接口返回顺序，文件夹计数换成牌组的 新/学/待复习 三色数字。 */
function buildDeckTree() {
  const { decks } = state.deckData;
  const idSet = new Set(decks.map((d) => d.id));
  const nodes = new Map();
  decks.forEach((d, index) => {
    nodes.set(d.id, {
      id: d.id,
      kind: 'folder',
      title: d.title,
      parentId: d.parentId && idSet.has(d.parentId) ? d.parentId : null,
      position: index,
      trailing: ankiCounts(d.counts || { new: 0, learning: 0, review: 0 }),
    });
  });
  const children = new Map();
  for (const node of nodes.values()) {
    const list = children.get(node.parentId) || [];
    list.push(node);
    children.set(node.parentId, list);
  }
  for (const list of children.values()) list.sort((a, b) => a.position - b.position);
  return { nodes, children };
}

/* ===== 2. 牌组概览（Anki StudyOptions） ===== */
function renderOverviewScreen() {
  const isAll = state.selectedDeckId === '__all__';
  const target = isAll
    ? state.deckData.totals
    : (state.deckData.decks.find((d) => d.id === state.selectedDeckId)?.counts || { new: 0, learning: 0, review: 0 });
  const dueTotal = target.new + target.learning + target.review;

  return `
    <div class="appbar">
      <button type="button" class="ab-btn" id="btn-back-decks">${svgIcon('corner-up-left', 20)}</button>
      <div class="appbar-title">${esc(state.selectedDeckTitle)}</div>
    </div>
    <div class="scroll-area">
      <div class="study-options">
        <h2 class="so-title">${esc(state.selectedDeckTitle)}</h2>
        <div class="so-table">
          <div class="so-row"><span>新卡片</span><span class="${target.new ? 'c-new' : 'c-zero'}">${target.new}</span></div>
          <div class="so-row"><span>学习中</span><span class="${target.learning ? 'c-learn' : 'c-zero'}">${target.learning}</span></div>
          <div class="so-row"><span>待复习</span><span class="${target.review ? 'c-rev' : 'c-zero'}">${target.review}</span></div>
        </div>
        <button type="button" class="so-start-btn" id="btn-start-review" ${dueTotal === 0 ? 'disabled' : ''}>
          ${dueTotal > 0 ? '开始复习' : '今日已完成'}
        </button>
        <button type="button" class="so-sub-btn" id="btn-open-browse">
          浏览此牌组卡片
        </button>
      </div>
    </div>
  `;
}

/** 牌组列表与牌组概览的交互绑定。 */
function deckTitleOf(id) {
  return (state.deckData.decks || []).find((deck) => deck.id === id)?.title || '全部牌组';
}

function bindDeckEvents() {
  appEl.querySelector('#btn-deck-add')?.addEventListener('click', () => {
    handleQuickCreateCard('review');
  });

  appEl.querySelector('#btn-deck-collapse')?.addEventListener('click', () => {
    const parents = [...new Set((state.deckData.decks || []).map((d) => d.parentId).filter(Boolean))];
    const collapseAll = parents.some((id) => !state.collapsedDecks.has(id));
    state.collapsedDecks = new Set(collapseAll ? parents : []);
    render();
  });

  appEl.querySelectorAll('[data-deck-id]').forEach((row) => {
    row.addEventListener('click', () => {
      openOverview(row.getAttribute('data-deck-id'), row.getAttribute('data-deck-title'));
    });
  });

  // 没选中牌组时，查看与复习都作用于全部牌组
  appEl.querySelectorAll('[data-deck-bar]').forEach((btn) => {
    btn.addEventListener('click', () => {
      const action = btn.getAttribute('data-deck-bar');
      if (action === 'move') return beginMove();
      const deckId = state.selectedDeckId || '__all__';
      const title = deckId === '__all__' ? '全部牌组' : deckTitleOf(deckId);
      if (action === 'view') void openOverview(deckId, title);
      if (action === 'study') void startReview(deckId);
    });
  });

  appEl.querySelector('#btn-back-decks')?.addEventListener('click', async () => {
    state.screen = 'decks';
    await loadDecks();
  });

  appEl.querySelector('#btn-start-review')?.addEventListener('click', () => {
    startReview(state.selectedDeckId);
  });

  appEl.querySelector('#btn-open-browse')?.addEventListener('click', () => {
    openBrowse(state.selectedDeckId, 'overview');
  });
}

// 复习区卡片浏览器：列值取值、筛选排序与列表渲染

/* ===== 3. 1:1 AnkiDroid 卡片浏览器（CardBrowser） ===== */
function getBrowseColValue(card, col) {
  if (col === 'title') return card.title;
  if (col === 'question') return card.questionSnippet || card.title;
  if (col === 'answer') return card.answerSnippet || '—';
  if (col === 'due') return card.dueText || card.statusLabel;
  if (col === 'status') return card.statusLabel;
  if (col === 'deck') return card.deckTitle;
  if (col === 'tags') return card.tagsText || '—';
  return '';
}

function getFilteredBrowseCards() {
  const q = state.browseQuery.trim().toLowerCase();
  let list = state.browseCards.filter((c) => {
    if (state.browseFilter === 'paused' && c.status !== 'paused') return false;
    if (state.browseFilter === 'hold' && c.status !== 'hold') return false;
    if (state.browseFilter === 'blocked' && !c.blocked) return false;
    if (state.browseFilter === 'leech' && !c.tags.some((t) => t.raw === 'leech')) return false;
    if (!q) return true;
    return (
      c.title.toLowerCase().includes(q) ||
      (c.questionSnippet || '').toLowerCase().includes(q) ||
      (c.answerSnippet || '').toLowerCase().includes(q) ||
      (c.tagsText || '').toLowerCase().includes(q) ||
      c.deckTitle.toLowerCase().includes(q)
    );
  });

  if (state.browseSort === 'title') {
    list = [...list].sort((a, b) => a.title.localeCompare(b.title, 'zh-CN'));
  } else if (state.browseSort === 'due') {
    list = [...list].sort((a, b) => (a.dueAt || 0) - (b.dueAt || 0));
  } else if (state.browseSort === 'deck') {
    list = [...list].sort((a, b) => a.deckTitle.localeCompare(b.deckTitle, 'zh-CN'));
  }
  return list;
}

function renderBrowseScreen() {
  const decks = state.deckData.decks || [];
  const filtered = getFilteredBrowseCards();
  const filterLabels = {
    all: '',
    paused: '筛选：待办暂停',
    hold: '筛选：留存判断',
    blocked: '筛选：先修锁定',
    leech: '筛选：leech',
  };

  const col1Labels = { title: '标题', question: '问题', answer: '答案', tags: '标签' };
  const col2Labels = { due: '到期', status: '状态', deck: '牌组', answer: '答案', tags: '标签' };
  const activeDeckTitle = state.browseDeckId === '__all__'
    ? '全部牌组'
    : (decks.find((d) => d.id === state.browseDeckId)?.title || '全部牌组');

  const rowsHtml = filtered.map((c) => {
    const rowCls = c.status === 'paused' ? 'is-paused' : c.status === 'hold' ? 'is-hold' : c.blocked ? 'is-blocked' : '';
    return `
      <div class="cb-row ${rowCls}" data-open-card="${esc(c.id)}">
        <div class="cb-cell">${esc(getBrowseColValue(c, state.browseCol1))}</div>
        <div class="cb-cell cb-cell-right">${esc(getBrowseColValue(c, state.browseCol2))}</div>
      </div>
    `;
  }).join('');

  return `
    <div class="appbar">
      ${state.browseReturnScreen === 'overview'
        ? `<button type="button" class="ab-btn" id="btn-browse-back">${svgIcon('corner-up-left', 20)}</button>`
        : `<button type="button" class="ab-btn" id="btn-drawer">${svgIcon('menu', 20)}</button>`}
      ${state.browseSearchOpen ? `
        <input type="text" class="appbar-search" id="cb-search-input" placeholder="搜索卡片、答案、标签..." value="${esc(state.browseQuery)}" />
        <button type="button" class="ab-btn" id="btn-cb-search-close">${svgIcon('x', 18)}</button>
      ` : `
        <button type="button" class="appbar-dropdown-btn" id="btn-cb-deck">
          <span>${esc(activeDeckTitle)}</span>
          <span class="dd-caret">▾</span>
        </button>
        <div class="appbar-spacer"></div>
        <button type="button" class="ab-btn" id="btn-cb-search" title="搜索">⌕</button>
        <button type="button" class="ab-btn" id="btn-cb-sort" title="排序">⇅</button>
        <button type="button" class="ab-btn" id="btn-cb-filter" title="筛选">${svgIcon('more-vertical', 18)}</button>
      `}
    </div>
    ${state.browseFilter !== 'all' ? `
      <div class="cb-filter-strip">
        <span>${filterLabels[state.browseFilter]}</span>
        <button type="button" class="cb-filter-clear" id="btn-cb-clear-filter">清除</button>
      </div>
    ` : ''}
    <div class="cb-col-header">
      <button type="button" class="cb-col-btn" id="btn-cb-col1">
        <span>${col1Labels[state.browseCol1]}</span>
        <span class="dd-caret">▾</span>
      </button>
      <button type="button" class="cb-col-btn" id="btn-cb-col2">
        <span>${col2Labels[state.browseCol2]}</span>
        <span class="dd-caret">▾</span>
      </button>
    </div>
    <div class="scroll-area">
      ${rowsHtml || '<div class="empty-box"><p>没有符合条件的卡片</p></div>'}
    </div>
    <div class="cb-status-bar">
      <span>共 ${filtered.length} 张卡片</span>
      <span>淡黄=暂停 · 淡紫=留存</span>
    </div>
  `;
}

/** 卡片浏览器的列选择、搜索、排序、筛选与打开卡片绑定。 */
function bindBrowseEvents() {
  // AnkiDroid CardBrowser 交互
  appEl.querySelector('#btn-browse-back')?.addEventListener('click', async () => {
    await openOverview(state.selectedDeckId, state.selectedDeckTitle);
  });

  appEl.querySelector('#btn-cb-deck')?.addEventListener('click', () => {
    state.browsePopup = 'deck';
    renderOverlays();
  });

  appEl.querySelector('#btn-cb-col1')?.addEventListener('click', () => {
    state.browsePopup = 'col1';
    renderOverlays();
  });

  appEl.querySelector('#btn-cb-col2')?.addEventListener('click', () => {
    state.browsePopup = 'col2';
    renderOverlays();
  });

  appEl.querySelector('#btn-cb-search')?.addEventListener('click', () => {
    state.browseSearchOpen = true;
    render();
    document.getElementById('cb-search-input')?.focus();
  });

  appEl.querySelector('#btn-cb-search-close')?.addEventListener('click', () => {
    state.browseSearchOpen = false;
    state.browseQuery = '';
    render();
  });

  appEl.querySelector('#cb-search-input')?.addEventListener('input', (ev) => {
    state.browseQuery = ev.target.value;
    const pos = ev.target.selectionStart;
    render();
    const inp = document.getElementById('cb-search-input');
    if (inp) { inp.focus(); inp.setSelectionRange(pos, pos); }
  });

  appEl.querySelector('#btn-cb-sort')?.addEventListener('click', () => {
    state.browsePopup = 'sort';
    renderOverlays();
  });

  appEl.querySelector('#btn-cb-filter')?.addEventListener('click', () => {
    state.browsePopup = 'filter';
    renderOverlays();
  });

  appEl.querySelector('#btn-cb-clear-filter')?.addEventListener('click', () => {
    state.browseFilter = 'all';
    render();
  });

  appEl.querySelector('#cb-col1-select')?.addEventListener('change', (ev) => {
    state.browseCol1 = ev.target.value;
    render();
  });

  appEl.querySelector('#cb-col2-select')?.addEventListener('change', (ev) => {
    state.browseCol2 = ev.target.value;
    render();
  });

  appEl.querySelectorAll('[data-open-card]').forEach((el) => {
    el.addEventListener('click', () => openCardEditById(el.getAttribute('data-open-card')));
  });
}

// 同步设置页：状态总览、连接设置与对端设备管理

/* ===== 5. 同步设置页（对齐 PC 同步设置） ===== */
function renderSyncScreen() {
  const s = state.sync;
  if (!s) {
    return `
      <div class="appbar">
        <button type="button" class="ab-btn" id="btn-sync-back">←</button>
        <div class="appbar-title">同步设置</div>
      </div>
      <div class="scroll-area"><div class="empty-box"><p>正在加载同步配置…</p></div></div>
    `;
  }

  const statusText = !s.enabled ? '已停止同步' : s.connected ? '已连接' : '未连接';
  const lastOkText = s.lastOk ? new Date(s.lastOk).toLocaleTimeString('zh-CN') : '还没有成功同步过';

  return `
    <div class="appbar">
      <button type="button" class="ab-btn" id="btn-sync-back">←</button>
      <div class="appbar-title">同步设置</div>
    </div>
    <div class="scroll-area">
      <div class="sync-page">
        <div class="sync-actions">
          <button type="button" class="btn-flat" id="btn-sync-now" style="border-color:var(--accent);color:var(--accent);">立即同步</button>
          <button type="button" class="btn-flat" id="btn-sync-full">全量内容同步</button>
        </div>

        ${window.KasaneriInvitations?.request ? `
          <div class="sync-section">
            <div class="sync-section-title">资料库共享</div>
            <div>设置一个桌面地址和相同的同步口令，再打开接收。接受邀请后仍需单独确认回溯。</div>
            <div class="sync-actions">
              <button type="button" class="btn-flat" id="btn-invitation">接收或处理邀请</button>
            </div>
          </div>
        ` : ''}
        ${(s.restoreBlocked || s.sharedRestore) && window.KasaneriRecovery?.request ? `
          <div class="sync-confirm-box">
            <strong>${s.restoreBlocked ? '桌面资料库已回溯或恢复记录不一致' : '已确认资料库共享'}</strong>
            <div>${s.restoreBlocked ? '普通同步已暂停。' : ''}如桌面已分发回溯快照，可先备份本机资料库，再应用该快照。</div>
            <div class="sync-actions">
              <button type="button" class="btn-flat" id="btn-review-restore">核对整库回溯</button>
            </div>
          </div>
        ` : ''}
        ${state.syncFullConfirm ? `
          <div class="sync-confirm-box">
            <div>会扫描本机全部卡片、补建缺失的内容版本，并立即同步一轮。确定继续？</div>
            <div class="sync-actions">
              <button type="button" class="btn-flat" id="btn-sync-full-cancel">取消</button>
              <button type="button" class="btn-flat" id="btn-sync-full-ok" style="background:var(--accent);color:#fff;border-color:var(--accent);">确定</button>
            </div>
          </div>
        ` : ''}

        <div class="sync-section">
          <div class="sync-section-title">状态</div>
          <div class="sync-row"><span class="sync-row-label">状态</span><span class="sync-row-val ${s.enabled && s.connected ? 'ok' : ''}">${statusText}</span></div>
          <div class="sync-row"><span class="sync-row-label">上次成功</span><span class="sync-row-val">${esc(lastOkText)}</span></div>
          <div class="sync-row"><span class="sync-row-label">设备名</span><span class="sync-row-val">${esc(s.deviceName)}</span></div>
          <div class="sync-row"><span class="sync-row-label">${s.pairingId ? '配对 ID' : '本机 ID'}</span><span class="sync-row-val" style="user-select:all;-webkit-user-select:all">${esc(s.pairingId || s.deviceId)}</span></div>
          ${s.pairingId && s.deviceId !== s.pairingId ? `<div class="sync-row"><span class="sync-row-label">原同步 ID</span><span class="sync-row-val">${esc(s.deviceId)}</span></div>` : ''}
          <div class="sync-row"><span class="sync-row-label">累计</span><span class="sync-row-val">拉取 ${s.pulled} 条 · 推送 ${s.pushed} 条</span></div>
          <div class="sync-row"><span class="sync-row-label">冲突 / 失败</span><span class="sync-row-val">${s.conflicts} 冲突 · ${s.failures} 失败</span></div>
        </div>

        <div class="sync-section">
          <div class="sync-section-title">连接</div>
          <div class="sync-row" id="row-sync-enable" style="cursor:pointer;">
            <span class="sync-row-label">启用同步</span>
            <span class="switch-pill ${s.enabled ? 'on' : ''}"></span>
          </div>
          <div class="sync-row">
            <span class="sync-row-label">监听端口</span>
            <input type="number" class="sync-input-inline" id="sync-port-input" value="${esc(s.port)}" min="1024" max="65535" />
          </div>
          <div class="sync-row">
            <span class="sync-row-label">同步口令</span>
            <div style="display:flex;gap:6px;align-items:center;">
              <input type="password" class="sync-input-inline" id="sync-pass-input" style="width:130px;" placeholder="${s.hasPassphrase ? '已保存，输入可更换' : '两端填写相同口令'}" />
              ${s.hasPassphrase ? '<button type="button" class="ab-btn ab-btn-text" id="btn-sync-clear-pass" style="height:30px;font-size:12px;">清除</button>' : ''}
            </div>
          </div>
          <div class="sync-row">
            <span class="sync-row-label">本机设备名</span>
            <input type="text" class="sync-input-inline" id="sync-name-input" value="${esc(s.deviceName)}" placeholder="例如：安卓手机" />
          </div>
        </div>

        <div class="sync-section">
          <div class="sync-section-title">对端设备（支持局域网 + Tailscale 多地址）</div>
          ${s.peers.length === 0 ? '<div class="sync-row"><span class="sync-row-label">尚未添加对端设备</span></div>' : ''}
          ${s.peers.map((p, idx) => `
            <div class="sync-peer-item">
              <div class="sync-peer-head">
                <span>${esc(p.name)}</span>
                <button type="button" class="ab-btn ab-btn-text" data-del-peer="${idx}" style="height:28px;font-size:12px;color:var(--anki-learn);">删除</button>
              </div>
              ${p.addresses.map((addr) => `<div class="sync-peer-addr">${esc(addr)}</div>`).join('')}
            </div>
          `).join('')}
          <div class="sync-add-peer">
            <input type="text" class="text-input" id="sync-peer-name" placeholder="设备名（如：台式机 / 笔记本）" value="${esc(state.syncNewPeerName)}" />
            <input type="text" class="text-input" id="sync-peer-addr" placeholder="地址（多个用逗号分隔，如 192.168.1.5:38641）" value="${esc(state.syncNewPeerAddr)}" />
            <button type="button" class="btn-flat" id="btn-sync-add-peer">添加对端设备</button>
          </div>
        </div>
      </div>
    </div>
  `;
}

// 原生确认前后都重新读取当前页面状态。浮层、文件选择和未提交的对端输入会阻止换库。
window.__kasaneriInvitationReady = () => Boolean(
  state.screen === 'sync' && !state.busy && !state.syncFullConfirm &&
  !pendingAttachment && !state.syncNewPeerName && !state.syncNewPeerAddr &&
  !backLayers.some(key => state[key]) && !document.getElementById('discard-edit')
);

window.__kasaneriRecoveryReady = () => Boolean(
  window.__kasaneriInvitationReady() && (state.sync?.restoreBlocked || state.sync?.sharedRestore)
);

window.__kasaneriRefreshSharing = async () => {
  if (!window.__kasaneriInvitationReady()) return;
  try {
    const res = await api.syncStatus();
    if (!window.__kasaneriInvitationReady()) return;
    state.sync = res.sync;
    render();
  } catch (err) { showToast(err.message); }
};

async function showSyncFailure(err) {
  if (window.KasaneriRecovery && state.screen === 'sync') {
    try {
      const res = await api.syncStatus();
      if (res.sync?.restoreBlocked && state.screen === 'sync') {
        state.sync = res.sync;
        render();
      }
    } catch { /* 保留本次同步的错误提示。 */ }
  }
  showToast(err.message);
}

/** 同步设置页的交互绑定。 */
function bindSyncEvents() {
  appEl.querySelector('#btn-invitation')?.addEventListener('click', () => {
    if (!window.__kasaneriInvitationReady()) return showToast('请先保存编辑或完成其他操作');
    window.KasaneriInvitations.request();
  });
  appEl.querySelector('#btn-review-restore')?.addEventListener('click', () => {
    if (!window.__kasaneriRecoveryReady()) return showToast('请先保存编辑、完成文件选择或关闭其他操作');
    window.KasaneriRecovery.request();
  });
  appEl.querySelector('#btn-sync-back')?.addEventListener('click', async () => {
    state.screen = 'decks';
    await loadDecks();
  });
  appEl.querySelector('#btn-sync-now')?.addEventListener('click', async () => {
    try {
      const res = await api.syncRun(false);
      state.sync = res.sync;
      showToast('同步完成');
      render();
    } catch (err) {
      await showSyncFailure(err);
    }
  });
  appEl.querySelector('#btn-sync-full')?.addEventListener('click', () => {
    state.syncFullConfirm = true;
    render();
  });
  appEl.querySelector('#btn-sync-full-cancel')?.addEventListener('click', () => {
    state.syncFullConfirm = false;
    render();
  });
  appEl.querySelector('#btn-sync-full-ok')?.addEventListener('click', async () => {
    state.syncFullConfirm = false;
    try {
      const res = await api.syncRun(true);
      state.sync = res.sync;
      showToast('全量内容同步完成');
      render();
    } catch (err) {
      await showSyncFailure(err);
    }
  });
  appEl.querySelector('#row-sync-enable')?.addEventListener('click', async () => {
    if (!state.sync) return;
    const res = await api.syncConfig({ enabled: !state.sync.enabled });
    state.sync = res.sync;
    render();
  });
  appEl.querySelector('#sync-port-input')?.addEventListener('change', async (ev) => {
    const res = await api.syncConfig({ port: Number(ev.target.value) || 38641 });
    state.sync = res.sync;
    showToast('端口已保存');
    render();
  });
  appEl.querySelector('#sync-pass-input')?.addEventListener('change', async (ev) => {
    const val = ev.target.value;
    if (!val) return;
    const res = await api.syncConfig({ passphrase: val });
    state.sync = res.sync;
    showToast('同步口令已保存');
    render();
  });
  appEl.querySelector('#btn-sync-clear-pass')?.addEventListener('click', async () => {
    const res = await api.syncConfig({ passphrase: '' });
    state.sync = res.sync;
    showToast('已清除同步口令');
    render();
  });
  appEl.querySelector('#sync-name-input')?.addEventListener('change', async (ev) => {
    const res = await api.syncConfig({ deviceName: ev.target.value });
    state.sync = res.sync;
    showToast('设备名已保存');
    render();
  });
  appEl.querySelector('#sync-peer-name')?.addEventListener('input', (ev) => { state.syncNewPeerName = ev.target.value; });
  appEl.querySelector('#sync-peer-addr')?.addEventListener('input', (ev) => { state.syncNewPeerAddr = ev.target.value; });
  appEl.querySelector('#btn-sync-add-peer')?.addEventListener('click', async () => {
    const addrs = state.syncNewPeerAddr.split(/[,，\s]+/).map((s) => s.trim()).filter(Boolean);
    if (!addrs.length) return showToast('请输入至少一个对端地址');
    const nextPeers = [...(state.sync?.peers || []), { name: state.syncNewPeerName.trim() || addrs[0], addresses: addrs }];
    const res = await api.syncConfig({ peers: nextPeers });
    state.sync = res.sync;
    state.syncNewPeerName = '';
    state.syncNewPeerAddr = '';
    showToast('已添加对端设备');
    render();
  });
  appEl.querySelectorAll('[data-del-peer]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const idx = Number(btn.getAttribute('data-del-peer'));
      const nextPeers = (state.sync?.peers || []).filter((_, i) => i !== idx);
      const res = await api.syncConfig({ peers: nextPeers });
      state.sync = res.sync;
      showToast('已删除对端设备');
      render();
    });
  });
}

// 复习页：卡片正文、答案与四档评分

/* ===== 4. AnkiDroid 复习页（Reviewer） ===== */
function renderReviewScreen() {
  const snap = state.snapshot;
  const item = snap?.item;
  const card = item?.card;
  const counts = snap?.counts || { new: 0, learning: 0, review: 0 };

  if (!item || !card) {
    return `
      <div class="appbar">
        <button type="button" class="ab-btn" id="btn-back-overview">${svgIcon('corner-up-left', 20)}</button>
        <div class="appbar-title">${esc(snap?.deckTitle || '复习')}</div>
        <button type="button" class="ab-btn" id="btn-undo" title="撤销" ${snap?.canUndo ? '' : 'disabled'}>${svgIcon('undo', 18)}</button>
      </div>
      <div class="scroll-area">
        <div class="empty-box">
          <h3>恭喜！当前牌组已完成</h3>
          <p>本次已完成 ${snap?.completed || 0} 张卡片</p>
          <button type="button" class="so-start-btn" id="btn-done-back">返回牌组</button>
        </div>
      </div>
    `;
  }

  const previews = item.previews || {};
  const gradeDefs = [
    { rating: 1, label: '重来', cls: 'again', time: previews[1] || '' },
    { rating: 2, label: '困难', cls: 'hard', time: previews[2] || '' },
    { rating: 3, label: '良好', cls: 'good', time: previews[3] || '' },
    { rating: 4, label: '简单', cls: 'easy', time: previews[4] || '' },
  ];

  const activeState = item.state;
  const prereqCount = card.prerequisites?.cards?.length || 0;
  const visibleTags = (card.tags || []).filter((t) => t.raw !== 'buried');

  return `
    <div class="appbar">
      <button type="button" class="ab-btn" id="btn-back-overview">${svgIcon('corner-up-left', 20)}</button>
      <div class="appbar-title">${esc(snap.deckTitle)}</div>
      <button type="button" class="ab-btn" id="btn-undo" title="撤销" ${snap.canUndo ? '' : 'disabled'}>${svgIcon('undo', 18)}</button>
      <button type="button" class="ab-btn ab-btn-text" id="btn-memory-tree" title="记忆树">记忆树</button>
      <button type="button" class="ab-btn" id="btn-overflow" title="更多">${svgIcon('more-vertical', 18)}</button>
    </div>
    <div class="reviewer-bar">
      <div class="reviewer-counts">
        <span class="${counts.new ? 'c-new' : 'c-zero'} ${activeState === 'new' ? 'is-active' : ''}">${counts.new}</span>
        <span class="${counts.learning ? 'c-learn' : 'c-zero'} ${activeState === 'learning' ? 'is-active' : ''}">${counts.learning}</span>
        <span class="${counts.review ? 'c-rev' : 'c-zero'} ${activeState === 'review' ? 'is-active' : ''}">${counts.review}</span>
      </div>
      <div class="reviewer-meta">
        ${prereqCount > 0 ? `<span>先修 ${prereqCount}</span>` : ''}
      </div>
    </div>
    <div class="scroll-area">
      <div class="card-canvas">
        <div class="card-subtle-head">
          <div class="card-title-line">${esc(card.title)}</div>
          ${visibleTags.length ? `
            <div class="card-tags-line">
              ${visibleTags.map((t) => `<span class="tag-chip ${t.raw === 'leech' ? 'leech' : t.raw === 'hold' ? 'hold' : ''}">${esc(t.label)}</span>`).join('')}
            </div>
          ` : ''}
        </div>
        <div class="md-body">${card.contentHtml}</div>
        ${state.answerShown ? `
          <hr class="anki-answer-hr" />
          <div class="md-body">${card.answerHtml || '<p style="color:var(--text-muted)">（无答案内容）</p>'}</div>
        ` : ''}
      </div>
    </div>
    <div class="anki-bottom-bar">
      ${state.answerShown ? `
        <div class="anki-grade-bar">
          ${gradeDefs.map((g) => `
            <button type="button" class="anki-grade-btn ${g.cls}" data-grade="${g.rating}">
              <span class="g-time">${esc(g.time)}</span>
              <span class="g-name">${g.label}</span>
            </button>
          `).join('')}
        </div>
      ` : `
        <button type="button" class="anki-show-btn" id="btn-show-answer">显示答案</button>
      `}
    </div>
  `;
}

/** 复习页的显示答案、评分、撤销与记忆树绑定。 */
function bindReviewEvents() {
  // Reviewer 交互
  appEl.querySelector('#btn-back-overview')?.addEventListener('click', () => {
    openOverview(state.selectedDeckId, state.selectedDeckTitle);
  });

  appEl.querySelector('#btn-done-back')?.addEventListener('click', async () => {
    state.screen = 'decks';
    await loadDecks();
  });

  appEl.querySelector('#btn-show-answer')?.addEventListener('click', () => {
    state.answerShown = true;
    render();
    requestAnimationFrame(() => {
      document.querySelector('.anki-answer-hr')?.scrollIntoView({ behavior: 'smooth', block: 'start' });
    });
  });

  appEl.querySelectorAll('[data-grade]').forEach((btn) => {
    btn.addEventListener('click', () => {
      handleGrade(Number(btn.getAttribute('data-grade')));
    });
  });

  appEl.querySelector('#btn-undo')?.addEventListener('click', handleUndo);

  appEl.querySelector('#btn-memory-tree')?.addEventListener('click', () => {
    const card = state.snapshot?.item?.card;
    if (card) openMemoryTree(card.id, card.title, 'prerequisite');
  });

  appEl.querySelector('#btn-overflow')?.addEventListener('click', () => {
    state.overflowOpen = true;
    renderOverlays();
  });

}

// 设置页：外观分组（夜间模式）等本机显示偏好

function renderSettingsScreen() {
  const isDark = document.body.dataset.theme === 'dark';
  return `
    <div class="appbar">
      <button type="button" class="ab-btn" id="btn-settings-back" title="返回">←</button>
      <div class="ab-title">设置</div>
    </div>
    <div class="scroll-area">
      <div class="settings-group">
        <div class="settings-group-title">外观</div>
        <div class="settings-row" id="row-setting-theme" style="cursor:pointer;">
          <span>夜间模式</span>
          <span class="switch-pill ${isDark ? 'on' : ''}"></span>
        </div>
      </div>
    </div>
  `;
}

/** 设置页交互：夜间模式切换后同步预览工具条文案。 */
function bindSettingsEvents() {
  appEl.querySelector('#btn-settings-back')?.addEventListener('click', () => {
    state.screen = 'decks';
    void loadDecks();
  });
  appEl.querySelector('#row-setting-theme')?.addEventListener('click', () => {
    const next = document.body.dataset.theme === 'light' ? 'dark' : 'light';
    document.body.dataset.theme = next;
    syncSystemBars();
    const devBtn = document.getElementById('btn-dev-theme');
    if (devBtn) devBtn.textContent = next === 'light' ? '深色模式' : '浅色模式';
    render();
    showToast(next === 'dark' ? '已切换夜间模式' : '已切回浅色模式');
  });
}

// 牌组复习参数：设置页里可编辑的那一块（键名与范围对齐 src/settings 的 REVIEW_KEYS / normalizeSettings）

const DECK_FIELDS = [
  { key: 'desiredRetention', label: '目标留存', kind: 'percent', min: 70, max: 99 },
  { key: 'maximumInterval', label: '最大间隔', kind: 'int', min: 1, max: 36500, unit: '天' },
  { key: 'newPerDay', label: '每日新卡', kind: 'limit', min: 0, max: 10000, unit: '张' },
  { key: 'reviewPerDay', label: '每日复习', kind: 'limit', min: 0, max: 10000, unit: '张' },
  { key: 'learningSteps', label: '学习步长', kind: 'steps', hint: '如 1m 10m' },
  { key: 'relearningSteps', label: '重学步长', kind: 'steps', hint: '如 10m' },
  { key: 'enableShortTerm', label: '短期复习', kind: 'switch' },
  { key: 'fsrsVersion', label: 'FSRS 版本', kind: 'choice', options: ['FSRS-6', 'FSRS-7'] },
];

/** 把接口返回的参数压成手机端控件用的原始值（步长是空格串，上限空串表示不限）。 */
function deckFieldsFrom(source) {
  const src = source || {};
  const out = {};
  for (const field of DECK_FIELDS) {
    const raw = src[field.key];
    if (field.kind === 'steps') out[field.key] = Array.isArray(raw) ? raw.join(' ') : '';
    else if (field.kind === 'percent') out[field.key] = Math.round((Number(raw) || 0.9) * 100);
    else if (field.kind === 'switch') out[field.key] = raw !== false;
    else if (field.kind === 'choice') out[field.key] = raw === 'FSRS-7' ? 'FSRS-7' : 'FSRS-6';
    else out[field.key] = raw === null || raw === undefined ? '' : String(raw);
  }
  return out;
}

/** 控件的原始值 → 可比较的规范值（同时用于「已改」标记和提交体）。 */
function canonDeckValue(field, raw) {
  if (field.kind === 'percent') return Math.round(Number(raw) || 0) / 100;
  if (field.kind === 'int') return raw === '' ? null : Math.round(Number(raw));
  if (field.kind === 'limit') return raw === '' || raw === null ? null : Math.round(Number(raw));
  if (field.kind === 'steps') return String(raw || '').split(/[\s,]+/).filter(Boolean);
  if (field.kind === 'switch') return raw !== false;
  return String(raw || '');
}

// 未在表单展示的参数由保存逻辑从原覆盖中保留。
function activeDeckFields() {
  return DECK_FIELDS;
}

function isDeckFieldChanged(field, fields, baseline) {
  return (
    JSON.stringify(canonDeckValue(field, fields?.[field.key])) !==
    JSON.stringify(canonDeckValue(field, baseline?.[field.key]))
  );
}

/** 单个参数行：按 kind 出步进器 / 数字框 / 文本 / 开关 / 分段。 */
function renderDeckRow(field, settings) {
  const { fields, baseline } = settings;
  const changed = isDeckFieldChanged(field, fields, baseline);
  const label = `<span class="deck-label">${esc(field.label)}<i class="deck-tag${changed ? ' is-on' : ''}" data-deck-tag="${field.key}">已改</i></span>`;
  const value = fields[field.key];
  if (field.kind === 'percent') {
    const pct = Math.round(Number(value) || 0);
    return `<div class="settings-row" data-deck-row="${field.key}">${label}
      <span class="deck-step">
        <button type="button" class="step-btn" data-deck-step="${field.key}:-1" ${pct <= field.min ? 'disabled' : ''}>−</button>
        <span class="step-field">
          <input type="text" inputmode="numeric" class="step-input" data-deck-percent="${field.key}" value="${pct}" maxlength="2" />
          <i class="step-suffix">%</i>
        </span>
        <button type="button" class="step-btn" data-deck-step="${field.key}:1" ${pct >= field.max ? 'disabled' : ''}>＋</button>
      </span>
    </div>`;
  }
  if (field.kind === 'int' || field.kind === 'limit') {
    return `<div class="settings-row settings-row-input" data-deck-row="${field.key}">${label}
      <span class="deck-num-wrap">
        <input type="number" inputmode="numeric" class="text-input deck-num" data-deck-num="${field.key}"
          value="${esc(value)}" min="${field.min}" max="${field.max}" placeholder="${field.kind === 'limit' ? '不限' : ''}" />
        <span class="deck-unit">${esc(field.unit || '')}</span>
      </span>
    </div>`;
  }
  if (field.kind === 'steps') {
    return `<div class="settings-row settings-row-input" data-deck-row="${field.key}">${label}
      <input type="text" class="text-input deck-text" data-deck-text="${field.key}" value="${esc(value)}" placeholder="${esc(field.hint || '')}" />
    </div>`;
  }
  if (field.kind === 'switch') {
    const on = value !== false;
    return `<div class="settings-row" data-deck-row="${field.key}">${label}
      <button type="button" class="deck-switch${on ? ' is-on' : ''}" data-deck-switch="${field.key}" role="switch" aria-checked="${on}"><i></i></button>
    </div>`;
  }
  return `<div class="settings-row" data-deck-row="${field.key}">${label}
    <span class="deck-seg">${field.options
      .map(
        (option) =>
          `<button type="button" class="seg-btn${value === option ? ' is-on' : ''}" data-deck-choice="${field.key}" data-value="${option}">${esc(option)}</button>`,
      )
      .join('')}</span>
  </div>`;
}

/** 校验并收集要提交的 overrides：只带与继承基线不同的字段，全一致就传 null 表示恢复继承。 */
function collectDeckOverrides() {
  const { fields, baseline, data } = zoneNode.settings;
  if (!fields || !data?.effective) return { overrides: null, dirty: false };
  const overrides = { ...data.overrides };
  for (const field of activeDeckFields()) {
    const value = canonDeckValue(field, fields[field.key]);
    if (field.kind === 'percent') {
      if (!Number.isFinite(value) || value < field.min / 100 || value > field.max / 100)
        return { error: `${field.label}需在 ${field.min}%–${field.max}% 之间` };
    } else if (field.kind === 'int') {
      if (!Number.isInteger(value) || value < field.min || value > field.max)
        return { error: `${field.label}需为 ${field.min}–${field.max} 的整数` };
    } else if (field.kind === 'limit') {
      if (value !== null && (!Number.isInteger(value) || value < field.min || value > field.max))
        return { error: `${field.label}留空表示不限，或填 0–${field.max}` };
    } else if (field.kind === 'steps') {
      if (value.length > 20) return { error: `${field.label}最多 20 步` };
      const bad = value.find((step) => !/^\d+(?:\.\d+)?[smhd]$/.test(step));
      if (bad) return { error: `${field.label}的「${bad}」不是合法步长（如 1m 10m）` };
    }
    const original = data.effective[field.key];
    if (Object.hasOwn(overrides, field.key) && JSON.stringify(value) === JSON.stringify(original)) continue;
    if (isDeckFieldChanged(field, fields, baseline)) overrides[field.key] = value;
    else delete overrides[field.key];
  }
  const next = Object.keys(overrides).length ? overrides : null;
  return { overrides: next, dirty: JSON.stringify(next) !== JSON.stringify(data.overrides || null) };
}

/** 保存牌组选项：只提交与继承基线不同的参数，没改就提示。 */
async function submitNodeSettings() {
  const settings = zoneNode.settings;
  if (settings.saving || settings.optimizing) return;
  const collected = collectDeckOverrides();
  if (collected.error) return showToast(collected.error);
  if (!collected.dirty) return showToast('没有改动');
  settings.saving = true;
  render();
  try {
    const res = await fetch('/api/zone/config', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ id: settings.id, overrides: collected.overrides }),
    });
    const body = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(body.error || '保存失败');
    applyDeckConfig(body);
    settings.saving = false;
    showToast('已保存');
    render();
  } catch (err) {
    settings.saving = false;
    showToast(String(err.message || err));
    render();
  }
}

/** 把保存接口的返回灌回页面状态，避免整页重新加载。 */
function applyDeckConfig(body) {
  const settings = zoneNode.settings;
  settings.data = {
    ...settings.data,
    effective: body.effective || settings.data?.effective || null,
    inherited: body.inherited || null,
    inheritedFrom: body.inheritedFrom || settings.data?.inheritedFrom || null,
    overrides: body.overrides || null,
  };
  if (body.effective) {
    settings.fields = deckFieldsFrom(body.effective);
    settings.baseline = deckFieldsFrom(body.inherited || body.effective);
  }
}

/** 一键优化本牌组的 FSRS 权重：训练完直接写成该牌组的 fsrsWeights 覆盖。 */
async function optimizeDeckConfig() {
  const settings = zoneNode.settings;
  if (settings.optimizing || settings.saving) return;
  settings.optimizing = true;
  settings.optimizeNote = '';
  render();
  try {
    const res = await fetch('/api/zone/optimize', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ id: settings.id }),
    });
    const body = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(body.error || '优化失败');
    applyDeckConfig(body);
    settings.optimizing = false;
    settings.optimizeNote = `已用 ${Number(body.reviewCount) || 0} 条复习、${Number(body.cardCount) || 0} 张卡重算参数`;
    showToast('参数已优化');
    render();
  } catch (err) {
    settings.optimizing = false;
    settings.optimizeNote = '';
    showToast(String(err.message || err));
    render();
  }
}

/** 恢复继承：清掉本牌组全部覆盖。要点两次，防误触。 */
async function resetDeckOverrides() {
  const settings = zoneNode.settings;
  if (settings.saving) return;
  if (!settings.armedReset) {
    settings.armedReset = true;
    render();
    setTimeout(() => {
      if (!zoneNode.settings.armedReset) return;
      zoneNode.settings.armedReset = false;
      if (state.screen === 'nodeSettings') render();
    }, 4000);
    return;
  }
  settings.armedReset = false;
  settings.saving = true;
  render();
  try {
    const res = await fetch('/api/zone/config', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ id: settings.id, overrides: null }),
    });
    const body = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(body.error || '恢复失败');
    applyDeckConfig(body);
    settings.saving = false;
    showToast('已恢复继承');
    render();
  } catch (err) {
    settings.saving = false;
    showToast(String(err.message || err));
    render();
  }
}

/** 「已改」标记就地刷新，避免输入时整页重渲染丢焦点。 */
function refreshDeckTags() {
  const { fields, baseline } = zoneNode.settings;
  if (!fields) return;
  for (const field of activeDeckFields()) {
    const tag = appEl.querySelector(`[data-deck-tag="${field.key}"]`);
    if (tag) tag.classList.toggle('is-on', isDeckFieldChanged(field, fields, baseline));
  }
}

/** 百分比行的上下限收敛：输入框与 ± 键共用。 */
function clampPercent(field, value) {
  return Math.min(field.max, Math.max(field.min, Math.round(Number(value) || field.min)));
}

/** ± 键的禁用态就地同步，避免整页重渲染。 */
function syncStepButtons(key, field, value) {
  const dec = appEl.querySelector(`[data-deck-step="${key}:-1"]`);
  const inc = appEl.querySelector(`[data-deck-step="${key}:1"]`);
  if (dec) dec.disabled = value <= field.min;
  if (inc) inc.disabled = value >= field.max;
}

/** 参数控件的交互绑定（设置页渲染完调用）。 */
function bindDeckConfigEvents() {
  appEl.querySelector('#btn-node-settings-save')?.addEventListener('click', () => void submitNodeSettings());
  appEl.querySelector('#btn-deck-reset')?.addEventListener('click', () => void resetDeckOverrides());
  appEl.querySelector('#btn-deck-optimize')?.addEventListener('click', () => void optimizeDeckConfig());

  appEl.querySelectorAll('[data-deck-step]').forEach((btn) => {
    btn.addEventListener('click', () => {
      const [key, delta] = btn.getAttribute('data-deck-step').split(':');
      const field = DECK_FIELDS.find((item) => item.key === key);
      const settings = zoneNode.settings;
      if (!field || !settings.fields) return;
      const next = clampPercent(field, Number(settings.fields[key]) + Number(delta));
      settings.fields[key] = next;
      const input = appEl.querySelector(`[data-deck-percent="${key}"]`);
      if (input) input.value = String(next);
      syncStepButtons(key, field, next);
      refreshDeckTags();
    });
  });
  appEl.querySelectorAll('[data-deck-percent]').forEach((input) => {
    const key = input.getAttribute('data-deck-percent');
    const field = DECK_FIELDS.find((item) => item.key === key);
    if (!field) return;
    input.addEventListener('input', () => {
      zoneNode.settings.fields[key] = input.value.trim();
      refreshDeckTags();
    });
    input.addEventListener('blur', () => {
      const next = clampPercent(field, input.value);
      zoneNode.settings.fields[key] = next;
      input.value = String(next);
      syncStepButtons(key, field, next);
      refreshDeckTags();
    });
  });
  appEl.querySelectorAll('[data-deck-num]').forEach((input) => {
    input.addEventListener('input', () => {
      zoneNode.settings.fields[input.getAttribute('data-deck-num')] = input.value.trim();
      refreshDeckTags();
    });
  });
  appEl.querySelectorAll('[data-deck-text]').forEach((input) => {
    input.addEventListener('input', () => {
      zoneNode.settings.fields[input.getAttribute('data-deck-text')] = input.value;
      refreshDeckTags();
    });
  });
  appEl.querySelectorAll('[data-deck-switch]').forEach((btn) => {
    btn.addEventListener('click', () => {
      const key = btn.getAttribute('data-deck-switch');
      const settings = zoneNode.settings;
      settings.fields[key] = settings.fields[key] === false;
      const on = settings.fields[key] !== false;
      btn.classList.toggle('is-on', on);
      btn.setAttribute('aria-checked', String(on));
      refreshDeckTags();
    });
  });
  appEl.querySelectorAll('[data-deck-choice]').forEach((btn) => {
    btn.addEventListener('click', () => {
      const key = btn.getAttribute('data-deck-choice');
      zoneNode.settings.fields[key] = btn.getAttribute('data-value');
      btn.parentElement.querySelectorAll('.seg-btn').forEach((item) => item.classList.toggle('is-on', item === btn));
      refreshDeckTags();
    });
  });
}

// 文件夹 / 牌组的设置与统计：长按目录树上的文件夹或牌组进入

const zoneNode = {
  stats: { data: null, error: '', folderId: null, title: '' },
  settings: {
    data: null,
    error: '',
    zone: 'todo',
    id: '',
    saving: false,
    optimizing: false,
    optimizeNote: '',
    fields: null,
    baseline: null,
    armedReset: false,
  },
};

async function loadZoneStats(folderId = null, title = '') {
  zoneNode.stats = { data: null, error: '', folderId, title };
  state.screen = 'nodeStats';
  render();
  try {
    const params = new URLSearchParams({ days: '30' });
    if (folderId) params.set('folderId', folderId);
    const data = await fetch(`/api/stats?${params.toString()}`).then(async (res) => {
      const body = await res.json().catch(() => ({}));
      if (!res.ok || body.error) throw new Error(body.error || `统计加载失败 (${res.status})`);
      return body;
    });
    zoneNode.stats = { data, error: '', folderId, title: data.title || title };
    render();
  } catch (err) {
    zoneNode.stats.error = String(err.message || err);
    render();
  }
}

async function loadZoneSettings(zone, id, title = '') {
  zoneNode.settings = {
    data: null,
    error: '',
    zone,
    id,
    saving: false,
    optimizing: false,
    optimizeNote: '',
    fields: null,
    baseline: null,
    armedReset: false,
  };
  state.screen = 'nodeSettings';
  render();
  try {
    const params = new URLSearchParams({ zone, id });
    const data = await fetch(`/api/zone/config?${params.toString()}`).then(async (res) => {
      const body = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(body.error || `设置加载失败 (${res.status})`);
      return body;
    });
    zoneNode.settings.data = data;
    if (!data.path && title) zoneNode.settings.data.path = title;
    // 只有复习区的牌组真正吃 FSRS 参数；待办走阅读排程、体系无排程，给控件就是假按钮
    if (zone === 'review' && data.effective) {
      zoneNode.settings.fields = deckFieldsFrom(data.effective);
      zoneNode.settings.baseline = deckFieldsFrom(data.inherited || data.effective);
    }
    render();
  } catch (err) {
    zoneNode.settings.error = String(err.message || err);
    render();
  }
}

function renderNodeStatsScreen() {
  const { data, error, title } = zoneNode.stats;
  const summary = data?.summary || {};
  const daily = data?.daily || [];
  const ratings = data?.ratings || [];
  const forecast = (data?.forecast || []).slice(0, 7);
  const maxDaily = Math.max(1, ...daily.map((d) => Number(d.answers) || 0));
  const cells = [
    ['卡片总数', summary.total],
    ['检测卡', summary.tests],
    ['新卡', summary.newCards],
    ['已学', summary.learned],
    ['待办推送', summary.pushing],
    ['暂停', summary.suspended],
  ];
  const ratingTotal = ratings.reduce((sum, n) => sum + (Number(n) || 0), 0) || 1;
  return `
    <div class="appbar">
      <button type="button" class="ab-btn" id="btn-node-stats-back" title="返回">${svgIcon('corner-up-left', 20)}</button>
      <div class="ab-title">统计</div>
      <div class="abbar-right">
        <button type="button" class="ab-btn" id="btn-drawer" title="菜单">${svgIcon('menu', 20)}</button>
      </div>
    </div>
    <div class="scroll-area">
      <div class="node-title">${esc(data?.title || title || '全部牌组')}</div>
      ${error ? `<div class="empty-hint">${esc(error)}</div>` : ''}
      ${
        !data && !error
          ? '<div class="empty-hint">正在统计…</div>'
          : data
            ? `
        <div class="stat-grid">
          ${cells.map(([label, value]) => `<div class="stat-cell"><span class="stat-value">${Number(value) || 0}</span><span class="stat-label">${label}</span></div>`).join('')}
        </div>
        <div class="stat-section">
          <div class="stat-section-title">近 30 天复习</div>
          <div class="stat-bars">
            ${daily.length
              ? daily
                  .slice(-30)
                  .map(
                    (d) =>
                      `<div class="stat-bar" title="${esc(d.day)}：${Number(d.answers) || 0} 次"><span style="height:${Math.max(3, Math.round(((Number(d.answers) || 0) / maxDaily) * 46))}px"></span></div>`,
                  )
                  .join('')
              : '<div class="empty-hint">这段时间没有复习记录</div>'}
          </div>
        </div>
        <div class="stat-section">
          <div class="stat-section-title">评分分布</div>
          ${['重来', '困难', '良好', '简单']
            .map((label, index) => {
              const value = Number(ratings[index]) || 0;
              return `<div class="stat-row"><span>${label}</span><span class="stat-bar-inline"><i style="width:${Math.round((value / ratingTotal) * 100)}%"></i></span><span class="stat-num">${value}</span></div>`;
            })
            .join('')}
        </div>
        <div class="stat-section">
          <div class="stat-section-title">未来 7 天到期</div>
          ${forecast.length
            ? forecast.map((row) => `<div class="stat-row"><span>${esc(row.day)}</span><span class="stat-num">${Number(row.count) || 0}</span></div>`).join('')
            : '<div class="empty-hint">近期没有到期卡片</div>'}
        </div>
      `
            : ''
      }
    </div>
  `;
}

function renderNodeSettingsScreen() {
  const { data, error, saving, fields, armedReset, optimizing, optimizeNote } = zoneNode.settings;
  const editable = Boolean(data?.effective && fields);
  const reviewZone = zoneNode.settings.zone === 'review';
  const hint =
    zoneNode.settings.zone === 'todo'
      ? '待办按阅读排程走，这里的 FSRS 参数不影响它；卡片进了复习牌组才按牌组设置算。'
      : '这个文件夹没有复习参数，复习按卡片所在牌组走。';
  return `
    <div class="appbar">
      <button type="button" class="ab-btn" id="btn-node-settings-back" title="返回">${svgIcon('corner-up-left', 20)}</button>
      <div class="ab-title">${reviewZone ? '牌组选项' : '文件夹设置'}</div>
      <div class="abbar-right">
        ${editable ? '<button type="button" class="ab-btn" id="btn-node-settings-save" title="保存">✓</button>' : ''}
        <button type="button" class="ab-btn" id="btn-drawer" title="菜单">${svgIcon('menu', 20)}</button>
      </div>
    </div>
    <div class="scroll-area">
      ${error ? `<div class="empty-hint">${esc(error)}</div>` : ''}
      ${
        !data && !error
          ? '<div class="empty-hint">正在读取设置…</div>'
          : data
            ? `
        ${
          editable
            ? `<div class="settings-group">
                 <div class="settings-group-title">${esc(data.path || '')}${data.inheritedFrom ? `（继承自 ${esc(data.inheritedFrom)}）` : ''}</div>
                 ${activeDeckFields().map((field) => renderDeckRow(field, zoneNode.settings)).join('')}
               </div>
               <div class="deck-actions">
                 ${ANDROID_APP ? '' : `<button type="button" class="btn-flat" id="btn-deck-optimize"${optimizing ? ' disabled' : ''}>${optimizing ? '正在优化…' : '优化 FSRS 参数'}</button>`}
                 <button type="button" class="btn-flat${armedReset ? ' is-armed' : ''}" id="btn-deck-reset">${armedReset ? '确认恢复？' : '恢复继承'}</button>
               </div>
               <div class="deck-note">${
                 optimizing
                   ? '正在用这个牌组的复习记录重算权重，卡片多时可能要等一会儿。'
                   : optimizeNote
                     ? `${esc(optimizeNote)}，已写入本牌组。`
                     : '优化会用本牌组的复习记录重算 FSRS 权重；改动只作用于这个牌组，子牌组没单独设置时跟着它走。'
               }</div>`
            : `<div class="empty-hint">${hint}</div>`
        }
        ${saving ? '<div class="empty-hint">正在保存…</div>' : ''}
      `
            : ''
      }
    </div>
  `;
}

/** 新建子牌组 / 子文件夹：建完展开父级并刷新所在区。 */
async function submitZoneChild() {
  const sheet = state.childSheet;
  if (!sheet || sheet.saving) return;
  const title = (sheet.draft || '').trim();
  if (!title) return showToast('名称不能为空');
  sheet.saving = true;
  renderOverlays();
  try {
    const res = await fetch('/api/zone/create', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ zone: sheet.zone, parentId: sheet.parentId, title }),
    });
    const body = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(body.error || '创建失败');
    state.childSheet = null;
    // 建完把父级展开，否则新节点藏在折叠里看不到
    const collapsed =
      sheet.zone === 'review'
        ? state.collapsedDecks
        : sheet.zone === 'system'
          ? state.collapsedSystemFolders
          : state.collapsedTodoFolders;
    collapsed.delete(sheet.parentId);
    if (body.id) collapsed.delete(body.id);
    // 待办 / 体系树有行数上限，新节点可能落在上限之外，先标记它再刷新
    state.revealNodeId = body.id || null;
    if (body.id) {
      if (sheet.zone === 'review') state.selectedDeckId = body.id;
      else if (sheet.zone === 'system') state.selectedSystemId = body.id;
      else state.selectedTodoId = body.id;
    }
    showToast('已创建');
    if (sheet.zone === 'review') await loadDecks();
    else if (sheet.zone === 'system') await loadSystem();
    else await loadTodo();
    if (body.id) {
      appEl
        .querySelector(`[data-tree-node="${body.id}"]`)
        ?.scrollIntoView({ block: 'center' });
    }
  } catch (err) {
    sheet.saving = false;
    showToast(String(err.message || err));
    renderOverlays();
  }
}

/** 长按菜单里的重命名：只改容器标题，写完刷新所在区。 */
async function submitZoneRename() {
  const sheet = state.renameSheet;
  if (!sheet || sheet.saving) return;
  const title = (sheet.draft || '').trim();
  if (!title) return showToast('名称不能为空');
  sheet.saving = true;
  renderOverlays();
  try {
    const res = await fetch('/api/zone/rename', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ zone: sheet.zone, id: sheet.id, title }),
    });
    const body = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(body.error || '保存失败');
    state.renameSheet = null;
    showToast('已重命名');
    if (sheet.zone === 'review') await loadDecks();
    else if (sheet.zone === 'system') await loadSystem();
    else await loadTodo();
  } catch (err) {
    sheet.saving = false;
    showToast(String(err.message || err));
    renderOverlays();
  }
}

/** 删除确认后的落地：子树软删除，卡片回默认容器，删完清掉选中并刷新所在区。 */
async function submitZoneRemove() {
  const sheet = state.removeSheet;
  if (!sheet || sheet.busy) return;
  sheet.busy = true;
  renderOverlays();
  try {
    const res = await fetch('/api/zone/remove', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ zone: sheet.zone, id: sheet.id }),
    });
    const body = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(body.error || '删除失败');
    state.removeSheet = null;
    if (sheet.zone === 'review') state.selectedDeckId = null;
    else if (sheet.zone === 'system') state.selectedSystemId = null;
    else state.selectedTodoId = null;
    const token = body.undoToken || '';
    if (sheet.zone === 'review') await loadDecks();
    else if (sheet.zone === 'system') await loadSystem();
    else await loadTodo();
    showToast('已删除', token ? { actionLabel: '撤销', onAction: () => void undoZoneRemove(token) } : {});
  } catch (err) {
    sheet.busy = false;
    state.removeSheet = null;
    showToast(String(err.message || err));
    renderOverlays();
  }
}

/** 撤销刚才的删除：服务端按 token 恢复，成功后刷新当前区。 */
async function undoZoneRemove(token) {
  try {
    const res = await fetch('/api/zone/undo', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ token }),
    });
    const body = await res.json().catch(() => ({}));
    if (!res.ok) throw new Error(body.error || '撤销失败');
    showToast(body.title ? `已恢复「${body.title}」` : '已恢复');
    if (state.screen === 'decks' || state.screen === 'review') await loadDecks();
    else if (state.screen === 'system') await loadSystem();
    else if (state.screen === 'todo') await loadTodo();
  } catch (err) {
    showToast(String(err.message || err));
  }
}

/** 设置与统计页的交互绑定。 */
function bindZoneNodeEvents() {
  appEl.querySelector('#btn-node-stats-back')?.addEventListener('click', () => {
    if (zoneNode.stats.folderId) void switchZone(zoneNode.stats.folderId.startsWith('review-deck:') ? 'decks' : 'system');
    else void switchZone('decks');
  });
  appEl.querySelector('#btn-node-settings-back')?.addEventListener('click', () => {
    const zone = zoneNode.settings.zone;
    void switchZone(zone === 'review' ? 'decks' : zone === 'system' ? 'system' : 'todo');
  });
  bindDeckConfigEvents();
}

// 浮层渲染：库切换、抽屉、筛选弹层、记忆树、卡片查看与编辑页

function cardKindText(kind, suffix = '卡') {
  return '<span class="kind-text" data-tone="' + esc(kind) + '">' + kindLabel(kind) + suffix + '</span>';
}

// 各区独立追溯父级，资料不完整或成环时只展示可确认的路径。
function editorPath(zone, id, fallback) {
  const system = zone === 'system';
  const data = system ? state.systemData : state.todoData;
  const folders = zone === 'review' ? state.deckData.decks : system ? data.containers : data.folders;
  const nodes = new Map(folders.map(f => [f.id, f]));
  if (zone !== 'review') {
    for (const card of data.cards) nodes.set(card.id, card);
  }
  const titles = [];
  const seen = new Set();
  while (id && !seen.has(id) && nodes.has(id)) {
    seen.add(id);
    const node = nodes.get(id);
    titles.push(node.title || '未命名');
    id = system ? node.containerId || node.parentId : node.parentId || node.folderId;
  }
  return titles.length ? titles.reverse() : [fallback || '默认'];
}

function editorLocation(item, creating) {
  const zone = creating ? item.zone : state.screen === 'system' ? 'system'
    : ['decks','overview','review','browse'].includes(state.screen) ? 'review' : 'todo';
  const lines = [];
  const add = (label, titles) => {
    const crumbs = titles.map(title => {
      const chars = Array.from(title);
      const short = chars.length > 30 ? chars.slice(0,29).join('') + '…' : title;
      return '<span class="crumb" data-full="' + esc(title) + '">' + esc(short) + '</span>';
    });
    lines.push('<button type="button" class="editor-path" aria-expanded="false" aria-label="' +
      esc(label + ' ' + titles.join(' / ')) + '"><span>' + label + '</span><span class="crumbs">' +
      crumbs.join('') + '</span></button>');
  };
  if (zone !== 'review' || item.kind !== 'cloze') {
    const path = editorPath(zone === 'review' ? 'todo' : zone, creating ? item.containerId : item.id, item.containerTitle || item.title);
    add('归属', path);
  }
  if (item.kind === 'cloze') add('牌组', editorPath('review', item.deckId, item.deckTitle || '默认牌组'));
  return '<div class="editor-paths">' + lines.join('') + '</div>';
}

let pathObserver;
function bindEditorPaths() {
  pathObserver?.disconnect();
  if (typeof ResizeObserver === 'undefined') return;
  const layout = button => {
    const el = button.querySelector('.crumbs');
    const expanded = button.getAttribute('aria-expanded') === 'true';
    el.querySelector('.crumb-gap')?.remove();
    for (const crumb of el.children) crumb.hidden = false;
    if (expanded) return;
    el.classList.add('measure-path');
    const fold = el.children.length > 4 && el.scrollWidth > el.clientWidth + 1;
    el.classList.remove('measure-path');
    if (fold) {
      const parts = [...el.children];
      for (const crumb of parts.slice(2,-2)) crumb.hidden = true;
      const gap = document.createElement('span');
      gap.className = 'crumb-gap';
      gap.textContent = ' / …';
      parts.at(-2).before(gap);
      // 手机窄屏上若保留四段仍有多段被截断，优先保留首尾。
      const ends = [parts[0], parts[1], parts.at(-2), parts.at(-1)];
      if (ends.filter(part => part.scrollWidth > part.clientWidth + 1).length > 1) {
        parts[1].hidden = parts.at(-2).hidden = true;
      }
    }
  };
  pathObserver = new ResizeObserver(entries => entries.forEach(entry => layout(entry.target)));
  overlayRoot.querySelectorAll('.editor-path').forEach(button => {
    const crumbs = [...button.querySelectorAll('.crumb')];
    const short = crumbs.map(el => el.textContent);
    button.onclick = () => {
      const expand = button.getAttribute('aria-expanded') !== 'true';
      button.setAttribute('aria-expanded', String(expand));
      crumbs.forEach((el, i) => { el.textContent = expand ? el.dataset.full : short[i]; });
      layout(button);
    };
    layout(button);
    pathObserver.observe(button);
  });
}

function renderOverlays() {
  const parts = [];

  // 库切换浮层
  if (state.librarySheetOpen) {
    parts.push(`
      <div class="sheet-mask" data-close-overlay="library">
        <div class="zone-switch-sheet" onclick="event.stopPropagation()">
          <div class="sheet-title">切换资料库</div>
          ${state.libraries.items
            .map(
              (item) =>
                `<button type="button" class="sheet-item ${item.id === state.libraries.activeId ? 'is-active' : ''}" data-library-id="${esc(item.id)}">${esc(item.name)}</button>`,
            )
            .join('')}
          <button type="button" class="sheet-cancel" data-close-overlay="library">取消</button>
        </div>
      </div>
    `);
  }

  // 左侧导航抽屉（同步已收入此处）
  if (state.drawerOpen) {
    parts.push(`
      <div class="drawer-backdrop" data-close-overlay="drawer">
        <div class="nav-drawer" onclick="event.stopPropagation()">
          <div class="drawer-header">
            <button type="button" class="drawer-library" id="btn-library-switch" title="更换资料库">
              <span class="drawer-library-caret">
                <svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m7 15 5 5 5-5"/><path d="m7 9 5-5 5 5"/></svg>
              </span>
              <span class="drawer-library-name">${esc(state.libraries.items.find((item) => item.id === state.libraries.activeId)?.name || '默认库')}</span>
            </button>
          </div>
          <button type="button" class="drawer-item ${state.screen === 'decks' ? 'active' : ''}" id="drawer-decks">
            <span>牌组</span>
          </button>
          <button type="button" class="drawer-item ${state.screen === 'browse' ? 'active' : ''}" id="drawer-browse">
            <span>卡片浏览</span>
          </button>
          <button type="button" class="drawer-item" id="drawer-sync">
            <span>同步</span>
            <span style="font-size:12px;color:var(--text-muted);">↻</span>
          </button>
          <div class="drawer-sep"></div>
          <button type="button" class="drawer-item ${state.screen === 'nodeStats' ? 'active' : ''}" id="drawer-stats">
            <span>统计</span>
            <span style="font-size:12px;color:var(--text-muted);">▤</span>
          </button>
          <button type="button" class="drawer-item ${state.screen === 'settings' ? 'active' : ''}" id="drawer-settings">
            <span>设置</span>
            <span style="font-size:12px;color:var(--text-muted);">⚙</span>
          </button>
        </div>
      </div>
    `);
  }

  // 卡片浏览器自定义下拉菜单（牌组 / 左列 / 右列 / 排序 / 筛选）
  if (state.browsePopup === 'deck') {
    const decks = state.deckData.decks || [];
    parts.push(`
      <div class="popup-backdrop" data-close-overlay="browsePopup">
        <div class="popup-menu align-deck" onclick="event.stopPropagation()">
          <button type="button" class="popup-item ${state.browseDeckId === '__all__' ? 'is-selected' : ''}" data-set-cb-deck="__all__">全部牌组</button>
          ${decks.map((d) => `<button type="button" class="popup-item ${state.browseDeckId === d.id ? 'is-selected' : ''}" data-set-cb-deck="${esc(d.id)}">${esc(d.title)}</button>`).join('')}
        </div>
      </div>
    `);
  }

  if (state.browsePopup === 'col1') {
    const opts = [['title', '标题'], ['question', '问题'], ['answer', '答案'], ['tags', '标签']];
    parts.push(`
      <div class="popup-backdrop" data-close-overlay="browsePopup">
        <div class="popup-menu align-left" onclick="event.stopPropagation()">
          ${opts.map(([v, l]) => `<button type="button" class="popup-item ${state.browseCol1 === v ? 'is-selected' : ''}" data-set-col1="${v}">${l}</button>`).join('')}
        </div>
      </div>
    `);
  }

  if (state.browsePopup === 'col2') {
    const opts = [['due', '到期'], ['status', '状态'], ['deck', '牌组'], ['answer', '答案'], ['tags', '标签']];
    parts.push(`
      <div class="popup-backdrop" data-close-overlay="browsePopup">
        <div class="popup-menu align-right-col" onclick="event.stopPropagation()">
          ${opts.map(([v, l]) => `<button type="button" class="popup-item ${state.browseCol2 === v ? 'is-selected' : ''}" data-set-col2="${v}">${l}</button>`).join('')}
        </div>
      </div>
    `);
  }

  if (state.browsePopup === 'sort') {
    const opts = [
      ['default', '默认顺序'],
      ['title', '按标题'],
      ['due', '按到期时间'],
      ['deck', '按牌组'],
    ];
    parts.push(`
      <div class="popup-backdrop" data-close-overlay="browsePopup">
        <div class="popup-menu" onclick="event.stopPropagation()">
          ${opts.map(([v, l]) => `<button type="button" class="popup-item ${state.browseSort === v ? 'is-selected' : ''}" data-set-sort="${v}">${l}</button>`).join('')}
        </div>
      </div>
    `);
  }

  if (state.browsePopup === 'filter') {
    const opts = [
      ['all', '全部卡片'],
      ['paused', '仅看：待办暂停'],
      ['hold', '仅看：留存判断'],
      ['blocked', '仅看：先修锁定'],
      ['leech', '仅看：leech'],
    ];
    parts.push(`
      <div class="popup-backdrop" data-close-overlay="browsePopup">
        <div class="popup-menu" onclick="event.stopPropagation()">
          ${opts.map(([v, l]) => `<button type="button" class="popup-item ${state.browseFilter === v ? 'is-selected' : ''}" data-set-filter="${v}">${l}</button>`).join('')}
        </div>
      </div>
    `);
  }

  // 复习页右上角溢出菜单
  if (state.overflowOpen && state.snapshot?.item?.card) {
    const isHold = Boolean(state.snapshot.item.card.state?.hold);
    parts.push(`
      <div class="popup-backdrop" data-close-overlay="overflow">
        <div class="popup-menu" onclick="event.stopPropagation()">
          <button type="button" class="popup-item" id="menu-edit-current">编辑卡片</button>
          <div class="popup-sep"></div>
          <button type="button" class="popup-item" id="menu-pause-active">待办暂停</button>
          <button type="button" class="popup-item" id="menu-hold-active">${isHold ? '取消留存判断' : '留存判断'}</button>
          <button type="button" class="popup-item" id="menu-bury-active">记忆搁置</button>
        </div>
      </div>
    `);
  }

  // 重来选先修子卡弹窗
  if (state.againSheet) {
    const { choices, selected } = state.againSheet;
    parts.push(`
      <div class="sheet-backdrop" data-close-overlay="again">
        <div class="sheet" onclick="event.stopPropagation()">
          <div class="sheet-handle"></div>
          <div class="sheet-head">
            <div class="sheet-title">选择要一起重来的先修子卡</div>
            <button type="button" class="ab-btn" data-close-overlay="again">${svgIcon('x', 18)}</button>
          </div>
          <div class="sheet-body">
            <div style="padding:4px 16px 10px;font-size:12px;color:var(--text-muted);">
              不勾选 = 只重来当前卡；勾选的先修卡会一起重来（可撤销）
            </div>
            ${choices.map((c) => `
              <div class="again-row">
                <input type="checkbox" data-again-check="${esc(c.id)}" ${selected.has(c.id) ? 'checked' : ''} />
                <div class="again-row-title">${esc(c.title)}</div>
                <button type="button" class="ab-btn ab-btn-accent" data-inspect-card="${esc(c.id)}">查看</button>
              </div>
            `).join('')}
          </div>
          <div class="sheet-foot">
            <button type="button" class="btn-flat" data-close-overlay="again">取消</button>
            <button type="button" class="btn-flat danger" id="btn-confirm-again">
              ${selected.size > 0 ? `一起重来 (${selected.size + 1} 张)` : '只重来当前卡'}
            </button>
          </div>
        </div>
      </div>
    `);
  }

  // 卡片查看页（底部操作已全部收进右上角 ⋮ 菜单）
  if (state.cardView) {
    const c = state.cardView;
    const isCloze = c.kind === 'cloze';
    const isHold = Boolean(c.state?.hold);
    const isPaused = isCloze && !c.state?.reviewEnabled && !isHold;

    parts.push(`
      <div class="full-page">
        <div class="appbar">
          <button type="button" class="ab-btn" data-close-overlay="cardView">${svgIcon('corner-up-left', 20)}</button>
          <div class="appbar-title">${cardKindText(c.kind)}</div>
          <button type="button" class="ab-btn" id="btn-view-memory" title="关系树" aria-label="关系树">${svgIcon('relation-tree', 20)}</button>
          ${isHold ? '' : '<button type="button" class="ab-btn ab-btn-accent" id="btn-view-edit">编辑</button>'}
          <button type="button" class="ab-btn" id="btn-view-overflow" title="更多">${svgIcon('more-vertical', 18)}</button>
        </div>
        <div class="scroll-area">
          <div class="card-canvas">
            <div class="card-subtle-head">
              <div class="card-title-line">${esc(c.title)}</div>
              <div class="card-tags-line">
                ${c.deckTitle ? `<span class="tag-chip">${esc(c.deckTitle)}</span>` : ''}
                ${isPaused ? '<span class="tag-chip paused">待办暂停</span>' : ''}
                ${isHold ? '<span class="tag-chip hold">留存判断</span>' : ''}
                ${c.prerequisites?.blocked ? '<span class="tag-chip">先修锁定</span>' : ''}
                ${(c.tags || []).filter((t) => t.raw !== 'hold').map((t) => `<span class="tag-chip ${t.raw === 'leech' ? 'leech' : ''}">${esc(t.label)}</span>`).join('')}
              </div>
            </div>
            <div class="md-body">${c.contentHtml || '<p style="color:var(--text-muted)">（空）</p>'}</div>
            ${isCloze ? `
              <hr class="anki-answer-hr" />
              <div class="md-body">${c.answerHtml || '<p style="color:var(--text-muted)">（无答案内容）</p>'}</div>
            ` : ''}
          </div>
        </div>
      </div>
    `);

    if (state.viewOverflowOpen) {
      parts.push(`
        <div class="popup-backdrop" data-close-overlay="viewOverflow">
          <div class="popup-menu" onclick="event.stopPropagation()">
            ${isCloze && !isHold ? `
              <button type="button" class="popup-item" id="btn-view-pause">${isPaused ? '恢复复习' : '待办暂停'}</button>
            ` : ''}
            <button type="button" class="popup-item" id="btn-view-hold">${isHold ? '取消留存判断' : '留存判断'}</button>
          </div>
        </div>
      `);
    }
  }

  // 编辑卡片页（AnkiDroid NoteEditor 风格 + 右上角 ⋮ 状态菜单）
  if (state.cardEdit) {
    const e = state.cardEdit;
    const c = e.card;
    const isCloze = c.kind === 'cloze';
    const isHold = Boolean(c.state?.hold);
    const isPaused = isCloze && !c.state?.reviewEnabled && !isHold;
    const statusChipHtml = isHold
      ? '<span class="tag-chip hold">留存判断</span>'
      : isPaused
        ? '<span class="tag-chip paused">待办暂停</span>'
        : '';

    parts.push(`
      <div class="full-page">
        <div class="appbar">
          <button type="button" class="ab-btn" data-close-overlay="cardEdit">${svgIcon('corner-up-left', 20)}</button>
          <div class="appbar-title">编辑卡片</div>
          <button type="button" class="ab-btn" id="btn-edit-memory" title="关系树" aria-label="关系树">${svgIcon('relation-tree', 20)}</button>
          <button type="button" class="ab-btn ab-btn-text" id="btn-toggle-preview">${e.previewMode ? '编辑' : '预览'}</button>
          <button type="button" class="ab-btn ab-btn-accent" id="btn-save-edit" title="保存">✓</button>
          <button type="button" class="ab-btn" id="btn-edit-overflow" title="更多">${svgIcon('more-vertical', 18)}</button>
        </div>
        <div class="editor-deck-strip">
          ${editorLocation(c, false)}
          <span>${statusChipHtml} ${cardKindText(c.kind)}</span>
        </div>
        <div class="scroll-area">
          ${e.previewMode ? `
            <div class="card-canvas">
              <div class="card-subtle-head"><div class="card-title-line">${esc(e.title)}</div></div>
              <div class="md-body">${e.previewHtml.contentHtml}</div>
              ${isCloze ? `<hr class="anki-answer-hr" /><div class="md-body">${e.previewHtml.answerHtml}</div>` : ''}
            </div>
          ` : `
            <div class="edit-pad">
              <label class="field-label">标题</label>
              <input type="text" class="text-input" id="edit-title" value="${esc(e.title)}" />

              <div class="field-line">
                <label class="field-label" for="edit-content">${isCloze ? '编辑区（正面）' : '正文'}</label>
                <button class="fold-field" type="button" aria-controls="edit-content" aria-expanded="true" aria-label="展开或收起${isCloze ? '编辑区（正面）' : '正文'}">
                  <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="m6 9 6 6 6-6"/></svg>
                </button>
              </div>
              <textarea class="md-textarea" id="edit-content">${esc(e.content)}</textarea>

              ${isCloze ? `
                <div class="field-line">
                <label class="field-label" for="edit-answer">答案区（背面）</label>
                <button class="fold-field" type="button" aria-controls="edit-answer" aria-expanded="true" aria-label="展开或收起答案区（背面）">
                  <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="m6 9 6 6 6-6"/></svg>
                </button>
              </div>
                <textarea class="md-textarea" id="edit-answer">${esc(e.answer)}</textarea>
              ` : ''}

              <label class="field-label">标签（空格分隔）</label>
              <input type="text" class="text-input" id="edit-tags" value="${esc(e.tagsText)}" />
            </div>
          `}
        </div>
        ${e.previewMode ? '' : `
          <div class="format-bar" id="format-bar" role="group" aria-label="Markdown 格式">
            <div class="format-options" hidden></div>
            <div class="format-buttons"></div>
          </div>
        `}
      </div>
    `);

    if (state.editOverflowOpen) {
      parts.push(`
        <div class="popup-backdrop" data-close-overlay="editOverflow">
          <div class="popup-menu" onclick="event.stopPropagation()">
            ${isCloze && !isHold ? `
              <button type="button" class="popup-item" id="edit-menu-pause">${isPaused ? '恢复复习' : '待办暂停'}</button>
            ` : ''}
            <button type="button" class="popup-item" id="edit-menu-hold">${isHold ? '取消留存判断' : '留存判断'}</button>
            <div class="popup-sep"></div>
          </div>
        </div>
      `);
    }
  }

  // 长按文件夹 / 牌组：节点操作菜单，按区与节点类型分派可用动作
  if (state.zoneNodeMenu) {
    const menu = state.zoneNodeMenu;
    // 顺序照 AnkiDroid 的长按骨架：添加 → 浏览 → 重命名 → 创建子级 → 选项 → 删除，
    // 中间换成我们自己有的动作（开始复习 / 局部图谱 / 统计）
    const items = [
      { action: 'create', label: '新建卡片' },
      ...(menu.zone === 'review' ? [{ action: 'browse', label: '浏览卡片' }] : []),
      ...(menu.zone === 'review'
        ? [{ action: 'study', label: '开始复习' }]
        : menu.zone === 'todo'
          ? [{ action: 'study', label: '开始待办' }]
          : [{ action: 'graph', label: '局部图谱' }]),
      { action: 'rename', label: '重命名' },
      { action: 'newChild', label: menu.zone === 'review' ? '新建子牌组' : '新建子文件夹' },
      // 只有复习区牌组有可改的复习参数；待办 / 体系文件夹没有可配项，不进菜单
      ...(menu.zone === 'review' ? [{ action: 'settings', label: '牌组选项' }] : []),
      { action: 'stats', label: '统计' },
      { action: 'remove', label: '删除', danger: true },
    ];
    const menuItems = items
      .map((item) => {
        const sep = item.danger ? '<div class="menu-sep"></div>' : '';
        return `${sep}<button type="button" class="menu-item${item.danger ? ' is-danger' : ''}" data-zone-node="${item.action}">${esc(item.label)}</button>`;
      })
      .join('');
    parts.push(`
      <div class="dialog-backdrop" data-close-overlay="zoneNodeMenu">
        <div class="dialog" onclick="event.stopPropagation()">
          <div class="dialog-title">${esc(menu.title || '未命名')}</div>
          <div class="dialog-list">${menuItems}</div>
        </div>
      </div>
    `);
  }

  // 重命名浮层：应用内输入框替代不可用的 window.prompt
  if (state.renameSheet) {
    const sheet = state.renameSheet;
    parts.push(`
      <div class="sheet-backdrop" data-close-overlay="renameSheet">
        <div class="sheet" onclick="event.stopPropagation()">
          <div class="sheet-handle"></div>
          <div class="sheet-head">
            <div class="sheet-title">重命名</div>
            <button type="button" class="ab-btn" data-close-overlay="renameSheet">${svgIcon('x', 18)}</button>
          </div>
          <div class="sheet-body">
            <div class="create-field">
              <input type="text" id="rename-title" class="text-input" value="${esc(sheet.draft || '')}" />
            </div>
            <div class="empty-hint">${sheet.saving ? '正在保存…' : '只改名称，里面的卡片不受影响'}</div>
          </div>
          <div class="sheet-foot">
            <button type="button" class="btn-flat" data-close-overlay="renameSheet">取消</button>
            <button type="button" class="btn-flat danger" id="btn-rename-save">保存</button>
          </div>
        </div>
      </div>
    `);
  }

  // 长按卡片：动作菜单，顺序照 Anki 的卡片菜单，中间换成我们有的动作
  if (state.cardNodeMenu) {
    const menu = state.cardNodeMenu;
    const card = menu.card || {};
    const isCloze = menu.kind === 'cloze';
    const isHold = Boolean(card.state?.hold);
    const isPaused = isCloze && !card.state?.reviewEnabled && !isHold;
    const items = [
      { action: 'view', label: '查看卡片' },
      { action: 'edit', label: '编辑' },
      { action: 'memory', label: '关系树' },
      ...(isCloze && !isHold ? [{ action: 'pause', label: isPaused ? '恢复复习' : '待办暂停' }] : []),
      { action: 'hold', label: isHold ? '取消留存判断' : '留存判断' },
      { action: 'relate', label: '新建关联卡片' },
      ...(menu.zone === 'review' ? [] : [{ action: 'move', label: '移至…' }]),
      { action: 'remove', label: '删除', danger: true },
    ];
    const menuItems = items
      .filter(item => !isHold || ['hold', 'remove'].includes(item.action))
      .map((item) => {
        const sep = item.danger ? '<div class="menu-sep"></div>' : '';
        return `${sep}<button type="button" class="menu-item${item.danger ? ' is-danger' : ''}" data-card-node="${item.action}">${esc(item.label)}</button>`;
      })
      .join('');
    parts.push(`
      <div class="dialog-backdrop" data-close-overlay="cardNodeMenu">
        <div class="dialog" onclick="event.stopPropagation()">
          <div class="dialog-title">${esc(menu.title || '未命名')}</div>
          <div class="dialog-list">${menuItems}</div>
        </div>
      </div>
    `);
  }

  // 新建子牌组 / 子文件夹：建在当前节点下，名称走应用内输入框
  if (state.childSheet) {
    const sheet = state.childSheet;
    const noun = sheet.zone === 'review' ? '子牌组' : '子文件夹';
    parts.push(`
      <div class="sheet-backdrop" data-close-overlay="childSheet">
        <div class="sheet" onclick="event.stopPropagation()">
          <div class="sheet-handle"></div>
          <div class="sheet-head">
            <div class="sheet-title">新建${noun}</div>
            <button type="button" class="ab-btn" data-close-overlay="childSheet">${svgIcon('x', 18)}</button>
          </div>
          <div class="sheet-body">
            <div class="menu-meta">建在「${esc(sheet.parentTitle || '未命名')}」下</div>
            <div class="create-field">
              <input type="text" id="child-title" class="text-input" placeholder="名称" value="${esc(sheet.draft || '')}" />
            </div>
            <div class="empty-hint">${sheet.saving ? '正在创建…' : `新${noun}里面没有卡片，复习参数跟随上一级`}</div>
          </div>
          <div class="sheet-foot">
            <button type="button" class="btn-flat" data-close-overlay="childSheet">取消</button>
            <button type="button" class="btn-flat danger" id="btn-child-create">创建</button>
          </div>
        </div>
      </div>
    `);
  }

  if (state.createPlan) {
    const p = state.createPlan;
    const choices = (key, options) => options.map(([value, label]) =>
      `<button type="button" data-plan-${key}="${value}" aria-pressed="${p[key] === value}">${key === 'kind' ? cardKindText(value) : label}</button>`).join('');
    parts.push(`
      <div class="sheet-backdrop" data-close-overlay="createPlan">
        <div class="sheet create-plan" role="dialog" aria-label="建卡选项" onclick="event.stopPropagation()">
          <div class="sheet-handle"></div>
          <div class="sheet-body">
            ${p.zone === 'review' ? '' : `<div><span>归属</span><button data-pick="owner">${esc(p.containerTitle || '默认')}${p.refId ? ' / ' + esc(p.refTitle) : ''}　›</button></div>`}
            ${p.kind !== 'cloze' ? '' : `<div><span>牌组</span><button data-pick="deck">${esc(p.deckTitle || '默认牌组')}　›</button></div>`}
            <div><span>类型</span>${p.zone === 'todo' ? choices('kind', [['topic','主题卡'],['material','提取卡'],['cloze','检测卡']]) : cardKindText(p.kind)}</div>
            ${p.refId ? `<div><span>关系</span>${choices('mode', [['parent','父级'],['sibling','同级'],['child','子级']])}</div>` : ''}
          </div>
          <div class="sheet-foot">
            <button class="btn-flat" data-close-overlay="createPlan">取消</button>
            <button class="btn-flat" data-plan-ok>确认</button>
          </div>
        </div>
      </div>`);
  }

  if (state.createSheet) {
    const sheet = state.createSheet;
    const kind = sheet.kind;
    const isCloze = kind === 'cloze';
    parts.push(`
      <div class="full-page">
        <div class="appbar">
          <button type="button" class="ab-btn" data-close-overlay="createSheet" title="返回">${svgIcon('corner-up-left', 20)}</button>
          <div class="appbar-title">编辑卡片</div>
          <button type="button" class="ab-btn ab-btn-text" data-create-kind="${sheet.related ? 'related' : sheet.refId ? 'relative' : 'plain'}">保存</button>
        </div>
        <div class="editor-deck-strip">${editorLocation(sheet, true)}<span>${cardKindText(kind)}</span></div>
        <div class="scroll-area">
          <div class="edit-pad">
            <label class="field-label">标题</label>
            <input type="text" class="text-input" id="create-title" value="${esc(sheet.title || '')}" placeholder="卡片标题" />
            <label class="field-label">${isCloze ? '正面' : '内容'}</label>
            <textarea class="md-textarea" id="create-content">${esc(sheet.content || '')}</textarea>
            ${isCloze ? `<label class="field-label">背面</label>
              <textarea class="md-textarea" id="create-answer">${esc(sheet.answer || '')}</textarea>` : ''}
          </div>
        </div>
      </div>`);
  }

  // 删除确认：待办区整棵子树进回收站，体系 / 复习区是容器移除、卡片退回默认
  if (state.removeSheet) {
    const sheet = state.removeSheet;
    const fallback = sheet.zone === 'review' ? '默认牌组' : '默认文件夹';
    const note =
      sheet.zone === 'todo'
        ? ANDROID_APP
          ? '它和下面的子级会一起移除，里面的卡片退回「默认」文件夹，卡片本身不删；删完几秒内可以撤销。'
          : '它和下面的子级、卡片会一起进回收站，删完几秒内可以撤销。'
        : `它和下面的子级会一起从树上移除，里面的卡片退回「${fallback}」，卡片本身不删；删完几秒内可以撤销。`;
    parts.push(`
      <div class="sheet-backdrop" data-close-overlay="removeSheet">
        <div class="sheet" onclick="event.stopPropagation()">
          <div class="sheet-handle"></div>
          <div class="sheet-head">
            <div class="sheet-title">删除「${esc(sheet.title || '未命名')}」</div>
            <button type="button" class="ab-btn" data-close-overlay="removeSheet">${svgIcon('x', 18)}</button>
          </div>
          <div class="sheet-body">
            <div class="menu-meta">${note}</div>
          </div>
          <div class="sheet-foot">
            <button type="button" class="btn-flat" data-close-overlay="removeSheet">取消</button>
            <button type="button" class="btn-flat danger" id="btn-remove-confirm">${sheet.busy ? '正在删除…' : '删除'}</button>
          </div>
        </div>
      </div>
    `);
  }

  // 记忆树底部抽屉
  if (state.memorySheet) {
    const { cardTitle, branch, tree } = state.memorySheet;
    const rows = tree?.rows || [];
    const directory = state.screen === 'system' ? 'system' : 'todo';

    const symFor = (row) => {
      if (row.role === 'current') return '●';
      if (row.prerequisiteDirection === 'requires') return '⊙';
      if (row.prerequisiteDirection === 'requiredBy') return '○';
      if (row.arrow) return '↗';
      return '·';
    };

    parts.push(`
      <div class="full-page">
        <div class="appbar">
          <button type="button" class="ab-btn" data-close-overlay="memory" title="返回">${svgIcon('corner-up-left', 20)}</button>
          <div class="appbar-title">关系树 · ${esc(cardTitle)}</div>
          <div class="abbar-right"></div>
        </div>
        <div class="sheet-tabs">
          <button type="button" class="sheet-tab ${branch === 'prerequisite' ? 'active' : ''}" data-mem-branch="prerequisite">先修</button>
          <button type="button" class="sheet-tab ${branch === 'related' ? 'active' : ''}" data-mem-branch="related">关联</button>
          <button type="button" class="sheet-tab ${branch === 'memory' ? 'active' : ''}" data-mem-branch="memory">直属</button>
          <button type="button" class="sheet-tab ${branch === directory ? 'active' : ''}" data-mem-branch="${directory}">${directory === 'system' ? '体系' : '待办'}</button>
        </div>
        <div class="scroll-area">
          ${rows.length <= 1 ? '<p style="text-align:center;color:var(--text-muted);padding:24px 0;font-size:13px;">当前视角下暂无其他卡片</p>' : ''}
          ${rows.map((row) => `
            <div class="tree-row ${row.role === 'current' ? 'is-current' : ''}"
                 data-focus-relation="${esc(row.id)}"
                 style="padding-left:${16 + (row.depth || 0) * 18}px">
              <span class="tree-sym">${symFor(row)}</span>
              <span class="tree-title">${({current:'当前', parent:'父级', sibling:'同级', child:'子级'})[row.role] || '关联'} · ${esc(row.title)}</span>
              <span class="tag-chip">${cardKindText(row.kind, '')}</span>
            </div>
          `).join('')}
        </div>
      </div>
    `);
  }

  overlayRoot.innerHTML = parts.join('');
  bindOverlayEvents();
  bindEditorPaths();
}

// 浮层交互绑定：关闭、库切换、抽屉项、筛选弹层、记忆树与编辑页操作

// 旧版 WebView 没有 field-sizing。只在宽度改变或内容变化时重算高度。
let editSizeObserver;
function fitEditFields(fields) {
  editSizeObserver?.disconnect();
  if (!fields.length || CSS.supports('field-sizing', 'content')) return;
  const widths = new WeakMap();
  function fit(field) {
    const area = field.closest('.scroll-area');
    const top = area.scrollTop;
    field.style.height = 'auto';
    field.style.height = (field.scrollHeight + field.offsetHeight - field.clientHeight) + 'px';
    area.scrollTop = top;
  }
  editSizeObserver = new ResizeObserver(entries => {
    for (const { target, contentRect } of entries) {
      if (widths.get(target) === contentRect.width) continue;
      widths.set(target, contentRect.width);
      fit(target);
    }
  });
  for (const field of fields) {
    fit(field);
    field.addEventListener('input', () => fit(field));
    editSizeObserver.observe(field);
  }
}

function bindOverlayEvents() {
  overlayRoot.querySelectorAll('[data-close-overlay]').forEach((el) => {
    el.addEventListener('click', () => {
      const target = el.getAttribute('data-close-overlay');
      if (target === 'createPlan') state.createPlan = null;
      if (target === 'drawer') state.drawerOpen = false;
      if (target === 'browsePopup') state.browsePopup = null;
      if (target === 'overflow') state.overflowOpen = false;
      if (target === 'viewOverflow') state.viewOverflowOpen = false;
      if (target === 'editOverflow') state.editOverflowOpen = false;
      if (target === 'again') state.againSheet = null;
      if (target === 'memory') state.memorySheet = null;
      if (target === 'library') state.librarySheetOpen = false;
      if (target === 'createSheet' || target === 'cardEdit') return closeDraft(target);
      if (target === 'zoneNodeMenu') state.zoneNodeMenu = null;
      if (target === 'renameSheet') state.renameSheet = null;
      if (target === 'childSheet') state.childSheet = null;
      if (target === 'removeSheet') state.removeSheet = null;
      if (target === 'cardView') { state.cardView = null; state.viewOverflowOpen = false; }
      renderOverlays();
    });
  });

  overlayRoot.querySelector('#btn-library-switch')?.addEventListener('click', () => {
    state.librarySheetOpen = true;
    void loadLibraries();
    renderOverlays();
  });

  overlayRoot.querySelectorAll('[data-library-id]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const id = btn.getAttribute('data-library-id');
      if (!id || id === state.libraries.activeId) {
        state.librarySheetOpen = false;
        renderOverlays();
        return;
      }
      try {
        const res = await fetch('/api/libraries/switch', {
          method: 'POST',
          headers: { 'content-type': 'application/json' },
          body: JSON.stringify({ id }),
        });
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || '切换失败');
        state.libraries.activeId = id;
        state.todoData = data.tree;
        state.collapsedTodoFolders = new Set();
        state.selectedTodoId = null;
        state.todoRowLimit = 300;
        state.librarySheetOpen = false;
        showToast('已切换到 ' + (data.name || '资料库'));
        renderOverlays();
        render();
      } catch (err) {
        showToast(String(err.message || err));
      }
    });
  });

  overlayRoot.querySelector('#drawer-decks')?.addEventListener('click', async () => {
    state.drawerOpen = false;
    state.screen = 'decks';
    await loadDecks();
  });

  overlayRoot.querySelector('#drawer-browse')?.addEventListener('click', () => {
    openBrowse('__all__', 'decks');
  });

  overlayRoot.querySelector('#drawer-sync')?.addEventListener('click', () => {
    openSyncScreen();
  });

  overlayRoot.querySelector('#drawer-settings')?.addEventListener('click', () => {
    state.drawerOpen = false;
    state.screen = 'settings';
    render();
  });

  overlayRoot.querySelector('#drawer-stats')?.addEventListener('click', () => {
    state.drawerOpen = false;
    void loadZoneStats(null, '全部牌组');
  });

  overlayRoot.querySelectorAll('[data-set-cb-deck]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      state.browseDeckId = btn.getAttribute('data-set-cb-deck');
      state.browsePopup = null;
      await reloadBrowseCards();
      render();
    });
  });

  overlayRoot.querySelectorAll('[data-set-col1]').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.browseCol1 = btn.getAttribute('data-set-col1');
      state.browsePopup = null;
      render();
    });
  });

  overlayRoot.querySelectorAll('[data-set-col2]').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.browseCol2 = btn.getAttribute('data-set-col2');
      state.browsePopup = null;
      render();
    });
  });

  overlayRoot.querySelectorAll('[data-set-sort]').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.browseSort = btn.getAttribute('data-set-sort');
      state.browsePopup = null;
      render();
    });
  });

  overlayRoot.querySelectorAll('[data-set-filter]').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.browseFilter = btn.getAttribute('data-set-filter');
      state.browsePopup = null;
      render();
    });
  });

  overlayRoot.querySelector('#menu-edit-current')?.addEventListener('click', () => {
    if (state.snapshot?.item?.card) openCardEdit(state.snapshot.item.card);
  });
  overlayRoot.querySelector('#menu-pause-active')?.addEventListener('click', () => handleReviewAction('pause'));
  overlayRoot.querySelector('#menu-hold-active')?.addEventListener('click', () => handleReviewAction('hold'));
  overlayRoot.querySelector('#menu-bury-active')?.addEventListener('click', () => handleReviewAction('bury'));

  overlayRoot.querySelectorAll('[data-again-check]').forEach((box) => {
    box.addEventListener('change', () => {
      const id = box.getAttribute('data-again-check');
      if (box.checked) state.againSheet.selected.add(id);
      else state.againSheet.selected.delete(id);
      renderOverlays();
    });
  });

  overlayRoot.querySelector('#btn-confirm-again')?.addEventListener('click', () => {
    const selected = state.againSheet.choices
      .filter((c) => state.againSheet.selected.has(c.id))
      .map(({ id, revision }) => ({ id, revision }));
    handleGrade(1, selected);
  });

  overlayRoot.querySelectorAll('[data-mem-branch]').forEach((btn) => {
    btn.addEventListener('click', () => {
      const branch = btn.getAttribute('data-mem-branch');
      if (state.memorySheet) openMemoryTree(state.memorySheet.cardId, state.memorySheet.cardTitle, branch);
    });
  });

  overlayRoot.querySelectorAll('[data-inspect-card]').forEach((el) => {
    el.addEventListener('click', () => openCardView(el.getAttribute('data-inspect-card')));
  });

  const createTitle = overlayRoot.querySelector('#create-title');
  createTitle?.addEventListener('input', () => {
    if (state.createSheet) state.createSheet.title = createTitle.value;
  });
  const createContent = overlayRoot.querySelector('#create-content');
  createContent?.addEventListener('input', () => {
    if (state.createSheet) state.createSheet.content = createContent.value;
  });
  const createAnswer = overlayRoot.querySelector('#create-answer');
  createAnswer?.addEventListener('input', () => {
    if (state.createSheet) state.createSheet.answer = createAnswer.value;
  });
  for (const key of ['mode', 'kind']) {
    const attr = 'data-plan-' + key;
    overlayRoot.querySelectorAll('[' + attr + ']').forEach(btn => {
      btn.onclick = () => {
        state.createPlan[key] = btn.getAttribute(attr);
        renderOverlays();
      };
    });
  }
  overlayRoot.querySelectorAll('[data-pick]').forEach(btn => {
    btn.onclick = () => pickOwner(btn.dataset.pick === 'deck');
  });
  overlayRoot.querySelector('[data-plan-ok]')?.addEventListener('click', () => {
    const plan = state.createPlan;
    state.createPlan = null;
    openCreateSheet(plan);
  });
  overlayRoot.querySelectorAll('[data-focus-relation]').forEach(row => {
    row.onclick = () => {
      const sheet = state.memorySheet;
      const card = sheet.tree.rows.find(c => c.id === row.dataset.focusRelation);
      if (card && card.id !== sheet.cardId) void openMemoryTree(card.id, card.title, sheet.branch);
    };
  });
  overlayRoot.querySelectorAll('[data-create-kind]').forEach((btn) => {
    btn.addEventListener('click', () => void submitCreateSheet(btn.getAttribute('data-create-kind')));
  });

  overlayRoot.querySelectorAll('[data-zone-node]').forEach((btn) => {
    btn.addEventListener('click', () => {
      const menu = state.zoneNodeMenu;
      if (!menu) return;
      const action = btn.getAttribute('data-zone-node');
      state.zoneNodeMenu = null;
      if (action === 'create')
        return handleQuickCreateCard(menu.zone, { ...menu, folder: true });
      if (action === 'newChild') {
        state.childSheet = { zone: menu.zone, parentId: menu.id, parentTitle: menu.title, draft: '', saving: false };
        renderOverlays();
        requestAnimationFrame(() => document.getElementById('child-title')?.focus());
        return;
      }
      if (action === 'browse') return void openBrowse(menu.id, 'decks');
      if (action === 'study')
        return menu.zone === 'review' ? void startReview(menu.id) : void startTodoStudy(menu.id);
      if (action === 'graph') return void openGraph(null, menu.id);
      if (action === 'rename') {
        state.renameSheet = { zone: menu.zone, id: menu.id, title: menu.title, draft: menu.title, saving: false };
        renderOverlays();
        requestAnimationFrame(() => document.getElementById('rename-title')?.focus());
        return;
      }
      if (action === 'remove') {
        state.removeSheet = { zone: menu.zone, id: menu.id, title: menu.title, busy: false };
        renderOverlays();
        return;
      }
      if (action === 'stats') return void loadZoneStats(menu.id, menu.title);
      return void loadZoneSettings(menu.zone, menu.id, menu.title);
    });
  });

  overlayRoot.querySelector('#rename-title')?.addEventListener('input', (ev) => {
    if (state.renameSheet) state.renameSheet.draft = ev.target.value;
  });
  overlayRoot.querySelector('#rename-title')?.addEventListener('keydown', (ev) => {
    if (ev.key === 'Enter') void submitZoneRename();
  });
  overlayRoot.querySelector('#btn-rename-save')?.addEventListener('click', () => void submitZoneRename());
  overlayRoot.querySelector('#child-title')?.addEventListener('input', (ev) => {
    if (state.childSheet) state.childSheet.draft = ev.target.value;
  });
  overlayRoot.querySelector('#child-title')?.addEventListener('keydown', (ev) => {
    if (ev.key === 'Enter') void submitZoneChild();
  });
  overlayRoot.querySelector('#btn-child-create')?.addEventListener('click', () => void submitZoneChild());
  overlayRoot.querySelector('#btn-remove-confirm')?.addEventListener('click', () => void submitZoneRemove());

  // 卡片长按菜单的动作
  overlayRoot.querySelectorAll('[data-card-node]').forEach((btn) => {
    btn.addEventListener('click', () => {
      const menu = state.cardNodeMenu;
      if (!menu) return;
      const action = btn.getAttribute('data-card-node');
      const card = menu.card || {};
      if (action !== 'pause' && action !== 'hold' && action !== 'relate') state.cardNodeMenu = null;
      if (action === 'view') return void openCardView(menu.id);
      if (action === 'edit') return openCardEdit(card);
      if (action === 'memory') return void openMemoryTree(menu.id, menu.title, 'prerequisite');
      if (action === 'relate') {
        state.cardNodeMenu = null;
        const system = menu.zone === 'system';
        const data = system ? state.systemData : state.todoData;
        const folders = system ? data.containers : data.folders;
        const folderId = (system ? card.systemFolderId : card.folderId) || data.cards.find((c) => c.id === menu.id)?.folderId;
        const containerTitle = folders.find((f) => f.id === folderId)?.title;
        return openCreateSheet({ related: true, zone: menu.zone, refId: menu.id, refTitle: menu.title, containerTitle });
      }
      if (action === 'pause') return void toggleCardPauseFromMenu(menu, !card.state?.reviewEnabled);
      if (action === 'hold') return void toggleCardHoldFromMenu(menu, !card.state?.hold);
      if (action === 'move') {
        state[treeZone().selection] = menu.id;
        return beginMove();
      }
      if (action === 'remove') return void removeCardFromMenu();
    });
  });

  overlayRoot.querySelector('#btn-view-edit')?.addEventListener('click', () => {
    if (state.cardView) openCardEdit(state.cardView);
  });

  // 记忆树只是压在卡片页上的抽屉，关掉要回到卡片，不能把卡片页一起丢掉
  overlayRoot.querySelector('#btn-view-memory')?.addEventListener('click', () => {
    if (!state.cardView) return;
    const { id, title } = state.cardView;
    openMemoryTree(id, title, 'memory');
  });

  overlayRoot.querySelector('#btn-view-overflow')?.addEventListener('click', () => {
    state.viewOverflowOpen = true;
    renderOverlays();
  });

  overlayRoot.querySelector('#btn-view-pause')?.addEventListener('click', async () => {
    if (!state.cardView) return;
    state.viewOverflowOpen = false;
    const nextEnabled = !state.cardView.state?.reviewEnabled;
    try {
      const res = await api.setCardPaused(state.cardView.id, {
        enabled: nextEnabled,
        sessionId: state.screen === 'review' ? state.snapshot?.sessionId : undefined,
      });
      state.cardView = res.card;
      if (res.snapshot) state.snapshot = res.snapshot;
      if (state.screen === 'browse') await reloadBrowseCards();
      showToast(nextEnabled ? '已恢复复习' : '已待办暂停');
      render();
    } catch (err) {
      showToast(err.message);
    }
  });

  overlayRoot.querySelector('#btn-view-hold')?.addEventListener('click', async () => {
    if (!state.cardView) return;
    state.viewOverflowOpen = false;
    const nextHold = !state.cardView.state?.hold;
    try {
      const res = await api.setHold({
        id: state.cardView.id,
        hold: nextHold,
        sessionId: state.screen === 'review' ? state.snapshot?.sessionId : undefined,
      });
      state.cardView = res.card;
      if (res.snapshot) state.snapshot = res.snapshot;
      if (state.screen === 'browse') await reloadBrowseCards();
      showToast(nextHold ? '已标记留存判断' : '已取消留存判断');
      render();
    } catch (err) {
      showToast(err.message);
    }
  });

  const titleInput = overlayRoot.querySelector('#edit-title');
  const contentInput = overlayRoot.querySelector('#edit-content');
  const answerInput = overlayRoot.querySelector('#edit-answer');
  const tagsInput = overlayRoot.querySelector('#edit-tags');
  fitEditFields([contentInput, answerInput].filter(Boolean));

  titleInput?.addEventListener('input', () => { state.cardEdit.title = titleInput.value; });
  contentInput?.addEventListener('input', () => { state.cardEdit.content = contentInput.value; });
  contentInput?.addEventListener('focus', () => { state.cardEdit.activeField = 'content'; });
  answerInput?.addEventListener('input', () => { state.cardEdit.answer = answerInput.value; });
  answerInput?.addEventListener('focus', () => { state.cardEdit.activeField = 'answer'; });
  tagsInput?.addEventListener('input', () => { state.cardEdit.tagsText = tagsInput.value; });

  bindMarkdownTools(contentInput, answerInput);

  overlayRoot.querySelector('#btn-toggle-preview')?.addEventListener('click', async () => {
    const e = state.cardEdit;
    if (!e) return;
    if (!e.previewMode) {
      try {
        e.previewHtml = await api.renderMd(e.content, e.answer);
        e.previewMode = true;
      } catch (err) {
        showToast(err.message);
        return;
      }
    } else {
      e.previewMode = false;
    }
    renderOverlays();
  });

  overlayRoot.querySelector('#btn-save-edit')?.addEventListener('click', saveCardEdit);

  overlayRoot.querySelector('#btn-edit-overflow')?.addEventListener('click', () => {
    state.editOverflowOpen = true;
    renderOverlays();
  });

  overlayRoot.querySelector('#edit-menu-pause')?.addEventListener('click', async () => {
    const e = state.cardEdit;
    if (!e) return;
    state.editOverflowOpen = false;
    const nextEnabled = !e.card.state?.reviewEnabled;
    try {
      const res = await api.setCardPaused(e.card.id, {
        enabled: nextEnabled,
        sessionId: state.screen === 'review' ? state.snapshot?.sessionId : undefined,
      });
      e.card = res.card;
      if (state.cardView?.id === e.card.id) state.cardView = res.card;
      if (res.snapshot) state.snapshot = res.snapshot;
      if (state.screen === 'browse') await reloadBrowseCards();
      showToast(nextEnabled ? '已恢复复习' : '已待办暂停');
      render();
    } catch (err) {
      showToast(err.message);
    }
  });

  overlayRoot.querySelector('#edit-menu-hold')?.addEventListener('click', async () => {
    const e = state.cardEdit;
    if (!e) return;
    state.editOverflowOpen = false;
    if (draftValues(e) !== initialDrafts.get(e)) {
      renderOverlays();
      return showToast('请先保存修改再切换留存判断');
    }
    const nextHold = !e.card.state?.hold;
    try {
      const res = await api.setHold({
        id: e.card.id,
        hold: nextHold,
        sessionId: state.screen === 'review' ? state.snapshot?.sessionId : undefined,
      });
      e.card = res.card;
      e.tagsText = (res.card.tags || []).map((t) => t.raw === 'leech' ? t.raw : t.label).join(' ');
      if (nextHold && state.cardEdit === e) state.cardEdit = null;
      if (state.cardView?.id === e.card.id) state.cardView = res.card;
      if (res.snapshot) state.snapshot = res.snapshot;
      if (state.screen === 'browse') await reloadBrowseCards();
      showToast(nextHold ? '已标记留存判断' : '已取消留存判断');
      render();
    } catch (err) {
      showToast(err.message);
    }
  });

  overlayRoot.querySelector('#btn-edit-memory')?.addEventListener('click', () => {
    const e = state.cardEdit;
    if (!e) return;
    state.editOverflowOpen = false;
    const { id } = e.card;
    const title = e.title;
    // 保留编辑页，关掉记忆树后回来还能接着改，未保存的内容不丢
    openMemoryTree(id, title, 'memory');
  });
}

// 手机端页面路由：按当前页渲染外壳，再逐区绑定交互

function render() {
  if (state.screen === 'todo') appEl.innerHTML = renderTodoScreen();
  else if (state.screen === 'todo-study') appEl.innerHTML = renderTodoStudyScreen();
  else if (state.screen === 'system') appEl.innerHTML = renderSystemScreen();
  else if (state.screen === 'graph') appEl.innerHTML = renderGraphScreen();
  else if (state.screen === 'decks') appEl.innerHTML = renderDecksScreen();
  else if (state.screen === 'overview') appEl.innerHTML = renderOverviewScreen();
  else if (state.screen === 'browse') appEl.innerHTML = renderBrowseScreen();
  else if (state.screen === 'sync') appEl.innerHTML = renderSyncScreen();
  else if (state.screen === 'settings') appEl.innerHTML = renderSettingsScreen();
  else if (state.screen === 'nodeStats') appEl.innerHTML = renderNodeStatsScreen();
  else if (state.screen === 'nodeSettings') appEl.innerHTML = renderNodeSettingsScreen();
  else appEl.innerHTML = renderReviewScreen();

  if (treePicker) bindPicker();
  appEl.querySelector('#btn-relation-tree')?.addEventListener('click', () => {
    const card = selectedNode();
    if (!card || card.folder) return showToast('请先选中一张卡片');
    void openMemoryTree(card.id, card.title, 'memory');
  });
  bindTreeRows();
  bindTodoEvents();
  bindSystemEvents();
  bindGraphEvents();
  bindDeckEvents();
  bindBrowseEvents();
  bindSyncEvents();
  bindReviewEvents();
  bindSettingsEvents();
  bindZoneNodeEvents();
  bindShellEvents();
  renderOverlays();
}

/** 顶栏切区键、切区浮层与左侧抽屉的绑定。 */
function bindShellEvents() {
  appEl.querySelector('#btn-zone-switch')?.addEventListener('click', () => {
    state.zoneMenuOpen = true;
    render();
  });
  appEl.querySelectorAll('[data-sheet-close]').forEach((el) => {
    el.addEventListener('click', () => {
      state.zoneMenuOpen = false;
      render();
    });
  });
  appEl.querySelectorAll('.zone-switch-sheet [data-zone]').forEach((btn) => {
    btn.addEventListener('click', () => {
      const zone = btn.getAttribute('data-zone');
      state.zoneMenuOpen = false;
      if (zone && zone !== state.screen) void switchZone(zone);
      else render();
    });
  });

  appEl.querySelector('#btn-drawer')?.addEventListener('click', () => {
    state.drawerOpen = true;
    renderOverlays();
  });
}

// 手机端启动：预览工具条、返回键逐层退回与首屏数据预取

document.getElementById('btn-toggle-frame')?.addEventListener('click', (ev) => {
  const next = document.body.dataset.frame === 'phone' ? 'full' : 'phone';
  document.body.dataset.frame = next;
  ev.target.textContent = next === 'phone' ? '满屏视图' : '手机框视图';
});

document.getElementById('btn-dev-theme')?.addEventListener('click', (ev) => {
  const next = document.body.dataset.theme === 'light' ? 'dark' : 'light';
  document.body.dataset.theme = next;
  syncSystemBars();
  ev.target.textContent = next === 'light' ? '深色模式' : '浅色模式';
});

document.getElementById('btn-reset-db')?.addEventListener('click', async () => {
  try {
    await api.resetDemo();
    state.screen = 'decks';
    state.snapshot = null;
    state.memorySheet = null;
    state.againSheet = null;
    state.cardView = null;
    state.cardEdit = null;
    state.drawerOpen = false;
    state.overflowOpen = false;
    state.browsePopup = null;
    state.browseFilter = 'all';
    state.browseQuery = '';
    await loadDecks();
    showToast('隔离测试库已重置');
  } catch (err) {
    showToast(err.message);
  }
});

// 安卓系统返回键逐层退回浮层与页面，回到首页后返回 false 交由系统退出
// 返回时只比较可保存的草稿内容，预览与输入焦点变化不算编辑。
const initialDrafts = new WeakMap();

function draftValues(draft) {
  return JSON.stringify([draft.title, draft.content, draft.answer, draft.tagsText, draft.kind, draft.mode]);
}

function rememberDraft(draft) {
  initialDrafts.set(draft, draftValues(draft));
}

function closeDraft(key) {
  const draft = state[key];
  if (!draft || draft.saving || state.busy || document.getElementById('discard-edit')) return;
  const shown = draftValues(draft);
  const discard = () => {
    if (state[key] !== draft || draft.saving || state.busy || draftValues(draft) !== shown) return;
    state[key] = null;
    if (key === 'cardEdit') {
      releaseAttachments(draft);
      state.editOverflowOpen = false;
    }
    renderOverlays();
  };
  if (shown === initialDrafts.get(draft)) return discard();
  const dialog = document.createElement('dialog');
  dialog.id = 'discard-edit';
  dialog.setAttribute('aria-labelledby', 'discard-heading');
  dialog.innerHTML = '<strong id="discard-heading">放弃未保存的修改？</strong>' +
    '<div class="sheet-foot"><button class="btn-flat danger">确认</button>' +
    '<button class="btn-flat" autofocus>取消</button></div>';
  const [leave, stay] = dialog.querySelectorAll('button');
  stay.onclick = () => dialog.close();
  leave.onclick = () => { dialog.close(); discard(); };
  dialog.onclose = () => dialog.remove();
  document.body.append(dialog);
  dialog.showModal();
}

const backLayers = [
  'memorySheet', 'createPlan', 'removeSheet', 'createSheet', 'childSheet', 'cardNodeMenu', 'renameSheet', 'zoneNodeMenu',
  'editOverflowOpen', 'cardEdit', 'viewOverflowOpen', 'cardView', 'againSheet',
  'overflowOpen', 'browsePopup', 'drawerOpen', 'librarySheetOpen',
];

function navigateBack() {
  if (treePicker) { leavePicker(); return true; }
  const prompt = document.getElementById('format-dialog') || document.getElementById('discard-edit');
  if (prompt) { prompt.close(); return true; }
  const key = backLayers.find(name => state[name]);
  if (key) {
    if (key === 'cardEdit' || key === 'createSheet') closeDraft(key);
    else {
      state[key] = typeof state[key] === 'boolean' ? false : null;
      renderOverlays();
    }
    return true;
  }

  if (state.screen === 'todo-study') { void switchZone('todo'); return true; }
  if (state.screen === 'graph') { void switchZone('system'); return true; }
  if (state.screen === 'nodeStats' || state.screen === 'nodeSettings') { void switchZone('decks'); return true; }
  if (state.screen === 'review') { openOverview(state.selectedDeckId, state.selectedDeckTitle); return true; }
  if (state.screen === 'browse') {
    if (state.browseReturnScreen === 'overview') openOverview(state.selectedDeckId, state.selectedDeckTitle);
    else { state.screen = 'decks'; loadDecks(); }
    return true;
  }
  if (state.screen === 'overview' || state.screen === 'sync' || state.screen === 'settings' || state.screen === 'todo' || state.screen === 'system') {
    state.screen = 'decks';
    loadDecks();
    return true;
  }
  return false;
}
window.__kasaneriHandleBack = navigateBack;

syncSystemBars();

Promise.allSettled([api.decks(), api.todoTree(), api.systemTree()]).then(([d, tRes, sRes]) => {
  if (d.status === 'fulfilled' && d.value) state.deckData = d.value;
  if (tRes.status === 'fulfilled' && tRes.value) state.todoData = tRes.value;
  if (sRes.status === 'fulfilled' && sRes.value) state.systemData = sRes.value;
  render();
});
