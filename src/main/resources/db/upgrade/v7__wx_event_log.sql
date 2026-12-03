-- ============================================================================
-- v7 增量：事件流发件箱（MESSAGE_API_DESIGN §5.5 / ADR-10；独立事务块，幂等可重复执行）
--
-- 升级已有库：psql -U postgres -d wechat -f src/main/resources/db/upgrade/v7__wx_event_log.sql
-- 全新建库：与 schema.sql 的 v1–v6 一起按序执行即可（本文件与 C:\workspace\wechat-sync\schema.sql
-- 末尾的 v7 块是同一段 DDL）。
--
-- wx_event_log：消息入库 / 任务状态变化 / 投递状态变化在业务事务内落一行（事务性发件箱），
--               管理 / 消费方经拉取接口的 event 流按 id 游标读取；保留期后由每日清理删除。
-- id 即游标：主键是 BIGSERIAL（不是雪花）——写入方先取事务级 advisory lock
--            （DomainEvents.ORDER_LOCK_KEY），持有到事务提交，保证 id 序 = 提交序，
--            读端 `id > cursor ORDER BY id` 不会越过尚未提交的小 id 而漏事件。
-- 回滚：DROP TABLE IF EXISTS wx_event_log;（事件流是派生数据，删除后不影响业务表）
-- ============================================================================

BEGIN;

CREATE TABLE IF NOT EXISTS wx_event_log (
    id          BIGSERIAL    PRIMARY KEY,                  -- 事件序号（= 下发信封的 seq / 游标位置）
    event_type  VARCHAR(64)  NOT NULL,                     -- message.created | task.changed | delivery.changed
    data        JSONB        NOT NULL,                     -- 事件载荷（线上形态：snake_case，Long 已是字符串）
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- 保留期清理按 created_at 删最早的一批
CREATE INDEX IF NOT EXISTS idx_wx_event_log_created_at ON wx_event_log (created_at);

COMMIT;
