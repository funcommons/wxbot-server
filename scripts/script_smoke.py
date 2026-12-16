#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""script_smoke.py —— scripts/ 下各脚本的自检：每个脚本、每条分支真的跑一遍（服务端要已启动）。

  1 msg_api.py             共用客户端的每个函数
  2 admin_token.py         四条真路径 + 「轮换成功」（桩传输）
  3 t10_acceptance.py      --skip-webhook --prefix msge2e_t10_：9 步 PASS，C / H 两步 SKIP
  4 auto_reply_demo.py     setup / once 两个子命令 + 各个函数的每条分支
  5 t10_webhook_proof.py   它用到的那几种调用的回执形状（整脚本要代理 + recorder，不在这里跑）
  6 t10_deploy_accept.sh   mint-client 里嵌的那段 curl + python（输出改到临时文件）
  7 各脚本的 --help

令牌文件、账号、消费者 / 订阅 / 会话全用一次性前缀（msge2e_ / wxid_msge2e_），收尾软删；物理行由
admin-ui/scripts/msg-check-cleanup.sql 按前缀清。不打印任何令牌；不碰本机 helper 与真实账号；不往外网发任何请求。
SEND_MESSAGE 只建在一次性账号名下——没有任何 helper 持有这个账号的令牌，任务永远不会被认领，建完即取消。
「access 失效 → refresh 轮换成功」用桩传输测：动态 admin 令牌对只能由 bootstrap 的种子签出，拿不到一次性的，
不去动仓库根目录里那几份真实令牌文件。

  python scripts/script_smoke.py                 # 约 3 分钟（要等匹配器快照与长轮询）

