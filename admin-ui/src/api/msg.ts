/**
 * 消息化接口客户端（docs/MESSAGE_API_DESIGN.md 附录 B）：整套接口只有两个函数——push 与 pull。
 *
 * - HTTP：`POST /v1/push`（一批请求消息进、等长同序的回执出）/ `POST /v1/pull`（按流取件）；
 * - WebSocket：`GET /v1/ws`，同一套消息体的帧化传输——请求帧逐条发、按 `reply_to` 等回执，
 *   事件流用一条常驻的 `pull` 帧长轮询（一条待决的 pull 就是订阅）。
 *
 * 调用方只认 `type` 和 `data`：{@link push} / {@link pull} 与传输无关（连接可用时走 WebSocket，否则走 HTTP），
 * `mid` 由这里生成并保证唯一。回执 `code ≠ 0` 时抛 {@link MessageError}（码、文案、字段级错误原样保留）。
 */
import { onUnmounted, ref } from 'vue'
import i18n from '@/i18n'
import { useAuthStore } from '@/store/auth'
import { ApiError, isKicked, requestEnvelope } from './client'

// ------------------------------------------------------------------ 消息模型（§4.1）

/** 字段级错误（回执 `error[]` 的一项）。线上字段名是 rejectedValue。 */
export interface FieldError {
  field: string
  code: string
  message: string
  rejectedValue?: unknown
}

/** 信封：请求 / 回执 / 下发共用一个结构。 */
export interface Envelope<T = unknown> {
  v?: number
  mid: string
  type: string
  ts?: string
  data?: T | null
  /** 回执 / 下发所属的请求 mid。 */
  reply_to?: string
  code?: number
  message?: string
  error?: FieldError[] | null
  trace_id?: string
  /** 事件自身的序号（只有 `event` 流的下发带）。 */
  seq?: string
}

export type Stream = 'task' | 'delivery' | 'event'

export interface PullOptions {
  limit?: number
  /** 最长等待毫秒数（长轮询）；0 或不传 = 有货立即返回，没货也立即返回空批。 */
  wait_ms?: number
  /** 事件流游标：从它之后取。不带 = 从当前末尾起（不回放历史）。 */
  cursor?: string
  /** 事件流过滤：`{ types: ['message.created', …] }`。 */
  filter?: Record<string, unknown>
}

/** 拉取回执的 data（HTTP 与 WebSocket 同形）。 */
export interface PullData {
  stream: Stream
  messages: Envelope[]
  next_cursor?: string | null
  has_more?: boolean
  server_time?: string
}

/** 一种传输：push 返回与 messages 等长同序的回执（单条失败不抛，看回执的 code）；pull 返回下发消息。 */
export interface MessageTransport {
  push(messages: Envelope[]): Promise<Envelope[]>
  pull(stream: Stream, options?: PullOptions): Promise<Envelope[]>
}

/** 一条消息的失败回执。是 ApiError 的子类，所以页面里 `e instanceof ApiError` 的判断照常成立。 */
export class MessageError extends ApiError {
  /** 失败的消息类型（批级拒绝时是 `push` / `pull`）。 */
  readonly type: string
  readonly fields: FieldError[]
  readonly traceId?: string
  constructor(reply: { type?: string; code?: number; message?: string; error?: FieldError[] | null; trace_id?: string },
              fallbackType = '') {
    super(reply.code ?? -1, reply.message || '')
    this.name = 'MessageError'
    this.type = reply.type || fallbackType
    this.fields = reply.error ?? []
    this.traceId = reply.trace_id
  }
  /** 给人看的文案：第一条字段级错误（含字段名），没有则用整条消息的文案。 */
  detail(): string {
    const f = this.fields[0]
    return f ? `${f.field}: ${f.message}` : this.message
  }
}

/** 把任意异常翻译成一句给人看的提示（传输层失败的 message 是 err.* 文案键）。 */
export function errorText(e: unknown): string {
  const msg = e instanceof Error ? e.message : ''
  const known = ['connFail', 'badResponse', 'kicked', 'reqFail', 'closed', 'timeout'] as const
  const key = known.find((k) => k === msg)
  if (key) return i18n.global.t(`err.${key}`)
  return msg || i18n.global.t('err.reqFail')
}

