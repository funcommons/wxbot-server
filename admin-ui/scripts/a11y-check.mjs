// 管理台无障碍巡检（真实浏览器 + 已运行的服务端；只读为主——除了「纯键盘新建消费者」那一段，建一个带前缀的测试
// 消费者，跑完删掉；另造两个带前缀的测试会话，以及给「编辑订阅」弹窗巡检用的一对带前缀的消费者 + 订阅，跑完删掉）：
//   node scripts/a11y-check.mjs [baseUrl]
//     UI_BASE=http://localhost:5173 node scripts/a11y-check.mjs http://127.0.0.1:8080   # 开发服务器上的页面
//
// 1. 静态巡检：登录页 + 8 个页面，在 5 种配置下各一遍（桌面亮色中文、桌面暗色中文、桌面英文、手机中文、手机英文）。
//    每一遍查四件事：① 可点控件 / 输入框 / 单选组都有可访问名称（不能只靠占位符，也不能只是个箭头符号）；
//    ② 看起来可点（手形光标）的东西键盘都够得着；③ 文字对比度都过 WCAG AA（正文 4.5:1，大字 3:1）；
//    ④ <html lang>、标签页标题跟页面 / 语言对得上。巡检函数在 a11y-audit.mjs。
// 2. 品牌与配色：外观弹层能切 8 个品牌 × 明 / 暗 2 种配色，共 16 种组合——每种组合下挑 4 个代表页面再查一遍 ①②③。
//    其中 ldx2 / apple / manyun 三个品牌主色偏亮，品牌自己定的「主色上的白字」不到 4.5:1（apple 的次要文字色还带
//    透明度）：这几类单列在结论里，不计入不通过；其余问题照常判。
// 3. 弹窗 / 抽屉打开时把 ①②③ 再查一遍（清单见该节开头：亮色桌面 12 个、手机 7 个；默认品牌暗色桌面 2 个、手机 1 个），
//    并要求浮层自己有名称。
// 4. Tab 走查（桌面中文、手机中文）：每页用 Tab 把整页走一遍——第一站是「跳到正文」，回车后焦点进正文；
//    每个落点都看得见焦点标记（拿掉焦点再放回去，前后必须长得不一样）、都在视口里。
// 5. 纯键盘走通聊天页：会话列表 ↑ / ↓ 换会话（焦点跟着走）、消息区 ↓ 走到气泡、回车开消息详情、
//    再回车开联系人名片、← 把焦点交给发送者头像、标题回车开会话详情；任务页分段筛选 → 换选项；
//    概览入库趋势图 ← / Home / End 逐日读数（高亮、明细、读屏播报跟着换），分段控件切表格视图；
//    订阅表单上叠着「选择会话」时 Esc 一层一层关，每关一层焦点回到打开它的按钮（新建、编辑各走一遍）。
// 6. 纯键盘新建一个消费者（Tab / 输入 / 空格 / 回车，全程不点鼠标），建完经接口删掉。
// 7. axe-core 独立审计（可选，2 项）：35 个状态（登录页 + 8 个页面 × 明 / 暗 + 8 个手机页 + 10 个浮层）跑 axe 的缺省规则集
//    （WCAG 2.0–2.2 的 A / AA + best-practice），违例节点必须是 0。axe-core 不是项目依赖：环境变量 AXE_PATH 指到 axe.min.js、
//    或 node_modules 里有 axe-core（npm i --no-save axe-core）才跑，否则打印一行 SKIP（SKIP 那一行不是断言：这一节正好是 2 项）。
//
// 一遍输出多少行断言（数的是实际打印的行数；少一行就对照这里看是哪一节）：
//   造数 2（测试会话 1 + 编辑弹窗用的订阅 1）+ 第 1 节 46（5 种配置 ×（登录页 1 + 8 个页面）+ 暗色生效 1）
//   + 第 2 节 16（8 个品牌 × 明 / 暗）+ 第 3 节 22（亮色桌面 12 + 手机 7 + 暗色桌面 2 + 手机 1）+ 第 4 节 20（2 种配置 ×（概览 3 + 其余 7 个页面））
//   + 第 5 节 23 + 第 6 节 8 + 收尾 3（编辑弹窗用的订阅与消费者、测试账号、脚本异常）= 140；跑了 axe 再加 2 = 142。
// 任一项不通过 → exit 1。依赖 devDependency puppeteer-core + 本机 Chrome。
import { createHash } from 'node:crypto'
import { existsSync } from 'node:fs'
import { createRequire } from 'node:module'
import puppeteer from 'puppeteer-core'
import { A11Y_AUDIT, FOCUS_PROBE } from './a11y-audit.mjs'

const BASE = process.argv[2] || 'http://127.0.0.1:8080'
const UI = process.env.UI_BASE || BASE
const TOKEN = process.env.WXUW_ADMIN_UI_TOKEN || 'wxbot-admin-2026'
const CHROME = process.env.CHROME_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'
const PAGES = ['dashboard', 'chats', 'subscriptions', 'records', 'consumers', 'tokens', 'tasks', 'messages', 'contacts']
/** 每个页面在侧栏里的名字（= 标签页标题的前半段）。 */
const TITLES = {
  'zh-CN': { dashboard: '概览', chats: '聊天', subscriptions: '订阅', records: '订阅记录', consumers: '消费者', tokens: '微信账号', tasks: '任务', messages: '消息', contacts: '通讯录' },
  'en-US': { dashboard: 'Dashboard', chats: 'Chats', subscriptions: 'Subscriptions', records: 'Records', consumers: 'Consumers', tokens: 'Accounts', tasks: 'Tasks', messages: 'Messages', contacts: 'Contacts' },
}
const CONFIGS = [
  { w: 1440, h: 900, theme: 'light', locale: 'zh-CN', tag: '[桌面·亮·中]' },
  { w: 1440, h: 900, theme: 'dark', locale: 'zh-CN', tag: '[桌面·暗·中]' },
  { w: 1440, h: 900, theme: 'light', locale: 'en-US', tag: '[桌面·亮·英]' },
  { w: 390, h: 844, theme: 'light', locale: 'zh-CN', tag: '[手机·亮·中]' },
  { w: 390, h: 844, theme: 'light', locale: 'en-US', tag: '[手机·亮·英]' },
]
/** 手机暗色：只有第 3 节的订阅弹窗用到，不进上面的 5 种配置。 */
const MOBILE_DARK = { w: 390, h: 844, theme: 'dark', locale: 'zh-CN', tag: '[手机·暗·中]' }
/** 外观弹层里能切的品牌（与 admin-ui/src/components/sdk/theme/brands.ts 一致）。 */
const BRANDS = ['ldx2', 'apple', 'google', 'mchuan', 'manyun', 'acme', 'microsoft', 'vonnex']
const BRAND_PAGES = ['dashboard', 'chats', 'subscriptions', 'tasks']

// 看门狗：任何一步卡住（浏览器没响应之类）也不会挂着不退
setTimeout(() => { console.log('看门狗：巡检超时，按失败退出'); process.exit(2) }, 15 * 60_000).unref()

const fails = []
const check = (ok, msg) => { console.log(`${ok ? 'PASS' : 'FAIL'}  ${msg}`); if (!ok) fails.push(msg) }
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

