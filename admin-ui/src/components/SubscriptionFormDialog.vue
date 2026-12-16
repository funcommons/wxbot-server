<template>
  <FcDialog v-model:open="visible" :title="isEdit ? t('sub.edit') : t('sub.create')"
            :width="isMobile ? undefined : '800px'" :height="isMobile ? undefined : 'min(880px, calc(100vh - 48px))'"
            :fullscreen="isMobile" dialog-class="sub-form-dialog" :close-on-click-modal="false"
            :close-on-press-escape="!saving" append-to-body>
    <div class="sub-form">
      <!-- 基本信息 -->
      <fieldset class="fs">
        <legend class="fs-title">{{ t('sub.secBasic') }}</legend>
        <el-form :model="form" v-bind="formLayout" @submit.prevent>
          <FcFormItem :label="t('sub.consumerId')" required>
            <FcSelect v-if="!isEdit" v-model="form.consumerId" :options="consumerOptions" :aria-label="t('sub.consumerId')" />
            <!-- 消费者不可换：投递行上的消费者是入队时的快照 -->
            <span v-else class="readonly">{{ consumerLabel }}</span>
          </FcFormItem>
          <!-- 新建时名称必填（接口允许无名）：防手滑——表单预选了第一个消费者，名称也能留空的话，点一下「保存」
               就建出一棵「全部消息」的订阅。编辑时留空 = 不起名 / 清掉名称，接口建的无名订阅照样能改条件 -->
          <FcFormItem :label="t('sub.name')" :required="!isEdit">
            <FcInput v-model="form.name" :maxlength="FILTER_LIMITS.nameLength"
                     :placeholder="isEdit ? t('sub.namePhEdit') : t('sub.namePh')" :aria-label="t('sub.name')" />
          </FcFormItem>
          <FcFormItem :label="t('sub.accounts')">
            <FcSelect v-model="form.accounts" multiple :options="accountOptions" :placeholder="t('sub.accountsPh')"
                      :empty-text="t('emptyState.no-result')" :aria-label="t('sub.accounts')" />
          </FcFormItem>
          <FcFormItem :label="t('sub.deliveryMode')" required>
            <FcSegmented v-model="form.deliveryMode" :options="modeOptions" :aria-label="t('sub.deliveryMode')" />
          </FcFormItem>
          <FcFormItem v-if="form.deliveryMode === 'WEBHOOK'" :label="t('sub.webhookUrl')">
            <FcInput v-model="form.webhookUrl" :placeholder="t('sub.webhookPh')" :aria-label="t('sub.webhookUrl')" />
          </FcFormItem>
        </el-form>
      </fieldset>

      <!-- 订阅条件 -->
      <fieldset class="fs">
        <legend class="fs-title">{{ t('sub.secScope') }}</legend>
        <p class="fs-hint">{{ t('sub.scopeHint') }}</p>

        <!-- 选择会话：从有会话记录 / 有消息的会话里逐个勾选 -->
        <div class="scope-row">
          <span class="scope-label">{{ t('sub.chats') }}</span>
          <div class="scope-body">
            <div class="scope-actions">
              <FcButton variant="secondary" size="sm" :icon="Plus" @click="pickerOpen = true">
                {{ form.chats.length ? t('sub.changeChats') : t('sub.pickChats') }}
              </FcButton>
              <span v-if="form.chats.length" class="scope-count">{{ t('sub.pickedCount', { n: form.chats.length }) }}</span>
            </div>
            <div v-if="form.chats.length" class="picked-wrap">
              <span v-for="u in form.chats" :key="u" class="picked">
                <FcAvatar :name="nameOf(u)" size="tiny" />
                <span class="picked-name">{{ nameOf(u) }}</span>
                <span v-if="nameOf(u) !== u" class="picked-id">{{ u }}</span>
                <FcButton variant="text" class="row-remove" :icon="Close" :aria-label="t('sub.unpick', { name: nameOf(u) })"
                          @click="removeChat(u)" />
              </span>
            </div>
            <p v-else class="fs-hint scope-empty">{{ t('sub.noChats') }}</p>
          </div>
        </div>

        <!-- 指定群聊 / 指定联系人：每行一项条件，同一行里填了的几项都要对上 -->
        <div v-for="sec in condSections" :key="sec.key" class="scope-row">
          <span class="scope-label">{{ sec.title }}</span>
          <div class="scope-body">
            <div v-if="form[sec.key].length" class="cond-head" aria-hidden="true">
              <span v-for="f in sec.fields" :key="f">{{ f }}</span>
              <FcTag color="gray">{{ sec.any }}</FcTag>
              <span />
            </div>
            <div v-for="(row, i) in form[sec.key]" :key="row.key" class="cond">
              <label v-for="(f, fi) in sec.fields" :key="f" class="cond-field">
                <span class="cond-label">{{ f }}</span>
                <FcInput v-model="row[FIELD_KEYS[fi]]" :placeholder="t('sub.phPattern')"
                         :aria-label="t('sub.condN', { field: f, n: i + 1, kind: sec.kind })" />
              </label>
              <FcTag v-if="isAnyRow(row)" color="gray">{{ sec.any }}</FcTag>
              <FcButton variant="text" class="row-remove" :icon="Close"
                        :aria-label="t('sub.removeCondN', { n: i + 1, kind: sec.kind })"
                        @click="form[sec.key].splice(i, 1)" />
            </div>
            <p v-if="!form[sec.key].length" class="fs-hint scope-empty">{{ t('sub.rowHint', { kind: sec.kind }) }}</p>
            <FcButton variant="text" size="sm" class="add-cond" :icon="Plus" @click="form[sec.key].push(newCondRow())">
              {{ sec.add }}
            </FcButton>
          </div>
        </div>

        <p class="fs-hint cond-hint">{{ t('sub.wildcardHint') }}{{ t('sub.nameMatchesRemark') }}</p>

        <!-- 命中预览：边填边看这份条件现在命中哪些会话（与服务端投递同一套判定） -->
        <div class="preview" :class="{ 'is-stale': previewState === 'loading' }" :aria-busy="previewState === 'loading'"
             role="status" aria-live="polite">
          <span v-if="previewState === 'loading' && !preview">{{ t('sub.previewLoading') }}</span>
          <template v-else-if="previewState === 'error'">
            <FcTag color="danger">{{ t('sub.previewError') }}</FcTag>
            <span class="preview-note">{{ previewError }}</span>
          </template>
          <template v-else-if="preview && !preview.scoped">
            <FcTag color="gray">{{ t('sub.previewAll') }}</FcTag>
            <span class="preview-note">{{ t('sub.previewAllCount', { n: preview.total }) }}</span>
          </template>
          <template v-else-if="preview">
            <FcTag :color="preview.total ? 'success' : 'warning'">
              {{ preview.total ? t('sub.previewHit', { n: preview.total }) : t('sub.previewNone') }}
            </FcTag>
            <details v-if="preview.list.length" class="preview-list">
              <summary>{{ t('sub.previewShow') }}</summary>
              <ul class="hit-list">
                <li v-for="c in preview.list" :key="c.username" class="hit">
                  <span class="hit-name">{{ hitName(c) }}</span>
                  <span v-if="hitName(c) !== c.username" class="hit-id">{{ c.username }}</span>
                  <FcTag color="gray">{{ matchedLabel(c.matched_by) }}</FcTag>
                </li>
              </ul>
              <span v-if="preview.truncated" class="fs-hint">{{ t('sub.previewTruncated') }}</span>
            </details>
          </template>
        </div>
      </fieldset>

      <!-- 投递设置（收起）：顺序模式与三个数值；空着 = 用服务端的缺省值（占位符写的就是它，编辑时清空也一样） -->
      <details class="more" :open="deliveryOpen">
        <summary>{{ t('sub.secDelivery') }}</summary>
        <el-form :model="form" v-bind="formLayout" class="more-body" @submit.prevent>
          <FcFormItem :label="t('sub.orderMode')">
            <FcSegmented v-model="form.orderMode" :options="orderOptions" :aria-label="t('sub.orderMode')" />
          </FcFormItem>
          <FcFormItem :label="t('sub.visibleSeconds')">
            <FcInput v-model="form.visibleSeconds" type="number" min="1" :max="FILTER_LIMITS.visibleSeconds"
                     :placeholder="String(FILTER_DEFAULTS.visibleSeconds)" :aria-label="t('sub.visibleSeconds')" />
          </FcFormItem>
          <FcFormItem :label="t('sub.maxAttempts')">
            <FcInput v-model="form.maxAttempts" type="number" min="1" :max="FILTER_LIMITS.maxAttempts"
                     :placeholder="String(FILTER_DEFAULTS.maxAttempts)" :aria-label="t('sub.maxAttempts')" />
          </FcFormItem>
          <FcFormItem :label="t('sub.backoffBase')">
            <FcInput v-model="form.backoffBase" type="number" min="1" :max="FILTER_LIMITS.backoffBase"
                     :placeholder="String(FILTER_DEFAULTS.backoffBase)" :aria-label="t('sub.backoffBase')" />
          </FcFormItem>
        </el-form>
      </details>

      <!-- 更多条件（收起） -->
      <details class="more" :open="moreOpen">
        <summary>{{ t('sub.secMore') }}</summary>
        <el-form :model="form" v-bind="formLayout" class="more-body" @submit.prevent>
          <!-- 发送者 / 类型 / 关键字等低频收窄项仍收在这里；微信号是主条件，已在上方直接可见。 -->
          <FcFormItem :label="t('sub.senders')">
            <FcSelect v-model="form.senders" multiple allow-create default-first-option :options="[]"
                      :placeholder="t('sub.sendersPh')" :empty-text="t('sub.sendersPh')" :aria-label="t('sub.senders')" />
          </FcFormItem>
          <FcFormItem :label="t('sub.typeCodes')">
            <FcSelect v-model="form.typeCodes" multiple allow-create default-first-option :options="typeOptions"
                      :placeholder="t('sub.typesPh')" :empty-text="t('sub.typesPh')" :aria-label="t('sub.typeCodes')" />
          </FcFormItem>
          <FcFormItem :label="t('sub.keyword')">
            <FcInput v-model="form.keyword" :maxlength="FILTER_LIMITS.keywordLength" :placeholder="t('sub.keywordPh')"
                     :aria-label="t('sub.keyword')" />
          </FcFormItem>
          <FcFormItem :label="t('sub.includeRevoked')">
            <FcSwitch v-model="form.includeRevoked" :aria-label="t('sub.includeRevoked')" />
          </FcFormItem>
        </el-form>
      </details>

      <details class="more">
        <summary>{{ t('sub.showJson') }}</summary>
        <pre class="json">{{ jsonText }}</pre>
      </details>
    </div>

    <template #footer>
      <div class="sub-form-foot">
        <span class="foot-hint">{{ t('sub.savedHint') }}</span>
        <FcButton :disabled="saving" @click="visible = false">{{ t('common.cancel') }}</FcButton>
        <FcButton variant="primary" :loading="saving" @click="save">{{ t('common.save') }}</FcButton>
      </div>
    </template>
  </FcDialog>

  <ChatPickerDialog v-model:open="pickerOpen" :selected="form.chats" :account="pickerAccount" @confirm="onPicked" />
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { Close, Plus } from '@element-plus/icons-vue'
import {
  FcAvatar, FcButton, FcDialog, FcFormItem, FcInput, FcSegmented, FcSelect, FcSwitch, FcTag, type SelectOption,
} from '@/components/sdk'
import ChatPickerDialog from '@/components/ChatPickerDialog.vue'
import { MessageError, errorText, requestData } from '@/api/msg'
import {
  FILTER_DEFAULTS, FILTER_LIMITS, filterFromModel, filterSignature, isAnyRow, modelFromFilter, newCondRow, parseFilter,
  validateModel,
  type FilterFormModel,
} from '@/api/subscriptionFilter'
import type { AccountVO, ChatPreview, ConsumerVO, SubscriptionPreview, SubscriptionVO } from '@/api/types'
import { useFormLayout, useResponsive } from '@/composables'
import { useChatNames } from '@/composables/useChatNames'

