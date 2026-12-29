/** FSRS-6 专用离线排程重排预览、最低保留率估算与 30 天工作量模拟（严格限定 FSRS-6）。 */
import { Rating } from 'ts-fsrs';
import { DEFAULT_REVIEW_DECK_ID } from '../src/core/models';
import { isCompatibleFsrsPair, type ReviewSettings } from '../src/core/settings';
import { dayStartMs, offsetStudyDayStart, studyDayInterval } from '../src/core/study-day';
import { balancedReviewDay } from '../src/core/study-fuzz';
import { algorithmStateFields } from '../src/core/study-interval';
import { knownReviewAlgorithm, learnedDates, validLearnedMemory } from '../src/core/memory-gap';
import { profileKey } from '../src/folders/decks';
import {
  calculateSingleGrade,
  defaultReviewIntervalDays,
  type ExtendedSchedulerCard,
  type FsrsScheduler,
} from '../src/study/deck-scheduler/fsrs-adapter';
import { constrainedFuzzBounds } from '../src/study/deck-scheduler/fuzz';
import { reviewProfiles } from './offline-review';
import type { OfflineDbState, StoredCard } from './offline-engine-entry';

export type RescheduleSkipReason = 'history-gap' | 'missing-fast' | 'invalid-state' | 'invalid-interval';

export type ReschedulePreviewRow = Readonly<
  { id: string; deckId: string } & (
    | { kind: 'planned'; beforeDueAt: number; afterDueAt: number }
    | { kind: 'skipped'; reason: RescheduleSkipReason }
  )
>;

export interface RescheduleCounts {
  participating: number;
  earlier: number;
  later: number;
  unchanged: number;
  newlyDue: number;
  skipped: number;
  reasons: Record<RescheduleSkipReason, number>;
}

export interface RescheduleSummary {
  deckCount: number;
  total: RescheduleCounts;
  decks: Array<{ deckId: string } & RescheduleCounts>;
}

export interface RescheduleCardChange {
  id: string;
  deckId: string;
  due: number;
  state: Record<string, unknown>;
}

function emptyRescheduleCounts(): RescheduleCounts {
  return {
    participating: 0,
    earlier: 0,
    later: 0,
    unchanged: 0,
    newlyDue: 0,
    skipped: 0,
    reasons: {
      'history-gap': 0,
      'missing-fast': 0,
      'invalid-state': 0,
      'invalid-interval': 0,
    },
  };
}

function summarizeRescheduleRows(
  rows: readonly ReschedulePreviewRow[],
  now: number,
  dayStartHour: number,
  includedDeckIds: readonly string[] = [],
): RescheduleSummary {
  const today = dayStartMs(now, dayStartHour);
  const total = emptyRescheduleCounts();
  const seen = new Set<string>();
  const decks = new Map<string, RescheduleCounts>();
  const group = (deckId: string) => {
    let counts = decks.get(deckId);
    if (!counts) {
      counts = emptyRescheduleCounts();
      decks.set(deckId, counts);
    }
    return counts;
  };
  for (const id of includedDeckIds) {
    if (typeof id === 'string' && id.trim()) group(id);
  }
  for (const row of rows) {
    if (seen.has(row.id)) continue;
    seen.add(row.id);
    const counts = group(row.deckId);
    if (row.kind === 'skipped') {
      counts.skipped++;
      total.skipped++;
      counts.reasons[row.reason]++;
      total.reasons[row.reason]++;
      continue;
    }
    const before = dayStartMs(row.beforeDueAt, dayStartHour);
    const after = dayStartMs(row.afterDueAt, dayStartHour);
    const direction = before < after ? 'later' : before > after ? 'earlier' : 'unchanged';
    total.participating++;
    counts.participating++;
    total[direction]++;
    counts[direction]++;
    if (before > today && after <= today) {
      total.newlyDue++;
      counts.newlyDue++;
    }
  }
  return {
    deckCount: decks.size,
    total,
    decks: Array.from(decks.keys())
      .sort()
      .map((deckId) => ({ deckId, ...decks.get(deckId)! })),
  };
}

