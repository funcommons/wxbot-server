<template>
  <div class="app-page">
    <FcSectionHeader :title="t('sub.title')">
      <template #actions>
        <FcButton variant="primary" :icon="Plus" @click="openCreate">{{ t('sub.create') }}</FcButton>
      </template>
    </FcSectionHeader>

    <FcFilterBar>
      <FcSelect v-model="consumerFilter" :options="consumerOptions" clearable :aria-label="t('sub.consumerId')"
                :placeholder="t('sub.consumerId')" style="width: 220px" @change="reload" />
      <AccountFilterSelect v-model="accountFilter" @change="reload" @loaded="onAccountsLoaded" />
      <FcSegmented v-model="statusFilter" :options="statusOptions" :aria-label="t('sub.enabled')" @change="reload" />
    </FcFilterBar>

    <FcSection>
      <FcTable :data="rows" :loading="loading" stripe>
        <el-table-column :label="t('col.name')" min-width="190">
          <template #default="{ row }">
            <div class="sub-name" :title="`ID ${row.id}`">{{ row.name || t('sub.unnamed') }}</div>
            <!-- 认得的消费者显示名字（与筛选项同一份清单）；清单只取了前 100 个，认不出的回退显示 ID -->
            <div class="sub-sub" :title="row.consumer_id">{{ consumerName(row.consumer_id) || row.consumer_id }}</div>
          </template>
        </el-table-column>
        <el-table-column :label="t('sub.filter')" min-width="320">
          <template #default="{ row }">
            <!-- 条件写成人话：会话范围（已选会话 / 群聊条件 / 联系人条件）与收窄项（账号 / 发送者 / 类型 / 关键字 / 撤回）各一个标签 -->
            <div v-if="partsOf(row).length" class="cond-tags">
              <FcTag v-for="(p, i) in partsOf(row)" :key="i" :color="PART_COLOR[p.kind]" :title="p.text">{{ p.text }}</FcTag>
            </div>
            <FcTag v-else color="gray">{{ t('sub.allMsgs') }}</FcTag>
          </template>
        </el-table-column>
        <el-table-column :label="t('sub.deliveryMode')" width="130">
          <template #default="{ row }">
            <FcTag :color="row.delivery_mode === 'WEBHOOK' ? 'warning' : 'gray'">
              {{ row.delivery_mode === 'WEBHOOK' ? t('sub.webhook') : t('sub.poll') }}
            </FcTag>
          </template>
        </el-table-column>
        <el-table-column :label="t('sub.enabled')" width="90">
          <template #default="{ row }">
            <FcSwitch :model-value="isEnabled(row)" :aria-label="t('sub.enabledOf', { name: row.name || row.id })"
                      @update:model-value="((v: string | number | boolean) => toggle(row, Boolean(v)))" />
          </template>
        </el-table-column>
        <el-table-column :label="t('col.actions')" fixed="right" width="190">
          <template #default="{ row }">
            <FcButton variant="text" size="sm" @click="openEdit(row)">{{ t('common.edit') }}</FcButton>
            <FcButton variant="text" size="sm" @click="openDeliveries(row)">{{ t('dlv.title') }}</FcButton>
            <FcButton variant="text" size="sm" type="danger" @click="onDelete(row)">{{ t('common.delete') }}</FcButton>
          </template>
        </el-table-column>
      </FcTable>
      <FcPagination v-model:current-page="page" v-model:page-size="pageSize" :total="total"
                    style="margin-top: 12px; justify-content: flex-end" @change="load" />
    </FcSection>

    <!-- 投递明细 -->
    <!-- 940px：投递表各列宽度之和是 880，抽屉窄了表格就得横向滚动（固定的操作列还盖住半张表）；手机上自动收成 100vw，表改成逐行堆叠 -->
    <FcDrawer v-model:open="dlvOpen" :title="t('dlv.titleOf', { name: dlvSubName })" size="min(940px, 100vw)" append-to-body>
      <template v-if="dlvOpen">
      <FcFilterBar>
        <FcSegmented v-model="dlvStatus" :options="dlvStatusOptions" :aria-label="t('col.status')"
                     @change="dlvPage = 1; loadDeliveries()" />
        <FcButton variant="secondary" size="sm" @click="onSkipPending">{{ t('dlv.skipAll') }}</FcButton>
        <FcButton variant="secondary" size="sm" @click="onRequeueDead">{{ t('dlv.requeueDead') }}</FcButton>
      </FcFilterBar>
      <FcTable :data="deliveries" :loading="dlvLoading" stripe>
        <el-table-column label="ID" width="170">
          <template #default="{ row }"><span class="mono" :title="row.id">{{ row.id }}</span></template>
        </el-table-column>
        <el-table-column :label="t('col.status')" width="120">
          <template #default="{ row }">
            <FcTag :color="dlvColor(row.status)" size="sm">{{ row.status }}</FcTag>
          </template>
        </el-table-column>
        <el-table-column :label="t('task.attempts')" width="90" align="right" class-name="num">
          <template #default="{ row }">{{ row.attempts }}/{{ row.max_attempts }}</template>
        </el-table-column>
        <el-table-column :label="t('dlv.responseCode')" width="110">
          <template #default="{ row }">{{ row.response_code ?? '—' }}</template>
        </el-table-column>
        <el-table-column :label="t('task.error')" min-width="140" show-overflow-tooltip>
          <template #default="{ row }">{{ row.error || '—' }}</template>
        </el-table-column>
        <el-table-column :label="t('tok.expiresAt')" width="160">
          <template #default="{ row }">{{ fmtTime(row.delivered_at || row.next_attempt_at || row.created_at) }}</template>
        </el-table-column>
        <el-table-column :label="t('col.actions')" fixed="right" width="90">
          <template #default="{ row }">
            <FcButton v-if="row.status === 'DELIVERED' || row.status === 'SKIPPED'" variant="text" size="sm"
                      @click="onRedeliver(row)">{{ t('dlv.redeliver') }}</FcButton>
          </template>
        </el-table-column>
      </FcTable>
      <FcPagination v-model:current-page="dlvPage" v-model:page-size="dlvPageSize" :total="dlvTotal"
                    style="margin-top: 12px; justify-content: flex-end" @change="loadDeliveries" />
      </template>
    </FcDrawer>

    <!-- 新建 / 编辑订阅 -->
    <SubscriptionFormDialog v-model:open="formOpen" :subscription="editing" :consumers="consumers" :accounts="accounts"
                            :initial-account="accountFilter" @saved="load" />
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import {
  FcSectionHeader, FcSection, FcFilterBar, FcTable, FcTag, FcSwitch, FcButton, FcSelect,
  FcPagination, FcDrawer, FcSegmented, type SelectOption,
} from '@/components/sdk'
import SubscriptionFormDialog from '@/components/SubscriptionFormDialog.vue'
import AccountFilterSelect from '@/components/AccountFilterSelect.vue'
import { requestData, errorText, useEvents } from '@/api/msg'
import { describeFilter, parseFilter, type FilterLabels, type FilterPart } from '@/api/subscriptionFilter'
import type { AccountVO, PageVO, SubscriptionVO, ConsumerVO } from '@/api/types'
import { confirmAction, fmtTime } from '@/composables'
import { useChatNames } from '@/composables/useChatNames'

