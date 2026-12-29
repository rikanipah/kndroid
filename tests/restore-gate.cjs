// 仅使用合成临时库。安卓 SQLite 调用由 tests/jvm 适配到当前测试进程的独立库。
const assert = require('node:assert/strict');
const { test } = require('node:test');
const { once } = require('node:events');
const { mkdtempSync, rmSync } = require('node:fs');
const { tmpdir } = require('node:os');
const { join } = require('node:path');
const { Worker } = require('node:worker_threads');
const desktop = process.env.KASANERI_DESKTOP;
const { openLibraryV48, ContentJournal, DatabaseClient, createSyncHttpServer,
  createSyncRequestVerifier } = require(join(desktop,'dist/storage-test.cjs'));

async function fixture(t,mode) {
  const root = mkdtempSync(join(tmpdir(), 'kn-mobile-media-'));
  const libraryDir = join(root, 'library');
  const {repository: db} = await openLibraryV48(libraryDir, join(root, 'backup'), Date.now());
  db.create({kind:'topic', title:'素材', content:'原文', parentId:db.ensureDefaultFolder()});
  new ContentJournal(db).captureDirty();
  if(mode==='restored')db.setSetting('localRestoreGeneration','a'.repeat(64))
  db.close();
  const client = new DatabaseClient(new Worker(join(desktop,'dist/worker.cjs'), {
      workerData:{libraryDir,contentSync:true,expectedSchema:48}
    }),()=>{});
  await client.ready;
  let pings=0
  const calls=[]
  const call = async(action,payload) => {
    calls.push(action)
    const value=await client.request(action,payload)
    if(mode==='during'&&action==='syncPriorityScale'&&++pings>1)return {scale:'ascending-v1',generation:'b'.repeat(64)}
    return value
  }
  const verify = createSyncRequestVerifier(':memory:');
  const secret = 'synthetic-attachment';
  const errors = [],seen=[];
  const server = createSyncHttpServer({appCategory:'test',
    contentSync:true,requirePriorityScale:true,passphrase:()=>secret,verify,
    waitForDatabase:async()=>{},getVersion:()=>'test',deviceId:'desktop',
    onError:e=>errors.push(String(e)),peerSeen:p=>seen.push(p.deviceId),call
  });
  t.after(async()=>{
    server.closeAllConnections();
    await new Promise(resolve=>server.close(resolve));
    await client.close();
    verify.close();
    rmSync(root,{recursive:true,force:true});
    assert.deepEqual(errors,[]);
  });
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  const base = 'http://127.0.0.1:'+server.address().port;
  return {calls,server,base,seen};
}

test('restore barrier',async t=>{
 const a=await fixture(t,'normal'),b=await fixture(t,'restored'),c=await fixture(t,'during')
 const dir=mkdtempSync(join(tmpdir(),'gate-'))
 t.after(()=>rmSync(dir,{recursive:true,force:true}))
 for(const step of ['first','restart','offline','removed','during','normal']){
 if(step==='offline')await new Promise(resolve=>b.server.close(resolve))
 a.calls.length=0
 a.seen.length=0
 const db=new (require('node:sqlite').DatabaseSync)(join(dir,['during','normal'].includes(step)?step:'persistent'))
 const p=require('node:child_process').spawn('java',['-Dfile.encoding=UTF-8','-Dstdout.encoding=UTF-8','-Dstderr.encoding=UTF-8','-cp',process.env.LOOP_CP,'com.incremental.reading.GateKt',dir,a.base,step==='during'?c.base:b.base,step],{stdio:['pipe','pipe','inherit']})
 const done=once(p,'exit')
 for await(const line of require('node:readline').createInterface({input:p.stdout})){
   const {sql,args}=JSON.parse(line),s=db.prepare(sql)
   let result
   if(sql.startsWith('SELECT')){s.setReturnArrays(true);result={rows:s.all(...args)}}
   else result=s.run(...args)
   p.stdin.write(JSON.stringify(result)+'\n')
 }
 const [code]=await done
 db.close()
 assert.equal(code,0)

 if(step==='normal')assert.deepEqual(a.seen,['android-12345678','android-12345678'])
 if(step!=='normal')assert.deepEqual(a.calls.filter(x=>!['syncPriorityScale','syncOpIndex','syncOpsStreamMax'].includes(x)),[])
 if(['during','offline','removed'].includes(step))assert.deepEqual(a.calls,[])
 }
})
