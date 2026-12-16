<script setup lang="ts">
defineOptions({ name: 'FcSegmented' })
/**
 * FcSegmented — 分段控件 (单选胶囊, SDK).
 *
 * 跟 FilterBar/FilterButton 区别:
 *  - FilterBar = 多选筛选标签 (语义: 标签云)
 *  - FcSegmented = 单选必选切换 (语义: 模式/视图/Tab 切换)
 *
 * 视觉: 紧凑相邻胶囊, 选中态实底色 + 阴影, 选中态有平滑滑动指示器 (可选).
 *
 * 用法 A (对象数组, 推荐):
 *   <FcSegmented
 *     v-model="mode"
 *     :options="[
 *       { label: '列表', value: 'list', icon: 'ri-list-check' },
 *       { label: '网格', value: 'grid', icon: 'ri-grid-line' },
 *     ]"
 *   />
 *
 * 用法 B (slot, 完全自定义):
 *   <FcSegmented v-model="mode">
 *     <FcSegmentedOption value="list">列表</FcSegmentedOption>
 *     <FcSegmentedOption value="grid">网格</FcSegmentedOption>
 *   </FcSegmented>
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'

interface SegOption {
  value: string | number
  label?: string
  /** remixicon class, 如 'ri-list-check' */
  icon?: string
  disabled?: boolean
}

interface Props {
  /** v-model */
  modelValue?: string | number
  /** 选项数组. 跟 slot 二选一. */
  options?: SegOption[]
  /** 尺寸. */
  size?: 'sm' | 'md' | 'lg'
  /** 是否全宽 (justify-content: stretch, 每个等宽). 默认 false. */
  block?: boolean
  /** 是否禁用整组. */
  disabled?: boolean
}

const props = withDefaults(defineProps<Props>(), {
  modelValue: '',
  options: () => [],
  size: 'md',
  block: false,
  disabled: false,
})

const emit = defineEmits<{
  'update:modelValue': [value: string | number]
  change: [value: string | number]
}>()

function pick(v: string | number, optDisabled?: boolean) {
  if (props.disabled || optDisabled) return
  if (v === props.modelValue) return
  emit('update:modelValue', v)
  emit('change', v)
}

const sizeClass = computed(() => `size-${props.size}`)

const rootEl = ref<HTMLElement | null>(null)

/**
 * [本项目补丁] 键盘：radiogroup 的标准按键。只有选中项在 Tab 序列里（游走 tabindex），
 * 不接方向键的话键盘用户根本换不了选项。← ↑ → ↓ 循环移动，Home / End 跳到两头；移动即选中。
 */
function onKey(e: KeyboardEvent) {
  const step = e.key === 'ArrowRight' || e.key === 'ArrowDown' ? 1
    : e.key === 'ArrowLeft' || e.key === 'ArrowUp' ? -1 : 0
  if (!step && e.key !== 'Home' && e.key !== 'End') return
  const items = [...(rootEl.value?.querySelectorAll<HTMLButtonElement>('[role="radio"]') ?? [])]
    .filter((b) => !b.disabled)
  if (!items.length) return
  e.preventDefault()
  const at = items.indexOf(document.activeElement as HTMLButtonElement)
  const next = e.key === 'Home' ? items[0]
    : e.key === 'End' ? items[items.length - 1]
      : items[(at + step + items.length) % items.length]
  if (!next || next === document.activeElement) return
  next.click()
  nextTick(() => rootEl.value?.querySelector<HTMLButtonElement>('[role="radio"][aria-checked="true"]')?.focus())
}

/**
 * [本项目补丁] 选项多到放不下（任务页 7 种状态、手机上）时整条可以横向滑动，而不是挤成一团叠在一起。
 * 选中项要露出来：切换（点击、键盘、外面改了 v-model）之后和尺寸变化之后，把它滚进可视范围。
 * 只改自己的 scrollLeft，不用 scrollIntoView——那个会连页面一起滚。
 */
