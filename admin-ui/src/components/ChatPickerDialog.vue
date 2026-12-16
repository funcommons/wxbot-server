<template>
  <FcDialog v-model:open="visible" :title="t('sub.pickerTitle')" :width="isMobile ? undefined : '620px'"
            :height="isMobile ? undefined : 'min(720px, calc(100vh - 48px))'" :fullscreen="isMobile"
            dialog-class="chat-picker" :close-on-click-modal="false" append-to-body>
    <div class="picker">
      <div class="picker-tools">
        <FcInput v-model="keyword" class="picker-search" clearable :prefix-icon="Search"
                 :placeholder="t('sub.pickerSearch')" :aria-label="t('sub.pickerSearch')" />
        <FcSegmented v-model="kind" :options="kindOptions" :aria-label="t('sub.pickerKind')" @change="reload" />
      </div>

      <div class="picker-bar">
        <span class="picker-count">{{ t('sub.pickedCount', { n: draft.size }) }}</span>
        <FcButton variant="text" size="sm" :disabled="!rows.length" @click="selectListed">{{ t('sub.selectList') }}</FcButton>
        <FcButton variant="text" size="sm" :disabled="!draft.size" @click="draft = new Set()">{{ t('sub.clearPicked') }}</FcButton>
      </div>

      <!-- 每一行是一个 <label>：整行都是勾选框的点击范围，勾选框的名称就是这一行的文字 -->
      <div class="picker-list" role="group" :aria-label="t('sub.pickerTitle')">
        <label v-for="r in rows" :key="r.username" class="pick-row" :class="{ 'is-on': draft.has(r.username) }">
          <input type="checkbox" class="pick-box" :checked="draft.has(r.username)" @change="toggle(r.username, $event)" />
          <FcAvatar :name="displayName(r)" size="small" />
          <span class="pick-main">
            <span class="pick-name">{{ displayName(r) }}</span>
            <span v-if="displayName(r) !== r.username" class="pick-id">{{ r.username }}</span>
          </span>
          <FcTag :color="r.is_group ? 'primary' : 'gray'">{{ r.is_group ? t('sub.isGroup') : t('sub.isDirect') }}</FcTag>
        </label>

        <div v-if="loading" class="picker-foot" role="status">{{ t('common.loading') }}</div>
        <FcButton v-else-if="hasMore" variant="secondary" size="sm" class="picker-more" @click="load(false)">
          {{ t('sub.loadMore') }}
        </FcButton>
        <div v-else-if="rows.length" class="picker-foot">{{ t('sub.noMore') }}</div>
        <FcEmpty v-if="!loading && !rows.length" type="search" :title="t('sub.noResult')" style="padding: 24px 0" />
      </div>
    </div>

    <template #footer>
      <FcButton @click="visible = false">{{ t('common.cancel') }}</FcButton>
      <FcButton variant="primary" @click="confirm">
        {{ draft.size ? t('sub.confirmN', { n: draft.size }) : t('common.confirm') }}
      </FcButton>
    </template>
  </FcDialog>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { Search } from '@element-plus/icons-vue'
import { FcAvatar, FcButton, FcDialog, FcEmpty, FcInput, FcSegmented, FcTag, type SelectOption } from '@/components/sdk'
import { requestData, errorText } from '@/api/msg'
import { FILTER_LIMITS } from '@/api/subscriptionFilter'
import type { ChatRowVO, PageVO } from '@/api/types'
import { useResponsive } from '@/composables'
import { useChatNames } from '@/composables/useChatNames'

/**
 * 选择会话（订阅表单的「选择会话」）：从有会话记录 / 有消息的会话里勾选，勾选结果在「确定」时才交回表单。
 *
 * 数据是 `chat.list`：有会话行的 ∪ 只有消息的会话，按最近一条在前排；关键字走服务端
 * （`keyword`：用户名 / 昵称 / 备注 / 微信号 / 群名 / 会话显示名）。每取一页都要把消息表扫一遍做聚合，
 * 所以是「加载更多」按钮，而不是滚动到底自动翻页。名字按会话名称目录解析（useChatNames，与订阅条件同一份目录）；
 * 目录里还没有的，显示会话行自带的显示名 / 用户名。
 */
const props = defineProps<{ open: boolean; selected: string[]; account?: string }>()
const emit = defineEmits<{ 'update:open': [boolean]; confirm: [string[]] }>()

const { t } = useI18n()
const { isMobile } = useResponsive()
const { nameOf, resolve } = useChatNames()

const visible = computed({ get: () => props.open, set: (v: boolean) => emit('update:open', v) })

const PAGE_SIZE = 50
/** 搜索关键字上限（同服务端 chat.list 的 keyword，超了回 10102）。 */
const KEYWORD_MAX = 64
const rows = ref<ChatRowVO[]>([])
const page = ref(1)
const hasMore = ref(false)
const loading = ref(false)
const keyword = ref('')
const kind = ref('')
/** 这次打开期间的勾选草稿；点「确定」才交回去。 */
const draft = ref(new Set<string>())
/** 请求序号：条件变了之后，先前那一页迟到的响应作废。 */
let seq = 0
let searchTimer: ReturnType<typeof setTimeout> | null = null
/** 当前列表是用哪个关键字取的：输入框的值绕了一圈又回到它时（例如重新打开弹窗时清空）不重复请求。 */
let queried = ''

const kindOptions = computed<SelectOption[]>(() => [
  { label: t('chatv.kindAll'), value: '' },
  { label: t('chatv.kindGroups'), value: 'group' },
  { label: t('chatv.kindDirect'), value: 'direct' },
])

