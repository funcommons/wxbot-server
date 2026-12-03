# wxbot-server 消息化接口设计（推送 / 拉取双接口 + WebSocket 绑定）

> 把原来的 52 个 REST 端点收敛成两个消息接口：`POST /v1/push`（推送）与 `POST /v1/pull`（拉取）。
> 消息体与传输无关，WebSocket（`GET /v1/ws`）只是同一套消息体的帧化绑定。
>
> **旧 REST 同步接口已于 2026-12-03 拆除**（与 wxbot-helper 联调通过之后，见 §2.4、§8）：原路由一律 404，
> 服务端对外只剩这三个入口加 blob 字节通道。各类型的字段与状态机，语义权威仍是 `API_DESIGN.md` /
> `TASK_DISPATCH.md` / `SUBSCRIPTION_DESIGN.md`——那三份里的 REST 路径是历史形态，现在对应 §5 的消息类型。
> 本文只定义「怎么用消息表达它们」；数据字段与状态机一律以那三份为准，不在此重复。

| 项 | 值 |
|---|---|
| 文档状态 | 已实现（v1.1.1）。§11 的评审项按 §12.2 的口径落地，结论不同时按表中「要改哪里」调整 |
| 创建日期 | 2026-11-25 |
| 作者 | Claude Code（初稿） |
| 规范依据 | mc-api-spec v1.7、mc-doc-api v1.0 |
| 数据库变更 | 新增 1 张事件表（`src/main/resources/db/upgrade/v7__wx_event_log.sql`，幂等）；v8 删掉没人读的 `wx_account.last_sync_at`（`db/upgrade/v8__drop_wx_account_last_sync_at.sql`，幂等；可选——代码不引用这一列） |
| 影响模块 | 新增 `msg/` 包，管理台只走本接口。2026-12-03 起旧 REST 同步接口全部拆除：12 个 Controller、废弃头过滤器、`Idempotency-Key` 接线与只服务旧端点的限流档一并下线，各类型的适配器落在 `msg/handler/`，列表查询下沉到 Service。`Service` 另有两个钩子：事件发件箱、投递入队回传。Swagger UI（springdoc）随旧端点下线 |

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

### 5.3 类型总表 · 管理与查询（admin，40 种）

| # | type | 类别 | 原端点（已拆除，blob 通道除外） | `data`（请求） | `data`（回执） |
|---|---|---|---|---|---|
| 10 | `account.create` | 命令 | `POST /v1/accounts` | `AccountRegisterRequest` | `AccountVO` |
| 11 | `account.delete` | 命令 | `DELETE /v1/accounts/{account}` | `{account}` | `{}` |
| 12 | `token.issue` | 命令 | `POST /v1/accounts/{account}/tokens` | `{account, ttl_seconds}` | `AccountTokenVO` |
| 13 | `account.list` | 查询 | `GET /v1/accounts` | `{page, page_size}` | `PageVO<AccountVO>` |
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
| 31 | `subscription.update` | 命令 | `PUT /v1/subscriptions/{id}` | `{subscription_id}` + `SubscriptionUpdateRequest` | `SubscriptionVO` |
| 32 | `subscription.delete` | 命令 | `DELETE /v1/subscriptions/{id}` | `{subscription_id}` | `{}` |
| 33 | `subscription.get` | 查询 | `GET /v1/subscriptions/{id}` | `{subscription_id}` | `SubscriptionVO` |
| 34 | `subscription.list` | 查询 | `GET /v1/subscriptions` | `{consumer_id, enabled, page, page_size}` | `PageVO<SubscriptionVO>` |
| 35 | `delivery.list` | 查询 | `GET /v1/subscriptions/{id}/deliveries` | `{subscription_id, status, page, page_size}` | `PageVO<DeliveryRowVO>` |
| 36 | `delivery.requeue_dead` | 命令 | `POST /v1/subscriptions/{id}/requeue-dead` | `{subscription_id}` | `{requeued}` |
| 37 | `delivery.redeliver` | 命令 | `POST /v1/subscriptions/deliveries/{delivery_id}/redeliver` | `{delivery_id}` | `{delivery_id}` |
| 38 | `chat.list` | 查询 | `GET /v1/chats` | `{account, is_group, page, page_size}` | `PageVO<ChatVO>` |
| 39 | `message.list` | 查询 | `GET /v1/messages` | `{chat_username, create_time_after, create_time_before, sender_username, type_name, cursor, limit}` | `CursorPageVO<MessageVO>` |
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

