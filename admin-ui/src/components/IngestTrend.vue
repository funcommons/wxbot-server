<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { FcButton, FcEmpty, FcSection, FcSegmented, FcSkeleton, FcTable } from '@/components/sdk'
import type { DailyIngestDay } from '@/api/types'

defineOptions({ name: 'IngestTrend' })

/**
 * 入库趋势（概览页）：近 N 天每天的入库量，堆叠柱状图，可切成表格视图。
 *
 * - 一根柱 = 一天收到的新增（主色）+ 重复合并（主色的浅一档）；纵轴刻度取「好读」的整数（1 / 2 / 5 × 10ⁿ）；
 * - 悬停 / 键盘聚焦某一天：高亮那一列并给出当天的明细——宽屏是贴着这一列的浮层，窄屏（触屏）放在图表下面
 *   （浮层会盖住大半个图表）。图表整体是 role="img"，自带一段摘要作可访问名称，左右方向键逐日读数（读屏走 aria-live），
 *   要逐行看就切到表格视图——图表里的每个数在表格里都有；
 * - 触屏：点某一天 = 选中那一天（没有悬停可用），点别处取消；
 * - 两档颜色是品牌主色的同色阶（浅色配色下第二档是主色调 30% 白，暗色配色下两档都调白提亮），
 *   逐品牌用色阶校验器核过（相邻明度差 ≥ 0.06、浅的一档离底色 ≥ 2:1）。
 *
 * 三种样子：取数中（还没有数据）是骨架屏；没取到（error 有值）是「取不到」的说明 + 重试；有数据才是图表 / 表格。
 * 取数和重试都由父组件做，这里只发 retry。
 */
interface Props {
  /** statistic.daily 的 list：升序、恰好 N 天、最后一天是今天；没上报批次的日子各项为 0。 */
  rows: DailyIngestDay[]
  /** 取数中：还没有数据可画时出骨架屏；之后重新取数时原位淡化，不闪骨架屏。 */
  loading?: boolean
  /** 这一块没取到数据的原因（非空 = 显示「取不到」+ 重试，优先于 rows）。 */
  error?: string
}
const props = withDefaults(defineProps<Props>(), { loading: false, error: '' })
const emit = defineEmits<{ retry: [] }>()

const { t, locale } = useI18n()

interface Day {
  day: string
  batches: number
  failed: number
  /** 收到的合法消息数 = 新增 + 重复合并。 */
  messages: number
  inserted: number
  merged: number
}
const num = (v: unknown) => Math.max(0, Number(v) || 0)
const days = computed<Day[]>(() => (props.rows ?? []).map((r) => {
  const messages = num(r.messages)
  const inserted = Math.min(messages, num(r.inserted))
  return { day: String(r.day), batches: num(r.batches), failed: num(r.failed), messages, inserted, merged: messages - inserted }
}))
const last = computed(() => days.value.length - 1)

// ------------------------------------------------------------------ 格式化（跟着界面语言走）
const nf = computed(() => new Intl.NumberFormat(locale.value))
const nfCompact = computed(() => new Intl.NumberFormat(locale.value, { notation: 'compact', maximumFractionDigits: 1 }))
const nfAvg = computed(() => new Intl.NumberFormat(locale.value, { maximumFractionDigits: 1 }))
const weekdayFmt = computed(() => new Intl.DateTimeFormat(locale.value, { weekday: 'short', timeZone: 'UTC' }))
const fmt = (n: number) => nf.value.format(n)
const zh = computed(() => locale.value.startsWith('zh'))
/** 日期轴上的写法：中文 月-日（11-27），英文 月/日（11/27）。 */
function dayLabel(day: string) {
  const [, m, d] = day.split('-')
  return zh.value ? `${m}-${d}` : `${Number(m)}/${Number(d)}`
}
function weekdayLabel(day: string) {
  return weekdayFmt.value.format(new Date(`${day}T00:00:00Z`))
}
function dateLabel(day: string, isToday: boolean) {
  return `${dayLabel(day)} · ${weekdayLabel(day)}${isToday ? ` · ${t('dash.trend.today')}` : ''}`
}
/** 纵轴刻度：一万以内写全（带千分位），往上用紧凑写法（1.2万 / 12K）。 */
function tickLabel(v: number) {
  return v >= 10000 ? nfCompact.value.format(v) : nf.value.format(v)
}

