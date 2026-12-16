# wxbot-server 消息化接口设计（推送 / 拉取双接口 + WebSocket 绑定）

> 把原来的 52 个 REST 端点收敛成两个消息接口：`POST /v1/push`（推送）与 `POST /v1/pull`（拉取）。
> 消息体与传输无关，WebSocket（`GET /v1/ws`）只是同一套消息体的帧化绑定。
>
> **旧 REST 同步接口已于 2026-12-03 拆除**（与 wxbot-helper 联调通过之后，见 §2.4、§8）：原路由一律 404，
> 服务端对外只剩这三个入口加 blob 字节通道。各类型的字段与状态机，语义权威仍是 `API_DESIGN.md` /
> `TASK_DISPATCH.md` / `SUBSCRIPTION_DESIGN.md`——那三份里的 REST 路径是历史形态，现在对应 §5 的消息类型。
> 本文只定义「怎么用消息表达它们」；数据字段与状态机一律以那三份为准，不在此重复。
> 那三份与 `DB_DESIGN.md` / `SYNCH_PLAN.md` 没有随本仓库发布；表与列的含义以 `src/main/resources/db/schema.sql` 里的注释为准。

| 项 | 值 |
|---|---|
| 文档状态 | 已实现（v1.3.0）。账号在线 / 接单观测、多账号查询与投递筛选见 §6.7；历史评审结论如与新版冲突，以当前版本为准 |
| 创建日期 | 2026-11-25 |
| 作者 | Claude Code（初稿） |
| 规范依据 | mc-api-spec v1.7、mc-doc-api v1.0 |
| 数据库变更 | 新增 1 张事件表（`src/main/resources/db/upgrade/v7__wx_event_log.sql`，幂等）；v8 删掉没人读的 `wx_account.last_sync_at`（可选）；v9 给 `wx_account` 纯加九个可空运行观测列（`db/upgrade/v9__wx_account_runtime.sql`，已有库需执行） |
| 影响模块 | 新增 `msg/` 包，管理台只走本接口。2026-12-03 起旧 REST 同步接口全部拆除：12 个 Controller、废弃头过滤器、`Idempotency-Key` 接线与只服务旧端点的限流档一并下线，各类型的适配器落在 `msg/handler/`，列表查询下沉到 Service。`Service` 另有两个钩子：事件发件箱、投递入队回传。Swagger UI（springdoc）随旧端点下线。v1.2.0（订阅管理优化，§6.6）：新增查询类型 `subscription.preview`，`subscription.update` 可改名称 / 条件 / 投递形式，`chat.list` 加可选 `keyword`，`subscription.list` 的 `enabled` 过滤生效；无库表变更 |

**修订历史**

| 版本 | 日期 | 说明 |
|---|---|---|
| v0.1 | 2026-11-25 | 初稿 |
| v1.0 | 2026-11-27 | 完整实现，不分期：推送 / 拉取 / WebSocket / 事件流 / 运行指标 / 旧端点标记废弃（v1.1.0 起旧端点拆除）；管理台迁移到本接口并实时刷新。与初稿的偏差见 §12.1 |
| v1.0.1 | 2026-11-27 | 验收巡检后的修正（§12.1 #23–#26）：`contact.list` 加可选 `keyword`；`chat.list` 给没有归属账号的会话行推断 `account`、空会话排到最后、在册会话行与只有消息的会话合成一张表；管理台补响应式外壳、危险操作二次确认、全文搜索，修掉几处一直显示错的列 |
| v1.0.2 | 2026-11-27 | 第二轮巡检后的修正（§12.1 #27–#30）：`contact.list` 加可选 `usernames`（批量精确匹配），管理台聊天页的显示名由「一个用户名一条请求」改成一批一条、被限流时定时重试；WebSocket 并发会话缺省上限 4 → 16，管理台页面被换下时主动让出会话；`--perf` 的 WebSocket 样本数收进限流额度内；管理台无障碍与对比度整改（§12.3） |
| v1.0.3 | 2026-11-28 | 加法（§12.1 #31）：新增只读统计 `statistic.daily`——近 N 天每天的入库量，按调用方给的时区切天（REST 端点 `GET /v1/statistics/daily` 同步新增），作管理台概览页入库趋势图的数据源。验收时顺带修掉的老问题：管理台固定串兑换的 JWT 被同一个主体在别处新签的顶掉（10205）之后不会自愈，要重启才恢复；管理台各页表格里的时间统一显示成浏览器本地时间（原先直接截 UTC 字符串，与按本地时区切天的趋势图对不上）；概览页首屏取数失败时摆的是六个 0 和两张「暂无数据」的表（看着像「没有数据」），现在原地说明原因并可重试，只有入库趋势那一条取不到时不牵连其余；另用 axe-core 把管理台独立审计了一遍（30 个状态，修掉 292 个违例节点：不合法的 ARIA 角色、嵌套的按钮、第二个页眉地标等，§12.3） |
| v1.1.0 | 2026-12-03 | **拆除旧 REST 同步接口**（§2.4、§8）。前提是 wxbot-helper 已迁到本接口并与服务端联调通过（`scripts/helper_sync_check.py`，§12.3）；仓库脚本全部改走 `/v1/push` / `/v1/pull`（多数共用客户端 `scripts/msg_api.py`，自检见 §12.3）。联调中发现并修掉一个缺口：`account.get` / `account.list` / `status.get` 的 `last_sync_at` 恒为空——`wx_account.last_sync_at` 从建表起没有写入方；现在取自游标镜像 `wx_sync_cursor`，含义是「最近一次有消息落库的时间」，只有心跳 / 关系上报不会推进它（活性看 `last_seen_at`）。随旧端点一起下线的还有 `Deprecation` / `Link` / `Sunset` 响应头与 `wx-sync.msg.legacy-sunset` 配置、框架的 `Idempotency-Key` 模块（本接口靠信封里的 `mid`）。契约测试从「新旧对拍」改成对基线文件逐字段比对（`MessageAdminContractTest`）：拆除前后 39 种回执形状里只有 `last_sync_at` 那几处由空变有值，81 行错误矩阵逐行不变。全量测试还暴露出一个与拆除无关的老问题，一并修掉：`token.issue` / `account.delete` 的 refresh family 清扫逐族往返，开发库里 2,800 个 family 时一次要 1 秒多（§12.1 #33） |
| v1.1.1 | 2026-12-03 | 拆除后的收尾，不改契约：下线 Swagger UI（springdoc）；没匹配上入口的请求本来就有 `[资源不存在]` 日志可查，写进 README 并用用例钉住，不另写访问日志过滤器；v8 删掉没人读的 `wx_account.last_sync_at`（§12.1 #34–#36）；5 条历史 PENDING `SYNC_RELATIONS` 任务已取消——它们由 2 号内置计划生成，下次物化（每天一次）还会再出现，要根治得停用那条计划 |
| v1.2.0 | 2026-12-14 | **订阅管理优化**（§6.6、§12.4）。起因是使用方的诉求：订阅要能选会话、能编辑更改；条件要能「指定群聊（群 ID / 群名 / 备注，可通配）」「指定联系人（单聊：ID / 昵称 / 备注，可通配）」。此前 filter 只能按会话 ID 精确订阅、只能手写 JSON，订阅建好后名称与条件不可改。本次：① filter 新增 `groups` / `contacts` 两个会话范围键（一行一项条件，`*` / `?` 通配，`name` 同时匹配名称与备注），名称取自通讯录 / 群 / 会话三张表并随匹配器快照载入内存，补扫相应分两段；② `subscription.update` 可改 `name` / `filter` / `delivery_mode`（原地改，订阅 id 不变，保存即生效，不回填不撤回），`webhook_url` 空串改为「清掉订阅级地址」；③ 新增 `subscription.preview`（命中预览，与投递同一套判定）；④ `chat.list` 加可选 `keyword`（按 用户名 / 昵称 / 备注 / 微信号 / 群名 / 会话显示名 找会话）；⑤ 修掉 `subscription.list` 的 `enabled` 过滤——契约里有、v1.1.0 拆旧接口时适配层读了没传。管理台订阅页换成表单（选择会话、通配条件、命中预览、编辑），不再手写 JSON。请求类型 49 → 50（管理查询类 40 → 41）；没有库表变更。2026-12-15 在最终 jar 上全量验收（§12.3、§12.4）；独立评审挑出的 8 处缺陷已修并各补了断言（§12.4 #16、#17） |
| v1.2.1 | 2026-12-15 | **订阅记录与队列管理**（§6.6.8、§12.4）。起因：投递队列是类 MQ 的账本，但管理台没有一处能看到「每个消费者从订阅里收到过什么、还积着什么」，积压与死信只能进订阅页的投递抽屉一页页翻。本次：① 新增管理类型 3 个——`delivery.stats`（积压概览：全库 totals + 按订阅分组，含最老待投递入队时间）、`delivery.skip`（跳过一条待投递，类 MQ 的 discard）、`delivery.skip_pending`（一棵订阅整队清空，不发逐行事件）；投递状态机新增 terminal 态 `SKIPPED`（`error='skipped by admin'`，`next_attempt_at` 留档；只动投递行，原消息不动）；② `delivery.redeliver` 放宽为也接受 SKIPPED（= 重订阅 / 找回；`error` / `response_code` 清空、`attempts` 保留）；③ `delivery.list` 加可选 `consumer_id` / `status` 过滤，回填订阅名 / 消费者名 / 消息摘要（正文截 120 字）；④ 保留期清理从「只扫 DELIVERED」放宽为 `IN ('DELIVERED', 'SKIPPED')`；⑤ 删除订阅级联清队——未投递的 PENDING 行整队置 SKIPPED（`error='subscription deleted'`），行保留、不留假积压。管理台新增「订阅记录」页（五档积压卡 + 最老积压一行 + 筛选 + 行内跳过 / 重投），订阅页投递抽屉加「跳过全部待投递」。请求类型 50 → 53（管理查询类 41 → 44，新增两命令一查询）；没有库表变更。验收见 §12.4 第四轮 |
| v1.3.0 | 2026-12-15 | **账号运行态与多账号筛选**（§6.7、§12.5）。起因：接入方要知道「有哪些微信号注册上来了、在不在、能不能接任务」，此前只能单一微信消息源，查询 / 订阅 / 任务也没法按微信号过滤。本次：① 「令牌」页升级为「微信账号」运行视图——在线 / 最近任务拉取 / 接单状态（心跳与每次外部 task 拉取推进 `last_seen_at` / `last_task_poll_at`，refresh token 不参与在线语义，§6.7）；② `account.list` 加 `keyword` / `online` / `accepting_tasks` 三个可选筛（分页前生效）；③ `account.get` / `account.list` 回传 `task_types_declared`（区分「声明了但为空 = 无能力」与「未声明 = 不过滤」，显式空能力永不 READY）；④ task 流活性只在每个外部请求的入口记一次（长轮询 500ms 兜底复取不写账号）；⑤ 查询 / 订阅 / 投递统一账号过滤——`subscription.list` / `delivery.list` / `delivery.stats` 加可选 `account`（投递口径：消息来源 **且** 订阅生效范围都含该账号，totals 与按订阅行同口径）；⑥ `chat.list` 升级为「账号 × 会话」出行的多账号会话模型（同名会话按账号隔离选择 / 消息 / 草稿 / 发送，`lastMessagesByChats` 按 (账号, 会话) 逐对取摘要）；⑦ `message.created` 载荷新增 `source_accounts`（该消息来源账号，实时流按此过滤追加；订阅投递载荷不变）；⑧ `message.list` 加可选 `account`（消息来源账号）。v9 迁移纯加运行观测列（`wx_account` 加 9 个可空列，幂等可重复执行，无索引、无回填）。请求类型仍为 53，旧 helper 无需改协议。独立评审 13 项（2 高 / 8 中 / 3 低）已全部修复并补断言（§12.5） |

---

## 1. 目标与非目标

### 1.1 目标

1. **接口收敛**：52 个端点 → 2 个消息接口 + 1 个 WebSocket 入口。
2. **功能等价**：上报、任务认领与汇报、订阅消费、管理、查询全部能用消息表达；鉴权、幂等、租约、退避、死信、错误码、限流的语义不变。
3. **传输无关**：同一条消息在 HTTP 与 WebSocket 下的 JSON 完全一致。

### 1.2 非目标

- 阶段 1–2 不改库表、不改状态机。新接口是现有 Service 的门面。
- 不改对外 WEBHOOK 的载荷格式（若要升级成信封格式，需消费方配合，单独立项）。
- 不引入消息中间件。
- 不把附件字节塞进 JSON（见 ADR-6）。

---

## 2. 现状盘点

> 本节是 2026-11-25 设计时的现状。下表的 52 个端点里，除 blob 字节通道（`PUT` / `GET /v1/blobs/{sha256}`）外，
> 已于 2026-12-03 全部拆除（§2.4）——保留下来是为了记住每个消息类型是从哪来的。

### 2.1 端点分布

| 调用主体 | 端点数 | 端点 |
|---|---|---|
| 匿名 / 自助认证 | 2 | `/v1/auth/register`、`/v1/auth/refresh` |
| client（wxbot-helper）上报 | 4 | `/v1/reports/messages`、`/v1/reports/relations`、`/v1/reports/heartbeats`、`PUT /v1/blobs/{sha256}` |
| client 任务 | 4 | `/v1/tasks/claim`、`/v1/tasks/{task_id}/complete`、`/fail`、`/renew` |
| consumer（订阅消费） | 3 | `GET /v1/subscriptions/{id}/messages`、`POST /v1/subscriptions/{id}/ack`、`/nack` |
| admin 账号与令牌 | 8 | `/v1/accounts`（5）、`/v1/reg-codes`（3） |
| admin 任务与计划 | 9 | `/v1/tasks`（4）、`/v1/task-runs`（1）、`/v1/task-schedules`（4） |
| admin 订阅域 | 11 | `/v1/consumers`（3）、`/v1/subscriptions`（7）、`/v1/subscriptions/deliveries/{delivery_id}/redeliver`（1） |
| admin 查询 | 9 | `/v1/chats`、`/v1/messages`（3）、`/v1/contacts`、`/v1/groups/{group_username}/members`、`/v1/attachments/{attachment_id}`、`/v1/statistics/dedup`、`/v1/ingest-batches` |
| admin 其它 | 2 | `GET /v1/blobs/{sha256}`、`GET /v1/status` |
| **合计** | **52** | 另有服务端出站 WEBHOOK 1 种（服务端 → 消费者 URL）；实现期另加 1 个只读端点 `GET /v1/statistics/daily`（v1.0.3，§5.3 #49），现共 53 个 |

### 2.2 调用方现状

| 调用方 | 技术栈 | 现在怎么调 | 迁移约束 |
|---|---|---|---|
| wxbot-helper | C++，cpp-httplib + WinHTTP；上报带 gzip 与 `Idempotency-Key` | 上报 3 个接口 + blob PUT + claim + complete/fail/renew + refresh | 没有 WebSocket 客户端，只能走 HTTP 推送 / 拉取 |
| 消费者与脚本 | Python | POLL 拉取 + ack/nack；建任务、查任务 | 可直接迁 |
| 管理台 admin-ui | Vue 3 SPA | 约 21 种端点形态，仪表盘并发 8 个请求 | 收益最大：合并请求 + 实时刷新 |

### 2.3 两处与本次设计直接相关的现状

- **幂等存储被心跳占满**：`/v1/reports/**` 整族进框架幂等拦截器，心跳每 10 秒一次也各存一份回执。Redis 里当前约有 2.3 万个心跳幂等键、1.2 万个关系上报幂等键（48 小时窗口）。新接口的幂等必须按类型区分（§7.2）。
- **access 会话是滑动窗口**：实测 Redis 会话键 TTL 为 1800 秒，每次鉴权通过都会续回 1800 秒；JWT 的 `exp` 只是硬上限。WebSocket 的会话生命周期必须按这个事实来写（§7.1）。

### 2.4 拆除记录（2026-12-03）

**前提**（拆之前逐一成立）：

- wxbot-helper 已迁到本接口，并与服务端联调通过（`scripts/helper_sync_check.py`，§12.3）；
- 仓库脚本全部改走 `/v1/push` / `/v1/pull`（多数共用客户端 `scripts/msg_api.py`；`scripts/script_smoke.py` 把每个脚本、每条分支对着服务端跑了一遍）；
- 管理台自 v1.0 起只走本接口；
- 回执形状与错误码有基线：拆除前在旧构建上用同一套入参证明了新旧等价，并录下 39 种回执形状与 81 行错误矩阵，拆除后逐项相同（§12.3）。

**没有核实的一点**：除了上面三处调用方，是否还有别的程序在用旧端点——服务端不记访问日志，无从得知。如果有，它在拆除后会拿到 404。

**拆掉的**：§2.1 表里的 50 个端点（52 个里去掉 blob 的 PUT / GET）、12 个 Controller、`LegacyEndpointDeprecationFilter`（`Deprecation` / `Link` / `Sunset` 响应头，配置项 `wx-sync.msg.legacy-sunset`）、`IdempotencyKeyCanonicalFilter` / `IdempotencyWiringConfig` / `ReportTransportFiltersConfig`，以及框架 `Idempotency-Key` 模块在本服务的启用项（它只服务过 JSON 上报族；本接口靠信封里的 `mid`，同样保留 48 小时）。限流里只服务旧端点的三档（订阅域 600、上报族 30 / 6）随端点下线。

**留下的 REST 入口**：`POST /v1/push`、`POST /v1/pull`、`GET /v1/ws`、`PUT` / `GET /v1/blobs/{sha256}`、`/admin/**`、`/actuator/health|metrics`。

**代码去向**：各类型的适配器从 Controller 搬到 `msg/handler/`（8 个按领域的处理器类），逻辑逐行搬过去——编排次序、错误码与文案都没动；原来写在 Controller 里的列表查询与映射（任务、执行历史、投递列表、死信重排的 consumer_id 回填）下沉到 `TaskService` / `DeliveryService` / `AccountService`。原 Controller 的单测按用例搬到处理器的单测里。

**行为变化只有一处**：`account.get` / `account.list` / `status.get` 的 `last_sync_at` 由恒空变为有值（联调时发现的缺口，见修订历史 v1.1.0）。

---

## 3. 总体设计

### 3.1 一句话

把「调哪个接口」换成「发哪种类型的消息」：客户端发给服务端的一切都是**请求**（经推送），服务端发给客户端的一切是**回执**（随推送返回）或**下发**（经拉取）。

```
          推送 POST /v1/push ── 请求（上报 / 命令 / 查询）──▶
 客户端                                                        服务端
          ◀───────────── 回执（每条请求恰好一条）──────────────

          拉取 POST /v1/pull ── 取件（流 + 游标或过滤）──▶
 客户端                                                        服务端
          ◀───────────── 下发（任务 / 消息 / 事件）─────────────
```

WebSocket 上还是这两对动作，只是请求与响应都变成了同一连接上的帧。

### 3.2 五类消息

| 类别 | 发起方 | 方向 | 经哪个接口 | 回执 |
|---|---|---|---|---|
| 上报 | 客户端 | 客户端 → 服务端 | 推送 | 有 |
| 命令 | 客户端 | 客户端 → 服务端 | 推送 | 有 |
| 查询 | 客户端 | 客户端 → 服务端 | 推送 | 有 |
| 回执 | 服务端 | 服务端 → 客户端 | 推送的响应 | — |
| 下发 | 服务端 | 服务端 → 客户端 | 拉取 | 无；按流确认 |

### 3.3 两个接口的职责边界

- **推送**：承载请求。每条请求在同一响应里得到恰好一条回执，按 `mid` 对应。
- **拉取**：承载下发。按「流」组织，带游标或租约；确认靠上报类请求（`task.report` / `delivery.report`），本身没有回执。

### 3.4 为什么查询走推送而不走拉取

直觉上「拉取 = 读」，查询似乎应该放进拉取。不这样做有四个原因：

1. 拉取只承载服务端发起的消息，语义单一（游标 / 租约 / 确认）。查询混进去后，拉取既要「认领」又要「执行查询」，两套语义。
2. 查询与命令共用 `mid` 关联和幂等回放，不用再为查询设计一套请求 / 响应对应。
3. WebSocket 上帧没有「发往哪个接口」之分，只能由类型自身决定路由。请求类一律有回执，规则只有一条。
4. 管理台可以把仪表盘的 8 个查询合并成一次请求。

### 3.5 术语

| 术语 | 含义 |
|---|---|
| 主体 | 发起调用的一方：匿名 / client / admin / consumer |
| 请求 | 经推送发出的消息（上报、命令、查询） |
| 回执 | 服务端对一条请求的答复 |
| 下发 | 服务端发起、经拉取送达的消息 |
| 流 | 拉取的逻辑通道：`task` / `delivery` / `event` |
| 租约型流 | 取件即认领、需确认的流（`task`、`delivery`） |
| 游标型流 | 只读通知、以游标记进度、无需确认的流（`event`） |
| 「推送」 | 指推送接口（客户端 → 服务端）。服务端主动发消息一律称「下发」，避免与 WEBHOOK 的「推送形式」混淆 |

---

## 4. 消息模型

### 4.1 信封

| 字段 | 线上类型 | 必填 | 出现在 | 说明 |
|---|---|---|---|---|
| `v` | Integer | 否 | 全部 | 信封格式版本，缺省 1；不支持的版本整批拒绝（10102） |
| `mid` | String | 是 | 全部 | 消息 ID，发送方生成；在请求里同时是幂等键 |
| `type` | String | 是 | 全部 | 消息类型（§5） |
| `ts` | String | 是 | 全部 | 发送方时间，epoch 毫秒 |
| `data` | Object | 否 | 请求、成功回执、下发 | 载荷 |
| `reply_to` | String | 回执必填 | 回执 | 所指请求的 `mid` |
| `code` | Integer | 回执必填 | 回执 | 0 成功；其余同现有错误码 |
| `message` | String | 回执必填 | 回执 | 成功为 `success`，失败为可读原因 |
| `error` | Array | 失败回执 | 回执 | 字段级错误，元素结构同现有 `error[]`（`field` / `code` / `message` / `rejected_value`） |
| `trace_id` | String | 服务端必填 | 回执、下发 | 链路追踪 ID |
| `seq` | String | 游标型流必填 | 下发 | 流内单调递增序号，即游标位置 |

约定：

- **整型的线上形态**：`v`、`code` 是数值；`ts`、`seq` 是字符串。原因：框架线上把所有 long / Long 序列化成字符串（现有 `timestamp`、`total`、`page` 实测都是字符串），信封不与它对着干。请求里的整型字段数值与数值字符串都可接受（Jackson 宽松绑定，同现状）。
- **`mid` 规范**：8–64 字符，`[A-Za-z0-9_-]`，同一主体 48 小时内不重复。建议 UUID v4 去横线、ULID 或单调计数。匿名请求必须随机（§7.2）。
- **回执专用字段**（`reply_to` / `code` / `message` / `error` / `trace_id` / `seq`）出现在请求里会被忽略。
- 回执 `code=0` 时 `error` 省略；失败时 `data` 为 `null`。
- 信封里的未知字段一律忽略（向前兼容）。`data` 内未知字段沿用各类型现有行为。
- 回执 = 现有 `ApiResponse` 的字段（`code` / `message` / `data` / `error` / `trace_id`）加上关联头（`mid` / `type` / `reply_to` / `ts`）。

### 4.2 三种形态

请求（客户端 → 服务端）：

```json
{
  "v": 1,
  "mid": "c-7f3a9c21",
  "type": "task.cancel",
  "ts": "1795586400123",
  "data": { "task_id": "383835432917975040" }
}
```

回执（服务端 → 客户端）：

```json
{
  "v": 1,
  "mid": "s-01JDZ8M0021",
  "type": "task.cancel",
  "reply_to": "c-7f3a9c21",
  "ts": "1795586400125",
  "trace_id": "3e85ef76-d0a3-4a4f-8e17-b8e14c6ebcb7",
  "code": 10402,
  "message": "任务状态冲突",
  "error": [
    { "field": "task_id", "code": "STATE_CONFLICT", "message": "仅 PENDING/DISPATCHED 可取消", "rejectedValue": "383835432917975040" }
  ],
  "data": null
}
```

下发（服务端 → 客户端，经拉取）：

