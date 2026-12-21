<template>
  <div class="app-page chats-page" :class="{ 'is-mobile': isMobile }">
    <!-- 顶栏里的页面标题不是标题元素：这里给读屏软件一个一级标题 -->
    <h1 class="sr-only">{{ t('nav.chats') }}</h1>
    <div class="wx-shell">
      <!-- 左：会话列表（仿微信聊天列表） -->
      <aside v-show="showList" class="wx-list" :aria-label="t('chatv.sessionList')">
        <div class="wx-list-tools">
          <FcInput v-model="search" size="small" :placeholder="t('chatv.searchPh')" :aria-label="t('chatv.searchPh')"
                   :prefix-icon="Search" clearable />
          <FcSegmented v-model="chatKind" size="sm" block :options="kindOptions" :aria-label="t('chatv.kindLabel')"
                       @change="reload" />
          <div class="wx-list-meta">
            <AccountFilterSelect v-model="account" width="100%" @change="onAccountChange" @loaded="accounts = $event" />
            <span class="meta">{{ t('chatv.loaded', { n: rows.length }) }}</span>
          </div>
        </div>
        <div ref="listEl" class="sess-scroll" role="listbox" :aria-label="t('chatv.sessionList')" @scroll="onSessScroll">
          <!-- 键盘：↑ / ↓ 在会话间移动并打开，回车 / 空格打开当前会话；焦点只停在当前会话那一行（Tab 一步跳过整张列表） -->
          <div v-for="r in viewRows" :key="selectionKey(r)" class="sess-item" :data-user="r.username"
               :data-chat-key="selectionKey(r)" :class="{ active: isActive(r) }" role="option"
               :aria-selected="isActive(r)" :tabindex="selectionKey(r) === tabStopKey ? 0 : -1"
               @click="openChat(r)" @keydown="onSessKey($event, r)">
            <div class="sess-avwrap">
              <FcAvatar :src="avatarAt(r.username, rowAccount(r))" :name="dispAt(r.username, rowAccount(r))" size="medium" />
            </div>
            <div class="sess-main">
              <div class="sess-top">
                <span class="sess-name">{{ dispAt(r.username, rowAccount(r)) }}</span>
                <span class="sess-time">{{ fmtSessTime(r.last_message_at) }}</span>
              </div>
              <div class="sess-bottom">
                <span class="sess-summary">{{ sessSummary(r) }}</span>
                <span v-if="r.account" class="sess-account" :title="r.account">{{ accountLabel(r.account) }}</span>
              </div>
            </div>
          </div>
          <div v-if="listLoading" class="sess-foot">{{ t('chatv.loadingMore') }}</div>
          <div v-else-if="!hasMoreChats && rows.length" class="sess-foot">{{ t('chatv.noMore') }}</div>
          <FcEmpty v-if="!listLoading && !viewRows.length" type="empty" :title="t('chatv.noChat')"
                   style="padding: 32px 0" />
        </div>
      </aside>

      <!-- 右：聊天气泡区 -->
      <section v-show="showChat" class="wx-chat">
        <div class="wx-chat-head">
          <!-- 手机单栏：返回会话列表 -->
          <FcButton v-if="isMobile" variant="text" class="chat-back" :icon="Back" :title="t('chatv.back')"
                    :aria-label="t('chatv.back')" @click="backToList" />
          <div class="wx-chat-headmain">
            <span class="wx-chat-title" role="button" tabindex="0" @click="openDetail"
                  @keydown.enter.prevent="openDetail" @keydown.space.prevent="openDetail">{{ headTitle }}</span>
            <span class="wx-chat-sub">{{ headSub }}</span>
          </div>
          <span class="spacer" />
          <!-- 次级按钮：这一页的主按钮只有「发送」。手机上只留图标（title / aria-label 仍是「刷新」） -->
          <FcButton variant="secondary" size="sm" :loading="msgLoading" :disabled="!activeChat"
                    :icon="isMobile ? Refresh : undefined"
                    :title="isMobile ? t('chatv.refresh') : undefined" :aria-label="t('chatv.refresh')"
                    @click="reloadMsgs">
            <template v-if="!isMobile">{{ t('chatv.refresh') }}</template>
          </FcButton>
        </div>

        <div v-if="!activeChat" class="wx-chat-empty">{{ t('chatv.emptyPick') }}</div>

        <template v-else>
          <div ref="chatEl" class="chat-wrap" role="region" tabindex="0" :aria-label="t('chatv.messages')"
               @scroll="onChatScroll" @keydown="onChatKey">
            <div v-if="olderBusy" class="chat-hint">{{ t('chatv.loadingEarlier') }}</div>
            <div v-else-if="!hasMoreMsgs && msgs.length" class="chat-hint">{{ t('chatv.noEarlier') }}</div>
            <FcButton v-else-if="hasMoreMsgs" variant="secondary" size="sm" style="align-self: center; margin: 8px 0"
                      @click="loadOlder">{{ t('chatv.loadEarlier') }}</FcButton>
            <div v-if="!msgLoading && !msgs.length && !echoesOfChat.length" class="chat-empty">{{ t('chatv.noMessages') }}</div>

            <template v-for="(m, i) in chatRows" :key="m.id">
              <div v-if="showTimeAt(i)" class="chat-time">{{ fmtChatTime(timeOf(m)) }}</div>
              <div v-if="isSysMsg(m)" class="chat-sys">{{ oneLine(bubbleBody(m)) }}</div>
              <div v-else class="chat-row" :class="{ self: isSelf(m) }">
                <!-- 头像点开联系人详情：做成真按钮，键盘够得着、读屏软件读得出 -->
                <button class="chat-avatar" type="button" tabindex="-1"
                        :title="t('chatv.viewContact', { name: dispName(m.sender_username || activeChat) })"
                        :aria-label="t('chatv.viewContact', { name: dispName(m.sender_username || activeChat) })"
                        @click="openContact(m.sender_username || activeChat)">
                  <FcAvatar :src="avatarOf(m.sender_username || activeChat)"
                            :name="dispName(m.sender_username || activeChat)" size="medium" />
                </button>
                <div class="chat-body">
                  <div v-if="showNick(m)" class="chat-nick">{{ dispName(m.sender_username) }}</div>
                  <div class="chat-bubble" :class="{ bare: bubbleBare(m), revoked: m.is_revoked }" role="button" tabindex="-1"
                       @click="openMsgDetail(m)" @keydown.enter.prevent="openMsgDetail(m)"
                       @keydown.space.prevent="openMsgDetail(m)">
                    <template v-if="m.is_revoked">{{ t('chatv.revoked') }}</template>
                    <template v-else-if="bubbleKind(m) === 'text'">{{ bubbleBody(m) }}</template>
                    <template v-else-if="bubbleKind(m) === 'emoji'">
                      <img v-if="emojiUrl(m)" class="emoji-img" :src="emojiUrl(m)" alt="">
                      <span v-else class="chat-ph">{{ t('ph.emoji') }}</span>
                    </template>
                    <template v-else-if="bubbleKind(m) === 'img'">
                      <div class="img-ph"><span>[{{ m.type_name || 'IMG' }}]</span></div>
                    </template>
                    <span v-else-if="bubbleKind(m) === 'voice'" class="voice-strip">{{ voiceLabel(m) }}</span>
                    <template v-else-if="bubbleKind(m) === 'quote'">
                      <div class="quote-title">{{ appTitle(m) }}</div>
                      <div v-if="appReferText(m)" class="quote-ref">{{ appReferText(m) }}</div>
                    </template>
                    <template v-else-if="bubbleKind(m) === 'file'">
                      <div class="file-card">
                        <span class="file-ico">{{ appFileExt(m) }}</span>
                        <span class="file-info">
                          <span class="file-name">{{ appTitle(m) }}</span>
                          <span v-if="appFileSize(m)" class="file-size">{{ appFileSize(m) }}</span>
                        </span>
                      </div>
                    </template>
                    <template v-else-if="bubbleKind(m) === 'link'">
                      <div class="link-title">{{ appTitle(m) }}</div>
                      <div v-if="appDes(m)" class="link-des">{{ appDes(m) }}</div>
                    </template>
                    <span v-else class="chat-ph">{{ bubbleBody(m) }}</span>
                  </div>
                </div>
              </div>
            </template>

            <!-- 本地回显：任务已受理，等 wxbot-helper OCR 执行回执 -->
            <template v-for="e in echoesOfChat" :key="'echo-' + e.id">
              <div class="chat-row self">
                <FcAvatar :name="myWxid || 'me'" size="medium" />
                <div class="chat-body">
                  <div class="chat-bubble self-send">{{ e.text }}</div>
                </div>
              </div>
              <div class="chat-sys" :class="{ 'send-fail': !e.ok }">{{ e.note }}</div>
            </template>
          </div>

          <!-- 发送输入区：走 SEND_MESSAGE 任务，由 wxbot-helper OCR 执行 -->
          <div class="chat-composer">
            <!-- 手机上没有 Enter / Shift+Enter 可言：占位不提快捷键，输入框也矮一行 -->
            <FcInput v-model="draft" type="textarea" :rows="isMobile ? 2 : 3" :aria-label="t('chatv.composerLabel')"
                     :placeholder="isMobile ? t('chatv.composerPhMobile') : t('chatv.composerPh')"
                     class="composer-input" @keydown.enter="onDraftEnter"
                     @compositionstart="cmpOn = true" @compositionend="onCmpEnd" />
            <div class="chat-composer-foot">
              <span class="chat-composer-hint">{{ sendHint }}</span>
              <FcButton variant="primary" size="sm" :loading="sendBusy" :disabled="!draft.trim() || !activeChat || !myAccount"
                        @click="sendDraft">{{ sendBusy ? t('chatv.sending') : t('chatv.send') }}</FcButton>
            </div>
          </div>

          <button v-if="showBottomBtn" type="button" class="chat-gobottom" :title="t('chatv.toBottom')"
                  :aria-label="t('chatv.toBottom')" @click="scrollBottom">↓</button>
        </template>
      </section>
    </div>

    <!-- 会话详情：群聊 = 成员宫格 + 字段；单聊 = 字段行 -->
    <FcDrawer v-model:open="detailOpen" :title="t('chatv.detailTitle')" size="420px">
      <template v-if="detailOpen">
        <div v-if="detailLoading"><FcSkeleton variant="text" :rows="4" /></div>
        <template v-else>
          <div v-if="members.length" class="c-members">
            <button v-for="mb in members.slice(0, 10)" :key="mb.member_username" class="c-member" type="button"
                    :title="t('chatv.viewContact', { name: dispName(mb.member_username) })"
                    @click="openContact(mb.member_username)">
              <FcAvatar :src="avatarOf(mb.member_username)" :name="dispName(mb.member_username)" size="small" />
              <span class="c-mname">{{ dispName(mb.member_username) }}</span>
            </button>
          </div>
          <div v-if="membersFailed" class="c-none">{{ t('chatv.noMembers') }}</div>
          <div class="dlg-fields">
            <div class="cfield"><span class="k">{{ t('msg.chatId') }}</span><span class="v">{{ activeChat }}</span></div>
            <div class="cfield"><span class="k">{{ t('col.status') }}</span>
              <span class="v">{{ activeChatIsGroup ? t('chatv.kindGroups') : t('chatv.kindDirect') }}</span></div>
            <div class="cfield"><span class="k">{{ t('msg.messageCount') }}</span>
              <span class="v">{{ activeChatCount }}</span></div>
            <div v-if="myAccount" class="cfield"><span class="k">{{ t('tok.account') }}</span><span class="v">{{ myAccount }}</span></div>
          </div>
        </template>
      </template>
    </FcDrawer>

    <!-- 消息详情 -->
    <FcDialog v-model:open="msgDlgOpen" :title="t('chatv.msgTitle')" width="560px">
      <template v-if="msgDlg">
        <div class="dlg-fields">
          <div class="cfield"><span class="k">ID</span><span class="v">{{ msgDlg.id }}</span></div>
          <div v-if="msgDlg.server_id" class="cfield"><span class="k">{{ t('chatv.serverId') }}</span>
            <span class="v">{{ msgDlg.server_id }}</span></div>
          <div class="cfield"><span class="k">{{ t('msg.sender') }}</span>
            <span class="v">{{ msgDlg.sender_username || '—' }}</span></div>
          <div class="cfield"><span class="k">{{ t('msg.type') }}</span>
            <span class="v">{{ msgDlg.type_name || '—' }}（{{ msgDlg.type_code || '—' }}）</span></div>
          <div class="cfield"><span class="k">{{ t('msg.time') }}</span>
            <span class="v">{{ fmtTime(msgDlg.create_time) }}</span></div>
          <div v-for="(s, si) in msgDlg.sources || []" :key="si" class="cfield">
            <span class="k">{{ t('chatv.sourceN', { n: si + 1 }) }}</span>
            <span class="v mono">{{ s.account }} / {{ s.shard }} / {{ s.local_id }}</span></div>
        </div>
        <pre class="msg-pre">{{ msgDlg.body || '—' }}</pre>
      </template>
      <template #footer>
        <FcButton v-if="msgDlg?.sender_username" size="sm" @click="openContact(msgDlg.sender_username)">
          {{ t('chatv.viewContactBtn') }}</FcButton>
        <FcButton size="sm" @click="copyBody">{{ t('common.copy') }}</FcButton>
        <FcButton variant="primary" size="sm" @click="msgDlgOpen = false">{{ t('common.confirm') }}</FcButton>
      </template>
    </FcDialog>

    <!-- 联系人名片 -->
    <FcDialog v-model:open="contactOpen" :title="t('chatv.contactTitle')" width="420px">
      <template v-if="contactInfo">
        <div class="c-head">
          <FcAvatar :src="contactInfo.big_head_url || ''" :name="contactInfo.username" size="large" />
          <span class="c-name">{{ contactInfo.remark || contactInfo.nick_name || contactInfo.username }}</span>
        </div>
        <div class="dlg-fields">
          <div class="cfield"><span class="k">{{ t('msg.chatId') }}</span><span class="v">{{ contactInfo.username }}</span></div>
          <div v-if="contactInfo.alias" class="cfield"><span class="k">{{ t('contact.alias') }}</span>
            <span class="v">{{ contactInfo.alias }}</span></div>
          <div v-if="contactInfo.nick_name" class="cfield"><span class="k">{{ t('contact.nickname') }}</span>
            <span class="v">{{ contactInfo.nick_name }}</span></div>
          <div v-if="contactInfo.remark" class="cfield"><span class="k">{{ t('contact.remark2') }}</span>
            <span class="v">{{ contactInfo.remark }}</span></div>
          <div v-if="contactInfo.source" class="cfield"><span class="k">{{ t('contact.source') }}</span>
            <span class="v">{{ contactInfo.source }}</span></div>
        </div>
      </template>
      <div v-else class="c-none">{{ t('chatv.stranger') }}</div>
    </FcDialog>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { Back, Refresh, Search } from '@element-plus/icons-vue'
