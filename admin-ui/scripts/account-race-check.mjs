// 多账号运行态专项：同名会话归属、草稿/回显隔离、实时来源过滤，以及迟到回包不能覆盖新账号。
// 只使用 wxid_msge2e_race* 临时账号；唯一一条 SEND_MESSAGE 建在临时会话上并立即取消。
import puppeteer from 'puppeteer-core'
import { createHash, randomUUID } from 'node:crypto'

const API = (process.argv[2] || 'http://127.0.0.1:8080').replace(/\/$/, '')
const UI = process.env.UI_BASE || API
const TOKEN = process.env.WXUW_ADMIN_UI_TOKEN || 'wxbot-admin-2026'
const CHROME = process.env.CHROME_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'
const TS = Date.now().toString(36)
const RUN = TS.replace(/\d/g, (d) => String.fromCharCode(97 + Number(d)))
const A = `wxid_msge2e_racea${TS}`
const B = `wxid_msge2e_raceb${TS}`
const C = `wxid_msge2e_racec${TS}`
const D = `wxid_msge2e_raced${TS}`
const CHAT = `msge2e_race_shared${TS}`
const CONTACT = `msge2e_race_contact${TS}`
const Q = `race-search-${RUN}`
const BODY_A = `${Q} from-a`
const BODY_B = `${Q} from-b`
const REMARK_A = `race-remark-a-${TS}`
const REMARK_B = `race-remark-b-${TS}`
const SUB_A = `msge2e_race_sub_a${TS}`
const SUB_B = `msge2e_race_sub_b${TS}`
const fails = []
const check = (ok, text) => { console.log(`${ok ? 'PASS' : 'FAIL'}  ${text}`); if (!ok) fails.push(text) }
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const createdAccounts = []
const createdSubs = []
let consumerId = ''
let sendTaskId = ''
let browser
let page

async function push(type, data, authorization = `Bearer ${TOKEN}`) {
  const res = await fetch(`${API}/v1/push`, {
    method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: authorization },
    body: JSON.stringify({ messages: [{ v: 1, mid: `race-${randomUUID()}`, type, ts: String(Date.now()), data }] }),
  })
  const env = await res.json()
  return env.data?.replies?.[0] ?? { code: env.code, message: env.message }
}
async function mustPush(type, data, auth) {
  const reply = await push(type, data, auth)
  if (reply.code !== 0) throw new Error(`${type} code=${reply.code}`)
  return reply.data
}
async function makeAccount(account) {
  await mustPush('account.create', { account, wxid: account })
  createdAccounts.push(account)
  const issued = await mustPush('token.issue', { account, ttl_seconds: 86400 })
  return issued.access_token
}
async function reportMessage(account, token, localId, body, secondsAgo = 0) {
  return mustPush('message.report', {
    account, batch_ref: `msge2e_race_${TS}_${localId}`,
    chats: [{ chat_username: CHAT, cursor: { shard: 'db/MSG0.db', max_local_id: localId, max_sort_seq: localId * 10 },
      messages: [{ shard: 'db/MSG0.db', local_id: localId, sort_seq: localId * 10,
        create_time_raw: Math.floor(Date.now() / 1000) - secondsAgo, type_code: '1', type_name: '文本',
        sender_username: account, body, content_sha256: createHash('sha256').update(`${account}:${TS}:${localId}`).digest('hex'),
        is_revoked: false, attachments: [] }] }],
  }, `Bearer ${token}`)
}