```json
{
  "v": 1,
  "mid": "d-01JDZ8Q0077",
  "type": "task.dispatch",
  "ts": "1795586400990",
  "trace_id": "9a1c30be-52d7-4b8f-9e06-2f4a7c1d5e30",
  "data": {
    "task_id": "383840559511171072",
    "task_type": "SEND_MESSAGE",
    "target": "filehelper",
    "payload": { "chat_username": "filehelper", "text": "你好" },
    "lease_id": "6f1c2a0e-3b7d-4e21-9f60-58a1d2c3e4f5",
    "lease_until": "2026-11-25T14:10:00.990+08:00",
    "attempts": 1
  }
}
```

### 4.3 类型命名

- 格式 `<资源>.<动作>`，全小写；多词资源用下划线（`reg_code`、`task_run`、`ingest_batch`、`group_member`）。
- 正则：`^[a-z][a-z0-9]*(_[a-z0-9]+)*\.[a-z][a-z0-9]*(_[a-z0-9]+)*$`。
- 动词取自闭集：`create` / `get` / `list` / `update` / `delete` / `issue` / `revoke` / `register` / `refresh` / `report` / `renew` / `cancel` / `reset` / `dispatch` / `redeliver` / `requeue_dead` / `put` / `search`。
- 事件类用过去式（`message.created`、`task.changed`）。
- 不带点的名字是通道级保留字：`pull`。

### 4.4 载荷口径

**原则：`data` 就是原 REST 接口的请求体 / 响应 `data`，字段名、类型、校验、错误码全部照旧**（原接口 = v1.1.0 之前的那 52 个端点，已于 2026-12-03 拆除，§2.4；本节各表里的「原端点」一列是来历）。只有下面 7 处做了统一，称为「归一化」：

| # | 归一化 | 现状 | 消息化之后 |
|---|---|---|---|
| 1 | 路径参数并入 `data` | `POST /v1/tasks/{task_id}/cancel` | `task.cancel`，`data.task_id` |
| 2 | 裸标量响应包成对象 | `data: "3838…"`（任务 id） | `data: { "task_id": "3838…" }` |
| 3 | 无返回值的写操作 | `data: null` | `data: {}` |
| 4 | complete / fail 合并 | 两个端点 | `task.report`，`data.outcome` |
| 5 | ack / nack 合并 | 两个端点 | `delivery.report`，`data.outcome` |
| 6 | 批量 ack / nack | 一次请求带 `items[]`，回 10700 | 每行一条消息，逐条回执 |
| 7 | 任务 `payload` / `result` 是 JSON 对象 | JSON 字符串（双重编码） | JSON 对象（库内 JSONB / 文本互转） |

---

## 5. 接口清单

### 5.1 入口

| 编号 | 入口 | 传输 | 用途 |
|---|---|---|---|
| API-MSG-001 | `POST /v1/push` | HTTP | 推送请求消息，返回回执 |
| API-MSG-002 | `POST /v1/pull` | HTTP | 拉取下发消息 |
| API-MSG-003 | `GET /v1/ws` | WebSocket | 同一套消息体的帧化传输；推送 / 拉取语义不变 |

### 5.2 类型总表 · 上报与任务汇报（client / consumer / 匿名，9 种）

| # | type | 类别 | 主体 | 原端点（已拆除） | `data`（请求） | `data`（回执） |
|---|---|---|---|---|---|---|
| 1 | `auth.register` | 命令 | 匿名 | `POST /v1/auth/register` | `RegisterRequest` | `RegisterVO` |
| 2 | `auth.refresh` | 命令 | client（refresh 令牌） | `POST /v1/auth/refresh` | `RefreshRequest` | `AccountTokenVO` |
| 3 | `message.report` | 上报 | client | `POST /v1/reports/messages` | `MessagesReportRequest` | `MessagesIngestVO` |
| 4 | `relation.report` | 上报 | client | `POST /v1/reports/relations` | `RelationsReportRequest` | `RelationsIngestVO` |
| 5 | `heartbeat.report` | 上报 | client | `POST /v1/reports/heartbeats` | `HeartbeatRequest` | `HeartbeatVO` |
| 6 | `blob.put` | 上报 | client | `PUT /v1/blobs/{sha256}` | §6.4 | `BlobUploadVO` |
| 7 | `task.report` | 上报 | client | `POST /v1/tasks/{task_id}/complete`<br>`POST /v1/tasks/{task_id}/fail` | §6.4 | `TaskReportResult` |
| 8 | `task.renew` | 命令 | client | `POST /v1/tasks/{task_id}/renew` | `{task_id, lease_id}` | `TaskReportResult` |
| 9 | `delivery.report` | 上报 | consumer | `POST /v1/subscriptions/{id}/ack`<br>`POST /v1/subscriptions/{id}/nack` | §6.4 | `{delivery_id, replayed}` |

### 5.3 类型总表 · 管理与查询（admin，44 种）

| # | type | 类别 | 原端点（已拆除，blob 通道除外） | `data`（请求） | `data`（回执） |
|---|---|---|---|---|---|
| 10 | `account.create` | 命令 | `POST /v1/accounts` | `AccountRegisterRequest` | `AccountVO` |
| 11 | `account.delete` | 命令 | `DELETE /v1/accounts/{account}` | `{account}` | `{}` |
| 12 | `token.issue` | 命令 | `POST /v1/accounts/{account}/tokens` | `{account, ttl_seconds}` | `AccountTokenVO` |
| 13 | `account.list` | 查询 | `GET /v1/accounts` | `{page, page_size, keyword, online, accepting_tasks}`（后三项可省，v1.3.0） | `PageVO<AccountVO>`（运行字段见 §6.7） |
| 14 | `account.get` | 查询 | `GET /v1/accounts/{account}` | `{account}` | `AccountVO` |
| 15 | `reg_code.issue` | 命令 | `POST /v1/reg-codes` | `RegCodeIssueRequest` | `RegCodeIssueVO` |
| 16 | `reg_code.revoke` | 命令 | `DELETE /v1/reg-codes/{id}` | `{reg_code_id}` | `{}` |
| 17 | `reg_code.list` | 查询 | `GET /v1/reg-codes` | `{page, page_size}` | `PageVO<RegCodeVO>` |
| 18 | `task.create` | 命令 | `POST /v1/tasks` | `TaskCreateRequest`（`payload` 为对象） | `{task_id}` |
| 19 | `task.cancel` | 命令 | `POST /v1/tasks/{task_id}/cancel` | `{task_id}` | `{}` |
| 20 | `task.reset` | 命令 | `POST /v1/tasks/{task_id}/reset` | `{task_id}` | `{}` |
| 21 | `task.list` | 查询 | `GET /v1/tasks` | `{status, account, page, page_size}` | `PageVO<TaskVO>` |
| 22 | `task_run.list` | 查询 | `GET /v1/task-runs` | `{task_id, account, page, page_size}` | `PageVO<TaskRunVO>` |
| 23 | `schedule.create` | 命令 | `POST /v1/task-schedules` | `ScheduleCreateRequest` | `{task_schedule_id}` |
| 24 | `schedule.list` | 查询 | `GET /v1/task-schedules` | `{}` | `ScheduleVO[]` |
| 25 | `schedule.get` | 查询 | `GET /v1/task-schedules/{task_schedule_id}` | `{task_schedule_id}` | `ScheduleVO` |
| 26 | `schedule.update` | 命令 | `PUT /v1/task-schedules/{id}` | `{task_schedule_id}` + `ScheduleUpdateRequest` | `{}` |
| 27 | `consumer.create` | 命令 | `POST /v1/consumers` | `ConsumerCreateRequest` | `ConsumerCreatedVO` |
| 28 | `consumer.list` | 查询 | `GET /v1/consumers` | `{page, page_size}` | `PageVO<ConsumerVO>` |
| 29 | `consumer.delete` | 命令 | `DELETE /v1/consumers/{id}` | `{consumer_id}` | `{}` |
| 30 | `subscription.create` | 命令 | `POST /v1/subscriptions` | `SubscriptionCreateRequest` | `SubscriptionCreateVO` |
| 31 | `subscription.update` | 命令 | `PUT /v1/subscriptions/{id}` | `{subscription_id}` + `SubscriptionUpdateRequest`（v1.2.0 起可改 `name` / `filter` / `delivery_mode`；`webhook_url` 空串 = 清掉订阅级地址，§6.6.2） | `SubscriptionVO` |
| 32 | `subscription.delete` | 命令 | `DELETE /v1/subscriptions/{id}` | `{subscription_id}`（v1.2.1 起级联清队该订阅未投递的行，§6.6.8） | `{}` |
| 33 | `subscription.get` | 查询 | `GET /v1/subscriptions/{id}` | `{subscription_id}` | `SubscriptionVO` |
| 34 | `subscription.list` | 查询 | `GET /v1/subscriptions` | `{consumer_id, enabled, account, page, page_size}`（`account` = 对该账号生效，含全局订阅，v1.3.0） | `PageVO<SubscriptionVO>` |
| 35 | `delivery.list` | 查询 | `GET /v1/subscriptions/{id}/deliveries` | `{subscription_id, consumer_id, status, account, page, page_size}`（账号口径见 §6.7；回填 `source_accounts`） | `PageVO<DeliveryRowVO>` |
| 36 | `delivery.requeue_dead` | 命令 | `POST /v1/subscriptions/{id}/requeue-dead` | `{subscription_id}` | `{requeued}` |
| 37 | `delivery.redeliver` | 命令 | `POST /v1/subscriptions/deliveries/{delivery_id}/redeliver` | `{delivery_id}`（v1.2.1 起也接受 SKIPPED 行，§6.6.8） | `{delivery_id}` |
| 38 | `chat.list` | 查询 | `GET /v1/chats` | `{account, is_group, keyword, page, page_size}`（`keyword` 可选，v1.2.0，§6.6.5） | `PageVO<ChatVO>` |
| 39 | `message.list` | 查询 | `GET /v1/messages` | `{chat_username, account, create_time_after, create_time_before, sender_username, type_name, cursor, limit}`（`account` 可省，v1.3.0） | `CursorPageVO<MessageVO>` |
| 40 | `message.search` | 查询 | `POST /v1/messages/search` | `SearchRequest` | `CursorPageVO<MessageVO>` |
| 41 | `message.get` | 查询 | `GET /v1/messages/{message_id}` | `{message_id}` | `MessageVO` |
| 42 | `contact.list` | 查询 | `GET /v1/contacts` | `{account, username, usernames, keyword, page, page_size}`（`keyword` / `usernames` 可选，v1.0.1 / v1.0.2；`usernames` 是数组，最多 200 个，带上它时每个用户名至多回一行，§12.1 #27） | `PageVO<ContactVO>` |
| 43 | `group_member.list` | 查询 | `GET /v1/groups/{group_username}/members` | `{group_username, account, union, page, page_size}` | `PageVO<GroupMemberVO>` |
| 44 | `attachment.get` | 查询 | `GET /v1/attachments/{attachment_id}` | `{attachment_id}` | `AttachmentVO` |
| 45 | `statistic.dedup` | 查询 | `GET /v1/statistics/dedup` | `{chat_username, page, page_size}` | `PageVO<DedupVO>` |
| 46 | `ingest_batch.list` | 查询 | `GET /v1/ingest-batches` | `{account, page, page_size}` | `PageVO<IngestBatchVO>` |
| 47 | `status.get` | 查询 | `GET /v1/status` | `{}` | `StatusVO` |
| 48 | `blob.get` | 查询 | `GET /v1/blobs/{sha256}` | §6.4 | §6.4 |
| 49 | `statistic.daily` | 查询 | `GET /v1/statistics/daily`（v1.0.3 新增，与类型同步） | `{days, tz_offset_minutes}`（都可省：14 天、服务端所在时区） | `DailyIngestVO` |
| 50 | `subscription.preview` | 查询 | —（v1.2.0 新增，没有对应的旧端点） | `{filter}`（可省 = `{}`） | `SubscriptionPreviewVO`（`scoped` / `total` / `truncated` / `list`，§6.6.4） |
| 51 | `delivery.skip` | 命令 | —（v1.2.1 新增，没有对应的旧端点） | `{delivery_id}`（只对 PENDING 行生效，§6.6.8） | `{delivery_id}` |
| 52 | `delivery.skip_pending` | 命令 | —（v1.2.1 新增，没有对应的旧端点） | `{subscription_id}`（订阅须存在 → 10605） | `{skipped}` |
| 53 | `delivery.stats` | 查询 | —（v1.2.1 新增，没有对应的旧端点） | `{consumer_id, subscription_id, account}`（都可省；账号总计与按订阅行同口径，§6.7） | `DeliveryStatsVO`（`totals` + `subscriptions[]`） |

`statistic.daily`（v1.0.3 的加法，§12.1 #31）：近 N 天每天的入库量——按上报批次的开始时间切天。`days` 取 1–90（缺省 14）；`tz_offset_minutes` 是相对 UTC 的分钟数、东为正（东八区 480，浏览器里即 `-new Date().getTimezoneOffset()`），范围 ±14 小时；越界 → 10102（`field=days` / `tz_offset_minutes`）。回执 `{days, timezone, list: [{day, batches, failed, messages, inserted}]}`：恰好 N 天、升序、最后一天是那个时区的「今天」，没上报批次的日子各项为 0。`messages` 是收到的合法消息数，`inserted` 是新入库的条数，两者之差即重复合并；`failed` 是状态不是 OK 的批次数。

订阅域 v1.2.0 的三处（§6.6）：filter 除原有的六个键外新增 `groups` / `contacts` 两个**会话范围**键——与 `chats` 三键之间是「或」，值是条件对象数组、一行一项、支持 `*` / `?` 通配；`subscription.update` 可以改名称 / 条件 / 投递形式（此前这三项不可改，改条件须删旧建新）；`subscription.preview` 拿一份还没保存的条件问「现在命中哪些会话」，判定与投递同源。

投递域 v1.2.1 的三处（§6.6.8）：`delivery.skip` 把一条待投递行跳过（类 MQ 的 discard，只动投递行，原消息不动）；`delivery.skip_pending` 把一棵订阅的全部待投递一次清队（不发逐行事件）；`delivery.stats` 是订阅记录页的积压概览（全库 totals + 按订阅分组）。同时 `delivery.list` 加可选 `consumer_id` / `status` 过滤并回填订阅名 / 消费者名 / 消息摘要，`delivery.redeliver` 放宽为也接受已跳过的行（= 重订阅找回）。

### 5.4 由拉取承接的原端点（2 个，已拆除）

| 流 | 主体 | 原端点（已拆除） | 下发类型 |
|---|---|---|---|
| `task` | client | `POST /v1/tasks/claim` | `task.dispatch` |
| `delivery` | consumer | `GET /v1/subscriptions/{id}/messages` | `delivery.dispatch` |

### 5.5 下发类（5 种）

| type | 流 | `data` | 来源 |
|---|---|---|---|
| `task.dispatch` | `task` | `TaskClaimVO`（`payload` 为对象） | 任务认领结果 |
| `delivery.dispatch` | `delivery` | `{delivery_id, subscription_id, lease_id, lease_until, attempt, message}` | 投递认领结果（`message` 同 WEBHOOK 载荷的 `message`） |
| `message.created` | `event` | `DeliveryMessageVO` | 新增：有新消息入库 |
| `task.changed` | `event` | `{task_id, account, task_type, status, attempts}` | 新增：任务状态变化 |
| `delivery.changed` | `event` | `{delivery_id, subscription_id, status, attempt}` | 新增：投递状态变化 |

### 5.6 通道级（2 种）

| type | 方向 | 用途 |
|---|---|---|
| `pull` | 客户端 → 服务端（WebSocket 帧） | 取件请求；HTTP 下即 `POST /v1/pull` 的请求体 |
| `session.open` | 客户端 → 服务端（WebSocket 帧） | WebSocket 握手后的首帧鉴权 |

### 5.7 主体 × 类型

| 主体 | 凭证 | 可推送的类型 | 可拉取的流 |
|---|---|---|---|
| 匿名 | 无 | `auth.register` | — |
| client | client access 令牌（JWT，`claims.account`） | `message.report` `relation.report` `heartbeat.report` `blob.put` `task.report` `task.renew` | `task` |
| client（续期） | client refresh 令牌 | `auth.refresh` | — |
| consumer | `poll_token` | `delivery.report` | `delivery` |
| admin | admin JWT 或管理台固定串 | §5.3 全部 44 种 | `event` |

与现状一致的地方：client 令牌进不了管理类与查询类类型；admin 令牌进不了上报类类型；上报类载荷里的 `account` 必须与令牌的 `claims.account` 相同（否则 10300）；`auth.refresh` 只认 refresh 型别令牌。

---

## 6. 接口详述

### 6.1 API-MSG-001 推送 `POST /v1/push`

**请求头**

| Header | 必带 | 说明 |
|---|---|---|
| `Authorization` | 是（批次只含 `auth.register` 时可省） | `Bearer <令牌>` |
| `Content-Type` | 是 | `application/json` |
| `Content-Encoding` | 否 | `gzip`，用于大载荷上报（解压过滤器现在只挂在 `/v1/push` 上） |
| `X-Trace-Id` | 否 | 16–64 位；采纳后本批所有回执的 `trace_id` 与之相同 |

**请求体**

| 字段 | 类型 | 必填 | 校验 | 说明 |
|---|---|---|---|---|
| `messages` | Array | 是 | 1–100 条 | 请求消息，批内按顺序逐条处理 |
| `messages[].v` | Integer | 否 | 等于 1 | 信封版本 |
| `messages[].mid` | String | 是 | 8–64 字符，`[A-Za-z0-9_-]` | 同一主体 48 小时内不重复 |
| `messages[].type` | String | 是 | §5 类型总表内 | 未知类型 → 该条 10102 |
| `messages[].ts` | String | 是 | epoch 毫秒 | 仅记录 |
| `messages[].data` | Object | 视类型 | 同原接口 | 载荷 |

**响应体（HTTP 200）**

| 字段 | 类型 | 说明 |
|---|---|---|
| `code` | Integer | 0 全部成功；10700 至少一条失败（含全部失败）；其余码表示整批未处理，此时 `data` 为 `null` |
| `data.replies` | Array | 回执数组。批次被处理时与请求等长、同序，`replies[i].reply_to` 等于 `messages[i].mid` |
| `data.replies[].code` | Integer | 该条的处理结果 |
| `data.replies[].data` | Object | 该条成功时，等于原 REST 接口响应的 `data`（形状不变，§12.3 的契约基线） |
| `error` | Array | 整批未处理时的批级错误 |
| `trace_id` `timestamp` `success` `fail` | — | 沿用 `ApiResponse` 线上形态 |

**处理规则**

1. 鉴权分两级。令牌无效 → 整批拒绝；令牌有效但无权发某类型 → 只有那一条回 10300，其余照常处理。
2. 逐条独立。每条消息在自己的事务里处理，一条失败不影响其它。批内顺序执行，后面的消息能看到前面消息的结果（等价于按顺序发多次 HTTP 请求）。
3. 每条请求恰好一条回执。
4. 幂等见 §7.2，限流见 §7.3。

**错误码 · 批级（整批未处理，`data` 为 `null`）**

| code | 场景 |
|---|---|
| 10101 | 缺 `messages` 或为空数组 |
| 10102 | `messages` 超过 100 条；`v` 不支持 |
| 10103 | JSON 无法解析 |
| 10200 | 未带令牌，且批次里有 `auth.register` 之外的消息 |
| 10201 / 10202 / 10208 | 令牌过期 / 无效 / 已吊销 |
| 10505 | 请求体超过大小上限 |

**错误码 · 条级（出现在该条回执里，与原接口一致）**

| code | 典型场景 |
|---|---|
| 10100 / 10101 / 10102 | 载荷校验失败；`message.report` 整批无一条合法仍是 10100 |
| 10210 / 10211 / 10212 | `auth.refresh`：refresh 令牌过期 / 无效或已使用 / 轮转超限 |
| 10300 | 主体无权发该类型；上报载荷 `account` 与令牌不一致 |
| 10400 / 10401 / 10402 | 资源不存在 / 唯一冲突 / 状态冲突 |
| 10500 | 该条被限流，`error[].code=RATE_LIMITED`（§7.3） |
| 10501 | 同一 `mid` 换了载荷重发 |
| 10601–10607 | 现有业务码原样沿用（账号未注册、blob 校验失败、租约失效、filter 非法、不存在、webhook_url 非法） |

**示例 · 请求（helper：一次心跳 + 一次任务汇报）**

```json
{
  "messages": [
    {
      "v": 1,
      "mid": "h-01JDZ8K3QW",
      "type": "heartbeat.report",
      "ts": "1795586400123",
      "data": {
        "account": "wxid_example0001_8316",
        "hostname": "DESKTOP-QDRMRHF",
        "client_version": "1.2.0-sync",
        "wechat_version": "4.2.0.11",
        "db_size_bytes": 157286400,
        "logged_in": true
      }
    },
    {
      "v": 1,
      "mid": "h-01JDZ8K3QX",
      "type": "task.report",
      "ts": "1795586400123",
      "data": {
        "task_id": "383840559511171072",
        "lease_id": "6f1c2a0e-3b7d-4e21-9f60-58a1d2c3e4f5",
        "outcome": "succeeded",
        "result": { "sent": true, "chat_username": "filehelper", "response": "ok" }
      }
    }
  ]
}
```

**示例 · 响应（全部成功）**

```json
{
  "code": 0,
  "message": "操作成功",
  "data": {
    "replies": [
      {
        "v": 1,
        "mid": "s-01JDZ8M0021",
        "type": "heartbeat.report",
        "reply_to": "h-01JDZ8K3QW",
        "ts": "1795586400852",
        "trace_id": "3e85ef76-d0a3-4a4f-8e17-b8e14c6ebcb7",
        "code": 0,
        "message": "操作成功",
        "data": { "server_time": "2026-11-25T14:00:00.852+08:00" }
      },
      {
        "v": 1,
        "mid": "s-01JDZ8M0022",
        "type": "task.report",
        "reply_to": "h-01JDZ8K3QX",
        "ts": "1795586400854",
        "trace_id": "3e85ef76-d0a3-4a4f-8e17-b8e14c6ebcb7",
        "code": 0,
        "message": "操作成功",
        "data": {
          "replayed": false,
          "task_status": "SUCCEEDED",
          "result": { "sent": true, "chat_username": "filehelper", "response": "ok" },
          "error": null
        }
      }
    ]
  },
  "trace_id": "3e85ef76-d0a3-4a4f-8e17-b8e14c6ebcb7",
  "timestamp": "1795586400855",
  "success": true,
  "fail": false
}
```

**示例 · 响应（第二条失败：租约已失效）** — 只列变化处：

```json
{
  "code": 10700,
  "message": "部分成功",
  "data": {
    "replies": [
      {
        "v": 1,
        "mid": "s-01JDZ8M0021",
        "type": "heartbeat.report",
        "reply_to": "h-01JDZ8K3QW",
        "ts": "1795586400852",
        "trace_id": "3e85ef76-d0a3-4a4f-8e17-b8e14c6ebcb7",
        "code": 0,
        "message": "操作成功",
        "data": { "server_time": "2026-11-25T14:00:00.852+08:00" }
      },
      {
        "v": 1,
        "mid": "s-01JDZ8M0022",
        "type": "task.report",
        "reply_to": "h-01JDZ8K3QX",
        "ts": "1795586400854",
        "trace_id": "3e85ef76-d0a3-4a4f-8e17-b8e14c6ebcb7",
        "code": 10603,
        "message": "任务租约已失效（被回收重派或易主）: 383840559511171072",
        "error": [
          { "field": "task_id", "code": "TASK_LEASE_LOST", "message": "任务租约已失效", "rejectedValue": "383840559511171072" }
        ],
        "data": null
      }
    ]
  },
  "trace_id": "3e85ef76-d0a3-4a4f-8e17-b8e14c6ebcb7",
  "timestamp": "1795586400855",
  "success": false,
  "fail": true
}
```

**性能预算**

- 非上报类单条（≤ 1 KB）P99 ≤ 100 ms，不含查询自身的耗时（查询类沿用原接口口径）。
- 100 条小消息的批次 P99 ≤ 1 s。
- 上报类沿用现状：单批 ≤ 1000 个会话，单会话 ≤ 5000 条消息。

