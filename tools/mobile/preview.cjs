// 仅在开发机运行。预览资源和注入脚本不打入 APK。
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { execFileSync } = require('node:child_process');
const { createInterface } = require('node:readline');

const assets = path.resolve(__dirname, '../../app/src/main/assets/mobile');
const qa = 'com.incremental.reading.qa';
const files = new Map([
  ['index.html', 'text/html'], ['styles.css', 'text/css'], ['statistics.css', 'text/css'], ['katex/katex.min.css', 'text/css'],
  ['startup.js', 'text/javascript'], ['offline-engine.js', 'text/javascript'], ['app.js', 'text/javascript'],
]);
for (const name of fs.readdirSync(path.join(assets, 'katex/fonts'))) {
  if (/^KaTeX_[\w-]+\.woff2$/.test(name)) files.set('katex/fonts/' + name, 'font/woff2');
}

function previewClient(usb, revision) {
  if (!usb) {
    const key = location.pathname;
    const seed = {
      decks: [{ id: 'review-deck:default', title: '默认牌组', parentId: null },
        { id: 'review-deck:science', title: '理科', parentId: 'review-deck:default' }],
      folders: [{ id: 'folder:unfiled', title: '学科', parentId: null }, { id: 'sport', title: '体育', parentId: null }],
      systemFolders: [{ id: 'system-folder:default', title: '知识', parentId: null }],
      cards: ['物理', '力学'].map((title, i) => ({
        title, id: 'example-' + i, parentId: i ? 'example-0' : 'folder:unfiled', folderId: 'folder:unfiled',
        systemFolderId: 'system-folder:default', deckId: 'review-deck:science', kind: i ? 'cloze' : 'material',
        enabled: !!i, readingEnabled: !i, content: title, answer: '', revision: 1, tags: [],
        stage: 0, dueAt: 0, buriedUntil: 0, state: {},
      })),
    };
    // 每个预览标签页只操作自己的合成资料库。
    const store = key + ':registry';
    const registry = JSON.parse(sessionStorage.getItem(store)) || {
      activeId: 'default', items: [{ id: 'default', name: '默认资料库', path: '应用存储/databases/library.sqlite' }],
    };
    const snapshotKey = id => id === 'default' ? key : key + ':' + id;
    const save = snapshot => { sessionStorage.setItem(snapshotKey(registry.activeId), snapshot); return true; };
    const list = extra => {
      sessionStorage.setItem(store, JSON.stringify(registry));
      const { activeId, items } = registry;
      return JSON.stringify({ activeId, libraries: items.filter(row => !row.detached).map(row =>
        ({ ...row, active: row.id === activeId })), removed: items.filter(row => row.detached), ...extra });
    };
    const manage = (action, id, value) => {
      const row = registry.items.find(item => item.id === id);
      if (!row && action !== 'create') throw Error('目标资料库不存在。');
      if (action === 'identity') return JSON.stringify({ id });
      if (['move', 'detach', 'delete'].includes(action) && registry.activeId === id) throw Error('请先切换到其他资料库。');
      if (action === 'create' || action === 'move') {
        const folder = action === 'create' ? id : value;
        if (folder.split('/').some(part => !part.trim() || part === '.' || part === '..')) throw Error('资料库路径无效。');
        const path = '应用存储/资料库/' + folder;
        if (registry.items.some(item => path === item.path || path.startsWith(item.path + '/') || item.path.startsWith(path + '/')))
          throw Error('资料库目录重复或相互嵌套。');
        if (action === 'create') {
          const createdId = crypto.randomUUID();
          registry.items.push({ id: createdId, name: value, path });
          return list({ createdId });
        }
        row.path = path;
      } else if (action === 'rename') row.name = value;
      else if (action === 'switch' && !row.detached) registry.activeId = id;
      else if (action === 'attach' || action === 'detach') row.detached = action === 'detach';
      else if (action === 'delete') {
        registry.items.splice(registry.items.indexOf(row), 1);
        sessionStorage.removeItem(snapshotKey(id));
      } else throw Error('无效的资料库操作。');
      return list({ name: row.name });
    };
    const previewSync = new Map();
    const syncView = () => JSON.stringify({ sync: {
      enabled: false, peers: [], port: 38641, deviceName: '本地预览', deviceId: '模拟设备',
      pulled: 0, pushed: 0, conflicts: 0, failures: 0, ...previewSync.get(registry.activeId),
    } });
    const disabled = () => { throw Error('电脑预览仅支持本地合成库'); };
    window.KasaneriNative = {
      listLibraries: () => list(), manageLibrary: manage,
      switchLibrary: id => manage('switch', id), renameLibrary: (id, name) => manage('rename', id, name),
      deleteLibrary: id => manage('delete', id),
      loadSnapshot: () => sessionStorage.getItem(snapshotKey(registry.activeId)) ||
        JSON.stringify(registry.activeId === 'default' ? seed : { ...seed, cards: [] }),
      saveSnapshot: save, commitReading: save, undoReading: save, commitReview: save, undoReview: save,
      syncStatus: syncView, syncRun: disabled,
      syncSaveConfig(json) {
        const { passphrase, ...patch } = JSON.parse(json);
        if (passphrase !== undefined) patch.hasPassphrase = !!passphrase;
        previewSync.set(registry.activeId, { ...previewSync.get(registry.activeId), ...patch });
        return syncView();
      },
    };
  }
  const request = window.fetch.bind(window);
  window.addEventListener('load', () => {
    const button = document.createElement('button');
    button.textContent = '更新预览';
    button.hidden = true;
    button.id = 'preview-update';
    button.style.cssText = 'position:fixed;right:14px;bottom:86px;z-index:9999;background:#1764ce;color:white;border:none;padding:10px 15px;border-radius:20px';
    document.body.appendChild(button);
    button.onclick = () => {
      if (state.busy || state.createSheet || state.cardEdit || state.createPlan || treePicker ||
          document.querySelector('input:focus,textarea:focus,dialog[open]')) {
        showToast('请先保存并退出编辑');
        return;
      }
      location.reload();
    };
    async function check() {
      try {
        const res = await request('./version');
        if (res.ok && await res.text() !== revision) button.hidden = false;
      } catch { /* 拔线时保留当前页面 */ }
      setTimeout(check, 1500);
    }
    if (document.querySelector('#btn-relation-tree svg') && window.KasaneriOfflineApi) request('./ready').catch(() => {});
    check();
  });
}