const browser = await puppeteer.launch({ executablePath: CHROME, headless: 'new', args: ['--no-sandbox'] })
const pageErrors = []
const clickText = (page, text, selector = 'button', exact = false) => page.evaluate(({ text, selector, exact }) => {
  const norm = (s) => s.replace(/\s+/g, ' ').trim()
  const el = [...document.querySelectorAll(selector)].find((n) => n.getClientRects().length
    && (exact ? norm(n.textContent) === text : norm(n.textContent).includes(text)))
  if (!el) return false
  el.click()
  return true
}, { text, selector, exact })
const clickSel = (page, sel) => page.evaluate((s) => {
  const el = [...document.querySelectorAll(s)].find((n) => n.getClientRects().length)
  if (!el) return false
  el.click()
  return true
}, sel)
/** 表格里包含 needle 的那一行的行内按钮（按钮文字全等）；没有这一行 / 这个按钮返回 false。 */
const clickRowButtonOf = (page, needle, label) => page.evaluate(({ needle, label }) => {
  const tr = [...document.querySelectorAll('.el-table__body tr')]
    .find((t) => t.getClientRects().length && t.textContent.includes(needle))
  const b = tr && [...tr.querySelectorAll('button')].find((x) => x.textContent.trim() === label)
  if (!b) return false
  b.click()
  return true
}, { needle, label })
/** 消息详情开着的时候点它底栏的「查看联系人」（按钮文字全等）：名片叠在消息详情上打开。 */
const openContactCard = (page) => clickText(page, '查看联系人', '.el-dialog button', true)

/** 打开页面并等它把数据取回来（顶栏的连接徽标有字了 + 一点余量）。 */
async function go(page, path, query = '') {
  await page.goto(`${UI}/admin${path}${path.includes('?') ? '&' : '?'}token=${TOKEN}${query}`, { waitUntil: 'domcontentloaded', timeout: 30000 })
  await page.waitForFunction(() => (document.querySelector('.live-badge')?.textContent ?? '').trim().length > 0, { timeout: 20000 }).catch(() => {})
  await sleep(2200)
}
/** 页内切换（不重新载入）。 */
const nav = async (page, path, wait = 2200) => {
  await page.evaluate((p) => { history.pushState({}, '', `/admin${p}`); window.dispatchEvent(new PopStateEvent('popstate')) }, path)
  await sleep(wait)
}

/**
 * 开一个新的浏览器上下文（独立的 localStorage：登录态、语言、主题都不会带到下一个配置里）和一个标签页。
 */
async function newPage(w, h, locale = 'zh-CN') {
  const context = await browser.createBrowserContext()
  const page = await context.newPage()
  await page.setViewport({ width: w, height: h, deviceScaleFactor: 1, isMobile: w < 768, hasTouch: w < 1024 })
  page.on('pageerror', (e) => pageErrors.push(`${w}x${h} ${String(e).slice(0, 160)}`))
  page.on('dialog', (d) => d.dismiss().catch(() => {}))
  await page.goto(`${UI}/admin/login`, { waitUntil: 'domcontentloaded', timeout: 30000 })
  await page.evaluate((loc) => { if (loc !== 'zh-CN') localStorage.setItem('wxbot-admin-locale', loc) }, locale)
  // 语言是模块加载时读进来的：写完 localStorage 要重新载入一次，页面才是那种语言
  await page.reload({ waitUntil: 'domcontentloaded', timeout: 30000 })
  return page
}
const closePage = (page) => page.browserContext().close()

const audit = (page, scope = '') => page.evaluate(A11Y_AUDIT, scope)

/** 把一次（或几次）巡检合并成一条结论。own 是其中「品牌预设自带」的对比度问题种数（见 isBrandOwn，不计入不通过）。 */
function report(tag, name, results, own = 0) {
  const list = Array.isArray(results) ? results : [results]
  const sum = (f) => list.reduce((n, r) => n + f(r), 0)
  const uniq = (f) => [...new Set(list.flatMap(f))]
  const problems = [
    ...uniq((r) => r.nameless).map((x) => `没有名称：${x}`),
    ...uniq((r) => r.placeholderOnly).map((x) => `名称只靠占位符：${x}`),
    ...uniq((r) => r.literal).map((x) => `${x}`),
    ...uniq((r) => r.unreachable).map((x) => `键盘够不着：${x}`),
    ...uniq((r) => r.low).map((x) => `对比度不够：${x}`),
  ]
  const texts = sum((r) => r.texts)
  if (texts === 0) problems.push('一段文字都没量到')
  const mins = list.map((r) => r.minRatio).filter(Boolean)
  const min = mins.length ? `${Math.round(Math.min(...mins.map((m) => m.ratio)) * 100) / 100}:1` : '—'
  const lowN = sum((r) => r.lowDetails.length)
  const skipped = sum((r) => Object.values(r.skipped).reduce((a, b) => a + b, 0)) - sum((r) => r.skipped.invisible + r.skipped.hidden)
  const bad = sum((r) => r.nameless.length + r.placeholderOnly.length + r.literal.length)
  check(problems.length === 0,
    `${tag} ${name.padEnd(13)} 可点 / 输入控件 ${sum((r) => r.controls)} 个${bad ? `，名称有问题 ${bad} 个` : '都有名称'}，`
    + `键盘够不着的 ${sum((r) => r.unreachable.length)} 个，文字 ${texts} 处对比度`
    + (lowN && own === lowN ? ` ${lowN} 种不到 AA，全部是品牌预设自带的（亮主色上的白字），不在本项目修正范围`
      : lowN ? ` ${lowN - own} 种不到 AA` : `都过 AA（最低 ${min}）`)
    + `${skipped ? `，另 ${skipped} 处算不准未判` : ''}`
    + `${problems.length ? `\n       → ${problems.slice(0, 10).join('\n       → ')}${problems.length > 10 ? `\n       → …共 ${problems.length} 条` : ''}` : ''}`)
}

/**
 * 品牌预设自带、本项目不改的对比度问题（只在外观弹层切到这几个品牌时才出现）：
 *  - 亮主色（橙 / 浅蓝 / 绿）上配的白字——主按钮、分页当前页、当前会话行。这是品牌自己定的「主色上的字」，改它等于改品牌；
 *  - apple 的次要文字色带 60% 透明度（苹果 HIG 的 secondaryLabel），叠在白底上只有 3.4:1。
 */
const BRIGHT_BRANDS = { ldx2: [255, 107, 0], apple: [0, 122, 255], manyun: [46, 139, 87] }
const isBrandOwn = (brand, d) => {
  const near = (a, b) => Math.abs(a - b) <= 4
  const p = BRIGHT_BRANDS[brand]
  const whiteOnPrimary = !!p && near(d.bg.r, p[0]) && near(d.bg.g, p[1]) && near(d.bg.b, p[2])
    && d.ink.r > 230 && d.ink.g > 230 && d.ink.b > 230
  return whiteOnPrimary || (brand === 'apple' && /^rgba\(60, 60, 67/.test(d.color))
}

/** 等一个浮层打开并巡一遍，然后按 Esc 关掉。 */
async function overlayAudit(page, name, tag) {
  await page.waitForFunction(() => [...document.querySelectorAll('.el-dialog, .el-drawer, .el-popover')]
    .some((el) => el.getClientRects().length > 0 && getComputedStyle(el).visibility !== 'hidden'), { timeout: 5000 }).catch(() => {})
  await sleep(900)                                   // 等打开动画走完再量
  const r = await audit(page, 'overlay')
  if (r === null) { check(false, `${name}：没打开`); return }
  report(tag, name, r)
  await page.keyboard.press('Escape')
  await sleep(700)
}

/** Tab 走查：从页面开头一路 Tab 到焦点走出文档，返回每个落点。 */
async function tabWalk(page, max = 90) {
  const stops = []
  for (let i = 0; i < max; i++) {
    await page.keyboard.press('Tab')
    await sleep(45)
    const s = await page.evaluate(FOCUS_PROBE)
    if (!s) break
    stops.push(s)
  }
  return stops
}
/** 一路 Tab 直到焦点落在 predicate 描述的元素上（最多 max 次）。 */
async function tabUntil(page, predicate, max = 14) {
  for (let i = 0; i < max; i++) {
    await page.keyboard.press('Tab')
    await sleep(60)
    if (await page.evaluate(predicate)) return true
  }
  return false
}

const push = async (type, data, authorization = `Bearer ${TOKEN}`) => {
  const res = await fetch(`${BASE}/v1/push`, {
    method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: authorization },
    body: JSON.stringify({ messages: [{ v: 1, mid: `a11y-${Math.random().toString(36).slice(2)}`, type, ts: String(Date.now()), data }] }),
  })
  return (await res.json()).data?.replies?.[0] ?? {}
}
const TS = Date.now().toString(36)
const SEED_ACC = `wxid_msge2e_a11y${TS}`
/** 这个账号自己的 wxid：用它发一条消息，聊天页上才有一条「我发的」气泡（实底主色那种）。 */
const SEED_SELF = `wxid_msge2e_a11yme${TS}`
const SEED_SENDER = `wxid_msge2e_a11ysnd${TS}`
const SEED_CHATS = [`msge2e_a11yx${TS}`, `msge2e_a11yy${TS}`]
const KB_CONS = `msge2e_kb${TS}`

