// 从桌面真实体系目录和卡片表读取期望值，按体系位置核对离线树和父子关系。
const assert = require('node:assert/strict')
const pause = () => new Promise(resolve=>setTimeout(resolve,6))
function expected(db) {
  const folders=db.query('SELECT id,title,parent_id AS parentId,position FROM system_folders WHERE deleted_at IS NULL ORDER BY position,id').all()
  const cards=db.query('SELECT node_id AS id,folder_id AS folder,parent_card_id AS parent,position FROM system_cards ORDER BY position,node_id').all()
  return {folders:folders.map(row=>({...row})),cards:cards.map(row=>({...row}))}
}
exports.seed = async (db,study,parentId,plain) => {
  const ids=[]
  for (const title of ['甲','乙','丙','丁']) {
    const card=db.create({kind:'material',title,content:title+'正文',parentId}).node
    study.register(card.id)
    ids.push(card.id)
  }
  const [a,b,c,d]=ids
  let parent,leaf
  if (!plain) {
    parent=db.zones.createContainer('system','科学')
    leaf=db.zones.createContainer('system','生物',parent)
    db.zones.moveCards('system',[a],leaf)
    await pause()
    db.zones.moveCards('system',[c,b],a)
    await pause()
    db.zones.moveCards('system',[d],b)
  }
  return {ids,parent,leaf,before:expected(db)}
}
exports.change = async (db,fixture) => {
  const {ids:[a,b,c,d],parent,leaf}=fixture
  const target=db.zones.createContainer('system','新目录')
  if (leaf) {
    db.zones.renameContainer('system',parent,'科学 / 新名')
    db.zones.moveContainer('system',leaf,target)
    await pause()
    db.zones.moveCards('system',[a],target)
    await pause()
    db.zones.moveCards('system',[b],leaf)
  } else {
    db.zones.moveCards('system',[a],target)
    await pause()
    db.zones.moveCards('system',[c,b],a)
    await pause()
    db.zones.moveCards('system',[d],b)
  }
  return expected(db)
}
exports.add = async (db,study,fixture,nested) => {
  const parentId = db.getNode(fixture.ids[0]).parentId
  const ids = []
  for (const title of nested ? ['戊','己'] : ['戊']) {
    const card=db.create({kind:'material',title,content:title+'正文',parentId}).node
    study.register(card.id)
    ids.push(card.id)
  }
  if (nested) {
    await pause()
    db.zones.moveCards('system',[ids[0]],fixture.ids[1])
    await pause()
    db.zones.moveCards('system',[ids[1]],ids[0])
  } else {
    assert.equal(db.query('SELECT count(*) AS n FROM memory_events WHERE a_id=?').get(ids[0]).n,0)
    assert.equal(db.query('SELECT position FROM system_cards WHERE node_id=?').get(ids[0]).position,db.getNode(ids[0]).position)
  }
  return expected(db)
}
exports.verify = async (raw,api,expected) => {
  const snapshot=JSON.parse(raw)
  assert.deepEqual(snapshot.systemFolders,expected.folders)
  const cards=snapshot.cards.filter(row=>row.kind==='material')
  assert.deepEqual(cards.slice(0,4).map(row=>row.title),['甲','乙','丙','丁'])
  assert.equal(cards.length,expected.cards.length)
  assert.equal(new Set(cards.map(row=>row.id)).size,cards.length)
  const tree=await api.systemTree()
  assert.equal(tree.totals.cards,cards.length)
  assert.deepEqual(Array.from(tree.cards,r=>[r.id,r.containerId]),expected.cards.map(r=>[r.id,r.parent||r.folder]))
  for (const row of expected.cards) {
    const card=cards.find(c=>c.id===row.id)
    assert.equal(card.systemFolderId,row.folder)
    assert.equal(card.systemParentId,row.parent)
    assert.equal(card.systemPosition,row.position)
    assert.equal(card.folderId,snapshot.cards[0].folderId)
    assert.equal(card.parentId,null)
    const details=(await api.memoryTree(row.id,'system')).tree.rows
    assert.deepEqual(Array.from(details.filter(r=>r.role==='child'),r=>r.id),expected.cards.filter(r=>r.parent===row.id).map(r=>r.id))
  }
}

exports.remove = async (db,fixture) => {
  await pause()
  fixture.removal=db.zones.removeContainer('system',fixture.parent)
  assert.equal(fixture.removal.cards.length,4)
  assert.equal(fixture.removal.containers.length,2)
  const removed=expected(db)
  assert.deepEqual(removed.folders.map(row=>row.id),['system-folder:default'])
  assert.ok(removed.cards.every(card=>card.folder==='system-folder:default' && card.parent===null))
  return removed
}
exports.restore = async (db,fixture) => {
  await pause()
  db.zones.restoreContainer('system',fixture.removal)
  const restored=expected(db)
  assert.deepEqual(restored,fixture.original)
  return restored
}

// 体系场景的桌面操作和故障注入只使用体系目录、归属和父卡事件。
exports.prepare = async (db, study, card, mode) => {
  const fixture = await exports.seed(db, study, card.parentId, mode === '体系默认归属')
  fixture.mode = mode
  if (mode === '体系已删再恢复' || mode === '体系目录删除标记错位') {
    fixture.original = fixture.before
    fixture.before = await exports.remove(db, fixture)
    if (mode === '体系目录删除标记错位') {
      db.query('UPDATE system_folders SET deleted_at=NULL WHERE id=?').run(fixture.leaf)
    }
  } else if (mode === '体系位置错位') {
    db.query('UPDATE system_cards SET position=700 WHERE node_id=?').run(fixture.ids[2])
  }
  return fixture
}

exports.extend = async (db, fixture, StudyService) => {
  const {mode} = fixture
  if (mode === '体系目录删除' || mode === '体系目录删除后撤销') {
    fixture.original = fixture.before
    const removed = await exports.remove(db, fixture)
    if (mode === '体系目录删除') return removed
  }
  if (mode === '体系已删再恢复' || mode === '体系目录删除后撤销') return exports.restore(db, fixture)
  if (mode === '体系新增提取卡默认') return exports.add(db, await StudyService.create(db), fixture, false)
  const changed = await exports.change(db, fixture)
  if (mode === '体系新增提取卡嵌套') return exports.add(db, await StudyService.create(db), fixture, true)
  return changed
}
