// 本文件由 mobile/build-app.mjs 按 src/ 模块顺序拼接生成，修改请改 src/ 下的源文件。

// 手机端共享状态、DOM 句柄与通用展示辅助

const appEl = document.getElementById('app');
const overlayRoot = document.getElementById('overlay-root');
const toastEl = document.getElementById('toast');

let toastTimer = null;
function showToast(msg) {
  toastEl.textContent = msg;
  toastEl.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { toastEl.hidden = true; }, 2200);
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
  systemMoveSheetOpen: false,
  librarySheetOpen: false,
  libraries: { activeId: '', items: [] },
  todoRowLimit: 300,
  zoneMenuOpen: false,
  moveSheetOpen: false,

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
  cardView: null,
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
      pressTimer = setTimeout(() => {
        longPressed = true;
        if (state.screen === 'decks') {
          showToast('牌组长按暂不支持新建');
          return;
        }
        openCreateSheet({
          zone: state.screen === 'system' ? 'system' : 'todo',
          refId: id,
          refTitle: row.querySelector('.tree-name')?.textContent || '',
        });
      }, 550);
    });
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
    row.addEventListener('dblclick', (ev) => {
      if (ev.target.closest('[data-toggle-node]')) return;
      if (row.getAttribute('data-has-kids') === '1') {
        toggleTreeNode(id);
        return;
      }
      // 叶子节点双击即打开查看页；复习区打开的是牌组概览
      if (state.screen === 'decks') openOverview(id, row.querySelector('.tree-name')?.textContent || '');
      else if (row.getAttribute('data-kind') !== 'folder') openCardView(id);
    });
  });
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
  state.createSheet = { title: '', mode: 'child', ...payload };
  renderOverlays();
  requestAnimationFrame(() => document.getElementById('create-title')?.focus());
}

async function submitCreateSheet(kind) {
  const sheet = state.createSheet;
  if (!sheet) return;
  const title = (sheet.title || '').trim();
  const zone = sheet.zone === 'system' ? 'system' : sheet.zone === 'review' ? 'review' : 'todo';
  const body = { zone, containerId: sheet.containerId, title: title || '新建卡片' };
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
    state.createSheet = null;
    if (zone === 'system') await loadSystem();
    else if (zone === 'review') await loadDecks();
    else await loadTodo();
    showToast(kind === 'related' ? '已新建关联卡片' : '已新建卡片');
    if (data.card?.id) openCardEditById(data.card.id);
  } catch (err) {
    showToast(String(err.message || err));
  }
}

