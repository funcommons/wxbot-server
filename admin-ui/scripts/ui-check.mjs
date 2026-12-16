// 管理台全功能端到端（真实浏览器 + 真实服务端）：每个写流程都从界面上走一遍，并用接口交叉核对结果。
//   node scripts/ui-check.mjs [baseUrl]            # 缺省打已部署的管理台（http://127.0.0.1:8080）
//   UI_BASE=http://localhost:5173 node scripts/ui-check.mjs http://127.0.0.1:8080   # 开发服务器上的页面
//
// 覆盖：注册账号 → 签发令牌（复制到剪贴板）→ 注册码（签发 / 状态列 / 作废与二次确认）→ 新建消费者（凭据仅此一次、
// 开关列如实显示）→ 订阅（表单校验、选择会话弹窗、指定群聊 / 联系人的通配条件、命中预览、创建、状态筛选、行内开关、
// 投递明细、编辑（改名 / 换条件）、界面里建的条件端到端决定投不投、删除与二次确认；评审回归另起一段——列表摘要里的
// 「等 N 个」要带数字、编辑无名订阅不必起名、编辑时清空数值 = 恢复缺省、选择会话到 100 上限、晚到的旧列表回包不能盖掉
// 新状态）→ 聊天页发送（SEND_MESSAGE 任务回显）→ 任务页取消（二次确认）/ 执行历史 → 通讯录搜索 / 群成员 → 消息全文搜索
// → 删除账号 / 消费者（二次确认）。
// 任一项不通过 → exit 1。数据一律带 msge2e_ 前缀（账号是 wxid_msge2e_…），用到的都是没有 wxbot-helper 在线的临时账号
// （任务不会被执行），结束时经接口清理；清库里剩下的行用 scripts/msg-check-cleanup.sql（只按前缀删）。
// 一遍输出多少行断言：当前账号运行态版正常走完是 207 行。少一行就对照上面的覆盖顺序找是哪一段。
// 依赖 devDependency puppeteer-core + 本机 Chrome。
import puppeteer from 'puppeteer-core'
import { createHash, randomUUID } from 'node:crypto'

const API = (process.argv[2] || 'http://127.0.0.1:8080').replace(/\/$/, '')
const UI = process.env.UI_BASE || API
const TOKEN = process.env.WXUW_ADMIN_UI_TOKEN || 'wxbot-admin-2026'
const CHROME = process.env.CHROME_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'

