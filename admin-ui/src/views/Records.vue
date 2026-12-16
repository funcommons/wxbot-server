<template>
  <div class="app-page">
    <FcSectionHeader :title="t('rec.title')">
      <template #actions>
        <span class="rec-hint">{{ t('rec.hint') }}</span>
      </template>
    </FcSectionHeader>

    <!-- 积压概览（delivery.stats）：五档状态各一张卡。点击卡片 = 把列表筛到那一档。
         用原生 button（section 不允许 button 角色，axe aria-allowed-role），键盘语义由元素自带；外观镜像 FcSectionCard。 -->
    <div class="stat-grid">
      <button v-for="card in cards" :key="card.key" type="button" class="stat-card"
              :class="{ 'is-active': statusFilter === card.value }"
              :aria-label="t('rec.status') + '：' + card.label + '，' + Number(card.count)"
              @click="statusFilter = card.value; reload()">
        <div class="stat-label">{{ card.label }}</div>
        <div class="stat-value">{{ Number(card.count) }}</div>
      </button>
    </div>
    <div class="oldest-line" :class="{ 'is-empty': !stats?.totals?.oldest_pending_at }">
      <template v-if="stats?.totals?.oldest_pending_at">{{ t('rec.oldestPending', { time: fmtTime(stats.totals.oldest_pending_at) }) }}</template>
      <template v-else>{{ t('rec.noBacklog') }}</template>
    </div>

    <FcFilterBar>
      <AccountFilterSelect v-model="accountFilter" @change="onAccountChange" @loaded="accounts = $event" />
      <FcSelect v-model="consumerFilter" :options="consumerOptions" clearable :aria-label="t('rec.consumer')"
                :placeholder="t('rec.allConsumers')" style="width: 200px" @change="reload" />
      <FcSelect v-model="subFilter" :options="subOptions" clearable :aria-label="t('rec.subscription')"
                :placeholder="t('rec.allSubs')" style="width: 220px" @change="reload" />
      <FcSegmented v-model="statusFilter" :options="statusOptions" :aria-label="t('rec.status')" @change="reload" />
    </FcFilterBar>

    <FcSection>
      <!-- 列预算 ~1020px：1440 宽的容器放得下（超出会触发 FcTable 的窄容器堆叠，桌面端不该堆叠）。
           尝试并进状态列副行、响应码并进错误列、到期/投递时间并进时间列副行。 -->
      <FcTable :data="rows" :loading="loading" stripe>
        <el-table-column label="ID" width="130">
          <template #default="{ row }"><div class="mono cell-ellipsis" :title="row.id">{{ row.id }}</div></template>
        </el-table-column>
        <el-table-column :label="t('rec.time')" width="160">
          <template #default="{ row }">
            <div class="cell-main">{{ fmtTime(row.created_at) }}</div>
            <div v-if="timeNote(row)" class="cell-sub" :title="timeNoteTitle(row)">{{ timeNote(row) }}</div>
          </template>
        </el-table-column>
        <el-table-column :label="t('rec.consumer')" min-width="100">
          <template #default="{ row }">
            <div class="cell-main" :title="row.consumer_name || row.consumer_id">{{ row.consumer_name || row.consumer_id }}</div>
            <div v-if="row.consumer_name" class="cell-sub" :title="row.consumer_id">{{ row.consumer_id }}</div>
          </template>
        </el-table-column>
        <el-table-column :label="t('rec.subscription')" min-width="110">
          <template #default="{ row }">
            <div class="cell-main" :title="row.subscription_name || row.subscription_id">{{ row.subscription_name || t('rec.subUnnamed') }}</div>
            <div v-if="row.subscription_name" class="cell-sub" :title="row.subscription_id">{{ row.subscription_id }}</div>
          </template>
        </el-table-column>
        <el-table-column :label="t('rec.message')" min-width="190">
          <template #default="{ row }">
            <template v-if="row.message">
              <div class="cell-main" :title="t('rec.msgOf', { type: row.message.type_name, chat: row.message.chat_username })">
                {{ t('rec.msgOf', { type: row.message.type_name, chat: row.message.chat_username }) }}
              </div>
              <div class="cell-sub" :title="row.message.body || ''">{{ row.message.body || '—' }}</div>
              <div v-if="row.source_accounts?.length" class="cell-sub" :title="sourceText(row)">
                {{ t('tok.sourceAccounts') }}：{{ sourceText(row) }}
              </div>
            </template>
            <span v-else class="cell-sub">{{ t('rec.noMsg') }}</span>
          </template>
        </el-table-column>
        <el-table-column :label="t('rec.status')" width="100">
          <template #default="{ row }">
            <FcTag :color="statusColor(row.status)" size="sm">{{ statusLabel(row.status) }}</FcTag>
            <div class="cell-sub" :title="`${t('rec.attempts')}：${row.attempts}/${row.max_attempts}`">{{ row.attempts }}/{{ row.max_attempts }}</div>
          </template>
        </el-table-column>
        <el-table-column :label="t('rec.errResp')" min-width="120">
          <template #default="{ row }">
            <div class="cell-main" :title="errorMain(row)">{{ errorMain(row) }}</div>
            <div v-if="row.error && row.response_code" class="cell-sub">HTTP {{ row.response_code }}</div>
          </template>
        </el-table-column>
        <el-table-column :label="t('col.actions')" fixed="right" width="110">
          <template #default="{ row }">
            <FcButton v-if="row.status === 'PENDING'" variant="text" size="sm"
                      @click="onSkip(row)">{{ t('rec.skip') }}</FcButton>
            <FcButton v-if="row.status === 'DELIVERED' || row.status === 'SKIPPED'" variant="text" size="sm"
                      @click="onResub(row)">{{ t('rec.resub') }}</FcButton>
          </template>
        </el-table-column>
      </FcTable>
      <FcPagination v-model:current-page="page" v-model:page-size="pageSize" :total="total"
                    style="margin-top: 12px; justify-content: flex-end" @change="load" />
    </FcSection>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import {
  FcSectionHeader, FcSection, FcFilterBar, FcTable, FcTag, FcButton, FcSelect,
  FcPagination, FcSegmented, type SelectOption,
} from '@/components/sdk'
import { requestData, errorText, useEvents } from '@/api/msg'
import AccountFilterSelect from '@/components/AccountFilterSelect.vue'
import type { AccountVO, ConsumerVO, DeliveryRecordRow, DeliveryStats, PageVO, SubscriptionVO } from '@/api/types'
import { confirmAction, fmtTime } from '@/composables'

