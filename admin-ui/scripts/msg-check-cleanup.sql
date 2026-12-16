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
--   另有 readme-shots 造的演示数据（脚本截完会经接口删订阅 / 消费者 / 账号，这里兜底）：账号 wxid_demo_*、
--   联系人 / 群 / 会话 / 消息 demo_*、消费者 demo_*。
--   LIKE 里的下划线是通配符，这里都转义成字面量（\_）。
-- 事件表 wx_event_log 是派生数据，留给保留期清理。
-- 投递行跟着消息走：测试消息被别的订阅命中而留下的投递行，赶在删消息之前删；以前漏下的孤儿行（消息已不在、未到终态）一并清。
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
-- 测试消息被真实订阅命中而留下的投递行（本机库里就有一条不分账号的关键字订阅，正文带「1」的测试消息都会进它的队列）：
-- 必须赶在删消息之前删。否则消息删掉之后它们成了永远投不出去的孤儿，堆在别人的队列里
DELETE FROM wx_subscription_delivery WHERE message_id IN (SELECT id FROM wx_message WHERE chat_username LIKE 'msge2e\_%'
                                                           OR chat_username LIKE 'wxid\_msge2e\_%' OR chat_username = 'msgsmoke');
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
-- readme-shots 的演示数据（全部页面的截图共用）：账号 wxid_demo_shop 名下的联系人 / 群 / 会话 / 消息、
-- 消费者 demo_order_bot 及其订阅、给任务页截图造的几个任务。脚本截完会经接口删订阅 / 消费者 / 账号，任务已取消；
-- 关系层、消息、任务没有删除接口，这里按前缀兜底
DELETE FROM wx_subscription_delivery WHERE subscription_id IN (
    SELECT id FROM wx_subscription WHERE consumer_id IN (SELECT id FROM wx_consumer WHERE name LIKE 'demo\_%'));
DELETE FROM wx_subscription_delivery WHERE message_id IN (SELECT id FROM wx_message WHERE chat_username LIKE 'demo\_%');
DELETE FROM wx_subscription WHERE consumer_id IN (SELECT id FROM wx_consumer WHERE name LIKE 'demo\_%');
DELETE FROM wx_consumer WHERE name LIKE 'demo\_%';
DELETE FROM wx_task_run WHERE account LIKE 'wxid\_demo\_%'
                               OR task_id IN (SELECT id FROM wx_task WHERE account LIKE 'wxid\_demo\_%');
DELETE FROM wx_task WHERE account LIKE 'wxid\_demo\_%';
DELETE FROM wx_message_attachment WHERE message_id IN (SELECT id FROM wx_message WHERE chat_username LIKE 'demo\_%');
DELETE FROM wx_merge_log WHERE kept_id IN (SELECT id FROM wx_message WHERE chat_username LIKE 'demo\_%');
DELETE FROM wx_message_source_rel WHERE account LIKE 'wxid\_demo\_%' OR chat_username LIKE 'demo\_%';
DELETE FROM wx_message WHERE chat_username LIKE 'demo\_%';
DELETE FROM wx_sync_cursor WHERE account LIKE 'wxid\_demo\_%';
DELETE FROM wx_ingest_batch_log WHERE account LIKE 'wxid\_demo\_%';
DELETE FROM wx_label_member_hint WHERE account LIKE 'wxid\_demo\_%';
DELETE FROM wx_label_dict WHERE account LIKE 'wxid\_demo\_%';
DELETE FROM wx_group_member_rel WHERE group_username LIKE 'demo\_%' OR account LIKE 'wxid\_demo\_%';
DELETE FROM wx_group WHERE username LIKE 'demo\_%' OR account LIKE 'wxid\_demo\_%';
DELETE FROM wx_contact WHERE username LIKE 'demo\_%' OR account LIKE 'wxid\_demo\_%';
DELETE FROM wx_conversation WHERE username LIKE 'demo\_%' OR account LIKE 'wxid\_demo\_%';
DELETE FROM wx_reg_code WHERE account LIKE 'wxid\_demo\_%';
DELETE FROM wx_account WHERE account LIKE 'wxid\_demo\_%';
-- 以前清库时漏下的：消息已经不在了、还没到终态的投递行。消息不在就永远投不出去，留着只会被消费者拉到之后再失败；
-- 已到终态的（DELIVERED / DEAD / SKIPPED——SKIPPED 是 2026-12-15 的管理端终态「跳过」，与 DEAD 同为历史）是投递历史，不动
DELETE FROM wx_subscription_delivery d
 WHERE d.status NOT IN ('DELIVERED', 'DEAD', 'SKIPPED')
   AND NOT EXISTS (SELECT 1 FROM wx_message m WHERE m.id = d.message_id);
COMMIT;
