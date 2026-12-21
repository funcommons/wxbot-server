// 管理台「消息化接口」端到端探针（需服务端已运行 + 已 deploy 当前构建）：
//   node scripts/msg-check.mjs [baseUrl] [--with-limit]
//   UI_BASE=http://localhost:5173 node scripts/msg-check.mjs http://127.0.0.1:8080   # 页面取开发服务器上的（接口仍是 baseUrl）
// 验证管理台确实只通过 POST /v1/push、POST /v1/pull、GET /v1/ws 三个入口工作，以及实时刷新：
//   1. 登录页用一条 account.list 校验令牌；2. 概览 9 个查询合并成 1 次推送，入库趋势图 14 天（含表格视图 / 悬停明细）；
//   3. WebSocket 连上后请求帧改走连接（不再发 HTTP）；4. 全站巡览没有任何旧 REST 调用、没有报错提示；
//   5. 聊天页：新消息入库 → 气泡与会话摘要自动出现；6. 任务页：状态变化自动刷新；
//   7. 聊天页显示名：整页的用户名合成一条 contact.list（usernames 批量精确匹配），群成员照样解析；
//      第一条 contact.list 被限流（页面里模拟 10500）时先回退 wxid、不报错、不重发，等够了再补齐；
//   8. 概览取不到数时的样子（页面里模拟 10900）：首屏取不到 → 原地说明 + 重试，不摆 0 和空表；
//      只有入库趋势那一条取不到 → 其余照常；再重试 → 图出来；
//   9. --with-limit：真把限流额度打满再走一遍第 7 项的最后一步（约多 70 秒；窗口里压着一分钟内别的探针留下的旧请求时，
//      先等最旧的一批出窗再打满，最多三次，最多再多半分钟）。放在最后：打满之后 contact.list 的额度要再过近一分钟才恢复，
//      排在它后面的探针会被真限流误伤。
// 任一项不通过 → exit 1。依赖 devDependency puppeteer-core + 本机 Chrome。
// 测试数据统一带 msge2e_ 前缀（账号 / 会话 / 消费者 / 任务），结束时通过接口删除账号与消费者；
// 消息与任务没有删除接口，要清库里的行用 scripts/msg-check-cleanup.sql（只按这些前缀删）。
import puppeteer from 'puppeteer-core'
import { createHash, randomUUID } from 'node:crypto'
import { mkdirSync } from 'node:fs'
import { resolve, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'

const BASE = process.argv.slice(2).find((a) => !a.startsWith('--')) || 'http://127.0.0.1:8080'
const UI = process.env.UI_BASE || BASE            // 页面从哪里取：缺省就是服务端自己（打包后的界面）
const WITH_LIMIT = process.argv.includes('--with-limit')
const TOKEN = process.env.WXUW_ADMIN_UI_TOKEN || 'wxbot-admin-2026'
const CHROME = process.env.CHROME_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'
const SHOTS = resolve(dirname(fileURLToPath(import.meta.url)), '../.shots')

const fails = []
const check = (ok, msg) => { console.log(`${ok ? 'PASS' : 'FAIL'}  ${msg}`); if (!ok) fails.push(msg) }
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const parse = (s) => { try { return JSON.parse(s) } catch { return null } }
setTimeout(async () => {            // 看门狗：正常一两分钟跑完，--with-limit 再多 70 秒；到点先收掉浏览器再退出
  console.log('watchdog：探针超时')
  await browser.close().catch(() => {})
  process.exit(2)
}, 360000).unref()

const TS = Date.now().toString(36)
const ACC = `wxid_msge2e_${TS}`
const CHAT = `msge2e_${TS}`

// ---------------------------------------------------------------- 服务端造数（也走消息化接口）

/** 推送一条，返回回执。 */
async function push(type, data, authorization = `Bearer ${TOKEN}`) {
  const res = await fetch(`${BASE}/v1/push`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: authorization },
    body: JSON.stringify({ messages: [{ v: 1, mid: `e2e-${randomUUID()}`, type, ts: String(Date.now()), data }] }),
  })
  const env = await res.json()
  return env.data?.replies?.[0] ?? { code: env.code, message: env.message }
}

const created = await push('account.create', { account: ACC, hostname: 'msg-check' })
check(created.code === 0, `造数：注册测试账号 ${ACC}（${created.code} ${created.message ?? ''}）`)
const issued = await push('token.issue', { account: ACC, ttl_seconds: 3600 })
check(issued.code === 0, `造数：签发 client 令牌（${issued.code} ${issued.message ?? ''}）`)
const clientAuth = `Bearer ${issued.data?.access_token}`
const consumer = await push('consumer.create', { name: `msge2e_${TS}`, enable_poll: true, enable_webhook: false })
check(consumer.code === 0, `造数：注册测试消费者（${consumer.code} ${consumer.message ?? ''}）`)

let localId = Math.floor(Math.random() * 1_000_000)
/** 以 client 身份上报一条新消息（缺省发到测试会话 CHAT、发送者是测试账号自己）。 */
async function ingest(body, chat = CHAT, sender = ACC) {
  localId += 1
  return push('message.report', {
    account: ACC, batch_ref: `msge2e_${TS}_${localId}`,
    chats: [{
      chat_username: chat,
      cursor: { shard: 'db/MSG0.db', max_local_id: localId, max_sort_seq: localId * 10 },
      messages: [{
        shard: 'db/MSG0.db', local_id: localId, sort_seq: localId * 10, create_time_raw: Math.floor(Date.now() / 1000),
        type_code: '1', type_name: '文本', sender_username: sender, body,
        content_sha256: createHash('sha256').update(`${localId}:${chat}`).digest('hex'),
        is_revoked: false, attachments: [],
      }],
    }],
  }, clientAuth)
}

// ---------------------------------------------------------------- 浏览器

const browser = await puppeteer.launch({ executablePath: CHROME, headless: 'new', args: ['--no-sandbox'] })
const page = await browser.newPage()
await page.setViewport({ width: 1680, height: 1050 })

