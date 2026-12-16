// 服务端 VO 类型（wire 为 snake_case，与 Java 全局命名策略一致）
// 注意：total / page / page_size 在线上可能是字符串（framework4j 把 Long 序列化成 String），只在展示时用
export interface PageVO<T> {
  list: T[]
  total: number
  page: number
  page_size: number
  has_more: boolean
}

/** 任务的 payload / result：旧接口是 JSON 字符串，消息化接口（task.list / task_run.list）是 JSON 对象。 */
export type JsonText = string | Record<string, unknown> | null | undefined

/** 把 payload / result 统一成可展示的文本。 */
export function jsonText(v: JsonText): string {
  if (v === null || v === undefined || v === '') return ''
  return typeof v === 'string' ? v : JSON.stringify(v)
}

export interface AccountVO {
  id: string
  account: string
  wxid?: string
  hostname?: string
  client_version?: string
  last_sync_at?: string
  last_seen_at?: string
  created_at?: string
  updated_at?: string
  /** 以下运行字段由服务端按真实心跳 / task 拉取计算；与 refresh token 无关。 */
  online?: boolean
  presence?: 'NEVER' | 'ONLINE' | 'OFFLINE'
  presence_expires_at?: string | null
  task_state?: 'READY' | 'OFF' | 'IDLE' | 'OFFLINE' | 'UNKNOWN'
  accepting_tasks?: boolean
  task_mode?: 'off' | 'on' | 'hybrid' | 'custom' | null
  task_mode_observed?: boolean
  /** 只有 task_types_declared=false 且观察到无过滤拉取时，空数组才表示全部类型。 */
  task_types?: string[]
  /** true + 空数组 = 客户端明确声明无任务能力；不能显示成“全部类型”。 */
  task_types_declared?: boolean
  last_task_poll_at?: string | null
  last_task_claim_at?: string | null
  /** 旧 helper 的 logged_in 实际是 db.ok，不代表独立探测过微信 GUI 登录态。 */
  db_ok?: boolean | null
  wechat_version?: string | null
  db_size_bytes?: string | number | null
  heartbeat_interval_seconds?: number | null
  pending_tasks?: string | number
  running_tasks?: string | number
  dead_tasks?: string | number
}

export interface AccountTokenVO {
  access_token: string
  refresh_token: string
  expires_at?: string
}

export interface RegCodeVO {
  id: number
  label?: string
  account?: string
  code_hash?: string
  expires_at?: string
  used_by?: string
  used_at?: string
  /** 预绑定账号（线上字段名与请求体的 account 不同）。 */
  pre_bound_account?: string
  /** 1 = 已作废（软删）。 */
  is_deleted?: number
  created_at?: string
}

export interface RegCodeIssueVO {
  id: number
  code: string
  account?: string
  expires_at?: string
}

export interface ConsumerVO {
  id: string
  name: string
  poll_enabled?: boolean
  webhook_enabled?: boolean
  webhook_url?: string
  remark?: string
  created_at?: string
  updated_at?: string
}

export interface ConsumerCreatedVO extends ConsumerVO {
  /** 只此一次展示 */
  poll_token?: string
  webhook_secret?: string
}

/**
 * 服务端的 filter 是「JSONB 的文本原样」（SubscriptionVO.filter 是字符串）；旧版类型声明写成了对象，
 * 按对象读它只能读到 undefined。解析后的形态见 SubscriptionFilter。
 */
export interface SubscriptionVO {
  id: string
  consumer_id: string
  name: string
  filter?: string | Record<string, unknown> | null
  delivery_mode?: string
  enabled?: number | boolean
  webhook_url?: string
  order_mode?: string
  visible_seconds?: number
  max_attempts?: number
  backoff_base_seconds?: number
  created_at?: string
  updated_at?: string
}

export interface SubscriptionCreatedVO {
  subscription: SubscriptionVO
  already_exists: boolean
}

// ---- 订阅条件（v1.2.0：会话范围 chats / groups / contacts；解析与拼装在 subscriptionFilter.ts）----

/** 会话范围条件里的一项（群聊 / 联系人）：写了的字段都要对上；值是通配符模式（* / ?）。 */
export interface ScopeEntry {
  id?: string
  name?: string
  remark?: string
}

/** 订阅 filter 解析后的形态。键之间是「与」；chats / groups / contacts 三键之间是「或」（合起来是「会话范围」）。 */
export interface SubscriptionFilter {
  chats?: string[]
  groups?: ScopeEntry[]
  contacts?: ScopeEntry[]
  accounts?: string[]
  senders?: string[]
  type_codes?: string[]
  keyword?: string
  /** 缺省 true；只有 false 才落这个键。 */
  include_revoked?: false
}

