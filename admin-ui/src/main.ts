import { createApp } from 'vue'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import i18n from '@/i18n'
import App from '@/App.vue'
import router from '@/router'

// Fc SDK 全局样式：token 体系 + EP 品牌化覆写 + 8 brand + 主题（必须最先引入，且要排在 EP 的样式之后）
import '@/components/sdk/theme/theme.scss'
// 间距令牌（--space-*）与 FcSection 的缺省内边距：SDK 的组件按它们取值，.theme.scss 里没有，由项目补上
import '@/styles/spacing.scss'
// 项目侧的对比度补丁：压过 SDK 组件 scoped 样式里的几处文字颜色，必须排在 theme.scss 之后
import '@/styles/contrast.scss'
// 表格里数字列的等宽数字（各页的 class-name="num"）：单元格是 el-table-column 渲染的，页面自己的 scoped 样式够不着
import '@/styles/tables.scss'
// .sr-only：只给读屏软件的文字（页面标题、读数播报）
import '@/styles/a11y.scss'

const app = createApp(App)
app.use(i18n)
app.use(router)
app.use(ElementPlus)
app.mount('#app')
