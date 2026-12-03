<template>
  <div class="app-page">
    <FcSectionHeader :title="t('task.title')" />

    <FcFilterBar>
      <FcSegmented v-model="status" :options="statusOptions" :aria-label="t('col.status')" @change="page = 1; load()" />
      <FcInput v-model="kw" :placeholder="t('common.search')" :aria-label="t('common.search')" clearable style="width: 200px" />
    </FcFilterBar>

    <FcSection>
      <FcTable :data="filtered" :loading="loading" stripe>
        <el-table-column label="ID" width="90">
          <template #default="{ row }"><span class="mono">{{ row.id }}</span></template>
        </el-table-column>
        <el-table-column prop="task_type" :label="t('task.type')" width="150" />
        <el-table-column :label="t('col.status')" width="120">
          <template #default="{ row }">
            <FcTag :color="statusColor(row.status)" size="sm">{{ row.status }}</FcTag>
          </template>
        </el-table-column>
        <el-table-column prop="target" :label="t('task.target')" width="120" />
        <el-table-column :label="t('task.attempts')" width="90" align="right" class-name="num">
          <template #default="{ row }">{{ row.attempts }}</template>
        </el-table-column>
        <el-table-column :label="t('task.payload')" min-width="220">
          <template #default="{ row }">
            <span class="mono payload-cell">{{ jsonText(row.payload) }}</span>
          </template>
        </el-table-column>
        <el-table-column :label="t('tok.createdAt')" width="170">
          <template #default="{ row }">{{ fmt(row.created_at) }}</template>
        </el-table-column>
        <el-table-column :label="t('col.actions')" fixed="right" width="130">
          <template #default="{ row }">
            <FcButton variant="text" size="sm" @click="openRuns(row)">{{ t('task.runs') }}</FcButton>
            <FcButton v-if="row.status === 'DEAD'" variant="text" size="sm"
                      @click="onReset(row)">{{ t('task.reset') }}</FcButton>
            <FcButton v-if="row.status === 'PENDING' || row.status === 'DISPATCHED'" variant="text"
                      size="sm" type="danger" @click="onCancel(row)">{{ t('task.cancel') }}</FcButton>
          </template>
        </el-table-column>
      </FcTable>
      <FcPagination v-model:current-page="page" v-model:page-size="pageSize" :total="total"
                    style="margin-top: 12px; justify-content: flex-end" @change="load" />
    </FcSection>

    <!-- 执行历史 -->
    <FcDrawer v-model:open="runsOpen" :title="t('task.runsTitle', { id: runsTaskId })" size="640px" append-to-body>
      <FcTable :data="runs" :loading="runsLoading" stripe>
        <el-table-column prop="attempt_no" :label="t('task.attempts')" width="80" align="right" class-name="num" />
        <el-table-column :label="t('col.status')" width="110">
          <template #default="{ row }">
            <FcTag :color="runColor(row.outcome)" size="sm">{{ row.outcome }}</FcTag>
          </template>
        </el-table-column>
        <el-table-column :label="t('task.error')" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">{{ row.error || '—' }}</template>
        </el-table-column>
        <el-table-column :label="t('task.result')" min-width="220">
          <template #default="{ row }">
            <span class="mono payload-cell">{{ jsonText(row.result) || '—' }}</span>
          </template>
        </el-table-column>
      </FcTable>
    </FcDrawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { FcSectionHeader, FcSection, FcFilterBar, FcTable, FcTag, FcButton,
         FcPagination, FcDrawer, FcInput, FcSegmented } from '@/components/sdk'
import { requestData, errorText, useEvents, type Envelope } from '@/api/msg'
import { confirmAction, fmtTime as fmt } from '@/composables'
import type { JsonText, PageVO } from '@/api/types'
import { jsonText } from '@/api/types'

interface TaskVO {
  id: string; task_type: string; status: string; target?: string
  attempts?: number; payload?: JsonText; created_at?: string; account?: string
}
interface TaskRunVO {
  attempt_no?: number; outcome: string; error?: string; result?: JsonText
}