// ---- 造两个够看的测试会话（各 6 条消息，其中一条是这个账号自己发的）：键盘走查要有「上 / 下各一个会话」
//      「带发送者的气泡」「两种底色的气泡」才验得了，不能指望库里碰巧有。跑完软删账号；消息用 msg-check-cleanup.sql 清。
//      消息时间取「现在」往前 11 分钟：第二个会话的最后一条就是现在，它们才是全库最新的两个会话、排在列表最上面。
{
  const created = await push('account.create', { account: SEED_ACC, wxid: SEED_SELF })
  const issued = created.code === 0 ? await push('token.issue', { account: SEED_ACC, ttl_seconds: 3600 }) : created
  const now = Math.floor(Date.now() / 1000)
  const reported = await push('message.report', {
    account: SEED_ACC, batch_ref: `msge2e_a11y${TS}`,
    chats: SEED_CHATS.map((chat, c) => ({
      chat_username: chat,
      cursor: { shard: 'db/MSG0.db', max_local_id: 6, max_sort_seq: 60 },
      messages: Array.from({ length: 6 }, (_, k) => ({
        shard: 'db/MSG0.db', local_id: k + 1, sort_seq: (k + 1) * 10, create_time_raw: now - (11 - c * 6 - k) * 60,
        type_code: '1', type_name: '文本', sender_username: c === 0 && k === 3 ? SEED_SELF : SEED_SENDER,
        body: `无障碍巡检用消息 ${c + 1}-${k + 1}`, content_sha256: createHash('sha256').update(`a11y:${TS}:${c}:${k}`).digest('hex'),
        is_revoked: false, attachments: [],
      })),
    })),
  }, `Bearer ${issued.data?.access_token ?? ''}`)
  check(reported.code === 0, `造数：两个各有 6 条消息的测试会话（${SEED_CHATS.join('、')}；${reported.code} ${reported.message ?? ''}）`)
}

// ---- 造一棵给「编辑订阅」弹窗巡检用的订阅：条件给全（已选会话 / 群聊 / 联系人 / 发送者 / 类型 / 关键字 / 不含撤回），
//      第 3 节与 axe 那一节的「订阅：编辑」共用；它 id 最大、排在订阅列表第一行。结尾经接口删掉（先删订阅再删消费者）。
//      回调地址不给：带地址的订阅创建时要过 SSRF 闸（要解析域名），巡检不该依赖外网。
const EDIT_CONS = `msge2e_a11ysub${TS}`
const EDIT_SUB_NAME = `msge2e_a11ysubn${TS}`
let editConsId = ''
let editSubId = ''
{
  const cons = await push('consumer.create', { name: EDIT_CONS })
  editConsId = String(cons.data?.id ?? '')
  const sub = editConsId ? await push('subscription.create', {
    consumer_id: editConsId, name: EDIT_SUB_NAME, delivery_mode: 'POLL',
    filter: { chats: [`msge2e_a11ysubc${TS}`], groups: [{ name: 'x*' }], contacts: [{ remark: 'y' }],
      senders: ['s'], type_codes: ['1'], keyword: 'k', include_revoked: false },
  }) : { code: -1 }
  editSubId = String(sub.data?.subscription?.id ?? '')
  check(cons.code === 0 && sub.code === 0 && Boolean(editSubId),
    `造数：一棵给编辑弹窗巡检用的订阅（消费者 ${EDIT_CONS}；${cons.code} / ${sub.code} ${sub.message ?? ''}）`)
}

// =====================================================================================================
// 1. 静态巡检：5 种配置 × （登录页 + 8 个页面）
// =====================================================================================================
for (const cfg of CONFIGS) {
  const page = await newPage(cfg.w, cfg.h, cfg.locale)
  const T = TITLES[cfg.locale]
  await page.waitForSelector('input[type="password"]', { timeout: 15000 }).catch(() => {})
  await sleep(600)
  {
    const r = await audit(page)
    const lang = await page.evaluate(() => document.documentElement.lang)
    if (lang !== cfg.locale) r.nameless.push(`<html lang> 是「${lang}」`)
    report(cfg.tag, 'login', r)
  }
  await go(page, '/dashboard', cfg.theme === 'dark' ? '&theme=dark' : '')
  if (cfg.theme === 'dark') {
    const theme = await page.evaluate(() => document.documentElement.dataset.theme ?? '')
    check(theme === 'dark', `${cfg.tag} 暗色主题生效（<html data-theme>="${theme}"）`)
  }
  for (const name of PAGES) {
    if (name !== 'dashboard') await nav(page, '/' + name)
    const r = await audit(page)
    const meta = await page.evaluate(() => ({ lang: document.documentElement.lang, title: document.title }))
    if (meta.lang !== cfg.locale) r.nameless.push(`<html lang> 是「${meta.lang}」`)
    if (meta.title !== `${T[name]} · wxbot-admin`) r.nameless.push(`标签页标题是「${meta.title}」`)
    report(cfg.tag, name, r)
  }
  await closePage(page)
}

// =====================================================================================================
// 2. 品牌与配色：8 个品牌 × 明 / 暗，每种组合挑 4 个代表页面
// =====================================================================================================
{
  const cfg = CONFIGS[0]
  const page = await newPage(cfg.w, cfg.h, cfg.locale)
  for (const brand of BRANDS) {
    for (const theme of ['light', 'dark']) {
      // 主题提供者从 localStorage（fc-theme-provider）恢复品牌与配色：直接写进去再打开页面
      await page.goto(`${UI}/admin/login`, { waitUntil: 'domcontentloaded', timeout: 30000 })
      await page.evaluate(({ brand, theme }) => {
        localStorage.setItem('fc-theme-provider', JSON.stringify({ v: 1, brand, theme }))
      }, { brand, theme })
      await go(page, '/dashboard')
      const applied = await page.evaluate(() => `${document.documentElement.dataset.brand}/${document.documentElement.dataset.theme}`)
      const results = []
      for (const name of BRAND_PAGES) {
        if (name !== 'dashboard') await nav(page, '/' + name, 1500)
        results.push(await audit(page))
      }
      // 品牌预设自带的那些单列出来，不计入不通过（见 isBrandOwn）
      let own = 0
      for (const r of results) {
        r.lowDetails.forEach((d) => { if (isBrandOwn(brand, d)) own++ })
        r.low = r.low.filter((text) => !r.lowDetails.some((d) => isBrandOwn(brand, d)
          && text.startsWith(`${d.ratio}:1（要 ${d.need}）${d.color} 底 rgb(${d.bg.r},${d.bg.g},${d.bg.b}) ${d.size}px`)))
      }
      report(`[品牌 ${brand}·${theme === 'dark' ? '暗' : '亮'}]`, '4 个页面', results, own)
      if (applied !== `${brand}/${theme}`) check(false, `[品牌 ${brand}·${theme}] 没生效（<html> 上是 ${applied}）`)
    }
  }
  await closePage(page)
}

