// 重拍 README 里的管理台截图（真实浏览器 + 已运行的服务端）：
//   node scripts/readme-shots.mjs [baseUrl]
//     UI_BASE=http://localhost:5173 node scripts/readme-shots.mjs http://127.0.0.1:8080   # 开发服务器上的页面
//     node scripts/readme-shots.mjs --only=subscriptions                                     # 只重拍一部分（文件名或页面名）
// 覆盖 ../docs/screenshots/ 下的 png。依赖 devDependency puppeteer-core + 本机 Chrome。
//
// 截图进 README、随仓库公开，所以页面里只许出现演示数据。脚本先造一套（账号 wxid_demo_shop、五个联系人（名字取得偏一些：常见的「张三 / 李四」很容易和库里的真实昵称撞上）、三个群、
// 二十来条消息、消费者 demo_order_bot 和它的一棵订阅、几个任务，全部 demo_ 前缀），再把每个页面筛到只剩演示数据：
// 聊天页按账号筛，通讯录和任务页用搜索框，订阅页按消费者筛，概览页靠「最近摄入批次」只列最新八条——演示消息刚入库，
// 八条都是演示的。拍完经接口删掉能删的（订阅 / 消费者 / 账号）；任务、关系层和消息没有删除接口，留给
// scripts/msg-check-cleanup.sql 按前缀清——所以重拍前后都清一次库（README 里本来就要求）。
//
// 三道保险，任何一道不过就中止、不出图：
//   ① 拍之前把库里现有的真实标识（账号、联系人、群、会话、消费者、订阅的用户名 / 别名 / 昵称 / 备注 / 名称）记下来；
//   ② 每个页面筛完、截图之前，检查页面文字里没有出现任何一个真实标识、页面上没有外链图片（真实头像都是外链）；
//   ③ 订阅页筛完必须恰好一行。
//
// 演示消息入库时照常会过一遍订阅匹配（入库钩子不看消息新旧）。本机库里有一条不分账号的关键字订阅 {keyword:"1"}，
// 所以演示消息的正文都不含字符「1」。别的机器上有覆盖到演示会话的订阅时，这些消息会进它的投递队列——清库脚本会把
// 演示消息的投递行连同消息一起删掉。入库时间造在好几天前：不产生新消息事件（开着的页面不会被刷到），也进不了补扫窗口。
import puppeteer from 'puppeteer-core'
import { randomUUID, createHash } from 'node:crypto'
import { resolve, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'

const BASE = process.argv.slice(2).find((a) => !a.startsWith('--')) || 'http://127.0.0.1:8080'
const ONLY = (process.argv.find((a) => a.startsWith('--only=')) ?? '').slice('--only='.length)
const UI = process.env.UI_BASE || BASE
const TOKEN = process.env.WXUW_ADMIN_UI_TOKEN || 'wxbot-admin-2026'
const CHROME = process.env.CHROME_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe'
const OUT = process.env.SHOT_DIR ? resolve(process.env.SHOT_DIR) : resolve(dirname(fileURLToPath(import.meta.url)), '../../docs/screenshots')
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
setTimeout(() => { console.log('看门狗：截图超时'); process.exit(2) }, 5 * 60_000).unref()

/** pick：聊天页点进排在最前面（最新一条消息最近）的那个会话。subscription*：订阅页的三张，见 openSubscriptionForm。 */
const shots = [
  { page: 'tokens', theme: 'light', w: 1440, h: 900, file: 'accounts.png' },
  { page: 'dashboard', theme: 'light', w: 1440, h: 900, file: 'dashboard.png' },
  { page: 'dashboard', theme: 'dark', w: 1440, h: 900, file: 'dashboard-dark.png' },
  { page: 'chats', theme: 'light', w: 1680, h: 1050, file: 'chats.png', pick: true },
  { page: 'chats', theme: 'dark', w: 1680, h: 1050, file: 'chats-dark.png', pick: true },
  { page: 'contacts', theme: 'light', w: 1440, h: 900, file: 'contacts.png' },
  { page: 'tasks', theme: 'light', w: 1440, h: 900, file: 'tasks-en.png', locale: 'en-US' },
  { page: 'chats', theme: 'light', w: 390, h: 844, file: 'mobile-chats.png', mobile: true },
  { page: 'chats', theme: 'light', w: 390, h: 844, file: 'mobile-chat.png', mobile: true, pick: true },
  { page: 'contacts', theme: 'light', w: 390, h: 844, file: 'mobile-contacts.png', mobile: true },
  { page: 'subscriptions', theme: 'light', w: 1440, h: 900, file: 'subscriptions.png', subscriptionForm: true },
  { page: 'subscriptions', theme: 'light', w: 1440, h: 900, file: 'subscriptions-picker.png', subscriptionPicker: true },
  { page: 'subscriptions', theme: 'light', w: 390, h: 844, file: 'mobile-subscriptions.png', mobile: true, subscriptionForm: true },
]

/** 推送一条消息，返回回执（失败不抛：造数 / 清理的回执由调用方看 code）。 */
async function push(type, data, authorization = `Bearer ${TOKEN}`) {
  const res = await fetch(`${BASE}/v1/push`, {
    method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: authorization },
    body: JSON.stringify({ messages: [{ v: 1, mid: `readme-${randomUUID()}`, type, ts: String(Date.now()), data }] }),
  })
  return (await res.json()).data?.replies?.[0] ?? {}
}

