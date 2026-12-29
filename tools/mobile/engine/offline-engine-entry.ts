import { displaySystemFolder } from './offline-browse';
import { callRustDomain } from '../src/core/rust-core';
import { runOptimizer, type OptimizerOperation, type OptimizerRequest } from './offline-optimizer';
import {chartData,mountMemory,mountStatistics} from './offline-statistics';
import {mountCardInfo} from './card-info';
import {fitAppbars} from './appbar-overflow';
import { buildCardHistoryEntries, type CardOperationLog, type HistoryFilter } from './offline-card-history';
import MarkdownIt from 'markdown-it';
import katex from 'katex';
import { afterShortGrade, dependencies, type WholeShortTerm } from './offline-prerequisites';
import { retentionEvent, withRetention, type RetentionSource } from './offline-retention';
import { canEvaluateTodo, dueForReading, offlineTodo, readingDefaults, readingOp, todoPriority, type OfflineReading, type OfflineReadingLog } from './offline-todo';
import { DefaultScheduler, type Steps } from 'ts-fsrs';
import { migrateFSRS6Parameters } from 'ts-fsrs/models/fsrs-6';
import { wrapFsrs6Scheduler, fsrs6Float32ForgettingCurve } from '../src/core/fsrs6-f32';
import { resolveLaterRule, isCompatibleFsrsPair, normalizeReviewOverrides, normalizeSettings, type ReviewSettings as DeckSettings } from '../src/core/settings';
import { todoOrigin } from '../src/core/todo-cycle';
import { dayStartMs, nextDayStartMs, offsetStudyDayStart, studyDayInterval, studyDayOffsetsBatch, studyHistoryCutoff } from '../src/core/study-day';
import { makeAnchor, remapAnchor } from '../src/content/anchors';
import { planTodoPriorityChange } from '../src/reading/schedule';
import { checkDeckWeights, deckW20, gradePlan, reviewDeckIds, reviewProfiles, reviewQueue } from './offline-review';
import {
  collectScaleCardHighlights,
  computeScaleLaterEffect,
  computeScaleLeechApply,
  formatScaleReviewPreview,
  hasContinuableReviewMemory,
  parseScaleStudyConfig,
  planScaleTodoPriorityChange,
  scalePseudoReviewCard,
  scaleTodoLoadWindowMs,
  scaleTodoScheduleAndPreview,
  scaleWholeShortTermTarget,
  type ScaleStudyConfig,
} from './scale-study';
import {
  estimateMinimumRetentionFsrs6,
  planRescheduleFsrs6,
  simulateWorkloadFsrs6,
  type RescheduleCardChange,
  type RescheduleSummary,
} from './offline-fsrs6-tools';
import { cleanSnippet, queryBrowseCards } from './offline-browse';
import { nextUniqueName, nextUniquePointName } from './offline-naming';
import { splitTags, tagFromLabel, tagLabel } from '../src/core/tags';
import { profileKey } from '../src/folders/decks';
import { DEFAULT_REVIEW_DECK_ID } from '../src/core/models';

const DAY_MS = 86400000;

// Markdown + KaTeX 渲染器（惰性初始化，冷启动首屏目录树阶段零解析开销）
let mdInstance: MarkdownIt | null = null;
function getMd(): MarkdownIt {
  if (mdInstance) return mdInstance;
  const md = new MarkdownIt({ html: false, linkify: true, breaks: true });

  // 只渲染普通附件。遮挡等扩展标记不能回退显示未经遮挡的原图。
  md.inline.ruler.before('image', 'cardAsset', (state, silent) => {
    const bridge = (window as any).CardImages;
    const kinds = state.env?.assetKinds as Record<string, string> | undefined;
    if ((!bridge && !kinds) || !state.src.startsWith('![[asset:', state.pos)) return false;
    const match = /^!\[\[asset:([a-f0-9]{64})(?:\|([1-9]\d{0,3}))?(?:\|ir-name=([a-zA-Z0-9_.!~*'()%-]{1,255}))?(?:\|ir-mask=([a-zA-Z0-9_,.+-]+))?(?:\|ir-boxes=[a-zA-Z0-9_,.;+-]+)?\]\]/.exec(
      state.src.slice(state.pos, state.posMax));
    if (!match) return false;
    if (!silent) {
      const id = match[1];
      let name = '附件';
      try { if (match[3]) name = decodeURIComponent(match[3]); } catch { return false; }
      const kind = kinds ? (kinds[id] || 'missing') : (bridge.kind?.(id) || 'image');
      const src = 'https://card-images.invalid/' + id + (state.env?.session ? '?kn=' + state.env.session : '');
      if (match[4]) {
        const wrap = state.push('cardMaskOpen', 'span', 1);
        wrap.attrSet('class', 'card-asset-mask');
        wrap.attrSet('data-asset-kind', 'masked');
        wrap.attrSet('data-asset-id', id);
        wrap.attrSet('data-asset-token', match[0]);
        wrap.attrSet('data-asset-mask', match[4]);
        if (match[3]) wrap.attrSet('data-asset-name', name);
        state.push('text', '', 0).content = '已遮挡附件';
        state.push('cardMaskClose', 'span', -1);
        state.pos += match[0].length;
        return true;
      }
      if (kind === 'image') {
        const token = state.push('cardImage', 'img', 0);
        token.attrSet('class', 'card-image');
        token.attrSet('src', src);
        token.attrSet('alt', name || '图片未就绪');
        token.attrSet('loading', 'lazy');
        token.attrSet('decoding', 'async');
        token.attrSet('data-asset-kind', 'image');
        token.attrSet('data-asset-id', id);
        token.attrSet('data-asset-token', match[0]);
        if (match[3]) token.attrSet('data-asset-name', name);
        if (match[2]) {
          token.attrSet('width', match[2]);
          token.attrSet('data-asset-width', match[2]);
          token.attrSet('style', `width:${match[2]}px;max-width:100%;height:auto;`);
        }
      } else if (kind === 'video') {
        const wrap = state.push('cardVideoWrapOpen', 'span', 1);
        wrap.attrSet('class', 'card-video-wrap');
        wrap.attrSet('data-asset-kind', 'video');
        wrap.attrSet('data-asset-id', id);
        wrap.attrSet('data-asset-token', match[0]);
        wrap.attrSet('data-asset-name', name);
        if (match[2]) {
          wrap.attrSet('data-asset-width', match[2]);
          wrap.attrSet('style', `width:${match[2]}px;max-width:100%;`);
        }
        const media = state.push('cardVideoOpen', 'video', 1);
        media.attrSet('class', 'card-video-thumb');
        media.attrSet('preload', 'metadata');
        media.attrSet('playsinline', '');
        media.attrSet('muted', '');
        media.attrSet('src', src + '#t=0.01');
        state.push('cardVideoClose', 'video', -1);
        const badge = state.push('cardVideoPlayOpen', 'span', 1);
        badge.attrSet('class', 'card-video-play');
        badge.attrSet('aria-hidden', 'true');
        state.push('text', '', 0).content = '▶';
        state.push('cardVideoPlayClose', 'span', -1);
        const lbl = state.push('cardVideoLblOpen', 'span', 1);
        lbl.attrSet('class', 'card-video-label');
        state.push('text', '', 0).content = name;
        state.push('cardVideoLblClose', 'span', -1);
        state.push('cardVideoWrapClose', 'span', -1);
      } else if (kind === 'audio') {
        const wrap = state.push('cardAudioWrapOpen', 'span', 1);
        wrap.attrSet('class', 'card-audio-wrap');
        wrap.attrSet('data-asset-kind', 'audio');
        wrap.attrSet('data-asset-id', id);
        wrap.attrSet('data-asset-token', match[0]);
        wrap.attrSet('data-asset-name', name);
        const btn = state.push('cardAudioBtnOpen', 'button', 1);
        btn.attrSet('type', 'button');
        btn.attrSet('class', 'card-audio-play');
        btn.attrSet('aria-label', '播放或暂停音频');
        state.push('text', '', 0).content = '▶';
        state.push('cardAudioBtnClose', 'button', -1);
        const lbl = state.push('cardAudioNameOpen', 'span', 1);
        lbl.attrSet('class', 'card-audio-name');
        state.push('text', '', 0).content = name;
        state.push('cardAudioNameClose', 'span', -1);
        const media = state.push('cardAudioOpen', 'audio', 1);
        media.attrSet('class', 'card-audio-el');
        media.attrSet('preload', 'metadata');
        media.attrSet('src', src);
        state.push('cardAudioClose', 'audio', -1);
        state.push('cardAudioWrapClose', 'span', -1);
      } else {
        const file = state.push('cardFileOpen', 'span', 1);
        file.attrSet('class', 'card-file');
        file.attrSet('data-asset-kind', kind === 'missing' ? 'missing' : 'file');
        file.attrSet('data-asset-id', id);
        file.attrSet('data-asset-token', match[0]);
        file.attrSet('data-asset-name', name);
        state.push('text', '', 0).content = (kind === 'missing' ? '本机缺少附件 · ' : '文件 · ') + name;
        state.push('cardFileClose', 'span', -1);
      }
    }
    state.pos += match[0].length;
    return true;
  });

  md.renderer.rules.cardImage = (tokens, idx, o, e, self) => '<img' + self.renderAttrs(tokens[idx]) + '>';
  md.renderer.rules.cardMaskOpen = (tokens, idx, o, e, self) => '<span' + self.renderAttrs(tokens[idx]) + '>';
  md.renderer.rules.cardMaskClose = () => '</span>';
  md.renderer.rules.cardVideoWrapOpen = (tokens, idx, o, e, self) => '<span' + self.renderAttrs(tokens[idx]) + '>';
  md.renderer.rules.cardVideoWrapClose = () => '</span>';
  md.renderer.rules.cardVideoOpen = (tokens, idx, o, e, self) => '<video controls="controls"' + self.renderAttrs(tokens[idx]) + '>';
  md.renderer.rules.cardVideoClose = () => '</video>';
  md.renderer.rules.cardVideoPlayOpen = (tokens, idx, o, e, self) => '<span' + self.renderAttrs(tokens[idx]) + '>';
  md.renderer.rules.cardVideoPlayClose = () => '</span>';
  md.renderer.rules.cardVideoLblOpen = (tokens, idx, o, e, self) => '<span' + self.renderAttrs(tokens[idx]) + '>';
  md.renderer.rules.cardVideoLblClose = () => '</span>';
  md.renderer.rules.cardAudioWrapOpen = (tokens, idx, o, e, self) => '<span' + self.renderAttrs(tokens[idx]) + '>';
  md.renderer.rules.cardAudioWrapClose = () => '</span>';
  md.renderer.rules.cardAudioBtnOpen = (tokens, idx, o, e, self) => '<button' + self.renderAttrs(tokens[idx]) + '>';
  md.renderer.rules.cardAudioBtnClose = () => '</button>';
  md.renderer.rules.cardAudioNameOpen = (tokens, idx, o, e, self) => '<span' + self.renderAttrs(tokens[idx]) + '>';
  md.renderer.rules.cardAudioNameClose = () => '</span>';
  md.renderer.rules.cardAudioOpen = (tokens, idx, o, e, self) => '<audio controls="controls"' + self.renderAttrs(tokens[idx]) + '>';
  md.renderer.rules.cardAudioClose = () => '</audio>';
  md.renderer.rules.cardFileOpen = (tokens, idx, o, e, self) => '<span' + self.renderAttrs(tokens[idx]) + '>';
  md.renderer.rules.cardFileClose = () => '</span>';
  mdInstance = md;
  return md;
}

// 4096 条有界 LRU KaTeX 渲染缓存（对齐桌面端，避免翻卡/重绘重复编译公式）
const KATEX_CACHE_MAX = 4096;
const katexCache = new Map<string, string>();
function renderKatexCached(expr: string, displayMode: boolean): string {
  const trimmed = expr.trim();
  const key = (displayMode ? 'D:' : 'I:') + trimmed;
  const hit = katexCache.get(key);
  if (hit !== undefined) {
    katexCache.delete(key);
    katexCache.set(key, hit);
    return hit;
  }
  const html = katex.renderToString(trimmed, { displayMode, throwOnError: false });
  if (katexCache.size >= KATEX_CACHE_MAX) {
    const oldest = katexCache.keys().next().value;
    if (oldest !== undefined) katexCache.delete(oldest);
  }
  katexCache.set(key, html);
  return html;
}

// 对齐桌面 formulaMatches：同时识别 \[...\]、\(...\)、$$...$$ 与 $...$。
const FORMULA_RE = /\\\[[\s\S]+?\\\]|\\\([^\n]+?\\\)|(?<!\\)\$\$[\s\S]+?\$\$|(?<!\\)\$(?!\$)(?:\\[^\n]|[^\\\n$])+?\$/g;
function hasFormula(text: string): boolean {
  return text.includes('$') || text.includes('\\[') || text.includes('\\(');
}
function formulaExpr(match: string): { expr: string; display: boolean } {
  if (match.startsWith('\\[') || match.startsWith('\\(')) return { expr: match.slice(2, -2), display: match.startsWith('\\[') };
  if (match.startsWith('$$')) return { expr: match.slice(2, -2), display: true };
  return { expr: match.slice(1, -1), display: false };
}
function renderLatexInHtml(html: string): string {
  if (!html || !hasFormula(html)) return html;
  return html.replace(FORMULA_RE, (m) => {
    try {
      const parsed = formulaExpr(m);
      return renderKatexCached(parsed.expr, parsed.display);
    } catch {
      return m;
    }
  });
}

const FAST_RENDER_CHARS = 300_000;
const FAST_RENDER_LINES = 12_000;
const FAST_RENDER_DOLLARS = 3_000;
const FAST_RENDER_HEAD_CHARS = 48_000;

function escapeHtmlPlain(s: string): string {
  return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

/** 对齐桌面 R3-01 多维极速门控：超过 30 万字 / 1.2 万行 / 3,000 公式符时免分配扫描判定并启用快路径。 */
function shouldUseFastRenderMode(raw: string): boolean {
  const len = raw.length;
  if (len > FAST_RENDER_CHARS) return true;
  if (len < 12_000) return false;
  let lines = 0;
  let dollars = 0;
  for (let i = 0; i < len; i += 1) {
    const ch = raw.charCodeAt(i);
    if (ch === 10) {
      lines += 1;
      if (lines > FAST_RENDER_LINES) return true;
    } else if (ch === 36) {
      dollars += 1;
      if (dollars > FAST_RENDER_DOLLARS) return true;
    }
  }
  return false;
}

type MediaEnv = { assetKinds?: Record<string, string>; session?: string };
function renderMdCore(raw: string, env?: MediaEnv): string {
  if (!hasFormula(raw)) return getMd().render(raw, env);
  // 在进入 markdown-it 前先保护四种公式分隔符，避免下划线/反斜杠被转义
  const tokens: string[] = [];
  const protectedSrc = raw.replace(FORMULA_RE, (m) => {
    const idx = tokens.length;
    try {
      const parsed = formulaExpr(m);
      tokens.push(renderKatexCached(parsed.expr, parsed.display));
    } catch {
      tokens.push(m);
    }
    return `@@KATEX_FORMULA_${idx}@@`;
  });
  let html = getMd().render(protectedSrc, env);
  html = html.replace(/@@KATEX_FORMULA_(\d+)@@/g, (_m, i) => tokens[Number(i)] ?? '');
  return renderLatexInHtml(html);
}

function renderMd(text: string, env?: MediaEnv): string {
  const raw = String(text || '');
  if (!raw) return '';
  if (shouldUseFastRenderMode(raw)) {
    // 巨卡极速路径：前 48 KiB 完整 Markdown+KaTeX，余下长正文按轻量纯文本块分段输出，避免 200 万字/24 万行公式卡死主线程
    let splitAt = Math.min(raw.length, FAST_RENDER_HEAD_CHARS);
    const nl = raw.indexOf('\n', splitAt);
    if (nl > splitAt && nl - splitAt < 2048) splitAt = nl;
    const headHtml = renderMdCore(raw.slice(0, splitAt), env);
    const rest = raw.slice(splitAt);
    if (!rest) return headHtml;
    return (
      headHtml +
      `<div class="kn-giant-fast" data-giant-fast="1" data-total-chars="${raw.length}">` +
      `<div class="kn-giant-note">超长正文极速预览模式（共 ${raw.length.toLocaleString()} 字，前段已完整渲染，后段纯文本免卡顿展示）</div>` +
      `<pre class="kn-giant-rest">${escapeHtmlPlain(rest)}</pre></div>`
    );
  }
  return renderMdCore(raw, env);
}

interface NativeBridge {
  trainingRows?(): string;
  reviewStatistics?(id: string):string;
  cardHistory?(nodeId: string): string;
  scaleCardHistory?(id: string, category: HistoryFilter): string;
  loadSnapshot(): string;
  commitProfiles?(json: string): void;
  saveSnapshot(json: string): void;
  saveEditedSnapshot?(id: string, json: string): void;
  commitHolds?(snapshot: string, events: string): boolean;
  commitHold?(snapshot: string, opJson: string): boolean;
  undoHold?(snapshot: string, eventId: string): boolean;
  commitLater?(snapshot:string, events:string): boolean;
  undoLater?(snapshot:string, ids:string): boolean;
  commitReading(snapshot: string, opJson: string): boolean;
  undoReading(snapshot: string, eventId: string): boolean;
  commitReview(snapshot: string, opsJson: string): boolean;
  undoReview(snapshot: string, idsJson: string): boolean;
  clearCardAlgorithm?(snapshot: string, cardId: string): string;
  deckSettingsHash?(text: string): string;
  listLibraries?(): string;
  manageLibrary?(action: string, library: string, value: string): string;
  createLibrary?(name: string): string;
  switchLibrary?(id: string): string;
  renameLibrary?(id: string, name: string): string;
  deleteLibrary?(id: string): string;
  syncAsyncCall?(callId: string, op: string, argJson: string): void;
  mountedSyncAsync?(callId: string, op: string, argJson: string, storageSession: string): void;
  takeAsyncPayload?(callId: string): string;
  rustSyncStatus?(json: string): string;
  rustSyncIndex?(json: string): string;
  rustSyncExportOps?(json: string): string;
  rustSyncApplyOps?(json: string): string;
  rustSyncCursor?(json: string): string;
  rustSyncConflictsList?(json: string): string;
  rustSyncConflictDetail?(json: string): string;
  rustSyncScheduleResolve?(json: string): string;
  rustSyncTreeConflicts?(json: string): string;
  rustSyncTreeResolve?(json: string): string;
  rustSyncContentConflicts?(json: string): string;
  rustSyncContentResolve?(json: string): string;
  rustSettingsSyncExport?(json: string): string;
  rustSettingsSyncReceive?(json: string): string;
  rustSettingsSyncConflicts?(json: string): string;
  rustSettingsSyncResolveConflict?(json: string): string;
  rustClearMarkersCollect?(json: string): string;
  rustClearMarkersApply?(json: string): string;
  rustClearRatingsList?(json: string): string;
  rustClearRatingsResolve?(json: string): string;
  rustClearDecisionsCollect?(json: string): string;
  rustClearDecisionsApply?(json: string): string;
  syncStatus(): string;
  syncSaveConfig(json: string): string;
  syncRun(full: boolean): string;
  syncDiscoverLan?(): string;
  syncProbePeers?(): string;
  scaleInfo?(): string;
  scaleBootstrap?(): string;
  scaleTreeOutline?(zone: string): string;
  scaleTreeChildren?(zone: string, containerId: string, parentId: string, afterSort: string, afterNid: string, limit: number): string;
  scaleTreeChildrenSorted?(zone: string, containerId: string, parentId: string, sortMode: string, afterSort: string, afterTitle: string, afterNid: string, limit: number): string;
  scaleIdleMaintenance?(ftsBatch: number): string;
  scaleCardGet?(id: string): string;
  scaleCardSave?(json: string): string;
  storageSession?(): string;
  scaleBrowse?(query: string, scope: string, containerId: string, afterUpdated: string, afterNid: string, limit: number): string;
  scaleAllTags?(): string;
  scaleFtsPump?(batchSize: number): string;
  scaleStreamImportBatch?(batchJson: string, deferFts: boolean): string;
  scaleEdgeUpsertBatch?(edgesJson: string): string;
  scaleGraphNeighborhood?(focusCardId: string, hops: number, maxNodes: number, maxEdges: number): string;
  rustGraph?(json: string): string;
  rustStats?(json: string): string;
  rustTodoHead?(json: string): string;
  scaleTodoQueueHead?(folderId: string, limit: number): string;
  scaleTodoGrade?(payloadJson: string): string;
  rustReviewSelected?(json: string): string;
  rustReadingPoint?(json: string): string;
  rustTrainingCursor?(json: string): string;
  rustOptimizerAsync?(callId: string, op: OptimizerOperation, argJson: string, storageSession: string): void;
  rustReschedule?(json: string): string;
  rustProfilesSave?(json: string): string;
  rustSettingsSave?(json: string): string;
  rustDeckSettingsSave?(json: string): string;
  rustReference?(json: string): string;
  rustReset?(json: string): string;
  rustOpenDiary?(json: string): string;
  rustZoneCreate?(json: string): string;
  rustZoneRename?(json: string): string;
  rustZoneRemove?(json: string): string;
  rustZoneUndo?(json: string): string;
  rustBatchCards?(json: string): string;
  rustMoveNode?(json: string): string;
  rustChangeCardKind?(json: string): string;
  rustSetRelatedEdge?(json: string): string;
  rustRemoveRelatedEdge?(json: string): string;
  rustSetPrerequisite?(json: string): string;
  rustMemoryTree?(json: string): string;
  rustReviewHead?(json: string): string;
  scaleReviewQueueHead?(deckId: string, limit: number): string;
  scaleReviewGrade?(payloadJson: string): string;
  scaleUndoReviewGrade?(payloadJson: string): string;
  scaleUndoReadingGrade?(payloadJson: string): string;
  scaleCardStateOp?(payloadJson: string): string;
  scalePrereqDependents?(id: string): string;
  scaleStudyConfig?(): string;
  scaleReviewLoadWindow?(payloadJson: string): string;
  scaleTodoCardScheduleMeta?(payloadJson: string): string;
  scaleExportDb?(): string | null;
  scaleCommitSnapshot?(base: string, json: string, mode: string, id: string): string;
  trashPending?(): boolean;
  queueOp?(opJson: string): void;
  scaleFsrs6TrainingCursor?(deckId: string, sinceMs: number, afterSeq: number, limit: number): string;
  scaleFsrs6RescheduleBatch?(updatesJson: string, refreshCounts: boolean): string;
  scaleImportDesktopKnPath?(path: string): string;
}
interface StoredDeck {
  id: string;
  parentId: string | null;
  title: string;
  position: number;
}

export interface StoredCard extends OfflineReading {
  algorithmVersion?: string;
  readingPoints?: unknown[];
  readingPointsProtected?: boolean;
  retentionSource?: RetentionSource;
  reviewEligible?: boolean;
  id: string;
  kind: 'topic' | 'material' | 'cloze';
  parentId: string | null;
  sourceId?: string | null;
  anchor?: unknown;
  folderId?: string | null;
  systemFolderId?: string | null;
  systemParentId?: string | null;
  systemPosition?: number;
  title: string;
  content: string;
  answer: string;
  contentUpdatedAt?: number;
  position?: number;
  revision: number;
  deckId: string;
  enabled: boolean;
  stage: number;
  dueAt: number;
  buriedUntil: number;
  state: any;
  tags: string[];
  lapses: number;
}

interface ReferenceInput {
  kind?: string;
  deckId?: string;
  containerId?: string;
  cardId: string;
  mode?: string;
  zone?: string;
  title?: string;
  content?: string;
  answer?: string;
  tagsText?: string;
}

const SYNC_SETTING_KEYS = [
  'desiredRetention', 'maximumInterval', 'enableShortTerm', 'fsrsVersion', 'fsrsWeights',
  'learningSteps', 'relearningSteps', 'easyDays', 'ignoreRevlogsBefore', 'leechThreshold',
  'leechAction', 'prerequisiteReviewDays', 'newPerDay', 'reviewPerDay', 'readingPerDay',
  'dayStartHour', 'actualDayStartHour', 'readingInitialDays', 'readingLaterDays', 'laterThreshold', 'laterAction',
  'laterFolders', 'readingPendingDays', 'readingEasyDays', 'shareEasyDays', 'readingFuzz',
  'newCardWaitDays', 'newCardSortBaseDays', 'defaultPriority', 'learnAheadMinutes',
  'newReviewOrder', 'newOrder', 'reviewOrder', 'newCardsIgnoreReviewLimit',
  'newCardGatherOrder', 'learningStepFuzz', 'directoryDispersion', 'loadBalance',
  'reviewFuzz', 'interdayLearningMix',
  'defaultTodoEnabled', 'defaultReviewEnabled', 'defaultSystemEnabled',
] as const;

const LOCAL_REVIEW_SETTING_KEYS = [
  'todayExtraNew', 'todayExtraReview', 'todayExtraDay',
  'buryNew', 'buryReview', 'buryLearning', 'rescheduleOnChange', 'defaultFolderName',
] as const;

const RESCHEDULE_KEYS = [
  'desiredRetention', 'maximumInterval', 'fsrsWeights', 'reviewFuzz', 'easyDays', 'loadBalance',
] as const;

function pickSyncSettings(source: ReturnType<typeof normalizeSettings>) {
  const out: Record<string, unknown> = {};
  for (const key of SYNC_SETTING_KEYS) out[key] = source[key];
  return out;
}

function pickExposedSettings(
  source: ReturnType<typeof normalizeSettings>,
  now = Date.now(),
  folderTitle?: string,
) {
  const out: Record<string, unknown> = pickSyncSettings(source);
  out.buryNew = source.buryNew;
  out.buryReview = source.buryReview;
  out.buryLearning = source.buryLearning;
  out.rescheduleOnChange = Boolean(source.rescheduleOnChange);
  const start = dayStartMs(now, source.dayStartHour);
  const active = source.todayExtraDay === start;
  out.todayExtraNew = active ? source.todayExtraNew : 0;
  out.todayExtraReview = active ? source.todayExtraReview : 0;
  out.todayExtraDay = active ? source.todayExtraDay : 0;
  out.defaultFolderName = folderTitle || source.defaultFolderName;
  return out;
}

interface StoredFolder {
  id: string;
  parentId: string | null;
  title: string;
  position: number;
}

interface StoredRelation {
  parentId: string;
  childId: string;
  kind: 'memory' | 'related' | 'sibling';
  relatedRole?: 'parent' | 'child' | 'sibling';
  sourceId?: string | null;
  anchor?: unknown;
}

interface StoredPrerequisite {
  prerequisiteId: string;
  dependentId: string;
  dependentAnchor?: unknown;
  prerequisiteAnchor?: unknown;
}

interface StoredLog {
  shortTermRepeat?: boolean;
  lastInterval?: number;
  eventId?: string; // 旧快照没有事件 ID，同卡同刻也不能据此补配。
  beforeStage?: number;
  beforeDayLearning?: number;
  undoneAt?: number | null;
  nodeId: string;
  reviewedAt: number;
  rating: number;
}

export interface OfflineDbState {
  diaryDays?: Record<string, string>;
  decks: StoredDeck[];
  folders: StoredFolder[];
  systemFolders: StoredFolder[];
  cards: StoredCard[];
  offlineTrash?: (StoredFolder | StoredCard)[];
  relations: StoredRelation[];
  prerequisites: StoredPrerequisite[];
  logs: StoredLog[];
  readingLogs: OfflineReadingLog[];
  operationLogs?: CardOperationLog[];
  settings?: unknown;
  deckSettings: Record<string, Partial<DeckSettings>>;
  deckVersions?: Record<string, { valueHash: string }>;
  deckEdited?: Record<string, true>;
  deckPending?: Record<string, string>;
}

function newCardId(diary = false): string {
  return callRustDomain<string[]>('newCardIds', { diary, count: 1 })[0];
}

function uuid(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID();
  }
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    return (c === 'x' ? r : (r & 0x3) | 0x8).toString(16);
  });
}

function formatPreviewText(dueAt: number, days: number | undefined, now: number): string {
  if (typeof days === 'number' && days >= 1) {
    const d = Math.round(days);
    if (d < 30) return `${d}天`;
    if (d < 365) return `${(d / 30).toFixed(1).replace(/\.0$/, '')}个月`;
    return `${(d / 365).toFixed(1).replace(/\.0$/, '')}年`;
  }
  const diffSec = Math.max(1, Math.round((dueAt - now) / 1000));
  if (diffSec < 60) return '<1分钟';
  const mins = Math.round(diffSec / 60);
  if (mins < 60) return `${mins}分钟`;
  const hours = Math.round(mins / 60);
  if (hours < 24) return `${hours}小时`;
  return `${Math.round(hours / 24)}天`;
}

function createOfflineEngine(native: NativeBridge) {
  let writeBase: string | null = null;
  function saveSnapshot(json: string, mode = 'save', id = '') {
    const prev = dbHydratedRev;
    if (writeBase !== null && native.scaleCommitSnapshot) {
      const result = JSON.parse(native.scaleCommitSnapshot(writeBase, json, mode, id));
      if (result.error) {
        dbStale = true;
        throw Error(result.error);
      }
      invalidateScaleRevCache();
    } else if (mode === 'edit' && native.saveEditedSnapshot) native.saveEditedSnapshot(id, json);
    else if (mode === 'profiles' && native.commitProfiles) native.commitProfiles(json);
    else if (mode === 'clear' && native.clearCardAlgorithm) {
      const result = JSON.parse(native.clearCardAlgorithm(json, id));
      if (result.error) throw Error(result.error);
    } else native.saveSnapshot(json);
    if (prev !== null) dbHydratedRev = null;
    statsResultCache.clear();
  }
  let cachedScaleRev: { value: string | null; at: number } | null = null;
  let asyncCallSeq = 0;
  const asyncPending = new Map<string, { resolve: (v: any) => void; reject: (e: any) => void }>();
  if (typeof globalThis !== 'undefined') {
    const resolveNative = (callId: string, rawJson: string) => {
      const slot = asyncPending.get(callId);
      if (!slot) return;
      asyncPending.delete(callId);
      try {
        const text = rawJson === '__KN_PULL__' && typeof native.takeAsyncPayload === 'function'
          ? native.takeAsyncPayload(callId)
          : rawJson;
        slot.resolve(JSON.parse(text));
      } catch (err) {
        slot.reject(err);
      }
    };
    Object.assign(globalThis, { __knNativeResolve: resolveNative });
    Object.assign(window, { __knNativeResolve: resolveNative });
  }

  function optimizerRequest(): OptimizerRequest | undefined {
    if (!isMountedLibrary()) return undefined;
    const origin = storageSession;
    if (!origin || libraryUnavailable) throw Error('训练会话已失效。');
    if (!native.rustOptimizerAsync) return null;
    return async (op, raw, signal) => {
      const callId = `optimizer_${++asyncCallSeq}_${Date.now()}`;
      if (signal.aborted) throw Error('已取消优化。');
      const abort = () => asyncPending.get(callId)?.reject(Error('已取消优化。'));
      try {
        const result = await new Promise<unknown>((resolve, reject) => {
          asyncPending.set(callId, { resolve, reject });
          signal.addEventListener('abort', abort, { once: true });
          native.rustOptimizerAsync!(callId, op, raw, origin);
        });
        if (origin !== storageSession || libraryUnavailable) throw Error('资料库已切换，请重新优化。');
        return result;
      } finally {
        asyncPending.delete(callId);
        signal.removeEventListener('abort', abort);
      }
    };
  }
  function callNativeSyncAsync(op: string, argJson: string, fallback: () => any): Promise<any> {
    if (typeof native.syncAsyncCall !== 'function') {
      return Promise.resolve().then(fallback);
    }
    const callId = `sync_${++asyncCallSeq}_${Date.now()}`;
    return new Promise((resolve, reject) => {
      asyncPending.set(callId, { resolve, reject });
      try {
        native.syncAsyncCall!(callId, op, argJson);
      } catch (err) {
        asyncPending.delete(callId);
        reject(err);
      }
    });
  }
  // 挂载库网络操作走独立异步桥，避免占用旧库 syncAsyncCall 的同步/统计路由。
  function callMountedSyncAsync(op: string, argJson: string, fallback?: () => any): Promise<any> {
    if (typeof native.mountedSyncAsync === 'function') {
      const origin = storageSession;
      if (!origin || libraryUnavailable) return Promise.reject(Error('无法确认当前挂载资料库。'));
      const callId = `mounted_${++asyncCallSeq}_${Date.now()}`;
      return new Promise((resolve, reject) => {
        asyncPending.set(callId, { resolve, reject });
        try {
          native.mountedSyncAsync!(callId, op, argJson, origin);
        } catch (err) {
          asyncPending.delete(callId);
          reject(err);
        }
      });
    }
    if (typeof native.syncAsyncCall === 'function') {
      return callNativeSyncAsync(op, argJson, fallback ?? (() => { throw Error('当前挂载库网络同步不可用。'); }));
    }
    if (fallback) return Promise.resolve().then(fallback);
    return Promise.reject(Error('当前挂载库网络同步不可用。'));
  }
  if (typeof globalThis !== 'undefined') {
    (globalThis as any).__knCallNativeSyncAsync = (op: string, argJson: string, fallback?: () => any): Promise<any> =>
      isMountedLibrary() && typeof native.mountedSyncAsync === 'function'
        ? callMountedSyncAsync(op, argJson, fallback)
        : callNativeSyncAsync(op, argJson, fallback ?? (() => null));
  }
  const schedulerCache = new Map<string, Promise<any>>();
  async function buildScheduler(settings: DeckSettings, dayStartHour = 4) {
    if (settings.fsrsVersion !== 'FSRS-6') throw Error('仅支持 FSRS-6 模型。');
    const weights = settings.fsrsWeights.length ? migrateFSRS6Parameters(settings.fsrsWeights) : undefined;
    const scheduler = await DefaultScheduler({
      version: settings.fsrsVersion,
      desiredRetention: settings.desiredRetention,
      maximumInterval: settings.maximumInterval,
      enableShortTerm: settings.enableShortTerm,
      enableFuzz: false,
      ...(weights ? { weights } : {}),
      learningSteps: settings.enableShortTerm ? settings.learningSteps as Steps : [],
      relearningSteps: settings.enableShortTerm ? settings.relearningSteps as Steps : [],
      allowModelOverride: false,
    });
    return wrapFsrs6Scheduler(scheduler, weights, dayStartHour);
  }
  // 冷启动首屏前不解析整库快照：首次真正读写 db 时才从原生加载（大库快照跨桥 + JSON.parse 可达数秒）。
  // 读首屏所需的牌组/待办/体系树在关系型模式下走原生 scaleBootstrap，不触碰 db。
  let dbLoaded = false;
  let dbValue: OfflineDbState | undefined;
  function loadDbOnce(): OfflineDbState {
    if (!dbLoaded) {
      dbValue = loadDb();
      dbLoaded = true;
    }
    return dbValue as OfflineDbState;
  }
  let db: OfflineDbState = new Proxy({} as OfflineDbState, {
    get(_target, prop) {
      const value = (loadDbOnce() as any)[prop];
      return typeof value === 'function' ? value.bind(dbValue) : value;
    },
    set(_target, prop, value) {
      (loadDbOnce() as any)[prop] = value;
      return true;
    },
    has(_target, prop) {
      return prop in (loadDbOnce() as any);
    },
    deleteProperty(_target, prop) {
      return delete (loadDbOnce() as any)[prop];
    },
    ownKeys() {
      return Reflect.ownKeys(loadDbOnce() as any);
    },
    getOwnPropertyDescriptor(_target, prop) {
      return Reflect.getOwnPropertyDescriptor(loadDbOnce() as any, prop);
    },
  });
  let session: {
    id: string;
    deckId: string | null;
    queue: string[];
    current: string | null;
    token: string;
    completed: number;
    dayStart: number;
    lastGradedId?: string;
    lastGradedAt?: number;
    cycle?: WholeShortTerm;
  } | null = null;
  function clearReviewQueue() {
    if (session) session.queue = [];
  }
  const undoStack: Array<{ snapshot: string; sessionId: string; cardId: string; eventIds?: string[]; holdId?: string; cycle?: WholeShortTerm }> = [];

  let snapshotUnavailable = false;
  let pendingOperations = 0;
  let grading = false;
  let lastBuriedCleanupDay = 0;

  function explicitDefaultFolderName(settingsObj: unknown): string | null {
    if (!settingsObj || typeof settingsObj !== 'object' || Array.isArray(settingsObj)) return null;
    const val = (settingsObj as Record<string, unknown>).defaultFolderName;
    return typeof val === 'string' && val.trim() ? val.trim() : null;
  }

  function defaultTodoTitle(sourceDb: OfflineDbState = db): string {
    const explicit = explicitDefaultFolderName(sourceDb.settings);
    if (explicit) return explicit;
    const unfiled = sourceDb.folders.find((f) => f.id === 'folder:unfiled');
    return unfiled?.title?.trim() || '默认';
  }

  function displayTodoFolders(): StoredFolder[] {
    const title = defaultTodoTitle();
    return db.folders.map((f) => (f.id === 'folder:unfiled' ? { ...f, title } : f));
  }

  function mountedSyncStatus(patch?: Record<string, unknown>) {
    if (!native.rustSyncStatus || !storageSession || libraryUnavailable) throw Error('无法确认当前挂载资料库。');
    const response = JSON.parse(native.rustSyncStatus(JSON.stringify({
      storageSession, action: patch === undefined ? 'status' : 'save', patch,
    })));
    if (response?.error || !response?.sync) throw Error(response?.error || '无法读取挂载库同步设置。');
    return response;
  }

  type MountedSyncOp = 'rustSyncIndex' | 'rustSyncExportOps' | 'rustSyncApplyOps' | 'rustSyncCursor' | 'rustSyncConflictsList'
    | 'rustSyncConflictDetail' | 'rustSyncScheduleResolve' | 'rustSyncTreeConflicts' | 'rustSyncTreeResolve'
    | 'rustSyncContentConflicts' | 'rustSyncContentResolve'
    | 'rustSettingsSyncExport' | 'rustSettingsSyncReceive' | 'rustSettingsSyncConflicts' | 'rustSettingsSyncResolveConflict'
    | 'rustDeckSyncExport' | 'rustDeckSyncReceive' | 'rustDeckSyncConflicts' | 'rustDeckSyncResolveConflict'
    | 'rustClearMarkersCollect' | 'rustClearMarkersApply' | 'rustClearRatingsList' | 'rustClearRatingsResolve'
    | 'rustClearDecisionsCollect' | 'rustClearDecisionsApply';

  function mountedSyncOp(op: MountedSyncOp, args?: Record<string, unknown>) {
    if (!isMountedLibrary()) throw Error('仅挂载资料库支持同步操作。');
    const bridge = native[op];
    if (!bridge || !storageSession || libraryUnavailable) throw Error('无法确认当前挂载资料库。');
    const response = JSON.parse(bridge.call(native, JSON.stringify({ ...args, storageSession })));
    if (response?.error) throw Error(response.error);
    return response;
  }

  function isIndependentLibrary(): boolean {
    if (native.rustSyncStatus) return mountedSyncStatus().sync.independent === true;
    if (!native.syncStatus) return true;
    try {
      const parsed = JSON.parse(native.syncStatus());
      const sync = parsed?.sync;
      if (sync?.enabled === true || sync?.independent === false) return false;
      return true;
    } catch {
      return true;
    }
  }

  function snapshotScheduleState(card: StoredCard) {
    const isCloze = card.kind === 'cloze' || Object.keys(card.state || {}).length > 0;
    const st = card.kind === 'cloze' && !Object.keys(card.state || {}).length ? {
      cardId: card.id, state: 0, reps: 0, lapses: 0, learningStep: 0, scheduledDays: 0,
      stability: 0, difficulty: 0, dueAt: new Date(card.dueAt || Date.now()).toISOString(),
      lastReviewAt: null, scheduleStatus: 'new', dayLearning: 0,
    } : card.state || {};
    const tags = Array.isArray(card.tags) ? card.tags : [];
    return {
      reading: {
        enabled: Number(Boolean(card.readingEnabled)),
        due_at: card.readingDueAt ?? 0,
        interval_ms: card.readingIntervalMs ?? 0,
        reps: card.readingReps ?? 0,
        last_read_at: card.readingLastAt ?? null,
      },
      review: isCloze ? {
        enabled: Number(Boolean(card.enabled)),
        due_at: card.dueAt ?? 0,
        stage: Number(card.stage ?? 0),
        state: JSON.stringify(st),
        algorithm_version: card.algorithmVersion || 'ts-fsrs/6.0.0:FSRS-6',
        day_learning: Number((st as any).dayLearning ?? 0),
      } : null,
      ...(tags.includes('later') ? { later: true } : {}),
      leech: tags.includes('leech'),
      hold: tags.includes('hold'),
      buried: tags.includes('buried') || Boolean(card.buriedUntil),
    };
  }

  function queueSnapshotScheduleOp(before: StoredCard, after: StoredCard, now: number, operation: string) {
    if (!native.queueOp || isIndependentLibrary()) return;
    try {
      native.queueOp(JSON.stringify({
        id: 'schedule:' + uuid(),
        kind: 'schedule',
        nodeId: after.id,
        reviewedAt: now,
        beforeState: JSON.stringify(snapshotScheduleState(before)),
        afterState: JSON.stringify(snapshotScheduleState(after)),
        details: JSON.stringify({ action: 'queue', groupId: uuid(), operation, category: 'operation' }),
        rating: null,
        action: 'queue',
        algorithmVersion: null,
        undoneAt: null,
      }));
    } catch { /* 缺少同步依据时保留本机变更 */ }
  }

  function queueRescheduleOps(beforeDb: OfflineDbState, afterDb: OfflineDbState, changes: RescheduleCardChange[], now: number) {
    if (!native.queueOp || isIndependentLibrary() || !changes.length) return;
    const beforeMap = new Map(beforeDb.cards.map((c) => [c.id, c]));
    const afterMap = new Map(afterDb.cards.map((c) => [c.id, c]));
    for (const ch of changes) {
      const b = beforeMap.get(ch.id);
      const a = afterMap.get(ch.id);
      if (b && a) queueSnapshotScheduleOp(b, a, now, 'reschedule');
    }
  }

  function cleanupExpiredBuriedTags(now: number) {
    const settings = normalizeSettings(db.settings);
    const today = dayStartMs(now, settings.dayStartHour);
    if (lastBuriedCleanupDay === today) return;
    let changed = false;
    const nextCards = db.cards.map((card) => {
      const reviewBuried = Number(card.buriedUntil || 0);
      const readingBuried = Number(card.readingBuriedUntil || 0);
      const activeDeadline = card.kind === 'cloze' && card.enabled ? reviewBuried : readingBuried;
      const dropTag = card.tags.includes('buried') && activeDeadline <= now;
      const clearReview = reviewBuried > 0 && reviewBuried <= now;
      const clearReading = readingBuried > 0 && readingBuried <= now;
      if (!dropTag && !clearReview && !clearReading) return card;
      changed = true;
      return {
        ...card,
        ...(dropTag ? { tags: card.tags.filter((t) => t !== 'buried') } : {}),
        ...(clearReview ? { buriedUntil: 0 } : {}),
        ...(clearReading ? { readingBuriedUntil: 0 } : {}),
      };
    });
    if (changed) {
      const next = { ...db, cards: nextCards };
      saveSnapshot(JSON.stringify(next));
      db = next;
    }
    lastBuriedCleanupDay = today;
  }
  function parseDbObject(parsed: any, afterSync = false): OfflineDbState {
    const isPlainObject = (v: unknown): v is Record<string, unknown> => Boolean(v && typeof v === 'object' && !Array.isArray(v));
    const arrayKeys = ['cards', 'folders', 'systemFolders', 'decks', 'relations', 'prerequisites', 'logs', 'readingLogs', 'operationLogs', 'offlineTrash'];
    if (!isPlainObject(parsed) ||
      (afterSync && !Array.isArray(parsed.cards)) ||
      arrayKeys.some(key => key in parsed && (!Array.isArray(parsed[key]) || (parsed[key] as unknown[]).some(item => !isPlainObject(item)))) ||
      ('deckSettings' in parsed && parsed.deckSettings !== undefined && !isPlainObject(parsed.deckSettings))) {
      throw Error('本机快照无法读取，请检查后重试。');
    }
    const cardIds = new Set<string>();
    const cards: StoredCard[] = Array.isArray(parsed.cards)
      ? parsed.cards.map((card: any) => {
          if (typeof card.id !== 'string' || !card.id.trim() || cardIds.has(card.id) ||
            ('tags' in card && !Array.isArray(card.tags))) {
            throw Error('本机快照无法读取，请检查后重试。');
          }
          cardIds.add(card.id);
          return 'tags' in card ? card : { ...card, tags: [] };
        })
      : [];
    return {
      ...parsed,
      decks: Array.isArray(parsed.decks) && parsed.decks.length
        ? parsed.decks
        : [{ id: DEFAULT_REVIEW_DECK_ID, parentId: null, title: '默认牌组', position: -999999 }],
      folders: Array.isArray(parsed.folders)
        ? parsed.folders
        : [{ id: 'folder:unfiled', parentId: null, title: explicitDefaultFolderName(parsed.settings) || '默认', position: -999999 }],
      systemFolders: Array.isArray(parsed.systemFolders) && parsed.systemFolders.length
        ? parsed.systemFolders
        : [{ id: 'system-folder:default', parentId: null, title: '默认', position: -999999 }],
      cards,
      relations: Array.isArray(parsed.relations) ? parsed.relations : [],
      prerequisites: Array.isArray(parsed.prerequisites) ? parsed.prerequisites : [],
      settings: parsed.settings,
      readingLogs: Array.isArray(parsed.readingLogs) ? parsed.readingLogs : [],
      logs: Array.isArray(parsed.logs) ? parsed.logs : [],
      operationLogs: Array.isArray(parsed.operationLogs) ? parsed.operationLogs : [],
      deckSettings: isPlainObject(parsed.deckSettings) ? parsed.deckSettings : {},
    };
  }

  function loadDb(afterSync = false, hydrateScale = false): OfflineDbState {
    cachedScaleRev = null;
    let raw: string;
    // 关系型模式：按需以关系表最新数据重建 db（含手机端新复习、新建卡、关系/先修与历史日志），避免再冗余读取一遍整库快照
    if (hydrateScale && native.scaleExportDb) {
      const exported = native.scaleExportDb();
      if (!exported) throw Error('关系库读取失败，请重试。');
      raw = exported;
      writeBase = raw;
    } else {
      raw = native.loadSnapshot();
    }
    const parsed = raw ? JSON.parse(raw) : {};
    return parseDbObject(parsed, afterSync);
  }

  function persistEdit(id: string, next: OfflineDbState) {
    const json = JSON.stringify(next);
    saveSnapshot(json, 'edit', id);
  }

  function persistDb() {
    saveSnapshot(JSON.stringify(db));
  }

  /** 按牌组的有效参数取调度器；参数相同的牌组共用一份。 */
  function schedulerFor(deckId: string | null, profileSource?: ScaleStudyConfig) {
    const profiles = reviewProfiles(profileSource ?? db);
    const settings = profiles.resolve(deckId);
    const dayStartHour = profiles.settings.dayStartHour;
    const key = `${dayStartHour}|${JSON.stringify(settings)}`;
    let cached = schedulerCache.get(key);
    if (!cached) {
      cached = buildScheduler(settings, dayStartHour);
      schedulerCache.set(key, cached);
    }
    return cached;
  }

  // 体系位置与待办位置相互独立。无体系位置的旧卡保留原先的相对顺序。
  function systemOrder(a: StoredCard, b: StoredCard) {
    if (a.systemPosition == null) return b.systemPosition == null ? 0 : 1;
    if (b.systemPosition == null) return -1;
    return a.systemPosition - b.systemPosition || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0);
  }

  function nextSystemPosition(folderId: string, parentId: string | null, excludeId?: string): number {
    let max = 0;
    for (const c of db.cards) {
      if (c.id === excludeId) continue;
      if (c.systemFolderId === folderId && (c.systemParentId ?? null) === parentId) {
        const pos = Number(c.systemPosition ?? 0);
        if (Number.isFinite(pos) && pos > max) max = pos;
      }
    }
    return max + 1;
  }

  function getCard(id: string): StoredCard | undefined {
    return db.cards.find((c) => c.id === id);
  }

  function deckSubtree(deckId: string | null): Set<string> | null {
    if (!deckId || deckId === '__all__') return null;
    const children = new Map<string | null, string[]>();
    for (const d of db.decks) {
      const list = children.get(d.parentId) || [];
      list.push(d.id);
      children.set(d.parentId, list);
    }
    const set = new Set<string>();
    const stack = [deckId];
    while (stack.length) {
      const cur = stack.pop()!;
      if (set.has(cur)) continue;
      set.add(cur);
      for (const ch of children.get(cur) || []) stack.push(ch);
    }
    return set;
  }

  function isCardDue(card: StoredCard, now: number, ahead = normalizeSettings(db.settings).learnAheadMinutes, graph = dependencies(db, now)): boolean {
    if (card.kind !== 'cloze' || !card.enabled || card.reviewEligible === false) return false;
    if (card.tags.includes('hold')) return false;
    if (card.buriedUntil > now) return false;
    if (graph.blocked.has(card.id)) return false;
    if (card.stage === 0) return (card.dueAt ?? 0) <= now;
    const learnAhead = (card.stage === 1 || card.stage === 3) && !card.state?.dayLearning ? ahead * 60000 : 0;
    return card.dueAt <= now + learnAhead;
  }

  // 一次同步计数内只共享索引。各作用域的剩余额度、排序和队列仍独立计算。
  function reviewIndexes(now: number) {
    return { graph: dependencies(db, now), deckIds: reviewDeckIds(db) };
  }

  function candidates(scope: Set<string> | null, now: number, indexes = reviewIndexes(now)) {
    const ahead = normalizeSettings(db.settings).learnAheadMinutes;
    const { graph, deckIds } = indexes;
    const due = db.cards.filter(c => (!scope || scope.has(c.deckId)) && isCardDue(c, now, ahead, graph));
    return graph.ordered(reviewQueue(db, now, scope, due, deckIds));
  }

  function countsForScope(scope: Set<string> | null, now: number, indexes = reviewIndexes(now)) {
    let n = 0;
    let l = 0;
    let r = 0;
    const total = db.cards.filter(c => c.kind === 'cloze' && (!scope || scope.has(c.deckId))).length;
    for (const c of candidates(scope, now, indexes)) {
      if (c.stage === 0) n += 1;
      else if (c.stage === 1 || c.stage === 3) l += 1;
      else if (c.stage === 2) r += 1;
    }
    return { new: n, learning: l, review: r, total };
  }

  function formatTags(card: StoredCard) {
    return (card.tags || []).map((raw) => ({
      raw,
      label: raw === 'leech' && card.lapses > 0 ? `leech(${card.lapses})` : tagLabel(raw),
    }));
  }

  function folderPathOf(list: Array<{ id: string; parentId: string | null; title: string }>, targetId: string | null | undefined): string | null {
    if (!targetId) return null;
    const byId = new Map(list.map((item) => [item.id, item]));
    const parts: string[] = [];
    const seen = new Set<string>();
    let cur = byId.get(targetId);
    while (cur && !seen.has(cur.id)) {
      seen.add(cur.id);
      parts.unshift(cur.title);
      cur = cur.parentId ? byId.get(cur.parentId) : undefined;
    }
    return parts.length ? parts.join(' / ') : null;
  }

  function documentStamp(text: string): string {
    let hash = 0x811c9dc5;
    for (let i = 0; i < text.length; i++) {
      hash = Math.imul(hash ^ text.charCodeAt(i), 0x01000193);
    }
    return text.length.toString(36) + ':' + (hash >>> 0).toString(36);
  }

  function makeTextAnchor(
    text: string,
    start: number,
    end: number,
    section: 'question' | 'answer',
    highlight: 'extract' | 'cloze' | 'topic' | 'related' | 'prerequisite',
  ) {
    const quote = text.slice(start, end);
    if (!quote.trim() || start < 0 || end <= start || end > text.length) {
      throw Error('选中文字不能为空或超出正文范围。');
    }
    return {
      quote,
      prefix: text.slice(Math.max(0, start - 40), start),
      suffix: text.slice(end, Math.min(text.length, end + 40)),
      start,
      ranges: [{ start, end }],
      stamp: documentStamp(text),
      ...(section === 'answer' ? { section: 'answer' } : {}),
      highlight,
    };
  }

  function locateQuoteSpan(
    text: string,
    quote: string,
    hintStart?: number,
    hintEnd?: number,
    occurrence = 0,
  ): { start: number; end: number } | null {
    if (!quote || !quote.trim()) return null;
    if (
      typeof hintStart === 'number' &&
      typeof hintEnd === 'number' &&
      hintStart >= 0 &&
      hintEnd > hintStart &&
      hintEnd <= text.length &&
      text.slice(hintStart, hintEnd) === quote
    ) {
      return { start: hintStart, end: hintEnd };
    }
    const matches: Array<{ start: number; end: number }> = [];
    let pos = 0;
    while (pos <= text.length - quote.length) {
      const idx = text.indexOf(quote, pos);
      if (idx < 0) break;
      matches.push({ start: idx, end: idx + quote.length });
      pos = idx + 1;
    }
    if (matches.length) {
      return matches[Math.min(Math.max(0, occurrence), matches.length - 1)]!;
    }
    const trimmed = quote.trim();
    if (trimmed && trimmed !== quote) {
      const idx = text.indexOf(trimmed);
      if (idx >= 0) return { start: idx, end: idx + trimmed.length };
    }
    // 允许渲染后折叠空白与原 Markdown 空白/换行略有差异时做宽松匹配
    const tokens = trimmed.split(/\s+/).filter(Boolean).map((tok) => tok.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
    if (tokens.length > 1) {
      const rx = new RegExp(tokens.join('[\\s\\*`_~\\[\\]()>#-]*'));
      const m = rx.exec(text);
      if (m && m[0].length > 0) return { start: m.index, end: m.index + m[0].length };
    }
    return null;
  }

  function parseAnchorSpan(raw: unknown): {
    section: 'question' | 'answer';
    start: number;
    end: number;
    quote: string;
    highlight?: string;
  } | null {
    if (!raw || typeof raw !== 'object') return null;
    const obj = raw as Record<string, unknown>;
    const quote = typeof obj.quote === 'string' ? obj.quote : '';
    if (!quote.trim()) return null;
    const section = obj.section === 'answer' ? 'answer' : 'question';
    const ranges = Array.isArray(obj.ranges) ? obj.ranges : null;
    const first = ranges && ranges.length && ranges[0] && typeof ranges[0] === 'object' ? (ranges[0] as Record<string, unknown>) : null;
    const start = typeof first?.start === 'number' ? first.start : typeof obj.start === 'number' ? obj.start : 0;
    const end = typeof first?.end === 'number' ? first.end : start + quote.length;
    const highlight = typeof obj.highlight === 'string' ? obj.highlight : undefined;
    return { section, start, end, quote, highlight };
  }

  function collectCardHighlights(c: StoredCard) {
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
    for (const child of db.cards) {
      if (child.sourceId !== c.id || !child.anchor) continue;
      const span = parseAnchorSpan(child.anchor);
      if (!span) continue;
      const rawKind = span.highlight;
      const kind =
        rawKind === 'topic' || rawKind === 'extract' || rawKind === 'cloze'
          ? rawKind
          : child.kind === 'material'
            ? 'extract'
            : child.kind;
      items.push({
        section: span.section,
        start: span.start,
        end: span.end,
        quote: span.quote,
        kind,
        targetId: child.id,
        targetTitle: child.title || '未命名',
        targetKind: child.kind,
        relation: 'memory',
      });
    }
    for (const rel of db.relations) {
      if (rel.kind !== 'related' || rel.sourceId !== c.id || !rel.anchor) continue;
      const targetId = rel.parentId === c.id ? rel.childId : rel.parentId;
      const target = getCard(targetId);
      if (!target) continue;
      const span = parseAnchorSpan(rel.anchor);
      if (!span) continue;
      items.push({
        section: span.section,
        start: span.start,
        end: span.end,
        quote: span.quote,
        kind: 'related',
        targetId: target.id,
        targetTitle: target.title || '未命名',
        targetKind: target.kind,
        relation: 'related',
      });
    }
    for (const pre of db.prerequisites) {
      if (pre.dependentId === c.id && pre.dependentAnchor) {
        const target = getCard(pre.prerequisiteId);
        const span = parseAnchorSpan(pre.dependentAnchor);
        if (target && span) {
          items.push({
            section: span.section,
            start: span.start,
            end: span.end,
            quote: span.quote,
            kind: 'prerequisite',
            targetId: target.id,
            targetTitle: target.title || '未命名',
            targetKind: target.kind,
            relation: 'prerequisite',
          });
        }
      }
      if (pre.prerequisiteId === c.id && pre.prerequisiteAnchor) {
        const target = getCard(pre.dependentId);
        const span = parseAnchorSpan(pre.prerequisiteAnchor);
        if (target && span) {
          items.push({
            section: span.section,
            start: span.start,
            end: span.end,
            quote: span.quote,
            kind: 'prerequisite',
            targetId: target.id,
            targetTitle: target.title || '未命名',
            targetKind: target.kind,
            relation: 'prerequisite',
          });
        }
      }
    }
    if (Array.isArray(c.readingPoints)) {
      for (const rp of c.readingPoints) {
        if (!rp || typeof rp !== 'object') continue;
        const obj = rp as Record<string, unknown>;
        const section: 'question' | 'answer' = obj.section === 'answer' ? 'answer' : 'question';
        const bodyText = section === 'answer' ? (c.answer || '') : (c.content || '');
        const ranges = Array.isArray(obj.ranges) ? obj.ranges : null;
        const first = ranges && ranges.length && ranges[0] && typeof ranges[0] === 'object' ? (ranges[0] as Record<string, unknown>) : null;
        const start = typeof first?.start === 'number' ? first.start : typeof obj.start === 'number' ? obj.start : -1;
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
    return items;
  }

  function serializeReadingPoints(c: StoredCard) {
    if (!Array.isArray(c.readingPoints)) return [];
    const out: Array<{ id: string; name: string; section: 'question' | 'answer'; start: number; end: number; quote: string }> = [];
    for (const rp of c.readingPoints) {
      if (!rp || typeof rp !== 'object') continue;
      const obj = rp as Record<string, unknown>;
      const id = typeof obj.id === 'string' ? obj.id : '';
      if (!id) continue;
      const section: 'question' | 'answer' = obj.section === 'answer' ? 'answer' : 'question';
      const bodyText = section === 'answer' ? (c.answer || '') : (c.content || '');
      const ranges = Array.isArray(obj.ranges) ? obj.ranges : null;
      const first = ranges && ranges.length && ranges[0] && typeof ranges[0] === 'object' ? (ranges[0] as Record<string, unknown>) : null;
      const start = typeof first?.start === 'number' ? first.start : (typeof obj.start === 'number' ? obj.start : 0);
      const end = typeof first?.end === 'number' ? first.end : (typeof obj.end === 'number' ? obj.end : start);
      const quote = end > start && end <= bodyText.length ? bodyText.slice(start, end) : (typeof obj.quote === 'string' ? obj.quote : '');
      const name = typeof obj.name === 'string' && obj.name.trim() ? obj.name.trim() : (quote.trim().slice(0, 36) || '阅读点');
      out.push({ id, name, section, start, end, quote });
    }
    return out;
  }

  function serializeCardDetail(source: string | StoredCard) {
    const c = typeof source === 'string' ? getCard(source) : source;
    if (!c) return null;
    const now = Date.now();
    const deckTitle = c.kind === 'cloze'
      ? (db.decks.find((d) => d.id === c.deckId)?.title || '默认牌组')
      : null;
    const prereq = dependencies(db, now).details(c.id);
    const activeReviewLogs = db.logs.filter((l) => l.nodeId === c.id && !l.undoneAt);
    const activeReadingLogs = db.readingLogs.filter((l) => l.nodeId === c.id && !l.undoneAt);
    const lastReviewAt = activeReviewLogs.length ? Math.max(...activeReviewLogs.map((l) => l.reviewedAt)) : null;
    const lastReadAt = activeReadingLogs.length
      ? Math.max(...activeReadingLogs.map((l) => l.reviewedAt))
      : (typeof c.readingLastAt === 'number' ? c.readingLastAt : null);
    const lastReadAction = activeReadingLogs.length
      ? [...activeReadingLogs].sort((a, b) => b.reviewedAt - a.reviewedAt)[0]?.action
      : undefined;
    const laterCount = activeReadingLogs.filter((l) => l.action === 'later').length;
    const todoEnabled = !c.tags.includes('hold') && (c.readingEnabled ?? c.kind !== 'cloze') && !(c.kind === 'cloze' && c.enabled);
    const reviewBuried = c.buriedUntil > now;
    const todoBuried = (c.readingBuriedUntil || 0) > now;
    const continuableMemory = c.kind === 'cloze' && hasContinuableReviewMemory(c.state);
    const needsMemoryChoice =
      continuableMemory && !c.enabled && !c.tags.includes('hold') && (todoEnabled || lastReadAction === 'dismiss');
    return {
      id: c.id,
      kind: c.kind,
      folderId: c.folderId,
      systemFolderId: c.systemFolderId,
      systemParentId: c.systemParentId ?? null,
      title: c.title,
      revision: c.revision,
      contentUpdatedAt: Number(c.contentUpdatedAt || 0),
      content: c.content,
      answer: c.answer,
      contentHtml: renderMd(c.content),
      answerHtml: renderMd(c.answer),
      deckId: c.kind === 'cloze' ? c.deckId : null,
      deckTitle,
      priority: todoPriority(c),
      tags: formatTags(c),
      state: {
        enabled: c.enabled,
        reviewEnabled: c.kind === 'cloze' && c.enabled,
        todoEnabled,
        buried: reviewBuried || todoBuried,
        reviewBuried,
        todoBuried,
        hold: c.tags.includes('hold'),
        hasContinuableMemory: continuableMemory,
        needsMemoryChoice,
      },
      info: {
        kind: c.kind,
        revision: c.revision,
        contentUpdatedAt: c.contentUpdatedAt ? Number(c.contentUpdatedAt) : null,
        createdAt: c.createdAt || null,
        location: {
          todoPath: folderPathOf(displayTodoFolders(), c.folderId || 'folder:unfiled') || defaultTodoTitle(),
          deckPath: c.kind === 'cloze' ? (folderPathOf(db.decks, c.deckId) || deckTitle || '默认牌组') : null,
          systemPath: c.systemFolderId ? folderPathOf(db.systemFolders.map(displaySystemFolder), c.systemFolderId) : null,
        },
        review: c.kind === 'cloze' ? {
          enabled: Boolean(c.enabled),
          stage: c.stage,
          dueAt: c.dueAt ? Number(c.dueAt) : null,
          buriedUntil: reviewBuried ? Number(c.buriedUntil) : null,
          reps: typeof c.state?.reps === 'number' ? c.state.reps : activeReviewLogs.length,
          lapses: Number(c.lapses || 0),
          stabilityDays: typeof c.state?.stability === 'number' ? Number(c.state.stability) : null,
          difficultyScore: typeof c.state?.difficulty === 'number' ? Number(c.state.difficulty) : null,
          intervalDays: typeof c.state?.scheduled_days === 'number' ? Number(c.state.scheduled_days) : null,
          lastReviewAt,
        } : null,
        todo: {
          enabled: todoEnabled,
          dueAt: c.readingDueAt ? Number(c.readingDueAt) : null,
          buriedUntil: todoBuried ? Number(c.readingBuriedUntil) : null,
          reps: Number(c.readingReps || 0),
          laterCount,
          intervalDays: c.readingIntervalMs ? Math.max(0, Math.round(Number(c.readingIntervalMs) / DAY_MS)) : null,
          priority: todoPriority(c),
          lastReadAt,
        },
      },
      prerequisites: prereq,
      highlights: collectCardHighlights(c),
      readingPoints: serializeReadingPoints(c),
    };
  }

  async function applyFsrsToCard(c: StoredCard, rating: 1 | 2 | 3 | 4, now: number, eventId: string, repeatState?: string, durationMs?: number) {
    const sched = await schedulerFor(c.deckId || null);
    const profiles = reviewProfiles(db);
    const settings = profiles.settings;
    const profile = profiles.resolve(c.deckId || null);
    const lapsesBefore = Number(c.state?.lapses ?? c.lapses ?? 0);
    const prevLeech = c.tags.includes('leech');
    const prevReviewEnabled = c.enabled ? 1 : 0;
    const prevPushEnabled = (c.readingEnabled ?? c.kind !== 'cloze') ? 1 : 0;
    const prevPushDueAt = Math.round(Number(c.readingDueAt ?? 0));
    const prevPushIntervalMs = Number(c.readingIntervalMs ?? 0);
    const prevPushReps = Number(c.readingReps ?? 0);
    const prevPushLastReadAt = typeof c.readingLastAt === 'number' ? c.readingLastAt : null;

    const beforeState = c.state ? JSON.stringify(c.state) : 'null';
    const plan = gradePlan(db, c, sched, now);
    const scheduled = plan.grade(rating, repeatState);
    const stored = JSON.parse(scheduled.serializedState);
    db.logs.push({ eventId, ...(repeatState ? { shortTermRepeat: true } : {}), nodeId: c.id, reviewedAt: now, rating, lastInterval: c.state?.finalIntervalDays ?? c.state?.scheduledDays, beforeStage: c.stage, beforeDayLearning: c.state?.dayLearning ?? 0 });
    c.state = stored;
    c.algorithmVersion = plan.algorithmVersion;
    c.stage = scheduled.nextStage;
    c.dueAt = scheduled.dueAtMs;
    c.buriedUntil = 0;
    c.readingBuriedUntil = 0;
    c.tags = c.tags.filter((t) => t !== 'buried');
    c.lapses = scheduled.lapses;
    c.revision += 1;

    const threshold = profile.leechThreshold;
    let leechEffect: {
      previous: {
        tag: boolean;
        reviewEnabled: number;
        pushEnabled: number;
        pushDueAt: number;
        pushIntervalMs: number;
        pushReps: number;
        pushLastReadAt: number | null;
      };
      after: {
        tag: boolean;
        reviewEnabled: number;
        pushEnabled: number;
        pushDueAt: number;
        pushIntervalMs: number;
        pushReps: number;
        pushLastReadAt: number | null;
      };
    } | undefined;
    if (
      rating === 1 &&
      scheduled.lapses > lapsesBefore &&
      threshold > 0 &&
      scheduled.lapses >= threshold &&
      (scheduled.lapses - threshold) % Math.ceil(threshold / 2) === 0
    ) {
      if (!c.tags.includes('leech')) c.tags = [...c.tags, 'leech'];
      if (profile.leechAction === 'suspend') {
        const waitDays = Math.max(0, Math.round(Number(settings.newCardWaitDays) || 0));
        c.enabled = false;
        c.readingEnabled = true;
        c.readingDueAt = offsetStudyDayStart(now, settings.dayStartHour, waitDays);
        c.readingIntervalMs = 0;
        c.readingReps = 0;
        c.readingBuriedUntil = 0;
        c.readingPendingGrade = false;
        c.readingOrigin = todoOrigin(settings, true);
        delete c.readingLastAt;
      }
      leechEffect = {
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
          tag: c.tags.includes('leech'),
          reviewEnabled: c.enabled ? 1 : 0,
          pushEnabled: (c.readingEnabled ?? c.kind !== 'cloze') ? 1 : 0,
          pushDueAt: Math.round(Number(c.readingDueAt ?? 0)),
          pushIntervalMs: Number(c.readingIntervalMs ?? 0),
          pushReps: Number(c.readingReps ?? 0),
          pushLastReadAt: typeof c.readingLastAt === 'number' ? c.readingLastAt : null,
        },
      };
    }

    return {
      id: eventId,
      kind: 'fsrs',
      nodeId: c.id,
      reviewedAt: now,
      rating,
      algorithmVersion: plan.algorithmVersion,
      beforeState,
      afterState: JSON.stringify(stored),
      details: JSON.stringify({
        ...(repeatState ? { shortTermRepeat: true } : {}),
        ...(durationMs !== undefined ? { durationMs } : {}),
        ...(leechEffect ? { leechEffect } : {}),
      }),
      undoneAt: null,
    };
  }

  let shown: { token: string; at: number } | null = null;
  async function buildSnapshot() {
    if (!session) return null;
    const now = Date.now();
    cleanupExpiredBuriedTags(now);
    const settings = normalizeSettings(db.settings);
    const todayStart = dayStartMs(now, settings.dayStartHour);
    if (session.dayStart !== todayStart) {
      session.dayStart = todayStart;
      session.queue = [];
    }
    const { deckId } = session;
    const scope = deckSubtree(deckId);
    const deckTitle = deckId
      ? (db.decks.find((d) => d.id === deckId)?.title || '复习')
      : '全部牌组';

    const indexes = reviewIndexes(now);
    const { graph, deckIds } = indexes;
    const ahead = settings.learnAheadMinutes;

    const target = session.cycle && graph.target(session.cycle);
    if (!target) session.cycle = undefined;
    if (target) {
      const within = target.dueAt <= now + ahead * 60000;
      const chosen = within && reviewQueue(db, now, scope, [target], deckIds).length ? target.id : null;
      if (session.current !== chosen) session.token = uuid();
      session.current = chosen;
    } else if (
      !session.current ||
      !getCard(session.current) ||
      (scope && !scope.has(getCard(session.current)!.deckId)) ||
      !isCardDue(getCard(session.current)!, now, ahead, graph)
    ) {
      let chosen: string | null = null;
      // Step A: 已到期的当日短期学习卡优先，避免插队打断回炉节奏。
      const urgentLearning = db.cards
        .filter(
          (c) =>
            (!scope || scope.has(c.deckId)) &&
            (c.stage === 1 || c.stage === 3) &&
            !c.state?.dayLearning &&
            (c.dueAt ?? 0) <= now &&
            isCardDue(c, now, ahead, graph),
        )
        .sort(
          (a, b) =>
            (Number(a.state?.reps ?? 0) === 0 ? 1 : 0) - (Number(b.state?.reps ?? 0) === 0 ? 1 : 0) ||
            (a.dueAt ?? 0) - (b.dueAt ?? 0) ||
            Number(a.state?.learningStep ?? 0) - Number(b.state?.learningStep ?? 0) ||
            (a.id < b.id ? -1 : a.id > b.id ? 1 : 0),
        );
      if (urgentLearning.length > 0) {
        chosen = urgentLearning[0].id;
      }
      // Step B: 按会话队列逐张弹出，保留 mixed 穿插比例；队空时最多重建一次。
      if (!chosen) {
        for (let pass = 0; pass < 2 && !chosen; pass += 1) {
          if (session.queue.length === 0) {
            session.queue = candidates(scope, now, indexes)
              .filter((c) => (c.dueAt ?? 0) <= now)
              .map((c) => c.id);
          }
          while (session.queue.length > 0) {
            const nextId = session.queue.shift()!;
            const c = getCard(nextId);
            if (
              c &&
              (!scope || scope.has(c.deckId)) &&
              (c.dueAt ?? 0) <= now &&
              isCardDue(c, now, ahead, graph) &&
              reviewQueue(db, now, scope, [c], deckIds).length > 0
            ) {
              chosen = nextId;
              break;
            }
          }
        }
      }
      // Step C: 提前学习只在当前到期队列为空时使用，优先避开 10 秒内刚评过的同卡。
      if (!chosen) {
        const aheadList = candidates(scope, now, indexes).filter((c) => (c.dueAt ?? 0) > now);
        const preferred = aheadList.find(
          (c) => !(c.id === session!.lastGradedId && session!.lastGradedAt && now - session!.lastGradedAt < 10000),
        );
        chosen = (preferred ?? aheadList[0])?.id ?? null;
      }
      session.current = chosen;
      session.token = uuid();
    }

    let item: any = null;
    if (session.current) {
      const c = getCard(session.current)!;
      const sched = await schedulerFor(c.deckId || null);
      const plan = gradePlan(db, c, sched, now);
      const previews: Record<number, string> = {};
      for (const r of [1, 2, 3, 4] as const) {
        const member = session.cycle?.members.get(c.id);
        const result = plan.grade(r, member?.returnState ?? (r === 1 ? member?.state : undefined));
        previews[r] = formatPreviewText(result.dueAtMs, result.finalIntervalDays, now);
      }
      if (shown?.token !== session.token) shown = {token: session.token, at: Date.now()};
      item = {
        id: c.id,
        token: session.token,
        kind: 'fsrs',
        isTest: true,
        title: c.title,
        state: c.stage === 0 ? 'new' : c.stage === 2 ? 'review' : 'learning',
        revision: c.revision,
        previews,
        card: serializeCardDetail(c.id),
      };
    }

    return {
      sessionId: session.id,
      folderId: session.deckId,
      deckTitle,
      completed: session.completed,
      canUndo: undoStack.length > 0,
      counts: countsForScope(scope, now, indexes),
      item,
    };
  }

  function buildMemoryTree(cardId: string, branch: string) {
    const current = getCard(cardId);
    if (!current) return { rows: [] };
    const rows: any[] = [];
    if (branch === 'prerequisite') {
      const parents = db.prerequisites
        .filter((p) => p.prerequisiteId === cardId)
        .map((p) => getCard(p.dependentId))
        .filter((c): c is StoredCard => Boolean(c));
      const children = db.prerequisites
        .filter((p) => p.dependentId === cardId)
        .map((p) => getCard(p.prerequisiteId))
        .filter((c): c is StoredCard => Boolean(c));
      for (const p of parents) {
        rows.push({ id: p.id, title: p.title, kind: p.kind, role: 'parent', depth: 0, prerequisiteDirection: 'requiredBy' });
      }
      rows.push({ id: current.id, title: current.title, kind: current.kind, role: 'current', depth: 0 });
      for (const ch of children) {
        rows.push({ id: ch.id, title: ch.title, kind: ch.kind, role: 'child', depth: 1, prerequisiteDirection: 'requires' });
      }
      return { rows };
    }
    if (branch === 'related') {
      rows.push({ id: current.id, title: current.title, kind: current.kind, role: 'current', depth: 0 });
      for (const rel of db.relations) {
        if (rel.kind !== 'related') continue;
        const otherId = rel.parentId === cardId ? rel.childId : rel.childId === cardId ? rel.parentId : null;
        if (!otherId) continue;
        const other = getCard(otherId);
        if (!other || other.tags.includes('hold')) continue;
        const role = rel.relatedRole;
        const reverse = role === 'parent' ? 'child' : role === 'child' ? 'parent' : role;
        rows.push({ id: other.id, title: other.title, kind: other.kind,
          role: (rel.parentId === cardId ? role : reverse) || 'related', depth: 1, arrow: true });
      }
      return { rows };
    }
    // 关联树的显式边与待办、体系目录分开，不能把目录嵌套当作先修。
    const visible = db.cards.filter(c => !c.tags.includes('hold'));
    if (branch === 'system') visible.sort(systemOrder);
    const cards = new Map(visible.map(c => [c.id, c]));
    const parents = new Set<string>();
    const children = new Set<string>();
    const siblings = new Set<string>();
    if (branch === 'memory') {
      for (const link of db.relations) {
        if (link.kind === 'memory') {
          if (link.childId === cardId) parents.add(link.parentId);
          if (link.parentId === cardId) children.add(link.childId);
        } else if (link.kind === 'sibling') {
          if (link.parentId === cardId) siblings.add(link.childId);
          if (link.childId === cardId) siblings.add(link.parentId);
        }
      }
      for (const link of db.relations) {
        if (link.kind === 'memory' && parents.has(link.parentId)) siblings.add(link.childId);
      }
    } else {
      const key = branch === 'system' ? 'systemParentId' : 'parentId';
      const parent = current[key];
      if (parent && cards.has(parent)) parents.add(parent);
      for (const c of cards.values()) {
        if (c[key] === current.id) children.add(c.id);
        const folder = branch === 'system' ? 'systemFolderId' : 'folderId';
        if (parent ? c[key] === parent : !c[key] && current[folder] && c[folder] === current[folder]) siblings.add(c.id);
      }
    }
    const seen = new Set([current.id]);
    const add = (ids: Set<string>, role: string, depth: number) => {
      for (const id of ids) {
        const c = cards.get(id);
        if (!c || seen.has(id)) continue;
        seen.add(id);
        rows.push({ id, title: c.title, kind: c.kind, role, depth });
      }
    };
    if (branch !== 'memory') {
      const key = branch === 'system' ? 'systemParentId' : 'parentId';
      const chain: StoredCard[] = [];
      let cursor = current[key];
      while (cursor && !seen.has(cursor)) {
        const item = cards.get(cursor);
        if (!item) break;
        seen.add(cursor);
        chain.push(item);
        cursor = item[key];
      }
      for (const item of chain.reverse()) {
        rows.push({ id: item.id, title: item.title, kind: item.kind, role: 'parent', depth: rows.length });
      }
    } else add(parents, 'parent', 0);
    const depth = branch === 'memory' ? Math.min(rows.length, 1) : rows.length;
    rows.push({ id: current.id, title: current.title, kind: current.kind, role: 'current', depth });
    add(children, 'child', depth + 1);
    add(siblings, 'sibling', depth);
    return { rows };
  }

  // ===== 三区目录操作：长按菜单的重命名 / 新建子级 / 删除 + 撤销 / 移动 =====
  // 待办节点由原生回收站保存。体系和牌组只移除容器。
  type ZoneName = 'todo' | 'system' | 'review';
  const zoneUndo: Array<{ token: string; at: number; title: string; trash?: boolean; restore: () => void }> = [];
  const UNDO_TTL_MS = 5 * 60 * 1000;

  const zoneList = (zone: ZoneName): StoredFolder[] =>
    zone === 'todo' ? db.folders : zone === 'system' ? db.systemFolders : db.decks;

  const zoneDefaultId = (zone: ZoneName): string =>
    zone === 'todo' ? 'folder:unfiled' : zone === 'system' ? 'system-folder:default' : DEFAULT_REVIEW_DECK_ID;

  function zoneDescendants(zone: ZoneName, id: string): string[] {
    const list = zoneList(zone);
    const out: string[] = [];
    const stack = [id];
    while (stack.length) {
      const cur = stack.pop()!;
      for (const item of list) {
        if (item.parentId === cur && !out.includes(item.id)) {
          out.push(item.id);
          stack.push(item.id);
        }
      }
    }
    return out;
  }

  function zoneRename(input: { zone: ZoneName; id: string; title: string }) {
    const item = zoneList(input.zone).find((x) => x.id === input.id);
    if (!item) throw new Error('对象不存在。');
    const title = String(input.title || '').trim();
    if (!title) throw new Error('名称不能为空。');
    if (fixedFolder(input.zone, item)) throw Error('默认容器不能重命名。');
    const old = item.title;
    item.title = nextUniqueName(title, zoneList(input.zone).filter(f => f.id !== item.id && f.parentId === item.parentId).map(f => f.title));
    try { persistDb(); } catch (error) { item.title = old; throw error; }
    return { ok: true, title: item.title };
  }

  function zoneCreate(input: { zone: ZoneName; parentId?: string | null; title: string }, persist = true) {
    const title = String(input.title || '').trim();
    if (!title) throw new Error('名称不能为空。');
    const list = zoneList(input.zone);
    if (input.parentId && !list.some((x) => x.id === input.parentId)) throw Error('上级目录已变化，请刷新重试。');
    const parentId = input.parentId || null;
    const prefix = input.zone === 'review' ? 'review-deck:' : input.zone === 'system' ? 'system-folder:' : 'folder:';
    const id = `${prefix}${uuid()}`;
    const position = list.reduce((max, x) => Math.max(max, Number(x.position) || 0), 0) + 1;
    const unique = nextUniqueName(title, list.filter(f => (f.parentId ?? null) === parentId).map(f => f.title));
    list.push({ id, parentId, title: unique, position });
    try { if (persist) persistDb(); } catch (error) { list.pop(); throw error; }
    return { ok: true, id, title: unique };
  }

  function trashChange(id: string, title: string, folder: boolean, single: boolean, ids?: string[]) {
    if (!native.manageLibrary || !native.listLibraries) throw Error('请更新安卓资料库组件。');
    const library = JSON.parse(native.listLibraries()).activeId;
    function apply(action: string, value: string) {
      if (pendingOperations > 1) throw Error('其他操作进行中，请稍后重试。');
      const result = JSON.parse(native.manageLibrary!(action, library, value));
      if (result.error) throw Error(result.error);
      session = todoSession = null;
      scaleReviewSession = scaleTodoSession = null;
      invalidateScaleRevCache();
      undoStack.length = 0;
      statsResultCache.clear();
      lastBuriedCleanupDay = 0;
      if (isMountedLibrary()) return;
      snapshotUnavailable = true;
      db = loadDb(true);
      dbHydratedRev = null;
      snapshotUnavailable = false;
    }
    apply('trashMove', JSON.stringify(ids ? { ids } : {id, folder, single}));
    if (ids) return {ok: true, undoToken: '', title};
    const token = uuid();
    zoneUndo.push({token, title, at: Date.now(), trash: true, restore: () => apply('trashRestore', id)});
    while (zoneUndo.length > 8) zoneUndo.shift();
    return {ok: true, undoToken: token, title};
  }

  function fixedFolder(zone: ZoneName, folder: StoredFolder) {
    return folder.id === zoneDefaultId(zone) || (zone === 'todo' && folder.parentId === 'folder:unfiled' && ['日记', '恢复'].includes(folder.title));
  }

  function zoneRemove(input: { zone: ZoneName; id: string; single?: boolean }) {
    const list = zoneList(input.zone);
    const item = list.find((x) => x.id === input.id);
    if (!item) throw new Error('对象不存在。');
    if (fixedFolder(input.zone, item) && (input.zone !== 'todo' || input.single))
      throw new Error(input.zone === 'review' ? '默认牌组不能删除。' : '默认文件夹不能删除。');
    if (input.zone === 'todo') {
      if (fixedFolder('todo', item) && (item.id !== 'folder:unfiled' || list.some(f => f.parentId === item.id && fixedFolder('todo', f)))) {
        throw Error('此版本的旧库暂不支持保留附属文件夹的清空。');
      }
      return trashChange(input.id, item.title, true, !!input.single);
    }
    const ids = input.single ? [input.id] : [input.id, ...zoneDescendants(input.zone, input.id)];
    const hasAffectedCards = db.cards.some(card => ids.includes(input.zone === 'system' ? card.systemFolderId || '' : card.deckId));
    if (hasAffectedCards && !list.some(folder => folder.id === zoneDefaultId(input.zone))) throw Error('缺少默认容器。');
    const promoted = input.single ? list.filter(folder => folder.parentId === item.id) : [];
    for (const child of promoted) child.parentId = item.parentId;
    const removedFolders = list.filter((x) => ids.includes(x.id)).map((x) => ({ ...x }));
    const movedCards: Array<{ id: string; systemFolderId?: string; systemParentId?: string | null; deckId?: string }> = [];
    for (const card of db.cards) {
      if (input.zone === 'system' && card.systemFolderId && ids.includes(card.systemFolderId)) {
        movedCards.push({ id: card.id, systemFolderId: card.systemFolderId, systemParentId: card.systemParentId ?? null });
        card.systemFolderId = zoneDefaultId('system');
        card.systemParentId = null;
      } else if (input.zone === 'review' && ids.includes(card.deckId)) {
        movedCards.push({ id: card.id, deckId: card.deckId });
        card.deckId = zoneDefaultId('review');
      }
    }
    if (input.zone === 'system') db.systemFolders = db.systemFolders.filter((x) => !ids.includes(x.id));
    const removedSettings = Object.fromEntries(Object.entries(db.deckSettings).filter(([id]) => ids.includes(id)));
    const removedEdited = Object.fromEntries(Object.entries(db.deckEdited ?? {}).filter(([id]) => ids.includes(id)));
    if (input.zone === 'review') {
      db.decks = db.decks.filter((x) => !ids.includes(x.id));
      for (const id of ids) {
        delete db.deckSettings[id];
        if (db.deckEdited) delete db.deckEdited[id];
      }
      schedulerCache.clear();
    }
    persistDb();
    if (input.zone === 'review') clearReviewQueue();

    const token = `undo-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 7)}`;
    zoneUndo.push({
      token,
      at: Date.now(),
      title: item.title,
      restore: () => {
        const target = zoneList(input.zone);
        const children = promoted.map(child => target.find(folder => folder.id === child.id));
        if (children.some(child => !child || child.parentId !== item.parentId)) throw Error('下级分类已变化，无法撤销。');
        for (const child of children) child!.parentId = item.id;
        for (const folder of removedFolders) if (!target.some((x) => x.id === folder.id)) target.push(folder);
        for (const patch of movedCards) {
          const card = getCard(patch.id);
          if (!card) continue;
          if (patch.systemFolderId !== undefined) card.systemFolderId = patch.systemFolderId;
          if (patch.systemParentId !== undefined) card.systemParentId = patch.systemParentId;
          if (patch.deckId !== undefined) card.deckId = patch.deckId;
        }
        if (input.zone === 'review') {
          Object.assign(db.deckSettings, removedSettings);
          if (Object.keys(removedEdited).length) db.deckEdited = { ...db.deckEdited, ...removedEdited };
          schedulerCache.clear();
          clearReviewQueue();
        }
      },
    });
    while (zoneUndo.length > 8) zoneUndo.shift();
    return { ok: true, undoToken: token, title: item.title };
  }

  function zoneUndoRemove(input: { token: string }) {
    const index = zoneUndo.findIndex((entry) => entry.token === input.token);
    if (index < 0) throw new Error('这次删除已经无法撤销了。');
    const entry = zoneUndo[index];
    if (Date.now() - entry.at > UNDO_TTL_MS) throw new Error('这次删除已经无法撤销了。');
    entry.restore();
    if (!entry.trash) persistDb();
    zoneUndo.splice(index, 1);
    return { ok: true, title: entry.title };
  }

  function prepareRetention(card: StoredCard, hold: boolean, now: number) {
    const updated = withRetention(card, hold);
    if (updated !== card && !hold && card.retentionSource === 'convertedReview') {
      const settings = normalizeSettings(db.settings);
      updated.readingOrigin = todoOrigin(settings);
      updated.readingDueAt = offsetStudyDayStart(now, settings.dayStartHour, settings.newCardWaitDays);
      updated.readingReps = 0;
      updated.readingIntervalMs = 0;
      delete updated.readingLastAt;
    }
    return updated;
  }

  function removeCard(input: string | { id: string; single?: boolean }) {
    const id = typeof input === 'string' ? input : input.id;
    if (isMountedLibrary()) {
      let title = id;
      try {
        const raw = native.scaleCardGet ? JSON.parse(native.scaleCardGet(id)) : null;
        if (raw && typeof raw.title === 'string' && raw.title) title = raw.title;
      } catch { /* 标题读取失败时用 id 兜底。 */ }
      return trashChange(id, title, false, typeof input !== 'string' && !!input.single);
    }
    const card = getCard(id);
    if (!card) throw Error('卡片不存在。');
    return trashChange(id, card.title, false, typeof input !== 'string' && !!input.single);
  }

  function moveCard(input: { cardId: string; folderId?: string; containerId?: string; deckId?: string }) {
    if (input.deckId !== undefined) {
      return moveNode({ zone: 'review', id: input.cardId, folder: false, target: input.deckId || null });
    }
    const system = input.containerId !== undefined;
    return moveNode({ zone: system ? 'system' : 'todo', id: input.cardId, folder: false,
      target: (system ? input.containerId : input.folderId) || null });
  }

  function moveNode(input: { zone: ZoneName; id: string; folder: boolean; target: string | null; mode?: 'child' | 'sibling' | 'parent' }, saveTodo = persistDb) {
    const { zone, id, target } = input;
    const mode = input.mode === 'sibling' || input.mode === 'parent' ? input.mode : 'child';
    if (!['todo', 'system', 'review'].includes(zone)) throw Error('区域无效');
    const list = zoneList(zone);
    if (input.folder) {
      if (target !== null && !list.some(f => f.id === target)) throw Error('请选择有效的目标目录');
      const folder = list.find(f => f.id === id);
      if (!folder || fixedFolder(zone, folder)) throw Error('该目录不能移动');
      if (target && (target === id || zoneDescendants(zone, id).includes(target))) throw Error('不能移到自身或下级');
      const parent = folder.parentId;
      const title = folder.title;
      folder.title = nextUniqueName(title, list.filter(f => f.id !== id && (f.parentId ?? null) === target).map(f => f.title));
      folder.parentId = target;
      try { persistDb(); } catch (err) { folder.parentId = parent; folder.title = title; throw err; }
      if (zone === 'review') clearReviewQueue();
      return { ok: true };
    }
    if (zone === 'review') {
      const root = getCard(id);
      if (!root || root.kind !== 'cloze') throw Error('请选择检测卡。');
      if (root.tags.includes('hold')) throw Error('处于留存判断的卡片请先取消留存判断后再移动。');
      if (!target || !db.decks.some((d) => d.id === target)) throw Error('请选择有效的目标牌组。');
      if (root.deckId === target) return { ok: true };
      const prevDeckId = root.deckId;
      root.deckId = target;
      try { persistDb(); } catch (err) { root.deckId = prevDeckId; throw err; }
      clearReviewQueue();
      if (session) {
        const scope = deckSubtree(session.deckId);
        if (session.current === root.id && scope && !scope.has(target)) {
          session.current = null;
        }
        if (session.cycle?.members.has(root.id)) {
          session.cycle = undefined;
        }
      }
      return { ok: true };
    }
    if (zone === 'system') {
      const root = getCard(id);
      if (!root) throw Error('卡片不存在。');
      if (root.tags.includes('hold')) throw Error('处于留存判断的卡片请先取消留存判断后再移动。');
      if (!root.systemFolderId && root.kind !== 'material') throw Error('仅提取卡可加入体系区。');
      let newFolderId: string;
      let newParentId: string | null;
      if (target && db.systemFolders.some((f) => f.id === target)) {
        newFolderId = target;
        newParentId = null;
      } else {
        const targetCard = target ? getCard(target) : undefined;
        if (targetCard && Boolean(targetCard.systemFolderId) && !targetCard.tags.includes('hold')) {
          if (targetCard.id === root.id) throw Error('无法移动到自身或自己的下级。');
          let cur: StoredCard | undefined = targetCard;
          const seen = new Set<string>();
          while (cur && !seen.has(cur.id)) {
            if (cur.id === root.id) throw Error('无法移动到自身或自己的下级。');
            seen.add(cur.id);
            cur = cur.systemParentId ? getCard(cur.systemParentId) : undefined;
          }
          newFolderId = targetCard.systemFolderId!;
          if (mode === 'sibling') {
            newParentId = targetCard.systemParentId || null;
          } else if (mode === 'parent') {
            // Check root is not a descendant of targetCard (already checked above; also check targetCard is not ancestor of root)
            let up: StoredCard | undefined = root;
            const seenUp = new Set<string>();
            while (up && !seenUp.has(up.id)) {
              if (up.id === targetCard.id) throw Error('无法将下级设为上级。');
              seenUp.add(up.id);
              up = up.systemParentId ? getCard(up.systemParentId) : undefined;
            }
            newParentId = targetCard.systemParentId || null;
            const oldTargetParent = targetCard.systemParentId;
            targetCard.systemParentId = root.id;
            const nextPos = nextSystemPosition(newFolderId, newParentId, root.id);
            const oldRootFolder = root.systemFolderId;
            const oldRootParent = root.systemParentId;
            const oldRootPos = root.systemPosition;
            root.systemFolderId = newFolderId;
            root.systemParentId = newParentId;
            root.systemPosition = nextPos;
            try { persistDb(); } catch (err) {
              targetCard.systemParentId = oldTargetParent;
              root.systemFolderId = oldRootFolder;
              root.systemParentId = oldRootParent;
              root.systemPosition = oldRootPos;
              throw err;
            }
            return { ok: true };
          } else {
            newParentId = targetCard.id;
          }
        } else {
          throw Error('请选择有效的体系文件夹或体系卡片。');
        }
      }
      const children = new Map<string, StoredCard[]>();
      for (const c of db.cards) {
        const p = c.systemParentId;
        if (!p) continue;
        if (!children.has(p)) children.set(p, []);
        children.get(p)!.push(c);
      }
      const visited = new Set<StoredCard>();
      const snapshots: Array<{
        card: StoredCard;
        systemFolderId: string | null | undefined;
        systemParentId: string | null | undefined;
        systemPosition: number | undefined;
      }> = [];
      const stack = [root];
      while (stack.length) {
        const c = stack.pop()!;
        if (visited.has(c)) continue;
        visited.add(c);
        snapshots.push({
          card: c,
          systemFolderId: c.systemFolderId,
          systemParentId: c.systemParentId,
          systemPosition: c.systemPosition,
        });
        for (const child of children.get(c.id) || []) stack.push(child);
      }
      const nextPos = nextSystemPosition(newFolderId, newParentId, root.id);
      root.systemFolderId = newFolderId;
      root.systemParentId = newParentId;
      root.systemPosition = nextPos;
      for (const entry of snapshots) {
        if (entry.card !== root) {
          entry.card.systemFolderId = newFolderId;
        }
      }
      try { persistDb(); } catch (err) {
        for (const entry of snapshots) {
          entry.card.systemFolderId = entry.systemFolderId;
          entry.card.systemParentId = entry.systemParentId;
          entry.card.systemPosition = entry.systemPosition;
        }
        throw err;
      }
      return { ok: true };
    }
    const root = getCard(id);
    if (!root || !target) throw Error('请选择卡片和目标');
    const targetIsFolder = list.some(f => f.id === target);
    const targetCard = targetIsFolder ? undefined : getCard(target);
    if (!targetIsFolder && !targetCard) throw Error('请选择有效的目标目录或卡片');
    // 待办树移动时，回收站里的下级仍沿用当前父链，只同步目录，不改修订号和排程。
    const hidden = new Set(db.offlineTrash?.filter((row): row is StoredCard => 'kind' in row));
    const children = new Map<string, StoredCard[]>();
    for (const c of hidden.size ? db.cards.concat([...hidden]) : db.cards) {
      const p = c.parentId;
      if (!p) continue;
      if (!children.has(p)) children.set(p, []);
      children.get(p)!.push(c);
    }
    const subtree = new Set<string>();
    const subStack = [root];
    while (subStack.length) {
      const c = subStack.pop()!;
      if (subtree.has(c.id)) continue;
      subtree.add(c.id);
      for (const child of children.get(c.id) || []) subStack.push(child);
    }
    if (targetCard) {
      if (targetCard.id === root.id || subtree.has(targetCard.id)) throw Error('不能移到自身或下级');
      if (mode === 'parent') {
        let up: StoredCard | undefined = root;
        const seenUp = new Set<string>();
        while (up && !seenUp.has(up.id)) {
          if (up.id === targetCard.id) throw Error('不能移到自身或上级环路');
          seenUp.add(up.id);
          up = up.parentId ? getCard(up.parentId) : undefined;
        }
      }
    }
    const nextFolderId = targetIsFolder ? target : targetCard!.folderId;
    const nextParentId = targetIsFolder
      ? target
      : mode === 'sibling' || mode === 'parent'
        ? (targetCard!.parentId || targetCard!.folderId)
        : targetCard!.id;
    const previous = new Map<StoredCard, StoredCard>();
    const stack = [root];
    while (stack.length) {
      const c = stack.pop()!;
      if (previous.has(c)) continue;
      previous.set(c, { ...c });
      c.folderId = nextFolderId;
      if (c === root) c.parentId = nextParentId;
      if (!hidden.has(c)) c.revision++;
      for (const child of children.get(c.id) || []) stack.push(child);
    }
    if (targetCard && mode === 'parent') {
      if (!previous.has(targetCard)) previous.set(targetCard, { ...targetCard });
      targetCard.parentId = root.id;
      targetCard.revision++;
    }
    try { saveTodo(); } catch (err) {
      for (const [c, old] of previous) Object.assign(c, old);
      throw err;
    }
    return { ok: true };
  }

  /** 从导出的历史日志直接构造统计明细（scale 模式免去 49k 行 reviewStatistics 桥接）；无明细时返回 null。 */
  function reviewFactsFromLogs(logs: any[]): Record<string, any> | null {
    const out: Record<string, any> = {};
    let any = false;
    for (const log of logs) {
      if (!log) continue;
      if (log.ivl !== undefined || log.dur !== undefined || log.kind !== undefined || log.factor !== undefined) {
        out[log.eventId] = {
          beforeStage: log.beforeStage,
          interval: log.ivl ?? log.lastInterval,
          durationMs: log.dur,
          kind: log.kind,
          factor: log.factor,
        };
        any = true;
      }
    }
    return any ? out : null;
  }

  // ===== 统计与图谱（安卓端本地算，返回结构与预览服务对齐） =====
  const dayKey = (ms: number) => {
    const d = new Date(ms);
    return `${d.getUTCFullYear()}-${String(d.getUTCMonth() + 1).padStart(2, '0')}-${String(d.getUTCDate()).padStart(2, '0')}`;
  };

  /** 按容器 / 牌组解析范围：返回标题、节点集合与判定函数。 */
  function resolveScope(folderId: string | null) {
    if (!folderId) return { title: '全部牌组', ids: null as Set<string> | null, kind: 'all' as const };
    if (folderId.startsWith('review-deck:')) {
      const ids = new Set([folderId, ...zoneDescendants('review', folderId)]);
      return { title: db.decks.find((d) => d.id === folderId)?.title || '牌组', ids, kind: 'review' as const };
    }
    if (folderId.startsWith('system-folder:')) {
      const ids = new Set([folderId, ...zoneDescendants('system', folderId)]);
      return { title: db.systemFolders.map(displaySystemFolder).find((f) => f.id === folderId)?.title || '文件夹', ids, kind: 'system' as const };
    }
    const ids = new Set([folderId, ...zoneDescendants('todo', folderId)]);
    return { title: folderId === 'folder:unfiled' ? defaultTodoTitle() : (db.folders.find((f) => f.id === folderId)?.title || '文件夹'), ids, kind: 'todo' as const };
  }

  function cardInScope(card: StoredCard, scope: ReturnType<typeof resolveScope>): boolean {
    if (!scope.ids) return true;
    if (scope.kind === 'review') return scope.ids.has(card.deckId);
    if (scope.kind === 'system') return Boolean(card.systemFolderId && scope.ids.has(card.systemFolderId));
    return scope.ids.has(card.folderId || 'folder:unfiled');
  }

  function hasInlineReviewFacts(logs: any[]): boolean {
    for (let i = 0; i < logs.length; i++) {
      const log = logs[i];
      if (log && (log.ivl !== undefined || log.dur !== undefined || log.kind !== undefined || log.factor !== undefined)) {
        return true;
      }
    }
    return false;
  }

  async function statsFor(input: { folderId?: string | null; days?: number }) {
    const days = Math.max(1, Math.min(365, Math.trunc(Number(input.days)) || 30));
    const now = Date.now();
    const scope = resolveScope(input.folderId || null);
    const cards: StoredCard[] = [];
    let tests = 0;
    let newCards = 0;
    let learned = 0;
    let pushing = 0;
    let suspended = 0;
    const forecastCounts = [0, 0, 0, 0, 0, 0, 0];
    const ids = new Set<string>();
    const hour = normalizeSettings(db.settings).dayStartHour;
    const dayOffsets: number[] = [];
    for (let i = 1 - days; i <= 7; i += 1) dayOffsets.push(i);
    const dayInfos = studyDayOffsetsBatch(now, hour, dayOffsets);
    const todayIdx = days - 1;
    const from = dayInfos[0]!.startMs;
    const forecastEnd = dayInfos[todayIdx + 7]!.startMs;

    for (let i = 0; i < db.cards.length; i++) {
      const c = db.cards[i];
      if (!cardInScope(c, scope)) continue;
      cards.push(c);
      ids.add(c.id);
      if (c.kind === 'cloze') {
        tests++;
        if (c.enabled) {
          if (Number(c.stage) === 0) newCards++;
          else learned++;
          const dueAt = Number(c.dueAt);
          if (dueAt >= now && dueAt < forecastEnd) {
            let idx = 0;
            while (idx < 6 && dueAt >= dayInfos[todayIdx + idx + 1]!.startMs) idx += 1;
            forecastCounts[idx]++;
          }
        } else {
          suspended++;
        }
      } else if (c.readingEnabled === undefined ? true : Boolean(c.readingEnabled)) {
        pushing++;
      }
    }

    const summary = { total: cards.length, tests, newCards, learned, pushing, suspended };
    const dailyMap = new Map<string, number>();
    const ratings = [0, 0, 0, 0];
    for (let i = 0; i < db.logs.length; i++) {
      const log = db.logs[i];
      if (!log || log.undoneAt != null || log.reviewedAt < from || log.reviewedAt > now || !ids.has(log.nodeId)) continue;
      let lo = 0;
      let hi = todayIdx;
      while (lo < hi) {
        const mid = (lo + hi + 1) >> 1;
        if (log.reviewedAt >= dayInfos[mid]!.startMs) lo = mid;
        else hi = mid - 1;
      }
      const key = dayInfos[lo]!.dateKey;
      dailyMap.set(key, (dailyMap.get(key) || 0) + 1);
      const rating = Number(log.rating);
      if (rating >= 1 && rating <= 4) ratings[rating - 1] += 1;
    }
    const daily: Array<{ day: string; answers: number }> = [];
    for (let i = 0; i < days; i += 1) {
      const key = dayInfos[i]!.dateKey;
      daily.push({ day: key, answers: dailyMap.get(key) || 0 });
    }
    const forecast: Array<{ day: string; count: number }> = [];
    for (let i = 0; i < 7; i += 1) {
      forecast.push({ day: dayInfos[todayIdx + i]!.dateKey, count: forecastCounts[i] });
    }
    const extras = hasInlineReviewFacts(db.logs) ? null : JSON.parse(native.reviewStatistics?.('') || '{}');
    const charts = await chartData(db, cards, now, extras, schedulerFor);
    return { title: scope.title, folderId: input.folderId || null, days, summary, daily, ratings, forecast, charts };
  }

  function graphFor(input: { scope?: string; centerId?: string | null; depth?: number; folderId?: string | null; limit?: number }) {
    const scope = input.scope === 'local' ? 'local' : 'global';
    const centerId = input.centerId || null;
    const depth = Math.max(1, Math.min(4, Number(input.depth) || 2));
    const limit = Math.max(50, Math.min(600, Number(input.limit) || 300));
    const folderScope = input.folderId ? resolveScope(String(input.folderId)) : null;
    const visible = db.cards.filter((c) => c.kind === 'material' && (!folderScope || cardInScope(c, folderScope)));
    const index = new Map(visible.map((c) => [c.id, c]));
    let edges: Array<{source:string; target:string; kind:'nested'|'related'}> = [];
    const seen = new Set<string>();
    function addEdge(source:string,target:string,kind:'nested'|'related') {
      if (source === target || !index.has(source) || !index.has(target)) return;
      const key = JSON.stringify([source,target,kind]);
      if (seen.has(key)) return;
      seen.add(key);
      edges.push({source,target,kind});
    }
    for (const c of visible) if (c.systemParentId) addEdge(c.systemParentId,c.id,'nested');
    for (const r of db.relations) addEdge(r.parentId,r.childId,'related');

    let keepIds: Set<string> | null = null;
    if (scope === 'local') {
      if (!centerId || !index.has(centerId)) return { nodes: [], edges: [], folders: [], centerId, truncated: 0 };
      const adjacency = new Map<string, string[]>();
      for (const edge of edges) {
        adjacency.set(edge.source, [...(adjacency.get(edge.source) || []), edge.target]);
        adjacency.set(edge.target, [...(adjacency.get(edge.target) || []), edge.source]);
      }
      keepIds = new Set([centerId]);
      let frontier = [centerId];
      for (let step = 0; step < depth; step += 1) {
        const next: string[] = [];
        for (const id of frontier) {
          for (const peer of adjacency.get(id) || []) {
            if (keepIds.has(peer)) continue;
            keepIds.add(peer);
            next.push(peer);
          }
        }
        frontier = next;
        if (!frontier.length) break;
      }
      edges = edges.filter((edge) => keepIds!.has(edge.source) && keepIds!.has(edge.target));
    }

    const degree = new Map<string, number>();
    for (const edge of edges) {
      degree.set(edge.source, (degree.get(edge.source) || 0) + 1);
      degree.set(edge.target, (degree.get(edge.target) || 0) + 1);
    }
    let nodes = visible
      .filter((c) => !keepIds || keepIds.has(c.id))
      .map((c) => ({ id: c.id, title: c.title, folderId: c.systemFolderId || 'system-folder:default', degree: degree.get(c.id) || 0 }));

    let truncated = 0;
    if (nodes.length > limit) {
      truncated = nodes.length - limit;
      nodes = [...nodes].sort((a, b) => Number(b.id === centerId) - Number(a.id === centerId) || b.degree - a.degree).slice(0, limit);
      const ids = new Set(nodes.map((n) => n.id));
      edges = edges.filter((edge) => ids.has(edge.source) && ids.has(edge.target));
    }
    return { nodes, edges, folders: [], centerId, truncated };
  }

  function ownerId(zone: ZoneName, requested?: string) {
    const list = zoneList(zone);
    if (!list.length) throw Error('请先新建目录再添加卡片。');
    if (!requested || requested === '__all__') return list.find(f => f.id === zoneDefaultId(zone))?.id || list[0].id;
    if (!list.some(f => f.id === requested)) throw Error('所选归属已不存在，请重新选择');
    return requested;
  }

  /** 新建卡片的公共字段，三种建卡方式共用。 */
  function creationTitle(input: { title?: string; content?: string }, nativeNumbering = false) {
    const title = String(input.title || '').trim();
    if (title) return title;
    const plain = String(input.content || '').replace(/!\[[^\]]*\]\([^)]*\)/g, ' ').replace(/\[[^\]]*asset:[^\]]*\]/g, ' ').trim();
    if (plain) return Array.from(plain.split(/[\r\n]/u, 1)[0].replace(/\s+/gu, ' ').trim()).slice(0, 40).join('');
    // 大库在 SQLite 写事务内分配编号，不读取快照。
    if (nativeNumbering) return '';
    const taken = new Set(db.cards.map(card => card.title));
    let next = 1;
    while (taken.has('空白卡片(' + next + ')')) next++;
    return '空白卡片(' + next + ')';
  }

  function baseCard(input: { kind: 'topic' | 'material' | 'cloze'; title?: string; content?: string; answer?: string; tagsText?: string }, diary = false): StoredCard {
    const now = Date.now();
    const rawTags = typeof input.tagsText === 'string'
      ? [...new Set(splitTags(input.tagsText).map(tagFromLabel))].filter((t) => t !== 'hold' && t !== 'buried')
      : [];
    return {
      id: newCardId(diary),
      kind: input.kind,
      parentId: null,
      folderId: 'folder:unfiled',
      systemFolderId: null,
      title: creationTitle(input),
      content: String(input.content || ''),
      answer: String(input.answer || ''),
      contentUpdatedAt: now,
      revision: 1,
      deckId: DEFAULT_REVIEW_DECK_ID,
      enabled: input.kind === 'cloze',
      stage: 0,
      dueAt: now,
      buriedUntil: 0,
      readingEnabled: input.kind !== 'cloze',
      readingIntervalMs: DAY_MS,
      readingReps: 0,
      ...readingDefaults(db.settings, now),
      state: {},
      tags: rawTags,
      lapses: 0,
    };
  }
  /** 关联卡与参照卡同级；体系里的嵌套不能改动待办父级。 */
  function createReferencedCard(input: ReferenceInput, related: boolean) {
    if (native.rustReference) {
      const tags = input.tagsText ? [...new Set(splitTags(input.tagsText).map(tagFromLabel))] : [];
      const raw = JSON.parse(native.rustReference(JSON.stringify({ ...input, tags, action: 'create',
        mode: related ? 'sibling' : input.mode, relation: related ? 'related' : 'memory', storageSession })));
      invalidateScaleRevCache();
      return { card: serializeScaleCardDetail(raw.targetCard) };
    }
    const ref = getCard(input.cardId);
    if (!ref) throw new Error('参照卡片不存在。');
    const system = input.zone === 'system';
    if (system && !ref.systemFolderId) throw new Error('参照卡片不在体系区。');
    const mode = related ? 'sibling' : input.mode ?? 'child';
    if (mode !== 'child' && mode !== 'parent' && mode !== 'sibling') throw new Error('新建位置无效。');
    const card = baseCard({
      kind: system ? 'material' : input.kind === 'cloze' || input.kind === 'material' ? input.kind : 'topic',
      title: input.title,
      content: input.content,
      answer: input.answer,
      tagsText: input.tagsText,
    });
    if (card.kind === 'cloze') card.deckId = ownerId('review', input.deckId);
    if (!related) card.sourceId = ref.id;
    const owner = system ? ref.systemFolderId : ref.folderId;
    if (input.containerId && owner && input.containerId !== owner) throw Error('参照卡片已移动，请重新选择');
    const parentKey = system ? 'systemParentId' : 'parentId';
    const oldParent = ref[parentKey];
    if (system) {
      card.systemFolderId = ref.systemFolderId;
      card.parentId = card.folderId ?? null;
    } else {
      card.folderId = ref.folderId || db.folders.find((f) => f.id === ref.parentId)?.id || zoneDefaultId('todo');
    }
    card[parentKey] = mode === 'child' ? ref.id : oldParent ?? null;
    if (system) {
      if (card.systemPosition == null) {
        card.systemPosition = nextSystemPosition(card.systemFolderId!, card.systemParentId ?? null);
      }
    } else if (card.kind === 'material' && !card.systemFolderId) {
      card.systemFolderId = 'system-folder:default';
      card.systemParentId = null;
      card.systemPosition = nextSystemPosition('system-folder:default', null);
    }
    const detail = serializeCardDetail(card);
    const oldRevision = ref.revision;
    if (mode === 'parent') {
      ref[parentKey] = card.id;
      ref.revision += 1;
    }
    db.cards.push(card);
    if (related) db.relations.push({ parentId: ref.id, childId: card.id, kind: 'related' });
    try {
      persistDb();
    } catch (error) {
      // 原生写入是同步的：失败时撤销本次追加与改挂，允许原表单安全重试。
      if (related) db.relations.pop();
      db.cards.pop();
      if (mode === 'parent') {
        if (system) ref.systemParentId = oldParent;
        else ref.parentId = oldParent ?? null;
      }
      ref.revision = oldRevision;
      throw error;
    }
    return { card: detail };
  }

  // ===== 牌组复习参数（安卓端）：读写 deckSettings，读的时候按牌组继承链解析 =====

  function laterRule(id: string) {
    const settings = normalizeSettings(db.settings);
    const parents = new Map(db.folders.map(f => [f.id, f.parentId]));
    for (const card of db.cards) parents.set(card.id, card.parentId || card.folderId || 'folder:unfiled');
    return resolveLaterRule(settings, id, key => parents.get(key) ?? null);
  }

  function folderLater(id: string) {
    if (!db.folders.some(f => f.id === id)) throw Error('待办文件夹不存在。');
    const {laterFolders} = normalizeSettings(db.settings);
    return {path: folderPathOf(displayTodoFolders(), id), rule: Object.hasOwn(laterFolders,id) ? laterFolders[id] : {},
      inherited: laterRule(id), laterFolders};
  }

  // 与桌面 study/later.ts 相同，累计正式稍后。撤销、读完、暂停不计入。
  function afterLater(card: StoredCard, now: number) {
    const {threshold, action} = laterRule(card.id);
    if (!threshold) return;
    const count = 1 + db.readingLogs.filter(l => l.nodeId === card.id && l.action === 'later' && l.undoneAt == null).length;
    if (count < threshold || (count - threshold) % Math.ceil(threshold / 2)) return;
    const prior = {...card};
    if (!card.tags.includes('later')) card.tags = [...card.tags, 'later'];
    else if (action === 'tag') return;
    if (action === 'hold') Object.assign(card, withRetention(card, true));
    const event = retentionEvent(prior, card, now, uuid, action === 'tag');
    if (!event || !native.commitLater) throw Error('无法完整记录本次稍后和标注，已保留原排程。');
    return event;
  }

  function deckConfigFor(input: { id: string }) {
    return reviewProfiles(db).config(input.id);
  }

  function persistProfiles(next: OfflineDbState) {
    const value = JSON.stringify(next);
    saveSnapshot(value, 'profiles');
  }

  function computeNextSettingsDb(sourceDb: OfflineDbState, inputPatch: Record<string, unknown>, now: number) {
    if (!inputPatch || typeof inputPatch !== 'object' || Array.isArray(inputPatch)) throw Error('设置无效。');
    let patch = inputPatch;
    const base = normalizeSettings(sourceDb.settings);
    const oldStart = dayStartMs(now, base.dayStartHour);
    const hadActiveExtra = base.todayExtraDay === oldStart && (base.todayExtraNew > 0 || base.todayExtraReview > 0);
    const editingExtra = 'todayExtraNew' in patch || 'todayExtraReview' in patch;
    const merged: Record<string, unknown> = { ...base };
    if (editingExtra && !hadActiveExtra) {
      if (!('todayExtraNew' in patch)) merged.todayExtraNew = 0;
      if (!('todayExtraReview' in patch)) merged.todayExtraReview = 0;
    }
    const allowed = new Set<string>([
      ...SYNC_SETTING_KEYS,
      ...LOCAL_REVIEW_SETTING_KEYS.filter((k) => k !== 'todayExtraDay'),
    ]);
    for (const [k, v] of Object.entries(patch)) {
      if (!allowed.has(k)) continue;
      merged[k] = v;
    }
    if ('fsrsVersion' in patch && patch.fsrsVersion !== 'FSRS-6') throw Error('仅支持 FSRS-6 模型。');
    if ('fsrsVersion' in patch && patch.fsrsVersion !== base.fsrsVersion && !('fsrsWeights' in patch)) {
      patch = { ...patch, fsrsWeights: [] };
      merged.fsrsWeights = [];
    }
    const normalized = normalizeSettings(merged);
    if (!isCompatibleFsrsPair(normalized.fsrsVersion, normalized.fsrsWeights))
      throw Error('FSRS 参数数量与所选模型不一致。');
    const newStart = dayStartMs(now, normalized.dayStartHour);
    if (editingExtra) {
      normalized.todayExtraDay = (normalized.todayExtraNew > 0 || normalized.todayExtraReview > 0) ? newStart : 0;
    } else if ('dayStartHour' in patch && hadActiveExtra) {
      normalized.todayExtraDay = newStart;
    }
    const defaults = normalizeSettings(undefined);
    const stored: Record<string, unknown> =
      sourceDb.settings && typeof sourceDb.settings === 'object' && !Array.isArray(sourceDb.settings)
        ? { ...(sourceDb.settings as Record<string, unknown>) }
        : {};
    for (const key of SYNC_SETTING_KEYS) {
      if (!(key in patch)) continue;
      const val = normalized[key];
      if (JSON.stringify(val) !== JSON.stringify(defaults[key]) || key in stored) {
        stored[key] = val;
      }
    }
    for (const key of ['buryNew', 'buryReview', 'buryLearning', 'rescheduleOnChange'] as const) {
      if (!(key in patch)) continue;
      if (normalized[key] !== defaults[key]) stored[key] = normalized[key];
      else delete stored[key];
    }
    if (editingExtra || ('dayStartHour' in patch && hadActiveExtra)) {
      if (normalized.todayExtraDay === 0) {
        delete stored.todayExtraNew;
        delete stored.todayExtraReview;
        delete stored.todayExtraDay;
      } else {
        stored.todayExtraNew = normalized.todayExtraNew;
        stored.todayExtraReview = normalized.todayExtraReview;
        stored.todayExtraDay = normalized.todayExtraDay;
      }
    }
    for (const key of ['defaultTodoEnabled', 'defaultReviewEnabled', 'defaultSystemEnabled']) {
      if (key in patch && patch[key] !== true) throw Error('默认容器固定启用，无法取消设立。');
      delete stored[key];
    }
    if ('defaultFolderName' in patch) throw Error('默认文件夹不能改名。');
    delete stored.defaultFolderName;
    const next: OfflineDbState = { ...sourceDb, settings: stored };
    const syncTouched = SYNC_SETTING_KEYS.some((k) => k in patch);
    return { next, normalized, syncTouched, patch };
  }

  function computeNextDeckConfigDb(sourceDb: OfflineDbState, input: { id: string; overrides: Partial<DeckSettings> | null }) {
    const deckSettings = { ...sourceDb.deckSettings };
    if (input.overrides && 'fsrsVersion' in input.overrides && input.overrides.fsrsVersion !== 'FSRS-6')
      throw Error('仅支持 FSRS-6 模型。');
    const override = normalizeReviewOverrides(input.overrides);
    if (override && Object.keys(override).length) deckSettings[input.id] = override;
    else delete deckSettings[input.id];
    const deckEdited = { ...sourceDb.deckEdited };
    const prior = sourceDb.deckVersions?.[input.id];
    if (prior && native.deckSettingsHash?.(JSON.stringify(deckSettings[input.id] ?? null)) === prior.valueHash)
      delete deckEdited[input.id];
    else deckEdited[input.id] = true;
    const next: OfflineDbState = { ...sourceDb, deckSettings, deckEdited };
    const config = reviewProfiles(next).config(input.id);
    checkDeckWeights(sourceDb, config);
    return { next, config };
  }

  function saveDeckConfigFor(input: { id: string; overrides: Partial<DeckSettings> | null }) {
    const { next, config } = computeNextDeckConfigDb(db, input);
    if (isMountedLibrary() && (!storageSession || !native.rustDeckSettingsSave)) throw Error('挂载库牌组设置保存不可用。');
    if (native.rustDeckSettingsSave) {
      native.rustDeckSettingsSave(JSON.stringify({
        storageSession,
        id: input.id,
        overrides: next.deckSettings[input.id] ?? null,
      }));
      invalidateScaleRevCache();
    } else {
      persistProfiles(next);
    }
    db = next;
    schedulerCache.clear();
    clearReviewQueue();
    return config;
  }

  function applyRescheduleChanges(sourceDb: OfflineDbState, changes: RescheduleCardChange[]): OfflineDbState {
    if (!changes.length) return sourceDb;
    const map = new Map(changes.map((item) => [item.id, item]));
    return {
      ...sourceDb,
      cards: sourceDb.cards.map((c) => {
        const change = map.get(c.id);
        if (!change) return c;
        return {
          ...c,
          dueAt: change.due,
          state: change.state,
          revision: c.revision + 1,
        };
      }),
    };
  }

  function hasRescheduleSettingDiff(
    beforeDb: OfflineDbState,
    afterDb: OfflineDbState,
    scopeDeckIds: Set<string> | null,
  ): boolean {
    const beforeSettings = normalizeSettings(beforeDb.settings);
    const afterSettings = normalizeSettings(afterDb.settings);
    if (scopeDeckIds === null) {
      if (beforeSettings.fsrsVersion !== afterSettings.fsrsVersion) return true;
      return RESCHEDULE_KEYS.some((k) => JSON.stringify(beforeSettings[k]) !== JSON.stringify(afterSettings[k]));
    }
    const beforeProfiles = reviewProfiles(beforeDb);
    const afterProfiles = reviewProfiles(afterDb);
    for (const deckId of scopeDeckIds) {
      const prev = beforeProfiles.resolve(deckId);
      const next = afterProfiles.resolve(deckId);
      if (prev.fsrsVersion !== next.fsrsVersion) return true;
      if (
        prev.desiredRetention !== next.desiredRetention ||
        prev.maximumInterval !== next.maximumInterval ||
        JSON.stringify(prev.fsrsWeights) !== JSON.stringify(next.fsrsWeights) ||
        JSON.stringify(prev.easyDays) !== JSON.stringify(next.easyDays)
      ) {
        return true;
      }
    }
    return false;
  }

  // 待办和复习分别管理撤销栈。仅在原生桥保存成功后推进当前项。
  type TodoHistoryEntry =
    | { soon: true; cardId: string; deferredBefore: string[] }
    | { soon?: false; before: StoredCard; after: string; eventId?: string; effectId?: string; queued: boolean; selectedBefore?: string[] };
  type TodoSession = {
    id: string;
    scope: string | null;
    selectedIds?: string[];
    token: string;
    current: string | null;
    deferred: string[];
    history: TodoHistoryEntry[];
  };
  let todoSession: TodoSession | null = null;
  type TreeTodoUndoEntry =
    | { scale: true; eventId: string; cardId: string }
    | { scale?: false; before: StoredCard; after: string; eventId: string; effectId?: string; queued: boolean };
  const treeTodoUndos = new Map<string, TreeTodoUndoEntry>();

  function todoEffectiveQueue(active: TodoSession, todo: ReturnType<typeof offlineTodo>) {
    if (active.selectedIds) {
      const now = Date.now();
      const eligibleIds = active.selectedIds.filter((id) => {
        const c = getCard(id);
        return Boolean(c && canEvaluateTodo(c, now));
      });
      const set = new Set(eligibleIds);
      active.deferred = active.deferred.filter((id) => set.has(id));
      const deferredSet = new Set(active.deferred);
      return [...eligibleIds.filter((id) => !deferredSet.has(id)), ...active.deferred];
    }
    const scope = active.scope ? new Set([active.scope, ...zoneDescendants('todo', active.scope)]) : null;
    const rawQueue = todo.queue(scope);
    const rawSet = new Set(rawQueue);
    active.deferred = active.deferred.filter((id) => rawSet.has(id));
    const deferredSet = new Set(active.deferred);
    return [...rawQueue.filter((id) => !deferredSet.has(id)), ...active.deferred];
  }

  function showTodo(active: TodoSession) {
    const todo = offlineTodo(db, Date.now());
    const queue = todoEffectiveQueue(active, todo);
    const current = queue.length ? getCard(queue[0]) : undefined;
    active.current = current?.id ?? null;
    active.token = uuid();
    return { snapshot: {
      sessionId: active.id, mode: 'push', remaining: queue.length,
      ...(active.selectedIds ? { title: '主动待办评价', adHoc: true } : {}),
      completed: active.history.filter((h) => !h.soon).length, canUndo: active.history.length > 0,
      item: current ? {
        id: current.id, kind: current.kind, title: current.title,
        content: current.content, contentHtml: renderMd(current.content),
        answer: current.answer, answerHtml: renderMd(current.answer),
        revision: current.revision, token: active.token, priority: todoPriority(current),
        tags: current.tags.map((raw) => ({ raw, label: tagLabel(raw) })),
        pushPreview: todo.preview(current),
      } : null,
    } };
  }

  function planSnapshotTodoPriorityChange(card: StoredCard, priority: number, now: number) {
    if (
      card.tags.includes('hold') ||
      !(card.readingEnabled ?? card.kind !== 'cloze') ||
      (card.kind === 'cloze' && card.enabled) ||
      !card.readingDueAt ||
      card.readingDueAt <= now ||
      !card.readingReps ||
      card.readingLastAt == null
    ) {
      return null;
    }
    const lastLog = db.readingLogs.find(
      (l) => l.undoneAt == null && l.nodeId === card.id && l.reviewedAt === card.readingLastAt,
    );
    const settings = normalizeSettings(db.settings);
    return planTodoPriorityChange(
      {
        settings,
        repository: {
          ascendingTodoPriority: true,
          reading: {
            lastTodoEvent(nodeId, at) {
              if (nodeId !== card.id || !lastLog || lastLog.reviewedAt !== at || !lastLog.todo) return undefined;
              return { event_id: lastLog.eventId, after_state: JSON.stringify({ todo: lastLog.todo }) };
            },
          },
          getSetting: (key) => (key === `todoAdjustment:${card.id}` ? (card.todoAdjustment ?? null) : null),
        },
      },
      card.id,
      { last_read_at: card.readingLastAt, reps: card.readingReps ?? 0, due_at: card.readingDueAt },
      priority,
      now,
    );
  }

  function appendOpLogs(
    current: CardOperationLog[] | undefined,
    entries: Array<Omit<CardOperationLog, 'eventId'> & { eventId?: string }>,
  ): CardOperationLog[] {
    const base = Array.isArray(current) ? current : [];
    const added = entries.map((e) => ({ ...e, eventId: e.eventId || uuid() }));
    const merged = [...base, ...added];
    return merged.length > 20000 ? merged.slice(merged.length - 20000) : merged;
  }

  function changeReviewState(card: StoredCard, enabled: boolean, memoryMode: 'preserve' | 'new' = 'preserve') {
    if (memoryMode !== 'preserve' && memoryMode !== 'new') throw Error('复习模式无效。');
    if (memoryMode === 'new' && !enabled) throw Error('复习模式无效。');
    if (card.tags.includes('hold')) throw Error('请先取消留存判断。');
    if (card.kind !== 'cloze') throw Error('只有检测卡可以切换复习状态。');
    if (card.enabled === enabled) return;
    const now = Date.now();
    const resetAndEnroll = enabled && memoryMode === 'new' && hasContinuableReviewMemory(card.state);
    const updated: StoredCard = {
      ...card,
      enabled,
      revision: card.revision + 1,
      readingEnabled: !enabled,
      todoAdjustment: null,
    };
    if (!enabled) {
      const settings = normalizeSettings(db.settings);
      updated.readingOrigin = todoOrigin(settings, true);
      updated.readingDueAt = offsetStudyDayStart(now, settings.dayStartHour, settings.newCardWaitDays);
      updated.readingReps = 0;
      updated.readingIntervalMs = DAY_MS;
      updated.readingBuriedUntil = 0;
      updated.readingPendingGrade = false;
      delete updated.readingLastAt;
    } else if (!hasContinuableReviewMemory(card.state) || memoryMode === 'new') {
      updated.stage = 0;
      updated.dueAt = now;
      updated.buriedUntil = 0;
      updated.readingBuriedUntil = 0;
      updated.state = {};
      updated.lapses = 0;
      updated.tags = updated.tags.filter((t) => t !== 'buried');
      updated.algorithmVersion = 'ts-fsrs/6.0.0:' + reviewProfiles(db).resolve(card.deckId || null).fsrsVersion;
    }
    const opEntries: Array<Omit<CardOperationLog, 'eventId'>> = !enabled
      ? [{ nodeId: card.id, at: now, category: 'review', label: '待办暂停' }]
      : resetAndEnroll
        ? (() => {
            const groupId = uuid();
            return [
              { nodeId: card.id, at: now, category: 'operation', label: '重置卡片复习数据', groupId },
              { nodeId: card.id, at: now + 1, category: 'review', label: '加入复习', groupId },
            ];
          })()
        : [{ nodeId: card.id, at: now, category: 'review', label: '加入复习' }];
    const next = {
      ...db,
      cards: db.cards.map(c => c === card ? updated : c),
      operationLogs: appendOpLogs(db.operationLogs, opEntries),
    };
    saveSnapshot(JSON.stringify(next));
    db = next;
    clearReviewQueue();
    if (session?.current === card.id && !enabled) session.current = null;
  }

  function trainingData(id: string | null, sourceDb: OfflineDbState = db) {
    const profiles = reviewProfiles(sourceDb);
    const profile = id === null ? profiles.resolve(null) : profiles.config(id).effective;
    const input = {
      folderId: id, modelVersion: profile.fsrsVersion, enableShortTerm: profile.enableShortTerm,
      currentWeights: profile.fsrsWeights.length ? profile.fsrsWeights : null, comparisonProfile: profile,
      nextDayStartsAt: profiles.settings.dayStartHour, timezone: 'UTC',
      ignoreRevlogsBefore: profile.ignoreRevlogsBefore,
    };
    // 百万～十亿级复习日志走冷库 Keyset 游标有界流式抽样（上限 100,000 条），杜绝全量 trainingRows OOM
    if (native.rustTrainingCursor || native.rustOptimizerAsync || storageSession) {
      if (!storageSession || !native.rustTrainingCursor) throw Error('挂载库训练组件不可用。');
      if (profile.fsrsVersion !== 'FSRS-6') throw Error('仅支持 FSRS-6 模型。');
      const sinceMs = studyHistoryCutoff(input.ignoreRevlogsBefore, input.nextDayStartsAt, input.timezone);
      const rows: Array<{event_id: string; node_id: string; reviewed_at: number; rating: number; before_state: string; details: string}> = [];
      type Cursor = { time: number; nodeId: string; rowid: number };
      let cursor: Cursor | null = null;
      // 先选近期记录再截断。回补的旧评价可能比新评价拥有更大的 rowid。
      while (rows.length < 100_000) {
        const limit = Math.min(2000, 100_000 - rows.length);
        const page = JSON.parse(native.rustTrainingCursor(JSON.stringify({ storageSession, deckId: id, sinceMs, latest: true, cursor, limit })));
        if (!Array.isArray(page?.rows) || page.rows.length > limit || typeof page.hasMore !== 'boolean')
          throw Error('训练数据分页无效。');
        rows.push(...page.rows);
        if (!page.hasMore) break;
        const next: Cursor = page.nextCursor;
        if (!page.rows.length || !next || !Number.isSafeInteger(next.time) || typeof next.nodeId !== 'string' || !next.nodeId ||
            !Number.isSafeInteger(next.rowid) || (cursor && (next.time > cursor.time || (next.time === cursor.time &&
              (next.nodeId > cursor.nodeId || (next.nodeId === cursor.nodeId && next.rowid >= cursor.rowid))))))
          throw Error('训练数据游标无效。');
        cursor = next;
      }
      // 训练分段取每张卡的最新上下文，顺序与桌面训练输入一致。
      rows.sort((a, b) => b.reviewed_at - a.reviewed_at || (a.event_id < b.event_id ? 1 : a.event_id > b.event_id ? -1 : 0));
      return { library: storageSession, input, rows };
    }
    if (isStreamingScaleMode() && native.scaleFsrs6TrainingCursor) {
      const MAX_TRAINING_ROWS = 100_000;
      const sinceMs = Number(profile.ignoreRevlogsBefore || 0);
      const rows: any[] = [];
      let afterSeq = 0;
      while (rows.length < MAX_TRAINING_ROWS) {
        const batchSize = Math.min(2000, MAX_TRAINING_ROWS - rows.length);
        const page = JSON.parse(native.scaleFsrs6TrainingCursor(id || '__all__', sinceMs, afterSeq, batchSize));
        const items = Array.isArray(page.items) ? page.items : [];
        if (!items.length) break;
        for (const it of items) {
          rows.push({
            event_id: it.eventId || `seq-${it.seq}`,
            node_id: it.nodeId,
            reviewed_at: Number(it.reviewedAt || 0),
            rating: Number(it.rating || 3),
            algorithm_version: it.algorithmVersion || 'ts-fsrs/6.0.0:FSRS-6',
          });
        }
        if (!page.hasMore || !page.nextAfterSeq || page.nextAfterSeq <= afterSeq) break;
        afterSeq = Number(page.nextAfterSeq);
      }
      const library = native.listLibraries ? (JSON.parse(native.listLibraries()).activeId || 'default') : 'default';
      return { library, input, rows };
    }
    if (!native.trainingRows) throw Error('当前版本没有本机训练组件。');
    const decks = id === null ? new Set(sourceDb.decks.map(d => d.id)) : new Set([id, ...zoneDescendants('review', id)]);
    const cards = new Set(sourceDb.cards.filter(c => c.kind === 'cloze' && decks.has(c.deckId || DEFAULT_REVIEW_DECK_ID)).map(c => c.id));
    const { library, rows } = JSON.parse(native.trainingRows());
    return {library, input, rows: rows.filter((r: {node_id:string}) => cards.has(r.node_id))};
  }

  let running: AbortController | undefined;
  let candidate: { token: string; signature: string; id: string | null; weights: number[]; confirm: boolean } | undefined;
  let pendingReschedule: ({ token: string; apply: () => any } & (
    | { signature: string }
    | { cancel: () => void }
  )) | null = null;

  function previewMountedReschedule(
    next: OfflineDbState, scope: Set<string> | null, changed: (string | null)[], now: number,
    result: () => object, kind: 'settings' | 'deck' | 'optimize' | 'batch',
  ) {
    const origin = storageSession;
    function request(payload: Record<string, unknown>, at = Date.now()) {
      if (!origin || origin !== storageSession || !native.rustReschedule) throw Error('挂载库重排组件不可用。');
      const response = JSON.parse(native.rustReschedule(JSON.stringify({
        storageSession: origin, now: at, tz: 'UTC', ...payload,
      })));
      if (response?.error) throw Error(response.error);
      return response;
    }
    const profiles = reviewProfiles(next);
    const before = reviewProfiles(db);
    // 安卓 decks 已限定为复习牌组。写入目标与继承后真正受影响的牌组分别传递。
    const affected = next.decks.map(deck => deck.id).filter(id =>
      (scope === null || scope.has(id)) && profileKey(before.resolve(id)) !== profileKey(profiles.resolve(id)),
    );
    // 训练仍须确认并保存参数，即使没有牌组需要改期。
    if (!affected.length && (kind === 'settings' || kind === 'deck')) return { needed: false as const };
    const allChanged = scope === null && affected.length > 0 && affected.length === next.decks.length;
    const { dayStartHour, loadBalance, reviewFuzz } = profiles.settings;
    const { token, summary }: { token: string; summary: RescheduleSummary } = request({
      action: 'preview', hour: dayStartHour, loadBalance, reviewFuzz, scope: allChanged ? null : affected,
      profiles: Object.fromEntries(next.decks.map(({ id }) => [id, profiles.resolve(id)])),
      patch: {
        settings: changed.includes(null) ? next.settings : undefined,
        decks: changed.flatMap(id => id === null ? [] : [{ id, overrides: next.deckSettings[id] ?? null }]),
      },
    }, now);
    if (typeof token !== 'string' || !token || !summary?.total || !Array.isArray(summary.decks))
      throw Error('挂载库重排预览无效。');
    pendingReschedule = {
      token,
      cancel() {
        if (request({ action: 'cancel', token })?.ok !== true) throw Error('取消重排失败。');
      },
      apply() {
        const { rescheduled } = request({ action: 'confirm', token });
        if (!Number.isSafeInteger(rescheduled) || rescheduled < 0) throw Error('挂载库重排结果无效。');
        db = next;
        invalidateScaleRevCache();
        scaleBootCache = null;
        scaleReviewSession = null;
        schedulerCache.clear();
        clearReviewQueue();
        if (session) session.current = null;
        return { ...result(), rescheduled, summary };
      },
    };
    return { needed: true as const, token, summary };
  }

  type BatchResultItem = {
    id: string | null;
    folderId: string | null;
    title: string;
    status: 'applied' | 'staged' | 'skipped' | 'failed';
    reason: string;
    weights?: number[];
  };
  type BatchJob = {
    token: string;
    queue: Array<{ id: string | null; title: string }>;
    cursor: number;
    results: BatchResultItem[];
    cancelled: boolean;
    rescheduleOnChange: boolean;
  };
  let batchJob: BatchJob | null = null;
  let batchRunning: AbortController | undefined;

  function buildTopDownScopes(): Array<{ id: string | null; title: string }> {
    const scopes: Array<{ id: string | null; title: string }> = [{ id: null, title: '全局默认' }];
    const deckMap = new Map(db.decks.map((d) => [d.id, d]));
    const children = new Map<string, StoredDeck[]>();
    const roots: StoredDeck[] = [];
    const byOrder = (a: StoredDeck, b: StoredDeck) =>
      (Number(a.position) || 0) - (Number(b.position) || 0) ||
      a.title.localeCompare(b.title, 'zh-Hans-CN') ||
      (a.id < b.id ? -1 : a.id > b.id ? 1 : 0);

    for (const d of db.decks) {
      if (!d.parentId || !deckMap.has(d.parentId)) {
        roots.push(d);
      } else {
        const list = children.get(d.parentId) || [];
        list.push(d);
        children.set(d.parentId, list);
      }
    }
    roots.sort(byOrder);
    for (const list of children.values()) list.sort(byOrder);

    const visited = new Set<string>();
    const bfs: StoredDeck[] = [...roots];
    for (let i = 0; i < bfs.length; i++) {
      const cur = bfs[i];
      if (visited.has(cur.id)) continue;
      visited.add(cur.id);
      scopes.push({ id: cur.id, title: cur.title });
      for (const ch of children.get(cur.id) || []) {
        if (!visited.has(ch.id)) bfs.push(ch);
      }
    }
    return scopes;
  }

  function buildBatchCandidateDb(sourceDb: OfflineDbState, job: BatchJob, now: number): OfflineDbState {
    let nextDb = sourceDb;
    for (const item of job.results) {
      if (item.status !== 'staged' || !item.weights) continue;
      if (item.id === null) {
        nextDb = computeNextSettingsDb(nextDb, { fsrsWeights: item.weights }, now).next;
      } else if (nextDb.decks.some((d) => d.id === item.id)) {
        nextDb = computeNextDeckConfigDb(nextDb, {
          id: item.id,
          overrides: { ...nextDb.deckSettings[item.id], fsrsWeights: item.weights },
        }).next;
      }
    }
    return nextDb;
  }

  function batchView() {
    if (!batchJob) {
      return {
        token: '',
        phase: 'idle' as const,
        total: 0,
        completed: 0,
        cursor: 0,
        running: false,
        cancelled: false,
        rescheduleOnChange: normalizeSettings(db.settings).rescheduleOnChange,
        stagedCount: 0,
        nextId: null as string | null,
        nextTitle: '',
        queue: [] as Array<{ id: string | null; title: string }>,
        results: [] as Array<{ id: string | null; folderId: string | null; title: string; status: string; reason: string }>,
      };
    }
    const finished = batchJob.cursor >= batchJob.queue.length;
    const stagedCount = batchJob.results.filter((r) => r.status === 'staged').length;
    const phase = !finished
      ? (batchJob.cancelled ? ('paused' as const) : ('running' as const))
      : stagedCount > 0
        ? ('ready' as const)
        : ('done' as const);
    const nextItem = batchJob.queue[batchJob.cursor];
    return {
      token: batchJob.token,
      phase,
      total: batchJob.queue.length,
      completed: batchJob.cursor,
      cursor: batchJob.cursor,
      running: Boolean(batchRunning),
      cancelled: batchJob.cancelled,
      rescheduleOnChange: batchJob.rescheduleOnChange,
      stagedCount,
      nextId: nextItem ? nextItem.id : null,
      nextTitle: nextItem ? nextItem.title : '',
      queue: batchJob.queue.map((q) => ({ id: q.id, title: q.title })),
      results: batchJob.results.map(({ id, folderId, title, status, reason }) => ({
        id,
        folderId,
        title,
        status,
        reason,
      })),
    };
  }

  async function optimizeBatch(input: {
    action?: 'status' | 'start' | 'step' | 'cancel' | 'apply' | 'discard';
    token?: string;
  }) {
    const action = input?.action ?? 'status';
    if (action === 'status') return batchView();
    if (action === 'cancel') {
      batchRunning?.abort();
      if (batchJob) batchJob.cancelled = true;
      return { ...batchView(), cancelled: true };
    }
    if (action === 'discard') {
      batchRunning?.abort();
      batchJob = null;
      pendingReschedule = null;
      return batchView();
    }
    if (action === 'start') {
      if (running || batchRunning) throw Error('正在优化参数。');
      const queue = buildTopDownScopes();
      batchJob = {
        token: uuid(),
        queue,
        cursor: 0,
        results: [],
        cancelled: false,
        rescheduleOnChange: normalizeSettings(db.settings).rescheduleOnChange,
      };
      return batchView();
    }
    if (action === 'apply') {
      if (running || batchRunning) throw Error('正在优化参数。');
      if (!batchJob) throw Error('没有待应用的批量优化结果。');
      if (input.token && input.token !== batchJob.token) throw Error('批量优化任务已失效，请重新开始。');
      const staged = batchJob.results.filter((r) => r.status === 'staged' && r.weights);
      if (!staged.length) return batchView();
      if (normalizeSettings(db.settings).rescheduleOnChange) {
        throw Error('当前已开启更改参数后重排，需先预览到期日变化，未写入参数。');
      }
      const now = Date.now();
      const nextDb = buildBatchCandidateDb(db, batchJob, now);
      if (storageSession) {
        if (!native.rustProfilesSave) throw Error('挂载库批量参数保存不可用。');
        native.rustProfilesSave(JSON.stringify({
          storageSession, now,
          settings: staged.some(item => item.id === null) ? nextDb.settings : undefined,
          decks: staged.flatMap(item => item.id === null ? [] : [{ id: item.id, overrides: nextDb.deckSettings[item.id] }]),
        }));
        invalidateScaleRevCache();
      } else persistProfiles(nextDb);
      db = nextDb;
      schedulerCache.clear();
      clearReviewQueue();
      for (const item of staged) {
        item.status = 'applied';
        delete item.weights;
      }
      return batchView();
    }
    if (action !== 'step') throw Error('批量优化操作无效。');
    if (running || batchRunning) throw Error('正在优化参数。');
    if (!batchJob) throw Error('请先开始批量优化。');
    if (input.token && input.token !== batchJob.token) throw Error('批量优化任务已失效，请重新开始。');
    if (batchJob.cursor >= batchJob.queue.length) return batchView();

    batchJob.cancelled = false;
    const scope = batchJob.queue[batchJob.cursor];
    const now = Date.now();
    const effectiveDb = buildBatchCandidateDb(db, batchJob, now);
    const profiles = reviewProfiles(effectiveDb);
    const profile = scope.id === null ? profiles.resolve(null) : profiles.config(scope.id).effective;

    // 严格仅支持 FSRS-6，非 FSRS-6 牌组直接跳过，绝不运行 FSRS-7。
    if (profile.fsrsVersion !== 'FSRS-6') {
      batchJob.results.push({
        id: scope.id,
        folderId: scope.id,
        title: scope.title,
        status: 'skipped',
        reason: '仅支持 FSRS-6 模型。',
      });
      batchJob.cursor += 1;
      return batchView();
    }

    let data: ReturnType<typeof trainingData>;
    try {
      data = trainingData(scope.id, effectiveDb);
    } catch (err: any) {
      batchJob.results.push({
        id: scope.id,
        folderId: scope.id,
        title: scope.title,
        status: 'skipped',
        reason: err?.message || '无法读取训练数据。',
      });
      batchJob.cursor += 1;
      return batchView();
    }

    if (data.rows.length < 50) {
      batchJob.results.push({
        id: scope.id,
        folderId: scope.id,
        title: scope.title,
        status: 'skipped',
        reason: '可用复习记录不足 50 条。',
      });
      batchJob.cursor += 1;
      return batchView();
    }

    const controller = (batchRunning = new AbortController());
    try {
      const result = await runOptimizer(data.input, data.rows, controller.signal, optimizerRequest());
      if (controller.signal.aborted || !batchJob) {
        if (batchJob) batchJob.cancelled = true;
        return batchView();
      }
      if (native.rustTrainingCursor && JSON.stringify(data) !== JSON.stringify(trainingData(scope.id, buildBatchCandidateDb(db, batchJob, now))))
        throw Error('训练数据或设置已变化，请重新优化。');
      const eligibility = result?.assessment?.eligibility;
      const health = result?.assessment?.healthStatus;
      const validWeights =
        Array.isArray(result?.weights) &&
        result.weights.length === 21 &&
        result.weights.every(Number.isFinite);

      if (eligibility === 'adoptable' && validWeights) {
        const weights = [...result.weights];
        const reason =
          health === 'skipped-low-samples'
            ? '样本不足，未进行健康检查'
            : health === 'unsupported-model'
              ? '当前模型暂不支持健康检查'
              : '健康检查通过';
        const rescheduleOn = batchJob.rescheduleOnChange || normalizeSettings(db.settings).rescheduleOnChange;
        if (rescheduleOn) {
          batchJob.rescheduleOnChange = true;
          batchJob.results.push({
            id: scope.id,
            folderId: scope.id,
            title: scope.title,
            status: 'staged',
            reason,
            weights,
          });
        } else {
          if (scope.id === null) {
            await api.saveSettings({ fsrsWeights: weights });
          } else {
            saveDeckConfigFor({ id: scope.id, overrides: { ...db.deckSettings[scope.id], fsrsWeights: weights } });
          }
          batchJob.results.push({
            id: scope.id,
            folderId: scope.id,
            title: scope.title,
            status: 'applied',
            reason,
          });
        }
      } else {
        const reason =
          health === 'failed'
            ? '健康检查未通过，批量自动跳过'
            : health === 'error'
              ? '健康检查报错，已跳过'
              : eligibility === 'confirm-required'
                ? '需人工确认，批量自动跳过'
                : '同批拟合未改善或无法比较，已跳过';
        batchJob.results.push({
          id: scope.id,
          folderId: scope.id,
          title: scope.title,
          status: 'skipped',
          reason,
        });
      }
      batchJob.cursor += 1;
      return batchView();
    } catch (err: any) {
      if (controller.signal.aborted || batchJob?.cancelled) {
        if (batchJob) batchJob.cancelled = true;
        return batchView();
      }
      if (batchJob && err?.code === 'OPTIMIZER_BUSY') {
        // 上一次原生计算仍在退出，保留当前范围供用户手动重试。
        batchJob.cancelled = true;
        return { ...batchView(), running: false, code: err.code, message: err.message };
      }
      if (batchJob) {
        batchJob.results.push({
          id: scope.id,
          folderId: scope.id,
          title: scope.title,
          status: 'skipped',
          reason: err?.message || '优化失败，已跳过。',
        });
        batchJob.cursor += 1;
      }
      return batchView();
    } finally {
      batchRunning = undefined;
    }
  }
  async function optimize(input: {id: string | null; action?: string; token?: string; confirmed?: boolean}) {
    if (input.action === 'cancel') {
      // 训练开始时已清空旧候选，取消留存报告应保留面板上已有的候选。
      if (running) running.abort();
      else candidate = undefined;
      return { cancelled: true };
    }
    if (running) throw Error('正在优化参数。');
    const id = input.id;
    if (id !== null && (typeof id !== 'string' || !id)) throw Error('请选择复习牌组。');
    if (input.action === 'apply') {
      const saved = candidate;
      if (!saved || saved.id !== id || input.token !== saved.token || (saved.confirm && input.confirmed !== true))
        throw Error('请先核对本次优化结果。');
      if (saved.signature !== JSON.stringify(trainingData(id))) {
        candidate = undefined;
        throw Error('训练数据或设置已变化，请重新优化。');
      }
      if (normalizeSettings(db.settings).rescheduleOnChange)
        throw Error('当前已开启更改参数后重排，需先预览到期日变化，未写入参数。');
      const fsrsWeights = saved.weights;
      const result = id === null
        ? await api.saveSettings({fsrsWeights})
        : saveDeckConfigFor({id, overrides: {...db.deckSettings[id], fsrsWeights}});
      if (candidate === saved) candidate = undefined;
      return result;
    }
    if (input.action === 'retention') {
      const data = trainingData(id);
      const controller = running = new AbortController();
      try { return await runOptimizer({report:true,dayStartHour:normalizeSettings(db.settings).dayStartHour}, data.rows, controller.signal, optimizerRequest()); }
      finally { running = undefined; }
    }
    if (input.action && input.action !== 'train') throw Error('参数优化操作无效。');
    candidate = undefined;
    const data = trainingData(id);
    if (data.rows.length < 50) throw Error('可用复习记录太少（至少 50 条），暂不优化。');
    const controller = running = new AbortController();
    try {
      const result = await runOptimizer(data.input, data.rows, controller.signal, optimizerRequest());
      if (controller.signal.aborted) throw Error('已取消优化。');
      const signature = JSON.stringify(data);
      if (signature !== JSON.stringify(trainingData(id))) throw Error('训练数据或设置已变化，请重新优化。');
      const status = result.assessment?.eligibility;
      if ((status === 'adoptable' || status === 'confirm-required') &&
          result.weights?.length === (data.input.modelVersion === 'FSRS-6' ? 21 : 34) &&
          result.weights.every(Number.isFinite)) {
        candidate = {id, token: uuid(), signature, weights: [...result.weights], confirm: status === 'confirm-required'};
      }
      return { ...result, token: candidate?.token };
    } finally { running = undefined; }
  }


  // 原生切库后才会读取目标快照。页面和原生未确认指向同一库前，旧快照不得写回。
  let libraryUnavailable = false;
  let storageSession = native.storageSession?.();
  function isMountedLibrary() {
    return Boolean(storageSession || native.storageSession || native.rustReschedule);
  }
  function resetLibraryCaches() {
    invalidateScaleRevCache();
    scaleBootCache = null;
    cardHtmlCache.clear();
    storageSession = native.storageSession?.();
  }
  async function changeLibrary(change: () => string, target?: string) {
    if (pendingOperations > 1) throw Error('其他操作进行中，请稍后重试。');
    const previous = native.listLibraries && JSON.parse(native.listLibraries()).activeId;
    const before = db;
    const blocked = libraryUnavailable;
    libraryUnavailable = true;
    try {
      const res = JSON.parse(change());
      if (res.error) throw Error(res.error);
      if (!res.activeId || (target !== undefined && res.activeId !== target)) throw Error('资料库切换结果不一致。');
      db = loadDb(true);
      resetLibraryCaches();
      treeTodoUndos.clear();
      scaleReviewSession = scaleTodoSession = null;
      lastBuriedCleanupDay = 0;
      const tree = await api.todoTree();
      todoSession = null;
      session = null;
      undoStack.length = 0;
      zoneUndo.length = 0;
      schedulerCache.clear();
      pendingReschedule = null;
      candidate = undefined;
      batchJob = null;
      libraryUnavailable = false;
      snapshotUnavailable = false;
      return { ...res, tree };
    } catch (error) {
      db = before;
      if (!blocked && previous && native.listLibraries) {
        try {
          const active = () => JSON.parse(native.listLibraries!()).activeId;
          if (active() === previous) libraryUnavailable = false;
          else if (native.switchLibrary) {
            const restored = JSON.parse(native.switchLibrary(previous));
            if (!restored.error && restored.activeId === previous && active() === previous) libraryUnavailable = false;
          }
        } catch { /* 未确认回到原库，继续禁止读写。 */ }
      }
      if (libraryUnavailable) throw Error('无法确认当前资料库，请重新选择资料库。');
      resetLibraryCaches();
      throw error;
    }
  }

  const scaleZoneCache: { rev: string; todo: any; decks: any; system: any } = {
    rev: '',
    todo: null,
    decks: null,
    system: null,
  };
  // 首屏 decks / todoTree / systemTree 共用同一次原生 scaleBootstrap（每次约 0.4s，按 rev 失效）。
  let scaleBootCache: { rev: string; data: any } | null = null;
  function scaleBoot(rev: string) {
    if (scaleBootCache && scaleBootCache.rev === rev) return scaleBootCache.data;
    const data = JSON.parse(native.scaleBootstrap!());
    scaleBootCache = { rev, data };
    return data;
  }

  // 1,000 卡起即启用 ScaleStore 单行增量读写与首屏惰性树按需展开，彻底淘汰千级以上库冷启动全表大纲反序列化
  const STREAMING_SCALE_THRESHOLD = 1000;
  const LAZY_TREE_THRESHOLD = 1000;
  let dbStale = false;
  let dbHydratedRev: string | null = null;
  const statsResultCache = new Map<string, { at: number; value: any }>();
  const DB_FRESH_METHODS = new Set([
    'batchCards', 'zoneRename', 'zoneCreate', 'zoneRemove', 'zoneUndo', 'moveNode', 'moveCard', 'removeCard',
    'changeCardKind', 'createRelative', 'createRelated', 'setRelatedEdge', 'removeRelatedEdge',
    'setPrerequisite', 'linkHighlight', 'addReadingPoint', 'removeReadingPoint', 'listLinkTargets',
    'resetCardTodo', 'resetCardReview', 'clearCardAlgorithm', 'openDiary', 'graph',
    'mountMemory', 'memoryTree', 'saveSettings', 'saveDeckConfig', 'folderLater',
    'saveFolderLater', 'deckConfig',
  ]);
  // 纯只读查询不占用本机写锁：关系树会并发请求多个分支，不能互相或与后台同步误报“本机操作进行中”。
  const READ_ONLY_METHODS = new Set([
    'memoryTree', 'graph', 'mountMemory', 'listLinkTargets', 'cardDetail', 'cardHistory',
  ]);
  function ensureFreshDb(key = '') {
    if (!key && !dbStale) return;
    // 挂载库配置由启动数据和 Rust 写入结果维护，无需导出卡片。
    if (isMountedLibrary() && (key === 'saveSettings' || key === 'saveDeckConfig' || key === 'deckConfig')) return;
    if (!native.scaleExportDb || !native.scaleInfo) return;
    const info = JSON.parse(native.scaleInfo());
    const reset = key === 'resetCardReview' || key === 'clearCardAlgorithm' || key === 'resetCardTodo';
    if (info?.relational && (info.streaming || info.cardCount >= STREAMING_SCALE_THRESHOLD ||
      info.cardCount > db.cards.length || (reset && info.cardCount > 0))) {
      db = loadDb(false, true);
      dbHydratedRev = String(info.rev || `${info.cardCount}:${info.containerCount}`);
      if (!key) writeBase = null;
    } else if (dbStale && info?.relational && info.cardCount > 0) {
      db = loadDb(false, true);
      dbHydratedRev = String(info.rev || `${info.cardCount}:${info.containerCount}`);
      writeBase = null;
    }
    dbStale = false;
  }
  async function ensureFreshStatsDb(): Promise<string> {
    if (!native.scaleExportDb || !native.scaleInfo) return '';
    const rev = streamingScaleRev();
    if (rev !== null) {
      if (!dbStale && dbHydratedRev === rev) return rev;
      const parsed = await callNativeSyncAsync(
        'scaleExportDb',
        '{}',
        () => JSON.parse(native.scaleExportDb!() || '{}'),
      );
      if (parsed && typeof parsed === 'object' && Array.isArray(parsed.cards)) {
        db = parseDbObject(parsed, false);
        writeBase = null;
        dbHydratedRev = rev;
        dbStale = false;
      }
      return rev;
    }
    if (dbStale) ensureFreshDb();
    return '';
  }
  let scaleStudyCfgCache: ScaleStudyConfig | null = null;
  function invalidateScaleRevCache() {
    cachedScaleRev = null;
    scaleZoneCache.rev = '';
    scaleStudyCfgCache = null;
    scaleBootCache = null;
    dbHydratedRev = null;
    statsResultCache.clear();
    dbStale = true;
  }
  // 原生写入容器（新建/重命名/移动/移卡）后同步刷新首屏缓存与内存容器索引，
  // 确保后续 todoTree/decks/systemTree/folderLater/deckConfig 立即看到最新容器结构。
  function refreshRustContainers() {
    invalidateScaleRevCache();
    scaleBootCache = null;
    schedulerCache.clear();
    clearReviewQueue();
    if (!native.scaleBootstrap) return;
    const boot = JSON.parse(native.scaleBootstrap());
    const containers = (list: any[] | undefined) => (list || []).map((f: any) => ({
      id: String(f.id),
      parentId: f.parentId ?? null,
      title: String(f.title ?? ''),
      position: Number(f.position ?? 0),
    }));
    db.folders = containers(boot.folders);
    db.decks = containers(boot.decks);
    db.systemFolders = containers(boot.systemFolders);
  }
  function getScaleStudyConfig(): ScaleStudyConfig {
    const rev = streamingScaleRev() || '';
    if (scaleStudyCfgCache && scaleStudyCfgCache.rev === rev) return scaleStudyCfgCache;
    // 挂载库 scaleStudyConfig 与 scaleBootstrap 同为 mobileBootstrap；复用按 rev 失效的首屏引导缓存，
    // 避免同一 rev 同步重复取整份引导数据；引导数据缺设置时回退专用配置接口。
    let rawJson: string | undefined;
    if (isMountedLibrary() && native.scaleBootstrap) {
      const boot = scaleBoot(rev);
      if (boot && typeof boot === 'object' && (boot.settings !== undefined || boot.deckSettings !== undefined)) {
        rawJson = JSON.stringify(boot);
      } else {
        rawJson = native.scaleStudyConfig ? native.scaleStudyConfig() : JSON.stringify(boot);
      }
    } else {
      rawJson = native.scaleStudyConfig ? native.scaleStudyConfig() : undefined;
    }
    const cfg = parseScaleStudyConfig(rawJson, () => db, rev);
    scaleStudyCfgCache = cfg;
    return cfg;
  }
  function queryScaleReviewLoadWindow(nodeId: string, fromMs: number, toMs: number) {
    if (!native.scaleReviewLoadWindow) return { counts: [], relatedDueAts: [] };
    try {
      const res = JSON.parse(native.scaleReviewLoadWindow(JSON.stringify({ nodeId, fromMs, toMs })));
      return {
        counts: Array.isArray(res?.counts) ? res.counts : [],
        relatedDueAts: Array.isArray(res?.relatedDueAts) ? res.relatedDueAts : [],
      };
    } catch (error) {
      if (native.rustReviewHead) throw error;
      return { counts: [], relatedDueAts: [] };
    }
  }
  function queryScaleTodoMeta(raw: any, now: number, dayStartHour: number) {
    if (!native.scaleTodoCardScheduleMeta) return null;
    try {
      const { fromMs, toMs } = scaleTodoLoadWindowMs(raw, now, dayStartHour);
      return JSON.parse(native.scaleTodoCardScheduleMeta(JSON.stringify({
        nodeId: String(raw.id),
        lastReadAt: Number(raw.readingLastAt || 0),
        fromMs,
        toMs,
      })));
    } catch (error) {
      if (native.rustTodoHead) throw error;
      return null;
    }
  }

  function streamingScaleRev(): string | null {
    if (!native.scaleInfo || !native.scaleBootstrap || !native.scaleTreeChildren || !native.scaleCardGet || !native.scaleCardSave || !native.scaleBrowse) {
      return null;
    }
    const now = Date.now();
    if (cachedScaleRev && now - cachedScaleRev.at < 1500) {
      return cachedScaleRev.value;
    }
    try {
      const info = JSON.parse(native.scaleInfo());
      const val = info && info.relational && (info.streaming || info.cardCount >= STREAMING_SCALE_THRESHOLD || info.cardCount > db.cards.length)
        ? String(info.rev || `${info.cardCount}:${info.containerCount}`)
        : null;
      cachedScaleRev = { value: val, at: now };
      return val;
    } catch {
      return null;
    }
  }

  function isStreamingScaleMode(): boolean {
    return streamingScaleRev() !== null;
  }

  // 256 条有界 LRU 卡片渲染 HTML 缓存（按 cardId + revision + 长度指纹），消除反复进卡重复 Markdown 解析
  const CARD_HTML_CACHE_MAX = 256;
  const cardHtmlCache = new Map<string, { contentHtml: string; answerHtml: string }>();

  function renderCardHtmlCached(id: string, revision: number, content: string, answer: string, assetKinds?: Record<string, string>) {
    const key = `${id}:${revision}:${content.length}:${answer.length}:${assetKinds ? JSON.stringify(assetKinds) : ""}`;
    const hit = cardHtmlCache.get(key);
    if (hit) {
      cardHtmlCache.delete(key);
      cardHtmlCache.set(key, hit);
      return hit;
    }
    const env = assetKinds ? { assetKinds, session: storageSession } : undefined;
    const rendered = { contentHtml: renderMd(content, env), answerHtml: renderMd(answer, env) };
    if (cardHtmlCache.size >= CARD_HTML_CACHE_MAX) {
      const oldest = cardHtmlCache.keys().next().value;
      if (oldest !== undefined) cardHtmlCache.delete(oldest);
    }
    cardHtmlCache.set(key, rendered);
    return rendered;
  }

  function serializeScaleCardDetail(c: any) {
    const tags = Array.isArray(c.tags) ? c.tags.map((t: string) => ({
      raw: t, label: t === 'later' && Number.isInteger(c.laterCount) ? 'later(' + c.laterCount + ')' : t,
    })) : [];
    const content = String(c.content || '');
    const answer = String(c.answer || '');
    const revision = Number(c.revision ?? 1);
    const { contentHtml, answerHtml } = renderCardHtmlCached(String(c.id || ''), revision, content, answer, c.assetKinds);
    const scaleCardObj = { ...c, content, answer } as StoredCard;
    return {
      id: c.id,
      kind: c.kind || 'topic',
      title: c.title || '',
      content,
      contentHtml,
      answer,
      answerHtml,
      folderId: c.folderId || 'folder:unfiled',
      deckId: c.deckId || DEFAULT_REVIEW_DECK_ID,
      systemFolderId: c.systemFolderId || null,
      systemParentId: c.systemParentId || null,
      parentId: c.parentId || null,
      priority: Number(c.priority ?? 5),
      revision,
      tags,
      tagsText: tags.map((t: any) => t.label).join(' '),
      highlights: collectScaleCardHighlights(c),
      readingPoints: serializeReadingPoints(scaleCardObj),
      state: {
        reviewEnabled: Boolean(c.reviewEnabled),
        readingEnabled: Boolean(c.readingEnabled),
        hold: Boolean(c.hold),
        dueAt: c.reviewDueAt || null,
        readingDueAt: c.readingDueAt || null,
        hasContinuableMemory: c.kind === 'cloze' && hasContinuableReviewMemory(c.reviewState),
        needsMemoryChoice:
          c.kind === 'cloze' &&
          hasContinuableReviewMemory(c.reviewState) &&
          !c.reviewEnabled &&
          !c.hold &&
          (Boolean(c.readingEnabled) || c.readingLastAction === 'dismiss'),
      },
      scaleMode: true,
    };
  }

  // 百万～亿级流式学习会话（直连 ScaleStore 索引队头与单行 FSRS-6 / 阅读增量落盘，零全库内存扫描）
  type ScaleUndoEntry = { eventIds: string[]; cardId: string; cycle?: WholeShortTerm; soon?: true; deferredBefore?: string[]; selectedBefore?: string[] };
  let scaleTodoSession: { id: string; scope: string | null; selectedIds?: string[]; queue: string[]; deferred: string[]; current: any | null; token: string; completed: number; history: ScaleUndoEntry[]; restoreCardId?: string | null } | null = null;
  let scaleReviewSession: { id: string; deckId: string | null; queue: string[]; current: any | null; token: string; completed: number; history: ScaleUndoEntry[]; dayStart: number; cycle?: WholeShortTerm; lastGradedId?: string; lastGradedAt?: number; intradayDueAt?: number; restoreCardId?: string | null; counts?: { new: number; learning: number; review: number }; deckTitle?: string } | null = null;
  let scaleShown: { token: string; at: number } | null = null;

  function scaleRawTodoEligible(raw: any, now: number): boolean {
    if (!raw || raw.missing || raw.deleted) return false;
    const rc = todoReadingCard(raw, raw);
    return canEvaluateTodo(rc, now);
  }

  async function resetMountedCard(id: string, op: 'resetTodo' | 'resetReview' | 'clearAlgorithm', payload: { sessionId?: string; undoToken?: string }) {
    const active = payload.sessionId && scaleReviewSession?.id === payload.sessionId ? scaleReviewSession : null;
    if (payload.sessionId && !active) throw Error('复习会话已改变。');
    const result = JSON.parse(native.rustReset!(JSON.stringify({
      id, op: payload.undoToken ? 'undoReset' : op, token: payload.undoToken,
      storageSession, now: Date.now(), tz: 'UTC',
    })));
    invalidateScaleRevCache();
    statsResultCache.clear();
    for (const current of [scaleTodoSession, scaleReviewSession]) {
      if (!current) continue;
      current.history = current.history.filter(entry => entry.cardId !== id);
      current.queue = [];
      if (current.current?.id === id) current.current = null;
    }
    if (scaleReviewSession) scaleReviewSession.counts = undefined;
    return { card: serializeScaleCardDetail(result.card), undoToken: result.undoToken, snapshot: active ? await showScaleReview(active) : null };
  }
  function rustTodoHead(active: NonNullable<typeof scaleTodoSession>, now: number) {
    const { dayStartHour, newCardSortBaseDays, readingPerDay } = getScaleStudyConfig().settings;
    return JSON.parse(native.rustTodoHead!(JSON.stringify({
      folderId: active.scope, now, dayStartHour, newCardSortBaseDays, readingPerDay,
      tz: 'UTC', deferred: active.deferred,
    })));
  }

  function showScaleTodo(active: NonNullable<typeof scaleTodoSession>) {
    const now = Date.now();
    const cfg = getScaleStudyConfig();
    let nextId: string | null = null;
    let rankedCount: number | undefined;
    const todoHead = native.rustTodoHead && !active.selectedIds ? rustTodoHead(active, now) : null;
    if (active.restoreCardId) {
      nextId = active.restoreCardId;
      active.restoreCardId = null;
      if (todoHead) rankedCount = todoHead.count;
    } else if (active.selectedIds) {
      const eligibleIds = active.selectedIds.filter((id) => {
        try { return scaleRawTodoEligible(JSON.parse(native.scaleCardGet!(id)), now); } catch { return false; }
      });
      active.selectedIds = eligibleIds;
      const set = new Set(eligibleIds);
      active.deferred = active.deferred.filter((id) => set.has(id));
      const deferredSet = new Set(active.deferred);
      const ordered = [...eligibleIds.filter((id) => !deferredSet.has(id)), ...active.deferred];
      if (!ordered.length) {
        active.current = null;
        return { sessionId: active.id, folderId: '__all__', title: '主动待办评价', adHoc: true, item: null, completed: active.completed, remaining: 0, canUndo: active.history.length > 0, scaleMode: true };
      }
      nextId = ordered[0];
      active.queue = ordered.slice(1);
    } else if (native.rustTodoHead) {
      const head = todoHead!;
      rankedCount = head.count;
      nextId = head.items[0]?.id;
      if (!nextId) {
        active.current = null;
        return { refreshAt: nextDayStartMs(now, cfg.settings.dayStartHour), sessionId: active.id, folderId: active.scope || '__all__', item: null, completed: active.completed, remaining: 0, canUndo: active.history.length > 0, scaleMode: true };
      }
    } else {
      while (active.queue.length === 0) {
        const limit = Math.max(50, active.deferred.length + 50);
        const head = JSON.parse(native.scaleTodoQueueHead!(active.scope || '', limit));
        const rawIds: string[] = (head.items || []).map((x: any) => String(x.id));
        if (!rawIds.length) {
          active.deferred = [];
          active.current = null;
          return { sessionId: active.id, folderId: active.scope || '__all__', item: null, completed: active.completed, remaining: 0, canUndo: active.history.length > 0, scaleMode: true };
        }
        const rawSet = new Set(rawIds);
        const deferredSet = new Set(active.deferred);
        const normal = rawIds.filter((id) => !deferredSet.has(id));
        if (normal.length > 0) {
          active.queue.push(...normal);
        } else {
          active.deferred = active.deferred.filter((id) => rawSet.has(id));
          if (!active.deferred.length) {
            active.queue.push(...rawIds);
          } else {
            active.queue.push(...active.deferred);
          }
        }
      }
      nextId = active.queue.shift()!;
    }
    const raw = JSON.parse(native.scaleCardGet!(nextId));
    if (!raw || raw.missing) return showScaleTodo(active);
    const card = serializeScaleCardDetail(raw);
    active.current = raw;
    active.token = uuid();
    const meta = queryScaleTodoMeta(raw, now, cfg.settings.dayStartHour);
    const pushPreview = todoPushPreview(raw, card, cfg, meta, now);
    const extraTail = active.selectedIds
      ? 0
      : active.deferred.filter((id) => id !== card.id && !active.queue.includes(id)).length;
    return {
      sessionId: active.id,
      folderId: active.scope || '__all__',
      ...(active.selectedIds ? { title: '主动待办评价', adHoc: true } : {}),
      token: active.token,
      completed: active.completed,
      remaining: rankedCount ?? (active.queue.length + extraTail + 1),
      canUndo: active.history.length > 0,
      item: {
        id: card.id,
        token: active.token,
        revision: card.revision,
        priority: card.priority,
        pushPreview,
        card,
        contentHtml: card.contentHtml,
        answerHtml: card.answerHtml,
      },
      scaleMode: true,
    };
  }

  /** 用桌面 readTodoSchedule 计算待办「读完 / 稍后」天数预览（scale 卡片字段来自 extra_json）。 */
  function todoReadingCard(raw: any, serialized: any): any {
    return {
      id: raw.id,
      kind: raw.kind || 'topic',
      tags: Array.isArray(raw.tags) ? raw.tags.slice() : [],
      enabled: Boolean(raw.reviewEnabled),
      stage: Number(raw.stage || 0),
      priority: Number(raw.priority ?? 5),
      readingEnabled: Boolean(raw.readingEnabled),
      readingDueAt: Number(raw.readingDueAt || Date.now()),
      readingIntervalMs: Number(raw.readingIntervalMs || 0),
      readingReps: Number(raw.readingReps || 0),
      readingLastAt: raw.readingLastAt ?? undefined,
      readingBuriedUntil: Number(raw.readingBuriedUntil || 0),
      readingOrigin: raw.readingOrigin ?? undefined,
      readingPendingGrade: Boolean(raw.readingPendingGrade),
      readingEligible: raw.readingEligible !== false,
      todoAdjustment: raw.todoAdjustment ?? null,
      revision: Number(serialized?.revision ?? raw.revision ?? 0),
    };
  }

  function todoPushPreview(raw: any, _serialized: any, cfg?: ScaleStudyConfig, meta?: any, now = Date.now()) {
    try {
      const activeCfg = cfg ?? getScaleStudyConfig();
      const activeMeta = meta !== undefined ? meta : queryScaleTodoMeta(raw, now, activeCfg.settings.dayStartHour);
      const pv = scaleTodoScheduleAndPreview(activeCfg, raw, activeMeta, now).preview();
      return { readDays: Number(pv.readDays) || 1, laterDays: Number(pv.laterDays) || 1 };
    } catch {
      return { readDays: 1, laterDays: 1 };
    }
  }

  /** 由 scaleCardGet 的原始卡片构造与快照同构的 StoredCard，供留存/同步操作生成复用桌面纯函数。 */
  function scaleStoredCard(raw: any): any {
    const st = raw.reviewState && typeof raw.reviewState === 'object' ? raw.reviewState : {};
    const tags = Array.isArray(raw.tags) ? raw.tags.slice() : [];
    return {
      id: raw.id,
      kind: raw.kind || 'topic',
      title: raw.title || '',
      folderId: raw.folderId || 'folder:unfiled',
      deckId: raw.deckId || DEFAULT_REVIEW_DECK_ID,
      priority: Number(raw.priority ?? 5),
      revision: Number(raw.revision ?? 0),
      enabled: Boolean(raw.reviewEnabled),
      stage: Number(raw.stage ?? st.state ?? 0),
      dueAt: Number(raw.reviewDueAt || 0),
      buriedUntil: Number(raw.reviewBuriedUntil || 0),
      readingEnabled: Boolean(raw.readingEnabled),
      readingDueAt: Number(raw.readingDueAt || 0),
      readingIntervalMs: Number(raw.readingIntervalMs || 0),
      readingReps: Number(raw.readingReps || 0),
      readingLastAt: raw.readingLastAt ?? undefined,
      readingBuriedUntil: Number(raw.readingBuriedUntil || 0),
      readingOrigin: raw.readingOrigin ?? undefined,
      readingPendingGrade: Boolean(raw.readingPendingGrade),
      retentionSource: raw.holdSource ?? undefined,
      tags,
      state: st,
      lapses: Number(st.lapses || 0),
      algorithmVersion: 'ts-fsrs/6.0.0:FSRS-6',
      contentUpdatedAt: 0,
      createdAt: raw.createdAt || new Date(0).toISOString(),
    };
  }

  /** 与桌面 schedule 操作同构的排程快照（复习/待办开关、到期、阶段、状态）。 */
  function scaleScheduleState(raw: any) {
    const st = raw.reviewState && typeof raw.reviewState === 'object' ? raw.reviewState : null;
    const tags = Array.isArray(raw.tags) ? raw.tags : [];
    return {
      reading: {
        enabled: Number(raw.readingEnabled), due_at: raw.readingDueAt ?? 0, interval_ms: raw.readingIntervalMs ?? 0,
        reps: raw.readingReps ?? 0, last_read_at: raw.readingLastAt ?? null,
      },
      review: raw.kind === 'cloze' ? {
        enabled: Number(raw.reviewEnabled), due_at: raw.reviewDueAt ?? 0, stage: Number(raw.stage ?? st?.state ?? 0),
        state: JSON.stringify(st ?? {
          cardId: raw.id, state: 0, reps: 0, lapses: 0, learningStep: 0, scheduledDays: 0, stability: 0, difficulty: 0,
          dueAt: new Date(Number(raw.reviewDueAt || Date.now())).toISOString(), lastReviewAt: null, scheduleStatus: 'new', dayLearning: 0,
        }),
        algorithm_version: 'ts-fsrs/6.0.0:FSRS-6', day_learning: Number(st?.dayLearning ?? 0),
      } : null,
      ...(tags.includes('later') ? { later: true } : {}),
      leech: tags.includes('leech'), hold: tags.includes('hold'), buried: false,
    };
  }

  /** 状态变更（暂停/搁置/到期日/优先级）写入与快照模式 retentionEvent 同构的 schedule 待发操作。 */
  function queueScaleScheduleOp(beforeRaw: any, afterRaw: any, now: number) {
    if (!native.queueOp || !beforeRaw || !afterRaw || afterRaw.missing) return;
    try {
      native.queueOp(JSON.stringify({
        id: 'schedule:' + uuid(), kind: 'schedule', nodeId: afterRaw.id, reviewedAt: now,
        beforeState: JSON.stringify(scaleScheduleState(beforeRaw)),
        afterState: JSON.stringify(scaleScheduleState(afterRaw)),
        details: JSON.stringify({ action: 'queue', groupId: uuid(), operation: 'schedule', category: 'operation' }),
        rating: null, action: 'queue', algorithmVersion: null, undoneAt: null,
      }));
    } catch { /* 缺少同步依据时只保留本机排程 */ }
  }

  /** 与桌面 reading_log before/after state 同构，用于 scale 模式的同步待发操作。 */
  function scaleReadingState(card: any) {
    return {
      node_id: card.id,
      enabled: Number(card.readingEnabled ?? card.kind !== 'cloze'),
      eligible: Number(card.readingEligible !== false),
      due_at: card.readingDueAt ?? 0,
      interval_ms: card.readingIntervalMs ?? 0,
      reps: card.readingReps ?? 0,
      last_read_at: card.readingLastAt ?? null,
      buried_until: card.readingBuriedUntil ?? 0,
      revision: Number(card.revision ?? 0),
    };
  }

  function reviewContext(cfg: ScaleStudyConfig, now: number) {
    const profiles = reviewProfiles(cfg);
    const entries = cfg.decks.map(deck => {
      const p = profiles.resolve(deck.id);
      return [deck.id, { parentId: deck.parentId, newPerDay: p.newPerDay, reviewPerDay: p.reviewPerDay,
        prerequisiteReviewDays: p.prerequisiteReviewDays, w20: p.fsrsWeights[20] }];
    });
    return { now, tz: 'UTC', settings: cfg.settings,
      profiles: Object.fromEntries(entries) };
  }

  async function showScaleReview(active: NonNullable<typeof scaleReviewSession>) {
    const now = Date.now();
    const cfg = getScaleStudyConfig();
    const hour = cfg.settings.dayStartHour;
    const todayStart = dayStartMs(now, hour);
    if (active.dayStart !== todayStart) {
      active.dayStart = todayStart;
      active.queue = [];
      active.intradayDueAt = undefined;
    }
    const fetchCardAsync = async (id: string) => {
      const r = await callNativeSyncAsync(
        'scaleCardGet',
        JSON.stringify({ id }),
        () => JSON.parse(native.scaleCardGet!(id)),
      );
      return r && !r.missing ? r : null;
    };
    let reviewHead: any = null;
    let reviewHeadRead = false;
    const readReviewHead = () => {
      if (!native.rustReviewHead) return null;
      const head = JSON.parse(native.rustReviewHead(JSON.stringify({ ...reviewContext(cfg, now), deckId: active.deckId })));
      if (head?.counts) {
        active.counts = {
          new: Number(head.counts.new || 0),
          learning: Number(head.counts.learning || 0),
          review: Number(head.counts.review || 0),
        };
      }
      if (typeof head?.deckTitle === 'string' && head.deckTitle) active.deckTitle = head.deckTitle;
      return head;
    };
    // 每次刷新最多读一次队列头：入口刷新计数，队列分支复用同一次结果
    const ensureReviewHead = () => {
      if (!reviewHeadRead) {
        reviewHeadRead = true;
        reviewHead = readReviewHead();
      }
      return reviewHead;
    };
    // 所有分支（含撤销恢复与 cycle 短期闭环）统一刷新计数，避免顶部数量停留在评分前
    if (native.rustReviewHead) ensureReviewHead();
    let raw: any = null;
    if (active.restoreCardId) {
      raw = await fetchCardAsync(active.restoreCardId);
      active.restoreCardId = null;
    }
    if (!raw && active.cycle) {
      const target = scaleWholeShortTermTarget(active.cycle, (id) => {
        const r = JSON.parse(native.scaleCardGet!(id));
        return r && !r.missing ? r : null;
      }, now);
      if (!target) {
        active.cycle = undefined;
      } else {
        const within = target.card.dueAt <= now + cfg.settings.learnAheadMinutes * 60000;
        if (!within) {
          active.current = null;
          return { sessionId: active.id, deckId: active.deckId || '__all__', card: null, item: null, completed: active.completed, remaining: 0, canUndo: active.history.length > 0, scaleMode: true };
        }
        raw = target.raw;
      }
    }
    if (!raw) {
      if (active.intradayDueAt && now >= active.intradayDueAt) {
        active.queue = [];
        active.intradayDueAt = undefined;
      }
      while (!raw) {
        if (active.queue.length === 0) {
          const head = native.rustReviewHead
            ? ensureReviewHead()
            : await callNativeSyncAsync(
            'scaleReviewQueueHead',
            JSON.stringify({ deckId: active.deckId || '', limit: 50 }),
            () => JSON.parse(native.scaleReviewQueueHead!(active.deckId || '', 50)),
          );
          if (head?.counts) {
            active.counts = {
              new: Number(head.counts.new || 0),
              learning: Number(head.counts.learning || 0),
              review: Number(head.counts.review || 0),
            };
          }
          if (typeof head?.deckTitle === 'string' && head.deckTitle) active.deckTitle = head.deckTitle;
          const items: any[] = (head.items || []).filter((x: any) => !x.prereqLocked);
          if (!items.length) {
            active.current = null;
            return { sessionId: active.id, deckId: active.deckId || '__all__', deckTitle: active.deckTitle || '', card: null, item: null, completed: active.completed, remaining: 0, counts: active.counts || { new: 0, learning: 0, review: 0 }, canUndo: active.history.length > 0, scaleMode: true };
          }
          const dueNowCount = Number(head.dueNowCount ?? items.length);
          let orderedIds = items.map((x: any) => String(x.id));
          if (dueNowCount === 0 && active.lastGradedId && active.lastGradedAt && now - active.lastGradedAt < 10000 && orderedIds.length > 1 && orderedIds[0] === active.lastGradedId) {
            orderedIds = [...orderedIds.slice(1), orderedIds[0]];
          }
          active.queue.push(...(native.rustReviewHead ? orderedIds.slice(0, 1) : orderedIds));
        }
        const nextId = active.queue.shift()!;
        const candidate = await fetchCardAsync(nextId);
        if (candidate) raw = candidate;
      }
    }
    const card = serializeScaleCardDetail(raw);
    active.current = raw;
    active.token = uuid();
    scaleShown = { token: active.token, at: now };
    const pseudoCard = scalePseudoReviewCard(raw, now);
    const sched = await schedulerFor(pseudoCard.deckId || active.deckId || null, cfg);
    const plan = gradePlan(cfg, pseudoCard, sched, now, queryScaleReviewLoadWindow);
    const previews: Record<string, string> = {};
    const member = active.cycle?.members.get(pseudoCard.id);
    for (const r of [1, 2, 3, 4] as const) {
      const scheduled = plan.grade(r, member?.returnState ?? (r === 1 ? member?.state : undefined));
      previews[String(r)] = formatScaleReviewPreview(scheduled, now, hour);
    }
    let counts = active.counts ? { ...active.counts } : { new: 0, learning: 0, review: 0 };
    let deckTitle = active.deckTitle || '';
    try {
      if (native.rustReviewHead) deckTitle = active.deckId
        ? cfg.decks.find(deck => deck.id === active.deckId)?.title || '' : '全部牌组';
      const decks = native.rustReviewHead ? [] : scaleBootCache?.data?.decks || [];
      const targetId = active.deckId || pseudoCard.deckId || DEFAULT_REVIEW_DECK_ID;
      const dk = decks.find((x: any) => x.id === targetId);
      if (dk) {
        // 顶部计数以本次队列头为准；首屏缓存可能停留在进入复习前，只在没有队列头计数时兜底。
        if (!active.counts) counts = { new: Number(dk.newCount || 0), learning: Number(dk.learningCount || 0), review: Number(dk.reviewCount || 0) };
        if (!deckTitle) deckTitle = dk.title || '';
      } else if (!active.counts && !active.deckId && decks.length) {
        let n = 0; let l = 0; let rv = 0;
        for (const d of decks) { n += Number(d.newCount || 0); l += Number(d.learningCount || 0); rv += Number(d.reviewCount || 0); }
        counts = { new: n, learning: l, review: rv };
        if (!deckTitle) deckTitle = '全部牌组';
      }
    } catch { /* 计数失败不影响复习 */ }
    const activeState = pseudoCard.stage === 0 ? 'new' : pseudoCard.stage === 2 ? 'review' : 'learning';
    return {
      sessionId: active.id,
      deckId: active.deckId || '__all__',
      deckTitle,
      token: active.token,
      revision: card.revision,
      completed: active.completed,
      remaining: native.rustReviewHead ? Math.max(1, counts.new + counts.learning + counts.review) : active.queue.length + 1,
      counts,
      canUndo: active.history.length > 0,
      previews,
      card,
      item: { id: card.id, token: active.token, revision: card.revision, previews, card, state: activeState },
      scaleMode: true,
    };
  }

  const api = {
    optimize,
    optimizeBatch,
    async minimumRetention(id: string | null = null) {
      const profiles = reviewProfiles(db);
      const targetId = id === '' || id === '__all__' ? null : id;
      const profile = targetId === null ? profiles.resolve(null) : profiles.config(targetId).effective;
      return estimateMinimumRetentionFsrs6(profile, (s) => buildScheduler(s, profiles.settings.dayStartHour));
    },
    async simulateWorkload(id: string | null = null) {
      const now = Date.now();
      const targetId = id === '' || id === '__all__' ? null : id;
      if (targetId !== null && !db.decks.some((d) => d.id === targetId)) {
        throw Error('牌组不存在或已删除。');
      }
      const scope = deckSubtree(targetId);
      const blocked = dependencies(db, now).blocked;
      const dayStartHour = normalizeSettings(db.settings).dayStartHour;
      return simulateWorkloadFsrs6(db, scope, blocked, (s) => buildScheduler(s, dayStartHour), now);
    },
    async previewReschedule(
      input:
        | { kind: 'settings'; patch: Record<string, unknown> }
        | { kind: 'deck'; id: string; overrides: Partial<DeckSettings> | null }
        | { kind: 'optimize'; id: string | null; token: string; confirmed?: boolean }
        | { kind: 'batch'; token: string },
    ) {
      const now = Date.now();
      const mounted = isMountedLibrary();
      const signature = mounted ? '' : JSON.stringify(db);
      if (!input || typeof input !== 'object') throw Error('重排预览参数无效。');

      if (input.kind === 'settings') {
        const { next, normalized, syncTouched, patch } = computeNextSettingsDb(db, input.patch, now);
        if (!normalized.rescheduleOnChange || (!mounted && !hasRescheduleSettingDiff(db, next, null))) {
          return { needed: false as const };
        }
        if (mounted) return previewMountedReschedule(next, null, [null], now, () => {
          if ('dayStartHour' in patch) lastBuriedCleanupDay = 0;
          return { settings: pickExposedSettings(normalized, now, defaultTodoTitle()) };
        }, input.kind);
        const planned = await planRescheduleFsrs6(db, next, null, (s) => buildScheduler(s, normalized.dayStartHour), now);
        const token = uuid();
        pendingReschedule = {
          token,
          signature,
          apply: () => {
            const prevDb = db;
            const finalDb = applyRescheduleChanges(next, planned.changes);
            if (syncTouched) {
              persistProfiles(finalDb);
            } else {
              saveSnapshot(JSON.stringify(finalDb));
            }
            queueRescheduleOps(prevDb, finalDb, planned.changes, Date.now());
            if ('dayStartHour' in patch) lastBuriedCleanupDay = 0;
            db = finalDb;
            schedulerCache.clear();
            clearReviewQueue();
            if (session?.current) {
              const cur = getCard(session.current);
              if (cur && cur.dueAt > Date.now()) session.current = null;
            }
            return {
              settings: pickExposedSettings(normalized, now, defaultTodoTitle()),
              rescheduled: planned.changes.length,
              summary: planned.summary,
            };
          },
        };
        return { needed: true as const, token, summary: planned.summary };
      }

      if (input.kind === 'deck') {
        const { next, config } = computeNextDeckConfigDb(db, { id: input.id, overrides: input.overrides });
        if (!normalizeSettings(next.settings).rescheduleOnChange) {
          return { needed: false as const };
        }
        const scopeDeckIds = deckSubtree(input.id);
        if (!mounted && !hasRescheduleSettingDiff(db, next, scopeDeckIds)) {
          return { needed: false as const };
        }
        if (mounted) return previewMountedReschedule(next, scopeDeckIds, [input.id], now, () => config, input.kind);
        const nextHour = normalizeSettings(next.settings).dayStartHour;
        const planned = await planRescheduleFsrs6(db, next, scopeDeckIds, (s) => buildScheduler(s, nextHour), now);
        const token = uuid();
        pendingReschedule = {
          token,
          signature,
          apply: () => {
            const prevDb = db;
            const finalDb = applyRescheduleChanges(next, planned.changes);
            persistProfiles(finalDb);
            queueRescheduleOps(prevDb, finalDb, planned.changes, Date.now());
            db = finalDb;
            schedulerCache.clear();
            clearReviewQueue();
            if (session?.current) {
              const cur = getCard(session.current);
              if (cur && cur.dueAt > Date.now()) session.current = null;
            }
            return { ...config, rescheduled: planned.changes.length, summary: planned.summary };
          },
        };
        return { needed: true as const, token, summary: planned.summary };
      }

      if (input.kind === 'optimize') {
        const saved = candidate;
        if (!saved || saved.id !== input.id || input.token !== saved.token || (saved.confirm && input.confirmed !== true)) {
          throw Error('请先核对本次优化结果。');
        }
        if (saved.signature !== JSON.stringify(trainingData(input.id))) {
          candidate = undefined;
          throw Error('训练数据或设置已变化，请重新优化。');
        }
        const profiles = reviewProfiles(db);
        const targetProfile = input.id === null ? profiles.resolve(null) : profiles.config(input.id).effective;
        if (targetProfile.fsrsVersion !== 'FSRS-6') throw Error('仅支持 FSRS-6 模型。');
        if (!normalizeSettings(db.settings).rescheduleOnChange) {
          return { needed: false as const };
        }
        const fsrsWeights = [...saved.weights];
        let next: OfflineDbState;
        let resultFactory: () => any;
        const scopeDeckIds = input.id === null ? null : deckSubtree(input.id);
        if (input.id === null) {
          const computed = computeNextSettingsDb(db, { fsrsWeights }, now);
          next = computed.next;
          resultFactory = () => ({ settings: pickExposedSettings(computed.normalized, now, defaultTodoTitle()) });
        } else {
          const computed = computeNextDeckConfigDb(db, {
            id: input.id,
            overrides: { ...db.deckSettings[input.id], fsrsWeights },
          });
          next = computed.next;
          resultFactory = () => computed.config;
        }
        if (mounted) return previewMountedReschedule(next, scopeDeckIds, [input.id], now, () => {
          candidate = undefined;
          return resultFactory();
        }, input.kind);
        const planned = await planRescheduleFsrs6(db, next, scopeDeckIds, buildScheduler, now);
        const token = uuid();
        pendingReschedule = {
          token,
          signature,
          apply: () => {
            const prevDb = db;
            const finalDb = applyRescheduleChanges(next, planned.changes);
            persistProfiles(finalDb);
            queueRescheduleOps(prevDb, finalDb, planned.changes, Date.now());
            db = finalDb;
            candidate = undefined;
            schedulerCache.clear();
            clearReviewQueue();
            if (session?.current) {
              const cur = getCard(session.current);
              if (cur && cur.dueAt > Date.now()) session.current = null;
            }
            return { ...resultFactory(), rescheduled: planned.changes.length, summary: planned.summary };
          },
        };
        return { needed: true as const, token, summary: planned.summary };
      }

      if (input.kind === 'batch') {
        if (!batchJob || !input.token || batchJob.token !== input.token) {
          throw Error('批量优化任务已失效，请重新开始。');
        }
        const staged = batchJob.results.filter((r) => r.status === 'staged' && r.weights);
        if (!staged.length || !normalizeSettings(db.settings).rescheduleOnChange) {
          return { needed: false as const };
        }
        const next = buildBatchCandidateDb(db, batchJob, now);
        let scopeDeckIds: Set<string> | null = new Set<string>();
        for (const item of staged) {
          if (item.id === null) {
            scopeDeckIds = null;
            break;
          }
          const sub = deckSubtree(item.id);
          if (sub) {
            for (const dId of sub) scopeDeckIds.add(dId);
          }
        }
        if (mounted) {
          const job = batchJob;
          return previewMountedReschedule(next, scopeDeckIds, staged.map(item => item.id), now, () => {
            if (batchJob === job) {
              for (const item of staged) {
                item.status = 'applied';
                delete item.weights;
              }
            }
            return batchView();
          }, input.kind);
        }
        const planned = await planRescheduleFsrs6(db, next, scopeDeckIds, buildScheduler, now);
        const token = uuid();
        const activeJob = batchJob;
        pendingReschedule = {
          token,
          signature,
          apply: () => {
            const prevDb = db;
            const finalDb = applyRescheduleChanges(next, planned.changes);
            persistProfiles(finalDb);
            queueRescheduleOps(prevDb, finalDb, planned.changes, Date.now());
            db = finalDb;
            schedulerCache.clear();
            clearReviewQueue();
            if (session?.current) {
              const cur = getCard(session.current);
              if (cur && cur.dueAt > Date.now()) session.current = null;
            }
            if (batchJob === activeJob) {
              for (const item of activeJob.results) {
                if (item.status === 'staged') {
                  item.status = 'applied';
                  delete item.weights;
                }
              }
            }
            return { ...batchView(), rescheduled: planned.changes.length, summary: planned.summary };
          },
        };
        return { needed: true as const, token, summary: planned.summary };
      }

      throw Error('重排预览类型无效。');
    },
    async confirmReschedule(token: string) {
      if (
        !pendingReschedule ||
        typeof token !== 'string' ||
        !token ||
        pendingReschedule.token !== token ||
        ('signature' in pendingReschedule && pendingReschedule.signature !== JSON.stringify(db))
      ) {
        pendingReschedule = null;
        throw Error('预览已失效，请重新预览。');
      }
      const task = pendingReschedule;
      pendingReschedule = null;
      return task.apply();
    },
    async cancelReschedule(token?: string) {
      if (pendingReschedule && (!token || pendingReschedule.token === token)) {
        if ('cancel' in pendingReschedule) pendingReschedule.cancel();
        pendingReschedule = null;
      }
      return { ok: true };
    },
    async decks() {
      const scaleRev = streamingScaleRev();
      if (scaleRev !== null) {
        if (scaleZoneCache.rev !== scaleRev) {
          scaleZoneCache.rev = scaleRev;
          scaleZoneCache.todo = scaleZoneCache.decks = scaleZoneCache.system = null;
        }
        if (scaleZoneCache.decks) return scaleZoneCache.decks;
        const boot = scaleBoot(scaleRev);
        let totalNew = 0;
        let totalLearn = 0;
        let totalRev = 0;
        let totalDue = 0;
        let totalCards = 0;
        const decks = (boot.decks || []).map((d: any) => {
          const n = Number(d.newCount || 0);
          const l = Number(d.learningCount || 0);
          const r = Number(d.reviewCount ?? d.dueCount ?? 0);
          const due = n + l + r;
          const tot = Number(d.totalCount || 0);
          if (!d.parentId) {
            totalNew += n;
            totalLearn += l;
            totalRev += r;
            totalDue += due;
            totalCards += tot;
          }
          return {
            id: d.id,
            title: d.title,
            parentId: d.parentId ?? null,
            counts: { new: n, learning: l, review: r, newCount: n, learningCount: l, reviewCount: r, dueCount: due, totalCount: tot },
          };
        });
        const allCards = Number(boot.cardCount || totalCards);
        const lazyTree = allCards >= LAZY_TREE_THRESHOLD;
        const page = lazyTree
          ? { items: [] }
          : native.scaleTreeOutline
            ? JSON.parse(native.scaleTreeOutline('review'))
            : JSON.parse(native.scaleTreeChildren!('review', '', '', '', '', 500));
        const cards = (page.items || []).map((c: any) => ({
          id: c.id,
          deckId: c.deckId || DEFAULT_REVIEW_DECK_ID,
          kind: c.kind || 'cloze',
          title: c.title || '',
          position: Number(c.position ?? 0),
          dueAt: c.reviewEnabled ? (c.reviewDueAt || null) : null,
          enabled: Boolean(c.reviewEnabled),
          hold: Boolean(c.hold),
        }));
        scaleZoneCache.decks = {
          totals: { new: totalNew, learning: totalLearn, review: totalRev, newCount: totalNew, learningCount: totalLearn, reviewCount: totalRev, dueCount: totalDue, totalCount: totalCards },
          decks,
          cards,
          scaleMode: true,
          lazyTree,
          rev: scaleRev,
        };
        return scaleZoneCache.decks;
      }
      const now = Date.now();
      cleanupExpiredBuriedTags(now);
      const indexes = reviewIndexes(now);
      const totals = countsForScope(null, now, indexes);
      const decks = db.decks
        .map((d) => ({
          id: d.id,
          title: d.title,
          parentId: d.parentId,
          counts: countsForScope(deckSubtree(d.id), now, indexes),
        }));
      const cards = db.cards
        .filter((c) => c.kind === 'cloze')
        .map((c) => ({
          id: c.id,
          deckId: c.deckId || DEFAULT_REVIEW_DECK_ID,
          kind: c.kind,
          title: c.title,
          position: Number(c.position ?? 0),
          createdAt: c.createdAt,
          dueAt: c.enabled ? c.dueAt : null,
          enabled: Boolean(c.enabled),
          hold: c.tags.includes('hold'),
        }));
      return { totals, decks, cards };
    },
    async deckCards(deckId: string) {
      const now = Date.now();
      cleanupExpiredBuriedTags(now);
      const scope = deckSubtree(deckId);
      const graph = dependencies(db, now);
      const deckTitleMap = new Map(db.decks.map((d) => [d.id, d.title]));
      const clean = (s: string) => String(s || '').replace(/!?\[\[asset:[^\r\n]*?\]\]|\uFFFC/gi, '[附件]')
        .replace(/\s+/g, ' ').trim().slice(0, 80);
      const cards = db.cards
        .filter((c) => c.kind === 'cloze' && (!scope || scope.has(c.deckId)))
        .map((c) => {
          const prereq = graph.details(c.id);
          const isHold = c.tags.includes('hold');
          const isBuried = c.buriedUntil > now;
          const isPaused = !c.enabled && !isHold;
          let status = 'new';
          let statusLabel = '新卡';
          if (isHold) { status = 'hold'; statusLabel = '留存判断'; }
          else if (isPaused) { status = 'paused'; statusLabel = '待办暂停'; }
          else if (isBuried) { status = 'buried'; statusLabel = '已搁置'; }
          else if (prereq.blocked) { status = 'blocked'; statusLabel = '先修父卡锁定'; }
          else if (c.stage === 1 || c.stage === 3) { status = 'learning'; statusLabel = '学习中'; }
          else if (c.stage === 2) { status = 'review'; statusLabel = '复习'; }

          let dueText = statusLabel;
          if (status === 'review' || status === 'learning') {
            const d = new Date(c.dueAt || now);
            dueText = `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
          }
          const tags = formatTags(c);
          return {
            id: c.id,
            title: c.title,
            kind: c.kind,
            deckId: c.deckId,
            deckTitle: deckTitleMap.get(c.deckId) || '默认牌组',
            status,
            statusLabel,
            dueAt: c.dueAt,
            dueText,
            questionSnippet: clean(c.content),
            answerSnippet: clean(c.answer),
            tagsText: tags.map((t) => t.label).join(' '),
            blocked: prereq.blocked,
            tags,
          };
        });
      return { cards };
    },
    async startStudy(deckId: string | null) {
      if (isStreamingScaleMode() && (native.rustReviewHead || native.scaleReviewQueueHead) && native.scaleReviewGrade) {
        scaleTodoSession = null;
        session = null;
        const cfg = getScaleStudyConfig();
        scaleReviewSession = {
          id: uuid(),
          deckId: deckId && deckId !== '__all__' ? deckId : null,
          queue: [],
          current: null,
          token: '',
          completed: 0,
          history: [],
          dayStart: dayStartMs(Date.now(), cfg.settings.dayStartHour),
        };
        return { snapshot: await showScaleReview(scaleReviewSession) };
      }
      const now = Date.now();
      cleanupExpiredBuriedTags(now);
      todoSession = null;
      undoStack.length = 0;
      session = {
        id: uuid(),
        deckId: deckId && deckId !== '__all__' ? deckId : null,
        queue: [],
        current: null,
        token: uuid(),
        completed: 0,
        dayStart: dayStartMs(now, normalizeSettings(db.settings).dayStartHour),
      };
      return { snapshot: await buildSnapshot() };
    },
    async againDependents(payload: { sessionId: string }) {
      if (scaleReviewSession && scaleReviewSession.id === payload.sessionId && scaleReviewSession.current && native.scalePrereqDependents) {
        const res = JSON.parse(native.scalePrereqDependents(scaleReviewSession.current.id));
        return { choices: (res.items || []).map((c: any) => ({ id: String(c.id), title: String(c.title || ''), revision: Number(c.reviewRevision ?? c.revision ?? 1) })) };
      }
      if (!session || session.id !== payload.sessionId || !session.current) return { choices: [] };
      const prereq = dependencies(db, Date.now()).details(session.current);
      return { choices: prereq.cards.map(({ id, title, revision }) => ({ id, title, revision })) };
    },
    async grade(payload: { sessionId: string; token?: string; revision?: number; rating: 1 | 2 | 3 | 4; againChildren?: Array<{ id: string; revision: number }> }) {
      if (scaleReviewSession && scaleReviewSession.id === payload.sessionId && scaleReviewSession.current && native.scaleReviewGrade) {
        const cur = scaleReviewSession.current;
        const originSession = storageSession;
        if (native.rustReviewHead && (payload.token !== scaleReviewSession.token || payload.revision !== cur.revision)) throw Error('复习会话已改变。');
        if (![1, 2, 3, 4].includes(payload.rating)) throw Error('评价无效。');
        const now = Date.now();
        const cfg = getScaleStudyConfig();
        const profiles = reviewProfiles(cfg);
        const pseudoCard = scalePseudoReviewCard(cur, now);
        const profile = profiles.resolve(pseudoCard.deckId || scaleReviewSession.deckId || null);
        const sched = await schedulerFor(pseudoCard.deckId || scaleReviewSession.deckId || null, cfg);
        const revState = pseudoCard.state;
        const prevCycle = scaleReviewSession.cycle;
        const member = prevCycle?.members.get(pseudoCard.id);
        const repeatState = member?.returnState ?? (payload.rating === 1 ? member?.state : undefined);
        const plan = gradePlan(cfg, pseudoCard, sched, now, queryScaleReviewLoadWindow);
        const scheduled = plan.grade(payload.rating, repeatState);
        const storedAfter = JSON.parse(scheduled.serializedState || '{}');
        const leech = computeScaleLeechApply(pseudoCard, payload.rating, scheduled, cfg.settings, profile, now);
        const durationMs = scaleShown?.token === scaleReviewSession.token ? Math.max(0, Math.min(600000, now - scaleShown.at)) : undefined;
        const detailsObj: Record<string, unknown> = {
          ...(repeatState ? { shortTermRepeat: true } : {}),
          ...(durationMs !== undefined ? { durationMs } : {}),
          ...(leech?.leechEffect ? { leechEffect: leech.leechEffect } : {}),
        };
        const detailsJson = JSON.stringify(detailsObj);
        const eventId = uuid();
        const eventIds: string[] = [];
        const batch: Record<string, unknown>[] = [];
        const submit = (item: Record<string, unknown>) => {
          if (!native.rustReviewHead) return JSON.parse(native.scaleReviewGrade!(JSON.stringify(item)));
          batch.push(item);
          return { eventId: item.eventId };
        };
        let graded = submit({
          reviewRevision: cur.reviewRevision, nodeRevision: cur.revision, nextStage: scheduled.nextStage,
          id: cur.id,
          rating: payload.rating,
          algorithmVersion: plan.algorithmVersion,
          reviewedAt: now,
          nextDueAt: Number(scheduled.dueAtMs || now + DAY_MS),
          beforeState: revState ? JSON.stringify(revState) : 'null',
          afterState: scheduled.serializedState || '{}',
          details: detailsJson,
          ...(leech?.leechApply ? { leechApply: leech.leechApply } : {}),
          buryDirectParents: true,
          exceptParentId: prevCycle?.parent || '',
          eventId,
        });
        eventIds.push(graded?.eventId || eventId);
        // 同步：写入待发 fsrs 操作（与快照模式 commitReview 的 op 结构一致）
        if (native.queueOp) {
          native.queueOp(JSON.stringify({
            id: graded?.eventId || eventId, kind: 'fsrs', nodeId: cur.id, reviewedAt: now, rating: payload.rating,
            algorithmVersion: plan.algorithmVersion, beforeState: revState ? JSON.stringify(revState) : 'null',
            afterState: scheduled.serializedState || '{}', details: detailsJson, undoneAt: null,
          }));
        }
        const afterParentCard: StoredCard = {
          ...pseudoCard,
          enabled: leech?.leechApply.suspendToTodo ? false : pseudoCard.enabled,
          stage: scheduled.nextStage,
          dueAt: Number(scheduled.dueAtMs || now + DAY_MS),
          state: storedAfter,
        };
        if ((scheduled.nextStage === 1 || scheduled.nextStage === 3) && !Number(storedAfter?.dayLearning || 0)) {
          const nextDue = Number(scheduled.dueAtMs || now);
          scaleReviewSession.intradayDueAt = scaleReviewSession.intradayDueAt
            ? Math.min(scaleReviewSession.intradayDueAt, nextDue)
            : nextDue;
        }
        // 重来时选中的先修子卡一起重来（rating=1）
        const againChildren = Array.isArray(payload.againChildren) ? payload.againChildren : [];
        const afterChildCards: StoredCard[] = [];
        if (againChildren.length) {
          if (payload.rating !== 1) throw Error('评价无效。');
          const selected = native.rustReviewSelected
            ? JSON.parse(native.rustReviewSelected(JSON.stringify({ id: cur.id, ids: againChildren.map(v => v.id) })))
            : null;
          const candidates = new Set(selected ? Object.keys(selected) :
            JSON.parse(native.scalePrereqDependents ? native.scalePrereqDependents(cur.id) : '{"items":[]}').items?.map((x: any) => String(x.id)) || [],
          );
          for (const entry of againChildren) {
            const childId = String(entry?.id || '');
            if (!candidates.delete(childId)) throw Error('所选子卡的关系或复习状态已变化，请重新选择。');
            const cr = selected ? selected[childId] : JSON.parse(native.scaleCardGet!(childId));
            if (!cr || cr.missing || (native.rustReviewHead && cr.reviewRevision !== entry.revision)) throw Error('所选子卡的关系或复习状态已变化，请重新选择。');
            const childCard = scalePseudoReviewCard(cr, now);
            const crState = childCard.state;
            if (!crState || crState.dueAt == null || !crState.lastReviewAt) throw Error('所选子卡的关系或复习状态已变化，请重新选择。');
            const childProfile = profiles.resolve(childCard.deckId || scaleReviewSession.deckId || null);
            const childSched = await schedulerFor(childCard.deckId || scaleReviewSession.deckId || null, cfg);
            const childPlan = gradePlan(cfg, childCard, childSched, now, queryScaleReviewLoadWindow);
            const childRepeat = prevCycle?.members.get(childCard.id)?.state;
            const childOut = childPlan.grade(1, childRepeat);
            const childStoredAfter = JSON.parse(childOut.serializedState || '{}');
            const childLeech = computeScaleLeechApply(childCard, 1, childOut, cfg.settings, childProfile, now);
            const childDetails = JSON.stringify({
              ...(childRepeat ? { shortTermRepeat: true } : {}),
              ...(childLeech?.leechEffect ? { leechEffect: childLeech.leechEffect } : {}),
            });
            const childEvt = uuid();
            submit({
              reviewRevision: cr.reviewRevision, nodeRevision: cr.revision, nextStage: childOut.nextStage,
              id: cr.id, rating: 1, algorithmVersion: childPlan.algorithmVersion, reviewedAt: now,
              nextDueAt: Number(childOut.dueAtMs || now + DAY_MS),
              beforeState: JSON.stringify(crState), afterState: childOut.serializedState || '{}',
              details: childDetails,
              ...(childLeech?.leechApply ? { leechApply: childLeech.leechApply } : {}),
              buryDirectParents: false,
              eventId: childEvt,
            });
            if (native.queueOp) {
              native.queueOp(JSON.stringify({
                id: childEvt, kind: 'fsrs', nodeId: cr.id, reviewedAt: now, rating: 1,
                algorithmVersion: childPlan.algorithmVersion, beforeState: JSON.stringify(crState),
                afterState: childOut.serializedState || '{}', details: childDetails, undoneAt: null,
              }));
            }
            eventIds.push(childEvt);
            scaleReviewSession.queue = scaleReviewSession.queue.filter((q: string) => q !== childId);
            afterChildCards.push({
              ...childCard,
              enabled: childLeech?.leechApply.suspendToTodo ? false : childCard.enabled,
              stage: childOut.nextStage,
              dueAt: Number(childOut.dueAtMs || now + DAY_MS),
              state: childStoredAfter,
            });
            if ((childOut.nextStage === 1 || childOut.nextStage === 3) && !Number(childStoredAfter?.dayLearning || 0)) {
              const nextDue = Number(childOut.dueAtMs || now);
              scaleReviewSession.intradayDueAt = scaleReviewSession.intradayDueAt
                ? Math.min(scaleReviewSession.intradayDueAt, nextDue)
                : nextDue;
            }
          }
        }
        if (native.rustReviewHead) {
          graded = JSON.parse(native.scaleReviewGrade(JSON.stringify({ ...reviewContext(cfg, now), storageSession: originSession, batch })));
        }
        // 被自动搁置的直接父卡需移出本轮预取队列
        if (Array.isArray(graded?.buriedParents) && graded.buriedParents.length) {
          const buriedSet = new Set(graded.buriedParents.map((p: any) => String(p.id)));
          scaleReviewSession.queue = scaleReviewSession.queue.filter((q: string) => !buriedSet.has(q));
        }
        scaleReviewSession.history.push({ eventIds, cardId: cur.id, cycle: prevCycle });
        scaleReviewSession.cycle = afterShortGrade(prevCycle, afterParentCard, afterChildCards);
        scaleReviewSession.completed += 1;
        scaleReviewSession.lastGradedId = cur.id;
        scaleReviewSession.lastGradedAt = now;
        scaleReviewSession.current = null;
        invalidateScaleRevCache();
        return { snapshot: await showScaleReview(scaleReviewSession) };
      }
      if (!session || session.id !== payload.sessionId || !session.current) throw new Error('复习会话已改变。');
      const card = getCard(session.current);
      if (!card || (payload.token !== undefined && payload.token !== session.token) ||
          (payload.revision !== undefined && payload.revision !== card.revision)) throw Error('复习状态已改变。');
      const now = Date.now();
      const graph = dependencies(db, now);
      const cycle = session.cycle;
      if (cycle ? graph.target(cycle)?.id !== card.id : !isCardDue(card, now)) throw Error('请刷新复习队列。');
      if (![1, 2, 3, 4].includes(payload.rating) || (payload.againChildren !== undefined &&
          (payload.rating !== 1 || !Array.isArray(payload.againChildren)))) throw Error('评价无效。');
      const choices = new Set(graph.details(card.id).cards.map(c => c.id));
      const children = (payload.againChildren ?? []).map(entry => {
        const c = entry && getCard(entry.id);
        if (!c || !choices.delete(c.id) || !c.enabled || c.revision !== entry.revision || !c.state?.lastReviewAt)
          throw Error('所选子卡的关系或复习状态已变化，请重新选择。');
        return c;
      });
      const snapshot = JSON.stringify(db);
      const member = cycle?.members.get(card.id);
      const ops: Awaited<ReturnType<typeof applyFsrsToCard>>[] = [];
      try {
        ops.push(await applyFsrsToCard(card, payload.rating, now, uuid(),
          member?.returnState ?? (payload.rating === 1 ? member?.state : undefined),
          shown?.token === session.token ? Math.max(0,Math.min(600000,now-shown.at)) : undefined));
        for (const child of children) {
          ops.push(await applyFsrsToCard(child, 1, now, uuid(), cycle?.members.get(child.id)?.state));
        }
        dependencies(db, now).buryParents(card, cycle?.parent);
        if (native.commitReview(JSON.stringify(db), JSON.stringify(ops)) !== true)
          throw Error('评价保存失败，请重试。');
      } catch (error) {
        db = JSON.parse(snapshot);
        throw error;
      }
      undoStack.push({ snapshot, sessionId: session.id, cardId: card.id, cycle, eventIds: ops.map(op => op.id) });
      session.cycle = afterShortGrade(cycle, card, children);
      session.completed += 1;
      session.lastGradedId = card.id;
      session.lastGradedAt = now;
      session.current = null;
      return { snapshot: await buildSnapshot() };
    },
    async pauseActive(payload: { sessionId: string }) {
      if (isStreamingScaleMode() && native.scaleCardStateOp && scaleReviewSession && scaleReviewSession.id === payload.sessionId && scaleReviewSession.current) {
        const cur = scaleReviewSession.current;
        native.scaleCardStateOp(JSON.stringify({ id: cur.id, op: 'pauseReview', ...(storageSession ? { storageSession } : {}) }));
        scaleReviewSession.current = null;
        scaleReviewSession.history.length = 0;
        invalidateScaleRevCache();
        return { snapshot: await showScaleReview(scaleReviewSession) };
      }
      if (!session || session.id !== payload.sessionId || !session.current) throw new Error('复习会话已改变。');
      const card = getCard(session.current)!;
      const history = { snapshot: JSON.stringify(db), sessionId: session.id, cardId: card.id, cycle: session.cycle };
      changeReviewState(card, false);
      undoStack.push(history);
      return { snapshot: await buildSnapshot() };
    },
    async buryActive(payload: { sessionId: string }) {
      if (isStreamingScaleMode() && native.scaleCardStateOp && scaleReviewSession && scaleReviewSession.id === payload.sessionId && scaleReviewSession.current) {
        const cur = scaleReviewSession.current;
        native.scaleCardStateOp(JSON.stringify({ id: cur.id, op: 'bury', ...(storageSession ? { storageSession } : {}) }));
        scaleReviewSession.current = null;
        scaleReviewSession.history.length = 0;
        invalidateScaleRevCache();
        return { snapshot: await showScaleReview(scaleReviewSession) };
      }
      if (!session || session.id !== payload.sessionId || !session.current) throw new Error('复习会话已改变。');
      const card = getCard(session.current)!;
      const until = nextDayStartMs(Date.now(), normalizeSettings(db.settings).dayStartHour);
      const updated = {
        ...card, revision: card.revision + 1,
        buriedUntil: until,
        readingBuriedUntil: until,
        tags: card.tags.includes('buried') ? card.tags : [...card.tags, 'buried'],
      };
      const next = { ...db, cards: db.cards.map(c => c === card ? updated : c) };
      saveSnapshot(JSON.stringify(next));
      undoStack.push({ snapshot: JSON.stringify(db), sessionId: session.id, cardId: card.id, cycle: session.cycle });
      db = next;
      clearReviewQueue();
      session.current = null;
      return { snapshot: await buildSnapshot() };
    },
    async setHold(payload: { id: string; hold: boolean; sessionId?: string }) {
      if (isStreamingScaleMode() && native.scaleCardStateOp) {
        const active = payload.sessionId && scaleReviewSession?.id === payload.sessionId ? scaleReviewSession : null;
        if (payload.sessionId && !active) throw Error('复习会话已改变。');
        const beforeRaw = JSON.parse(native.scaleCardGet!(payload.id));
        const raw = JSON.parse(native.scaleCardStateOp(JSON.stringify({ id: payload.id, op: payload.hold ? 'hold' : 'unhold', ...(storageSession ? { storageSession } : {}) })));
        // 同步：留存/解除生成与快照模式一致的 schedule 待发操作
        if (native.queueOp && beforeRaw && !beforeRaw.missing) {
          try {
            const event = retentionEvent(scaleStoredCard(beforeRaw), scaleStoredCard(raw), Date.now(), uuid);
            if (event) native.queueOp(JSON.stringify(event));
          } catch { /* 缺少同步依据时只保留本机排程 */ }
        }
        invalidateScaleRevCache();
        if (active && payload.hold && active.current?.id === payload.id) active.current = null;
        return { card: serializeScaleCardDetail(raw), snapshot: active ? await showScaleReview(active) : null };
      }
      const card = getCard(payload.id);
      if (!card) throw new Error('卡片不存在。');
      const active = payload.sessionId && session?.id === payload.sessionId ? session : null;
      if (payload.sessionId && !active) throw Error('复习会话已改变。');

      const holdNow = Date.now();
      const updated = prepareRetention(card, payload.hold, holdNow);
      if (updated !== card) {
        const next = {
          ...db,
          cards: db.cards.map(c => c === card ? updated : c),
          operationLogs: appendOpLogs(db.operationLogs, [
            { nodeId: card.id, at: holdNow, category: 'operation', label: payload.hold ? '留存判断' : '取消留存判断' },
          ]),
        };
        const history = active && { snapshot: JSON.stringify(db), sessionId: active.id, cardId: card.id, cycle: active.cycle };
        const event = native.commitHold && retentionEvent(card, updated, Date.now(), uuid);
        if (!event && native.commitHold && native.syncStatus && JSON.parse(native.syncStatus()).sync?.enabled)
          throw Error('此卡有其他排程状态，暂不能同步留存，已保留原状。');
        if (event) {
          if (native.commitHold!(JSON.stringify(next), JSON.stringify(event)) !== true)
            throw Error('留存写入失败，已保留原状。');
        } else saveSnapshot(JSON.stringify(next));
        db = next;
        clearReviewQueue();
        if (history) undoStack.push({ ...history, holdId: event?.id });
        if (session?.current === card.id && payload.hold) session.current = null;
      }
      return { card: serializeCardDetail(updated), snapshot: active ? await buildSnapshot() : null };
    },
    async undo(sessionId: string) {
      if (scaleReviewSession && scaleReviewSession.id === sessionId) {
        const entry = scaleReviewSession.history[scaleReviewSession.history.length - 1];
        if (!entry || !native.scaleUndoReviewGrade) throw new Error('没有可撤销的操作。');
        const ids = entry.eventIds || [];
        for (const eventId of native.rustReviewHead ? ids.slice(0, 1) : [...ids].reverse()) {
          native.scaleUndoReviewGrade(JSON.stringify({ storageSession, eventId }));
        }
        scaleReviewSession.history.pop();
        scaleReviewSession.cycle = entry.cycle;
        scaleReviewSession.queue = [];
        scaleReviewSession.intradayDueAt = undefined;
        scaleReviewSession.current = null;
        scaleReviewSession.restoreCardId = entry.cardId;
        scaleReviewSession.completed = Math.max(0, scaleReviewSession.completed - 1);
        invalidateScaleRevCache();
        return { snapshot: await showScaleReview(scaleReviewSession) };
      }
      const entry = undoStack[undoStack.length - 1];
      if (!entry || entry.sessionId !== sessionId || session?.id !== sessionId) throw new Error('没有可撤销的操作。');
      const restored: OfflineDbState = JSON.parse(entry.snapshot);
      // 复习撤销不能回退评价之后的设置、牌组修改或清空凭据。
      restored.settings = db.settings;
      restored.deckSettings = db.deckSettings;
      restored.deckVersions = db.deckVersions;
      restored.deckEdited = db.deckEdited;
      restored.deckPending = db.deckPending;
      const serialized = JSON.stringify(restored);
      if (entry.holdId) {
        if (native.undoHold?.(serialized, entry.holdId) !== true)
          throw Error('留存已发送或撤销失败，请核对当前状态。');
      } else if (entry.eventIds) {
        if (native.undoReview(serialized, JSON.stringify(entry.eventIds)) !== true)
          throw Error('撤销失败，请确认评价仍待发送后重试。');
      } else saveSnapshot(serialized);
      db = restored;
      undoStack.pop();
      if (session && session.id === sessionId) {
        session.cycle = entry.cycle;
        session.current = entry.cardId;
        session.token = uuid();
        session.completed = Math.max(0, session.completed - 1);
        clearReviewQueue();
      }
      return { snapshot: await buildSnapshot() };
    },
    async cardDetail(id: string) {
      if (isStreamingScaleMode()) {
        const raw = await callNativeSyncAsync(
          'scaleCardGet',
          JSON.stringify({ id }),
          () => JSON.parse(native.scaleCardGet!(id)),
        );
        if (!raw || raw.missing) throw new Error('卡片不存在。');
        return { card: serializeScaleCardDetail(raw) };
      }
      ensureFreshDb();
      cleanupExpiredBuriedTags(Date.now());
      const card = serializeCardDetail(id);
      if (!card) throw new Error('卡片不存在。');
      return { card };
    },
    async saveCard(id: string, payload: { title?: string; content?: string; answer?: string; tagsText?: string; priority?: number; sessionId?: string }) {
      if (isStreamingScaleMode()) {
        const cur = JSON.parse(native.scaleCardGet!(id));
        if (!cur || cur.missing) throw new Error('卡片不存在。');
        const nextTags = typeof payload.tagsText === 'string'
          ? [...new Set(splitTags(payload.tagsText).map(tagFromLabel))]
          : (Array.isArray(cur.tags) ? cur.tags : []);
        native.scaleCardSave!(JSON.stringify({
          storageSession,
          id,
          expectedRevision: cur.revision,
          title: typeof payload.title === 'string' && payload.title.trim() ? payload.title.trim() : cur.title,
          content: typeof payload.content === 'string' ? payload.content : cur.content,
          answer: typeof payload.answer === 'string' ? payload.answer : cur.answer,
          priority: typeof payload.priority === 'number' ? payload.priority : cur.priority,
          tags: nextTags,
        }));
        if (typeof payload.priority === 'number' && payload.priority !== Number(cur.priority ?? 5) && native.scaleCardStateOp) {
          const now = Date.now();
          const cfg = getScaleStudyConfig();
          const meta = cur.readingLastAt != null && native.scaleTodoCardScheduleMeta
            ? JSON.parse(native.scaleTodoCardScheduleMeta(JSON.stringify({ nodeId: id, lastReadAt: Number(cur.readingLastAt), fromMs: 0, toMs: 0 })))
            : null;
          const plan = planScaleTodoPriorityChange(cfg, cur, meta, payload.priority, now);
          if (plan) {
            native.scaleCardStateOp(JSON.stringify({
              id,
              op: 'priority',
              priority: payload.priority,
              readingDueAt: plan.dueAt,
              readingIntervalMs: plan.intervalMs,
              todoAdjustment: { event: plan.event, cycle: plan.cycle },
              ...(storageSession ? { storageSession } : {}),
            }));
          }
        }
        invalidateScaleRevCache();
        const fresh = JSON.parse(native.scaleCardGet!(id));
        return { card: serializeScaleCardDetail(fresh) };
      }
      if (payload.sessionId && session?.id !== payload.sessionId) throw new Error('复习会话已改变。');
      const card = getCard(id);
      if (!card) throw new Error('卡片不存在。');
      if ((card.readingPointsProtected || "readingPointLedger" in card) &&
        ((typeof payload.content === 'string' && payload.content !== card.content) ||
         (typeof payload.answer === 'string' && payload.answer !== card.answer)))
        throw Error('卡片有阅读点或待核对记录，请在桌面端编辑正文。');
      if (card.tags?.includes('hold')) throw Error('请先取消留存判断。');
      const tags = typeof payload.tagsText === 'string' ? [...new Set(splitTags(payload.tagsText).map(tagFromLabel))] : null;
      if (tags && tags.includes('hold') !== card.tags.includes('hold')) throw Error('请使用留存判断操作切换状态。');
      const updated = { ...card, revision: card.revision + 1 };
      let contentChanged = false;
      if (typeof payload.title === 'string' && payload.title.trim()) {
        const nextTitle = payload.title.trim();
        if (nextTitle !== card.title) contentChanged = true;
        updated.title = nextTitle;
      }
      if (typeof payload.content === 'string') {
        if (payload.content !== card.content) contentChanged = true;
        updated.content = payload.content;
      }
      if (typeof payload.answer === 'string') {
        if (payload.answer !== card.answer) contentChanged = true;
        updated.answer = payload.answer;
      }
      if (typeof payload.priority === 'number' && Number.isInteger(payload.priority) && payload.priority >= 0 && payload.priority <= 10) {
        updated.priority = payload.priority;
        if (payload.priority !== todoPriority(card)) {
          const plan = planSnapshotTodoPriorityChange(card, payload.priority, Date.now());
          if (plan) {
            updated.readingDueAt = plan.dueAt;
            updated.readingIntervalMs = plan.intervalMs;
            updated.todoAdjustment = { event: plan.event, cycle: plan.cycle };
          }
        }
      }
      if (contentChanged && card.readingPoints?.length) {
        updated.readingPoints = card.readingPoints.map(point => {
          const invalid = () => Error('阅读点已无法定位，请先核对或移除阅读点。');
          if (!point || typeof point !== 'object') throw invalid();
          const p = point as Record<string, unknown>;
          const key = p.section === 'answer' ? 'answer' : 'content';
          const before = card[key] || '', after = updated[key] || '';
          if (before === after) return point;
          const spans = Array.isArray(p.ranges) ? p.ranges : [p];
          if (!spans.length) throw invalid();
          const ranges = spans.map(span => {
            if (!span || !Number.isSafeInteger(span.start) || !Number.isSafeInteger(span.end) ||
                span.start < 0 || span.end <= span.start || span.end > before.length) throw invalid();
            return { start: Number(span.start), end: Number(span.end) };
          });
          const mapped = remapAnchor(before, after, { ...makeAnchor(before, ranges[0].start, ranges[0].end), ranges });
          if (!mapped?.ranges?.length) throw invalid();
          const first = mapped.ranges[0];
          return { ...p, ranges: mapped.ranges, ...('start' in p ? first : {}),
            ...('quote' in p ? { quote: mapped.quote } : {}) };
        });
      }
      if (contentChanged) updated.contentUpdatedAt = Date.now();
      if (tags) updated.tags = tags;
      const next = { ...db, cards: db.cards.map(c => c === card ? updated : c) };
      persistEdit(id, next);
      db = next;
      return {
        card: serializeCardDetail(id),
        snapshot: payload.sessionId && session ? await buildSnapshot() : null,
      };
    },
    async setCardPriority(id: string, payload: { priority: number }) {
      const p = Number(payload?.priority);
      if (!Number.isInteger(p) || p < 0 || p > 10) throw new Error('优先度需为 0–10 的整数。');
      const now = Date.now();
      if (isStreamingScaleMode() && native.scaleCardStateOp) {
        const beforeRaw = JSON.parse(native.scaleCardGet!(id));
        const cfg = getScaleStudyConfig();
        const needMeta =
          beforeRaw &&
          !beforeRaw.missing &&
          !beforeRaw.hold &&
          beforeRaw.readingEnabled &&
          !(beforeRaw.kind === 'cloze' && beforeRaw.reviewEnabled) &&
          Number(beforeRaw.readingDueAt || 0) > now &&
          Number(beforeRaw.readingReps || 0) > 0 &&
          beforeRaw.readingLastAt != null;
        const meta = needMeta && native.scaleTodoCardScheduleMeta
          ? JSON.parse(native.scaleTodoCardScheduleMeta(JSON.stringify({
              nodeId: id,
              lastReadAt: Number(beforeRaw.readingLastAt),
              fromMs: 0,
              toMs: 0,
            })))
          : null;
        const plan = planScaleTodoPriorityChange(cfg, beforeRaw, meta, p, now);
        const raw = JSON.parse(native.scaleCardStateOp(JSON.stringify({
          id,
          op: 'priority',
          priority: p,
          ...(plan
            ? {
                readingDueAt: plan.dueAt,
                readingIntervalMs: plan.intervalMs,
                todoAdjustment: { event: plan.event, cycle: plan.cycle },
              }
            : {}),
          ...(storageSession ? { storageSession } : {}),
        })));
        queueScaleScheduleOp(beforeRaw, raw, now);
        invalidateScaleRevCache();
        return { card: serializeScaleCardDetail(raw) };
      }
      const card = getCard(id);
      if (!card) throw new Error('卡片不存在。');
      const plan = planSnapshotTodoPriorityChange(card, p, now);
      const updated: StoredCard = {
        ...card,
        priority: p,
        ...(plan
          ? {
              readingDueAt: plan.dueAt,
              readingIntervalMs: plan.intervalMs,
              todoAdjustment: { event: plan.event, cycle: plan.cycle },
            }
          : {}),
        revision: card.revision + 1,
      };
      const next = {
        ...db,
        cards: db.cards.map(c => c === card ? updated : c),
        operationLogs: appendOpLogs(db.operationLogs, [
          { nodeId: card.id, at: now, category: 'operation', label: '修改优先度' },
        ]),
      };
      saveSnapshot(JSON.stringify(next));
      db = next;
      return { card: serializeCardDetail(id) };
    },
    async setCardPaused(id: string, payload: { enabled: boolean; sessionId?: string; memoryMode?: 'preserve' | 'new' }) {
      const memoryMode: 'preserve' | 'new' = payload?.memoryMode === 'new' ? 'new' : 'preserve';
      if (payload?.memoryMode !== undefined && payload.memoryMode !== 'preserve' && payload.memoryMode !== 'new') {
        throw new Error('复习模式无效。');
      }
      if (memoryMode === 'new' && !payload?.enabled) throw new Error('复习模式无效。');
      if (isStreamingScaleMode() && native.scaleCardStateOp) {
        const beforeRaw = JSON.parse(native.scaleCardGet!(id));
        const raw = JSON.parse(native.scaleCardStateOp(JSON.stringify({
          id,
          op: payload.enabled ? 'resumeReview' : 'pauseReview',
          ...(payload.enabled ? { memoryMode } : {}),
          ...(storageSession ? { storageSession } : {}),
        })));
        queueScaleScheduleOp(beforeRaw, raw, Date.now());
        invalidateScaleRevCache();
        return { card: serializeScaleCardDetail(raw), snapshot: null };
      }
      if (payload.sessionId && session?.id !== payload.sessionId) throw new Error('复习会话已改变。');
      const card = getCard(id);
      if (!card) throw new Error('卡片不存在。');
      changeReviewState(card, Boolean(payload.enabled), memoryMode);
      return {
        card: serializeCardDetail(id),
        snapshot: payload.sessionId && session ? await buildSnapshot() : null,
      };
    },
    async setCardBuried(id: string, payload: { buried: boolean; sessionId?: string }) {
      if (isStreamingScaleMode() && native.scaleCardStateOp) {
        const beforeRaw = JSON.parse(native.scaleCardGet!(id));
        const raw = JSON.parse(native.scaleCardStateOp(JSON.stringify({ id, op: payload.buried ? 'bury' : 'unbury', ...(storageSession ? { storageSession } : {}) })));
        queueScaleScheduleOp(beforeRaw, raw, Date.now());
        invalidateScaleRevCache();
        return { card: serializeScaleCardDetail(raw), snapshot: null };
      }
      if (payload.sessionId && session?.id !== payload.sessionId) throw new Error('复习会话已改变。');
      const card = getCard(id);
      if (!card) throw new Error('卡片不存在。');
      if (card.tags.includes('hold')) throw Error('处于留存判断的卡片不提供此操作。');
      const now = Date.now();
      const settings = normalizeSettings(db.settings);
      const buried = Boolean(payload.buried);
      const until = buried ? nextDayStartMs(now, settings.dayStartHour) : 0;
      const tags = buried
        ? (card.tags.includes('buried') ? card.tags : [...card.tags, 'buried'])
        : card.tags.filter((t) => t !== 'buried');
      const updated: StoredCard = {
        ...card,
        buriedUntil: until,
        readingBuriedUntil: until,
        tags,
        revision: card.revision + 1,
      };
      const next = {
        ...db,
        cards: db.cards.map((c) => (c === card ? updated : c)),
        operationLogs: appendOpLogs(db.operationLogs, [
          { nodeId: card.id, at: now, category: 'operation', label: buried ? '搁置' : '取消搁置' },
        ]),
      };
      saveSnapshot(JSON.stringify(next));
      db = next;
      clearReviewQueue();
      if (buried && session?.current === card.id) session.current = null;
      if (buried && todoSession?.current === card.id) todoSession.current = null;
      return {
        card: serializeCardDetail(id),
        snapshot: payload.sessionId && session ? await buildSnapshot() : null,
      };
    },
    async setCardDue(id: string, payload: { target: 'review' | 'todo'; dueAt?: number; days?: number; sessionId?: string }) {
      if (isStreamingScaleMode() && native.scaleCardStateOp) {
        const target = payload.target === 'review' ? 'review' : 'todo';
        const now = Date.now();
        const settings = normalizeSettings(db.settings);
        let dueAtMs: number;
        if (typeof payload.dueAt === 'number' && Number.isFinite(payload.dueAt) && payload.dueAt > 0) {
          dueAtMs = Math.round(payload.dueAt);
        } else if (typeof payload.days === 'number' && Number.isFinite(payload.days) && payload.days >= 0 && payload.days <= 36500) {
          const d = Math.round(payload.days);
          dueAtMs = d === 0 ? now : offsetStudyDayStart(now, settings.dayStartHour, d);
        } else {
          throw Error('到期日无效。');
        }
        const beforeRaw = JSON.parse(native.scaleCardGet!(id));
        const raw = JSON.parse(native.scaleCardStateOp(JSON.stringify({
          id, op: target === 'review' ? 'setReviewDue' : 'setReadingDue', dueAt: dueAtMs,
          ...(storageSession ? { storageSession } : {}),
        })));
        queueScaleScheduleOp(beforeRaw, raw, Date.now());
        invalidateScaleRevCache();
        return { card: serializeScaleCardDetail(raw), snapshot: null };
      }
      if (payload.sessionId && session?.id !== payload.sessionId) throw new Error('复习会话已改变。');
      const card = getCard(id);
      if (!card) throw new Error('卡片不存在。');
      if (card.tags.includes('hold')) throw Error('处于留存判断的卡片不提供此操作。');
      const target = payload.target === 'review' ? 'review' : 'todo';
      if (target === 'review' && card.kind !== 'cloze') throw Error('只有检测卡可以设置复习到期日。');
      const now = Date.now();
      const settings = normalizeSettings(db.settings);
      let dueAtMs: number;
      if (typeof payload.dueAt === 'number' && Number.isFinite(payload.dueAt) && payload.dueAt > 0) {
        dueAtMs = Math.round(payload.dueAt);
      } else if (typeof payload.days === 'number' && Number.isFinite(payload.days) && payload.days >= 0 && payload.days <= 36500) {
        const d = Math.round(payload.days);
        dueAtMs = d === 0 ? now : offsetStudyDayStart(now, settings.dayStartHour, d);
      } else {
        throw Error('到期日无效。');
      }
      const updated: StoredCard = {
        ...card,
        stage: card.stage,
        buriedUntil: 0,
        readingBuriedUntil: 0,
        revision: card.revision + 1,
        tags: card.tags.filter((t) => t !== 'buried'),
      };
      if (target === 'review') {
        updated.dueAt = dueAtMs;
        if (card.stage === 0) {
          if (card.state && typeof card.state === 'object' && Object.keys(card.state).length > 0) {
            updated.state = {
              ...card.state,
              cardId: card.id,
              state: 0,
              dueAt: new Date(dueAtMs).toISOString(),
            };
          } else {
            updated.state = {};
          }
        } else {
          if (!card.state || typeof card.state !== 'object' || Object.keys(card.state).length === 0 || card.state.dueAt == null) {
            throw Error('已评价卡片缺少原复习排程。');
          }
          const nextState: Record<string, unknown> = {
            ...card.state,
            dueAt: new Date(dueAtMs).toISOString(),
          };
          const baseMs = nextState.lastReviewAt != null ? Date.parse(String(nextState.lastReviewAt)) : now;
          const refMs = Number.isFinite(baseMs) ? baseMs : now;
          const dayDiff = Math.max(0, Math.round(studyDayInterval(refMs, dueAtMs, settings.dayStartHour)));
          if (card.stage === 1 || card.stage === 3) {
            nextState.dayLearning = dueAtMs >= nextDayStartMs(refMs, settings.dayStartHour) ? 1 : 0;
            nextState.finalIntervalDays = nextState.dayLearning === 1 ? dayDiff : Math.max(0, (dueAtMs - refMs) / DAY_MS);
          } else if (card.stage === 2) {
            nextState.finalIntervalDays = dayDiff;
          }
          updated.state = nextState;
        }
      } else {
        updated.readingDueAt = dueAtMs;
      }
      const next = {
        ...db,
        cards: db.cards.map((c) => (c === card ? updated : c)),
        operationLogs: appendOpLogs(db.operationLogs, [
          { nodeId: card.id, at: now, category: 'operation', label: '设置到期日' },
        ]),
      };
      saveSnapshot(JSON.stringify(next));
      queueSnapshotScheduleOp(card, updated, now, 'set-due');
      db = next;
      clearReviewQueue();
      if (target === 'review' && session?.current === card.id && dueAtMs > now) session.current = null;
      if (target === 'todo' && todoSession?.current === card.id && dueAtMs > now) todoSession.current = null;
      return {
        card: serializeCardDetail(id),
        snapshot: payload.sessionId && session ? await buildSnapshot() : null,
      };
    },
    async resetCardTodo(id: string, payload: { sessionId?: string; undoToken?: string } = {}) {
      if (native.rustReset) return resetMountedCard(id, 'resetTodo', payload);
      if (payload.undoToken) throw Error('资料库已切换，请重试。');
      if (payload.sessionId && session?.id !== payload.sessionId) throw new Error('复习会话已改变。');
      const card = getCard(id);
      if (!card) throw new Error('卡片不存在。');
      if (card.tags.includes('hold')) throw Error('处于留存判断的卡片不提供此操作。');
      const now = Date.now();
      const settings = normalizeSettings(db.settings);
      const reviewing = card.kind === 'cloze' && card.enabled;
      const defaults = readingDefaults(settings, now);
      const updated: StoredCard = {
        ...card,
        readingEnabled: !reviewing,
        readingDueAt: defaults.readingDueAt,
        readingIntervalMs: 0,
        readingReps: 0,
        buriedUntil: reviewing ? card.buriedUntil : 0,
        readingBuriedUntil: reviewing ? card.buriedUntil : 0,
        readingPendingGrade: false,
        readingOrigin: todoOrigin(settings, Boolean(card.readingOrigin?.paused)),
        tags: reviewing ? card.tags : card.tags.filter((t) => t !== 'buried'),
        revision: card.revision + 1,
      };
      delete updated.readingLastAt;
      const next = {
        ...db,
        cards: db.cards.map((c) => (c === card ? updated : c)),
        operationLogs: appendOpLogs(db.operationLogs, [
          { nodeId: card.id, at: now, category: 'operation', label: '重置卡片待办数据' },
        ]),
      };
      saveSnapshot(JSON.stringify(next));
      queueSnapshotScheduleOp(card, updated, now, 'reset-todo');
      db = next;
      if (todoSession) {
        if (todoSession.current === card.id) todoSession.current = null;
        todoSession.history = todoSession.history.filter((h) => h.before.id !== card.id);
      }
      return {
        card: serializeCardDetail(id),
        snapshot: payload.sessionId && session ? await buildSnapshot() : null,
      };
    },
    async resetCardReview(id: string, payload: { sessionId?: string; undoToken?: string } = {}) {
      if (native.rustReset) return resetMountedCard(id, 'resetReview', payload);
      if (payload.undoToken) throw Error('资料库已切换，请重试。');
      if (payload.sessionId && session?.id !== payload.sessionId) throw new Error('复习会话已改变。');
      const card = getCard(id);
      if (!card) throw new Error('卡片不存在。');
      if (card.kind !== 'cloze') throw Error('请选择检测卡。');
      if (card.tags.includes('hold')) throw Error('处于留存判断的卡片不提供此操作。');
      const now = Date.now();
      const updated: StoredCard = {
        ...card,
        stage: 0,
        dueAt: now,
        buriedUntil: 0,
        readingBuriedUntil: 0,
        state: {},
        lapses: 0,
        algorithmVersion: 'ts-fsrs/6.0.0:' + reviewProfiles(db).resolve(card.deckId || null).fsrsVersion,
        tags: card.tags.filter((t) => t !== 'buried'),
        revision: card.revision + 1,
      };
      const next = {
        ...db,
        cards: db.cards.map((c) => (c === card ? updated : c)),
        operationLogs: appendOpLogs(db.operationLogs, [
          { nodeId: card.id, at: now, category: 'operation', label: '重置卡片复习数据' },
        ]),
      };
      saveSnapshot(JSON.stringify(next));
      queueSnapshotScheduleOp(card, updated, now, 'reset-review');
      db = next;
      clearReviewQueue();
      if (session?.current === card.id) session.current = null;
      for (let i = undoStack.length - 1; i >= 0; i -= 1) {
        if (undoStack[i].cardId === card.id) undoStack.splice(i, 1);
      }
      return {
        card: serializeCardDetail(id),
        snapshot: payload.sessionId && session ? await buildSnapshot() : null,
      };
    },
    async clearCardAlgorithm(id: string, payload: { sessionId?: string; undoToken?: string } = {}) {
      if (native.rustReset) return resetMountedCard(id, 'clearAlgorithm', payload);
      if (payload.undoToken) throw Error('资料库已切换，请重试。');
      if (payload.sessionId && session?.id !== payload.sessionId) throw new Error('复习会话已改变。');
      const card = getCard(id);
      if (!card) throw new Error('卡片不存在。');
      if (card.tags.includes('hold')) throw Error('处于留存判断的卡片不提供此操作。');
      const now = Date.now();
      const settings = normalizeSettings(db.settings);
      const reviewing = card.kind === 'cloze' && card.enabled;
      const defaults = readingDefaults(settings, now);
      const updated: StoredCard = {
        ...card,
        priority: settings.defaultPriority,
        stage: 0,
        dueAt: now,
        buriedUntil: 0,
        state: {},
        lapses: 0,
        readingEnabled: !reviewing,
        readingDueAt: defaults.readingDueAt,
        readingIntervalMs: 0,
        readingReps: 0,
        readingBuriedUntil: 0,
        readingPendingGrade: false,
        readingOrigin: todoOrigin(settings, false),
        tags: card.tags.filter((t) => t !== 'leech' && t !== 'later' && t !== 'buried'),
        revision: card.revision + 1,
      };
      if (card.kind === 'cloze') {
        updated.algorithmVersion = 'ts-fsrs/6.0.0:' + reviewProfiles(db).resolve(card.deckId || null).fsrsVersion;
      } else {
        delete updated.algorithmVersion;
      }
      delete updated.readingLastAt;
      const next: OfflineDbState = {
        ...db,
        cards: db.cards.map((c) => (c === card ? updated : c)),
        logs: db.logs.filter((l) => l.nodeId !== card.id),
        readingLogs: db.readingLogs.filter((l) => l.nodeId !== card.id),
        operationLogs: appendOpLogs(
          (db.operationLogs || []).filter((op) => op.nodeId !== card.id),
          [{ nodeId: card.id, at: now, category: 'operation', label: '归零卡片所有算法历史' }],
        ),
      };
      saveSnapshot(JSON.stringify(next), 'clear', card.id);
      queueSnapshotScheduleOp(card, updated, now, 'clear-algorithm-data');
      db = next;
      clearReviewQueue();
      undoStack.length = 0;
      if (session?.current === card.id) session.current = null;
      if (todoSession) {
        todoSession.history = todoSession.history.filter((h) => h.before.id !== card.id);
        if (todoSession.current === card.id) todoSession.current = null;
      }
      return {
        card: serializeCardDetail(id),
        snapshot: payload.sessionId && session ? await buildSnapshot() : null,
      };
    },
    async allTags() {
      const counts = new Map<string, number>();
      if (isStreamingScaleMode() && native.scaleAllTags) {
        const res = JSON.parse(native.scaleAllTags());
        for (const row of res.tags || []) {
          const raw = String(row?.raw || '');
          if (!raw || raw === 'hold' || raw === 'buried') continue;
          const label = raw === 'leech' ? 'leech' : tagLabel(raw);
          counts.set(label, (counts.get(label) || 0) + Number(row?.count || 0));
        }
      } else {
        ensureFreshDb();
        for (const c of db.cards) {
          for (const raw of c.tags || []) {
            if (raw === 'hold' || raw === 'buried') continue;
            const label = raw === 'leech' ? 'leech' : tagLabel(raw);
            counts.set(label, (counts.get(label) || 0) + 1);
          }
        }
      }
      const tags = [...counts.entries()]
        .map(([name, count]) => ({ name, count }))
        .sort((a, b) => b.count - a.count || a.name.localeCompare(b.name, 'zh-Hans-CN'));
      return { tags };
    },
    async getSettings() {
      const now = Date.now();
      const defaults = pickExposedSettings(normalizeSettings(undefined), now);
      const settings = pickExposedSettings(normalizeSettings(db.settings), now, defaultTodoTitle());
      return { settings, defaults };
    },
    async saveSettings(patch: Record<string, unknown>) {
      const now = Date.now();
      const { next, normalized, syncTouched, patch: effectivePatch } = computeNextSettingsDb(db, patch, now);
      if (isMountedLibrary() && (!storageSession || !native.rustSettingsSave)) throw Error('挂载库全局设置保存不可用。');
      if (native.rustSettingsSave) {
        native.rustSettingsSave(JSON.stringify({
          storageSession,
          settings: next.settings,
        }));
        invalidateScaleRevCache();
        if (syncTouched) schedulerCache.clear();
      } else if (syncTouched) {
        persistProfiles(next);
        schedulerCache.clear();
      } else {
        saveSnapshot(JSON.stringify(next));
      }
      if ('dayStartHour' in effectivePatch) lastBuriedCleanupDay = 0;
      db = next;
      clearReviewQueue();
      return { settings: pickExposedSettings(normalized, now, defaultTodoTitle()) };
    },
    async openDiary(_payload: { folderId?: string | null } = {}) {
      const now = Date.now();
      if (native.rustOpenDiary) {
        const result = JSON.parse(native.rustOpenDiary(JSON.stringify({ storageSession, now, tz: 'UTC' })));
        if (result.created) invalidateScaleRevCache();
        return { ...result, card: serializeScaleCardDetail(result.card) };
      }
      const d = new Date(dayStartMs(now,normalizeSettings(db.settings).actualDayStartHour));
      const pad = (n: number) => String(n).padStart(2, '0');
      const title = `${d.getUTCFullYear()}-${pad(d.getUTCMonth() + 1)}-${pad(d.getUTCDate())}`;
      const days = db.diaryDays;
      const target = days?.[title];
      const live = target && getCard(target);
      if (live && callRustDomain<string | null>('diaryTarget', { liveId: live.id })) {
        return { card: serializeCardDetail(live), created: false, folderId: live.folderId, folderCreated: false };
      }
      const defaultFolderId = db.folders.some(f => f.id === 'folder:unfiled') ? 'folder:unfiled' : null;
      const existing = db.folders.find(f => (f.parentId ?? null) === defaultFolderId && f.title === '日记');
      const folderCreated = !existing;
      const folderId = existing?.id ?? zoneCreate({ zone: 'todo', parentId: defaultFolderId, title: '日记' }, false).id;
      const card = baseCard({ kind: 'topic', title, content: '' }, true);
      card.folderId = folderId;
      card.parentId = folderId;
      db.cards.push(card);
      db.diaryDays = { ...days, [title]: card.id };
      try {
        persistDb();
      } catch (err) {
        db.diaryDays = days;
        db.cards.pop();
        if (folderCreated) db.folders.pop();
        throw err;
      }
      return { card: serializeCardDetail(card), created: true, folderId, folderCreated };
    },
    async trashMaintenance(action: 'trashDays' | 'trashCleanup' | 'trashPurge', value = '', library?: string) {
      const automatic = library === undefined;
      // 自动清理先做廉价判断，避免为检查回收站而触发整库快照解析（数秒）；
      // 原生 trashPending 只扫描快照是否含回收站数据，未提供时回退到内存 db 检查。
      if (automatic && (session || todoSession || pendingOperations > 1)) return;
      if (automatic) {
        const pending = typeof native.trashPending === 'function'
          ? Boolean(native.trashPending())
          : ('offlineTrash' in db || 'offlineDefaultTrashAt' in db);
        if (!pending) return;
      }
      if (pendingOperations > 1) throw Error('其他操作进行中，请稍后重试。');
      if (!native.manageLibrary || !native.listLibraries) throw Error('请更新安卓资料库组件。');
      const active = JSON.parse(native.listLibraries()).activeId;
      if (!automatic && library !== active) throw Error('资料库已切换，请重试。');
      const result = JSON.parse(native.manageLibrary(action, active, value));
      if (result.error) throw Error(result.error);
      if (result.changed) {
        snapshotUnavailable = true;
        undoStack.length = 0;
        zoneUndo.length = 0;
        db = loadDb(true);
        lastBuriedCleanupDay = 0;
        snapshotUnavailable = false;
      }
      return result;
    },
    async listLibraries() {
      if (native.listLibraries) {
        const res = JSON.parse(native.listLibraries());
        return libraryUnavailable || snapshotUnavailable ? { ...res, unavailable: true } : res;
      }
      return { activeId: 'default', libraries: [{ id: 'default', name: '默认资料库', active: true }] };
    },
    async createLibrary(name: string) {
      if (!native.createLibrary) throw new Error('当前环境不支持新建资料库。');
      return changeLibrary(() => native.createLibrary!(String(name || '')));
    },
    async switchLibrary(id: string) {
      if (!native.switchLibrary) throw new Error('当前环境不支持切换资料库。');
      const nextId = String(id || '');
      return changeLibrary(() => native.switchLibrary!(nextId), nextId);
    },
    async renameLibrary(id: string, name: string) {
      if (!native.renameLibrary) throw new Error('当前环境不支持重命名资料库。');
      const res = JSON.parse(native.renameLibrary(String(id || ''), String(name || '')));
      if (res.error) throw new Error(res.error);
      return res;
    },
    async deleteLibrary(id: string) {
      if (pendingOperations > 1) throw Error('其他操作进行中，请稍后重试。');
      if (!native.deleteLibrary) throw new Error('当前环境不支持删除资料库。');
      const res = JSON.parse(native.deleteLibrary(String(id || '')));
      if (res.error) throw new Error(res.error);
      let nextDb: OfflineDbState;
      try {
        nextDb = loadDb(true);
      } catch (err) {
        snapshotUnavailable = true;
        throw err;
      }
      todoSession = null;
      session = null;
      undoStack.length = 0;
      zoneUndo.length = 0;
      schedulerCache.clear();
      pendingReschedule = null;
      batchJob = null;
      db = nextDb;
      lastBuriedCleanupDay = 0;
      return { ...res, tree: await api.todoTree() };
    },
    async memoryTree(id: string, branch: string) {
      if (native.rustMemoryTree) {
        return JSON.parse(native.rustMemoryTree(JSON.stringify({ id, branch })));
      }
      return { tree: buildMemoryTree(id, branch) };
    },
    async renderMd(content: string, answer: string) {
      return { contentHtml: renderMd(content), answerHtml: renderMd(answer) };
    },
    async syncStatus() {
      if (isMountedLibrary()) return mountedSyncStatus();
      return callNativeSyncAsync('syncStatus', '', () => JSON.parse(native.syncStatus()));
    },
    async syncDiscoverLan() {
      if (isMountedLibrary()) {
        if (!native.mountedSyncAsync && !native.syncAsyncCall) return { peers: [] };
        return callMountedSyncAsync('syncDiscoverLan', '', () => {
          if (!native.syncDiscoverLan) throw Error('当前环境不支持局域网发现。');
          return JSON.parse(native.syncDiscoverLan());
        });
      }
      if (!native.syncDiscoverLan && !native.syncAsyncCall) return { peers: [] };
      return callNativeSyncAsync('syncDiscoverLan', '', () => JSON.parse(native.syncDiscoverLan!()));
    },
    async syncProbePeers() {
      if (isMountedLibrary()) {
        if (!native.mountedSyncAsync && !native.syncAsyncCall) return { results: [] };
        return callMountedSyncAsync('syncProbePeers', '', () => {
          if (!native.syncProbePeers) throw Error('当前环境不支持对端探测。');
          return JSON.parse(native.syncProbePeers());
        });
      }
      if (!native.syncProbePeers && !native.syncAsyncCall) return { results: [] };
      return callNativeSyncAsync('syncProbePeers', '', () => JSON.parse(native.syncProbePeers!()));
    },
    async syncConfig(payload: any) {
      if (isMountedLibrary()) return mountedSyncStatus(payload);
      const arg = JSON.stringify(payload);
      return callNativeSyncAsync('syncSaveConfig', arg, () => JSON.parse(native.syncSaveConfig(arg)));
    },
    async syncIndex() {
      return mountedSyncOp('rustSyncIndex');
    },
    async syncExportOps(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustSyncExportOps', args);
    },
    async syncApplyOps(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustSyncApplyOps', args);
    },
    async syncCursor(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustSyncCursor', args);
    },
    async syncConflictsList(args: Record<string, unknown> = {}) {
      const res = mountedSyncOp('rustSyncConflictsList', args);
      // 挂载库冲突列表只读：每项固定带 readOnly，调用方不得回落旧写入。
      const marked = (list: unknown) => (Array.isArray(list)
        ? list.map((item) => (item && typeof item === 'object' ? { ...(item as object), readOnly: true } : item))
        : []);
      return { ...res, content: marked(res.content), schedule: marked(res.schedule), settings: marked(res.settings) };
    },
    async syncScheduleResolve(args: Record<string, unknown> = {}) {
      const { session, ...input } = args;
      if (!storageSession || typeof session !== 'string' || !session.endsWith('|' + storageSession))
        throw Error('资料库已切换，请重新查看冲突。');
      const result = mountedSyncOp('rustSyncScheduleResolve', input);
      invalidateScaleRevCache();
      clearReviewQueue();
      return result;
    },
    async syncTreeConflicts(args: Record<string, unknown> = {}) {
      const result = mountedSyncOp('rustSyncTreeConflicts', args);
      return Array.isArray(result) ? result : [];
    },
    async syncTreeResolve(args: Record<string, unknown> = {}) {
      const { session, ...input } = args;
      if (!storageSession || typeof session !== 'string' || !session.endsWith('|' + storageSession))
        throw Error('资料库已切换，请重新查看冲突。');
      const result = mountedSyncOp('rustSyncTreeResolve', input);
      invalidateScaleRevCache();
      clearReviewQueue();
      return result;
    },
    async syncContentConflicts(args: Record<string, unknown> = {}) {
      const result = mountedSyncOp('rustSyncContentConflicts', args);
      return Array.isArray(result) ? result : [];
    },
    async syncContentResolve(args: Record<string, unknown> = {}) {
      const { session, ...input } = args;
      if (session !== undefined && session !== null && (typeof session !== 'string' || !storageSession || !session.endsWith('|' + storageSession)))
        throw Error('资料库已切换，请重新查看冲突。');
      const result = mountedSyncOp('rustSyncContentResolve', input);
      invalidateScaleRevCache();
      clearReviewQueue();
      return result;
    },
    async syncConflictDetail(args: Record<string, unknown> = {}) {
      // 挂载库只读冲突详情：Rust 已固定返回 readOnly:true，此处仅透传。
      return mountedSyncOp('rustSyncConflictDetail', args);
    },
    async syncConflictPeerHistory(args: Record<string, unknown> = {}) {
      // 挂载库排程冲突按需读取对端当前学习历史：仅经宿主异步通道，不写库、不缓存、不访问外部服务。
      const arg = JSON.stringify(args ?? {});
      const fallback = () => { throw Error('当前环境不支持读取对端当前学习历史。'); };
      const res = isMountedLibrary()
        ? await callMountedSyncAsync('syncConflictPeerHistory', arg, fallback)
        : await callNativeSyncAsync('syncConflictPeerHistory', arg, fallback);
      if (res && typeof res === 'object' && typeof res.error === 'string' && res.error) throw Error(res.error);
      const invalid = () => Error('对端返回的学习历史数据无效。');
      if (!res || typeof res !== 'object' || !Array.isArray(res.history) || res.history.length > 1000) throw invalid();
      if (typeof res.total !== 'number' || !Number.isSafeInteger(res.total) || res.total < 0) throw invalid();
      return { history: res.history, total: res.total };
    },
    async settingsSyncExport(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustSettingsSyncExport', args);
    },
    async settingsSyncReceive(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustSettingsSyncReceive', args);
    },
    async settingsSyncConflicts(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustSettingsSyncConflicts', args);
    },
    async settingsSyncResolveConflict(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustSettingsSyncResolveConflict', args);
    },
    async deckSettingsSyncExport(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustDeckSyncExport', args);
    },
    async deckSettingsSyncReceive(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustDeckSyncReceive', args);
    },
    async deckSettingsSyncConflicts(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustDeckSyncConflicts', args);
    },
    async deckSettingsSyncResolveConflict(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustDeckSyncResolveConflict', args);
    },
    async clearMarkersCollect(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustClearMarkersCollect', args);
    },
    async clearMarkersApply(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustClearMarkersApply', args);
    },
    async clearRatingsList(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustClearRatingsList', args);
    },
    async clearRatingsResolve(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustClearRatingsResolve', args);
    },
    async clearDecisionsCollect(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustClearDecisionsCollect', args);
    },
    async clearDecisionsApply(args: Record<string, unknown> = {}) {
      return mountedSyncOp('rustClearDecisionsApply', args);
    },
    async syncRun(full = false) {
      if (isMountedLibrary()) {
        if (pendingOperations) throw new Error(grading ? '正在评分，请稍后再同步。' : '本机操作进行中，请稍后再同步。');
        if (libraryUnavailable || !storageSession) throw Error('无法确认当前资料库，请重新选择资料库。');
        const origin = storageSession;
        const res = await callMountedSyncAsync(
          'syncRun',
          JSON.stringify({ full: Boolean(full), storageSession: origin }),
          () => { throw Error('当前挂载库网络同步不可用。'); },
        );
        if (libraryUnavailable || storageSession !== origin) throw Error('资料库已切换，请重新打开页面。');
        if (res?.error) throw new Error(res.error);
        todoSession = null;
        session = null;
        undoStack.length = 0;
        zoneUndo.length = 0;
        schedulerCache.clear();
        pendingReschedule = null;
        batchJob = null;
        invalidateScaleRevCache();
        return res;
      }
      if (pendingOperations) throw new Error(grading ? '正在评分，请稍后再同步。' : '本机操作进行中，请稍后再同步。');
      todoSession = null;
      // 原生端可能先写入一部分数据再报错。所有返回路径都要丢弃旧整库快照。
      session = null;
      undoStack.length = 0;
      zoneUndo.length = 0;
      schedulerCache.clear();
      pendingReschedule = null;
      batchJob = null;
      snapshotUnavailable = true;
      try {
        const arg = JSON.stringify({ full: Boolean(full) });
        const res = await callNativeSyncAsync('syncRun', arg, () => JSON.parse(native.syncRun(Boolean(full))));
        if (res.error) throw new Error(res.error);
        return res;
      } finally {
        db = loadDb(true);
        lastBuriedCleanupDay = 0;
        snapshotUnavailable = false;
      }
    },
    async syncShares(cmd: any) {
      if (isMountedLibrary()) {
        if (pendingOperations) throw Error('本机操作进行中，请稍后再同步。');
        if (libraryUnavailable || !storageSession) throw Error('无法确认当前资料库，请重新选择资料库。');
        const origin = storageSession;
        const res = await callMountedSyncAsync(
          'syncShares',
          JSON.stringify({ ...(cmd ?? {}), storageSession: origin }),
          () => { throw Error('当前挂载库网络同步不可用。'); },
        );
        if (libraryUnavailable || storageSession !== origin) throw Error('资料库已切换，请重新打开页面。');
        if (res?.error) throw Error(res.error);
        return res;
      }
      if (pendingOperations) throw Error('本机操作进行中，请稍后再同步。');
      return callNativeSyncAsync('syncShares', JSON.stringify(cmd ?? {}), () =>
        JSON.parse(native.syncShares!(JSON.stringify(cmd ?? {}))),
      );
    },
    async resetDemo() {
      return { ok: true };
    },
    async todoTree() {
      const scaleRev = streamingScaleRev();
      if (scaleRev !== null) {
        if (scaleZoneCache.rev !== scaleRev) {
          scaleZoneCache.rev = scaleRev;
          scaleZoneCache.todo = scaleZoneCache.decks = scaleZoneCache.system = null;
        }
        if (scaleZoneCache.todo) return scaleZoneCache.todo;
        const boot = scaleBoot(scaleRev);
        let totalDue = 0;
        let totalCards = 0;
        const folders = (boot.folders || []).map((f: any) => {
          const due = Number(f.dueCount || 0);
          const tot = Number(f.totalCount || 0);
          if (!f.parentId) {
            totalDue += due;
            totalCards += tot;
          }
          return {
            id: f.id,
            parentId: f.parentId ?? null,
            title: f.title,
            position: Number(f.position ?? 0),
            due,
            total: tot,
          };
        });
        const allCards = Number(boot.cardCount || totalCards);
        const lazyTree = allCards >= LAZY_TREE_THRESHOLD;
        const page = lazyTree
          ? { items: [] }
          : native.scaleTreeOutline
            ? JSON.parse(native.scaleTreeOutline('todo'))
            : JSON.parse(native.scaleTreeChildren!('todo', '', '', '', '', 500));
        const now = Date.now();
        const cards = (page.items || []).map((c: any) => ({
          id: c.id,
          parentId: c.parentId ?? null,
          folderId: c.folderId || 'folder:unfiled',
          kind: c.kind || 'topic',
          title: c.title || '',
          position: Number(c.position ?? 0),
          contentUpdatedAt: Number(c.updatedAt || 0),
          dueAt: c.readingEnabled ? (c.readingDueAt || null) : null,
          priority: Number(c.priority ?? 5),
          readingEnabled: Boolean(c.readingEnabled),
          hold: Boolean(c.hold),
          due: Boolean(c.readingEnabled && (!c.readingDueAt || c.readingDueAt <= now)),
          reps: 0,
          intervalDays: 1,
        }));
        scaleZoneCache.todo = {
          totals: { folders: folders.length, cards: totalCards, due: totalDue },
          folders,
          cards,
          scaleMode: true,
          lazyTree,
          rev: scaleRev,
        };
        return scaleZoneCache.todo;
      }
      const now = Date.now();
      cleanupExpiredBuriedTags(now);
      const dueByFolder = new Map<string, number>();
      const totalByFolder = new Map<string, number>();
      let totalDue = 0;
      const cards = db.cards.map((c) => {
        const fid = c.folderId || 'folder:unfiled';
        const enabled = !c.tags.includes('hold') && (c.readingEnabled ?? c.kind !== 'cloze');
        const due = dueForReading(c, now);
        totalByFolder.set(fid, (totalByFolder.get(fid) || 0) + 1);
        if (due) {
          totalDue += 1;
          dueByFolder.set(fid, (dueByFolder.get(fid) || 0) + 1);
        }
        return {
          id: c.id,
          parentId: c.parentId,
          folderId: fid,
          kind: c.kind,
          title: c.title,
          position: Number(c.position ?? 0),
          contentUpdatedAt: Number(c.contentUpdatedAt || 0),
          createdAt: c.createdAt,
          dueAt: enabled ? c.readingDueAt : null,
          priority: todoPriority(c),
          readingEnabled: enabled,
          due,
          reps: Number(c.readingReps || 0),
          intervalDays: Math.max(0, Math.round(Number(c.readingIntervalMs || DAY_MS) / DAY_MS)),
        };
      });
      const unfiledTitle = defaultTodoTitle();
      const folders = db.folders.map((f) => ({
        id: f.id,
        parentId: f.parentId,
        title: f.id === 'folder:unfiled' ? unfiledTitle : f.title,
        position: Number(f.position ?? 0),
        due: dueByFolder.get(f.id) || 0,
        total: totalByFolder.get(f.id) || 0,
      }));
      if (!folders.some((f) => f.id === 'folder:unfiled')) {
        folders.unshift({
          id: 'folder:unfiled',
          parentId: null,
          title: unfiledTitle,
          position: -999999,
          due: dueByFolder.get('folder:unfiled') || 0,
          total: totalByFolder.get('folder:unfiled') || 0,
        });
      }
      return { totals: { due: totalDue, total: cards.length, folders: folders.length }, folders, cards };
    },
    async startTodo(folderId: string | null, cardIds?: string[]) {
      const requestedIds = Array.isArray(cardIds) ? [...new Set(cardIds.filter(Boolean))] : [];
      if (isStreamingScaleMode() && (native.rustTodoHead || native.scaleTodoQueueHead) && native.scaleTodoGrade) {
        scaleReviewSession = null;
        todoSession = null;
        session = null;
        let selectedIds: string[] | undefined;
        if (requestedIds.length) {
          const now = Date.now();
          selectedIds = requestedIds.filter((id) => {
            try { return scaleRawTodoEligible(JSON.parse(native.scaleCardGet!(id)), now); } catch { return false; }
          });
          if (!selectedIds.length) throw Error('所选卡片当前均不可待办评价。');
        }
        scaleTodoSession = {
          id: uuid(),
          scope: selectedIds ? null : (folderId && folderId !== '__all__' ? folderId : null),
          ...(selectedIds ? { selectedIds } : {}),
          queue: [],
          deferred: [],
          current: null,
          token: '',
          completed: 0,
          history: [],
        };
        return { snapshot: showScaleTodo(scaleTodoSession) };
      }
      cleanupExpiredBuriedTags(Date.now());
      session = null;
      undoStack.length = 0;
      let selectedIds: string[] | undefined;
      if (requestedIds.length) {
        const now = Date.now();
        selectedIds = requestedIds.filter((id) => {
          const c = getCard(id);
          return Boolean(c && canEvaluateTodo(c, now));
        });
        if (!selectedIds.length) throw Error('所选卡片当前均不可待办评价。');
      }
      todoSession = { id: uuid(), scope: selectedIds ? null : (folderId && folderId !== '__all__' ? folderId : null),
        ...(selectedIds ? { selectedIds } : {}),
        token: '', current: null, deferred: [], history: [] };
      return showTodo(todoSession);
    },
    async todoCardPreview(id: string) {
      const now = Date.now();
      if (isStreamingScaleMode() && native.scaleCardGet) {
        const raw = JSON.parse(native.scaleCardGet(id));
        if (!raw || raw.missing) throw Error('卡片不存在。');
        const eligible = scaleRawTodoEligible(raw, now);
        const cfg = getScaleStudyConfig();
        const card = serializeScaleCardDetail(raw);
        const meta = queryScaleTodoMeta(raw, now, cfg.settings.dayStartHour);
        const preview = eligible ? todoPushPreview(raw, card, cfg, meta, now) : null;
        return {
          eligible,
          kind: raw.kind || 'topic',
          title: String(raw.title || ''),
          readDays: preview?.readDays,
          laterDays: preview?.laterDays,
          hasPriorMemory: raw.kind === 'cloze' && (Number(raw.stage || 0) > 0 || Number(raw.state?.reps || 0) > 0),
        };
      }
      const card = getCard(id);
      if (!card) throw Error('卡片不存在。');
      const eligible = canEvaluateTodo(card, now);
      const preview = eligible ? offlineTodo(db, now).preview(card) : null;
      return {
        eligible,
        kind: card.kind,
        title: card.title,
        readDays: preview?.readDays,
        laterDays: preview?.laterDays,
        hasPriorMemory: card.kind === 'cloze' && (Number(card.stage || 0) > 0 || Number(card.state?.reps || 0) > 0),
      };
    },
    async gradeTreeTodo(payload: { id: string; action: string }) {
      const now = Date.now();
      const rawAction = String(payload.action || '');
      if (rawAction === 'soon') return { ok: true, noop: true };
      const action = rawAction === 'pause' ? 'dismiss' : rawAction;
      if (action !== 'read' && action !== 'later' && action !== 'dismiss') throw Error('待办评价无效。');
      if (isStreamingScaleMode() && native.scaleCardGet && native.scaleTodoGrade) {
        const cur = JSON.parse(native.scaleCardGet(payload.id));
        if (!cur || cur.missing || !scaleRawTodoEligible(cur, now)) throw Error('该卡片当前不可待办评价。');
        if (cur.kind === 'cloze' && action === 'dismiss') throw Error('检测卡不能标记为完成。');
        const eventId = uuid();
        const cfg = getScaleStudyConfig();
        const rc = todoReadingCard(cur, cur);
        const patch: Record<string, unknown> = {};
        let payloadJson = '{}';
        let held = false;
        if (action === 'read' || action === 'later') {
          const meta = queryScaleTodoMeta(cur, now, cfg.settings.dayStartHour);
          const beforeReadingState = JSON.stringify(scaleReadingState(rc));
          const result = scaleTodoScheduleAndPreview(cfg, cur, meta, now).schedule(action);
          rc.readingIntervalMs = result.interval;
          rc.readingReps = result.reps;
          rc.readingDueAt = result.dueAt;
          rc.readingLastAt = now;
          rc.readingEnabled = true;
          rc.readingPendingGrade = false;
          rc.readingBuriedUntil = 0;
          patch.nextDueAt = Number(result.dueAt || now + DAY_MS);
          patch.readingIntervalMs = Number(result.interval || 0);
          patch.readingReps = Number(result.reps || 0);
          patch.readingLastAt = now;
          patch.readingEnabled = true;
          patch.readingPendingGrade = false;
          patch.readingLastAction = action;
          patch.readingAlgorithmDue = result.todo.result.due;
          if (rc.readingOrigin) patch.readingOrigin = rc.readingOrigin;
          payloadJson = JSON.stringify({ todo: result.todo });
          if (native.queueOp) {
            native.queueOp(JSON.stringify({
              id: eventId, kind: 'reading', nodeId: rc.id, reviewedAt: now, action, rating: null,
              algorithmVersion: null, details: '{}', undoneAt: null, beforeState: beforeReadingState,
              afterState: JSON.stringify({ ...scaleReadingState(rc), todo: result.todo, source: 'tree' }),
            }));
          }
          if (action === 'later' && !native.rustTodoHead) {
            try {
              const stored = scaleStoredCard(cur);
              Object.assign(stored, {
                readingDueAt: result.dueAt, readingIntervalMs: result.interval, readingReps: result.reps,
                readingLastAt: now, readingEnabled: true, readingPendingGrade: false,
                readingBuriedUntil: 0, buriedUntil: 0, revision: Number(cur.revision ?? 0) + 1,
              });
              const laterHit = computeScaleLaterEffect(cfg, cur, stored, Number(meta?.laterCount || 0), now, uuid);
              if (laterHit) {
                patch.laterEffect = laterHit.laterEffect;
                held = laterHit.laterEffect?.action === 'hold';
                if (laterHit.retentionOp && native.queueOp) native.queueOp(JSON.stringify(laterHit.retentionOp));
              }
            } catch {}
          }
        } else {
          patch.readingEnabled = false;
          patch.readingLastAt = now;
          patch.readingPendingGrade = false;
        }
        const graded = JSON.parse(native.scaleTodoGrade(JSON.stringify({
          storageSession, source: 'tree', readingRevision: cur.readingRevision, nodeRevision: cur.revision,
          id: cur.id, action, reviewedAt: now, eventId, payloadJson, ...patch,
        })));
        const finalId = String(graded?.eventId || eventId);
        treeTodoUndos.set(finalId, { scale: true, eventId: finalId, cardId: cur.id });
        invalidateScaleRevCache();
        return { ok: true, eventId: finalId, cardId: cur.id, held: graded?.held ?? held };
      }
      const card = getCard(payload.id);
      if (!card || !canEvaluateTodo(card, now)) throw Error('该卡片当前不可待办评价。');
      if (card.kind === 'cloze' && action === 'dismiss') throw Error('检测卡不能标记为完成。');
      const updated = { ...card, revision: card.revision + 1 };
      const event = offlineTodo(db, now).apply(updated, action, uuid(), 'tree');
      const next = { ...db, cards: db.cards.map(c => c === card ? updated : c),
        readingLogs: event ? [...db.readingLogs, event] : db.readingLogs };
      const queued = event?.action === 'read' || event?.action === 'later' || event?.action === 'dismiss';
      const reading = queued && event ? readingOp(card, updated, event) : null;
      const effect = event?.action === 'later' ? afterLater(updated, now) : undefined;
      if (effect) {
        if (native.commitLater!(JSON.stringify(next), JSON.stringify([reading, effect])) !== true)
          throw Error('稍后和标注写入失败，已保留原排程。');
      } else if (queued) {
        if (native.commitReading(JSON.stringify(next), JSON.stringify(reading)) !== true)
          throw Error('待办评价写入失败，请重试。');
      } else saveSnapshot(JSON.stringify(next));
      db = next;
      const eventId = event?.eventId || uuid();
      treeTodoUndos.set(eventId, { before: card, after: JSON.stringify(updated), eventId, effectId: effect?.id, queued });
      return { ok: true, eventId, cardId: card.id, held: updated.tags.includes('hold') };
    },
    async undoTreeTodo(eventId: string) {
      const entry = treeTodoUndos.get(eventId);
      if (!entry) throw Error('没有可撤销的操作。');
      if (entry.scale) {
        if (!native.scaleUndoReadingGrade) throw Error('没有可撤销的操作。');
        native.scaleUndoReadingGrade(JSON.stringify({ storageSession, eventId: entry.eventId }));
        treeTodoUndos.delete(eventId);
        invalidateScaleRevCache();
        return { ok: true };
      }
      const card = getCard(entry.before.id);
      if (!card || JSON.stringify(card) !== entry.after) throw Error('待办卡片已改变。');
      const next = { ...db, cards: db.cards.map(c => c === card ? entry.before : c),
        readingLogs: db.readingLogs.filter(log => log.eventId !== entry.eventId) };
      if (entry.effectId) {
        if (native.undoLater?.(JSON.stringify(next), JSON.stringify([entry.eventId, entry.effectId])) !== true)
          throw Error('稍后或标注已发送，无法撤销。');
      } else if (entry.queued) {
        if (native.undoReading(JSON.stringify(next), entry.eventId) !== true)
          throw Error('待办撤销写入失败，请确认评价仍待发送后重试。');
      } else saveSnapshot(JSON.stringify(next));
      db = next;
      treeTodoUndos.delete(eventId);
      return { ok: true };
    },
    async todoAction(payload: { sessionId: string; token: string; revision: number; action: string }) {
      // Never let a late wake-up fall through to grading a newly displayed card.
      if (payload.action === 'refreshCompleted') {
        const active = scaleTodoSession;
        if (!native.rustTodoHead || !active || active.id !== payload.sessionId || active.current || active.selectedIds) {
          return { snapshot: null };
        }
        return { snapshot: showScaleTodo(active) };
      }
      if (scaleTodoSession && scaleTodoSession.id === payload.sessionId && scaleTodoSession.current && native.scaleTodoGrade) {
        const cur = scaleTodoSession.current;
        if (native.rustTodoHead && (payload.token !== scaleTodoSession.token || payload.revision !== cur.revision)) throw Error('待办会话已改变。');
        const now = Date.now();
        const rawAction = String(payload.action || 'read');
        if (rawAction === 'soon') {
          let hasOther = false;
          if (scaleTodoSession.selectedIds) {
            hasOther = scaleTodoSession.selectedIds.some((id) => {
              if (id === String(cur.id)) return false;
              try { return scaleRawTodoEligible(JSON.parse(native.scaleCardGet!(id)), now); } catch { return false; }
            });
          } else if (native.rustTodoHead) {
            hasOther = rustTodoHead(scaleTodoSession, now).count > 1;
          } else {
            const head = JSON.parse(native.scaleTodoQueueHead!(scaleTodoSession.scope || '', 2));
            hasOther = scaleTodoSession.queue.length > 0 || (Array.isArray(head?.items) && head.items.length > 1);
          }
          if (!hasOther) {
            scaleTodoSession.restoreCardId = String(cur.id);
            return { snapshot: showScaleTodo(scaleTodoSession) };
          }
          const deferredBefore = scaleTodoSession.deferred.slice();
          scaleTodoSession.deferred = scaleTodoSession.deferred.filter((id) => id !== String(cur.id));
          scaleTodoSession.deferred.push(String(cur.id));
          scaleTodoSession.history.push({ eventIds: [], cardId: String(cur.id), soon: true, deferredBefore });
          scaleTodoSession.queue = [];
          scaleTodoSession.current = null;
          return { snapshot: showScaleTodo(scaleTodoSession) };
        }
        const action = rawAction === 'pause' ? 'dismiss' : rawAction;
        const eventId = uuid();
        const cfg = getScaleStudyConfig();
        const rc = todoReadingCard(cur, cur);
        const patch: Record<string, unknown> = {};
        let payloadJson = '{}';
        const opSource = scaleTodoSession.selectedIds ? 'tree' : 'push';
        if (action === 'read' || action === 'later') {
          const meta = queryScaleTodoMeta(cur, now, cfg.settings.dayStartHour);
          const beforeReadingState = JSON.stringify(scaleReadingState(rc));
          const result = scaleTodoScheduleAndPreview(cfg, cur, meta, now).schedule(action);
          rc.readingIntervalMs = result.interval;
          rc.readingReps = result.reps;
          rc.readingDueAt = result.dueAt;
          rc.readingLastAt = now;
          rc.readingEnabled = true;
          rc.readingPendingGrade = false;
          rc.readingBuriedUntil = 0;
          patch.nextDueAt = Number(result.dueAt || now + DAY_MS);
          patch.readingIntervalMs = Number(result.interval || 0);
          patch.readingReps = Number(result.reps || 0);
          patch.readingLastAt = now;
          patch.readingEnabled = true;
          patch.readingPendingGrade = false;
          patch.readingLastAction = action;
          patch.readingAlgorithmDue = result.todo.result.due;
          if (rc.readingOrigin) patch.readingOrigin = rc.readingOrigin;
          payloadJson = JSON.stringify({ todo: result.todo });
          if (native.queueOp) {
            native.queueOp(JSON.stringify({
              id: eventId, kind: 'reading', nodeId: rc.id, reviewedAt: now, action, rating: null,
              algorithmVersion: null, details: '{}', undoneAt: null, beforeState: beforeReadingState,
              afterState: JSON.stringify({ ...scaleReadingState(rc), todo: result.todo, source: opSource }),
            }));
          }
          // 稍后达到阈值时的标注/留存效果：同事务落库 SQLite，并追加一条可撤销的 schedule 待发操作
          if (action === 'later' && !native.rustTodoHead) {
            try {
              const stored = scaleStoredCard(cur);
              Object.assign(stored, {
                readingDueAt: result.dueAt, readingIntervalMs: result.interval, readingReps: result.reps,
                readingLastAt: now, readingEnabled: true, readingPendingGrade: false,
                readingBuriedUntil: 0, buriedUntil: 0, revision: Number(cur.revision ?? 0) + 1,
              });
              const laterHit = computeScaleLaterEffect(cfg, cur, stored, Number(meta?.laterCount || 0), now, uuid);
              if (laterHit) {
                patch.laterEffect = laterHit.laterEffect;
                if (laterHit.retentionOp && native.queueOp) {
                  native.queueOp(JSON.stringify(laterHit.retentionOp));
                }
              }
            } catch { /* 缺少标注规则或记录失败时只保留待办评价本身 */ }
          }
        } else if (action === 'bury') {
          patch.buriedUntil = nextDayStartMs(now, cfg.settings.dayStartHour);
        } else if (action === 'dismiss') {
          patch.readingEnabled = false;
          patch.readingLastAt = now;
          patch.readingPendingGrade = false;
        } else {
          throw Error('待办评价无效。');
        }
        const graded = JSON.parse(native.scaleTodoGrade(JSON.stringify({
          storageSession, source: opSource, readingRevision: cur.readingRevision, nodeRevision: cur.revision,
          ...(native.rustTodoHead ? { dayStartHour: cfg.settings.dayStartHour, readingPerDay: cfg.settings.readingPerDay,
            tz: 'UTC' } : {}),
          id: cur.id,
          action,
          reviewedAt: now,
          eventId,
          payloadJson,
          ...patch,
        })));
        const selectedBefore = scaleTodoSession.selectedIds ? scaleTodoSession.selectedIds.slice() : undefined;
        if (scaleTodoSession.selectedIds) {
          scaleTodoSession.selectedIds = scaleTodoSession.selectedIds.filter((id) => id !== String(cur.id));
        }
        scaleTodoSession.history.push({ eventIds: [graded?.eventId || eventId], cardId: cur.id, ...(selectedBefore ? { selectedBefore } : {}) });
        scaleTodoSession.deferred = scaleTodoSession.deferred.filter((id) => id !== String(cur.id));
        scaleTodoSession.completed += 1;
        scaleTodoSession.current = null;
        invalidateScaleRevCache();
        return { snapshot: showScaleTodo(scaleTodoSession) };
      }
      const active = todoSession;
      const card = active?.current ? getCard(active.current) : undefined;
      const now = Date.now();
      const canAct = card ? (active?.selectedIds ? canEvaluateTodo(card, now) : dueForReading(card, now)) : false;
      if (!active || !card || payload.sessionId !== active.id || active.token !== payload.token ||
        card.revision !== payload.revision || !canAct) throw Error('待办会话已改变。');
      if (payload.action === 'soon') {
        const todo = offlineTodo(db, now);
        const ordered = todoEffectiveQueue(active, todo);
        if (ordered.length <= 1) return showTodo(active);
        const deferredBefore = active.deferred.slice();
        active.deferred = active.deferred.filter((id) => id !== card.id);
        active.deferred.push(card.id);
        active.history.push({ soon: true, cardId: card.id, deferredBefore });
        return showTodo(active);
      }
      const updated = { ...card, revision: card.revision + 1 };
      const event = offlineTodo(db, now).apply(updated, payload.action, uuid(), active.selectedIds ? 'tree' : 'push');
      const next = { ...db, cards: db.cards.map(c => c === card ? updated : c),
        readingLogs: event ? [...db.readingLogs, event] : db.readingLogs };
      const queued = event?.action === 'read' || event?.action === 'later' || event?.action === 'dismiss';
      const reading = queued ? readingOp(card, updated, event) : null;
      const effect = event?.action === 'later' ? afterLater(updated, now) : undefined;
      if (effect) {
        if (native.commitLater!(JSON.stringify(next), JSON.stringify([reading,effect])) !== true)
          throw Error('稍后和标注写入失败，已保留原排程。');
      } else if (queued) {
        if (native.commitReading(JSON.stringify(next), JSON.stringify(reading)) !== true)
          throw Error('待办评价写入失败，请重试。');
      } else saveSnapshot(JSON.stringify(next));
      db = next;
      const selectedBefore = active.selectedIds ? active.selectedIds.slice() : undefined;
      if (active.selectedIds) active.selectedIds = active.selectedIds.filter((id) => id !== card.id);
      active.deferred = active.deferred.filter((id) => id !== card.id);
      active.history.push({ before: card, after: JSON.stringify(updated), eventId: event?.eventId, effectId: effect?.id, queued, ...(selectedBefore ? { selectedBefore } : {}) });
      return showTodo(active);
    },
    async todoUndo(sessionId: string) {
      if (scaleTodoSession && scaleTodoSession.id === sessionId) {
        const entry = scaleTodoSession.history[scaleTodoSession.history.length - 1];
        if (!entry) throw new Error('没有可撤销的操作。');
        if (entry.soon) {
          scaleTodoSession.history.pop();
          scaleTodoSession.deferred = entry.deferredBefore ? entry.deferredBefore.slice() : [];
          scaleTodoSession.queue = [];
          scaleTodoSession.current = null;
          scaleTodoSession.restoreCardId = entry.cardId;
          return { snapshot: showScaleTodo(scaleTodoSession) };
        }
        if (!native.scaleUndoReadingGrade) throw new Error('没有可撤销的操作。');
        for (const eventId of entry.eventIds || []) native.scaleUndoReadingGrade(JSON.stringify({ storageSession, eventId }));
        scaleTodoSession.history.pop();
        if (entry.selectedBefore) scaleTodoSession.selectedIds = entry.selectedBefore.slice();
        scaleTodoSession.queue = [];
        scaleTodoSession.current = null;
        scaleTodoSession.restoreCardId = entry.cardId;
        scaleTodoSession.completed = Math.max(0, scaleTodoSession.completed - 1);
        invalidateScaleRevCache();
        return { snapshot: showScaleTodo(scaleTodoSession) };
      }
      const active = todoSession;
      const entry = active?.history[active.history.length - 1];
      if (!active || sessionId !== active.id || !entry) throw Error('没有可撤销的操作。');
      if (entry.soon) {
        active.history.pop();
        active.deferred = entry.deferredBefore.slice();
        return showTodo(active);
      }
      const card = getCard(entry.before.id);
      if (!card || JSON.stringify(card) !== entry.after) throw Error('待办卡片已改变。');
      const next = { ...db, cards: db.cards.map(c => c === card ? entry.before : c),
        readingLogs: entry.eventId ? db.readingLogs.filter(log => log.eventId !== entry.eventId) : db.readingLogs };
      if (entry.effectId) {
        if (native.undoLater?.(JSON.stringify(next), JSON.stringify([entry.eventId,entry.effectId])) !== true)
          throw Error('稍后或标注已发送，无法撤销。');
      } else if (entry.queued) {
        if (!entry.eventId || native.undoReading(JSON.stringify(next), entry.eventId) !== true)
          throw Error('待办撤销写入失败，请确认评价仍待发送后重试。');
      } else saveSnapshot(JSON.stringify(next));
      db = next;
      if (entry.selectedBefore) active.selectedIds = entry.selectedBefore.slice();
      active.history.pop();
      return showTodo(active);
    },
    async systemTree() {
      const scaleRev = streamingScaleRev();
      if (scaleRev !== null) {
        if (scaleZoneCache.rev !== scaleRev) {
          scaleZoneCache.rev = scaleRev;
          scaleZoneCache.todo = scaleZoneCache.decks = scaleZoneCache.system = null;
        }
        if (scaleZoneCache.system) return scaleZoneCache.system;
        const boot = scaleBoot(scaleRev);
        let totalCards = 0;
        const containers = (boot.systemFolders || []).map((f: any) => {
          const cnt = Number(f.totalCount || 0);
          totalCards += cnt;
          return {
            id: f.id,
            parentId: f.parentId ?? null,
            title: f.id === 'system-folder:default' ? '默认' : f.title,
            count: cnt,
          };
        });
        const allCards = Number(boot.cardCount || totalCards);
        const lazyTree = allCards >= LAZY_TREE_THRESHOLD;
        const page = lazyTree
          ? { items: [] }
          : native.scaleTreeOutline
            ? JSON.parse(native.scaleTreeOutline('system'))
            : JSON.parse(native.scaleTreeChildren!('system', '', '', '', '', 500));
        const cards = (page.items || []).map((c: any, idx: number) => {
          const sysFolder = c.systemFolderId || 'system-folder:default';
          const sysParent = c.systemParentId || null;
          return {
            id: c.id,
            containerId: sysParent || sysFolder,
            systemFolderId: sysFolder,
            systemParentId: sysParent,
            position: Number(c.position ?? idx),
            hold: Boolean(c.hold),
            kind: c.kind || 'material',
            title: c.title || '',
          };
        });
        scaleZoneCache.system = {
          totals: { folders: containers.length, cards: totalCards },
          containers,
          cards,
          scaleMode: true,
          lazyTree,
          rev: scaleRev,
        };
        return scaleZoneCache.system;
      }
      const countByContainer = new Map<string, number>();
      const cards = db.cards
        .filter((c) => Boolean(c.systemFolderId))
        .sort(systemOrder)
        .map((c, idx) => {
          const cid = c.systemParentId || String(c.systemFolderId);
          countByContainer.set(cid, (countByContainer.get(cid) || 0) + 1);
          return {
            id: c.id,
            containerId: cid,
            systemFolderId: c.systemFolderId,
            systemParentId: c.systemParentId ?? null,
            createdAt: c.createdAt,
            position: Number(c.systemPosition ?? idx),
            hold: c.tags.includes('hold'),
            kind: c.kind,
            title: c.title,
          };
        });
      const containers = db.systemFolders
        .map((f) => ({
          id: f.id,
          parentId: f.parentId,
          title: f.id === 'system-folder:default' ? '默认' : f.title,
          count: countByContainer.get(f.id) || 0,
        }));
      return { totals: { folders: containers.length, cards: cards.length }, containers, cards };
    },
    // 三区目录操作（供 fetch 拦截层调用）
    async zoneRename(input: { zone: ZoneName; id: string; title: string }) {
      if (native.rustZoneRename) {
        const res = JSON.parse(native.rustZoneRename(JSON.stringify({ ...input, storageSession })));
        refreshRustContainers();
        return res;
      }
      return zoneRename(input);
    },
    async zoneCreate(input: { zone: ZoneName; parentId?: string | null; title: string }) {
      if (native.rustZoneCreate) {
        const res = JSON.parse(native.rustZoneCreate(JSON.stringify({ ...input, storageSession })));
        refreshRustContainers();
        return res;
      }
      return zoneCreate(input);
    },
    async zoneRemove(input: { zone: ZoneName; id: string; single?: boolean }) {
      if (native.rustZoneRemove) {
        const res = JSON.parse(native.rustZoneRemove(JSON.stringify({ ...input, storageSession })));
        refreshRustContainers();
        return res;
      }
      return zoneRemove(input);
    },
    async zoneUndo(input: { token: string }) {
      if (native.rustZoneUndo && !zoneUndo.some(entry => entry.token === input.token)) {
        const result = JSON.parse(native.rustZoneUndo(JSON.stringify({ ...input, storageSession })));
        refreshRustContainers();
        return result;
      }
      return zoneUndoRemove(input);
    },
    async moveNode(input: Parameters<typeof moveNode>[0]) {
      if (native.rustMoveNode) {
        const res = JSON.parse(native.rustMoveNode(JSON.stringify({ ...input, storageSession })));
        refreshRustContainers();
        return res;
      }
      return moveNode(input);
    },
    async moveCard(input: { cardId: string; folderId?: string; containerId?: string; deckId?: string }) {
      if (native.rustMoveNode) {
        const zone = input.deckId !== undefined ? 'review' : input.containerId !== undefined ? 'system' : 'todo';
        const target = zone === 'review' ? (input.deckId || null) : zone === 'system' ? (input.containerId || null) : (input.folderId || null);
        return api.moveNode({ zone, id: input.cardId, folder: false, target });
      }
      return moveCard(input);
    },
    async removeCard(input: string | { id: string; single?: boolean }) {
      return removeCard(input);
    },
    mountStatistics,
    fitAppbars,
    async mountMemory(host:HTMLElement,id:string){
      const card=db.cards.find(item=>item.id===id && item.kind==='cloze');
      if(card) await mountMemory(host,db,card,reviewFactsFromLogs(db.logs)||JSON.parse(native.reviewStatistics?.(id)||'{}'),schedulerFor);
    },
    async mountCardInfo(host: HTMLElement, card: Parameters<typeof mountCardInfo>[1]) {
      await mountCardInfo(host, card, {
        memoryTree: (id, branch) => api.memoryTree(id, branch),
        mountMemory: (el, id) => api.mountMemory(el, id),
        settings: () => getScaleStudyConfig().settings,
        forecast: async (c, days) => {
          const rev = (c.info?.review || {}) as Record<string, unknown>;
          const stabilityDays = Number(rev.stabilityDays || 0);
          const when = Number(rev.lastReviewAt || 0);
          if (!(stabilityDays > 0) || !Number.isFinite(when) || when <= 0) return [];
          const sched = await schedulerFor(c.deckId || null, getScaleStudyConfig());
          const w20 = deckW20(reviewProfiles(db), c.deckId || null);
          const now = Date.now();
          return days.map(d => ({ days: d, probability: fsrs6Float32ForgettingCurve(stabilityDays, sched.chrono.difference(new Date(when), new Date(now + d * 86400000)), w20) }));
        },
      });
    },
    async cardHistory(id: string, category: HistoryFilter = 'all') {
      if (native.scaleCardHistory) return JSON.parse(native.scaleCardHistory(id, category));
      const nativePayload = native.cardHistory ? JSON.parse(native.cardHistory(id)) : null;
      const inScale = isStreamingScaleMode();
      return buildCardHistoryEntries({
        cardId: id,
        snapshotLogs: inScale ? [] : db.logs || [],
        snapshotReadingLogs: inScale ? [] : db.readingLogs || [],
        snapshotOps: inScale ? [] : db.operationLogs || [],
        nativePayload,
        category,
      });
    },
    async stats(input: { folderId?: string | null; days?: number }) {
      const rev = native.rustStats ? streamingScaleRev() : await ensureFreshStatsDb();
      const now = Date.now();
      const days = Math.max(1, Math.min(365, Math.trunc(Number(input?.days)) || 30));
      const hour = normalizeSettings(db.settings).dayStartHour;
      const cacheKey = `${rev}|${input?.folderId || ''}|${days}|${dayStartMs(now, hour)}`;
      const hit = statsResultCache.get(cacheKey);
      if (hit && now - hit.at < 30_000) return hit.value;
      const value = native.rustStats
        ? JSON.parse(native.rustStats(JSON.stringify({
            folderId: input?.folderId || null,
            days,
            tz: 'UTC',
          })))
        : await statsFor(input || {});
      if (statsResultCache.size >= 4) {
        const oldest = statsResultCache.keys().next().value;
        if (oldest !== undefined) statsResultCache.delete(oldest);
      }
      statsResultCache.set(cacheKey, { at: now, value });
      return value;
    },
    async graph(input: { scope?: string; centerId?: string | null; depth?: number; folderId?: string | null; limit?: number }) {
      if (native.rustGraph) return JSON.parse(native.rustGraph(JSON.stringify(input || {})));
      return graphFor(input || {});
    },
    async folderLater(id: string) { return folderLater(id); },
    async saveFolderLater(input: {id: string; rule: object}) {
      const {laterFolders} = folderLater(input.id);
      await api.saveSettings({laterFolders: {...laterFolders, [input.id]:input.rule}});
      return folderLater(input.id);
    },
    async deckConfig(input: { id: string }) {
      return deckConfigFor(input);
    },
    async saveDeckConfig(input: { id: string; overrides: Partial<DeckSettings> | null }) {
      return saveDeckConfigFor(input);
    },
    async createRelative(input: ReferenceInput) {
      return createReferencedCard(input, false);
    },
    async createRelated(input: ReferenceInput) {
      return createReferencedCard(input, true);
    },
    async createCard(payload: Omit<ReferenceInput, 'cardId'>) {
      if (isStreamingScaleMode() && native.scaleCardSave && native.scaleCardGet) {
        const kind = payload.zone === 'review' ? 'cloze' : payload.zone === 'system' ? 'material'
          : payload.kind === 'cloze' || payload.kind === 'material' ? payload.kind : 'topic';
        const id = newCardId();
        const now = Date.now();
        const folderId = payload.zone === 'todo' && payload.containerId ? String(payload.containerId) : 'folder:unfiled';
        const deckId = payload.deckId ? String(payload.deckId) : (payload.zone === 'review' && payload.containerId ? String(payload.containerId) : DEFAULT_REVIEW_DECK_ID);
        const systemFolderId = payload.zone === 'system'
          ? String(payload.containerId || 'system-folder:default')
          : kind === 'material' ? 'system-folder:default' : '';
        const tags = splitTags(String(payload.tagsText || '')).map((t) => tagFromLabel(t));
        native.scaleCardSave(JSON.stringify({
          storageSession,
          id,
          kind,
          tz: 'UTC',
          title: creationTitle(payload, true),
          content: String(payload.content || ''),
          answer: String(payload.answer || ''),
          folderId,
          parentId: folderId,
          deckId,
          systemFolderId,
          priority: Number(payload.priority ?? 5),
          updatedAt: now,
          tags,
        }));
        invalidateScaleRevCache();
        const created = JSON.parse(native.scaleCardGet(id));
        return { card: serializeScaleCardDetail(created), scaleMode: true };
      }
      const kind = payload.zone === 'review' ? 'cloze' : payload.zone === 'system' ? 'material'
        : payload.kind === 'cloze' || payload.kind === 'material' ? payload.kind : 'topic';
      const card = baseCard({ ...payload, kind });
      const id = card.id;
      const todoTarget = ownerId('todo', payload.zone === 'todo' ? payload.containerId : undefined);
      card.parentId = card.folderId = todoTarget;
      if (payload.zone === 'system') {
        const sysTarget = ownerId('system', payload.containerId);
        card.systemFolderId = sysTarget;
        card.systemParentId = null;
        card.systemPosition = nextSystemPosition(card.systemFolderId, null);
      } else if (card.kind === 'material' && !card.systemFolderId) {
        card.systemFolderId = 'system-folder:default';
        card.systemParentId = null;
        card.systemPosition = nextSystemPosition('system-folder:default', null);
      }
      if (kind === 'cloze') {
        const deckTarget = ownerId('review', payload.deckId || (payload.zone === 'review' ? payload.containerId : undefined));
        card.deckId = deckTarget;
      }
      db.cards.push(card);
      try { persistDb(); } catch (err) { db.cards.pop(); throw err; }
      return { card: serializeCardDetail(id) };
    },
    async changeCardKind(id: string, targetKind: 'topic' | 'material' | 'cloze', payload: { sessionId?: string; move?: { target: string | null; mode?: 'child' | 'sibling' | 'parent' } } = {}) {
      if (!['topic', 'material', 'cloze'].includes(targetKind)) throw Error('卡片类型无效。');
      if (payload?.sessionId && session?.id !== payload.sessionId) throw Error('复习会话已改变。');
      if (native.rustChangeCardKind) {
        const raw = JSON.parse(native.rustChangeCardKind(JSON.stringify({ id, targetKind, storageSession, now: Date.now(), tz: 'UTC' })));
        if (payload?.move && native.rustMoveNode) {
          await api.moveNode({ zone: 'todo', id, folder: false, target: payload.move.target, mode: payload.move.mode });
        }
        invalidateScaleRevCache();
        clearReviewQueue();
        const latest = payload?.move ? JSON.parse(native.scaleCardGet!(id)) : raw.card;
        return { card: serializeScaleCardDetail(latest), snapshot: null };
      }
      const card = getCard(id);
      if (!card) throw Error('卡片不存在。');
      if (card.tags.includes('hold')) throw Error('请先取消留存判断。');
      if (card.kind === targetKind) {
        if (payload?.move) throw Error('卡片类型已变化，请刷新后重试。');
        return {
          card: serializeCardDetail(id),
          snapshot: payload?.sessionId && session ? await buildSnapshot() : null,
        };
      }
      const beforeSnapshot = JSON.stringify(db);
      const now = Date.now();
      const settings = normalizeSettings(db.settings);
      const isHold = card.tags.includes('hold');
      const detachCardFromSystem = (target: StoredCard) => {
        for (const child of db.cards) {
          if (child.systemParentId === target.id) {
            child.systemParentId = target.systemParentId ?? null;
          }
        }
        target.systemFolderId = null;
        target.systemParentId = null;
        delete target.systemPosition;
      };
      const ensureCardInSystem = (target: StoredCard) => {
        if (!target.systemFolderId) {
          target.systemFolderId = 'system-folder:default';
          target.systemParentId = null;
          target.systemPosition = nextSystemPosition('system-folder:default', null, target.id);
        }
      };
      const upsertRelatedPair = (parentId: string, childId: string, role: 'parent' | 'child' | 'sibling' | null) => {
        const existing = db.relations.find(
          (r) =>
            r.kind === 'related' &&
            ((r.parentId === parentId && r.childId === childId) || (r.parentId === childId && r.childId === parentId)),
        );
        if (existing) {
          if (!existing.relatedRole && role) {
            existing.relatedRole =
              existing.parentId === parentId
                ? role
                : role === 'parent'
                  ? 'child'
                  : role === 'child'
                    ? 'parent'
                    : role;
          }
          return;
        }
        if (role === 'parent' || role === 'child') {
          db.relations.push({ parentId, childId, kind: 'related', relatedRole: role });
        } else {
          const [a, b] = parentId < childId ? [parentId, childId] : [childId, parentId];
          db.relations.push({ parentId: a, childId: b, kind: 'related', ...(role ? { relatedRole: role } : {}) });
        }
      };
      try {
        if (card.kind === 'cloze' && targetKind !== 'cloze') {
          if (card.answer.length > 0) {
            if (card.readingPointsProtected || card.readingPoints?.length) {
              throw Error('卡片有阅读点或待核对记录，请在桌面端转换卡片类型。');
            }
            card.content = card.content + '\n\n---\n\n' + card.answer;
            card.answer = '';
            card.contentUpdatedAt = now;
          }
          const touched = db.prerequisites.filter((p) => p.prerequisiteId === card.id || p.dependentId === card.id);
          if (touched.length) {
            db.prerequisites = db.prerequisites.filter((p) => p.prerequisiteId !== card.id && p.dependentId !== card.id);
            for (const row of touched) upsertRelatedPair(row.dependentId, row.prerequisiteId, 'child');
          }
          const wasReviewing = card.enabled && !isHold;
          card.enabled = false;
          if (isHold) {
            card.readingEnabled = false;
            if (card.retentionSource === 'review' || card.retentionSource === 'disabled') {
              card.retentionSource = 'convertedReview';
            }
            if (card.state && Object.keys(card.state).length > 0 && card.readingOrigin?.paused) {
              card.readingOrigin = todoOrigin(settings, false);
            }
          } else if (wasReviewing) {
            card.readingEnabled = true;
            card.readingDueAt = offsetStudyDayStart(now, settings.dayStartHour, settings.newCardWaitDays);
            card.readingIntervalMs = 0;
            card.readingReps = 0;
            delete card.readingLastAt;
            card.readingBuriedUntil = 0;
            card.readingPendingGrade = false;
            card.readingOrigin = todoOrigin(settings, false);
          } else if (card.state && Object.keys(card.state).length > 0 && card.readingOrigin?.paused) {
            card.readingOrigin = todoOrigin(settings, false);
          }
          if (targetKind === 'material') ensureCardInSystem(card);
          else detachCardFromSystem(card);
        } else if (card.kind !== 'cloze' && targetKind === 'cloze') {
          detachCardFromSystem(card);
          if (!card.deckId || !db.decks.some((d) => d.id === card.deckId)) {
            card.deckId = DEFAULT_REVIEW_DECK_ID;
          }
          card.enabled = false;
          if (isHold && card.retentionSource === 'convertedReview') {
            card.retentionSource = 'review';
          }
          if (!card.algorithmVersion && (!card.state || !Object.keys(card.state).length)) {
            card.algorithmVersion = 'ts-fsrs/6.0.0:FSRS-6';
          }
        } else {
          if (targetKind === 'material') ensureCardInSystem(card);
          else detachCardFromSystem(card);
        }
        card.kind = targetKind;
        if (payload?.move) {
          // 待办移动会递增修订号，位置与改型共用一次带历史的写入。
          moveNode({ zone: 'todo', id, folder: false, target: payload.move.target, mode: payload.move.mode },
            () => persistEdit(id, db));
        } else {
          card.revision += 1;
          persistEdit(id, db);
        }
      } catch (err) {
        db = JSON.parse(beforeSnapshot);
        throw err;
      }
      clearReviewQueue();
      if (session?.current === card.id) session.current = null;
      if (session?.cycle?.members.has(card.id)) session.cycle = undefined;
      for (let i = undoStack.length - 1; i >= 0; i--) {
        if (undoStack[i].cardId === card.id) undoStack.splice(i, 1);
      }
      return {
        card: serializeCardDetail(id),
        snapshot: payload?.sessionId && session ? await buildSnapshot() : null,
      };
    },
    async setRelatedEdge(input: { cardId: string; targetId: string; role?: 'parent' | 'child' | 'sibling' | null }) {
      if (native.rustSetRelatedEdge) {
        const res = JSON.parse(native.rustSetRelatedEdge(JSON.stringify({ ...input, storageSession })));
        invalidateScaleRevCache();
        return res;
      }
      const cardId = String(input?.cardId || '');
      const targetId = String(input?.targetId || '');
      if (!cardId || !targetId || cardId === targetId) throw Error('请选择另一张卡片。');
      if (!getCard(cardId) || !getCard(targetId)) throw Error('卡片不存在。');
      const rawRole = input?.role === '' || input?.role === undefined ? null : input.role;
      if (rawRole !== null && rawRole !== 'parent' && rawRole !== 'child' && rawRole !== 'sibling') {
        throw Error('关联角色无效。');
      }
      const prev = db.relations.map((r) => ({ ...r }));
      db.relations = db.relations.filter(
        (r) =>
          !(
            r.kind === 'related' &&
            ((r.parentId === cardId && r.childId === targetId) || (r.parentId === targetId && r.childId === cardId))
          ),
      );
      if (rawRole === 'parent' || rawRole === 'child') {
        db.relations.push({ parentId: cardId, childId: targetId, kind: 'related', relatedRole: rawRole });
      } else {
        const [a, b] = cardId < targetId ? [cardId, targetId] : [targetId, cardId];
        db.relations.push({ parentId: a, childId: b, kind: 'related', ...(rawRole ? { relatedRole: rawRole } : {}) });
      }
      try {
        persistDb();
      } catch (err) {
        db.relations = prev;
        throw err;
      }
      return { ok: true, tree: buildMemoryTree(cardId, 'related') };
    },
    async removeRelatedEdge(input: { cardId: string; targetId: string }) {
      if (native.rustRemoveRelatedEdge) {
        const res = JSON.parse(native.rustRemoveRelatedEdge(JSON.stringify({ ...input, storageSession })));
        invalidateScaleRevCache();
        return res;
      }
      const cardId = String(input?.cardId || '');
      const targetId = String(input?.targetId || '');
      if (!cardId || !targetId || cardId === targetId) throw Error('请选择另一张卡片。');
      const prev = db.relations.map((r) => ({ ...r }));
      db.relations = db.relations.filter(
        (r) =>
          !(
            r.kind === 'related' &&
            ((r.parentId === cardId && r.childId === targetId) || (r.parentId === targetId && r.childId === cardId))
          ),
      );
      try {
        persistDb();
      } catch (err) {
        db.relations = prev;
        throw err;
      }
      return { ok: true, tree: buildMemoryTree(cardId, 'related') };
    },
    async setPrerequisite(input: { dependentId: string; prerequisiteId: string; enabled: boolean }) {
      if (native.rustSetPrerequisite) {
        const res = JSON.parse(native.rustSetPrerequisite(JSON.stringify({ ...input, storageSession })));
        invalidateScaleRevCache();
        clearReviewQueue();
        return res;
      }
      const dependentId = String(input?.dependentId || '');
      const prerequisiteId = String(input?.prerequisiteId || '');
      if (!dependentId || !prerequisiteId || dependentId === prerequisiteId) throw Error('请选择另一张检测卡片。');
      const prev = db.prerequisites.map((p) => ({ ...p }));
      if (input?.enabled) {
        const dep = getCard(dependentId);
        const pre = getCard(prerequisiteId);
        if (!dep || !pre || dep.kind !== 'cloze' || pre.kind !== 'cloze') throw Error('请选择另一张检测卡片。');
        if (db.prerequisites.some((p) => p.dependentId === dependentId && p.prerequisiteId === prerequisiteId)) {
          return { ok: true, tree: buildMemoryTree(dependentId, 'prerequisite') };
        }
        // DAG 成环检查：若 prerequisiteId 可从 dependentId 沿既有先修边到达，则新增边会成环。
        const queue = [dependentId];
        const visited = new Set<string>(queue);
        while (queue.length) {
          const cur = queue.shift()!;
          for (const edge of db.prerequisites) {
            if (edge.prerequisiteId !== cur) continue;
            if (edge.dependentId === prerequisiteId) throw Error('这条先修关系会形成循环。');
            if (!visited.has(edge.dependentId)) {
              visited.add(edge.dependentId);
              queue.push(edge.dependentId);
            }
          }
        }
        db.prerequisites.push({ prerequisiteId, dependentId });
      } else {
        db.prerequisites = db.prerequisites.filter(
          (p) => !(p.dependentId === dependentId && p.prerequisiteId === prerequisiteId),
        );
      }
      try {
        persistDb();
      } catch (err) {
        db.prerequisites = prev;
        throw err;
      }
      clearReviewQueue();
      return { ok: true, tree: buildMemoryTree(dependentId, 'prerequisite') };
    },
    async linkHighlight(input: {
      sourceCardId: string;
      section?: 'question' | 'answer';
      quote: string;
      start?: number;
      end?: number;
      occurrence?: number;
      action: 'existing' | 'create';
      relation: 'memory' | 'related' | 'prerequisite';
      mode?: 'child' | 'parent' | 'sibling';
      targetId?: string;
      kind?: 'topic' | 'material' | 'cloze';
      title?: string;
    }) {
      if (native.rustReference) {
        const raw = JSON.parse(native.rustReference(JSON.stringify({ ...input, cardId: input.sourceCardId, highlight: true, storageSession })));
        invalidateScaleRevCache();
        clearReviewQueue();
        return { card: serializeScaleCardDetail(raw.card), targetCard: serializeScaleCardDetail(raw.targetCard) };
      }
      const sourceId = String(input?.sourceCardId || '');
      const source = getCard(sourceId);
      if (!source) throw Error('来源卡片不存在。');
      const section: 'question' | 'answer' = input?.section === 'answer' && source.kind === 'cloze' ? 'answer' : 'question';
      const sourceText = section === 'answer' ? source.answer || '' : source.content || '';
      const quote = String(input?.quote || '');
      const span = locateQuoteSpan(sourceText, quote, input?.start, input?.end, Number(input?.occurrence || 0));
      if (!span) throw Error('未在当前卡片正文里定位到所选文字，请重新选择。');
      const relation = input?.relation === 'prerequisite' ? 'prerequisite' : input?.relation === 'related' ? 'related' : 'memory';
      const mode: 'child' | 'parent' | 'sibling' =
        input?.mode === 'parent' ? 'parent' : input?.mode === 'sibling' ? 'sibling' : 'child';
      const action = input?.action === 'existing' ? 'existing' : 'create';
      const before = JSON.stringify(db);
      let targetCardId = '';
      try {
        if (action === 'create') {
          const requestedKind =
            relation === 'prerequisite'
              ? 'cloze'
              : input?.kind === 'cloze' || input?.kind === 'material'
                ? input.kind
                : 'topic';
          if (relation === 'prerequisite' && source.kind !== 'cloze') {
            throw Error('先修关系仅适用于检测卡之间。');
          }
          const matchedText = sourceText.slice(span.start, span.end);
          const card = baseCard({ kind: requestedKind, title: input?.title, content: matchedText });
          card.folderId = source.folderId || 'folder:unfiled';
          if (relation === 'memory') {
            const hlKind = requestedKind === 'material' ? 'extract' : requestedKind;
            card.sourceId = source.id;
            card.anchor = makeTextAnchor(sourceText, span.start, span.end, section, hlKind);
            const oldParent = source.parentId;
            card.parentId = mode === 'child' ? source.id : oldParent ?? null;
            if (mode === 'parent') {
              source.parentId = card.id;
              source.revision += 1;
            }
          } else {
            card.parentId = source.parentId ?? source.folderId ?? 'folder:unfiled';
          }
          if (card.kind === 'material' && !card.systemFolderId) {
            card.systemFolderId = 'system-folder:default';
            card.systemParentId = null;
            card.systemPosition = nextSystemPosition('system-folder:default', null);
          }
          if (card.kind === 'cloze') card.deckId = DEFAULT_REVIEW_DECK_ID;
          db.cards.push(card);
          targetCardId = card.id;
          if (relation === 'related') {
            const anchor = makeTextAnchor(sourceText, span.start, span.end, section, 'related');
            if (mode === 'parent' || mode === 'child') {
              db.relations.push({ parentId: source.id, childId: card.id, kind: 'related', relatedRole: mode, sourceId: source.id, anchor });
            } else {
              const [a, b] = source.id < card.id ? [source.id, card.id] : [card.id, source.id];
              db.relations.push({ parentId: a, childId: b, kind: 'related', relatedRole: 'sibling', sourceId: source.id, anchor });
            }
          } else if (relation === 'prerequisite') {
            const anchor = makeTextAnchor(sourceText, span.start, span.end, section, 'prerequisite');
            const isTargetPrereq = mode !== 'parent';
            if (isTargetPrereq) {
              db.prerequisites.push({ prerequisiteId: card.id, dependentId: source.id, dependentAnchor: anchor });
            } else {
              db.prerequisites.push({ prerequisiteId: source.id, dependentId: card.id, prerequisiteAnchor: anchor });
            }
            clearReviewQueue();
          }
        } else {
          const targetId = String(input?.targetId || '');
          if (!targetId || targetId === source.id) throw Error('请选择另一张卡片。');
          const target = getCard(targetId);
          if (!target) throw Error('目标卡片不存在。');
          targetCardId = target.id;
          if (relation === 'memory') {
            const hlKind = target.kind === 'material' ? 'extract' : target.kind;
            target.sourceId = source.id;
            target.anchor = makeTextAnchor(sourceText, span.start, span.end, section, hlKind);
            target.revision += 1;
          } else if (relation === 'related') {
            const anchor = makeTextAnchor(sourceText, span.start, span.end, section, 'related');
            db.relations = db.relations.filter(
              (r) =>
                !(
                  r.kind === 'related' &&
                  ((r.parentId === source.id && r.childId === target.id) || (r.parentId === target.id && r.childId === source.id))
                ),
            );
            if (mode === 'parent' || mode === 'child') {
              db.relations.push({ parentId: source.id, childId: target.id, kind: 'related', relatedRole: mode, sourceId: source.id, anchor });
            } else {
              const [a, b] = source.id < target.id ? [source.id, target.id] : [target.id, source.id];
              db.relations.push({ parentId: a, childId: b, kind: 'related', relatedRole: 'sibling', sourceId: source.id, anchor });
            }
          } else if (relation === 'prerequisite') {
            if (source.kind !== 'cloze' || target.kind !== 'cloze') throw Error('先修关系仅适用于检测卡之间。');
            const isTargetPrereq = mode !== 'parent';
            const dependentId = isTargetPrereq ? source.id : target.id;
            const prerequisiteId = isTargetPrereq ? target.id : source.id;
            const anchor = makeTextAnchor(sourceText, span.start, span.end, section, 'prerequisite');
            const existing = db.prerequisites.find(
              (p) => p.dependentId === dependentId && p.prerequisiteId === prerequisiteId,
            );
            if (existing) {
              if (isTargetPrereq) existing.dependentAnchor = anchor;
              else existing.prerequisiteAnchor = anchor;
            } else {
              const queue = [dependentId];
              const visited = new Set<string>(queue);
              while (queue.length) {
                const cur = queue.shift()!;
                for (const edge of db.prerequisites) {
                  if (edge.prerequisiteId !== cur) continue;
                  if (edge.dependentId === prerequisiteId) throw Error('这条先修关系会形成循环。');
                  if (!visited.has(edge.dependentId)) {
                    visited.add(edge.dependentId);
                    queue.push(edge.dependentId);
                  }
                }
              }
              db.prerequisites.push(
                isTargetPrereq
                  ? { prerequisiteId, dependentId, dependentAnchor: anchor }
                  : { prerequisiteId, dependentId, prerequisiteAnchor: anchor },
              );
            }
            clearReviewQueue();
          }
        }
        persistDb();
      } catch (err) {
        const restored = JSON.parse(before);
        Object.assign(db, restored);
        throw err;
      }
      return { card: serializeCardDetail(source.id), targetCard: serializeCardDetail(targetCardId) };
    },
    async addReadingPoint(input: { cardId: string; section?: 'question' | 'answer'; quote: string; occurrence?: number; name?: string }) {
      if (native.rustReadingPoint) {
        const raw = JSON.parse(native.rustReadingPoint(JSON.stringify({ ...input, storageSession, op: 'add' })));
        invalidateScaleRevCache();
        return { card: serializeScaleCardDetail(raw) };
      }
      const card = getCard(String(input?.cardId || ''));
      if (!card) throw Error('卡片不存在。');
      const section: 'question' | 'answer' = input?.section === 'answer' && card.kind === 'cloze' ? 'answer' : 'question';
      const bodyText = section === 'answer' ? (card.answer || '') : (card.content || '');
      const quote = String(input?.quote || '');
      const span = locateQuoteSpan(bodyText, quote, undefined, undefined, Number(input?.occurrence || 0));
      if (!span) throw Error('未在正文里定位到所选文字，请重新选择。');
      const matched = bodyText.slice(span.start, span.end).trim();
      const name = (String(input?.name || '').trim() || matched.split(/\r?\n/)[0].slice(0, 40) || '阅读点').slice(0, 120);
      const prev = Array.isArray(card.readingPoints) ? card.readingPoints.slice() : undefined;
      if (!Array.isArray(card.readingPoints)) card.readingPoints = [];
      if (card.readingPoints.length >= 200) throw Error('单张卡片阅读点已达上限。');
      card.readingPoints.push({
        id: uuid(),
        name: nextUniquePointName(name, card.readingPoints.map(p => p.name)),
        section,
        ranges: [{ start: span.start, end: span.end }],
      });
      try {
        persistDb();
      } catch (err) {
        if (prev === undefined) delete card.readingPoints;
        else card.readingPoints = prev;
        throw err;
      }
      return { card: serializeCardDetail(card.id) };
    },
    async removeReadingPoint(input: { cardId: string; pointId: string }) {
      if (native.rustReadingPoint) {
        const raw = JSON.parse(native.rustReadingPoint(JSON.stringify({ ...input, storageSession, op: 'remove' })));
        invalidateScaleRevCache();
        return { card: serializeScaleCardDetail(raw) };
      }
      const card = getCard(String(input?.cardId || ''));
      if (!card) throw Error('卡片不存在。');
      const pointId = String(input?.pointId || '');
      if (!pointId || !Array.isArray(card.readingPoints)) return { card: serializeCardDetail(card.id) };
      const prev = card.readingPoints.slice();
      card.readingPoints = card.readingPoints.filter((rp: any) => String(rp?.id || '') !== pointId);
      try {
        persistDb();
      } catch (err) {
        card.readingPoints = prev;
        throw err;
      }
      return { card: serializeCardDetail(card.id) };
    },
    async listLinkTargets(input: { cardId: string; kind?: 'cloze' | 'all' }) {
      const cardId = String(input?.cardId || '');
      const clozeOnly = input?.kind === 'cloze';
      return {
        cards: db.cards
          .filter((c) => c.id !== cardId && !c.tags.includes('hold') && (!clozeOnly || c.kind === 'cloze'))
          .map((c) => ({ id: c.id, title: c.title, kind: c.kind })),
      };
    },
    async scaleTreePage(input: {
      zone?: string;
      containerId?: string | null;
      parentId?: string | null;
      sortMode?: string | null;
      afterSort?: string | number | null;
      afterTitle?: string | null;
      afterNid?: string | number | null;
      limit?: number;
    } = {}) {
      if (!native.scaleTreeChildren) return { items: [], hasMore: false, nextCursor: null };
      const zone = input.zone === 'decks' ? 'review' : (input.zone || 'todo');
      const containerId = input.containerId ? String(input.containerId) : '';
      const parentId = input.parentId ? String(input.parentId) : '';
      const sortMode = input.sortMode ? String(input.sortMode) : 'default';
      const afterSort = input.afterSort != null && input.afterSort !== '' ? String(input.afterSort) : '';
      const afterTitle = input.afterTitle ? String(input.afterTitle) : '';
      const afterNid = input.afterNid != null && input.afterNid !== '' ? String(input.afterNid) : '';
      const limit = Number(input.limit || 200);
      const res = JSON.parse(
        native.scaleTreeChildrenSorted && sortMode !== 'default'
          ? native.scaleTreeChildrenSorted(zone, containerId, parentId, sortMode, afterSort, afterTitle, afterNid, limit)
          : native.scaleTreeChildren(zone, containerId, parentId, afterSort, afterNid, limit),
      );
      const now = Date.now();
      const items = (res.items || []).map((c: any, idx: number) => {
        if (zone === 'review') {
          return {
            id: c.id,
            deckId: c.deckId || input.containerId || DEFAULT_REVIEW_DECK_ID,
            kind: c.kind || 'cloze',
            title: c.title || '',
            position: Number(c.position ?? idx),
            dueAt: c.reviewEnabled ? (c.reviewDueAt || null) : null,
            enabled: Boolean(c.reviewEnabled),
            hold: Boolean(c.hold),
            hasChildren: false,
          };
        }
        if (zone === 'system') {
          const sysFolder = c.systemFolderId || input.containerId || 'system-folder:default';
          const sysParent = c.systemParentId || null;
          return {
            id: c.id,
            containerId: sysParent || sysFolder,
            systemFolderId: sysFolder,
            systemParentId: sysParent,
            position: Number(c.position ?? idx),
            hold: Boolean(c.hold),
            kind: c.kind || 'material',
            title: c.title || '',
            hasChildren: Boolean(c.hasChildren),
          };
        }
        return {
          id: c.id,
          parentId: c.parentId ?? null,
          folderId: c.folderId || input.containerId || 'folder:unfiled',
          kind: c.kind || 'topic',
          title: c.title || '',
          position: Number(c.position ?? idx),
          contentUpdatedAt: Number(c.updatedAt || 0),
          dueAt: c.readingEnabled ? (c.readingDueAt || null) : null,
          priority: Number(c.priority ?? 5),
          readingEnabled: Boolean(c.readingEnabled),
          due: Boolean(c.readingEnabled && (!c.readingDueAt || c.readingDueAt <= now)),
          reps: 0,
          intervalDays: 1,
          hasChildren: Boolean(c.hasChildren),
        };
      });
      return { items, hasMore: Boolean(res.hasMore), nextCursor: res.nextCursor || null };
    },
    /** 百万～数亿级 FSRS-6 分批异步重排（每批 200 卡让出事件循环，零 ANR，严格仅限 FSRS-6）。 */
    async scaleRescheduleDeck(input: { deckId?: string | null; fsrsWeights?: number[]; maxCards?: number } = {}) {
      if (isMountedLibrary()) throw Error('挂载库重排需要先预览并确认。');
      if (!native.scaleTreeChildren || !native.scaleFsrs6RescheduleBatch) {
        return { updated: 0, batches: 0, scaleMode: false };
      }
      const deckId = input.deckId && input.deckId !== '__all__' ? String(input.deckId) : '';
      const profiles = reviewProfiles(db);
      const baseProfile = profiles.resolve(deckId || null);
      if (baseProfile.fsrsVersion !== 'FSRS-6') throw Error('仅支持 FSRS-6 模型重排。');
      const nextProfile: DeckSettings = {
        ...baseProfile,
        fsrsVersion: 'FSRS-6',
        fsrsWeights: Array.isArray(input.fsrsWeights) && input.fsrsWeights.length === 21 ? input.fsrsWeights : baseProfile.fsrsWeights,
      };
      const sched = await buildScheduler(nextProfile, profiles.settings.dayStartHour);
      const now = Date.now();
      const cap = Math.max(1, Number(input.maxCards || 50_000));
      let afterSort = '';
      let afterNid = '';
      let updated = 0;
      let batches = 0;
      while (updated < cap) {
        const limit = Math.min(200, cap - updated);
        const page = JSON.parse(native.scaleTreeChildren('review', deckId, '', afterSort, afterNid, limit));
        const items = Array.isArray(page.items) ? page.items : [];
        if (!items.length) break;
        const updates: Array<{ id: string; dueAt: number }> = [];
        for (const item of items) {
          if (!item.reviewEnabled || item.hold) continue;
          const pseudoCard: any = {
            id: item.id,
            deckId: item.deckId || deckId || DEFAULT_REVIEW_DECK_ID,
            kind: 'cloze',
            enabled: true,
            stage: 0,
            dueAt: Number(item.reviewDueAt || now),
            state: null,
            tags: [],
          };
          const scheduled = gradePlan(db, pseudoCard, sched, now).grade(3);
          updates.push({ id: item.id, dueAt: Number(scheduled.dueAtMs || now + DAY_MS) });
        }
        if (updates.length) {
          native.scaleFsrs6RescheduleBatch(JSON.stringify(updates), true);
          updated += updates.length;
          batches += 1;
        }
        if (!page.hasMore || !page.nextCursor) break;
        afterSort = String(page.nextCursor.sort);
        afterNid = String(page.nextCursor.nid);
        // 让出主线程事件循环，保持 60/120Hz 触控零阻塞
        await new Promise((r) => setTimeout(r, 0));
      }
      invalidateScaleRevCache();
      return { updated, batches, scaleMode: true };
    },
    async scaleIdleMaintenance(ftsBatch = 500) {
      if (!native.scaleIdleMaintenance) return { ftsProcessed: 0, hasFtsPending: false };
      return JSON.parse(native.scaleIdleMaintenance(Number(ftsBatch || 500)));
    },
    async browseCards(input: {
      scope?: string;
      containerId?: string | null;
      deckId?: string | null;
      query?: string;
      afterUpdated?: string | number | null;
      afterNid?: string | number | null;
      limit?: number;
    } = {}) {
      if (isStreamingScaleMode()) {
        const scope =
          input?.scope === 'review' || input?.scope === 'todo' || input?.scope === 'system'
            ? input.scope
            : 'all';
        const containerId = input?.containerId ?? input?.deckId ?? '';
        const query = String(input?.query || '');
        const afterUpdated = input?.afterUpdated != null && input?.afterUpdated !== '' ? String(input.afterUpdated) : '';
        const afterNid = input?.afterNid != null && input?.afterNid !== '' ? String(input.afterNid) : '';
        const limit = Number(input?.limit || 200);
        const res = JSON.parse(
          native.scaleBrowse!(query, scope, containerId ? String(containerId) : '', afterUpdated, afterNid, limit),
        );
        if (res.error) {
          return {
            cards: [],
            total: 0,
            hasMore: false,
            nextCursor: null,
            engine: res.engine,
            error: String(res.error),
            scaleMode: true,
          };
        }
        const now = Date.now();
        const rev = streamingScaleRev() || '';
        const boot = rev ? scaleBoot(rev) : null;
        const deckTitleMap = new Map<string, string>();
        const folderTitleMap = new Map<string, string>();
        const sysTitleMap = new Map<string, string>();
        for (const d of boot?.decks || db.decks || []) deckTitleMap.set(d.id, d.title || '默认牌组');
        for (const f of boot?.folders || db.folders || []) folderTitleMap.set(f.id, f.title || '默认');
        for (const s of boot?.systemFolders || db.systemFolders || []) sysTitleMap.set(s.id, s.id === 'system-folder:default' ? '默认' : s.title || '默认');
        const cards = (res.items || []).map((c: any) => {
          const rawTags: string[] = Array.isArray(c.tags) ? c.tags.map((t: unknown) => String(t)) : [];
          const isHold = Boolean(c.hold) || rawTags.includes('hold');
          const isCloze = c.kind === 'cloze';
          const revEnabled = Boolean(c.reviewEnabled);
          const readEnabled = Boolean(c.readingEnabled);
          const isBuried =
            (isCloze && revEnabled ? Number(c.reviewBuriedUntil || 0) : Number(c.readingBuriedUntil || 0)) > now ||
            rawTags.includes('buried');
          const isBlocked = isCloze && Boolean(c.blocked);
          const stage = Number(c.reviewStage || 0);
          let status = 'todo';
          let statusLabel = '待办';
          if (isHold) { status = 'hold'; statusLabel = '留存判断'; }
          else if (isCloze && !revEnabled) { status = 'paused'; statusLabel = '待办暂停'; }
          else if (isBuried) { status = 'buried'; statusLabel = '已搁置'; }
          else if (isBlocked) { status = 'blocked'; statusLabel = '先修父卡锁定'; }
          else if (isCloze) {
            if (stage === 1 || stage === 3) { status = 'learning'; statusLabel = '学习中'; }
            else if (stage === 2) { status = 'review'; statusLabel = '复习'; }
            else { status = 'new'; statusLabel = '新卡'; }
          } else if (!readEnabled) {
            status = 'completed'; statusLabel = '已完成';
          }
          const effDueAt = isCloze && revEnabled ? Number(c.reviewDueAt || 0) : Number(c.readingDueAt || 0);
          let dueText = statusLabel;
          if ((status === 'review' || status === 'learning' || status === 'todo') && effDueAt > 0) {
            const dt = new Date(effDueAt);
            dueText = `${dt.getFullYear()}-${String(dt.getMonth() + 1).padStart(2, '0')}-${String(dt.getDate()).padStart(2, '0')}`;
          }
          const tags = rawTags.map((raw) => ({ raw, label: tagLabel(raw) }));
          const dId = isCloze ? (c.deckId || DEFAULT_REVIEW_DECK_ID) : null;
          const fId = c.folderId || 'folder:unfiled';
          const sId = c.systemFolderId || null;
          return {
            id: c.id,
            ...(scope === 'review' ? {
              questionSnippet: cleanSnippet(c.questionSnippet),
              answerSnippet: cleanSnippet(c.answerSnippet),
            } : {}),
            title: c.title || '',
            kind: c.kind || 'topic',
            folderId: fId,
            folderTitle: folderTitleMap.get(fId) || '默认',
            deckId: dId,
            deckTitle: dId ? (deckTitleMap.get(dId) || '默认牌组') : '—',
            systemFolderId: sId,
            systemTitle: sId ? (sysTitleMap.get(sId) || '默认') : '—',
            priority: Number(c.priority ?? 5),
            updatedAt: Number(c.updatedAt || 0),
            status,
            statusLabel,
            dueAt: effDueAt,
            dueText,
            hold: isHold,
            blocked: isBlocked,
            tags,
            tagsText: tags.map((t) => t.label).join(' '),
          };
        });
        const total = typeof res.totalCount === 'number' ? res.totalCount : cards.length;
        return {
          cards,
          total,
          hasMore: Boolean(res.hasMore),
          nextCursor: res.nextCursor || null,
          engine: res.engine,
          scaleMode: true,
        };
      }
      const now = Date.now();
      cleanupExpiredBuriedTags(now);
      const scope =
        input?.scope === 'review' || input?.scope === 'todo' || input?.scope === 'system'
          ? input.scope
          : 'all';
      const containerId = input?.containerId ?? input?.deckId ?? null;
      const { blocked } = dependencies(db, now);
      return queryBrowseCards(
        db,
        {
          scope,
          containerId: containerId ? String(containerId) : null,
          query: String(input?.query || ''),
        },
        blocked,
        now,
      );
    },
    async batchCards(input: {
      cardIds: string[];
      action: 'tagAdd' | 'tagRemove' | 'hold' | 'unhold' | 'moveDeck' | 'moveTodo' | 'moveSystem' | 'delete';
      value?: string;
    }) {
      if (native.rustBatchCards) {
        const result = JSON.parse(native.rustBatchCards(JSON.stringify({ ...input, storageSession })));
        if (result.count) {
          invalidateScaleRevCache();
          scaleBootCache = null;
          schedulerCache.clear();
          clearReviewQueue();
          scaleReviewSession = scaleTodoSession = null;
          todoSession = null;
          undoStack.length = 0;
        }
        return result;
      }
      const rawIds = Array.isArray(input?.cardIds) ? input.cardIds : [];
      const ids = [...new Set(rawIds.map((id) => String(id || '')).filter(Boolean))];
      if (!ids.length) throw Error('请先选择至少一张卡片。');
      const index = new Map(db.cards.map(card => [card.id, card]));
      const cards = ids.map(id => {
        const card = index.get(id);
        if (!card) throw Error('所选卡片已变化，请刷新后重试。');
        return card;
      });
      const action = input?.action;
      const hasHold = cards.some((c) => c.tags.includes('hold'));
      const hasNonHold = cards.some((c) => !c.tags.includes('hold'));
      if (action === 'hold' || action === 'unhold') {
        const changes = new Map<string, StoredCard>();
        const events = [];
        const now = Date.now();
        for (const card of cards) {
          const updated = prepareRetention(card, action === 'hold', now);
          if (updated === card) continue;
          const event = native.commitHold && retentionEvent(card, updated, now, uuid);
          if (event) events.push(event);
          changes.set(card.id, updated);
        }
        if (!changes.size) return { ok: true, count: 0 };
        if (events.length !== changes.size && native.syncStatus && JSON.parse(native.syncStatus()).sync?.enabled)
          throw Error('所选卡片有其他排程状态，暂不能同步留存，已保留原状。');
        const next = { ...db, cards: db.cards.map(card => changes.get(card.id) ?? card) };
        const raw = JSON.stringify(next);
        if (!events.length) saveSnapshot(raw);
        else if (writeBase !== null && native.scaleCommitSnapshot) saveSnapshot(raw, 'holds', JSON.stringify(events));
        else {
          const saved = events.length === 1 ? native.commitHold!(raw, JSON.stringify(events[0]))
            : native.commitHolds?.(raw, JSON.stringify(events));
          if (!saved) throw Error('批量留存写入失败，已保留原状。');
        }
        db = next;
        clearReviewQueue();
        if (session?.current && changes.has(session.current)) session.current = null;
        scaleReviewSession = scaleTodoSession = null;
        todoSession = null;
        undoStack.length = 0;
        return { ok: true, count: changes.size };
      }
      if (action === 'delete') {
        if (!native.manageLibrary || !native.listLibraries) throw Error('请更新安卓资料库组件。');
        trashChange(ids[0], cards[0].title, false, true, ids.length > 1 ? ids : undefined);
        return { ok: true, count: ids.length };
      }
      if (hasHold && hasNonHold) throw Error('留存判断卡片与普通卡片请分开选择。');
      if (hasHold) throw Error('留存判断中的卡片请先取消留存后再操作。');

      const beforeSnapshot = JSON.stringify(db);
      try {
        if (action === 'tagAdd' || action === 'tagRemove') {
          const parsedTags = [...new Set(splitTags(String(input?.value || '')).map(tagFromLabel).filter(Boolean))];
          if (!parsedTags.length) throw Error('请输入至少一个标签。');
          if (parsedTags.some((t) => t === 'hold' || t === 'buried')) {
            throw Error('请使用留存判断操作切换状态。');
          }
          for (const c of cards) {
            const set = new Set(c.tags || []);
            if (action === 'tagAdd') {
              for (const t of parsedTags) set.add(t);
            } else {
              for (const t of parsedTags) set.delete(t);
            }
            c.tags = [...set];
            c.revision += 1;
          }
          persistDb();
          return { ok: true, count: cards.length };
        }
        if (action === 'moveDeck') {
          const target = String(input?.value || '');
          if (!target || !db.decks.some((d) => d.id === target)) throw Error('请选择有效的目标牌组。');
          if (cards.some((c) => c.kind !== 'cloze')) {
            throw Error('所选卡片包含非检测卡，无法移入复习牌组。');
          }
          for (const c of cards) {
            c.deckId = target;
          }
          persistDb();
          clearReviewQueue();
          if (session) {
            const scopeSet = deckSubtree(session.deckId);
            if (session.current && ids.includes(session.current) && scopeSet && !scopeSet.has(target)) {
              session.current = null;
            }
            if (session.cycle && ids.some((id) => session!.cycle!.members.has(id))) {
              session.cycle = undefined;
            }
          }
          return { ok: true, count: cards.length };
        }
        if (action === 'moveTodo') {
          const target = String(input?.value || '');
          if (!target || !db.folders.some((f) => f.id === target)) throw Error('请选择有效的目标文件夹。');
          const hidden = new Set(db.offlineTrash?.filter((row): row is StoredCard => 'kind' in row));
          const allCards = hidden.size ? db.cards.concat([...hidden]) : db.cards;
          const byId = new Map<string, StoredCard>(allCards.map((c) => [c.id, c]));
          const selectedSet = new Set(cards.map((c) => c.id));
          const hasSelectedAncestor = (card: StoredCard) => {
            const seen = new Set<string>([card.id]);
            let cur = card.parentId;
            while (cur && !seen.has(cur)) {
              if (selectedSet.has(cur)) return true;
              seen.add(cur);
              cur = byId.get(cur)?.parentId ?? null;
            }
            return false;
          };
          const children = new Map<string, StoredCard[]>();
          for (const c of allCards) {
            const p = c.parentId;
            if (!p) continue;
            if (!children.has(p)) children.set(p, []);
            children.get(p)!.push(c);
          }
          const visited = new Set<StoredCard>();
          for (const root of cards) {
            if (!hasSelectedAncestor(root)) {
              root.parentId = target;
            }
            const stack = [root];
            while (stack.length) {
              const cur = stack.pop()!;
              if (visited.has(cur)) continue;
              visited.add(cur);
              cur.folderId = target;
              if (!hidden.has(cur)) cur.revision += 1;
              for (const child of children.get(cur.id) || []) stack.push(child);
            }
          }
          persistDb();
          return { ok: true, count: cards.length };
        }
        if (action === 'moveSystem') {
          const target = String(input?.value || '');
          if (!target || !db.systemFolders.some((f) => f.id === target)) {
            throw Error('请选择有效的目标体系文件夹。');
          }
          if (cards.some((c) => !c.systemFolderId && c.kind !== 'material')) {
            throw Error('仅提取卡或已在体系中的卡片可移入体系文件夹。');
          }
          const byId = new Map<string, StoredCard>(db.cards.map((c) => [c.id, c]));
          const selectedSet = new Set(cards.map((c) => c.id));
          const hasSelectedSystemAncestor = (card: StoredCard) => {
            const seen = new Set<string>([card.id]);
            let cur = card.systemParentId ?? null;
            while (cur && !seen.has(cur)) {
              if (selectedSet.has(cur)) return true;
              seen.add(cur);
              cur = byId.get(cur)?.systemParentId ?? null;
            }
            return false;
          };
          const children = new Map<string, StoredCard[]>();
          for (const c of db.cards) {
            const p = c.systemParentId;
            if (!p) continue;
            if (!children.has(p)) children.set(p, []);
            children.get(p)!.push(c);
          }
          const visited = new Set<StoredCard>();
          for (const root of cards) {
            if (!hasSelectedSystemAncestor(root)) {
              const nextPos = nextSystemPosition(target, null, root.id);
              root.systemFolderId = target;
              root.systemParentId = null;
              root.systemPosition = nextPos;
            }
            const stack = [root];
            while (stack.length) {
              const cur = stack.pop()!;
              if (visited.has(cur)) continue;
              visited.add(cur);
              cur.systemFolderId = target;
              for (const child of children.get(cur.id) || []) stack.push(child);
            }
          }
          persistDb();
          return { ok: true, count: cards.length };
        }
        throw Error('批量操作类型无效。');
      } catch (err) {
        db = JSON.parse(beforeSnapshot);
        throw err;
      }
    },
    async reloadSnapshot() {
      snapshotUnavailable = true;
      session = null;
      todoSession = null;
      undoStack.length = 0;
      zoneUndo.length = 0;
      schedulerCache.clear();
      pendingReschedule = null;
      batchJob = null;
      lastBuriedCleanupDay = 0;
      db = loadDb(true);
      snapshotUnavailable = false;
      return { ok: true, cards: db.cards.length };
    },
    async previewSelectiveExport(input: {
      cardIds?: string[];
      folderIds?: string[];
      deckIds?: string[];
      systemFolderIds?: string[];
      includeDescendants?: boolean;
    } = {}) {
      // Match SelectiveTransfer.buildSelectiveExport, including virtual default containers.
      const ids = (values?: string[]) => new Set(Array.isArray(values) ? values.filter(Boolean) : []);
      const subtree = (rows: { id: string; parentId?: string | null }[], seeds: Set<string>, defaultId?: string) => {
        const selected = new Set<string>();
        if (defaultId && seeds.has(defaultId)) selected.add(defaultId);
        if (!seeds.size) return selected;
        const children = new Map<string, string[]>();
        for (const row of rows) {
          if (seeds.has(row.id)) selected.add(row.id);
          if (!row.parentId) continue;
          const list = children.get(row.parentId) || [];
          list.push(row.id);
          children.set(row.parentId, list);
        }
        // Set iteration also visits newly added children, once per ID.
        for (const parent of selected) {
          for (const child of children.get(parent) || []) selected.add(child);
        }
        return selected;
      };
      const folders = subtree(db.folders, ids(input?.folderIds), 'folder:unfiled');
      const decks = subtree(db.decks, ids(input?.deckIds), DEFAULT_REVIEW_DECK_ID);
      const systems = subtree(db.systemFolders, ids(input?.systemFolderIds), 'system-folder:default');
      const removableFolderCount = folders.size - Number(folders.has('folder:unfiled'));
      const requested = ids(input?.cardIds);
      const cardById = new Map<string, StoredCard>();
      const selectedCardIds = new Set<string>();
      for (const c of db.cards) {
        cardById.set(c.id, c);
        const review = c.kind === 'cloze' || (c.state && Object.keys(c.state).length > 0);
        if (requested.has(c.id) || folders.has(c.folderId || 'folder:unfiled') ||
            (review && decks.has(c.deckId || DEFAULT_REVIEW_DECK_ID)) ||
            (c.systemFolderId && systems.has(c.systemFolderId))) {
          selectedCardIds.add(c.id);
        }
      }
      if (input?.includeDescendants ?? true) {
        for (const id of subtree(db.cards, selectedCardIds)) selectedCardIds.add(id);
      }

      const assetHashes = new Set<string>();
      const assetRe = /!\[\[asset:([0-9a-f]{64})(?:\|[^\]]*)?\]\]/gi;
      for (const id of selectedCardIds) {
        const c = cardById.get(id);
        if (!c) continue;
        for (const field of [c.content, c.answer]) {
          if (!field) continue;
          assetRe.lastIndex = 0;
          let m: RegExpExecArray | null;
          while ((m = assetRe.exec(String(field))) !== null) {
            assetHashes.add(m[1].toLowerCase());
          }
        }
      }

      let reviewCount = 0;
      if (selectedCardIds.size > 0) {
        for (const log of db.logs) {
          if (selectedCardIds.has(log.nodeId)) reviewCount += 1;
        }
      }

      const cards = selectedCardIds.size;
      return {
        cards,
        folders: removableFolderCount,
        assets: assetHashes.size,
        reviews: reviewCount,
        independent: isIndependentLibrary(),
        hasSelection: cards > 0,
      };
    },
  };
  // 关系型模式启动时内存 db 来自快照，可能与手机端最新排程有差；首次快照级操作/统计前按需刷新
  dbStale = true;
  // 桥接同步调用为同步执行，入口统一跟踪跨 await 的本地操作，避免评价中途替换数据库。
  return new Proxy(api, {
    get(target, key) {
      const action = Reflect.get(target, key);
      // 顶栏测量只访问 DOM，保持同步，避免评分前的重绘占用本机操作计数。
      if (key === 'fitAppbars' || typeof action !== 'function') return action;
      return async (...args: unknown[]) => {
        if (libraryUnavailable && key !== 'listLibraries' && key !== 'switchLibrary') {
          throw Error('无法确认当前资料库，请重新选择资料库。');
        }
        if (key === 'syncRun' || key === 'syncStatus' || key === 'syncConfig' || key === 'syncDiscoverLan' || key === 'syncProbePeers'
          || key === 'syncIndex' || key === 'syncExportOps' || key === 'syncApplyOps' || key === 'syncCursor' || key === 'syncConflictsList'
          || key === 'syncConflictDetail' || key === 'syncConflictPeerHistory' || key === 'syncShares'
          || key === 'settingsSyncExport' || key === 'settingsSyncReceive' || key === 'settingsSyncConflicts' || key === 'settingsSyncResolveConflict'
          || key === 'deckSettingsSyncExport' || key === 'deckSettingsSyncReceive' || key === 'deckSettingsSyncConflicts' || key === 'deckSettingsSyncResolveConflict'
          || key === 'clearMarkersCollect' || key === 'clearMarkersApply' || key === 'clearRatingsList' || key === 'clearRatingsResolve'
          || key === 'clearDecisionsCollect' || key === 'clearDecisionsApply') return Reflect.apply(action, target, args);
        if (snapshotUnavailable && key !== 'listLibraries' && key !== 'switchLibrary' && key !== 'reloadSnapshot') throw Error('本机快照无法读取，请重新同步。');
        // 评价计算跨越多个 await，期间不可让第二次提交或撤销读取半成品。
        if (grading || (key === 'grade' && pendingOperations)) throw Error('本机操作进行中，请稍后重试。');
        const fresh = DB_FRESH_METHODS.has(String(key));
        const readOnly = READ_ONLY_METHODS.has(String(key));
        if (writeBase !== null || (!readOnly && fresh && pendingOperations && native.scaleCommitSnapshot)) throw Error('本机操作进行中，请稍后重试。');
        const direct = (key === 'batchCards' && native.rustBatchCards) || (key === 'zoneUndo' && native.rustZoneUndo)
          || (key === 'removeCard' && isMountedLibrary());
        if (fresh && !direct) {
          try { ensureFreshDb(String(key)); } catch (error) { writeBase = null; throw error; }
        }
        if (readOnly) return Reflect.apply(action, target, args);
        if (key === 'grade') grading = true;
        pendingOperations++;
        try { return await Reflect.apply(action, target, args); }
        catch (error) {
          if (fresh && writeBase !== null) dbStale = true;
          throw error;
        }
        finally {
          if (fresh) writeBase = null;
          pendingOperations--;
          if (key === 'grade') grading = false;
        }
      };
    },
  });
}
const g = window as any;
if (g.KasaneriNative) {
  const offlineApi = createOfflineEngine(g.KasaneriNative as NativeBridge);
  g.KasaneriOfflineApi = offlineApi;
  document.body.dataset.env = 'android';
  installFetchShim(offlineApi);
  if (typeof g.setInterval === 'function') {
    // 通过离线引擎重新读取已提交快照，避免下一次编辑把清理掉的内容写回。
    // 首启的回收站清理会读取整库快照，推迟到首屏渲染之后，不阻塞冷启动。
    const cleanup = () => { void offlineApi.trashMaintenance('trashCleanup').catch(() => {}); };
    if (typeof g.setTimeout === 'function') g.setTimeout(cleanup, 12000);
    else cleanup();
    g.setInterval(cleanup, 6 * 3600 * 1000);
  }
}

/**
 * 安卓端没有 HTTP 后端，但前端有一批地方直接 `fetch('/api/...')`。
 * 这里在 window.fetch 上做一层同源拦截，把能离线实现的接口接到离线引擎上，
 * 其余接口明确报错（而不是让 fetch 直接失败在 file:// 上）。
 */
function installFetchShim(offlineApi: any): void {
  const nativeFetch = window.fetch.bind(window);
  const reply = (status: number, body: unknown) =>
    new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
  window.fetch = async (input: any, init?: any): Promise<Response> => {
    const url = typeof input === 'string' ? input : String(input?.url || input);
    if (!url.startsWith('/api/')) return nativeFetch(input, init);
    const [path, query] = url.split('?');
    const params = new URLSearchParams(query || '');
    let body: any = {};
    if (init?.body) {
      try {
        body = JSON.parse(String(init.body));
      } catch {
        body = {};
      }
    }
    try {
      switch (path) {
        case '/api/zone/rename':
          return reply(200, await offlineApi.zoneRename(body));
        case '/api/zone/create':
          return reply(200, await offlineApi.zoneCreate(body));
        case '/api/zone/remove':
          return reply(200, await offlineApi.zoneRemove(body));
        case '/api/zone/undo':
          return reply(200, await offlineApi.zoneUndo(body));
        case '/api/zone/move':
          return reply(200, await offlineApi.moveNode(body));
        case '/api/cards/create':
          return reply(200, await offlineApi.createCard(body));
        case '/api/cards/create-relative':
          return reply(200, await offlineApi.createRelative(body));
        case '/api/cards/create-related':
          return reply(200, await offlineApi.createRelated(body));
        case '/api/cards/link-highlight':
          return reply(200, await offlineApi.linkHighlight(body));
        case '/api/cards/reading-point/add':
          return reply(200, await offlineApi.addReadingPoint(body));
        case '/api/cards/reading-point/remove':
          return reply(200, await offlineApi.removeReadingPoint(body));
        case '/api/cards/remove':
          return reply(200, await offlineApi.removeCard(body));
        case '/api/cards/change-kind':
          return reply(200, await offlineApi.changeCardKind(body.id, body.kind, body));
        case '/api/relations/related':
          return reply(200, await offlineApi.setRelatedEdge(body));
        case '/api/relations/related/remove':
          return reply(200, await offlineApi.removeRelatedEdge(body));
        case '/api/relations/prerequisite':
          return reply(200, await offlineApi.setPrerequisite(body));
        case '/api/relations/targets':
          return reply(200, await offlineApi.listLinkTargets({
            cardId: init?.method === 'POST' ? body.cardId : (params.get('cardId') || ''),
            kind: (init?.method === 'POST' ? body.kind : params.get('kind')) || 'all',
          }));
        case '/api/browse':
          return reply(200, await offlineApi.browseCards({
            scope: init?.method === 'POST' ? body.scope : (params.get('scope') || 'all'),
            containerId: init?.method === 'POST' ? (body.containerId ?? body.deckId ?? null) : (params.get('containerId') || params.get('deckId') || null),
            query: init?.method === 'POST' ? (body.query ?? body.q ?? '') : (params.get('q') || params.get('query') || ''),
            afterUpdated: init?.method === 'POST' ? body.afterUpdated : (params.get('afterUpdated') || null),
            afterNid: init?.method === 'POST' ? body.afterNid : (params.get('afterNid') || null),
            limit: init?.method === 'POST' ? body.limit : (Number(params.get('limit') || 0) || undefined),
          }));
        case '/api/cards/batch':
          return reply(200, await offlineApi.batchCards(body));
        case '/api/transfer/preview':
          return reply(200, await offlineApi.previewSelectiveExport(body));
        case '/api/transfer/reload':
          return reply(200, await offlineApi.reloadSnapshot());
        case '/api/todo/move':
          return reply(200, await offlineApi.moveCard(body));
        case '/api/system/move':
          return reply(200, await offlineApi.moveCard(body));
        case '/api/review/move':
          return reply(200, await offlineApi.moveCard(body));
        case '/api/libraries':
          return reply(200, await offlineApi.listLibraries());
        case '/api/libraries/create':
          return reply(200, await offlineApi.createLibrary(body.name));
        case '/api/libraries/switch':
          return reply(200, await offlineApi.switchLibrary(body.id));
        case '/api/libraries/rename':
          return reply(200, await offlineApi.renameLibrary(body.id, body.name));
        case '/api/libraries/delete':
          return reply(200, await offlineApi.deleteLibrary(body.id));
        case '/api/diary/open':
          return reply(200, await offlineApi.openDiary(body));
        case '/api/zone/config':
          if (init?.method === 'POST') return reply(200, await offlineApi.saveDeckConfig({ id: body.id, overrides: body.overrides ?? null }));
          if (params.get('zone') === 'todo') return reply(200, await offlineApi.folderLater(params.get('id') || ''));
          return reply(200, await offlineApi.deckConfig({ id: params.get('id') || '' }));
        case '/api/zone/optimize':
          return reply(200, await offlineApi.optimize(body));
        case '/api/zone/optimize-batch':
          return reply(200, await offlineApi.optimizeBatch(body));
        case '/api/zone/minimum-retention': {
          const id = init?.method === 'POST' ? (body.id ?? null) : (params.get('id') || null);
          return reply(200, await offlineApi.minimumRetention(id));
        }
        case '/api/zone/workload': {
          const id = init?.method === 'POST' ? (body.id ?? null) : (params.get('id') || null);
          return reply(200, await offlineApi.simulateWorkload(id));
        }
        case '/api/reschedule/preview':
          return reply(200, await offlineApi.previewReschedule(body));
        case '/api/reschedule/confirm':
          return reply(200, await offlineApi.confirmReschedule(body.token));
        case '/api/reschedule/cancel':
          return reply(200, await offlineApi.cancelReschedule(body.token));
        case '/api/stats':
          return reply(200, await offlineApi.stats({
            folderId: params.get('folderId'),
            days: Number(params.get('days') || 30),
          }));
        case '/api/settings':
          if (init?.method === 'POST') return reply(200, await offlineApi.saveSettings(body));
          return reply(200, await offlineApi.getSettings());
        case '/api/tags':
          return reply(200, await offlineApi.allTags());
        case '/api/graph': {
          const centerId = params.get('centerId') || '';
          const depth = Number(params.get('depth') || 2);
          const limit = Number(params.get('limit') || 300);
          if (!g.KasaneriNative?.rustGraph && g.KasaneriNative?.scaleGraphNeighborhood && centerId && g.KasaneriNative?.scaleInfo) {
            try {
              const sInfo = JSON.parse(g.KasaneriNative.scaleInfo());
              if (sInfo.cardCount >= 2000) {
                return reply(200, JSON.parse(g.KasaneriNative.scaleGraphNeighborhood(centerId, depth, limit, limit * 2)));
              }
            } catch {}
          }
          return reply(200, await offlineApi.graph({
            scope: params.get('scope') || 'global',
            centerId: params.get('centerId'),
            depth,
            folderId: params.get('folderId'),
            limit,
          }));
        }
        case '/api/scale/info':
          return reply(200, JSON.parse(g.KasaneriNative.scaleInfo()));
        case '/api/scale/bootstrap':
          return reply(200, JSON.parse(g.KasaneriNative.scaleBootstrap()));
        case '/api/scale/tree':
          return reply(200, await offlineApi.scaleTreePage({
            zone: params.get('zone') || 'todo',
            containerId: params.get('containerId') || '',
            parentId: params.get('parentId') || '',
            sortMode: params.get('sortMode') || 'default',
            afterSort: params.get('afterSort') || '',
            afterTitle: params.get('afterTitle') || '',
            afterNid: params.get('afterNid') || '',
            limit: Number(params.get('limit') || 200),
          }));
        case '/api/scale/idle':
          return reply(200, await offlineApi.scaleIdleMaintenance(Number(params.get('batch') || 500)));
        case '/api/scale/card':
          if (init?.method === 'POST') return reply(200, JSON.parse(g.KasaneriNative.scaleCardSave(JSON.stringify(body))));
          return reply(200, JSON.parse(g.KasaneriNative.scaleCardGet(params.get('id') || '')));
        case '/api/scale/browse':
          return reply(200, JSON.parse(g.KasaneriNative.scaleBrowse(
            params.get('q') || '',
            params.get('scope') || 'all',
            params.get('containerId') || '',
            params.get('afterUpdated') || '',
            params.get('afterNid') || '',
            Number(params.get('limit') || 100),
          )));
        case '/api/scale/graph':
          return reply(200, JSON.parse(g.KasaneriNative.scaleGraphNeighborhood(
            params.get('centerId') || '',
            Number(params.get('depth') || 2),
            Number(params.get('limit') || 120),
            Number(params.get('maxEdges') || 250),
          )));
        case '/api/scale/todo/queue':
          return reply(200, JSON.parse(g.KasaneriNative.scaleTodoQueueHead(params.get('folderId') || '', Number(params.get('limit') || 50))));
        case '/api/scale/todo/grade':
          return reply(200, JSON.parse(g.KasaneriNative.scaleTodoGrade(JSON.stringify(body))));
        case '/api/scale/review/queue':
          return reply(200, JSON.parse(g.KasaneriNative.scaleReviewQueueHead(params.get('deckId') || '', Number(params.get('limit') || 50))));
        case '/api/scale/review/grade':
          return reply(200, JSON.parse(g.KasaneriNative.scaleReviewGrade(JSON.stringify(body))));
        case '/api/scale/fsrs6/cursor':
          return reply(200, JSON.parse(g.KasaneriNative.scaleFsrs6TrainingCursor(
            params.get('deckId') || '',
            Number(params.get('sinceMs') || 0),
            Number(params.get('afterSeq') || 0),
            Number(params.get('limit') || 2000),
          )));
        case '/api/scale/fsrs6/reschedule':
          if (g.KasaneriNative.storageSession || g.KasaneriNative.rustReschedule) throw Error('挂载库重排需要先预览并确认。');
          return reply(200, JSON.parse(g.KasaneriNative.scaleFsrs6RescheduleBatch(JSON.stringify(body.updates || []), body.refreshCounts !== false)));
        case '/api/scale/fts/pump':
          return reply(200, JSON.parse(g.KasaneriNative.scaleFtsPump(Number(body?.batchSize || params.get('batchSize') || 2000))));
        default:
          throw new Error(`安卓端没有这个接口：${path}`);
      }
    } catch (err: any) {
      return reply(400, { error: err?.message || String(err) });
    }
  };
}