// =====================================================================================================
// 3. 浮层：打开时再查一遍（数的是实际打印的行数）
//    桌面亮色 12：Token 注册账号 / 新建注册码、消费者 新建、订阅 选择会话 / 新建 / 编辑、任务 执行历史（抽屉）、
//          聊天 会话详情（抽屉）/ 联系人名片 / 消息详情、消息 会话消息（抽屉）、外观（弹层）
//    手机亮色 7：侧栏抽屉、外观（抽屉）、消费者 新建、Token 注册账号、聊天 会话详情（抽屉）、订阅 选择会话 / 新建
//    桌面暗色 2（默认品牌）：订阅 编辑 / 选择会话；手机暗色 1：订阅 新建——
//          浅色阶文字、半透明标签的底色在暗色下是另一套值，亮色下过了不等于暗色下也过
//    （第 6 节另有「消费者：删除确认」1 个）
// =====================================================================================================
async function openChatWithBubbles(page) {
  for (let i = 0; i < 8; i++) {
    if (await page.evaluate(() => [...document.querySelectorAll('.chat-bubble')].some((b) => b.getClientRects().length))) return
    await page.evaluate((i) => document.querySelectorAll('.sess-item')[i]?.click(), i)
    await sleep(1200)
  }
}
{
  const cfg = CONFIGS[0]
  const page = await newPage(cfg.w, cfg.h, cfg.locale)
  const tag = cfg.tag
  await go(page, '/tokens')
  await clickText(page, '注册账号')
  await overlayAudit(page, 'Token：注册账号', tag)
  await clickText(page, '注册码', '.fc-tab', true)
  await sleep(1200)
  await clickText(page, '新建', 'button', true)
  await overlayAudit(page, 'Token：新建注册码', tag)
  await go(page, '/consumers')
  await clickText(page, '新建消费者')
  await overlayAudit(page, '消费者：新建', tag)
  // 订阅：表单里的条件行、选 WEBHOOK 才出现的地址框、收起的三个分区、选择会话弹窗都要巡——先都摊开。
  // 两个弹窗叠着时 overlayAudit 查的是最后打开的那个（DOM 里排在最后）；它结尾的 Esc 只关掉这一层，下面的表单还开着
  await go(page, '/subscriptions')
  await clickText(page, '新建订阅')
  await sleep(900)
  for (const label of ['添加群聊条件', '添加联系人条件']) await clickText(page, label, 'button', true)
  await clickText(page, 'WEBHOOK 推送', '.el-dialog [role="radio"]', true)
  for (const label of ['投递设置', '更多条件', '查看 JSON']) await clickText(page, label, '.el-dialog summary', true)
  await clickText(page, '选择会话', '.el-dialog button', true)
  await overlayAudit(page, '订阅：选择会话', tag)
  await overlayAudit(page, '订阅：新建', tag)
  // 编辑：文件开头用接口造的那棵一次性订阅 id 最大，排在列表第一行（编辑时「投递设置」「更多条件」本来就是摊开的）
  await go(page, '/subscriptions')
  if (await clickRowButtonOf(page, EDIT_SUB_NAME, '编辑')) await overlayAudit(page, '订阅：编辑', tag)
  await go(page, '/tasks')
  if (await clickText(page, '执行历史')) await overlayAudit(page, '任务：执行历史（抽屉）', tag)
  await go(page, '/chats')
  await openChatWithBubbles(page)
  await clickSel(page, '.wx-chat-title')
  await overlayAudit(page, '聊天：会话详情（抽屉）', tag)
  await clickSel(page, '.chat-bubble')
  await sleep(900)
  // 名片是从消息详情底栏的「查看联系人」打开的、叠在它上面：消息详情还开着的时候先开名片巡一遍——
  // overlayAudit 结尾的 Esc 只关最上面这一层，消息详情还开着，接着巡它。
  // （早先的写法是先巡消息详情——结尾的 Esc 把它关了——再去点它底栏的按钮，永远点不到，这一层就漏巡了；
  //   现在打不开要报不通过，不能再悄悄跳过。）
  if (await openContactCard(page)) await overlayAudit(page, '聊天：联系人名片', tag)
  else check(false, `${tag} 聊天：联系人名片：没打开（点消息详情底栏的「查看联系人」没点到）`)
  await overlayAudit(page, '聊天：消息详情', tag)
  await go(page, '/messages')
  if (await clickSel(page, '.el-table__body tr td')) await overlayAudit(page, '消息：会话消息（抽屉）', tag)
  // 外观弹层（桌面是气泡）
  await go(page, '/dashboard')
  if (await clickText(page, '外观')) await overlayAudit(page, '外观（弹层）', tag)
  await closePage(page)
}
{
  const cfg = CONFIGS[3]
  const page = await newPage(cfg.w, cfg.h, cfg.locale)
  const tag = cfg.tag
  await go(page, '/dashboard')
  await page.click('.fc-header__hamburger')
  await overlayAudit(page, '侧栏抽屉', tag)
  await clickText(page, '外观')
  await overlayAudit(page, '外观（抽屉）', tag)
  await go(page, '/consumers')
  await clickText(page, '新建消费者')
  await overlayAudit(page, '消费者：新建', tag)
  await go(page, '/tokens')
  await clickText(page, '注册账号')
  await overlayAudit(page, 'Token：注册账号', tag)
  await go(page, '/chats')
  await page.evaluate(() => document.querySelectorAll('.sess-item')[0]?.click())
  await sleep(1500)
  await clickSel(page, '.wx-chat-title')
  await overlayAudit(page, '聊天：会话详情（抽屉）', tag)
  // 订阅：全屏的新建表单带着两行条件，以及叠在上面的选择会话弹窗
  await go(page, '/subscriptions')
  await clickText(page, '新建订阅')
  await sleep(900)
  for (const label of ['添加群聊条件', '添加联系人条件']) await clickText(page, label, 'button', true)
  await clickText(page, '选择会话', '.el-dialog button', true)
  await overlayAudit(page, '订阅：选择会话', tag)
  await overlayAudit(page, '订阅：新建', tag)
  await closePage(page)
}
// ---- 暗色（默认品牌）：订阅的弹窗在深色底上再查一遍
{
  const cfg = CONFIGS[1]
  const page = await newPage(cfg.w, cfg.h, cfg.locale)
  const tag = cfg.tag
  await go(page, '/subscriptions', '&theme=dark')
  if (await clickRowButtonOf(page, EDIT_SUB_NAME, '编辑')) await overlayAudit(page, '订阅：编辑（暗色）', tag)
  await clickText(page, '新建订阅')
  await sleep(900)
  await clickText(page, '选择会话', '.el-dialog button', true)
  await overlayAudit(page, '订阅：选择会话（暗色）', tag)
  await closePage(page)
}
{
  const cfg = MOBILE_DARK
  const page = await newPage(cfg.w, cfg.h, cfg.locale)
  await go(page, '/subscriptions', '&theme=dark')
  await clickText(page, '新建订阅')
  await sleep(900)
  for (const label of ['添加群聊条件', '添加联系人条件']) await clickText(page, label, 'button', true)
  await clickText(page, '更多条件', '.el-dialog summary', true)
  await overlayAudit(page, '订阅：新建（暗色）', cfg.tag)
  await closePage(page)
}

