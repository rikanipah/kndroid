// KASANERI_DESKTOP 指向已构建的桌面副本，LOOP_CP 含 RestoreTransferTest、传输依赖及 Android JSON。
const api = require(process.env.KASANERI_DESKTOP+'/dist/storage-test.cjs')
const fs = require('node:fs')
const {join} = require('node:path')
const {randomUUID,randomBytes,createHash} = require('node:crypto')
const {once} = require('node:events')
const assert = require('node:assert/strict')
const {test} = require('node:test')
test('桌面离线跨两次回溯，安卓分片验证和失败重试',async t=>{
 const root=fs.mkdtempSync(join(require('node:os').tmpdir(),'restore-mobile-'))
 t.after(()=>fs.rmSync(root,{recursive:true,force:true}))
 const dir=join(root,'library'),stage=join(root,'stage')
 fs.mkdirSync(stage)
 const {repository:db}=await api.openLibraryV48(dir,join(root,'backup'),Date.now())
 const bytes=randomBytes(710000),id=createHash('sha256').update(bytes).digest('hex')
 try {
  fs.mkdirSync(join(dir,'assets'),{recursive:true})
  fs.writeFileSync(join(dir,'assets',id),bytes)
  db.registerAsset({id,filename:'test.bin',mime:'application/octet-stream',size:bytes.length,relativePath:id})
  const card=db.create({kind:'topic',title:'合成',content:'![[asset:'+id+']]',parentId:db.ensureDefaultFolder()}).node
  db.query("INSERT INTO reading_log VALUES('event',?,1234,'read','{}','{}',NULL)").run(card.id)
 } finally {db.close()}
 const grant=require('./desktop-grant.cjs')(root)
 const {route}=grant
 const snap=await api.writeSnapshot(dir,join(root,'snap'))
 for(let i=0;i<2;i++)await api.restoreSnapshot(snap,dir,async()=>{},api.distributeRestore(route.sharedId))
 const orphan=join(root,'orphan.sqlite')
 fs.copyFileSync(join(dir,'history.sqlite'),orphan)
 const invalid=new (require('node:sqlite').DatabaseSync)(orphan)
 try {
  assert.equal(invalid.prepare("UPDATE reading_log SET node_id='missing' WHERE event_id='event'").run().changes,1)
  invalid.exec('PRAGMA wal_checkpoint(TRUNCATE)')
 } finally { invalid.close() }
 const offer=JSON.parse(fs.readFileSync(join(dir,'recovery.json')))
 assert.equal(offer.uses,2)
 assert.ok(offer.size>524288)
 const channel=api.createRestoreChannel(()=>dir,async()=>assert.fail(),e=>assert.fail(String(e)))
 const verify=api.createSyncRequestVerifier(':memory:')
 let second=0
 const server=api.createSyncHttpServer({appCategory:'test',
  onError:e=>assert.fail(String(e)),contentSync:true,requirePriorityScale:true,passphrase:()=>'fixture',verify,
  waitForDatabase:async()=>{},getVersion:()=>'test',deviceId:route.targetId,
  sharing:{allow:grant.allow},
  call:async action=>{assert.equal(action,'syncPriorityScale');return {scale:'ascending-v1',generation:offer.generation}},
  readRestore:async(...args)=>{
   const block=await channel.read(...args)
   if(args[3]===524288){
    if(++second===1)return null
    if(second===2){
     const data=Buffer.from(block.bytes,'base64')
     data[0]^=1
     return {...block,bytes:data.toString('base64')}
    }
   }
   return block
  }
 })
 t.after(()=>{server.closeAllConnections();server.close();verify.close()})
 server.listen(0,'127.0.0.1')
 await once(server,'listening')
 const child=require('node:child_process').spawn('java',['-Dfile.encoding=UTF-8','-Dstdout.encoding=UTF-8','-Dstderr.encoding=UTF-8','-cp',process.env.LOOP_CP,
  'com.incremental.reading.RestoreTransferTestKt',stage,'http://127.0.0.1:'+server.address().port,
  route.sharedId,route.deviceId,route.targetId,route.inviteId,offer.generation,id,orphan],{stdio:['pipe','pipe','inherit']})
 const done=once(child,'exit')
 try {
  for await(const line of require('node:readline').createInterface({input:child.stdout})){
   if(line==='revoke'){
    grant.revoke()
    child.stdin.write('revoked\n')
    continue
   }
   const {sql,args,file}=JSON.parse(line)
   const relative=require('node:path').relative(stage,file).split(require('node:path').sep)
   assert.equal(relative.length,2)
   assert.match(relative[0],/^check-[0-9]+$/)
   assert.match(relative[1],/^(library|history)[.]sqlite$/)
   assert.match(sql,/^(SELECT|PRAGMA)/)
   const reader=new (require('node:sqlite').DatabaseSync)(file,{readOnly:true})
   try{
    const stmt=reader.prepare(sql)
    stmt.setReturnArrays(true)
    child.stdin.write(JSON.stringify({rows:stmt.all(...args)})+'\n')
   }finally{reader.close()}
  }
  assert.equal((await done)[0],0)
 }finally{if(child.exitCode===null)child.kill()}
 assert.equal(second,3)
})
