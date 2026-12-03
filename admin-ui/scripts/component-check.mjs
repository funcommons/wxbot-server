// 管理台静态巡检（不用起服务端、不用浏览器，几秒跑完）：
//   node scripts/component-check.mjs
//
// 1. 模板里用到的 Fc* 组件都必须在脚本里导入过（并确实是 SDK 的导出）——漏导入不会报错，只会渲染成一个
//    没有样式的未知元素：按钮点了没反应、抽屉永远打不开（订阅页「投递」、消息页「加载更多」都这样坏过）。
// 2. 代码里写死的 i18n 键在 zh-CN / en-US 里都要有（动态拼出来的键按前缀查）——缺了界面就直接显示键名
//    （空表格曾显示 emptyState.empty）；两种语言的键集合要一致。
// 任一项不通过 → exit 1。需要 Node ≥ 22.6（直接 import TS 源文件做类型擦除）。
import { readdirSync, readFileSync, statSync } from 'node:fs'
import { dirname, join, relative, resolve } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const SRC = join(ROOT, 'src')
const fails = []
const check = (ok, msg) => { console.log(`${ok ? 'PASS' : 'FAIL'}  ${msg}`); if (!ok) fails.push(msg) }

function walk(dir, out = []) {
  for (const name of readdirSync(dir)) {
    const full = join(dir, name)
    if (statSync(full).isDirectory()) {
      if (name !== 'sdk') walk(full, out)            // SDK 自带组件不查（它的内置 i18n 由它自己兜底）
    } else if (/\.(vue|ts)$/.test(name) && !name.endsWith('.d.ts')) {
      out.push(full)
    }
  }
  return out
}
const files = walk(SRC)
const rel = (f) => relative(ROOT, f).replaceAll('\\', '/')

// ---------------------------------------------------------------- 1) 组件导入
const sdk = readFileSync(join(SRC, 'components/sdk/index.ts'), 'utf8')
const exported = new Set([...sdk.matchAll(/\bas\s+(Fc\w+)/g)].map((m) => m[1]))
let usedTotal = 0
for (const file of files.filter((f) => f.endsWith('.vue'))) {
  const source = readFileSync(file, 'utf8')
  const scriptAt = source.indexOf('<script')
  const template = scriptAt > 0 ? source.slice(0, scriptAt) : source
  const used = new Set([...template.matchAll(/<(Fc[A-Z]\w+)/g)].map((m) => m[1]))
  const imported = new Set()
  for (const m of source.matchAll(/import\s*(?:type\s*)?\{([^}]*)\}\s*from/g)) {
    for (const raw of m[1].split(',')) {
      const name = raw.trim().replace(/^type\s+/, '').split(/\s+as\s+/).pop().trim()
      if (name.startsWith('Fc')) imported.add(name)            // type import 不算：只会拿类型，不会注册组件
      if (/^type\s+/.test(raw.trim())) imported.delete(name)
    }
  }
  usedTotal += used.size
  const missing = [...used].filter((tag) => !imported.has(tag))
  check(missing.length === 0, `${rel(file)}：用到 ${used.size} 个 Fc 组件${missing.length ? `，没导入 ${missing.join(' / ')}` : '，都已导入'}`)
  const unknown = [...used].filter((tag) => !exported.has(tag))
  check(unknown.length === 0, unknown.length ? `${rel(file)}：SDK 里没有这些组件 ${unknown.join(' / ')}` : `${rel(file)}：用到的组件都是 SDK 的导出`)
}

// ---------------------------------------------------------------- 2) i18n 键
const i18n = (await import(pathToFileURL(join(SRC, 'i18n/index.ts')).href)).default
const messages = i18n.global.messages.value
const flatten = (obj, prefix = '', out = new Set()) => {
  for (const [k, v] of Object.entries(obj)) {
    const key = prefix ? `${prefix}.${k}` : k
    if (v && typeof v === 'object') flatten(v, key, out)
    else out.add(key)
  }
  return out
}
const zh = flatten(messages['zh-CN'])
const en = flatten(messages['en-US'])
check(zh.size > 0 && en.size > 0, `语言包：zh-CN ${zh.size} 个键，en-US ${en.size} 个键`)
const onlyZh = [...zh].filter((k) => !en.has(k))
const onlyEn = [...en].filter((k) => !zh.has(k))
check(onlyZh.length === 0 && onlyEn.length === 0,
  `两种语言的键集合一致${onlyZh.length || onlyEn.length ? `（只在 zh：${onlyZh.join('、') || '无'}；只在 en：${onlyEn.join('、') || '无'}）` : ''}`)

