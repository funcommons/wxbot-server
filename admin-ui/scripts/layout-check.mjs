// 布局回归探针（需服务端已运行 + 已 deploy 当前构建）：
//   node scripts/layout-check.mjs [baseUrl]
//     UI_BASE=http://localhost:5173 node scripts/layout-check.mjs http://127.0.0.1:8080   # 页面取开发服务器上的
// 1–4. 聊天页 app 式定高布局没退化：composer 钉在视口底、消息区内部滚动、默认自动选中首个会话。
// 5.   版式：间距令牌有值、分区卡片与弹窗有内边距、页面骨架（页头卡片 → 筛选条 → 卡片）之间有间距；
//      概览页入库趋势图（柱宽封顶、连日期轴都在卡片里、日期轴按宽度收放、卡片头部的排法）；
//      表格里的数字列靠右对齐、等宽数字（任务页的「尝试」、消息页会话列表的「消息数」）。
// 任一项不通过 → exit 1。依赖 devDependency puppeteer-core + 本机 Chrome。
// 库里至少要有一个会话（会话行，或有消息的会话）；不假设排第一的会话有没有消息——那一步拿接口对。
import { randomUUID } from 'node:crypto'
import puppeteer from 'puppeteer-core'

const BASE = process.argv[2] || 'http://127.0.0.1:8080'
const UI = process.env.UI_BASE || BASE
const TOKEN = process.env.WXUW_ADMIN_UI_TOKEN || 'wxbot-admin-2026'
const CHROME = process.env.CHROME_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'

/** 推送一条查询、返回回执（与其它探针同一入口：只走 /v1/push）。 */
async function push(type, data) {
  const res = await fetch(`${BASE}/v1/push`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify({ messages: [{ v: 1, mid: `layout-${randomUUID()}`, type, ts: String(Date.now()), data }] }),
  })
  return (await res.json()).data?.replies?.[0] ?? {}
}

const browser = await puppeteer.launch({ executablePath: CHROME, headless: 'new', args: ['--no-sandbox'] })
const fails = []
const check = (ok, msg) => { console.log(`${ok ? 'PASS' : 'FAIL'}  ${msg}`); if (!ok) fails.push(msg) }

async function open(query) {
  const page = await browser.newPage()
  await page.setViewport({ width: 1680, height: 1050 })
  // 页面有周期轮询，networkidle 永不触发 → 等 DOM + 会话行渲染
  await page.goto(`${UI}/admin/chats?token=${TOKEN}${query}`, { waitUntil: 'domcontentloaded', timeout: 30000 })
  await page.waitForSelector('.chat-composer', { timeout: 15000 }).catch(() => {})
  await new Promise((r) => setTimeout(r, 2500))
  return page
}

const measure = (page) => page.evaluate(() => {
  const box = (sel) => {
    const el = document.querySelector(sel)
    if (!el) return null
    const r = el.getBoundingClientRect()
    return { top: Math.round(r.top), bottom: Math.round(r.bottom), h: Math.round(r.height) }
  }
  const wrap = document.querySelector('.chat-wrap')
  return {
    vpH: innerHeight,
    docScrollH: document.scrollingElement.scrollHeight,
    composer: box('.chat-composer'),
    wrap: box('.chat-wrap'),
    wrapScroll: wrap ? { st: wrap.scrollTop, sh: wrap.scrollHeight, ch: wrap.clientHeight } : null,
    activeRow: document.querySelector('.sess-item.active .sess-name')?.textContent || null,
    // 选中那一行的用户名（行上显示的可能是备注 / 昵称，拿它去问接口会 10400——接口只认用户名）
    activeUser: document.querySelector('.sess-item.active')?.dataset.user || null,
    chatTitle: document.querySelector('.wx-chat-title')?.textContent || null,
    bubbles: document.querySelectorAll('.chat-row').length,
    emptyHint: !!document.querySelector('.chat-empty'),
    activeRowCount: document.querySelectorAll('.sess-item.active').length,
    rows: [...document.querySelectorAll('.sess-item')].map((el) => el.dataset.user || ''),
  }
})

