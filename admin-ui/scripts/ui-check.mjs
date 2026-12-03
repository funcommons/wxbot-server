// 管理台全功能端到端（真实浏览器 + 真实服务端）：每个写流程都从界面上走一遍，并用接口交叉核对结果。
//   node scripts/ui-check.mjs [baseUrl]            # 缺省打已部署的管理台（http://127.0.0.1:8080）
//   UI_BASE=http://localhost:5173 node scripts/ui-check.mjs http://127.0.0.1:8080   # 开发服务器上的页面
//
// 覆盖：注册账号 → 签发令牌（复制到剪贴板）→ 注册码（签发 / 状态列 / 作废与二次确认）→ 新建消费者（凭据仅此一次、
// 开关列如实显示）→ 新建订阅（非法 JSON、创建、开关、投递明细、删除与二次确认）→ 聊天页发送（SEND_MESSAGE 任务回显）
// → 任务页取消（二次确认）/ 执行历史 → 通讯录搜索 / 群成员 → 消息全文搜索 → 删除账号 / 消费者（二次确认）。
// 任一项不通过 → exit 1。数据一律带 msge2e_ui 前缀，用到的都是没有 wxbot-helper 在线的临时账号（任务不会被执行），
// 结束时经接口清理；清库里剩下的行用 scripts/msg-check-cleanup.sql（只按前缀删）。
// 依赖 devDependency puppeteer-core + 本机 Chrome。
import puppeteer from 'puppeteer-core'
import { createHash, randomUUID } from 'node:crypto'

const API = (process.argv[2] || 'http://127.0.0.1:8080').replace(/\/$/, '')
const UI = process.env.UI_BASE || API
const TOKEN = process.env.WXUW_ADMIN_UI_TOKEN || 'wxbot-admin-2026'
const CHROME = process.env.CHROME_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'

// 看门狗：任何一步卡住（浏览器没响应之类）也不会挂着不退
setTimeout(() => { console.log('看门狗：巡检超时，按失败退出'); process.exit(2) }, 5 * 60_000).unref()

const fails = []
const check = (ok, msg) => { console.log(`${ok ? 'PASS' : 'FAIL'}  ${msg}`); if (!ok) fails.push(msg) }
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const TS = Date.now().toString(36)
const ACC = `wxid_msge2e_ui${TS}`
const CONS = `msge2e_ui${TS}`
const SUB = `msge2e_sub${TS}`
const CHAT = `msge2e_uichat${TS}`
const CONTACT = `msge2e_uicontact${TS}`
const GROUP = `msge2e_uigroup${TS}@chatroom`
const NICK = `UI联系人${TS}`
const WXID = `wxid_msge2e_uix${TS}`          // 注册表单里可选的 wxid（不填则与账号名相同）

/** 推送一条，返回回执。 */
async function push(type, data, authorization = `Bearer ${TOKEN}`) {
  const res = await fetch(`${API}/v1/push`, {
    method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: authorization },
    body: JSON.stringify({ messages: [{ v: 1, mid: `uic-${randomUUID()}`, type, ts: String(Date.now()), data }] }),
  })
  const env = await res.json()
  return env.data?.replies?.[0] ?? { code: env.code, message: env.message }
}
/** 用某个凭据拉一次任务流（空转，wait_ms=0）：code=0 即该凭据可用。 */
async function pullOk(stream, authorization) {
  const res = await fetch(`${API}/v1/pull`, {
    method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: authorization },
    body: JSON.stringify({ stream, wait_ms: 0 }),
  })
  return (await res.json()).code === 0
}

// ---------------------------------------------------------------- 浏览器
const browser = await puppeteer.launch({ executablePath: CHROME, headless: 'new', args: ['--no-sandbox'] })
// puppeteer-core 25 起没有现成的权限 API：直接走 CDP 授权剪贴板（「复制」那一步要回读校验）
const cdp = await browser.target().createCDPSession()
await cdp.send('Browser.grantPermissions', { origin: new URL(UI).origin, permissions: ['clipboardReadWrite', 'clipboardSanitizedWrite'] })
const page = await browser.newPage()
await page.setViewport({ width: 1440, height: 900 })
// 提示条（el-message）一闪而过：用 MutationObserver 全记下来
await page.evaluateOnNewDocument(() => {
  window.__toasts = []
  const seen = new Set()
  new MutationObserver(() => {
    for (const el of document.querySelectorAll('.el-message')) {
      const text = el.textContent.replace(/\s+/g, ' ').trim()
      if (text && !seen.has(text)) { seen.add(text); window.__toasts.push(text) }
    }
  }).observe(document, { childList: true, subtree: true })
})
const pageErrors = []
const badResponses = []
page.on('pageerror', (e) => pageErrors.push(String(e).slice(0, 200)))
page.on('response', (r) => { if (r.status() >= 400) badResponses.push(`${r.status()} ${new URL(r.url()).pathname}`) })
page.on('dialog', (d) => d.dismiss().catch(() => {}))

