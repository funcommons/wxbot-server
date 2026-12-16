<template>
  <div class="app-page">
    <FcSectionHeader :title="t('tok.title')">
      <template #actions>
        <span class="auto-note">{{ t('tok.autoRefresh') }}</span>
        <FcButton variant="secondary" size="sm" :loading="loadingAccounts" @click="loadAccounts()">{{ t('tok.refresh') }}</FcButton>
      </template>
    </FcSectionHeader>

    <FcTabsPanel v-model="tab" :tabs="tabs">
      <template #tab-accounts>
        <FcFilterBar>
          <FcButton variant="primary" :icon="Plus" @click="openRegister">{{ t('tok.register') }}</FcButton>
          <FcSelect v-model="view" :options="viewOptions" :aria-label="t('tok.view')" style="width: 150px" @change="reloadAccounts" />
          <FcInput v-model="kw" :placeholder="t('tok.searchPh')" :aria-label="t('tok.searchPh')" clearable style="width: 280px"
                   @enter="onSearch" />
        </FcFilterBar>
        <FcSection>
          <!-- 桌面列预算约 1060px；创建时间 / 完整能力 / 大库体积放详情抽屉，不把表格撑成堆叠。 -->
          <FcTable :data="accountRows" :loading="loadingAccounts" stripe>
            <el-table-column :label="t('tok.wxid')" min-width="180">
              <template #default="{ row }">
                <div class="cell-main" :title="row.wxid || row.account">{{ row.wxid || row.account }}</div>
                <div class="cell-sub mono" :title="row.account">{{ row.account }}</div>
              </template>
            </el-table-column>
            <el-table-column :label="t('tok.view')" width="115">
              <template #default="{ row }">
                <FcStatusBadge :tone="presenceTone(row)" :label="presenceLabel(row)" :dot="row.online" />
                <div class="cell-sub" :class="{ 'is-bad': row.db_ok === false }">{{ sourceLabel(row) }}</div>
              </template>
            </el-table-column>
            <el-table-column :label="t('tok.mode')" min-width="165">
              <template #default="{ row }">
                <div class="cell-main">{{ taskLabel(row) }}</div>
                <div class="cell-sub" :title="taskCaption(row)">{{ taskCaption(row) }}</div>
              </template>
            </el-table-column>
            <el-table-column :label="t('tok.lastSeen')" width="175">
              <template #default="{ row }">
                <div class="cell-main">{{ fmt(row.last_seen_at) }}</div>
                <div class="cell-sub" :title="row.last_sync_at">{{ t('tok.lastSync') }} {{ fmt(row.last_sync_at) }}</div>
              </template>
            </el-table-column>
            <el-table-column :label="t('tok.hostname')" min-width="130">
              <template #default="{ row }">
                <div class="cell-main">{{ row.hostname || '—' }}</div>
                <div class="cell-sub">{{ row.client_version || t('tok.unknown') }}</div>
              </template>
            </el-table-column>
            <el-table-column :label="t('tok.pendingTasks')" width="105" align="right" class-name="num">
              <template #default="{ row }">
                <div class="cell-main">{{ Number(row.pending_tasks ?? 0) }}</div>
                <div class="cell-sub">{{ t('tok.runningTasks') }} {{ Number(row.running_tasks ?? 0) }}</div>
              </template>
            </el-table-column>
            <el-table-column :label="t('col.actions')" fixed="right" width="190">
              <template #default="{ row }">
                <FcButton variant="text" size="sm" @click="openDetails(row)">{{ t('tok.detail') }}</FcButton>
                <FcButton variant="text" size="sm" @click="openIssue(row.account)">{{ t('tok.issueToken') }}</FcButton>
                <FcButton variant="text" size="sm" type="danger" @click="onDeleteAccount(row)">{{ t('common.delete') }}</FcButton>
              </template>
            </el-table-column>
          </FcTable>
          <FcPagination v-model:current-page="accPage" v-model:page-size="accPageSize" :total="accTotal"
                        style="margin-top: 12px; justify-content: flex-end" @change="loadAccounts()" />
        </FcSection>
      </template>

      <template #tab-regcodes>
        <FcSection>
          <FcFilterBar>
            <FcButton variant="primary" :icon="Plus" @click="codeOpen = true">{{ t('common.create') }}</FcButton>
          </FcFilterBar>
          <FcTable :data="codeRows" :loading="loadingCodes" stripe>
            <el-table-column prop="id" label="ID" width="80" />
            <el-table-column prop="label" :label="t('tok.label')" min-width="120" show-overflow-tooltip />
            <el-table-column prop="pre_bound_account" :label="t('tok.preBind')" min-width="180" show-overflow-tooltip />
            <el-table-column :label="t('tok.expiresAt')" width="170">
              <template #default="{ row }">{{ fmt(row.expires_at) }}</template>
            </el-table-column>
            <el-table-column :label="t('tok.usedBy')" min-width="180">
              <template #default="{ row }">{{ row.used_by || '—' }}</template>
            </el-table-column>
            <el-table-column :label="t('tok.usedAt')" width="170">
              <template #default="{ row }">{{ fmt(row.used_at) }}</template>
            </el-table-column>
            <el-table-column :label="t('col.status')" width="90">
              <template #default="{ row }">
                <FcTag :color="regCodeState(row).color" size="sm">{{ regCodeState(row).text }}</FcTag>
              </template>
            </el-table-column>
            <el-table-column :label="t('col.actions')" fixed="right" width="90">
              <template #default="{ row }">
                <FcButton v-if="regCodeState(row).value === 'active'" variant="text" size="sm" type="danger"
                          @click="onRevoke(row)">{{ t('common.revoke') }}</FcButton>
              </template>
            </el-table-column>
          </FcTable>
          <FcPagination v-model:current-page="codePage" v-model:page-size="codePageSize" :total="codeTotal"
                        style="margin-top: 12px; justify-content: flex-end" @change="loadCodes" />
        </FcSection>
      </template>
    </FcTabsPanel>

    <!-- 账号运行详情：所有链接只带内部 account，目标页再显示 wxid。 -->
    <FcDrawer v-model:open="detailOpen" :title="t('tok.detailTitle', { name: detailRow?.wxid || detailRow?.account || '' })"
              size="min(640px, 100vw)" append-to-body>
      <template v-if="detailRow">
        <p v-if="detailError" class="detail-warning" role="alert">{{ detailError }}</p>
        <div class="detail-grid">
          <div class="detail-item"><span>{{ t('tok.wxid') }}</span><strong>{{ detailRow.wxid || '—' }}</strong></div>
          <div class="detail-item"><span>{{ t('tok.account') }}</span><strong class="mono">{{ detailRow.account }}</strong></div>
          <div class="detail-item"><span>{{ t('tok.view') }}</span><strong>{{ presenceLabel(detailRow) }}</strong></div>
          <div class="detail-item"><span>{{ t('tok.mode') }}</span><strong>{{ taskLabel(detailRow) }}</strong></div>
          <div class="detail-item"><span>{{ t('tok.lastSeen') }}</span><strong>{{ fmt(detailRow.last_seen_at) }}</strong></div>
          <div class="detail-item"><span>{{ t('tok.lastPoll') }}</span><strong>{{ fmt(detailRow.last_task_poll_at) }}</strong></div>
          <div class="detail-item"><span>{{ t('tok.lastClaim') }}</span><strong>{{ fmt(detailRow.last_task_claim_at) }}</strong></div>
          <div class="detail-item"><span>{{ t('tok.lastSync') }}</span><strong>{{ fmt(detailRow.last_sync_at) }}</strong></div>
          <div class="detail-item"><span>{{ t('tok.pendingTasks') }}</span><strong>{{ Number(detailRow.pending_tasks ?? 0) }}</strong></div>
          <div class="detail-item"><span>{{ t('tok.runningTasks') }}</span><strong>{{ Number(detailRow.running_tasks ?? 0) }}</strong></div>
          <div class="detail-item"><span>{{ t('tok.deadTasks') }}</span><strong>{{ Number(detailRow.dead_tasks ?? 0) }}</strong></div>
          <div class="detail-item"><span>{{ t('tok.createdAt') }}</span><strong>{{ fmt(detailRow.created_at) }}</strong></div>
          <div class="detail-item"><span>{{ t('tok.hostname') }}</span><strong>{{ detailRow.hostname || '—' }}</strong></div>
          <div class="detail-item"><span>{{ t('tok.heartbeatInterval') }}</span><strong>{{ detailRow.heartbeat_interval_seconds ? t('tok.seconds', { n: detailRow.heartbeat_interval_seconds }) : t('tok.unknown') }}</strong></div>
          <div class="detail-item"><span>{{ t('tok.dbSize') }}</span><strong>{{ bytes(detailRow.db_size_bytes) }}</strong></div>
          <div class="detail-item"><span>{{ t('tok.sourceState') }}</span><strong>{{ sourceLabel(detailRow) }}</strong></div>
        </div>
        <div class="detail-actions">
          <FcButton variant="secondary" @click="goTo('/chats')">{{ t('tok.viewChats') }}</FcButton>
          <FcButton variant="secondary" @click="goTo('/tasks')">{{ t('tok.viewTasks') }}</FcButton>
          <FcButton variant="secondary" @click="goTo('/messages')">{{ t('tok.viewMessages') }}</FcButton>
          <FcButton variant="secondary" @click="goTo('/subscriptions')">{{ t('tok.viewSubs') }}</FcButton>
          <FcButton variant="secondary" @click="goTo('/records')">{{ t('tok.viewRecords') }}</FcButton>
        </div>
      </template>
    </FcDrawer>

    <!-- 签发账号令牌（仅此一次） -->
    <FcDialog v-model:open="issueOpen" :title="t('tok.tokenIssued')" width="680px" append-to-body>
      <template v-if="issued">
        <div class="cred-row">
          <div class="cred-label">{{ t('tok.accessToken') }}</div>
          <div class="cred-value mono">{{ issued.access_token }}</div>
          <FcButton variant="text" size="sm" @click="copy(issued.access_token)">{{ t('common.copy') }}</FcButton>
        </div>
        <div class="cred-row">
          <div class="cred-label">{{ t('tok.refreshToken') }}</div>
          <div class="cred-value mono">{{ issued.refresh_token }}</div>
          <FcButton variant="text" size="sm" @click="copy(issued.refresh_token)">{{ t('common.copy') }}</FcButton>
        </div>
        <div class="cred-label">{{ t('tok.expiresAt') }}: {{ issued.expires_at || '—' }}</div>
      </template>
      <template #footer>
        <FcButton variant="primary" @click="issueOpen = false">{{ t('common.confirm') }}</FcButton>
      </template>
    </FcDialog>

    <!-- 签发参数 -->
    <FcDialog v-model:open="issueFormOpen" :title="t('tok.issueToken')" width="460px" append-to-body>
      <p class="token-warning">{{ t('tok.tokenKickWarning') }}</p>
      <el-form :model="issueForm" v-bind="issueLayout">
        <FcFormItem :label="t('tok.ttl')">
          <FcSelect v-model="issueForm.ttl" :options="ttlOptions" style="width: 100%" />
        </FcFormItem>
      </el-form>
      <template #footer>
        <FcButton @click="issueFormOpen = false">{{ t('common.cancel') }}</FcButton>
        <FcButton variant="primary" :loading="saving" @click="onIssue">{{ t('common.confirm') }}</FcButton>
      </template>
    </FcDialog>

    <!-- 注册账号 -->
    <FcDialog v-model:open="registerOpen" :title="t('tok.register')" width="460px" append-to-body>
      <el-form :model="registerForm" v-bind="registerLayout">
        <FcFormItem :label="t('tok.account')" required>
          <FcInput v-model="registerForm.account" placeholder="wxid_xxx_8316" />
        </FcFormItem>
        <FcFormItem :label="t('tok.wxid')">
          <FcInput v-model="registerForm.wxid" :placeholder="t('tok.wxidPh')" />
        </FcFormItem>
      </el-form>
      <template #footer>
        <FcButton @click="registerOpen = false">{{ t('common.cancel') }}</FcButton>
        <FcButton variant="primary" :loading="saving" @click="onRegister">{{ t('common.save') }}</FcButton>
      </template>
    </FcDialog>

    <!-- 签发注册码 -->
    <FcDialog v-model:open="codeOpen" :title="t('common.create')" width="460px" append-to-body>
      <el-form :model="codeForm" v-bind="codeLayout">
        <FcFormItem :label="t('tok.label')">
          <FcInput v-model="codeForm.label" maxlength="64" />
        </FcFormItem>
        <FcFormItem :label="t('tok.preBind')">
          <FcInput v-model="codeForm.account" placeholder="wxid_xxx_8316" />
        </FcFormItem>
        <FcFormItem :label="t('tok.expiresHours')">
          <FcInput v-model.number="codeForm.expiresHours" type="number" placeholder="24" />
        </FcFormItem>
      </el-form>
      <template #footer>
        <FcButton @click="codeOpen = false">{{ t('common.cancel') }}</FcButton>
        <FcButton variant="primary" :loading="saving" @click="onIssueCode">{{ t('common.save') }}</FcButton>
      </template>
    </FcDialog>

    <!-- 注册码明文仅此一次 -->
    <FcDialog v-model:open="codeResultOpen" :title="t('tok.codeIssued')" width="640px" append-to-body>
      <template v-if="issuedCode">
        <div class="cred-row">
          <div class="cred-label">{{ t('tok.regCode') }}</div>
          <div class="cred-value mono">{{ issuedCode.code }}</div>
          <FcButton variant="text" size="sm" @click="copy(issuedCode.code)">{{ t('common.copy') }}</FcButton>
        </div>
        <div class="cred-label">{{ t('tok.expiresAt') }}: {{ issuedCode.expires_at || '—' }}</div>
      </template>
      <template #footer>
        <FcButton variant="primary" @click="codeResultOpen = false">{{ t('common.confirm') }}</FcButton>
      </template>
    </FcDialog>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import {
  FcSectionHeader, FcSection, FcFilterBar, FcTable, FcButton, FcPagination,
  FcTabsPanel, FcDialog, FcDrawer, FcFormItem, FcInput, FcSelect, FcTag, FcStatusBadge,
} from '@/components/sdk'
import { requestData, errorText } from '@/api/msg'
import { useFormLayout, confirmAction, fmtTime as fmt } from '@/composables'
import type { PageVO, AccountVO, AccountTokenVO, RegCodeVO, RegCodeIssueVO } from '@/api/types'

