// 管理台响应式巡检（真实浏览器 + 已运行的服务端；只打开弹窗 / 抽屉不提交任何表单，另造一个带前缀的测试会话）：
//   node scripts/responsive-check.mjs [baseUrl]
//     UI_BASE=http://localhost:5173 node scripts/responsive-check.mjs http://127.0.0.1:8080   # 开发服务器上的页面
//
// 1. 四个视口各巡一遍 8 个页面：< 768px（手机竖屏）侧栏收进抽屉、聊天页单栏；768–1023px（平板竖屏）侧栏默认
//    收成图标栏；≥ 1024px 侧栏常驻；另加手机横屏 844×390（按平板布局）。每一页都要求：文档不横向溢出、
//    顶栏左右两簇不互相挤、右侧不出视口。
// 2. 触控设备上（手机 / 平板 / 手机横屏）每一页的可点控件热区都 ≥ 44×44（Fc SDK 规范 §2.1）。
// 3. 在手机 / 平板宽度上把每个弹窗 / 抽屉打开一次，要求它不宽于视口（手机上另查弹窗里的热区）；手机上再走一遍
//    菜单钮 → 抽屉 → 点菜单项、聊天页 列表 → 会话 → 返回。订阅表单另量：空的、带着两行条件与摊开的「更多条件」、
//    叠在上面的「选择会话」弹窗（中英文各一遍）；844×390 横屏再量一次表单——高度只有 390，正文自己滚动，
//    底栏的「保存」必须一直在视口里。
// 4. 语言：切到英文即时生效并记进 localStorage（重新载入还在）、Element Plus 自带文案跟着走；英文界面在手机与
//    桌面两个视口各巡一遍不溢出，手机上再开两个弹窗看放不放得下；最后切回中文。
// 任一项不通过 → exit 1。依赖 devDependency puppeteer-core + 本机 Chrome。
import { createHash } from 'node:crypto'
import puppeteer from 'puppeteer-core'

const BASE = process.argv[2] || 'http://127.0.0.1:8080'
const UI = process.env.UI_BASE || BASE
const TOKEN = process.env.WXUW_ADMIN_UI_TOKEN || 'wxbot-admin-2026'
const CHROME = process.env.CHROME_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'
const PAGES = ['dashboard', 'chats', 'subscriptions', 'records', 'consumers', 'tokens', 'tasks', 'messages', 'contacts']
/** 算「可点控件」的元素（与 App.vue 里触控热区那一段 CSS 管的是同一批）。 */
const TOUCH_SEL = ['button', 'a[href]', '[role="menuitem"]', '[role="switch"]', '[role="tab"]', '[role="checkbox"]',
  '[role="radio"]', '.el-select__wrapper', '.el-input__wrapper', '.el-textarea__inner', '.el-pager li', '.sess-item',
  '.el-checkbox', '.el-radio'].join(', ')

// 看门狗：任何一步卡住（浏览器没响应之类）也不会挂着不退
setTimeout(() => { console.log('看门狗：巡检超时，按失败退出'); process.exit(2) }, 15 * 60_000).unref()

const fails = []
const check = (ok, msg) => { console.log(`${ok ? 'PASS' : 'FAIL'}  ${msg}`); if (!ok) fails.push(msg) }
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const label = (w, h) => `[${w}x${h}]`

const browser = await puppeteer.launch({ executablePath: CHROME, headless: 'new', args: ['--no-sandbox'] })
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

/** 打开页面并等它把数据取回来（顶栏的连接徽标有字了 + 一点余量）。 */
async function go(page, path) {
  await page.goto(`${UI}/admin${path}${path.includes('?') ? '&' : '?'}token=${TOKEN}`, { waitUntil: 'domcontentloaded', timeout: 30000 })
  await page.waitForFunction(() => (document.querySelector('.live-badge')?.textContent ?? '').trim().length > 0, { timeout: 20000 }).catch(() => {})
  await sleep(2200)
}

