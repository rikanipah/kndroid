/** 移动端原生 Rust（libkasaneri_core.so）FSRS-6 参数优化与留存度测算桥接（已彻底淘汰 2.19 MB WASM）。 */
import { migrateFSRS6Parameters } from 'ts-fsrs/models/fsrs-6';
import { FSRS_HEALTH_CHECK_SAMPLE_THRESHOLD } from '../src/core/models/study';
import { getRustCore } from '../src/core/rust-core';
import { applyCalendarPeriods, retentionBounds } from '../src/study/analytics/retention-periods';
import { studyHistoryCutoff } from '../src/core/study-day';
import { buildOptimizeAssessment, FSRS6_DEFAULT_BASELINE_WEIGHTS } from '../src/study/analytics/optimizer-health';

const MIN_OPTIMIZATION_REVIEWS = 50;
const FSRS6_ANKI_TRAINING_CONFIG = {
  numEpochs: 8,
  batchSize: 512,
  seed: 42,
  maxSeqLen: 64,
  learningRate: 0.04,
  gamma: 1.0,
} as const;

function isPlainObject(value: unknown): value is Record<string, any> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function eligibleTrainingRow(row: any): boolean {
  try {
    const details = JSON.parse(String(row.details || '{}'));
    const prior = JSON.parse(String(row.before_state || 'null'));
    if (!isPlainObject(details) || (prior !== null && !isPlainObject(prior))) return false;
    const type = details.anki?.type;
    if (details.shortTermRepeat != null && ![false, 0].includes(details.shortTermRepeat)) return false;
    if (
      [4, 5, '4', '5'].includes(type) ||
      ([3, '3'].includes(type) && [0, '0', false].includes(details.anki?.factor))
    ) {
      return false;
    }
    return (
      prior === null ||
      !('state' in prior) ||
      [0, 1, 2, 3, 'New', 'Learning', 'Review', 'Relearning'].includes(prior.state)
    );
  } catch {
    return false;
  }
}

function stateOf(row: { before_state: string }, type: unknown): number {
  if (type === 0) return 1;
  if (type === 1 || type === 3) return 2;
  if (type === 2) return 3;
  try {
    const state = JSON.parse(String(row.before_state || 'null'))?.state;
    if (typeof state === 'number' && state >= 0 && state <= 3) return state;
    if (typeof state === 'string') {
      const at = ['New', 'Learning', 'Review', 'Relearning'].indexOf(state);
      if (at >= 0) return at;
    }
  } catch {}
  return 2;
}

