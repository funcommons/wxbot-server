# wechat-sync-server

微信 Windows 客户端本地库 → 自建服务端的**只读同步服务端**（framework4j 1.10.0 + Spring Boot 3.5.16 + MyBatis Plus 3.5.15 + PostgreSQL）。
契约权威：`docs/MESSAGE_API_DESIGN.md`（对外接口：推送 / 拉取 / WebSocket）/`../DB_DESIGN.md`+`../schema.sql`（库）/`../SYNCH_PLAN.md`（同步流程）；`../API_DESIGN.md` 里的 REST 同步接口已于 2026-12-03 拆除，只作历史对照。本文件只讲怎么跑起来。

## 0. 前置

| 依赖 | 地址 | 说明 |
|---|---|---|
| Java 17 | `C:\Program Files\Java\jdk-17.0.19+10` | Temurin，bash 里要显式 `JAVA_HOME` |
| Maven | `/c/workspace/tools/apache-maven-3.9.9/bin/mvn` | framework4j-all 1.10.0 已本地 install（`fun.commons`），不走 JitPack |
| PostgreSQL | `127.0.0.1:5433` 库 `wechat` 用户 `postgres`/`wxuw` | docker `wxuw-pg` |
| Redis | `127.0.0.1:6379` 无密码 | docker `wxuw-redis`（会话/幂等/限流/雪花 worker 都靠它） |

建库（v4 schema，13 张 `wx_` 业务表 + framework4j 基础设施表）：

```bash
docker exec -i wxuw-pg psql -U postgres -d wechat -v ON_ERROR_STOP=1 -f - < ../schema.sql
docker exec -i wxuw-pg psql -U postgres -d wechat -v ON_ERROR_STOP=1 \
  -f - < src/main/resources/db/framework4j-infra.sql
```

## 1. 构建与运行

```bash
cd /c/workspace/wechat-sync/server
export JAVA_HOME="C:\Program Files\Java\jdk-17.0.19+10"
MVN=/c/workspace/tools/apache-maven-3.9.9/bin/mvn

$MVN -DskipTests package                 # 产物 target/wechat-sync-server-0.1.0-SNAPSHOT.jar
java -jar target/wechat-sync-server-0.1.0-SNAPSHOT.jar
java -jar target/wechat-sync-server-0.1.0-SNAPSHOT.jar --spring.profiles.active=prod   # 生产 profile
$MVN test                                # 全量测试（需 PG 5433 + Redis 6379 在线）
$MVN -DskipTests compile                 # 只编译自检
```

缺省端口 `8080`；blob 字节落 `./data/blobs`（已进 `.gitignore`）。

## 2. 首次启动三步（bootstrap）

1. **启动时注入 seed，取 admin 令牌**：`WXUW_BOOTSTRAP_SEED=<任意长串> java -jar …`。
   仅当 `wx_account` 为空时生效：注册 dev 账号 `wxid_bootstrap_dev_0000` 并把 admin 令牌对打印到日志
   （搜 `[Bootstrap] admin access_token 完整值`）。seed 留空 = 开关关闭；**生产严禁设置**。
   日常不必走这一步：管理台的固定令牌（`WXUW_ADMIN_UI_TOKEN`）本身就是管理员凭据，可以直接发管理类消息，
   页面上的「Token 管理」做的也是同一件事。
2. **注册真实账号 + 签发 client 令牌**（admin TTL 2h）：经 `POST /v1/push` 发 `account.create`、`token.issue`
   （§4 的 curl 示例）。
3. **客户端拿 client 令牌做同步**（TTL 缺省 90d，`ttl_seconds` 可调 60s~1 年）。

## 3. 配置键速查（`src/main/resources/application.yml`）

| 键 | 缺省 | 说明 |
|---|---|---|
| `wx-sync.bootstrap-token-seed` | `${WXUW_BOOTSTRAP_SEED:}` | 空串禁用 bootstrap |
| `wx-sync.blob-root` | `${WXUW_BLOB_ROOT:./data/blobs}` | 内容寻址两级分桶 `<aa>/<bb>/<sha256>` |
| `wx-sync.blob-max-bytes` | `536870912` | 单文件 512MB 上限（超限 10505） |
| `spring.datasource.*` | PG `127.0.0.1:5433/wechat` | 生产请改 env 注入口令 |
| `framework4j.access-token.secret-key` | `${WXUW_TOKEN_SECRET:…}` | 生产必须注入 env（≥32 字符） |
| `framework4j.access-token.hash-salt` | 固定 32hex | 会话 Redis key 加盐，生产建议 env 化 |
| `framework4j.access-token.policies` | client 90d / admin 2h | `key:[account]` / `key:[uid]`；会话闲置 1800 秒滑动续期 |
| `framework4j.redis.datasources.default` | `127.0.0.1:6379` | 名为 `default`，各模块 `redis-name` 都指向它 |
| `framework4j.idempotency.enabled` | `false` | 框架的 `Idempotency-Key` 模块在本服务**停用**：它只服务过已拆除的 JSON 上报族；消息化接口的幂等靠信封里的 `mid`（回执保留 48h） |
| `framework4j.rate-limit.default-limit` | `120` | 框架按 URL 的缺省档（每 IP/分钟），现在只管 blob GET、管理台与 Actuator |
| `framework4j.rate-limit.whitelist-paths` | `/v1/push`、`/v1/pull`、`/v1/ws` | 这三个入口不走按 URL 的缺省档（按消息类型 / 流逐条限流，§5） |
| `framework4j.rate-limit.whitelist-ips` | `127.0.0.1`/`::1` | **prod profile 置空**才真正计数 |
| `wx-sync.msg.*` | 见 yml 注释 | 消息化接口：批量 / 体积上限、幂等回执保留、长轮询与 WebSocket 会话参数、事件保留期 |
| `management.endpoints.web.exposure.include` | `health,metrics` | 运维端点只开这两项，且都要求管理员令牌（匿名 401） |