/** 页面级度量：文档溢出、顶栏两簇、侧栏宽度。 */
const metrics = (page) => page.evaluate(() => {
  const rect = (sel) => {
    const el = document.querySelector(sel)
    if (!el) return null
    const r = el.getBoundingClientRect()
    return { l: Math.round(r.left), r: Math.round(r.right), w: Math.round(r.width) }
  }
  const main = document.querySelector('.fc-main')
  return {
    vw: window.innerWidth,
    docOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
    mainOverflow: main ? main.scrollWidth - main.clientWidth : null,
    headerLeft: rect('.fc-header__left'),
    headerRight: rect('.fc-header__right'),
    sidebar: rect('.admin-shell > .admin-nav'),
    inlineSidebar: rect('.admin-shell > .fc-sidebar'),
    body: rect('.admin-body'),
  }
})

/**
 * 触控热区：scope 为空查整页，为 'overlay' 只查最后打开的那个弹窗 / 抽屉。
 * 返回 { total, bad: [...] }；bad 是最小边不到 44px 的控件。
 */
const touchAudit = (page, scope = '') => page.evaluate(({ SEL, scope }) => {
  const visible = (el) => {
    const r = el.getBoundingClientRect()
    if (r.width === 0 || r.height === 0) return false
    const cs = getComputedStyle(el)
    return cs.visibility !== 'hidden' && cs.display !== 'none' && cs.pointerEvents !== 'none'
  }
  const root = scope === 'overlay'
    ? [...document.querySelectorAll('.el-dialog, .el-drawer, .el-popover')].filter(visible).pop()
    : document
  if (!root) return null
  const items = [...root.querySelectorAll(SEL)].filter(visible)
  const bad = items.filter((el) => {
    const r = el.getBoundingClientRect()
    return r.width < 43.5 || r.height < 43.5
  }).map((el) => {
    const r = el.getBoundingClientRect()
    const cls = [...el.classList].slice(0, 2).join('.')
    const text = (el.getAttribute('aria-label') || el.getAttribute('title') || el.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 12)
    return `${el.tagName.toLowerCase()}${cls ? '.' + cls : ''}${text ? `「${text}」` : ''} ${Math.round(r.width)}×${Math.round(r.height)}`
  })
  return { total: items.length, bad }
}, { SEL: TOUCH_SEL, scope })

/**
 * 打开一个浮层并量它是否在视口内、内容是否横向溢出；关掉它。
 * touch = true 时再查一遍里面的可点控件热区（手机上）。
 * close = false 时量完不关（调用方还要在同一个弹窗上继续量，最后自己按 Esc）。
 * 几个弹窗叠着时量的是最后打开的那个（DOM 里排在最后）；按 Esc 也只关掉这一层。
 */
async function overlayFits(page, name, touch = false, close = true) {
  await page.waitForFunction(() => [...document.querySelectorAll('.el-dialog, .el-drawer')]
    .some((el) => el.getClientRects().length > 0 && getComputedStyle(el).visibility !== 'hidden'), { timeout: 5000 }).catch(() => {})
  await sleep(900)                                   // 等打开动画走完再量
  const m = await page.evaluate(() => {
    const visible = (el) => el.getClientRects().length > 0 && getComputedStyle(el).visibility !== 'hidden'
    const el = [...document.querySelectorAll('.el-dialog, .el-drawer')].filter(visible).pop()
    if (!el) return { open: false }
    const r = el.getBoundingClientRect()
    const body = el.querySelector('.el-dialog__body, .el-drawer__body')
    return {
      open: true, kind: el.classList.contains('el-dialog') ? '弹窗' : '抽屉',
      l: Math.round(r.left), r: Math.round(r.right), w: Math.round(r.width), vw: window.innerWidth,
      bodyOverflow: body ? body.scrollWidth - body.clientWidth : 0,
      docOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
    }
  })
  if (!m.open) {
    const scene = await page.evaluate(() => ({
      url: location.pathname,
      buttons: [...document.querySelectorAll('button')].filter((b) => b.getClientRects().length).map((b) => b.textContent.replace(/\s+/g, ' ').trim()).filter(Boolean).slice(0, 8),
      overlays: document.querySelectorAll('.el-overlay').length,
    }))
    check(false, `${name}：没打开（${scene.url}；可见按钮 ${scene.buttons.join('/')}；浮层节点 ${scene.overlays} 个）`)
    return
  }
  const ok = m.l >= 0 && m.r <= m.vw && m.docOverflow === 0
  check(ok, `${name}：${m.kind}宽 ${m.w}px（${m.l}→${m.r}，视口 ${m.vw}），文档溢出 ${m.docOverflow}px` + (ok ? '' : `；内容横向溢出 ${m.bodyOverflow}px`))
  if (touch) {
    const a = await touchAudit(page, 'overlay')
    check(a !== null && a.bad.length === 0,
      `${name}：${m.kind}里的可点控件 ${a?.total ?? 0} 个${a && a.bad.length === 0 ? '都 ≥ 44×44' : `，不到 44 的有 ${a?.bad.length} 个：${(a?.bad ?? []).slice(0, 4).join('、')}`}`)
  }
  if (close) {
    await page.keyboard.press('Escape')
    await sleep(800)
  }
}