// 1) 默认进入（无深链）：应自动选中首个会话
const p1 = await open('')
const m1 = await measure(p1)
check(m1.activeRow !== null, `默认进入自动选中首个会话（${m1.activeRow ?? '未选中'}）`)
check(m1.activeRow !== null && m1.chatTitle === m1.activeRow, `聊天头部与选中会话一致（${m1.chatTitle}）`)
// 消息流与接口对得上：接口说这个会话有消息 → 页面上有气泡；说没有 → 页面显示空会话提示。
// 不写死「排第一的会话一定有消息」——那取决于库里的数据，刚建还没有消息的会话也可能排在最前。
if (m1.activeUser) {
  const listed = await push('message.list', { chat_username: m1.activeUser, limit: 50 })
  const inApi = listed.code === 0 ? (listed.data?.list?.length ?? 0) : -1
  // 有消息时还要求消息区落在最新一条上（一进来就该看到最新的，而不是停在最早加载的几条）
  const gap = m1.wrapScroll ? Math.round(m1.wrapScroll.sh - m1.wrapScroll.st - m1.wrapScroll.ch) : null
  const expected = inApi > 0 ? m1.bubbles > 0 && gap !== null && gap <= 2 : inApi === 0 ? m1.emptyHint : false
  const who = m1.activeRow === m1.activeUser ? m1.activeUser : `${m1.activeRow}（${m1.activeUser}）`
  check(expected, `消息流与接口一致（${who}：接口 ${inApi < 0 ? `取不到：${listed.code} ${listed.message ?? ''}` : `${inApi} 条`}`
    + ` / 页面 ${m1.bubbles} 条气泡${m1.emptyHint ? ' + 空会话提示' : ''}`
    + `${inApi > 0 && gap !== null ? `，离底 ${gap}px` : ''}）`)
}

// 2) 布局（两页共用同一断言）
check(m1.activeRowCount === 1, `默认: 恰好一个会话行高亮（${m1.activeRowCount} 个）`)
for (const [name, m] of [['默认', m1]]) {
  check(m.docScrollH <= m.vpH, `${name}: 文档不整页滚动（scrollH ${m.docScrollH} / 视口 ${m.vpH}）`)
  check(!!m.composer && m.composer.bottom <= m.vpH && m.composer.h > 0,
    `${name}: composer 在视口内（${m.composer ? `${m.composer.top}→${m.composer.bottom}` : '缺失'}）`)
  check(!!m.wrap && !!m.composer && m.wrap.bottom <= m.composer.top + 1,
    `${name}: 消息区在 composer 之上（wrap 底 ${m.wrap?.bottom} / composer 顶 ${m.composer?.top}）`)
}
await p1.close()

// 3) 深链到一个不在首页列表里的会话：应合成会话行置顶并选中（深链不静默失效）
//    用一个不可能存在的 username，不依赖具体数据
const GHOST = 'layout_check_ghost@chatroom'
const p3 = await open(`&chat=${encodeURIComponent(GHOST)}`)
const m3 = await measure(p3)
check(m3.activeRowCount === 1 && m3.chatTitle === GHOST,
  `深链到列表外会话仍选中（title=${m3.chatTitle}，高亮 ${m3.activeRowCount} 行）`)
check(m3.rows[0] === GHOST, `合成行置顶（首行=${m3.rows[0]}）`)
check(!!m3.composer && m3.composer.bottom <= m3.vpH, '深链: composer 仍在视口内')
await p3.close()

