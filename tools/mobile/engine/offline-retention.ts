/** 留存判断只暂时关闭两个队列，取消时只按入留存前保存的来源恢复。 */
import type { StoredCard } from './offline-engine-entry';

export type RetentionSource = 'review' | 'convertedReview' | 'pausedTodo' | 'todo' | 'completed' | 'disabled';

function origin(card: StoredCard): RetentionSource {
  if (card.kind === 'cloze') {
    if (card.enabled) return 'review';
    if (!card.readingEnabled) return 'disabled';
    return card.stage > 0 || card.readingOrigin?.paused ? 'pausedTodo' : 'todo';
  }
  return card.readingEnabled === false ? 'completed' : 'todo';
}

export function withRetention(card: StoredCard, hold: boolean): StoredCard {
  if (card.tags.includes('hold') === hold) return card;
  const next = { ...card, revision: card.revision + 1 };
  if (hold) {
    next.retentionSource = origin(card);
    next.enabled = false;
    next.readingEnabled = false;
    next.tags = [...card.tags, 'hold'];
    return next;
  }
  const source = card.retentionSource;
  const cloze = card.kind === 'cloze';
  if (card.enabled || card.readingEnabled ||
      !(source === 'todo' || ((source === 'completed' || source === 'convertedReview') && !cloze) ||
        (cloze && (source === 'review' || source === 'pausedTodo' || source === 'disabled')))) {
    throw Error('留存前的状态缺失或冲突，已保留原状。');
  }
  next.tags = card.tags.filter(tag => tag !== 'hold');
  next.enabled = source === 'review';
  next.readingEnabled = source === 'todo' || source === 'pausedTodo' || source === 'convertedReview';
  delete next.retentionSource;
  return next;
}

/** 同步只记录有排程依据的普通切换，改型及复合操作需要单独的变更证据。 */
export function retentionEvent(card: StoredCard, next: StoredCard, at: number, uuid: () => string, tagOnly = false) {
  const converted = card.retentionSource === 'convertedReview';
  const review = card.kind === 'cloze' || Object.keys(card.state).length > 0;
  if ((converted && (!review || !card.readingOrigin || !next.readingOrigin)) || card.tags.includes('leech') !== next.tags.includes('leech') || card.tags.includes('buried') ||
      card.buriedUntil || card.readingBuriedUntil || card.readingPendingGrade) return;
  const state = card.kind === 'cloze' && !Object.keys(card.state).length ? {
    cardId: card.id, state: 0, reps: 0, lapses: 0, learningStep: 0, scheduledDays: 0,
    stability: 0, difficulty: 0, dueAt: new Date(card.dueAt).toISOString(), lastReviewAt: null,
    scheduleStatus: 'new', dayLearning: 0,
  } : card.state;
  const schedule = (c: StoredCard) => JSON.stringify({
    reading: { enabled: Number(c.readingEnabled), due_at: c.readingDueAt, interval_ms: c.readingIntervalMs,
      reps: c.readingReps, last_read_at: c.readingLastAt ?? null },
    review: review ? { enabled: Number(c.enabled), due_at: c.dueAt, stage: c.stage,
      state: JSON.stringify(state), algorithm_version: c.algorithmVersion || 'ts-fsrs/6.0.0:FSRS-6',
      day_learning: state.dayLearning ?? 0 } : null,
    ...(c.tags.includes('later') ? {later:true} : {}),
    leech: c.tags.includes('leech'), hold: c.tags.includes('hold'), buried: false,
  });
  return {
    id: 'schedule:' + uuid(), kind: 'schedule', nodeId: card.id, reviewedAt: at,
    beforeState: schedule(card), afterState: schedule(next),
    details: JSON.stringify({
      action: tagOnly ? 'tags' : 'queue',
      ...(converted ? { todoShift: {
        previous: { origin: card.readingOrigin, pending: null },
        next: { origin: next.readingOrigin, pending: null },
      } } : {}),
      ...(!tagOnly ? {groupId: uuid()} : {}),
      operation: next.tags.includes('hold') && !card.enabled && !card.readingEnabled ? 'hold-disabled' : 'schedule',
      category: 'operation',
    }),
    rating: null, action: tagOnly ? 'tags' : 'queue', algorithmVersion: null, undoneAt: null,
  };
}
