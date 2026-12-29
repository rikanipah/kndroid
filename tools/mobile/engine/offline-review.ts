/** 为离线牌组解析逐字段继承、当日配额和 FSRS 复习的实际落日。 */
import { FSRS6_DEFAULT_WEIGHTS, migrateFSRS6Parameters } from 'ts-fsrs/models/fsrs-6';
import { fsrs6Float32ForgettingCurve } from '../src/core/fsrs6-f32';
import { assembleReviewPriorityQueue } from '../src/core/priority-queue';
import { isCompatibleFsrsPair, normalizeReviewOverrides, normalizeSettings, reviewSettings, type ReviewSettings } from '../src/core/settings';
import {
  createStudyDayLocator,
  dayStartMs,
  offsetStudyDayStart,
  scheduledIntervalDaysBatch,
  studyDayIndex,
  studyDayInterval,
} from '../src/core/study-day';
import { balancedReviewDay, constrainedFuzzBounds } from '../src/core/study-fuzz';
import {
  relativeOverdueRate,
  reviewStateInterval,
  type ReviewIntervalStateLike,
  type ThreeLayerInterval,
} from '../src/core/study-interval';
import { profileKey } from '../src/folders/decks';
import { calculateSingleGrade, defaultReviewIntervalDays, type FsrsScheduler } from '../src/study/deck-scheduler/fsrs-adapter';
import type { OfflineDbState, StoredCard } from './offline-engine-entry';


const idCmp = (a: string, b: string) => (a < b ? -1 : a > b ? 1 : 0);

function interleave<T>(review: T[], fresh: T[]): T[] {
  const result: T[] = [];
  if (!fresh.length) return [...review];
  if (!review.length) return [...fresh];
  const ratio = (review.length + 1) / (fresh.length + 1);
  let i = 0;
  let j = 0;
  while (i < review.length || j < fresh.length) {
    if (j >= fresh.length) {
      result.push(review[i++]);
      continue;
    }
    if (i >= review.length) {
      result.push(fresh[j++]);
      continue;
    }
    if ((j + 1) * ratio < i + 1) result.push(fresh[j++]);
    else result.push(review[i++]);
  }
  return result;
}

function parseTimestampMs(raw: unknown): number | undefined {
  if (raw instanceof Date) {
    const ms = raw.getTime();
    return Number.isFinite(ms) ? ms : undefined;
  }
  if (typeof raw === 'number') return Number.isFinite(raw) ? raw : undefined;
  if (typeof raw === 'string' && raw) {
    const ms = Date.parse(raw);
    if (Number.isFinite(ms)) return ms;
  }
  return undefined;
}

export type ReviewProfileSource = Pick<OfflineDbState, 'settings' | 'decks' | 'deckSettings'>;

export type ReviewLoadWindowQuery = (
  nodeId: string,
  fromMs: number,
  toMs: number,
) => { counts: Array<{ deckId: string; dueAt: number; count: number }>; relatedDueAts: number[] };