// ------------------------------------------------------------------ 汇总
const total = computed(() => days.value.reduce((n, r) => n + r.inserted, 0))
const isEmpty = computed(() => days.value.length > 0 && days.value.every((r) => r.messages === 0))
/** 单日收得最多的那一天（并列取最近的）；一天都没有 = -1。 */
const peakIndex = computed(() => {
  let best = -1
  days.value.forEach((r, i) => {
    if (r.messages > 0 && (best < 0 || r.messages >= days.value[best].messages)) best = i
  })
  return best
})
const avg = computed(() => nfAvg.value.format(total.value / Math.max(1, days.value.length)))
const peakText = computed(() => (peakIndex.value < 0 ? ''
  : t('dash.trend.peak', { n: fmt(days.value[peakIndex.value].messages), day: dayLabel(days.value[peakIndex.value].day) })))
const headline = computed(() => t('dash.trend.summary', { n: days.value.length, total: fmt(total.value), avg: avg.value }))
/** 图表的可访问名称：一段摘要 + 怎么用键盘看。 */
const chartLabel = computed(() => [
  t('dash.trend.range', { n: days.value.length }),
  t('dash.trend.chartLabel', { total: fmt(total.value), avg: avg.value, peak: peakText.value }),
  t('dash.trend.chartHint'),
].join(''))

// ------------------------------------------------------------------ 纵轴刻度
/** 步长取 1 / 2 / 2.5 / 5 × 10ⁿ 里第一个不小于「峰值 ÷ 4」的，顶端取整到步长的整数倍（计数都是整数，步长不小于 1）。 */
function niceScale(max: number) {
  if (max <= 0) return { max: 1, step: 1 }
  const raw = Math.max(1, max / 4)
  const pow = 10 ** Math.floor(Math.log10(raw))
  const step = (pow >= 10 ? [1, 2, 2.5, 5, 10] : [1, 2, 5, 10]).map((m) => m * pow).find((s) => s >= raw) ?? 10 * pow
  return { max: Math.ceil(max / step - 1e-9) * step, step }
}
const scale = computed(() => niceScale(Math.max(0, ...days.value.map((r) => r.messages))))
const ticks = computed(() => {
  if (isEmpty.value) return [0]
  const out: number[] = []
  for (let v = 0; v <= scale.value.max + 1e-9; v += scale.value.step) out.push(Number(v.toFixed(6)))
  return out
})
const pct = (v: number) => `${((v / scale.value.max) * 100).toFixed(4)}%`

// ------------------------------------------------------------------ 交互：悬停 / 键盘 / 触屏
const view = ref<'chart' | 'table'>('chart')
const viewOptions = computed(() => [
  { label: t('dash.trend.chart'), value: 'chart' },
  { label: t('dash.trend.table'), value: 'table' },
])
/** hover：指针指着的那一天；kbd：键盘聚焦后用方向键走到的那一天（触屏点是哪一天也记在这里）。 */
const hover = ref(-1)
const kbd = ref(-1)
const active = computed(() => (hover.value >= 0 ? hover.value : kbd.value))
const activeRow = computed(() => (active.value >= 0 ? days.value[active.value] : null))
const activeDate = computed(() => (activeRow.value ? dateLabel(activeRow.value.day, active.value === last.value) : ''))
/** 当天的明细：新入库 / 重复合并 / 批次（有失败批次的跟在后面）。浮层和窄屏的明细条共用这一份。 */
const tipRows = computed(() => {
  const row = activeRow.value
  if (!row) return []
  return [
    { key: 'tip-key--a', value: fmt(row.inserted), label: t('dash.trend.inserted'), failed: '' },
    { key: 'tip-key--b', value: fmt(row.merged), label: t('dash.trend.merged'), failed: '' },
    { key: '', value: fmt(row.batches), label: t('dash.trend.batches'),
      failed: row.failed ? t('dash.trend.failed', { n: fmt(row.failed) }) : '' },
  ]
})

