<template>
  <div ref="shellEl" class="admin-shell" :class="{ 'is-mobile': isMobile, 'header-dark': headerDark }">
    <!-- 键盘用户的第一站：跳过侧栏直达正文（平时收在屏幕外，Tab 聚焦时露出来） -->
    <a class="skip-link" href="#app-main" @click.prevent="focusMain">{{ t('nav.skipToMain') }}</a>
    <!-- 桌面 / 平板：侧栏常驻（平板默认收成图标栏，顶栏的折叠钮可展开） -->
    <div v-if="!isMobile" class="admin-nav" :style="{ width: (collapsed ? NAV_RAIL : NAV_WIDTH) + 'px' }">
      <FcSidebar v-model:collapsed="collapsed" :width="NAV_WIDTH" :collapsed-width="NAV_RAIL" :enable-drag="false"
                :aria-label="t('nav.navMenu')">
        <div class="brand-row">
          <span v-if="collapsed" class="brand-mark" title="wxbot-admin">W</span>
          <span v-else class="brand-name">wxbot-admin</span>
        </div>
        <FcSidebarNav :items="navItems" :active-path="route.path" :collapse="collapsed" @select="onNav" />
      </FcSidebar>
    </div>

    <!-- 手机：侧栏收进抽屉，由顶栏的菜单钮打开；正文占满整宽 -->
    <FcDrawer v-else v-model:open="navOpen" direction="ltr" :size="264" :with-header="false" :aria-label="t('nav.navMenu')"
              body-class="admin-nav-drawer">
      <FcSidebar :width="264" :aria-label="t('nav.navMenu')">
        <div class="brand-row">
          <span class="brand-name">wxbot-admin</span>
        </div>
        <FcSidebarNav :items="navItems" :active-path="route.path" @select="onNav" />
      </FcSidebar>
    </FcDrawer>

    <div class="admin-body">
      <FcHeader @toggle-sidebar="navOpen = true">
        <template #brand>
          <!-- 名称从语言包取（SDK 里写死的是英文），随语言切换 -->
          <FcSidebarToggle v-if="!isMobile" v-model:collapsed="collapsed"
                           :aria-label="collapsed ? t('nav.expandNav') : t('nav.collapseNav')"
                           :title="collapsed ? t('nav.expandNav') : t('nav.collapseNav')" />
          <span class="page-title">{{ activeTitle }}</span>
        </template>
        <template #actions>
          <button class="live-badge" type="button" :title="liveTip" @click="onLiveClick">
            <FcStatusBadge :tone="liveTone" :label="t('rt.' + liveKey)" dot />
          </button>
          <FcTag v-if="auth.accessTtl > 0 && !isMobile" color="success" size="sm">
            {{ t('dash.tokenOk') }}
          </FcTag>
          <FcTag v-if="auth.accessTtl <= 0" color="danger" size="sm">{{ t('err.kicked') }}</FcTag>
        </template>
        <template #user>
          <!-- 语言：按钮上写的是「切过去以后」的语言；全站共用一个开关，登录页也有 -->
          <FcButton variant="text" size="sm" class="lang-btn" :title="t('nav.langTip')" @click="switchLocale">
            {{ isMobile ? t('nav.langSwitchShort') : t('nav.langSwitch') }}
          </FcButton>
          <!-- 手机顶栏只有 390px：外观只留图标（文字见 title；手机上这个弹层本来就是一张抽屉） -->
          <span class="theme-switch" :title="isMobile ? t('theme.trigger') : undefined">
            <!-- 图标用 Element Plus 自带的：SDK 缺省给的是图标字体类名，本项目没引入那套字体，渲染不出来；
                 弹层里的文案经 :t 从项目语言包取，切换语言时跟着变 -->
            <FcThemeSwitcher variant="popover" :trigger-icon="Brush" :t="themeT" />
          </span>
          <FcButton variant="text" size="sm" class="logout-btn" :icon="SwitchButton" :title="t('nav.logout')"
                    @click="onLogout">
            <span v-if="!isMobile">{{ t('nav.logout') }}</span>
          </FcButton>
        </template>
      </FcHeader>
      <FcMain id="app-main" tabindex="-1">
        <router-view :key="locale" />
      </FcMain>
    </div>

    <!-- 危险操作确认：全站共用这一个（页面里 await confirmAction(...)） -->
    <FcConfirm v-model:open="confirmState.open" :title="confirmState.title" :content="confirmState.content"
               variant="danger" :confirm-text="confirmState.confirmText" append-to-body
               @confirm="settleConfirm(true)" @cancel="settleConfirm(false)" />
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch, watchEffect } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { SwitchButton, Brush, DataLine, Connection, Share, Key, List, ChatDotRound, Message, User, Tickets } from '@element-plus/icons-vue'
import {
  FcSidebar, FcSidebarNav, FcSidebarToggle, FcHeader, FcMain, FcDrawer,
  FcTag, FcButton, FcThemeSwitcher, FcStatusBadge, FcConfirm, type NavItem,
} from '@/components/sdk'
import { useResponsive, confirmState, settleConfirm } from '@/composables'
import { socket } from '@/api/msg'
import { useAuthStore } from '@/store/auth'
import { switchLocale } from '@/i18n'

