import { requestData } from '@/api/msg'
import type { AccountVO, PageVO } from '@/api/types'

const PAGE_SIZE = 200

/** 账号下拉要覆盖全量已注册账号，而不是只装第一页；每页 200 与服务端上限一致。 */
export async function listAllAccounts(): Promise<AccountVO[]> {
  const out: AccountVO[] = []
  let page = 1
  for (;;) {
    const data = await requestData<PageVO<AccountVO>>('account.list', { page, page_size: PAGE_SIZE })
    const rows = data.list ?? []
    out.push(...rows)
    if (!data.has_more || rows.length === 0) return out
    page++
  }
}