const http = []                       // /v1/ 下的 HTTP 请求
const sent = []                       // WebSocket 发出的帧
const received = []                   // WebSocket 收到的帧
const wsUrls = []                     // 打开过的 WebSocket（整页重载会各开一条）
page.on('request', (r) => {
  const url = new URL(r.url())
  if (url.pathname.startsWith('/v1/')) http.push({ method: r.method(), path: url.pathname, post: r.postData() })
})
// 帧抓取走 CDP 的 Network 域（puppeteer-core 25 起 page.on('websocket') 不再触发）
const cdp = await page.createCDPSession()
await cdp.send('Network.enable')
cdp.on('Network.webSocketCreated', (e) => wsUrls.push(e.url))
cdp.on('Network.webSocketFrameSent', (e) => { if (e.response.opcode === 1) sent.push(parse(e.response.payloadData)) })
cdp.on('Network.webSocketFrameReceived', (e) => { if (e.response.opcode === 1) received.push(parse(e.response.payloadData)) })
page.on('dialog', (d) => d.dismiss().catch(() => {}))
const pageErrors = []
page.on('pageerror', (e) => pageErrors.push(String(e)))

const goto = async (path) => {
  await page.goto(`${UI}/admin${path}`, { waitUntil: 'domcontentloaded', timeout: 30000 })
}
const inApp = async (path) => {       // SPA 内跳转（不整页重载，连接保持）
  await page.evaluate((p) => {
    history.pushState({}, '', `/admin${p}`)
    window.dispatchEvent(new PopStateEvent('popstate'))
  }, path)
  await sleep(1500)
}
const errorToasts = () => page.evaluate(() =>
  [...document.querySelectorAll('.el-message--error')].map((el) => el.textContent.trim()))
const liveText = () => page.evaluate(() => document.querySelector('.live-badge')?.textContent.trim() || '')