import {
  FcAvatar, FcButton, FcDialog, FcDrawer, FcEmpty, FcInput, FcSegmented,
  FcSkeleton,
} from '@/components/sdk'
import AccountFilterSelect from '@/components/AccountFilterSelect.vue'
import { requestData, requestDataAll, pushAll, errorText, useEvents, type Envelope } from '@/api/msg'
import { ApiError } from '@/api/client'
import type { AccountVO, ChatRowVO, ContactRowVO, CursorPageVO, MessageRowVO, PageVO } from '@/api/types'
import { fmtTime, useResponsive } from '@/composables'

/* ================= 左栏：会话列表 ================= */

const { t } = useI18n()
const route = useRoute()

const rows = ref<ChatRowVO[]>([])
const listLoading = ref(false)
const hasMoreChats = ref(true)
const page = ref(1)
const PAGE_SIZE = 50

const search = ref('')
const chatKind = ref('')
const kindOptions = [
  { label: t('chatv.kindAll'), value: '' },
  { label: t('chatv.kindGroups'), value: 'group' },
  { label: t('chatv.kindDirect'), value: 'direct' },
]

const accounts = ref<AccountVO[]>([])
/** 空串 = 全部账号；共享选择器负责全量分页、在线状态刷新与账号 → wxid 映射。 */
const account = ref(typeof route.query.account === 'string' ? route.query.account : '')
const accountLabel = (value: string) => accounts.value.find((a) => a.account === value)?.wxid || value
const activeChat = ref('')
const activeAccount = ref('')
const activeKey = computed(() => scopedKey(activeAccount.value, activeChat.value))
function scopedKey(scope: string | null | undefined, username: string) {
  return `${scope || ''}\n${username}`
}
function rowAccount(r: ChatRowVO): string {
  return r.account || account.value || ''
}
function selectionKey(r: ChatRowVO): string {
  return scopedKey(rowAccount(r), r.username)
}
function isActive(r: ChatRowVO): boolean {
  return selectionKey(r) === activeKey.value
}

/** 只认用户实际点中的「账号 + 会话」；绝不按同名会话的第一行猜发送账号。 */
const myAccount = computed(() => activeAccount.value)
const myWxid = computed(() => {
  const hit = accounts.value.find((a) => a.account === myAccount.value)
  return hit?.wxid || ''
})