/** 巡一遍 8 个页面：不溢出 + 侧栏形态；触控设备上再查热区。 */
async function sweep(page, tag, mobile, tablet, touch) {
  await go(page, '/dashboard')
  for (const name of PAGES) {
    if (name !== 'dashboard') {
      await page.evaluate((p) => { history.pushState({}, '', `/admin${p}`); window.dispatchEvent(new PopStateEvent('popstate')) }, '/' + name)
    }
    await sleep(name === 'chats' ? 2500 : 2000)
    const m = await metrics(page)
    const headerOk = m.headerLeft && m.headerRight && m.headerLeft.r <= m.headerRight.l && m.headerRight.r <= m.vw
    const sideOk = mobile ? (m.sidebar === null && m.inlineSidebar === null) : (m.sidebar !== null && (tablet ? m.sidebar.w === 64 : m.sidebar.w === 216))
    check(m.docOverflow === 0 && m.mainOverflow === 0 && headerOk && sideOk && m.body.w > 300,
      `${tag} ${name.padEnd(13)} 正文 ${m.body?.w}px，侧栏 ${m.sidebar?.w ?? (m.inlineSidebar ? '常驻(应在抽屉里)' : '在抽屉里')}，文档溢出 ${m.docOverflow}px，正文内部溢出 ${m.mainOverflow}px`)
    if (touch) {
      const a = await touchAudit(page)
      check(a.bad.length === 0,
        `${tag} ${name.padEnd(13)} 触控热区：${a.total} 个可点控件${a.bad.length === 0 ? '都 ≥ 44×44' : `，不到 44 的有 ${a.bad.length} 个：${a.bad.slice(0, 4).join('、')}`}`)
    }
  }
}

/** 当前界面语言相关的几个可观测点。 */
const uiLang = (page) => page.evaluate(() => {
  const text = (sel) => document.querySelector(sel)?.textContent.replace(/\s+/g, ' ').trim() ?? null
  return {
    lang: document.documentElement.lang,
    stored: localStorage.getItem('wxbot-admin-locale'),
    title: text('.page-title'),
    firstNav: [...document.querySelectorAll('.el-menu-item')].map((n) => n.textContent.replace(/\s+/g, ' ').trim()).find(Boolean) ?? null,
    langBtn: text('.lang-btn'),
  }
})
/** Element Plus 自带文案（分页的总数与跳转）——它们不走项目的语言包，要靠 config provider 跟着界面语言走。 */
const epText = (page) => page.evaluate(() => ({
  total: document.querySelector('.el-pagination__total')?.textContent.replace(/\s+/g, ' ').trim() ?? '',
  goto: document.querySelector('.el-pagination__goto')?.textContent.replace(/\s+/g, ' ').trim() ?? '',
}))

/** 开一个新标签页，清掉上一个视口留下的登录态与语言（否则会被直接带进概览 / 英文界面）。 */
async function newPage(w, h, touch) {
  const page = await browser.newPage()
  await page.setViewport({ width: w, height: h, deviceScaleFactor: 1, isMobile: w < 768 || (w === 844 && h === 390), hasTouch: touch })
  page.on('pageerror', (e) => pageErrors.push(`${label(w, h)} ${String(e).slice(0, 160)}`))
  page.on('dialog', (d) => d.dismiss().catch(() => {}))
  await page.goto(`${UI}/admin/login`, { waitUntil: 'domcontentloaded', timeout: 30000 })
  await page.evaluate(() => localStorage.clear()).catch(() => {})
  return page
}

const pageErrors = []

