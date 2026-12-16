// 订阅条件模型的静态核对（不用起服务端、不用浏览器，一秒跑完）：
//   node scripts/filter-model-check.mjs
//
// 管理台的 src/api/subscriptionFilter.ts 与服务端的 SubscriptionFilter.java 是同一套语义的两份实现：线上的 filter
// （JSON 文本）↔ 表单模型，以及表单交回去的条件得是服务端的规范形（去空、去重、排序——同条件的 hash 才相同）。
// 两边的单测各测各的，谁也不知道对面改了没有。这里钉四件事：
//   1. 解析的边界：JSON 文本 / 对象 / 坏 JSON / 数组 / 标量 / 空——不是对象的一律当「没有条件」，不让一行坏数据弄挂整页；
//   2. 往返：线上 filter → 表单 → 交回去的条件，规范形的每一条规矩各有一条（与服务端 normalize 同口径）；
//   3. 与 Java 交叉核对：把 Java 单测里「原始输入 → 规范形」的用例原样搬过来喂给 TS 这一份，逐条比对；
//      另有三份条件连 sha256 都对上服务端算出来的值（规范文本逐字节相同）；
//   4. 上限常量、范围判定、列表里的描述文案、表单校验的边界。
// 任一项不通过 → exit 1。需要 Node ≥ 22.6（直接 import TS 源文件做类型擦除，同 component-check.mjs）。
import { createHash } from 'node:crypto'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const fails = []
const check = (ok, msg) => { console.log(`${ok ? 'PASS' : 'FAIL'}  ${msg}`); if (!ok) fails.push(msg) }
const brief = (s, n = 88) => (s.length > n ? `${s.slice(0, n - 1)}…` : s)
const deep = (a, b) => JSON.stringify(a) === JSON.stringify(b)

let M
try {
  M = await import(pathToFileURL(join(ROOT, 'src/api/subscriptionFilter.ts')).href)
} catch (e) {
  console.log(`FAIL  import src/api/subscriptionFilter.ts 失败：${String(e).slice(0, 200)}`)
  process.exit(1)
}
const {
  FILTER_LIMITS, emptyModel, newCondRow, parseFilter, modelFromFilter, filterFromModel, isAnyRow,
  isFilterEmpty, filterSignature, hasScope, describeEntry, describeFilter, validateModel,
} = M

/** 线上的 filter（JSON 文本或对象）→ 表单模型 → 交回去的条件。 */
const roundTrip = (raw) => filterFromModel(modelFromFilter(raw))
/** 规范文本：顶层键排序后的 JSON（比较用，与书写时的键序无关）。 */
const sigOf = (value) => filterSignature(typeof value === 'string' ? JSON.parse(value) : value)
/** 线上 filter 走一遍表单之后的规范文本。 */
const canon = (raw) => sigOf(roundTrip(raw))
const text = (raw) => (typeof raw === 'string' ? raw : JSON.stringify(raw))

// ---------------------------------------------------------------- 1. 解析：不是对象的一律当「没有条件」
const obj = { groups: [{ id: 'x' }] }
check(deep(parseFilter('{"chats":["a"],"keyword":"k"}'), { chats: ['a'], keyword: 'k' }), 'parseFilter：JSON 文本 → 解析后的对象')
check(parseFilter(obj) === obj, 'parseFilter：已经是对象的原样返回（同一个引用）')
check(deep(parseFilter('{}'), {}), 'parseFilter：空对象 → 没有条件')
check(deep(parseFilter('{not json'), {}), 'parseFilter：坏 JSON → 没有条件，不抛错')
for (const [label, raw] of [
  ['数组', ['chats']], ['数组（JSON 文本）', '["chats"]'], ['数字', 5], ['数字（JSON 文本）', '5'],
  ['字符串', 'x'], ['JSON 字符串字面量', '"abc"'], ['布尔', true], ['JSON 的 null 文本', 'null'],
  ['null', null], ['undefined', undefined],
]) {
  check(deep(parseFilter(raw), {}), `parseFilter：${label} → 没有条件（{}）`)
}

// ---------------------------------------------------------------- 2. 往返：交回去的条件必须是服务端的规范形
check(canon('{"chats":[],"keyword":"","groups":[],"contacts":[],"accounts":[],"senders":[],"type_codes":[]}') === '{}',
  '去空：空数组 / 空串的键不落 → {}')
check(canon('{"chats":["","  "],"senders":[null,true,{}]}') === '{}', '去空：列表里的空白项、非字符串项不落 → {}')
check(deep(roundTrip('{"chats":["a","a","b"]}').chats, ['a', 'b']), '列表去重：["a","a","b"] → ["a","b"]')
check(deep(roundTrip('{"chats":[" a ","a"]}').chats, ['a']), '列表去重：裁掉空白后相同的算一项')
check(roundTrip('{"groups":[{"name":"x"},{"name":"x"}]}').groups.length === 1, '整行去重：写了两次的同一条件只留一行')
check(deep(roundTrip('{"contacts":[{"name":"x","id":""},{"id":"  ","name":" x "}]}').contacts, [{ name: 'x' }]),
  '整行去重：键序 / 空白 / 空字段写法不同、意思相同的算一行')
