const { test } = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const { serve } = require('../tools/mobile/preview.cjs');

test('电脑预览仅提供本次页面和白名单资源，更新后版本号变化', async t => {
  const host = await serve();
  t.after(() => host.close());
  const get = file => fetch(new URL(file, host.url));
  const html = await (await get('index.html')).text();
  assert.ok(html.includes('preview.js'));
  assert.ok(html.indexOf('preview.js') < html.indexOf('startup.js'));
  assert.ok(html.indexOf('startup.js') < html.indexOf('offline-engine.js'));
  assert.equal((await get('startup.js')).status, 200);
  assert.equal((await get('app.js')).headers.get('cache-control'), 'no-store');
  for (const file of ['/', 'README.md', '../../tools/mobile/README.md', 'unknown', 'app.js?x']) {
    assert.equal((await get(file)).status, 404);
  }
  assert.equal(await (await get('version')).text(), '0');
  host.refresh();
  assert.equal(await (await get('version')).text(), '1');
});

test('USB 分配不同设备端口后只接受设备侧地址', async t => {
  const host = await serve(true);
  t.after(() => host.close());
  const device = host.port === 38785 ? 38786 : 38785;
  host.setDevicePort(device);
  assert.equal((await fetch(host.url)).status, 404);
  const status = await new Promise((resolve, reject) => {
    http.get(host.url, { headers: { Host: '127.0.0.1:' + device } }, res => {
      res.resume();
      resolve(res.statusCode);
    }).on('error', reject);
  });
  assert.equal(status, 200);
});
test('电脑预览的资料库名称、路径、内容和移除登记相互独立', async t => {
  const host = await serve();
  t.after(() => host.close());
  const script = await (await fetch(new URL('preview.js', host.url))).text();
  const entries = new Map();
  const context = {
    window: { fetch, addEventListener() {} }, crypto: require('node:crypto'),
    location: new URL(host.url),
    sessionStorage: {
      getItem: key => entries.get(key) ?? null,
      setItem: (key, value) => entries.set(key, value),
      removeItem: key => entries.delete(key),
    },
  };
  const run = () => {
    require('node:vm').runInNewContext(script, context);
    return context.window.KasaneriNative;
  };
  const bridge = run();
  const original = bridge.loadSnapshot();
  const folder = '学习资料/日本語 ノート';
  const create = path => JSON.parse(bridge.manageLibrary('create', path, '数学 / 复习')).createdId;
  const id = create(folder);
  for (const path of [folder, '学习资料', folder + '/子目录', '../其他']) assert.throws(() => create(path));
  const active = JSON.parse(bridge.switchLibrary(id)).libraries.find(row => row.active);
  assert.equal(active.path, '应用存储/资料库/' + folder);
  assert.equal(active.name, '数学 / 复习');
  assert.equal(JSON.parse(bridge.loadSnapshot()).cards.length, 0);
  bridge.syncSaveConfig(JSON.stringify({ deviceName: '测试平板', passphrase: 'synthetic' }));
  assert.equal(JSON.parse(bridge.syncStatus()).sync.deviceName, '测试平板');
  assert.ok(!bridge.syncStatus().includes('synthetic'));
  assert.throws(() => bridge.syncRun());
  bridge.saveSnapshot('{"cards":[]}');
  assert.throws(() => bridge.deleteLibrary(id));
  assert.throws(() => bridge.manageLibrary('detach', id));
  bridge.renameLibrary(id, '微积分');
  bridge.switchLibrary('default');
  assert.equal(bridge.loadSnapshot(), original);
  assert.equal(JSON.parse(bridge.syncStatus()).sync.deviceName, '本地预览');
  bridge.manageLibrary('detach', id);
  assert.throws(() => create(folder));
  const reopened = run();
  assert.equal(JSON.parse(reopened.listLibraries()).removed[0].path, active.path);
  reopened.manageLibrary('attach', id);
  reopened.manageLibrary('move', id, '迁移后');
  assert.equal(JSON.parse(reopened.switchLibrary(id)).name, '微积分');
  assert.equal(reopened.loadSnapshot(), '{"cards":[]}');
});

test('安卓首帧在预览框、数据库和离线引擎之前使用全屏及已保存的主题', () => {
  const read = file => require('node:fs').readFileSync(require('node:path').join(__dirname, '../app/src/main/assets/mobile', file), 'utf8');
  const html = read('index.html');
  assert.match(html, /<body [^>]*data-frame="full"[^>]*data-env="android"/);
  assert.ok(html.indexOf('startup.js') < html.indexOf('class="dev-bar"'));
  for (const [stored, expected] of [['{"theme":"dark"}','dark'], ['{"theme":"light"}','light'],
    ['{"theme":"system"}','light'], ['{"theme":"other"}','dark'], ['invalid','dark'], [null,'dark']]) {
    const dataset = { env: 'android', frame: 'full', theme: 'light' };
    require('node:vm').runInNewContext(read('startup.js'), {
      document: { body: { dataset } }, window: { KasaneriNative: {}, KasaneriAppearance: {isLight:()=>true} }, location: { protocol: 'file:' },
      localStorage: { getItem: key => key === 'kn.localPrefs.v1' ? stored : null },
    });
    assert.deepEqual(dataset, { env: 'android', frame: 'full', theme: expected });
  }
});