`statistic.daily`（v1.0.3 的加法，§12.1 #31）：近 N 天每天的入库量——按上报批次的开始时间切天。`days` 取 1–90（缺省 14）；`tz_offset_minutes` 是相对 UTC 的分钟数、东为正（东八区 480，浏览器里即 `-new Date().getTimezoneOffset()`），范围 ±14 小时；越界 → 10102（`field=days` / `tz_offset_minutes`）。回执 `{days, timezone, list: [{day, batches, failed, messages, inserted}]}`：恰好 N 天、升序、最后一天是那个时区的「今天」，没上报批次的日子各项为 0。`messages` 是收到的合法消息数，`inserted` 是新入库的条数，两者之差即重复合并；`failed` 是状态不是 OK 的批次数。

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
| admin | admin JWT 或管理台固定串 | §5.3 全部 40 种 | `event` |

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
        "account": "wxid_c00pwixax7xv22_8316",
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
            "sender_username": "wxid_c00pwixax7xv22_8316",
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
        "last_sender_username": "wxid_c00pwixax7xv22_8316",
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
          "sender_username": "wxid_c00pwixax7xv22_8316",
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
打开 WebSocket:
  拉取(stream=event, wait_ms=250000) 常驻 → message.created → 当前会话追加气泡；task.changed → 任务页刷新