check(deep(Object.keys(roundTrip('{"groups":[{"remark":"r","id":"i","name":"n"}]}').groups[0]), ['id', 'name', 'remark']),
  '每一项：只留写了的字段，固定 id / name / remark 的键序（与服务端规范形同序）')
check(deep(roundTrip('{"groups":[{"id":"","name":"  ","remark":"x"}]}').groups, [{ remark: 'x' }]), '每一项：留空的字段不进条件')
check(deep(roundTrip('{"contacts":[{"id":"  wxid_a  ","name":"\\t张三\\n"}]}').contacts, [{ id: 'wxid_a', name: '张三' }]),
  '每一项：字段裁掉首尾空白')
check(deep(roundTrip('{"type_codes":[25,"25",49]}').type_codes, ['25', '49']), '数值字面量：25 与 "25" 是同一项（归一成字符串）')
check(deep(roundTrip('{"contacts":[{"id":123}]}').contacts, [{ id: '123' }]), '数值字面量：条件里的 123 归一成 "123"')
check(deep(roundTrip('{"chats":[1,2]}').chats, ['1', '2']), '数值字面量：会话列表里的数字归一成字符串')
check(canon('{"include_revoked":true}') === '{}', 'include_revoked：true 是缺省，不落键')
check(canon('{"include_revoked":false}') === '{"include_revoked":false}', 'include_revoked：false 是真实条件，落键')
check(deep(roundTrip('{"groups":[{}],"contacts":[{},{"id":" "}],"accounts":[]}'), { groups: [{}], contacts: [{}] }),
  '全空的 [{}] 是「任意」，照留；[] 是没设条件，不落')
check(deep(roundTrip('{"groups":[]}'), {}), '条件数组是空的 → 这个键不落')
check(canon('{"keyword":"  订单  "}') === '{"keyword":"订单"}', '关键字裁掉首尾空白')
check(canon('{"foo":[1],"keyword":"k","nickname":"x"}') === '{"keyword":"k"}', '不认识的键不带回表单（服务端写入口就不收，库里只可能是历史脏数据）')
check(deep(filterFromModel(emptyModel()), {}), '空表单交回去的是 {}（全部消息）')
{
  // 表单模型 → 条件：行里带着没裁的空白、重复行、全空的行
  const m = emptyModel()
  m.groups.push({ ...newCondRow(), id: ' 1*@chatroom ' }, { ...newCondRow(), name: '包邮*' }, { ...newCondRow() })
  m.contacts.push({ ...newCondRow(), remark: '张总' }, { ...newCondRow(), id: ' x ', name: 'y', remark: '' },
    { ...newCondRow(), id: 'x', name: ' y ' })
  m.chats.push(' wxid_a ', 'wxid_a', '')
  m.accounts.push('wxid_a')
  m.senders.push('s1', 's1')
  m.typeCodes.push(1, '1', '49')
  m.keyword = '  订单  '
  m.includeRevoked = false
  check(sigOf(filterFromModel(m)) === sigOf({
    chats: ['wxid_a'], groups: [{ id: '1*@chatroom' }, { name: '包邮*' }, {}], contacts: [{ id: 'x', name: 'y' }, { remark: '张总' }],
    accounts: ['wxid_a'], senders: ['s1'], type_codes: ['1', '49'], keyword: '订单', include_revoked: false,
  }), '表单模型 → 条件：裁空白、去重、行按规范文本排序、数字归一，八个键各就各位')
}
{
  // 幂等：已经是规范形的条件再走一遍表单不变
  const messy = '{"senders":["s","s"],"type_codes":[49,"1"],"groups":[{"name":"包邮*"},{"id":"1*@chatroom"},{}],"keyword":" 订单 "}'
  check(canon(canon(messy)) === canon(messy), '往返是幂等的：规范形再走一遍表单不变')
  // 行的先后按规范文本排：与服务端（Java String.compareTo）同为 UTF-16 码元序
  const ids = roundTrip('{"groups":[{"id":"中"},{"id":"é"},{"id":"😀"},{"id":"b"},{"id":"B"},{"id":"ab"},{"id":"a b"},{"id":"A"}]}')
    .groups.map((e) => e.id)
  check(deep(ids, ['A', 'B', 'a b', 'ab', 'b', 'é', '中', '😀']), `条件行按规范文本排序，与服务端同为码元序（${ids.join(' < ')}）`)
}