// ---- 造一个够长的测试会话（26 条消息，带前缀 msge2e_rsp*）：聊天页「进聊天区落在最新一条」「返回列表再进接着读」
//      两项要有超过一屏半的消息才验得了，不能指望库里碰巧有。跑完软删账号；消息用 msg-check-cleanup.sql 清。
const push = async (type, data, authorization = `Bearer ${TOKEN}`) => {
  const res = await fetch(`${BASE}/v1/push`, {
    method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: authorization },
    body: JSON.stringify({ messages: [{ v: 1, mid: `rsp-${Math.random().toString(36).slice(2)}`, type, ts: String(Date.now()), data }] }),
  })
  return (await res.json()).data?.replies?.[0] ?? {}
}
const TS = Date.now().toString(36)
const SEED_ACC = `wxid_msge2e_rsp${TS}`
const SEED_CHAT = `msge2e_rsp${TS}`
{
  const created = await push('account.create', { account: SEED_ACC })
  const issued = created.code === 0 ? await push('token.issue', { account: SEED_ACC, ttl_seconds: 3600 }) : created
  const now = Math.floor(Date.now() / 1000)
  const reported = await push('message.report', {
    account: SEED_ACC, batch_ref: `msge2e_rsp${TS}`,
    chats: [{
      chat_username: SEED_CHAT,
      cursor: { shard: 'db/MSG0.db', max_local_id: 26, max_sort_seq: 260 },
      messages: Array.from({ length: 26 }, (_, k) => ({
        shard: 'db/MSG0.db', local_id: k + 1, sort_seq: (k + 1) * 10, create_time_raw: now - (26 - k) * 60,
        type_code: '1', type_name: '文本', sender_username: SEED_ACC, body: `响应式巡检用消息 ${k + 1} / 26`,
        content_sha256: createHash('sha256').update(`rsp:${TS}:${k}`).digest('hex'), is_revoked: false, attachments: [],
      })),
    }],
  }, `Bearer ${issued.data?.access_token ?? ''}`)
  check(reported.code === 0, `造数：一个有 26 条消息的测试会话 ${SEED_CHAT}（${reported.code} ${reported.message ?? ''}）`)
}

