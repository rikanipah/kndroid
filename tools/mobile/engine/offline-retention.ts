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