// ---------------------------------------------------------------- 3. 与 Java 交叉核对
// 规范文本两边都算一遍：管理台走 roundTrip，服务端的规范形按 Java 用例里写的（或按服务端算法推得的）。
const F = 'SubscriptionFilterTest.'
const S = 'SubscriptionServiceTest.'
const I = 'SubscriptionDeliveryIntegrationTest.'

/** 一条 Java 用例：原始输入 → 交回去的条件，规范文本必须与服务端的规范形相同。 */
function javaCase(test, input, serverCanonical, { derived = false, shown } = {}) {
  const mine = canon(input)
  const theirs = sigOf(serverCanonical)
  const tag = derived ? '规范形按服务端算法推得' : 'Java 用例里写死的规范形'
  check(mine === theirs, `[Java] ${test}：${brief(shown ?? text(input))} → ${brief(theirs)}（${tag}）`
    + (mine === theirs ? '' : `\n       → 管理台算出来的是 ${mine}`))
  return mine === theirs
}
/** 两条写法不同的条件，服务端算出同一个规范形（Java 用例断言的是 hash 相等）。 */
function javaSame(test, one, two, serverCanonical, { derived = true } = {}) {
  const a = canon(one)
  const b = canon(two)
  const theirs = sigOf(serverCanonical)
  const tag = derived ? '规范形按服务端算法推得' : 'Java 用例里写死的规范形'
  check(a === theirs && b === theirs, `[Java] ${test}：两种写法同一个规范形 ${brief(theirs)}（${tag}）`
    + (a === theirs && b === theirs ? '' : `\n       → 管理台算出来的是 ${a} 与 ${b}`))
  return a === theirs && b === theirs
}

// ---- SubscriptionFilterTest（会话范围条件：只留写了的字段、固定键序、整行去重排序、数值字面量、[{}]）
javaCase(`${F}entriesKeepOnlyWrittenFieldsInAFixedKeyOrderAndSortAndDedupe`,
  '{"groups":[{"remark":"客户","name":"包邮*"},{"id":"1*@chatroom"},{"name":"包邮*","remark":"客户"},{},{"id":"  ","name":""}]}',
  '{"groups":[{"id":"1*@chatroom"},{"name":"包邮*","remark":"客户"},{}]}')
javaCase(`${F}numericLiteralsInEntriesAreNormalisedLikeListKeys`, '{"contacts":[{"id":123}]}', '{"contacts":[{"id":"123"}]}')
javaCase(`${F}emptyArraysAreDroppedButAnEmptyEntryMeansAny`, '{"groups":[],"contacts":[{}]}', '{"contacts":[{}]}')
check(canon('{"groups":[{}]}') !== '{}' && canon('{"groups":[{}]}') === '{"groups":[{}]}',
  `[Java] ${F}emptyArraysAreDroppedButAnEmptyEntryMeansAny：[{}] 与 {} 不是同一个条件（任意群聊 ≠ 全部会话）`)
javaSame(`${F}sameConditionsInAnotherWritingShareTheHash`,
  '{"chats":["b","a"],"contacts":[{"id":"x"},{"name":"y"}],"groups":[{"name":"z"}],"keyword":"k"}',
  '{"keyword":"k","groups":[{"name":"z"}],"contacts":[{"name":"y"},{"id":"x"}],"chats":["a","b"]}',
  '{"chats":["a","b"],"contacts":[{"id":"x"},{"name":"y"}],"groups":[{"name":"z"}],"keyword":"k"}')
{
  // 100 条群聊条件 + 一条 128 字符的模式：服务端放行、两个键都在；行按规范文本排（g0 < g1 < g10 < … < g99）
  const hundred = Array.from({ length: 100 }, (_, i) => `{"id":"g${i}"}`).join(',')
  const out = roundTrip(`{"groups":[${hundred}],"contacts":[{"name":"${'a'.repeat(128)}"}]}`)
  const ids = out.groups?.map((e) => e.id) ?? []
  check(out.groups?.length === 100 && out.contacts?.[0]?.name.length === 128 && ids[0] === 'g0' && ids[1] === 'g1'
    && ids[2] === 'g10' && ids[99] === 'g99' && new Set(ids).size === 100,
    `[Java] ${F}oneHundredEntriesAndA128CharPatternAreAccepted：100 条群聊条件 + 128 字符的模式照常带上（行序 ${ids[0]} < ${ids[1]} < ${ids[2]} < … < ${ids[99]}）`
    + (out.groups?.length === 100 ? '' : `\n       → 管理台算出来的是 ${brief(sigOf(out), 160)}`))
}
// ---- SubscriptionFilterTest 里只断言匹配、没写规范形文本的几份条件（规范形按服务端算法推得）
javaCase(`${F}parseRoundTripsEntriesAndTreatsScopeAsAndWithTheOtherKeys`,
  '{"chats":["c"],"groups":[{"id":"1*"},{"name":"包邮*"}],"contacts":[{}],"type_codes":["1"]}',
  '{"chats":["c"],"contacts":[{}],"groups":[{"id":"1*"},{"name":"包邮*"}],"type_codes":["1"]}', { derived: true })
