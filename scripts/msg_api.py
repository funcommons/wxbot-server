#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""msg_api.py —— 仓库脚本共用的消息化接口客户端（只用标准库，免装依赖）。

服务端对外的入口只有这几样（旧 REST 同步接口已于 2026-12-03 拆除，原路由一律 404）：
  POST /v1/push                  推送一批请求消息（信封 {v, mid, type, ts, data}），逐条回执
  POST /v1/pull                  拉取一个流（client: task / consumer: delivery / admin: event）
  PUT、GET /v1/blobs/{sha256}    字节通道（大附件；小文件也可走 blob.put / blob.get）

用法（同目录的脚本直接 import）：
    from msg_api import MessageApi
    api = MessageApi("http://127.0.0.1:8080")
    code, data, reply = api.call_type("account.list", {"page": 1, "page_size": 20}, admin_access)
    if code != 0:
        raise SystemExit(f"account.list 失败 code={code} {reply.get('message')} trace_id={reply.get('trace_id')}")

几条口径：
  * mid 是幂等键：同 mid 的重发取回第一次的结果（一次性凭据如 poll_token 因此可恢复）。每次新的调用用新 mid。
  * 每条回执各有自己的 code：批里一条失败不影响其它条；整批被拒（10101 / 10102 / 10200）时外层 code 即原因。
  * 令牌只放在 Authorization 头里；本模块从不打印令牌，报错信息里只带 trace_id。
"""

import json
import time
import urllib.error
import urllib.request
import uuid


def new_mid(prefix="py"):
    """客户端消息 id：进程内唯一即可（服务端只要求非空、限长）。"""
    return "%s-%d-%s" % (prefix, int(time.time() * 1000), uuid.uuid4().hex[:12])


class MessageApi:
    def __init__(self, base, timeout=20):
        self.base = base.rstrip("/")
        self.timeout = timeout

    # ------------------------------------------------------------------ 传输

    def call(self, method, path, body=None, auth=None, timeout=None):
        """发一个请求并按 JSON 信封读回；路由层错误（404 等）读不出信封时折成 {code: -HTTP, message}。"""
        data = None if body is None else json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers = {"Accept": "application/json"}
        if data is not None:
            headers["Content-Type"] = "application/json"
        if auth:
            headers["Authorization"] = "Bearer " + auth
        req = urllib.request.Request(self.base + path, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=timeout or self.timeout) as resp:
                return json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            raw = e.read().decode("utf-8", "replace")
            try:
                return json.loads(raw)
            except ValueError:
                return {"code": -e.code, "message": "HTTP %d: %s" % (e.code, raw[:200]), "data": None}

    # ------------------------------------------------------------------ 推送

    def push(self, frames, auth=None):
        """frames: [(type, data)] → 外层信封。一条一个新 mid；auth 缺省 = 不带令牌（只有 auth.register 用得上）。"""
        stamp = str(int(time.time() * 1000))
        return self.call("POST", "/v1/push", {"messages": [
            {"v": 1, "mid": new_mid(), "type": t, "ts": stamp, "data": d} for t, d in frames]}, auth)

    def one(self, mtype, data, auth=None):
        """单条 push → 这一条的回执 {code, message, data, error?, trace_id}。整批被拒时回外层信封（同形状）。"""
        env = self.push([(mtype, data)], auth)
        payload = env.get("data")
        if isinstance(payload, dict) and isinstance(payload.get("replies"), list) and payload["replies"]:
            return payload["replies"][0]
        return {"code": env.get("code"), "message": env.get("message"), "data": None,
                "trace_id": env.get("trace_id")}

    def call_type(self, mtype, data, auth=None):
        """旧脚本里的 `code, data, env = client.call(...)` 同款三件套：(回执 code, 回执 data, 整条回执)。"""
        reply = self.one(mtype, data, auth)
        return reply.get("code"), reply.get("data"), reply

    # ------------------------------------------------------------------ 拉取

    def pull(self, auth, stream, wait_ms=0, limit=None):
        """拉一个流 → 外层信封；下发消息在 data.messages[]，每条的 data 是该流的载荷。"""
        body = {"stream": stream, "wait_ms": wait_ms}
        if limit is not None:
            body["limit"] = limit
        return self.call("POST", "/v1/pull", body, auth)

    def pull_items(self, auth, stream, wait_ms=0, limit=None):
        """拉一个流 → [每条下发消息自己的 data]。拉取失败抛 RuntimeError（带 code / trace_id，不带令牌）。"""
        env = self.pull(auth, stream, wait_ms, limit)
        code = env.get("code")
        if code != 0:
            raise RuntimeError("拉取 %s 失败 code=%s %s trace_id=%s" % (
                stream, code, env.get("message"), env.get("trace_id")))
        return [(m or {}).get("data") or {} for m in (env.get("data") or {}).get("messages") or []]

    # ------------------------------------------------------------------ 续期

    def refresh(self, refresh_token):
        """用 client / admin 的 refresh 令牌换一对新令牌（一次性：旧的随即作废，复用会撤销整族）。"""
        return self.one("auth.refresh", {"refresh_token": refresh_token}, refresh_token)


def rotate_tokens(api, refresh_token):
    """access 失效后用 refresh 轮换 → (新 access, 新 refresh)。失败抛 RuntimeError（文案里不带令牌）。"""
    reply = api.refresh(refresh_token)
    data = reply.get("data") or {}
    if reply.get("code") != 0 or not data.get("access_token") or not data.get("refresh_token"):
        raise RuntimeError("refresh 轮换失败 code=%s %s trace_id=%s——refresh 可能已被消费 / 整族撤销，"
                           "请重新签发" % (reply.get("code"), reply.get("message"), reply.get("trace_id")))
    return data["access_token"], data["refresh_token"]