function prepareCsv(input: any, source: any[]) {
  const tz = input.timezone ?? 'UTC';
  const startAt = input.nextDayStartsAt ?? 4;
  const cutoffMs = studyHistoryCutoff(input.ignoreRevlogsBefore, startAt, input.timezone);
  const rows = source.filter(row => Number(row.reviewed_at) >= cutoffMs);

  const entries: Array<{ nodeId: string; time: number; rating: number; state: number; duration: number; anki: boolean }> = [];
  const contexts = new Map<string, { segmentStart: number | null }>();
  let reviewCount = 0;

  for (const row of rows) {
    reviewCount++;
    const id = String(row.node_id);
    const rating = Number(row.rating);
    const time = Number(row.reviewed_at);
    let details: any;
    try {
      details = JSON.parse(String(row.details || '{}'));
    } catch {}
    const training = details?.training;
    if (isPlainObject(training) && 'segmentStart' in training && !contexts.has(id)) {
      const start = training.segmentStart;
      if (start === null) contexts.set(id, { segmentStart: null });
      else if (typeof start === 'number' && Number.isFinite(start) && start > 0) {
        contexts.set(id, { segmentStart: Math.trunc(start) });
      }
    }
    const ankiTime = details?.anki?.time;
    const duration = typeof ankiTime === 'number' && ankiTime > 0 ? ankiTime : details?.durationMs;
    const durationMs =
      typeof duration === 'number' && duration > 0 && duration <= 2147483647 ? Math.round(duration) : 0;
    entries.push({
      nodeId: id,
      time,
      rating,
      state: stateOf(row, details?.anki?.type),
      duration: durationMs,
      anki: !!details?.anki,
    });
  }

  const included = entries.filter(entry => {
    if (!entry.anki) return true;
    const context = contexts.get(entry.nodeId);
    if (!context) return true;
    if (context.segmentStart === null) return false;
    if (cutoffMs > 0 && context.segmentStart < cutoffMs) return false;
    return entry.time >= context.segmentStart;
  });

  const lines = ['card_id,review_time,review_rating,review_state,review_duration'];
  const cards = new Map<string, { id: number; firstRow: number }>();
  for (const entry of included) {
    let card = cards.get(entry.nodeId);
    if (!card) {
      card = { id: cards.size + 1, firstRow: lines.length };
      cards.set(entry.nodeId, card);
    }
    card.firstRow = lines.length;
    const time = entry.anki && contexts.has(entry.nodeId) ? Math.max(1, entry.time - 1000) : entry.time;
    lines.push(`${card.id},${time},${entry.rating},${entry.state},${entry.duration}`);
  }
  const csvId: string[] = [];
  const firstReviewed = Array.from(cards.values()).sort((a, b) => b.firstRow - a.firstRow);
  for (const [index, card] of firstReviewed.entries()) csvId[card.id] = String(index + 1).padStart(16, '0');
  for (let i = 1; i < lines.length; i++) {
    const line = lines[i];
    const comma = line.indexOf(',');
    lines[i] = csvId[Number(line.slice(0, comma))] + line.slice(comma);
  }
  return { lines, cardCount: cards.size, reviewCount, startAt, tz };
}

function buildRetentionPayload(rows: any[], now: number, hour: number) {
  const rustRows = rows.flatMap(row => {
    try {
      const details = JSON.parse(String(row.details || '{}'));
      const previous = JSON.parse(String(row.before_state || 'null'));
      const type = details?.anki?.type;
      if (
        (details?.shortTermRepeat != null && ![0, false].includes(details.shortTermRepeat)) ||
        type === 4 ||
        type === 5 ||
        (type === 3 && [0, false].includes(details?.anki?.factor))
      ) {
        return [];
      }
      const lastMs = previous?.lastReviewAt ? new Date(String(previous.lastReviewAt)).getTime() : null;
      const ivl = Number(details?.anki?.lastIvl ?? 0);
      const diff = Number(row.difficulty);
      const ankiType = type === null || type === undefined ? null : Number(type);
      return [{
        at: Number(row.reviewed_at),
        rating: Number(row.rating),
        lastReviewMs: lastMs !== null && Number.isFinite(lastMs) ? lastMs : null,
        ankiLastIvl: Number.isFinite(ivl) ? ivl : null,
        ankiType: ankiType !== null && Number.isFinite(ankiType) ? ankiType : null,
        difficulty: Number.isFinite(diff) ? diff : null,
      }];
    } catch {
      return [];
    }
  });
  return {
    rows: rustRows,
    nowMs: now,
    bounds: retentionBounds(now,hour),
  };
}

function resolveProfileFsrs6Weights(profile: any): number[] | null {
  if (!profile || profile.fsrsVersion !== 'FSRS-6') return null;
  const raw = profile.fsrsWeights;
  if (!Array.isArray(raw) || raw.length === 0) return [...FSRS6_DEFAULT_BASELINE_WEIGHTS];
  if (![17, 19, 21].includes(raw.length) || !raw.every(Number.isFinite)) return null;
  const migrated = Array.from(migrateFSRS6Parameters(raw));
  return migrated.length === 21 && migrated.every(Number.isFinite) ? migrated : null;
}

export type OptimizerOperation = 'coreOptimizeFsrs6Csv' | 'coreRetentionReport';
// undefined 沿用旧库通道，null 表示挂载库缺少专用异步桥。
export type OptimizerRequest = ((op: OptimizerOperation, raw: string, signal: AbortSignal) => Promise<unknown>) | null;