```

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
| 不存回执（自然幂等） | 全部查询（22 个 `*.list` / `*.get` 类型） | 重试天然安全；管理台轮询每次都是新 `mid`，存回执只会撑大 Redis 并回放旧数据 |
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
| 回执形状与错误码的基线（原「新旧等价」契约测试） | `MessageAdminContractTest`：40 个管理类类型全部经消息接口走通，三层断言——① 业务：写路径的结果读回来逐字段断言；② 39 种回执的 `data` 骨架（键集合、值类型、数组首元素的结构）与 `src/test/resources/msg/admin-reply-shapes.json` 逐项相同；③ 81 行错误矩阵（40 个类型全覆盖）的 `code` / `message` / `error[]` 与 `admin-error-matrix.json` 逐字相同。两份基线是拆除前在旧构建上录的（当时另有 `MessageAdminParityTest` 用同一套入参证明旧端点与消息接口逐项等价，该测试随旧端点删除）；拆除后重录一次：39 种形状里只有 5 个叶子变化（三处 `last_sync_at` 由空变有值；`account.get` 的 `hostname` / `last_seen_at` 是因为用例里多发了一次心跳），错误矩阵 81 行逐行不变。要改契约：先改代码与业务断言，再带 `-Dwx.contract.record=true` 重录并逐条核对 diff |

| 旧 REST 端点拆除 | `MessageOpsIntegrationTest`：拆除前的 51 条路由逐条 404——带有效 admin 令牌、不带令牌、令牌无效、换个方法打，都是 404，不带 `Deprecation` / `Link` / `Sunset`，不回 10001；留下的入口（push / pull / ws / blob / 管理台）照常可达。原 Controller 的单测按用例搬到 `msg/handler/` 的 8 个处理器单测里（编排次序、路径参数并入 data 后的 10101 / 10102、无返回值的写操作回 `{}` 等）；`MessageAdminParityTest`、`IdempotencyKeyFormatTest` 随被测代码删除；Swagger 端点同样 404；没匹配上的请求有一行 `[资源不存在]` 日志（`OutputCaptureExtension` 抓控制台输出） |
| 与 wxbot-helper 联调 | `scripts/helper_sync_check.py`：真实 helper（`wxbot-helper.exe`，2026-12-01 构建）× 本服务端，PASS=70 / FAIL=0 / SKIP=0（最终 jar，v1.1.1）——A 实账上报链路 25 项、B 任务链路 14 项、C 协议级 31 项（令牌闲置过期的那一轮另走 2 项自愈检查，当天 18:13 在拆除后的构建上是 PASS=72）。23:02 那一轮真实账号来了新消息：「有消息落库后 `last_sync_at` 跟着刷新」「新增行数 = `n_inserted`」第一次真跑到并通过，同时暴露出验收脚本里的一个下标错误（下午给批次统计加列时漏改了一条断言），已改成按名字取。拆除前的门禁跑是 PASS=65 / FAIL=1，唯一不过的一条是 `account.last_sync_at` 恒为空（§12.1 #32）；修掉之后在最终 jar 上重跑即这一行。不做的：不经真实 helper 发 SEND_MESSAGE（它会真的在微信里输入发送）、不经 helper 上传 blob、`task.renew` 的真实触发没有覆盖（helper 没有走到续租那条路径），协议级另有覆盖 |
| 仓库脚本迁移 | 打旧端点的五个脚本（`admin_token.py` / `auto_reply_demo.py` / `t10_acceptance.py` / `t10_webhook_proof.py` / `t10_deploy_accept.sh`）改走消息化接口。`scripts/script_smoke.py` 对着本机服务端把每个脚本、每条分支跑一遍：45 项全过。第一次跑就抓出两处迁移错误——`rotate_tokens` 多一个没人传的形参，两个脚本的轮换路径一调用就崩；`t10_acceptance.py` 的 `call()` 只在外层 code=0 时才取逐条回执，单条失败时拿到的是 10700 而不是它自己的码。不在自检里的：`t10_acceptance.py` 的 WEBHOOK 两步（要公网回声端点）、`t10_webhook_proof.py` 整脚本（要代理 + recorder）、动态 admin 令牌的轮换成功路径（桩传输） |
| 两种传输下同一请求的回执一致 | `MessageWebSocketIntegrationTest`（12 项，真实 Tomcat + JDK WebSocket 客户端）：同一请求分别走 HTTP 与 WebSocket，回执 JSON 相同；会话上限与续接、凭据吊销、二进制 blob 通道、协议错误、帧洪泛、服务端心跳 |
| 事件流 | `MessageEventStreamIntegrationTest`（8 项）：事务性发件箱、因果次序、首拉从末尾起、分页与过滤的游标语义、长轮询唤醒与超时、保留期清理与游标过期 |
| 推送 / 拉取契约 | `MessagePushIntegrationTest`（22 项）：信封形态、批级 / 条级拒绝、10700、gzip、幂等与回放、按类型限流、隔离、体积上限、长轮询、挂起上限 |
| 断连重连后不丢事件 | 游标是不透明串（事件序号），保留期内可续读；游标过期回 10402，客户端不带游标重拉。管理台客户端带着游标重连（`admin-ui/src/api/msg.ts`）。另有 `admin-ui/scripts/reconnect-check.mjs`（12 项，真实浏览器）：杀掉服务端再重启，服务端刚恢复、浏览器还没连回时上报的一条消息，在浏览器自动重连后自己出现（页面不刷新），之后的新消息照常实时到达 |
| 管理台功能回归 | `admin-ui/scripts/msg-check.mjs`：51 项端到端断言（真实浏览器 + 服务端）——只走三个入口、概览 9 查询合并成 1 次推送、入库趋势图（14 根柱、最后一天是今天、取数按浏览器时区切天、悬停给出当天明细、表格视图 14 行）、概览取不到数时的样子（页面里模拟 10900，HTTP 与 WebSocket 两条路都拦：首屏整批取不到 → 原地说明 + 重试，不摆统计卡、空表和骨架屏，不另弹提示；重试时只有趋势图那一条取不到 → 统计卡与两张表照常有数、趋势图那一块单独说明；再重试 → 图出来）、连接可用时请求帧走 WebSocket、巡览 7 个页面无旧 REST 调用与报错、聊天页与任务页实时刷新；聊天页整页的显示名只发 1 条 `contact.list`（带几十个用户名）、群成员照样解析，第一条被限流（页面里模拟 10500）时先回退 wxid、不报错、不重发，等回执里说的 2 秒过去后补齐。加 `--with-limit` 共 55 项：真把 WebSocket 上 `contact.list` 的额度打满（服务端回 10500，子码 `RATE_LIMITED`），页面等窗口过去后自动补齐，前后只发了 2 条 |
| 管理台写流程 | `admin-ui/scripts/ui-check.mjs`：85 项（真实浏览器逐个点击，每一步另用接口交叉核对）——注册账号 → 签发令牌（剪贴板回读）→ 注册码签发 / 作废 → 消费者 → 订阅（非法 JSON 当场拦截、启停、投递抽屉、删除）→ 聊天页发送（无归属账号时不建任务；有则用会话自己的账号）→ 任务取消 / 执行历史 → 通讯录搜索（含 `keyword` 超 64 字符回 10102）与群成员 → 消息全文搜索 → 删除账号 / 消费者；全程断言无脚本异常、无 4xx / 5xx |
| 管理台外观 | `responsive-check`（158 项，真实浏览器）：390 / 768 / 1024 / 1440 四个视口加手机横屏 844×390，各巡 8 个页面不横向溢出、顶栏两簇不互挤；触控设备上每个可点控件的热区都 ≥ 44×44（整页、侧栏抽屉、每个弹窗 / 抽屉、外观弹层）；手机 / 平板上每个弹窗 / 抽屉不宽于视口；手机侧栏抽屉、聊天单栏（进聊天区落在最新一条、返回列表再进接着读）；中英切换即时生效并记住，英文界面在手机与桌面各巡一遍，Element Plus 自带文案跟着走。`layout-check`（37 项：聊天页定高布局、消息流与接口对账；间距令牌、分区卡片与弹窗的内边距、页面骨架的间距，入库趋势图的柱宽（封顶 24px）、画图区连日期轴都在卡片里不出内滚动、日期轴跟着卡片宽度收放（桌面 14 个日期全标、手机只标 3 个）、卡片头部的排法；桌面与手机各量一遍计算值），以及表格里数字列的靠右对齐与等宽数字（任务页的「尝试」、消息页会话列表的「消息数」）。`component-check`（37 项静态巡检：模板里用到的 `Fc*` 组件都已导入，写死的 i18n 键中英两种语言都在、键集合一致、英文包没有漏翻、插值占位符一致）。第二轮巡检修掉的版式问题：Fc SDK 的组件按 `--space-*` 间距令牌取值、`FcSection` 的内边距由宿主给，这两样本项目原先都缺——令牌不存在时 `var()` 整条声明失效，所有分区卡片、弹窗 / 抽屉的头体脚都是 0 内边距（标题贴着卡片边角、表格顶着边框、分页条最右边的字被切掉）；补在 `admin-ui/src/styles/spacing.scss`。概览页的统计卡不再套在另一张卡片里、手机竖屏排两列；订阅列表的「消费者」列显示名字而不是截断的 ID |
| 管理台无障碍 | `admin-ui/scripts/a11y-check.mjs`：126 项（真实浏览器；没装 axe-core 时 124 项，最后 2 项打 SKIP）——① 登录页 + 8 个页面在 5 种配置下（桌面亮 / 暗、桌面英文、手机中 / 英）每个可点控件、输入框、单选组都有可访问名称（不靠占位符、不是符号、不是没绑定的字面量），手形光标的东西键盘都够得着，文字对比度过 WCAG AA，`<html lang>` 与标签页标题对得上；② 外观弹层的 8 个品牌 × 明 / 暗共 16 种组合各查 4 个代表页面：mchuan / google / acme / microsoft / vonnex 五个品牌 0 处不达标，ldx2 / apple / manyun 三个品牌主色偏亮、品牌预设自带的「主色上的白字」不到 4.5:1，巡检里单列不计入；③ 15 个弹窗 / 抽屉打开时同样查一遍并要求浮层有名称；④ 桌面与手机各做一轮 Tab 走查（第一站是「跳到正文」，每个落点都有看得见的焦点标记）；⑤ 纯键盘走通聊天页（会话列表 ↑ / ↓、气泡 ↑ / ↓、← / → 到头像、回车 / Esc 与焦点归位）、分段控件方向键，以及概览入库趋势图（焦点落到图上即选中今天并看得见焦点标记；← 走到前一天，高亮、明细与读屏播报都跟着换；Home / End 跳两头；分段控件 → 切到表格视图，14 行、第一行是今天）；⑥ 纯键盘新建一个消费者并经接口删除。对比度是逐处量的（半透明底色逐层叠加），不是抽样：默认品牌 8 个页面共 724 处文字，修正前浅色下 47 种不到 AA、深色下 13 种。为此修掉的老问题：EP 主色因选择器特异度一直停在 `#409eff`（文字钮、侧栏当前项不跟品牌走）；`FcButton` 的 `color="danger"` 不生效（删除 / 作废 / 取消按钮跟普通文字钮一个颜色）；`FcSegmented` 的单选组不认方向键；分页「跳页」输入框没有焦点标记；消息页只能靠点整行打开会话；英文界面里品牌描述是中文。⑦ axe-core 4.14.1 独立审计（业界通用的自动规则集：WCAG 2.0–2.2 的 A / AA + best-practice）：登录页 + 8 个页面 × 明 / 暗 + 8 个手机页 + 5 个浮层共 30 个状态，违例节点 0 个；第一次跑是 292 个 / 9 条规则，都是前面那套自写巡检的盲区，已逐条修掉——`FcTag` 的 `role="tag"` 不是合法的 ARIA 角色（critical，254 个节点），而且每个标签都带 `tabindex="0"`，表格里一列状态标签成了一串多余的焦点停靠点；手机上 `FcPopover` 的触发器在真按钮外面又套了一层 `role="button"`（serious，嵌套的交互控件）；`FcInput` / `FcSelect` 的 `aria-label` 同时落在外层没有角色的 `div` 上（读屏软件不认）；Element Plus 把弹窗 / 抽屉的标题栏写成 `<header>`，弹窗一开文档里就有了两个「页眉」地标；登录页没有 `main` / `h1`，聊天页没有 `h1`、两个 `<aside>` 没有名称；外观弹层的小节标题从 h1 跳到 h4、内容不在任何地标里。axe 判成「需人工复核」的只剩四类且都复核过：对比度（axe 算不了 `color-mix` 与叠起来的半透明底色，由 ①–③ 逐处量）、表格表头与数据格的关联（EP 表格的结构）、头像按钮的可见文字、手机上横向滚动的表格区域。axe-core 不进项目依赖（前端技术栈之外的库要走审核）：`AXE_PATH` 指到 `axe.min.js` 或 `node_modules` 里有 axe-core 时才跑这 2 项 |
| 性能预算（§6.1） | `node scripts/msg_smoke.mjs --perf`（本机回环、长连接、预热后；每个样本断言回执 `code=0`）：HTTP 单条 P50 7.4–8.1 / P99 10.5–13.7 ms（200 个样本），WebSocket 单条 P50 3.6–4.2 / P99 5.6–9.0 ms（100 个样本——额度每分钟 120 次，只能量这么多，§12.1 #29），100 条批次 P50 146–151 / P99 189–290 ms（30 个样本）；推送 / 拉取 / WebSocket 这条路径的代码前后没动过，一共量了五轮，这里是五轮的区间——最终 jar 上那一轮是 HTTP 7.4 / 11.9、WebSocket 3.6 / 6.2、100 条一批 146.3 / 206.5 ms（P50 / P99），对照预算 P99 ≤ 100 ms 与 ≤ 1 s。样本量这么少，P99 其实就是最慢的那一个，只当量级看；本机参考值，不是容量结论 |
| 全量测试 | 56 个测试类 722 条，0 失败 / 0 错误 / 0 跳过（其中 `msg` 包 257 条）；`chat.list` 会话行与消息聚合的合并规则（§12.1 #26）在 `QueryChatsSummaryIntegrationTest` 里对真库验证。管理台探针在拆除后的最终 jar 上原样重跑，各项条数不变（smoke 20 / smoke-events 25 / smoke-perf 26 / component 37 / msg-check 51 / ui-check 85 / a11y 126 / responsive 158 / layout 37 / reconnect 12 / msg-limit 55，见 README） |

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