## 4. 五个 curl 示例（全走 `/v1/push`，blob 上传除外）

信封 `{v, mid, type, ts, data}`：`mid` 是幂等键，每次**新的**调用换一个新的；原样重发取回第一次的回执。

```bash
H='-H Content-Type:application/json'
PUSH=http://127.0.0.1:8080/v1/push

# ① 注册账号（admin）
curl -s $H -H "Authorization: Bearer $ADMIN_TOKEN" $PUSH -d '{
  "messages":[{"v":1,"mid":"demo-0001","type":"account.create","ts":"1795586400000",
               "data":{"account":"wxid_c00pwixax7xv22_8316"}}]}'

# ② 签发 client 令牌（admin；ttl_seconds 可省，缺省 7776000 = 90 天；明文只在这次回执里出现。
#    签发会顶掉该账号既有的令牌）
curl -s $H -H "Authorization: Bearer $ADMIN_TOKEN" $PUSH -d '{
  "messages":[{"v":1,"mid":"demo-0002","type":"token.issue","ts":"1795586400000",
               "data":{"account":"wxid_c00pwixax7xv22_8316","ttl_seconds":7776000}}]}'

# ③ 消息批上报（client）：整批无一条合法 → 10100；部分失败 → 10700（data 与 error 并存）
curl -s $H -H "Authorization: Bearer $CLIENT_TOKEN" $PUSH -d '{
  "messages":[{"v":1,"mid":"demo-0003","type":"message.report","ts":"1795586400000",
    "data":{"account":"wxid_c00pwixax7xv22_8316","chats":[{"chat_username":"wxid_x","messages":[{
      "local_id":1001,"shard":"msg/0.db","content_sha256":"<64hex>","create_time_raw":1730000000,
      "server_id":"1234567890","body":"hi"}]}]}}]}'

# ④ 附件字节上传（client；内容寻址，重复 PUT 幂等返回 exists）——唯一保留下来的 REST 写入口
curl -s -X PUT -H "Authorization: Bearer $CLIENT_TOKEN" \
  --data-binary @./file.bin http://127.0.0.1:8080/v1/blobs/<64hex-sha256>

# ⑤ 运维观测（admin）：账号活性 + fb 未合并/疑似重复计数 + 最近 10 批
curl -s $H -H "Authorization: Bearer $ADMIN_TOKEN" $PUSH -d '{
  "messages":[{"v":1,"mid":"demo-0005","type":"status.get","ts":"1795586400000"}]}'
```

`account.get` / `account.list` / `status.get` 里的 `last_sync_at` 是「最近一次有消息落库的时间」，取自游标镜像
`wx_sync_cursor`；只发心跳、只报关系不会推进它（活性看 `last_seen_at`）。

## 5. 幂等与限流

- **幂等靠信封里的 `mid`**：同一 `(主体, mid)` 同载荷再发一次，取回第一次的回执（保留 48 小时）；换了载荷回 `10501`。
  **命令**存回执——只此一次的凭据（令牌对、注册码、`poll_token`）因此可以在响应丢失后取回；**查询**与心跳 / 汇报类
  不存（重试天然安全，也不占 Redis）。`PUT /v1/blobs/{sha256}` 天然幂等（内容寻址 + append-only）。
  框架的 `Idempotency-Key` 模块已停用（`framework4j.idempotency.enabled: false`）。
- **限流**（API_DESIGN §9，维度为**客户端 IP**——框架 1.10.0 的 `user` scope 只认 `X-User-Id` 头，
  「每账号」不可用；WebSocket 上按会话主体计数）：

  | 入口 | 配额 | 实现 |
  |---|---|---|
  | `/v1/push` 的 `message.report` | 30/min | `msg/MessageRateLimiter`：按消息类型逐条裁决 |
  | `/v1/push` 的 `relation.report` | 6/min | 同上 |
  | `/v1/push` 的 `blob.put` | 60/min | 同上 |
  | `/v1/push` 的 `auth.register` | 6/min/IP（匿名） | 同上 |
  | `POST /v1/pull` 的 `delivery` 流 | 600/min | 同上（按流）；`task` / `event` 流 120/min |
  | 其余消息类型 | 120/min | 同上 |
  | `PUT /v1/blobs/{sha256}` | 60/min（所有 sha256 共用一只桶） | `config/RateLimitQuotaConfig` |
  | `GET /v1/blobs/{sha256}`、`/admin/**`、`/actuator/**` | 120/min | 框架缺省档 `default-limit` |

  推送被限流：HTTP 仍是 200，被限流的那一条回执 `code=10500`，同批其余照常；拉取被限流：HTTP 429 + 信封 `10500`。
  两者都带 `Retry-After` / `X-RateLimit-*`。回环地址在白名单里，本机调用不计数。

## 6. 订阅域（T10，契约权威见 `../SUBSCRIPTION_DESIGN.md`）

条件订阅 + 双投递形式（WEBHOOK / POLL）的服务端实现，`subscription/` 包（schema v6 四表：
`wx_consumer` / `wx_subscription` / `wx_subscription_delivery` / `wx_sub_delivery_cursor`）。
原 REST 端点已拆除，对应的消息类型（都经 `/v1/push`，POLL 拉取经 `/v1/pull`）：