function onFocus() {
  if (kbd.value < 0) kbd.value = last.value
}
function onKey(e: KeyboardEvent) {
  const n = days.value.length
  if (!n) return
  let next = kbd.value < 0 ? n - 1 : kbd.value
  if (e.key === 'ArrowLeft' || e.key === 'ArrowUp') next--
  else if (e.key === 'ArrowRight' || e.key === 'ArrowDown') next++
  else if (e.key === 'Home') next = 0
  else if (e.key === 'End') next = n - 1
  else return
  e.preventDefault()
  kbd.value = Math.min(n - 1, Math.max(0, next))
}
function onTap(e: PointerEvent, i: number) {
  if (e.pointerType === 'touch') kbd.value = i
}
/** 读屏用的逐日读数：只跟键盘走（指针划过不该让读屏一直播）。 */
const kbdText = computed(() => {
  const row = kbd.value >= 0 ? days.value[kbd.value] : null
  return row ? t('dash.trend.dayReadout', {
    date: dateLabel(row.day, kbd.value === last.value), inserted: fmt(row.inserted), merged: fmt(row.merged),
    batches: fmt(row.batches), failed: fmt(row.failed),
  }) : ''
})

// ------------------------------------------------------------------ 浮层的位置：贴着当前这一列的外侧，不出图表边界
const TIP_W = 184            // 与样式里 .trend-tip 的宽度一致
const TIP_GAP = 12
const plotEl = ref<HTMLElement | null>(null)
const plotWidth = ref(0)
let observer: ResizeObserver | null = null
function observe(el: HTMLElement | null) {
  observer?.disconnect()
  if (el && observer) observer.observe(el)
}
onMounted(() => {
  observer = new ResizeObserver((entries) => { plotWidth.value = entries[0]?.contentRect.width ?? 0 })
  observe(plotEl.value)
})
watch(plotEl, observe)
onBeforeUnmount(() => {
  observer?.disconnect()
  observer = null
})
const tipLeft = computed(() => {
  const n = days.value.length
  if (active.value < 0 || !n || !plotWidth.value) return 0
  const center = ((active.value + 0.5) / n) * plotWidth.value
  const right = center + TIP_GAP
  if (right + TIP_W <= plotWidth.value) return Math.round(right)
  return Math.round(Math.max(0, Math.min(center - TIP_GAP - TIP_W, plotWidth.value - TIP_W)))
})

/** 柱顶直接标数的两根：单日最多的那一天，和今天。其余的数在明细和表格里。 */
function hasCap(i: number) {
  return i === peakIndex.value || (i === last.value && days.value[i].messages > 0)
}

const tableRows = computed(() => days.value.slice().reverse().map((r) => ({ ...r })))
const today = computed(() => days.value[last.value]?.day)
</script>

