<template>
  <FcSelect v-model="selected" class="account-filter-select" :options="options" :loading="loading" :style="{ width }"
            :aria-label="t('tok.accountScope')" :placeholder="t('tok.allAccounts')" @change="changed" />
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import { FcSelect, type SelectOption } from '@/components/sdk'
import { errorText } from '@/api/msg'
import { listAllAccounts } from '@/api/accounts'
import type { AccountVO } from '@/api/types'

/** 各业务页共用的微信号筛选。父级 model '' = 全部；组件内部用哨兵避免 EP 把空串当占位符。 */
const props = withDefaults(defineProps<{ modelValue?: string; width?: string }>(), {
  modelValue: '', width: '220px',
})
const emit = defineEmits<{
  'update:modelValue': [value: string]
  change: [value: string]
  loaded: [accounts: AccountVO[]]
}>()
const ALL = '__all__'
const { t } = useI18n()
const accounts = ref<AccountVO[]>([])
const loading = ref(false)
let seq = 0
let timer: ReturnType<typeof setInterval> | null = null

const selected = computed({
  get: () => props.modelValue || ALL,
  set: (value: string) => emit('update:modelValue', value === ALL ? '' : value),
})
const options = computed<SelectOption[]>(() => [
  { label: t('tok.allAccounts'), value: ALL },
  ...accounts.value.map((a) => ({
    value: a.account,
    label: `${a.wxid || a.account} · ${a.presence === 'NEVER' ? t('tok.never') : a.online ? t('tok.online') : t('tok.offline')}`,
  })),
])

function changed(value: string) {
  emit('change', value === ALL ? '' : value)
}

async function loadAccounts(silent = false) {
  const mine = ++seq
  if (!silent) loading.value = true
  try {
    const list = await listAllAccounts()
    if (mine !== seq) return
    accounts.value = list
    // 父页的来源账号 → wxid 映射也必须跟着刷新，不能只更新下拉里的在线文字。
    emit('loaded', accounts.value)
  } catch (e) {
    if (!silent && mine === seq) ElMessage.error(errorText(e))
  } finally {
    if (mine === seq) loading.value = false
  }
}

onMounted(() => {
  loadAccounts()
  // 长期停留的任务 / 消息页也不能一直显示挂载时的在线快照。
  timer = setInterval(() => loadAccounts(true), 15000)
})
onUnmounted(() => {
  seq++
  if (timer) clearInterval(timer)
})
</script>
