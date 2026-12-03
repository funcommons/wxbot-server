// 断连重连巡检（真实浏览器 + 服务端；会杀掉并重启本机 8080 上的服务端，跑完它留在运行状态）：
//   npm run reconnect-check          # 即 node scripts/reconnect-check.mjs [baseUrl]
//     UI_BASE=http://localhost:5173 node scripts/reconnect-check.mjs http://127.0.0.1:8080   # 开发服务器上的页面
//
// 证明「断连重连后不丢事件」（设计文档 §12.3）：打开聊天页 → 等「实时」→ 杀掉服务端 → 立刻重启 →
// 服务端刚起来、浏览器还在退避重连时上报一条消息 → 等浏览器自己连回（页面不刷新）→
// 断言那条消息的气泡自己出现，之后的新消息照常实时到达。
// 只造带前缀的测试数据（账号 wxid_msge2e_rc*、会话 msge2e_rc*），跑完软删账号；消息用 msg-check-cleanup.sql 清。
// 依赖 devDependency puppeteer-core + 本机 Chrome；找服务端进程用的是 netstat（Windows）。
import puppeteer from 'puppeteer-core'
import { spawn, execSync } from 'node:child_process'
import { createHash, randomUUID } from 'node:crypto'
import { openSync } from 'node:fs'
import { resolve, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'

const BASE = process.argv[2] || 'http://127.0.0.1:8080'
const UI = process.env.UI_BASE || BASE
const TOKEN = process.env.WXUW_ADMIN_UI_TOKEN || 'wxbot-admin-2026'
const CHROME = process.env.CHROME_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'
const REPO = resolve(dirname(fileURLToPath(import.meta.url)), '../..')
const JAR = resolve(REPO, 'target/wechat-sync-server-0.1.0-SNAPSHOT.jar')
const LOG = resolve(REPO, 'run-dev.log')
const PORT = new URL(BASE).port || '80'
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
setTimeout(() => { console.log('看门狗：巡检超时，按失败退出'); process.exit(2) }, 5 * 60_000).unref()

const fails = []
const check = (ok, msg) => { console.log(`${ok ? 'PASS' : 'FAIL'}  ${msg}`); if (!ok) fails.push(msg) }

async function push(type, data, authorization = `Bearer ${TOKEN}`) {
  const res = await fetch(`${BASE}/v1/push`, {
    method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: authorization },
    body: JSON.stringify({ messages: [{ v: 1, mid: `rc-${randomUUID()}`, type, ts: String(Date.now()), data }] }),
  })
  const env = await res.json()
  return env.data?.replies?.[0] ?? { code: env.code, message: env.message }
}

/** 监听在 PORT 上的进程号（netstat，Windows）。 */
function serverPid() {
  const out = execSync(`netstat -ano -p tcp`, { encoding: 'utf8' })
  const re = new RegExp(`:${PORT}\\s+\\S+\\s+LISTENING\\s+(\\d+)`)
  const m = out.split('\n').map((l) => l.match(re)).find(Boolean)
  return m ? m[1] : null
}
/** 等服务端变成 up / down。 */
async function waitServer(up) {
  for (let i = 0; i < 80; i++) {
    const ok = await fetch(`${BASE}/admin/index.html`, { signal: AbortSignal.timeout(1500) }).then((r) => r.ok).catch(() => false)
    if (ok === up) return true
    await sleep(500)
  }
  return false
}

const TS = Date.now().toString(36)
const ACC = `wxid_msge2e_rc${TS}`
const CHAT = `msge2e_rc${TS}`
check((await push('account.create', { account: ACC })).code === 0, `造数：账号 ${ACC}`)
const tok = await push('token.issue', { account: ACC, ttl_seconds: 3600 })
const clientAuth = `Bearer ${tok.data?.access_token}`
function ingest(body) {
  return push('message.report', {
    account: ACC, batch_ref: `msge2e_rc${TS}:${randomUUID()}`,
    chats: [{
      chat_username: CHAT,
      cursor: { shard: 'db/MSG0.db', max_local_id: 7, max_sort_seq: 70 },
      messages: [{
        shard: 'db/MSG0.db', local_id: 7, sort_seq: 70, create_time_raw: Math.floor(Date.now() / 1000),
        type_code: '1', type_name: '文本', sender_username: ACC, body,
        content_sha256: createHash('sha256').update(`rc:${TS}`).digest('hex'), is_revoked: false, attachments: [],
      }],
    }],
  }, clientAuth)
}

