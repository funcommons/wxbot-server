#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""auto_reply_demo.py —— 「收到消息 '1' → 自动回复 '好的'」DEMO

链路（全部复用已验收的积木，服务端/客户端零改动）：
  微信收到 "1"
    → wxbot-helper -sync 上报 → 服务端 wx_message + 订阅引擎（filter keyword="1"）
    → 本脚本经 delivery 流拉取投递 → 精确判定 body=="1"（订阅 keyword 是子串粗筛，这里才精确）
    → admin 发 task.create 提交 SEND_MESSAGE 任务（payload={chat_username, text="好的"}）
    → wxbot-helper hybrid 认领 → OCR 真发 → 任务 SUCCEEDED（本脚本轮询状态并打印回执）

全部走消息化接口（POST /v1/push、POST /v1/pull；客户端见同目录 msg_api.py）。
旧 REST 同步接口已于 2026-12-03 拆除。

用法（venv python：/c/workspace/wechatauto-replica/.venv/Scripts/python.exe）：
  python auto_reply_demo.py setup        # 建消费者 + POLL 订阅（幂等），凭据落 .t11_bot_state.json
  python auto_reply_demo.py run          # 常驻：拉取 → 判定 → 提交任务 → 追任务状态 → ack
  python auto_reply_demo.py once         # 单轮拉取（调试用）
  --prefix msge2e_demo_ --account wxid_msge2e_xxx   # 只在不接 helper 的一次性账号上试跑：消费者 / 订阅用探针前缀，
                                                   # 可用 admin-ui/scripts/msg-check-cleanup.sql 清掉

⚠ 这是真发消息的 DEMO：提交的 SEND_MESSAGE 任务会被正在运行的 wxbot-helper 认领并真的在微信里
  输入发送（--account 指定哪个账号）。只对可以随意发消息的测试账号 / 测试群运行。

