// KASANERI_DESKTOP 指向已构建的桌面副本，LOOP_CP 含 Install、传输依赖及 Android JSON。
const api = require(process.env.KASANERI_DESKTOP+'/dist/storage-test.cjs')
const fs = require('node:fs')
const {join} = require('node:path')
const {randomUUID,randomBytes,createHash} = require('node:crypto')
const {once} = require('node:events')
const assert = require('node:assert/strict')
const {test} = require('node:test')
const {verifyOffline,offlineApi} = require('./restore-offline.cjs')
async function stackedReviews(service, regrade, retainFirst) {
 const wait = () => new Promise(resolve => setTimeout(resolve, 8))
 const grade = (snap,rating) => service.grade({sessionId:snap.sessionId,token:snap.item.token,revision:snap.item.revision,rating})
 const mixed = process.env.KN_TEST_MIXED_FSRS === '1'
 const next = grade(service.start(),3)
 await wait()
 if(mixed){
  const config=service.config()
  await service.saveConfig({...config,settings:{...config.settings,fsrsVersion:'FSRS-7',fsrsWeights:[]}})
 }
 grade(next,4)
 await wait()
 let restored = service.undo()
 if(!retainFirst){
  await wait()
  restored = service.undo()
 }
 if(regrade){
  await wait()
  grade(restored,4)
 }
 service.stop('review')
}

function history(db, node){
 const rows=db.query('SELECT event_id,rating,reviewed_at,undone_at FROM review_log WHERE node_id=? ORDER BY reviewed_at').all(node)
 const state=JSON.parse(db.query('SELECT state FROM review_cards WHERE node_id=?').get(node).state)
 return {rows:rows.map(row=>({...row})),state}
}

function checkHistory(mobile,expected){
 const rows=mobile.prepare('SELECT event_id,rating,reviewed_at,undone_at FROM review_log ORDER BY reviewed_at').all()
 assert.deepEqual(rows.map(row=>({...row})),expected.rows)
 const snapshot=JSON.parse(mobile.prepare("SELECT value FROM kv_store WHERE key='library_snapshot'").get().value)
 const card=snapshot.cards.find(item=>item.id===expected.state.cardId)
 assert.deepEqual(card.state,expected.state)
 assert.equal(card.dueAt,Date.parse(expected.state.dueAt))
 assert.deepEqual(snapshot.logs.map(log=>log.eventId),expected.rows.map(row=>row.event_id))
}

