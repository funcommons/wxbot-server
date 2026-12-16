/**
 * 订阅条件（服务端 filter 的八个键）在管理台里的换算：线上的 JSON 文本 ↔ 表单模型 ↔ 一句人话的描述。
 *
 * 只做纯计算，不依赖 Vue / i18n / 组件：scripts/filter-model-check.mjs 直接 import 本文件做单元核对。
 * 与服务端 SubscriptionFilter 是同一套语义（docs/MESSAGE_API_DESIGN.md §6.4）：
 * - 键之间是「与」；chats / groups / contacts 三键之间是「或」——合起来是「会话范围」，没设范围 = 全部会话；
 * - groups 只对群聊（用户名以 @chatroom 结尾）生效，contacts 只对单聊生效；
 * - 一项条件里写了的字段都要对上（id / name / remark）；三个都留空的 { } = 任意群聊 / 任意单聊；
 * - 值是通配符模式：* 任意多个字符，? 任意一个字符，不分大小写，其余按字面比。
 *
 * 这里产出的 filter 已经是服务端的规范形（去空、去重、按键排序）：表单原样存回去再打开，内容一字不差。
 */
import type { ScopeEntry, SubscriptionFilter } from './types'

/** 与服务端一致的上限（超了服务端回 10604 / 10102；表单在提交前先按同一组数拦下来）。 */
export const FILTER_LIMITS = {
  /** chats / groups / contacts / accounts / senders / type_codes 各自的项数 */
  listItems: 100,
  /** 一项条件里每个字段的长度 */
  patternLength: 128,
  keywordLength: 64,
  /** 订阅名称 */
  nameLength: 64,
  webhookLength: 512,
  visibleSeconds: 86400,
  maxAttempts: 100,
  backoffBase: 3600,
} as const

/** 三个数值的缺省值（同服务端 SubscriptionService：表单里空着就是它；只用来当输入框的占位提示）。 */
export const FILTER_DEFAULTS = { visibleSeconds: 60, maxAttempts: 8, backoffBase: 30 } as const

/** 表单里的一行条件（群聊 / 联系人各一组）：三个输入框的原文，未去空白。key 只给 v-for 做稳定标识。 */
export interface CondRow { key: number; id: string; name: string; remark: string }

/** 订阅表单里「条件」那一半：选择会话 + 群聊条件 + 联系人条件 + 更多条件。 */
export interface FilterFormModel {
  chats: string[]
  groups: CondRow[]
  contacts: CondRow[]
  accounts: string[]
  senders: string[]
  typeCodes: string[]
  keyword: string
  includeRevoked: boolean
}

/** 把条件写成一句话时用到的文案（由调用方从 i18n 取：这里不碰 i18n，脚本里才好直接 import）。 */
export interface FilterLabels {
  anyGroup: string
  anyContact: string
  /** 一行条件里几个字段之间的「且」 */
  and: string
  /** 类别的叫法，写在列表里每一条条件的前面（「群聊：群名 包邮*」） */
  groupKind: string
  contactKind: string
  /** 字段名：群聊条件 [ID, 名称, 备注] */
  groupFields: [string, string, string]
  /** 字段名：联系人条件 [ID, 昵称, 备注] */
  contactFields: [string, string, string]
  chats: string
  accounts: string
  senders: string
  types: string
  keyword: string
  noRevoked: string
  /** 把「其余 N 个」写成一句话（文案带占位符，由调用方带着 n 翻译好了传进来） */
  more: (n: number) => string
  /** 列表里最多点名几个，其余并成「等 N 个」 */
  named?: number
}

/** 条件描述里的一小段：会话范围的哪一类命中 / 其它键。kind 决定标签画成什么样。 */
export interface FilterPart {
  kind: 'chats' | 'groups' | 'contacts' | 'accounts' | 'senders' | 'types' | 'keyword' | 'revoked'
  text: string
}

let rowSeq = 0

/** 表单里新的一行空条件。 */
export const newCondRow = (): CondRow => ({ key: ++rowSeq, id: '', name: '', remark: '' })

export function emptyModel(): FilterFormModel {
  return { chats: [], groups: [], contacts: [], accounts: [], senders: [], typeCodes: [], keyword: '', includeRevoked: true }
}

const text = (v: unknown): string => (typeof v === 'string' ? v : typeof v === 'number' ? String(v) : '')

/**
 * 线上的 filter（JSONB 的文本原样；旧类型声明写成对象，这里两种都认）→ 解析后的对象。
 * 不是对象（空、坏 JSON、数组、标量）一律当「没有条件」：列表照常显示，编辑表单从空条件开始，
 * 不会因为一行坏数据让整页报错。
 */