// ------------------------------------------------------------------ 信封构造

/** 新的 mid：UUID（36 字符，满足 8–64 位 [A-Za-z0-9_-]，且不可预测）。 */
export function newMid(): string {
  if (typeof crypto !== 'undefined' && 'randomUUID' in crypto) return crypto.randomUUID()
  let out = ''
  for (let i = 0; i < 32; i++) out += Math.floor(Math.random() * 16).toString(16)
  return out
}

/** 构造一条请求消息。 */
export function message(type: string, data?: object | null, mid: string = newMid()): Envelope {
  const out: Envelope = { v: 1, mid, type, ts: String(Date.now()) }
  if (data !== undefined && data !== null) out.data = data
  return out
}

// ------------------------------------------------------------------ HTTP 传输

const httpTransport: MessageTransport = {
  async push(messages) {
    // 外层 code：0 = 全部成功；10700 = 至少一条失败（回执数组仍然完整，逐条看 code）；其余 = 整批未处理
    const env = await requestEnvelope<{ replies: Envelope[] }>('POST', '/v1/push', { messages })
    return env.data?.replies ?? []
  },
  async pull(stream, options = {}) {
    const env = await requestEnvelope<PullData>('POST', '/v1/pull', { stream, ...options })
    return env.data?.messages ?? []
  },
}

// ------------------------------------------------------------------ WebSocket 传输

/** 服务端私有关闭码（MESSAGE_API_DESIGN §6.3）：凭据被拒 / 无权 / 认证超时 / 并发会话超限 / 会话级限流。 */
const CLOSE = { UNAUTHORIZED: 4401, FORBIDDEN: 4403, AUTH_TIMEOUT: 4408, TOO_MANY_SESSIONS: 4409, RATE_LIMITED: 4429 }
/** 事件长轮询的等待时长与给这条 pull 的回执超时（等待 + 余量）。 */
const EVENT_WAIT_MS = 250_000
const PULL_GRACE_MS = 15_000
/** 普通请求帧等回执的超时。 */
const REQUEST_TIMEOUT_MS = 30_000

interface Pending {
  resolve: (reply: Envelope) => void
  reject: (e: Error) => void
  timer: ReturnType<typeof setTimeout>
}

function wsUrl(): string {
  return `${location.protocol === 'https:' ? 'wss:' : 'ws:'}//${location.host}/v1/ws`
}

/**
 * 管理台到 `/v1/ws` 的一条连接（全局单例 {@link socket}）。
 *
 * - 首帧 `session.open` 带固定串鉴权（令牌不进 URL）；
 * - 请求帧按 `reply_to` 对回执，一个 mid 一个 Promise；
 * - 事件流：连上后先不带游标拉一次拿到起点游标（从末尾起，不回放历史），之后一条 `pull(event)`
 *   常驻长轮询、带着游标续拉——断线期间发生的事件在重连后补回；游标过期（10402）则从末尾重新起算；
 * - 断线按指数退避加抖动重连；凭据被拒不重试。
 */
export class MessageSocket {
  /** closed（未连接 / 掉线）→ connecting → open。 */
  readonly state = ref<'closed' | 'connecting' | 'open'>('closed')

  private socket: WebSocket | null = null
  private pending = new Map<string, Pending>()
  private handlers = new Set<(events: Envelope[]) => void>()
  private cursor: string | null = null
  private eventsRunning = false
  private attempts = 0
  private retry: ReturnType<typeof setTimeout> | null = null
  /** 有人要它连着（还有订阅者）。 */
  private wanted = false
  private connecting: Promise<void> | null = null
  /** 连接代际：旧连接迟到的回调据此作废。 */
  private epoch = 0

  get isOpen(): boolean {
    return this.state.value === 'open'
  }

  /** 连接（已连接 / 正在连接时复用）。凭据被拒时 reject 并停止重试。 */
  connect(): Promise<void> {
    if (this.isOpen) return Promise.resolve()
    if (this.connecting) return this.connecting
    this.wanted = true
    this.connecting = this.open().finally(() => { this.connecting = null })
    return this.connecting
  }