javaCase(`${F}scopeKeysAreOrAmongThemselves`,
  '{"chats":["wxid_picked"],"groups":[{"name":"包邮*"}],"contacts":[{"remark":"张总"}]}',
  '{"chats":["wxid_picked"],"contacts":[{"remark":"张总"}],"groups":[{"name":"包邮*"}]}', { derived: true })
javaCase(`${F}fieldsInsideOneEntryAreAndWhileEntriesAreOr`,
  '{"accounts":["wxid_a"],"groups":[{"name":"包邮*","remark":"重点客户"}]}',
  '{"accounts":["wxid_a"],"groups":[{"name":"包邮*","remark":"重点客户"}]}', { derived: true })
javaCase(`${F}fieldsInsideOneEntryAreAndWhileEntriesAreOr`,
  '{"contacts":[{"id":"wxid_other"},{"name":"张*"}]}', '{"contacts":[{"id":"wxid_other"},{"name":"张*"}]}', { derived: true })
javaCase(`${F}accountsNarrowsWhoseNamesCount`, '{"accounts":["wxid_b"],"groups":[{"name":"客户*"}]}',
  '{"accounts":["wxid_b"],"groups":[{"name":"客户*"}]}', { derived: true })
javaCase(`${F}revokedAndKeywordStillApplyInsideTheScope`, '{"groups":[{}],"keyword":"order"}', '{"groups":[{}],"keyword":"order"}',
  { derived: true })
javaCase(`${F}revokedAndKeywordStillApplyInsideTheScope`, '{"groups":[{}],"include_revoked":false}',
  '{"groups":[{}],"include_revoked":false}', { derived: true })
javaCase(`${F}scopeMatchTellsWhichKindHitAndAllMeansUnscoped`, '{"chats":["c"],"groups":[{}],"contacts":[{"id":"f*"}]}',
  '{"chats":["c"],"contacts":[{"id":"f*"}],"groups":[{}]}', { derived: true })

// ---- SubscriptionServiceTest（列表键 / 关键字 / include_revoked 的规范化：这是 filter_hash 的根基）
javaSame(`${S}canonicalIsKeyOrderInsensitive`, '{"chats":["a","b"],"senders":["s"]}', '{"senders":["s"],"chats":["a","b"]}',
  '{"chats":["a","b"],"senders":["s"]}')
javaSame(`${S}canonicalDedupsAndSortsListValues`, '{"chats":["b","a","b"]}', '{"chats":["a","b"]}', '{"chats":["a","b"]}')
javaSame(`${S}canonicalDropsEmptyValues`, '{"chats":[],"keyword":""}', '{}', '{}')
javaSame(`${S}canonicalUnifiesNumericAndStringLiterals`, '{"type_codes":[25]}', '{"type_codes":["25"]}', '{"type_codes":["25"]}')
javaSame(`${S}canonicalFoldsExplicitTrueDefaultIntoEquivalentForm`, '{}', '{"include_revoked":true}', '{}')
javaCase(`${S}canonicalFoldsExplicitTrueDefaultIntoEquivalentForm`, '{"include_revoked":false}', '{"include_revoked":false}')
javaSame(`${S}filterHashIsSha256HexOfCanonicalText`, '{"chats":["b","a"],"keyword":"订单"}', '{"chats":["a","b"],"keyword":"订单"}',
  '{"chats":["a","b"],"keyword":"订单"}')
javaCase(`${S}createAppliesDefaultsAndSnapshotFields`, '{"chats":["c@chatroom"]}', '{"chats":["c@chatroom"]}')
javaCase(`${S}updateFilterRewritesFilterAndHashInPlaceWhenTheConditionChanged`, '{"chats":["c@chatroom"],"senders":["s"]}',
  '{"chats":["c@chatroom"],"senders":["s"]}')
javaCase(`${S}filterAcceptsKnownShapes`,
  '{"accounts":["a"],"chats":["c@chatroom"],"senders":["s"],"type_codes":["1","49"],"keyword":"k","include_revoked":false}',
  '{"accounts":["a"],"chats":["c@chatroom"],"include_revoked":false,"keyword":"k","senders":["s"],"type_codes":["1","49"]}',
  { derived: true })
javaCase(`${S}filterAcceptsKnownShapes`, '{"type_codes":[25]}', '{"type_codes":["25"]}', { derived: true })
javaCase(`${S}filterAcceptsKnownShapes`, '{"keyword":123}', '{"keyword":"123"}', { derived: true })

// ---- SubscriptionDeliveryIntegrationTest（真库上的触发 / 补扫 / 预览用例用的条件）
javaCase(`${I}scopeConditionsMatchThroughTheIngestHookUsingTheChatNameDirectory`, '{"groups":[{"name":"包邮*"}]}',
  '{"groups":[{"name":"包邮*"}]}', { derived: true })