export function parseFilter(raw: unknown): SubscriptionFilter {
  let value: unknown = raw
  if (typeof raw === 'string') {
    try { value = JSON.parse(raw) } catch { return {} }
  }
  if (!value || typeof value !== 'object' || Array.isArray(value)) return {}
  return value as SubscriptionFilter
}

/**
 * 字符串列表的规范形：去空白、去空、去重、**排序**——服务端 normalize 把列表值放进 TreeSet，
 * 这里不排的话同一组条件换个顺序就成了另一份（hash 相同、规范文本却不同）。
 */
const cleanList = (list: unknown): string[] =>
  Array.isArray(list)
    ? [...new Set(list.map(text).map((x) => x.trim()).filter(Boolean))].sort()
    : []

function rowsOf(list: unknown): CondRow[] {
  if (!Array.isArray(list)) return []
  return list
    .filter((e): e is ScopeEntry => Boolean(e) && typeof e === 'object')
    .map((e) => ({ ...newCondRow(), id: text(e.id), name: text(e.name), remark: text(e.remark) }))
}

/** 线上的 filter → 表单模型（编辑已有订阅时用）。 */
export function modelFromFilter(raw: unknown): FilterFormModel {
  const f = parseFilter(raw)
  return {
    chats: cleanList(f.chats),
    groups: rowsOf(f.groups),
    contacts: rowsOf(f.contacts),
    accounts: cleanList(f.accounts),
    senders: cleanList(f.senders),
    typeCodes: cleanList(f.type_codes),
    keyword: text(f.keyword),
    // 落库的只会是布尔 false；字符串 "false" 是服务端也认的写法（v1.1 字面量归一），一并当成「不含撤回」
    includeRevoked: String(f.include_revoked) !== 'false',
  }
}

/** 一行条件 → 发给服务端的那一项：只留写了的字段，固定 id / name / remark 的顺序（与服务端规范形同序）。 */
const entryOf = (row: CondRow): ScopeEntry => {
  const out: ScopeEntry = {}
  if (row.id.trim()) out.id = row.id.trim()
  if (row.name.trim()) out.name = row.name.trim()
  if (row.remark.trim()) out.remark = row.remark.trim()
  return out
}

/** 三个字段都没写：{ } = 任意群聊 / 任意单聊。 */
export const isAnyRow = (row: CondRow): boolean => !row.id.trim() && !row.name.trim() && !row.remark.trim()

/**
 * 表单模型 → 要发给服务端的 filter（规范形）。
 * 空数组 / 空串的键不落；`include_revoked` 只有 false 才落（服务端语义缺省 true，显式 true 不进规范形）。
 * 条件数组例外：一行全留空的「任意」照留（`[{}]`），与空数组（没设这一类条件）不是一回事。
 * 整行重复的只留一条，行按规范文本排序——与服务端 normalize 同口径，所以同条件的 hash 也相同。
 */
export function filterFromModel(model: FilterFormModel): SubscriptionFilter {
  const out: SubscriptionFilter = {}
  const chats = cleanList(model.chats)
  if (chats.length) out.chats = chats
  const rows: Array<['groups' | 'contacts', CondRow[]]> = [['groups', model.groups], ['contacts', model.contacts]]
  for (const [key, list] of rows) {
    const entries = [...new Set(list.map(entryOf).map((e) => JSON.stringify(e)))]
      .sort()
      .map((s) => JSON.parse(s) as ScopeEntry)
    if (entries.length) out[key] = entries
  }
  const lists: Array<['accounts' | 'senders' | 'type_codes', string[]]> = [
    ['accounts', model.accounts], ['senders', model.senders], ['type_codes', model.typeCodes],
  ]
  for (const [key, list] of lists) {
    const items = cleanList(list)
    if (items.length) out[key] = items
  }
  const keyword = model.keyword.trim()
  if (keyword) out.keyword = keyword
  if (!model.includeRevoked) out.include_revoked = false
  return out
}

/** 有没有任何条件（没有 = 全部消息）。 */
export const isFilterEmpty = (f: SubscriptionFilter): boolean => Object.keys(f).length === 0

/** 一份条件的规范文本（键排序）：判断「改没改」、给预览去抖都用它。 */
export function filterSignature(f: SubscriptionFilter): string {
  const out: Record<string, unknown> = {}
  for (const key of Object.keys(f).sort()) out[key] = f[key as keyof SubscriptionFilter]
  return JSON.stringify(out)
}

/** 一份条件里设没设会话范围（没设 = 全部会话：列表里标「全部消息」，预览只给总数）。 */
export const hasScope = (f: SubscriptionFilter): boolean =>
  Boolean(f.chats?.length || f.groups?.length || f.contacts?.length)

