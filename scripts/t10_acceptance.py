#!/usr/bin/env python3
"""T10-9 订阅域真机验收脚本（SUBSCRIPTION_DESIGN §2~§8）。

只用标准库；不 import wechatauto；不碰本机微信库。全部流量打本地 8080 服务端，
全程走消息化接口（POST /v1/push、POST /v1/pull；旧 REST 同步接口已于 2026-12-03 拆除）。

覆盖：
  A 建消费者（明文 poll_token / webhook_secret 只此一次）
  B 建 POLL 订阅
  C 建 WEBHOOK 订阅（外网回声端点 httpbin——SSRF 必拦环回，故真机 WEBHOOK 走公网）
  D 负例：环回 webhook_url 必须被 10607 拦下（SSRF 字面量拦截）
  E 上报一批消息（真实 message.report 入口）→ 触发 ingest 钩子 → 匹配 → 入队
  F 重复上报同一批 → 不新增投递行（防重复订阅/防重双闸）
  G POLL 拉取（delivery 流）→ 逐条 delivery.report ack → 终态 DELIVERED
  H WEBHOOK 派发 → DELIVERED + response_code=200
  I 性能：50 并发拉取 + 10 QPS 持续压（≥10 QPS 达标线）

本机 / 不连外网时：
  --skip-webhook            跳过 C、H 两步（记 SKIP，不算通过——WEBHOOK 那一段这次没有验证）
  --prefix msge2e_t10_      验收数据改用探针前缀，跑完可以用 admin-ui/scripts/msg-check-cleanup.sql 清掉
                            （缺省前缀 t10_accept_ 的残留由 t10_deploy_accept.sh cleanup 清）

退出码 0 = 全过；非 0 = 有失败项（明细见输出与 summary json）。
"""

import argparse
import concurrent.futures
import hashlib
import json
import sys
import time
import urllib.error
import urllib.request
import uuid

FAILURES = []
STEP_LOG = []


def log(step, ok, detail):
    """ok=True / False 是判定；None 是这一步没跑（--skip-webhook），记 SKIP，不计入通过也不算失败。"""
    tag = "SKIP" if ok is None else ("PASS" if ok else "FAIL")
    print(f"[{tag}] {step}: {detail}", flush=True)
    STEP_LOG.append({"step": step, "ok": ok, "detail": detail})
    if ok is False:
        FAILURES.append(f"{step}: {detail}")


def new_mid(prefix="t10"):
    """客户端消息 id（幂等键）：每次新调用都换新的。"""
    return f"{prefix}-{int(time.time() * 1000)}-{uuid.uuid4().hex[:12]}"


def frames(items):
    """[(type, data)] → 请求信封数组（一条一个 mid）。"""
    stamp = str(int(time.time() * 1000))
    return [{"v": 1, "mid": new_mid(), "type": t, "ts": stamp, "data": d} for t, d in items]


def request(method, url, body=None, token=None, timeout=30):
    """返回 (http_status, parsed_json_or_None, raw_text)。业务错误一律 HTTP 200 + 信封。"""
    data = None
    headers = {"Content-Type": "application/json"}
    if body is not None:
        data = json.dumps(body).encode("utf-8")
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", "replace")
            status = resp.status
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        status = e.code
    except Exception as e:  # 网络层异常也算失败证据
        return 0, None, f"{type(e).__name__}: {e}"
    try:
        parsed = json.loads(raw)
    except Exception:
        parsed = None
    return status, parsed, raw