const cases = [...require('./restore-cases.cjs')]
if(process.env.KN_DIALOG_FLOW==='1') cases.push({
 mode:'普通读完', name:'共享邀请、编辑草稿、换库确认与返回页面联测', interaction:true
})
for (const {mode, name, gap, hierarchy, interaction} of cases) test(name, async t => {
 const retainFirst=mode.startsWith('复习保留首评')
 const priorGrades=mode.startsWith('复习跨快照撤销')
 const trash=mode.startsWith('回收站')
 const named=mode.includes('具名附件')
 const stacked=priorGrades || retainFirst || mode.startsWith('复习逐层撤销')
 const reconnect=priorGrades || (stacked && mode.endsWith('重连'))
 const stopped=mode==='复习撤销后停留' || (reconnect && !priorGrades)
 let initialHistory, finalHistory
 const tags=mode.startsWith('手动标签'),status=mode.startsWith('状态标签')
 const leech=mode.startsWith('手动标签难记')
 const moved=mode==='复习后移组' || (tags && mode.endsWith('与移组'))
 const tree=mode==='牌组层级重排'
 let expectedDecks,group,newDeck
 const removed=mode==='重连删除牌组'
 const revived=mode==='已删牌组撤销'
 let removal
 const compact=mode==='牌组历史清理'
 const pruned=mode==='关联历史清理'
 let retiredIds,activeMemory
 const settingsOnly=mode==='全局学习设置单独重连'
 const globalStudy=mode.startsWith('全局学习设置')
 const legacySettings=mode.startsWith('全局学习设置旧字段')
 const initial=mode==='牌组排程首次' || mode==='全局学习设置首次' || mode==='全局学习设置旧字段首次具名附件'
 const resetBefore=mode==='牌组排程取消覆盖'
 const config=globalStudy || resetBefore || initial || mode==='牌组排程继承'
 let beforeConfig,afterConfig
 const custom=config || (gap && !hierarchy && !trash) || compact || removed || revived || tree || moved || mode==='嵌套牌组'
 let parent,leaf,reviewId,preId,plainId,expectedLinks,expectedPre,otherId
 const ignored=mode.startsWith('先修旧忽略')
 const linked=ignored || pruned || mode==='双向关联与先修'
 const burial=mode.startsWith('搁置解除')
 const grouped=mode.startsWith('批量留存')
 const held=grouped || mode.startsWith('留存解除')
 const activeHold=mode.startsWith('留存中')
 const holdTopic=activeHold && mode!=='留存中复习' && mode!=='留存中部分退出'
 const rollover=mode==='搁置到期清理'
 const activeBurial=rollover || mode.startsWith('搁置中')
 const beforeStudy=mode==='学习前搁置解除'
 const repeated=mode==='学习与撤销多次搁置解除'
 const betweenStudy=repeated || mode==='学习间搁置解除'
 let firstReviewAt
 const automatic=mode.startsWith('自动难记')
 const again=mode==='自动难记再次触发'
 const continued=again || mode==='自动难记标注后复习'
 const resumed=mode==='自动难记暂停后读完'
 let resumedReading
 const suspended=automatic && mode.includes('暂停')
 const undone=automatic && mode.endsWith('撤销')
 const converted=mode.startsWith('留存改型')
 const oldReview=converted && mode.includes('复习转')
 const released=converted && mode.endsWith('退出')
 let conversion
 const review=converted || automatic || beforeStudy || betweenStudy || activeBurial || activeHold || held || burial || stacked || linked || custom || stopped || mode==='混合复习'
 const addOnly=mode==='体系新增提取卡默认'
 let fixture,afterTree
 const undo=!hierarchy && !review && !trash && mode!=='普通读完'
 const root=fs.mkdtempSync(join(require('node:os').tmpdir(),'probe-'))

 const dir=join(root,'library'),stage=join(root,'stage')
 fs.mkdirSync(stage)
 const {repository:db}=await api.openLibraryV48(dir,join(root,'backup'),Date.now())
 let trashedId
 let nodeId,expectedDue=0,originalDue
 const bytes=randomBytes(710000),id=createHash('sha256').update(bytes).digest('hex')
 const token='![[asset:'+id+']]'
 const labeled='![[asset:'+id+'|ir-name='+encodeURIComponent("测 试+!~'()%.pdf")+']]'
 const content=named?'例😀'+labeled+' '+token:token
 const answer=named?labeled:''
 try {
  fs.mkdirSync(join(dir,'assets'),{recursive:true})
  fs.writeFileSync(join(dir,'assets',id),bytes)
  db.registerAsset({id,filename:'test.bin',mime:'application/octet-stream',size:bytes.length,relativePath:id})
  const card=db.create({kind:'topic',title:'合成',content,answer,parentId:hierarchy?.home?.(db,mode) ?? db.ensureDefaultFolder()}).node
  nodeId=card.id
  let service=await api.StudyService.create(db)
  service.register(card.id)
  if(trash){
   db.remove(card.id)
   db.trashRestore(card.id)
   if(mode==='回收站时间异常')db.query('UPDATE trash SET restored_at=deleted_at-1 WHERE node_id=?').run(card.id)
   if(mode==='回收站卡片错位')db.query("UPDATE trash SET title='不同标题' WHERE node_id=?").run(card.id)
   if(mode.startsWith('回收站未还原') || mode==='回收站缺少排程'){
    const data=randomBytes(3200),asset=createHash('sha256').update(data).digest('hex')
    fs.writeFileSync(join(dir,'assets',asset),data)
    db.registerAsset({id:asset,filename:'trash.bin',mime:'application/octet-stream',size:data.length,relativePath:asset})
    const folder=mode.includes('子树')?db.create({kind:'folder',title:'已删目录'}).node.id:null
    const inner=mode.includes('单独目录')?db.create({kind:'folder',title:'恢复内层',parentId:folder}).node.id:null
    const kind=mode.includes('复习')?'cloze':mode.includes('提取')?'material':'topic'
    const other=db.create({kind,title:'仍在回收站',content:'原文😀![[asset:'+asset+']]',answer:'保留答案',parentId:inner??folder??card.parentId}).node
    trashedId=mode.includes('子树单独')?(inner??other.id):folder??other.id
    const journal=new api.ContentJournal(db)
    if(mode!=='回收站未还原')service.register(other.id)
    if(mode.endsWith('重连还原') || folder)journal.captureDirty()
    if(mode.includes('已读') || kind==='cloze'){
     service.invalidate()
     const review=kind==='cloze'
     if(review)service.setEnabled(other.id,true)
     await new Promise(resolve=>setTimeout(resolve,8))
     if(!review)service.start(other.parentId,'reading')
     const next=review?service.start():service.focus(other.id,'reading')
     assert.equal(next.item.id,other.id)
     service.grade({sessionId:next.sessionId,token:next.item.token,revision:next.item.revision,...(review?{rating:3}:{action:'read'})})
     service.stop(review?'review':'reading')
    }
    db.remove(folder??other.id)
    journal.captureDirty()
    assert.ok(journal.acknowledge('synthetic',journal.indexId(),db.getSetting('syncContentSequence')))
    if(mode==='回收站缺少排程')db.query('DELETE FROM sync_content_deleted_schedule WHERE node_id=?').run(other.id)
   }
   service.invalidate()
  }
  const separate=()=>new Promise(resolve=>setTimeout(resolve,6))
  async function toggleBurial(id){
   await separate()
   const change=service.bury(id)
   await separate()
   const cleared=service.unbury(id)
   assert.deepEqual(change.after,cleared.before)
   assert.deepEqual(change.before,cleared.after)
   await separate()
  }
  if(beforeStudy || repeated)await toggleBurial(card.id)
  if(tags)require('./manual-tags.cjs').seed(service,db,card.id,false)
  service.start(card.parentId,'reading')
  const snap=service.focus(card.id,'reading')
  service.grade({sessionId:snap.sessionId,token:snap.item.token,revision:snap.item.revision,action:'read'})
  if(betweenStudy){
   const event=db.query("SELECT event_id FROM study_operations WHERE kind='reading' AND node_id=?").get(card.id)
   await toggleBurial(card.id)
   let next=service.undo(event.event_id)
   if(repeated){
    service.stop('reading')
    await toggleBurial(card.id)
    service.start(card.parentId,'reading')
    next=service.focus(card.id,'reading')
   }
   await separate()
   service.grade({sessionId:next.sessionId,token:next.item.token,revision:next.item.revision,action:'read'})
  }else if(mode==='撤销后停留')service.undo()
  else if(undo)for(const action of ['later','read']){
   const next=service.undo()
   await new Promise(resolve=>setTimeout(resolve,5))
   service.grade({sessionId:next.sessionId,token:next.item.token,revision:next.item.revision,action})
  }
  service.stop('reading')
  if(leech)service.setCardTag(card.id,'leech',true)
  if (hierarchy) fixture = await hierarchy.prepare(db, service, card, mode)
  if(review){
   const rev=db.create({kind:'cloze',title:'测验',content:'提问',answer:'回答',parentId:card.parentId}).node
   service.register(rev.id)
   if(tags)require('./manual-tags.cjs').seed(service,db,rev.id,true)
   if(custom){
    reviewId=rev.id
    parent=db.zones.createContainer('review','外语')
    leaf=db.zones.createContainer('review','日语',parent)
    if(compact){
     db.zones.renameContainer('review',leaf,'日文')
     db.zones.renameContainer('review',leaf,'日语')
     db.zones.moveCards('review',[rev.id],parent)
     await new Promise(resolve=>setTimeout(resolve,6))
    }
    if(!moved)db.zones.moveCards('review',[rev.id],leaf)
   }
   if(config){
    service=await api.StudyService.create(db)
    if(globalStudy)await require('./study-settings.cjs').setup(service,db,initial)
    await service.saveDeckConfig({folderId:parent,overrides:{desiredRetention:.88,maximumInterval:720,newPerDay:6,reviewPerDay:50,learningSteps:['2m','12m'],enableShortTerm:true}})
    await service.saveDeckConfig({folderId:leaf,overrides:{newPerDay:3,prerequisiteReviewDays:8,leechAction:'tag'}})
    if(!initial)assert.equal(db.deckSync.snapshots('fixture').length,2)
    if(resetBefore)await service.saveDeckConfig({folderId:leaf,overrides:null})
    beforeConfig=service.deckConfig(leaf)
   }
   if(process.env.KN_TEST_FSRS7==='1'){
    const config=service.config()
    await service.saveConfig({...config,settings:{...config.settings,fsrsVersion:'FSRS-7',fsrsWeights:[]}})
   }
   let clock=Date.now()
   if(automatic){
    service=await api.StudyService.create(db,()=>clock)
    const {settings,shortcuts}=service.config()
    await service.saveConfig({settings:{...settings,leechThreshold:1,leechAction:suspended?'suspend':'tag'},shortcuts})
   }
   service.invalidate()
   service.setEnabled(rev.id,true)
   if(beforeStudy || repeated)await toggleBurial(rev.id)
   const grade=(snap,rating)=>service.grade({sessionId:snap.sessionId,token:snap.item.token,revision:snap.item.revision,rating})
   if(automatic){
    grade(service.start(),4)
    clock=db.query('SELECT due_at FROM review_cards WHERE node_id=?').get(rev.id).due_at
    grade(service.start(),1)
    const effect=JSON.parse(db.query('SELECT details FROM review_log WHERE rating=1').get().details).leechEffect
    assert.equal(effect.after.tag,true)
    assert.equal(effect.after.reviewEnabled,suspended?0:1)
    if(undone){clock+=5;service.undo()}
    service.stop('review')
    if(continued){
     for(const rating of again?[4,1]:[4]){
      clock=db.query('SELECT due_at FROM review_cards WHERE node_id=?').get(rev.id).due_at
      grade(service.start(),rating)
      service.stop('review')
     }
    }
    if(resumed){
     clock+=1000
     service.start(null,'reading')
     const next=service.focus(rev.id,'reading')
     service.grade({sessionId:next.sessionId,token:next.item.token,revision:next.item.revision,action:'read'})
     service.stop('reading')
     resumedReading=db.query('SELECT event_id,after_state FROM reading_log WHERE node_id=?').get(rev.id)
    }
    initialHistory=history(db,rev.id)
    assert.equal(initialHistory.state.lapses,undone?0:again?2:1)
   }else if(priorGrades){
    const next=grade(service.start(),3)
    await new Promise(resolve=>setTimeout(resolve,8))
    grade(next,4)
    service.stop('review')
   }else if(stacked && !reconnect)await stackedReviews(service,mode.endsWith('再评'),retainFirst)
   else {
    grade(service.start(),3)
    let next
    if(beforeStudy || betweenStudy){
     const event=db.query('SELECT event_id,reviewed_at FROM review_log WHERE node_id=?').get(rev.id)
     firstReviewAt=event.reviewed_at
     if(betweenStudy)await toggleBurial(rev.id)
     else await separate()
     next=service.undo(event.event_id)
     if(repeated){
      service.stop('review')
      await toggleBurial(rev.id)
      next=service.start()
     }
    }else next=service.undo()
    await new Promise(resolve=>setTimeout(resolve,5))
    if(!stopped)grade(next,4)
    service.stop('review')
   }
   if(process.env.KN_TEST_MIXED_FSRS==='1' && stacked && !reconnect && !priorGrades){
    const rows=db.query('SELECT DISTINCT algorithm_version FROM review_log WHERE node_id=?').all(rev.id)
    assert.deepEqual(rows.map(r=>r.algorithm_version).sort(),['ts-fsrs/6.0.0:FSRS-6','ts-fsrs/6.0.0:FSRS-7'])
   }
   if(process.env.KN_TEST_FSRS7==='1'){
    const versions=db.query('SELECT DISTINCT algorithm_version FROM review_log WHERE node_id=?').all(rev.id)
    assert.deepEqual(versions.map(row=>row.algorithm_version),['ts-fsrs/6.0.0:FSRS-7'])
   }
   if(stacked){
    reviewId=rev.id
    initialHistory=history(db,reviewId)
   }
   if(moved){
    reviewId=rev.id
    await new Promise(resolve=>setTimeout(resolve,5))
    db.zones.moveCards('review',[rev.id],parent)
    db.zones.moveCards('review',[rev.id],leaf)
   }
   if(linked){
    const extra=db.create({kind:'cloze',title:'先修',content:'问',answer:'答',parentId:card.parentId}).node
    service.register(extra.id)
    service.invalidate()
    service.setEnabled(extra.id,true)
    service.setPrerequisite({id:rev.id,prerequisiteId:extra.id,mode:'require'})
    db.setDirectedHighlight({sourceId:rev.id,targetId:extra.id,from:0,to:1,section:'question',revision:db.getNode(rev.id).revision,prerequisite:true})
    db.setDirectedHighlight({sourceId:extra.id,targetId:rev.id,from:0,to:1,section:'answer',revision:db.getNode(extra.id).revision,prerequisite:true})
    const plain=db.create({kind:'topic',title:'参考',content:'参考原文',parentId:card.parentId}).node
    service.register(plain.id)
    const rel=new api.CardRelations(db)
    rel.addRelated(rev.id,card.id,'child')
    rel.addRelated(card.id,rev.id,'child')
    rel.addRelated(card.id,extra.id,'sibling')
    rel.addRelated(plain.id,card.id)
    reviewId=rev.id
    preId=extra.id
    plainId=plain.id
    rel.addRelated(extra.id,plain.id)
    const old=rel.tree(extra.id,'related').rows.find(r=>r.id===plain.id)
    assert.ok(rel.remove(extra.id,old.relation))
    otherId=db.create({kind:'cloze',title:'下一张',content:'题',answer:'答案',parentId:card.parentId}).node.id
    service.register(otherId)
    db.setDirectedHighlight({sourceId:otherId,targetId:plainId,from:0,to:1,section:'answer',revision:db.getNode(otherId).revision})
    service.invalidate()
    service.setEnabled(otherId,true)
    service.setPrerequisite({id:otherId,prerequisiteId:preId,mode:'require'})
    service.setPrerequisite({id:otherId,prerequisiteId:preId,mode:null,expected:'require'})
    if(ignored){
     const from=mode==='先修旧忽略重设'?preId:reviewId
     db.query("INSERT INTO card_dependency_overrides(prerequisite_id,dependent_id,mode) VALUES(?,?,'ignore')").run(from,otherId)
    }
   }
   if(revived){
    await new Promise(resolve=>setTimeout(resolve,5))
    removal=db.zones.removeContainer('review',parent)
    assert.equal(removal.containers.length,2)
    assert.equal(removal.cards[0].containerId,leaf)
   }
   if(activeBurial){
    let time=Date.now()+1
    const control=await api.StudyService.create(db,()=>time)
    originalDue=[db.query('SELECT due_at FROM reading_state WHERE node_id=?').get(card.id).due_at,
     db.query('SELECT due_at FROM review_cards WHERE node_id=?').get(rev.id).due_at]
    const todo=mode!=='搁置中复习'?control.bury(card.id):null
    const scheduled=mode!=='搁置中待办'?control.bury(rev.id):null
    if(rollover){
     time=todo.after.buriedUntil
     assert.equal(scheduled.after.buriedUntil,time)
     control.counts()
     for(const id of [card.id,rev.id]){
      assert.equal(db.query('SELECT buried_until FROM reading_state WHERE node_id=?').get(id).buried_until,0)
      assert.equal(db.query("SELECT count(*) AS n FROM node_tags WHERE node_id=? AND tag='buried'").get(id).n,0)
     }
     assert.equal(db.query('SELECT buried_until FROM review_cards WHERE node_id=?').get(rev.id).buried_until,0)
     assert.deepEqual([db.query('SELECT due_at FROM reading_state WHERE node_id=?').get(card.id).due_at,
      db.query('SELECT due_at FROM review_cards WHERE node_id=?').get(rev.id).due_at],originalDue)
    }
   }else if(converted){
    let at=Date.now()+10
    const control=await api.StudyService.create(db,()=>at)
    const target=mode.includes('转提取')?'material':mode.includes('转主题')?'topic':'cloze'
    const source=target==='topic'?'cloze':'topic'
    const item=oldReview?rev:db.create({kind:source,title:'改型待办',content:'提问',answer:source==='cloze'?'回答':'',parentId:card.parentId}).node
    if(!oldReview){
     control.register(item.id)
     control.invalidate()
     control.start(card.parentId,'reading')
     const open=control.focus(item.id,'reading')
     control.grade({sessionId:open.sessionId,token:open.item.token,revision:open.item.revision,action:'read'})
     control.stop('reading')
    }
    const journal=new api.ContentJournal(db)
    if(mode!=='留存改型复习转提取')journal.captureDirty()
    at+=10
    control.setHold(item.id,true)
    at+=10
    control.changeKind(item.id,target)
    journal.captureDirty()
    assert.ok(journal.acknowledge('synthetic',journal.indexId(),db.getSetting('syncContentSequence')))
    at+=10
    if(released)control.setHold(item.id,false)
    const read=db.query('SELECT * FROM reading_state WHERE node_id=?').get(item.id)
    const memory=db.query('SELECT state FROM review_cards WHERE node_id=?').get(item.id)
    conversion={id:item.id,target,read,state:memory?JSON.parse(memory.state):{},content:db.getNode(item.id).content,at}
    assert.equal(read.enabled,released?1:0)
   }else if(activeHold){
    let time=Date.now()+1
    const control=await api.StudyService.create(db,()=>time++)
    if(mode==='留存中待办')control.setHold(card.id,true)
    else if(mode==='留存中复习')control.setHold(rev.id,true)
    else {
     control.setHoldBatch([card.id,rev.id],true)
     if(mode==='留存中部分退出')control.setHold(card.id,false)
    }
   }else if(grouped){
    let clock=Date.now()+1
    const control=await api.StudyService.create(db,()=>clock++)
    if(mode==='批量留存合并退出'){
     control.setHold(card.id,true)
     control.setHold(rev.id,true)
    }else control.setHoldBatch([card.id,rev.id,card.id],true)
    if(mode==='批量留存拆分退出'){
     control.setHold(rev.id,false)
     control.setHold(card.id,false)
    }else control.setHoldBatch([rev.id,card.id],false)
   }else if(burial || held){
    let clock=Date.now()+1
    const control=await api.StudyService.create(db,()=>clock)
    for(const id of [card.id,rev.id]){
     if(held){
      control.setHold(id,true)
      clock+=3
      control.setHold(id,false)
      clock+=3
      if(mode==='留存解除')continue
     }
     const change=control.bury(id)
     if(mode.endsWith('跨时刻'))clock+=3
     const cleared=control.unbury(id)
     assert.deepEqual(change.after,cleared.before)
     assert.deepEqual(change.before,cleared.after)
    }
   }
   if(leech)service.setCardTag(rev.id,'leech',true)
   // 模拟旧表只有标签，缺少相应排程变化。
   if(status)db.query('INSERT INTO node_tags(node_id,tag) VALUES(?,?)').run(rev.id,mode.endsWith('留存')?'hold':'buried')
   if(gap && !status){
    await new Promise(resolve=>setTimeout(resolve,5))
    db.zones.moveCards('review',[rev.id],parent)
    assert.equal(api.collectMemoryGarbage(db,Date.now()+60000,0),1)
    const entries=db.query("SELECT payload FROM memory_events WHERE scope='review_deck_card'").all()
    assert.deepEqual(entries.map(r=>JSON.parse(r.payload).containerId),[parent])
   }
   if(compact || pruned){
    const count=api.collectMemoryGarbage(db,Date.now()+60000,0)
    retiredIds=db.query('SELECT event_id FROM retired_memory_events ORDER BY event_id').all().map(r=>r.event_id)
    activeMemory=db.query('SELECT event_id FROM memory_events').all().map(r=>r.event_id)
    assert.ok(count>0)
    assert.equal(count,retiredIds.length)
    console.error('snapshot receipts',mode,count,'active',activeMemory.length)
    assert.equal(activeMemory.length+count,compact?6:12)
   }
   expectedDue=db.query('SELECT due_at FROM review_cards WHERE node_id=?').get(rev.id).due_at
   if(legacySettings)require('./study-settings.cjs').legacy(db,parent,card.parentId,initial)
  }
 } finally {db.close()}
 let grant
 const route={sharedId:randomUUID(),targetId:randomUUID(),deviceId:'',inviteId:''}
 const snap=await api.writeSnapshot(dir,join(root,'snap'))
 for(let i=0;i<2;i++)await api.restoreSnapshot(snap,dir,async()=>{},api.distributeRestore(route.sharedId))
 const offer=JSON.parse(fs.readFileSync(join(dir,'recovery.json')))
 assert.equal(offer.uses,2)
 assert.ok(offer.size>524288)
 const {repository:updated}=await api.openLibraryV48(dir,join(root,'backup'),Date.now())
 try {
  if(priorGrades){
   const service=await api.StudyService.create(updated)
   for(const row of [...initialHistory.rows].reverse()){
    await new Promise(resolve=>setTimeout(resolve,8))
    service.undo(row.event_id)
   }
   if(mode.endsWith('再评')){
    await new Promise(resolve=>setTimeout(resolve,8))
    const snap=service.start()
    service.grade({sessionId:snap.sessionId,token:snap.item.token,revision:snap.item.revision,rating:4})
    service.stop('review')
   }
  }else if(reconnect)await stackedReviews(await api.StudyService.create(updated),true,retainFirst)
  if(stacked)finalHistory=history(updated,reviewId)
  if(config){
   const study=await api.StudyService.create(updated)
   if(globalStudy && !initial)await require('./study-settings.cjs').change(study)
   if(!initial && !resetBefore && !settingsOnly){
    await study.saveDeckConfig({folderId:parent,overrides:{desiredRetention:.93,maximumInterval:690,newPerDay:11,reviewPerDay:65}})
    await study.saveDeckConfig({folderId:leaf,overrides:null})
   }
   afterConfig=study.deckConfig(leaf)
  }else if(removed || revived){
   if(removed)updated.zones.removeContainer('review',parent)
   else updated.zones.restoreContainer('review',removal)
   expectedDecks=updated.query('SELECT id,parent_id AS parentId,title,position FROM review_decks WHERE deleted_at IS NULL ORDER BY position,id').all().map(row=>({...row}))
   assert.equal(expectedDecks.length,revived?3:1)
   assert.equal(updated.query('SELECT review_deck_id FROM review_cards WHERE node_id=?').get(reviewId).review_deck_id,
    revived?leaf:'review-deck:default')
  }else if(custom){
   updated.zones.renameContainer('review',leaf,'日语中间名称')
   updated.zones.renameContainer('review',leaf,'日语 / 新名')
   if(tree){
    group=updated.zones.createContainer('review','语言')
    newDeck=updated.zones.createContainer('review','口语',group)
    updated.zones.moveContainer('review',leaf,group,newDeck)
    updated.zones.moveContainer('review',parent,leaf)
    updated.zones.moveContainer('review',newDeck,group,leaf)
    updated.zones.moveCards('review',[reviewId],newDeck)
    expectedDecks=updated.query('SELECT id,parent_id AS parentId,title,position FROM review_decks ORDER BY position,id').all().map(row=>({...row}))
    assert.deepEqual(expectedDecks.filter(r=>r.parentId===group).map(r=>r.id),[newDeck,leaf])
   }
   if(moved){
    updated.zones.moveCards('review',[reviewId],'review-deck:default')
    updated.zones.moveCards('review',[reviewId],parent)
   }
  }
  if(linked){
   const study=await api.StudyService.create(updated)
   study.setPrerequisite({id:reviewId,prerequisiteId:preId,mode:null,expected:'require'})
   study.setPrerequisite({id:otherId,prerequisiteId:preId,mode:'require'})
   updated.setDirectedHighlight({sourceId:otherId,targetId:preId,from:0,to:1,section:'question',revision:updated.getNode(otherId).revision,prerequisite:true})
   updated.setDirectedHighlight({sourceId:preId,targetId:otherId,from:0,to:1,section:'answer',revision:updated.getNode(preId).revision,prerequisite:true})
   const stored=updated.query("SELECT dependent_anchor,prerequisite_anchor FROM card_dependency_overrides WHERE mode='require'").get()
   expectedPre={prerequisiteId:preId,dependentId:otherId,dependentAnchor:JSON.parse(stored.dependent_anchor),prerequisiteAnchor:JSON.parse(stored.prerequisite_anchor)}
   const rel=new api.CardRelations(updated)
   const old=rel.tree(nodeId,'related').rows.find(r=>r.id===reviewId && r.relatedRole==='child')
   assert.ok(rel.remove(nodeId,old.relation))
   assert.ok(rel.addRelated(plainId,nodeId,'sibling'))
   assert.ok(rel.addRelated(preId,plainId))
   updated.setDirectedHighlight({sourceId:otherId,targetId:plainId,from:1,to:2,section:'answer',revision:updated.getNode(otherId).revision})
   expectedLinks=updated.query('SELECT parent_id,child_id,kind,related_role,source_id,anchor FROM card_relations ORDER BY parent_id,child_id')
    .all().map(r=>[r.parent_id,r.child_id,r.kind,r.related_role,r.source_id,JSON.parse(r.anchor)])
  }
  if(compact){
   assert.equal(api.collectMemoryGarbage(updated,Date.now()+60000,0),2)
   assert.equal(updated.query('SELECT count(*) AS n FROM retired_memory_events').get().n,5)
  }
  if (hierarchy && !gap) afterTree = await hierarchy.extend(updated, fixture, api.StudyService)
  if(!settingsOnly && !addOnly && !holdTopic)updated.save({id:nodeId,revision:updated.getNode(nodeId).revision,content:'重连新文 '+content,answer})
  if(mode.endsWith('重连还原')){
   const restored=updated.trashRestore(trashedId)
   if(mode.includes('子树单独')){
    assert.equal(restored.parentId,'folder:unfiled')
    if(mode.includes('单独目录')){
     const child=updated.query("SELECT parent_id,deleted_at FROM nodes WHERE title='仍在回收站'").get()
     assert.equal(child.parent_id,trashedId)
     assert.notEqual(child.deleted_at,null)
    }else assert.equal(updated.query("SELECT folder_id FROM nodes WHERE id=?").get(trashedId).folder_id,'folder:unfiled')
    assert.equal(updated.query("SELECT count(*) AS n FROM nodes WHERE title='已删目录' AND deleted_at IS NOT NULL").get().n,1)
    if(mode.includes('拒绝移位'))updated.move(trashedId,updated.create({kind:'folder',title:'另一个目录'}).node.id)
    if(mode.includes('拒绝编辑')){
     const node=updated.getNode(trashedId)
     updated.save({id:trashedId,revision:node.revision,content:'额外编辑',answer:node.answer})
    }
   }
  }
  new api.ContentJournal(updated).captureDirty()
 } finally {updated.close()}
 const channel=api.createRestoreChannel(()=>dir,async()=>assert.fail(),e=>assert.fail(String(e)))
 const verify=api.createSyncRequestVerifier(':memory:')
 const client=new api.DatabaseClient(new (require('node:worker_threads').Worker)(
  join(process.env.KASANERI_DESKTOP,'dist/worker.cjs'),
  {workerData:{libraryDir:dir,contentSync:true,expectedSchema:48}}),()=>{})
 await client.ready
 const server=api.createSyncHttpServer({appCategory:'test',
  onError:e=>assert.fail(String(e)),contentSync:true,requirePriorityScale:true,passphrase:()=>'fixture',verify,
  waitForDatabase:async()=>{},getVersion:()=>'test',deviceId:route.targetId,
  sharing:{allow:r=>grant.allow(r),receive:m=>grant.receive(m)},
  call:(action,payload)=>client.request(action,payload),
  readRestore:(...args)=>channel.read(...args)
 })
 t.after(async()=>{
  server.closeAllConnections()
  server.close()
  await client.close()
  verify.close()
  fs.rmSync(root,{recursive:true,force:true})
 })
 server.listen(0,'127.0.0.1')
 await once(server,'listening')
 if(interaction){
  await require('./interaction/flow.cjs')({stage,server,offer,async invite(deviceId,port){
   assert.equal(grant,undefined)
   grant=require('./desktop-grant.cjs')(root,true,{...route,deviceId})
   await grant.send(port)
  }})
  grant.confirmed()
  return
 }
 if(process.env.KN_RESTORE_EMULATOR){
  const emulator=require('./emulator/restore.cjs')
  await emulator.run({route,server,mode,gap,offer,id,expectedDue,send:port=>grant.send(port),register(pairingId){
   assert.equal(grant,undefined)
   grant=require('./desktop-grant.cjs')(root,true,{...route,deviceId:pairingId})
   Object.assign(route,grant.route)
   return route.inviteId
  }})
  grant.confirmed()
  return
 }
 const {DatabaseSync}=require('node:sqlite')
 for(const phase of gap?['install']:['install','restart']){
  let checkedMerge=false
  let badName=named
  let legacyFault=legacySettings ? (initial?2:3) : 0
  let badKind=mode==='留存改型复习转主题退出'?2:mode==='留存改型复习转主题'?1:0
  let badFollow=continued || resumed
  let badLeech=mode==='自动难记暂停'?5:mode==='自动难记暂停撤销'?1:0
  let badBefore=beforeStudy?3:0
  let badRollover=rollover?3:0
  let badActiveBurial=mode==='搁置中混合'?4:0
  let badActive=mode==='留存中混合批次'?4:0
  let badBatch=mode==='批量留存逆序退出'?6:0
  let badHold=mode==='留存解除'?6:0
  let badBurial=burial?5:0
  let badIgnore=ignored?3:0
  let badLink=linked?6:0
  let badDeck=custom && !gap?3:0,deckFault=0
  let badReview=gap?0:moved || compact?3:review?2:0
  let badChain=stacked && !reconnect ? 2 : 0
  let badObject=!gap,badSchedule=!gap,badUndo=undo?2:0,badOperation=undo
  const mobile=new DatabaseSync(join(root,'mobile.sqlite'))
  const child=require('node:child_process').spawn('java',['-Dfile.encoding=UTF-8','-Dstdout.encoding=UTF-8',
   '-Dstderr.encoding=UTF-8','-cp',process.env.LOOP_CP,'com.incremental.reading.InstallKt',
   stage,'http://127.0.0.1:'+server.address().port,route.sharedId,route.deviceId,route.targetId,
   route.inviteId,offer.generation,id,phase,mode,String(expectedDue)],{stdio:['pipe','pipe','inherit']})
  const done=once(child,'exit')
  try {
   for await(const line of require('node:readline').createInterface({input:child.stdout})){
    const {sql,args,file,pairingId,before,after,listen}=JSON.parse(line)
    if(listen){await grant.send(listen);continue}
    if(pairingId){
     assert.equal(phase,'install')
     assert.equal(grant,undefined)
     if(linked || custom || stopped){
      assert.equal(before.deviceId,'android-12345678')
      assert.deepEqual(after,{...before,pairingId})
     }else{
      assert.equal(before.deviceId,pairingId)
      assert.deepEqual(after,before)
     }
     assert.match(pairingId,/^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/)
     grant=require('./desktop-grant.cjs')(root,true,{...route,deviceId:pairingId})
     Object.assign(route,grant.route)
     child.stdin.write(route.inviteId+'\n')
     continue
    }
    if(file){
     const relative=require('node:path').relative(stage,file).split(require('node:path').sep)
     assert.equal(relative.length,3)
     assert.equal(relative[0],'restore-staging')
     assert.match(relative[1],/^check-[0-9]+$/)
     assert.match(relative[2],/^(library|history)[.]sqlite$/)
     assert.match(sql,/^(SELECT|PRAGMA)/)
    }
    const reader=file?new DatabaseSync(file,{readOnly:true}):mobile
    try{
     const stmt=reader.prepare(sql)
     const query=/^(SELECT|PRAGMA)/.test(sql)
     if(query)stmt.setReturnArrays(true)
     const result=query?{rows:stmt.all(...args)}:stmt.run(...args)
     // 模拟已通过 ZIP 摘要的库内部语义不一致。
     if(file && legacyFault && !badName && sql.startsWith('SELECT folder_id,overrides,updated_at')){
      const row=result.rows.find(item=>item[0]===parent)
      if(legacyFault===3)row[1]='{"readingPerDay":0}'
      if(legacyFault===2)row[1]=JSON.stringify({...JSON.parse(row[1]),unexpected:true})
      if(legacyFault===1)row[1]='{"masteryReps":1,'+row[1].slice(1)
      legacyFault--
     }
     if(file && badName && !badSchedule && sql.startsWith("SELECT n.id,n.parent_id")){
      const row=result.rows.find(row=>row[0]===nodeId)
      const items=JSON.parse(row[9])
      items[0].embed.name='错误.pdf'
      row[9]=JSON.stringify(items)
      badName=false
     }else if(file && badObject && sql.startsWith("SELECT n.id,n.parent_id")){
      const row=result.rows.find(row=>row[0]===nodeId)
      const items=JSON.parse(row[7])
      items[0].at++
      row[7]=JSON.stringify(items)
      badObject=false
     }
     if(file && badOperation && sql.startsWith("SELECT r.event_id,r.node_id,r.reviewed_at,r.action")){
      const row=result.rows[0]
      const state=JSON.parse(row[8])
      state.reps++
      row[8]=JSON.stringify(state)
      badOperation=false
     }
     if(file && badKind && !badSchedule){
      if(badKind===2 && sql.startsWith("SELECT node_id,eligible,node_alive_cloze")){
       result.rows.find(row=>row[0]===conversion.id)[1]=1
       badKind--
      }else if(badKind===1 && sql.includes("FROM study_operations WHERE kind='schedule'")){
       const row=result.rows.find(r=>r[1]===conversion.id && JSON.parse(r[4]).batch && JSON.parse(r[3]).hold===released)
       if(released){
        const payload=JSON.parse(row[4])
        payload.todoAfter[0].read++
        row[4]=JSON.stringify(payload)
       }else result.rows.splice(result.rows.indexOf(row),1)
       badKind--
      }
     }
     if(file && badFollow && !badSchedule){
      if(resumed && sql.startsWith("SELECT r.event_id,r.node_id,r.reviewed_at,r.action")){
       const row=result.rows.find(r=>r[0]===resumedReading.event_id)
       row[7]=JSON.stringify({...JSON.parse(row[7]),_leech:false})
       badFollow=false
      }else if(continued && sql.startsWith("SELECT r.event_id,r.node_id,r.reviewed_at,r.rating")){
       const row=result.rows.find(r=>r[0]===initialHistory.rows.at(-1).event_id)
       row[9]=JSON.stringify({...JSON.parse(row[9]),_leech:false})
       badFollow=false
      }
     }
     if(file && badLeech && !badSchedule){
      if(undone && sql.includes("FROM study_operations WHERE kind='schedule'")){
       const row=result.rows.find(r=>JSON.parse(r[4]).compensation)
       const before=JSON.parse(row[3])
       before.reading.due_at++
       row[3]=JSON.stringify(before)
       badLeech--
      }else if(!undone && badLeech>1 && sql.startsWith("SELECT r.event_id,r.node_id,r.reviewed_at,r.rating")){
       const row=result.rows.find(r=>Number(r[3])===1)
       const details=JSON.parse(row[7])
       if(badLeech===5)row[10]=null
       if(badLeech===4)details.settings.leechThreshold=2
       if(badLeech===3)details.leechEffect.after.pushDueAt++
       if(badLeech===2){
        const before=JSON.parse(row[9])
        before._pauseOrigin.after.paused=false
        row[9]=JSON.stringify(before)
       }
       row[7]=JSON.stringify(details)
       badLeech--
      }else if(!undone && badLeech===1 && sql.startsWith("SELECT node_id,tag,typeof")){
       result.rows=result.rows.filter(row=>row[1]!=='leech')
       badLeech--
      }
     }
     if(file && badBefore && !badSchedule && sql.includes("FROM study_operations WHERE kind='schedule'")){
      const rows=result.rows.filter(r=>JSON.parse(JSON.parse(r[4]).details).burialOrder)
      if(badBefore===3){
       const row=rows.find(r=>r[1]===nodeId && !JSON.parse(r[3]).buried)
       const before=JSON.parse(row[3]), payload=JSON.parse(row[4]), after=JSON.parse(payload.schedule)
       before.reading.due_at++
       after.reading.due_at++
       row[3]=JSON.stringify(before)
       payload.schedule=JSON.stringify(after)
       row[4]=JSON.stringify(payload)
      }else{
       const row=rows.find(r=>r[1]!==nodeId && JSON.parse(r[3]).buried)
       if(badBefore===2){
        const before=JSON.parse(row[3])
        before.review.due_at++
        row[3]=JSON.stringify(before)
       }else row[2]=firstReviewAt+1
      }
      badBefore--
     }
     if(file && badRollover && !badSchedule && sql.includes("FROM study_operations WHERE kind='schedule'")){
      const row=result.rows.find(r=>r[1]===nodeId && JSON.parse(JSON.parse(r[4]).details).target?.id?.startsWith('unbury-rollover-'))
      const payload=JSON.parse(row[4]),info=JSON.parse(payload.details)
      assert.equal(info.target.id,'unbury-rollover-'+nodeId+'-'+row[2])
      if(badRollover===3)info.target.id+='-wrong'
      if(badRollover===2)info.target.at++
      if(badRollover===1){
       row[2]=info.target.at=JSON.parse(row[3]).buriedUntil-1
       info.target.id='unbury-rollover-'+nodeId+'-'+row[2]
      }
      payload.details=JSON.stringify(info)
      row[4]=JSON.stringify(payload)
      badRollover--
     }
     if(file && badActiveBurial && !badSchedule){
      if(badActiveBurial===4 && sql.startsWith("SELECT node_id,state,due_at")){
       result.rows[0][13]=1
       badActiveBurial--
      }else if(badActiveBurial===3 && sql.startsWith("SELECT node_id,due_at")){
       result.rows.find(row=>row[0]===nodeId)[9]=1
       badActiveBurial--
      }else if(badActiveBurial===2 && sql.startsWith("SELECT node_id,tag,typeof")){
       result.rows=result.rows.filter(row=>row[0]!==nodeId || row[1]!=='buried')
       badActiveBurial--
      }else if(badActiveBurial===1 && sql.includes("FROM study_operations WHERE kind='schedule'")){
       const row=result.rows.find(r=>JSON.parse(JSON.parse(r[4]).details).burialOrder)
       const payload=JSON.parse(row[4])
       payload.schedule=JSON.stringify({...JSON.parse(payload.schedule),buriedUntil:Number(row[2])})
       row[4]=JSON.stringify(payload)
       badActiveBurial--
      }
     }
     if(file && badActive && !badSchedule){
      if(badActive===4 && sql.startsWith("SELECT node_id,state,due_at")){
       result.rows[0][12]=1
       badActive--
      }else if((badActive===3 || badActive===2) && sql.startsWith("SELECT node_id,due_at")){
       const row=result.rows.find(r=>r[0]===nodeId)
       if(badActive===3)row[7]=1
       else row[8]=0
       badActive--
      }else if(badActive===1 && sql.startsWith("SELECT node_id,tag,typeof")){
       result.rows=result.rows.filter(r=>r[0]!==nodeId)
       badActive--
      }
     }
     if(file && badBatch && !badSchedule && sql.includes("FROM study_operations WHERE kind='schedule'")){
      const entries=result.rows.filter(row=>JSON.parse(row[4]).batch)
      const [first,second]=entries.filter(row=>!JSON.parse(row[3]).hold)
      const payload=JSON.parse(first[4])
      if(badBatch===6)result.rows.splice(result.rows.indexOf(second),1)
      if(badBatch===5)second[1]=first[1]
      if(badBatch===4)payload.batch.size=3
      if(badBatch===3)payload.batch.id=randomUUID()
      if(badBatch===2)[first[3],payload.schedule]=[payload.schedule,first[3]]
      if(badBatch===1)payload.batch.size=0
      first[4]=JSON.stringify(payload)
      badBatch--
     }
     if(file && badHold && !badSchedule && sql.includes("FROM study_operations WHERE kind='schedule'")){
      const rows=result.rows.filter(row=>JSON.parse(row[4]).batch)
      const start=rows.find(row=>!JSON.parse(row[3]).hold && JSON.parse(row[3]).review)
      const end=rows.find(row=>row[1]===start[1] && row!==start)
      const payload=JSON.parse(start[4]), state=JSON.parse(payload.schedule)
      if(badHold===6)payload.batch.size=2
      if(badHold===5)payload.localGroup=randomUUID()
      if(badHold===4)state.review.enabled=1
      if(badHold===3)state.reading.due_at++
      if(badHold===2)end[2]=start[2]
      if(badHold===1)result.rows.splice(result.rows.indexOf(end),1)
      payload.schedule=JSON.stringify(state)
      start[4]=JSON.stringify(payload)
      badHold--
     }
     if(file && badBurial && !badSchedule && sql.includes("FROM study_operations WHERE kind='schedule'")){
      const rows=result.rows.filter(row=>JSON.parse(JSON.parse(row[4]).details).burialOrder)
      const start=rows.find(row=>!JSON.parse(row[3]).buried && JSON.parse(row[3]).review)
      const end=rows.find(row=>row[1]===start[1] && row!==start)
      const payload=JSON.parse(start[4]), state=JSON.parse(payload.schedule)
      if(badBurial===5)state.buriedUntil=Number(start[2])
      if(badBurial===4)state.reading.due_at++
      if(badBurial===3)state.review.due_at++
      if(badBurial===2)payload.details=JSON.stringify({...JSON.parse(payload.details),burialOrder:3})
      if(badBurial===1)result.rows.splice(result.rows.indexOf(end),1)
      payload.schedule=JSON.stringify(state)
      start[4]=JSON.stringify(payload)
      badBurial--
     }
     if(file && badUndo && sql.includes("FROM study_operations WHERE kind='schedule'") && result.rows.length){
      const row=result.rows[0]
      const payload=JSON.parse(row[4])
      if(badUndo===2){
       const info=JSON.parse(payload.details)
       info.target.id='missing'
       payload.details=JSON.stringify(info)
      }else{
       const state=JSON.parse(payload.schedule)
       state.reading.due_at++
       payload.schedule=JSON.stringify(state)
      }
      row[4]=JSON.stringify(payload)
      badUndo--
     }
     if(file && badLink===4 && sql.startsWith("SELECT event_id,scope,a_id")){
      result.rows.find(row=>row[1]==='relation')[5]+=' '
      badLink--
     }else if(file && badLink===5 && sql.startsWith("SELECT parent_id,child_id,kind")){
      const row=result.rows.find(row=>row[5])
      row[5]=JSON.stringify({...JSON.parse(row[5]),stamp:'bad'})
      badLink--
     }else if(file && badLink===3 && sql.startsWith("SELECT parent_id,child_id,kind")){
      result.rows.find(row=>row[3]==='parent')[3]='child'
      badLink--
     }else if(file && badLink===2 && sql.startsWith("SELECT parent_id,child_id,kind")){
      result.rows.pop()
      badLink--
     }else if(file && badLink===6 && sql.startsWith("SELECT prerequisite_id,dependent_id")){
      const row=result.rows.find(r=>r[2]==='require')
      ;[row[4],row[5]]=[row[5],row[4]]
      badLink--
     }else if(file && badLink===1 && sql.startsWith("SELECT prerequisite_id,dependent_id")){
      const row=result.rows.find(r=>r[2]==='require')
      ;[row[0],row[1]]=[row[1],row[0]]
      badLink--
     }else if(file && badIgnore && !badSchedule && sql.startsWith("SELECT prerequisite_id,dependent_id")){
      const row=result.rows.find(r=>r[2]==='ignore')
      if(badIgnore===3)row[4]='{}'
      if(badIgnore===2)row[3]='unknown'
      if(badIgnore===1){
       const active=result.rows.find(r=>r[2]==='require')
       active[2]='ignore'
       active[4]=active[5]=null
      }
      badIgnore--
     }
     if(file && sql.startsWith("SELECT id,parent_id,title,position,deleted_at"))deckFault=badDeck
     if(file && deckFault===3 && sql.startsWith("SELECT id,parent_id,title,position,deleted_at")){
      const row=result.rows.find(row=>row[0]===leaf)
      if(revived)row[4]=null
      else row[1]=leaf
      badDeck--
     }
     if(file && deckFault===2 && sql.startsWith("SELECT event_id,scope,a_id")){
      result.rows[0][5]+=' '
      badDeck--
     }
     if(file && deckFault===1 && sql.startsWith("SELECT node_id,review_deck_id")){
      result.rows[0][1]=revived?leaf:'review-deck:default'
      badDeck--
     }
     if(file && badChain && !badSchedule && sql.startsWith("SELECT r.event_id,r.node_id,r.reviewed_at,r.rating")){
      if(badChain===2){
       const row=result.rows.find(item=>item[0]===initialHistory.rows[retainFirst?2:1].event_id)
       const details=JSON.parse(row[7])
       details.clearObservation.previous=retainFirst?initialHistory.rows[1].event_id:null
       row[7]=JSON.stringify(details)
       badChain=retainFirst?0:1
      }else{
       for(const row of result.rows)if(row[8]!=null)row[8]=initialHistory.rows.find(item=>item.undone_at && item.event_id!==row[0]).undone_at
       badChain=-1
      }
     }else if(file && badChain===-1 && sql.includes("FROM study_operations WHERE kind='schedule'")){
      const reversed=result.rows.filter(row=>JSON.parse(row[4]).compensation)
      assert.equal(reversed.length,2)
       for(const row of reversed){
        const payload=JSON.parse(row[4]),info=JSON.parse(payload.details)
        row[2]=info.target.at=initialHistory.rows.find(item=>item.undone_at && item.event_id!==info.target.id).undone_at
        payload.details=JSON.stringify(info)
        row[4]=JSON.stringify(payload)
       }
      badChain=0
     }
     if(file && badReview===3 && sql.startsWith("SELECT r.event_id,r.node_id,r.reviewed_at,r.rating")){
      const row=result.rows[0]
      const wrong=compact?parent:leaf
      row[7]=JSON.stringify({...JSON.parse(row[7]),deckId:wrong})
      for(const i of [9,10])row[i]=JSON.stringify({...JSON.parse(row[i]),review_deck_id:wrong})
      badReview--
     }else if(file && badReview===2 && sql.startsWith("SELECT r.event_id,r.node_id,r.reviewed_at,r.rating")){
      const row=result.rows[0],state=JSON.parse(row[10])
      state.reps++
      row[10]=JSON.stringify(state)
      badReview--
     }
     if(file && badReview===1 && sql.startsWith("SELECT node_id,state,due_at")){
      result.rows[0][2]++
      badReview--
     }
     if(file && badSchedule && sql.startsWith("SELECT node_id,due_at")){
      result.rows[0][1]++
      badSchedule=false
     }
     if(stacked && phase==='restart' && !file && sql==='COMMIT'){
      const raw=mobile.prepare("SELECT value FROM kv_store WHERE key='library_snapshot'").get().value
      if(JSON.parse(raw).cards[0].content?.startsWith('重连新文')){
       checkHistory(mobile,finalHistory)
       checkedMerge=true
      }
     }
     if((hierarchy || tags) && phase==='restart' && !file && sql==='COMMIT'){
      const raw=mobile.prepare("SELECT value FROM kv_store WHERE key='library_snapshot'").get().value
      if(addOnly?JSON.parse(raw).cards.length===6:JSON.parse(raw).cards.find(c=>c.id===nodeId)?.content?.startsWith('重连新文')){
       if(hierarchy)await hierarchy.verify(raw,offlineApi(raw),afterTree)
       else await require('./manual-tags.cjs').verify(raw,nodeId,reviewId,leech)
       checkedMerge=true
      }
     }
     if((removed || revived) && phase==='restart' && !file && sql==='COMMIT'){
      const raw=mobile.prepare("SELECT value FROM kv_store WHERE key='library_snapshot'").get().value
      const snapshot=JSON.parse(raw)
      if(snapshot.cards[0].content?.startsWith('重连新文')){
       assert.deepEqual(snapshot.decks,expectedDecks)
       const api=offlineApi(raw)
       assert.deepEqual(Array.from((await api.decks()).decks,d=>d.id),expectedDecks.map(d=>d.id))
       for(const id of ['review-deck:default',leaf,parent]){
        const cards=Array.from((await api.deckCards(id)).cards,r=>r.id)
        assert.deepEqual(cards,(id==='review-deck:default')===removed?[reviewId]:[])
       }
       assert.deepEqual(mobile.prepare('SELECT details FROM review_log').all().map(row=>JSON.parse(row.details).deckId),[leaf,leaf])
       checkedMerge=true
      }
     }
     if(config && phase==='restart' && !file && sql==='COMMIT'){
      const raw=mobile.prepare("SELECT value FROM kv_store WHERE key='library_snapshot'").get().value
      if(settingsOnly?JSON.parse(raw).settings?.readingPendingDays===3:JSON.parse(raw).cards[0].content?.startsWith('重连新文')){
       await require('./study-settings.cjs').verifyConfig(offlineApi(raw),leaf,afterConfig)
       checkedMerge=true
      }
     }
     if(tree && phase==='restart' && !file && sql==='COMMIT'){
      const raw=mobile.prepare("SELECT value FROM kv_store WHERE key='library_snapshot'").get().value
      const snapshot=JSON.parse(raw)
      if(snapshot.cards[0].content?.startsWith('重连新文')){
       assert.deepEqual(snapshot.decks,expectedDecks)
       const api=offlineApi(raw)
       const decks=Array.from((await api.decks()).decks)
       assert.deepEqual(decks.filter(d=>d.parentId===group).map(d=>d.id),[newDeck,leaf])
       for(const id of [group,newDeck,leaf,parent]){
        const cards=Array.from((await api.deckCards(id)).cards,r=>r.id)
        assert.deepEqual(cards,id===newDeck||id===group?[reviewId]:[])
       }
       checkedMerge=true
      }
     }
     if(linked && phase==='restart' && !file && sql==='COMMIT'){
      const snapshot=JSON.parse(mobile.prepare("SELECT value FROM kv_store WHERE key='library_snapshot'").get().value)
      if(snapshot.cards[0].content?.startsWith('重连新文')){
       const actual=snapshot.relations.map(r=>[r.parentId,r.childId,r.kind,r.relatedRole??null,r.sourceId??null,r.anchor??null])
       actual.sort((a,b)=>a[0].localeCompare(b[0])||a[1].localeCompare(b[1]))
       assert.deepEqual(actual,expectedLinks)
       assert.deepEqual(snapshot.prerequisites,[expectedPre])
       await verifyOffline(mobile,true)
       checkedMerge=true
      }
     }
     child.stdin.write(JSON.stringify(result)+'\n')
    }finally{if(file)reader.close()}
   }
   assert.equal((await done)[0],0,phase)
   grant.confirmed()
   if(gap){
    assert.equal(mobile.prepare("SELECT count(*) AS n FROM kv_store WHERE key='desktop_restore'").get().n,0)
    assert.equal(mobile.prepare('SELECT count(*) AS n FROM review_log').get().n,0)
    continue
   }
   if((compact || pruned) && phase==='install'){
    const proof=JSON.parse(mobile.prepare("SELECT value FROM kv_store WHERE key='desktop_restore'").get().value)
    assert.deepEqual(proof.retiredMemory,retiredIds)
    assert.deepEqual(proof.deckEvents.sort(),activeMemory.sort())
   }
   if(config && phase==='install')await require('./study-settings.cjs').verifyConfig(offlineApi(mobile.prepare("SELECT value FROM kv_store WHERE key='library_snapshot'").get().value),leaf,beforeConfig)
   if((hierarchy || tags) && phase==='install'){
    const raw=mobile.prepare("SELECT value FROM kv_store WHERE key='library_snapshot'").get().value
    if(hierarchy)await hierarchy.verify(raw,offlineApi(raw),fixture.before)
    else await require('./manual-tags.cjs').verify(raw,nodeId,reviewId,leech)
   }
   if(activeBurial && phase==='install'){
    const raw=mobile.prepare("SELECT value FROM kv_store WHERE key='library_snapshot'").get().value
    const [topic,reviewCard]=JSON.parse(raw).cards
    assert.deepEqual([topic.readingDueAt,reviewCard.dueAt],originalDue)
    if(rollover){
     for(const c of [topic,reviewCard]){
      assert.ok(!c.tags.includes('buried'))
      assert.equal(c.buriedUntil,0)
      assert.equal(c.readingBuriedUntil??0,0)
     }
    }else await require('./restore-offline.cjs').verifyBuried(raw,mode)
   }
   if(converted && phase==='install'){
    const {id,target,read,state,content,at}=conversion
    let raw=mobile.prepare("SELECT value FROM kv_store WHERE key='library_snapshot'").get().value
    const lookup=()=>JSON.parse(raw).cards.find(c=>c.id===id)
    const item=lookup()
    assert.equal(item.kind,target)
    assert.equal(item.content,content)
    assert.equal(item.answer,'')
    assert.deepEqual(item.state,state)
    assert.equal(item.readingDueAt,read.due_at)
    assert.equal(item.readingReps,read.reps)
    if(!released){
     const api=offlineApi(raw,next=>{raw=next},at)
     await api.setHold({id,hold:false})
    }
    const exit=lookup()
    assert.ok(!exit.enabled && exit.readingEnabled && !exit.tags.includes('hold') && !exit.retentionSource)
    assert.deepEqual(exit.state,state)
    const day=new Date(at)
    if(day.getHours()<4)day.setDate(day.getDate()-1)
    assert.equal(exit.readingDueAt,oldReview?day.setHours(4,0,0,0):read.due_at)
    assert.equal(exit.readingReps,oldReview?0:1)
    assert.equal(exit.readingIntervalMs,oldReview?0:read.interval_ms)
    assert.equal(exit.readingLastAt??null,oldReview?null:read.last_read_at)
    const api=offlineApi(raw,undefined,Math.max(at,exit.readingDueAt)+1)
    assert.equal((await api.todoTree()).cards.find(c=>c.id===id).due,true)
    assert.notEqual((await api.startStudy(null)).snapshot.item?.id,id)
   }
   if(activeHold && phase==='install'){
    let raw=mobile.prepare("SELECT value FROM kv_store WHERE key='library_snapshot'").get().value
    for(const card of JSON.parse(raw).cards){
     if(!card.tags.includes('hold'))continue
     const api=offlineApi(raw,next=>{raw=next})
     assert.equal((await api.cardDetail(card.id)).card.state.hold,true)
     await api.setHold({id:card.id,hold:false})
     const released=JSON.parse(raw).cards.find(c=>c.id===card.id)
     const {retentionSource,...before}=card
     assert.deepEqual(released,{...before,revision:card.revision+1,tags:card.tags.filter(t=>t!=='hold'),
      enabled:retentionSource==='review',readingEnabled:retentionSource==='todo'})
     assert.equal((await offlineApi(raw).cardDetail(card.id)).card.state.hold,false)
    }
   }
   if(linked && phase==='install')await verifyOffline(mobile)
   if((stacked || hierarchy || tags || config || linked || tree || removed || revived) && phase==='restart')assert.ok(checkedMerge)
   if(review){
    if(process.env.KN_TEST_FSRS7==='1' && review && phase==='install'){
     const versions=mobile.prepare('SELECT DISTINCT algorithm_version FROM review_log').all()
     assert.deepEqual(versions.map(row=>row.algorithm_version),['ts-fsrs/6.0.0:FSRS-7'])
    }
    const rows=mobile.prepare('SELECT rating,undone_at FROM review_log ORDER BY reviewed_at').all()
    if(phase==='install'){
     if(removed || revived)assert.deepEqual(mobile.prepare('SELECT details FROM review_log').all().map(row=>JSON.parse(row.details).deckId),[leaf,leaf])
     if(moved)assert.deepEqual(mobile.prepare('SELECT details FROM review_log').all().map(row=>JSON.parse(row.details).deckId),
      ['review-deck:default','review-deck:default'])
     if(stacked || automatic)checkHistory(mobile,initialHistory)
     else assert.deepEqual(rows.map(x=>x.rating),stopped?[3]:[3,4])
     if(automatic){
      const log=mobile.prepare('SELECT details FROM review_log WHERE rating=1').get()
      const effect=JSON.parse(log.details).leechEffect
      assert.equal(effect.after.reviewEnabled,suspended?0:1)
      const raw=mobile.prepare("SELECT value FROM kv_store WHERE key='library_snapshot'").get().value
      const card=JSON.parse(raw).cards[1]
      const paused=suspended && !undone
      if(resumed){
       const after=JSON.parse(resumedReading.after_state)
       assert.equal(card.readingDueAt,after.due_at)
       assert.equal(card.readingLastAt,after.last_read_at)
       assert.equal(card.readingIntervalMs,after.interval_ms)
       const log=JSON.parse(raw).readingLogs.find(row=>row.eventId===resumedReading.event_id)
       assert.deepEqual(log.todo,after.todo)
      }else assert.equal(card.readingDueAt,(undone?effect.previous:effect.after).pushDueAt)
      if(again){
       const rows=mobile.prepare('SELECT details FROM review_log WHERE rating=1 ORDER BY reviewed_at').all()
       assert.deepEqual(rows.map(row=>JSON.parse(row.details).leechEffect.previous.tag),[false,true])
      }
      const clock=Math.max(card.dueAt,card.readingDueAt)+1
      const api=offlineApi(raw,()=>assert.fail('查看队列不应写入'),clock)
      const detail=(await api.cardDetail(card.id)).card
      assert.deepEqual(Array.from(detail.tags,t=>t.label),undone?[]:[again?'leech(2)':'leech(1)'])
      const todo=(await api.todoTree()).cards.find(c=>c.id===card.id)
      assert.equal(todo.readingEnabled,paused)
      assert.equal(todo.due,paused)
      assert.equal((await api.startStudy(null)).snapshot.item?.id,paused?undefined:card.id)
     }else if(priorGrades)assert.deepEqual(rows.map(row=>row.undone_at),[null,null])
     else if(retainFirst && !reconnect)assert.deepEqual(rows.map(row=>!!row.undone_at),[false,true,false])
     else assert.ok(rows[0].undone_at && (stacked || stopped || rows[1].undone_at===null))
    }else assert.equal(rows.length,0)
   }
  }finally{if(child.exitCode===null)child.kill();mobile.close()}
 }
})