// 4) 切筛选：当前会话不在新列表时，应回落到新列表首个会话（恰好一个高亮），
//    不能停在列表里已不可见的会话上。点「单聊」后当前若是群聊则必然触发回落。
const p4 = await open('')
const kindOf = (page) => page.evaluate(() => {
  const el = document.querySelector('.sess-item.active')
  return el ? (el.dataset.user.endsWith('@chatroom') ? 'group' : 'direct') : null
})
const before = await kindOf(p4)
// 选一个与当前会话类型相反的筛选项，保证触发回落
const target = before === 'group' ? 'direct' : 'group'
const picked = await p4.evaluate((want) => {
  const items = [...document.querySelectorAll('.fc-segmented__item')]
  const hit = items.find((el) => (el.dataset.value || el.textContent.trim()) === want
    || el.textContent.trim() === (want === 'group' ? '群聊' : '单聊'))
  if (!hit) return false
  hit.click()
  return true
}, target)
check(picked, `切筛选: 找到「${target}」分段项`)
await new Promise((r) => setTimeout(r, 2500))
const m4 = await measure(p4)
const after = await kindOf(p4)
check(m4.activeRowCount === 1, `切筛选后恰好一个高亮（${m4.activeRowCount} 个）`)
check(after === target, `切筛选后选中会话类型为 ${target}（实际 ${after}，用户 ${m4.activeRow}）`)
check(!!m4.composer && m4.composer.bottom <= m4.vpH, '切筛选后 composer 仍在视口内')
await p4.close()

