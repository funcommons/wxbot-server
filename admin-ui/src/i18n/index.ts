import { createI18n } from 'vue-i18n'

const zh = {
  nav: { dashboard: '概览', chats: '聊天', subscriptions: '订阅', consumers: '消费者', tokens: 'Token 管理', tasks: '任务', messages: '消息', contacts: '通讯录', logout: '退出登录', langSwitch: 'English', langSwitchShort: 'EN', langTip: '切换到英文界面', menu: '打开导航菜单', expandNav: '展开侧栏', collapseNav: '收起侧栏', navMenu: '导航菜单', skipToMain: '跳到正文' },
  // 外观弹层（SDK 的 FcThemeSwitcher）的文案：经 :t 传进去，跟着界面语言切换
  theme: {
    title: '主题', trigger: '外观',
    section: { theme: '主题配色', brand: '品牌', locale: '语言' },
    light: '浅色', dark: '深色', reset: '恢复默认', 'reset-desc': '重置主题和品牌到默认配置',
    brandDesc: {
      ldx2: 'Apple 风格的大圆角 + 橙色主调', apple: 'Apple HIG 风格，系统蓝', google: 'Material Design 紫色',
      mchuan: 'B 端工程化蓝色', manyun: '海洋青绿，KPI 三档色', acme: 'Acme Blue 工程化基调',
      microsoft: 'Fluent Design 微软蓝', vonnex: 'Vonnex 绿色，玻璃质感',
    },
  },
  login: {
    title: 'wxbot-admin 登录',
    hint: '粘贴服务端 application.yml 中 wx-sync.admin-ui-token 配置的固定 Token。',
    staticToken: '固定 Admin Token',
    connect: '连接',
    invalid: '令牌无效或服务端不可达',
  },
  common: {
    create: '新建', edit: '编辑', delete: '删除', revoke: '作废', cancel: '取消', confirm: '确定',
    save: '保存', search: '搜索', loading: '加载中', copy: '复制', copied: '已复制', tip: '提示', retry: '重试', close: '关闭',
    total: '共 {n} 条', all: '全部', enabled: '启用', disabled: '停用', yes: '是', no: '否',
    showOnce: '凭据仅此一次展示，请立即复制保存',
    empty: '暂无数据',
  },
  // SDK 组件（FcEmpty / FcTable 的空态）按顶层键 emptyState.<type> 取文案
  emptyState: { empty: '暂无数据', noData: '暂无数据', error: '加载失败',
                processing: '处理中', search: '无搜索结果', 'no-result': '无匹配结果' },
  dash: {
    title: '概览',
    accounts: '注册账号', consumers: '消费者', subscriptions: '订阅', sessions: '累计消息会话',
    tasks: '累计任务', contacts: '联系人',
    tokenState: '登录令牌', tokenOk: '有效', tokenExpire: '约 {min} 分钟后过期', refreshNow: '刷新数据',
    batches: '最近摄入批次', startedAt: '开始时间', msgs: '消息数', inserted: '新增',
    merged: '合并', duration: '耗时(ms)', dedupTitle: '消息去重', dedupKey: '去重键',
    sources: '来源数', batch: '批次',
    updatedNow: '实时数据 · 刚刚更新', updatedAgo: '实时数据 · {n} 秒前更新', updatedAt: '实时数据 · {time} 更新',
    // 首屏取数失败：页面原地说明 + 重试（不另弹提示）
    loadFailed: '概览数据暂时取不到',
    // 入库趋势图（IngestTrend）
    trend: {
      title: '入库趋势', range: '近 {n} 天', summary: '近 {n} 天 · 共入库 {total} 条 · 日均 {avg} 条',
      inserted: '新入库', merged: '重复合并', received: '收到消息', batches: '批次', failed: '失败 {n}',
      failedBatches: '失败批次', chart: '图表', table: '表格', viewToggle: '趋势图的显示方式', day: '日期', today: '今天',
      empty: '这段时间没有上报批次', peak: '单日最多 {n} 条（{day}）',
      chartLabel: '：共入库 {total} 条，日均 {avg} 条，{peak}。',
      chartHint: '按左右方向键逐日查看，或切到表格视图。',
      dayReadout: '{date}：新入库 {inserted} 条，重复合并 {merged} 条，批次 {batches}，失败 {failed}',
      unavailable: '入库趋势暂时取不到数据',
    },
  },
  contact: {
    title: '通讯录', tabContacts: '联系人', tabGroups: '群与成员',
    username: '用户名', nickname: '昵称', remark2: '备注', alias: '微信号', source: '来源', rowId: '记录 ID',
    avatar: '头像', members: '成员', viewMembers: '查看成员', membersOf: '群成员：{group}', owner: '群主',
    searchPh: '搜索 用户名 / 别名 / 昵称 / 备注',
  },
  sub: {
    title: '订阅管理', create: '新建订阅', consumerId: '消费者', name: '名称',
    deliveryMode: '投递模式', webhookUrl: 'Webhook URL', filterJson: '过滤条件（JSON 对象）',
    visibleSeconds: '可见性租约(秒)', maxAttempts: '最大尝试', backoffBase: '退避基数(秒)',
    orderMode: '顺序模式', enabled: '状态', filter: '过滤条件', alreadyExists: '该订阅已存在（幂等返回）',
    createdOk: '订阅已创建', updatedOk: '订阅已更新', deletedOk: '订阅已删除',
    poll: 'POLL 拉取', webhook: 'WEBHOOK 推送', enabledOf: '启用订阅 {name}',
    delete: '删除订阅', deleteConfirm: '删除订阅「{name}」？未投递的消息不会再派发给它。',
    filterJsonInvalid: '过滤条件不是合法的 JSON 对象',
  },
  cons: {
    title: '消费者管理', create: '新建消费者', name: '名称', enablePoll: '启用 POLL',
    enableWebhook: '启用 WEBHOOK', webhookUrl: 'Webhook URL', remark: '备注',
    pollToken: 'POLL Token', webhookSecret: 'Webhook Secret', createdOk: '消费者已创建',
    deletedOk: '消费者已删除', delete: '删除消费者',
    deleteConfirm: '删除消费者「{name}」？它的拉取令牌与 Webhook 签名密钥随之失效。',
  },
  tok: {
    title: 'Token 管理', accounts: '账号令牌', regCodes: '注册码',
    account: '账号', wxid: 'wxid', hostname: '主机', lastSeen: '最近心跳', createdAt: '创建时间',
    issueToken: '签发令牌', register: '注册账号', wxidPh: '不填则与账号名相同',
    ttl: '有效期', ttl7d: '7 天', ttl30d: '30 天', ttl90d: '90 天',
    tokenIssued: '令牌已签发（仅此一次展示）', accessToken: 'Access Token', refreshToken: 'Refresh Token',
    accountDeleted: '账号已删除', label: '备注', preBind: '预绑定账号（可空）',
    expiresHours: '有效小时数（缺省 24）', codeIssued: '注册码已签发（仅此一次展示）',
    regCode: '注册码', expiresAt: '过期时间', usedBy: '使用账号', usedAt: '使用时间',
    revokedOk: '注册码已作废', issuedAt: '签发时间',
    registerOk: '账号已注册：{account}', deleteAccount: '删除账号',
    deleteAccountConfirm: '删除账号 {account}？它名下的令牌全部作废，wxbot-helper 需要重新注册。',
    revokeCode: '作废注册码', revokeCodeConfirm: '作废注册码 #{id}？作废后不能再用于注册。',
    codeActive: '有效', codeUsed: '已使用', codeExpired: '已过期', codeRevoked: '已作废',
  },
  col: {
    id: 'ID', actions: '操作', status: '状态', name: '名称', mode: '模式', value: '值', remark: '备注',
  },
  dlv: {
    title: '投递', titleOf: '投递明细：{name}', requeueDead: '死信重排', redeliver: '重投',
    responseCode: '响应码', redeliverOk: '已重投（新投递行生成）', requeueOk: '已重排 {n} 条死信',
    redeliverConfirm: '重投这条消息？消费者会再收到一次。', requeueConfirm: '把这个订阅的全部死信重新入队？',
  },
  task: {
    title: '任务管理', type: '类型', target: '目标', attempts: '尝试', payload: '载荷',
    runs: '执行历史', runsTitle: '执行历史：任务 {id}', reset: '重置', cancelOk: '任务已取消',
    resetOk: '任务已重置回 PENDING', error: '错误', result: '结果',
    cancel: '取消', cancelConfirm: '取消任务 #{id}？', resetConfirm: '重置任务 #{id}？它会重新派发给 wxbot-helper 执行。',
  },
  msg: {
    title: '消息浏览', chatId: '会话 ID', displayName: '显示名', isGroup: '群聊',
    messageCount: '消息数', ofChat: '消息：{chat}', time: '时间', sender: '发送者',
    type: '类型', body: '内容', loadMore: '加载更多', noMore: '没有更多了',
    searchPh: '搜索消息内容（回车）', searchingAs: '内容含「{q}」',
  },
  chatv: {
    searchPh: '搜索会话 / 摘要 / 发送者', kindAll: '全部', kindGroups: '群聊', kindDirect: '单聊',
    loaded: '已载 {n} 条', loadingMore: '加载中…', noMore: '没有更多会话了',
    noChat: '该账号暂无消息会话', allAccounts: '全部账号',
    emptyPick: '← 从左侧选择一个会话', refresh: '刷新', back: '返回会话列表',
    pickAccount: '发送前请先在左栏顶部选择账号（这个会话还没有归属账号）', noMessages: '还没有消息', history: '历史消息 {n} 条',
    detailTitle: '会话详情', noMembers: '成员信息不可用',
    yesterday: '昨天', weekday: '星期{d}', monthDay: '{m}月{d}日', monthDayTime: '{m}月{d}日 {hm}',
    loadingEarlier: '加载更早的消息…', noEarlier: '没有更早的消息了', loadEarlier: '加载更早',
    toBottom: '回到底部', revoked: '（已撤回）', msgTitle: '消息详情', contactTitle: '联系人',
    stranger: '联系人库中无此用户（可能是陌生会话）',
    composerPh: '输入消息...（Enter 发送，Shift+Enter 换行；经 wxbot-helper OCR 发送）',
    composerPhMobile: '输入消息…',
    sessionList: '会话列表', messages: '消息记录', composerLabel: '消息输入框', viewContact: '查看联系人 {name}',
    kindLabel: '会话类型', serverId: '服务端 ID', sourceN: '来源 {n}', viewContactBtn: '查看联系人',
    sendTo: '发送给 {to}（SEND_MESSAGE 任务）', sendingTo: '正在提交给 {to} …',
    send: '发送', sending: '发送中…',
    sentAsEcho: '已受理发送任务 #{id}，由 wxbot-helper OCR 执行，回执稍后出现在消息流',
    sendFail: '发送任务提交失败：{msg}', taskState: '发送任务 #{id}：{status}',
  },
  ph: { image: '图片', voice: '语音', video: '视频', emoji: '动画表情', location: '位置', card: '链接/文件' },
  err: { reqFail: '请求失败', connFail: '无法连接服务端', kicked: '令牌已失效，请重新登录',
         badResponse: '服务端返回了无法识别的内容', closed: '连接已断开，请重试', timeout: '请求超时，请重试' },
  rt: { live: '实时', connecting: '连接中', offline: '未连接',
        tipLive: '实时通道已连接（WebSocket）：新消息、任务与投递状态变化会自动刷新',
        tipConnecting: '实时通道正在重连', tipOffline: '实时通道未连接：点击重连（期间请求走 HTTP）' },
}

