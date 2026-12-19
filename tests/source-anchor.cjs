// 通过桌面真实选区建卡。重复文字选第二处，来源与待办父卡可不同。
const assert = require('node:assert/strict')
const quote = '短句/😀'
function capture(db, study, fixture, kind, allowFirst = false) {
  const source = db.getNode(fixture.source)
  const text = fixture.answer ? source.answer : source.content
  const from = allowFirst ? text.indexOf(quote) : text.lastIndexOf(quote)
  if (!allowFirst) assert.ok(from > text.indexOf(quote))
  const section = fixture.answer ? 'answer' : undefined
  const card = db.create({
    kind, title: kind === 'material' ? '摘录' : '摘录主题',
    parentId: fixture.parent, sourceId: source.id, revision: source.revision,
    from, to: from + quote.length, ...(section ? {section} : {}),
  }).node
  study.register(card.id)
  assert.equal(card.sourceId, source.id)
  assert.equal(card.anchor.start, from)
  return {id: card.id, source: source.id, parent: fixture.parent, anchor: card.anchor}
}

exports.prepare = (db, study, root, mode) => {
  const answer = mode === '来源单选答案'
  const text = '开头😀' + quote + '中段'.repeat(25) + quote + '结束'
  const source = db.create({kind:'topic', title:'原文', parentId:root.id,
    content: answer ? '问题' : text, answer: answer ? text : ''}).node
  study.register(source.id)
  const fixture = {mode, source: source.id, parent: answer ? root.id : source.id, answer, before: []}
  if (mode !== '来源单选新增') fixture.before.push(capture(db, study, fixture, 'material'))
  if (mode === '来源单选多段') {
    const current = db.getNode(source.id)
    const at = current.content.lastIndexOf(quote)
    const next = current.content.slice(0, at + 1) + 'X' + current.content.slice(at + 1)
    db.save({id: current.id, revision: current.revision, content: next, answer: current.answer})
    const remapped = db.getNode(fixture.before[0].id).anchor
    assert.equal(remapped.quote, quote)
    assert.equal(remapped.ranges.length, 2)
    fixture.before[0].anchor = remapped
  }
  if (mode === '来源单选印记错位') {
    const row = fixture.before[0]
    db.query('UPDATE nodes SET anchor=? WHERE id=?').run(JSON.stringify({...row.anchor, stamp:'wrong'}), row.id)
  }
  return fixture
}

exports.extend = async (db, fixture, StudyService) => {
  let before = fixture.before
  if (fixture.mode === '来源单选改原文') {
    const current = db.getNode(fixture.source)
    const at = current.content.lastIndexOf(quote)
    const next = current.content.slice(0, at + 1) + 'X' + current.content.slice(at + 1)
    db.save({id: current.id, revision: current.revision, content: next, answer: current.answer})
    const remapped = db.getNode(fixture.before[0].id).anchor
    assert.equal(remapped.quote, quote)
    assert.equal(remapped.ranges.length, 2)
    before = fixture.before.map(row => ({...row, anchor: row.id === fixture.before[0].id ? remapped : row.anchor}))
  }
  const allowFirst = fixture.mode === '来源单选多段' || fixture.mode === '来源单选改原文'
  const added = capture(db, await StudyService.create(db), fixture, 'topic', allowFirst)
  return [...before, added]
}

exports.verify = async (raw, api, expected) => {
  const {cards} = JSON.parse(raw)
  assert.equal(cards.length, 2 + expected.length)
  for (const row of expected) {
    const card = cards.find(item => item.id === row.id)
    assert.equal(card.parentId, row.parent)
    assert.equal(card.sourceId, row.source)
    assert.deepEqual(card.anchor, row.anchor)
    assert.equal(card.content, quote)
    const tree = (await api.memoryTree(card.id, 'todo')).tree.rows
    assert.equal(Array.from(tree).filter(r => r.role === 'parent').at(-1).id, row.parent)
  }
}
