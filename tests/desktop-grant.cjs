// 仅在合成库目录登记设备。桌面的授权逻辑和持久化格式直接使用当前桌面源码。
const assert = require('node:assert/strict')
const fs = require('node:fs')
const {randomUUID} = require('node:crypto')
const root = process.env.KASANERI_DESKTOP
const es = require(root+'/node_modules/esbuild')
const previous = require.extensions['.ts']
let createShareBook,createDeviceBook,canTransfer,receiveShare,verifyDevice,syncPeerPost,signedSyncHeaders
try {
 require.extensions['.ts'] = (mod,path)=>mod._compile(es.transformSync(fs.readFileSync(path,'utf8'),{loader:'ts',format:'cjs'}).code,path)
 ;({createShareBook}=require(root+'/src/sync/runtime/share-book.ts'))
 ;({signedSyncHeaders}=require(root+'/src/sync/auth-transport/request-auth.ts'))
 ;({syncPeerPost}=require(root+'/src/sync/auth-transport'))
 require(root+'/src/sync/auth-transport').configureSyncCategory('test')
 ;({createDeviceBook,verifyDevice}=require(root+'/src/sync/runtime/device-pairing.ts'))
 ;({canTransfer,receiveShare}=require(root+'/src/sync/runtime/library-sharing.ts'))
} finally {
 if(previous)require.extensions['.ts']=previous
 else delete require.extensions['.ts']
}

module.exports = (dir,mobile=false,ids={})=>{
 const {deviceId=randomUUID(),targetId=randomUUID(),sharedId=randomUUID()}=ids
 const state={deviceId:targetId,sharedId,config:{enabled:true},passphrase:'fixture',deps:{sharing:{}},
  peerBackoff:new Map(),status:{}}
 function reopen(){
  state.devices=createDeviceBook(dir,targetId)
  state.shares=createShareBook(dir,targetId)
 }
 reopen()
 const address='127.0.0.1:38641'
 const device={deviceId,name:'合成安卓',paused:false,addresses:[address],lastAddress:address,verifiedAt:Date.now()}
 state.devices.replace([device])
 const name='合成共享库'
 const {inviteId}=state.shares.invite(sharedId,deviceId,name)
 const route={sharedId,deviceId,targetId,inviteId}
 const allow=r=>canTransfer(state,r)
 assert.equal(allow(route),false)
 if(!mobile)receiveShare(state,{...route,name,status:'accepted'})
 reopen()
 assert.equal(allow(route),!mobile)
 assert.equal(allow(),false)
 state.devices.replace([{...device,paused:true}])
 assert.equal(allow(route),false)
 state.devices.replace([device])
 let attempts=0
 return {route,allow,async send(port){
  const peer='127.0.0.1:'+port
  const signal=AbortSignal.timeout(12000)
  const path='/sync/health'
  const body=JSON.stringify({challenge:randomUUID()})
  const headers=signedSyncHeaders('fixture','POST',path,body)
  const probe=async h=>{
   const result=await fetch('http://'+peer+path,{method:'POST',headers:{...h,'x-kasaneri-category':'test'},body,signal,redirect:'error'})
   await result.text()
   return result.status
  }
  assert.equal(await probe(signedSyncHeaders('fixture','POST',path,body,Date.now()-600000)),403)
  assert.equal(await probe(headers),200)
  assert.equal(await probe(headers),403)
  await verifyDevice(peer,deviceId,'fixture',signal)
  const message={inviteId,sharedId,name,status:'pending',deviceId:targetId,targetId:deviceId}
  const ack=await syncPeerPost(peer,'fixture')('/sync/share',message,signal)
  assert.deepEqual(ack,{inviteId,status:'pending'})
  assert.equal(allow(route),false)
 },receive(message){
  assert.deepEqual(message,{...route,name,status:'accepted'})
  const ack=receiveShare(state,message)
  reopen()
  assert.equal(allow(route),true)
  // 模拟桌面已接受但手机收到不匹配的回执，第二次同一签名通道投递才确认。
  return ++attempts===1?{...ack,inviteId:randomUUID()}:ack
 },confirmed(){assert.equal(attempts,2)},revoke(){
  receiveShare(state,{...route,name,status:'revoked'})
  reopen()
  assert.equal(allow(route),false)
  assert.equal(allow(),false)
  assert.equal(receiveShare(state,{...route,name,status:'accepted'}).status,'revoked')
  assert.equal(allow(route),false)
 }}
}