function nextIntervalFsrs6(
  scheduler: FsrsScheduler | null | undefined,
  state: Record<string, unknown>,
  stability: number,
  desiredRetention: number,
): number {
  const model = (scheduler as { model?: { nextInterval?: (input: unknown, retention: number) => number } } | undefined)
    ?.model;
  if (!model || typeof model.nextInterval !== 'function') return 0;
  for (const input of [stability, state]) {
    try {
      const value = model.nextInterval(input, desiredRetention);
      if (Number.isFinite(value) && value > 0) return value;
    } catch {
      // 尝试回退形态
    }
  }
  return 0;
}

function yieldMacrotask(): Promise<void> {
  if (typeof setTimeout === 'function') {
    return new Promise<void>((resolve) => setTimeout(resolve, 0));
  }
  return Promise.resolve();
}

/** FSRS-6 专用改参重排规划：仅计算计划与差异，不修改任何数据库状态。 */
export async function planRescheduleFsrs6(
  _db: OfflineDbState,
  nextDb: OfflineDbState,
  scopeDeckIds: Set<string> | null,
  schedulerForProfile: (profile: ReviewSettings) => Promise<FsrsScheduler>,
  now: number,
): Promise<{ summary: RescheduleSummary; changes: RescheduleCardChange[] }> {
  const profiles = reviewProfiles(nextDb);
  const { settings } = profiles;
  const dayStartHour = settings.dayStartHour;
  const rows: ReschedulePreviewRow[] = [];
  const changes: RescheduleCardChange[] = [];
  const schedulers = new Map<string, Promise<FsrsScheduler>>();

  const getScheduler = (profile: ReviewSettings) => {
    const key = JSON.stringify(profile);
    let cached = schedulers.get(key);
    if (!cached) {
      cached = schedulerForProfile(profile);
      schedulers.set(key, cached);
    }
    return cached;
  };

  const candidates = nextDb.cards.filter(
    (c) =>
      c.kind === 'cloze' &&
      c.enabled &&
      c.stage === 2 &&
      !c.tags.includes('hold') &&
      c.reviewEligible !== false &&
      (!scopeDeckIds || scopeDeckIds.has(c.deckId || DEFAULT_REVIEW_DECK_ID)),
  );

  for (const c of candidates) {
    const deckId = c.deckId || DEFAULT_REVIEW_DECK_ID;
    const profile = profiles.resolve(deckId);
    // 严格仅支持 FSRS-6，遇到非 FSRS-6 牌组直接跳过，绝不运行 FSRS-7。
    if (profile.fsrsVersion !== 'FSRS-6') {
      rows.push({ id: c.id, deckId, kind: 'skipped', reason: 'invalid-state' });
      continue;
    }
    const alg = c.algorithmVersion ?? 'ts-fsrs/6.0.0:FSRS-6';
    if (!knownReviewAlgorithm(alg) || !alg.endsWith(':FSRS-6')) {
      rows.push({ id: c.id, deckId, kind: 'skipped', reason: 'invalid-state' });
      continue;
    }
    if (!c.state || typeof c.state !== 'object' || Array.isArray(c.state)) {
      rows.push({ id: c.id, deckId, kind: 'skipped', reason: 'invalid-state' });
      continue;
    }
    const dates = learnedDates(c.state);
    const stability = Number(c.state.stability);
    if (!dates || !Number.isFinite(stability) || stability <= 0 || !Number.isFinite(Number(c.dueAt))) {
      rows.push({ id: c.id, deckId, kind: 'skipped', reason: 'invalid-state' });
      continue;
    }
    if (!isCompatibleFsrsPair('FSRS-6', profile.fsrsWeights) || !profile.fsrsWeights.every(Number.isFinite)) {
      rows.push({ id: c.id, deckId, kind: 'skipped', reason: 'invalid-interval' });
      continue;
    }

    let scheduler: FsrsScheduler;
    try {
      scheduler = await getScheduler(profile);
    } catch {
      rows.push({ id: c.id, deckId, kind: 'skipped', reason: 'invalid-interval' });
      continue;
    }

    const algorithmIntervalDays = nextIntervalFsrs6(scheduler, c.state, stability, profile.desiredRetention);
    if (!Number.isFinite(algorithmIntervalDays) || algorithmIntervalDays <= 0) {
      rows.push({ id: c.id, deckId, kind: 'skipped', reason: 'invalid-interval' });
      continue;
    }

    const maximumDays = Math.max(1, Math.round(Number(profile.maximumInterval) || 36500));
    const actualDays = Math.min(maximumDays, Math.max(1, Math.round(algorithmIntervalDays)));
    const due = offsetStudyDayStart(dates.last, dayStartHour, actualDays);
    const finalIntervalDays = studyDayInterval(dates.last, due, dayStartHour);
    const fields = algorithmStateFields({
      algorithmIntervalDays,
      algorithmDays: actualDays,
      algorithmDueAt: due,
    });

    rows.push({ id: c.id, deckId, kind: 'planned', beforeDueAt: Number(c.dueAt), afterDueAt: due });

    if (
      Number(c.dueAt) !== due ||
      dates.due !== due ||
      c.state.finalIntervalDays !== finalIntervalDays ||
      c.state.algorithmIntervalDays !== algorithmIntervalDays ||
      c.state.algorithmRoundedDays !== actualDays ||
      c.state.algorithmDueAt !== fields.algorithmDueAt
    ) {
      changes.push({
        id: c.id,
        deckId,
        due,
        state: {
          ...c.state,
          dueAt: new Date(due).toISOString(),
          finalIntervalDays,
          ...fields,
        },
      });
    }
  }

  const includedDeckIds = scopeDeckIds ? Array.from(scopeDeckIds) : [];
  const summary = summarizeRescheduleRows(rows, now, dayStartHour, includedDeckIds);
  return { summary, changes };
}

