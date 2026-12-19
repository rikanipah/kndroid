// 使用独立临时库，每次重开都新建 JVM 和 SQLite 连接。进程中断时连接关闭触发 SQLite 回滚。
const assert = require('node:assert/strict')
const { test } = require('node:test')
const { once } = require('node:events')
const { spawn } = require('node:child_process')
const { mkdtempSync, rmSync } = require('node:fs')
const { DatabaseSync } = require('node:sqlite')
const { join } = require('node:path')

test('本机整库快照、提交前中断、重开及反向恢复',async t=>{
  const dir=mkdtempSync(join(require('node:os').tmpdir(),'mobile-rollback-'))
  t.after(()=>rmSync(dir,{recursive:true,force:true}))
  for(const step of ['seed','crash','restore','reverse','reopen']){
    const db=new DatabaseSync(join(dir,'mobile.sqlite'))
    const child=spawn('java',['-Dfile.encoding=UTF-8','-Dstdout.encoding=UTF-8','-Dstderr.encoding=UTF-8',
      '-cp',process.env.LOOP_CP,'com.incremental.reading.RecoveryTestKt',dir,step],{stdio:['pipe','pipe','inherit']})
    try {
      const done=once(child,'exit')
      for await (const line of require('node:readline').createInterface({input:child.stdout})){
        const {sql,args}=JSON.parse(line),stmt=db.prepare(sql)
        const query=/^(SELECT|PRAGMA)/.test(sql)
        if(query) stmt.setReturnArrays(true)
        const result=query ? {rows:stmt.all(...args)} : stmt.run(...args)
        child.stdin.write(JSON.stringify(result)+'\n')
      }
      assert.equal((await done)[0],step==='crash'?73:0,step)
      if(step==='crash'){
        assert.equal(db.isTransaction,true)
        assert.equal(db.prepare('SELECT event_id FROM sync_pending').get().event_id,'A')
      }else assert.equal(db.isTransaction,false)
    } finally {
      if(child.exitCode===null)child.kill()
      db.close()
    }
  }
})
