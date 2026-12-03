#!/usr/bin/env node
/**
 * 消息化接口冒烟（只用 Node 标准库，需要 Node ≥ 22；设计见 docs/MESSAGE_API_DESIGN.md）：
 *
 *   node scripts/msg_smoke.mjs [baseUrl] [--with-events] [--perf]
 *
 * 整套接口只有两个函数，这里把三种调用方式各走一遍：
 *   1. HTTP 推送：一批两条查询（status.get + account.list），回执与请求等长同序；
 *   2. WebSocket：首帧 session.open 鉴权 → 请求帧（同一批查询）→ 两种传输下回执的 data 相同；
 *   3. 拉取：event 流带 wait_ms 挂起（--with-events 时同时经 HTTP 推送建一个任务再取消，
 *      挂起的拉取被 task.changed 事件唤醒）；
 *   3b. contact.list 的 usernames 批量精确匹配（查无 / 空清单 / 超限 / 超长 / 类型错）；
 *   3c. statistic.daily：近 N 天每日入库量（切天的时区正负号、缺省、越界）；
 *   4. --perf：本机串行测延迟（HTTP / WebSocket 单条、100 条一批；长连接、预热后），对照设计 §6.1 的预算。也是只读。
 *      WebSocket 单条只量 100 个样本——额度（每分钟 120 次）就这么多，开量前还会先把这一分钟让干净，详见那一段的注释；
 *      放在其它探针之后跑。
 *
 * 缺省只读、不落任何数据；--with-events 会留下一个已软删的账号 wxid_msgsmoke_<时间戳> 与一个
 * 已取消的 PROBE 任务（清库里的行：admin-ui/scripts/msg-check-cleanup.sql，只按前缀删）。
 * 令牌取环境变量 WXBOT_TOKEN（admin JWT 或管理台固定串），缺省是管理台固定串的缺省值。
 * 退出码 0 = 全过。
 */
import * as http from 'node:http'

const BASE = (process.argv[2] || 'http://127.0.0.1:8080').replace(/\/$/, '')
const TOKEN = process.env.WXBOT_TOKEN || 'wxbot-admin-2026'
const WITH_EVENTS = process.argv.includes('--with-events')
/** 脚本启动的时刻：--perf 在 WebSocket 上开量之前要先把这一分钟让干净，见那一段的注释。 */
const STARTED = Date.now()

const fails = []
const check = (ok, msg) => { console.log(`${ok ? 'PASS' : 'FAIL'}  ${msg}`); if (!ok) fails.push(msg) }
const mid = () => 'c-' + crypto.randomUUID()
const envelope = (type, data) => ({ v: 1, mid: mid(), type, ts: String(Date.now()), ...(data === undefined ? {} : { data }) })