const mark = () => page.evaluate(() => window.__toasts?.length ?? 0)
const toastsSince = async (mark0) => page.evaluate((m) => (window.__toasts ?? []).slice(m), mark0)
const waitToast = async (mark0, text, timeout = 8000) => {
  const t0 = Date.now()
  while (Date.now() - t0 < timeout) {
    const hit = (await toastsSince(mark0)).find((s) => s.includes(text))
    if (hit) return hit
    await sleep(150)
  }
  return null
}
/** 等某个条件成立（在页面里求值的函数体字符串）。 */
const until = (fn, arg, timeout = 10000) => page.waitForFunction(fn, { timeout }, arg).then(() => true).catch(() => false)

const goto = async (path) => {
  await page.goto(`${UI}/admin${path}${path.includes('?') ? '&' : '?'}token=${TOKEN}`, { waitUntil: 'domcontentloaded', timeout: 30000 })
  await page.waitForFunction(() => document.querySelector('.live-badge')?.textContent.includes('实时'), { timeout: 20000 }).catch(() => {})
  await sleep(1800)
}
/** 按文字点一个可见元素（scope 限定在哪类元素里找；exact = 文字全等）。 */
const clickText = (text, scope = 'button', exact = false) => page.evaluate(({ text, scope, exact }) => {
  const norm = (s) => s.replace(/\s+/g, ' ').trim()
  const el = [...document.querySelectorAll(scope)].find((n) => n.getClientRects().length
    && (exact ? norm(n.textContent) === text : norm(n.textContent).includes(text)))
  if (!el) return false
  el.click()
  return true
}, { text, scope, exact })
/** 表格里第一个包含 needle 的可见行：整行文字 + 行内按钮文字。 */
const rowInfo = (needle) => page.evaluate((needle) => {
  const tr = [...document.querySelectorAll('.el-table__body tr')]
    .find((t) => t.getClientRects().length && t.textContent.includes(needle))
  return tr ? { text: tr.textContent.replace(/\s+/g, ' ').trim(), buttons: [...tr.querySelectorAll('button')].map((b) => b.textContent.trim()).filter(Boolean) }
    : null
}, needle)
const clickRowButton = (needle, label) => page.evaluate(({ needle, label }) => {
  const tr = [...document.querySelectorAll('.el-table__body tr')]
    .find((t) => t.getClientRects().length && t.textContent.includes(needle))
  const b = tr && [...tr.querySelectorAll('button')].find((x) => x.textContent.trim() === label)
  if (!b) return false
  b.click()
  return true
}, { needle, label })
const clickRowSwitch = (needle) => page.evaluate((needle) => {
  const tr = [...document.querySelectorAll('.el-table__body tr')]
    .find((t) => t.getClientRects().length && t.textContent.includes(needle))
  const s = tr && tr.querySelector('.fc-switch')
  if (!s) return false
  s.click()
  return true
}, needle)

const dialogInfo = (title) => page.evaluate((title) => {
  const d = [...document.querySelectorAll('.el-dialog')].find((x) => x.getClientRects().length && x.offsetWidth > 0
    && (title === undefined || (x.querySelector('.el-dialog__title')?.textContent || '').includes(title)))
  if (!d) return null
  return {
    title: (d.querySelector('.el-dialog__title')?.textContent || '').trim(),
    text: d.textContent.replace(/\s+/g, ' ').trim(),
    buttons: [...d.querySelectorAll('button')].map((b) => b.textContent.trim()).filter(Boolean),
    creds: [...d.querySelectorAll('.cred-value')].map((c) => c.textContent.trim()),
  }
}, title)
/** 取可见弹窗的 ElementHandle（用来往输入框里打字）。 */
const dialogHandle = (title) => page.evaluateHandle((title) => [...document.querySelectorAll('.el-dialog')]
  .find((x) => x.getClientRects().length && x.offsetWidth > 0
    && (title === undefined || (x.querySelector('.el-dialog__title')?.textContent || '').includes(title))) ?? null, title)
/** 往弹窗里第 index 个输入框 / 文本域里打字（先全选清空）。 */
async function typeInDialog(title, index, text) {
  const dialog = await dialogHandle(title)
  const inputs = await dialog.$$('input, textarea')
  const input = inputs[index]
  if (!input) return false
  await replaceText(input, text)
  return true
}
/** 把输入框 / 文本域整个换成一段文字（走原生 setter + input 事件，v-model 照常收到）。 */
async function replaceText(handle, text) {
  await handle.focus()
  return page.evaluate((el, value) => {
    const proto = el instanceof HTMLTextAreaElement ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype
    Object.getOwnPropertyDescriptor(proto, 'value').set.call(el, value)
    el.dispatchEvent(new Event('input', { bubbles: true }))
  }, handle, text)
}