async function handleQuickCreateCard(zone, containerId) {
  openCreateSheet({ zone, containerId });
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
      showToast(!isHold ? '已标记留存判定' : '已取消留存判定');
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
    state.memorySheet = { cardId, cardTitle, branch, tree };
    renderOverlays();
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
  state.overflowOpen = false;
  state.editOverflowOpen = false;
  state.cardEdit = {
    card,
    title: card.title,
    content: card.content || '',
    answer: card.answer || '',
    tagsText: (card.tags || []).map((t) => t.label.replace(/\(\d+\)$/, '')).join(' '),
    previewMode: false,
    previewHtml: { contentHtml: card.contentHtml, answerHtml: card.answerHtml },
    activeField: 'content',
  };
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
    if (state.screen === 'browse') await reloadBrowseCards();
    state.cardEdit = null;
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
  const rows = [];
  const walk = (parentId, depth, ancestors) => {
    const list = children.get(parentId) || [];
    list.forEach((node, index) => {
      const kids = children.get(node.id) || [];
      const collapsed = state.collapsedTodoFolders.has(node.id);
      const last = index === list.length - 1;
      rows.push(renderTreeRow(node, depth, kids.length > 0, collapsed, state.selectedTodoId === node.id, last, ancestors));
      if (!collapsed) walk(node.id, depth + 1, [...ancestors, last]);
    });
  };
  walk(null, 0, []);
  const shown = rows.slice(0, state.todoRowLimit);
  const more = rows.length > shown.length
    ? `<button type="button" class="tree-more" data-todo-more="1">还有 ${rows.length - shown.length} 项，点击继续展开</button>`
    : '';

  const zoneSheet = renderZoneSheet();
  const moveSheet = state.moveSheetOpen
    ? `<div class="sheet-mask" data-sheet-close="1"></div>
       <div class="todo-move-sheet">
         <div class="sheet-title">移至…</div>
         <div class="sheet-list">
           ${folders
             .filter((f) => f.id !== state.selectedTodoId)
             .map((f) => `<button type="button" data-move-target="${esc(f.id)}">${esc(f.title)}</button>`)
             .join('')}
         </div>
         <button type="button" class="sheet-cancel" data-sheet-close="1">取消</button>
       </div>`
    : '';

  return `
    <div class="appbar">
      <button type="button" class="ab-btn" id="btn-drawer" title="菜单">☰</button>
      <div class="ab-title">待办</div>
      <div class="abbar-right">
        <button type="button" class="ab-btn" id="btn-todo-add" title="新建待办卡片">＋</button>
        <button type="button" class="ab-btn ab-btn-zone" id="btn-zone-switch" title="切换区域">
          <svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m12.83 2.18a2 2 0 0 0-1.66 0L2.6 6.08a1 1 0 0 0 0 1.83l8.58 3.91a2 2 0 0 0 1.66 0l8.58-3.9a1 1 0 0 0 0-1.83Z"/><path d="m22 17.65-9.17 4.16a2 2 0 0 1-1.66 0L2 17.65"/><path d="m22 12.65-9.17 4.16a2 2 0 0 1-1.66 0L2 12.65"/></svg>
        </button>
      </div>
    </div>
    <div class="scroll-area has-toolbar">
      <div class="tree-header">
        <span class="tree-header-title">待办树</span>
        <button type="button" class="tree-header-btn" id="btn-todo-collapse" title="全部折叠">⊟</button>
      </div>
      <div class="zone-tree-list mobile-tree">
        ${rows.length ? shown.join('') + more : '<div class="empty-hint">暂无待办卡片</div>'}
      </div>
    </div>
    <nav class="todo-toolbar" aria-label="待办操作">
      <button type="button" data-todo-bar="view">查看</button>
      <button type="button" data-todo-bar="move">移至</button>
      <button type="button" data-todo-bar="study">待办</button>
    </nav>
    ${moveSheet}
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
        <button type="button" class="ab-btn" id="btn-todo-back" title="返回待办">←</button>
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
      <button type="button" class="ab-btn" id="btn-todo-back" title="返回待办">←</button>
      <div class="ab-title">待办阅读（剩 ${snap.remaining ?? 1}）</div>
      ${snap.canUndo ? '<button type="button" class="ab-btn" id="btn-todo-undo" title="撤销">↶</button>' : ''}
      <button type="button" class="ab-btn" id="btn-todo-memory" title="记忆树">⑂</button>
      <button type="button" class="ab-btn" id="btn-todo-edit" title="编辑卡片">✎</button>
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
    void handleQuickCreateCard('todo', '__all__');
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
      if (action === 'move') {
        if (!id) return showToast('先选中一张卡片');
        state.moveSheetOpen = true;
        render();
        return;
      }
      if (action === 'study') {
        const selectedIsFolder =
          id && appEl.querySelector(`[data-tree-node="${id}"]`)?.getAttribute('data-kind') === 'folder';
        void startTodoStudy(selectedIsFolder ? id : '__all__');
      }
    });
  });
  appEl.querySelectorAll('[data-move-target]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const folderId = btn.getAttribute('data-move-target');
      const id = state.selectedTodoId;
      if (!id) return;
      try {
        const res = await fetch('/api/todo/move', {
          method: 'POST',
          headers: { 'content-type': 'application/json' },
          body: JSON.stringify({ cardId: id, folderId }),
        });
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || '移动失败');
        state.todoData = data;
        state.moveSheetOpen = false;
        showToast('已移动');
        render();
      } catch (err) {
        showToast(String(err.message || err));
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

  const rows = [];
  const walk = (parentId, depth, ancestors) => {
    const list = children.get(parentId) || [];
    list.forEach((node, index) => {
      const kids = children.get(node.id) || [];
      const collapsed = state.collapsedSystemFolders.has(node.id);
      const last = index === list.length - 1;
      rows.push(renderTreeRow(node, depth, kids.length > 0, collapsed, state.selectedSystemId === node.id, last, ancestors));
      if (!collapsed) walk(node.id, depth + 1, [...ancestors, last]);
    });
  };
  walk(null, 0, []);
  const shown = rows.slice(0, state.systemRowLimit);
  const more = rows.length > shown.length
    ? `<button type="button" class="tree-more" data-system-more="1">还有 ${rows.length - shown.length} 项，点击继续展开</button>`
    : '';
  const moveSheet = state.systemMoveSheetOpen
    ? `<div class="sheet-mask" data-sheet-close="1"></div>
       <div class="todo-move-sheet">
         <div class="sheet-title">移至…</div>
         <div class="sheet-list">
           ${containers
             .filter((item) => item.id !== state.selectedSystemId)
             .map((item) => `<button type="button" data-system-move-target="${esc(item.id)}">${esc(item.title)}</button>`)
             .join('')}
         </div>
         <button type="button" class="sheet-cancel" data-sheet-close="1">取消</button>
       </div>`
    : '';

  return `
    <div class="appbar">
      <button type="button" class="ab-btn" id="btn-drawer" title="菜单">☰</button>
      <div class="ab-title">体系</div>
      <div class="abbar-right">
        <button type="button" class="ab-btn" id="btn-system-add" title="新建体系卡片">＋</button>
        <button type="button" class="ab-btn ab-btn-zone" id="btn-zone-switch" title="切换区域">
          <svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m12.83 2.18a2 2 0 0 0-1.66 0L2.6 6.08a1 1 0 0 0 0 1.83l8.58 3.91a2 2 0 0 0 1.66 0l8.58-3.9a1 1 0 0 0 0-1.83Z"/><path d="m22 17.65-9.17 4.16a2 2 0 0 1-1.66 0L2 17.65"/><path d="m22 12.65-9.17 4.16a2 2 0 0 1-1.66 0L2 12.65"/></svg>
        </button>
      </div>
    </div>
    <div class="scroll-area has-toolbar">
      <div class="tree-header">
        <span class="tree-header-title">体系树</span>
        <button type="button" class="tree-header-btn" id="btn-system-collapse" title="全部折叠">⊟</button>
      </div>
      <div class="zone-tree-list mobile-tree">
        ${rows.length ? shown.join('') + more : '<div class="empty-hint">暂无体系卡片</div>'}
      </div>
    </div>
    <nav class="todo-toolbar" aria-label="体系操作">
      <button type="button" data-system-bar="view">查看</button>
      <button type="button" data-system-bar="move">移至</button>
      <button type="button" data-system-bar="graph">图谱</button>
    </nav>
    ${moveSheet}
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
      if (action === 'move') {
        state.systemMoveSheetOpen = true;
        render();
      }
    });
  });
  appEl.querySelector('[data-system-more]')?.addEventListener('click', () => {
    state.systemRowLimit += 300;
    render();
  });
  appEl.querySelectorAll('[data-system-move-target]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const containerId = btn.getAttribute('data-system-move-target');
      const id = state.selectedSystemId;
      if (!id) return;
      try {
        const res = await fetch('/api/system/move', {
          method: 'POST',
          headers: { 'content-type': 'application/json' },
          body: JSON.stringify({ cardId: id, containerId }),
        });
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || '移动失败');
        state.systemData = data.tree;
        state.systemMoveSheetOpen = false;
        showToast('已移动');
        render();
      } catch (err) {
        showToast(String(err.message || err));
      }
    });
  });

  // 体系区交互
  appEl.querySelector('#btn-system-add')?.addEventListener('click', () => {
    const firstContainer = state.systemData.containers[0]?.id || '__all__';
    void handleQuickCreateCard('system', firstContainer);
  });
}

