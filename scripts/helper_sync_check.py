#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""helper_sync_check.py —— wxbot-helper ↔ wxbot-server 同步联调验收（真实客户端打本机服务端）。

只用标准库。三段互相独立，可按需跳过（--skip-live / --skip-tasks / --skip-protocol）：

  A 实账上报链路  拿本机真实的 helper 配置（%LOCALAPPDATA%\\wxbot-helper\\sync.json）跑
     `wxbot-helper -sync -once -task-mode off`——只读微信库、不认领任务（一次 /v1/pull 都不发）。
     核对 helper 的轮次报告 ↔ 服务端落库：消息条数、入库行数、批次状态、push 失败数、
     关系落库数、游标镜像、本地重发队列、心跳/最近同步时间、幂等重跑；令牌闲置过期时顺带
     验证 auth.refresh 轮换自愈（helper 会把新令牌回写 sync.json）。
  B 任务链路      隔离的 helper 实例（LOCALAPPDATA 指到临时目录、WR_SYNC_* 全走环境变量，
     真实的 sync.json / sync_state.db 一个字节不碰）以一次性账号 wxid_msge2e_h* 跑
     `-task-mode on`：PROBE 认领 → 执行 → 汇报 → 服务端 SUCCEEDED；本客户端不支持的 check
     以「带 error 的结果」完结；空认领只发心跳。
  C 协议级        不经 helper，按 helper 的线上格式直打服务端：任务状态机（认领信封 / 类型过滤 /
     续租 / 可重试失败回 PENDING / 额度耗尽回 DEAD / 不可重试回 DEAD / 错误租约 10603 /
     成功与重放）、SEND_MESSAGE 建任务即校验（10102）、auth.refresh（轮换 / 同 mid 重放 /
     旧 refresh 复用 → 整族撤销）。

不在范围内（如实列出）：
  * SEND_MESSAGE 的真实执行——会驱动真实微信窗口，本脚本一条都不派发给 helper
    （B 段的一次性账号只建 PROBE；C 段的 SEND_MESSAGE 只验证服务端建任务时的校验）；
  * 附件上传——helper 没有媒体导出，轮次报告里只有 blobs_skipped；
  * task.renew 的真实触发——helper 只在 SEND_MESSAGE 提交前且过了续租点才续，实际跑不到
    （C 段按线上格式验证服务端行为）。

用法：
  python scripts/helper_sync_check.py                         # 三段全跑
  python scripts/helper_sync_check.py --skip-live             # 不碰真实配置（只跑 B、C）
  python scripts/helper_sync_check.py --no-db                 # 不做数据库对照（没有 docker 时）
  python scripts/helper_sync_check.py --helper <exe> --base http://127.0.0.1:8080 --db-dir <微信数据目录>

