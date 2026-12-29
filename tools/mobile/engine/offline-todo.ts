/** 将安卓快照的阅读状态与评价历史投影给桌面待办队列和排程器。 */
import { normalizeSettings } from '../src/core/settings';
import { offsetStudyDayStart, dayStartMs, nextDayStartMs, studyDayInterval } from '../src/core/study-day';
import { todoOrigin, type TodoAction, type TodoCycle, type TodoEvaluation, type TodoOrigin } from '../src/core/todo-cycle';
import { rankedTodo } from '../src/reading/queue';
import { readTodoSchedule } from '../src/reading/schedule';

export interface OfflineReading {
  id: string;
  tags: string[];
  kind: 'topic' | 'material' | 'cloze';
  enabled: boolean;
  stage: number;
  folderId?: string | null;
  priority?: number | null;
  createdAt?: string;
  readingEnabled?: boolean;
  readingEligible?: boolean;
  readingDueAt?: number;
  readingIntervalMs?: number;
  readingReps?: number;
  readingBuriedUntil?: number;
  buriedUntil?: number;
  readingLastAt?: number;
  readingOrigin?: TodoOrigin;
  readingPendingGrade?: boolean;
  todoAdjustment?: { event: string; cycle: TodoCycle } | null;
}

export interface OfflineReadingLog {
  eventId: string;
  nodeId: string;
  reviewedAt: number;
  action: TodoAction | 'dismiss' | 'soon';
  todo?: TodoEvaluation;
  undoneAt?: number | null;
  source?: string;
}

type Library = { cards: OfflineReading[]; readingLogs: OfflineReadingLog[]; settings?: unknown };

export function readingDefaults(settings: unknown, now: number) {
  const current = normalizeSettings(settings);
  const readingDueAt = current.newCardWaitDays > 0
    ? offsetStudyDayStart(now, current.dayStartHour, current.newCardWaitDays) : now;
  return { createdAt: new Date(now).toISOString(), readingOrigin: todoOrigin(current), readingDueAt };
}

export function todoPriority(card: OfflineReading) {
  const p = card.priority;
  return typeof p === 'number' && Number.isInteger(p) && p >= 0 && p <= 10 ? p : 5;
}

function eligible(card: OfflineReading) {
  return !card.tags.includes('hold') && (card.readingEnabled ?? card.kind !== 'cloze') && card.readingEligible !== false;
}

export function canEvaluateTodo(card: OfflineReading, now: number) {
  return eligible(card) && !(card.kind === 'cloze' && card.enabled) && (card.readingBuriedUntil ?? 0) <= now;
}

export function dueForReading(card: OfflineReading, now: number) {
  return canEvaluateTodo(card, now) && (card.readingDueAt ?? now) <= now;
}

// 与桌面 reading_log 的 JSON 对应。离线端没有阅读点证据，不用 0 覆盖另一端的位置。
function readingState(card: OfflineReading & { revision: number }) {
  return {
    node_id: card.id, enabled: Number(card.readingEnabled ?? card.kind !== 'cloze'),
    eligible: Number(card.readingEligible !== false), due_at: card.readingDueAt ?? 0,
    interval_ms: card.readingIntervalMs ?? 0, reps: card.readingReps ?? 0,
    last_read_at: card.readingLastAt ?? null, buried_until: card.readingBuriedUntil ?? 0, revision: card.revision,
  };
}

export function readingOp(
  before: OfflineReading & { revision: number }, after: OfflineReading & { revision: number }, event: OfflineReadingLog,
) {
  if (event.action !== 'dismiss' && (!event.todo || (event.action !== 'read' && event.action !== 'later'))) throw Error('缺少待办评价。');
  return {
    id: event.eventId, kind: 'reading', nodeId: event.nodeId, reviewedAt: event.reviewedAt,
    action: event.action, rating: null, algorithmVersion: null, details: '{}', undoneAt: null,
    beforeState: JSON.stringify(readingState(before)),
    afterState: JSON.stringify({ ...readingState(after), todo: event.todo, source: event.source || 'push' }),
  };
}