// 体系区图谱：本地力导向布局画布、拖动与双指缩放、点击节点查看卡片

const graph = {
  data: null,
  loading: false,
  error: '',
  scope: 'global',
  centerId: null,
  view: { scale: 1, x: 0, y: 0 },
  points: [],
  raf: 0,
  laidFor: null,
};

async function openGraph(centerId = null) {
  graph.scope = centerId ? 'local' : 'global';
  graph.centerId = centerId;
  graph.data = null;
  graph.error = '';
  state.screen = 'graph';
  state.drawerOpen = false;
  render();
  try {
    const params = new URLSearchParams({ scope: graph.scope, depth: '2' });
    if (centerId) params.set('centerId', centerId);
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
      <button type="button" class="ab-btn" id="btn-graph-back" title="返回体系">←</button>
      <div class="ab-title">图谱</div>
      <div class="abbar-right">
        <button type="button" class="ab-btn" id="btn-graph-scope" title="切换全库 / 局部">
          ${graph.scope === 'local' ? '局部' : '全库'}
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
    void openGraph(next || null);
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
      <button type="button" class="ab-btn" id="btn-drawer" title="菜单">☰</button>
      <div class="ab-title">复习</div>
      <div class="abbar-right">
        <button type="button" class="ab-btn" id="btn-deck-add" title="新建复习卡片">＋</button>
        <button type="button" class="ab-btn ab-btn-zone" id="btn-zone-switch" title="切换区域">
          <svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m12.83 2.18a2 2 0 0 0-1.66 0L2.6 6.08a1 1 0 0 0 0 1.83l8.58 3.91a2 2 0 0 0 1.66 0l8.58-3.9a1 1 0 0 0 0-1.83Z"/><path d="m22 17.65-9.17 4.16a2 2 0 0 1-1.66 0L2 17.65"/><path d="m22 12.65-9.17 4.16a2 2 0 0 1-1.66 0L2 12.65"/></svg>
        </button>
      </div>
    </div>
    <div class="scroll-area">
      <div class="tree-header">
        <span class="tree-header-title">牌组树</span>
        <button type="button" class="tree-header-btn" id="btn-deck-collapse" title="全部折叠">⊟</button>
      </div>
      <div class="deck-row is-all ${state.selectedDeckId === '__all__' ? 'is-selected' : ''}" data-deck-id="__all__" data-deck-title="全部牌组">
        <span class="deck-label">全部牌组</span>
        ${ankiCounts(totals)}
      </div>
      <div class="zone-tree-list mobile-tree">
        ${rows.length ? rows.join('') : '<div class="empty-hint">暂无牌组</div>'}
      </div>
    </div>
    <nav class="todo-toolbar" aria-label="复习操作">
      <button type="button" data-deck-bar="view">查看</button>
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
      <button type="button" class="ab-btn" id="btn-back-decks">←</button>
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
    void handleQuickCreateCard('review', state.selectedDeckId);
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
    hold: '筛选：留存判定',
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
        ? '<button type="button" class="ab-btn" id="btn-browse-back">←</button>'
        : '<button type="button" class="ab-btn" id="btn-drawer">☰</button>'}
      ${state.browseSearchOpen ? `
        <input type="text" class="appbar-search" id="cb-search-input" placeholder="搜索卡片、答案、标签..." value="${esc(state.browseQuery)}" />
        <button type="button" class="ab-btn" id="btn-cb-search-close">✕</button>
      ` : `
        <button type="button" class="appbar-dropdown-btn" id="btn-cb-deck">
          <span>${esc(activeDeckTitle)}</span>
          <span class="dd-caret">▾</span>
        </button>
        <div class="appbar-spacer"></div>
        <button type="button" class="ab-btn" id="btn-cb-search" title="搜索">⌕</button>
        <button type="button" class="ab-btn" id="btn-cb-sort" title="排序">⇅</button>
        <button type="button" class="ab-btn" id="btn-cb-filter" title="筛选">⋮</button>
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
          <div class="sync-row"><span class="sync-row-label">本机 ID</span><span class="sync-row-val">${esc(s.deviceId)}</span></div>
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
            <input type="text" class="text-input" id="sync-peer-name" placeholder="设备名（如：台式机 / T14）" value="${esc(state.syncNewPeerName)}" />
            <input type="text" class="text-input" id="sync-peer-addr" placeholder="地址（多个用逗号分隔，如 192.168.1.5:38641）" value="${esc(state.syncNewPeerAddr)}" />
            <button type="button" class="btn-flat" id="btn-sync-add-peer">添加对端设备</button>
          </div>
        </div>
      </div>
    </div>
  `;
}

/** 同步设置页的交互绑定。 */
function bindSyncEvents() {
  // 同步设置页交互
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
      showToast(err.message);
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
      showToast(err.message);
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
        <button type="button" class="ab-btn" id="btn-back-overview">←</button>
        <div class="appbar-title">${esc(snap?.deckTitle || '复习')}</div>
        <button type="button" class="ab-btn" id="btn-undo" title="撤销" ${snap?.canUndo ? '' : 'disabled'}>↶</button>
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
      <button type="button" class="ab-btn" id="btn-back-overview">←</button>
      <div class="appbar-title">${esc(snap.deckTitle)}</div>
      <button type="button" class="ab-btn" id="btn-undo" title="撤销" ${snap.canUndo ? '' : 'disabled'}>↶</button>
      <button type="button" class="ab-btn ab-btn-text" id="btn-memory-tree" title="记忆树">记忆树</button>
      <button type="button" class="ab-btn" id="btn-overflow" title="更多">⋮</button>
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
    const devBtn = document.getElementById('btn-dev-theme');
    if (devBtn) devBtn.textContent = next === 'light' ? '深色模式' : '浅色模式';
    render();
    showToast(next === 'dark' ? '已切换夜间模式' : '已切回浅色模式');
  });
}

