#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""NoteLab 每日巡检采集器（纯只读，不做任何修改）。

- 每日快检：服务健康、资源水位、错误日志、git 漂移/落后、备份新鲜度
- 每日快检（2026-10-21 起）：额外做「错误按 rid 聚合 + 5xx 率」——从「有错误」升级为「哪个请求在错」
- 每周日深检（或 --deep 强制）：依赖更新（npm/pip）、npm audit 安全漏洞
- 输出：/root/ops/reports/YYYY-MM-DD.md，同时打印到 stdout（供 cron.log）
- 由 Qoder 读取报告做 AI 研判：低风险项直接改+验证，高风险项列清单等人工拍板
"""
import json, subprocess, os, sys, glob, datetime, socket, re

OPS = "/root/ops"
RDIR = os.path.join(OPS, "reports")
PM2LOG = "/root/.pm2/logs"
BACKUP_DIR = "/root/backups"
KEEP_DAYS = 30
LOGSTATE = os.path.join(OPS, ".logstate.json")   # 错误日志基线（用于算新增量，消除告警疲劳）

# 服务定义：name, 端口, 探活路径, 可接受状态码集合
SERVICES = [
    ("notelab-java", 8001, "/api/menu",    {"200", "401", "403"}),
    ("notelab-c",    3010, "/games/",      {"200", "308", "301"}),
    ("notelab-play", 3011, "/play/spire",  {"200", "308", "301"}),
    ("notelab-b",    3020, "/admin/",      {"200", "308", "301"}),
    ("ai-lab",       8002, "/api/health",  {"200"}),
    # 2026-10-28 起博客朗读与 B 端英语学习的唯一出口（替掉了 1GB 常驻的 Kokoro 容器）
    ("notelab-tts",  8881, "/health",      {"200"}),
]
# git 仓：目录名 -> GitHub 仓（用于 fetch 落后检查）
REPOS = ["notelab-java", "notelab-c", "notelab-play", "notelab-b", "ai-lab"]
# 前端仓（有 package-lock，可 npm audit / outdated）
NPM_REPOS = ["/root/Notelab/notelab-c", "/root/Notelab/notelab-play", "/root/Notelab/notelab-b"]
# ai-lab venv pip
PIP = "/root/ai-lab/.venv/bin/pip"

today = datetime.date.today()
TODAY = today.isoformat()
DOW = today.isoweekday()          # 1=周一 .. 7=周日
DOW_CN = "一二三四五六日"[DOW - 1]
DEEP = ("--deep" in sys.argv) or (DOW == 7)
NOW = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")

warnings = []   # (level, msg)，level in {"red","yellow"}
body = []       # 报告明细行


def warn(level, msg):
    warnings.append((level, msg))


def out(s=""):
    body.append(s)


def sh(cmd, timeout=30):
    """执行 shell，返回 (rc, stdout, stderr)；超时/异常不抛出，返回 rc=-1。

    安全说明：所有 cmd 均由本脚本内的常量（SERVICES/REPOS/固定路径）拼接，
    不接受任何外部或用户输入，无命令注入面；依赖管道与 awk/grep 等 shell 特性，故用 shell=True。
    """
    try:
        r = subprocess.run(cmd, shell=True, capture_output=True, text=True, timeout=timeout)
        return r.returncode, r.stdout.strip(), r.stderr.strip()
    except subprocess.TimeoutExpired:
        return -1, "", "TIMEOUT"
    except Exception as e:
        return -1, "", str(e)


# ================= 1. 服务健康 =================
def check_services(pmmap):
    out("## 1. 服务健康（pm2 + HTTP 探活）")
    out("| 服务 | pm2 | 重启 | 内存 | 探活 | 判定 |")
    out("|---|---|---|---|---|---|")
    for name, port, path, ok_codes in SERVICES:
        p = pmmap.get(name)
        if p:
            st = p["pm2_env"]["status"]
            rst = p["pm2_env"].get("restart_time", "?")
            mem = f"{round(p['monit']['memory']/1048576)}MB"
        else:
            st, rst, mem = "missing", "?", "?"
        _, code, _ = sh(f"curl -s -o /dev/null -w '%{{http_code}}' --max-time 5 http://127.0.0.1:{port}{path}", 8)
        code = code or "000"
        healthy = (st == "online") and (code in ok_codes)
        out(f"| {name} | {st} | {rst} | {mem} | {code} | {'🟢' if healthy else '🔴'} |")
        if st != "online":
            warn("red", f"{name} pm2 状态={st}（应为 online）")
        if code not in ok_codes:
            warn("red", f"{name} 探活异常：HTTP {code}（期望 {'/'.join(sorted(ok_codes))}）")
        if isinstance(rst, int) and rst > 60:
            warn("yellow", f"{name} 累计重启 {rst} 次，偏高，查是否有崩溃循环")
    out()


# ================= 1b. 语音引擎 =================
TTS_URL = "http://127.0.0.1:8881"

def check_tts():
    """探测 tts-edge —— 它后面是微软 Edge TTS，会被封也会被限流，光看端口活着没用。

    为什么要 deep=1：`/health` 只证明 aiohttp 还活着（进程没崩），
    真正会坏的是「微软端点又不认这个版本了」（2026-10 已发生过一次，返回 403）。
    deep=1 会真合成两个字符，把这条链路端到端走一遍 —— 每天早上花 ~2 秒，换掉一次用户点朗读才发现没声音。
    """
    out("## 1b. 语音引擎（tts-edge → 微软 Edge TTS）")
    rc, raw, err = sh(f"curl -s -m 15 '{TTS_URL}/health?deep=1'", 20)
    try:
        data = json.loads(raw) if raw else None
    except Exception:
        data = None
    if not data:
        out(f"- 🔴 探针无响应（rc={rc}）：{(err or raw or '无输出')[:140]}")
        warn("red", "tts-edge 探针无响应：博客朗读与 B 端英语学习都会失败")
        out()
        return

    deep = data.get("deep") or {}
    ok = bool(data.get("ok")) and bool(deep.get("ok"))
    ver = data.get("version", "?")
    if ok:
        out(f"- 🟢 edge-tts {ver} · 深度合成 {deep.get('bytes', 0)} B · 音色 {data.get('voices', '?')} 个")
    else:
        reason = str(deep.get("error") or "未知")[:140]
        out(f"- 🔴 深度合成失败：{reason}")
        # 403 是微软改端点/封 IP 的典型症状；给出可执行的处置建议，避免下次又从头排查
        hint = "（微软端点 403 的典型症状：pip install --upgrade edge-tts 后重启 notelab-tts）" if "403" in reason else ""
        warn("red", f"tts-edge 合成失败：{reason}{hint}")
    out()


# ================= 2. 资源水位 =================
def check_resources():
    out("## 2. 资源水位")
    _, disk, _ = sh("df -P / | awk 'NR==2{print $5}' | tr -d '%'")
    _, inode, _ = sh("df -Pi / | awk 'NR==2{print $5}' | tr -d '%'")
    _, memline, _ = sh("free -m | awk '/^Mem:/{print $2\" \"$7}'")
    _, swapused, _ = sh("free -m | awk '/^Swap:/{print $3}'")
    _, load, _ = sh("cat /proc/loadavg | cut -d' ' -f1")
    _, nproc, _ = sh("nproc")
    _, upt, _ = sh("awk '{printf \"%.1f\", $1/86400}' /proc/uptime")
    try:
        dp = int(disk)
    except Exception:
        dp = -1
    try:
        total, avail = [int(x) for x in memline.split()]
        mem_pct = round((total - avail) * 100 / total)
    except Exception:
        mem_pct = -1
    try:
        load1 = float(load); cores = int(nproc)
    except Exception:
        load1, cores = 0.0, 1
    out(f"- 磁盘使用率：**{disk}%**（inode {inode}%）")
    out(f"- 内存使用率：**{mem_pct}%**　Swap 已用：{swapused}MB")
    out(f"- 负载(1m)：**{load}** / {nproc} 核　运行时长：{upt} 天")
    if dp >= 90: warn("red", f"磁盘使用率 {disk}%，即将写满")
    elif dp >= 80: warn("yellow", f"磁盘使用率 {disk}%，需关注")
    if mem_pct >= 90: warn("red", f"内存使用率 {mem_pct}%")
    elif mem_pct >= 80: warn("yellow", f"内存使用率 {mem_pct}%")
    if load1 > cores * 2: warn("red", f"负载 {load1} 远超 {cores} 核")
    elif load1 > cores: warn("yellow", f"负载 {load1} 超过核数 {cores}")
    try:
        if int(swapused) > 512: warn("yellow", f"Swap 已用 {swapused}MB，物理内存可能吃紧")
    except Exception:
        pass
    out()


# ================= 3. 错误日志扫描（按新增量，消除告警疲劳） =================
def _load_logstate():
    try:
        with open(LOGSTATE, encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}


def _save_logstate(st):
    try:
        with open(LOGSTATE, "w", encoding="utf-8") as f:
            json.dump(st, f)
    except Exception:
        pass


def check_logs():
    out("## 3. 错误日志扫描（较上次新增）")
    # (标签, 路径, grep 模式, grep 参数)
    targets = [(f"{name}-error.log", os.path.join(PM2LOG, f"{name}-error.log"),
                "error|exception|traceback|fatal|critical|refused|timeout", "-iE")
               for name, *_ in SERVICES]
    targets.append(("nginx/error.log", "/var/log/nginx/error.log",
                    r"\[(error|crit|alert|emerg)\]", "-E"))
    state = _load_logstate()
    first_run = not state
    newstate = {}
    total_new = 0
    for label, f, pat, gp in targets:
        if not os.path.exists(f):
            continue
        _, n, _ = sh(f"grep -c {gp} '{pat}' '{f}'")
        try:
            n = int(n)
        except Exception:
            n = 0
        # Next 的两个前端进程会把「爬虫乱发 Server Action」记成 Error，
        # 量很大且不是业务故障 —— 计入 delta 会让每天的告警都变黄，故单独剔除并如实标注。
        noise = 0
        if label.startswith(("notelab-b", "notelab-c", "notelab-play")):
            _, nz, _ = sh(f"grep -c 'Server Reference ID' '{f}'")
            try:
                noise = int(nz)
            except Exception:
                noise = 0
            n = max(0, n - noise)
        _, size, _ = sh(f"du -h '{f}' | cut -f1")
        prev = state.get(label)
        newstate[label] = n
        if first_run or prev is None:
            out(f"- ⚪ `{label}`（{size}）：建立基线，累计 {n} 条（首次不告警）")
            continue
        delta = n - prev
        if delta < 0:      # 日志被轮转/截断，视为全量新增
            delta = n
        flag = "🟡" if delta > 0 else "🟢"
        out(f"- {flag} `{label}`（{size}）：新增 **{delta}** 条（累计 {n}）"
            + (f"，已排除 Server Action 噪音 {noise} 条" if noise else ""))
        if delta > 0:
            total_new += delta
            sample_cmd = f"tail -n 200 '{f}' | grep {gp} '{pat}'"
            if label.startswith(("notelab-b", "notelab-c", "notelab-play")):
                sample_cmd += " | grep -v 'Server Reference ID'"
            _, sample, _ = sh(sample_cmd + " | tail -n 3")
            if sample:
                out("  ```")
                for ln in sample.splitlines()[-3:]:
                    out("  " + ln[:160])
                out("  ```")
    _save_logstate(newstate)
    if not first_run and total_new > 20:
        warn("yellow", f"错误日志较上次新增 {total_new} 条，建议排查样本")
    out()


# ================= 4. git 一致性 =================
def check_git():
    out("## 4. Git 一致性（服务器 vs GitHub）")
    out("| 仓 | 工作区脏文件 | HEAD | 落后 origin/main |")
    out("|---|---|---|---|")
    for r in REPOS:
        # notelab-* 三仓 2026-10-01 起在 /root/Notelab/；ai-lab 未迁移，仍平铺在 /root/
        d = f"/root/{r}" if r == "ai-lab" else f"/root/Notelab/{r}"
        if not os.path.isdir(os.path.join(d, ".git")):
            out(f"| {r} | — | 无 git | — |")
            continue
        _, dirty, _ = sh(f"git -C {d} status -s | wc -l")
        _, head, _ = sh(f"git -C {d} log -1 --format='%h %cd' --date=short")
        sh(f"git -C {d} fetch -q origin main", timeout=40)   # 联网，容忍失败
        _, behind, _ = sh(f"git -C {d} rev-list --count HEAD..origin/main 2>/dev/null")
        behind = behind if behind.isdigit() else "?"
        out(f"| {r} | {dirty} | {head} | {behind} |")
        try:
            if int(dirty) > 0:
                warn("yellow", f"{r} 工作区有 {dirty} 个未提交改动（服务器漂移，可能未同步回 GitHub）")
        except Exception:
            pass
        if behind.isdigit() and int(behind) > 0:
            warn("yellow", f"{r} 落后 origin/main {behind} 个提交（服务器未 pull 最新）")
    out()


# ================= 5. 备份新鲜度 =================
def check_backup():
    out("## 5. 数据库备份新鲜度")
    files = glob.glob(os.path.join(BACKUP_DIR, "*.sql")) + glob.glob(os.path.join(BACKUP_DIR, "*.sql.gz"))
    if not files:
        out(f"- 🔴 `{BACKUP_DIR}` 下无任何 .sql 备份")
        warn("red", f"{BACKUP_DIR} 无数据库备份文件")
        out()
        return
    latest = max(files, key=os.path.getmtime)
    age = (datetime.datetime.now() - datetime.datetime.fromtimestamp(os.path.getmtime(latest))).days
    size = os.path.getsize(latest) // 1024
    flag = "🟢" if age <= 7 else ("🟡" if age <= 30 else "🔴")
    out(f"- {flag} 最新备份：`{os.path.basename(latest)}`（{size}KB，**{age} 天前**）")
    out(f"- 备份总数：{len(files)} 个（目录 {BACKUP_DIR}）")
    if age > 30:
        warn("red", f"数据库最近备份已 {age} 天，严重过期，立即 mysqldump")
    elif age > 7:
        warn("yellow", f"数据库最近备份已 {age} 天，超过 7 天窗口，建议尽快备份")
    out()

    # 协作画布的 SQLite（rooms.db）**不在 mysqldump 覆盖范围内**，单独看。
    # 单独一段的理由：它的故障模式和 MySQL 不同（可能压根没生成过文件），
    # 混在上面那个 glob 里会被 MySQL 的新鲜备份掩盖。
    out("### 协作画布 rooms.db（SQLite，独立于 MySQL）")
    collab = glob.glob(os.path.join(BACKUP_DIR, "collab-rooms-*.db"))
    if not collab:
        out(f"- 🔴 未发现 `collab-rooms-*.db` 备份 —— 画布内容目前无备份")
        warn("red", "协作画布 rooms.db 无任何备份，跑 backup-collab-rooms.py 建一份")
    else:
        latest_c = max(collab, key=os.path.getmtime)
        age_c = (datetime.datetime.now() - datetime.datetime.fromtimestamp(os.path.getmtime(latest_c))).days
        size_c = os.path.getsize(latest_c) // 1024
        flag_c = "🟢" if age_c <= 3 else ("🟡" if age_c <= 14 else "🔴")
        out(f"- {flag_c} 最新：`{os.path.basename(latest_c)}`（{size_c}KB，**{age_c} 天前**）· 共 {len(collab)} 份")
        if age_c > 14:
            warn("red", f"协作画布备份已 {age_c} 天，检查 cron 里的 backup-collab-rooms.py 是否还在跑")
    out()


# ================= 6. 依赖与安全（深检） =================
def check_deep():
    out("## 6. 依赖更新与安全（深检）")
    if not DEEP:
        out("_每周日自动深检；如需立即执行：`python3 /root/ops/daily-check.py --deep`_")
        out()
        return
    # npm outdated + audit
    for d in NPM_REPOS:
        name = os.path.basename(d)
        _, oj, _ = sh(f"cd {d} && npm outdated --json 2>/dev/null", timeout=120)
        cnt = 0
        try:
            cnt = len(json.loads(oj)) if oj else 0
        except Exception:
            cnt = -1
        _, aj, _ = sh(f"cd {d} && npm audit --json --audit-level=high 2>/dev/null", timeout=120)
        high = crit = 0
        try:
            v = json.loads(aj).get("metadata", {}).get("vulnerabilities", {}) if aj else {}
            high, crit = v.get("high", 0), v.get("critical", 0)
        except Exception:
            pass
        flag = "🔴" if crit else ("🟡" if high or cnt > 0 else "🟢")
        out(f"- {flag} **{name}**：可更新依赖 {cnt} 个；npm audit 高危 {high}、严重 {crit}")
        if crit: warn("red", f"{name} npm audit 有 {crit} 个 critical 漏洞")
        elif high: warn("yellow", f"{name} npm audit 有 {high} 个 high 漏洞")
    # pip outdated (ai-lab)
    if os.path.exists(PIP):
        _, pj, _ = sh(f"{PIP} list --outdated --format=json 2>/dev/null", timeout=120)
        try:
            n = len(json.loads(pj)) if pj else 0
        except Exception:
            n = -1
        out(f"- {'🟡' if n>0 else '🟢'} **ai-lab**：可更新 pip 依赖 {n} 个")
    out()


# ================= 7. 错误聚合（按 rid）与 5xx 率 =================
NGINX_JSON = "/var/log/nginx/notelab.json.log"
# 新日志格式：2026-10-21T00:07:55.268+08:00 INFO  [rid] logger - msg
# 旧格式（logback 改造前）没有 [rid]，统一归到 (legacy)，不参与 rid 聚合
NEW_LINE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}T[\d:.+]+ \s*(?:INFO|WARN|ERROR|DEBUG)\s+\[([^\]]+)\] ")


def _normalize_error(msg):
    """抹掉可变部分，让同类错误能聚到一起（id/数字/长字符串）。"""
    msg = re.sub(r"\b[0-9a-f]{8,}\b", "<id>", msg)
    msg = re.sub(r"\b\d+\b", "<n>", msg)
    msg = re.sub(r"'[^']{20,}'", "'<str>'", msg)
    return msg.strip()[:110]


def _nginx_stats(hours=24):
    """返回 (总请求, 5xx 数, {path: 5xx 次数})；日志不存在时返回 None。"""
    if not os.path.exists(NGINX_JSON):
        return None
    since = (datetime.datetime.now() - datetime.timedelta(hours=hours)).strftime("%Y-%m-%dT%H:%M:%S")
    total = bad = 0
    paths = {}
    try:
        with open(NGINX_JSON, encoding="utf-8", errors="replace") as f:
            for line in f:
                try:
                    d = json.loads(line)
                except Exception:
                    continue
                if str(d.get("ts", ""))[:19] < since:
                    continue
                total += 1
                try:
                    st = int(d.get("status", 0))
                except Exception:
                    st = 0
                if st >= 500:
                    bad += 1
                    p = str(d.get("uri", "")).split("?")[0]
                    paths[p] = paths.get(p, 0) + 1
    except Exception as e:
        out(f"- ⚠️ 读取 nginx JSON 日志失败：{e}")
        return None
    return total, bad, paths


def check_error_aggregation(hours=24):
    out(f"## 7. 错误聚合（按 rid）与 5xx 率（最近 {hours}h）")
    since = (datetime.datetime.now() - datetime.timedelta(hours=hours)).strftime("%Y-%m-%dT%H:%M:%S")

    # ---- 7.1 应用 ERROR：按 rid 与错误类型聚合 ----
    _, raw, _ = sh(f"grep -h ' ERROR ' {PM2LOG}/*.log 2>/dev/null | tail -n 5000", timeout=60)
    by_rid, by_type = {}, {}
    total = legacy = 0
    for line in raw.splitlines():
        ts = line[:19]
        if ts < since:
            continue
        total += 1
        m = NEW_LINE_RE.match(line)
        if m:
            rid = m.group(1)
        else:
            rid = "(legacy)"
            legacy += 1
        body_msg = line.split(" - ", 1)[1] if " - " in line else line
        rec = by_rid.setdefault(rid, {"n": 0, "sample": body_msg[:160]})
        rec["n"] += 1
        k = _normalize_error(body_msg)
        by_type[k] = by_type.get(k, 0) + 1

    out(f"- 应用 ERROR：**{total}** 条，涉及 **{len(by_rid)}** 个 rid"
        + (f"（其中 {legacy} 条为改造前的旧格式，无 rid）" if legacy else ""))
    if total:
        out("")
        out("| rid | 次数 | 样本 |")
        out("|---|---|---|")
        for rid, rec in sorted(by_rid.items(), key=lambda kv: -kv[1]["n"])[:5]:
            sample = rec["sample"].replace("|", "\\|")[:90]
            out(f"| `{rid}` | {rec['n']} | {sample} |")
        out("")
        out("TOP 错误类型（已抹掉 id/数字）：")
        for k, n in sorted(by_type.items(), key=lambda kv: -kv[1])[:5]:
            out(f"- ×{n} `{k[:90]}`")
        if total > 50:
            warn("yellow", f"24h 内应用 ERROR {total} 条（{len(by_rid)} 个 rid），按 rid 排查：bash ops/logs.sh req <rid>")
    out()

    # ---- 7.1b 其它进程（Next/Python）的错误：没有时间戳，取最近 2000 行按类型聚合 ----
    other = {}
    for f in glob.glob(os.path.join(PM2LOG, "*-error.log")):
        if f.endswith("notelab-java-error.log"):
            continue
        _, tail_raw, _ = sh(f"tail -n 2000 '{f}'", timeout=30)
        for line in tail_raw.splitlines():
            if not re.search(r"(Error|error|Exception|Traceback)", line):
                continue
            k = _normalize_error(line)
            other[k] = other.get(k, 0) + 1
    if other:
        out(f"- 其它进程错误（各 error.log 最近 2000 行，无时间戳）：{len(other)} 类")
        for k, n in sorted(other.items(), key=lambda kv: -kv[1])[:5]:
            note = "（爬虫乱发 Server Action，非业务故障）" if "Server Reference ID" in k else ""
            out(f"  - ×{n} `{k[:90]}`{note}")
        top_k, top_n = max(other.items(), key=lambda kv: kv[1])
        if top_n > 30 and "Server Reference ID" not in top_k:
            warn("yellow", f"进程错误集中在 `{top_k[:60]}`（×{top_n}），建议排查")
    out()

    # ---- 7.2 nginx：5xx 率 ----
    stats = _nginx_stats(hours)
    if stats is None:
        out("- nginx JSON 访问日志不存在，跳过 5xx 统计")
    else:
        tot, bad, paths = stats
        rate = (bad / tot * 100) if tot else 0.0
        out(f"- nginx：{hours}h 内请求 **{tot}**，5xx **{bad}**（{rate:.2f}%）")
        if paths:
            out("")
            out("5xx 路径 TOP：")
            for p, n in sorted(paths.items(), key=lambda kv: -kv[1])[:5]:
                out(f"- ×{n} `{p}`")
        if rate >= 5:
            warn("red", f"5xx 率 {rate:.2f}%（{bad}/{tot}），优先看 nginx error.log 与上游状态")
        elif rate >= 1 or bad >= 20:
            warn("yellow", f"5xx 率 {rate:.2f}%（{bad}/{tot}），建议抽查 `bash ops/logs.sh 5xx`")
    out()


# ================= 主流程 =================
def main():
    os.makedirs(RDIR, exist_ok=True)
    _, pmjson, _ = sh("pm2 jlist 2>/dev/null", timeout=30)
    try:
        pm = json.loads(pmjson)
        pmmap = {p["name"]: p for p in pm}
    except Exception:
        pmmap = {}
        warn("red", "无法解析 pm2 jlist，pm2 可能异常")

    check_services(pmmap)
    check_tts()
    check_resources()
    check_logs()
    check_git()
    check_backup()
    check_deep()
    check_error_aggregation()

    # 组装报告头 + 状态灯 + 告警汇总
    red = sum(1 for l, _ in warnings if l == "red")
    yel = sum(1 for l, _ in warnings if l == "yellow")
    lamp = "🔴" if red else ("🟡" if yel else "🟢")
    head = [
        f"# NoteLab 每日巡检 · {TODAY}",
        f"_生成 {NOW} · 主机 {socket.gethostname()} · 周{DOW_CN} · 深检={'是' if DEEP else '否'}_",
        "",
        f"## 状态：{lamp}　严重 {red} · 注意 {yel}",
        "",
    ]
    if warnings:
        head.append("## ⚠️ 告警汇总（按严重度）")
        for l, m in sorted(warnings, key=lambda x: 0 if x[0] == "red" else 1):
            head.append(f"- {'🔴' if l=='red' else '🟡'} {m}")
    else:
        head.append("## ✅ 全部正常，无需处理")
    head.append("")

    content = "\n".join(head + body) + "\n"
    report_path = os.path.join(RDIR, f"{TODAY}.md")
    with open(report_path, "w", encoding="utf-8") as f:
        f.write(content)

    # 清理超过 KEEP_DAYS 天的旧报告
    cutoff = datetime.datetime.now() - datetime.timedelta(days=KEEP_DAYS)
    for old in glob.glob(os.path.join(RDIR, "*.md")):
        try:
            if datetime.datetime.fromtimestamp(os.path.getmtime(old)) < cutoff:
                os.remove(old)
        except Exception:
            pass

    print(content)
    print(f"[report saved] {report_path}", file=sys.stderr)


if __name__ == "__main__":
    main()
