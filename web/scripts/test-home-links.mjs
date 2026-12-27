// Run after npm run build. An isolated browser uses only in-memory task fixtures.
import {createRequire} from 'node:module'
import {resolve,sep} from 'node:path'
import {existsSync} from 'node:fs'
import assert from 'node:assert/strict'
const {chromium}=createRequire(import.meta.url)(process.env.PLAYWRIGHT_CORE || 'playwright-core')
const b=await chromium.launch({channel:'chrome',headless:true})
const host='http://127.0.0.1:8081',root=resolve('dist')
try {
  for (const scope of ['COMPANY','PERSONAL']) {
    const p=await b.newPage({serviceWorkers:'block'})
    p.setDefaultTimeout(7000)
    const saved=[],errors=[]
    const user={id:1,username:'demo',nickname:'测试'}
    p.on('pageerror',e=>errors.push(e.message))
    await p.addInitScript(user=>localStorage.setItem('worktrace:user',JSON.stringify({token:'',user})),user)
    await p.route('**/*',async r=>{
      const req=r.request(),url=new URL(req.url()),q=url.pathname
      if(url.origin!==host)return r.abort()
      if(q.startsWith('/api/')){
        let data=[]
        if(q.endsWith('/me')||q.endsWith('/info'))data=user
        if(q.endsWith('/tasks/scroll')){
          const taskScope=url.searchParams.get('taskScope')
          data={records:[{id:taskScope==='PERSONAL'?42:31,title:'联调'+taskScope,taskScope,status:0,isKey:1,priority:1,progress:0}],hasMore:false}
        }
        if(q.endsWith('/tasks')&&req.method()==='POST'){
          saved.push(req.postDataJSON())
          data={...saved.at(-1),id:77}
        }
        return r.fulfill({json:{code:200,data}})
      }
      const file=resolve(root,req.resourceType()==='document'?'index.html':'.'+q)
      return file.startsWith(root+sep)&&existsSync(file)?r.fulfill({path:file}):r.abort()
    })
    async function home(){
      await p.goto(host)
      if(scope==='PERSONAL') await p.locator('.scope-bar .el-segmented').getByText('个人任务').click()
      await p.locator('.focus-name .title').filter({hasText:'联调'+scope}).waitFor()
    }
    await home()
    await p.locator('.focus-name .title').first().click()
    await p.locator('.el-drawer').filter({hasText:'联调'+scope}).waitFor()
    assert.equal(p.url(),host+'/tasks')
    for(const submit of [false,true]){
      await home()
      await p.getByRole('button',{name:'新增任务'}).first().click()
      const box=p.locator('.el-message-box')
      await box.locator('input').fill('测试新增')
      await box.getByText(submit?'创建':'取消',{exact:true}).click()
      await box.waitFor({state:'hidden'})
      if(submit)await p.getByText('测试新增',{exact:true}).first().waitFor()
      assert.equal(saved.length,Number(submit))
      assert.equal(p.url(),host+'/tasks')
    }
    assert.equal(saved[0].taskScope,scope)
    assert.equal(saved[0].title,'测试新增')
    assert.deepEqual(errors,[])
    console.log(scope,'detail + cancel + create PASS')
    await p.close()
  }
}finally{await b.close()}
