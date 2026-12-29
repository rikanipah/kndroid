/** 安卓千万/亿级关系型模式（ScaleStore）的轻量实时学习排程助手（零整库快照扫描）。 */
import { DEFAULT_REVIEW_DECK_ID } from '../src/core/models';
import {
  normalizeSettings,
  resolveLaterRule,
  type ReviewSettings as DeckSettings,
} from '../src/core/settings';
import { offsetStudyDayStart, studyDayInterval } from '../src/core/study-day';
import { todoOrigin, type TodoAction, type TodoCycle } from '../src/core/todo-cycle';
import { planTodoPriorityChange, readTodoSchedule } from '../src/reading/schedule';
import type { StoredCard } from './offline-engine-entry';
import type { WholeShortTerm } from './offline-prerequisites';
import { retentionEvent, withRetention } from './offline-retention';
import type { ReviewProfileSource } from './offline-review';
import { todoPriority } from './offline-todo';

const DAY_MS = 86_400_000;

export interface ScaleStudyConfig extends ReviewProfileSource {
  rev: string;
  settings: ReturnType<typeof normalizeSettings>;
  rawSettings: unknown;
  folders: Array<{ id: string; parentId: string | null; title: string; position: number }>;
}

export interface ScaleTodoMeta {
  lastEvent?: { eventId: string; reviewedAt: number; action: string; todo?: unknown } | null;
  laterCount?: number;
  readingLoads?: Array<{ due: number; count: number }>;
}

export function decodeReviewStage(rawVal: unknown): number | null {
  if (typeof rawVal === 'number' && Number.isFinite(rawVal) && rawVal >= 0 && rawVal <= 3) {
    return Math.trunc(rawVal);
  }
  if (typeof rawVal === 'string') {
    const s = rawVal.trim().toLowerCase();
    if (s === '0' || s === 'new') return 0;
    if (s === '1' || s === 'learning') return 1;
    if (s === '2' || s === 'review') return 2;
    if (s === '3' || s === 'relearning') return 3;
  }
  return null;
}

export function parseScaleStudyConfig(
  rawJson: string | undefined,
  fallback: () => ReviewProfileSource & { folders?: Array<{ id: string; parentId: string | null; title: string; position: number }> },
  rev: string,
): ScaleStudyConfig {
  if (rawJson) {
    try {
      const parsed = JSON.parse(rawJson);
      const rawSettings = parsed?.settings ?? {};
      const deckSettings =
        parsed?.deckSettings && typeof parsed.deckSettings === 'object' && !Array.isArray(parsed.deckSettings)
          ? parsed.deckSettings
          : {};
      const decks =
        Array.isArray(parsed?.decks) && parsed.decks.length
          ? parsed.decks
          : [{ id: DEFAULT_REVIEW_DECK_ID, parentId: null, title: '默认牌组', position: -999999 }];
      const folders =
        Array.isArray(parsed?.folders) && parsed.folders.length
          ? parsed.folders
          : [{ id: 'folder:unfiled', parentId: null, title: '默认', position: -999999 }];
      return {
        rev,
        rawSettings,
        settings: normalizeSettings(rawSettings),
        deckSettings,
        decks,
        folders,
      };
    } catch {
      /* 回退快照配置 */
    }
  }
  const fb = fallback();
  return {
    rev,
    rawSettings: fb.settings,
    settings: normalizeSettings(fb.settings),
    deckSettings: fb.deckSettings || {},
    decks: fb.decks?.length
      ? fb.decks
      : [{ id: DEFAULT_REVIEW_DECK_ID, parentId: null, title: '默认牌组', position: -999999 }],
    folders: fb.folders?.length
      ? fb.folders
      : [{ id: 'folder:unfiled', parentId: null, title: '默认', position: -999999 }],
  };
}

