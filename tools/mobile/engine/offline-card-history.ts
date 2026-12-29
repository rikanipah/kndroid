/** 单卡四类历史记录聚合（总记录 / 复习记录 / 待办记录 / 操作记录），语义对齐桌面 01-数据 §1.6。 */

export type HistoryCategory = 'review' | 'todo' | 'operation';
export type HistoryFilter = 'all' | HistoryCategory;

export interface CardOperationLog {
  eventId: string;
  nodeId: string;
  at: number;
  category: HistoryCategory;
  label: string;
  undone?: boolean;
  groupId?: string;
}

export interface CardHistoryRow {
  id: string;
  at: number;
  category: HistoryCategory;
  label: string;
  rating: number | null;
  intervalDays: number | null;
  stability: number | null;
  difficulty: number | null;
  undone: boolean;
  groupId?: string;
}

const RATING_LABELS: Record<number, string> = { 1: '重来', 2: '困难', 3: '良好', 4: '简单' };
const READING_LABELS: Record<string, string> = { read: '读完', later: '稍后', dismiss: '完成' };

function parseObj(raw: unknown): Record<string, any> | null {
  if (!raw || typeof raw !== 'string') return null;
  try {
    const v = JSON.parse(raw);
    return v && typeof v === 'object' && !Array.isArray(v) ? v : null;
  } catch {
    return null;
  }
}

function classifyScheduleOp(row: {
  kind?: string;
  action?: string;
  beforeState?: string;
  afterState?: string;
  details?: string;
}): { category: HistoryCategory; label: string } {
  if (row.kind === 'clear') return { category: 'operation', label: '归零卡片所有算法历史' };
  const details = parseObj(row.details) || {};
  const before = parseObj(row.beforeState) || {};
  const after = parseObj(row.afterState) || {};
  const op = details.operation;
  if (op === 'reset-todo') return { category: 'operation', label: '重置卡片待办数据' };
  if (op === 'reset-review' || op === 'reset-review-data') return { category: 'operation', label: '重置卡片复习数据' };
  if (op === 'clear-algorithm-data') return { category: 'operation', label: '归零卡片所有算法历史' };
  if (op === 'leech') return { category: 'review', label: '难记卡待办暂停' };
  if (Boolean(before.hold) !== Boolean(after.hold)) {
    return { category: 'operation', label: after.hold ? '留存判断' : '取消留存判断' };
  }
  if (Boolean(before.buried) !== Boolean(after.buried)) {
    return { category: 'operation', label: after.buried ? '搁置' : '取消搁置' };
  }
  const revBefore = Number(before.review?.enabled || 0);
  const revAfter = Number(after.review?.enabled || 0);
  const readAfter = Number(after.reading?.enabled || 0);
  if (revBefore && !revAfter && readAfter) return { category: 'review', label: '待办暂停' };
  if (!revBefore && revAfter) return { category: 'review', label: '加入复习' };
  if (row.action === 'priority' || op === 'priority') return { category: 'operation', label: '修改优先度' };
  return { category: 'operation', label: '排程变更' };
}