for (const [w, h] of [[390, 844], [768, 1024], [1024, 768], [1440, 900]]) {
  const L = label(w, h)
  const mobile = w < 768
  const tablet = w >= 768 && w < 1024
  const touch = w < 1024                                   // 手机 / 平板按触控设备仿真是合理的
  const page = await newPage(w, h, touch)

  // 登录页
  await page.goto(`${UI}/admin/login`, { waitUntil: 'domcontentloaded', timeout: 30000 })
  await page.waitForSelector('input[type="password"]', { timeout: 15000 }).catch(() => {})
  await sleep(600)
  const login = await page.evaluate(() => {
    const card = document.querySelector('.login-card')
    const r = card?.getBoundingClientRect()
    return r ? { l: Math.round(r.left), r: Math.round(r.right), vw: innerWidth,
      docOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth } : null
  })
  check(login !== null && login.l >= 0 && login.r <= login.vw && login.docOverflow === 0,
    `${L} 登录页：卡片${login ? ` ${login.l}→${login.r}（视口 ${login.vw}）` : '没找到'}，文档溢出 ${login?.docOverflow ?? '?'}px`)
  if (touch) {
    const a = await touchAudit(page)
    check(a.bad.length === 0, `${L} 登录页触控热区：${a.total} 个可点控件${a.bad.length === 0 ? '都 ≥ 44×44' : `，不到 44 的有：${a.bad.join('、')}`}`)
  }

  await sweep(page, L, mobile, tablet, touch)

  // ---- 语言：桌面（侧栏可见，菜单文案一起核对）
  if (w === 1440) {
    await go(page, '/dashboard')
    const zh0 = await uiLang(page)
    check(zh0.lang === 'zh-CN' && zh0.title === '概览' && zh0.firstNav === '概览' && zh0.langBtn === 'English' && zh0.stored === null,
      `${L} 中文界面：<html lang> ${zh0.lang}，顶栏「${zh0.title}」，侧栏首项「${zh0.firstNav}」，语言开关写着「${zh0.langBtn}」`)
    await go(page, '/tokens')
    const epZh = await epText(page)
    check(/共/.test(epZh.total) && /前往/.test(epZh.goto),
      `${L} Element Plus 自带文案是中文（分页「${epZh.total}」「${epZh.goto}…」）`)
    await clickSel(page, '.lang-btn')
    await sleep(1800)
    const en1 = await uiLang(page)
    check(en1.lang === 'en-US' && en1.stored === 'en-US' && en1.title === 'Accounts' && en1.firstNav === 'Dashboard' && en1.langBtn === '中文',
      `${L} 点「English」即时切换：<html lang> ${en1.lang}，顶栏「${en1.title}」，侧栏首项「${en1.firstNav}」，开关变成「${en1.langBtn}」，已记进 localStorage（${en1.stored}）`)
    const epEn = await epText(page)
    check(/Total/.test(epEn.total) && /Go to/.test(epEn.goto),
      `${L} Element Plus 自带文案跟着变英文（分页「${epEn.total}」「${epEn.goto}…」）`)
    await go(page, '/dashboard')                            // 重新载入：语言从 localStorage 读回来
    const en2 = await uiLang(page)
    check(en2.lang === 'en-US' && en2.title === 'Dashboard' && en2.firstNav === 'Dashboard',
      `${L} 重新载入后仍是英文（顶栏「${en2.title}」，侧栏首项「${en2.firstNav}」）`)
    await sweep(page, `${L} 英文`, mobile, tablet, false)
    await go(page, '/dashboard')
    await clickSel(page, '.lang-btn')
    await sleep(1800)
    const back = await uiLang(page)
    check(back.lang === 'zh-CN' && back.stored === 'zh-CN' && back.title === '概览' && back.langBtn === 'English',
      `${L} 点「中文」切回来（顶栏「${back.title}」）`)
    await page.close()
    continue
  }

  // ---- 浮层：不宽于视口（手机上另查弹窗里的热区）
  await go(page, '/tokens')
  await clickText(page, '注册账号')
  await overlayFits(page, `${L} Token：注册账号`, touch)
  await clickText(page, '注册码', '.fc-tab', true)
  await sleep(1200)
  await clickText(page, '新建', 'button', true)
  await overlayFits(page, `${L} Token：新建注册码`)
  await go(page, '/consumers')
  await clickText(page, '新建消费者')
  await overlayFits(page, `${L} 消费者：新建`, touch)
  await go(page, '/subscriptions')
  await clickText(page, '新建订阅')
  await overlayFits(page, `${L} 订阅：新建`, touch)
  // 重新打开，点出「选择会话」弹窗（叠在表单上）：overlayFits 量的是最后打开的那个，它结尾的 Esc 也只关这一层；
  // 接着在表单里加两行条件、摊开「更多条件」再量一次——三列的条件行在这个宽度下放不放得下、热区够不够
  await clickText(page, '新建订阅')
  await sleep(700)
  await clickText(page, '选择会话', '.el-dialog button', true)
  await overlayFits(page, `${L} 订阅：选择会话`, touch)
  for (const label of ['添加群聊条件', '添加联系人条件']) await clickText(page, label, 'button', true)
  await clickText(page, '更多条件', '.el-dialog summary', true)
  await overlayFits(page, `${L} 订阅：新建（带条件行）`, touch)
  await go(page, '/tasks')
  if (await clickText(page, '执行历史')) await overlayFits(page, `${L} 任务：执行历史（抽屉）`, touch)
  await go(page, '/chats')
  // 找一个有消息的会话（列表里可能排在前面的是空会话）
  for (let i = 0; i < 8; i++) {
    if (await page.evaluate(() => [...document.querySelectorAll('.chat-bubble')].some((b) => b.getClientRects().length))) break
    if (i > 0 || mobile) await page.evaluate((i) => document.querySelectorAll('.sess-item')[i]?.click(), i)
    await sleep(1200)
  }
  await clickSel(page, '.wx-chat-title')
  await overlayFits(page, `${L} 聊天：会话详情（抽屉）`, touch)
  await clickSel(page, '.chat-bubble')
  await overlayFits(page, `${L} 聊天：消息详情`, touch)
  await go(page, '/messages')
  if (await clickSel(page, '.el-table__body tr td')) await overlayFits(page, `${L} 消息：会话消息（抽屉）`, touch)
  // 外观（主题 / 品牌）弹层：手机上每块可选的色板也得点得着
  await go(page, '/dashboard')
  if (touch && await clickText(page, '外观')) {
    await sleep(1000)
    const a = await touchAudit(page, 'overlay')
    check(a !== null && a.bad.length === 0,
      `${L} 外观弹层触控热区：${a?.total ?? 0} 个可点控件${a && a.bad.length === 0 ? '都 ≥ 44×44' : `，不到 44 的有 ${a?.bad.length ?? '?'} 个：${(a?.bad ?? []).slice(0, 5).join('、')}`}`)
    await page.keyboard.press('Escape')
    await sleep(700)
  }

  if (!mobile) { await page.close(); continue }

  // ---- 手机：菜单钮 → 抽屉 → 菜单项；聊天页单栏
  await go(page, '/dashboard')
  const burger = await page.evaluate(() => {
    const b = document.querySelector('.fc-header__hamburger')
    if (!b) return null
    const i = b.querySelector('i')
    const r = i?.getBoundingClientRect()
    return { w: Math.round(r?.width ?? 0), h: Math.round(r?.height ?? 0) }     // 图标字体没引入：三条线是用伪元素画出来的
  })
  check(burger !== null && burger.w >= 16 && burger.h >= 12, `${L} 顶栏菜单钮有图标（${burger?.w}x${burger?.h}）`)
  await page.click('.fc-header__hamburger')
  await sleep(900)
  const drawer = await page.evaluate(() => {
    const d = [...document.querySelectorAll('.el-drawer')].find((el) => el.getClientRects().length)
    if (!d) return null
    const r = d.getBoundingClientRect()
    return { w: Math.round(r.width), items: [...d.querySelectorAll('.el-menu-item')].filter((n) => n.textContent.trim()).length }
  })
  check(drawer !== null && drawer.items === 9, `${L} 菜单钮打开侧栏抽屉（宽 ${drawer?.w}px，菜单 ${drawer?.items} 项）`)
  {
    const a = await touchAudit(page, 'overlay')
    check(a !== null && a.bad.length === 0,
      `${L} 侧栏抽屉触控热区：${a?.total ?? 0} 个可点控件${a && a.bad.length === 0 ? '都 ≥ 44×44' : `，不到 44 的有：${(a?.bad ?? []).slice(0, 4).join('、')}`}`)
  }
  await page.evaluate(() => [...document.querySelectorAll('.el-drawer .el-menu-item')].find((el) => el.textContent.includes('聊天'))?.click())
  await page.waitForSelector('.chat-composer', { timeout: 20000 })
  await sleep(1500)
  const after = await page.evaluate(() => ({
    path: location.pathname,
    drawerOpen: [...document.querySelectorAll('.el-drawer')].some((el) => el.getClientRects().length),
    list: getComputedStyle(document.querySelector('.wx-list')).display,
    chat: getComputedStyle(document.querySelector('.wx-chat')).display,
    listWidth: Math.round(document.querySelector('.wx-list').getBoundingClientRect().width),
  }))
  check(after.path.endsWith('/chats') && !after.drawerOpen && after.list === 'flex' && after.chat === 'none',
    `${L} 点菜单项「聊天」→ 关抽屉、进聊天页、先看会话列表`)
  check(after.listWidth === w, `${L} 会话列表占满整宽（${after.listWidth}px）`)
  // 进的是本次巡检造的那个会话（26 条消息）：别的探针刚往别的会话里上报过消息时，列表第一条就不是它了，
  // 点进一条只有一两条消息的会话，下面「落在最新一条」「接着刚才读到的地方」两项都验不了——按用户名点它
  const viaSeed = await page.evaluate((user) => {
    const el = [...document.querySelectorAll('.sess-item')].find((n) => n.getClientRects().length && n.getAttribute('data-user') === user)
    if (!el) return false
    el.click()
    return true
  }, SEED_CHAT)
  await sleep(1200)
  const inChat = await page.evaluate(() => ({
    list: getComputedStyle(document.querySelector('.wx-list')).display,
    chat: getComputedStyle(document.querySelector('.wx-chat')).display,
    back: document.querySelector('.chat-back') !== null,
    composerBottom: Math.round(document.querySelector('.chat-composer')?.getBoundingClientRect().bottom ?? 0),
    vh: window.innerHeight,
  }))
  check(inChat.list === 'none' && inChat.chat === 'flex' && inChat.back && inChat.composerBottom <= inChat.vh && viaSeed,
    `${L} 点会话列表里的会话${viaSeed ? '（巡检造的那个 26 条消息的会话）' : `（列表里没找到巡检造的会话 ${SEED_CHAT}，点的是第一条）`} → 进聊天区（带返回钮），输入区在视口内`)
  // 进聊天区要落在最新一条消息上：进页面时默认选中的首个会话是在聊天区藏着的时候（display:none）加载的，
  // 那时「贴底」落空——点进去得补上。首个会话恰好没有消息就换一个有消息的再看
  const pinState = () => page.evaluate(() => {
    const el = document.querySelector('.chat-wrap')
    if (!el) return null
    const rows = el.querySelectorAll('.chat-row').length
    return { rows, gap: Math.round(el.scrollHeight - el.scrollTop - el.clientHeight), sh: el.scrollHeight, ch: el.clientHeight }
  })
  let pin = await pinState()
  for (let i = 1; pin && pin.rows === 0 && i < 6; i++) {
    await page.click('.chat-back')
    await sleep(600)
    await page.evaluate((i) => document.querySelectorAll('.sess-item')[i]?.click(), i)
    await sleep(1300)
    pin = await pinState()
  }
  check(pin !== null && pin.rows > 0 && pin.gap <= 2,
    `${L} 进聊天区落在最新一条消息上（${pin ? `${pin.rows} 条消息，离底 ${pin.gap}px` : '没有消息区'}）`)
  // 返回列表再进同一个会话：接着刚才读到的地方（聊天区藏着的时候滚动位置会被清零，要靠记住的还回去）
  const scrolled = await page.evaluate(() => {
    const el = document.querySelector('.chat-wrap')
    if (!el || el.scrollHeight - el.clientHeight < 700) return null
    el.scrollTop = 400
    return el.scrollTop
  })
  if (scrolled !== null) {
    await sleep(500)
    await page.click('.chat-back')
    await sleep(700)
    await clickSel(page, '.sess-item.active')
    await sleep(1000)
    const again = await page.evaluate(() => Math.round(document.querySelector('.chat-wrap')?.scrollTop ?? -1))
    check(Math.abs(again - scrolled) <= 2, `${L} 返回列表再进同一个会话：接着刚才读到的地方（滚动位置 ${scrolled} → ${again}）`)
  } else {
    check(false, `${L} 返回列表再进同一个会话：接着刚才读到的地方（这个会话的消息不够一屏半，验不了——造数没生效？）`)
  }
  await page.click('.chat-back')
  await sleep(800)
  const back = await page.evaluate(() => ({
    list: getComputedStyle(document.querySelector('.wx-list')).display,
    chat: getComputedStyle(document.querySelector('.wx-chat')).display,
    active: document.querySelector('.sess-item.active')?.getAttribute('data-user') || '',
  }))
  check(back.list === 'flex' && back.chat === 'none', `${L} 点返回 → 回到会话列表`)

  // ---- 手机英文界面：8 个页面不溢出 + 热区；两个弹窗放得下；再切回中文
  await go(page, '/dashboard')
  await clickSel(page, '.lang-btn')
  await sleep(1800)
  const en = await uiLang(page)
  check(en.lang === 'en-US' && en.stored === 'en-US' && en.title === 'Dashboard' && en.langBtn === '中',
    `${L} 手机上点「EN」即时切换（<html lang> ${en.lang}，顶栏「${en.title}」，开关变成「${en.langBtn}」）`)
  await sweep(page, `${L} 英文`, mobile, tablet, touch)
  await go(page, '/tokens')
  await clickText(page, 'Register account')
  await overlayFits(page, `${L} 英文 Token：Register account`, touch)
  await go(page, '/subscriptions')
  await clickText(page, 'New subscription')
  await overlayFits(page, `${L} 英文 Subscriptions：New subscription`, touch)
  await clickText(page, 'New subscription')
  await sleep(700)
  await clickText(page, 'Pick chats', '.el-dialog button', true)
  await overlayFits(page, `${L} 英文 Subscriptions：Pick chats`, touch)
  for (const label of ['Add group condition', 'Add contact condition']) await clickText(page, label, 'button', true)
  await clickText(page, 'More conditions', '.el-dialog summary', true)
  await overlayFits(page, `${L} 英文 Subscriptions：New subscription（带条件行）`, touch)
  await go(page, '/dashboard')
  await clickSel(page, '.lang-btn')
  await sleep(1500)
  const zhBack = await uiLang(page)
  check(zhBack.lang === 'zh-CN' && zhBack.title === '概览' && zhBack.langBtn === 'EN', `${L} 手机上点「中」切回来（顶栏「${zhBack.title}」）`)
  await page.close()
}