退出码：0 = 全过；1 = 有失败项。
"""
import contextlib
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / 'scripts'))
from msg_api import MessageApi, new_mid, rotate_tokens  # noqa: E402
import auto_reply_demo as demo  # noqa: E402

BASE = os.environ.get('WXUW_BASE', 'http://127.0.0.1:8080')
STATIC = os.environ.get('WXUW_ADMIN_UI_TOKEN') or 'wxbot-admin-2026'

PASS = FAIL = 0
SECRETS = []                 # 本脚本签到过的令牌：失败回显前逐个打码
SUBS, CONS = [], []          # 建过的订阅 / 消费者 id，收尾软删


try:
    # 输出被重定向 / 后台跑的时候，Windows 上 Python 的标准输出会退回本地编码（GBK）：遇到编不了的字符别崩，用替代符
    sys.stdout.reconfigure(errors='replace')
except (AttributeError, ValueError):
    pass

# 这个脚本到处按 UTF-8 解码子进程的输出、比对中文文案；而没有控制台的时候，Windows 上的 Python（包括
# t10_deploy_accept.sh 里内嵌的那一段）会退回本地编码（GBK）输出——2026-12-14 在后台跑回归时因此假失败。
# 脚本自己进 UTF-8 模式，并传给所有子进程，不依赖调用方设 PYTHONUTF8
os.environ['PYTHONIOENCODING'] = 'utf-8'
os.environ['PYTHONUTF8'] = '1'


def say(msg=''):
    print(msg, flush=True)


def scrub(text):
    for s in SECRETS:
        if s and len(s) >= 8:
            text = text.replace(s, '<token>')
    return re.sub(r'eyJ[A-Za-z0-9_\-]+(?:\.[A-Za-z0-9_\-]+)+', '<jwt>', text)


def check(cond, msg, detail=''):
    global PASS, FAIL
    if cond:
        PASS += 1
        say('PASS  ' + msg)
    else:
        FAIL += 1
        say('FAIL  ' + msg)
        if detail:
            say('      ' + scrub(' | '.join(x.strip() for x in detail.splitlines() if x.strip()))[:600])


api = MessageApi(BASE, timeout=60)
run = int(time.time())
acc = 'wxid_msge2e_scr_%d' % run        # 一次性账号：没有任何 helper 用它，名下的任务永远不会被认领
acc2 = 'wxid_msge2e_t10acc_%d' % run    # t10_acceptance.py 用
tmp = Path(tempfile.mkdtemp(prefix='wxbot-script-smoke-'))


def must(mtype, data, auth=STATIC):
    """推一条，不成功就停（msg_api.MessageApi 没有 must：仓库脚本都用 one / call_type 自己判）。"""
    reply = api.one(mtype, data, auth)
    if reply.get('code') != 0:
        raise SystemExit('%s 没成功：code=%s %s trace_id=%s' % (
            mtype, reply.get('code'), reply.get('message'), reply.get('trace_id')))
    return reply.get('data') or {}


def write(name, text):
    p = tmp / name
    p.write_text(text, encoding='utf-8')
    return str(p)


def run_py(script, *args):
    r = subprocess.run([sys.executable, str(ROOT / 'scripts' / script), *args],
                       capture_output=True, text=True, encoding='utf-8', errors='replace')
    return r.returncode, r.stdout, r.stderr


def report(access, chat, body, local_id=1, shard='msge2e_scr.db'):
    """给一次性账号上报一条文本消息（走真实 message.report 入口）。"""
    return api.one('message.report', {
        'account': acc, 'batch_ref': 'msge2e_scr_%d_%d' % (run, local_id),
        'chats': [{'chat_username': chat, 'messages': [{
            'shard': shard, 'local_id': local_id, 'server_id': str(8_200_000_000 + run * 10 + local_id),
            'sort_seq': int(time.time()) * 1000, 'create_time_raw': int(time.time()),
            'type_code': '1', 'type_name': 'TEXT', 'sender_username': 'msge2e_scr_sender',
            'body': body, 'content_sha256': hashlib.sha256(body.encode('utf-8')).hexdigest(),
            'is_revoked': False}]}]}, access)


def task_row(task_id):
    return next((r for r in must('task.list', {'account': acc, 'page': 1, 'page_size': 50}).get('list') or []
                 if str(r.get('id')) == str(task_id)), None)


def tasks_for(chat):
    """SEND_MESSAGE 的目标在 payload 里（任务行的 target 是通配 *）。"""
    return [r for r in must('task.list', {'account': acc, 'page': 1, 'page_size': 50}).get('list') or []
            if (r.get('payload') or {}).get('chat_username') == chat]


try:
    # ================================================================ 1 msg_api.MessageApi
    say('-- 1 msg_api.py --')
    check(new_mid() != new_mid() and new_mid().startswith('py-'), 'new_mid：每次都不同')
    code, data, reply = api.call_type('account.list', {'page': 1, 'page_size': 1}, STATIC)
    check(code == 0 and isinstance(data.get('list'), list) and reply.get('trace_id'),
          'call_type：(code, data, 整条回执) 三件套')
    env = api.call('GET', '/v1/accounts')
    check(isinstance(env, dict) and env.get('code') == 10400, 'call：旧路由 GET /v1/accounts → 10400「请求资源不存在」')
    env = api.push([('account.list', {'page': 1, 'page_size': 1}), ('status.get', {})], STATIC)
    check(env.get('code') == 0 and len((env.get('data') or {}).get('replies') or []) == 2, 'push：一批两条 → 等长同序回执')
    reply = api.one('subscription.create', {'name': 'x'})            # 缺 consumer_id
    check(reply.get('code') != 0 and reply.get('data') is None and bool(reply.get('trace_id')),
          'one：单条失败时回的是这一条的回执（code=%s）' % reply.get('code'))
    env = api.pull('not-a-token', 'task', wait_ms=0)
    check(env.get('code') == 10300, 'pull：坏令牌 → code=%s' % env.get('code'))
    try:
        api.pull_items('not-a-token', 'task', wait_ms=0)
        raised = ''
    except RuntimeError as e:
        raised = str(e)
    check(raised.startswith('拉取 task 失败') and 'not-a-token' not in raised, 'pull_items：拉取失败抛 RuntimeError，文案不带令牌')

    must('account.create', {'account': acc, 'wxid': 'wxid_msge2e_scr_%d' % run, 'hostname': 'script-smoke'})
    pair = must('token.issue', {'account': acc, 'ttl_seconds': 3600})
    A0, R0 = pair['access_token'], pair['refresh_token']
    SECRETS += [A0, R0]
    check(bool(A0) and bool(R0) and bool(pair.get('expires_at')), 'token.issue 回令牌对')
    check(api.pull(A0, 'task', wait_ms=0).get('code') == 0, '签出的 client 令牌能拉 task 流')
    check(api.pull_items(A0, 'task', wait_ms=0) == [], 'pull_items：空流 → []')
    A1, R1 = rotate_tokens(api, R0)
    SECRETS += [A1, R1]
    check(bool(A1) and bool(R1) and api.pull(A1, 'task', wait_ms=0).get('code') == 0, 'rotate_tokens：新 access 可用')
    again = api.refresh(R0)
    check(again.get('code') in (10210, 10211, 10212), 'refresh：旧 refresh 复用 → code=%s（整族撤销）' % again.get('code'))
    try:
        rotate_tokens(api, R1)
        raised = ''
    except RuntimeError as e:
        raised = str(e)
    check(raised.startswith('refresh 轮换失败') and R1 not in raised, 'rotate_tokens：整族已撤销 → RuntimeError，文案不带令牌')
    pair2 = must('token.issue', {'account': acc, 'ttl_seconds': 3600})
    valid_access = pair2['access_token']                    # 本账号此后一直有效的那一枚
    SECRETS += [valid_access, pair2.get('refresh_token') or '']

    # ================================================================ 2 admin_token.py
    say('-- 2 admin_token.py --')
    rc, out, err = run_py('admin_token.py', '--base', BASE, '--access', write('dead.a', A1), '--refresh', write('dead.r', R1))
    check(rc != 0 and '轮换失败' in err and 'Traceback' not in err, 'access 已失效 + refresh 已作废 → 一句话报错退出',
          'rc=%d %s' % (rc, err))
    rc, out, err = run_py('admin_token.py', '--base', BASE, '--access', write('client.a', valid_access), '--refresh', write('x.r', 'x'))
    check(rc != 0 and '探测 admin 令牌失败' in err and 'Traceback' not in err, 'client 令牌当不了 admin → 探测失败', 'rc=%d %s' % (rc, err))
    rc, out, err = run_py('admin_token.py', '--base', BASE, '--access', write('static.a', STATIC), '--refresh', write('x.r', 'x'))
    check(rc == 0 and out.strip() == STATIC and err.strip() == '', '有效令牌：原样输出、不轮换', 'rc=%d %s' % (rc, err))
    rc, out, err = run_py('admin_token.py', '--url', 'http://127.0.0.1:9', '--access', write('static.a', STATIC), '--refresh', write('x.r', 'x'))
    check(rc != 0 and '连不上服务端' in err and 'Traceback' not in err, '服务端不通（--url 是 --base 的别名）→ 一句话', 'rc=%d %s' % (rc, err))

    import admin_token as at                                   # 轮换成功那条：桩传输
    stub = {'n': 0, 'refresh': ''}

    class StubApi:
        def __init__(self, base, timeout=20):
            pass

        def one(self, mtype, data, auth):
            stub['n'] += 1
            return {'code': 10208, 'message': '令牌已注销'} if auth == 'stale-access' else {'code': 0, 'data': {'list': []}}

        def refresh(self, refresh_token):
            stub['refresh'] = refresh_token
            return {'code': 0, 'data': {'access_token': 'rotated-access', 'refresh_token': 'rotated-refresh'}}
    real_api, at.MessageApi = at.MessageApi, StubApi
    a_file, r_file = write('rot.a', 'stale-access'), write('rot.r', 'the-refresh')
    argv, buf = sys.argv, io.StringIO()
    try:
        sys.argv = ['admin_token.py', '--access', a_file, '--refresh', r_file]
        with contextlib.redirect_stdout(buf):
            at.main()
        rc_stub = 0
    except SystemExit as e:
        rc_stub = e.code
    finally:
        sys.argv, at.MessageApi = argv, real_api
    check(rc_stub == 0 and stub['n'] == 1 and stub['refresh'] == 'the-refresh' and buf.getvalue().strip() == 'rotated-access'
          and Path(a_file).read_text(encoding='utf-8') == 'rotated-access'
          and Path(r_file).read_text(encoding='utf-8') == 'rotated-refresh',
          'access 已失效 + refresh 有效 → 轮换一次、新对落盘、新 access 输出（桩传输；轮换后不再探测）')

    # ================================================================ 3 t10_acceptance.py
    say('-- 3 t10_acceptance.py --skip-webhook（不连外网）--')
    must('account.create', {'account': acc2, 'hostname': 'script-smoke'})
    client_token = must('token.issue', {'account': acc2, 'ttl_seconds': 3600})['access_token']
    SECRETS.append(client_token)
    summary = tmp / 't10_summary.json'
    t0 = time.time()
    rc, out, err = run_py('t10_acceptance.py', '--base', BASE, '--account', acc2,
                          '--admin-token-file', write('t10_admin.txt', STATIC),
                          '--client-token-file', write('t10_client.txt', client_token),
                          '--summary-out', str(summary), '--skip-webhook', '--prefix', 'msge2e_t10_')
    results = {}
    if summary.exists():
        results = {r['step']: r['ok'] for r in json.loads(summary.read_text(encoding='utf-8')).get('results') or []}
    skipped = sorted(k for k, v in results.items() if v is None)
    passed = sorted(k for k, v in results.items() if v is True)
    check(rc == 0 and err.strip() == '', 't10_acceptance.py 跑完 rc=%d（%.0f 秒）' % (rc, time.time() - t0), out + err)
    check(skipped == ['C 建 WEBHOOK 订阅', 'H WEBHOOK 派发'], '只有 C、H 两步记 SKIP（没有算通过）：%s' % skipped, out)
    check(len(passed) == 9 and len(results) == 11, '其余 9 步全 PASS：%s' % ' / '.join(passed), out)
    for line in out.splitlines():
        if line.startswith(('[PASS] D', '[PASS] F', '[PASS] G', '[PASS] I', '[FAIL]')):
            say('      ' + line)

    # ================================================================ 4 auto_reply_demo.py
    say('-- 4 auto_reply_demo.py --')
    a_access, a_refresh = write('demo_access.txt', STATIC), write('demo_refresh.txt', 'x')
    state_file = tmp / 'demo_state.json'
    # 触发词每次唯一：demo 的订阅只按关键字匹配、不分账号——用 "1" 会把别的账号（含真实账号）的消息也拉进来
    trigger = 'msge2e_go_%d' % run
    demo_args = ['--base', BASE, '--prefix', 'msge2e_demo_', '--account', acc, '--match', trigger,
                 '--state-file', str(state_file), '--admin-access', a_access, '--admin-refresh', a_refresh]
    rc, out, err = run_py('auto_reply_demo.py', 'setup', *demo_args)
    st = json.loads(state_file.read_text(encoding='utf-8')) if state_file.exists() else {}
    check(rc == 0 and bool(st.get('consumer_id')) and bool(st.get('subscription_id')) and bool(st.get('poll_token'))
          and (st.get('poll_token') or 'x') not in out + err, 'setup：消费者 + POLL 订阅，凭据落 state 文件，输出里没有令牌',
          'rc=%d %s' % (rc, out + err))
    CONS.append(st.get('consumer_id'))
    SUBS.append(st.get('subscription_id'))
    SECRETS.append(st.get('poll_token') or '')

    chat = 'msge2e_demo_chat_%d' % run
    check(report(valid_access, chat, trigger).get('code') == 0, '上报一条正文恰好是触发词的消息')
    once = ['auto_reply_demo.py', 'once', '--interval', '30', *demo_args]
    got, out = None, ''
    for _ in range(3):                           # 新订阅要等匹配器快照（每 30 秒刷新）才生效
        rc, out, err = run_py(*once)
        hit = re.search(r'建任务 id=(\d+)', out)
        if hit:
            got = hit.group(1)
            break
    row = task_row(got) if got else None
    check(got is not None and rc == 0 and "body='%s'" % trigger in out and '[ack] 1 条 → 失败 0 条' in out
          and row.get('status') == 'PENDING' and row.get('account') == acc and row.get('attempts') == 0
          and (row.get('payload') or {}).get('chat_username') == chat,
          'once：拉到投递 → 命中 → 在一次性账号名下建 SEND_MESSAGE → ack（任务 #%s，PENDING、没人认领）' % got,
          out + (err or ''))
    must('task.cancel', {'task_id': got})
    rc, out, err = run_py(*once)
    check(rc == 0 and '[收到]' not in out and '[提交]' not in out,
          'once：没有新投递时空手（长轮询到点）正常退出 rc=%d' % rc, out)

    class A:
        pass

    a = A()
    a.match, a.reply, a.account, a.interval = trigger, '好的', acc, 30
    a.state_file = str(state_file)
    admin = demo.AdminAuth(api, a_access, a_refresh)
    chat2 = 'msge2e_demo_chat2_%d' % run
    watched = {}
    check(demo.submit_reply_task(admin, acc, chat2, trigger, '好的', watched) == 'ack' and len(watched) == 1,
          'submit_reply_task：成功路径（payload 是对象）')
    t2 = next(iter(watched))
    check(demo.submit_reply_task(admin, acc, chat2, trigger, '好的', watched) == 'ack' and len(watched) == 1
          and len(tasks_for(chat2)) == 1,
          'submit_reply_task：同会话已有在途任务 → 跳过并 ack，没有建出第二条')
    check(demo.submit_reply_task(admin, acc, '1abc', trigger, '好的', {}) == 'ack', 'submit_reply_task：目标形态被服务端拒绝（10102）→ ack')
    check(demo.submit_reply_task(admin, 'wxid_msge2e_nobody_%d' % run, chat2, trigger, '好的', {}) == 'nack',
          'submit_reply_task：账号不存在 → nack')
    must('task.cancel', {'task_id': t2})
    demo.watch_tasks(admin, acc, watched)
    check(watched == {}, 'watch_tasks：到终态后不再追')

    near = 'x %s y' % trigger                     # 含关键字（子串命中）但正文不等于触发词
    check(report(valid_access, 'msge2e_demo_chat3_%d' % run, near, local_id=3).get('code') == 0,
          '上报一条「含触发词、但不等于触发词」的消息')
    got21 = demo.poll_round(api, a, watched, admin)
    check(got21 == 1 and watched == {}, 'poll_round：命中订阅关键字但正文不是触发词 → 只 ack，不建任务')
    good_state, a.state_file = a.state_file, write('bad_state.json', json.dumps(dict(st, poll_token='not-a-token')))
    check(demo.poll_round(api, a, {}, admin) == -1, 'poll_round：拉取失败 → -1')
    a.state_file = good_state

    class StubApi2:
        def __init__(self):
            self.seen = []

        def call_type(self, mtype, data, auth):
            self.seen.append(auth)
            return (10208, None, {}) if auth == 'stale' else (0, {'id': 1}, {})

        def refresh(self, refresh_token):
            ok = refresh_token == 'refresh-ok'
            return {'code': 0, 'data': {'access_token': 'fresh', 'refresh_token': 'fresh-r'}} if ok else {'code': 10211}
    stub2 = StubApi2()
    s_access, s_refresh = write('adm.a', 'stale'), write('adm.r', 'refresh-ok')
    code, data, _ = demo.AdminAuth(stub2, s_access, s_refresh).call_type('consumer.create', {})
    check(code == 0 and stub2.seen == ['stale', 'fresh'] and Path(s_access).read_text(encoding='utf-8') == 'fresh'
          and Path(s_refresh).read_text(encoding='utf-8') == 'fresh-r',
          'AdminAuth.call_type：access 失效 → rotate_tokens → 新对落盘 → 重发成功（桩传输）')

    # ================================================================ 5 t10_webhook_proof.py 用到的那几种调用
    say('-- 5 t10_webhook_proof.py 用到的调用（整脚本要代理 + recorder，没有跑）--')
    con = must('consumer.create', {'name': 'msge2e_hook_cons_%d' % run, 'enable_poll': False, 'enable_webhook': True})
    CONS.append(con.get('id'))
    check(bool(con.get('webhook_secret')) and not con.get('poll_token'), 'consumer.create（只要 WEBHOOK）：出 secret、不出 poll_token')
    sub = must('subscription.create', {
        'consumer_id': con['id'], 'name': 'msge2e_hook_sub_%d' % run,
        'filter': {'chats': ['msge2e_hook_chat_%d' % run]}, 'delivery_mode': 'WEBHOOK',
        'webhook_url': 'https://httpbin.org/post', 'visible_seconds': 60, 'max_attempts': 3,
        'backoff_base_seconds': 5}).get('subscription') or {}
    SUBS.append(sub.get('id'))
    check(sub.get('delivery_mode') == 'WEBHOOK' and sub.get('webhook_url') == 'https://httpbin.org/post',
          'subscription.create（WEBHOOK）：回执带 delivery_mode / webhook_url')
    left = must('delivery.list', {'subscription_id': sub.get('id'), 'page': 1, 'page_size': 10})
    check(int(left.get('total') or 0) == 0, '这棵订阅下没有任何投递行——没有上报消息，服务端不会往外网发请求')

    # ================================================================ 6 t10_deploy_accept.sh mint-client 里嵌的那段
    say('-- 6 t10_deploy_accept.sh mint-client 里的 curl + 内嵌 python --')
    shell = (ROOT / 'scripts' / 't10_deploy_accept.sh').read_text(encoding='utf-8')
    hit = re.search(r'-c "\n(.*?)\n\s*" \|\| fail "client 令牌签发失败"', shell, re.S)
    snippet = hit.group(1) if hit else ''
    check(bool(snippet) and "'.t10_client_token.txt'" in snippet, '从脚本里取出了内嵌的 python 段')
    out_file = str(tmp / 'minted.txt')

    def mint(account):
        now_ms = int(time.time() * 1000)
        payload = json.dumps({'messages': [{'v': 1, 'mid': 'mint-%d-smoke' % now_ms, 'type': 'token.issue',
                                            'ts': str(now_ms), 'data': {'account': account}}]})
        curl = subprocess.run(['curl', '-s', '--max-time', '15', '-X', 'POST', BASE + '/v1/push',
                               '-H', 'Authorization: Bearer ' + STATIC, '-H', 'Content-Type: application/json',
                               '-d', payload], capture_output=True, text=True, encoding='utf-8')
        parsed = subprocess.run([sys.executable, '-c', snippet.replace("'.t10_client_token.txt'", repr(out_file))],
                                input=curl.stdout, capture_output=True, text=True, encoding='utf-8')
        return parsed.returncode, parsed.stdout + parsed.stderr

    rc, out = mint(acc2)
    minted = Path(out_file).read_text(encoding='utf-8').strip() if Path(out_file).exists() else ''
    SECRETS.append(minted)
    check(rc == 0 and bool(minted) and minted != client_token and '签发' not in out
          and api.pull(minted, 'task', wait_ms=0).get('code') == 0,
          '成功：新 client 令牌写进文件（不回显），能拉 task 流', out)
    rc, out = mint('wxid_msge2e_nobody_%d' % run)
    check(rc != 0 and '签发失败' in out and 'Traceback' not in out, '失败：账号不存在 → 打印 code / trace_id、退出码 1', out)

    # ================================================================ 7 命令行参数
    say('-- 7 各脚本的 --help --')
    for script in ('helper_sync_check.py', 'admin_token.py', 'auto_reply_demo.py', 't10_acceptance.py', 't10_webhook_proof.py'):
        rc, out, err = run_py(script, '--help')
        check(rc == 0 and 'usage:' in out, '%s --help' % script, err)

    # ================================================================ 收尾：软删（物理行由 msg-check-cleanup.sql 按前缀清）
    for row in must('task.list', {'account': acc, 'page': 1, 'page_size': 100}).get('list') or []:
        if row.get('status') == 'PENDING':
            api.one('task.cancel', {'task_id': row['id']})
    for sid in SUBS:
        if sid:
            api.one('subscription.delete', {'subscription_id': sid})
    for cid in CONS:
        if cid:
            api.one('consumer.delete', {'consumer_id': cid})
    for account in (acc, acc2):
        api.one('account.delete', {'account': account})
finally:
    shutil.rmtree(tmp, ignore_errors=True)
    say('临时文件已清')

say('')
say('== 汇总：PASS=%d FAIL=%d ==' % (PASS, FAIL))
sys.exit(1 if FAIL else 0)