/** 构造与快照同构的复习 StoredCard，严格从 revState.state / raw.stage 解析真实阶段。 */
export function scalePseudoReviewCard(raw: any, now: number): StoredCard {
  const revState = raw.reviewState && typeof raw.reviewState === 'object' ? raw.reviewState : null;
  const stage =
    revState?.dueAt == null
      ? 0
      : (decodeReviewStage(revState.state) ?? decodeReviewStage(raw.stage) ?? decodeReviewStage(revState.stage) ?? 2);
  const tags = Array.isArray(raw.tags) ? raw.tags.slice() : [];
  return {
    id: String(raw.id),
    kind: raw.kind === 'topic' || raw.kind === 'material' ? raw.kind : 'cloze',
    parentId: raw.parentId ?? null,
    folderId: raw.folderId || 'folder:unfiled',
    deckId: raw.deckId || DEFAULT_REVIEW_DECK_ID,
    title: String(raw.title || ''),
    content: String(raw.content || ''),
    answer: String(raw.answer || ''),
    revision: Number(raw.revision ?? 1),
    enabled: Boolean(raw.reviewEnabled),
    stage,
    dueAt: Number(raw.reviewDueAt || now),
    buriedUntil: Number(raw.reviewBuriedUntil || 0),
    readingEnabled: Boolean(raw.readingEnabled),
    readingDueAt: Number(raw.readingDueAt || 0),
    readingIntervalMs: Number(raw.readingIntervalMs || 0),
    readingReps: Number(raw.readingReps || 0),
    readingLastAt: raw.readingLastAt ?? undefined,
    readingBuriedUntil: Number(raw.readingBuriedUntil || 0),
    readingOrigin: raw.readingOrigin ?? undefined,
    readingPendingGrade: Boolean(raw.readingPendingGrade),
    todoAdjustment: (raw.todoAdjustment as { event: string; cycle: TodoCycle } | null | undefined) ?? null,
    state: revState,
    tags,
    lapses: Number(revState?.lapses ?? 0),
  };
}

/** 复习评分按钮预览文案（对齐桌面：复习态与跨日学习按本地学习日差显示「X天」，避免夜间误显小时）。 */
export function formatScaleReviewPreview(
  scheduled: { dueAtMs: number; finalIntervalDays?: number; nextStage: number; serializedState?: string },
  now: number,
  dayStartHour: number,
): string {
  let days = scheduled.finalIntervalDays;
  if (typeof days !== 'number') {
    let dayLearning = 0;
    if (scheduled.serializedState) {
      try {
        dayLearning = Number(JSON.parse(scheduled.serializedState)?.dayLearning || 0);
      } catch {
        dayLearning = 0;
      }
    }
    if (scheduled.nextStage === 2 || dayLearning === 1) {
      days = Math.max(1, studyDayInterval(now, scheduled.dueAtMs, dayStartHour));
    }
  }
  if (typeof days === 'number' && days >= 1) {
    const d = Math.round(days);
    if (d < 30) return `${d}天`;
    if (d < 365) return `${(d / 30).toFixed(1).replace(/\.0$/, '')}个月`;
    return `${(d / 365).toFixed(1).replace(/\.0$/, '')}年`;
  }
  const diffSec = Math.max(1, Math.round((scheduled.dueAtMs - now) / 1000));
  if (diffSec < 60) return '<1分钟';
  const mins = Math.round(diffSec / 60);
  if (mins < 60) return `${mins}分钟`;
  const hours = Math.round(mins / 60);
  if (hours < 24) return `${hours}小时`;
  return `${Math.round(hours / 24)}天`;
}

