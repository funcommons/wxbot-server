-- =====================================================================
-- wxbot-server：wx_ 业务表建库脚本（v4 全量设计 + v5 任务分发增量 + v6 订阅投递增量 + v7 事件流增量 + v8 删列）
-- =====================================================================
-- 怎么用：全新建库只跑本文件（幂等，可重复执行），再跑同目录的 framework4j-infra.sql 建框架表；
--         已有库只补增量：upgrade/ 下的版本脚本（v7、v8），与本文件末尾的同名块是同一段 DDL。
-- 配套文档与验证脚本（DB_DESIGN / SYNCH_PLAN / API_DESIGN / TASK_DISPATCH / SUBSCRIPTION_DESIGN / DESIGN_reader、
-- verify_*.sql）是设计阶段的产物，不随本仓库发布——下文注释里提到它们时，以本文件的表 / 列注释和
-- docs/MESSAGE_API_DESIGN.md 为准。
--
-- 规范符合性（mc-database-spec 全局铁律）：
--   · 每表必有 id 主键：实体/事务表 bigint（生产写入用雪花 framework4j-id，
--     DDL 以 bigserial 缺省兜底，便于脚本与手工数据）；关系/日志表 bigserial；
--     标签字典表 SERIAL(int4)（intarray 要求）
--   · 所有表必备 created_at（TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP）；
--     实体表另有 updated_at + is_deleted
--   · 禁外键：一致性由应用层保证（ingest 事务 + 管理端删除流程，见 DB_DESIGN §8）
--   · 状态/类型字段 varchar + 大写英文值（API 层收小写、服务端归一化，见 API_DESIGN §2.3）
--   · JSONB 列（attributes）NOT NULL DEFAULT '{}' + GIN 索引
--   · 标签系统 int[] + intarray（wx_label_dict SERIAL + wx_contact.tag_ids INT[]）
--   · varchar 必须指定长度；禁 ENUM；无金额字段
--
-- v4 为全量重设计：v3 及更早版本的库直接重建（设计阶段，无生产数据）。
-- v5 增量（任务分发，TASK_DISPATCH §2 v1.1）：文末独立事务块追加，幂等可重复执行；v4 表零改动。
-- v6 增量（订阅与投递，SUBSCRIPTION_DESIGN §2 v1.1）：文末独立事务块追加，幂等可重复执行；v4/v5 表零改动。
-- v7（事件流）、v8（删列）同理，见文末。上线后的结构变更走 upgrade/ 下的版本脚本，不改上面的历史块。
-- 本文件幂等：可重复执行。

BEGIN;

CREATE EXTENSION IF NOT EXISTS pgcrypto;
CREATE EXTENSION IF NOT EXISTS intarray;      -- 标签系统 int[] 运算符（&& & #）

