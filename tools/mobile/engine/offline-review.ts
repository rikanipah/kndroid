/** 为离线牌组解析逐字段继承、当日配额和 FSRS 复习的实际落日。 */
import { isCompatibleFsrsPair, normalizeReviewOverrides, normalizeSettings, reviewSettings, type ReviewSettings } from '../src/core/settings';
import { dayStartMs, studyDayInterval } from '../src/core/study-day';
import { balancedReviewDay, constrainedFuzzBounds } from '../src/core/study-fuzz';
import { profileKey } from '../src/folders/decks';
import { calculateSingleGrade, defaultReviewIntervalDays, type FsrsScheduler } from '../src/study/deck-scheduler/fsrs-adapter';
import type { OfflineDbState, StoredCard } from './offline-engine-entry';

export function reviewProfiles(db: OfflineDbState) {
  const settings = normalizeSettings(db.settings);
  const global = reviewSettings(settings);
  const decks = new Map(db.decks.map(d => [d.id, d]));
  const cache = new Map<string, ReviewSettings>();
  function chain(id: string | null) {
    const ids = new Set<string>();
    while (id && decks.has(id)) {
      if (ids.has(id)) throw Error('牌组目录包含循环。');
      ids.add(id);
      id = decks.get(id)!.parentId;
    }
    return [...ids];
  }
  function resolve(id: string | null) {
    if (!id) return global;
    const hit = cache.get(id);
    if (hit) return hit;
    let base = global;
    for (const key of chain(id).reverse()) {
      const own = normalizeReviewOverrides(db.deckSettings[key] ?? null);
      if (own) {
        const reset = own.fsrsVersion !== undefined && own.fsrsVersion !== base.fsrsVersion;
        base = { ...base, fsrsWeights: reset ? [] : base.fsrsWeights, ...own };
      }
      cache.set(key, base);
    }
    return base;
  }
  function config(id: string) {
    const deck = decks.get(id);
    if (!deck) throw Error('牌组不存在或已删除。');
    const path = chain(id);
    const from = path.slice(1).find(key => Object.keys(db.deckSettings[key] || {}).length);
    return {
      zone: 'review', id, name: deck.title, path: path.reverse().map(key => decks.get(key)!.title).join(' / '),
      inherited: resolve(deck.parentId), effective: resolve(id), overrides: db.deckSettings[id] ?? null,
      inheritedFrom: from ? decks.get(from)!.title : '全局默认',
    };
  }
  return { settings, resolve, config, chain };
}

// 只在保存时检查本次写入。父组切换模型或恢复继承时，检查实际跟随该模型的后代。
// 历史快照不在加载时改写，显式指定模型的子树及不相关牌组不受影响。
export function checkDeckWeights(db: OfflineDbState, config: ReturnType<ReturnType<typeof reviewProfiles>['config']>) {
  const version = config.effective.fsrsVersion;
  if (version !== 'FSRS-6' && version !== 'FSRS-7') throw Error('FSRS 模型版本无效。');
  function check(weights: number[] | undefined) {
    if (weights === undefined) return;
    if (!Array.isArray(weights) || !isCompatibleFsrsPair(version, weights) || !Array.from(weights).every(Number.isFinite))
      throw Error('FSRS 参数无效。');
  }
  check(config.overrides?.fsrsWeights);
  const previous = db.deckSettings[config.id]?.fsrsVersion ?? config.inherited.fsrsVersion;
  if (previous === version) return;
  const children = new Map<string, string[]>();
  for (const deck of db.decks) {
    if (!deck.parentId || db.deckSettings[deck.id]?.fsrsVersion !== undefined) continue;
    const ids = children.get(deck.parentId) ?? [];
    ids.push(deck.id);
    children.set(deck.parentId, ids);
  }
  const affected = new Set([config.id]);
  for (const parent of affected) {
    for (const child of children.get(parent) ?? []) {
      check(db.deckSettings[child]?.fsrsWeights);
      affected.add(child);
    }
  }
}

export function reviewDeckIds(db: OfflineDbState): ReadonlyMap<string, StoredCard['deckId']> {
  return new Map(db.cards.map(c => [c.id, c.deckId]));
}