/** 计算 Scale 模式复习评分后的 leech 标注/暂停副作用及同步 details.leechEffect。 */
export function computeScaleLeechApply(
  card: StoredCard,
  rating: 1 | 2 | 3 | 4,
  scheduled: { lapses: number },
  settings: ReturnType<typeof normalizeSettings>,
  profile: DeckSettings,
  now: number,
) {
  const lapsesBefore = Number(card.state?.lapses ?? card.lapses ?? 0);
  const threshold = Number(profile.leechThreshold || 0);
  if (
    rating !== 1 ||
    scheduled.lapses <= lapsesBefore ||
    threshold <= 0 ||
    scheduled.lapses < threshold ||
    (scheduled.lapses - threshold) % Math.ceil(threshold / 2) !== 0
  ) {
    return null;
  }
  const prevLeech = card.tags.includes('leech');
  const prevReviewEnabled = card.enabled ? 1 : 0;
  const prevPushEnabled = (card.readingEnabled ?? card.kind !== 'cloze') ? 1 : 0;
  const prevPushDueAt = Math.round(Number(card.readingDueAt ?? 0));
  const prevPushIntervalMs = Number(card.readingIntervalMs ?? 0);
  const prevPushReps = Number(card.readingReps ?? 0);
  const prevPushLastReadAt = typeof card.readingLastAt === 'number' ? card.readingLastAt : null;

  const suspendToTodo = profile.leechAction === 'suspend';
  const waitDays = Math.max(0, Math.round(Number(settings.newCardWaitDays) || 0));
  const pauseDueAt = offsetStudyDayStart(now, settings.dayStartHour, waitDays);
  const pauseOrigin = todoOrigin(settings, true);

  const afterReviewEnabled = suspendToTodo ? 0 : prevReviewEnabled;
  const afterPushEnabled = suspendToTodo ? 1 : prevPushEnabled;
  const afterPushDueAt = suspendToTodo ? Math.round(pauseDueAt) : prevPushDueAt;
  const afterPushIntervalMs = suspendToTodo ? 0 : prevPushIntervalMs;
  const afterPushReps = suspendToTodo ? 0 : prevPushReps;
  const afterPushLastReadAt = suspendToTodo ? null : prevPushLastReadAt;

  return {
    leechApply: {
      addLeechTag: true,
      suspendToTodo,
      pauseDueAt,
      pauseOrigin,
    },
    leechEffect: {
      previous: {
        tag: prevLeech,
        reviewEnabled: prevReviewEnabled,
        pushEnabled: prevPushEnabled,
        pushDueAt: prevPushDueAt,
        pushIntervalMs: prevPushIntervalMs,
        pushReps: prevPushReps,
        pushLastReadAt: prevPushLastReadAt,
      },
      after: {
        tag: true,
        reviewEnabled: afterReviewEnabled,
        pushEnabled: afterPushEnabled,
        pushDueAt: afterPushDueAt,
        pushIntervalMs: afterPushIntervalMs,
        pushReps: afterPushReps,
        pushLastReadAt: afterPushLastReadAt,
      },
    },
  };
}

/** 基于 SQLite 实时历史事件与负载，计算待办「读完 / 稍后」排程与预览。 */
export function scaleTodoScheduleAndPreview(
  cfg: ScaleStudyConfig,
  raw: any,
  meta: ScaleTodoMeta | null | undefined,
  now: number,
) {
  const settings = cfg.settings;
  const id = String(raw.id);
  const lastEv = meta?.lastEvent;
  const loads = Array.isArray(meta?.readingLoads) ? meta!.readingLoads! : [];
  const reading = {
    lastTodoEvent(nodeId: string, at: number) {
      if (nodeId !== id || !lastEv || Number(lastEv.reviewedAt) !== at || !lastEv.todo) return undefined;
      return { event_id: String(lastEv.eventId), after_state: JSON.stringify({ todo: lastEv.todo }) };
    },
    *readingLoads(_nodeId: string, start: number, end: number) {
      for (const row of loads) {
        const due = Number(row.due);
        const count = Number(row.count || 0);
        if (due >= start && due < end && count > 0) yield { due, count };
      }
    },
  };
  const repository = {
    reading,
    getSetting(key: string) {
      if (key === `todoOrigin:${id}`) return raw.readingOrigin ?? null;
      if (key === `todoAdjustment:${id}`) return raw.todoAdjustment ?? null;
      return null;
    },
  };
  const priority = todoPriority({
    id,
    tags: Array.isArray(raw.tags) ? raw.tags : [],
    kind: raw.kind || 'topic',
    enabled: Boolean(raw.reviewEnabled),
    stage: Number(raw.stage || 0),
    priority: raw.priority,
  });
  const row = {
    last_read_at: raw.readingLastAt != null ? Number(raw.readingLastAt) : undefined,
    reps: Number(raw.readingReps || 0),
  };
  const schedule = (action: TodoAction) =>
    readTodoSchedule({ settings, repository }, id, row, action, now, priority);
  const preview = () => {
    const read = schedule('read').dueAt;
    const later = schedule('later').dueAt;
    return {
      read,
      later,
      readDays: studyDayInterval(now, read, settings.dayStartHour),
      laterDays: studyDayInterval(now, later, settings.dayStartHour),
    };
  };
  return { schedule, preview, priority };
}