  private open(): Promise<void> {
    const auth = useAuthStore()
    if (!auth.token) {
      this.wanted = false
      return Promise.reject(new ApiError(10200, 'kicked'))
    }
    return new Promise<void>((resolve, reject) => {
      const epoch = ++this.epoch
      this.state.value = 'connecting'
      let socket: WebSocket
      try {
        socket = new WebSocket(wsUrl(), ['wxsync.v1'])
      } catch {
        this.state.value = 'closed'
        reject(new ApiError(-3, 'badResponse'))
        return
      }
      this.socket = socket
      let settled = false
      const handshake = setTimeout(() => {
        if (settled) return
        settled = true
        socket.close()
        reject(new ApiError(-4, 'timeout'))
      }, REQUEST_TIMEOUT_MS)
      socket.onopen = () => socket.send(JSON.stringify(message('session.open', { token: auth.token }, 'c-' + newMid())))
      socket.onmessage = (ev) => {
        if (typeof ev.data !== 'string') return       // 二进制帧只用于 blob 字节，管理台取 blob 走 URL
        let reply: Envelope
        try { reply = JSON.parse(ev.data) as Envelope } catch { return }
        if (!settled) {
          // 首帧鉴权的回执
          settled = true
          clearTimeout(handshake)
          if (reply.code === 0) {
            this.attempts = 0
            this.state.value = 'open'
            resolve()
            this.startEvents(epoch)
          } else {
            // 登录态被服务端拒绝（1020x）：清理登录态且不再重试；其它拒绝（如并发会话超限 4409）交给退避重连
            const kicked = isKicked(reply.code ?? 0)
            if (kicked) auth.logout()
            this.wanted = !kicked
            socket.close()
            reject(new MessageError(reply, 'session.open'))
          }
          return
        }
        const entry = reply.reply_to ? this.pending.get(reply.reply_to) : undefined
        if (entry) {
          this.pending.delete(reply.reply_to as string)
          clearTimeout(entry.timer)
          entry.resolve(reply)
        }
      }
      socket.onerror = () => { /* onclose 随后必到 */ }
      socket.onclose = (ev) => {
        clearTimeout(handshake)
        if (epoch !== this.epoch) return               // 已被新连接取代
        this.socket = null
        this.state.value = 'closed'
        this.failPending(new ApiError(ev.code || -1, 'closed'))
        if (!settled) {
          settled = true
          reject(new ApiError(ev.code || -1, ev.reason || 'closed'))   // 按实际关闭码失败
        }
        if (this.wanted) this.scheduleReconnect()
      }
    })
  }

  /** 指数退避 + 抖动：1s 起步、封顶 10s（服务端重启约 10 秒，封顶太大会让恢复后的等待明显变长）；抖动让各页面不会同一时刻一起重连。 */
  private scheduleReconnect() {
    if (this.retry || !this.wanted) return
    const base = Math.min(10_000, 1000 * 2 ** this.attempts)
    this.attempts++
    const delay = base / 2 + Math.random() * (base / 2)
    this.retry = setTimeout(() => {
      this.retry = null
      if (this.wanted) this.connect().catch(() => { /* 凭据被拒时 connect 已停止重试 */ })
    }, delay)
  }

  /** 订阅事件流：第一个订阅者到来时建连，最后一个退订时断开。返回退订函数。 */
  subscribe(handler: (events: Envelope[]) => void): () => void {
    this.handlers.add(handler)
    this.connect().catch(() => { /* 失败由重连逻辑兜底 */ })
    return () => {
      this.handlers.delete(handler)
      if (!this.handlers.size) this.close()
    }
  }

  /** 主动断开（不再重连）。 */
  close() {
    this.wanted = false
    this.epoch++
    if (this.retry) {
      clearTimeout(this.retry)
      this.retry = null
    }
    this.eventsRunning = false
    const socket = this.socket
    this.socket = null
    this.state.value = 'closed'
    this.failPending(new ApiError(-5, 'closed'))
    if (socket && socket.readyState < WebSocket.CLOSING) socket.close(1000, 'bye')
  }

  /**
   * 页面回到前台（从往返缓存里恢复：脚本没有重新执行，连接却已在 pagehide 时主动断开）：
   * 还有人订阅就重新连上，事件流带着游标续拉，断开期间的事件照常补回。
   */
  resume() {
    if (this.handlers.size && !this.isOpen) this.connect().catch(() => { /* 凭据被拒时 connect 已停止重试 */ })
  }

