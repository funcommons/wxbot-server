-- ============================================================================
-- v9 增量：账号运行态（在线 / 微信数据源 / 接单能力与任务拉取观测）
-- 独立事务块、幂等可重复执行；只加可空列，不改既有账号 / 消息 / 订阅 / 任务语义。
-- 在线不落一个会过期的布尔：account.list 由 last_seen_at + heartbeat_interval_seconds 计算。
-- task_mode / task_types 是客户端可选的显式声明；旧 helper 不上报也能由 task 流拉取观察。
-- last_task_poll_at 空手拉取也更新；last_task_poll_types 空串 = 不过滤，NULL = 尚未观察。
-- last_task_claim_at 只在真正领到任务时更新；db_ok 对应旧 helper 的 logged_in（实际是 db.ok）。
-- ============================================================================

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