const viewRows = computed(() => {
  const kw = search.value.trim().toLowerCase()
  if (!kw) return rows.value
  return rows.value.filter((r) => {
    const hay = [r.username, r.display_name, r.last_body, dispAt(r.username, rowAccount(r))]
    return hay.some((x) => (x || '').toLowerCase().includes(kw))
  })
})

const activeChatIsGroup = computed(() => activeChat.value.endsWith('@chatroom'))
const activeChatCount = computed(() =>
  Number(rows.value.find((r) => selectionKey(r) === activeKey.value)?.message_count ?? 0))

/** chat.list 的查询条件（列表加载与实时刷新共用同一份）。 */
function chatListData(p: number, scope = account.value) {
  return {
    page: p, page_size: PAGE_SIZE,
    ...(scope ? { account: scope } : {}),
    ...(chatKind.value === 'group' ? { is_group: true } : {}),
    ...(chatKind.value === 'direct' ? { is_group: false } : {}),
  }
}

let chatSeq = 0
let msgSeq = 0
let contactSeq = 0
let detailSeq = 0
let nameEpoch = 0

async function loadChats() {
  const mine = ++chatSeq
  const scope = account.value
  const requestedPage = page.value
  listLoading.value = true
  try {
    const data = await requestData<PageVO<ChatRowVO>>('chat.list', chatListData(requestedPage, scope))
    if (mine !== chatSeq || scope !== account.value) return
    setRows(requestedPage === 1 ? (data.list ?? []) : [...rows.value, ...(data.list ?? [])])
    hasMoreChats.value = requestedPage * PAGE_SIZE < Number(data.total)
    // 显示名也按账号缓存；全部账号下同一会话的不同账号分别解析。
    const refs = new Map<string, { username: string; account: string }>()
    data.list.forEach((r) => {
      const rowScope = r.account || scope || ''
      refs.set(scopedKey(rowScope, r.username), { username: r.username, account: rowScope })
      if (r.last_sender_username) {
        refs.set(scopedKey(rowScope, r.last_sender_username), { username: r.last_sender_username, account: rowScope })
      }
    })
    prefetchNameRefs([...refs.values()])
    if (!rows.value.some((r) => selectionKey(r) === activeKey.value)) {
      if (rows.value.length) selectChat(rows.value[0])
      else {
        activeChat.value = ''
        activeAccount.value = ''
        msgs.value = []
      }
    }
  } catch (e) {
    if (mine === chatSeq) ElMessage.error(errorText(e))
  } finally {
    if (mine === chatSeq) listLoading.value = false
  }
}

function reload() {
  page.value = 1
  hasMoreChats.value = true
  loadChats()
}

function onAccountChange() {
  // 用户名相同也不代表同一选择：作废旧请求，保留各账号自己的草稿/回显但绝不在新视图复用。
  msgSeq++
  contactSeq++
  detailSeq++
  nameEpoch++
  if (nameRetryTimer) { clearTimeout(nameRetryTimer); nameRetryTimer = null }
  activeChat.value = ''
  activeAccount.value = ''
  rows.value = []
  msgs.value = []
  msgCursor.value = ''
  hasMoreMsgs.value = true
  msgLoading.value = false
  olderBusy.value = false
  liveDuringLoad = false
  detailLoading.value = false
  nameMap.value = {}
  avatarMap.value = {}
  rowNames.value = {}
  fetchedUsers.clear()
  nameRetries.clear()
  contactOpen.value = false
  detailOpen.value = false
  msgDlgOpen.value = false
  reload()
}

function onSessScroll(e: Event) {
  const el = e.target as HTMLElement
  if (el.scrollTop + el.clientHeight >= el.scrollHeight - 60 && hasMoreChats.value && !listLoading.value) {
    page.value += 1
    loadChats()
  }
}

/* ================= 显示名 / 头像（联系人缓存） ================= */

const nameMap = ref<Record<string, string>>({})
const avatarMap = ref<Record<string, string>>({})
/** 缓存键包含账号；同名联系人在不同账号下可以有不同昵称、备注和头像。 */
const fetchedUsers = new Set<string>()
const NAME_BATCH = 200
const NAME_MAX_LEN = 64
const NAME_RETRY_MAX = 4
const NAME_RETRY_BACKOFF = [3000, 8000, 16000, 30000]
interface NameRef { username: string; account: string }
interface NameRetry extends NameRef { count: number }
interface NameBatch { refs: NameRef[]; account: string; epoch: number }
const nameRetries = new Map<string, NameRetry>()
let nameRetryTimer: ReturnType<typeof setTimeout> | null = null

/** 会话行自带的显示名也按账号保存，通讯录里查不到时用它兜底。 */
const rowNames = ref<Record<string, string>>({})

function currentNameScope(): string {
  return activeAccount.value || account.value || ''
}

function setRows(list: ChatRowVO[]) {
  rows.value = list
  for (const r of list) {
    const key = scopedKey(rowAccount(r), r.username)
    if (r.display_name && !rowNames.value[key]) rowNames.value[key] = r.display_name
  }
  // 深链 /chats?chat=X（不带 account）会先合成一行「无归属」占位并选中它；随后的刷新里
  // 真实行（带账号）会把它替换掉——选中必须跟着迁到那一行，否则 .active 消失、发送归属变空。
  // 同名会话在多个账号都出现时归属有歧义，保持原样（此时深链应带 account 参数）。
  if (activeChat.value && !list.some((r) => selectionKey(r) === activeKey.value)) {
    const hit = list.filter((r) => r.username === activeChat.value)
    if (hit.length === 1) activeAccount.value = rowAccount(hit[0])
  }
}

function dispAt(u?: string | null, scope = currentNameScope()): string {
  if (!u) return ''
  const key = scopedKey(scope, u)
  return nameMap.value[key] || rowNames.value[key] || u
}
function dispName(u?: string | null): string {
  return dispAt(u, currentNameScope())
}
function avatarAt(u?: string | null, scope = currentNameScope()): string {
  return (u && avatarMap.value[scopedKey(scope, u)]) || ''
}
function avatarOf(u?: string | null): string {
  return avatarAt(u, currentNameScope())
}

/**
 * 多账号也合并成一次 pushAll：每批最多 200 个同名空间内的用户名，且请求带自己的 account。
 * 切账号用 epoch 作废旧回包；限流重试记录同样按「账号 + 用户名」隔离。
 */
function prefetchNames(users: string[], retrying = false, scope = currentNameScope()) {
  return prefetchNameRefs(users.filter(Boolean).map((username) => ({ username, account: scope })), retrying)
}

async function prefetchNameRefs(refs: NameRef[], retrying = false) {
  const epoch = nameEpoch
  const unique = new Map<string, NameRef>()
  for (const ref of refs) {
    const key = scopedKey(ref.account, ref.username)
    if (ref.username && ref.username.length <= NAME_MAX_LEN && (retrying || !fetchedUsers.has(key))) {
      unique.set(key, ref)
    }
  }
  if (!unique.size) return
  const byAccount = new Map<string, NameRef[]>()
  for (const ref of unique.values()) {
    fetchedUsers.add(scopedKey(ref.account, ref.username))
    const list = byAccount.get(ref.account) ?? []
    list.push(ref)
    byAccount.set(ref.account, list)
  }
  const batches: NameBatch[] = []
  for (const [account, list] of byAccount) {
    for (let i = 0; i < list.length; i += NAME_BATCH) {
      batches.push({ refs: list.slice(i, i + NAME_BATCH), account, epoch })
    }
  }
  let replies: Envelope[]
  try {
    replies = await pushAll(...batches.map((batch) => ({
      type: 'contact.list',
      data: {
        usernames: batch.refs.map((r) => r.username), page_size: NAME_BATCH,
        ...(batch.account ? { account: batch.account } : {}),
      },
    })))
  } catch {
    replies = batches.map(() => ({ type: 'contact.list', code: -1 }) as Envelope)
  }
  if (epoch !== nameEpoch) return
  batches.forEach((batch, k) => applyNames(batch, replies[k]))
}