| 类型 | 角色 | 说明 |
|---|---|---|
| `consumer.create` | admin | 建消费者；`poll_token` / `webhook_secret` **明文只此一次**（库存只有 sha256） |
| `consumer.list` / `consumer.delete` | admin | 列表 / 软删（软删即停止鉴权通过） |
| `subscription.create` | admin | 建订阅；**身份 = (consumer_id, filter_hash)**——同 consumer 同条件重复建返回既有行（`already_exists`）；filter 不可变（改条件须删旧建新） |
| `subscription.get` / `.update` / `.delete` / `.list` | admin | 详情 / 改参数（不含 filter）/ 软删 / 列表（可按消费者筛） |
| `delivery.list` | admin | 投递列表（PENDING/DISPATCHED/DELIVERED/DEAD，状态闭集） |
| `delivery.requeue_dead` | admin | 死信重排（DLQ 救济） |
| `delivery.redeliver` | admin | 误投重投（仅 DELIVERED） |
| `POST /v1/pull`，`stream=delivery` | consumer | 拉取（Bearer = 该消费者的 `poll_token`）：按消费者下发，每条投递有自己的 `lease_id`（SQS 式可见性租约），可长轮询 |
| `delivery.report` | consumer | 逐条 ack / nack（`outcome`）；每条回执各有自己的码（10606 租约失效、10605 投递行不存在），订阅归属由服务端反查 |

- **触发**：ingest 同事务钩子（只对**新插入**的消息）+ 60s 兜底补扫（10 分钟窗）→ 两道闸门
  （`wx_message.dedup_key` 唯一 + `uk(subscription_id, message_id)`）→ 同一消息对同一订阅只投一次。
- **WEBHOOK**：HMAC-SHA256 签名（`X-WxSync-Signature: sha256=<hex>`，key = `sha256hex(secret)`，
  数据 = `<ts>.<payloadJson 原始字节>`）+ 三件头；2xx 即成功。**SSRF 防护**：协议仅 http/https、
  端口仅 80/443、私网/环回/链路本地 IP 字面量与解析后逐 IP 复检均拒绝（详见设计 §5.4）。
- **运维**：调度五轮（派发 200ms / 租约回收 30s / 补扫 60s / 快照刷新 30s / 终态清理 60s）。验收脚本
  `scripts/t10_acceptance.py`、`scripts/t10_webhook_proof.py`、`scripts/t10_deploy_accept.sh` 都走消息化接口；
  其中真机 WEBHOOK 那一段要打到公网回声端点，跑之前看清楚脚本头部说明。本机不连外网时用
  `t10_acceptance.py --skip-webhook --prefix msge2e_t10_`：跳过 WEBHOOK 两步（记 SKIP，不算通过），
  数据带探针前缀、可以按前缀清掉。

## 7. 消息化接口（推送 / 拉取 / WebSocket，设计见 `docs/MESSAGE_API_DESIGN.md`）

对外的同步接口只有这一套：三种调用方式共用同一套消息体（信封 `v / mid / type / ts / data`，
回执 `reply_to / code / message / error / trace_id`）。**旧 REST 同步接口已于 2026-12-03 拆除**——
前提是 wxbot-helper 迁到本接口并与服务端联调通过（见下文「与 wxbot-helper 的同步验收」）；50 个端点连同
`Deprecation` / `Link` / `Sunset` 响应头一起下线，原路由一律 404。各类型的回执形状与错误码拆除前后逐项相同
（`MessageAdminContractTest` 对着拆除前录下的基线比对）。Swagger UI（springdoc）一并下线：对外只有下面三个
入口与 blob 字节通道，没有可以逐个端点列出来的 REST 映射，契约以设计文档为准。

| 入口 | 用途 |
|---|---|
| `POST /v1/push` | 推送一批请求消息（1–100 条），返回等长同序的回执。查询也走它——回执随推送返回，不用再取一次 |
| `POST /v1/pull` | 按流取件：`task`（client 认领任务）/ `delivery`（consumer 取投递）/ `event`（管理台实时事件） |
| `GET /v1/ws` | 同一套消息体的 WebSocket 绑定（子协议 `wxsync.v1`）：请求帧与 `pull` 帧，首帧 `session.open` 鉴权 |

鉴权靠 `Authorization: Bearer <令牌>`（管理台固定串同样可用；WebSocket 把令牌放在 `session.open` 的
`data.token`，不进 URL）。幂等与限流见 §5。

```bash
H='-H Content-Type:application/json'
# ① 一次推送里混排查询与命令（admin）：3 条进、3 条回执出，HTTP 只往返一次
curl -s $H -H "Authorization: Bearer $ADMIN_TOKEN" http://127.0.0.1:8080/v1/push -d '{
  "messages": [
    {"v":1,"mid":"c-00000001","type":"status.get","ts":"1795586400000"},
    {"v":1,"mid":"c-00000002","type":"task.list","ts":"1795586400000",
     "data":{"status":"PENDING","page":1,"page_size":20}},
    {"v":1,"mid":"c-00000003","type":"task.cancel","ts":"1795586400000","data":{"task_id":"12"}}
  ]}'

# ② 认领任务（client；有货立即返回，没货最多等 5 秒）
curl -s $H -H "Authorization: Bearer $CLIENT_TOKEN" http://127.0.0.1:8080/v1/pull \
  -d '{"stream":"task","limit":1,"wait_ms":5000}'

# ③ 取投递（consumer；Bearer = 该消费者的 poll_token）
curl -s $H -H "Authorization: Bearer $POLL_TOKEN" http://127.0.0.1:8080/v1/pull \
  -d '{"stream":"delivery","limit":10,"wait_ms":20000}'

# ④ 运行指标（admin；/actuator 只暴露 health 与 metrics，且都要求管理员令牌）
curl -s -H "Authorization: Bearer $ADMIN_TOKEN" \
  'http://127.0.0.1:8080/actuator/metrics/wxsync.msg.push?tag=type:task.create&tag=code:0'
```