// ---------------------------------------------------------------- 演示数据

const A = 'wxid_demo_shop'                       // 演示账号：一个网店的小助手
const DEMO = {
  account: A,
  consumer: 'demo_order_bot',
  contacts: [
    { username: 'demo_linwanqing', nick_name: '林晚晴', remark: 'VIP林总', alias: 'lwq_demo' },
    { username: 'demo_zhouzimo', nick_name: '周子墨' },
    { username: 'demo_shenzhiyuan', nick_name: '沈知远', remark: '发货问题' },
    { username: 'demo_guqinghe', nick_name: '顾清和' },
    { username: 'demo_sunianan', nick_name: '苏念安', remark: '退货' },
  ],
  groups: [
    { username: 'demo_orders@chatroom', display_name: '包邮订单交流群', members: ['demo_linwanqing', 'demo_zhouzimo', 'demo_shenzhiyuan'] },
    { username: 'demo_after@chatroom', display_name: '售后处理群', members: ['demo_shenzhiyuan', 'demo_sunianan'] },
    { username: 'demo_fans@chatroom', display_name: '粉丝交流群', members: ['demo_guqinghe', 'demo_sunianan', 'demo_zhouzimo'] },
  ],
  /** 会话（按最近一条消息从新到旧）：第一个是聊天页截图点进去的那个。 */
  chats: [
    { username: 'demo_orders@chatroom', is_group: true, display_name: '包邮订单交流群' },
    { username: 'demo_fans@chatroom', is_group: true, display_name: '粉丝交流群' },
    { username: 'demo_after@chatroom', is_group: true, display_name: '售后处理群' },
    { username: 'demo_linwanqing', is_group: false, display_name: '林晚晴' },
    { username: 'demo_zhouzimo', is_group: false, display_name: '周子墨' },
  ],
}