/** 弹窗里按文字点按钮。 */
const clickInDialog = (title, label) => page.evaluate(({ title, label }) => {
  const d = [...document.querySelectorAll('.el-dialog')].find((x) => x.getClientRects().length && x.offsetWidth > 0
    && (x.querySelector('.el-dialog__title')?.textContent || '').includes(title))
  const b = d && [...d.querySelectorAll('button')].find((x) => x.textContent.trim() === label)
  if (!b) return false
  b.click()
  return true
}, { title, label })
/** 全站共用的危险操作确认弹窗。 */
const confirmInfo = () => page.evaluate(() => {
  const d = [...document.querySelectorAll('.el-dialog.fc-confirm-dialog')].find((x) => x.getClientRects().length && x.offsetWidth > 0)
  return d ? { text: d.textContent.replace(/\s+/g, ' ').trim(), buttons: [...d.querySelectorAll('.el-dialog__footer button')].map((b) => b.textContent.trim()) } : null
})
const confirmClick = (which) => page.evaluate((which) => {
  const d = [...document.querySelectorAll('.el-dialog.fc-confirm-dialog')].find((x) => x.getClientRects().length && x.offsetWidth > 0)
  const bs = d ? [...d.querySelectorAll('.el-dialog__footer button')] : []
  const b = which === 'confirm' ? bs.at(-1) : bs[0]            // 确认钮在右（红色），取消在左
  if (!b) return false
  b.click()
  return true
}, which)
/** 下拉选择：点开 scope 里的下拉，选文字含 optionText 的那一项。 */
async function pickOption(scope, optionText) {
  const opened = await page.evaluate((scope) => {
    const root = [...document.querySelectorAll(scope)].find((n) => n.getClientRects().length)
    const wrapper = root && (root.matches('.el-select') ? root : root.querySelector('.el-select'))
    const target = wrapper && (wrapper.querySelector('.el-select__wrapper') ?? wrapper)
    if (!target) return false
    target.click()
    return true
  }, scope)
  if (!opened) return false
  await sleep(500)
  return page.evaluate((text) => {
    const item = [...document.querySelectorAll('.el-select-dropdown__item')]
      .find((n) => n.getClientRects().length && n.textContent.trim().includes(text))
    if (!item) return false
    item.click()
    return true
  }, optionText)
}