- **类型**：49 个请求类型——9 个上报 / 任务汇报类（client / consumer / 匿名）+ 40 个管理查询类（admin），
  另有 5 种下发与 `pull` / `session.open` 两个通道级类型。`task.list` / `task_run.list` 回执里的 `payload` /
  `result` 是 JSON 对象（原接口里是双重编码的字符串）；查询参数一律 snake_case。
- **筛选**：`contact.list` 有可选的 `keyword`（按 用户名 / 别名 / 昵称 / 备注 模糊匹配，不分大小写，用户输入里的
  `%` `_` 当字面量）与 `usernames`（最多 200 个，按用户名批量精确匹配，每个用户名至多回一行）——管理台聊天页
  靠它把一页会话的显示名一次解析完。`chat.list` 给会话行自己没带账号的（聚合兜底 + 「全部账号」）推断
  `account`：最新一条消息只来自一个账号才填——管理台发消息得以某个账号的身份发，推不出来时让人先选账号。
  `chat.list` 是**在册会话行与「有消息但没有会话行」的会话合成的一张表**：不上报会话层的账号（C++ 版
  wxbot-helper）的会话与上报了的同列，会话行没刷新时新到的消息照样把它顶上去。`statistic.daily` 是近 N 天
  每天的入库量（按调用方给的时区切天），作概览页入库趋势图的数据源。
- **限流**：按消息类型 / 流逐条裁决（见 §5）。WebSocket 上按主体计数：管理台的固定令牌是一个主体，所有管理员的
  全部标签页合起来共用每类每分钟的额度，也共用并发会话名额（缺省 16 条，`wx-sync.msg.ws.max-sessions-per-subject`；
  超出的标签页退回 HTTP，功能照常、只是没有实时刷新）。
- **访问日志**：服务端不记成功请求的访问日志，但请求没匹配上入口（404）时框架会记一行 WARN
  `[资源不存在] <方法> <路径>`（带 trace id，不含查询串；路径不带开头的斜杠，如 `[资源不存在] GET v1/accounts`）。
  拆掉旧接口之后还有没有程序在打旧地址，就从这行看：搜 `[资源不存在]`，出现 `v1/accounts`、`v1/reports/…`
  这样的旧路径，说明还有调用方没迁。这行只有路径没有来源 IP，要查是谁打的得看前面的反向代理访问日志。
- **升级**：事件流新增一张表。已有库先执行一次（幂等）
  `psql -U postgres -d wechat -f src/main/resources/db/upgrade/v7__wx_event_log.sql`，再启动新版本。
  v8 删掉没人读的 `wx_account.last_sync_at`（`db/upgrade/v8__drop_wx_account_last_sync_at.sql`，幂等）：
  可选——代码不引用这一列，不执行也能跑。

### 与 wxbot-helper 的同步验收（`scripts/helper_sync_check.py`）

真实 helper 二进制 × 本服务端，只用标准库，服务端要已启动（缺省 `http://127.0.0.1:8080`，管理台令牌取
`WXUW_ADMIN_UI_TOKEN`）。2026-12-03 在最终 jar 上：**PASS=70 FAIL=0 SKIP=0**（A 25 / B 14 / C 31）。有两段断言不是每次都走到：令牌闲置满 30 分钟的那一轮会多走 2 项「过期自愈」，真实账号那一轮有新消息时会多验「`last_sync_at` 跟着刷新」「新增行数 = `n_inserted`」。

```bash
python scripts/helper_sync_check.py                 # A + B + C 全跑
python scripts/helper_sync_check.py --skip-live     # 跳过 A：不动本机 helper 的配置
python scripts/helper_sync_check.py --helper C:/codes/fun.commons/wxbot-helper/dist/wxbot-helper.exe --base http://127.0.0.1:8080
```

- **A 实账上报链路**（25 项；令牌闲置过期的那一轮 27 项）：用本机 GUI helper 自己的配置（`%LOCALAPPDATA%\wxbot-helper\sync.json`）跑
  `-sync -once -task-mode off`（只读微信库、不认领任务），核对回执与批次计数、新增行数 = `n_inserted`、
  游标镜像（helper 的 `sync_state.db` ↔ `wx_sync_cursor`）、重试队列为空、各类型无失败、原样重跑幂等；
  `last_seen_at` 每轮刷新，`last_sync_at` 有消息落库才推进（只发心跳 / 关系的那一轮不动），并且
  `account.get` / `account.list` / `status.get` 三处都与游标镜像的 `max(last_sync_at)` 相同。令牌闲置过期时
  helper 自己经 `auth.refresh` 换新令牌并回写 `sync.json`（副作用：本机这份配置里的令牌会被换掉）。
  GUI helper 正在同步、或配置指向别的服务端时整段跳过。
- **B 任务链路**（14 项）：起一个隔离的 helper 实例（独立的 `LOCALAPPDATA`，一次性账号 `wxid_msge2e_*`），
  PROBE 任务从认领、执行到汇报成功走完，本客户端不支持的 check 以带 error 的结果完结；不动本机 GUI helper 的配置与状态库。
- **C 协议级**（31 项）：派发信封、类型过滤、续租、租约失效 10603、可重试失败回 PENDING、不可重试入死信、
  SEND_MESSAGE 的载荷校验、`auth.refresh` 轮换与重用检测。
