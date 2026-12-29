const assert = require('node:assert/strict')
const {join, relative, sep} = require('node:path')
const {pathToFileURL} = require('node:url')
const {once} = require('node:events')
const {spawn} = require('node:child_process')
const {createInterface} = require('node:readline')
const {DatabaseSync} = require('node:sqlite')
const {chromium} = require(process.env.KASANERI_DESKTOP + '/node_modules/playwright-core')

// 仅使用项目自带页面及离线引擎。同步读取来自 Kotlin 桥，编辑提交后将快照和操作送回同一合成库。
function driver(browser, forward) {
  let page
  const errors = []
  const click = selector => page.locator(selector).click()
  const back = async () => assert.equal(await page.evaluate(() => window.__kasaneriHandleBack()), true)
  async function settings() {
    await click('#btn-drawer')
    await click('#drawer-sync')
    await page.locator('#btn-invitation').waitFor()
  }
  return async function step(name) {
    switch (name) {
      case 'open': {
        if (page) await page.close()
        page = await browser.newPage({viewport: {width: 420, height: 850}, isMobile: true})
        page.setDefaultTimeout(5000)
        page.on('pageerror', e => errors.push(e.message))
        await page.route(/^https?:/, route => route.abort())
        page.on('dialog', forward)
        await page.addInitScript(() => {
          const call = (method, value) => prompt(JSON.stringify({method,value}))
          window.flow = {requests: []}
          window.KasaneriNative = {
            loadSnapshot: () => call('loadSnapshot'), saveSnapshot: value => call('saveSnapshot',value),
            queueOp: op => call('queueOp',op), syncStatus: () => call('syncStatus'),
            syncRun: full => call('syncRun',full), setTheme() {},
            syncInspectForce: () => JSON.stringify({targets: [], conflict: null, history: []}),
          }
          window.KasaneriInvitations = {request: () => flow.requests.push('invite')}
          window.KasaneriRecovery = {request: () => flow.requests.push('restore')}
        })
        const url = pathToFileURL(join(process.env.ANDROID_PROJECT,'app/src/main/assets/mobile/index.html'))
        await page.goto(url.href)
        await page.locator('#btn-drawer').waitFor()
        assert.deepEqual(errors, [])
        break
      }
      case 'settings':
        await settings()
        break
      case 'invite':
        assert.equal(await page.locator('#btn-review-restore').count(), 0)
        await click('#btn-invitation')
        return page.evaluate(() => flow.requests.shift())
      case 'window.__kasaneriInvitationReady?.() === true':
        return String(await page.evaluate(() => window.__kasaneriInvitationReady?.() === true))
      case 'window.__kasaneriRecoveryReady?.() === true':
        return String(await page.evaluate(() => window.__kasaneriRecoveryReady?.() === true))
      case 'window.__kasaneriRefreshSharing?.()':
        await page.evaluate(() => window.__kasaneriRefreshSharing())
        break
      case 'draft':
        await page.locator('#btn-review-restore').waitFor()
        assert.match(await page.locator('#btn-review-restore').textContent(), /前往确认/)
        await click('#btn-sync-back')
        await click('#btn-deck-add')
        await click('[data-plan-ok]')
        await page.locator('#create-title').fill('换库前的草稿')
        await page.locator('#create-content').fill('保留编辑内容')
        await page.locator('#create-answer').fill('原有答案')
        await back()
        await page.locator('#discard-edit').getByText('取消').click()
        assert.equal(await page.locator('#create-content').inputValue(), '保留编辑内容')
        assert.equal(await page.evaluate(() => window.__kasaneriRecoveryReady()), false)
        await click('[data-create-kind]')
        await page.locator('#create-title').waitFor({state:'detached'})
        await settings()
        assert.deepEqual(errors, [])
        break
      case 'restore':
        // 设备请求只提醒：前往确认打开活动库强制同步页，草稿保护仍阻止确认；由「以对端为准」触发原生核对。
        await click('#btn-review-restore')
        await page.locator('.sync-modal-tab.is-active[data-sync-lib-tab="force"]').waitFor()
        assert.equal(await page.evaluate(() => flow.requests.length), 0)
        await page.locator('#btn-review-restore-adv').waitFor()
        await page.locator('#btn-review-restore-adv').click()
        return page.evaluate(() => flow.requests.shift())
      case 'returned':
        await settings()
        assert.equal(await page.locator('#btn-review-restore').count(), 0)
        await click('#btn-sync-now')
        await page.locator('#toast').filter({hasText:'同步完成'}).waitFor()
        await back()
        await click('#btn-zone-switch')
        await click('[data-zone="todo"]')
        await page.getByText('合成', {exact:true}).first().waitFor()
        assert.equal(await page.getByText('换库前的草稿').count(), 0)
        await page.getByText('合成', {exact:true}).first().click()
        await click('[data-todo-bar="view"]')
        await page.locator('#overlay-root').getByText(/重连新文/).first().waitFor()
        await back()
        await back()
        await page.locator('#btn-deck-add').waitFor()
        assert.deepEqual(errors, [])
        break
      default: assert.fail(name)
    }
    return 'ok'
  }
}

module.exports = async ({stage, server, offer, invite}) => {
  const browser = await chromium.launch({executablePath: process.env.KN_CHROME, headless: true})
  let dialog, failure
  const mobile = new DatabaseSync(':memory:')
  const child = spawn('java', ['-Dfile.encoding=UTF-8','-Dstdout.encoding=UTF-8','-Dstderr.encoding=UTF-8',
    '-cp',process.env.LOOP_CP,'com.incremental.reading.FlowKt',stage,
    'http://127.0.0.1:' + server.address().port,offer.generation], {stdio:['pipe','pipe','inherit']})
  // 页面同步调用由 prompt 暂停，等真实 Kotlin 桥及其 SQLite 查询全部返回再继续。
  const ui = driver(browser, box => {
    dialog = box
    child.stdin.write(box.message()+'\n')
  })
  const done = once(child,'exit')
  const timer = setTimeout(() => child.kill(), 65000)
  try {
    for await (const line of createInterface({input: child.stdout})) {
      const {step, reply, sql, args, file, pairingId, listen} = JSON.parse(line)
      if (listen) {
        await invite(pairingId, listen)
        continue
      }
      if (reply !== undefined) {
        assert.equal(dialog.type(),'prompt')
        await dialog.accept(reply)
        continue
      }
      if (step) {
        ui(step).then(result => {
          assert.equal(typeof result,'string',step)
          child.stdin.write(JSON.stringify({result})+'\n')
        }).catch(error => {
          failure = error
          child.kill()
        })
        continue
      }
      if (file) {
        const parts = relative(stage,file).split(sep)
        assert.equal(parts.length,3)
        assert.equal(parts[0],'restore-staging')
        assert.match(parts[1],/^check-[0-9]+$/)
        assert.match(parts[2],/^(library|history)\.sqlite$/)
        assert.match(sql,/^(SELECT|PRAGMA)/)
      }
      const db = file ? new DatabaseSync(file,{readOnly:true}) : mobile
      try {
        const stmt = db.prepare(sql)
        const query = /^(SELECT|PRAGMA)/.test(sql)
        if (query) stmt.setReturnArrays(true)
        const result = query ? {rows:stmt.all(...args)} : stmt.run(...args)
        child.stdin.write(JSON.stringify(result)+'\n')
      } finally {
        if (file) db.close()
      }
    }
    if (failure) throw failure
    assert.equal((await done)[0],0)
  } finally {
    clearTimeout(timer)
    if (child.exitCode === null) child.kill()
    await browser.close()
    mobile.close()
  }
}