function revealActive() {
  const root = rootEl.value
  const active = root?.querySelector<HTMLElement>('[role="radio"][aria-checked="true"]')
  if (!root || !active || root.scrollWidth <= root.clientWidth) return
  const left = active.offsetLeft
  const right = left + active.offsetWidth
  if (left < root.scrollLeft) root.scrollLeft = Math.max(0, left - 2)
  else if (right > root.scrollLeft + root.clientWidth) root.scrollLeft = right - root.clientWidth + 2
}

let sizeObserver: ResizeObserver | null = null
onMounted(() => {
  nextTick(revealActive)
  if (typeof ResizeObserver !== 'undefined' && rootEl.value) {
    sizeObserver = new ResizeObserver(revealActive)
    sizeObserver.observe(rootEl.value)
  }
})
onBeforeUnmount(() => sizeObserver?.disconnect())
watch(() => [props.modelValue, props.options], () => nextTick(revealActive))
</script>

<template>
  <div
    ref="rootEl"
    class="fc-segmented"
    :class="[sizeClass, { 'is-block': block, 'is-disabled': disabled }]"
    role="radiogroup"
    @keydown="onKey"
  >
    <template v-if="options.length">
      <button
        v-for="opt in options"
        :key="opt.value"
        type="button"
        class="fc-segmented__item"
        :class="{
          'is-active': modelValue === opt.value,
          'is-disabled': opt.disabled || disabled,
        }"
        role="radio"
        :aria-checked="modelValue === opt.value"
        :tabindex="modelValue === opt.value ? 0 : -1"
        :disabled="opt.disabled || disabled"
        @click="pick(opt.value, opt.disabled)"
      >
        <i v-if="opt.icon" :class="opt.icon" />
        <span v-if="opt.label">{{ opt.label }}</span>
      </button>
    </template>
    <template v-else>
      <slot />
    </template>
  </div>
</template>

<style scoped lang="scss">
.fc-segmented {
  position: relative;        // 选中项的 offsetLeft 以它为准（revealActive）
  display: inline-flex;
  align-items: center;
  gap: 2px;
  /* 选项放不下时整条横向滑动（不留滚动条）；放得下时看不出任何变化 */
  max-width: 100%;
  min-width: 0;
  overflow-x: auto;
  overflow-y: hidden;
  scrollbar-width: none;
  padding: 2px;

  &::-webkit-scrollbar { display: none; }
  background: var(--app-bg-muted, #f5f5f5);
  border-radius: var(--app-radius-md, 10px);
  border: 1px solid var(--app-border-extra-light, transparent);

  &.is-block {
    display: flex;
    width: 100%;

    .fc-segmented__item {
      flex: 1 0 auto;
    }
  }

  &.is-disabled {
    opacity: 0.5;
    pointer-events: none;
  }
}

.fc-segmented__item {
  appearance: none;
  border: none;
  background: transparent;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
  font-weight: 500;
  color: var(--app-text-secondary);
  border-radius: calc(var(--app-radius-md, 10px) - 2px);
  transition: background 0.15s ease, color 0.15s ease, box-shadow 0.15s ease;
  white-space: nowrap;
  flex: 0 0 auto;

  &:hover:not(.is-disabled):not(.is-active) {
    color: var(--app-text);
  }

  &.is-active {
    background: var(--app-bg-card, #fff);
    color: var(--app-primary, #409eff);
    box-shadow: var(--app-shadow-md, 0 1px 3px rgba(0, 0, 0, 0.08));
  }

  &.is-disabled {
    cursor: not-allowed;
  }

  i {
    font-size: inherit;
  }
}

/* 尺寸 */
.size-sm .fc-segmented__item {
  padding: 4px 10px;
  font-size: 12px;
  min-height: 24px;
}
.size-md .fc-segmented__item {
  padding: 6px 14px;
  font-size: 13px;
  min-height: 30px;
}
.size-lg .fc-segmented__item {
  padding: 8px 18px;
  font-size: 14px;
  min-height: 36px;
}
</style>