const TEXT = ['1', '文本'], PICTURE = ['3', '图片'], VIDEO = ['43', '视频']
/** 消息脚本：[几天前, 时, 分, 会话, 发消息的人, 类型, 正文]。都在好几天前；正文不含字符「1」。 */
const SCRIPT = [
  [4, 21, 10, 'demo_zhouzimo', 'demo_zhouzimo', TEXT, '在吗'],
  [4, 21, 12, 'demo_zhouzimo', A, TEXT, '在的，请讲。'],
  [4, 21, 15, 'demo_zhouzimo', 'demo_zhouzimo', TEXT, '优惠券怎么叠加？'],
  [4, 21, 16, 'demo_zhouzimo', A, TEXT, '先领店铺券，结算时会和平台的满减自动叠加。'],
  [3, 10, 5, 'demo_orders@chatroom', 'demo_linwanqing', TEXT, '刚下的订单什么时候发货？'],
  [3, 10, 12, 'demo_orders@chatroom', A, TEXT, '今天下午统一出库，江浙沪隔天到。'],
  [3, 10, 20, 'demo_orders@chatroom', 'demo_zhouzimo', TEXT, '包邮活动到本周几结束？'],
  [3, 10, 21, 'demo_orders@chatroom', A, TEXT, '活动持续到周日，全场满两件包邮。'],
  [2, 9, 40, 'demo_orders@chatroom', 'demo_shenzhiyuan', PICTURE, '[图片]'],
  [2, 9, 41, 'demo_orders@chatroom', A, TEXT, '收到了，这款现在有货，可以直接拍。'],
  [2, 15, 0, 'demo_after@chatroom', 'demo_shenzhiyuan', TEXT, '收到的包裹外盒有点压瘪，能换一个吗？'],
  [2, 15, 3, 'demo_after@chatroom', A, TEXT, '可以，拍张照片发我，今天给您补发。'],
  [2, 15, 10, 'demo_after@chatroom', 'demo_shenzhiyuan', PICTURE, '[图片]'],
  [2, 18, 30, 'demo_linwanqing', 'demo_linwanqing', TEXT, '周年庆活动什么时候开始？'],
  [2, 18, 31, 'demo_linwanqing', A, TEXT, '周五早上十点，敬请留意。'],
  [1, 12, 0, 'demo_fans@chatroom', 'demo_sunianan', TEXT, '新品什么时候上架？'],
  [1, 12, 5, 'demo_fans@chatroom', A, TEXT, '下周三，会员可以提前一天买。'],
  [1, 20, 2, 'demo_orders@chatroom', 'demo_linwanqing', TEXT, '晚上好，昨天的订单已经收到，包装很稳。'],
  [1, 20, 3, 'demo_orders@chatroom', A, TEXT, '感谢支持，有问题随时找我们。'],
  [1, 20, 15, 'demo_orders@chatroom', 'demo_zhouzimo', VIDEO, '[视频]'],
  [1, 20, 16, 'demo_orders@chatroom', A, TEXT, '开箱视频拍得真好，想征得同意后转发到店铺主页。'],
]
/** 任务页截图用的任务：建完立刻取消，谁也领不走。不发 SEND_MESSAGE（真实的 wxbot-helper 领到了会去开聊天窗口）。 */
const TASKS = [
  ['SYNC_MESSAGES', '{"scope":"incremental"}'], ['SYNC_RELATIONS', '{"reason":"members changed"}'],
  ['SYNC_MESSAGES', '{"scope":"full"}'], ['PROBE', '{}'], ['SYNC_RELATIONS', '{"reason":"new labels"}'],
]

const isDemo = (s) => typeof s !== 'string' || s === '' || s.includes('demo_')

/**
 * 造演示数据。已经在库里的（上一回没清干净）直接复用。返回清理函数（删订阅、消费者、账号；任务已取消，留给清库脚本）。
 */