/**
 * 新建 / 编辑订阅（订阅页的表单弹窗）。`subscription` 为空是新建，有值是编辑——编辑时消费者不可换
 * （投递行上的消费者是入队时的快照），其余都能改：名称、条件（整份替换）、投递形式、回调地址、投递参数。
 *
 * 条件不再是手写 JSON：选择会话（逐个勾选）+ 指定群聊 / 联系人（按 ID / 名称 / 备注的通配条件，一行一项）+
 * 更多条件（账号 / 发送者 / 消息类型 / 关键字 / 撤回）。表单模型与线上 filter 的换算全在 subscriptionFilter.ts；
 * 表单里带「命中预览」：停手 400ms 就拿当前条件问一次 `subscription.preview`，与投递是同一套判定。
 * JSON 只读展示（想核对服务端到底存了什么时看一眼）。
 */
const props = defineProps<{
  open: boolean
  subscription: SubscriptionVO | null
  consumers: ConsumerVO[]
  accounts: AccountVO[]
  initialAccount?: string
}>()
const emit = defineEmits<{ 'update:open': [boolean]; saved: [] }>()

const { t } = useI18n()
const { isMobile } = useResponsive()
const formLayout = useFormLayout('160px')
const { nameOf, resolve } = useChatNames()

const visible = computed({ get: () => props.open, set: (v: boolean) => emit('update:open', v) })
const isEdit = computed(() => Boolean(props.subscription))