/** 只拦 WebSocket；所有用例都先等实时连接就绪再扣包，避免 HTTP 回退绕过。 */
const TRAP = () => {
  const Native = window.WebSocket
  const trap = { armed: false, match: null, target: '', held: [], socket: null }
  window.__raceTrap = trap
  const send = Native.prototype.send
  Native.prototype.send = function (data) {
    try {
      const m = typeof data === 'string' ? JSON.parse(data) : null
      const matches = m && trap.match && Object.entries(trap.match)
        .every(([k, v]) => k === 'type' ? m.type === v : m.data?.[k] === v)
      if (trap.armed && !trap.target && matches) {
        trap.target = m.mid
        trap.armed = false
      }
    } catch { /* 非 JSON 帧 */ }
    return send.call(this, data)
  }
  window.WebSocket = class extends Native {
    constructor(...args) {
      super(...args)
      this.addEventListener('message', (ev) => {
        if (!trap.target || typeof ev.data !== 'string') return
        try {
          if (JSON.parse(ev.data)?.reply_to !== trap.target) return
        } catch { return }
        trap.socket = this
        trap.held.push(ev.data)
        trap.target = ''
        ev.stopImmediatePropagation()
      })
    }
  }
}
async function arm(match) {
  await page.evaluate((m) => {
    const t = window.__raceTrap
    if (t.held.length) throw new Error('还有未放行的回包')
    t.match = m
    t.target = ''
    t.armed = true
  }, match)
}
async function waitHeld() {
  return page.waitForFunction(() => window.__raceTrap?.held.length === 1, { timeout: 10000 })
    .then(() => true).catch(() => false)
}
async function release() {
  await page.evaluate(() => {
    const t = window.__raceTrap
    t.armed = false
    t.target = ''
    for (const data of t.held.splice(0)) t.socket?.dispatchEvent(new MessageEvent('message', { data }))
  })
}
async function wait(fn, arg = null, timeout = 12000) {
  return page.waitForFunction(fn, { timeout }, arg).then(() => true).catch(() => false)
}
async function goto(path) {
  await page.goto(`${UI}/admin${path}${path.includes('?') ? '&' : '?'}token=${TOKEN}`, { waitUntil: 'domcontentloaded' })
  await page.waitForFunction(() => document.querySelector('.live-badge')?.textContent.includes('实时'), { timeout: 20000 })
  await sleep(500)
}
async function clickAccount(account) {
  await page.locator('.account-filter-select .el-select__wrapper').click()
  const found = await page.evaluate((a) => {
    const item = [...document.querySelectorAll('.el-select-dropdown__item')]
      .find((n) => n.getClientRects().length && n.textContent.includes(a))
    item?.click()
    return Boolean(item)
  }, account)
  if (!found) throw new Error('账号选项不存在')
  await sleep(250)
}
async function clickChat(account) {
  const clicked = await page.evaluate(({ chat, account }) => {
    const row = [...document.querySelectorAll('.sess-item')].find((r) => r.dataset.user === chat
      && (r.querySelector('.sess-account')?.textContent || '').includes(account))
    row?.click()
    return Boolean(row)
  }, { chat: CHAT, account })
  if (!clicked) throw new Error(`会话行不存在: ${account}`)
}
async function fill(selector, value) {
  await page.locator(selector).fill(value)
}
async function inputValue(selector) {
  return page.$eval(selector, (el) => el.value)
}
async function openRecordSubscriptions() {
  await page.evaluate(() => {
    const selects = [...document.querySelectorAll('.fc-filter-bar .el-select')].filter((n) => n.getClientRects().length)
    selects[2]?.querySelector('.el-select__wrapper')?.click()
  })
}