async function seedDemo() {
  const must = (reply, what) => {
    if (reply.code !== 0) throw new Error(`造数失败：${what} → ${reply.code} ${reply.message ?? ''}`)
  }
  const accounts = await push('account.list', { page: 1, page_size: 200 })
  if (!(accounts.data?.list ?? []).some((a) => a.account === DEMO.account)) {
    must(await push('account.create', { account: DEMO.account, wxid: DEMO.account }), 'account.create')
  }
  const issued = await push('token.issue', { account: DEMO.account, ttl_seconds: 3600 })
  const auth = `Bearer ${issued.data?.access_token ?? ''}`
  must(await push('relation.report', {
    account: DEMO.account,
    contacts: DEMO.contacts.map((c) => ({ ...c, source: 'CONTACT' })),
    groups: DEMO.groups.map((g) => ({ username: g.username, display_name: g.display_name, member_count: g.members.length + 1 })),
    group_members: DEMO.groups.flatMap((g) => [
      ...g.members.map((m) => ({ group_username: g.username, member_username: m })),
      { group_username: g.username, member_username: DEMO.account, is_owner: true }]),
    labels: [], label_members: [],
    conversations: DEMO.chats,
  }, auth), 'relation.report')

  // 消息：同一个会话、同一天的并成一批上报，一批最多三条（一批 = 概览页「最近摄入批次」里的一行；那一栏列最新八条，
  // 演示的批次要多于八个才盖得住真实账号的批次）；local_id 全局唯一
  const groups = new Map()
  SCRIPT.forEach(([days, chat], i) => {
    const key = `${chat}|${days}`
    if (!groups.has(key)) groups.set(key, [])
    groups.get(key).push(i)
  })
  const batches = [...groups.values()].flatMap((indexes) => {
    const out = []
    for (let i = 0; i < indexes.length; i += 3) out.push(indexes.slice(i, i + 3))
    return out
  })
  let seq = 0
  for (const indexes of batches) {
    const localIds = indexes.map(() => 950000 + (seq++))
    const createdAt = (i) => { const d = new Date(Date.now() - SCRIPT[i][0] * 86_400_000); d.setHours(SCRIPT[i][1], SCRIPT[i][2], 0, 0); return Math.floor(d.getTime() / 1000) }
    const reply = await push('message.report', {
      account: DEMO.account, batch_ref: `demo_readme_${seq}`,
      chats: [{
        chat_username: SCRIPT[indexes[0]][3],
        cursor: { shard: 'db/MSG0.db', max_local_id: localIds[localIds.length - 1], max_sort_seq: localIds[localIds.length - 1] * 10 },
        messages: indexes.map((i, k) => ({
          shard: 'db/MSG0.db', local_id: localIds[k], sort_seq: localIds[k] * 10, create_time_raw: createdAt(i),
          type_code: SCRIPT[i][5][0], type_name: SCRIPT[i][5][1], sender_username: SCRIPT[i][4], body: SCRIPT[i][6],
          content_sha256: createHash('sha256').update(`demo:${i}:${SCRIPT[i][6]}`).digest('hex'), is_revoked: false, attachments: [],
        })),
      }],
    }, auth)
    must(reply, 'message.report')
  }

  const consumers = await push('consumer.list', { page: 1, page_size: 200 })
  let consumer = (consumers.data?.list ?? []).find((c) => c.name === DEMO.consumer)
  if (!consumer) consumer = (await push('consumer.create', { name: DEMO.consumer, enable_poll: true })).data
  const FILTER = { chats: ['demo_zhouzimo'], groups: [{ name: '订单*' }], contacts: [{ remark: 'VIP*' }], keyword: '订单' }
  const sub = await push('subscription.create', {
    consumer_id: String(consumer.id), name: '订单群消息', delivery_mode: 'POLL', filter: FILTER,
  })
  must(sub, 'subscription.create')
  const subId = String(sub.data?.subscription?.id ?? '')
  if (sub.data?.already_exists) {
    await push('subscription.update', { subscription_id: subId, name: '订单群消息', delivery_mode: 'POLL', filter: FILTER })
  }
  // 订阅建完是启用的：截图期间不让任何消息派给这个马上要删的消费者，建完立刻停用
  must(await push('subscription.update', { subscription_id: subId, enabled: 0 }), 'subscription.update')

  for (const [taskType, payload] of TASKS) {
    const task = await push('task.create', { task_type: taskType, account: DEMO.account, payload })
    must(task, `task.create ${taskType}`)
    must(await push('task.cancel', { task_id: String(task.data?.task_id ?? '') }), `task.cancel ${taskType}`)
  }
  // 账号页截图需要真实运行证据：心跳声明能力 + 一次空任务拉取（此时演示任务都已取消），不是 refresh token。
  must(await push('heartbeat.report', {
    account: DEMO.account, hostname: 'demo-helper-host', client_version: 'demo', wechat_version: 'demo',
    db_ok: true, db_size_bytes: 268435456, task_mode: 'hybrid', task_types: ['SEND_MESSAGE', 'PROBE'],
    heartbeat_interval_seconds: 10,
  }, auth), 'heartbeat.report')
  const pulled = await fetch(`${BASE}/v1/pull`, {
    method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: auth },
    body: JSON.stringify({ stream: 'task', wait_ms: 0, filter: { task_types: ['SEND_MESSAGE', 'PROBE'] } }),
  }).then((r) => r.json())
  if (pulled.code !== 0) throw new Error(`演示账号空任务拉取失败：${pulled.code}`)
  console.log(`演示数据：账号 ${DEMO.account}，${DEMO.contacts.length} 个联系人，${DEMO.groups.length} 个群，${SCRIPT.length} 条消息（${batches.length} 批），`
    + `消费者 ${DEMO.consumer}，订阅 ${subId}，任务 ${TASKS.length} 个（已取消）`)
}