/** 把一项条件写成一句话：「群名 张*」「ID x@chatroom 且 备注 客户」；三个都没写 = 任意（文案由调用方给）。 */
export function describeEntry(entry: ScopeEntry, fields: [string, string, string], labels: FilterLabels): string {
  const parts: string[] = []
  if (entry.id) parts.push(`${fields[0]} ${entry.id}`)
  if (entry.name) parts.push(`${fields[1]} ${entry.name}`)
  if (entry.remark) parts.push(`${fields[2]} ${entry.remark}`)
  return parts.join(` ${labels.and} `)
}

const joinNames = (list: string[], labels: FilterLabels): string => {
  const named = labels.named ?? 3
  if (list.length <= named) return list.join('、')
  return `${list.slice(0, named).join('、')}（${labels.more(list.length - named)}）`
}

/**
 * 把一份条件拆成几段描述（列表页的条件列：一段一个标签）。会话范围的三类排在最前。
 * `nameOf` 把会话用户名换成显示名（备注 → 昵称 → 用户名）；不传就直接显示用户名。
 */
export function describeFilter(
  f: SubscriptionFilter, labels: FilterLabels, nameOf?: (u: string) => string,
  accountNameOf?: (account: string) => string,
): FilterPart[] {
  /** 一条条件一个标签，前面冠上类别（「群聊：群名 包邮*」）；超过 named 条的并成「等 N 个」。 */
  const entryParts = (
    kind: 'groups' | 'contacts', list: ScopeEntry[] | undefined,
    fields: [string, string, string], anyText: string, kindLabel: string,
  ): FilterPart[] => {
    if (!list?.length) return []
    const named = labels.named ?? 3
    const shown: FilterPart[] = list.slice(0, named)
      .map((e) => ({ kind, text: `${kindLabel}：${describeEntry(e, fields, labels) || anyText}` }))
    return list.length > named
      ? [...shown, { kind, text: labels.more(list.length - named) }]
      : shown
  }
  const out: FilterPart[] = []
  if (f.chats?.length) {
    out.push({ kind: 'chats', text: `${labels.chats}：${joinNames(f.chats.map((u) => nameOf?.(u) || u), labels)}` })
  }
  out.push(...entryParts('groups', f.groups, labels.groupFields, labels.anyGroup, labels.groupKind))
  out.push(...entryParts('contacts', f.contacts, labels.contactFields, labels.anyContact, labels.contactKind))
  if (f.accounts?.length) out.push({ kind: 'accounts', text: `${labels.accounts}：${joinNames(f.accounts.map((a) => accountNameOf?.(a) || a), labels)}` })
  if (f.senders?.length) out.push({ kind: 'senders', text: `${labels.senders}：${joinNames(f.senders, labels)}` })
  if (f.type_codes?.length) out.push({ kind: 'types', text: `${labels.types}：${joinNames(f.type_codes, labels)}` })
  if (f.keyword) out.push({ kind: 'keyword', text: `${labels.keyword}：${f.keyword}` })
  if (f.include_revoked === false) out.push({ kind: 'revoked', text: labels.noRevoked })
  return out
}

/** 表单校验的结果：一条问题 = 一个 i18n 键（带参数），由表单翻译成提示。 */
export interface FormIssue { key: string; params?: Record<string, string | number> }

/**
 * 条件部分的校验（项数、模式长度、关键字长度），与服务端的 10604 同一组数。
 * `words` 是各类的叫法（「群聊条件」「会话」…），进提示文案；返回空数组 = 没问题。
 */
export function validateModel(
  model: FilterFormModel, words: { chats: string; cond: string },
): FormIssue[] {
  const out: FormIssue[] = []
  const tooMany = (what: string) => out.push({ key: 'sub.listTooMany', params: { what, n: FILTER_LIMITS.listItems } })
  if (model.chats.length > FILTER_LIMITS.listItems) tooMany(words.chats)
  for (const rows of [model.groups, model.contacts]) {
    if (rows.length > FILTER_LIMITS.listItems) tooMany(words.cond)
    if (rows.some((row) => [row.id, row.name, row.remark].some((v) => v.trim().length > FILTER_LIMITS.patternLength))) {
      out.push({ key: 'sub.patternTooLong', params: { n: FILTER_LIMITS.patternLength } })
    }
  }
  for (const list of [model.accounts, model.senders, model.typeCodes]) {
    if (list.length > FILTER_LIMITS.listItems) tooMany(words.cond)
  }
  if (model.keyword.trim().length > FILTER_LIMITS.keywordLength) {
    out.push({ key: 'sub.keywordTooLong', params: { n: FILTER_LIMITS.keywordLength } })
  }
  return out
}