export function buildCardHistoryEntries(input: {
  cardId: string;
  snapshotLogs: Array<{
    eventId?: string;
    nodeId: string;
    reviewedAt: number;
    rating: number;
    lastInterval?: number;
    ivl?: number;
    undoneAt?: number | null;
  }>;
  snapshotReadingLogs: Array<{
    eventId?: string;
    nodeId: string;
    reviewedAt: number;
    action: string;
    undoneAt?: number | null;
  }>;
  snapshotOps: CardOperationLog[];
  nativePayload?: {
    reviews?: Array<{
      id?: string;
      at: number;
      rating: number;
      intervalDays?: number | null;
      stability?: number | null;
      difficulty?: number | null;
      undone?: boolean;
    }>;
    readings?: Array<{ id?: string; at: number; action: string; undone?: boolean }>;
    operations?: Array<{
      id?: string;
      kind?: string;
      at: number;
      action?: string;
      beforeState?: string;
      afterState?: string;
      details?: string;
      undone?: boolean;
    }>;
  } | null;
  category?: HistoryFilter;
}): { rows: CardHistoryRow[]; counts: Record<HistoryFilter, number> } {
  const { cardId, snapshotLogs, snapshotReadingLogs, snapshotOps, nativePayload } = input;
  const rows: CardHistoryRow[] = [];
  const seenRev = new Set<string>();
  const seenRead = new Set<string>();
  const seenOp = new Set<string>();

  for (const r of nativePayload?.reviews || []) {
    const id = String(r.id || `nr:${r.at}:${r.rating}`);
    if (seenRev.has(id)) continue;
    seenRev.add(id);
    rows.push({
      id,
      at: Number(r.at || 0),
      category: 'review',
      label: RATING_LABELS[Number(r.rating)] || '复习评价',
      rating: Number(r.rating) || null,
      intervalDays: typeof r.intervalDays === 'number' && Number.isFinite(r.intervalDays) ? r.intervalDays : null,
      stability: typeof r.stability === 'number' && Number.isFinite(r.stability) ? r.stability : null,
      difficulty: typeof r.difficulty === 'number' && Number.isFinite(r.difficulty) ? r.difficulty : null,
      undone: Boolean(r.undone),
    });
  }
  for (const l of snapshotLogs) {
    if (l.nodeId !== cardId) continue;
    const id = String(l.eventId || `sl:${l.reviewedAt}:${l.rating}`);
    if (seenRev.has(id)) continue;
    seenRev.add(id);
    const ivl = l.ivl ?? l.lastInterval;
    rows.push({
      id,
      at: Number(l.reviewedAt || 0),
      category: 'review',
      label: RATING_LABELS[Number(l.rating)] || '复习评价',
      rating: Number(l.rating) || null,
      intervalDays: typeof ivl === 'number' && Number.isFinite(ivl) ? ivl : null,
      stability: null,
      difficulty: null,
      undone: l.undoneAt != null,
    });
  }

  for (const r of nativePayload?.readings || []) {
    if (r.action === 'soon') continue;
    const id = String(r.id || `nt:${r.at}:${r.action}`);
    if (seenRead.has(id)) continue;
    seenRead.add(id);
    rows.push({
      id,
      at: Number(r.at || 0),
      category: 'todo',
      label: READING_LABELS[r.action] || '待办记录',
      rating: null,
      intervalDays: null,
      stability: null,
      difficulty: null,
      undone: Boolean(r.undone),
    });
  }
  for (const l of snapshotReadingLogs) {
    if (l.nodeId !== cardId || l.action === 'soon') continue;
    const id = String(l.eventId || `st:${l.reviewedAt}:${l.action}`);
    if (seenRead.has(id)) continue;
    seenRead.add(id);
    rows.push({
      id,
      at: Number(l.reviewedAt || 0),
      category: 'todo',
      label: READING_LABELS[l.action] || '待办记录',
      rating: null,
      intervalDays: null,
      stability: null,
      difficulty: null,
      undone: l.undoneAt != null,
    });
  }

  for (const op of snapshotOps) {
    if (op.nodeId !== cardId) continue;
    const id = String(op.eventId || `so:${op.at}:${op.label}`);
    if (seenOp.has(id)) continue;
    seenOp.add(id);
    rows.push({
      id,
      at: Number(op.at || 0),
      category: op.category,
      label: op.label,
      rating: null,
      intervalDays: null,
      stability: null,
      difficulty: null,
      undone: Boolean(op.undone),
      groupId: op.groupId,
    });
  }
  for (const op of nativePayload?.operations || []) {
    const id = String(op.id || `no:${op.at}:${op.kind}`);
    if (seenOp.has(id)) continue;
    seenOp.add(id);
    const { category, label } = classifyScheduleOp(op);
    rows.push({
      id,
      at: Number(op.at || 0),
      category,
      label,
      rating: null,
      intervalDays: null,
      stability: null,
      difficulty: null,
      undone: Boolean(op.undone),
    });
  }

  rows.sort((a, b) => b.at - a.at || b.id.localeCompare(a.id));
  const counts: Record<HistoryFilter, number> = { all: rows.length, review: 0, todo: 0, operation: 0 };
  for (const row of rows) counts[row.category]++;
  const filter = input.category || 'all';
  const filtered = filter === 'all' ? rows : rows.filter((r) => r.category === filter);
  return { rows: filtered, counts };
}