/**
 * 收尾（造数中途失败了也会走到）：先把演示账号名下还待领取的任务取消掉——任务留在待领取状态，开了任务模式的
 * wxbot-helper 会去领；再删演示的订阅 / 消费者 / 账号。关系层和消息没有删除接口，留给 msg-check-cleanup.sql。
 */
async function cleanupDemo() {
  const tasks = (await push('task.list', { account: DEMO.account, page: 1, page_size: 100 })).data?.list ?? []
  let cancelled = 0
  for (const t of tasks) {
    if ((t.status === 'PENDING' || t.status === 'DISPATCHED') && (await push('task.cancel', { task_id: String(t.id) })).code === 0) cancelled++
  }
  const codes = []
  const consumers = (await push('consumer.list', { page: 1, page_size: 200 })).data?.list ?? []
  for (const c of consumers.filter((x) => x.name === DEMO.consumer)) {
    const subs = (await push('subscription.list', { consumer_id: String(c.id), page: 1, page_size: 100 })).data?.list ?? []
    for (const s of subs) codes.push((await push('subscription.delete', { subscription_id: String(s.id) })).code)
    codes.push((await push('consumer.delete', { consumer_id: String(c.id) })).code)
  }
  codes.push((await push('account.delete', { account: DEMO.account })).code)
  console.log(`清理演示数据（接口）：任务 ${tasks.length} 个、其中待领取的取消了 ${cancelled} 个；删除回执 ${codes.join(' / ')}`)
  if (codes.some((c) => c !== 0)) throw new Error(`清理演示数据没删干净：${codes.join(' / ')}`)
}

/**
 * 库里现有的真实标识：账号、联系人、群、会话、消费者、订阅的用户名 / 别名 / 昵称 / 备注 / 显示名 / 名称。
 * 演示数据整行不算——上一回没清干净的演示行，备注、订阅名这些字段本身不带 demo_ 前缀。
 * 四个字符及以上的才拿来查页面：两三个字的昵称容易和界面文字撞车，而真实的一行总带着四字符以上的用户名，查得到。
 * 短的单独列出来给人看一眼。
 */
async function realIdentifiers() {
  const out = new Set()
  const add = (...vals) => vals.forEach((v) => { if (typeof v === 'string' && v.trim()) out.add(v.trim()) })
  const pages = async (type, size = 100) => {
    const all = []
    for (let page = 1; page < 50; page++) {
      const data = (await push(type, { page, page_size: size })).data ?? {}
      const list = data.list ?? []
      all.push(...list)
      if (list.length < size || all.length >= Number(data.total ?? 0)) break
    }
    return all
  }
  const consumers = await pages('consumer.list')
  const demoConsumers = new Set(consumers.filter((c) => isDemo(c.name)).map((c) => String(c.id)))
  for (const a of await pages('account.list')) if (!isDemo(a.account)) add(a.account, a.wxid, a.nick_name, a.remark)
  for (const c of await pages('contact.list')) if (!isDemo(c.username) && !isDemo(c.account)) add(c.username, c.alias, c.nick_name, c.remark)
  for (const c of await pages('chat.list')) if (!isDemo(c.username)) add(c.username, c.nick_name, c.remark, c.display_name)
  for (const c of consumers) if (!isDemo(c.name)) add(c.name)
  for (const s of await pages('subscription.list')) {
    if (!demoConsumers.has(String(s.consumer_id)) && !isDemo(s.name)) add(s.name)
  }
  return { check: [...out].filter((s) => s.length >= 4), short: [...out].filter((s) => s.length < 4) }
}

// ---------------------------------------------------------------- 页面操作

/** 往页面上第一个可见的 input 里打字（原生 setter，v-model 照常收到）；给 label 时按 aria-label 精确匹配，
 *  找不到就返回 false（宁可报错也不落到别的控件上——tasks-en 那张截图的下拉展开，就是兜底把字打进了
 *  「微信号」下拉的过滤框、顺带把面板点开了）。 */
