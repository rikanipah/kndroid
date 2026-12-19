/** 从离线卡态重新计算手动先修锁、直接父卡搁置和同一会话的父子短期。 */
import { nextDayStartMs, scheduledIntervalDays } from '../src/core/study-day';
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
  const blocked = new Set<string>();
  function active(card: StoredCard) {
    return card.enabled && card.reviewEligible !== false && !card.tags.includes('hold') && !(card.buriedUntil > now);
  }
  function mastered(card: StoredCard) {
    const last = card.state?.lastReviewAt;
    if (!active(card) || card.stage !== 2 || last == null || !Number.isFinite(new Date(last).getTime())) return false;
    const days = scheduledIntervalDays(card.state, card.dueAt, settings.dayStartHour);
    return Number.isFinite(days) && days >= resolve(card.deckId).prerequisiteReviewDays;
  }
  for (const { prerequisiteId: child, dependentId: parent } of db.prerequisites) {
    if (child === parent || !cards.has(child) || !cards.has(parent)) continue;
    if (!parents.has(child)) parents.set(child, new Set());
    if (!children.has(parent)) children.set(parent, new Set());
    parents.get(child)!.add(parent);
    children.get(parent)!.add(child);
    if (!mastered(cards.get(child)!)) blocked.add(parent);
  }
  for (const id of blocked) for (const parent of parents.get(id) ?? []) blocked.add(parent);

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
    if (queue.length < 2 || !parents.size) return queue;
    // 稳定拓扑序。每次只弹出当前可选卡中原下标最小的一张。
    const indices = new Map(queue.map((c, i) => [c.id, i]));
    const remaining = new Uint32Array(queue.length);
    const ready: number[] = [];
    function push(index: number) {
      let i = ready.length;
      while (i > 0) {
        const parent = (i - 1) >>> 1;
        if (ready[parent] <= index) break;
        ready[i] = ready[parent];
        i = parent;
      }
      ready[i] = index;
    }
    for (const [id, index] of indices) {
      for (const child of children.get(id) ?? []) if (indices.has(child)) remaining[index]++;
      if (!remaining[index]) push(index);
    }
    const result: StoredCard[] = [];
    while (ready.length) {
      const card = queue[ready[0]];
      const last = ready.pop()!;
      if (ready.length) {
        let i = 0;
        while (2 * i + 1 < ready.length) {
          let child = 2 * i + 1;
          if (child + 1 < ready.length && ready[child + 1] < ready[child]) child++;
          if (last <= ready[child]) break;
          ready[i] = ready[child];
          i = child;
        }
        ready[i] = last;
      }
      result.push(card);
      for (const parent of parents.get(card.id) ?? []) {
        const index = indices.get(parent);
        if (index !== undefined && --remaining[index] === 0) push(index);
      }
    }
    return result;
  }
  function buryParents(card: StoredCard, except?: string) {
    if (!mastered(card)) return;
    const until = nextDayStartMs(now, settings.dayStartHour);
    for (const id of parents.get(card.id) ?? []) {
      const p = cards.get(id)!;
      if (id === except || blocked.has(id) || !active(p) || p.dueAt >= until) continue;
      if (!(p.stage === 0 ? settings.buryNew : p.stage === 2 ? settings.buryReview : settings.buryLearning)) continue;
      p.buriedUntil = until;
      if (!p.tags.includes('buried')) p.tags.push('buried');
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
