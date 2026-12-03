<template>
  <div class="app-page">
    <FcSectionHeader :title="t('msg.title')" />

    <FcSection>
      <FcFilterBar>
        <FcInput v-model="q" :placeholder="t('msg.searchPh')" :aria-label="t('msg.searchPh')" clearable style="width: 320px"
                 @enter="runSearch" @update:model-value="onQuery" />
        <FcTag v-if="searching" color="primary" size="sm" closable :close-label="t('common.close')" @close="clearSearch">
          {{ t('msg.searchingAs', { q: searchedQ }) }}
        </FcTag>
      </FcFilterBar>

      <!-- 搜索结果：全库按内容模糊匹配（message.search，游标分页） -->
      <template v-if="searching">
        <FcTable :data="hits" :loading="loadingHits" empty-type="no-result" stripe>
          <el-table-column :label="t('msg.time')" width="170">
            <template #default="{ row }">{{ fmt(row.create_time) }}</template>
          </el-table-column>
          <el-table-column :label="t('msg.chatId')" min-width="180" show-overflow-tooltip>
            <template #default="{ row }">
              <button type="button" class="link-cell" @click="openChat(row.chat_username || '')">{{ row.chat_username }}</button>
            </template>
          </el-table-column>
          <el-table-column prop="sender_username" :label="t('msg.sender')" min-width="150" show-overflow-tooltip />
          <el-table-column prop="type_name" :label="t('msg.type')" width="90" />
          <el-table-column :label="t('msg.body')" min-width="280">
            <template #default="{ row }">
              <span class="body-cell">{{ row.is_revoked ? t('chatv.revoked') : (row.body || '—') }}</span>
            </template>
          </el-table-column>
        </FcTable>
        <div class="load-more">
          <FcButton variant="secondary" size="sm" :loading="loadingHits" :disabled="!hasMoreHits" @click="loadHits(true)">
            {{ hasMoreHits ? t('msg.loadMore') : t('msg.noMore') }}
          </FcButton>
        </div>
      </template>

      <!-- 会话列表（按最近消息排序）：点一行看该会话的消息 -->
      <template v-else>
        <FcTable class="chat-table" :data="chats" :loading="loadingChats" stripe
                 @row-click="(r: ChatRow) => openChat(r.username)">
          <el-table-column :label="t('msg.chatId')" min-width="200" show-overflow-tooltip>
            <template #default="{ row }">
              <button type="button" class="link-cell" @click.stop="openChat(row.username)">{{ row.username }}</button>
            </template>
          </el-table-column>
          <el-table-column prop="display_name" :label="t('msg.displayName')" min-width="160" />
          <el-table-column :label="t('msg.isGroup')" width="100">
            <template #default="{ row }">
              <FcTag :color="row.is_group ? 'warning' : 'gray'" size="sm">{{ row.is_group ? t('common.yes') : t('common.no') }}</FcTag>
            </template>
          </el-table-column>
          <el-table-column prop="message_count" :label="t('msg.messageCount')" width="120" align="right" class-name="num" />
        </FcTable>
        <FcPagination v-model:current-page="chatPage" v-model:page-size="chatPageSize" :total="chatTotal"
                      style="margin-top: 12px; justify-content: flex-end" @change="loadChats" />
      </template>
    </FcSection>

    <!-- 会话消息 -->
    <FcDrawer v-model:open="msgOpen" :title="t('msg.ofChat', { chat: activeChat })" size="720px" append-to-body>
      <FcTable :data="msgs" :loading="loadingMsgs" stripe>
        <el-table-column :label="t('msg.time')" width="170">
          <template #default="{ row }">{{ fmt(row.create_time) }}</template>
        </el-table-column>
        <el-table-column prop="sender_username" :label="t('msg.sender')" min-width="150" show-overflow-tooltip />
        <el-table-column prop="type_name" :label="t('msg.type')" width="90" />
        <el-table-column :label="t('msg.body')" min-width="280">
          <template #default="{ row }">
            <span class="body-cell">{{ row.is_revoked ? t('chatv.revoked') : (row.body || '—') }}</span>
          </template>
        </el-table-column>
      </FcTable>
      <div class="load-more">
        <FcButton variant="secondary" size="sm" :loading="loadingMsgs"
                  :disabled="!msgHasMore" @click="loadMsgs(true)">
          {{ msgHasMore ? t('msg.loadMore') : t('msg.noMore') }}
        </FcButton>
      </div>
    </FcDrawer>
  </div>
</template>

<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { FcSectionHeader, FcSection, FcTable, FcTag, FcButton, FcFilterBar, FcInput, FcPagination, FcDrawer } from '@/components/sdk'
import { requestData, errorText, useEvents, type Envelope } from '@/api/msg'
import { fmtTime as fmt } from '@/composables'
import type { CursorPageVO, PageVO } from '@/api/types'

interface ChatRow {
  username: string; display_name?: string; is_group?: boolean
  message_count?: number; last_message_time?: string
}
interface MsgRow {
  id: string; chat_username?: string; sender_username?: string; type_name?: string
  body?: string; create_time?: string; is_revoked?: boolean
}