export function offlineTodo(db: Library, now: number) {
  const settings = normalizeSettings(db.settings);
  const last = new Map<string, OfflineReadingLog>();
  const activeTimes = new Map<string, number>();
  for (const card of db.cards) {
    if (card.readingReps && card.readingLastAt != null) activeTimes.set(card.id, card.readingLastAt);
  }
  const pushed = new Set<string>();
  const start = dayStartMs(now, settings.dayStartHour);
  const end = nextDayStartMs(now, settings.dayStartHour);
  for (const log of db.readingLogs) {
    if (log.undoneAt != null) continue;
    // 撤销可恢复较早的周期。只取当前排程指向的历史，同刻保留快照中先登记的记录。
    if (activeTimes.get(log.nodeId) === log.reviewedAt && !last.has(log.nodeId)) last.set(log.nodeId, log);
    if (log.reviewedAt >= start && log.reviewedAt < end && log.source !== 'tree' && log.action !== 'soon') pushed.add(log.nodeId);
  }
  function* candidates(scope: Set<string> | null) {
    for (const card of db.cards) {
      const folder = card.folderId || 'folder:unfiled';
      if ((scope && !scope.has(folder)) || !dueForReading(card, now)) continue;
      const event = card.readingReps ? last.get(card.id) : undefined;
      yield {
        id: card.id, folder_id: folder, due_at: card.readingDueAt ?? now, interval_ms: card.readingIntervalMs ?? null,
        priority: todoPriority(card), kind: card.kind, created: card.createdAt,
        paused: Number(card.stage > 0 || !!card.readingOrigin?.paused),
        pending: Number(!card.readingReps && !!card.readingPendingGrade),
        action: event?.action, algorithm_due: event?.todo?.result.due, sort_days: card.readingOrigin?.sort,
      };
    }
  }
  function queue(scope: Set<string> | null) {
    return rankedTodo({
      now, settings, hasDailyQuota: () => pushed.size < (settings.readingPerDay ?? Infinity),
      repository: { reading: { iterateQueueByPriority: () => candidates(scope) } },
    }, null);
  }
  function schedule(card: OfflineReading, action: TodoAction) {
    const reading = {
      lastTodoEvent(id: string, at: number) {
        const entry = last.get(id);
        if (entry?.reviewedAt !== at) return undefined;
        return { event_id: entry.eventId, after_state: JSON.stringify({ todo: entry.todo }) };
      },
      *readingLoads(id: string, start: number, end: number) {
        for (const other of db.cards) {
          const due = other.readingDueAt;
          if (other.id !== id && eligible(other) && due !== undefined && due >= start && due < end)
            yield { due, count: 1 };
        }
      },
    };
    const repository = {
      reading,
      getSetting: (key: string) =>
        key === 'todoOrigin:' + card.id
          ? card.readingOrigin
          : key === 'todoAdjustment:' + card.id
            ? (card.todoAdjustment ?? null)
            : null,
    };
    return readTodoSchedule({ settings, repository }, card.id, {
      last_read_at: card.readingLastAt, reps: card.readingReps ?? 0,
    }, action, now, todoPriority(card));
  }
  function preview(card: OfflineReading) {
    const read = schedule(card, 'read').dueAt;
    const later = schedule(card, 'later').dueAt;
    return { read, later, readDays: studyDayInterval(now, read, settings.dayStartHour),
      laterDays: studyDayInterval(now, later, settings.dayStartHour) };
  }
  function apply(card: OfflineReading, action: string, eventId: string, source: 'push' | 'tree' = 'push'): OfflineReadingLog | null {
    if (action === 'bury') {
      const until = nextDayStartMs(now, settings.dayStartHour);
      card.readingBuriedUntil = until;
      card.buriedUntil = until;
      if (!card.tags.includes('buried')) card.tags = [...card.tags, 'buried'];
      return null;
    }
    const base = { eventId, nodeId: card.id, reviewedAt: now, source };
    if (action === 'pause' || action === 'dismiss') {
      card.readingEnabled = false;
      card.readingLastAt = now;
      card.readingPendingGrade = false;
      return { ...base, action: 'dismiss' };
    }
    if (action !== 'read' && action !== 'later') throw Error('待办评价无效。');
    const result = schedule(card, action);
    card.readingIntervalMs = result.interval;
    card.readingReps = result.reps;
    card.readingDueAt = result.dueAt;
    card.readingLastAt = now;
    card.readingEnabled = true;
    card.readingPendingGrade = false;
    card.todoAdjustment = null;
    card.readingBuriedUntil = 0;
    card.buriedUntil = 0;
    if (card.tags.includes('buried')) card.tags = card.tags.filter((t) => t !== 'buried');
    return { ...base, action, todo: result.todo };
  }
  return { queue, preview, apply };
}