- **没有覆盖的**：不经真实 helper 发 SEND_MESSAGE（它会真的在微信里输入发送）；不经 helper 上传 blob；
  `task.renew` 的真实触发（helper 只在 SEND_MESSAGE 提交前才续租，实际跑不到，C 段按协议验证）。
  测试行用完即删（按前缀）。

冒烟（只用 Node 标准库，缺省只读不落数据；`--with-events` 另验事件流把挂起的拉取唤醒）：

```bash
node scripts/msg_smoke.mjs http://127.0.0.1:8080                 # HTTP 推送 → WebSocket → 拉取 + contact.list 批量匹配 + statistic.daily，20 项断言（只读）
node scripts/msg_smoke.mjs http://127.0.0.1:8080 --with-events   # 另验事件流把挂起的拉取唤醒，共 25 项
node scripts/msg_smoke.mjs http://127.0.0.1:8080 --perf          # 本机延迟参考（长连接、预热后），26 项断言；WebSocket 那一段开量前先等满一分钟，让前面刚跑完的探针占掉的限流额度过去，对照设计 §6.1 的预算；放在其它探针之后跑（见下）
```

`scripts/` 下的 Python 脚本（`msg_api.py` 共用客户端、`admin_token.py`、`auto_reply_demo.py`、`t10_acceptance.py` 等）
另有自检 `python scripts/script_smoke.py`（45 项，约 3 分钟）：每个脚本、每条分支对着本机服务端真的跑一遍，
只用一次性前缀的数据，不碰真实账号、不往外网发请求。其中 `t10_acceptance.py` 以 `--skip-webhook` 跑
（WEBHOOK 两步要公网回声端点，不在自检里），`t10_webhook_proof.py` 只验它用到的那几种调用，
「access 失效 → refresh 轮换成功」用桩传输（动态 admin 令牌对拿不到一次性的）。

测试锚点：`src/test/java/…/msg/` 共 257 条——40 个管理类类型对着基线文件逐字段比对（回执形状 + 错误矩阵，
`MessageAdminContractTest`）、推送 / 拉取 / WebSocket / 事件流集成测试、运行指标、拆除前的 51 条路由逐条 404；
全量套件 56 个类 722 条。管理台侧另有
`admin-ui/scripts/msg-check.mjs`（51 项端到端断言；加 `--with-limit` 再验真被限流后的恢复，55 项、约多 70 秒）与
`ui-check.mjs`（85 项：每个写流程从界面上走一遍，见下文）。
冒烟脚本的 `--with-events` 与管理台探针会在库里留下带专用前缀的测试数据（`msge2e_` / `msgsmoke` / `ui-code-`），
要清用 `admin-ui/scripts/msg-check-cleanup.sql`（只按这些前缀删，不碰真实数据）：

```bash
docker exec -i wxuw-pg psql -U postgres -d wechat < admin-ui/scripts/msg-check-cleanup.sql   # -i 不能省
```

## 8. 代码地图

`account/` 注册·令牌 · `auth/` 账号绑定校验 · `relation/` `message/` `blob/` `heartbeat/` 上报族 ·
`query/` 查询 · `status/` 运维观测 · `subscription/` 订阅域（消费者/订阅/投递/派发器/调度）·
`msg/` 消息化接口（推送网关 / 三条拉取流 / WebSocket 绑定 / 事件发件箱 / 运行指标；`msg/handler/` 里是按领域
分的 8 个处理器，把每种消息类型接到上面的 Service）·
`common/` 错误码与分页 · `config/` 框架接线（MP 分页 / bootstrap / 推送的 gzip 解压 / blob PUT 的限流档）。
带 `@RestController` 的类只剩三个：`msg/MessageController`（push、pull）、`blob/BlobController`（字节通道）、
`config/AdminUiRootController`（管理台入口）。
实体↔列名以 `../schema.sql` 为权威；响应一律 HTTP 200 信封（限流与 blob 字节流除外）。

---

## admin 管理台（admin-ui）

Vue 3 + TypeScript + Vite + Element Plus + **Fc SDK 组件库**（`admin-ui/src/components/sdk/`，
颜色/圆角/阴影全走 token，业务 0 行颜色 CSS）。History 路由挂 `/admin/` 基座，中英双语一键切换，
mchuan 品牌 + light/dark/orange-black 配色可切换。

| 概览 | 聊天 | 通讯录 |
|---|---|---|
| ![dashboard](docs/screenshots/dashboard.png) | ![chats](docs/screenshots/chats.png) | ![contacts](docs/screenshots/contacts.png) |

| 暗色主题 · 概览 | 暗色主题 · 聊天 |
|---|---|
| ![dark](docs/screenshots/dashboard-dark.png) | ![chats dark](docs/screenshots/chats-dark.png) |

| 英文界面 · 任务管理 | 手机竖屏（390px）· 通讯录 |
|---|---|
| ![tasks en](docs/screenshots/tasks-en.png) | ![mobile contacts](docs/screenshots/mobile-contacts.png) |

| 手机竖屏 · 会话列表 | 手机竖屏 · 会话 |
|---|---|
| ![mobile chats](docs/screenshots/mobile-chats.png) | ![mobile chat](docs/screenshots/mobile-chat.png) |

### 功能

