<template>
  <div class="app-page">
    <FcSectionHeader :title="t('contact.title')" />

    <FcTabsPanel v-model="tab" :tabs="tabs">
      <template #tab-contacts>
        <FcFilterBar>
          <FcInput v-model="kw" :placeholder="t('contact.searchPh')" :aria-label="t('contact.searchPh')" clearable style="width: 280px" />
          <FcSegmented v-model="source" :options="sourceOptions" :aria-label="t('contact.source')"
                       @change="cPage = 1; loadContacts()" />
        </FcFilterBar>
        <FcSection>
          <FcTable :data="filteredContacts" :loading="loadingContacts" stripe>
            <el-table-column :label="t('contact.avatar')" width="70">
              <template #default="{ row }">
                <FcAvatar :src="row.big_head_url" :name="row.username" size="medium" />
              </template>
            </el-table-column>
            <el-table-column prop="username" :label="t('contact.username')" min-width="200" show-overflow-tooltip />
            <el-table-column prop="alias" :label="t('contact.alias')" width="130" show-overflow-tooltip />
            <el-table-column prop="nick_name" :label="t('contact.nickname')" min-width="140" />
            <el-table-column prop="remark" :label="t('contact.remark2')" min-width="140" />
            <el-table-column :label="t('contact.source')" width="120">
              <template #default="{ row }">
                <FcTag :color="row.source === 'STRANGER' ? 'warning' : 'primary'" size="sm">{{ row.source }}</FcTag>
              </template>
            </el-table-column>
            <el-table-column prop="contact_id" :label="t('contact.rowId')" width="140" />
          </FcTable>
          <FcPagination v-model:current-page="cPage" v-model:page-size="cPageSize" :total="cTotal"
                        style="margin-top: 12px; justify-content: flex-end" @change="loadContacts" />
        </FcSection>
      </template>

      <template #tab-groups>
        <FcSection>
          <FcTable :data="groupRows" :loading="loadingGroups" stripe
                   @row-click="(r: GroupRow) => openMembers(r)">
            <el-table-column prop="username" :label="t('msg.chatId')" min-width="220" show-overflow-tooltip />
            <el-table-column prop="display_name" :label="t('msg.displayName')" min-width="160" />
            <el-table-column prop="message_count" :label="t('msg.messageCount')" width="120" align="right" class-name="num" />
            <el-table-column :label="t('contact.members')" width="110">
              <template #default="{ row }">
                <FcButton variant="text" size="sm" @click.stop="openMembers(row)">{{ t('contact.viewMembers') }}</FcButton>
              </template>
            </el-table-column>
          </FcTable>
          <FcPagination v-model:current-page="gPage" v-model:page-size="gPageSize" :total="gTotal"
                        style="margin-top: 12px; justify-content: flex-end" @change="loadGroups" />
        </FcSection>
      </template>
    </FcTabsPanel>

    <!-- 群成员抽屉 -->
    <FcDrawer v-model:open="mOpen" :title="t('contact.membersOf', { group: mGroup })" size="640px" append-to-body>
      <template v-if="mOpen">
        <FcTable :data="members" :loading="loadingMembers" stripe>
          <el-table-column prop="member_username" :label="t('msg.chatId')" min-width="200" show-overflow-tooltip />
          <el-table-column :label="t('msg.displayName')" min-width="160" show-overflow-tooltip>
            <template #default="{ row }">{{ row.remark || row.nick_name || '—' }}</template>
          </el-table-column>
          <el-table-column :label="t('contact.owner')" width="90">
            <template #default="{ row }">
              <FcTag v-if="row.is_owner" color="warning" size="sm">{{ t('contact.owner') }}</FcTag>
            </template>
          </el-table-column>
        </FcTable>
        <FcPagination v-model:current-page="mPage" v-model:page-size="mPageSize" :total="mTotal"
                      style="margin-top: 12px; justify-content: flex-end" @change="loadMembers" />
      </template>
    </FcDrawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { FcSectionHeader, FcSection, FcFilterBar, FcTable, FcTag, FcButton,
         FcPagination, FcDrawer, FcInput, FcSegmented, FcTabsPanel, FcAvatar } from '@/components/sdk'
import { requestData, requestDataAll, errorText } from '@/api/msg'
import type { PageVO } from '@/api/types'

interface ContactRow {
  username: string; source?: string; nick_name?: string; remark?: string; contact_id?: number
  alias?: string; big_head_url?: string
}
interface GroupRow { username: string; display_name?: string; message_count?: number }
interface MemberRow { member_username: string; nick_name?: string; remark?: string; is_owner?: boolean }

const { t } = useI18n()
const tab = ref('contacts')
const tabs = [
  { value: 'contacts', label: t('contact.tabContacts') },
  { value: 'groups', label: t('contact.tabGroups') },
]