const route = useRoute()
const router = useRouter()
const { t, locale } = useI18n()
const auth = useAuthStore()

// 响应式外壳：< 768px（手机）侧栏收进抽屉；768–1023px（平板）侧栏常驻但默认收成图标栏
const { isMobile } = useResponsive()
const NAV_WIDTH = 216
const NAV_RAIL = 64
const collapsed = ref(window.innerWidth < 1024)
const navOpen = ref(false)

// 菜单文案跟着语言变（computed）：切换语言时侧栏与顶栏标题即时更新，不用刷新页面
const navItems = computed<NavItem[]>(() => [
  { index: '/dashboard', label: t('nav.dashboard'), icon: DataLine },
  { index: '/chats', label: t('nav.chats'), icon: ChatDotRound },
  { index: '/subscriptions', label: t('nav.subscriptions'), icon: Share },
  { index: '/records', label: t('nav.records'), icon: Tickets },
  { index: '/consumers', label: t('nav.consumers'), icon: Connection },
  { index: '/tokens', label: t('nav.tokens'), icon: Key },
  { index: '/tasks', label: t('nav.tasks'), icon: List },
  { index: '/messages', label: t('nav.messages'), icon: Message },
  { index: '/contacts', label: t('nav.contacts'), icon: User },
])

const pageName = computed(() => navItems.value.find((n) => n.index === route.path)?.label ?? '')
const activeTitle = computed(() => pageName.value || 'wxbot-admin')
// 文档标题跟着页面走（浏览器标签页、历史记录、读屏软件报页名）
watchEffect(() => { document.title = pageName.value ? `${pageName.value} · wxbot-admin` : 'wxbot-admin' })
/** 外观弹层向项目语言包要文案（键形如 theme.trigger / theme.section.brand）。 */
const themeT = (key: string) => t(key)

// 实时通道（/v1/ws 的事件流）：顶栏显示连接状态；整个管理台会话期间保持连接，
// 各页面用 useEvents 订阅自己关心的事件，请求帧在连接可用时也走它
const liveKey = computed(() => socket.state.value === 'open' ? 'live'
  : socket.state.value === 'connecting' ? 'connecting' : 'offline')
const liveTone = computed(() => socket.state.value === 'open' ? 'success'
  : socket.state.value === 'connecting' ? 'processing' : 'pending')
const liveTip = computed(() => t('rt.tip' + liveKey.value.charAt(0).toUpperCase() + liveKey.value.slice(1)))