async function serve(usb = false) {
  const prefix = '/' + crypto.randomBytes(18).toString('hex') + '/';
  let revision = 0;
  let devicePort;
  const server = http.createServer((req, res) => {
    const reject = () => { res.writeHead(404); res.end(); };
    if (req.method !== 'GET' || req.headers.host !== '127.0.0.1:' + (devicePort || server.address().port) ||
        !req.url.startsWith(prefix)) return reject();
    const file = req.url.slice(prefix.length);
    const send = (mime, content) => {
      res.writeHead(200, {
        'Content-Type': mime + '; charset=utf-8', 'Cache-Control': 'no-store',
        'X-Content-Type-Options': 'nosniff', 'Referrer-Policy': 'no-referrer',
        'Content-Security-Policy': "default-src 'none'; script-src 'self'; script-src-attr 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
      });
      res.end(content);
    };
    if (file === 'ready') { console.log('预览已加载，关系树图标及离线引擎已就绪'); return send('text/plain', 'ok'); }
    if (file === 'version') return send('text/plain', String(revision));
    if (file === 'preview.js') return send('text/javascript', '(' + previewClient + ')(' + usb + ',"' + revision + '");');
    if (!files.has(file)) return reject();
    try {
      let data = fs.readFileSync(path.join(assets, file));
      if (file === 'index.html') data = data.toString().replace('</head>', '<link rel="icon" href="data:,"></head>').replace('<script src="./startup.js">',
        '<script src="./preview.js"></script><script src="./startup.js">');
      send(files.get(file), data);
    } catch { reject(); }
  });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  const port = server.address().port;
  return { port, prefix, setDevicePort(value) { devicePort = value; }, url: 'http://127.0.0.1:' + port + prefix + 'index.html',
    refresh: () => ++revision, close() { server.close(); server.closeAllConnections(); } };
}

function attach(serial, host) {
  const adb = process.env.ANDROID_HOME ? path.join(process.env.ANDROID_HOME, 'platform-tools', 'adb.exe')
    : path.join(process.env.LOCALAPPDATA, 'Android/Sdk/platform-tools/adb.exe');
  const run = (...args) => execFileSync(adb, ['-s', serial, ...args], { encoding: 'utf8', timeout: 15000 }).trim();
  const installed = run('shell', 'pm', 'path', qa);
  if (!/^package:\/data\/app\/[\w=~/-]+\/com\.incremental\.reading\.qa-[\w=-]+\/base\.apk$/.test(installed))
    throw Error('未找到独立 QA178');
  const digest = run('shell', 'sha256sum', installed.slice(8)).split(/\s+/)[0];
  if (digest !== '968944479dfb1356e2fd152eca42f96d887f35775dd11d1910bb302a053dc214')
    throw Error('请核对测试包版本后再启用 USB 预览');
  const remote = 'tcp:' + host.port;
  const port = run('reverse', '--no-rebind', 'tcp:0', remote);
  if (!/^\d+$/.test(port)) throw Error('设备未返回预览端口');
  const local = 'tcp:' + port;
  const detach = () => {
    if (run('reverse', '--list').split(/\r?\n/).some(line => line.trim().endsWith(' ' + local + ' ' + remote)))
      run('reverse', '--remove', local);
  };
  try {
    host.setDevicePort(port);
    const url = 'http://127.0.0.1:' + port + host.prefix + 'index.html';
    const result = run('shell', 'am', 'start', '-W', '-n', qa + '/com.incremental.reading.MainActivity', '-e', 'debugUrl', url);
    if (!result.includes('Status: ok')) throw Error('无法打开 QA178');
    console.log('QA178 预览端口', port);
    return detach;
  } catch (err) { detach(); throw err; }
}

async function main(args) {
  if (args.length && !(args.length === 2 && args[0] === '--usb' && /^[a-zA-Z0-9_-]+$/.test(args[1])))
    throw Error('用法 node tools/mobile/preview.cjs [--usb 设备序列号]');
  const host = await serve(!!args.length);
  let detach;
  try {
    if (args.length) detach = attach(args[1], host);
    else console.log(host.url);
    console.log('回车提示更新，输入 q 退出。');
    const input = createInterface({ input: process.stdin });
    const stop = () => input.close();
    process.once('SIGINT', stop);
    process.once('SIGTERM', stop);
    for await (const line of input) {
      if (line.trim() === 'q') { input.close(); break; }
      console.log('已通知页面更新', host.refresh());
    }
  } finally { process.stdin.pause(); host.close(); detach?.(); }
}

module.exports = { serve };
if (require.main === module) main(process.argv.slice(2)).catch(err => { console.error(err.message); process.exitCode = 1; });