javaCase(`${I}scopeConditionsMatchThroughTheIngestHookUsingTheChatNameDirectory`, '{"groups":[{"name":"另一个群"}]}',
  '{"groups":[{"name":"另一个群"}]}', { derived: true })
javaCase(`${I}scopeConditionsMatchThroughTheIngestHookUsingTheChatNameDirectory`, '{"contacts":[{"remark":"张总"}]}',
  '{"contacts":[{"remark":"张总"}]}', { derived: true })
javaCase(`${I}scopeConditionsMatchThroughTheIngestHookUsingTheChatNameDirectory`, '{"groups":[{}]}', '{"groups":[{}]}', { derived: true })
javaCase(`${I}scopeConditionsMatchThroughTheIngestHookUsingTheChatNameDirectory`,
  '{"chats":["t10it_stranger","t10it_plain@chatroom"]}', '{"chats":["t10it_plain@chatroom","t10it_stranger"]}', { derived: true })
javaCase(`${I}scopeConditionsMatchThroughTheIngestHookUsingTheChatNameDirectory`, '{"groups":[{}],"keyword":"订单"}',
  '{"groups":[{}],"keyword":"订单"}', { derived: true })
javaCase(`${I}scopeConditionsMatchThroughTheIngestHookUsingTheChatNameDirectory`, '{"accounts":["wxid_t10it_other"],"groups":[{}]}',
  '{"accounts":["wxid_t10it_other"],"groups":[{}]}', { derived: true })
javaCase(`${I}backstopSecondPhaseEnqueuesTheScopeMatchesTheHookDidNotMake`,
  '{"groups":[{"name":"包邮*"}],"contacts":[{"id":"t10it_stranger*"}],"keyword":"needle"}',
  '{"contacts":[{"id":"t10it_stranger*"}],"groups":[{"name":"包邮*"}],"keyword":"needle"}', { derived: true })
javaCase(`${I}editingASubscriptionTakesEffectOnTheNextMessageWithoutWaitingForTheScheduler`, '{"groups":[{"name":"还不存在*"}]}',
  '{"groups":[{"name":"还不存在*"}]}', { derived: true })
javaCase(`${I}editingASubscriptionTakesEffectOnTheNextMessageWithoutWaitingForTheScheduler`,
  '{"groups":[{"name":"包邮*"}],"contacts":[{"remark":"张总"}]}', '{"contacts":[{"remark":"张总"}],"groups":[{"name":"包邮*"}]}')
javaCase(`${I}editingASubscriptionTakesEffectOnTheNextMessageWithoutWaitingForTheScheduler`, '{"groups":[{"name":"另一个群"}]}',
  '{"groups":[{"name":"另一个群"}]}', { derived: true })
javaCase(`${I}previewListsWhatAScopeHitsAndOnlyCountsWhenUnscoped`, '{"chats":["t10it_stranger"],"contacts":[{"remark":"张总"}]}',
  '{"chats":["t10it_stranger"],"contacts":[{"remark":"张总"}]}', { derived: true })
javaCase(`${I}previewListsWhatAScopeHitsAndOnlyCountsWhenUnscoped`, '{"accounts":["wxid_t10it_other"],"groups":[{"name":"B 账号*"}]}',
  '{"accounts":["wxid_t10it_other"],"groups":[{"name":"B 账号*"}]}', { derived: true })

// ---- 逐字节：规范文本的 sha256 等于服务端 SubscriptionFilter.sha256Hex 算出来的值
// （2026-12-14 跑 SubscriptionServiceTest 时服务端日志里的三个 hash：{}、{"chats":["c@chatroom"]}、
//  {"chats":["c@chatroom"],"senders":["s"]}——键序、分隔符、有没有空格都对上了才会相等）
const sha256 = (s) => createHash('sha256').update(s, 'utf8').digest('hex')
for (const [input, hash] of [
  ['{}', '44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a'],
  ['{"chats":["c@chatroom"]}', 'c5a9fb4e18e30e9fe290e4f54c78a714d09ae86f82d328875d26db056492b2c9'],
  ['{"chats":["c@chatroom"],"senders":["s"]}', 'bd8449d71536f67213f2e37943c2a8aa311150e15f112c45653177a0b626dc3f'],
]) {
  const mine = sha256(canon(input))
  check(mine === hash, `[服务端 hash] ${input} → sha256 ${hash.slice(0, 12)}…（与 SubscriptionFilter.sha256Hex 的结果逐字节相同）`
    + (mine === hash ? '' : `\n       → 管理台的规范文本是 ${canon(input)}，sha256 ${mine.slice(0, 12)}…`))
}

