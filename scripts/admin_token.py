#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""admin_token.py —— 取一枚可用的 admin access token（过期自动用 refresh 轮换并落盘）。

用法：
  python scripts/admin_token.py            # 打印 token（供 curl / 脚本用）
  python scripts/admin_token.py --url ...  # 指定服务端地址

令牌怎么用：请求头 Authorization: Bearer <本输出>，调消息化接口
  curl -s http://127.0.0.1:8080/v1/push -H "Authorization: Bearer $(python scripts/admin_token.py)" \\
       -H "Content-Type: application/json" \\
       -d '{"messages":[{"v":1,"mid":"demo-1","type":"account.list","ts":1,"data":{"page":1,"page_size":5}}]}'
Actuator（/actuator/health、/actuator/metrics）同样认它。

注意：refresh 是一次性凭据，本脚本与 auto_reply_demo.py 共享同一对令牌文件，
谁过期谁轮换，不会互相破坏；两进程同时过期并发轮换的理论窗口可忽略。
（旧 REST 同步接口已于 2026-12-03 拆除，Swagger UI 里只剩 blob 字节通道，不再需要 Authorize。）
"""

import argparse
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from msg_api import MessageApi, rotate_tokens  # noqa: E402

ROOT = Path(__file__).resolve().parent.parent


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://127.0.0.1:8080")
    ap.add_argument("--url", dest="base", help="同 --base（保留旧参数名）")
    ap.add_argument("--access", default=str(ROOT / ".t11_admin_access.txt"))
    ap.add_argument("--refresh", default=str(ROOT / ".t11_admin_refresh.txt"))
    a = ap.parse_args()
    access = Path(a.access).read_text(encoding="utf-8").strip()
    refresh = Path(a.refresh).read_text(encoding="utf-8").strip()

    api = MessageApi(a.base, timeout=10)
    try:
        probe = api.one("account.list", {"page": 1, "page_size": 1}, access)
    except OSError as e:                      # URLError 是 OSError 的子类：服务端没起 / 地址不通
        raise SystemExit(f"连不上服务端 {a.base}：{e}")
    # 10200 未提供 / 10201 闲置超时或已过期 / 10205 同主体在别处签了令牌 / 10208 已吊销 → 都轮换
    if probe.get("code") in (10200, 10201, 10205, 10208):
        try:
            access, refresh = rotate_tokens(api, refresh)
        except RuntimeError as e:               # refresh 已被消费 / 整族撤销：一句话，不甩堆栈
            raise SystemExit(e)
        Path(a.access).write_text(access, encoding="utf-8")
        Path(a.refresh).write_text(refresh, encoding="utf-8")
        print("# access 已过期，refresh 轮换成功，新令牌对已落盘", file=sys.stderr)
    elif probe.get("code") != 0:
        raise SystemExit("探测 admin 令牌失败：code=%s %s trace_id=%s" % (
            probe.get("code"), probe.get("message"), probe.get("trace_id")))
    print(access)


if __name__ == "__main__":
    main()