/** HTTP 推送一批，返回回执数组。 */
async function pushHttp(messages) {
  const res = await fetch(`${BASE}/v1/push`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${TOKEN}` },
    body: JSON.stringify({ messages }),
  })
  const env = await res.json()
  if (env.code !== 0 && env.code !== 10700) throw new Error(`push 外层 code=${env.code} ${env.message}`)
  return env.data.replies
}

// ---------------------------------------------------------------- 1) HTTP 推送
const queries = [
  envelope('status.get'),
  envelope('account.list', { page: 1, page_size: 2 }),
  envelope('no_such.type'),                                   // 未知类型：只有这一条失败
]
const httpReplies = await pushHttp(queries)
check(httpReplies.length === 3, `HTTP 推送 3 条 → 回执 ${httpReplies.length} 条`)
check(httpReplies.every((r, i) => r.reply_to === queries[i].mid), '回执与请求等长同序（reply_to 逐条对上）')
check(httpReplies[0].code === 0 && httpReplies[1].code === 0 && httpReplies[2].code === 10102,
  `成功 2 条 + 未知类型 10102（${httpReplies.map((r) => r.code).join(' / ')}）`)

// ---------------------------------------------------------------- 2) WebSocket
const wsUrl = BASE.replace(/^http/, 'ws') + '/v1/ws'
const socket = new WebSocket(wsUrl, ['wxsync.v1'])
const pending = new Map()
await new Promise((resolve, reject) => {
  socket.addEventListener('message', (ev) => {
    const reply = JSON.parse(ev.data)
    const entry = pending.get(reply.reply_to)
    if (entry) {
      pending.delete(reply.reply_to)
      entry.resolve(reply)
    }
  })
  socket.addEventListener('error', () => reject(new Error('WebSocket 连接失败')), { once: true })
  socket.addEventListener('close', (ev) => reject(new Error(`连接被关闭: ${ev.code} ${ev.reason}`)), { once: true })
  socket.addEventListener('open', resolve, { once: true })
})

/** 发一帧并等它的回执。 */
function exchange(frame, timeoutMs = 10_000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      pending.delete(frame.mid)
      reject(new Error(`等待 ${frame.type} 的回执超时`))
    }, timeoutMs)
    pending.set(frame.mid, { resolve: (r) => { clearTimeout(timer); resolve(r) } })
    socket.send(JSON.stringify(frame))
  })
}
const opened = await exchange(envelope('session.open', { token: TOKEN }))
check(opened.code === 0 && opened.type === 'session.open', `session.open 鉴权通过（code=${opened.code}）`)
check(Array.isArray(opened.data?.roles) && opened.data.roles.includes('admin'), `会话角色 ${JSON.stringify(opened.data?.roles)}`)
check(typeof opened.data?.heartbeat_interval_ms === 'number' && typeof opened.data?.max_frame_bytes === 'number',
  `会话参数：heartbeat ${opened.data?.heartbeat_interval_ms}ms，max_frame_bytes ${opened.data?.max_frame_bytes}`)

const statusFrame = envelope('status.get')
const listFrame = envelope('account.list', { page: 1, page_size: 2 })
const wsStatus = await exchange(statusFrame)
const wsList = await exchange(listFrame)
check(wsStatus.code === 0 && wsStatus.reply_to === statusFrame.mid && wsStatus.trace_id, 'WebSocket 请求帧收到回执（带 trace_id）')
check(JSON.stringify(wsList.data) === JSON.stringify(httpReplies[1].data),
  '同一请求（account.list）在 HTTP 与 WebSocket 下的回执 data 完全相同')

// ---------------------------------------------------------------- 3) 拉取
const eventPull = exchange(envelope('pull', { stream: 'event', wait_ms: WITH_EVENTS ? 8000 : 800 }), 15_000)
if (WITH_EVENTS) {
  const account = `wxid_msgsmoke_${Date.now().toString(36)}`
  const [created] = await pushHttp([envelope('account.create', { account })])
  check(created.code === 0, `建测试账号 ${account}（code=${created.code}）`)
  const [task] = await pushHttp([envelope('task.create', { task_type: 'PROBE', account, target: 'msgsmoke', payload: {} })])
  const taskId = String(task.data?.task_id ?? '')
  check(task.code === 0 && taskId, `建任务 #${taskId}（code=${task.code}）`)
  const [cancelled] = await pushHttp([envelope('task.cancel', { task_id: taskId })])
  check(cancelled.code === 0, `取消任务（code=${cancelled.code}）`)
  const [deleted] = await pushHttp([envelope('account.delete', { account })])
  check(deleted.code === 0, `软删测试账号（code=${deleted.code}）`)
}
const pullReply = await eventPull
check(pullReply.code === 0 && pullReply.type === 'pull', `event 流拉取回执（code=${pullReply.code}）`)
const events = pullReply.data?.messages ?? []
// 长轮询「首条到达即返回」，不为凑批等待（§6.2 规则 1）：后续事件带着游标接着拉
let cursor = pullReply.data?.next_cursor
for (let round = 0; round < 3 && cursor && !events.some((e) => e.data?.status === 'CANCELLED'); round++) {
  const more = await exchange(envelope('pull', { stream: 'event', wait_ms: 3000, cursor }), 10_000)
  cursor = more.data?.next_cursor
  events.push(...(more.data?.messages ?? []))
}
if (WITH_EVENTS) {
  const changes = events.filter((e) => e.type === 'task.changed')
  check(changes.length >= 2 && changes[0].data.status === 'PENDING'
    && changes.at(-1).data.status === 'CANCELLED' && changes[0].data.task_id === changes.at(-1).data.task_id,
    `挂起的拉取被任务事件唤醒：${changes.map((e) => e.data.status).join(' → ')}`)
  check(events.every((e, i) => i === 0 || BigInt(e.seq) > BigInt(events[i - 1].seq)), '事件的 seq 单调递增')
} else {
  check(Array.isArray(events), `只读模式：拉取返回 ${events.length} 条事件（不带游标 = 从末尾起）`)
}
check(typeof cursor === 'string' && cursor.length > 0, '回执带 next_cursor（空批也带，可续读）')

// 续读：带着游标再拉，立即返回
const next = await exchange(envelope('pull', { stream: 'event', wait_ms: 0, cursor }))
check(next.code === 0 && next.data.stream === 'event', '带游标续拉（wait_ms=0 立即返回）')

// ---------------------------------------------------------------- 3b) contact.list 批量精确匹配（只读）
// 管理台聊天页靠它把一页会话 / 一屏群成员的显示名一次解析完（一个用户名一条请求的旧发法会撞限流）：
// 不带 usernames 时一切照旧；带了就每个用户名至多回一行，查不到的不出行；超限 / 超长 → 10102 field=usernames。
const nobody = `wxid_msgsmoke_nobody_${Date.now().toString(36)}`
const batchReplies = await pushHttp([
  envelope('contact.list', { usernames: [nobody, nobody, ' '], page_size: 200 }),
  envelope('contact.list', { usernames: [] }),
  envelope('contact.list', { usernames: Array.from({ length: 201 }, () => nobody) }),
  envelope('contact.list', { usernames: ['u'.repeat(65)] }),
  envelope('contact.list', { usernames: 'not-an-array' }),
])
check(batchReplies.slice(0, 2).every((r) => r.code === 0 && Array.isArray(r.data?.list) && Number(r.data?.total) === 0),
  `contact.list 批量：查无的用户名 / 空清单 → code=0 空页（${batchReplies.slice(0, 2).map((r) => `${r.code}/total=${r.data?.total}`).join('，')}）`)
check(batchReplies[2]?.code === 10102 && batchReplies[3]?.code === 10102,
  `contact.list 批量：201 个 / 单个 65 位 → 10102（${batchReplies.slice(2, 4).map((r) => r.code).join(' / ')}）`)
check(batchReplies[4]?.code !== 0, `contact.list 批量：usernames 不是数组 → ${batchReplies[4]?.code}（field=${batchReplies[4]?.error?.[0]?.field}）`)

// ---------------------------------------------------------------- 3c) statistic.daily（只读）
// 概览页入库趋势图的数据源：恰好 N 天、升序、最后一天是那个时区的「今天」。时区偏移按 ISO 约定（东为正）——
// 取 ±12 小时各问一次：正负弄反的话两边的「今天」差得更多（东十二区会被当成西十二区），哪天哪个钟点跑都藏不住。
{
  const dayAt = (offsetMinutes) => {
    const d = new Date(Date.now() + offsetMinutes * 60_000)
    return `${d.getUTCFullYear()}-${String(d.getUTCMonth() + 1).padStart(2, '0')}-${String(d.getUTCDate()).padStart(2, '0')}`
  }
  const localOffset = -new Date().getTimezoneOffset()
  const [east, west, local, defaults, badDays, badTz] = await pushHttp([
    envelope('statistic.daily', { days: 1, tz_offset_minutes: 720 }),
    envelope('statistic.daily', { days: 1, tz_offset_minutes: -720 }),
    envelope('statistic.daily', { tz_offset_minutes: localOffset }),
    envelope('statistic.daily'),                                  // 缺省：14 天、服务端所在时区
    envelope('statistic.daily', { days: 0 }),
    envelope('statistic.daily', { tz_offset_minutes: 999 }),
  ])
  const zoneOf = (r) => String(r?.data?.timezone)
  check(east.code === 0 && east.data?.list?.[0]?.day === dayAt(720) && zoneOf(east) === '+12:00'
    && west.code === 0 && west.data?.list?.[0]?.day === dayAt(-720) && zoneOf(west) === '-12:00',
    `statistic.daily：东十二区 / 西十二区的「今天」各是 ${east.data?.list?.[0]?.day} / ${west.data?.list?.[0]?.day}`
    + `（应为 ${dayAt(720)} / ${dayAt(-720)}），时区回显 ${zoneOf(east)} / ${zoneOf(west)}`)
  const list = local.data?.list ?? []
  check(local.code === 0 && list.length === 14 && list.at(-1)?.day === dayAt(localOffset)
    && list.every((x, i) => i === 0 || x.day > list[i - 1].day)
    && list.every((x) => ['batches', 'failed', 'messages', 'inserted'].every((k) => Number.isInteger(x[k]) && x[k] >= 0)),
    `statistic.daily：按本机时区（${zoneOf(local)}）切天，14 天升序到今天 ${list.at(-1)?.day}，各项是非负整数`)
  check(defaults.code === 0 && defaults.data?.days === 14 && defaults.data?.list?.length === 14,
    `statistic.daily：不带参数 = 缺省 14 天（code=${defaults.code}，${defaults.data?.list?.length} 天）`)
  check(badDays.code === 10102 && badDays.error?.[0]?.field === 'days'
    && badTz.code === 10102 && badTz.error?.[0]?.field === 'tz_offset_minutes',
    `statistic.daily：days=0 / tz_offset_minutes=999 → 10102（field=${badDays.error?.[0]?.field} / ${badTz.error?.[0]?.field}）`)
}

// ---------------------------------------------------------------- 4) 延迟参考（--perf）
// 设计 §6.1 的预算：非上报类单条 P99 ≤ 100 ms、100 条一批 P99 ≤ 1 s。这里是本机串行测量，不是压测——
// 用 account.list{page_size:1}（一次 count + 一次 select）代表「小消息」，只读、不落数据。
//
// 样本数卡在限流额度之内：WebSocket 按主体限流，所有管理台会话共用一个额度，account.list 每分钟 120 次，
// 所以 WebSocket 单条只量 100 个样本、预热 15 个（加上前面那 1 条正好 116 < 120）。再多样本量到的就不是
// 处理延迟，而是 10500 拒绝回执——每条的延迟只有一两毫秒，混进去会把 P50 / P99 拉得虚低。每个样本都断言
// 回执 code=0。HTTP 这边回环地址在白名单里，不受这个约束。跑完这一分钟内额度也基本用尽，
// 所以 --perf 要放在其它探针之后跑；反过来，前面刚跑完的探针占着的格子也要先让过去——开量前等到脚本启动
// 满 61 秒为止（实测：紧接着 msg-check --with-limit 跑，有 1 个样本吃到 10500，就是这个原因）。
if (process.argv.includes('--perf')) {
  // 计时走长连接（HTTP 与 WebSocket 同口径）并先预热：全局 fetch 每次请求带着十几毫秒的客户端开销，
  // 量进去就不是服务端的数了（同一请求换 keep-alive 的 http.request 量，差一个数量级）。
  const agent = new http.Agent({ keepAlive: true, maxSockets: 1 })
  const pushKeepAlive = (messages) => new Promise((resolve, reject) => {
    const body = JSON.stringify({ messages })
    const req = http.request(`${BASE}/v1/push`, {
      method: 'POST', agent,
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${TOKEN}`, 'Content-Length': Buffer.byteLength(body) },
    }, (res) => {
      const chunks = []
      res.on('data', (c) => chunks.push(c))
      res.on('end', () => {
        try { resolve(JSON.parse(Buffer.concat(chunks).toString('utf8')).data.replies) } catch (e) { reject(e) }
      })
    })
    req.on('error', reject)
    req.end(body)
  })
  const pct = (xs, q) => {
    const sorted = [...xs].sort((a, b) => a - b)
    return sorted[Math.min(sorted.length - 1, Math.floor(q * xs.length))]
  }
  /** run 返回这一轮涉及的全部回执；记下耗时，并记下回执是否全部成功。 */
  const timed = async (n, run) => {
    const out = []
    for (let i = 0; i < n; i++) {
      const t = performance.now()
      const replies = await run()
      out.push({ ms: performance.now() - t, ok: replies.every((r) => r?.code === 0) })
    }
    return out
  }
  const ms = (n) => `${n.toFixed(1)}ms`
  const line = (xs) => `P50 ${ms(pct(xs, 0.5))} / P95 ${ms(pct(xs, 0.95))} / P99 ${ms(pct(xs, 0.99))}`
  const measure = async (label, n, run, budget) => {
    await timed(15, run)                               // 预热：连接池 + 服务端 JIT
    const xs = await timed(n, run)
    const bad = xs.filter((x) => !x.ok).length
    check(bad === 0, `${label}：${n} 个样本的回执全部 code=0（不成功 ${bad} 个${bad
      ? '；多半是撞上限流 10500——这一分钟里还有别的探针或页面在用同一个额度，等一分钟再跑' : ''}）`)
    const times = xs.map((x) => x.ms)
    check(bad === 0 && pct(times, 0.99) <= budget, `${label}：${line(times)}（${n} 个样本；预算 P99 ≤ ${budget}ms）`)
  }
  const light = () => envelope('account.list', { page: 1, page_size: 1 })
  await measure('HTTP 单条', 200, async () => [ (await pushKeepAlive([light()]))[0] ], 100)
  // 在 WebSocket 上开量之前把这一分钟让干净：额度按主体滑动，紧挨在前面跑完的探针（或别处开着的页面）这 60 秒里
  // 在 WebSocket 上发过的 account.list 也占格子——116 对 120 只留 4 条余量，被占掉就会有个别样本拿到 10500。
  // 这一段因此要跑一分多钟；HTTP 那两段不受额度约束，不用等
  const settle = 61_000 - (Date.now() - STARTED)
  if (settle > 0) await new Promise((r) => setTimeout(r, settle))
  await measure('WebSocket 单条', 100, async () => [ await exchange(light()) ], 100)
  await measure('HTTP 100 条一批', 30, () => pushKeepAlive(Array.from({ length: 100 }, light)), 1000)
  agent.destroy()
}

const closed = new Promise((resolve) => socket.addEventListener('close', (ev) => resolve(ev.code), { once: true }))
socket.close(1000, 'bye')
check((await closed) === 1000, '正常关闭（1000）')

console.log(fails.length ? `\n${fails.length} 项不通过` : '\n消息化接口冒烟全部通过')
process.exit(fails.length ? 1 : 0)
