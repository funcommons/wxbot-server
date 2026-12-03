<template>
  <div class="app-page dash-page">
    <FcSectionHeader :title="t('dash.title')">
      <template #actions>
        <FcStatusBadge tone="success" :label="t('dash.tokenState') + ': ' + t('dash.tokenOk')" />
        <span v-if="updatedText" class="upd-note">{{ updatedText }}</span>
        <FcButton variant="secondary" size="sm" :icon="Refresh" @click="loadAll()">{{ t('dash.refreshNow') }}</FcButton>
      </template>
    </FcSectionHeader>

    <!-- 还一条数据都没有、也没出错：骨架屏。之后（手动刷新、重试）都在原位进行，不再整页换成骨架屏 -->
    <FcSkeleton v-if="!loaded && !loadError" variant="card" :rows="4" />

    <!-- 首屏那一次取数失败：原地说明 + 重试。统计卡 / 趋势图 / 两张表的数据是同一次请求取回的，取不到就都没有——
         不摆六个 0 和两张「暂无数据」的表（那是在说「没有数据」，不是「没取到」），也不另弹一闪而过的提示 -->
    <FcSection v-else-if="!loaded" class="dash-failed">
      <FcEmpty type="error" :title="t('dash.loadFailed')" :description="loadError">
        <template #action>
          <FcButton variant="secondary" size="sm" :loading="loading" @click="loadAll()">{{ t('common.retry') }}</FcButton>
        </template>
      </FcEmpty>
    </FcSection>

    <template v-else>
      <!-- 六张统计卡直接铺在页面上：卡片里不再套一层卡片（SDK 的约定：分区块内不放带边框底色的盒子） -->
      <div class="stat-grid">
        <FcSectionCard v-for="card in cards" :key="card.label">
          <div class="stat-label">{{ card.label }}</div>
          <div class="stat-value">{{ card.value }}</div>
        </FcSectionCard>
      </div>

      <!-- 入库趋势：近 14 天每天的入库量（柱状图 / 表格）。它那一条查询单独失败时不牵连其余，卡片里自己说明 -->
      <IngestTrend :rows="trend" :loading="loading" :error="trendError" @retry="loadAll()" />

      <!-- 最近摄入批次 -->
      <FcSection>
        <div class="sec-title">{{ t('dash.batches') }}</div>
        <FcTable :data="batches" :loading="loading" stripe size="small">
          <el-table-column :label="t('dash.startedAt')" width="170">
            <template #default="{ row }">{{ fmt(row.started_at) }}</template>
          </el-table-column>
          <el-table-column prop="account" :label="t('tok.account')" min-width="150" show-overflow-tooltip />
          <el-table-column :label="t('dash.batch')" min-width="140" show-overflow-tooltip>
            <template #default="{ row }"><span class="mono">{{ short(row.batch_ref) }}</span></template>
          </el-table-column>
          <el-table-column :label="t('dash.msgs')" width="90" align="right" class-name="num">
            <template #default="{ row }">{{ row.n_messages ?? '—' }}</template>
          </el-table-column>
          <el-table-column :label="t('dash.inserted')" width="90" align="right" class-name="num">
            <template #default="{ row }">{{ row.n_inserted ?? '—' }}</template>
          </el-table-column>
          <el-table-column :label="t('dash.merged')" width="90" align="right" class-name="num">
            <template #default="{ row }">{{ row.n_merged ?? '—' }}</template>
          </el-table-column>
          <el-table-column :label="t('dash.duration')" width="110" align="right" class-name="num">
            <template #default="{ row }">{{ row.duration_ms ?? '—' }}</template>
          </el-table-column>
          <el-table-column :label="t('col.status')" width="110">
            <template #default="{ row }">
              <FcTag :color="statusColor(row.status)" size="sm">{{ row.status || '—' }}</FcTag>
            </template>
          </el-table-column>
        </FcTable>
      </FcSection>

      <!-- 消息去重 -->
      <FcSection>
        <div class="sec-title">{{ t('dash.dedupTitle') }}</div>
        <FcTable :data="dedupRows" :loading="loading" stripe size="small">
          <el-table-column :label="t('msg.time')" width="170">
            <template #default="{ row }">{{ fmt(row.create_time) }}</template>
          </el-table-column>
          <el-table-column prop="chat_username" :label="t('msg.chatId')" min-width="180" show-overflow-tooltip />
          <el-table-column prop="type_name" :label="t('msg.type')" width="100" />
          <el-table-column prop="sender_username" :label="t('msg.sender')" min-width="160" show-overflow-tooltip />
          <el-table-column :label="t('dash.sources')" width="90" align="right" class-name="num">
            <template #default="{ row }">{{ row.source_accounts ?? '—' }}</template>
          </el-table-column>
          <el-table-column :label="t('dash.dedupKey')" min-width="200" show-overflow-tooltip>
            <template #default="{ row }"><span class="mono">{{ row.dedup_key }}</span></template>
          </el-table-column>
        </FcTable>
      </FcSection>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { FcSectionHeader, FcSection, FcSectionCard, FcSkeleton, FcEmpty, FcButton, FcStatusBadge, FcTable, FcTag } from '@/components/sdk'