function displayName(r: ChatRowVO): string {
  const resolved = nameOf(r.username)
  return resolved !== r.username ? resolved : (r.display_name || r.username)
}

async function load(reset: boolean) {
  const mine = ++seq
  const p = reset ? 1 : page.value + 1
  const kw = keyword.value.trim().slice(0, KEYWORD_MAX)      // 服务端上限 64：超出的截掉（输入框里不必挂着字数计）
  loading.value = true
  try {
    const data = await requestData<PageVO<ChatRowVO>>('chat.list', {
      page: p, page_size: PAGE_SIZE,
      ...(props.account ? { account: props.account } : {}),
      ...(kind.value === 'group' ? { is_group: true } : {}),
      ...(kind.value === 'direct' ? { is_group: false } : {}),
      ...(kw ? { keyword: kw } : {}),
    })
    if (mine !== seq) return
    queried = kw
    const list = data.list ?? []
    // 「加载更多」按页取，列表又是按最近一条消息排的：两页之间有会话来了新消息，它就往前挪了一页、在下一页里再出现一次——去重
    const loaded = new Set(rows.value.map((r) => r.username))
    rows.value = reset ? list : [...rows.value, ...list.filter((r) => !loaded.has(r.username))]
    page.value = p
    hasMore.value = data.has_more ?? p * PAGE_SIZE < Number(data.total)
    resolve(list.map((r) => r.username))
  } catch (e) {
    if (mine === seq) ElMessage.error(errorText(e))
  } finally {
    if (mine === seq) loading.value = false
  }
}

const reload = () => load(true)

// 关键字：停手 300ms 再查（服务端每查一次都要扫一遍消息表，不能每敲一个字发一条）
watch(keyword, () => {
  if (searchTimer) clearTimeout(searchTimer)
  searchTimer = setTimeout(() => {
    searchTimer = null
    if (keyword.value.trim().slice(0, KEYWORD_MAX) !== queried) reload()
  }, 300)
})

/** 打开：草稿从表单当前已选的会话起算，搜索与类型筛选复位，列表回到第一页。 */
watch(() => props.open, (open) => {
  if (!open) return
  draft.value = new Set(props.selected)
  keyword.value = ''
  kind.value = ''
  rows.value = []
  reload()
})

function warnLimit() {
  ElMessage.warning(t('sub.pickerLimit', { n: FILTER_LIMITS.listItems }))
}

function toggle(username: string, ev: Event) {
  const next = new Set(draft.value)
  if (next.has(username)) next.delete(username)
  else if (next.size >= FILTER_LIMITS.listItems) {
    // 到上限了，草稿没变也就不会重绘，浏览器却已经把勾选框拨过去了：手动拨回去，别让人以为勾上了
    if (ev.target instanceof HTMLInputElement) ev.target.checked = false
    warnLimit()
    return
  } else next.add(username)
  draft.value = next
}

/** 选中当前列表里已载入的会话（搜索 / 类型筛选之后看到的这些）。 */
function selectListed() {
  const next = new Set(draft.value)
  let full = false
  for (const r of rows.value) {
    if (next.has(r.username)) continue
    if (next.size >= FILTER_LIMITS.listItems) { full = true; break }
    next.add(r.username)
  }
  draft.value = next
  if (full) warnLimit()
}

function confirm() {
  emit('confirm', [...draft.value])
  visible.value = false
}
</script>

<style lang="scss">
/* 弹窗挂在 body 下，scoped 样式够不着：固定高度时头部 / 底部不动，正文自己滚动（SDK §6.3 双类名） */
.chat-picker.el-dialog { display: flex; flex-direction: column; }
.chat-picker .el-dialog__body { flex: 1; min-height: 0; display: flex; flex-direction: column; }
</style>

<style scoped lang="scss">
/* 只有布局：颜色 / 圆角一律走 token */
.picker { flex: 1; min-height: 0; display: flex; flex-direction: column; gap: var(--space-sm, 8px); }
.picker-tools { flex: none; display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-sm, 8px); }
.picker-search { flex: 1 1 220px; min-width: 0; }
.picker-bar { flex: none; display: flex; align-items: center; gap: var(--space-xs, 4px); }
.picker-count { flex: 1; min-width: 0; font-size: 13px; color: var(--app-text-secondary); }
.picker-list { flex: 1; min-height: 120px; overflow-y: auto; display: flex; flex-direction: column;
  border: 1px solid var(--app-border-light); border-radius: var(--app-radius-md); }
.picker-list > * { flex: none; }

/* 每一行：勾选框 + 头像 + 名字 / ID + 类型；整行是 label，所以都给它 44px 以上的高度 */
.pick-row { display: flex; align-items: center; gap: var(--space-sm, 8px); min-height: 46px;
  padding: 6px var(--space-md, 12px); cursor: pointer; border-bottom: 1px solid var(--app-border-extra-light); }
.pick-row:last-of-type { border-bottom: none; }
.pick-row:hover, .pick-row.is-on { background: var(--app-bg-muted); }
.pick-box { flex: none; width: 16px; height: 16px; margin: 0; accent-color: var(--app-primary); cursor: pointer; }
.pick-main { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 1px; }
.pick-name { font-size: 14px; color: var(--app-text); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pick-id { font-family: Consolas, 'Courier New', monospace; font-size: 12px; color: var(--app-text-tertiary);
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.picker-foot { text-align: center; font-size: 12px; color: var(--app-text-tertiary); padding: var(--space-sm, 8px) 0; }
.picker-more { align-self: center; margin: var(--space-sm, 8px) 0 var(--space-md, 12px); }

@media (pointer: coarse) {
  .pick-row { min-height: 52px; }
  .pick-box { width: 20px; height: 20px; }
}
</style>