function applyNames(batch: NameBatch, reply?: Envelope) {
  const keys = batch.refs.map((r) => scopedKey(r.account, r.username))
  if (reply?.code === 0) {
    keys.forEach((key) => nameRetries.delete(key))
    const list = (reply.data as PageVO<ContactRowVO> | null)?.list ?? []
    list.forEach((c) => {
      const at = batch.refs.findIndex((r) => r.username === c.username)
      if (at < 0) return
      const key = keys[at]
      nameMap.value[key] = c.remark || c.nick_name || c.username
      if (c.big_head_url) avatarMap.value[key] = c.big_head_url
    })
    return
  }
  const retryable = !reply || (reply.code ?? 0) < 0 || Boolean(reply.error?.some((e) => e.code === 'RATE_LIMITED'))
  if (!retryable) return
  let pending = false
  batch.refs.forEach((ref, i) => {
    const key = keys[i]
    const n = (nameRetries.get(key)?.count ?? 0) + 1
    if (n > NAME_RETRY_MAX) {
      fetchedUsers.delete(key)
      nameRetries.delete(key)
      return
    }
    nameRetries.set(key, { ...ref, count: n })
    pending = true
  })
  if (pending) scheduleNameRetry(reply)
}

function scheduleNameRetry(reply?: Envelope) {
  const hinted = Number((reply?.message || '').match(/(\d+)\s*秒/)?.[1] || 0)
  const attempt = Math.min(...[...nameRetries.values()].map((r) => r.count))
  const delay = hinted > 0 ? Math.min(hinted * 1000 + 500, 65_000)
    : NAME_RETRY_BACKOFF[Math.min(attempt, NAME_RETRY_BACKOFF.length) - 1]
  if (nameRetryTimer) clearTimeout(nameRetryTimer)
  const epoch = nameEpoch
  nameRetryTimer = setTimeout(async () => {
    nameRetryTimer = null
    if (epoch !== nameEpoch) return
    await prefetchNameRefs([...nameRetries.values()].map(({ username, account }) => ({ username, account })), true)
  }, delay)
}

/* ================= 右栏：消息气泡流 ================= */

const msgs = ref<MessageRowVO[]>([])
const msgCursor = ref('')
const hasMoreMsgs = ref(true)
const msgLoading = ref(false)
const olderBusy = ref(false)
const showBottomBtn = ref(false)
const chatEl = ref<HTMLElement | null>(null)

// 接口按时间倒序返回；聊天序 = 反转（旧上新下）
const chatRows = computed(() => [...msgs.value].reverse())

function timeOf(m: MessageRowVO): number {
  if (m.create_time_raw) return Number(m.create_time_raw)
  if (m.create_time) return Math.floor(new Date(m.create_time).getTime() / 1000)
  return 0
}

/**
 * 取当前会话的消息。两次调用之间切换了会话时，先前那次的结果作废（深链进入时尤其容易撞上：
 * 列表加载完会先选中首个会话，随后深链再切到目标会话——首个会话的迟到响应不能画到目标会话里）。
 */
async function loadMsgs(reset: boolean) {
  const chat = activeChat.value
  if (!chat) return
  const mine = ++msgSeq
  const selection = activeKey.value
  const scope = activeAccount.value
  const cursor = reset ? '' : msgCursor.value
  msgLoading.value = true
  if (reset) olderBusy.value = false
  try {
    const data = await requestData<CursorPageVO<MessageRowVO>>('message.list', {
      chat_username: chat, limit: 50,
      ...(scope ? { account: scope } : {}),
      ...(!reset && cursor ? { cursor } : {}),
    })
    if (mine !== msgSeq || selection !== activeKey.value) return
    msgs.value = reset ? (data.list ?? []) : [...(data.list ?? []), ...msgs.value]
    msgCursor.value = data.next_cursor || ''
    hasMoreMsgs.value = Boolean(data.has_more)
    if (reset) {
      const users = new Set<string>()
      ;(data.list ?? []).forEach((m) => m.sender_username && users.add(m.sender_username))
      prefetchNames([...users], false, scope)
      await nextTick()
      if (mine !== msgSeq || selection !== activeKey.value) return
      const el = chatEl.value
      if (el) el.scrollTop = el.scrollHeight
      if (!showChat.value) pinOnShow = true
    }
  } catch (e) {
    if (mine !== msgSeq || selection !== activeKey.value) return
    if (e instanceof ApiError && e.code === 10400) {
      if (reset) msgs.value = []
      msgCursor.value = ''
      hasMoreMsgs.value = false
      return
    }
    ElMessage.error(errorText(e))
  } finally {
    if (mine === msgSeq) {
      msgLoading.value = false
      if (liveDuringLoad) {
        liveDuringLoad = false
        loadMsgs(true)
      }
    }
  }
}

function reloadMsgs() {
  msgCursor.value = ''
  hasMoreMsgs.value = true
  olderBusy.value = false
  loadMsgs(true)
}

async function loadOlder() {
  if (!hasMoreMsgs.value || olderBusy.value || msgLoading.value) return
  const el = chatEl.value
  const oldH = el ? el.scrollHeight : 0
  const oldTop = el ? el.scrollTop : 0
  const mine = ++msgSeq
  const selection = activeKey.value
  const scope = activeAccount.value
  const chat = activeChat.value
  const cursor = msgCursor.value
  olderBusy.value = true
  try {
    const data = await requestData<CursorPageVO<MessageRowVO>>('message.list',
      { chat_username: chat, limit: 50, cursor,
        ...(scope ? { account: scope } : {}) })
    if (mine !== msgSeq || selection !== activeKey.value) return
    msgs.value = [...(data.list ?? []), ...msgs.value]
    msgCursor.value = data.next_cursor || ''
    hasMoreMsgs.value = Boolean(data.has_more)
    await nextTick()
    if (mine !== msgSeq || selection !== activeKey.value) return
    const e2 = chatEl.value
    if (e2) e2.scrollTop = e2.scrollHeight - oldH + oldTop
  } catch {
    if (mine === msgSeq) hasMoreMsgs.value = false
  } finally {
    if (mine === msgSeq) olderBusy.value = false
  }
}

/** 消息区离底部还有多远。聊天区藏着时（display:none）量不出来，用最后一次可见时的记忆值。 */
let lastGap = 0
function chatGap(el: HTMLElement | null): number {
  if (!el) return 0
  return showChat.value ? el.scrollHeight - el.scrollTop - el.clientHeight : lastGap
}

function onChatScroll(e: Event) {
  const el = e.target as HTMLElement
  lastGap = el.scrollHeight - el.scrollTop - el.clientHeight
  showBottomBtn.value = lastGap > 400
  if (el.scrollTop < 60 && hasMoreMsgs.value && !olderBusy.value && !msgLoading.value) loadOlder()
}

function scrollBottom() {
  const el = chatEl.value
  if (el) el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' })
}

// 手机（< 768px）放不下两栏：会话列表与聊天区二选一——点会话进聊天区，返回钮回列表。
// 两栏都留在 DOM 里（v-show），宽屏照旧两栏并排。元素 display:none 期间滚动位置会被清零，
// 所以藏起来之前记下、露面之后还回去（下面两个 watch）；进页面时默认选中的首个会话是在聊天区
// 藏着的时候加载的，那时贴底落空——pinOnShow 记着这笔账，露面时补上
const { isMobile } = useResponsive()
const listEl = ref<HTMLElement | null>(null)
const mobilePane = ref<'list' | 'chat'>('list')
const showList = computed(() => !isMobile.value || mobilePane.value === 'list')
const showChat = computed(() => !isMobile.value || mobilePane.value === 'chat')
let pinOnShow = false
let savedListTop = 0
let savedChat: { key: string; top: number } | null = null
watch(showList, (shown) => {
  if (!shown) {
    if (listEl.value) savedListTop = listEl.value.scrollTop      // 回调先于 DOM 更新：此刻还量得到
    return
  }
  nextTick(() => { if (listEl.value) listEl.value.scrollTop = savedListTop })
})
watch(showChat, (shown) => {
  if (!shown) {
    const el = chatEl.value
    if (el && activeChat.value) savedChat = { key: activeKey.value, top: el.scrollTop }
    return
  }
  nextTick(() => {
    const el = chatEl.value
    if (!el) return
    if (pinOnShow) {                              // 藏着的时候加载 / 来了新消息：露面就贴到最新一条
      pinOnShow = false
      el.scrollTop = el.scrollHeight
    } else if (savedChat && savedChat.key === activeKey.value) {
      el.scrollTop = savedChat.top                // 同一个会话：接着刚才读到的地方
    }
  })
})

function openChat(r: ChatRowVO) {
  mobilePane.value = 'chat'
  selectChat(r)
}

function backToList() {
  mobilePane.value = 'list'
}

