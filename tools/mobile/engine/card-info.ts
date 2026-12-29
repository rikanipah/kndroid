// 安卓卡片信息面板：按 PC 卡片信息的七段（关联树/待办/记忆/卡片/历史记录/遗忘曲线/未来预测）适配。

export interface CardInfoCard {
  id: string;
  kind?: string;
  deckId?: string | null;
  title?: string;
  tags?: Array<{ raw?: string; label?: string }>;
  state?: Record<string, unknown>;
  createdAt?: number | null;
  updatedAt?: number | null;
  info?: {
    kind?: string;
    revision?: number;
    contentUpdatedAt?: number | null;
    createdAt?: number | null;
    location?: { todoPath?: string; deckPath?: string; systemPath?: string };
    review?: Record<string, unknown> | null;
    todo?: Record<string, unknown> | null;
  };
}

interface TreeRow { id?: string; title?: string; kind?: string; role?: string }

export interface CardInfoDeps {
  memoryTree(id: string, branch: string): Promise<{ tree?: { rows?: TreeRow[] } }>;
  mountMemory(host: HTMLElement, id: string): Promise<void>;
  forecast(card: CardInfoCard, days: number[]): Promise<Array<{ days: number; probability: number }>>;
  settings(): { fsrsVersion?: string; desiredRetention?: number };
}

const KIND: Record<string, string> = { topic: '主题卡', material: '提取卡', cloze: '检测卡' };

function fmtTime(ms: unknown): string {
  const n = Number(ms);
  if (!ms || !Number.isFinite(n) || n <= 0) return '—';
  const d = new Date(n);
  const p = (v: number) => String(v).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
}

function num(v: unknown, digits = 2): string {
  return typeof v === 'number' && Number.isFinite(v) ? v.toFixed(digits) : '—';
}