// =====================================================================================================
// 4. Tab 走查（桌面中文、手机中文）
// =====================================================================================================
for (const cfg of [CONFIGS[0], CONFIGS[3]]) {
  const page = await newPage(cfg.w, cfg.h, cfg.locale)
  const tag = cfg.tag
  await go(page, '/dashboard')
  for (const name of PAGES) {
    if (name !== 'dashboard') await nav(page, '/' + name)
    await page.evaluate(() => (document.activeElement instanceof HTMLElement) && document.activeElement.blur())
    const stops = await tabWalk(page)
    const first = stops[0]
    const bad = stops.filter((s) => !s.drawn || !s.inView)
    if (name === 'dashboard') {
      check(first?.desc === 'a.skip-link' && first.text === '跳到正文',
        `${tag} Tab 第一站是「跳到正文」（实际落在 ${first ? `${first.desc}「${first.text}」` : '哪儿都不是'}）`)
      await page.evaluate(() => document.querySelector('.skip-link')?.focus())
      await page.keyboard.press('Enter')
      await sleep(200)
      const main = await page.evaluate(() => document.activeElement?.id)
      check(main === 'app-main', `${tag} 「跳到正文」回车 → 焦点进正文（实际落在 id="${main ?? ''}"）`)
    }
    check(stops.length > 3 && bad.length === 0,
      `${tag} ${name.padEnd(13)} Tab 走查：${stops.length} 个落点${bad.length === 0 ? '，焦点标记都看得见、都在视口里' : `，有问题的 ${bad.length} 个：${bad.slice(0, 5).map((s) => `${s.desc}「${s.text}」${s.drawn ? '' : '没焦点标记'}${s.inView ? '' : '不在视口里'}`).join('、')}`}`)
  }
  await closePage(page)
}