const typeInto = (page, scope, text, label = null) => page.evaluate(({ scope, text, label }) => {
  const roots = [...document.querySelectorAll(scope)]
  const input = roots
    .flatMap((root) => [...root.querySelectorAll(label ? `input[aria-label="${label}"]` : 'input')])
    .find((n) => n.getClientRects().length)
    ?? (label ? null : [...document.querySelectorAll(`${scope} input`)].find((n) => n.getClientRects().length))
  if (!input) return false
  Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(input, text)
  input.dispatchEvent(new Event('input', { bubbles: true }))
  return true
}, { scope, text, label })
/** typeInto 的等待版：输入框渲染有时晚于进页等待（en 资源分块加载），最多等 6 秒。 */
const typeIntoWait = async (page, scope, text, label = null) => {
  for (let i = 0; i < 20; i++) {
    if (await typeInto(page, scope, text, label)) return true
    await sleep(300)
  }
  return false
}
/** 打开 scope 里第一个下拉并点文字含 text 的选项。 */
const pickOption = async (page, scope, text) => {
  await page.evaluate((scope) => {
    const root = [...document.querySelectorAll(scope)].find((n) => n.getClientRects().length)
    const wrapper = root && (root.matches('.el-select') ? root : root.querySelector('.el-select'))
    ;(wrapper && (wrapper.querySelector('.el-select__wrapper') ?? wrapper))?.click()
  }, scope)
  await sleep(500)
  return page.evaluate((text) => {
    const item = [...document.querySelectorAll('.el-select-dropdown__item')]
      .find((n) => n.getClientRects().length && n.textContent.includes(text))
    item?.click()
    return Boolean(item)
  }, text)
}
/** 弹窗里按 aria-label 找输入框，用原生 setter 换掉内容（v-model 照常收到）。 */
const setByLabel = (page, cls, label, text) => page.evaluate(({ cls, label, text }) => {
  const dlg = [...document.querySelectorAll(`.el-dialog${cls}`)].find((x) => x.getClientRects().length && x.offsetWidth > 0)
  const input = dlg && dlg.querySelector(`input[aria-label="${label}"]`)
  if (!input) return false
  Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(input, text)
  input.dispatchEvent(new Event('input', { bubbles: true }))
  return true
}, { cls, label, text })
/** 弹窗里点文字正好是 text 的按钮。 */
const clickIn = (page, cls, text) => page.evaluate(({ cls, text }) => {
  const dlg = [...document.querySelectorAll(`.el-dialog${cls}`)].find((x) => x.getClientRects().length && x.offsetWidth > 0)
  const b = dlg && [...dlg.querySelectorAll('button')].find((x) => x.textContent.trim() === text)
  b?.click()
  return Boolean(b)
}, { cls, text })

/** 扫一遍视口里（截图截得到的地方）的文字与外链图片，返回命中的真实标识与外链图。 */
const scanScreen = (page, ids) => page.evaluate((ids) => {
    const vw = innerWidth, vh = innerHeight
    const onScreen = (r) => r.width > 0 && r.height > 0 && r.bottom > 0 && r.top < vh && r.right > 0 && r.left < vw
    // 祖先里有滚动容器、被它裁掉了的，也算不在屏幕上
    const clippedOut = (r, node) => {
      for (let el = node.parentElement; el && el !== document.body; el = el.parentElement) {
        const cs = getComputedStyle(el)
        if (cs.overflowX === 'visible' && cs.overflowY === 'visible') continue
        const er = el.getBoundingClientRect()
        if (er.bottom <= 0 || er.top >= vh || r.bottom <= er.top || r.top >= er.bottom || r.right <= er.left || r.left >= er.right) return true
      }
      return false
    }
    const hit = new Set()
    const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT)
    for (let n = walker.nextNode(); n; n = walker.nextNode()) {
      const text = n.nodeValue
      if (!text || !text.trim()) continue
      const range = document.createRange()
      range.selectNodeContents(n)
      const r = range.getBoundingClientRect()
      if (!onScreen(r) || clippedOut(r, n)) continue
      for (const id of ids) if (text.includes(id)) hit.add(id)
    }
    const origin = location.origin
    const images = [...document.images]
      .filter((img) => onScreen(img.getBoundingClientRect()))
      .map((img) => img.currentSrc || img.src)
      .filter((src) => src && !src.startsWith('data:') && !src.startsWith(origin))
    return { hit: [...hit], images }
  }, ids)

/**
 * 保险 ②：视口里不许出现任何真实标识，也不许有外链图片（真实头像是外链；演示联系人没有头像，FcAvatar 画的是姓名首字）。
 * 筛选是异步的（搜索有 300ms 防抖、列表在途），扫到脏数据先等它把筛选结果换上来（最多 6 秒），还脏才抛——不出图。
 */
