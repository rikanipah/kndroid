/** 从离线卡态委托共享 Rust 核心计算手动先修锁、拓扑排序，并维护直接父卡搁置与同会话父子短期。 */
import { callRustDomain } from '../src/core/rust-core';
import { hostTimeZone, nextDayStartMs } from '../src/core/study-day';
import type { OfflineDbState, StoredCard } from './offline-engine-entry';
import { reviewProfiles } from './offline-review';

type Member = { state: string; stage: number; due: number; deck: string; returnState?: string };
export type WholeShortTerm = { parent: string; members: Map<string, Member> };

export function afterShortGrade(prior: WholeShortTerm | undefined, card: StoredCard, children: StoredCard[]) {
  if (!prior && !children.length) return;
  if (prior && !prior.members.has(card.id)) return;
  const parent = prior?.parent ?? card.id;
  const members = new Map(prior?.members);
  for (const item of [card, ...children]) {
    if (!item.enabled || ![1, 2, 3].includes(item.stage)) return;
    const old = prior?.members.get(item.id);
    const saved = old?.stage === 2 ? old.state : old?.returnState;
    members.set(item.id, {
      state: JSON.stringify(item.state), stage: item.stage, due: item.dueAt, deck: item.deckId,
      returnState: item.stage !== 2 ? saved : undefined,
    });
  }
  if (members.get(parent)?.stage !== 2) return { parent, members };
}

export function dependencies(db: OfflineDbState, now: number) {
  const { settings, resolve } = reviewProfiles(db);
  const cards = new Map(db.cards.filter(c => c.kind === 'cloze').map(c => [c.id, c]));
  const parents = new Map<string, Set<string>>();
  const children = new Map<string, Set<string>>();
  const cleanEdges: Array<{ prerequisiteId: string; dependentId: string }> = [];
  const prereqEndpoints = new Set<string>();

  for (const { prerequisiteId: child, dependentId: parent } of db.prerequisites) {
    if (child === parent || !cards.has(child) || !cards.has(parent)) continue;
    if (!parents.has(child)) parents.set(child, new Set());
    if (!children.has(parent)) children.set(parent, new Set());
    parents.get(child)!.add(parent);
    children.get(parent)!.add(child);
    cleanEdges.push({ prerequisiteId: child, dependentId: parent });
    prereqEndpoints.add(child);
  }

  function active(card: StoredCard) {
    return card.enabled && card.reviewEligible !== false && !card.tags.includes('hold') && !(card.buriedUntil > now);
  }

  let masteredSet = new Set<string>();
  let blocked = new Set<string>();
  if (cleanEdges.length > 0) {
    const masteryCards = Array.from(prereqEndpoints, id => {
      const c = cards.get(id)!;
      const st = c.state || {};
      return {
        id: c.id,
        kind: c.kind,
        reviewEnabled: Boolean(c.enabled && c.reviewEligible !== false),
        hasState: Boolean(c.state && typeof c.state === 'object'),
        hold: c.tags.includes('hold'),
        buriedUntil: Math.trunc(Number(c.buriedUntil || 0)),
        stage: Math.trunc(Number(c.stage || 0)),
        dueAt: Math.trunc(Number(c.dueAt || 0)),
        lastReviewAt: st.lastReviewAt ?? null,
        finalIntervalDays: typeof st.finalIntervalDays === 'number' ? st.finalIntervalDays : null,
        scheduledDays: typeof st.scheduledDays === 'number' ? st.scheduledDays : null,
        stateDueAt: st.dueAt ?? null,
        reviewDaysThreshold: resolve(c.deckId).prerequisiteReviewDays,
      };
    });
    const out = callRustDomain<{ masteredIds: string[]; blockedIds: string[] }>('computePrereqGraph', {
      nowMs: Math.trunc(now),
      dayStartHour: Math.max(0, Math.min(23, Math.trunc(settings.dayStartHour))),
      tz: hostTimeZone(),
      edges: cleanEdges,
      cards: masteryCards,
      presentIds: [],
    });
    masteredSet = new Set(out.masteredIds);
    blocked = new Set(out.blockedIds);
  }

  function mastered(card: StoredCard) {
    return masteredSet.has(card.id);
  }

  function details(id: string) {
    return {
      blocked: blocked.has(id),
      cards: Array.from(children.get(id) ?? [], key => {
        const c = cards.get(key)!;
        return { id: key, title: c.title, revision: c.revision, mastered: mastered(c), blocked: blocked.has(key) };
      }),
    };
  }

  function ordered(queue: StoredCard[]) {
    if (queue.length < 2 || !cleanEdges.length) return queue;
    const byId = new Map(queue.map(c => [c.id, c]));
    const sortedIds = callRustDomain<string[]>('prioritizePrerequisites', {
      ids: queue.map(c => c.id),
      edges: cleanEdges,
    });
    return sortedIds.map(id => byId.get(id)!).filter(Boolean);
  }

  function buryParents(card: StoredCard, except?: string) {
    if (!mastered(card)) return;
    const until = nextDayStartMs(now, settings.dayStartHour);
    for (const id of parents.get(card.id) ?? []) {
      const p = cards.get(id)!;
      if (id === except || blocked.has(id) || !active(p) || p.dueAt >= until) continue;
      if (!(p.stage === 0 ? settings.buryNew : p.stage === 2 ? settings.buryReview : settings.buryLearning)) continue;
      p.buriedUntil = until;
      p.readingBuriedUntil = until;
      if (!p.tags.includes('buried')) p.tags = [...p.tags, 'buried'];
      p.revision++;
    }
  }

  function target(cycle: WholeShortTerm) {
    const direct = children.get(cycle.parent);
    let partial: StoredCard | undefined;
    for (const id of direct ?? []) {
      if (!cycle.members.has(id) && (blocked.has(id) || !mastered(cards.get(id)!))) return;
    }
    for (const [id, saved] of cycle.members) {
      const c = cards.get(id);
      if (!c || !active(c) || c.dueAt !== saved.due || c.stage !== saved.stage ||
          c.deckId !== saved.deck || JSON.stringify(c.state) !== saved.state) return;
      if (id === cycle.parent) continue;
      if (!direct?.has(id) || blocked.has(id)) return;
      if (c.stage !== 2 && (!partial || c.dueAt < partial.dueAt)) partial = c;
    }
    return partial ?? cards.get(cycle.parent);
  }
  return { blocked, details, ordered, buryParents, target };
}