// =====================================================================================================
// 5. 纯键盘走通聊天页；分段筛选
// =====================================================================================================
{
  const cfg = CONFIGS[0]
  const page = await newPage(cfg.w, cfg.h, cfg.locale)
  const tag = '[桌面·键盘]'
  await go(page, '/chats')
  // 只留两个测试会话（搜它们共有的那串时间戳）：上下各一个，结果不随库里的真实数据变
  await page.focus('.wx-list-tools input')
  await page.keyboard.type(TS)
  await sleep(900)
  const activeRow = () => page.evaluate(() => {
    const el = document.activeElement
    return {
      active: document.querySelector('.sess-item.active')?.getAttribute('data-user') ?? '',
      focus: el?.classList.contains('sess-item') ? el.getAttribute('data-user') : null,
      // 诊断用：焦点实际落在哪儿（不在行上时写进失败信息）
      focusDesc: !el || el === document.body ? 'body' : `${el.tagName.toLowerCase()}.${[...el.classList].slice(0, 2).join('.')}${el.getAttribute('aria-label') ? `「${el.getAttribute('aria-label')}」` : ''}`,
      rows: document.querySelectorAll('.sess-item').length,
    }
  })
  const s0 = await activeRow()
  // 起点写成「焦点落在哪一行」而不是「当前打开的是哪个会话」：页面刚打开时自动选中的是全库最新的会话，
  // 不一定是这两个测试会话里的哪一个（库里若有别的探针刚写的会话就更靠上），那样 ↓ / ↑ 的来回就无从比起
  const startRow = await page.evaluate(() => document.querySelector('.sess-item[tabindex="0"]')?.getAttribute('data-user') ?? '')
  await page.evaluate(() => document.querySelector('.sess-item[tabindex="0"]')?.focus())
  await page.keyboard.press('ArrowDown')
  await sleep(1300)
  const s1 = await activeRow()
  check(s0.rows === 2 && s1.active && s1.active !== startRow && s1.focus === s1.active,
    `${tag} 会话列表 ↓：换到下一个会话「${s1.active}」并打开，焦点跟过去${s0.rows === 2 ? '' : `（列表里有 ${s0.rows} 行，应为 2）`}`)
  await page.keyboard.press('ArrowUp')
  await sleep(1300)
  const s2 = await activeRow()
  check(s2.active === startRow && s2.focus === s2.active,
    `${tag} 会话列表 ↑：回到上一个会话「${s2.active}」${s2.focus === s2.active ? '' : `（焦点实际在 ${s2.focusDesc}）`}`)
  // Tab 从会话列表一步走到聊天区（列表里别的行不挡路）
  const next = await tabUntil(page, () => document.activeElement?.classList.contains('chat-wrap'))
  check(next, `${tag} 会话列表 → Tab：越过会话标题 / 刷新钮后落到消息区（不用在会话之间一个个 Tab）`)

  // 消息区 ↓：焦点走到第一条气泡；回车开消息详情；Tab 到「查看联系人」回车开名片；Esc 两层关回去
  await page.evaluate(() => document.querySelector('.chat-wrap')?.focus())
  await page.keyboard.press('ArrowDown')
  await sleep(200)
  const b1 = await page.evaluate(FOCUS_PROBE)
  check(b1?.desc === 'div.chat-bubble', `${tag} 消息区 ↓：焦点落在气泡上（实际 ${b1?.desc ?? '无'}）`)
  await page.keyboard.press('ArrowDown')
  await sleep(200)
  const idx = () => page.evaluate(() => [...document.querySelectorAll('.chat-bubble')].indexOf(document.activeElement))
  const i1 = await idx()
  check(i1 === 1, `${tag} 消息区 ↓：走到下一条气泡（第 ${i1 + 1} 条）`)
  await page.keyboard.press('Enter')
  await sleep(900)
  const topDialog = () => page.evaluate(() => {
    const d = [...document.querySelectorAll('.el-dialog, .el-drawer')].filter((el) => el.getClientRects().length).pop()
    return d ? (d.getAttribute('aria-label') || d.querySelector('.el-dialog__title, .el-drawer__title')?.textContent.trim() || '') : ''
  })
  const d1 = await topDialog()
  check(d1 === '消息详情', `${tag} 气泡回车：打开「${d1 || '什么都没打开'}」`)
  const toContact = await tabUntil(page, () => document.activeElement?.textContent?.trim() === '查看联系人')
  await page.keyboard.press('Enter')
  await sleep(900)
  const d2 = await topDialog()
  check(toContact && d2 === '联系人', `${tag} 消息详情里回车「查看联系人」：打开「${d2 || '什么都没打开'}」名片`)
  await page.keyboard.press('Escape')
  await sleep(600)
  const d3 = await topDialog()
  check(d3 === '消息详情', `${tag} Esc 关掉名片：回到下面那层「${d3 || '什么都没了'}」`)
  await page.keyboard.press('Escape')
  await sleep(700)
  const back = await page.evaluate(() => ({
    dialogs: [...document.querySelectorAll('.el-dialog, .el-drawer')].filter((el) => el.getClientRects().length).length,
    onBubble: document.activeElement?.classList.contains('chat-bubble'),
  }))
  check(back.dialogs === 0 && back.onBubble, `${tag} Esc 关掉消息详情：焦点回到刚才那条气泡（浮层 ${back.dialogs} 个，焦点${back.onBubble ? '在' : '不在'}气泡上）`)

  // ←：焦点交给这一条的发送者头像；回车开名片
  await page.keyboard.press('ArrowLeft')
  await sleep(200)
  const av = await page.evaluate(FOCUS_PROBE)
  check(av?.desc === 'button.chat-avatar' && av.text.startsWith('查看联系人'), `${tag} 气泡上按 ←：焦点到发送者头像（名称「${av?.text ?? ''}」）`)
  await page.keyboard.press('Enter')
  await sleep(900)
  const d4 = await topDialog()
  await page.keyboard.press('Escape')
  await sleep(600)
  check(d4 === '联系人', `${tag} 头像上回车：打开「${d4 || '什么都没打开'}」名片`)

  // 标题回车：会话详情抽屉
  await page.focus('.wx-chat-title')
  await page.keyboard.press('Enter')
  await sleep(900)
  const d5 = await topDialog()
  await page.keyboard.press('Escape')
  await sleep(600)
  check(d5 === '会话详情', `${tag} 会话标题回车：打开「${d5 || '什么都没打开'}」抽屉`)

  // 分段筛选：→ 换选项，焦点跟着选中项走；Home 回到第一个
  await go(page, '/tasks')
  const seg = () => page.evaluate(() => {
    const on = document.querySelector('.fc-segmented [role="radio"][aria-checked="true"]')
    return { label: on?.textContent.trim() ?? '', focused: on === document.activeElement }
  })
  await page.evaluate(() => document.querySelector('.fc-segmented [role="radio"][aria-checked="true"]')?.focus())
  const g0 = await seg()
  await page.keyboard.press('ArrowRight')
  await sleep(1500)
  const g1 = await seg()
  await page.keyboard.press('Home')
  await sleep(1500)
  const g2 = await seg()
  check(g0.label && g1.label !== g0.label && g1.focused && g2.focused,
    `${tag} 任务状态筛选按 →：「${g0.label}」→「${g1.label}」，焦点跟着选中项走；Home 回到第一个`)

  // 概览入库趋势图：整张图是一个 Tab 落点（role=img，自带摘要作名称）；← / → 逐日走——高亮那一列，明细和读屏的播报
  // 都跟着换；Home 到第一天、End 到今天；分段控件按 → 切到表格视图（每一天一行，图表里的数在表格里都有）
  await go(page, '/dashboard')
  const trend = () => page.evaluate(() => {
    const card = document.querySelector('.ingest-trend')
    const cols = [...card.querySelectorAll('.trend-col')]
    const tip = document.querySelector('.trend-tip, .trend-readout')
    return {
      focused: document.activeElement === card.querySelector('.trend-plot'),
      on: cols.findIndex((c) => c.classList.contains('is-active')),
      dates: [...card.querySelectorAll('.trend-xlabel')].map((x) => x.textContent.trim()),
      tip: tip ? tip.innerText.replace(/\s+/g, ' ').trim() : '',
      live: card.querySelector('[aria-live]')?.textContent.trim() ?? '',
    }
  })
  await page.evaluate(() => document.querySelector('.ingest-trend .trend-plot').focus())
  await sleep(250)
  const t0 = await trend()
  const trendFocus = await page.evaluate(FOCUS_PROBE)
  await page.keyboard.press('ArrowLeft')
  await sleep(250)
  const t1 = await trend()
  await page.keyboard.press('Home')
  await sleep(250)
  const t2 = await trend()
  await page.keyboard.press('End')
  await sleep(250)
  const t3 = await trend()
  check(t0.focused && t0.on === 13 && /今天/.test(t0.tip) && !!trendFocus?.drawn && !!trendFocus?.inView,
    `${tag} 趋势图：焦点落到图表上即选中今天（${t0.dates[13]}），看得见焦点标记，明细「${t0.tip.slice(0, 34)}」`)
  check(t1.on === 12 && t1.tip.includes(t1.dates[12]) && t1.live.includes(t1.dates[12]) && t1.tip !== t0.tip && t1.focused,
    `${tag} 趋势图按 ←：走到前一天「${t1.dates[12]}」，高亮、明细与读屏播报都跟着换`)
  check(t2.on === 0 && t2.live.includes(t2.dates[0]) && t3.on === 13 && t3.tip.includes(t3.dates[13]),
    `${tag} 趋势图 Home / End：跳到第一天「${t2.dates[0]}」、回到今天「${t3.dates[13]}」`)
  await page.evaluate(() => document.querySelector('.ingest-trend [role="radio"][aria-checked="true"]')?.focus())
  await page.keyboard.press('ArrowRight')
  await sleep(600)
  const trendTable = await page.evaluate(() => ({
    view: document.querySelector('.ingest-trend [role="radio"][aria-checked="true"]')?.textContent.trim() ?? '',
    rows: document.querySelectorAll('.ingest-trend .el-table__body tr').length,
    first: document.querySelector('.ingest-trend .el-table__body tr')?.innerText.replace(/\s+/g, ' ').trim() ?? '',
  }))
  check(trendTable.view === '表格' && trendTable.rows === 14 && trendTable.first.includes('今天'),
    `${tag} 趋势图的分段控件按 →：切到「${trendTable.view}」视图（${trendTable.rows} 行，第一行是今天）`)

  // 订阅表单上叠着「选择会话」：Esc 一层一层关——每关一层，焦点回到打开它的那个按钮。纯键盘：聚焦按钮 + 回车打开
  // （鼠标点开的弹窗关掉以后焦点回到打开前的位置，不一定是按钮，所以这里必须走键盘）；在弹窗里 Tab 一下再按 Esc，
  // 焦点不在触发按钮上，才看得出「焦点是回到按钮」而不是「没动过」
  await go(page, '/subscriptions')
  /** 聚焦文字全等的可见按钮（selector 里找）并回车；找不到 / 聚不上返回 false。 */
  const pressOn = async (text, selector = 'button') => {
    const on = await page.evaluate(({ text, selector }) => {
      const norm = (s) => s.replace(/\s+/g, ' ').trim()
      const el = [...document.querySelectorAll(selector)].find((n) => n.getClientRects().length && norm(n.textContent) === text)
      if (!el) return false
      el.focus()
      return document.activeElement === el
    }, { text, selector })
    if (on) await page.keyboard.press('Enter')
    return on
  }
  /** 等最上面那个弹窗的标题变成 title（最多 5 秒）。 */
  const waitTop = async (title) => page.waitForFunction((title) => {
    const d = [...document.querySelectorAll('.el-dialog')].filter((el) => el.getClientRects().length > 0).pop()
    return (d?.querySelector('.el-dialog__title')?.textContent || '').trim() === title
  }, { timeout: 5000 }, title).then(() => true).catch(() => false)
  const layers = () => page.evaluate(() => ({
    open: [...document.querySelectorAll('.el-dialog, .el-drawer')]
      .filter((el) => el.getClientRects().length > 0 && getComputedStyle(el).visibility !== 'hidden')
      .map((el) => (el.querySelector('.el-dialog__title, .el-drawer__title')?.textContent || '').trim()),
    focus: (document.activeElement?.getAttribute('aria-label') || document.activeElement?.textContent || '').replace(/\s+/g, ' ').trim(),
  }))
  /** 按一下 Esc 并核对：只关掉最上面一层（还开着的标题依次是 openWant），焦点落在文字是 focusWant 的按钮上。 */
  const escOnce = async (name, nth, openWant, focusWant) => {
    await page.keyboard.press('Escape')
    await sleep(800)
    const s = await layers()
    check(s.open.join(' + ') === openWant && s.focus === focusWant,
      `${tag} ${name}：第 ${nth} 下 Esc ${openWant ? `只关最上面一层，下面的「${openWant}」还开着` : '把最后一层也关了'}，焦点回到「${focusWant}」`
      + `（实际${s.open.length ? `还开着「${s.open.join(' + ')}」` : '都没开'}，焦点在${s.focus ? `「${s.focus}」` : '没有文字的元素上'}）`)
  }
  // 新建：回车开「新建订阅」→ 回车开「选择会话」→ Tab 一下 → Esc × 2
  const opened1 = await pressOn('新建订阅') && await waitTop('新建订阅')
    && await pressOn('选择会话', '.el-dialog button') && await waitTop('选择会话')
  await sleep(900)
  check(opened1 && (await layers()).open.join(' + ') === '新建订阅 + 选择会话',
    `${tag} 回车开「新建订阅」、再回车开「选择会话」：两层叠着${opened1 ? '' : '（没打开）'}`)
  await page.keyboard.press('Tab')
  await sleep(250)
  await escOnce('「选择会话」叠在「新建订阅」上', 1, '新建订阅', '选择会话')
  await escOnce('「新建订阅」', 2, '', '新建订阅')
  // 编辑：回车开那一行的「编辑」→ 回车开「更换」（已选了会话时按钮叫这个）→ Tab 一下 → Esc × 2
  const rowEdit = await page.evaluate((needle) => {
    const tr = [...document.querySelectorAll('.el-table__body tr')]
      .find((t) => t.getClientRects().length && t.textContent.includes(needle))
    const b = tr && [...tr.querySelectorAll('button')].find((x) => x.textContent.trim() === '编辑')
    if (!b) return false
    b.focus()
    return document.activeElement === b
  }, EDIT_SUB_NAME)
  if (rowEdit) await page.keyboard.press('Enter')
  const opened2 = rowEdit && await waitTop('编辑订阅') && await pressOn('更换', '.el-dialog button') && await waitTop('选择会话')
  await sleep(900)
  check(opened2 && (await layers()).open.join(' + ') === '编辑订阅 + 选择会话',
    `${tag} 回车开那一行的「编辑」、再回车开「更换」：两层叠着${opened2 ? '' : '（没打开）'}`)
  await page.keyboard.press('Tab')
  await sleep(250)
  await escOnce('「选择会话」叠在「编辑订阅」上', 1, '编辑订阅', '更换')
  await escOnce('「编辑订阅」', 2, '', '编辑')
  await closePage(page)
}