// ---- 联系人 ----
const contactRows = ref<ContactRow[]>([])
const loadingContacts = ref(false)
const cPage = ref(1)
const cPageSize = ref(20)
const cTotal = ref(0)
const kw = ref('')
const source = ref('')

const sourceOptions = [
  { label: t('common.all'), value: '' },
  { label: 'CONTACT', value: 'CONTACT' },
  { label: 'STRANGER', value: 'STRANGER' },
]

// 关键字走服务端（contact.list 的 keyword：用户名 / 别名 / 昵称 / 备注 模糊匹配，全通讯录范围，输入即查）；
// 「来源」筛选服务端没有参数，仍在当前页内筛
const filteredContacts = computed(() => {
  let out = contactRows.value
  if (source.value) out = out.filter((r) => r.source === source.value)
  const k = kw.value.trim().toLowerCase()
  if (k) out = out.filter((r) => JSON.stringify(r).toLowerCase().includes(k))
  return out
})

// ---- 群与成员 ----
const groupRows = ref<GroupRow[]>([])
const loadingGroups = ref(false)
const gPage = ref(1)
const gPageSize = ref(20)
const gTotal = ref(0)

const mOpen = ref(false)
const loadingMembers = ref(false)
const mGroup = ref('')
const members = ref<MemberRow[]>([])
const mPage = ref(1)
const mPageSize = ref(20)
const mTotal = ref(0)

async function loadContacts() {
  loadingContacts.value = true
  try {
    const keyword = kw.value.trim()
    const data = await requestData<PageVO<ContactRow>>('contact.list', {
      page: cPage.value, page_size: cPageSize.value, ...(keyword ? { keyword } : {}),
    })
    contactRows.value = data.list ?? []
    cTotal.value = Number(data.total)
  } catch (e) {
    ElMessage.error(errorText(e))
  } finally {
    loadingContacts.value = false
  }
}

async function loadGroups() {
  loadingGroups.value = true
  try {
    const data = await requestData<PageVO<GroupRow>>('chat.list',
      { is_group: true, page: gPage.value, page_size: gPageSize.value })
    groupRows.value = data.list ?? []
    gTotal.value = Number(data.total)
  } catch (e) {
    ElMessage.error(errorText(e))
  } finally {
    loadingGroups.value = false
  }
}

function openMembers(row: GroupRow) {
  mGroup.value = row.username
  mPage.value = 1
  mOpen.value = true
  loadMembers()
}

async function loadMembers() {
  loadingMembers.value = true
  try {
    const data = await requestData<PageVO<MemberRow>>('group_member.list',
      { group_username: mGroup.value, union: false, page: mPage.value, page_size: mPageSize.value })
    // 不走 union 视图：它自带去重，但不带昵称 / 群主标记，抽屉里就只剩一列用户名。
    // 同一个群被多个账号同步时每个账号各有一行：按成员去重，群主那一行优先
    const byMember = new Map<string, MemberRow>()
    for (const m of data.list ?? []) {
      const prev = byMember.get(m.member_username)
      if (!prev || (m.is_owner && !prev.is_owner)) byMember.set(m.member_username, m)
    }
    members.value = [...byMember.values()]
    mTotal.value = Number(data.total)
  } catch (e) {
    ElMessage.error(errorText(e))
  } finally {
    loadingMembers.value = false
  }
}

/** 两张表首屏一次往返：两条查询合成一个推送。 */
async function loadFirst() {
  loadingContacts.value = true
  loadingGroups.value = true
  try {
    const [contacts, groups] = await requestDataAll<[PageVO<ContactRow>, PageVO<GroupRow>]>([
      { type: 'contact.list', data: { page: cPage.value, page_size: cPageSize.value } },
      { type: 'chat.list', data: { is_group: true, page: gPage.value, page_size: gPageSize.value } },
    ])
    contactRows.value = contacts.list ?? []
    cTotal.value = Number(contacts.total)
    groupRows.value = groups.list ?? []
    gTotal.value = Number(groups.total)
  } catch (e) {
    ElMessage.error(errorText(e))
  } finally {
    loadingContacts.value = false
    loadingGroups.value = false
  }
}

// 搜索框输入即查（防抖 300ms），回到第 1 页
let searchTimer: ReturnType<typeof setTimeout> | null = null
watch(kw, () => {
  if (searchTimer) clearTimeout(searchTimer)
  searchTimer = setTimeout(() => { searchTimer = null; cPage.value = 1; loadContacts() }, 300)
})
onUnmounted(() => { if (searchTimer) clearTimeout(searchTimer) })

onMounted(loadFirst)
</script>
