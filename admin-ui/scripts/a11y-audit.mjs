// 页面里跑的无障碍巡检函数：由 a11y-check.mjs 用 page.evaluate 送进浏览器执行，所以必须是自包含的（不引用模块外的任何东西）。
// 不单独运行。
//
// audit(scope)：scope 为空查整页，为 'overlay' 只查最后打开的那个弹窗 / 抽屉（连同它自己有没有名称）。
// 查三件事：
//   ① 可点控件 / 输入框 / 单选组都有可访问名称——不能只靠占位符，不能只是个箭头符号，也不能是没绑定的字面量 t('…')；
//   ② 看起来可点（手形光标）的东西键盘都够得着；
//   ③ 文字对比度过 WCAG AA（正文 4.5:1，大字 3:1）。半透明的底色逐层往上叠到不透明为止再算，
//      半透明的文字叠到底色上再算；渐变 / 图片底、带文字阴影算不准，只计数（skipped）不判定。
// 返回 null 表示要查的浮层不存在。
export const A11Y_AUDIT = (scope = '') => {
  const visible = (el) => {
    const r = el.getBoundingClientRect()
    if (r.width === 0 || r.height === 0) return false
    const cs = getComputedStyle(el)
    return cs.visibility !== 'hidden' && cs.display !== 'none'
  }
  const desc = (el) => `${el.tagName.toLowerCase()}${[...el.classList].filter((c) => !/^(is-|el-)/.test(c)).slice(0, 2).map((c) => '.' + c).join('')}`
  const text = (el) => (el.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 16)
  const overlays = () => [...document.querySelectorAll('.el-dialog, .el-drawer, .el-popover')].filter(visible)
  const root = scope === 'overlay' ? overlays().pop() : document
  if (!root) return null
  // 还没弹出来的下拉 / 提示不查；但正在巡的那个浮层自己可能就带 el-popper 类（气泡），它里面的照查
  const hiddenLayer = (el) => el.closest('.el-popper, [aria-hidden="true"]') && !(scope === 'overlay' && root.contains(el))

  const nameless = []
  const placeholderOnly = []
  const literal = []

  // 对话框 / 抽屉自己要有名称（aria-label 或标题）；气泡（role=tooltip）不要求
  if (scope === 'overlay' && root.getAttribute('role') !== 'tooltip') {
    const by = root.getAttribute('aria-labelledby')
    const name = root.getAttribute('aria-label') || (by ? document.getElementById(by)?.textContent.trim() : '')
      || root.querySelector('.el-dialog__title, .el-drawer__title')?.textContent.trim()
    if (!name) nameless.push('浮层自己没有名称')
  }

  // ① 可访问名称
  const INTERACTIVE = ['button', 'a[href]', 'input:not([type=hidden]):not([type=file])', 'select', 'textarea',
    '[role="button"]', '[role="switch"]', '[role="tab"]', '[role="checkbox"]', '[role="menuitem"]', '[role="combobox"]',
    '[role="radiogroup"]', '[role="listbox"]', '[role="tablist"]'].join(', ')
  // 这些角色的名称可以取自内容（ARIA「name from content」）
  const CONTENT_ROLES = new Set(['menuitem', 'menuitemcheckbox', 'menuitemradio', 'tab', 'radio', 'checkbox', 'option', 'button', 'link', 'switch'])
  const nameOf = (el) => {
    if (el.getAttribute('aria-label')) return ['aria-label', el.getAttribute('aria-label')]
    if (el.getAttribute('aria-labelledby')) {
      const ref = document.getElementById(el.getAttribute('aria-labelledby'))
      if (ref?.textContent.trim()) return ['aria-labelledby', ref.textContent]
    }
    if (el.getAttribute('title')) return ['title', el.getAttribute('title')]
    const label = el.closest('label') || (el.id ? document.querySelector(`label[for="${CSS.escape(el.id)}"]`) : null)
    if (label?.textContent.trim()) return ['label', label.textContent]
    if (el.tagName === 'BUTTON' || el.tagName === 'A' || CONTENT_ROLES.has(el.getAttribute('role') || '')) {
      if (el.textContent.trim()) return ['content', el.textContent]
    }
    if (el.getAttribute('placeholder')) return ['placeholder', el.getAttribute('placeholder')]
    return [null, '']
  }
  const seen = new Set()
  for (const el of root.querySelectorAll(INTERACTIVE)) {
    if (!visible(el) || el.disabled || el.getAttribute('aria-disabled') === 'true' || el.closest('.is-disabled, [inert]')) continue
    if (hiddenLayer(el)) continue
    const [how, name] = nameOf(el)
    const label = `${desc(el)}「${text(el) || name.slice(0, 16)}」`
    if (seen.has(label)) continue
    seen.add(label)
    if (/^\s*t\(\s*['"`]/.test(name)) literal.push(`${label}（名称没绑定，是个字面量）`)
    else if (how && !/[\p{L}\p{N}]/u.test(name.replace(/\s+/g, ''))) nameless.push(`${label}（名称只是符号「${name}」）`)
    else if (!how) nameless.push(label)
    else if (how === 'placeholder') placeholderOnly.push(label)
  }

  // ② 看起来可点（cursor: pointer）却键盘够不着的：不是按钮 / 链接，没有 tabindex，也不在哪个键盘操作得了的组件里
  const NATIVE = new Set(['BUTTON', 'A', 'INPUT', 'SELECT', 'TEXTAREA', 'LABEL', 'SUMMARY'])
  const ROLES = new Set(['button', 'link', 'menuitem', 'tab', 'switch', 'checkbox', 'radio', 'option', 'combobox', 'menuitemcheckbox', 'menuitemradio'])
  const KEYBOARD_PARENTS = 'button, a[href], [role="button"], [role="menuitem"], [role="option"], [role="radio"], [role="tab"], [role="checkbox"], [role="combobox"], [role="listbox"], [role="tablist"], [role="radiogroup"], [role="menu"], [role="tree"], [role="grid"], .el-select__wrapper, .el-input__wrapper, .el-input-number, .el-date-editor'
  const unreachable = new Set()
  for (const el of root.querySelectorAll(scope === 'overlay' ? '*' : 'body *')) {
    if (!visible(el) || NATIVE.has(el.tagName) || el.hasAttribute('tabindex') || ROLES.has(el.getAttribute('role') || '')) continue
    if (hiddenLayer(el)) continue
    if (getComputedStyle(el).cursor !== 'pointer') continue
    if (getComputedStyle(el.parentElement).cursor === 'pointer') continue            // 只报可点区域的最外层
    if (el.parentElement?.closest(KEYBOARD_PARENTS)) continue                          // 在键盘操作得了的组件里面
    let covered = false                                                               // 祖先整块可聚焦（tabindex ≥ 0）并自己处理按键
    for (let a = el.parentElement; a && a !== root.parentElement; a = a.parentElement) {
      const tb = a.getAttribute('tabindex')
      if (tb !== null && Number(tb) >= 0) { covered = true; break }
    }
    if (!covered) unreachable.add(`${desc(el)}「${text(el)}」`)
  }

  // ③ 文字对比度
  // 颜色一律交给 canvas 解析：color-mix() 之类算出来是 color(srgb r g b / a)，自己解析语法不如让浏览器换算
  const colorCache = new Map()
  const ctx = document.createElement('canvas').getContext('2d', { willReadFrequently: true })
  const parse = (css) => {
    if (!css) return null
    if (!colorCache.has(css)) {
      ctx.clearRect(0, 0, 1, 1)
      ctx.fillStyle = 'rgb(1, 2, 3)'                   // 哨兵：非法的颜色值改不掉它
      ctx.fillStyle = css
      if (ctx.fillStyle === 'rgb(1, 2, 3)') { colorCache.set(css, null); return null }
      ctx.fillRect(0, 0, 1, 1)
      const d = ctx.getImageData(0, 0, 1, 1).data
      colorCache.set(css, { r: d[0], g: d[1], b: d[2], a: d[3] / 255 })
    }
    return colorCache.get(css)
  }
  const lum = ({ r, g, b }) => {
    const f = (v) => { const s = v / 255; return s <= 0.03928 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4 }
    return 0.2126 * f(r) + 0.7152 * f(g) + 0.0722 * f(b)
  }
  // 有效底色：从文字所在元素往上收底色层，叠到不透明为止。遇到渐变 / 图片底就放弃（算不准）
  const bgOf = (el) => {
    const layers = []
    for (let n = el; n; n = n.parentElement) {
      const cs = getComputedStyle(n)
      if (cs.backgroundImage !== 'none') return 'image'
      const c = parse(cs.backgroundColor)
      if (c && c.a > 0) {
        layers.push(c)
        if (c.a > 0.999) break
      }
    }
    if (!layers.length) return { r: 255, g: 255, b: 255 }
    if (layers[layers.length - 1].a <= 0.999) layers.push({ r: 255, g: 255, b: 255, a: 1 })   // 一路透明到根：按白底
    let base = layers.pop()
    for (let i = layers.length - 1; i >= 0; i--) {                                           // 从底往上逐层叠
      const top = layers[i]
      base = { r: top.r * top.a + base.r * (1 - top.a), g: top.g * top.a + base.g * (1 - top.a), b: top.b * top.a + base.b * (1 - top.a), a: 1 }
    }
    return base
  }
  const low = new Map()
  const skipped = { hidden: 0, covered: 0, invisible: 0, style: 0, imageBg: 0 }
  let texts = 0
  let minRatio = null
  const open = overlays()
  const walker = document.createTreeWalker(scope === 'overlay' ? root : document.body, NodeFilter.SHOW_TEXT)
  for (let n = walker.nextNode(); n; n = walker.nextNode()) {
    if (!n.nodeValue.trim()) continue
    const el = n.parentElement
    if (!el) continue
    if (hiddenLayer(el)) { skipped.hidden++; continue }
    if (scope !== 'overlay' && open.length && !open.some((o) => o.contains(el))) { skipped.covered++; continue }   // 被浮层盖住的底层内容不算
    if (!visible(el)) { skipped.invisible++; continue }
    const cs = getComputedStyle(el)
    if (cs.webkitTextSecurity !== 'none' || cs.textShadow !== 'none' || parseFloat(cs.opacity) < 0.95) { skipped.style++; continue }
    const color = parse(cs.color)
    if (!color) { skipped.style++; continue }
    const bg = bgOf(el)
    if (bg === 'image') { skipped.imageBg++; continue }
    // 半透明的文字（apple 品牌的次要文字色是带透明度的）：叠到底色上再算
    const fg = color.a >= 0.999 ? color
      : { r: color.r * color.a + bg.r * (1 - color.a), g: color.g * color.a + bg.g * (1 - color.a), b: color.b * color.a + bg.b * (1 - color.a) }
    const l1 = lum(fg), l2 = lum(bg)
    const ratio = (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05)
    texts++
    const size = parseFloat(cs.fontSize)
    const large = size >= 24 || (size >= 18.66 && parseInt(cs.fontWeight, 10) >= 700)
    const need = large ? 3 : 4.5
    if (minRatio === null || ratio < minRatio.ratio) minRatio = { ratio, need, size }
    if (ratio < need && !el.closest('.is-disabled, [disabled]')) {                  // 禁用态不要求
      const key = `${cs.color} 底 rgb(${Math.round(bg.r)},${Math.round(bg.g)},${Math.round(bg.b)}) ${Math.round(size)}px`
      const item = low.get(key) ?? { ratio: Math.round(ratio * 100) / 100, need, samples: [], where: new Set(),
        ink: { r: Math.round(fg.r), g: Math.round(fg.g), b: Math.round(fg.b) }, bg: { r: Math.round(bg.r), g: Math.round(bg.g), b: Math.round(bg.b) },
        color: cs.color, size: Math.round(size) }
      if (item.samples.length < 2) item.samples.push(n.nodeValue.trim().slice(0, 10))
      item.where.add(desc(el))
      low.set(key, item)
    }
  }
  return {
    controls: seen.size, nameless, placeholderOnly, literal, unreachable: [...unreachable],
    low: [...low.entries()].sort((a, b) => a[1].ratio - b[1].ratio)
      .map(([k, v]) => `${v.ratio}:1（要 ${v.need}）${k} ${[...v.where].slice(0, 2).join(' ')} 例「${v.samples.join('」「')}」`),
    // 同一批问题的结构化形式（墨色 ink、底色 bg 都是 rgb；半透明的已叠到底色上），供调用方归类
    lowDetails: [...low.values()].map(({ ratio, need, ink, bg, color, size }) => ({ ratio, need, ink, bg, color, size })),
    texts, skipped, minRatio,
  }
}

/**
 * 当前焦点在哪、有没有看得见的焦点标记：把焦点拿掉再放回去，比较前后「自己 + 上面三层祖先 + 组件内部」的
 * outline / box-shadow / 边框 / 底色有没有变化（键盘聚焦前后长得一样 = 没有焦点标记）。
 */
export const FOCUS_PROBE = async () => {
  const settle = () => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r)))   // 等 Vue 把焦点态的类名改到 DOM 上
  const el = document.activeElement
  if (!el || el === document.body) return null
  const style = (x) => {
    const cs = getComputedStyle(x)
    return [cs.outlineStyle, cs.outlineWidth, cs.outlineColor, cs.boxShadow, cs.borderTopColor, cs.backgroundColor, cs.color, cs.opacity].join('|')
  }
  const sigOf = () => {
    const parts = []
    for (let a = el, i = 0; a && i < 4; a = a.parentElement, i++) parts.push(style(a))
    const scope = el.parentElement?.parentElement ?? el.parentElement ?? el
    let k = 0
    for (const d of scope.querySelectorAll('*')) { if (k++ >= 24) break; parts.push(style(d)) }
    parts.push(style(scope))
    return parts.join('\n')
  }
  const focused = sigOf()
  const ring = el.matches(':focus-visible')
  if (!(el instanceof HTMLElement)) return null
  el.blur()
  await settle()
  const blurred = sigOf()
  el.focus({ preventScroll: true })
  await settle()
  const r = el.getBoundingClientRect()
  return {
    desc: `${el.tagName.toLowerCase()}${[...el.classList].filter((c) => !/^(is-|el-)/.test(c)).slice(0, 2).map((c) => '.' + c).join('')}`,
    text: (el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 16),
    drawn: focused !== blurred,
    inView: r.width > 0 && r.bottom > 0 && r.top < innerHeight && r.right > 0 && r.left < innerWidth,
  }
}