const flattenValues = (obj, prefix = '', out = new Map()) => {
  for (const [k, v] of Object.entries(obj)) {
    const key = prefix ? `${prefix}.${k}` : k
    if (v && typeof v === 'object') flattenValues(v, key, out)
    else out.set(key, String(v ?? ''))
  }
  return out
}
const zhValues = flattenValues(messages['zh-CN'])
const enValues = flattenValues(messages['en-US'])
// 英文包里不该留着没翻译的中文；语言自身的名字除外（开关上写的就是切过去以后的语言）
const untranslated = [...enValues].filter(([k, v]) => /[一-鿿]/.test(v) && !k.startsWith('nav.lang'))
check(untranslated.length === 0,
  `英文包里没有没翻译的条目（带中文的 ${untranslated.length} 条${untranslated.length ? `：${untranslated.map(([k]) => k).join('、')}` : ''}）`)
// 两种语言用同一组插值占位符（{name} / {n} …）：少一个，切换语言后那一处就显示成空白
const placeholders = (s) => [...new Set(s.match(/\{[a-zA-Z_]+\}/g) ?? [])].sort().join(' ')
const mismatched = [...zhValues].filter(([k, v]) => enValues.has(k) && placeholders(v) !== placeholders(enValues.get(k)))
check(mismatched.length === 0,
  `两种语言的插值占位符一致（不一致的 ${mismatched.length} 条${mismatched.length ? `：${mismatched.map(([k, v]) => `${k}（${placeholders(v)} 对 ${placeholders(enValues.get(k))}）`).join('、')}` : ''}）`)

// SDK 组件按这些顶层键取文案（宿主要有）：FcEmpty / FcTable 空态、FcConfirm 默认标题与按钮
for (const key of ['emptyState.empty', 'emptyState.error', 'emptyState.processing', 'emptyState.search', 'emptyState.no-result',
  'common.confirm', 'common.cancel', 'common.tip']) {
  check(zh.has(key) && en.has(key), `SDK 要的顶层键 ${key} 两种语言都有`)
}

let staticTotal = 0
let dynamicTotal = 0
for (const file of files) {
  const source = readFileSync(file, 'utf8')
  for (const m of source.matchAll(/\b(t|tt|te)\(\s*(['"`])([^'"`$]+)\2\s*[,)]/g)) {      // 写死的键：引号后面紧跟 ) 或 ,
    const key = m[3]
    staticTotal++
    if (!zh.has(key) || !en.has(key)) {
      check(false, `${rel(file)}：键 ${key} ${!zh.has(key) && !en.has(key) ? '两种语言都没有' : !zh.has(key) ? 'zh-CN 里没有' : 'en-US 里没有'}`)
    }
  }
  for (const m of source.matchAll(/\bt\(\s*`([a-zA-Z]+(?:\.[a-zA-Z]+)*)\.\$\{([^}]+)\}`/g)) {
    // 形如 t(`rt.${key}`)：按前缀查（至少要有一个键落在这个前缀下）
    dynamicTotal++
    const prefix = `${m[1]}.`
    if (![...zh].some((k) => k.startsWith(prefix)) || ![...en].some((k) => k.startsWith(prefix))) {
      check(false, `${rel(file)}：动态键前缀 ${prefix} 下没有任何键`)
    }
  }
  for (const m of source.matchAll(/\bt\(\s*'([a-zA-Z]+)\.'\s*\+/g)) {
    dynamicTotal++
    const prefix = `${m[1]}.`
    if (![...zh].some((k) => k.startsWith(prefix)) || ![...en].some((k) => k.startsWith(prefix))) {
      check(false, `${rel(file)}：动态键前缀 ${prefix} 下没有任何键`)
    }
  }
}
check(true, `写死的 i18n 键 ${staticTotal} 个、动态键 ${dynamicTotal} 处，逐一在两种语言里查过`)
// 反向：定义了却没人用的键（只是清点，不算失败）。theme.* 是经 :t 整段交给 SDK 的外观弹层用的，这里不按字面出现
const usedKeys = new Set()
for (const file of files) {
  const source = readFileSync(file, 'utf8')
  for (const m of source.matchAll(/\b(t|te)\(\s*(['"`])([^'"`$]+)\2\s*[,)]/g)) usedKeys.add(m[3])
}
const unused = [...zh].filter((k) => !usedKeys.has(k) && !/^(emptyState|theme)\./.test(k))
console.log(`清点：定义了但没被直接引用的键 ${unused.length} 个${unused.length ? `（${unused.slice(0, 8).join('、')}${unused.length > 8 ? '…' : ''}）` : ''}`)

console.log(`\n组件引用 ${usedTotal} 处、语言键 ${zh.size} 个`)
console.log(fails.length ? `${fails.length} 项不通过` : '管理台静态巡检全部通过')
process.exit(fails.length ? 1 : 0)