import IngestTrend from '@/components/IngestTrend.vue'
import { pushAll, unwrap, MessageError, errorText, useEvents, type RequestSpec } from '@/api/msg'
import { fmtTime as fmt } from '@/composables'
import type { DailyIngest, DailyIngestDay, PageVO } from '@/api/types'

interface BatchRow {
  started_at?: string; account?: string; batch_ref?: string
  n_messages?: number; n_inserted?: number; n_merged?: number; duration_ms?: number; status?: string
}
interface DedupRow {
  message_id?: string; chat_username?: string; dedup_key?: string; sender_username?: string
  create_time?: string; type_name?: string; source_accounts?: number
}

const { t } = useI18n()
const loading = ref(true)
/** 是否已经取到过数据。还没有的时候，页面只有两种样子：取数中（骨架屏）、取不到（原地说明 + 重试）。 */
const loaded = ref(false)
/** 首屏取数失败的原因，写在页面里那段说明的下面；取到了就清空。之后刷新失败不进这里——留着旧数据，提示一句。 */
const loadError = ref('')
const counts = ref({ accounts: 0, consumers: 0, subscriptions: 0, chats: 0, tasks: 0, contacts: 0 })
/** 最近一次成功刷新的时刻；now 定时走动，让「n 秒前更新」自己变。 */
const updatedAt = ref<Date | null>(null)
const now = ref(Date.now())

const batches = ref<BatchRow[]>([])
const dedupRows = ref<DedupRow[]>([])

/** 入库趋势看多少天；按浏览器所在时区切天（tz_offset_minutes = -new Date().getTimezoneOffset()，东八区即 480）。 */
const TREND_DAYS = 14
const trend = ref<DailyIngestDay[]>([])
/** 趋势图那一条查询（statistic.daily）单独失败时的原因：只在还没有图可画时记下，由趋势图卡片自己说明。 */
const trendError = ref('')

const updatedText = computed(() => {
  const d = updatedAt.value
  if (!d) return ''
  const sec = Math.max(0, Math.round((now.value - d.getTime()) / 1000))
  if (sec < 5) return t('dash.updatedNow')
  if (sec < 60) return t('dash.updatedAgo', { n: sec })
  return t('dash.updatedAt', { time: d.toTimeString().slice(0, 8) })
})

const cards = computed(() => [
  { label: t('dash.accounts'), value: counts.value.accounts },
  { label: t('dash.consumers'), value: counts.value.consumers },
  { label: t('dash.subscriptions'), value: counts.value.subscriptions },
  { label: t('dash.sessions'), value: counts.value.chats },
  { label: t('dash.tasks'), value: counts.value.tasks },
  { label: t('dash.contacts'), value: counts.value.contacts },
])

function short(v?: string) { return v ? (v.length > 18 ? v.slice(0, 15) + '…' : v) : '—' }
function statusColor(s?: string) {
  const v = (s || '').toUpperCase()
  return v.includes('FAIL') || v.includes('ERROR') ? 'danger'
       : v.includes('OK') || v.includes('DONE') || v.includes('COMPLETE') || v.includes('SUCCESS') ? 'success'
       : v ? 'warning' : 'gray'
}

/** 前 8 个查询的结果。 */
type CoreData = [PageVO<unknown>, PageVO<unknown>, PageVO<unknown>, PageVO<unknown>, PageVO<unknown>,
  PageVO<unknown>, PageVO<BatchRow>, PageVO<DedupRow>]