| 页面 | 能力 |
|---|---|
| 概览 | 账号/消费者/订阅/会话/任务/联系人计数；**入库趋势图**（近 14 天每天的新增与重复合并条数，按浏览器所在时区切天；悬停或键盘方向键逐日读明细，可切成表格视图）；最近摄入批次，消息去重总览；9 个查询 1 次请求，数据变化自动刷新（显示「n 秒前更新」），刷新在原位进行、不闪骨架屏；取不到数时原地说明原因并可重试，不拿 0 和空表充数 |
| 聊天 | 仿微信客户端布局：会话列表（搜索/群聊单聊筛选/账号筛选/最近一条摘要）+ 气泡消息流（时间分隔、群昵称、图片/语音/表情/引用/文件/链接卡片、游标向上翻页）、回到底部、SEND_MESSAGE 任务发送（经 wxbot-helper OCR 执行；**以会话自己的归属账号发**——筛选停在「全部账号」也不会发错账号，推不出账号时提示先选）；**新消息实时追加气泡**，会话摘要与排序同步变化，发送任务的状态回显实时更新；会话与群成员的显示名 / 头像按通讯录
一次批量解析（整页一条请求），碰上限流时先显示 wxid、稍后自动补齐 |
| 订阅管理 | 列表（按消费者筛、分页——两项筛选现在真正生效；「消费者」列显示名字，认不出的回退显示完整 ID）、新建（POLL/WEBHOOK + filter JSON，非法 JSON 当场提示）、启停、删除、投递明细（状态筛/重投/死信重排，开着的抽屉随状态变化自动刷新） |
| 消费者管理 | 列表（「启用 POLL / WEBHOOK」两列如实显示）、新建（明文 poll_token/webhook_secret 仅此一次展示）、删除 |
| Token 管理 | 账号列表（即时搜索）、注册账号（可选 wxid）、签发令牌对（show-once、一键复制）、删除账号；注册码签发 / 列表（状态：有效 / 已使用 / 已过期 / 已作废）/ 作废 |
| 任务管理 | 状态筛选、搜索、执行历史（task-runs 回执）、DEAD 重置、取消；任务状态变化自动刷新（列表与开着的执行历史） |
| 消息浏览 | **全文搜索**（`message.search`：按内容模糊匹配、游标分页，点结果里的会话 ID 直接看该会话）；会话列表（在册会话 + 只有消息的会话，合成一张表）→ 游标分页消息流；会话列表与开着的抽屉随新消息自动刷新 |
| 通讯录 | 联系人（头像/微信号/昵称/备注；**搜索走服务端**——用户名 / 别名 / 昵称 / 备注，全通讯录范围，输入即查）+ 群与成员（群成员抽屉显示昵称与群主标记） |

**危险操作先确认**：删除账号 / 消费者 / 订阅、作废注册码、取消 / 重置任务、重投 / 死信重排，都先弹一个全站共用的
确认框（写明对象与后果）；点「取消」什么都不发生。

**响应式**：< 768px（手机）侧栏收进抽屉（顶栏菜单钮打开），聊天页变成「会话列表 ↔ 会话」单栏（带返回钮）；
768–1023px（平板竖屏）侧栏默认收成图标栏，顶栏的折叠钮可展开；弹窗 / 抽屉不宽于视口，弹窗里的表单在手机上
把标签放到字段上方，分页条与分段控件放不下时换行 / 横向滑动。触控设备上（手机 / 平板，按 `pointer: coarse` 判定，
不看屏宽）每个可点控件的热区都不小于 44×44（Fc SDK 规范 §2.1）。

**中英双语**：顶栏（登录页在卡片右上角）一键切换，即时生效并记进 localStorage；Element Plus 自带的文案（分页的总数 /
跳转、下拉的空态）跟着界面语言走。英文包有静态巡检：没有漏翻的条目，插值占位符两种语言一致。

**无障碍**（`npm run a11y-check` 逐项实测）：纯键盘走得通全站——Tab 第一站是「跳到正文」；聊天页会话列表 ↑ / ↓
换会话（焦点跟着走）、消息区 ↑ / ↓ 在气泡间移动、回车开消息详情、详情里回车开联系人名片、← / → 到发送者头像、
标题回车开会话详情；分段控件认方向键与 Home / End；概览入库趋势图聚焦后 ← / → / Home / End 逐日读数（高亮、明细、读屏播报跟着换）；弹窗 / 抽屉关掉后焦点回到原处；「新建消费者」全程只用键盘走完。
可点控件、输入框、单选组、弹窗抽屉都有可访问名称；每个 Tab 落点都看得见焦点标记；文字对比度全部达到 WCAG AA
（正文 4.5:1、大字 3:1）——默认品牌明 / 暗两种配色下逐页 0 处不达标，google / acme / microsoft / vonnex 四个品牌
同样 0 处；ldx2 / apple / manyun 三个品牌主色偏亮，品牌预设自带的「主色上的白字」不到 4.5:1，巡检里单列、不计入。
`<html lang>` 与标签页标题跟随页面和语言。为此在 SDK 的本地副本上补了几处（代码里都有注释）：`FcSwitch` 透传
属性（原先 `aria-label` 被丢掉）、`FcSegmented` 的方向键（原先有游走 tabindex 却不认方向键，键盘换不了选项）、
`FcPagination` 给「每页条数」下拉补名称、`FcThemeSwitcher` 的手机抽屉标题与品牌描述本地化、acme 品牌暗色配色下
的顶栏底色（原先是白底配浅色字）。对比度那部分主要在令牌层（`admin-ui/src/styles/`）：EP 主色原先因选择器特异度
压不过 `:root`，一直停在 `#409eff`；三 / 四级文字色改为由品牌正文色调出；语义色分「底色档 / 文字档」。