### 6.2 API-MSG-002 拉取 `POST /v1/pull`

**请求头**：`Authorization`（必带）、`Content-Type: application/json`。

**请求体**

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `stream` | String | 是 | `task` / `delivery` / `event` |
| `limit` | Integer | 否 | 本次最多返回条数；缺省与上限见下表 |
| `wait_ms` | Integer | 否 | 没有可取消息时最多挂起的毫秒数；0 表示立即返回（即现状行为） |
| `cursor` | String | 否 | 仅 `event`：上次返回的 `next_cursor` |
| `filter` | Object | 否 | 流特定过滤，见下表 |

**响应 `data`**

| 字段 | 类型 | 说明 |
|---|---|---|
| `stream` | String | 回显 |
| `messages` | Array | 下发消息，每条是完整信封 |
| `next_cursor` | String | 仅 `event`：下一批的 `cursor` |
| `has_more` | Boolean | 是否还有可取消息（提示性） |
| `server_time` | String | 服务端时间（ISO-8601），供客户端校时 |

**三条流**

| 流 | 主体 | 语义 | `limit` 缺省 / 上限 | `wait_ms` 缺省 / 上限 | `filter` | 确认与重投 |
|---|---|---|---|---|---|---|
| `task` | client | 认领任务 | 1 / 10 | 0 / 30000 | `task_types[]` | `task.report` / `task.renew`；租约过期回队 |
| `delivery` | consumer | 认领投递（可见性租约） | 50 / 500 | 0 / 30000 | `subscription_ids[]` | `delivery.report`；租约过期回队，按退避重试，额度用尽进 DEAD |
| `event` | admin | 通知流 | 100 / 500 | 25000 / 30000 | `types[]` | 无需确认，游标即进度 |

**处理规则**

1. 有可取消息时立即取满 `limit` 返回。没有时挂起，首条到达即返回；或 `wait_ms` 到期返回空数组。不为凑批等待。
2. 认领发生在返回那一刻。挂起期间不占租约，连接中断不会留下「已认领未送达」的行。
3. 租约型流不做跨调用去重。同一行可能因租约过期被再次下发（带新的 `lease_id`），处理方须按 `task_id` / `delivery_id` 幂等，与现状一致。
4. `delivery` 流一次可覆盖该消费者的多个订阅（`filter.subscription_ids` 缺省为全部 POLL 订阅）。批内按 `(next_attempt_at, id)` 升序，同一订阅内保持先后。
5. `event` 流只保留最近若干天（可配）。`cursor` 超出保留期 → 10402，客户端不带 `cursor` 重新拉取并自行对账。
6. WebSocket 上 `wait_ms` 上限放宽到 300000（§6.3）。

**错误码**

| code | 场景 |
|---|---|
| 10102 | `stream` 非法；`limit` / `wait_ms` 越界 |
| 10300 | 主体无权使用该流（client 拉 `delivery`、consumer 拉 `task` 等） |
| 10402 | `event` 的 `cursor` 已超出保留期 |
| 10500 | 限流：HTTP 429 + `Retry-After`，同现状 |

**示例 · consumer 长轮询投递**

```json
{
  "stream": "delivery",
  "limit": 50,
  "wait_ms": 20000,
  "filter": { "subscription_ids": ["383173397166702592"] }
}
```

```json
{
  "code": 0,
  "message": "操作成功",
  "data": {
    "stream": "delivery",
    "has_more": false,
    "next_cursor": null,
    "server_time": "2026-11-25T14:00:01.100+08:00",
    "messages": [
      {
        "v": 1,
        "mid": "d-01JDZ8Q0077",
        "type": "delivery.dispatch",
        "ts": "1795586400900",
        "trace_id": "9a1c30be-52d7-4b8f-9e06-2f4a7c1d5e30",
        "data": {
          "delivery_id": "383840559527948288",
          "subscription_id": "383173397166702592",
          "lease_id": "0b7d5e2a-91c4-4f3a-8e67-1d2b9a6c4f10",
          "lease_until": "2026-11-25T14:01:00.900+08:00",
          "attempt": 1,
          "message": {
            "id": "383840559511171072",
            "dedup_key": "srv:2610972907670583257",
            "chat_username": "filehelper",
            "is_group": false,
            "sender_username": "wxid_example0001_8316",
            "type_code": "1",
            "type_name": "文本",
            "body": "你好",
            "create_time_raw": "1795586400",
            "is_revoked": false,
            "attachments": []
          }
        }
      }
    ]
  },
  "trace_id": "9a1c30be-52d7-4b8f-9e06-2f4a7c1d5e30",
  "timestamp": "1795586401102",
  "success": true,
  "fail": false
}
```

**示例 · helper 认领任务**（请求 `{ "stream": "task", "limit": 1 }`，响应的 `data.messages[]` 即 §4.2 的 `task.dispatch`。）

**性能预算**：非挂起路径 P99 ≤ 100 ms；`wait_ms` 上限 HTTP 30000、WebSocket 300000；挂起的拉取走异步 Servlet，不占容器线程；同时挂起的拉取数有上限
（`wx-sync.msg.max-pending-pulls`，缺省 256）：到了上限的拉取不进等待队列，按限流同口径回绝
（HTTP 429 + 信封 10500 + `Retry-After: 1`，WebSocket 回执 10500），调用方稍后重试即可。

### 6.3 API-MSG-003 WebSocket `GET /v1/ws`

- 地址 `ws://host/v1/ws`（TLS 下为 `wss://`），子协议 `wxsync.v1`。
- 文本帧 = 一个 UTF-8 JSON 信封。二进制帧只用于 blob 字节（§6.4）。
- 没有外层 `ApiResponse`：HTTP 的外层信封只是批容器，帧里直接是消息体。

**连接上允许的帧**

| 方向 | 帧 | 说明 |
|---|---|---|
| 客户端 → 服务端 | 请求信封 | 一条等价于推送一条；不设批量帧 |
| 客户端 → 服务端 | `pull` 信封 | `data` 等于 `POST /v1/pull` 的请求体 |
| 客户端 → 服务端 | `session.open` 信封 | 握手后的首帧鉴权 |
| 服务端 → 客户端 | 回执信封 | 请求的回执 |
| 服务端 → 客户端 | `pull` 回执 | `data.messages[]` 里是下发消息，与 HTTP 逐字段一致 |

关闭原因只用 WebSocket 的 Close 帧（状态码见下表 + reason 文本），不另设消息类型。

**规则**

1. 连接后 10 秒内必须收到 `session.open`，否则以 4408 关闭；此前的其它帧以 4401 关闭。
2. 请求帧按到达顺序逐条处理并回执。`pull` 帧挂起，不阻塞其后的请求帧。
3. 一个会话同一时刻每条流只能有一个待决 `pull`；重复 → 回执 10402。
4. 下发消息只出现在 `pull` 回执里。没有待决 `pull` 时服务端不主动下发。一条待决的 `pull` 就是订阅。
5. 服务端按 `heartbeat_interval_ms` 发 WebSocket Ping，连续两次没有 Pong 以 1001 关闭。
6. 同一主体并发会话数上限可配（缺省 16；管理台的固定令牌是同一个主体，所有管理员的全部标签页共用这一份，§12.1 #28），超出以 4409 关闭。
7. 服务端重启时以 1001 关闭。客户端退避加抖动重连，重新发起 `pull`；已认领的租约不受影响。
8. 令牌与会话生命周期见 §7.1。

**关闭码**

| 码 | 含义 |
|---|---|
| 4401 | 未认证 / 凭据失效 / 被吊销 |
| 4403 | 主体无权（例如用 refresh 令牌建立会话——它只能发 `auth.refresh`） |
| 4408 | 认证超时 |
| 4409 | 并发会话超限 |
| 1009 | 帧超过 `max_frame_bytes`。标准码 Message Too Big：容器的缓冲上限与 `max_frame_bytes` 是同一个值，超限帧由容器直接拒收并关闭，不会被整帧读进内存 |
| 4429 | 会话级限流 |
| 1001 | 服务端关闭或心跳丢失 |

**示例 · 管理台一次完整交互**（每个代码块是一帧，为便于阅读做了换行）

① 客户端 → 服务端：首帧鉴权

```json
{
  "v": 1,
  "mid": "c-7f3a9c21-01",
  "type": "session.open",
  "ts": "1795586400000",
  "data": { "token": "<管理台固定串>" }
}
```

② 服务端 → 客户端：鉴权通过

```json
{
  "v": 1,
  "mid": "s-01jdza6p4k001",
  "type": "session.open",
  "reply_to": "c-7f3a9c21-01",
  "ts": "1795586400012",
  "trace_id": "5f2b9e41-7c3a-4d18-b6e0-93a2f7d10c44",
  "code": 0,
  "message": "操作成功",
  "data": {
    "roles": ["admin"],
    "expires_at": null,
    "server_time": "2026-11-25T14:00:00.012+08:00",
    "heartbeat_interval_ms": 25000,
    "max_frame_bytes": 8388608
  }
}
```

③ 客户端 → 服务端：先发起事件长轮询，紧接着发一次查询（两帧先后发出，查询不等长轮询返回）

```json
{
  "v": 1,
  "mid": "c-7f3a9c21-02",
  "type": "pull",
  "ts": "1795586400020",
  "data": { "stream": "event", "wait_ms": 250000, "limit": 100 }
}
```

```json
{
  "v": 1,
  "mid": "c-7f3a9c21-03",
  "type": "chat.list",
  "ts": "1795586400030",
  "data": { "page": 1, "page_size": 50 }
}
```

④ 服务端 → 客户端：查询的回执先到，`pull` 仍在挂起

```json
{
  "v": 1,
  "mid": "s-01jdza6p4k002",
  "type": "chat.list",
  "reply_to": "c-7f3a9c21-03",
  "ts": "1795586400031",
  "trace_id": "5f2b9e41-7c3a-4d18-b6e0-93a2f7d10c44",
  "code": 0,
  "message": "操作成功",
  "data": {
    "list": [
      {
        "id": null,
        "account": null,
        "username": "filehelper",
        "is_group": false,
        "display_name": null,
        "last_message_at": "2026-11-25T13:59:58+08:00",
        "message_count": "56",
        "unread": null,
        "updated_at": "2026-11-25T13:59:58+08:00",
        "last_sender_username": "wxid_example0001_8316",
        "last_type_code": "1",
        "last_body": "上一条消息的摘要"
      }
    ],
    "total": "5",
    "page": "1",
    "page_size": "50",
    "has_more": false
  }
}
```

⑤ 40 秒后有一条新消息入库，挂起的 `pull` 被唤醒

```json
{
  "v": 1,
  "mid": "s-01jdza6p4k003",
  "type": "pull",
  "reply_to": "c-7f3a9c21-02",
  "ts": "1795586440900",
  "trace_id": "c81d60f2-3e97-4b07-a5d4-0f68c9b2e711",
  "code": 0,
  "message": "操作成功",
  "data": {
    "stream": "event",
    "next_cursor": "MzgzODQwNjEyMzQ1Njc4OTEx",
    "has_more": false,
    "server_time": "2026-11-25T14:00:40.900+08:00",
    "messages": [
      {
        "v": 1,
        "mid": "e-01jdza9f2c31",
        "type": "message.created",
        "seq": "383840612345678911",
        "ts": "1795586440899",
        "trace_id": "c81d60f2-3e97-4b07-a5d4-0f68c9b2e711",
        "data": {
          "id": "383840559511171072",
          "chat_username": "filehelper",
          "is_group": false,
          "sender_username": "wxid_example0001_8316",
          "type_code": "1",
          "type_name": "文本",
          "body": "你好",
          "create_time_raw": "1795586440",
          "is_revoked": false,
          "attachments": []
        }
      }
    ]
  }
}
```

`seq` 是事件自身的序号，与消息 `id` 无关。`next_cursor` 是不透明串（内部是最后一条的 `seq`），客户端带着它发起下一次 `pull`。

### 6.4 形状有变化的类型

#### `task.report`（合并 complete / fail）

| 字段 | 类型 | 必填 | 校验 | 说明 |
|---|---|---|---|---|
| `task_id` | String | 是 | 数字串 | |
| `lease_id` | String | 是 | | 认领时下发的凭据 |
| `outcome` | String | 是 | `succeeded` / `failed` | |
| `result` | Object | 否 | `outcome=succeeded` 时有效 | 执行结果，缺省 `{}` |
| `error` | String | 否 | `outcome=failed` 时有效 | 错误摘要 |
| `retryable` | Boolean | 否 | `outcome=failed` 时有效 | 缺省 `false` |

回执 `data` 为 `TaskReportResult`（`replayed` / `task_status` / `result` / `error`）。语义不变：租约失效 10603；同一 lease 的终态重放返回既有终态；`retryable=true` 且额度未尽回 PENDING，否则进 DEAD。

#### `delivery.report`（合并 ack / nack）

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `delivery_id` | String | 是 | |
| `lease_id` | String | 是 | 拉取时下发的凭据 |
| `outcome` | String | 是 | `ack` / `nack` |

回执 `data` 为 `{delivery_id, replayed}`；失败码不变（10606 租约失效、10605 不存在）。订阅归属由服务端从投递行反查并校验，请求里不再需要订阅 id。

#### `blob.put` / `blob.get`

| | `blob.put` | `blob.get` |
|---|---|---|
| 主体 | client | admin |
| 请求 `data` | `{sha256, size, content_base64?}` | `{sha256, inline_max_bytes?, binary?}` |
| 回执 `data` | `BlobUploadVO`（`sha256` / `status` / `size`） | `{sha256, size, content_base64?}` |

`content_base64` 是可选的：

- **上行**：给了就按内联字节处理；没给则字节走该绑定的字节通道。
- **下行**：`size ≤ inline_max_bytes`（缺省 1 MiB，可配）时回执带 `content_base64`；否则不带，字节走字节通道。

| 绑定 | 上行（`blob.put`） | 下行（`blob.get`） |
|---|---|---|
| HTTP | `PUT /v1/blobs/{sha256}`（`application/octet-stream`，保留现状）；小文件也可用 `content_base64` 内联 | `GET /v1/blobs/{sha256}`（保留现状）；小文件内联 |
| WebSocket | `blob.put` 文本帧之后紧随二进制帧，期间不得插入其它帧 | 请求 `data.binary=true` 时，回执之后紧随二进制帧 |

HTTP 下这两个 URL 是「两个消息接口」之外仅有的 URL。保留它们的原因是流式与浏览器原生加载（ADR-6）。

#### 下发类

| type | 关键字段 | 说明 |
|---|---|---|
| `task.dispatch` | `task_id` `task_type` `target` `payload` `lease_id` `lease_until` `attempts` | 等于现在的认领结果；`payload` 是对象 |
| `delivery.dispatch` | `delivery_id` `subscription_id` `lease_id` `lease_until` `attempt` `message` | 每行一个独立 `lease_id`；用 `lease_until`（绝对时间）代替现在的 `visibility_seconds` |
| `message.created` | 同 `delivery.dispatch.data.message` | 聊天页实时追加用；要全量字段再发 `message.get` |
| `task.changed` | `task_id` `account` `task_type` `status` `attempts` | 任务页实时刷新用 |
| `delivery.changed` | `delivery_id` `subscription_id` `status` `attempt` | 投递明细实时刷新用 |

### 6.5 三条端到端链路

**helper 同步循环**（行为与现状相同，只是端点变了）

```
循环:
  推送 [ heartbeat.report ]                        约每 10 秒一次
  下发 = 拉取(stream=task, limit=1, wait_ms=0)      现在的 claim 轮询
  有任务 → 执行 → 推送 [ message.report / relation.report / task.report ]，缺字节时走 blob.put
```

**消费者**（自动回复类）

```
循环:
  下发 = 拉取(stream=delivery, wait_ms=20000)
  处理每条消息
  推送 [ delivery.report(ack) × n, task.create(SEND_MESSAGE) × k ]     处理与建任务一次往返
```

**管理台**

```
进入仪表盘: 推送 [ chat.list, account.list, consumer.list, subscription.list, task.list, contact.list, statistic.dedup, ingest_batch.list,
              statistic.daily{days: 14, tz_offset_minutes} ]      ← 末尾这条是 v1.0.3 加的（入库趋势图，§12.1 #31）
            9 个查询合并成 1 次请求（v1.0.2 及之前是 8 条；原先各是一个并发请求）
订阅页:     列表: 推送 [ consumer.list, account.list, subscription.list{consumer_id?, enabled?, page, page_size} ]
             → [ subscription.preview{filter:{chats:[…]}} ]      ← 把摘要里点名的会话换成显示名，一页两三条（§6.6.7）
            表单: 推送 [ subscription.preview{filter} ]              ← 停手后一条（v1.2.0，§6.6.4）；编辑时已选的会话也走上面那条换显示名
            选择会话: 推送 [ chat.list{keyword?, is_group?, page, page_size} → subscription.preview{filter:{chats:[…]}} ]
            保存: 推送 [ subscription.create | subscription.update ]
打开 WebSocket:
  拉取(stream=event, wait_ms=250000) 常驻 → message.created → 当前会话追加气泡；task.changed → 任务页刷新
```

### 6.6 订阅条件 filter、会话范围与命中预览（v1.2.0）

> 语义权威仍是 `SUBSCRIPTION_DESIGN.md` §2.2 / §3（2026-12-14 同步到 v1.2）；本节按「只看这里就能正确调用」的口径，
> 把 filter 的写法、可改项、命中预览与按名字找会话一次写全。管理台订阅页怎么用见本节末（§6.6.7）。

#### 6.6.1 filter 的八个键

`subscription.create` / `subscription.update` 的 `filter` 是一个 JSON 对象，全部键都可省；`{}`（或不给）= 订阅全部消息。
**键之间是「与」**，唯一的例外是会话范围：`chats` / `groups` / `contacts` 三键之间是「**或**」——消息所在会话被其中
任意一个命中，就算在范围内；三键都没设 = 全部会话。

| 键 | 线上类型 | 语义 | 校验（违者 10604） |
|---|---|---|---|
| `chats` | `["wxid_…", "…@chatroom"]` | 会话范围 · 精确：消息的 `chat_username` 在列表里 | 字符串数组，≤ 100 项 |
| `groups` | `[{"id"?, "name"?, "remark"?}, …]` | 会话范围 · **群聊条件，只对群聊生效**（`chat_username` 以 `@chatroom` 结尾） | 条件对象数组，≤ 100 项；每项只认 `id` / `name` / `remark`，值是字符串，每个 ≤ 128 字符 |
| `contacts` | 同 `groups` | 会话范围 · **联系人条件，只对单聊生效**（不以 `@chatroom` 结尾）；`id` = 对方用户名 = `chat_username` | 同 `groups` |
| `accounts` | `["wxid_…"]` | 上报客户端账号精确（消息经 `wx_message_source_rel` 归因）；**同时限定「名字按哪些账号的通讯录算」**（见下文「会话名称目录」） | 字符串数组，≤ 100 项 |
| `senders` | `["wxid_…"]` | 发送者精确（`sender_username`）；条件存在而消息没有发送者 → 不命中 | 字符串数组，≤ 100 项 |
| `type_codes` | `["1","49","10002"]` | 类型码精确（按字符串比） | 字符串数组，≤ 100 项 |
| `keyword` | `"文本"` | `body` 子串包含（大小写敏感） | ≤ 64 字符 |
| `include_revoked` | `false` | 缺省 `true`（不落键）；`false` 时滤掉已撤回的消息 | 布尔（`"true"` / `"false"` 字面量也认） |

**会话范围怎么判**（只看消息所在的会话）：

- `chats`：会话用户名在列表里即命中。
- `groups` / `contacts`：数组里的**每一项是一条条件，同一项里写了的字段都要对上**（「且」）；数组里**任一项命中**即算
  这一类命中；一项的三个字段全留空（`{}`）= **任意群聊 / 任意单聊**。空数组 `[]` 等于没设这一类（与 `[{}]` 不是一回事）。
- `groups` 里的条件对单聊不生效，`contacts` 里的条件对群聊不生效。想「所有群 + 备注是客户的联系人」：
  `{"groups":[{}],"contacts":[{"remark":"客户"}]}`。
- 范围之外的键（账号 / 发送者 / 类型 / 关键字 / 撤回）与范围之间是「与」：范围内的一条消息还要它们都满足才入队。

**条件的三个字段各比什么**：

| 字段 | 比的是 | 取自 |
|---|---|---|
| `id` | 会话的用户名（群是 `…@chatroom`，单聊是对方 wxid） | 消息自带的 `chat_username`，不查任何表 |
| `name` | 会话「叫得出口的名字」：昵称 / 群名 / 会话显示名，**以及备注** | 会话名称目录（下文） |
| `remark` | 只认备注 | 会话名称目录 |

`name` 同时匹配备注：微信里给会话设了备注之后显示的就是备注，按名字找会话时两种都该算；只想要备注就用 `remark`。

**通配符**（三个字段通用）：`*` = 任意一串字符（可以是空），`?` = 任意一个字符（按 Unicode 码点算，一个生僻字或表情算一个），
其余字符按字面比；**不分大小写**；**整串匹配**——写 `交流群` 只匹配恰好叫「交流群」的，要「名字里包含」得写 `*交流群*`。
除 `*` `?` 之外没有特殊字符，不需要转义。几个例子（值是示意）：

| 条件 | 命中 |
|---|---|
| `{"name":"张*"}` | 名字（或备注）以「张」开头的 |
| `{"name":"*交流群"}` | 名字（或备注）以「交流群」结尾的 |
| `{"id":"?????@chatroom","remark":"客户"}` | ID 是 5 个任意字符加 `@chatroom`，**并且**备注恰为「客户」的群 |
| `{"remark":"客户"},{"name":"VIP*"}`（同一数组的两项） | 备注恰为「客户」的，**或者**名字以 `VIP` 开头的 |

**会话名称目录**：`name` / `remark` 比对用的名字不是每次查库，而是随订阅匹配器的快照一起载入内存的「名称目录」——三张表里
未删除的行：`wx_contact`（昵称 → 名字，备注 → 备注）、`wx_group`（群名 → 名字）、`wx_conversation`（显示名 → 名字；只上报了
会话层的客户端，名字只在这里有）。三条规则：

- 按**会话用户名**归并，不带账号：同一个会话在几个账号下各有一条记录时都算。订阅写了 `accounts` 时只认这些账号名下的记录。
- **通讯录里没有的会话（只有消息）没有名字**：按 `name` / `remark` 的条件对它不命中（宁窄勿宽），按 `id` 的条件照常能判。
- 目录与订阅出自同一次读取，30 秒换一份整的；订阅增删改之后即时再刷一次。通讯录里改了备注、新同步到一个群，最迟一个
  刷新周期（30 秒）后被按名称的条件认出来。

**规范化与 `filter_hash`**：保存时服务端先把 filter 规范化再算 hash——键排序、去空值、列表去重排序、数值与字符串按字面量
归一（`25` 与 `"25"` 同 hash）、`include_revoked: true` 不落键。条件数组（`groups` / `contacts`）：每项只留写了的字段，固定
`id` / `name` / `remark` 的顺序，整项重复的只留一条，再按规范文本排序。所以同一组条件换个写法、换个先后，`filter_hash`
相同——**同一消费者下条件相同的订阅只能有一棵**（`uk(consumer_id, filter_hash)`）。`subscription.get` / `.list` 回执里的
`filter` 是落库的规范形文本（JSON 字符串，不是对象）。hash 算法自 v1.1 起没变，旧订阅的 hash 不受影响。

#### 6.6.2 `subscription.create` / `subscription.update`

`subscription.create`：`{consumer_id, name, filter, delivery_mode, webhook_url, order_mode, visible_seconds, max_attempts,
backoff_base_seconds}`，除 `consumer_id` 外都可省（`filter` 缺省 `{}`，`delivery_mode` 缺省 `POLL`，`order_mode` 缺省
`PARALLEL`，三个数值缺省 60 / 8 / 30）。同消费者同条件重复建不报错，返回既有行 + `already_exists=true`。

`subscription.update`：`{subscription_id}` + 至少一个可更新字段（一个都不带 → 10101）。**`null` / 不带 = 不改**：

