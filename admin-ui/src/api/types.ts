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

export interface SubscriptionVO {
  id: string
  consumer_id: string
  name: string
  filter?: Record<string, unknown>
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