-- ================================================================= 账号
-- 实体表：同步客户端注册表 + 账号身份（1 客户端 = 1 微信号）
CREATE TABLE IF NOT EXISTS wx_account (
    id             BIGSERIAL PRIMARY KEY,
    account        VARCHAR(64)  NOT NULL,      -- 目录名，如 wxid_example0001_8316
    wxid           VARCHAR(64),                -- 剥掉末尾 4 位后缀
    install_path   VARCHAR(512),
    hostname       VARCHAR(128),               -- 客户端所在机器（心跳上报）
    client_version VARCHAR(32),
    api_key_hash   VARCHAR(64),                -- 静态令牌模式可空；framework4j-accesstoken 模式令牌态在 Redis
    last_seen_at   TIMESTAMPTZ,                -- 最近一次心跳/上报
    is_deleted     SMALLINT     NOT NULL DEFAULT 0,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_account_account
    ON wx_account (account) WHERE (is_deleted = 0);

-- ============================================================ 关系层
-- 联系人（实体表）：好友/公众号/群/系统号统一一张表；source 区分 contact/stranger
CREATE TABLE IF NOT EXISTS wx_contact (
    id              BIGSERIAL PRIMARY KEY,
    account         VARCHAR(64)  NOT NULL,
    username        VARCHAR(64)  NOT NULL,     -- 全局身份 wxid_*/gh_*/xxx@chatroom
    source          VARCHAR(16)  NOT NULL DEFAULT 'CONTACT',   -- CONTACT | STRANGER
    contact_id      BIGINT,                    -- 源侧本地 rowid，仅排障，不可做键
    nick_name       VARCHAR(128),
    remark          VARCHAR(128),
    alias           VARCHAR(64),               -- 微信号，用户可改，不可做键
    local_type      INT,                       -- 0 系统 / 1 好友公众号 / 2 群
    is_in_chat_room BOOLEAN     NOT NULL DEFAULT FALSE,
    delete_flag     INT,
    big_head_url    VARCHAR(1024),
    description     VARCHAR(1024),
    tag_ids         INT[]       NOT NULL DEFAULT '{}',   -- 标签：wx_label_dict.id 集合（intarray）
    attributes      JSONB       NOT NULL DEFAULT '{}'::jsonb,  -- 动态扩展属性（EAV，禁经典三表）
    is_deleted      SMALLINT     NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_contact_acct_username
    ON wx_contact (account, username) WHERE (is_deleted = 0);
CREATE INDEX IF NOT EXISTS idx_wx_contact_username   ON wx_contact (username);
CREATE INDEX IF NOT EXISTS idx_wx_contact_source     ON wx_contact (source);
CREATE INDEX IF NOT EXISTS idx_wx_contact_tag_ids    ON wx_contact USING GIN (tag_ids gin__int_ops);
CREATE INDEX IF NOT EXISTS idx_wx_contact_attributes ON wx_contact USING GIN (attributes);

-- 群（实体表）
CREATE TABLE IF NOT EXISTS wx_group (
    id             BIGSERIAL PRIMARY KEY,
    account        VARCHAR(64)  NOT NULL,
    username       VARCHAR(64)  NOT NULL,      -- 完整 xxx@chatroom
    room_id        BIGINT,                     -- 源侧本地 rowid，仅排障
    owner_username VARCHAR(64),
    display_name   VARCHAR(128),               -- 常为 NULL：群名不在 contact.db 里（C9）
    member_count   INT,
    is_deleted     SMALLINT     NOT NULL DEFAULT 0,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_group_acct_username
    ON wx_group (account, username) WHERE (is_deleted = 0);
CREATE INDEX IF NOT EXISTS idx_wx_group_username ON wx_group (username);

-- 群成员（关系表）：两端都是 username，绝不用本地 rowid
CREATE TABLE IF NOT EXISTS wx_group_member_rel (
    id              BIGSERIAL PRIMARY KEY,
    account         VARCHAR(64) NOT NULL,
    group_username  VARCHAR(64) NOT NULL,
    member_username VARCHAR(64) NOT NULL,
    nick_name       VARCHAR(128),
    remark          VARCHAR(128),
    is_owner        BOOLEAN     NOT NULL DEFAULT FALSE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_group_member_rel_3
    ON wx_group_member_rel (account, group_username, member_username);
CREATE INDEX IF NOT EXISTS idx_wx_group_member_rel_member ON wx_group_member_rel (member_username);
CREATE INDEX IF NOT EXISTS idx_wx_group_member_rel_group  ON wx_group_member_rel (group_username);

-- 标签字典表（配置/字典表）：id 必须 SERIAL(int4)——intarray 不支持 bigint[]
CREATE TABLE IF NOT EXISTS wx_label_dict (
    id           SERIAL       PRIMARY KEY,     -- int4：存入 wx_contact.tag_ids
    account      VARCHAR(64)  NOT NULL,
    tag_value    VARCHAR(64)  NOT NULL,        -- 微信标签名（label_name）
    sort_order   INT,
    source       VARCHAR(16)  NOT NULL DEFAULT 'DB',   -- DB | UI
    member_count INT,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_label_dict_acct_tag
    ON wx_label_dict (account, tag_value);

-- 标签成员提示（关系表）：仅 UI 来源、无法唯一映射到联系人的成员线索；
-- 能唯一映射的成员关系直接落在 wx_contact.tag_ids，不进本表
CREATE TABLE IF NOT EXISTS wx_label_member_hint (
    id              BIGSERIAL PRIMARY KEY,
    account         VARCHAR(64)  NOT NULL,
    dict_id         INT          NOT NULL,     -- wx_label_dict.id
    member_hint     VARCHAR(128) NOT NULL,     -- UI 显示名（重名时无法唯一映射）
    member_username VARCHAR(64),               -- 能反查出来时填，否则 NULL
    is_ambiguous    BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_label_member_hint_3
    ON wx_label_member_hint (account, dict_id, member_hint);
CREATE INDEX IF NOT EXISTS idx_wx_label_member_hint_dict ON wx_label_member_hint (dict_id);

-- ============================================================ 会话
-- 会话（实体表）
CREATE TABLE IF NOT EXISTS wx_conversation (
    id              BIGSERIAL PRIMARY KEY,
    account         VARCHAR(64)  NOT NULL,
    username        VARCHAR(64)  NOT NULL,     -- 私聊 wxid 或群 xxx@chatroom
    is_group        BOOLEAN      NOT NULL,
    display_name    VARCHAR(128),              -- 口径：remark or nick_name or username
    last_message_at TIMESTAMPTZ,
    message_count   BIGINT      NOT NULL DEFAULT 0,
    unread          INT         NOT NULL DEFAULT 0,
    is_deleted      SMALLINT     NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_conversation_acct_username
    ON wx_conversation (account, username) WHERE (is_deleted = 0);
CREATE INDEX IF NOT EXISTS idx_wx_conversation_account ON wx_conversation (account);

-- ============================================================ 消息
-- 消息（事务表）：跨账号全局事实，不带 account 维度
-- 设计要点（违反任何一条，去重就会炸，详见 SYNCH_PLAN §1）：
--   · dedup_key 是唯一权威键；server_id 上不建唯一索引（CHECK 锁格式）
--   · 源侧定位四元组在 wx_message_source_rel，不在本表
CREATE TABLE IF NOT EXISTS wx_message (
    id                BIGSERIAL PRIMARY KEY,   -- 生产写入用雪花
    -- 跨账号去重键：'srv:<server_id>'（首选）或
    -- 'fb:<chat>|<sender>|<ts>|<sha>'（server_id 缺失兜底）
    dedup_key         VARCHAR(255) NOT NULL,
    chat_username     VARCHAR(64)  NOT NULL,
    is_group          BOOLEAN      NOT NULL,
    server_id         BIGINT,                  -- 服务端消息 ID，可能 0；溢出时 NULL
    server_id_raw     VARCHAR(64),             -- 原始字符串（BIGINT 溢出兜底）
    sender_username   VARCHAR(64),             -- 已解析真实 wxid（不用裸 real_sender_id）
    sender_source     VARCHAR(32),             -- SHARD_NAME2ID | BODY_PREFIX | CARD_XML
    type_code         VARCHAR(32),             -- local_type 原值（4.x 复合码，String 防超精度）
    type_name         VARCHAR(64),             -- 中文名（wechatauto MSG_TYPE_NAMES）
    sort_seq          BIGINT,                  -- 实测=create_time*1000（毫秒），仅快路径游标
    create_time       TIMESTAMPTZ,             -- 微信消息时间（排序权威，数据事实）
    create_time_raw   BIGINT,                  -- Unix 秒原值
    body              TEXT,                    -- 已剥群前缀正文
    content_raw       TEXT,                    -- 原始正文（XML 原文等，可截断）
    content_sha256    VARCHAR(64),             -- 归一化正文 sha256（剥前缀后）
    is_revoked        BOOLEAN      NOT NULL DEFAULT FALSE,
    revoked_at        TIMESTAMPTZ,
    suspect_duplicate BOOLEAN      NOT NULL DEFAULT FALSE,  -- 兜底键疑似误合并：标记不删
    seen_accounts     INT          NOT NULL DEFAULT 1,      -- 由 wx_message_source_rel 反算
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,  -- 首次落库
    last_seen_at      TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,  -- 最近被任一客户端见过
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- 不变量：server_id 有效 ⇒ dedup_key 必须是 srv: 形式（键与 ID 同源）。
-- 有了它 fb: 行不可能携带有效 server_id → server_id 无需唯一索引
-- （双唯一键在 fb→srv 补键合并时打架，verify_edgecases §F2 实测）
ALTER TABLE wx_message DROP CONSTRAINT IF EXISTS ck_wx_message_srv_dedup;
ALTER TABLE wx_message ADD CONSTRAINT ck_wx_message_srv_dedup
    CHECK (server_id IS NULL OR server_id = 0
           OR dedup_key = 'srv:' || COALESCE(server_id_raw, server_id::text));
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_message_dedup_key ON wx_message (dedup_key);
CREATE INDEX IF NOT EXISTS idx_wx_message_chat_time
    ON wx_message (chat_username, create_time DESC);
CREATE INDEX IF NOT EXISTS idx_wx_message_body       ON wx_message (content_sha256);
CREATE INDEX IF NOT EXISTS idx_wx_message_sender     ON wx_message (sender_username, create_time DESC);
CREATE INDEX IF NOT EXISTS idx_wx_message_chat_server
    ON wx_message (chat_username, server_id) WHERE server_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_wx_message_server
    ON wx_message (server_id) WHERE server_id IS NOT NULL AND server_id <> 0;

-- 消息来源（关系表）：一条消息 × N 个来源客户端 —— ABC 三人群只留一条消息的关键
CREATE TABLE IF NOT EXISTS wx_message_source_rel (
    id            BIGSERIAL PRIMARY KEY,
    account       VARCHAR(64)  NOT NULL,      -- 上报客户端的账号
    chat_username VARCHAR(64)  NOT NULL,
    shard         VARCHAR(128) NOT NULL,      -- 源库相对路径（local_id 只在分片内唯一，C1）
    local_id      BIGINT       NOT NULL,
    message_id    BIGINT       NOT NULL,      -- wx_message.id（应用层保证存在，规范禁外键）
    seen_at       TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_message_source_rel_4
    ON wx_message_source_rel (account, chat_username, shard, local_id);
CREATE INDEX IF NOT EXISTS idx_wx_message_source_rel_message ON wx_message_source_rel (message_id);
CREATE INDEX IF NOT EXISTS idx_wx_message_source_rel_acct
    ON wx_message_source_rel (account, chat_username);
CREATE INDEX IF NOT EXISTS idx_wx_message_source_rel_msg_acct
    ON wx_message_source_rel (message_id, account);

-- ============================================================ 附件
-- blob（实体表）：内容寻址对象，跨账号共享；字节在服务端文件库，本表只存元数据
CREATE TABLE IF NOT EXISTS wx_blob (
    id           BIGSERIAL PRIMARY KEY,
    sha256       VARCHAR(64)  NOT NULL,       -- 解密/解包后明文的内容哈希
    size         BIGINT       NOT NULL,
    ext          VARCHAR(16),                 -- 探测值（wxgf/jpg/png/silk/mp4…），不轻信源侧
    storage_path VARCHAR(512) NOT NULL,       -- 相对路径 <aa>/<bb>/<sha256>，根目录在部署配置
    is_deleted   SMALLINT     NOT NULL DEFAULT 0,   -- GC 判据见 DB_DESIGN §9（引用计数查询）
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_blob_sha256
    ON wx_blob (sha256) WHERE (is_deleted = 0);

-- 附件（事务表）：元数据先行，blob_sha256 允许后回填
CREATE TABLE IF NOT EXISTS wx_message_attachment (
    id           BIGSERIAL PRIMARY KEY,
    message_id   BIGINT       NOT NULL,       -- wx_message.id（应用层保证）
    kind         VARCHAR(16)  NOT NULL DEFAULT 'UNKNOWN',  -- IMAGE | VOICE | VIDEO | FILE
    tier         VARCHAR(16)  NOT NULL DEFAULT 'UNKNOWN',  -- ORIGINAL | FULL | MID | THUMB | UNKNOWN
    filename     VARCHAR(255),                -- 原文件名（文件消息是明文原名）
    ext          VARCHAR(16),
    size         BIGINT,
    md5          VARCHAR(32),                 -- 微信侧指纹（对图片不是内容哈希！C14）
    sha256       VARCHAR(64)  NOT NULL DEFAULT '',   -- 解密后明文哈希；'' = 尚未取得
    blob_sha256  VARCHAR(64),                 -- wx_blob.sha256（应用层保证）
    local_source VARCHAR(512),                -- 源侧路径（排障）
    status       VARCHAR(32)  NOT NULL DEFAULT 'PENDING', -- PENDING | OK | MID_ONLY |
                                                          -- ONLY_THUMBNAIL | NO_LOCAL_COPY | FAILED
    synced_at    TIMESTAMPTZ,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_message_attachment_4
    ON wx_message_attachment (message_id, kind, tier, sha256);
CREATE INDEX IF NOT EXISTS idx_wx_message_attachment_blob    ON wx_message_attachment (blob_sha256);
CREATE INDEX IF NOT EXISTS idx_wx_message_attachment_md5     ON wx_message_attachment (md5);
CREATE INDEX IF NOT EXISTS idx_wx_message_attachment_message ON wx_message_attachment (message_id);

-- ============================================================ 同步游标
-- 关系/状态表：源侧游标必须带 shard（local_id 跨分片重号）。
-- 权威在客户端本地；本表是客户端随消息批上报的镜像（服务端只读，供 /v1/status 观测）
CREATE TABLE IF NOT EXISTS wx_sync_cursor (
    id             BIGSERIAL PRIMARY KEY,
    account        VARCHAR(64)  NOT NULL,
    chat_username  VARCHAR(64)  NOT NULL,
    shard          VARCHAR(128) NOT NULL DEFAULT '',
    max_local_id   BIGINT       NOT NULL DEFAULT 0,
    max_sort_seq   BIGINT       NOT NULL DEFAULT 0,
    last_sync_at   TIMESTAMPTZ,
    last_full_scan TIMESTAMPTZ,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_sync_cursor_3
    ON wx_sync_cursor (account, chat_username, shard);

-- ============================================================ 日志表
-- 上报批次观测（幂等性不依赖它，仅供 /v1/status 与排障）
CREATE TABLE IF NOT EXISTS wx_ingest_batch_log (
    id          BIGSERIAL PRIMARY KEY,
    account     VARCHAR(64)  NOT NULL,
    batch_ref   VARCHAR(64),                 -- 客户端参考号（可重放）
    started_at  TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    duration_ms INT,
    n_messages  INT,
    n_sources   INT,
    n_inserted  INT,                         -- 新建 wx_message 行数
    n_merged    INT,                         -- fb→srv 补键合并次数
    status      VARCHAR(16)  NOT NULL DEFAULT 'OK',   -- OK | PARTIAL | FAILED
    error       TEXT,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_wx_ingest_batch_log_acct_time
    ON wx_ingest_batch_log (account, started_at DESC);

-- 归并日志：fb 兜底键合并/标记的审计
CREATE TABLE IF NOT EXISTS wx_merge_log (
    id         BIGSERIAL PRIMARY KEY,
    dedup_key  VARCHAR(255) NOT NULL,
    kept_id    BIGINT,
    merged_ids BIGINT[],
    action     VARCHAR(16),                 -- MERGED | FLAGGED
    detail     TEXT,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_wx_merge_log_dedup_key ON wx_merge_log (dedup_key);

-- ================================================================= 视图
-- 跨账号的「同一个人」
CREATE OR REPLACE VIEW v_wx_contact_global AS
SELECT username,
       max(nick_name)                                   AS any_nick,
       count(DISTINCT account)                          AS account_count,
       json_agg(json_build_object('account', account,
                                  'remark',    remark,
                                  'alias',     alias,
                                  'nick_name', nick_name)
                ORDER BY account)                       AS per_account
FROM wx_contact
WHERE source = 'CONTACT' AND is_deleted = 0
GROUP BY username;

-- 某个群「共有哪些成员」（各账号成员集合的并集）
CREATE OR REPLACE VIEW v_wx_group_members_union AS
SELECT group_username, member_username,
       count(DISTINCT account) AS seen_in_accounts
FROM wx_group_member_rel
GROUP BY group_username, member_username;

-- 消息去重视图：一条消息 + 见过它的账号数
CREATE OR REPLACE VIEW v_wx_message_dedup AS
SELECT m.id, m.chat_username, m.server_id, m.dedup_key,
       m.sender_username, m.create_time, m.type_name, m.body,
       count(s.account)                        AS source_accounts,
       array_agg(DISTINCT s.account)           AS accounts
FROM wx_message m
LEFT JOIN wx_message_source_rel s ON s.message_id = m.id
GROUP BY m.id;

-- 消息 × 全部源侧坐标（排障 / 撤回定位）
CREATE OR REPLACE VIEW v_wx_message_sources_detail AS
SELECT m.id                AS message_id,
       m.dedup_key,
       m.chat_username,
       m.server_id,
       m.is_revoked,
       s.account,
       s.shard,
       s.local_id,
       s.seen_at
FROM wx_message m
JOIN wx_message_source_rel s ON s.message_id = m.id;

COMMIT;

-- =====================================================================
-- v5 增量：任务分发（TASK_DISPATCH §2 v1.1，独立事务块，幂等可重复执行）
-- 四张新表 + 种子计划；不触碰上方 v4 任何表。
-- =====================================================================

BEGIN;

-- ============================================================ 注册码
-- 注册码（配置/凭证表）：一次性自助注册凭据，库只存 sha256 不存明文（TASK_DISPATCH §2.1）
CREATE TABLE IF NOT EXISTS wx_reg_code (
    id          BIGSERIAL PRIMARY KEY,
    code_hash   VARCHAR(64)  NOT NULL,      -- sha256(明文码)，明文只在签发响应出现一次
    account     VARCHAR(64),                -- 预绑定账号；NULL = 任意未注册账号可用（客户端携带真实目录名注册）
    label       VARCHAR(64),                -- 备注（发给谁）
    expires_at  TIMESTAMPTZ  NOT NULL,      -- 过期即废（缺省签发时 +24h，服务层算）
    used_at     TIMESTAMPTZ,                -- 非 NULL = 已消费（一次性）
    used_by     VARCHAR(128),               -- 消费方 hostname（审计）
    is_deleted  SMALLINT     NOT NULL DEFAULT 0,   -- 管理员作废 = 软删
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_reg_code_hash
    ON wx_reg_code (code_hash) WHERE (is_deleted = 0);

-- ============================================================ 任务
-- 任务队列（事务表）：服务端把「该干什么」物化进本表，客户端拉模式认领（TASK_DISPATCH §2.2）
-- 设计要点：uk_wx_task_active_target 部分唯一防同键任务堆积；终态行保留 lease_id（重放判定凭据）；
--           认领/回收/汇报全部带状态条件更新，无分布式锁（ingest 幂等兜底重派）
CREATE TABLE IF NOT EXISTS wx_task (
    id            BIGSERIAL PRIMARY KEY,     -- 生产写入用雪花 framework4j-id
    task_type     VARCHAR(32)  NOT NULL,     -- SYNC_MESSAGES | SYNC_RELATIONS | FULL_SCAN |
                                               -- BLOB_UPLOAD | PROBE
    account       VARCHAR(64)  NOT NULL,     -- 任务归属账号（令牌↔账号绑定，越权认领 10300）
    target        VARCHAR(255) NOT NULL DEFAULT '*',   -- chat_username；'*' = 账号全域
    priority      INT          NOT NULL DEFAULT 0,   -- 大者先派
    status        VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
                                               -- PENDING|DISPATCHED|RUNNING|SUCCEEDED|FAILED|DEAD|CANCELLED
    attempts      INT          NOT NULL DEFAULT 0,   -- 认领时 +1；≥ max_attempts → DEAD
    max_attempts  INT          NOT NULL DEFAULT 3,
    lease_id      VARCHAR(64),               -- 认领令牌（UUID）；complete/fail/renew 的凭据；
                                               -- 终态行保留（重放判定），回 PENDING 时清空
    lease_until   TIMESTAMPTZ,               -- 租约到期；过期由巡检回收
    payload       JSONB        NOT NULL DEFAULT '{}'::jsonb,   -- 任务参数（time range / probe 项）
    result        JSONB        NOT NULL DEFAULT '{}'::jsonb,   -- 执行摘要（成功条数/游标推进等）
    last_error    TEXT,
    dispatched_at TIMESTAMPTZ,
    finished_at   TIMESTAMPTZ,
    schedule_id   BIGINT,                    -- 源计划 wx_task_schedule.id（应用层保证，规范禁外键）
    is_deleted    SMALLINT     NOT NULL DEFAULT 0,   -- 管理员归档隐藏
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- 认领查询精确覆盖：PENDING 部分索引 + 排序列内嵌（TASK_DISPATCH §4.1）
CREATE INDEX IF NOT EXISTS idx_wx_task_claim
    ON wx_task (account, priority DESC, created_at) WHERE (status = 'PENDING');
-- 防堆积关键：同一 (账号, 任务类型, 目标) 同时最多一个活动任务（调度重复物化被 DB 拒绝）
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_task_active_target
    ON wx_task (account, task_type, target) WHERE (status IN ('PENDING','DISPATCHED','RUNNING'));
-- 回收巡检：扫过期租约（TASK_DISPATCH §4.3）
CREATE INDEX IF NOT EXISTS idx_wx_task_lease_sweep
    ON wx_task (lease_until) WHERE (status IN ('DISPATCHED','RUNNING'));
CREATE INDEX IF NOT EXISTS idx_wx_task_account_time ON wx_task (account, created_at DESC);
-- 终态归档清理（按 status+finished_at 批删，§9 月级归档）
CREATE INDEX IF NOT EXISTS idx_wx_task_finished
    ON wx_task (status, finished_at)
    WHERE (status IN ('SUCCEEDED','FAILED','DEAD','CANCELLED'));
-- JSONB 配 GIN（mc-database-spec；payload/result 当前整体读写，GIN 留作内容查询）
CREATE INDEX IF NOT EXISTS idx_wx_task_payload ON wx_task USING GIN (payload);
CREATE INDEX IF NOT EXISTS idx_wx_task_result  ON wx_task USING GIN (result);

-- 派发执行历史（日志表）：一次派发一行，永不更新（TASK_DISPATCH §2.3）
-- outcome：SUCCEEDED | FAILED | LOST（租约过期未回报，回收巡检落）
CREATE TABLE IF NOT EXISTS wx_task_run (
    id          BIGSERIAL PRIMARY KEY,
    task_id     BIGINT       NOT NULL,      -- wx_task.id（应用层保证，规范禁外键）
    attempt_no  INT          NOT NULL,      -- 第几次派发（= wx_task.attempts 派发时点值）
    lease_id    VARCHAR(64)  NOT NULL,
    account     VARCHAR(64)  NOT NULL,
    started_at  TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,   -- 认领时点
    finished_at TIMESTAMPTZ,                -- complete/fail 时点；NULL = 租约丢失被回收
    outcome     VARCHAR(16),
    result      JSONB       NOT NULL DEFAULT '{}'::jsonb,
    error       TEXT,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_wx_task_run_task ON wx_task_run (task_id, attempt_no);
CREATE INDEX IF NOT EXISTS idx_wx_task_run_acct_time ON wx_task_run (account, started_at DESC);

-- ============================================================ 计划
-- 周期计划（配置表）：物化源；调度器扫 next_materialize_at（TASK_DISPATCH §2.4）
-- account NULL = 对全部注册账号生效（物化时展开）；target '*' = 账号内按策略展开
CREATE TABLE IF NOT EXISTS wx_task_schedule (
    id                  BIGSERIAL PRIMARY KEY,
    account             VARCHAR(64),
    task_type           VARCHAR(32)  NOT NULL,
    target              VARCHAR(255) NOT NULL DEFAULT '*',
    interval_seconds    INT,                  -- 与 daily_at 二选一；两者都空 = 仅手工（不参与调度）
    daily_at            TIME,
    priority            INT          NOT NULL DEFAULT 0,
    payload             JSONB        NOT NULL DEFAULT '{}'::jsonb,
    activity_window_days INT         NOT NULL DEFAULT 30,   -- target='*' 且 SYNC_MESSAGES 物化窗口
    enabled             SMALLINT     NOT NULL DEFAULT 1,
    is_deleted          SMALLINT     NOT NULL DEFAULT 0,
    last_materialized_at TIMESTAMPTZ,
    next_materialize_at TIMESTAMPTZ,          -- 调度器扫此列；服务层创建/启用时强制 = now()
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_wx_task_schedule_next
    ON wx_task_schedule (next_materialize_at) WHERE (enabled = 1 AND is_deleted = 0);
CREATE INDEX IF NOT EXISTS idx_wx_task_schedule_payload
    ON wx_task_schedule USING GIN (payload);

-- 默认种子计划（v1.1：id 固定 1/2/3 + ON CONFLICT (id) DO NOTHING，schema 幂等重跑不翻倍）
INSERT INTO wx_task_schedule
    (id, account, task_type, target, interval_seconds, daily_at, priority, payload,
     activity_window_days, enabled, next_materialize_at)
VALUES
    (1, NULL, 'SYNC_MESSAGES',  '*',   300,    NULL, 0, '{}'::jsonb, 30, 1, CURRENT_TIMESTAMP),
    (2, NULL, 'SYNC_RELATIONS', '*',   86400,  NULL, 0, '{}'::jsonb, 30, 1, CURRENT_TIMESTAMP),
    (3, NULL, 'FULL_SCAN',      '*',   604800, NULL, 0, '{}'::jsonb, 30, 1, CURRENT_TIMESTAMP)
ON CONFLICT (id) DO NOTHING;

-- 显式 id 插入后同步自增序列，防后续应用层插入撞 1~3
SELECT setval('wx_task_schedule_id_seq', (SELECT max(id) FROM wx_task_schedule));

COMMIT;

-- ================================================================
-- v6 增量：订阅与投递（SUBSCRIPTION_DESIGN §2 v1.1，独立事务块，幂等可重复执行；v4/v5 表零改动）
-- 四表三层：wx_consumer（消费者凭据，哈希入库）→ wx_subscription（条件订阅）→
--           wx_subscription_delivery（投递队列，核心表）+ wx_sub_delivery_cursor（补扫水位）
-- 队列原语复用 wx_task 全套（SKIP LOCKED 认领 / lease 汇报凭据 / 终态保留凭据 / 回收重派 / 死信）
-- 无种子数据（游标行由补扫首轮 upsert 自建）
-- ================================================================

BEGIN;

-- ============================================================ 消费者
-- 实体表：外部消费系统身份 + 凭据（POLL Bearer 令牌 / WEBHOOK HMAC 密钥，均 sha256 哈希入库，
--         明文只在创建响应中出现一次——wx_account.api_key_hash / wx_reg_code.code_hash 先例）
CREATE TABLE IF NOT EXISTS wx_consumer (
    id           BIGSERIAL PRIMARY KEY,      -- 生产写入用雪花（仓库既定约定）
    name         VARCHAR(64)  NOT NULL,      -- 消费者名称（唯一，便于排障）
    token_hash   VARCHAR(64),                -- POLL Bearer 令牌 sha256；NULL=未启用 POLL
    secret_hash  VARCHAR(64),                -- WEBHOOK HMAC-SHA256 密钥 sha256；NULL=未启用 WEBHOOK
    webhook_url  VARCHAR(512),               -- 缺省回调地址；订阅可覆写（§2.2）
    remark       VARCHAR(255),
    is_deleted   SMALLINT     NOT NULL DEFAULT 0,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- 部分唯一：名称唯一只管未删行（软删后同名可重建）
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_consumer_name
    ON wx_consumer (name) WHERE (is_deleted = 0);

-- ============================================================ 订阅
-- 实体表：条件订阅（filter JSONB，键之间 AND，'{}'=全量）+ 投递形式（POLL/WEBHOOK）+ 顺序/重试参数
-- uk(consumer_id, filter_hash) 防重复订阅（API 层闸门：重复 POST 返回既有行 + already_exists，不报错）
CREATE TABLE IF NOT EXISTS wx_subscription (
    id                  BIGSERIAL PRIMARY KEY,
    consumer_id         BIGINT       NOT NULL,      -- wx_consumer.id（应用层保证，规范禁外键）
    name                VARCHAR(64),
    filter              JSONB        NOT NULL DEFAULT '{}'::jsonb,   -- '{}' = 全量订阅（§3 匹配语义）
    filter_hash         VARCHAR(64)  NOT NULL,      -- 规范化条件的 sha256（防重复订阅键）
    delivery_mode       VARCHAR(16)  NOT NULL DEFAULT 'POLL',        -- POLL | WEBHOOK
    webhook_url         VARCHAR(512),               -- mode=WEBHOOK 必填；空则回落 consumer.webhook_url
    order_mode          VARCHAR(16)  NOT NULL DEFAULT 'PARALLEL',    -- PARALLEL | STRICT_FIFO
    visible_seconds     INT          NOT NULL DEFAULT 60,            -- POLL 可见性超时 / WEBHOOK 在飞租约
    max_attempts        INT          NOT NULL DEFAULT 8,
    backoff_base_seconds INT         NOT NULL DEFAULT 30,            -- 指数退避基数（§5）
    enabled             SMALLINT     NOT NULL DEFAULT 1,
    is_deleted          SMALLINT     NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_subscription_filter
    ON wx_subscription (consumer_id, filter_hash) WHERE (is_deleted = 0);
CREATE INDEX IF NOT EXISTS idx_wx_subscription_consumer ON wx_subscription (consumer_id);
CREATE INDEX IF NOT EXISTS idx_wx_subscription_filter   ON wx_subscription USING GIN (filter);

-- ============================================================ 投递队列（核心表）
-- 事务表：一条消息 × 一个订阅 = 一行；uk(subscription_id, message_id) = fan-out 去重 + 投递幂等双闸门
--         （触发钩子与兜底补扫都走 ON CONFLICT DO NOTHING 入队，并发/重放/人工补数全部无害）
-- 去规范化决策：max_attempts/lease_seconds 入队时从订阅快照——改订阅只影响新投递，认领无需回 join
CREATE TABLE IF NOT EXISTS wx_subscription_delivery (
    id             BIGSERIAL PRIMARY KEY,
    subscription_id BIGINT      NOT NULL,      -- wx_subscription.id（应用层保证）
    consumer_id    BIGINT       NOT NULL,      -- 冗余快照（订阅删除后排障仍可归因）
    message_id     BIGINT       NOT NULL,      -- wx_message.id（应用层保证）
    status         VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
                                               -- PENDING | DISPATCHED | DELIVERED | DEAD
    attempts       INT          NOT NULL DEFAULT 0,     -- 认领时 +1（口径同 wx_task）
    max_attempts   INT          NOT NULL DEFAULT 8,     -- 入队时从订阅快照（改订阅只影响新投递）
    lease_seconds  INT          NOT NULL DEFAULT 60,    -- 入队时从订阅快照（同上，去规范化决策）
    lease_id       VARCHAR(64),                          -- 认领凭据；终态保留（重放幂等，v1.1 教训）
    lease_until    TIMESTAMPTZ,                          -- 过期由巡检回收
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,   -- 退避调度键
    response_code  INT,                                  -- 消费方 HTTP 状态（排障）
    error          TEXT,
    delivered_at   TIMESTAMPTZ,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- fan-out 去重 + 投递幂等（非部分索引：任何状态下同订阅同消息至多一行）
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_subscription_delivery_2
    ON wx_subscription_delivery (subscription_id, message_id);
-- 认领查询精确覆盖：PENDING 部分索引 + 排序列内嵌（退避到期序 + 入队序，§5.3）
CREATE INDEX IF NOT EXISTS idx_wx_sub_dlv_claim
    ON wx_subscription_delivery (next_attempt_at, id) WHERE (status = 'PENDING');
-- 回收巡检：扫过期在飞租约（§4）
CREATE INDEX IF NOT EXISTS idx_wx_sub_dlv_sweep
    ON wx_subscription_delivery (lease_until) WHERE (status IN ('DISPATCHED'));
-- 死信管理：DEAD 视图/批量排查（§4）
CREATE INDEX IF NOT EXISTS idx_wx_sub_dlv_dead
    ON wx_subscription_delivery (updated_at) WHERE (status = 'DEAD');
-- DELIVERED 30 天批量清理（§8）
CREATE INDEX IF NOT EXISTS idx_wx_sub_dlv_cleanup
    ON wx_subscription_delivery (created_at) WHERE (status = 'DELIVERED');
-- POLL 按 id 升序拉取与订阅级历史查询
CREATE INDEX IF NOT EXISTS idx_wx_sub_dlv_sub_id
    ON wx_subscription_delivery (subscription_id, id);

-- ============================================================ 补扫游标
-- 单行行式调度水位（scope 固定 'global'）：漏匹配补扫的 wx_message.id 高水位（§2.4/§3.2）
-- 纯调度水位：无 GIN、无软删；行级 upsert ON CONFLICT (scope) DO UPDATE GREATEST 乐观防回退
CREATE TABLE IF NOT EXISTS wx_sub_delivery_cursor (
    id              BIGSERIAL PRIMARY KEY,
    scope           VARCHAR(32)  NOT NULL,               -- 游标域；现阶段固定单行 'global'
    last_message_id BIGINT       NOT NULL DEFAULT 0,     -- 补扫已覆盖到的 wx_message.id 高水位
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_wx_sub_delivery_cursor_scope
    ON wx_sub_delivery_cursor (scope);

COMMIT;

-- ================================================================
-- v7 增量：事件流发件箱（MESSAGE_API_DESIGN §5.5 / ADR-10，独立事务块，幂等可重复执行；v1–v6 表零改动）
-- wx_event_log：消息入库 / 任务状态变化 / 投递状态变化在业务事务内落一行（事务性发件箱），
--               管理 / 消费方经拉取接口的 event 流按 id 游标读取；保留期（wx-sync.msg.event.retention-days）后每日清理
-- id 即游标：主键是 BIGSERIAL（不是本库其余表的雪花约定）——写入方先取事务级 advisory lock
--            （DomainEvents.ORDER_LOCK_KEY）并持有到事务提交，保证 id 序 = 提交序，
--            读端 `id > cursor ORDER BY id` 不会越过尚未提交的小 id 而漏事件
-- 无种子数据；回滚 = DROP TABLE wx_event_log（派生数据，不影响业务表）
-- ================================================================

BEGIN;

-- ============================================================ 事件表
CREATE TABLE IF NOT EXISTS wx_event_log (
    id          BIGSERIAL    PRIMARY KEY,                 -- 事件序号（= 下发信封的 seq / 游标位置）
    event_type  VARCHAR(64)  NOT NULL,                    -- message.created | task.changed | delivery.changed
    data        JSONB        NOT NULL,                    -- 事件载荷（线上形态：snake_case，Long 已是字符串）
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- 保留期清理按 created_at 删最早的一批（wxbot-server 的 EventRetentionJob，每日一次）
CREATE INDEX IF NOT EXISTS idx_wx_event_log_created_at ON wx_event_log (created_at);

COMMIT;

-- ================================================================
-- v8 增量：删除 wx_account.last_sync_at（独立事务块，幂等可重复执行；与 upgrade/v8__drop_wx_account_last_sync_at.sql 是同一段 DDL）
-- 这一列从建表起就没有写入方（心跳只写 last_seen_at，消息入库只刷新 wx_sync_cursor 自己的 last_sync_at），
-- 读出来永远是空；对外的「最近同步时间」取自游标镜像 wx_sync_cursor 的 max(last_sync_at)
-- 回滚 = ALTER TABLE wx_account ADD COLUMN last_sync_at TIMESTAMPTZ;（原来全是空值）
-- ================================================================

BEGIN;

ALTER TABLE wx_account DROP COLUMN IF EXISTS last_sync_at;

COMMIT;

-- ================================================================
-- v9 增量：账号运行态（与 upgrade/v9__wx_account_runtime.sql 同一段 DDL）
-- 只加可空列，既有客户端零改动。在线由 last_seen_at + heartbeat_interval_seconds 计算，不落会过期的布尔；
-- task_mode/task_types 为可选显式声明，旧 helper 由 task 流真实拉取补足观察态。
-- last_task_poll_types 空串=全部类型、NULL=未观察；db_ok 对应旧 helper 的 logged_in（实际是 db.ok）。
-- ================================================================

BEGIN;

ALTER TABLE wx_account ADD COLUMN IF NOT EXISTS db_ok BOOLEAN;
ALTER TABLE wx_account ADD COLUMN IF NOT EXISTS wechat_version VARCHAR(32);
ALTER TABLE wx_account ADD COLUMN IF NOT EXISTS db_size_bytes BIGINT;
ALTER TABLE wx_account ADD COLUMN IF NOT EXISTS task_mode VARCHAR(16);
ALTER TABLE wx_account ADD COLUMN IF NOT EXISTS task_types VARCHAR(255);
ALTER TABLE wx_account ADD COLUMN IF NOT EXISTS heartbeat_interval_seconds INT;
ALTER TABLE wx_account ADD COLUMN IF NOT EXISTS last_task_poll_at TIMESTAMPTZ;
ALTER TABLE wx_account ADD COLUMN IF NOT EXISTS last_task_poll_types VARCHAR(255);
ALTER TABLE wx_account ADD COLUMN IF NOT EXISTS last_task_claim_at TIMESTAMPTZ;

COMMENT ON COLUMN wx_account.db_ok IS '微信数据源是否可用；旧 helper 的 logged_in 实际是 db.ok，NULL=未上报';
COMMENT ON COLUMN wx_account.task_mode IS '可选显式声明 off/on/hybrid；NULL=旧客户端，由 task 流观察';
COMMENT ON COLUMN wx_account.task_types IS '可选显式能力 CSV；空串=无能力，NULL=未声明';
COMMENT ON COLUMN wx_account.heartbeat_interval_seconds IS '可选心跳间隔；在线窗口=max(服务默认, 间隔*3)';
COMMENT ON COLUMN wx_account.last_task_poll_types IS '最近 task 拉取过滤 CSV；空串=全部类型，NULL=未观察';

COMMIT;
