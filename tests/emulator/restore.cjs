const {spawn,execFileSync}=require('node:child_process')
const {randomUUID}=require('node:crypto')
const {once}=require('node:events')
const assert=require('node:assert/strict')

const adb=process.env.KN_TEST_ADB
const base=process.env.KN_RESTORE_EMULATOR
assert.match(base,/^\/data\/local\/tmp\/kn229-[a-f0-9]{32}$/)
assert.match(process.env.ANDROID_SERIAL,/^emulator-[0-9]+$/)
assert.equal(execFileSync(adb,['shell','getprop','ro.kernel.qemu'],{encoding:'utf8'}).trim(),'1')

exports.run=async ({route,server,mode,gap,offer,id,expectedDue,send,register})=>{
 const dir=base+'/r'+randomUUID().replaceAll('-','')
 for(const phase of gap?['install']:['install','retry','restart']){
  const params=[dir,'http://10.0.2.2:'+server.address().port,route.sharedId,route.deviceId||'new',route.targetId,
   route.inviteId||'new',offer.generation,id,phase,mode,String(expectedDue)]
  for(const value of params)assert.match(value,/^[a-zA-Z0-9.:/\u4e00-\u9fff-]+$/)
  const cmd='CLASSPATH='+base+'/device.zip app_process /system/bin com.incremental.reading.InstallKt '+params.join(' ')
  const child=spawn(adb,['shell','-T',cmd],{stdio:['pipe','pipe','inherit'],timeout:120000})
  const done=once(child,'exit')
  try{
   for await(const line of require('node:readline').createInterface({input:child.stdout})){
    const {pairingId,before,after,listen}=JSON.parse(line)
    if(listen){
     assert.ok(Number.isInteger(listen)&&listen>0&&listen<=65535)
     const port=execFileSync(adb,['forward','tcp:0','tcp:'+listen],{encoding:'utf8'}).trim()
     assert.match(port,/^[0-9]+$/)
     try{await send(port)}finally{execFileSync(adb,['forward','--remove','tcp:'+port])}
     continue
    }
    assert.equal(phase,'install')
    assert.match(pairingId,/^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/)
    assert.deepEqual(after,before.deviceId===pairingId?before:{...before,pairingId})
    child.stdin.write(register(pairingId)+'\n')
   }
   assert.equal((await done)[0],!gap && phase==='install'?137:0,phase)
  }finally{if(child.exitCode===null)child.kill()}
 }
}
