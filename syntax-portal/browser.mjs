// Invoked exclusively by portalBrowser after Spring has bound the fixed port.
import assert from 'node:assert/strict'
import { once } from 'node:events'
import { chromium } from 'playwright'

async function fixture(command) {
  const ack = once(process.stdin,'data')
  process.stdin.resume()
  console.log(command)
  await ack
  process.stdin.pause()
}
await fixture('bound')
const browser = await chromium.launch()
try {
  const page = await browser.newPage({viewport:{width:1280,height:800}})
  let violations = 0
  page.on('console', message => {
    if (/Content Security Policy/i.test(message.text())) violations++
  })
  page.setDefaultTimeout(8000)
  const click = name => page.getByRole('button',{name,exact:true}).click()
  const show = text => page.getByText(text,{exact:true}).waitFor()
  const login = '使用 GitHub 登录'
  async function check(expected) {
    const status = await page.evaluate(async () => {
      const res = await fetch('/api/admin/v1/overview',{headers:{Accept:'application/json'}})
      const data = await res.json()
      return [res.status, !!data.budget]
    })
    assert.deepEqual(status,[expected,expected===200])
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth))
  }
  async function unlock() {
    await fixture('issue')
    await page.getByLabel('一次性口令').fill('0123456789abcdef01234567')
    await click('验证并查看概览')
    await show('尚未设置模型')
    await check(200)
  }
  await page.goto('http://127.0.0.1:18765/manage/')
  await show(login)
  await check(401)
  await page.context().clearCookies()
  let loginPosts = 0
  page.on('request', req => {
    if (req.method()==='POST' && req.url().endsWith('/api/admin/v1/login')) loginPosts++
  })
  await click(login)
  await show('登录会话已失效，请重新点击登录。')
  await show(login)
  await check(401)
  assert.equal(loginPosts,1)
  await click(login)
  await show('当前账号无管理权限')
  assert.equal(loginPosts,2)
  await check(403)
  await click('退出')
  await show(login)
  await check(401)
  console.error('W01 guest 401, regular 403 no budget, logout 401')
  await fixture('admin')
  await click(login)
  await show('二次验证')
  await check(403)
  await unlock()
  await page.setViewportSize({width:360,height:780})
  await check(200)
  await click('锁定')
  await show('二次验证')
  await check(403)
  await unlock()
  await fixture('expire')
  await click('刷新')
  await show('二次验证')
  await check(403)
  await unlock()
  console.error('W01 admin 403→200, lock 403→200, +300s 403→200, desktop/mobile fit')
  await page.context().setOffline(true)
  await click('刷新')
  await show('连接异常')
  assert.equal(await page.getByText('今日全站预算').count(),0)
  await page.context().setOffline(false)
  await click('重新连接')
  await show('尚未设置模型')
  await page.goto(new URL('/',page.url()).href)
  await page.getByRole('link',{name:'管理后台'}).click()
  await page.getByRole('link',{name:'模型管理'}).click()
  for (const [index,button] of ['保存草稿','替换密钥'].entries()) {
    const input=page.getByLabel('API Key')
    await input.fill('sk-browser-fixture-0123456789'+index)
    const reply=page.waitForResponse(r=>r.request().method()==='POST' && r.url().includes('/api/admin/v1/models'))
    await click(button)
    const response=await reply
    assert.equal(response.status(),200)
    assert.equal((await response.json()).version,index+1)
    assert.ok(!(await response.text()).includes('browser-fixture'))
    await show('草稿已保存，尚未验证。')
    assert.equal(await input.inputValue(),'')
    assert.ok(await page.evaluate(()=>!JSON.stringify([localStorage,sessionStorage]).includes('browser-fixture')))
    await check(200)
    await page.reload()
    await show('替换密钥')
  }
  await page.getByRole('link',{name:'返回概览'}).click()
  await page.getByRole('heading',{name:'需要核对积分与预算',exact:true}).waitFor()
  await page.getByRole('link',{name:'积分与预算'}).click()
  await page.getByLabel('每人每日积分').fill('900')
  await page.getByLabel('其中追问上限').fill('400')
  await page.getByLabel('全站每日预算（元）').fill('1.000001')
  await click('保存预算与限流')
  await show('已保存，服务范围未变。')
  await page.reload()
  await show('已暂停')
  assert.equal(await page.getByLabel('全站每日预算（元）').inputValue(),'1.000001')
  assert.equal(await page.getByRole('button',{name:'仅本人试用'}).isEnabled(),false)
  await page.getByLabel('每人每日积分').fill('')
  await click('暂停新请求')
  await show('已暂停新请求。')
  await check(200)
  console.error('W02–W03 draft, rotate, budget, reload, blocked activation, pause')
  await click('退出')
  await show(login)
  await check(401)
  assert.equal(violations,0)
  console.error('W01 offline hidden, recovered, logout 401, CSP clean')
} finally { await browser.close() }
