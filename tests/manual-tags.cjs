// 用桌面标签入口构造多卡同名标签、移除与重新添加，再核对安卓离线详情。
const assert = require('node:assert/strict')
const topic = ['A/B','C++','日本語','重点','📚']
const cloze = ['复习','重点','题'.repeat(40)]
exports.seed = (study,db,id,review) => {
  const tags = review ? cloze : topic
  for (const tag of [...tags].reverse()) study.setCardTag(id,tag,true)
  study.setCardTag(id,'删除项',true)
  study.setCardTag(id,'删除项',false)
  study.setCardTag(id,'重点',true)
  assert.deepEqual(db.query('SELECT tag FROM node_tags WHERE node_id=? ORDER BY tag').all(id).map(row=>row.tag),tags)
}
exports.verify = async (raw,topicId,reviewId,leech) => {
  const {offlineApi} = require('./restore-offline.cjs')
  let saved = raw
  for (const [id,base] of [[topicId,topic],[reviewId,cloze]]) {
    if (!id) continue
    const tags = leech ? [...base,'leech'].sort() : base
    const api = offlineApi(saved, next => { saved = next })
    const {card} = await api.cardDetail(id)
    assert.deepEqual(Array.from(card.tags,row=>row.raw),tags)
    const labels = Array.from(card.tags,row=>row.label)
    assert.deepEqual(labels,tags)
    await api.saveCard(id,{tagsText:labels.join(' ')})
    const reopened = (await offlineApi(saved).cardDetail(id)).card
    assert.equal(reopened.revision,card.revision+1)
    assert.deepEqual(Array.from(reopened.tags,row=>row.raw),tags)
    assert.equal(reopened.content,card.content)
    assert.equal(reopened.answer,card.answer)
  }
}