const en = {
  nav: { dashboard: 'Dashboard', chats: 'Chats', subscriptions: 'Subscriptions', consumers: 'Consumers', tokens: 'Token Mgmt', tasks: 'Tasks', messages: 'Messages', contacts: 'Contacts', logout: 'Sign out', langSwitch: '中文', langSwitchShort: '中', langTip: 'Switch to Chinese', menu: 'Open navigation menu', expandNav: 'Expand sidebar', collapseNav: 'Collapse sidebar', navMenu: 'Navigation menu', skipToMain: 'Skip to main content' },
  theme: {
    title: 'Theme', trigger: 'Appearance',
    section: { theme: 'Color Scheme', brand: 'Brand', locale: 'Language' },
    light: 'Light', dark: 'Dark', reset: 'Reset', 'reset-desc': 'Reset theme and brand to defaults',
    brandDesc: {
      ldx2: 'Apple-inspired, large radii and an orange accent', apple: 'Apple HIG style, system blue',
      google: 'Material Design purple', mchuan: 'Engineering blue for back-office apps',
      manyun: 'Ocean teal with three KPI colors', acme: 'Acme blue, built for engineering',
      microsoft: 'Fluent Design, Microsoft blue', vonnex: 'Vonnex green with a glass effect',
    },
  },
  login: {
    title: 'wxbot-admin Sign in',
    hint: 'Paste the fixed token configured as wx-sync.admin-ui-token in the server application.yml.',
    staticToken: 'Fixed Admin Token',
    connect: 'Connect',
    invalid: 'Token invalid or server unreachable',
  },
  common: {
    create: 'Create', edit: 'Edit', delete: 'Delete', revoke: 'Revoke', cancel: 'Cancel', confirm: 'OK',
    save: 'Save', search: 'Search', loading: 'Loading', copy: 'Copy', copied: 'Copied', tip: 'Tip', retry: 'Retry', close: 'Close',
    total: '{n} items', all: 'All', enabled: 'Enabled', disabled: 'Disabled', yes: 'Yes', no: 'No',
    showOnce: 'Shown once only — copy and store it now',
    empty: 'No data',
  },
  emptyState: { empty: 'No data', noData: 'No data', error: 'Failed to load',
                processing: 'Processing', search: 'No search results', 'no-result': 'No matches' },
  dash: {
    title: 'Dashboard',
    accounts: 'Accounts', consumers: 'Consumers', subscriptions: 'Subscriptions', sessions: 'Chat sessions',
    tasks: 'Total tasks', contacts: 'Contacts',
    tokenState: 'Session token', tokenOk: 'Valid', tokenExpire: 'Expires in ~{min} min', refreshNow: 'Refresh data',
    batches: 'Recent ingest batches', startedAt: 'Started', msgs: 'Msgs', inserted: 'Inserted',
    merged: 'Merged', duration: 'Duration (ms)', dedupTitle: 'Message dedup', dedupKey: 'Dedup key',
    sources: 'Sources', batch: 'Batch',
    updatedNow: 'Live · updated just now', updatedAgo: 'Live · updated {n}s ago', updatedAt: 'Live · updated {time}',
    // First load failed: said in place, with a retry (no toast on top)
    loadFailed: 'Dashboard data is unavailable right now',
    // Ingest trend chart (IngestTrend)
    trend: {
      title: 'Ingest trend', range: 'Last {n} days', summary: 'Last {n} days · {total} inserted · {avg} a day',
      inserted: 'Inserted', merged: 'Duplicates', received: 'Received', batches: 'Batches', failed: '{n} failed',
      failedBatches: 'Failed batches', chart: 'Chart', table: 'Table', viewToggle: 'How the trend is shown',
      day: 'Date', today: 'Today',
      empty: 'No batches were reported in this period', peak: 'peak {n} on {day}',
      chartLabel: ': {total} inserted, {avg} a day, {peak}.',
      chartHint: 'Use the left and right arrow keys to read it day by day, or switch to the table view.',
      dayReadout: '{date}: {inserted} inserted, {merged} duplicates, {batches} batches, {failed} failed',
      unavailable: 'Ingest trend is unavailable right now',
    },
  },
  contact: {
    title: 'Contacts', tabContacts: 'Contacts', tabGroups: 'Groups & members',
    username: 'Username', nickname: 'Nickname', remark2: 'Remark', alias: 'WeChat ID', source: 'Source', rowId: 'Row ID',
    avatar: 'Avatar', members: 'Members', viewMembers: 'View members', membersOf: 'Members: {group}', owner: 'Owner',
    searchPh: 'Search username / alias / nickname / remark',
  },
  sub: {
    title: 'Subscriptions', create: 'New subscription', consumerId: 'Consumer', name: 'Name',
    deliveryMode: 'Delivery mode', webhookUrl: 'Webhook URL', filterJson: 'Filter (JSON object)',
    visibleSeconds: 'Visibility timeout (s)', maxAttempts: 'Max attempts', backoffBase: 'Backoff base (s)',
    orderMode: 'Order mode', enabled: 'Status', filter: 'Filter', alreadyExists: 'Already exists (idempotent)',
    createdOk: 'Subscription created', updatedOk: 'Subscription updated', deletedOk: 'Subscription deleted',
    poll: 'POLL pull', webhook: 'WEBHOOK push', enabledOf: 'Enable subscription {name}',
    delete: 'Delete subscription', deleteConfirm: 'Delete subscription "{name}"? Undelivered messages will no longer be dispatched to it.',
    filterJsonInvalid: 'The filter is not a valid JSON object',
  },
  cons: {
    title: 'Consumers', create: 'New consumer', name: 'Name', enablePoll: 'Enable POLL',
    enableWebhook: 'Enable WEBHOOK', webhookUrl: 'Webhook URL', remark: 'Remark',
    pollToken: 'POLL Token', webhookSecret: 'Webhook Secret', createdOk: 'Consumer created',
    deletedOk: 'Consumer deleted', delete: 'Delete consumer',
    deleteConfirm: 'Delete consumer "{name}"? Its poll token and webhook secret stop working.',
  },
  tok: {
    title: 'Token Mgmt', accounts: 'Account tokens', regCodes: 'Reg codes',
    account: 'Account', wxid: 'wxid', hostname: 'Host', lastSeen: 'Last seen', createdAt: 'Created',
    issueToken: 'Issue token', register: 'Register account', wxidPh: 'Defaults to the account name',
    ttl: 'TTL', ttl7d: '7 days', ttl30d: '30 days', ttl90d: '90 days',
    tokenIssued: 'Token issued (shown once)', accessToken: 'Access Token', refreshToken: 'Refresh Token',
    accountDeleted: 'Account deleted', label: 'Label', preBind: 'Pre-bind account (optional)',
    expiresHours: 'Valid for (hours, default 24)', codeIssued: 'Reg code issued (shown once)',
    regCode: 'Reg code', expiresAt: 'Expires', usedBy: 'Used by', usedAt: 'Used at',
    revokedOk: 'Reg code revoked', issuedAt: 'Issued at',
    registerOk: 'Account registered: {account}', deleteAccount: 'Delete account',
    deleteAccountConfirm: 'Delete account {account}? All of its tokens are revoked and wxbot-helper has to register again.',
    revokeCode: 'Revoke reg code', revokeCodeConfirm: 'Revoke reg code #{id}? It can no longer be used to register.',
    codeActive: 'Active', codeUsed: 'Used', codeExpired: 'Expired', codeRevoked: 'Revoked',
  },
  col: {
    id: 'ID', actions: 'Actions', status: 'Status', name: 'Name', mode: 'Mode', value: 'Value', remark: 'Remark',
  },
  dlv: {
    title: 'Deliveries', titleOf: 'Deliveries: {name}', requeueDead: 'Requeue dead', redeliver: 'Redeliver',
    responseCode: 'Resp code', redeliverOk: 'Redelivered (new delivery row)', requeueOk: 'Requeued {n} dead letters',
    redeliverConfirm: 'Redeliver this message? The consumer will receive it again.',
    requeueConfirm: 'Requeue all dead-letter deliveries of this subscription?',
  },
  task: {
    title: 'Tasks', type: 'Type', target: 'Target', attempts: 'Attempts', payload: 'Payload',
    runs: 'Runs', runsTitle: 'Runs: task {id}', reset: 'Reset', cancelOk: 'Task cancelled',
    resetOk: 'Task reset to PENDING', error: 'Error', result: 'Result',
    cancel: 'Cancel', cancelConfirm: 'Cancel task #{id}?', resetConfirm: 'Reset task #{id}? It will be dispatched to wxbot-helper again.',
  },
  msg: {
    title: 'Messages', chatId: 'Chat ID', displayName: 'Display name', isGroup: 'Group',
    messageCount: 'Count', ofChat: 'Messages: {chat}', time: 'Time', sender: 'Sender',
    type: 'Type', body: 'Body', loadMore: 'Load more', noMore: 'No more',
    searchPh: 'Search message body (Enter)', searchingAs: 'Body contains "{q}"',
  },
  chatv: {
    searchPh: 'Search chats / summary / sender', kindAll: 'All', kindGroups: 'Groups', kindDirect: 'Direct',
    loaded: '{n} loaded', loadingMore: 'Loading…', noMore: 'No more chats',
    noChat: 'No message chats for this account', allAccounts: 'All accounts',
    emptyPick: '← Pick a chat on the left', refresh: 'Refresh', back: 'Back to chats',
    pickAccount: 'Pick an account at the top of the left panel before sending (this chat has no owning account yet)',
    noMessages: 'No messages yet', history: '{n} messages',
    detailTitle: 'Chat details', noMembers: 'Members unavailable',
    yesterday: 'Yesterday', weekday: '{d}', monthDay: '{m}/{d}', monthDayTime: '{m}/{d} {hm}',
    loadingEarlier: 'Loading earlier messages…', noEarlier: 'No earlier messages', loadEarlier: 'Load earlier',
    toBottom: 'Back to bottom', revoked: '(revoked)', msgTitle: 'Message details', contactTitle: 'Contact',
    stranger: 'Not in contacts (possibly a stranger)',
    composerPh: 'Type a message… (Enter to send, Shift+Enter for newline; sent via wxbot-helper OCR)',
    composerPhMobile: 'Type a message…',
    sessionList: 'Conversations', messages: 'Messages', composerLabel: 'Message input', viewContact: 'View contact {name}',
    kindLabel: 'Conversation type', serverId: 'Server ID', sourceN: 'Source {n}', viewContactBtn: 'View contact',
    sendTo: 'Send to {to} (SEND_MESSAGE task)', sendingTo: 'Submitting to {to} …',
    send: 'Send', sending: 'Sending…',
    sentAsEcho: 'Task #{id} accepted — wxbot-helper will OCR-type it; receipt appears in the stream later',
    sendFail: 'Failed to submit send task: {msg}', taskState: 'Send task #{id}: {status}',
  },
  ph: { image: 'Image', voice: 'Voice', video: 'Video', emoji: 'Sticker', location: 'Location', card: 'Link/File' },
  err: { reqFail: 'Request failed', connFail: 'Server unreachable', kicked: 'Token expired — sign in again',
         badResponse: 'Unrecognised response from server', closed: 'Connection closed — try again',
         timeout: 'Request timed out — try again' },
  rt: { live: 'Live', connecting: 'Connecting', offline: 'Offline',
        tipLive: 'Live channel connected (WebSocket): new messages, tasks and deliveries refresh automatically',
        tipConnecting: 'Live channel is reconnecting',
        tipOffline: 'Live channel offline: click to reconnect (requests use HTTP meanwhile)' },
}