interface FormState extends FilterFormModel {
  consumerId: string
  name: string
  deliveryMode: 'POLL' | 'WEBHOOK'
  webhookUrl: string
  orderMode: 'PARALLEL' | 'STRICT_FIFO'
  /** 三个数值输入框的原文；空 = 用服务端的缺省值（占位符写的就是它） */
  visibleSeconds: string
  maxAttempts: string
  backoffBase: string
}

const form = ref<FormState>(newForm(null))
const saving = ref(false)
const deliveryOpen = ref(false)
const moreOpen = ref(false)
const pickerOpen = ref(false)
const pickerAccount = computed(() => form.value.accounts.length === 1 ? form.value.accounts[0] : '')

const FIELD_KEYS = ['id', 'name', 'remark'] as const

function newForm(sub: SubscriptionVO | null): FormState {
  const filter = modelFromFilter(sub?.filter)
  if (!sub && props.initialAccount) filter.accounts = [props.initialAccount]
  const text = (v: unknown): string => (v === null || v === undefined ? '' : String(v))
  return {
    ...filter,
    consumerId: sub ? sub.consumer_id : (props.consumers[0]?.id ?? ''),
    name: sub?.name ?? '',
    deliveryMode: sub?.delivery_mode === 'WEBHOOK' ? 'WEBHOOK' : 'POLL',
    webhookUrl: sub?.webhook_url ?? '',
    orderMode: sub?.order_mode === 'STRICT_FIFO' ? 'STRICT_FIFO' : 'PARALLEL',
    visibleSeconds: text(sub?.visible_seconds),
    maxAttempts: text(sub?.max_attempts),
    backoffBase: text(sub?.backoff_base_seconds),
  }
}