// 浮层渲染：库切换、抽屉、筛选弹层、记忆树、卡片查看与编辑页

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
      ['hold', '仅看：留存判定'],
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
          <button type="button" class="popup-item" id="menu-hold-active">${isHold ? '取消留存判定' : '留存判定'}</button>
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
            <button type="button" class="ab-btn" data-close-overlay="again">✕</button>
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

  // 记忆树底部抽屉
  if (state.memorySheet) {
    const { cardTitle, branch, tree } = state.memorySheet;
    const rows = tree?.rows || [];
    const symFor = (row) => {
      if (row.role === 'current') return '●';
      if (row.prerequisiteDirection === 'requires') return '⊙';
      if (row.prerequisiteDirection === 'requiredBy') return '○';
      if (row.arrow) return '↗';
      return '·';
    };

    parts.push(`
      <div class="sheet-backdrop" data-close-overlay="memory">
        <div class="sheet" style="height:74%;" onclick="event.stopPropagation()">
          <div class="sheet-handle"></div>
          <div class="sheet-head">
            <div class="sheet-title">记忆树 · ${esc(cardTitle)}</div>
            <button type="button" class="ab-btn" data-close-overlay="memory">✕</button>
          </div>
          <div class="sheet-tabs">
            <button type="button" class="sheet-tab ${branch === 'prerequisite' ? 'active' : ''}" data-mem-branch="prerequisite">先修</button>
            <button type="button" class="sheet-tab ${branch === 'related' ? 'active' : ''}" data-mem-branch="related">关联</button>
            <button type="button" class="sheet-tab ${branch === 'memory' ? 'active' : ''}" data-mem-branch="memory">直属</button>
          </div>
          <div class="sheet-body">
            ${rows.length <= 1 ? '<p style="text-align:center;color:var(--text-muted);padding:24px 0;font-size:13px;">当前视角下暂无其他卡片</p>' : ''}
            ${rows.map((row) => `
              <div class="tree-row ${row.role === 'current' ? 'is-current' : ''}"
                   data-inspect-card="${esc(row.id)}"
                   style="padding-left:${16 + (row.depth || 0) * 18}px">
                <span class="tree-sym">${symFor(row)}</span>
                <span class="tree-title">${esc(row.title)}</span>
                <span class="tag-chip">${kindLabel(row.kind)}</span>
              </div>
            `).join('')}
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
          <button type="button" class="ab-btn" data-close-overlay="cardView">←</button>
          <div class="appbar-title">${kindLabel(c.kind)}卡</div>
          <button type="button" class="ab-btn ab-btn-text" id="btn-view-memory">记忆树</button>
          <button type="button" class="ab-btn ab-btn-accent" id="btn-view-edit">编辑</button>
          <button type="button" class="ab-btn" id="btn-view-overflow" title="更多">⋮</button>
        </div>
        <div class="scroll-area">
          <div class="card-canvas">
            <div class="card-subtle-head">
              <div class="card-title-line">${esc(c.title)}</div>
              <div class="card-tags-line">
                ${c.deckTitle ? `<span class="tag-chip">${esc(c.deckTitle)}</span>` : ''}
                ${isPaused ? '<span class="tag-chip paused">待办暂停</span>' : ''}
                ${isHold ? '<span class="tag-chip hold">留存判定</span>' : ''}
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
            <button type="button" class="popup-item" id="btn-view-hold">${isHold ? '取消留存判定' : '留存判定'}</button>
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
      ? '<span class="tag-chip hold">留存判定</span>'
      : isPaused
        ? '<span class="tag-chip paused">待办暂停</span>'
        : '';

    parts.push(`
      <div class="full-page">
        <div class="appbar">
          <button type="button" class="ab-btn" data-close-overlay="cardEdit">←</button>
          <div class="appbar-title">编辑卡片</div>
          <button type="button" class="ab-btn ab-btn-text" id="btn-toggle-preview">${e.previewMode ? '编辑' : '预览'}</button>
          <button type="button" class="ab-btn ab-btn-accent" id="btn-save-edit" title="保存">✓</button>
          <button type="button" class="ab-btn" id="btn-edit-overflow" title="更多">⋮</button>
        </div>
        ${c.deckTitle || statusChipHtml ? `
          <div class="editor-deck-strip">
            <span>${c.deckTitle ? `牌组：${esc(c.deckTitle)}` : `${kindLabel(c.kind)}卡`}</span>
            <span style="display:flex;align-items:center;gap:6px;">${statusChipHtml}<span>${kindLabel(c.kind)}卡</span></span>
          </div>
        ` : ''}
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

              <label class="field-label">${isCloze ? '编辑区（正面）' : '正文'}</label>
              <textarea class="md-textarea" id="edit-content">${esc(e.content)}</textarea>

              ${isCloze ? `
                <label class="field-label">答案区（背面）</label>
                <textarea class="md-textarea" id="edit-answer">${esc(e.answer)}</textarea>
              ` : ''}

              <label class="field-label">标签（空格分隔）</label>
              <input type="text" class="text-input" id="edit-tags" value="${esc(e.tagsText)}" />
            </div>
          `}
        </div>
      </div>
    `);

    if (state.editOverflowOpen) {
      parts.push(`
        <div class="popup-backdrop" data-close-overlay="editOverflow">
          <div class="popup-menu" onclick="event.stopPropagation()">
            ${isCloze && !isHold ? `
              <button type="button" class="popup-item" id="edit-menu-pause">${isPaused ? '恢复复习' : '待办暂停'}</button>
            ` : ''}
            <button type="button" class="popup-item" id="edit-menu-hold">${isHold ? '取消留存判定' : '留存判定'}</button>
            <div class="popup-sep"></div>
            <button type="button" class="popup-item" id="edit-menu-memory">查看记忆树</button>
          </div>
        </div>
      `);
    }
  }

  // 新建卡片浮层：长按某张卡时可额外选父级/子级/同级或改为关联卡
  if (state.createSheet) {
    const sheet = state.createSheet;
    const relative = Boolean(sheet.refId);
    parts.push(`
      <div class="sheet-backdrop" data-close-overlay="createSheet">
        <div class="sheet" onclick="event.stopPropagation()">
          <div class="sheet-handle"></div>
          <div class="sheet-head">
            <div class="sheet-title">${relative ? esc(sheet.refTitle || '新建卡片') : '新建卡片'}</div>
            <button type="button" class="ab-btn" data-close-overlay="createSheet">✕</button>
          </div>
          <div class="sheet-body">
            <div class="create-field">
              <input type="text" id="create-title" class="text-input" placeholder="卡片标题" value="${esc(sheet.title || '')}" />
            </div>
            ${
              relative
                ? `<div class="create-modes">
                     <button type="button" class="create-mode ${sheet.mode === 'parent' ? 'is-active' : ''}" data-create-mode="parent">父级</button>
                     <button type="button" class="create-mode ${sheet.mode === 'child' ? 'is-active' : ''}" data-create-mode="child">子级</button>
                     <button type="button" class="create-mode ${sheet.mode === 'sibling' ? 'is-active' : ''}" data-create-mode="sibling">同级</button>
                   </div>`
                : ''
            }
          </div>
          <div class="sheet-foot">
            ${relative ? '<button type="button" class="btn-flat" data-create-kind="related">新建关联卡片</button>' : ''}
            <button type="button" class="btn-flat danger" data-create-kind="${relative ? 'relative' : 'plain'}">
              ${relative ? '新建直属卡片' : '新建'}
            </button>
          </div>
        </div>
      </div>
    `);
  }

  overlayRoot.innerHTML = parts.join('');
  bindOverlayEvents();
}