<template>
  <FcSection class="ingest-trend">
    <div class="trend-body">
      <div class="trend-head">
        <div>
          <div class="trend-title">{{ t('dash.trend.title') }}</div>
          <div v-if="days.length" class="trend-sub">{{ headline }}</div>
        </div>
        <!-- 图例和视图切换是给图用的：还没有图（取数中 / 没取到）时不显示 -->
        <div v-if="days.length" class="trend-tools">
          <div class="trend-legend">
            <span class="trend-key"><i class="trend-sw trend-sw--a" aria-hidden="true" />{{ t('dash.trend.inserted') }}</span>
            <span class="trend-key"><i class="trend-sw trend-sw--b" aria-hidden="true" />{{ t('dash.trend.merged') }}</span>
          </div>
          <FcSegmented v-model="view" :options="viewOptions" size="sm" :aria-label="t('dash.trend.viewToggle')" />
        </div>
      </div>

      <!-- 没取到数据：说明原因 + 重试（重试期间这一块留在原处，按钮转圈，不闪骨架屏） -->
      <div v-if="error" class="trend-failed">
        <FcEmpty type="error" :title="t('dash.trend.unavailable')" :description="error">
          <template #action>
            <FcButton variant="secondary" size="sm" :loading="loading" @click="emit('retry')">{{ t('common.retry') }}</FcButton>
          </template>
        </FcEmpty>
      </div>

      <FcSkeleton v-else-if="!days.length" variant="rect" width="100%" height="216px" class="trend-placeholder" />

      <div v-else-if="view === 'chart'" class="trend-frame" :class="{ 'is-loading': loading }">
        <div class="trend-canvas">
          <div class="trend-yaxis" aria-hidden="true">
            <span class="trend-yghost">{{ tickLabel(scale.max) }}</span>
            <template v-if="!isEmpty">
              <span v-for="v in ticks" :key="v" class="trend-tick" :style="{ bottom: pct(v) }">{{ tickLabel(v) }}</span>
            </template>
          </div>
          <div
            ref="plotEl"
            class="trend-plot"
            role="img"
            tabindex="0"
            :aria-label="chartLabel"
            @pointerleave="hover = -1"
            @focus="onFocus"
            @blur="kbd = -1"
            @keydown="onKey"
          >
            <i
              v-for="v in ticks"
              :key="v"
              class="trend-gridline"
              :class="{ 'is-baseline': v === 0 }"
              :style="{ bottom: pct(v) }"
              aria-hidden="true"
            />
            <div
              v-for="(row, i) in days"
              :key="row.day"
              class="trend-col"
              :class="{ 'is-active': active === i }"
              @pointerenter="hover = i"
              @pointerdown="onTap($event, i)"
            >
              <div class="trend-bar" aria-hidden="true">
                <i v-if="row.merged" class="trend-seg trend-seg--b is-cap" :style="{ height: pct(row.merged) }" />
                <i v-if="row.inserted" class="trend-seg trend-seg--a" :class="{ 'is-cap': !row.merged }" :style="{ height: pct(row.inserted) }" />
              </div>
              <span v-if="hasCap(i)" class="trend-cap" :style="{ bottom: `calc(${pct(row.messages)} + 4px)` }">
                {{ fmt(row.messages) }}
              </span>
            </div>
            <div v-if="isEmpty" class="trend-empty">{{ t('dash.trend.empty') }}</div>
            <!-- 宽屏：明细浮在图表里，贴着当前这一列的外侧 -->
            <div v-if="activeRow" class="trend-tip" :style="{ left: `${tipLeft}px` }" aria-hidden="true">
              <div class="tip-date">{{ activeDate }}</div>
              <div v-for="item in tipRows" :key="item.label" class="tip-row">
                <b>{{ item.value }}</b><i class="tip-key" :class="item.key" /><span class="tip-name">{{ item.label }}
                  <em v-if="item.failed" class="tip-failed">{{ item.failed }}</em>
                </span>
              </div>
            </div>
          </div>
          <div class="trend-xaxis" aria-hidden="true">
            <span
              v-for="(row, i) in days"
              :key="row.day"
              class="trend-xlabel"
              :class="{ 'is-first': i === 0, 'is-last': i === last }"
            >{{ dayLabel(row.day) }}</span>
          </div>
        </div>
        <!-- 窄屏（触屏）：浮层会盖住大半个图表，明细改放在图表下面 -->
        <div v-if="activeRow" class="trend-readout" aria-hidden="true">
          <div class="readout-date">{{ activeDate }}</div>
          <div v-for="item in tipRows" :key="item.label" class="readout-item">
            <b>{{ item.value }}</b><i class="tip-key" :class="item.key" /><span class="tip-name">{{ item.label }}
              <em v-if="item.failed" class="tip-failed">{{ item.failed }}</em>
            </span>
          </div>
        </div>
        <span class="sr-only" aria-live="polite">{{ kbdText }}</span>
      </div>

      <div v-else class="trend-table" :class="{ 'is-loading': loading }">
        <FcTable :data="tableRows" row-key="day" stripe size="small">
          <el-table-column :label="t('dash.trend.day')" min-width="150">
            <template #default="{ row }">{{ dateLabel(row.day, row.day === today) }}</template>
          </el-table-column>
          <el-table-column :label="t('dash.trend.inserted')" width="110" align="right" class-name="num">
            <template #default="{ row }">{{ fmt(row.inserted) }}</template>
          </el-table-column>
          <el-table-column :label="t('dash.trend.merged')" width="110" align="right" class-name="num">
            <template #default="{ row }">{{ fmt(row.merged) }}</template>
          </el-table-column>
          <el-table-column :label="t('dash.trend.received')" width="110" align="right" class-name="num">
            <template #default="{ row }">{{ fmt(row.messages) }}</template>
          </el-table-column>
          <el-table-column :label="t('dash.trend.batches')" width="100" align="right" class-name="num">
            <template #default="{ row }">{{ fmt(row.batches) }}</template>
          </el-table-column>
          <el-table-column :label="t('dash.trend.failedBatches')" width="110" align="right" class-name="num">
            <template #default="{ row }">{{ fmt(row.failed) }}</template>
          </el-table-column>
        </FcTable>
      </div>
    </div>
  </FcSection>
