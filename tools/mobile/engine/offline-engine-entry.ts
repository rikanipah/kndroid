import MarkdownIt from 'markdown-it';
import katex from 'katex';
import { afterShortGrade, dependencies, type WholeShortTerm } from './offline-prerequisites';
import { withRetention, type RetentionSource } from './offline-retention';
import { dueForReading, offlineTodo, readingDefaults, readingOp, todoPriority, type OfflineReading, type OfflineReadingLog } from './offline-todo';
import { DefaultScheduler, type Steps } from 'ts-fsrs';
import { migrateFSRS6Parameters } from 'ts-fsrs/models/fsrs-6';
import { wrapFsrs6Scheduler } from '../src/core/fsrs6-f32';
import { normalizeReviewOverrides, normalizeSettings, type ReviewSettings as DeckSettings } from '../src/core/settings';
import { todoOrigin } from '../src/core/todo-cycle';
import { nextDayStartMs, offsetStudyDayStart } from '../src/core/study-day';
import { checkDeckWeights, gradePlan, reviewDeckIds, reviewProfiles, reviewQueue } from './offline-review';
import { splitTags, tagFromLabel, tagLabel } from '../src/core/tags';
import { DEFAULT_REVIEW_DECK_ID } from '../src/core/models';

const DAY_MS = 86400000;

// Markdown + KaTeX 渲染器（离线同源）
const md = new MarkdownIt({ html: false, linkify: true, breaks: true });