let keepAlive: (() => void) | null = null
onMounted(() => {
  keepAlive = socket.subscribe(() => { /* 顶栏只看连接状态；事件由各页面自己订阅 */ })
  measureHeader()
  // 换品牌 / 换配色时重量一次
  themeObserver = new MutationObserver(() => { measureHeader() })
  themeObserver.observe(document.documentElement, { attributes: true, attributeFilter: ['data-brand', 'data-theme'] })
})
onUnmounted(() => { keepAlive?.(); themeObserver?.disconnect() })
watch(() => auth.loggedIn, (loggedIn) => { if (!loggedIn) socket.close() })
watch(isMobile, (mobile) => { if (!mobile) navOpen.value = false })   // 变宽（横屏 / 放大窗口）后侧栏回到常驻
// 确认弹窗被 ESC / 关闭钮收起时没有 confirm / cancel 事件：open 一变 false 就按「取消」回话（幂等）
watch(() => confirmState.open, (open) => { if (!open) settleConfirm(false) })
// SDK 的菜单钮（手机顶栏）只有图标、没有可访问名称：上游补上之前先在这里补一个，读屏软件才读得出它是什么
// （FcHeader 不透传属性，只能等它渲染完再补；进 / 出手机布局、切换语言时各补一次）
function labelMenuButton() {
  document.querySelector('.fc-header__hamburger')?.setAttribute('aria-label', t('nav.menu'))
}
watch([isMobile, locale], async () => {
  await nextTick()
  labelMenuButton()
}, { immediate: true, flush: 'post' })

function focusMain() {
  document.getElementById('app-main')?.focus()
}

// 有的品牌顶栏自带深色底（黑底、渐变绿），跟明暗配色无关。顶栏里几件小东西（语言 / 退出 / 连接徽标 / 令牌状态）
// 的字色取自「文字档」语义色，浅色配色下是深色字——放到深底顶栏上看不见。所以量一下顶栏的实际底色，
// 是深底就在外壳上打个标记，顶栏范围内把这几档换成亮一档（样式见 .header-dark）
const shellEl = ref<HTMLElement | null>(null)
const headerDark = ref(false)
let themeObserver: MutationObserver | null = null
async function measureHeader() {
  await nextTick()
  const header = shellEl.value?.querySelector<HTMLElement>('.fc-header')
  if (!header) return
  const cs = getComputedStyle(header)
  if (cs.backgroundImage !== 'none') { headerDark.value = true; return }      // 渐变 / 图片底：品牌自己配的色带，配的是浅色字
  const nums = (c: string) => (c.match(/[\d.]+/g) ?? []).map(Number)
  const own = nums(cs.backgroundColor)
  const page = nums(getComputedStyle(document.body).backgroundColor)
  const a = own.length ? (own[3] ?? 1) : 0                                   // 半透明 / 透明的底：底下是页面底色
  const rgb = [0, 1, 2].map((i) => (own.length ? own[i] * a + page[i] * (1 - a) : page[i] ?? 255))
  headerDark.value = (0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2]) / 255 < 0.4
}

function onLiveClick() {
  if (!socket.isOpen) socket.connect().catch(() => { /* 凭据被拒时已带回登录页 */ })
}

function onNav(path: string) {
  navOpen.value = false
  router.push(path)
}

function onLogout() {
  auth.logout()
  router.push({ name: 'Login' })
}
</script>

<style scoped lang="scss">
/* 仅布局：颜色/圆角/阴影全部走 SDK token */
.admin-shell { display: flex; height: 100vh; align-items: stretch; position: relative; }
/* 「跳到正文」：平时收在视口上方看不见，键盘聚焦时落到左上角 */
.skip-link {
  position: absolute; left: 8px; top: -100px; z-index: 3000; padding: 8px 12px;
  background: var(--app-primary-text); color: var(--app-bg-card); text-decoration: none;
  border-radius: var(--app-radius-md); box-shadow: var(--app-shadow-md, 0 1px 3px rgba(0, 0, 0, 0.12));
  &:focus { top: 8px; outline: 2px solid var(--app-primary); outline-offset: 2px; }
  /* 触控设备上它也是个可点的东西：热区 ≥ 44px 高 */
  @media (pointer: coarse) { min-height: 44px; display: inline-flex; align-items: center; }
}

/* 侧栏容器定宽。SDK 的侧栏在 ≤768px 宽时自带「铺满所在容器」的手机样式（width:100%），
   而 768 恰好是平板竖屏的宽度——宽度由这里给，侧栏在里面铺满，两种样式下都是同一个宽度 */