</template>

<style lang="scss">
/* 图色令牌（不 scoped：暗色配色下要换档，选择器要够得着 html）。两档同色阶 = 品牌主色 / 主色调白：
   浅色配色下第二档是主色调 30% 白（再浅就离底色不到 2:1）；暗色配色下主色本身离深底只有 3:1 上下，两档都调白提亮。 */
.ingest-trend {
  --trend-a: var(--app-primary);
  --trend-b: color-mix(in srgb, var(--app-primary) 70%, white);
  --trend-hover: color-mix(in srgb, var(--app-primary) 8%, transparent);
}
html[data-theme='dark'] .ingest-trend,
html[data-theme='orange-black'] .ingest-trend {
  --trend-a: color-mix(in srgb, var(--app-primary) 80%, white);
  --trend-b: color-mix(in srgb, var(--app-primary) 55%, white);
}
</style>

<style scoped lang="scss">
/* 卡片内容是查询容器：下面的宽窄两档按它自己的宽度走（不是按窗口） */
.trend-body { container-type: inline-size; }

/* ---- 头部：标题 + 一行汇总，右侧图例 + 视图切换 ---- */
.trend-head { display: flex; flex-wrap: wrap; align-items: flex-start; gap: 8px 16px; }
.trend-title { font-size: 14px; font-weight: 600; color: var(--app-text); }
.trend-sub { margin-top: 2px; font-size: 12px; color: var(--app-text-secondary); }
.trend-tools { display: flex; align-items: center; gap: 16px; margin-left: auto; }
.trend-legend { display: flex; align-items: center; gap: 12px; }
.trend-key {
  display: inline-flex; align-items: center; gap: 6px;
  font-size: 12px; color: var(--app-text-secondary); white-space: nowrap;
}
.trend-sw { width: 10px; height: 10px; border-radius: 2px; }
.trend-sw--a { background: var(--trend-a); }
.trend-sw--b { background: var(--trend-b); }
.trend-placeholder { margin-top: 20px; }
.trend-failed { margin-top: 4px; }

/* ---- 图表：纵轴刻度列 + 画图区，下面一行日期轴。高度随内容长（画图区 + 日期轴都在卡片里，不出内滚动） ---- */
.trend-frame { margin-top: 20px; transition: opacity 0.15s ease; }
.trend-canvas {
  --plot-h: 168px;
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  grid-template-rows: var(--plot-h) auto;
}
.trend-yaxis { position: relative; grid-column: 1; grid-row: 1; text-align: right; }
.trend-yghost,
.trend-tick,
.trend-xlabel {
  font-size: 11px;
  line-height: 16px;
  color: var(--app-text-tertiary);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}
.trend-yghost { visibility: hidden; padding-right: 8px; }   /* 不显示，只用来撑出纵轴这一列的宽度 */
.trend-tick { position: absolute; right: 8px; transform: translateY(50%); }
.trend-plot {
  position: relative;
  grid-column: 2;
  grid-row: 1;
  display: flex;
  border-radius: 4px;
  outline: none;
}
.trend-plot:focus { outline: 2px solid var(--app-primary-text); outline-offset: 2px; }
.trend-gridline { position: absolute; left: 0; right: 0; height: 1px; background: var(--app-border-light); }
.trend-gridline.is-baseline { background: color-mix(in srgb, var(--app-text) 30%, transparent); }
.trend-col {
  position: relative;
  flex: 1 1 0;
  min-width: 0;
  display: flex;
  align-items: flex-end;
  justify-content: center;
}
/* 当前这一列：底色带 + 柱子提亮一点，看得出图表在回应 */
.trend-col.is-active::before {
  content: '';
  position: absolute;
  inset: 0;
  border-radius: 4px;
  background: var(--trend-hover);
}
.trend-col.is-active .trend-seg { filter: brightness(1.08); }
/* 柱宽封顶 24px，其余留给空白；两段之间留 2px 的底色缝，顶端 4px 圆角、底端贴基线是方的 */
.trend-bar {
  position: relative;
  z-index: 1;
  width: min(24px, 62%);
  height: 100%;
  display: flex;
  flex-direction: column;
  justify-content: flex-end;
  gap: 2px;
}
.trend-seg { display: block; flex: none; min-height: 2px; }
.trend-seg--a { background: var(--trend-a); }
.trend-seg--b { background: var(--trend-b); }
.trend-seg.is-cap { border-radius: 4px 4px 0 0; }
.trend-cap {
  position: absolute;
  z-index: 2;
  left: 50%;
  transform: translateX(-50%);
  font-size: 11px;
  line-height: 14px;
  color: var(--app-text-secondary);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}