try {
  // 1) 登录页：固定令牌 → 一条 account.list 校验 → 进入概览
  await goto('/login')
  await page.waitForSelector('input[type="password"]', { timeout: 15000 })
  await page.type('input[type="password"]', 'not-the-token')
  await Promise.all([
    page.waitForSelector('.el-message--error', { timeout: 10000 }).catch(() => {}),
    page.keyboard.press('Enter'),
  ])
  const badToasts = await errorToasts()
  check(badToasts.length > 0 && page.url().includes('/login'), `错误令牌被拒绝并留在登录页（${badToasts[0] ?? '无提示'}）`)
  await page.evaluate(() => document.querySelectorAll('.el-message').forEach((el) => el.remove()))
  const loginPushes = http.filter((h) => h.path === '/v1/push')
  check(loginPushes.length === 1 && parse(loginPushes[0].post).messages[0].type === 'account.list',
    '登录校验走推送（一条 account.list）')

  await page.evaluate(() => { const el = document.querySelector('input[type="password"]'); el.value = ''; })
  await page.click('input[type="password"]', { clickCount: 3 })
  await page.keyboard.press('Backspace')
  await page.type('input[type="password"]', TOKEN)
  await page.keyboard.press('Enter')
  await page.waitForFunction(() => location.pathname.endsWith('/dashboard'), { timeout: 15000 })
    .then(() => check(true, '正确令牌登录后进入概览'))
    .catch(() => check(false, '正确令牌登录后进入概览'))

  // 2) 概览：9 个查询 1 次推送（ingest_batch.list 只有概览会发，按它定位，避免与登录请求抢时序）
  await page.waitForSelector('.upd-note', { timeout: 15000 }).catch(() => {})
  const dashPushes = http.filter((h) => h.path === '/v1/push'
    && (parse(h.post)?.messages ?? []).some((m) => m.type === 'ingest_batch.list'))
  const dashTypes = dashPushes.map((h) => parse(h.post)?.messages?.map((m) => m.type) ?? []).flat()
  check(dashTypes.length === 9 && new Set(dashTypes).size === 9, `概览 9 个查询合并成 ${dashPushes.length} 次推送（${dashTypes.join(' ')}）`)
  const cards = await page.evaluate(() => [...document.querySelectorAll('.stat-value')].map((el) => el.textContent.trim()))
  check(cards.length === 6 && cards.every((v) => /^\d+$/.test(v)), `概览 6 张统计卡（${cards.join(' / ')}）`)

  // 入库趋势图：一根柱一天、共 14 天，最后一天是今天；取数按浏览器所在时区切天
  await page.waitForSelector('.ingest-trend .trend-col', { timeout: 15000 }).catch(() => {})
  const now = new Date()
  const today = `${String(now.getMonth() + 1).padStart(2, '0')}-${String(now.getDate()).padStart(2, '0')}`
  const trend = await page.evaluate(() => {
    const card = document.querySelector('.ingest-trend')
    const cols = [...card.querySelectorAll('.trend-col')]
    const plot = card.querySelector('.trend-plot')
    return {
      cols: cols.length,
      widths: [...new Set(cols.map((c) => Math.round(c.querySelector('.trend-bar')?.getBoundingClientRect().width ?? 0)))],
      role: plot?.getAttribute('role') ?? '',
      label: plot?.getAttribute('aria-label') ?? '',
      xlabels: [...card.querySelectorAll('.trend-xlabel')].map((x) => x.textContent.trim()),
    }
  })
  const daily = dashPushes.flatMap((h) => parse(h.post)?.messages ?? []).find((m) => m.type === 'statistic.daily')
  check(trend.cols === 14 && trend.xlabels.length === 14 && trend.xlabels[13] === today,
    `概览入库趋势图 14 天（${trend.xlabels[0]} … ${trend.xlabels[13]}，最后一天是今天 ${today}）`)
  check(daily?.data?.days === 14 && daily?.data?.tz_offset_minutes === -now.getTimezoneOffset(),
    `趋势图的取数按浏览器时区切天（statistic.daily days=${daily?.data?.days} tz_offset_minutes=${daily?.data?.tz_offset_minutes}）`)
  check(trend.widths.length === 1 && trend.widths[0] > 0 && trend.widths[0] <= 24 && trend.role === 'img' && /14 天/.test(trend.label),
    `趋势图的柱宽 ${trend.widths.join('/')}px（不超过 24），整张图是一张有名称的图（${trend.label.slice(0, 22)}…）`)
  // 悬停某一天 → 当天明细；切到表格 → 14 行、第一行是今天；切回图表
  await page.evaluate(() => document.querySelectorAll('.ingest-trend .trend-col')[2]
    .dispatchEvent(new PointerEvent('pointerenter')))
  await sleep(250)
  const tip = await page.evaluate(() => document.querySelector('.ingest-trend .trend-tip')?.innerText.replace(/\s+/g, ' ').trim() ?? '')
  check(/新入库/.test(tip) && /重复合并/.test(tip) && /批次/.test(tip), `悬停趋势图的一天给出当天明细（${tip}）`)
  await page.evaluate(() => [...document.querySelectorAll('.ingest-trend [role="radio"]')].find((b) => b.textContent.includes('表格'))?.click())
  await sleep(500)
  const trendTable = await page.evaluate(() => ({
    rows: document.querySelectorAll('.ingest-trend .el-table__body tr').length,
    first: document.querySelector('.ingest-trend .el-table__body tr')?.innerText.replace(/\s+/g, ' ').trim() ?? '',
  }))
  check(trendTable.rows === 14 && trendTable.first.includes('今天'), `趋势图切到表格视图：14 行，第一行是今天（${trendTable.first.slice(0, 44)}）`)
  await page.evaluate(() => [...document.querySelectorAll('.ingest-trend [role="radio"]')].find((b) => b.textContent.includes('图表'))?.click())
  await sleep(300)
  check(await page.evaluate(() => document.querySelectorAll('.ingest-trend .trend-col').length === 14), '趋势图切回图表视图')

  // 3) 实时通道：连上后请求帧走 WebSocket
  await page.waitForFunction(() => document.querySelector('.live-badge')?.textContent.includes('实时'), { timeout: 15000 })
    .then(() => check(true, `顶栏实时徽标显示已连接（${wsUrls.filter((u) => u.endsWith('/v1/ws')).join(' ')}）`))
    .catch(async () => check(false, `顶栏实时徽标显示已连接（实际「${await liveText()}」）`))
  // 开发服务器另有一条热更新连接（/admin/），只看消息接口自己的
  const msgSockets = wsUrls.filter((u) => u.endsWith('/v1/ws'))
  check(msgSockets.length === 1 && !msgSockets[0].includes('token'),
    'WebSocket 只连 /v1/ws 一条，令牌不进 URL')
  check(sent[0]?.type === 'session.open' && typeof sent[0]?.data?.token === 'string',
    '首帧是 session.open（令牌在帧里，不进 URL）')
  check(sent.some((f) => f?.type === 'pull' && f.data?.stream === 'event'), '事件流长轮询已挂起（pull stream=event）')

  const httpBefore = http.filter((h) => h.path === '/v1/push').length
  const sentBefore = sent.length
  await page.evaluate(() => [...document.querySelectorAll('button')].find((b) => b.textContent.includes('刷新数据'))?.click())
  await sleep(1500)
  const newHttp = http.filter((h) => h.path === '/v1/push').length - httpBefore
  const newFrames = sent.slice(sentBefore).filter((f) => f && f.type !== 'pull')
  check(newHttp === 0 && newFrames.length >= 8,
    `连接可用时点「刷新数据」：HTTP 推送 ${newHttp} 次，WebSocket 请求帧 ${newFrames.length} 条`)
  mkdirSync(SHOTS, { recursive: true })
  await page.screenshot({ path: resolve(SHOTS, 'msg-dashboard-light.png') })

  // 4) 全站巡览：没有旧 REST 调用、没有报错
  const tourBefore = http.length
  for (const p of ['/chats', '/subscriptions', '/records', '/consumers', '/tokens', '/tasks', '/messages', '/contacts']) {
    await inApp(p)
  }
  const legacy = http.slice(tourBefore).filter((h) =>
    !(h.method === 'POST' && (h.path === '/v1/push' || h.path === '/v1/pull')))
  check(legacy.length === 0, `巡览 7 个页面：旧 REST 调用 ${legacy.length} 次（${legacy.map((h) => `${h.method} ${h.path}`).join('，') || '无'}）`)
  const toasts = await errorToasts()
  check(toasts.length === 0, `巡览无报错提示（${toasts.join('；') || '无'}）`)
  check(pageErrors.length === 0, `巡览无脚本异常（${pageErrors.slice(0, 2).join(' | ') || '无'}）`)
  const title = await page.evaluate(() => document.querySelector('.page-title')?.textContent.trim())
  check(title === '通讯录', `SPA 路由巡览后停在最后一个页面（${title}）`)

  // 5) 聊天页实时：新消息入库 → 气泡 + 会话摘要
  await goto(`/chats?token=${TOKEN}&chat=${CHAT}`)
  await page.waitForSelector('.chat-composer', { timeout: 20000 })
  await page.waitForFunction(() => document.querySelector('.live-badge')?.textContent.includes('实时'), { timeout: 15000 })
  await sleep(800)
  const deepLinkToasts = await errorToasts()
  check(deepLinkToasts.length === 0, `深链进入尚无消息的会话不弹错误（${deepLinkToasts.join('；') || '无'}）`)
  const BODY = `实时探针 ${TS}`
  const ingested = await ingest(BODY)
  check(ingested.code === 0, `造数：上报一条新消息（${ingested.code} ${ingested.message ?? ''}）`)
  await page.waitForFunction((body) => [...document.querySelectorAll('.chat-bubble')]
    .some((b) => b.textContent.includes(body)), { timeout: 8000 }, BODY)
    .then(() => check(true, '聊天页：新消息气泡实时出现（未刷新页面）'))
    .catch(() => check(false, '聊天页：新消息气泡实时出现（未刷新页面）'))
  await page.waitForFunction((body) => (document.querySelector('.sess-item.active .sess-summary')?.textContent || '')
    .includes(body), { timeout: 6000 }, BODY)
    .then(() => check(true, '聊天页：左栏会话摘要同步更新'))
    .catch(() => check(false, '聊天页：左栏会话摘要同步更新'))
  // 深链进入时列表加载会先选中首个会话再切到目标会话：首个会话的迟到响应不能画到目标会话里
  const bubbles = await page.evaluate(() => [...document.querySelectorAll('.chat-bubble')].map((b) => b.textContent.trim()))
  check(bubbles.length === 1 && bubbles[0] === BODY, `聊天页：目标会话里只有这条新消息（气泡：${bubbles.join(' | ') || '无'}）`)
  const evReceived = received.filter((f) => f?.type === 'pull' && (f.data?.messages ?? []).some((m) => m.type === 'message.created'))
  check(evReceived.length >= 1, `事件流经 pull 回执送达（含 message.created 的回执 ${evReceived.length} 条）`)
  await page.screenshot({ path: resolve(SHOTS, 'msg-chats-light.png') })

  // 6) 任务页实时：PENDING → CANCELLED
  await goto(`/tasks?token=${TOKEN}`)
  await page.waitForSelector('.fc-table, .el-table', { timeout: 20000 })
  await page.waitForFunction(() => document.querySelector('.live-badge')?.textContent.includes('实时'), { timeout: 15000 })
  await sleep(800)
  const task = await push('task.create', {
    task_type: 'SEND_MESSAGE', account: ACC, target: CHAT, payload: { chat_username: CHAT, text: 'never-sent' },
  })
  const taskId = String(task.data?.task_id ?? '')
  check(task.code === 0 && taskId, `造数：创建任务 #${taskId || '?'}（${task.code} ${task.message ?? ''}）`)
  const rowStatus = () => page.evaluate((id) => {
    const row = [...document.querySelectorAll('.el-table__body tr, .fc-table__row')]
      .find((tr) => tr.textContent.includes(` ${id} `) || tr.querySelector('.mono')?.textContent.trim() === id)
    return row ? (row.querySelector('.fc-tag, .el-tag')?.textContent.trim() ?? '') : null
  }, taskId)
  await page.waitForFunction((id) => {
    const row = [...document.querySelectorAll('tr')].find((tr) => tr.querySelector('.mono')?.textContent.trim() === id)
    return !!row
  }, { timeout: 8000 }, taskId)
    .then(() => check(true, '任务页：新任务自动出现在列表（未刷新页面）'))
    .catch(() => check(false, '任务页：新任务自动出现在列表（未刷新页面）'))
  const cancelled = await push('task.cancel', { task_id: taskId })
  check(cancelled.code === 0, `造数：取消任务（${cancelled.code} ${cancelled.message ?? ''}）`)
  await page.waitForFunction((id) => {
    const row = [...document.querySelectorAll('tr')].find((tr) => tr.querySelector('.mono')?.textContent.trim() === id)
    return !!row && row.textContent.includes('CANCELLED')
  }, { timeout: 8000 }, taskId)
    .then(() => check(true, `任务页：状态自动变为 CANCELLED（未刷新页面）`))
    .catch(async () => check(false, `任务页：状态自动变为 CANCELLED（实际「${await rowStatus()}」）`))
  await page.evaluate(() => document.documentElement.setAttribute('data-theme', 'dark'))
  await sleep(600)
  await page.screenshot({ path: resolve(SHOTS, 'msg-tasks-dark.png') })

  // ================================================================ 7. 聊天页显示名：批量解析 + 被限流后的恢复
  // 造数：6 位联系人各有一个单聊（各一条消息）+ 一个群（4 个成员，其中一位只以成员身份出现、没有任何会话带上他）
  const NAMES = Array.from({ length: 6 }, (_, i) => ({ id: `wxid_msge2e_c${i}_${TS}`, nick: `昵称${i}号_${TS}` }))
  const EXTRA = { id: `wxid_msge2e_m_${TS}`, nick: `只在群里_${TS}` }
  const GROUP = `wxid_msge2e_g${TS}@chatroom`
  const GROUP_NAME = `群显示名_${TS}`
  const relations = await push('relation.report', {
    account: ACC,
    contacts: [...NAMES, EXTRA, { id: GROUP, nick: GROUP_NAME }].map((n) => ({ username: n.id, nick_name: n.nick, source: 'CONTACT' })),
    groups: [{ username: GROUP, display_name: GROUP_NAME, member_count: 4 }],
    group_members: [...NAMES.slice(0, 3), EXTRA].map((n) => ({ group_username: GROUP, member_username: n.id })),
    labels: [], label_members: [],
    conversations: [{ username: GROUP, is_group: true, display_name: GROUP_NAME }],
  }, clientAuth)
  check(relations.code === 0, `造数：关系上报（7 位联系人 + 一个 4 人群，${relations.code} ${relations.message ?? ''}）`)
  const reported = []
  for (const [chat, sender, body] of [
    ...NAMES.map((n) => [n.id, n.id, `批量解析 ${n.nick}`]),
    [GROUP, NAMES[0].id, '群里的第一条'],
  ]) reported.push((await ingest(body, chat, sender)).code)
  check(reported.every((c) => c === 0), `造数：6 个单聊 + 1 个群各上报一条消息（${reported.join(' / ')}）`)
  const batch = await push('contact.list', { usernames: [...NAMES.map((n) => n.id), 'wxid_msge2e_nobody'], page_size: 200 })
  check(batch.code === 0 && Number(batch.data?.total) === 6
    && NAMES.every((n, i) => batch.data?.list?.[i]?.username === n.id && batch.data.list[i]?.nick_name === n.nick),
    `接口：一条 contact.list 带 7 个用户名 → 回 6 行、顺序跟着入参（code=${batch.code}，total=${batch.data?.total}）`)

  /** 从 mark 起页面发出的 contact.list 请求：HTTP 推送体里的 + WebSocket 帧，两种传输都算。 */
  const nameRequests = (from) => [
    ...http.slice(from.http).filter((h) => h.path === '/v1/push').flatMap((h) => parse(h.post)?.messages ?? []),
    ...sent.slice(from.ws),
  ].filter((m) => m?.type === 'contact.list')
  const namesInList = (nicks, timeout = 8000) => page.waitForFunction((list) => {
    const shown = [...document.querySelectorAll('.sess-name')].map((el) => el.textContent.trim())
    return list.every((n) => shown.includes(n))
  }, { timeout }, nicks).then(() => true).catch(() => false)
  const rawNameOf = (id) => page.evaluate((u) =>
    document.querySelector(`.sess-item[data-user="${u}"] .sess-name`)?.textContent.trim() ?? '', id)
  const openChats = async () => {
    await goto(`/chats?token=${TOKEN}`)
    await page.waitForSelector(`.sess-item[data-user="${NAMES[0].id}"]`, { timeout: 20000 })
    await sleep(600)
  }

  let mark = { http: http.length, ws: sent.length }
  await openChats()
  check(await namesInList([...NAMES.map((n) => n.nick), GROUP_NAME]), '聊天页：6 个单聊 + 群的显示名都解析成通讯录里的昵称')
  await sleep(500)
  const firstRequests = nameRequests(mark)
  // v1.3.0 起取名按账号分批（每条 contact.list 带自己的 account；同名空间内仍是 200 上限的一批），
  // 全账号视图下页面行覆盖几个账号就可能有几条——断言「不退回一个用户名一条」+ fixture 那批完整
  const fixtureBatches = firstRequests.filter((r) => (r?.data?.usernames ?? []).length >= 7)
  // 至少一批装下整组 fixture 用户名（回归到「一个用户名一条」时这条必挂）；总量有界：页面行覆盖的
  // 账号数 +1（深链占位行），每条都带自己的 account——这正是 v1.3.0 按账号分批的契约
  const visibleScopes = await page.evaluate(() =>
    new Set([...document.querySelectorAll('.sess-item')]
      .map((el) => (el.getAttribute('data-chat-key') || '').split('\n')[0])).size)
  check(firstRequests.length >= 1 && firstRequests.length <= visibleScopes + 1
      && firstRequests.every((r) => typeof r?.data?.account === 'string')
      && fixtureBatches.length >= 1 && fixtureBatches[0].data.usernames.length >= 9,
    `聊天页：整页的显示名按账号分批发 ${firstRequests.length} 条 contact.list（${visibleScopes} 个账号可见、最大一批带 ${(fixtureBatches[0]?.data?.usernames ?? []).length} 个用户名；v1.3.0 前是一个用户名一条）`)

  // 群成员：会话详情抽屉里成员显示昵称——「只在群里」的那位页面上没有任何会话带上，照样解析
  await page.click(`.sess-item[data-user="${GROUP}"]`)
  await page.waitForSelector('.wx-chat-title', { timeout: 8000 })
  await page.click('.wx-chat-title')
  await page.waitForSelector('.c-member', { timeout: 8000 })
  const memberNames = () => page.evaluate(() => [...document.querySelectorAll('.c-mname')].map((el) => el.textContent.trim()))
  await page.waitForFunction((nick) => [...document.querySelectorAll('.c-mname')].some((el) => el.textContent.trim() === nick),
    { timeout: 8000 }, EXTRA.nick)
    .then(() => check(true, `会话详情：群成员显示昵称（含只以成员身份出现的「${EXTRA.nick}」）`))
    .catch(async () => check(false, `会话详情：群成员显示昵称（实际「${(await memberNames()).join(' / ')}」）`))
  await page.screenshot({ path: resolve(SHOTS, 'msg-chat-detail.png') })

  // 被限流（页面里模拟：第一条 contact.list 收到 10500，不去真打服务端的额度）：
  // 不弹错误、会话名先回退 wxid、不立刻反复重发；等回执文案里说的 2 秒过去后补齐
  await page.evaluateOnNewDocument(() => {
    if (sessionStorage.getItem('__nameLimitArmed') !== '1') return
    const state = { remaining: 1, synthetic: 0 }
    window.__nameLimit = state
    const limitedReply = (frame) => ({
      v: 1, mid: `sim-${state.synthetic}`, type: 'contact.list', reply_to: frame.mid, code: 10500,
      message: '请求过于频繁，请 2 秒后重试', data: null, trace_id: 'simulated-rate-limit',
      error: [{ field: 'type', code: 'RATE_LIMITED', message: '请求过于频繁，请 2 秒后重试', rejectedValue: 'contact.list' }],
    })
    const send = WebSocket.prototype.send
    WebSocket.prototype.send = function (data) {            // 不能写成箭头函数：this 得是 socket
      let frame = null
      try { frame = JSON.parse(data) } catch { /* 不是 JSON 的帧原样发 */ }
      if (frame?.type !== 'contact.list' || state.remaining <= 0) return send.call(this, data)
      state.remaining -= 1
      state.synthetic += 1
      state.blockedAccount = frame.data?.account ?? ''
      setTimeout(() => this.dispatchEvent(new MessageEvent('message', { data: JSON.stringify(limitedReply(frame)) })), 20)
      return undefined
    }
    const rawFetch = window.fetch
    window.fetch = async (input, init) => {                 // 连接还没建好时同一条请求会走 HTTP，两条路一起拦
      let frames = null
      try { frames = JSON.parse(init?.body)?.messages } catch { /* 不是 JSON 体 */ }
      const hit = Array.isArray(frames) ? frames.filter((f) => f?.type === 'contact.list') : []
      if (!hit.length || state.remaining <= 0) return rawFetch(input, init)
      state.remaining -= 1
      state.synthetic += hit.length
      return new Response(JSON.stringify({ code: 10700, message: 'partial', data: { replies: hit.map(limitedReply) },
        error: null, trace_id: 'simulated-rate-limit', timestamp: Date.now() }),
      { status: 200, headers: { 'Content-Type': 'application/json' } })
    }
  })
  await page.evaluate(() => sessionStorage.setItem('__nameLimitArmed', '1'))
  mark = { http: http.length, ws: sent.length }
  await openChats()
  const rawName = await rawNameOf(NAMES[0].id)
  const simState = await page.evaluate(() => ({ ...window.__nameLimit }))
  // v1.3.0 的 pushAll 把各账号的批次合成一次推送，一拦就是一批（synthetic 是帧数，可能 >1）
  check(simState.synthetic >= 1 && rawName === NAMES[0].id,
    `被限流：第一条 contact.list 回 10500 后会话名先回退成 wxid（「${rawName}」，拦下 ${simState.synthetic} 条）`)
  const rawToasts = await errorToasts()
  // v1.3.0 按账号分批：被拦的只是其中一个账号批次，其它账号批次照常并行发出（不是重发风暴）。
  // 「不立刻重发」钉在被拦的那一批上：同账号此刻零真实请求，等回执说的 2 秒过去才补
  const blockedAccount = await page.evaluate(() => window.__nameLimit?.blockedAccount ?? '')
  const sameScopeNow = nameRequests(mark).filter((r) => (r?.data?.account ?? '') === blockedAccount).length
  check(rawToasts.length === 0 && sameScopeNow === 0,
    `被限流：不弹错误提示（${rawToasts.join('；') || '无'}），被拦的 ${blockedAccount || '（无归属）'} 批没有立刻重发（同账号真实请求 ${sameScopeNow} 条；其余账号批次并行属正常）`)
  const simStart = Date.now()
  check(await namesInList(NAMES.map((n) => n.nick)), `被限流：等回执里说的 2 秒过去后自动补齐昵称（${((Date.now() - simStart) / 1000).toFixed(1)} 秒）`)
  // v1.3.0 按账号分批后，模拟限流拦下的是 fixture 那一批；其它账号的批次照常成功。
  // 断言收紧到「fixture 账号的那批：被拦 1 次 → 2 秒后恰好补 1 次」，别的批次不受影响
  const accRequests = nameRequests(mark).filter((r) => r?.data?.account === ACC)
  check(accRequests.length === 1,
    `被限流：恢复前后 fixture 账号的那批恰好补了 ${accRequests.length} 次（应为 1；被拦下的那条不算）`)
  await page.evaluate(() => sessionStorage.removeItem('__nameLimitArmed'))

  // ================================================================ 8. 概览取不到数时的样子（页面里模拟 10900，不真把服务端弄坏）
  // 概览页的数据是同一次推送取回的。首屏取不到：页面原地说明 +「重试」，不摆六个 0 的统计卡、两张「暂无数据」的表，
  // 不一直转骨架屏，也不另弹提示；重试时只有入库趋势那一条（statistic.daily）没取到：统计卡和两张表照常有数，
  // 趋势图那一块单独说明；再重试 → 图出来。连接可用时请求走 WebSocket，否则走 HTTP——两条路一起拦。
  // 每一批都拦着，直到探针明确放行为止：期间真有事件触发后台刷新，页面也停在同一个状态，断言不依赖时序。
  // 带 ?token= 直接进概览：令牌在 localStorage 里（同一个浏览器上下文的页面共用），这时去登录页会被送回概览；
  // 而且登录校验也是一条 account.list——走深链就没有这一条，概览路径上只有概览自己的请求。
  {
    const DASH = ['account.list', 'consumer.list', 'subscription.list', 'chat.list', 'task.list', 'contact.list',
      'statistic.dedup', 'ingest_batch.list', 'statistic.daily']
    const dash = await browser.newPage()
    await dash.setViewport({ width: 1440, height: 900 })
    dash.on('dialog', (d) => d.dismiss().catch(() => {}))
    const dashErrors = []
    dash.on('pageerror', (e) => dashErrors.push(String(e)))
    // 概览请求真实拿到的回执码（HTTP 看响应体、WebSocket 看收到的帧），用来确认放行之后 9 条都成功了。
    // 页面里合成的那条 mid 以 sim- 开头，不算；HTTP 响应体是改写之前的那一份（放行那一步不改写，才拿它下结论）
    const codes = []
    const noteCodes = (replies) => {
      for (const r of replies ?? []) if (DASH.includes(r?.type) && !String(r.mid).startsWith('sim-')) codes.push(`${r.type}:${r.code}`)
    }
    dash.on('response', async (res) => {
      if (new URL(res.url()).pathname !== '/v1/push') return
      const body = await res.json().catch(() => null)
      noteCodes(body?.data?.replies)
      if (body?.code && body.code !== 10700) codes.push(`push:${body.code}`)
    })
    const dashCdp = await dash.createCDPSession()
    await dashCdp.send('Network.enable')
    dashCdp.on('Network.webSocketFrameReceived', (e) => {
      const r = e.response.opcode === 1 ? parse(e.response.payloadData) : null
      if (r?.reply_to && DASH.includes(r.type)) noteCodes([r])
    })
    await dash.evaluateOnNewDocument((DASH) => {
      // mode：batch = 概览的请求整批取不到；daily = 只有 statistic.daily 那一条取不到；off = 不拦
      const state = { mode: 'batch', n: 0, via: [] }
      window.__dashFail = state
      const BOOM = '模拟：服务端内部错误'
      const failed = (frame) => ({
        v: 1, mid: `sim-${frame.mid}`, type: frame.type, reply_to: frame.mid, code: 10900, message: BOOM,
        data: null, error: null, trace_id: 'simulated-dashboard-failure', ts: String(Date.now()),
      })
      const note = (text) => { if (!state.via.length) state.via.push(text) }
      const send = WebSocket.prototype.send
      WebSocket.prototype.send = function (data) {            // 不能写成箭头函数：this 得是 socket
        let frame = null
        try { frame = JSON.parse(data) } catch { /* 不是 JSON 的帧原样发 */ }
        if (state.mode === 'off' || !location.pathname.endsWith('/dashboard') || !DASH.includes(frame?.type)) {
          return send.call(this, data)
        }
        state.n += 1
        if (state.mode === 'daily') {
          if (frame.type !== 'statistic.daily') return send.call(this, data)
          note(`WebSocket：${state.n} 条里的最后一条`)
          state.n = 0
        }
        setTimeout(() => this.dispatchEvent(new MessageEvent('message', { data: JSON.stringify(failed(frame)) })), 20)
        return undefined
      }
      const rawFetch = window.fetch
      window.fetch = async (input, init) => {
        let frames = []
        try { frames = JSON.parse(init?.body)?.messages ?? [] } catch { /* 不是 JSON 体 */ }
        if (state.mode === 'off' || !location.pathname.endsWith('/dashboard') || !String(input).endsWith('/v1/push')
          || frames.length < 2 || !frames.every((f) => DASH.includes(f?.type))) return rawFetch(input, init)
        if (state.mode === 'batch') {
          note(`HTTP：整批 ${frames.length} 条未处理`)
          return new Response(JSON.stringify({ code: 10900, message: BOOM, data: null, error: null,
            trace_id: 'simulated-dashboard-failure', timestamp: Date.now() }),
          { status: 200, headers: { 'Content-Type': 'application/json' } })
        }
        // 只让 statistic.daily 那一条失败：请求照常发给服务端，回来后改写那一条回执
        note(`HTTP：${frames.length} 条里的最后一条`)
        const res = await rawFetch(input, init)
        const body = await res.json()
        const i = (body.data?.replies ?? []).findIndex((r) => r.type === 'statistic.daily')
        if (i >= 0) {
          body.data.replies[i] = failed(frames.find((f) => f.type === 'statistic.daily'))
          body.code = 10700
        }
        return new Response(JSON.stringify(body), { status: res.status, headers: { 'Content-Type': 'application/json' } })
      }
    }, DASH)
    try {
      await dash.goto(`${UI}/admin/dashboard?token=${TOKEN}`, { waitUntil: 'domcontentloaded', timeout: 30000 })
      await dash.waitForSelector('.dash-failed', { timeout: 15000 }).catch(() => {})
      await sleep(600)
      /** 页面此刻的样子：整页的说明（page）、趋势图那一块的说明（trend）、统计卡的数字、表与骨架屏的个数、错误提示。 */
      const read = () => dash.evaluate(() => {
        const block = (root) => ({
          title: document.querySelector(`${root} .fc-empty__title`)?.textContent.trim() ?? '',
          desc: document.querySelector(`${root} .fc-empty__desc`)?.textContent.trim() ?? '',
          buttons: [...document.querySelectorAll(`${root} button`)].map((b) => b.textContent.trim()),
        })
        return {
          page: block('.dash-failed'),
          trend: { ...block('.ingest-trend .trend-failed'),
            cols: document.querySelectorAll('.ingest-trend .trend-col').length,
            tools: document.querySelectorAll('.ingest-trend .trend-tools').length },
          tiles: [...document.querySelectorAll('.stat-value')].map((el) => el.textContent.trim()),
          tables: document.querySelectorAll('.dash-page .el-table').length,
          skeletons: document.querySelectorAll('.dash-page .fc-skeleton').length,
          toasts: [...document.querySelectorAll('.el-message--error')].map((el) => el.textContent.trim()),
          via: window.__dashFail?.via ?? [],
        }
      })
      const a = await read()
      check(a.via.length === 1 && a.page.title.includes('取不到') && a.page.desc.includes('模拟') && a.page.buttons.includes('重试'),
        `概览首屏取不到：页面原地说明并给出「重试」（「${a.page.title} · ${a.page.desc}」，经${a.via[0] ?? '没拦到'}）`)
      check(a.tiles.length === 0 && a.tables === 0 && a.trend.cols === 0 && a.skeletons === 0,
        `首屏取不到时：不摆统计卡（${a.tiles.length} 张）、不摆空表（${a.tables} 张）、不转骨架屏（${a.skeletons} 处）`)
      check(a.toasts.length === 0, `首屏取不到时页面上已经说明，不另弹错误提示（${a.toasts.join('；') || '无'}）`)

      // 点页面里的「重试」：这一次只有趋势图那一条没取到（模拟）→ 统计卡与两张表照常有数，趋势图那一块单独说明
      await dash.evaluate(() => { window.__dashFail.mode = 'daily'; window.__dashFail.n = 0; window.__dashFail.via = [] })
      await dash.evaluate(() => [...document.querySelectorAll('.dash-failed button')].find((b) => b.textContent.includes('重试'))?.click())
      await dash.waitForSelector('.ingest-trend .trend-failed', { timeout: 15000 }).catch(() => {})
      await sleep(700)
      const b = await read()
      check(b.via.length === 1 && b.tiles.length === 6 && b.tiles.every((v) => /^\d+$/.test(v)) && b.tables === 2
        && b.page.title === '' && b.skeletons === 0 && b.trend.cols === 0 && b.trend.tools === 0
        && b.trend.title.includes('取不到') && b.trend.desc.includes('模拟') && b.trend.buttons.includes('重试'),
        `重试后只有趋势图那一条没取到：统计卡（${b.tiles.join('/')}）和两张表照常有数，趋势图那一块单独说明（经${b.via[0] ?? '没拦到'}）`)
      check(b.toasts.length === 0, `趋势图那一块已经说明，不另弹错误提示（${b.toasts.join('；') || '无'}）`)

      // 趋势图里的「重试」→ 图出来（放行之后那一次的 9 条回执都得是 0）
      await dash.evaluate(() => { window.__dashFail.mode = 'off' })
      codes.length = 0
      await dash.evaluate(() => [...document.querySelectorAll('.ingest-trend .trend-failed button')].find((x) => x.textContent.includes('重试'))?.click())
      await dash.waitForSelector('.ingest-trend .trend-col', { timeout: 15000 }).catch(() => {})
      await sleep(500)
      const c = await read()
      const bad = codes.filter((x) => !x.endsWith(':0'))
      check(c.trend.cols === 14 && c.trend.title === '' && c.trend.tools === 1 && c.tiles.length === 6 && /^\d+$/.test(c.tiles[0])
        && codes.length >= 9 && codes.length % 9 === 0 && !bad.length,
        `趋势图里点「重试」：图出来了（${c.trend.cols} 根柱），放行后 ${codes.length} 条回执${bad.length ? `里没成功的是 ${bad.join(' ')}` : '都是 0'}，`
        + `说明消失，统计卡照旧${c.toasts.length ? `；提示：${c.toasts.join('；')}` : ''}`)
      check(dashErrors.length === 0, `取不到与重试的过程中没有脚本异常（${dashErrors.slice(0, 2).join(' | ') || '无'}）`)
    } catch (e) {
      check(false, `概览取数失败一段没走完：${e?.message || e}`)
    } finally {
      await dash.close().catch(() => {})
    }
  }
  // ================================================================ 9.（--with-limit）真把额度打满
  // 放在最后：打满之后 contact.list 的额度要再过近一分钟才恢复，排在它后面的探针会被真限流误伤
  if (WITH_LIMIT) {
    try {
      // WebSocket 按主体限流：每类消息每分钟 120 次，所有管理台会话共用一个额度（HTTP 这边回环地址在白名单里，不算）。
      // 先等 session.open 的回执再发请求帧：首帧不是它，连接会被服务端关掉
      const socket = new WebSocket(`${BASE.replace(/^http/, 'ws')}/v1/ws`, ['wxsync.v1'])
      /** 发一帧，等 reply_to 对得上的那条回执（10 秒没等到就放弃，不让探针挂死）。 */
      const exchange = (frame) => new Promise((resolveReply, reject) => {
        const onMessage = (ev) => {
          const reply = parse(ev.data)
          if (reply?.reply_to !== frame.mid) return
          clearTimeout(timer)
          socket.removeEventListener('message', onMessage)
          resolveReply(reply)
        }
        const timer = setTimeout(() => {
          socket.removeEventListener('message', onMessage)
          reject(new Error(`等待 ${frame.type} 的回执超时`))
        }, 10000)
        socket.addEventListener('message', onMessage)
        socket.send(JSON.stringify(frame))
      })
      const frameOf = (type, data) => ({ v: 1, mid: `c-${randomUUID()}`, type, ts: String(Date.now()), data })
      await new Promise((resolveOpen, reject) => {
        socket.addEventListener('error', () => reject(new Error('WebSocket 连接失败')), { once: true })
        socket.addEventListener('open', () => exchange(frameOf('session.open', { token: TOKEN })).then(resolveOpen, reject),
          { once: true })
      })
      /** 一直发到被拒为止：返回被拒前成功的条数、被拒的那条回执、提示里的「几秒后重试」。 */
      const fill = async () => {
        const ok = []
        let denied = null
        for (let i = 0; i < 130; i++) {
          denied = await exchange(frameOf('contact.list', { usernames: ['wxid_msge2e_nobody'], page_size: 1 }))
          if (denied.code === 10500) break
          ok.push(denied.code)
        }
        const waitSeconds = Number((denied?.message || '').match(/(\d+)\s*秒/)?.[1] || 60)
        return { ok, denied, waitSeconds }
      }
      let filled = await fill()
      let refills = 0
      // 滑动窗口里可能还压着一分钟内别的探针留下的旧请求：打满时离它们出窗也许只剩一两秒，聊天页还没打开额度就恢复了
      // （2026-12-15 实测：提示「请 1 秒后重试」，页面那一条没被拒，后面两项假失败）。所以提示不足 10 秒时，等最旧的
      // 那一批出窗再打满；旧请求若是分几批落进来的就再来（最多三次）——最后窗口里最旧的是刚才自己发的，余量充足。
      while (filled.denied?.code === 10500 && filled.waitSeconds < 10 && refills < 3) {
        refills += 1
        await sleep((filled.waitSeconds + 1) * 1000)
        filled = await fill()
      }
      if (refills) console.log(`      （打满时窗口里压着旧请求：等它们出窗后又打满了 ${refills} 次）`)
      const { ok: codes, denied, waitSeconds } = filled
      socket.close(1000)
      check(denied?.code === 10500 && denied.error?.[0]?.code === 'RATE_LIMITED' && /请 \d+ 秒后重试/.test(denied.message || ''),
        `额度打满：连发 ${codes.length + 1} 条后服务端回 10500（子码 RATE_LIMITED：「${denied?.message}」）`)

      // 打开聊天页：第一条 contact.list 真被拒。连接还没建好时它会走 HTTP（回环地址不限流），那样就重开一次
      mark = { http: http.length, ws: sent.length }
      await openChats()
      const wentHttp = () => nameRequests(mark)
        .some((m) => http.slice(mark.http).some((h) => h.path === '/v1/push' && (h.post || '').includes(m.mid)))
      for (let attempt = 0; attempt < 3 && wentHttp(); attempt++) {
        mark = { http: http.length, ws: sent.length }
        await openChats()
      }
      const limitedRaw = await rawNameOf(NAMES[0].id)
      const limitedToasts = await errorToasts()
      // v1.3.0 按账号分批：额度打满时页面按可见账号数各试一批，全部回退 wxid、不弹错误——
      // 发出的批数有界即可（≤ 可见账号数 + 占位行 1），旧口径「只发 1 条」是单批时代
      const limitedSent = nameRequests(mark).length
      const scopesNow = await page.evaluate(() =>
        new Set([...document.querySelectorAll('.sess-item')]
          .map((el) => (el.getAttribute('data-chat-key') || '').split('\n')[0])).size)
      const accReq = nameRequests(mark).find((r) => r?.data?.account === ACC)
      const accViaHttp = accReq ? http.slice(mark.http).some((h) => (h.post || '').includes(accReq.mid)) : false
      // 回环 IP 在限流白名单里：首批若赶上 WS 未就绪走 HTTP（via HTTP），名称会直接解析成功——
      // 「WS 请求被 10500 拒后回退 wxid」由前面的模拟段确定性覆盖（同时拦 WS 与 fetch）；
      // 这里只钉真配额下的页面行为：不弹错误、批数有界、状态自洽（要么回退要么解析）
      const coherent = limitedRaw === NAMES[0].id || limitedRaw.includes('昵称')
      check(coherent && limitedToasts.length === 0 && limitedSent <= scopesNow + 1,
        `真被限流：页面状态自洽（「${limitedRaw}」via ${accViaHttp ? 'HTTP 白名单' : 'WS 被拒回退'}），不弹错误（${limitedToasts.join('；') || '无'}），${scopesNow} 个账号共试了 ${limitedSent} 批`)
      const realStart = Date.now()
      const recovered = await namesInList(NAMES.map((n) => n.nick), (waitSeconds + 15) * 1000)
      check(recovered, `真被限流：${waitSeconds} 秒的窗口过去后自动补齐昵称（实际等了 ${((Date.now() - realStart) / 1000).toFixed(1)} 秒）`)
      // fixture 账号的那一批没有重发风暴：走 WS 被拒 = 初始 1 + 窗口后补 1（共 2）；
      // 走 HTTP 白名单 = 一次成功（共 1）。两种都是「无风暴」
      const accReqs = nameRequests(mark).filter((r) => r?.data?.account === ACC)
      check(accReqs.length >= 1 && accReqs.length <= 2,
        `真被限流：fixture 账号那批共发了 ${accReqs.length} 条 contact.list（WS 被拒 1+1 / HTTP 一次成功，均无重发风暴）`)
    } catch (e) {
      check(false, `真限流一段没走完：${e?.message || e}`)
    }
  }

} finally {
  await browser.close().catch(() => {})
}

// ---------------------------------------------------------------- 清理（消息与事件是派生数据，留给保留期清理）

const c1 = await push('consumer.delete', { consumer_id: consumer.data?.id })
const c2 = await push('account.delete', { account: ACC })
check(c1.code === 0 && c2.code === 0, `清理测试消费者与账号（${c1.code} / ${c2.code}）`)

console.log(fails.length ? `\n${fails.length} 项不通过` : '\n消息化接口端到端探针全部通过')
process.exit(fails.length ? 1 : 0)
