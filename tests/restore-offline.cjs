// 从已落库的合成快照调用安卓离线引擎，核对关联树和先修状态。
const fs = require('node:fs')
const {join} = require('node:path')
const assert = require('node:assert/strict')
module.exports = {verifyOffline,verifyBuried,offlineApi}

async function verifyOffline(mobile,changed=false){
 const raw=mobile.prepare("SELECT value FROM kv_store WHERE key='library_snapshot'").get().value
 const [topic,review,pre,plain,other]=JSON.parse(raw).cards
 const api=offlineApi(raw)
 const tree=async(card,branch)=>Array.from((await api.memoryTree(card.id,branch)).tree.rows)
 if(!changed){
 const related=await tree(topic,'related')
 assert.equal(related.length,5)
 assert.deepEqual(related.filter(r=>r.id===review.id).map(r=>r.role).sort(),['child','parent'])
 assert.equal(related.find(r=>r.id===pre.id).role,'sibling')
 assert.equal(related.find(r=>r.id===plain.id).role,'related')
 assert.deepEqual((await tree(review,'related')).filter(r=>r.id===topic.id).map(r=>r.role).sort(),['child','parent'])
 }
 const dependent=changed?other:review
 const free=changed?review:other
 assert.equal((await tree(dependent,'prerequisite')).find(r=>r.id===pre.id).prerequisiteDirection,'requires')
 assert.equal((await tree(free,'prerequisite')).length,1)
 assert.equal((await tree(pre,'prerequisite')).find(r=>r.id===dependent.id).prerequisiteDirection,'requiredBy')
 const rows=Array.from((await api.deckCards(review.deckId)).cards)
 assert.deepEqual(rows.filter(row=>row.blocked).map(row=>row.id),[dependent.id])
 assert.equal(rows.find(row=>row.id===pre.id).blocked,false)
}

async function verifyBuried(raw,mode){
 const {cards}=JSON.parse(raw)
 for(const [index,kind] of ['待办','复习'].entries()){
  const card=cards[index]
  const buried=mode==='搁置中混合' || mode==='搁置中'+kind
  assert.equal(card.tags.includes('buried'),buried)
  if(!buried)continue
  const until=card.buriedUntil
  assert.ok(Number.isSafeInteger(until) && until>0)
  assert.equal(card.readingBuriedUntil,until)
  const review=kind==='复习'
  const due=review?card.dueAt:card.readingDueAt
  assert.ok(Number.isSafeInteger(due))
  const check=async(source,now,blocked,expected)=>{
   const api=offlineApi(source,()=>assert.fail('查看队列不应保存快照'),now)
   assert.equal((await api.cardDetail(card.id)).card.state.buried,blocked)
   if(review){
    const row=(await api.deckCards(card.deckId)).cards.find(r=>r.id===card.id)
    assert.equal(row.status==='buried',blocked)
    assert.equal(row.dueAt,due)
   }
   const {snapshot}=review?await api.startStudy(null):await api.startTodo(null)
   assert.equal(snapshot.item?.id ?? null,expected)
  }
  await check(raw,until-1,true,null)
  // 未到原排程时间时不应强制出卡。另在副本上延后搁置截止，隔离到期条件。
  const boundary=Math.max(until,due+1)
  if(boundary!==until){
   await check(raw,until,false,due<=until?card.id:null)
   const copy=JSON.parse(raw)
   copy.cards[index].buriedUntil=copy.cards[index].readingBuriedUntil=boundary
   const delayed=JSON.stringify(copy)
   await check(delayed,boundary-1,true,null)
   await check(delayed,boundary,false,card.id)
  }
  await check(raw,boundary,false,card.id)
 }
}

function offlineApi(raw,saveSnapshot,now){
 const window={KasaneriNative:{loadSnapshot:()=>raw,saveSnapshot},fetch(){throw Error('禁止联网')}}
 const file=join(process.env.ANDROID_PROJECT,'app/src/main/assets/mobile/offline-engine.js')
 new (require('node:vm').Script)(fs.readFileSync(file,'utf8')).runInNewContext({
  window,document:{body:{dataset:{}}},Response,URLSearchParams,URL,TextEncoder,TextDecoder,
  Date:now===undefined?Date:class extends Date{static now(){return now}},
  setTimeout,clearTimeout,crypto:globalThis.crypto,structuredClone
 })
 return window.KasaneriOfflineApi
}