// ---- 手机横屏 844×390：按平板布局（图标侧栏 + 常驻顶栏），高度只有 390
{
  const page = await newPage(844, 390, true)
  const L = label(844, 390)
  await sweep(page, `${L} 横屏`, false, true, true)
  await go(page, '/chats')
  const chat = await page.evaluate(() => {
    const composer = document.querySelector('.chat-composer')?.getBoundingClientRect()
    const main = document.querySelector('.fc-main')
    return { composerBottom: Math.round(composer?.bottom ?? 0), vh: innerHeight, composerH: Math.round(composer?.height ?? 0),
      mainOverflowY: main ? main.scrollHeight - main.clientHeight : null }
  })
  check(chat.composerH > 0 && chat.composerBottom <= chat.vh && chat.mainOverflowY === 0,
    `${L} 横屏聊天页：输入区在视口内（高 ${chat.composerH}px，底 ${chat.composerBottom} / 视口 ${chat.vh}），消息区内部滚动（正文纵向溢出 ${chat.mainOverflowY}px）`)
  // 订阅表单：高度只有 390，把收起的分区全摊开——正文自己滚动，底栏的「保存」不能被挤出视口，也不跟着正文滚
  await go(page, '/subscriptions')
  await clickText(page, '新建订阅')
  await sleep(700)
  for (const label of ['添加群聊条件', '添加联系人条件']) await clickText(page, label, 'button', true)
  for (const label of ['投递设置', '更多条件', '查看 JSON']) await clickText(page, label, '.el-dialog summary', true)
  await overlayFits(page, `${L} 横屏 订阅：新建（摊开全部）`, true, false)      // 先不关：下面还要量底栏
  const foot = await page.evaluate(() => {
    const visible = (el) => el.getClientRects().length > 0 && getComputedStyle(el).visibility !== 'hidden'
    const el = [...document.querySelectorAll('.el-dialog')].filter(visible).pop()
    const save = el && [...el.querySelectorAll('.el-dialog__footer button')].find((b) => b.textContent.trim() === '保存')
    const body = el && el.querySelector('.el-dialog__body')
    const before = save && save.getBoundingClientRect()
    if (body) body.scrollTop = body.scrollHeight                 // 正文滚到底：底栏不该动
    const after = save && save.getBoundingClientRect()
    return { vh: innerHeight, top: Math.round(after?.top ?? -1), bottom: Math.round(after?.bottom ?? -1),
      moved: Math.round((after?.top ?? 0) - (before?.top ?? 0)), scrolled: Boolean(body) && body.scrollTop > 0 }
  })
  check(foot.bottom > 0 && foot.top >= 0 && foot.bottom <= foot.vh && foot.moved === 0 && foot.scrolled,
    `${L} 横屏订阅表单：正文再长「保存」也在视口里（${foot.top}→${foot.bottom} / 视口 ${foot.vh}），正文自己滚动（滚到底后底栏动了 ${foot.moved}px）`)
  await page.keyboard.press('Escape')
  await sleep(800)
  await page.close()
}
await browser.close()
await push('account.delete', { account: SEED_ACC })          // 清理：软删测试账号（消息留给 msg-check-cleanup.sql）

check(pageErrors.length === 0, `全程无脚本异常（${pageErrors.slice(0, 2).join(' | ') || '无'}）`)
console.log(fails.length ? `\n${fails.length} 项不通过` : '\n响应式巡检全部通过')
process.exit(fails.length ? 1 : 0)