| 字段 | 语义 | 校验 |
|---|---|---|
| `name` | 改名称；**空串 / 空白 = 清掉** | > 64 字符 → 10102 |
| `filter` | **改条件：整份替换，不是与旧条件合并** | 非法 → 10604；与本消费者另一棵未删订阅的条件相同 → 10401（文案带那一棵的 id 与名称，本次不改）；与自己当前的条件相同 → 不动 `filter` 列 |
| `delivery_mode` | 换投递形式（`POLL` / `WEBHOOK`） | 闭集之外 → 10102；换成 `WEBHOOK` 而订阅没有订阅级地址时，回落到的消费者地址要过 SSRF 闸（10607） |
| `webhook_url` | 换订阅级回调地址；**空串 / 空白 = 清掉订阅级地址，回落消费者的地址**（v1.1 及以前空串等于没给） | 不以 `http://` / `https://` 开头或 > 512 字符 → 10102；SSRF 违规 → 10607；清掉之后回落到的消费者地址同样过闸 |
| `enabled` | 启停：`1` / `0`（停用只是停投，行还在、可再启；与删除不是一回事） | 其它值 → 10102 |
| `order_mode` | `PARALLEL` / `STRICT_FIFO`（空白 = 不改） | 闭集之外 → 10102 |
| `visible_seconds` / `max_attempts` / `backoff_base_seconds` | 可见性租约 / 最大尝试次数 / 退避基数 | 取值范围 1–86400 / 1–100 / 1–3600，越界 → 10102 |

消费者**不可换**（投递行上的 `consumer_id` 是入队时的快照）。WEBHOOK 订阅的生效地址 = 订阅级地址，没有则消费者的地址。

**哪些修改会过回调地址的闸**（含 DNS 解析，违规 10607）：给了新的 `webhook_url`；投递形式换成 `WEBHOOK` 而订阅没有订阅级
地址；清掉订阅级地址、回落到消费者的地址。只有这三种——生效地址**这一刻才换成**那个地址的时候才校验。其余修改（停用 / 启用、
改名、改条件、调数值）不碰生效地址，也就不过闸：域名解析不出来的时候，一条投不出去的 WEBHOOK 订阅至少还得停得掉、改得了条件。

**改条件的生效口径**：订阅 id 不变，`filter` / `filter_hash` 原地换；保存后匹配器快照即时刷新一次（刷新失败只记日志，
等下一个 30 秒周期），之后入库的消息按新条件入队。**不回填、不撤回**：改之前没入队的消息不会补；已在队列里的投递行照常
投递（它们是按旧条件合法入队的）。启停同理即时生效。唯一的边缘在补扫（§12.4 #6）：补扫每一轮（60 秒）按订阅**此刻**的条件、
从上一轮推进过的水位往后扫，所以改条件之后的第一轮，会把「改之前 60 秒内入库、按**新**条件命中」的消息补进来——和新建订阅时
的快照延迟边缘是同一个量级，至多一个补扫周期。

```json
{
  "v": 1, "mid": "c-7f3a9c21-04", "type": "subscription.update", "ts": "1795586400123",
  "data": {
    "subscription_id": "383173397166702592",
    "name": "交流群里的订单",
    "filter": { "groups": [ { "name": "*交流群" } ], "keyword": "订单" }
  }
}
```

#### 6.6.3 `subscription.list` 的 `enabled`

`{consumer_id?, enabled?, page?, page_size?}`。`enabled` 是可选过滤（`1` 只看启用、`0` 只看停用），只认 `0` / `1`：绑不成整数
或不是 0 / 1 → 10102。这个参数在契约里一直有，但 v1.1.0 拆除旧接口时适配层读了它却没往下传（带上等于没带），
v1.2.0 修复——管理台订阅页的「启用 / 停用」筛选靠它。

#### 6.6.4 `subscription.preview`（命中预览）

**用途**：一份条件（不必是已保存的订阅）**现在**命中哪些会话。管理台的订阅表单边填边看——通配条件是盲写的，写错一个字
就静默订阅到空。

**请求**：`{filter}`，可省 = `{}`。校验口径与保存完全相同：保存时会报 10604 的条件，预览当场报出来。

```json
{
  "v": 1, "mid": "c-7f3a9c21-05", "type": "subscription.preview", "ts": "1795586400123",
  "data": { "filter": { "groups": [ { "name": "*交流群" } ], "contacts": [ { "remark": "客户" } ] } }
}
```

**回执 `data`**：

| 字段 | 类型 | 说明 |
|---|---|---|
| `scoped` | Boolean | 条件里有没有会话范围（`chats` / `groups` / `contacts`）。`false` = 全部会话：`list` 恒为空，只给 `total` |
| `total` | Integer | 命中的会话总数（没设范围时 = 库里已知会话的总数） |
| `truncated` | Boolean | 命中数超过回执上限（50），`list` 只是前面一部分 |
| `list` | Array | 命中的会话，最多 50 个；元素见下表 |

`list[]`：

| 字段 | 类型 | 说明 |
|---|---|---|
| `username` | String | 会话用户名 |
| `is_group` | Boolean | 是不是群聊 |
| `name` | String / null | 名字（昵称 / 群名 / 会话显示名里的第一个）；没有则 `null` |
| `remark` | String / null | 备注里的第一个；没有则 `null` |
| `matched_by` | String | 被范围里的哪一类命中：`chats` / `groups` / `contacts` |

```json
{
  "scoped": true, "total": 3, "truncated": false,
  "list": [
    { "username": "10002@chatroom",     "is_group": true,  "name": "二手交流群", "remark": null,   "matched_by": "groups" },
    { "username": "10001@chatroom",     "is_group": true,  "name": "同城交流群", "remark": null,   "matched_by": "groups" },
    { "username": "wxid_demo_customer", "is_group": false, "name": "小王",       "remark": "客户", "matched_by": "contacts" }
  ]
}
```

**判定与投递同源**：条件走同一个规范化与同一份匹配谓词，名字取匹配器快照里的会话名称目录——「预览说命中」和「消息来了
会入队」是同一套语义，不会各说各话。

**两条路，看范围键里有没有按条件找会话的键**（`groups` / `contacts`）：

| filter 的形态 | 怎么算 | 查不查库 |
|---|---|---|
| 范围键里只有 `chats`（没有 `groups` / `contacts`；`accounts` / `senders` / `type_codes` / `keyword` / `include_revoked` 照常可以带） | 清单里的每个会话都必然命中：按清单逐个从名称目录取名，不把「全部已知会话」过一遍 | 不查库，只读内存里的名称目录 |
| 带 `groups` / `contacts`（可与 `chats` 并存） | 候选会话逐个判 | 一条 `DISTINCT` 查询 |
| 没设范围（`{}`，或只有 `keyword` 这类收窄项） | 不列清单，只给总数 | 一条 `DISTINCT` 查询 |

**候选会话**（后两条路用）= 名称目录里有名字的会话 ∪ 消息表里出现过的会话（`SELECT DISTINCT chat_username FROM wx_message`）。
后者兜住通讯录里没有、只有消息的会话（它们能被 `chats` 和按 ID 的条件命中）。

**只带 `chats` 时的回执**：`scoped=true`，`total` = 清单去重后的项数，`matched_by` 一律是 `chats`；`name` / `remark` 取名称目录
（带 `accounts` 时只认这些账号名下的），目录里没有的会话两者为 `null`，由调用方回退显示会话 ID。清单最多 100 项，回执仍只列
前 50 个，所以要名字的调用方按 50 个一批来问。管理台拿这个形态把会话 ID 换成显示名（§6.6.7）。

**排序**：先按命中的类别（`chats` → `groups` → `contacts`），同一类里群聊在前、单聊在后，再按显示名（备注 → 名字 → 用户名；
中文按拼音序），最后按用户名。

**代价**：走候选集的两条路，每次预览一条 DISTINCT 查询，再在内存里把候选会话逐个判一遍；按需查库，不进快照（快照 30 秒刷
一次，没必要为预览常驻这一条聚合）。只带 `chats` 的预览不碰库。回执上限 50，超出只给总数。管理台表单停手 0.4 秒才发一次。
它是查询类：不存回执（§7.2）；限流按类型计数，与其它类型一样每分钟 120 次（§7.3）。

#### 6.6.5 `chat.list` 的 `keyword`

