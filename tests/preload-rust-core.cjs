// 安卓离线引擎 VM 单元测试用共享 Rust 核心桥：把桌面编译好的 kasaneri-core .node 包装为与安卓 JNI 逐字一致的 window.KasaneriCore。
'use strict';

const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

let cachedBridge = null;

function resolveNodeAddon() {
  const fileName = `kasaneri-core.${process.platform}-${process.arch}.node`;
  const candidates = [
    process.env.KASANERI_CORE_PATH,
    process.env.KASANERI_DESKTOP && path.join(process.env.KASANERI_DESKTOP, 'native', fileName),
    path.resolve(__dirname, '..', '..', 'kasaneri', 'native', fileName),
  ].filter(Boolean);
  for (const p of candidates) {
    if (fs.existsSync(p)) return require(p);
  }
  throw new Error(`未找到共享 Rust 核心原生模块（${fileName}），请先在主仓运行 node scripts/build-core-rs.mjs --pc`);
}

function envelope(fn) {
  try {
    return JSON.stringify({ ok: true, data: fn() });
  } catch (err) {
    return JSON.stringify({
      ok: false,
      error: { code: 'INTERNAL', message: err instanceof Error ? err.message : String(err) },
    });
  }
}

function createTestKasaneriCore(includeCsvOptimizer = true) {
  if (includeCsvOptimizer && cachedBridge) return cachedBridge;
  const native = resolveNodeAddon();
  const bridge = {
    coreVersion: () => envelope(() => native.coreVersion()),
    domainCallJson: (inputJson) =>
      envelope(() => {
        const req = JSON.parse(inputJson || '{}');
        return JSON.parse(native.domainCallJson(String(req.op || ''), JSON.stringify(req.args ?? {})));
      }),
    fsrs6StepJson: (inputJson) =>
      envelope(() => {
        const req = JSON.parse(inputJson || '{}');
        return native.fsrs6Step(
          req.weights,
          req.memory ?? null,
          req.elapsedDays,
          req.rating,
          req.enableShortTerm !== false,
          req.retrievability ?? null,
        );
      }),
    fsrs6ForwardJson: (inputJson) =>
      envelope(() => {
        const req = JSON.parse(inputJson || '{}');
        return native.fsrs6Forward(
          req.weights,
          req.history,
          req.initialState ?? null,
          req.enableShortTerm !== false,
        );
      }),
    fsrs6ForgettingCurveJson: (inputJson) =>
      envelope(() => {
        const req = JSON.parse(inputJson || '{}');
        return native.fsrs6ForgettingCurve(req.stability, req.elapsedDays, req.w20);
      }),
    fsrs6NextIntervalJson: (inputJson) =>
      envelope(() => {
        const req = JSON.parse(inputJson || '{}');
        return native.fsrs6NextInterval(req.stability, req.desiredRetention, req.w20);
      }),
    computeCmrrJson: (inputJson) =>
      envelope(() => {
        const req = JSON.parse(inputJson || '{}');
        return JSON.parse(
          native.computeCmrrJson(req.weights ?? null, req.maximumInterval ?? null, req.horizonDays ?? null),
        );
      }),
    retentionReportJson: (inputJson) => envelope(() => JSON.parse(native.fsrs6RetentionReportJson(inputJson))),
  };
  if (includeCsvOptimizer) {
    bridge.optimizeFsrs6CsvJson = (inputJson) => envelope(() => JSON.parse(native.fsrs6OptimizeCsvJson(inputJson)));
    cachedBridge = bridge;
  }
  return bridge;
}

function attachCoreToContext(ctx) {
  if (!ctx || typeof ctx !== 'object') return ctx;
  const hasMockWorker = typeof ctx.Worker === 'function';
  const core = createTestKasaneriCore(!hasMockWorker);
  if (!ctx.KasaneriCore) ctx.KasaneriCore = core;
  if (ctx.window && typeof ctx.window === 'object' && !ctx.window.KasaneriCore) {
    ctx.window.KasaneriCore = core;
  }
  if (ctx.globalThis && typeof ctx.globalThis === 'object' && !ctx.globalThis.KasaneriCore) {
    ctx.globalThis.KasaneriCore = core;
  }
  return ctx;
}

if (!globalThis.KasaneriCore) {
  globalThis.KasaneriCore = createTestKasaneriCore(true);
}

const origCreateContext = vm.createContext;
vm.createContext = function patchedCreateContext(contextObject, options) {
  attachCoreToContext(contextObject);
  return origCreateContext.call(this, contextObject, options);
};

const origRunInNewContext = vm.runInNewContext;
vm.runInNewContext = function patchedRunInNewContext(code, contextObject, options) {
  attachCoreToContext(contextObject);
  return origRunInNewContext.call(this, code, contextObject, options);
};

const origScriptRunInNewContext = vm.Script.prototype.runInNewContext;
vm.Script.prototype.runInNewContext = function patchedScriptRunInNewContext(contextObject, options) {
  attachCoreToContext(contextObject);
  return origScriptRunInNewContext.call(this, contextObject, options);
};

const origScriptRunInContext = vm.Script.prototype.runInContext;
vm.Script.prototype.runInContext = function patchedScriptRunInContext(contextifiedObject, options) {
  attachCoreToContext(contextifiedObject);
  return origScriptRunInContext.call(this, contextifiedObject, options);
};

module.exports = { createTestKasaneriCore };
