/** 安卓前端与离线引擎共用的统一重名编号规则（优先共享 Rust kn-domain names，无原生桥时确定性回退）。 */

const MAX_SAFE_INDEX = 9007199254740991n;
const U64_MAX = 18446744073709551615n;
// 与 Rust `str::trim` 使用的 Unicode White_Space 字符集一致。
const RUST_SPACE = '\\t\\n\\u000b\\f\\r \\u0085\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000';
const TRIM_RUST_RE = new RegExp(`^[${RUST_SPACE}]+|[${RUST_SPACE}]+$`, 'g');

interface NamingCoreBridge {
  domainCallJson?(inputJson: string): string;
}

interface NamingEnvelope<T> {
  ok?: boolean;
  data?: T;
  error?: { message?: string };
}

function trimRust(text: string): string {
  return text.replace(TRIM_RUST_RE, '');
}

/**
 * 经既有安卓原生桥 `window.KasaneriCore.domainCallJson` 同步调用共享 Rust `uniqueName`。
 * 无原生桥（如未注入桩的 Node 测试）时返回 undefined，由下方确定性回退处理。
 */
function callNativeUniqueName(desired: string, existing: string[], maxLength?: number): string | undefined {
  const bridge =
    typeof globalThis !== 'undefined' ? (globalThis as { KasaneriCore?: NamingCoreBridge }).KasaneriCore : undefined;
  if (!bridge || typeof bridge.domainCallJson !== 'function') return undefined;
  const args: { desired: string; existing: string[]; maxLength?: number } = { desired, existing };
  if (maxLength !== undefined) args.maxLength = maxLength;
  const envelope = JSON.parse(bridge.domainCallJson(JSON.stringify({ op: 'uniqueName', args }))) as NamingEnvelope<string>;
  if (!envelope.ok) throw new Error(envelope.error?.message || 'Rust 核心调用失败：uniqueName');
  return envelope.data as string;
}

/** 按 UTF-16 码元截取前缀，保持代理对完整（对齐 Rust `prefix` 按 char 计数）。 */
function utf16Prefix(text: string, units: number): string {
  if (!Number.isFinite(units)) return text;
  let used = 0;
  let out = '';
  for (const ch of text) {
    if (ch.length > units - used) return out;
    used += ch.length;
    out += ch;
  }
  return out;
}

/** 解析末尾 `(数字)` 后缀：仅接受 ASCII 数字，等价 Rust `strip_suffix(')').and_then(|s| s.rsplit_once('('))`。 */
function splitNumericSuffix(name: string): { base: string; digits: string } | null {
  if (!name.endsWith(')')) return null;
  const inner = name.slice(0, -1);
  const at = inner.lastIndexOf('(');
  if (at < 0) return null;
  const digits = inner.slice(at + 1);
  if (!/^[0-9]+$/.test(digits)) return null;
  return { base: inner.slice(0, at), digits };
}

function nextIndex(digits: string | null): bigint {
  if (digits === null) return 2n;
  const next = BigInt(digits) + 1n;
  return next >= 2n && next <= MAX_SAFE_INDEX ? next : 2n;
}

/** 与 Rust `allocate` 逐条一致：UTF-16 上限截断、末尾空白修剪、数字后缀顺延、空号保留与有限步枚举。 */
function allocateFallback(
  desired: string,
  maxLength: number,
  occupied: number,
  taken: (name: string) => boolean,
): string | null {
  if (maxLength === 0) return null;
  const name = trimRust(utf16Prefix(trimRust(desired), maxLength));
  if (!taken(name)) return name;
  const split = splitNumericSuffix(name);
  const base = split ? split.base : name;
  const start = nextIndex(split ? split.digits : null);
  for (let offset = 0; offset <= occupied; offset += 1) {
    const index = start + BigInt(offset);
    if (index > U64_MAX) return null;
    const suffix = `(${index})`;
    const room = maxLength - suffix.length;
    if (!(room >= 0)) return null;
    const candidate = `${utf16Prefix(base, room)}${suffix}`;
    if (!taken(candidate)) return candidate;
  }
  return null;
}

function uniqueNameFallback(desired: string, existing: string[], maxLength = Number.POSITIVE_INFINITY): string {
  const used = new Set(existing);
  const result = allocateFallback(desired, maxLength, used.size, name => used.has(name));
  if (result === null) throw new Error('无效的输入参数：名称长度不足，无法编号');
  return result;
}

/**
 * 资料库名称判重：按共享 `library_label` 语义忽略大小写冲突并保留输入大小写。
 * 当前安卓预置 `.so` 仅暴露 `uniqueName`，故将输入与占用名折成小写交给共享 Rust 编号，再把结果后缀还原到原大小写主干。
 */
function libraryLabelNative(trimmed: string, existing: string[]): string | undefined {
  const lowerDesired = trimmed.toLowerCase();
  const chosenLower = callNativeUniqueName(
    lowerDesired,
    existing.map(name => name.toLowerCase()),
  );
  if (chosenLower === undefined) return undefined;
  if (chosenLower === lowerDesired) return trimmed;
  const chosen = splitNumericSuffix(chosenLower);
  if (!chosen) return trimmed;
  const original = splitNumericSuffix(trimmed);
  return `${original ? original.base : trimmed}(${chosen.digits})`;
}

function libraryLabelFallback(desired: string, existing: string[]): string {
  const taken = new Set(existing.map(name => name.toLowerCase()));
  const result = allocateFallback(
    desired,
    Number.POSITIVE_INFINITY,
    taken.size,
    name => taken.has(name.toLowerCase()),
  );
  return result ?? trimRust(desired);
}

/**
 * 统一重名规则（`md/对齐/00-总则与术语.md` 第 0.1 节第 10 项）：目标范围内未重名就保留名称；
 * 重名时先占用者保留原名，后操作者从 `(2)` 起取首个可用编号，已有数字后缀则从下一号继续。
 */
export function nextUniqueName(desired: string, existing: Iterable<string>): string {
  const used = [...existing];
  const native = callNativeUniqueName(desired, used);
  return native !== undefined ? native : uniqueNameFallback(desired, used);
}

/**
 * 阅读点重名顺延：与共享 Rust `mobile_points` 一致，按 UTF-16 长度上限截断主干后再拼 `(n)` 后缀。
 */
export function nextUniquePointName(desired: string, existing: Iterable<string>, maxUnits = 120): string {
  const used = [...existing];
  const native = callNativeUniqueName(desired, used, maxUnits);
  return native !== undefined ? native : uniqueNameFallback(desired, used, maxUnits);
}

/**
 * 资料库名称判重：按桌面既有语义忽略大小写冲突，重名从 `(2)` 起顺延并支持已有数字后缀续号。
 * 调用方需传入已排除自身后的全部资料库名称。
 */
export function dedupeLibraryName(desired: string, existing: Iterable<string>): string {
  const used = [...existing];
  const trimmed = trimRust(desired);
  const native = libraryLabelNative(trimmed, used);
  return native !== undefined ? native : libraryLabelFallback(desired, used);
}
