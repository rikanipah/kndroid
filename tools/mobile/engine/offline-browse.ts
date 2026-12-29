import { callRustDomain } from '../src/core/rust-core';
import { normalizeSettings } from '../src/core/settings';
import { offsetStudyDayStart, studyDayInterval } from '../src/core/study-day';
import { parseCardSearch } from '../src/core/search-filter';
/** 跨三区卡片浏览与 Anki/PC 风格搜索语法求值（语法解析统一走共享 Rust kn-domain，不触碰 FSRS-7）。 */
import { DEFAULT_REVIEW_DECK_ID } from '../src/core/models';
import { tagLabel } from '../src/core/tags';
import type { OfflineDbState, StoredCard } from './offline-engine-entry';
import { dueForReading, todoPriority } from './offline-todo';

export type SearchComparison = '=' | '!=' | '<' | '<=' | '>' | '>=';

export interface SearchTerm {
  field: '' | 'deck' | 'folder' | 'system' | 'tag' | 'is' | 'prop' | 'review' | 'rated' | 'added' | 'edited';
  key?: string;
  value: string;
  op?: SearchComparison;
  negated: boolean;
}

export type SearchAstNode =
  | { type: 'and'; items: SearchAstNode[] }
  | { type: 'or'; items: SearchAstNode[] }
  | { type: 'not'; inner: SearchAstNode }
  | { type: 'term'; term: SearchTerm };

export interface ParsedSearch {
  terms: SearchTerm[];
  ast?: SearchAstNode | null;
  error?: string;
}

export function parseSearch(query: string): ParsedSearch {
  return callRustDomain<ParsedSearch>('parseSearchAst', { query: query || '' });
}

function compare(lhs: number, op: SearchComparison, rhs: number): boolean {
  switch (op) {
    case '=': return lhs === rhs;
    case '!=': return lhs !== rhs;
    case '<': return lhs < rhs;
    case '<=': return lhs <= rhs;
    case '>': return lhs > rhs;
    case '>=': return lhs >= rhs;
  }
}

export function displaySystemFolder<T extends { id: string; title: string }>(folder: T): T {
  return folder.id === 'system-folder:default' ? { ...folder, title: '默认' } : folder;
}

function buildPathMap(list: Array<{ id: string; parentId: string | null; title: string }>) {
  const byId = new Map(list.map((x) => [x.id, x]));
  const paths = new Map<string, string>();
  for (const item of list) {
    const parts: string[] = [];
    const seen = new Set<string>();
    let cur: { id: string; parentId: string | null; title: string } | undefined = item;
    while (cur && !seen.has(cur.id)) {
      seen.add(cur.id);
      parts.unshift(cur.title);
      cur = cur.parentId ? byId.get(cur.parentId) : undefined;
    }
    paths.set(item.id, parts.join('/'));
  }
  return { byId, paths };
}

function subtreeIds(list: Array<{ id: string; parentId: string | null }>, rootId: string): Set<string> {
  const children = new Map<string | null, string[]>();
  for (const item of list) {
    const arr = children.get(item.parentId) || [];
    arr.push(item.id);
    children.set(item.parentId, arr);
  }
  const out = new Set<string>();
  const stack = [rootId];
  while (stack.length) {
    const cur = stack.pop()!;
    if (out.has(cur)) continue;
    out.add(cur);
    for (const ch of children.get(cur) || []) stack.push(ch);
  }
  return out;
}

function toEpochMs(v: unknown): number {
  if (typeof v === 'number') return Number.isFinite(v) ? v : NaN;
  if (typeof v === 'string') return Date.parse(v);
  return NaN;
}

function normPath(s: string): string {
  return String(s || '').replace(/::/g, '/').toLowerCase();
}

export function cleanSnippet(s: string): string {
  return String(s || '')
    .replace(/!?\[\[asset:[^\r\n]*?\]\]|\uFFFC/gi, '[附件]')
    .replace(/\s+/g, ' ')
    .trim()
    .slice(0, 80);
}

