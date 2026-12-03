-- 清理各个探针留下的测试数据：
--   scripts/msg_smoke.mjs --with-events、admin-ui/scripts/msg-check.mjs、admin-ui/scripts/ui-check.mjs、
--   admin-ui/scripts/responsive-check.mjs、admin-ui/scripts/a11y-check.mjs、
--   admin-ui/scripts/reconnect-check.mjs、
--   scripts/helper_sync_check.py（B / C 两段的一次性账号）、scripts/script_smoke.py、
--   scripts/t10_acceptance.py --prefix msge2e_t10_ 与 scripts/auto_reply_demo.py --prefix msge2e_…（本机试跑时的写法）。
-- 探针通过接口删不掉消息 / 任务 / 关系数据（没有这样的接口），所以直接删库里的行。
-- 只按探针专用前缀删，不碰真实数据：
--   msge2e_（会话 / 联系人 / 群 / 消费者名 / 任务目标）、ui-code-（ui-check 签发的注册码的备注）、
--   wxid_msge2e_ 与 wxid_msgsmoke_（账号；msg-check 第 7 项的单聊直接拿联系人用户名当会话名，所以消息表的会话名也认这个前缀）。
--   LIKE 里的下划线是通配符，这里都转义成字面量（\_）。
-- 事件表 wx_event_log 是派生数据，留给保留期清理。
--
--   docker exec -i wxuw-pg psql -U postgres -d wechat < admin-ui/scripts/msg-check-cleanup.sql
--   （-i 不能省：否则 stdin 不转发，什么都不会执行）
BEGIN;
DELETE FROM wx_subscription_delivery WHERE subscription_id IN (SELECT id FROM wx_subscription WHERE name LIKE 'msge2e\_%');
DELETE FROM wx_subscription WHERE name LIKE 'msge2e\_%';
DELETE FROM wx_consumer WHERE name LIKE 'msge2e\_%';
DELETE FROM wx_task_run WHERE task_id IN (
    SELECT id FROM wx_task WHERE target LIKE 'msge2e\_%' OR target = 'msgsmoke'
                              OR account LIKE 'wxid\_msge2e\_%' OR account LIKE 'wxid\_msgsmoke\_%');
DELETE FROM wx_task WHERE target LIKE 'msge2e\_%' OR target = 'msgsmoke'
                     OR account LIKE 'wxid\_msge2e\_%' OR account LIKE 'wxid\_msgsmoke\_%';
DELETE FROM wx_message_attachment WHERE message_id IN (SELECT id FROM wx_message WHERE chat_username LIKE 'msge2e\_%'
                                                           OR chat_username LIKE 'wxid\_msge2e\_%');
DELETE FROM wx_merge_log WHERE kept_id IN (SELECT id FROM wx_message WHERE chat_username LIKE 'msge2e\_%'
                                            OR chat_username LIKE 'wxid\_msge2e\_%');
DELETE FROM wx_message_source_rel WHERE account LIKE 'wxid\_msge2e\_%';
DELETE FROM wx_message WHERE chat_username LIKE 'msge2e\_%' OR chat_username LIKE 'wxid\_msge2e\_%';
DELETE FROM wx_sync_cursor WHERE account LIKE 'wxid\_msge2e\_%';
DELETE FROM wx_ingest_batch_log WHERE account LIKE 'wxid\_msge2e\_%';
-- ui-check 的关系上报（联系人 / 群 / 群成员 / 会话）与注册码
DELETE FROM wx_label_member_hint WHERE account LIKE 'wxid\_msge2e\_%';
DELETE FROM wx_label_dict WHERE account LIKE 'wxid\_msge2e\_%';
DELETE FROM wx_group_member_rel WHERE group_username LIKE 'msge2e\_%' OR account LIKE 'wxid\_msge2e\_%';
DELETE FROM wx_group WHERE username LIKE 'msge2e\_%' OR account LIKE 'wxid\_msge2e\_%';
DELETE FROM wx_contact WHERE username LIKE 'msge2e\_%' OR account LIKE 'wxid\_msge2e\_%';
DELETE FROM wx_conversation WHERE username LIKE 'msge2e\_%' OR account LIKE 'wxid\_msge2e\_%';
DELETE FROM wx_reg_code WHERE account LIKE 'wxid\_msge2e\_%' OR label LIKE 'ui-code-%';
DELETE FROM wx_account WHERE account LIKE 'wxid\_msge2e\_%' OR account LIKE 'wxid\_msgsmoke\_%';
COMMIT;