const MIN_RETENTION_HORIZON_DAYS = 365;
const MIN_RETENTION_SAMPLES = 64;

function minRetentionDraw(sample: number, step: number): number {
  let hash = Math.imul(step + 1, 0x9e3779b1);
  hash = Math.imul(hash ^ (hash >>> 16), 0x85ebca6b);
  const slot = (sample * (hash | 1) + (hash >>> 16)) & (MIN_RETENTION_SAMPLES - 1);
  return (slot + 0.5) / MIN_RETENTION_SAMPLES;
}

function minRetentionCostFsrs6(scheduler: FsrsScheduler): number {
  let stored = 0;
  let reviews = 0;
  const at = (day: number) => new Date(Date.UTC(2024, 0, 1 + day, 12));
  for (let n = 0; n < MIN_RETENTION_SAMPLES; n++) {
    const now = at(0);
    let card = scheduler.review({
      card: scheduler.newCard({ now }) as ExtendedSchedulerCard,
      grade: Rating.Good,
      now,
    }).card;
    reviews++;
    for (let day = 0, step = 0; day < MIN_RETENTION_HORIZON_DAYS; step++) {
      const length = Math.min(MIN_RETENTION_HORIZON_DAYS - day, Math.max(1, Math.round(card.scheduledDays)));
      if (!Number.isFinite(length)) throw Error('FSRS 参数无效。');
      let recall = 0;
      for (let i = 1; i <= length; i++) {
        recall = scheduler.model.forgettingCurve(card as ExtendedSchedulerCard, i);
        if (!Number.isFinite(recall) || recall < 0 || recall > 1) throw Error('FSRS 参数无效。');
        stored += recall;
      }
      day += length;
      if (day >= MIN_RETENTION_HORIZON_DAYS) break;
      const grade = minRetentionDraw(n, step) < recall ? Rating.Good : Rating.Again;
      card = scheduler.review({ card: card as ExtendedSchedulerCard, grade, now: at(day) }).card;
      reviews++;
    }
  }
  return (reviews * MIN_RETENTION_HORIZON_DAYS) / stored;
}