防环分析：触发词 "1" 与回复 "好的" 互不匹配，回复被上报后不再命中 → 链路天然终止；
同会话在途回复由 uk_wx_task_active_target 唯一约束兜底（提交撞约束 → 跳过并 ack）。
"""

import argparse
import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from msg_api import MessageApi, rotate_tokens  # noqa: E402

ROOT = Path(__file__).resolve().parent.parent

# 消息类型码：1 = 文本（WeChat msg type 口径）
TYPE_TEXT = 1

# 拉取用长轮询：有消息立刻返回，没有就等到这个上限（秒）再回来追一次任务状态
MAX_WAIT_SECONDS = 30


def log(tag, msg):
    print(f"{time.strftime('%H:%M:%S')} [{tag}] {msg}", flush=True)


def out_utf8():
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass


# ---------------------------------------------------------------- admin 令牌（过期自动轮换）

class AdminAuth:
    """access 失效（10200 / 10201 / 10205 / 10208）→ 用 refresh 一次性轮换拿新对并落盘。

    注意：refresh 是一次性凭据（复用触发服务端重用检测 = 整族撤销），所以只在
    access 确认失效后才轮换，且轮换后立刻把新对写回文件。
    """

    # 10200 未提供 / 10201 闲置超时 / 10205 同主体在别处签了令牌 / 10208 已吊销
    RETRY_CODES = {10200, 10201, 10205, 10208}

    def __init__(self, api, access_file, refresh_file):
        self.api = api
        self.access_file = Path(access_file)
        self.refresh_file = Path(refresh_file)

    def _read(self, p):
        return p.read_text(encoding="utf-8").strip()

    def _save(self, access, refresh):
        self.access_file.write_text(access, encoding="utf-8")
        self.refresh_file.write_text(refresh, encoding="utf-8")

    def _rotate(self):
        try:
            access, refresh = rotate_tokens(self.api, self._read(self.refresh_file))
        except RuntimeError as e:
            raise SystemExit(f"[admin] {e}")
        self._save(access, refresh)
        log("admin", "access 已失效，refresh 轮换成功，新令牌对已落盘")

    def call_type(self, mtype, data):
        """推一条管理类消息 → (code, data, 回执)。失效就轮换一次再发（重发用新 mid）。"""
        code, payload, reply = self.api.call_type(mtype, data, self._read(self.access_file))
        if code in self.RETRY_CODES:
            self._rotate()
            code, payload, reply = self.api.call_type(mtype, data, self._read(self.access_file))
        return code, payload, reply


# ---------------------------------------------------------------- setup：建消费者 + POLL 订阅

def cmd_setup(a):
    api = MessageApi(a.base)
    admin = AdminAuth(api, a.admin_access, a.admin_refresh)

    consumer_name = f"{a.prefix}demo_{int(time.time())}"
    code, data, reply = admin.call_type("consumer.create", {"name": consumer_name, "enable_poll": True})
    if code != 0 or not (data or {}).get("poll_token"):
        raise SystemExit(f"[setup] 建消费者失败 code={code} {reply.get('message')} trace_id={reply.get('trace_id')}")
    consumer_id, poll_token = data["id"], data["poll_token"]
    log("setup", f"消费者 {consumer_name} id={consumer_id} poll_token=已落盘(明文仅此一次)")

    # 订阅身份 = (consumer_id, filter_hash)：keyword="1" 做服务端粗筛（子串匹配），
    # 精确判定在本脚本（body=="1"），"21"/"a1" 会被拉到但被这里过滤。
    code, data, reply = admin.call_type("subscription.create", {
        "consumer_id": consumer_id,
        "name": f"{a.prefix}{a.match}_to_ok",
        "filter": {"keyword": a.match},
        "delivery_mode": "POLL",
        "visible_seconds": 60,
        "max_attempts": 3,
        "backoff_base_seconds": 5,
    })
    sub = (data or {}).get("subscription") or {}
    if code != 0 or not sub.get("id"):
        raise SystemExit(f"[setup] 建订阅失败 code={code} {reply.get('message')} trace_id={reply.get('trace_id')}")
    log("setup", f"POLL 订阅 id={sub['id']} filter={sub.get('filter')} mode={sub.get('delivery_mode')}")

    state = {"consumer_id": consumer_id, "subscription_id": sub["id"], "poll_token": poll_token}
    Path(a.state_file).write_text(json.dumps(state, ensure_ascii=False, indent=1), encoding="utf-8")
    log("setup", f"凭据已写 {a.state_file}，下一步: python auto_reply_demo.py run")


# ---------------------------------------------------------------- 主循环

SUBMIT_CONFLICT_CODES = {10402, 10106}   # 同会话已有在途 SEND_MESSAGE（active_target 唯一；10402 为现行码）
SUBMIT_PERMANENT_CODES = {10102}         # 目标形态被服务端校验拒绝——重试永远不成功，ack 跳过


def submit_reply_task(admin, account, chat, match, reply, watched):
    code, data, reply_ = admin.call_type("task.create", {
        "task_type": "SEND_MESSAGE", "account": account,
        "payload": {"chat_username": chat, "text": reply}})
    if code == 0:
        task_id = str((data or {}).get("task_id"))
        watched[task_id] = {"status": None}
        log("提交", f"命中 '{match}' → 建任务 id={task_id} chat={chat} text='{reply}'")
        return "ack"
    if code in SUBMIT_CONFLICT_CODES:
        log("跳过", f"chat={chat} 已有在途回复任务（active_target 唯一约束），本条放弃 code={code}")
        return "ack"
    if code in SUBMIT_PERMANENT_CODES:
        log("跳过", f"chat={chat} 目标形态被服务端拒绝（10102），本条放弃（消息已入库可查）")
        return "ack"
    log("失败", f"建任务失败 chat={chat} code={code} {reply_.get('message')} trace_id={reply_.get('trace_id')}"
               " → nack 重试")
    return "nack"


def watch_tasks(admin, account, watched):
    """追已提交任务的状态迁移；终态时拉执行历史打印回执。"""
    if not watched:
        return
    code, data, _ = admin.call_type("task.list", {"account": account, "page": 1, "page_size": 100})
    # 键统一 str：建任务回执的 task_id 是字符串，列表行 id 是字符串 / 数字混型
    rows = {str(r["id"]): r for r in ((data or {}).get("list") or [])} if code == 0 else {}
    for tid in list(watched):
        row = rows.get(tid)
        if not row:
            continue
        st = row.get("status")
        if st != watched[tid]["status"]:
            log("任务", f"id={tid} {watched[tid]['status'] or '∅'} → {st}")
            watched[tid]["status"] = st
        if st in ("SUCCEEDED", "FAILED", "DEAD", "CANCELLED"):
            rc, rd, _ = admin.call_type("task_run.list", {"task_id": tid, "page": 1, "page_size": 1})
            runs = (rd or {}).get("list") or []
            result = runs[0].get("result") if runs else None
            log("回执", f"任务 id={tid} 终态 {st} result={json.dumps(result, ensure_ascii=False)}")
            watched.pop(tid)


def poll_round(api, a, watched, admin):
    """一轮：拉取 → 逐条判定 → 逐条回执 → 追任务。返回本轮拉到条数（拉取失败 -1）。"""
    state = json.loads(Path(a.state_file).read_text(encoding="utf-8"))
    wait_ms = int(min(a.interval, MAX_WAIT_SECONDS) * 1000)
    try:
        # delivery 流按消费者下发；每条的 data = {delivery_id, lease_id, attempt, message, …}
        items = api.pull_items(state["poll_token"], "delivery", wait_ms=wait_ms, limit=50)
    except RuntimeError as e:
        log("拉取", f"失败 {e}")
        return -1
    except OSError as e:
        log("拉取", f"请求没发出去 / 超时：{e}")
        return -1
    acks, nacks = [], []
    for it in items:
        m = it.get("message") or {}
        chat = m.get("chat_username")
        sender = m.get("sender_username")
        body = (m.get("body") or "").strip()
        log("收到", f"chat={chat} sender={sender} type={m.get('type_code')} attempt={it.get('attempt')} "
                   f"body={body[:40]!r}")

        # 注意：投递载荷 type_code 是字符串（Java DeliveryMessageVO.typeCode 为 String）
        if str(m.get("type_code")) == str(TYPE_TEXT) and body == a.match:
            action = submit_reply_task(admin, a.account, chat, a.match, a.reply, watched)
        else:
            if body == a.match:
                log("跳过", f"非文本消息（type={m.get('type_code')}），不触发")
            action = "ack"
        (acks if action == "ack" else nacks).append(
            {"delivery_id": it.get("delivery_id"), "lease_id": it.get("lease_id")})

    # ack / nack 是逐条回执（delivery.report）：批里每条各有自己的 code
    for verb, items_ in (("ack", acks), ("nack", nacks)):
        if items_:
            env = api.push([("delivery.report", dict(item, outcome=verb)) for item in items_],
                           state["poll_token"])
            replies = (env.get("data") or {}).get("replies") or []
            failed = [r for r in replies if r.get("code") != 0]
            detail = f"（首个 code={failed[0].get('code')} {failed[0].get('message')}）" if failed else ""
            log(verb, f"{len(items_)} 条 → 失败 {len(failed)} 条{detail}")
    return len(items)


def cmd_run(a, once=False):
    if a.reply.strip() == a.match.strip():
        raise SystemExit(f"回复 '{a.reply}' 与触发词 '{a.match}' 相同 —— 会自我循环，拒绝启动")
    api = MessageApi(a.base, timeout=int(min(a.interval, MAX_WAIT_SECONDS)) + 15)
    admin = AdminAuth(api, a.admin_access, a.admin_refresh)
    watched = {}
    log("运行", f"base={a.base} account={a.account} 规则: '{a.match}' → '{a.reply}' 长轮询≤{min(a.interval, MAX_WAIT_SECONDS)}s")
    while True:
        n = poll_round(api, a, watched, admin)
        watch_tasks(admin, a.account, watched)
        if once:
            break
        if n < 0:
            log("运行", f"拉取异常，{a.interval}s 后重试")
            time.sleep(a.interval)


def main():
    out_utf8()
    p = argparse.ArgumentParser(description="收到 '1' 自动回复 '好的' DEMO")
    p.add_argument("cmd", choices=["setup", "run", "once"])
    p.add_argument("--base", default="http://127.0.0.1:8080")
    p.add_argument("--account", default="wxid_c00pwixax7xv22_8316")
    p.add_argument("--match", default="1", help="触发词（精确匹配文本消息 body）")
    p.add_argument("--reply", default="好的", help="回复内容（不得与触发词相同，防自环）")
    p.add_argument("--interval", type=float, default=3.0, help="拉取失败后的重试间隔秒（正常时用长轮询）")
    p.add_argument("--admin-access", default=str(ROOT / ".t11_admin_access.txt"))
    p.add_argument("--admin-refresh", default=str(ROOT / ".t11_admin_refresh.txt"))
    p.add_argument("--state-file", default=str(ROOT / ".t11_bot_state.json"))
    p.add_argument("--prefix", default="auto_reply_", help="消费者 / 订阅的名字前缀")
    a = p.parse_args()
    (cmd_setup if a.cmd == "setup" else lambda x: cmd_run(x, once=(a.cmd == "once")))(a)


if __name__ == "__main__":
    main()