**另用 axe-core 独立审计了一遍**（业界通用的自动规则集：WCAG 2.0–2.2 的 A / AA + best-practice；30 个状态 = 登录页 +
8 个页面 × 明 / 暗 + 8 个手机页 + 5 个浮层），违例节点 0 个。第一次跑是 292 个，全落在自己那套巡检的盲区里，都已修掉：
`FcTag` 写着 ARIA 里不存在的角色 `role="tag"`，而且每个标签都进了 Tab 顺序（表格里一列状态标签就是一串多余的停靠点）
——现在只有绑了 `@click` / 可关闭的标签才是交互控件；手机上 `FcPopover` 的触发器在真按钮外面又套了一个按钮；
`FcInput` / `FcSelect` 的 `aria-label` 同时落在外层没有角色的 `div` 上；Element Plus 把弹窗 / 抽屉的标题栏写成 `<header>`，
等于第二个「页眉」地标（`App.vue` 里统一标成 `presentation`）；登录页没有 `main` / `h1`，聊天页没有 `h1`、两个侧栏
`<aside>` 没有名称、消息区的名称挂在 `div` 上；外观弹层的小节标题从 h1 跳到 h4、内容不在任何地标里。
axe 判成「需人工复核」的只剩四类，都看过：对比度（axe 算不了 `color-mix` 和叠起来的半透明底色，由本项目自己的巡检
逐处量）、表格表头与数据格的关联（EP 表格的结构）、头像按钮的可见文字、手机上横向滚动的表格区域。
axe-core 不是项目依赖：环境变量 `AXE_PATH` 指到 `axe.min.js`（或在 `admin-ui` 下 `npm i --no-save axe-core`）时
`a11y-check` 多跑这 2 项（共 126 项），否则打印一行 `SKIP`（124 项）。

**版式**（`npm run layout-check` 逐项量计算值）：Fc SDK 的组件按 `--space-*` 间距令牌取值，`FcSection` 的内边距
由宿主给，这两样本项目原先都缺——令牌不存在时 `var()` 整条声明失效，所有分区卡片、弹窗与抽屉的头 / 体 / 脚
全是 0 内边距（标题贴着卡片边角、表格顶着边框、分页条最右边的字被切掉）。现在补在
`admin-ui/src/styles/spacing.scss`：令牌按 4px 刻度（sm 8 / md 12 / lg 16 / xl 24 / 2xl 32），分区卡片内边距
桌面 16px、平板与手机 12px，页面骨架（页头卡片 → 分段控件 / 筛选条 / 标签页 → 分区卡片）相邻两块之间 16px、
紧跟分段控件或筛选条的那块 12px（手机 12 / 8）。概览页的六张统计卡不再套在另一张卡片里，手机竖屏排两列；
列表里的 ID 列显示完整 ID（鼠标悬停同样能看到），订阅列表的「消费者」列显示名字而不是截断的 ID。
表格里用来比较大小的数字列（消息数、尝试次数、耗时……）全站靠右对齐、用等宽数字，上下两行的数位对得齐、
刷新时数字变了也不左右跳（`admin-ui/src/styles/tables.scss`）；ID、HTTP 状态码这类标识性的数字照旧靠左。

**入库趋势图**（`admin-ui/src/components/IngestTrend.vue`，数据来自 `statistic.daily`）：纯 CSS 的堆叠柱状图，不引图表库——一根柱是一天，下段新增（品牌主色）、上段重复合并（主色的浅一档，两段之间留 2px 缝），柱宽封顶 24px；纵轴刻度取好读的整数，柱顶只直接标单日最多的那天和今天，其余的数在悬停明细和表格里。两档颜色随品牌与明暗配色走，8 个品牌 × 明 / 暗共 16 种组合逐一过了色阶校验（同一色相、相邻明度差 ≥ 0.06、浅的一档离底色 ≥ 2:1）。整张图是 `role="img"`、带一段摘要作可访问名称；键盘聚焦后 ← / → / Home / End 逐日读数（读屏经 `aria-live` 播报），图表里的每个数在「表格」视图里都有；手机上明细改放在图表下面，不盖住柱子。表格里的时间（最近摄入批次、消息、任务、订阅、令牌，以及聊天页的消息详情）统一显示成浏览器本地时间——原先直接截服务端的 UTC 字符串，比本地早 8 小时，和按本地时间显示的聊天页、按本地时区切天的趋势图对不上（`fmtTime`，`admin-ui/src/composables/index.ts`）。

**取不到数的时候**：概览页的数据是同一次请求取回的。首屏那一次失败，页面上原地写出原因并给出「重试」——不摆六个 0 的统计卡和两张「暂无数据」的表（那是在说「没有数据」，不是「没取到」），不一直转骨架屏，也不另弹一闪而过的提示；之后刷新失败则留着旧数据、提示一句。入库趋势是附加信息：它那一条查询单独失败时其余照常显示，趋势图那一块自己说明。重试期间出错的这一块留在原处（按钮转圈），不闪骨架屏；事件触发的后台刷新成功了，页面也会自己恢复。

### 与服务端怎么说话：只有 push 和 pull

管理台不再直接调各个 REST 端点，全部走消息化接口（`admin-ui/src/api/msg.ts`）——整套接口只有两个函数：

```ts
push(messages: Envelope[]): Promise<Envelope[]>      // 请求：返回与 messages 等长同序的回执
pull(stream, opts): Promise<Envelope[]>              // 取件：返回一条流上的下发消息
```

- 传输自动选择：`/v1/ws` 连着时请求帧走 WebSocket（一次一条、按 `reply_to` 对回执），没连上时走
  `POST /v1/push`——两条路的回执逐字段相同，页面代码不区分。
- 实时：顶栏徽标显示连接状态（实时 / 连接中 / 未连接，点击可重连）。事件流是一条常驻的
  `pull(event)` 长轮询；断线按指数退避重连，带着游标续拉不丢事件；页面用 `useEvents([...类型], 回调)`
  订阅自己关心的事件，卸载即退订。页面被换下时（关闭、刷新、进了往返缓存）主动断开，把服务端的并发会话名额让出来，
  回来再接上。