// ---------------------------------------------------------------- 4. 上限常量 / 范围判定 / 规范文本
check(deep(FILTER_LIMITS, {
  listItems: 100, patternLength: 128, keywordLength: 64, nameLength: 64, webhookLength: 512,
  visibleSeconds: 86400, maxAttempts: 100, backoffBase: 3600,
}), '上限常量与服务端一致（列表 100 项 / 模式 128 / 关键字 64 / 名称 64 / 地址 512 / 86400 / 100 / 3600）')
for (const [label, f, expected] of [
  ['空条件', {}, false], ['只有关键字', { keyword: 'k' }, false], ['只有撤回', { include_revoked: false }, false],
  ['空数组', { groups: [], chats: [] }, false],
  ['选了会话', { chats: ['a'] }, true], ['任意群聊 [{}]', { groups: [{}] }, true], ['任意单聊 [{}]', { contacts: [{}] }, true],
  ['群聊条件', { groups: [{ name: '包邮*' }] }, true], ['联系人条件', { contacts: [{ remark: '张总' }] }, true],
]) {
  check(hasScope(f) === expected, `hasScope：${label} → ${expected ? '设了会话范围' : '全部会话'}`)
}
for (const [label, f, expected] of [
  ['空条件', {}, true], ['只有撤回', { include_revoked: false }, false], ['[{}]', { groups: [{}] }, false],
  ['只有关键字', { keyword: 'k' }, false], ['空表单交回去的条件', filterFromModel(emptyModel()), true],
]) {
  check(isFilterEmpty(f) === expected, `isFilterEmpty：${label} → ${expected ? '没有条件' : '有条件'}`)
}
for (const [label, row, expected] of [
  ['新的一行', newCondRow(), true], ['只有空白', { ...newCondRow(), id: ' ', remark: '  ' }, true],
  ['写了群名', { ...newCondRow(), name: 'x' }, false], ['写了备注', { ...newCondRow(), remark: 'x' }, false],
]) {
  check(isAnyRow(row) === expected, `isAnyRow：${label} → ${expected ? '任意' : '有条件'}`)
}
check(filterSignature({ chats: ['a'], keyword: 'k' }) === filterSignature({ keyword: 'k', chats: ['a'] }),
  'filterSignature：与键的书写顺序无关')
{
  const one = emptyModel()
  one.groups.push({ ...newCondRow(), id: 'b' }, { ...newCondRow(), id: 'a' }, { ...newCondRow(), name: 'x' })
  const two = emptyModel()
  two.groups.push({ ...newCondRow(), name: 'x' }, { ...newCondRow(), id: 'a' }, { ...newCondRow(), id: 'b' })
  check(sigOf(filterFromModel(one)) === sigOf(filterFromModel(two)), 'filterSignature：与条件行的书写顺序无关')
  check(filterSignature({ chats: ['a'] }) !== filterSignature({ chats: ['a'], keyword: 'k' }), 'filterSignature：多一个键就是另一份条件')
}
check(newCondRow().key !== newCondRow().key, 'newCondRow：每一行的 key 都不一样（v-for 的稳定标识）')
check(deep(emptyModel(), {
  chats: [], groups: [], contacts: [], accounts: [], senders: [], typeCodes: [], keyword: '', includeRevoked: true,
}), 'emptyModel：什么都还没设，撤回消息缺省包含')

// ---------------------------------------------------------------- 5. 列表里的描述：一条条件一个标签
const ZH = {
  anyGroup: '任意群聊', anyContact: '任意单聊', and: '且', groupKind: '群聊', contactKind: '联系人',
  groupFields: ['群 ID', '群名', '群备注'], contactFields: ['ID', '昵称', '备注'],
  chats: '会话', accounts: '账号', senders: '发送者', types: '类型', keyword: '关键字', noRevoked: '不含已撤回',
  more: (n) => `等 ${n} 个`, named: 3,
}
const parts = (f, nameOf) => describeFilter(f, ZH, nameOf)
check(typeof ZH.more === 'function' && ZH.more(2) === '等 2 个', 'labels.more 是函数：数字由调用方带进文案（i18n 在 t() 里就填占位符）')
check(describeEntry({ name: '张*' }, ZH.contactFields, ZH) === '昵称 张*', 'describeEntry：一项条件写成「字段名 模式」')
check(describeEntry({ id: 'x@chatroom', remark: '客户' }, ZH.groupFields, ZH) === '群 ID x@chatroom 且 群备注 客户',
  'describeEntry：同一行里的几个字段用「且」连')
check(describeEntry({ id: 'i', name: 'n', remark: 'r' }, ZH.groupFields, ZH) === '群 ID i 且 群名 n 且 群备注 r',
  'describeEntry：三个字段的先后固定为 ID、名称、备注')