/** 会话列表的键盘操作：↑ / ↓ 移到上 / 下一个会话并打开（焦点跟着走），回车 / 空格打开当前会话。 */
function onSessKey(e: KeyboardEvent, r: ChatRowVO) {
  if (e.key === 'Enter' || e.key === ' ') {
    e.preventDefault()
    openChat(r)
    return
  }
  if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp') return
  e.preventDefault()
  const rows = viewRows.value
  const next = rows[rows.findIndex((x) => selectionKey(x) === selectionKey(r)) + (e.key === 'ArrowDown' ? 1 : -1)]
  if (!next) return
  openChat(next)
  const key = selectionKey(next)
  nextTick(() => [...(listEl.value?.querySelectorAll<HTMLElement>('.sess-item') ?? [])]
    .find((el) => el.dataset.chatKey === key)?.focus())
}

/** 列表里唯一的一个 Tab 落点：当前会话那一行；当前会话被搜索 / 筛选掉掉出列表时给第一行。 */
const tabStopKey = computed(() => viewRows.value.some((r) => selectionKey(r) === activeKey.value)
  ? activeKey.value : (viewRows.value[0] ? selectionKey(viewRows.value[0]) : null))

/** 消息区的键盘操作：↑ / ↓ 在气泡之间移动焦点（气泡不在 Tab 序列里，Tab 从消息区一步到输入框）；
 *  ← / → 把焦点交给这一条的发送者头像（同样不在 Tab 序列里），回车打开联系人名片，Tab 再往下走。 */
function onChatKey(e: KeyboardEvent) {
  if (e.key === 'ArrowLeft' || e.key === 'ArrowRight') {
    const avatar = (e.target as HTMLElement | null)?.closest?.('.chat-row')
      ?.querySelector<HTMLElement>('.chat-avatar')
    if (!avatar) return
    e.preventDefault()
    avatar.focus()
    return
  }
  if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp') return
  const bubbles = chatEl.value ? [...chatEl.value.querySelectorAll<HTMLElement>('.chat-bubble')] : []
  if (!bubbles.length) return
  e.preventDefault()
  const at = bubbles.indexOf(document.activeElement as HTMLElement)
  const step = e.key === 'ArrowDown' ? 1 : -1
  const target = at < 0 ? (step > 0 ? bubbles[0] : bubbles[bubbles.length - 1]) : bubbles[at + step]
  target?.focus()
}

function selectChat(r: ChatRowVO) {
  const key = selectionKey(r)
  if (key === activeKey.value && (msgs.value.length || msgLoading.value)) return
  msgSeq++
  contactSeq++
  detailSeq++
  liveDuringLoad = false
  activeAccount.value = rowAccount(r)
  activeChat.value = r.username
  msgs.value = []
  msgCursor.value = ''
  hasMoreMsgs.value = true
  olderBusy.value = false
  detailOpen.value = false
  contactOpen.value = false
  msgDlgOpen.value = false
  loadMsgs(true)
}

const headTitle = computed(() => dispName(activeChat.value))
const headSub = computed(() => {
  const n = activeChatCount.value
  if (activeChatIsGroup.value) return n ? t('chatv.history', { n }) : ''
  return n ? t('chatv.history', { n }) : ''
})

/* ================= 时间 / 摘要 ================= */

const WEEK_CN = ['日', '一', '二', '三', '四', '五', '六']
const dayStart = (d: Date) => new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime()

function fmtSessTime(iso?: string | null): string {
  if (!iso) return ''
  const d = new Date(iso)
  const now = new Date()
  const p = (n: number) => String(n).padStart(2, '0')
  const days = Math.round((dayStart(now) - dayStart(d)) / 86400000)
  if (days === 0) return p(d.getHours()) + ':' + p(d.getMinutes())
  if (days === 1) return t('chatv.yesterday')
  if (days > 1 && days < 7) return t('chatv.weekday', { d: WEEK_CN[d.getDay()] })
  if (d.getFullYear() === now.getFullYear())
    return t('chatv.monthDay', { m: d.getMonth() + 1, d: d.getDate() })
  return `${d.getFullYear()}/${d.getMonth() + 1}/${d.getDate()}`
}