退出码：0 = 全过；1 = 有失败项；2 = 环境/前置不满足（服务端不通等）。
令牌不落日志：脚本自己签的 access/refresh 与 sync.json 里的 token 都不打印；回显 helper 日志时
先脱敏（已知密文逐个替换 + 32 位以上的长串一律打码）。
测试数据：一次性账号 wxid_msge2e_h* / wxid_msge2e_p*（跑完 account.delete 软删），
任务行与运行行由 admin-ui/scripts/msg-check-cleanup.sql 按前缀清理。
"""

import argparse
import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import traceback
import urllib.parse
import urllib.request
from datetime import datetime, timezone

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from msg_api import MessageApi, new_mid  # noqa: E402

PUSH_TYPES = ('relation.report', 'message.report', 'heartbeat.report', 'auth.refresh', 'task.report',
              'task.renew')
KEY_LINES = ('同步单轮开始', '拉取任务', '任务开始', '任务完成', '任务失败', '心跳成功', '关系已上报',
             '本轮完成', '本轮部分', '本轮失败', '令牌', '续租', '租约', '打开微信数据库失败', '配置不完整',
             '发送队列未启动', '[E]', '[W]')
FRESH_SECONDS = 300          # 「刚刚」的容差：服务端与本脚本同机，时钟无偏移
ADMIN_TOKEN = 'wxbot-admin-2026'   # 读 /actuator 指标用（管理台静态令牌；WXUW_ADMIN_UI_TOKEN 可覆盖）
REVOKED_CODES = (10208, 10210, 10211, 10212)   # 令牌已注销 / refresh 过期·已用·轮转超限（整族撤销后的码域）

PASSES = 0
FAILS = []
SKIPPED = 0
SECRETS = []                 # 已知密文（access / refresh / sync.json 的 token）：回显前逐个替换


class Abort(Exception):
    """一段内部的致命问题：记一条 FAIL 后整段收手，不影响其它段。"""


def say(msg=''):
    print(msg, flush=True)


def ok(msg):
    global PASSES
    PASSES += 1
    say('PASS  ' + msg)


def bad(msg):
    FAILS.append(msg)
    say('FAIL  ' + msg)


def check(cond, msg):
    ok(msg) if cond else bad(msg)


def skip(msg):
    global SKIPPED
    SKIPPED += 1
    say('SKIP  ' + msg)


def note(msg):
    say('      ' + msg)


def q(v):
    return "'" + str(v).replace("'", "''") + "'"


def redact(text):
    for s in SECRETS:
        if s and len(s) >= 8:
            text = text.replace(s, '<redacted>')
    text = re.sub(r'eyJ[A-Za-z0-9_\-]+(?:\.[A-Za-z0-9_\-]+)+', '<jwt>', text)
    return re.sub(r'[A-Za-z0-9_\-]{32,}', '<redacted>', text)


def tail(text, n=12):
    return ' | '.join(redact(x.strip()) for x in text.splitlines()[-n:] if x.strip())


def key_lines(text, limit=14):
    out = [redact(x.strip()) for x in text.splitlines() if any(k in x for k in KEY_LINES)]
    return out[:limit]


def age_seconds(iso):
    """ISO 时间戳距现在多少秒；解析不了 → None。"""
    if not iso:
        return None
    try:
        dt = datetime.fromisoformat(str(iso).replace('Z', '+00:00'))
    except ValueError:
        return None
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=datetime.now().astimezone().tzinfo)
    return (datetime.now(timezone.utc) - dt.astimezone(timezone.utc)).total_seconds()


def parse_ts(iso):
    return None if iso is None else datetime.fromisoformat(str(iso).replace('Z', '+00:00'))


def same_instant(a, b):
    """两个 ISO 时间戳是不是同一时刻（写法可以不同：Z / +00:00、带不带小数位）。"""
    left, right = parse_ts(a), parse_ts(b)
    return left is not None and right is not None and left == right


# ---------------------------------------------------------------- 服务端

class Api(MessageApi):
    """共用客户端 msg_api.MessageApi（push / call 与其它脚本同一份实现）+ 联调要的三样：
    管理面缺省令牌、must、actuator 指标读取。"""

    def push(self, frames, auth=None):
        """frames: [(type, data)] → 外层信封。一条一 mid，mid 即幂等键；auth 缺省 = 管理台令牌（管理面）。"""
        return super().push(frames, ADMIN_TOKEN if auth is None else auth)

    def one(self, mtype, data, auth=None):
        """单条 push → (外层信封, 这一条的回执)。"""
        env = self.push([(mtype, data)], auth)
        payload = env.get('data')
        if isinstance(payload, dict) and isinstance(payload.get('replies'), list) and payload['replies']:
            return env, payload['replies'][0]
        return env, {'code': env.get('code'), 'message': env.get('message'), 'data': None}

    def must(self, mtype, data, auth=None):
        env, reply = self.one(mtype, data, auth)
        if reply.get('code') != 0:
            raise Abort('%s 没成功：code=%s %s（trace_id=%s）' % (
                mtype, reply.get('code'), reply.get('message'), reply.get('trace_id')))
        return reply.get('data')

    def metric(self, name, tags=()):
        path = '/actuator/metrics/' + name
        if tags:
            path += '?' + '&'.join('tag=' + urllib.parse.quote(t, safe=':') for t in tags)
        env = self.call('GET', path, None, ADMIN_TOKEN)
        try:
            return int(env['measurements'][0]['value'])
        except (KeyError, TypeError, ValueError, IndexError):
            return None


def counters(api):
    """服务端计数快照：push 按类型 (总次数, code=0 次数)；pull 按流 × 是否空手。"""
    out = {}
    for t in PUSH_TYPES:
        out[t] = (api.metric('wxsync.msg.push', ('type:' + t,)),
                  api.metric('wxsync.msg.push', ('type:' + t, 'code:0')))
    for empty in ('true', 'false'):
        key = 'pull.task.empty=' + empty
        out[key] = (api.metric('wxsync.msg.pull', ('stream:task', 'transport:http', 'empty:' + empty)), None)
    return out


def delta(m0, m1):
    return {k: ((m1[k][0] or 0) - (m0[k][0] or 0), (m1[k][1] or 0) - (m0[k][1] or 0)) for k in m0}


class Db:
    """服务端库只读对照：docker exec psql（--no-db 关闭）。"""

    def __init__(self, enabled, container, user, name):
        self.enabled = enabled
        self.argv = ['docker', 'exec', '-i', container, 'psql', '-U', user, '-d', name,
                     '-t', '-A', '-F', '\x1f', '-v', 'ON_ERROR_STOP=1', '-c']
        if enabled:                                           # 闸门：容器不在就降级为不对照
            probe = self.rows('SELECT 1')
            if probe is None:
                self.enabled = False

    def rows(self, sql):
        if not self.enabled:
            return None
        p = subprocess.run(self.argv + [sql], capture_output=True, text=True, encoding='utf-8',
                           stdin=subprocess.DEVNULL, timeout=30)
        if p.returncode != 0:
            raise Abort('服务端库查询失败：%s' % redact((p.stderr or '').strip()[:200]))
        return [line.split('\x1f') for line in p.stdout.splitlines() if line.strip()]

    def scalar(self, sql):
        rows = self.rows(sql)
        return None if rows is None else (rows[0][0] if rows and rows[0] else None)


def helper_cursors(state_db, account):
    """helper 本地游标 (account, chat, shard, max_local_id, max_sort_seq) 集合 + 重发队列行数。
    state 库先拷到临时目录再打开（WAL 模式，GUI 可能开着）；不读 meta 表（里面有 refresh token）。"""
    if not os.path.exists(state_db):
        return None, None
    tmp = tempfile.mkdtemp(prefix='hsc-cur')
    try:
        for suffix in ('', '-wal', '-shm'):
            src = state_db + suffix
            if os.path.exists(src):
                shutil.copy2(src, os.path.join(tmp, 'sync_state.db' + suffix))
        con = sqlite3.connect(os.path.join(tmp, 'sync_state.db'))
        try:
            rows = con.execute('SELECT account, chat_username, shard, max_local_id, max_sort_seq '
                               'FROM cursors').fetchall()
            retry = con.execute('SELECT count(*) FROM retry_queue').fetchone()[0]
        finally:
            con.close()
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
    out = set()
    for acc, chat, shard, local_id, sort_seq in rows:
        if acc != account:
            continue
        out.add((acc, chat, str(shard).replace('message__', 'message/'), int(local_id or 0), int(sort_seq or 0)))
    return out, int(retry)


def run_helper(a, argv, env):
    exe = os.path.abspath(a.helper)
    if not os.path.isfile(exe):
        raise Abort('找不到 helper 可执行文件 %s（--helper 指过去）' % exe)
    cwd = a.helper_dir or os.path.dirname(os.path.dirname(exe))
    try:
        p = subprocess.run([exe] + argv, cwd=cwd, env=env, capture_output=True, timeout=a.timeout)
    except subprocess.TimeoutExpired:
        raise Abort('helper 超过 %ds 没退出（argv=%s）' % (a.timeout, ' '.join(argv)))
    out = p.stdout.decode('utf-8', 'replace')
    err = p.stderr.decode('utf-8', 'replace')
    rep = None                                                # stdout 里最后一个 { 开头的行 = 轮次报告
    for line in out.splitlines():
        line = line.strip()
        if line.startswith('{'):
            try:
                rep = json.loads(line)
            except ValueError:
                pass
    return p.returncode, rep, err


def gui_sync_running(url):
    """GUI 版 helper 的同步是否在跑（它的本地 API；连不上 = 没开 GUI）。"""
    try:
        req = urllib.request.Request(url + '/api/v1/sync-control',
                                     data=json.dumps({'action': 'status'}).encode(),
                                     headers={'Content-Type': 'application/json'}, method='POST')
        with urllib.request.urlopen(req, timeout=4) as resp:
            env = json.loads(resp.read().decode('utf-8'))
    except (OSError, ValueError):
        return False

    def find(node):
        if isinstance(node, dict):
            if isinstance(node.get('running'), bool):
                return node['running']
            return any(find(v) for v in node.values())
        return False

    return find(env)


def file_fingerprints(paths):
    out = []
    for p in paths:
        try:
            st = os.stat(p)
            out.append((p, st.st_size, int(st.st_mtime)))
        except OSError:
            out.append((p, None, None))
    return out


# ---------------------------------------------------------------- A 实账上报链路

def step_live(api, db, a):
    say('')
    say('== A 实账上报链路（真实 helper 配置 · -task-mode off · 只读微信库）==')
    la = os.environ.get('LOCALAPPDATA') or ''
    cfg_path = os.path.join(la, 'wxbot-helper', 'sync.json')
    state_db = os.path.join(la, 'wxbot-helper', 'sync_state.db')
    if not la or not os.path.exists(cfg_path):
        skip('没有 helper 配置 %s——跳过 A 段' % cfg_path)
        return
    with open(cfg_path, encoding='utf-8') as f:
        cfg = json.load(f)
    account = (cfg.get('account') or '').strip()
    server = (cfg.get('server_url') or '').rstrip('/')
    token = cfg.get('token') or ''
    if not account or not token:
        skip('helper 配置不完备（缺 account / token）——跳过 A 段')
        return
    if server != api.base:
        skip('helper 指向的是 %s，不是本次验收的 %s——不拿真实账号打别的服务端，跳过 A 段' % (server, api.base))
        return
    if gui_sync_running(a.gui_api):
        skip('GUI 版 helper 的同步正在运行——两个实例共用同一份 sync_state.db / refresh 凭据会互相踢，跳过 A 段')
        return
    SECRETS.append(token)
    note('账号 %s → %s' % (account, server))
    if not db.enabled:
        note('未启用数据库对照：跳过落库条数 / 批次状态 / 关系落库 / 游标镜像 / 任务零执行五项')

    t_first = time.time()

    def count_rows():
        return db.scalar('SELECT count(*) FROM wx_message_source_rel WHERE account = %s' % q(account))

    def batches(t_from):
        """本轮期间该账号的批次，按名字取：batches 批数 / msgs 消息条数 / inserted 新建消息行数 /
        merged 补键合并数 / sources 新增来源行数 / bad 非 OK 的批数。"""
        cols = ('batches', 'msgs', 'inserted', 'merged', 'sources', 'bad')
        rows = db.rows('SELECT count(*), coalesce(sum(n_messages),0), coalesce(sum(n_inserted),0), '
                       'coalesce(sum(n_merged),0), coalesce(sum(n_sources),0), '
                       'count(*) FILTER (WHERE status <> \'OK\') '
                       'FROM wx_ingest_batch_log WHERE account = %s AND started_at >= to_timestamp(%r)'
                       % (q(account), t_from))
        return None if rows is None else dict(zip(cols, (int(x) for x in rows[0])))

    def run_round():
        started = time.time()
        rc, rep, err = run_helper(a, ['-sync', '-once', '-task-mode', 'off'], None)
        if rep is None:
            raise Abort('helper 没有输出轮次报告（rc=%d）：%s' % (rc, tail(err)))
        return started, rc, rep, err

    def mirror_check(label):
        local, retry_rows = helper_cursors(state_db, account)
        remote = db.rows('SELECT account, chat_username, coalesce(shard, \'\'), max_local_id, max_sort_seq '
                         'FROM wx_sync_cursor WHERE account = %s' % q(account))
        if local is None or remote is None:
            return
        remote = {(r[0], r[1], r[2], int(r[3]), int(r[4])) for r in remote}
        check(len(local) > 0 and local == remote,
              '%s游标镜像：helper 本地 %d 行 ↔ 服务端 wx_sync_cursor %d 行逐字段相等' % (label, len(local), len(remote)))
        check(retry_rows == 0, '%s本地重发队列 %d 行（没有上报失败的消息滞留在 helper）' % (label, retry_rows))

    def sync_time():
        """account.get 的 last_sync_at：一轮之前 / 之后各读一次，看这一轮有没有推进它。"""
        return api.must('account.get', {'account': account}).get('last_sync_at')

    def listed_sync():
        """account.list 里该账号那一行的 last_sync_at（翻页找到为止）。"""
        page = 1
        while True:
            data = api.must('account.list', {'page': page, 'page_size': 200})
            hit = next((r for r in data.get('list') or [] if r.get('account') == account), None)
            if hit is not None or not data.get('has_more'):
                return (hit or {}).get('last_sync_at')
            page += 1

    def mirrored_sync():
        """游标镜像 wx_sync_cursor 里该账号的 max(last_sync_at)（UTC 的 ISO 串；一行都没有 → None）。"""
        value = db.scalar('SELECT to_char(max(last_sync_at) AT TIME ZONE \'UTC\', \'YYYY-MM-DD"T"HH24:MI:SS.US"Z\"\') '
                          'FROM wx_sync_cursor WHERE account = %s' % q(account))
        return value or None

    def verify_round(started, rc, rep, m_before, rows_before, label, sync_before):
        sent = int(rep.get('messages_sent') or 0)
        check(rc == 0 and rep.get('status') == 'ok' and not rep.get('errors'),
              '%s完整同步一轮：rc=%d status=%s（会话 %s、消息 %s、关系 %s、附件跳过 %s、全扫 %s、耗时 %ss）' % (
                  label, rc, rep.get('status'), rep.get('chats_synced'), sent, rep.get('relations_sent'),
                  rep.get('blobs_skipped'), rep.get('full_scans'), rep.get('duration_seconds')))
        check(rep.get('task_claimed') == 0, '%s任务闸门：task_claimed=0（-task-mode off，不认领任务）' % label)
        check(rep.get('relations_sent') == 1, '%s关系上报 1 批（relations_sent=%s）' % (label, rep.get('relations_sent')))
        if not db.enabled:
            return
        b = batches(started)
        rows_after = count_rows()
        grown = int(rows_after) - int(rows_before)
        if sent == 0:
            check(b['batches'] == 0 and grown == 0,
                  '%s没有新消息可报（messages_sent=0）：服务端没有新批次、该账号行数不涨' % label)
        else:
            check(b['msgs'] == sent, '%s服务端收到 %d 批共 %d 条消息 = helper 报告的 messages_sent' % (
                label, b['batches'], b['msgs']))
            check(b['batches'] >= 1 and b['bad'] == 0, '%s%d 个批次状态全部 OK' % (label, b['batches']))
            check(grown == b['inserted'] == b['sources'],
                  '%s该账号新增 %d 行 = 批次 n_inserted 之和 = 新增来源行之和（%d 条里命中已有行、不新增的 %d 条，'
                  '其中补键合并 %d 条）' % (label, grown, sent, sent - b['inserted'], b['merged']))
        m = delta(m_before, counters(api))
        total, good = m['relation.report']
        check(total == int(rep.get('relations_sent') or 0) and total == good,
              '%srelation.report：服务端收到 %d 次 = helper 报告的 relations_sent，失败 %d 次' % (label, total, total - good))
        total, good = m['message.report']
        check(total == good and (total >= 1 if sent > 0 else total == 0),
              '%smessage.report：服务端收到 %d 次、失败 %d 次（helper 把 10700 当成功，失败只能从服务端看）' % (
                  label, total, total - good))
        total, good = m['heartbeat.report']
        check(total >= 1 and total == good, '%sheartbeat.report：服务端收到 %d 次、失败 %d 次' % (label, total, total - good))
        acc = api.must('account.get', {'account': account})
        seen = age_seconds(acc.get('last_seen_at'))
        check(seen is not None and 0 <= seen <= FRESH_SECONDS,
              '%s心跳：服务端记录到最近在线 %s（客户端版本 %s）' % (
                  label, acc.get('last_seen_at'), acc.get('client_version')))
        # last_sync_at 的语义是「最近一次有消息落库的时间」：有消息落库的那一轮跟着刷新，
        # 只报心跳 / 关系的那一轮不动。不拿「距今多久」当条件——账号多久没新消息是微信那边的事
        synced = age_seconds(acc.get('last_sync_at'))
        if sent > 0:
            check(synced is not None and 0 <= synced <= time.time() - started + 1,
                  '%s最近同步时间：account.last_sync_at = %s（本轮有消息落库，跟着刷新）' % (
                      label, acc.get('last_sync_at')))
        else:
            check(acc.get('last_sync_at') == sync_before and (synced is not None or int(rows_before) == 0),
                  '%s本轮没有消息落库：account.last_sync_at 仍是轮前的 %s'
                  '（心跳 / 关系上报不推进它，活性看 last_seen_at）' % (label, sync_before))

    rows0 = count_rows()
    sync0 = sync_time()
    m0 = counters(api)
    started, rc, rep, err = run_round()
    for line in key_lines(err):
        note(line)
    if rep.get('status') == 'failed':
        raise Abort('首轮 status=failed：%s %s' % (rep.get('reason'), redact(json.dumps(rep.get('errors'), ensure_ascii=False))))

    if any('令牌已轮换' in e for e in rep.get('errors') or []):
        m = delta(m0, counters(api))
        total, good = m['auth.refresh']
        check(good >= 1 and total == good,
              '令牌闲置过期自愈：首轮 partial，helper 经 auth.refresh 换到新令牌（服务端 auth.refresh %d 次、失败 %d 次）'
              % (total, total - good))
        with open(cfg_path, encoding='utf-8') as f:
            new_token = (json.load(f).get('token') or '')
        SECRETS.append(new_token)
        check(bool(new_token) and new_token != token, 'sync.json 里的 token 已回写成新令牌')
        m0 = counters(api)
        rows0 = count_rows()
        sync0 = sync_time()
        started, rc, rep, err = run_round()
        for line in key_lines(err):
            note(line)
    else:
        note('令牌仍在有效期内（没触发轮换；轮换路径由 C7 按协议验证）')

    verify_round(started, rc, rep, m0, rows0, '', sync0)

    rel = re.search(r'关系已上报（联系人 (\d+) · 群 (\d+) · 成员 (\d+)）', err)
    if db.enabled and rel:
        hc, hg, hm = (int(x) for x in rel.groups())
        row = db.rows('SELECT (SELECT count(*) FROM wx_contact WHERE account = %s AND is_deleted = 0), '
                      '(SELECT count(*) FROM wx_group WHERE account = %s AND is_deleted = 0), '
                      '(SELECT count(*) FROM wx_group_member_rel WHERE account = %s)'
                      % (q(account), q(account), q(account)))
        sc, sg, sm = (int(x) for x in row[0])
        check((sc, sg, sm) == (hc, hg, hm),
              '关系落库：联系人 %d / 群 %d / 成员 %d = helper 报告的 %d / %d / %d' % (sc, sg, sm, hc, hg, hm))
    mirror_check('')

    # 出处：account.get / account.list / status.get 三处读的都是游标镜像里该账号的 max(last_sync_at)
    #（原来读 wx_account.last_sync_at，那一列没有写入方、永远是空——2026-12-03 联调时唯一没过的一条）
    api_sync = sync_time()
    mirrored, listed, status_sync = mirrored_sync(), listed_sync(), next(
        (r.get('last_sync_at') for r in api.must('status.get', {}).get('accounts') or []
         if r.get('account') == account), None)
    both_empty = api_sync is None and mirrored is None
    check(db.enabled and (both_empty or same_instant(api_sync, mirrored))
          and same_instant(api_sync, listed) and same_instant(api_sync, status_sync),
          '最近同步时间的出处：account.get / account.list / status.get 都是 %s = 游标镜像 wx_sync_cursor 的 max(last_sync_at)'
          '（%s）' % (api_sync, mirrored))

    say('-- 幂等重跑 --')
    rows1 = count_rows()
    sync1 = sync_time()
    m1 = counters(api)
    started, rc, rep, err = run_round()
    for line in key_lines(err):
        note(line)
    verify_round(started, rc, rep, m1, rows1, '重跑：', sync1)
    mirror_check('重跑后')

    if db.enabled:
        ran = db.scalar('SELECT count(*) FROM wx_task_run WHERE account = %s AND started_at >= to_timestamp(%r)'
                        % (q(account), t_first))
        check(int(ran or 0) == 0, '真实账号在联调期间任务执行 %s 次（上报链路不该碰任务）' % ran)
    note('该账号消息行（account × message）：%s → %s' % (rows0, count_rows()))


# ---------------------------------------------------------------- B 任务链路

def step_tasks(api, db, a):
    say('')
    say('== B 任务链路（隔离 helper 实例 · 一次性账号 · -task-mode on）==')
    la = os.environ.get('LOCALAPPDATA') or ''
    keys_dir = os.path.join(la, 'wechatauto_keys')
    if not os.path.isdir(keys_dir):
        skip('找不到真实密钥目录 %s（隔离实例打不开微信库）——跳过 B 段' % keys_dir)
        return
    acc = 'wxid_msge2e_h%d' % int(time.time())
    api.must('account.create', {'account': acc, 'hostname': 'helper-sync-check'})
    iso = tempfile.mkdtemp(prefix='wxbot-synccheck-')
    real_files = file_fingerprints([os.path.join(la, 'wxbot-helper', n)
                                    for n in ('sync.json', 'sync_state.db', 'sync_state.db-wal')])
    try:
        os.makedirs(os.path.join(iso, 'wxbot-helper'), exist_ok=True)
        access = api.must('token.issue', {'account': acc, 'ttl_seconds': 3600})['access_token']
        SECRETS.append(access)
        env = dict(os.environ, LOCALAPPDATA=iso, WECHATAUTO_KEYS_DIR=keys_dir,
                   WR_SYNC_SERVER_URL=api.base, WR_SYNC_ACCOUNT=acc, WR_SYNC_TOKEN=access,
                   WR_SYNC_TASK_MODE='on', WR_SYNC_INTERVAL_SECONDS='5')
        argv = ['-sync', '-once', '-task-mode', 'on'] + (['-db-dir', a.db_dir] if a.db_dir else [])
        note('一次性账号 %s；隔离状态目录 %s（LOCALAPPDATA 指过去，退出即删）' % (acc, iso))

        reported = [0]       # 几轮下来 helper 给这个一次性账号报了多少条消息

        def run_round():
            m0 = counters(api)
            rc, rep, err = run_helper(a, argv, env)
            m1 = counters(api)
            if rep is None:
                raise Abort('隔离 helper 没有输出轮次报告（rc=%d）：%s%s' % (
                    rc, tail(err), '；rc=1 多半是重定向 LOCALAPPDATA 后找不到微信数据目录，用 --db-dir 指过去' if rc == 1 else ''))
            reported[0] += int(rep.get('messages_sent') or 0)
            return rc, rep, err, delta(m0, m1)

        def task_row(task_id):
            data = api.must('task.list', {'account': acc, 'page': 1, 'page_size': 20})
            return next((r for r in data.get('list') or [] if str(r.get('id')) == str(task_id)), None)

        def runs_of(task_id):
            data = api.must('task_run.list', {'account': acc, 'page': 1, 'page_size': 20})
            return [r for r in data.get('list') or [] if str(r.get('task_id')) == str(task_id)]

        def create_probe(target, payload, **extra):
            body = {'task_type': 'PROBE', 'account': acc, 'target': target, 'payload': payload}
            body.update(extra)
            return api.must('task.create', body)['task_id']

        say('-- B1 PROBE（group_prefix）：认领 → 执行 → 汇报 --')
        task_id = create_probe('*', {'check': 'group_prefix'})
        pending = task_row(task_id)
        check(pending is not None and pending.get('status') == 'PENDING' and isinstance(pending.get('payload'), dict),
              '建任务 #%s：PENDING，payload 以对象落库' % task_id)
        rc, rep, err, m = run_round()
        for line in key_lines(err):
            note(line)
        check(rc == 0 and rep.get('task_claimed') == 1 and rep.get('task_type') == 'PROBE'
              and rep.get('status') == 'ok' and not rep.get('errors'),
              'helper 认领并执行 1 条 PROBE：status=ok、errors=0（耗时 %ss）' % rep.get('duration_seconds'))
        check(m['pull.task.empty=false'][0] == 1 and m['pull.task.empty=true'][0] == 0,
              '服务端 /v1/pull（task 流）：命中 1 次、空手 %s 次' % m['pull.task.empty=true'][0])
        check(m['task.report'][0] == 1 and m['task.report'][1] == 1 and m['task.renew'][0] == 0,
              'task.report 1 次且成功（task.renew %s 次——PROBE 不续租）' % m['task.renew'][0])
        row = task_row(task_id) or {}
        res = row.get('result')
        check(row.get('status') == 'SUCCEEDED' and isinstance(res, dict) and res.get('check') == 'group_prefix'
              and isinstance(res.get('samples'), int) and isinstance(res.get('raw_prefix_shapes'), list),
              '服务端任务 SUCCEEDED（attempts=%s），result 是探针对象：samples=%s with_sender=%s body_empty=%s' % (
                  row.get('attempts'), res.get('samples') if isinstance(res, dict) else None,
                  res.get('with_sender') if isinstance(res, dict) else None,
                  res.get('body_empty') if isinstance(res, dict) else None))
        runs = runs_of(task_id)
        check(len(runs) == 1 and runs[0].get('outcome') == 'SUCCEEDED' and isinstance(runs[0].get('result'), dict),
              'task_run 1 行：outcome=SUCCEEDED、attempt_no=%s，result 落了探针结果' % (runs[0].get('attempt_no') if runs else None))

        say('-- B2 PROBE（本客户端不支持的 check）：以带 error 的结果完结 --')
        task_id = create_probe('msge2e_hsc_b2', {'check': 'no_such_check'})
        rc, rep, err, m = run_round()
        for line in key_lines(err):
            note(line)
        check(rc == 0 and rep.get('task_claimed') == 1 and rep.get('task_type') == 'PROBE' and rep.get('status') == 'ok',
              'helper 执行 1 条不支持的 PROBE：status=ok（不把「探针观察失败」当任务失败）')
        row = task_row(task_id) or {}
        res = row.get('result')
        check(row.get('status') == 'SUCCEEDED' and isinstance(res, dict) and 'unsupported check' in str(res.get('error', '')),
              '服务端任务 SUCCEEDED，result 带 error=「%s」' % (res.get('error') if isinstance(res, dict) else None))

        say('-- B3 空认领：只发心跳 --')
        rc, rep, err, m = run_round()
        for line in key_lines(err):
            note(line)
        check(rc == 0 and rep.get('task_claimed') == 0 and rep.get('status') == 'ok' and not rep.get('errors'),
              '空认领一轮：task_claimed=0、status=ok')
        check(m['pull.task.empty=true'][0] == 1 and m['pull.task.empty=false'][0] == 0,
              '服务端 /v1/pull：空手 1 次、命中 %s 次' % m['pull.task.empty=false'][0])
        total, good = m['heartbeat.report']
        check(total >= 1 and total == good, 'heartbeat.report %d 次、失败 %d 次' % (total, total - good))
        acc_row = api.must('account.get', {'account': acc})
        seen = age_seconds(acc_row.get('last_seen_at'))
        check(seen is not None and 0 <= seen <= FRESH_SECONDS, '服务端记录到该账号最近在线 %s' % acc_row.get('last_seen_at'))
        check((acc_row.get('last_sync_at') is None) if reported[0] == 0 else bool(acc_row.get('last_sync_at')),
              '这个账号报过 %d 条消息：last_sync_at = %s（只发心跳不会冒充同步时间）'
              % (reported[0], acc_row.get('last_sync_at')))
        if db.enabled:
            others = db.scalar('SELECT count(*) FROM wx_task WHERE status = \'PENDING\' AND is_deleted = 0 AND account <> %s'
                               % q(acc))
            note('同时刻别的账号名下还有 %s 条 PENDING 任务——这个令牌一次都没认领到（按账号隔离）' % others)
        check(file_fingerprints([p for p, _, _ in real_files]) == real_files,
              '真实的 sync.json / sync_state.db 在 B 段没有被读写')
    finally:
        try:
            api.one('account.delete', {'account': acc})
            note('一次性账号已软删：%s' % acc)
        finally:
            shutil.rmtree(iso, ignore_errors=True)
            note('隔离状态目录已删除')


# ---------------------------------------------------------------- C 协议级

def step_protocol(api, db, a):
    say('')
    say('== C 协议级（按 helper 线上格式直打服务端，不经 helper）==')
    acc = 'wxid_msge2e_p%d' % int(time.time())
    api.must('account.create', {'account': acc, 'hostname': 'helper-sync-check'})
    try:
        tok = api.must('token.issue', {'account': acc, 'ttl_seconds': 3600})
        access = tok['access_token']
        SECRETS.extend([access, tok.get('refresh_token') or ''])

        def pull(types=None, auth=None):
            """helper 的认领请求：{stream, limit, wait_ms[, filter.task_types]}。"""
            body = {'stream': 'task', 'limit': 1, 'wait_ms': 0}
            if types:
                body['filter'] = {'task_types': types}
            env = api.call('POST', '/v1/pull', body, auth or access)
            return env, ((env.get('data') or {}).get('messages') or [])

        def task_row(task_id):
            data = api.must('task.list', {'account': acc, 'page': 1, 'page_size': 20})
            return next((r for r in data.get('list') or [] if str(r.get('id')) == str(task_id)), None)

        def runs_of(task_id):
            data = api.must('task_run.list', {'account': acc, 'page': 1, 'page_size': 20})
            return [r for r in data.get('list') or [] if str(r.get('task_id')) == str(task_id)]

        def create(target, payload, **extra):
            body = {'task_type': 'PROBE', 'account': acc, 'target': target, 'payload': payload}
            body.update(extra)
            return api.must('task.create', body)['task_id']

        def claim():
            env, msgs = pull()
            return env, (msgs[0] if msgs else None)

        def report(task_id, lease, outcome, retryable=None, error=None, result=None, auth=None):
            body = {'task_id': task_id, 'lease_id': lease, 'outcome': outcome}
            if error is not None:
                body['error'] = error
            if retryable is not None:
                body['retryable'] = retryable
            if result is not None:
                body['result'] = result
            return api.one('task.report', body, auth or access)

        say('-- C1 认领信封与类型过滤 --')
        task_id = create('msge2e_hsc_c1', {'check': 'group_prefix'})
        env, msg = claim()
        check(env.get('code') == 0 and msg is not None, '/v1/pull 认领到刚建的任务 #%s' % task_id)
        d = (msg or {}).get('data') or {}
        need = {'task_id', 'lease_id', 'lease_until', 'task_type', 'target', 'payload', 'attempts'}
        check((msg or {}).get('v') == 1 and (msg or {}).get('mid') and (msg or {}).get('type') == 'task.dispatch'
              and need <= set(d) and str(d.get('task_id')) == str(task_id) and d.get('task_type') == 'PROBE'
              and isinstance(d.get('payload'), dict) and bool(d.get('lease_id')) and d.get('attempts') == 1,
              'task.dispatch 信封：v=1、带 mid、ts=%s、data 含 %s、payload 是对象、attempts=1' % (
                  type((msg or {}).get('ts')).__name__, '/'.join(sorted(need))))
        check(len(str((msg or {}).get('ts'))) == 13 and str((msg or {}).get('ts')).isdigit(), '信封 ts 是 13 位毫秒')
        row0 = task_row(task_id) or {}
        check(row0.get('status') == 'DISPATCHED' and row0.get('lease_id') == d.get('lease_id')
              and row0.get('attempts') == 1,
              '认领后任务 DISPATCHED（attempts=1）、租约号与到期时间落库')
        _, msgs = pull(['SEND_MESSAGE', 'PROBE'])              # helper hybrid 的过滤认领
        check(msgs == [], '已派发的任务不会再被认领（hybrid 的类型过滤认领空手）')

        say('-- C2 续租 --')
        r = api.must('task.renew', {'task_id': d['task_id'], 'lease_id': d['lease_id']}, access)
        check(r.get('replayed') is False and r.get('task_status') == 'RUNNING', 'task.renew：replayed=false、task_status=RUNNING')
        row1 = task_row(task_id) or {}
        check(row1.get('status') == 'RUNNING', '续租后任务 RUNNING（DISPATCHED → RUNNING）')
        check(parse_ts(row1.get('lease_until')) is not None and parse_ts(row0.get('lease_until')) is not None
              and parse_ts(row1['lease_until']) >= parse_ts(row0['lease_until']),
              '租约到期时间没有提前（%s → %s）' % (row0.get('lease_until'), row1.get('lease_until')))

        say('-- C3 错误租约：10603 --')
        env, reply = report(task_id, 'stale-lease', 'succeeded', result={'x': 1})
        check(env.get('code') == 10700 and reply.get('code') == 10603,
              '拿错误 lease_id 汇报：外层 10700、条目 10603')
        check((task_row(task_id) or {}).get('status') == 'RUNNING', '被拒的汇报不改变任务状态')

        say('-- C4 可重试失败 → PENDING → 重派 → 成功 → 重放 --')
        r = api.must('task.report', {'task_id': task_id, 'lease_id': d['lease_id'], 'outcome': 'failed',
                                     'error': 'hsc retryable failure', 'retryable': True}, access)
        check(r.get('task_status') == 'PENDING', 'failed + retryable=true：服务端回 PENDING（还会重派）')
        row = task_row(task_id) or {}
        check(row.get('status') == 'PENDING' and 'hsc retryable failure' in str(row.get('last_error') or ''),
              '任务回 PENDING，last_error 记了失败原因')
        env, msg2 = claim()
        d2 = (msg2 or {}).get('data') or {}
        check(msg2 is not None and d2.get('lease_id') != d.get('lease_id') and d2.get('attempts') == 2,
              '重新派发：换了租约号、attempts=2')
        probe = {'check': 'group_prefix', 'samples': 0}
        r = api.must('task.report', {'task_id': task_id, 'lease_id': d2['lease_id'], 'outcome': 'succeeded', 'result': probe}, access)
        check(r.get('replayed') is False and r.get('task_status') == 'SUCCEEDED', '成功汇报：replayed=false、task_status=SUCCEEDED')
        r = api.must('task.report', {'task_id': task_id, 'lease_id': d2['lease_id'], 'outcome': 'succeeded', 'result': probe}, access)
        check(r.get('replayed') is True and r.get('task_status') == 'SUCCEEDED', '同租约重复汇报成功：replayed=true（幂等重放）')
        row = task_row(task_id) or {}
        check(row.get('status') == 'SUCCEEDED' and row.get('result') == probe, '任务 SUCCEEDED，result 原样落库')
        runs = runs_of(task_id)
        check([x.get('attempt_no') for x in runs] == [2, 1] or [x.get('attempt_no') for x in runs] == [1, 2],
              'task_run 2 行：attempt_no=1/2，outcome=%s' % [x.get('outcome') for x in runs])

        say('-- C5 不可重试 → DEAD；可重试但额度耗尽 → DEAD --')
        task_id = create('msge2e_hsc_c5a', {'check': 'group_prefix'})
        env, msg = claim()
        r = api.must('task.report', {'task_id': task_id, 'lease_id': msg['data']['lease_id'], 'outcome': 'failed',
                                     'error': 'hsc contract error', 'retryable': False}, access)
        check(r.get('task_status') == 'DEAD' and (task_row(task_id) or {}).get('status') == 'DEAD',
              'failed + retryable=false：DEAD（契约错，确定性失败不重试）')
        task_id = create('msge2e_hsc_c5b', {'check': 'group_prefix'}, max_attempts=2)
        outcomes = []
        for _ in range(2):
            env, msg = claim()
            r = api.must('task.report', {'task_id': task_id, 'lease_id': msg['data']['lease_id'], 'outcome': 'failed',
                                         'error': 'hsc engine failure', 'retryable': True}, access)
            outcomes.append(r.get('task_status'))
        row = task_row(task_id) or {}
        check(outcomes == ['PENDING', 'DEAD'] and row.get('status') == 'DEAD' and row.get('attempts') == 2,
              'max_attempts=2：第 1 次失败回 %s、第 2 次回 %s，终态 DEAD（attempts=%s）' % (
                  outcomes[0] if outcomes else None, outcomes[1] if len(outcomes) > 1 else None, row.get('attempts')))
        env, msgs = pull()
        check(msgs == [], 'DEAD 的任务不再派发')

        say('-- C6 SEND_MESSAGE 建任务即校验（服务端在 helper 之前挡住非法 payload）--')
        cases = [('空 payload', {}), ('缺 text', {'chat_username': 'msge2e_hsc_never'}),
                 ('空白 text', {'chat_username': 'msge2e_hsc_never', 'text': '   '}),
                 ('不可定位的会话', {'chat_username': '1abc', 'text': 'x'}),
                 ('未知键', {'chat_username': 'msge2e_hsc_never', 'text': 'x', 'foo': 1})]
        for label, payload in cases:
            env, reply = api.one('task.create', {'task_type': 'SEND_MESSAGE', 'account': acc,
                                                 'target': 'msge2e_hsc_never', 'payload': payload})
            check(reply.get('code') == 10102, 'SEND_MESSAGE %s → 10102「%s」' % (label, reply.get('message')))
        left = api.must('task.list', {'account': acc, 'page': 1, 'page_size': 50}).get('list') or []
        check(not [x for x in left if x.get('task_type') == 'SEND_MESSAGE'], '一条 SEND_MESSAGE 都没建成')

        say('-- C7 auth.refresh：轮换 / 同 mid 重放 / 旧 refresh 复用 --')
        tok = api.must('token.issue', {'account': acc, 'ttl_seconds': 3600})
        SECRETS.extend([tok['access_token'], tok.get('refresh_token') or ''])
        refresh0 = tok['refresh_token']

        def refresh_body(refresh, mid):
            return {'messages': [{'v': 1, 'mid': mid, 'type': 'auth.refresh', 'ts': str(int(time.time() * 1000)),
                                  'data': {'refresh_token': refresh}}]}

        def first_reply(env):
            payload = env.get('data')
            return payload['replies'][0] if isinstance(payload, dict) and payload.get('replies') else {
                'code': env.get('code'), 'message': env.get('message'), 'data': None}

        body = refresh_body(refresh0, new_mid())                # helper 的线上格式：头与体是同一个 refresh
        env = api.call('POST', '/v1/push', body, refresh0)
        reply = first_reply(env)
        new = reply.get('data') or {}
        SECRETS.extend([new.get('access_token') or '', new.get('refresh_token') or ''])
        check(reply.get('code') == 0 and new.get('access_token') and new.get('refresh_token')
              and new['access_token'] != tok['access_token'] and new['refresh_token'] != refresh0
              and new.get('expires_at'),
              'auth.refresh 换到新令牌对（code=0、expires_at=%s）' % new.get('expires_at'))
        env2 = api.call('POST', '/v1/push', body, refresh0)     # 同一个 mid 原样重发（helper 的请求重试）
        reply2 = first_reply(env2)
        check(reply2.get('code') == 0 and reply2.get('data') == new, '同 mid 重发：拿到同一对新令牌（幂等重放，不二次轮换）')
        env3 = api.call('POST', '/v1/push', refresh_body(refresh0, new_mid()), refresh0)   # 旧 refresh 换新 mid
        reply3 = first_reply(env3)
        check(reply3.get('code') in REVOKED_CODES, '已用过的 refresh 再来一次：code=%s「%s」（复用检测）' % (
            reply3.get('code'), reply3.get('message')))
        env4 = api.call('POST', '/v1/push', refresh_body(new.get('refresh_token') or '', new_mid()),
                        new.get('refresh_token'))
        reply4 = first_reply(env4)
        check(reply4.get('code') in REVOKED_CODES, '整族撤销：刚换到的新 refresh 也失效 code=%s' % reply4.get('code'))
        codes = [api.one('account.get', {'account': acc}, t)[1].get('code')
                 for t in (tok['access_token'], new.get('access_token'))]
        check(all(c in REVOKED_CODES for c in codes), '这一族的 access 令牌（轮换前 / 轮换后）都已注销：%s' % codes)
    finally:
        api.one('account.delete', {'account': acc})
        note('一次性账号已软删：%s' % acc)


# ---------------------------------------------------------------- 入口

def main():
    global ADMIN_TOKEN
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding='utf-8', errors='replace')
        except (AttributeError, ValueError):
            pass
    repo = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    ap = argparse.ArgumentParser(description='wxbot-helper ↔ wxbot-server 同步联调验收')
    ap.add_argument('--base', default='http://127.0.0.1:8080', help='服务端地址（默认 http://127.0.0.1:8080）')
    ap.add_argument('--helper', default=os.path.join(repo, '..', 'wxbot-helper', 'dist', 'wxbot-helper.exe'),
                    help='wxbot-helper 可执行文件（默认 ../wxbot-helper/dist/wxbot-helper.exe）')
    ap.add_argument('--helper-dir', default=None, help='跑 helper 时的工作目录（默认 = 可执行文件所在仓库的根）')
    ap.add_argument('--db-dir', default=None, help='透传 helper 的 -db-dir（隔离实例找不到微信数据目录时用）')
    ap.add_argument('--gui-api', default='http://127.0.0.1:5099', help='GUI 版 helper 的本地 API（判断它的同步是否在跑）')
    ap.add_argument('--db-container', default='wxuw-pg', help='服务端库所在的 docker 容器（对照用，只读）')
    ap.add_argument('--db-user', default='postgres')
    ap.add_argument('--db-name', default='wechat')
    ap.add_argument('--no-db', action='store_true', help='不做数据库对照')
    ap.add_argument('--skip-live', action='store_true', help='跳过 A 段（不碰真实 helper 配置）')
    ap.add_argument('--skip-tasks', action='store_true', help='跳过 B 段（不起隔离 helper 实例）')
    ap.add_argument('--skip-protocol', action='store_true', help='跳过 C 段')
    ap.add_argument('--timeout', type=int, default=600, help='helper 单轮超时秒数（默认 600）')
    a = ap.parse_args()
    ADMIN_TOKEN = os.environ.get('WXUW_ADMIN_UI_TOKEN') or 'wxbot-admin-2026'

    api = Api(a.base)
    say('wxbot-helper ↔ wxbot-server 同步联调验收  服务端 %s  helper %s' % (api.base, os.path.abspath(a.helper)))
    try:
        health = api.call('GET', '/actuator/health', None, ADMIN_TOKEN, timeout=8)
    except OSError as e:
        say('FATAL  服务端 %s 不通：%s' % (api.base, e))
        return 2
    if not isinstance(health, dict) or health.get('status') not in ('UP', None):
        say('FATAL  服务端健康检查没过：%s' % redact(json.dumps(health, ensure_ascii=False))[:200])
        return 2
    if not os.path.isfile(a.helper):
        skip('找不到 helper 可执行文件 %s——跳过 A、B 段（--helper 指过去）' % os.path.abspath(a.helper))
        a.skip_live = a.skip_tasks = True
    if not a.skip_live or not a.skip_tasks:
        say('helper：%s（构建于 %s）' % (os.path.abspath(a.helper), time.strftime(
            '%Y-%m-%d %H:%M:%S', time.localtime(os.path.getmtime(a.helper)))))

    db = Db(not a.no_db, a.db_container, a.db_user, a.db_name)
    steps = (('A', step_live, a.skip_live), ('B', step_tasks, a.skip_tasks), ('C', step_protocol, a.skip_protocol))
    for name, fn, skipped in steps:
        if skipped:
            continue
        try:
            fn(api, db, a)
        except Abort as e:
            bad('[%s] %s' % (name, e))
        except (OSError, ValueError, KeyError, TypeError, IndexError) as e:   # 单段的意外不吞掉后面的段
            frame = traceback.extract_tb(e.__traceback__)[-1]                # 脚本自己出错时指到出错的行
            bad('[%s] 脚本在这一段抛了 %s：%s（%s 第 %d 行）' % (
                name, type(e).__name__, redact(str(e)), os.path.basename(frame.filename), frame.lineno))

    say('')
    say('== 汇总：PASS=%d FAIL=%d SKIP=%d ==' % (PASSES, len(FAILS), SKIPPED))
    for f in FAILS:
        say('   FAIL  ' + f)
    return 1 if FAILS else 0


if __name__ == '__main__':
    sys.exit(main())