.admin-nav {
  box-sizing: border-box;                     // 宽度含右边框：折叠 64px / 展开 216px 是整体宽度
  flex: none; height: 100%; display: flex; flex-direction: column; transition: width 0.2s ease;
  border-right: 1px solid var(--app-separator);
}
.admin-nav :deep(.fc-sidebar) { flex: 1; min-height: 0; height: 100% !important; border-right: none; }
/* 侧栏自带的折叠钮图标依赖本项目没引入的图标字体：藏起来，折叠由顶栏的按钮负责 */
.admin-nav :deep(.fc-sidebar__toggle) { display: none; }
.admin-body { display: flex; flex: 1; flex-direction: column; min-width: 0; }
/* 列方向 flex 项 min-height:auto = 内容下限，会把 fc-main 撑破 100vh 壳；
   置 0 后普通页行为不变（内容照旧溢出由文档滚动），定高页（chats）才能约束内部滚动 */
.admin-body :deep(.fc-main) { min-height: 0; }

.brand-row { flex: none; display: flex; align-items: center; justify-content: center; height: var(--app-header-height); padding: 0 8px; }
.brand-name { font-size: 15px; font-weight: 700; color: var(--brand-sidebar-text-main, var(--app-text)); white-space: nowrap; }
.brand-mark {
  display: inline-flex; align-items: center; justify-content: center; width: 32px; height: 32px;
  border-radius: var(--app-radius-md); background: var(--app-primary); color: var(--app-on-primary);
  font-size: 15px; font-weight: 700;
}
/* 顶栏里的字跟随顶栏自己的文字色（各品牌给顶栏配的底色不同：白底 / 黑底 / 渐变底，由 SDK 的品牌样式决定 color） */
.page-title { font-size: 15px; font-weight: 600; color: inherit; white-space: nowrap; }
.live-badge { padding: 0; border: 0; background: transparent; cursor: pointer; line-height: 1; }
/* 顶栏是深底时（品牌自带黑底 / 渐变底，或暗色配色）：顶栏的文字用「主色上的字」那一档，
   顶栏里的文字档令牌换成亮一档 */
.header-dark :deep(.fc-header) {
  color: var(--app-on-primary, #fff);
  --app-primary-text: var(--brand-primary-lighter, var(--app-primary));
  --app-success-text: #4ade80;
  --app-warning-text: #fbbf24;
  --app-danger-text: #fca5a5;
  --el-color-primary: var(--app-primary-text);
}

/* 手机顶栏：菜单钮的图标字体没引入，三条线用伪元素画（颜色跟随按钮文字色）；
   可点的几件东西撑到触控热区（≥44px），退出只留图标 */
.is-mobile :deep(.fc-header__hamburger .ri-menu-line) { display: block; position: relative; width: 18px; height: 14px; }
.is-mobile :deep(.fc-header__hamburger .ri-menu-line::before) {
  content: ''; position: absolute; left: 0; right: 0; top: 0; height: 2px; border-radius: var(--app-radius-xs);
  background: currentColor; box-shadow: 0 6px 0 currentColor, 0 12px 0 currentColor;
}
/* 实时通道徽标是个按钮（点了重连）：触控设备上撑到 44×44（平板、手机横屏上它也在顶栏里） */
@media (pointer: coarse) {
  .live-badge { display: inline-flex; align-items: center; min-width: 44px; min-height: 44px; }
}
/* 手机顶栏只有 390px：标题放不下就省略（左侧那一簇允许收缩），不把右侧那一簇顶出屏幕 */
.is-mobile :deep(.fc-header__left) { min-width: 0; flex-shrink: 1; }
.is-mobile .page-title { min-width: 0; overflow: hidden; text-overflow: ellipsis; }
/* 外观钮只留图标：文字收成 0 号字（节点还在，读屏软件照样读得到）；图标是它的兄弟节点，不受影响 */
.is-mobile .theme-switch :deep(.el-button) { padding-left: 0; padding-right: 0; }
.is-mobile .theme-switch :deep(.el-button > span) { font-size: 0; }
/* 退出只留图标：手机上它是唯一的出口，用顶栏的文字色，不用文字钮那种淡色 */
.is-mobile .logout-btn { min-width: 44px; min-height: 44px; margin: 0; padding: 0; color: inherit; }
</style>

<style>
/* 手机侧栏抽屉：el-drawer 挂在 body 下，scoped 样式够不着，按 bodyClass 命中 */
.el-drawer__body.admin-nav-drawer { padding: 0; display: flex; flex-direction: column; }
.admin-nav-drawer .fc-sidebar { flex: 1; min-height: 0; }
</style>