// 5) 版式：间距令牌、分区内边距、页面骨架的间距、弹窗的内边距
//    Fc SDK 的组件按 --space-* 令牌取值、FcSection 的内边距由宿主在 .fc-main .fc-section 上给。这两样一缺，
//    令牌不存在时 var() 整条声明失效——所有分区卡片、弹窗 / 抽屉的头体脚都是 0 内边距（标题贴着卡片边角、
//    表格顶着边框、分页条最右边的字被切掉）。这里量的是计算出来的值，不是「看着差不多」。
{
  const wait = (ms) => new Promise((r) => setTimeout(r, ms))
  const box = (page, sel) => page.evaluate((s) => {
    const el = [...document.querySelectorAll(s)].find((x) => x.getClientRects().length)
    if (!el) return null
    const r = el.getBoundingClientRect()
    const cs = getComputedStyle(el)
    return { top: Math.round(r.top), bottom: Math.round(r.bottom), pt: cs.paddingTop, pl: cs.paddingLeft }
  }, sel)
  const openPage = async (path, w, h) => {
    const page = await browser.newPage()
    await page.setViewport({ width: w, height: h, isMobile: w < 768, hasTouch: w < 1024 })
    await page.goto(`${UI}/admin${path}?token=${TOKEN}`, { waitUntil: 'domcontentloaded', timeout: 30000 })
    await wait(2200)
    return page
  }
  for (const [tag, w, h, pad] of [['桌面', 1440, 900, '16px'], ['手机', 390, 844, '12px']]) {
    const page = await openPage('/dashboard', w, h)
    await page.waitForSelector('.stat-value', { timeout: 15000 }).catch(() => {})
    const header = await box(page, '.app-page > .fc-section')
    const grid = await box(page, '.stat-grid')
    const tile = await box(page, '.stat-grid > .fc-section')
    const tableCard = await box(page, '.stat-grid + .fc-section')
    const tokens = await page.evaluate(() => ['--space-sm', '--space-md', '--space-lg']
      .map((v) => getComputedStyle(document.documentElement).getPropertyValue(v).trim()))
    check(tokens.join(' ') === '8px 12px 16px', `${tag} 间距令牌有值（--space-sm / md / lg = ${tokens.join(' / ') || '空'}）`)
    check(header?.pt === pad && header?.pl === pad, `${tag} 页头卡片有内边距（${header?.pt} / ${header?.pl}，应为 ${pad}）`)
    check(tile?.pt === '12px' && tile?.pl === '12px', `${tag} 统计卡有内边距（${tile?.pt} / ${tile?.pl}，应为 12px）`)
    const gap1 = header && grid ? grid.top - header.bottom : null
    const gap2 = grid && tableCard ? tableCard.top - grid.bottom : null
    const want = w < 768 ? 12 : 16
    check(gap1 === want && gap2 === want,
      `${tag} 概览页「页头卡片 → 统计卡 → 趋势卡片」的间距（${gap1}px / ${gap2}px，应为 ${want}px）`)
    check(tableCard?.pt === pad && tableCard?.pl === pad, `${tag} 趋势卡片有内边距（${tableCard?.pt} / ${tableCard?.pl}，应为 ${pad}）`)

    // 入库趋势图（统计卡下面那一张）：柱宽一律封顶 24px；画图区 + 日期轴都在卡片里，不出内滚动；
    // 日期轴跟着卡片宽度收放（桌面 14 个全标，手机只标首、尾、中间一天）；手机上图例与视图切换独占一行
    await page.waitForSelector('.ingest-trend .trend-col', { timeout: 15000 }).catch(() => {})
    const trend = await page.evaluate(() => {
      const card = document.querySelector('.ingest-trend')
      if (!card) return null
      const r = (el) => el.getBoundingClientRect()
      const bars = [...card.querySelectorAll('.trend-bar')].map((b) => Math.round(r(b).width))
      const labels = [...card.querySelectorAll('.trend-xlabel')]
      const tools = r(card.querySelector('.trend-tools'))
      const title = r(card.querySelector('.trend-title'))
      const body = r(card.querySelector('.fc-section__body'))
      return {
        bars,
        labels: labels.length,
        visible: labels.filter((l) => getComputedStyle(l).visibility !== 'hidden').length,
        noInnerScroll: card.scrollHeight === card.clientHeight && card.scrollWidth === card.clientWidth,
        plotH: Math.round(r(card.querySelector('.trend-plot')).height),
        toolsInside: Math.round(tools.right) <= Math.round(body.right) + 1 && Math.round(tools.left) >= Math.round(body.left) - 1,
        sameRow: Math.abs(tools.top + tools.height / 2 - (title.top + title.height / 2)) < 24,
        toolsFullWidth: Math.abs(tools.width - body.width) <= 1,
        gap: Math.round(r(card.querySelector('.trend-frame')).top - r(card.querySelector('.trend-head')).bottom),
      }
    })
    const narrow = w < 768
    check(!!trend && trend.bars.length === 14 && trend.bars.every((x) => x > 0 && x <= 24) && new Set(trend.bars).size === 1,
      `${tag} 入库趋势图 14 根柱，柱宽一律 ${trend?.bars[0]}px（不超过 24）`)
    check(!!trend && trend.noInnerScroll && trend.plotH === (narrow ? 132 : 168),
      `${tag} 趋势图画图区 ${trend?.plotH}px 高，连日期轴都在卡片里、没有内滚动`)
    check(!!trend && trend.labels === 14 && trend.visible === (narrow ? 3 : 14),
      `${tag} 趋势图日期轴标了 ${trend?.visible} / ${trend?.labels} 个日期（应为 ${narrow ? 3 : 14}）`)
    check(!!trend && trend.toolsInside && (narrow ? trend.toolsFullWidth && !trend.sameRow : trend.sameRow && !trend.toolsFullWidth)
      && trend.gap === (narrow ? 12 : 20),
      `${tag} 趋势图卡片头部的排法（${narrow ? '图例与视图切换独占一行' : '图例与视图切换在标题同一行的右侧'}；头与图表间距 ${trend?.gap}px）`)
    if (w < 768) {
      const cols = await page.evaluate(() => getComputedStyle(document.querySelector('.stat-grid')).gridTemplateColumns.split(' ').length)
      check(cols === 2, `${tag} 统计卡排两列（实际 ${cols} 列）`)
    }
    await page.close()
  }
  // 列表页的骨架：页头卡片 → 筛选条 16px，筛选条 → 表格卡片 12px
  const tasks = await openPage('/tasks', 1440, 900)
  const th = await box(tasks, '.app-page > .fc-section')
  const tf = await box(tasks, '.app-page > .fc-filter-bar')
  const tc = await box(tasks, '.app-page > .fc-filter-bar + .fc-section')
  check(th && tf && tc && tf.top - th.bottom === 16 && tc.top - tf.bottom === 12,
    `桌面 列表页「页头卡片 → 筛选条 → 表格卡片」的间距（${th && tf ? tf.top - th.bottom : '?'}px / ${tf && tc ? tc.top - tf.bottom : '?'}px，应为 16px / 12px）`)

  // 数字列全站一个口径：数量、次数这类用来比较大小的数字靠右对齐、用等宽数字（列上写 align="right" class-name="num"），
  // 上下两行的数位对得齐；标识性的数字（ID、HTTP 状态码、local_id）不在此列，照旧靠左。
  // 按表头文字找列：表头和每一个单元格都靠右，字形是等宽数字
  const numCol = (page, header) => page.evaluate((want) => {
    const th = [...document.querySelectorAll('.el-table__header th')]
      .find((el) => el.querySelector('.cell')?.textContent.trim() === want)
    if (!th) return { found: false, rows: 0, head: false, body: false, sample: '' }
    const index = [...th.parentElement.children].indexOf(th)
    const cells = [...document.querySelectorAll('.el-table__body tr')].map((tr) => tr.children[index]).filter(Boolean)
    const right = (td) => td.classList.contains('is-right')
    const tabular = (td) => getComputedStyle(td.querySelector('.cell')).fontVariantNumeric.includes('tabular-nums')
    return {
      found: true, rows: cells.length,
      head: right(th) && tabular(th),
      body: cells.length > 0 && cells.every((td) => right(td) && tabular(td)),
      sample: cells[0]?.textContent.trim() ?? '',
    }
  }, header)
  await tasks.waitForSelector('.el-table__body tr td.is-right', { timeout: 15000 }).catch(() => {})
  const attemptCol = await numCol(tasks, '尝试')
  check(attemptCol.found && attemptCol.head && attemptCol.body,
    `桌面 任务页的数字列「尝试」靠右对齐、等宽数字（${attemptCol.rows} 行，如「${attemptCol.sample}」）`)
  await tasks.close()
  const msgs = await openPage('/messages', 1440, 900)
  await msgs.waitForSelector('.el-table__body tr td.is-right', { timeout: 15000 }).catch(() => {})
  const countCol = await numCol(msgs, '消息数')
  check(countCol.found && countCol.head && countCol.body,
    `桌面 消息页会话列表的数字列「消息数」靠右对齐、等宽数字（${countCol.rows} 行，如「${countCol.sample}」）`)
  await msgs.close()
  // 弹窗：头 / 体 / 脚都有内边距
  const dlg = await openPage('/tokens', 1440, 900)
  await dlg.waitForSelector('.el-table__body tr', { timeout: 15000 }).catch(() => {})
  const opened = await dlg.evaluate(() => {
    const btn = [...document.querySelectorAll('button')].find((b) => b.getClientRects().length && b.textContent.includes('注册账号'))
    if (btn) { btn.click(); return true }
    return false
  })
  await wait(900)
  const pads = await dlg.evaluate(() => ['.el-dialog__header', '.el-dialog__body', '.el-dialog__footer'].map((s) => {
    const el = [...document.querySelectorAll(s)].find((x) => x.getClientRects().length)
    return el ? parseFloat(getComputedStyle(el).paddingTop) || 0 : -1
  }))
  check(opened && pads.join(',') === '12,16,12', `桌面 弹窗「注册账号」的头 / 体 / 脚有内边距（${pads.join(' / ')}px，应为 12 / 16 / 12）`)
  await dlg.close()
}
await browser.close()

console.log(fails.length ? `\n${fails.length} 项不通过` : '\n布局回归全部通过')
process.exit(fails.length ? 1 : 0)