const { t } = useI18n()
const rows = ref<TaskVO[]>([])
const loading = ref(false)
const page = ref(1)
const pageSize = ref(20)
const total = ref(0)
const status = ref('')
const kw = ref('')

const statusOptions = [
  { label: t('common.all'), value: '' },
  { label: 'PENDING', value: 'PENDING' },
  { label: 'DISPATCHED', value: 'DISPATCHED' },
  { label: 'SUCCEEDED', value: 'SUCCEEDED' },
  { label: 'FAILED', value: 'FAILED' },
  { label: 'DEAD', value: 'DEAD' },
  { label: 'CANCELLED', value: 'CANCELLED' },
]

const runsOpen = ref(false)
const runsLoading = ref(false)
const runsTaskId = ref('')
const runs = ref<TaskRunVO[]>([])

function statusColor(s: string) {
  return s === 'SUCCEEDED' ? 'success' : s === 'DEAD' || s === 'FAILED' ? 'danger'
       : s === 'DISPATCHED' ? 'warning' : 'gray'
}
function runColor(o: string) { return o === 'SUCCEEDED' ? 'success' : o === 'LOST' ? 'warning' : 'danger' }

const filtered = computed(() =>
  kw.value ? rows.value.filter((r) => JSON.stringify(r).toLowerCase().includes(kw.value.toLowerCase())) : rows.value)

async function load() {
  loading.value = true
  try {
    const data = await requestData<PageVO<TaskVO>>('task.list', {
      page: page.value, page_size: pageSize.value, ...(status.value ? { status: status.value } : {}),
    })
    rows.value = data.list ?? []
    total.value = Number(data.total)
  } catch (e) {
    ElMessage.error(errorText(e))
  } finally {
    loading.value = false
  }
}

async function openRuns(row: TaskVO) {
  runsTaskId.value = row.id
  runsOpen.value = true
  runsLoading.value = true
  try {
    const data = await requestData<PageVO<TaskRunVO>>('task_run.list', { task_id: row.id, page: 1, page_size: 50 })
    runs.value = data.list ?? []
  } catch (e) {
    ElMessage.error(errorText(e))
  } finally {
    runsLoading.value = false
  }
}

async function onReset(row: TaskVO) {
  if (!(await confirmAction(t('task.reset'), t('task.resetConfirm', { id: row.id }), t('task.reset')))) return
  try {
    await requestData('task.reset', { task_id: row.id })
    ElMessage.success(t('task.resetOk'))
    await load()
  } catch (e) { ElMessage.error(errorText(e)) }
}

async function onCancel(row: TaskVO) {
  if (!(await confirmAction(t('task.cancel'), t('task.cancelConfirm', { id: row.id }), t('task.cancel')))) return
  try {
    await requestData('task.cancel', { task_id: row.id })
    ElMessage.success(t('task.cancelOk'))
    await load()
  } catch (e) { ElMessage.error(errorText(e)) }
}

/** 实时：任务状态一变就刷新列表；正开着某个任务的执行历史时，连同历史一起刷新。 */
function onTaskEvents(events: Envelope[]) {
  load()
  const hit = events.some((e) => String((e.data as { task_id?: unknown } | null)?.task_id ?? '') === runsTaskId.value)
  if (runsOpen.value && hit && runs.value.length) {
    requestData<PageVO<TaskRunVO>>('task_run.list', { task_id: runsTaskId.value, page: 1, page_size: 50 })
      .then((p) => { runs.value = p.list ?? [] })
      .catch(() => { /* 历史刷新失败不打断 */ })
  }
}

let refreshTimer: ReturnType<typeof setTimeout> | null = null
onMounted(() => {
  load()
  // 事件攒批去抖：一次任务风暴只触发一次列表刷新
  useEvents(['task.changed'], (events) => {
    if (refreshTimer) clearTimeout(refreshTimer)
    refreshTimer = setTimeout(() => { refreshTimer = null; onTaskEvents(events) }, 500)
  })
})
onUnmounted(() => { if (refreshTimer) clearTimeout(refreshTimer) })
</script>

<style scoped lang="scss">
.mono { font-family: monospace; font-size: 12px; }
.payload-cell { max-width: 320px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; display: inline-block; }
</style>