// 看门狗：任何一步卡住（浏览器没响应之类）也不会挂着不退
setTimeout(() => { console.log('看门狗：巡检超时，按失败退出'); process.exit(2) }, 8 * 60_000).unref()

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
const REMARK = `UI备注${TS}`                       // 第 2 节造的联系人的备注（通讯录里显示名就是它）
const GNAME = `UI群${TS}`                          // 第 2 节造的群的群名
// 通配符带上本次运行的后 4 位：数据库里还留着上一次运行的群 / 联系人时（清理 SQL 是单独跑的），
// 光写「UI群*」会把它们也命中，命中数就对不上了
const GPAT = `UI群*${TS.slice(-4)}`                // 群名通配，只命中本次运行造的群
const RPAT = `UI备注*${TS.slice(-4)}`               // 联系人备注通配，只命中本次运行造的联系人
const WXID = `wxid_msge2e_uix${TS}`          // 注册表单里可选的 wxid（不填则与账号名相同）
const FIX_SUBS = []                           // 第 4b 节经接口建的订阅：任何一步失败，结尾的清理都删得到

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
// 提示条（el-message）一闪而过：用 MutationObserver 全记下来。同一个提示条节点会触发很多次回调，按「节点」去重——
// 不能按文字去重：同一种提示在同一条页面上出现第二次（订阅页的「订阅已更新」有三次：开关停用、开关启用、编辑保存）就记不下了
await page.evaluateOnNewDocument(() => {
  window.__toasts = []
  const seen = new WeakSet()
  new MutationObserver(() => {
    for (const el of document.querySelectorAll('.el-message')) {
      if (seen.has(el)) continue
      const text = el.textContent.replace(/\s+/g, ' ').trim()
      if (!text) continue
      seen.add(el)
      window.__toasts.push(text)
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

// ---- 订阅表单 / 选择会话弹窗专用的 helper（v1.2.0）。两个弹窗会叠着，一律按标题 + aria-label 定位，不靠「第几个输入框」

/**
 * 在标题含 title 的弹窗里，按属性精确找一个可见元素（selector + 属性名 + 属性值，如输入框的 aria-label）。
 * 弹窗没开或没有这个元素返回 null。
 */
async function inDialog(title, selector, attr, value) {
  const dialog = await dialogHandle(title)
  if (!(await dialog.evaluate((d) => Boolean(d)))) { await dialog.dispose(); return null }
  const found = await dialog.evaluateHandle((d, { selector, attr, value }) => {
    const norm = (x) => (x || '').replace(/\s+/g, ' ').trim()
    return [...d.querySelectorAll(selector)].find((n) => n.getClientRects().length && norm(n.getAttribute(attr)) === value) ?? null
  }, { selector, attr, value })
  await dialog.dispose()
  if (!(await found.evaluate((n) => Boolean(n)))) { await found.dispose(); return null }
  return found
}
/** 往标题含 title 的弹窗里 aria-label 为 label 的输入框打字（先全选清空）。 */
async function typeByLabel(title, label, text) {
  const input = await inDialog(title, 'input, textarea', 'aria-label', label)
  if (!input) return false
  await replaceText(input, text)
  await input.dispose()
  return true
}
/** 表格里包含 needle 的那一行里的全部标签文字（订阅的「订阅条件」列就是一组标签）。 */
const rowTags = (needle) => page.evaluate((needle) => {
  const tr = [...document.querySelectorAll('.el-table__body tr')]
    .find((t) => t.getClientRects().length && t.textContent.includes(needle))
  return tr ? [...tr.querySelectorAll('.fc-tag')].map((n) => n.textContent.replace(/\s+/g, ' ').trim()) : []
}, needle)
/** 两份订阅条件是否相同：逐键比，数组比内容与顺序（服务端存的是规范形），不依赖键的书写顺序。 */
function sameFilter(actual, expected) {
  const keys = (o) => Object.keys(o ?? {}).sort()
  if (JSON.stringify(keys(actual)) !== JSON.stringify(keys(expected))) return false
  return keys(actual).every((k) => JSON.stringify(actual[k]) === JSON.stringify(expected[k]))
}
const safeParse = (text) => { try { return JSON.parse(text) ?? {} } catch { return {} } }
/** 订阅表单弹窗（class 带 sub-form-dialog）里的一组可观测点；弹窗没开返回 null。 */
const formState = () => page.evaluate(() => {
  const d = [...document.querySelectorAll('.el-dialog.sub-form-dialog')].find((x) => x.getClientRects().length && x.offsetWidth > 0)
  if (!d) return null
  const norm = (x) => (x || '').replace(/\s+/g, ' ').trim()
  const visible = (n) => n.getClientRects().length > 0 && getComputedStyle(n).visibility !== 'hidden'
  return {
    title: norm(d.querySelector('.el-dialog__title')?.textContent),
    name: d.querySelector('input[aria-label="名称"]')?.value ?? null,
    consumer: norm(d.querySelector('.readonly')?.textContent),                    // 编辑时：只读文字
    consumerSelects: [...d.querySelectorAll('input[aria-label="消费者"]')].filter(visible).length,   // 新建时：下拉
    picked: [...d.querySelectorAll('.picked')].filter(visible).map((p) => ({
      name: norm(p.querySelector('.picked-name')?.textContent), id: norm(p.querySelector('.picked-id')?.textContent) })),
    pickedCount: norm(d.querySelector('.scope-count')?.textContent),
    pickBtn: [...d.querySelectorAll('.scope-actions button')].map((b) => norm(b.textContent)),
    anyTags: [...d.querySelectorAll('.cond > .fc-tag')].filter(visible).map((n) => norm(n.textContent)),
    preview: norm(d.querySelector('.preview')?.textContent),
    hits: [...d.querySelectorAll('.hit-list .hit')].map((h) => ({
      name: norm(h.querySelector('.hit-name')?.textContent), id: norm(h.querySelector('.hit-id')?.textContent),
      tag: norm(h.querySelector('.fc-tag')?.textContent) })),
  }
})
/** 选择会话弹窗（class 带 chat-picker）里的一组可观测点；弹窗没开返回 null。 */
const pickerState = () => page.evaluate(() => {
  const d = [...document.querySelectorAll('.el-dialog.chat-picker')].find((x) => x.getClientRects().length && x.offsetWidth > 0)
  if (!d) return null
  const norm = (x) => (x || '').replace(/\s+/g, ' ').trim()
  return {
    title: norm(d.querySelector('.el-dialog__title')?.textContent),
    count: norm(d.querySelector('.picker-count')?.textContent),
    rows: [...d.querySelectorAll('.pick-row')].filter((r) => r.getClientRects().length).map((r) => ({
      name: norm(r.querySelector('.pick-name')?.textContent), id: norm(r.querySelector('.pick-id')?.textContent),
      tag: norm(r.querySelector('.fc-tag')?.textContent), checked: r.querySelector('input.pick-box').checked })),
    buttons: [...d.querySelectorAll('.el-dialog__footer button')].map((b) => norm(b.textContent)),
    foot: norm(d.querySelector('.picker-foot')?.textContent),
  }
})
/** 等订阅表单里的命中预览（role=status 那一行）出现某段文字：改完条件停手约 0.4 秒才重查，所以是等不是读。 */
const previewSays = (text, timeout = 10000) => until((want) => {
  const d = [...document.querySelectorAll('.el-dialog.sub-form-dialog')].find((x) => x.getClientRects().length)
  return Boolean(d) && (d.querySelector('.preview')?.textContent || '').includes(want)
}, text, timeout)
const pickerOpen = () => [...document.querySelectorAll('.el-dialog.chat-picker')].some((x) => x.getClientRects().length && x.offsetWidth > 0)

// ---- 订阅列表按 id 认行、表单里「名称」一项、WebSocket 回包的扣留与放行（第 4b 节的评审回归用）

/**
 * 列表里订阅 id 等于 id 的那一行（名称下面那行小字的 title 是「ID xxx」）：整行文字 + 条件标签 + 行内按钮文字。
 * 没有这一行返回 null。名称为空 / 重复时靠它认行，不靠名字。
 */
const subRowById = (id) => page.evaluate((id) => {
  const tr = [...document.querySelectorAll('.el-table__body tr')]
    .find((t) => t.getClientRects().length && t.querySelector(`[title="ID ${id}"]`))
  return tr ? {
    text: tr.textContent.replace(/\s+/g, ' ').trim(),
    tags: [...tr.querySelectorAll('.fc-tag')].map((n) => n.textContent.replace(/\s+/g, ' ').trim()),
    buttons: [...tr.querySelectorAll('button')].map((b) => b.textContent.trim()).filter(Boolean),
  } : null
}, id)
/** 列表里订阅 id 等于 id 的那一行的行内按钮（按钮文字全等）。 */
const clickSubRowButton = (id, label) => page.evaluate(({ id, label }) => {
  const tr = [...document.querySelectorAll('.el-table__body tr')]
    .find((t) => t.getClientRects().length && t.querySelector(`[title="ID ${id}"]`))
  const b = tr && [...tr.querySelectorAll('button')].find((x) => x.textContent.trim() === label)
  if (!b) return false
  b.click()
  return true
}, { id, label })
/**
 * 订阅表单里「名称」这一项：有没有必填标记（el-form-item 的 is-required）、输入框的值与占位符。
 * 新建时必填、编辑时选填（接口本来就允许无名订阅；编辑时留空 = 不起名）。弹窗没开 / 没有这一项返回 null。
 */
const nameItem = () => page.evaluate(() => {
  const d = [...document.querySelectorAll('.el-dialog.sub-form-dialog')].find((x) => x.getClientRects().length && x.offsetWidth > 0)
  const item = d && [...d.querySelectorAll('.el-form-item')].find((x) => (x.querySelector('.el-form-item__label')?.textContent || '').trim() === '名称')
  if (!item) return null
  const input = item.querySelector('input')
  return { required: item.classList.contains('is-required'), value: input?.value ?? null, placeholder: input?.placeholder ?? '' }
})
/** 选择会话弹窗里可见的行：用户名（名字就是用户名时取名字）、勾没勾、有没有高亮。 */
const pickRows = () => page.evaluate(() => [...document.querySelectorAll('.el-dialog.chat-picker .pick-row')]
  .filter((r) => r.getClientRects().length)
  .map((r) => ({
    user: (r.querySelector('.pick-id')?.textContent || '').trim() || (r.querySelector('.pick-name')?.textContent || '').trim(),
    on: r.classList.contains('is-on'), checked: r.querySelector('input.pick-box')?.checked ?? null,
  })))
/** 选择会话弹窗里「已选 N 个」那行字。 */
const pickCount = () => page.evaluate(() => (document.querySelector('.el-dialog.chat-picker .picker-count')?.textContent || '').trim())
/**
 * 扣住某一条 WebSocket 回包、之后再放行——只给「晚到的旧列表回包」那一项用，装在单独的标签页里（第 4b 节 e）。
 * 管理台的请求一条一帧（{ mid, type, data }），回执一帧一条、靠 reply_to 对上请求的 mid，页面用 onmessage 收。
 * 这里把 window.WebSocket 换成一个子类：构造时先挂一个 message 监听器——比页面的 onmessage 先注册、先触发——
 * reply_to 对得上要扣的那一条就 stopImmediatePropagation()（页面收不到），把这一帧存起来；测试放行时再派发一个同样的
 * MessageEvent 给同一条连接。要扣哪一条：上膛（armed = true）之后碰到的第一条 subscription.list 请求，记下它的 mid。
 * 顺带数「查会话名字」的请求（只带 chats 的 subscription.preview，见 useChatNames）：列表重取时名字一分钟内不该重查。
 * WebSocket 和 HTTP 两条路都数：首屏那会儿 WebSocket 会话往往还没建立，第一次取名走的是 HTTP 回退（POST /v1/push）——
 * 只数帧的话首屏那一次永远数不到（2026-12-15 第一次实跑就是这样假失败）。
 */
const WS_TRAP = () => {
  if (window.__wsTrap) return
  const Native = window.WebSocket
  const trap = { armed: false, target: '', held: [], socket: null, at: 0, lookups: 0 }
  window.__wsTrap = trap
  /** 名字查询的请求长这样：preview 的 filter 里只有 chats 一个键、且不为空（表单里的命中预览不带别的键时形状相同——那个标签页上不开表单）。 */
  const isLookup = (m) => {
    const f = m && m.type === 'subscription.preview' ? m.data?.filter : null
    return Boolean(f && Array.isArray(f.chats) && f.chats.length > 0 && Object.keys(f).length === 1)
  }
  const nativeFetch = window.fetch.bind(window)
  window.fetch = async (input, init) => {
    try {
      const url = typeof input === 'string' ? input : input?.url
      const body = typeof init?.body === 'string' ? init.body : null
      const messages = url && url.includes('/v1/push') && body ? JSON.parse(body)?.messages : null
      if (Array.isArray(messages)) for (const m of messages) if (isLookup(m)) trap.lookups++
    } catch { /* 不是 JSON 请求体 */ }
    return nativeFetch(input, init)
  }
  const send = Native.prototype.send
  Native.prototype.send = function (data) {
    try {
      const m = typeof data === 'string' ? JSON.parse(data) : null
      if (isLookup(m)) trap.lookups++
      if (trap.armed && !trap.target && m && m.type === 'subscription.list') { trap.target = m.mid; trap.armed = false }
    } catch { /* 不是 JSON 帧（二进制等） */ }
    return send.call(this, data)
  }
  window.WebSocket = class extends Native {
    constructor(...args) {
      super(...args)
      this.addEventListener('message', (ev) => {
        if (!trap.target || typeof ev.data !== 'string') return
        let hit = false
        try { hit = JSON.parse(ev.data)?.reply_to === trap.target } catch { hit = false }
        if (!hit) return
        trap.socket = this
        trap.at = Date.now()
        trap.held.push(ev.data)
        trap.target = ''
        ev.stopImmediatePropagation()
      })
    }
  }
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
  await page.type('input[aria-label="搜索微信号 / 账号 / 主机"]', ACC)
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
  const observedAccount = await push('account.get', { account: ACC })
  check(observedAccount.code === 0 && observedAccount.data?.online === true
    && observedAccount.data?.accepting_tasks === true && observedAccount.data?.task_mode === 'on'
    && observedAccount.data?.task_mode_observed === true && observedAccount.data?.last_task_poll_at,
  '账号运行态：空任务拉取即证明在线 + 可接单，旧客户端无过滤拉取观察为 ON')
  const heartbeat = await push('heartbeat.report', {
    account: ACC, hostname: `msge2e_host_${TS}`, client_version: 'ui-check', wechat_version: 'demo',
    db_size_bytes: 4096, db_ok: true, task_mode: 'hybrid', task_types: ['SEND_MESSAGE', 'PROBE'],
    heartbeat_interval_seconds: 15,
  }, `Bearer ${accessToken}`)
  check(heartbeat.code === 0, '账号运行态：可选的 db_ok / 任务模式 / 能力 / 心跳间隔可由心跳上报')
  await clickInDialog('令牌已签发', '确定')
  await sleep(500)
  await clickText('刷新')
  await until((account) => {
    const row = [...document.querySelectorAll('.el-table__body tr')]
      .find((tr) => tr.getClientRects().length && tr.textContent.includes(account))
    return row && row.textContent.includes('可接单') && row.textContent.includes('HYBRID')
      && row.textContent.includes('数据源正常')
  }, ACC)
  const runtimeRow = await rowInfo(ACC)
  check(runtimeRow !== null && runtimeRow.text.includes('可接单') && runtimeRow.text.includes('HYBRID')
    && runtimeRow.text.includes('数据源正常'), '账号页：在线 / 可接单 / HYBRID / 数据源正常同屏可见')
  check(await pickOption('.fc-filter-bar', '可接单'), '账号页：状态下拉选择「可接单」')
  await sleep(900)
  check((await rowInfo(ACC)) !== null, '账号页：可接单筛选由服务端返回当前账号')
  await pickOption('.fc-filter-bar', '全部状态')
  await sleep(700)
  check(await clickRowButton(ACC, '详情'), '账号页：打开账号运行详情')
  await until(() => [...document.querySelectorAll('.el-drawer')].some((d) => d.getClientRects().length
    && d.textContent.includes('最近任务拉取') && d.textContent.includes('最近领取任务')))
  check(await clickText('查看任务', '.el-drawer button'), '账号详情：「查看任务」跳转入口')
  await until(() => location.pathname.endsWith('/tasks')
    && new URLSearchParams(location.search).get('account')?.length > 0)
  await until((wxid) => [...document.querySelectorAll('.fc-filter-bar .fc-select')]
    .some((n) => n.getClientRects().length && n.textContent.includes(wxid)), WXID)
  const taskAccountFilter = await page.evaluate(() => document.querySelector('.fc-filter-bar .fc-select')?.textContent || '')
  check(taskAccountFilter.includes(WXID), '账号详情：任务页接收 account 深链并选中同一个微信号')
  await goto('/tokens')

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
    contacts: [{ username: CONTACT, nick_name: NICK, remark: REMARK, source: 'CONTACT' }],
    groups: [{ username: GROUP, display_name: GNAME, member_count: 2 }],
    group_members: [{ group_username: GROUP, member_username: CONTACT, nick_name: `成员${TS}` },
      { group_username: GROUP, member_username: ACC, is_owner: true }],
    labels: [], label_members: [], conversations: [{ username: CHAT, is_group: false, display_name: '会话 ui' }, { username: GROUP, is_group: true, display_name: GNAME },
      { username: CONTACT, is_group: false, display_name: NICK }],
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

  // ================================================================ 4. 订阅（v1.2.0：选会话 + 通配条件 + 命中预览，可以编辑）
  // 前置：名称目录（通讯录的昵称 / 备注、群名）在匹配器的快照里，调度器最多 30 秒刷一次。第 2 节刚上报的群名 / 备注
  // 要先进目录，表单里的「命中预览」才认得它们——用接口轮询到为止（1 秒一次，最多 50 秒）
  let directoryReady = false
  let lastProbe = '没查'
  for (let i = 0; i < 50 && !directoryReady; i++) {
    const probe = await push('subscription.preview', { filter: { groups: [{ name: GNAME }], contacts: [{ remark: REMARK }] } })
    lastProbe = `code=${probe.code} total=${probe.data?.total ?? '-'}`
    directoryReady = probe.code === 0 && Number(probe.data?.total) === 2
      && probe.data.list.some((c) => c.username === GROUP && c.matched_by === 'groups')
      && probe.data.list.some((c) => c.username === CONTACT && c.matched_by === 'contacts')
    if (!directoryReady) await sleep(1000)
  }
  check(directoryReady, `订阅：前置——名称目录已收进刚上报的群名与备注（按群名 / 备注预览各命中 1 个会话；最后一次接口回执 ${lastProbe}）`)

  await goto('/subscriptions')
  check(await clickText('新建订阅'), '订阅：「新建订阅」')
  await sleep(900)
  check((await dialogInfo('新建订阅')) !== null, '订阅：表单弹窗打开')
  // 名称必填：界面这边就拦下，不发请求
  m0 = await mark()
  await clickInDialog('新建订阅', '保存')
  const needName = await waitToast(m0, '请填写名称')
  check(needName !== null && (await dialogInfo('新建订阅')) !== null, `订阅：名称为空点「保存」被拦下（${needName ?? '无提示'}），弹窗不关`)
  const nameMark = await nameItem()
  check(nameMark?.required === true, '订阅：新建时「名称」一项有必填标记（编辑时才放开，见后面「无名订阅」那一段）')
  const previewAll = await previewSays('全部会话')
  const emptyState = await formState()
  check(previewAll && /当前共 \d+ 个会话/.test(emptyState?.preview ?? ''), `订阅：还没设范围时命中预览写「全部会话」与会话总数（${emptyState?.preview ?? '没读到'}）`)
  check(await pickOption('.el-dialog.sub-form-dialog', CONS), '订阅：消费者下拉里选中刚建的消费者')
  check(await typeByLabel('新建订阅', '名称', SUB), '订阅：填名称')

  // 选择会话：弹窗叠在表单上，按昵称搜到联系人（它的显示名是备注），勾上，确定
  check(await clickInDialog('新建订阅', '选择会话'), '订阅：点「选择会话」')
  check(await until(pickerOpen), '订阅：选择会话弹窗打开，叠在表单上面')
  check(await typeByLabel('选择会话', '搜索会话（ID / 名称 / 备注）', NICK), '订阅：在选择会话弹窗里按昵称搜索')
  const listed = await until((name) => [...document.querySelectorAll('.el-dialog.chat-picker .pick-row')].some((r) => r.getClientRects().length
    && (r.querySelector('.pick-name')?.textContent || '').trim() === name), REMARK)
  const pick0 = await pickerState()
  const contactRow = pick0?.rows.find((r) => r.name === REMARK)
  check(listed && contactRow?.id === CONTACT && contactRow?.tag === '单聊',
    `订阅：搜到这个联系人——显示的是备注「${REMARK}」和用户名，标着「单聊」（列表 ${pick0?.rows.length ?? 0} 行）`)
  check(await page.evaluate((name) => {
    const d = [...document.querySelectorAll('.el-dialog.chat-picker')].find((x) => x.getClientRects().length)
    const row = d && [...d.querySelectorAll('.pick-row')].find((r) => (r.querySelector('.pick-name')?.textContent || '').trim() === name)
    const box = row && row.querySelector('input.pick-box')
    if (!box || box.checked) return false
    box.click()
    return true
  }, REMARK), '订阅：勾选这个联系人')
  check(await until(() => [...document.querySelectorAll('.el-dialog.chat-picker')].some((x) => x.getClientRects().length
    && (x.querySelector('.picker-count')?.textContent || '').includes('已选 1 个')
    && [...x.querySelectorAll('.el-dialog__footer button')].some((b) => b.textContent.trim() === '确定（1）'))), '订阅：选择会话弹窗写「已选 1 个」，底栏按钮变成「确定（1）」')
  check(await clickInDialog('选择会话', '确定（1）') && await until(() => ![...document.querySelectorAll('.el-dialog.chat-picker')].some((x) => x.getClientRects().length && x.offsetWidth > 0)),
    '订阅：点「确定（1）」后选择会话弹窗关闭')
  const backInForm = await until((u) => [...document.querySelectorAll('.el-dialog.sub-form-dialog .picked-id')].some((n) => n.textContent.trim() === u), CONTACT)
  const picked1 = await formState()
  check(backInForm && picked1?.picked.length === 1 && picked1.picked[0].name === REMARK && picked1.picked[0].id === CONTACT
    && picked1.pickedCount === '已选 1 个' && picked1.pickBtn.includes('更换'),
    `订阅：回到表单——已选会话是一枚胶囊（${picked1?.picked.map((p) => `${p.name} / ${p.id}`).join('，') || '没有'}），写着「${picked1?.pickedCount ?? ''}」，按钮变成「更换」`)
  check(await previewSays('命中 1 个会话'), `订阅：命中预览——只选了这一个会话时「命中 1 个会话」（${(await formState())?.preview ?? ''}）`)

  // 指定群聊 / 指定联系人：一行一项条件，值是通配符
  check(await clickInDialog('新建订阅', '添加群聊条件'), '订阅：添加一行群聊条件')
  const anyBefore = (await formState())?.anyTags ?? []
  check(await typeByLabel('新建订阅', '群名（第 1 条群聊条件）', GPAT), `订阅：群名里填通配「${GPAT}」`)
  const anyAfter = (await formState())?.anyTags ?? []
  check(anyBefore.includes('任意群聊') && anyAfter.length === 0,
    `订阅：新加的一行先是「任意群聊」（${anyBefore.join('、') || '没有'}），填了群名后这个标记消失（${anyAfter.join('、') || '无'}）`)
  check(await previewSays('命中 2 个会话'), `订阅：命中预览——加上群名通配后「命中 2 个会话」（群 + 已选的联系人；${(await formState())?.preview ?? ''}）`)
  check(await clickInDialog('新建订阅', '添加联系人条件'), '订阅：添加一行联系人条件')
  check(await typeByLabel('新建订阅', '备注（第 1 条联系人条件）', RPAT), `订阅：联系人备注里填通配「${RPAT}」`)
  check(await page.evaluate(() => {
    const d = [...document.querySelectorAll('.el-dialog.sub-form-dialog')].find((x) => x.getClientRects().length)
    const summary = d && d.querySelector('.preview-list > summary')
    if (!summary) return false
    summary.click()
    return true
  }), '订阅：展开「查看命中的会话」')
  await sleep(400)
  const previewHits = (await formState())?.hits ?? []
  check(previewHits.length === 2 && previewHits.some((h) => h.id === GROUP && h.tag === '群聊条件')
    && previewHits.some((h) => h.id === CONTACT && ['已选', '联系人条件'].includes(h.tag)),
    `订阅：命中的正是那两个会话——群（${previewHits.find((h) => h.id === GROUP)?.tag || '不在列表里'}）与联系人（${previewHits.find((h) => h.id === CONTACT)?.tag || '不在列表里'}）`)

  // 创建
  m0 = await mark()
  await clickInDialog('新建订阅', '保存')
  check((await waitToast(m0, '订阅已创建')) !== null, '订阅：创建成功提示')
  check(await until((s) => [...document.querySelectorAll('.el-table__body tr')].some((t) => t.getClientRects().length && t.textContent.includes(s)), SUB), '订阅：列表里出现新订阅')
  await sleep(700)
  check((await dialogInfo('新建订阅')) === null, '订阅：保存后表单关闭')
  const subRow = await rowInfo(SUB)
  const tags0 = await rowTags(SUB)
  check(subRow !== null && subRow.text.includes('POLL 拉取'), '订阅：列表里这棵订阅是 POLL 拉取')
  check(tags0.includes(`群聊：群名 ${GPAT}`) && tags0.includes(`联系人：备注 ${RPAT}`),
    `订阅：条件列把群聊 / 联系人条件各写成一个标签（${tags0.join(' | ') || '没有标签'}）`)
  check(tags0.some((x) => x.startsWith('会话：') && x.includes(REMARK) && !x.includes(CONTACT)),
    `订阅：已选会话在条件列显示的是名字「${REMARK}」，不是用户名`)
  const subList = await push('subscription.list', { consumer_id: CONS_ID, page: 1, page_size: 50 })
  const subVo = (subList.data?.list ?? []).find((s) => s.name === SUB)
  const SUB_ID = String(subVo?.id ?? '')
  check(subVo !== undefined && sameFilter(safeParse(subVo?.filter), { chats: [CONTACT], groups: [{ name: GPAT }], contacts: [{ remark: RPAT }] }),
    `接口核对：保存的条件与表单一致——已选会话 + 群名通配 + 备注通配（${subVo?.filter ?? '没查到'}）`)
  check(subVo?.consumer_id === CONS_ID && subVo?.delivery_mode === 'POLL' && subVo?.enabled === 1 && subVo?.name === SUB,
    '接口核对：订阅归属该消费者、名称 / 模式 / 启用状态与表单一致')

  // 状态筛选（subscription.list 的 enabled 过滤：v1.2.0 之前这个参数在适配层被丢掉，带上等于没带）
  const rowGone = (name) => ![...document.querySelectorAll('.el-table__body tr')].some((t) => t.getClientRects().length && t.textContent.includes(name))
  const rowBack = (name) => [...document.querySelectorAll('.el-table__body tr')].some((t) => t.getClientRects().length && t.textContent.includes(name))
  const subsWith = async (enabled) => (await push('subscription.list', { consumer_id: CONS_ID, enabled, page: 1, page_size: 50 }))
    .data?.list?.some((s) => s.name === SUB) ?? null
  check(await clickText('停用', '.fc-filter-bar [role="radio"]', true), '订阅：状态筛选点「停用」')
  check(await until(rowGone, SUB), '订阅：「停用」下看不到启用中的这棵订阅')
  const offList = await subsWith(0)
  const onList = await subsWith(1)
  check(offList === false && onList === true,
    `接口核对：enabled 过滤真的生效（enabled=0 里${offList === false ? '没有' : '有'}它、enabled=1 里${onList === true ? '有' : '没有'}它）`)
  check(await clickText('启用', '.fc-filter-bar [role="radio"]', true) && await until(rowBack, SUB), '订阅：改点「启用」，这一行回来')
  check((await push('subscription.list', { consumer_id: CONS_ID, enabled: 2, page: 1, page_size: 50 })).code === 10102,
    '接口核对：enabled 不是 0 / 1 → 10102')
  check(await clickText('全部', '.fc-filter-bar [role="radio"]', true), '订阅：状态筛选点回「全部」')
  // 行内开关。上一行刚点完筛选（列表正在重取）就点它——列表的回执晚于开关的回执到，是竞态高发点：
  // 晚到的列表带着改动之前的旧状态，曾经把开关拨回去（接口已停用、界面还显示启用，再点一下发出去的还是「停用」）
  const switchState = () => page.evaluate((name) => {
    const tr = [...document.querySelectorAll('.el-table__body tr')]
      .find((t) => t.getClientRects().length && t.textContent.includes(name))
    return tr?.querySelector('.fc-switch')?.getAttribute('aria-checked') ?? '没有开关'
  }, SUB)
  check(await clickRowSwitch(SUB), '订阅：行内开关')
  m0 = await mark()
  check((await waitToast(m0, '订阅已更新')) !== null, '订阅：开关切换提示「订阅已更新」')
  const off = (await push('subscription.list', { consumer_id: CONS_ID, page: 1, page_size: 50 })).data?.list?.find((s) => s.name === SUB)
  check(off?.enabled === 0, '接口核对：订阅已停用（enabled=0）')
  // 开关回执之后连看 2 秒（列表就是在这前后回来的），开关得一直是「关」
  let stayed = true
  for (let i = 0; i < 8 && stayed; i++) {
    await sleep(250)
    stayed = (await switchState()) === 'false'
  }
  check(stayed, `接口核对：停用后界面开关一直是「关」，晚到的列表回执没把它拨回去（最后一次读到 aria-checked=${await switchState()}）`)
  check(await clickRowSwitch(SUB), '订阅：再点行内开关')
  // 这一下是一次 WebSocket 往返 + 服务端刷一次匹配器快照：等到接口看到 enabled=1 为止（最多 5 秒），别卡固定时长
  let on = null
  for (let i = 0; i < 10 && on?.enabled !== 1; i++) {
    await sleep(500)
    on = (await push('subscription.list', { consumer_id: CONS_ID, page: 1, page_size: 50 })).data?.list?.find((s) => s.name === SUB)
  }
  const switchOn = await switchState()
  check(on?.enabled === 1 && switchOn === 'true', `接口核对：订阅重新启用（接口 enabled=${on?.enabled ?? '?'}，界面开关 aria-checked=${switchOn}）`)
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

  // 编辑：消费者不可换，其余原值都在；改名称、去掉已选会话、换联系人条件
  check(await clickRowButton(SUB, '编辑'), '订阅：行内「编辑」')
  await sleep(900)
  // 已选会话的显示名是查了通讯录才有的：等胶囊上写出的是备注，再读表单
  const pillNamed = await until((n) => [...document.querySelectorAll('.el-dialog.sub-form-dialog .picked-name')].some((x) => x.textContent.trim() === n), REMARK)
  const edit0 = await formState()
  check(edit0?.title === '编辑订阅', `订阅：打开「${edit0?.title ?? '没打开'}」`)
  check(Boolean(edit0?.consumer.includes(CONS)) && Boolean(edit0?.consumer.includes(CONS_ID)) && edit0?.consumerSelects === 0,
    `订阅：编辑时消费者是只读文字（${edit0?.consumer ?? ''}），没有下拉`)
  check(edit0?.name === SUB, `订阅：名称输入框里是原来的名字（${edit0?.name ?? '没读到'}）`)
  check(pillNamed && edit0?.picked.length === 1 && edit0.picked[0].id === CONTACT && edit0.picked[0].name === REMARK,
    `订阅：已选会话那一枚胶囊还在（${edit0?.picked.map((p) => `${p.name} / ${p.id}`).join('，') || '没有'}）`)
  const editValues = await page.evaluate(() => {
    const d = [...document.querySelectorAll('.el-dialog.sub-form-dialog')].find((x) => x.getClientRects().length)
    const val = (label) => d?.querySelector(`input[aria-label="${label}"]`)?.value ?? null
    return { groupName: val('群名（第 1 条群聊条件）'), contactRemark: val('备注（第 1 条联系人条件）') }
  })
  check(editValues.groupName === GPAT && editValues.contactRemark === RPAT,
    `订阅：群聊 / 联系人两行条件的原值都在（群名「${editValues.groupName}」、备注「${editValues.contactRemark}」）`)
  const SUB2 = `${SUB}改`
  check(await typeByLabel('编辑订阅', '名称', SUB2), '订阅：编辑——改名称')
  const unpick = await inDialog('编辑订阅', 'button', 'aria-label', `移除会话 ${REMARK}`)
  if (unpick) await unpick.evaluate((b) => b.click())
  check(unpick !== null && await until(() => {
    const d = [...document.querySelectorAll('.el-dialog.sub-form-dialog')].find((x) => x.getClientRects().length)
    return Boolean(d) && d.querySelectorAll('.picked').length === 0
      && ![...d.querySelectorAll('.scope-actions button')].some((b) => b.textContent.trim() === '更换')
  }), '订阅：编辑——点胶囊上的「移除」去掉已选会话（按钮从「更换」变回「选择会话」）')
  check(await typeByLabel('编辑订阅', '备注（第 1 条联系人条件）', '不存在*'), '订阅：编辑——把联系人备注条件改成「不存在*」')
  m0 = await mark()
  await clickInDialog('编辑订阅', '保存')
  check((await waitToast(m0, '订阅已更新')) !== null, '订阅：编辑后保存提示「订阅已更新」')
  check(await until((s) => [...document.querySelectorAll('.el-table__body tr')].some((t) => t.getClientRects().length && t.textContent.includes(s)), SUB2), '订阅：列表里这棵订阅显示新名字')
  await sleep(700)
  check((await dialogInfo('编辑订阅')) === null, '订阅：保存后编辑弹窗关闭')
  const tags1 = await rowTags(SUB2)
  check(tags1.includes(`群聊：群名 ${GPAT}`) && tags1.includes('联系人：备注 不存在*') && !tags1.some((x) => x.startsWith('会话：')),
    `订阅：条件摘要跟着变了（${tags1.join(' | ') || '没有标签'}）`)
  const edited = ((await push('subscription.list', { consumer_id: CONS_ID, page: 1, page_size: 50 })).data?.list ?? []).find((s) => s.id === SUB_ID)
  check(edited !== undefined, '接口核对：编辑后还是原来那个订阅 id（原地改，不是删旧建新）')
  check(edited?.name === SUB2 && sameFilter(safeParse(edited?.filter), { groups: [{ name: GPAT }], contacts: [{ remark: '不存在*' }] }),
    `接口核对：名称与条件都是改后的（${edited?.filter ?? ''}；已选会话那一项没了）`)

  // 端到端：界面里建 / 改的条件真的决定投不投。再上报两条消息——一条进群、一条进联系人的单聊。
  // 群那条该入队（群名通配命中）；联系人那条不该入（编辑后已选会话被移走、新备注条件对不上）——改完立即生效，没等调度器
  const reportInto = (chat, localId, body, salt) => push('message.report', {
    account: ACC, batch_ref: `msge2e_ui${TS}_s${localId}`,
    chats: [{
      chat_username: chat,
      cursor: { shard: 'db/MSG0.db', max_local_id: localId, max_sort_seq: localId * 10 },
      messages: [{
        shard: 'db/MSG0.db', local_id: localId, sort_seq: localId * 10, create_time_raw: Math.floor(Date.now() / 1000),
        type_code: '1', type_name: '文本', sender_username: ACC, body,
        content_sha256: createHash('sha256').update(`ui-sub:${TS}:${salt}`).digest('hex'), is_revoked: false, attachments: [],
      }],
    }],
  }, `Bearer ${accessToken}`)
  const intoGroup = await reportInto(GROUP, 11, `ui-check 订阅命中 群 ${TS}`, 'g')
  const intoContact = await reportInto(CONTACT, 12, `ui-check 订阅命中 联系人 ${TS}`, 'c')
  check(intoGroup.code === 0 && intoContact.code === 0, `造数：再上报两条消息——一条进群、一条进联系人的单聊（${intoGroup.code} / ${intoContact.code}）`)
  const deliveries = async () => push('delivery.list', { subscription_id: SUB_ID, page: 1, page_size: 50 })
  let queued = 0
  for (let i = 0; i < 20 && queued < 1; i++) {
    queued = Number((await deliveries()).data?.total ?? 0)
    if (queued < 1) await sleep(500)
  }
  await sleep(2000)                                     // 联系人那条若要入队也早该入了：再确认一次总数
  const dlvAfter = await deliveries()
  check(queued >= 1 && Number(dlvAfter.data?.total) === 1,
    `订阅：端到端——群里的消息入了投递队列（界面里建的「群名 ${GPAT}」命中），联系人的消息没入（编辑后已选会话被移走、备注条件改了）；投递 ${dlvAfter.data?.total ?? '?'} 条，应为 1`)

  // 删除 + 二次确认
  check(await clickRowButton(SUB2, '删除'), '订阅：行内「删除」')
  await sleep(600)
  cf = await confirmInfo()
  check(cf !== null && cf.text.includes(SUB2), cf ? `订阅：删除先弹确认（${cf.text}）` : '订阅：删除先弹确认')
  await confirmClick('cancel')
  await sleep(800)
  check((await rowInfo(SUB2)) !== null, '订阅：确认框点「取消」订阅还在')
  await clickRowButton(SUB2, '删除')
  await sleep(600)
  m0 = await mark()
  await confirmClick('confirm')
  check((await waitToast(m0, '订阅已删除')) !== null, '订阅：确认后提示「订阅已删除」')
  check((await push('subscription.list', { consumer_id: CONS_ID, page: 1, page_size: 50 })).data?.list?.every((s) => s.name !== SUB2), '接口核对：订阅已删除')

  // ================================================================ 4b. 评审回归：列表摘要 / 无名订阅 / 数值缺省 / 选会话上限 / 晚到的旧回包
  // 造数、核对、清理都在这一节里，不动前面的流程。挂在本轮建的消费者下。
  // 105 个会话用本轮的一次性账号一次上报：选择会话的上限是 100，要超过它才验得了
  const PICK_KW = `uipick${TS}`                     // 这批会话的用户名里共有的片段：在「选择会话」里按它搜，就只剩这一批
  const pickChat = (i) => `msge2e_${PICK_KW}_c${String(i).padStart(3, '0')}`
  const pickContacts = Array.from({ length: 105 }, (_, i) => ({ username: pickChat(i + 1), nick_name: `选会话 ${i + 1}`, source: 'CONTACT' }))
  const pickSeed = await push('relation.report', {
    account: ACC, contacts: pickContacts, groups: [], group_members: [], labels: [], label_members: [],
    conversations: pickContacts.map((c) => ({ username: c.username, is_group: false, display_name: c.nick_name })),
  }, `Bearer ${accessToken}`)
  check(pickSeed.code === 0, `造数：一次上报 105 个会话（选择会话的上限是 100；${pickSeed.code} ${pickSeed.message ?? ''}）`)
  // S1：没有名称、选了 4 个会话（摘要点名 3 个，其余并成「等 1 个」）。S2：「可见性租约」300 秒（编辑时清空应回到缺省 60）
  const s1 = await push('subscription.create', { consumer_id: CONS_ID, delivery_mode: 'POLL', filter: { chats: [pickChat(1), pickChat(2), pickChat(3), pickChat(4)] } })
  const S1_ID = String(s1.data?.subscription?.id ?? '')
  if (S1_ID) FIX_SUBS.push(S1_ID)
  const SUB_LEASE = `msge2e_sublease${TS}`
  const s2 = await push('subscription.create', { consumer_id: CONS_ID, name: SUB_LEASE, delivery_mode: 'POLL', filter: { chats: [pickChat(5)] }, visible_seconds: 300 })
  const S2_ID = String(s2.data?.subscription?.id ?? '')
  if (S2_ID) FIX_SUBS.push(S2_ID)
  check(s1.code === 0 && s2.code === 0 && Boolean(S1_ID) && Boolean(S2_ID),
    `造数：经接口建两棵订阅——一棵没有名称、选了 4 个会话；一棵「可见性租约」300 秒（${s1.code} / ${s2.code}）`)
  /** 这个消费者名下、id 对得上的那棵订阅（查不到是空对象）。 */
  const subById = async (id) => ((await push('subscription.list', { consumer_id: CONS_ID, page: 1, page_size: 100 })).data?.list ?? [])
    .find((s) => String(s.id) === String(id)) ?? {}

  // ---- a. 列表摘要里的「等 N 个」要带着数字（vue-i18n 取文案时不带参数，取出来是「等  个」）
  await goto('/subscriptions')
  const MORE_TAIL = '（等 1 个）'
  const moreWait = await until(({ id, tail }) => {
    const tr = [...document.querySelectorAll('.el-table__body tr')]
      .find((t) => t.getClientRects().length && t.querySelector(`[title="ID ${id}"]`))
    return Boolean(tr) && [...tr.querySelectorAll('.fc-tag')].some((n) => n.textContent.trim().endsWith(tail))
  }, { id: S1_ID, tail: MORE_TAIL })
  const row1 = await subRowById(S1_ID)
  const chatsTag = row1?.tags.find((x) => x.startsWith('会话：')) ?? ''
  check(row1 !== null && row1.text.includes('未命名订阅'),
    `订阅（无名订阅）：列表里名称一栏写「未命名订阅」（${row1?.text.slice(0, 48) ?? '没找到这一行'}）`)
  check(moreWait && chatsTag.endsWith(MORE_TAIL) && chatsTag.slice('会话：'.length, -MORE_TAIL.length).split('、').length === 3
    && !row1?.tags.some((x) => /等\s+个/.test(x)),
    `订阅（「等 N 个」）：选了 4 个会话的摘要点名 3 个、其余写成「等 1 个」，数字在（${chatsTag || '没有会话标签'}）`)

  // ---- b. 编辑没有名称的订阅：名称不是必填（新建时仍然必填，上面「被拦下」那条管着）
  check(await clickSubRowButton(S1_ID, '编辑'), '订阅（无名订阅）：行内「编辑」')
  await sleep(900)
  const nameEdit = await nameItem()
  check((await formState())?.title === '编辑订阅' && nameEdit !== null && nameEdit.required === false && nameEdit.value === ''
    && nameEdit.placeholder.includes('留空'),
    `订阅（无名订阅）：编辑时「名称」一项没有必填标记、输入框是空的，占位符写着「${nameEdit?.placeholder ?? '没读到这一项'}」`)
  check(await clickInDialog('编辑订阅', '添加群聊条件') && await typeByLabel('编辑订阅', '群名（第 1 条群聊条件）', '不存在*'),
    '订阅（无名订阅）：编辑——加一行群聊条件')
  m0 = await mark()
  await clickInDialog('编辑订阅', '保存')
  const saved1 = await waitToast(m0, '订阅已更新')
  check(saved1 !== null && await until(() => ![...document.querySelectorAll('.el-dialog.sub-form-dialog')].some((x) => x.getClientRects().length && x.offsetWidth > 0)),
    `订阅（无名订阅）：名称留空也能保存——提示「${saved1 ?? '没有提示'}」，弹窗关闭`)
  const s1After = await subById(S1_ID)
  const f1 = safeParse(s1After?.filter)
  check(!s1After?.name && f1.groups?.[0]?.name === '不存在*' && f1.chats?.length === 4,
    `接口核对：名称仍为空（${JSON.stringify(s1After?.name ?? '没查到')}），条件 = 原来的 4 个会话 + 新加的群聊条件（${s1After?.filter ?? ''}）`)

  // ---- c. 编辑时把数值框清空 = 恢复缺省值（库里不是缺省值的，要显式把缺省值发回去）
  const leaseBefore = String((await subById(S2_ID)).visible_seconds)
  check(leaseBefore === '300', `接口核对：改之前「可见性租约」是 300 秒（${leaseBefore}）`)
  const leaseInput = () => page.evaluate(() => {
    const d = [...document.querySelectorAll('.el-dialog.sub-form-dialog')].find((x) => x.getClientRects().length && x.offsetWidth > 0)
    const input = d?.querySelector('input[aria-label="可见性租约（秒）"]')
    return input ? { value: input.value, placeholder: input.placeholder } : null
  })
  check(await clickSubRowButton(S2_ID, '编辑'), '订阅（数值缺省）：行内「编辑」')
  await sleep(900)
  const lease0 = await leaseInput()
  check(lease0?.value === '300', `订阅（数值缺省）：编辑表单里「可见性租约（秒）」填着 300（读到「${lease0?.value ?? '没有这一格'}」）`)
  check(await typeByLabel('编辑订阅', '可见性租约（秒）', ''), '订阅（数值缺省）：把这一格清空')
  const lease1 = await leaseInput()
  check(lease1?.value === '' && lease1.placeholder === '60',
    `订阅（数值缺省）：清空后输入框是空的，占位符写的是缺省值 60（${JSON.stringify(lease1)}）`)
  m0 = await mark()
  await clickInDialog('编辑订阅', '保存')
  const saved2 = await waitToast(m0, '订阅已更新')
  check(saved2 !== null, `订阅（数值缺省）：清空后保存成功（${saved2 ?? '没有提示'}）`)
  const leaseAfter = String((await subById(S2_ID)).visible_seconds)
  check(leaseAfter === '60', `接口核对：清空 = 恢复缺省值，可见性租约是 60 秒（${leaseAfter}）`)

  // ---- d. 选择会话到上限（100）：再点没勾的行，复选框不能显示成勾上了
  const totalSubs = async () => Number((await push('subscription.list', { consumer_id: CONS_ID, page: 1, page_size: 100 })).data?.total ?? -1)
  const subsBefore = await totalSubs()
  check(await clickText('新建订阅') && await sleep(900).then(() => clickInDialog('新建订阅', '选择会话')) && await until(pickerOpen),
    '订阅（选会话上限）：再开一次「新建订阅」→「选择会话」')
  // 搜索是停手 300ms 才发的；弹窗刚打开时装的是不带关键字的第一页，可能本来就是这批会话——光看「50 行都对得上」
  // 分不出搜索回来没有，后面的步骤就抢跑了。先挂一个观察器记下「加载中」出现过又消失，再打字
  const watchLoad = () => page.evaluate(() => {
    const d = document.querySelector('.el-dialog.chat-picker')
    if (!d || d.querySelector('.picker-foot[role="status"]') || d.querySelectorAll('.pick-row').length === 0) return false   // 打开时那一次还没回来
    const s = { sawLoading: false, loading: false }
    window.__pickLoad = s
    new MutationObserver(() => { s.loading = Boolean(d.querySelector('.picker-foot[role="status"]')); if (s.loading) s.sawLoading = true })
      .observe(d, { childList: true, subtree: true })
    return true
  })
  let watching = false
  for (let i = 0; i < 20 && !watching; i++) { watching = await watchLoad(); if (!watching) await sleep(300) }
  check(watching && await typeByLabel('选择会话', '搜索会话（ID / 名称 / 备注）', PICK_KW), `订阅（选会话上限）：搜这批会话（「${PICK_KW}」）`)
  const first50 = await until((kw) => {
    const d = document.querySelector('.el-dialog.chat-picker')
    const rows = d ? [...d.querySelectorAll('.pick-row')].filter((r) => r.getClientRects().length) : []
    const s = window.__pickLoad
    return Boolean(s && s.sawLoading && !s.loading) && rows.length === 50 && rows.every((r) => r.textContent.includes(kw))
  }, PICK_KW, 20000) && (await pickRows()).every((r) => r.user.includes(PICK_KW))
  check(first50, `订阅（选会话上限）：搜索回来，第一页 50 行都是这批会话（${(await pickRows()).length} 行）`)
  check(await clickInDialog('选择会话', '选中当前列表') && await until(() => (document.querySelector('.el-dialog.chat-picker .picker-count')?.textContent || '').includes('已选 50 个')),
    `订阅（选会话上限）：「选中当前列表」→「${await pickCount()}」`)
  check(await clickInDialog('选择会话', '加载更多') && await until(() => [...document.querySelectorAll('.el-dialog.chat-picker .pick-row')].filter((r) => r.getClientRects().length).length === 100, null, 15000),
    '订阅（选会话上限）：「加载更多」→ 列出 100 行')
  check(await clickInDialog('选择会话', '选中当前列表') && await until(() => (document.querySelector('.el-dialog.chat-picker .picker-count')?.textContent || '').includes('已选 100 个')),
    `订阅（选会话上限）：再「选中当前列表」→「${await pickCount()}」（到上限）`)
  check(await clickInDialog('选择会话', '加载更多') && await until(() => (document.querySelector('.el-dialog.chat-picker .picker-foot')?.textContent || '').includes('没有更多'), null, 15000),
    '订阅（选会话上限）：再「加载更多」→ 写着「没有更多会话了」')
  const all105 = await pickRows()
  check(all105.length === 105 && new Set(all105.map((r) => r.user)).size === 105,
    `订阅（选会话上限）：一共列出 ${all105.length} 行，用户名没有重复（「加载更多」追加时按用户名去重；${new Set(all105.map((r) => r.user)).size} 个不同的）`)
  m0 = await mark()
  const limitClick = await page.evaluate(() => {
    const row = [...document.querySelectorAll('.el-dialog.chat-picker .pick-row')].find((r) => r.getClientRects().length && !r.classList.contains('is-on'))
    const box = row && row.querySelector('input.pick-box')
    if (!box) return null
    box.click()
    return { checked: box.checked, on: row.classList.contains('is-on') }
  })
  await sleep(500)
  const limitState = await page.evaluate(() => {
    const rows = [...document.querySelectorAll('.el-dialog.chat-picker .pick-row')].filter((r) => r.getClientRects().length)
    const off = rows.filter((r) => !r.classList.contains('is-on'))
    return {
      off: off.length, offChecked: off.filter((r) => r.querySelector('input.pick-box')?.checked).length,
      onChecked: rows.filter((r) => r.classList.contains('is-on') && r.querySelector('input.pick-box')?.checked).length,
      count: (document.querySelector('.el-dialog.chat-picker .picker-count')?.textContent || '').trim(),
    }
  })
  check(limitClick !== null && limitClick.checked === false && limitClick.on === false && limitState.off > 0 && limitState.offChecked === 0
    && limitState.onChecked === 100 && limitState.count === '已选 100 个',
    `订阅（选会话上限）：到上限后点没勾的行——复选框没勾上（点完立刻读到 checked=${limitClick?.checked}）、行没高亮，还是「${limitState.count}」`
    + `（没勾的 ${limitState.off} 行里勾上的 ${limitState.offChecked} 个，高亮且勾上的 ${limitState.onChecked} 行）`)
  check((await waitToast(m0, '最多选 100 个会话')) !== null, '订阅（选会话上限）：提示「最多选 100 个会话」')
  check(await clickInDialog('选择会话', '取消') && await until(() => !document.querySelector('.el-dialog.chat-picker')?.getClientRects().length)
    && await clickInDialog('新建订阅', '取消')
    && await until(() => ![...document.querySelectorAll('.el-dialog.sub-form-dialog')].some((x) => x.getClientRects().length && x.offsetWidth > 0)),
    '订阅（选会话上限）：点「取消」不保存，两个弹窗关掉')
  check((await totalSubs()) === subsBefore, `接口核对：没建出新的订阅（这个消费者名下还是 ${await totalSubs()} 棵）`)

  // ---- e. 晚到的旧列表回包：两次列表请求交叠时先发的那一份后到，不能盖掉后发的那一份（行、开关状态都以后发的为准）。
  //      不靠抢时间：在单独的标签页里把 WebSocket 包一层（WS_TRAP），扣住先发的那份回包，等后发的两份都装上了再放行。
  //      顺序：点「启用」（这一份被扣住）→ 趁旧回包没到、这一行还在，点行内开关停用 S1（开关触发的重取照常生效，「启用」下这一行消失）
  //      → 点「全部」→ 放行。被扣的那份里 S1 还是「启用」、没有事先停用的 S2；放行后界面必须还是「全部」的样子、S1 的开关还是「关」
  {
    const offRes = await push('subscription.update', { subscription_id: S2_ID, enabled: 0 })
    check(offRes.code === 0 && String((await subById(S2_ID)).enabled) === '0',
      '订阅（旧回包）：先把「租约」那棵停用——它不在「启用」的列表里、在「全部」里，拿它认出装上来的是哪一份')
    const p2 = await browser.newPage()                // 单独的标签页：扣包的钩子只装在它身上，不影响主流程那个页面
    await p2.setViewport({ width: 1440, height: 900 })
    p2.on('pageerror', (e) => pageErrors.push(`旧回包 ${String(e).slice(0, 200)}`))
    p2.on('response', (r) => { if (r.status() >= 400) badResponses.push(`${r.status()} ${new URL(r.url()).pathname}`) })
    p2.on('dialog', (d) => d.dismiss().catch(() => {}))
    await p2.evaluateOnNewDocument(WS_TRAP)
    const row2 = (id) => p2.evaluate((id) => {
      const tr = [...document.querySelectorAll('.el-table__body tr')]
        .find((t) => t.getClientRects().length && t.querySelector(`[title="ID ${id}"]`))
      return tr ? { switchOn: tr.querySelector('.fc-switch')?.getAttribute('aria-checked') ?? '没有开关' } : null
    }, id)
    const wait2 = (fn, arg, timeout = 10000) => p2.waitForFunction(fn, { timeout }, arg).then(() => true).catch(() => false)
    /** 等到 id 那一行「在 / 不在」与 present 一致。 */
    const waitRow = (id, present) => wait2(({ id, present }) => {
      const has = [...document.querySelectorAll('.el-table__body tr')]
        .some((t) => t.getClientRects().length && t.querySelector(`[title="ID ${id}"]`))
      return has === present
    }, { id, present })
    const clickRadio2 = (label) => p2.evaluate((label) => {
      const b = [...document.querySelectorAll('.fc-filter-bar [role="radio"]')]
        .find((n) => n.getClientRects().length && n.textContent.replace(/\s+/g, ' ').trim() === label)
      if (!b) return false
      b.click()
      return true
    }, label)
    const clickSwitch2 = (id) => p2.evaluate((id) => {
      const tr = [...document.querySelectorAll('.el-table__body tr')]
        .find((t) => t.getClientRects().length && t.querySelector(`[title="ID ${id}"]`))
      const s = tr && tr.querySelector('.fc-switch')
      if (!s) return false
      s.click()
      return true
    }, id)
    try {
      await p2.goto(`${UI}/admin/subscriptions?token=${TOKEN}`, { waitUntil: 'domcontentloaded', timeout: 30000 })
      await p2.waitForFunction(() => document.querySelector('.live-badge')?.textContent.includes('实时'), { timeout: 20000 }).catch(() => {})
      await sleep(1800)
      const ready = await waitRow(S1_ID, true) && await waitRow(S2_ID, true)
        && await p2.evaluate(() => Boolean(window.__wsTrap) && typeof window.WebSocket === 'function')
      check(ready, '订阅（旧回包）：另开一个标签页进订阅列表，两棵都在，扣包的钩子装上了')
      // 第一次装列表时查过一轮会话名字（新标签页，缓存是空的）；下面列表还要重取好几次，名字一分钟内不该再查
      const lookups0 = await p2.evaluate(() => window.__wsTrap.lookups)
      await p2.evaluate(() => { window.__wsTrap.armed = true })
      const pickedA = await clickRadio2('启用')
      const heldA = await wait2(() => window.__wsTrap.held.length === 1, null, 10000)
      check(pickedA && heldA, '订阅（旧回包）：点「启用」发出的那一次列表请求，回包被扣住了（页面还没收到）')
      const pickedSw = await clickSwitch2(S1_ID)
      const goneB = await waitRow(S1_ID, false)
      check(pickedSw && goneB, '订阅（旧回包）：趁旧回包没到，点行内开关停用它——开关自己触发的重取照常生效，「启用」下这一行不见了')
      await clickRadio2('全部')
      const backC = await waitRow(S1_ID, true) && await waitRow(S2_ID, true)
      const afterC = await row2(S1_ID)
      check(backC && afterC?.switchOn === 'false', `订阅（旧回包）：改点「全部」——两行都回来，开关是「关」（aria-checked=${afterC?.switchOn ?? '没有这一行'}）`)
      const released = await p2.evaluate((ids) => {
        const t = window.__wsTrap
        const frames = t.held.splice(0)
        let stale = null
        for (const data of frames) {
          try {                                        // 被扣的那份到底是什么：S1 在里面且还是「启用」、没有已停用的那棵——说明它确实是改动之前的旧状态
            const list = JSON.parse(data)?.data?.list ?? []
            const hit = list.find((s) => String(s.id) === ids.s1)
            stale = { s1On: hit !== undefined && Number(hit.enabled) === 1, hasS2: list.some((s) => String(s.id) === ids.s2), rows: list.length }
          } catch { /* 不是 JSON 帧 */ }
          t.socket?.dispatchEvent(new MessageEvent('message', { data }))
        }
        return { n: frames.length, heldMs: t.at ? Date.now() - t.at : null, stale }
      }, { s1: S1_ID, s2: S2_ID })
      await sleep(800)
      check(released.n === 1 && released.heldMs !== null && released.heldMs < 25000 && released.stale?.s1On === true && released.stale?.hasS2 === false,
        `订阅（旧回包）：放行旧回包——扣了 ${released.heldMs ?? '?'} ms，那份里 S1 还是「启用」、没有已停用的那棵`
        + `（${released.stale ? `${released.stale.rows} 行` : '没读到内容'}；页面等一条回执的上限是 30 秒，扣久了它会被超时丢掉，后面两条就成了空验）`)
      const afterS2 = await row2(S2_ID)
      check(released.n === 1 && afterS2 !== null,
        `订阅（旧回包）：列表以后发的请求为准——旧回包放行后，「全部」里那棵已停用的还在（${afterS2 ? '在' : '被旧回包挤掉了'}）`)
      const afterS1 = await row2(S1_ID)
      check(released.n === 1 && afterS1 !== null && afterS1.switchOn === 'false',
        `订阅（旧回包）：开关状态以后发的请求为准——旧回包里它是「启用」，放行后开关仍是「关」（aria-checked=${afterS1?.switchOn ?? '没有这一行'}）`)
      const lookups1 = await p2.evaluate(() => window.__wsTrap.lookups)
      check(heldA && lookups0 >= 1 && lookups1 === lookups0,
        `订阅（名字缓存）：列表又装了两遍（开关触发的重取、「全部」的重取），查会话名字的请求一次都没再发`
        + `（第一次装列表时 ${lookups0} 次，之后 ${lookups1 - lookups0} 次；同一个会话的名字 60 秒内不重查，在途的合并）`)
    } catch (e) {
      // 这一段是新写的、步骤最多：它出错了只报自己一条，别让后面第 5–9 节跟着不跑
      check(false, `订阅（旧回包）：这一项中途出错——${String(e).slice(0, 200)}`)
    } finally {
      await p2.evaluate(() => {                        // 不管走到哪一步：没放行的帧放掉、下膛，再关标签页
        const t = window.__wsTrap
        if (!t) return
        t.armed = false
        t.target = ''
        for (const data of t.held.splice(0)) t.socket?.dispatchEvent(new MessageEvent('message', { data }))
      }).catch(() => {})
      await p2.close().catch(() => {})
    }
  }

  // ---- 清理这一节建的两棵订阅（消费者、账号留给结尾统一清）
  const gone = await Promise.all(FIX_SUBS.map((id) => push('subscription.delete', { subscription_id: id })))
  check(gone.length === 2 && gone.every((r) => r.code === 0), `清理：删掉这一节建的两棵订阅（${gone.map((r) => r.code).join(' / ')}）`)
  FIX_SUBS.length = 0

  // ================================================================ 4c. 订阅记录页（v1.2.1，类 MQ 的队列管理）
  // 先验「删除订阅级联清队」：4 节删掉的订阅，没投的行已被整队置为「已跳过」（留痕 subscription deleted）。
  // 然后另造一棵订阅跑完整流程：行上跳过（取消 / 确认）→ 点卡片筛选 → 重投 → 抽屉里清队（同一棵订阅）。
  // 页面卡片仍是全库口径；接口核对只取本测试订阅，真实 helper 并发入队不会污染基线。
  // 注意：waitForFunction 会把回调序列化到页面里执行，回调里只准用 arg 传进去的变量（闭包变量是 ReferenceError）。
  const REC_BODY = `ui-check 记录页命中 ${TS}`
  const totals = (r) => r.data?.totals ?? {}
  const goneRow = ((await push('delivery.list', { subscription_id: SUB_ID, page: 1, page_size: 50 })).data?.list ?? [])
    .find((d) => d.status === 'SKIPPED')
  check(goneRow !== undefined && goneRow.error === 'subscription deleted',
    `订阅记录：删订阅时未投的行级联置为「已跳过」（${goneRow ? `error=${goneRow.error}` : '没有 SKIPPED 行'}）`)
  // 造记录页专用的订阅 + 一条命中消息（本地 id 13 接在 4 节那条 11 之后；sha256 盐 'q' 保证内容唯一）
  const REC_SUB = `${SUB}录`
  const recSub = await push('subscription.create', { consumer_id: CONS_ID, name: REC_SUB, delivery_mode: 'POLL', filter: { chats: [GROUP] } })
  const REC_SUB_ID = String(recSub.data?.subscription?.id ?? '')
  check(recSub.code === 0 && Boolean(REC_SUB_ID), `造数：记录页专用订阅（${recSub.code}）`)
  if (REC_SUB_ID) FIX_SUBS.push(REC_SUB_ID)
  check((await reportInto(GROUP, 13, REC_BODY, 'q')).code === 0, '造数：给记录页订阅上报一条命中消息')
  let recEnqueued = 0
  for (let i = 0; i < 20 && recEnqueued < 1; i++) {
    recEnqueued = Number(((await push('delivery.list', { subscription_id: REC_SUB_ID, page: 1, page_size: 50 })).data?.total ?? 0))
    if (recEnqueued < 1) await sleep(500)
  }
  check(recEnqueued >= 1, '接口核对：记录页订阅的那条已入队')
  await sleep(1200)                                  // 触发钩子这一批把所有订阅处理完再取基线
  const t0 = totals(await push('delivery.stats', { subscription_id: REC_SUB_ID }))
  await goto('/records')
  check(await until(() => document.querySelectorAll('.stat-card').length >= 5),
    '订阅记录：五张积压概览卡（待投递 / 投递中 / 已投递 / 死信 / 已跳过）都在')
  check(await until(({ name, cons, body }) => {
    const tr = [...document.querySelectorAll('.el-table__body tr')]
      .find((t) => t.getClientRects().length && t.textContent.includes(name))
    return Boolean(tr) && tr.textContent.includes(cons) && tr.textContent.includes(body)
  }, { name: REC_SUB, cons: CONS, body: REC_BODY }),
    '订阅记录：待投递那行显示订阅名 / 消费者名（就地回填）与消息正文')
  let recRow = await rowInfo(REC_SUB)
  check(recRow !== null && recRow.text.includes('待投递'), '订阅记录：该行状态是「待投递」，行内操作只有「跳过」')
  // 跳过：先取消，再确认
  check(await clickRowButton(REC_SUB, '跳过'), '订阅记录：行内「跳过」')
  await sleep(600)
  cf = await confirmInfo()
  check(cf !== null && cf.text.includes('不再投递'), cf ? `订阅记录：跳过先弹确认（${cf.text.slice(0, 40)}…）` : '订阅记录：跳过先弹确认')
  await confirmClick('cancel')
  await sleep(600)
  check((await rowInfo(REC_SUB))?.text.includes('待投递') ?? false, '订阅记录：确认框点「取消」队列不动')
  const tCancel = totals(await push('delivery.stats', { subscription_id: REC_SUB_ID }))
  check(Number(tCancel.pending) === Number(t0.pending) && Number(tCancel.skipped) === Number(t0.skipped),
    `接口核对：取消后队列没动（待投递 ${tCancel.pending} = 基线 ${t0.pending}）`)
  await clickRowButton(REC_SUB, '跳过')
  await sleep(600)
  m0 = await mark()
  await confirmClick('confirm')
  check((await waitToast(m0, '已跳过')) !== null, '订阅记录：确认后提示「已跳过」')
  check(await until(({ name }) => {
    const tr = [...document.querySelectorAll('.el-table__body tr')]
      .find((t) => t.getClientRects().length && t.textContent.includes(name))
    return tr && tr.textContent.includes('已跳过')
  }, { name: REC_SUB }), '订阅记录：行状态变成「已跳过」（实时刷新）')
  const tSkip = totals(await push('delivery.stats', { subscription_id: REC_SUB_ID }))
  check(Number(tSkip.pending) === Number(t0.pending) - 1 && Number(tSkip.skipped) === Number(t0.skipped) + 1,
    `接口核对：跳过后待投递 -1、已跳过 +1（${tSkip.pending}/${tSkip.skipped}，基线 ${t0.pending}/${t0.skipped}）`)
  // 重投（重订阅）：点「已跳过」那张卡把列表筛过去，再行内重投
  check(await clickText('已跳过', '.stat-card'), '订阅记录：点「已跳过」概览卡 = 把列表筛到这一档')
  await sleep(700)
  check(await clickRowButton(REC_SUB, '重投'), '订阅记录：已跳过的行有「重投」')
  await sleep(600)
  cf = await confirmInfo()
  check(cf !== null && cf.text.includes('再收到一次'), cf ? `订阅记录：重投先弹确认（${cf.text.slice(0, 30)}…）` : '订阅记录：重投先弹确认')
  m0 = await mark()
  await confirmClick('confirm')
  check((await waitToast(m0, '已重新入队')) !== null, '订阅记录：确认后提示「已重新入队」')
  let requeued = false
  for (let i = 0; i < 20 && !requeued; i++) {
    requeued = (((await push('delivery.list', { subscription_id: REC_SUB_ID, page: 1, page_size: 50 })).data?.list ?? [])
      .some((d) => d.status === 'PENDING'))
    if (!requeued) await sleep(500)
  }
  check(requeued, '接口核对：重投后回到 PENDING')
  // 清队走订阅页的投递抽屉：同一棵订阅，行此刻回 PENDING、恰好 1 条
  // （清队的确认弹窗与 toast 都按「这棵订阅的待投递」口径，恰好 1 条才能断言「已跳过 1 条待投递」）
  const tClear = totals(await push('delivery.stats', { subscription_id: REC_SUB_ID }))
  await goto('/subscriptions')
  check(await clickRowButton(REC_SUB, '投递'), '订阅：行内「投递」（清队入口在投递抽屉里）')
  await sleep(900)
  check(await clickText('跳过全部待投递'), '订阅：抽屉里有「跳过全部待投递」')
  await sleep(600)
  cf = await confirmInfo()
  check(cf !== null && cf.text.includes('原消息不受影响'), cf ? `订阅：清队先弹确认（${cf.text.slice(0, 36)}…）` : '订阅：清队先弹确认')
  m0 = await mark()
  await confirmClick('confirm')
  check((await waitToast(m0, '已跳过 1 条待投递')) !== null, '订阅：确认后提示「已跳过 1 条待投递」')
  const tDone = totals(await push('delivery.stats', { subscription_id: REC_SUB_ID }))
  check(Number(tDone.pending) === Number(tClear.pending) - 1 && Number(tDone.skipped) === Number(tClear.skipped) + 1,
    `接口核对：清队后待投递 -1、已跳过 +1（${tDone.pending}/${tDone.skipped}，基线 ${tClear.pending}/${tClear.skipped}；清队不发逐行事件，以接口为准）`)
  await sleep(600)
  await page.keyboard.press('Escape')
  await sleep(400)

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
  check(filterText.includes('全部微信号'), `聊天：账号筛选停在「全部微信号」（${filterText.trim()}）`)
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
  await page.type('input[aria-label="搜索"]', TASK_ID)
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
  await page.type('input[aria-label="搜索 用户名 / 别名 / 昵称 / 备注"]', NICK)
  await until((n) => [...document.querySelectorAll('.el-table__body tr')].some((t) => t.getClientRects().length && t.textContent.includes(n)), NICK)
  const contactRows = await page.evaluate(() => [...document.querySelectorAll('.el-table__body tr')].filter((t) => t.getClientRects().length).length)
  check(contactRows === 1 && (await rowInfo(CONTACT)) !== null, `通讯录：按昵称「${NICK}」搜，全通讯录范围命中 1 行（${contactRows} 行）`)
  const kw = await push('contact.list', { keyword: NICK, page: 1, page_size: 20 })
  check(Number(kw.data?.total) === 1 && kw.data?.list?.[0]?.username === CONTACT, '接口核对：contact.list keyword 模糊匹配（用户名 / 别名 / 昵称 / 备注）')
  const kwBad = await push('contact.list', { keyword: 'x'.repeat(65) })
  check(kwBad.code === 10102, `接口核对：keyword 超过 64 字符 → 10102（${kwBad.code}）`)
  await page.evaluate(() => {
    const el = [...document.querySelectorAll('input[aria-label="搜索 用户名 / 别名 / 昵称 / 备注"]')].find((n) => n.getClientRects().length)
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
  await page.type('input[aria-label="搜索消息内容（回车）"]', `全文检索 ${TS}`)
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
  await page.type('input[aria-label="搜索微信号 / 账号 / 主机"]', ACC)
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
  ...FIX_SUBS.map((id) => push('subscription.delete', { subscription_id: id })),     // 第 4b 节的订阅：走到那一节自己的清理之前就出错了才会剩下
  push('account.delete', { account: ACC }),
  push('consumer.delete', { consumer_id: (await push('consumer.list', { page: 1, page_size: 100 })).data?.list?.find((c) => c.name === CONS)?.id }),
])
console.log(`清理：删除临时账号 / 消费者${FIX_SUBS.length ? `、第 4b 节剩的 ${FIX_SUBS.length} 棵订阅` : ''}（${cleanup.map((r) => r.code).join(' / ')}；10101 = 本来就不在）`)
check(pageErrors.length === 0, `全程无脚本异常（${pageErrors.slice(0, 2).join(' | ') || '无'}）`)
check(badResponses.length === 0, `全程没有 4xx / 5xx 响应（${badResponses.slice(0, 3).join('，') || '无'}）`)
// 先断开浏览器级 CDP 会话：否则 Node 退出时 libuv 断言崩溃，退出码不可控
await cdp.detach().catch(() => {})
console.log(fails.length ? `\n${fails.length} 项不通过` : '\n管理台全功能端到端全部通过')
process.exit(fails.length ? 1 : 0)