const modeOptions = computed<SelectOption[]>(() => [
  { label: t('sub.poll'), value: 'POLL' },
  { label: t('sub.webhook'), value: 'WEBHOOK' },
])
const orderOptions = computed<SelectOption[]>(() => [
  { label: t('sub.orderParallel'), value: 'PARALLEL' },
  { label: t('sub.orderFifo'), value: 'STRICT_FIFO' },
])
const consumerOptions = computed<SelectOption[]>(() =>
  props.consumers.map((c) => ({ label: `${c.name} · ${String(c.id).slice(0, 8)}`, value: c.id })))
const consumerLabel = computed(() => {
  const id = props.subscription?.consumer_id ?? ''
  const hit = props.consumers.find((c) => c.id === id)
  return hit ? `${hit.name}（${hit.id}）` : id
})
const accountOptions = computed<SelectOption[]>(() =>
  props.accounts.map((a) => ({ label: a.wxid || a.account, value: a.account })))

/** 消息类型的选项：常见类型码给名字，其余（表里已有的 / 自己输的）只显示码。 */
function typeLabel(code: string): string {
  switch (code) {
    case '1': return t('sub.typeText')
    case '3': return t('ph.image')
    case '34': return t('ph.voice')
    case '43': return t('ph.video')
    case '47': return t('ph.emoji')
    case '48': return t('ph.location')
    case '49': return t('ph.card')
    case '10000':
    case '10002': return t('sub.typeSystem')
    default: return ''
  }
}
const COMMON_TYPES = ['1', '3', '34', '43', '47', '48', '49', '10000', '10002']
const typeOptions = computed<SelectOption[]>(() => [...new Set([...COMMON_TYPES, ...form.value.typeCodes])]
  .map((code) => ({ label: typeLabel(code) ? `${code} · ${typeLabel(code)}` : code, value: code })))