interface DeliveryRow {
  id: string; status: string; attempts?: number; max_attempts?: number
  response_code?: number; error?: string; delivered_at?: string
  next_attempt_at?: string; created_at?: string
}

const { t } = useI18n()
const route = useRoute()
const { nameOf, resolve } = useChatNames()
const rows = ref<SubscriptionVO[]>([])
const consumers = ref<ConsumerVO[]>([])
const accounts = ref<AccountVO[]>([])
const loading = ref(false)
const page = ref(1)
const pageSize = ref(20)
const total = ref(0)
const consumerFilter = ref('')
const accountFilter = ref(typeof route.query.account === 'string' ? route.query.account : '')
/** '' = 全部；'1' / '0' = 只看启用 / 停用（subscription.list 的 enabled 过滤）。 */
const statusFilter = ref('')

/**
 * 逻辑时钟：发一次列表请求、行内开关改动落库一次，各走一格——用来判一份列表响应是不是在开关改动<b>之前</b>发出的。
 * `switchedAt`：开关刚改过的订阅（id → 落库那一格的时钟 + 改后的状态）。
 *
 * 没有它会有这样的竞态：刚点完筛选（列表正在重取）就点行内开关——开关的回执先到、列表的回执后到，
 * 列表带的是改动之前的旧状态，会把界面上的开关拨回去（接口里已经是停用，界面还显示启用）；
 * 这时再点一下，发出去的还是「停用」。比列表请求更晚落库的开关改动，装列表时以开关为准。
 */
