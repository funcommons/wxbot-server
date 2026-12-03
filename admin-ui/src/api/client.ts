// 服务端 HTTP 的最底层原语：ApiResponse 信封 + 固定 admin token（服务端过滤器透明换 JWT）。
// 页面不要直接用它——业务调用一律走 msg.ts（消息化接口的 push / pull，传输是 HTTP 还是 WebSocket 由它决定）；
// 这里只负责「带上凭据发一个请求、解析外层信封、被踢下线时清理登录态」。
import { useAuthStore } from '@/store/auth'

/** framework4j 的 ApiResponse（线上 snake_case；success / fail 是框架自带的布尔字段）。 */
export interface Envelope<T> {
  code: number
  message: string
  data: T
  error?: { field: string; code: string; message: string; rejectedValue?: unknown }[] | null
  trace_id?: string
  timestamp?: number
  success?: boolean
  fail?: boolean
}

/** 业务失败（code ≠ 0）或传输失败（code 为负数，message 是 err.* 文案键）。 */
export class ApiError extends Error {
  code: number
  constructor(code: number, message: string) {
    super(message)
    this.name = 'ApiError'
    this.code = code
  }
}

/** 被服务端拒绝登录态的码：未登录 / 令牌失效 / 令牌过期。 */
export function isKicked(code: number): boolean {
  return code === 10200 || code === 10201 || code === 10202
}

/**
 * 发一个请求并解析外层信封。外层 code：0 = 成功，10700 = 批量部分成功（由调用方逐条看回执），
 * 其余一律抛 {@link ApiError}；被踢下线的码先清理登录态再抛（路由守卫会把页面带回登录页）。
 */
export async function requestEnvelope<T>(method: string, path: string, body?: unknown): Promise<Envelope<T>> {
  const auth = useAuthStore()
  let resp: Response
  try {
    resp = await fetch(path, {
      method,
      headers: {
        'Content-Type': 'application/json',
        ...(auth.token ? { Authorization: 'Bearer ' + auth.token } : {}),
      },
      body: body === undefined ? undefined : JSON.stringify(body),
    })
  } catch {
    throw new ApiError(-2, 'connFail')
  }
  let env: Envelope<T>
  try {
    env = (await resp.json()) as Envelope<T>
  } catch {
    throw new ApiError(-3, 'badResponse')
  }
  if (isKicked(env.code)) {
    // 固定 token 模式下意味着服务端配置已更换——踢回登录
    auth.logout()
    throw new ApiError(env.code, 'kicked')
  }
  if (env.code !== 0 && env.code !== 10700) throw new ApiError(env.code, env.message)
  return env
}