export type Locale = 'zh-CN' | 'en-US'
/** 记住上次选的语言（localStorage）；没选过就是中文。 */
const LOCALE_KEY = 'wxbot-admin-locale'

function readLocale(): Locale {
  try {
    return localStorage.getItem(LOCALE_KEY) === 'en-US' ? 'en-US' : 'zh-CN'
  } catch {
    return 'zh-CN'                                  // 隐私模式等读不到 localStorage
  }
}

const i18n = createI18n({
  legacy: false,
  locale: readLocale(),
  fallbackLocale: 'zh-CN',
  messages: { 'zh-CN': zh, 'en-US': en },
})

/** <html lang> 跟着界面语言走（读屏软件按它挑语音；SDK 里少数自带文案的组件也按它选语言）。没有 document 时
 *  （静态巡检在 Node 里 import 本文件）什么都不做。 */
function applyLang(locale: Locale) {
  if (typeof document === 'undefined') return
  document.documentElement.lang = locale
}
applyLang(i18n.global.locale.value)

/**
 * 切换界面语言，并记住这次的选择。模板里的 t() 都是响应式的，切换即时生效。
 * 各页面在 setup 阶段算好的选项文案（数组里的 label）不会自己变，所以外壳给
 * <router-view> 加了以语言为值的 key——切换时当前页面原地重建一次。
 */
export function switchLocale(): Locale {
  const next: Locale = i18n.global.locale.value === 'en-US' ? 'zh-CN' : 'en-US'
  i18n.global.locale.value = next
  try {
    localStorage.setItem(LOCALE_KEY, next)
  } catch {
    /* 存不住就只在本次会话生效 */
  }
  applyLang(next)
  return next
}

export default i18n