`{account?, is_group?, keyword?, page?, page_size?}`。`keyword` 可选，最多 64 个字符（超长 → 10102，`field=keyword`），空白 =
不过滤；**不分大小写**，输入里的 `%` `_` `\` 当字面量（服务层转义，与 `contact.list` 的 `keyword` 同口径）。一个会话
「用户名本身含关键字」或「它的下列任一名称含关键字」就命中：

| 来源 | 参与匹配的列 |
|---|---|
| `wx_contact` | 用户名 / 昵称 / 备注 / 微信号（`alias`） |
| `wx_group` | 群名（`display_name`） |
| `wx_conversation` | 会话显示名 |

关键字**不按 `account` 过滤**：一个会话在哪个账号下叫什么，都是它的名字。实现上先把命中的用户名物化成一段公共表表达式
`kw`，会话行与消息聚合两条取数路径都是 `IN (SELECT username FROM kw)`（哈希半连接）；不带关键字时它是一张空表。
代价：仍然是每取一页扫一遍消息表做聚合（§12.1 #26），多出的是三张关系表各一次 `ILIKE` 扫描（通讯录量级）。
管理台「选择会话」弹窗靠它按名字找会话：每页 50，停手 0.3 秒查一次。

#### 6.6.6 错误码（v1.2.0 有变化的）

| code | 场景 |
|---|---|
| 10604 | filter 非法，文案「订阅 filter 非法: …」。原有：未知键 / 列表键的值不是数组 / 列表 > 100 项 / `keyword` > 64 字符 / `include_revoked` 非布尔。**新增**：`groups` / `contacts` 的值不是由条件对象组成的数组 / 含 `id` `name` `remark` 之外的字段 / 字段值不是字符串 / 条件数组 > 100 项 / 单个条件字段 > 128 字符 |
| 10102 | **新增**：`subscription.update` 的 `name` > 64 字符；`subscription.list` 的 `enabled` 不是 0 / 1；`chat.list` 的 `keyword` > 64 字符。不变：`delivery_mode` / `order_mode` 不在闭集、三个数值越界、`webhook_url` 形式不对、`enabled`（update）不是 0 / 1 |
| 10401 | **新增**：`subscription.update` 把条件改成「本消费者另一棵未删订阅已有的条件」，本次不改 |
| 10605 | 订阅 / 消费者不存在或已软删（不变） |
| 10607 | `webhook_url` 过不了 SSRF 闸（不变）；`subscription.update` 里生效地址这一刻才换成某个地址的三种修改（给了新地址 / 换成 `WEBHOOK` 而回落到消费者的地址 / 清掉订阅级地址）同样触发；其余修改不过闸（§6.6.2） |
| 10101 | `subscription.update` 一个可更新字段都没带（不变）。空白的 `name` / `webhook_url` 算「带了」（= 清掉），空白的 `delivery_mode` / `order_mode` 不算 |

#### 6.6.7 管理台订阅页怎么用

不用手写 JSON：

- **列表**：条件写成一个个标签——「会话：张三、同城交流群」「群聊：群名 *交流群」「联系人：备注 客户」是订阅的范围，
  账号 / 发送者 / 类型 / 关键字 / 不含已撤回是收窄项；同一类超过 3 条的并成「等 N 个」；没设条件显示「全部消息」。可按
  消费者与启用 / 停用筛选；行内启停，行内「编辑」「投递」「删除」。行内启停以开关那次修改为准，晚到的旧列表回包不会把开关拨回去。
- **会话显示名从哪来**：列表的条件摘要、表单里已选的会话、选择会话弹窗，三处的会话 ID 都换成显示名（备注 → 名字 → 会话 ID），
  走 `subscription.preview` 只带 `chats` 的形态（§6.6.4，50 个一批）。名字取自与条件判定同一份名称目录，所以群显示的是群名，
  不是 `xxx@chatroom`；界面上的名字和「按群名 / 备注订阅」实际匹配的名字是同一份。列表页每行只解析摘要里点名的头 3 个，
  一页两三条预览；表单解析全部已选会话；选择会话弹窗每页解析一次。同一个会话的名字 60 秒内不重取（正在取的合并成一次）：
  列表每刷新一遍、弹窗每翻一页都会来问一轮，不设这道闸每一轮都是白问，还占着 `subscription.preview` 的限流额度（表单里的
  命中预览用的是同一份额度）。**已知限制**：名称目录随快照 30 秒刷新、界面上的名字 60 秒内不重取，刚同步进来的会话、刚改的
  备注最迟约 90 秒后跟上，之前显示会话自带的显示名 / 用户名。（聊天页另有一套：仍用 `contact.list {usernames}` 解析备注与
  昵称，通讯录里没有的会话——多半是群——用会话行自带的显示名兜底，不再显示成 `xxx@chatroom`。）
- **新建 / 编辑**（同一个表单）：
  - **名称**：新建时必填，编辑时选填（留空 = 不起名 / 清掉名称）。接口允许无名订阅，管理台新建时要求起名是
    防手滑——表单预选了第一个消费者，名称也能留空的话点一下「保存」就建出一棵「全部消息」的订阅。
  - **选择会话**：弹窗里分页列出有会话记录或有消息的会话（`chat.list`），可按 ID / 名称 / 备注 / 群名搜索、按群聊 / 单聊
    过滤，逐个勾选（也可「选中当前列表」），最多 100 个——选满之后再点，提示上限，复选框不会显示成勾上；「加载更多」按会话去重。
    点「确定」才交回表单。
  - **指定群聊** / **指定联系人**：一行一条条件，字段分别是 群ID / 群名 / 群备注 与 ID / 昵称 / 备注，都支持 `*` `?`；
    同一行填了的多项要同时满足，整行留空 = 任意群聊 / 任意单聊（行尾会标出来）。
  - **命中预览**：条件一改，停手约 0.4 秒就显示「命中 N 个会话」，可展开看是哪些（最多 50 个）；没设范围时显示会话总数；
    条件非法当场显示原因。
  - **更多条件**（收起；编辑时原本设了这些条件的会自动展开）：账号 / 发送者 / 消息类型 / 关键字 / 是否包含撤回消息。
  - **投递设置**（新建时收起，编辑时摊开）：顺序模式、可见性租约、最大尝试次数、退避基数。三个数值空着 = 用服务端缺省
    （60 / 8 / 30，输入框里的占位提示就是它）；编辑时把某个数值清空 = 恢复缺省。
  - **查看 JSON**（收起，只读）：这份表单交回去的条件，也就是服务端会保存的规范形。
  - 编辑时消费者不可换；Webhook 地址留空 = 用消费者的地址（保存时清掉订阅级地址）。
- **编辑**：名称、条件、投递形式（POLL ↔ WEBHOOK）、回调地址与各项参数都能改。改动对之后入库的消息生效，已在队列里的
  投递不受影响；改成与同一消费者另一棵订阅相同的条件会被拒（10401），表单原样提示原因。
- **手机上**：表单全屏，条件行的几个输入框上下排，每格亮出自己的标签。列表在容器放不下整张表时自动逐行堆叠成卡片
  （每个单元格一行「列名 | 值」，空格子不占行、右对齐的数字列名照样靠左），不用横向滑动；容器够宽自动变回表格
  （`FcTable` 的 stack 模式，2026-12-15）。投递明细的抽屉放宽到 `min(940px, 100vw)`，手机上全屏。
- **选不到的会话**：「选择会话」只列有会话记录或有消息的会话。通讯录里有名字、但两者都没有的联系人 / 群在那里选不到，
  用通配条件订阅（命中预览里看得到它）。

#### 6.6.8 订阅记录与队列管理（v1.2.1）

投递队列本就是 MQ 的账本语义：一行投递 = 一个消费者对一条消息的投递记录，状态机 `PENDING → DISPATCHED → DELIVERED / DEAD`；
v1.2.1 增加 terminal 态 `SKIPPED`。管理台新增「订阅记录」页，把「每个消费者从订阅里收到过什么、还积着什么」摊开。
队列管理只动投递行——**原消息不动**（`wx_message` 不带投递状态，投递表里存的也不是消息原数据，消息摘要按需联查）。

- **`delivery.stats`**（积压概览）：`{consumer_id, subscription_id}` 都可省，省 = 全库。回执
  `{totals: {pending, dispatched, delivered, dead, skipped, oldest_pending_at}, subscriptions: [...]}`——`totals` 是一条全库聚合，
  `subscriptions[]` 按订阅分组（带订阅名 / 消费者名，没有名字的订阅 `name` 为 null，消费方回退显示 id），按待投递数降序取前
  500 棵，带 `last_delivery_at`；`oldest_pending_at` 是最老一条 PENDING 的入队时间（无积压为 null）。计数是 Long，JSON 落成
  字符串（全局 Long→String 口径）。
- **`delivery.skip`**（跳过一条）：只对 `PENDING` 行生效——`DISPATCHED` 的租约在别人手里（10402），终态行没有「跳过」可言
  （10402）。`SET status='SKIPPED', lease_id/lease_until/response_code 置空, error='skipped by admin'`；`next_attempt_at` 保留
  （列 NOT NULL，终态行靠它留档）。竞态按条件更新的命中行数兜底：没命中（刚好被认领/已终结）→ 10402。权限同 `redeliver`：
  消费者只能跳自己的行（跨主体的行按不存在报 10605，不暴露存在性），admin 可跳任何行。
- **`delivery.skip_pending`**（清队）：一棵订阅的全部 `PENDING` 一次置 SKIPPED，回执 `{skipped: n}`（订阅不存在 → 10605）。
  **不发逐行 `delivery.changed`**——清一次可能几百行，逐行事件只会刷屏；发起动作的管理台自行刷新，其他订阅方以
  `delivery.stats` 为核对口径。
- **`delivery.redeliver`（放宽）**：接受 `DELIVERED` 与 `SKIPPED`（都回 `PENDING`；`error` 清空、`attempts` 保留、
  `response_code` 清空）。`SKIPPED → PENDING` 就是「重订阅 / 找回」：跳错了、想再收一次，从「已跳过」一档重投。
  `PENDING` 行仍拒（10402，重复入队），`DISPATCHED` 仍走租约语义（10402）。
- **保留与清理**：SKIPPED 是终态、留档可追溯（`error='skipped by admin'`）；保留期清理任务从「只扫 DELIVERED」放宽为
  `IN ('DELIVERED', 'SKIPPED')`——跳过的行不占着队列，但也不永生。
- **删除订阅 = 级联清队（v1.2.1）**：软删订阅（`is_deleted=1 + enabled=0`）的同时，把它未投递的 PENDING 行整队置
  SKIPPED、`error='subscription deleted'`（与手动跳过的 `'skipped by admin'` 区分来源）。投递行保留（账本只增不删、
  记录页可见），但不留假积压——认领查询全部排除已删订阅，这些行原本永远停在 PENDING、还被积压统计的 totals
  算进去；历史终态行（DELIVERED / SKIPPED / DEAD）不动。由此积压统计的口径自洽：totals 是全库账本（含已删订阅
  的历史终态行），按订阅分组只列活订阅。
- **管理台（订阅记录页）**：五档积压卡（待投递 / 投递中 / 已投递 / 死信 / 已跳过；点击卡片 = 把列表筛到那一档）+
  最老待投递一行 + 消费者 / 订阅 / 状态筛选 + 分页表格（行内：订阅名 / 消费者名 / 消息类型·会话·正文摘要就地回填）。
  行内动作：`PENDING` →「跳过」，`DELIVERED` / `SKIPPED` →「重投」，都先弹确认。`delivery.changed` 事件驱动刷新（清队除外，
  见上）。订阅页的投递抽屉里另有「跳过全部待投递」（`delivery.skip_pending`），抽屉的状态筛选加「已跳过」档、
  已跳过的行同样给「重投」。
- **错误码**：不新增数字码——行不存在 / 不是你的行 → 10605；状态不允许 → 10402；订阅不存在 → 10605；
  参数缺失 / 非法 → 10101 / 10102。`delivery.stats` 是查询，不存回执（自然幂等）。

### 6.7 账号运行态与多账号筛选（v1.3.0）

接入方的原始诉求：「要可以看到注册上来的微信号及在线状态；当前只能单一微信消息源；查询、订阅要以微信号为过滤条件」。v1.3.0 把
`wx_account` 从「注册过的身份」升级为「运行中的数据源视图」：谁能收任务、谁的微信库还活着、消息从哪个号来，都在同一张账号页上看，
并且查询 / 订阅 / 投递 / 任务全线支持按账号过滤。

#### 6.7.1 在线语义：心跳与 task 拉取是仅有的两个活性入口

- **写入口只有两个**：`heartbeat.report`（每次心跳 `last_seen_at = now`，同时落客户端观测：hostname / client_version /
  wechat_version / db_ok / db_size_bytes / task_mode / task_types / heartbeat_interval_seconds，字段全量可选、缺字段 ≠ 清字段）
  与 task 流的每次**外部**拉取（见 6.7.2）。`token.refresh` / `token.issue` / 任何管理查询都**不写**任何在线字段——
  「refresh token 还在轮转」不代表微信号活着，反过来心跳在、refresh family 过期也不影响在线判定。
- **在线不落一个会过期的布尔**：`online` 是 `account.list` / `account.get` 读取时按
  `last_seen_at >= now - 窗口` 现算的。窗口 = `max(30, wx-sync.account-online-seconds[缺省 90],
  heartbeat_interval_seconds × 3)`——显式上报间隔的给三个心跳周期，没上报的按旧 helper 的 10 秒节拍给 90 秒兜底。
  SQL 过滤与 VO 判定共用同一套窗口公式（`AccountService.freshSql` / `AccountVO.fresh`），同一次请求共用同一个 `now`，
  避免同一行在列表与详情两处跨在线边界。
- **presence 三态**：`NEVER`（从未收到心跳）/ `ONLINE` / `OFFLINE`，另回 `presence_expires_at` 便于调用方预判翻红时刻；
  `online=false` 时用 presence 区分「从未上线」与「曾在线后离线」。

#### 6.7.2 task 流活性只在每个外部请求的入口记一次

长轮询（`GET /v1/ws` 的 task 流，缺省 500ms 兜底复取）意味着一次 HTTP 请求内部会取件很多次——若每次复取都写账号，
一个挂着不动的连接就能把自己「刷成在线」。v1.3.0 给 `PullStream` 加了 `onPoll` 钩子：

- 钩子只在 `MessagePullService.fetch()` 的**外部入口**调一次（每个 HTTP / WS 帧各一次），500ms 兜底复取不经过它；
- 只有 task 流实现它：`TaskPullStream.onPoll` → `TaskService.observeTaskPoll(account, taskTypes)`——
  校验绑定与 task_types 后，一次事务写 `last_seen_at` + `last_task_poll_at` + `last_task_poll_types`
  （`null` / 空串严格区分：空串 = 拉全部类型，NULL = 尚未观察过）；
- **空手拉取也算拉取证据**——拉了但没领到任务，同样是「这个号还在接任务」的事实；
- `task.claim` 真正领到任务时另记 `last_task_claim_at`（领不到不写，claim 不再重复写 last_seen / last_task_poll）。

#### 6.7.3 task_state / accepting_tasks 与 `task_types_declared`

`account.get` / `account.list` 每行回传：

| 字段 | 取值 | 含义 |
|---|---|---|
| `task_state` | `READY` / `OFF` / `IDLE` / `OFFLINE` / `UNKNOWN` | UNKNOWN=从未心跳；OFFLINE=心跳过期；OFF=显式 off；IDLE=在线但 task 拉取不新鲜；READY=可接单 |
| `accepting_tasks` | boolean | READY 的布尔形态：心跳新鲜 ∧ task 拉取新鲜 ∧ 显式模式 ≠ off ∧ **没有显式声明空能力** |
| `task_mode` | 显式 `off/on/hybrid` 小写；旧客户端为观察值 `on/hybrid/custom` | 观察口径：无过滤拉取=on，只拉 SEND_MESSAGE/PROBE=hybrid，其它组合=custom；`task_mode_observed=true` 表示是推断值 |
| `task_types` | 能力 CSV | 显式声明优先；未声明的账号回「最近一次拉取过滤器」 |
| `task_types_declared` | boolean | **是否收到过显式 task_types**。`true + []` = 客户端明确声明无任务能力（永不 READY，哪怕它还在心跳/拉取）；`false + []` = 未声明（不过滤），两者必须区分 |

评审 M3 的缺口正落在这里：只看 `task_types` 是否为空，会把「声明了空能力但仍挂着拉取连接」的账号误判 READY。

#### 6.7.4 `account.list` 三个可选筛（分页前生效）

`keyword`（ILIKE 匹配 account / wxid / hostname，转义 `%` `_` `\`）、`online`（活性窗口谓词取不取反）、
`accepting_tasks`（整个 READY 谓词取不取反）。三个筛都发生在 **SQL 分页之前**——筛选「当前不可接单」时要包含
离线 / off / 从未拉取 / 拉取中断的所有行，只筛当前页会漏。排序仍按 id 倒序。

#### 6.7.5 查询 / 订阅 / 投递的账号过滤

| 类型 | 新可选参数 | 口径 |
|---|---|---|
| `message.list` | `account` | 只看该账号**来源**的消息（`wx_message_source_rel`），计数同口径 |
| `chat.list` | `account`（已有，语义升级，见 6.7.6） | 指定账号 = 只出行该账号的会话；不指定 = 账号 × 会话全表 |
| `subscription.list` | `account` | 「**对该账号生效**」的订阅：`filter.accounts` 缺失 = 全局订阅（所有账号都算生效）；否则 JSON 数组须含该账号（`jsonb_exists`）。只看订阅声明，不验证账号已注册 |
| `delivery.list` | `account`（v1.2.1 的 `consumer_id` / `status` 之上） | **双重条件**：消息来源含该账号 **且** 该行的订阅对账号生效（同一个 `jsonb_exists` 判定，子查询 `scope_sub`）。只按消息来源过滤会把全局订阅投给别的账号来源的消息也算进来，评审 M4 指出后收严 |
| `delivery.stats` | `account` | totals 与按订阅行**同口径**：都 JOIN 未删订阅 + `jsonb_exists(filter->'accounts')`——v1.2.1 的 totals 是全库账本，账号化后若只按订阅行过滤、totals 不动，两边对不上（评审 M4） |

任务域在 v1.3.0 之前就有 `account`（`task.list` / `task_runs.list`），本次未动。

#### 6.7.6 `chat.list`：账号 × 会话的多账号会话模型

v1.2.x 的 `chat.list` 在不带 `account` 时按会话 username 聚合，多个账号共用同一群时只出一行——管理台聊天页没法
回答「这条草稿是发给哪个号的那只群」。v1.3.0 升级为**账号 × 会话**出行：

- 聚合 CTE 按 `(来源账号, chat_username)` 分组；无来源关系的会话行（旧数据）用 LEFT JOIN 保留、`account` 回 null；
  带 `account` 参数时该参数直接参与分组（该账号没消息的会话也出行）。
- 摘要（最后一条消息）按 `(account, username)` **逐对**取（`lastMessagesByChats(scopes)`：VALUES + LATERAL），
  不再用「同一 username 的最后一条」顶替——同名群在 A、B 两号各有一行，各自回各自账号的最后一条。
- 旧 helper / 旧调用方不带 `account` 时拿到的行集是「多出同名群行」的严格超集，`account` 字段原本就在行里，契约向后兼容。

管理台聊天页据此做复合选择键（账号 + 会话）：选中、草稿、回显、发送归属都挂在 `(account, chat)` 上，
同名会话互不串——评审 H1/H2 修复。

#### 6.7.7 `message.created` 载荷新增 `source_accounts`

事件流与 WS 实时推送的 **`message.created`** 载荷新增 `source_accounts`（该消息的来源账号列表，按入库关系聚合、排序去重）：
消费方与前端据此判断「这条实时消息属不属于我正看着的账号」；一消息多来源（跨号同群）时每行都带全量来源。
批量回填走 CHUNK 查询，不逐行 N+1。**订阅投递的载荷不带这个字段**——`delivery.dispatch` 与 POLL 拉取的
`DeliveryMessageVO` 维持 v1.2.x 形状（消费方按订阅收消息，订阅本身就带账号范围，不需要再标来源）。

#### 6.7.8 管理台「微信账号」页与兼容性

- 原「令牌」页（路由仍是 `/tokens`）升级为「微信账号」页，两个标签：「账号与状态」（运行视图：每行在线状态
  presence、最近任务拉取 / 领取、`db_ok` / 微信版本 / 库大小、待办 / 运行 / 死信任务计数、`task_mode` /
  `task_types`（含「显式无能力」标记）；行内动作「详情」抽屉与「签发令牌」；顶部给「在线 / 接单中」快捷筛与
  关键字搜索，对应 6.7.4 三筛）与「注册码」（签发 / 作废，原功能原样）。
- 账号筛选下拉（聊天 / 消息 / 通讯录 / 订阅 / 记录 / 任务六页共享同一组件）**全量分页拉取**（200/页循环到
  `has_more=false`，不再受首页 20 行截断）+ 15 秒静默刷新，新注册 / 注销的账号不刷新页面也能出现 / 消失
  （评审 L11/L12；订阅页表单里的账号多选与列表筛选共用同一份清单，随下拉一起刷新）。**规模边界**：15 秒一次的
  全量重拉走同一主体的 WS 配额（每类每分钟 120 次），账号上千的多账号部署里会被限流、静默保留旧清单——
  到那个量级时下拉应改为按需（打开时取一次 + 手动刷新），不为本轮已实现的行为兜底。
- **兼容性**：请求类型仍为 53，无新类型；`heartbeat.report` 的全部新字段可选，旧 helper 不改一行协议照常工作
  （其在线状态由心跳推进、任务模式由拉取观察）。v9 迁移只加 9 个可空列，幂等可重复执行，无索引无回填。

---

## 7. 横切关注点

### 7.1 鉴权与令牌

**HTTP**：`Authorization: Bearer <令牌>`，与现状相同。管理台固定串仍由现有过滤器透明兑换。

**WebSocket**：首帧 `session.open`，令牌放在 `data.token`。不用 URL 查询参数（会进访问日志与代理日志），也不用子协议带令牌（ADR-8）。可接受的令牌种类与 HTTP 相同。

**会话生命周期**（按实测的框架语义）

| 事实 | 数值 | 对设计的影响 |
|---|---|---|
| access 会话闲置窗口 | 1800 秒，每次鉴权通过续满 | 连接上只有心跳和待决 `pull` 时不会自然续期，所以要下面第 1 条 |
| access 硬上限 | JWT `exp`：admin 2 小时、client 90 天 | 到点必须换令牌，所以要下面第 2 条 |
| refresh 族有效期 | 30 天 | 续期凭据 |

WebSocket 上的规则：

1. 连接存续期间，服务端按 `renew-increment` 节拍为会话凭据续闲置窗口，等价于客户端一直在轮询。
2. 硬上限由 `session.open` 回执的 `expires_at` 告知。到期之前，客户端推送 `auth.refresh` 换到新令牌，并在同一连接上重发 `session.open` 续接；主体必须与原会话相同，否则 10300。
3. 未续接则到期以 4401 关闭。令牌被吊销同样以 4401 关闭。
4. 管理台固定串主体由服务端透明重签，`expires_at` 为 `null`，客户端无动作，连接不中断。缓存的 JWT 不再有效时（管理台闲置超过滑动窗口；或同一个主体在别处又签了一枚——框架的会话是一个主体同时只有一枚有效，旧的那枚被判 10205）下一次请求当场重签（`AdminUiStaticTokenService`；后一种情况是 2026-11-28 修的，此前要重启才恢复）。

**两级鉴权**：令牌无效 → 整批拒绝；令牌有效但类型 / 流不匹配 → 仅该条 10300（§5.7）。

### 7.2 幂等

`mid` 取代 `Idempotency-Key`（ADR-4）。

- **键**：`(主体, mid)`。主体的取值：client 用 `claims.account`，admin 用 `uid`，consumer 用 `consumer_id`，匿名用客户端 IP。
- **值**：首次回执 + 请求体哈希。**保留**：48 小时，同现状。
- **同 `mid` 同载荷** → 回放首次回执，不重复执行。**同 `mid` 换载荷** → 10501。
- **只此一次的凭据**（令牌对、注册码、`poll_token` / `webhook_secret`）因此变得可恢复：响应丢失后在窗口内重发同一 `mid` 即可取回。代价是同一主体在窗口内可以重复取回，需评审确认（§11）。
- 匿名请求的 `mid` 必须随机且不可预测（≥ 128 位熵），否则别人猜中 `mid` 就能取走注册得到的令牌对。

**按类型的幂等策略**

| 策略 | 类型 | 理由 |
|---|---|---|
| 存回执，48 小时 | 其余全部命令 | 网络重试安全；只此一次的凭据（令牌对、注册码、`poll_token` / `webhook_secret`）因此可由同一主体取回 |
| 不存回执（自然幂等） | 全部查询类（24 个类型；v1.2.0 起含 `subscription.preview`） | 重试天然安全；管理台轮询每次都是新 `mid`，存回执只会撑大 Redis 并回放旧数据 |
| 不存回执（自然幂等） | `heartbeat.report` `blob.put` `task.renew` `task.report` `delivery.report` | 心跳与续租重复执行无差别；blob 按内容寻址；两类汇报凭 `lease_id` 幂等 |
| 不适用 | `pull` `session.open` | 认领有副作用，不做幂等；每次用新的 `mid` |

心跳不存回执，直接消掉 §2.3 里那 2.3 万个键的来源。

### 7.3 限流

端点收敛后不能再按 URL 限流，改为**按消息类型**计数。配额沿用原端点的档位——那些端点拆除（2026-12-03）后，档位留给了对应的消息类型 / 流：

| 计数对象 | 配额 | 原端点（已拆除，blob 通道除外） |
|---|---|---|
| 推送里的 `message.report` | 30 次 / 分钟 | `/v1/reports/messages` |
| 推送里的 `relation.report` | 6 次 / 分钟 | `/v1/reports/relations` |
| 推送里的 `blob.put` | 60 次 / 分钟 | `PUT /v1/blobs/{sha256}` |
| 推送里的 `auth.register` | 6 次 / 分钟 / IP | `/v1/auth/register` |
| 拉取 `stream=delivery` | 600 次 / 分钟 | `GET /v1/subscriptions/{id}/messages`（原 POLL 拉取） |
| 其余类型与其余流 | 120 次 / 分钟 | 框架缺省档 |

- **推送逐条裁决**：被限流的消息回执 `code=10500`，`error[0].code=RATE_LIMITED`，`error[0].message` 带建议等待秒数；同批其它消息照常处理。HTTP 状态仍为 200，响应头带 `Retry-After` 与 `X-RateLimit-*`（取被限流条目的最小等待）。
- **拉取整请求裁决**：HTTP 429 + 信封 10500，与原接口相同。
- **维度**：HTTP 仍按客户端 IP（框架 1.10.0 的限制，与原接口相同）；WebSocket 可按会话主体计数，是相对现状的改进。实现口径：WebSocket 按主体 scope 计数，同一主体的所有会话共用额度——管理台的固定令牌是一个主体，也就是所有管理员的全部标签页合起来每类每分钟 120 次。回环地址在白名单里，本机的 HTTP 调用不计数。

### 7.4 大小与批量

| 项 | 规则 |
|---|---|
| 单次推送条数 | 1–100 条（mc-api-spec：N ≤ 100 同步处理） |
| 推送请求体 | 支持 `Content-Encoding: gzip`；体积上限与解压上限做成配置项，缺省值在实现时按现网最大批次实测后确定 |
| 上报类消息 | 建议单独成批：一条 `message.report` 就可能很大，混在小消息旁边会拖慢整批 |
| WebSocket 帧 | 上限 `max_frame_bytes` 可配，在 `session.open` 回执里告知；超限以 1009 关闭。大上报按会话拆成多条 `message.report` |
| 拉取 | `limit` 上限见 §6.2 |

### 7.5 错误码

不新增数字码，全部沿用现有分段（101xx 参数、102xx 认证、103xx 权限、104xx 资源、105xx 限流与重复提交、106xx 本服务业务码、10700 部分成功）。新增的只有两个字段级子码与一组 WebSocket 关闭码：

| 子码 | 出现在 | 场景 |
|---|---|---|
| `UNKNOWN_TYPE` | `error[].code`，`field=type` | 请求的类型不在总表里（条级 10102） |
| `RATE_LIMITED` | `error[].code` | 该条被限流（条级 10500） |

v1.2.0（§6.6.6）不新增数字码：订阅条件的新校验都落在 10604，参数类落在 10102，「改成另一棵订阅已有的条件」落在 10401。

### 7.6 追踪与观测

- 一次 HTTP 推送对应一个 `trace_id`，批内所有回执与日志行共用；客户端可用 `X-Trace-Id` 传入。
- WebSocket 上每个请求帧各自生成 `trace_id`，在回执里带回。
- 日志与指标按 `type` / `stream` 打标签：条数、P50 / P99 耗时、回执码分布；拉取另记挂起时长与空返回率。
- 限流、幂等回放、权限拒绝三类事件单独计数，便于发现配置问题。

### 7.7 WebSocket 安全

- 令牌不进 URL（§7.1）。
- 校验 `Origin`：缺省只接受与管理台同源的连接，白名单可配。
- `session.open` 失败按 IP 限次（缺省 10 次 / 分钟），防在线猜令牌。
- 每会话待决 `pull` 数、并发会话数、帧大小都有上限（§6.3）。

---

## 8. 版本与兼容

| 变更 | 是否兼容 | 做法 |
|---|---|---|
| 新增消息类型 | 兼容 | 直接加；客户端忽略不认识的下发类型 |
| 新增可选字段 | 兼容 | 直接加 |
| 删除或改名类型、删除字段、改字段类型或语义 | 不兼容 | 升 `/v2`，同时递增信封 `v` |

- 旧客户端收到不认识的下发类型：`event` 流里直接忽略；租约型流的下发类型是固定的（只有 `task.dispatch` / `delivery.dispatch`），不会出现不认识的信封类型。
- 旧 helper 收到不认识的 `task_type`：沿用现行规则，`task.report` 回 `failed` 且 `retryable=false`。
- **v1.2.0 的兼容性**（§12.4「契约变化」）：新增的两个 filter 键、一个查询类型、一个可选参数都是加法；`subscription.update` 可改名称 / 条件是放宽（v1.1.1 的入参里没有这两个字段）。有两处不是纯加法，但只影响「显式传了那种值」的调用：`webhook_url` 传空串从「没给」变成「清掉订阅级地址」；`subscription.list` 的 `enabled` 传 0 / 1 之外的值从「被忽略」变成 10102。
- **旧 REST 端点已拆除（2026-12-03，v1.1.0）**：v1.0 到 v1.1.0 之间它们保留并带 `Deprecation: true` / `Link` / `Sunset` 响应头；wxbot-helper 迁到本接口并与服务端联调通过之后，50 个端点连同废弃头一起下线（§2.4）。现在打这些路径一律 404，带不带令牌、换不换方法都一样。blob 字节通道 `PUT` / `GET /v1/blobs/{sha256}`仍在（ADR-6）。

---

## 9. 实施切分

> 2026-11-27：按「不分期、完整实现」的口径一次落地，阶段 1–3 全部完成（验收证据见 §12.3）；
> 阶段 4（helper 迁移）当时不在范围内——它是另一个仓库里的 C++ 客户端；它后来迁到了本接口，并作为阶段 5（拆除旧端点）的前提与服务器端做了联调。

| 阶段 | 内容 | 数据库 | 验收 |
|---|---|---|---|
| 1. 通道层 | `POST /v1/push`、`POST /v1/pull`；信封、网关、类型注册；49 个请求类型的适配器与 2 条租约型流；`mid` 幂等存储；按类型限流 | 无变更 | 每个类型一条「新旧等价」契约测试：同一入参下，旧端点响应的 `data` 与新回执的 `data` 相同、错误码相同 |
| 2. WebSocket | `GET /v1/ws`、`session.open`、会话生命周期；管理台改用统一客户端并合并仪表盘请求 | 无变更 | 两种传输下同一请求的回执 JSON 逐字节一致；管理台功能回归 |
| 3. 事件流 | 事件表 + 事务性发件箱；`event` 流与 5 种事件里的 3 种；聊天页 / 任务页实时刷新；旧端点标记废弃 | 新增 1 张事件表 | 断连重连后不丢事件（游标内）；入库高峰下游标不跳漏 |
| 4. 迁移评估 | helper 是否迁到 HTTP 推送 / 拉取；WEBHOOK 载荷是否升级为信封 | — | 单独评审 |
| 5. 拆除旧端点（2026-12-03 追加） | 旧 REST 同步接口下线：12 个 Controller + 废弃头过滤器 + `Idempotency-Key` 接线 + 只服务旧端点的限流档；适配器落 `msg/handler/`，列表查询下沉到 Service；仓库脚本改走本接口 | 库：v8 删 `wx_account.last_sync_at`（可选）；Swagger UI 下线（v1.1.1） | wxbot-helper × 服务端联调（`scripts/helper_sync_check.py`）；回执形状 / 错误矩阵对拆除前的基线逐项相同；原路由逐条 404；Swagger 端点 404；没匹配上的请求留下一行 `[资源不存在]` 日志 |
| 6. 订阅管理优化（2026-12-14 追加） | 会话范围条件 `groups` / `contacts`（通配符、名称目录进匹配器快照、补扫分两段）；`subscription.update` 可改名称 / 条件 / 投递形式；`subscription.preview`；`chat.list` 的 `keyword`；修 `subscription.list` 的 `enabled`；管理台订阅页换成表单 | 无库表变更 | 单测（`SubscriptionFilterTest` 等）+ 真库（`SubscriptionDeliveryIntegrationTest` K 段）+ 契约基线重录（40 种形状 / 88 行）+ 管理台探针；数字见 §12.4 |

**服务端骨架**（阶段 1）

```
msg/
  MessageEnvelope.java          信封：请求 / 回执 / 下发共用一个结构
  MessageController.java        POST /v1/push、POST /v1/pull
  MessageGateway.java           鉴权分派、逐条执行、幂等、限流、回执组装
  MessageTypeHandler.java       接口：type() / role() / handle(principal, data)
  handler/…                     49 个薄适配器，按领域分包，各自调用现有 Service
  PullStream.java               接口：stream() / pull(principal, limit, waitMs, cursor, filter)
  MessageWebSocketHandler.java  GET /v1/ws（阶段 2，需引入 spring-boot-starter-websocket）