// 浮层交互绑定：关闭、库切换、抽屉项、筛选弹层、记忆树与编辑页操作

function bindOverlayEvents() {
  overlayRoot.querySelectorAll('[data-close-overlay]').forEach((el) => {
    el.addEventListener('click', () => {
      const target = el.getAttribute('data-close-overlay');
      if (target === 'drawer') state.drawerOpen = false;
      if (target === 'browsePopup') state.browsePopup = null;
      if (target === 'overflow') state.overflowOpen = false;
      if (target === 'viewOverflow') state.viewOverflowOpen = false;
      if (target === 'editOverflow') state.editOverflowOpen = false;
      if (target === 'again') state.againSheet = null;
      if (target === 'memory') state.memorySheet = null;
      if (target === 'library') state.librarySheetOpen = false;
      if (target === 'createSheet') state.createSheet = null;
      if (target === 'cardView') { state.cardView = null; state.viewOverflowOpen = false; }
      if (target === 'cardEdit') { state.cardEdit = null; state.editOverflowOpen = false; }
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
  overlayRoot.querySelectorAll('[data-create-mode]').forEach((btn) => {
    btn.addEventListener('click', () => {
      if (!state.createSheet) return;
      state.createSheet.mode = btn.getAttribute('data-create-mode');
      renderOverlays();
      requestAnimationFrame(() => {
        const input = document.getElementById('create-title');
        if (input) {
          input.focus();
          input.setSelectionRange(input.value.length, input.value.length);
        }
      });
    });
  });
  overlayRoot.querySelectorAll('[data-create-kind]').forEach((btn) => {
    btn.addEventListener('click', () => void submitCreateSheet(btn.getAttribute('data-create-kind')));
  });

  overlayRoot.querySelector('#btn-view-edit')?.addEventListener('click', () => {
    if (state.cardView) openCardEdit(state.cardView);
  });

  overlayRoot.querySelector('#btn-view-memory')?.addEventListener('click', () => {
    if (state.cardView) {
      const { id, title } = state.cardView;
      state.cardView = null;
      openMemoryTree(id, title, 'prerequisite');
    }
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
      showToast(nextHold ? '已标记留存判定' : '已取消留存判定');
      render();
    } catch (err) {
      showToast(err.message);
    }
  });

  const titleInput = overlayRoot.querySelector('#edit-title');
  const contentInput = overlayRoot.querySelector('#edit-content');
  const answerInput = overlayRoot.querySelector('#edit-answer');
  const tagsInput = overlayRoot.querySelector('#edit-tags');

  titleInput?.addEventListener('input', () => { state.cardEdit.title = titleInput.value; });
  contentInput?.addEventListener('input', () => { state.cardEdit.content = contentInput.value; });
  contentInput?.addEventListener('focus', () => { state.cardEdit.activeField = 'content'; });
  answerInput?.addEventListener('input', () => { state.cardEdit.answer = answerInput.value; });
  answerInput?.addEventListener('focus', () => { state.cardEdit.activeField = 'answer'; });
  tagsInput?.addEventListener('input', () => { state.cardEdit.tagsText = tagsInput.value; });

  overlayRoot.querySelectorAll('[data-insert]').forEach((btn) => {
    btn.addEventListener('click', () => {
      const snippet = btn.getAttribute('data-insert');
      const target = state.cardEdit.activeField === 'answer' && answerInput ? answerInput : contentInput;
      if (!target) return;
      const start = target.selectionStart ?? target.value.length;
      const end = target.selectionEnd ?? target.value.length;
      target.value = target.value.slice(0, start) + snippet + target.value.slice(end);
      target.focus();
      target.selectionStart = target.selectionEnd = start + snippet.length;
      if (target === answerInput) state.cardEdit.answer = target.value;
      else state.cardEdit.content = target.value;
    });
  });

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
    const nextHold = !e.card.state?.hold;
    try {
      const res = await api.setHold({
        id: e.card.id,
        hold: nextHold,
        sessionId: state.screen === 'review' ? state.snapshot?.sessionId : undefined,
      });
      e.card = res.card;
      e.tagsText = (res.card.tags || []).map((t) => t.label.replace(/\(\d+\)$/, '')).join(' ');
      if (state.cardView?.id === e.card.id) state.cardView = res.card;
      if (res.snapshot) state.snapshot = res.snapshot;
      if (state.screen === 'browse') await reloadBrowseCards();
      showToast(nextHold ? '已标记留存判定' : '已取消留存判定');
      render();
    } catch (err) {
      showToast(err.message);
    }
  });

  overlayRoot.querySelector('#edit-menu-memory')?.addEventListener('click', () => {
    const e = state.cardEdit;
    if (!e) return;
    state.editOverflowOpen = false;
    const { id, title } = e.card;
    state.cardEdit = null;
    openMemoryTree(id, title, 'prerequisite');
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
  else appEl.innerHTML = renderReviewScreen();

  bindTreeRows();
  bindTodoEvents();
  bindSystemEvents();
  bindGraphEvents();
  bindDeckEvents();
  bindBrowseEvents();
  bindSyncEvents();
  bindReviewEvents();
  bindSettingsEvents();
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
      state.moveSheetOpen = false;
      state.systemMoveSheetOpen = false;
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
window.__kasaneriHandleBack = () => {
  if (state.editOverflowOpen) { state.editOverflowOpen = false; renderOverlays(); return true; }
  if (state.viewOverflowOpen) { state.viewOverflowOpen = false; renderOverlays(); return true; }
  if (state.overflowOpen) { state.overflowOpen = false; renderOverlays(); return true; }
  if (state.browsePopup) { state.browsePopup = null; renderOverlays(); return true; }
  if (state.cardEdit) { state.cardEdit = null; renderOverlays(); return true; }
  if (state.cardView) { state.cardView = null; renderOverlays(); return true; }
  if (state.againSheet) { state.againSheet = null; renderOverlays(); return true; }
  if (state.memorySheet) { state.memorySheet = null; renderOverlays(); return true; }
  if (state.createSheet) { state.createSheet = null; renderOverlays(); return true; }
  if (state.drawerOpen) { state.drawerOpen = false; renderOverlays(); return true; }
  if (state.screen === 'todo-study') { void switchZone('todo'); return true; }
  if (state.screen === 'graph') { void switchZone('system'); return true; }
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
};

Promise.allSettled([api.decks(), api.todoTree(), api.systemTree()]).then(([d, tRes, sRes]) => {
  if (d.status === 'fulfilled' && d.value) state.deckData = d.value;
  if (tRes.status === 'fulfilled' && tRes.value) state.todoData = tRes.value;
  if (sRes.status === 'fulfilled' && sRes.value) state.systemData = sRes.value;
  render();
});