// 只渲染普通附件。遮挡等扩展标记不能回退显示未经遮挡的原图。
md.inline.ruler.before('image', 'cardAsset', (state, silent) => {
  const bridge = (window as any).CardImages;
  if (!bridge || !state.src.startsWith('![[asset:', state.pos)) return false;
  const match = /^!\[\[asset:([a-f0-9]{64})(?:\|([1-9]\d{0,3}))?(?:\|ir-name=([a-zA-Z0-9_.!~*'()%-]{1,255}))?\]\]/.exec(
    state.src.slice(state.pos, state.posMax));
  if (!match) return false;
  if (!silent) {
    const id = match[1];
    let name = '附件';
    try { if (match[3]) name = decodeURIComponent(match[3]); } catch { return false; }
    const kind = bridge.kind?.(id) || 'image';
    const src = 'https://card-images.invalid/' + id;
    if (kind === 'image') {
      const token = state.push('cardImage', 'img', 0);
      token.attrSet('class', 'card-image');
      token.attrSet('src', src);
      token.attrSet('alt', '图片未就绪');
      if (match[2]) token.attrSet('width', match[2]);
    } else if (kind === 'audio' || kind === 'video') {
      const media = state.push('cardMediaOpen', kind, 1);
      media.attrSet('class', 'card-media');
      media.attrSet('controls', '');
      media.attrSet('preload', 'metadata');
      media.attrSet('playsinline', '');
      media.attrSet('src', src);
      state.push('cardMediaClose', kind, -1);
    } else {
      const file = state.push('cardFileOpen', 'span', 1);
      file.attrSet('class', 'card-file');
      state.push('text', '', 0).content = (kind === 'missing' ? '本机缺少附件 · ' : '文件 · ') + name;
      state.push('cardFileClose', 'span', -1);
    }
  }
  state.pos += match[0].length;
  return true;
});

function renderLatexInHtml(html: string): string {
  // 先处理块公式 $$...$$，再处理行内公式 $...$
  let out = html.replace(/\$\$([\s\S]+?)\$\$/g, (_m, expr) => {
    try {
      return katex.renderToString(expr.trim(), { displayMode: true, throwOnError: false });
    } catch {
      return expr;
    }
  });
  out = out.replace(/(?<!\\)\$([^$\n]+?)\$/g, (_m, expr) => {
    try {
      return katex.renderToString(expr.trim(), { displayMode: false, throwOnError: false });
    } catch {
      return expr;
    }
  });
  return out;
}

function renderMd(text: string): string {
  const raw = String(text || '');
  // 在进入 markdown-it 前先保护数学公式避免下划线/反斜杠被转义
  const tokens: string[] = [];
  const protect = (src: string) => {
    let s = src.replace(/\$\$([\s\S]+?)\$\$/g, (_m, expr) => {
      const idx = tokens.length;
      try {
        tokens.push(katex.renderToString(expr.trim(), { displayMode: true, throwOnError: false }));
      } catch {
        tokens.push(_m);
      }
      return `@@KATEX_BLOCK_${idx}@@`;
    });
    s = s.replace(/(?<!\\)\$([^$\n]+?)\$/g, (_m, expr) => {
      const idx = tokens.length;
      try {
        tokens.push(katex.renderToString(expr.trim(), { displayMode: false, throwOnError: false }));
      } catch {
        tokens.push(_m);
      }
      return `@@KATEX_INLINE_${idx}@@`;
    });
    return s;
  };
  let html = md.render(protect(raw));
  html = html.replace(/@@KATEX_(?:BLOCK|INLINE)_(\d+)@@/g, (_m, i) => tokens[Number(i)] ?? '');
  return renderLatexInHtml(html);
}

interface NativeBridge {
  loadSnapshot(): string;
  saveSnapshot(json: string): void;
  commitReading(snapshot: string, opJson: string): boolean;
  undoReading(snapshot: string, eventId: string): boolean;
  commitReview(snapshot: string, opsJson: string): boolean;
  undoReview(snapshot: string, idsJson: string): boolean;
  deckSettingsHash?(text: string): string;
  syncStatus(): string;
  syncSaveConfig(json: string): string;
  syncRun(full: boolean): string;
}
interface StoredDeck {
  id: string;
  parentId: string | null;
  title: string;
  position: number;
}

export interface StoredCard extends OfflineReading {
  readingPoints?: unknown[];
  readingPointsProtected?: boolean;
  retentionSource?: RetentionSource;
  reviewEligible?: boolean;
  id: string;
  kind: 'topic' | 'material' | 'cloze';
  parentId: string | null;
  sourceId?: string | null;
  anchor?: unknown;
  folderId?: string | null;
  systemFolderId?: string | null;
  systemParentId?: string | null;
  systemPosition?: number;
  title: string;
  content: string;
  answer: string;
  revision: number;
  deckId: string;
  enabled: boolean;
  stage: number;
  dueAt: number;
  buriedUntil: number;
  state: any;
  tags: string[];
  lapses: number;
}

interface ReferenceInput {
  kind?: string;
  deckId?: string;
  containerId?: string;
  cardId: string;
  mode?: string;
  zone?: string;
  title?: string;
  content?: string;
  answer?: string;
}

interface StoredFolder {
  id: string;
  parentId: string | null;
  title: string;
  position: number;
}

interface StoredRelation {
  parentId: string;
  childId: string;
  kind: 'memory' | 'related' | 'sibling';
  relatedRole?: 'parent' | 'child' | 'sibling';
}

interface StoredPrerequisite {
  prerequisiteId: string;
  dependentId: string;
}

interface StoredLog {
  eventId?: string; // 旧快照没有事件 ID，同卡同刻也不能据此补配。
  beforeStage?: number;
  beforeDayLearning?: number;
  undoneAt?: number | null;
  nodeId: string;
  reviewedAt: number;
  rating: number;
}

export interface OfflineDbState {
  decks: StoredDeck[];
  folders: StoredFolder[];
  systemFolders: StoredFolder[];
  cards: StoredCard[];
  relations: StoredRelation[];
  prerequisites: StoredPrerequisite[];
  logs: StoredLog[];
  readingLogs: OfflineReadingLog[];
  settings?: unknown;
  deckSettings: Record<string, Partial<DeckSettings>>;
  deckVersions?: Record<string, { valueHash: string }>;
  deckEdited?: Record<string, true>;
  deckPending?: Record<string, string>;
}

function uuid(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID();
  }
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    return (c === 'x' ? r : (r & 0x3) | 0x8).toString(16);
  });
}

function formatPreviewText(dueAt: number, days: number | undefined, now: number): string {
  if (typeof days === 'number' && days >= 1) {
    const d = Math.round(days);
    if (d < 30) return `${d}天`;
    if (d < 365) return `${(d / 30).toFixed(1).replace(/\.0$/, '')}个月`;
    return `${(d / 365).toFixed(1).replace(/\.0$/, '')}年`;
  }
  const diffSec = Math.max(1, Math.round((dueAt - now) / 1000));
  if (diffSec < 60) return '<1分钟';
  const mins = Math.round(diffSec / 60);
  if (mins < 60) return `${mins}分钟`;
  const hours = Math.round(mins / 60);
  if (hours < 24) return `${hours}小时`;
  return `${Math.round(hours / 24)}天`;
}

function createOfflineEngine(native: NativeBridge) {
  const schedulerCache = new Map<string, Promise<any>>();
  async function buildScheduler(settings: DeckSettings) {
    const weights = settings.fsrsWeights.length
      ? settings.fsrsVersion === 'FSRS-6'
        ? migrateFSRS6Parameters(settings.fsrsWeights)
        : settings.fsrsWeights
      : undefined;
    const scheduler = await DefaultScheduler({
      version: settings.fsrsVersion,
      desiredRetention: settings.desiredRetention,
      maximumInterval: settings.maximumInterval,
      enableShortTerm: settings.enableShortTerm,
      enableFuzz: false,
      ...(weights ? { weights } : {}),
      learningSteps: settings.enableShortTerm ? settings.learningSteps as Steps : [],
      relearningSteps: settings.enableShortTerm ? settings.relearningSteps as Steps : [],
      allowModelOverride: false,
    });
    return settings.fsrsVersion === 'FSRS-6' ? wrapFsrs6Scheduler(scheduler, weights) : scheduler;
  }
  let db: OfflineDbState = loadDb();
  let session: {
    id: string;
    deckId: string | null;
    queue: string[];
    current: string | null;
    token: string;
    completed: number;
    cycle?: WholeShortTerm;
  } | null = null;
  const undoStack: Array<{ snapshot: string; sessionId: string; cardId: string; eventIds?: string[]; cycle?: WholeShortTerm }> = [];

  let snapshotUnavailable = false;
  let pendingOperations = 0;
  let grading = false;
  function loadDb(afterSync = false): OfflineDbState {
    const raw = native.loadSnapshot();
    const parsed = raw ? JSON.parse(raw) : {};
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed) ||
      (afterSync && !Array.isArray(parsed.cards)) ||
      ['cards','folders','systemFolders','decks','relations','prerequisites','logs','readingLogs']
        .some(key => key in parsed && !Array.isArray(parsed[key]))) {
      throw Error('本机快照无法读取，请检查后重试。');
    }
    return {
      ...parsed,
      decks: Array.isArray(parsed.decks) && parsed.decks.length
        ? parsed.decks
        : [{ id: DEFAULT_REVIEW_DECK_ID, parentId: null, title: '默认牌组', position: -999999 }],
      folders: Array.isArray(parsed.folders) && parsed.folders.length
        ? parsed.folders
        : [{ id: 'folder:unfiled', parentId: null, title: '默认', position: -999999 }],
      systemFolders: Array.isArray(parsed.systemFolders) && parsed.systemFolders.length
        ? parsed.systemFolders
        : [{ id: 'system-folder:default', parentId: null, title: '默认体系', position: -999999 }],
      cards: Array.isArray(parsed.cards) ? parsed.cards : [],
      relations: Array.isArray(parsed.relations) ? parsed.relations : [],
      prerequisites: Array.isArray(parsed.prerequisites) ? parsed.prerequisites : [],
      settings: parsed.settings,
      readingLogs: Array.isArray(parsed.readingLogs) ? parsed.readingLogs : [],
      logs: Array.isArray(parsed.logs) ? parsed.logs : [],
      deckSettings: parsed.deckSettings && typeof parsed.deckSettings === 'object' ? parsed.deckSettings : {},
    };
  }

  function persistDb() {
    native.saveSnapshot(JSON.stringify(db));
  }

  /** 按牌组的有效参数取调度器；参数相同的牌组共用一份。 */
  function schedulerFor(deckId: string | null) {
    const settings = reviewProfiles(db).resolve(deckId);
    const key = JSON.stringify(settings);
    let cached = schedulerCache.get(key);
    if (!cached) {
      cached = buildScheduler(settings);
      schedulerCache.set(key, cached);
    }
    return cached;
  }

  // 体系位置与待办位置相互独立。无体系位置的旧卡保留原先的相对顺序。
  function systemOrder(a: StoredCard, b: StoredCard) {
    if (a.systemPosition == null) return b.systemPosition == null ? 0 : 1;
    if (b.systemPosition == null) return -1;
    return a.systemPosition - b.systemPosition || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0);
  }

  function getCard(id: string): StoredCard | undefined {
    return db.cards.find((c) => c.id === id);
  }

  function deckSubtree(deckId: string | null): Set<string> | null {
    if (!deckId || deckId === '__all__') return null;
    const children = new Map<string | null, string[]>();
    for (const d of db.decks) {
      const list = children.get(d.parentId) || [];
      list.push(d.id);
      children.set(d.parentId, list);
    }
    const set = new Set<string>();
    const stack = [deckId];
    while (stack.length) {
      const cur = stack.pop()!;
      if (set.has(cur)) continue;
      set.add(cur);
      for (const ch of children.get(cur) || []) stack.push(ch);
    }
    return set;
  }

  function isCardDue(card: StoredCard, now: number, ahead = normalizeSettings(db.settings).learnAheadMinutes, graph = dependencies(db, now)): boolean {
    if (card.kind !== 'cloze' || !card.enabled || card.reviewEligible === false) return false;
    if (card.tags.includes('hold')) return false;
    if (card.buriedUntil > now) return false;
    if (graph.blocked.has(card.id)) return false;
    if (card.stage === 0) return (card.dueAt ?? 0) <= now;
    const learnAhead = (card.stage === 1 || card.stage === 3) && !card.state?.dayLearning ? ahead * 60000 : 0;
    return card.dueAt <= now + learnAhead;
  }

  // 一次同步计数内只共享索引。各作用域的剩余额度、排序和队列仍独立计算。
  function reviewIndexes(now: number) {
    return { graph: dependencies(db, now), deckIds: reviewDeckIds(db) };
  }

  function candidates(scope: Set<string> | null, now: number, indexes = reviewIndexes(now)) {
    const ahead = normalizeSettings(db.settings).learnAheadMinutes;
    const { graph, deckIds } = indexes;
    const due = db.cards.filter(c => (!scope || scope.has(c.deckId)) && isCardDue(c, now, ahead, graph));
    return graph.ordered(reviewQueue(db, now, scope, due, deckIds));
  }

  function countsForScope(scope: Set<string> | null, now: number, indexes = reviewIndexes(now)) {
    let n = 0;
    let l = 0;
    let r = 0;
    const total = db.cards.filter(c => c.kind === 'cloze' && (!scope || scope.has(c.deckId))).length;
    for (const c of candidates(scope, now, indexes)) {
      if (c.stage === 0) n += 1;
      else if (c.stage === 1 || c.stage === 3) l += 1;
      else if (c.stage === 2) r += 1;
    }
    return { new: n, learning: l, review: r, total };
  }

  function formatTags(card: StoredCard) {
    return (card.tags || []).map((raw) => ({
      raw,
      label: raw === 'leech' && card.lapses > 0 ? `leech(${card.lapses})` : tagLabel(raw),
    }));
  }

  function serializeCardDetail(source: string | StoredCard) {
    const c = typeof source === 'string' ? getCard(source) : source;
    if (!c) return null;
    const now = Date.now();
    const deckTitle = c.kind === 'cloze'
      ? (db.decks.find((d) => d.id === c.deckId)?.title || '默认牌组')
      : null;
    const prereq = dependencies(db, now).details(c.id);
    return {
      id: c.id,
      kind: c.kind,
      folderId: c.folderId,
      systemFolderId: c.systemFolderId,
      title: c.title,
      revision: c.revision,
      content: c.content,
      answer: c.answer,
      contentHtml: renderMd(c.content),
      answerHtml: renderMd(c.answer),
      deckId: c.kind === 'cloze' ? c.deckId : null,
      deckTitle,
      tags: formatTags(c),
      state: {
        enabled: c.enabled,
        reviewEnabled: c.kind === 'cloze' && c.enabled,
        buried: c.buriedUntil > now,
        hold: c.tags.includes('hold'),
      },
      prerequisites: prereq,
    };
  }

  async function applyFsrsToCard(c: StoredCard, rating: 1 | 2 | 3 | 4, now: number, eventId: string, repeatState?: string) {
    const sched = await schedulerFor(c.deckId || null);
    const beforeState = c.state ? JSON.stringify(c.state) : 'null';
    const plan = gradePlan(db, c, sched, now);
    const scheduled = plan.grade(rating, repeatState);
    const stored = JSON.parse(scheduled.serializedState);
    db.logs.push({ eventId, nodeId: c.id, reviewedAt: now, rating, beforeStage: c.stage, beforeDayLearning: c.state?.dayLearning ?? 0 });
    c.state = stored;
    c.stage = scheduled.nextStage;
    c.dueAt = scheduled.dueAtMs;
    c.buriedUntil = 0;
    c.tags = c.tags.filter((t) => t !== 'buried');
    c.lapses = scheduled.lapses;
    c.revision += 1;

    return {
      id: eventId,
      kind: 'fsrs',
      nodeId: c.id,
      reviewedAt: now,
      rating,
      algorithmVersion: plan.algorithmVersion,
      beforeState,
      afterState: JSON.stringify(stored),
      details: JSON.stringify(repeatState ? { shortTermRepeat: true } : {}),
      undoneAt: null,
    };
  }

  async function buildSnapshot() {
    if (!session) return null;
    const now = Date.now();
    const { deckId } = session;
    const scope = deckSubtree(deckId);
    const deckTitle = deckId
      ? (db.decks.find((d) => d.id === deckId)?.title || '复习')
      : '全部牌组';

    const target = session.cycle && dependencies(db, now).target(session.cycle);
    if (!target) session.cycle = undefined;
    if (target) {
      const within = target.dueAt <= now + normalizeSettings(db.settings).learnAheadMinutes * 60000;
      const chosen = within && reviewQueue(db, now, scope, [target]).length ? target.id : null;
      if (session.current !== chosen) session.token = uuid();
      session.current = chosen;
    } else if (!session.current || !getCard(session.current) || !isCardDue(getCard(session.current)!, now)) {
      const due = candidates(scope, now);
      // 提前学习只在当前到期队列为空时使用，不抢先于已到期的复习或新卡。
      session.current = (due.find(c => (c.dueAt ?? 0) <= now) ?? due[0])?.id ?? null;
      session.token = uuid();
    }

    let item: any = null;
    if (session.current) {
      const c = getCard(session.current)!;
      const sched = await schedulerFor(c.deckId || null);
      const plan = gradePlan(db, c, sched, now);
      const previews: Record<number, string> = {};
      for (const r of [1, 2, 3, 4] as const) {
        const member = session.cycle?.members.get(c.id);
        const result = plan.grade(r, member?.returnState ?? (r === 1 ? member?.state : undefined));
        previews[r] = formatPreviewText(result.dueAtMs, result.finalIntervalDays, now);
      }
      item = {
        id: c.id,
        token: session.token,
        kind: 'fsrs',
        isTest: true,
        title: c.title,
        state: c.stage === 0 ? 'new' : c.stage === 2 ? 'review' : 'learning',
        revision: c.revision,
        previews,
        card: serializeCardDetail(c.id),
      };
    }

    return {
      sessionId: session.id,
      folderId: session.deckId,
      deckTitle,
      completed: session.completed,
      canUndo: undoStack.length > 0,
      counts: countsForScope(scope, now),
      item,
    };
  }

  function buildMemoryTree(cardId: string, branch: string) {
    const current = getCard(cardId);
    if (!current) return { rows: [] };
    const rows: any[] = [];
    if (branch === 'prerequisite') {
      const parents = db.prerequisites
        .filter((p) => p.prerequisiteId === cardId)
        .map((p) => getCard(p.dependentId))
        .filter((c): c is StoredCard => Boolean(c));
      const children = db.prerequisites
        .filter((p) => p.dependentId === cardId)
        .map((p) => getCard(p.prerequisiteId))
        .filter((c): c is StoredCard => Boolean(c));
      for (const p of parents) {
        rows.push({ id: p.id, title: p.title, kind: p.kind, role: 'parent', depth: 0, prerequisiteDirection: 'requiredBy' });
      }
      rows.push({ id: current.id, title: current.title, kind: current.kind, role: 'current', depth: 0 });
      for (const ch of children) {
        rows.push({ id: ch.id, title: ch.title, kind: ch.kind, role: 'child', depth: 1, prerequisiteDirection: 'requires' });
      }
      return { rows };
    }
    if (branch === 'related') {
      rows.push({ id: current.id, title: current.title, kind: current.kind, role: 'current', depth: 0 });
      for (const rel of db.relations) {
        if (rel.kind !== 'related') continue;
        const otherId = rel.parentId === cardId ? rel.childId : rel.childId === cardId ? rel.parentId : null;
        if (!otherId) continue;
        const other = getCard(otherId);
        if (!other || other.tags.includes('hold')) continue;
        const role = rel.relatedRole;
        const reverse = role === 'parent' ? 'child' : role === 'child' ? 'parent' : role;
        rows.push({ id: other.id, title: other.title, kind: other.kind,
          role: (rel.parentId === cardId ? role : reverse) || 'related', depth: 1, arrow: true });
      }
      return { rows };
    }
    // 关联树的显式边与待办、体系目录分开，不能把目录嵌套当作先修。
    const visible = db.cards.filter(c => !c.tags.includes('hold'));
    if (branch === 'system') visible.sort(systemOrder);
    const cards = new Map(visible.map(c => [c.id, c]));
    const parents = new Set<string>();
    const children = new Set<string>();
    const siblings = new Set<string>();
    if (branch === 'memory') {
      for (const link of db.relations) {
        if (link.kind === 'memory') {
          if (link.childId === cardId) parents.add(link.parentId);
          if (link.parentId === cardId) children.add(link.childId);
        } else if (link.kind === 'sibling') {
          if (link.parentId === cardId) siblings.add(link.childId);
          if (link.childId === cardId) siblings.add(link.parentId);
        }
      }
      for (const link of db.relations) {
        if (link.kind === 'memory' && parents.has(link.parentId)) siblings.add(link.childId);
      }
    } else {
      const key = branch === 'system' ? 'systemParentId' : 'parentId';
      const parent = current[key];
      if (parent && cards.has(parent)) parents.add(parent);
      for (const c of cards.values()) {
        if (c[key] === current.id) children.add(c.id);
        const folder = branch === 'system' ? 'systemFolderId' : 'folderId';
        if (parent ? c[key] === parent : !c[key] && current[folder] && c[folder] === current[folder]) siblings.add(c.id);
      }
    }
    const seen = new Set([current.id]);
    const add = (ids: Set<string>, role: string, depth: number) => {
      for (const id of ids) {
        const c = cards.get(id);
        if (!c || seen.has(id)) continue;
        seen.add(id);
        rows.push({ id, title: c.title, kind: c.kind, role, depth });
      }
    };
    if (branch !== 'memory') {
      const key = branch === 'system' ? 'systemParentId' : 'parentId';
      const chain: StoredCard[] = [];
      let cursor = current[key];
      while (cursor && !seen.has(cursor)) {
        const item = cards.get(cursor);
        if (!item) break;
        seen.add(cursor);
        chain.push(item);
        cursor = item[key];
      }
      for (const item of chain.reverse()) {
        rows.push({ id: item.id, title: item.title, kind: item.kind, role: 'parent', depth: rows.length });
      }
    } else add(parents, 'parent', 0);
    const depth = branch === 'memory' ? Math.min(rows.length, 1) : rows.length;
    rows.push({ id: current.id, title: current.title, kind: current.kind, role: 'current', depth });
    add(children, 'child', depth + 1);
    add(siblings, 'sibling', depth);
    return { rows };
  }

  // ===== 三区目录操作：长按菜单的重命名 / 新建子级 / 删除 + 撤销 / 移动 =====
  // 离线端没有回收站，删除的语义是「子树移除、卡片落回默认容器」，卡片本身不销毁，
  // 因此撤销只要把目录条目和卡片的归属写回去即可。
  type ZoneName = 'todo' | 'system' | 'review';
  const zoneUndo: Array<{ token: string; at: number; title: string; restore: () => void }> = [];
  const UNDO_TTL_MS = 5 * 60 * 1000;

  const zoneList = (zone: ZoneName): StoredFolder[] =>
    zone === 'todo' ? db.folders : zone === 'system' ? db.systemFolders : db.decks;

  const zoneDefaultId = (zone: ZoneName): string =>
    zone === 'todo' ? 'folder:unfiled' : zone === 'system' ? 'system-folder:default' : DEFAULT_REVIEW_DECK_ID;

  function zoneDescendants(zone: ZoneName, id: string): string[] {
    const list = zoneList(zone);
    const out: string[] = [];
    const stack = [id];
    while (stack.length) {
      const cur = stack.pop()!;
      for (const item of list) {
        if (item.parentId === cur && !out.includes(item.id)) {
          out.push(item.id);
          stack.push(item.id);
        }
      }
    }
    return out;
  }

  function zoneRename(input: { zone: ZoneName; id: string; title: string }) {
    const item = zoneList(input.zone).find((x) => x.id === input.id);
    if (!item) throw new Error('对象不存在。');
    const title = String(input.title || '').trim();
    if (!title) throw new Error('名称不能为空。');
    item.title = title;
    persistDb();
    return { ok: true };
  }

  function zoneCreate(input: { zone: ZoneName; parentId?: string | null; title: string }) {
    const title = String(input.title || '').trim();
    if (!title) throw new Error('名称不能为空。');
    const list = zoneList(input.zone);
    const parentId = input.parentId && list.some((x) => x.id === input.parentId) ? input.parentId : null;
    const prefix = input.zone === 'review' ? 'review-deck:' : input.zone === 'system' ? 'system-folder:' : 'folder:';
    const id = `${prefix}${uuid()}`;
    const position = list.reduce((max, x) => Math.max(max, Number(x.position) || 0), 0) + 1;
    list.push({ id, parentId, title, position });
    persistDb();
    return { ok: true, id, title };
  }

  function zoneRemove(input: { zone: ZoneName; id: string }) {
    const list = zoneList(input.zone);
    const item = list.find((x) => x.id === input.id);
    if (!item) throw new Error('对象不存在。');
    if (input.id === zoneDefaultId(input.zone))
      throw new Error(input.zone === 'review' ? '默认牌组不能删除。' : '默认文件夹不能删除。');
    const ids = [input.id, ...zoneDescendants(input.zone, input.id)];
    const removedFolders = list.filter((x) => ids.includes(x.id)).map((x) => ({ ...x }));
    const movedCards: Array<{ id: string; folderId?: string; systemFolderId?: string; deckId?: string }> = [];
    for (const card of db.cards) {
      if (input.zone === 'todo' && card.folderId && ids.includes(card.folderId)) {
        movedCards.push({ id: card.id, folderId: card.folderId });
        card.folderId = zoneDefaultId('todo');
        if (card.parentId && ids.includes(card.parentId)) card.parentId = null;
      } else if (input.zone === 'system' && card.systemFolderId && ids.includes(card.systemFolderId)) {
        movedCards.push({ id: card.id, systemFolderId: card.systemFolderId });
        card.systemFolderId = zoneDefaultId('system');
      } else if (input.zone === 'review' && ids.includes(card.deckId)) {
        movedCards.push({ id: card.id, deckId: card.deckId });
        card.deckId = zoneDefaultId('review');
      }
    }
    if (input.zone === 'todo') db.folders = db.folders.filter((x) => !ids.includes(x.id));
    else if (input.zone === 'system') db.systemFolders = db.systemFolders.filter((x) => !ids.includes(x.id));
    else db.decks = db.decks.filter((x) => !ids.includes(x.id));
    persistDb();

    const token = `undo-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 7)}`;
    zoneUndo.push({
      token,
      at: Date.now(),
      title: item.title,
      restore: () => {
        const target = zoneList(input.zone);
        for (const folder of removedFolders) if (!target.some((x) => x.id === folder.id)) target.push(folder);
        for (const patch of movedCards) {
          const card = getCard(patch.id);
          if (!card) continue;
          if (patch.folderId !== undefined) card.folderId = patch.folderId;
          if (patch.systemFolderId !== undefined) card.systemFolderId = patch.systemFolderId;
          if (patch.deckId !== undefined) card.deckId = patch.deckId;
        }
      },
    });
    while (zoneUndo.length > 8) zoneUndo.shift();
    return { ok: true, undoToken: token, title: item.title };
  }

  function zoneUndoRemove(input: { token: string }) {
    const index = zoneUndo.findIndex((entry) => entry.token === input.token);
    if (index < 0) throw new Error('这次删除已经无法撤销了。');
    const entry = zoneUndo[index];
    zoneUndo.splice(index, 1);
    if (Date.now() - entry.at > UNDO_TTL_MS) throw new Error('这次删除已经无法撤销了。');
    entry.restore();
    persistDb();
    return { ok: true, title: entry.title };
  }

  /** 删除单张卡片：离线端直接从快照里摘掉，撤销时放回原位。 */
  function removeCard(input: { id: string }) {
    const index = db.cards.findIndex((c) => c.id === input.id);
    if (index < 0) throw new Error('卡片不存在。');
    const [removed] = db.cards.splice(index, 1);
    persistDb();
    const token = `undo-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 7)}`;
    zoneUndo.push({
      token,
      at: Date.now(),
      title: removed.title,
      restore: () => {
        db.cards.splice(Math.min(index, db.cards.length), 0, removed);
      },
    });
    while (zoneUndo.length > 8) zoneUndo.shift();
    return { ok: true, undoToken: token, title: removed.title };
  }

  function moveCard(input: { cardId: string; folderId?: string; containerId?: string }) {
    const system = input.containerId !== undefined;
    return moveNode({ zone: system ? 'system' : 'todo', id: input.cardId, folder: false,
      target: (system ? input.containerId : input.folderId) || null });
  }

  function moveNode(input: { zone: ZoneName; id: string; folder: boolean; target: string | null }) {
    const { zone, id, target } = input;
    if (!['todo', 'system', 'review'].includes(zone)) throw Error('区域无效');
    const list = zoneList(zone);
    if (target !== null && !list.some(f => f.id === target)) throw Error('请选择有效的目标目录');
    if (input.folder) {
      const folder = list.find(f => f.id === id);
      if (!folder || id === zoneDefaultId(zone)) throw Error('该目录不能移动');
      if (target && (target === id || zoneDescendants(zone, id).includes(target))) throw Error('不能移到自身或下级');
      const parent = folder.parentId;
      folder.parentId = target;
      try { persistDb(); } catch (err) { folder.parentId = parent; throw err; }
    } else {
      const root = getCard(id);
      if (!root || !target || zone === 'review' || (zone === 'system' && !root.systemFolderId)) throw Error('请选择卡片和目标文件夹');
      const owner = zone === 'system' ? 'systemFolderId' : 'folderId';
      const parent = zone === 'system' ? 'systemParentId' : 'parentId';
      const children = new Map<string, StoredCard[]>();
      for (const c of db.cards) {
        const p = c[parent];
        if (!p || (zone === 'system' && !c.systemFolderId)) continue;
        if (!children.has(p)) children.set(p, []);
        children.get(p)!.push(c);
      }
      const previous = new Map<StoredCard, StoredCard>();
      const stack = [root];
      while (stack.length) {
        const c = stack.pop()!;
        if (previous.has(c)) continue;
        previous.set(c, { ...c });
        c[owner] = target;
        if (c === root) c[parent] = zone === 'system' ? null : target;
        c.revision++;
        for (const child of children.get(c.id) || []) stack.push(child);
      }
      try { persistDb(); } catch (err) {
        for (const [c, old] of previous) Object.assign(c, old);
        throw err;
      }
    }
    return { ok: true };
  }

  // ===== 统计与图谱（安卓端本地算，返回结构与预览服务对齐） =====
  const dayKey = (ms: number) => {
    const d = new Date(ms);
    return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
  };

  /** 按容器 / 牌组解析范围：返回标题、节点集合与判定函数。 */
  function resolveScope(folderId: string | null) {
    if (!folderId) return { title: '全部牌组', ids: null as Set<string> | null, kind: 'all' as const };
    if (folderId.startsWith('review-deck:')) {
      const ids = new Set([folderId, ...zoneDescendants('review', folderId)]);
      return { title: db.decks.find((d) => d.id === folderId)?.title || '牌组', ids, kind: 'review' as const };
    }
    if (folderId.startsWith('system-folder:')) {
      const ids = new Set([folderId, ...zoneDescendants('system', folderId)]);
      return { title: db.systemFolders.find((f) => f.id === folderId)?.title || '文件夹', ids, kind: 'system' as const };
    }
    const ids = new Set([folderId, ...zoneDescendants('todo', folderId)]);
    return { title: db.folders.find((f) => f.id === folderId)?.title || '文件夹', ids, kind: 'todo' as const };
  }

  function cardInScope(card: StoredCard, scope: ReturnType<typeof resolveScope>): boolean {
    if (!scope.ids) return true;
    if (scope.kind === 'review') return scope.ids.has(card.deckId);
    if (scope.kind === 'system') return Boolean(card.systemFolderId && scope.ids.has(card.systemFolderId));
    return scope.ids.has(card.folderId || 'folder:unfiled');
  }

  function statsFor(input: { folderId?: string | null; days?: number }) {
    const days = Math.max(1, Math.min(365, Number(input.days) || 30));
    const now = Date.now();
    const scope = resolveScope(input.folderId || null);
    const cards = db.cards.filter((c) => cardInScope(c, scope));
    const isCloze = (c: StoredCard) => c.kind === 'cloze';
    const summary = {
      total: cards.length,
      tests: cards.filter(isCloze).length,
      newCards: cards.filter((c) => isCloze(c) && c.enabled && Number(c.stage) === 0).length,
      learned: cards.filter((c) => isCloze(c) && c.enabled && Number(c.stage) > 0).length,
      pushing: cards.filter((c) => !isCloze(c) && (c.readingEnabled === undefined ? true : Boolean(c.readingEnabled))).length,
      suspended: cards.filter((c) => isCloze(c) && !c.enabled).length,
    };
    const ids = new Set(cards.map((c) => c.id));
    const from = now - days * DAY_MS;
    const dailyMap = new Map<string, number>();
    const ratings = [0, 0, 0, 0];
    for (const log of db.logs) {
      if (!log || log.undoneAt != null || log.reviewedAt < from || !ids.has(log.nodeId)) continue;
      const key = dayKey(log.reviewedAt);
      dailyMap.set(key, (dailyMap.get(key) || 0) + 1);
      const rating = Number(log.rating);
      if (rating >= 1 && rating <= 4) ratings[rating - 1] += 1;
    }
    const daily: Array<{ day: string; answers: number }> = [];
    for (let i = days - 1; i >= 0; i -= 1) {
      const key = dayKey(now - i * DAY_MS);
      daily.push({ day: key, answers: dailyMap.get(key) || 0 });
    }
    const forecast: Array<{ day: string; count: number }> = [];
    for (let i = 0; i < 7; i += 1) {
      const start = now + i * DAY_MS;
      const end = start + DAY_MS;
      const count = cards.filter((c) => isCloze(c) && c.enabled && Number(c.dueAt) >= start && Number(c.dueAt) < end).length;
      forecast.push({ day: dayKey(start), count });
    }
    return { title: scope.title, folderId: input.folderId || null, days, summary, daily, ratings, forecast };
  }

  function graphFor(input: { scope?: string; centerId?: string | null; depth?: number; folderId?: string | null; limit?: number }) {
    const scope = input.scope === 'local' ? 'local' : 'global';
    const centerId = input.centerId || null;
    const depth = Math.max(1, Math.min(4, Number(input.depth) || 2));
    const limit = Math.max(50, Math.min(600, Number(input.limit) || 300));
    const folderScope = input.folderId ? resolveScope(String(input.folderId)) : null;
    const visible = db.cards.filter((c) => !folderScope || cardInScope(c, folderScope));
    const index = new Map(visible.map((c) => [c.id, c]));
    let edges = db.relations
      .filter((r) => index.has(r.parentId) && index.has(r.childId))
      .map((r) => ({ source: r.parentId, target: r.childId, kind: r.kind }));

    let keepIds: Set<string> | null = null;
    if (scope === 'local') {
      if (!centerId || !index.has(centerId)) return { nodes: [], edges: [], folders: [], centerId, truncated: 0 };
      const adjacency = new Map<string, string[]>();
      for (const edge of edges) {
        adjacency.set(edge.source, [...(adjacency.get(edge.source) || []), edge.target]);
        adjacency.set(edge.target, [...(adjacency.get(edge.target) || []), edge.source]);
      }
      keepIds = new Set([centerId]);
      let frontier = [centerId];
      for (let step = 0; step < depth; step += 1) {
        const next: string[] = [];
        for (const id of frontier) {
          for (const peer of adjacency.get(id) || []) {
            if (keepIds.has(peer)) continue;
            keepIds.add(peer);
            next.push(peer);
          }
        }
        frontier = next;
        if (!frontier.length) break;
      }
      edges = edges.filter((edge) => keepIds!.has(edge.source) && keepIds!.has(edge.target));
    }

    const degree = new Map<string, number>();
    for (const edge of edges) {
      degree.set(edge.source, (degree.get(edge.source) || 0) + 1);
      degree.set(edge.target, (degree.get(edge.target) || 0) + 1);
    }
    let nodes = visible
      .filter((c) => !keepIds || keepIds.has(c.id))
      .map((c) => ({ id: c.id, title: c.title, folderId: c.folderId || null, degree: degree.get(c.id) || 0 }));

    let truncated = 0;
    if (nodes.length > limit) {
      truncated = nodes.length - limit;
      nodes = [...nodes].sort((a, b) => b.degree - a.degree).slice(0, limit);
      const ids = new Set(nodes.map((n) => n.id));
      edges = edges.filter((edge) => ids.has(edge.source) && ids.has(edge.target));
    }
    return { nodes, edges, folders: [], centerId, truncated };
  }

  function ownerId(zone: ZoneName, requested?: string) {
    const list = zoneList(zone);
    if (!requested || requested === '__all__') return list.find(f => f.id === zoneDefaultId(zone))?.id || list[0]?.id || zoneDefaultId(zone);
    if (!list.some(f => f.id === requested)) throw Error('所选归属已不存在，请重新选择');
    return requested;
  }

  /** 新建卡片的公共字段，三种建卡方式共用。 */
  function baseCard(input: { kind: 'topic' | 'material' | 'cloze'; title?: string; content?: string; answer?: string }): StoredCard {
    const now = Date.now();
    return {
      id: uuid(),
      kind: input.kind,
      parentId: null,
      folderId: 'folder:unfiled',
      systemFolderId: null,
      title: String(input.title || '').trim() || '新建卡片',
      content: String(input.content || ''),
      answer: String(input.answer || ''),
      revision: 1,
      deckId: DEFAULT_REVIEW_DECK_ID,
      enabled: input.kind === 'cloze',
      stage: 0,
      dueAt: now,
      buriedUntil: 0,
      readingEnabled: input.kind !== 'cloze',
      readingIntervalMs: DAY_MS,
      readingReps: 0,
      ...readingDefaults(db.settings, now),
      state: {},
      tags: [],
      lapses: 0,
    };
  }
  /** 关联卡与参照卡同级；体系里的嵌套不能改动待办父级。 */
  function createReferencedCard(input: ReferenceInput, related: boolean) {
    const ref = getCard(input.cardId);
    if (!ref) throw new Error('参照卡片不存在。');
    const system = input.zone === 'system';
    if (system && !ref.systemFolderId) throw new Error('参照卡片不在体系区。');
    const mode = related ? 'sibling' : input.mode ?? 'child';
    if (mode !== 'child' && mode !== 'parent' && mode !== 'sibling') throw new Error('新建位置无效。');
    const card = baseCard({
      kind: system ? 'material' : input.kind === 'cloze' || input.kind === 'material' ? input.kind : 'topic',
      title: input.title,
      content: input.content,
      answer: input.answer,
    });
    if (card.kind === 'cloze') card.deckId = ownerId('review', input.deckId);
    if (!related) card.sourceId = ref.id;
    const owner = system ? ref.systemFolderId : ref.folderId;
    if (input.containerId && owner && input.containerId !== owner) throw Error('参照卡片已移动，请重新选择');
    const parentKey = system ? 'systemParentId' : 'parentId';
    const oldParent = ref[parentKey];
    if (system) {
      card.systemFolderId = ref.systemFolderId;
      card.parentId = card.folderId ?? null;
    } else {
      card.folderId = ref.folderId || db.folders.find((f) => f.id === ref.parentId)?.id || zoneDefaultId('todo');
    }
    card[parentKey] = mode === 'child' ? ref.id : oldParent ?? null;
    const detail = serializeCardDetail(card);
    const oldRevision = ref.revision;
    if (mode === 'parent') {
      ref[parentKey] = card.id;
      ref.revision += 1;
    }
    db.cards.push(card);
    if (related) db.relations.push({ parentId: ref.id, childId: card.id, kind: 'related' });
    try {
      persistDb();
    } catch (error) {
      // 原生写入是同步的：失败时撤销本次追加与改挂，允许原表单安全重试。
      if (related) db.relations.pop();
      db.cards.pop();
      if (mode === 'parent') {
        if (system) ref.systemParentId = oldParent;
        else ref.parentId = oldParent ?? null;
        ref.revision = oldRevision;
      }
      throw error;
    }
    return { card: detail };
  }

  // ===== 牌组复习参数（安卓端）：读写 deckSettings，读的时候按牌组继承链解析 =====

  function deckConfigFor(input: { id: string }) {
    return reviewProfiles(db).config(input.id);
  }

  function saveDeckConfigFor(input: { id: string; overrides: Partial<DeckSettings> | null }) {
    const deckSettings = { ...db.deckSettings };
    const override = normalizeReviewOverrides(input.overrides);
    if (override && Object.keys(override).length) deckSettings[input.id] = override;
    else delete deckSettings[input.id];
    const deckEdited = { ...db.deckEdited };
    const prior = db.deckVersions?.[input.id];
    if (prior && native.deckSettingsHash?.(JSON.stringify(deckSettings[input.id] ?? null)) === prior.valueHash)
      delete deckEdited[input.id];
    else deckEdited[input.id] = true;
    const next = { ...db, deckSettings, deckEdited };
    const config = reviewProfiles(next).config(input.id);
    checkDeckWeights(db, config);
    native.saveSnapshot(JSON.stringify(next));
    db = next;
    return config;
  }

  // 待办和复习分别管理撤销栈。仅在原生桥保存成功后推进当前项。
  type TodoSession = {
    id: string;
    scope: string | null;
    token: string;
    current: string | null;
    history: Array<{ before: StoredCard; after: string; eventId?: string; queued: boolean }>;
  };
  let todoSession: TodoSession | null = null;

  function showTodo(active: TodoSession) {
    const todo = offlineTodo(db, Date.now());
    const scope = active.scope ? new Set([active.scope, ...zoneDescendants('todo', active.scope)]) : null;
    const queue = todo.queue(scope);
    const current = queue.length ? getCard(queue[0]) : undefined;
    active.current = current?.id ?? null;
    active.token = uuid();
    return { snapshot: {
      sessionId: active.id, mode: 'push', remaining: queue.length,
      completed: active.history.length, canUndo: active.history.length > 0,
      item: current ? {
        id: current.id, kind: current.kind, title: current.title,
        content: current.content, contentHtml: renderMd(current.content),
        answer: current.answer, answerHtml: renderMd(current.answer),
        revision: current.revision, token: active.token, priority: todoPriority(current),
        tags: current.tags.map((raw) => ({ raw, label: tagLabel(raw) })),
        pushPreview: todo.preview(current),
      } : null,
    } };
  }

  function changeReviewState(card: StoredCard, enabled: boolean) {
    if (card.tags.includes('hold')) throw Error('请先取消留存判断。');
    if (card.kind !== 'cloze') throw Error('只有检测卡可以切换复习状态。');
    if (card.enabled === enabled) return;
    const updated = { ...card, enabled, revision: card.revision + 1, readingEnabled: !enabled };
    if (!enabled) {
      const settings = normalizeSettings(db.settings);
      updated.readingOrigin = todoOrigin(settings, true);
      updated.readingDueAt = offsetStudyDayStart(Date.now(), settings.dayStartHour, settings.newCardWaitDays);
      updated.readingReps = 0;
      updated.readingIntervalMs = DAY_MS;
      updated.readingBuriedUntil = 0;
      updated.readingPendingGrade = false;
      delete updated.readingLastAt;
    }
    const next = { ...db, cards: db.cards.map(c => c === card ? updated : c) };
    native.saveSnapshot(JSON.stringify(next));
    db = next;
    if (session?.current === card.id && !enabled) session.current = null;
  }

  const api = {
    async decks() {
      const now = Date.now();
      const indexes = reviewIndexes(now);
      const totals = countsForScope(null, now, indexes);
      const decks = db.decks.map((d) => ({
        id: d.id,
        title: d.title,
        parentId: d.parentId,
        counts: countsForScope(deckSubtree(d.id), now, indexes),
      }));
      return { totals, decks };
    },
    async deckCards(deckId: string) {
      const now = Date.now();
      const scope = deckSubtree(deckId);
      const graph = dependencies(db, now);
      const deckTitleMap = new Map(db.decks.map((d) => [d.id, d.title]));
      const clean = (s: string) => String(s || '').replace(/!?\[\[asset:[^\r\n]*?\]\]|\uFFFC/gi, '[附件]')
        .replace(/\s+/g, ' ').trim().slice(0, 80);
      const cards = db.cards
        .filter((c) => c.kind === 'cloze' && (!scope || scope.has(c.deckId)))
        .map((c) => {
          const prereq = graph.details(c.id);
          const isHold = c.tags.includes('hold');
          const isBuried = c.buriedUntil > now;
          const isPaused = !c.enabled && !isHold;
          let status = 'new';
          let statusLabel = '新卡';
          if (isHold) { status = 'hold'; statusLabel = '留存判断'; }
          else if (isPaused) { status = 'paused'; statusLabel = '待办暂停'; }
          else if (isBuried) { status = 'buried'; statusLabel = '已搁置'; }
          else if (prereq.blocked) { status = 'blocked'; statusLabel = '先修父卡锁定'; }
          else if (c.stage === 1 || c.stage === 3) { status = 'learning'; statusLabel = '学习中'; }
          else if (c.stage === 2) { status = 'review'; statusLabel = '复习'; }

          let dueText = statusLabel;
          if (status === 'review' || status === 'learning') {
            const d = new Date(c.dueAt || now);
            dueText = `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
          }
          const tags = formatTags(c);
          return {
            id: c.id,
            title: c.title,
            kind: c.kind,
            deckId: c.deckId,
            deckTitle: deckTitleMap.get(c.deckId) || '默认牌组',
            status,
            statusLabel,
            dueAt: c.dueAt,
            dueText,
            questionSnippet: clean(c.content),
            answerSnippet: clean(c.answer),
            tagsText: tags.map((t) => t.label).join(' '),
            blocked: prereq.blocked,
            tags,
          };
        });
      return { cards };
    },
    async startStudy(deckId: string | null) {
      todoSession = null;
      undoStack.length = 0;
      session = {
        id: uuid(),
        deckId: deckId && deckId !== '__all__' ? deckId : null,
        queue: [],
        current: null,
        token: uuid(),
        completed: 0,
      };
      return { snapshot: await buildSnapshot() };
    },
    async againDependents(payload: { sessionId: string }) {
      if (!session || session.id !== payload.sessionId || !session.current) return { choices: [] };
      const prereq = dependencies(db, Date.now()).details(session.current);
      return { choices: prereq.cards.map(({ id, title, revision }) => ({ id, title, revision })) };
    },
    async grade(payload: { sessionId: string; token?: string; revision?: number; rating: 1 | 2 | 3 | 4; againChildren?: Array<{ id: string; revision: number }> }) {
      if (!session || session.id !== payload.sessionId || !session.current) throw new Error('复习会话已改变。');
      const card = getCard(session.current);
      if (!card || (payload.token !== undefined && payload.token !== session.token) ||
          (payload.revision !== undefined && payload.revision !== card.revision)) throw Error('复习状态已改变。');
      const now = Date.now();
      const graph = dependencies(db, now);
      const cycle = session.cycle;
      if (cycle ? graph.target(cycle)?.id !== card.id : !isCardDue(card, now)) throw Error('请刷新复习队列。');
      if (![1, 2, 3, 4].includes(payload.rating) || (payload.againChildren !== undefined &&
          (payload.rating !== 1 || !Array.isArray(payload.againChildren)))) throw Error('评价无效。');
      const choices = new Set(graph.details(card.id).cards.map(c => c.id));
      const children = (payload.againChildren ?? []).map(entry => {
        const c = entry && getCard(entry.id);
        if (!c || !choices.delete(c.id) || !c.enabled || c.revision !== entry.revision || !c.state?.lastReviewAt)
          throw Error('所选子卡的关系或复习状态已变化，请重新选择。');
        return c;
      });
      const snapshot = JSON.stringify(db);
      const member = cycle?.members.get(card.id);
      const ops: Awaited<ReturnType<typeof applyFsrsToCard>>[] = [];
      try {
        ops.push(await applyFsrsToCard(card, payload.rating, now, uuid(),
          member?.returnState ?? (payload.rating === 1 ? member?.state : undefined)));
        for (const child of children) {
          ops.push(await applyFsrsToCard(child, 1, now, uuid(), cycle?.members.get(child.id)?.state));
        }
        dependencies(db, now).buryParents(card, cycle?.parent);
        if (native.commitReview(JSON.stringify(db), JSON.stringify(ops)) !== true)
          throw Error('评价保存失败，请重试。');
      } catch (error) {
        db = JSON.parse(snapshot);
        throw error;
      }
      undoStack.push({ snapshot, sessionId: session.id, cardId: card.id, cycle, eventIds: ops.map(op => op.id) });
      session.cycle = afterShortGrade(cycle, card, children);
      session.completed += 1;
      session.current = null;
      return { snapshot: await buildSnapshot() };
    },
    async pauseActive(payload: { sessionId: string }) {
      if (!session || session.id !== payload.sessionId || !session.current) throw new Error('复习会话已改变。');
      const card = getCard(session.current)!;
      const history = { snapshot: JSON.stringify(db), sessionId: session.id, cardId: card.id, cycle: session.cycle };
      changeReviewState(card, false);
      undoStack.push(history);
      return { snapshot: await buildSnapshot() };
    },
    async buryActive(payload: { sessionId: string }) {
      if (!session || session.id !== payload.sessionId || !session.current) throw new Error('复习会话已改变。');
      const card = getCard(session.current)!;
      const updated = {
        ...card, revision: card.revision + 1,
        buriedUntil: nextDayStartMs(Date.now(), normalizeSettings(db.settings).dayStartHour),
        tags: card.tags.includes('buried') ? card.tags : [...card.tags, 'buried'],
      };
      const next = { ...db, cards: db.cards.map(c => c === card ? updated : c) };
      native.saveSnapshot(JSON.stringify(next));
      undoStack.push({ snapshot: JSON.stringify(db), sessionId: session.id, cardId: card.id, cycle: session.cycle });
      db = next;
      session.current = null;
      return { snapshot: await buildSnapshot() };
    },
    async setHold(payload: { id: string; hold: boolean; sessionId?: string }) {
      const card = getCard(payload.id);
      if (!card) throw new Error('卡片不存在。');
      const active = payload.sessionId && session?.id === payload.sessionId ? session : null;
      if (payload.sessionId && !active) throw Error('复习会话已改变。');

      const updated = withRetention(card, payload.hold);
      if (updated !== card) {
        if (!payload.hold && card.retentionSource === 'convertedReview') {
          // 留存期间从复习改为普通卡，按退出当天的设置进入新待办。
          const settings = normalizeSettings(db.settings);
          updated.readingOrigin = todoOrigin(settings);
          updated.readingDueAt = offsetStudyDayStart(Date.now(), settings.dayStartHour, settings.newCardWaitDays);
          updated.readingReps = 0;
          updated.readingIntervalMs = 0;
          delete updated.readingLastAt;
        }
        const next = { ...db, cards: db.cards.map(c => c === card ? updated : c) };
        const history = active && { snapshot: JSON.stringify(db), sessionId: active.id, cardId: card.id, cycle: active.cycle };
        native.saveSnapshot(JSON.stringify(next));
        db = next;
        if (history) undoStack.push(history);
        if (session?.current === card.id && payload.hold) session.current = null;
      }
      return { card: serializeCardDetail(updated), snapshot: active ? await buildSnapshot() : null };
    },
    async undo(sessionId: string) {
      const entry = undoStack[undoStack.length - 1];
      if (!entry || entry.sessionId !== sessionId || session?.id !== sessionId) throw new Error('没有可撤销的操作。');
      const restored: OfflineDbState = JSON.parse(entry.snapshot);
      // 复习撤销不能回退评价之后的牌组修改或清空凭据。
      restored.deckSettings = db.deckSettings;
      restored.deckVersions = db.deckVersions;
      restored.deckEdited = db.deckEdited;
      restored.deckPending = db.deckPending;
      const serialized = JSON.stringify(restored);
      if (entry.eventIds) {
        if (native.undoReview(serialized, JSON.stringify(entry.eventIds)) !== true)
          throw Error('撤销失败，请确认评价仍待发送后重试。');
      } else native.saveSnapshot(serialized);
      db = restored;
      undoStack.pop();
      if (session && session.id === sessionId) {
        session.cycle = entry.cycle;
        session.current = entry.cardId;
        session.token = uuid();
        session.completed = Math.max(0, session.completed - 1);
      }
      return { snapshot: await buildSnapshot() };
    },
    async cardDetail(id: string) {
      const card = serializeCardDetail(id);
      if (!card) throw new Error('卡片不存在。');
      return { card };
    },
    async saveCard(id: string, payload: { title?: string; content?: string; answer?: string; tagsText?: string; sessionId?: string }) {
      if (payload.sessionId && session?.id !== payload.sessionId) throw new Error('复习会话已改变。');
      const card = getCard(id);
      if (!card) throw new Error('卡片不存在。');
      if ((card.readingPointsProtected || card.readingPoints?.length) &&
        ((typeof payload.content === 'string' && payload.content !== card.content) ||
         (typeof payload.answer === 'string' && payload.answer !== card.answer)))
        throw Error('卡片有阅读点或待核对记录，请在桌面端编辑正文。');
      if (card.tags?.includes('hold')) throw Error('请先取消留存判断。');
      const tags = typeof payload.tagsText === 'string' ? [...new Set(splitTags(payload.tagsText).map(tagFromLabel))] : null;
      if (tags && tags.includes('hold') !== card.tags.includes('hold')) throw Error('请使用留存判断操作切换状态。');
      const updated = { ...card, revision: card.revision + 1 };
      if (typeof payload.title === 'string' && payload.title.trim()) updated.title = payload.title.trim();
      if (typeof payload.content === 'string') updated.content = payload.content;
      if (typeof payload.answer === 'string') updated.answer = payload.answer;
      if (tags) updated.tags = tags;
      const next = { ...db, cards: db.cards.map(c => c === card ? updated : c) };
      native.saveSnapshot(JSON.stringify(next));
      db = next;
      return {
        card: serializeCardDetail(id),
        snapshot: payload.sessionId && session ? await buildSnapshot() : null,
      };
    },
    async setCardPaused(id: string, payload: { enabled: boolean; sessionId?: string }) {
      if (payload.sessionId && session?.id !== payload.sessionId) throw new Error('复习会话已改变。');
      const card = getCard(id);
      if (!card) throw new Error('卡片不存在。');
      changeReviewState(card, Boolean(payload.enabled));
      return {
        card: serializeCardDetail(id),
        snapshot: payload.sessionId && session ? await buildSnapshot() : null,
      };
    },
    async memoryTree(id: string, branch: string) {
      return { tree: buildMemoryTree(id, branch) };
    },
    async renderMd(content: string, answer: string) {
      return { contentHtml: renderMd(content), answerHtml: renderMd(answer) };
    },
    async syncStatus() {
      return JSON.parse(native.syncStatus());
    },
    async syncConfig(payload: any) {
      return JSON.parse(native.syncSaveConfig(JSON.stringify(payload)));
    },
    async syncRun(full = false) {
      if (pendingOperations) throw new Error(grading ? '正在评分，请稍后再同步。' : '本机操作进行中，请稍后再同步。');
      todoSession = null;
      // 原生端可能先写入一部分数据再报错。所有返回路径都要丢弃旧整库快照。
      session = null;
      undoStack.length = 0;
      zoneUndo.length = 0;
      schedulerCache.clear();
      snapshotUnavailable = true;
      try {
        const res = JSON.parse(native.syncRun(Boolean(full)));
        if (res.error) throw new Error(res.error);
        return res;
      } finally {
        db = loadDb(true);
        snapshotUnavailable = false;
      }
    },
    async resetDemo() {
      return { ok: true };
    },
    async todoTree() {
      const now = Date.now();
      const dueByFolder = new Map<string, number>();
      const totalByFolder = new Map<string, number>();
      let totalDue = 0;
      const cards = db.cards.map((c) => {
        const fid = c.folderId || 'folder:unfiled';
        const enabled = !c.tags.includes('hold') && (c.readingEnabled ?? c.kind !== 'cloze');
        const due = dueForReading(c, now);
        totalByFolder.set(fid, (totalByFolder.get(fid) || 0) + 1);
        if (due) {
          totalDue += 1;
          dueByFolder.set(fid, (dueByFolder.get(fid) || 0) + 1);
        }
        return {
          id: c.id,
          parentId: c.parentId,
          folderId: fid,
          kind: c.kind,
          title: c.title,
          priority: todoPriority(c),
          readingEnabled: enabled,
          due,
          reps: Number(c.readingReps || 0),
          intervalDays: Math.max(0, Math.round(Number(c.readingIntervalMs || DAY_MS) / DAY_MS)),
        };
      });
      const folders = db.folders.map((f) => ({
        id: f.id,
        parentId: f.parentId,
        title: f.title,
        due: dueByFolder.get(f.id) || 0,
        total: totalByFolder.get(f.id) || 0,
      }));
      return { totals: { due: totalDue, total: cards.length, folders: folders.length }, folders, cards };
    },
    async startTodo(folderId: string | null) {
      session = null;
      undoStack.length = 0;
      todoSession = { id: uuid(), scope: folderId && folderId !== '__all__' ? folderId : null,
        token: '', current: null, history: [] };
      return showTodo(todoSession);
    },
    async todoAction(payload: { sessionId: string; token: string; revision: number; action: string }) {
      const active = todoSession;
      const card = active?.current ? getCard(active.current) : undefined;
      const now = Date.now();
      if (!active || !card || payload.sessionId !== active.id || active.token !== payload.token ||
        card.revision !== payload.revision || !dueForReading(card, now)) throw Error('待办会话已改变。');
      const updated = { ...card, revision: card.revision + 1 };
      const event = offlineTodo(db, now).apply(updated, payload.action, uuid());
      const next = { ...db, cards: db.cards.map(c => c === card ? updated : c),
        readingLogs: event ? [...db.readingLogs, event] : db.readingLogs };
      const queued = event?.action === 'read' || event?.action === 'later';
      if (queued) {
        if (native.commitReading(JSON.stringify(next), JSON.stringify(readingOp(card, updated, event))) !== true)
          throw Error('待办评价写入失败，请重试。');
      } else native.saveSnapshot(JSON.stringify(next));
      db = next;
      active.history.push({ before: card, after: JSON.stringify(updated), eventId: event?.eventId, queued });
      return showTodo(active);
    },
    async todoUndo(sessionId: string) {
      const active = todoSession;
      const entry = active?.history[active.history.length - 1];
      if (!active || sessionId !== active.id || !entry) throw Error('没有可撤销的操作。');
      const card = getCard(entry.before.id);
      if (!card || JSON.stringify(card) !== entry.after) throw Error('待办卡片已改变。');
      const next = { ...db, cards: db.cards.map(c => c === card ? entry.before : c),
        readingLogs: entry.eventId ? db.readingLogs.filter(log => log.eventId !== entry.eventId) : db.readingLogs };
      if (entry.queued) {
        if (!entry.eventId || native.undoReading(JSON.stringify(next), entry.eventId) !== true)
          throw Error('待办撤销写入失败，请确认评价仍待发送后重试。');
      } else native.saveSnapshot(JSON.stringify(next));
      db = next;
      active.history.pop();
      return showTodo(active);
    },
    async systemTree() {
      const countByContainer = new Map<string, number>();
      const cards = db.cards
        .filter((c) => Boolean(c.systemFolderId))
        .sort(systemOrder)
        .map((c) => {
          const cid = c.systemParentId || String(c.systemFolderId);
          countByContainer.set(cid, (countByContainer.get(cid) || 0) + 1);
          return { id: c.id, containerId: cid, kind: c.kind, title: c.title };
        });
      const containers = db.systemFolders.map((f) => ({
        id: f.id,
        parentId: f.parentId,
        title: f.title,
        count: countByContainer.get(f.id) || 0,
      }));
      return { totals: { folders: containers.length, cards: cards.length }, containers, cards };
    },
    // 三区目录操作（供 fetch 拦截层调用）
    async zoneRename(input: { zone: ZoneName; id: string; title: string }) {
      return zoneRename(input);
    },
    async zoneCreate(input: { zone: ZoneName; parentId?: string | null; title: string }) {
      return zoneCreate(input);
    },
    async zoneRemove(input: { zone: ZoneName; id: string }) {
      return zoneRemove(input);
    },
    async zoneUndo(input: { token: string }) {
      return zoneUndoRemove(input);
    },
    async moveNode(input: Parameters<typeof moveNode>[0]) { return moveNode(input); },
    async moveCard(input: { cardId: string; folderId?: string; containerId?: string }) {
      return moveCard(input);
    },
    async removeCard(input: { id: string }) {
      return removeCard(input);
    },
    async stats(input: { folderId?: string | null; days?: number }) {
      return statsFor(input || {});
    },
    async graph(input: { scope?: string; centerId?: string | null; depth?: number; folderId?: string | null; limit?: number }) {
      return graphFor(input || {});
    },
    async deckConfig(input: { id: string }) {
      return deckConfigFor(input);
    },
    async saveDeckConfig(input: { id: string; overrides: Partial<DeckSettings> | null }) {
      return saveDeckConfigFor(input);
    },
    async createRelative(input: ReferenceInput) {
      return createReferencedCard(input, false);
    },
    async createRelated(input: ReferenceInput) {
      return createReferencedCard(input, true);
    },
    async createCard(payload: Omit<ReferenceInput, 'cardId'>) {
      const kind = payload.zone === 'review' ? 'cloze' : payload.zone === 'system' ? 'material'
        : payload.kind === 'cloze' || payload.kind === 'material' ? payload.kind : 'topic';
      const card = baseCard({ ...payload, kind });
      const id = card.id;
      card.parentId = card.folderId = ownerId('todo', payload.zone === 'todo' ? payload.containerId : undefined);
      if (payload.zone === 'system') card.systemFolderId = ownerId('system', payload.containerId);
      if (kind === 'cloze') card.deckId = ownerId('review', payload.deckId || (payload.zone === 'review' ? payload.containerId : undefined));
      db.cards.push(card);
      try { persistDb(); } catch (err) { db.cards.pop(); throw err; }
      return { card: serializeCardDetail(id) };
    },
  };
  // 桥接同步调用为同步执行，入口统一跟踪跨 await 的本地操作，避免评价中途替换数据库。
  return new Proxy(api, {
    get(target, key) {
      const action = Reflect.get(target, key);
      if (typeof action !== 'function' || key === 'syncRun' || key === 'syncStatus' || key === 'syncConfig') return action;
      return async (...args: unknown[]) => {
        if (snapshotUnavailable) throw Error('本机快照无法读取，请重新同步。');
        // 评价计算跨越多个 await，期间不可让第二次提交或撤销读取半成品。
        if (grading || (key === 'grade' && pendingOperations)) throw Error('本机操作进行中，请稍后重试。');
        if (key === 'grade') grading = true;
        pendingOperations++;
        try { return await Reflect.apply(action, target, args); }
        finally {
          pendingOperations--;
          if (key === 'grade') grading = false;
        }
      };
    },
  });
}
const g = window as any;
if (g.KasaneriNative) {
  const offlineApi = createOfflineEngine(g.KasaneriNative as NativeBridge);
  g.KasaneriOfflineApi = offlineApi;
  document.body.dataset.env = 'android';
  installFetchShim(offlineApi);
}

/**
 * 安卓端没有 HTTP 后端，但前端有一批地方直接 `fetch('/api/...')`。
 * 这里在 window.fetch 上做一层同源拦截，把能离线实现的接口接到离线引擎上，
 * 其余接口明确报错（而不是让 fetch 直接失败在 file:// 上）。
 */
function installFetchShim(offlineApi: any): void {
  const nativeFetch = window.fetch.bind(window);
  const reply = (status: number, body: unknown) =>
    new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
  window.fetch = async (input: any, init?: any): Promise<Response> => {
    const url = typeof input === 'string' ? input : String(input?.url || input);
    if (!url.startsWith('/api/')) return nativeFetch(input, init);
    const [path, query] = url.split('?');
    const params = new URLSearchParams(query || '');
    let body: any = {};
    if (init?.body) {
      try {
        body = JSON.parse(String(init.body));
      } catch {
        body = {};
      }
    }
    try {
      switch (path) {
        case '/api/zone/rename':
          return reply(200, await offlineApi.zoneRename(body));
        case '/api/zone/create':
          return reply(200, await offlineApi.zoneCreate(body));
        case '/api/zone/remove':
          return reply(200, await offlineApi.zoneRemove(body));
        case '/api/zone/undo':
          return reply(200, await offlineApi.zoneUndo(body));
        case '/api/cards/create':
          return reply(200, await offlineApi.createCard(body));
        case '/api/cards/create-relative':
          return reply(200, await offlineApi.createRelative(body));
        case '/api/cards/create-related':
          return reply(200, await offlineApi.createRelated(body));
        case '/api/cards/remove':
          return reply(200, await offlineApi.removeCard(body));
        case '/api/todo/move':
          return reply(200, await offlineApi.moveCard(body));
        case '/api/system/move':
          return reply(200, await offlineApi.moveCard(body));
        case '/api/libraries':
          return reply(200, {
            activeId: 'offline',
            libraries: [{ id: 'offline', name: '本机离线库', active: true }],
          });
        case '/api/libraries/switch':
          throw new Error('安卓端只有本机离线库，不能切换资料库。');
        case '/api/zone/config':
          if (init?.method === 'POST') return reply(200, await offlineApi.saveDeckConfig({ id: body.id, overrides: body.overrides ?? null }));
          return reply(200, await offlineApi.deckConfig({ id: params.get('id') || '' }));
        case '/api/zone/optimize':
          throw new Error('安卓端没有 FSRS 训练组件，无法优化参数。');
        case '/api/stats':
          return reply(200, await offlineApi.stats({
            folderId: params.get('folderId'),
            days: Number(params.get('days') || 30),
          }));
        case '/api/graph':
          return reply(200, await offlineApi.graph({
            scope: params.get('scope') || 'global',
            centerId: params.get('centerId'),
            depth: Number(params.get('depth') || 2),
            folderId: params.get('folderId'),
            limit: Number(params.get('limit') || 300),
          }));
        default:
          throw new Error(`安卓端没有这个接口：${path}`);
      }
    } catch (err: any) {
      return reply(400, { error: err?.message || String(err) });
    }
  };
}