// =====================================================================================================
// 6. 纯键盘新建消费者（全程只用 Tab / 字母 / 空格 / 回车）
// =====================================================================================================
{
  const page = await newPage(1440, 900)
  const tag = '[桌面·键盘]'
  await go(page, '/consumers')
  const opened = await tabUntil(page, () => document.activeElement?.textContent?.replace(/\s+/g, ' ').trim() === '新建消费者')
  await page.keyboard.press('Enter')
  const dlg = await page.waitForFunction(() => [...document.querySelectorAll('.el-dialog')]
    .some((el) => el.getClientRects().length > 0), { timeout: 5000 }).then(() => true).catch(() => false)
  check(opened && dlg, `${tag} Tab 到「新建消费者」回车：弹窗打开`)
  const toName = await tabUntil(page, () => document.activeElement?.matches('.el-dialog input:not([type=password])'))
  await page.keyboard.type(KB_CONS)
  const typed = await page.evaluate(() => document.querySelector('.el-dialog input:not([type=password])')?.value ?? '')
  check(toName && typed === KB_CONS, `${tag} 弹窗里 Tab 到「名称」输入：${typed === KB_CONS ? '打字进了输入框' : `输入框里是「${typed}」`}`)
  const toSwitch = await tabUntil(page, () => document.activeElement?.matches('.fc-switch'))
  const sw = () => page.evaluate(() => ({ checked: document.activeElement?.getAttribute('aria-checked'), name: document.activeElement?.getAttribute('aria-label') }))
  const w0 = await sw()
  await page.keyboard.press('Space')
  await sleep(250)
  const w1 = await sw()
  check(toSwitch && w0.name && w0.checked !== w1.checked,
    `${tag} Tab 到开关「${w0.name ?? '没有名称'}」按空格：${w0.checked} → ${w1.checked}`)
  await page.keyboard.press('Space')                  // 拨回去
  await sleep(250)
  const toSave = await tabUntil(page, () => document.activeElement?.textContent?.trim() === '保存', 8)
  await page.keyboard.press('Enter')
  await sleep(1800)
  const listed = await push('consumer.list', { page: 1, page_size: 100 })
  const row = listed.data?.list?.find((c) => c.name === KB_CONS)
  check(toSave && row?.id, `${tag} Tab 到「保存」回车：消费者建好了（${row ? `id ${String(row.id).slice(0, 12)}…` : `接口里没查到 ${KB_CONS}`}）`)
  await page.keyboard.press('Escape')                 // 凭据弹窗（仅此一次展示）
  await sleep(700)
  const focusBack = await page.evaluate(() => document.activeElement?.textContent?.replace(/\s+/g, ' ').trim())
  check(focusBack === '新建消费者', `${tag} 关掉弹窗后焦点回到「新建消费者」（实际落在「${focusBack ?? '无'}」）`)
  // 删除确认框：只打开不确认（Esc = 取消），行的内容是刚建的那个测试消费者，不碰真实数据
  if (row?.id) {
    const openedDel = await page.evaluate((name) => {
      const tr = [...document.querySelectorAll('.el-table__body tr')].find((r) => r.textContent.includes(name))
      const btn = tr && [...tr.querySelectorAll('button')].find((b) => b.textContent.trim() === '删除')
      if (!btn) return false
      btn.click()
      return true
    }, KB_CONS)
    check(openedDel, `${tag} 新建的消费者出现在列表里（「${KB_CONS}」）`)
    await overlayAudit(page, '消费者：删除确认', '[桌面·亮·中]')
    check((await push('consumer.delete', { consumer_id: row.id })).code === 0, `${tag} 清理：测试消费者已删除`)
  }
  await closePage(page)
}