function fmtChatTime(sec: number): string {
  if (!sec || sec <= 0) return '—'
  const d = new Date(sec * 1000)
  const now = new Date()
  const p = (n: number) => String(n).padStart(2, '0')
  const hm = p(d.getHours()) + ':' + p(d.getMinutes())
  const days = Math.round((dayStart(now) - dayStart(d)) / 86400000)
  if (days === 0) return hm
  if (days === 1) return `${t('chatv.yesterday')} ${hm}`
  if (days > 1 && days < 7) return `${t('chatv.weekday', { d: WEEK_CN[d.getDay()] })} ${hm}`
  if (d.getFullYear() === now.getFullYear())
    return t('chatv.monthDayTime', { m: d.getMonth() + 1, d: d.getDate(), hm })
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${hm}`
}

function showTimeAt(i: number): boolean {
  if (i === 0) return true
  return timeOf(chatRows.value[i]) - timeOf(chatRows.value[i - 1]) > 300
}

function oneLine(s?: string | null): string {
  return (s || '').replace(/\r|\n/g, ' ')
}

function sessSummary(r: ChatRowVO): string {
  const text = bubblePreview(r.last_type_code, r.last_body)
  if (r.is_group && r.last_sender_username) {
    return dispAt(r.last_sender_username, rowAccount(r)) + ': ' + text
  }
  return text
}

/* ================= 气泡内容分型（掩码 + XML 解析，口径同 wxbot-helper） ================= */

function tcOf(m: { type_code?: string | null }): number {
  const n = Number(m.type_code)
  return Number.isFinite(n) ? (n & 0xFFFFFFFF) : 0
}

function plainBody(m: MessageRowVO): string {
  // 群聊历史消息 content 可能带「sender: 」前缀——冒号+空白后紧跟 < 才剥（避免误伤正文冒号）
  return (m.body || '').replace(/^[A-Za-z0-9_@+.-]{1,64}:\s*(?=<)/, '').trim()
}

function isSysMsg(m: MessageRowVO): boolean {
  const tc = tcOf(m)
  return tc === 10000 || tc === 10002
}
function isSelf(m: MessageRowVO): boolean {
  return Boolean(m.sender_username && myWxid.value && m.sender_username === myWxid.value)
}
function showNick(m: MessageRowVO): boolean {
  return activeChatIsGroup.value && !isSelf(m)
}

interface ParsedApp { kind: 'quote' | 'file' | 'link'; title: string; des: string; url: string; fileExt: string; fileLen: number; refer: { name: string; text: string } | null }
const appCache = new WeakMap<MessageRowVO, ParsedApp | null>()

function parseAppmsg(m: MessageRowVO): ParsedApp | null {
  if (appCache.has(m)) return appCache.get(m) ?? null
  let out: ParsedApp | null = null
  try {
    const doc = new DOMParser().parseFromString(plainBody(m), 'text/xml')
    if (doc.getElementsByTagName('parsererror').length) throw new Error('bad xml')
    const app = doc.getElementsByTagName('appmsg')[0]
    if (!app) throw new Error('no appmsg')
    const txt = (tag: string) => {
      const el = app.getElementsByTagName(tag)[0]
      return el ? (el.textContent || '').trim() : ''
    }
    let fileExt = ''
    let fileLen = 0
    const att = app.getElementsByTagName('appattach')[0]
    if (att) {
      const fe = att.getElementsByTagName('fileext')[0]
      if (fe) fileExt = (fe.textContent || '').trim()
      const tl = parseInt(att.getElementsByTagName('totallen')[0]?.textContent || '', 10)
      if (tl > 0) fileLen = tl
    }
    let refer: { name: string; text: string } | null = null
    const rf = app.getElementsByTagName('refermsg')[0]
    if (rf) {
      const rn = rf.getElementsByTagName('displayname')[0]
      const rc = rf.getElementsByTagName('content')[0]
      refer = { name: rn ? (rn.textContent || '').trim() : '', text: (rc ? rc.textContent || '' : '').trim().slice(0, 60) }
    }
    const inner = parseInt(txt('type'), 10) || 0
    const kind = inner === 57 && refer ? 'quote' : inner === 6 ? 'file' : 'link'
    out = { kind, title: txt('title'), des: txt('des'), url: txt('url'), fileExt, fileLen, refer }
  } catch {
    out = null
  }
  appCache.set(m, out)
  return out
}

const emojiCache = new WeakMap<MessageRowVO, string>()
function emojiUrl(m: MessageRowVO): string {
  if (emojiCache.has(m)) return emojiCache.get(m) || ''
  let u = ''
  try {
    const doc = new DOMParser().parseFromString(plainBody(m), 'text/xml')
    const el = doc.getElementsByTagName('emoji')[0]
    if (el) u = el.getAttribute('cdnurl') || el.getAttribute('url') || ''
  } catch { u = '' }
  emojiCache.set(m, u)
  return u
}

const voiceCache = new WeakMap<MessageRowVO, number>()
function voiceSecs(m: MessageRowVO): number {
  if (voiceCache.has(m)) return voiceCache.get(m) || 0
  let s = 0
  try {
    const doc = new DOMParser().parseFromString(plainBody(m), 'text/xml')
    const el = doc.getElementsByTagName('voicemsg')[0]
    const ms = el ? parseInt(el.getAttribute('voicelength') || '0', 10) : 0
    if (ms > 0) s = Math.round(ms / 1000)
  } catch { s = 0 }
  voiceCache.set(m, s)
  return s
}
function voiceLabel(m: MessageRowVO): string {
  const s = voiceSecs(m)
  return s > 0 ? `▶ ${s}″` : `[${m.type_name || '语音'}]`
}

function bubbleKind(m: MessageRowVO): string {
  const tc = tcOf(m)
  if (tc === 1) return (m.body || '').trim() ? 'text' : 'ph'
  if (tc === 3) return 'img'
  if (tc === 34) return 'voice'
  if (tc === 47) return 'emoji'
  if (tc === 49) {
    const a = parseAppmsg(m)
    return a ? a.kind : 'ph'
  }
  return 'ph'
}
function bubbleBare(m: MessageRowVO): boolean {
  return bubbleKind(m) === 'emoji'
}

/** 摘要/占位正文：文本原文；非文本按类型给占位文案。 */
function bubblePreview(tc: string | null | undefined, body: string | null | undefined): string {
  const n = Number(tc)
  const mask = Number.isFinite(n) ? (n & 0xFFFFFFFF) : 0
  if (mask === 1) return oneLine(body)
  if (mask === 3) return `[${t('ph.image')}]`
  if (mask === 34) return `[${t('ph.voice')}]`
  if (mask === 43) return `[${t('ph.video')}]`
  if (mask === 47) return `[${t('ph.emoji')}]`
  if (mask === 48) return `[${t('ph.location')}]`
  if (mask === 49) return `[${t('ph.card')}]`
  // 未知类型：有正文给正文；会话摘要场景两者皆空时给空串（不显示 [?] 噪声）
  return oneLine(body)
}
function bubbleBody(m: MessageRowVO): string {
  // 气泡正文兜底：空内容时仅气泡内退回类型标注，摘要侧保持干净
  return bubblePreview(m.type_code, m.body) || `[${m.type_name || m.type_code || '?'}]`
}

function appTitle(m: MessageRowVO): string {
  return parseAppmsg(m)?.title || `[${t('ph.card')}]`
}
function appDes(m: MessageRowVO): string {
  return parseAppmsg(m)?.des || ''
}
function appReferText(m: MessageRowVO): string {
  const a = parseAppmsg(m)
  return a?.refer ? `${a.refer.name}：${a.refer.text}` : ''
}
function appFileExt(m: MessageRowVO): string {
  const e = (parseAppmsg(m)?.fileExt || 'file').toLowerCase()
  return e.length > 5 ? e.slice(0, 5) : e
}
function appFileSize(m: MessageRowVO): string {
  const n = parseAppmsg(m)?.fileLen || 0
  if (!n) return ''
  if (n < 1024) return `${n} B`
  if (n < 1048576) return `${(n / 1024).toFixed(1)} KB`
  return `${(n / 1048576).toFixed(1)} MB`
}

/* ================= 弹层 ================= */

const msgDlgOpen = ref(false)
const msgDlg = ref<MessageRowVO | null>(null)
function openMsgDetail(m: MessageRowVO) {
  msgDlg.value = m
  msgDlgOpen.value = true
}
function copyBody() {
  if (msgDlg.value?.body) {
    navigator.clipboard?.writeText(msgDlg.value.body)
    ElMessage.success(t('common.copied'))
  }
}

const contactOpen = ref(false)
const contactInfo = ref<ContactRowVO | null>(null)
async function openContact(u?: string | null) {
  if (!u) return
  const mine = ++contactSeq
  const scope = currentNameScope()
  const key = scopedKey(scope, u)
  contactInfo.value = { username: u, nick_name: nameMap.value[key] !== u ? nameMap.value[key] : undefined,
    big_head_url: avatarMap.value[key] }
  contactOpen.value = true
  try {
    const p = await requestData<PageVO<ContactRowVO>>('contact.list', {
      username: u, page_size: 1, ...(scope ? { account: scope } : {}),
    })
    if (mine !== contactSeq || !contactOpen.value || contactInfo.value?.username !== u) return
    const c = p.list.find((x) => x.username === u)
    if (c) {
      contactInfo.value = c
      nameMap.value[key] = c.remark || c.nick_name || u
      if (c.big_head_url) avatarMap.value[key] = c.big_head_url
    }
  } catch {
    if (mine === contactSeq && contactInfo.value?.username === u) contactInfo.value = { username: u }
  }
}

const detailOpen = ref(false)
const detailLoading = ref(false)
const members = ref<{ member_username: string }[]>([])
const membersFailed = ref(false)
async function openDetail() {
  if (!activeChat.value) return
  const mine = ++detailSeq
  const selection = activeKey.value
  const scope = activeAccount.value
  const group = activeChat.value
  detailOpen.value = true
  members.value = []
  membersFailed.value = false
  if (!activeChatIsGroup.value) { detailLoading.value = false; return }
  detailLoading.value = true
  try {
    const p = await requestData<PageVO<{ member_username: string }>>('group_member.list', {
      group_username: group, union: !scope, page_size: 10,
      ...(scope ? { account: scope } : {}),
    })
    if (mine !== detailSeq || !detailOpen.value || selection !== activeKey.value) return
    members.value = p.list ?? []
    prefetchNames(members.value.map((m) => m.member_username), false, scope)
  } catch {
    if (mine === detailSeq) membersFailed.value = true
  } finally {
    if (mine === detailSeq) detailLoading.value = false
  }
}

/* ================= 发送（SEND_MESSAGE 任务，OCR 由 wxbot-helper 执行） ================= */

interface EchoRow { id: number; key: string; chat: string; account: string; text: string; ok: boolean; note: string; status?: string }
const echoes = ref<EchoRow[]>([])
const echoesOfChat = computed(() => echoes.value.filter((e) => e.key === activeKey.value))

/** 草稿按「账号 + 会话」隔离；切换后既看不到旧草稿，也不会被旧发送回包清掉。 */
const drafts = ref<Record<string, string>>({})
const draft = computed({
  get: () => drafts.value[activeKey.value] || '',
  set: (v: string) => { drafts.value[activeKey.value] = v },
})
const sendBusy = ref(false)
const cmpOn = ref(false)
let cmpEndAt = 0

const sendHint = computed(() => {
  if (!myAccount.value) return t('chatv.pickAccount')
  const to = dispName(activeChat.value) || activeChat.value || '-'
  return sendBusy.value ? t('chatv.sendingTo', { to, account: accountLabel(myAccount.value) })
    : t('chatv.sendTo', { to, account: accountLabel(myAccount.value) })
})

function onCmpEnd() {
  cmpOn.value = false
  cmpEndAt = Date.now()
}
function onDraftEnter(e: KeyboardEvent) {
  // 组词中的 Enter = 候选选词；刚结束组词 150ms 内的 Enter 同样不发送（IME 提交用）
  if ((e as KeyboardEvent & { isComposing?: boolean }).isComposing || cmpOn.value
      || Date.now() - cmpEndAt < 150) return
  if (!e.shiftKey) {
    e.preventDefault()
    sendDraft()
  }
}

async function sendDraft() {
  const chat = activeChat.value
  const key = activeKey.value
  const sendAccount = myAccount.value
  const raw = drafts.value[key] || ''
  const text = raw.trim()
  if (!chat || !text || sendBusy.value) return
  if (!sendAccount) { ElMessage.warning(t('chatv.pickAccount')); return }
  sendBusy.value = true
  try {
    const { task_id } = await requestData<{ task_id: string }>('task.create', {
      task_type: 'SEND_MESSAGE',
      account: sendAccount,
      target: chat,
      payload: { chat_username: chat, text },
    })
    echoes.value.push({
      id: Number(task_id), key, chat, account: sendAccount, text, ok: true, status: 'PENDING',
      note: t('chatv.sentAsEcho', { id: task_id }),
    })
    // 只清这次实际发出的原文；用户在请求在途时继续编辑的内容必须保留。
    if (drafts.value[key] === raw) drafts.value[key] = ''
    await nextTick()
    if (key === activeKey.value) scrollBottom()
  } catch (e) {
    echoes.value.push({
      id: Date.now(), key, chat, account: sendAccount, text, ok: false,
      note: t('chatv.sendFail', { msg: errorText(e) }),
    })
  } finally {
    sendBusy.value = false
  }
}

/* ================= 实时（事件流：message.created / task.changed） ================= */

/** message.created 的消息体（同 delivery.dispatch 的 message）。 */
interface LiveMessage {
  id?: string; chat_username?: string; sender_username?: string
  source_accounts?: string[]
  type_code?: string | null; type_name?: string | null; body?: string | null
  create_time?: string | null; create_time_raw?: string | number | null; is_revoked?: boolean
}

let sessionTimer: ReturnType<typeof setTimeout> | null = null
let refreshing = false
let liveDuringLoad = false

/** 当前会话的新消息直接追加成气泡（消息数组按接口序存放：新 → 旧）。 */
function appendLive(list: LiveMessage[]) {
  const have = new Set(msgs.value.map((m) => String(m.id)))
  const fresh = list.filter((m) => m.id && !have.has(String(m.id)))
  if (!fresh.length) return
  const el = chatEl.value
  const nearBottom = !el || chatGap(el) < 120
  msgs.value = [...fresh.slice().reverse(), ...msgs.value] as MessageRowVO[]
  prefetchNames(fresh.map((m) => m.sender_username || '').filter(Boolean))
  if (nearBottom) {
    if (showChat.value) nextTick(scrollBottom)
    else pinOnShow = true          // 聊天区藏着（手机单栏停在列表上）：贴底等它露面再做
  }
}

/** 实时刷新会话列表：重取已装载的各页（一次推送）并原位替换，不改变当前选中的会话。 */
async function refreshSessions() {
  if (refreshing || listLoading.value) return
  if (!rows.value.length) {
    reload()
    return
  }
  const mine = ++chatSeq
  const scope = account.value
  const requestedPage = page.value
  refreshing = true
  try {
    const pages = await requestDataAll<PageVO<ChatRowVO>[]>(
      Array.from({ length: requestedPage }, (_, k) => ({ type: 'chat.list', data: chatListData(k + 1, scope) })))
    if (mine !== chatSeq || scope !== account.value) return
    setRows(pages.flatMap((p) => p.list ?? []))
    hasMoreChats.value = requestedPage * PAGE_SIZE < Number(pages[pages.length - 1]?.total ?? 0)
    const refs = rows.value.flatMap((r) => {
      const rowScope = r.account || scope || ''
      return [r.username, r.last_sender_username || ''].filter(Boolean)
        .map((username) => ({ username, account: rowScope }))
    })
    prefetchNameRefs(refs)
  } catch { /* 静默：下一次事件再试 */ } finally { refreshing = false }
}

function onLiveEvents(events: Envelope[]) {
  const created = events.filter((e) => e.type === 'message.created')
    .map((e) => (e.data ?? null) as LiveMessage | null)
    .filter((m): m is LiveMessage => Boolean(m && m.chat_username))
  const changed = events.filter((e) => e.type === 'task.changed')

  // 会话列表：摘要、时间、排序跟着变（攒批去抖，入库高峰不刷成筛子）
  if (created.length || changed.length) {
    if (sessionTimer) clearTimeout(sessionTimer)
    sessionTimer = setTimeout(() => { sessionTimer = null; refreshSessions() }, 600)
  }

  // 当前会话的新消息
  const mine = created.filter((m) => m.chat_username === activeChat.value
    && (!activeAccount.value || Boolean(m.source_accounts?.includes(activeAccount.value))))
  if (mine.length && msgLoading.value) liveDuringLoad = true    // 正在加载：等这次加载结束再整体重取
  else if (mine.length) appendLive(mine)

  // 自己发出去的消息同步回来后，本地回显让位给真实气泡
  const synced = mine.filter((m) => myWxid.value && m.sender_username === myWxid.value && (m.body || '').trim())
  if (synced.length) {
    const texts = new Set(synced.map((m) => (m.body as string).trim()))
    echoes.value = echoes.value.filter((e) => !(e.key === activeKey.value && texts.has(e.text.trim())))
  }

  // 发送任务的状态回显：PENDING → DISPATCHED → SUCCEEDED / FAILED / …
  for (const e of changed) {
    const d = (e.data ?? {}) as { task_id?: unknown; status?: unknown }
    const echo = echoes.value.find((x) => x.id === Number(d.task_id))
    if (echo) {
      echo.status = String(d.status ?? '')
      echo.note = t('chatv.taskState', { id: d.task_id, status: echo.status })
    }
  }
}

/* ================= 装载 ================= */

onMounted(() => {
  // 实时：新消息入库 → 当前会话追加气泡 + 会话列表刷新；任务状态变化 → 发送回显更新
  useEvents(['message.created', 'task.changed'], onLiveEvents, 250)
})
onUnmounted(() => {
  chatSeq++
  msgSeq++
  contactSeq++
  detailSeq++
  nameEpoch++
  if (sessionTimer) clearTimeout(sessionTimer)
  if (nameRetryTimer) clearTimeout(nameRetryTimer)
})

onMounted(async () => {
  await loadChats()
  // 深链 /chats?chat=<username>：自动选中。目标不在首页列表里（很久没动静的会话）时
  // 合成一行置顶，保证深链不会静默失效；无深链时 loadChats 已回落到首个会话
  const q = (route.query.chat as string) || ''
  if (q) {
    mobilePane.value = 'chat'                      // 深链直接落在聊天区（手机单栏时）
    const hit = rows.value.find((r) => r.username === q && (!account.value || rowAccount(r) === account.value))
    if (hit) selectChat(hit)
    else {
      setRows([{ username: q, account: account.value || null,
        is_group: q.endsWith('@chatroom') } as ChatRowVO, ...rows.value])
      prefetchNames([q], false, account.value || '')
      selectChat(rows.value[0])
    }
  }
})

// 路由切走再切回时列表若是空的（深链直达又没等到首屏等场景）按需补一次
watch(() => route.fullPath, () => {
  if (route.path.endsWith('/chats') && !rows.value.length) reload()
})
</script>

<style scoped lang="scss">
/* 布局类样式：颜色/圆角/阴影一律走 SDK token */
/* fc-main 是 flex column；本页要 app 式固定布局：flex:1 + min-height:0 才能让
   chat-wrap 成为内部滚动容器，composer 始终钉在视口底部（否则高度随消息流增长）。 */
.chats-page { padding: 0 !important; flex: 1; min-height: 0; display: flex; flex-direction: column; }
.wx-shell { flex: 1; min-height: 0; display: flex; }

/* ---- 左栏：会话列表 ---- */
.wx-list { width: 300px; flex: none; min-height: 0; display: flex; flex-direction: column;
  border-right: 1px solid var(--app-border-light); background: var(--app-bg-card); }
.wx-list-tools { flex: none; display: flex; flex-direction: column; gap: 8px; padding: 10px;
  border-bottom: 1px solid var(--app-border-light); }
.wx-list-meta { display: flex; align-items: center; gap: 8px; }
.wx-list-meta .meta { flex: none; font-size: 12px; color: var(--app-text-tertiary); white-space: nowrap; }
.sess-scroll { flex: 1; min-height: 0; overflow-y: auto; }
.sess-item { display: flex; gap: 10px; padding: 10px 12px; cursor: pointer; align-items: center; }
.sess-item:hover { background: var(--app-bg-muted); }
.sess-item.active { background: var(--app-primary); }
.sess-item.active .sess-name { color: var(--app-on-primary); }
/* 当前行里的摘要 / 时间与名字同色（原先叠了一层半透明的白做「淡一点」，压到 4.3:1 以下；层次靠字号） */
.sess-item.active .sess-summary { color: var(--app-on-primary); }
.sess-item.active .sess-time { color: var(--app-on-primary); }
.sess-main { flex: 1; min-width: 0; }
.sess-top { display: flex; align-items: baseline; gap: 8px; }
.sess-name { flex: 1; min-width: 0; font-size: 14px; font-weight: 500; color: var(--app-text);
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.sess-time { flex: none; font-size: 12px; color: var(--app-text-quaternary); }
.sess-bottom { display: flex; margin-top: 3px; }
.sess-summary { flex: 1; min-width: 0; font-size: 13px; color: var(--app-text-tertiary);
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.sess-account { flex: none; max-width: 88px; margin-left: 6px; overflow: hidden; text-overflow: ellipsis;
  white-space: nowrap; font-size: 11px; color: var(--app-text-quaternary); }
.sess-item.active .sess-account { color: var(--app-on-primary); }
.sess-foot { text-align: center; font-size: 12px; color: var(--app-text-quaternary); padding: 8px 0 10px; }

/* ---- 右栏：聊天区 ---- */
.wx-chat { flex: 1; min-width: 0; min-height: 0; display: flex; flex-direction: column;
  position: relative; background: var(--app-bg-page); }
.wx-chat-head { flex: none; min-height: 56px; display: flex; align-items: center; gap: 10px;
  padding: 6px 14px; background: var(--app-bg-card); border-bottom: 1px solid var(--app-border-light); }
.wx-chat-headmain { min-width: 0; display: flex; flex-direction: column; justify-content: center; gap: 1px; }
.wx-chat-title { font-size: 15px; font-weight: 500; color: var(--app-text);
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap; cursor: pointer; }
.wx-chat-title:hover { text-decoration: underline; }
.wx-chat-sub { max-width: 100%; font-size: 11px; color: var(--app-text-tertiary); line-height: 1.2;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
/* 手机单栏：列表占满整宽（宽屏是左侧 300px 的一栏）。min-width: 0 不能省：flex 项的下限缺省是内容宽度，
   一行不换行的会话摘要能把整栏撑出屏幕（摘要自己有省略号，但那要栏先肯变窄） */
.chats-page.is-mobile .wx-list { width: auto; flex: 1; min-width: 0; border-right: none; }
/* 手机单栏的返回钮：撑到触控热区（≥44px），图标左缘贴着头部的内边距 */
.chat-back { flex: none; min-width: 44px; min-height: 44px; margin-left: -10px; padding: 0; }
.chat-empty { flex: 1; display: flex; align-items: center; justify-content: center;
  font-size: 13px; color: var(--app-text-quaternary); }
.wx-chat-empty { flex: 1; display: flex; align-items: center; justify-content: center;
  font-size: 14px; color: var(--app-text-quaternary); }
.spacer { flex: 1; }

.chat-wrap { flex: 1; min-height: 0; overflow-y: auto; background: var(--app-bg-card);
  padding: 16px 24px; font-size: 14px; display: flex; flex-direction: column; }
.chat-time { text-align: center; font-size: 12px; color: var(--app-text-quaternary); margin: 12px 0; }
.chat-sys { text-align: center; font-size: 12px; color: var(--app-text-quaternary); margin: 6px 0; }
.chat-sys.send-fail { color: var(--app-color-danger); }
.chat-row { display: flex; align-items: flex-start; gap: 10px; margin: 6px 0; }
.chat-row.self { flex-direction: row-reverse; }
.chat-body { max-width: 62%; min-width: 0; }
.chat-row.self .chat-body { display: flex; flex-direction: column; align-items: flex-end; }
.chat-nick { font-size: 12px; color: var(--app-text-tertiary); margin: 0 0 2px 2px; }
.chat-bubble { display: inline-block; max-width: 100%; box-sizing: border-box;
  background: var(--app-bg-muted); border-radius: var(--app-radius-sm); padding: 9px 12px;
  line-height: 1.55; word-break: break-all; cursor: pointer; color: var(--app-text); }
.chat-row.self .chat-bubble { background: var(--app-primary); color: var(--app-on-primary); }
.chat-bubble.self-send { white-space: pre-wrap; word-break: break-word; }
.chat-bubble.revoked { font-style: italic; color: var(--app-text-tertiary); cursor: default; }
.chat-bubble.bare { background: transparent; padding: 0; }
.chat-ph { color: var(--app-text-secondary); }
.emoji-img { display: block; max-width: 120px; max-height: 120px; border-radius: var(--app-radius-sm); }
.img-ph { width: 116px; height: 87px; display: flex; align-items: center; justify-content: center;
  background: var(--app-bg-muted); border: 1px dashed var(--app-border-light);
  border-radius: var(--app-radius-sm); color: var(--app-text-tertiary); font-size: 13px; }
.voice-strip { color: var(--app-text-secondary); font-size: 14px; user-select: none; }
.quote-title { font-size: 13px; font-weight: 600; }
.quote-ref { margin-top: 6px; max-width: 100%; box-sizing: border-box; padding: 5px 8px;
  background: color-mix(in srgb, var(--app-text-quaternary) 18%, transparent);
  border-left: 3px solid var(--app-text-quaternary); border-radius: var(--app-radius-xs);
  font-size: 11px; color: var(--app-text-secondary);
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.link-title { font-size: 13px; font-weight: 600; }
.link-des { margin-top: 4px; font-size: 12px; color: var(--app-text-secondary); line-height: 1.45;
  display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.file-card { display: flex; align-items: center; gap: 10px; min-width: 190px; }
.file-ico { flex: none; width: 36px; height: 36px; box-sizing: border-box;
  border-radius: var(--app-radius-sm); background: var(--app-color-info); color: var(--app-on-primary, #fff);
  font-size: 10px; display: flex; align-items: center; justify-content: center;
  word-break: break-all; padding: 3px; overflow: hidden; }
.file-info { min-width: 0; display: flex; flex-direction: column; gap: 3px; }
.file-name { font-size: 13px; word-break: break-all; }
.file-size { font-size: 11px; color: var(--app-text-tertiary); }
.chat-hint { text-align: center; font-size: 12px; color: var(--app-text-quaternary); margin: 8px 0; }

/* ---- 输入区 ---- */
.chat-composer { flex: none; background: var(--app-bg-card);
  border-top: 1px solid var(--app-border-light); padding: 6px 12px 8px; }
.composer-input :deep(.el-textarea__inner) { resize: none; }
.chat-composer-foot { display: flex; align-items: center; gap: 10px; margin-top: 6px; }
.chat-composer-hint { flex: 1; min-width: 0; font-size: 11px; color: var(--app-text-quaternary);
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.chat-gobottom { position: absolute; right: 20px; bottom: 140px; z-index: 5;
  width: 34px; height: 34px; box-sizing: border-box; border-radius: var(--app-radius-full);
  border: 1px solid var(--app-border-light); background: var(--app-bg-card);
  color: var(--app-text-secondary); font-size: 15px; cursor: pointer; padding: 0;
  display: flex; align-items: center; justify-content: center;
  box-shadow: var(--app-shadow-md); }
.chat-gobottom:hover { background: var(--app-bg-muted); color: var(--app-text); }
/* 触控设备：回到底部钮撑到 44×44（它不是 el-button，App.vue 里那条通用规则管不到） */
@media (pointer: coarse) {
  .chat-gobottom { width: 44px; height: 44px; }
  .chat-avatar, .c-member { min-width: 44px; min-height: 44px; }
}

/* ---- 详情字段（弹层共用） ---- */
.cfield { display: flex; line-height: 1.9; font-size: 13px; }
.cfield .k { flex: none; width: 80px; color: var(--app-text-tertiary); font-size: 12px;
  text-align: right; margin-right: 12px; }
.cfield .v { flex: 1; min-width: 0; word-break: break-all; color: var(--app-text); }
.cfield .v.mono { font-family: monospace; font-size: 12px; }
.c-head { display: flex; flex-direction: column; align-items: center; gap: 8px; padding: 4px 0 12px; }
.c-head .c-name { font-size: 16px; font-weight: 500; color: var(--app-text); }
.c-none { color: var(--app-text-tertiary); font-size: 12px; text-align: center; margin-top: 8px; }
.c-members { display: grid; grid-template-columns: repeat(5, 1fr); gap: 10px 4px; padding: 4px 0 12px; }
.c-member { min-width: 0; display: flex; flex-direction: column; align-items: center;
  gap: 3px; cursor: pointer; padding: 0; border: 0; background: transparent; font: inherit; }
/* 点开联系人详情的头像：真按钮，去掉按钮外观 */
.chat-avatar { flex: none; padding: 0; border: 0; background: transparent; line-height: 0; cursor: pointer;
  border-radius: var(--app-radius-full); }
/* 键盘焦点看得见：焦点环走 token（实心底色的那几处换成底色上的前景色） */
.sess-item:focus-visible, .wx-chat-title:focus-visible, .chat-wrap:focus-visible {
  outline: 2px solid var(--app-primary); outline-offset: -2px; }
.chat-bubble:focus-visible { outline: 2px solid var(--app-primary); outline-offset: 2px; }
.sess-item.active:focus-visible, .chat-row.self .chat-bubble:focus-visible { outline-color: var(--app-on-primary); }
.c-mname { max-width: 100%; font-size: 11px; color: var(--app-text-secondary); text-align: center;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.msg-pre { background: var(--app-bg-muted); border-radius: var(--app-radius-sm); padding: 8px;
  white-space: pre-wrap; word-break: break-all; margin: 8px 0 0;
  font-family: Consolas, 'Courier New', monospace; font-size: 12px; color: var(--app-text); }
</style>