const { t } = useI18n()
const route = useRoute()
const rows = ref<DeliveryRecordRow[]>([])
const stats = ref<DeliveryStats | null>(null)
const consumers = ref<ConsumerVO[]>([])
const subscriptions = ref<SubscriptionVO[]>([])
const accounts = ref<AccountVO[]>([])
const loading = ref(false)
const page = ref(1)
const pageSize = ref(20)
const total = ref(0)
const consumerFilter = ref('')
const accountFilter = ref(typeof route.query.account === 'string' ? route.query.account : '')
const subFilter = ref('')
/** '' = 全部；其余是 delivery.list 的 status 过滤闭集（大写英文值）。 */
const statusFilter = ref('')

/**
 * 列表请求的序号：只认最新一次请求的回包（与订阅页同一套守卫——筛选连点 / 翻页交叠时，晚到的旧回包
 * 会把新筛选的行盖掉）。
 */
let loadSeq = 0
let statsSeq = 0
let subscriptionSeq = 0

const consumerOptions = ref<{ label: string; value: string }[]>([])
const subOptions = ref<{ label: string; value: string }[]>([])
const statusOptions = computed<SelectOption[]>(() => [
  { label: t('common.all'), value: '' },
  { label: t('rec.stPending'), value: 'PENDING' },
  { label: t('rec.stDispatched'), value: 'DISPATCHED' },
  { label: t('rec.stDelivered'), value: 'DELIVERED' },
  { label: t('rec.stDead'), value: 'DEAD' },
  { label: t('rec.stSkipped'), value: 'SKIPPED' },
])