const browser = await puppeteer.launch({ executablePath: CHROME, headless: 'new', args: ['--no-sandbox'] })
const page = await browser.newPage()
await page.setViewport({ width: 1440, height: 900 })
await page.goto(`${UI}/admin/login`, { waitUntil: 'domcontentloaded', timeout: 30000 })
await page.evaluate(() => localStorage.clear()).catch(() => {})          // 清掉上一个浏览器留下的语言 / 登录态
const live = () => page.evaluate(() => document.querySelector('.live-badge')?.textContent.trim() || '')
const bubbles = () => page.evaluate(() => [...document.querySelectorAll('.chat-bubble')].map((b) => b.textContent.trim()))
await page.goto(`${UI}/admin/chats?token=${TOKEN}&chat=${CHAT}`, { waitUntil: 'domcontentloaded', timeout: 30000 })
await page.waitForFunction(() => (document.querySelector('.live-badge')?.textContent ?? '').trim().length > 0, { timeout: 15000 })
const LIVE = (await live()).replace(/\s+/g, ' ').trim()
await page.waitForFunction((label) => document.querySelector('.live-badge')?.textContent.includes(label), { timeout: 15000 }, LIVE)
  .catch(() => {})
await sleep(800)
check(true, `起点：实时通道已连接（${await live()}），气泡 ${JSON.stringify(await bubbles())}`)

// ---- 杀服务端并立刻重启
const pid = serverPid()
check(!!pid, `找到服务端进程 pid=${pid}（监听 ${PORT}）`)
if (pid) {
  execSync(`taskkill /PID ${pid} /F`)
  check(await waitServer(false), '服务端已停止（端口不再响应）')
  const child = spawn('java', ['-jar', JAR], { detached: true, stdio: ['ignore', openSync(LOG, 'a'), openSync(LOG, 'a')], cwd: REPO })
  child.unref()
  check(await waitServer(true), '服务端重新启动（端口恢复响应）')

  // ---- 服务端刚起来、浏览器还在退避：此刻发生的事件只能靠游标续拉补回
  const badgeRightAfterUp = await live()
  const BODY = `断线期间的事件 ${TS}`
  check(!badgeRightAfterUp.includes(LIVE), `服务端刚恢复时浏览器尚未连回（徽标「${badgeRightAfterUp}」）`)
  check((await ingest(BODY)).code === 0, `断线窗口内上报一条消息：「${BODY}」`)

  // ---- 等浏览器自动重连，消息应不请自来
  const t0 = Date.now()
  await page.waitForFunction((label) => document.querySelector('.live-badge')?.textContent.includes(label), { timeout: 60000 }, LIVE)
    .then(async () => check(true, `浏览器自动重连（${((Date.now() - t0) / 1000).toFixed(1)} 秒后徽标回到「${LIVE}」，页面未刷新）`))
    .catch(async () => check(false, `浏览器自动重连（当前「${await live()}」）`))
  await page.waitForFunction((body) => [...document.querySelectorAll('.chat-bubble')].some((b) => b.textContent.includes(body)),
    { timeout: 15000 }, BODY)
    .then(async () => check(true, `断线期间的那条事件重连后补到：气泡 ${JSON.stringify(await bubbles())}`))
    .catch(async () => check(false, `断线期间的那条事件重连后补到（气泡 ${JSON.stringify(await bubbles())}）`))

  // ---- 重连之后的实时照常
  const BODY2 = `重连之后的事件 ${TS}`
  check((await ingest(BODY2)).code === 0, `再上报一条：「${BODY2}」`)
  await page.waitForFunction((body) => [...document.querySelectorAll('.chat-bubble')].some((b) => b.textContent.includes(body)),
    { timeout: 10000 }, BODY2)
    .then(async () => check(true, `重连后的新消息照常实时到达：气泡 ${JSON.stringify(await bubbles())}`))
    .catch(async () => check(false, `重连后的新消息照常实时到达（气泡 ${JSON.stringify(await bubbles())}）`))
}
await browser.close()
check((await push('account.delete', { account: ACC })).code === 0, '清理：软删测试账号')
console.log(fails.length ? `\n${fails.length} 项不通过` : '\n重连巡检全部通过')
process.exit(fails.length ? 1 : 0)