export function queryBrowseCards(
  db: OfflineDbState,
  input: { scope?: 'all' | 'review' | 'todo' | 'system'; containerId?: string | null; query?: string },
  blocked: Set<string>,
  now: number,
) {
  const settings=normalizeSettings(db.settings);
  const cutoffs=new Map<string,number>();
  function since(days:string,hour:number){
    const key=days+':'+hour;
    if(!cutoffs.has(key))cutoffs.set(key,offsetStudyDayStart(now,hour,1-Math.max(1,Math.min(365000,Number(days)))));
    return cutoffs.get(key)!;
  }
  const scope = input?.scope || 'review';
  const containerId = input?.containerId && input.containerId !== '__all__' ? input.containerId : null;
  const prefix = parseCardSearch(input?.query || '');
  const tag = prefix.tag?.toLowerCase();
  const exact = tag && ['hold', 'leech', 'later', 'buried'].includes(tag);
  const parsed = parseSearch(prefix.text);
  if (parsed.error) return { cards: [], error: parsed.error };

  const rawDefaultFolderName =
    db.settings && typeof db.settings === 'object' && !Array.isArray(db.settings)
      ? (db.settings as Record<string, unknown>).defaultFolderName
      : undefined;
  const customDefaultFolderName =
    typeof rawDefaultFolderName === 'string' && rawDefaultFolderName.trim() ? rawDefaultFolderName.trim() : null;
  const foldersForPath = customDefaultFolderName
    ? db.folders.map((f) => (f.id === 'folder:unfiled' ? { ...f, title: customDefaultFolderName } : f))
    : db.folders;
  const defaultFolderTitle =
    customDefaultFolderName || db.folders.find((f) => f.id === 'folder:unfiled')?.title?.trim() || '默认';

  const deckInfo = buildPathMap(db.decks);
  const folderInfo = buildPathMap(foldersForPath);
  const systemInfo = buildPathMap(db.systemFolders.map(displaySystemFolder));

  const deckSub = scope === 'review' && containerId ? subtreeIds(db.decks, containerId) : null;
  const folderSub = scope === 'todo' && containerId ? subtreeIds(db.folders, containerId) : null;
  const systemSub = scope === 'system' && containerId ? subtreeIds(db.systemFolders, containerId) : null;

  const activeLogsByCard = new Map<string, Array<{ reviewedAt: number; rating: number }>>();
  for (const log of db.logs || []) {
    if (log.undoneAt) continue;
    const arr = activeLogsByCard.get(log.nodeId) || [];
    arr.push({ reviewedAt: log.reviewedAt, rating: log.rating });
    activeLogsByCard.set(log.nodeId, arr);
  }

  const matchTerm = (c: StoredCard, term: SearchTerm): boolean => {
    const isHold = c.tags.includes('hold');
    const isCloze = c.kind === 'cloze';
    const reviewEnabled = isCloze && c.enabled && !isHold;
    const todoEnabled = !isHold && (c.readingEnabled ?? !isCloze) && !reviewEnabled;
    const isBuried = (reviewEnabled ? c.buriedUntil : c.readingBuriedUntil || 0) > now;
    const isBlocked = isCloze && blocked.has(c.id);
    const isDue = reviewEnabled
      ? !isBuried && !isBlocked && (c.dueAt || 0) <= now
      : todoEnabled && dueForReading(c, now);
    const logs = activeLogsByCard.get(c.id) || [];
    const deckPath = isCloze ? (deckInfo.paths.get(c.deckId || DEFAULT_REVIEW_DECK_ID) || '默认牌组') : '';
    const folderPath = folderInfo.paths.get(c.folderId || 'folder:unfiled') || defaultFolderTitle;
    const systemPath = c.systemFolderId ? (systemInfo.paths.get(c.systemFolderId) || '默认') : '';

    let hit = false;
    switch (term.field) {
      case 'deck': {
        if (!isCloze) {
          hit = false;
          break;
        }
        const needle = normPath(term.value);
        hit = normPath(deckPath).includes(needle);
        break;
      }
      case 'folder': {
        const needle = normPath(term.value);
        hit = normPath(folderPath).includes(needle) || (Boolean(systemPath) && normPath(systemPath).includes(needle));
        break;
      }
      case 'system': {
        const needle = normPath(term.value);
        hit = Boolean(systemPath) && normPath(systemPath).includes(needle);
        break;
      }
      case 'tag': {
        const needle = normPath(term.value);
        hit = (c.tags || []).some((raw) => {
          const low = normPath(raw);
          const lbl = normPath(tagLabel(raw));
          return low === needle || low.startsWith(needle + '/') || lbl === needle || lbl.startsWith(needle + '/');
        });
        break;
      }
      case 'is': {
        switch (term.value) {
          case 'new': hit = isCloze && c.stage === 0; break;
          case 'learning': hit = isCloze && (c.stage === 1 || c.stage === 3); break;
          case 'review': hit = isCloze && c.stage === 2; break;
          case 'suspended':
          case 'paused': hit = isCloze && !c.enabled && !isHold; break;
          case 'buried': hit = isBuried || c.tags.includes('buried'); break;
          case 'due': hit = isDue; break;
          case 'unscheduled': hit = !reviewEnabled && !todoEnabled && !isHold; break;
          case 'completed': hit = !isCloze && !todoEnabled && !isHold; break;
          case 'blocked': hit = isBlocked; break;
          case 'push': hit = todoEnabled; break;
          case 'hold': hit = isHold; break;
          case 'leech': hit = c.tags.includes('leech'); break;
          case 'topic': hit = c.kind === 'topic'; break;
          case 'material':
          case 'extract': hit = c.kind === 'material'; break;
          case 'cloze': hit = c.kind === 'cloze'; break;
        }
        break;
      }
      case 'prop': {
        const rhs = Number(term.value);
        let lhs = 0;
        if (term.key === 'ivl') {
          lhs = Number(c.state?.finalIntervalDays ?? c.state?.scheduledDays ?? 0);
        } else if (term.key === 'reps') {
          lhs = typeof c.state?.reps === 'number' ? c.state.reps : logs.length;
        } else if (term.key === 'lapses') {
          lhs = Number(c.lapses || 0);
        } else if (term.key === 'ease') {
          lhs = Number(c.state?.difficulty ?? 0);
        } else if (term.key === 'due') {
          if (isHold || (isCloze && !c.enabled) || (!isCloze && !todoEnabled)) {
            hit = false;
            break;
          }
          const effDueAt = reviewEnabled ? (c.dueAt || 0) : (c.readingDueAt || 0);
          if (!effDueAt || effDueAt <= 0) {
            hit = false;
            break;
          }
          lhs = studyDayInterval(now, effDueAt, settings.dayStartHour);
        } else if (term.key === 'priority') {
          lhs = todoPriority(c);
        }
        hit = compare(lhs, term.op!, rhs);
        break;
      }
      case 'review': {
        const reps = typeof c.state?.reps === 'number' ? c.state.reps : logs.length;
        hit = compare(reps, term.op!, Number(term.value));
        break;
      }
      case 'rated': {
        const [daysStr, ratingStr] = term.value.split(':');
        const cutoff = since(daysStr,settings.dayStartHour);
        const rating = ratingStr ? Number(ratingStr) : null;
        hit = logs.some((l) => l.reviewedAt >= cutoff && (rating === null || l.rating === rating));
        break;
      }
      case 'added': {
        const cutoff = since(term.value,settings.actualDayStartHour);
        const ts = toEpochMs(c.createdAt);
        hit = Number.isFinite(ts) && ts >= cutoff;
        break;
      }
      case 'edited': {
        const cutoff = since(term.value,settings.actualDayStartHour);
        const ts = toEpochMs(c.contentUpdatedAt);
        hit = Number.isFinite(ts) && ts >= cutoff;
        break;
      }
      default: {
        const needle = term.value.toLowerCase();
        hit =
          String(c.title || '').toLowerCase().includes(needle) ||
          String(c.content || '').toLowerCase().includes(needle) ||
          String(c.answer || '').toLowerCase().includes(needle) ||
          (c.tags || []).some((raw) => raw.toLowerCase().includes(needle) || tagLabel(raw).toLowerCase().includes(needle)) ||
          deckPath.toLowerCase().includes(needle) ||
          folderPath.toLowerCase().includes(needle) ||
          (Boolean(systemPath) && systemPath.toLowerCase().includes(needle));
      }
    }
    return term.negated ? !hit : hit;
  };

  const evalAst = (c: StoredCard, node: SearchAstNode): boolean => {
    if (node.type === 'term') return matchTerm(c, node.term);
    if (node.type === 'not') return !evalAst(c, node.inner);
    if (node.type === 'and') return node.items.every((item) => evalAst(c, item));
    return node.items.some((item) => evalAst(c, item));
  };

  const out = [];
  for (const c of db.cards) {
    if (prefix.kinds && !prefix.kinds.includes(c.kind)) continue;
    if (tag !== undefined && !c.tags.some(raw => exact ? raw === tag : raw.toLowerCase().includes(tag))) continue;
    if (scope === 'review') {
      if (c.kind !== 'cloze') continue;
      if (deckSub && !deckSub.has(c.deckId || DEFAULT_REVIEW_DECK_ID)) continue;
    } else if (scope === 'todo') {
      if (folderSub && !folderSub.has(c.folderId || 'folder:unfiled')) continue;
    } else if (scope === 'system') {
      if (!c.systemFolderId) continue;
      if (systemSub && !systemSub.has(c.systemFolderId)) continue;
    }

    if (parsed.ast && !evalAst(c, parsed.ast)) continue;

    const isHold = c.tags.includes('hold');
    const isCloze = c.kind === 'cloze';
    const isBuried = (isCloze && c.enabled ? c.buriedUntil : c.readingBuriedUntil || 0) > now;
    const isBlocked = isCloze && blocked.has(c.id);
    const todoEnabled = !isHold && (c.readingEnabled ?? !isCloze) && !(isCloze && c.enabled);
    let status = 'todo';
    let statusLabel = '待办';
    if (isHold) { status = 'hold'; statusLabel = '留存判断'; }
    else if (isCloze && !c.enabled) { status = 'paused'; statusLabel = '待办暂停'; }
    else if (isBuried) { status = 'buried'; statusLabel = '已搁置'; }
    else if (isBlocked) { status = 'blocked'; statusLabel = '先修父卡锁定'; }
    else if (isCloze) {
      if (c.stage === 1 || c.stage === 3) { status = 'learning'; statusLabel = '学习中'; }
      else if (c.stage === 2) { status = 'review'; statusLabel = '复习'; }
      else { status = 'new'; statusLabel = '新卡'; }
    } else if (!todoEnabled) {
      status = 'completed';
      statusLabel = '已完成';
    }

    const effDueAt = isCloze && c.enabled ? c.dueAt : (c.readingDueAt || 0);
    let dueText = statusLabel;
    if (status === 'review' || status === 'learning' || status === 'todo') {
      const d = new Date(effDueAt || now);
      dueText = `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
    }

    const tags = (c.tags || []).map((raw) => ({
      raw,
      label: raw === 'leech' && c.lapses > 0 ? `leech(${c.lapses})` : tagLabel(raw),
    }));
    const deckTitle = isCloze ? (deckInfo.byId.get(c.deckId || DEFAULT_REVIEW_DECK_ID)?.title || '默认牌组') : '—';
    const folderTitle = folderInfo.byId.get(c.folderId || 'folder:unfiled')?.title || defaultFolderTitle;
    const systemTitle = c.systemFolderId ? (systemInfo.byId.get(c.systemFolderId)?.title || '默认') : '—';

    out.push({
      id: c.id,
      title: c.title,
      kind: c.kind,
      deckId: isCloze ? (c.deckId || DEFAULT_REVIEW_DECK_ID) : null,
      deckTitle,
      folderId: c.folderId || 'folder:unfiled',
      folderTitle,
      systemFolderId: c.systemFolderId ?? null,
      systemTitle,
      priority: todoPriority(c),
      status,
      statusLabel,
      dueAt: effDueAt,
      dueText,
      questionSnippet: cleanSnippet(c.content),
      answerSnippet: cleanSnippet(c.answer),
      tagsText: tags.map((t) => t.label).join(' '),
      blocked: isBlocked,
      hold: isHold,
      tags,
    });
  }

  return { cards: out };
}