check(describeEntry({}, ZH.groupFields, ZH) === '', 'describeEntry：整行留空时不产出文字（「任意」的文案由调用方给）')
check(deep(parts({}), []), 'describeFilter：没有条件 → 没有标签')
check(deep(parts({ chats: ['wxid_a', 'wxid_b'] }), [{ kind: 'chats', text: '会话：wxid_a、wxid_b' }]), 'describeFilter：选中的会话并成一段')
check(deep(parts({ chats: ['wxid_a', 'wxid_b'] }, (u) => ({ wxid_a: '张总', wxid_b: '张三' })[u]), [{ kind: 'chats', text: '会话：张总、张三' }]),
  'describeFilter：nameOf 把用户名换成显示名')
check(deep(parts({ chats: ['wxid_a'] }, () => ''), [{ kind: 'chats', text: '会话：wxid_a' }]), 'describeFilter：查不到名字（nameOf 回空串）就显示用户名')
check(deep(parts({ groups: [{ id: '1*@chatroom' }, { name: '包邮*', remark: '客户' }] }), [
  { kind: 'groups', text: '群聊：群 ID 1*@chatroom' },
  { kind: 'groups', text: '群聊：群名 包邮* 且 群备注 客户' },
]), 'describeFilter：一条群聊条件一个标签，前面冠上「群聊：」')
check(deep(parts({ contacts: [{ remark: '张总' }, { id: 'wxid_b' }] }), [
  { kind: 'contacts', text: '联系人：备注 张总' },
  { kind: 'contacts', text: '联系人：ID wxid_b' },
]), 'describeFilter：一条联系人条件一个标签，前面冠上「联系人：」')
check(deep(parts({ groups: [{}] }), [{ kind: 'groups', text: '群聊：任意群聊' }]), 'describeFilter：整行留空的群聊条件显示「任意群聊」')
check(deep(parts({ contacts: [{}] }), [{ kind: 'contacts', text: '联系人：任意单聊' }]), 'describeFilter：整行留空的联系人条件显示「任意单聊」')
check(deep(parts({ contacts: [{ id: 'a' }, { id: 'b' }, { id: 'c' }, { id: 'd' }] }), [
  { kind: 'contacts', text: '联系人：ID a' }, { kind: 'contacts', text: '联系人：ID b' },
  { kind: 'contacts', text: '联系人：ID c' }, { kind: 'contacts', text: '等 1 个' },
]), 'describeFilter：条件超过 named 条，前 named 条各一个标签，其余并成「等 N 个」')
check(deep(parts({ groups: [{ id: 'a' }, { id: 'b' }, { id: 'c' }] }).map((p) => p.text),
  ['群聊：群 ID a', '群聊：群 ID b', '群聊：群 ID c']), 'describeFilter：恰好 named 条时不出现「等 N 个」')
check(deep(parts({ chats: ['a', 'b', 'c', 'd', 'e'] }), [{ kind: 'chats', text: '会话：a、b、c（等 2 个）' }]),
  'describeFilter：会话超过 named 个，其余并成「（等 N 个）」')
check(deep(parts({ senders: ['s1', 's2'], keyword: 'k' }), [
  { kind: 'senders', text: '发送者：s1、s2' }, { kind: 'keyword', text: '关键字：k' },
]), 'describeFilter：没设会话范围时不出现会话范围的标签')
check(deep(parts({ accounts: ['wxid_a'], type_codes: ['1', '49'], include_revoked: false }), [
  { kind: 'accounts', text: '账号：wxid_a' }, { kind: 'types', text: '类型：1、49' }, { kind: 'revoked', text: '不含已撤回' },
]), 'describeFilter：账号 / 类型 / 撤回各一段')
{
  const all = parts({
    type_codes: ['1'], include_revoked: false, keyword: 'k', senders: ['s'], accounts: ['wxid_a'],
    contacts: [{ id: 'f' }], groups: [{ name: 'g' }], chats: ['c'],
  })
  check(deep(all.map((p) => p.kind), ['chats', 'groups', 'contacts', 'accounts', 'senders', 'types', 'keyword', 'revoked']),
    `describeFilter：段的先后固定为 会话 → 群聊 → 联系人 → 账号 → 发送者 → 类型 → 关键字 → 撤回（实际 ${all.map((p) => p.kind).join(' → ')}）`)
}
check(describeFilter({ groups: [{ id: 'a' }, { id: 'b' }, { id: 'c' }, { id: 'd' }] }, { ...ZH, named: undefined }).length === 4,
  'describeFilter：labels 没给 named 时缺省点名 3 条')

// ---------------------------------------------------------------- 6. 表单校验：与服务端 10604 / 10102 同一组上限
const WORDS = { chats: '会话', cond: '条件' }
const issue = (key, params) => ({ key, params })
const modelWith = (patch) => ({ ...emptyModel(), ...patch })
const rows = (n, make = (i) => ({ id: `g${i}` })) => Array.from({ length: n }, (_, i) => ({ ...newCondRow(), ...make(i) }))
const names = (n, prefix = 'c') => Array.from({ length: n }, (_, i) => `${prefix}${i}`)