try {
  const tokenA = await makeAccount(A)
  const tokenB = await makeAccount(B)
  await mustPush('account.create', { account: C, wxid: C })
  createdAccounts.push(C)
  for (const [account, token, remark, title] of [[A, tokenA, REMARK_A, 'race-title-a'], [B, tokenB, REMARK_B, 'race-title-b']]) {
    await mustPush('relation.report', {
      account, contacts: [{ username: CONTACT, nick_name: remark, remark, source: 'CONTACT' }], groups: [], group_members: [],
      labels: [], label_members: [], conversations: [{ username: CHAT, is_group: false, display_name: `${title}-${TS}` }],
    }, `Bearer ${token}`)
  }
  await reportMessage(A, tokenA, 11, BODY_A, 5)
  await reportMessage(B, tokenB, 22, BODY_B, 4)
  const consumer = await mustPush('consumer.create', { name: `msge2e_race_consumer${TS}`, enable_poll: true, enable_webhook: false })
  consumerId = String(consumer.id)
  for (const [name, account] of [[SUB_A, A], [SUB_B, B]]) {
    const created = await mustPush('subscription.create', { consumer_id: consumerId, name, delivery_mode: 'POLL',
      filter: { accounts: [account], chats: [CHAT] } })
    createdSubs.push(String(created.subscription.id))
  }

  browser = await puppeteer.launch({ executablePath: CHROME, headless: 'new', args: ['--no-sandbox'] })
  page = await browser.newPage()
  await page.setViewport({ width: 1440, height: 900 })
  await page.evaluateOnNewDocument(TRAP)
  const errors = []
  page.on('pageerror', (e) => errors.push(String(e).slice(0, 200)))

  // ---- 同名会话：两个账号两行，只有一个选中；点击谁就按谁的消息与账号发送。
  await goto(`/chats?chat=${CHAT}`)
  const twoRows = await wait((chat) => document.querySelectorAll(`.sess-item[data-user="${chat}"]`).length === 2, CHAT)
  check(twoRows, '聊天：两个账号的同名会话各占一行')
  check(await page.evaluate((chat) => [...document.querySelectorAll(`.sess-item[data-user="${chat}"]`)]
    .filter((r) => r.classList.contains('active')).length === 1, CHAT), '聊天：同名会话不会同时呈现选中态')
  await clickChat(B)
  check(await wait(({ body, other, account }) => document.querySelector('.chat-composer-hint')?.textContent.includes(account)
    && [...document.querySelectorAll('.chat-bubble')].some((b) => b.textContent.includes(body))
    && ![...document.querySelectorAll('.chat-bubble')].some((b) => b.textContent.includes(other)),
  { body: BODY_B, other: BODY_A, account: B }), '聊天：点击 B 行后只显示 B 的消息，发送提示明确执行账号 B')

  const draftB = `draft-b-${TS}`
  const draftA = `draft-a-${TS}`
  await fill('.chat-composer textarea', draftB)
  await clickChat(A)
  check(await inputValue('.chat-composer textarea') === '', '聊天：切到 A 后不会带出 B 的草稿')
  await fill('.chat-composer textarea', draftA)
  await clickChat(B)
  check(await inputValue('.chat-composer textarea') === draftB, '聊天：切回 B 只恢复 B 自己的草稿')

  // A 的同名会话消息回包被扣住；切回 B 并收到新响应后再放行，A 不能覆盖 B。
  await arm({ type: 'message.list', account: A, chat_username: CHAT })
  await clickChat(A)
  check(await waitHeld(), '聊天：已扣住 A 的同名会话消息回包')
  await clickChat(B)
  check(await wait((body) => [...document.querySelectorAll('.chat-bubble')].some((b) => b.textContent.includes(body)), BODY_B),
    '聊天：A 在途时仍能加载 B 的消息')
  await release()
  await sleep(400)
  check(await page.evaluate(({ a, b }) => ![...document.querySelectorAll('.chat-bubble')].some((x) => x.textContent.includes(a))
    && [...document.querySelectorAll('.chat-bubble')].some((x) => x.textContent.includes(b)), { a: BODY_A, b: BODY_B }),
  '聊天：迟到的 A 消息回包放行后仍不能覆盖 B')

  // 会话列表同样以最后选择的账号为准。
  await arm({ type: 'chat.list', account: A })
  await clickAccount(A)
  check(await waitHeld(), '聊天：已扣住 A 的会话列表回包')
  await clickAccount(B)
  check(await wait((account) => [...document.querySelectorAll('.sess-item')].length > 0
    && [...document.querySelectorAll('.sess-item')].every((r) => r.dataset.chatKey?.startsWith(`${account}\n`)), B),
  '聊天：B 的会话列表先装载完成')
  await release()
  await sleep(400)
  check(await page.evaluate((account) => [...document.querySelectorAll('.sess-item')]
    .every((r) => r.dataset.chatKey?.startsWith(`${account}\n`)), B), '聊天：迟到的 A 会话列表也不能覆盖 B')

  // 发送请求在途时切账号继续编辑；旧发送回包只清自己的原文，不能清新账号草稿。
  await clickChat(B)
  const sendText = `race-send-${TS}`
  await fill('.chat-composer textarea', sendText)
  await arm({ type: 'task.create', account: B })
  await page.focus('.chat-composer textarea')
  await page.keyboard.press('Enter')
  check(await waitHeld(), '聊天：已扣住 B 的发送受理回包')
  await clickAccount(A)
  await wait((account) => document.querySelector('.chat-composer-hint')?.textContent.includes(account), A)
  const afterA = `draft-a-after-send-${TS}`
  await fill('.chat-composer textarea', afterA)
  await release()
  await sleep(500)
  check(await inputValue('.chat-composer textarea') === afterA, '聊天：B 的发送回包不会清掉正在编辑的 A 草稿')
  const tasks = await mustPush('task.list', { account: B, page: 1, page_size: 200 })
  const sent = (tasks.list ?? []).find((t) => t.target === CHAT && t.payload?.text === sendText)
  sendTaskId = String(sent?.id ?? '')
  check(sent?.task_type === 'SEND_MESSAGE' && sent.account === B, '接口核对：发送任务严格归属实际选中的 B 账号')
  if (sendTaskId) await mustPush('task.cancel', { task_id: sendTaskId })
  await clickAccount(B)
  await wait((account) => document.querySelector('.chat-composer-hint')?.textContent.includes(account), B)
  check(await wait((text) => [...document.querySelectorAll('.chat-bubble.self-send')].some((b) => b.textContent.includes(text)), sendText),
    '聊天：切回 B 后只看到 B 自己的发送回显')

  const liveA = `live-a-only-${RUN}`
  await reportMessage(A, tokenA, 33, liveA)
  await sleep(900)
  check(!(await page.content()).includes(liveA), '聊天：A 的实时事件不会追加到 B 的同名消息流')
  const liveB = `live-b-only-${RUN}`
  await reportMessage(B, tokenB, 44, liveB)
  check(await wait((text) => [...document.querySelectorAll('.chat-bubble')].some((b) => b.textContent.includes(text)), liveB),
    '聊天：B 的实时事件按 source_accounts 正常追加')

  // ---- Messages：旧搜索 loading 不能阻断新账号搜索，旧结果更不能回写。
  await goto('/messages')
  await clickAccount(A)
  await fill('input[aria-label="搜索消息内容（回车）"]', Q)
  await arm({ type: 'message.search', account: A, q: Q })
  await page.focus('input[aria-label="搜索消息内容（回车）"]')
  await page.keyboard.press('Enter')
  check(await waitHeld(), '消息：已扣住 A 的搜索回包')
  await clickAccount(B)
  check(await wait((body) => document.body.innerText.includes(body), BODY_B), '消息：A 搜索在途时 B 的新搜索照常完成')
  await release()
  await sleep(400)
  check(await page.evaluate(({ a, b }) => document.body.innerText.includes(b) && !document.body.innerText.includes(a),
    { a: BODY_A, b: BODY_B }), '消息：放行 A 旧搜索后仍只显示 B 的结果')

  // ---- Contacts：A 首屏合并请求在途，切到 B 后放行 A，备注必须仍是 B。
  await goto('/contacts')
  await arm({ type: 'contact.list', account: A })
  await clickAccount(A)
  check(await waitHeld(), '通讯录：已扣住 A 的首屏合并请求')
  await clickAccount(B)
  check(await wait((remark) => document.body.innerText.includes(remark), REMARK_B), '通讯录：B 的联系人和群先装载')
  await release()
  await sleep(400)
  check(await page.evaluate(({ a, b }) => document.body.innerText.includes(b) && !document.body.innerText.includes(a),
    { a: REMARK_A, b: REMARK_B }), '通讯录：A 的迟到合并回包不能覆盖 B 的联系人')

  // ---- Records：订阅下拉与账号一致；共享账号下拉还会在页面不重载时发现新增/删除账号。
  await goto('/records')
  await arm({ type: 'subscription.list', account: A })
  await clickAccount(A)
  check(await waitHeld(), '记录：已扣住 A 的有效订阅清单')
  await clickAccount(B)
  await waitHeld().catch(() => false) // 已放行过的 held 为 0；这里只等待 B 的界面请求完成
  await sleep(700)
  await release()
  await openRecordSubscriptions()
  check(await page.evaluate(({ a, b }) => {
    const text = [...document.querySelectorAll('.el-select-dropdown__item')].filter((n) => n.getClientRects().length)
      .map((n) => n.textContent).join('\n')
    return text.includes(b) && !text.includes(a)
  }, { a: SUB_A, b: SUB_B }), '记录：放行 A 后订阅下拉仍只属于 B')
  await page.keyboard.press('Escape')

  await mustPush('account.create', { account: D, wxid: D })
  createdAccounts.push(D)
  await page.locator('.account-filter-select .el-select__wrapper').click()
  check(await wait((account) => [...document.querySelectorAll('.el-select-dropdown__item')]
    .some((n) => n.getClientRects().length && n.textContent.includes(account)), D, 22000),
  '共享账号筛选：页面不重载，15 秒轮询能发现新注册账号')
  await mustPush('account.delete', { account: D })
  check(await wait((account) => ![...document.querySelectorAll('.el-select-dropdown__item')]
    .some((n) => n.getClientRects().length && n.textContent.includes(account)), D, 22000),
  '共享账号筛选：删除账号也会随轮询从选项移除')
  await page.keyboard.press('Escape')

  // ---- Tokens：详情账号即使离开筛选结果/被删除，也会独立续取；失败必须显示旧状态警告。
  await goto('/tokens')
  await fill('input[aria-label="搜索微信号 / 账号 / 主机"]', C)
  check(await wait((account) => [...document.querySelectorAll('.el-table__body tr')]
    .some((r) => r.getClientRects().length && r.textContent.includes(account)), C), '账号页：搜索到待删除的临时账号')
  const detailClicked = await page.evaluate((account) => {
    const row = [...document.querySelectorAll('.el-table__body tr')].find((r) => r.textContent.includes(account))
    const button = row && [...row.querySelectorAll('button')].find((b) => b.textContent.trim() === '详情')
    button?.click()
    return Boolean(button)
  }, C)
  check(detailClicked && await wait((account) => [...document.querySelectorAll('.el-drawer')]
    .some((d) => d.getClientRects().length && d.textContent.includes(account)), C), '账号页：详情抽屉独立加载账号')
  await mustPush('account.delete', { account: C })
  check(await wait(() => [...document.querySelectorAll('.detail-warning')]
    .some((n) => n.getClientRects().length && n.textContent.includes('可能为旧状态')), null, 22000),
  '账号页：详情续取失败会明确提示可能为旧状态，不保留在线假象')

  check(errors.length === 0, `浏览器无脚本异常（${errors.length}）`)
} catch (e) {
  check(false, `专项中途异常：${String(e).slice(0, 300)}`)
} finally {
  if (page) await release().catch(() => {})
  await browser?.close().catch(() => {})
  if (sendTaskId) await push('task.cancel', { task_id: sendTaskId }).catch(() => {})
  for (const id of createdSubs) await push('subscription.delete', { subscription_id: id }).catch(() => {})
  if (consumerId) await push('consumer.delete', { consumer_id: consumerId }).catch(() => {})
  for (const account of createdAccounts) await push('account.delete', { account }).catch(() => {})
}
console.log(`RESULT ${fails.length === 0 ? 'PASS' : 'FAIL'} assertions=${fails.length} failed`)
if (fails.length) process.exitCode = 1