/** 积压概览五张卡（delivery.stats 的 totals；counts 是 Long 落 String，展示时 Number()）。 */
const cards = computed(() => [
  { key: 'pending', label: t('rec.statPending'), count: stats.value?.totals?.pending ?? '0', value: 'PENDING' },
  { key: 'dispatched', label: t('rec.statDispatched'), count: stats.value?.totals?.dispatched ?? '0', value: 'DISPATCHED' },
  { key: 'delivered', label: t('rec.statDelivered'), count: stats.value?.totals?.delivered ?? '0', value: 'DELIVERED' },
  { key: 'dead', label: t('rec.statDead'), count: stats.value?.totals?.dead ?? '0', value: 'DEAD' },
  { key: 'skipped', label: t('rec.statSkipped'), count: stats.value?.totals?.skipped ?? '0', value: 'SKIPPED' },
])

function statusColor(s: string) {
  return s === 'DELIVERED' ? 'success' : s === 'DEAD' ? 'danger'
    : s === 'DISPATCHED' ? 'warning' : s === 'SKIPPED' ? 'gray' : 'primary'
}
function statusLabel(s: string) {
  return s === 'PENDING' ? t('rec.stPending') : s === 'DISPATCHED' ? t('rec.stDispatched')
    : s === 'DELIVERED' ? t('rec.stDelivered') : s === 'DEAD' ? t('rec.stDead') : t('rec.stSkipped')
}

/** 时间列副行：已投递 → 投递时刻；重试过的待投递 → 下次重试时刻（省年/秒，悬停 title 有全量）。 */
function timeNote(row: DeliveryRecordRow): string {
  const short = (v?: string | null) => (v && v.includes('T') ? fmtTime(v).slice(5, 16) : '')
  if (row.status === 'DELIVERED' && row.delivered_at) return `${t('rec.deliveredShort')} ${short(row.delivered_at)}`
  if (row.status === 'PENDING' && row.attempts > 0) return `${t('rec.nextRetry')} ${short(row.next_attempt_at)}`
  return ''
}
function timeNoteTitle(row: DeliveryRecordRow): string {
  return row.status === 'DELIVERED'
    ? `${t('rec.deliveredShort')}：${fmtTime(row.delivered_at)}`
    : `${t('rec.nextRetry')}：${fmtTime(row.next_attempt_at)}`
}

/** 错误列主行：有错误文案显错误，否则只有响应码时显 HTTP 码。 */
function errorMain(row: DeliveryRecordRow): string {
  return row.error || (row.response_code ? `HTTP ${row.response_code}` : '—')
}
function sourceText(row: DeliveryRecordRow): string {
  return (row.source_accounts ?? [])
    .map((account) => accounts.value.find((a) => a.account === account)?.wxid || account).join(' / ')
}

