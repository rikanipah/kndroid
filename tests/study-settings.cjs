// 通过桌面正式设置入口保存全局参数，检查同步字段和仅本机偏好能否分开处理。
const assert = require('node:assert/strict')
const retired = { prerequisiteReadingDays:97, masteryReps:9, priorityRatio:0.3,
  studyMode:'mixed', fsrsPerCycle:5, readingPerCycle:3 }

// 旧库本地行可能同时保留有效覆盖和已废弃字段，另有仅含旧键的默认组和待办目录。
exports.legacy = (db,parent,folder,initial) => {
  const legacy = {...retired,readingPerDay:0,buryNew:false,buryReview:true,buryLearning:false}
  const current = db.getSetting('studySettings')
  db.setSetting('studySettings',{...current,...retired})
  const row = db.query('SELECT overrides FROM deck_settings WHERE folder_id=?').get(parent)
  const active = JSON.parse(row.overrides)
  db.query('UPDATE deck_settings SET overrides=? WHERE folder_id=?').run(JSON.stringify({...legacy,...active}),parent)
  for(const id of [folder,'review-deck:default']){
    db.query('INSERT INTO deck_settings(folder_id,overrides,updated_at) VALUES(?,?,?)').run(id,JSON.stringify(legacy),100)
  }
  if(initial)return
  const decks=db.deckSync.snapshots('fixture')
  assert.equal(decks.length,2)
  assert.deepEqual(decks.find(v=>v.key==='deckOverrides:'+parent).value,active)
  const settings=db.exportSyncedSettings('fixture')
  assert.equal(settings.find(v=>v.key==='readingPerDay').value,9)
  assert.ok(settings.every(v=>!Object.hasOwn(retired,v.key)))
}
async function save(study, edits) {
  const {settings, shortcuts} = study.config()
  await study.saveConfig({settings:{...settings,...edits},shortcuts})
}
exports.setup = async (study, db, initial) => {
  await save(study, {
    dayStartHour: 6, readingPerDay: 9, readingInitialDays: 1.5, readingLaterDays: 4,
    learnAheadMinutes: 42, reviewFuzz: false, leechThreshold: 11, reviewOrder: 'due',
    easyDays: [1,1,1,1,1,.6,.8], fontSize: 31, customCss: '.pc-only{}'
  })
  assert.equal(db.getSetting('studySettings').fontSize,31)
  assert.ok(db.query('SELECT count(*) AS n FROM settings_meta').get().n >= 9)
  if (initial) db.query('DELETE FROM settings_meta').run()
}
exports.change = study => save(study,{
  dayStartHour: 5, readingPerDay: null, readingLaterDays: 7, learnAheadMinutes: 20,
  reviewFuzz: true, leechThreshold: 14, reviewOrder: 'forgetting', readingPendingDays: 3
})

exports.verifyConfig = async (api,id,expected) =>{
 const got=await api.deckConfig({id})
 for(const key of ['overrides','inherited','effective','inheritedFrom','path']){
  assert.deepEqual(JSON.parse(JSON.stringify(got[key])),expected[key],key)
 }
}
