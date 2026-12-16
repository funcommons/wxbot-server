<template>
  <FcThemeProvider :initial-brand="qBrand" :initial-theme="qTheme">
    <!-- Element Plus 自带文案（分页「共 n 条」、下拉「无数据」、弹窗关闭钮的读屏标签…）跟着界面语言走：
         不包这一层时它恒为英文，中文界面里夹着英文 -->
    <el-config-provider :locale="epLocale">
      <router-view />
    </el-config-provider>
  </FcThemeProvider>
</template>

<style scoped lang="scss">
/* 全局页面内边距（模板 .app-page 契约） */
:deep(.app-page) { padding: 16px 16px 24px; }
</style>

<style lang="scss">
/* 窄屏兜底：弹窗 / 抽屉按各自的设计宽度展示，但不宽于视口（手机上 420–820px 的定宽会伸出屏幕外）。
   两者都挂在 body 下，scoped 样式够不着，放这里全局生效 */
.el-dialog { max-width: calc(100vw - 24px); }
/* 窄屏：分段控件放不下时在自身内部横向滑动——选项不换行，也不被裁掉（后面的状态仍可选） */
.fc-segmented:not(.is-block) { max-width: 100%; overflow-x: auto; scrollbar-width: thin; }
.el-drawer.ltr, .el-drawer.rtl { max-width: 100vw; }

/* 手机（< 768px，与 useResponsive 的断点一致） */
@media (max-width: 767px) {
  /* 分页条放不下时换行、靠左——不换行的话它比正文宽，右对齐时会从左缘溢出，「每页条数」被裁掉 */
  .el-pagination { flex-wrap: wrap; row-gap: 8px; justify-content: flex-start !important; }
  /* 触控页码各 44px：页码容器也必须可缩可换行，否则页数一多仍会把整个文档撑宽。 */
  .el-pagination .el-pager { flex-wrap: wrap; min-width: 0; max-width: 100%; row-gap: 4px; }
}

/* 触控热区 ≥ 44×44（Fc SDK 规范 §2.1「鼠标 + 触控双适配，最小点击热区 44px x 44px」）。
   桌面尺寸的按钮 / 输入框 / 开关 / 页签 / 分页只有 22–36px 高，指尖点不准。按「主输入是触控」生效
   而不是按屏宽：手机横屏、平板也是触控；窄窗口里用鼠标的桌面浏览器保持紧凑。
   这里只抬最小尺寸；颜色 / 圆角仍走各组件自己的 token */
@media (pointer: coarse) {
  .el-button { min-width: 44px; min-height: 44px; }
  .el-input, .el-input--small, .el-input--large { --el-input-height: 44px; }
  .el-textarea__inner { min-height: 44px; }
  .el-select__wrapper, .el-select--small .el-select__wrapper, .el-select--large .el-select__wrapper { min-height: 44px; }
  .el-select-dropdown__item { height: 44px; line-height: 44px; }
  .fc-tab { min-height: 44px; }
  /* 分段控件的选项自带各档尺寸的 min-height（组件内 scoped 样式，含两个类名 + 一个属性选择器），
     选择器要压得过它才生效 */
  .fc-segmented.size-sm .fc-segmented__item.fc-segmented__item,
  .fc-segmented.size-md .fc-segmented__item.fc-segmented__item,
  .fc-segmented.size-lg .fc-segmented__item.fc-segmented__item { min-width: 44px; min-height: 44px; }
  /* 开关外观不变（44×22 的轨道在按钮里垂直居中），按钮本身撑到 44px 高 */
  .fc-switch { min-width: 44px; min-height: 44px; }
  .el-pagination .btn-prev, .el-pagination .btn-next { min-width: 44px; min-height: 44px; }
  .el-pagination .el-pager li { min-width: 44px; min-height: 44px; line-height: 42px; }
  .el-checkbox, .el-radio { min-height: 44px; height: auto; }
  /* 抽屉右上角的关闭钮原生只有 32×22（外观弹层在手机上也是一张抽屉） */
  .el-drawer__close-btn { min-width: 44px; min-height: 44px; }
  /* 顶栏里折叠侧栏的按钮（SDK 的 FcSidebarToggle）是 30×30 */
  .fc-sidebar-toggle.fc-sidebar-toggle { min-width: 44px; min-height: 44px; }
  /* 侧栏菜单项（SDK 的侧栏样式定的 40px；按 SDK §6.3 的约定：双类名 + !important 才压得过组件内的 scoped 样式） */
  .el-menu--vertical .el-menu-item.el-menu-item { height: 44px !important; line-height: 44px !important; }
}

/* 键盘焦点标记：开关（SDK 的 FcSwitch）把 outline 去掉了，只在轨道外画一圈 30% 透明度的淡色，看不清。
   这里统一成和页面自己画的焦点环一样：2px 主色实线（FcSwitch 的 scoped 规则是 .fc-switch[data-v]，双类名压得过） */
.fc-switch.fc-switch:focus-visible { outline: 2px solid var(--app-primary); outline-offset: 2px; }
</style>

<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import en from 'element-plus/es/locale/lang/en'
import { FcThemeProvider } from '@/components/sdk'

// ?brand= / ?theme= 查询参数可覆盖默认（验收截图/演示便利），用户切换仍持久化 localStorage
const q = new URLSearchParams(window.location.search)
const qBrand = (q.get('brand') || 'mchuan') as never
const qTheme = (q.get('theme') || 'light') as never

const { locale } = useI18n()
const epLocale = computed(() => (locale.value === 'en-US' ? en : zhCn))

/**
 * Element Plus 把弹窗 / 抽屉的标题栏写成 <header>、页脚写成 <footer>。它们挂在 body 下、不在 article / main 这类分区里，
 * 按 HTML 的规定就是页面的「页眉」「页脚」地标——弹窗一开，文档里就有了两个页眉，读屏软件按地标导航会多报一个
 * (axe-core: landmark-no-duplicate-banner 等)。这里把它们标成 presentation：只是布局容器，里面的标题和按钮照常可读，
 * 弹窗是谁由它自己的可访问名称交代。弹窗的 DOM 是打开时才挂上来的，所以盯着 body 的新增节点，不在各个组件里改。
 */
const EP_OVERLAY_BARS = '.el-dialog__header, .el-dialog__footer, .el-drawer__header, .el-drawer__footer'
function markOverlayBars(node: Node) {
  if (!(node instanceof Element)) return
  if (node.matches(EP_OVERLAY_BARS)) node.setAttribute('role', 'presentation')
  node.querySelectorAll(EP_OVERLAY_BARS).forEach((el) => el.setAttribute('role', 'presentation'))
}
onMounted(() => {
  new MutationObserver((records) => { for (const r of records) r.addedNodes.forEach(markOverlayBars) })
    .observe(document.body, { childList: true, subtree: true })
})
</script>