/** 「指定群聊」「指定联系人」两段的文案：同一套行结构，字段名与叫法不同。 */
const condSections = computed(() => [
  { key: 'groups' as const, title: t('sub.groups'), kind: t('sub.kindGroup'), any: t('sub.anyGroup'), add: t('sub.addGroup'),
    fields: [t('sub.groupId'), t('sub.groupName'), t('sub.groupRemark')] },
  { key: 'contacts' as const, title: t('sub.contacts'), kind: t('sub.kindContact'), any: t('sub.anyContact'), add: t('sub.addContact'),
    fields: [t('sub.contactId'), t('sub.contactName'), t('sub.contactRemark')] },
])

// ---------------------------------------------------------------- 条件 ↔ filter / 命中预览

const currentFilter = computed(() => filterFromModel(form.value))
const jsonText = computed(() => JSON.stringify(currentFilter.value, null, 2))

const preview = ref<SubscriptionPreview | null>(null)
const previewState = ref<'idle' | 'loading' | 'ok' | 'error'>('idle')
const previewError = ref('')
let previewTimer: ReturnType<typeof setTimeout> | null = null
let previewSeq = 0
/** 最近一次发出去预览的条件（规范文本）。打开弹窗时条件整份换掉，下面那个监听会被触发一次——同一份条件已经预览过了，不再补发 */
let previewedSig = ''

async function runPreview() {
  const mine = ++previewSeq
  previewedSig = filterSignature(currentFilter.value)
  previewState.value = 'loading'
  try {
    const data = await requestData<SubscriptionPreview>('subscription.preview', { filter: currentFilter.value })
    if (mine !== previewSeq) return
    preview.value = data
    previewState.value = 'ok'
  } catch (e) {
    if (mine !== previewSeq) return
    preview.value = null
    previewState.value = 'error'
    previewError.value = e instanceof MessageError ? e.detail() : errorText(e)
  }
}

// 条件一变（规范文本变了才算）就去问一次：停手 400ms 再发，别每敲一个字发一条
watch(() => filterSignature(currentFilter.value), (sig) => {
  if (sig === previewedSig) return
  if (previewTimer) clearTimeout(previewTimer)
  previewTimer = setTimeout(() => { previewTimer = null; runPreview() }, 400)
})

const hitName = (c: ChatPreview): string => c.remark || c.name || c.username
function matchedLabel(by: string): string {
  switch (by) {
    case 'chats': return t('sub.byChats')
    case 'groups': return t('sub.byGroups')
    default: return t('sub.byContacts')
  }
}

function removeChat(u: string) {
  form.value.chats = form.value.chats.filter((x) => x !== u)
}
function onPicked(usernames: string[]) {
  form.value.chats = usernames
  resolve(usernames)
}

// ---------------------------------------------------------------- 打开 / 保存