/** 计算 Scale 模式待办「稍后」达到阈值后的标注/留存效果与同步 op。 */
export function computeScaleLaterEffect(
  cfg: ScaleStudyConfig,
  raw: any,
  afterCard: StoredCard,
  laterCountBefore: number,
  now: number,
  makeId: () => string,
) {
  const parents = new Map<string, string | null>();
  for (const f of cfg.folders) parents.set(f.id, f.parentId);
  parents.set(afterCard.id, String(raw.folderId || 'folder:unfiled'));
  const { threshold, action } = resolveLaterRule(cfg.settings, afterCard.id, key => parents.get(key) ?? null);
  if (!threshold) return null;
  const count = Math.max(0, Number(laterCountBefore) || 0) + 1;
  if (count < threshold || (count - threshold) % Math.ceil(threshold / 2) !== 0) return null;

  const prior: StoredCard = { ...afterCard, tags: afterCard.tags.slice() };
  const alreadyHasLater = afterCard.tags.includes('later');
  if (!alreadyHasLater) afterCard.tags = [...afterCard.tags, 'later'];
  else if (action === 'tag') return null;

  let holdCard = false;
  let holdSource = 'todo';
  if (action === 'hold') {
    const held = withRetention(afterCard, true);
    Object.assign(afterCard, held);
    holdCard = true;
    holdSource = String(held.retentionSource || 'todo');
  }
  const retentionOp = retentionEvent(prior, afterCard, now, makeId, action === 'tag');
  return {
    laterEffect: {
      addLaterTag: true,
      holdCard,
      holdSource,
      effectEventId: retentionOp?.id || '',
    },
    retentionOp,
  };
}

/** Scale 模式下的整卡父子短期循环目标判定（对齐 offline-prerequisites.ts#target）。 */
export function scaleWholeShortTermTarget(
  cycle: WholeShortTerm,
  fetchCard: (id: string) => any | null,
  now: number,
): { raw: any; card: StoredCard } | null {
  let parentEntry: { raw: any; card: StoredCard } | null = null;
  let partial: { raw: any; card: StoredCard } | null = null;
  for (const [id, saved] of cycle.members) {
    const raw = fetchCard(id);
    if (!raw || raw.missing) return null;
    const card = scalePseudoReviewCard(raw, now);
    const active = card.enabled && !card.tags.includes('hold') && !(card.buriedUntil > now);
    if (
      !active ||
      card.dueAt !== saved.due ||
      card.stage !== saved.stage ||
      card.deckId !== saved.deck ||
      JSON.stringify(card.state) !== saved.state
    ) {
      return null;
    }
    if (id === cycle.parent) {
      parentEntry = { raw, card };
      continue;
    }
    if (card.stage !== 2 && (!partial || card.dueAt < partial.card.dueAt)) {
      partial = { raw, card };
    }
  }
  return partial ?? parentEntry;
}

