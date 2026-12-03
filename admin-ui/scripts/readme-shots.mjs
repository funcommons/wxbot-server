// 重拍 README 里的管理台截图（真实浏览器 + 已运行的服务端；只读）：
//   node scripts/readme-shots.mjs [baseUrl]
//     UI_BASE=http://localhost:5173 node scripts/readme-shots.mjs http://127.0.0.1:8080   # 开发服务器上的页面
// 覆盖 ../docs/screenshots/ 下的 png：桌面 明/暗 × 概览/聊天/通讯录、手机竖屏 × 三个页面、英文界面。
// 依赖 devDependency puppeteer-core + 本机 Chrome。
import puppeteer from 'puppeteer-core'
import { resolve, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'

const BASE = process.argv[2] || 'http://127.0.0.1:8080'
const UI = process.env.UI_BASE || BASE
const TOKEN = process.env.WXUW_ADMIN_UI_TOKEN || 'wxbot-admin-2026'
const CHROME = process.env.CHROME_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'
const OUT = resolve(dirname(fileURLToPath(import.meta.url)), '../../docs/screenshots')
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
setTimeout(() => { console.log('看门狗：截图超时'); process.exit(2) }, 3 * 60_000).unref()

/** mobile：按手机仿真（触控、390 宽）；locale：进页面前先写进 localStorage；pick：手机聊天页点进一个有消息的会话。 */
const shots = [
  { page: 'dashboard', theme: 'light', w: 1440, h: 900, file: 'dashboard.png' },
  { page: 'dashboard', theme: 'dark', w: 1440, h: 900, file: 'dashboard-dark.png' },
  { page: 'chats', theme: 'light', w: 1680, h: 1050, file: 'chats.png' },
  { page: 'chats', theme: 'dark', w: 1680, h: 1050, file: 'chats-dark.png' },
  { page: 'contacts', theme: 'light', w: 1440, h: 900, file: 'contacts.png' },
  { page: 'tasks', theme: 'light', w: 1440, h: 900, file: 'tasks-en.png', locale: 'en-US' },
  { page: 'chats', theme: 'light', w: 390, h: 844, file: 'mobile-chats.png', mobile: true },
  { page: 'chats', theme: 'light', w: 390, h: 844, file: 'mobile-chat.png', mobile: true, pick: true },
  { page: 'contacts', theme: 'light', w: 390, h: 844, file: 'mobile-contacts.png', mobile: true },
]

const browser = await puppeteer.launch({ executablePath: CHROME, headless: 'new', args: ['--no-sandbox'] })
for (const s of shots) {
  const page = await browser.newPage()
  await page.setViewport({ width: s.w, height: s.h, deviceScaleFactor: s.mobile ? 2 : 1, isMobile: !!s.mobile, hasTouch: !!s.mobile })
  await page.goto(`${UI}/admin/login`, { waitUntil: 'domcontentloaded', timeout: 30000 })
  await page.evaluate((loc) => { localStorage.clear(); if (loc) localStorage.setItem('wxbot-admin-locale', loc) }, s.locale ?? null)
  await page.goto(`${UI}/admin/${s.page}?token=${TOKEN}&theme=${s.theme}`, { waitUntil: 'domcontentloaded', timeout: 30000 })
  await page.waitForSelector('.live-badge', { timeout: 15000 }).catch(() => {})
  await sleep(2600)
  if (s.pick) {
    // 列表里排在前面的可能是还没有消息的会话：逐个点进去，找到有气泡的那个为止
    for (let i = 0; i < 8; i++) {
      await page.evaluate((i) => document.querySelectorAll('.sess-item')[i]?.click(), i)
      await sleep(1100)
      if (await page.evaluate(() => [...document.querySelectorAll('.chat-bubble')].some((b) => b.getClientRects().length))) break
    }
    await sleep(900)
  }
  await page.screenshot({ path: resolve(OUT, s.file) })
  console.log('shot', s.file)
  await page.close()
}
await browser.close()