watch(() => props.open, (open) => {
  if (!open) {
    if (previewTimer) clearTimeout(previewTimer)
    previewSeq++
    return
  }
  form.value = newForm(props.subscription)
  const f = parseFilter(props.subscription?.filter)
  // 编辑时「投递设置」摊开（让人看见现在是什么）；「更多条件」只在原本设了的时候摊开
  deliveryOpen.value = Boolean(props.subscription)
  moreOpen.value = Boolean(f.senders?.length || f.type_codes?.length || f.keyword || f.include_revoked === false)
  preview.value = null
  previewState.value = 'idle'
  resolve(form.value.chats)
  runPreview()
})
function validate(): string[] {
  const out: string[] = []
  if (!isEdit.value && !form.value.consumerId) out.push(t('sub.consumerRequired'))
  if (!isEdit.value && !form.value.name.trim()) out.push(t('sub.nameRequired'))
  const url = form.value.webhookUrl.trim()
  if (form.value.deliveryMode === 'WEBHOOK' && !url) {
    const consumer = props.consumers.find((c) => c.id === form.value.consumerId)
    if (consumer && !consumer.webhook_url) out.push(t('sub.webhookRequired'))
  }
  out.push(...validateModel(form.value, { chats: t('sub.chatWord'), cond: t('sub.condWord') })
    .map((issue) => (issue.params ? t(issue.key, issue.params) : t(issue.key))))
  return out
}

/** 数值输入框 → 整数；空 = 没给（不进请求体）。越界 / 非整数记一条问题。 */
function number(raw: string, min: number, max: number, label: string, body: Record<string, unknown>, key: string, issues: string[]) {
  const s = String(raw ?? '').trim()
  if (!s) return
  const n = Number(s)
  if (!Number.isInteger(n) || n < min || n > max) issues.push(t('sub.numberRange', { what: label, min, max }))
  else body[key] = n
}

async function save() {
  if (saving.value) return
  const issues = validate()
  if (issues.length) {
    ElMessage.warning(issues.slice(0, 2).join('；'))
    return
  }
  saving.value = true
  try {
    const body: Record<string, unknown> = {
      name: form.value.name.trim(),
      filter: currentFilter.value,
      delivery_mode: form.value.deliveryMode,
      order_mode: form.value.orderMode,
    }
    // 三个数值：填了就按填的来；留空 = 用缺省值（占位符写的就是它）。编辑时库里本来就是缺省值的就不必发
    const numbers: Array<[raw: string, def: number, max: number, label: string, key: string, stored: unknown]> = [
      [form.value.visibleSeconds, FILTER_DEFAULTS.visibleSeconds, FILTER_LIMITS.visibleSeconds, t('sub.visibleSeconds'), 'visible_seconds', props.subscription?.visible_seconds],
      [form.value.maxAttempts, FILTER_DEFAULTS.maxAttempts, FILTER_LIMITS.maxAttempts, t('sub.maxAttempts'), 'max_attempts', props.subscription?.max_attempts],
      [form.value.backoffBase, FILTER_DEFAULTS.backoffBase, FILTER_LIMITS.backoffBase, t('sub.backoffBase'), 'backoff_base_seconds', props.subscription?.backoff_base_seconds],
    ]
    for (const [raw, def, max, label, key, stored] of numbers) {
      if (String(raw ?? '').trim()) number(raw, 1, max, label, body, key, issues)
      else if (isEdit.value && Number(stored) !== def) body[key] = def
    }
    if (issues.length) {
      ElMessage.warning(issues[0])
      return
    }
    // 回调地址：WEBHOOK 时总是带（空串 = 用消费者的地址 / 清掉订阅级地址）；POLL 不碰它
    if (form.value.deliveryMode === 'WEBHOOK') body.webhook_url = form.value.webhookUrl.trim()
    if (isEdit.value) {
      await requestData('subscription.update', { subscription_id: props.subscription?.id, ...body })
      ElMessage.success(t('sub.updatedOk'))
    } else {
      const res = await requestData<{ already_exists: boolean }>('subscription.create',
        { consumer_id: form.value.consumerId, ...body })
      ElMessage.success(res.already_exists ? t('sub.alreadyExists') : t('sub.createdOk'))
    }
    visible.value = false
    emit('saved')
  } catch (e) {
    // 字段级错误带着字段名（「keyword: …」），比整条消息的文案好懂
    ElMessage.error(e instanceof MessageError ? e.detail() : errorText(e))
  } finally {
    saving.value = false
  }
}
</script>