async function assertDemoOnly(page, real, file) {
  let found = await scanScreen(page, real)
  for (let i = 0; (found.hit.length || found.images.length) && i < 20; i++) {
    await sleep(300)
    found = await scanScreen(page, real)
  }
  if (found.hit.length || found.images.length) {
    throw new Error(`${file}：视口里有非演示数据——文字 ${JSON.stringify(found.hit.slice(0, 8))}，外链图片 ${JSON.stringify(found.images.slice(0, 4))}`)
  }
}

/** 把页面筛到只剩演示数据（每个页面用自己的筛法），再过保险 ②。 */
async function scopeToDemo(page, s, real) {
  if (s.page === 'chats') {
    if (!(await pickOption(page, '.wx-list-meta', DEMO.account))) throw new Error(`${s.file}：聊天页的账号下拉里没找到 ${DEMO.account}`)
    await sleep(2200)
  } else if (s.page === 'contacts') {
    if (!(await typeIntoWait(page, '.fc-filter-bar', 'demo_', '搜索 用户名 / 别名 / 昵称 / 备注'))) throw new Error(`${s.file}：通讯录页没找到搜索框`)
    await sleep(1800)
  } else if (s.page === 'tasks') {
    if (!(await typeIntoWait(page, '.fc-filter-bar', DEMO.account, String(s.locale ?? '').startsWith('en') ? 'Search' : '搜索'))) throw new Error(`${s.file}：任务页没找到搜索框`)
    await sleep(600)
    // 演示任务建完就取消了（没人认领得到），切到 CANCELLED 页签看着才顺
    await page.evaluate(() => [...document.querySelectorAll('.fc-segmented [role="radio"]')].find((b) => b.textContent.trim() === 'CANCELLED')?.click())
    await sleep(600)
  } else if (s.page === 'tokens') {
    if (!(await typeIntoWait(page, '.fc-filter-bar', DEMO.account, '搜索微信号 / 账号 / 主机'))) throw new Error(`${s.file}：账号页没找到搜索框`)
    await sleep(1200)
  } else if (s.page === 'subscriptions') {
    // 保险 ③：列表筛到只剩演示的那一行（背后就不出现真实订阅——手机上表单盖不满整屏，边缘露出来的也得是演示数据）
    if (!(await pickOption(page, '.fc-filter-bar', DEMO.consumer))) throw new Error(`${s.file}：订阅页的消费者下拉里没找到 ${DEMO.consumer}`)
    await sleep(1800)
    const listed = await page.evaluate(() => document.querySelectorAll('.el-table__body-wrapper tbody tr').length)
    if (listed !== 1) throw new Error(`${s.file}：订阅列表筛完应只剩 1 行演示数据，实际 ${listed} 行`)
  } else {
    await sleep(600)                       // 概览页：不筛，靠保险 ②
  }
  // 收掉可能在途的下拉 / 浮层（截图里不能有悬着的面板），随后 s.pick 要开的弹窗不受影响
  await page.keyboard.press('Escape').catch(() => {})
  await sleep(300)
  await assertDemoOnly(page, real.check, s.file)
}

/**
 * 打开「新建订阅」表单并填出像样的一屏：消费者选演示的那个、名称、两条通配条件；pick 时再从「选择会话」里勾两个演示会话。
 */
async function openSubscriptionForm(page, pick) {
  await page.evaluate(() => [...document.querySelectorAll('button')].find((b) => b.textContent.trim() === '新建订阅')?.click())
  await sleep(900)
  if (!(await pickOption(page, '.sub-form-dialog', DEMO.consumer))) throw new Error('表单的消费者下拉里没找到演示消费者')
  if (!(await setByLabel(page, '.sub-form-dialog', '名称', '订单群 + 重点客户'))) throw new Error('表单里没找到「名称」输入框')
  if (pick) {
    await clickIn(page, '.sub-form-dialog', '选择会话')
    await sleep(1500)
    await setByLabel(page, '.chat-picker', '搜索会话（ID / 名称 / 备注）', 'demo_')
    await sleep(1800)
    for (const name of ['VIP林总', '包邮订单交流群']) {
      await page.evaluate((name) => [...document.querySelectorAll('.chat-picker .pick-row')]
        .find((r) => r.textContent.includes(name))?.querySelector('input')?.click(), name)
      await sleep(250)
    }
    await clickIn(page, '.chat-picker', '确定（2）')
    await sleep(800)
  }
  await clickIn(page, '.sub-form-dialog', '添加群聊条件')
  await clickIn(page, '.sub-form-dialog', '添加联系人条件')
  await sleep(300)
  await setByLabel(page, '.sub-form-dialog', '群名（第 1 条群聊条件）', '订单*')
  await setByLabel(page, '.sub-form-dialog', '备注（第 1 条联系人条件）', 'VIP*')
  await sleep(1800)                       // 等命中预览按填好的条件刷新
}