- 出错时抛 `MessageError`（码、文案、字段级错误原样保留）；登录态被拒时自动带回登录页。

界面上每个写流程都有一条真实浏览器 + 真实服务端的端到端断言（`admin-ui/scripts/`，任一项不通过则 exit 1）：

```bash
npm run component-check   # 不用起服务端；37 项：模板里用到的 Fc 组件都要导入过、i18n 键两种语言都要有、英文包没有漏翻
npm run msg-check         # 需服务端已运行；51 项：只走三个入口、概览 9 查询合并成 1 次推送、入库趋势图（14 天 / 悬停明细 / 表格视图）、
                          #   概览取不到数时的说明与重试（页面里模拟）、实时刷新、聊天页显示名批量解析与被限流后的恢复
                          #   （加 `-- --with-limit`：真把额度打满，共 55 项；放在最后——打满之后 contact.list 的额度要再过近一分钟才恢复）
npm run ui-check          # 需服务端已运行；85 项：注册账号 → 签发令牌（复制回读）→ 注册码 → 消费者 → 订阅 →
                          #   聊天页发送 → 任务取消 / 执行历史 → 通讯录搜索 / 群成员 → 消息全文搜索 → 删除，逐步用接口交叉核对
npm run responsive-check  # 需服务端已运行；158 项：五个视口 × 8 个页面不溢出，触控设备上每个可点控件热区 ≥ 44×44，
                          #   手机 / 平板上打开每个弹窗抽屉，手机侧栏抽屉与聊天单栏，中英双语切换后两种语言各巡一遍
npm run a11y-check       # 需服务端已运行；126 项（没装 axe-core 时 124 项，最后 2 项打 SKIP）：可访问名称 / 键盘可达 /
                         #   文字对比度（WCAG AA；5 种配置 + 8 品牌 × 明暗）、
                         #   弹窗抽屉、Tab 走查与焦点标记、纯键盘走通聊天页与「新建消费者」、纯键盘逐日读入库趋势图、
                         #   axe-core 独立审计（30 个状态违例节点为 0；设 AXE_PATH 或 npm i --no-save axe-core 后才跑）
npm run layout-check      # 需服务端已运行；37 项：聊天页定高布局回归；间距令牌、分区卡片与弹窗的内边距、
                          #   页面骨架的间距、入库趋势图（柱宽、内滚动、日期轴收放、卡片头部的排法），桌面与手机各量一遍；
                          #   表格里的数字列靠右对齐、等宽数字
npm run reconnect-check   # 需服务端已运行；12 项：杀掉服务端再重启，管理台自动重连且断线期间的事件不丢
npm run readme-shots      # 需服务端已运行；重拍上面这几张截图（../docs/screenshots/）
```

### 登录

固定 admin token，写在 `application.yml`：

```yaml
wx-sync:
  admin-ui-token: ${WXUW_ADMIN_UI_TOKEN:wxbot-admin-2026}   # 生产务必改/覆盖
```

登录页粘贴该串即可——服务端过滤器（`AdminUiStaticTokenFilter`）将其透明兑换为真实
admin JWT 并自动续签，前端无刷新动作。缓存的 JWT 失效时（管理台闲置超过滑动窗口，或同一个主体在别处又签了一枚，比如对着同一个 Redis 跑集成测试的 JVM）下一次请求当场重签，不用重启服务端。脚本侧（admin_token.py / auto_reply_demo.py）
持各自真实 JWT，不受影响。

### 构建与部署

```bash
cd admin-ui
npm install
npm run deploy        # = vite build + 拷贝 dist → ../src/main/resources/static/admin/
mvn package && java -jar target/wechat-sync-server-0.1.0-SNAPSHOT.jar
# 打开 http://127.0.0.1:8080/admin/
```

开发调试：`npm run dev`（vite 代理 /v1 → 8080，含 WebSocket 升级；本机访问 http://localhost:5173/admin/）。改动前端只需 `npm run deploy` +
重打 jar（产物已入库，同 wxbot-helper web_assets 先例）。重打 jar 前先停掉运行中的
服务端，并用 `mvn clean package`（否则历代 hash 资源会累积进 `target/classes`）。

这几个探针都依赖 devDependency `puppeteer-core` 与本机 Chrome（路径可用 `CHROME_PATH` 覆盖）。改了前端建议的顺序：
`npm run component-check`（秒级）→ `npm run deploy` + 重打 jar → 起服务端 → `msg-check` / `ui-check` / `responsive-check` / `a11y-check` /
`layout-check` → 最后跑 `reconnect-check`（它会杀掉并重启本机 8080 上的服务端，跑完服务端仍在运行）→ 之后再跑
`msg_smoke.mjs --perf`：它会把 WebSocket 上 `account.list` 每分钟的额度用到接近上限，放在前面会让后面的探针被限流。重拍截图
（`readme-shots`）前先用清库脚本把探针留下的测试数据清掉，否则会话列表里全是测试会话。

> **跑测试前先停掉连同一个库的服务端。** 集成测试（`@SpringBootTest`）直连 `application.yml`
> 里的 PostgreSQL，造的是真实的「PENDING + 到期」行；服务端的调度线程会对全表做认领/物化，
> 与测试抢同一批行，表现为随机的断言失败。测试 JVM 自身的后台调度已由 surefire 关闭
> （`wx-sync.scheduling.enabled=false`，仅注入测试 JVM），但拦不住另一个进程。

### 无人值守登录深链

`/admin/dashboard?token=<固定串>` 自动登录（query 即刻剥离，不留在地址栏）。