const { t } = useI18n()
const issueLayout = useFormLayout('120px')
const registerLayout = useFormLayout('140px')
const codeLayout = useFormLayout('170px')
const tab = ref('accounts')
const tabs = [
  { value: 'accounts', label: t('tok.accounts') },
  { value: 'regcodes', label: t('tok.regCodes') },
]

// ---- 账号令牌 ----
const accountRows = ref<AccountVO[]>([])
const loadingAccounts = ref(false)
const accPage = ref(1)
const accPageSize = ref(20)
const accTotal = ref(0)
const kw = ref('')
const view = ref('')
const detailOpen = ref(false)
const detailRow = ref<AccountVO | null>(null)
const detailError = ref('')
const router = useRouter()
let detailSeq = 0
let accountSeq = 0
let searchTimer: ReturnType<typeof setTimeout> | null = null
let presenceTimer: ReturnType<typeof setInterval> | null = null

const viewOptions = computed(() => [
  { label: t('tok.allStates'), value: '' },
  { label: t('tok.onlineOnly'), value: 'online' },
  { label: t('tok.offlineOnly'), value: 'offline' },
  { label: t('tok.readyOnly'), value: 'ready' },
])

const issueOpen = ref(false)
const issueFormOpen = ref(false)
const saving = ref(false)
const issueTarget = ref('')
const issued = ref<AccountTokenVO | null>(null)
const issueForm = ref({ ttl: 7776000 })
const ttlOptions = [
  { label: t('tok.ttl7d'), value: 604800 },
  { label: t('tok.ttl30d'), value: 2592000 },
  { label: t('tok.ttl90d'), value: 7776000 },
]
const registerOpen = ref(false)
const registerForm = ref({ account: '', wxid: '' })