/** Scale 模式单卡高亮组装（直接使用 SQLite 索引查出的 anchorHighlights + 本卡 readingPoints，零整库扫描）。 */
export function collectScaleCardHighlights(raw: any) {
  const items: Array<{
    section: 'question' | 'answer';
    start: number;
    end: number;
    quote: string;
    kind: 'topic' | 'extract' | 'cloze' | 'related' | 'prerequisite' | 'readingPoint';
    targetId: string | null;
    targetTitle: string;
    targetKind: string;
    relation: 'memory' | 'related' | 'prerequisite' | 'readingPoint';
  }> = [];
  if (Array.isArray(raw?.anchorHighlights)) {
    for (const h of raw.anchorHighlights) {
      if (h && typeof h === 'object' && typeof h.quote === 'string' && h.quote.trim()) {
        items.push(h);
      }
    }
  }
  if (Array.isArray(raw?.readingPoints)) {
    const content = String(raw.content || '');
    const answer = String(raw.answer || '');
    for (const rp of raw.readingPoints) {
      if (!rp || typeof rp !== 'object') continue;
      const obj = rp as Record<string, unknown>;
      const section: 'question' | 'answer' = obj.section === 'answer' ? 'answer' : 'question';
      const bodyText = section === 'answer' ? answer : content;
      const ranges = Array.isArray(obj.ranges) ? obj.ranges : null;
      for (const range of ranges?.length ? ranges : [obj]) {
        const first = range as Record<string, unknown> | null;
        const start =
          typeof first?.start === 'number' ? first.start : typeof obj.start === 'number' ? obj.start : -1;
        const end = typeof first?.end === 'number' ? first.end : -1;
        let quote = typeof obj.quote === 'string' ? obj.quote : '';
        if (!quote && start >= 0 && end > start && end <= bodyText.length) {
          quote = bodyText.slice(start, end);
        }
        if (!quote.trim()) continue;
        const name = typeof obj.name === 'string' && obj.name.trim() ? obj.name.trim() : quote.trim().slice(0, 30);
        items.push({
          section,
          start: start >= 0 ? start : 0,
          end: end > start ? end : quote.length,
          quote,
          kind: 'readingPoint',
          targetId: typeof obj.id === 'string' ? obj.id : null,
          targetTitle: name,
          targetKind: 'readingPoint',
          relation: 'readingPoint',
        });
      }
    }
  }
  return items;
}

export function scaleTodoLoadWindowMs(raw: any, now: number, dayStartHour: number): { fromMs: number; toMs: number } {
  const curDays = Math.max(1, Math.ceil(Number(raw?.readingIntervalMs || DAY_MS) / DAY_MS));
  const spanDays = Math.min(3650, Math.max(400, curDays * 4 + 30));
  return {
    fromMs: offsetStudyDayStart(now, dayStartHour, 0),
    toMs: offsetStudyDayStart(now, dayStartHour, spanDays),
  };
}

/** 判定检测卡是否保留可延续的 FSRS 记忆数据（对齐桌面 enrollment.ts#hasContinuableMemory）。 */
export function hasContinuableReviewMemory(state: unknown): boolean {
  if (!state || typeof state !== 'object') return false;
  const obj = state as { lastReviewAt?: unknown; reps?: unknown; stability?: unknown };
  return obj.lastReviewAt != null || Number(obj.reps) > 0 || Number(obj.stability) > 0;
}

/** 计算 Scale 模式下改优先度后的按比例待办重排计划（对齐桌面 planTodoPriorityChange）。 */
export function planScaleTodoPriorityChange(
  cfg: ScaleStudyConfig,
  raw: any,
  meta: ScaleTodoMeta | null | undefined,
  priority: number,
  now: number,
) {
  if (!raw || raw.missing || raw.hold || !raw.readingEnabled || (raw.kind === 'cloze' && raw.reviewEnabled)) {
    return null;
  }
  const dueAt = Number(raw.readingDueAt || 0);
  const reps = Number(raw.readingReps || 0);
  const lastReadAt = raw.readingLastAt != null ? Number(raw.readingLastAt) : undefined;
  if (!dueAt || dueAt <= now || !reps || lastReadAt == null) return null;
  const id = String(raw.id);
  const lastEv = meta?.lastEvent;
  return planTodoPriorityChange(
    {
      settings: cfg.settings,
      repository: {
        ascendingTodoPriority: true,
        reading: {
          lastTodoEvent(nodeId: string, at: number) {
            if (nodeId !== id || !lastEv || Number(lastEv.reviewedAt) !== at || !lastEv.todo) return undefined;
            return { event_id: String(lastEv.eventId), after_state: JSON.stringify({ todo: lastEv.todo }) };
          },
        },
        getSetting(key: string) {
          return key === `todoAdjustment:${id}` ? (raw.todoAdjustment ?? null) : null;
        },
      },
    },
    id,
    { last_read_at: lastReadAt, reps, due_at: dueAt },
    priority,
    now,
  );
}
