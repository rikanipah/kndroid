// 合成回环联测。KASANERI_DESKTOP 指向桌面仓，ANDROID_PROJECT 指向安卓仓，LOOP_CP 为 JVM 测试类路径。
// 用 kotlinc 将 SyncClient、ContentChecks、TodoStartChecks、SyncChecks、SyncProtocol、ReviewReplay、ReviewChanges、ReviewChangesTest、ReadingChanges、ReadingChangesTest、Loop 和
// SyncProtocolTest 一起编译，编译和运行均需 Android JSON 的 JVM 实现及 Kotlin 标准库。
// 只监听本机随机端口，使用内存数据库验签。事件存储和版本匹配场景由测试替身提供。
const assert = require('node:assert/strict')
const fs = require('node:fs')
const { spawn } = require('node:child_process')
const { once } = require('node:events')
const root = process.env.KASANERI_DESKTOP
const es = require(root + '/node_modules/esbuild')
require.extensions['.ts'] = (mod, path) => mod._compile(es.transformSync(fs.readFileSync(path, 'utf8'), {loader:'ts',format:'cjs'}).code,path)
const {createSyncHttpServer} = require(root+'/src/sync/auth-transport/server.ts')
const {createSyncRequestVerifier} = require(root+'/src/sync/auth-transport/request-auth.ts')
const {makeContentVersion} = require(root+'/src/sync/content-sync/content-versions.ts')
const desktop = require(root+'/package.json').version
const phone = fs.readFileSync(process.env.ANDROID_PROJECT+'/app/build.gradle.kts','utf8').match(/versionName\s*=\s*"([^"]+)"/)[1]
const content = makeContentVersion('c',[],{kind:'cloze',parentId:'f',sourceId:null,title:'中文/😀',content:'正文',answer:'答',position:1,priority:5,priorityScale:'ascending-v1',anchor:null,todoStart:{due:1700000000000,origin:{read:1.25,later:2,sort:4,paused:false,pending:3}}})
async function run(mode, version, scale) {
  const verify = createSyncRequestVerifier(':memory:')
  const events = new Map(), actions = [], errors = []
  const history = mode==='undo' ? require('./review-undo.json') : require('./reading-undo.json')[mode]
  let round = 0
  const server = createSyncHttpServer({
    appCategory: 'test',
    contentSync:true, requirePriorityScale:true, verify, passphrase:()=> '合成/口令',
    getVersion:()=>version, deviceId:'test-desktop', waitForDatabase:async()=>{},
    onError:e=>errors.push(e), call:async (action,input)=>{
      actions.push(action)
      switch(action){
        case 'syncPriorityScale':return scale
        case 'syncOpIndex':return null
        case 'syncContentList':return {ids:[content.id],nextAfter:null}
        case 'syncContentRead':assert.deepEqual(input.ids,[content.id]);return [content]
        case 'syncApplyOps': {
          const op = input.ops[0]
          const applied = events.has(op.id) ? 0 : 1
          if(applied) events.set(op.id,{action:null,...op})
          if(mode==='interrupted' && applied) throw Error('synthetic lost receipt')
          return {applied,skipped:1-applied,deferred:0,conflicts:[]}
        }
        case 'syncIdsAll':
          assert.deepEqual(input,{studyChanges:1,eventReceipts:1,discardReceipts:1})
          if(history) {
            for(const op of (++round===1 ? history.graded : history.undone)) events.set(op.id,op)
          }
          return {ids:[...events.keys()],retiredIds:[]}
        case 'syncOps':return input.ids.map(id=>mode==='changed'?{...events.get(id),undoneAt:Date.now()}:events.get(id))
        default:throw Error(action)
      }
    }
  })
  server.listen(0,'127.0.0.1')
  await once(server,'listening')
  try {
    const proc=spawn('java',['-cp',process.env.LOOP_CP,'com.incremental.reading.LoopKt','http://127.0.0.1:'+server.address().port,phone,mode],{stdio:'inherit'})
    const [status]=await once(proc,'exit')
    assert.deepEqual(errors.map(e=>e.message),mode==='interrupted'?['synthetic lost receipt']:[])
    assert.equal(status,0)
    if(mode==='restored') assert.deepEqual(actions,['syncPriorityScale'])
    else if(mode==='blocked') assert.deepEqual(actions,version===phone?['syncPriorityScale']:[])
    else if(history) {
      assert.equal(round,mode==='undo'?5:4)
      assert.equal(actions.filter(a=>a==='syncOps').length,mode==='undo'?6:4)
      assert.ok(!actions.includes('syncApplyOps'))
    }
    else {assert.equal(events.size,1);assert.equal(actions.filter(a=>a==='syncApplyOps').length,1)}
    console.log({mode,version,scale,workerCalls:actions.length,events:events.size})
  } finally {server.close();verify.close()}
}
;(async()=>{
 if(desktop!==phone) await run('blocked',desktop,'ascending-v1')
 await run('blocked',phone,'legacy-v1')
 await run('restored',phone,{scale:'ascending-v1',generation:'a'.repeat(64)})
 await run('same',phone,'ascending-v1')
 await run('interrupted',phone,'ascending-v1')
 await run('changed',phone,'ascending-v1')
 for(const condition of ['undo','read','later']) await run(condition,phone,'ascending-v1')
})().catch(e=>{ console.error(e);process.exitCode=1 })

