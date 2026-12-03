-- ============================================================================
-- v8 增量：删除 wx_account.last_sync_at（独立事务块，幂等可重复执行）
--
-- 升级已有库：psql -U postgres -d wechat -f src/main/resources/db/upgrade/v8__drop_wx_account_last_sync_at.sql
-- 全新建库：按 schema.sql 的 wx_account 建表语句来即可（那一列已经不在建表语句里）。
--
-- 为什么删：这一列从建表起就没有写入方——心跳只写 last_seen_at，消息入库只刷新 wx_sync_cursor
--            自己的 last_sync_at——读出来永远是空。2026-12-03 与 wxbot-helper 联调时暴露：
--            account.get / account.list / status.get 的 last_sync_at 恒为 null。现在对外的「最近同步时间」
--            取自游标镜像 wx_sync_cursor 的 max(last_sync_at)，实体里早已没有这个字段：没人读、没人写。
-- 删之前核对过：全表这一列都是空值（没有数据可丢）。
-- 不执行本脚本也能跑：代码不引用这一列，留着只是多一列废数据。
-- 回滚：ALTER TABLE wx_account ADD COLUMN last_sync_at TIMESTAMPTZ;（原来全是空值）
-- ============================================================================

BEGIN;

ALTER TABLE wx_account DROP COLUMN IF EXISTS last_sync_at;

COMMIT;
