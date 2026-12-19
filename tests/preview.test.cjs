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
  assert.ok(html.indexOf('preview.js') < html.indexOf('offline-engine.js'));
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