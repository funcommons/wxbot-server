<template>
  <div class="app-page">
    <FcSectionHeader :title="t('tok.title')" />

    <FcTabsPanel v-model="tab" :tabs="tabs">
      <template #tab-accounts>
        <FcFilterBar>
          <FcButton variant="primary" :icon="Plus" @click="openRegister">{{ t('tok.register') }}</FcButton>
          <FcInput v-model="kw" :placeholder="t('common.search')" :aria-label="t('common.search')" clearable style="width: 260px"
                   @enter="accPage = 1; loadAccounts()" />
        </FcFilterBar>
        <FcSection>
          <FcTable :data="visibleAccounts" :loading="loadingAccounts" stripe>
            <el-table-column prop="account" :label="t('tok.account')" min-width="200" show-overflow-tooltip />
            <el-table-column prop="wxid" :label="t('tok.wxid')" min-width="160" show-overflow-tooltip />
            <el-table-column prop="hostname" :label="t('tok.hostname')" width="140" />
            <el-table-column :label="t('tok.lastSeen')" width="170">
              <template #default="{ row }">{{ fmt(row.last_seen_at) }}</template>
            </el-table-column>
            <el-table-column :label="t('tok.issuedAt')" width="170">
              <template #default="{ row }">{{ fmt(row.created_at) }}</template>
            </el-table-column>
            <el-table-column :label="t('col.actions')" fixed="right" width="170">
              <template #default="{ row }">
                <FcButton variant="text" size="sm" @click="openIssue(row.account)">{{ t('tok.issueToken') }}</FcButton>
                <FcButton variant="text" size="sm" type="danger" @click="onDeleteAccount(row)">{{ t('common.delete') }}</FcButton>
              </template>
            </el-table-column>
          </FcTable>
          <FcPagination v-model:current-page="accPage" v-model:page-size="accPageSize" :total="accTotal"
                        style="margin-top: 12px; justify-content: flex-end" @change="loadAccounts" />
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
import { computed, onMounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import {
  FcSectionHeader, FcSection, FcFilterBar, FcTable, FcButton, FcPagination,
  FcTabsPanel, FcDialog, FcFormItem, FcInput, FcSelect, FcTag,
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

async function loadAccounts() {
  loadingAccounts.value = true
  try {
    const data = await requestData<PageVO<AccountVO>>('account.list',
      { page: accPage.value, page_size: accPageSize.value })
    accountRows.value = data.list ?? []
    accTotal.value = Number(data.total)
  } catch (e) {
    ElMessage.error(errorText(e))
  } finally {
    loadingAccounts.value = false
  }
}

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

// 搜索框即时过滤当前页（与其它页一致）；回车照旧回到第 1 页重取
const visibleAccounts = computed(() => {
  const k = kw.value.trim().toLowerCase()
  return k ? accountRows.value.filter((r) => JSON.stringify(r).toLowerCase().includes(k)) : accountRows.value
})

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

onMounted(() => { loadAccounts(); loadCodes() })
</script>

<style scoped lang="scss">
.mono { font-family: monospace; font-size: 12px; word-break: break-all; }
.cred-row { display: flex; align-items: flex-start; gap: 8px; margin-bottom: 10px; }
.cred-label { min-width: 130px; font-size: 13px; color: var(--app-text-secondary); padding-top: 2px; }
.cred-value { flex: 1; color: var(--app-text); }
</style>