<style lang="scss">
/* 弹窗挂在 body 下，scoped 样式够不着：固定高度时头部 / 底部不动，正文自己滚动（SDK §6.3 双类名） */
.sub-form-dialog.el-dialog { display: flex; flex-direction: column; }
.sub-form-dialog .el-dialog__body { flex: 1; min-height: 0; overflow-y: auto; }
.sub-form-dialog .el-dialog__footer { flex: none; }
</style>

<style scoped lang="scss">
/* 只有布局与字号：颜色 / 圆角一律走 token */
.sub-form { display: flex; flex-direction: column; gap: var(--space-md, 12px); }
.readonly { line-height: 32px; color: var(--app-text); word-break: break-all; }

/* 分区：基本信息 / 订阅条件是摊开的（fieldset + legend），其余是可展开的 details */
.fs { margin: 0; padding: var(--space-sm, 8px) var(--space-md, 12px) var(--space-md, 12px); min-width: 0;
  border: 1px solid var(--app-border-light); border-radius: var(--app-radius-md); }
.fs-title { padding: 0 var(--space-xs, 4px); font-size: 14px; font-weight: 600; color: var(--app-text); }
.fs-hint { margin: 0 0 var(--space-sm, 8px); font-size: 12px; line-height: 1.6; color: var(--app-text-tertiary); }

.more { border: 1px solid var(--app-border-light); border-radius: var(--app-radius-md); }
.more > summary { display: flex; align-items: center; gap: var(--space-sm, 8px); padding: var(--space-sm, 8px) var(--space-md, 12px);
  font-size: 14px; font-weight: 600; color: var(--app-text); cursor: pointer; list-style: none; }
.more > summary::-webkit-details-marker { display: none; }
.more > summary::before { content: ''; flex: none; width: 6px; height: 6px;
  border-right: 1.5px solid currentColor; border-bottom: 1.5px solid currentColor;
  transform: rotate(-45deg) translate(-1px, -1px); transition: transform 0.15s; }
.more[open] > summary::before { transform: rotate(45deg); }
.more-body { padding: var(--space-xs, 4px) var(--space-md, 12px) var(--space-md, 12px); }
.json { margin: 0; padding: var(--space-sm, 8px) var(--space-md, 12px) var(--space-md, 12px); font-size: 12px; line-height: 1.6;
  color: var(--app-text); white-space: pre-wrap; word-break: break-all; }

/* 条件区：左标签、右内容；右半边是一个容器，窄到放不下三列时自己改成上下排 */
.scope-row { display: grid; grid-template-columns: 76px minmax(0, 1fr); gap: var(--space-xs, 4px) var(--space-sm, 8px);
  margin-top: var(--space-sm, 8px); }
.scope-label { padding-top: 7px; font-size: 13px; font-weight: 500; color: var(--app-text-secondary); }
.scope-body { min-width: 0; container-type: inline-size; }
.scope-actions { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-sm, 8px); }
.scope-count { font-size: 12px; color: var(--app-text-tertiary); }
.scope-empty { margin: var(--space-xs, 4px) 0 0; }

/* 已选会话：一枚一个，多了在框里滚动 */
.picked-wrap { display: flex; flex-wrap: wrap; gap: var(--space-xs, 4px); margin-top: var(--space-xs, 4px);
  max-height: 136px; overflow-y: auto; }
.picked { display: inline-flex; align-items: center; gap: 6px; max-width: 100%; min-height: 36px; box-sizing: border-box;
  padding: 2px 0 2px 6px; border: 1px solid var(--app-border-light); border-radius: var(--app-radius-full); }