export function reviewProfiles(db: ReviewProfileSource) {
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
  if (version !== 'FSRS-6') throw Error('FSRS 模型版本无效。');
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

function orderCandidates(
  db: OfflineDbState,
  profiles: ReturnType<typeof reviewProfiles>,
  limited: readonly StoredCard[],
  now: number,
): StoredCard[] {
  if (!limited.length) return [];
  const { settings, resolve, chain } = profiles;
  const deckMap = new Map(db.decks.map(d => [d.id, d]));
  const cardMap = new Map(limited.map(card => [card.id, card]));
  const w20Cache = new Map<string, number>();
  const w20For = (deckId: string): number => {
    const hit = w20Cache.get(deckId);
    if (hit !== undefined) return hit;
    const profile = resolve(deckId);
    const w = profile.fsrsWeights;
    const weights =
      w.length === 17 || w.length === 19 || w.length === 21
        ? migrateFSRS6Parameters(w)
        : FSRS6_DEFAULT_WEIGHTS;
    const value = weights[20];
    w20Cache.set(deckId, value);
    return value;
  };

  const retrievabilityOf = new Map<string, number>();
  const lastReviewOf = new Map<string, number>();
  const todayStart = dayStartMs(now, settings.dayStartHour);
  const dayLocator = createStudyDayLocator(todayStart, settings.dayStartHour);
  const lastBuckets: number[] = [];
  for (const card of limited) {
    if (card.stage === 0 || card.stage === 1 || card.stage === 3) continue;
    const lastMs = card.state?.lastReviewAt ? parseTimestampMs(card.state.lastReviewAt) : undefined;
    if (lastMs !== undefined) {
      lastReviewOf.set(card.id, lastMs);
      lastBuckets.push(Math.floor(lastMs / 900000));
    }
  }
  if (lastBuckets.length) dayLocator.preloadBuckets(lastBuckets);
  const ordered = assembleReviewPriorityQueue(
    limited.map(card => {
      const id = card.id;
      const deckId = String(card.deckId ?? '');
      const deckPath = chain(deckId).reverse();
      const pathIds = deckPath.length ? [...deckPath, id] : deckId ? [deckId, id] : [id];
      if (card.stage === 0) return { id, pathIds, priority: 5 as const, retrievability: 1 };
      if (card.stage === 1 || card.stage === 3) return { id, pathIds, priority: 5 as const, retrievability: -1 };
      const lastMs = lastReviewOf.get(id);
      const elapsed = lastMs !== undefined ? Math.max(0, -dayLocator.dayOffset(lastMs)) : 0;
      const stability = Number(card.state?.stability ?? 0);
      const retrievability =
        stability > 0 && Number.isFinite(stability)
          ? fsrs6Float32ForgettingCurve(stability, elapsed, w20For(deckId))
          : 0;
      retrievabilityOf.set(id, retrievability);
      return { id, pathIds, priority: 5 as const, retrievability };
    }),
    { disperse: settings.directoryDispersion !== false },
  ).map(entry => entry.id);

  const stages = new Map(limited.map(card => [card.id, Number(card.stage)]));
  const dueAt = new Map(limited.map(card => [card.id, Number(card.dueAt ?? 0)]));
  const groups: { learning: string[]; review: string[]; fresh: string[] } = { learning: [], review: [], fresh: [] };

  const dayLearning = new Map(limited.map(card => [card.id, Number(card.state?.dayLearning || 0)]));
  const interdayIds: string[] = [];
  for (const id of ordered) {
    const stage = stages.get(id);
    const interday = (stage === 1 || stage === 3) && dayLearning.get(id) === 1;
    if (interday) interdayIds.push(id);
    (stage === 0 ? groups.fresh : stage === 2 || interday ? groups.review : groups.learning).push(id);
  }

  const folders = new Map(limited.map(card => [card.id, String(card.deckId ?? '')]));
  const dayIndex = studyDayIndex(now, settings.dayStartHour);
  const stableHash = (value: string) => {
    let hash = 2166136261 ^ dayIndex;
    for (let i = 0; i < value.length; i++) {
      hash ^= value.charCodeAt(i);
      hash = Math.imul(hash, 16777619) >>> 0;
    }
    return hash;
  };
  const folderPath = (deckId: string) => {
    const parts: string[] = [];
    let cursor: string | null | undefined = deckId;
    for (let guard = 0; cursor && guard < 32; guard++) {
      const deck = deckMap.get(cursor);
      if (!deck) break;
      parts.unshift(deck.title);
      cursor = deck.parentId;
    }
    return parts.join('/');
  };
  const pathOf = (id: string) => folderPath(folders.get(id) || '');
  const createdAt = new Map(
    limited.map(card => {
      const raw = (card as { createdAt?: unknown }).createdAt;
      const ms = typeof raw === 'number' ? raw : typeof raw === 'string' && raw ? Date.parse(raw) : 0;
      return [card.id, Number.isFinite(ms) ? ms : 0];
    }),
  );

  const gather = settings.newCardGatherOrder || 'position';
  if (gather === 'deck' || gather === 'deckThenRandom') {
    const base = (a: string, b: string) => pathOf(a).localeCompare(pathOf(b));
    groups.fresh.sort(
      gather === 'deck'
        ? (a, b) => base(a, b) || idCmp(a, b)
        : (a, b) => base(a, b) || stableHash(a) - stableHash(b),
    );
  } else if (gather === 'lowest') {
    groups.fresh.sort((a, b) => (Number(createdAt.get(a)) || 0) - (Number(createdAt.get(b)) || 0) || idCmp(a, b));
  } else if (gather === 'highest') {
    groups.fresh.sort((a, b) => -(Number(createdAt.get(a)) || 0) + (Number(createdAt.get(b)) || 0) || idCmp(a, b));
  } else if (gather === 'random' || settings.newOrder === 'random') {
    groups.fresh.sort((a, b) => stableHash(a) - stableHash(b));
  }

  const intervalValues = scheduledIntervalDaysBatch(
    limited.map(card => {
      const state = card.state;
      const lastMs = state?.lastReviewAt ? parseTimestampMs(state.lastReviewAt) : undefined;
      const stateDueMs = state?.dueAt ? parseTimestampMs(state.dueAt) : undefined;
      const finalDays =
        state?.finalIntervalDays === null || state?.finalIntervalDays === undefined
          ? undefined
          : Number(state.finalIntervalDays);
      return {
        state: {
          finalIntervalDays: finalDays,
          dueAt: stateDueMs ?? null,
          scheduledDays: Number(state?.scheduledDays || 0),
          state: Number(card.stage),
          dayLearning: Number(state?.dayLearning || 0),
          lastReviewAt: lastMs ?? null,
        },
        queueDueAt: Number(card.dueAt ?? 0),
      };
    }),
    settings.dayStartHour,
  );
  const intervalDays = new Map<string, number>();
  for (let i = 0; i < limited.length; i++) intervalDays.set(limited[i]!.id, intervalValues[i] ?? 0);

  const reviewIntervals = new Map<string, ThreeLayerInterval>();
  for (const card of limited) {
    if (Number(card.stage) !== 2) continue;
    const id = card.id;
    const profile = resolve(card.deckId ?? '');
    const maximumDays = Math.max(1, Math.round(Number(profile.maximumInterval) || 36500));
    const parsedState =
      card.state && typeof card.state === 'object' ? (card.state as ReviewIntervalStateLike) : undefined;
    const interval = reviewStateInterval(
      parsedState,
      Number(card.dueAt ?? 0),
      settings.dayStartHour,
      maximumDays,
      lastReviewOf.get(id),
    );
    if (interval) reviewIntervals.set(id, interval);
  }

  const relativeOverdue = (id: string) => {
    const layers = reviewIntervals.get(id);
    if (layers) return relativeOverdueRate(now, layers, settings.dayStartHour);
    const days = intervalDays.get(id) || 0;
    if (days <= 0) return Number.POSITIVE_INFINITY;
    const last = lastReviewOf.get(id);
    const elapsed =
      last !== undefined ? Math.max(0, studyDayInterval(last, now, settings.dayStartHour)) : studyDayInterval(dueAt.get(id) || now, now, settings.dayStartHour) + days;
    return elapsed / days;
  };
  const easeOf = new Map(limited.map(card => [card.id, Number(card.state?.difficulty ?? 0)]));
  const tie = (a: string, b: string) => stableHash(a) - stableHash(b);
  switch (settings.reviewOrder) {
    case 'relative':
      groups.review.sort((a, b) => relativeOverdue(b) - relativeOverdue(a) || tie(a, b));
      break;
    case 'intervals':
      groups.review.sort((a, b) => (intervalDays.get(a) || 0) - (intervalDays.get(b) || 0) || tie(a, b));
      break;
    case 'intervalsDesc':
      groups.review.sort((a, b) => (intervalDays.get(b) || 0) - (intervalDays.get(a) || 0) || tie(a, b));
      break;
    case 'ease':
      groups.review.sort((a, b) => (easeOf.get(b) || 0) - (easeOf.get(a) || 0) || tie(a, b));
      break;
    case 'easeDesc':
      groups.review.sort((a, b) => (easeOf.get(a) || 0) - (easeOf.get(b) || 0) || tie(a, b));
      break;
    case 'retrievability':
      groups.review.sort((a, b) => (retrievabilityOf.get(a) || 0) - (retrievabilityOf.get(b) || 0) || tie(a, b));
      break;
    case 'retrievabilityDesc':
      groups.review.sort((a, b) => (retrievabilityOf.get(b) || 0) - (retrievabilityOf.get(a) || 0) || tie(a, b));
      break;
    case 'due':
      groups.review.sort((a, b) => (dueAt.get(a) || 0) - (dueAt.get(b) || 0) || tie(a, b));
      break;
    case 'dueThenDeck':
      groups.review.sort(
        (a, b) => (dueAt.get(a) || 0) - (dueAt.get(b) || 0) || pathOf(a).localeCompare(pathOf(b)) || tie(a, b),
      );
      break;
    case 'deckThenDue':
      groups.review.sort(
        (a, b) => pathOf(a).localeCompare(pathOf(b)) || (dueAt.get(a) || 0) - (dueAt.get(b) || 0) || tie(a, b),
      );
      break;
    case 'added':
      groups.review.sort((a, b) => (createdAt.get(a) || 0) - (createdAt.get(b) || 0) || tie(a, b));
      break;
    case 'addedDesc':
      groups.review.sort((a, b) => (createdAt.get(b) || 0) - (createdAt.get(a) || 0) || tie(a, b));
      break;
    case 'random':
      groups.review.sort(tie);
      break;
    default:
      break;
  }
  if (interdayIds.length) {
    const mix = settings.interdayLearningMix || 'mixed';
    const interdaySet = new Set(interdayIds);
    const reviews = groups.review.filter(id => !interdaySet.has(id));
    if (mix === 'before') groups.review = [...interdayIds, ...reviews];
    else if (mix === 'after') groups.review = [...reviews, ...interdayIds];
    else groups.review = interleave(reviews, interdayIds);
  }
  const order = settings.newReviewOrder || 'mixed';
  const arranged =
    order === 'newFirst'
      ? [...groups.learning, ...groups.fresh, ...groups.review]
      : order === 'reviewFirst'
        ? [...groups.learning, ...groups.review, ...groups.fresh]
        : [...groups.learning, ...interleave(groups.review, groups.fresh)];
  return arranged.map(id => cardMap.get(id)!);
}

// 日志以评价前的阶段计费。旧版未记录阶段的日志保留原样，不从当前卡态反推。
export function deckW20(profiles: ReturnType<typeof reviewProfiles>, deckId: string | null): number {
  const w = profiles.resolve(deckId).fsrsWeights;
  const weights = w.length === 17 || w.length === 19 || w.length === 21 ? migrateFSRS6Parameters(w) : FSRS6_DEFAULT_WEIGHTS;
  return weights[20];
}

export function reviewQueue(db: OfflineDbState, now: number, scope: Set<string> | null, due: StoredCard[], ids = reviewDeckIds(db)) {
  const profiles = reviewProfiles(db);
  const { settings, resolve, chain } = profiles;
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
    if (log.shortTermRepeat || log.reviewedAt < start || log.undoneAt != null || !ids.has(log.nodeId)) continue;
    const fresh = log.beforeStage === 0;
    if (!fresh && log.beforeStage !== 2 && log.beforeDayLearning !== 1) continue;
    for (const id of [null, ...chain(ids.get(log.nodeId)!)]) {
      if (fresh) slot(id).fresh--;
      if (!fresh || !settings.newCardsIgnoreReviewLimit) slot(id).review--;
    }
  }
  const candidates = [...due];
  const accepted: StoredCard[] = [];
  const byDueAndId = (a: StoredCard, b: StoredCard) => (a.dueAt ?? 0) - (b.dueAt ?? 0) || idCmp(a.id, b.id);
  const stagePasses: ReadonlyArray<readonly number[]> = [[1, 3], [2], [0]];
  for (const stages of stagePasses) {
    const bucket = candidates.filter(card => stages.includes(card.stage)).sort(byDueAndId);
    for (const card of bucket) {
      const interday = (card.stage === 1 || card.stage === 3) && Number(card.state?.dayLearning || 0) === 1;
      if (card.stage === 0 || card.stage === 2 || interday) {
        const levels = chain(card.deckId).map(slot);
        if (!scope || !levels.length) levels.push(slot(null));
        const isNew = card.stage === 0;
        if (levels.some(s => (isNew && s.fresh <= 0) || ((!isNew || !settings.newCardsIgnoreReviewLimit) && s.review <= 0))) continue;
        for (const s of levels) {
          if (isNew) s.fresh--;
          if (!isNew || !settings.newCardsIgnoreReviewLimit) s.review--;
          if (!isNew && !settings.newCardsIgnoreReviewLimit) s.fresh = Math.min(s.fresh, s.review);
        }
      }
      accepted.push(card);
    }
  }
  const dueNow: StoredCard[] = [];
  const learnAhead: StoredCard[] = [];
  for (const card of accepted) {
    if ((card.dueAt ?? 0) <= now) dueNow.push(card);
    else learnAhead.push(card);
  }
  learnAhead.sort(
    (a, b) =>
      (Number(a.state?.reps ?? 0) === 0 ? 1 : 0) - (Number(b.state?.reps ?? 0) === 0 ? 1 : 0) ||
      (a.dueAt ?? 0) - (b.dueAt ?? 0) ||
      Number(a.state?.learningStep ?? 0) - Number(b.state?.learningStep ?? 0) ||
      idCmp(a.id, b.id),
  );
  return [...orderCandidates(db, profiles, dueNow, now), ...learnAhead];
}