async function load() {
  const seq = ++loadSeq
  loading.value = true
  try {
    const data = await requestData<PageVO<DeliveryRecordRow>>('delivery.list', {
      page: page.value, page_size: pageSize.value,
      ...(consumerFilter.value ? { consumer_id: consumerFilter.value } : {}),
      ...(accountFilter.value ? { account: accountFilter.value } : {}),
      ...(subFilter.value ? { subscription_id: subFilter.value } : {}),
      ...(statusFilter.value !== '' ? { status: statusFilter.value } : {}),
    })
    if (seq !== loadSeq) return
    rows.value = data.list ?? []
    total.value = Number(data.total)
  } catch (e) {
    if (seq === loadSeq) ElMessage.error(errorText(e))
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

async function loadStats() {
  const seq = ++statsSeq
  try {
    const data = await requestData<DeliveryStats>('delivery.stats', {
      ...(consumerFilter.value ? { consumer_id: consumerFilter.value } : {}),
      ...(accountFilter.value ? { account: accountFilter.value } : {}),
      ...(subFilter.value ? { subscription_id: subFilter.value } : {}),
    })
    if (seq !== statsSeq) return
    stats.value = data
  } catch (e) {
    if (seq === statsSeq) ElMessage.error(errorText(e))
  }
}

function reload() {
  page.value = 1
  load()
  loadStats()
}

function onAccountChange() {
  subscriptionSeq++
  subFilter.value = ''
  reload()
  loadSubscriptions()
}

async function loadConsumers() {
  try {
    const data = await requestData<PageVO<ConsumerVO>>('consumer.list', { page: 1, page_size: 100 })
    consumers.value = data.list ?? []
    consumerOptions.value = [
      { label: t('rec.allConsumers'), value: '' },
      ...consumers.value.map((c) => ({ label: c.name, value: c.id })),
    ]
  } catch { /* 消费者清单失败不影响记录页 */ }
}

async function loadSubscriptions() {
  const mine = ++subscriptionSeq
  const scope = accountFilter.value
  try {
    const data = await requestData<PageVO<SubscriptionVO>>('subscription.list', {
      page: 1, page_size: 200, ...(scope ? { account: scope } : {}),
    })
    if (mine !== subscriptionSeq || scope !== accountFilter.value) return
    subscriptions.value = data.list ?? []
    subOptions.value = [
      { label: t('rec.allSubs'), value: '' },
      ...subscriptions.value.map((s) => ({ label: s.name || `${t('rec.subUnnamed')} ${s.id}`, value: s.id })),
    ]
  } catch { /* 订阅清单失败不影响记录页 */ }
}

/** 跳过（队列丢弃）：只动投递行，原消息不动；之后在「已跳过」里可以重投找回。 */
async function onSkip(row: DeliveryRecordRow) {
  if (!(await confirmAction(t('rec.skip'), t('rec.skipConfirm'), t('rec.skip')))) return
  try {
    await requestData('delivery.skip', { delivery_id: row.id })
    ElMessage.success(t('rec.skippedOk'))
    load()
    loadStats()
  } catch (e) {
    ElMessage.error(errorText(e))
  }
}

/** 重投 / 重订阅：DELIVERED（误投重投）与 SKIPPED（跳过错了重新入队）都回 PENDING。 */
async function onResub(row: DeliveryRecordRow) {
  if (!(await confirmAction(t('rec.resub'), t('rec.resubConfirm'), t('rec.resub')))) return
  try {
    await requestData('delivery.redeliver', { delivery_id: row.id })
    ElMessage.success(t('rec.resubOk'))
    load()
    loadStats()
  } catch (e) {
    ElMessage.error(errorText(e))
  }
}

onMounted(() => {
  loadConsumers()
  loadSubscriptions()
  loadStats()
  load()
  // 实时：投递状态一变（认领 / 完成 / 单行跳过），统计与列表跟着刷新。清队不发逐行事件，动作后已自行刷新
  useEvents(['delivery.changed'], () => { loadStats(); load() }, 500)
})
</script>

<style scoped lang="scss">
.rec-hint { font-size: 12px; color: var(--app-text-tertiary); font-weight: 400; }
.stat-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(140px, 1fr)); gap: 12px; }
.stat-label { font-size: 12px; color: var(--app-text-secondary); }
.stat-value { font-size: 28px; font-weight: 700; color: var(--app-text); margin-top: 4px; }
/* 卡片可点（筛到该状态）：当前选中的那档描主色边；键盘 / 读屏按按钮对待（role=button + aria-label） */
/* 卡片可点（筛到该状态）：原生 button，外观镜像 FcSectionCard（bg / radius / shadow / border 全走 token）。
   当前选中的那档描主色边。 */
.stat-card {
  background: var(--el-bg-color);
  border-radius: var(--app-radius-card);
  box-shadow: var(--shadow-sm);
  border: 1px solid var(--el-border-color-extra-light);
  padding: var(--space-md);
  text-align: left;
  cursor: pointer;
  font: inherit;
  color: inherit;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}
.stat-card.is-active { border-color: var(--app-primary); }
.stat-card.is-active .stat-value { color: var(--app-primary); }
/* 最老积压一行坐在页面底色上（不是卡片白底），secondary / tertiary 都只有 4.31:1（AA 要 4.5）——用主文字色 */
.oldest-line { margin-top: 8px; font-size: 12px; color: var(--app-text); }
.oldest-line.is-empty { color: var(--app-text); }
.cell-main { font-size: 13px; color: var(--app-text); }
.cell-sub { font-size: 12px; color: var(--app-text-tertiary); }
/* 表格态（非堆叠）：主/副行单行截断，悬停 title 有全文；堆叠卡片里照常折行（窄容器下信息优先于密度） */
.cell-ellipsis { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
:deep(.fc-table:not(.is-stacked)) :is(.cell-main, .cell-sub) { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.mono { font-family: Consolas, 'Courier New', monospace; font-size: 12px; }
</style>
