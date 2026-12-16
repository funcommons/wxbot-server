/**
 * 会话 ID → 显示名（备注 → 名字 → 用户名），全站共用一份缓存。
 *
 * 订阅页的三处都靠它把会话 ID 换成人看得懂的名字：列表里的条件摘要、编辑表单里已选的会话、选择会话弹窗。
 *
 * 解析走 `subscription.preview`，filter 只带 `chats`（精确清单）：清单里的会话必然命中，服务端直接按清单
 * 从<b>会话名称目录</b>里取名——不查库。这份目录就是「按群名 / 备注订阅」的条件判定用的那一份（通讯录的昵称与备注、
 * 群名、会话显示名），所以界面上的名字和条件实际匹配的名字是同一份；群也能显示群名，不会只剩 `xxx@chatroom`
 * （通讯录接口 `contact.list` 只认联系人表）。一条消息带一批（回执最多列 50 个），几批合成一次推送——
 * WebSocket 上按主体限流，每类消息每分钟 120 次。
 *
 * 同一个会话的名字一分钟内不重取，正在取的合并成一次：列表每刷新一遍、弹窗每翻一页都会来问一轮，不设这道闸的话
 * 每轮都是白问，还占着 `subscription.preview` 的限流额度（列表里写条件时的命中预览用的是同一份额度）。
 * 请求失败的（断线、被限流）不记时间，下次调用接着问。
 *
 * 名称目录随匹配器快照刷新（30 秒一次）：刚同步进来的会话最迟半个周期后才有名字，之前先显示会话自带的
 * 显示名 / 用户名；目录里改了名字，界面上最迟一分钟 + 半个周期后跟上。查不到就显示用户名。
 */
import { ref } from 'vue'
import { pushAll, type Envelope } from '@/api/msg'
import type { SubscriptionPreview } from '@/api/types'

/** `subscription.preview` 的回执一次最多列多少个会话（与服务端的 LIMIT 一致：一批就问这么多）。 */
export const LOOKUP_BATCH = 50
/** 问到过的名字多久之内不再重取（毫秒）。 */
export const NAME_TTL_MS = 60_000

/** 会话 ID → 显示名。全站共用：会话名是全局事实，换页不必重查。 */
const names = ref<Record<string, string>>({})
/** 上次问到答案（查到名字、或确认目录里没有）的时刻。 */
const askedAt = new Map<string, number>()
/** 正在问的：并发问到同一个会话时只有第一次真的发请求。 */
const inflight = new Set<string>()

export function useChatNames() {
  /** 显示名：查到过用查到的，没查过（或目录里没有）就是会话 ID 本身。 */
  function nameOf(u?: string | null): string {
    if (!u) return ''
    return names.value[u] || u
  }

  /**
   * 解析一批会话 ID 的显示名：一分钟内问过的、正在问的都跳过。
   * 不抛错：查不到就显示会话 ID——条件摘要不该因为取名字失败而整页报错。
   */
  async function resolve(usernames: Iterable<string>): Promise<void> {
    const now = Date.now()
    const todo = [...new Set([...usernames].filter((u) => u && u.trim()))].filter((u) =>
      !inflight.has(u) && !(now - (askedAt.get(u) ?? -Infinity) < NAME_TTL_MS))
    if (!todo.length) return
    todo.forEach((u) => inflight.add(u))
    const batches: string[][] = []
    for (let i = 0; i < todo.length; i += LOOKUP_BATCH) batches.push(todo.slice(i, i + LOOKUP_BATCH))
    let replies: Envelope[]
    try {
      replies = await pushAll(...batches.map((batch) => ({
        type: 'subscription.preview', data: { filter: { chats: batch } },
      })))
    } catch {
      todo.forEach((u) => inflight.delete(u))            // 连接断了且 HTTP 回退也没成：下次再问
      return
    }
    const at = Date.now()
    batches.forEach((batch, k) => {
      const reply = replies[k]
      if (!reply || reply.code !== 0) {                  // 被限流等：这一批不算问过，不记时间
        batch.forEach((u) => inflight.delete(u))
        return
      }
      batch.forEach((u) => { inflight.delete(u); askedAt.set(u, at) })
      const list = (reply.data as SubscriptionPreview | null)?.list ?? []
      for (const c of list) {
        // 目录里没有名字的会话不出名字：保持回退显示
        if (c.remark || c.name) names.value[c.username] = c.remark || c.name || c.username
      }
    })
  }

  return { names, nameOf, resolve }
}