export function gradePlan(
  db: OfflineDbState | ReviewProfileSource,
  card: StoredCard,
  scheduler: FsrsScheduler,
  now: number,
  queryLoadWindow?: ReviewLoadWindowQuery,
) {
  const { settings, resolve } = reviewProfiles(db);
  const profile = resolve(card.deckId);
  const algorithmVersion = 'ts-fsrs/6.0.0:' + profile.fsrsVersion;
  if (card.stage !== 0 && card.state?.dueAt == null) throw Error('已评价卡片缺少原复习排程。');
  const stateJson = JSON.stringify(card.state?.dueAt != null ? card.state : { ...scheduler.newCard({ now: new Date(now) }), cardId: card.id });
  const hour = settings.dayStartHour;
  const loads = new Map<number, number>();
  const related: number[] = [];
  let counted = false;
  const windowCache = new Map<string, { loads: Map<number, number>; related: number[] }>();
  function interval(id: string, raw: number, min: number, max: number, reps: number) {
    const [low, high] = constrainedFuzzBounds(raw, min, max);
    if (!settings.loadBalance || high <= low) return defaultReviewIntervalDays(id, raw, min, max, reps, settings.reviewFuzz);
    const ideal = Math.min(max, Math.max(min, Math.round(raw)));
    if (queryLoadWindow) {
      const cacheKey = `${low}:${high}`;
      let hit = windowCache.get(cacheKey);
      if (!hit) {
        const key = profileKey(profile);
        const fromMs = offsetStudyDayStart(now, hour, Math.max(0, low));
        const toMs = offsetStudyDayStart(now, hour, high + 1);
        const res = queryLoadWindow(id, fromMs, toMs);
        const locator = createStudyDayLocator(dayStartMs(now, hour), hour);
        const buckets: number[] = [];
        for (const row of res.counts || []) buckets.push(Math.floor(row.dueAt / 900000));
        for (const relDue of res.relatedDueAts || []) buckets.push(Math.floor(relDue / 900000));
        if (buckets.length) locator.preloadBuckets(buckets);
        const winLoads = new Map<number, number>();
        for (const row of res.counts || []) {
          if (profileKey(resolve(row.deckId)) !== key) continue;
          const day = locator.dayOffset(row.dueAt);
          winLoads.set(day, (winLoads.get(day) || 0) + Number(row.count || 0));
        }
        const winRelated: number[] = [];
        for (const relDue of res.relatedDueAts || []) {
          const day = locator.dayOffset(relDue);
          if (day >= 0) winRelated.push(day);
        }
        hit = { loads: winLoads, related: winRelated };
        windowCache.set(cacheKey, hit);
      }
      return balancedReviewDay({
        nodeId: id, easyDays: profile.easyDays, lower: low, upper: high, baseNow: now, hour, reps, ideal,
        excludedDay: null, batchSize: 0, loadAt: day => hit!.loads.get(day) ?? 0,
        relatedOffsets: hit.related.filter(day => day >= low - 5 && day <= high + 5),
      });
    }
    if (!counted) {
      const fullDb = db as OfflineDbState;
      const key = profileKey(profile);
      const peers = new Set(fullDb.relations.flatMap(r => r.parentId === id ? [r.childId] : r.childId === id ? [r.parentId] : []));
      for (const p of fullDb.prerequisites ?? []) {
        if (p.dependentId === id) peers.add(p.prerequisiteId);
        if (p.prerequisiteId === id) peers.add(p.dependentId);
      }
      const parent = fullDb.cards.find(c => c.id === id)?.parentId;
      if (parent) peers.add(parent);
      const locator = createStudyDayLocator(dayStartMs(now, hour), hour);
      const eligibleCards: StoredCard[] = [];
      const buckets: number[] = [];
      for (const c of fullDb.cards) {
        if (!c.enabled || c.kind !== 'cloze' || c.stage !== 2 || c.reviewEligible === false || c.tags.includes('hold')) continue;
        eligibleCards.push(c);
        buckets.push(Math.floor(c.dueAt / 900000));
      }
      if (buckets.length) locator.preloadBuckets(buckets);
      for (const c of eligibleCards) {
        const day = locator.dayOffset(c.dueAt);
        if (profileKey(resolve(c.deckId)) === key) loads.set(day, (loads.get(day) || 0) + 1);
        if ((peers.has(c.id) || c.parentId === id) && day >= 0) related.push(day);
      }
      counted = true;
    }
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