/** 实验性最低保留率估算（严格限定 FSRS-6）。 */
export async function estimateMinimumRetentionFsrs6(
  profile: ReviewSettings,
  buildScheduler: (settings: ReviewSettings) => Promise<FsrsScheduler>,
): Promise<{
  version: ReviewSettings['fsrsVersion'];
  horizonDays: number;
  samples: number;
  source: 'custom' | 'default';
  recommendedRetention: number | null;
  minWorkloadIndex: number | null;
  reason?: string;
}> {
  const version = profile.fsrsVersion;
  const weights = profile.fsrsWeights;
  const source: 'custom' | 'default' = weights?.length ? 'custom' : 'default';
  const base = {
    version,
    horizonDays: MIN_RETENTION_HORIZON_DAYS,
    samples: MIN_RETENTION_SAMPLES,
    source,
  };
  const unavailable = (reason: string) => ({
    ...base,
    recommendedRetention: null,
    minWorkloadIndex: null,
    reason,
  });
  // 严格仅支持 FSRS-6
  if (version !== 'FSRS-6') return unavailable('仅支持 FSRS-6 模型估算。');
  if (!Array.isArray(weights) || !isCompatibleFsrsPair('FSRS-6', weights) || !weights.every(Number.isFinite)) {
    return unavailable('FSRS 参数无效。');
  }

  let minWorkloadIndex = Infinity;
  let recommendedRetention = 0;
  try {
    for (let pct = 70; pct <= 97; pct++) {
      const desiredRetention = pct / 100;
      const scheduler = await buildScheduler({
        ...profile,
        fsrsVersion: 'FSRS-6',
        desiredRetention,
        enableShortTerm: false,
      });
      const index = minRetentionCostFsrs6(scheduler);
      if (!Number.isFinite(index) || index <= 0) return unavailable('FSRS 参数无效。');
      if (index < minWorkloadIndex) {
        recommendedRetention = desiredRetention;
        minWorkloadIndex = index;
      }
      await yieldMacrotask();
    }
  } catch {
    return unavailable('FSRS 参数无效。');
  }
  return { ...base, recommendedRetention, minWorkloadIndex };
}

const WORKLOAD_DAYS = 30;
const WORKLOAD_TARGETS = [0.85, 0.9, 0.95] as const;

function sumNums(values: readonly number[]): number {
  let total = 0;
  for (const v of values) total += v;
  return total;
}

function sampleRating(seed: number, ratings: readonly number[]): 1 | 2 | 3 | 4 {
  const count = sumNums(ratings);
  if (!count) return 3;
  const pick = (seed / 4294967296) * count;
  return pick < ratings[0] ? 1 : pick < ratings[0] + ratings[1] ? 2 : pick < count - ratings[3] ? 3 : 4;
}

function addLoadCount(loads: Map<string, Map<number, number>>, key: string, dueAt: number, dayStartHour: number, delta: number) {
  let bucket = loads.get(key);
  if (!bucket) {
    bucket = new Map<number, number>();
    loads.set(key, bucket);
  }
  const day = dayStartMs(dueAt, dayStartHour);
  bucket.set(day, (bucket.get(day) ?? 0) + delta);
}

function cloneLoadMap(source: Map<string, Map<number, number>>): Map<string, Map<number, number>> {
  const out = new Map<string, Map<number, number>>();
  for (const [key, inner] of source.entries()) {
    out.set(key, new Map(inner));
  }
  return out;
}