let clock = 0
const switchedAt = new Map<string, { at: number; enabled: number }>()

const consumerOptions = ref<{ label: string; value: string }[]>([])
const statusOptions = computed<SelectOption[]>(() => [
  { label: t('common.all'), value: '' },
  { label: t('common.enabled'), value: '1' },
  { label: t('common.disabled'), value: '0' },
])

/** 每行摘要里最多点名几个会话，其余并成「等 N 个」（与 labels.named 同一个数）。 */
const NAMED = 3

/** 条件摘要的文案（subscriptionFilter.ts 不碰 i18n，由这里取好了传进去）。 */
const labels = computed<FilterLabels>(() => ({
  anyGroup: t('sub.anyGroup'), anyContact: t('sub.anyContact'), and: t('sub.andWord'),
  groupKind: t('sub.kindGroup'), contactKind: t('sub.kindContact'),
  groupFields: [t('sub.groupId'), t('sub.groupName'), t('sub.groupRemark')],
  contactFields: [t('sub.contactId'), t('sub.contactName'), t('sub.contactRemark')],
  chats: t('sub.dChats'), accounts: t('sub.dAccounts'), senders: t('sub.dSenders'), types: t('sub.dTypes'),
  keyword: t('sub.dKeyword'), noRevoked: t('sub.dNoRevoked'),
  // 「等 {n} 个」要带着 n 取：vue-i18n 在 t() 里就把占位符填掉了，不带参数取出来的是「等  个」，事后再替换 {n} 是替换不到的
  more: (n: number) => t('sub.dMore', { n }), named: 3,
}))

/** 会话范围的标签用主色，收窄项（关键字 / 发送者 …）用灰色：一眼看得出「订阅了哪些会话」。 */
const PART_COLOR: Record<FilterPart['kind'], 'primary' | 'gray'> = {
  chats: 'primary', groups: 'primary', contacts: 'primary',
  accounts: 'gray', senders: 'gray', types: 'gray', keyword: 'gray', revoked: 'gray',
}

function partsOf(row: SubscriptionVO): FilterPart[] {
  return describeFilter(parseFilter(row.filter), labels.value, nameOf,
    (account) => accounts.value.find((a) => a.account === account)?.wxid || account)
}

/** 订阅所属消费者的名字；清单里没有的回空串，调用处改显示 ID。 */
function consumerName(id?: string) { return consumers.value.find((c) => c.id === id)?.name ?? '' }
function isEnabled(row: SubscriptionVO) { return row.enabled === 1 || row.enabled === true }

function syncConsumerOptions() {
  consumerOptions.value = [
    { label: t('common.all'), value: '' },
    ...consumers.value.map((c) => ({ label: `${c.name} (${String(c.id).slice(0, 8)}…)`, value: c.id })),
  ]
}

/**
 * 列表请求的序号：只认最新一次请求的回包。两次请求交叠时（刚点完筛选又翻页，前一个还没回来），晚到的旧回包
 * 带的是上一个筛选 / 上一页的行，装上来就把新的盖掉了；开关那边的记录也可能已经被新回包撤了，旧状态就此留在界面上。
 */
let loadSeq = 0