export async function mountCardInfo(host: HTMLElement, card: CardInfoCard, deps: CardInfoDeps): Promise<void> {
  host.textContent = '';
  const info = card.info || {};
  const loc = info.location || {};
  const rev = (info.review || {}) as Record<string, unknown>;
  const todo = (info.todo || {}) as Record<string, unknown>;
  const st = (card.state || {}) as Record<string, unknown>;
  const cfg = deps.settings();
  const section = (title: string, body?: HTMLElement): HTMLElement => {
    const sec = document.createElement('details') as HTMLDetailsElement;
    sec.className = 'card-info-section';
    sec.open = title === '卡片';
    const sum = document.createElement('summary');
    const h = document.createElement('h4');
    h.textContent = title;
    sum.append(h);
    sec.append(sum);
    if (body) sec.append(body);
    host.append(sec);
    return sec;
  };
  const grid = (rows: Array<[string, string]>): HTMLElement => {
    const box = document.createElement('div');
    box.className = 'card-info-metrics';
    for (const [k, v] of rows) {
      const tile = document.createElement('div');
      tile.className = 'card-info-metric';
      const key = document.createElement('span');
      key.textContent = k;
      const val = document.createElement('strong');
      val.textContent = v || '—';
      tile.append(key, val);
      box.append(tile);
    }
    return box;
  };
  const paths = [loc.todoPath, card.kind === 'cloze' ? loc.deckPath : '', loc.systemPath].filter(Boolean).join(' · ');
  if (paths) {
    const p = document.createElement('p');
    p.className = 'preference-hint card-info-path';
    p.textContent = paths;
    host.append(p);
  }

  // 1. 关联树
  const treeBox = document.createElement('div');
  treeBox.className = 'card-info-tree';
  section('关联树', treeBox);
  try {
    const branches: Array<[string, string]> = [['prerequisite', '先修'], ['related', '关联'], ['memory', '直属'], ['todo', '待办']];
    const results = await Promise.all(branches.map(([key]) => deps.memoryTree(card.id, key).catch(() => ({ tree: { rows: [] } }))));
    let count = 0;
    branches.forEach(([, label], i) => {
      const rows = (results[i]?.tree?.rows || []).filter((r) => r && r.role !== 'current' && r.id);
      if (!rows.length) return;
      count += rows.length;
      const group = document.createElement('div');
      group.className = 'card-info-tree-group';
      const title = document.createElement('small');
      title.textContent = label;
      group.append(title);
      for (const r of rows) {
        const line = document.createElement('div');
        line.className = 'card-info-tree-row';
        line.textContent = `${KIND[r.kind || ''] || r.kind || ''} ${r.title || '未命名'}`.trim();
        group.append(line);
      }
      treeBox.append(group);
    });
    if (!count) {
      const empty = document.createElement('small');
      empty.textContent = '暂无关联卡片';
      treeBox.append(empty);
    }
  } catch {
    const err = document.createElement('small');
    err.textContent = '关联树不可用';
    treeBox.append(err);
  }

  // 2. 待办
  const status = st.hold ? '留存判断' : todo.enabled ? '排队中' : '未启用';
  section('待办', grid([
    ['当前状态', status],
    ['待办优先级', todo.priority === null || todo.priority === undefined ? '继承' : String(todo.priority)],
    ['下次推送', fmtTime(todo.dueAt)],
    ['待办算法间隔（天）', todo.intervalDays === null || todo.intervalDays === undefined ? '—' : String(todo.intervalDays)],
    ['已推送次数', todo.reps === null || todo.reps === undefined ? '—' : String(todo.reps)],
    ['上次阅读', fmtTime(todo.lastReadAt)],
  ]));

  // 3. 记忆
  const stage = Number(rev.stage ?? 0);
  section('记忆', grid([
    ['FSRS 模型', cfg.fsrsVersion || '—'],
    ['已学次数', String(st.reps ?? rev.reps ?? 0)],
    ['复习次数', String(rev.reps ?? 0)],
    ['遗忘次数', String(st.lapses ?? rev.lapses ?? 0)],
    ['稳定性（天）', num(rev.stabilityDays)],
    ['难度（1–10）', num(rev.difficultyScore)],
    ['目标记忆率', typeof cfg.desiredRetention === 'number' ? `${Math.round(cfg.desiredRetention * 100)}%` : '—'],
    ['最终排程间隔（天）', rev.intervalDays === null || rev.intervalDays === undefined ? '—' : String(rev.intervalDays)],
    ['FSRS 原始间隔（天）', st.scheduledDays === undefined || st.scheduledDays === null ? '—' : num(st.scheduledDays)],
    ['下次复习', fmtTime(rev.dueAt)],
    ['上次复习', fmtTime(st.lastReviewAt ?? rev.lastReviewAt)],
  ]));
  if (stage === 0 && !rev.enabled) {
    const hint = document.createElement('small');
    hint.textContent = '尚无已学习的记忆状态。';
    host.lastElementChild?.append(hint);
  }

  // 4. 卡片
  const tags = (card.tags || []).map((t) => (t.raw === 'leech' && Number(st.lapses ?? rev.lapses ?? 0) > 0
    ? `leech(${Number(st.lapses ?? rev.lapses)})` : (t.label || t.raw || ''))).filter(Boolean).join('，') || '无';
  section('卡片', grid([
    ['卡片编号', card.id],
    ['卡片类型', KIND[card.kind || info.kind || ''] || '—'],
    ['标签', tags],
    ['创建时间', fmtTime(card.createdAt ?? info.createdAt)],
    ['修改时间', fmtTime(card.updatedAt ?? info.contentUpdatedAt)],
  ]));

  // 5. 历史记录（宿主节点由界面层填充历史表）
  const history = document.createElement('div');
  history.id = 'card-info-history-host';
  history.className = 'info-history-host';
  section('历史记录', history);

  // 6. 遗忘曲线
  const curve = document.createElement('div');
  section('遗忘曲线', curve);
  try {
    await deps.mountMemory(curve, card.id);
  } catch {
    const err = document.createElement('small');
    err.textContent = '记忆预测不可用';
    curve.append(err);
  }

  // 7. 未来预测
  const forecastBox = document.createElement('div');
  section('未来预测', forecastBox);
  try {
    const points = await deps.forecast(card, [30, 90, 180]);
    if (!points.length) {
      const hint = document.createElement('small');
      hint.textContent = '尚无已学习的记忆状态，完成复习后显示预测。';
      forecastBox.append(hint);
    } else {
      forecastBox.append(grid(points.map((p) => [`${p.days} 天后`, `${Math.round(p.probability * 100)}%`])));
      const hint = document.createElement('small');
      hint.textContent = '按当前牌组参数预测，假设期间不再复习。';
      forecastBox.append(hint);
    }
  } catch {
    const err = document.createElement('small');
    err.textContent = '记忆预测不可用';
    forecastBox.append(err);
  }
}