def read_token(path):
    with open(path, "r", encoding="utf-8") as f:
        return f.read().strip()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://127.0.0.1:8080")
    ap.add_argument("--admin-token-file", default=".t9_admin_access.txt")
    ap.add_argument("--client-token-file", default=".t9_client_smoke.txt")
    ap.add_argument("--account", required=True)
    ap.add_argument("--webhook-url", default="https://httpbin.org/post")
    ap.add_argument("--messages", type=int, default=10)
    ap.add_argument("--summary-out", default="scripts/t10_acceptance_summary.json")
    ap.add_argument("--skip-webhook", action="store_true",
                    help="不连外网：跳过 C、H 两步（WEBHOOK 订阅与派发终态），记 SKIP")
    ap.add_argument("--prefix", default="t10_accept_",
                    help="验收数据的名字前缀（会话 / 消费者 / 订阅 / 批次号），缺省 t10_accept_")
    args = ap.parse_args()

    base = args.base.rstrip("/")
    admin = read_token(args.admin_token_file)
    client = read_token(args.client_token_file)

    def call(mtype, data, token=None):
        """推一条消息 → (http_status, 这一条的回执, 原文)。

        逐条回执各有自己的 code（批里只要有一条失败，外层就是 10700），所以判定一律看那一条的回执——
        它的 code / data 与旧 REST 信封同位。整批没被处理（批级校验 / 令牌无效）时没有逐条回执，
        回的就是外层信封，形状相同。
        """
        status, env, raw = request("POST", base + "/v1/push", {"messages": frames([(mtype, data)])},
                                   token=token)
        payload = (env or {}).get("data")
        replies = payload.get("replies") if isinstance(payload, dict) else None
        if replies:
            return status, replies[0], raw
        return status, env, raw

    stamp = int(time.time())
    chat = f"{args.prefix}chat_{stamp}"
    consumer_name = f"{args.prefix}consumer_{stamp}"
    suffix = f"{args.prefix}{stamp}"
    # WEBHOOK 订阅独有的 keyword（区分订阅身份，见 uk_wx_subscription_filter 注释）；
    # 每条消息正文都含该标记 → WEBHOOK 订阅同样命中全部消息
    KEYWORD_MARK = "t10accept"

    summary = {"started_at": stamp, "chat": chat, "ids": {}}

    # ---------------- A 建消费者 ----------------
    status, env, raw = call("consumer.create", {
        "name": consumer_name,
        "enable_poll": True,
        "enable_webhook": True,
        "remark": "T10-9 真机验收临时消费者",
    }, token=admin)
    data = (env or {}).get("data") or {}
    consumer_id = data.get("id")
    poll_token = data.get("poll_token")
    webhook_secret = data.get("webhook_secret")
    ok = bool(status == 200 and (env or {}).get("code") == 0 and consumer_id and poll_token and webhook_secret)
    log("A 建消费者", ok, f"code={(env or {}).get('code')} consumer_id={consumer_id} "
                          f"poll_token={'有' if poll_token else '无'} webhook_secret={'有' if webhook_secret else '无'}")
    if not ok:
        print(raw, file=sys.stderr)
        emit(summary, args)
        return 1
    summary["ids"]["consumer_id"] = consumer_id

    # ---------------- B/C 建订阅 ----------------
    # 订阅身份 = (consumer_id, filter_hash)（uk_wx_subscription_filter，设计 §2.2 防重复订阅）：
    # 同一 consumer 下**相同 filter 只能有一棵订阅**（重复创建返回既有行 + already_exists）。
    # 故 POLL / WEBHOOK / SSRF 三棵订阅必须用**互不相同的 filter**（用 keyword 区分），
    # 否则 WEBHOOK 订阅会被幂等吞成 POLL 那一棵（webhook_url 丢失、投递形式退化为 POLL）。
    status, env, raw = call("subscription.create", {
        "consumer_id": consumer_id,
        "name": suffix + "_poll",
        "filter": {"chats": [chat]},
        "delivery_mode": "POLL",
        "visible_seconds": 60,
        "max_attempts": 3,
        "backoff_base_seconds": 5,
    }, token=admin)
    data = (env or {}).get("data") or {}
    sub = data.get("subscription") or {}
    sub_poll_id = sub.get("id")
    log("B 建 POLL 订阅", status == 200 and (env or {}).get("code") == 0 and sub_poll_id is not None
        and sub.get("delivery_mode") == "POLL",
        f"code={(env or {}).get('code')} sub_id={sub_poll_id} mode={sub.get('delivery_mode')} "
        f"filter={sub.get('filter')}")

    sub_hook_id = None
    if args.skip_webhook:
        log("C 建 WEBHOOK 订阅", None, "SKIP：--skip-webhook（不连外网）")
    else:
        status, env, raw = call("subscription.create", {
            "consumer_id": consumer_id,
            "name": suffix + "_hook",
            "filter": {"chats": [chat], "keyword": KEYWORD_MARK},
            "delivery_mode": "WEBHOOK",
            "webhook_url": args.webhook_url,
            "visible_seconds": 60,
            "max_attempts": 3,
            "backoff_base_seconds": 5,
        }, token=admin)
        data = (env or {}).get("data") or {}
        sub = data.get("subscription") or {}
        sub_hook_id = sub.get("id")
        log("C 建 WEBHOOK 订阅", status == 200 and (env or {}).get("code") == 0 and sub_hook_id is not None
            and sub.get("delivery_mode") == "WEBHOOK" and sub.get("webhook_url") == args.webhook_url,
            f"code={(env or {}).get('code')} sub_id={sub_hook_id} mode={sub.get('delivery_mode')} "
            f"url={sub.get('webhook_url')}")

    summary["ids"]["sub_poll_id"] = sub_poll_id
    summary["ids"]["sub_hook_id"] = sub_hook_id

    # ---------------- D 负例：SSRF 环回必须被拦 ----------------
    status, env, raw = call("subscription.create", {
        "consumer_id": consumer_id,
        "name": suffix + "_ssrf",
        "filter": {"chats": [chat], "keyword": "ssrfprobe"},
        "delivery_mode": "WEBHOOK",
        "webhook_url": "http://127.0.0.1/ssrf-probe",     # 端口 80 合法：拦它的是环回地址，不是端口
        "visible_seconds": 60,
        "max_attempts": 3,
        "backoff_base_seconds": 5,
    }, token=admin)
    code = (env or {}).get("code")
    log("D SSRF 环回拦截", code == 10607, f"code={code} msg={(env or {}).get('message')}")

    # ---------------- E 上报一批消息（真实 ingest 入口）----------------
    def build_messages():
        items = []
        for i in range(args.messages):
            body = f"{KEYWORD_MARK} t10 accept {stamp} #{i}"
            items.append({
                "shard": "t10acc.db",
                "local_id": i + 1,
                "server_id": str(9_000_000_000 + stamp * 100 + i),
                "sort_seq": (int(time.time()) + i) * 1000,
                "create_time_raw": int(time.time()) + i,
                "type_code": "1",
                "type_name": "TEXT",
                "sender_username": "t10_accept_sender",
                "body": body,
                "content_sha256": hashlib.sha256(body.encode("utf-8")).hexdigest(),
                "is_revoked": False,
            })
        return items

    messages = build_messages()
    report = {
        "account": args.account,
        "batch_ref": suffix + "_batch1",
        "chats": [{"chat_username": chat, "messages": messages}],
    }
    status, env, raw = call("message.report", report, token=client)
    data = (env or {}).get("data") or {}
    results = data.get("results") or []
    # 结果码字段是 action（契约三值 inserted|merged|unchanged），不是布尔 inserted
    inserted = sum(1 for r in results if r.get("action") == "inserted")
    log("E 上报消息（ingest 触发订阅）", status == 200 and (env or {}).get("code") == 0 and inserted == args.messages,
        f"code={(env or {}).get('code')} msg={(env or {}).get('message')} "
        f"results={len(results)} inserted={inserted}/{args.messages}")
    if (env or {}).get("code") in (10201, 10205, 10208):
        print("  ↳ client 令牌已失效：请先跑 `bash scripts/t10_deploy_accept.sh mint-client`", file=sys.stderr)

    # ---------------- F 重复上报：不得新增投递行 ----------------
    def delivery_count(sub_id):
        st, ev, rw = call("delivery.list", {"subscription_id": sub_id, "page": 1, "page_size": 100},
                          token=admin)
        d = (ev or {}).get("data") or {}
        return int(d.get("total") or 0)      # 接口里的 Long 一律落 String

    # 先等首报的投递行出来（匹配器快照由调度器每 30 秒刷新），再报第二遍：
    # 否则「前」的计数可能赶在首报匹配之前，首报的投递行会被误判成「重复上报新增」
    deadline = time.time() + 45
    while time.time() < deadline and delivery_count(sub_poll_id) < args.messages:
        time.sleep(1.0)
    poll_total_before = delivery_count(sub_poll_id)
    hook_total_before = delivery_count(sub_hook_id) if sub_hook_id else 0     # 跳过 WEBHOOK 时没有这棵订阅

    report2 = dict(report)
    report2["batch_ref"] = suffix + "_batch2"
    status, env, raw = call("message.report", report2, token=client)
    data = (env or {}).get("data") or {}
    results2 = data.get("results") or []
    inserted2 = sum(1 for r in results2 if r.get("action") == "inserted")
    time.sleep(1.5)
    poll_total_after = delivery_count(sub_poll_id)
    hook_total_after = delivery_count(sub_hook_id) if sub_hook_id else 0
    log("F 重复上报不新增投递", inserted2 == 0 and poll_total_after == poll_total_before
        and hook_total_after == hook_total_before,
        f"二次 inserted={inserted2} poll {poll_total_before}->{poll_total_after} hook {hook_total_before}->{hook_total_after}")

    # ---------------- G POLL 拉取 + ack ----------------
    # delivery 流按消费者下发（消费者名下只有 B 那一棵 POLL 订阅）：每条下发消息的 data 是
    # {delivery_id, lease_id, attempt, message, …}。长轮询 wait_ms=5s，匹配器快照由调度器每 30 秒刷新。
    def pull(wait_ms, limit=50):
        return request("POST", base + "/v1/pull", {"stream": "delivery", "limit": limit, "wait_ms": wait_ms},
                       token=poll_token)

    deadline = time.time() + 45
    pulled = []
    while time.time() < deadline:
        st, ev, _rw = pull(5000)
        d = (ev or {}).get("data") or {}
        pulled.extend(d.get("messages") or [])     # 分几次长轮询才到齐的要累加（租约期内不会重复下发）
        if len(pulled) >= args.messages:
            break
        time.sleep(0.5)
    lease_until = ((pulled[0].get("data") or {}).get("lease_until") if pulled else None)
    log("G1 POLL 拉取", len(pulled) == args.messages,
        f"拉到 {len(pulled)}/{args.messages} 条（lease_until={lease_until}）")

    ack_items = [{"delivery_id": (it.get("data") or {}).get("delivery_id"),
                  "lease_id": (it.get("data") or {}).get("lease_id")} for it in pulled]
    # ack 不再是「一批一个信封」：逐条 delivery.report，每条回执各有自己的 code
    st, ev, rw = request("POST", base + "/v1/push", {"messages": frames(
        [("delivery.report", dict(item, outcome="ack")) for item in ack_items])}, token=poll_token)
    replies = ((ev or {}).get("data") or {}).get("replies") or []
    ok_count = sum(1 for r in replies if r.get("code") == 0)
    log("G2 POLL ack", (ev or {}).get("code") == 0 and ok_count == len(ack_items),
        f"code={(ev or {}).get('code')} 成功 {ok_count}/{len(ack_items)}")

    # ---------------- H WEBHOOK 派发终态 ----------------
    if args.skip_webhook:
        log("H WEBHOOK 派发", None, "SKIP：--skip-webhook（不连外网）")
    else:
        deadline = time.time() + 60
        hook_rows = []
        while time.time() < deadline:
            st, ev, rw = call("delivery.list", {"subscription_id": sub_hook_id, "page": 1, "page_size": 100},
                              token=admin)
            d = (ev or {}).get("data") or {}
            rows = (d.get("list") or d.get("records") or [])
            hook_rows = rows
            if rows and all(r.get("status") == "DELIVERED" for r in rows) and len(rows) >= args.messages:
                break
            time.sleep(1.0)
        delivered = [r for r in hook_rows if r.get("status") == "DELIVERED"]
        codes = {r.get("response_code") for r in delivered}
        log("H WEBHOOK 派发", len(delivered) == args.messages and codes == {200},
            f"DELIVERED={len(delivered)}/{args.messages} response_code={sorted(codes, key=str)} "
            f"其它状态={[r.get('status') for r in hook_rows if r.get('status') != 'DELIVERED'][:3]}")

    # ---------------- I 性能：50 并发 + 10 QPS 持续 ----------------
    def one_pull(_):
        st, ev, _rw = pull(0)
        return (st, (ev or {}).get("code"))

    t0 = time.time()
    with concurrent.futures.ThreadPoolExecutor(max_workers=50) as pool:
        res = list(pool.map(one_pull, range(50)))
    elapsed = time.time() - t0
    qps = 50 / elapsed if elapsed > 0 else 0
    bad = [r for r in res if r[0] != 200 or r[1] != 0]
    log("I1 50 并发拉取", not bad and qps >= 10,
        f"耗时 {elapsed:.2f}s → {qps:.1f} QPS；非零信封 {len(bad)} 条")

    t0 = time.time()
    sent = 0
    errs = 0
    codes_seen = set()
    while time.time() - t0 < 5.0:
        target = t0 + sent / 10.0
        now = time.time()
        if target > now:
            time.sleep(target - now)
        st, code = one_pull(sent)
        codes_seen.add(code)
        if st != 200 or code != 0:
            errs += 1
        sent += 1
    sustained = sent / (time.time() - t0)
    log("I2 10 QPS 持续 5 秒", errs == 0 and sustained >= 10,
        f"发出 {sent} 请求 / {time.time() - t0:.2f}s = {sustained:.1f} QPS，失败 {errs}，信封码 {sorted(codes_seen, key=str)}")

    # ---------------- 清理（软删；物理清理由 driver 脚本执行）----------------
    for sid in (sub_poll_id, sub_hook_id):
        call("subscription.delete", {"subscription_id": sid}, token=admin)
    call("consumer.delete", {"consumer_id": consumer_id}, token=admin)

    summary["results"] = STEP_LOG
    summary["failed"] = FAILURES
    emit(summary, args)
    return 1 if FAILURES else 0


def emit(summary, args):
    path = args.summary_out
    try:
        with open(path, "w", encoding="utf-8") as f:
            json.dump(summary, f, ensure_ascii=False, indent=2)
        print(f"\n--- summary 已写 {path} ---")
    except Exception as e:
        print(f"summary 写入失败: {e}", file=sys.stderr)
    skipped = [s["step"] for s in STEP_LOG if s["ok"] is None]
    if FAILURES:
        print(f"\n=== 验收失败 {len(FAILURES)} 项 ===")
        for f in FAILURES:
            print(" - " + f)
    elif skipped:
        print(f"\n=== 跑过的都通过；跳过 {len(skipped)} 步（{'、'.join(skipped)}）——这几步这次没有验证 ===")
    else:
        print("\n=== 验收全过 ===")


if __name__ == "__main__":
    sys.exit(main())