  /** 推送一批：逐帧发送，等齐全部回执（与请求等长同序）。 */
  async push(messages: Envelope[]): Promise<Envelope[]> {
    await this.connect()
    return Promise.all(messages.map((m) => this.exchange(m, REQUEST_TIMEOUT_MS)))
  }

  /** 取件：发一条 pull 帧，等它的回执。拉取失败（code ≠ 0）整请求失败，与 HTTP 同口径。 */
  async pull(stream: Stream, options: PullOptions = {}): Promise<Envelope[]> {
    return (await this.pullReply(stream, options)).data?.messages ?? []
  }

  private async pullReply(stream: Stream, options: PullOptions): Promise<Envelope<PullData>> {
    await this.connect()
    const reply = await this.exchange(message('pull', { stream, ...options }), (options.wait_ms ?? 0) + PULL_GRACE_MS)
    if (reply.code !== 0) throw new MessageError(reply, 'pull')
    return reply as Envelope<PullData>
  }

  private exchange(request: Envelope, timeoutMs: number): Promise<Envelope> {
    const socket = this.socket
    if (!socket || socket.readyState !== WebSocket.OPEN) return Promise.reject(new ApiError(-5, 'closed'))
    return new Promise<Envelope>((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(request.mid)
        reject(new ApiError(-4, 'timeout'))
      }, timeoutMs)
      this.pending.set(request.mid, { resolve, reject, timer })
      socket.send(JSON.stringify(request))
    })
  }

  private failPending(error: Error) {
    for (const [mid, entry] of this.pending) {
      clearTimeout(entry.timer)
      entry.reject(error)
      this.pending.delete(mid)
    }
  }

  /** 事件流长轮询：连接存续期间一直拉；连接断了由重连后的 startEvents 重新拉起。 */
  private startEvents(epoch: number) {
    if (this.eventsRunning) return
    this.eventsRunning = true
    void this.runEvents(epoch)
  }

  /**
   * 事件流主循环。连上后先固定「现在在哪」：不带游标拉一次（从末尾起，不回放历史）拿到起点游标；
   * 此后一直带着游标读。断线期间发生的事件，重连后从游标往后读就能补回来——所以刚连上、
   * 还没收到过任何事件的那段时间也算数。
   */
  private async runEvents(epoch: number) {
    try {
      while (epoch === this.epoch && this.isOpen) {
        let reply: Envelope<PullData>
        try {
          reply = await this.pullReply('event', {
            wait_ms: this.cursor ? EVENT_WAIT_MS : 0, limit: 100, cursor: this.cursor ?? undefined,
          })
        } catch (e) {
          if (epoch !== this.epoch) break               // 已被新连接取代
          if (e instanceof MessageError) {
            if (e.code === 10402) this.cursor = null    // 游标已过保留期：从末尾重新起算
            await new Promise((r) => setTimeout(r, 2000))  // 其它失败（如被限流）：稍等再试
            continue
          }
          break                                         // 连接断了：重连后再拉
        }
        const events = reply.data?.messages ?? []
        const next = reply.data?.next_cursor || lastSeq(events)
        if (next) this.cursor = next
        if (events.length) this.emit(events)
        if (!this.cursor) await new Promise((r) => setTimeout(r, 1000))   // 没拿到游标：别空转
      }
    } finally {
      this.eventsRunning = false
    }
  }

  private emit(events: Envelope[]) {
    for (const handler of this.handlers) {
      try {
        handler(events)
      } catch { /* 一个页面回调出错不影响其它订阅者 */ }
    }
  }
}

function lastSeq(events: Envelope[]): string | null {
  for (let i = events.length - 1; i >= 0; i--) if (events[i].seq) return events[i].seq as string
  return null
}

/** 全局唯一的一条连接。 */
export const socket = new MessageSocket()

/**
 * 页面被换下（进了往返缓存，或正在卸载）就主动断开：服务端按主体限制并发会话数，名额得让出来。
 * 不这样做的话，同一个标签页里整页跳转 / 刷新之后，被换下的旧文档若留在往返缓存里，它的连接会一直占着名额，
 * 跳几次就把名额占满——新页面连不上（4409），只能退回 HTTP 并反复重连。从往返缓存里回来时（pageshow 且 persisted）
 * 由 {@link MessageSocket.resume} 把连接接回去。
 */