.trend-empty {
  position: absolute;
  inset: 0;
  display: grid;
  place-items: center;
  font-size: 12px;
  color: var(--app-text-tertiary);
  pointer-events: none;
}
.trend-xaxis { grid-column: 2; grid-row: 2; display: flex; padding-top: 8px; }
.trend-xlabel { flex: 1 1 0; min-width: 0; text-align: center; }
.trend-xlabel.is-first { text-align: left; }
.trend-xlabel.is-last { text-align: right; }

/* ---- 当天明细：数值在前（加粗、正文色），名称在后（次要文字色），前面一短线是这一档的颜色 ---- */
.tip-key { width: 10px; height: 2px; border-radius: 1px; flex: none; }
.tip-key--a { background: var(--trend-a); }
.tip-key--b { background: var(--trend-b); }
.tip-name { display: flex; flex-wrap: wrap; align-items: baseline; gap: 2px 8px; min-width: 0; }
.tip-failed { font-style: normal; color: var(--app-danger-text); }
b { font-weight: 600; color: var(--app-text); font-variant-numeric: tabular-nums; }

/* 宽屏：浮层（宽度与脚本里的 TIP_W 一致） */
.trend-tip {
  position: absolute;
  top: 0;
  z-index: 3;
  width: 184px;
  box-sizing: border-box;
  padding: 8px 10px;
  pointer-events: none;       /* 浮层不能抢指针：否则压到指针上会立刻触发离开，来回闪 */
  background: var(--app-bg-card);
  border: 1px solid var(--app-border-light);
  border-radius: var(--app-radius-md);
  box-shadow: var(--app-shadow-lg);
  font-size: 12px;
  line-height: 20px;
  color: var(--app-text-secondary);
}
.tip-date { margin-bottom: 2px; white-space: nowrap; }
.tip-row { display: grid; grid-template-columns: max-content 14px minmax(0, 1fr); align-items: center; }
.tip-row b { text-align: right; padding-right: 8px; }

/* 窄屏：图表下面的明细条（默认不显示，见文件底部的容器查询） */
.trend-readout {
  display: none;
  margin-top: 12px;
  padding: 8px 12px;
  border-radius: var(--app-radius-md);
  background: var(--trend-hover);
  font-size: 12px;
  line-height: 20px;
  color: var(--app-text-secondary);
}

/* ---- 表格视图：数字列靠右（class-name="num"），等宽数字由全局的 styles/tables.scss 给 ---- */
.trend-table { margin-top: 12px; transition: opacity 0.15s ease; }
.is-loading { opacity: 0.55; }

/* 宽窄两档按卡片内容宽度走 */
@container (max-width: 899px) {
  /* 日期轴隔天标（最后一天总标） */
  .trend-xlabel:nth-child(odd):not(.is-last) { visibility: hidden; }
}
@container (max-width: 519px) {
  .trend-frame { margin-top: 12px; }
  .trend-tools { width: 100%; justify-content: space-between; margin-left: 0; }
  .trend-canvas { --plot-h: 132px; }
  /* 日期轴只标首、尾和中间一天；柱顶的数放不下，不标（明细和表格里都有） */
  .trend-xaxis .trend-xlabel { visibility: hidden; }
  .trend-xaxis .trend-xlabel.is-first,
  .trend-xaxis .trend-xlabel.is-last,
  .trend-xaxis .trend-xlabel:nth-child(7) { visibility: visible; }
  .trend-cap { display: none; }
  .trend-tip { display: none; }
  .trend-readout { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 4px 12px; }
  .readout-date { grid-column: 1 / -1; }
  .readout-item { display: flex; align-items: center; gap: 6px; min-width: 0; }
}

@media (prefers-reduced-motion: reduce) {
  .trend-frame,
  .trend-table { transition: none; }
}

</style>