```

实现时要注意的三点：

1. **事件表的顺序**：事务提交顺序不等于 ID 顺序，直接拿雪花 ID 当游标会漏事件。入队前取事务级 advisory lock，保证 ID 顺序等于提交顺序（本服务写入速率很低，代价可忽略）。
2. **挂起的拉取**：用异步 Servlet（`DeferredResult`）实现，唤醒靠 ingest 事务提交后按主体通知，另有 500 毫秒的兜底复核。
3. **线程上下文**：HTTP 下框架拦截器会填 `TokenContext`；WebSocket 帧在自己的线程上处理，处理前需按会话主体手工填入、处理后清理。

---

## 10. 设计决策记录

| # | 决策 | 没选的备选 | 理由 |
|---|---|---|---|
| ADR-1 | 查询经推送发出，回执随推送返回 | 查询走拉取 | §3.4 |
| ADR-2 | 回执随推送响应内联返回，不设回执收件箱 | 纯邮箱模型：回执经拉取取回 | HTTP 下每个请求要两次往返，服务端还要持久化回执；`mid` 幂等回放已经覆盖「响应丢失后取回」 |
| ADR-3 | 外层 10700 放宽为「至少一条失败（含全部失败）」 | 全部失败时折叠成单一码且 `data=null` | 异构批次里各条失败码不同，折叠必有损；回执数组恒完整，客户端只需一套解析路径 |
| ADR-4 | `mid` 取代 `Idempotency-Key`，逐条生效 | 沿用批级请求头 | WebSocket 没有请求头；逐条粒度让混合批次里每条可独立重试 |
| ADR-5 | 拉取 = 认领（租约型）或游标（事件型），不建统一收件箱 | 所有下发进一张收件箱表 | 两张队列表的状态机（attempts / 退避 / DEAD / 在飞上限）已有测试锚定；统一收件箱要迁数据并重写状态机，收益不成比例 |
| ADR-6 | 大字节不进消息体 | 一律 base64 进 JSON | 体积 +33%，512 MB 进堆；现有 PUT 已流式落盘且幂等；浏览器原生加载依赖 URL |
| ADR-7 | 任务 `payload` / `result` 线上为 JSON 对象 | 沿用 JSON 字符串 | 库内本就是 JSONB；字符串形态是双重编码，Agent 与前端解析都绕 |
| ADR-8 | WebSocket 用首帧 `session.open` 鉴权 | 子协议带令牌；URL 查询参数 | 浏览器无法给握手加 `Authorization`；URL 会进日志；首帧方式与 HTTP 的鉴权逻辑同源 |
| ADR-9 | 阶段 1–2 不改库表与状态机，新接口是现有 Service 的门面 | 借机重构 | 「功能等价」可以逐类型用测试证明 |
| ADR-10 | 事件流放阶段 3，独立事件表 + 事务性发件箱 | 直接以 `wx_message.id` 当游标 | 提交顺序不等于 ID 顺序，会漏事件 |
| ADR-11 | 旧 REST 同步接口整体拆除，不设长期并存期；拆除以「真实 helper 联调通过 + 回执基线逐项相同」为闸门 | 新旧长期并存；或只保留少数端点作过渡 | 两套入口长期并存要一直同步维护，文档、脚本与调用方都要记两份；管理台、脚本、helper 都已迁走之后旧端点没有已知调用方。50 个端点是一次性拆完的，没有留下「过渡期端点」 |
| ADR-12 | 订阅的会话范围用 `chats`（精确）+ `groups` / `contacts`（条件数组，`*` / `?` 通配）三个键表达，三键之间「或」；名称与备注随匹配器快照载入内存 | 通配模式混进 `chats`；匹配时查库取名字；SQL `LIKE` / 正则 | 旧订阅的 `chats` 语义不变；触发在 ingest 事务内要零额外 DB 读；一份纯 Java 的通配实现让触发、补扫、预览是同一套语义（§6.6.1，§12.4 #1–#5） |
| ADR-13 | 订阅条件原地可改（订阅 id 不变），不回填、不撤回；改名 / 改条件 / 改投递形式都走 `subscription.update` | 沿用「改条件 = 删旧建新」 | 调用方手里的 `subscription_id` 不变，投递明细不断档；唯一性仍由 `uk(consumer_id, filter_hash)` 守（§6.6.2，§12.4 #6–#8）。补扫留了至多一个周期的边缘：改条件之后的第一轮会把改之前 60 秒内、按新条件命中的消息补进来——反向排除的话，那 60 秒里入库钩子漏掉的就永远补不回来 |

---

## 11. 待评审项

> 这些项在评审定论之前已经按 §12.2 的口径实现（否则无法完整落地）。评审结论如有不同，§12.2 列了每一项要改哪里。

1. **ADR-3**：10700 的语义放宽，是否接受。
2. **ADR-6**：HTTP 下 blob 字节通道保留两个 URL，是否算违反「只有两个接口」。严格口径下可把下载并进 `POST /v1/pull`（`Accept: application/octet-stream`），但管理台 `<img>` 原生加载会变麻烦。
3. **只此一次的凭据在 48 小时内可由同一主体取回**（§7.2），是否接受。
4. **事件流是否要做**：它决定 WebSocket 对管理台的价值；不做则阶段 3 只剩「旧端点标记废弃」（已做，§12.2）。
5. **helper 是否迁移**：C++ 客户端只能走 HTTP，迁移动机是统一协议与长轮询，不迁也不影响其它调用方（结论：迁，2026-12-03 与服务端联调通过，§12.2）。
6. **限流逐条裁决**：被限流的条目回 10500 而整批 HTTP 状态仍是 200，与现在「429 整请求拒绝」不同，是否接受。
7. **长轮询容量**：挂起拉取的并发上限与超时缺省值（§6.2）需按真实消费者数量定。

---

## 12. 实现对照（v1.0）

### 12.1 相对初稿的偏差

实现与初稿不一致的地方以实现为准。能在正文里就地更正的已经更正（成功文案、`rejectedValue`、关闭码 1009、
查询不存回执、旧端点的 `Link` / `Sunset`），其余列在这里：

| # | 初稿 | 实现 | 原因 |
|---|---|---|---|
| 1 | 成功 `message` 为 `success` | `操作成功` | 沿用框架 `ApiCode.SUCCESS`，与现有接口逐字一致 |
| 2 | `error[].rejected_value` | `error[].rejectedValue` | 框架用 `@JsonProperty` 钉死的线上字段名，本接口不另造一套 |
| 3 | — | `error[]` 多于一条时按（字段名, 子码）排序 | 校验器返回的违例集合无序；排序后同一入参的回执可复现 |
| 4 | 失败回执未明确 `data` | 一律 `null`；唯一例外是处理器自己给出的 10700 部分成功 | mc-api-spec：失败时 `data` 为 null |
| 5 | 查询也存回执 48 小时 | 查询不存回执（§7.2） | 轮询型调用方每次都是新 `mid`，存回执只占 Redis 并回放旧数据 |
| 6 | 回放「返回首次结果」 | 保留 `code` / `message` / `error` / `data`；`mid` / `ts` / `trace_id` 属于本次响应 | 回执的标识是本次响应的，业务字段才是回放的 |
| 7 | 缺少必填字段按 10100 | `10101`；类型不匹配是 `10102`，文案 `参数 [字段] 类型不匹配，需要类型: long` | 与现有接口对请求体的校验口径一致（旧接口的 10100 只出现在 query 参数缺失时，属于框架行为） |
| 8 | 类型不匹配文案里是 Java 参数名 | 用本接口的 snake_case 字段名 | 请求里写的就是 snake_case |
| 9 | 超限帧以 4413 关闭 | 以标准码 1009 关闭 | 容器自己就会这么做；1009 各语言客户端都认得 |
| 10 | — | `invalid` 是保留的回执类型 | 帧不是合法信封 JSON 时无从得知 `type`，回执统一用 `invalid` + 10103 |
| 11 | `message.created`：有新消息入库即产生 | 只对「新插入且 `create_time` 在新鲜窗口内（缺省 600 秒）」的消息产生 | 历史回填不产生事件，否则一次补报会刷出成千上万条 |
| 12 | — | 幂等回执落盘上限 256 KiB（`idempotency-max-reply-bytes`） | 超过的回执只去重不回放，大查询结果不占 Redis |
| 13 | 体积上限「实现时确定」 | 请求体 64 MiB（`max-push-body-bytes`）；gzip 按解压后计，压缩体本身也有界读取 | 既能装下最大批次，又不会被压缩炸弹撑爆堆 |
| 14 | `delivery.changed`：投递状态变化 | 入队（PENDING）、认领、续租、重置、重投也产生，带 `attempt` | 管理台要看到的是「这一行有动静」，不只是终态 |
| 15 | — | WebSocket 二进制通道发不出去时（超限 / 文件已不在）只回一条拒绝回执 | 一条请求恰好一条回执；不先回成功再回失败 |
| 16 | `blob.get` 的 `inline_max_bytes` | 负数 → 10102；超过硬上限按硬上限截断 | 防止把大文件整个读进堆 |
| 17 | 事件流 `filter` 的游标 | 被过滤掉的事件也算已消费 | 游标是「读到了哪」，不是「交付了哪」 |
| 18 | 运行指标（§7.6） | Micrometer：`wxsync.msg.push` / `.pull` / `.event` / `.push_batch_rejected` / `.ws.connections` / `.ws.sessions`，按 `type` / `stream` 打标签，带 P50 / P95 / P99 | 经 `/actuator/metrics` 读取；只暴露 `health` 与 `metrics`，两者都要求管理员令牌；另有每 5 分钟一行的摘要日志 |
| 19 | 旧端点 `Sunset` | 配置了 `wx-sync.msg.legacy-sunset` 才发 | 下线时间当时未定（§11-5），不做承诺；v1.1.0 旧端点拆除后这个头与配置项一并下线 |
| 20 | 查询参数 | 统一 snake_case | 旧 REST 的查询参数 camelCase / snake_case 混用，写错会被静默忽略；管理台原有三处因此一直没生效（订阅列表的 `pageSize` / `consumerId`、消费者列表的 `pageSize`） |
| 21 | — | `session.open` 失败按 IP 限次（每分钟 10 次，超出以 4429 关闭） | §7.7 防在线猜令牌 |
| 22 | — | `payload` / `result` 是 JSON 对象（ADR-7），管理台展示时再序列化成文本 | 旧接口里是双重编码的字符串 |
| 23 | `contact.list` 只有 `account` / `username` 两个筛选 | 多一个可选 `keyword`：按 用户名 / 别名 / 昵称 / 备注 模糊匹配，最多 64 个字符（超长 → 10102，`field=keyword`）；旧端点 `GET /v1/contacts?keyword=` 同步加上 | 管理台通讯录的搜索框原先只在当前页里筛，翻页之外的联系人永远搜不到。只做加法，两侧同一个参数名，新旧等价测试照旧覆盖 |
| 24 | — | `chat.list` 回执里，会话行自己没带 `account` 时（聚合兜底 + 「全部账号」）由最新一条消息的来源账号推断：只来自一个账号才填，多个账号或查不到来源留空 | 管理台发消息得以某个账号的身份发；原先前端回落到「列表里第一个账号」，多账号时会建出账号不对的 SEND_MESSAGE 任务，气泡的左右归属也判错。服务端不给答案时管理台让人先选账号，不替人猜 |
| 25 | — | `chat.list` 两条取数路径都按「最近消息在前、没有消息的会话在后」排序 | PostgreSQL 的 `DESC` 缺省 `NULLS FIRST`，刚建的空会话会顶到列表最上面 |
| 26 | — | `chat.list` 改为一张合成的表：在册会话行 ∪ 有消息但没有会话行的会话（`QueryService.chats`）。有会话行的出行本身（id / 账号 / 名称 / 未读数照旧），最近时间取「会话行上报的」与「消息里实际最新的」较晚者；没有会话行的由消息合成一行（没有 `id`）。按账号过滤时「有没有会话行」按该账号算，「全部账号」时同一会话只出一次 | 原先是「会话表为空才整体切到聚合兜底」：只要有一个账号上报过会话，不上报会话层的账号（C++ 版 wxbot-helper）那些有消息的会话就全部从列表里消失（开发库里实测：两条没有消息的测试会话行在库，另外 5 个带着 99 条消息的会话就看不见了）；会话行没刷新时新消息也顶不上去，排序与第二行的摘要对不上。代价是每取一页都要把消息表扫一遍做聚合，与原先的兜底路径同量级（开发库上用临时表造的 20 万条消息 / 2,000 个会话 / 3 个账号实测：全部账号约 20 ms、按账号过滤约 75 ms；同一份数据上原先的兜底查询约 60 ms）；消息量涨到单页上百毫秒时，再改成入库时维护会话摘要 |
| 27 | `contact.list` 只能按单个 `username` 精确匹配 | 多一个可选 `usernames`（数组，最多 200 个、单个最多 64 位；空白元素丢弃、裁剪后去重）：一次 IN 查询，每个用户名至多回一行、顺序跟着入参；同一用户名在多个账号下各有一行时优先带名字的（备注或昵称非空）、其次 id 最大；查不到的不出行、不计入 `total`；超限 / 超长 → 10102 `field=usernames`。旧端点 `GET /v1/contacts?usernames=a,b` 同步加上 | 管理台聊天页原先一个用户名发一条 `contact.list`：一页 50 个会话就是四五十条，而 WebSocket 上所有管理台会话共用每类每分钟 120 次的额度，连翻两页就超；被拒的那一批会话整页只剩 wxid。群成员原先压根不解析（抽屉里一排 wxid）。只做加法，新旧等价测试照旧覆盖 |
| 28 | §6.3-6 并发会话上限缺省 4 | 缺省改为 16（`wx-sync.msg.ws.max-sessions-per-subject`，可配） | 管理台的固定令牌是同一个主体，所有管理员的全部标签页共用这个上限。实测同一个标签页里整页跳转 5 次：被换下的旧文档（进了往返缓存）各占着一条连接，第 5 次起就连不上（4409），页面只能退回 HTTP 并反复重连。管理台这边一并改了——页面被换下（`pagehide`）主动断开，从往返缓存回来（`pageshow`）再接上、事件流带着游标续拉 |
| 29 | — | `scripts/msg_smoke.mjs --perf` 的 WebSocket 单条只量 100 个样本（预热 15 个），并逐条断言回执 `code=0`；放在其它探针之后跑，开量前先等到脚本启动满 61 秒——把前面的探针在同一个额度里占的格子让过去（实测紧接着 `msg-check --with-limit` 跑时，有 1 个样本吃到 10500） | 原先 30 个预热 + 200 个样本超过了每分钟 120 次的额度：第 121 个起量到的是 10500 拒绝回执（一两毫秒），把 P50 / P99 拉得虚低，还让紧随其后的探针被限流 |
| 30 | — | 管理台聊天页对失败回执的处理：`RATE_LIMITED`（10500）与传输层失败的批次，按回执文案里的「请 N 秒后重试」定时重试（没带秒数就 3 / 8 / 16 / 30 秒退避），最多 4 次；其余失败码回退 wxid | 原先任何一条 `contact.list` 失败，那 50 个用户名就静默回退 wxid，并且本次页面生命周期内不再重试 |
| 31 | — | 新增只读统计 `statistic.daily`（§5.3 #49；REST `GET /v1/statistics/daily` 同步新增）。切天的时区偏移按 `interval` 交给 PostgreSQL——文字形式的偏移在 PostgreSQL 里沿用 POSIX 的正负号约定（西为正），`AT TIME ZONE '+08:00'` 实际是 UTC−8 | 管理台概览页原先只有两个列表、没有任何趋势，要画「近 14 天入库量」得有一处取数。只读批次日志表（一批一行）；这张表只有 `(account, started_at)` 索引，不带账号的范围查询是顺序扫描——批次日志是小表，可以接受，行数涨到几十万以上再补 `started_at` 的索引。时区那个坑是零点后跑新旧对照测试时暴露的：当天新上报的批次没有落进「今天」那一格；对照测试与冒烟脚本里各加了一条与钟点无关的断言（东十二区的「今天」） |
| 32 | — | `account.get` / `account.list` / `status.get` 的 `last_sync_at` 取自游标镜像 `wx_sync_cursor`（每个会话分片一行、每有一批消息落库就刷新），即「最近一次有消息落库的时间」 | 原先读 `wx_account.last_sync_at`，那一列从建表起就没有写入方，读出来永远是空——2026-12-03 与 wxbot-helper 联调时发现：账号一直在同步，`last_sync_at` 却恒为 null。没有另找写入点去补那一列：消息落库时顺手改账号行要多一次写，并发批次之间还会互相覆盖；游标镜像本来就在同一步里刷新。只靠心跳 / 关系上报不会推进它，活性看 `last_seen_at`。这是拆除旧端点前后唯一的行为变化 |
| 33 | — | `token.issue` / `account.delete` 里的 refresh family 清扫改成一次 pipeline 读完 | 框架没有「按主体找 family」的索引，只能全量读一遍按 account 过滤；原先逐族 `HGETALL`，每个 family 一轮往返，签过的令牌对越多越慢——开发库里 2,800 个 family 时一次 `token.issue` 要 1 秒多（管理台签发令牌能感觉到；全量跑测试时 WebSocket「轮换后续接会话」的用例也因此失败）。与拆除无关的老问题，是那次全量跑暴露出来的。结果不变，只走一轮往返——同一个库上改后连签 10 次 `token.issue`，每次 57–81 毫秒；仍是 O(family 总数)，family 数以万计时再在框架侧建按账号的索引 |
| 34 | — | 下线 springdoc / Swagger UI | 旧 REST 接口拆掉后 Swagger 里只剩 blob 字节通道，没有可以逐个端点列出来的映射；契约以本文档为准。依赖与 prod profile 的 `springdoc.*` 一起删，`/v3/api-docs`、`/swagger-ui/**` 现在是 404 |
| 35 | — | 没匹配上入口的请求的可见性：用框架已有的日志，不另写访问日志过滤器 | 拆除后旧端点的调用方拿到 404，而框架的全局异常处理器本来就会给每个「资源不存在」记一条 WARN（`[资源不存在] <方法> <路径>`，带 trace id，不含查询串）——服务端不记的只是成功请求的访问日志。起初另写了一个过滤器（加来源 IP / UA、同键 5 分钟去重），上线一跑发现它只会让每个 404 多打一行，撤掉；README 写明去哪儿看，`MessageOpsIntegrationTest` 钉住这行日志（查询串不进日志）。全量访问日志仍然不做：helper 每 10 秒一次心跳、管理台一直在轮询，全记只会把日志刷满 |
| 36 | — | v8 删掉 `wx_account.last_sync_at` | 这一列没有写入方、也没人读（#32），删之前核对过全表都是空值。可选升级：代码不引用，不执行也能跑；回滚就是加回一个可空列 |

### 12.2 评审项的实现口径

| 评审项（§11） | 实现口径 | 结论不同时要改哪里 |
|---|---|---|
| 1. ADR-3：10700 的语义 | 外层 `code` = 0（全部成功）/ 10700（至少一条失败，含全部失败）/ 其它码（整批未处理，`data` 为 null）；回执数组恒完整 | `MessageGateway.summaryErrors` 与 `MessageController.pushResponse` |
| 2. ADR-6：blob 字节通道保留两个 URL | 保留 `PUT/GET /v1/blobs/{sha256}`，不打废弃头；小文件可内联 `content_base64`，WebSocket 上走二进制帧 | `ReportMessageHandlers` 的 `blob.put` / `blob.get`（废弃头过滤器已随旧端点删除） |
| 3. 只此一次的凭据可由同一主体取回 | 接受，且只对命令成立（查询不存回执，§7.2） | `MessageType` 里各类型的 `Idempotency` |
| 4. 事件流是否要做 | 做了：事务性发件箱 + 事件表，三种事件 | 删除 `msg/event/` 与 `event` 流的登记即可，其余不受影响 |
| 5. helper 是否迁移 | 迁了（另一个仓库里的 C++ 客户端）：2026-12-03 与服务端联调通过，旧端点随即拆除（§2.4）。helper 的任务认领 / 汇报 / 续租走 `task` 流与 `task.report` / `task.renew`，上报走 `message.report` / `relation.report` / `heartbeat.report`，续期走 `auth.refresh` | — |
| 6. 限流逐条裁决 | 接受：被限流的那一条回执 10500（`error[0].code=RATE_LIMITED`），同批其余照常，HTTP 仍 200 并带 `Retry-After`；拉取被限流仍是 HTTP 429 | `MessageGateway.handle` 的限流分支 |
| 7. 长轮询容量 | `wait_ms` 缺省 / 上限按 §6.2；同时挂起的拉取上限 256（可配） | `wx-sync.msg.max-wait-ms` / `ws-max-wait-ms` / `max-pending-pulls` |
| 8. 旧端点何时拆（v1.1.0 追加） | 2026-12-03 拆除，闸门是「真实 helper 联调通过 + 回执基线逐项相同」（§2.4） | 不设并存期：要恢复某个端点，按 §5 的对应关系在 `msg/handler/` 里加一个 `@RestController` 转发即可 |

### 12.3 验收证据

| 验收项（§9） | 证据 |
|---|---|
| 回执形状与错误码的基线（原「新旧等价」契约测试） | `MessageAdminContractTest`：40 个管理类类型全部经消息接口走通，三层断言——① 业务：写路径的结果读回来逐字段断言；② 39 种回执的 `data` 骨架（键集合、值类型、数组首元素的结构）与 `src/test/resources/msg/admin-reply-shapes.json` 逐项相同；③ 81 行错误矩阵（40 个类型全覆盖）的 `code` / `message` / `error[]` 与 `admin-error-matrix.json` 逐字相同。两份基线是拆除前在旧构建上录的（当时另有 `MessageAdminParityTest` 用同一套入参证明旧端点与消息接口逐项等价，该测试随旧端点删除）；拆除后重录一次：39 种形状里只有 5 个叶子变化（三处 `last_sync_at` 由空变有值；`account.get` 的 `hostname` / `last_seen_at` 是因为用例里多发了一次心跳），错误矩阵 81 行逐行不变。要改契约：先改代码与业务断言，再带 `-Dwx.contract.record=true` 重录并逐条核对 diff。v1.2.0 重录过一次：管理类类型 41 个、回执形状 40 种、错误矩阵 88 行（§12.4）；v1.2.1 再重录：管理类 44 个、回执形状 43 种（多的三个是 `delivery.skip` / `delivery.skip_pending` / `delivery.stats`）、错误矩阵 93 行（新增 5 行：`delivery.skip` 3 行、`delivery.skip_pending` 2 行，既有行逐行不变） |

| 旧 REST 端点拆除 | `MessageOpsIntegrationTest`：拆除前的 51 条路由逐条 404——带有效 admin 令牌、不带令牌、令牌无效、换个方法打，都是 404，不带 `Deprecation` / `Link` / `Sunset`，不回 10001；留下的入口（push / pull / ws / blob / 管理台）照常可达。原 Controller 的单测按用例搬到 `msg/handler/` 的 8 个处理器单测里（编排次序、路径参数并入 data 后的 10101 / 10102、无返回值的写操作回 `{}` 等）；`MessageAdminParityTest`、`IdempotencyKeyFormatTest` 随被测代码删除；Swagger 端点同样 404；没匹配上的请求有一行 `[资源不存在]` 日志（`OutputCaptureExtension` 抓控制台输出） |
| 与 wxbot-helper 联调 | `scripts/helper_sync_check.py`：真实 helper（`wxbot-helper.exe`，2026-12-01 构建）× 本服务端，v1.2.0 的最终 jar（2026-12-14）上 **PASS=74 / FAIL=0 / SKIP=0**——A 29 / B 14 / C 31；A 比 12-03 多的 4 项是「令牌闲置过期的自愈」2 项与「真实账号新消息」2 项（下面这两段不是每次都走到）。v1.1.1 那一轮：PASS=70 / FAIL=0 / SKIP=0——A 实账上报链路 25 项、B 任务链路 14 项、C 协议级 31 项（令牌闲置过期的那一轮另走 2 项自愈检查，当天 18:13 在拆除后的构建上是 PASS=72）。23:02 那一轮真实账号来了新消息：「有消息落库后 `last_sync_at` 跟着刷新」「新增行数 = `n_inserted`」第一次真跑到并通过，同时暴露出验收脚本里的一个下标错误（下午给批次统计加列时漏改了一条断言），已改成按名字取。拆除前的门禁跑是 PASS=65 / FAIL=1，唯一不过的一条是 `account.last_sync_at` 恒为空（§12.1 #32）；修掉之后在最终 jar 上重跑即这一行。不做的：不经真实 helper 发 SEND_MESSAGE（它会真的在微信里输入发送）、不经 helper 上传 blob、`task.renew` 的真实触发没有覆盖（helper 没有走到续租那条路径），协议级另有覆盖 |
| 仓库脚本迁移 | 打旧端点的五个脚本（`admin_token.py` / `auto_reply_demo.py` / `t10_acceptance.py` / `t10_webhook_proof.py` / `t10_deploy_accept.sh`）改走消息化接口。`scripts/script_smoke.py` 对着本机服务端把每个脚本、每条分支跑一遍：45 项全过。第一次跑就抓出两处迁移错误——`rotate_tokens` 多一个没人传的形参，两个脚本的轮换路径一调用就崩；`t10_acceptance.py` 的 `call()` 只在外层 code=0 时才取逐条回执，单条失败时拿到的是 10700 而不是它自己的码。不在自检里的：`t10_acceptance.py` 的 WEBHOOK 两步（要公网回声端点）、`t10_webhook_proof.py` 整脚本（要代理 + recorder）、动态 admin 令牌的轮换成功路径（桩传输）。2026-12-14 在后台跑回归时脚本自己假失败过一次：没有控制台的 Windows 上，子进程（含 `t10_deploy_accept.sh` 里内嵌的 python）按本地编码（GBK）输出，脚本按 UTF-8 解码，中文报错成了乱码、「一句话报错退出」那几项跟着失效；现在脚本自己进 UTF-8 模式并传给所有子进程，不依赖调用方的环境变量。v1.2.0 的最终 jar 上仍是 45 项全过 |
| 两种传输下同一请求的回执一致 | `MessageWebSocketIntegrationTest`（12 项，真实 Tomcat + JDK WebSocket 客户端）：同一请求分别走 HTTP 与 WebSocket，回执 JSON 相同；会话上限与续接、凭据吊销、二进制 blob 通道、协议错误、帧洪泛、服务端心跳 |
| 事件流 | `MessageEventStreamIntegrationTest`（8 项）：事务性发件箱、因果次序、首拉从末尾起、分页与过滤的游标语义、长轮询唤醒与超时、保留期清理与游标过期 |
| 推送 / 拉取契约 | `MessagePushIntegrationTest`（22 项）：信封形态、批级 / 条级拒绝、10700、gzip、幂等与回放、按类型限流、隔离、体积上限、长轮询、挂起上限 |
| 断连重连后不丢事件 | 游标是不透明串（事件序号），保留期内可续读；游标过期回 10402，客户端不带游标重拉。管理台客户端带着游标重连（`admin-ui/src/api/msg.ts`）。另有 `admin-ui/scripts/reconnect-check.mjs`（12 项，真实浏览器）：杀掉服务端再重启，服务端刚恢复、浏览器还没连回时上报的一条消息，在浏览器自动重连后自己出现（页面不刷新），之后的新消息照常实时到达 |
| 管理台功能回归 | `admin-ui/scripts/msg-check.mjs`：51 项端到端断言（真实浏览器 + 服务端）——只走三个入口、概览 9 查询合并成 1 次推送、入库趋势图（14 根柱、最后一天是今天、取数按浏览器时区切天、悬停给出当天明细、表格视图 14 行）、概览取不到数时的样子（页面里模拟 10900，HTTP 与 WebSocket 两条路都拦：首屏整批取不到 → 原地说明 + 重试，不摆统计卡、空表和骨架屏，不另弹提示；重试时只有趋势图那一条取不到 → 统计卡与两张表照常有数、趋势图那一块单独说明；再重试 → 图出来）、连接可用时请求帧走 WebSocket、巡览 7 个页面无旧 REST 调用与报错、聊天页与任务页实时刷新；聊天页整页的显示名只发 1 条 `contact.list`（带几十个用户名）、群成员照样解析，第一条被限流（页面里模拟 10500）时先回退 wxid、不报错、不重发，等回执里说的 2 秒过去后补齐。加 `--with-limit` 共 55 项：真把 WebSocket 上 `contact.list` 的额度打满（服务端回 10500，子码 `RATE_LIMITED`），页面等窗口过去后自动补齐，前后只发了 2 条 |
| 管理台写流程 | `admin-ui/scripts/ui-check.mjs`：175 项（v1.2.0；v1.1.1 是 85 项。真实浏览器逐个点击，每一步另用接口交叉核对）——注册账号 → 签发令牌（剪贴板回读）→ 注册码签发 / 作废 → 消费者 → 订阅（v1.2.0：名称必填；选会话——按昵称搜到联系人、勾选、确定后表单里是一枚胶囊；群聊 / 联系人的通配条件与「命中 N 个会话」的预览；建完启停、状态筛选；编辑——改名、移走已选会话、改备注条件，改完上报的两条消息里进群的那条入队、进单聊的那条不入；投递抽屉；删除与确认；另有评审回归一节 39 项：列表摘要「等 N 个」、编辑无名的订阅、清空数值回到缺省、选会话到 100 上限、两次列表请求交叠时晚到的旧回包、会话名字 60 秒内不重查）→ 聊天页发送（无归属账号时不建任务；有则用会话自己的账号）→ 任务取消 / 执行历史 → 通讯录搜索（含 `keyword` 超 64 字符回 10102）与群成员 → 消息全文搜索 → 删除账号 / 消费者；全程断言无脚本异常、无 4xx / 5xx |
| 管理台外观 | `filter-model-check`（140 项，静态：管理台那份条件模型与服务端是同一套语义的两份实现，§12.4 #13）。`responsive-check`（186 项；v1.2.0 是 175 项、v1.1.1 是 158 项。真实浏览器）：390 / 768 / 1024 / 1440 四个视口加手机横屏 844×390，各巡 9 个页面不横向溢出、顶栏两簇不互挤；触控设备上每个可点控件的热区都 ≥ 44×44（整页、侧栏抽屉、每个弹窗 / 抽屉、外观弹层）；手机 / 平板上每个弹窗 / 抽屉不宽于视口；手机侧栏抽屉、聊天单栏（进聊天区落在最新一条、返回列表再进接着读）；中英切换即时生效并记住，英文界面在手机与桌面各巡一遍，Element Plus 自带文案跟着走。`layout-check`（37 项：聊天页定高布局、消息流与接口对账；间距令牌、分区卡片与弹窗的内边距、页面骨架的间距，入库趋势图的柱宽（封顶 24px）、画图区连日期轴都在卡片里不出内滚动、日期轴跟着卡片宽度收放（桌面 14 个日期全标、手机只标 3 个）、卡片头部的排法；桌面与手机各量一遍计算值），以及表格里数字列的靠右对齐与等宽数字（任务页的「尝试」、消息页会话列表的「消息数」）。`component-check`（43 项静态巡检：模板里用到的 `Fc*` 组件都已导入，写死的 i18n 键中英两种语言都在、键集合一致、英文包没有漏翻、插值占位符一致）。第二轮巡检修掉的版式问题：Fc SDK 的组件按 `--space-*` 间距令牌取值、`FcSection` 的内边距由宿主给，这两样本项目原先都缺——令牌不存在时 `var()` 整条声明失效，所有分区卡片、弹窗 / 抽屉的头体脚都是 0 内边距（标题贴着卡片边角、表格顶着边框、分页条最右边的字被切掉）；补在 `admin-ui/src/styles/spacing.scss`。概览页的统计卡不再套在另一张卡片里、手机竖屏排两列；订阅列表的「消费者」列显示名字而不是截断的 ID。第四轮（v1.2.1）巡检修掉：订阅记录页在 1440 宽的容器里列预算超了会触发窄容器堆叠（收列成 8 列：尝试并进状态列副行、响应码并进错误列、到期时间并进时间列副行）；积压概览卡改用原生 `button`（`<section>` 不允许 button 角色，axe aria-allowed-role）；最老积压一行坐在页面底色上对比度 4.31:1 不够 AA（换主文字色） |
| 管理台无障碍 | `admin-ui/scripts/a11y-check.mjs`：142 项（v1.2.0；v1.1.1 是 126 项。真实浏览器；没装 axe-core 时 140 项，最后 2 项打 SKIP）——① 登录页 + 8 个页面在 5 种配置下（桌面亮 / 暗、桌面英文、手机中 / 英）每个可点控件、输入框、单选组都有可访问名称（不靠占位符、不是符号、不是没绑定的字面量），手形光标的东西键盘都够得着，文字对比度过 WCAG AA，`<html lang>` 与标签页标题对得上；② 外观弹层的 8 个品牌 × 明 / 暗共 16 种组合各查 4 个代表页面：mchuan / google / acme / microsoft / vonnex 五个品牌 0 处不达标，ldx2 / apple / manyun 三个品牌主色偏亮、品牌预设自带的「主色上的白字」不到 4.5:1，巡检里单列不计入；③ 20 个弹窗 / 抽屉打开时同样查一遍并要求浮层有名称（v1.2.0 加了订阅的三个——新建 / 编辑 / 选择会话，明暗各巡到；聊天页的联系人名片原先并没有被真正巡到，已修；叠层时第一下 Esc 只关最上面一层、焦点归位，新建与编辑各有断言）；④ 桌面与手机各做一轮 Tab 走查（第一站是「跳到正文」，每个落点都有看得见的焦点标记）；⑤ 纯键盘走通聊天页（会话列表 ↑ / ↓、气泡 ↑ / ↓、← / → 到头像、回车 / Esc 与焦点归位）、分段控件方向键，以及概览入库趋势图（焦点落到图上即选中今天并看得见焦点标记；← 走到前一天，高亮、明细与读屏播报都跟着换；Home / End 跳两头；分段控件 → 切到表格视图，14 行、第一行是今天）；⑥ 纯键盘新建一个消费者并经接口删除。对比度是逐处量的（半透明底色逐层叠加），不是抽样：默认品牌 8 个页面共 724 处文字，修正前浅色下 47 种不到 AA、深色下 13 种。为此修掉的老问题：EP 主色因选择器特异度一直停在 `#409eff`（文字钮、侧栏当前项不跟品牌走）；`FcButton` 的 `color="danger"` 不生效（删除 / 作废 / 取消按钮跟普通文字钮一个颜色）；`FcSegmented` 的单选组不认方向键；分页「跳页」输入框没有焦点标记；消息页只能靠点整行打开会话；英文界面里品牌描述是中文。⑦ axe-core 4.14.1 独立审计（业界通用的自动规则集：WCAG 2.0–2.2 的 A / AA + best-practice）：登录页 + 8 个页面 × 明 / 暗 + 8 个手机页 + 10 个浮层共 35 个状态，违例节点 0 个；第一次跑是 292 个 / 9 条规则，都是前面那套自写巡检的盲区，已逐条修掉——`FcTag` 的 `role="tag"` 不是合法的 ARIA 角色（critical，254 个节点），而且每个标签都带 `tabindex="0"`，表格里一列状态标签成了一串多余的焦点停靠点；手机上 `FcPopover` 的触发器在真按钮外面又套了一层 `role="button"`（serious，嵌套的交互控件）；`FcInput` / `FcSelect` 的 `aria-label` 同时落在外层没有角色的 `div` 上（读屏软件不认）；Element Plus 把弹窗 / 抽屉的标题栏写成 `<header>`，弹窗一开文档里就有了两个「页眉」地标；登录页没有 `main` / `h1`，聊天页没有 `h1`、两个 `<aside>` 没有名称；外观弹层的小节标题从 h1 跳到 h4、内容不在任何地标里。axe 判成「需人工复核」的只剩四类且都复核过：对比度（axe 算不了 `color-mix` 与叠起来的半透明底色，由 ①–③ 逐处量）、表格表头与数据格的关联（EP 表格的结构）、头像按钮的可见文字、手机上横向滚动的表格区域。axe-core 不进项目依赖（前端技术栈之外的库要走审核）：`AXE_PATH` 指到 `axe.min.js` 或 `node_modules` 里有 axe-core 时才跑这 2 项 |
| 性能预算（§6.1） | `node scripts/msg_smoke.mjs --perf`（本机回环、长连接、预热后；每个样本断言回执 `code=0`）：HTTP 单条 P50 7.4–8.1 / P99 10.5–13.7 ms（200 个样本），WebSocket 单条 P50 3.6–4.2 / P99 5.6–9.0 ms（100 个样本——额度每分钟 120 次，只能量这么多，§12.1 #29），100 条批次 P50 146–151 / P99 189–290 ms（30 个样本）；推送 / 拉取 / WebSocket 这条路径的代码前后没动过，一共量了五轮，这里是五轮的区间——最终 jar 上那一轮是 HTTP 7.4 / 11.9、WebSocket 3.6 / 6.2、100 条一批 146.3 / 206.5 ms（P50 / P99），对照预算 P99 ≤ 100 ms 与 ≤ 1 s。2026-12-15 在 v1.2.0 的最终 jar 上又量了一轮：HTTP 8.1 / 16.0、WebSocket 4.5 / 6.3、100 条一批 185.2 / 212.4 ms（P50 / P99），都在预算内。样本量这么少，P99 其实就是最慢的那一个，只当量级看；本机参考值，不是容量结论 |
| 全量测试（v1.2.0） | 57 个测试类 822 条，0 失败 / 0 错误 / 0 跳过（其中 `msg` 包 261 条；v1.1.1 是 56 个类 722 条 / 257 条）；`chat.list` 会话行与消息聚合的合并规则（§12.1 #26）在 `QueryChatsSummaryIntegrationTest` 里对真库验证。管理台探针在 v1.2.0 的最终 jar 上（2026-12-15）全过：smoke 20 / smoke-events 25 / smoke-perf 26 / component 41 / filter-model 140 / msg-check 51 / ui-check 175 / a11y 142 / responsive 175 / layout 37 / reconnect 12 / msg-limit 55（见 README） |
| 全量测试（v1.2.1） | 仍是 57 个测试类，833 条，0 失败 / 0 错误 / 0 跳过（`msg` 包 262 条；2026-12-15 16:51 构建实测，surefire 汇总；此后 Java 源码未再改动，后续 jar 只重打了管理台静态资产）。第四轮探针数字见下面「最终验收」 |

### 12.4 订阅管理优化（v1.2.0）

**起因**：使用方的诉求是「订阅管理要能选会话进行订阅、能编辑更改订阅；订阅条件要能指定群聊（群 ID / 群名 / 备注，可通配）、
指定联系人（单聊：ID / 昵称 / 备注，可通配）」。此前 filter 只能手写 JSON，而且只能按会话 ID 精确订阅——按群名 / 昵称 /
备注订阅根本表达不了；订阅建好后名称与条件都不可改（要改只能删旧建新）。v1.2.0 把这两头补齐：服务端加会话范围条件与
命中预览，管理台的订阅页换成表单。接口细节见 §6.6。

**契约变化**（没有库表变更，没有迁移）：

| # | 变化 | 对既有调用方 |
|---|---|---|
| 1 | filter 新增 `groups` / `contacts` 两个键；与 `chats` 之间是「或」 | 加法。旧订阅最多只有 `chats` 一个范围键，只有一个范围键时「或」就是原来的「与」，行为不变 |
| 2 | `subscription.update` 可以改 `name` / `filter` / `delivery_mode` | 放宽。v1.1.1 的入参不含 `name` / `filter`：名称与条件建后不可改，改条件须删旧建新 |
| 3 | `subscription.update` 的 `webhook_url` 空串 / 空白 = 清掉订阅级地址 | **语义修正**。v1.1.1 里空串等于没给——编辑表单里把地址删掉保存后旧地址还在。只影响显式传了空串的调用；不带 / `null` 仍是不改 |
| 4 | `subscription.list` 的 `enabled` 过滤生效，只认 `0` / `1` | **缺陷修复**。参数一直在契约里（§5.3 #34），但 v1.1.0 拆除旧接口时适配层读了它没往下传，带上等于没带。不是 0 / 1 的值原先被静默忽略（返回不过滤的列表），现在回 10102 |
| 5 | 新增查询类型 `subscription.preview` | 加法 |
| 6 | `chat.list` 加可选 `keyword` | 加法 |

**替使用方做的决定与取舍**（诉求里没规定怎么做的，这里定下来；理由以代码注释里写明的为准。结论不同时按最后一列改）：

| # | 决定 | 取舍所在（代价 / 边界） | 要改哪里 |
|---|---|---|---|
| 1 | 通配符取 `*`（任意一串）与 `?`（任意一个字符），不分大小写，整串匹配，其余字符按字面比 | 匹配跑在 ingest 的事务里，所以不用正则：模式是管理员随手写的，`*a*a*a*…` 交给正则引擎是指数级回溯；实现是双指针回溯，最坏也是「模式长 × 文本长」。SQL 里没有同一份通配语义，所以补扫对带这类条件的订阅改在 Java 里判（#9） | `SubscriptionFilter.Wildcard` |
| 2 | 会话范围用三个键：`chats`（精确）+ `groups` / `contacts`（条件数组），三键之间「或」 | 旧订阅最多只有 `chats` 一个范围键，行为不变；`chats` 保持精确，补扫第一段的那条 SQL 照旧管得了它。`groups` / `contacts` 各管一类（只对群 / 只对单聊），一条条件里不必再写类型字段 | `SubscriptionFilter`、管理台 `subscriptionFilter.ts` |
| 3 | 条件的 `name` 同时匹配 名称（昵称 / 群名 / 会话显示名）和备注；`remark` 只认备注 | 微信里给会话设了备注之后显示的就是备注，按名字找会话时两种都该算；只想要备注另有 `remark` | `SubscriptionFilter.Entry#matches` |
| 4 | 名称取自三张表：`wx_contact`（昵称、备注）、`wx_group`（群名）、`wx_conversation`（会话显示名） | 只上报了会话层、没上报联系人的客户端，名字只在 `wx_conversation` 里有。代价：每次刷新快照多三条只取名称列的全表查询（通讯录量级，全量载入内存） | `ChatDirectoryLoader` |
| 5 | 名称目录随订阅匹配器的快照一起载入内存，不在匹配时查库 | 触发在 ingest 事务内，约束是零额外 DB 读（`SUBSCRIPTION_DESIGN` §3.3）。代价一：通讯录里的名字变化最迟 30 秒（一个刷新周期）后才被认出。代价二（**已知缺口，不修补**）：消息入库之后的那一轮补扫时，名称目录里还没有这个会话（通讯录还没同步到），之后通讯录到了也不再重判这段窗口——按名称订阅「通讯录里还没有的新会话」，它最早的那几条消息可能漏投；按会话 ID 订阅没有这个问题 | `SubscriptionMatcher`、`ChatDirectory` |
| 6 | 改条件 = 原地换 `filter` / `filter_hash`，订阅 id 不变；不回填、不撤回 | 已入队的投递行不动（它们是按旧条件合法入队的）；改之前没入队的消息不补（历史消息走查询接口）。边缘（至多一个补扫周期，没有排除）：补扫按订阅此刻的条件、从上一轮的水位往后扫，改条件之后的第一轮会把改之前 60 秒内入库、按新条件命中的消息补进来；按「只补改之后入库的」排除的话，那 60 秒里入库钩子漏掉的消息就永远补不回来——两害相权取不漏 | `SubscriptionService#update`、`SubscriptionBackstopService` |
| 7 | 订阅增删改之后即时刷新一次匹配器快照 | 不必等下一个 30 秒周期；刷新失败只记日志、快照保持上一份，调度器下一轮重试 | `SubscriptionService#refreshSnapshot` |
| 8 | 改成「本消费者另一棵订阅已有的条件」→ 10401，本次不改 | 唯一性仍由 `uk(consumer_id, filter_hash)` 守；先查一次是为了回一句说人话的 10401，而不是把约束名抛给调用方，并发撞上约束时同样翻译成 10401。同一消费者下「同条件」仍然只能有一棵，但同一棵订阅可以在 POLL / WEBHOOK 之间切换 | `SubscriptionService#requireNoClash` |
| 9 | 补扫分两段：不带 `groups` / `contacts` 的订阅仍走原来那一条 SQL；带的那类先取候选，再在内存里按同一份谓词判范围 | 通配条件在 SQL 里没有同一份语义。代价：第二段的候选集不接 LIMIT（窗口 ≤ 10 分钟，这类消息通常零到几十条）；带 `groups` / `contacts` 的订阅连它的 `chats` 也到第二段一起判（范围三键是「或」） | `WxSubscriptionDeliveryMapper#selectScopeBackstopCandidates`、`SubscriptionBackstopService` |
| 10 | 命中预览（`subscription.preview`）与投递同源：同一个规范化、同一份匹配谓词、同一份名称目录；范围键里只有 `chats` 时不走候选集，按清单逐个取名 | 「预览说命中」与「消息来了会入队」是同一套语义，不会各说各话。代价：带 `groups` / `contacts` 的预览、以及没设范围的预览，每次一条 `DISTINCT chat_username` 查询，再在内存里把候选会话判一遍；只带 `chats` 的预览不查库。回执只列前 50 个，超出给总数 | `SubscriptionPreviewService` |
| 11 | 「选择会话」基于 `chat.list`，关键字由服务端过滤 | 没把通讯录全拉到浏览器里筛：几千个会话。`chat.list` 列的是有会话记录或有消息的会话——通讯录里有名字、但两者都没有的联系人 / 群在那里选不到，只能用通配条件（命中预览里看得到它）。代价：每取一页仍要扫一遍消息表做聚合（§12.1 #26），所以是「加载更多」按钮而不是滚动自动翻页 | `QueryService#chats`、`WxMessageQueryMapper`、管理台 `ChatPickerDialog.vue` |
| 12 | 管理台订阅页不再手写 JSON：表单 + 只读的 JSON 视图 | 想核对服务端到底存了什么时展开「查看 JSON」 | `SubscriptionFormDialog.vue`、`subscriptionFilter.ts` |
| 13 | 表单模型与线上 filter 的换算（解析 / 拼装 / 摘要 / 校验）收在一个不依赖界面的纯函数模块里，交回去的 filter 与服务端规范形逐字节一致，静态脚本直接核对 | 表单、列表摘要、校验三处共用一份语义，不在页面里各写一遍。与服务端同口径的几处：四个列表键的值也排序（服务端放进 TreeSet），条件行按规范文本排序，每一项固定 `id` / `name` / `remark` 的键序——同一组条件换个写法，交回去的文本与 `filter_hash` 都相同；`include_revoked: "false"`（字符串）也按「不含撤回」读 | `admin-ui/src/api/subscriptionFilter.ts`、`admin-ui/scripts/filter-model-check.mjs` |
| 14 | 管理台订阅页的会话显示名走 `subscription.preview` 只带 `chats` 的形态（§6.6.4），不走 `contact.list {usernames}` | 名字与条件判定同一份名称目录：群名、会话显示名、备注都认，群不会只显示成 `xxx@chatroom`（`contact.list` 只认联系人表）。代价一：目录随快照 30 秒刷新、界面上的名字 60 秒内不重取（列表每刷新一遍都会来问一轮，不设这道闸每一轮都是白问，还占着这一类消息的限流额度），刚同步进来的会话或刚改的备注最迟约 90 秒后跟上，之前显示会话自带的显示名 / 用户名。代价二：回执每条最多 50 个，所以列表页每行只解析摘要里点名的头 3 个（其余并成「等 N 个」），一页两三条预览；表单解析全部已选会话，选择会话弹窗每页解析一次 | `admin-ui/src/composables/useChatNames.ts`、`Subscriptions.vue`、`SubscriptionFormDialog.vue`、`ChatPickerDialog.vue` |
| 15 | 表单的「投递设置」「更多条件」「查看 JSON」默认收起：「投递设置」编辑时摊开，「更多条件」只在原本设了时摊开；手机上表单全屏、条件行上下排 | 名称：新建必填、编辑选填（接口允许无名；新建必填是防手滑建出「全部消息」的订阅）。三个数值空着 = 用服务端缺省（60 / 8 / 30，占位提示写的就是它），编辑时清空即恢复缺省——开发途中一度是「编辑时留空 = 不改」，和占位提示对不上，独立评审指出后改掉。**已知限制**：列表页在手机上仍是与其它页一致的横向滚动表格，条件列要横滑才看得到，没另做一版卡片 | `SubscriptionFormDialog.vue`、`Subscriptions.vue` |
| 16 | `webhook_url` 空串 = 清掉订阅级地址（契约变化 #3）。**已知缺口：只有单测**，没进契约 / 集成测试 | 给订阅设任何回调地址都要过 SSRF 闸（要解析域名），离线的测试套件刻意不碰回调地址；这条语义只由 `SubscriptionServiceTest.updateBlankWebhookUrlClearsTheSubscriptionLevelOverride` 钉住（服务层单测）。契约测试的「编辑订阅」与真库 K 段的编辑用例改的都是名称 / 条件 / 数值。管理台表单在 WEBHOOK 下保存时总是带这个字段（留空 = 清掉）。同一处另有一条：`update` 只在生效地址这一刻才换成某个地址时过闸（给了新地址 / 换成 WEBHOOK 而回落到消费者的地址 / 清掉订阅级地址），停用、改名、改条件不过闸——开发途中的写法按「生效值」判断，一条继承消费者地址的 WEBHOOK 订阅连停用都要重新做一次 DNS 解析，内网域名解析不出来就停不掉，独立评审指出后收窄（`updateSkipsTheConsumerWebhookGateWhenTheEffectiveAddressDoesNotChange`） | `SubscriptionService#update`、`SubscriptionServiceTest` |
| 17 | 管理台的几处收口：列表只认最新一次请求的回包；条件摘要超过 3 条并成「等 N 个」；选择会话到 100 上限后再点不显示为勾上；「加载更多」按会话去重；打开编辑弹窗只发一次命中预览 | 都是独立评审挑出来的缺陷，测试与探针原先都没覆盖，已修并在 `ui-check` 第 4b 节补了断言：「等 N 个」的数字原先显示不出来（文案里的占位符在 `t()` 里就被填成了空串，事后替换不到）；两次列表请求交叠时晚到的旧回包会把行内开关拨回去；原生复选框在到上限的分支里不重绘，就停留在浏览器已经画上的「勾」 | `Subscriptions.vue`、`ChatPickerDialog.vue`、`SubscriptionFormDialog.vue`、`ui-check.mjs` |

**验收证据**（只列能从文件里数出来的；全量构建与浏览器探针的条数见本节末「最终验收」）：

| 验收项 | 证据 |
|---|---|
| 类型目录 | `MessageType` 共 53 个请求类型：9 个上报 / 任务汇报类 + 44 个管理查询类（`subscription.preview` 与 `delivery.stats` 是查询 / admin / 不存回执）；`MessageTypeCatalogTest` 7 条 |
| 回执形状与错误码的基线 | `MessageAdminContractTest`（9 条）。`src/test/resources/msg/admin-reply-shapes.json` 43 种回执形状：v1.2.1 是 43 种，多的三个是 `delivery.skip`（`{delivery_id}`）、`delivery.skip_pending`（`{skipped}`）、`delivery.stats`（`totals` + `subscriptions[]`）；v1.2.0 曾是 40 种（比 v1.1.1 的 39 种多的一个是 `subscription.preview`），既有形状逐项不变。`admin-error-matrix.json` 93 行：v1.2.1 新增 5 行——`delivery.skip` 的行不存在（10605）、`delivery_id` 非数字（10102）、缺 `delivery_id`（10101），`delivery.skip_pending` 的订阅不存在（10605）、缺 `subscription_id`（10101）；v1.2.0 曾是 88 行（比 v1.1.1 的 81 行多 7 行：`chat.list` 的 `keyword` > 64 字符（10102）1 行；`subscription.update` 4 行（未知 filter 键、条件字段不是字符串 → 10604；`delivery_mode` 不在闭集、`name` > 64 字符 → 10102）；`subscription.preview` 的条件数组形态 1 行（10604）；`subscription.list` 的 `enabled` 不是 0 / 1（10102）1 行），既有行逐行不变（`code` / `message` 都没动）。矩阵覆盖 44 个管理类类型：`schedule.list` 的入参只有 `{}`，没有可出错的输入，从 v1.1 起就不在里面。用例内容：Order 5 加了「编辑订阅」（改名称 / 改条件后订阅 id 不变、换键序再存不报错、改成另一棵已有的条件 → 10401、改完之后的下一条消息按新条件入队）与「`enabled` 过滤的反例」（停用后 `enabled=1` 的列表里没有它；过滤失效时阳性断言照样成立，拆旧接口时它正是这么被丢掉的），Order 6 加了「`chat.list` 按 `keyword` 找会话」与「命中预览」；v1.2.1 加了「订阅记录」一条龙——投递行跳过（PENDING → SKIPPED，回执带订阅 / 消费者 / 消息摘要）→ 重投（回 PENDING）→ 清队 `skip_pending`（skipped=1）→ 再重投恢复，以及 `delivery.stats` 的 totals 与按订阅分组断言 |
| 条件语义（单测） | `SubscriptionFilterTest` 73 条：通配符矩阵、规范化（去空 / 去重 / 排序 / 字面量归一）、10604 矩阵、会话范围的命中矩阵、名称目录的裁剪；`SubscriptionServiceTest` 41 条（含「清掉订阅级地址」「列表的消费者 / 状态过滤」，以及评审后补的「无关修改不过回调地址的闸」「生效地址这一刻才开始继承的两种修改过闸」）；`SubscriptionMatcherTest` 39 条（名称目录随快照载入、补扫第二段）；`SubscriptionAdminMessageHandlersTest` 16 条（v1.2.1 起 15 → 16：delivery 的 skip / skip_pending / stats 三个新类型的接线）；`QueryServiceTest` 29 条；`QueryMessageHandlersTest` 5 条 |
| 投递队列（单测） | `DeliveryServiceTest` 74 条：入队、认领、回执（complete / requeue / failDead）、租约过期清扫、退避、重投、死信重排；v1.2.1 新增——跳过只动 PENDING（DISPATCHED / 终态行 10402、行不存在 10605、条件更新没命中按竞态落 10402）、重投接受 SKIPPED（PENDING 仍拒）、清队（整队置 SKIPPED、订阅不存在 10605）、`delivery.list` 的 consumer_id / status 过滤与订阅名 / 消费者名 / 消息摘要回填（正文 121 字截成 120 + 「…」）、`delivery.stats` 的 totals 与按订阅分组的映射 |
| 条件语义（真库） | `SubscriptionDeliveryIntegrationTest` 14 条，其中 v1.2.0 新增 K 段 4 条：① 按名称 / 备注的通配条件在触发钩子上命中——群聊条件只对群、联系人条件只对单聊、选中的会话与两类条件之间是「或」、范围与其余键之间是「且」、不在通讯录里的会话只有按 ID 的条件能命中；② 补扫第二段把钩子没入的队补上；③ 改条件后不手动刷快照、下一条消息就按新条件入队，不回填；④ 命中预览（含「带 `accounts` 时名字只认这些账号名下的」与「只带 `chats`：不查库，目录里没有的会话也有行、名字为空」） |
| 管理台静态核对 | `npm run filter-model-check`（`admin-ui/scripts/filter-model-check.mjs`，不用起服务端，共 140 条断言）：管理台那份条件模型（`admin-ui/src/api/subscriptionFilter.ts`）与服务端 `SubscriptionFilter.java` 是同一套语义的两份实现，这里钉住它们不漂——解析的边界（坏 JSON / 数组 / 标量都当「没有条件」）、线上 filter → 表单 → 交回去的条件这一趟往返合乎规范形的每条规矩、把 Java 单测里「原始输入 → 规范形」的用例原样喂给 TS 这一份逐条比对（另有三份条件的 sha256 与服务端算出的值相同，即规范文本逐字节相同）、上限常量与校验边界 |

**最终验收**（v1.2.0 跑了三轮，数字相同。第一轮：2026-12-14 18:17 构建的 jar，当天跑完探针；第二轮：2026-12-15 10:50 重新构建的 jar，
把下面第三、四条也包含进去——两轮之间没有动任何运行逻辑，只改了注释与测试夹具里的示例标识、三个脚本的默认账号，
多带了一个不参与运行的建库脚本，另修了一个探针的时序假失败和一个会改内置计划启停的集成测试；第三轮：2026-12-15 12:26 构建的 jar，Java 代码与第二轮相同，只有管理台静态资产不同——SDK 按上游规矩收编（见下面第六件）与手机端堆叠表格）：全量测试 57 个类 822 条，0 失败 / 0 错误 / 0 跳过
（`msg` 包 261 条；v1.1.1 是 56 个类 722 条 / 257 条）；`ui-check` 175 项、`a11y-check` 142 项（axe 35 个状态、0 违例）、
`responsive-check` 186 项、`layout-check` 37 项、`component-check` 43 项、`filter-model-check` 140 项、`msg-check` 51 / 55 项、
`reconnect-check` 12 项、冒烟 20 / 25 / 26 项；与 wxbot-helper 的同步验收 PASS=74 / 0 / 0（第二轮 72 / 0 / 0：令牌闲置自愈那 2 项走了，真实账号那一轮没有新消息、
那 2 项没走）；`script_smoke.py` 45 项。清库后核对 34 项全为 0，真实数据原样（5 个账号 / 120 条消息 / 5 个会话 / 20 个联系人）。
`ui-check` 新增的 39 条第一次实跑时有一条假失败：「会话名字 60 秒内不重查」那条只数了 WebSocket 帧，而首屏那次取名走的是 HTTP 回退；
页面的行为是对的（之后两次重取一次都没再发），
钩子把 HTTP 这一路也数进来之后 175 项全过。`msg-check -- --with-limit` 第二轮第一次跑有 2 项假失败：窗口里还压着一分钟内
前一个探针留下的旧请求，打满时服务端提示「请 1 秒后重试」，聊天页还没打开额度就恢复了（页面那一条正常拿到了昵称，
行为是对的）。探针改成提示不足 10 秒时先等最旧的一批出窗再打满（旧请求分几批落进来的就再来，最多三次）；改后正常条件下
跑了 3 次、造了旧请求的条件下跑了 4 次（新加的那段分支确实走到了），都是 55 项全过。

**v1.2.1 第四轮**（2026-12-15，订阅记录与队列管理）。全量测试见上表（57 类 833 条 0-0-0，16:51 构建；本轮只改了管理台前端，Java 代码与该构建相同）。回归链与 v1.2.0 第三轮同一套：helper 联调 PASS=74 / 0 / 0、`script_smoke.py` 45 项、演示截图重拍 12 张、清库后核对 34 项全为 0（真实数据原样：5 个账号 / 143 条消息 / 5 个会话 / 20 个联系人——消息数比第三轮多 23 条，是真实账号自己的新消息，探针只加前缀数据）。管理台探针：smoke 20 / smoke-events 25 / smoke-perf 26 / component 43 / filter-model 140 / msg-check 51 / layout 37 / reconnect 12 / msg-limit 55、`ui-check` 198、`a11y-check` 149（axe 独立审计 0 违例）、`responsive-check` 186。第一遍跑出三处失败，都是新页面接进探针时的真问题，修后复跑全绿：① `ui-check` 新增段的一处断言把 `waitForFunction` 回调里引用的外层变量（消息正文）带进了浏览器上下文——回调序列化后闭包不可见，改成经参数传入；② 同段三处接口核对写成了「全库待投递 == 1」的绝对断言，而库里有真实订阅的积压（跑的时候还实时涨了 23 条），改成「基线 ±1」的相对断言；清队入口原先搭在 4 节那棵（已被「行内删除」用例删掉的）订阅上，另建一棵、入队恰好 1 条再走抽屉；③ 记录页在 1440 宽的容器里因列预算超出触发窄容器堆叠（列收成 8 列），积压卡换原生 `button`（axe aria-allowed-role），最老积压一行换主文字色过对比度，两个探针的页面清单 / 菜单数补上第 9 个页面。

**另外六件不在诉求里、做的时候顺手处理的事**：

- README 的截图改成只用演示数据（`readme-shots` 先造一套演示数据、把每个页面筛到只剩它，视口里出现库里的真实标识或外链头像就不出图）。
  起因：仓库是公开的，而 2026-11-24 起提交的截图拍的是开发库里的真实数据（联系人的用户名与头像、聊天页里的消息原文），
  已随 `main` 与本分支推送。现在工作区里的 12 张只有演示数据。历史提交里的旧图：仓库所有者 2026-12-15 决定改写历史——
  两个分支在本地改写并逐提交核对（38 对提交的父子结构、作者与时间戳不变，提交说明只换了标识；9 张截图的全部旧版本换成
  演示数据版，这样各提交的 README 里图片不断链），已强推；GitHub 上的仓库由所有者删库重建后重推（删库之前旧提交按提交号
  仍能打开）。
- 独立评审：两个只读的评审分支（分别看服务端与管理台，不让它们跑构建和探针，所以能和别的分支并行）挑出 8 处测试与探针
  都没覆盖的真缺陷——服务端 1 处（`update` 过闸的范围，#16）、管理台 7 处（#17）。都已修、各补了断言。评审给的修法也过了一遍
  自己的判断：「名称必填」没有照评审的建议全改成选填，只放开了编辑（见 #15）。
- 示例里的真实标识换成虚构值（同一次改写里把所有提交中的这些字符串一并替换）：开发库里的账号 ID、一个群号、一个联系人 ID
  与昵称，原先出现在 README、设计文档的示例、javadoc、测试夹具和三个脚本的默认账号里（`auto_reply_demo.py` 不带参数跑会
  真的给这个账号建发送任务）。现在是 `wxid_example0001_8316`、`12345678901@chatroom`、`sampleuser`、「某客户」；脚本默认的
  账号不存在，不带参数跑不会建任何任务。核对方法：把库里的真实标识（账号 / 联系人 / 会话 / 群 / 消费者 / 订阅的名字）拿出来
  到历史与工作区里逐个找，另按通用模式（wxid_ / @chatroom / 内网地址 / JWT / 消费者凭据 / 邮箱）扫一遍，0 命中。
- 建库脚本迁进仓库：`src/main/resources/db/schema.sql`（`wx_` 23 张表 + 4 个视图，v1–v8 都在里面，幂等）。它原先只在设计
  阶段的另一个目录里，那个目录要下线。在空库上实跑过一遍：与开发库的 28 个关系、299 列逐列一致，重复执行无报错；
  v7 / v8 增量在全新库上也可以直接跑。README 的建库与启动步骤、两份 SQL 的注释改成仓库内路径。被注释引用的那几份设计
  文档没有迁（迁进公开仓库就等于公开）。
- SDK 组件按上游规矩收编：项目里 `admin-ui/src/components/sdk/` 只是组件源（本机的 skills/fc-web-sdk/sdk）的镜像，改组件一律
  先改源、再整目录拷贝到项目（62 个文件 md5 校验一致）。收编的同时把组件在窄容器下的行为补齐：`FcTable` 的 stack
  （容器放不下整张表就逐行堆叠成卡片，手机上各列表不再横向滚动、固定的操作列不再盖住内容）、`FcDrawer` 的 padded
  （带标题的抽屉正文留内边距，与标题对齐；底部弹层 / 侧栏面板照旧铺满）、`FcSegmented` 选项放不下时整条横滑并自动把
  选中项滚进可视范围（任务页 7 个状态在手机上原先挤成一团叠字）。`msg-check --with-limit` 顺带修掉了窗口里压着旧请求时的
  2 项假失败（见「最终验收」）。
- 修掉一个会改生产状态的集成测试（`TaskDispatchIntegrationTest`）：它收尾时无条件把三条内置计划恢复成启用，再把下一次
  物化时间往后拨一个周期；清库按 `id > 3` 删计划，管理员自己建的计划也在这范围里。后果是跑一遍全量测试，管理员停用掉的
  计划就被重新启用（2026-12-15 实测：按决定停用的 2 号计划在一次重新构建之后又成了启用），周计划每跑一次推迟一周。
  现在只删挂测试账号的计划；种子的启停在停用前记下来、结束后原样恢复；物化时间全程不碰。验证：停用 2 号计划后跑全量
  构建（822 条全过），构建前后三条计划的启停与物化时间逐项相同。这一处只动了测试代码：重新构建的 jar 与跑过第二轮全量
  回归的那个逐文件相同（558 个条目，只差清单里的构建时间），所以没有重跑浏览器探针，只补跑了冒烟 20 / 45 项。

### 12.5 账号运行态与多账号筛选（v1.3.0）

**起因**：接入方的诉求是「要可以看到注册上来的微信号（wxbot-helper）及在线状态（刷新 token 算在线吗？）；当前只能单一
微信消息源；查询、订阅要以微信号为过滤条件；怎么看有什么微信号注册上来接任务」。v1.3.0 的回答：在线只认心跳与 task 拉取
（refresh 轮转不参与），接单状态按心跳 + 拉取 + 显式声明综合判定，查询 / 订阅 / 投递 / 任务全线按账号过滤，
管理台拆出「微信账号」运行视图页。接口细节见 §6.7。

**契约变化**：v9 迁移只加 9 个可空列（幂等、无索引无回填）；请求类型仍为 53，无新类型；全部新参数可选，
旧 helper 不改协议照常工作（模式与能力由 task 流拉取观察）。

**独立评审 13 项（2 高 / 8 中 / 3 低），全部修复并补断言**：

| # | 级别 | 缺陷 | 修法 |
|---|---|---|---|
| 1 | 高 | 多账号同名会话错派账号：`chat.list` 不带账号时按 username 聚合出一行，管理台聊天页的选中态、深链、发送归属都从「第一行」推断账号——A、B 两号共用一只群时，点同名行可能把发送任务派给另一个号 | `chat.list` 升级为**账号 × 会话**出行（§6.7.6）；前端选中键、草稿、回显、发送全部改 `(账号, 会话)` 复合键；发送提示明示「发送给 {to} · 由 {account} 执行」。`QueryChatsSummaryIntegrationTest` 对真库验证同名会话双行、摘要逐对隔离 |
| 2 | 高 | 草稿跨账号串写：草稿与输入回显以 username 为键，切到另一个号的同名会话时草稿跟着走 | 草稿 / 回显同样以复合键存取；`sendDraft` 快照「当时选中的账号 + 原文」，只清未被编辑过的草稿。`account-race-check` 用扣包探针实证：A 号发送受理期间切到 B 号同名会话，任务仍归属 A、B 的草稿与界面不被污染 |
| 3 | 中 | 显式声明空能力的账号被误判 READY：只看 `task_types` 是否为空，「声明了无能力但还挂着拉取连接」的账号照样 READY | `account.get` / `account.list` 回传 `task_types_declared`；`true + []` = 无能力，`accepting` 与 READY 谓词都排除（`AccountVO` + `AccountService` 的 `BTRIM(task_types) <> ''`）。`AccountVOTest` / `AccountServiceTest` / `AccountRuntimeIntegrationTest` 各补一条 |
| 4 | 中 | `delivery.stats` 的 totals 与按订阅行口径不一致：totals 是全库账本，账号化后只按订阅行过滤会把两边算岔 | totals 与按订阅行同口径：JOIN 未删订阅 + `jsonb_exists(filter->'accounts')`；`delivery.list` 的 account 过滤收严为「消息来源 **且** 订阅生效」（`DeliveryServiceTest` 断言子查询与参数） |
| 5 | 中 | 聊天页过期回包竞态：切账号 / 切会话后，先前慢请求的回包覆盖新选中态的数据 | 会话列表与消息流各加请求序号 + 请求时快照（账号 / 会话）回包校验，过期回包整包丢弃 |
| 6 | 中 | 消息页同样的竞态：搜索、命中列表被旧 loading 阻断或被旧回包覆盖 | `chatSeq` / `msgSeq` / `hitSeq` 三组序号；清搜索 / 切账号主动作废在途请求并清态 |
| 7 | 中 | 通讯录页首屏两半（列表 + 统计）与记录页订阅下拉的过期回包 | `Contacts` 三组序号、两半独立守卫；`Records` 加 `subscriptionSeq` |
| 8 | 中 | 聊天页辅助查询不带账号：取名 / 头像批次与群成员合并按 username 查，跨号同名时取错或合并错 | 名字 / 头像缓存按 `账号\nusername` 键，批次按账号分组、`contact.list` 带 account；群成员 `union` 只在全局视图开 |
| 9 | 中 | 令牌详情展示陈旧账号状态：账号被删 / 列表翻页后，详情抽屉还摆着旧账号的令牌 | 详情独立续取（`refreshDetail`）+ 失败时 `role="alert"` 的提示段；显式空能力显示「无任务能力」标记 |
| 10 | 中 | 实时消息不过滤来源：另一账号来源的消息被追加进当前账号的会话 | `message.created` 载荷新增 `source_accounts`（§6.7.7），聊天页与消息页实时追加前按来源过滤 |
| 11 | 低 | 账号下拉只拉第一页 20 行：注册账号多于 20 个时下拉残缺 | `AccountFilterSelect` 改全量分页拉取（200/页循环到 `has_more=false`），聊天 / 消息 / 通讯录 / 订阅 / 记录 / 任务六页共享；订阅页列表筛选与表单账号多选共用同一份清单 |
| 12 | 低 | 下拉不自动刷新：新注册 / 注销的账号要刷新页面才出现 / 消失（复审指出订阅页此前是自拉一次、不在共享刷新里，文档却把它算进共享页——已把该页接进共享组件） | 15 秒静默刷新 + `loaded` 事件；`account-race-check` 实证运行中增删账号不用刷新页面 |
| 13 | 低 | 长轮询 500ms 兜底复取写账号活性：挂着不动的连接把自己刷成在线 | `PullStream.onPoll` 钩子只在 `MessagePullService.fetch()` 外部门户调一次（§6.7.2）；新 `MessagePullServiceTest` 用 650ms 长轮询断言 `onPoll` 恰 1 次、取件 ≥ 2 次 |

**测试证据**：

| 层 | 证据 |
|---|---|
| 运行态判定（单测） | `AccountVOTest`：presence 三态、`presence_expires_at`、观察模式（on / hybrid / custom）、显式 off、IDLE、显式空能力永不 READY（哪怕仍在心跳与拉取）、超时窗口 = max(30, 默认, 间隔×3)；`AccountServiceTest`：三筛在分页前（SQL 断言含 `BTRIM(task_types) <> ''` 与取反谓词）、keyword 转义；`TaskServiceTest`：`observeTaskPoll` 独立写 last_seen / poll / types（空串 = NULL 区分）、空手拉取也算证据、claim 只在领到时写 `last_task_claim_at` 且不再写运行字段 |
| 多账号会话（真库） | `QueryChatsSummaryIntegrationTest`：同名会话按账号出双行、摘要逐对隔离、全局查询 LEFT JOIN 保住无来源行（`account=null` 仍显示）、带 account 参数时该账号无消息的会话也出行 |
| 事件与投递 | `MessageEventStreamIntegrationTest`：`message.created` 载荷断言 `data.source_accounts`；`DeliveryServiceTest`：stats totals 与行的同口径 JOIN、`delivery.list` 账号过滤的子查询与参数 |
| 长轮询观测 | 新 `MessagePullServiceTest`：650ms 长轮询期间 `onPoll` 恰好 1 次、fetch ≥ 2 次（复取不写账号） |
| 运行态（真库） | `AccountRuntimeIntegrationTest`：心跳 / 拉取推进在线与接单、refresh 不推进；显式空能力场景 IDLE 且不在 accepting=true；B 专属订阅先入队后补 A 来源 → A 的列表 / 总计 / 行口径一致（totals pending=3、行和 = totals、全局行 pending=2、`source_accounts` 含两账号） |
| 契约基线 | `MessageAdminContractTest` 重录：`admin-reply-shapes.json` 的 `account.get` / `account.list` 行增 `task_types_declared`，其余形状逐行不变 |
| 竞态探针 | 新 `admin-ui/scripts/account-race-check.mjs`（31 项断言，真实浏览器 + 扣包）：同名会话按账号隔离选中 / 草稿 / 回显 / 发送归属、扣包竞态（聊天消息 / 列表、发送受理、消息搜索、通讯录首屏、记录订阅下拉）、共享下拉轮询发现增删账号、令牌详情旧状态警告；任务类接口交叉核对并即时取消，不打真账号 |

**最终验收**（2026-12-15，本分支，两轮）。第一轮：管理台两处响应式修复（390px 下 `.el-pager` 不换行撑破文档、消息页长会话链接列不截断）合入后重新 `npm run deploy` + 完整 `clean package`：60 个测试类 857 条，0 失败 / 0 错误 / 0 跳过（jar 73,206,741 字节），最终 jar 上复跑浏览器探针全绿（race 31 / ui 207 / responsive 186 / a11y 149 + axe 38 状态 0 违例）；readme-shots 第一次实跑被保险 ② 拦下 3 张——筛选条里排在搜索框前面的「微信号」下拉内部也有 input，`typeInto` 取第一个可见 input 时打进了下拉的过滤框、关键词没生效，改为按 `aria-label` 精确定位搜索框后 13 张全出（**新增 `accounts.png`**）。独立复审（只读、全新上下文）核验 13 项修复后挑出：1 处功能残留（订阅页的账号清单不在 15 秒静默刷新里，文档却把它算进共享页）、5 处文档与实现不符（§6.7.7 把投递载荷也写成带 `source_accounts`、共享页清单漏了任务页、修订历史两处 §12.4 误引与三筛误名、`MessageType` 注释还写 50 种）、3 处低项（`QueryVOs.ChatVO.withAccount` 死代码、`task_mode` 的 SQL 与 VO 在直改库场景的口径分叉、下拉里从未上线账号显示「离线」）。**第二轮整改后重新 `clean package`：仍是 60 类 857 条 0-0-0**（jar 73,206,155 字节），四项探针在最终 jar 上重跑仍全绿：`account-race-check` **31 / 0**、`ui-check` **207 / 0**（全程无 4xx / 5xx、无脚本异常）、`responsive-check` **186 / 0**、`a11y-check` **149 / 0** 且 **axe-core 4.14.1 独立审计 38 个状态违例节点 0 个**；13 张演示截图按最终 jar 重拍全出——复审给的第二轮收尾条件（`tasks-en.png` 里账号下拉面板没收起，盖住了列头）随后已修：`readme-shots` 的打字助手不再「找不到就兜底第一个 input」（那张图的根因是 `locale='en-US'` 被当成非英文、按中文标签找搜索框没找到，兜底把字打进了账号下拉的过滤框），改为按 `aria-label` 精确匹配 + 最多等 6 秒、截图前按 Esc 收掉在途浮层，重拍后 13 张全出、下拉收起；清库 + `verify-clean` 核对全 0、真实数据原样（5 个账号 / 143 条消息 / 5 个会话 / 20 个联系人）；三条内置计划启停逐项复核（1 启用 / 2 停用 / 3 启用）未被测试改动。以上数字全部读自 `target/*-final2.out` 与 surefire 汇总——清库核对、计划复核、探针输出这次都落了盘，可独立复核。

**独立复审结论**（只读、全新上下文，两轮）：第一轮核出 13 项中 12 项「已修复且断言钉住」+ 1 项功能残留与 5 处文档不符；第二轮逐项确认整改属实、第二轮证据时序自洽、无功能回归，**三项评分 功能 9.6 / 外观 9.5→（收尾条件完成后）9.6 / 可开源 9.6，「三项都 ≥9.5」成立**。遗留的已知项（既有、非本轮引入，未写入其它文档故在此说明）：Tokens 页注册码列表 `loadCodes` 无请求序号守卫——注册码翻页连点理论可让旧回包覆盖新页，后果轻（纯展示、有分页器自身的一致性兜底），留作后续小项。

---

## 附录 A · 信封 JSON Schema

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "$id": "https://wxbot.local/schema/message-envelope-v1.json",
  "title": "MessageEnvelope",
  "type": "object",
  "required": ["mid", "type", "ts"],
  "properties": {
    "v": { "type": "integer", "const": 1, "default": 1 },
    "mid": { "type": "string", "minLength": 8, "maxLength": 64, "pattern": "^[A-Za-z0-9_-]+$" },
    "type": { "type": "string", "pattern": "^[a-z][a-z0-9]*(_[a-z0-9]+)*(\\.[a-z][a-z0-9]*(_[a-z0-9]+)*)?$" },
    "ts": { "type": "string", "pattern": "^[0-9]{13}$" },
    "data": { "type": ["object", "null"] },
    "reply_to": { "type": "string" },
    "code": { "type": "integer" },
    "message": { "type": "string" },
    "error": {
      "type": "array",
      "items": {
        "type": "object",
        "required": ["field", "code", "message"],
        "properties": {
          "field": { "type": "string" },
          "code": { "type": "string" },
          "message": { "type": "string" },
          "rejectedValue": { "type": "string" }
        }
      }
    },
    "trace_id": { "type": "string" },
    "seq": { "type": "string", "pattern": "^[0-9]+$" }
  },
  "allOf": [
    {
      "if": { "required": ["reply_to"] },
      "then": { "required": ["code", "message", "trace_id"] }
    }
  ]
}
```

## 附录 B · 调用方视角

对调用方来说，整套接口只有两个函数，传输不同、消息体相同：

```ts
// 请求：返回与 messages 等长同序的回执数组
push(messages: Envelope[]): Promise<Envelope[]>
// 取件：返回一条流上的下发消息
pull(stream: 'task' | 'delivery' | 'event', opts?: PullOptions): Promise<Envelope[]>
```

- HTTP 下 `push` 是 `POST /v1/push`（一次一条时就是长度为 1 的数组），`pull` 是 `POST /v1/pull`。
- WebSocket 下 `push` 逐条发帧并按 `reply_to` 等回执，`pull` 发一条 `pull` 帧并等它的回执。
- 调用方只认 `type` 和 `data`；`mid` 由客户端库生成并保证唯一。
