<script setup lang="ts">
defineOptions({ name: 'FcTag' })
/**
 * FcTag — 通用标签 / chip (SDK).
 *
 * 跟 FcTagGroup 配合 (group 是容器 + 可编辑 input, FcTag 是单个原子).
 * 替代项目里 el-tag 跟自写 .tag class 混用.
 *
 * color:
 *  - primary : 品牌主色浅底 (默认)
 *  - gray    : 中性灰
 *  - success : 绿
 *  - warning : 橙
 *  - danger  : 红
 *  - brand   : 跟主题 token 联动 (品牌切换跟着变)
 *
 * size: sm (默认) / md / lg
 *
 * 用法:
 *   <FcTag>{{ t('work.tag-trending') }}</FcTag>
 *   <FcTag color="danger" :closable="true" @close="onClose">违规</FcTag>
 *   <FcTag color="brand" solid>{{ t('common.featured') }}</FcTag>
 *   <FcTag @click="pick(tag)">{{ tag.name }}</FcTag>            ← 绑了 @click 才是「可点」的标签
 *
 * 无障碍：只有可点（父组件绑了 @click）或可关闭的标签才是交互控件——写成 role="button" / 真按钮、能聚焦；
 * 其余只是带颜色的一段文字，不设角色、不进 Tab 顺序。ARIA 里没有 tag 这个角色：原先一律 role="tag" tabindex="0"，
 * 角色无效，表格里一列状态标签还成了一串多余的焦点停靠点（axe-core：aria-roles）。
 */
import { computed, getCurrentInstance } from 'vue'

type TagColor = 'primary' | 'gray' | 'success' | 'warning' | 'danger' | 'brand'

interface Props {
  /** 颜色 tone. */
  color?: TagColor
  /** 尺寸. */
  size?: 'sm' | 'md' | 'lg'
  /** 是否实底 (满色). 默认 false (浅底). */
  solid?: boolean
  /** 是否可关闭 (显示 ×). */
  closable?: boolean
  /** 是否禁用. */
  disabled?: boolean
  /** 是否选中 (业务多选时). */
  selected?: boolean
  /** 关闭钮的可访问名称. 默认 'close'. */
  closeLabel?: string
}

const props = withDefaults(defineProps<Props>(), {
  color: 'primary',
  size: 'sm',
  solid: false,
  closable: false,
  disabled: false,
  selected: false,
  closeLabel: 'close',
})

const emit = defineEmits<{
  close: []
  click: []
}>()

/** 父组件有没有绑 @click. click 声明成了事件、不落在 $attrs 里, 所以看 vnode 的 props (渲染时不会变, 取一次就够). */
const clickable = typeof getCurrentInstance()?.vnode.props?.onClick === 'function'
/** 是不是交互控件: 可点或可关闭 (没被禁用). */
const interactive = computed(() => !props.disabled && (clickable || props.closable))
/** 根节点自己当按钮: 可点, 且里面没有关闭钮 (关闭钮是个真按钮, 按钮里不能再套按钮). */
const rootIsButton = computed(() => !props.disabled && clickable && !props.closable)
/** 既可点又可关闭: 文字部分是按钮, 关闭钮是另一个按钮, 两个各自独立. */
const contentIsButton = computed(() => !props.disabled && clickable && props.closable)

const classes = computed(() => [
  `color-${props.color}`,
  `size-${props.size}`,
  {
    'is-solid': props.solid,
    'is-disabled': props.disabled,
    'is-selected': props.selected,
    'is-clickable': interactive.value,
  },
])
</script>

<template>
  <span
    class="fc-tag"
    :class="classes"
    :role="rootIsButton ? 'button' : undefined"
    :tabindex="rootIsButton ? 0 : undefined"
    @click="rootIsButton && emit('click')"
    @keydown.enter.self.prevent="rootIsButton && emit('click')"
    @keydown.space.self.prevent="rootIsButton && emit('click')"
  >
    <span
      class="fc-tag__content"
      :role="contentIsButton ? 'button' : undefined"
      :tabindex="contentIsButton ? 0 : undefined"
      @click="contentIsButton && emit('click')"
      @keydown.enter.self.prevent.stop="contentIsButton && emit('click')"
      @keydown.space.self.prevent.stop="contentIsButton && emit('click')"
    >
      <slot />
    </span>
    <button
      v-if="closable"
      type="button"
      class="fc-tag__close"
      :disabled="disabled"
      :aria-label="closeLabel"
      @click.stop="!disabled && emit('close')"
    >
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4">
        <path d="M18 6 6 18M6 6l12 12" stroke-linecap="round"/>
      </svg>
    </button>
  </span>
</template>

<style scoped lang="scss">
.fc-tag {
  --tag-color: var(--app-primary, #409eff);

  display: inline-flex;
  align-items: center;
  gap: 4px;
  border-radius: var(--app-radius-chip, 9999px);
  font-weight: 600;
  line-height: 1.2;
  letter-spacing: 0.01em;
  white-space: nowrap;
  background: color-mix(in srgb, var(--tag-color) 12%, transparent);
  color: var(--tag-color);
  transition: background 0.15s ease, color 0.15s ease, transform 0.1s ease;
  user-select: none;

  /* color tokens */
  &.color-primary { --tag-color: var(--app-primary, #409eff); }
  &.color-gray    { --tag-color: var(--app-text-tertiary, #999); }
  &.color-success { --tag-color: var(--app-color-success, #67c23a); }
  &.color-warning { --tag-color: var(--app-color-warning, #e6a23c); }
  &.color-danger  { --tag-color: var(--app-color-danger, #ff3b30); }
  &.color-brand   { --tag-color: var(--brand-primary, var(--app-primary, #409eff)); }

  /* solid variant */
  &.is-solid {
    background: var(--tag-color);
    color: var(--app-on-primary, #fff);
  }

  /* sizes */
  &.size-sm {
    padding: 2px 8px;
    font-size: 11px;
  }
  &.size-md {
    padding: 4px 12px;
    font-size: 12px;
  }
  &.size-lg {
    padding: 6px 14px;
    font-size: 13px;
  }

  /* 当按钮用的标签：键盘聚焦时要有看得见的焦点标记 */
  &[role='button']:focus-visible { outline: 2px solid var(--app-primary, #409eff); outline-offset: 2px; }

  /* interactive states */
  &.is-clickable {
    cursor: pointer;

    &:hover {
      background: color-mix(in srgb, var(--tag-color) 18%, transparent);
    }
    &.is-solid:hover {
      filter: brightness(0.95);
    }
    &:active {
      transform: scale(0.96);
    }
    &.is-selected {
      background: var(--tag-color);
      color: var(--app-on-primary, #fff);
    }
  }

  &.is-disabled {
    opacity: 0.5;
    cursor: not-allowed;
  }
}

.fc-tag__content {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.fc-tag__close {
  appearance: none;
  background: transparent;
  border: none;
  padding: 0;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 14px;
  height: 14px;
  border-radius: 50%;
  color: inherit;
  opacity: 0.6;
  transition: opacity 0.15s, background 0.15s;

  &:hover:not(:disabled) {
    opacity: 1;
    background: rgba(0, 0, 0, 0.1);
  }

  &:disabled {
    cursor: not-allowed;
  }

  svg {
    width: 10px;
    height: 10px;
    display: block;
  }
}
</style>