async function callRustAsync(op: OptimizerOperation, payload: object, signal: AbortSignal, request?: OptimizerRequest) {
  if (signal.aborted) throw Error('已取消优化。');
  const raw = JSON.stringify(payload);
  const g = globalThis as any;
  if (request === null) throw Error('挂载库异步优化组件不可用。');
  if (request || (typeof g.__knCallNativeSyncAsync === 'function' && g.KasaneriNative?.syncAsyncCall)) {
    const env = request ? await request(op, raw, signal) : await new Promise<any>((resolve, reject) => {
      const onAbort = () => reject(Error('已取消优化。'));
      signal.addEventListener('abort', onAbort, { once: true });
      g.__knCallNativeSyncAsync(op, raw, () => {
        throw Error('原生 Rust 优化通道不可用。');
      }).then(
        (res: any) => {
          signal.removeEventListener('abort', onAbort);
          resolve(res);
        },
        (err: any) => {
          signal.removeEventListener('abort', onAbort);
          reject(err);
        },
      );
    });
    if (signal.aborted) throw Error('已取消优化。');
    if (env?.code === 'OPTIMIZER_BUSY') {
      throw Object.assign(Error(env.error || '上一项训练尚未退出，请稍后重试。'), { code: env.code });
    }
    if (env && typeof env.ok === 'boolean') {
      if (!env.ok) throw Error(env.error?.message || '参数优化未完成，原设置已保留。');
      return env.data;
    }
    if (env?.error) throw Error(String(env.error));
    return env;
  }
  const core = getRustCore();
  if (!core) throw Error('未加载原生 Rust 核心（core-rs），无法执行优化。');
  const out = op === 'coreOptimizeFsrs6Csv' ? core.fsrs6OptimizeCsvJson(raw) : core.fsrs6RetentionReportJson(raw);
  if (signal.aborted) throw Error('已取消优化。');
  return JSON.parse(out);
}

const RETENTION_LABELS: Record<string, string> = {
  all: '全部',
  today: '今天',
  yesterday: '昨天',
  lastWeek: '上周',
  lastMonth: '上个月',
  lastYear: '近一年',
  hard: '欠熟练（难度>5）',
  easy: '已熟练（难度≤5）',
  young: '年轻卡（间隔<21 天）',
  mature: '成熟卡（间隔≥21 天）',
};