const { t } = useI18n()
const chats = ref<ChatRow[]>([])
const loadingChats = ref(false)
const chatPage = ref(1)
const chatPageSize = ref(20)
const chatTotal = ref(0)

const msgOpen = ref(false)
const loadingMsgs = ref(false)
const activeChat = ref('')
const msgs = ref<MsgRow[]>([])
const msgCursor = ref('')
const msgHasMore = ref(false)


async function loadChats() {
  loadingChats.value = true
  try {
    const data = await requestData<PageVO<ChatRow>>('chat.list', { page: chatPage.value, page_size: chatPageSize.value })
    chats.value = data.list ?? []
    chatTotal.value = Number(data.total)
  } catch (e) {
    ElMessage.error(errorText(e))
  } finally {
    loadingChats.value = false
  }
}

async function openChat(username: string) {
  if (!username) return
  activeChat.value = username
  msgOpen.value = true
  await loadMsgs(false)
}

// 游标分页（keyset 倒序：先到的是最新消息），加载更多向尾部追加
async function loadMsgs(append = false) {
  loadingMsgs.value = true
  try {
    const data = await requestData<CursorPageVO<MsgRow>>('message.list', {
      chat_username: activeChat.value, limit: 50, ...(append && msgCursor.value ? { cursor: msgCursor.value } : {}),
    })
    msgs.value = append ? [...msgs.value, ...(data.list || [])] : (data.list || [])
    msgCursor.value = data.next_cursor || ''
    msgHasMore.value = Boolean(data.has_more)
  } catch (e) {
    ElMessage.error(errorText(e))
  } finally {
    loadingMsgs.value = false
  }
}

// ---- 全文搜索（message.search：按内容模糊匹配，游标分页）----
const q = ref('')
/** 当前结果对应的关键字（输入框之后被改也不影响已显示的结果）。 */
const searchedQ = ref('')
const searching = ref(false)
const hits = ref<MsgRow[]>([])
const hitCursor = ref('')
const hasMoreHits = ref(false)
const loadingHits = ref(false)

async function runSearch() {
  const text = q.value.trim()
  if (!text) { clearSearch(); return }
  searchedQ.value = text
  searching.value = true
  hits.value = []
  hitCursor.value = ''
  hasMoreHits.value = true
  await loadHits(false)
}

async function loadHits(append: boolean) {
  if (loadingHits.value || (append && !hasMoreHits.value)) return
  loadingHits.value = true
  try {
    const data = await requestData<CursorPageVO<MsgRow>>('message.search', {
      q: searchedQ.value, limit: 50, ...(append && hitCursor.value ? { cursor: hitCursor.value } : {}),
    })
    hits.value = append ? [...hits.value, ...(data.list || [])] : (data.list || [])
    hitCursor.value = data.next_cursor || ''
    hasMoreHits.value = Boolean(data.has_more)
  } catch (e) {
    ElMessage.error(errorText(e))
  } finally {
    loadingHits.value = false
  }
}

function clearSearch() {
  q.value = ''
  searching.value = false
  hits.value = []
}

/** 清空输入框 = 回到会话列表。 */
function onQuery(value: string) {
  if (!value && searching.value) clearSearch()
}

let liveTimer: ReturnType<typeof setTimeout> | null = null
onMounted(() => {
  loadChats()
  // 实时（攒批去抖）：会话列表跟着新消息重取（顺序 / 条数会变）；开着的抽屉正好是来了新消息的会话时，连同消息一起刷新
  useEvents(['message.created'], (events: Envelope[]) => {
    if (liveTimer) clearTimeout(liveTimer)
    liveTimer = setTimeout(() => {
      liveTimer = null
      if (!searching.value) loadChats()
      const inOpen = events.some((e) => (e.data as { chat_username?: string } | null)?.chat_username === activeChat.value)
      if (inOpen && activeChat.value && msgOpen.value) loadMsgs(false)
    }, 400)
  })
})
onUnmounted(() => { if (liveTimer) clearTimeout(liveTimer) })
</script>

<style scoped lang="scss">
.body-cell { white-space: pre-wrap; word-break: break-all; font-size: 12px; }
/* 会话 ID 是个真按钮（看着像链接；键盘够得着）。整行点一下也能打开，但那是鼠标的便利，不拿来当入口 */
.link-cell { padding: 0; border: 0; background: none; font: inherit; text-align: left; cursor: pointer;
  color: var(--app-primary-text); }
.link-cell:hover { text-decoration: underline; }
.link-cell:focus-visible { outline: 2px solid var(--app-primary); outline-offset: 2px; border-radius: 2px; }
/* 触控设备上把它撑到热区大小（短的会话 ID 不到 44px 宽） */
@media (pointer: coarse) { .link-cell { min-width: 44px; min-height: 44px; } }
.load-more { display: flex; justify-content: center; margin-top: 12px; }
</style>