async function load() {
  const sentAt = ++clock
  const seq = ++loadSeq
  loading.value = true
  try {
    // 消息化接口的字段一律 snake_case。enabled 是 v1.2.0 才真正生效的可选过滤（此前适配层读了没传）
    const data = await requestData<PageVO<SubscriptionVO>>('subscription.list', {
      page: page.value, page_size: pageSize.value,
      ...(consumerFilter.value ? { consumer_id: consumerFilter.value } : {}),
      ...(accountFilter.value ? { account: accountFilter.value } : {}),
      ...(statusFilter.value !== '' ? { enabled: Number(statusFilter.value) } : {}),
    })
    if (seq !== loadSeq) return                // 后面又发过请求：这份回包过期了，丢弃
    rows.value = (data.list ?? []).map((row) => {
      const sw = switchedAt.get(row.id)
      return sw && sw.at > sentAt ? { ...row, enabled: sw.enabled } : row      // 列表发出去之后开关才落库的：以开关为准
    })
    // 比这次请求更早落库的开关改动：这份列表已经是改过之后的了，记录可以撤了
    for (const [id, sw] of switchedAt) if (sw.at < sentAt) switchedAt.delete(id)
    total.value = Number(data.total)
    // 条件里逐个选中的会话换成显示名（备注 → 名字），查不到就显示会话 ID。每行只解析摘要里会点名的头几个
    // （多出来的并成「等 N 个」）：一页最多 20 行 × 3 个，问过的名字一分钟内不再问，不会撞上每类消息的限流
    resolve(rows.value.flatMap((r) => (parseFilter(r.filter).chats ?? []).slice(0, NAMED)))
  } catch (e) {
    if (seq === loadSeq) ElMessage.error(errorText(e))
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

function reload() {
  page.value = 1
  load()
}

async function loadConsumers() {
  try {
    const data = await requestData<PageVO<ConsumerVO>>('consumer.list', { page: 1, page_size: 100 })
    consumers.value = data.list ?? []
    syncConsumerOptions()
  } catch { /* 列表页可独立于消费者页使用 */ }
}

/** 列表筛选的共享下拉（含 15 秒静默刷新）每次取回账号清单时同步给表单的账号多选；取不到不阻塞（那一项留空即可）。 */
function onAccountsLoaded(list: AccountVO[]) {
  accounts.value = list
}

// ---- 新建 / 编辑（表单在 SubscriptionFormDialog 里） ----
const formOpen = ref(false)
const editing = ref<SubscriptionVO | null>(null)

function openCreate() {
  editing.value = null
  formOpen.value = true
}

function openEdit(row: SubscriptionVO) {
  editing.value = row
  formOpen.value = true
}

async function toggle(row: SubscriptionVO, v: boolean) {
  try {
    await requestData('subscription.update', { subscription_id: row.id, enabled: v ? 1 : 0 })
    const enabled = v ? 1 : 0
    switchedAt.set(row.id, { at: ++clock, enabled })
    // 按 id 落到当前这一行上：请求在途的那一会儿，列表可能已经换了一批行对象
    const live = rows.value.find((r) => r.id === row.id)
    if (live) live.enabled = enabled
    ElMessage.success(t('sub.updatedOk'))
    // 正按状态筛选时，这一行已经不属于当前筛选：重取列表，别留一行「看着不对」的
    if (statusFilter.value !== '') await load()
  } catch (e) {
    ElMessage.error(errorText(e))
  }
}

async function onDelete(row: SubscriptionVO) {
  if (!(await confirmAction(t('sub.delete'), t('sub.deleteConfirm', { name: row.name || t('sub.unnamed') }), t('common.delete')))) return
  try {
    await requestData('subscription.delete', { subscription_id: row.id })
    ElMessage.success(t('sub.deletedOk'))
    await load()
  } catch (e) {
    ElMessage.error(errorText(e))
  }
}

// ---- 投递明细 ----
const dlvOpen = ref(false)
const dlvLoading = ref(false)
const dlvSubId = ref('')
const dlvSubName = ref('')
const dlvStatus = ref('')
const dlvPage = ref(1)
const dlvPageSize = ref(20)
const dlvTotal = ref(0)
const deliveries = ref<DeliveryRow[]>([])

const dlvStatusOptions = computed<SelectOption[]>(() => [
  { label: t('common.all'), value: '' },
  { label: 'PENDING', value: 'PENDING' },
  { label: 'DELIVERED', value: 'DELIVERED' },
  { label: 'DEAD', value: 'DEAD' },
  { label: 'SKIPPED', value: 'SKIPPED' },
])

function dlvColor(s: string) {
  return s === 'DELIVERED' ? 'success' : s === 'DEAD' ? 'danger'
    : s === 'SKIPPED' ? 'gray' : s === 'PENDING' ? 'gray' : 'warning'
}

function openDeliveries(row: SubscriptionVO) {
  dlvSubId.value = row.id
  dlvSubName.value = row.name || row.id
  dlvStatus.value = ''
  dlvPage.value = 1
  dlvOpen.value = true
  loadDeliveries()
}

async function loadDeliveries() {
  dlvLoading.value = true
  try {
    const data = await requestData<PageVO<DeliveryRow>>('delivery.list', {
      subscription_id: dlvSubId.value, page: dlvPage.value, page_size: dlvPageSize.value,
      ...(dlvStatus.value ? { status: dlvStatus.value } : {}),
    })
    deliveries.value = data.list ?? []
    dlvTotal.value = Number(data.total)
  } catch (e) {
    ElMessage.error(errorText(e))
  } finally {
    dlvLoading.value = false
  }
}

async function onRedeliver(row: DeliveryRow) {
  if (!(await confirmAction(t('dlv.redeliver'), t('dlv.redeliverConfirm'), t('dlv.redeliver')))) return
  try {
    await requestData('delivery.redeliver', { delivery_id: row.id })
    ElMessage.success(t('dlv.redeliverOk'))
    await loadDeliveries()
  } catch (e) {
    ElMessage.error(errorText(e))
  }
}

/** 跳过全部待投递（清队）：PENDING → SKIPPED，原消息不动；之后可在订阅记录里重投找回。 */
async function onSkipPending() {
  if (!(await confirmAction(t('dlv.skipAll'), t('dlv.skipAllConfirm'), t('dlv.skipAll')))) return
  try {
    const { skipped } = await requestData<{ skipped: number }>('delivery.skip_pending',
      { subscription_id: dlvSubId.value })
    ElMessage.success(t('dlv.skipAllOk', { n: Number(skipped ?? 0) }))
    await loadDeliveries()
  } catch (e) {
    ElMessage.error(errorText(e))
  }
}

async function onRequeueDead() {
  if (!(await confirmAction(t('dlv.requeueDead'), t('dlv.requeueConfirm'), t('dlv.requeueDead')))) return
  try {
    const { requeued } = await requestData<{ requeued: number }>('delivery.requeue_dead',
      { subscription_id: dlvSubId.value })
    ElMessage.success(t('dlv.requeueOk', { n: Number(requeued ?? 0) }))
    await loadDeliveries()
  } catch (e) {
    ElMessage.error(errorText(e))
  }
}

onMounted(() => {
  loadConsumers()
  load()
  // 实时：投递状态一变，开着的投递明细抽屉跟着刷新
  useEvents(['delivery.changed'], () => { if (dlvOpen.value) loadDeliveries() }, 500)
})
</script>

<style scoped lang="scss">
.sub-name { font-weight: 500; color: var(--app-text); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.sub-sub { font-size: 12px; color: var(--app-text-tertiary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.cond-tags { display: flex; flex-wrap: wrap; gap: 4px; }
.cond-tags :deep(.fc-tag) { max-width: 100%; }
/* 窄容器下表格改成逐行堆叠（FcTable 的 is-stacked）：名称可以折行，不再省略——手机上没有悬停，省略掉的就看不到了 */
:deep(.fc-table.is-stacked) .sub-name { white-space: normal; overflow: visible; text-overflow: clip; overflow-wrap: anywhere; }
.mono { font-family: Consolas, 'Courier New', monospace; font-size: 12px; }
</style>