.picked-name { font-size: 13px; color: var(--app-text); }
.picked-id { font-family: Consolas, 'Courier New', monospace; font-size: 12px; color: var(--app-text-tertiary);
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.picked .row-remove.el-button { flex: none; width: 28px; height: 28px; padding: 0; border-radius: 50%; }

/* 条件行：表头一行（列名），下面每行一项条件 = 三个输入框 +「任意」标记 + 删除钮 */
.cond-head, .cond { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1.25fr) minmax(0, 1fr) auto auto;
  column-gap: var(--space-sm, 8px); align-items: end; }
.cond-head { padding-bottom: var(--space-xs, 4px); }
.cond-head > span { font-size: 12px; color: var(--app-text-tertiary); padding-bottom: 2px; }
.cond-head .fc-tag { visibility: hidden; }      /* 占位：让「任意」那一列与下面的行对齐 */
.cond { margin-bottom: var(--space-xs, 4px); }
.cond-field { display: block; min-width: 0; }
/* 宽的时候列名在表头：每一格里自己的标签只给读屏软件 */
.cond-label { position: absolute; width: 1px; height: 1px; margin: -1px; padding: 0; overflow: hidden;
  clip-path: inset(50%); white-space: nowrap; color: var(--app-text); }
.cond > .fc-tag { margin-bottom: 5px; }
.row-remove.el-button { flex: none; padding: 0; }
.add-cond.el-button { margin-top: 0; }

.cond-hint { margin-top: var(--space-sm, 8px); margin-bottom: 0; }

/* 命中预览 */
.preview { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-xs, 4px) var(--space-sm, 8px);
  min-height: 36px; margin-top: var(--space-md, 12px); padding: var(--space-sm, 8px) var(--space-md, 12px); box-sizing: border-box;
  border: 1px solid var(--app-border-light); border-radius: var(--app-radius-md);
  font-size: 13px; color: var(--app-text-secondary); transition: opacity 0.15s; }
.preview.is-stale { opacity: 0.6; }               /* 正在按新条件重查：先留着上一份结果 */
.preview-note { color: var(--app-text); }
.preview-list { flex-basis: 100%; }
.preview-list > summary { cursor: pointer; color: var(--app-primary-text); }
.hit-list { margin: var(--space-xs, 4px) 0 0; padding: 0; list-style: none; display: flex; flex-direction: column;
  gap: var(--space-xs, 4px); }
.hit { display: flex; align-items: center; gap: var(--space-sm, 8px); min-width: 0; font-size: 13px; }
.hit-name { color: var(--app-text); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.hit-id { flex: 1; min-width: 0; font-family: Consolas, 'Courier New', monospace; font-size: 12px; color: var(--app-text-tertiary);
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.sub-form-foot { display: flex; align-items: center; gap: var(--space-sm, 8px); }
.foot-hint { flex: 1; min-width: 0; font-size: 12px; color: var(--app-text-tertiary); }

/* 手机（弹窗全屏）：左标签列省下来，标签放到内容上面。左标签自己不是容器的后代，@container 管不到它，
   所以这一条走视口断点 */
@media (max-width: 767px) {
  .scope-row { grid-template-columns: minmax(0, 1fr); }
  .scope-label { padding-top: 0; }
}
/* 右半边放不下三列（手机全屏、窄窗口）：上下排，每一格把自己的标签亮出来 */
@container (max-width: 560px) {
  .cond-head { display: none; }
  .cond { grid-template-columns: auto 1fr; row-gap: var(--space-xs, 4px); }
  .cond-field { grid-column: 1 / -1; }
  .cond-label { position: static; width: auto; height: auto; margin: 0 0 2px; overflow: visible; clip-path: none;
    font-size: 12px; color: var(--app-text-tertiary); }
  .cond > .fc-tag { grid-column: 1; align-self: center; margin-bottom: 0; }
  .cond > .row-remove { grid-column: 2; justify-self: end; align-self: center; }
}
</style>