// ---- 注册码 ----
const codeRows = ref<RegCodeVO[]>([])
const loadingCodes = ref(false)
const codePage = ref(1)
const codePageSize = ref(20)
const codeTotal = ref(0)
const codeOpen = ref(false)
const codeForm = ref({ label: '', account: '', expiresHours: undefined as number | undefined })
const codeResultOpen = ref(false)
const issuedCode = ref<RegCodeIssueVO | null>(null)

async function copy(text: string) {
  try { await navigator.clipboard.writeText(text); ElMessage.success(t('common.copied')) } catch { /* ignore */ }
}

async function loadAccounts(silent = false) {
  const seq = ++accountSeq
  if (!silent) loadingAccounts.value = true
  try {
    const data = await requestData<PageVO<AccountVO>>('account.list', {
      page: accPage.value, page_size: accPageSize.value,
      ...(kw.value.trim() ? { keyword: kw.value.trim() } : {}),
      ...(view.value === 'online' ? { online: true } : {}),
      ...(view.value === 'offline' ? { online: false } : {}),
      ...(view.value === 'ready' ? { accepting_tasks: true } : {}),
    })
    if (seq !== accountSeq) return
    accountRows.value = data.list ?? []
    accTotal.value = Number(data.total)
    // 抽屉开着时跟着同一回包更新；旧详情不能盖掉已经切到另一个账号的选择。
    if (detailRow.value) {
      detailRow.value = accountRows.value.find((r) => r.account === detailRow.value?.account) ?? detailRow.value
    }
    // 当前账号可能刚被“在线”等筛选筛出列表；详情必须单独续取，不能永久留在旧在线状态。
    if (detailOpen.value && detailRow.value) refreshDetail(detailRow.value.account)
  } catch (e) {
    if (!silent && seq === accountSeq) ElMessage.error(errorText(e))
  } finally {
    if (seq === accountSeq) loadingAccounts.value = false
  }
}