// 日志以评价前的阶段计费。旧版未记录阶段的日志保留原样，不从当前卡态反推。
export function reviewQueue(db: OfflineDbState, now: number, scope: Set<string> | null, due: StoredCard[], ids = reviewDeckIds(db)) {
  const { settings, resolve, chain } = reviewProfiles(db);
  const start = dayStartMs(now, settings.dayStartHour);
  const extra = settings.todayExtraDay === start;
  const slots = new Map<string | null, { fresh: number; review: number }>();
  function slot(id: string | null) {
    let remaining = slots.get(id);
    if (!remaining) {
      const profile = resolve(id);
      remaining = {
        fresh: (profile.newPerDay ?? Infinity) + (extra ? settings.todayExtraNew : 0),
        review: (profile.reviewPerDay ?? Infinity) + (extra ? settings.todayExtraReview : 0),
      };
      slots.set(id, remaining);
    }
    return remaining;
  }
  for (const log of db.logs) {
    if (log.reviewedAt < start || log.undoneAt != null || !ids.has(log.nodeId)) continue;
    const fresh = log.beforeStage === 0;
    if (!fresh && log.beforeStage !== 2 && log.beforeDayLearning !== 1) continue;
    for (const id of [null, ...chain(ids.get(log.nodeId)!)]) {
      if (fresh) slot(id).fresh--;
      if (!fresh || !settings.newCardsIgnoreReviewLimit) slot(id).review--;
    }
  }
  const rank = (stage: number) => stage === 0 ? 2 : stage === 2 ? 1 : 0;
  const learning: StoredCard[] = [], review: StoredCard[] = [], fresh: StoredCard[] = [];
  for (const card of due.sort((a, b) => rank(a.stage) - rank(b.stage) || a.dueAt - b.dueAt || (a.id < b.id ? -1 : a.id === b.id ? 0 : 1))) {
    if (card.stage === 0 || card.stage === 2 || card.state?.dayLearning === 1) {
      const levels = chain(card.deckId).map(slot);
      if (!scope || !levels.length) levels.push(slot(null));
      const isNew = card.stage === 0;
      if (levels.some(s => (isNew && s.fresh <= 0) || ((!isNew || !settings.newCardsIgnoreReviewLimit) && s.review <= 0))) continue;
      for (const s of levels) {
        if (isNew) s.fresh--;
        if (!isNew || !settings.newCardsIgnoreReviewLimit) s.review--;
      }
    }
    (card.stage === 0 ? fresh : card.stage === 2 ? review : learning).push(card);
  }
  if (settings.newReviewOrder === 'newFirst') return [...learning, ...fresh, ...review];
  if (settings.newReviewOrder === 'reviewFirst') return [...learning, ...review, ...fresh];
  const ratio = (review.length + 1) / (fresh.length + 1);
  for (let i = 0, j = 0; i < review.length || j < fresh.length;) {
    if (j < fresh.length && (i >= review.length || (j + 1) * ratio < i + 1)) learning.push(fresh[j++]);
    else learning.push(review[i++]);
  }
  return learning;
}

export function gradePlan(db: OfflineDbState, card: StoredCard, scheduler: FsrsScheduler, now: number) {
  const { settings, resolve } = reviewProfiles(db);
  const profile = resolve(card.deckId);
  const algorithmVersion = 'ts-fsrs/6.0.0:' + profile.fsrsVersion;
  if (card.stage !== 0 && card.state?.dueAt == null) throw Error('已评价卡片缺少原复习排程。');
  const stateJson = JSON.stringify(card.state?.dueAt != null ? card.state : { ...scheduler.newCard({ now: new Date(now) }), cardId: card.id });
  const hour = settings.dayStartHour;
  const loads = new Map<number, number>();
  const related: number[] = [];
  let counted = false;
  function interval(id: string, raw: number, min: number, max: number, reps: number) {
    const [low, high] = constrainedFuzzBounds(raw, min, max);
    if (!settings.loadBalance || high <= low) return defaultReviewIntervalDays(id, raw, min, max, reps, settings.reviewFuzz);
    if (!counted) {
      const key = profileKey(profile);
      const peers = new Set(db.relations.flatMap(r => r.parentId === id ? [r.childId] : r.childId === id ? [r.parentId] : []));
      for (const c of db.cards) {
        if (!c.enabled || c.kind !== 'cloze' || c.stage !== 2 || c.reviewEligible === false || c.tags.includes('hold')) continue;
        const day = studyDayInterval(now, c.dueAt, hour);
        if (profileKey(resolve(c.deckId)) === key) loads.set(day, (loads.get(day) || 0) + 1);
        if (peers.has(c.id) && day >= 0) related.push(day);
      }
      counted = true;
    }
    const ideal = Math.min(max, Math.max(min, Math.round(raw)));
    return balancedReviewDay({
      nodeId: id, easyDays: profile.easyDays, lower: low, upper: high, baseNow: now, hour, reps, ideal,
      excludedDay: null, batchSize: 0, loadAt: day => loads.get(day) ?? 0,
      relatedOffsets: related.filter(day => day >= low - 5 && day <= high + 5),
    });
  }
  const grade = (rating: 1 | 2 | 3 | 4, repeatState?: string) => calculateSingleGrade({
    repeatState,
    node: { id: card.id }, reviewDeckId: card.deckId, algorithmVersion, stateJson,
    beforeLearningStep: card.state?.learningStep || 0, rating, now, settings, profile, scheduler,
    reviewIntervalDays: (node, _deck, raw, min, max, _now, reps) => interval(node.id, raw, min, max, reps),
  }).scheduled;
  return { grade, algorithmVersion };
}