/** 30 天只读工作量模拟（严格限定 FSRS-6，不修改数据库状态）。 */
export async function simulateWorkloadFsrs6(
  db: OfflineDbState,
  scopeDeckIds: Set<string> | null,
  blockedIds: Set<string>,
  buildScheduler: (settings: ReviewSettings) => Promise<FsrsScheduler>,
  now: number,
) {
  const profiles = reviewProfiles(db);
  const { settings } = profiles;
  const { dayStartHour } = settings;

  // 统计非撤销日志中的评分分布（仅统计 FSRS-6 牌组）
  const cardDeck = new Map<string, string>();
  for (const c of db.cards) {
    cardDeck.set(c.id, c.deckId || DEFAULT_REVIEW_DECK_ID);
  }
  const byDeck = new Map<string, [number, number, number, number]>();
  const modelRatings: [number, number, number, number] = [0, 0, 0, 0];
  for (const log of db.logs) {
    if (!log || log.undoneAt != null) continue;
    const rating = Number(log.rating);
    if (!Number.isInteger(rating) || rating < 1 || rating > 4) continue;
    const deckId = cardDeck.get(log.nodeId);
    if (!deckId) continue;
    if (scopeDeckIds && !scopeDeckIds.has(deckId)) continue;
    if (profiles.resolve(deckId).fsrsVersion !== 'FSRS-6') continue;
    let local = byDeck.get(deckId);
    if (!local) {
      local = [0, 0, 0, 0];
      byDeck.set(deckId, local);
    }
    local[rating - 1] += 1;
    modelRatings[rating - 1] += 1;
  }
  const historyCount = sumNums(modelRatings);

  const eligibleRows = db.cards
    .filter(
      (c) =>
        c.kind === 'cloze' &&
        c.enabled &&
        !c.tags.includes('hold') &&
        c.reviewEligible !== false &&
        !blockedIds.has(c.id) &&
        (!scopeDeckIds || scopeDeckIds.has(c.deckId || DEFAULT_REVIEW_DECK_ID)),
    )
    .sort((a, b) => (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));

  const skipped = { historyGap: 0, missingFast: 0, invalidState: 0, modelError: 0 };
  const sampling = { deck: 0, model: 0, good: 0 };
  let simulated = 0;

  type SimCard = {
    card: StoredCard;
    deckId: string;
    profile: ReviewSettings;
    key: string;
    source: 'deck' | 'model' | 'good';
    ratings: readonly number[];
    visits: number[];
  };

  const simCards: SimCard[] = [];
  const end = offsetStudyDayStart(now, dayStartHour, WORKLOAD_DAYS);
  const keyCache = new Map<string, string>();
  const keyFor = (deckId: string, profile: ReviewSettings) => {
    let hit = keyCache.get(deckId);
    if (!hit) {
      hit = profileKey(profile);
      keyCache.set(deckId, hit);
    }
    return hit;
  };

  for (const c of eligibleRows) {
    const deckId = c.deckId || DEFAULT_REVIEW_DECK_ID;
    const profile = profiles.resolve(deckId);
    // 严格仅支持 FSRS-6，非 FSRS-6 卡片跳过
    if (profile.fsrsVersion !== 'FSRS-6') {
      skipped.modelError += 1;
      continue;
    }
    if (
      !Number.isSafeInteger(profile.maximumInterval) ||
      profile.maximumInterval < 1 ||
      !Array.isArray(profile.fsrsWeights) ||
      !profile.fsrsWeights.every(Number.isFinite) ||
      !isCompatibleFsrsPair('FSRS-6', profile.fsrsWeights)
    ) {
      skipped.modelError += 1;
      continue;
    }
    const alg = c.algorithmVersion ?? 'ts-fsrs/6.0.0:FSRS-6';
    if (!knownReviewAlgorithm(alg) || !alg.endsWith(':FSRS-6')) {
      skipped.invalidState += 1;
      continue;
    }
    const dueMs = Number(c.dueAt ?? 0);
    if (!Number.isFinite(dueMs)) {
      skipped.invalidState += 1;
      continue;
    }
    if (c.stage === 0) {
      const hasState = c.state && typeof c.state === 'object' && Object.keys(c.state).length > 0;
      if (hasState) {
        const reps = Number(c.state.reps ?? 0);
        if (!Number.isSafeInteger(reps) || reps !== 0 || c.state.lastReviewAt != null) {
          skipped.invalidState += 1;
          continue;
        }
      }
    } else if (c.stage === 1 || c.stage === 2 || c.stage === 3) {
      if (!c.state || typeof c.state !== 'object' || !learnedDates(c.state) || !validLearnedMemory(c.state)) {
        skipped.invalidState += 1;
        continue;
      }
    } else {
      skipped.invalidState += 1;
      continue;
    }

    const local = byDeck.get(deckId) ?? [0, 0, 0, 0];
    const source: 'deck' | 'model' | 'good' = sumNums(local) >= 50 ? 'deck' : historyCount > 0 ? 'model' : 'good';
    const ratings: readonly number[] = source === 'deck' ? local : source === 'model' ? modelRatings : [0, 0, 0, 0];

    if (dueMs >= end) {
      simulated += 1;
      sampling[source] += 1;
    } else {
      simCards.push({
        card: c,
        deckId,
        profile,
        key: keyFor(deckId, profile),
        source,
        ratings,
        visits: WORKLOAD_TARGETS.map(() => 0),
      });
    }
  }

  // 构建初始外部负载与关联卡快照（只读）
  const baseLoads = new Map<string, Map<number, number>>();
  const initialCardDue = new Map<string, number>();
  const relatedMap = new Map<string, Set<string>>();
  if (settings.loadBalance && simCards.length > 0) {
    for (const c of db.cards) {
      if (!c.enabled || c.kind !== 'cloze' || c.stage !== 2 || c.reviewEligible === false || c.tags.includes('hold')) {
        continue;
      }
      const dId = c.deckId || DEFAULT_REVIEW_DECK_ID;
      const prof = profiles.resolve(dId);
      if (prof.fsrsVersion !== 'FSRS-6') continue;
      if (Number.isFinite(c.dueAt)) {
        addLoadCount(baseLoads, keyFor(dId, prof), c.dueAt, dayStartHour, 1);
        initialCardDue.set(c.id, c.dueAt);
      }
    }
    const simSet = new Set(simCards.map((entry) => entry.card.id));
    for (const rel of db.relations) {
      if (simSet.has(rel.parentId)) {
        let peers = relatedMap.get(rel.parentId);
        if (!peers) {
          peers = new Set<string>();
          relatedMap.set(rel.parentId, peers);
        }
        peers.add(rel.childId);
      }
      if (simSet.has(rel.childId)) {
        let peers = relatedMap.get(rel.childId);
        if (!peers) {
          peers = new Set<string>();
          relatedMap.set(rel.childId, peers);
        }
        peers.add(rel.parentId);
      }
    }
  }

  const failed = new Set<string>();
  for (let scenario = 0; scenario < WORKLOAD_TARGETS.length; scenario++) {
    const targetRetention = WORKLOAD_TARGETS[scenario];
    const scenarioLoads = settings.loadBalance ? cloneLoadMap(baseLoads) : new Map<string, Map<number, number>>();
    const plannedDue = new Map<string, number>();
    const schedulers = new Map<string, FsrsScheduler | null>();

    type QueueEvent = { entry: SimCard; at: number; stateObj: Record<string, unknown> | null; seed: number };
    const queue: QueueEvent[][] = Array.from({ length: WORKLOAD_DAYS }, () => []);

    for (const entry of simCards) {
      let seed = 2166136261;
      for (let i = 0; i < entry.card.id.length; i++) {
        seed = Math.imul(seed ^ entry.card.id.charCodeAt(i), 16777619);
      }
      const at = Math.max(now, Number(entry.card.dueAt ?? 0));
      const startDay = studyDayInterval(now, at, dayStartHour);
      if (startDay >= 0 && startDay < WORKLOAD_DAYS) {
        const initState =
          entry.card.stage !== 0 && entry.card.state && typeof entry.card.state === 'object'
            ? (entry.card.state as Record<string, unknown>)
            : null;
        queue[startDay].push({ entry, at, stateObj: initState, seed });
      }
    }

    let processed = 0;
    for (let day = 0; day < WORKLOAD_DAYS; day++) {
      const events = queue[day];
      for (const { entry, at, stateObj, seed } of events) {
        if (++processed % 256 === 0) await yieldMacrotask();
        const cardId = entry.card.id;
        if (failed.has(cardId)) continue;
        const nextSeed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
        const effectiveProfile: ReviewSettings = {
          ...entry.profile,
          fsrsVersion: 'FSRS-6',
          desiredRetention: targetRetention,
          enableShortTerm: false,
        };
        try {
          if (!schedulers.has(entry.key)) {
            schedulers.set(entry.key, null);
            const instance = await buildScheduler(effectiveProfile);
            const weights = Array.from(instance.model.config.weights ?? []);
            if (weights.length && isCompatibleFsrsPair('FSRS-6', weights) && weights.every(Number.isFinite)) {
              schedulers.set(entry.key, instance);
            }
          }
          const scheduler = schedulers.get(entry.key);
          if (!scheduler) throw Error('invalid scheduler');
          const stateJson = JSON.stringify(
            stateObj && stateObj.dueAt != null
              ? stateObj
              : { ...scheduler.newCard({ now: new Date(at) }), cardId },
          );
          const rating = sampleRating(nextSeed, entry.ratings);
          const { scheduled } = calculateSingleGrade({
            node: { id: cardId },
            reviewDeckId: entry.deckId,
            algorithmVersion: 'ts-fsrs/6.0.0:FSRS-6',
            stateJson,
            beforeLearningStep: 0,
            rating,
            now: at,
            settings,
            profile: effectiveProfile,
            scheduler,
            reviewIntervalDays: (node, _deck, raw, min, max, baseNow, reps) => {
              const [low, high] = constrainedFuzzBounds(raw, min, max);
              if (!settings.loadBalance || high <= low) {
                return defaultReviewIntervalDays(node.id, raw, min, max, reps, settings.reviewFuzz);
              }
              const ideal = Math.min(max, Math.max(min, Math.round(raw)));
              const bucket = scenarioLoads.get(entry.key);
              const peers = relatedMap.get(node.id);
              const relOffsets: number[] = [];
              if (peers) {
                for (const peerId of peers) {
                  const peerDue = plannedDue.get(peerId) ?? initialCardDue.get(peerId);
                  if (peerDue !== undefined) {
                    const off = studyDayInterval(baseNow, peerDue, dayStartHour);
                    if (off >= low - 5 && off <= high + 5) relOffsets.push(off);
                  }
                }
              }
              return balancedReviewDay({
                nodeId: node.id,
                easyDays: effectiveProfile.easyDays,
                lower: low,
                upper: high,
                baseNow,
                hour: dayStartHour,
                reps,
                ideal,
                excludedDay: null,
                batchSize: 0,
                loadAt: (offset) => bucket?.get(offsetStudyDayStart(baseNow, dayStartHour, offset)) ?? 0,
                relatedOffsets: relOffsets,
              });
            },
          });

          const shortStep = scheduled.nextStage === 1 || scheduled.nextStage === 3;
          const next = shortStep
            ? Math.max(scheduled.dueAtMs, offsetStudyDayStart(at, dayStartHour, 1))
            : scheduled.dueAtMs;
          const nextDay = studyDayInterval(now, next, dayStartHour);
          const parsedNext = JSON.parse(scheduled.serializedState);
          if (!Number.isInteger(nextDay) || nextDay <= day || !validLearnedMemory(parsedNext)) {
            throw Error('invalid simulated transition');
          }
          if (settings.loadBalance && !shortStep) {
            addLoadCount(scenarioLoads, entry.key, next, dayStartHour, 1);
            plannedDue.set(cardId, next);
          }
          entry.visits[scenario] |= 1 << day;
          if (nextDay < WORKLOAD_DAYS) {
            queue[nextDay].push({ entry, at: next, stateObj: parsedNext, seed: nextSeed });
          }
        } catch {
          failed.add(cardId);
        }
      }
      events.length = 0;
    }
  }

  const daily = WORKLOAD_TARGETS.map(() => Array<number>(WORKLOAD_DAYS).fill(0));
  for (const entry of simCards) {
    if (failed.has(entry.card.id)) {
      skipped.modelError += 1;
    } else {
      simulated += 1;
      sampling[entry.source] += 1;
      entry.visits.forEach((mask, scenarioIdx) => {
        for (let day = 0; day < WORKLOAD_DAYS; day++) {
          if (mask & (1 << day)) daily[scenarioIdx][day] += 1;
        }
      });
    }
  }

  const results = simulated
    ? daily.map((values, idx) => ({
        retention: WORKLOAD_TARGETS[idx],
        total: sumNums(values),
        peak: Math.max(...values),
        daily: values,
      }))
    : [];

  return {
    days: WORKLOAD_DAYS,
    dayStartHour,
    cards: eligibleRows.length,
    simulated,
    skipped,
    historyCount,
    results,
    sampling,
    version: 'FSRS-6' as const,
  };
}