check(deep(validateModel(emptyModel(), WORDS), []), 'validateModel：空表单没有问题')
check(deep(validateModel(modelWith({ chats: names(100) }), WORDS), []), 'validateModel：会话恰好 100 个 → 通过')
check(deep(validateModel(modelWith({ chats: names(101) }), WORDS), [issue('sub.listTooMany', { what: '会话', n: 100 })]),
  'validateModel：会话 101 个 → 提示「会话最多 100 项」')
check(deep(validateModel(modelWith({ groups: rows(100), contacts: rows(100, (i) => ({ name: 'c' + i })) }), WORDS), []),
  'validateModel：群聊 / 联系人条件各恰好 100 条 → 通过')
check(deep(validateModel(modelWith({ groups: rows(101) }), WORDS), [issue('sub.listTooMany', { what: '条件', n: 100 })]),
  'validateModel：群聊条件 101 条 → 提示「条件最多 100 项」')
check(deep(validateModel(modelWith({ contacts: rows(101) }), WORDS), [issue('sub.listTooMany', { what: '条件', n: 100 })]),
  'validateModel：联系人条件 101 条 → 提示「条件最多 100 项」')
check(deep(validateModel(modelWith({
  accounts: names(100, 'a'), senders: names(100, 's'), typeCodes: names(100, 't'),
}), WORDS), []), 'validateModel：账号 / 发送者 / 类型各恰好 100 项 → 通过')
check(deep(validateModel(modelWith({
  accounts: names(101, 'a'), senders: names(101, 's'), typeCodes: names(101, 't'),
}), WORDS), [
  issue('sub.listTooMany', { what: '条件', n: 100 }), issue('sub.listTooMany', { what: '条件', n: 100 }),
  issue('sub.listTooMany', { what: '条件', n: 100 }),
]), 'validateModel：账号 / 发送者 / 类型各 101 项 → 三条「条件最多 100 项」')
check(deep(validateModel(modelWith({
  groups: rows(1, () => ({ id: 'i'.repeat(128), name: 'n'.repeat(128), remark: 'r'.repeat(128) })),
}), WORDS), []), 'validateModel：模式恰好 128 个字符 → 通过')
check(deep(validateModel(modelWith({ groups: rows(1, () => ({ name: 'n'.repeat(129) })) }), WORDS),
  [issue('sub.patternTooLong', { n: 128 })]), 'validateModel：模式 129 个字符 → 提示「每一项最多 128 个字符」')
check(deep(validateModel(modelWith({
  groups: rows(1, () => ({ name: 'n'.repeat(129) })), contacts: rows(1, () => ({ remark: 'r'.repeat(129) })),
}), WORDS), [issue('sub.patternTooLong', { n: 128 }), issue('sub.patternTooLong', { n: 128 })]),
'validateModel：群聊、联系人两段各有一条超长 → 两条提示（一段最多记一条）')
check(deep(validateModel(modelWith({ groups: rows(2, () => ({ name: 'n'.repeat(129) })) }), WORDS),
  [issue('sub.patternTooLong', { n: 128 })]), 'validateModel：同一段里几条都超长只记一条')
check(deep(validateModel(modelWith({ groups: rows(1, () => ({ name: ' '.repeat(129) })) }), WORDS), []),
  'validateModel：129 个空格不算超长（服务端裁掉空白后是空的）')
check(deep(validateModel(modelWith({ groups: rows(1, () => ({ name: ` ${'n'.repeat(128)} ` })) }), WORDS), []),
  'validateModel：首尾空白不计入长度（裁掉后恰好 128）')
check(deep(validateModel(modelWith({ keyword: 'k'.repeat(64) }), WORDS), []), 'validateModel：关键字恰好 64 个字符 → 通过')
check(deep(validateModel(modelWith({ keyword: 'k'.repeat(65) }), WORDS), [issue('sub.keywordTooLong', { n: 64 })]),
  'validateModel：关键字 65 个字符 → 提示「关键字最多 64 个字符」')
check(deep(validateModel(modelWith({ keyword: ' '.repeat(65) }), WORDS), []), 'validateModel：65 个空格的关键字不算超长')
check(deep(validateModel(modelWith({
  chats: names(100), groups: rows(100), contacts: rows(1, () => ({ name: 'a'.repeat(128) })),
  accounts: names(100, 'a'), senders: names(100, 's'), typeCodes: names(100, 't'), keyword: 'k'.repeat(64),
}), WORDS), []), 'validateModel：每一样都顶着上限 → 通过（与服务端 oneHundredEntriesAndA128CharPatternAreAccepted 同口径）')

console.log(`\n${fails.length ? `${fails.length} 项不通过` : '订阅条件模型核对全部通过'}`)
process.exit(fails.length ? 1 : 0)