function reloadAccounts() {
  accPage.value = 1
  loadAccounts()
}
function onSearch() {
  if (searchTimer) clearTimeout(searchTimer)
  searchTimer = null
  reloadAccounts()
}

watch(kw, () => {
  if (searchTimer) clearTimeout(searchTimer)
  searchTimer = setTimeout(onSearch, 300)
})

async function loadCodes() {
  loadingCodes.value = true
  try {
    const data = await requestData<PageVO<RegCodeVO>>('reg_code.list',
      { page: codePage.value, page_size: codePageSize.value })
    codeRows.value = data.list ?? []
    codeTotal.value = Number(data.total)
  } catch (e) {
    ElMessage.error(errorText(e))
  } finally {
    loadingCodes.value = false
  }
}

// 在线与接单标签完全使用服务端判定；页面不拿浏览器时钟猜，也不看 refresh token。
function presenceTone(row: AccountVO): 'success' | 'neutral' | 'pending' {
  return row.online ? 'success' : row.presence === 'NEVER' ? 'pending' : 'neutral'
}
function presenceLabel(row: AccountVO): string {
  return row.presence === 'NEVER' ? t('tok.never') : row.online ? t('tok.online') : t('tok.offline')
}
function sourceLabel(row: AccountVO): string {
  return row.db_ok === true ? t('tok.sourceOk') : row.db_ok === false ? t('tok.sourceBad') : t('tok.sourceUnknown')
}
function taskLabel(row: AccountVO): string {
  if (row.task_state === 'READY') return t('tok.ready')
  if (row.task_state === 'OFF') return t('tok.off')
  if (row.task_state === 'OFFLINE') return t('tok.offline')
  if (row.task_state === 'UNKNOWN') return t('tok.unknown')
  return row.last_task_poll_at ? t('tok.interrupted') : t('tok.idle')
}
function taskCaption(row: AccountVO): string {
  const rawMode = row.task_mode?.toUpperCase()
  const mode = rawMode ? t(row.task_mode_observed ? 'tok.observedMode' : 'tok.declaredMode', { mode: rawMode }) : t('tok.unknown')
  const types = row.task_types?.length ? row.task_types.join(', ')
    : row.task_types_declared ? t('tok.noCapabilities')
      : row.task_mode === 'on' ? t('tok.allTypes') : t('tok.noTypes')
  return `${mode} · ${types}`
}
function bytes(value?: string | number | null): string {
  if (value === null || value === undefined || value === '') return '—'
  const n = Number(value)
  if (!Number.isFinite(n)) return '—'
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KiB`
  if (n < 1024 * 1024 * 1024) return `${(n / 1024 / 1024).toFixed(1)} MiB`
  return `${(n / 1024 / 1024 / 1024).toFixed(2)} GiB`
}

function openDetails(row: AccountVO) {
  detailRow.value = row
  detailError.value = ''
  detailOpen.value = true
  refreshDetail(row.account)
}

async function refreshDetail(account: string) {
  const mine = ++detailSeq
  try {
    const fresh = await requestData<AccountVO>('account.get', { account })
    if (mine === detailSeq && detailRow.value?.account === account) {
      detailRow.value = fresh
      detailError.value = ''
    }
  } catch (e) {
    if (mine === detailSeq && detailRow.value?.account === account) {
      detailError.value = t('tok.detailRefreshFailed', { reason: errorText(e) })
    }
  }
}

function goTo(path: string) {
  if (!detailRow.value) return
  const account = detailRow.value.account
  detailSeq++
  detailOpen.value = false
  router.push({ path, query: { account } })
}

function openIssue(account: string) {
  issueTarget.value = account
  issueForm.value.ttl = 7776000
  issueFormOpen.value = true
}

async function onIssue() {
  saving.value = true
  try {
    const res = await requestData<AccountTokenVO>('token.issue',
      { account: issueTarget.value, ttl_seconds: issueForm.value.ttl })
    issued.value = res
    issueFormOpen.value = false
    issueOpen.value = true
  } catch (e) {
    ElMessage.error(errorText(e))
  } finally {
    saving.value = false
  }
}

function openRegister() {
  registerForm.value = { account: '', wxid: '' }
  registerOpen.value = true
}

async function onRegister() {
  if (!registerForm.value.account.trim()) return
  saving.value = true
  try {
    await requestData('account.create', {
      account: registerForm.value.account.trim(),
      wxid: registerForm.value.wxid.trim() || undefined,
    })
    registerOpen.value = false
    ElMessage.success(t('tok.registerOk', { account: registerForm.value.account.trim() }))
    registerForm.value = { account: '', wxid: '' }
    view.value = ''
    await loadAccounts()
  } catch (e) {
    ElMessage.error(errorText(e))
  } finally {
    saving.value = false
  }
}

async function onDeleteAccount(row: AccountVO) {
  if (!(await confirmAction(t('tok.deleteAccount'), t('tok.deleteAccountConfirm', { account: row.account }), t('common.delete')))) return
  try {
    await requestData('account.delete', { account: row.account })
    ElMessage.success(t('tok.accountDeleted'))
    if (detailRow.value?.account === row.account) detailOpen.value = false
    await loadAccounts()
  } catch (e) {
    ElMessage.error(errorText(e))
  }
}

/** 注册码的状态由现有字段推出：作废（软删）> 已使用 > 已过期 > 有效。 */
function regCodeState(row: RegCodeVO): { value: 'active' | 'used' | 'expired' | 'revoked'; color: 'primary' | 'success' | 'warning' | 'gray'; text: string } {
  if (row.is_deleted === 1) return { value: 'revoked', color: 'gray', text: t('tok.codeRevoked') }
  if (row.used_at || row.used_by) return { value: 'used', color: 'success', text: t('tok.codeUsed') }
  if (row.expires_at && new Date(row.expires_at).getTime() < Date.now()) {
    return { value: 'expired', color: 'warning', text: t('tok.codeExpired') }
  }
  return { value: 'active', color: 'primary', text: t('tok.codeActive') }
}

async function onIssueCode() {
  saving.value = true
  try {
    const res = await requestData<RegCodeIssueVO>('reg_code.issue', {
      label: codeForm.value.label || undefined,
      account: codeForm.value.account || undefined,
      expires_hours: codeForm.value.expiresHours || undefined,
    })
    codeOpen.value = false
    issuedCode.value = res
    codeResultOpen.value = true
    codeForm.value = { label: '', account: '', expiresHours: undefined }
    await loadCodes()
  } catch (e) {
    ElMessage.error(errorText(e))
  } finally {
    saving.value = false
  }
}

async function onRevoke(row: RegCodeVO) {
  if (!(await confirmAction(t('tok.revokeCode'), t('tok.revokeCodeConfirm', { id: row.id }), t('common.revoke')))) return
  try {
    await requestData('reg_code.revoke', { reg_code_id: row.id })
    ElMessage.success(t('tok.revokedOk'))
    await loadCodes()
  } catch (e) {
    ElMessage.error(errorText(e))
  }
}

onMounted(() => {
  loadAccounts()
  loadCodes()
  presenceTimer = setInterval(() => { if (tab.value === 'accounts') loadAccounts(true) }, 15000)
})
onUnmounted(() => {
  detailSeq++
  if (searchTimer) clearTimeout(searchTimer)
  if (presenceTimer) clearInterval(presenceTimer)
})
</script>

<style scoped lang="scss">
.mono { font-family: monospace; font-size: 12px; word-break: break-all; }
.cred-row { display: flex; align-items: flex-start; gap: 8px; margin-bottom: 10px; }
.cred-label { min-width: 130px; font-size: 13px; color: var(--app-text-secondary); padding-top: 2px; }
.cred-value { flex: 1; color: var(--app-text); }
.auto-note { color: var(--app-text-tertiary); font-size: 12px; font-weight: 400; }
.cell-main { color: var(--app-text); font-size: 13px; }
.cell-sub { margin-top: 4px; color: var(--app-text-tertiary); font-size: 12px; }
.cell-sub.is-bad { color: var(--app-color-danger); }
.token-warning { margin: 0 0 16px; color: var(--app-text-secondary); font-size: 13px; line-height: 1.6; }
.detail-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; }
.detail-item { min-width: 0; }
.detail-item > span { display: block; color: var(--app-text-tertiary); font-size: 12px; margin-bottom: 5px; }
.detail-item > strong { display: block; color: var(--app-text); font-size: 13px; overflow-wrap: anywhere; }
.detail-actions { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 24px; }
.detail-warning { margin: 0 0 16px; color: var(--app-color-warning); font-size: 13px; }
:deep(.fc-table:not(.is-stacked)) :is(.cell-main, .cell-sub) { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
@media (max-width: 767px) { .detail-grid { grid-template-columns: minmax(0, 1fr); } }
</style>