/** subscription.preview：一份条件现在命中哪些会话。 */
export interface ChatPreview {
  username: string
  is_group: boolean
  name?: string | null
  remark?: string | null
  /** chats / groups / contacts */
  matched_by: string
}

export interface SubscriptionPreview {
  /** 没设会话范围 = 全部会话：只给总数，list 为空。 */
  scoped: boolean
  total: number
  truncated: boolean
  list: ChatPreview[]
}

// ---- 聊天视图（chat.list + message.list + contact.list 三个消息类型的回执）----
// 注意：framework4j 线上把所有 Long 序列化成 String（JS 精度安全），
// message_count / create_time_raw / local_id 等计数与时间戳按 string 处理。

export interface ChatRowVO {
  id?: string | null
  account?: string | null
  username: string
  is_group?: boolean | null
  display_name?: string | null
  last_message_at?: string | null
  message_count?: string | number | null
  unread?: number | null
  updated_at?: string | null
  last_sender_username?: string | null
  last_type_code?: string | null
  last_body?: string | null
}

export interface MessageRowVO {
  id: string
  chat_username?: string | null
  is_group?: boolean | null
  server_id?: string | null
  sender_username?: string | null
  type_code?: string | null
  type_name?: string | null
  create_time?: string | null
  create_time_raw?: string | number | null
  body?: string | null
  is_revoked?: boolean
  revoked_at?: string | null
  sources?: { account: string; shard: string; local_id: string }[] | null
}

export interface ContactRowVO {
  id?: string | null
  account?: string | null
  username: string
  source?: string | null
  nick_name?: string | null
  remark?: string | null
  alias?: string | null
  big_head_url?: string | null
}

export interface CursorPageVO<T> {
  list: T[]
  next_cursor?: string | null
  has_more?: boolean
}

// ---- 统计（statistic.daily 的回执）----

/** 近 N 天里某一天的入库量（按管理台所在时区切天）。 */
export interface DailyIngestDay {
  /** yyyy-MM-dd */
  day: string
  batches: number
  /** 状态不是 OK 的批次（PARTIAL / FAILED）。 */
  failed: number
  /** 收到的合法消息数。 */
  messages: number
  /** 新入库的条数；messages - inserted 即重复合并的条数。 */
  inserted: number
}

/** statistic.daily：恰好 days 天、升序、最后一天是今天（没上报批次的日子各项为 0）。 */
export interface DailyIngest {
  days: number
  /** 切天用的时区偏移，±hh:mm。 */
  timezone: string
  list: DailyIngestDay[]
}

// ---------------------------------------------------------------- 订阅记录（投递队列，v1.2.1）

/** 投递行带的消息摘要（队列里积的是哪条消息；原消息已被保留期清理为 null）。 */
export interface DeliveryDigestVO {
  id: string
  chat_username: string
  is_group: boolean
  type_name: string
  sender_username: string
  /** 正文预览，服务端截到 120 字符。 */
  body: string | null
  create_time: string | null
}

/** delivery.list 的一行（v1.2.1 起带展示字段；跨订阅查询时 subscription_id / consumer_id 仍返回）。 */
export interface DeliveryRecordRow {
  id: string
  subscription_id: string
  consumer_id: string
  message_id: string
  status: 'PENDING' | 'DISPATCHED' | 'DELIVERED' | 'DEAD' | 'SKIPPED'
  attempts: number
  max_attempts: number
  lease_seconds: number
  lease_id: string | null
  next_attempt_at: string | null
  response_code: number | null
  error: string | null
  delivered_at: string | null
  created_at: string
  /** 就地回填的展示字段；认不出（已删）为 null。 */
  subscription_name: string | null
  consumer_name: string | null
  /** 消息来源账号（跨账号去重后可能多个）；原消息不存在时也是空数组。 */
  source_accounts: string[]
  message: DeliveryDigestVO | null
}

/** delivery.stats：filters 范围内各状态的行数（Long 落 String，取用时要 Number()）。 */
export interface DeliveryStatsTotals {
  pending: string
  dispatched: string
  delivered: string
  dead: string
  skipped: string
  /** 最老一条待投递的入队时间；没有待投递为 null。 */
  oldest_pending_at: string | null
}

export interface DeliveryStatsSub {
  subscription_id: string
  name: string | null
  enabled: number
  delivery_mode: 'POLL' | 'WEBHOOK'
  consumer_id: string
  consumer_name: string | null
  pending: string
  dispatched: string
  delivered: string
  dead: string
  skipped: string
  last_delivery_at: string | null
}

export interface DeliveryStats {
  totals: DeliveryStatsTotals
  subscriptions: DeliveryStatsSub[]
}