export async function runOptimizer(input: any, rows: any[], signal: AbortSignal, request?: OptimizerRequest) {
  const g = globalThis as any;
  const hasNativeRust =
    (typeof g.__knCallNativeSyncAsync === 'function' && Boolean(g.KasaneriNative?.syncAsyncCall)) ||
    typeof g.KasaneriCore?.optimizeFsrs6CsvJson === 'function';
  if (request === null && hasNativeRust) throw Error('挂载库异步优化组件不可用。');
  if (!request && !hasNativeRust && typeof Worker === 'function' && typeof URL !== 'undefined') {
    if (signal.aborted) throw Error('已取消优化。');
    // 未提供优化实现的标准 Worker 必须明确返回失败，不能等待空脚本回复。
    const source = `self.onmessage = () => self.postMessage({ error: '原生 Rust 优化通道不可用。' });`;
    const url = URL.createObjectURL(new Blob([source], { type: 'text/javascript' }));
    let worker: Worker | undefined;
    try {
      const task = (worker = new Worker(url));
      return await new Promise<any>((resolve, reject) => {
        task.onmessage = ({ data }) => (data.result ? resolve(data.result) : reject(Error(data.error || '优化失败。')));
        task.onerror = () => reject(Error('本机参数训练失败，原设置已保留。'));
        signal.onabort = () => reject(Error('已取消优化。'));
        task.postMessage({ input, rows });
      });
    } finally {
      signal.onabort = null;
      worker?.terminate();
      if (url && typeof URL.revokeObjectURL === 'function') URL.revokeObjectURL(url);
    }
  }
  const begin = Date.now();
  if (input.report) {
    const now = Number(input.now) || Date.now();
    const payload=buildRetentionPayload(rows,now,input.dayStartHour ?? 4);
    const out = await callRustAsync('coreRetentionReport', payload, signal, request);
    applyCalendarPeriods(out.periods,payload.rows,now,payload.bounds);
    const labelOf = (b: any) => ({ ...b, label: RETENTION_LABELS[b.key] ?? b.key });
    return {
      overall: labelOf(out.overall),
      periods: out.periods.map(labelOf),
      byDifficulty: { hard: labelOf(out.hard), easy: labelOf(out.easy) },
      byInterval: { young: labelOf(out.young), mature: labelOf(out.mature) },
      durationMs: Date.now() - begin,
    };
  }

  if (input.modelVersion !== 'FSRS-6') {
    throw Error('仅支持 FSRS-6 参数优化。');
  }

  const samples = prepareCsv(input, rows.filter(eligibleTrainingRow));
  if (samples.lines.length - 1 < MIN_OPTIMIZATION_REVIEWS) {
    throw Error(`可用复习记录太少（至少 ${MIN_OPTIMIZATION_REVIEWS} 条），暂不优化。`);
  }

  const hasComparison = input.comparisonProfile !== undefined;
  const profile = input.comparisonProfile;
  const comparisonCurrentWeights = hasComparison ? resolveProfileFsrs6Weights(profile) : null;

  const rustRes = await callRustAsync(
    'coreOptimizeFsrs6Csv',
    {
      csv: samples.lines.join('\n'),
      nextDayStartsAt: samples.startAt,
      timezoneOrOffset: samples.tz,
      config: {
        enableShortTerm: !!input.enableShortTerm,
        numRelearningSteps: input.enableShortTerm ? 1 : 0,
        ...FSRS6_ANKI_TRAINING_CONFIG,
      },
      evaluate: !!input.evaluate,
      currentWeights: input.currentWeights ?? null,
      comparisonCurrentWeights,
      runHealthCheck: hasComparison,
    },
    signal,
    request,
  );

  const result: any = {
    weights: rustRes.weights,
    evaluation: rustRes.evaluation ?? null,
    currentEvaluation: rustRes.currentEvaluation ?? null,
    reviewCount: samples.reviewCount,
    trainingItemCount: rustRes.trainingItemCount,
    cardCount: samples.cardCount,
    durationMs: Date.now() - begin,
  };

  if (hasComparison) {
    const context = { method: 'same-training-samples' as const, sampleCount: rustRes.trainingItemCount };
    let comparison: any;
    if (!profile) comparison = { ...context, status: 'not-compared', reason: 'current-profile-unavailable' };
    else if (profile.fsrsVersion !== 'FSRS-6') comparison = { ...context, status: 'not-compared', reason: 'model-mismatch' };
    else if (!comparisonCurrentWeights) comparison = { ...context, status: 'not-compared', reason: 'invalid-weights' };
    else if (rustRes.comparison) comparison = { ...context, status: 'compared', ...rustRes.comparison };
    else comparison = { ...context, status: 'not-compared', reason: 'evaluation-failed' };

    const health = rustRes.health ?? {
      healthStatus: rustRes.trainingItemCount >= FSRS_HEALTH_CHECK_SAMPLE_THRESHOLD ? 'error' : 'skipped-low-samples',
      healthChecked: false,
      candidateLogLoss: null,
      baselineLogLoss: null,
    };
    result.comparison = comparison;
    result.assessment = buildOptimizeAssessment({
      modelVersion: 'FSRS-6',
      trainingItemCount: rustRes.trainingItemCount,
      healthStatus: health.healthStatus,
      healthChecked: health.healthChecked,
      candidateLogLoss: health.candidateLogLoss,
      baselineLogLoss: health.baselineLogLoss,
      comparison,
    });
  }
  return result;
}