try {
  // ================================================================ 1. Token 管理：注册账号 → 签发令牌 → 注册码
  await goto('/tokens')
  check(await clickText('注册账号'), 'Token：账号令牌页有「注册账号」入口')
  await sleep(600)
  check((await dialogInfo('注册账号')) !== null, 'Token：点「注册账号」打开表单')
  await typeInDialog('注册账号', 0, ACC)
  await typeInDialog('注册账号', 1, WXID)
  let m0 = await mark()
  await clickInDialog('注册账号', '保存')
  check((await waitToast(m0, ACC)) !== null, `Token：注册成功提示带上账号名（${ACC}）`)
  await sleep(700)                                                  // 等关闭动画走完
  check((await dialogInfo('注册账号')) === null, 'Token：保存后表单关闭')
  const accGet = await push('account.get', { account: ACC })
  check(accGet.code === 0 && accGet.data?.wxid === WXID, `接口核对：账号已存在，可选的 wxid 如表单所填（${accGet.code}）`)

  // 搜索框过滤出刚建的账号
  await page.type('.fc-filter-bar input', ACC)
  await sleep(600)
  const accRows = await page.evaluate(() => [...document.querySelectorAll('.el-table__body tr')].filter((t) => t.getClientRects().length).length)
  check(accRows === 1 && (await rowInfo(ACC)) !== null, `Token：搜索框过滤后只剩这一行（${accRows} 行）`)

  check(await clickRowButton(ACC, '签发令牌'), 'Token：行内「签发令牌」')
  await sleep(600)
  check((await dialogInfo('签发令牌')) !== null, 'Token：签发参数表单打开（缺省 90 天）')
  await clickInDialog('签发令牌', '确定')
  await until(() => [...document.querySelectorAll('.el-dialog')].some((d) => d.getClientRects().length && d.querySelectorAll('.cred-value').length === 2))
  const issued = await dialogInfo('令牌已签发')
  check(issued !== null && issued.creds.length === 2 && issued.creds.every((c) => c.length > 40),
    issued ? 'Token：签发结果仅此一次展示 Access / Refresh Token' : 'Token：签发结果仅此一次展示 Access / Refresh Token')
  const accessToken = issued?.creds?.[0] ?? ''
  check(await clickInDialog('令牌已签发', '复制'), 'Token：复制按钮')
  await sleep(500)
  const clip = await page.evaluate(() => navigator.clipboard.readText().catch(() => ''))
  check(clip === accessToken && accessToken.length > 40, 'Token：复制到剪贴板的就是 Access Token')
  check(await pullOk('task', `Bearer ${accessToken}`), '接口核对：签发的 Access Token 能以 client 身份拉取')
  await clickInDialog('令牌已签发', '确定')
  await sleep(500)

  // 注册码
  check(await clickText('注册码', '.fc-tab', true), 'Token：切到「注册码」页签')
  await sleep(900)
  check(await clickText('新建'), 'Token：注册码「新建」')
  await sleep(600)
  await typeInDialog('新建', 0, `ui-code-${TS}`)
  await typeInDialog('新建', 1, ACC)
  await typeInDialog('新建', 2, '1')
  await clickInDialog('新建', '保存')
  await until(() => [...document.querySelectorAll('.el-dialog')].some((d) => d.getClientRects().length
    && (d.querySelector('.el-dialog__title')?.textContent || '').includes('注册码已签发')))
  const codeIssued = await dialogInfo('注册码已签发')
  check(codeIssued !== null && codeIssued.creds.length === 1 && codeIssued.creds[0].length > 8, 'Token：注册码明文仅此一次展示')
  await clickInDialog('注册码已签发', '确定')
  await sleep(900)
  const CODE = `ui-code-${TS}`
  let codeRow = await rowInfo(CODE)
  check(codeRow !== null && codeRow.text.includes(ACC), 'Token：注册码列表里预绑定账号如实显示（线上字段 pre_bound_account）')
  check(codeRow?.text.includes('有效') === true, 'Token：新注册码的状态是「有效」')
  check(await clickRowButton(CODE, '作废'), 'Token：有效注册码有「作废」')
  await sleep(600)
  let cf = await confirmInfo()
  check(cf !== null && cf.text.includes('作废注册码'), cf ? `Token：作废先弹确认（${cf.text.slice(0, 40)}…）` : 'Token：作废先弹确认')
  await confirmClick('cancel')
  await sleep(700)
  check((await confirmInfo()) === null && (await rowInfo(CODE))?.text.includes('有效'), 'Token：确认框点「取消」什么都不发生')
  await clickRowButton(CODE, '作废')
  await sleep(600)
  m0 = await mark()
  await confirmClick('confirm')
  check((await waitToast(m0, '注册码已作废')) !== null, 'Token：确认后提示「注册码已作废」')
  await until((c) => [...document.querySelectorAll('.el-table__body tr')].some((t) => t.getClientRects().length && t.textContent.includes(c) && t.textContent.includes('已作废')), CODE)
  codeRow = await rowInfo(CODE)
  check(codeRow?.text.includes('已作废') === true && !codeRow.buttons.includes('作废'), 'Token：该行状态变「已作废」，不再提供「作废」')
  const codeList = await push('reg_code.list', { page: 1, page_size: 100 })
  const codeVo = (codeList.data?.list ?? []).find((c) => c.label === CODE)
  check(codeVo?.is_deleted === 1, '接口核对：注册码已软删（is_deleted=1）')

  // ================================================================ 2. 造数（接口）：一个联系人 + 一个群 + 一条消息，供搜索用
  const seed = await push('relation.report', {
    account: ACC,
    contacts: [{ username: CONTACT, nick_name: NICK, remark: `UI备注${TS}`, source: 'CONTACT' }],
    groups: [{ username: GROUP, display_name: `UI群${TS}`, member_count: 2 }],
    group_members: [{ group_username: GROUP, member_username: CONTACT, nick_name: `成员${TS}` },
      { group_username: GROUP, member_username: ACC, is_owner: true }],
    labels: [], label_members: [], conversations: [{ username: CHAT, is_group: false, display_name: '会话 ui' }, { username: GROUP, is_group: true, display_name: `UI群${TS}` }],
  }, `Bearer ${accessToken}`)
  check(seed.code === 0, `造数：关系上报（联系人 / 群 / 成员 / 会话，${seed.code}）`)
  const BODY = `ui-check 全文检索 ${TS}`
  const msg = await push('message.report', {
    account: ACC, batch_ref: `msge2e_ui${TS}`,
    chats: [{
      chat_username: CHAT,
      cursor: { shard: 'db/MSG0.db', max_local_id: 7, max_sort_seq: 70 },
      messages: [{
        shard: 'db/MSG0.db', local_id: 7, sort_seq: 70, create_time_raw: Math.floor(Date.now() / 1000),
        type_code: '1', type_name: '文本', sender_username: ACC, body: BODY,
        content_sha256: createHash('sha256').update(`ui:${TS}`).digest('hex'), is_revoked: false, attachments: [],
      }],
    }],
  }, `Bearer ${accessToken}`)
  check(msg.code === 0, `造数：上报一条消息「${BODY}」（${msg.code}）`)

  // ================================================================ 3. 消费者
  await goto('/consumers')
  check(await clickText('新建消费者'), '消费者：「新建消费者」')
  await sleep(600)
  await typeInDialog('新建消费者', 0, CONS)
  // 打开 WEBHOOK 开关（第 2 个开关）并填 URL
  const consDialog = await dialogHandle('新建消费者')
  const switches = await consDialog.$$('.fc-switch')          // SDK 的开关是 <button class="fc-switch">
  await switches[1].click()
  await sleep(300)
  await typeInDialog('新建消费者', 1, 'https://example.invalid/hook')
  await clickInDialog('新建消费者', '保存')
  await until(() => [...document.querySelectorAll('.el-dialog')].some((d) => d.getClientRects().length
    && (d.querySelector('.el-dialog__title')?.textContent || '').includes('仅此一次')))
  const cred = await dialogInfo('仅此一次')
  check(cred !== null && cred.creds.length === 2, cred ? '消费者：凭据仅此一次展示（POLL Token + Webhook Secret）' : '消费者：凭据仅此一次展示')
  check(await pullOk('delivery', `Bearer ${cred?.creds?.[0] ?? ''}`), '接口核对：POLL Token 能拉取投递流')
  await clickInDialog('仅此一次', '确定')
  await sleep(900)
  let consRow = await rowInfo(CONS)
  check(consRow !== null && /是\s*是/.test(consRow.text.replace(CONS, '')), `消费者：开关列如实显示（启用 POLL=是、启用 WEBHOOK=是；行文字「${consRow?.text.slice(0, 90)}」）`)
  const consList = await push('consumer.list', { page: 1, page_size: 100 })
  const consVo = (consList.data?.list ?? []).find((c) => c.name === CONS)
  check(consVo?.poll_enabled === true && consVo?.webhook_enabled === true, '接口核对：消费者两个开关都已打开')
  const CONS_ID = String(consVo?.id ?? '')

  // ================================================================ 4. 订阅
  await goto('/subscriptions')
  check(await clickText('新建订阅'), '订阅：「新建订阅」')
  await sleep(600)
  await typeInDialog('新建订阅', 1, 'x')                                   // 名称
  const subDialog = await dialogHandle('新建订阅')
  const areas = await subDialog.$$('textarea')
  await replaceText(areas[0], '{bad json')
  m0 = await mark()
  await clickInDialog('新建订阅', '保存')
  const badToast = await waitToast(m0, 'JSON')
  check(badToast !== null && (await dialogInfo('新建订阅')) !== null, `订阅：过滤条件不是合法 JSON 时提示并且不提交（${badToast ?? '无提示'}）`)
  check(await pickOption('.el-dialog', CONS), '订阅：消费者下拉里选中刚建的消费者')
  await typeInDialog('新建订阅', 1, SUB)
  await replaceText(areas[0], '{"keyword":"ui"}')
  m0 = await mark()
  await clickInDialog('新建订阅', '保存')
  check((await waitToast(m0, '订阅已创建')) !== null, '订阅：创建成功提示')
  await until((s) => [...document.querySelectorAll('.el-table__body tr')].some((t) => t.getClientRects().length && t.textContent.includes(s)), SUB)
  let subRow = await rowInfo(SUB)
  check(subRow !== null && subRow.text.includes('POLL'), '订阅：列表里出现新订阅（POLL 拉取）')
  const subList = await push('subscription.list', { consumer_id: CONS_ID, page: 1, page_size: 50 })
  const subVo = (subList.data?.list ?? []).find((s) => s.name === SUB)
  check(subVo?.consumer_id === CONS_ID && subVo?.delivery_mode === 'POLL' && subVo?.enabled === 1
    && JSON.parse(subVo?.filter ?? '{}').keyword === 'ui', '接口核对：订阅归属该消费者、过滤条件 / 模式 / 启用状态与表单一致')
  // 开关
  check(await clickRowSwitch(SUB), '订阅：行内开关')
  m0 = await mark()
  check((await waitToast(m0, '订阅已更新')) !== null, '订阅：开关切换提示「订阅已更新」')
  const off = (await push('subscription.list', { consumer_id: CONS_ID, page: 1, page_size: 50 })).data?.list?.find((s) => s.name === SUB)
  check(off?.enabled === 0, '接口核对：订阅已停用（enabled=0）')
  await clickRowSwitch(SUB)
  await sleep(900)
  const on = (await push('subscription.list', { consumer_id: CONS_ID, page: 1, page_size: 50 })).data?.list?.find((s) => s.name === SUB)
  check(on?.enabled === 1, '接口核对：订阅重新启用（enabled=1）')
  // 投递明细
  check(await clickRowButton(SUB, '投递'), '订阅：行内「投递」')
  await until(() => [...document.querySelectorAll('.el-drawer')].some((d) => d.getClientRects().length), null)
  const dlv = await page.evaluate(() => {
    const d = [...document.querySelectorAll('.el-drawer')].find((x) => x.getClientRects().length)
    return d ? { title: (d.querySelector('.el-drawer__title, .el-drawer__header')?.textContent || '').trim(), text: d.textContent.replace(/\s+/g, ' ').trim() } : null
  })
  check(dlv !== null && dlv.title.includes(SUB) && dlv.text.includes('暂无数据'), `订阅：投递明细抽屉打开（${dlv?.title ?? '没打开'}），空态文案是「暂无数据」而不是原始键`)
  await page.keyboard.press('Escape')
  await sleep(800)
  // 删除 + 二次确认
  check(await clickRowButton(SUB, '删除'), '订阅：行内「删除」')
  await sleep(600)
  cf = await confirmInfo()
  check(cf !== null && cf.text.includes(SUB), cf ? `订阅：删除先弹确认（${cf.text}）` : '订阅：删除先弹确认')
  await confirmClick('cancel')
  await sleep(800)
  check((await rowInfo(SUB)) !== null, '订阅：确认框点「取消」订阅还在')
  await clickRowButton(SUB, '删除')
  await sleep(600)
  m0 = await mark()
  await confirmClick('confirm')
  check((await waitToast(m0, '订阅已删除')) !== null, '订阅：确认后提示「订阅已删除」')
  check((await push('subscription.list', { consumer_id: CONS_ID, page: 1, page_size: 50 })).data?.list?.every((s) => s.name !== SUB), '接口核对：订阅已删除')

  // ================================================================ 5. 聊天页发送（SEND_MESSAGE 任务 + 本地回显）
  // 没有归属账号的会话（深链到一个从没同步过的会话，合成行）：不知道以谁的身份发 → 不建任务，输入区提示先选账号
  const NOOWNER = `msge2e_uinobody${TS}`
  await goto(`/chats?chat=${NOOWNER}`)
  await page.waitForSelector('.chat-composer', { timeout: 20000 })
  await sleep(800)
  await page.type('.chat-composer textarea', '不该发出去')
  await page.keyboard.press('Enter')
  await sleep(900)
  check(!(await push('task.list', { status: 'PENDING', page: 1, page_size: 50 })).data?.list?.some((t) => t.target === NOOWNER),
    '聊天：会话还没有归属账号时回车不建任务')
  check((await page.evaluate(() => document.querySelector('.chat-composer-hint')?.textContent || '')).includes('选择账号'),
    '聊天：输入区提示先选择账号')
  check((await page.evaluate(() => document.querySelector('.chat-composer .el-button.is-disabled, .chat-composer button[disabled]') !== null)),
    '聊天：这时发送按钮是禁用的')

  // 有归属账号的会话：筛选栏停在「全部账号」也要以会话自己的账号发（不能回落到列表里第一个账号）
  await goto(`/chats?chat=${CHAT}`)
  await page.waitForSelector('.chat-composer', { timeout: 20000 })
  await sleep(800)
  const filterText = await page.evaluate(() => document.querySelector('.wx-list-tools .el-select')?.textContent || '')
  check(filterText.includes('全部账号'), `聊天：账号筛选停在「全部账号」（${filterText.trim()}）`)
  const SAY = `ui-check 发送 ${TS}`
  await page.type('.chat-composer textarea', SAY)
  await page.keyboard.press('Enter')
  await until((s) => [...document.querySelectorAll('.chat-bubble.self-send')].some((b) => b.textContent.includes(s)), SAY)
  const echo = await page.evaluate((s) => [...document.querySelectorAll('.chat-bubble.self-send')].some((b) => b.textContent.includes(s)), SAY)
  check(echo, `聊天：回车发送后出现本地回显「${SAY}」`)
  const tasks = await push('task.list', { status: 'PENDING', page: 1, page_size: 50 })
  const sent = (tasks.data?.list ?? []).find((t) => t.target === CHAT && t.payload?.text === SAY)
  check(sent?.task_type === 'SEND_MESSAGE' && sent?.account === ACC,
    `接口核对：生成一条 SEND_MESSAGE 任务，账号 = 会话自己的归属账号（目标会话 / 文本与输入一致；account=${sent?.account ?? '无'}）`)
  const TASK_ID = String(sent?.id ?? '')

  // ================================================================ 6. 任务：取消（二次确认）/ 执行历史
  await goto('/tasks')
  await page.type('.fc-filter-bar input', TASK_ID)
  await sleep(600)
  const taskRow = await rowInfo(TASK_ID)
  check(taskRow !== null && taskRow.text.includes('PENDING') && taskRow.buttons.includes('取消'), '任务：按任务号过滤出这一行，待执行任务提供「取消」')
  check(await clickRowButton(TASK_ID, '取消'), '任务：点「取消」')
  await sleep(600)
  cf = await confirmInfo()
  check(cf !== null && cf.text.includes(TASK_ID), cf ? `任务：取消先弹确认（${cf.text}）` : '任务：取消先弹确认')
  await confirmClick('cancel')
  await sleep(800)
  check((await rowInfo(TASK_ID))?.text.includes('PENDING'), '任务：确认框点「取消」任务照旧')
  await clickRowButton(TASK_ID, '取消')
  await sleep(600)
  m0 = await mark()
  await confirmClick('confirm')
  check((await waitToast(m0, '任务已取消')) !== null, '任务：确认后提示「任务已取消」')
  await until((id) => [...document.querySelectorAll('.el-table__body tr')].some((t) => t.getClientRects().length && t.textContent.includes(id) && t.textContent.includes('CANCELLED')), TASK_ID)
  check(((await push('task.list', { page: 1, page_size: 50 })).data?.list ?? []).some((t) => String(t.id) === TASK_ID && t.status === 'CANCELLED'), '接口核对：任务状态 CANCELLED')
  check(await clickRowButton(TASK_ID, '执行历史'), '任务：「执行历史」')
  await until(() => [...document.querySelectorAll('.el-drawer')].some((d) => d.getClientRects().length), null)
  const runs = await page.evaluate((id) => {
    const d = [...document.querySelectorAll('.el-drawer')].find((x) => x.getClientRects().length)
    return d ? (d.querySelector('.el-drawer__title, .el-drawer__header')?.textContent || '').trim() : ''
  }, TASK_ID)
  check(runs.includes(TASK_ID), `任务：执行历史抽屉打开（${runs || '没打开'}）`)
  await page.keyboard.press('Escape')
  await sleep(800)

  // ================================================================ 7. 通讯录：搜索（全通讯录范围）/ 群成员
  await goto('/contacts')
  await page.type('.fc-filter-bar input', NICK)
  await until((n) => [...document.querySelectorAll('.el-table__body tr')].some((t) => t.getClientRects().length && t.textContent.includes(n)), NICK)
  const contactRows = await page.evaluate(() => [...document.querySelectorAll('.el-table__body tr')].filter((t) => t.getClientRects().length).length)
  check(contactRows === 1 && (await rowInfo(CONTACT)) !== null, `通讯录：按昵称「${NICK}」搜，全通讯录范围命中 1 行（${contactRows} 行）`)
  const kw = await push('contact.list', { keyword: NICK, page: 1, page_size: 20 })
  check(Number(kw.data?.total) === 1 && kw.data?.list?.[0]?.username === CONTACT, '接口核对：contact.list keyword 模糊匹配（用户名 / 别名 / 昵称 / 备注）')
  const kwBad = await push('contact.list', { keyword: 'x'.repeat(65) })
  check(kwBad.code === 10102, `接口核对：keyword 超过 64 字符 → 10102（${kwBad.code}）`)
  await page.evaluate(() => {
    const el = [...document.querySelectorAll('.fc-filter-bar input')].find((n) => n.getClientRects().length)
    if (!el) return
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(el, '')
    el.dispatchEvent(new Event('input', { bubbles: true }))
  })
  await sleep(1200)
  const allRows = await page.evaluate(() => [...document.querySelectorAll('.el-table__body tr')].filter((t) => t.getClientRects().length).length)
  check(allRows > 1, `通讯录：清空关键字回到整页（${allRows} 行）`)
  check(await clickText('群与成员', '.fc-tab', true), '通讯录：切到「群与成员」')
  await sleep(1500)
  check(await page.evaluate((g) => {
    const tr = [...document.querySelectorAll('.el-table__body tr')].find((t) => t.getClientRects().length && t.textContent.includes(g))
    if (!tr) return false
    tr.querySelector('td').click()
    return true
  }, GROUP), '通讯录：点群所在行')
  await until(() => [...document.querySelectorAll('.el-drawer')].some((d) => d.getClientRects().length && d.textContent.includes('成员')))
  const members = await page.evaluate(() => {
    const d = [...document.querySelectorAll('.el-drawer')].find((x) => x.getClientRects().length)
    if (!d) return null
    const rows = [...d.querySelectorAll('.el-table__body tr')].map((tr) => tr.textContent.replace(/\s+/g, ' ').trim())
    return { rows, owners: [...d.querySelectorAll('.fc-tag, .el-tag')].filter((t) => t.textContent.trim() === '群主').length }
  })
  check(members !== null && members.rows.length === 2 && members.rows.some((r) => r.includes(`成员${TS}`)),
    `通讯录：群成员抽屉里 2 位成员，昵称如实显示（${members?.rows.map((r) => r.slice(0, 36)).join(' | ') ?? '没打开'}）`)
  check(members?.owners === 1, `通讯录：群主标记显示（${members?.owners ?? 0} 个）`)
  await page.keyboard.press('Escape')
  await sleep(800)

  // ================================================================ 8. 消息：全文搜索
  await goto('/messages')
  await page.type('.fc-filter-bar input', `全文检索 ${TS}`)
  await page.keyboard.press('Enter')
  await until((c) => [...document.querySelectorAll('.el-table__body tr')].some((t) => t.getClientRects().length && t.textContent.includes(c)), CHAT)
  const hits = await page.evaluate(() => [...document.querySelectorAll('.el-table__body tr')].filter((t) => t.getClientRects().length).map((t) => t.textContent.replace(/\s+/g, ' ').trim()))
  check(hits.length === 1 && hits[0].includes(CHAT) && hits[0].includes(BODY), `消息：全文搜索命中那条消息（${hits.length} 条）`)
  check(await page.evaluate(() => [...document.querySelectorAll('.fc-tag')].some((t) => t.getClientRects().length && t.textContent.includes('全文检索'))),
    '消息：结果区标着当前搜索词（可一键清除）')
  check(await page.evaluate((c) => {
    const cell = [...document.querySelectorAll('.el-table__body tr td')].find((t) => t.getClientRects().length && t.textContent.trim() === c)
    if (!cell) return false
    cell.querySelector('.link-cell')?.click()
    return true
  }, CHAT), '消息：点结果里的会话 ID')
  await until((b) => [...document.querySelectorAll('.el-drawer')].some((d) => d.getClientRects().length && d.textContent.includes(b)), BODY)
  check(true, '消息：打开该会话的消息抽屉，里面就是这条消息')

  // ================================================================ 9. 删除账号 / 消费者（二次确认）
  await goto('/tokens')
  await page.type('.fc-filter-bar input', ACC)
  await sleep(600)
  check(await clickRowButton(ACC, '删除'), 'Token：行内「删除」')
  await sleep(600)
  cf = await confirmInfo()
  check(cf !== null && cf.text.includes(ACC), cf ? `Token：删除账号先弹确认（${cf.text.slice(0, 46)}…）` : 'Token：删除账号先弹确认')
  await confirmClick('cancel')
  await sleep(800)
  check((await rowInfo(ACC)) !== null, 'Token：确认框点「取消」账号还在')
  await clickRowButton(ACC, '删除')
  await sleep(600)
  m0 = await mark()
  await confirmClick('confirm')
  check((await waitToast(m0, '账号已删除')) !== null, 'Token：确认后提示「账号已删除」')
  check((await push('account.get', { account: ACC })).code !== 0, '接口核对：账号已删除（查不到了）')
  check(!(await pullOk('task', `Bearer ${accessToken}`)), '接口核对：该账号名下的令牌随之作废')

  await goto('/consumers')
  check(await clickRowButton(CONS, '删除'), '消费者：行内「删除」')
  await sleep(600)
  cf = await confirmInfo()
  check(cf !== null && cf.text.includes(CONS), cf ? `消费者：删除先弹确认（${cf.text.slice(0, 46)}…）` : '消费者：删除先弹确认')
  m0 = await mark()
  await confirmClick('confirm')
  check((await waitToast(m0, '消费者已删除')) !== null, '消费者：确认后提示「消费者已删除」')
  check((await push('consumer.list', { page: 1, page_size: 100 })).data?.list?.every((c) => c.name !== CONS), '接口核对：消费者已删除')
} catch (e) {
  check(false, `探针中途出错：${String(e).slice(0, 200)}`)
} finally {
  await browser.close().catch(() => {})
}

// ---------------------------------------------------------------- 清理（任何一步失败都走这里）
const cleanup = await Promise.all([
  push('account.delete', { account: ACC }),
  push('consumer.delete', { consumer_id: (await push('consumer.list', { page: 1, page_size: 100 })).data?.list?.find((c) => c.name === CONS)?.id }),
])
console.log(`清理：删除临时账号 / 消费者（${cleanup.map((r) => r.code).join(' / ')}；10101 = 本来就不在）`)
check(pageErrors.length === 0, `全程无脚本异常（${pageErrors.slice(0, 2).join(' | ') || '无'}）`)
check(badResponses.length === 0, `全程没有 4xx / 5xx 响应（${badResponses.slice(0, 3).join('，') || '无'}）`)
// 先断开浏览器级 CDP 会话：否则 Node 退出时 libuv 断言崩溃，退出码不可控
await cdp.detach().catch(() => {})
console.log(fails.length ? `\n${fails.length} 项不通过` : '\n管理台全功能端到端全部通过')
process.exit(fails.length ? 1 : 0)