// =====================================================================================================
// 7. axe-core 独立审计（可选）：换一套行业通用的自动规则再查一遍，免得「自己写巡检自己过」
// =====================================================================================================
// axe-core 不在项目的依赖里（前端技术栈之外的库要走审核）：环境里有就跑——环境变量 AXE_PATH 指到 axe.min.js，
// 或者 node_modules 里有 axe-core（在 admin-ui 下 npm i --no-save axe-core）；没有就跳过这一节并写明原因。
// 35 个状态：登录页 1 + 8 个页面 × 明 / 暗 16 + 8 个页面的手机版 8 + 浮层 10（Token 注册账号、消费者 新建、
// 订阅 新建 / 选择会话 / 编辑、订阅 新建（暗色，三个分区摊开）、聊天 会话详情抽屉 / 联系人名片、概览 外观弹层、手机外观抽屉）；
// 规则集是 axe 的缺省集（WCAG 2.0–2.2 的 A / AA + best-practice）。
// 2026-11-28 第一次跑：292 个违例节点 / 9 条规则——FcTag 的 role="tag" 不是合法角色、每个标签都进了 Tab 顺序；
// FcPopover 手机的触发器在真按钮外面又套了一个按钮；FcInput / FcSelect 的 aria-label 落在没有角色的 div 上；
// EP 弹窗 / 抽屉的 <header> 是第二个页眉地标；登录页没有 main / h1；聊天页没有 h1、两个 aside 没有名称；
// 外观弹层的小节标题跳级、内容不在任何地标里。都已修掉。
{
  let axePath = process.env.AXE_PATH || ''
  if (!axePath) {
    try { axePath = createRequire(import.meta.url).resolve('axe-core/axe.min.js') } catch { /* 没装：跳过 */ }
  }
  if (!axePath || !existsSync(axePath)) {
    console.log('SKIP  axe-core 独立审计没跑：没找到 axe.min.js（环境变量 AXE_PATH 指到它，或在 admin-ui 下 npm i --no-save axe-core）')
  } else {
    /**
     * [名字, 页面, 宽, 高, 主题, 打开浮层的点击步骤]。最后一位是字符串 = 一步，是数组 = 依次点（见 openOverlay）；
     * '新建订阅' 的浮层把收起的分区都摊开、条件行加两行、投递模式切到 WEBHOOK（地址框才会出现），一次把表单里的控件都审到。
     */
    const AXE_STATES = [
      ['登录页', '/login', 1440, 900, 'light', ''],
      ...['light', 'dark'].flatMap((theme) => PAGES.map((p) => [p, `/${p}`, 1440, 900, theme, ''])),
      ...PAGES.map((p) => [`${p}（手机）`, `/${p}`, 390, 844, 'light', '']),
      ['Token 管理 · 弹窗「注册账号」', '/tokens', 1440, 900, 'light', '注册账号'],
      ['消费者 · 弹窗「新建消费者」', '/consumers', 1440, 900, 'light', '新建消费者'],
      ['订阅 · 弹窗「新建订阅」', '/subscriptions', 1440, 900, 'light',
        ['新建订阅', '添加群聊条件', '添加联系人条件', 'WEBHOOK 推送', '~投递设置', '~更多条件', '~查看 JSON']],
      ['订阅 · 弹窗「选择会话」', '/subscriptions', 1440, 900, 'light', ['新建订阅', '添加群聊条件', '选择会话']],
      ['订阅 · 弹窗「编辑订阅」', '/subscriptions', 1440, 900, 'light', '@edit-sub'],
      ['聊天 · 会话详情抽屉', '/chats', 1440, 900, 'light', '@title'],
      ['聊天 · 联系人名片', '/chats', 1440, 900, 'light', '@card'],
      ['概览 · 外观弹层', '/dashboard', 1440, 900, 'light', '外观'],
      ['聊天（手机）· 外观抽屉', '/chats', 390, 844, 'light', '外观'],
      // 暗色下的订阅表单：同一套控件、另一套颜色（浅色阶文字、半透明标签的底）
      ['订阅 · 弹窗「新建订阅」（暗色）', '/subscriptions', 1440, 900, 'dark',
        ['新建订阅', '添加群聊条件', '添加联系人条件', 'WEBHOOK 推送', '~投递设置', '~更多条件', '~查看 JSON']],
    ]
    /**
     * 按 overlay 打开要审计的浮层，返回每一步是否都点到了。overlay 是点击步骤（单个字符串 = 只有一步）：
     * 普通文字 = 按文字点一个可见按钮（包含即中）；'@title' = 聊天页顶栏的会话标题；
     * '@edit-sub' = 订阅列表里那次性订阅那一行的「编辑」（文件开头造的 EDIT_SUB_NAME）；'~文字' = 点文字相同的 <summary>（摊开收起的分区）；
     * '@card' = 聊天页点一条气泡开消息详情，再点它底栏的「查看联系人」——名片叠在消息详情上，审的是最上面这层。
     */
    async function openOverlay(page, overlay) {
      let ok = true
      for (const step of Array.isArray(overlay) ? overlay : [overlay]) {
        if (step === '@title') ok = (await clickSel(page, '.wx-chat-title')) && ok
        else if (step === '@edit-sub') ok = (await clickRowButtonOf(page, EDIT_SUB_NAME, '编辑')) && ok
        else if (step === '@card') {
          await openChatWithBubbles(page)
          ok = (await clickSel(page, '.chat-bubble')) && ok
          await sleep(900)
          ok = (await openContactCard(page)) && ok
        }
        else if (step.startsWith('~')) ok = (await clickText(page, step.slice(1), 'summary', true)) && ok
        else ok = (await clickText(page, step)) && ok
        await sleep(900)
      }
      return ok
    }
    /** axe 判成「需人工复核」里已经复核过的几类（见下一条断言的说明）；除此之外冒出来的一律算问题。 */
    const REVIEWED = ['color-contrast', 'th-has-data-cells', 'label-content-name-mismatch', 'scrollable-region-focusable']
    const runs = []
    for (const [name, path, w, h, theme, overlay] of AXE_STATES) {
      const page = await newPage(w, h)                // 新的浏览器上下文：停在登录页（登录态不带过来）
      if (path !== '/login') await go(page, path, `&theme=${theme}`)
      let opened = true
      if (overlay) {
        opened = await openOverlay(page, overlay)
        await sleep(1100)
      }
      await page.addScriptTag({ path: axePath })
      const res = await page.evaluate(async (reviewed) => {
        const r = await window.axe.run(document, { resultTypes: ['violations', 'incomplete'] })
        return {
          version: window.axe.version,
          violations: r.violations.map((v) => ({
            id: v.id, impact: v.impact, help: v.help, count: v.nodes.length,
            sample: v.nodes.slice(0, 3).map((n) => `${Array.isArray(n.target) ? n.target.join(' ') : n.target}  ${n.html.replace(/\s+/g, ' ').slice(0, 90)}`),
          })),
          review: r.incomplete.filter((v) => !reviewed.includes(v.id))
            .map((v) => ({ id: v.id, impact: v.impact, count: v.nodes.length })),
        }
      }, REVIEWED)
      runs.push({ name, opened, ...res })
      await closePage(page)
    }
    const broken = runs.filter((r) => !r.opened || r.violations.length)
    const total = runs.reduce((n, r) => n + r.violations.reduce((m, v) => m + v.count, 0), 0)
    const byRule = new Map()
    for (const r of runs) {
      for (const v of r.violations) {
        const e = byRule.get(v.id) ?? { impact: v.impact, help: v.help, count: 0, sample: v.sample[0] }
        e.count += v.count
        byRule.set(v.id, e)
      }
    }
    check(runs.length === AXE_STATES.length && broken.length === 0,
      `axe-core ${runs[0]?.version} 独立审计：${runs.length} 个状态（登录页 + 8 个页面 × 明 / 暗 + 8 个手机页 + 10 个浮层），`
      + `违例节点合计 ${total} 个`
      + [...byRule.values()].map((v) => `\n       → [${v.impact}] ${v.id} ${v.help}（${v.count} 个节点；例：${v.sample}）`).join('')
      + runs.filter((r) => !r.opened).map((r) => `\n       → 浮层没打开：${r.name}`).join(''))
    // 已复核的几类：对比度（axe 算不了 color-mix 与叠在一起的半透明底色，由第 1–3 节逐处量）；表格的表头与数据格关联
    // （EP 表格的结构，滚动的容器另算）；聊天页头像按钮（可见的是头像，名称里带着人名）；手机上横向滚动的表格区域（靠手势滚）
    const fresh = runs.flatMap((r) => r.review.map((v) => ({ state: r.name, ...v })))
    check(fresh.length === 0,
      `axe-core 需人工复核的项只有复核过的 4 类（对比度、表格表头关联、头像按钮的可见文字、手机上表格的横向滚动区域）`
      + `${fresh.length ? `；另有没复核过的：${fresh.slice(0, 6).map((v) => `${v.state} ${v.id}×${v.count}`).join('，')}` : ''}`)
  }
}

await browser.close()
// 清理：编辑弹窗巡检用的订阅与消费者（先删订阅再删消费者）
const editSubGone = editSubId ? await push('subscription.delete', { subscription_id: editSubId }) : { code: 0 }
const editConsGone = editConsId ? await push('consumer.delete', { consumer_id: editConsId }) : { code: 0 }
check(editSubGone.code === 0 && editConsGone.code === 0,
  `清理编辑弹窗用的订阅与消费者（${editSubGone.code} / ${editConsGone.code}）`)
const seedGone = await push('account.delete', { account: SEED_ACC })     // 清理：软删测试账号（消息留给 msg-check-cleanup.sql）
check(seedGone.code === 0, `清理测试账号 ${SEED_ACC}（${seedGone.code} ${seedGone.message ?? ''}）`)
check(pageErrors.length === 0, `全程无脚本异常（${pageErrors.slice(0, 2).join(' | ') || '无'}）`)
console.log(fails.length ? `\n${fails.length} 项不通过` : '\n无障碍巡检全部通过')
process.exit(fails.length ? 1 : 0)