// ---------------------------------------------------------------- 主流程

const real = await realIdentifiers()
console.log(`库里现有的真实标识 ${real.check.length} 个（四个字符及以上，拿来查页面）${real.short.length ? `；另有短的 ${real.short.length} 个：${real.short.join('、')}` : ''}`)
const browser = await puppeteer.launch({ executablePath: CHROME, headless: 'new', args: ['--no-sandbox'] })
let failed = 0
try {
  await seedDemo()
  for (const s of ONLY ? shots.filter((x) => x.file.includes(ONLY) || x.page === ONLY) : shots) {
    const page = await browser.newPage()
    await page.setViewport({ width: s.w, height: s.h, deviceScaleFactor: s.mobile ? 2 : 1, isMobile: !!s.mobile, hasTouch: !!s.mobile })
    await page.goto(`${UI}/admin/login`, { waitUntil: 'domcontentloaded', timeout: 30000 })
    await page.evaluate((loc) => { localStorage.clear(); if (loc) localStorage.setItem('wxbot-admin-locale', loc) }, s.locale ?? null)
    await page.goto(`${UI}/admin/${s.page}?token=${TOKEN}&theme=${s.theme}`, { waitUntil: 'domcontentloaded', timeout: 30000 })
    await page.waitForSelector('.live-badge', { timeout: 15000 }).catch(() => {})
    await sleep(2600)
    try {
      await scopeToDemo(page, s, real)
      if (s.pick) {
        // 排在最前的会话就是消息最近的那一个（演示的包邮订单交流群）：点进去，等到有气泡为止
        for (let i = 0; i < 5; i++) {
          await page.evaluate((i) => document.querySelectorAll('.sess-item')[i]?.click(), i)
          await sleep(1100)
          if (await page.evaluate(() => [...document.querySelectorAll('.chat-bubble')].some((b) => b.getClientRects().length))) break
        }
        await sleep(900)
        await assertDemoOnly(page, real.check, s.file)
      }
      if (s.subscriptionPicker) {
        await page.evaluate(() => [...document.querySelectorAll('button')].find((b) => b.textContent.trim() === '新建订阅')?.click())
        await sleep(900)
        await pickOption(page, '.sub-form-dialog', DEMO.consumer)
        await setByLabel(page, '.sub-form-dialog', '名称', '订单群 + 重点客户')
        await clickIn(page, '.sub-form-dialog', '选择会话')
        await sleep(1500)
        await setByLabel(page, '.chat-picker', '搜索会话（ID / 名称 / 备注）', 'demo_')
        await sleep(1800)
        await page.evaluate(() => [...document.querySelectorAll('.chat-picker .pick-row')]
          .find((r) => r.textContent.includes('VIP林总'))?.querySelector('input')?.click())
        await sleep(300)
      } else if (s.subscriptionForm) {
        await openSubscriptionForm(page, !s.mobile)
      }
      await page.evaluate(() => document.activeElement?.blur?.())       // 刚操作过的控件别带着聚焦圈入镜
      await sleep(300)
      await page.screenshot({ path: resolve(OUT, s.file) })
      console.log('shot', s.file)
    } catch (e) {
      failed++
      console.log('跳过（没出图）', s.file, '→', e.message)
    } finally {
      await page.close()
    }
  }
} finally {
  try {
    await cleanupDemo()
  } catch (e) {
    failed++
    console.log('清理演示数据失败 →', e.message)
  }
  await browser.close().catch(() => {})
}
process.exit(failed ? 1 : 0)
