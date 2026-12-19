// 同一提取卡在待办树和体系树使用不同的直属父卡。按桌面存储字段核对两条路径。
const assert = require('node:assert/strict')
function create(db, study, parentId, title, kind = 'material') {
  const card = db.create({kind, title, parentId, content: title + '正文'}).node
  study.register(card.id)
  return card.id
}
function expected(db) {
  return db.query("SELECT id, title, parent_id AS parent, folder_id AS folder, position FROM nodes WHERE kind <> 'folder'").all()
}
exports.home = (db, mode) => {
  const base = db.ensureDefaultFolder()
  if (mode === '待办父子新增') return base
  const upper = db.create({kind:'folder', title:'外层', parentId:base}).node.id
  return db.create({kind:'folder', title:'内层', parentId:upper}).node.id
}
exports.prepare = (db, study, card, mode) => {
  let parent = card.id
  if (mode !== '待办父子新增') {
    const a = create(db, study, parent, '甲')
    const b = create(db, study, a, '乙')
    parent = create(db, study, b, '丙')
    db.zones.moveCards('system', [parent], a)
    if (mode === '待办父子归属错位') db.query('UPDATE nodes SET folder_id=? WHERE id=?').run(db.ensureDefaultFolder(),parent)
  }
  return {parent, before: expected(db)}
}
exports.extend = async (db, fixture, StudyService) => {
  const study = await StudyService.create(db)
  const next = create(db, study, fixture.parent, '丁', 'topic')
  create(db, study, next, '戊')
  return expected(db)
}
exports.verify = async (raw, api, rows) => {
  const {cards, folders} = JSON.parse(raw)
  if (rows.some(row => row.title === '甲')) {
    const inner = folders.find(f => f.title === '内层')
    assert.equal(inner.parentId, folders.find(f => f.title === '外层').id)
    assert.ok(cards.every(card => card.folderId === inner.id))
  }
  assert.equal(cards.length, rows.length)
  const ids = new Map(rows.map(row => [row.id, row]))
  for (const row of rows) {
    const card = cards.find(c => c.id === row.id)
    assert.equal(card.folderId, row.folder)
    assert.equal(card.position, row.position)
    assert.equal(card.parentId, ids.has(row.parent) ? row.parent : null)
    const ancestors = []
    let current = row
    while (ids.has(current.parent)) {
      current = ids.get(current.parent)
      ancestors.unshift(current.id)
    }
    const parents = async branch => Array.from((await api.memoryTree(row.id, branch)).tree.rows)
      .filter(item => item.role === 'parent').map(item => item.id)
    assert.deepEqual(await parents('todo'), ancestors)
    if (card.kind === 'material') {
      assert.deepEqual(await parents('system'), row.title === '丙' ? [rows.find(r => r.title === '甲').id] : [])
    }
  }
}