/** 概览页的 9 个查询，一次推送取回：前 8 个撑起统计卡和两张表，最后一个只喂入库趋势图。 */
function dashRequests(): RequestSpec[] {
  return [
    { type: 'account.list', data: { page: 1, page_size: 1 } },
    { type: 'consumer.list', data: { page: 1, page_size: 1 } },
    { type: 'subscription.list', data: { page: 1, page_size: 1 } },
    { type: 'chat.list', data: { page: 1, page_size: 1 } },
    { type: 'task.list', data: { page: 1, page_size: 1 } },
    { type: 'contact.list', data: { page: 1, page_size: 1 } },
    { type: 'ingest_batch.list', data: { page: 1, page_size: 8 } },
    { type: 'statistic.dedup', data: { page: 1, page_size: 8 } },
    { type: 'statistic.daily', data: { days: TREND_DAYS, tz_offset_minutes: -new Date().getTimezoneOffset() } },
  ]
}

/** 写在页面里的原因：有字段级错误的带上字段名（比提示条多这一点信息，排查时用得上）。 */
function reason(e: unknown): string {
  return e instanceof MessageError && e.fields.length ? e.detail() : errorText(e)
}

/**
 * 9 个查询合并成 1 次推送（MESSAGE_API_DESIGN §6.5：原来是 8 个并发请求）。
 * silent：事件触发的后台刷新——不闪骨架屏，数据到了原位替换。
 *
 * 失败的分寸：一条数据都还没有时，失败写在页面里（整页「取不到」+ 重试）；已经有了数据，刷新失败就留着旧数据、
 * 提示一句（事件触发的后台刷新连提示也不弹，下一次会再试）。趋势图是附加信息：它那一条查询单独失败，不牵连其余 8 条。
 */
async function loadAll(silent = false) {
  if (!silent) loading.value = true
  try {
    const replies = await pushAll(...dashRequests())
    const [a, c, s, ch, tk, ct, batchPage, dedupPage] = replies.slice(0, 8).map((r) => unwrap(r)) as CoreData
    counts.value = {
      accounts: Number(a.total), consumers: Number(c.total), subscriptions: Number(s.total),
      chats: Number(ch.total), tasks: Number(tk.total), contacts: Number(ct.total),
    }
    batches.value = batchPage.list ?? []
    dedupRows.value = dedupPage.list ?? []
    updatedAt.value = new Date()
    loaded.value = true
    loadError.value = ''
    try {
      trend.value = unwrap<DailyIngest>(replies[8]).list ?? []
      trendError.value = ''
    } catch (e) {
      if (!trend.value.length) trendError.value = reason(e)
      else if (!silent) ElMessage.error(errorText(e))
    }
  } catch (e) {
    if (!loaded.value) loadError.value = reason(e)
    else if (!silent) ElMessage.error(errorText(e))
  } finally {
    loading.value = false
  }
}

let clock: ReturnType<typeof setInterval> | null = null
onMounted(() => {
  loadAll()
  // 实时：有消息入库 / 任务或投递状态变化就整页刷新；事件攒批去抖，入库高峰不会刷成筛子
  useEvents(['message.created', 'task.changed', 'delivery.changed'], () => loadAll(true), 800)
  clock = setInterval(() => { now.value = Date.now() }, 5000)
})
onUnmounted(() => { if (clock) clearInterval(clock) })
</script>

<style scoped lang="scss">
/* 最小列宽 140px：手机竖屏（内容宽 358px）正好排两列，六张卡三行；宽屏上 auto-fit 会收掉空轨道，六张仍排成一行 */
.stat-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(140px, 1fr)); gap: 12px; }
.stat-label { font-size: 12px; color: var(--app-text-secondary); }
.stat-value { font-size: 28px; font-weight: 700; color: var(--app-text); margin-top: 4px; }
.upd-note { font-size: 12px; color: var(--app-text-tertiary); margin-right: 4px; }
.sec-title { font-size: 14px; font-weight: 600; color: var(--app-text); margin-bottom: 12px; }
/* 两张表里的数字列靠右（class-name="num"），等宽数字由全局的 styles/tables.scss 给 */
.mono { font-family: monospace; font-size: 12px; }
</style>