if (typeof window !== 'undefined') {
  window.addEventListener('pagehide', () => socket.close())
  window.addEventListener('pageshow', (ev) => { if (ev.persisted) socket.resume() })
}

// ------------------------------------------------------------------ 对外：两个函数 + 几个薄封装

/** 传输层失败（连接断开 / 等回执超时）：ApiError 的 code 为负数。 */
function transportFailure(e: unknown): boolean {
  return e instanceof ApiError && e.code < 0
}

/**
 * 推送一批请求消息，返回等长同序的回执数组。连接可用时走 WebSocket，否则走 HTTP；
 * 请求发出去之后连接恰好断了（或等不到回执），同一批——同样的 mid——改走 HTTP 重发一次：
 * 命令类凭 mid 幂等，不会重复执行；查询类重发无差别。页面因此看不到「连接已断开」。
 */
export function push(messages: Envelope[]): Promise<Envelope[]> {
  if (!socket.isOpen) return httpTransport.push(messages)
  return socket.push(messages).catch((e: unknown) =>
    transportFailure(e) ? httpTransport.push(messages) : Promise.reject(e))
}

/** 取件：返回一条流上的下发消息（传输的选择与失败回退同 {@link push}）。 */
export function pull(stream: Stream, options?: PullOptions): Promise<Envelope[]> {
  if (!socket.isOpen) return httpTransport.pull(stream, options)
  return socket.pull(stream, options).catch((e: unknown) =>
    transportFailure(e) ? httpTransport.pull(stream, options) : Promise.reject(e))
}

/** 回执 → data：失败抛 {@link MessageError}。 */
export function unwrap<T>(reply: Envelope | undefined): T {
  if (!reply) throw new ApiError(-3, 'badResponse')
  if (reply.code !== 0) throw new MessageError(reply)
  return (reply.data ?? {}) as T
}

export interface RequestSpec {
  type: string
  data?: object | null
}

/** 推送一批（每条一个新 mid），返回等长同序的回执。 */
export function pushAll(...requests: RequestSpec[]): Promise<Envelope[]> {
  if (!requests.length) return Promise.resolve([])
  return push(requests.map((r) => message(r.type, r.data)))
}

/** 推送一条，返回它的回执（不断言成功——要看失败码的场景用）。 */
export async function pushOne(type: string, data?: object | null): Promise<Envelope> {
  const replies = await push([message(type, data)])
  return replies[0] ?? { mid: '', type, code: -1, message: 'badResponse' }
}

/** 推送一条并取回执 data；失败抛 MessageError。 */
export async function requestData<T = unknown>(type: string, data?: object | null): Promise<T> {
  return unwrap<T>(await pushOne(type, data))
}

/**
 * 多条请求一次往返（HTTP 下合并成一个 POST /v1/push），逐条取 data；任意一条失败则抛它的 MessageError。
 * `T` 写成元组类型以获得逐项的类型，例如 `requestDataAll<[PageVO<A>, PageVO<B>]>(…)`。
 */
export async function requestDataAll<T>(requests: RequestSpec[]): Promise<T> {
  const replies = await pushAll(...requests)
  return replies.map((r) => unwrap(r)) as T
}

/**
 * 页面级事件订阅（实时刷新）：只关心 `types` 里的事件类型，攒批去抖后回调一次；
 * 页面卸载时自动退订。连接的建立、重连、游标续拉都在 {@link socket} 里。
 */
export function useEvents(types: string[], handler: (events: Envelope[]) => void, debounceMs = 300): void {
  let timer: ReturnType<typeof setTimeout> | null = null
  let buffer: Envelope[] = []
  const flush = () => {
    timer = null
    const batch = buffer
    buffer = []
    if (batch.length) handler(batch)
  }
  const off = socket.subscribe((events) => {
    const hits = events.filter((e) => types.includes(e.type))
    if (!hits.length) return
    buffer.push(...hits)
    if (timer) clearTimeout(timer)
    timer = setTimeout(flush, debounceMs)
  })
  onUnmounted(() => {
    off()
    if (timer) {
      clearTimeout(timer)
      timer = null
    }
  })
}
